// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.Hello
import dev.lodestone.companion.protocol.Info
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.SlotState
import java.util.Locale

/** Phone and app facts. The caller fills these. The builder does not read an Android Context. */
data class DeviceFacts(
    val androidRelease: String,
    val sdk: Int,
    val model: String,
    val appVersionName: String,
    val appVersionCode: Int,
)

/** Switches for the report. Coordinates, the event id, and the transport id have no switch. */
data class ReportOptions(
    val callsign: Boolean = false,
    val names: Boolean = false,
    val text: Boolean = false,
    val includeLog: Boolean = false,
)

/** The three notes boxes, scrubbed before they are printed. */
data class ReportNotes(val did: String, val expected: String, val got: String)

object Diagnostics {
    const val CAVEAT = "Notes are scrubbed for obvious callsigns and coordinates. The scrub is best effort. Leftover free text can survive."
    const val PIN_MESSAGE = "The radio wants its PIN first."
    const val CLEARED = "Log cleared: the radio changed or disconnected. Read again."

    // N0CALL is the placeholder the notes test uses. Its suffix is four letters, so the shape is one to four.
    private val callsignToken = Regex("(?<![A-Za-z0-9])[A-Za-z]{1,2}[0-9][A-Za-z]{1,4}(?:-[0-9]{1,2})?(?![A-Za-z0-9])")
    // A digit or dot on either side keeps version numbers and adjacent frequencies whole.
    private val decimalPair = Regex("(?<![0-9.])[+-]?[0-9]{1,2}\\.[0-9]+(?:\\s*,\\s*|\\s+)[+-]?[0-9]{1,3}\\.[0-9]+(?![0-9.])")
    // Uncompressed APRS, the body position() writes. Ambiguity blanks a suffix of the minutes
    // the same way that encoder does (two spaces in "4012.  N/07530.  W"). The table is / \
    // or an overlay id. N/S/E/W match either case. The symbol after the hemisphere may remain.
    private val aprsLat = """[0-9]{2}(?:[0-9]{2}\.[0-9]{2}|[0-9]{2}\.[0-9][ ]|[0-9]{2}\.[ ]{2}|[0-9][ ]\.[ ]{2}|[ ]{2}\.[ ]{2})"""
    private val aprsLon = """[0-9]{3}(?:[0-9]{2}\.[0-9]{2}|[0-9]{2}\.[0-9][ ]|[0-9]{2}\.[ ]{2}|[0-9][ ]\.[ ]{2}|[ ]{2}\.[ ]{2})"""
    private val aprsPosition = Regex("""(?<![0-9.])${aprsLat}[NnSs][/\\0-9A-Z]${aprsLon}[EeWw](?![0-9.])""")
    // Mic-E as position_with writes it, and the forms the radio reads: six destination
    // characters (0-9, A-K for a custom message, L, P-Z), an optional SSID, then an
    // info field that starts with ` or '. A pasted packet may put a path and a colon
    // between the destination and the info. A hop may carry the used-digipeater star.
    private val micE = Regex("""(?<![A-Za-z0-9])[0-9A-LP-Z]{6}(?:-[0-9]{1,2})?(?:,[A-Za-z0-9]{1,6}(?:-[0-9]{1,2})?\*?)*:[`'][\u001c-\u007f]{6}[!-~][/\\0-9A-Z]""")
    // position_with does not emit compressed. A whole info field still counts: symbol table,
    // 4 lat, 4 lon, symbol, 2 course/speed, type. The type byte is '!' or '=', or '/' or '@'
    // plus a 7-character timestamp (DDHHMMz, DDHHMM/, or HHMMSSh). It starts the note or
    // follows whitespace or the packet's ':'. A bare '/' is not a type byte. A 4-character
    // run does not match.
    private val aprsCompressedBody = """[/\\A-Za-j][!-{]{8}[!-~](?:[!-{]{2}|[ ]{2})[!-{]"""
    private val aprsCompressed = Regex("""(?<![^\s:])(?:[!=]|[/@][0-9]{6}[zh/])""" + aprsCompressedBody)
    private val hemisphere = Regex("(?<![A-Za-z0-9])[0-9]+(?:\\.[0-9]+)?\\s*[NnSs]\\s*,?\\s*[0-9]+(?:\\.[0-9]+)?\\s*[EeWw](?![A-Za-z0-9])")
    private val hemispherePrefix = Regex("(?<![A-Za-z0-9])[NnSs]\\s*[0-9]+(?:\\.[0-9]+)?\\s*,?\\s*[EeWw]\\s*[0-9]+(?:\\.[0-9]+)?(?![A-Za-z0-9])")
    private val labelledLatLon = Regex("(?<![A-Za-z0-9])lat(?:itude)?(?![A-Za-z])\\s*[:=]?\\s*[+-]?[0-9]+(?:\\.[0-9]+)?\\s*,?\\s*lon(?:gitude)?(?![A-Za-z])\\s*[:=]?\\s*[+-]?[0-9]+(?:\\.[0-9]+)?", RegexOption.IGNORE_CASE)
    private val grid = Regex("(?<![A-Za-z0-9])[A-Ra-r]{2}[0-9]{2}(?:[A-Xa-x]{2}(?:[0-9]{2})?)?(?![A-Za-z0-9])")

    fun errorCategory(error: String?): String {
        if (error.isNullOrBlank()) return "none"
        if (error.contains("The connection to the radio was lost.")) return "connection lost"
        if (error.contains("PIN") || error.contains("pair", ignoreCase = true) || error.contains("NotAuthorised")) return "pairing or PIN"
        if (error.contains("did not answer") || error.contains("timeout", ignoreCase = true)) return "timeout"
        if (error.contains("permission", ignoreCase = true)) return "permission"
        return "transport failed"
    }

    /** Best-effort scrub of the three notes only. Longest Maidenhead shape wins. */
    fun scrub(note: String): String {
        var s = note
        s = aprsPosition.replace(s, " ")
        s = micE.replace(s, " ")
        s = aprsCompressed.replace(s, " ")
        s = grid.replace(s, " ")
        s = hemisphere.replace(s, " ")
        s = hemispherePrefix.replace(s, " ")
        s = labelledLatLon.replace(s, " ")
        s = decimalPair.replace(s, " ")
        s = callsignToken.replace(s, " ")
        return s
    }

    fun build(
        device: DeviceFacts,
        connection: ConnectionUi,
        radio: RadioState?,
        kiss: KissUi,
        records: List<LogRecord>,
        options: ReportOptions,
        notes: ReportNotes,
        logError: String? = null,
    ): String {
        val lines = ArrayList<String>()
        lines.add("Lodestone Companion report")
        lines.add("App ${device.appVersionName} build ${device.appVersionCode}")
        lines.add("Android ${device.androidRelease} SDK ${device.sdk} model ${device.model}")
        lines.add("Stage ${connection.stage.name}")
        lines.add("Error ${errorCategory(connection.error)}")
        lines.add("Link ${connection.mode.name} ${connection.baud}")
        val hello: Hello? = connection.hello
        if (hello == null) lines.add("No handshake.")
        else lines.add("protocol=${hello.protocol} payload=${hello.maxPayload} authorised=${hello.authorised} firmware=${hello.version} build=${hello.buildName} caps=${hello.caps}")
        val info: Info? = connection.info
        if (info == null) lines.add("No radio info.")
        else lines.add("channels=${info.channels} zones=${info.zones} presets=${info.presets}")
        if (options.callsign && info != null) lines.add("Owner callsign: ${info.callsign}")
        else lines.add("Callsign omitted")
        lines.add("Radio")
        if (radio == null) lines.add("No radio state.")
        else {
            lines.add("battery=${radio.batteryPercent}% ${radio.batteryMv} mV")
            lines.add("GPS ${radio.gpsName} satellites=${radio.satellites}")
            radio.slots.forEachIndexed { i, slot -> lines.add(slotLine(i, slot, options.names)) }
        }
        lines.add("Positions omitted")
        lines.add("KISS active=${kiss.active} rx=${kiss.rxFrames} tx=${kiss.txFrames} bad=${kiss.badFrames} txDelayMs=${kiss.txDelayMs} p=${kiss.p} slotMs=${kiss.slotMs}")
        if (!options.includeLog) lines.add("Event log not included")
        else {
            if (logError == PIN_MESSAGE) lines.add(PIN_MESSAGE)
            else if (logError != null) lines.add("Log read failed")
            records.forEach { lines.add(recordLine(it, options)) }
            if (!options.names) lines.add("Event names omitted")
            if (!options.text) lines.add("Event text omitted")
        }
        if (!options.names) lines.add("Slot names omitted")
        lines.add("What I did: ${scrub(notes.did)}")
        lines.add("What I expected: ${scrub(notes.expected)}")
        lines.add("What I got: ${scrub(notes.got)}")
        lines.add(CAVEAT)
        return cap(lines.joinToString("\n"))
    }

    private fun slotLine(i: Int, slot: SlotState, names: Boolean): String {
        val name = if (names) " name=${slot.name}" else ""
        return "Slot $i flags=${slot.flags} channel=${slot.channel} zone=${slot.zone} freq=${slot.freq10Hz} (${mhz(slot.freq10Hz)} MHz) mode=${slot.modeName} power=${slot.powerName}$name"
    }

    private fun recordLine(rec: LogRecord, options: ReportOptions): String {
        val base = "seq=${rec.seq} ago=${rec.agoSeconds} source=${rec.source} ${sourceName(rec.source)} slot=${rec.slot} flags=${rec.flags} freq=${rec.frequency10Hz} (${mhz(rec.frequency10Hz)} MHz)"
        val name = if (options.names) " name=${rec.name}" else ""
        val text = if (options.text) " text=${rec.text}" else ""
        return base + name + text
    }

    private fun cap(body: String): String {
        val marker = "truncated"
        var lines = body.split('\n')
        if (lines.size > 300) lines = lines.take(299) + marker
        var text = lines.joinToString("\n")
        val limit = 32 * 1024
        if (text.toByteArray(Charsets.UTF_8).size <= limit) return text
        val suffix = "\n$marker"
        val budget = limit - suffix.toByteArray(Charsets.UTF_8).size
        var keep = text
        while (keep.isNotEmpty() && keep.toByteArray(Charsets.UTF_8).size > budget) {
            keep = keep.dropLast(64.coerceAtMost(keep.length))
        }
        val nl = keep.lastIndexOf('\n')
        if (nl >= 0) keep = keep.substring(0, nl)
        val out = keep + suffix
        return if (out.toByteArray(Charsets.UTF_8).size <= limit) out else marker
    }

    fun sourceName(source: Int): String = when (source) {
        0 -> "APRS"
        1 -> "Pager"
        2 -> "SAME"
        3 -> "DSC"
        4 -> "AIS"
        5 -> "DTMF"
        6 -> "Selcall"
        7 -> "GPS"
        else -> "other"
    }

    /** US decimal formatting for a 10 Hz frequency, used when a screen wants MHz. */
    fun mhz(freq10Hz: Long): String = String.format(Locale.US, "%.5f", freq10Hz / 100_000.0)
}
