// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.Station
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Read-only regression for RadarScreen: fabricated state only, no radio and no
 * position writes. Covers the states the screen already handles (no fix, empty,
 * out of range, nearest) plus one radius-chip interaction.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class RadarScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun radio(lat: Double? = 0.0, lon: Double? = 0.0) = RadioState(
        activeSlot = 0, flags = 0, batteryPercent = 80, batteryMv = 7400, gps = 2, satellites = 5,
        latitude = lat, longitude = lon, slots = emptyList())

    private fun station(call: String, lat: Double?, lon: Double?) =
        Station(call = call, symbol = "HT", agoSeconds = 5, times = 2, lat = lat, lon = lon,
            via = "WIDE1-1", comment = "")

    private fun show(stations: List<Station>, r: RadioState?) {
        rule.setContent { LodestoneTheme(false) { RadarScreen(stations, r) } }
    }

    @Test fun noFixShowsBannerInsteadOfRadar() {
        show(emptyList(), radio(lat = null, lon = null))
        rule.onNodeWithText("The radar needs the radio's position", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("radar").assertDoesNotExist()
    }

    @Test fun emptyListShowsTheEmptyNoteAndDefaultRings() {
        show(emptyList(), radio())
        rule.onNodeWithTag("radar").assertIsDisplayed()
        rule.onNodeWithTag("radar-empty").assertIsDisplayed()
        rule.onNodeWithText("No stations with a position heard yet.").assertIsDisplayed()
        rule.onNodeWithTag("radar-radius").assertIsDisplayed()
        rule.onNodeWithText("Outer ring 10 km, inner ring 5.0 km. North is up.").assertIsDisplayed()
    }

    @Test fun farStationShowsOutOfRangeCounts() {
        show(listOf(station("K1ABC", 1.0, 0.0)), radio())
        rule.onNodeWithTag("radar-out-of-range").assertIsDisplayed()
        rule.onNodeWithText("No stations within 10 km (1 with a position, all farther away).").assertIsDisplayed()
    }

    @Test fun nearStationShowsNearestLine() {
        show(listOf(station("K1ABC", 0.01, 0.0)), radio())
        val nearest = rule.onNodeWithTag("radar-nearest")
        nearest.assertIsDisplayed()
        nearest.assertTextContains("Nearest: K1ABC,", substring = true)
        nearest.assertTextContains("1 of 1 positioned stations in range.", substring = true)
    }

    @Test fun shrinkingTheRadiusMovesAStationOutOfRange() {
        show(listOf(station("K1ABC", 0.01, 0.0)), radio())
        rule.onNodeWithTag("radar-nearest").assertIsDisplayed()
        rule.onNodeWithText("1 km").performClick()
        rule.onNodeWithTag("radar-out-of-range").assertIsDisplayed()
        rule.onNodeWithText("No stations within 1 km (1 with a position, all farther away).").assertIsDisplayed()
        rule.onNodeWithText("Outer ring 1 km, inner ring 0.5 km. North is up.").assertIsDisplayed()
    }
}
