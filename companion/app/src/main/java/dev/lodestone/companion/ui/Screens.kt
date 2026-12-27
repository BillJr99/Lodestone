// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.data.ThemeChoice
import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.session.*
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.update.UpdateUi

private fun tabIcon(t: Tab) = when (t) {
    Tab.Radio -> Icons.Filled.Call
    Tab.Channels -> Icons.Filled.List
    Tab.Aprs -> Icons.Filled.Email
    Tab.Sstv -> Icons.Filled.Star
    Tab.More -> Icons.Filled.Menu
}

/** The frame every screen sits in: a top bar with the title (and a back arrow on sub-screens) and the bottom tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppFrame(tab: Tab, title: String, onTab: (Tab) -> Unit, onBack: (() -> Unit)? = null, unread: Int = 0, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = t == tab, onClick = { onTab(t) }, modifier = Modifier.testTag("tab-${t.name}"),
                        icon = {
                            if (t == Tab.Aprs && unread > 0) BadgedBox(badge = { Badge { Text("$unread") } }) { Icon(tabIcon(t), t.label) } else Icon(tabIcon(t), t.label)
                        },
                        label = { Text(t.label, fontSize = 11.sp) },
                    )
                }
            }
        },
    ) { pad -> Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp), content = content) }
}

// Connect

@Composable
fun ConnectScreen(c: ConnectionUi, a: AppActions, fastLink: Boolean = false) {
    var mode by remember { mutableStateOf(c.mode) }
    var pin by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-connect")) {
        val (dot, text) = when (c.stage) {
            Stage.Idle -> Ink.Warn to "Not connected"
            Stage.Scanning -> Ink.Warn to "Scanning for radios"
            Stage.Connecting -> Ink.Warn to "Connecting to ${c.device?.name ?: "the radio"}"
            Stage.Handshake -> Ink.Warn to "Starting the session"
            Stage.Ready -> Ink.Good to when (c.mode) {
                LinkMode.Link -> "Connected"
                LinkMode.Kiss -> "Connected, KISS mode"
                LinkMode.Cat -> "Connected, CAT mode"
            }
            Stage.NeedsPin -> Ink.Warn to "The radio wants its PIN"
            Stage.Failed -> Ink.Bad to "Connection problem"
        }
        Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(dot); Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("link-status"))
                    if (c.demo) AssistChip(onClick = {}, label = { Text("Demo") })
                }
                if (c.stage == Stage.Ready) {
                    Spacer(Modifier.height(8.dp))
                    KeyValue("Radio", c.device?.name ?: "-")
                    if (c.device != null) KeyValue("Signal", "${c.device.rssi} dBm")
                    KeyValue("Bridge speed", "${c.baud} baud" + if (c.baud == 115_200) " (fast)" else "")
                    c.hello?.let { KeyValue("Firmware", it.version); KeyValue("Build", it.buildName + if (it.unofficial) ", unofficial" else "") }
                    c.info?.let { KeyValue("Callsign", it.callsign); KeyValue("Channels", "${it.channels} in ${it.zones} zones") }
                }
            }
        }
        c.error?.let { Banner(it, bad = c.stage == Stage.Failed, modifier = Modifier.padding(top = 12.dp).testTag("link-error")) }
        if (c.stage == Stage.NeedsPin) {
            OutlinedTextField(pin, { pin = it.filter(Char::isDigit).take(6) }, label = { Text("Radio PIN (4 to 6 digits)") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
            Button(onClick = { a.submitPin(pin) }, enabled = pin.length >= 4, modifier = Modifier.padding(top = 8.dp)) { Text("Unlock") }
        }
        SectionTitle("Session")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(mode == LinkMode.Link, { mode = LinkMode.Link }, label = { Text("Link (app)") }, modifier = Modifier.testTag("mode-link"))
            FilterChip(mode == LinkMode.Kiss, { mode = LinkMode.Kiss }, label = { Text("KISS TNC") }, modifier = Modifier.testTag("mode-kiss"))
            FilterChip(mode == LinkMode.Cat, { mode = LinkMode.Cat }, label = { Text("CAT") }, modifier = Modifier.testTag("mode-cat"))
        }
        Text(
            when (mode) {
                LinkMode.Link -> "Radio control, APRS messages and state. KISS must be off on the radio (menu 0 5 8)."
                LinkMode.Kiss -> "Plain KISS frames for packet software. The radio must have KISS on Bluetooth: menu 0 5 8 = 1 and 0 9 2 1 = On."
                LinkMode.Cat -> "The radio must be in CAT on Bluetooth (menu 0 9 2 4). This app sends no Link commands in CAT."
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (c.stage) {
                Stage.Scanning -> OutlinedButton(onClick = a::stopScan) { Text("Stop scan") }
                Stage.Ready, Stage.Handshake -> Button(onClick = a::disconnect) { Text("Disconnect") }
                else -> Button(onClick = a::scan, modifier = Modifier.testTag("scan")) { Text(if (c.stage == Stage.Failed) "Scan again" else "Scan for radios") }
            }
        }
        if (c.devices.isNotEmpty() && c.stage != Stage.Ready) {
            SectionTitle("Radios found")
            c.devices.forEach { d ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.titleSmall)
                            Text("${d.id}   ${d.rssi} dBm", style = MaterialTheme.typography.bodySmall, fontFamily = Mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(onClick = { a.connect(d, mode) }, enabled = c.stage != Stage.Connecting) { Text("Connect") }
                    }
                }
            }
        }
        if (c.stage == Stage.Idle && c.devices.isEmpty()) {
            Text(
                "Turn the radio on, switch its Bluetooth on (menu 0 9 2 1) and tap Scan. It advertises as \"walkie-talkie\". " +
                    "Pair nothing in Android's Bluetooth settings: this app connects directly.",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 16.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

// Radio: see RadioScreen.kt

// Messages

@Composable
fun MessagesScreen(messages: List<AprsMessage>, c: ConnectionUi, onCompose: () -> Unit, a: AppActions) {
    Column(Modifier.fillMaxSize().testTag("screen-messages")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner(when {
                c.stage == Stage.Ready && c.mode == LinkMode.Kiss -> "In KISS mode the radio does not keep APRS messages for the app."
                c.stage == Stage.Ready && c.mode == LinkMode.Cat -> "In CAT mode the radio does not keep APRS messages for the app."
                else -> "Connect to a radio (More, Connect) to read its APRS messages."
            }, modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Button(onClick = onCompose, modifier = Modifier.padding(top = 12.dp).testTag("compose")) { Icon(Icons.Filled.Create, null); Spacer(Modifier.width(8.dp)); Text("New message") }
        if (messages.isEmpty()) {
            Text("No messages yet.", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp).testTag("messages-empty"))
            Text("Messages other stations send you, and the ones you send, appear here as they arrive.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        } else LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
            items(messages.reversed()) { m -> MessageRow(m, a) }
        }
    }
}

@Composable
fun MessageRow(m: AprsMessage, a: AppActions) {
    val unread = m.inbound && m.state == MessageState.Unread
    val mine = !m.inbound
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = if (mine) 16.dp else 4.dp, bottomEnd = if (mine) 4.dp else 16.dp),
            modifier = Modifier.fillMaxWidth(0.82f).testTag(if (mine) "bubble-out" else "bubble-in"),
        ) {
            Column(Modifier.padding(start = 14.dp, top = 8.dp, bottom = 6.dp, end = 6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (mine) "To ${m.peer}" else m.peer, style = MaterialTheme.typography.labelLarge, fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium)
                    if (unread) StatusDot(MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { a.delete(m) }, modifier = Modifier.size(28.dp)) { Icon(Icons.Filled.Delete, "Delete message", Modifier.size(16.dp)) }
                }
                Text(m.text, style = MaterialTheme.typography.bodyLarge)
                val state = when (m.state) {
                    MessageState.Pending -> "sending"; MessageState.Retrying -> "retrying (try ${m.tries})"; MessageState.Acked -> "delivered"
                    MessageState.Failed -> "failed after ${m.tries} tries"; MessageState.Rejected -> "refused by the station"
                    MessageState.Cancelled -> "stopped, not sent"; MessageState.Unread -> "new"; MessageState.Read -> "read"
                }
                Text("${Format.ago(m.agoSeconds)}   $state", style = MaterialTheme.typography.bodySmall,
                    color = if (m.state == MessageState.Failed || m.state == MessageState.Rejected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun ComposeScreen(result: SendResult?, a: AppActions, initialTo: String = "", initialText: String = "") {
    var to by remember { mutableStateOf(initialTo) }
    var text by remember { mutableStateOf(initialText) }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-compose")) {
        OutlinedTextField(to, { to = it.uppercase().take(9); a.clearSendResult() }, label = { Text("To (callsign, e.g. N0CALL-9)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        OutlinedTextField(text, { text = it.take(80); a.clearSendResult() }, label = { Text("Message") }, minLines = 3, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            supportingText = { Text("${text.length} / 67", color = if (text.length > 67) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) })
        Button(onClick = { a.send(to, text) }, enabled = to.isNotBlank() && text.isNotBlank(), modifier = Modifier.padding(top = 8.dp).testTag("send")) { Icon(Icons.Filled.Send, null); Spacer(Modifier.width(8.dp)); Text("Send") }
        when (result) {
            is SendResult.Queued -> Banner(if (result.goesNow) "Queued. It goes out now, and the radio retries until the station acknowledges it." else "Queued. The radio sends it when APRS mode is on (menu 0 5 3).", modifier = Modifier.padding(top = 12.dp))
            is SendResult.Failed -> Banner(result.reason, bad = true, modifier = Modifier.padding(top = 12.dp))
            null -> {}
        }
        Text("The radio transmits the message under its own rules: the callsign set on the radio, its APRS path, and Dry TX if that is on.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
    }
}

// KISS

@Composable
fun KissScreen(k: KissUi, c: ConnectionUi, a: AppActions) {
    var txDelay by remember(k.txDelayMs) { mutableStateOf(k.txDelayMs.toFloat()) }
    var p by remember(k.p) { mutableStateOf(k.p.toFloat()) }
    var slot by remember(k.slotMs) { mutableStateOf(k.slotMs.toFloat()) }
    var src by remember { mutableStateOf("N0CALL-7") }
    var info by remember { mutableStateOf(">Lodestone Companion test") }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-kiss")) {
        val active = c.stage == Stage.Ready && c.mode == LinkMode.Kiss
        Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(if (active) Ink.Good else Ink.Warn)
                    Text(if (active) (if (k.rxFrames + k.txFrames == 0) "KISS TNC connected, idle" else "KISS TNC active") else "KISS session not started", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("kiss-status"))
                }
                Spacer(Modifier.height(8.dp))
                KeyValue("Frames heard (radio to app)", "${k.rxFrames}")
                KeyValue("Frames sent (app to radio)", "${k.txFrames}")
                KeyValue("Bad frames dropped", "${k.badFrames}")
            }
        }
        if (!active) {
            Banner("Choose KISS TNC on the Connect tab, after turning KISS on for Bluetooth on the radio (menu 0 5 8 = 1, and 0 9 2 1 = On). While KISS is on the radio does not answer the app's link commands.", modifier = Modifier.padding(top = 12.dp))
        } else {
            SectionTitle("TNC parameters")
            Text("TXDELAY ${txDelay.toInt()} ms", style = MaterialTheme.typography.bodyMedium)
            Slider(txDelay, { txDelay = it }, valueRange = 0f..1000f, steps = 19)
            Text("Persistence P ${p.toInt()}", style = MaterialTheme.typography.bodyMedium)
            Slider(p, { p = it }, valueRange = 0f..255f)
            Text("Slot time ${slot.toInt()} ms", style = MaterialTheme.typography.bodyMedium)
            Slider(slot, { slot = it }, valueRange = 0f..500f, steps = 9)
            Button(onClick = { a.kissParams(txDelay.toInt(), p.toInt(), slot.toInt()) }) { Text("Apply to the TNC") }
            Text("The radio keeps 300 ms TXDELAY by default and ignores TXTAIL and full duplex. It holds one outgoing frame at a time.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            SectionTitle("Send a test frame")
            OutlinedTextField(src, { src = it.uppercase().take(9) }, label = { Text("From callsign") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(info, { info = it.take(60) }, label = { Text("APRS text") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            Button(onClick = { a.kissSend(src, info) }, modifier = Modifier.padding(top = 8.dp)) { Text("Send as UI frame") }
        }
        SectionTitle("Frames")
        if (k.heard.isEmpty()) Text("Nothing yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("kiss-empty"))
        k.heard.forEach { h ->
            Column(Modifier.padding(vertical = 4.dp)) {
                Text((if (h.outgoing) "TX  " else "RX  ") + h.header, fontFamily = Mono, fontSize = 13.sp, color = if (h.outgoing) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary)
                if (h.info.isNotBlank()) Text(h.info, fontFamily = Mono, fontSize = 13.sp)
            }
        }
        k.lastError?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(16.dp))
    }
}

// Settings and update

@Composable
fun SettingsScreen(s: SettingsUi, a: AppActions, onUpdate: () -> Unit) {
    var token by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-settings")) {
        SectionTitle("Appearance")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeChoice.entries.forEach { t -> FilterChip(s.theme == t, { a.setTheme(t) }, label = { Text(t.name) }) }
        }
        SectionTitle("Link")
        SwitchRow("Fast link (115200 baud)", "Asks the radio for 115200 and unlocks the Bluetooth module's faster speed after connecting. Falls back to 9600.", s.fastLink, a::setFastLink)
        SwitchRow("Demo mode", "Use a simulated radio instead of Bluetooth. Nothing is transmitted.", s.demo, a::setDemo)
        SectionTitle("Updates")
        KeyValue("Installed", "${s.versionName} (build ${s.versionCode})")
        SwitchRow("Check once a day", "Looks for a newer release on this project's GitHub page. Never installs by itself.", s.dailyCheck, a::setDailyCheck)
        Text("GitHub access token (read-only, for updates from a private repository)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        if (s.hasToken) {
            Text("A token is saved on this phone. It is not shown again.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("token-saved"))
            OutlinedButton(onClick = { a.clearToken() }, modifier = Modifier.padding(top = 4.dp)) { Text("Remove the token") }
        } else {
            OutlinedTextField(token, { token = it.trim() }, label = { Text("Token") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            Button(onClick = { a.saveToken(token); token = "" }, enabled = token.length >= 20, modifier = Modifier.padding(top = 4.dp)) { Text("Save token") }
        }
        Text("Kept encrypted with the Android Keystore, and sent only to api.github.com over HTTPS.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        Button(onClick = onUpdate, modifier = Modifier.padding(top = 12.dp).testTag("open-update")) { Text("Check for updates") }
        SectionTitle("About")
        Banner(UNTESTED_WARNING, bad = true, modifier = Modifier.padding(bottom = 8.dp).testTag("about-untested"))
        Text("Lodestone Companion ${s.versionName}. An unofficial companion app for the Lodestone build of Ferrite on the Radtel RT-950 Pro. It never transmits by itself; the radio applies its own transmit checks to everything it is asked to send.", style = MaterialTheme.typography.bodyMedium)
        Text(SatCredits.TEXT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp).testTag("about-sat-credits"))
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, onChange)
    }
}

@Composable
fun UpdateScreen(u: UpdateUi, a: AppActions) {
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-update")) {
        Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Column(Modifier.padding(16.dp)) {
                KeyValue("Installed", u.installed)
                when (u) {
                    is UpdateUi.Idle -> {
                        KeyValue("Last checked", u.lastCheckAt?.let { "earlier" } ?: "never")
                        KeyValue("Access token", if (u.hasToken) "saved" else "none")
                    }
                    is UpdateUi.UpToDate -> KeyValue("Latest release", "${u.installed} (up to date)")
                    is UpdateUi.Available -> KeyValue("Latest release", u.version)
                    is UpdateUi.Downloading -> KeyValue("Downloading", u.version)
                    is UpdateUi.Verifying -> KeyValue("Checking", u.version)
                    is UpdateUi.NeedsPermission -> KeyValue("Ready to install", u.version)
                    is UpdateUi.Installing -> KeyValue("Installing", u.version)
                    else -> {}
                }
            }
        }
        when (u) {
            is UpdateUi.Idle -> {
                u.note?.let { Banner(it, modifier = Modifier.padding(top = 12.dp)) }
                Button(onClick = a::checkUpdate, modifier = Modifier.padding(top = 12.dp).testTag("check-now")) { Text("Check now") }
            }
            is UpdateUi.Checking -> { BusyBar(Modifier.fillMaxWidth().padding(top = 16.dp)); Text("Asking GitHub for the newest release.", Modifier.padding(top = 8.dp)) }
            is UpdateUi.UpToDate -> { Banner("Lodestone Companion ${u.installed} is up to date.", modifier = Modifier.padding(top = 12.dp)); OutlinedButton(onClick = a::checkUpdate, modifier = Modifier.padding(top = 8.dp)) { Text("Check again") } }
            is UpdateUi.Available -> {
                Banner("Version ${u.version} is available (${"%.1f".format(u.sizeBytes / 1_048_576.0)} MB).", modifier = Modifier.padding(top = 12.dp))
                if (u.notes.isNotBlank()) Text(u.notes.lines().take(8).joinToString("\n"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                Text("The download is checked against the release's SHA256SUMS and must be signed with the same key as this app before Android is asked to install it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = a::startUpdate, modifier = Modifier.testTag("update")) { Text("Download and install") }
                    OutlinedButton(onClick = a::notNowUpdate) { Text("Not now") }
                }
            }
            is UpdateUi.Downloading -> {
                LinearProgressIndicator(progress = { if (u.total > 0) u.done.toFloat() / u.total else 0f }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
                Text("${u.done * 100 / u.total.coerceAtLeast(1)}%  (${"%.1f".format(u.done / 1_048_576.0)} of ${"%.1f".format(u.total / 1_048_576.0)} MB)", Modifier.padding(top = 8.dp))
                OutlinedButton(onClick = a::cancelUpdate, modifier = Modifier.padding(top = 8.dp)) { Text("Cancel") }
            }
            is UpdateUi.Verifying -> { BusyBar(Modifier.fillMaxWidth().padding(top = 16.dp)); Text("Checking the download: size, SHA-256 and signing key.", Modifier.padding(top = 8.dp)) }
            is UpdateUi.NeedsPermission -> {
                Banner("Android needs your permission to install apps from Lodestone Companion. Allow it in the settings page that opens, then come back.", modifier = Modifier.padding(top = 12.dp))
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = a::allowInstall) { Text("Open settings") }
                    OutlinedButton(onClick = a::continueInstall) { Text("I allowed it") }
                }
            }
            is UpdateUi.Installing -> { BusyBar(Modifier.fillMaxWidth().padding(top = 16.dp)); Text("Android is asking you to confirm the update.", Modifier.padding(top = 8.dp)) }
            is UpdateUi.NeedsToken -> {
                Banner(u.message, bad = true, modifier = Modifier.padding(top = 12.dp))
                Text("Add a read-only GitHub access token in Settings (Updates), or download the APK from a public release and install it by hand.", Modifier.padding(top = 8.dp))
                OutlinedButton(onClick = a::dismissUpdate, modifier = Modifier.padding(top = 8.dp)) { Text("OK") }
            }
            is UpdateUi.Failed -> {
                Banner(u.message, bad = true, modifier = Modifier.padding(top = 12.dp).testTag("update-error"))
                OutlinedButton(onClick = a::checkUpdate, modifier = Modifier.padding(top = 8.dp)) { Text("Try again") }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
