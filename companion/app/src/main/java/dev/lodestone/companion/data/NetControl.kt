// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
import dev.lodestone.companion.protocol.Station
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

data class NetSession(
    val id: Long,
    val name: String,
    val frequencyMhz: Double,
    val mode: String,
    val openedAtMs: Long,
    val closedAtMs: Long? = null,
    val entries: List<NetEntry> = emptyList(),
)

data class NetEntry(
    val callsign: String,
    val nameNote: String = "",
    val checkedInAtMs: Long,
    val checkedOutAtMs: Long? = null,
    val traffic: Traffic = Traffic.NoTraffic,
    val rollCall: RollCall = RollCall.Pending,
    val gridSquare: String = "",
)

enum class Traffic(val label: String) { NoTraffic("No traffic"), Traffic("Traffic"), Priority("Priority") }
enum class RollCall(val label: String) { Pending("Pending"), Answered("Answered"), NoAnswer("No answer") }

private const val HISTORY_CAP = 50
internal const val HEARD_WINDOW_SECONDS = 600L

data class NetState(val activeNet: NetSession? = null, val history: List<NetSession> = emptyList())

interface NetStore {
    val state: StateFlow<NetState>
    suspend fun startNet(name: String, frequencyMhz: Double, mode: String)
    suspend fun checkIn(callsign: String, nameNote: String, lat: Double?, lon: Double?, traffic: Traffic? = null)
    suspend fun setTraffic(callsign: String, traffic: Traffic)
    suspend fun answerRollCall(callsign: String, answered: Boolean)
    suspend fun checkOut(callsign: String)
    suspend fun closeNet()
}

internal fun recentNetStations(stations: List<Station>): List<Station> =
    stations.filter { it.agoSeconds in 0..HEARD_WINDOW_SECONDS }

private fun normalizedCall(callsign: String): String = callsign.trim().uppercase(Locale.US)

/** Maidenhead locator at six-character precision. Clamp the inclusive upper world edges to the last cell. */
fun gridSquare(lat: Double?, lon: Double?): String {
    if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return ""
    val x = ((lon + 180) * 12).toInt().coerceAtMost(4319)
    val y = ((lat + 90) * 24).toInt().coerceAtMost(4319)
    return buildString {
        append('A' + x / 240); append('A' + y / 240)
        append('0' + x / 24 % 10); append('0' + y / 24 % 10)
        append('a' + x % 24); append('a' + y % 24)
    }
}

fun rollCallOrder(entries: List<NetEntry>): List<NetEntry> =
    entries.filter { it.checkedOutAtMs == null }
        .sortedWith(compareByDescending<NetEntry> { it.traffic == Traffic.Priority }.thenBy { it.checkedInAtMs })

private val utc = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'", Locale.US).withZone(ZoneOffset.UTC)
internal fun netUtc(epochMs: Long): String = utc.format(Instant.ofEpochMilli(epochMs))

internal fun netFrequency(mhz: Double): String = BigDecimal.valueOf(mhz).stripTrailingZeros().let { frequency ->
    frequency.setScale(maxOf(3, frequency.scale())).toPlainString()
}

fun report(net: NetSession): String = buildString {
    appendLine("Net: ${net.name}")
    appendLine("Frequency: ${netFrequency(net.frequencyMhz)} MHz")
    appendLine("Mode: ${net.mode}")
    appendLine("Opened: ${netUtc(net.openedAtMs)}")
    appendLine("Closed: ${net.closedAtMs?.let(::netUtc) ?: "Open"}")
    appendLine()
    append("Check-ins:")
    val checkedOut = net.entries.filter { it.checkedOutAtMs != null }.sortedBy { it.checkedInAtMs }
    for (entry in rollCallOrder(net.entries) + checkedOut) {
        append('\n')
        append("  ${entry.callsign}")
        if (entry.nameNote.isNotBlank()) append(" (${entry.nameNote})")
        if (entry.gridSquare.isNotBlank()) append(" [${entry.gridSquare}]")
        append(" | In: ${netUtc(entry.checkedInAtMs)} | Out: ${entry.checkedOutAtMs?.let(::netUtc) ?: "None"}")
        append(" | ${entry.traffic.label} | ${entry.rollCall.label}")
    }
}

fun elapsedSummary(openedAtMs: Long, nowMs: Long): String {
    val seconds = (nowMs - openedAtMs).coerceAtLeast(0) / 1000
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m ${seconds % 60}s"
        else -> "${seconds}s"
    }
}

fun countSummary(entries: List<NetEntry>): String {
    val active = entries.filter { it.checkedOutAtMs == null }
    return "${active.size}/${entries.size} checked in, ${active.count { it.traffic != Traffic.NoTraffic }} with traffic, " +
        "${active.count { it.traffic == Traffic.Priority }} priority"
}

/** Both stores use the same serialized edits. A new snapshot is published only after persistence succeeds. */
private class RosterStore(
    initial: NetState,
    private val clock: () -> Long,
    private val dispatcher: CoroutineContext = EmptyCoroutineContext,
    private val persist: (NetState) -> Unit = {},
) : NetStore {
    private val mutex = Mutex()
    private val current = MutableStateFlow(initial)
    override val state = current.asStateFlow()

    private suspend fun edit(transform: (NetState) -> NetState) {
        mutex.withLock {
            withContext(dispatcher) {
                val next = transform(current.value)
                if (next != current.value) {
                    persist(next)
                    current.value = next
                }
            }
        }
    }

    private suspend fun editActive(transform: (NetSession) -> NetSession) =
        edit { state -> state.activeNet?.let { state.copy(activeNet = transform(it)) } ?: state }

    private suspend fun editEntry(callsign: String, transform: (NetEntry) -> NetEntry) =
        editActive { net ->
            val key = normalizedCall(callsign)
            net.copy(entries = net.entries.map {
                if (it.callsign == key && it.checkedOutAtMs == null) transform(it) else it
            })
        }

    override suspend fun startNet(name: String, frequencyMhz: Double, mode: String) {
        if (name.isBlank() || !frequencyMhz.isFinite() || frequencyMhz <= 0) return
        edit { state ->
            if (state.activeNet != null) state else {
                val now = clock()
                val id = state.history.maxOfOrNull { it.id }?.let { maxOf(now, it + 1) } ?: now
                state.copy(activeNet = NetSession(id, name.trim(), frequencyMhz, mode.trim(), now))
            }
        }
    }

    override suspend fun checkIn(callsign: String, nameNote: String, lat: Double?, lon: Double?, traffic: Traffic?) {
        val key = normalizedCall(callsign)
        if (key.isBlank()) return
        val locator = gridSquare(lat, lon)
        editActive { net ->
            val prior = net.entries.firstOrNull { it.callsign == key }
            val active = prior?.takeIf { it.checkedOutAtMs == null }
            val entry = NetEntry(
                // Sweep item 7: a re-check keeps the time the station first checked in, so the net log does not move it.
                key, nameNote.trim().ifEmpty { active?.nameNote.orEmpty() }, active?.checkedInAtMs ?: clock(),
                traffic = traffic ?: active?.traffic ?: Traffic.NoTraffic,
                rollCall = active?.rollCall ?: RollCall.Pending,
                gridSquare = locator.ifEmpty { active?.gridSquare.orEmpty() },
            )
            val entries = if (prior == null) net.entries + entry else net.entries.map {
                if (it.callsign == key) entry else it
            }
            net.copy(entries = entries)
        }
    }

    override suspend fun setTraffic(callsign: String, traffic: Traffic) =
        editEntry(callsign) { it.copy(traffic = traffic) }

    override suspend fun answerRollCall(callsign: String, answered: Boolean) =
        editEntry(callsign) {
            if (it.rollCall == RollCall.Pending) it.copy(rollCall = if (answered) RollCall.Answered else RollCall.NoAnswer) else it
        }

    override suspend fun checkOut(callsign: String) =
        editEntry(callsign) { it.copy(checkedOutAtMs = clock()) }

    override suspend fun closeNet() = edit { state ->
        val active = state.activeNet ?: return@edit state
        NetState(history = (listOf(active.copy(closedAtMs = clock())) + state.history).take(HISTORY_CAP))
    }
}

class MemoryNetStore(initial: NetState = NetState(), clock: () -> Long = System::currentTimeMillis) :
    NetStore by RosterStore(initial, clock)

class FileNetStore internal constructor(file: File, clock: () -> Long = System::currentTimeMillis) :
    NetStore by fileStore(file, clock) {
    constructor(context: Context) : this(File(context.filesDir, "net_control.json"))
}

private fun fileStore(path: File, clock: () -> Long): NetStore {
    var needsBackup = false
    val initial = try {
        val text = Files.newBufferedReader(path.toPath(), Charsets.UTF_8).use { it.readText() }
        JSONObject(text).let { json ->
            NetState(json.optJSONObject("active")?.netSession(), json.getJSONArray("history").objects { netSession() }.take(HISTORY_CAP))
        }
    } catch (_: NoSuchFileException) {
        NetState()
    } catch (_: IOException) {
        needsBackup = true
        NetState()
    } catch (_: JSONException) {
        needsBackup = true
        NetState()
    } catch (_: IllegalArgumentException) {
        needsBackup = true
        NetState()
    }
    return RosterStore(initial, clock, Dispatchers.IO) { state ->
        if (needsBackup) {
            backupCorruptRoster(path)
            needsBackup = false
        }
        val json = JSONObject()
            .put("active", state.activeNet?.json() ?: JSONObject.NULL)
            .put("history", JSONArray(state.history.map(NetSession::json)))
        val temporary = File(path.parentFile, path.name + ".new")
        temporary.outputStream().use { stream ->
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        Files.move(temporary.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun backupCorruptRoster(path: File) {
    var attempt = 0
    while (true) {
        val suffix = if (attempt == 0) ".corrupt" else ".corrupt.$attempt"
        try {
            Files.copy(path.toPath(), path.toPath().resolveSibling(path.name + suffix))
            return
        } catch (_: FileAlreadyExistsException) {
            attempt++
        }
    }
}

private fun <T> JSONArray.objects(read: JSONObject.() -> T): List<T> =
    List(length()) { getJSONObject(it).read() }

private fun JSONObject.timeOrNull(name: String): Long? = if (isNull(name)) null else getLong(name)

private fun JSONObject.netSession(): NetSession = NetSession(
    getLong("id"), getString("name"), getDouble("frequencyMhz"), getString("mode"), getLong("openedAtMs"),
    timeOrNull("closedAtMs"), getJSONArray("entries").objects {
        NetEntry(getString("callsign"), optString("nameNote"), getLong("checkedInAtMs"), timeOrNull("checkedOutAtMs"),
            Traffic.valueOf(getString("traffic")), RollCall.valueOf(getString("rollCall")), optString("gridSquare"))
    },
)

private fun NetSession.json(): JSONObject = JSONObject()
    .put("id", id).put("name", name).put("frequencyMhz", frequencyMhz).put("mode", mode)
    .put("openedAtMs", openedAtMs).put("closedAtMs", closedAtMs ?: JSONObject.NULL)
    .put("entries", JSONArray(entries.map {
        JSONObject().put("callsign", it.callsign).put("nameNote", it.nameNote).put("checkedInAtMs", it.checkedInAtMs)
            .put("checkedOutAtMs", it.checkedOutAtMs ?: JSONObject.NULL).put("traffic", it.traffic.name)
            .put("rollCall", it.rollCall.name).put("gridSquare", it.gridSquare)
    }))
