// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.session.Diagnostics
import dev.lodestone.companion.session.DeviceFacts
import dev.lodestone.companion.session.ReportNotes
import dev.lodestone.companion.session.ReportOptions
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/** Fetch token. A late page is kept only when all three fields still match. */
data class LogToken(val optInGeneration: Int, val deviceAddress: String?, val session: Long)

/**
 * Report screen state. [acceptPage] is the late-page check: the device id alone is not enough.
 */
class ReportController {
    var optInGeneration by mutableStateOf(0)
    var includeLog by mutableStateOf(false)
    var callsignOn by mutableStateOf(false)
    var namesOn by mutableStateOf(false)
    var textOn by mutableStateOf(false)
    var records by mutableStateOf<List<LogRecord>>(emptyList())
    var logError by mutableStateOf<String?>(null)
    var cleared by mutableStateOf(false)
    var token by mutableStateOf(LogToken(0, null, 0L))
    var did by mutableStateOf("")
    var expected by mutableStateOf("")
    var got by mutableStateOf("")

    fun currentToken(deviceAddress: String?, session: Long) = LogToken(optInGeneration, deviceAddress, session)

    fun onOptInChanged(on: Boolean, deviceAddress: String?, session: Long): LogToken {
        optInGeneration += 1
        includeLog = on
        records = emptyList()
        logError = null
        val started = currentToken(deviceAddress, session)
        token = started
        return started
    }

    fun onRadioChanged() {
        val hadLog = includeLog || records.isNotEmpty()
        optInGeneration += 1
        includeLog = false
        records = emptyList()
        logError = null
        if (hadLog) cleared = true
        token = currentToken(token.deviceAddress, token.session)
    }

    /** Returns false when the page is stale. A matching device id with a newer session is stale. */
    fun acceptPage(started: LogToken, deviceAddress: String?, session: Long, page: List<LogRecord>): Boolean {
        if (!includeLog || started != currentToken(deviceAddress, session)) return false
        records = page
        logError = null
        cleared = false
        return true
    }

    fun acceptFailure(started: LogToken, deviceAddress: String?, session: Long, message: String?) {
        if (!includeLog || started != currentToken(deviceAddress, session)) return
        records = emptyList()
        logError = if (message == Diagnostics.PIN_MESSAGE) Diagnostics.PIN_MESSAGE else "Log read failed"
    }
}

@Composable
fun ReportScreen(ui: AppUiState, a: AppActions, controller: ReportController? = null) {
    val seed = ui.report
    val seeded = remember(seed) {
        ReportController().apply {
            records = seed.records
            includeLog = seed.includeLog
            callsignOn = seed.callsign
            namesOn = seed.names
            textOn = seed.eventText
            did = seed.did
            expected = seed.expected
            got = seed.got
            if (seed.includeLog) {
                optInGeneration = 1
                token = LogToken(1, null, 0L)
            }
        }
    }
    val box = controller ?: seeded
    val c = ui.connection
    val deviceNow = remember { mutableStateOf(c.device?.id) }
    deviceNow.value = c.device?.id
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(c.device?.id, c.stage) {
        if (!armed) {
            armed = true
            return@LaunchedEffect
        }
        box.onRadioChanged()
    }

    val facts = DeviceFacts(
        androidRelease = android.os.Build.VERSION.RELEASE ?: "",
        sdk = android.os.Build.VERSION.SDK_INT,
        model = android.os.Build.MODEL ?: "",
        appVersionName = ui.settings.versionName,
        appVersionCode = ui.settings.versionCode,
    )
    val options = ReportOptions(box.callsignOn, box.namesOn, box.textOn, box.includeLog)
    val notes = ReportNotes(box.did, box.expected, box.got)
    val text = remember(facts, c, ui.radio, ui.kiss, box.records, options, notes, box.logError) {
        Diagnostics.build(facts, c, ui.radio, ui.kiss, box.records, options, notes, box.logError)
    }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen-report")) {
        Text("Report a problem", style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
        OutlinedTextField(box.did, { box.did = it }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("report-did"), label = { Text("What I did") })
        OutlinedTextField(box.expected, { box.expected = it }, modifier = Modifier.fillMaxWidth().testTag("report-expected"), label = { Text("What I expected") })
        OutlinedTextField(box.got, { box.got = it }, modifier = Modifier.fillMaxWidth().testTag("report-got"), label = { Text("What I got") })
        Text(Diagnostics.CAVEAT, modifier = Modifier.padding(top = 8.dp).testTag("report-caveat"))
        if (box.cleared) Text(Diagnostics.CLEARED, modifier = Modifier.padding(top = 8.dp).testTag("report-cleared"))
        val logReady = c.stage == Stage.Ready && c.mode == LinkMode.Link
        if (!logReady) {
            Text(
                "Connect in Link mode to read the log.",
                modifier = Modifier.padding(top = 8.dp).testTag("report-log-needs-link"),
            )
        }
        SwitchRow("Include the radio's event log", box.includeLog, "report-log", enabled = logReady) { on ->
            if (!logReady) return@SwitchRow
            val started = box.onOptInChanged(on, deviceNow.value, a.sessionId())
            if (!on) return@SwitchRow
            a.readLog { result ->
                val device = deviceNow.value
                val session = a.sessionId()
                result.onSuccess { page -> box.acceptPage(started, device, session, page) }
                result.onFailure { err -> box.acceptFailure(started, device, session, err.message) }
            }
        }
        SwitchRow("Include the owner callsign", box.callsignOn, "report-callsign") { box.callsignOn = it }
        SwitchRow("Include names", box.namesOn, "report-names") { box.namesOn = it }
        SwitchRow("Include event text", box.textOn, "report-text") { box.textOn = it }
        Text(text, modifier = Modifier.padding(top = 12.dp).testTag("report-preview"), fontFamily = FontFamily.Monospace)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { clipboard.setText(AnnotatedString(text)) }, modifier = Modifier.testTag("report-copy")) { Text("Copy") }
            Button(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Lodestone report")
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(send, "Share report"))
                },
                modifier = Modifier.testTag("report-share"),
            ) { Text("Share report") }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, tag: String, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked, onChange, modifier = Modifier.testTag(tag), enabled = enabled)
    }
}
