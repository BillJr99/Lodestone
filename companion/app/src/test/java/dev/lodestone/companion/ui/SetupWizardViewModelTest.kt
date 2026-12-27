// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The setup wizard against the real view model and the mock radio (lode-slim-31 fix round 3):
 * Save writes only to the radio the values were read from, and a failed read offers nothing to save.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SetupWizardViewModelTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private val radioA = Device("00:00:00:00:00:01", "mock-a", -58)
    private val radioB = Device("00:00:00:00:00:02", "mock-b", -58)

    private fun createModel(): AppViewModel {
        lateinit var model: AppViewModel
        activity.scenario.onActivity { owner ->
            AppPrefs(owner.application).dailyCheck = false
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(owner.application) as T
            }
            model = ViewModelProvider(owner, factory)[AppViewModel::class.java]
            model.actions.setDemo(true)
        }
        return model
    }

    private fun connect(model: AppViewModel, device: Device) {
        model.actions.connect(device, LinkMode.Link)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Stage.Ready, model.ui.value.connection.stage)
        assertEquals(device.id, model.ui.value.connection.device?.id)
    }

    private fun wizard(model: AppViewModel) = model.ui.value.setupWizardUi

    @Test fun saveAfterSwitchingRadiosIsRefusedWithoutWriting() {
        val model = createModel()
        connect(model, radioA)
        model.actions.loadSetupWizard()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("N0CALL", wizard(model).callsign)
        assertEquals(radioA.id, wizard(model).loadedDeviceId)
        val writesBefore = model.mockTransport.radio.settingsWrites

        connect(model, radioB)
        model.actions.saveSetupWizard("W1XYZ")
        shadowOf(Looper.getMainLooper()).idle()

        val ui = wizard(model)
        assertTrue(ui.error)
        assertTrue(ui.message.orEmpty().contains("changed"))
        assertEquals(writesBefore, model.mockTransport.radio.settingsWrites)
    }

    @Test fun saveWithoutAReadIsRefusedWithoutWriting() {
        val model = createModel()
        model.actions.loadSetupWizard()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(wizard(model).error)
        val writesBefore = model.mockTransport.radio.settingsWrites

        model.actions.saveSetupWizard("W1ABC")
        shadowOf(Looper.getMainLooper()).idle()

        val ui = wizard(model)
        assertTrue(ui.error)
        assertTrue(ui.message.orEmpty().contains("read"))
        assertEquals(writesBefore, model.mockTransport.radio.settingsWrites)
    }

    /** A radio that stops answering ends the read and the save with a message; neither keeps spinning. */
    @Test fun aSilentRadioEndsTheReadAndTheSave() {
        val model = createModel()
        connect(model, radioA)
        val radio = model.mockTransport.radio
        fun wait() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
        radio.mode = LinkMode.Kiss
        model.actions.loadSetupWizard()
        wait()
        assertFalse(wizard(model).loading)
        assertTrue(wizard(model).error)
        radio.mode = LinkMode.Link
        model.actions.loadSetupWizard()
        wait()
        assertEquals("N0CALL", wizard(model).callsign)
        radio.mode = LinkMode.Kiss
        model.actions.saveSetupWizard("W1ABC")
        wait()
        assertFalse(wizard(model).saving)
        assertTrue(wizard(model).message, wizard(model).message.orEmpty().contains("did not answer"))
    }
}
