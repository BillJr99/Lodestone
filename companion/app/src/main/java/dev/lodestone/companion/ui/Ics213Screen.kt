// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.Ics213Form
import dev.lodestone.companion.data.Ics213Sending
import dev.lodestone.companion.data.ICS213_MAX_MESSAGE
import dev.lodestone.companion.data.ics213FullText
import dev.lodestone.companion.data.ics213Parts
import dev.lodestone.companion.data.ics213Validate
import dev.lodestone.companion.data.ics213WithDate
import dev.lodestone.companion.data.ics213Wire

/**
 * The ICS-213 general message form. Send splits the body into numbered APRS messages ("ICS213 n/m: ...")
 * over the existing message path; Share hands the whole message to another app as plain text (the same
 * text a later Winlink delivery would carry).
 */
@Composable
fun Ics213Screen(note: String?, sending: Ics213Sending?, a: AppActions, shareText: (subject: String, text: String) -> Unit) {
    var to by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") }
    var subject by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf("") }
    var approvedBy by remember { mutableStateOf("") }
    val form = Ics213Form(to, from, subject, message, reply, approvedBy)
    val problems = ics213Validate(form)
    // What the send really queues: the header fields lead the numbered parts.
    val parts = if (message.isBlank()) emptyList() else ics213Parts(ics213FullText(form))

    Column(
        Modifier.verticalScroll(rememberScrollState()).testTag("screen-ics213").padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle("ICS-213 general message")
        Text(
            "The incident general message form. Send hands it to the radio as numbered APRS messages, each with an ICS213 n/m header so the receiving station can reassemble it in order. The From, Subject, Reply and Approved-by fields lead the parts, and each part waits for the radio's small outgoing queue to free up before the next one is queued.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(to, { to = it.uppercase().take(9); a.clearIcs213Note() }, label = { Text("To (callsign, e.g. N0CALL-9)") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ics213-to"))
        OutlinedTextField(from, { from = it.take(60); a.clearIcs213Note() }, label = { Text("From (name and position)") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ics213-from"))
        OutlinedTextField(subject, { subject = it.take(60); a.clearIcs213Note() }, label = { Text("Subject") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ics213-subject"))
        OutlinedTextField(message, { message = it.take(ICS213_MAX_MESSAGE); a.clearIcs213Note() }, label = { Text("Message") }, minLines = 5, modifier = Modifier.fillMaxWidth().testTag("ics213-message"),
            supportingText = { Text("${message.length} / $ICS213_MAX_MESSAGE") })
        OutlinedTextField(reply, { reply = it.take(120); a.clearIcs213Note() }, label = { Text("Reply or action requested (optional)") }, minLines = 2, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(approvedBy, { approvedBy = it.take(60); a.clearIcs213Note() }, label = { Text("Approved by (name and position, optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())

        if (message.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Will be sent as ${parts.size} APRS message${if (parts.size == 1) "" else "s"}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("ics213-part-count"))
                    for (part in parts) {
                        Text(part, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        for (problem in problems) {
            Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("ics213-problem"))
        }
        Button(
            onClick = { a.sendIcs213(form) },
            // One send at a time: while parts are being queued the button is off, so a second tap
            // cannot start a second loop and transmit the message twice.
            enabled = problems.isEmpty() && sending == null,
            modifier = Modifier.testTag("ics213-send"),
        ) { Text(if (sending == null) "Send as APRS messages" else "Sending part ${sending.part} of ${sending.total}") }
        if (sending != null) {
            Text(
                "Sending part ${sending.part} of ${sending.total}; the button comes back when the message is queued.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("ics213-sending"),
            )
        }
        OutlinedButton(
            onClick = { shareText(subject.ifBlank { "ICS-213 general message" }, ics213Wire(ics213WithDate(form))) },
            enabled = subject.isNotBlank() || message.isNotBlank(),
        ) { Text("Share as plain text") }
        when (note) {
            null -> {}
            // A note that says a part was not sent needs attention even though earlier parts went out.
            else -> Banner(note, bad = !note.startsWith("Sent ") || note.contains("not sent"), modifier = Modifier.testTag("ics213-note"))
        }
        Text(
            "The radio transmits each part under its own rules: the callsign set on the radio, its APRS path, and Dry TX if that is on. Winlink delivery is a later addition.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
