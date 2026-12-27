// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.mirror

import java.io.File
import java.util.UUID

/** The clocks a capture's age is read on: monotonic time, wall time, and the boot it belongs to (null if unreadable). */
class ShareClock(val elapsedRealtime: () -> Long, val wallMillis: () -> Long, val bootId: () -> String?)

sealed class ShareOutcome {
    /** [files] are the pages, in order, under `cache/mirror/<id>/`. */
    class Captured(val id: String, val files: List<File>) : ShareOutcome()
    /** Nothing was written and nothing evicted. */
    class Refused(val message: String) : ShareOutcome()
    /** A render or IO failure; the kept captures are untouched. */
    class Failed(val message: String) : ShareOutcome()
}

/**
 * Writes the pages of one capture as `<root>/<id>/page-N.png` and keeps at most [MAX_KEPT] captures. A capture can be
 * evicted only once it is [KEEP_MS] old, so a fourth share inside that window is refused rather than breaking an
 * earlier URI. Pages are rendered into `.staging-<id>` and renamed only after the capture is admitted.
 *
 * Age is monotonic: each capture's `mono.txt` holds the boot id and the elapsed-realtime clock at commit. On the same
 * boot the wall clock is ignored. After a reboot (or with no readable `mono.txt` or boot id) the directory's
 * `lastModified` against the wall clock is used instead, which can expire a capture early.
 */
class MirrorShare(private val root: File, private val clock: ShareClock, private val render: (List<String>) -> ByteArray) {
    @Synchronized
    fun share(pages: List<List<String>>): ShareOutcome {
        if (pages.isEmpty()) return ShareOutcome.Failed("There is nothing to share yet.")
        root.listFiles { f -> f.name.startsWith(".staging-") }?.forEach { it.deleteRecursively() }
        val kept = captures()
        var victim: File? = null
        if (kept.size >= MAX_KEPT) {
            val oldest = kept.maxByOrNull { ageMs(it) }!!
            if (ageMs(oldest) < KEEP_MS) {
                val minutes = (KEEP_MS - ageMs(oldest) + 59_999) / 60_000
                return ShareOutcome.Refused("Three screenshots were shared in the last 10 minutes. Try again in $minutes min.")
            }
            victim = oldest
        }
        val id = UUID.randomUUID().toString()
        val staging = File(root, ".staging-$id")
        return try {
            check(staging.mkdirs()) { "Could not create the staging folder." }
            pages.forEachIndexed { i, page -> File(staging, "page-${i + 1}.png").writeBytes(render(page)) }
            File(staging, MONO).writeText("${clock.bootId() ?: ""}\n${clock.elapsedRealtime()}\n")
            victim?.deleteRecursively()
            val dir = File(root, id)
            check(staging.renameTo(dir)) { "Could not store the screenshot." }
            ShareOutcome.Captured(id, pages.indices.map { File(dir, "page-${it + 1}.png") })
        } catch (e: Exception) {
            staging.deleteRecursively()
            ShareOutcome.Failed(e.message ?: "The screenshot could not be made.")
        }
    }

    private fun captures(): List<File> = root.listFiles { f -> f.isDirectory && !f.name.startsWith(".staging-") }?.toList() ?: emptyList()

    private fun ageMs(dir: File): Long {
        val stored = runCatching { File(dir, MONO).readLines() }.getOrNull()
        val boot = clock.bootId()
        if (stored != null && stored.size >= 2 && boot != null && stored[0] == boot) {
            stored[1].toLongOrNull()?.let { return (clock.elapsedRealtime() - it).coerceAtLeast(0) }
        }
        return (clock.wallMillis() - dir.lastModified()).coerceAtLeast(0)
    }

    companion object {
        const val MAX_KEPT = 3
        const val KEEP_MS = 10 * 60_000L
        private const val MONO = "mono.txt"
    }
}
