// Copyright (C) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.data.MemoryChannelEdit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Saving a memory dump: the destination the file was opened from lives with the view model, so an activity
 * recreate cannot lose it, and a dirty editor with no destination says so instead of returning silently. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelMemorySaveTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private val area = """
        # Ferrite dump v1, firmware test
        zone 1 "Home" scan=on shown=on
        ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 step=12.5kHz busy=on hidden
        end
    """.trimIndent() + "\n"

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

    private fun openDirtyEditor(model: AppViewModel) {
        rule_run {
            model.openMemoryEditor("mem.txt", area)
            model.actions.editMemoryChannel(
                1,
                MemoryChannelEdit("Renamed", 14_662_000L, 14_662_000L, false, false, "FM", "off", "off", "high", "", 1),
            )
        }
        await { model.ui.value.memoryEditor.dirty }
    }

    private fun rule_run(block: () -> Unit) {
        activity.scenario.onActivity { block() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(predicate: () -> Boolean) {
        var tries = 0
        while (!predicate() && tries++ < 500) shadowOf(Looper.getMainLooper()).idle()
        assertTrue("condition not reached", predicate())
    }

    @Test fun aDirtyEditorWithNoDestinationReportsItAndKeepsTheEditor() {
        val model = createModel()
        openDirtyEditor(model)
        rule_run { model.actions.saveMemoryEditor() }
        await { model.ui.value.memoryEditor.error }
        assertTrue(model.ui.value.memoryEditor.message!!.contains("Save as"))
        assertTrue("the editor is still open and dirty", model.ui.value.memoryEditor.dirty)
        assertFalse(model.ui.value.memoryEditor.message!!.isEmpty())
    }

    @Test fun theKeptDestinationRunsTheInPlaceSave() {
        val model = createModel()
        openDirtyEditor(model)
        var saved = false
        rule_run {
            model.memoryUri = Uri.parse("content://test/mem.txt")
            model.memorySaverInPlace = { saved = true }
            model.actions.saveMemoryEditor()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the in-place save ran for the kept destination", saved)
    }
}
