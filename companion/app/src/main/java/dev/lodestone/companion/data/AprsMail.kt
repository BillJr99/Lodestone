package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

/**
 * APRSLink (Winlink's WLNK-1 gateway) email exchange over ordinary APRS messages.
 *
 * The protocol is Winlink's own: see `docs/lodestone/APRSLINK.md`. Compose is `SP to subject`,
 * then one body line per APRS message, then `/EX`. Each line waits for the ack of that line
 * before the next goes out; a reject, or no ack after [retries] attempts, stops the exchange and
 * says which line failed. Nothing is resent from the start, and [cancel] stops it at once.
 *
 * Everything here is transport agnostic so it can be tested against a scripted gateway:
 * [AprsMailGateway.send] is the only thing that touches the radio (the existing APRS transmit
 * path), and [AprsMailGateway.inbound] is what feeds the exchange from the inbound list.
 */
class AprsMail(
    private val gateway: AprsMailGateway,
    /** Typed for each exchange; never stored, logged or sent as text on its own. */
    private val password: String = "",
    /** Tries after the first while no ack comes. Defaults to the radio's own schedule. */
    private val retries: Int = RETRIES,
    /** How long one try waits for its ack. The radio's own schedule's first wait, 30 s. */
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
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

    // ---- compose --------------------------------------------------------------------------

    /**
     * Opens the compose with `SP <to> <subject>`. Returns false, and sends nothing, when the
     * address or the SP line does not fit one APRS message.
     */
    suspend fun begin(to: String, subject: String): Boolean {
        this.to = to.trim()
        this.subject = subject.trim()
        lines.clear()
        complete = false
        failure = null
        val sp = "SP ${addressee(this.to)} ${this.subject}"
        if (sp.length > MAX_CHARS) {
            return stop("The address and subject make an SP line of ${sp.length} characters; " +
                "an APRS message holds $MAX_CHARS, so take off ${sp.length - MAX_CHARS}.")
        }
        return sendCommand(sp)
    }

    /**
     * Sends one body line: split into [MAX_CHARS]-character messages, then one at a time, each
     * held until its ack. Returns false when the exchange stopped instead. A line that would end
     * or replay the mail ("/EX", "P", another command) is refused before anything goes out.
     */
    suspend fun sendLine(line: String): Boolean {
        if (stopped()) return false
        val body = line.trim()
        if (body == "/EX" || body == "P" || body.startsWith("SP") || body.startsWith("SMS")) {
            return stop("That line would end or restart the mail rather than be part of it: \"$body\".")
        }
        for (chunk in wrap(body)) {
            if (chunk == "/EX" || chunk == "P" || chunk.startsWith("SP") || chunk.startsWith("SMS")) {
                return stop("A piece of that line would be read as \"$chunk\", which ends or restarts the mail; shorten the line.")
            }
        }
        lines += body
        for (chunk in wrap(body)) {
            if (!deliver(chunk)) return false
        }
        return true
    }

    /** Finishes the compose with `/EX`, which sends it. */
    suspend fun finish(): Boolean {
        if (stopped()) return false
        val ok = deliver("/EX")
        if (ok) complete = true
        return ok
    }

    /**
     * Stops the exchange now. The line already being tried is asked to stop at the radio, so the
     * transmitter does not keep going after Cancel, and nothing further is sent from here.
     */
    suspend fun cancel() {
        val inFlight = pendingText
        if (inFlight != null) gateway.stop(gateway.callsign, inFlight)
        pendingText = null
        stop("cancelled")
    }

    // ---- inbox ----------------------------------------------------------------------------

    /**
     * This exchange's replies from the last `L`, newest first, deduped by peer, number and text
     * within [dedupSeconds]. Unnumbered reply text keeps its raw form in [AprsMailReply.raw].
     */
    fun list(dedupSeconds: Long = DEDUP_SECONDS): List<AprsMailReply> =
        inbox().map { AprsMailReply(number = replyNumber(it.text), raw = it.text) }

    /** The body of reply number [number], or null when there is none. */
    fun read(number: Int): String? = list().firstOrNull { it.number == number.toString() }?.raw

    /** Every inbound message the exchange has seen, as it came. */
    fun received(): List<AprsMessage> = gateway.inbound.toList()

    /**
     * Marks what the last `L` answered: only those replies belong to this exchange, so a reply
     * that arrived earlier is not read as one of this batch.
     */
    fun markListed(messages: List<AprsMessage>) {
        listed = messages.map { it.peer to it.text }.toSet()
    }

    private var listed: Set<Pair<String, String>> = emptySet()

    private fun inbox(): List<AprsMessage> {
        val fromGateway = gateway.inbound.filter { it.peer == gateway.callsign || gateway.callsign.isEmpty() }
        val kept = if (listed.isEmpty()) fromGateway else fromGateway.filter { (it.peer to it.text) in listed }
        return AprsMessages.dedup(kept.map { AprsListMessage(it) }, DEDUP_SECONDS).map { it.message }
    }

    // ---- login ----------------------------------------------------------------------------

    /**
     * Runs the documented login challenge. Sends any characters, waits for the reply that is
     * exactly three digits, and answers RESP with the three positioned characters plus three more
     * drawn at random, all six in random order, as the page allows. The password never leaves
     * this call: it is not stored, logged or sent on its own.
     */
    suspend fun login(): Boolean {
        if (password.isEmpty()) return stop("no password entered")
        gateway.number()                     // the prompt is a numbered message too
        when (gateway.send(gateway.callsign, LOGIN_PROMPT)) {
            is SendResult.Failed -> return stop("login could not start")
            is SendResult.Queued -> Unit
        }
        // The challenge is the reply that is exactly three digits; an ack that comes first is
        // not it. The scan stops at the challenge, so it never eats the ack of the RESP that
        // follows, and it gives up after [CHALLENGE_TRIES] replies.
        var challenge: String? = null
        for (tryNo in 1..CHALLENGE_TRIES) {
            if (stopped()) return stop("cancelled")
            val text = awaitReply()?.trim() ?: continue
            if (text.length == 3 && text.all { it.isDigit() }) { challenge = text; break }
        }
        val digits = challenge ?: return stop("login: no three-digit challenge")
        if (digits.any { it - '0' !in 1..password.length }) {
            return stop("login: the challenge asks for a character past the end of the password")
        }
        val picked = digits.map { password[it - '0' - 1] }.joinToString("")
        val resp = shuffle(picked + filler())
        val ok = deliver("RESP $resp")
        if (ok) failure = null
        return ok
    }

    // ---- the wire -------------------------------------------------------------------------

    /**
     * Sends [text] and waits for the ack of that line. Text that is not an ack or a reject (a
     * help reply, a beacon, the late ack of an earlier try) does not end the wait: it goes to the
     * inbox and the wait goes on. Retries use the radio's own schedule, and stop at once when the
     * exchange is cancelled.
     */
    private suspend fun deliver(text: String): Boolean {
        val target = "line ${lines.size + 1}"
        val id = gateway.number()
        pendingText = text
        for (attempt in 1..retries + 1) {
            if (stopped()) { pendingText = null; return false }
            when (val r = gateway.send(gateway.callsign, text)) {
                is SendResult.Failed -> { pendingText = null; return stop("$target was refused: ${r.reason}") }
                is SendResult.Queued -> Unit
            }
            when (val outcome = waitForAck(id, target)) {
                is AckOutcome.Acked -> { pendingText = null; return true }
                is AckOutcome.Rejected -> { pendingText = null; return stop(outcome.reason) }
                is AckOutcome.GiveUp -> { pendingText = null; return stop(outcome.reason) }
                is AckOutcome.Retry -> if (attempt <= retries) continue
            }
            if (attempt > retries) break
        }
        pendingText = null
        return stop("$target got no acknowledgement after ${retries + 1} ${if (retries == 0) "try" else "tries"}")
    }

    /** Sends one command and waits for its own ack. */
    private suspend fun sendCommand(text: String): Boolean {
        val id = gateway.number()
        when (gateway.send(gateway.callsign, text)) {
            is SendResult.Failed -> return stop("$text was refused")
            is SendResult.Queued -> Unit
        }
        return when (val outcome = waitForAck(id, text)) {
            is AckOutcome.Acked -> true
            is AckOutcome.Rejected -> stop(outcome.reason)
            is AckOutcome.GiveUp -> stop(outcome.reason)
            is AckOutcome.Retry -> stop("$text got no acknowledgement")
        }
    }

    /** What waiting for an ack found. */
    private sealed interface AckOutcome {
        data object Acked : AckOutcome
        data class Rejected(val reason: String) : AckOutcome
        data object Retry : AckOutcome
        data class GiveUp(val reason: String) : AckOutcome
    }

    /**
     * Waits up to [ackTimeoutMs] for a reply that acknowledges [id]: "ackNN" or "rejNN" carrying
     * that number, which is the grammar `uaprs::parse` accepts. Anything else is kept for the
     * inbox and the wait continues; the whole wait gives up at the timeout.
     */
    private suspend fun waitForAck(id: String, what: String): AckOutcome {
        while (true) {
            if (stopped()) return AckOutcome.GiveUp("cancelled")
            // The wait belongs to this coroutine's clock, so a cancelled caller ends it at once.
            val reply = withTimeoutOrNull(ackTimeoutMs) { gateway.nextInbound(ackTimeoutMs) } ?: break
            val tag = reply.trim().uppercase()
            when {
                tag == "ACK$id" || tag.startsWith("ACK$id}") -> return AckOutcome.Acked
                tag == "REJ$id" || tag.startsWith("REJ$id}") -> return AckOutcome.Rejected("$what was rejected")
                else -> gateway.unread(reply)      // not ours: the inbox keeps it, the wait goes on
            }
        }
        return AckOutcome.Retry
    }

    private suspend fun awaitReply(): String? = withTimeoutOrNull(ackTimeoutMs) { gateway.nextInbound(ackTimeoutMs) }

    private fun stop(why: String): Boolean {
        if (failure == null) failure = why
        return false
    }

    private fun stopped() = failure != null

    private var pendingText: String? = null

    companion object {
        /** One APRS message holds at most this many characters (LINK-44, and the radio's own limit). */
        const val MAX_CHARS = 67

        /** APRS-32's plain-message window, reused from [AprsMessages]. */
        const val DEDUP_SECONDS = 30L

        /**
         * Tries after the first, matching the radio's own schedule (`crates/ferrite-app/src/aprs.rs`
         * `RETRIES_DEFAULT`, five tries in all). The waits between them are the radio's
         * `RETRY_S` (30, 60, 120, 240 seconds).
         */
        const val RETRIES = 4

        /**
         * How long one line waits for its ack before the next try. The radio's own schedule waits
         * 30 s after the first try, so this is the same floor; a reply through an iGate and the
         * internet has that long.
         */
        const val ACK_TIMEOUT_MS = 30_000L

        /** How many replies login() looks at for the three-digit challenge. */
        const val CHALLENGE_TRIES = 8

        private const val LOGIN_PROMPT = "any characters"

        /**
         * The destination as Winlink wants it: an email address exactly as typed (case is part of
         * an address), or a callsign trimmed and upper case.
         */
        internal fun addressee(to: String): String =
            if (to.contains('@')) to.trim() else to.trim().uppercase()

        /**
         * Splits [line] into messages of at most [maxChars] characters, cutting on spaces where it
         * can and mid-word only when a single word does not fit.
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

        private val random = SecureRandom()

        /** Three filler characters, drawn fresh for every login. */
        internal fun filler(): String = buildString {
            repeat(3) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }

        /** The six RESP characters in a random order, so the password ones are not grouped. */
        internal fun shuffle(six: String): String {
            val chars = six.toMutableList()
            chars.shuffle(random)
            return chars.joinToString("")
        }

        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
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

    /** Every inbound message heard so far, newest first. */
    val inbound: List<AprsMessage>

    /**
     * The number the next outgoing message carries. The radio numbers its own messages
     * (`crates/ferrite-app/src/aprs_live.rs` `next_id`), and the ack names that number, so this is
     * the one the exchange matches against.
     */
    fun number(): String

    /** Queues a reply the gateway will hand over on the next [nextInbound]. */
    fun queue(message: AprsMessage)

    /** Puts text back as an inbound message, for a reply that was not ours. */
    fun unread(text: String)

    /** The next inbound message from the gateway, or null after [timeoutMs]. */
    suspend fun nextInbound(timeoutMs: Long): String?

    /** Asks the radio to stop trying the message with this text (the link's MSG_STOP). */
    suspend fun stop(to: String, text: String)

    /** Sends one APRS message through the existing transmit path. */
    suspend fun send(to: String, text: String): SendResult
}
