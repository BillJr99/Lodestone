// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.protocol.SlotState
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * The radio's read-only pages over Link: the event log (LOG_READ), receive diagnostics and the status page
 * (STATE), About (HELLO and INFO) and the remote key map (INFO's Remote keys flag). Every screen is a view of
 * records the radio already sends; none of them writes.
 */

/** The event log, newest first, as LOG_READ gives it. The records are read only when this screen is opened. */
@Composable
fun EventLogScreen(u: AppUiState, a: AppActions) {
    var records by remember { mutableStateOf<List<LogRecord>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    val connected = u.connection.stage == Stage.Ready && u.connection.mode == LinkMode.Link

    fun load() {
        error = null
        a.readLog { result ->
            result.onSuccess {
                records = it
                loaded = true
            }.onFailure {
                error = it.message ?: "The event log could not be read."
            }
        }
    }

    LaunchedEffect(connected) {
        if (!connected) {
            // A reconnect on this same screen must load again, not wait for Refresh.
            started = false
        } else if (!started) {
            started = true
            load()
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-event-log")) {
        if (!connected) {
            Banner("Connect to a radio (More, Connect) to read its event log.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { load() }, modifier = Modifier.testTag("event-log-refresh")) { Text("Refresh") }
            Text("${records.size} events, newest first", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        error?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 8.dp).testTag("event-log-error")) }
        if (loaded && records.isEmpty()) {
            Text("Nothing logged yet.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp).testTag("event-log-empty"))
            Text("Decodes and alerts the radio keeps land here.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (r in records) EventLogRow(r)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun EventLogRow(r: LogRecord) {
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("event-${r.seq}")) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(r.sourceName + (if (r.unread) "  new" else ""), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(Format.ago(r.agoSeconds), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(r.name.ifBlank { r.text }.ifBlank { "(no text)" }, style = MaterialTheme.typography.titleSmall)
            if (r.name.isNotBlank() && r.text.isNotBlank()) {
                Text(r.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(slotLine(r), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun slotLine(r: LogRecord): String {
    val freq = if (r.frequency10Hz != 0L) "  ${Format.frequency(r.frequency10Hz)} MHz" else ""
    return "Slot ${r.slotLetter}$freq"
}

/** Receive diagnostics: the per-slot signal, squelch, scan and flags from the STATE record. */
@Composable
fun DiagnosticsScreen(u: AppUiState) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-diagnostics")) {
        if (u.radio == null || u.connection.stage != Stage.Ready || u.connection.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read its receive diagnostics.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        val r = u.radio
        SectionTitle("Radio")
        KeyValue("Battery", "${r.batteryPercent}%  ${"%.1f".format(r.batteryMv / 1000.0)} V")
        KeyValue("GPS", r.gpsName + if (r.gps == 2) " (${r.satellites} satellites)" else "")
        SectionTitle("Link")
        val hello = u.connection.hello
        KeyValue("Protocol", hello?.protocol?.toString() ?: "unknown", valueModifier = Modifier.testTag("diag-protocol"))
        KeyValue("Capabilities", hello?.caps?.toString() ?: "unknown", valueModifier = Modifier.testTag("diag-capabilities"))
        KeyValue("Authorised", hello?.let { if (it.authorised) "yes" else "no" } ?: "unknown", valueModifier = Modifier.testTag("diag-authorised"))
        KeyValue("Radio UID", if (u.connection.info?.uid != null) "present" else "unknown", valueModifier = Modifier.testTag("diag-uid"))
        KeyValue("KISS", "active=${u.kiss.active} rx=${u.kiss.rxFrames} tx=${u.kiss.txFrames} bad=${u.kiss.badFrames}", valueModifier = Modifier.testTag("diag-kiss"))
        SectionTitle("Slots")
        r.slots.forEachIndexed { i, s -> SlotDiagnostics(i, s) }
        Text(
            "The radio's own Receive diagnostics also shows its tone, noise, monitor and detector state; those are not in the Link state record.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SlotDiagnostics(i: Int, s: SlotState) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("diag-slot-${"ABC"[i]}"),
        colors = CardDefaults.cardColors(containerColor = if (i == 0) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Slot ${"ABC"[i]}" + if (s.name.isNotBlank()) "  ${s.name}" else "", style = MaterialTheme.typography.titleSmall)
                Text(slotReason(s), style = MaterialTheme.typography.labelMedium, color = reasonInk(s))
            }
            if (!s.off) {
                Text(Format.frequency(s.freq10Hz) + " MHz   ${s.modeName}   ${s.powerName}", fontFamily = Mono, style = MaterialTheme.typography.bodyMedium)
                Text(
                    buildString {
                        append("Signal ")
                        append(Format.sMeterText(s.signalDbm))
                        s.signalDbm?.let { append("  ($it dBm)") }
                        append("   Squelch ")
                        append(if (s.open) "open" else "closed")
                        if (s.scanning) append("   scanning")
                        if (s.muted) append("   muted")
                        if (s.aprs) append("   APRS")
                        if (s.broadcast) append("   broadcast")
                        if (s.transmitting) append("   transmitting")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The slot's primary state, in the radio's rxdiag priority order as far as the STATE record can say. */
internal fun slotReason(s: SlotState): String = when {
    s.off -> "Slot off"
    s.muted -> "Muted"
    s.transmitting -> "Transmitting"
    s.scanning -> "Scanning"
    !s.open -> "Squelch closed"
    s.signalDbm == null -> "No signal"
    else -> "Heard"
}

@Composable
private fun reasonInk(s: SlotState) = when {
    slotReason(s) == "Heard" -> Ink.Good
    slotReason(s) == "Squelch closed" || slotReason(s) == "No signal" -> Ink.Warn
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** About: the firmware and build from HELLO, the counts and callsign from INFO, and the live state. */
@Composable
fun AboutScreen(u: AppUiState) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-about")) {
        if (u.connection.stage != Stage.Ready || u.connection.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read About.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        SectionTitle("Lodestone")
        KeyValue("Firmware", u.connection.hello?.version ?: "not connected")
        KeyValue("Build", u.connection.hello?.let { it.buildName + if (it.unofficial) ", unofficial" else "" } ?: "-")
        KeyValue("This app", "${u.settings.versionName} (build ${u.settings.versionCode})")
        SectionTitle("Radio")
        KeyValue("Callsign", u.connection.info?.callsign?.ifBlank { "-" } ?: "-")
        KeyValue("Channels / zones / presets", u.connection.info?.let { "${it.channels} / ${it.zones} / ${it.presets}" } ?: "-")
        KeyValue("Remote keys", remoteKeys(u.connection.info?.remoteKeys))
        u.radio?.let { r ->
            KeyValue("Battery", "${r.batteryPercent}%  ${"%.1f".format(r.batteryMv / 1000.0)} V")
            KeyValue("GPS", r.gpsName + if (r.gps == 2) " (${r.satellites} satellites)" else "")
            KeyValue("Position", r.latitude?.let { lat -> r.longitude?.let { lon -> "%.4f, %.4f".format(lat, lon) } } ?: "none")
        }
        Text(
            "The radio also shows MCU, SPI flash, calibration and self-test details that Link omits. The unique ID is in the Link record when available. Receive diagnostics shows only whether it is present.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Spacer(Modifier.height(16.dp))
    }
}

/** Key test: the Remote keys flag from INFO, the key map the app can send, and the radio's own screen as UI text. */
@Composable
fun KeyTestScreen(u: AppUiState, a: AppActions) {
    // The radio's key test state is drawn on its own screen; read that screen as text, as Live View does.
    LaunchedEffect(Unit) { a.refreshScreen() }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-key-test")) {
        SectionTitle("Remote keys")
        KeyValue("Remote keys", remoteKeys(u.connection.info?.remoteKeys), modifier = Modifier.testTag("key-remote-status"))
        Text(
            "The radio's key test (MENU 0 9 1 2) lights each key as it is pressed, and that state is not on the Link. This page shows the keys the app can send, with their stock codes.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SectionTitle("Key map")
        Column(Modifier.testTag("key-map").fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Keypad.names.toSortedMap().entries.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((code, name) in row) {
                        Card(Modifier.weight(1f)) {
                            Column(Modifier.padding(8.dp)) {
                                Text(name, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Text("code $code", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        SectionTitle("Radio screen")
        if (u.screenLines.firstOrNull()?.startsWith("screen KeyTest") == true) {
            Text(u.screenLines.joinToString("\n"), fontFamily = Mono, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("key-radio-screen"))
        } else {
            Text(
                "Open Key test on the radio (MENU 0 9 1 2); its screen text appears here.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** Status: the rows of the radio's Status page that the Link state and INFO carry. */
@Composable
fun StatusScreen(u: AppUiState) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-status")) {
        if (u.connection.stage != Stage.Ready || u.connection.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read its status.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        SectionTitle("Radio")
        KeyValue("Firmware", u.connection.hello?.version ?: "-")
        KeyValue("Build", u.connection.hello?.let { it.buildName + if (it.unofficial) ", unofficial" else "" } ?: "-")
        KeyValue("Callsign", u.connection.info?.callsign?.ifBlank { "-" } ?: "-")
        KeyValue("Channels / zones / presets", u.connection.info?.let { "${it.channels} / ${it.zones} / ${it.presets}" } ?: "-")
        KeyValue("Remote keys", remoteKeys(u.connection.info?.remoteKeys))
        SectionTitle("State")
        u.radio?.let { r ->
            KeyValue("Battery", "${r.batteryPercent}%  ${"%.1f".format(r.batteryMv / 1000.0)} V" + if (r.batteryLow) "  low" else "")
            KeyValue("GPS", r.gpsName + if (r.gps == 2) " (${r.satellites} satellites)" else "")
            KeyValue("Position", r.latitude?.let { lat -> r.longitude?.let { lon -> "%.4f, %.4f".format(lat, lon) } } ?: "none")
            val active = r.activeSlot
            KeyValue(
                "Active slot",
                if (active in r.slots.indices) "${"ABC"[active]}  ${Format.frequency(r.slots[active].freq10Hz)} MHz" else "Unknown",
            )
            KeyValue("Transmit", if (r.transmitting) "Transmitting" else "Ready")
            KeyValue("Dry TX", if (r.dryTx) "On" else "Off")
            KeyValue("Keys locked", if (r.keysLocked) "Locked" else "Unlocked")
            for (i in r.slots.indices) {
                val s = r.slots[i]
                KeyValue(
                    "Slot ${"ABC"[i]}",
                    if (s.off) "Off" else "${Format.frequency(s.freq10Hz)} MHz ${s.modeName} ${slotReason(s)}",
                )
            }
        }
        Text(
            "The radio's Status page also lists settings that are not in the Link state (region, scan, watch, beacon, VOX and weather alerts).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Spacer(Modifier.height(16.dp))
    }
}

private fun remoteKeys(flag: Boolean?): String = when (flag) {
    true -> "On"
    false -> "Off"
    null -> "Unknown"
}
