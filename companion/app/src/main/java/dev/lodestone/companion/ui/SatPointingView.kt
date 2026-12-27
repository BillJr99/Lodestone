// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.SatPointSnapshot
import dev.lodestone.companion.protocol.SatPointing
import dev.lodestone.companion.sat.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val PASS_CLOCK = DateTimeFormatter.ofPattern("HH:mm")

private fun hhmm(unix: Long, zone: ZoneId): String =
    PASS_CLOCK.withZone(zone).format(Instant.ofEpochSecond(unix))

private fun mhz4(hz: Long): String =
    String.format(java.util.Locale.ROOT, "%.4f", hz / 1e6)

/**
 * Pass detail (B23) and Pointing view (B24) for one satellite pass, matching the radio's
 * `crates/ferrite-app/src/screens/sat.rs` data (receive-only; never keys or transmits).
 */
@Composable
internal fun SatPassAndPointingView(
    u: SatUi,
    pass: PassRow,
    zone: ZoneId,
    pointingMode: Boolean,
    onToggleMode: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val sat = remember(u.chosen, pass.norad) { u.chosen.firstOrNull { it.norad == pass.norad } }
    val obs = remember(u.lat, u.lon) {
        if (u.lat != null && u.lon != null) Observer(u.lat, u.lon, 0.0) else null
    }
    var tpIndex by remember(pass.norad) { mutableStateOf(0) }
    val satPass = remember(pass) {
        SatPass(pass.norad, pass.aos, pass.los, pass.tca, pass.maxEl, pass.aosAz, pass.losAz)
    }
    val snap = remember(sat, satPass, obs, u.now, u.declinationTenthDeg, tpIndex) {
        if (sat != null && obs != null) {
            SatPointing.compute(sat, satPass, obs, u.now, u.declinationTenthDeg, tpIndex)
        } else {
            null
        }
    }
    val nextPass = remember(u.passes, pass) {
        u.passes.firstOrNull { it.norad == pass.norad && it.aos > pass.aos }
    }
    val ageDays = remember(u.satellites, pass.norad) {
        u.satellites.firstOrNull { it.norad == pass.norad }?.ageDays
    }

    Column(Modifier.verticalScroll(rememberScrollState()).testTag(if (pointingMode) "sat-pointing-view" else "sat-pass-detail")) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("sat-back-to-list")) {
                Text("Back to list")
            }
            Text(pass.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            FilterChip(!pointingMode, { onToggleMode(false) }, label = { Text("Plot") }, modifier = Modifier.testTag("sat-mode-pass"))
            FilterChip(pointingMode, { onToggleMode(true) }, label = { Text("Pointing") }, modifier = Modifier.testTag("sat-mode-pointing"))
        }

        if (snap == null) {
            Banner("Satellite elements or radio position unavailable for this pass.", modifier = Modifier.padding(top = 8.dp))
            return
        }

        if (pointingMode) {
            SatPointingContent(snap, pass)
        } else {
            SatPassDetailContent(snap, pass, sat, tpIndex, { tpIndex = it }, u.now, zone, nextPass, ageDays)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SatPassDetailContent(
    snap: SatPointSnapshot,
    pass: PassRow,
    sat: Satellite?,
    tpIndex: Int,
    onSelectTp: (Int) -> Unit,
    now: Long,
    zone: ZoneId,
    nextPass: PassRow?,
    ageDays: Long?,
) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SkyPlotCanvas(snap, Modifier.size(144.dp).testTag("sat-sky-plot"))
            Column(Modifier.weight(1f)) {
                Text(snap.countdownLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (snap.isOver) "Pass over" else snap.countdownText,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (snap.isUp) {
                    Text("Az ${snap.azDeg}\u00b0 (${snap.azCompass16})", style = MaterialTheme.typography.bodyMedium)
                    Text("El ${snap.elDeg}\u00b0", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (now < pass.tca) "Max ${pass.maxEl.roundToInt()}\u00b0 in ${SatPointing.formatCountdown(pass.tca - now)}"
                        else "Max ${pass.maxEl.roundToInt()}\u00b0 passed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!snap.isOver) {
                    Text("Max ${pass.maxEl.roundToInt()}\u00b0 at ${hhmm(pass.tca, zone)}", style = MaterialTheme.typography.bodyMedium)
                    Text("${((pass.los - pass.aos) + 30) / 60} min pass", style = MaterialTheme.typography.bodySmall)
                    Text("Rises ${snap.riseDirection8}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (pass.maxEl < 10.0) {
                        Text("Low: hard to hear", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    val tp = sat?.transponders?.getOrNull(tpIndex) ?: sat?.transponders?.firstOrNull()
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            if (sat != null && sat.transponders.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    sat.transponders.forEachIndexed { idx, t ->
                        FilterChip(tpIndex == idx, { onSelectTp(idx) }, label = { Text("${idx + 1} ${t.kind.label}") })
                    }
                }
            }
            if (snap.downCorrectedHz > 0L) {
                KeyValue("Downlink", "${if (snap.isUp) mhz4(snap.downCorrectedHz) else mhz(snap.downCorrectedHz)} MHz (${dopplerText(snap.downShiftHz)})")
            }
            if (snap.upCorrectedHz != null && snap.upShiftHz != null) {
                val toneNote = tp?.takeIf { it.toneDeci != 0 }?.let { " \u00b7 ${toneText(it.toneDeci)}" } ?: ""
                KeyValue("Uplink", "${if (snap.isUp) mhz4(snap.upCorrectedHz) else mhz(snap.upCorrectedHz)} MHz (${dopplerText(snap.upShiftHz)})$toneNote")
            } else {
                KeyValue("Uplink", "Receive only")
            }
            val modeLine = buildString {
                append(tp?.kind?.label ?: pass.kind)
                if (tp != null && tp.armDeci != 0 && !snap.isUp) append(" \u00b7 arms with ${toneText(tp.armDeci)} first")
                if (ageDays != null) append(" \u00b7 elements $ageDays d")
            }
            Text(modeLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("sat-timeline")) {
        Column(Modifier.padding(12.dp)) {
            val dur = (pass.los - pass.aos).coerceAtLeast(1L)
            val progress = ((now - pass.aos).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(hhmm(pass.aos, zone), style = MaterialTheme.typography.labelSmall)
                Text("${hhmm(pass.tca, zone)} ${pass.maxEl.roundToInt()}\u00b0", style = MaterialTheme.typography.labelSmall)
                Text(hhmm(pass.los, zone), style = MaterialTheme.typography.labelSmall)
            }
            if (nextPass != null) {
                Text(
                    "Next pass ${hhmm(nextPass.aos, zone)}, ${nextPass.maxEl.roundToInt()}\u00b0 high",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun SatPointingContent(snap: SatPointSnapshot, pass: PassRow) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("sat-point-az")) {
        Column(Modifier.padding(14.dp)) {
            Text("Azimuth \u00b7 point to", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${snap.azDeg}\u00b0", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                Text(snap.azCompass16, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(snap.azMotionText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("sat-point-el")) {
        Column(Modifier.padding(14.dp)) {
            Text("Elevation \u00b7 tilt up", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("${snap.elDeg}\u00b0", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
            Text(snap.elTrendText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
    }

    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(Modifier.weight(1f).testTag("sat-point-compass")) {
            Column(Modifier.padding(12.dp)) {
                Text("On a compass", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(snap.compassMainText, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(snap.compassSubText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Card(Modifier.weight(1f).testTag("sat-point-sun")) {
            Column(Modifier.padding(12.dp)) {
                Text("From the sun", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(snap.sunMainText, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(snap.sunSubText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (snap.downCorrectedHz > 0L) "${mhz4(snap.downCorrectedHz)} MHz" else pass.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                if (snap.isOver) "Set" else "${snap.countdownLabel.lowercase()} ${snap.countdownText}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** Polar sky plot (0, 30, 60 deg rings, N/E/S/W crosshairs, dashed future track, solid flown track, current dot). */
@Composable
private fun SkyPlotCanvas(snap: SatPointSnapshot, modifier: Modifier = Modifier) {
    val ringColor = MaterialTheme.colorScheme.outlineVariant
    val futureColor = MaterialTheme.colorScheme.onSurfaceVariant
    val activeColor = MaterialTheme.colorScheme.primary
    val riseColor = MaterialTheme.colorScheme.tertiary
    Canvas(modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = (minOf(size.width, size.height) / 2f) - 4f
        drawCircle(ringColor, r, Offset(cx, cy), style = Stroke(width = 1.5f))
        drawCircle(ringColor, r * 2f / 3f, Offset(cx, cy), style = Stroke(width = 1f))
        drawCircle(ringColor, r / 3f, Offset(cx, cy), style = Stroke(width = 1f))
        drawLine(ringColor, Offset(cx - r, cy), Offset(cx + r, cy), strokeWidth = 1f)
        drawLine(ringColor, Offset(cx, cy - r), Offset(cx, cy + r), strokeWidth = 1f)

        val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
        var prev: Pair<Float, Float>? = null
        for (pt in snap.track) {
            val cur = SatPointing.skyPlotPoint(pt.azDeg, pt.elDeg, cx, cy, r)
            val p = prev
            if (p != null) {
                if (pt.flown) {
                    drawLine(activeColor, Offset(p.first, p.second), Offset(cur.first, cur.second), strokeWidth = 3f)
                } else {
                    drawLine(futureColor, Offset(p.first, p.second), Offset(cur.first, cur.second), strokeWidth = 2f, pathEffect = dash)
                }
            }
            prev = cur
        }
        val dot = SatPointing.skyPlotPoint(snap.dotAzDeg, snap.dotElDeg, cx, cy, r)
        drawCircle(if (snap.isUp) activeColor else riseColor, 6f, Offset(dot.first, dot.second))
    }
}
