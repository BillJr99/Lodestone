// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The saved bench-results file format. */
const val BENCH_FORMAT = "lodestone-bench"
const val BENCH_VERSION = 1

/** One check as it is written to the saved bench file. [before] and [after] are readback summaries, or "unknown". */
data class BenchCheckRecord(
    val id: String,
    val title: String,
    val needsTx: Boolean,
    val mark: BenchMark,
    val seconds: Long,
    val evidence: String,
    val note: String,
    val before: String,
    val after: String,
    val safety: String = "",
)

/** The whole saved bench file, parsed back. */
data class BenchReportData(
    val appVersion: String,
    val firmware: String,
    val build: String,
    val time: String,
    val elapsedSeconds: Long,
    val counts: Map<String, Int>,
    val safe: List<BenchCheckRecord>,
    val radio: List<BenchCheckRecord>,
    val pending: List<BenchCheckRecord>,
    val recovery: List<BenchCheckRecord>,
    val throughput: BluetoothThroughput,
    val telemetry: RecoveryTelemetry,
    val storage: String?,
) {
    val checks: List<BenchCheckRecord> get() = safe + radio + pending + recovery
}

private fun record(
    id: String,
    title: String,
    needsTx: Boolean,
    state: BenchCaseState,
): BenchCheckRecord = BenchCheckRecord(
    id = id,
    title = title,
    needsTx = needsTx,
    mark = state.mark,
    seconds = state.seconds,
    evidence = if (state.evidence.isBlank()) "" else safeBenchText(state.evidence),
    note = if (state.note.isBlank()) "" else safeBenchText(state.note),
    before = if (state.before.isBlank()) "unknown" else safeBenchText(state.before, max = 600),
    after = if (state.after.isBlank()) "unknown" else safeBenchText(state.after, max = 600),
    safety = if (needsTx) TX_SAFETY else "",
)

private fun JSONObject.checkRecords(key: String): List<BenchCheckRecord> {
    val arr = optJSONArray(key) ?: return emptyList()
    return (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        BenchCheckRecord(
            id = o.getString("id"),
            title = o.optString("title"),
            needsTx = o.optBoolean("needsTx", false),
            mark = BenchMark.entries.firstOrNull { it.word == o.optString("mark") } ?: BenchMark.Unrun,
            seconds = o.optLong("seconds", 0L),
            evidence = o.optString("evidence"),
            note = o.optString("note"),
            before = o.optString("before").ifBlank { "unknown" },
            after = o.optString("after").ifBlank { "unknown" },
            safety = o.optString("safety"),
        )
    }
}

private fun BenchCheckRecord.toJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("title", title)
    put("needsTx", needsTx)
    put("mark", mark.word)
    put("seconds", seconds)
    put("evidence", evidence)
    put("note", note)
    put("before", before)
    put("after", after)
    put("safety", safety)
}

private fun countsOf(lists: List<List<BenchCheckRecord>>): Map<String, Int> {
    val all = lists.flatten()
    return mapOf(
        "pass" to all.count { it.mark == BenchMark.Pass },
        "fail" to all.count { it.mark == BenchMark.Fail },
        "skip" to all.count { it.mark == BenchMark.Skip },
        "unknown" to all.count { it.mark == BenchMark.Unknown },
        "unrun" to all.count { it.mark == BenchMark.Unrun },
    )
}

/**
 * Build the saved bench file. Marks, notes and timings come from the cases; evidence and notes are scrubbed exactly as
 * the text report scrubs them, and the telemetry fields obey the same switches, with the radio UID always left out.
 * [storageNote] is the storage verdict line when one was measured.
 */
fun buildBenchJson(
    appVersion: String,
    firmware: String,
    build: String,
    timeMs: Long,
    elapsedSeconds: Long,
    safe: List<Pair<SafeCheck, BenchCaseState>>,
    radio: List<Pair<BenchCheck, BenchCaseState>>,
    pending: List<Pair<BenchCheck, BenchCaseState>>,
    recovery: List<Pair<BenchCheck, BenchCaseState>>,
    throughput: BluetoothThroughput,
    telemetry: RecoveryTelemetry,
    sharing: TelemetrySharing,
    storageNote: String? = null,
): String {
    val safeRecords = safe.map { record(it.first.id, it.first.title, false, it.second) }
    val radioRecords = radio.map { record(it.first.id, it.first.title, it.first.needsTx, it.second) }
    val pendingRecords = pending.map { record(it.first.id, it.first.title, it.first.needsTx, it.second) }
    val recoveryRecords = recovery.map { record(it.first.id, it.first.title, it.first.needsTx, it.second) }
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    val root = JSONObject().apply {
        put("format", BENCH_FORMAT)
        put("version", BENCH_VERSION)
        put("appVersion", appVersion)
        put("firmware", firmware)
        put("build", build)
        put("time", fmt.format(Date(timeMs)))
        put("elapsedSeconds", elapsedSeconds)
        put("counts", JSONObject(countsOf(listOf(safeRecords, radioRecords, pendingRecords, recoveryRecords))))
        storageNote?.let { put("storage", it) }
        put("safe", JSONArray(safeRecords.map { it.toJson() }))
        put("radio", JSONArray(radioRecords.map { it.toJson() }))
        put("pending", JSONArray(pendingRecords.map { it.toJson() }))
        put("recovery", JSONArray(recoveryRecords.map { it.toJson() }))
        put("throughput", JSONObject().apply {
            val bps = throughputBps(throughput.bytes, throughput.durationMs)?.toString() ?: "unknown"
            put("bytes", throughput.bytes.ifBlank { "unknown" })
            put("durationMs", throughput.durationMs.ifBlank { "unknown" })
            put("bps", bps)
        })
        // The UID never leaves the phone. Board and JEDEC ride only on their switch, like the text report.
        val red = redactTelemetry(telemetry, sharing)
        put("telemetry", JSONObject().apply {
            put("board", red.board)
            put("jedec", red.jedec)
            put("backupBytes", red.backupBytes)
            put("stockRestoreBytes", red.stockRestoreBytes)
            put("recoveryPath", red.recoveryPath)
            put("calibration", red.calibration)
        })
    }
    return root.toString(2)
}

/** Parse a saved bench file. Null when it is not a version-1 [BENCH_FORMAT] document or a section is malformed. */
fun parseBenchJson(text: String): BenchReportData? {
    val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
    if (root.optString("format") != BENCH_FORMAT || root.optInt("version", -1) != BENCH_VERSION) return null
    val counts = root.optJSONObject("counts") ?: return null
    val throughput = root.optJSONObject("throughput")
    val telemetry = root.optJSONObject("telemetry")
    return BenchReportData(
        appVersion = root.optString("appVersion"),
        firmware = root.optString("firmware"),
        build = root.optString("build"),
        time = root.optString("time"),
        elapsedSeconds = root.optLong("elapsedSeconds", 0L),
        counts = mapOf(
            "pass" to counts.optInt("pass"),
            "fail" to counts.optInt("fail"),
            "skip" to counts.optInt("skip"),
            "unknown" to counts.optInt("unknown"),
            "unrun" to counts.optInt("unrun"),
        ),
        safe = root.checkRecords("safe"),
        radio = root.checkRecords("radio"),
        pending = root.checkRecords("pending"),
        recovery = root.checkRecords("recovery"),
        throughput = BluetoothThroughput(
            bytes = throughput?.optString("bytes")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            durationMs = throughput?.optString("durationMs")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
        ),
        telemetry = RecoveryTelemetry(
            board = telemetry?.optString("board")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            jedec = telemetry?.optString("jedec")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            backupBytes = telemetry?.optString("backupBytes")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            stockRestoreBytes = telemetry?.optString("stockRestoreBytes")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            recoveryPath = telemetry?.optString("recoveryPath")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            calibration = telemetry?.optString("calibration")?.takeIf { it != "unknown" && it.isNotBlank() } ?: "",
            uid = "",
        ),
        storage = root.optString("storage").takeIf { it.isNotBlank() },
    )
}

/** The keys kept from a `bench`/`ui radio` readback, in order. Identifiers are never among them. */
val benchTelemetryKeys = listOf(
    "firmware", "build", "mcu_mhz", "mcu_temp", "battery_mv", "battery_pct",
    "gps_state", "satellites", "channels", "zones", "presets", "cal_state", "store", "ssb_patch",
)

private fun tokens(line: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (part in line.trim().split(Regex("\\s+"))) {
        val i = part.indexOf('=')
        if (i > 0) out[part.substring(0, i)] = part.substring(i + 1)
    }
    return out
}

/**
 * Read a `bench`/`ui radio` readback into the kept keys. A key the radio did not answer stays "unknown"; it is never
 * invented as zero. The MCU idcode, the flash id and the radio UID are stripped before anything is kept.
 */
fun parseUiRadio(lines: List<String>): Map<String, String> {
    val values = HashMap<String, String>()
    for (line in lines) {
        // Drop only the identifying tokens, never a whole line: the flash line also carries the store state.
        val t = line.trim()
            .replace(Regex("""(?i)\bidcode=\S+"""), "")
            .replace(Regex("""(?i)\buid=\S+"""), "")
            .replace(Regex("""(?i)\bflash id=\S+"""), "")
        if (t.isBlank()) continue
        val m = Regex("""^firmware version=(\S+)""").find(t)
        if (m != null) values["firmware"] = m.groupValues[1]
        for ((k, v) in tokens(t)) {
            when (k) {
                "build" -> values["build"] = v
                "mhz" -> values["mcu_mhz"] = v
                "temp" -> values["mcu_temp"] = v
                "mv" -> values["battery_mv"] = v
                "pct" -> values["battery_pct"] = v
                "sats" -> values["satellites"] = v
                "channels" -> values["channels"] = v
                "zones" -> values["zones"] = v
                "presets" -> values["presets"] = v
                "ssb_patch" -> values["ssb_patch"] = v
            }
        }
        val power = Regex("""\bpower\b""").containsMatchIn(t)
        if (power) {
            val pct = Regex("""\bpct=(\d+)""").find(t) ?: Regex("""\b(\d+)\s+pct\b""").find(t)
            pct?.let { values["battery_pct"] = it.groupValues[1] }
        }
        Regex("""\bstate=(off|searching|fix)\b""").find(t)?.let { values["gps_state"] = it.groupValues[1] }
        Regex("""\bstore=(mounted|first_boot|FAILED|other_layout|unknown)\b""").find(t)?.let { values["store"] = it.groupValues[1] }
        Regex("""\bstate=(unknown|ok|blank|invalid|crc_mismatch)\b""").find(t)?.let { values["cal_state"] = it.groupValues[1] }
        Regex("""\blayout=(\d+)\b""").find(t)?.let { values["layout"] = it.groupValues[1] }
    }
    return values
}

/** The compact one-line form of a readback, for the card and the saved file. */
fun summarizeUiRadio(lines: List<String>): String {
    val values = parseUiRadio(lines)
    val text = benchTelemetryKeys.joinToString("; ") { "$it=${values[it] ?: "unknown"}" }
    return text.ifBlank { "unknown" }
}
