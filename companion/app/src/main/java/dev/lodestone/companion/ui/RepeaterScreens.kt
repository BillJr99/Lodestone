// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.NearbySourceKind
import dev.lodestone.companion.protocol.Geo
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun RepeatersScreen(u: RepeaterUi, a: AppActions, onImport: () -> Unit) {
    Column(Modifier.fillMaxSize().testTag("screen-repeaters")) {
        Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                KeyValue("On this phone", "${u.total} repeaters")
                KeyValue("With a position", "${u.withPosition}")
                KeyValue("Chosen for the radio", if (u.subset == null) "needs the radio's position" else "${u.subset.chosen.size} (${u.subset.bytes} of ${u.subset.budget} bytes)")
            }
        }
        if (u.total == 0) {
            Text("No repeaters yet.", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 20.dp).testTag("repeaters-empty"))
            Text("Import a CHIRP CSV file (RepeaterBook can export one). The phone keeps the whole list; the radio only ever gets the few nearest to it.", Modifier.padding(top = 4.dp))
            Button(onClick = onImport, modifier = Modifier.padding(top = 12.dp)) { Text("Import a CHIRP CSV") }
            u.nearby?.let { nearby ->
                LazyColumn(Modifier.weight(1f)) {
                    item { NearbyRepeaters(nearby, a) }
                }
            }
            return@Column
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onImport) { Text("Import more") }
            OutlinedButton(onClick = a::clearRepeaters) { Text("Remove all") }
        }
        SectionTitle("Subset for the radio")
        var radius by remember(u.params.radiusKm) { mutableStateOf(u.params.radiusKm.toFloat()) }
        var count by remember(u.params.maxCount) { mutableStateOf(u.params.maxCount.toFloat()) }
        var budget by remember(u.params.byteBudget) { mutableStateOf(u.params.byteBudget.toFloat()) }
        Text("Radius ${radius.roundToInt()} km", style = MaterialTheme.typography.bodyMedium)
        Slider(radius, { radius = it }, valueRange = 5f..300f, onValueChangeFinished = { a.setSubsetParams(u.params.copy(radiusKm = radius.toDouble())) })
        Text("At most ${count.roundToInt()} repeaters", style = MaterialTheme.typography.bodyMedium)
        Slider(count, { count = it }, valueRange = 1f..64f, onValueChangeFinished = { a.setSubsetParams(u.params.copy(maxCount = count.roundToInt())) })
        Text("Radio budget ${budget.roundToInt()} bytes", style = MaterialTheme.typography.bodyMedium)
        Slider(budget, { budget = it }, valueRange = 128f..4096f, onValueChangeFinished = { a.setSubsetParams(u.params.copy(byteBudget = budget.roundToInt())) })
        val sub = u.subset
        if (sub != null) {
            Banner("${sub.chosen.size} repeaters chosen, the nearest first (${sub.inRadius} in range). " + when (sub.limit) {
                "count" -> "Stopped at the count limit."; "bytes" -> "Stopped at the byte budget."; "none" -> "None within the radius: widen it."; else -> "All in range are included."
            } + if (sub.withoutPosition > 0) " Repeaters with no position (${sub.withoutPosition}) are never chosen." else "" +
                if (sub.rxOnly > 0) " Receive-only repeaters (${sub.rxOnly}) are never chosen." else "", modifier = Modifier.padding(top = 4.dp).testTag("subset-summary"))
        } else Banner("The subset is chosen from the radio's GPS position. Connect to a radio with a fix (or a fixed position) to see it.", modifier = Modifier.padding(top = 4.dp))
        Button(onClick = a::sendSubset, enabled = u.canSend && sub != null && sub.chosen.isNotEmpty(), modifier = Modifier.padding(top = 8.dp).testTag("send-subset")) { Text("Send subset to the radio") }
        if (!u.canSend) Text("Sending is off in this build: the radio's channel record format is not wired in yet. Demo mode shows the flow.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        u.sendStatus?.let { Banner(it, modifier = Modifier.padding(top = 8.dp)) }
        if (u.nearby == null) SectionTitle("All repeaters")
        LazyColumn(Modifier.weight(1f)) {
            u.nearby?.let { nearby ->
                item { NearbyRepeaters(nearby, a) }
                item { SectionTitle("All repeaters") }
            }
            items(u.rows) { r ->
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp), colors = CardDefaults.cardColors(containerColor = if (r.inSubset) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.repeater.name, style = MaterialTheme.typography.titleSmall)
                            val t = r.repeater
                            val mode = when {
                                t.rxOnly -> "RX only  "
                                t.duplex.isNotEmpty() && t.duplex != "split" -> "${t.duplex}${"%.1f".format(t.offsetMhz)}  "
                                else -> ""
                            }
                            Text("%.4f MHz  %s%s%s".format(t.rxMhz, mode, t.toneMode.takeIf { it.isNotEmpty() }?.let { m -> "$m ${t.toneHz ?: ""}" } ?: "", if (t.city.isNotBlank()) "  ${t.city}" else ""),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            if (r.distanceKm != null && r.bearingDeg != null) { Text("%.1f km".format(r.distanceKm), fontWeight = FontWeight.Medium); Text("${r.bearingDeg.roundToInt()}° ${Geo.compass(r.bearingDeg)}", style = MaterialTheme.typography.bodySmall) }
                            else Text(if (r.repeater.hasPosition) "-" else "no position", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (r.inSubset) Text("on radio", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyRepeaters(nearby: NearbyUi, actions: AppActions) {
    SectionTitle("Nearby Repeaters")
    TextButton(onClick = actions::findNearby, enabled = !nearby.locating && !nearby.working) {
        Text(if (nearby.locating) "Finding repeaters…" else "Find nearby repeaters")
    }
    if (nearby.hasCsv) TextButton(onClick = actions::nearbyPreview, enabled = !nearby.locating && !nearby.working) {
        Text("Preview imported CSV")
    }
    nearby.message?.let { Banner(it) }
    nearby.report?.let { report ->
        fun channels(indices: List<Int>) = indices.joinToString { (it + 1).toString() }
        report.reason?.let { Banner(it, bad = true) }
        if (report.verified.isNotEmpty()) Text("Verified on the radio: ${channels(report.verified)}")
        if (report.unchanged.isNotEmpty()) Text("Untouched by this update: ${channels(report.unchanged)}")
        if (report.unreadable.isNotEmpty()) Text("Write result unverified: ${channels(report.unreadable)}")
        if (report.reason != null) Text("Make a fresh preview to retry.")
    }
    val result = nearby.preview ?: return
    Text(when (result.source) {
        NearbySourceKind.Csv -> "Source: imported CSV."
        NearbySourceKind.HearHam -> "Source: HearHam Live by Great Maps LLC. Used with free application-use permission."
    })
    if (result.candidates.isEmpty()) Text("No eligible listings within 50 km.")
    for ((index, candidate) in result.candidates.withIndex()) {
        val c = candidate.channel
        fun frequency(hz: Long) = String.format(Locale.US, "%.5f MHz", hz / 1_000_000.0)
        fun tone(tenths: Int) = if (tenths == 0) "none" else String.format(Locale.US, "%.1f Hz", tenths / 10.0)
        Text(candidate.name, style = MaterialTheme.typography.titleSmall)
        if (candidate.accessUnverified) {
            Text("Access unverified")
            if (nearby.canPrepare) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = index in nearby.confirmedAccess,
                    onCheckedChange = { actions.confirmNearbyAccess(index, it) },
                    enabled = !nearby.working,
                )
                Text("I verified this repeater is open")
            }
        }
        Text(String.format(Locale.US, "%.1f km · %s · as of %s", candidate.distanceKm, c.mode.label, candidate.asOf))
        Text("RX ${frequency(c.rxHz)}, tone ${tone(c.rxToneTenths)}")
        Text("TX ${frequency(c.txHz)}, tone ${tone(c.txToneTenths)}")
    }
    for ((reason, count) in result.exclusions) Text("${reason.label}: $count")
    if (nearby.canPrepare && result.candidates.isNotEmpty() && nearby.changes.isEmpty()) {
        Button(onClick = actions::prepareNearbyUpdate, enabled = !nearby.working) { Text("Prepare radio update") }
    }
    if (nearby.changes.isNotEmpty()) {
        Text("Proposed Nearby bank")
        for (change in nearby.changes) {
            val old = change.previous
            val new = change.replacement
            val number = change.index + 1
            when {
                new == null && old == null -> Text("Channel $number: empty")
                new == null -> Text("Channel $number: ${old?.name} (previous update, unchanged)")
                new == old -> Text("Channel $number: ${new.name} (unchanged)")
                else -> {
                    val rx = String.format(Locale.US, "%.5f MHz", new.rx10Hz / 100_000.0)
                    val tx = String.format(Locale.US, "%.5f MHz", new.tx10Hz / 100_000.0)
                    Text("Channel $number: ${old?.name ?: "empty"} → ${new.name}")
                    Text("$rx RX, $tx TX · transmit-capable")
                }
            }
        }
        if (nearby.changes.any { it.replacement != null && it.replacement != it.previous }) {
            Button(onClick = actions::applyNearbyPreview, enabled = !nearby.working) { Text("Apply to this radio") }
        } else Text("This radio already has these Nearby entries.")
    }
    if (nearby.working) Text("Working with the radio…")
    TextButton(onClick = actions::cancelNearbyPreview, enabled = !nearby.working) { Text("Discard preview") }
}

@Composable
fun ImportScreen(u: RepeaterUi, a: AppActions) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-import")) {
        Text("Import repeaters from a CHIRP CSV file: a CHIRP export, or RepeaterBook's CSV download. Files stay on this phone.", Modifier.padding(top = 12.dp))
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = a::pickCsv, modifier = Modifier.testTag("pick-csv")) { Text("Choose a CSV file") }
            OutlinedButton(onClick = a::importCsvSample, modifier = Modifier.testTag("load-sample")) { Text("Load a sample") }
        }
        when (val s = u.import) {
            ImportStatus.Idle -> {
                SectionTitle("What is read")
                Text("Name, Frequency, Duplex, Offset, Tone, rToneFreq, Mode and Comment (CHIRP's columns). Latitude, Longitude and Nearest City are used when the file has them; CHIRP's own export does not, and a repeater with no position is kept but never chosen by distance.", style = MaterialTheme.typography.bodyMedium)
            }
            is ImportStatus.Parsed -> {
                SectionTitle("Result")
                KeyValue("File", s.fileName); KeyValue("Repeaters read", "${s.repeaters}"); KeyValue("New on this phone", "${s.added}")
                KeyValue("With a position", "${s.withPosition}"); KeyValue("Skipped rows", "${s.skipped}")
                if (s.withPosition < s.repeaters) Banner("${s.repeaters - s.withPosition} repeaters have no latitude and longitude, so they are kept but never chosen for the radio. RepeaterBook's own CSV export includes positions.", modifier = Modifier.padding(top = 8.dp))
                s.warnings.take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp)) }
            }
            is ImportStatus.Error -> Banner(s.message, bad = true, modifier = Modifier.padding(top = 12.dp).testTag("import-error"))
        }
        Spacer(Modifier.height(16.dp))
    }
}
