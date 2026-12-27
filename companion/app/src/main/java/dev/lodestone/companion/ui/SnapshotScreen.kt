// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * Snapshot and restore (lode-slim-33): saves the settings records (SETTINGS, APRS, RADIO) and every
 * channel record before a firmware update, diffs them after, and writes them back on one tap with a
 * confirm. Nothing here tunes a slot or transmits.
 */
@Composable
fun SnapshotScreen(ui: SnapshotUi, c: ConnectionUi, a: AppActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-snapshot")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to snapshot or restore its settings.", modifier = Modifier.padding(top = 12.dp))
            SnapshotMessage(ui) // what a restore wrote before the connection went is needed most here
            return@Column
        }
        Text("Snapshot and restore", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Save the radio's settings and channels before an update, check what changed after, " +
                "and put the saved records back. Restore checks that the radio can take everything, writes the settings, " +
                "writes every saved channel to its own number, then clears channels added since. The region, the PIN and " +
                "other settings that only change on the radio stay as they are.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (ui.saved) "Snapshot saved (${ui.savedChannels} channels${ui.savedCallsign.ifEmpty { null }?.let { ", $it" } ?: ""})." else "No snapshot saved yet.",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag("snapshot-state"),
                )
                ui.progress?.let { (d, t) ->
                    Text("Working… $d of $t.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("snapshot-progress"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { a.snapshotSave() },
                        enabled = !ui.busy,
                        modifier = Modifier.testTag("snapshot-save"),
                    ) { Text(if (ui.busy) "Working…" else "Save snapshot") }
                    OutlinedButton(
                        onClick = { a.snapshotCheck() },
                        enabled = !ui.busy && ui.saved,
                        modifier = Modifier.testTag("snapshot-check"),
                    ) { Text("Check changes") }
                }
                ui.diff?.let { diff ->
                    Text(
                        if (diff.isClean) "No changes since the snapshot."
                        else buildString {
                            append("Changed since the snapshot: ")
                            val parts = ArrayList<String>()
                            if (diff.settingsChanged) parts += "settings"
                            if (diff.aprsChanged) parts += "APRS"
                            if (diff.radioChanged) parts += "radio state"
                            if (diff.changed.isNotEmpty()) parts += "channels changed ${diff.changed.size}"
                            if (diff.added.isNotEmpty()) parts += "channels added ${diff.added.size}"
                            if (diff.removed.isNotEmpty()) parts += "channels removed ${diff.removed.size}"
                            append(parts.joinToString(", "))
                            append(".")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("snapshot-diff"),
                    )
                }
                if (ui.confirming) {
                    Text(
                        "Restore writes the saved settings and channels over the current ones of ${ui.radioName.ifEmpty { "the radio" }}. " +
                            "Are you sure?",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("snapshot-confirm-text"),
                    )
                    var sameRadio by remember(ui.radioName) { mutableStateOf(false) }
                    if (ui.radioUnknown) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(sameRadio, { sameRadio = it }, enabled = !ui.busy, modifier = Modifier.testTag("snapshot-same-radio"))
                            Text(
                                "The app can not tell which radio this snapshot is of" +
                                    "${ui.savedCallsign.ifEmpty { null }?.let { " (its callsign is $it)" } ?: ""}. Tick to confirm that it is of ${ui.radioName.ifEmpty { "the connected radio" }}.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { a.snapshotConfirm(sameRadio) },
                            enabled = !ui.busy && (sameRadio || !ui.radioUnknown),
                            modifier = Modifier.testTag("snapshot-confirm"),
                        ) { Text("Confirm restore") }
                        OutlinedButton(
                            onClick = { a.snapshotCancel() },
                            enabled = !ui.busy,
                            modifier = Modifier.testTag("snapshot-cancel"),
                        ) { Text("Cancel") }
                    }
                } else {
                    Button(
                        onClick = { a.snapshotRestore() },
                        enabled = !ui.busy && ui.saved,
                        modifier = Modifier.testTag("snapshot-restore"),
                    ) { Text("Restore") }
                }
            }
        }
        SnapshotMessage(ui)
    }
}

@Composable
private fun SnapshotMessage(ui: SnapshotUi) {
    ui.message?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodySmall,
            color = if (ui.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 8.dp).testTag("snapshot-message"),
        )
    }
}
