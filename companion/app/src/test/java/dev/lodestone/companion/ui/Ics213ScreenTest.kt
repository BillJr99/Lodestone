// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.Ics213Sending
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The Send guard: while an ICS-213 is being queued the Send button is off and the progress line
 * shows, so a second tap cannot start a second loop and transmit the message twice.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class Ics213ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val actions = object : AppActions() {}

    @Test
    fun whileSendingTheButtonIsOffAndTheProgressShows() {
        rule.setContent {
            LodestoneTheme(false) {
                Ics213Screen(null, Ics213Sending(2, 4), actions, shareText = { _, _ -> })
            }
        }
        rule.onNodeWithTag("ics213-send").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("ics213-sending").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun withNoSendRunningTheButtonIsOnForAValidForm() {
        rule.setContent {
            LodestoneTheme(false) {
                Ics213Screen(null, null, actions, shareText = { _, _ -> })
            }
        }
        rule.onNodeWithTag("ics213-to").performTextInput("W3ABC-9")
        rule.onNodeWithTag("ics213-from").performTextInput("Dana Ruiz, Duty Officer")
        rule.onNodeWithTag("ics213-subject").performTextInput("Fuel status")
        rule.onNodeWithTag("ics213-message").performTextInput("Generator fuel lasts until 0600 local.")
        rule.onNodeWithTag("ics213-send").performScrollTo().assertIsEnabled()
    }
}
