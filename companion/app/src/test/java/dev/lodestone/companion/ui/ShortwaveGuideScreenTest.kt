// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.guide.GuideRow
import dev.lodestone.companion.guide.ShortwaveGuideUi
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The shortwave guide screen: the More row, the counter match, and the import button. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class ShortwaveGuideScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val counter = "counter freq=10.00000 s=\"S9\" meter=17 live=1 hold=0"

    @Test fun theMoreRowOpensTheGuide() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-ShortwaveGuide").performScrollTo().performClick()
        rule.onNodeWithTag("screen-shortwave-guide").assertIsDisplayed()
    }

    @Test fun theCounterFrequencyNamesWwv() {
        val ui = AppUiState(
            connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
            screenLines = listOf(counter),
        )
        rule.setContent { LodestoneTheme(false) { ShortwaveGuideScreen(ui, object : AppActions() {}, nowMinute = 12 * 60) } }
        rule.onNodeWithTag("guide-frequency").assertIsDisplayed()
        rule.onNodeWithText("10.00000 MHz").assertIsDisplayed()
        rule.onNodeWithTag("guide-match").assertTextContains("WWV")
    }

    @Test fun aCloserUserRowWins() {
        val ui = AppUiState(
            connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
            screenLines = listOf("counter freq=10.00100 s=\"S9\" meter=17 live=1 hold=0"),
            guide = ShortwaveGuideUi(userRows = listOf(GuideRow(10_001, 0, 0, "My net"))),
        )
        rule.setContent { LodestoneTheme(false) { ShortwaveGuideScreen(ui, object : AppActions() {}, nowMinute = 12 * 60) } }
        rule.onNodeWithTag("guide-match").assertTextContains("My net")
    }

    @Test fun theCounterToleranceIsExactInTheCountersTenHertzUnits() {
        val ui = AppUiState(
            connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
            // 10.00599 MHz: 5.99 kHz above the 10 MHz WWV row, outside the stated 5 kHz tolerance.
            screenLines = listOf("counter freq=10.00599 s=\"S9\" meter=17 live=1 hold=0"),
        )
        rule.setContent { LodestoneTheme(false) { ShortwaveGuideScreen(ui, object : AppActions() {}, nowMinute = 12 * 60) } }
        rule.onNodeWithTag("guide-match").assertTextContains("No station", substring = true)
    }

    @Test fun duplicateUserRowsGetDistinctTestTags() {
        val ui = AppUiState(
            connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
            guide = ShortwaveGuideUi(userRows = listOf(GuideRow(10_000, 0, 0, "Net"), GuideRow(10_000, 0, 0, "Net"))),
        )
        rule.setContent { LodestoneTheme(false) { ShortwaveGuideScreen(ui, object : AppActions() {}, nowMinute = 12 * 60) } }
        // The tag carries the row index, so a duplicate import no longer collides.
        rule.onAllNodesWithTag("guide-row-10-Net-10000").assertCountEquals(1)
        rule.onAllNodesWithTag("guide-row-11-Net-10000").assertCountEquals(1)
    }

    @Test fun importCallsTheAction() {
        var imports = 0
        val actions = object : AppActions() { override fun pickGuideCsv() { imports += 1 } }
        val ui = AppUiState(connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link))
        rule.setContent { LodestoneTheme(false) { ShortwaveGuideScreen(ui, actions, nowMinute = 12 * 60) } }
        rule.onNodeWithTag("guide-import").performClick()
        assertEquals(1, imports)
    }

    @Test fun aDisconnectedRadioShowsTheConnectBanner() {
        rule.setContent {
            LodestoneTheme(false) {
                ShortwaveGuideScreen(AppUiState(connection = ConnectionUi(stage = Stage.Idle)), object : AppActions() {}, nowMinute = 12 * 60)
            }
        }
        rule.onNodeWithText("Connect to a radio (More, Connect) to read its frequency counter.").assertExists()
    }
}
