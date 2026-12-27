// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import dev.lodestone.companion.ui.CustomForm
import dev.lodestone.companion.ui.SatCredits
import dev.lodestone.companion.ui.SatUiBuilder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SatSubsetTest {
    private val els = OmmJson.parse(satRes("amateur.json")).sets
    private val start = JSONObject(satRes("reference.json")).getDouble("start").toLong()
    private val obs = Observer(45.3, -75.7, 70.0)

    /** All 97 amateur objects given a 70 cm beacon each: the radio's 32 places are never exceeded. */
    private fun everything(): List<Satellite> = SatCatalog.build(els, els.associate { it.norad to listOf(Transponder(0, 436_000_000, kind = TpKind.Beacon)) }, emptyList())

    @Test fun neverMoreThanTheRadioHolds() {
        val all = everything()
        assertTrue(all.size > 80)
        for (max in listOf(0, 1, 16, 32, 50, 200)) {
            val r = SatSubset.select(all, obs, start, SatSubsetParams(maxCount = max), emptySet())
            assertEquals(minOf(max, 32), r.chosen.size)
            assertEquals(r.chosen.size, r.chosen.map { it.norad }.toSet().size)
        }
    }

    @Test fun pinsFirstThenSoonestPasses() {
        val all = everything()
        val pins = setOf(7530, 25544)
        val r = SatSubset.select(all, obs, start, SatSubsetParams(maxCount = 10, minEl = 10.0), pins)
        assertEquals(pins, r.chosen.take(2).map { it.norad }.toSet())
        val rest = r.chosen.drop(2)
        val aos = rest.map { r.firstPass[it.norad]?.aos ?: Long.MAX_VALUE }
        assertEquals(aos.sorted(), aos)
        assertTrue(rest.all { r.firstPass.getValue(it.norad).maxEl >= 10.0 })
    }

    @Test fun noPositionStillChoosesByPinsAndKind() {
        val m = SatNogs.parse(satRes("satnogs-transmitters.json"))
        val sats = SatCatalog.build(els, m, emptyList())
        val r = SatSubset.select(sats, null, start, SatSubsetParams(maxCount = 3), setOf(40908))
        assertEquals(40908, r.chosen.first().norad)
        assertEquals(3, r.chosen.size)
        assertTrue(r.reason.startsWith("No position"))
        assertTrue(r.firstPass.isEmpty())
    }

    /** The screen's state: passes in rise order for the chosen satellites, with the Doppler at rise above zero and at set below. */
    @Test fun screenState() {
        val m = SatNogs.parse(satRes("satnogs-transmitters.json"))
        val st = SatState(els, m, pins = setOf(27607), elementsSource = "CelesTrak", elementsAt = start - 3600, transmittersAt = start - 3600)
        val u = SatUiBuilder.build(st, 45.3, -75.7, SatSubsetParams(maxCount = 6, minEl = 0.0), start)
        assertEquals(6, u.usable); assertEquals(6, u.chosen.size)
        assertTrue(u.passes.size >= 20)
        assertEquals(u.passes.map { it.aos }.sorted(), u.passes.map { it.aos })
        assertTrue(u.passes.all { it.dopplerAosHz!! > 0 && it.dopplerLosHz!! < 0 })
        assertEquals(27607, u.satellites.first().norad); assertTrue(u.satellites.first().pinned)
        val none = SatUiBuilder.build(st, null, null, SatSubsetParams(), start)
        assertTrue(none.passes.isEmpty())
    }

    @Test fun customFormRules() {
        assertEquals(CustomEntry(27607, null, listOf(Transponder(145_850_000, 436_795_000, 670, 744, TpKind.Voice, "custom"))),
            CustomForm.parse("27607", "145.850", "436.795", "67.0", "74.4", TpKind.Voice).getOrThrow())
        assertTrue(CustomForm.parse("x", "", "436.795", "", "", TpKind.Voice).isFailure)
        assertTrue(CustomForm.parse("1", "", "29.4", "", "", TpKind.Voice).exceptionOrNull()!!.message!!.contains("2 m"))
        assertTrue(CustomForm.parse("1", "145.8", "436.8", "300", "", TpKind.Voice).isFailure)
        assertTrue(CustomForm.parse("1", "145.8", "436.8", "", "", TpKind.Beacon).isFailure)
        assertEquals(0L, CustomForm.parse("1", "", "436.8", "", "", TpKind.Beacon).getOrThrow().transponders[0].upHz)
    }

    /** SatNOGS DB's licence asks for attribution: the credit names it and CC BY-SA 4.0, and CelesTrak. */
    @Test fun credits() {
        assertTrue(SatCredits.TEXT.contains("SatNOGS DB")); assertTrue(SatCredits.TEXT.contains("CC BY-SA 4.0")); assertTrue(SatCredits.TEXT.contains("CelesTrak"))
        assertTrue(SatCredits.TEXT.contains("Libre Space Foundation"))
    }
}
