// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.CwDecoder
import dev.lodestone.companion.data.CwPractice
import kotlinx.coroutines.delay

/** Practice Morse timing and read back keyed letters locally on the phone. */
@Composable
fun CwPracticeScreen(onKey: () -> Unit = {}) {
    var decoded by remember { mutableStateOf("") }
    var wpm by remember { mutableStateOf(20) }
    var script by remember { mutableStateOf("SOS") }
    var decoder by remember { mutableStateOf(CwDecoder(wpm)) }
    var down by remember { mutableStateOf(false) }
    var released by remember { mutableStateOf<Long?>(null) }
    fun feed(time: Long, pressed: Boolean) {
        down = pressed
        if (pressed) onKey()
        decoder.edge(time, pressed)?.let { decoded += it }
        released = if (pressed) null else time
    }
    fun changeSpeed(nextWpm: Int) {
        val clamped = nextWpm.coerceIn(5, 60)
        if (clamped == wpm) return
        decoder.flush()?.let { decoded += it }
        val keepReleased = decoder.lastReleasedAt ?: released
        wpm = clamped
        decoder = CwDecoder(clamped, initialReleasedAt = keepReleased)
        released = keepReleased
    }
    LaunchedEffect(decoder, released) {
        val time = released ?: return@LaunchedEffect
        delay(decoder.letterGapMs)
        decoder.tick(time + decoder.letterGapMs)?.let { decoded += it }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen-cw-practice")) {
        Text("Morse practice", style = MaterialTheme.typography.titleLarge)
        Text(
            "Hold the key for a dot or dash. Pause between letters.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { changeSpeed(wpm - 1) }, enabled = !down && wpm > 5) { Text("Slower") }
            Text("$wpm wpm")
            TextButton(onClick = { changeSpeed(wpm + 1) }, enabled = !down && wpm < 60) { Text("Faster") }
            TextButton(
                onClick = {
                    decoded = ""
                    decoder = CwDecoder(wpm)
                    down = false
                    released = null
                },
                enabled = !down,
            ) { Text("Clear") }
        }
        Surface(
            color = MaterialTheme.colorScheme.primary,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().testTag("cw-key")
                .semantics {
                    role = Role.Button
                    onClick("Key a dot") {
                        if (down) return@onClick false
                        val now = android.os.SystemClock.uptimeMillis()
                        feed(now - CwPractice.dotMs(wpm), true)
                        feed(now, false)
                        true
                    }
                }
                .pointerInput(decoder) {
                    awaitEachGesture {
                        val press = awaitFirstDown()
                        press.consume()
                        feed(press.uptimeMillis, true)
                        val up = waitForUpOrCancellation()
                        up?.consume()
                        feed(up?.uptimeMillis ?: android.os.SystemClock.uptimeMillis(), false)
                    }
                },
        ) {
            Text(
                if (down) "Keying..." else "Hold to key",
                modifier = Modifier.padding(16.dp),
                textAlign = TextAlign.Center,
            )
        }
        OutlinedTextField(
            value = script,
            onValueChange = { script = it.uppercase().take(24) },
            label = { Text("Practice text") },
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("cw-script"),
        )
        Text(
            "Decoded: $decoded",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 12.dp).testTag("cw-decoded"),
        )
        Text(
            "${CwPractice.events(script, wpm).size} key events at ${wpm} wpm (${CwPractice.dotMs(wpm)} ms dots)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
