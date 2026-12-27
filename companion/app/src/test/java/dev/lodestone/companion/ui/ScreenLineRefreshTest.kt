// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regression for MainActivity's one-second screen-line refresh: it must cover the counter/tone page
 * as well as Live View and Terminal, and must stop when the route leaves those pages or the link
 * drops. The last test feeds the page mock readings and changes them, as the refresh tick would.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class ScreenLineRefreshTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun theCounterTonePageRefreshesWhileConnected() {
        assertTrue(autoRefreshesScreenLines(Route.CounterTone, ConnectionUi(stage = Stage.Ready), Lifecycle.State.RESUMED))
    }

    @Test fun theShortwaveGuideRefreshesWhileConnectedOverLink() {
        assertTrue(autoRefreshesScreenLines(Route.ShortwaveGuide, ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link), Lifecycle.State.RESUMED))
        assertFalse(autoRefreshesScreenLines(Route.ShortwaveGuide, ConnectionUi(stage = Stage.Ready, mode = LinkMode.Kiss), Lifecycle.State.RESUMED))
    }

    @Test fun backgroundingStopsPollingUntilVisibleAgain() {
        val link = ConnectionUi(stage = Stage.Ready)
        for (route in listOf(Route.CounterTone, Route.LiveView, Route.Terminal)) {
            assertFalse(autoRefreshesScreenLines(route, link, Lifecycle.State.CREATED))
            assertTrue(autoRefreshesScreenLines(route, link, Lifecycle.State.STARTED))
        }
    }

    @Test fun counterSkipsOtherProtocols() {
        for (mode in listOf(LinkMode.Kiss, LinkMode.Cat)) {
            assertFalse(autoRefreshesScreenLines(Route.CounterTone, ConnectionUi(stage = Stage.Ready, mode = mode), Lifecycle.State.RESUMED))
        }
    }

    @Test fun liveViewAndTerminalStillRefresh() {
        for (route in listOf(Route.LiveView, Route.Terminal)) {
            assertTrue("$route should still refresh", autoRefreshesScreenLines(route, ConnectionUi(stage = Stage.Ready), Lifecycle.State.RESUMED))
        }
    }

    @Test fun navigatingAwayStopsTheRefresh() {
        for (route in Route.values()) {
            if (route == Route.LiveView || route == Route.Terminal || route == Route.CounterTone || route == Route.ShortwaveGuide) continue
            assertFalse("$route should not refresh", autoRefreshesScreenLines(route, ConnectionUi(stage = Stage.Ready), Lifecycle.State.RESUMED))
        }
        assertFalse("no route should not refresh", autoRefreshesScreenLines(null, ConnectionUi(stage = Stage.Ready), Lifecycle.State.RESUMED))
    }

    @Test fun disconnectingStopsTheRefresh() {
        for (stage in Stage.values()) {
            if (stage == Stage.Ready) continue
            assertFalse("$stage should stop the refresh", autoRefreshesScreenLines(Route.CounterTone, ConnectionUi(stage = stage), Lifecycle.State.RESUMED))
        }
    }

    @Test fun newReadingsReplaceTheOldOnesOnTheCounterTonePage() {
        val readings = mutableStateOf(listOf("counter freq=146.52000 s=\"S9\" meter=17 live=1 hold=0"))
        rule.setContent {
            LodestoneTheme(false) {
                CounterToneScreen(
                    AppUiState(
                        connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
                        screenLines = readings.value,
                    ),
                    object : AppActions() {},
                )
            }
        }
        rule.onNodeWithText("146.52000 MHz").assertIsDisplayed()
        rule.runOnIdle { readings.value = listOf("counter freq=446.00000 s=\"S7\" meter=9 live=1 hold=0") }
        rule.onNodeWithText("446.00000 MHz").assertIsDisplayed()
    }
}
