// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.QuickMessage
import dev.lodestone.companion.protocol.RadioContact
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/**
 * The radio's nine quick messages (TEXT-7, LINK-54): the texts its own APRS compose offers. Edit one to make it
 * yours, or reset it to the text the radio shipped with.
 */
@Composable
fun QuickMessagesScreen(messages: List<QuickMessage>, c: ConnectionUi, a: AppActions) {
    val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
    var editing by remember { mutableStateOf<QuickMessage?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(16.dp).testTag("quick-messages-tab")) {
        Text("Quick Messages", style = MaterialTheme.typography.headlineSmall)
        Text(
            "The radio's canned APRS texts, in the order its own Quick list shows them. Edit one to make it yours; reset it to the radio's text.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
        )
        if (!ready) {
            Banner("Connect to a radio (More, Connect) to read and edit its quick messages.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        note?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 12.dp).testTag("quick-note")) }
        if (messages.isEmpty()) {
            Text("The radio has not sent its quick messages.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 24.dp).testTag("quick-empty"))
        } else LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
            items(messages, key = { it.index }) { m -> QuickRow(m) { editing = m } }
        }
    }
    editing?.let { m ->
        QuickEditor(
            message = m,
            onDismiss = { editing = null },
            onSave = { text -> editing = null; a.saveQuickMessage(m.index, text) { note = it } },
            onReset = { editing = null; a.saveQuickMessage(m.index, null) { note = it } },
        )
    }
}

@Composable
private fun QuickRow(m: QuickMessage, onEdit: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("quick-${m.index}")) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${m.index + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(24.dp))
            Column(Modifier.weight(1f)) {
                Text(m.text.ifBlank { "(empty)" }, style = MaterialTheme.typography.bodyLarge)
                Text(if (m.own) "Your text" else "The radio's text", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onEdit, modifier = Modifier.testTag("quick-edit-${m.index}")) { Icon(Icons.Filled.Edit, "Edit quick message ${m.index + 1}") }
        }
    }
}

@Composable
private fun QuickEditor(message: QuickMessage, onDismiss: () -> Unit, onSave: (String) -> Unit, onReset: () -> Unit) {
    var text by remember(message.index) { mutableStateOf(message.text) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quick message ${message.index + 1}") },
        text = {
            Column {
                OutlinedTextField(
                    text, { text = it.take(QuickMessage.MAX_TEXT) }, label = { Text("Text") }, minLines = 2,
                    supportingText = { Text("${text.length} / ${QuickMessage.MAX_TEXT}") }, modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "The radio sends this text as it is. It holds printable characters, without the bar, tilde or brace.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank(), modifier = Modifier.testTag("quick-save")) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = onReset, modifier = Modifier.testTag("quick-reset")) { Text("Reset") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/** The radio's contact book (APRS-42, LINK-55): callsigns and names, added by callsign and deleted by callsign. */
@Composable
fun ContactsScreen(contacts: List<RadioContact>, c: ConnectionUi, a: AppActions) {
    val ready = c.stage == Stage.Ready && c.mode == LinkMode.Link
    var call by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<RadioContact?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(16.dp).testTag("contacts-list")) {
        Text("Contacts", style = MaterialTheme.typography.headlineSmall)
        Text(
            "The radio's saved stations, in callsign order. A contact is a callsign and a name; the radio's own contact list uses the same book.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
        )
        if (!ready) {
            Banner("Connect to a radio (More, Connect) to read and edit its contacts.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        note?.let { Banner(it, bad = true, modifier = Modifier.padding(top = 12.dp).testTag("contacts-note")) }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(call, { call = it.uppercase().filter { ch -> ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' }.take(9) },
                label = { Text("Callsign") }, singleLine = true, modifier = Modifier.weight(1f).testTag("contact-call"))
            OutlinedTextField(name, { name = it.take(12) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.weight(1f).testTag("contact-name"))
        }
        Button(
            onClick = { a.saveRadioContact(call, name) { if (it == null) { call = ""; name = "" }; note = it } },
            enabled = call.length >= 3,
            modifier = Modifier.padding(top = 8.dp).testTag("contact-add"),
        ) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Add contact") }
        if (contacts.isEmpty()) {
            Text("The radio has no contacts.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 24.dp).testTag("contacts-empty"))
        } else LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
            items(contacts, key = { it.index }) { contact ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("contact-${contact.index}"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(contact.call, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (contact.name.isNotBlank()) Text(contact.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { deleting = contact }, modifier = Modifier.testTag("contact-delete-${contact.index}")) { Icon(Icons.Filled.Delete, "Delete ${contact.call}") }
                }
            }
        }
    }
    deleting?.let { contact ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this contact?") },
            text = { Text("${contact.call} will be removed from the radio's contact book. It cannot be undone.") },
            confirmButton = {
                TextButton(onClick = { deleting = null; a.deleteRadioContact(contact) { note = it } }, modifier = Modifier.testTag("contact-delete-confirm")) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } },
        )
    }
}
