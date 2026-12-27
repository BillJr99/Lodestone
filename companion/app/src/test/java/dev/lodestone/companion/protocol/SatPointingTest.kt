// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import dev.lodestone.companion.sat.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SatPointingTest {

    private fun res(name: String) =
        javaClass.getResourceAsStream("/sat/$name")!!.readBytes().toString(Charsets.UTF_8)

    @Test
    fun readSingleSatelliteUsesReadManyWithCountOne() {
        assertArrayEquals(byteArrayOf(12, 5, 0, 1, 0), SatLink.readSatRequest(5))
        assertThrows(IllegalArgumentException::class.java) { SatLink.readSatRequest(-1) }
        assertThrows(IllegalArgumentException::class.java) { SatLink.readSatRequest(Msg.SATS_MAX) }
    }

    @Test
    fun readSatelliteInfoRequestsOnlyRecordZero() {
        assertArrayEquals(byteArrayOf(13, 0, 0, 1, 0), SatLink.readSatInfoRequest())
    }

    @Test
    fun readSatellitePageRequestsRemainingSlots() {
        assertArrayEquals(byteArrayOf(12, 0, 0, 32, 0), SatLink.readManySatRequest())
        assertArrayEquals(byteArrayOf(12, 8, 0, 24, 0), SatLink.readManySatRequest(8))
        assertArrayEquals(byteArrayOf(12, 31, 0, 1, 0), SatLink.readManySatRequest(31))
        assertThrows(IllegalArgumentException::class.java) { SatLink.readManySatRequest(-1) }
        assertThrows(IllegalArgumentException::class.java) { SatLink.readManySatRequest(Msg.SATS_MAX) }
    }

    @Test
    fun usedSatelliteRequestHasNoCount() {
        assertArrayEquals(byteArrayOf(12, 0, 0), SatLink.usedSatRequest(0))
    }

    @Test
    fun linkReadManyParsesEncodedSatRecordsAndRejectsBadLength() {
        val sets = OmmJson.parse(res("amateur.json")).sets
        val tps = SatNogs.parse(res("satnogs-transmitters.json"))
        val state = SatState(sets, tps)
        val sat = state.satellites.first()
        val encoded = SatWire.encode(sat)

        val payload = Writer()
            .u16(1) // next index
            .u16(0) // slot index 0
            .u8(encoded.size)
            .bytes(encoded)
            .toBytes()

        val (next, records) = SatLink.parseReadManySat(payload)
        assertEquals(1, next)
        assertEquals(1, records.size)
        assertEquals(0, records[0].first)
        assertEquals(sat.norad.toLong(), records[0].second.norad)
        assertEquals(sat.shortName, records[0].second.name)

        // Truncated record fails decoding
        val badPayload = Writer().u16(0).u16(0).u8(10).bytes(ByteArray(10)).toBytes()
        assertThrows(IllegalArgumentException::class.java) { SatLink.parseReadManySat(badPayload) }
    }

    @Test
    fun magneticAndFromSunMatchRadioLookVectors() {
        // Exact vectors from crates/ferrite-core/src/sat/look.rs tests
        assertEquals(196, SatPointing.magnetic(212.0, 160)) // 212 deg true, 16.0 deg E
        assertEquals(349, SatPointing.magnetic(5.0, 160))   // wrap across 0 deg
        assertEquals(20, SatPointing.magnetic(5.0, -150))   // 15.0 deg W

        assertEquals(30 to 15, SatPointing.fromSun(210.0, 40.0, 180.0, 25.0))
        assertEquals(-20 to -10, SatPointing.fromSun(350.0, 15.0, 10.0, 25.0))
        assertEquals(20 to 0, SatPointing.fromSun(10.0, 20.0, 350.0, 20.0))
    }

    @Test
    fun sunAzElMatchesSummerSolsticeNoonAtOttawa() {
        // 2026-06-21 16:58 UTC (~local solar noon at 45.3N, -75.6E): sun is south (~180 deg) and high (~68 deg)
        val unix = 1_782_061_080L
        val (az, el) = SatPointing.sunAzEl(45.3, -75.6, unix)
        assertTrue("expected sun near south at local noon, got az=$az", abs(az - 180.0) < 5.0)
        assertTrue("expected high summer solstice elevation, got el=$el", el in 65.0..71.0)
    }

    @Test
    fun skyPlotProjectionAndHelpersMatchRadioGeometry() {
        // Zenith (el=90) maps to center (cx, cy)
        val (zx, zy) = SatPointing.skyPlotPoint(123.0, 90.0, 100f, 100f, 50f)
        assertEquals(100f, zx, 0.01f)
        assertEquals(100f, zy, 0.01f)

        // Horizon north (az=0, el=0) maps to (cx, cy - r)
        val (nx, ny) = SatPointing.skyPlotPoint(0.0, 0.0, 100f, 100f, 50f)
        assertEquals(100f, nx, 0.01f)
        assertEquals(50f, ny, 0.01f)

        // Horizon east (az=90, el=0) maps to (cx + r, cy)
        val (ex, ey) = SatPointing.skyPlotPoint(90.0, 0.0, 100f, 100f, 50f)
        assertEquals(150f, ex, 0.01f)
        assertEquals(100f, ey, 0.01f)

        // Azimuth rate across 359 -> 1 wraps to +2 deg/s
        assertEquals(2.0, SatPointing.azRateDegPerSec(359.0, 1.0), 1e-6)
        assertEquals(-2.0, SatPointing.azRateDegPerSec(1.0, 359.0), 1e-6)

        assertEquals("SW", SatPointing.point8(225.0))
        assertEquals("0:05", SatPointing.formatCountdown(5))
        assertEquals("12:34", SatPointing.formatCountdown(12 * 60 + 34))
        assertEquals("1h03", SatPointing.formatCountdown(3600 + 3 * 60 + 12))
    }

    @Test
    fun computePointingProducesBeforeRiseAndOverheadSnapshots() {
        val start = JSONObject(res("reference.json")).getDouble("start").toLong()
        val state = SatState(OmmJson.parse(res("amateur.json")).sets, SatNogs.parse(res("satnogs-transmitters.json")))
        val obs = Observer(45.3, -75.7, 0.0)
        val sat = state.satellites.first { it.norad == 27607 } // SO-50
        val pass = PassPredictor.passes(sat.elements, obs, start, 86_400, 10.0).first()

        val before = SatPointing.compute(sat, pass, obs, now = pass.aos - 120, declTenthDeg = -130)
        assertFalse(before.isUp)
        assertEquals("where it rises", before.azMotionText)
        assertTrue(before.elTrendText.startsWith("rising"))
        assertTrue(before.compassSubText.contains("magnetic 13"))
        assertEquals(25, before.track.size)

        val during = SatPointing.compute(sat, pass, obs, now = (pass.aos + pass.tca) / 2, declTenthDeg = null)
        assertTrue(during.isUp)
        assertTrue(during.azMotionText.startsWith("moving "))
        assertEquals("true bearing", during.compassSubText)
        assertTrue(during.track.any { it.flown })
    }
}
