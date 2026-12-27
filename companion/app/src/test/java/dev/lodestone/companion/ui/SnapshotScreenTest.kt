// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.SnapshotDiff
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * lode-slim-33 fix round: the snapshot screen asks for confirm before it
 * restores, needs a saved snapshot first, and shows what changed.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SnapshotScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun ready() = ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link)

    @Test fun restoreAsksForConfirmBeforeCallingRestore() {
        var ui by mutableStateOf(SnapshotUi(saved = true))
        val calls = mutableListOf<String>()
        val actions = object : AppActions() {
            override fun snapshotRestore() { calls += "restore"; ui = ui.copy(confirming = true) }
            override fun snapshotConfirm(sameRadio: Boolean) { calls += "confirm" }
            override fun snapshotCancel() { calls += "cancel"; ui = ui.copy(confirming = false) }
        }
        rule.setContent { LodestoneTheme(false) { SnapshotScreen(ui, ready(), actions) } }
        rule.onNodeWithTag("snapshot-restore").performClick()
        assertEquals(listOf("restore"), calls)
        rule.onNodeWithTag("snapshot-confirm-text").assertIsDisplayed()
        rule.onNodeWithTag("snapshot-confirm").performClick()
        assertEquals(listOf("restore", "confirm"), calls)
    }

    @Test fun cancelDismissesTheConfirm() {
        var ui by mutableStateOf(SnapshotUi(saved = true))
        val actions = object : AppActions() {
            override fun snapshotRestore() { ui = ui.copy(confirming = true) }
            override fun snapshotCancel() { ui = ui.copy(confirming = false) }
        }
        rule.setContent { LodestoneTheme(false) { SnapshotScreen(ui, ready(), actions) } }
        rule.onNodeWithTag("snapshot-restore").performClick()
        rule.onNodeWithTag("snapshot-confirm-text").assertIsDisplayed()
        rule.onNodeWithTag("snapshot-cancel").performClick()
        rule.onAllNodesWithTag("snapshot-confirm-text").assertCountEquals(0)
    }

    @Test fun restoreNeedsASavedSnapshotFirst() {
        val calls = mutableListOf<String>()
        val actions = object : AppActions() {
            override fun snapshotSave() { calls += "save" }
            override fun snapshotRestore() { calls += "restore" }
        }
        rule.setContent { LodestoneTheme(false) { SnapshotScreen(SnapshotUi(), ready(), actions) } }
        rule.onNodeWithTag("snapshot-restore").assertIsNotEnabled()
        rule.onNodeWithTag("snapshot-save").performClick()
        assertEquals(listOf("save"), calls)
    }

    @Test fun diffSummaryListsWhatChanged() {
        val diff = SnapshotDiff(
            settingsChanged = true, aprsChanged = false, radioChanged = false,
            added = listOf(3), removed = emptyList(), changed = emptyList(),
        )
        rule.setContent { LodestoneTheme(false) { SnapshotScreen(SnapshotUi(saved = true, diff = diff), ready(), AppActions()) } }
        rule.onNodeWithTag("snapshot-diff").assertIsDisplayed()
        rule.onNodeWithText("snapshot: settings", substring = true).assertExists()
        rule.onNodeWithText("channels added 1", substring = true).assertExists()
    }

    @Test fun aDisconnectedRadioShowsTheConnectBanner() {
        rule.setContent {
            LodestoneTheme(false) {
                SnapshotScreen(SnapshotUi(), ConnectionUi(stage = Stage.Idle), AppActions())
            }
        }
        rule.onNodeWithTag("screen-snapshot").assertExists()
        rule.onNodeWithText("Connect to a radio", substring = true).assertExists()
    }

    /** M1: with no ID to compare, Confirm waits for the person's word for this radio, by name. */
    @Test fun anUnknownRadioNeedsItsOwnConfirmation() {
        val calls = mutableListOf<Boolean>()
        val actions = object : AppActions() { override fun snapshotConfirm(sameRadio: Boolean) { calls += sameRadio } }
        val ui = SnapshotUi(saved = true, savedCallsign = "N0CALL", confirming = true, radioName = "RT-950", radioUnknown = true)
        rule.setContent { LodestoneTheme(false) { SnapshotScreen(ui, ready(), actions) } }
        rule.onNodeWithTag("snapshot-confirm").assertIsNotEnabled()
        rule.onNodeWithText("its callsign is N0CALL", substring = true).assertExists()
        rule.onNodeWithText("Tick to confirm that it is of RT-950.", substring = true).assertExists()
        rule.onNodeWithTag("snapshot-same-radio").performClick()
        rule.onNodeWithTag("snapshot-confirm").performClick()
        assertEquals(listOf(true), calls)
    }

    /** What a restore did before the link dropped stays on the screen. */
    @Test fun theLastMessageShowsWithoutAConnection() {
        rule.setContent {
            LodestoneTheme(false) {
                SnapshotScreen(SnapshotUi(message = "Written: the settings record.", error = true), ConnectionUi(stage = Stage.Idle), AppActions())
            }
        }
        rule.onNodeWithTag("snapshot-message").assertIsDisplayed()
    }
}
