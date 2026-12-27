// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.NetEntry
import dev.lodestone.companion.data.NetSession
import dev.lodestone.companion.data.RollCall
import dev.lodestone.companion.data.Traffic
import dev.lodestone.companion.data.countSummary
import dev.lodestone.companion.data.elapsedSummary
import dev.lodestone.companion.data.netFrequency
import dev.lodestone.companion.data.netUtc
import dev.lodestone.companion.data.recentNetStations
import dev.lodestone.companion.data.rollCallOrder
import dev.lodestone.companion.protocol.Station
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.util.Locale

@Composable
fun NetControlScreen(
    activeNet: NetSession?,
    history: List<NetSession>,
    heardStations: List<Station>,
    suggestedFrequencyMhz: Double?,
    suggestedMode: String?,
    a: AppActions,
    shareReport: (NetSession) -> Unit,
    error: String? = null,
) {
    var showStart by remember { mutableStateOf(false) }
    var showClose by remember(activeNet?.id) { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize().testTag("screen-net-control"),
        contentPadding = PaddingValues(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (error != null) item { Banner(error) }
        if (activeNet == null) {
            item { Button(onClick = { showStart = true }) { Text("Start a net") } }
            item { SectionTitle("Closed nets") }
            if (history.isEmpty()) item { Text("No closed nets yet.") }
            items(history, key = { it.id }) { net ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(net.name, style = MaterialTheme.typography.titleMedium)
                        Text("${netFrequency(net.frequencyMhz)} MHz, ${net.mode}")
                        net.closedAtMs?.let { Text("Closed: ${netUtc(it)}") }
                        OutlinedButton(onClick = { shareReport(net) }, modifier = Modifier.testTag("net-share-${net.id}")) { Text("Share") }
                    }
                }
            }
        } else {
            item { NetHeading(activeNet) }
            item { SectionTitle("Check-in") }
            item(key = activeNet.id) { CheckInForm(a) }
            val recent = recentNetStations(heardStations)
            val checkedIn = activeNet.entries.filter { it.checkedOutAtMs == null }.sortedBy { it.checkedInAtMs }
            val enrolled = checkedIn.mapTo(mutableSetOf()) { it.callsign }
            if (recent.isNotEmpty()) item { Text("Heard stations in the last ten minutes") }
            items(recent) { station ->
                val alreadyCheckedIn = station.call.trim().uppercase(Locale.US) in enrolled
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(station.call, Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { a.checkIn(station.call, "", station.lat, station.lon) },
                            enabled = !alreadyCheckedIn,
                        ) { Text(if (alreadyCheckedIn) "Checked in" else "Check in") }
                    }
                }
            }

            item { SectionTitle("Roster") }
            val roster = activeNet.entries.sortedBy { it.checkedInAtMs }
            if (roster.isEmpty()) item { Text("No stations checked in yet.") }
            items(roster) { entry -> RosterEntry(entry, a) }

            val pending = rollCallOrder(activeNet.entries).filter { it.rollCall == RollCall.Pending }
            val (priority, routine) = pending.partition { it.traffic == Traffic.Priority }
            if (pending.isNotEmpty()) item { SectionTitle("Roll call") }
            if (priority.isNotEmpty()) {
                item { Text("Priority stations", style = MaterialTheme.typography.titleSmall) }
                items(priority) { entry -> RollCallEntry(entry, a) }
            }
            if (routine.isNotEmpty()) {
                if (priority.isNotEmpty()) item { Text("Other stations", style = MaterialTheme.typography.titleSmall) }
                items(routine) { entry -> RollCallEntry(entry, a) }
            }
            item { OutlinedButton(onClick = { showClose = true }) { Text("Close net") } }
        }
    }

    if (showStart && activeNet == null) {
        StartNetDialog(
            suggestedFrequencyMhz, suggestedMode,
            onDismiss = { showStart = false },
            onStart = { name, frequency, mode ->
                a.startNet(name, frequency, mode)
                showStart = false
            },
        )
    }
    if (showClose && activeNet != null) {
        AlertDialog(
            onDismissRequest = { showClose = false },
            title = { Text("Close net?") },
            text = { Text("The roster will move to Closed nets, where you can share its report.") },
            confirmButton = {
                Button(onClick = { showClose = false; a.closeNet() }) { Text("Close net") }
            },
            dismissButton = { TextButton(onClick = { showClose = false }) { Text("Cancel") } },
        )
    }
}

internal fun parseNetFrequency(text: String): Double? =
    text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

@Composable
private fun StartNetDialog(
    suggestedFrequencyMhz: Double?,
    suggestedMode: String?,
    onDismiss: () -> Unit,
    onStart: (String, Double, String) -> Unit,
) {
    val defaultName = remember { "Net ${LocalDate.now()}" }
    var name by remember { mutableStateOf(defaultName) }
    var frequency by remember { mutableStateOf(suggestedFrequencyMhz?.let(::netFrequency) ?: "") }
    var mode by remember { mutableStateOf(suggestedMode ?: "FM") }
    var invalidFrequency by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Start a net") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Net name") }, singleLine = true)
                OutlinedTextField(
                    frequency, { frequency = it; invalidFrequency = false },
                    label = { Text("Frequency (MHz)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    isError = invalidFrequency,
                    supportingText = if (invalidFrequency) ({ Text("Enter a frequency above 0.") }) else null,
                )
                OutlinedTextField(mode, { mode = it }, label = { Text("Mode") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(onClick = {
                val mhz = parseNetFrequency(frequency)
                if (mhz == null) {
                    invalidFrequency = true
                } else {
                    onStart(name.trim().ifBlank { defaultName }, mhz, mode.trim().ifBlank { "FM" })
                }
            }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NetHeading(net: NetSession) {
    val static = LocalStaticProgress.current
    var now by remember(net.id, static) {
        mutableLongStateOf(if (static) net.openedAtMs + 5 * 60_000 else System.currentTimeMillis())
    }
    LaunchedEffect(net.id, static) {
        if (!static) {
            while (true) {
                delay(1_000)
                now = System.currentTimeMillis()
            }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(net.name, style = MaterialTheme.typography.titleLarge)
            Text("${netFrequency(net.frequencyMhz)} MHz, ${net.mode}")
            Text("Elapsed: ${elapsedSummary(net.openedAtMs, now)}")
            Text(countSummary(net.entries))
        }
    }
}

private fun Traffic.next() = Traffic.entries[(ordinal + 1) % Traffic.entries.size]

@Composable
private fun CheckInForm(a: AppActions) {
    var call by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var traffic by remember { mutableStateOf<Traffic?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(call, { call = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Callsign") }, singleLine = true)
        OutlinedTextField(note, { note = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Name or note (optional)") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { traffic = traffic?.next() ?: Traffic.Traffic }) {
                Text(traffic?.label ?: "Set traffic (optional)")
            }
            Button(
                onClick = {
                    a.checkIn(call, note, null, null, traffic)
                    call = ""
                    note = ""
                    traffic = null
                },
                enabled = call.isNotBlank(),
            ) { Text("Add") }
        }
    }
}

@Composable
private fun RosterEntry(entry: NetEntry, a: AppActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.callsign, style = MaterialTheme.typography.titleMedium)
            if (entry.nameNote.isNotBlank()) Text(entry.nameNote)
            Text("Checked in: ${netUtc(entry.checkedInAtMs)}")
            Text("Roll call: ${entry.rollCall.label}")
            if (entry.checkedOutAtMs != null) {
                Text("Checked out: ${netUtc(entry.checkedOutAtMs)}")
                Text(entry.traffic.label)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { a.setTraffic(entry.callsign, entry.traffic.next()) }) { Text(entry.traffic.label) }
                    OutlinedButton(onClick = { a.checkOut(entry.callsign) }) { Text("Check out") }
                }
            }
        }
    }
}

@Composable
private fun RollCallEntry(entry: NetEntry, a: AppActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.callsign, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { a.answerRollCall(entry.callsign, true) }) { Text("Answered") }
                OutlinedButton(onClick = { a.answerRollCall(entry.callsign, false) }) { Text("No answer") }
            }
        }
    }
}
