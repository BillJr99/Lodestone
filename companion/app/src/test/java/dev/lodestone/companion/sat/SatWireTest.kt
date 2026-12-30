// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.junit.Assert.*
import org.junit.Test

/** The `what::SAT` and `what::SAT_INFO` records against crates/ferrite-core/src/sat/wire.rs (layout at wire.rs:5-20, checks at wire.rs:62-109). */
class SatWireTest {
    private fun so50(): Satellite {
        val e = TleParser.parsePair("SO-50", "1 27607U 02058C   26304.82911449  .00000904  00000+0  12403-3 0  9995",
            "2 27607  64.5527  66.1378 0068979 237.1936 122.2515 14.83296838284727")!!
        return Satellite(e, "SO-50", listOf(Transponder(145_850_000, 436_795_000, 670, 744, TpKind.Voice)), "test", SatWire.UHF_ONLY)
    }

    private fun le32(b: ByteArray, o: Int) = (0 until 4).fold(0L) { a, k -> a or ((b[o + k].toLong() and 0xFF) shl (8 * k)) }

    /** wire.rs `a_record_round_trips`: 152 bytes, the catalogue number at 4-7, SO-50's arming tone at 82-83. */
    @Test fun aRecordRoundTripsAtTheFirmwareOffsets() {
        val b = SatWire.encode(so50())
        assertEquals(152, b.size)
        assertEquals(27_607L, le32(b, 4))
        assertEquals(744, (b[82].toInt() and 0xFF) or ((b[83].toInt() and 0xFF) shl 8))
        assertEquals(670, (b[80].toInt() and 0xFF) or ((b[81].toInt() and 0xFF) shl 8))
        assertEquals(14_585_000L, le32(b, 72)); assertEquals(43_679_500L, le32(b, 76)); assertEquals(0, b[84].toInt())
        assertEquals(0, b[0].toInt()); assertEquals(SatWire.UHF_ONLY, b[1].toInt()); assertEquals(1, b[2].toInt()); assertEquals(0, b[3].toInt())
        assertEquals("SO-50", String(b, 8, 5, Charsets.US_ASCII)); assertTrue((13 until 24).all { b[it].toInt() == 0 })
        assertEquals(645_527_000L, le32(b, 32)); assertEquals(661_378_000L, le32(b, 36)); assertEquals(2_371_936_000L, le32(b, 40)); assertEquals(1_222_515_000L, le32(b, 44))
        assertEquals(68_979L, le32(b, 48)); assertEquals(1_483_296_838L, le32(b, 52))
        assertTrue((60 until 72).all { b[it].toInt() == 0 }); assertTrue((88 until 152).all { b[it].toInt() == 0 })
        val w = SatWire.decode(b).getOrThrow()
        assertEquals(SatWire.toWire(so50()).copy(tps = w.tps), w)
        assertEquals(so50().transponders.map { it.copy(label = "") }, w.tps)
        assertArrayEquals(b, SatWire.encode(w))
    }

    @Test fun writesTheEarliestNonexpiredPassInUnixSeconds() {
        val sat = so50()
        val aos = 1_793_500_000L
        val pass = SatPass(sat.norad, aos, aos + 600, aos + 272, 36.6, 115.2, 359.8)
        val passes = listOf(
            pass.copy(aos = aos + 1_000, los = aos + 1_600, tca = aos + 1_300),
            pass.copy(norad = sat.norad + 1, aos = aos - 5),
            pass.copy(aos = aos - 400, los = aos + 1),
            pass,
        )
        val b = SatWire.encode(sat, passes, aos + 1)
        val base = SatWire.encode(sat)
        assertEquals(152, b.size)
        assertEquals(aos, le32(b, 60))
        assertArrayEquals(byteArrayOf(0x58, 0x02, 0x10, 0x01, 37, 58, 0, 1), b.copyOfRange(64, 72))
        assertArrayEquals(base.copyOfRange(0, 60), b.copyOfRange(0, 60))
        assertArrayEquals(base.copyOfRange(72, 152), b.copyOfRange(72, 152))
        assertTrue(SatWire.decode(b).isSuccess)
        assertTrue(SatWire.decode(b.copyOf().also { it[71] = 2 }).isFailure)
    }

    @Test fun usesMidpointWithoutPeakTimeAndLeavesZerosWithoutAPass() {
        val sat = so50()
        val aos = 1_793_500_000L
        val pass = SatPass(sat.norad, aos, aos + 601, 0, 90.0, 0.0, 358.0)
        val b = SatWire.encode(sat, listOf(pass), aos)
        assertArrayEquals(byteArrayOf(0x59, 0x02, 0x2C, 0x01, 90, 0, 179.toByte(), 1), b.copyOfRange(64, 72))
        assertArrayEquals(SatWire.encode(sat), SatWire.encode(sat, emptyList(), aos))
        assertArrayEquals(SatWire.encode(sat), SatWire.encode(sat, listOf(pass), pass.los))
        val nearClockLimit = pass.copy(aos = 0xFFFF_FFFFL - 610, los = 0xFFFF_FFFFL - 9)
        assertArrayEquals(SatWire.encode(sat), SatWire.encode(sat, listOf(nearClockLimit), aos))
    }

    /** A catalogue number above 99999 fits the record's u32 (wire.rs:16, `Sat::id: u32` in sat/mod.rs:155). */
    @Test fun bigCatalogueNumbersFit() {
        val e = so50().elements.copy(norad = 101_095)
        val b = SatWire.encode(Satellite(e, "AO-130", listOf(Transponder(0, 436_000_000, kind = TpKind.Beacon)), "test"))
        assertEquals(101_095L, le32(b, 4))
        assertEquals(101_095L, SatWire.decode(b).getOrThrow().norad)
    }

    /** wire.rs `refuses_what_isnt_a_satellite`: SAT-13 bands, the name, the transponder count, the length; tones to 254.1 Hz. */
    @Test fun refusesWhatTheRadioRefuses() {
        val tenMetres = SatWire.encode(so50().copy(transponders = listOf(Transponder(0, 294_000_000))))
        assertTrue(SatWire.decode(tenMetres).exceptionOrNull()!!.message!!.contains("SAT-13"))
        val noName = SatWire.encode(so50()).also { it[8] = 0 }
        assertTrue(SatWire.decode(noName).isFailure)
        val six = SatWire.encode(so50()).also { it[2] = 6 }
        assertTrue(SatWire.decode(six).isFailure)
        assertTrue(SatWire.decode(SatWire.encode(so50()).copyOf(100)).isFailure)
        val loud = SatWire.encode(so50().copy(transponders = listOf(Transponder(145_850_000, 436_795_000, 2_542))))
        assertTrue(SatWire.decode(loud).exceptionOrNull()!!.message!!.contains("254.1"))
        assertTrue(runCatching { SatWire.encode(so50().copy(shortName = "A NAME LONGER THAN 16")) }.isFailure)
        // the 70 cm band edge is in, 440.01 MHz is out
        assertTrue(SatWire.decode(SatWire.encode(so50().copy(transponders = listOf(Transponder(0, 440_000_000))))).isSuccess)
        assertTrue(SatWire.decode(SatWire.encode(so50().copy(transponders = listOf(Transponder(0, 440_010_000))))).isFailure)
    }

    /** wire.rs `info_and_prefs`: the info record, "none" as 0x7FFF, declination within 180 degrees. */
    @Test fun info() {
        val i = SatWire.Info(-130, 1_793_500_000, 1_793_541_600)
        val b = SatWire.encodeInfo(i)
        assertEquals(16, b.size)
        assertEquals(i, SatWire.decodeInfo(b).getOrThrow())
        assertNull(SatWire.decodeInfo(SatWire.encodeInfo(SatWire.Info(null, 0, 0))).getOrThrow().decl)
        assertEquals(0xFF.toByte(), SatWire.encodeInfo(SatWire.Info(null, 0, 0))[0]); assertEquals(0x7F.toByte(), SatWire.encodeInfo(SatWire.Info(null, 0, 0))[1])
        // Sweep item 9 clamps a declination outside the radio's range instead of writing one it would refuse.
        assertEquals(1_800, SatWire.decodeInfo(SatWire.encodeInfo(SatWire.Info(2000, 0, 0))).getOrThrow().decl)
        assertTrue(SatWire.decodeInfo(ByteArray(15)).isFailure)
    }

    /**
     * Sweep item 9: encodeInfo used to write a declination outside -180.0..180.0, which decodeInfo and the radio both
     * refuse, so the info record never reached the radio. It is clamped now.
     */
    @Test fun encodeInfoClampsADeclinationOutsideTheRadiosRange() {
        for (decl in listOf(-2_000, 2_000, 99_999)) {
            val b = SatWire.encodeInfo(SatWire.Info(decl, 1, 2))
            val back = SatWire.decodeInfo(b).getOrThrow()
            assertTrue("a declination of $decl survived", kotlin.math.abs(back.decl!!) <= 1_800)
        }
        assertEquals(-1_800, SatWire.decodeInfo(SatWire.encodeInfo(SatWire.Info(-2_000, 0, 0))).getOrThrow().decl)
        assertEquals(1_800, SatWire.decodeInfo(SatWire.encodeInfo(SatWire.Info(2_000, 0, 0))).getOrThrow().decl)
        assertNull(SatWire.decodeInfo(SatWire.encodeInfo(SatWire.Info(null, 0, 0))).getOrThrow().decl)
    }

    /** Every satellite the catalogue builds from the fixtures encodes to a record the radio accepts. */
    @Test fun everyCatalogueSatelliteIsAcceptable() {
        val sats = SatCatalog.build(OmmJson.parse(satRes("amateur.json")).sets, SatNogs.parse(satRes("satnogs-transmitters.json")), emptyList())
        assertTrue(sats.size >= 6)
        for (s in sats) assertTrue(s.shortName, SatWire.decode(SatWire.encode(s)).isSuccess)
    }
}
