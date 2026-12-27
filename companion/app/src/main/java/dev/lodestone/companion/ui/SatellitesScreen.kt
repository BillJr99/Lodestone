// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.protocol.SatPointSnapshot
import dev.lodestone.companion.protocol.SatPointing
import dev.lodestone.companion.sat.*
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val CLOCK = DateTimeFormatter.ofPattern("EEE HH:mm")

private fun local(unix: Long, zone: ZoneId): String = CLOCK.withZone(zone).format(Instant.ofEpochSecond(unix))

/**
 * Satellites (receive-only planning; nothing here transmits): fresh orbits from CelesTrak and live transmitter data from
 * SatNOGS DB, the passes over the radio's position, and the subset sent to the radio's satellite list (MENU 0 3 6).
 */
@Composable
fun SatellitesScreen(u: SatUi, c: ConnectionUi, a: AppActions, zone: ZoneId = ZoneId.systemDefault()) {
    var filterNorad by remember { mutableStateOf<Int?>(null) }
    var selectedPass by remember { mutableStateOf<PassRow?>(null) }
    var pointingMode by remember { mutableStateOf(false) }

    val openPass = selectedPass
    if (openPass != null) {
        SatPassAndPointingView(
            u = u,
            pass = openPass,
            zone = zone,
            pointingMode = pointingMode,
            onToggleMode = { pointingMode = it },
            onBack = { selectedPass = null; pointingMode = false },
        )
        return
    }

    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-satellites")) {
        Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                KeyValue("Orbits", if (u.elementsCount == 0) "none yet" else "${u.elementsCount} from ${u.elementsSource ?: "CelesTrak"}" + (u.elementsAt?.let { ", ${Format.ago((u.now - it).coerceAtLeast(0))}" } ?: ""))
                KeyValue("Transmitters", if (u.transmittersCount == 0) "none yet" else "${u.transmittersCount} satellites from SatNOGS DB" + (u.transmittersAt?.let { ", ${Format.ago((u.now - it).coerceAtLeast(0))}" } ?: ""))
                KeyValue("Usable on this radio", "${u.usable} (2 m and 70 cm FM, APRS, beacons)")
                KeyValue("Position", if (u.lat != null && u.lon != null) String.format(java.util.Locale.ROOT, "%.2f, %.2f (the radio's)", u.lat, u.lon) else "not known")
            }
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = a::satRefresh, enabled = !u.busy, modifier = Modifier.testTag("sat-refresh")) { Text(if (u.busy) "Refreshing..." else "Refresh") }
            OutlinedButton(onClick = a::satImport, enabled = !u.busy, modifier = Modifier.testTag("sat-import")) { Text("Import a .tle file") }
        }
        Text("Refresh downloads CelesTrak's amateur orbits and SatNOGS DB's transmitters, only when you tap it. Offline, the last good data stays in use.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        u.message?.let { Banner(it, modifier = Modifier.padding(top = 8.dp).testTag("sat-message")) }
        u.lastError?.let { Banner("Last refresh: $it. Using the last good data.", bad = true, modifier = Modifier.padding(top = 8.dp).testTag("sat-offline")) }

        SectionTitle("Send to the radio")
        var count by remember(u.params.maxCount) { mutableStateOf(u.params.maxCount.toFloat()) }
        Text("At most ${count.roundToInt()} satellites (the radio holds ${SatSubset.RADIO_MAX})", style = MaterialTheme.typography.bodyMedium)
        Slider(count, { count = it }, valueRange = 1f..SatSubset.RADIO_MAX.toFloat(), onValueChangeFinished = { a.satParams(u.params.copy(maxCount = count.roundToInt())) })
        if (u.reason.isNotEmpty()) Text(u.reason, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("sat-reason"))
        val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
        Button(onClick = a::satSync, enabled = ready && !u.syncing && u.chosen.isNotEmpty(), modifier = Modifier.padding(top = 8.dp).testTag("sat-sync")) {
            Text("Send ${u.chosen.size} satellites to the radio")
        }
        if (!ready) Text(when {
            c.stage == Stage.Ready && c.mode == LinkMode.Kiss -> "KISS mode is on: satellites go over Link mode only."
            c.stage == Stage.Ready && c.mode == LinkMode.Cat -> "CAT mode is on: satellites go over Link mode only."
            else -> "Connect to the radio (More, Connect) to send."
        },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        u.syncProgress?.let { (done, total) -> if (u.syncing) LinearProgressIndicator(progress = { done.toFloat() / total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) }
        u.syncStatus?.let { Banner(it, modifier = Modifier.padding(top = 8.dp).testTag("sat-sync-status")) }

        SectionTitle("Next passes")
        val filteredPasses = remember(u.passes, filterNorad) {
            if (filterNorad == null) u.passes else u.passes.filter { it.norad == filterNorad }
        }
        val filterSats = remember(u.passes) { u.passes.distinctBy { it.norad }.map { it.norad to it.name } }
        val maxAge = remember(u.satellites) { u.satellites.maxOfOrNull { it.ageDays } }
        if (u.lat != null && u.passes.isNotEmpty()) {
            val headerLabel = if (filterNorad == null) {
                "${filteredPasses.size} passes in ${u.params.spanH} h"
            } else {
                val nm = filterSats.firstOrNull { it.first == filterNorad }?.second ?: "$filterNorad"
                "$nm \u00b7 ${filteredPasses.size} passes"
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(headerLabel, modifier = Modifier.testTag("sat-pass-header"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (maxAge != null) Text("Elements $maxAge d", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (filterSats.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(filterNorad == null, { filterNorad = null }, label = { Text("All") }, modifier = Modifier.testTag("sat-filter-all"))
                    filterSats.forEach { (norad, name) ->
                        FilterChip(filterNorad == norad, { filterNorad = if (filterNorad == norad) null else norad }, label = { Text(name) }, modifier = Modifier.testTag("sat-filter-$norad"))
                    }
                }
            }
        }
        if (u.lat == null) Banner("Passes are worked out from the radio's position. Connect to a radio with a GPS fix (or a fixed position).", modifier = Modifier.padding(top = 4.dp))
        else if (filteredPasses.isEmpty()) Text("No passes in the next ${u.params.spanH} hours above ${u.params.minEl.toInt()} degrees.", modifier = Modifier.testTag("sat-no-passes"))
        filteredPasses.forEach { p ->
            val isUp = p.aos <= u.now && u.now < p.los
            Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable { selectedPass = p; pointingMode = false }.testTag("pass-${p.norad}-${p.aos}"),
                colors = CardDefaults.cardColors(containerColor = if (isUp) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (isUp) Text("UP ${SatPointing.formatCountdown(p.los - u.now)}  ", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Text("${p.maxEl.roundToInt()} deg", fontWeight = FontWeight.Bold)
                    }
                    Text("${local(p.aos, zone)} to ${local(p.los, zone)} (${p.los.minus(p.aos) / 60} min), rises ${compass16(p.aosAz)}, sets ${compass16(p.losAz)}",
                        style = MaterialTheme.typography.bodySmall)
                    if (p.maxEl < 10.0) {
                        Text("Low: hard to hear", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    p.downHz?.let { d ->
                        Text("${p.kind}: ${mhz(d)} down" + (p.upHz?.let { ", ${mhz(it)} up" } ?: "") + (if (p.toneDeci != 0) ", ${toneText(p.toneDeci)}" else "") +
                            (if (p.dopplerAosHz != null && p.dopplerLosHz != null) ", Doppler ${dopplerText(p.dopplerAosHz)} at rise, ${dopplerText(p.dopplerLosHz)} at set" else ""),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        SectionTitle("Satellites")
        if (u.satellites.isEmpty()) Text("No usable satellites yet: tap Refresh, or import a .tle file.", modifier = Modifier.testTag("sat-empty"))
        u.satellites.forEach { s ->
            Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("sat-${s.norad}"),
                colors = CardDefaults.cardColors(containerColor = if (s.onRadio) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${s.name}  (${s.norad})", style = MaterialTheme.typography.titleSmall)
                        s.transponders.forEach { t -> Text(tpText(t), style = MaterialTheme.typography.bodySmall) }
                        Text("${s.source}; elements ${s.ageDays} d old" + if (s.onRadio) "; chosen for the radio" else "",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilterChip(s.pinned, { a.satTogglePin(s.norad) }, label = { Text(if (s.pinned) "Pinned" else "Pin") }, modifier = Modifier.testTag("pin-${s.norad}"))
                }
            }
        }

        SectionTitle("Your own entries")
        Text("An entry replaces SatNOGS's transponders for that catalogue number (for example a new arming tone). 2 m and 70 cm only.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        u.custom.forEach { e ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${e.name ?: e.norad}: " + e.transponders.joinToString("; ") { tpText(it) }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { a.satRemoveCustom(e.norad) }) { Text("Remove") }
            }
        }
        CustomEntryForm(a)

        SectionTitle("Credits")
        Text(SatCredits.TEXT, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("sat-credits"))
        Spacer(Modifier.height(16.dp))
    }
}

/** A small form for one custom transponder; the parsing is [CustomForm.parse], so the rules are unit tested. */
@Composable
private fun CustomEntryForm(a: AppActions) {
    var norad by remember { mutableStateOf("") }
    var up by remember { mutableStateOf("") }
    var down by remember { mutableStateOf("") }
    var tone by remember { mutableStateOf("") }
    var arm by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(TpKind.Voice) }
    var error by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(norad, { norad = it.trim() }, label = { Text("NORAD") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(down, { down = it.trim() }, label = { Text("Down MHz") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(up, { up = it.trim() }, label = { Text("Up MHz") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(tone, { tone = it.trim() }, label = { Text("Tone Hz") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(arm, { arm = it.trim() }, label = { Text("Arm Hz") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        TpKind.entries.forEach { k -> FilterChip(kind == k, { kind = k }, label = { Text(k.label) }) }
        Button(onClick = {
            CustomForm.parse(norad, up, down, tone, arm, kind).fold({ a.satAddCustom(it); error = null; norad = ""; up = ""; down = ""; tone = ""; arm = "" }, { error = it.message })
        }, modifier = Modifier.testTag("sat-add-custom")) { Text("Add") }
    }
    error?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 4.dp)) }
}

/** The custom entry form's rules. */
object CustomForm {
    fun parse(norad: String, up: String, down: String, tone: String, arm: String, kind: TpKind): Result<CustomEntry> {
        fun bad(m: String) = Result.failure<CustomEntry>(IllegalArgumentException(m))
        val id = norad.toIntOrNull()?.takeIf { it in 1..999_999_999 } ?: return bad("Enter the satellite's NORAD catalogue number.")
        val d = down.toDoubleOrNull()?.let { Math.round(it * 1e6) } ?: return bad("Enter the downlink in MHz.")
        val u = if (up.isBlank()) 0L else up.toDoubleOrNull()?.let { Math.round(it * 1e6) } ?: return bad("The uplink is a frequency in MHz, or empty for receive only.")
        fun tenths(s: String): Int? = if (s.isBlank()) 0 else s.toDoubleOrNull()?.let { Math.round(it * 10).toInt() }?.takeIf { it in 0..2541 }
        val t = tenths(tone) ?: return bad("The access tone is 0 to 254.1 Hz, or empty.")
        val r = tenths(arm) ?: return bad("The arming tone is 0 to 254.1 Hz, or empty.")
        if (kind == TpKind.Beacon && u != 0L) return bad("A beacon is receive only: leave the uplink empty.")
        val tp = Transponder(u, d, t, r, kind, "custom")
        if (!tp.inBand) return bad("2 m (144-148 MHz) and 70 cm (430-440 MHz) only.")
        return Result.success(CustomEntry(id, null, listOf(tp)))
    }
}
