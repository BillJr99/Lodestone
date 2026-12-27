// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** An HTTP failure with its status, so the updater can explain it. */
class HttpStatusException(val code: Int) : IOException("HTTP $code")

/** The updater's network, behind an interface so the tests use a fake and never touch the network. */
interface UpdateHttp {
    /** GET [url] as text (the release JSON, SHA256SUMS). [token] goes only where [tokenAllowedFor] says. */
    fun getText(url: String, userAgent: String, token: String?, accept: String, maxBytes: Long): String

    /** GET [url] into [dest] with progress; stops when [cancelled] says so. Asset downloads redirect to a signed URL. */
    fun download(url: String, userAgent: String, token: String?, dest: File, expectedSize: Long, progress: (Long) -> Unit, cancelled: () -> Boolean)
}

/**
 * HTTPS only. The access token is sent as a bearer header only to https://api.github.com/ and never follows a
 * redirect: GitHub answers an asset request with a redirect to a signed download address on another host, which
 * is fetched without the token. Redirects are followed by hand, at most five, HTTPS only.
 */
class HttpsUpdateHttp : UpdateHttp {
    override fun getText(url: String, userAgent: String, token: String?, accept: String, maxBytes: Long): String {
        val c = open(url, userAgent, token, accept)
        try {
            val len = c.contentLengthLong
            if (len > maxBytes) throw IOException("The answer is bigger than expected.")
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(8192)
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

    override fun download(url: String, userAgent: String, token: String?, dest: File, expectedSize: Long, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        val c = open(url, userAgent, token, "application/octet-stream")
        try {
            var total = 0L
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (cancelled()) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > expectedSize) throw IOException("The download is bigger than the release lists.")
                        out.write(buf, 0, n)
                        progress(total)
                    }
                }
            }
        } finally { c.disconnect() }
    }

    private fun open(start: String, userAgent: String, token: String?, accept: String): HttpURLConnection {
        var url = start
        repeat(6) {
            require(url.startsWith("https://")) { "Only HTTPS addresses are used." }
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Accept", accept)
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (token != null && tokenAllowedFor(url)) c.setRequestProperty("Authorization", "Bearer $token")
            val code = c.responseCode
            if (code in 300..399) {
                val next = c.getHeaderField("Location") ?: throw IOException("A redirect with no address.")
                c.disconnect()
                url = URL(URL(url), next).toString()
                return@repeat
            }
            if (code !in 200..299) { c.disconnect(); throw HttpStatusException(code) }
            return c
        }
        throw IOException("Too many redirects.")
    }
}
