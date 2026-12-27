// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.MockRadio
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class RadioScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(confirmed: Boolean, radioError: String? = null) = rule.setContent {
        LodestoneTheme(false) { RadioScreen(MockRadio.demoState().copy(confirmed = confirmed), ConnectionUi(stage = Stage.Ready), object : AppActions() {}, radioError = radioError) }
    }

    @Test fun aStateThatIsNotConfirmedSaysSo() {
        show(confirmed = false)
        rule.onNodeWithTag("dial-note").assertTextContains("Not confirmed", substring = true)
    }

    @Test fun aConfirmedStateShowsTheDialHelp() {
        show(confirmed = true)
        rule.onNodeWithTag("dial-note").assertTextContains("Drag the dial", substring = true)
    }

    @Test fun aRefusedChangeReplacesTheDialHelpWithTheReason() {
        show(confirmed = true, radioError = "The radio refused the change (BadArg).")
        rule.onNodeWithTag("dial-note").assertTextContains("The radio refused the change (BadArg).", substring = true)
    }

    @Test fun aTimeoutShowsTheMessageWithoutClaimingRefusal() {
        show(confirmed = true, radioError = "The radio did not answer. Is it on, in range, and is KISS mode off on it (menu 0 5 8)?")
        rule.onNodeWithTag("dial-note").assertTextEquals("The radio did not answer. Is it on, in range, and is KISS mode off on it (menu 0 5 8)?")
    }

    @Test fun anOutOfRangeActiveSlotShowsABannerInsteadOfCrashing() {
        rule.setContent {
            LodestoneTheme(false) {
                RadioScreen(MockRadio.demoState().copy(activeSlot = 99), ConnectionUi(stage = Stage.Ready), object : AppActions() {}, radioError = null)
            }
        }
        rule.onNodeWithTag("screen-radio").assertExists()
        rule.onNodeWithTag("active-slot").assertDoesNotExist()
    }
}
