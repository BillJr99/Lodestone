// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage

/**
 * The nearby airports screen: one foreground coarse fix on request, the nearest five inside 25 miles, a pick, a
 * confirm, then the receive-only channel write. Nothing here transmits, flashes or tunes a slot, and the fix is
 * never stored, logged or sent to the radio.
 */
@Composable
fun AirportFreqsScreen(ui: AirportUi, c: ConnectionUi, a: AppActions) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("screen-airports")) {
        if (c.stage != Stage.Ready) Banner("Connect to a radio (More, Connect) to write airport frequencies to it.", modifier = Modifier.padding(top = 12.dp))
        Text("Nearby airports", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "The phone's coarse location is used once, when you ask, to list nearby airports. It is not stored, " +
                "not uploaded, and not sent to the radio. The list comes from an offline public-domain extract and " +
                "can be wrong: check a frequency before you rely on it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        Button(onClick = { a.airportLocate() }, enabled = !ui.locating, modifier = Modifier.testTag("airport-locate")) {
            Text(if (ui.locating) "Finding your location" else "Find airports near me")
        }
        ui.written?.let {
            Text(it, modifier = Modifier.padding(top = 8.dp), color = if (ui.error) Ink.Bad else Ink.Good, style = MaterialTheme.typography.bodySmall)
        }
        ui.message?.let {
            Text(it, modifier = Modifier.padding(top = 8.dp), color = if (ui.error) Ink.Bad else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
        }
        ui.nearby.forEach { ap ->
            Card(
                Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable { a.airportPick(ap) },
                colors = CardDefaults.cardColors(containerColor = if (ui.picked?.ident == ap.ident) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(ap.ident, fontFamily = Mono, fontWeight = FontWeight.Bold)
                        Text("${ap.name} (${"%1.1f".format(ap.miles)} mi)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (ui.picked?.ident == ap.ident) Text("Picked", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        ui.reading?.let { (done, total) ->
            Text("Reading the radio's channels: ${if (total == 0) "starting" else "$done of $total"}.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        ui.confirmed?.let { cf ->
            Spacer(Modifier.height(12.dp))
            Text("Confirmed: ${cf.ident}, ${cf.name} (${"%1.1f".format(cf.miles)} mi)", style = MaterialTheme.typography.titleSmall)
            Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("airport-confirmed")) {
                cf.rows.forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        // A row that has not been written yet shows no number: the lowest free ones are only known then.
                        Text(if (row.number < 0) "-" else "${row.number + 1}", fontFamily = Mono, modifier = Modifier.width(44.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(row.kind, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text(Format.frequency(row.freq10Hz), fontFamily = Mono, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Text(
                "The channels take the radio's lowest free numbers; nothing is written until you confirm.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { a.airportCancel() }, enabled = !ui.busy, modifier = Modifier.testTag("airport-cancel")) { Text("Cancel") }
                Button(onClick = { a.airportConfirm() }, enabled = cf.rows.isNotEmpty() && !ui.busy, modifier = Modifier.testTag("airport-confirm")) {
                    Text(if (ui.busy) "Writing" else "Write these channels")
                }
            }
        }
        Text(
            "Frequency data: OurAirports / David Megginson, public domain, no accuracy guarantee.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
        )
    }
}
