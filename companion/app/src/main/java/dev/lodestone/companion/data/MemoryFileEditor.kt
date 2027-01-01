// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.ChannelRecord

/**
 * The Lodestone memory file (`zone`/`ch`/`set`/`preset`/`home` lines, as `tools/loadch.py` uploads and the
 * terminal's `dump` writes), edited on the phone.
 *
 * The file is text, so the editor keeps every line it does not understand, byte for byte, and rewrites only the
 * `ch` line of a channel that was edited. Unknown fields (step, squelch, busy lockout, reverse, APRS, hidden,
 * imported, position and any future one) therefore survive an edit of another field, the way the CHIRP driver
 * promises. Nothing here opens a port or writes to a radio.
 *
 * The rules are the converter's (`tools/lodestone/chirp-convert.py`, `tools/chirp/lodestone_rt950.py`): a channel
 * is editable only when its receive frequency is in a US amateur band and, unless it is receive only, its
 * transmit frequency is in the same band. An entry outside them is kept unchanged and reported as not editable,
 * never dropped. An edit that would break a rule is refused with the reason and leaves the line as it was.
 */
object MemoryFileRules {
    /** US amateur bands (FCC Part 97) in integer 10 Hz, both edges in, as the converter lists them. */
    val US_BANDS: List<LongRange> = listOf(
        180_000L..200_000L, 350_000L..400_000L, 700_000L..730_000L,
        1_010_000L..1_015_000L, 1_400_000L..1_435_000L, 1_806_800L..1_816_800L, 2_100_000L..2_145_000L,
        2_489_000L..2_499_000L, 2_800_000L..2_970_000L, 5_000_000L..5_400_000L, 14_400_000L..14_800_000L,
        22_200_000L..22_500_000L, 42_000_000L..45_000_000L, 90_200_000L..92_800_000L, 124_000_000L..130_000_000L,
    )

    /** Below this the radio's HF rules apply (crates/ferrite-app/src/screens/hf.rs). */
    const val HF_TOP = 6_400_000L
    /** The lowest frequency the radio takes FM on, on an HF channel. */
    const val FM_LO = 1_800_000L
    /** A transmit apart from receive must stay in this range (chan.rs). */
    const val TX_LO = 6_400_000L
    const val TX_HI = 100_000_000L

    /** US sub-bands where FM is not a permitted emission (CW only): 50.0-50.1 and 144.0-144.1 MHz. */
    val CW_ONLY: List<LongRange> = listOf(5_000_000L..5_010_000L, 14_400_000L..14_410_000L)

    /** The radio's eight modes (ferrite-app slot::MODES). */
    val MODES = listOf("FM", "NFM", "AM", "USB", "LSB", "CW", "WFM", "NAM")

    /** The modes a channel at or above [HF_TOP] takes (ferrite-app slot::SLOT_MODE_IDS: FM, NFM, AM, NAM, WFM). */
    val NON_HF_MODES = listOf("FM", "NFM", "AM", "NAM", "WFM")

    /** The most zones the radio keeps (crates/ferrite-app/src/chan.rs MAX_ZONES). */
    const val MAX_ZONES = 512

    /** The terminal's line buffer (tools/loadch.py LINE_MAX). */
    const val LINE_MAX = 255

    /** The power words the terminal writes. */
    val POWERS = listOf("low", "mid", "high")

    /** The index of the US band holding [f10Hz], or null when it is outside all of them. */
    fun bandOf(f10Hz: Long): Int? = US_BANDS.indexOfFirst { f10Hz in it }.takeIf { it >= 0 }

    /** MHz text to integer 10 Hz, exact: null when the text is not a frequency on a whole 10 Hz step. */
    fun freq10(text: String): Long? {
        val t = text.trim()
        if (!Regex("[0-9]+(?:\\.[0-9]+)?").matches(t)) return null
        val parts = t.split('.', limit = 2)
        val whole = parts[0].toLongOrNull() ?: return null
        val frac = parts.getOrElse(1) { "" }
        if (frac.length > 5 && frac.drop(5).any { it != '0' }) return null
        val v = whole * 100_000L + frac.take(5).padEnd(5, '0').toLong()
        return if (v in 0..0xFFFF_FFFFL) v else null
    }

    /** Integer 10 Hz to the terminal's five-decimal MHz word. */
    fun mhz5(f10Hz: Long): String = "%d.%05d".format(java.util.Locale.US, f10Hz / 100_000, f10Hz % 100_000)

    /** A terminal tone word: `off`, a CTCSS `100.0`, or a DCS `D023N`/`D023I`. */
    fun toneOk(word: String): Boolean {
        return when {
            word == "off" -> true
            Regex("[0-9]+(?:\\.[0-9])?").matches(word) -> {
                val parts = word.split('.', limit = 2)
                if (parts[0].length > 3) return false
                val whole = parts[0].toIntOrNull() ?: return false
                val frac = parts.getOrElse(1) { "0" }.toIntOrNull() ?: return false
                val tenths = whole * 10 + frac
                tenths in 600..2600
            }
            Regex("D[0-7]{3}[NI]").matches(word) -> true
            else -> false
        }
    }
}

/** One channel of the memory file, as the editor shows and edits it. */
data class MemoryFileChannel(
    val number: Int,
    val name: String,
    val rx10Hz: Long,
    val tx10Hz: Long,
    val split: Boolean,
    val rxOnly: Boolean,
    val mode: String,
    val txTone: String,
    val rxTone: String,
    val power: String,
    val skip: String,
    /** The 1-based zone number, or null when the channel is in no zone. */
    val zone: Int?,
    /** False when the entry is outside the US amateur bands: it is shown, kept and cannot be edited. */
    val editable: Boolean,
    /** Why the entry is not editable, or null when it is. */
    val reason: String?,
)

/** The new values for one channel, as the edit dialog sends them. */
data class MemoryChannelEdit(
    val name: String,
    val rx10Hz: Long,
    val tx10Hz: Long,
    val split: Boolean,
    val rxOnly: Boolean,
    val mode: String,
    val txTone: String,
    val rxTone: String,
    val power: String,
    val skip: String,
    val zone: Int?,
)

/**
 * One open memory file. [parse] reads it and reports line-numbered problems; [edit] changes one channel;
 * [render] writes the whole file back, with every unedited line exactly as it was.
 */
class MemoryEditor(text: String) {
    val zones: List<String>
    val problems: List<String>
    /** False when the file could not be read whole; an unreadable file is never edited or saved. */
    val readable: Boolean
    private val lines: MutableList<String> = splitLines(text)
    private val rows: MutableMap<Int, MemoryFileChannel> = LinkedHashMap()
    private val edited: MutableMap<Int, List<String>> = HashMap()
    var dirty: Boolean = false
        private set

    /** Clears [dirty] after the file is written. */
    fun markSaved() { dirty = false }

    init {
        val zoneNames = ArrayList<String>()
        val found = ArrayList<String>()
        var sawEnd = false
        var sawChannel = false
        for ((i, raw) in lines.withIndex()) {
            val body = stripEnding(raw)
            val trimmed = body.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed == "end") { sawEnd = true; continue }
            val toks = tokenize(body)
            if (toks.isEmpty()) continue
            when (toks[0]) {
                "zone" -> if (toks.size >= 3 && toks[1].toIntOrNull() != null) {
                    val n = toks[1].toInt()
                    if (n in 1..MemoryFileRules.MAX_ZONES) {
                        while (zoneNames.size < n) zoneNames.add("")
                        zoneNames[n - 1] = toks[2]
                    } else found += "Line ${i + 1}: zone $n is outside 1 to ${MemoryFileRules.MAX_ZONES}."
                } else found += "Line ${i + 1}: a zone line needs a number and a name."
                "ch" -> if (toks.size >= 4 && toks[1].toIntOrNull() != null) {
                    val n = toks[1].toInt()
                    if (n in 1..ChannelRecord.MAX_CHANNELS) {
                        if (rows.containsKey(n)) found += "Line ${i + 1}: channel $n appears more than once."
                        rows[n] = readChannel(n, toks)
                        sawChannel = true
                    } else found += "Line ${i + 1}: channel $n is outside 1 to ${ChannelRecord.MAX_CHANNELS}."
                } else found += "Line ${i + 1}: a channel line needs a number, a name and a receive frequency."
                "set", "preset", "home" -> Unit
                else -> found += "Line ${i + 1}: `${toks[0]}` is not a memory-file line."
            }
        }
        if (!sawEnd) found += "The file does not end with `end`: it looks cut short."
        if (!sawChannel) found += "The file holds no channels."
        zones = zoneNames
        problems = found
        readable = found.isEmpty() && rows.isNotEmpty()
    }

    /** The channels in file order. */
    fun channels(): List<MemoryFileChannel> = rows.values.sortedBy { it.number }

    fun channel(number: Int): MemoryFileChannel? = rows[number]

    /**
     * Applies [edit] to channel [number]. Returns null on success, or the reason the edit was refused and the
     * channel is left exactly as it was. A channel outside the US bands is never editable.
     */
    fun edit(number: Int, edit: MemoryChannelEdit): String? {
        val current = rows[number] ?: return "There is no channel $number."
        if (!readable) return "The file could not be read whole, so nothing is changed."
        if (!current.editable) return current.reason ?: "This entry is not editable."
        if (!ChannelRecord.printableName(edit.name)) {
            return "The name must be printable ASCII, 16 bytes at most, with no trailing space."
        }
        if (edit.mode !in MemoryFileRules.MODES) {
            return "The mode must be one of ${MemoryFileRules.MODES.joinToString(", ")}."
        }
        if (!MemoryFileRules.toneOk(edit.txTone) || !MemoryFileRules.toneOk(edit.rxTone)) {
            return "A tone must be off, a CTCSS 60.0 to 260.0 Hz, or a DCS code such as D023N."
        }
        if (edit.power !in MemoryFileRules.POWERS) {
            return "The power must be low, mid or high."
        }
        if (edit.skip !in setOf("", "skip", "priority")) {
            return "The skip flag must be none, skip or priority."
        }
        if (edit.zone != null && (edit.zone < 1 || edit.zone > zones.size)) {
            return "The zone must be none or one of the file's 1 to ${zones.size}."
        }
        val rx = edit.rx10Hz
        val band = MemoryFileRules.bandOf(rx)
        if (band == null) return "Receive ${MemoryFileRules.mhz5(rx)} MHz is outside the US amateur bands."
        val tx = edit.tx10Hz
        if (!edit.rxOnly && MemoryFileRules.bandOf(tx) != band) {
            return "Receive and transmit must be in the same US amateur band."
        }
        if (!edit.rxOnly && edit.mode in setOf("FM", "NFM") &&
            MemoryFileRules.CW_ONLY.any { tx in it.first until it.last }
        ) {
            return "The transmit frequency is in a CW-only sub-band: no FM privilege there."
        }
        if (rx >= MemoryFileRules.HF_TOP && edit.mode !in MemoryFileRules.NON_HF_MODES) {
            return "The mode ${edit.mode} is not accepted on a channel at or above ${MemoryFileRules.mhz5(MemoryFileRules.HF_TOP)} MHz."
        }
        if (rx < MemoryFileRules.HF_TOP) {
            // hf.rs channel_mode_ok: AM anywhere, USB/LSB/CW below 30 MHz, FM/NFM from 18 MHz; simplex.
            val ok = edit.mode == "AM" ||
                (edit.mode in setOf("USB", "LSB", "CW") && rx < 3_000_000L) ||
                (edit.mode in setOf("FM", "NFM") && rx >= MemoryFileRules.FM_LO)
            if (!ok) return "The mode ${edit.mode} is not accepted on an HF channel at ${MemoryFileRules.mhz5(rx)} MHz."
            if (!edit.rxOnly && tx != rx) return "HF channels below 64 MHz must be simplex."
        } else if (!edit.rxOnly && tx != rx) {
            if (tx !in MemoryFileRules.TX_LO until MemoryFileRules.TX_HI) {
                return "A transmit apart from receive must stay in 64 to 1000 MHz."
            }
        }
        val previous = rows[number]!!
        rows[number] = MemoryFileChannel(
            number = number, name = edit.name, rx10Hz = rx, tx10Hz = tx, split = edit.split,
            rxOnly = edit.rxOnly, mode = edit.mode, txTone = edit.txTone, rxTone = edit.rxTone,
            power = edit.power, skip = edit.skip, zone = edit.zone, editable = true, reason = null,
        )
        val tokens = renderTokens(number)
        if (("ch $number " + tokens.joinToString(" ")).toByteArray(Charsets.UTF_8).size > MemoryFileRules.LINE_MAX) {
            rows[number] = previous
            return "The edited channel line is longer than the terminal's ${MemoryFileRules.LINE_MAX}-byte line."
        }
        edited[number] = tokens
        dirty = true
        return null
    }

    /** The whole file as text: edited `ch` lines replaced, every other line exactly as it was. */
    fun render(): String {
        val out = ArrayList<String>(lines.size)
        for (raw in lines) {
            val body = stripEnding(raw)
            val toks = tokenize(body)
            if (toks.firstOrNull() == "ch" && toks.size > 1) {
                val n = toks[1].toIntOrNull()
                if (n != null && n in edited) {
                    out += "ch $n ${edited[n]!!.joinToString(" ")}${endingOf(raw)}"
                    continue
                }
            }
            out += raw
        }
        return out.joinToString("")
    }

    /** The new `ch` line's tokens: the modeled fields, then the tokens the file already had that are not modeled. */
    private fun renderTokens(number: Int): List<String> {
        val ch = rows[number]!!
        val fields = ArrayList<String>()
        fields += quoteName(ch.name)
        fields += MemoryFileRules.mhz5(ch.rx10Hz)
        when {
            ch.rxOnly -> fields += "offset=simplex"
            ch.split -> { fields += "offset=split"; fields += "tx=${MemoryFileRules.mhz5(ch.tx10Hz)}" }
            ch.tx10Hz == ch.rx10Hz -> fields += "offset=simplex"
            else -> {
                val d = ch.tx10Hz - ch.rx10Hz
                fields += "offset=${if (d > 0) "+" else "-"}${MemoryFileRules.mhz5(kotlin.math.abs(d))}"
            }
        }
        fields += "mode=${ch.mode}"
        if (ch.txTone == ch.rxTone) fields += "tone=${ch.txTone}" else { fields += "txtone=${ch.txTone}"; fields += "rxtone=${ch.rxTone}" }
        fields += "power=${ch.power}"
        if (ch.skip.isNotEmpty()) fields += ch.skip
        if (ch.rxOnly) fields += "rxonly"
        // Keep every token the file had that this editor does not model, in its own order.
        val old = editedTokens(number) ?: originalItems(number)
        val kept = old.drop(2).filter { it.substringBefore('=') !in REPLACED }
        // The zone word goes last, as the CHIRP driver writes it.
        val zoneWord = if (ch.zone != null && ch.zone in 1..zones.size) "zone=${ch.zone}" else "zone=none"
        return fields + kept + zoneWord
    }

    /** The `ch` line's items as the terminal writes them: name, receive, then the fields and flags. */
    private fun originalItems(number: Int): List<String> {
        for (raw in lines) {
            val toks = tokenize(stripEnding(raw))
            if (toks.firstOrNull() == "ch" && toks.getOrNull(1)?.toIntOrNull() == number) return toks.drop(2)
        }
        return emptyList()
    }

    /** The current tokens of an edited channel, or null before it was edited. */
    private fun editedTokens(number: Int): List<String>? = edited[number]

    companion object {
        /** The keys this editor rewrites; every other token on a `ch` line is carried through. */
        private val REPLACED = setOf(
            "offset", "tx", "mode", "tone", "txtone", "rxtone", "power", "skip", "priority", "rxonly", "zone",
        )

        /** Reads one `ch` line into a [MemoryFileChannel], or a not-editable one when it is outside the US bands. */
        private fun readChannel(number: Int, toks: List<String>): MemoryFileChannel {
            val items = toks.drop(2)
            val name = items.getOrElse(0) { "" }
            val rx = MemoryFileRules.freq10(items.getOrElse(1) { "" }) ?: 0L
            val vals = HashMap<String, String>()
            // term/cmd.rs on_off(): a bare flag is on; a value is off only for `off` or `no`
            // (any other word is on, as the radio's on_off treats an unrecognised word as a refusal).
            val flagOn = { v: String? -> v != null && !v.equals("off", true) && !v.equals("no", true) }
            // rxonly, skip and priority are read in order: the last word wins (cmd.rs field's `flag`).
            var rxOnly = false
            var skip = ""
            for (t in items.drop(2)) {
                val k = t.substringBefore('=')
                if (k.length == t.length) {
                    when (k) {
                        "rxonly" -> rxOnly = true
                        "skip" -> skip = "skip"
                        "priority" -> skip = "priority"
                    }
                } else {
                    val v = t.substringAfter('=', "")
                    vals[k] = v
                    val on = flagOn(v)
                    when (k) {
                        "rxonly" -> rxOnly = on
                        "skip" -> if (on) skip = "skip" else if (skip == "skip") skip = ""
                        "priority" -> if (on) skip = "priority" else if (skip == "priority") skip = ""
                    }
                }
            }
            val offset = vals["offset"] ?: "simplex"
            val tx = when {
                rxOnly -> rx
                offset == "simplex" -> rx
                offset == "split" -> MemoryFileRules.freq10(vals["tx"] ?: "") ?: rx
                offset.startsWith("+") -> rx + (MemoryFileRules.freq10(offset.substring(1)) ?: 0L)
                offset.startsWith("-") -> rx - (MemoryFileRules.freq10(offset.substring(1)) ?: 0L)
                else -> rx
            }
            val zone = vals["zone"]?.let { z -> z.toIntOrNull()?.takeIf { it >= 1 } }
            val band = MemoryFileRules.bandOf(rx)
            val sameBand = band != null && (rxOnly || MemoryFileRules.bandOf(tx) == band)
            val reason = when {
                band == null -> "Receive ${MemoryFileRules.mhz5(rx)} MHz is outside the US amateur bands."
                !sameBand -> "Receive and transmit are not in the same US amateur band."
                else -> null
            }
            return MemoryFileChannel(
                number = number, name = name, rx10Hz = rx, tx10Hz = tx,
                split = offset == "split", rxOnly = rxOnly,
                mode = vals["mode"] ?: "FM",
                txTone = vals["txtone"] ?: vals["tone"] ?: "off",
                rxTone = vals["rxtone"] ?: vals["tone"] ?: "off",
                power = vals["power"] ?: "low",
                skip = skip,
                zone = zone, editable = reason == null, reason = reason,
            )
        }

        /** Splits text into lines, each keeping its own line ending. */
        fun splitLines(text: String): MutableList<String> {
            val out = ArrayList<String>()
            var i = 0
            while (i < text.length) {
                val j = text.indexOf('\n', i)
                if (j < 0) { out += text.substring(i); break }
                out += text.substring(i, j + 1)
                i = j + 1
            }
            if (text.isEmpty()) out += ""
            return out
        }

        fun stripEnding(line: String): String = when {
            line.endsWith("\r\n") -> line.dropLast(2)
            line.endsWith("\n") || line.endsWith("\r") -> line.dropLast(1)
            else -> line
        }

        fun endingOf(line: String): String = when {
            line.endsWith("\r\n") -> "\r\n"
            line.endsWith("\n") -> "\n"
            else -> ""
        }

        /** The terminal's word for a name: quoted, with `"` and `\` escaped. */
        fun quoteName(name: String): String = "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /** The terminal's tokenizer: bare words and double-quoted words with `\"` and `\\` escapes. */
        fun tokenize(body: String): List<String> {
            val out = ArrayList<String>()
            var i = 0
            while (i < body.length) {
                val c = body[i]
                if (c.isWhitespace()) { i++; continue }
                if (c == '"') {
                    val sb = StringBuilder()
                    i++
                    while (i < body.length && body[i] != '"') {
                        if (body[i] == '\\' && i + 1 < body.length && (body[i + 1] == '"' || body[i + 1] == '\\')) {
                            sb.append(body[i + 1]); i += 2
                        } else { sb.append(body[i]); i++ }
                    }
                    if (i < body.length) i++
                    out += sb.toString()
                } else {
                    val start = i
                    while (i < body.length && !body[i].isWhitespace()) i++
                    out += body.substring(start, i)
                }
            }
            return out
        }
    }
}
