package dev.lodestone.companion.packet

import dev.lodestone.companion.session.Ax25Session
import dev.lodestone.companion.session.LinkEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The phone side of a packet BBS terminal (lode-m5-connected slice 1).
 *
 * It owns no screen: it collects the session's text into a bounded [transcript], writes it to
 * [file] (a temp file, then a rename so a half-written transcript is never read back), sends the
 * user's shortcuts, and records one visible line when the link ends. Call [start] once, from the
 * scope that lives as long as the terminal.
 */
class BbsTerminal(
    private val session: Ax25Session,
    private val file: File?,
) {
    companion object {
        /** Longest line the peer accepts; a longer one is refused locally. */
        const val MAX_LINE = 256

        /** Transcript bound: the oldest lines are dropped past this. */
        const val MAX_LINES = 400
    }

    /** The transcript, newest last, at most [MAX_LINES] lines. */
    val transcript = MutableStateFlow<List<String>>(emptyList())

    /** The last local error, cleared by the next successful send. */
    val error = MutableStateFlow<String?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val lines = mutableListOf<String>()

    init {
        load()
    }

    /** Follow the session: incoming text into the transcript, events as visible lines. */
    fun start() {
        job?.cancel()
        job = scope.launch {
            launch { session.incoming.collect { append(it) } }
            launch { session.events.collect { event -> append(eventLine(event)) } }
        }
    }

    /** A user shortcut: [shortcuts] pairs a name with the line to send, in order. */
    fun sendShortcut(shortcuts: List<Pair<String, String>>) {
        for ((_, line) in shortcuts) sendLine(line)
    }

    /** Send one line. Returns false and sets [error] when the line cannot be sent. */
    fun sendLine(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_LINE) {
            error.value = "line too long (${text.length} chars, limit $MAX_LINE)"
            return false
        }
        if (!session.send(text)) {
            error.value = "not connected"
            return false
        }
        error.value = null
        return true
    }

    /** Append one transcript line, dropping the oldest past [MAX_LINES]. */
    fun append(line: String) {
        synchronized(lines) {
            lines.add(line)
            while (lines.size > MAX_LINES) lines.removeAt(0)
            transcript.value = lines.toList()
        }
    }

    /** Write the transcript now (temp then rename). Safe to call from any thread. */
    fun saveNow() {
        val target = file ?: return
        val snapshot = synchronized(lines) { lines.toList() }
        val tmpFile = File(target.parentFile, target.name + ".tmp")
        tmpFile.writeText(snapshot.joinToString("\n", postfix = "\n"))
        if (!tmpFile.renameTo(target)) {
            target.writeText(snapshot.joinToString("\n", postfix = "\n"))
            tmpFile.delete()
        }
    }

    /** Read a saved transcript back into [lines] at construction time. */
    fun load() {
        val saved = file?.takeIf { it.exists() }?.readLines().orEmpty()
        synchronized(lines) {
            lines.clear()
            lines.addAll(saved.takeLast(MAX_LINES))
            transcript.value = lines.toList()
        }
    }

    private fun eventLine(event: LinkEvent): String =
        if (event.connected) "*** linked" else "*** ${event.reason}"
}
