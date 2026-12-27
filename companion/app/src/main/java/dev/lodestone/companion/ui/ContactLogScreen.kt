// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.Adif
import dev.lodestone.companion.data.Contact
import dev.lodestone.companion.data.validContactFreq
import dev.lodestone.companion.protocol.Geo
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The contact log: stations worked or heard, newest first, with a form that only an explicit Save turns into an
 * entry, a heard-station quick-fill row that prefills the form without saving, per-entry edit and delete, Clear log
 * behind a confirm, and Share ADIF (the export itself lives in the AppViewModel, which owns the store).
 */
@Composable
fun ContactLogScreen(u: AppUiState, a: AppActions) {
    var editor by remember { mutableStateOf<Contact?>(null) }
    var confirmingClear by remember { mutableStateOf(false) }
    var confirmingDelete by remember { mutableStateOf<Contact?>(null) }
    val stations = u.stations.filter { it.lat != null && it.lon != null }

    Column(Modifier.verticalScroll(rememberScrollState()).testTag("screen-contacts")) {
        Banner(
            "The log is kept on this phone. Sharing writes an .adi file; nothing is sent to the radio.",
            modifier = Modifier.padding(top = 8.dp),
        )
        u.contactError?.let { Banner(it, modifier = Modifier.padding(top = 8.dp).testTag("contact-error")) }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { editor = blankContact(u) }, modifier = Modifier.testTag("contact-new")) { Text("Log contact") }
            OutlinedButton(onClick = { a.shareAdifSnapshot() }, enabled = u.contacts.isNotEmpty(), modifier = Modifier.testTag("contact-share")) { Text("Share ADIF") }
            OutlinedButton(onClick = { confirmingClear = true }, enabled = u.contacts.isNotEmpty(), modifier = Modifier.testTag("contact-clear")) { Text("Clear log") }
        }

        if (stations.isNotEmpty()) {
            SectionTitle("Heard stations (tap to fill the form)")
            Column(Modifier.testTag("contact-quickfill")) {
                for (s in stations.take(6)) {
                    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text(s.call, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${dev.lodestone.companion.data.gridSquare(s.lat!!, s.lon!!)}" + (u.radio?.let { r -> r.latitude?.let { lat -> r.longitude?.let { lon -> "  ${"%.1f".format(Locale.US, Geo.distanceKm(lat, lon, s.lat, s.lon!!))} km" } } } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            TextButton(onClick = { editor = blankContact(u).copy(callsign = s.call, stationLat = s.lat, stationLon = s.lon) }, modifier = Modifier.testTag("contact-fill-${s.call}")) { Text("Fill") }
                        }
                    }
                }
            }
        }

        SectionTitle("Contacts (${u.contacts.size})")
        if (u.contacts.isEmpty()) {
            Text("No contacts yet.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("contacts-empty"))
        } else {
            for (c in u.contacts) {
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(c.callsign, style = MaterialTheme.typography.titleSmall)
                            Text("${formatMhz(c.freqMhz)} MHz ${c.mode}", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(utc(c.epochMs) + distance(c), style = MaterialTheme.typography.bodySmall)
                        if (c.rstSent != null || c.rstRcvd != null) Text("RST ${c.rstSent ?: "-"}/${c.rstRcvd ?: "-"}", style = MaterialTheme.typography.bodySmall)
                        if (c.name != null) Text(c.name, style = MaterialTheme.typography.bodySmall)
                        if (c.comment != null) Text(c.comment, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { editor = c }, modifier = Modifier.testTag("contact-edit-${c.id}")) { Text("Edit") }
                            TextButton(onClick = { confirmingDelete = c }, modifier = Modifier.testTag("contact-delete-${c.id}")) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    editor?.let { c ->
        ContactEditor(c, isNew = c.id.isBlank(), onCancel = { editor = null }, onSave = { done ->
            if (c.id.isBlank()) a.logContact(done) else a.updateContact(done)
            editor = null
        })
    }

    confirmingDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text("Delete this contact?") },
            text = { Text("${c.callsign} on ${formatMhz(c.freqMhz)} MHz will be removed from this phone. It cannot be undone.") },
            confirmButton = { TextButton(onClick = { a.deleteContact(c.id); confirmingDelete = null }, modifier = Modifier.testTag("contact-delete-confirm")) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmingDelete = null }, modifier = Modifier.testTag("contact-delete-keep")) { Text("Keep") } },
        )
    }

    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Clear the log?") },
            text = { Text("This removes every contact on this phone. It cannot be undone.") },
            confirmButton = { TextButton(onClick = { a.clearContacts(); confirmingClear = false }, modifier = Modifier.testTag("contact-clear-confirm")) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text("Keep") } },
        )
    }
}

/** The form: callsign, frequency, mode, RST both ways, name and comment. Save is the only way to create an entry. */
@Composable
private fun ContactEditor(c: Contact, isNew: Boolean, onCancel: () -> Unit, onSave: (Contact) -> Unit) {
    var callsign by remember { mutableStateOf(c.callsign) }
    var freq by remember { mutableStateOf(if (c.freqMhz > 0.0) "%.5f".format(Locale.US, c.freqMhz) else "") }
    var mode by remember { mutableStateOf(c.mode) }
    var rstSent by remember { mutableStateOf(c.rstSent ?: "") }
    var rstRcvd by remember { mutableStateOf(c.rstRcvd ?: "") }
    var name by remember { mutableStateOf(c.name ?: "") }
    var comment by remember { mutableStateOf(c.comment ?: "") }
    val modes = listOf("FM", "AM", "USB", "LSB", "CW")
    val canSave = contactFormValid(callsign, freq, mode)

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (isNew) "Log a contact" else "Edit the contact") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(callsign, { callsign = cleanCallsign(it) }, label = { Text("Callsign") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("contact-callsign"))
                OutlinedTextField(freq, { freq = it }, label = { Text("Frequency (MHz)") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("contact-freq"))
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (m in modes) {
                        val on = mode == m
                        if (on) Button(onClick = { mode = m }, modifier = Modifier.testTag("contact-mode-$m")) { Text(m) }
                        else OutlinedButton(onClick = { mode = m }, modifier = Modifier.testTag("contact-mode-$m")) { Text(m) }
                    }
                }
                OutlinedTextField(rstSent, { rstSent = it }, label = { Text("RST sent") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("contact-rst-sent"))
                OutlinedTextField(rstRcvd, { rstRcvd = it }, label = { Text("RST received") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("contact-rst-rcvd"))
                OutlinedTextField(name, { name = it.take(64) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("contact-name"))
                OutlinedTextField(comment, { comment = it.take(200) }, label = { Text("Comment") }, modifier = Modifier.fillMaxWidth().testTag("contact-comment"))
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        c.copy(
                            callsign = cleanCallsign(callsign),
                            freqMhz = freq.toDoubleOrNull() ?: 0.0,
                            mode = mode,
                            rstSent = rstSent.ifBlank { null },
                            rstRcvd = rstRcvd.ifBlank { null },
                            name = name.ifBlank { null }?.take(64),
                            comment = comment.ifBlank { null }?.take(200),
                        ),
                    )
                },
                enabled = canSave,
                modifier = Modifier.testTag("contact-save"),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag("contact-cancel")) { Text("Cancel") } },
    )
}

/** A form's starting values: now, the active slot's frequency, its mode when it maps, and the radio's position. */
private fun blankContact(u: AppUiState): Contact {
    val slot = u.radio?.let { r -> r.slots.getOrNull(r.activeSlot) }
    return Contact(
        id = "",
        callsign = "",
        epochMs = System.currentTimeMillis(),
        freqMhz = slot?.freqMhz ?: 146.52,
        // Prefilled only when the radio is connected and its slot mode maps; otherwise the operator must choose one.
        mode = slot?.let { Adif.modeFor(it.mode) } ?: "",
        stationLat = null,
        stationLon = null,
        ownLat = u.radio?.latitude,
        ownLon = u.radio?.longitude,
    )
}

private fun utc(ms: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US).withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(ms)) + " UTC"

private fun distance(c: Contact): String {
    val lat = c.ownLat ?: return ""
    val lon = c.ownLon ?: return ""
    val slat = c.stationLat ?: return ""
    val slon = c.stationLon ?: return ""
    return "  ${"%.1f".format(Locale.US, Geo.distanceKm(lat, lon, slat, slon))} km"
}

/**
 * A callsign as the log keeps it: upper case, only letters, digits and the slash of portable calls. An APRS SSID
 * (the `-9` of `N0CALL-9`) is not part of a licensed call, so everything from the first dash on is dropped.
 */
internal fun cleanCallsign(raw: String): String = raw.substringBefore('-').uppercase(Locale.US).filter { it in 'A'..'Z' || it in '0'..'9' || it == '/' }

/** The form may be saved with a call sign, a finite in-range frequency, and a chosen mode. */
internal fun contactFormValid(callsign: String, freq: String, mode: String): Boolean {
    val mhz = freq.toDoubleOrNull()
    return cleanCallsign(callsign).isNotEmpty() && mhz != null && validContactFreq(mhz) && mode.isNotBlank()
}

/** A frequency for display: MHz to the 10 Hz the log keeps, at least three decimals, never exponent notation. */
internal fun formatMhz(mhz: Double): String = "%.5f".format(Locale.US, mhz).trimEnd('0').let { t ->
    val dot = t.indexOf('.')
    if (t.length - dot - 1 < 3) t + "0".repeat(3 - (t.length - dot - 1)) else t
}
