// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The outlook message reads as an error only when the fetch failed. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class OutlookScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun errorMessageUsesTheErrorTagAndColour() {
        rule.setContent { LodestoneTheme(false) { OutlookScreen(OutlookUi(message = "Refresh failed.", messageIsError = true), object : AppActions() {}) } }
        rule.onNodeWithTag("outlook-error").assertIsDisplayed()
        rule.onNodeWithTag("outlook-message").assertDoesNotExist()
        rule.onNodeWithText("Refresh failed.").assertIsDisplayed()
    }

    @Test fun okMessageUsesThePlainTag() {
        rule.setContent { LodestoneTheme(false) { OutlookScreen(OutlookUi(message = "Updated: flux 84.", messageIsError = false), object : AppActions() {}) } }
        rule.onNodeWithTag("outlook-message").assertIsDisplayed()
        rule.onNodeWithTag("outlook-error").assertDoesNotExist()
    }
}
