// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.PttUi
import dev.lodestone.companion.session.Snapshot
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class LiveKeypadScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun disabledRemoteKeysShowsTheOffBannerWithoutControls() {
        showKeypad(remoteKeys = false)
        rule.onNodeWithText("Remote keys is off on the radio.").assertIsDisplayed()
        assertControlsAreAbsent()
    }

    @Test fun missingRemoteKeysFlagShowsTheUnreportedBannerWithoutControls() {
        showKeypad(remoteKeys = null)
        rule.onNodeWithText("The radio did not report Remote keys.").assertIsDisplayed()
        assertControlsAreAbsent()
    }

    @Test fun enabledRemoteKeysWithAFreshSnapshotShowsKeyAndKnobControls() {
        showKeypad(remoteKeys = true)
        rule.onNodeWithText("Remote keypad").assertIsDisplayed()
        rule.onNodeWithText("MENU").assertIsEnabled()
        rule.onNodeWithText("Knob left").assertIsEnabled()
    }

    @Test fun phonePttOnShowsTheHoldToTalkButton() {
        showKeypad(remoteKeys = true, phonePtt = true)
        rule.onNodeWithText("Remote keypad").assertIsDisplayed()
        rule.onNodeWithText("Hold to talk").assertIsDisplayed()
    }

    @Test fun phonePttOffHidesTheHoldToTalkButton() {
        showKeypad(remoteKeys = true, phonePtt = false)
        rule.onNodeWithText("Remote keypad").assertIsDisplayed()
        rule.onNodeWithText("Hold to talk").assertDoesNotExist()
    }

    @Test fun phonePttUnreportedHidesTheHoldToTalkButton() {
        showKeypad(remoteKeys = true, phonePtt = null)
        rule.onNodeWithText("Remote keypad").assertIsDisplayed()
        rule.onNodeWithText("Hold to talk").assertDoesNotExist()
    }

    @Test fun aWriteReasonDisablesTheHoldToTalkButton() {
        showKeypad(remoteKeys = true, phonePtt = true, ptt = PttUi(disabledReason = "The radio is busy writing. Try again."))
        rule.onNodeWithText("Hold to talk").assertIsDisplayed()
        rule.onNodeWithText("Hold to talk").assertIsNotEnabled()
    }

    @Test fun theHoldToTalkButtonHasNoClickActionSoTalkBackNeverKeys() {
        showKeypad(remoteKeys = true, phonePtt = true)
        rule.onNodeWithText("Hold to talk").assertHasNoClickAction()
    }

    @Test fun disconnectedLiveViewDoesNotShowAnUnreportedFlag() {
        rule.setContent {
            LodestoneTheme(false) { LiveViewScreen(emptyList(), ConnectionUi(), AppActions()) }
        }
        rule.onNodeWithText("Connect to a radio (More, Connect) to see its screen.").assertIsDisplayed()
        rule.onNodeWithText("The radio did not report Remote keys.").assertDoesNotExist()
        assertControlsAreAbsent()
    }

    private fun showKeypad(remoteKeys: Boolean?, phonePtt: Boolean? = null, ptt: PttUi = PttUi()) {
        val now = 1_000L
        val snapshot = Snapshot(listOf("Menu"), partial = false, session = 1L, routeEpoch = 1L, seq = 1L, observedAt = now)
        rule.setContent {
            LodestoneTheme(false) {
                LiveKeypad(remoteKeys, phonePtt, ptt, null, snapshot, now, AppActions())
            }
        }
    }

    private fun assertControlsAreAbsent() {
        rule.onNodeWithText("Remote keypad").assertDoesNotExist()
        rule.onNodeWithText("MENU").assertDoesNotExist()
        rule.onNodeWithText("Knob left").assertDoesNotExist()
    }
}
