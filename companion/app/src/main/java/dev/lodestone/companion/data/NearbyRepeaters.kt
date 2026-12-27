// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.Geo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Locale

data class ForegroundFix(val latitude: Double, val longitude: Double, val elapsedMs: Long) {
    fun remainingMs(nowMs: Long, maxAgeMs: Long): Long =
        if (elapsedMs in 0..nowMs) (maxAgeMs - (nowMs - elapsedMs)).coerceAtLeast(0) else 0
}

enum class NearbyMode(val label: String) { Fm("FM"), NarrowFm("Narrow FM") }

data class NearbyChannel(
    val rxHz: Long,
    val txHz: Long,
    val mode: NearbyMode,
    val rxToneTenths: Int,
    val txToneTenths: Int,
)

data class NearbyListing(
    val sourceId: String,
    val name: String,
    val country: String,
    val latitude: Double?,
    val longitude: Double?,
    val asOf: LocalDate?,
    val access: String,
    val status: String,
    val rxMhz: String,
    val txMhz: String,
    val duplex: String,
    val offsetMhz: String,
    val mode: String,
    val rxTone: String,
    val txTone: String,
)

data class NearbyCandidate(
    val name: String,
    val sourceId: String,
    val asOf: LocalDate,
    val distanceKm: Double,
    val channel: NearbyChannel,
    val accessUnverified: Boolean = false,
)

enum class NearbyExclusion(val label: String) {
    Country("Outside the US or country missing"),
    Position("Location missing or invalid"),
    Access("Open access not confirmed"),
    Status("Operating status not confirmed"),
    Date("Date missing, invalid or in the future"),
    Stale("Date older than seven days"),
    Mode("Analog FM mode not confirmed"),
    Frequency("Invalid or unsupported frequency pair"),
    Tone("Tone directions missing or unsupported"),
    Range("Farther than 50 km"),
    Duplicate("Duplicate channel parameters"),
}

enum class NearbySourceKind { Csv, HearHam }

data class NearbySnapshot(
    val revision: Long,
    val rows: List<NearbyListing>,
    val source: NearbySourceKind = NearbySourceKind.Csv,
    val fetchedAt: Instant? = null,
)

data class NearbyPreview(
    val sourceRevision: Long,
    val expiresAtMs: Long,
    val candidates: List<NearbyCandidate>,
    val exclusions: Map<NearbyExclusion, Int>,
    val source: NearbySourceKind = NearbySourceKind.Csv,
) {
    fun isCurrent(revision: Long, nowMs: Long): Boolean = sourceRevision == revision && nowMs < expiresAtMs
}

/** The strict projection of the same imported CSV. Legacy imports keep their existing permissive parser. */
object NearbyCsv {
    fun parse(text: String): List<NearbyListing> {
        val rows = ChirpCsv.splitCsv(text, strict = true)
        val header = rows.firstOrNull()?.map { it.trim().lowercase(Locale.ROOT) } ?: return emptyList()
        // A duplicate column is ambiguous. Never pick one of two conflicting assertions.
        if (header.filter { it.isNotEmpty() }.let { it.size != it.toSet().size }) return emptyList()
        val indexes = header.withIndex().associate { it.value to it.index }
        return rows.drop(1).mapIndexedNotNull { i, row ->
            if (row.all { it.isBlank() }) return@mapIndexedNotNull null
            fun field(vararg names: String): String =
                names.firstNotNullOfOrNull { indexes[it] }?.let { row.getOrNull(it)?.trim() }.orEmpty()

            val name = field("name", "callsign")
            val frequency = field("frequency", "freq", "output")
            val (rxTone, txTone) = when {
                "rx tone" in indexes || "tx tone" in indexes -> field("rx tone") to field("tx tone")
                field("tone").equals("None", ignoreCase = true) -> "none" to "none"
                field("tone").equals("Tone", ignoreCase = true) -> "none" to field("rtonefreq")
                field("tone").equals("TSQL", ignoreCase = true) -> field("ctonefreq") to field("ctonefreq")
                else -> "" to ""
            }
            NearbyListing(
                sourceId = field("source id").ifBlank { "CSV row ${i + 2}" },
                name = name.ifBlank { frequency }.take(16),
                country = field("country"),
                latitude = field("latitude", "lat").toDoubleOrNull(),
                longitude = field("longitude", "lon", "long").toDoubleOrNull(),
                asOf = try { LocalDate.parse(field("as of")) } catch (_: DateTimeParseException) { null },
                access = field("access"),
                status = field("status"),
                rxMhz = frequency,
                txMhz = field("tx frequency"),
                duplex = field("duplex"),
                offsetMhz = field("offset"),
                mode = field("mode"),
                rxTone = rxTone,
                txTone = txTone,
            )
        }
    }
}

object NearbySelection {
    const val MAX_FIX_AGE_MS = 60_000L

    fun preview(snapshot: NearbySnapshot, fix: ForegroundFix, nowMs: Long, now: Instant): NearbyPreview? {
        val remaining = fix.remainingMs(nowMs, MAX_FIX_AGE_MS)
        if (remaining == 0L || !validPosition(fix.latitude, fix.longitude)) return null
        val provider = snapshot.source == NearbySourceKind.HearHam
        val sourceDeadline = if (provider) {
            val fetched = snapshot.fetchedAt ?: return null
            if (fetched > now) return null
            fetched.plus(7, ChronoUnit.DAYS).also { if (now >= it) return null }
        } else {
            null
        }
        val restricted = if (provider) snapshot.rows.filter { it.access.isNotBlank() && !it.access.equals("open", ignoreCase = true) }
            else emptyList()
        val restrictedIds = restricted.mapTo(mutableSetOf()) { it.sourceId }
        val restrictedChannels = restricted.mapNotNullTo(mutableSetOf(), ::channel)
        val exclusions = sortedMapOf<NearbyExclusion, Int>()
        fun exclude(why: NearbyExclusion) { exclusions.merge(why, 1, Int::plus) }
        val ranked = snapshot.rows.mapNotNull { row ->
            val pair = channel(row)
            val why = if (row.sourceId in restrictedIds || pair in restrictedChannels) NearbyExclusion.Access
                else exclusion(row, now, provider)
            if (why != null) {
                exclude(why)
                return@mapNotNull null
            }
            val distance = Geo.distanceKm(fix.latitude, fix.longitude, row.latitude!!, row.longitude!!)
            if (distance > 50.0) {
                exclude(NearbyExclusion.Range)
                return@mapNotNull null
            }
            NearbyCandidate(row.name, row.sourceId, row.asOf!!, distance, checkNotNull(pair), provider && row.access.isBlank())
        }.sortedWith(compareBy({ it.distanceKm }, { it.channel.rxHz }, { it.name }, { it.sourceId },
            { it.channel.txHz }, { it.channel.mode }, { it.channel.rxToneTenths }, { it.channel.txToneTenths }))

        val seen = mutableSetOf<NearbyChannel>()
        val candidates = ranked.filter {
            val fresh = seen.add(it.channel)
            if (!fresh) exclude(NearbyExclusion.Duplicate)
            fresh
        }.take(5)
        val expiry = sourceDeadline ?: candidates.minOfOrNull { expiry(it.asOf) }
        val sourceExpiryMs = expiry?.let { it.toEpochMilli() - now.toEpochMilli() } ?: remaining
        return NearbyPreview(snapshot.revision, nowMs + minOf(remaining, sourceExpiryMs), candidates, exclusions, snapshot.source)
    }

    private fun expiry(date: LocalDate): Instant = date.atStartOfDay().toInstant(ZoneOffset.UTC).plus(7, ChronoUnit.DAYS)

    private fun exclusion(row: NearbyListing, now: Instant, provider: Boolean): NearbyExclusion? = when {
        row.country.uppercase(Locale.ROOT) !in setOf("US", "USA", "UNITED STATES") -> NearbyExclusion.Country
        !validPosition(row.latitude, row.longitude) -> NearbyExclusion.Position
        !row.access.equals("open", ignoreCase = true) && !(provider && row.access.isBlank()) -> NearbyExclusion.Access
        !row.status.equals("operating", ignoreCase = true) -> NearbyExclusion.Status
        row.asOf == null || row.asOf.isAfter(now.atOffset(ZoneOffset.UTC).toLocalDate()) -> NearbyExclusion.Date
        !provider && now >= expiry(row.asOf) -> NearbyExclusion.Stale
        mode(row.mode) == null -> NearbyExclusion.Mode
        frequencyPair(row) == null -> NearbyExclusion.Frequency
        tone(row.rxTone) == null || tone(row.txTone) == null -> NearbyExclusion.Tone
        else -> null
    }

    private fun validPosition(lat: Double?, lon: Double?): Boolean =
        lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0)

    private fun channel(row: NearbyListing): NearbyChannel? {
        val (rx, tx) = frequencyPair(row) ?: return null
        return NearbyChannel(rx, tx, mode(row.mode) ?: return null,
            tone(row.rxTone) ?: return null, tone(row.txTone) ?: return null)
    }

    private fun mode(text: String): NearbyMode? = when (text.uppercase(Locale.ROOT)) {
        "FM" -> NearbyMode.Fm
        "NFM", "NARROW FM" -> NearbyMode.NarrowFm
        else -> null
    }

    private fun frequencyPair(row: NearbyListing): Pair<Long, Long>? {
        val rx = fixed(row.rxMhz, 6)?.takeIf(::inUsBand) ?: return null
        val tx = when (row.duplex) {
            "+", "-", "split" -> {
                val offset = fixed(row.offsetMhz, 6)?.takeIf { it in 1..450_000_000L } ?: return null
                when (row.duplex) { "+" -> rx + offset; "-" -> rx - offset; else -> offset }
            }
            "" -> fixed(row.txMhz, 6) ?: return null
            else -> return null
        }
        if (row.txMhz.isNotBlank() && fixed(row.txMhz, 6) != tx) return null
        return (rx to tx).takeIf {
            rx != tx && inUsBand(tx) && (rx < 148_000_000L) == (tx < 148_000_000L)
                && rx % 10L == 0L && tx % 10L == 0L
        }
    }

    // Firmware US bands (txplan.rs) are half-open. M1 has no authoritative radio region or calibration checks.
    private fun inUsBand(hz: Long): Boolean = hz in 144_000_000L until 148_000_000L ||
        hz in 420_000_000L until 450_000_000L

    private fun tone(text: String): Int? {
        if (text.equals("none", ignoreCase = true)) return 0
        return fixed(text, 1)?.takeIf { it in 600..2600 }?.toInt()
    }

    private val decimal = Regex("[0-9]+(?:\\.[0-9]+)?")

    private fun fixed(text: String, scale: Int): Long? {
        if (text.length > 24 || !decimal.matches(text)) return null
        return try { text.toBigDecimal().movePointRight(scale).longValueExact() } catch (_: ArithmeticException) { null }
    }
}
