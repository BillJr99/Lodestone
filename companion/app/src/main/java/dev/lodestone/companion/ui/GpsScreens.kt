// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.Geo
import dev.lodestone.companion.protocol.GpsWaypoint
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun GpsPositionScreen(
    radio: RadioState?,
    waypoints: List<GpsWaypoint>,
    connection: ConnectionUi? = null,
    loading: Boolean = false,
    error: String? = null,
    onRefresh: () -> Unit = {},
) {
    val fix = radio?.takeIf { it.gps == 2 }?.let { state ->
        if (state.latitude != null && state.longitude != null) state.latitude to state.longitude else null
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen-gps-position"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (connection != null && (connection.stage != Stage.Ready || connection.mode != LinkMode.Link)) {
            Banner("Connect to a radio in Link mode to read its GPS data.")
        }
        Text("Radio GPS", style = MaterialTheme.typography.titleLarge)
        Text(radio?.gpsName ?: "not connected", modifier = Modifier.testTag("gps-status"))
        radio?.let { Text("${it.satellites} satellites visible") }
        if (fix != null) {
            Text("${degrees(fix.first)}, ${degrees(fix.second)}", modifier = Modifier.testTag("gps-coordinates"))
            waypoints.minByOrNull { Geo.distanceKm(fix.first, fix.second, it.latitude, it.longitude) }?.let { nearest ->
                val distance = Geo.distanceKm(fix.first, fix.second, nearest.latitude, nearest.longitude)
                val bearing = Geo.bearingDeg(fix.first, fix.second, nearest.latitude, nearest.longitude)
                Text("Nearest waypoint: ${nearest.name} · ${range(distance)} · ${Geo.compass(bearing)} ${bearing.roundToInt()}°", modifier = Modifier.testTag("gps-nearest"))
            }
        } else {
            Text(if (radio?.gps == 0) "GPS is off." else "No GPS fix.", modifier = Modifier.testTag("gps-no-fix"))
        }
        error?.let { Banner(it) }
        OutlinedButton(onClick = onRefresh, enabled = canRefresh(connection) && !loading) {
            Text(if (loading) "Reading waypoints..." else "Refresh waypoints")
        }
    }
}

@Composable
fun WaypointsScreen(
    radio: RadioState?,
    waypoints: List<GpsWaypoint>,
    connection: ConnectionUi? = null,
    loading: Boolean = false,
    error: String? = null,
    onRefresh: () -> Unit = {},
) {
    val fix = radio?.takeIf { it.gps == 2 }?.let { state ->
        if (state.latitude != null && state.longitude != null) state.latitude to state.longitude else null
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen-waypoints"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (connection != null && (connection.stage != Stage.Ready || connection.mode != LinkMode.Link)) {
            Banner("Connect to a radio in Link mode to read its saved waypoints.")
        }
        Text("Saved waypoints", style = MaterialTheme.typography.titleLarge)
        if (fix == null) Text("No GPS fix. Distances and bearings are unavailable.", modifier = Modifier.testTag("gps-no-fix"))
        if (waypoints.isEmpty()) Text(if (loading) "Reading waypoints..." else "No waypoints are stored on the radio.")
        waypoints.forEach { waypoint ->
            val position = fix?.let { (lat, lon) ->
                val distance = Geo.distanceKm(lat, lon, waypoint.latitude, waypoint.longitude)
                val bearing = Geo.bearingDeg(lat, lon, waypoint.latitude, waypoint.longitude)
                "${range(distance)} · ${Geo.compass(bearing)} ${bearing.roundToInt()}°"
            } ?: "No GPS fix"
            Text(
                "${waypoint.name.ifBlank { "Waypoint ${waypoint.index + 1}" }} · ${waypoint.sourceName}\n" +
                    "${degrees(waypoint.latitude)}, ${degrees(waypoint.longitude)}\n$position",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("waypoint-${waypoint.index}"),
            )
        }
        error?.let { Banner(it) }
        OutlinedButton(onClick = onRefresh, enabled = canRefresh(connection) && !loading) {
            Text(if (loading) "Reading waypoints..." else "Refresh")
        }
    }
}

private fun canRefresh(connection: ConnectionUi?) = connection?.let { it.stage == Stage.Ready && it.mode == LinkMode.Link } == true

private fun degrees(value: Double) = String.format(Locale.US, "%.5f", value)

private fun range(distanceKm: Double) = if (distanceKm < 1.0) "${(distanceKm * 1000).roundToInt()} m" else String.format(Locale.US, "%.1f km", distanceKm)