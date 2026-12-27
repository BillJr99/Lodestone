// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.GpsWaypoint
import dev.lodestone.companion.protocol.RadioState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class GpsScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val radio = RadioState(0, 0, 80, 7400, 2, 7, 45.4215, -75.6972, emptyList())
    private val waypoints = listOf(
        GpsWaypoint(0, "Camp", 45.4215, -75.6972, 0),
        GpsWaypoint(1, "Summit", 45.5000, -75.8000, 1),
    )

    @Test fun positionShowsRadioFixAndNearestWaypoint() {
        rule.setContent { LodestoneTheme(false) { GpsPositionScreen(radio, waypoints) } }

        rule.onNodeWithTag("screen-gps-position").assertExists()
        rule.onNodeWithTag("gps-status").assertTextContains("fix", substring = true)
        rule.onNodeWithTag("gps-coordinates").assertTextContains("45.4215", substring = true).assertTextContains("-75.6972", substring = true)
        rule.onNodeWithTag("gps-nearest").assertTextContains("Camp", substring = true)
    }

    @Test fun waypointsShowDistanceFromRadioFix() {
        rule.setContent { LodestoneTheme(false) { WaypointsScreen(radio, waypoints) } }

        rule.onNodeWithTag("screen-waypoints").assertExists()
        rule.onNodeWithTag("waypoint-0").assertTextContains("Camp", substring = true).assertTextContains("Mark", substring = true)
        rule.onNodeWithTag("waypoint-1").assertTextContains("Summit", substring = true).assertTextContains("km", substring = true)
    }

    @Test fun waypointsRemainVisibleWithoutAFix() {
        rule.setContent {
            LodestoneTheme(false) {
                WaypointsScreen(radio.copy(gps = 1, latitude = null, longitude = null), waypoints)
            }
        }

        rule.onNodeWithTag("gps-no-fix").assertExists()
        rule.onNodeWithTag("waypoint-0").assertTextContains("Camp", substring = true).assertTextContains("No GPS fix", substring = true)
    }
}