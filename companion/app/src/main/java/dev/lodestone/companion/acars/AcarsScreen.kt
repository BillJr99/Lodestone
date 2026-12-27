// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.acars

import android.Manifest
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

/** The ACARS screen: Listen starts the audio, the decoded messages list newest first. */
@Composable
fun AcarsScreen() {
    val context = LocalContext.current
    val controller = remember { AcarsController({ AudioRecordSource(context) }) }
    val state by controller.state.collectAsState()
    var permissionDenied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) controller.startListening()
    }
    DisposableEffect(Unit) { onDispose { controller.close() } }

    AcarsView(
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
fun AcarsView(
    state: AcarsState,
    onListen: () -> Unit,
    onStop: () -> Unit,
    permissionDenied: Boolean = false,
) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-acars")) {
        Text(
            "ACARS from the microphone or a USB-C audio adapter. Receive only; the audio is never stored.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.listening) {
                OutlinedButton(onClick = onStop, modifier = Modifier.testTag("acars-stop")) { Text("Stop") }
            } else {
                Button(onClick = onListen, modifier = Modifier.testTag("acars-listen")) { Text("Listen") }
            }
        }
        state.error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp).testTag("acars-error"))
        }
        if (permissionDenied) {
            Text("Microphone permission is needed to hear the radio.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp).testTag("acars-permission"))
        }
        val frames = state.frames
        if (frames.isEmpty()) {
            Text(
                if (state.listening) "Listening for ACARS messages..." else "No messages yet. Tap Listen and hold the radio's speaker near the microphone.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp).testTag("acars-empty"),
            )
        } else {
            frames.forEachIndexed { index, f ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("acars-frame-$index")) {
                    Column(Modifier.weight(1f)) {
                        val head = buildString {
                            append(f.reg)
                            if (f.flight.isNotBlank()) append("  ·  ").append(f.flight)
                            append("  ·  ").append(f.label)
                            if (f.mode.isLetterOrDigit()) append("  ·  mode ").append(f.mode)
                        }
                        Text(head, style = MaterialTheme.typography.labelMedium)
                        val text = f.text.filterNot { it.isISOControl() }
                        Text(if (text.isBlank()) "(no text)" else text, style = MaterialTheme.typography.bodyMedium)
                        val note = buildString {
                            if (f.up) append("uplink") else append("downlink")
                            if (!f.crcOk) append("  ·  CRC bad")
                            if (f.more) append("  ·  more blocks follow")
                        }
                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
