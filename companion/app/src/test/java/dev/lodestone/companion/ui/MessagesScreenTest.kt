// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The APRS messages form is read-only until the person acts: MSGS gives the rows, and only the delete
 * affordance writes. This pins the bubble tags and the absent write on display.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MessagesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Records the one write the form can reach; a display and a plain tap must leave it empty. */
    private class Recorder : AppActions() {
        val calls = mutableListOf<String>()
        override fun delete(m: AprsMessage) { calls += "delete:${m.text}" }
    }

    @Test fun bubblesShowBothDirectionsAndWriteNothingOnSelection() {
        val rec = Recorder()
        val inbound = AprsMessage(inbound = true, state = MessageState.Unread, tries = 0, agoSeconds = 300, peer = "VE3FOX", text = "Ping")
        val outbound = AprsMessage(inbound = false, state = MessageState.Acked, tries = 1, agoSeconds = 45, peer = "VE3FOX", text = "Pong")
        rule.setContent {
            MessagesScreen(listOf(inbound, outbound), ConnectionUi(Stage.Ready, mode = LinkMode.Link), {}, rec)
        }
        rule.waitForIdle()

        rule.onNodeWithTag("screen-messages").assertIsDisplayed()
        rule.onNodeWithTag("bubble-in").assertIsDisplayed()
        rule.onNodeWithTag("bubble-out").assertIsDisplayed()
        rule.onNodeWithText("VE3FOX").assertIsDisplayed()
        rule.onNodeWithText("To VE3FOX").assertIsDisplayed()
        rule.onNodeWithText("5 min ago   new").assertIsDisplayed()
        rule.onNodeWithText("45s ago   delivered").assertIsDisplayed()

        // A bubble carries no click handler: a touch on one writes nothing.
        rule.onNodeWithTag("bubble-in").performTouchInput { click() }
        rule.onNodeWithTag("bubble-out").performTouchInput { click() }
        rule.waitForIdle()

        assertEquals(emptyList<String>(), rec.calls)
    }
}
