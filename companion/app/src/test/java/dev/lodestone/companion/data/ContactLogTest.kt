// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.Locale

class ContactLogTest {

    @Test fun memoryStoreLoadSortedDescending() = runBlocking {
        val s = MemoryContactLogStore()
        s.add(Contact("1", "A", 1000L, 146.52, "FM"))
        s.add(Contact("2", "B", 3000L, 146.54, "FM"))
        s.add(Contact("3", "C", 2000L, 146.53, "FM"))
        val all = s.loadAll()
        assertEquals(3, all.size)
        assertEquals("2", all[0].id)
        assertEquals("1", all[2].id)
    }

    @Test fun memoryStoreAddAndCap() = runBlocking {
        val s = MemoryContactLogStore()
        for (i in 0 until 2500) {
            s.add(Contact("$i", "A", 1000L, 146.52 + i / 1000.0, "FM"))
        }
        val all = s.loadAll()
        assertEquals(2000, all.size)
        assertEquals("500", all[0].id)
        assertEquals("2499", all[1999].id)
    }

    @Test fun memoryStoreUpdateById() = runBlocking {
        val s = MemoryContactLogStore()
        s.add(Contact("1", "A", 1000L, 146.52, "FM"))
        s.update(Contact("1", "A Updated", 2000L, 146.53, "SSB"))
        assertEquals("A Updated", s.loadAll()[0].callsign)
        assertEquals(2000L, s.loadAll()[0].epochMs)
        assertEquals("SSB", s.loadAll()[0].mode)
    }

    @Test fun memoryStoreDeleteById() = runBlocking {
        val s = MemoryContactLogStore()
        s.add(Contact("1", "A", 1000L, 146.52, "FM"))
        s.add(Contact("2", "B", 2000L, 146.54, "FM"))
        s.delete("1")
        val all = s.loadAll()
        assertEquals(1, all.size)
        assertEquals("2", all[0].id)
    }

    @Test fun memoryStoreClear() = runBlocking {
        val s = MemoryContactLogStore()
        s.add(Contact("1", "A", 1000L, 146.52, "FM"))
        s.clear()
        assertEquals(0, s.loadAll().size)
    }

    @Test fun memoryStoreIndependentCallsigns() = runBlocking {
        val s = MemoryContactLogStore()
        s.add(Contact("1", "AA", 1000L, 146.52, "FM"))
        s.add(Contact("2", "AA", 2000L, 146.54, "FM"))
        assertEquals(2, s.loadAll().size)
        s.delete("2")
        assertEquals(1, s.loadAll().size)
        assertEquals("AA", s.loadAll()[0].callsign)
    }
}

class AdifTest {

    @Test fun adifHeaderOrder() {
        val version = "0.1.0"
        val result = Adif.adif(emptyList(), version)
        // Exact order: preamble first (never "<"), then the header tags, then <EOH>, each CRLF-ended.
        assertEquals(
            "Lodestone Companion ADIF Export\r\n<ADIF_VER:5>3.1.4\r\n<PROGRAMID:19>Lodestone Companion\r\n" +
                "<PROGRAMVERSION:5>0.1.0\r\n<EOH>\r\n",
            result,
        )
    }

    @Test fun adifRecordHasRequiredFields() {
        val c = Contact("1", "N0TEST", 1000L, 146.52, "FM", rstSent = "59", rstRcvd = "59")
        val result = Adif.adif(listOf(c), "0.1.0")
        val lines = result.split("\r\n")
        assertTrue(lines.any { it.contains("<CALL:6>N0TEST") })
        assertTrue(lines.any { it.contains("<QSO_DATE:8>") })
        assertTrue(lines.any { it.contains("<TIME_ON:6>") })
        assertTrue(lines.any { it.contains("<FREQ:9>146.52000") })
        assertTrue(lines.any { it.contains("<EOR>") })
    }

    @Test fun contactNoPositionsNoGridSquare() {
        val c = Contact("1", "N0TEST", 1000L, 146.52, "FM")
        val result = Adif.adif(listOf(c), "0.1.0")
        val lines = result.split("\r\n")
        assertTrue(lines.any { it.contains("<EOR>") })
        assertFalse(lines.any { it.contains("GRIDSQUARE") })
        assertFalse(lines.any { it.contains("MY_GRIDSQUARE") })
    }

    @Test fun contactWithPositionsHasGridSquare() {
        val c = Contact("1", "N0TEST", 1000L, 146.52, "FM", stationLat = 40.0, stationLon = -75.0, ownLat = 39.9, ownLon = -75.1)
        val result = Adif.adif(listOf(c), "0.1.0")
        val lines = result.split("\r\n")
        // Whole-field checks: "<GRIDSQUARE:" must not be satisfied by the MY_GRIDSQUARE tag.
        assertTrue(result.contains("<GRIDSQUARE:6>FN20ma"))
        assertTrue(result.contains("<MY_GRIDSQUARE:6>FM29kv"))
    }

    @Test fun bandDerivationEdges() {
        assertEquals("20m", Adif.band(14.000))
        assertEquals("20m", Adif.band(14.350))
        assertEquals(null, Adif.band(14.351))
        assertEquals("6m", Adif.band(50.000))
        assertEquals("2m", Adif.band(144.000))
        assertEquals("2m", Adif.band(148.000))
        assertEquals(null, Adif.band(148.001))
        assertEquals("1.25m", Adif.band(222.000))
        assertEquals("1.25m", Adif.band(225.000))
        assertEquals(null, Adif.band(225.001))
        assertEquals("70cm", Adif.band(420.000))
        assertEquals("70cm", Adif.band(450.000))
        assertEquals(null, Adif.band(450.001))
    }

    @Test fun modeMap() {
        assertEquals("FM", Adif.modeFor(0))
        assertEquals("FM", Adif.modeFor(1))
        assertEquals("AM", Adif.modeFor(2))
        assertEquals("USB", Adif.modeFor(3))
        assertEquals("LSB", Adif.modeFor(4))
        assertEquals("CW", Adif.modeFor(5))
        assertEquals(null, Adif.modeFor(6))
        assertEquals("AM", Adif.modeFor(7))
    }
}

class AdifMoreTest {
    private fun c(mhz: Double, mode: String = "FM", call: String = "N0TEST", comment: String? = null) =
        Contact("1", call, 1_700_000_000_000L, mhz, mode, comment = comment)

    @Test fun sixtyMetreChannelsAndSubband() {
        for (f in listOf(5.3320, 5.3570, 5.4050, 5.4064, 5.3515, 5.3665)) assertEquals("$f", "60m", Adif.band(f))
        for (f in listOf(5.3400, 5.4065, 5.3514, 5.3666)) assertNull("$f", Adif.band(f))
    }

    @Test fun outOfBandFrequenciesHaveNoBandTag() {
        assertNull(Adif.band(162.550))
        assertNull(Adif.band(121.500))
        assertFalse(Adif.adif(listOf(c(162.550)), "0.1.0").contains("<BAND:"))
        assertTrue(Adif.adif(listOf(c(146.52)), "0.1.0").contains("<BAND:2>2m"))
    }

    @Test fun ssbSubmodes() {
        val usb = Adif.adif(listOf(c(14.2, "USB")), "0.1.0")
        assertTrue(usb.contains("<MODE:3>SSB<SUBMODE:3>USB"))
        val lsb = Adif.adif(listOf(c(7.2, "LSB")), "0.1.0")
        assertTrue(lsb.contains("<MODE:3>SSB<SUBMODE:3>LSB"))
        assertFalse(Adif.adif(listOf(c(146.52, "FM")), "0.1.0").contains("SUBMODE"))
    }

    @Test fun nonAsciiAngleBracketAndNewlineBecomeSpaces() {
        val out = Adif.adif(listOf(c(146.52, comment = "caf\u00e9 <b>\r\nok")), "0.1.0")
        // e-acute, '<', CR and LF each become one space, so the length counts bytes: 12.
        assertTrue(out, out.contains("<COMMENT:12>caf   b>  ok"))
    }

    @Test fun freqUsesDotDecimalInACommaLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertTrue(Adif.adif(listOf(c(146.52)), "0.1.0").contains("<FREQ:9>146.52000"))
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test fun goldenRecord() {
        val rec = Contact("1", "N0TEST", 1_700_000_000_000L, 146.52, "FM", "59", "57", "Pat", "hi", 40.0, -75.0, 39.9, -75.1)
        val expected = "<CALL:6>N0TEST<QSO_DATE:8>20231114<TIME_ON:6>221320<FREQ:9>146.52000<BAND:2>2m<MODE:2>FM" +
            "<RST_SENT:2>59<RST_RCVD:2>57<NAME:3>Pat<COMMENT:2>hi<GRIDSQUARE:6>FN20ma<MY_GRIDSQUARE:6>FM29kv<EOR>\r\n"
        assertTrue(Adif.adif(listOf(rec), "0.1.0").endsWith("<EOH>\r\n" + expected))
    }
}

class GridSquareTest {

    @Test fun gridSquareKnownPointZeroZero() {
        assertEquals("JJ00aa", gridSquare(0.0, 0.0))
    }

    @Test fun gridSquarePhiladelphiaArea() {
        val grid = gridSquare(40.1234, -75.4321)
        assertEquals("FN20gc", grid)
    }

    @Test fun gridSquareExactlyPlus90() {
        val grid = gridSquare(90.0, 0.0)
        assertEquals(6, grid.length)
    }

    @Test fun gridSquareExactlyPlus180() {
        val grid = gridSquare(0.0, 180.0)
        assertEquals("RJ90xa", grid)
    }

    @Test fun gridSquareNaNInfinite() {
        assertEquals("", gridSquare(Double.NaN, 0.0))
        assertEquals("", gridSquare(Double.POSITIVE_INFINITY, 0.0))
        assertEquals("", gridSquare(0.0, Double.NEGATIVE_INFINITY))
    }
}