// Copyright (c) 2026 billjr99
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.AprsMailUi

/**
 * APRSLink (Winlink's WLNK-1 gateway) email over ordinary APRS messages. Login, compose line by line with the ack of
 * each line, `/EX` to send, then list and read the inbox. Sending goes through the radio's existing APRS transmit
 * path with the user's confirmation on every line; APRS is public, and the screen says so.
 */
@Composable
fun AprsMailScreen(ui: AprsMailUi, a: AppActions) {
    var readNumber by remember { mutableStateOf("") }

    Column(
        Modifier.verticalScroll(rememberScrollState()).testTag("screen-aprsmail").padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle("APRSLink email (WLNK-1)")
        Text(
            "Winlink email over APRS. Every line is one APRS message to WLNK-1, and each waits for its acknowledgement " +
                "before the next goes out. APRS is public: anything you send can be heard by anyone, and the gateway's " +
                "replies come back over the air. Your password is typed for one exchange and is never stored.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            ui.password, { a.mailPassword(it) }, label = { Text("Winlink password (this exchange only)") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("aprsmail-password"),
        )
        Button(
            onClick = { a.mailLogin(ui.password) },
            enabled = !ui.busy && ui.password.isNotEmpty(),
            modifier = Modifier.testTag("aprsmail-login"),
        ) { Text("Log in to WLNK-1") }

        OutlinedTextField(
            ui.to, { a.mailTo(it) }, label = { Text("To (address or callsign)") },
            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("aprsmail-to"),
        )
        OutlinedTextField(
            ui.subject, { a.mailSubject(it) }, label = { Text("Subject") },
            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("aprsmail-subject"),
        )
        Button(
            onClick = { a.mailBegin(ui.to, ui.subject) },
            enabled = !ui.busy && ui.to.isNotBlank() && ui.subject.isNotBlank(),
            modifier = Modifier.testTag("aprsmail-begin"),
        ) { Text("Start compose (SP)") }

        OutlinedTextField(
            ui.line, { a.mailLine(it) }, label = { Text("Body line") },
            modifier = Modifier.fillMaxWidth().testTag("aprsmail-line"),
        )
        Button(
            onClick = { a.mailSendLine(ui.line) },
            enabled = !ui.busy && ui.composing && ui.line.isNotBlank(),
            modifier = Modifier.testTag("aprsmail-send-line"),
        ) { Text("Send line") }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { a.mailFinish() },
                enabled = !ui.busy && ui.composing && ui.lines.isNotEmpty() && ui.failure == null,
                modifier = Modifier.testTag("aprsmail-finish"),
            ) { Text("Finish and send (/EX)") }
            OutlinedButton(
                onClick = { a.mailCancel() },
                enabled = !ui.busy && !ui.complete && ui.failure == null,
                modifier = Modifier.testTag("aprsmail-cancel"),
            ) { Text("Cancel") }
        }

        if (ui.lines.isNotEmpty() || ui.complete || ui.failure != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Compose", style = MaterialTheme.typography.titleSmall)
                    for ((i, line) in ui.lines.withIndex()) {
                        Text("${i + 1}. $line", style = MaterialTheme.typography.bodySmall)
                    }
                    if (ui.complete) Text("Sent.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    ui.failure?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }

        SectionTitle("Inbox")
        OutlinedButton(
            onClick = { a.mailRefreshInbox() },
            enabled = !ui.busy,
            modifier = Modifier.testTag("aprsmail-list"),
        ) { Text("List messages (L)") }
        for (reply in ui.inbox) {
            Text(
                reply.number.ifBlank { "−" } + "  " + reply.raw,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("aprsmail-reply"),
            )
        }
        OutlinedTextField(
            readNumber, { readNumber = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text("Read message number") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("aprsmail-read-number"),
        )
        Button(
            onClick = { a.mailRead(readNumber) },
            enabled = !ui.busy && readNumber.isNotBlank(),
            modifier = Modifier.testTag("aprsmail-read"),
        ) { Text("Read (R#)") }
        ui.read?.let {
            Card(Modifier.fillMaxWidth()) {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
            }
        }

        ui.note?.let { Banner(it, bad = it.contains("refused") || it.contains("no acknowledgement"), modifier = Modifier.testTag("aprsmail-note")) }
        if (ui.busy) Text("Working…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
