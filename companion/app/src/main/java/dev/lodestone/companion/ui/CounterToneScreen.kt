// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.protocol.ProbeResults
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * The radio's frequency counter and tone-search results, read from its screen as the UI readback
 * sends it (`counter` and `tsearch` lines, LINK-19). The radio measures; this page only reads.
 * Open Frequency counter (MENU 0 3 2) or Tone search (MENU 0 3 5) on the radio and the result
 * appears here.
 */
@Composable
fun CounterToneScreen(u: AppUiState, a: AppActions) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-counter-tone")) {
        if (u.connection.stage != Stage.Ready || u.connection.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read its counter and tone search.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { a.refreshScreen() }, modifier = Modifier.testTag("counter-tone-refresh")) { Text("Refresh") }
        }
        val lines = u.screenLines
        val counter = ProbeResults.counter(lines)
        val tone = ProbeResults.toneSearch(lines)
        if (counter != null) {
            SectionTitle("Frequency counter")
            KeyValue(
                "Frequency",
                if (counter.freq10Hz == 0L) "Listening..." else Format.frequency(counter.freq10Hz) + " MHz",
                modifier = Modifier.testTag("counter-frequency"),
            )
            KeyValue("Signal", counter.signal.ifBlank { "-" })
            KeyValue("Meter", "${counter.meter}")
            KeyValue("State", when {
                counter.hold -> "Held"
                counter.live -> "Live"
                else -> "Last reading"
            })
        }
        if (tone != null) {
            SectionTitle("Tone search")
            KeyValue("Slot", tone.slot, modifier = Modifier.testTag("tone-slot"))
            KeyValue("Found", tone.found.ifBlank { "Searching" }, modifier = Modifier.testTag("tone-found"))
            KeyValue("Squelch", if (tone.open) "Open" else "Closed")
            KeyValue("Signal", tone.signal.ifBlank { "-" })
            KeyValue("TX tone", if (tone.askTx) "Asking" else "Not asked")
            if (tone.hits.isNotEmpty()) KeyValue("Last hits", tone.hits.joinToString(", "))
        }
        if (counter == null && tone == null) {
            Text(
                "Open Frequency counter (MENU 0 3 2) or Tone search (MENU 0 3 5) on the radio; its result appears here.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp).testTag("counter-tone-empty"),
            )
        }
        Text(
            "Read only: the app never keys or tunes the radio.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
