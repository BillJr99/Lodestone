// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The setup wizard's callsign and region steps, mirroring the radio wizard's SETUP-2 and SETUP-3. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class SetupWizardScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val radioA = Device("00:00:00:00:00:01", "mock-a", -58)
    private val radioB = Device("00:00:00:00:00:02", "mock-b", -58)

    private fun show(ui: SetupWizardUi, actions: AppActions, stage: Stage = Stage.Ready, device: Device? = null) {
        val connection = ConnectionUi(stage = stage, mode = LinkMode.Link, device = device)
        rule.setContent { LodestoneTheme(false) { SetupWizardScreen(ui, connection, actions) } }
    }

    @Test fun wizardShowsTheCallsignAndRegionSteps() {
        show(
            SetupWizardUi(loading = false, callsign = "N0CALL", region = 1, loadedDeviceId = radioA.id),
            object : AppActions() {},
            device = radioA,
        )
        rule.onNodeWithTag("setup-callsign").assertIsDisplayed()
        rule.onNodeWithText("United States").assertIsDisplayed()
        rule.onNodeWithText("set on the radio", substring = true).assertIsDisplayed()
    }

    @Test fun savingSendsTheEditedCallsign() {
        var saved: String? = null
        show(
            SetupWizardUi(loading = false, callsign = "N0CALL", region = 1, loadedDeviceId = radioA.id),
            object : AppActions() {
                override fun saveSetupWizard(callsign: String) {
                    saved = callsign
                }
            },
            device = radioA,
        )
        rule.onNodeWithTag("setup-callsign").performTextClearance()
        rule.onNodeWithTag("setup-callsign").performTextInput("W1ABC")
        rule.onNodeWithTag("setup-save").performClick()
        assertEquals("W1ABC", saved)
    }

    @Test fun saveStaysOffWhenAnotherRadioIsConnected() {
        show(
            SetupWizardUi(loading = false, callsign = "W1ABC", region = 1, loadedDeviceId = radioA.id),
            object : AppActions() {},
            device = radioB,
        )
        rule.onNodeWithTag("setup-callsign").assertIsDisplayed()
        rule.onNodeWithTag("setup-save").assertIsNotEnabled()
    }

    @Test fun failedFirstReadOffersNoSaveButton() {
        show(
            SetupWizardUi(loading = false, message = "The radio's settings could not be read.", error = true),
            object : AppActions() {},
            device = radioA,
        )
        rule.onNodeWithTag("setup-try-again").assertIsDisplayed()
        rule.onNodeWithText("Save callsign", substring = true).assertDoesNotExist()
    }

    @Test fun wizardAsksToConnectWhenTheRadioIsAway() {
        show(SetupWizardUi(), object : AppActions() {}, Stage.Idle)
        rule.onNodeWithTag("setup-needs-radio").assertIsDisplayed()
    }

    private class RecordingActions(var loads: Int = 0) : AppActions() {
        override fun loadSetupWizard() { loads++ }
    }

    @Test fun wizardLoadsSettingsWhenTheRadioIsReady() {
        val actions = RecordingActions()
        show(SetupWizardUi(), actions, Stage.Ready)
        rule.runOnIdle {}
        assertTrue(actions.loads >= 1)
    }

    @Test fun wizardRetryButtonReloadsAfterAReadError() {
        val actions = RecordingActions()
        show(SetupWizardUi(loading = false, message = "The radio's settings could not be read.", error = true), actions, Stage.Ready)
        val before = actions.loads
        rule.onNodeWithTag("setup-try-again").performClick()
        rule.runOnIdle {}
        assertTrue(actions.loads > before)
    }
}
