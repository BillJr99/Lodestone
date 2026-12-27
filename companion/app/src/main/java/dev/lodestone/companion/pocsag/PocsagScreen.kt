// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.pocsag

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.lodestone.companion.ft8.audio.AudioRecordSource
import dev.lodestone.companion.ft8.audio.AudioSource

/** The POCSAG screen: Listen starts the audio, the decoded pages list newest first. */
@Composable
fun PocsagScreen() {
    val context = LocalContext.current
    val controller = remember { PocsagController({ AudioRecordSource(context) }) }
    val state by controller.state.collectAsState()
    var permissionDenied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) controller.startListening()
    }
    DisposableEffect(Unit) { onDispose { controller.close() } }

    PocsagView(
        state = state,
        onListen = {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) controller.startListening() else launcher.launch(Manifest.permission.RECORD_AUDIO)
        },
        onStop = { controller.stopListening() },
        permissionDenied = permissionDenied,
    )
}

/** The screen's view, separate so a test can show a fixed state. */
@Composable
fun PocsagView(
    state: PocsagState,
    onListen: () -> Unit,
    onStop: () -> Unit,
    permissionDenied: Boolean = false,
) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-pocsag")) {
        Text(
            "POCSAG from the microphone or a USB-C audio adapter. Receive only; the audio is never stored.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.listening) {
                OutlinedButton(onClick = onStop, modifier = Modifier.testTag("pocsag-stop")) { Text("Stop") }
            } else {
                Button(onClick = onListen, modifier = Modifier.testTag("pocsag-listen")) { Text("Listen") }
            }
        }
        state.error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp).testTag("pocsag-error"))
        }
        if (permissionDenied) {
            Text("Microphone permission is needed to hear the radio.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp).testTag("pocsag-permission"))
        }
        val pages = state.pages
        if (pages.isEmpty()) {
            Text(
                if (state.listening) "Listening for pages..." else "No pages yet. Tap Listen and hold the radio's speaker near the microphone.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp).testTag("pocsag-empty"),
            )
        } else {
            for (p in pages) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("pocsag-page-${p.address}")) {
                    Column(Modifier.weight(1f)) {
                        Text("Capcode ${p.address}  ·  function ${p.function}  ·  ${p.baud}", style = MaterialTheme.typography.labelMedium)
                        val alpha = p.alpha.filterNot { it.isISOControl() }
                        val text = if (p.function == 0) p.numeric.ifBlank { alpha } else alpha.ifBlank { p.numeric }
                        Text(text, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "errors ${p.errors}" + if (p.truncated) "  ·  truncated" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
