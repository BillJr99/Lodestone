// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.SlotState
import dev.lodestone.companion.protocol.Station
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

private fun slot(freq10Hz: Long, mode: Int = 1, name: String = "", channel: Int = 0xFFFF): SlotState =
    SlotState(flags = 0, channel = channel, zone = 0, freq10Hz = freq10Hz, mode = mode, power = 1, signalDbm = null, name = name)

private fun radio(active: Int, vararg slots: SlotState): RadioState =
    RadioState(activeSlot = active, flags = 0, batteryPercent = 80, batteryMv = 8000, gps = 0, satellites = 0,
        latitude = null, longitude = null, slots = slots.toList())

private fun station(call: String, agoSeconds: Long): Station =
    Station(call = call, symbol = "HT", agoSeconds = agoSeconds, times = 2, lat = null, lon = null, via = "", comment = "")

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class Slim34WidgetTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun showsActiveSlotFrequencyAndLastHeardStation() {
        val r = radio(0, slot(14_652_000L), slot(44_600_000L), slot(14_439_000L))
        val stations = listOf(station("OLD-1", 900), station("N0CALL", 180))
        rule.setContent { LodestoneTheme(false) { HomeSlotWidget(r, stations) } }
        rule.waitForIdle()
        rule.onNodeWithTag("home-slot").assertExists()
        rule.onNodeWithText("Slot A  146.52000 MHz", substring = true).assertExists()
        rule.onNodeWithText("N0CALL", substring = true).assertExists()
    }

    @Test fun picksMostRecentStationNotFirstInList() {
        val r = radio(1, slot(14_652_000L), slot(44_600_000L), slot(14_439_000L))
        val stations = listOf(station("FIRST-9", 5000), station("NEWER-2", 60))
        rule.setContent { LodestoneTheme(false) { HomeSlotWidget(r, stations) } }
        rule.waitForIdle()
        rule.onNodeWithText("Slot B  446.00000 MHz", substring = true).assertExists()
        rule.onNodeWithText("NEWER-2", substring = true).assertExists()
        rule.onNodeWithText("FIRST-9", substring = true).assertDoesNotExist()
    }

    @Test fun showsFallbacksWithNoRadioAndNoStations() {
        rule.setContent { LodestoneTheme(false) { HomeSlotWidget(null, emptyList()) } }
        rule.waitForIdle()
        rule.onNodeWithTag("home-slot").assertExists()
        rule.onNodeWithText("Radio not connected", substring = true).assertExists()
        rule.onNodeWithText("No stations heard yet", substring = true).assertExists()
    }

    @Test fun theMoreMenuOpensHomeStatus() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-HomeStatus").performScrollTo().performClick()
        rule.onNodeWithTag("screen-home-status").assertIsDisplayed()
        rule.onNodeWithTag("home-slot").assertIsDisplayed()
    }

    @Test fun namesChannelAndModeOnActiveSlot() {
        val r = radio(2, slot(14_652_000L), slot(44_600_000L), slot(14_439_000L, mode = 0, name = "APRS", channel = 6))
        rule.setContent { LodestoneTheme(false) { HomeSlotWidget(r, listOf(station("N0CALL", 10))) } }
        rule.waitForIdle()
        rule.onNodeWithText("Slot C  144.39000 MHz", substring = true).assertExists()
        rule.onNodeWithText("APRS", substring = true).assertExists()
    }
}
