// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.AprsMailUi
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The APRSLink compose screen after a line failed: the draft stays in the field and no button can send it. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AprsMailScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun aFailedLineKeepsTheDraftAndDisablesSending() {
        val ui = AprsMailUi(
            to = "sam@example.test", subject = "Hi", line = "the next draft",
            composing = false, failure = "line 1 was rejected",
        )
        rule.setContent { LodestoneTheme(false) { AprsMailScreen(ui, AppActions()) } }

        // The typed line was not sent and is still on screen for another try after a new SP.
        rule.onNodeWithTag("aprsmail-line").assertTextContains("the next draft", substring = true)
        rule.onNodeWithTag("aprsmail-send-line").assertIsNotEnabled()
        rule.onNodeWithTag("aprsmail-finish").assertIsNotEnabled()
        rule.onNodeWithText("line 1 was rejected").assertExists()
    }
}
