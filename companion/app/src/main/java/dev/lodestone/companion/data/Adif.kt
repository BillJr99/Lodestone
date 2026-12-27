// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * ADIF (Amateur Data Interchange Format) export, written from the published ADIF 3.1.4 specification (adif.org).
 * A `.adi` file starts with a printable preamble line that is never `<` (a stream whose first byte is `<` is read as
 * a headerless QSO record), then length-bearing header tags, `<EOH>`, and one record per contact ended by `<EOR>`.
 *
 * BAND derivation here is a logging-only classifier with no transmit-admission role: the US FCC Part 97 bands in
 * integer 10 Hz units, including 60 m per 47 CFR 97.303(h) (the contiguous subband plus the four discrete channels).
 */
object Adif {
    private const val PREAMBLE = "Lodestone Companion ADIF Export"
    private const val CRLF = "\r\n"

    private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US).withZone(ZoneOffset.UTC)
    private val TIME = DateTimeFormatter.ofPattern("HHmmss", Locale.US).withZone(ZoneOffset.UTC)

    /**
     * The 15 contiguous US bands (160 m to 23 cm) in integer 10 Hz units, both edges inclusive, then 60 m per
     * 47 CFR 97.303(h): 5.3515-5.3665 MHz plus +/-1.4 kHz around each of the four channel centers.
     */
    private val BANDS: List<Pair<String, LongRange>> = listOf(
        "160m" to 180_000L..200_000L,
        "80m" to 350_000L..400_000L,
        "60m" to 535_150L..536_650L,
        "60m" to 533_060L..533_340L,
        "60m" to 534_660L..534_940L,
        "60m" to 537_160L..537_440L,
        "60m" to 540_360L..540_640L,
        "40m" to 700_000L..730_000L,
        "30m" to 1_010_000L..1_015_000L,
        "20m" to 1_400_000L..1_435_000L,
        "17m" to 1_806_800L..1_816_800L,
        "15m" to 2_100_000L..2_145_000L,
        "12m" to 2_489_000L..2_499_000L,
        "10m" to 2_800_000L..2_970_000L,
        "6m" to 5_000_000L..5_400_000L,
        "2m" to 14_400_000L..14_800_000L,
        "1.25m" to 22_200_000L..22_500_000L,
        "70cm" to 42_000_000L..45_000_000L,
        "33cm" to 90_200_000L..92_800_000L,
        "23cm" to 124_000_000L..130_000_000L,
    )

    /** The whole log as an ADIF 3.1.4 file: header, then one record per contact. */
    fun adif(contacts: List<Contact>, programVersion: String): String = buildString {
        append(PREAMBLE).append(CRLF)
        append("<ADIF_VER:5>3.1.4").append(CRLF)
        append("<PROGRAMID:19>Lodestone Companion").append(CRLF)
        val version = ascii(programVersion)
        append("<PROGRAMVERSION:").append(version.length).append('>').append(version).append(CRLF)
        append("<EOH>").append(CRLF)
        for (c in contacts) record(c)
    }

    private fun StringBuilder.record(c: Contact) {
        val instant = Instant.ofEpochMilli(c.epochMs)
        field("CALL", c.callsign)
        field("QSO_DATE", DATE.format(instant))
        field("TIME_ON", TIME.format(instant))
        field("FREQ", String.format(Locale.US, "%.5f", c.freqMhz))
        band(c.freqMhz)?.let { field("BAND", it) }
        modeFields(c.mode)
        c.rstSent?.let { field("RST_SENT", it) }
        c.rstRcvd?.let { field("RST_RCVD", it) }
        c.name?.let { field("NAME", it) }
        c.comment?.let { field("COMMENT", it) }
        if (c.stationLat != null && c.stationLon != null) gridSquare(c.stationLat, c.stationLon).takeIf { it.isNotEmpty() }?.let { field("GRIDSQUARE", it) }
        if (c.ownLat != null && c.ownLon != null) gridSquare(c.ownLat, c.ownLon).takeIf { it.isNotEmpty() }?.let { field("MY_GRIDSQUARE", it) }
        append("<EOR>").append(CRLF)
    }

    private fun StringBuilder.field(tag: String, raw: String) {
        val v = ascii(raw)
        append('<').append(tag).append(':').append(v.length).append('>').append(v)
    }

    /** MODE and SUBMODE: the form's text mode, never the radio's raw slot byte (the contact carries the text). */
    private fun StringBuilder.modeFields(mode: String) {
        when (mode.uppercase(Locale.US)) {
            "FM", "NFM" -> field("MODE", "FM")
            "AM", "NAM" -> field("MODE", "AM")
            "USB" -> { field("MODE", "SSB"); field("SUBMODE", "USB") }
            "LSB" -> { field("MODE", "SSB"); field("SUBMODE", "LSB") }
            "CW" -> field("MODE", "CW")
            "SSB" -> field("MODE", "SSB")
            else -> if (mode.isNotBlank()) field("MODE", mode.uppercase(Locale.US))
        }
    }

    /** The ADIF band name for a frequency in MHz, or null when it falls outside every US band. */
    fun band(freqMhz: Double): String? {
        if (!freqMhz.isFinite() || freqMhz <= 0.0) return null
        val f10 = (freqMhz * 100_000.0).roundToLong()
        return BANDS.firstOrNull { f10 in it.second }?.first
    }

    /** The form's mode text for the radio's raw slot mode integer (Messages.kt's SlotState.mode; firmware MODES). */
    fun modeFor(raw: Int): String? = when (raw) {
        0, 1 -> "FM"
        2, 7 -> "AM"
        3 -> "USB"
        4 -> "LSB"
        5 -> "CW"
        else -> null
    }

    /** Printable 7-bit ASCII: .adi String fields are ASCII, so anything else (and `<`) becomes a space. */
    private fun ascii(s: String): String = buildString {
        for (ch in s) append(if (ch in ' '..'~' && ch != '<') ch else ' ')
    }
}
