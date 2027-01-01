// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Where one radio's bench marks, notes and readbacks are kept between runs. The app process can be killed at any time,
 * so every change is written through immediately; nothing is held only in memory.
 */
interface BenchStoreIo {
    /** The stored state for [key], or null when there is none. */
    fun load(key: String): String?

    /** True when the state was written. A false here is shown to the user, never swallowed. */
    fun save(key: String, json: String): Boolean

    /** Forget one radio's stored state. */
    fun clear(key: String)
}

/** [BenchStoreIo] over a private [SharedPreferences] file. */
class PrefsBenchStoreIo(context: Context) : BenchStoreIo {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("lodestone_bench", Context.MODE_PRIVATE)

    override fun load(key: String): String? = prefs.getString(key, null)

    override fun save(key: String, json: String): Boolean = try {
        prefs.edit().putString(key, json).commit()
    } catch (_: Exception) {
        false
    }

    override fun clear(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/** The stored bench state of one radio. */
data class PersistedBench(
    val elapsed: Long,
    val note: String,
    val telemetry: RecoveryTelemetry,
    val throughput: BluetoothThroughput,
    val cases: Map<String, BenchCaseState>,
)

private fun telemetryToJson(t: RecoveryTelemetry): JSONObject = JSONObject().apply {
    put("board", t.board)
    put("jedec", t.jedec)
    put("backupBytes", t.backupBytes)
    put("stockRestoreBytes", t.stockRestoreBytes)
    put("recoveryPath", t.recoveryPath)
    put("calibration", t.calibration)
    put("uid", t.uid)
}

private fun telemetryFromJson(o: JSONObject): RecoveryTelemetry = RecoveryTelemetry(
    board = o.optString("board"),
    jedec = o.optString("jedec"),
    backupBytes = o.optString("backupBytes"),
    stockRestoreBytes = o.optString("stockRestoreBytes"),
    recoveryPath = o.optString("recoveryPath"),
    calibration = o.optString("calibration"),
    uid = o.optString("uid"),
)

private fun caseToJson(s: BenchCaseState): JSONObject = JSONObject().apply {
    put("mark", s.mark.word)
    put("seconds", s.seconds)
    put("evidence", s.evidence)
    put("note", s.note)
    put("before", s.before)
    put("after", s.after)
}

private fun caseFromJson(o: JSONObject): BenchCaseState = BenchCaseState(
    mark = BenchMark.entries.firstOrNull { it.word == o.optString("mark") } ?: BenchMark.Unrun,
    seconds = o.optLong("seconds", 0L),
    evidence = o.optString("evidence"),
    note = o.optString("note"),
    before = o.optString("before"),
    after = o.optString("after"),
)

/** The stored form of one radio's bench session. */
fun persistBench(
    elapsed: Long,
    note: String,
    telemetry: RecoveryTelemetry,
    throughput: BluetoothThroughput,
    cases: Map<String, BenchCaseState>,
): String = JSONObject().apply {
    put("v", 1)
    put("elapsed", elapsed)
    put("note", note)
    put("telemetry", telemetryToJson(telemetry))
    put("throughput", JSONObject().apply {
        put("bytes", throughput.bytes)
        put("durationMs", throughput.durationMs)
    })
    put("cases", JSONObject().apply {
        for ((id, c) in cases) put(id, caseToJson(c))
    })
}.toString()

/** Read a stored bench session back. Null when it is not a version-1 document. */
fun loadPersistedBench(text: String): PersistedBench? {
    val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
    if (root.optInt("v", -1) != 1) return null
    val cases = HashMap<String, BenchCaseState>()
    val arr = root.optJSONObject("cases") ?: return null
    for (id in arr.keys()) cases[id] = caseFromJson(arr.getJSONObject(id))
    val telemetry = root.optJSONObject("telemetry") ?: JSONObject()
    val throughput = root.optJSONObject("throughput") ?: JSONObject()
    return PersistedBench(
        elapsed = root.optLong("elapsed", 0L),
        note = root.optString("note"),
        telemetry = telemetryFromJson(telemetry),
        throughput = BluetoothThroughput(throughput.optString("bytes"), throughput.optString("durationMs")),
        cases = cases,
    )
}
