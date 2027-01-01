// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.data.Basemap
import dev.lodestone.companion.data.allowThrough
import dev.lodestone.companion.protocol.*
import androidx.lifecycle.Lifecycle
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.LinkMode

import kotlinx.coroutines.launch
import kotlin.math.*

// Channels

@Composable
fun ChannelsScreen(channels: List<Channel>, radio: RadioState?, c: ConnectionUi, a: AppActions) {
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().testTag("screen-channels")) {
        Button(
            onClick = a::openMemoryEditor,
            modifier = Modifier.padding(top = 12.dp).testTag("open-memory-editor"),
        ) { Text("Edit a memory file") }
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to list its channels.", modifier = Modifier.padding(top = 12.dp)); return@Column
        }
        OutlinedTextField(query, { query = it }, label = { Text("Find a channel") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        val shown = channels.filter { query.isBlank() || it.name.contains(query, true) || Format.frequency(it.freq10Hz).contains(query) }
        // Null until the radio has told which slot is in use: a tap must not tune another one.
        val slot = radio?.activeSlot?.takeIf { it in radio.slots.indices }
        Text("${shown.size} of ${channels.size} channels." + (slot?.let { " Tap one to tune slot ${"ABC"[it]}." } ?: ""),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(shown) { ch ->
                val current = slot != null && radio.slots[slot].channel == ch.number
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable(enabled = slot != null) { slot?.let { a.tuneChannel(it, ch.number) } },
                    colors = CardDefaults.cardColors(containerColor = if (current) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${ch.number + 1}", fontFamily = Mono, modifier = Modifier.width(36.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(ch.name.ifBlank { "(no name)" }, style = MaterialTheme.typography.titleSmall)
                            Text("Zone ${ch.zone + 1}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(Format.frequency(ch.freq10Hz), fontFamily = Mono, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

// APRS

@Composable
fun AprsScreen(tab: AprsTab, onTab: (AprsTab) -> Unit, c: ConnectionUi, radio: RadioState?, stations: List<Station>, messages: List<AprsMessage>, basemap: Basemap? = null, a: AppActions, quick: List<QuickMessage> = emptyList(), contacts: List<RadioContact> = emptyList(), autoReply: dev.lodestone.companion.protocol.AutoReply? = null, onCompose: () -> Unit) {
    Column(Modifier.fillMaxSize().testTag("screen-aprs")) {
        AprsTabRow(tab, onTab)
        val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
        if (!ready) {
            if (tab == AprsTab.Messages && c.stage == Stage.Ready && c.mode == LinkMode.Cat) {
                MessagesScreen(messages, c, onCompose, a)
            } else {
                Banner("Connect to a radio (More, Connect) to use APRS.", modifier = Modifier.padding(top = 12.dp))
            }
            return@Column
        }
        when (tab) {
            AprsTab.Stations -> StationsList(stations, radio)
            AprsTab.Messages -> MessagesScreen(messages, c, onCompose, a)
            AprsTab.Radar -> RadarScreen(stations, radio)
            AprsTab.Settings -> AprsSettingsPanel(c, radio, autoReply, a)
            AprsTab.Map -> MapScreen(stations, radio, basemap, Modifier.weight(1f).fillMaxWidth())
            AprsTab.Quick -> QuickMessagesScreen(quick, c, a)
            AprsTab.Contacts -> ContactsScreen(contacts, c, a)
        }
    }
}

/** Equal-width labels, two rows past four, the font shrunk per row until every label fits, so none is clipped. */
@Composable
private fun AprsTabRow(tab: AprsTab, onTab: (AprsTab) -> Unit) {
    val measurer = rememberTextMeasurer()
    val tabRows = AprsTab.entries.chunked(4)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val constraints = this.constraints
            Column(Modifier.fillMaxWidth().testTag("aprs-tabs")) {
                tabRows.forEach { row ->
                    val cell = constraints.maxWidth.toFloat() / row.size
                    var sizeSp = 13f
                    while (sizeSp > 1f) {
                        val style = TextStyle(fontSize = sizeSp.sp)
                        val widest = row.maxOf { t ->
                            measurer.measure(t.label, style, maxLines = 1, softWrap = false).size.width
                        }
                        if (widest <= cell - 2f) break
                        sizeSp -= 0.25f
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        row.forEach { t ->
                            Box(
                                Modifier.weight(1f).heightIn(min = 48.dp).clickable { onTab(t) }.testTag("aprs-${t.name}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    t.label,
                                    fontSize = sizeSp.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Clip,
                                    fontWeight = if (t == tab) FontWeight.Bold else FontWeight.Normal,
                                    color = if (t == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun symbolGlyph(sym: String) = when (sym) { "Car" -> "CAR"; "Home" -> "HOME"; "Digi" -> "DIGI"; "WX" -> "WX"; "HT" -> "HT"; "iGate" -> "IGT"; "Truck" -> "TRK"; "Boat" -> "BOAT"; else -> "?" }

@Composable
fun SymbolBadge(sym: String) {
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        Text(symbolGlyph(sym), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
fun StationsList(stations: List<Station>, radio: RadioState?) {
    val lat = radio?.latitude; val lon = radio?.longitude
    if (stations.isEmpty()) {
        Text("No stations heard yet.", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp).testTag("stations-empty"))
        Text("Stations the radio hears on APRS appear here with their distance and bearing.", Modifier.padding(top = 4.dp)); return
    }
    LazyColumn(Modifier.padding(top = 8.dp).testTag("stations")) {
        items(stations.sortedBy { it.agoSeconds }) { s ->
            Card(Modifier.fillMaxWidth().padding(vertical = 3.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SymbolBadge(s.symbol)
                    Column(Modifier.weight(1f)) {
                        Text(s.call, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(s.comment.ifBlank { s.symbol }, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        Text("${Format.ago(s.agoSeconds)}  x${s.times}  via ${s.via}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        if (s.lat != null && s.lon != null && lat != null && lon != null) {
                            Text("%.1f km".format(Geo.distanceKm(lat, lon, s.lat, s.lon)), fontWeight = FontWeight.Medium)
                            val b = Geo.bearingDeg(lat, lon, s.lat, s.lon)
                            Text("${b.roundToInt()}° ${Geo.compass(b)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else Text("no position", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** A car-mode radar: you in the middle, each station placed by bearing and distance inside a fixed outer ring. North is up. */
@Composable
fun RadarScreen(stations: List<Station>, radio: RadioState?) {
    val lat = radio?.latitude; val lon = radio?.longitude
    if (lat == null || lon == null) { Banner("The radar needs the radio's position (a GPS fix, or a fixed position set on the radio).", modifier = Modifier.padding(top = 12.dp)); return }
    var radiusKm by remember { mutableStateOf(RadarGeometry.DEFAULT_RADIUS_KM) }
    val positioned = stations.count { it.lat != null && it.lon != null }
    val placed = RadarGeometry.place(lat, lon, stations, radiusKm)
    val ring = MaterialTheme.colorScheme.outline; val me = MaterialTheme.colorScheme.primary; val dot = MaterialTheme.colorScheme.secondary; val fg = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer()
    Column(Modifier.testTag("radar")) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp).testTag("radar-radius"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RadarGeometry.RADIUS_STEPS_KM.forEach { step ->
                FilterChip(selected = radiusKm == step, onClick = { radiusKm = step }, label = { Text("${step.roundToInt()} km") })
            }
        }
        Canvas(Modifier.fillMaxWidth().aspectRatio(1f).padding(8.dp)) {
            val ctr = Offset(size.width / 2, size.height / 2)
            val r = size.minDimension / 2 - 6.dp.toPx()
            drawCircle(ring.copy(alpha = 0.5f), r / 2, ctr, style = Stroke(1.dp.toPx()))
            drawCircle(ring.copy(alpha = 0.5f), r, ctr, style = Stroke(1.dp.toPx()))
            drawLine(ring.copy(alpha = 0.5f), Offset(ctr.x, ctr.y - r), Offset(ctr.x, ctr.y + r)); drawLine(ring.copy(alpha = 0.5f), Offset(ctr.x - r, ctr.y), Offset(ctr.x + r, ctr.y))
            drawText(measurer, "N", Offset(ctr.x - 5.dp.toPx(), ctr.y - r - 2.dp.toPx()), style = androidx.compose.ui.text.TextStyle(color = fg, fontSize = 12.sp))
            drawCircle(me, 6.dp.toPx(), ctr)
            placed.forEach { (st, plot) ->
                val p = Offset(ctr.x + (plot.x * r).toFloat(), ctr.y + (plot.y * r).toFloat())
                drawCircle(dot, 5.dp.toPx(), p)
                drawText(measurer, st.call, Offset(p.x + 7.dp.toPx(), p.y - 7.dp.toPx()), style = androidx.compose.ui.text.TextStyle(color = fg, fontSize = 10.sp))
            }
        }
        Text("Outer ring ${radiusKm.roundToInt()} km, inner ring ${"%.1f".format(radiusKm / 2)} km. North is up.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        when {
            positioned == 0 -> Text("No stations with a position heard yet.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("radar-empty"))
            placed.isEmpty() -> Text("No stations within ${radiusKm.roundToInt()} km ($positioned with a position, all farther away).", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("radar-out-of-range"))
            else -> {
                val (st, plot) = placed.first()
                val bearing = plot.bearingDeg?.let { " ${it.roundToInt()}° ${Geo.compass(it)}" } ?: ""
                Text("Nearest: ${st.call}, ${"%.1f".format(plot.distanceKm)} km$bearing, heard ${Format.ago(st.agoSeconds)}. ${placed.size} of $positioned positioned stations in range.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("radar-nearest"))
            }
        }
    }
}

@Composable
fun AprsSettingsPanel(c: ConnectionUi, radio: RadioState?, autoReply: dev.lodestone.companion.protocol.AutoReply?, a: AppActions) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("aprs-settings")) {
        SectionTitle("This radio")
        KeyValue("Callsign", c.info?.callsign ?: "-")
        KeyValue("Position", radio?.let { r -> if (r.latitude != null) "%.4f, %.4f".format(r.latitude, r.longitude) else "none" } ?: "-")
        KeyValue("GPS", radio?.let { it.gpsName + if (it.gps == 2) ", ${it.satellites} satellites" else "" } ?: "-")
        SectionTitle("Beacon")
        Button(onClick = a::beacon) { Text("Send position beacon now") }
        Text("The radio applies its own checks and says why if it will not send (APRS off, no callsign, KISS on).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        if (!c.demo && c.hello?.let { it.authorised && it.caps and Msg.CAP_DIGI != 0 } == true) {
            DigiSettings(a, a.sessionId())
            Banner("Set the beacon schedule and path on the radio, under menu 0 5.", modifier = Modifier.padding(bottom = 8.dp))
        } else {
            Banner("Set the beacon schedule, path and digipeater on the radio, under menu 0 5.", modifier = Modifier.padding(bottom = 8.dp))
        }
        SectionTitle("Auto reply")
        AutoReplySettingsScreen(autoReply, c, a)
    }
}

@Composable
private fun DigiSettings(actions: AppActions, session: Long) {
    var snapshot by remember(session) { mutableStateOf<DigiRecord?>(null) }
    var mode by remember(session) { mutableStateOf(DigipeatMode.Off) }
    var own by remember(session) { mutableStateOf(false) }
    var hops by remember(session) { mutableIntStateOf(2) }
    var wait by remember(session) { mutableIntStateOf(0) }
    var viscous by remember(session) { mutableStateOf(false) }
    var busy by remember(session) { mutableStateOf(true) }
    var problem by remember(session) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun update(record: DigiRecord?) {
        snapshot = record
        if (record == null) return
        mode = record.mode
        own = record.aliasesOwn
        hops = record.hops
        wait = record.wait
        viscous = record.viscous
    }

    LaunchedEffect(session) {
        busy = true
        try {
            update(actions.readDigi(session))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = e.message
        } finally {
            busy = false
        }
    }
    SectionTitle("Digipeater")
    val current = snapshot
    problem?.let { Banner(it) }
    Text("Full can only be armed on the radio, under menu 0 5 7.")
    if (current == null) return
    if (current.inhibited) Text("Full is inhibited by the radio.")
    else if (current.armed) Text("Full is armed on the radio.")
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DigipeatMode.entries.forEach { entry ->
            FilterChip(selected = mode == entry, onClick = { mode = entry }, label = { Text(entry.label) }, enabled = !busy && (entry != DigipeatMode.Full || !current.inhibited))
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilterChip(selected = own, onClick = { own = !own }, label = { Text("My callsign") }, enabled = !busy)
        FilterChip(selected = hops == 1, onClick = { hops = if (hops == 1) 2 else 1 }, label = { Text("Max hops: $hops") }, enabled = !busy)
        FilterChip(selected = viscous, onClick = { viscous = !viscous; if (viscous && wait == 0) wait = 2 }, label = { Text("Viscous") }, enabled = !busy)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Wait: $wait s")
        TextButton(onClick = { wait -= 1 }, enabled = !busy && wait > (if (viscous) 1 else 0)) { Text("Less") }
        TextButton(onClick = { wait += 1 }, enabled = !busy && wait < 5) { Text("More") }
    }
    val desired = DigiRecord.desired(mode, own, hops, wait, viscous)
    Button(enabled = !busy && desired != current.bits, onClick = {
        busy = true
        problem = null
        scope.launch {
            try {
                update(actions.applyDigi(session, current.bits, desired))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message
                update(allowThrough { actions.readDigi(session) }.getOrNull())
            } finally {
                busy = false
            }
        }
    }) { Text("Apply digipeater settings") }
}

/**
 * The radio's auto reply settings (APRS-57, `MENU 0 5 9 9`): a message to us gets one reply, after a delay, from
 * the stations a pattern takes. The pattern is `*` for everyone, `VE7*` for every callsign starting so, or one
 * callsign-SSID.
 */
@Composable
fun AutoReplySettingsScreen(
    reply: dev.lodestone.companion.protocol.AutoReply?,
    c: ConnectionUi,
    a: AppActions,
) {
    val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
    var on by remember { mutableStateOf(reply?.on ?: false) }
    var delayIndex by remember { mutableStateOf(reply?.delayIndex ?: 0) }
    var pattern by remember { mutableStateOf(reply?.pattern ?: "*") }
    var text by remember { mutableStateOf(reply?.text ?: "") }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // A fresh read (the radio changed, or the screen was opened) replaces the edits.
    LaunchedEffect(reply) {
        on = reply?.on ?: false
        delayIndex = reply?.delayIndex ?: 0
        pattern = reply?.pattern ?: "*"
        text = reply?.text ?: ""
    }

    Column(Modifier.testTag("auto-reply-settings")) {
        Text(
            "One reply to a station, then none for 30 minutes. On, but no message, sends nothing.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!ready) {
            Banner("Connect to a radio (More, Connect) to read and edit its auto reply.", modifier = Modifier.padding(top = 8.dp))
            return@Column
        }
        note?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 8.dp).testTag("auto-reply-note")) }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Auto reply", Modifier.weight(1f))
            Switch(checked = on, onCheckedChange = { on = it }, enabled = !busy, modifier = Modifier.testTag("auto-reply-on"))
        }
        Text(
            "Delay: ${dev.lodestone.companion.protocol.AutoReply.delaySeconds(delayIndex)} s",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            dev.lodestone.companion.protocol.AutoReply.DELAY_SECONDS.forEachIndexed { i, s ->
                FilterChip(
                    selected = delayIndex == i, onClick = { delayIndex = i }, enabled = !busy,
                    label = { Text("$s s") }, modifier = Modifier.testTag("auto-reply-delay-$i"),
                )
            }
        }
        OutlinedTextField(
            pattern, { pattern = it.uppercase().filter { ch -> ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '*' }.take(dev.lodestone.companion.protocol.AutoReply.PATTERN_LEN) },
            label = { Text("Reply to (* everyone, VE7*, or a callsign)") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("auto-reply-pattern"),
        )
        OutlinedTextField(
            text, { text = it.take(dev.lodestone.companion.protocol.AutoReply.MAX_TEXT) },
            label = { Text("Message") }, minLines = 2,
            supportingText = { Text("${text.length} / ${dev.lodestone.companion.protocol.AutoReply.MAX_TEXT}") },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("auto-reply-text"),
        )
        Button(
            enabled = !busy && (reply == null || on != reply.on || delayIndex != reply.delayIndex ||
                pattern != reply.pattern || text != reply.text),
            onClick = {
                busy = true; note = null
                scope.launch {
                    try {
                        note = a.saveAutoReply(
                            dev.lodestone.companion.protocol.AutoReply(on, delayIndex, pattern.ifEmpty { "*" }, text),
                        )
                    } finally {
                        busy = false
                    }
                }
            },
            modifier = Modifier.padding(top = 8.dp).testTag("auto-reply-save"),
        ) { Text("Save auto reply") }
    }
}

// SSTV

@Composable
fun SstvPicture(seed: Int, modifier: Modifier = Modifier) {
    Canvas(modifier.aspectRatio(5f / 4f).clip(RoundedCornerShape(8.dp))) {
        val hues = listOf(Color(0xFF1E88A8), Color(0xFFE0A030), Color(0xFF6A4C93), Color(0xFF2E9E5B), Color(0xFFC8553D))
        val c1 = hues[seed.mod(hues.size)]; val c2 = hues[(seed * 3 + 1).mod(hues.size)]
        drawRect(Brush.verticalGradient(listOf(c1, c2)))
        drawCircle(Color.White.copy(alpha = 0.85f), size.minDimension * (0.12f + 0.03f * (seed % 3)), Offset(size.width * (0.25f + 0.15f * (seed % 4)), size.height * 0.3f))
        drawRect(Color.Black.copy(alpha = 0.35f), Offset(0f, size.height * 0.72f), androidx.compose.ui.geometry.Size(size.width, size.height * 0.28f))
        for (i in 0 until 5) drawLine(Color.White.copy(alpha = 0.5f), Offset(size.width * i / 5f, size.height), Offset(size.width * (i + 1) / 5f, size.height * 0.72f), 2f)
    }
}

@Composable
fun SstvScreen(u: SstvUi, a: AppActions, onPrepare: () -> Unit) {
    Column(Modifier.fillMaxSize().testTag("screen-sstv")) {
        if (!u.available) Banner("SSTV pictures do not move over the radio link in this build yet. The screens below show the demo; use the radio's own SSTV menu on the radio.", modifier = Modifier.padding(top = 8.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Gallery", style = MaterialTheme.typography.titleMedium)
            Button(onClick = onPrepare, modifier = Modifier.testTag("sstv-prepare")) { Text("Prepare and send") }
        }
        if (u.gallery.isEmpty()) { Text("No pictures yet.", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("sstv-empty")); Text("Pictures the radio receives are kept in three capture slots; they appear here.", Modifier.padding(top = 4.dp)); return }
        LazyColumn(Modifier.weight(1f)) {
            items(u.gallery.chunked(2)) { pair ->
                Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEach { it2 ->
                        Column(Modifier.weight(1f)) {
                            SstvPicture(it2.seed, Modifier.fillMaxWidth())
                            Text(it2.title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
                            Text("${it2.mode.label}  ${it2.slot?.let { s -> "slot $s" } ?: "prepared"}  ${Format.ago(it2.agoSeconds)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { a.sstvExport(it2) }, contentPadding = PaddingValues(0.dp)) { Text("Export PNG") }
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        u.status?.let { Banner(it, modifier = Modifier.padding(bottom = 8.dp)) }
    }
}

@Composable
fun SstvPrepareScreen(u: SstvUi, a: AppActions, prepared: Boolean) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-sstv-send")) {
        SectionTitle("Picture")
        SstvPicture(7, Modifier.fillMaxWidth())
        Text("Cropped to the radio's ${SstvImage.WIDTH} x ${SstvImage.HEIGHT} frame (5:4), centred. Pick any picture from the phone; this demo uses a sample.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        SectionTitle("Mode")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SstvMode.entries.filter { it.radioSends }.forEach { m -> FilterChip(u.mode == m, { a.sstvMode(m) }, label = { Text(m.label) }) }
        }
        val secs = u.mode.seconds
        KeyValue("Transmit time", "${secs / 60} min ${secs % 60} s")
        KeyValue("VIS code", "${u.mode.vis}")
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = a::sstvPrepare) { Text(if (prepared) "Prepared" else "Prepare") }
            Button(onClick = a::sstvSend, enabled = prepared && u.available, modifier = Modifier.testTag("sstv-send")) { Text("Send") }
        }
        Text("The phone prepares the picture; the radio sends it with its own transmit checks, and stops if you press PTT. Nothing is sent without a tap on Send.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        u.status?.let { Banner(it, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(16.dp))
    }
}

// Live View

@Composable
fun LiveViewScreen(lines: List<String>, c: ConnectionUi, a: AppActions, mirror: Snapshot? = null, note: String? = null, nowMs: Long = monotonicMs()) {
    DisposableEffect(Unit) { a.enterLiveView(); onDispose { a.leaveLiveView() } }
    // Hold to talk lets go when the page is paused or stopped: a dialog, rotation, focus loss, background or screen off.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) a.pttUp(null)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { a.pttUp(null); lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val shown = mirror?.lines ?: lines
    val expired = mirror?.expired(nowMs) == true
    val ink = if (expired) Color(0xFF6B7F7C) else Color(0xFF7FE0D0)
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-liveview")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) { Banner("Connect to a radio (More, Connect) to see its screen.", modifier = Modifier.padding(top = 12.dp)); return@Column }
        Text("The radio's screen, as text. It updates about once a second while this page is open.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Surface(color = Color(0xFF10181A), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(14.dp).testTag("live-screen")) {
                if (shown.isEmpty()) Text("Waiting for the radio...", fontFamily = Mono, color = ink, fontSize = 13.sp)
                shown.forEach { Text(it, fontFamily = Mono, color = ink, fontSize = 13.sp) }
                if (mirror?.partial == true) Text("(more text than the app read)", fontFamily = Mono, color = ink, fontSize = 13.sp)
            }
        }
        if (mirror != null) {
            val age = mirror.ageMs(nowMs) / 1000
            Text(if (expired) "Out of date: this is what the radio showed ${age}s ago." else "Read ${age}s ago.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp).testTag("live-age"))
        }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = a::refreshScreen) { Text("Refresh now") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = a::screenshot, enabled = shown.isNotEmpty(), modifier = Modifier.testTag("live-screenshot")) { Text("Screenshot") }
        }
        Text("A screenshot is a picture of the radio's text, with its age, not a live capture. Pages are shared together; the app keeps the last three for 10 minutes.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        note?.let { Banner(it, modifier = Modifier.padding(top = 8.dp).testTag("live-note")) }
        LiveKeypad(c.info?.remoteKeys, c.info?.phonePtt, c.ptt, c.pttMessage, mirror, nowMs, a)
    }
}

// Backups and Firmware: read-only status and the steps the PC scripts perform. Nothing is flashed from the phone.

@Composable
private fun Step(n: Int, title: String, detail: String, cmd: String? = null) {
    Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(28.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) { Text("$n", fontWeight = FontWeight.Bold) }
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodyMedium)
            cmd?.let { Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(6.dp), modifier = Modifier.padding(top = 4.dp)) { Text(it, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) } }
        }
    }
}

@Composable
fun BackupsScreen(c: ConnectionUi) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-backups")) {
        Banner("Backups are made from a computer with the programming cable. This page shows what the radio reports and the steps; the phone never reads or writes the radio's flash.", modifier = Modifier.padding(top = 8.dp))
        SectionTitle("This radio")
        KeyValue("Firmware", c.hello?.version ?: "not connected")
        KeyValue("Build", c.hello?.buildName ?: "-")
        KeyValue("Channels / zones", c.info?.let { "${it.channels} / ${it.zones}" } ?: "-")
        SectionTitle("The backup flow")
        Step(1, "Connect the cable", "Radio off, programming cable in, then power on. Use a computer, not the phone.")
        Step(2, "Run the backup", "Reads the radio's memory and settings to a dated folder and checks it.", "lodestone-install.sh backup")
        Step(3, "Keep the folder", "Copy it somewhere safe. A restore (or a return to stock) needs it.")
        Step(4, "Check it", "The script prints a manifest with sizes and checksums. If anything is missing it says so; do not flash until it is complete.")
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
fun FirmwareScreen(c: ConnectionUi, appVersion: String) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-firmware")) {
        Banner(UNTESTED_WARNING, bad = true, modifier = Modifier.padding(top = 12.dp).testTag("firmware-untested"))
        Banner("Firmware is installed from a computer with the programming cable, never from the phone. This page is read-only.", modifier = Modifier.padding(top = 8.dp))
        SectionTitle("Installed")
        KeyValue("Radio firmware", c.hello?.version ?: "not connected")
        KeyValue("Build", c.hello?.buildName?.plus(if (c.hello.unofficial) ", unofficial" else "") ?: "-")
        KeyValue("This app", appVersion)
        SectionTitle("The install flow")
        Step(1, "Download the release", "The release has the firmware images (receive and transmit builds), this app, the install tools and a SHA256SUMS file.")
        Step(2, "Back up first", "Make a backup as described under Backups. The install script refuses to go on without one.", "lodestone-install.sh backup")
        Step(3, "Install the latest", "Checks every file against SHA256SUMS, then flashes with Ferrite's tools after you confirm.", "lodestone-install.sh install-latest")
        Step(4, "Going back", "The backup and the stock patch let you return to the stock firmware. The README lists the exact steps.")
        Text("Lodestone is an unofficial build based on Ferrite and is not supported by the Ferrite project. Flashing can make a radio unusable; do it only on your own radio, after a backup.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(16.dp))
    }
}

// More menu

@Composable
fun MoreScreen(c: ConnectionUi, unread: Int, onOpen: (Route) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-more")) {
        val (dot, text) = when (c.stage) { Stage.Ready -> Ink.Good to "Connected to ${c.device?.name ?: "the radio"}"; Stage.Failed -> Ink.Bad to "Connection problem"; else -> Ink.Warn to "Not connected" }
        Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { StatusDot(dot); Text(text, style = MaterialTheme.typography.titleMedium) }
        listOf(
            Route.Connect to "Connect" to "Scan for the radio, connect, link status",
            Route.Repeaters to "Repeaters" to "Imported list, and the subset chosen for the radio",
            Route.Airports to "Nearby airports" to "AWOS, CTAF and approach frequencies from a coarse fix",
            Route.ChannelPacks to "Channel packs" to "Load Calling, Airband, Marine or US CB into the radio's free channel numbers",
            Route.Snapshot to "Snapshot and restore" to "Save the settings and channels before an update, diff after, restore on one tap",
            Route.SetupWizard to "Setup wizard" to "The radio's first-boot steps: a callsign and a region",
            Route.LocalZone to "Local zone" to "Channels nearest your phone's location, within 50 km",
            Route.ShortwaveGuide to "Shortwave guide" to "The likely station on the radio's counter frequency: WWV/WWVH plus your CSV",
            Route.Radiosonde to "M10 radiosonde" to "Decode M10 radiosonde frames from audio (receive only)",
            Route.GpsPosition to "GPS position" to "Radio GPS status, coordinates, and nearest waypoint",
            Route.Waypoints to "Waypoints" to "Saved radio waypoints, distance, and bearing",
            Route.Satellites to "Satellites" to "Fresh orbits and transmitters, passes, and the radio's satellite list",
            Route.Outlook to "HF outlook" to "Solar flux and A/K indices with a rough per-band HF estimate, from NOAA SWPC",
            Route.Eibi to "Shortwave schedule" to "Who is listed on the frequency now, from an imported EiBi season file (receive only)",
            Route.LiveView to "Live View" to "The radio's screen, mirrored as text",
            Route.CwPractice to "Morse practice" to "Key and decode CW on the phone, no radio involved",
            Route.Terminal to "Terminal" to "The radio's Link screen-description text in a monospace grid (display only)",
            Route.EventLog to "Event log" to "Decodes and alerts the radio kept, newest first",
            Route.Diagnostics to "Receive diagnostics" to "Per-slot signal, squelch, scan and flags from the radio state",
            Route.About to "About" to "Firmware, build, callsign, counts and radio state",
            Route.KeyTest to "Key test" to "Remote keys status and the key map the app can send",
            Route.Status to "Status" to "Battery, GPS, slots and radio-wide flags",
            Route.Bench to "Bench tests" to "Preloaded pending checks, safe one-tap diagnostics, timings and a redacted share report",
            Route.RadioSettings to "Radio settings" to "Read and change the radio's own settings, in its nine menu groups",
            Route.PaCal to "Amplifier calibration" to "Transmits into a rated dummy load only when you press PTT on the radio, never an antenna",
            Route.CounterTone to "Counter and tone search" to "The radio's frequency counter and tone-search results",
            Route.Pocsag to "POCSAG" to "Decode POCSAG pages from the microphone or a USB-C audio adapter",
            Route.Acars to "ACARS" to "Decode ACARS messages from the microphone or a USB-C audio adapter",
            Route.NetControl to "Net control" to "Run a net: check-ins, traffic, roll call, a report",
            Route.Ics213 to "ICS-213 message" to "The general message form, sent as numbered APRS messages",
            Route.AprsMail to "APRSLink email" to "Winlink email over APRS to WLNK-1: login, compose, inbox (APRS is public)",
            Route.Rad950 to "RAD950 Calibration" to "NMEA timing offset and RX capture telemetry (receive-only)",
            Route.Rad950Audio to "RAD950 Audio" to "Decode RAD950 from the speaker or a USB-C adapter (receive-only)",
            Route.Report to "Report a problem" to "Diagnostics to share. The event log stays off until you ask",
            Route.Rtty to "RTTY" to "Decode radioteletype audio using the microphone",
            Route.Ft8 to "FT8 and FT4" to "Decode FT8 and FT4 audio",
            Route.Kiss to "KISS TNC" to "Packet port status, parameters, frames",
            Route.Backups to "Backups" to "Backup status and steps",
            Route.ContactLog to "Contact log" to "Stations worked, with ADIF export",
            Route.HomeStatus to "Home status" to "Active slot and last heard station, from the last Link state",
            Route.Firmware to "Firmware" to "Installed version and the install flow",
            Route.Settings to "Settings" to "Theme, link speed, updates",
        ).forEach { (rt, desc) ->
            val (r, title) = rt
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { onOpen(r) }.testTag("more-${r.name}")) {
                Column(Modifier.padding(16.dp)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

enum class Route { Repeaters, Import, Connect, LiveView, CwPractice, Terminal, Rad950, Rad950Audio, Kiss, Backups, Firmware, Settings, Update, Compose, SstvSend, Report, Satellites, Outlook, Ft8, Rtty, Airports, NetControl, ContactLog, Ics213, AprsMail, CounterTone, ChannelPacks, Snapshot, LocalZone, Radiosonde, ShortwaveGuide, Eibi, EventLog, Diagnostics, About, KeyTest, Status, Pocsag, Acars, GpsPosition, Waypoints, Bench, HomeStatus, SetupWizard, RadioSettings, MemoryEditor, PaCal }

/** Counter and tone readings are only available over Link. */
internal fun autoRefreshesScreenLines(route: Route?, connection: ConnectionUi, state: Lifecycle.State): Boolean =
    state.isAtLeast(Lifecycle.State.STARTED) && connection.stage == Stage.Ready && when (route) {
        Route.LiveView, Route.Terminal -> true
        Route.CounterTone, Route.ShortwaveGuide -> connection.mode == LinkMode.Link
        else -> false
    }
