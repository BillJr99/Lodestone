// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

fun satRes(name: String): String = SatMathTest::class.java.getResourceAsStream("/sat/$name")!!.readBytes().toString(Charsets.UTF_8)

/**
 * The pass math against references made outside this app (resources/sat/gen_reference.py, run in a container: the
 * `sgp4` package, which is Vallado's own SGP4, and Skyfield). Fixed element sets and fixed times only: no clock, no
 * network.
 */
class SatMathTest {
    private val ref = JSONObject(satRes("reference.json"))
    private val omm = OmmJson.parse(satRes("amateur.json")).sets.associateBy { it.norad }

    private fun arr(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }

    /** Vallado's verification satellite 00005 (SGP4-VER.TLE), WGS-72: position to 0.1 m, velocity to 0.1 mm/s, out to two days. */
    @Test fun valladoVerificationSatellite() {
        val el = TleParser.parse("1 00005U 58002B   00179.78495062  .00000023  00000-0  28098-4 0  4753\n2 00005  34.2682 348.7242 1859667 331.7664  19.3264 10.82419157413667").sets.single()
        val g = Sgp4(el, Grav.WGS72)
        val vs = ref.getJSONArray("vallado")
        assertEquals(6, vs.length())
        var worstR = 0.0; var worstV = 0.0
        for (k in 0 until vs.length()) {
            val o = vs.getJSONObject(k)
            val s = g.propagate(o.getDouble("min"))
            val r = arr(o.getJSONArray("r")); val v = arr(o.getJSONArray("v"))
            for (i in 0..2) { worstR = maxOf(worstR, abs(s.r[i] - r[i])); worstV = maxOf(worstV, abs(s.v[i] - v[i])) }
        }
        println("SGP4 00005 WGS-72: worst position ${worstR * 1000} m, velocity ${worstV * 1e6} mm/s")
        assertTrue("position $worstR km", worstR < 1e-4)
        assertTrue("velocity $worstV km/s", worstV < 1e-7)
        // the published first line of SGP4-VER's output for 00005 at 0 minutes
        val s0 = g.propagate(0.0)
        assertEquals(7022.46529266, s0.r[0], 1e-6); assertEquals(-1400.08296755, s0.r[1], 1e-6); assertEquals(0.03995155, s0.r[2], 1e-6)
    }

    /** CelesTrak elements, WGS-84 (the radio's constants): the same numbers as the reference to 0.1 m. */
    @Test fun wgs84MatchesTheReference() {
        val vs = ref.getJSONArray("wgs84")
        var worst = 0.0
        for (k in 0 until vs.length()) {
            val o = vs.getJSONObject(k)
            val s = Sgp4(omm.getValue(o.getInt("norad")), Grav.WGS84).propagate(o.getDouble("min"))
            val r = arr(o.getJSONArray("r"))
            for (i in 0..2) worst = maxOf(worst, abs(s.r[i] - r[i]))
        }
        println("SGP4 WGS-84, ${vs.length()} states: worst position ${worst * 1000} m")
        assertEquals(20, vs.length())
        assertTrue("position $worst km", worst < 1e-4)
    }

    /** Azimuth and elevation within 0.1 degree, range within 1 km and range rate within 30 Hz of Doppler at 437.8 MHz of Skyfield's. */
    @Test fun looksMatchSkyfield() {
        val ls = ref.getJSONArray("looks")
        var worstDeg = 0.0; var worstKm = 0.0; var worstHz = 0.0
        for (k in 0 until ls.length()) {
            val o = ls.getJSONObject(k)
            val obs = Observer(o.getDouble("lat"), o.getDouble("lon"), o.getDouble("alt"))
            val l = Tracker(omm.getValue(o.getInt("norad")), obs).look(o.getDouble("t"))
            worstDeg = maxOf(worstDeg, apart(l.az, l.el, o.getDouble("az"), o.getDouble("el")))
            worstKm = maxOf(worstKm, abs(l.rangeKm - o.getDouble("range")))
            worstHz = maxOf(worstHz, abs(l.rateKmS - o.getDouble("rate")) / C_KM_S * 437.8e6)
        }
        println("Looks vs Skyfield, ${ls.length()} samples: worst ${"%.4f".format(worstDeg)} deg, ${"%.3f".format(worstKm)} km, ${"%.1f".format(worstHz)} Hz at 437.8 MHz")
        assertEquals(80, ls.length())
        assertTrue("pointing $worstDeg", worstDeg < 0.1)
        assertTrue("range $worstKm", worstKm < 1.0)
        assertTrue("doppler $worstHz", worstHz < 30.0)
    }

    /**
     * Every pass Skyfield finds over 24 hours (rise, culmination and set at 0 degrees) for five satellites from two
     * observers: rise and set within 3 s, culmination within 10 s and 0.1 degree; and no pass of ours that Skyfield
     * does not have.
     */
    @Test fun passesMatchSkyfield() {
        val start = ref.getDouble("start").toLong()
        val ps = ref.getJSONArray("passes")
        val byObs = HashMap<String, MutableList<JSONObject>>()
        for (k in 0 until ps.length()) ps.getJSONObject(k).let { byObs.getOrPut(it.getString("observer")) { ArrayList() }.add(it) }
        var matched = 0; var worstEdge = 0L; var worstTca = 0L; var worstEl = 0.0
        for ((_, list) in byObs) {
            val o0 = list.first()
            val obs = Observer(o0.getDouble("lat"), o0.getDouble("lon"), o0.getDouble("alt"))
            for (norad in list.map { it.getInt("norad") }.distinct()) {
                val ours = PassPredictor.passes(omm.getValue(norad), obs, start, 86_400)
                val theirs = list.filter { it.getInt("norad") == norad && it.getDouble("aos") >= start && it.getDouble("aos") < start + 86_400 }
                for (t in theirs) {
                    val p = ours.minByOrNull { abs(it.aos - t.getDouble("aos")) }
                    assertNotNull("no pass for ${t}", p)
                    p!!
                    // a rise is the first whole second above the horizon: within a second of the exact time, plus the frames
                    worstEdge = maxOf(worstEdge, abs(p.aos - Math.round(t.getDouble("aos"))), abs(p.los - Math.round(t.getDouble("los"))))
                    worstTca = maxOf(worstTca, abs(p.tca - Math.round(t.getDouble("tca"))))
                    worstEl = maxOf(worstEl, abs(p.maxEl - t.getDouble("max_el")))
                    matched++
                }
                for (p in ours.filter { it.aos >= start }) assertTrue("extra pass $p", theirs.any { abs(it.getDouble("aos") - p.aos) < 30 })
            }
        }
        println("Passes vs Skyfield: $matched matched; worst rise/set ${worstEdge}s, culmination ${worstTca}s, max elevation ${"%.3f".format(worstEl)} deg")
        assertTrue(matched >= 60)
        assertTrue("edge $worstEdge", worstEdge <= 3)
        assertTrue("tca $worstTca", worstTca <= 10)
        assertTrue("max el $worstEl", worstEl < 0.1)
    }

    /** Doppler signs (the radio's look.rs `down_shift`): coming closer at rise is heard high, going away at set low, about zero at culmination; at most about 10 kHz on 70 cm. */
    @Test fun dopplerAcrossAPass() {
        val obs = Observer(45.3, -75.7, 70.0)
        val start = ref.getDouble("start").toLong()
        val p = PassPredictor.passes(omm.getValue(25544), obs, start).maxBy { it.maxEl }
        val tr = Tracker(omm.getValue(25544), obs)
        val f = 437_800_000L
        val rise = tr.look(p.aos.toDouble()).downShiftHz(f)
        val top = tr.look(p.tca.toDouble()).downShiftHz(f)
        val set = tr.look(p.los.toDouble()).downShiftHz(f)
        println("ISS pass max ${"%.1f".format(p.maxEl)} deg: Doppler at 437.8 MHz ${rise.toInt()} Hz, ${top.toInt()} Hz, ${set.toInt()} Hz")
        assertTrue(rise > 5_000 && rise < 10_500)
        assertTrue(set < -5_000 && set > -10_500)
        assertTrue(abs(top) < 600)
        assertEquals(-tr.look(p.aos.toDouble()).upShiftHz(f), rise, 1e-9)
    }

    @Test fun deepSpaceIsNotPredicted() {
        val ao10 = omm.values.first { it.name.contains("AO-10") }
        assertTrue(ao10.deepSpace)
        assertTrue(runCatching { Sgp4(ao10) }.isFailure)
        assertTrue(PassPredictor.passes(ao10, Observer(45.3, -75.7), ref.getDouble("start").toLong()).isEmpty())
    }

    @Test fun compassPoints() {
        assertEquals("N", compass16(0.0)); assertEquals("N", compass16(359.0)); assertEquals("ENE", compass16(67.5)); assertEquals("S", compass16(180.0)); assertEquals("NNW", compass16(-20.0))
    }

    private fun apart(az1: Double, el1: Double, az2: Double, el2: Double): Double {
        fun v(az: Double, el: Double) = doubleArrayOf(cos(Math.toRadians(el)) * cos(Math.toRadians(az)), cos(Math.toRadians(el)) * sin(Math.toRadians(az)), sin(Math.toRadians(el)))
        val a = v(az1, el1); val b = v(az2, el2)
        return Math.toDegrees(acos((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1.0, 1.0)))
    }

    @Suppress("unused") private fun norm(x: DoubleArray) = sqrt(x.sumOf { it * it })
}
