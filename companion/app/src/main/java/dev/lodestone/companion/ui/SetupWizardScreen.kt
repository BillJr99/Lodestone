// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.SettingsWizard
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * The setup wizard (the radio wizard's callsign and region steps, SETUP-2 and SETUP-3): shows the
 * callsign to edit and the region to confirm, then writes the callsign over Link. The region
 * itself can only be changed on the radio (menu 0 9 4): the radio refuses a region change over
 * the link (LINK-5), so the wizard sends the region back unchanged and says where to change it.
 * Nothing here tunes a slot or transmits.
 */
@Composable
fun SetupWizardScreen(ui: SetupWizardUi, c: ConnectionUi, a: AppActions) {
    LaunchedEffect(c.stage, c.mode, c.device?.id) {
        if (c.stage == Stage.Ready && c.mode == LinkMode.Link) a.loadSetupWizard()
    }
    // Save needs values read from the radio that is connected now; anything else stays read-only.
    val loadedNow = ui.loadedDeviceId != null && ui.loadedDeviceId == c.device?.id
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-setup-wizard")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Text(
                "Connect to a radio (More, Connect) to run the setup wizard.",
                modifier = Modifier.padding(top = 12.dp).testTag("setup-needs-radio"),
            )
            return@Column
        }
        Text("Setup wizard", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "The radio's first-boot steps: a callsign and a region. " +
                "The callsign is written to the radio; the region is confirmed here and changed on the radio.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        if (ui.loading || ui.loadedDeviceId == null) {
            if (ui.loading) Text("Reading the radio's settings…", modifier = Modifier.padding(top = 8.dp))
            if (ui.error) {
                ui.message?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp).testTag("setup-message"),
                    )
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.End) {
                    Button(onClick = { a.loadSetupWizard() }, modifier = Modifier.testTag("setup-try-again")) {
                        Text("Try again")
                    }
                }
            }
            return@Column
        }
        var callsign by remember(ui.callsign, ui.loadedDeviceId) { mutableStateOf(ui.callsign) }
        OutlinedTextField(
            value = callsign,
            onValueChange = { callsign = it.uppercase().take(SettingsWizard.CALLSIGN_LEN) },
            label = { Text("Callsign") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("setup-callsign"),
        )
        Text(
            "Region: ${ui.regionName} (set on the radio, menu 0 9 4)",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 12.dp).testTag("setup-region"),
        )
        LazyColumn(Modifier.weight(1f, fill = false).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(SettingsWizard.REGION_NAMES) {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (it == ui.regionName) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = { a.saveSetupWizard(callsign) },
                enabled = !ui.saving && loadedNow,
                modifier = Modifier.testTag("setup-save"),
            ) { Text(if (ui.saving) "Saving…" else "Save callsign") }
        }
        ui.message?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (ui.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 16.dp).testTag("setup-message"),
            )
        }
        if (ui.error) {
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.End) {
                Button(onClick = { a.loadSetupWizard() }, modifier = Modifier.testTag("setup-try-again")) {
                    Text("Try again")
                }
            }
        }
    }
}
