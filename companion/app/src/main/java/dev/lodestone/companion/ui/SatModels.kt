// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import dev.lodestone.companion.sat.*

/** The credit SatNOGS DB's licence asks for (CC BY-SA 4.0), and CelesTrak's, shown on the Satellites screen and in Settings, About. */
object SatCredits {
    const val TEXT = "Orbital elements: CelesTrak (celestrak.org), downloaded when you ask. Transmitter data: SatNOGS DB " +
        "(db.satnogs.org) by the Libre Space Foundation and contributors, licensed CC BY-SA 4.0 " +
        "(creativecommons.org/licenses/by-sa/4.0); this app keeps only the 2 m and 70 cm FM, APRS and beacon " +
        "channels from it, and your own entries replace its data for a satellite."
}

/** One upcoming pass as a row: what, when, how high, where, and the Doppler at rise and set on its first downlink. */
data class PassRow(
    val norad: Int, val name: String, val aos: Long, val los: Long, val maxEl: Double, val aosAz: Double, val losAz: Double,
    val downHz: Long?, val upHz: Long?, val toneDeci: Int, val kind: String, val dopplerAosHz: Double?, val dopplerLosHz: Double?, val onRadio: Boolean,
    val tca: Long = (aos + los) / 2,
)

/** One usable satellite as a row. */
data class SatRow(val norad: Int, val name: String, val transponders: List<Transponder>, val source: String, val pinned: Boolean, val onRadio: Boolean, val ageDays: Long)

data class SatUi(
    val elementsCount: Int = 0,
    val elementsSource: String? = null,
    val elementsAt: Long? = null,
    val transmittersCount: Int = 0,
    val transmittersAt: Long? = null,
    val lastError: String? = null,
    val message: String? = null,
    val busy: Boolean = false,
    /** The observer: the radio's position (GPS or its fixed position). */
    val lat: Double? = null,
    val lon: Double? = null,
    val usable: Int = 0,
    val satellites: List<SatRow> = emptyList(),
    val passes: List<PassRow> = emptyList(),
    val chosen: List<Satellite> = emptyList(),
    val reason: String = "",
    val params: SatSubsetParams = SatSubsetParams(),
    val custom: List<CustomEntry> = emptyList(),
    val canSync: Boolean = false,
    val syncing: Boolean = false,
    val syncProgress: Pair<Int, Int>? = null,
    val syncStatus: String? = null,
    val now: Long = 0,
    /** Magnetic declination in 0.1 degrees (east positive), or null when unknown. */
    val declinationTenthDeg: Int? = null,
    internal val predictedPasses: List<SatPass> = emptyList(),
) {
    internal fun syncRecords(now: Long): List<ByteArray> = chosen.map { SatWire.encode(it, predictedPasses, now) }
}

/** The Satellites screen's state from the phone's data and the radio's position (pure, so the tests and screenshots build it directly). */
object SatUiBuilder {
    fun build(s: SatState, lat: Double?, lon: Double?, params: SatSubsetParams, now: Long, maxPasses: Int = 40): SatUi {
        val sats = s.satellites
        val obs = if (lat != null && lon != null) Observer(lat, lon, 0.0) else null
        val sub = SatSubset.select(sats, obs, now, params, s.pins)
        val chosenIds = sub.chosen.map { it.norad }.toSet()
        val predictedPasses = if (obs == null) emptyList() else {
            PassPredictor.all(sub.chosen.map { it.elements }, obs, now, params.spanH * 3600L, params.minEl)
        }
        val passes = if (obs == null) emptyList() else {
            val byId = sats.associateBy { it.norad }
            predictedPasses.take(maxPasses).map { p ->
                val sat = byId.getValue(p.norad)
                val tp = sat.transponders.first()
                val tr = runCatching { Tracker(sat.elements, obs) }.getOrNull()
                PassRow(p.norad, sat.shortName, p.aos, p.los, p.maxEl, p.aosAz, p.losAz, tp.downHz, tp.upHz.takeIf { it != 0L }, tp.toneDeci, tp.kind.label,
                    tr?.let { runCatching { it.look(p.aos.toDouble()).downShiftHz(tp.downHz) }.getOrNull() },
                    tr?.let { runCatching { it.look(p.los.toDouble()).downShiftHz(tp.downHz) }.getOrNull() }, p.norad in chosenIds, p.tca)
            }
        }
        val rows = sats.sortedWith(compareBy({ it.norad !in s.pins }, { it.norad !in chosenIds }, { it.shortName })).map {
            SatRow(it.norad, it.shortName, it.transponders, it.source, it.norad in s.pins, it.norad in chosenIds, it.elements.ageDays(now))
        }
        return SatUi(
            elementsCount = s.elements.size, elementsSource = s.elementsSource, elementsAt = s.elementsAt,
            transmittersCount = s.transmitters.size, transmittersAt = s.transmittersAt, lastError = s.lastError,
            lat = lat, lon = lon, usable = sats.size, satellites = rows, passes = passes, chosen = sub.chosen, reason = sub.reason,
            params = params, custom = s.custom, now = now, predictedPasses = predictedPasses,
        )
    }
}

/** "145.990" from Hz. */
fun mhz(hz: Long): String = String.format(java.util.Locale.ROOT, "%.3f", hz / 1e6)

/** "67.0 Hz" from 0.1 Hz. */
fun toneText(deci: Int): String = String.format(java.util.Locale.ROOT, "%d.%d Hz", deci / 10, deci % 10)

/** A transponder in one line: "145.990 up, 437.800 down, 67.0 Hz (Voice)". */
fun tpText(t: Transponder): String = buildString {
    if (t.upHz != 0L) append("${mhz(t.upHz)} up, ")
    append("${mhz(t.downHz)} down")
    if (t.toneDeci != 0) append(", ${toneText(t.toneDeci)}")
    if (t.armDeci != 0) append(", arm ${toneText(t.armDeci)}")
    append(" (${t.kind.label})")
}

/** "+3.4 kHz" for a Doppler shift. */
fun dopplerText(hz: Double): String = String.format(java.util.Locale.ROOT, "%+.1f kHz", hz / 1000.0)
