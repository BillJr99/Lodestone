// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun linkUiAndMoreReachTerminalWithoutClippingRowsOrColumns() = runTest(UnconfinedTestDispatcher()) {
        val transport = MockTransport()
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        val help = "help " + "Scroll to read the whole line. ".repeat(3).trimEnd()
        transport.radio.screenPages = listOf(
            "screen menu\n\nbar lock=0\n$help\n",
            (1..12).joinToString("") { "row $it\n" },
            (13..24).joinToString("") { "row $it\n" } + "hints MENU\n",
        )
        session.refreshScreen()
        rule.setContent {
            LodestoneTheme(false) { TerminalScreen(session.screen.value, session.connection.value) }
        }
        rule.onNodeWithText("screen menu").assertIsDisplayed()
        val title = rule.onNodeWithText("screen menu").fetchSemanticsNode().boundsInRoot
        val bar = rule.onNodeWithText("bar lock=0").fetchSemanticsNode().boundsInRoot
        assertEquals(title.height, bar.top - title.bottom, 1f)
        rule.onNodeWithText(help).assertIsDisplayed()
        rule.onNodeWithText("row 12").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("hints MENU").performScrollTo().assertIsDisplayed()
    }
}
