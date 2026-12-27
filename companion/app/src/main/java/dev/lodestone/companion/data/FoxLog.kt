// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.time.Instant

/**
 * One fox-hunt reading: the signal level at a GPS fix and the fix's UTC time. The Companion keeps these from the
 * radio's fox-hunt log to plot a bearing and strength map. Pure data, no Android types.
 */
data class FoxReading(
    val level: Int,        // signal level 0..9, as the radio's S-meter reports it
    val lat: Double,       // degrees
    val lon: Double,       // degrees
    val epochMs: Long,     // UTC
)

/**
 * The fox-hunt log's phone-side forms: a GPX track for mapping programs, a CSV that round-trips through the same
 * module, and the pitch map for the level. Every function is pure, so the tests run on the host.
 */
object FoxLog {
    const val LEVEL_MIN = 0
    const val LEVEL_MAX = 9
    const val PITCH_MIN_HZ = 300
    const val PITCH_MAX_HZ = 1800

    /**
     * The level's pitch in Hz: [PITCH_MIN_HZ] at level 0, [PITCH_MAX_HZ] at level [LEVEL_MAX], and strictly higher
     * at every step in between, so a stronger signal always reads as a higher note. Levels outside 0..9 clamp.
     */
    fun pitch(level: Int): Int {
        val s = level.coerceIn(LEVEL_MIN, LEVEL_MAX)
        return PITCH_MIN_HZ + s * (PITCH_MAX_HZ - PITCH_MIN_HZ) / LEVEL_MAX
    }

    /**
     * The readings as a GPX 1.1 track: one `trkpt` per reading, in order, with its latitude and longitude as
     * attributes and its UTC time as an ISO-8601 `<time>`. No readings makes an empty segment, not an invalid file.
     */
    fun gpx(readings: List<FoxReading>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Lodestone Companion\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("<trk><name>Fox hunt</name><trkseg>\n")
        for (r in readings) {
            // A directly built reading at +180 wraps to -180, the GPX 1.1 longitudeType's other endpoint.
            append("<trkpt lat=\"").append(r.lat).append("\" lon=\"").append(if (r.lon == 180.0) -180.0 else r.lon).append("\">")
            append("<time>").append(Instant.ofEpochMilli(r.epochMs)).append("</time>")
            append("</trkpt>\n")
        }
        append("</trkseg></trk>\n")
        append("</gpx>\n")
    }

    /** The readings as CSV: a header, then one `level,lat,lon,epoch_ms` row per reading. */
    fun csv(readings: List<FoxReading>): String = buildString {
        append("level,lat,lon,epoch_ms\n")
        for (r in readings) {
            append(r.level).append(',').append(r.lat).append(',').append(r.lon).append(',').append(r.epochMs).append('\n')
        }
    }

    /**
     * Reads back [csv]: the header, blank lines and malformed rows are skipped, and the rest become readings.
     * `Double.toString` writes the shortest text that reads back as the same double, so a round trip is exact.
     */
    fun parseCsv(text: String): List<FoxReading> {
        val out = ArrayList<FoxReading>()
        for (line in text.lineSequence()) {
            val row = line.trim()
            if (row.isEmpty() || row.startsWith("level,")) continue
            val p = row.split(',')
            if (p.size != 4) continue
            val level = p[0].toIntOrNull() ?: continue
            val lat = p[1].toDoubleOrNull() ?: continue
            val lon = p[2].toDoubleOrNull() ?: continue
            val epochMs = p[3].toLongOrNull() ?: continue
            // A row with a non-finite or out-of-range coordinate is malformed. Keep [-180, 180] inclusive in CSV so
            // csv() -> parseCsv() is an exact round trip; gpx() wraps +180 to -180 for GPX 1.1 longitudeType.
            if (!lat.isFinite() || !lon.isFinite() || lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) continue
            out.add(FoxReading(level, lat, lon, epochMs))
        }
        return out
    }
}
