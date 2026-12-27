// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.sonde.SondeFix
import java.util.Locale

/** The M10 radiosonde fixes the app has decoded from audio. */
data class RadiosondeUi(
    val listening: Boolean = false,
    val fixes: List<SondeFix> = emptyList(),
    val inputName: String? = null,
    val error: String? = null,
)

/**
 * M10 radiosonde decode (the radio's `MENU 0 4 5`): the phone hears the sonde's 9615-baud GFSK through its
 * microphone or a USB-C adapter, receive only; nothing is stored. DFM and RS41 are follow-ups.
 */
@Composable
fun RadiosondeScreen(ui: RadiosondeUi, a: AppActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-radiosonde")) {
        Text("M10 radiosonde", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Receive-only. The phone hears the sonde through its microphone or a USB-C audio adapter; " +
                "nothing is stored and nothing is transmitted.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Listen", Modifier.weight(1f))
            Switch(checked = ui.listening, onCheckedChange = a::radiosondeListen, modifier = Modifier.testTag("radiosonde-listen"))
        }
        ui.inputName?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        ui.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("radiosonde-error")) }
        if (ui.fixes.isEmpty()) {
            Text(
                "No M10 frame decoded yet. Point the antenna at the sonde and turn on Listen.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp).testTag("radiosonde-empty"),
            )
        }
        LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ui.fixes) { fix ->
                val coords = fix.coordinates
                Card(Modifier.fillMaxWidth().testTag("radiosonde-fix")) {
                    Column(Modifier.padding(14.dp)) {
                        Text(
                            coords?.let { (lat, lon) ->
                                String.format(Locale.US, "%.5f, %.5f", lat / 1e7, lon / 1e7)
                            } ?: "Invalid position",
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            (if (fix.altCm > 0) "  alt ${fix.altCm / 100} m" else "") +
                                (if (fix.checksumOk) "  checksum ok" else "  checksum failed"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
