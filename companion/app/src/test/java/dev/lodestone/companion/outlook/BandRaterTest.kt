// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.outlook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The band rating is a rough, documented estimate: storm caps everything, flux picks the bands. */
class BandRaterTest {
    private fun ratings(report: WwvReport) = BandRater.rate(report).associate { it.band to it.rating }

    @Test fun stormIsPoorEverywhere() {
        val all = ratings(WwvReport(flux = 200, aIndex = 40, kIndex = 7.0))
        assertEquals(BandRater.BANDS.size, all.size)
        assertTrue(all.values.all { it == BandRating.POOR })
    }

    @Test fun unsettledCapsAtFair() {
        val all = ratings(WwvReport(flux = 200, aIndex = 20, kIndex = 3.5))
        assertTrue(all.values.all { it == BandRating.FAIR })
    }

    @Test fun quietHighFluxFavorsHighBands() {
        val all = ratings(WwvReport(flux = 150, aIndex = 5, kIndex = 1.0))
        for (band in listOf("10m", "12m", "15m", "17m", "20m")) assertEquals("$band should be good", BandRating.GOOD, all[band])
        for (band in listOf("160m", "80m", "60m", "40m", "30m")) assertEquals("$band should be fair", BandRating.FAIR, all[band])
    }

    @Test fun quietLowFluxFavorsLowBands() {
        val all = ratings(WwvReport(flux = 72, aIndex = 5, kIndex = 1.0))
        for (band in listOf("10m", "12m", "15m")) assertEquals("$band should be poor", BandRating.POOR, all[band])
        for (band in listOf("17m", "20m")) assertEquals("$band should be fair", BandRating.FAIR, all[band])
        for (band in listOf("160m", "80m", "60m", "40m", "30m")) assertEquals("$band should be good", BandRating.GOOD, all[band])
    }

    @Test fun realSampleRatesMidBandsFair() {
        val all = ratings(WwvReport(flux = 84, aIndex = 7, kIndex = 1.33))
        assertEquals(BandRating.POOR, all["10m"])
        assertEquals(BandRating.FAIR, all["20m"])
        assertEquals(BandRating.GOOD, all["40m"])
    }

    @Test fun everyAmateurHfBandIsRated() {
        val bands = BandRater.rate(WwvReport(flux = 100, aIndex = 5, kIndex = 1.0)).map { it.band }
        assertEquals(listOf("160m", "80m", "60m", "40m", "30m", "20m", "17m", "15m", "12m", "10m"), bands)
    }
}
