// Copyright (c) 2026 billjr99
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
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The APRSLink compose field while a line's acknowledgement is in flight: the user can type the next
 * line before the ack arrives, and the completion handler must not overwrite it with the line that
 * was sent. A rejection keeps the newest text, and an ack clears the field only when it still holds
 * the line that went out. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelAprsMailTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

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
        }
        return model
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(predicate: () -> Boolean) {
        var tries = 0
        while (!predicate() && tries++ < 500) idle()
        assertTrue("condition not reached", predicate())
    }

    private fun rule_run(block: () -> Unit) {
        activity.scenario.onActivity { block() }
        idle()
    }

    private fun push(model: AppViewModel, text: String) {
        model.mockTransport.push(
            model.mockTransport.radio.pushMessage(
                AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", text),
            ),
        )
        idle()
    }

    /** Opens a compose and acks the SP line, so a body line can go out. */
    private fun compose(model: AppViewModel) {
        model.actions.setDemo(true)
        model.actions.connect(Device("00:00:00:00:00:01", "mock", -58), LinkMode.Link)
        idle()
        assertEquals(Stage.Ready, model.ui.value.connection.stage)
        rule_run { model.actions.mailBegin("sam@example.test", "Hi") }
        await { model.ui.value.mail.busy }
        push(model, "ack1")
        await { model.ui.value.mail.composing }
    }

    /** Types the line as the field would, then sends it, as the Send line button does. */
    private fun sendLine(model: AppViewModel, text: String) {
        rule_run { model.actions.mailLine(text) }
        rule_run { model.actions.mailSendLine(text) }
        await { model.ui.value.mail.busy }
    }

    @Test fun aRejectedLineKeepsTheNewestDraft() {
        val model = createModel()
        compose(model)
        sendLine(model, "first draft")

        // The ack is still in flight and the user types the next line.
        rule_run { model.actions.mailLine("second draft") }
        push(model, "rej2")

        await { !model.ui.value.mail.busy }
        assertEquals("second draft", model.ui.value.mail.line)
        assertTrue(model.ui.value.mail.failure!!.contains("rejected"))
    }

    @Test fun anAckedLineKeepsTheNewestDraft() {
        val model = createModel()
        compose(model)
        sendLine(model, "first draft")

        rule_run { model.actions.mailLine("second draft") }
        push(model, "ack2")

        await { !model.ui.value.mail.busy }
        assertEquals("second draft", model.ui.value.mail.line)
        assertEquals("Line sent.", model.ui.value.mail.note)
    }

    @Test fun aRejectedUnchangedLineStaysInTheField() {
        val model = createModel()
        compose(model)
        sendLine(model, "only draft")

        push(model, "rej2")

        await { !model.ui.value.mail.busy }
        assertEquals("only draft", model.ui.value.mail.line)
    }

    @Test fun anAckedUnchangedLineClearsTheField() {
        val model = createModel()
        compose(model)
        sendLine(model, "only draft")

        push(model, "ack2")

        await { !model.ui.value.mail.busy }
        assertEquals("", model.ui.value.mail.line)
    }
}
