// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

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
import dev.lodestone.companion.ft8.Decoded
import dev.lodestone.companion.ft8.Ft8Mode
import dev.lodestone.companion.ft8.Ft8Row
import dev.lodestone.companion.ft8.Ft8State
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class Ft8ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun moreRouteUsesExplicitListenAndStopsOnDeparture() {
        val calls = mutableListOf<Boolean>()
        var mode = Ft8Mode.Ft8
        val action = object : AppActions() {
            override fun ft8Listen(enabled: Boolean) { calls += enabled }
            override fun ft8Mode(value: Ft8Mode) { mode = value }
        }
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, action) }
        }
        rule.onNodeWithTag("more-Ft8").performScrollTo().performClick()
        rule.onNodeWithTag("screen-ft8").assertIsDisplayed()
        rule.onNodeWithTag("ft8-listen").assertIsOff().performClick()
        rule.onNodeWithTag("ft8-mode-ft4").performClick()
        rule.runOnIdle {
            assertEquals(listOf(true), calls)
            assertEquals(Ft8Mode.Ft4, mode)
        }
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithTag("more-Ft8").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { assertEquals(listOf(true, false), calls) }
    }

    @Test fun showsDecodedRowAndPermanentPermissionDenial() {
        val result = Decoded("CQ K1ABC FN42", 1500.0, 0.552, 0.004, 19.0, 38)
        val state = Ft8State(
            mode = Ft8Mode.Ft4,
            rows = listOf(Ft8Row(0L, result)),
            permissionDenied = true,
            permissionPermanentlyDenied = true,
        )
        rule.setContent {
            LodestoneTheme(false) {
                AppContent(AppUiState(ft8 = state), Nav(Tab.More, Route.Ft8), {}, AppActions())
            }
        }
        rule.onNodeWithTag("ft8-permission-warning").assertIsDisplayed()
        rule.onNodeWithText("Allow the microphone in Android settings").assertIsDisplayed()
        rule.onNodeWithText("CQ K1ABC FN42").assertIsDisplayed()
        rule.onNodeWithText("000000 UTC   Sync 19   dt +0.0 s   1500 Hz").assertIsDisplayed()
        rule.onNodeWithTag("ft8-clock-warning").assertDoesNotExist()
    }
}
