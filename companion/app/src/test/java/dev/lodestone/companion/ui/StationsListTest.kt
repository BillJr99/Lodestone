// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Geo
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.Station
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * Read-only regressions for [StationsList], the APRS Stations tab's list.
 *
 * The composable takes only `stations` and `radio`; it has no actions, navigation or write path. These tests
 * call that exact signature, read the rendered text and tags, and assert there is no clickable node. Run with
 * `cd companion && ./gradlew :app:testDebugUnitTest --tests dev.lodestone.companion.ui.StationsListTest`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class StationsListTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun radio(lat: Double?, lon: Double?) =
        RadioState(0, 0, 0, 0, 0, 0, lat, lon, emptyList())

    private fun show(stations: List<Station>, radio: RadioState?) {
        rule.setContent { LodestoneTheme(false) { StationsList(stations, radio) } }
        rule.waitForIdle()
    }

    private fun station(call: String, symbol: String, ago: Long, times: Int, lat: Double?, lon: Double?, via: String, comment: String) =
        Station(call, symbol, ago, times, lat, lon, via, comment)

    @Test fun emptyShowsTheEmptyTagAndNoList() {
        show(emptyList(), radio(38.0, -123.0))
        rule.onNodeWithTag("stations-empty").assertIsDisplayed()
        rule.onNodeWithText("No stations heard yet.").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("stations").fetchSemanticsNodes().size)
    }

    @Test fun stationsShowTheListTagAndNoEmptyTag() {
        show(listOf(station("N0CALL-1", "Car", 120, 14, null, null, "WIDE1-1", "Mobile")), radio(38.0, -123.0))
        rule.onNodeWithTag("stations").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("stations-empty").fetchSemanticsNodes().size)
    }

    @Test fun stationsAreSortedByAgeAscending() {
        val oldest = station("N0CALL-OLD", "Car", 3_600, 1, null, null, "direct", "old")
        val newest = station("N0CALL-NEW", "Home", 45, 1, null, null, "direct", "new")
        val middle = station("N0CALL-MID", "Digi", 600, 1, null, null, "direct", "mid")
        show(listOf(oldest, middle, newest), radio(38.0, -123.0))
        val newTop = rule.onNodeWithText("N0CALL-NEW").fetchSemanticsNode().boundsInRoot.top
        val midTop = rule.onNodeWithText("N0CALL-MID").fetchSemanticsNode().boundsInRoot.top
        val oldTop = rule.onNodeWithText("N0CALL-OLD").fetchSemanticsNode().boundsInRoot.top
        assertTrue("newest top $newTop should be above middle $midTop", newTop < midTop)
        assertTrue("middle top $midTop should be above oldest $oldTop", midTop < oldTop)
    }

    @Test fun blankCommentFallsBackToTheSymbol() {
        show(listOf(station("N0CALL-1", "Digi", 45, 1, null, null, "direct", "")), null)
        rule.onNodeWithText("Digi").assertIsDisplayed()
    }

    @Test fun nonblankCommentTakesPrecedenceOverTheSymbol() {
        show(listOf(station("N0CALL-1", "Car", 45, 1, null, null, "direct", "Mobile")), null)
        rule.onNodeWithText("Mobile").assertIsDisplayed()
        rule.onNodeWithText("Car").assertDoesNotExist()
    }

    @Test fun metaLineShowsAgeTimesAndVia() {
        show(listOf(station("N0CALL-1", "Car", 45, 41, null, null, "direct", "Mobile")), null)
        rule.onNodeWithText("45s ago  x41  via direct").assertIsDisplayed()
    }

    @Test fun positionShowsDistanceAndBearingFromTheRadio() {
        val s = station("N0CALL-1", "Car", 45, 1, 38.01, -123.01, "direct", "Mobile")
        show(listOf(s), radio(38.0, -123.0))
        val km = Geo.distanceKm(38.0, -123.0, 38.01, -123.01)
        val bearing = Geo.bearingDeg(38.0, -123.0, 38.01, -123.01)
        rule.onNodeWithText("%.1f km".format(km)).assertIsDisplayed()
        rule.onNodeWithText("${bearing.roundToInt()}° ${Geo.compass(bearing)}").assertIsDisplayed()
    }

    @Test fun stationWithoutPositionShowsNoPosition() {
        show(listOf(station("N0CALL-1", "Car", 45, 1, null, null, "direct", "Mobile")), radio(38.0, -123.0))
        rule.onNodeWithText("no position").assertIsDisplayed()
    }

    @Test fun radioWithoutPositionShowsNoPositionEvenWithStationPosition() {
        show(listOf(station("N0CALL-1", "Car", 45, 1, 38.01, -123.01, "direct", "Mobile")), radio(null, null))
        rule.onNodeWithText("no position").assertIsDisplayed()
    }

    @Test fun symbolBadgeUsesTheStationGlyph() {
        val stations = listOf(
            station("N0CALL-1", "Car", 10, 1, null, null, "direct", "one"),
            station("N0CALL-2", "Home", 20, 1, null, null, "direct", "two"),
            station("N0CALL-3", "Digi", 30, 1, null, null, "direct", "three"),
            station("N0CALL-4", "WX", 40, 1, null, null, "direct", "four"),
            station("N0CALL-5", "HT", 50, 1, null, null, "direct", "five"),
            station("N0CALL-6", "iGate", 60, 1, null, null, "direct", "six"),
            station("N0CALL-7", "Truck", 70, 1, null, null, "direct", "seven"),
            station("N0CALL-8", "Boat", 80, 1, null, null, "direct", "eight"),
            station("N0CALL-9", "Rocket", 90, 1, null, null, "direct", "nine"),
        )
        show(stations, null)
        listOf("CAR", "HOME", "DIGI", "WX", "HT", "IGT", "TRK", "BOAT", "?").forEachIndexed { index, glyph ->
            rule.onNodeWithTag("stations").performScrollToIndex(index)
            rule.onNodeWithText(glyph).assertIsDisplayed()
        }
    }

    @Test fun listHasNoClickActionsSoItIsReadOnly() {
        show(listOf(station("N0CALL-1", "Car", 45, 1, 38.01, -123.01, "direct", "Mobile")), radio(38.0, -123.0))
        assertEquals(0, rule.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
    }
}
