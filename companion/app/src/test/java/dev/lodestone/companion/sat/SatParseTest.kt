// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** CelesTrak's two forms (resources/sat/amateur.tle and amateur.json, downloaded 2026-12-05) and SatNOGS DB's transmitters (resources/sat/satnogs-transmitters.json). */
class SatParseTest {
    private val tle = TleParser.parse(satRes("amateur.tle"))
    private val json = OmmJson.parse(satRes("amateur.json"))

    /** 94 in the TLE form, 97 in JSON: the three above 99999 exist only in JSON (research.md); the 94 agree. */
    @Test fun bothFormsAgree() {
        assertEquals(94, tle.sets.size); assertEquals(0, tle.skipped)
        assertEquals(97, json.sets.size); assertEquals(0, json.skipped)
        val only = json.sets.map { it.norad }.toSet() - tle.sets.map { it.norad }.toSet()
        assertEquals(setOf(100465, 101095, 101098), only)
        val j = json.sets.associateBy { it.norad }
        for (t in tle.sets) {
            val o = j.getValue(t.norad)
            assertTrue("epoch ${t.norad}", kotlin.math.abs(t.epochMicros - o.epochMicros) <= 1_000)
            // to the TLE columns' precision (JSON sometimes carries one more digit): angles 4 decimals, ecc 7 (truncated), mean motion 8, B* 5 significant
            assertEquals(o.inclDeg, t.inclDeg, 5.1e-5); assertEquals(o.raanDeg, t.raanDeg, 5.1e-5); assertEquals(o.ecc, t.ecc, 1.01e-7)
            assertEquals(o.argpDeg, t.argpDeg, 5.1e-5); assertEquals(o.maDeg, t.maDeg, 5.1e-5); assertEquals(o.meanMotion, t.meanMotion, 5.1e-9)
            assertEquals(o.bstar, t.bstar, kotlin.math.abs(o.bstar) * 1e-4 + 1e-12)
            // the TLE form shortens some long names with a * ("(RS46S)" is "(R*)")
            assertTrue(t.name, o.name == t.name || ("*" in t.name && o.name.startsWith(t.name.substringBefore("*"))))
        }
    }

    /** The radio's own reading of the same ISS TLE (crates/ferrite-core/src/sat/tle.rs:182-193): the record's integers are the same. */
    @Test fun sameIntegersAsTheFirmware() {
        val l1 = "1 25544U 98067A   26304.75703384  .00006360  00000+0  12291-3 0  9994"
        val l2 = "2 25544  51.6332 344.2755 0007028 332.5119  27.5497 15.49131714592920"
        val e = TleParser.parsePair("ISS (ZARYA)", l1, l2)!!
        val w = SatWire.toWire(Satellite(e, "ISS", listOf(Transponder(0, 437_800_000)), "test"))
        assertEquals(listOf(516_332_000L, 3_442_755_000L, 7028L, 3_325_119_000L, 275_497_000L, 1_549_131_714L), listOf(w.incl, w.raan, w.ecc, w.argp, w.ma, w.n))
        assertEquals(1_793_470_207L, w.epoch + SatWire.Y2000)
        assertEquals(723, w.epochMs)
        assertEquals(1.2291e-4, java.lang.Float.intBitsToFloat(w.bstarBits).toDouble(), 1e-9)
        // the OMM form of it (tle.rs:199) reads to the same record
        val o = OmmJson.parse("""[{"OBJECT_NAME":"ISS (ZARYA)","NORAD_CAT_ID":25544,"EPOCH":"2026-10-31T18:10:07.723776","MEAN_MOTION":15.49131714,"ECCENTRICITY":0.0007028,"INCLINATION":51.6332,"RA_OF_ASC_NODE":344.2755,"ARG_OF_PERICENTER":332.5119,"MEAN_ANOMALY":27.5497,"BSTAR":0.00012291}]""").sets.single()
        val w2 = SatWire.toWire(Satellite(o, "ISS", listOf(Transponder(0, 437_800_000)), "test"))
        assertEquals(w.copy(bstarBits = 0), w2.copy(bstarBits = 0))
    }

    /** Alpha-5: a letter for the ten-thousands, I and O skipped. */
    @Test fun alpha5() {
        assertEquals(101_095, TleParser.catalog("A1095")); assertEquals(100_000, TleParser.catalog("A0000"))
        assertEquals(180_000, TleParser.catalog("J0000")); assertEquals(230_000, TleParser.catalog("P0000")); assertEquals(339_999, TleParser.catalog("Z9999"))
        assertNull(TleParser.catalog("I0000")); assertNull(TleParser.catalog("O1234")); assertEquals(7530, TleParser.catalog("07530"))
        // ERMINAZ-2V (AO-130), 101095, as a TLE would spell it (CelesTrak's TLE form leaves it out)
        val j = json.sets.first { it.norad == 101_095 }
        val l1 = withSum("1 A1095U 26999A   26338.50000000  .00000000  00000+0  00000+0 0  999")
        val l2 = withSum("2 A1095  97.4000 100.0000 0010000  90.0000 270.0000 15.20000000    1")
        val e = TleParser.parse("ERMINAZ-2V (AO-130)\n$l1\n$l2\n").sets.single()
        assertEquals(101_095, e.norad); assertEquals(j.norad, e.norad)
        assertEquals("AO-130", SatCatalog.shortName(e.name, e.norad))
    }

    @Test fun badChecksumsAndHalfPairsAreSkipped() {
        val l1 = "1 25544U 98067A   26304.75703384  .00006360  00000+0  12291-3 0  9994"
        val l2 = "2 25544  51.6332 344.2755 0007028 332.5119  27.5497 15.49131714592920"
        assertEquals(1, TleParser.parse("$l1\n$l2").sets.size)
        val bad = TleParser.parse("ISS\n${l1.dropLast(1)}5\n$l2\n$l2")
        assertEquals(0, bad.sets.size); assertEquals(2, bad.skipped)
        assertEquals(1.2291e-4, TleParser.expField(" 12291-3")!!, 1e-12)
        assertEquals(-0.11606e-4, TleParser.expField("-11606-4")!!, 1e-12)
        assertEquals(0.0, TleParser.expField(" 00000+0")!!, 0.0)
        assertTrue(OmmJson.parse("not json").sets.isEmpty())
        assertEquals(1, OmmJson.parse("""[{"NORAD_CAT_ID":1}, {"OBJECT_NAME":"X","NORAD_CAT_ID":2,"EPOCH":"2026-12-01T00:00:00","MEAN_MOTION":15.0,"ECCENTRICITY":0.001,"INCLINATION":51.0,"RA_OF_ASC_NODE":1.0,"ARG_OF_PERICENTER":2.0,"MEAN_ANOMALY":3.0,"BSTAR":0.0}]""").skipped)
        assertTrue(parseElements(satRes("amateur.json")).sets.size == 97)
    }

    /** SatNOGS's transmitters as the radio's transponders (rules in SatNogs): only alive, active, in-band FM, APRS and beacons. */
    @Test fun satnogsTransmitters() {
        val m = SatNogs.parse(satRes("satnogs-transmitters.json"))
        // ISS: the V/U repeater with its 67.0 Hz tone first, then the crew V/V channels, APRS on 2 m and 70 cm, the 70 cm FM beacon
        val iss = SatCatalog.order(m.getValue(25544))
        assertEquals(listOf(145_990_000L to 437_800_000L, 144_490_000L to 145_800_000L, 145_200_000L to 145_800_000L, 145_825_000L to 145_825_000L, 437_825_000L to 437_825_000L),
            iss.map { it.upHz to it.downHz })
        assertEquals(670, iss[0].toneDeci); assertEquals(TpKind.Aprs, iss[3].kind)
        assertTrue(m.getValue(25544).any { it.kind == TpKind.Beacon && it.downHz == 435_400_000L })
        assertTrue("out of band never kept", m.values.flatten().all { it.inBand })
        // SO-50: one FM voice channel, 67.0 Hz from the description; its 149.025 MHz telemetry is out of band
        assertEquals(listOf(Transponder(145_850_000, 436_795_000, 670, 0, TpKind.Voice, "Mode V/U FM Voice CTCSS 67.0 Hz")), m.getValue(27607))
        // AO-91: "no CTCSS any longer"
        assertEquals(0, m.getValue(43017).single().toneDeci)
        // PO-101: FM voice kept, CW beacon and the inactive AFSK dropped
        assertEquals(listOf(437_500_000L to 145_900_000L), m.getValue(43678).map { it.upHz to it.downHz })
        // LILACSAT-2: the APRS digipeater only (its FM transponder is inactive, CW, GFSK and BPSK are not FM)
        assertEquals(listOf(TpKind.Aprs), m.getValue(40908).map { it.kind })
        // AO-27: voice, and its 1200 baud AFSK beacon (receive only)
        assertEquals(listOf(TpKind.Voice, TpKind.Beacon), m.getValue(22825).map { it.kind }); assertEquals(0L, m.getValue(22825)[1].upHz)
    }

    @Test fun tonesFromDescriptions() {
        assertEquals(670, SatNogs.toneFrom("Mode V/U FM Voice CTCSS 67.0 Hz"))
        assertEquals(1413, SatNogs.toneFrom("FM, PL 141.3Hz"))
        assertEquals(0, SatNogs.toneFrom("Mode U/V FM Voice (no CTCSS any longer)"))
        assertEquals(0, SatNogs.toneFrom("CTCSS 66.0 Hz"))
        assertEquals(0, SatNogs.toneFrom("Simplex 67.0 Hz"))
        assertEquals(0, SatNogs.toneFrom("FM voice"))
        val linear = JSONObject().put("alive", true).put("status", "active").put("invert", true).put("downlink_low", 145_900_000).put("uplink_low", 435_100_000).put("mode", "FM")
        assertNull(SatNogs.map(linear))
        val wide = JSONObject().put("alive", true).put("status", "active").put("invert", false).put("downlink_low", 145_900_000).put("downlink_high", 145_950_000).put("mode", "FM")
        assertNull(SatNogs.map(wide))
    }

    /** The list for the radio: SatNOGS's transponders, SO-50's arming tone, and a user's own entry replacing SatNOGS's. */
    @Test fun catalogBuild() {
        val m = SatNogs.parse(satRes("satnogs-transmitters.json"))
        val sats = SatCatalog.build(json.sets, m, emptyList())
        assertEquals(setOf(25544, 27607, 43017, 43678, 40908, 22825), sats.map { it.norad }.toSet())
        val so50 = sats.first { it.norad == 27607 }
        assertEquals("SO-50", so50.shortName); assertEquals(744, so50.transponders[0].armDeci); assertEquals(SatWire.UHF_ONLY, so50.flags)
        assertEquals("ISS", sats.first { it.norad == 25544 }.shortName)
        assertEquals("AO-91", sats.first { it.norad == 43017 }.shortName); assertEquals("PO-101", sats.first { it.norad == 43678 }.shortName)
        assertEquals("LILACSAT-2", sats.first { it.norad == 40908 }.shortName); assertEquals("AO-27", sats.first { it.norad == 22825 }.shortName)
        val mine = CustomEntry(27607, "SO-50 NEW", listOf(Transponder(145_850_000, 436_795_000, 670, 744, TpKind.Voice)))
        val withMine = SatCatalog.build(json.sets, m, listOf(mine, CustomEntry(7530, null, listOf(Transponder(0, 145_975_000, kind = TpKind.Beacon)))))
        assertEquals("custom", withMine.first { it.norad == 27607 }.source)
        assertEquals("SO-50 NEW", withMine.first { it.norad == 27607 }.shortName)
        assertTrue("a custom entry adds a satellite SatNOGS gave nothing usable for", withMine.any { it.norad == 7530 && it.shortName == "AO-7" })
        assertEquals(mine.transponders, CustomEntry.listFromJson(CustomEntry.listToJson(listOf(mine))).single().transponders)
    }

    private fun withSum(s: String): String = s.padEnd(68).take(68) + TleParser.checksum(s.padEnd(68).take(68))

    @Suppress("unused") private fun j(a: JSONArray) = a
}
