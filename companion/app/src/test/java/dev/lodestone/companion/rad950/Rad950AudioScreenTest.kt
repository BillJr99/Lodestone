// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rad950

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.ui.AppActions
import dev.lodestone.companion.ui.AppContent
import dev.lodestone.companion.ui.AppUiState
import dev.lodestone.companion.ui.LodestoneTheme
import dev.lodestone.companion.ui.Nav
import dev.lodestone.companion.ui.Route
import dev.lodestone.companion.ui.Tab
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class Rad950AudioScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun sampleFrame() = Rad950Frame(
        payload64 = 0x30DDC102171B0000L,
        isRx = false,
        slotUtcS = 1_791_400_000L,
        audioHz = 1500,
        timeOffsetMs = 0,
        snrDb = -6,
        mode = Rad950Mode.Slot10s,
        sender = "NQ6N",
        recipient = null,
        grid = "EN61",
        reportSnrDb = null,
        ack = false,
        txPwr = 7,
    )

    @Test fun moreRouteUsesExplicitListenAndStopsOnDeparture() {
        val calls = mutableListOf<Boolean>()
        val action = object : AppActions() {
            override fun rad950AudioListen(enabled: Boolean) { calls += enabled }
        }
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, action) }
        }
        rule.onNodeWithTag("more-Rad950Audio").performScrollTo().performClick()
        rule.onNodeWithTag("screen-rad950-audio").assertIsDisplayed()
        rule.onNodeWithTag("rad950-audio-listen").assertIsOff().performClick()
        rule.runOnIdle { assertEquals(listOf(true), calls) }
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithTag("more-Rad950Audio").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { assertEquals(listOf(true, false), calls) }
    }

    @Test fun showsDecodedRowTimingNoteAndReceiveOnlyBanner() {
        val state = Rad950State(
            listening = true,
            inputName = "Audio input",
            rateHz = 24_000,
            levelDbfs = -20.0,
            rows = listOf(Rad950Row(1_791_400_000_000L, sampleFrame())),
        )
        rule.setContent {
            LodestoneTheme(false) {
                AppContent(AppUiState(rad950Audio = state), Nav(Tab.More, Route.Rad950Audio), {}, AppActions())
            }
        }
        rule.onNodeWithTag("rad950-audio-note").assertIsDisplayed()
        rule.onNodeWithTag("rad950-audio-timing").assertIsDisplayed()
        rule.onNodeWithText("190640 UTC   NQ6N   EN61").assertIsDisplayed()
        rule.onNodeWithText("CQ  tx pwr 7  audio 1500 Hz  dt 0 ms  snr -6 dB").assertIsDisplayed()
    }
}
