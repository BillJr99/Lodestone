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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.Format
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * Local zone (the radio's `MENU 0 2 5`): the channels nearest the phone's own location, within 50 km, nearest
 * first. The fix is read once on request and never stored, logged or sent to the radio; channels without a
 * position on the radio are left out.
 */
@Composable
fun LocalZoneScreen(ui: ChannelsUi, c: ConnectionUi, a: AppActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-local-zone")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read the local zone.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Text("Local zone", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "The channels nearest your phone's location, within 50 km, nearest first. The phone's coarse fix is " +
                "used once and is not stored, not uploaded and not sent to the radio.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        Button(
            onClick = a::localZoneLocate,
            enabled = !ui.localLocating,
            modifier = Modifier.testTag("local-zone-locate"),
        ) { Text(if (ui.localLocating) "Finding your location" else "Find near me") }
        ui.localMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (ui.localError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 8.dp).testTag("local-zone-message"),
            )
        }
        LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(ui.localChannels) { ch ->
                Row(Modifier.fillMaxWidth().testTag("local-zone-${ch.number + 1}")) {
                    Text("${ch.number + 1}", fontFamily = Mono, modifier = Modifier.padding(end = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(ch.name.ifBlank { "(no name)" }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(Format.frequency(ch.freq10Hz), fontFamily = Mono, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
