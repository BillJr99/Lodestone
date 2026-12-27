// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The satellite downloads' network, behind an interface so the tests use a fake and never touch the network. */
interface SatHttp {
    /** GET [url] as text, at most [maxBytes]. HTTPS only. */
    fun getText(url: String, userAgent: String, maxBytes: Long): String
}

/** HTTPS only, redirects followed by hand (at most five, HTTPS only), the answer capped at its size limit. No credentials are ever sent. */
class HttpsSatHttp : SatHttp {
    override fun getText(url: String, userAgent: String, maxBytes: Long): String {
        var u = url
        repeat(6) {
            require(u.startsWith("https://")) { "Only HTTPS addresses are used." }
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Accept", "application/json, text/plain")
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    val next = c.getHeaderField("Location") ?: throw IOException("A redirect with no address.")
                    u = URL(URL(u), next).toString()
                    return@repeat
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                if (c.contentLengthLong > maxBytes) throw IOException("The answer is bigger than expected.")
                val out = java.io.ByteArrayOutputStream()
                c.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > maxBytes) throw IOException("The answer is bigger than expected.")
                    }
                }
                return String(out.toByteArray(), Charsets.UTF_8)
            } finally { c.disconnect() }
        }
        throw IOException("Too many redirects.")
    }
}

/** Where the last good data is kept on the phone (the app's private files), by name. */
interface SatCache {
    fun read(name: String): String?
    fun write(name: String, text: String)
}

class MemorySatCache : SatCache {
    val files = HashMap<String, String>()
    override fun read(name: String) = files[name]
    override fun write(name: String, text: String) { files[name] = text }
}

/** Files in [dir]; each write goes to a temporary file first and is renamed over the old one, so a crash never leaves half a file. */
class FileSatCache(private val dir: File) : SatCache {
    override fun read(name: String): String? = File(dir, name).takeIf { it.isFile }?.readText()
    override fun write(name: String, text: String) {
        dir.mkdirs()
        val tmp = File.createTempFile("sat-$name.", ".tmp", dir)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(File(dir, name))) File(dir, name).writeText(text)
        } finally { if (tmp.exists()) tmp.delete() }
    }
}

/** What the phone holds: elements, transponders, the user's own entries and pins, and when each download last worked. */
data class SatState(
    val elements: List<OrbitElements> = emptyList(),
    val transmitters: Map<Int, List<Transponder>> = emptyMap(),
    val custom: List<CustomEntry> = emptyList(),
    val pins: Set<Int> = emptySet(),
    /** Where the elements came from: "CelesTrak" or an imported file's name. */
    val elementsSource: String? = null,
    val elementsAt: Long? = null,
    val transmittersAt: Long? = null,
    /** The last refresh's problem (the cached data stays in use). */
    val lastError: String? = null,
) {
    val satellites: List<Satellite> by lazy { SatCatalog.build(elements, transmitters, custom) }
    val newestEpoch: Long? get() = elements.maxOfOrNull { it.epochMicros / 1_000_000 }
}

/**
 * The satellite data on the phone. Refreshes only when the user asks (never in the background): CelesTrak's amateur
 * group as JSON (OMM), and SatNOGS DB's live transmitters. A failed or empty download keeps the last good data and
 * says why; an imported .tle or CelesTrak .json file replaces the elements the same way a download would.
 */
class SatRepository(private val http: SatHttp, private val cache: SatCache, private val userAgent: String = "Lodestone-Companion", private val clock: () -> Long = { System.currentTimeMillis() / 1000 }) {
    companion object {
        const val CELESTRAK_URL = "https://celestrak.org/NORAD/elements/gp.php?GROUP=amateur&FORMAT=json"
        const val SATNOGS_URL = "https://db.satnogs.org/api/transmitters/?format=json&alive=true"
        const val CELESTRAK_MAX = 2L * 1024 * 1024
        const val SATNOGS_MAX = 16L * 1024 * 1024
        const val F_ELEMENTS = "elements.json"
        const val F_TRANSMITTERS = "transmitters.json"
        const val F_CUSTOM = "custom.json"
        const val F_META = "meta.json"
    }

    /** Every change to [state] and the files happens under this lock; downloads run outside it (review finding 5). */
    private val lock = Any()
    @Volatile var state = SatState(); private set

    /** Reads what the phone kept. */
    fun load(): SatState = synchronized(lock) {
        val meta = cache.read(F_META)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val els = cache.read(F_ELEMENTS)?.let { OmmJson.parse(it).sets } ?: emptyList()
        val tx = cache.read(F_TRANSMITTERS)?.let { runCatching { transmittersFromJson(it) }.getOrNull() } ?: emptyMap()
        val pins = meta.optJSONArray("pins")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() } ?: emptySet()
        state = SatState(els, tx, CustomEntry.listFromJson(cache.read(F_CUSTOM)), pins,
            meta.optString("elementsSource").ifEmpty { null }, meta.optLong("elementsAt", 0).takeIf { it > 0 }, meta.optLong("transmittersAt", 0).takeIf { it > 0 })
        state
    }

    /** Both downloads, each kept only when it gave data. A short summary for the screen. */
    fun refresh(): String {
        val notes = ArrayList<String>()
        var err: String? = null
        var els: List<OrbitElements>? = null
        var tx: Map<Int, List<Transponder>>? = null
        try {
            val read = OmmJson.parse(http.getText(CELESTRAK_URL, userAgent, CELESTRAK_MAX))
            if (read.sets.isEmpty()) throw IOException("CelesTrak sent no element sets.")
            els = read.sets
            notes.add("${read.sets.size} orbits from CelesTrak")
        } catch (e: Exception) {
            err = "CelesTrak: ${e.message ?: e.javaClass.simpleName}"
        }
        try {
            val t = SatNogs.parse(http.getText(SATNOGS_URL, userAgent, SATNOGS_MAX))
            if (t.isEmpty()) throw IOException("SatNOGS sent no usable transmitters.")
            tx = t
            notes.add("transmitters for ${t.size} satellites from SatNOGS DB")
        } catch (e: Exception) {
            err = listOfNotNull(err, "SatNOGS DB: ${e.message ?: e.javaClass.simpleName}").joinToString("; ")
        }
        // applied to the state as it is now, so pins and custom entries changed during the download stay
        synchronized(lock) {
            var s = state
            val now = clock()
            els?.let { s = s.copy(elements = it, elementsSource = "CelesTrak", elementsAt = now); cache.write(F_ELEMENTS, elementsToJson(it)) }
            tx?.let { s = s.copy(transmitters = it, transmittersAt = now); cache.write(F_TRANSMITTERS, transmittersToJson(it)) }
            state = s.copy(lastError = err)
            saveMeta()
        }
        return when {
            err == null -> "Updated: ${notes.joinToString(", ")}."
            notes.isEmpty() -> "Offline or refused ($err). Keeping the last good data."
            else -> "Partly updated: ${notes.joinToString(", ")}. $err. The rest is the last good data."
        }
    }

    /** An imported .tle (two or three lines per satellite) or CelesTrak .json file. */
    fun importElements(fileName: String, text: String): String {
        val read = parseElements(text)
        if (read.sets.isEmpty()) return read.warnings.firstOrNull() ?: "No element sets were found in $fileName."
        synchronized(lock) {
            state = state.copy(elements = read.sets, elementsSource = fileName, elementsAt = clock(), lastError = null)
            cache.write(F_ELEMENTS, elementsToJson(read.sets))
            saveMeta()
        }
        return "Imported ${read.sets.size} element sets from $fileName" + (if (read.skipped > 0) " (${read.skipped} skipped)." else ".")
    }

    fun setCustom(entry: CustomEntry) = synchronized(lock) {
        state = state.copy(custom = state.custom.filter { it.norad != entry.norad } + entry)
        cache.write(F_CUSTOM, CustomEntry.listToJson(state.custom))
    }

    fun removeCustom(norad: Int) = synchronized(lock) {
        state = state.copy(custom = state.custom.filter { it.norad != norad })
        cache.write(F_CUSTOM, CustomEntry.listToJson(state.custom))
    }

    fun togglePin(norad: Int) = synchronized(lock) {
        state = state.copy(pins = if (norad in state.pins) state.pins - norad else state.pins + norad)
        saveMeta()
    }

    private fun saveMeta() {
        cache.write(F_META, JSONObject().put("elementsSource", state.elementsSource ?: "").put("elementsAt", state.elementsAt ?: 0).put("transmittersAt", state.transmittersAt ?: 0)
            .put("pins", JSONArray(state.pins.sorted())).toString())
    }
}

/** Element sets kept as CelesTrak's own OMM JSON (so the cache reads back with the same parser). */
fun elementsToJson(list: List<OrbitElements>): String = JSONArray().also { a ->
    list.forEach { e ->
        val secs = Math.floorDiv(e.epochMicros, 1_000_000L)
        val micros = Math.floorMod(e.epochMicros, 1_000_000L)
        val t = java.time.LocalDateTime.ofEpochSecond(secs, 0, java.time.ZoneOffset.UTC).toString().let { if (it.length == 16) "$it:00" else it }
        a.put(JSONObject().put("OBJECT_NAME", e.name).put("NORAD_CAT_ID", e.norad).put("EPOCH", String.format(java.util.Locale.ROOT, "%s.%06d", t, micros))
            .put("INCLINATION", e.inclDeg).put("RA_OF_ASC_NODE", e.raanDeg).put("ECCENTRICITY", e.ecc).put("ARG_OF_PERICENTER", e.argpDeg)
            .put("MEAN_ANOMALY", e.maDeg).put("MEAN_MOTION", e.meanMotion).put("BSTAR", e.bstar))
    }
}.toString()

fun transmittersToJson(m: Map<Int, List<Transponder>>): String = JSONObject().also { o ->
    m.forEach { (k, v) -> o.put(k.toString(), CustomEntry(k, null, v).toJson().getJSONArray("transponders")) }
}.toString()

fun transmittersFromJson(text: String): Map<Int, List<Transponder>> {
    val o = JSONObject(text)
    val out = LinkedHashMap<Int, List<Transponder>>()
    for (k in o.keys()) out[k.toInt()] = CustomEntry.listFromJson(JSONArray().put(JSONObject().put("norad", k.toInt()).put("transponders", o.getJSONArray(k))).toString()).firstOrNull()?.transponders ?: emptyList()
    return out
}

/** What the radio may be given: at most [maxCount] satellites (never more than its 32 places), passes over [spanH] hours, a pass counted from [minEl] degrees. */
data class SatSubsetParams(val maxCount: Int = 16, val minEl: Double = 10.0, val spanH: Int = 24)

data class SatSubsetResult(val chosen: List<Satellite>, val firstPass: Map<Int, SatPass>, val reason: String)

/**
 * Chooses the satellites for the radio's 32 places (crates/ferrite-core/src/link.rs `SATS_MAX`): pinned ones first,
 * then those with a pass of [SatSubsetParams.minEl] or more in the window (soonest first, voice before APRS before
 * beacons on a tie), then the rest (the radio predicts for itself, so a satellite without a good pass today can still
 * be useful tomorrow). Without a position the order is pins, then voice, APRS and beacon satellites as listed.
 */
object SatSubset {
    const val RADIO_MAX = 32

    fun select(all: List<Satellite>, obs: Observer?, now: Long, p: SatSubsetParams, pins: Set<Int>): SatSubsetResult {
        val cap = p.maxCount.coerceIn(0, RADIO_MAX)
        val first = HashMap<Int, SatPass>()
        if (obs != null) for (s in all) {
            PassPredictor.passes(s.elements, obs, now, p.spanH * 3600L, p.minEl).firstOrNull()?.let { first[s.norad] = it }
        }
        val kindRank = { s: Satellite -> s.transponders.minOf { it.kind.code } }
        val pinned = all.filter { it.norad in pins }.sortedBy { first[it.norad]?.aos ?: Long.MAX_VALUE }
        val rest = all.filter { it.norad !in pins }
        val passing = rest.filter { it.norad in first }.sortedWith(compareBy({ first[it.norad]!!.aos }, kindRank))
        val others = rest.filter { it.norad !in first }.sortedWith(compareBy(kindRank))
        val chosen = (pinned + passing + others).take(cap)
        val reason = when {
            obs == null -> "No position yet: chosen by pins and transponder kind. The radio predicts its own passes once it has a GPS fix."
            all.size <= cap -> "All ${all.size} usable satellites fit."
            else -> "${chosen.size} of ${all.size} usable satellites: pinned first, then the soonest passes of ${p.minEl.toInt()} degrees or more in ${p.spanH} h."
        }
        return SatSubsetResult(chosen, first, reason)
    }
}
