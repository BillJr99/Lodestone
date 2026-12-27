// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
// Receive-only RAD950 audio decode screen for the Companion app.
package dev.lodestone.companion.rad950

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.ui.AppActions
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val slotTime = DateTimeFormatter.ofPattern("HHmmss", Locale.US).withZone(ZoneOffset.UTC)

/**
 * RAD950 audio decode (More -> RAD950 Audio). The phone hears the radio's speaker through its
 * microphone or a USB-C audio adapter; nothing is recorded or stored.
 */
@Composable
fun Rad950AudioScreen(state: Rad950State, actions: AppActions) {
    DisposableEffect(actions) { onDispose { actions.rad950AudioListen(false) } }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-rad950-audio"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                "Receive-only (RX ONLY). Tune the radio to a USB dial frequency and use it in USB mode " +
                    "with the SSB patch; the phone hears the speaker through its microphone or a USB-C audio adapter. " +
                    "Nothing is recorded.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("rad950-audio-note"),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Listen for 10 s slots", Modifier.weight(1f))
                Switch(
                    checked = state.listening,
                    onCheckedChange = actions::rad950AudioListen,
                    modifier = Modifier.testTag("rad950-audio-listen"),
                )
            }
            if (state.listening) {
                val level = state.levelDbfs?.let { "%.0f dBFS".format(Locale.US, it) } ?: "Waiting for audio"
                val rate = state.rateHz?.let { "$it Hz" } ?: "Starting input"
                Text("${state.inputName ?: "Audio input"}, $rate, $level. Skipped slots: ${state.skippedSlots}.")
            }
            state.clockWarning?.let { Text(it, Modifier.testTag("rad950-audio-clock-warning")) }
            state.levelWarning?.let { Text(it, Modifier.testTag("rad950-audio-level-warning")) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("rad950-audio-error")) }
            if (state.permissionDenied) {
                Text(
                    if (state.permissionPermanentlyDenied) "Allow the microphone in Android settings"
                    else "Allow microphone access to listen.",
                    Modifier.testTag("rad950-audio-permission-warning"),
                )
            }
            Text(
                "The slot grid follows the phone's UTC clock (automatic date and time). The radio's NMEA " +
                    "anchor is not used, so keep the phone clock accurate.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("rad950-audio-timing"),
            )
            if (state.rows.isEmpty()) {
                Text(
                    "No RAD950 frames decoded yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("rad950-audio-empty"),
                )
            }
        }
        items(state.rows) { row ->
            val f = row.frame
            val utc = slotTime.format(Instant.ofEpochMilli(row.slotStartMs))
            Column(Modifier.fillMaxWidth().testTag("rad950-audio-row")) {
                Text(
                    "$utc UTC   ${f.sender}" + (f.recipient?.let { " -> $it" } ?: "") +
                        (f.grid?.let { "   $it" } ?: ""),
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    buildString {
                        append(if (f.isRx) "RX report" else "CQ")
                        f.reportSnrDb?.let { append("  report ").append(it).append(" dB") }
                        if (f.ack) append("  ACK")
                        f.txPwr?.let { append("  tx pwr ").append(it) }
                        append("  audio ").append(f.audioHz).append(" Hz")
                        append("  dt ").append(f.timeOffsetMs).append(" ms")
                        append("  snr ").append(f.snrDb).append(" dB")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
