// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * READ_MANY's answer (LINK-41): the next index to ask from (u16), then each record held as index (u16),
 * length (u8) and the record.
 */
fun readManyPage(d: ByteArray): Pair<Int, List<Pair<Int, ByteArray>>> {
    val r = Reader(d)
    val next = r.u16()
    val out = ArrayList<Pair<Int, ByteArray>>()
    while (r.left >= 3) {
        val index = r.u16()
        val length = r.u8()
        out.add(index to r.bytes(length))
    }
    return next to out
}

/**
 * A quick message (TEXT-7, LINK-54): one of the radio's [COUNT] canned texts. [own] is false for the factory text
 * the radio started with and true once the owner saved their own text.
 */
data class QuickMessage(val index: Int, val own: Boolean, val text: String) {
    companion object {
        /** The radio holds nine (the firmware's `words::QUICK`). */
        const val COUNT = 9

        /** Record flag bit 0 (LINK-54): the owner's own text; clear restores the factory text. */
        const val OWN = 1

        /** A message holds at most 67 characters, the radio's limit (TEXT-7). */
        const val MAX_TEXT = 67

        /** LINK-54's record: the flags, then the text the radio uses. */
        fun parse(index: Int, rec: ByteArray): QuickMessage {
            require(rec.isNotEmpty()) { "a quick message record has at least its flags" }
            val flags = rec[0].toInt() and 0xFF
            return QuickMessage(index, flags and OWN != 0, String(rec, 1, rec.size - 1, Charsets.US_ASCII))
        }

        /**
         * A record to write: the owner's text ([own] set), or the factory text back ([own] clear, the text ignored).
         * The radio refuses more than [MAX_TEXT] characters and anything but APRS printable text.
         */
        fun record(own: Boolean, text: String): ByteArray {
            val t = if (own) text else ""
            require(t.length <= MAX_TEXT) { "a quick message holds at most $MAX_TEXT characters" }
            require(t.all { it.code in 0x20..0x7E && it != '|' && it != '~' && it != '{' }) {
                "a quick message is printable text without | ~ {"
            }
            return byteArrayOf((if (own) OWN else 0).toByte()) + t.toByteArray(Charsets.US_ASCII)
        }

        fun parsePage(d: ByteArray): Pair<Int, List<QuickMessage>> {
            val (next, records) = readManyPage(d)
            return next to records.map { (i, rec) -> parse(i, rec) }
        }
    }
}

/**
 * A saved station in the radio's contact book (APRS-42, LINK-55): the callsign it is keyed by and its name. The
 * radio keeps the book in callsign order, so [index] follows that order and a write addresses a record by index.
 */
data class RadioContact(val index: Int, val call: String, val name: String) {
    companion object {
        /** The record: callsign (10, 0-padded), name (12, 0-padded), flags (1). */
        const val LEN = 23

        /** The write index that adds a contact (the firmware's `ADD`). */
        const val ADD = 0xFFFF

        /** Record flag bit 0 (APRS-42): the record deletes the contact with that callsign. */
        const val DELETE = 1

        fun parse(index: Int, rec: ByteArray): RadioContact {
            require(rec.size == LEN) { "a contact record is $LEN bytes" }
            return RadioContact(index, field(rec, 0, 10), field(rec, 10, 12))
        }

        /** A record to add a contact or rename one (the callsign is the key, the index is ignored on write). */
        fun record(call: String, name: String): ByteArray = record(call, name, 0)

        /** The record that deletes [call] from the book. */
        fun delete(call: String): ByteArray = record(call, "", DELETE)

        private fun record(call: String, name: String, flags: Int): ByteArray {
            val c = call.uppercase()
            require(c.length in 3..9 && c.all { it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
                "a callsign is 3 to 9 capitals, digits and -"
            }
            require(name.length <= 12) { "a contact name holds at most 12 characters" }
            val r = ByteArray(LEN)
            c.toByteArray(Charsets.US_ASCII).copyInto(r, 0)
            name.toByteArray(Charsets.US_ASCII).copyInto(r, 10)
            r[22] = flags.toByte()
            return r
        }

        /** Fixed-width text: up to the first 0, as the radio pads it. */
        private fun field(b: ByteArray, at: Int, width: Int): String {
            val end = (at until at + width).firstOrNull { b[it].toInt() == 0 } ?: (at + width)
            return String(b, at, end - at, Charsets.US_ASCII)
        }

        fun parsePage(d: ByteArray): Pair<Int, List<RadioContact>> {
            val (next, records) = readManyPage(d)
            return next to records.map { (i, rec) -> parse(i, rec) }
        }
    }
}

/**
 * The radio's auto reply settings (APRS-57, `MENU 0 5 9 9`): a message to us gets one reply, after a delay, from
 * the stations a pattern takes. The record is one byte (bit 0 on, bits 4-5 the delay index) then the pattern
 * (9, zero-padded) and the reply (45, zero-padded), as `crates/ferrite-app/src/link/sub.rs` keeps it.
 */
data class AutoReply(
    val on: Boolean = false,
    val delayIndex: Int = 0,
    val pattern: String = "*",
    val text: String = "",
) {
    companion object {
        /** The reply's room (Kenwood's 45). */
        const val MAX_TEXT = 45

        /** The pattern's room: a callsign-SSID. */
        const val PATTERN_LEN = 9

        /** The delays the radio offers, in seconds, indexed by bits 4-5. */
        val DELAY_SECONDS = intArrayOf(10, 30, 60, 120)

        /**
         * Where auto reply starts in a whole APRS record (`APRS_REPLY_AT`): the settings before it. Kept with the
         * record's other offsets so a slice of a full READ parses the same.
         */
        const val REPLY_AT = 8 + 16 + 1 + 4 + 40 + 3

        /** The record's length: the flag byte, the pattern and the reply. */
        const val LEN = 1 + PATTERN_LEN + MAX_TEXT

        /** Parses [rec] (or a whole APRS record from [at]); a short record keeps the radio's defaults. */
        fun parse(rec: ByteArray, at: Int = 0): AutoReply {
            if (rec.size < at + LEN) return AutoReply()
            val flags = rec[at].toInt() and 0xFF
            return AutoReply(
                on = flags and 1 != 0,
                // The radio reads the index modulo four, so a stored 4 is 10 s.
                delayIndex = (flags shr 4) and 3,
                pattern = field(rec, at + 1, PATTERN_LEN).ifEmpty { "*" },
                text = field(rec, at + 1 + PATTERN_LEN, MAX_TEXT),
            )
        }

        /** The record to write. The radio refuses a bad delay, pattern or over-long reply. */
        fun record(on: Boolean, delayIndex: Int, pattern: String, text: String): ByteArray {
            require(delayIndex in DELAY_SECONDS.indices) { "auto reply delay is 0 to 3" }
            // The radio stores the pattern as typed, and only accepts capitals: lowercase is refused, not folded.
            val p = pattern
            require(p.isEmpty() || p.length <= PATTERN_LEN) { "auto reply to holds at most $PATTERN_LEN characters" }
            require(p.all { it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '*' }) {
                "auto reply to is capitals, digits, - and *"
            }
            require(text.length <= MAX_TEXT) { "the auto reply holds at most $MAX_TEXT characters" }
            require(text.all { it.code in 0x20..0x7E }) { "the auto reply is printable text" }
            val flags = (if (on) 1 else 0) or (delayIndex shl 4)
            val r = ByteArray(LEN)
            r[0] = flags.toByte()
            p.toByteArray(Charsets.US_ASCII).copyInto(r, 1)
            text.toByteArray(Charsets.US_ASCII).copyInto(r, 1 + PATTERN_LEN)
            return r
        }

        /** The delay in seconds for [delayIndex], as the radio reads it. */
        fun delaySeconds(delayIndex: Int): Int = DELAY_SECONDS[delayIndex.mod(DELAY_SECONDS.size)]

        /**
         * APRS-57.1: whether [call] is one the pattern takes. `*` (or empty) is everyone; text then `*` matches
         * every callsign starting so; otherwise it is one callsign, whose SSID 0 may be written or not.
         */
        fun matches(pattern: String, call: String): Boolean {
            val p = pattern.ifEmpty { "*" }
            val star = p.indexOf('*')
            if (star >= 0) {
                val head = p.substring(0, star)
                return call.length >= head.length && call.substring(0, head.length).equals(head, ignoreCase = true)
            }
            // A whole callsign only, SSID 0 written or not: VE7ABC and VE7ABC-0
            // are the same station, and nothing else matches.
            val bare = { c: String -> if (c.endsWith("-0")) c.dropLast(2) else c }
            return bare(call).equals(bare(p), ignoreCase = true)
        }

        private fun field(b: ByteArray, at: Int, width: Int): String {
            val end = (at until at + width).firstOrNull { b[it].toInt() == 0 } ?: (at + width)
            return String(b, at, end - at, Charsets.US_ASCII)
        }
    }

    val delaySeconds: Int get() = delaySeconds(delayIndex)

    /** APRS-57.1: whether [call] is one this pattern takes. */
    fun matches(call: String): Boolean = matches(pattern, call)
}
