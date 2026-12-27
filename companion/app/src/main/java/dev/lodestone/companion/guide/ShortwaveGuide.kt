// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.guide

import dev.lodestone.companion.data.ChirpCsv
import java.util.Locale
import kotlin.math.roundToLong

/**
 * The shortwave guide: which station is likely on the radio's current frequency.
 *
 * The table is only two built-in US government time stations, WWV and WWVH (the frequencies are NIST's,
 * cited in README), plus a CSV the user imports. Nothing is downloaded and no third-party schedule is
 * bundled. The frequency comes from the radio's own counter readback; the app only reads it, never tunes.
 *
 * A row is `freq_khz,start_utc_hhmm,end_utc_hhmm,station`. The window is half open `[start, end)`; when
 * `end <= start` it crosses midnight. Pure and Android-free, like the rest of data/ and guide/.
 */
data class GuideRow(
    /** The station's frequency in kHz. */
    val freqKhz: Long,
    /** The window's start, minutes from 00:00 UTC. */
    val startMin: Int,
    /** The window's end, minutes from 00:00 UTC; at or below [startMin] the window crosses midnight. */
    val endMin: Int,
    val station: String,
)

/** What [ShortwaveGuide.parse] read: the good rows, how many rows were refused, and the problems. */
data class GuideParseResult(
    val rows: List<GuideRow> = emptyList(),
    val badRows: Int = 0,
    val problems: List<String> = emptyList(),
    /** True when the row cap stopped the read early. */
    val truncated: Boolean = false,
)

/** The screen's imported table and the last import's report. */
data class ShortwaveGuideUi(
    val userRows: List<GuideRow> = emptyList(),
    val problems: List<String> = emptyList(),
    val badRows: Int = 0,
    val fileName: String? = null,
    val truncated: Boolean = false,
)

object ShortwaveGuide {
    /** A CSV larger than this is refused whole; the picker reads at most this plus one byte, so the cap is reached. */
    const val MAX_BYTES = 64 * 1024
    /** The most data rows one CSV may hold; a longer file is read to here and reported as truncated. */
    const val MAX_ROWS = 500
    /** How close the counter frequency must be to a row's frequency, in kHz. */
    const val TOLERANCE_KHZ = 5L
    /** The same tolerance in the counter's native 10 Hz units, so the stated 5 kHz is exact. */
    const val TOLERANCE_10HZ = TOLERANCE_KHZ * 100
    /** The most problems reported back, so a hostile file cannot flood the screen. */
    const val MAX_PROBLEMS = 20

    /**
     * The built-in rows: WWV (Fort Collins, 2.5/5/10/15/20/25 MHz) and WWVH (Kauai, 2.5/5/10/15 MHz),
     * both broadcast 24 hours, so every window is the whole day (00:00 to 00:00, which crosses midnight).
     * Frequencies from the NIST station pages (see README).
     */
    val BUILTIN: List<GuideRow> = listOf(
        GuideRow(2_500, 0, 0, "WWV"),
        GuideRow(5_000, 0, 0, "WWV"),
        GuideRow(10_000, 0, 0, "WWV"),
        GuideRow(15_000, 0, 0, "WWV"),
        GuideRow(20_000, 0, 0, "WWV"),
        GuideRow(25_000, 0, 0, "WWV"),
        GuideRow(2_500, 0, 0, "WWVH"),
        GuideRow(5_000, 0, 0, "WWVH"),
        GuideRow(10_000, 0, 0, "WWVH"),
        GuideRow(15_000, 0, 0, "WWVH"),
    )

    /** True when [minute] (minutes from 00:00 UTC) is in the half-open window `[start, end)`. */
    fun contains(start: Int, end: Int, minute: Int): Boolean =
        if (end <= start) minute >= start || minute < end else minute >= start && minute < end

    /**
     * The likely station at [freqKhz] and [minute]: the in-window row nearest the frequency within
     * [TOLERANCE_KHZ], or null. A row whose window does not contain the minute never matches.
     */
    fun match(rows: List<GuideRow>, freqKhz: Long, minute: Int): GuideRow? = match10Hz(rows, khz10(freqKhz), minute)

    /**
     * [match] in the counter's own 10 Hz units, so the counter's reading is compared exactly and a
     * reading of 10.00599 MHz is 5.99 kHz off a 10 MHz row, outside the stated 5 kHz tolerance.
     */
    fun match10Hz(rows: List<GuideRow>, freq10Hz: Long, minute: Int): GuideRow? = rows
        .filter { contains(it.startMin, it.endMin, minute) && delta10Hz(it.freqKhz, freq10Hz) <= TOLERANCE_10HZ }
        .minByOrNull { delta10Hz(it.freqKhz, freq10Hz) }

    /** [khz] in 10 Hz units, saturating at the ends of Long instead of wrapping. */
    private fun khz10(khz: Long): Long = when {
        khz > Long.MAX_VALUE / 100 -> Long.MAX_VALUE
        khz < Long.MIN_VALUE / 100 -> Long.MIN_VALUE
        else -> khz * 100
    }

    /** The absolute difference in 10 Hz units that saturates instead of wrapping, for hostile frequencies near Long's ends. */
    private fun delta10Hz(aKhz: Long, b10Hz: Long): Long {
        val a = khz10(aKhz)
        val d = if (a >= b10Hz) a - b10Hz else b10Hz - a
        return if (d < 0) Long.MAX_VALUE else d
    }

    /**
     * Reads a guide CSV. Columns are found by their header names; extra columns are ignored. A row that
     * cannot be read is counted and skipped, never fatal. A file over [MAX_BYTES] is refused whole; a file
     * with more than [MAX_ROWS] data rows is read to the cap and reported as truncated.
     */
    fun parse(raw: String): GuideParseResult {
        val problems = ArrayList<String>()
        val text = raw.removePrefix("\uFEFF")
        if (text.length != raw.length && problems.size < MAX_PROBLEMS) {
            problems += "The file begins with a byte-order mark; it was ignored."
        }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return GuideParseResult(problems = listOf("The file is larger than ${MAX_BYTES / 1024} KB; nothing was imported."))
        }
        val rows = ChirpCsv.splitCsv(text)
        if (rows.isEmpty()) return GuideParseResult(problems = listOf("The file is empty."))
        val header = rows[0].map { it.trim().lowercase(Locale.US) }
        val indexes = header.withIndex().associate { it.value to it.index }
        val cFreq = indexes["freq_khz"]
        val cStart = indexes["start_utc_hhmm"]
        val cEnd = indexes["end_utc_hhmm"]
        val cStation = indexes["station"]
        if (cFreq == null || cStart == null || cEnd == null || cStation == null) {
            return GuideParseResult(
                problems = listOf("The header needs freq_khz, start_utc_hhmm, end_utc_hhmm and station columns."),
            )
        }
        val out = ArrayList<GuideRow>()
        var bad = 0
        var truncated = false
        val data = rows.drop(1)
        for ((i, row) in data.withIndex()) {
            val line = i + 2
            if (row.all { it.isBlank() }) continue
            fun field(c: Int?): String = c?.let { row.getOrNull(it)?.trim() } ?: ""

            val freq = field(cFreq).toDoubleOrNull()
            if (freq == null || freq <= 0.0 || !freq.isFinite()) {
                bad++; if (problems.size < MAX_PROBLEMS) problems += "Line $line: frequency \"${field(cFreq)}\" is not a positive number of kHz."
                continue
            }
            val start = parseHhmm(field(cStart))
            val end = parseHhmm(field(cEnd))
            if (start == null || end == null) {
                bad++; if (problems.size < MAX_PROBLEMS) problems += "Line $line: start \"${field(cStart)}\" or end \"${field(cEnd)}\" is not HHMM."
                continue
            }
            val station = field(cStation)
            if (station.isBlank()) {
                bad++; if (problems.size < MAX_PROBLEMS) problems += "Line $line: the station is blank."
                continue
            }
            if (out.size >= MAX_ROWS) { truncated = true; break }
            out += GuideRow(freq.roundToLong(), start, end, station.take(40))
        }
        if (truncated && problems.size < MAX_PROBLEMS) {
            problems += "The file has more than $MAX_ROWS rows; only the first $MAX_ROWS were imported."
        }
        return GuideParseResult(out, bad, problems, truncated)
    }

    /** `HHMM` or `HH:MM` to minutes from 00:00, or null when it is not a time of day. */
    private fun parseHhmm(text: String): Int? {
        val t = text.trim().removeSuffix("Z")
        val m = Regex("^(\\d{1,2}):?(\\d{2})$").find(t) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        return if (h in 0..23 && min in 0..59) h * 60 + min else null
    }

    /**
     * Reads at most [limit] bytes from [stream] and decodes them as UTF-8. The picker passes
     * [MAX_BYTES] + 1, so a file over the cap reaches [parse] and is refused whole instead of being
     * silently truncated.
     */
    fun readCapped(stream: java.io.InputStream, limit: Int): String {
        val buffer = ByteArray(limit)
        var n = 0
        while (n < buffer.size) {
            val r = stream.read(buffer, n, buffer.size - n)
            if (r < 0) break
            n += r
        }
        return String(buffer, 0, n, Charsets.UTF_8)
    }
}
