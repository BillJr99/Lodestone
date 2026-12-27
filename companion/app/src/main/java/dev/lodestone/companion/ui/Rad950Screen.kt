// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.protocol.Rad950Attempt
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Rad950Ui
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

private fun rad950LockLabel(q: Int) = when (q) {
    0 -> "UNLOCKED"
    1 -> "UNCAL_NMEA"
    2 -> "CAL_NMEA"
    3 -> "EPOCH"
    else -> "Q$q"
}

private fun rad950ResultLabel(r: Int) = when (r) {
    0 -> "NO_DECODE"
    1 -> "DECODED"
    2 -> "INVALIDATED"
    else -> "R$r"
}

private fun rad950ModeLabel(m: Int) = when (m) {
    1 -> "10s"
    2 -> "60s"
    else -> "M$m"
}

/**
 * Receive-only RAD950 NMEA phase calibration and capture telemetry screen (`More -> RAD950 Calibration`).
 */
@Composable
fun Rad950Screen(u: Rad950Ui, c: ConnectionUi, a: AppActions) {
    var offsetInput by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
    LaunchedEffect(ready, u.status == null) {
        if (ready && u.status == null && !u.busy) {
            a.refreshRad950()
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-rad950")) {
        if (!ready) {
            Banner(
                "Connect to a radio (More, Connect) to view RAD950 calibration and telemetry.",
                modifier = Modifier.padding(top = 12.dp).testTag("rad950-disconnected"),
            )
            return@Column
        }

        Banner(
            "Receive-only (RX ONLY). Calibration and telemetry never key the transmitter.",
            modifier = Modifier.padding(top = 8.dp),
        )

        val st = u.status
        SectionTitle("Timing Calibration")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                val calText = if (st == null) {
                    "Loading..."
                } else if (st.calibrated) {
                    "Calibrated"
                } else {
                    "Uncalibrated (UNCAL)"
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Mode", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Text(calText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("rad950-cal-state"))
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Applied NMEA offset", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Text(st?.let { "${it.offsetMs} ms" } ?: "-", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("rad950-offset-value"))
                }
                KeyValue("Lock quality", st?.let { rad950LockLabel(it.lockQuality) } ?: "-")
                KeyValue("Last phase error", st?.let { "${it.lastPhaseErrMs} ms" } ?: "-")
                KeyValue("Telemetry ring", st?.let { "${it.ringLen} / ${it.ringCap} stored (${u.totalAttempts} total)" } ?: "-")
            }
        }

        OutlinedTextField(
            value = offsetInput,
            onValueChange = { offsetInput = it; localError = null },
            label = { Text("NMEA phase offset (ms, -2000..+2000)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
            trailingIcon = {
                TextButton(
                    onClick = {
                        localError = null
                        val t = offsetInput.trim()
                        offsetInput = when {
                            t.startsWith("-") -> t.removePrefix("-")
                            t.startsWith("+") -> "-" + t.removePrefix("+")
                            else -> "-$t"
                        }
                    },
                    modifier = Modifier.testTag("rad950-toggle-sign"),
                ) { Text("+/-") }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("rad950-offset-input"),
        )

        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val parsed = offsetInput.trim().toIntOrNull()
                    if (parsed == null || parsed < -2000 || parsed > 2000) {
                        localError = "Enter an integer offset in -2000..+2000 ms."
                    } else {
                        localError = null
                        a.setRad950Offset(parsed)
                    }
                },
                modifier = Modifier.testTag("rad950-set-offset"),
            ) { Text("Apply offset") }

            OutlinedButton(
                onClick = {
                    localError = null
                    offsetInput = "0"
                    a.resetRad950Offset()
                },
                modifier = Modifier.testTag("rad950-reset-offset"),
            ) { Text("Reset to 0 (UNCAL)") }
        }

        val latestDecoded: Rad950Attempt? = u.attempts.lastOrNull { it.result == 1 && it.decodeDtMs != Short.MIN_VALUE.toInt() }
        if (latestDecoded != null) {
            val suggested = (latestDecoded.offsetMs - latestDecoded.decodeDtMs).coerceIn(-2000, 2000)
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        localError = null
                        offsetInput = suggested.toString()
                        a.setRad950Offset(suggested)
                    },
                    modifier = Modifier.testTag("rad950-apply-suggested"),
                ) { Text("Apply suggested ($suggested ms)") }
            }
        }

        (localError ?: u.error)?.let { err ->
            Banner(err, bad = true, modifier = Modifier.padding(top = 8.dp).testTag("rad950-error"))
        }
        u.message?.let { msg ->
            Banner(msg, modifier = Modifier.padding(top = 8.dp).testTag("rad950-message"))
        }

        SectionTitle("Capture Telemetry")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = a::refreshRad950, modifier = Modifier.testTag("rad950-refresh")) { Text("Refresh") }
            OutlinedButton(onClick = a::clearRad950Telemetry, modifier = Modifier.testTag("rad950-clear-telemetry")) { Text("Clear telemetry") }
        }

        Spacer(Modifier.height(8.dp))
        if (u.attempts.isEmpty()) {
            Text(
                "No capture attempts recorded yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("rad950-telemetry-empty"),
            )
        } else {
            u.attempts.asReversed().forEachIndexed { idx, att ->
                val dtText = if (att.decodeDtMs == Short.MIN_VALUE.toInt()) "n/a" else "${att.decodeDtMs} ms"
                val snrText = if (att.bestSnrDb == Byte.MIN_VALUE.toInt()) "n/a" else "${att.bestSnrDb} dB"
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("rad950-attempt-$idx")) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            "${rad950ModeLabel(att.mode)}  ${rad950ResultLabel(att.result)}  dec=${att.decodedCount}  ${rad950LockLabel(att.lockQuality)}",
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            "win=${att.windowUtcS}s  anc=${att.anchorUtcS}s  off=${att.offsetMs} ms  err=${att.phaseErrMs} ms  dt=$dtText  snr=$snrText",
                            fontFamily = Mono,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
