// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun crcMatchesTheStandardCheckValue() {
        assertEquals(0x29B1, Crc16.compute("123456789".toByteArray()))
        assertEquals(0xFFFF, Crc16.compute(ByteArray(0)))
    }

    @Test fun cobsKnownVectors() {
        assertArrayEquals(byteArrayOf(1, 1), Cobs.encode(byteArrayOf(0)))
        assertArrayEquals(byteArrayOf(1, 1, 1), Cobs.encode(byteArrayOf(0, 0)))
        assertArrayEquals(byteArrayOf(3, 0x11, 0x22, 2, 0x33), Cobs.encode(byteArrayOf(0x11, 0x22, 0, 0x33)))
        assertArrayEquals(byteArrayOf(5, 0x11, 0x22, 0x33, 0x44), Cobs.encode(byteArrayOf(0x11, 0x22, 0x33, 0x44)))
    }

    @Test fun cobsRoundTripsEveryLengthAcrossTheBlockBoundary() {
        for (n in listOf(0, 1, 2, 253, 254, 255, 256, 300, 508, 509)) {
            val src = ByteArray(n) { ((it * 7) % 251 + 1).toByte() }
            val withZeros = src.copyOf().also { if (n > 3) it[n / 2] = 0 }
            for (b in listOf(src, withZeros)) {
                val enc = Cobs.encode(b)
                assertFalse("no zero inside", enc.any { it.toInt() == 0 })
                assertArrayEquals("length $n", b, Cobs.decode(enc))
            }
        }
    }

    @Test fun cobsRejectsMalformedInput() {
        assertNull(Cobs.decode(byteArrayOf(0, 1)))
        assertNull(Cobs.decode(byteArrayOf(5, 1, 2)))
    }

    @Test fun frameRoundTripsAndChecksTheCrc() {
        val wire = LinkCodec.build(Msg.MSG_SEND, 7, byteArrayOf(0, 1, 2, 0, 0xFF.toByte()))
        assertEquals(0, wire.last().toInt())
        val f = LinkCodec.parse(wire.copyOf(wire.size - 1))!!
        assertEquals(Frame(Msg.MSG_SEND, 7, byteArrayOf(0, 1, 2, 0, 0xFF.toByte())), f)
        val bad = wire.copyOf(wire.size - 1).also { it[2] = (it[2] + 1).toByte() }
        assertNull(LinkCodec.parse(bad))
    }

    @Test fun payloadLimitIsEnforced() {
        LinkCodec.build(1, 0, ByteArray(LinkCodec.MAX_PAYLOAD))
        assertThrows(IllegalArgumentException::class.java) { LinkCodec.build(1, 0, ByteArray(LinkCodec.MAX_PAYLOAD + 1)) }
    }

    @Test fun assemblerSplitsStreamsAndCountsBadFrames() {
        val a = LinkCodec.build(Msg.INFO, 1)
        val b = LinkCodec.build(Msg.STATE, 2, byteArrayOf(9))
        val asm = FrameAssembler()
        val stream = a + byteArrayOf(0x12, 0x34, 0) + b
        val frames = asm.feed(stream.copyOf(5)) + asm.feed(stream.copyOfRange(5, stream.size))
        assertEquals(listOf(Msg.INFO, Msg.STATE), frames.map { it.type })
        assertEquals(1, asm.bad)
    }

    @Test fun answersCarryTheStatusByte() {
        val f = Frame(Msg.INFO or 0x80, 3, byteArrayOf(9, 'n'.code.toByte(), 'o'.code.toByte()))
        val a = Answer.of(f)!!
        assertEquals(Msg.INFO, a.type); assertEquals(Status.Invalid, a.status); assertFalse(a.ok); assertEquals("no", a.reason())
        assertNull(Answer.of(Frame(Msg.INFO, 3, byteArrayOf(0))))
    }

    @Test fun helloAnswerParses() {
        val d = Writer().u8(1).u8(240).u8(0).text("Lodestone 0.1.0").u8(0x41).u8(4).toBytes()
        val h = Hello.parse(d)
        assertEquals(1, h.protocol); assertFalse(h.authorised); assertEquals("Lodestone 0.1.0", h.version)
        assertEquals("tx", h.buildName); assertTrue(h.unofficial); assertTrue(h.transmits)
    }

    @Test fun stateRecordRoundTripsAndAppliesEvents() {
        val s = dev.lodestone.companion.transport.MockRadio.demoState()
        val rec = dev.lodestone.companion.transport.MockRadio.encodeState(s)
        assertEquals(RadioState.LEN, rec.size)
        val back = RadioState.parse(rec)
        assertEquals(s, back)
        assertEquals(146.52, back.slots[0].freqMhz, 1e-9)
        assertEquals("FM", back.slots[0].modeName); assertEquals("High", back.slots[0].powerName); assertEquals(12, back.slots[0].channelNumber)
        assertNull(back.slots[2].channelNumber); assertNull(back.slots[1].signalDbm)
        // an event that changes only slot B (bit 1 of the slot parts: mask 4)
        val newB = back.slots[1].copy(freq10Hz = 14_700_000, signalDbm = -60)
        val one = dev.lodestone.companion.transport.MockRadio.encodeState(back.copy(slots = listOf(back.slots[0], newB, back.slots[2])))
        val part = one.copyOfRange(16 + 29, 16 + 58)
        val applied = RadioState.applyEvent(back, byteArrayOf(4) + part)
        assertEquals(newB, applied.slots[1]); assertEquals(back.slots[0], applied.slots[0])
    }

    @Test fun slotEventsTolerateShortListsAndShortPayloads() {
        val demo = dev.lodestone.companion.transport.MockRadio.demoState()
        val full = dev.lodestone.companion.transport.MockRadio.encodeState(demo)
        // Normal list: slot bits apply in place.
        val newB = demo.slots[1].copy(freq10Hz = 14_700_000)
        val one = dev.lodestone.companion.transport.MockRadio.encodeState(demo.copy(slots = listOf(demo.slots[0], newB, demo.slots[2])))
        val partB = one.copyOfRange(16 + 29, 16 + 58)
        val applied = RadioState.applyEvent(demo, byteArrayOf(4) + partB)
        assertEquals(newB, applied.slots[1]); assertEquals(demo.slots[0], applied.slots[0])
        // Short list: slot C bytes are consumed and dropped; the known row stays.
        val short = demo.copy(slots = listOf(demo.slots[0]))
        val partC = full.copyOfRange(16 + 2 * 29, 16 + 3 * 29)
        val kept = RadioState.applyEvent(short, byteArrayOf(8) + partC)
        assertEquals(short.slots, kept.slots)
        // Slot A applies on the same short list while slot C still drops.
        val newA = demo.slots[0].copy(freq10Hz = 14_700_000)
        val oneA = dev.lodestone.companion.transport.MockRadio.encodeState(demo.copy(slots = listOf(newA, demo.slots[1], demo.slots[2])))
        val partA = oneA.copyOfRange(16, 16 + 29)
        val moved = RadioState.applyEvent(short, byteArrayOf((2 or 8).toByte()) + partA + partC)
        assertEquals(newA, moved.slots[0])
        assertEquals(1, moved.slots.size)
        // Truncated payload: a short record throws instead of half-applying.
        assertThrows(IllegalArgumentException::class.java) {
            RadioState.applyEvent(short, byteArrayOf(8) + partC.copyOfRange(0, 10))
        }
    }

    @Test fun noPositionIsNull() {
        val s = dev.lodestone.companion.transport.MockRadio.demoState().copy(latitude = null, longitude = null)
        val back = RadioState.parse(dev.lodestone.companion.transport.MockRadio.encodeState(s))
        assertNull(back.latitude)
    }

    @Test fun unknownProtocolValuesStayUnknown() {
        // Hello: a build code outside the four named ones has no name, not a blank or a wrong one.
        val h = Hello.parse(Writer().u8(1).u8(240).u8(1).text("mock").u8(4).u8(4).toBytes())
        assertEquals("unknown", h.buildName)

        // Info: when the radio sends no unique ID, uid stays null rather than an empty string.
        val info = Info.parse(Writer().text("mock").u16(10).u16(2).u8(1).u16(0).u8(0).text("N0CALL-7").toBytes())
        assertNull(info.uid)
        assertNull(info.remoteKeys)

        // SlotState: unknown mode and power become "?", an absent channel becomes null,
        // and a slot with no reading becomes a null signal.
        val odd = SlotState(0, 0xFFFF, 0xFFFF, 14_652_000, 99, 99, null, "")
        assertEquals("?", odd.modeName)
        assertEquals("?", odd.powerName)
        assertNull(odd.channelNumber)
        assertNull(odd.signalDbm)

        // The same sentinels through the wire: no position and no signal survive as unknown.
        val demo = dev.lodestone.companion.transport.MockRadio.demoState()
        val wired = demo.copy(latitude = null, longitude = null, gps = 9, slots = listOf(odd, demo.slots[1], demo.slots[2]))
        val back = RadioState.parse(dev.lodestone.companion.transport.MockRadio.encodeState(wired))
        assertNull(back.latitude)
        assertNull(back.longitude)
        // gps has no unknown state: any nonzero value, even out of range, reads as "fix".
        assertEquals("fix", back.gpsName)
        assertNull(back.slots[0].signalDbm)
        assertNull(back.slots[0].channelNumber)
        assertEquals("?", back.slots[0].modeName)
        assertEquals("FM", back.slots[2].modeName)
    }

    @Test fun messagesPageParses() {
        val w = Writer().u16(2)
        dev.lodestone.companion.transport.MockRadio.writeMessage(w, AprsMessage(true, MessageState.Unread, 0, 90, "W3ABC-9", "hello"))
        dev.lodestone.companion.transport.MockRadio.writeMessage(w, AprsMessage(false, MessageState.Retrying, 2, 5, "K3DEF", "hi"))
        val p = MessagesPage.parse(w.toBytes())
        assertEquals(2, p.total); assertEquals(2, p.messages.size)
        assertTrue(p.messages[0].inbound); assertEquals(MessageState.Retrying, p.messages[1].state); assertEquals(2, p.messages[1].tries)
    }

    @Test fun shortRecordsThrow() {
        assertThrows(IllegalArgumentException::class.java) { RadioState.parse(ByteArray(10)) }
    }

    @Test fun requestPayloads() {
        assertArrayEquals(byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()), Requests.msgSend("abc", "hi"))
        // LINK-49 stops one of ours with the same two fields as MSG_SEND.
        assertArrayEquals(byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()), Requests.msgStop("abc", "hi"))
        assertEquals(0x55, Msg.MSG_STOP)
        assertArrayEquals(byteArrayOf(0, 0xC2.toByte(), 1, 0), Requests.baud(115_200).copyOf(4).also { assertEquals(0, it[3].toInt()) }.let { byteArrayOf(0, it[1], it[2], 0) })
        assertEquals(9 + 19, Requests.hello().size)
        assertEquals(20, Requests.speedUnlock(ByteArray(15)).size)
        assertArrayEquals(byteArrayOf(0x3F, 0x3F, 0x3F, 0x3F, 2), Requests.speedUnlock(ByteArray(15)).copyOf(5))
        assertArrayEquals(byteArrayOf(2), Requests.subscribe(2)); assertArrayEquals(byteArrayOf(18, 0, 1), Requests.subscribe(18, renew = true))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 8), Requests.logRead(0xFFFF_FFFF, 8))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1), Requests.logRead(0, 1))
        assertEquals(0x40, Msg.LOG_READ)
    }

    @Test fun formatting() {
        assertEquals("146.52000", Format.frequency(14_652_000))
        assertEquals("446.00625", Format.frequency(44_600_625))
        assertEquals(9 to 0, Format.sMeter(-73)); assertEquals(9 to 20, Format.sMeter(-53)); assertEquals(0 to 0, Format.sMeter(-127)); assertEquals(5 to 0, Format.sMeter(-97))
        assertEquals("no signal", Format.sMeterText(null)); assertEquals("S9+20 dB", Format.sMeterText(-53)); assertEquals("S9", Format.sMeterText(-73))
        assertEquals("45s ago", Format.ago(45)); assertEquals("2 min ago", Format.ago(150)); assertEquals("3 h ago", Format.ago(3 * 3600L)); assertEquals("2 d ago", Format.ago(2 * 86_400L))
    }

    @Test fun rad950CalibrationAndTelemetryRecordsParse() {
        val statusBytes = Writer().u16(-240).u16(2000).u8(5).u8(2).u16(4).u32(7).u8(1).u8(12).toBytes()
        val st = Rad950CalStatus.parse(statusBytes)
        assertEquals(-240, st.offsetMs); assertEquals(2000, st.maxOffsetMs)
        assertTrue(st.calibrated); assertFalse(st.epochReferenced); assertTrue(st.hasUtc)
        assertEquals(2, st.lockQuality); assertEquals(4, st.lastPhaseErrMs); assertEquals(7L, st.totalAttempts); assertEquals(1, st.ringLen)

        val pageBytes = Writer().u32(7).u8(1).u8(1)
            .u32(1700000010L).u32(1700000009L).u16(240).u16(-3).u16(-12).u8(-11).u8(2).u8(1).u8(1).u8(1).u8(1).toBytes()
        val page = Rad950TelemetryPage.parse(pageBytes)
        assertEquals(7L, page.totalAttempts); assertEquals(1, page.ringLen)
        val e = page.entries.single()
        assertEquals(240, e.offsetMs); assertEquals(-3, e.phaseErrMs); assertEquals(-12, e.decodeDtMs); assertEquals(-11, e.bestSnrDb)
        assertTrue(e.calibrated)
    }
}
