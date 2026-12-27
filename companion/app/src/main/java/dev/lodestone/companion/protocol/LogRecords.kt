// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * One event-log record from LOG_READ. Latitude and longitude are degrees times 1e7 when the
 * position flag is set. The report never prints the id, x, y, or the position.
 */
data class LogRecord(
    val seq: Long,
    val agoSeconds: Long,
    val source: Int,
    val slot: Int,
    val flags: Int,
    val frequency10Hz: Long,
    val id: Long,
    val x: Int,
    val y: Int,
    val lat: Int?,
    val lon: Int?,
    val name: String,
    val text: String,
) {
    val unread get() = flags and LOG_UNREAD != 0
    val hasPosition get() = flags and LOG_POS != 0
    /** The source byte as the radio's log names it (`Src::ALL` order, crates/ferrite-app/src/data.rs). */
    val sourceName: String get() = SOURCE_NAMES.getOrElse(source) { "Source $source" }
    /** The slot byte as A, B or C, or - when the record has none. */
    val slotLetter: String get() = if (slot in 0..2) "ABC"[slot].toString() else "-"
}

/** The log's source bytes in `Src::ALL` order: APRS, Pager, SAME, DSC, AIS, DTMF, Selcall, GPS. */
internal val SOURCE_NAMES = listOf("APRS", "Pager", "SAME", "DSC", "AIS", "DTMF", "Selcall", "GPS")

/** One LOG_READ answer after the status byte. [top] is the radio's next sequence, not a paging token. */
data class LogPage(val top: Long, val kept: Int, val records: List<LogRecord>)

const val LOG_UNREAD = 1
const val LOG_POS = 2
const val LOG_FIXED = 23

object LogRecords {
    /**
     * Parses a LOG_READ answer body (after the status byte). A short page or a record whose fixed
     * part, position, name, or text runs past the buffer is refused.
     */
    fun parseAnswer(d: ByteArray): LogPage {
        if (d.size < 7) throw IllegalArgumentException("short page")
        val r = Reader(d)
        val top = r.u32()
        val kept = r.u16()
        val count = r.u8()
        val records = ArrayList<LogRecord>(count)
        for (i in 0 until count) records.add(readRecord(r))
        return LogPage(top, kept, records)
    }

    private fun readRecord(r: Reader): LogRecord {
        if (r.left < LOG_FIXED) throw IllegalArgumentException("short record")
        val seq = r.u32()
        val ago = r.u32()
        val source = r.u8()
        val slot = r.u8()
        val flags = r.u8()
        val freq = r.u32()
        val id = r.u32()
        val x = r.u16()
        val y = r.u16()
        val lat: Int?
        val lon: Int?
        if (flags and LOG_POS != 0) {
            if (r.left < 8) throw IllegalArgumentException("truncated record")
            lat = r.i32()
            lon = r.i32()
        } else {
            lat = null
            lon = null
        }
        if (r.left < 1) throw IllegalArgumentException("truncated record")
        val nameLen = r.u8()
        if (r.left < nameLen) throw IllegalArgumentException("truncated record")
        val name = String(r.bytes(nameLen), Charsets.US_ASCII)
        if (r.left < 1) throw IllegalArgumentException("truncated record")
        val textLen = r.u8()
        if (r.left < textLen) throw IllegalArgumentException("truncated record")
        val text = String(r.bytes(textLen), Charsets.US_ASCII)
        return LogRecord(seq, ago, source, slot, flags, freq, id, x, y, lat, lon, name, text)
    }
}
