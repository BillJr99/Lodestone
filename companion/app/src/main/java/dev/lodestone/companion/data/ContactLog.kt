// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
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
 * One logged contact: the operator's explicit Save on the contact form. [id] is minted at creation and is the
 * update and delete key, so two contacts with the same callsign or timestamp stay distinct.
 */
data class Contact(
    val id: String,
    val callsign: String,
    val epochMs: Long,
    val freqMhz: Double,
    val mode: String,
    val rstSent: String? = null,
    val rstRcvd: String? = null,
    val name: String? = null,
    val comment: String? = null,
    val stationLat: Double? = null,
    val stationLon: Double? = null,
    val ownLat: Double? = null,
    val ownLon: Double? = null,
)

/** The phone keeps the log in this store; the radio gets nothing. */
interface ContactLogStore {
    suspend fun loadAll(): List<Contact>
    suspend fun add(contact: Contact)
    suspend fun update(contact: Contact)
    suspend fun delete(id: String)
    suspend fun clear()
}

/** The frequency a contact may carry: finite, and inside the 0.1357 MHz to 300 GHz span the form accepts. */
fun validContactFreq(mhz: Double): Boolean = mhz.isFinite() && mhz in MIN_CONTACT_MHZ..MAX_CONTACT_MHZ

const val MIN_CONTACT_MHZ = 0.1357
const val MAX_CONTACT_MHZ = 300_000.0
private const val MAX_CONTACTS = 2000

private fun requireValid(c: Contact) = require(validContactFreq(c.freqMhz)) { "Frequency out of range" }

/** Drops the oldest contacts (lowest epochMs, earliest inserted among ties) until the cap holds. */
private fun cap(all: MutableList<Contact>) {
    if (all.size <= MAX_CONTACTS) return
    val drop = all.sortedBy { it.epochMs }.take(all.size - MAX_CONTACTS).map { it.id }.toSet()
    all.removeAll { it.id in drop }
}

/**
 * An in-memory store for tests, the demo log and screenshots. Mutations are serialized like the file store's.
 * [initial] seeds it before it is ever published, so a demo store is never observed half-seeded.
 */
class MemoryContactLogStore(initial: List<Contact> = emptyList()) : ContactLogStore {
    private val mutex = Mutex()
    private val list = ArrayList<Contact>(initial)

    override suspend fun loadAll(): List<Contact> = mutex.withLock { list.sortedByDescending { it.epochMs } }

    override suspend fun add(contact: Contact) {
        requireValid(contact)
        mutex.withLock {
            list.add(contact)
            cap(list)
        }
    }

    override suspend fun update(contact: Contact) {
        requireValid(contact)
        mutex.withLock {
            val i = list.indexOfFirst { it.id == contact.id }
            if (i >= 0) list[i] = contact
        }
    }

    override suspend fun delete(id: String) {
        mutex.withLock { list.removeAll { it.id == id } }
    }

    override suspend fun clear() {
        mutex.withLock { list.clear() }
    }

    companion object { const val MAX = MAX_CONTACTS }
}

/**
 * The phone's own JSON file in filesDir, one array of contacts, written through an fsynced temp file then renamed.
 * Every read-modify-write cycle is serialized under one per-store mutex, so overlapping mutations never lose an
 * update. Loads come back newest first. A file that does not parse is moved aside to `contact-log.json.corrupt-<ms>`
 * (never overwritten) and the log starts empty; a file that cannot be read at all (an I/O error) makes the call
 * throw, so no save ever writes over a log it could not read. One bad element is skipped, not the whole array.
 */
class FileContactLogStore(private val file: File) : ContactLogStore {
    constructor(context: Context) : this(File(context.filesDir, "contact-log.json"))

    private val mutex = Mutex()

    override suspend fun loadAll(): List<Contact> = mutex.withLock { read().sortedByDescending { it.epochMs } }

    override suspend fun add(contact: Contact) {
        requireValid(contact)
        mutex.withLock {
            val all = read(forWrite = true)
            all.add(contact)
            cap(all)
            write(all)
        }
    }

    override suspend fun update(contact: Contact) {
        requireValid(contact)
        mutex.withLock {
            val all = read(forWrite = true)
            val i = all.indexOfFirst { it.id == contact.id }
            if (i >= 0) {
                all[i] = contact
                write(all)
            }
        }
    }

    override suspend fun delete(id: String) {
        mutex.withLock {
            val all = read(forWrite = true)
            if (all.removeAll { it.id == id }) write(all)
        }
    }

    override suspend fun clear() {
        mutex.withLock { write(emptyList()) }
    }

    /**
     * The stored contacts in file order. Throws IOException when the file exists but cannot be read. With [forWrite],
     * a file that had an unusable element is first copied to `contact-log.json.corrupt-<ms>`, so the next write
     * (which drops that element) never loses it for good.
     */
    private fun read(forWrite: Boolean = false): MutableList<Contact> {
        if (!file.exists()) return mutableListOf()
        val text = file.readText()
        val arr = try {
            JSONArray(text)
        } catch (e: JSONException) {
            val aside = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            Files.move(file.toPath(), aside.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return mutableListOf()
        }
        val out = ArrayList<Contact>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i)?.let { o -> runCatching { objToContact(o) }.getOrNull() }
            if (c != null) out.add(c)
        }
        if (forWrite && out.size < arr.length()) {
            val aside = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            Files.copy(file.toPath(), aside.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return out
    }

    private fun write(all: List<Contact>) {
        val arr = JSONArray()
        for (c in all) arr.put(objToJson(c))
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun objToContact(o: JSONObject): Contact? {
        val id = o.optString("id", null)
        if (id.isNullOrEmpty()) return null
        return Contact(
            id = id,
            callsign = o.optString("callsign", ""),
            epochMs = o.optLong("epochMs", 0L),
            freqMhz = o.optDouble("freqMhz", 0.0),
            mode = o.optString("mode", "FM"),
            rstSent = optString(o, "rstSent"),
            rstRcvd = optString(o, "rstRcvd"),
            name = optString(o, "name"),
            comment = optString(o, "comment"),
            stationLat = optDouble(o, "stationLat"),
            stationLon = optDouble(o, "stationLon"),
            ownLat = optDouble(o, "ownLat"),
            ownLon = optDouble(o, "ownLon"),
        )
    }

    private fun objToJson(c: Contact): JSONObject = JSONObject().apply {
        put("id", c.id)
        put("callsign", c.callsign)
        put("epochMs", c.epochMs)
        put("freqMhz", c.freqMhz)
        put("mode", c.mode)
        put("rstSent", c.rstSent)
        put("rstRcvd", c.rstRcvd)
        put("name", c.name)
        put("comment", c.comment)
        put("stationLat", c.stationLat)
        put("stationLon", c.stationLon)
        put("ownLat", c.ownLat)
        put("ownLon", c.ownLon)
    }

    private fun optString(o: JSONObject, k: String): String? = if (o.has(k) && !o.isNull(k)) o.getString(k) else null
    private fun optDouble(o: JSONObject, k: String): Double? = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null

    companion object { const val MAX = MAX_CONTACTS }
}
