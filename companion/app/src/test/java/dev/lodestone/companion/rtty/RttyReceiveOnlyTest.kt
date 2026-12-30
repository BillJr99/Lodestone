// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rtty

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.ui.AppActions
import dev.lodestone.companion.ui.RttyScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Receive-only RTTY screen tests: decoded lines render from memory, Listen and Reverse call
 * their actions, Reverse stays off while listening, permission and error warnings show, and
 * no transmit control exists.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class RttyReceiveOnlyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class FakeActions : AppActions() {
        val listenCalls = mutableListOf<Boolean>()
        val reverseCalls = mutableListOf<Boolean>()
        override fun rttyListen(enabled: Boolean) { listenCalls.add(enabled) }
        override fun rttyReverse(enabled: Boolean) { reverseCalls.add(enabled) }
    }

    private fun lines() = listOf(
        RttyLine("RYRY TEST DE W1AW", 17, 1_000L),
        RttyLine("QTH NEWINGTON CT", 15, 2_000L),
    )

    @Test fun showsTheScreenAndItsDecodedLines() {
        rule.setContent { RttyScreen(RttyState(lines = lines()), AppActions()) }
        rule.onNodeWithTag("screen-rtty").assertExists()
        rule.onNodeWithText("RYRY TEST DE W1AW").assertExists()
        rule.onNodeWithText("QTH NEWINGTON CT").assertExists()
    }

    @Test fun listenSwitchCallsTheListenAction() {
        val actions = FakeActions()
        rule.setContent { RttyScreen(RttyState(), actions) }
        rule.onNodeWithTag("rtty-listen").assertIsDisplayed().performClick()
        assertEquals(listOf(true), actions.listenCalls)
    }

    @Test fun reverseSwitchCallsTheReverseActionWhenIdle() {
        val actions = FakeActions()
        rule.setContent { RttyScreen(RttyState(), actions) }
        rule.onNodeWithTag("rtty-reverse").assertIsEnabled().performClick()
        assertEquals(listOf(true), actions.reverseCalls)
    }

    @Test fun reverseStaysOffWhileListening() {
        val actions = FakeActions()
        rule.setContent { RttyScreen(RttyState(listening = true), actions) }
        rule.onNodeWithTag("rtty-reverse").assertIsNotEnabled()
        assertEquals(emptyList<Boolean>(), actions.reverseCalls)
    }

    @Test fun permanentDenialPointsAtAndroidSettings() {
        rule.setContent {
            RttyScreen(RttyState(permissionDenied = true, permissionPermanentlyDenied = true), AppActions())
        }
        rule.onNodeWithTag("rtty-permission-warning").assertIsDisplayed()
        rule.onNodeWithText("Allow the microphone in Android settings").assertExists()
    }

    @Test fun temporaryDenialAsksForMicrophoneAccess() {
        rule.setContent { RttyScreen(RttyState(permissionDenied = true), AppActions()) }
        rule.onNodeWithText("Allow microphone access to listen.").assertExists()
    }

    @Test fun errorTextShows() {
        rule.setContent { RttyScreen(RttyState(error = "Audio input is unavailable."), AppActions()) }
        rule.onNodeWithText("Audio input is unavailable.").assertExists()
    }

    @Test fun noTransmitControlExists() {
        rule.setContent { RttyScreen(RttyState(lines = lines()), AppActions()) }
        rule.onNodeWithTag("rtty-send").assertDoesNotExist()
        rule.onNodeWithTag("rtty-transmit").assertDoesNotExist()
        rule.onNodeWithTag("rtty-listen").assertExists()
        rule.onNodeWithTag("rtty-reverse").assertExists()
    }
}
