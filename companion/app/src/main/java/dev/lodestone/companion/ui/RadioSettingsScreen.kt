// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.RxCAL
import dev.lodestone.companion.protocol.AprsSettings
import dev.lodestone.companion.protocol.Freq5k
import dev.lodestone.companion.protocol.GeneralSettings
import dev.lodestone.companion.protocol.RadioSettings
import dev.lodestone.companion.protocol.SettingWhat
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import kotlinx.coroutines.launch

/**
 * The radio's own settings, read and written over Link (lode-slim-30): what 1
 * SETTINGS, 5 APRS and 14 RADIO at index 0, grouped like the radio's nine
 * menu groups from the README. The radio's menu stays the way to change
 * anything this screen does not decode; every write is read back and only a
 * matching read-back counts as saved. Nothing here tunes a slot, sends a
 * message or transmits.
 */
@Composable
fun RadioSettingsScreen(c: ConnectionUi, a: AppActions) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("screen-radio-settings")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to read its settings.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        val session = a.sessionId()
        val scope = rememberCoroutineScope()
        var loading by remember(session) { mutableStateOf(true) }
        var problem by remember(session) { mutableStateOf<String?>(null) }
        var general by remember(session) { mutableStateOf<GeneralSettings?>(null) }
        var aprs by remember(session) { mutableStateOf<AprsSettings?>(null) }
        var radio by remember(session) { mutableStateOf<RadioSettings?>(null) }
        var note by remember(session) { mutableStateOf<String?>(null) }
        var noteError by remember(session) { mutableStateOf(false) }
        // One save at a time, whichever group: two at once would mix their parts and their read-backs.
        var saving by remember(session) { mutableStateOf(false) }

        LaunchedEffect(session) {
            loading = true
            problem = null
            try {
                general = GeneralSettings.parse(a.readSettingRecord(session, SettingWhat.SETTINGS))
            } catch (e: Exception) {
                problem = "The general settings could not be read: ${e.message}"
            }
            try {
                aprs = AprsSettings.parse(a.readSettingRecord(session, SettingWhat.APRS))
            } catch (e: Exception) {
                problem = ((problem?.plus(" ") ?: "") + "The APRS settings could not be read: ${e.message}").trim()
            }
            try {
                radio = RadioSettings.parse(a.readSettingRecord(session, SettingWhat.RADIO))
            } catch (e: Exception) {
                problem = ((problem?.plus(" ") ?: "") + "The radio settings could not be read: ${e.message}").trim()
            }
            loading = false
        }

        // The general settings hold the region, which the radio uses to normalize an APRS frequency.
        val region = general?.region

        fun save(what: Int, from: ByteArray, record: ByteArray, invalid: String?, done: (ByteArray) -> Unit) {
            if (saving) return
            if (invalid != null) {
                note = invalid
                noteError = true
                return
            }
            note = null
            noteError = false
            saving = true
            scope.launch {
                val err = try {
                    val next = withChangedBytes(from, record, a.readSettingRecord(session, what))
                    val e = a.writeSettingRecord(session, what, next, region)
                    if (e == null) done(next)
                    e
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                } finally {
                    saving = false
                }
                if (err == null) {
                    note = "Saved and read back the same."
                    noteError = false
                } else {
                    note = err
                    noteError = true
                }
            }
        }

        // Sweep item 5: the callbacks used to keep the unmerged settings object, so a change made on the radio since
        // the screen loaded was shown as the old value. Each group now shows the record that actually went out; a
        // record that no longer parses leaves the screen's values alone.
        fun saved(what: Int, record: ByteArray) {
            when (what) {
                SettingWhat.SETTINGS -> general = runCatching { GeneralSettings.parse(record) }.getOrNull() ?: general
                SettingWhat.APRS -> aprs = runCatching { AprsSettings.parse(record) }.getOrNull() ?: aprs
                SettingWhat.RADIO -> radio = runCatching { RadioSettings.parse(record) }.getOrNull() ?: radio
            }
        }

        Text(
            "Read the radio's own settings and change them here, in the same nine groups as MENU 0. " +
                "Each save is read back; only a matching read-back counts.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        )
        if (loading) {
            Text("Reading the three settings records…", modifier = Modifier.padding(vertical = 8.dp))
            return@Column
        }
        problem?.let { Banner(it, modifier = Modifier.padding(bottom = 8.dp)) }

        GroupTitle("1 Watch and scan")
        val r0 = radio
        if (r0 == null) {
            Text("The radio record did not read; the rest of this group stays on the radio (MENU 0 1).")
        } else {
            // Sweep item 5: keyed on the session, not on the record, so saving another group does not reset an edit here.
            var watch by remember(session, r0.watch) { mutableStateOf(r0.watch) }
            var bsave by remember(session, r0.batterySave) { mutableStateOf(r0.batterySave) }
            ChoiceRow("Watch", listOf("Off", "A", "A+B"), watch) { watch = it }
            ChoiceRow("Battery save", listOf("Off", "1", "2", "3"), bsave) { bsave = it }
            Text("Scan lists, resume and priority stay on the radio (MENU 0 1).", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val next = r0.copy(watch = watch, batterySave = bsave)
                save(SettingWhat.RADIO, r0.encode(), next.encode(), next.validate()) { saved(SettingWhat.RADIO, it) }
            }) { Text("Save watch and battery") }
        }

        GroupTitle("2 Channels")
        val g0 = general
        if (g0 == null) {
            Text("The general settings did not read; channels stay on the radio (MENU 0 2).")
        } else {
            val home = homeChannel(g0.record)
            KeyValue("Home channel", home?.let { "${it + 1}" } ?: "none")
            // The FM block starts at byte 93; a record from an older radio can end before
            // it, so those rows are shown only when the bytes exist.
            if (!g0.fmFieldsPresent) {
                Text(
                    "FM broadcast settings need a radio with the newer general settings.",
                    style = small(),
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                KeyValue("FM broadcast", fmFreqText(g0.record))
                var fmStep by remember(session, g0.fmStep) { mutableStateOf(g0.fmStep) }
                var fmAgc by remember(session, g0.fmAgc) { mutableStateOf(g0.fmAgc) }
                var fmMonitor by remember(session, g0.fmMonitor) { mutableStateOf(g0.fmMonitor) }
                var fmSleep by remember(session, g0.fmSleep) { mutableStateOf(g0.fmSleep) }
                ChoiceRow("FM step", GeneralSettings.FM_STEPS, fmStep) { fmStep = it }
                ChoiceRow("FM AGC", GeneralSettings.FM_AGC, fmAgc) { fmAgc = it }
                SwitchRow("FM monitor", fmMonitor) { fmMonitor = it }
                ChoiceRow("FM sleep", GeneralSettings.FM_SLEEP, fmSleep) { fmSleep = it }
                fmUnknown(g0.fmStep, g0.fmAgc, g0.fmSleep)?.let {
                    Text(it, style = small(), modifier = Modifier.padding(top = 4.dp))
                }
                Text("Browsing, zones and packs stay on the radio (MENU 0 2).", style = small(), modifier = Modifier.padding(top = 4.dp))
                Button(enabled = !saving, onClick = {
                    val next = g0.withFmStep(fmStep).withFmAgc(fmAgc).withFmMonitor(fmMonitor).withFmSleep(fmSleep)
                    save(SettingWhat.SETTINGS, g0.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
                }) { Text("Save FM broadcast") }
            }
        }

        GroupTitle("3 Tools")
        Text("Band scope, frequency counter, satellites and the other tools stay on the radio (MENU 0 3). Satellites have their own screen under More.")

        GroupTitle("4 Decoders and alerts")
        val r4 = radio
        if (r4 == null) {
            Text("The radio record did not read; decoders stay on the radio (MENU 0 4).")
        } else {
            var sound by remember(session, r4.sound) { mutableStateOf(r4.sound.toString()) }
            NumberRow("Message sound", sound, "0-5", onChange = { sound = it })
            Text("Pagers, popups and weather alerts stay on the radio (MENU 0 4).", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val v = sound.toIntOrNull()
                val next = r4.copy(sound = v ?: -1)
                save(SettingWhat.RADIO, r4.encode(), next.encode(), if (v == null) "The message sound is a number." else next.validate()) { saved(SettingWhat.RADIO, it) }
            }) { Text("Save message sound") }
        }

        GroupTitle("5 APRS")
        val a0 = aprs
        if (a0 == null) {
            Text("The APRS record did not read; APRS stays on the radio (MENU 0 5).")
        } else {
            AprsEditor(a0, session, saving) { next, invalid -> save(SettingWhat.APRS, a0.encode(), next.encode(), invalid) { saved(SettingWhat.APRS, it) } }
        }

        GroupTitle("6 GPS and time")
        val g6 = general
        if (g6 == null) {
            Text("The general settings did not read; GPS and time stay on the radio (MENU 0 6).")
        } else {
            var tz by remember(session, g6.tz) { mutableStateOf(g6.tz) }
            var clock by remember(session, g6.clock) { mutableStateOf(g6.clock) }
            var gps by remember(session, g6.clockGps) { mutableStateOf(g6.clockGps) }
            var units by remember(session, g6.units) { mutableStateOf(g6.units) }
            ChoiceRow("Time zone", GeneralSettings.TIME_ZONES.map { q -> tzName(q) }, tz.coerceIn(GeneralSettings.TIME_ZONES.indices)) { tz = it }
            ChoiceRow("Clock", GeneralSettings.CLOCKS, clock.coerceIn(GeneralSettings.CLOCKS.indices)) { clock = it }
            SwitchRow("Time from GPS", gps) { gps = it }
            ChoiceRow("Units", GeneralSettings.UNITS, units.coerceIn(GeneralSettings.UNITS.indices)) { units = it }
            val pos = radio?.let { "${it.lat / 1e7}, ${it.lon / 1e7} (fix ${it.fix}, ${it.ageSecs}s ago)" } ?: "not read"
            KeyValue("Position", pos)
            Text("Waypoints and the fixed position stay on the radio (MENU 0 6).", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val next = g6.withTz(tz).withClock(clock).withClockGps(gps).withUnits(units)
                save(SettingWhat.SETTINGS, g6.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Save GPS and time") }
        }

        GroupTitle("7 Display, sound, power")
        val g7 = general
        if (g7 == null) {
            Text("The general settings did not read; display stays on the radio (MENU 0 7).")
        } else {
            var layout by remember(session, g7.layout) { mutableStateOf(g7.layout) }
            var theme by remember(session, g7.theme) { mutableStateOf(g7.theme) }
            ChoiceRow("Home layout", GeneralSettings.LAYOUTS, layout.coerceIn(GeneralSettings.LAYOUTS.indices)) { layout = it }
            ChoiceRow("Theme", GeneralSettings.THEMES, theme.coerceIn(GeneralSettings.THEMES.indices)) { theme = it }
            Text("Backlight, power saving and timers stay on the radio (MENU 0 7).", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val next = g7.withLayout(layout).withTheme(theme)
                save(SettingWhat.SETTINGS, g7.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Save display") }
        }

        GroupTitle("8 Transmit")
        val g8 = general
        if (g8 == null) {
            Text("The general settings did not read; transmit stays on the radio (MENU 0 8).")
        } else {
            var call by remember(session, g8.callsign) { mutableStateOf(g8.callsign) }
            var callError by remember(session) { mutableStateOf<String?>(null) }
            OutlinedTextField(
                value = call,
                onValueChange = { call = it; callError = null },
                label = { Text("Callsign") },
                singleLine = true,
                isError = callError != null,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("settings-callsign"),
            )
            callError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = small()) }
            if (!g8.txTimeoutPresent) {
                Text("Timeout needs the newer general settings; it stays on the radio (MENU 0 8 1).", style = small(), modifier = Modifier.padding(top = 4.dp))
            } else {
                var timeout by remember(session, g8.txTimeout) { mutableStateOf(g8.txTimeout) }
                ChoiceRow("Timeout", GeneralSettings.TX_TIMEOUTS, timeout - 1) { timeout = it + 1 }
                if (timeout !in 1..GeneralSettings.TX_TIMEOUTS.size) {
                    Text("The radio's timeout is not one this app knows; it is kept as it is.", style = small(), modifier = Modifier.padding(top = 4.dp))
                }
                Button(enabled = !saving, onClick = {
                    val next = g8.withTxTimeout(timeout)
                    save(SettingWhat.SETTINGS, g8.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
                }) { Text("Save timeout") }
            }
            Text("VOX, mic gain and tones stay on the radio (MENU 0 8). Nothing here keys the radio.", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val next = try {
                    g8.withCallsign(call.trim())
                } catch (e: IllegalArgumentException) {
                    callError = e.message
                    return@Button
                }
                save(SettingWhat.SETTINGS, g8.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Save callsign") }
        }

        GroupTitle("9 System")
        val g9 = general
        if (g9 == null) {
            Text("The general settings did not read; system stays on the radio (MENU 0 9).")
        } else {
            var bt by remember(session, g9.bluetooth) { mutableStateOf(g9.bluetooth) }
            var same by remember(session, g9.sameAlerts) { mutableStateOf(g9.sameAlerts) }
            KeyValue("Region", "${g9.regionName()} (set on the radio)")
            SwitchRow("Bluetooth", bt) { bt = it }
            SwitchRow("SAME weather alerts", same) { same = it }
            Text("Keys, PIN, squelch and reset stay on the radio (MENU 0 9).", style = small(), modifier = Modifier.padding(top = 4.dp))
            Button(enabled = !saving, onClick = {
                val next = g9.withBluetooth(bt).withSameAlerts(same)
                save(SettingWhat.SETTINGS, g9.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Save system") }
        }

        GroupTitle("10 RX frequency calibration")
        val g10 = general
        if (g10 == null) {
            Text("The general settings did not read; the calibration stays on the radio.")
        } else {
            var refText by remember(session, g10.rxPpm) { mutableStateOf("10.00000") }
            var offsetText by remember(session, g10.rxPpm) { mutableStateOf("") }
            val refHz = refText.trim().toDoubleOrNull()?.takeIf { it > 0 }?.let { Math.round(it * 1_000_000) }
            val offsetHz = offsetText.trim().toLongOrNull()
            val measured = if (refHz != null && offsetHz != null) RxCAL.ppm(offsetHz, refHz) else null
            val corrected = if (refHz != null && offsetHz != null) RxCAL.corrected(g10.rxPpm, offsetHz, refHz) else null
            val present = g10.rxPpmPresent
            NumberRow("Reference carrier (MHz)", refText, "WWV/WWVH 5, 10 or 15") { refText = it }
            NumberRow("Measured offset (Hz)", offsetText, "shown minus true, with the stored correction applied") { offsetText = it }
            Text(
                when {
                    refHz == null || offsetHz == null -> "Enter the reference frequency and the measured offset."
                    measured == null -> "The measured offset is outside +/-${RxCAL.PPM_MAX} ppm; it is not saved."
                    corrected == null -> "The stored ${g10.rxPpm} ppm plus the measured $measured ppm is outside +/-${RxCAL.PPM_MAX} ppm; it is not saved."
                    else -> "Measured $measured ppm; the radio holds ${g10.rxPpm} ppm, so the saved correction is $corrected ppm."
                },
                style = small(), modifier = Modifier.padding(top = 4.dp),
            )
            if (!present) {
                Text("This radio firmware has no receive correction", style = small(), modifier = Modifier.padding(top = 4.dp))
            }
            val savePpm = corrected
            Button(enabled = !saving && present && savePpm != null, onClick = {
                val next = g10.withRxPpm(savePpm!!)
                save(SettingWhat.SETTINGS, g10.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Save correction") }
            Button(enabled = !saving && present, onClick = {
                val next = g10.withRxPpm(0)
                save(SettingWhat.SETTINGS, g10.record, next.record, next.validate()) { saved(SettingWhat.SETTINGS, it) }
            }) { Text("Reset to 0") }
            Text("Measured against a known carrier, receive only. Nothing here keys the radio.", style = small(), modifier = Modifier.padding(top = 4.dp))
        }

        note?.let {
            Text(
                it,
                color = if (noteError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 12.dp).testTag("settings-note"),
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun small() = MaterialTheme.typography.bodySmall

@Composable
private fun GroupTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(label: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, name ->
            FilterChip(selected = selected == i, onClick = { onPick(i) }, label = { Text(name) })
        }
    }
}

@Composable
private fun SwitchRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = onChange)
    }
}

@Composable
private fun NumberRow(label: String, value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text("$label ($hint)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

private fun tzName(q: Int): String {
    if (q == 0) return "UTC"
    val sign = if (q < 0) "-" else "+"
    val a = if (q < 0) -q else q
    return "UTC$sign${a / 4}:${if (a % 4 == 0) "00" else "${(a % 4) * 15}"}"
}

/** The home channel number (0-based), or null when none is set. */
private fun homeChannel(record: ByteArray): Int? {
    if (record.size < 99) return null
    val v = (record[97].toInt() and 0xFF) or ((record[98].toInt() and 0xFF) shl 8)
    return if (v == 0xFFFF) null else v
}

/** The FM broadcast frequency (10 kHz), read-only here: the FM screen tunes it. */
private fun fmFreqText(record: ByteArray): String {
    if (record.size < 93) return "not read"
    val freq = (record[91].toInt() and 0xFF) or ((record[92].toInt() and 0xFF) shl 8)
    return "%.1f MHz".format(freq / 100.0)
}

/** Why the radio's FM values are kept as they are, or null when this app knows them all. */
private fun fmUnknown(step: Int, agc: Int, sleep: Int): String? {
    val bad = listOfNotNull(
        "step".takeIf { step !in GeneralSettings.FM_STEPS.indices },
        "AGC".takeIf { agc !in GeneralSettings.FM_AGC.indices },
        "sleep".takeIf { sleep !in GeneralSettings.FM_SLEEP.indices },
    )
    return if (bad.isEmpty()) null else "The radio's FM ${bad.joinToString(", ")} is not one this app knows; it is kept as it is."
}

/**
 * The record to write: [now], the radio's own read, with only the bytes [record] changed from [from] applied. A save
 * then reverts nothing the person changed on the radio while this screen was open.
 */
private fun withChangedBytes(from: ByteArray, record: ByteArray, now: ByteArray): ByteArray {
    val next = now.copyOf()
    for (i in 0 until minOf(from.size, record.size, now.size)) {
        if (from[i] != record[i]) next[i] = record[i]
    }
    return next
}

@Composable
private fun AprsEditor(a0: AprsSettings, session: Long, saving: Boolean, onSave: (AprsSettings, String?) -> Unit) {
    var freq by remember(session, a0) { mutableStateOf(if (a0.f5k == 0) "" else Freq5k.text(a0.f5k)) }
    var beacon by remember(session, a0) { mutableStateOf((a0.beacon and 0x7F).toString()) }
    var beaconPaused by remember(session, a0) { mutableStateOf(a0.beacon and 0x80 != 0) }
    var power by remember(session, a0) { mutableStateOf(a0.power.coerceIn(0, 2)) }
    var path by remember(session, a0) { mutableStateOf(a0.path.coerceIn(0, 5)) }
    var custom by remember(session, a0) { mutableStateOf(asciiOf(a0.custom)) }
    var digiOn by remember(session, a0) { mutableStateOf(a0.digi and 1 != 0) }
    var digiOwn by remember(session, a0) { mutableStateOf(a0.digi and 2 != 0) }
    var digiWait by remember(session, a0) { mutableStateOf(a0.digi shr 4 and 7) }
    var afterVoice by remember(session, a0) { mutableStateOf(a0.afterVoice) }
    var ssid by remember(session, a0) { mutableStateOf(a0.ssid.toString()) }
    var fx25 by remember(session, a0) { mutableStateOf(a0.fx25) }
    var sound by remember(session, a0) { mutableStateOf(a0.sound.toString()) }
    var symbol by remember(session, a0) { mutableStateOf(a0.symbol.toString()) }
    var txDelay by remember(session, a0) { mutableStateOf(a0.txDelay.toString()) }
    var txLevel by remember(session, a0) { mutableStateOf(a0.txLevel.coerceIn(0, 2)) }
    var comment by remember(session, a0) { mutableStateOf(a0.commentText()) }
    var ambiguity by remember(session, a0) { mutableStateOf(a0.ambiguity.coerceIn(0, 4)) }
    var micE by remember(session, a0) { mutableStateOf(a0.micE.toString()) }
    var telemetry by remember(session, a0) { mutableStateOf(a0.telemetry) }
    var replyOn by remember(session, a0) { mutableStateOf(a0.reply and 1 != 0) }
    var replyDelay by remember(session, a0) { mutableStateOf(a0.reply shr 4 and 3) }
    var replyTo by remember(session, a0) { mutableStateOf(asciiOf(a0.replyTo)) }
    var replyText by remember(session, a0) { mutableStateOf(asciiOf(a0.replyText)) }
    var textEvery by remember(session, a0) { mutableStateOf(a0.textEvery.coerceIn(0, 3)) }
    var retries by remember(session, a0) { mutableStateOf(a0.retries.coerceIn(0, 4)) }
    var format by remember(session, a0) { mutableStateOf(a0.positionFormat.coerceIn(0, 2)) }

    NumberRow("Frequency MHz (blank keeps the region's)", freq, "64-300", onChange = { freq = it })
    NumberRow("Beacon mode", beacon, "0-17", onChange = { beacon = it })
    SwitchRow("Beacon paused", beaconPaused) { beaconPaused = it }
    ChoiceRow("Power", listOf("Low", "Mid", "High"), power) { power = it }
    ChoiceRow("Path", AprsSettings.PATH_NAMES, path) { path = it }
    OutlinedTextField(custom, { custom = it }, label = { Text("Custom path (WIDE2-2)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    SwitchRow("Digipeater on", digiOn) { digiOn = it }
    SwitchRow("Digipeater answers my callsign", digiOwn) { digiOwn = it }
    ChoiceRow("Digipeater wait", listOf("0 s", "1 s", "2 s", "3 s", "4 s", "5 s"), digiWait.coerceIn(0, 5)) { digiWait = it }
    SwitchRow("Beacon after voice", afterVoice) { afterVoice = it }
    NumberRow("SSID", ssid, "0-15", onChange = { ssid = it })
    ChoiceRow("FX.25 check bytes", listOf("Off", "16", "32", "64"), AprsSettings.FX25.indexOf(fx25).coerceAtLeast(0)) { fx25 = AprsSettings.FX25.elementAt(it) }
    NumberRow("Message sound", sound, "0-5", onChange = { sound = it })
    NumberRow("Symbol", symbol, "0-9", onChange = { symbol = it })
    NumberRow("TX delay (10 ms)", txDelay, "10-100", onChange = { txDelay = it })
    ChoiceRow("Deviation", listOf("0", "1", "2"), txLevel) { txLevel = it }
    OutlinedTextField(comment, { comment = it }, label = { Text("Comment (up to 40 characters)") }, singleLine = false, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    ChoiceRow("Ambiguity", listOf("Exact", "1", "2", "3", "4"), ambiguity) { ambiguity = it }
    NumberRow("Mic-E status", micE, "0-7", onChange = { micE = it })
    SwitchRow("Telemetry", telemetry) { telemetry = it }
    SwitchRow("Auto reply on", replyOn) { replyOn = it }
    ChoiceRow("Auto reply delay", listOf("0", "1", "2", "3"), replyDelay.coerceIn(0, 3)) { replyDelay = it }
    OutlinedTextField(replyTo, { replyTo = it }, label = { Text("Reply to (up to 9)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    OutlinedTextField(replyText, { replyText = it }, label = { Text("Reply (up to 45 characters)") }, singleLine = false, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    ChoiceRow("Beacon text rate", listOf("All", "Every 2nd", "Every 4th", "Every 8th"), textEvery) { textEvery = it }
    ChoiceRow("Message retries", listOf("0", "1", "2", "3", "4"), retries) { retries = it }
    ChoiceRow("Position format", listOf("Uncompressed", "Compressed", "Mic-E"), format) { format = it }

    Button(
        onClick = {
            val typed = if (freq.isBlank()) Result.success(0) else Freq5k.parse(freq)
            val next = a0.copy(
                f5k = typed.getOrDefault(0),
                beacon = ((beacon.toIntOrNull() ?: -1) and 0x7F) or (if (beaconPaused) 0x80 else 0),
                power = power,
                path = path,
                digi = (if (digiOn) 1 else 0) or (if (digiOwn) 2 else 0) or (digiWait shl 4),
                afterVoice = afterVoice,
                ssid = ssid.toIntOrNull() ?: -1,
                custom = padded(custom.uppercase(), AprsSettings.CUSTOM_LEN),
                fx25 = fx25,
                sound = sound.toIntOrNull() ?: -1,
                symbol = symbol.toIntOrNull() ?: -1,
                txDelay = txDelay.toIntOrNull() ?: -1,
                txLevel = txLevel,
                comment = padded(comment, AprsSettings.COMMENT_LEN),
                ambiguity = ambiguity,
                micE = micE.toIntOrNull() ?: -1,
                telemetry = telemetry,
                reply = (if (replyOn) 1 else 0) or (replyDelay shl 4),
                replyTo = padded(replyTo.uppercase(), AprsSettings.REPLY_TO_LEN),
                replyText = padded(replyText, AprsSettings.REPLY_TEXT_LEN),
                textEvery = textEvery,
                retries = retries,
                positionFormat = format,
            )
            onSave(next, typed.exceptionOrNull()?.message ?: next.validate())
        },
        enabled = !saving,
        modifier = Modifier.padding(top = 8.dp).testTag("settings-save-aprs"),
    ) { Text("Save APRS settings") }
    Text("The digipeater's Full mode is armed on the radio (MENU 0 5 7).", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
}

private fun asciiOf(b: ByteArray): String {
    val n = b.indexOf(0.toByte()).let { if (it < 0) b.size else it }
    return String(b.copyOfRange(0, n), Charsets.US_ASCII)
}

private fun padded(s: String, n: Int): ByteArray {
    val raw = s.toByteArray(Charsets.US_ASCII).copyOf(n)
    return raw
}
