// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * The frequency counter and tone-search results the radio sends as its screen text (the UI
 * readback's `counter` and `tsearch` lines, LINK-19). The radio measures; the app only reads.
 */
data class CounterResult(
    /** The strongest nearby frequency in 10 Hz, 0 while listening. */
    val freq10Hz: Long,
    /** The level as the radio's S-meter text ("S9", "+10"), empty while listening. */
    val signal: String,
    /** The meter's lit segments, 0 to 20. */
    val meter: Int,
    /** True while the reading is live, false for the last hit. */
    val live: Boolean,
    /** True while the reading is held. */
    val hold: Boolean,
)

data class ToneSearchResult(
    /** The slot letter the search runs on. */
    val slot: String,
    /** The tone found ("T 100.0", "D023N"), empty while searching. */
    val found: String,
    val open: Boolean,
    /** The slot's level as the radio's S-meter text. */
    val signal: String,
    /** True while the radio asks whether to set the TX tone too. */
    val askTx: Boolean,
    /** The last tones heard, newest first. */
    val hits: List<String>,
)

object ProbeResults {
    /** The `counter` line, or null when the radio's screen is not the counter. */
    fun counter(lines: List<String>): CounterResult? {
        val f = fields(lines.firstOrNull { it.startsWith("counter ") } ?: return null)
        val mhz = f["freq"]?.toDoubleOrNull() ?: return null
        return CounterResult(
            freq10Hz = Math.round(mhz * 100_000),
            signal = f["s"].orEmpty(),
            meter = f["meter"]?.toIntOrNull() ?: 0,
            live = f["live"] == "1",
            hold = f["hold"] == "1",
        )
    }

    /** The `tsearch` line, or null when the radio's screen is not the tone search. */
    fun toneSearch(lines: List<String>): ToneSearchResult? {
        val f = fields(lines.firstOrNull { it.startsWith("tsearch ") } ?: return null)
        val slot = f["slot"] ?: return null
        return ToneSearchResult(
            slot = slot,
            found = f["found"].orEmpty(),
            open = f["open"] == "1",
            signal = f["s"].orEmpty(),
            askTx = f["ask"] == "1",
            hits = (f["hits"].orEmpty()).split(',').filter { it.isNotBlank() },
        )
    }

    /** The `key=value` fields after a UI line's command word; a quoted value keeps its spaces and \" and \\. */
    private fun fields(line: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = line.indexOf(' ')
        if (i < 0) return out
        i++
        while (i < line.length) {
            while (i < line.length && line[i] == ' ') i++
            val eq = line.indexOf('=', i)
            if (eq < 0) break
            val key = line.substring(i, eq)
            i = eq + 1
            if (i < line.length && line[i] == '"') {
                i++
                val sb = StringBuilder()
                while (i < line.length) {
                    val c = line[i++]
                    if (c == '\\' && i < line.length) sb.append(line[i++])
                    else if (c == '"') break
                    else sb.append(c)
                }
                out[key] = sb.toString()
            } else {
                val end = line.indexOf(' ', i).let { if (it < 0) line.length else it }
                out[key] = line.substring(i, end)
                i = end
            }
        }
        return out
    }
}
