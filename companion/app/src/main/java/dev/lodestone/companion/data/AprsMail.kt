package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.session.SendResult

/**
 * APRSLink (Winlink's WLNK-1 gateway) email exchange over ordinary APRS messages.
 *
 * The protocol is Winlink's own: see `docs/lodestone/APRSLINK.md`. Compose is `SP to subject`,
 * then one body line per APRS message, then `/EX`. Each line waits for the gateway's ack before
 * the next goes out; a reject, or no ack after [retries] attempts, stops the exchange and says
 * which line failed. Nothing is resent from the start.
 *
 * Everything here is transport agnostic so it can be tested against a scripted gateway:
 * [send] is the only thing that touches the radio (the existing APRS transmit path), and
 * [receive] is what feeds the exchange from the inbound message list.
 */
class AprsMail(
    private val gateway: AprsMailGateway,
    /** Typed for each exchange; never stored, logged or sent as text on its own. */
    private val password: String = "",
    /** Tries after the first while no ack comes. Defaults to the radio's [RETRIES]. */
    private val retries: Int = RETRIES,
    /** How long a line waits for its ack before the next try. */
    private val ackTimeoutMs: Long = 4_000,
) {
    /** The destination of the compose in progress, as the user typed it. */
    var to: String = ""
        private set

    var subject: String = ""
        private set

    /** Body lines composed so far, before they are wrapped for the air. */
    val lines = ArrayList<String>()

    /** True once `/EX` was acknowledged. */
    var complete: Boolean = false
        private set

    /** Why the exchange stopped short, or null when it has not stopped. */
    var failure: String? = null
        private set

    /** True while a line has gone out and its ack has not come back. */
    fun hasPendingLine(): Boolean = pendingLine != null

    private var pendingLine: String? = null
    private var challenge: String = ""

    // ---- compose --------------------------------------------------------------------------

    /** Opens the compose with `SP <to> <subject>`; returns false when the radio refused it. */
    suspend fun begin(to: String, subject: String): Boolean {
        this.to = to.trim()
        this.subject = subject.trim()
        lines.clear()
        complete = false
        failure = null
        return sendCommand("SP ${addressee(this.to)} ${this.subject}").let { ok ->
            if (!ok) false else true
        }
    }

    /**
     * Queues one body line. It is held until the previous line's ack arrives, split into
     * [maxChars]-character messages, and sent one at a time. Returns false when the exchange
     * stopped instead.
     */
    suspend fun sendLine(line: String): Boolean {
        awaitAck()
        if (stopped()) return false
        val chunks = wrap(line)
        lines += line
        for (chunk in chunks) {
            if (!deliver(chunk)) return false
        }
        return true
    }

    /** Finishes the compose with `/EX`, which sends it. */
    suspend fun finish(): Boolean {
        awaitAck()
        if (stopped()) return false
        return deliver("/EX").also { if (it) complete = true }
    }

    /** Stops the exchange: what went out stays out, nothing further is sent. */
    fun cancel() {
        pendingLine = null
        stop("cancelled")
    }

    // ---- inbox ----------------------------------------------------------------------------

    /**
     * The replies the gateway has sent, newest first, deduped by peer, number and text within
     * [dedupSeconds]. A reply without a number keeps its raw text in [AprsMailReply.raw].
     */
    fun list(dedupSeconds: Long = DEDUP_SECONDS): List<AprsMailReply> =
        gateway.inbound
            .filter { it.peer == gateway.callsign || gateway.callsign.isEmpty() }
            .let { AprsMessages.dedup(it.map { m -> AprsListMessage(m) }, dedupSeconds) }
            .map { AprsMailReply(number = replyNumber(it.message.text), raw = it.message.text) }
            .sortedBy { it.number.toIntOrNull() ?: Int.MAX_VALUE }

    /** The body of reply number [number], or null when there is none. */
    fun read(number: Int): String? = list().firstOrNull { it.number == number.toString() }?.raw

    /** Every inbound message the exchange has seen, as it came. */
    fun received(): List<AprsMessage> = gateway.inbound.toList()

    // ---- login ----------------------------------------------------------------------------

    /**
     * Runs the documented login challenge. Sends any characters, reads the three-digit
     * challenge, and answers RESP with the three positioned characters plus three of ours.
     * Returns false when the gateway did not answer; the password never leaves this call.
     */
    suspend fun login(): Boolean {
        if (password.isEmpty()) { stop("no password entered"); return false }
        when (gateway.send(gateway.callsign, LOGIN_PROMPT)) {
            is SendResult.Failed -> { stop("login could not start"); return false }
            is SendResult.Queued -> Unit
        }
        val reply = awaitReply() ?: run { stop("login: no acknowledgement"); return false }
        val digits = reply.filter { it.isDigit() }
        if (digits.length != 3) { stop("login: the challenge was not three digits"); return false }
        challenge = digits
        val positions = digits.map { it - '0' }
        val picked = buildString {
            for (p in positions) if (p in 1..password.length) append(password[p - 1])
        }
        val filler = "Qz5"
        // RESP must itself be acknowledged, or a lost ack would look like a login.
        val ok = deliver("RESP $picked$filler")
        if (ok) failure = null
        return ok
    }

    // ---- the wire -------------------------------------------------------------------------

    private suspend fun deliver(text: String): Boolean {
        val target = "line ${lines.size + 1}"   // the line being sent is not yet in [lines]
        pendingLine = text
        when (val r = gateway.send(gateway.callsign, text)) {
            is SendResult.Failed -> { pendingLine = null; return stop("$target was refused: ${r.reason}") }
            is SendResult.Queued -> Unit
        }
        val first = awaitReply()
        if (first != null) {
            pendingLine = null
            if (isReject(first)) { stop("${lines.size}: rejected: $first"); return false }
            return true
        }
        for (tryNo in 2..retries + 1) {
            when (val r = gateway.send(gateway.callsign, text)) {
                is SendResult.Failed -> { pendingLine = null; return stop("$target was refused: ${r.reason}") }
                is SendResult.Queued -> {
                val again = awaitReply()
                if (again != null) {
                    pendingLine = null
                    if (isReject(again)) { stop("${lines.size}: rejected: $again"); return false }
                    return true
                }
            }
            }
        }
        pendingLine = null
        return stop("$target got no acknowledgement after ${retries + 1} attempts")
    }

    /** Sends one command line, treating an ack as success. */
    /**
     * Sends one command and waits for its acknowledgement. A reply that refuses the command is not
     * an acknowledgement, so it stops the exchange and says what was refused.
     */
    private suspend fun sendCommand(text: String): Boolean {
        when (gateway.send(gateway.callsign, text)) {
            is SendResult.Failed -> return stop("$text was refused")
            is SendResult.Queued -> Unit
        }
        val reply = awaitReply()
        if (reply == null) return stop("$text got no acknowledgement")
        if (isReject(reply)) return stop("$text was rejected: $reply")
        return true
    }

    private suspend fun awaitAck() {
        if (pendingLine == null) return
        awaitReply()
        pendingLine = null
    }

    private suspend fun awaitReply(): String? = gateway.nextInbound(ackTimeoutMs)

    private fun stop(why: String): Boolean {
        if (failure == null) failure = why
        return false
    }

    private fun stopped() = failure != null

    companion object {
        /** One APRS message holds at most this many characters (LINK-44, and the radio's own limit). */
        const val MAX_CHARS = 67

        /** APRS-32's plain-message window, reused from [AprsMessages]. */
        const val DEDUP_SECONDS = 30L

        /** Matches the radio's default: 4 tries after the first. */
        const val RETRIES = 4

        private const val LOGIN_PROMPT = "any characters"

        /**
         * The destination as Winlink wants it: an email address exactly as typed (case is part of
         * an address), or a callsign trimmed and upper case.
         */
        internal fun addressee(to: String): String =
            if (to.contains('@')) to.trim() else to.trim().uppercase()

        /** A gateway reply that refuses the line instead of acknowledging it. */
        internal fun isReject(reply: String): Boolean =
            reply.trim().uppercase().startsWith("REJ") ||
                reply.trim().uppercase().startsWith("ERR")

        /**
         * Splits [line] into messages of at most [maxChars] characters, cutting on spaces
         * where it can and mid-word only when a single word does not fit.
         */
        internal fun wrap(line: String, maxChars: Int = MAX_CHARS): List<String> {
            require(maxChars > 0)
            val words = line.split(' ')
            val out = ArrayList<String>()
            var cur = ""
            for ((i, w) in words.withIndex()) {
                val sep = if (i == 0) "" else " "
                if (cur.length + sep.length + w.length <= maxChars) { cur += sep + w; continue }
                if (cur.isNotEmpty()) { out += cur; cur = "" }
                var rest = w
                while (rest.length > maxChars) { out += rest.take(maxChars); rest = rest.drop(maxChars) }
                cur = rest
            }
            out += cur
            return out.ifEmpty { listOf("") }
        }
    }
}

/**
 * The gateway's message number at the front of [text]: "2 Winlink msg ..." is reply 2, and a plain-text reply
 * ("REJ second line refused", "??? something else") has no number, so it is shown as it came and cannot be read by
 * number. Winlink numbers the replies in its own list; this reads that number back.
 */
internal fun replyNumber(text: String): String {
    val m = Regex("^(\\d{1,5})\\b").find(text.trim()) ?: return ""
    return m.groupValues[1]
}

/** One reply as the inbox shows it: its gateway number, and the text exactly as it arrived. */
data class AprsMailReply(val number: String, val raw: String)

/** The sender side of an APRSLink exchange, and the inbound queue the screen reads. */
interface AprsMailGateway {
    /** The service callsign, WLNK-1. */
    val callsign: String

    /** The three-digit login challenge the last exchange saw, for tests and the screen. */
    val challenge: String
    get() = ""

    /** Every inbound message heard so far, newest first. */
    val inbound: List<AprsMessage>

    /** Queues a reply the gateway will hand over on the next [nextInbound]. */
    fun queue(message: AprsMessage)

    /** The next inbound message from the gateway, or null after [timeoutMs]. */
    suspend fun nextInbound(timeoutMs: Long): String?

    /** Sends one APRS message through the existing transmit path. */
    suspend fun send(to: String, text: String): SendResult
}
