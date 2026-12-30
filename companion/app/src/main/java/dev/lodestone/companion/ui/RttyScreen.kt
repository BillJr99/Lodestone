// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.rtty.RttyState

/**
 * RTTY receive-only screen, analogous to [Ft8Screen]. The decoded lines stay in memory
 * (bounded by the controller) and nothing is transmitted.
 */
@Composable
fun RttyScreen(state: RttyState, a: AppActions) {
    DisposableEffect(a) { onDispose { a.rttyListen(false) } }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-rtty"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Listen", Modifier.weight(1f))
                Switch(
                    checked = state.listening,
                    onCheckedChange = a::rttyListen,
                    modifier = Modifier.testTag("rtty-listen"),
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Reverse", Modifier.weight(1f))
                Switch(
                    checked = state.reverse,
                    onCheckedChange = a::rttyReverse,
                    enabled = !state.listening,
                    modifier = Modifier.testTag("rtty-reverse"),
                )
            }
            if (state.listening) {
                val rate = state.rateHz?.let { "$it Hz" } ?: "Starting input"
                Text("${state.inputName ?: "Audio input"}, $rate. ${state.chars} characters decoded.")
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state.permissionDenied) {
                Text(
                    if (state.permissionPermanentlyDenied) "Allow the microphone in Android settings"
                    else "Allow microphone access to listen.",
                    Modifier.testTag("rtty-permission-warning"),
                )
            }
            Text(
                "Tune your receiver to an RTTY signal. Reverse swaps mark and space for the next listen. " +
                    "The phone only listens. Decoded lines stay in memory.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        items(state.lines) { line ->
            Text(line.text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
