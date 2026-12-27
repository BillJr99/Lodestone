// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

sealed interface NearbyFetchResult {
    data class Success(val rows: List<NearbyListing>, val fetchedAt: Instant) : NearbyFetchResult
    data class Refused(val retryAt: Instant) : NearbyFetchResult
    data object Failed : NearbyFetchResult
}

internal data class NearbySourceResponse(
    val status: Int,
    val retryAfter: String? = null,
    val date: String? = null,
    val age: String? = null,
    val body: ByteArray = byteArrayOf(),
)

/** Deliberate foreground fetch. The provider's no-cache response has no validators. */
class NearbySource internal constructor(
    private val now: () -> Instant,
    private val nextAttempt: () -> Instant,
    private val saveNextAttempt: (Instant) -> Boolean,
    private val transport: () -> NearbySourceResponse,
) {
    suspend fun fetchOnTap(): NearbyFetchResult = withContext(Dispatchers.IO) { fetch() }

    private fun fetch(): NearbyFetchResult {
        synchronized(attemptLock) {
            val started = now()
            val retryAt = nextAttempt()
            if (started < retryAt || fetching) return NearbyFetchResult.Refused(maxOf(started, retryAt))
            if (!saveNextAttempt(started.plus(attemptInterval))) return NearbyFetchResult.Failed
            fetching = true
        }
        try {
            val response = transport()
            val received = now()
            val retryAfter = retryTime(response.retryAfter, received)
            if (retryAfter != null && retryAfter > nextAttempt() && !saveNextAttempt(retryAfter)) {
                return NearbyFetchResult.Failed
            }
            if (response.status != 200 || response.body.size > MAX_BODY_BYTES) return NearbyFetchResult.Failed
            val age = response.age?.let {
                it.toLongOrNull()?.takeIf { seconds -> seconds in 0..maxSnapshotAge.seconds }
                    ?: return NearbyFetchResult.Failed
            } ?: 0
            val date = response.date?.let { httpDate(it) ?: return NearbyFetchResult.Failed } ?: received
            val oldest = minOf(received.minusSeconds(age), date)
            if (oldest.plus(maxSnapshotAge) <= received) return NearbyFetchResult.Failed
            val rows = parseSnapshot(response.body.decodeToString(throwOnInvalidSequence = true), oldest)
            return NearbyFetchResult.Success(rows, oldest)
        } catch (_: IOException) {
            return NearbyFetchResult.Failed
        } catch (_: JSONException) {
            return NearbyFetchResult.Failed
        } finally {
            synchronized(attemptLock) { fetching = false }
        }
    }

    companion object {
        private const val ENDPOINT = "https://hearham.com/api/repeaters/v1"
        internal const val MAX_BODY_BYTES = 25_000_000
        private const val MAX_ROWS = 50_000
        private val attemptInterval = Duration.ofHours(24)
        private val maxSnapshotAge = Duration.ofDays(7)
        private val attemptLock = Any()

        // Android creates one provider per app process. Reserve the attempt before doing any I/O.
        private var fetching = false

        fun create(context: Context): NearbySource {
            val prefs = context.applicationContext.getSharedPreferences("nearby_hearham_v1", Context.MODE_PRIVATE)
            return NearbySource(
                now = Instant::now,
                nextAttempt = { Instant.ofEpochMilli(prefs.getLong("next_attempt_ms", 0)) },
                saveNextAttempt = { prefs.edit().putLong("next_attempt_ms", it.toEpochMilli()).commit() },
                transport = ::request,
            )
        }

        private fun request(): NearbySourceResponse {
            val connection = URL(ENDPOINT).openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Cache-Control", "no-cache, no-store")
                val status = connection.responseCode
                val retryAfter = connection.getHeaderField("Retry-After")
                if (status != 200) return NearbySourceResponse(status, retryAfter)
                if (connection.contentType?.substringBefore(';')?.trim()?.equals("application/json", true) != true ||
                    connection.contentLengthLong > MAX_BODY_BYTES
                ) throw IOException("Invalid HearHam response")
                return NearbySourceResponse(
                    status,
                    retryAfter,
                    connection.getHeaderField("Date"),
                    connection.getHeaderField("Age"),
                    connection.inputStream.use(::readBody),
                )
            } finally {
                connection.disconnect()
            }
        }

        internal fun readBody(stream: InputStream, limit: Int = MAX_BODY_BYTES): ByteArray {
            val started = System.nanoTime()
            val buffer = ByteArray(8_192)
            val output = ByteArrayOutputStream()
            var count = stream.read(buffer)
            while (count != -1) {
                if (output.size() + count > limit || System.nanoTime() - started > 45_000_000_000L) {
                    throw IOException("HearHam response exceeded limit")
                }
                output.write(buffer, 0, count)
                count = stream.read(buffer)
            }
            return output.toByteArray()
        }

        private fun retryTime(value: String?, received: Instant): Instant? {
            val header = value?.trim() ?: return null
            val seconds = header.toLongOrNull()
            if (seconds != null) {
                if (seconds < 0) return null
                val limit = Long.MAX_VALUE / 1000 - received.epochSecond - 1
                return received.plusSeconds(minOf(seconds, limit))
            }
            return httpDate(header)
        }

        private fun httpDate(value: String): Instant? = try {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        } catch (_: DateTimeParseException) {
            null
        }

        private fun parseSnapshot(text: String, received: Instant): List<NearbyListing> {
            val tokener = JSONTokener(text)
            val array = tokener.nextValue() as? JSONArray ?: throw JSONException("Expected a listing array")
            if (array.length() !in 1..MAX_ROWS || tokener.nextClean() != '\u0000') {
                throw JSONException("Invalid listing array")
            }
            return buildList {
                for (i in 0 until array.length()) {
                    val row = array.optJSONObject(i) ?: throw JSONException("Expected a listing object")
                    if (!row.has("id") || !row.has("frequency") || !row.has("restriction")) {
                        throw JSONException("Missing listing fields")
                    }
                    row.toListing(received)?.let(::add)
                }
            }.takeIf { it.isNotEmpty() } ?: throw JSONException("No usable US listings")
        }

        private fun JSONObject.toListing(received: Instant): NearbyListing? {
            val id = opt("id").toString().toLongOrNull()?.takeIf { it > 0 } ?: return null
            val lat = (opt("latitude") as? Number)?.toDouble() ?: return null
            val lon = (opt("longitude") as? Number)?.toDouble() ?: return null
            if (!isUs(text("city"), lat, lon)) return null
            val rx = opt("frequency").toString().toLongOrNull()?.takeIf { it in 1..450_000_000 } ?: return null
            val offset = opt("offset").toString().toLongOrNull()?.takeIf { it in -450_000_000..450_000_000 } ?: return null
            val restriction = opt("restriction")
            val access = when {
                restriction !is String -> "restricted"
                restriction.isBlank() -> ""
                restriction.trim().equals("open", ignoreCase = true) -> "open"
                else -> "restricted"
            }
            return NearbyListing(
                sourceId = id.toString(),
                name = text("callsign").ifBlank { rx.toString() }.take(16),
                country = "US",
                latitude = lat,
                longitude = lon,
                asOf = received.atOffset(ZoneOffset.UTC).toLocalDate(),
                access = access,
                status = if (opt("operational").toString() == "1") "operating" else "",
                rxMhz = mhz(rx),
                txMhz = mhz(rx + offset),
                duplex = "",
                offsetMhz = "",
                mode = text("mode"),
                rxTone = text("decode"),
                txTone = text("encode"),
            )
        }

        private fun JSONObject.text(name: String) = (opt(name) as? String).orEmpty().trim()

        private fun mhz(hz: Long): String = BigDecimal.valueOf(hz, 6).stripTrailingZeros().toPlainString()

        private val contiguousStates = (
            "AL AR AZ CA CO CT DC DE FL GA IA ID IL IN KS KY LA MA MD ME MI MN MO MS MT " +
                "NC ND NE NH NJ NM NV NY OH OK OR PA RI SC SD TN TX UT VA VT WA WI WV WY"
            ).split(' ').toSet()

        private fun isUs(city: String, lat: Double, lon: Double): Boolean =
            when (city.substringAfterLast(',', "").trim().uppercase(Locale.ROOT)) {
                "AK" -> lat in 51.0..72.0 && (lon in -180.0..-129.0 || lon in 172.0..180.0)
                "HI" -> lat in 18.0..23.0 && lon in -161.0..-154.0
                in contiguousStates -> lat in 24.0..50.0 && lon in -125.0..-66.0
                else -> false
            }
    }
}
