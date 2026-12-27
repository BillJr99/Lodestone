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
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.ChannelPacks
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * Channel packs (the radio's `MENU 0 2 7`): load Calling, Airband, Marine or US CB into the radio's free
 * channel numbers. The phone generates the records; the radio keeps only its write guard. Nothing tunes a slot
 * or transmits, and the Airband, Marine and CB packs are receive-only.
 */
@Composable
fun ChannelPacksScreen(ui: ChannelsUi, c: ConnectionUi, a: AppActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("screen-channel-packs")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to load a channel pack.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Text("Channel packs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Load a built-in US pack into the radio's free channel numbers. Airband, Marine and US CB are " +
                "receive-only. Nothing here tunes a slot or transmits.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        LazyColumn(Modifier.weight(1f).testTag("channel-packs-list"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ChannelPacks.all) { pack ->
                Card(Modifier.fillMaxWidth().testTag("pack-${pack.id.name}")) {
                    Column(Modifier.padding(14.dp)) {
                        Text("${pack.id.label} (${pack.rows.size})", style = MaterialTheme.typography.titleSmall)
                        Text(
                            pack.id.note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                        )
                        Button(
                            onClick = { a.loadChannelPack(pack.id.ordinal) },
                            enabled = !ui.packsBusy,
                            modifier = Modifier.testTag("pack-load-${pack.id.name}"),
                        ) { Text(if (ui.packsBusy) "Loading…" else "Load into free numbers") }
                    }
                }
            }
        }
        ui.packsMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (ui.packsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 8.dp).testTag("channel-packs-message"),
            )
        }
    }
}
