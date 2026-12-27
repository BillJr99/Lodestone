// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.guide.ShortwaveGuide
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.protocol.ProbeResults
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import java.time.Instant
import java.time.ZoneOffset

/** Minutes from 00:00 UTC right now; a parameter so a test can pin the clock. */
fun utcMinuteNow(): Int {
    val now = Instant.now().atZone(ZoneOffset.UTC)
    return now.hour * 60 + now.minute
}

/**
 * The shortwave guide (More, Shortwave guide): the likely station on the radio's current frequency.
 * The table is the built-in WWV/WWVH rows plus a user CSV; nothing is downloaded. The frequency is the
 * radio's own counter readback, read only. Open Frequency counter (MENU 0 3 2) on the radio and its
 * reading appears here.
 */
@Composable
fun ShortwaveGuideScreen(ui: AppUiState, a: AppActions, nowMinute: Int = utcMinuteNow()) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-shortwave-guide")) {
        if (ui.connection.stage != Stage.Ready || ui.connection.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read its frequency counter.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Text("Shortwave guide", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "The likely station on the radio's current frequency. The built-in rows are only the US time " +
                "stations WWV and WWVH; add your own CSV (freq_khz, start_utc_hhmm, end_utc_hhmm, station). " +
                "The radio's counter is read, never used to tune.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        val counter = ProbeResults.counter(ui.screenLines)
        val freq10Hz = counter?.takeIf { it.freq10Hz > 0 }?.freq10Hz
        KeyValue(
            "Counter frequency",
            counter?.let { if (it.freq10Hz == 0L) "Listening..." else Format.frequency(it.freq10Hz) + " MHz" }
                ?: "No counter reading",
            modifier = Modifier.testTag("guide-frequency"),
        )
        val rows = ShortwaveGuide.BUILTIN + ui.guide.userRows
        val match = freq10Hz?.let { ShortwaveGuide.match10Hz(rows, it, nowMinute) }
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Likely station", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Text(
                match?.station ?: "No station within ${ShortwaveGuide.TOLERANCE_KHZ} kHz in its time window",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.testTag("guide-match"),
            )
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = a::pickGuideCsv, modifier = Modifier.testTag("guide-import")) { Text("Import CSV") }
            Button(
                onClick = a::clearGuideCsv,
                enabled = ui.guide.userRows.isNotEmpty(),
                modifier = Modifier.testTag("guide-clear"),
            ) { Text("Clear") }
        }
        ui.guide.fileName?.let { KeyValue("CSV", it, modifier = Modifier.testTag("guide-file")) }
        if (ui.guide.userRows.isNotEmpty()) KeyValue("Your rows", "${ui.guide.userRows.size}")
        if (ui.guide.truncated) {
            Text(
                "The CSV was truncated at ${ShortwaveGuide.MAX_ROWS} rows.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp).testTag("guide-truncated"),
            )
        }
        if (ui.guide.badRows > 0) {
            Text(
                "${ui.guide.badRows} row(s) were refused.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp).testTag("guide-bad"),
            )
        }
        val shownProblems = ui.guide.problems.take(ShortwaveGuide.MAX_PROBLEMS)
        val hiddenProblems = ui.guide.problems.size - shownProblems.size
        shownProblems.forEachIndexed { i, p ->
            Text(
                p,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp).testTag("guide-problem-$i"),
            )
        }
        if (hiddenProblems > 0) {
            Text(
                "$hiddenProblems more problem(s) not shown.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp).testTag("guide-problems-more"),
            )
        }
        SectionTitle("Stations")
        for ((index, row) in rows.withIndex()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("guide-row-$index-${row.station}-${row.freqKhz}")) {
                Text(row.station, fontFamily = Mono, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 12.dp))
                Text("${row.freqKhz} kHz", fontFamily = Mono, modifier = Modifier.weight(1f))
                Text("${hhmm(row.startMin)}-${hhmm(row.endMin)}", fontFamily = Mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            "Read only: the app never keys or tunes the radio.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
        )
    }
}

/** `HHMM` for a minute-of-day, for the station list. */
private fun hhmm(minute: Int): String = "%02d%02d".format(minute / 60, minute % 60)
