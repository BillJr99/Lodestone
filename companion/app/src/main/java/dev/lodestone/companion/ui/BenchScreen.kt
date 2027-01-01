// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.BenchCaseState
import dev.lodestone.companion.data.BenchCheck
import dev.lodestone.companion.data.BenchMark
import dev.lodestone.companion.data.BenchSnapshot
import dev.lodestone.companion.data.BluetoothThroughput
import dev.lodestone.companion.data.PrefsBenchStoreIo
import dev.lodestone.companion.data.RecoveryTelemetry
import dev.lodestone.companion.data.RestoreBudget
import dev.lodestone.companion.data.SafeCheck
import dev.lodestone.companion.data.SafeResult
import dev.lodestone.companion.data.TX_SAFETY
import dev.lodestone.companion.data.StorageProbe
import dev.lodestone.companion.data.StorageReading
import dev.lodestone.companion.data.TelemetrySharing
import dev.lodestone.companion.data.benchChecks
import dev.lodestone.companion.data.buildBenchJson
import dev.lodestone.companion.data.pendingChecks
import dev.lodestone.companion.data.persistBench
import dev.lodestone.companion.data.recoveryChecks
import dev.lodestone.companion.data.runSafeChecks
import dev.lodestone.companion.data.safeChecks
import dev.lodestone.companion.data.shareReport
import dev.lodestone.companion.data.evaluateStorage
import dev.lodestone.companion.data.loadPersistedBench
import dev.lodestone.companion.data.needsStorageRecheck
import dev.lodestone.companion.data.storageReportLine
import dev.lodestone.companion.data.summarizeUiRadio
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.session.monotonicMs
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bench marks, timings, notes and readbacks for one radio, kept in memory for the session and written through to
 * [io] on every change so an app kill or rotation loses nothing until the user clears it.
 */
private class BenchStore(private val key: String, private val io: dev.lodestone.companion.data.BenchStoreIo?) {
    val ids: List<String> = safeChecks.map { it.id } + benchChecks.map { it.id } + pendingChecks.map { it.id } + recoveryChecks.map { it.id }
    val safeIds: Set<String> = safeChecks.map { it.id }.toSet()
    val cases = mutableStateMapOf<String, BenchCaseState>()
    var elapsed by mutableStateOf(0L)
    var lastSafe by mutableStateOf<SafeResult?>(null)
    var telemetry by mutableStateOf(RecoveryTelemetry())
    /** The hand-recorded B26 Bluetooth throughput: only a byte count and a duration, never the dump contents. */
    var throughput by mutableStateOf(BluetoothThroughput())
    var note by mutableStateOf("Pending checks are preloaded. Run safe diagnostics, then complete the manual checks by hand.")
    /** True when the last write-through failed, so the screen can say the marks may not survive a kill. */
    var persistFailed by mutableStateOf(false)

    init {
        io?.load(key)?.let { stored ->
            loadPersistedBench(stored)?.let { p ->
                elapsed = p.elapsed
                note = p.note
                telemetry = p.telemetry
                throughput = p.throughput
                for ((id, c) in p.cases) if (ids.contains(id)) cases[id] = c
            }
        }
        ids.forEach { cases.putIfAbsent(it, BenchCaseState()) }
    }

    /** Write the whole session through. Returns false when the store refused the write. */
    fun persist(): Boolean {
        val json = persistBench(elapsed, note, telemetry, throughput, cases.toMap())
        val ok = io?.save(key, json) ?: true
        persistFailed = !ok
        return ok
    }

    fun clear() {
        cases.clear()
        ids.forEach { cases[it] = BenchCaseState() }
        elapsed = 0L
        lastSafe = null
        telemetry = RecoveryTelemetry()
        throughput = BluetoothThroughput()
        note = "Pending checks are preloaded. Run safe diagnostics, then complete the manual checks by hand."
        io?.clear(key)
        persistFailed = false
    }
}

/**
 * Process-session state keyed by the app and the connected radio, so switching radios never carries one radio's marks,
 * timings, safe results or note into another's report, while the same radio keeps its session across rotation and
 * leaving or reopening Bench. [id] is the device id, or the radio UID when there is no device; both stay in memory
 * and are never written to a report or to disk. With neither, an anonymous per-app session is kept (rotation still
 * works) and purged as soon as an identified radio connects.
 */
private object BenchSession {
    private const val ANONYMOUS = "anonymous"
    private val stores = java.util.WeakHashMap<Any, MutableMap<String, BenchStore>>()

    fun of(app: Any, id: String?, io: dev.lodestone.companion.data.BenchStoreIo?): BenchStore {
        val byRadio = stores[app] ?: mutableMapOf<String, BenchStore>().also { stores[app] = it }
        val key = id?.takeIf { it.isNotBlank() } ?: return byRadio.getOrPut(ANONYMOUS) { BenchStore(ANONYMOUS, io) }
        byRadio.remove(ANONYMOUS)
        return byRadio.getOrPut(key) { BenchStore(key, io) }
    }
}

/** A save the screen asks for without Android's picker, so a test can hand back a file. */
fun interface BenchSaver {
    fun save(defaultName: String, content: String, onDone: (Uri?) -> Unit)
}

/**
 * Bench tests: the preloaded pending checks (safe A-checks, radio B-checks, the remaining repo items and the cable
 * rescue and same-radio stock recovery checks), with a Pass, Fail, Skip or Unknown mark and a plain-text report. Run
 * bench tests evaluates only the safe checks from data the app already holds: no TX, RF, hardware write or recovery
 * command is sent. The
 * manual results are never overwritten and belong to the connected radio: they survive rotation and reopening for the
 * same radio, and a switch to another radio starts clean. Share report sends
 * the report with the telemetry fields the user chose; board and JEDEC ID stay out until their switch is turned on, the
 * radio UID never leaves the phone, and every shared field and evidence line is scrubbed. B26 records only a whole byte
 * count and a duration for a non-transmit Bluetooth throughput measurement; the dump contents are never recorded.
 */
@Composable
fun BenchScreen(
    u: AppUiState,
    share: (String) -> Unit,
    clock: () -> Long = ::monotonicMs,
    storage: StorageProbe? = null,
    /** Reads the radio's own read-only `bench`/`ui radio` readback; null when it cannot be read. */
    readTelemetry: suspend () -> String? = { null },
    /** Sends the saved JSON file, when one has been written this session. */
    shareFile: (Uri) -> Unit = {},
    io: dev.lodestone.companion.data.BenchStoreIo? = null,
    /** When set, Save uses this instead of Android's file picker; tests inject one. */
    saver: BenchSaver? = null,
) {
    // The radio identity is only a map key here; it is never rendered, shared or persisted.
    val sessionId = u.connection.device?.id?.takeIf { it.isNotBlank() }
        ?: u.connection.info?.uid?.takeIf { it.isNotBlank() }
    val appContext = LocalContext.current.applicationContext
    val storeIo = io ?: remember(appContext) { PrefsBenchStoreIo(appContext) }
    val store = BenchSession.of(appContext, sessionId, storeIo)
    val cases = store.cases
    val hello = u.connection.hello
    val firmware = hello?.version ?: "unknown"
    val build = hello?.buildName ?: "unknown"
    val appVersion = u.settings.versionName
    val safeIds = store.safeIds
    // Typed telemetry stays with the radio across rotation and reopening; sharing consent is asked again on every
    // entry, so it resets with the composition while the marks and telemetry stay in the store.
    var sharing by remember(sessionId) { mutableStateOf(TelemetrySharing()) }
    var running by remember { mutableStateOf(false) }
    var runStartedAt by remember { mutableStateOf<Long?>(null) }
    var storageReading by remember(sessionId) { mutableStateOf(StorageReading(null, 0L)) }
    var restorePathVerified by remember(sessionId) { mutableStateOf(false) }
    var recoveryIndependent by remember(sessionId) { mutableStateOf(false) }
    var restoreConsent by remember(sessionId) { mutableStateOf(false) }
    var savedUri by remember(sessionId) { mutableStateOf<Uri?>(null) }
    /** The saved content without time and elapsed, so a later change is told apart from the file on disk. */
    var savedJson by remember(sessionId) { mutableStateOf<String?>(null) }
    var saveMessage by remember(sessionId) { mutableStateOf<String?>(null) }
    var confirmClear by remember(sessionId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Every change goes to disk at once. A failed write is shown, not swallowed.
    LaunchedEffect(store) {
        snapshotFlow { persistBench(store.elapsed, store.note, store.telemetry, store.throughput, store.cases.toMap()) }
            .collect { store.persist() }
    }

    // The firmware status line drives the budget: the recorded full backup size is what must fit on the phone, and a
    // restore works on a copy of that size. A settings snapshot is never entered here.
    val backupBytes = store.telemetry.backupBytes.toLongStrict()
    val storageBudget = RestoreBudget(
        fullBackupBytes = backupBytes,
        restoreWorkspaceBytes = backupBytes ?: 0L,
    )
    val sameRadioIdentity = store.telemetry.uid.isNotBlank() && store.telemetry.uid == u.connection.info?.uid
    val storageVerdict = evaluateStorage(
        storageReading, storageBudget, clock(),
        sameRadioIdentity = sameRadioIdentity,
        restorePathVerified = restorePathVerified,
        recoveryIndependent = recoveryIndependent,
        consent = restoreConsent,
    )

    val safeSection = safeChecks.map { it to (cases[it.id] ?: BenchCaseState()) }
    val radioSection = benchChecks.map { it to (cases[it.id] ?: BenchCaseState()) }
    val pendingSection = pendingChecks.map { it to (cases[it.id] ?: BenchCaseState()) }
    val recoverySection = recoveryChecks.map { it to (cases[it.id] ?: BenchCaseState()) }
    fun storageNote(): String? =
        if (storageReading.availableBytes != null && !needsStorageRecheck(storageReading, clock()))
            storageReportLine(firmware, build, storageVerdict) else null

    fun liveTotal(): Long = store.elapsed + (runStartedAt?.let { ((clock() - it) / 1000L).coerceAtLeast(0L) } ?: 0L)

    fun jsonAt(timeMs: Long, elapsedSeconds: Long): String = buildBenchJson(
        appVersion = appVersion,
        firmware = firmware,
        build = build,
        timeMs = timeMs,
        elapsedSeconds = elapsedSeconds,
        safe = safeSection,
        radio = radioSection,
        pending = pendingSection,
        recovery = recoverySection,
        throughput = store.throughput,
        telemetry = store.telemetry,
        sharing = sharing,
        storageNote = storageNote(),
    )

    fun currentJson(): String = jsonAt(System.currentTimeMillis(), liveTotal())

    /** The same content with no clock in it, so two saves compare equal however much time passed. */
    fun currentSignature(): String = jsonAt(0L, 0L)

    fun suggestedName(): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        return "lodestone-bench-${fmt.format(Date())}.json"
    }

    fun writeUri(uri: Uri, text: String): Boolean {
        val out = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull() ?: return false
        return runCatching { out.use { it.write(text.toByteArray()) } }.isSuccess
    }

    fun rememberSave(uri: Uri?, ok: Boolean) {
        savedUri = if (ok) uri else null
        savedJson = if (ok) currentSignature() else null
        saveMessage = if (ok) "Saved ${uri?.lastPathSegment ?: "file"}." else "Could not write the file."
    }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) {
            saveMessage = "Save cancelled."
        } else {
            rememberSave(uri, writeUri(uri, currentJson()))
        }
    }

    fun saveNow() {
        val custom = saver
        if (custom != null) custom.save(suggestedName(), currentJson()) { uri -> rememberSave(uri, uri != null) }
        else saveLauncher.launch(suggestedName())
    }

    fun capture(id: String, after: Boolean) {
        scope.launch {
            val raw = runCatching { readTelemetry() }.getOrNull()
            val summary = summarizeUiRadio(raw?.lines() ?: emptyList())
            val cur = store.cases[id] ?: BenchCaseState()
            store.cases[id] = if (after) cur.copy(after = summary) else cur.copy(before = summary)
        }
    }

    fun clearAll() {
        store.clear()
        savedUri = null
        savedJson = null
        saveMessage = null
    }

    fun setMark(id: String, to: BenchMark) {
        val cur = cases[id] ?: BenchCaseState()
        val secs = cur.startedAt?.let { ((clock() - it) / 1000L).coerceAtLeast(0L) } ?: cur.seconds
        val next = if (cur.mark == to) BenchMark.Unrun else to
        cases[id] = cur.copy(mark = next, seconds = secs, startedAt = null, evidence = if (next == BenchMark.Unrun) "" else cur.evidence)
    }

    fun startCase(id: String) {
        val cur = cases[id] ?: BenchCaseState()
        if (cur.startedAt != null) return
        cases[id] = cur.copy(startedAt = clock(), evidence = cur.evidence.ifBlank { "manual check started" })
    }

    fun runBench() {
        if (running) return
        running = true
        runStartedAt = clock()
        val snapshot = BenchSnapshot(
            ready = u.connection.stage == Stage.Ready,
            firmware = hello?.version,
            buildName = hello?.buildName,
            batteryPercent = u.radio?.batteryPercent,
            batteryMv = u.radio?.batteryMv,
            gps = u.radio?.gpsName,
            satellites = u.radio?.satellites,
            transmitting = u.radio?.transmitting,
            channels = u.connection.info?.channels,
            zones = u.connection.info?.zones,
            presets = u.connection.info?.presets,
            slots = u.radio?.slots?.size,
            appVersion = appVersion,
        )
        val result = runSafeChecks(snapshot)
        store.lastSafe = result
        // Only the safe ids are written; a manual mark is never overwritten.
        for (c in safeChecks) {
            val cur = cases[c.id] ?: BenchCaseState()
            cases[c.id] = cur.copy(
                mark = result.marks[c.id] ?: BenchMark.Unrun,
                seconds = (result.times[c.id] ?: 0L) / 1000L,
                startedAt = null,
                evidence = result.evidence[c.id].orEmpty(),
            )
        }
        val started = runStartedAt
        if (started != null) store.elapsed += ((clock() - started) / 1000L).coerceAtLeast(0L)
        runStartedAt = null
        running = false
        store.note = "Safe diagnostics finished. No TX, RF or hardware write was sent."
    }

    fun measureStorage() {
        val bytes = try {
            if (storage == null) context.filesDir.usableSpace else storage.availableAppPrivateBytes()
        } catch (_: Exception) {
            null
        }
        storageReading = StorageReading(bytes, clock())
    }

    fun shareNow() {
        val ids = safeChecks.map { it.id } + benchChecks.map { it.id } + pendingChecks.map { it.id } + recoveryChecks.map { it.id }
        val marks = ids.associateWith { cases[it]?.mark ?: BenchMark.Unrun }
        val seconds = ids.mapNotNull { id ->
            val s = cases[id]?.seconds ?: 0L
            if (s > 0L || id in safeIds) id to s else null
        }.toMap()
        val evidence = ids.mapNotNull { id ->
            cases[id]?.evidence?.takeIf { it.isNotBlank() }?.let { id to it }
        }.toMap()
        val total = store.elapsed + (runStartedAt?.let { ((clock() - it) / 1000L).coerceAtLeast(0L) } ?: 0L)
        // Exclude stale measurements from shared reports.
        val storageSection = if (storageReading.availableBytes != null &&
            !needsStorageRecheck(storageReading, clock())) storageVerdict else null
        val text = shareReport(firmware, build, appVersion, marks, seconds, evidence, store.telemetry, sharing, store.lastSafe, total, storageSection, store.throughput).trimEnd()
        // A file written this session is the thing to hand back, but only while it still matches these marks.
        val uri = savedUri
        val saved = savedJson
        val unchanged = uri != null && saved != null && saved == currentSignature()
        if (unchanged) {
            shareFile(uri)
        } else {
            share(text)
            if (uri != null) saveMessage = "Changed since the last save. Save again to share the file."
        }
    }

    val ids = store.ids
    fun count(m: BenchMark) = ids.count { (cases[it]?.mark ?: BenchMark.Unrun) == m }
    val liveElapsed = store.elapsed + (runStartedAt?.let { ((clock() - it) / 1000L).coerceAtLeast(0L) } ?: 0L)

    Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp).testTag("screen-bench"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Banner("Checks marked TX are done by hand into a dummy load at low power. This app never keys the radio.")
        KeyValue("Firmware", "$firmware ($build)")
        Text("Phone storage and restore eligibility", style = MaterialTheme.typography.titleMedium)
        Text(
            "Measures the app's private storage on demand and budgets a full same-radio backup plus its restore " +
                "workspace. A settings snapshot is never counted as the backup. Cable rescue and stock recovery only; nothing here flashes a radio.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = ::measureStorage, modifier = Modifier.testTag("bench-storage-measure")) {
            Text("Measure phone storage")
        }
        Text(storageReportLine(firmware, build, storageVerdict), modifier = Modifier.testTag("bench-storage-result"))
        KeyValue("Backup identity matches this radio", sameRadioIdentity.toString())
        SwitchRow("Recorded: restore path verified", restorePathVerified, "bench-storage-path") { restorePathVerified = it }
        SwitchRow("Recorded: independent recovery available", recoveryIndependent, "bench-storage-recovery") { recoveryIndependent = it }
        SwitchRow("Recorded: restore consent given", restoreConsent, "bench-storage-consent") { restoreConsent = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = ::runBench, enabled = !running, modifier = Modifier.testTag("bench-run")) {
                Text(if (running) "Running..." else "Run bench tests")
            }
            Button(onClick = ::saveNow, modifier = Modifier.testTag("bench-save")) { Text("Save results") }
            Button(onClick = ::shareNow, modifier = Modifier.testTag("bench-share")) { Text("Share report") }
            OutlinedButton(onClick = { confirmClear = true }, modifier = Modifier.testTag("bench-clear")) { Text("Clear") }
        }
        saveMessage?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("bench-save-message"))
        }
        if (store.persistFailed) {
            Text("The last change could not be written to this phone; it may not survive closing the app.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("bench-persist-warning"))
        }
        Text(store.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("bench-note"))
        Text(
            "Pass ${count(BenchMark.Pass)} · Fail ${count(BenchMark.Fail)} · Skip ${count(BenchMark.Skip)} · " +
                "Unknown ${count(BenchMark.Unknown)} · Unrun ${count(BenchMark.Unrun)} · Total ${ids.size} · " +
                "Time ${ids.sumOf { cases[it]?.seconds ?: 0L }}s · Elapsed ${liveElapsed}s",
            modifier = Modifier.testTag("bench-summary"),
        )

        Text("Safe local diagnostics", style = MaterialTheme.typography.titleMedium)
        Text(
            "Read-only checks on data already in the app. Nothing here keys the radio or writes hardware.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (c in safeChecks) {
            SafeCaseCard(
                c, cases[c.id] ?: BenchCaseState(),
                onNote = { cases[c.id] = (cases[c.id] ?: BenchCaseState()).copy(note = it) },
                onBefore = { capture(c.id, after = false) }, onAfter = { capture(c.id, after = true) },
            )
        }

        Text("Radio bench checks", style = MaterialTheme.typography.titleMedium)
        for (c in benchChecks) {
            BenchCaseCard(c, cases[c.id] ?: BenchCaseState(), allowUnknown = false,
                onStart = { startCase(c.id) }, onNote = { cases[c.id] = (cases[c.id] ?: BenchCaseState()).copy(note = it) },
                onBefore = { capture(c.id, after = false) }, onAfter = { capture(c.id, after = true) }) { setMark(c.id, it) }
        }

        Text("Further pending checks", style = MaterialTheme.typography.titleMedium)
        Text(
            "The remaining items from docs/lodestone/BENCH-TESTS.md and docs/lodestone/HANDOFF.md, preloaded from the repository bench list.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (c in pendingChecks) {
            BenchCaseCard(c, cases[c.id] ?: BenchCaseState(), allowUnknown = c.id == "B24",
                onStart = { startCase(c.id) }, onNote = { cases[c.id] = (cases[c.id] ?: BenchCaseState()).copy(note = it) },
                onBefore = { capture(c.id, after = false) }, onAfter = { capture(c.id, after = true) }) { setMark(c.id, it) }
        }

        Text("Bluetooth throughput (B26)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Record only the whole byte count and the duration in milliseconds of an ordinary Bluetooth data readback. " +
                "The report shows the computed B/s and reads unknown when a field is missing or invalid. Never record or share the dump contents.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TelemetryField("Whole byte count", store.throughput.bytes, "bench-tel-throughput_bytes") { store.throughput = store.throughput.copy(bytes = it.takeIf { value -> value.all(Char::isDigit) }.orEmpty()) }
        TelemetryField("Duration (ms)", store.throughput.durationMs, "bench-tel-throughput_ms") { store.throughput = store.throughput.copy(durationMs = it.takeIf { value -> value.all(Char::isDigit) }.orEmpty()) }

        Banner("Recovery checks are manual. The app issues no cable, flash or RF command.")
        Text("Cable rescue and stock recovery", style = MaterialTheme.typography.titleMedium)
        for (c in recoveryChecks) {
            BenchCaseCard(c, cases[c.id] ?: BenchCaseState(), allowUnknown = true,
                onStart = { startCase(c.id) }, onNote = { cases[c.id] = (cases[c.id] ?: BenchCaseState()).copy(note = it) },
                onBefore = { capture(c.id, after = false) }, onAfter = { capture(c.id, after = true) }) { setMark(c.id, it) }
        }

        Text("Local telemetry", style = MaterialTheme.typography.titleMedium)
        Text(
            "Record the read-only values from the cable boot log and ui radio. A blank field is reported as unknown. " +
                "The switches choose what leaves the phone; board and JEDEC ID stay out until you turn them on, and the radio UID never leaves.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SwitchRow("Include cable backup values", sharing.backup, "bench-share-backup") { sharing = sharing.copy(backup = it) }
        SwitchRow("Include calibration state", sharing.calibration, "bench-share-calibration") { sharing = sharing.copy(calibration = it) }
        SwitchRow("Include board and JEDEC identifiers", sharing.hardwareIds, "bench-share-ids") { sharing = sharing.copy(hardwareIds = it) }
        TelemetryField("Board revision", store.telemetry.board, "bench-tel-board") { store.telemetry = store.telemetry.copy(board = it) }
        TelemetryField("SPI JEDEC ID", store.telemetry.jedec, "bench-tel-jedec") { store.telemetry = store.telemetry.copy(jedec = it) }
        TelemetryField("Radio UID (local only)", store.telemetry.uid, "bench-tel-uid") { store.telemetry = store.telemetry.copy(uid = it) }
        TelemetryField("Full same-radio backup bytes", store.telemetry.backupBytes, "bench-tel-backup_bytes") { store.telemetry = store.telemetry.copy(backupBytes = it) }
        TelemetryField("Stock restore image bytes", store.telemetry.stockRestoreBytes, "bench-tel-stock_restore_bytes") { store.telemetry = store.telemetry.copy(stockRestoreBytes = it) }
        TelemetryField("Verified recovery path", store.telemetry.recoveryPath, "bench-tel-recovery_path") { store.telemetry = store.telemetry.copy(recoveryPath = it) }
        TelemetryField("ui radio calibration state", store.telemetry.calibration, "bench-tel-calibration") { store.telemetry = store.telemetry.copy(calibration = it) }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("Clear bench results?") },
                text = { Text("This forgets every mark, note and reading recorded for this radio on this phone.") },
                confirmButton = {
                    TextButton(onClick = { confirmClear = false; clearAll() }, modifier = Modifier.testTag("bench-clear-confirm")) { Text("Clear") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
                },
            )
        }
    }
}

@Composable
private fun SafeCaseCard(c: SafeCheck, s: BenchCaseState, onNote: (String) -> Unit, onBefore: () -> Unit, onAfter: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("bench-${c.id}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${c.id}  ${c.title}", style = MaterialTheme.typography.titleSmall)
            Text(c.steps, style = MaterialTheme.typography.bodySmall)
            Text("Pass: ${c.pass}", style = MaterialTheme.typography.bodySmall)
            Text("Mark: ${s.mark.word}", modifier = Modifier.testTag("bench-${c.id}-mark"))
            Text("Time: ${s.seconds}s", modifier = Modifier.testTag("bench-${c.id}-time"))
            if (s.evidence.isNotBlank()) Text("Evidence: ${s.evidence}", modifier = Modifier.testTag("bench-${c.id}-evidence"))
            OutlinedTextField(
                s.note, onNote,
                modifier = Modifier.fillMaxWidth().testTag("bench-${c.id}-note"),
                label = { Text("Note") },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBefore, modifier = Modifier.testTag("bench-${c.id}-before-button")) { Text("Read before") }
                OutlinedButton(onClick = onAfter, modifier = Modifier.testTag("bench-${c.id}-after-button")) { Text("Read after") }
            }
            Text("Before: ${s.before.ifBlank { "unknown" }}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("bench-${c.id}-before"))
            Text("After: ${s.after.ifBlank { "unknown" }}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("bench-${c.id}-after"))
        }
    }
}

@Composable
private fun BenchCaseCard(
    c: BenchCheck,
    s: BenchCaseState,
    allowUnknown: Boolean,
    onStart: () -> Unit,
    onNote: (String) -> Unit,
    onBefore: () -> Unit,
    onAfter: () -> Unit,
    mark: (BenchMark) -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("bench-${c.id}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${c.id}  ${c.title}" + if (c.needsTx) "  (TX, by hand)" else "", style = MaterialTheme.typography.titleSmall)
            if (c.needsTx) Text(TX_SAFETY, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("bench-${c.id}-safety"))
            Text(c.steps, style = MaterialTheme.typography.bodySmall)
            Text("Pass: ${c.pass}", style = MaterialTheme.typography.bodySmall)
            Text("Mark: ${s.mark.word}", modifier = Modifier.testTag("bench-${c.id}-mark"))
            Text("Time: ${s.seconds}s", modifier = Modifier.testTag("bench-${c.id}-time"))
            if (s.evidence.isNotBlank()) Text("Evidence: ${s.evidence}", modifier = Modifier.testTag("bench-${c.id}-evidence"))
            OutlinedTextField(
                s.note, onNote,
                modifier = Modifier.fillMaxWidth().testTag("bench-${c.id}-note"),
                label = { Text("Note") },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBefore, modifier = Modifier.testTag("bench-${c.id}-before-button")) { Text("Read before") }
                OutlinedButton(onClick = onAfter, modifier = Modifier.testTag("bench-${c.id}-after-button")) { Text("Read after") }
            }
            Text("Before: ${s.before.ifBlank { "unknown" }}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("bench-${c.id}-before"))
            Text("After: ${s.after.ifBlank { "unknown" }}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("bench-${c.id}-after"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onStart, modifier = Modifier.testTag("bench-${c.id}-start")) {
                    Text(if (s.startedAt == null) "Start" else "Started")
                }
                val marks = if (allowUnknown) listOf(BenchMark.Pass, BenchMark.Fail, BenchMark.Skip, BenchMark.Unknown) else listOf(BenchMark.Pass, BenchMark.Fail, BenchMark.Skip)
                for (to in marks) {
                    OutlinedButton(onClick = { mark(if (s.mark == to) BenchMark.Unrun else to) }, modifier = Modifier.testTag("bench-${c.id}-${to.word}")) { Text(to.word) }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked, onChange, modifier = Modifier.testTag(tag))
    }
}

@Composable
private fun TelemetryField(label: String, value: String, tag: String, onValue: (String) -> Unit) {
    OutlinedTextField(value, onValue, modifier = Modifier.fillMaxWidth().testTag(tag), label = { Text(label) }, singleLine = true)
}

private fun String.toLongStrict(): Long? =
    runCatching { trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toLong() }.getOrNull()
