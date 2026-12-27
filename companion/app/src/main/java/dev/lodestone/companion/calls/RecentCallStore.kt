// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One recent call clip: an encoded Codec 2 segment with metadata. [id] is minted at creation and is the
 * read and delete key, so two calls with the same start time or frequency stay distinct.
 */
data class RecentCall(
    val id: String,
    val startMs: Long,
    val durationMs: Long,
    val slot: String,
    val frequencyHz: Long,
    val label: String,
    val bytes: Int
)

/** The phone keeps recent call clips in this bounded on-disk ring. */
interface RecentCallStore {
    suspend fun list(): List<RecentCall>
    suspend fun add(meta: RecentCall, frames: List<ByteArray>)
    suspend fun read(id: String): ByteArray?
    suspend fun delete(id: String)
    suspend fun clear()
}

/**
 * A file-based store for recent Codec 2 call clips. Each call is stored as:
 * - <id>.c2: concatenated 8-byte frames (raw binary)
 * - recent-call-index.json: metadata JSON file
 * 
 * The store maintains a bounded size by evicting the oldest clips until the total .c2 bytes <= maxBytes.
 * Corrupt or truncated files are moved aside to <id>.c2.corrupt-<ms> or recent-call-index.json.corrupt-<ms>.
 */
class FileRecentCallStore(private val dir: File, private val maxBytes: Long = 3_600_000) : RecentCallStore {
    private val mutex = Mutex()
    private val indexFile = File(dir, "recent-call-index.json")

    private fun isSafeId(id: String): Boolean =
        id.isNotEmpty() && id != "." && id != ".." &&
            Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$").matches(id)

    /** The clip path for an id, refusing anything that escapes the store dir. */
    private fun clipPath(id: String): File {
        require(isSafeId(id)) { "invalid call id" }
        return File(dir, "$id.c2")
    }

    override suspend fun list(): List<RecentCall> = mutex.withLock {
        // A clip deleted behind the store's back must not stay advertised:
        // drop the index entry from the listing until a write evicts it.
        readIndex().filter { clipPath(it.id).exists() }.sortedByDescending { it.startMs }
    }

    override suspend fun add(meta: RecentCall, frames: List<ByteArray>) {
        mutex.withLock {
            require(frames.all { it.size == 8 }) { "Each frame must be exactly 8 bytes" }
            val all = readIndex(forWrite = true)
            require(all.none { it.id == meta.id }) { "Call IDs must be unique" }
            val incoming = frames.size * 8L
            if (incoming > maxBytes) return
            all.add(meta)
            // Count a live clip by its file, but a clip deleted behind our
            // back still holds its recorded size until eviction drops the
            // stale index entry (a missing file must not look like zero).
            var bytes = incoming + all.dropLast(1).sumOf { accountedBytes(it) }
            val evicted = mutableListOf<File>()
            while (bytes > maxBytes) {
                val oldest = all.minBy { it.startMs }
                if (oldest == meta) return
                all.remove(oldest)
                val clip = clipPath(oldest.id)
                bytes -= accountedBytes(oldest)
                evicted.add(clip)
            }
            writeClip(meta.id, frames)
            writeIndex(all)
            evicted.forEach { Files.deleteIfExists(it.toPath()) }
        }
    }

    override suspend fun read(id: String): ByteArray? = mutex.withLock {
        // Every other method takes the mutex; read must too, or a concurrent
        // delete/eviction can remove the clip between exists() and the move.
        val file = clipPath(id)
        if (!file.exists()) return@withLock null

        try {
            file.readBytes().also {
                if (it.size % 8 != 0) throw IOException("Incomplete Codec 2 frame")
            }
        } catch (e: IOException) {
            // Move the unusable clip aside and stop advertising it. A move
            // that fails because a concurrent delete already took the file
            // is fine; the stale index entry still has to go.
            val asideFile = File(dir, "$id.c2.corrupt-${System.currentTimeMillis()}")
            try {
                Files.move(file.toPath(), asideFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                // Already gone; nothing to preserve.
            }
            runCatching { removeIndexEntry(id) }
            null
        }
    }

    override suspend fun delete(id: String) {
        mutex.withLock {
            val all = readIndex(forWrite = true)
            if (all.removeAll { it.id == id }) {
                writeIndex(all)
                // Also delete the clip file
                val file = clipPath(id)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    override suspend fun clear() {
        mutex.withLock {
            // Delete all index entries and clip files
            val all = readIndex(forWrite = true)
            Files.deleteIfExists(indexFile.toPath())
            all.forEach { meta ->
                val file = clipPath(meta.id)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    /**
     * The stored calls in file order. Throws IOException when the file exists but cannot be read.
     * With [forWrite], a file that had an unusable element is first copied to `recent-call-index.json.corrupt-<ms>`,
     * so the next write (which drops that element) never loses it for good.
     */
    private fun readIndex(forWrite: Boolean = false): MutableList<RecentCall> {
        if (!indexFile.exists()) {
            if (forWrite) clearOrphanClips(emptyList())
            return mutableListOf()
        }
        
        val text = try {
            indexFile.readText()
        } catch (e: IOException) {
            if (forWrite) throw e
            return mutableListOf()
        }
        
        val arr = try {
            JSONArray(text)
        } catch (e: JSONException) {
            val asideFile = File(dir, "${indexFile.name}.corrupt-${System.currentTimeMillis()}")
            Files.move(indexFile.toPath(), asideFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (forWrite) clearOrphanClips(emptyList())
            return mutableListOf()
        }
        
        val out = ArrayList<RecentCall>()
        for (i in 0 until arr.length()) {
            val call = arr.optJSONObject(i)?.let { o -> 
                runCatching { objToRecentCall(o) }.getOrNull() 
            }
            if (call != null) out.add(call)
        }
        
        // If we're writing and found corrupt elements, copy the original file aside
        if (forWrite) {
            if (out.size < arr.length()) {
                val asideFile = File(dir, "${indexFile.name}.corrupt-${System.currentTimeMillis()}")
                Files.copy(indexFile.toPath(), asideFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            clearOrphanClips(out)
        }
        
        return out
    }

    private fun accountedBytes(call: RecentCall): Long {
        val clip = clipPath(call.id)
        return if (clip.exists()) clip.length() else call.bytes.toLong().coerceAtLeast(0)
    }

    /** Drop one id from the index so a clip moved aside stops being listed. */
    private fun removeIndexEntry(id: String) {
        val all = readIndex(forWrite = true)
        if (all.removeAll { it.id == id }) {
            writeIndex(all)
        }
    }

    private fun writeIndex(all: List<RecentCall>) {
        val arr = JSONArray()
        for (call in all) arr.put(objToJson(call))
        
        val tmp = File(dir, "${indexFile.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        
        try {
            Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeClip(id: String, frames: List<ByteArray>) {
        val clipFile = clipPath(id)
        val tmp = File(dir, "$id.c2.tmp")
        
        FileOutputStream(tmp).use { out ->
            for (frame in frames) {
                out.write(frame)
            }
            out.fd.sync()
        }
        
        try {
            Files.move(tmp.toPath(), clipFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), clipFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Delete clip files the index no longer names, so a lost or damaged
     * index cannot leave unbounded files outside the cap. Leftover .tmp
     * files from an interrupted write are removed too: the cap does not
     * count them, so a crash between the temp write and the move would
     * otherwise pin one temp file per occurrence. */
    private fun clearOrphanClips(known: List<RecentCall>) {
        val listed = known.mapTo(mutableSetOf()) { "${it.id}.c2" }
        // The store writes only three names: `<id>.c2`, `<id>.c2.tmp` and the index's own `.tmp`. A quarantine
        // copy is the clip or index name plus `.corrupt-<ms>` at the end, and the store never reads one, so a
        // file ending in that suffix is not owned. Everything else the store could have written is owned:
        // the index temp, any `.c2.tmp`, and any `.c2`. A call id that itself contains ".corrupt-" (allowed by
        // isSafeId) still ends in `.c2`, so its clip is swept as its own.
        val quarantine = Regex("""[.]corrupt-[0-9]+$""")
        val owned: (String) -> Boolean = { name ->
            name == "${indexFile.name}.tmp" ||
                name.endsWith(".c2.tmp") ||
                (name.endsWith(".c2") && !quarantine.containsMatchIn(name))
        }
        for (file in dir.listFiles { f -> f.isFile && owned(f.name) } ?: return) {
            if (file.name.endsWith(".tmp") || file.name !in listed) file.delete()
        }
        // A damaged index leaves `known` empty, so the loop above already removed every owned file; nothing
        // more to do. A valid index keeps the clips it lists and drops the rest.
    }

    private fun objToRecentCall(o: JSONObject): RecentCall? {
        val id = o.optString("id", null)
        if (id.isNullOrEmpty() || !isSafeId(id)) return null
        return RecentCall(
            id = id,
            startMs = o.optLong("startMs", 0L),
            durationMs = o.optLong("durationMs", 0L),
            slot = o.optString("slot", ""),
            frequencyHz = o.optLong("frequencyHz", 0L),
            label = o.optString("label", ""),
            bytes = o.optInt("bytes", 0)
        )
    }

    private fun objToJson(call: RecentCall): JSONObject = JSONObject().apply {
        put("id", call.id)
        put("startMs", call.startMs)
        put("durationMs", call.durationMs)
        put("slot", call.slot)
        put("frequencyHz", call.frequencyHz)
        put("label", call.label)
        put("bytes", call.bytes)
    }
}