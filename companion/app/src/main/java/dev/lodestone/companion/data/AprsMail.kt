// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

/**
 * APRSLink (Winlink's WLNK-1 gateway) email exchange over ordinary APRS messages.
 *
 * The protocol is Winlink's own: see `docs/lodestone/APRSLINK.md`. Compose is `SP to subject`,
 * then one body line per APRS message, then `/EX`. Each line waits for its ack before the next goes
 * out; a reject, or no ack once the radio has tried the line its whole schedule, stops the exchange
 * and names the line that failed. Nothing is resent from the top, and [cancel] stops it at once.
 *
 * Every line is handed to the radio exactly once. The radio numbers the message itself and repeats
 * it on its own schedule (`crates/ferrite-app/src/aprs.rs` `RETRIES_DEFAULT`, `RETRY_S`: five tries,
 * 30, 60, 120 and 240 seconds apart), so a line is one message there until an ack ends it. This class
 * waits out that schedule and sends no second copy. When the exchange ends for any reason but an
 * ack it asks the radio to stop the line it is trying, so the transmitter does not keep repeating
 * after Cancel, a reject, or a timeout.
 *
 * Only an acknowledgement or rejection for the radio's assigned number ends the wait.
 * Unrelated traffic stays in the inbox.
 *
 * Everything here is transport agnostic so it can be tested against a scripted gateway:
 * [AprsMailGateway.send] is the only thing that touches the radio (the existing APRS transmit path),
 * and [AprsMailGateway.inbound] is what feeds the exchange from the inbound list.
 */
class AprsMail(
    private val gateway: AprsMailGateway,
    /** Typed for each exchange; never stored, logged or sent as text on its own. */
    private val password: String = "",
    /** Tries after the first while no ack comes. Defaults to the radio's own schedule. */
    private val retries: Int = RETRIES,
    /** How long one try waits for its ack. The radio's own schedule's first wait, 30 s. */
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    /** Monotonic milliseconds; tests pass the test scheduler's clock. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    init { require(retries in 0..RETRIES) }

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

    /** True while a compose is open: after a successful `SP`, before `/EX`, a stop or a failure. */
    var composing: Boolean = false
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
        composing = false
        failure = null
        listed = emptyList()
        stoppedText = null
        val sp = "SP ${addressee(this.to)} ${this.subject}"
        if (sp.length > MAX_CHARS) {
            return stop("The address and subject make an SP line of ${sp.length} characters; " +
                "an APRS message holds $MAX_CHARS, so take off ${sp.length - MAX_CHARS}.")
        }
        val ok = transmit(sp, "the SP line")
        composing = ok
        return ok
    }

    /**
     * Sends one body line: split into [MAX_CHARS]-character messages, then one at a time, each
     * held until its ack. Refuse a standalone command before sending any part of the line.
     */
    suspend fun sendLine(line: String): Boolean {
        if (stopped()) return false
        if (!composing) return stop("no compose is open: start with SP first")
        val body = line.trim()
        val chunks = wrap(body)
        if (body.isEmpty() || chunks.any { isCommand(it) }) return stop("That line is only a command; it was not sent.")
        lines += body
        val at = lines.size
        for ((k, chunk) in chunks.withIndex()) {
            val piece = if (chunks.size == 1) "line $at" else "line $at, part ${k + 1} of ${chunks.size}"
            if (!transmit(chunk, piece)) return false
        }
        return true
    }

    /** Finishes the compose with `/EX`, which sends it. */
    suspend fun finish(): Boolean {
        if (stopped()) return false
        if (!composing) return stop("no compose is open: start with SP first")
        val ok = transmit("/EX", "the /EX that ends the mail")
        if (ok) {
            complete = true
            composing = false
        }
        return ok
    }

    /**
     * Stops the exchange now. The message being tried is asked to stop at the radio, so the
     * transmitter does not keep going after Cancel, and nothing further is sent from here.
     */
    suspend fun cancel() {
        if (complete) return
        composing = false
        halt("cancelled")
    }

    // ---- inbox ----------------------------------------------------------------------------

    /**
     * This exchange's replies from the last `L`, newest first, deduped by peer, number and text
     * within [dedupSeconds]. Unnumbered reply text keeps its raw form in [AprsMailReply.raw].
     */
    fun list(dedupSeconds: Long = DEDUP_SECONDS): List<AprsMailReply> =
        AprsMessages.dedup(listed, dedupSeconds).map {
            AprsMailReply(number = it.number.ifEmpty { replyNumber(it.message.text) }, raw = it.message.text)
        }

    private var listed = emptyList<AprsListMessage>()

    /** Collect only the current L replies. A quiet or empty batch clears the previous list. */
    suspend fun refreshList(): Boolean {
        listed = emptyList()
        if (!transmit("L", "the inbox request")) return false
        val deadline = clock() + ackTimeoutMs
        val batch = mutableListOf<AprsListMessage>()
        while (!stopped() && batch.size < 5) {
            val text = nextContent(deadline) ?: break
            batch.add(0, AprsListMessage(gateway.unread(text)))
        }
        if (stopped()) return false
        listed = batch
        return true
    }

    /**
     * The body of reply number [number], as the gateway answers `R#` (APRSLINK.md): the reply's own
     * text, never a guess from the list line, which a mail body beginning with a digit looks like.
     * Null when the exchange stopped instead.
     */
    suspend fun read(number: Int): String? {
        if (stopped()) return null
        if (!transmit("R$number", "the read of reply $number")) return null
        // The gateway's answer is the reply itself, numbered or not; the first reply after `R#` is
        // it, whatever the text begins with.
        return nextContent(clock() + ackTimeoutMs)
    }

    /** Every inbound message the exchange has seen, as it came, except a radio echo of the stopped text. */
    fun received(): List<AprsMessage> =
        gateway.inbound.filter { it.text != stoppedText }.toList()

    // ---- login ----------------------------------------------------------------------------

    /**
     * Runs the documented login challenge. Sends any characters, waits for the reply that is
     * exactly three digits, and answers RESP with the three positioned characters plus three more
     * drawn at random, all six in random order, as the page allows. The password never leaves
     * this call: it is not stored, logged or sent on its own, and no failure text carries it.
     */
    suspend fun login(): Boolean {
        if (stopped()) return false
        if (password.isEmpty()) return stop("no password entered")
        if (!transmit(LOGIN_PROMPT, "the login prompt")) return false
        val deadline = clock() + ackTimeoutMs
        var challenge: String? = null
        for (attempt in 1..CHALLENGE_TRIES) {
            val text = nextContent(deadline)?.trim() ?: break
            if (text.length == 3 && text.all { it in '0'..'9' }) {
                challenge = text
                break
            }
            gateway.unread(text)
        }
        val digits = challenge ?: return stop("login: no three-digit challenge within $ackTimeoutMs ms")
        if (digits.any { it - '0' !in 1..password.length }) {
            return stop("login: the challenge asks for a character past the end of the password")
        }
        val picked = digits.map { password[it - '0' - 1] }.joinToString("")
        val resp = "RESP " + shuffle(picked + filler())
        return transmit(resp, "the login response")
    }

    // ---- the wire -------------------------------------------------------------------------

    /**
     * Hands [text] to the radio once and waits for the ack of that message.
     *
     * The radio repeats the message on its own schedule, so this waits out that schedule
     * ([scheduleMs]) and sends no second copy. A reply that is not an ack or a reject (a help
     * reply, a beacon, the late ack of an earlier line) goes to the inbox and does not end the
     * wait.
     */
    private suspend fun transmit(text: String, target: String): Boolean {
        if (stopped()) return false
        val number = gateway.send(gateway.callsign, text) ?: return stop("$target was refused")
        pending = text
        val deadline = clock() + scheduleMs()
        val strays = LinkedHashSet<String>()
        while (!stopped()) {
            val left = deadline - clock()
            if (left <= 0) {
                val stray = if (strays.isEmpty()) "" else
                    "; " + strays.joinToString(", ") + " arrived while $number was expected"
                halt("$target got no acknowledgement$stray")
                return false
            }
            val reply = awaitReply(minOf(left, POLL_MS)) ?: continue
            if (stopped()) return false
            gateway.unread(reply)
            val answer = ACK.matchEntire(reply.trim()) ?: continue
            if (!answer.groupValues[2].equals(number, ignoreCase = true)) {
                strays += "${answer.groupValues[1]} ${answer.groupValues[2]}"
                continue
            }
            if (answer.groupValues[1].equals("rej", ignoreCase = true)) {
                halt("$target was rejected")
                return false
            }
            pending = null
            return true
        }
        // Cancel may have arrived while the gateway was still assigning the number.
        if (pending != null) halt("cancelled")
        return false
    }

    /** The next inbound message from the gateway, or null after [timeoutMs]. */
    private suspend fun awaitReply(timeoutMs: Long = ackTimeoutMs): String? =
        withTimeoutOrNull(timeoutMs) { gateway.nextInbound(timeoutMs) }

    /** Ignore stray acknowledgements without restarting the reply deadline. */
    private suspend fun nextContent(deadline: Long): String? {
        while (!stopped()) {
            val left = deadline - clock()
            if (left <= 0) return null
            val text = awaitReply(left) ?: return null
            if (stopped()) return null
            if (text.isNotBlank() && !ACK.matches(text.trim())) return text
            gateway.unread(text)
        }
        return null
    }

    /** LINK-49 identifies the pending message by peer and text, even for the login response. */
    private suspend fun halt(why: String) {
        stop(why)
        val inFlight = pending ?: return
        pending = null
        stoppedText = inFlight
        gateway.stop(gateway.callsign, inFlight)
    }

    /** The radio waits LAST_WAIT_S after its final attempt, even with retries disabled. */
    private fun scheduleMs(): Long =
        (RETRY_WAITS_S.take(retries).sum() + LAST_WAIT_S) * 1000L + ackTimeoutMs

    private fun stop(why: String): Boolean {
        if (failure == null) failure = why
        // A failed line, a reject or a timeout ends the compose: no further line or /EX can go, so the
        // screen's Send line must not come back on.
        composing = false
        return false
    }

    private fun stopped() = failure != null

    private var pending: String? = null

    /** The text whose sending was stopped, so a radio echo of it is not shown as received. */
    private var stoppedText: String? = null

    companion object {
        /** One APRS message holds at most this many characters (LINK-44, and the radio's own limit). */
        const val MAX_CHARS = 67

        /** APRS-32's plain-message window, reused from [AprsMessages]. */
        const val DEDUP_SECONDS = 30L

        /**
         * Tries after the first, matching the radio's own schedule (`crates/ferrite-app/src/aprs.rs`
         * `RETRIES_DEFAULT`, five tries in all).
         */
        const val RETRIES = 4

        /**
         * The radio's waits between tries (`RETRY_S`), and the last wait before it marks a message
         * failed (`LAST_WAIT_S`).
         */
        val RETRY_WAITS_S = listOf(30L, 60L, 120L, 240L)
        const val LAST_WAIT_S = 240L

        /** How long one try waits for its ack. The radio's own schedule's first wait, 30 s. */
        const val ACK_TIMEOUT_MS = 30_000L

        /** How often a wait looks again at the gateway, bounded by the time left. */
        const val POLL_MS = 250L

        /** A bound on the replies login() scans for the challenge; the deadline, not this, ends the scan. */
        const val CHALLENGE_TRIES = 8

        private val ACK = Regex("(ack|rej)([a-z0-9]{1,5})(?:}[a-z0-9]{0,2})?", RegexOption.IGNORE_CASE)

        private const val LOGIN_PROMPT = "any characters"

        /** Match whole commands, leaving prose such as "SPRING cleaning" and "SMSes" alone. */
        private val COMMAND = Regex(
            """/EX|P|L|I|AL|B|BYE|LOGOFF|H|\?\w?|G|[RYKG] *\d+|F *\d+ +.+|(?:SP|SMS) +\S+ +.+|A +\S+=.*""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isCommand(chunk: String): Boolean = COMMAND.matches(chunk.trim())

        /**
         * The destination as Winlink wants it: an email address exactly as typed (case is part of
         * an address), or a callsign trimmed and upper case.
         */
        internal fun addressee(to: String): String =
            if (to.contains('@')) to.trim() else to.trim().uppercase()

        /**
         * Prefer a space between words. Move the cut back when it would turn part of the
         * body into a standalone command. The caller checks all pieces before sending any.
         */
        internal fun wrap(line: String, maxChars: Int = MAX_CHARS): List<String> {
            require(maxChars > 0)
            val out = ArrayList<String>()
            var rest = line
            while (rest.length > maxChars) {
                val space = rest.lastIndexOf(' ', maxChars)
                var cut = if (space > 0) space else maxChars
                while (cut > 1 && (isCommand(rest.take(cut)) ||
                        isCommand(rest.substring(cut, minOf(rest.length, cut + maxChars + 1))))) {
                    cut--
                }
                out += rest.take(cut).trimEnd()
                rest = rest.drop(cut).trimStart()
            }
            if (rest.isNotEmpty()) out += rest
            return out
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

    /** Queues a reply the gateway will hand over on the next [nextInbound]. */
    fun queue(message: AprsMessage)

    /** Puts text back as an inbound message, for a reply that was not ours. */
    fun unread(text: String): AprsMessage

    /** The next inbound message from the gateway, or null after [timeoutMs]. */
    suspend fun nextInbound(timeoutMs: Long): String?

    /** Asks the radio to stop trying the message with this text (the link's MSG_STOP). */
    suspend fun stop(to: String, text: String)

    /** Queue once. Return the assigned APRS number, or null if the radio refused the message. */
    suspend fun send(to: String, text: String): String?
}
