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
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.SettingsSnapshot
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Snapshot and restore through the real view model and the mock radio: which radio, and whose snapshot. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SnapshotViewModelTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private fun file(): java.io.File {
        lateinit var f: java.io.File
        activity.scenario.onActivity { f = java.io.File(it.application.filesDir, "settings_snapshot.bin") }
        return f
    }

    private fun createModel(): AppViewModel {
        lateinit var model: AppViewModel
        activity.scenario.onActivity { owner ->
            AppPrefs(owner.application).dailyCheck = false
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(owner.application) as T
            }
            model = ViewModelProvider(owner, factory)[AppViewModel::class.java]
        }
        return model
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun connect(model: AppViewModel, id: String = "00:00:00:00:00:01") {
        model.actions.connect(Device(id, "mock", -58), LinkMode.Link)
        idle()
        assertEquals(Stage.Ready, model.ui.value.connection.stage)
    }

    private fun wrote(model: AppViewModel) = model.mockTransport.radio.requests.any { it == Msg.BEGIN || it == Msg.WRITE }

    /** L2: the demo's snapshot lives in memory; a real radio's, taken before an update, stays in its file. */
    @Test fun aDemoSnapshotNeverReplacesARealOne() {
        val real = SettingsSnapshot.encode(SettingsSnapshot(ByteArray(439), ByteArray(130), ByteArray(14), emptyMap(), uid = "00112233445566778899aabb"))
        file().writeBytes(real)
        val model = createModel()
        assertTrue(model.ui.value.snapshot.saved)
        model.actions.setDemo(true)
        idle()
        assertFalse("the demo has none of its own yet", model.ui.value.snapshot.saved)
        connect(model)
        model.actions.snapshotSave()
        idle()
        assertTrue(model.ui.value.snapshot.message, model.ui.value.snapshot.saved)
        assertTrue(model.ui.value.snapshot.savedChannels > 0)
        assertArrayEquals(real, file().readBytes())
        model.actions.setDemo(false)
        idle()
        assertEquals("the real one is back", 0, model.ui.value.snapshot.savedChannels)
        assertTrue(model.ui.value.snapshot.saved)
    }

    @Test fun restoreGoesThroughAndReports() {
        val model = createModel()
        model.actions.setDemo(true)
        connect(model)
        model.actions.snapshotSave()
        idle()
        model.mockTransport.radio.settingsStore.getValue(1)[79] = 5
        model.actions.snapshotRestore()
        idle()
        assertEquals("walkie-talkie, N0CALL-7", model.ui.value.snapshot.radioName)
        assertFalse(model.ui.value.snapshot.radioUnknown)
        model.actions.snapshotConfirm()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30))
        assertFalse(model.ui.value.snapshot.message, model.ui.value.snapshot.error)
        assertEquals(0, model.mockTransport.radio.settingsStore.getValue(1)[79].toInt())
    }

    /** M1: a confirm asked for on one connection does not carry over to the next radio. */
    @Test fun aPendingConfirmEndsWhenTheConnectionChanges() {
        val model = createModel()
        model.actions.setDemo(true)
        connect(model)
        model.actions.snapshotSave()
        idle()
        model.actions.snapshotRestore()
        idle()
        assertTrue(model.ui.value.snapshot.confirming)
        connect(model, "00:00:00:00:00:02")
        assertFalse(model.ui.value.snapshot.confirming)
        assertTrue(model.ui.value.snapshot.message.orEmpty().contains("connection changed"))
        model.actions.snapshotConfirm()
        idle()
        assertTrue(model.ui.value.snapshot.error)
        assertFalse(wrote(model))
    }

    private fun pass(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(seconds))

    private fun demo(): AppViewModel = createModel().also { it.actions.setDemo(true); connect(it) }

    /** H1: every snapshot action ends, with a message, when the radio stops answering; none stays busy. */
    @Test fun aSilentRadioNeverLeavesSnapshotBusy() {
        val model = demo()
        val actions = model.actions
        val radio = model.mockTransport.radio
        fun ended(what: String, expect: String) {
            pass(60)
            val u = model.ui.value.snapshot
            assertFalse("$what is still busy", u.busy)
            assertTrue(what, u.error)
            assertTrue("$what: ${u.message}", u.message.orEmpty().contains(expect))
            assertEquals(what, null, u.progress)
        }
        radio.mode = LinkMode.Kiss
        actions.snapshotSave()
        ended("save", "nothing was saved")
        radio.mode = LinkMode.Link
        actions.snapshotSave()
        pass(60)
        assertTrue(model.ui.value.snapshot.saved)
        radio.mode = LinkMode.Kiss
        actions.snapshotCheck()
        ended("check", "could not be read")
        radio.mode = LinkMode.Link
        actions.snapshotRestore()
        radio.mode = LinkMode.Kiss
        actions.snapshotConfirm()
        ended("restore", "The radio did not answer.")
        radio.mode = LinkMode.Link
        actions.snapshotRestore()
        actions.snapshotConfirm()
        pass(60)
        assertFalse("and the same restore works once it answers: ${model.ui.value.snapshot.message}", model.ui.value.snapshot.error)
    }

    @Test fun aDisconnectWhileAnAnswerIsAwaitedEndsTheRestore() {
        val model = demo()
        model.actions.snapshotSave()
        idle()
        model.actions.snapshotRestore()
        model.mockTransport.radio.mode = LinkMode.Kiss
        model.actions.snapshotConfirm()
        idle()
        assertTrue(model.ui.value.snapshot.busy)
        model.actions.disconnect()
        idle()
        assertFalse(model.ui.value.snapshot.busy)
        assertTrue(model.ui.value.snapshot.message, model.ui.value.snapshot.message.orEmpty().contains("The radio connection changed."))
    }

    /**
     * The check inside the confirm itself: here the new connection is there before the screen's own watch, which would
     * clear the question, has had a turn. Nothing may be sent, not even the reads a restore starts with.
     */
    @Test fun aConfirmRightAfterTheConnectionChangedStartsNothing() {
        val model = demo()
        model.actions.snapshotSave()
        idle()
        model.actions.snapshotRestore()
        idle()
        assertTrue(model.ui.value.snapshot.confirming)
        model.actions.connect(Device("00:00:00:00:00:02", "mock", -58), LinkMode.Link)
        val asked = model.mockTransport.radio.requests.size
        model.actions.snapshotConfirm(sameRadio = true)
        val field = AppViewModel::class.java.getDeclaredField("snapshotUi").apply { isAccessible = true }
        val now = (field.get(model) as kotlinx.coroutines.flow.StateFlow<*>).value as SnapshotUi
        assertFalse("a restore started", now.busy)
        assertFalse(now.confirming)
        assertEquals("The connection changed, so the restore was not started.", now.message)
        assertEquals(asked, model.mockTransport.radio.requests.size)
        pass(60)
        assertFalse(wrote(model))
    }

    /**
     * Sweep item 4: the save used to report success whatever happened, because the write was wrapped in a runCatching
     * whose result nobody read. Here the session is not the demo one and a directory sits where the snapshot file goes,
     * so every write of it fails and the card must say the snapshot was not saved.
     */
    @Test fun aFailedSnapshotWriteIsNotReportedAsSaved() {
        val model = createModel()
        model.actions.setDemo(true)
        connect(model)
        demoOf(sessionOf(model), false)
        val target = file()
        target.delete()
        assertTrue("the snapshot path must be a directory", target.mkdirs())
        model.actions.snapshotSave()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30))
        val u = model.ui.value.snapshot
        assertFalse("the card says it saved", u.message.orEmpty().startsWith("Saved the settings"))
        assertTrue("the failure is not reported: ${u.message}", u.error)
        assertTrue(u.message.orEmpty().contains("could not be saved"))
        target.delete()
    }

    /** The session the model uses now (the demo one in these tests). */
    private fun sessionOf(model: AppViewModel): dev.lodestone.companion.session.RadioSession {
        val field = AppViewModel::class.java.getDeclaredField("session").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(model) as kotlinx.coroutines.flow.MutableStateFlow<dev.lodestone.companion.session.RadioSession?>).value!!
    }

    private fun demoOf(session: dev.lodestone.companion.session.RadioSession, on: Boolean) {
        val field = dev.lodestone.companion.session.RadioSession::class.java.getDeclaredField("demo").apply { isAccessible = true }
        field.setBoolean(session, on)
    }


    /** L4: the card shows the snapshot of the radio in use, also after a switch while something was running. */
    @Test fun aSwitchDuringASaveShowsTheOtherSnapshotAfterIt() {
        file().writeBytes(SettingsSnapshot.encode(SettingsSnapshot(ByteArray(439), ByteArray(130), ByteArray(14), emptyMap(), uid = "00112233445566778899aabb")))
        val model = demo()
        model.actions.snapshotSave()
        idle()
        assertTrue(model.ui.value.snapshot.savedChannels > 0)
        model.mockTransport.radio.mode = LinkMode.Kiss
        model.actions.snapshotSave()
        idle()
        assertTrue(model.ui.value.snapshot.busy)
        model.actions.setDemo(false)
        pass(60)
        assertFalse(model.ui.value.snapshot.busy)
        assertTrue(model.ui.value.snapshot.saved)
        assertEquals("the real radio's snapshot has no channels", 0, model.ui.value.snapshot.savedChannels)
    }
}
