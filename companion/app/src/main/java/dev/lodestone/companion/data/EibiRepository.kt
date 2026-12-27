// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The EiBi download's network, behind an interface so the tests use a fake and never touch the network. */
interface EibiHttp {
    /**
     * GET [url] as text, at most [maxBytes]. Returns the body and whether it came over plain HTTP, which the
     * screen says out loud: the site's certificate is for another host, so HTTPS cannot be verified.
     */
    fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean>
}

/**
 * The EiBi season file. HTTPS is tried first; the site answers with a certificate for `*.evanzo-server.de`, so
 * the handshake fails against `www.eibispace.de` and the same address is fetched over plain HTTP. Nothing is
 * sent but the request itself, and the file is kept on the phone only.
 */
class SeasonHttp(
    private val opener: ((String, String, Long) -> String)? = null,
) : EibiHttp {
    override fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean> {
        val openWith = opener ?: this::open
        val https = url.startsWith("https://")
        if (https) {
            try {
                return openWith(url, userAgent, maxBytes) to false
            } catch (e: javax.net.ssl.SSLException) {
                // Only the certificate failure is the reason to drop to plain HTTP (M2): a
                // timeout, no network or a 404 is reported as the failure it is.
            }
        }
        val plain = if (https) "http://" + url.removePrefix("https://") else url
        return openWith(plain, userAgent, maxBytes) to true
    }

    private fun open(url: String, userAgent: String, maxBytes: Long): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Accept", "text/plain, text/csv, */*")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            if (c.contentLengthLong > maxBytes) throw IOException("The answer is bigger than expected.")
            val bytes = c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException("The answer is bigger than expected.")
                }
                out.toByteArray()
            }
            // The site sends Latin-1; its Content-Type names no charset, so it is assumed here.
            val charset = c.contentType?.substringAfter("charset=", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "ISO-8859-1"
            return String(bytes, charsetFor(charset))
        } finally {
            c.disconnect()
        }
    }

    private fun charsetFor(name: String) = when (name.uppercase()) {
        "UTF-8", "UTF8" -> Charsets.UTF_8
        else -> Charsets.ISO_8859_1
    }
}

/** Where the last good season file is kept on the phone, by name. */
interface EibiCache {
    fun read(name: String): String?
    fun write(name: String, text: String)
}

class MemoryEibiCache : EibiCache {
    val files = HashMap<String, String>()
    override fun read(name: String) = files[name]
    override fun write(name: String, text: String) { files[name] = text }
}

/** Files in [dir]; each write goes to a temporary file first and is renamed over the old one. */
class FileEibiCache(private val dir: File) : EibiCache {
    override fun read(name: String): String? = File(dir, name).takeIf { it.isFile }?.readText()
    override fun write(name: String, text: String) {
        dir.mkdirs()
        val tmp = File.createTempFile("eibi-$name.", ".tmp", dir)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(File(dir, name))) File(dir, name).writeText(text)
        } finally { if (tmp.exists()) tmp.delete() }
    }
}

/**
 * The season file on the phone. A download happens only when the user taps Download; a failed or unreadable
 * download keeps the last good file and says why. Nothing here keys the radio or tunes it.
 */
class EibiRepository(
    private val http: EibiHttp,
    private val cache: EibiCache,
    private val userAgent: String = "Lodestone-Companion",
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    companion object {
        /** The season CSV's directory; the file name follows the date ([Eibi.seasonFile]). */
        const val SEASON_DIR = "https://www.eibispace.de/dx/"
        /**
         * The URL a download of the default clock (`1_767_000_000L`, 2025-12-29) asks for, for a test to
         * assert the file name. It follows [Eibi.seasonFile], so it names the season that date is in.
         */
        val SEASON_URL = SEASON_DIR + Eibi.seasonFile(1_767_000_000L)
        const val MAX_BYTES = 4L * 1024 * 1024
        const val F_SEASON = "eibi-season.csv"
        const val F_META = "eibi-meta.json"
    }

    private val lock = Any()

    @Volatile var state = EibiState()
        private set

    /**
     * True when the file reached the phone over plain HTTP: the site's HTTPS certificate is for another host, so the
     * download falls back. The screen says this, because the schedule then crossed the network without encryption.
     */
    @Volatile var overHttp: Boolean = false
        private set

    /** The season file that is on the phone, so the screen can name it. */
    @Volatile var seasonFile: String? = null
        private set

    /** Reads what the phone kept, so the screen works offline. */
    fun load(): EibiState = synchronized(lock) {
        val text = cache.read(F_SEASON)?.takeIf { it.isNotEmpty() }
        val parsed = text?.let { Eibi.parse(it) } ?: EibiResult()
        val meta = cache.read(F_META)
        overHttp = meta?.contains("\"http\":true") == true
        seasonFile = meta?.let { Regex("\"file\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
        state = EibiState(parsed = parsed, loaded = text != null, overHttp = overHttp, seasonFile = seasonFile, error = null)
        state
    }

    /** Downloads the season file. A short summary for the screen; a bad file leaves the last good one in place. */
    fun download(): String = synchronized(lock) {
        val file = Eibi.seasonFile(clock())
        // The site publishes a new season a few days after it starts, so a 404 (or a file that holds no listing)
        // falls back to the season before, which is still a real schedule, and the screen says which one it got.
        var failure: Exception? = null
        for (candidate in listOf(file, Eibi.previousSeasonFile(file)!!)) {
            try {
                val (text, plain) = http.getText(SEASON_DIR + candidate, userAgent, MAX_BYTES)
                val parsed = Eibi.parse(text)
                if (parsed.stations.isEmpty()) throw IOException("The season file holds no listing that could be read.")
                overHttp = plain
                cache.write(F_SEASON, text)
                cache.write(F_META, "{\"http\":$plain,\"file\":\"$candidate\"}")
                val stale = if (candidate == file) "" else " (the season before: $candidate is not on the site yet)"
                state = EibiState(parsed = parsed, loaded = true, overHttp = plain, seasonFile = candidate, error = null, downloadedAt = clock())
                return "${parsed.stations.size} listings downloaded$stale."
            } catch (e: Exception) {
                failure = e
            }
        }
        state = state.copy(error = "Download failed: ${failure?.message ?: failure?.javaClass?.simpleName}")
        return state.error!!
    }

    /** Imports a file the owner chose. A bad file leaves the last good one in place. */
    fun import(text: String): String = synchronized(lock) {
        return try {
            val parsed = Eibi.parse(text)
            if (parsed.stations.isEmpty()) throw IOException("No listing in this file could be read.")
            cache.write(F_SEASON, text)
            cache.write(F_META, "{\"imported\":true}")
            overHttp = false
            state = EibiState(parsed = parsed, loaded = true, error = null)
            "${parsed.stations.size} listings imported."
        } catch (e: Exception) {
            state = state.copy(error = "Import failed: ${e.message ?: e.javaClass.simpleName}")
            state.error!!
        }
    }

    /** Drops the file and its parsed listings. */
    fun clear() = synchronized(lock) {
        cache.write(F_SEASON, "")
        cache.write(F_META, "")
        overHttp = false
        state = EibiState()
    }
}

/** What the EiBi screen reads. */
data class EibiState(
    val parsed: EibiResult = EibiResult(),
    /** True when a file is on the phone, imported or downloaded. */
    val loaded: Boolean = false,
    /** True when the file came over plain HTTP, which the screen must say. */
    val overHttp: Boolean = false,
    /** The season file on the phone (`sked-B26.csv`), so the screen can name it. */
    val seasonFile: String? = null,
    val error: String? = null,
    val message: String? = null,
    val downloadedAt: Long? = null,
)
