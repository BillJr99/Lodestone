// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * A snapshot of the settings and channel records, taken before a firmware update so the same bytes can be
 * compared and restored after it. The three single records come from `Msg.READ`/`Msg.WRITE` (`what` 1
 * SETTINGS, 5 APRS and 14 RADIO, index 0); the channels come from `READ_MANY`/`WRITE_MANY` (`what` 2).
 * Raw bytes in, a diff out: this file does no radio I/O. The radio's unique ID goes with them, so a snapshot is not put
 * on another radio.
 */
data class SettingsSnapshot(
    val settings: ByteArray,
    val aprs: ByteArray,
    val radio: ByteArray,
    /** The channel records the radio held, by channel number: the raw 41-byte records. */
    val channels: Map<Int, ByteArray>,
    /** The unique ID of the radio it is of ([Info.uid]); null when the radio gave none or an older app saved it. */
    val uid: String? = null,
) {
    /** The callsign the saved settings hold, to name the radio by; empty when none is set. */
    val callsign: String get() = settings.copyOf(GeneralSettings.CALL_LEN).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII)

    /** The three single records plus one per channel. */
    val recordCount: Int get() = 3 + channels.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SettingsSnapshot) return false
        return settings.contentEquals(other.settings) && aprs.contentEquals(other.aprs) &&
            radio.contentEquals(other.radio) && uid == other.uid && channels.keys == other.channels.keys &&
            channels.all { (k, v) -> v.contentEquals(other.channels.getValue(k)) }
    }

    override fun hashCode(): Int {
        var h = settings.contentHashCode()
        h = 31 * h + aprs.contentHashCode()
        h = 31 * h + radio.contentHashCode()
        h = 31 * h + uid.hashCode()
        for (k in channels.keys.sorted()) h = 31 * h + (k to channels.getValue(k).contentHashCode()).hashCode()
        return h
    }

    companion object {
        /** The format with the radio's unique ID after the magic. */
        private const val MAGIC = "LSS2"
        /** The first format, which did not say which radio it is of. */
        private const val MAGIC_1 = "LSS1"

        /** Serializes a snapshot to bytes so it survives app process restarts during a firmware update. */
        fun encode(snap: SettingsSnapshot): ByteArray {
            val w = Writer().bytes(MAGIC.toByteArray(Charsets.US_ASCII)).text(snap.uid ?: "")
            for (rec in listOf(snap.settings, snap.aprs, snap.radio)) {
                w.u16(rec.size).bytes(rec)
            }
            w.u16(snap.channels.size)
            for (k in snap.channels.keys.sorted()) {
                val rec = snap.channels.getValue(k)
                w.u16(k).u8(rec.size).bytes(rec)
            }
            return w.toBytes()
        }

        /** Restores a snapshot from [bytes], or returns null if malformed, truncated or empty. */
        fun decode(bytes: ByteArray): SettingsSnapshot? = runCatching {
            if (bytes.size < MAGIC.length) return null
            val r = Reader(bytes)
            val uid = when (r.bytes(MAGIC.length).toString(Charsets.US_ASCII)) {
                MAGIC -> r.text().ifEmpty { null }
                MAGIC_1 -> null
                else -> return null
            }
            val settings = r.bytes(r.u16())
            val aprs = r.bytes(r.u16())
            val radio = r.bytes(r.u16())
            if (settings.isEmpty() || aprs.isEmpty() || radio.isEmpty()) return null
            val count = r.u16()
            val channels = LinkedHashMap<Int, ByteArray>(count)
            repeat(count) {
                val num = r.u16()
                val len = r.u8()
                val rec = r.bytes(len)
                if (rec.size != ChannelRecord.LEN) return null
                channels[num] = rec
            }
            if (r.left != 0) return null
            SettingsSnapshot(settings, aprs, radio, channels, uid)
        }.getOrNull()
    }
}

/** What changed between two snapshots: which single records, and which channel numbers. */
data class SnapshotDiff(
    val settingsChanged: Boolean,
    val aprsChanged: Boolean,
    val radioChanged: Boolean,
    /** In the later snapshot, not in the earlier one. */
    val added: List<Int>,
    /** In the earlier snapshot, gone from the later one. */
    val removed: List<Int>,
    /** In both, with different bytes. */
    val changed: List<Int>,
) {
    val isClean: Boolean get() =
        !settingsChanged && !aprsChanged && !radioChanged && added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

/**
 * Compares two snapshots record by record: the settings both have. The live position in the radio record and settings
 * that only a newer firmware has are not changes.
 */
fun diffSnapshots(before: SettingsSnapshot, after: SettingsSnapshot): SnapshotDiff {
    val added = (after.channels.keys - before.channels.keys).sorted()
    val removed = (before.channels.keys - after.channels.keys).sorted()
    val changed = before.channels.keys.intersect(after.channels.keys)
        .filter { !before.channels.getValue(it).contentEquals(after.channels.getValue(it)) }.sorted()
    return SnapshotDiff(
        settingsChanged = !SettingsKeep.sameSettings(SettingsRecords.WHAT_SETTINGS, before.settings, after.settings),
        aprsChanged = !SettingsKeep.sameSettings(SettingsRecords.WHAT_APRS, before.aprs, after.aprs),
        radioChanged = !SettingsKeep.sameSettings(SettingsRecords.WHAT_RADIO, before.radio, after.radio),
        added = added,
        removed = removed,
        changed = changed,
    )
}

/** The `READ`/`WRITE` wire shapes for the single settings records (firmware `crates/ferrite-app/src/link.rs`). */
object SettingsRecords {
    /** `what::SETTINGS`: the radio-wide settings, one record at index 0. */
    const val WHAT_SETTINGS = 1
    /** `what::APRS`: the APRS settings, one record at index 0. */
    const val WHAT_APRS = 5
    /** `what::RADIO`: the radio's own state the settings record does not hold, index 0. */
    const val WHAT_RADIO = 14

    /** A `READ` request: what (u8), index (u16), offset (u16), length (u8, at most one frame). */
    fun readRequest(what: Int, index: Int, offset: Int, length: Int): ByteArray {
        require(length in 1..255) { "read length out of range" }
        return Writer().u8(what).u16(index).u16(offset).u8(length).toBytes()
    }

    /** A `WRITE` part: what (u8), index (u16), offset (u16), total (u16), then the bytes from the offset. */
    fun writeRequest(what: Int, index: Int, offset: Int, total: Int, chunk: ByteArray): ByteArray {
        require(offset + chunk.size <= total) { "write part runs past the record" }
        return Writer().u8(what).u16(index).u16(offset).u16(total).bytes(chunk).toBytes()
    }

    /** A `READ` answer: the record's total length (u16), then the bytes from the asked offset. */
    fun parseReadAnswer(data: ByteArray): Pair<Int, ByteArray> {
        val r = Reader(data)
        val total = r.u16()
        return total to r.bytes(r.left)
    }

    /**
     * The (offset, length) parts that read a whole record of [total] bytes: each length fits the answer
     * (`Msg.READ` caps it below one frame), so the radio answers every part.
     */
    fun readPlan(total: Int, maxLen: Int): List<Pair<Int, Int>> {
        require(total >= 0 && maxLen in 1..255) { "read plan out of range" }
        val parts = ArrayList<Pair<Int, Int>>()
        var off = 0
        while (off < total) {
            val len = minOf(maxLen, total - off)
            parts += off to len
            off += len
        }
        return parts
    }

    /**
     * The (offset, length) parts that write a whole record of [total] bytes: every part, header and bytes,
     * fits one `Msg.WRITE` frame (`LinkCodec.MAX_PAYLOAD`).
     */
    fun writePlan(total: Int, maxFrame: Int = LinkCodec.MAX_PAYLOAD): List<Pair<Int, Int>> {
        // a frame holds the 7-byte WRITE header: at or under it a part is empty or negative and the plan would
        // never advance, so the plan is refused instead
        require(total >= 0 && maxFrame > 7) { "write plan out of range" }
        val parts = ArrayList<Pair<Int, Int>>()
        var off = 0
        while (off < total) {
            val len = minOf(maxFrame - 7, total - off)
            parts += off to len
            off += len
        }
        return parts
    }

    /** A `READ_MANY` answer kept raw: the next index to ask from, then each record by its index. */
    fun parseChannelManyRaw(d: ByteArray): Pair<Int, Map<Int, ByteArray>> {
        val r = Reader(d)
        val next = r.u16()
        val out = LinkedHashMap<Int, ByteArray>()
        while (r.left >= 3) {
            val i = r.u16()
            val n = r.u8()
            out[i] = r.bytes(n)
        }
        return next to out
    }
}
