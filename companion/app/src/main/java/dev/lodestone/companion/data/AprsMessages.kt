// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import kotlin.math.abs

/**
 * One APRS message as the phone's list keeps it, with its APRS message number when one is known. The radio's stored
 * text has no number: the APRS parser strips `{id}` before the store, and MSGS does not carry it, so [number] is
 * empty for a message read back from the radio and the message is matched by peer and text alone. A caller that has
 * the number (a raw packet path, or a later link field) sets it, and two same-text messages with different numbers
 * stay distinct.
 */
data class AprsListMessage(
    val message: AprsMessage,
    val number: String = aprsMessageNumber(message.text).orEmpty(),
)

/**
 * The APRS message list's pure helpers: duplicate removal and the factory quick replies.
 *
 * Duplicate removal follows APRS-32's plain-message window: a second copy of the same message (a sender's retry,
 * another digipeater's copy) heard within [DEDUP_WINDOW_SECONDS] is the same one, so the phone drops it, while the
 * same text later is a new message. The identity is the peer, direction, message number and text, so a message
 * whose number is known stays distinct from a same-text message with another number.
 */
object AprsMessages {
    /** APRS-32: a message without a number heard again within this many seconds is the same one. */
    const val DEDUP_WINDOW_SECONDS = 30L

    private val factoryQuickReplies: List<String> = listOf(
        "73",
        "QSL, thanks",
        "On my way",
        "Call me",
        "Where are you?",
        "QRT for now",
        "Yes",
        "No",
        "Are you on the repeater?",
    )

    /** The quick replies the composer offers, in order, the same nine the radio ships in `assets/words/quick.txt`. */
    fun quickReplies(): List<String> = factoryQuickReplies.toList()

    /**
     * [messages] with repeats dropped, in the order given (newest first, as the radio reports them). A message is
     * a repeat when the same peer, direction, number and text was already kept within [windowSeconds]; the first
     * copy in the list is the one kept.
     */
    fun dedup(messages: List<AprsListMessage>, windowSeconds: Long = DEDUP_WINDOW_SECONDS): List<AprsListMessage> {
        val kept = HashMap<String, Long>()
        val out = ArrayList<AprsListMessage>(messages.size)
        for (m in messages) {
            val key = m.message.inbound.toString() + '\u0000' + m.message.peer + '\u0000' + m.number + '\u0000' + m.message.text
            val at = kept[key]
            if (at != null && abs(m.message.agoSeconds - at) < windowSeconds) continue
            kept[key] = m.message.agoSeconds
            out += m
        }
        return out
    }
}

/**
 * The APRS message number at the end of [text]: `{` plus 1 to 5 letters or digits, with no closing brace on the wire
 * (`Running late{AB12`), or a reply-ack `{MM}AA` / `{MM}` whose number is `MM`. Null when there is none, or the tag
 * is empty, over five characters, not letters or digits, or followed by anything but a reply-ack. The radio's stored
 * text has no number (the APRS parser strips it), so this is for a raw message.
 */
fun aprsMessageNumber(text: String): String? {
    val t = text.trimEnd()
    val open = t.lastIndexOf('{')
    if (open < 0) return null
    val tag = t.substring(open + 1)
    val close = tag.indexOf('}')
    val id = if (close >= 0) tag.substring(0, close) else tag
    val ack = if (close >= 0) tag.substring(close + 1) else ""
    val alnum = { s: String -> s.all { it.code in '0'.code..'9'.code || it.code in 'A'.code..'Z'.code || it.code in 'a'.code..'z'.code } }
    if (tag.isEmpty() || tag.length > 7 || id.isEmpty() || id.length > 5 || !alnum(id)) return null
    if (ack.isNotEmpty() && !alnum(ack)) return null
    return id
}
