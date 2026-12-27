// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class NearbyPreviewTest {
    private val now = Instant.parse("2026-12-06T12:00:00Z")
    private val fix = ForegroundFix(40.0, -75.0, 10_000)
    private val header = "Name,Country,Latitude,Longitude,As Of,Access,Status,Frequency,Duplex,Offset,Mode,RX Tone,TX Tone"
    private val row = "\"Club, North\",US,40.1,-75.0,2026-12-06,open,operating,146.940,-,0.60,NFM,88.5,141.3"
    private val snapshot = NearbySnapshot(1, NearbyCsv.parse("$header\n$row"))

    @Test fun csvPreviewExpiresOnSourceRevisionOrFixAge() {
        val preview = NearbySelection.preview(snapshot, fix, 12_000, now)!!
        assertEquals("Club, North", preview.candidates.single().name)
        assertEquals(885, preview.candidates.single().channel.rxToneTenths)
        assertEquals(1413, preview.candidates.single().channel.txToneTenths)
        assertTrue(preview.isCurrent(1, 69_999))
        assertFalse(preview.isCurrent(1, 70_000))
        assertFalse(preview.isCurrent(2, 12_000))
        assertNull(NearbySelection.preview(snapshot, fix, 70_000, now))
        assertNull(NearbySelection.preview(snapshot, fix, 9_999, now))
        assertNull(NearbySelection.preview(snapshot, fix.copy(latitude = 123.0), 12_000, now))
    }

    @Test fun previewAlsoExpiresWhenItsSourceRowsAgeOut() {
        val snapshot = NearbySnapshot(1, NearbyCsv.parse("$header\n${row.replace("2026-12-06", "2026-11-30")}"))
        val shortlyBeforeExpiry = Instant.parse("2026-12-06T23:59:59Z")
        val preview = NearbySelection.preview(snapshot, fix, 12_000, shortlyBeforeExpiry)!!
        assertEquals(1, preview.candidates.size)
        assertTrue(preview.isCurrent(1, 12_999))
        assertFalse(preview.isCurrent(1, 13_000))
    }

    @Test fun legacyCsvStillBrowsesWithoutInventingNearbyEvidence() {
        val legacy = sampleChirpCsv()
        assertEquals(8, ChirpCsv.parse(legacy).repeaters.size)
        val preview = NearbySelection.preview(NearbySnapshot(1, NearbyCsv.parse(legacy)), fix, 12_000, now)!!
        assertTrue(preview.candidates.isEmpty())
        assertEquals(8, preview.exclusions[NearbyExclusion.Country])
    }

    @Test fun strictProjectionRejectsAmbiguousColumnsAndMalformedQuoting() {
        assertTrue(NearbyCsv.parse("$header,Frequency\n$row,145.230").isEmpty())
        assertTrue(NearbyCsv.parse("$header\n\"unclosed,$row").isEmpty())
        assertTrue(NearbyCsv.parse("$header\n${row.replace("North\"", "North\"x")}").isEmpty())
        assertTrue(NearbyCsv.parse("$header\n${row.replace("\"Club, North\"", "Clu\"b\"")}").isEmpty())
    }

    @Test fun explicitChirpToneModePreservesDirections() {
        val chirpHeader = "Name,Country,Latitude,Longitude,As Of,Access,Status,Frequency,Tx Frequency,Mode,Tone,rToneFreq,cToneFreq"
        val chirp = """
            $chirpHeader
            Encode,US,40.1,-75.0,2026-12-06,open,operating,146.94,146.34,FM,Tone,141.3,88.5
            Squelch,US,40.1,-75.0,2026-12-06,open,operating,146.95,146.35,FM,TSQL,141.3,88.5
            Unknown,US,40.1,-75.0,2026-12-06,open,operating,146.96,146.36,FM,,141.3,88.5
        """.trimIndent()
        val preview = NearbySelection.preview(NearbySnapshot(1, NearbyCsv.parse(chirp)), fix, 12_000, now)!!
        assertEquals(listOf(0 to 1413, 885 to 885), preview.candidates.map { it.channel.rxToneTenths to it.channel.txToneTenths })
        assertEquals(1, preview.exclusions[NearbyExclusion.Tone])
    }
}
