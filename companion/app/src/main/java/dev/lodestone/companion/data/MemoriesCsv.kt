// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.ChannelRecord
import java.util.Locale

/**
 * The radio's memories as a CHIRP-compatible CSV, one row per channel.
 *
 * CHIRP's generic CSV column names are used (Location, Name, Frequency, Duplex, Offset, Tone, rToneFreq,
 * cToneFreq, Mode, Comment), so a file CHIRP writes can be read here and a file written here loads in CHIRP.
 * The values are the radio's own: Location is the terminal's 1-based channel number, 1..ChannelRecord.MAX_CHANNELS;
 * Frequency is MHz with six decimals, exact in the radio's integer 10 Hz; the tones are CTCSS in tenths of a hertz,
 * written as CHIRP's one-decimal hertz. Duplex "off" is the radio's receive-only flag, and Duplex "split" carries the
 * transmit frequency in Offset. DCS is not carried: a row that asks for it is reported, never guessed.
 *
 * Pure and Android-free, like the rest of data/.
 */
data class MemoryChannel(
    /** The terminal's channel number, 1..ChannelRecord.MAX_CHANNELS (CHIRP's Location). */
    val number: Int,
    val name: String = "",
    /** Receive frequency in integer 10 Hz units. */
    val rx10Hz: Long,
    /** Transmit frequency in integer 10 Hz units; equal to [rx10Hz] unless [split]. */
    val tx10Hz: Long = rx10Hz,
    /** True when [tx10Hz] is a frequency of its own (CHIRP's "split"), not an offset from receive. */
    val split: Boolean = false,
    /** True when the radio will not transmit on this channel (CHIRP's Duplex "off"). */
    val rxOnly: Boolean = false,
    /** One of the radio's eight modes: FM, NFM, AM, USB, LSB, CW, WFM, NAM. */
    val mode: String = "FM",
    /** Receive CTCSS in tenths of a hertz, 0 when off. */
    val rxToneTenths: Int = 0,
    /** Transmit CTCSS in tenths of a hertz, 0 when off. */
    val txToneTenths: Int = 0,
    val comment: String = "",
)

/** What [MemoriesCsv.parse] read: the channels it accepted, and one line-numbered problem per row it refused. */
data class MemoriesCsvResult(val channels: List<MemoryChannel>, val problems: List<String>)

object MemoriesCsv {
    const val HEADER = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,Mode,Comment"

    /** The radio's eight modes (ferrite-app slot::MODES); CHIRP uses the same words. */
    private val MODES = setOf("FM", "NFM", "AM", "USB", "LSB", "CW", "WFM", "NAM")

    /** The whole list as a CSV file: the header, then one row per channel in order. */
    fun write(channels: List<MemoryChannel>): String = buildString {
        appendLine(HEADER)
        for (c in channels) {
            append(c.number).append(',')
            append(quoted(c.name)).append(',')
            append(mhz(c.rx10Hz)).append(',')
            append(duplex(c)).append(',')
            append(offset(c)).append(',')
            append(toneMode(c)).append(',')
            append(toneHz(c.txToneTenths)).append(',')
            append(toneHz(c.rxToneTenths)).append(',')
            append(c.mode).append(',')
            append(quoted(c.comment))
            appendLine()
        }
    }

    /**
     * Reads a memories CSV. Columns are found by their header names; any other column is ignored. A row that cannot
     * be read is reported as "Line N: ..." and skipped, never rounded, clipped or guessed. The file as a whole is
     * refused only when it has no Location and Frequency columns.
     */
    fun parse(text: String): MemoriesCsvResult {
        val rows = ChirpCsv.splitCsv(text)
        if (rows.isEmpty()) return MemoriesCsvResult(emptyList(), listOf("The file is empty."))
        val header = rows[0].map { it.trim().lowercase(Locale.US) }
        val indexes = header.withIndex().associate { it.value to it.index }
        fun col(vararg names: String): Int? = names.firstNotNullOfOrNull { indexes[it] }
        val cLocation = col("location", "channel", "number")
        val cName = col("name")
        val cFrequency = col("frequency", "freq", "rx")
        val cDuplex = col("duplex")
        val cOffset = col("offset")
        val cTone = col("tone")
        val cRtone = col("rtonefreq", "tx tone")
        val cCtone = col("ctonefreq", "rx tone")
        val cMode = col("mode")
        val cComment = col("comment")
        if (cLocation == null || cFrequency == null) {
            return MemoriesCsvResult(emptyList(), listOf("The header needs Location and Frequency columns: this is not a memories CSV."))
        }
        val out = ArrayList<MemoryChannel>()
        val problems = ArrayList<String>()
        for ((i, row) in rows.drop(1).withIndex()) {
            val line = i + 2
            if (row.all { it.isBlank() }) continue
            fun field(c: Int?): String = c?.let { row.getOrNull(it)?.trim() } ?: ""

            val number = field(cLocation).toIntOrNull()
            if (number == null || number !in 1..ChannelRecord.MAX_CHANNELS) {
                problems += "Line $line: channel number \"${field(cLocation)}\" is not 1 to ${ChannelRecord.MAX_CHANNELS}."
                continue
            }
            val rx = freq10(field(cFrequency))
            if (rx == null) {
                problems += "Line $line: frequency \"${field(cFrequency)}\" is not a frequency exact to 10 Hz."
                continue
            }
            val name = field(cName)
            if (!ChannelRecord.printableName(name)) {
                problems += "Line $line: name \"${name}\" is not printable ASCII, 16 bytes at most, with no trailing space."
                continue
            }
            val duplex = field(cDuplex).lowercase(Locale.US)
            if (duplex !in setOf("", "+", "-", "split", "off")) {
                problems += "Line $line: duplex \"${field(cDuplex)}\" is not blank, +, -, split or off."
                continue
            }
            val offset = if (field(cOffset).isEmpty()) 0L else freq10(field(cOffset))
            if (offset == null) {
                problems += "Line $line: offset \"${field(cOffset)}\" is not a frequency exact to 10 Hz."
                continue
            }
            val mode = field(cMode).uppercase(Locale.US).ifBlank { "FM" }
            if (mode !in MODES) {
                problems += "Line $line: mode \"${field(cMode)}\" is not one of ${MODES.sorted().joinToString(", ")}."
                continue
            }
            val rToneT = toneTenths(field(cRtone))
            val cToneT = toneTenths(field(cCtone))
            if (rToneT == null || cToneT == null) {
                problems += "Line $line: a CTCSS tone is not in 60.0 to 260.0 Hz."
                continue
            }
            val toneWord = field(cTone)
            val (rxTone, txTone) = when (toneWord) {
                "" -> 0 to 0
                "Tone" -> 0 to rToneT
                "TSQL" -> if (field(cCtone).isEmpty()) rToneT to rToneT else cToneT to cToneT
                "Cross" -> cToneT to rToneT
                "DTCS" -> {
                    problems += "Line $line: DCS is not carried by this CSV; use a CTCSS tone or leave the tone blank."
                    continue
                }
                else -> {
                    problems += "Line $line: tone \"$toneWord\" is not blank, Tone, TSQL, Cross or DTCS."
                    continue
                }
            }
            val tx = when (duplex) {
                "off" -> rx
                "split" -> offset
                "+" -> rx + offset
                "-" -> rx - offset
                else -> rx
            }
            if (tx !in 0..0xFFFF_FFFFL) {
                problems += "Line $line: transmit frequency is outside the radio's 32-bit range."
                continue
            }
            out += MemoryChannel(
                number = number, name = name, rx10Hz = rx, tx10Hz = tx,
                split = duplex == "split", rxOnly = duplex == "off",
                mode = mode, rxToneTenths = rxTone, txToneTenths = txTone, comment = field(cComment),
            )
        }
        return MemoriesCsvResult(out, problems)
    }

    /** CHIRP's Duplex word: "off" receive-only, "split" a transmit frequency of its own, "+"/"-" an offset, else simplex. */
    private fun duplex(c: MemoryChannel): String = when {
        c.rxOnly -> "off"
        c.split -> "split"
        c.tx10Hz > c.rx10Hz -> "+"
        c.tx10Hz < c.rx10Hz -> "-"
        else -> ""
    }

    /** CHIRP's Offset: the transmit frequency for a split, the offset magnitude for + and -, else zero. */
    private fun offset(c: MemoryChannel): String = when {
        c.split -> mhz(c.tx10Hz)
        c.tx10Hz > c.rx10Hz -> mhz(c.tx10Hz - c.rx10Hz)
        c.tx10Hz < c.rx10Hz -> mhz(c.rx10Hz - c.tx10Hz)
        else -> mhz(0)
    }

    /** CHIRP's Tone word from the two CTCSS directions: blank, Tone (transmit only), TSQL (both the same) or Cross. */
    private fun toneMode(c: MemoryChannel): String = when {
        c.txToneTenths == 0 && c.rxToneTenths == 0 -> ""
        c.txToneTenths != 0 && c.rxToneTenths == 0 -> "Tone"
        c.txToneTenths == c.rxToneTenths -> "TSQL"
        else -> "Cross"
    }

    /** MHz with six decimals, exact for the radio's integer 10 Hz (one unit is 10 micro-MHz). */
    private fun mhz(v: Long): String {
        val micro = v * 10
        return String.format(Locale.US, "%d.%06d", micro / 1_000_000, micro % 1_000_000)
    }

    /** CHIRP's tone column: one decimal hertz, blank when off. */
    private fun toneHz(tenths: Int): String =
        if (tenths == 0) "" else String.format(Locale.US, "%d.%d", tenths / 10, tenths % 10)

    /** MHz text to integer 10 Hz, exact: null when the text is not a frequency on a whole 10 Hz step. */
    private fun freq10(text: String): Long? {
        val t = text.trim()
        if (!Regex("[0-9]+(?:\\.[0-9]+)?").matches(t)) return null
        val parts = t.split('.', limit = 2)
        val whole = parts[0].toLongOrNull() ?: return null
        val frac = parts.getOrElse(1) { "" }
        if (frac.length > 5 && frac.drop(5).any { it != '0' }) return null
        val v = whole * 100_000L + frac.take(5).padEnd(5, '0').toLong()
        return if (v in 0..0xFFFF_FFFFL) v else null
    }

    /** CHIRP's one-decimal CTCSS hertz to tenths: 0 when blank or zero, null when outside 60.0 to 260.0 Hz. */
    private fun toneTenths(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty() || t == "0" || t == "0.0") return 0
        if (!Regex("[0-9]+(?:\\.[0-9])?").matches(t)) return null
        val parts = t.split('.', limit = 2)
        val whole = parts[0].toIntOrNull() ?: return null
        val frac = parts.getOrElse(1) { "0" }
        val tenths = whole * 10 + frac.toInt()
        return if (tenths in 600..2600) tenths else null
    }

    /** A CSV field: quoted only when it holds a comma, a quote or a line break, with quotes doubled. */
    private fun quoted(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
