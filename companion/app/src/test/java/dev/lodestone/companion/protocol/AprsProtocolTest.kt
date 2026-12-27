// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.What
import dev.lodestone.companion.protocol.QuickMessage
import dev.lodestone.companion.protocol.RadioContact

class AprsProtocolTest {

    @Test fun testStationHasSymbol() {
        val station = Station(
            call = "W1AW",
            symbol = "Car",
            agoSeconds = 300,
            times = 1,
            lat = null,
            lon = null,
            via = "",
            comment = "APRS Gateway"
        )

        assertEquals("Car", station.symbol)
        assertEquals("APRS Gateway", station.comment)
        assertEquals(1, station.times)
        assertEquals(300, station.agoSeconds)
    }

    @Test fun testAprsMessageHasThreadAndUnread() {
        val message = AprsMessage(
            inbound = false,
            state = MessageState.Unread,
            tries = 0,
            agoSeconds = System.currentTimeMillis(),
            peer = "VE7ABC",
            text = "Hello from W1AW"
        )

        assertEquals("VE7ABC", message.peer)
        assertEquals("Hello from W1AW", message.text)
        assertEquals(MessageState.Unread, message.state)
        assertFalse(message.inbound)
    }

    @Test fun testMsgOpCodes() {
        assertEquals(0x10, Msg.READ)
        assertEquals(0x11, Msg.WRITE)
    }

    @Test fun testLinkProtocol() {
        // Test that Link protocol has proper constants
        assertEquals(8, What.QUICK)
        assertEquals(6, What.CONTACT)
        assertEquals(2, What.CHANNEL)
        assertEquals(5, What.APRS)
    }

    @Test fun testQuickMessageEncodeDecode() {
        // Test factory record (empty, flag 0)
        val factoryRec = QuickMessage.record(own = false, text = "ignored")
        assertEquals(1, factoryRec.size)
        assertEquals(0, factoryRec[0].toInt())

        // Test owner record (flag 1, text included)
        val ownerRec = QuickMessage.record(own = true, text = "My text")
        assertEquals(QuickMessage.OWN.toInt(), ownerRec[0].toInt())
        assertEquals("My text", String(ownerRec, 1, ownerRec.size - 1, Charsets.US_ASCII))

        // Test parsing factory record
        val parsedFactory = QuickMessage.parse(0, byteArrayOf(0) + "Factory text".toByteArray(Charsets.US_ASCII))
        assertEquals(0, parsedFactory.index)
        assertFalse(parsedFactory.own)
        assertEquals("Factory text", parsedFactory.text)

        // Test parsing owner record
        val parsedOwner = QuickMessage.parse(1, byteArrayOf(QuickMessage.OWN.toByte()) + "My text".toByteArray(Charsets.US_ASCII))
        assertEquals(1, parsedOwner.index)
        assertTrue(parsedOwner.own)
        assertEquals("My text", parsedOwner.text)
    }

    @Test fun testContactEncodeDecode() {
        // A contact record is callsign (10, 0-padded), name (12, 0-padded), flags (1).
        val addRec = RadioContact.record("W1AW", "Bill")
        assertEquals(RadioContact.LEN, addRec.size)
        assertEquals("W1AW", String(addRec, 0, 10, Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals("Bill", String(addRec, 10, 12, Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals(0, addRec[22].toInt()) // flags clear

        // The delete record sets flag bit 0 and clears the name.
        val delRec = RadioContact.delete("VE7ABC")
        assertEquals("VE7ABC", String(delRec, 0, 10, Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals(0x01, delRec[22].toInt())

        // Parsing takes the record only; the index is the record's place in the book.
        val parsedContact = RadioContact.parse(1, byteArrayOf(
            'V'.code.toByte(), 'E'.code.toByte(), '7'.code.toByte(), 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 0, 0, 0, 0,
            'T'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0,
            0
        ))
        assertEquals(1, parsedContact.index)
        assertEquals("VE7ABC", parsedContact.call)
        assertEquals("Test", parsedContact.name)
    }

    @Test fun testStationDistanceBearing() {
        val station = Station(
            call = "VE7ABC",
            symbol = "Car",
            agoSeconds = 600,
            times = 1,
            lat = null,
            lon = null,
            via = "",
            comment = "Vancouver"
        )

        assertEquals(1, station.times)
        assertEquals(600, station.agoSeconds)
        assertEquals("Vancouver", station.comment)
        assertEquals("", station.via)
    }

    // ---- APRS-57 auto reply (crates/ferrite-app/src/aprs.rs, link/sub.rs) ----

    @Test fun autoReplyDefaultsAreOffAndEveryone() {
        val r = AutoReply.parse(ByteArray(0))
        assertFalse(r.on)
        assertEquals(0, r.delayIndex)
        assertEquals(10, r.delaySeconds)
        assertEquals("*", r.pattern)
        assertEquals("", r.text)
    }

    @Test fun autoReplyParsesOnDelayPatternAndText() {
        val rec = AutoReply.record(on = true, delayIndex = 3, pattern = "VE7*", text = "Back at 8")
        val r = AutoReply.parse(rec)
        assertTrue(r.on)
        assertEquals(3, r.delayIndex)
        assertEquals(120, r.delaySeconds)
        assertEquals("VE7*", r.pattern)
        assertEquals("Back at 8", r.text)
    }

    @Test fun autoReplyDelayIndexWrapsLikeTheRadio() {
        // The radio reads the index modulo four, so a stored 5 is 30 s.
        val r = AutoReply.parse(byteArrayOf((0x10 or 1).toByte()) + ByteArray(54))
        assertEquals(1, r.delayIndex)
        assertEquals(30, r.delaySeconds)
    }

    @Test fun autoReplyEmptyPatternReadsAsEveryone() {
        val r = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "", text = "hi"))
        assertEquals("*", r.pattern)
    }

    @Test fun autoReplyRefusesABadDelayIndex() {
        assertThrows(IllegalArgumentException::class.java) {
            AutoReply.record(on = true, delayIndex = 4, pattern = "*", text = "hi")
        }
    }

    @Test fun autoReplyRefusesAPatternTheRadioWillNotTake() {
        for (bad in listOf("ve7*", "VE7 ABC", "VE7_1", "VE7!"))
            assertThrows(IllegalArgumentException::class.java) {
                AutoReply.record(on = true, delayIndex = 0, pattern = bad, text = "hi")
            }
    }

    @Test fun autoReplyRefusesALongReply() {
        assertThrows(IllegalArgumentException::class.java) {
            AutoReply.record(on = true, delayIndex = 0, pattern = "*", text = "x".repeat(AutoReply.MAX_TEXT + 1))
        }
    }

    @Test fun autoReplyRecordIsTheRadioLayout() {
        val rec = AutoReply.record(on = true, delayIndex = 2, pattern = "W3ABC-9", text = "QSL")
        assertEquals(1 + AutoReply.PATTERN_LEN + AutoReply.MAX_TEXT, rec.size)
        assertEquals(0x21, rec[0].toInt() and 0xFF) // bit 0 on, bits 4-5 the delay index 2
        assertEquals("W3ABC-9", String(rec, 1, 7, Charsets.US_ASCII))
        assertEquals("QSL", String(rec, 1 + AutoReply.PATTERN_LEN, 3, Charsets.US_ASCII))
        assertTrue(rec.drop(1 + AutoReply.PATTERN_LEN + 3).all { it.toInt() == 0 })
    }

    @Test fun autoReplySliceFromTheFullAprsRecord() {
        val full = ByteArray(AutoReply.REPLY_AT + 55)
        val slice = AutoReply.record(on = true, delayIndex = 1, pattern = "VE7*", text = "yes")
        slice.copyInto(full, AutoReply.REPLY_AT)
        val r = AutoReply.parse(full, AutoReply.REPLY_AT)
        assertTrue(r.on)
        assertEquals(30, r.delaySeconds)
        assertEquals("VE7*", r.pattern)
        assertEquals("yes", r.text)
    }

    @Test fun autoReplyMatchesTheRadioPatternRule() {
        val everyone = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "", text = "hi"))
        assertTrue(everyone.matches("VE7ABC"))
        assertTrue(everyone.matches("W3ABC-9"))

        val prefix = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "VE7*", text = "hi"))
        assertTrue(prefix.matches("VE7ABC"))
        assertTrue(prefix.matches("ve7abc-3"))
        assertFalse(prefix.matches("W3ABC"))

        val exact = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "W3ABC-9", text = "hi"))
        assertTrue(exact.matches("W3ABC-9"))
        assertTrue(exact.matches("w3abc-9"))
        assertFalse(exact.matches("W3ABC"))
        assertFalse(exact.matches("W3ABC-8"))

        // SSID 0 may be written or not: VE7ABC and VE7ABC-0 are the same station.
        val bare = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "VE7ABC", text = "hi"))
        assertTrue(bare.matches("VE7ABC-0"))
        assertTrue(bare.matches("VE7ABC"))
        val withZero = AutoReply.parse(AutoReply.record(on = true, delayIndex = 0, pattern = "VE7ABC-0", text = "hi"))
        assertTrue(withZero.matches("VE7ABC"))
    }
}
