// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * lode-slim-16 sync: the merge with lode-slim-21 keeps both the counter/tone route and the
 * RAD950 Audio route, and the later merge with master keeps the radiosonde route too. A bad
 * conflict resolution that drops any of them fails here.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class MoreRoutes216Test {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun the_merged_routes_keep_counter_tone_rad950_audio_and_radiosonde() {
        val names = Route.values().map { it.name }
        assertTrue("CounterTone missing from Route: $names", "CounterTone" in names)
        assertTrue("Rad950Audio missing from Route: $names", "Rad950Audio" in names)
        assertTrue("Radiosonde missing from Route: $names", "Radiosonde" in names)
    }

    /** The read-only radio pages the More menu must keep offering, with their exact labels. */
    private val readOnlyPages = listOf(
        "Terminal" to Route.Terminal,
        "Event log" to Route.EventLog,
        "Receive diagnostics" to Route.Diagnostics,
        "About" to Route.About,
        "Key test" to Route.KeyTest,
        "Status" to Route.Status,
        "Counter and tone search" to Route.CounterTone,
    )

    @Test fun theMenuCoversEveryReadOnlyRadioPageWithItsLabel() {
        rule.setContent { LodestoneTheme(false) { MoreScreen(ConnectionUi(), 0) { } } }
        for ((label, _) in readOnlyPages) {
            rule.onNodeWithText(label).performScrollTo().assertExists()
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
    }

    @Test fun moreOpensEachRadioPageAlongsideCounterTone() {
        var opened: Route? = null
        rule.setContent { LodestoneTheme(false) { MoreScreen(ConnectionUi(), 0) { opened = it } } }
        for ((label, route) in readOnlyPages) {
            rule.onNodeWithText(label).performScrollTo().performClick()
            rule.runOnIdle { assertEquals(label, route, opened) }
        }
    }

    @Test fun the_more_menu_opens_counter_tone() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-CounterTone").performScrollTo().performClick()
        rule.onNodeWithTag("screen-counter-tone").assertIsDisplayed()
    }

    @Test fun the_snapshot_route_survives_and_opens() {
        val names = Route.values().map { it.name }
        assertTrue("Snapshot missing from Route: $names", "Snapshot" in names)
        var nav = Nav(tab = Tab.More)
        rule.setContent {
            var current by remember { mutableStateOf(nav) }
            LodestoneTheme(false) { AppContent(AppUiState(), current, { current = it; nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-Snapshot").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(Route.Snapshot, nav.route) }
        rule.onNodeWithTag("screen-snapshot").assertIsDisplayed()
    }

    @Test fun the_merged_routes_keep_packs_and_local_zone_too() {
        val names = Route.values().map { it.name }
        assertTrue("ChannelPacks missing from Route: $names", "ChannelPacks" in names)
        assertTrue("LocalZone missing from Route: $names", "LocalZone" in names)
    }

    @Test fun the_merge_with_master_keeps_the_link_radio_pages() {
        val names = Route.values().map { it.name }
        for (route in listOf("Terminal", "EventLog", "Diagnostics", "About", "KeyTest", "Status")) {
            assertTrue("$route missing from Route after the master merge: $names", route in names)
        }
    }

    @Test fun the_slim30_merge_keeps_both_sides_routes() {
        val names = Route.values().map { it.name }
        for (route in listOf("CwPractice", "GpsPosition", "Waypoints")) {
            assertTrue("$route missing from Route after the slim-30 merge (master side): $names", route in names)
        }
        assertTrue("RadioSettings missing from Route after the slim-30 merge (lane side): $names", "RadioSettings" in names)
    }

    @Test fun the_master_merge_keeps_both_the_guide_and_the_schedule() {
        val names = Route.values().map { it.name }
        for (route in listOf("ShortwaveGuide", "Eibi")) {
            assertTrue("$route missing from Route after the master merge: $names", route in names)
        }
    }

    @Test fun bothMergedRoutesOpenTheirOwnScreens() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-ShortwaveGuide").performScrollTo().performClick()
        rule.onNodeWithTag("screen-shortwave-guide").assertIsDisplayed()
        // Back to the More list before opening the other merged route.
        rule.onNodeWithTag("tab-More").performClick()
        rule.onNodeWithTag("more-Eibi").performScrollTo().performClick()
        rule.onNodeWithTag("screen-eibi").assertIsDisplayed()
    }

    @Test fun moreOpensPocsagAlongsideTerminal() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-Terminal").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("more-Pocsag").performScrollTo().performClick()
        rule.onNodeWithTag("screen-pocsag").assertIsDisplayed()
    }

    @Test fun moreOpensOutlook() {
        assertTrue("Outlook missing from Route: ${Route.values().map { it.name }}", "Outlook" in Route.values().map { it.name })
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-Outlook").performScrollTo().performClick()
        rule.onNodeWithTag("screen-outlook").assertIsDisplayed()
        rule.onNodeWithTag("outlook-refresh").assertIsDisplayed()
    }
}
