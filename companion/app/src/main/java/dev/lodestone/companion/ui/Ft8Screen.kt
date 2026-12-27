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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.ft8.Ft8Mode
import dev.lodestone.companion.ft8.Ft8State
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val slotTime = DateTimeFormatter.ofPattern("HHmmss", Locale.US).withZone(ZoneOffset.UTC)

@Composable
fun Ft8Screen(state: Ft8State, actions: AppActions) {
    DisposableEffect(actions) { onDispose { actions.ft8Listen(false) } }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-ft8"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.mode == Ft8Mode.Ft8,
                    onClick = { actions.ft8Mode(Ft8Mode.Ft8) },
                    label = { Text("FT8") },
                    modifier = Modifier.testTag("ft8-mode-ft8"),
                )
                FilterChip(
                    selected = state.mode == Ft8Mode.Ft4,
                    onClick = { actions.ft8Mode(Ft8Mode.Ft4) },
                    label = { Text("FT4") },
                    modifier = Modifier.testTag("ft8-mode-ft4"),
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Listen", Modifier.weight(1f))
                Switch(
                    checked = state.listening,
                    onCheckedChange = actions::ft8Listen,
                    modifier = Modifier.testTag("ft8-listen"),
                )
            }
            if (state.listening) {
                val level = state.levelDbfs?.let { "%.0f dBFS".format(Locale.US, it) } ?: "Waiting for audio"
                val rate = state.rateHz?.let { "$it Hz" } ?: "Starting input"
                val countdown = "%.1f s".format(Locale.US, state.countdownMillis / 1_000.0)
                val phase = if (state.waitingForNextSlot) "First slot in" else "Next slot in"
                Text("${state.inputName ?: "Audio input"}, $rate, $level. $phase $countdown. Skipped slots: ${state.skippedSlots}.")
            }
            state.clockWarning?.let { Text(it, Modifier.testTag("ft8-clock-warning")) }
            state.levelWarning?.let { Text(it) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state.permissionDenied) {
                Text(
                    if (state.permissionPermanentlyDenied) "Allow the microphone in Android settings"
                    else "Allow microphone access to listen.",
                    Modifier.testTag("ft8-permission-warning"),
                )
            }
            Text(
                "Tune the radio yourself to a USB dial frequency such as 7.074 or 14.074 MHz for FT8, " +
                    "or 7.0475 or 14.080 MHz for FT4. The radio receives USB on 1 to 30 MHz only, " +
                    "so 50.313 MHz FT8 on 6 m cannot be heard.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Sync is a signal strength score, not dB SNR.", style = MaterialTheme.typography.bodySmall)
        }
        items(state.rows) { row ->
            val decoded = row.decoded
            val utc = slotTime.format(Instant.ofEpochMilli(row.slotStartMs))
            val dt = "%+.1f".format(Locale.US, decoded.dtSeconds)
            Column(Modifier.fillMaxWidth()) {
                Text("$utc UTC   Sync ${decoded.syncScore.roundToInt()}   dt $dt s   ${decoded.freqHz.roundToInt()} Hz")
                Text(decoded.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
