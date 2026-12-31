// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.MemoryFileChannel
import dev.lodestone.companion.data.MemoryChannelEdit
import dev.lodestone.companion.data.MemoryFileRules

/**
 * The memory-file editor (Channels, Edit a memory file): open a Lodestone dump from the phone's storage,
 * edit one channel at a time, and write it back to a new file or over the one that was opened. An entry
 * outside the US amateur bands is listed, kept and marked not editable. Nothing here opens a port or writes
 * to a radio.
 */
@Composable
fun MemoryEditorScreen(ui: MemoryEditorUi, a: AppActions) {
    var editing by remember { mutableStateOf<MemoryFileChannel?>(null) }
    Column(Modifier.fillMaxSize().testTag("screen-memory-editor")) {
        Text("Memory file editor", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        if (ui.fileName == null) {
            Text(
                "Open a Lodestone memory dump to edit its channels on the phone. The file is never changed " +
                    "until you save, and an entry outside the US amateur bands is kept and left alone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
            Button(onClick = a::pickMemoryFile, modifier = Modifier.testTag("memory-open")) { Text("Choose a memory file") }
        } else {
            Text(ui.fileName, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
            if (!ui.readable) {
                Banner(
                    "This file could not be read whole, so nothing is changed. Fix it in a text editor and open it again.",
                    modifier = Modifier.padding(top = 8.dp).testTag("memory-unreadable"),
                )
                ui.problems.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            } else {
                Text(
                    "${ui.channels.size} channels in ${ui.zones.size} zones. Tap a channel to edit it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
                LazyColumn(Modifier.weight(1f).testTag("memory-channels"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ui.channels, key = { it.number }) { ch ->
                        Card(
                            Modifier.fillMaxWidth().testTag("memory-channel-${ch.number}")
                                .clickable(enabled = ch.editable) { editing = ch },
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Row {
                                    Text("${ch.number}", fontFamily = Mono, modifier = Modifier.padding(end = 8.dp))
                                    Text(ch.name.ifBlank { "(no name)" }, style = MaterialTheme.typography.titleSmall)
                                }
                                Text(
                                    "${MemoryFileRules.mhz5(ch.rx10Hz)} MHz · ${ch.mode}" +
                                        (ch.zone?.let { " · zone $it" } ?: "") +
                                        if (ch.skip.isEmpty()) "" else " · ${ch.skip}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (!ch.editable) {
                                    Text(
                                        ch.reason ?: "Not editable.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.testTag("memory-channel-${ch.number}-reason"),
                                    )
                                }
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = a::saveMemoryEditorAs, enabled = ui.dirty && ui.readable, modifier = Modifier.testTag("memory-save-as")) { Text("Save as") }
                    Button(onClick = a::saveMemoryEditor, enabled = ui.dirty && ui.readable, modifier = Modifier.testTag("memory-save")) { Text("Save") }
                    TextButton(onClick = a::closeMemoryEditor, modifier = Modifier.testTag("memory-close")) { Text("Close") }
                }
            }
        }
        ui.message?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (ui.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 8.dp).testTag("memory-message"),
            )
        }
    }
    editing?.let { ch ->
        EditMemoryChannelDialog(
            channel = ch,
            zones = ui.zones,
            onDismiss = { editing = null },
            onSave = { edit ->
                a.editMemoryChannel(ch.number, edit)
                editing = null
            },
        )
    }
}

@Composable
private fun EditMemoryChannelDialog(
    channel: MemoryFileChannel,
    zones: List<String>,
    onDismiss: () -> Unit,
    onSave: (MemoryChannelEdit) -> Unit,
) {
    var name by remember(channel.number) { mutableStateOf(channel.name) }
    var rx by remember(channel.number) { mutableStateOf(MemoryFileRules.mhz5(channel.rx10Hz)) }
    var duplex by remember(channel.number) {
        mutableStateOf(
            when {
                channel.rxOnly -> "rxonly"
                channel.split -> "split"
                channel.tx10Hz > channel.rx10Hz -> "plus"
                channel.tx10Hz < channel.rx10Hz -> "minus"
                else -> "simplex"
            },
        )
    }
    var value by remember(channel.number) {
        mutableStateOf(
            when {
                channel.split -> MemoryFileRules.mhz5(channel.tx10Hz)
                channel.tx10Hz > channel.rx10Hz -> MemoryFileRules.mhz5(channel.tx10Hz - channel.rx10Hz)
                channel.tx10Hz < channel.rx10Hz -> MemoryFileRules.mhz5(channel.rx10Hz - channel.tx10Hz)
                else -> ""
            },
        )
    }
    var mode by remember(channel.number) { mutableStateOf(channel.mode) }
    var txTone by remember(channel.number) { mutableStateOf(channel.txTone) }
    var rxTone by remember(channel.number) { mutableStateOf(channel.rxTone) }
    var power by remember(channel.number) { mutableStateOf(channel.power) }
    var skip by remember(channel.number) { mutableStateOf(channel.skip) }
    var zone by remember(channel.number) { mutableStateOf(channel.zone) }
    var problem by remember(channel.number) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit channel ${channel.number}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(rx, { rx = it }, label = { Text("Receive MHz") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Transmit", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("simplex" to "Simplex", "plus" to "+", "minus" to "-", "split" to "Split", "rxonly" to "RX only").forEach { (key, label) ->
                        FilterChip(duplex == key, { duplex = key }, label = { Text(label) })
                    }
                }
                if (duplex == "plus" || duplex == "minus" || duplex == "split") {
                    OutlinedTextField(
                        value, { value = it },
                        label = { Text(if (duplex == "split") "Transmit MHz" else "Offset MHz") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text("Mode", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryFileRules.MODES.forEach { m -> FilterChip(mode == m, { mode = m }, label = { Text(m) }) }
                }
                OutlinedTextField(txTone, { txTone = it }, label = { Text("Transmit tone (off, 100.0, D023N)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(rxTone, { rxTone = it }, label = { Text("Receive tone (off, 100.0, D023N)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Power", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryFileRules.POWERS.forEach { p -> FilterChip(power == p, { power = p }, label = { Text(p) }) }
                }
                Text("Skip", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("" to "None", "skip" to "Skip", "priority" to "Priority").forEach { (key, label) ->
                        FilterChip(skip == key, { skip = key }, label = { Text(label) })
                    }
                }
                Text("Zone", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(zone == null, { zone = null }, label = { Text("None") })
                    zones.forEachIndexed { i, z -> FilterChip(zone == i + 1, { zone = i + 1 }, label = { Text("${i + 1}. $z") }) }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val rxHz = MemoryFileRules.freq10(rx)
                val valueHz = if (value.isBlank()) 0L else MemoryFileRules.freq10(value)
                if (rxHz == null) {
                    problem = "Receive must be a frequency in MHz, exact to 10 Hz."
                    return@TextButton
                }
                if (duplex in setOf("plus", "minus", "split")) {
                    if (value.isBlank()) {
                        problem = "Give the ${if (duplex == "split") "transmit frequency" else "offset"} in MHz."
                        return@TextButton
                    }
                    if (valueHz == null) {
                        problem = "The ${if (duplex == "split") "transmit frequency" else "offset"} must be a frequency in MHz, exact to 10 Hz."
                        return@TextButton
                    }
                }
                val txHz = when (duplex) {
                    "plus" -> rxHz + (valueHz ?: 0L)
                    "minus" -> rxHz - (valueHz ?: 0L)
                    "split" -> valueHz ?: rxHz
                    else -> rxHz
                }
                problem = null
                onSave(
                    MemoryChannelEdit(
                        name = name, rx10Hz = rxHz ?: 0L, tx10Hz = txHz, split = duplex == "split",
                        rxOnly = duplex == "rxonly", mode = mode, txTone = txTone, rxTone = rxTone,
                        power = power, skip = skip, zone = zone,
                    ),
                )
            }, modifier = Modifier.testTag("memory-edit-save")) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
