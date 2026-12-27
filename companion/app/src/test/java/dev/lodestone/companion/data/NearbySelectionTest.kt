// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class NearbySelectionTest {
    private val now = Instant.parse("2026-12-06T12:00:00Z")
    private val fix = ForegroundFix(51.0, 179.9, 10_000)
    private val row = NearbyListing(
        "a", "Test", "US", 51.0, -179.9, LocalDate.parse("2026-12-06"),
        "open", "operating", "146.94", "", "-", "0.60", "FM", "none", "100.0",
    )

    private fun preview(vararg rows: NearbyListing) =
        NearbySelection.preview(NearbySnapshot(2, rows.toList()), fix, 12_000, now)!!

    @Test fun syntheticSnapshotRanksAcrossAntimeridianAndBreaksTies() {
        // Canonical test records only. These keys are not the provider's wire schema.
        val snapshot = JSONArray("""[
            {"id":"c","name":"Charlie","longitude":-179.9,"rx":"146.95"},
            {"id":"b","name":"Bravo","longitude":-179.9,"rx":"146.94"},
            {"id":"a","name":"Alpha","longitude":-179.9,"rx":"146.94"},
            {"id":"d","name":"Delta","longitude":-179.9,"rx":"145.23"},
            {"id":"e","name":"Echo","longitude":178.0,"rx":"146.96"}
        ]""")
        val rows = (0 until snapshot.length()).map { i ->
            val record = snapshot.getJSONObject(i)
            row.copy(sourceId = record.getString("id"), name = record.getString("name"),
                longitude = record.getDouble("longitude"), rxMhz = record.getString("rx"))
        }
        val result = preview(*rows.toTypedArray())
        assertEquals(result, preview(*rows.reversed().toTypedArray()))
        assertEquals(listOf("d", "a", "c"), result.candidates.map { it.sourceId })
        assertTrue(result.candidates.first().distanceKm in 13.0..15.0)
        assertEquals(mapOf(NearbyExclusion.Range to 1, NearbyExclusion.Duplicate to 1), result.exclusions)
        assertEquals(NearbyChannel(146_940_000, 146_340_000, NearbyMode.Fm, 0, 1000), result.candidates[1].channel)
    }

    @Test fun refusesUnknownAccessStatusDateRegionAndMode() {
        val result = preview(
            row.copy(country = "CA"), row.copy(latitude = Double.NaN), row.copy(access = ""),
            row.copy(access = "private"), row.copy(status = "reachable"), row.copy(asOf = null),
            row.copy(asOf = LocalDate.parse("2026-12-07")), row.copy(asOf = LocalDate.parse("2026-11-29")),
            row.copy(mode = ""), row.copy(mode = "DMR"),
        )
        assertTrue(result.candidates.isEmpty())
        assertEquals(mapOf(
            NearbyExclusion.Country to 1, NearbyExclusion.Position to 1, NearbyExclusion.Access to 2,
            NearbyExclusion.Status to 1, NearbyExclusion.Date to 2, NearbyExclusion.Stale to 1, NearbyExclusion.Mode to 2,
        ), result.exclusions)
    }

    @Test fun refusesInexactAndAmbiguousPairsAndUnrepresentableTones() {
        val result = preview(
            row.copy(rxMhz = "146.940001"), row.copy(offsetMhz = "9e100"), row.copy(rxMhz = "148.000"),
            row.copy(duplex = "+", offsetMhz = "1.06"), row.copy(rxMhz = "449.99", duplex = "+", offsetMhz = "0.01"),
            row.copy(txMhz = "146.35"), row.copy(duplex = "", txMhz = "146.94"),
            row.copy(txTone = "D023"), row.copy(rxTone = ""), row.copy(txTone = "88.51"), row.copy(rxTone = "300"),
        )
        assertTrue(result.candidates.isEmpty())
        assertEquals(mapOf(NearbyExclusion.Frequency to 7, NearbyExclusion.Tone to 4), result.exclusions)
    }

    @Test fun ranksAtMostFivePreservingSplitAndSeparateTones() {
        val rows = (0..7).map { i ->
            row.copy(sourceId = "s$i", rxMhz = "441.0$i", duplex = "split", offsetMhz = "446.0$i",
                mode = "NFM", rxTone = "88.5", txTone = "141.3")
        }
        val result = preview(*rows.reversed().toTypedArray())
        assertEquals(listOf("s0", "s1", "s2", "s3", "s4"), result.candidates.map { it.sourceId })
        assertEquals(NearbyChannel(441_000_000, 446_000_000, NearbyMode.NarrowFm, 885, 1413), result.candidates.first().channel)
    }

    @Test fun unknownProviderAccessRemainsVisibleAndRestrictionsWinAcrossDuplicates() {
        val rows = listOf(
            row.copy(sourceId = "a", access = ""),
            row.copy(sourceId = "b", rxMhz = "146.95", access = ""),
            row.copy(sourceId = "c", rxMhz = "146.95", access = "restricted"),
            row.copy(sourceId = "d", rxMhz = "146.96", access = "open"),
            row.copy(sourceId = "d", rxMhz = "146.97", access = "closed"),
        )
        val provider = NearbySnapshot(2, rows, NearbySourceKind.HearHam, now)
        val preview = NearbySelection.preview(provider, fix, 12_000, now)!!
        assertEquals(NearbySourceKind.HearHam, preview.source)
        assertEquals(listOf("a"), preview.candidates.map { it.sourceId })
        assertTrue(preview.candidates.single().accessUnverified)
        assertEquals(4, preview.exclusions[NearbyExclusion.Access])
        assertTrue(preview(*rows.toTypedArray()).candidates.none { it.sourceId == "a" })
    }

    @Test fun rejectsMissingFutureAndExpiredProviderTimestamps() {
        val provider = NearbySnapshot(2, listOf(row), NearbySourceKind.HearHam)
        assertNull(NearbySelection.preview(provider, fix, 12_000, now))
        assertNull(NearbySelection.preview(provider.copy(fetchedAt = now.plusMillis(1)), fix, 12_000, now))
        assertNull(NearbySelection.preview(provider.copy(fetchedAt = now.minusSeconds(7L * 86_400L)), fix, 12_000, now))
    }

}
