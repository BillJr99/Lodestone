// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.delay

/**
 * ICS-213 general message (the FEMA general message form), composed in Companion and sent as numbered
 * APRS messages over the existing link path. Every part fits one APRS message (67 characters) and carries
 * an "ICS213 n/m: " header, so the receiving station can reassemble the body in order and notice a missing
 * or out-of-order part. What goes on the air is `ics213FullText`: the From, Subject, Reply and Approved-by
 * fields lead the numbered parts so the receiver sees the whole form, not just the body. The plain-text
 * wire form is delivery-agnostic: `ics213Wire` is the full message a later Winlink delivery (the M6 card)
 * would carry, and the numbered parts work unchanged over any path that moves short text lines.
 */

/** The form's fields, exactly the ICS-213 headings people expect on paper. */
data class Ics213Form(
    val to: String = "",          // the addressee: the station's callsign for APRS delivery
    val from: String = "",        // sender: name and position (the radio's own callsign signs the APRS parts)
    val subject: String = "",
    val message: String = "",
    val reply: String = "",       // the reply or action asked for, optional
    val approvedBy: String = "",  // name and position of the releasing official, optional
    val dateUtc: String = "",     // filled in at send time when blank
)

const val ICS213_MAX_MESSAGE = 600      // body characters; keeps the part count bounded for APRS
const val ICS213_MAX_PARTS = 12         // a message longer than this is refused, not cut

/** One numbered APRS part, parsed back out of the wire text. */
data class Ics213Part(val number: Int, val total: Int, val payload: String)

private val partRegex = Regex("^ICS213 (\\d{1,2})/(\\d{1,2}): (.*)$", RegexOption.DOT_MATCHES_ALL)

/** The addressee as APRS wants it: trimmed, upper case, at most 9 characters. */
internal fun ics213Addressee(to: String): String = to.trim().uppercase()

/** The body as the parts carry it: all runs of whitespace collapsed to single spaces. */
internal fun ics213Body(message: String): String = message.replace(Regex("\\s+"), " ").trim()

/** True when every character survives the radio's message path: printable ASCII, no | ~ { . */
internal fun ics213AsciiSafe(text: String): Boolean =
    text.all { it.code in 0x20..0x7E && it != '|' && it != '~' && it != '{' }

/** What goes on the air: the header fields lead, the body follows, all on one collapsed line. */
internal fun ics213FullText(form: Ics213Form): String = buildString {
    append("From: ${ics213Body(form.from)}; ")
    append("Subj: ${ics213Body(form.subject)}; ")
    if (form.reply.isNotBlank()) append("Reply: ${ics213Body(form.reply)}; ")
    if (form.approvedBy.isNotBlank()) append("Approved by: ${ics213Body(form.approvedBy)}; ")
    append(ics213Body(form.message))
}

private val addresseeChars = Regex("[A-Z0-9-]+")

/** Every problem that stops the form from being sent, in form order. Empty means the form is sendable. */
fun ics213Validate(form: Ics213Form): List<String> {
    val problems = mutableListOf<String>()
    val to = ics213Addressee(form.to)
    if (to.isEmpty()) problems += "Enter who the message goes to (a callsign, for example N0CALL-9)."
    else if (to.length > 9) problems += "The addressee holds at most 9 characters (a callsign with its SSID)."
    else if (!addresseeChars.matches(to)) problems += "The addressee can hold letters, numbers and dashes only (a callsign, for example N0CALL-9)."
    if (form.from.isBlank()) problems += "Enter who the message is from (name and position)."
    else if (form.from.length > 60) problems += "The sender line holds at most 60 characters."
    if (form.subject.isBlank()) problems += "Enter a subject."
    else if (form.subject.length > 60) problems += "The subject holds at most 60 characters."
    if (form.message.isBlank()) problems += "Type the message body."
    else {
        if (form.message.length > ICS213_MAX_MESSAGE) {
            problems += "The message body holds at most $ICS213_MAX_MESSAGE characters; this one has ${form.message.length}."
        } else if (ics213Parts(ics213FullText(form)).size > ICS213_MAX_PARTS) {
            problems += "This message, with its header fields, needs more than $ICS213_MAX_PARTS APRS messages; shorten it."
        }
    }
    if (form.reply.length > 120) problems += "The reply line holds at most 120 characters."
    if (form.approvedBy.length > 60) problems += "The approved-by line holds at most 60 characters."
    // The radio refuses anything outside printable ASCII (and the | ~ { characters), so a form with
    // such a character would be refused mid-send, after earlier parts already went out.
    val freeText = listOf(
        "the sender line" to ics213Body(form.from),
        "the subject" to ics213Body(form.subject),
        "the message body" to ics213Body(form.message),
        "the reply line" to ics213Body(form.reply),
        "the approved-by line" to ics213Body(form.approvedBy),
    )
    for ((name, text) in freeText) {
        if (!ics213AsciiSafe(text)) {
            problems += "The radio carries plain ASCII only (no accents, emoji, or the | ~ { characters); check $name."
        }
    }
    return problems
}

/** The form with its date stamp filled in from the clock when the form left it blank. */
fun ics213WithDate(form: Ics213Form, nowUtc: String = ics213NowUtc()): Ics213Form =
    if (form.dateUtc.isBlank()) form.copy(dateUtc = nowUtc) else form

fun ics213NowUtc(): String =
    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))

/**
 * Splits the body into wire parts "ICS213 n/m: ...", each at most [maxChars] characters, breaking on
 * spaces when it can and mid-word only when a single word does not fit. The header's width depends on
 * the final part count, so the split restarts once the count is known and repeats until it is stable.
 */
fun ics213Parts(message: String, maxChars: Int = 67): List<String> {
    val body = ics213Body(message)
    var total = 1
    while (true) {
        val width = maxChars - "ICS213 $total/$total: ".length
        val payloads = wrap(body, width)
        if (payloads.size == total) return payloads.mapIndexed { i, p -> "ICS213 ${i + 1}/$total: $p" }
        total = payloads.size
    }
}

/**
 * Greedy word wrap: payloads break on spaces, and a separator space that lands on a break travels
 * with the next payload (a payload starts with the space, never ends with one), so joining the
 * payloads back with no separator reproduces the body exactly. Mid-word cuts happen only when a
 * single word is longer than the width.
 */
private fun wrap(text: String, width: Int): List<String> {
    require(width > 0)
    val parts = mutableListOf<String>()
    var line = ""
    var owed = false            // a separator space is owed before the next word
    for (word in text.split(' ')) {
        var chunk = word
        var sep = owed
        owed = false
        while (true) {
            val lead = if (line.isEmpty()) (if (sep) " " else "") else " "
            val candidate = line + lead + chunk
            if (candidate.length <= width) {
                line = candidate
                break
            }
            if (line.isNotEmpty()) {   // the word starts the next payload, separator space and all
                parts += line
                line = ""
                sep = true
                continue
            }
            val unit = lead + chunk    // a single word longer than a line: hard-break it
            parts += unit.take(width)
            chunk = unit.drop(width)
            sep = false
        }
    }
    if (line.isNotEmpty()) parts += line
    return parts.ifEmpty { listOf("") }
}

/** Parses one wire part; null when the text is not an ICS-213 numbered part. */
fun parseIcs213Part(text: String): Ics213Part? {
    val m = partRegex.find(text.trim()) ?: return null
    val n = m.groupValues[1].toInt()
    val t = m.groupValues[2].toInt()
    if (n !in 1..t || t !in 1..99) return null
    return Ics213Part(n, t, m.groupValues[3])
}

/**
 * Reassembles the payloads in part order; null when parts are missing, conflicting or out of range.
 * An identical repeated part (an APRS retry arriving twice) is counted once; the same part number
 * carrying different text is a conflict and refuses the whole message.
 */
fun reassemble(parts: List<String>): String? {
    val parsed = parts.distinct().map { parseIcs213Part(it) ?: return null }
    if (parsed.isEmpty()) return null
    val total = parsed.first().total
    if (parsed.any { it.total != total } || parsed.map { it.number }.distinct().size != parsed.size) return null
    if (parsed.minOf { it.number } != 1 || parsed.maxOf { it.number } != total) return null
    // Every part must be there, not just the first and the last: 1/3 with 3/3 is a torn message.
    if (parsed.size != total) return null
    return parsed.sortedBy { it.number }.joinToString("") { it.payload }
}

/** The whole message as plain text: what the screen shares, and what a later Winlink delivery would send. */
fun ics213Wire(form: Ics213Form): String = buildString {
    appendLine("ICS-213 GENERAL MESSAGE")
    appendLine("To: ${ics213Addressee(form.to)}")
    appendLine("From: ${form.from.trim()}")
    appendLine("Date/time: ${form.dateUtc.ifBlank { "not set" }} UTC")
    appendLine()
    appendLine("Subject: ${form.subject.trim()}")
    appendLine()
    appendLine("Message:")
    appendLine(form.message.trim())
    if (form.reply.isNotBlank()) { appendLine(); appendLine("Reply or action requested:"); appendLine(form.reply.trim()) }
    if (form.approvedBy.isNotBlank()) { appendLine(); appendLine("Approved by: ${form.approvedBy.trim()}") }
}

/** A one-line summary for the send result; the part count is what really goes on the air. */
fun ics213SummaryLine(form: Ics213Form): String {
    val parts = if (form.message.isBlank()) 0 else ics213Parts(ics213FullText(form)).size
    return "ICS-213 to ${ics213Addressee(form.to)}: ${form.subject.trim()} ($parts part${if (parts == 1) "" else "s"})"
}

/** How a send ended: [sent] parts went to the radio; [whyStopped] says why the rest did not. */
data class Ics213SendReport(val sent: Int, val total: Int, val whyStopped: String?) {
    val complete: Boolean get() = sent == total
}

/** Which part of the message is being queued right now, shown while the send runs. */
data class Ics213Sending(val part: Int, val total: Int)

/**
 * Only one ICS-213 send runs at a time. The ViewModel asks [tryBegin] when the Send button is
 * tapped; false means a send is already running and the second tap must be ignored.
 */
class Ics213SendGuard {
    private var running = false
    fun tryBegin(): Boolean {
        if (running) return false
        running = true
        return true
    }
    fun end() { running = false }
}

/**
 * How many outgoing messages the radio is still trying, across every peer: the radio's four-slot
 * outgoing queue is global, so this count is what the send loop waits on and what decides whether
 * a new message can start at all.
 */
fun ics213InFlight(messages: List<AprsMessage>): Int =
    messages.count { !it.inbound && (it.state == MessageState.Pending || it.state == MessageState.Retrying) }

/**
 * Sends the numbered parts one at a time. The radio holds only a few outgoing messages at once
 * (four are tried at a time), so before every part after the first the loop waits until
 * [inFlight] reports fewer than [maxInFlight] messages still being tried, giving the station time
 * to acknowledge. A part the radio refuses, or a queue that never frees up inside [maxWaitMs],
 * stops the loop and the report says exactly which parts went out.
 */
suspend fun ics213SendParts(
    parts: List<String>,
    maxInFlight: Int = 4,
    send: suspend (String) -> SendResult,
    inFlight: suspend () -> Int,
    waitMs: Long = 1_000,
    maxWaitMs: Long = 300_000,
    sleep: suspend (Long) -> Unit = { delay(it) },
    onPart: (Int, Int) -> Unit = { _, _ -> },
): Ics213SendReport {
    var sent = 0
    for ((index, part) in parts.withIndex()) {
        onPart(index + 1, parts.size)
        if (index > 0) {
            var waited = 0L
            while (inFlight() >= maxInFlight) {
                if (waited >= maxWaitMs) {
                    return Ics213SendReport(sent, parts.size, "the radio's outgoing queue stayed full, so part ${index + 1} was not sent")
                }
                sleep(waitMs)
                waited += waitMs
            }
        }
        when (val r = send(part)) {
            is SendResult.Failed -> return Ics213SendReport(sent, parts.size, "part ${index + 1} was refused: ${r.reason}")
            is SendResult.Queued -> sent++
        }
    }
    return Ics213SendReport(sent, parts.size, null)
}

/** The note the form shows after a send: the summary line, and which parts went out. */
fun ics213SendNote(report: Ics213SendReport, summary: String): String = when {
    report.sent == 0 -> "Nothing was sent: ${report.whyStopped ?: "the send could not start"}."
    report.complete -> "Sent $summary; all ${report.total} part${if (report.total == 1) "" else "s"} went out."
    else -> "Sent parts 1-${report.sent} of ${report.total} ($summary); part ${report.sent + 1} was not sent: ${report.whyStopped}."
}
