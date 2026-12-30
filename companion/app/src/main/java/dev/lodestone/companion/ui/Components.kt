// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.protocol.Format

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = modifier.padding(top = 16.dp, bottom = 4.dp))
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(10.dp).background(color, CircleShape))
}

/** The warning the README carries too; tools/lodestone/checks/check.py fails the gate if either loses it. */
const val UNTESTED_WARNING =
    "UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band."

@Composable
fun Banner(text: String, bad: Boolean = false, modifier: Modifier = Modifier) {
    val bg = if (bad) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val fg = if (bad) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(12.dp), modifier = modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun KeyValue(label: String, value: String, modifier: Modifier = Modifier, valueModifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = valueModifier)
    }
}

/** A nine-segment S-meter, S1 to S9, then two over-S9 segments, from a dBm reading. */
@Composable
fun SMeter(dbm: Int?, modifier: Modifier = Modifier) {
    val (s, over) = Format.sMeter(dbm)
    val lit = if (dbm == null) 0 else s + if (over > 0) (if (over >= 20) 2 else 1) else 0
    val on = MaterialTheme.colorScheme.primary
    val hot = Ink.Warn
    val off = MaterialTheme.colorScheme.surfaceVariant
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val n = 11
            val gap = 4.dp.toPx()
            val w = (size.width - gap * (n - 1)) / n
            for (i in 0 until n) {
                val c = if (i < lit) (if (i >= 9) hot else on) else off
                drawRoundRect(c, Offset(i * (w + gap), 0f), Size(w, size.height), CornerRadius(3.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            for (l in listOf("S1", "3", "5", "7", "9", "+20")) Text(l, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

val Mono = FontFamily.Monospace

/** True in screenshot renders: a steady bar instead of an endless animation, which a capture could never wait out. */
val LocalStaticProgress = androidx.compose.runtime.compositionLocalOf { false }

@Composable
fun BusyBar(modifier: Modifier = Modifier) {
    if (LocalStaticProgress.current) LinearProgressIndicator(progress = { 0.4f }, modifier = modifier) else LinearProgressIndicator(modifier)
}
