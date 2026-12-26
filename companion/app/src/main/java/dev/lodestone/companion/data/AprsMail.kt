package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.session.SendResult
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
 * One line is in flight at a time, and the gateway's replies come from the service callsign, so an
 * `ackNN`/`rejNN` heard while a line waits is that line's own answer. Its number is the radio's, and
 * this class never guesses it. Any other reply heard meanwhile (a help reply, a beacon, the late
 * ack of an earlier line) goes to the inbox and does not end the wait.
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
        listed = emptySet()
        val sp = "SP ${addressee(this.to)} ${this.subject}"
        if (sp.length > MAX_CHARS) {
            return stop("The address and subject make an SP line of ${sp.length} characters; " +
                "an APRS message holds $MAX_CHARS, so take off ${sp.length - MAX_CHARS}.")
        }
        return transmit(sp, "the SP line")
    }

    /**
     * Sends one body line: split into [MAX_CHARS]-character messages, then one at a time, each
     * held until its ack. Returns false when the exchange stopped instead. A chunk that is itself
     * one of the gateway's commands is left out rather than sent, so prose that merely begins
     * "SP..." or "SMS..." still goes out.
     */
    suspend fun sendLine(line: String): Boolean {
        if (stopped()) return false
        val body = line.trim()
        val chunks = wrap(body).filterNot { isCommand(it) }
        if (chunks.isEmpty()) return stop("That line is only a command; it was not sent.")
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
        val ok = transmit("/EX", "the /EX that ends the mail")
        if (ok) complete = true
        return ok
    }

    /**
     * Stops the exchange now. The message being tried is asked to stop at the radio, so the
     * transmitter does not keep going after Cancel, and nothing further is sent from here.
     */
    suspend fun cancel() {
        halt("cancelled")
    }

    // ---- inbox ----------------------------------------------------------------------------

    /**
     * This exchange's replies from the last `L`, newest first, deduped by peer, number and text
     * within [dedupSeconds]. Unnumbered reply text keeps its raw form in [AprsMailReply.raw].
     */
    fun list(dedupSeconds: Long = DEDUP_SECONDS): List<AprsMailReply> =
        inbox().map { AprsMailReply(number = replyNumber(it.text), raw = it.text) }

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
        return awaitBody()
    }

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
     * this call: it is not stored, logged or sent on its own, and no failure text carries it.
     */
    suspend fun login(): Boolean {
        if (password.isEmpty()) return stop("no password entered")
        if (!transmit(LOGIN_PROMPT, "the login prompt")) return false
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
        val resp = "RESP " + shuffle(picked + filler())
        // The RESP goes out through its own path and is held as [privateText], so no failure text
        // of this exchange ever names it: the answer itself is never echoed into a report or a log.
        privateText = resp
        pending = resp
        when (val r = gateway.send(gateway.callsign, resp)) {
            is SendResult.Failed -> { privateText = null; stop("login could not start: ${r.reason}"); return false }
            is SendResult.Queued -> Unit
        }
        val deadline = clock() + scheduleMs()
        while (true) {
            if (stopped()) { halt("the RESP was cancelled"); return false }
            if (clock() >= deadline) { halt("the RESP got no acknowledgement"); return false }
            val left = (deadline - clock()).coerceAtLeast(0)
            val reply = withTimeoutOrNull(minOf(left, POLL_MS)) { gateway.nextInbound(POLL_MS) } ?: continue
            gateway.unread(reply)
            if (!isAck(reply)) continue
            val acked = reply.trim().uppercase().startsWith("ACK")
            pending = null
            privateText = null
            if (acked) { failure = null; return true }
            halt("the RESP was rejected")
            return false
        }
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
        when (val r = gateway.send(gateway.callsign, text)) {
            is SendResult.Failed -> return stop("$target was refused: ${r.reason}")
            is SendResult.Queued -> Unit
        }
        pending = text
        val deadline = clock() + scheduleMs()
        while (true) {
            if (stopped()) { halt("$target was cancelled"); return false }
            if (clock() >= deadline) { halt("$target got no acknowledgement"); return false }
            val left = (deadline - clock()).coerceAtLeast(0)
            val reply = withTimeoutOrNull(minOf(left, POLL_MS)) { gateway.nextInbound(POLL_MS) }
                ?: continue
            gateway.unread(reply)              // every reply stays for the inbox
            if (!isAck(reply)) continue        // not ours: the wait goes on
            return if (reply.trim().uppercase().startsWith("ACK")) { pending = null; true }
            else { halt("$target was rejected"); false }
        }
    }

    /** The next inbound message from the gateway, or null after [timeoutMs]. */
    private suspend fun awaitReply(timeoutMs: Long = ackTimeoutMs): String? =
        withTimeoutOrNull(timeoutMs) { gateway.nextInbound(timeoutMs) }

    /** The body the gateway answers `R#` with: the first reply that follows it. */
    private suspend fun awaitBody(): String? {
        repeat(CHALLENGE_TRIES) {
            val text = awaitReply() ?: return null
            if (text.isNotBlank()) return text
        }
        return null
    }

    /**
     * True when [reply] acknowledges or rejects a message of ours: "ackMM"/"rejMM", optionally with
     * APRS 1.1's reply-ack ("ackMM}AA"), the grammar `uaprs::parse` accepts. One message of this
     * exchange is in flight at a time, so the ack heard from the gateway is that one's.
     */
    private fun isAck(reply: String): Boolean {
        val tag = reply.trim().uppercase()
        val head = when {
            tag.startsWith("ACK") -> "ACK"
            tag.startsWith("REJ") -> "REJ"
            else -> return false
        }
        val tail = tag.drop(head.length)
        val number = tail.takeWhile { it.isDigit() }
        if (number.isEmpty()) return false
        val rest = tail.drop(number.length)
        return rest.isEmpty() || rest == "}AA" || rest.startsWith("}")
    }

    /** Stops the exchange, and the radio's tries of the message in flight unless [keep] says it was answered. */
    private suspend fun halt(why: String, keep: Boolean = false) {
        val inFlight = pending
        if (inFlight != null && !keep) gateway.stop(gateway.callsign, inFlight)
        pending = null
        stop(why)
    }

    /**
     * The RESP while it is in flight. Never written to a failure text or a log: the report names
     * only what it was answering.
     */
    private var privateText: String? = null

    /** The radio's whole retry schedule, plus one ack window for the last try. */
    private fun scheduleMs(): Long = (retryWaitsS().sum() + LAST_WAIT_S) * 1000L + ackTimeoutMs

    /** The waits between tries: the radio's schedule, or a single try when the caller turned retries off. */
    private fun retryWaitsS(): List<Long> = if (retries == 0) listOf(ackTimeoutMs / 1000L) else RETRY_WAITS_S

    private fun stop(why: String): Boolean {
        if (failure == null) failure = why
        return false
    }

    private fun stopped() = failure != null

    private var pending: String? = null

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

        /** How many replies login() looks at for the three-digit challenge. */
        const val CHALLENGE_TRIES = 8

        private const val LOGIN_PROMPT = "any characters"

        /** APRSLink's commands, with an argument (`SP to subject`, `R2`, `A alias=address`, ...). */
        private val COMMANDS_WITH_ARG = listOf("SP", "SMS", "R", "Y", "F", "K", "G", "A")

        /** The gateway's commands that stand alone (APRSLINK.md). */
        private val COMMANDS_ALONE = listOf("/EX", "P", "L", "I", "AL", "B", "BYE", "LOGOFF")

        /**
         * True when [chunk] is itself one of the gateway's commands, case aside: one that stands
         * alone, or one with its argument in the same message. Prose that merely begins like a
         * command ("SPRING cleaning", "SMSes") is not one.
         */
        internal fun isCommand(chunk: String): Boolean {
            val up = chunk.trim().uppercase()
            if (up in COMMANDS_ALONE) return true
            val head = up.takeWhile { it.isLetterOrDigit() || it == '/' }
            if (head !in COMMANDS_WITH_ARG) return false
            val rest = up.drop(head.length)
            return when (head) {
                "R", "Y", "K" -> rest.isNotEmpty() && rest.all { it.isDigit() }
                "F", "G" -> rest.isNotEmpty() && rest.substringBefore(' ').all { it.isDigit() }
                else -> rest.startsWith(" ")
            }
        }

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
