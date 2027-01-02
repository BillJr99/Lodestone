// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.lodestone.companion.protocol.PaCalState
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The six fixed DAC points, low to high (ussb::cal::POINTS). */
private val POINTS = listOf(144, 168, 192, 216, 240, 255)

/** Hundredths of a watt as watts, for example 125 becomes "1.25". */
private fun cents(c: Int): String = "%d.%02d".format(c / 100, c % 100)

/**
 * Card lode-pa-cal: the amplifier calibration screen. The person, never the phone, keys the radio:
 * the screen arms a point, the radio keys at that DAC for at most three seconds when PTT is pressed,
 * and the user reads the wattmeter and types the watts while the radio is not keyed.
 *
 * The phone never keys. It transmits only when you press PTT on the radio, into a rated dummy load,
 * never an antenna. The dummy load must be confirmed every session.
 */
@Composable
fun PaCalScreen(c: ConnectionUi, a: AppActions) {
    var state by remember { mutableStateOf<PaCalState?>(null) }
    var missing by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var watts by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        val s = a.paCalState()
        if (s == null) missing = true
        state = s
    }

    // Poll the whole time the screen is open, so the point, KEYED and the end all update.
    LaunchedEffect(c.stage) {
        missing = false
        refresh()
        while (!missing) {
            delay(500)
            val s = a.paCalState()
            if (s == null) break
            state = s
        }
    }

    // Leaving the screen, the app going to the background, or a lost link cancels the session.
    DisposableEffect(Unit) {
        onDispose { scope.launch { a.paCalCancel() } }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { scope.launch { a.paCalCancel() } }
    LaunchedEffect(c.stage) {
        if (c.stage != Stage.Ready) scope.launch { a.paCalCancel() }
    }

    if (missing) {
        Column(Modifier.padding(16.dp)) {
            Text("Amplifier calibration", style = MaterialTheme.typography.titleLarge)
            Text(
                if (c.stage != Stage.Ready) "Connect to the radio first. The calibration runs over the Link session."
                else "This radio firmware has no amplifier calibration. Update the radio firmware to calibrate the PA.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        return
    }

    val s = state
    if (s == null) {
        Text("Reading the calibration session...", modifier = Modifier.padding(16.dp))
        return
    }

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()).testTag("pa-cal-screen")) {
        Text("Amplifier calibration", style = MaterialTheme.typography.titleLarge)
        Text(
            "Key the radio into a rated dummy load at Low power. The radio keys for at most 3 s at each point; " +
                "press PTT on the radio, read the watts on a wattmeter in line, then type them here while the " +
                "radio is not keyed. The phone never keys.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Checkbox(checked = confirmed, onCheckedChange = { confirmed = it }, enabled = !s.active && !busy)
            Text("A rated dummy load is connected, never an antenna.")
        }
        Text(
            if (s.calibrated) "Calibrated: the stored table is shown below."
            else "Not calibrated: the default curve is used until a table is saved.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )

        if (!s.active) {
            Text("Not started.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp))
        } else if (s.point >= 6) {
            Text(
                "All points done. Save the table or cancel the session.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 12.dp).testTag("pa-cal-point"),
            )
        } else {
            Text(
                "Point ${s.point + 1} of 6, DAC ${POINTS[s.point]}" +
                    (if (s.keyed) ", KEYED: release PTT and wait." else ", press PTT on the radio."),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 12.dp).testTag("pa-cal-point"),
            )
        }

        // The six readings, with the DAC point each one belongs to.
        for (i in 0 until 6) {
            val r = s.readings.getOrNull(i)
            val value = when {
                s.skipped.getOrElse(i) { false } -> "skipped"
                r != null -> "${cents(r)} W"
                else -> "not read"
            }
            Text("Point ${i + 1} (DAC ${POINTS[i]}): $value", style = MaterialTheme.typography.bodyMedium)
        }

        val typed = watts.replace(',', '.').toDoubleOrNull()
        val wattsOk = typed != null && typed > 0.0 && typed <= 20.0
        if (s.active && s.point < 6) {
        OutlinedTextField(
            value = watts,
            onValueChange = { watts = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
            label = { Text("Watts at point ${s.point + 1}") },
            enabled = s.active && !s.keyed && !busy,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("pa-cal-watts"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(
                enabled = s.active && !s.keyed && wattsOk && !busy,
                onClick = {
                    val w = watts.replace(',', '.').toDoubleOrNull() ?: return@Button
                    val centiwatts = (w * 100).toInt()
                    busy = true
                    scope.launch {
                        message = a.paCalWatts(s.point, centiwatts)
                        watts = ""
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-record"),
            ) { Text("Record watts") }
            Button(
                enabled = s.active && !s.keyed && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        message = a.paCalSkip(s.point)
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-skip"),
            ) { Text("Skip point") }
        }
        }

        // The curve preview: the stored table, 17 entries from silence to full scale.
        if (s.table.size == 17) {
            Text("Curve preview", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            Canvas(Modifier.fillMaxWidth().height(120.dp).testTag("pa-cal-curve")) {
                val w = size.width
                val h = size.height
                val path = Path()
                s.table.forEachIndexed { i, v ->
                    val x = w * i / 16f
                    val y = h * (1f - v / 255f)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, Color.Blue, style = Stroke(width = 3f))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 16.dp)) {
            Button(
                enabled = !s.active && confirmed && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        message = a.paCalStart(true)
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-start"),
            ) { Text("Start session") }
            Button(
                enabled = s.active && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        message = a.paCalCancel()
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-cancel"),
            ) { Text("Cancel") }
            Button(
                enabled = s.active && !s.keyed && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        message = a.paCalSave()
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-save"),
            ) { Text("Save") }
            Button(
                enabled = !s.keyed && !busy,
                onClick = { confirmReset = true },
                modifier = Modifier.testTag("pa-cal-reset"),
            ) { Text("Reset") }
        }

        if (confirmReset) {
            Text(
                "Erase the stored curve? The radio uses its default curve until a new table is saved.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp).testTag("pa-cal-reset-note"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        confirmReset = false
                        busy = true
                        scope.launch {
                            message = a.paCalReset()
                            refresh()
                            busy = false
                        }
                    },
                    modifier = Modifier.testTag("pa-cal-reset-yes"),
                ) { Text("Erase") }
                Button(onClick = { confirmReset = false }, modifier = Modifier.testTag("pa-cal-reset-no")) {
                    Text("Keep")
                }
            }
        }

        if (s.saveFailed) {
            Text(
                "Save failed: the stored curve did not match. Nothing was erased; press Save again.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp).testTag("pa-cal-save-failed"),
            )
        }
        message?.let {
            Text(
                it,
                color = if (it.startsWith("refused")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp).testTag("pa-cal-note"),
            )
        }
        Text(
            "Transmits only when you press PTT on the radio, into a rated dummy load, never an antenna. " +
                "The phone keys nothing.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
