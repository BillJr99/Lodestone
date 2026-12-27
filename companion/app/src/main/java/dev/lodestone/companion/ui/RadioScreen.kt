// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.LinkMode
import kotlin.math.*

/**
 * The Radio view: the active slot's frequency large, a tuning dial you drag, mode and power chips, an on-screen
 * keypad for typing a frequency, and the other slots below.
 */
@Composable
fun RadioScreen(radio: RadioState?, c: ConnectionUi, a: AppActions, radioError: String? = null, initialEntry: String = "") {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-radio")) {
        if (radio == null || c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner(when {
                c.stage == Stage.Ready && c.mode == LinkMode.Kiss -> "KISS mode is a plain packet port: the radio's slots are not readable. Use Link mode to see them."
                c.stage == Stage.Ready && c.mode == LinkMode.Cat -> "CAT mode is a desktop control port: the radio's slots are not readable. Use Link mode to see them."
                else -> "Connect to a radio under More, Connect, to see its slots."
            },
                modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        val active = radio.activeSlot
        val s = radio.slots.getOrNull(active)
        if (s == null) {
            Banner("The radio's active slot is not available.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        val slotLetter = "ABC".getOrNull(active) ?: "?"
        var entry by remember { mutableStateOf(initialEntry) }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("${radio.batteryPercent}%  ${"%.1f".format(radio.batteryMv / 1000.0)} V", color = if (radio.batteryLow) Ink.Bad else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            Text("GPS ${radio.gpsName}" + if (radio.gps == 2) " (${radio.satellites})" else "", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            Text(buildList { if (radio.transmitting) add("TX"); if (radio.dryTx) add("Dry TX"); if (radio.keysLocked) add("Locked") }.ifEmpty { listOf("Idle") }.joinToString(", "),
                color = if (radio.transmitting) Ink.Tx else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Card(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("active-slot")) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Slot $slotLetter" + (if (s.name.isNotBlank()) "  ${s.name}" else "  VFO"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text(if (entry.isNotEmpty()) entry.ifEmpty { "-" } + "_" else Format.frequency(s.freq10Hz), fontFamily = Mono, fontSize = 44.sp, fontWeight = FontWeight.Bold,
                    color = if (s.transmitting) Ink.Tx else MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("big-frequency"))
                Text("MHz   ${s.modeName}   ${s.powerName}" + (if (s.transmitting) "   TX" else if (s.open) "   RX" else ""), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                SMeter(s.signalDbm, Modifier.fillMaxWidth())
                Text(Format.sMeterText(s.signalDbm) + (s.signalDbm?.let { "  ($it dBm)" } ?: ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Dial(radio.activeSlot, a, Modifier.size(150.dp))
                val dialNote = when {
                    radioError != null -> radioError
                    !radio.confirmed -> "Not confirmed: the radio took the change. Reading it again."
                    else -> "Drag the dial to step ${if (s.onChannel) "through channels" else "the VFO"}"
                }
                Text(dialNote,
                    style = MaterialTheme.typography.bodySmall, color = if (radioError != null || !radio.confirmed) Ink.Bad else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("dial-note"))
            }
        }
        SectionTitle("Mode")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "FM", 1 to "NFM", 2 to "AM").forEach { (m, n) -> FilterChip(s.mode == m, { a.setMode(radio.activeSlot, m) }, label = { Text(n) }) }
        }
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Low", "Mid", "High").forEachIndexed { i, n -> FilterChip(s.power == i, {}, label = { Text("$n power") }, enabled = false) }
        }
        Text("Power is read-only here: change it on the radio.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SectionTitle("Keypad")
        Keypad(entry, { entry = it }, onEnter = { mhz -> a.setFrequency(radio.activeSlot, mhz); entry = "" })
        // HF only: below 30 MHz the EiBi season file can say who is listed on this frequency. Nothing is sent.
        if (s.freqMhz < 30.0) {
            OutlinedButton(onClick = a::openEibi, modifier = Modifier.padding(top = 4.dp).fillMaxWidth().testTag("open-eibi")) {
                Text("Who is listed on ${dev.lodestone.companion.data.Khz.of10Hz(s.freq10Hz)} kHz?")
            }
        }
        SectionTitle("Slots")
        radio.slots.forEachIndexed { i, sl -> SlotRow(i, sl, radio.activeSlot == i, a) }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SlotRow(i: Int, s: SlotState, active: Boolean, a: AppActions) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("slot-${"ABC"[i]}"),
        colors = CardDefaults.cardColors(containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${"ABC"[i]}", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.width(28.dp))
            Column(Modifier.weight(1f)) {
                if (s.off) Text("Off", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else {
                    Text(Format.frequency(s.freq10Hz) + " MHz", fontFamily = Mono, fontWeight = FontWeight.Bold)
                    Text(buildString {
                        append(s.name.ifBlank { "VFO" }); append("  ${s.modeName}  ${s.powerName}")
                        if (s.muted) append("  muted"); if (s.scanning) append("  scanning"); if (s.aprs) append("  APRS")
                        if (s.transmitting) append("  TX") else if (s.open) append("  RX ${Format.sMeterText(s.signalDbm)}")
                    }, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!active) OutlinedButton(onClick = { a.makeActive(i) }) { Text("Make active") } else AssistChip(onClick = {}, label = { Text("Active") })
        }
    }
}

/** A round tuning dial. Dragging around it steps once for every 30 degrees; clockwise steps up. */
@Composable
fun Dial(slot: Int, a: AppActions, modifier: Modifier = Modifier) {
    var angle by remember { mutableStateOf(0f) }
    var acc by remember { mutableStateOf(0f) }
    val track = MaterialTheme.colorScheme.surfaceVariant
    val knob = MaterialTheme.colorScheme.primary
    Canvas(modifier.testTag("dial").pointerInput(slot) {
        var last = 0f
        detectDragGestures(onDragStart = { p -> last = atan2(p.y - size.height / 2f, p.x - size.width / 2f) }) { change, _ ->
            val now = atan2(change.position.y - size.height / 2f, change.position.x - size.width / 2f)
            var d = Math.toDegrees((now - last).toDouble()).toFloat()
            if (d > 180) d -= 360; if (d < -180) d += 360
            last = now; angle += d; acc += d
            while (acc >= 30f) { acc -= 30f; a.step(slot, 1) }
            while (acc <= -30f) { acc += 30f; a.step(slot, -1) }
        }
    }) {
        val r = size.minDimension / 2 - 8.dp.toPx()
        val ctr = Offset(size.width / 2, size.height / 2)
        drawCircle(track, r, ctr)
        for (i in 0 until 24) {
            val th = Math.toRadians((i * 15 + angle).toDouble())
            val p1 = ctr + Offset((cos(th) * (r - 10.dp.toPx())).toFloat(), (sin(th) * (r - 10.dp.toPx())).toFloat())
            val p2 = ctr + Offset((cos(th) * r).toFloat(), (sin(th) * r).toFloat())
            drawLine(if (i == 0) knob else Color.Gray.copy(alpha = 0.7f), p1, p2, strokeWidth = if (i == 0) 4.dp.toPx() else 2.dp.toPx(), cap = StrokeCap.Round)
        }
        drawCircle(knob.copy(alpha = 0.25f), r * 0.45f, ctr)
    }
}

/** An on-screen radio keypad: digits and a decimal point, Clear and Go. [onEnter] gets the frequency in MHz. */
@Composable
fun Keypad(entry: String, onChange: (String) -> Unit, onEnter: (Double) -> Unit) {
    val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(".", "0", "<"))
    Column(Modifier.testTag("keypad"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { k ->
                    OutlinedButton(onClick = {
                        onChange(when (k) { "<" -> entry.dropLast(1); "." -> if ('.' in entry || entry.isEmpty()) entry else entry + "."; else -> if (entry.length < 9) entry + k else entry })
                    }, modifier = Modifier.weight(1f).height(44.dp)) { Text(k, fontSize = 18.sp, fontFamily = Mono) }
                }
            }
        }
        Button(onClick = { entry.toDoubleOrNull()?.takeIf { it in 18.0..1300.0 }?.let(onEnter) }, enabled = entry.toDoubleOrNull()?.let { it in 18.0..1300.0 } == true,
            modifier = Modifier.fillMaxWidth().testTag("keypad-go")) { Text("Set frequency") }
    }
}
