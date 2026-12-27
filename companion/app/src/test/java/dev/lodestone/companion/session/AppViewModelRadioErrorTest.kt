// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import dev.lodestone.companion.ui.AppUiState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real [AppViewModel] tests for `lode-companion-tune-error`: the five tune and slot calls
 * (step, makeActive, tuneChannel, setFrequency, setMode) must surface the radio's reason
 * on [AppUiState.radioError], and clear it when the radio takes the change.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelRadioErrorTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private val device = Device("00:00:00:00:00:01", "mock", -58)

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

    @Suppress("UNCHECKED_CAST")
    private fun installSession(model: AppViewModel, transport: RadioTransport): RadioSession {
        val s = RadioSession(transport, model.viewModelScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        val field = AppViewModel::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(model) as MutableStateFlow<RadioSession?>).value = s
        return s
    }

    private fun connect(model: AppViewModel) {
        model.actions.connect(device, LinkMode.Link)
        awaitCondition("radio connected") { model.ui.value.connection.stage == Stage.Ready }
    }

    private fun awaitCondition(what: String, timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("timed out waiting for $what", predicate())
    }

    /** Slot 3 is out of range, so the test radio answers every one of the five calls with BadArg. */
    private fun refused(model: AppViewModel) = awaitCondition("the radio's reason") { model.ui.value.radioError != null }

    @Test fun aRefusedStepSaysWhy() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.step(3, 1)
        refused(model)

        assertEquals("The radio refused the change (BadArg).", model.ui.value.radioError)
    }

    @Test fun aRefusedMakeActiveSaysWhy() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.makeActive(3)
        refused(model)

        assertEquals("The radio refused the change (BadArg).", model.ui.value.radioError)
    }

    @Test fun aRefusedTuneChannelSaysWhy() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.tuneChannel(3, 1)
        refused(model)

        assertEquals("The radio refused the change (BadArg).", model.ui.value.radioError)
    }

    @Test fun aRefusedSetFrequencySaysWhy() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.setFrequency(3, 146.52)
        refused(model)

        assertEquals("The radio refused the change (BadArg).", model.ui.value.radioError)
    }

    @Test fun aRefusedSetModeSaysWhy() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.setMode(3, 1)
        refused(model)

        assertEquals("The radio refused the change (BadArg).", model.ui.value.radioError)
    }

    /** A change the radio takes leaves no error, so the note on the screen comes back. */
    @Test fun anAcceptedChangeClearsTheReason() {
        val model = createModel()
        installSession(model, MockTransport(MockRadio()))
        connect(model)

        model.actions.step(3, 1)
        refused(model)

        model.actions.step(0, 1)
        awaitCondition("the reason to clear") { model.ui.value.radioError == null }

        assertNull(model.ui.value.radioError)
    }
}
