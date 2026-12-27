// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The counter and tone-search results from the radio's screen text. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class CounterToneScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(lines: List<String>) {
        val ui = AppUiState(
            connection = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
            screenLines = lines,
        )
        rule.setContent { LodestoneTheme(false) { CounterToneScreen(ui, object : AppActions() {}) } }
    }

    @Test fun counterAndToneResultsShow() {
        show(
            listOf(
                "counter freq=146.52000 s=\"S9\" meter=17 live=1 hold=0",
                "tsearch slot=A found=\"T 100.0\" open=1 s=\"S9\" ask=0 hits=\"T 100.0,T 107.0\"",
            ),
        )
        rule.onNodeWithText("146.52000 MHz").assertIsDisplayed()
        rule.onNodeWithText("T 100.0").assertIsDisplayed()
    }

    @Test fun aScreenWithNeitherSaysOpenTheRadioScreen() {
        show(listOf("home freq=146.52000", "screen home"))
        rule.onNodeWithTag("counter-tone-empty").assertIsDisplayed()
    }
}
