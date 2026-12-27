// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.Eibi
import dev.lodestone.companion.data.EibiResult
import dev.lodestone.companion.data.EibiStation
import dev.lodestone.companion.data.EibiDays
import dev.lodestone.companion.data.Khz
import dev.lodestone.companion.protocol.RadioState

/** The shortwave schedule page's state: the season file, the tuned frequency, and the download or import result. */
data class EibiUi(
    val parsed: EibiResult = EibiResult(),
    /** The radio's tuned slot, or null when the app is not connected to a radio. */
    val radio: RadioState? = null,
    /** The frequency the owner typed, in kHz; it overrides the radio's slot while it is set. */
    val manualKhz: Khz? = null,
    /** What the owner has typed in the frequency box, so a cleared lookup keeps the text. */
    val manualText: String = "",
    val query: String = "",
    val busy: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
    val overHttp: Boolean = false,
    /** Seconds since the epoch, bumped by the view model so the UTC readout and the listings stay current. */
    val clockTick: Long = System.currentTimeMillis() / 1000,
    /** The season file on the phone, as a name for the screen ("Winter 2026/2027"). */
    val seasonName: String? = null,
    /** The season file's own name ("sked-B26.csv"), so the screen can say when its season is over. */
    val seasonFile: String? = null,
    /** When the season file was downloaded, in seconds since the epoch. */
    val downloadedAt: Long? = null,
)

/**
 * Who the EiBi season file lists for the tuned frequency. Receive only: nothing here keys or tunes the radio.
 * The listing is a schedule, not a proof of what is on the air, and the screen says so.
 */
@Composable
fun EibiScreen(ui: EibiUi, a: AppActions) {
    val file = ui.parsed
    // The screen keeps its own UTC clock; the view model bumps it, so the readout and the listings stay current.
    LaunchedEffect(ui.parsed) { a.eibiTick() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-eibi")) {
        Text("Shortwave schedule", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "EiBi lists who plans to broadcast on a frequency. A listing is not proof of who you hear: " +
                "propagation, faults and schedule changes can all disagree with it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp).testTag("eibi-not-proof"),
        )
        Text(
            "Schedule data: EiBi, Eike Bierwirth (eibispace.de). Listings are free to use, copy and distribute.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp).testTag("eibi-credit"),
        )

        val seasonOver = ui.seasonFile != null && Eibi.seasonFile(ui.clockTick) != ui.seasonFile
        if (file.stations.isNotEmpty()) {
            KeyValue("Listings on the phone", "${file.stations.size}")
            if (file.skipped > 0) KeyValue("Lines skipped", "${file.skipped}")
            ui.seasonName?.let { KeyValue("Season", it) }
            ui.downloadedAt?.let { KeyValue("Downloaded", java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneOffset.UTC).toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " UTC") }
            if (seasonOver) {
                Banner(
                    "This file's season (${ui.seasonName ?: "on the phone"}) is over. Update it for the current season.",
                    modifier = Modifier.padding(top = 8.dp).testTag("eibi-season-over"),
                )
            }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = a::eibiDownload, enabled = !ui.busy, modifier = Modifier.testTag("eibi-update")) {
                    Text(if (ui.busy) "Downloading..." else "Update")
                }
                OutlinedButton(onClick = a::eibiPickFile, enabled = !ui.busy, modifier = Modifier.testTag("eibi-import")) { Text("Import") }
                OutlinedButton(onClick = a::eibiRemove, modifier = Modifier.testTag("eibi-remove")) { Text("Remove") }
            }
            ui.message?.let { Banner(it, bad = ui.error, modifier = Modifier.padding(top = 8.dp).testTag("eibi-message")) }
        } else {
            Text("No season file on the phone.", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp).testTag("eibi-empty"))
            Text(
                "Import an EiBi season file (sked-Xzz.csv from eibispace.de) from the phone's storage, or tap Download. " +
                    "No schedule ships with the app.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = a::eibiDownload, enabled = !ui.busy, modifier = Modifier.testTag("eibi-download")) {
                    Text(if (ui.busy) "Downloading..." else "Download")
                }
                OutlinedButton(onClick = a::eibiPickFile, enabled = !ui.busy, modifier = Modifier.testTag("eibi-import")) {
                    Text("Import a file")
                }
            }
            ui.message?.let { Banner(it, bad = ui.error, modifier = Modifier.padding(top = 8.dp).testTag("eibi-message")) }
            return@Column
        }

        if (ui.overHttp) {
            Banner(
                "This season file came over plain HTTP, not HTTPS: the site's certificate does not match its address. " +
                    "The schedule crossed the network without encryption.",
                modifier = Modifier.padding(top = 8.dp).testTag("eibi-http"),
            )
        }

        val tuned: Khz? = ui.manualKhz ?: ui.radio?.let { it.slots.getOrNull(it.activeSlot)?.let { s -> Khz.of10Hz(s.freq10Hz) } }
        // The screen's own clock, in UTC: a listing's day and time range are read in UTC.
        val date = remember(ui.clockTick) { java.time.Instant.ofEpochSecond(ui.clockTick).atZone(java.time.ZoneOffset.UTC).toLocalDateTime() }
        KeyValue("Tuned", if (tuned == null) "no radio" else "$tuned kHz")
        KeyValue("UTC now", "%02d:%02d:%02d  %04d-%02d-%02d".format(date.hour, date.minute, date.second, date.year, date.monthValue, date.dayOfMonth))

        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                ui.query, { a.eibiSearch(it) }, label = { Text("Search") }, singleLine = true,
                modifier = Modifier.weight(1f).testTag("eibi-search"),
            )
            if (ui.manualKhz != null) {
                TextButton(onClick = a::eibiClearManual, modifier = Modifier.padding(start = 8.dp).testTag("eibi-clear-manual")) { Text("Radio") }
            }
        }

        if (ui.query.isNotBlank()) {
            val hits = Eibi.search(file, ui.query)
            Text("${hits.size} match${if (hits.size == 1) "" else "es"}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(hits) { s -> StationRow(s, null) }
            }
            return@Column
        }

        if (tuned == null) {
            Banner(
                "Connect to a radio to read its tuned frequency, or type one in kHz to look it up.",
                modifier = Modifier.padding(top = 8.dp),
            )
            OutlinedTextField(
                ui.manualText, { a.eibiManualText(it) }, label = { Text("Frequency (kHz)") }, singleLine = true,
                modifier = Modifier.padding(top = 8.dp).testTag("eibi-manual"),
            )
            Button(
                { a.eibiSetManual() },
                enabled = ui.manualText.let { Khz.parse(it)?.khz?.let { k -> k in 10.0..30_000.0 } } == true,
                modifier = Modifier.padding(top = 4.dp).testTag("eibi-manual-go"),
            ) { Text("Look up") }
            return@Column
        }

        val near = Eibi.nearby(file, tuned, date)
        val next = Eibi.next(file, tuned, date)
        LazyColumn(Modifier.weight(1f)) {
            item { SectionTitle("On the frequency (within ${Eibi.NEAR_KHZ.toInt()} kHz)") }
            if (near.isEmpty()) {
                item { Text("No listing for this frequency at this time.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp)) }
            } else {
                items(near) { hit -> StationRow(hit.station, hit.distanceKhz) }
            }
            if (next.isNotEmpty()) {
                item { SectionTitle("Next, within ${Eibi.NEXT_MINUTES} min") }
                items(next) { hit -> StationRow(hit.station, null, startsInMin(date, hit.startsAtSec)) }
            }
            val irregular = file.uncertain.filter { kotlin.math.abs(tuned.distanceFrom(it.khz)) <= Eibi.NEAR_KHZ }
            if (irregular.isNotEmpty()) {
                item { SectionTitle("Irregular (${irregular.size})") }
                items(irregular) { s ->
                    Text(
                        "${s.station}: ${s.dayToken}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StationRow(s: EibiStation, distanceKhz: Double?, startsInMin: Long? = null) {
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(s.station, style = MaterialTheme.typography.titleSmall)
                if (distanceKhz != null) {
                    Text(
                        "%+.1f kHz".format(distanceKhz),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                "${s.khz} kHz   ${hhmm(s.startMin)}-${hhmm(s.endMin)} UTC   ${s.language}   ${s.target}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                buildString {
                    append(if (s.site.isEmpty()) "site not given" else "site ${s.site}")
                    if (startsInMin != null) append("   starts in $startsInMin min")
                    val days = s.days as? EibiDays.Weekdays
                    if (days != null && days.days.isNotEmpty()) append("   ").append(daysText(days.days))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("eibi-row-site"),
            )
        }
    }
}

private fun hhmm(min: Int) = "%02d:%02d".format(min / 60, min % 60)

private fun daysText(days: List<Int>): String {
    val names = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
    return days.joinToString(" ") { names[it - 1] }
}

private fun startsInMin(now: java.time.LocalDateTime, startSec: Long): Long {
    val sec = now.hour * 3_600L + now.minute * 60L + now.second
    return ((startSec - sec) + 59) / 60
}
