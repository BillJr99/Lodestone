// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

import dev.lodestone.companion.sat.*
import kotlin.math.*

/**
 * Link opcode helpers for the radio's satellite records (`what::SAT = 12`, `what::SAT_INFO = 13`),
 * matching `crates/ferrite-core/src/link.rs`.
 */
object SatLink {
    /** `READ_MANY` payload for one `what::SAT` record at [index] (0..31). */
    fun readSatRequest(index: Int): ByteArray {
        require(index in 0 until Msg.SATS_MAX) { "satellite index out of range: $index" }
        return Requests.readMany(Msg.WHAT_SAT, index, 1)
    }

    /** `READ_MANY` payload for `what::SAT_INFO` (index 0). */
    fun readSatInfoRequest(): ByteArray =
        Requests.readMany(Msg.WHAT_SAT_INFO, 0, 1)

    /** `READ_MANY` payload for `what::SAT` starting at [fromIndex] (0..31). */
    fun readManySatRequest(fromIndex: Int = 0): ByteArray {
        require(fromIndex in 0 until Msg.SATS_MAX) { "satellite index out of range: $fromIndex" }
        return Requests.readMany(Msg.WHAT_SAT, fromIndex, Msg.SATS_MAX - fromIndex)
    }

    /** `USED` payload for `what::SAT` starting at [fromIndex] (0..31). */
    fun usedSatRequest(fromIndex: Int = 0): ByteArray {
        require(fromIndex in 0 until Msg.SATS_MAX) { "satellite index out of range: $fromIndex" }
        return Requests.used(Msg.WHAT_SAT, fromIndex)
    }

    /**
     * Parses a `READ_MANY` answer for `what::SAT`: `nextIndex` (u16), then `(index: u16, len: u8, bytes)`
     * records decoded via [SatWire.decode]. Throws [IllegalArgumentException] on any malformed record.
     */
    fun parseReadManySat(data: ByteArray): Pair<Int, List<Pair<Int, SatWire.Wire>>> {
        val r = Reader(data)
        val next = r.u16()
        val out = ArrayList<Pair<Int, SatWire.Wire>>()
        while (r.left >= 3) {
            val idx = r.u16()
            val len = r.u8()
            val raw = r.bytes(len)
            val decoded = SatWire.decode(raw).getOrElse { throw IllegalArgumentException(it.message ?: "invalid SAT record", it) }
            out.add(idx to decoded)
        }
        return next to out
    }
}

/** One sampled point on the polar sky plot track. */
data class SkyTrackPoint(val azDeg: Double, val elDeg: Double, val flown: Boolean)

/** Complete pointing and pass-detail snapshot matching the radio's B23 (Pass) and B24 (Pointing) screens. */
data class SatPointSnapshot(
    val isUp: Boolean,
    val isOver: Boolean,
    val azDeg: Int,
    val azCompass16: String,
    val azMotionText: String,
    val elDeg: Int,
    val elTrendText: String,
    val compassMainText: String,
    val compassSubText: String,
    val sunMainText: String,
    val sunSubText: String,
    val downCorrectedHz: Long,
    val downShiftHz: Double,
    val upCorrectedHz: Long?,
    val upShiftHz: Double?,
    val countdownLabel: String,
    val countdownText: String,
    val riseDirection8: String,
    val track: List<SkyTrackPoint>,
    val dotAzDeg: Double,
    val dotElDeg: Double,
)

/**
 * Satellite pointing and sky-plot math matching `crates/ferrite-core/src/sat/look.rs`
 * and `crates/ferrite-app/src/screens/sat.rs`.
 */
object SatPointing {
    private const val J2000_NOON = 946_728_000L
    private const val TRACK_SAMPLES = 24

    /** Magnetic compass bearing in whole degrees [0, 360) from [trueDeg] and declination [declTenthDeg] (0.1 deg, east positive). */
    fun magnetic(trueDeg: Double, declTenthDeg: Int): Int {
        val m = trueDeg - declTenthDeg * 0.1
        return ((floor(m + 0.5).toInt() % 360) + 360) % 360
    }

    /**
     * Sun azimuth and elevation in degrees at UTC [unixSec] (Astronomical Almanac low-precision formula,
     * matching `crates/ferrite-core/src/sat/look.rs` `Observer::sun`).
     */
    fun sunAzEl(latDeg: Double, lonDeg: Double, unixSec: Long): Pair<Double, Double> {
        val s = unixSec - J2000_NOON
        val d = Math.floorDiv(s, 86_400L)
        val f = Math.floorMod(s, 86_400L).toDouble() / 86_400.0
        fun turn(a: Double, r: Double): Double = ((r * d) % 360.0 + r * f + a) % 360.0
        val l = turn(280.460, 0.985_647_4)
        val g = Math.toRadians(turn(357.528, 0.985_600_3))
        val sg = sin(g); val cg = cos(g)
        val lam = Math.toRadians(l + 1.915 * sg + 0.040 * sg * cg)
        val eps = Math.toRadians(23.439 - 4e-7 * d)
        val sl = sin(lam); val cl = cos(lam)
        val se = sin(eps); val ce = cos(eps)
        val r0 = cl; val r1 = ce * sl; val r2 = se * sl
        val th = gmst(unixSec.toDouble())
        val st = sin(th); val ct = cos(th)
        val x = ct * r0 + st * r1
        val y = -st * r0 + ct * r1
        val z = r2
        val lat = Math.toRadians(latDeg); val lon = Math.toRadians(lonDeg)
        val slat = sin(lat); val clat = cos(lat)
        val slon = sin(lon); val clon = cos(lon)
        val south = slat * clon * x + slat * slon * y - clat * z
        val east = -slon * x + clon * y
        val up = clat * clon * x + clat * slon * y + slat * z
        var az = Math.toDegrees(atan2(east, -south))
        if (az < 0.0) az += 360.0
        val el = Math.toDegrees(atan2(up, sqrt(south * south + east * east)))
        return az to el
    }

    /** Relative offset from the sun in whole degrees: (across in [-180, 180) negative=left, up positive=above). */
    fun fromSun(satAz: Double, satEl: Double, sunAz: Double, sunEl: Double): Pair<Int, Int> {
        var d = satAz - sunAz
        while (d >= 180.0) d -= 360.0
        while (d < -180.0) d += 360.0
        return roundHalfAway(d) to roundHalfAway(satEl - sunEl)
    }

    /** Signed azimuth step from [az0] to [az1] wrapped to (-180, 180]. */
    fun azRateDegPerSec(az0: Double, az1: Double): Double {
        var d = az1 - az0
        while (d > 180.0) d -= 360.0
        while (d < -180.0) d += 360.0
        return d
    }

    /** Polar sky-plot projection (north up, zenith at center, horizon at [radius]), matching `sat.rs:xy`. */
    fun skyPlotPoint(azDeg: Double, elDeg: Double, cx: Float, cy: Float, radius: Float): Pair<Float, Float> {
        val d = radius * (90.0 - elDeg.coerceIn(0.0, 90.0)) / 90.0
        val rad = Math.toRadians(azDeg)
        return (cx + (d * sin(rad)).toFloat()) to (cy - (d * cos(rad)).toFloat())
    }

    /** 8-point compass direction matching `look.rs:point8`. */
    fun point8(deg: Double): String {
        val p = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val norm = ((deg % 360.0) + 360.0) % 360.0
        return p[(floor(norm * (8.0 / 360.0) + 0.5).toInt()) and 7]
    }

    /** Countdown string: `m:ss` under 1 hour, `XhYY` at 1 hour or more (matching `sat.rs:mmss_after`). */
    fun formatCountdown(secs: Long): String {
        val s = secs.coerceAtLeast(0L)
        return if (s >= 3600L) {
            val mins = s / 60L
            "${mins / 60L}h%02d".format(java.util.Locale.ROOT, mins % 60L)
        } else {
            "${s / 60L}:%02d".format(java.util.Locale.ROOT, s % 60L)
        }
    }

    /** Compute the full pointing snapshot for [sat] on [pass] from [obs] at UTC [now]. */
    fun compute(
        sat: Satellite,
        pass: SatPass,
        obs: Observer,
        now: Long,
        declTenthDeg: Int? = null,
        tpIndex: Int = 0,
    ): SatPointSnapshot {
        val tr = Tracker(sat.elements, obs)
        val isUp = pass.up(now)
        val isOver = now >= pass.los
        val at = if (now < pass.aos) pass.aos else now
        val l = runCatching { tr.look(at.toDouble()) }.getOrDefault(Look(pass.aosAz, 0.0, 0.0, 0.0))
        val l1 = runCatching { tr.look((at + 1).toDouble()) }.getOrDefault(l)
        val daz = azRateDegPerSec(l.az, l1.az)
        val az = (floor(l.az + 0.5).toInt() % 360 + 360) % 360
        val rateTenths = floor(abs(daz) * 10.0 + 0.5).toInt()
        val azMotion = when {
            now < pass.aos -> "where it rises"
            rateTenths >= 5 -> "moving ${if (daz > 0.0) "right" else "left"}, ${rateTenths / 10}.${rateTenths % 10}\u00b0 a second"
            else -> "moving ${if (daz > 0.0) "right" else "left"}"
        }
        val el = l.el.coerceAtLeast(0.0).toInt()
        val maxElInt = pass.maxEl.roundToInt()
        val elTrend = if (now < pass.tca) {
            "rising \u00b7 max $maxElInt\u00b0 in ${formatCountdown(pass.tca - at)}"
        } else {
            "falling"
        }

        val (compassMain, compassSub) = if (declTenthDeg != null) {
            val mag = magnetic(l.az, declTenthDeg)
            val absDecl = (abs(declTenthDeg) + 5) / 10
            val dir = if (declTenthDeg < 0) "W" else "E"
            "$mag\u00b0" to "magnetic $absDecl\u00b0$dir"
        } else {
            "$az\u00b0" to "true bearing"
        }

        val (sunAz, sunEl) = sunAzEl(obs.latDeg, obs.lonDeg, at)
        val (sunMain, sunSub) = if (sunEl > 10.0) {
            val (across, upd) = fromSun(l.az, l.el, sunAz, sunEl)
            "${abs(across)}\u00b0 ${if (across < 0) "left" else "right"}" to
                "${abs(upd)}\u00b0 ${if (upd < 0) "below" else "above"} it"
        } else {
            "-" to "sun too low"
        }

        val tp = sat.transponders.getOrNull(tpIndex) ?: sat.transponders.firstOrNull()
        val downBase = tp?.downHz ?: 0L
        val downShift = if (downBase > 0L) l.downShiftHz(downBase) else 0.0
        val downCorr = downBase + downShift.roundToLong()
        val upBase = tp?.upHz?.takeIf { it > 0L }
        val upShift = upBase?.let { l.upShiftHz(it) }
        val upCorr = if (upBase != null && upShift != null) upBase + upShift.roundToLong() else null

        val (cdLabel, cdText) = when {
            isUp -> "Sets in" to formatCountdown(pass.los - now)
            now < pass.aos -> "Rises in" to formatCountdown(pass.aos - now)
            else -> "Set" to "0:00"
        }

        val dur = pass.durationS.coerceAtLeast(1L)
        val track = (0..TRACK_SAMPLES).map { k ->
            val t = pass.aos + dur * k / TRACK_SAMPLES
            val pt = runCatching { tr.look(t.toDouble()) }.getOrDefault(Look(pass.aosAz, 0.0, 0.0, 0.0))
            SkyTrackPoint(pt.az, pt.el, flown = isUp && t <= now)
        }
        val dotLook = if (isUp) l else runCatching { tr.look(pass.aos.toDouble()) }.getOrDefault(l)

        return SatPointSnapshot(
            isUp = isUp,
            isOver = isOver,
            azDeg = az,
            azCompass16 = compass16(l.az),
            azMotionText = azMotion,
            elDeg = el,
            elTrendText = elTrend,
            compassMainText = compassMain,
            compassSubText = compassSub,
            sunMainText = sunMain,
            sunSubText = sunSub,
            downCorrectedHz = downCorr,
            downShiftHz = downShift,
            upCorrectedHz = upCorr,
            upShiftHz = upShift,
            countdownLabel = cdLabel,
            countdownText = cdText,
            riseDirection8 = point8(pass.aosAz),
            track = track,
            dotAzDeg = dotLook.az,
            dotElDeg = dotLook.el,
        )
    }

    private fun roundHalfAway(x: Double): Int =
        (if (x < 0.0) x - 0.5 else x + 0.5).toInt()
}
