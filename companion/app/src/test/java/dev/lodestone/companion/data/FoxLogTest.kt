// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test

class FoxLogTest {

    private fun readings() = listOf(
        FoxReading(level = 3, lat = 40.1234567, lon = -75.7654321, epochMs = 1_700_000_000_000L),
        FoxReading(level = 7, lat = 40.2, lon = -75.6, epochMs = 1_700_000_001_000L),
        FoxReading(level = 0, lat = 40.3, lon = -75.5, epochMs = 1_700_000_002_500L),
    )

    @Test fun gpxHasOneTrkptPerReadingWithLatLonAndIsoTime() {
        val out = FoxLog.gpx(readings())
        assertEquals(3, Regex("<trkpt ").findAll(out).count())
        assertTrue(out, out.contains("lat=\"40.1234567\" lon=\"-75.7654321\""))
        assertTrue(out, out.contains("lat=\"40.2\" lon=\"-75.6\""))
        val times = Regex("<time>([^<]+)</time>").findAll(out).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("2023-11-14T22:13:20Z", "2023-11-14T22:13:21Z", "2023-11-14T22:13:22.500Z"),
            times,
        )
    }

    @Test fun gpxOfNoReadingsHasNoTrkpt() {
        val out = FoxLog.gpx(emptyList())
        assertEquals(0, Regex("<trkpt ").findAll(out).count())
        assertTrue(out, out.contains("<trkseg>"))
    }

    @Test fun csvRoundTrip() {
        val r = readings()
        assertEquals(r, FoxLog.parseCsv(FoxLog.csv(r)))
    }

    @Test fun csvEmptyAndHeaderOnly() {
        assertEquals(emptyList<FoxReading>(), FoxLog.parseCsv(FoxLog.csv(emptyList())))
        assertEquals(emptyList<FoxReading>(), FoxLog.parseCsv("level,lat,lon,epoch_ms\n"))
    }

    @Test fun csvSkipsMalformedRows() {
        val rows = readings().joinToString("\n") { "${it.level},${it.lat},${it.lon},${it.epochMs}" }
        val bad = listOf(
            "9,NaN,-75.0,1700000000000",
            "9,40.0,Infinity,1700000000000",
            "9,90.1,-75.0,1700000000000",
            "9,40.0,-180.1,1700000000000",
            "9,notanumber,-75.0,1700000000000",
        ).joinToString("\n")
        assertEquals(readings(), FoxLog.parseCsv("level,lat,lon,epoch_ms\n$rows\n$bad\n"))
    }

    @Test fun csvRoundTripsCoordinateEndpointsAndGpxWrapsPlus180() {
        // CSV keeps the full WGS-84 range [-90, 90] and [-180, 180] so csv() -> parseCsv() is an exact round trip.
        val valid = listOf(
            FoxReading(9, 90.0, -180.0, 1L),
            FoxReading(0, -90.0, 179.999, 2L),
            FoxReading(1, 40.0, 180.0, 3L),
        )
        assertEquals(valid, FoxLog.parseCsv(FoxLog.csv(valid)))
        val bad = listOf(
            "9,40.0,180.1,1700000000000",
            "9,90.1,0.0,1700000000000",
            "9,-90.1,0.0,1700000000000",
            "9,0.0,-180.1,1700000000000",
        ).joinToString("\n")
        assertEquals(emptyList<FoxReading>(), FoxLog.parseCsv("level,lat,lon,epoch_ms\n$bad\n"))
        // GPX 1.1 longitudeType is [-180, 180): +180 is normalized to -180 on GPX export.
        assertTrue(FoxLog.gpx(listOf(FoxReading(1, 40.0, 180.0, 3L))).contains("lon=\"-180.0\""))
    }

    @Test fun pitchIsMonotonicBetween300And1800Hz() {
        var previous = Int.MIN_VALUE
        for (level in 0..9) {
            val hz = FoxLog.pitch(level)
            assertTrue("level $level -> $hz Hz outside 300..1800", hz in 300..1800)
            assertTrue("level $level -> $hz Hz not above $previous", hz > previous)
            previous = hz
        }
        assertEquals(300, FoxLog.pitch(0))
        assertEquals(1800, FoxLog.pitch(9))
        assertEquals(1800, FoxLog.pitch(10))
        assertEquals(300, FoxLog.pitch(-1))
    }
}
