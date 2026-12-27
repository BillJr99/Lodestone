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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.outlook.BandOutlook
import dev.lodestone.companion.outlook.BandRating
import java.util.Locale

/** The HF outlook page state: the last fetched indices, their per-band ratings, and fetch status. */
data class OutlookUi(
    val bands: List<BandOutlook> = emptyList(),
    val flux: Int? = null,
    val aIndex: Int? = null,
    val kIndex: Double? = null,
    val updatedAt: String? = null,
    val fetching: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
)

/**
 * HF band outlook from NOAA SWPC Geophysical Alert Messages (wwv.txt), fetched
 * only when the operator taps Refresh and cached on the phone. Receive-only:
 * the app opens no connection except that one fetch, and the per-band ratings
 * are a rough estimate, not a forecast.
 */
@Composable
fun OutlookScreen(ui: OutlookUi, a: AppActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-outlook")) {
        Text("HF outlook", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "A rough estimate from the latest solar flux and A/K indices, not a forecast. " +
                "The phone fetches a new report only when you tap Refresh; offline it keeps the last one.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (ui.flux == null) "No report yet."
                else String.format(Locale.US, "Flux %d   A %d   K %.2f", ui.flux, ui.aIndex, ui.kIndex),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Button(onClick = a::outlookRefresh, enabled = !ui.fetching, modifier = Modifier.testTag("outlook-refresh")) {
                Text(if (ui.fetching) "Fetching..." else "Refresh")
            }
        }
        ui.updatedAt?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ui.message?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (ui.messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(if (ui.messageIsError) "outlook-error" else "outlook-message"),
            )
        }
        if (ui.bands.isEmpty()) {
            Text(
                "No band ratings yet. Tap Refresh with a data connection to fetch the latest indices.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
        LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ui.bands) { band ->
                Row(Modifier.fillMaxWidth().testTag("outlook-band"), verticalAlignment = Alignment.CenterVertically) {
                    Text(band.band, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                    Text(
                        when (band.rating) {
                            BandRating.GOOD -> "Good"
                            BandRating.FAIR -> "Fair"
                            BandRating.POOR -> "Poor"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
