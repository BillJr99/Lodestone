// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test

class LogRecordTest {
    @Test fun testFixedRecordWithPosition() {
        val raw = page(80, 4, rec(seq = 7, ago = 3, flags = LOG_POS, lat = 515074000, lon = -1278000, name = "Tower", text = "hi"))
        val parsed = LogRecords.parseAnswer(raw)
        assertEquals(80L, parsed.top)
        assertEquals(4, parsed.kept)
        val row = parsed.records.single()
        assertEquals(7L, row.seq)
        assertEquals(3L, row.agoSeconds)
        assertEquals(515074000, row.lat)
        assertEquals(-1278000, row.lon)
        assertTrue(row.hasPosition)
        assertEquals("Tower", row.name)
        assertEquals("hi", row.text)
    }

    @Test fun testRecordWithoutPosition() {
        val parsed = LogRecords.parseAnswer(page(11, 1, rec(seq = 4, flags = LOG_UNREAD, name = "A", text = "B")))
        val row = parsed.records.single()
        assertNull(row.lat)
        assertNull(row.lon)
        assertFalse(row.hasPosition)
        assertTrue(row.unread)
        assertEquals("A", row.name)
        assertEquals("B", row.text)
    }

    @Test fun testSourceAndSlotNames() {
        val row = LogRecords.parseAnswer(page(11, 1, rec(seq = 4, source = 0, slot = 0))).records.single()
        assertEquals("APRS", row.sourceName)
        assertEquals("A", row.slotLetter)
        val pager = LogRecords.parseAnswer(page(11, 1, rec(seq = 4, source = 1, slot = 2))).records.single()
        assertEquals("Pager", pager.sourceName)
        assertEquals("C", pager.slotLetter)
        val gps = LogRecords.parseAnswer(page(11, 1, rec(seq = 4, source = 7, slot = 9))).records.single()
        assertEquals("GPS", gps.sourceName)
        assertEquals("-", gps.slotLetter)
    }

    @Test fun testShortRecordIsRefused() {
        val raw = Writer().u32(1).u16(1).u8(1).bytes(ByteArray(10)).toBytes()
        assertThrows(IllegalArgumentException::class.java) { LogRecords.parseAnswer(raw) }
    }

    @Test fun testNameAndTextAreLengthPrefixedAscii() {
        val body = rec(seq = 1, name = "Tower", text = "hello")
        assertEquals(5, body[LOG_FIXED].toInt())
        assertEquals("Tower", String(body.copyOfRange(LOG_FIXED + 1, LOG_FIXED + 6), Charsets.US_ASCII))
        val textAt = LOG_FIXED + 6
        assertEquals(5, body[textAt].toInt())
        assertEquals("hello", String(body.copyOfRange(textAt + 1, textAt + 6), Charsets.US_ASCII))
        val parsed = LogRecords.parseAnswer(page(2, 1, body))
        assertEquals("Tower", parsed.records.single().name)
        assertEquals("hello", parsed.records.single().text)
    }

    @Test fun testTopIsTheGlobalNextSequence() {
        val parsed = LogRecords.parseAnswer(page(500, 9, rec(seq = 40)))
        assertEquals(500L, parsed.top)
        assertEquals(40L, parsed.records.single().seq)
        assertTrue(parsed.top != parsed.records.single().seq)
    }

    @Test fun testPageCountsAndNextSequence() {
        val parsed = LogRecords.parseAnswer(page(90, 3, rec(seq = 50), rec(seq = 40)))
        assertEquals(2, parsed.records.size)
        assertEquals(40L, parsed.records.last().seq)
    }

    @Test fun testTruncatedRecordIsRefused() {
        val cut = rec(seq = 1, name = "abcdefghij", text = "z").let { it.copyOf(LOG_FIXED + 1 + 2) }
        val raw = Writer().u32(1).u16(1).u8(1).bytes(cut).toBytes()
        assertThrows(IllegalArgumentException::class.java) { LogRecords.parseAnswer(raw) }
    }

    @Test fun testFullPayloadHoldsFewerThanEight() {
        val one = rec(seq = 20, name = "N".repeat(40), text = "T".repeat(40))
        val fitting = page(30, 2, one, rec(seq = 19, name = "N".repeat(40), text = "T".repeat(40)))
        val tooMany = page(30, 3, one, one, one)
        assertTrue(fitting.size <= 240)
        assertTrue(tooMany.size > 240)
        val parsed = LogRecords.parseAnswer(fitting)
        assertEquals(2, parsed.records.size)
        assertTrue(parsed.records.size < 8)
    }

    private fun rec(
        seq: Long,
        ago: Long = 1,
        source: Int = 0,
        slot: Int = 0,
        flags: Int = 0,
        freq: Long = 14_652_000,
        id: Long = 1,
        x: Int = 0,
        y: Int = 0,
        lat: Int? = null,
        lon: Int? = null,
        name: String = "",
        text: String = "",
    ): ByteArray {
        val w = Writer().u32(seq).u32(ago).u8(source).u8(slot).u8(flags).u32(freq).u32(id).u16(x).u16(y)
        if (flags and LOG_POS != 0) {
            w.u32((lat ?: 0).toLong() and 0xFFFF_FFFFL)
            w.u32((lon ?: 0).toLong() and 0xFFFF_FFFFL)
        }
        return w.text(name).text(text).toBytes()
    }

    private fun page(top: Long, kept: Int, vararg records: ByteArray): ByteArray {
        val w = Writer().u32(top).u16(kept).u8(records.size)
        records.forEach { w.bytes(it) }
        return w.toBytes()
    }
}
