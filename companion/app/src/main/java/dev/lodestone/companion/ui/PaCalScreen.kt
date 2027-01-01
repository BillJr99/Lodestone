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
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.PaCalState
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The six fixed DAC points, low to high (ussb::cal::POINTS). */
private val POINTS = listOf(144, 168, 192, 216, 240, 255)

/**
 * Card lode-pa-cal: the amplifier calibration screen. The person, never the phone, keys the radio:
 * the screen arms a point, the radio keys at that DAC for at most three seconds when PTT is pressed,
 * and the user reads the wattmeter and types the watts while the radio is not keyed.
 *
 * The phone never keys. The dummy load must be confirmed every session.
 */
@Composable
fun PaCalScreen(c: ConnectionUi, a: AppActions) {
    var state by remember { mutableStateOf<PaCalState?>(null) }
    var missing by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var watts by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        val s = a.paCalState()
        if (s == null) missing = true
        state = s
    }

    LaunchedEffect(c.stage) {
        missing = false
        refresh()
        while (!missing) {
            delay(500)
            val s = a.paCalState() ?: break
            state = s
            if (!s.active) break
        }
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

    Column(Modifier.padding(16.dp).testTag("pa-cal-screen")) {
        Text("Amplifier calibration", style = MaterialTheme.typography.titleLarge)
        Text(
            "Key the radio into a rated dummy load at Low power. The radio keys for at most 3 s at each point; " +
                "press PTT on the radio, read the watts on a wattmeter in line, then type them here while the " +
                "radio is not keyed. The phone never keys.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Checkbox(checked = confirmed, onCheckedChange = { confirmed = it }, enabled = !s.active && !busy)
            Text("A rated dummy load is connected, never an antenna.")
        }
        Text(
            if (s.calibrated) "Calibrated: the stored table is shown below."
            else "Not calibrated: the default curve is used until a table is saved.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )

        if (s.active) {
            Text(
                "Point ${s.point + 1} of 6, DAC ${POINTS.getOrElse(s.point) { "-" }}" +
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
                r != null -> "$r W"
                else -> "not read"
            }
            Text("Point ${i + 1} (DAC ${POINTS[i]}): $value", style = MaterialTheme.typography.bodyMedium)
        }

        OutlinedTextField(
            value = watts,
            onValueChange = { watts = it.filter { c -> c.isDigit() } },
            label = { Text("Watts at point ${s.point + 1}") },
            enabled = s.active && !s.keyed && !busy,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("pa-cal-watts"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(
                enabled = s.active && !s.keyed && watts.toIntOrNull() != null && !busy,
                onClick = {
                    val w = watts.toIntOrNull() ?: return@Button
                    busy = true
                    scope.launch {
                        message = a.paCalWatts(s.point, w)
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
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        message = a.paCalReset()
                        refresh()
                        busy = false
                    }
                },
                modifier = Modifier.testTag("pa-cal-reset"),
            ) { Text("Reset") }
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
            "Receive only until you press PTT on the radio. The phone keys nothing.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
