// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.Station
import dev.lodestone.companion.protocol.homeSlotStatus

/** The **More, Home status** screen: the widget over the last Link state held by the UI. */
@Composable
fun HomeStatusScreen(radio: RadioState?, stations: List<Station>) {
    Column(Modifier.testTag("screen-home-status")) { HomeSlotWidget(radio, stations) }
}

/**
 * Home-screen widget (lode-slim-34): the active slot's frequency and the last
 * heard station, read from the last Link state already held by the UI. Display
 * only: it takes no actions, so it can never key the radio.
 */
@Composable
fun HomeSlotWidget(radio: RadioState?, stations: List<Station>) {
    val status = remember(radio, stations) { homeSlotStatus(radio, stations) }
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("home-slot"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(status.slotLine, style = MaterialTheme.typography.titleSmall)
            Text(
                status.heardLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
