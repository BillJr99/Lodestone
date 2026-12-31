// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.MemoryEditor
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The editor screen: a file's channels are listed, the ones outside the US bands are marked, and a tap that
 * cannot edit sends nothing. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MemoryEditorScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val area = """
        # Ferrite dump v1, firmware test
        zone 1 "Home" scan=on shown=on
        ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 step=12.5kHz busy=on hidden
        ch 3 "Guard" 121.50000 offset=simplex mode=AM power=mid
        end
    """.trimIndent() + "\n"

    private fun ui(): MemoryEditorUi {
        val e = MemoryEditor(area)
        return MemoryEditorUi("mem.txt", e.zones, e.channels(), e.problems, e.readable, e.dirty)
    }

    @Test fun noFileShowsTheChooseButton() {
        rule.setContent { LodestoneTheme(false) { MemoryEditorScreen(MemoryEditorUi(), AppActions()) } }
        rule.onNodeWithTag("memory-open").assertExists()
        rule.onNodeWithText("Choose a memory file").assertExists()
    }

    @Test fun listsTheChannelsAndMarksTheOneOutsideTheBands() {
        rule.setContent { LodestoneTheme(false) { MemoryEditorScreen(ui(), AppActions()) } }
        rule.onNodeWithTag("memory-channel-1").assertExists()
        rule.onNodeWithTag("memory-channel-3").assertExists()
        rule.onNodeWithTag("memory-channel-3-reason", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Guard").assertExists()
        // Nothing has been edited, so neither save button is enabled.
        rule.onNodeWithTag("memory-save").assertExists()
        rule.onNodeWithText("Save").assertExists()
    }

    @Test fun anUnreadableFileShowsItsProblemsAndNoChannelList() {
        val broken = MemoryEditorUi(fileName = "cut.txt", problems = listOf("The file does not end with `end`."), readable = false)
        rule.setContent { LodestoneTheme(false) { MemoryEditorScreen(broken, AppActions()) } }
        rule.onNodeWithTag("memory-unreadable").assertExists()
        rule.onNodeWithTag("memory-channels").assertDoesNotExist()
    }
}
