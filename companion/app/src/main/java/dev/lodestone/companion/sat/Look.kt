// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.sat

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** Speed of light, km/s. */
const val C_KM_S = 299_792.458

/** Earth's rotation rate, rad/s (the same as the firmware's look.rs). */
private const val OMEGA = 7.2921159e-5

/**
 * Greenwich mean sidereal time (IAU-1982, Vallado's `gstime`) in radians at UTC [unix], taking UT1 as UTC (under a
 * second apart; the radio does the same, crates/ferrite-core/src/sat/look.rs `gmst`).
 */
fun gmst(unix: Double): Double {
    val tut1 = (unix / 86_400.0 + 2_440_587.5 - 2_451_545.0) / 36_525.0
    var temp = -6.2e-6 * tut1 * tut1 * tut1 + 0.093104 * tut1 * tut1 + (876_600.0 * 3600.0 + 8_640_184.812866) * tut1 + 67_310.54841
    temp = Math.toRadians(temp / 240.0) % (2.0 * PI)
    if (temp < 0.0) temp += 2.0 * PI
    return temp
}

/** Where a satellite is from the observer: azimuth and elevation (degrees), range (km), range rate (km/s, + going away). */
data class Look(val az: Double, val el: Double, val rangeKm: Double, val rateKmS: Double) {
    /** The Doppler shift heard on a downlink at [hz]: positive while the satellite comes closer. */
    fun downShiftHz(hz: Long): Double = -hz * rateKmS / C_KM_S
    /** The correction to transmit on an uplink at [hz] so the satellite hears [hz]: negative while it comes closer. */
    fun upShiftHz(hz: Long): Double = hz * rateKmS / C_KM_S
}

/** An observer on the WGS-84 ellipsoid: latitude and longitude in degrees (north and east positive), height in metres. */
class Observer(val latDeg: Double, val lonDeg: Double, val altM: Double = 0.0) {
    private val lat = Math.toRadians(latDeg)
    private val lon = Math.toRadians(lonDeg)
    private val sl = sin(lat); private val cl = cos(lat)
    private val so = sin(lon); private val co = cos(lon)
    private val ecef: DoubleArray = run {
        val a = 6378.137
        val e2 = 6.69437999014e-3
        val n = a / sqrt(1.0 - e2 * sl * sl)
        val h = altM / 1000.0
        doubleArrayOf((n + h) * cl * co, (n + h) * cl * so, (n * (1.0 - e2) + h) * sl)
    }

    /** The look at UTC [unix] for a TEME state at that time. */
    fun look(s: TemeState, unix: Double): Look {
        val th = gmst(unix)
        val st = sin(th); val ct = cos(th)
        val r = s.r; val v = s.v
        val x = ct * r[0] + st * r[1]
        val y = -st * r[0] + ct * r[1]
        val vx = ct * v[0] + st * v[1] + OMEGA * y
        val vy = -st * v[0] + ct * v[1] - OMEGA * x
        val d0 = x - ecef[0]; val d1 = y - ecef[1]; val d2 = r[2] - ecef[2]
        val range = sqrt(d0 * d0 + d1 * d1 + d2 * d2)
        val rate = (d0 * vx + d1 * vy + d2 * v[2]) / range
        val south = sl * co * d0 + sl * so * d1 - cl * d2
        val east = -so * d0 + co * d1
        val up = cl * co * d0 + cl * so * d1 + sl * d2
        val el = Math.toDegrees(atan2(up, sqrt(south * south + east * east)))
        var az = Math.toDegrees(atan2(east, -south))
        if (az < 0.0) az += 360.0
        return Look(az, el, range, rate)
    }
}

/** One satellite tracked from one observer. */
class Tracker(val elements: OrbitElements, val observer: Observer, grav: Grav = Grav.WGS84) {
    private val sgp4 = Sgp4(elements, grav)
    fun look(unix: Double): Look = observer.look(sgp4.at(unix), unix)
    fun elevation(unix: Long): Double = runCatching { look(unix.toDouble()).el }.getOrDefault(-90.0)
}

/** One pass: rise and set (UTC seconds; the first second above the horizon, the first below), the highest point. */
data class SatPass(
    val norad: Int,
    val aos: Long,
    val los: Long,
    val tca: Long,
    val maxEl: Double,
    val aosAz: Double,
    val losAz: Double,
) {
    val durationS: Long get() = los - aos
    fun up(now: Long) = now in aos until los
}

/**
 * Pass prediction, the same search as the radio's (crates/ferrite-core/src/sat/pass.rs): a coarse scan of the
 * elevation (30 s steps near the horizon, longer far below it), each horizon crossing found by bisection to the second,
 * and the highest point by a golden-section search between rise and set.
 */
object PassPredictor {
    const val STEP_S = 30L
    /** How far before the window a pass under way is looked for. */
    const val BACK_S = 1_800L

    /** The radio's adaptive step: 30 s from 15 degrees below the horizon up, longer further down (to 3 minutes). */
    fun stepFor(el: Double): Long = if (el >= -15.0) STEP_S else minOf(180L, STEP_S + ((-15.0 - el) * 10.0).toLong())

    /** Passes of [el] seen from [obs] that end after [from] and rise before [from] + [spanS], with a highest point of [minEl] or more. */
    fun passes(el: OrbitElements, obs: Observer, from: Long, spanS: Long = 86_400, minEl: Double = 0.0, grav: Grav = Grav.WGS84): List<SatPass> {
        val tr = try { Tracker(el, obs, grav) } catch (e: Sgp4Exception) { return emptyList() }
        val out = ArrayList<SatPass>()
        val end = from + spanS
        var t = from - BACK_S
        var prevT = t
        var prev = tr.elevation(t)
        var aos: Long? = null
        // a pass already up at the start of the scan: walk back to its rise
        if (prev >= 0.0) {
            var b = t
            while (tr.elevation(b) >= 0.0 && t - b < 3 * 3600) b -= STEP_S
            aos = edge(tr, b, b + STEP_S, true)
        }
        while (t <= end || aos != null) {
            t += stepFor(prev)
            val e = tr.elevation(t)
            if (aos == null && e >= 0.0 && prev < 0.0) {
                if (prevT >= end) break
                aos = edge(tr, prevT, t, true)
            } else if (aos != null && e < 0.0) {
                val los = edge(tr, prevT, t, false)
                if (los > from) {
                    val (tca, maxEl) = top(tr, aos, los)
                    if (maxEl >= minEl) {
                        val aosAz = runCatching { tr.look(aos.toDouble()).az }.getOrDefault(0.0)
                        val losAz = runCatching { tr.look(los.toDouble()).az }.getOrDefault(0.0)
                        out.add(SatPass(el.norad, aos, los, tca, maxEl, aosAz, losAz))
                    }
                }
                aos = null
                if (t > end) break
            }
            prev = e
            prevT = t
            if (t > end + 6 * 3600) break // a stuck scan never runs away
        }
        return out
    }

    /** The second the elevation crosses 0 between [lo] and [hi]: the first second above for a rise, the first below for a set. */
    internal fun edge(tr: Tracker, lo0: Long, hi0: Long, rising: Boolean): Long {
        var lo = lo0; var hi = hi0
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            val above = tr.elevation(mid) >= 0.0
            if (above == rising) hi = mid else lo = mid
        }
        return hi
    }

    /** The highest point between rise and set: golden-section search, to the second. */
    internal fun top(tr: Tracker, aos: Long, los: Long): Pair<Long, Double> {
        val g = (sqrt(5.0) - 1.0) / 2.0
        var a = aos.toDouble(); var b = los.toDouble()
        var c = b - g * (b - a); var d = a + g * (b - a)
        var fc = tr.elevation(c.roundToLong()); var fd = tr.elevation(d.roundToLong())
        while (b - a > 1.0) {
            if (fc > fd) { b = d; d = c; fd = fc; c = b - g * (b - a); fc = tr.elevation(c.roundToLong()) }
            else { a = c; c = d; fc = fd; d = a + g * (b - a); fd = tr.elevation(d.roundToLong()) }
        }
        val t = floor((a + b) / 2.0 + 0.5).toLong()
        val e = runCatching { tr.look(t.toDouble()).el }.getOrDefault(0.0)
        return t to e
    }

    /** Every satellite's passes, merged in rise order. */
    fun all(sats: List<OrbitElements>, obs: Observer, from: Long, spanS: Long = 86_400, minEl: Double = 0.0): List<SatPass> =
        sats.flatMap { passes(it, obs, from, spanS, minEl) }.sortedWith(compareBy({ it.aos }, { it.norad }))
}

/** Compass point (16 winds) for a bearing in degrees. */
fun compass16(deg: Double): String {
    val p = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
    return p[(((deg % 360.0 + 360.0) % 360.0 + 11.25) / 22.5).toInt() % 16]
}
