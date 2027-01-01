// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test

class RepeaterTest {
    private val sample = ChirpCsv.parse(sampleChirpCsv())
    // The demo radio's position (open water, 38 N 123 W).
    private val lat = 38.0; private val lon = -123.0

    @Test fun chirpParsesTheSampleFile() {
        assertEquals(8, sample.repeaters.size); assertEquals(0, sample.skipped); assertEquals(7, sample.withPosition)
        val r = sample.repeaters[1]
        assertEquals("N0CALL-2", r.name); assertEquals(146.94, r.rxMhz, 1e-9); assertEquals("-", r.duplex); assertEquals(146.34, r.txMhz, 1e-9)
        assertEquals("Tone", r.toneMode); assertEquals(141.3, r.toneHz!!, 1e-9); assertEquals("North hill", r.city)
        assertEquals(449.25, sample.repeaters[3].txMhz, 1e-9)
        assertFalse(sample.repeaters[7].hasPosition)
    }

    @Test fun chirpWithoutCoordinatesHasNoPositions() {
        val csv = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,Mode,Comment\n0,A,146.52,,0.6,,88.5,FM,x\n1,B,146.94,-,0.6,Tone,88.5,FM,y\n"
        val r = ChirpCsv.parse(csv)
        assertEquals(2, r.repeaters.size); assertEquals(0, r.withPosition)
    }

    @Test fun chirpDuplexOffIsReceiveOnly() {
        // CHIRP's Duplex "off" inhibits the transmit: never imported as a simplex channel.
        val csv = "Name,Frequency,Duplex,Latitude,Longitude\nA,146.52,off,38.0,-123.0\n"
        val r = ChirpCsv.parse(csv).repeaters.single()
        assertTrue(r.rxOnly)
        assertEquals("", r.duplex)
        // It is never chosen for the radio as a transmit channel.
        val s = SubsetSelector.select(listOf(r), 38.0, -123.0, SubsetParams())
        assertEquals(0, s.chosen.size)
        assertEquals(1, s.rxOnly)
    }

    @Test fun memoryStoreKeepsReceiveOnly() {
        val s = MemoryRepeaterStore()
        val r = ChirpCsv.parse("Name,Frequency,Duplex\nA,146.52,off\n").repeaters.single()
        s.addAll(listOf(r))
        assertTrue(s.all().single().rxOnly)
    }

    @Test fun chirpHandlesQuotesBlankRowsAndBadFrequencies() {
        val csv = "﻿Name,Frequency,Comment\r\n\"Club, North\",146.52,\"says \"\"hi\"\"\"\r\n\r\nBad,abc,x\r\nLow,3.5,x\r\n"
        val r = ChirpCsv.parse(csv)
        assertEquals(1, r.repeaters.size); assertEquals("Club, North", r.repeaters[0].name); assertEquals("says \"hi\"", r.repeaters[0].comment)
        assertEquals(2, r.skipped); assertTrue(r.warnings.single { it.startsWith("Line 4") }.contains("abc"))
    }

    @Test fun chirpRejectsAFileWithNoFrequencyColumn() {
        val r = ChirpCsv.parse("a,b\n1,2\n")
        assertTrue(r.repeaters.isEmpty()); assertTrue(r.warnings.single().contains("not a CHIRP CSV"))
        assertTrue(ChirpCsv.parse("").warnings.isNotEmpty())
    }

    @Test fun zeroZeroCoordinatesAreNotAPosition() {
        val r = ChirpCsv.parse("Name,Frequency,Latitude,Longitude\nA,146.52,0,0\n")
        assertFalse(r.repeaters.single().hasPosition)
    }

    @Test fun nearestFirstWithinRadius() {
        val s = SubsetSelector.select(sample.repeaters, lat, lon, SubsetParams(radiusKm = 60.0, maxCount = 20, byteBudget = 4096))
        assertEquals("N0CALL-1", s.chosen.first().repeater.name); assertTrue(s.chosen.first().distanceKm < 1.0)
        assertEquals(s.chosen.map { it.distanceKm }, s.chosen.map { it.distanceKm }.sorted())
        assertTrue(s.chosen.all { it.distanceKm <= 60.0 })
        assertFalse(s.chosen.any { it.repeater.name == "NOLOC" }) // no position: never chosen
        assertEquals(1, s.withoutPosition); assertEquals("radius", s.limit)
    }

    @Test fun countCapStopsTheList() {
        val s = SubsetSelector.select(sample.repeaters, lat, lon, SubsetParams(radiusKm = 500.0, maxCount = 3, byteBudget = 4096))
        assertEquals(3, s.chosen.size); assertEquals("count", s.limit); assertEquals(7, s.inRadius); assertEquals(3 * 32, s.bytes)
    }

    @Test fun byteBudgetStopsTheListBeforeTheCount() {
        val s = SubsetSelector.select(sample.repeaters, lat, lon, SubsetParams(radiusKm = 500.0, maxCount = 20, byteBudget = 100))
        assertEquals(3, s.chosen.size); assertEquals("bytes", s.limit); assertTrue(s.bytes <= 100)
        assertEquals(0, SubsetSelector.select(sample.repeaters, lat, lon, SubsetParams(radiusKm = 500.0, byteBudget = 31)).chosen.size)
    }

    @Test fun nothingInRangeAndRadiusEdge() {
        assertEquals("none", SubsetSelector.select(sample.repeaters, 0.0, 0.0, SubsetParams()).limit)
        val tight = SubsetSelector.select(sample.repeaters, lat, lon, SubsetParams(radiusKm = 0.5))
        assertEquals(listOf("N0CALL-1"), tight.chosen.map { it.repeater.name })
    }

    @Test fun refreshOnlyAfterMovingPastTheThreshold() {
        assertTrue(RefreshPolicy.shouldRefresh(null, null, 38.0, -123.0, 5.0))
        assertFalse(RefreshPolicy.shouldRefresh(38.0, -123.0, null, null, 5.0))
        assertFalse(RefreshPolicy.shouldRefresh(38.0, -123.0, 38.01, -123.0, 5.0))
        assertTrue(RefreshPolicy.shouldRefresh(38.0, -123.0, 38.1, -123.0, 5.0)) // about 11 km
    }

    @Test fun memoryStoreReplacesDuplicates() {
        val s = MemoryRepeaterStore()
        assertEquals(8, s.addAll(sample.repeaters)); assertEquals(0, s.addAll(sample.repeaters)); assertEquals(8, s.count())
        s.clear(); assertEquals(0, s.count())
    }
}
