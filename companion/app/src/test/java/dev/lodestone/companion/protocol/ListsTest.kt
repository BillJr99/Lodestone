// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.test.runTest

/** LINK-54's quick messages and LINK-55's contacts: the records the app reads and writes. */
class ListsTest {

    @Test fun quickMessageRecordCarriesTheOwnFlagAndText() {
        val rec = QuickMessage.record(own = true, text = "On my way")
        assertEquals(QuickMessage.OWN, rec[0].toInt())
        assertEquals("On my way", String(rec, 1, rec.size - 1, Charsets.US_ASCII))
    }

    @Test fun quickMessageFactoryRecordIgnoresTheText() {
        // Flag clear restores the radio's own text, so the text is not sent at all.
        val rec = QuickMessage.record(own = false, text = "ignored")
        assertEquals(1, rec.size)
        assertEquals(0, rec[0].toInt())
    }

    @Test fun quickMessageParsesFactoryAndOwn() {
        val factory = QuickMessage.parse(3, byteArrayOf(0) + "Need a relay".toByteArray(Charsets.US_ASCII))
        assertEquals(3, factory.index)
        assertFalse(factory.own)
        assertEquals("Need a relay", factory.text)

        val own = QuickMessage.parse(5, byteArrayOf(QuickMessage.OWN.toByte()) + "73 de W1AW".toByteArray(Charsets.US_ASCII))
        assertEquals(5, own.index)
        assertTrue(own.own)
        assertEquals("73 de W1AW", own.text)
    }

    @Test fun quickMessageRefusesMoreThanSixtySeven() {
        assertThrows(IllegalArgumentException::class.java) {
            QuickMessage.record(own = true, text = "x".repeat(68))
        }
    }

    @Test fun quickMessageRefusesTheBarTheRadioWillNotSend() {
        assertThrows(IllegalArgumentException::class.java) {
            QuickMessage.record(own = true, text = "Has|pipe")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuickMessage.record(own = true, text = "Has~tilde")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuickMessage.record(own = true, text = "Has{brace")
        }
    }

    @Test fun quickMessagePageReadsEachIndex() {
        // A page entry is index (u16), length (u8), then the record: flags, then the text.
        fun rec(index: Int, text: String): ByteArray =
            byteArrayOf(index.toByte(), 0.toByte(), (text.length + 1).toByte(), 0.toByte()) + text.toByteArray(Charsets.US_ASCII)
        val page = QuickMessage.parsePage(
            byteArrayOf(9.toByte(), 0.toByte()) + // next = 9 (end, little-endian)
                rec(0, "Factory text") + rec(1, "Another factory") + rec(2, "Third text"),
        )
        assertEquals(9, page.first)
        assertEquals(3, page.second.size)
        assertEquals(0, page.second[0].index)
        assertEquals("Factory text", page.second[0].text)
        assertEquals(2, page.second[2].index)
    }

    @Test fun contactRecordIsTheRadioFormat() {
        val rec = RadioContact.record("W1AW", "Bill")
        assertEquals(RadioContact.LEN, rec.size)
        assertEquals("W1AW", String(rec, 0, 10, Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals("Bill", String(rec, 10, 12, Charsets.US_ASCII).trimEnd('\u0000'))
        assertEquals(0, rec[22].toInt()) // no delete flag
    }

    @Test fun contactParseExtractsCallNameAndFlags() {
        val rec = RadioContact.parse(42, byteArrayOf(
            'W'.code.toByte(), '1'.code.toByte(), 'A'.code.toByte(), 'W'.code.toByte(),
            0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(),
            'B'.code.toByte(), 'i'.code.toByte(), 'l'.code.toByte(), 'l'.code.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte(),
            0.toByte() // no delete flag
        ))
        assertEquals(42, rec.index)
        assertEquals("W1AW", rec.call)
        assertEquals("Bill", rec.name)
    }

    @Test fun contactParseReadsTheDeleteFlag() {
        // The delete record keeps the callsign and sets flag bit 0; the name is empty.
        val rec = RadioContact.parse(99, RadioContact.delete("K3DEF"))
        assertEquals(99, rec.index)
        assertEquals("K3DEF", rec.call)
        assertEquals("", rec.name)
    }

    @Test fun contactPageReadsMultipleRecords() {
        fun entry(index: Int, call: String, name: String): ByteArray {
            val rec = RadioContact.record(call, name)
            return byteArrayOf(index.toByte(), (index shr 8).toByte(), rec.size.toByte()) + rec
        }
        val page = RadioContact.parsePage(
            byteArrayOf(0.toByte(), 0.toByte()) + // next = 0 (end, little-endian)
                entry(0, "W1AW", "Bill") + entry(1, "K3DEF", "Kevin"),
        )
        assertEquals(0, page.first)
        assertEquals(2, page.second.size)
        assertEquals("W1AW", page.second[0].call)
        assertEquals("K3DEF", page.second[1].call)
        assertEquals(0, page.second[0].index)
        assertEquals(1, page.second[1].index)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun radioSessionQuickMessageRoundTrip() = runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        session.refreshQuick()
        val initial = session.quick.value
        assertEquals(9, initial.size)

        // Save a custom quick message
        radio.requests.clear()
        val result = session.saveQuickMessage(0, "Test quick message")
        assertNull(result) // success
        assertEquals(listOf(Msg.WRITE_MANY, Msg.READ_MANY), radio.requests)
        val afterSave = session.quick.value
        assertEquals(9, afterSave.size)
        assertTrue(afterSave[0].own)
        assertEquals("Test quick message", afterSave[0].text)

        // Reset to factory
        val resetResult = session.saveQuickMessage(0, null)
        assertNull(resetResult) // success
        session.refreshQuick()
        val afterReset = session.quick.value
        assertFalse(afterReset[0].own)
        assertNotEquals("Test quick message", afterReset[0].text)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun radioSessionContactRoundTrip() = runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        session.refreshRadioContacts()
        val initial = session.radioContacts.value
        assertTrue(initial.isEmpty())

        // One refresh reads the contact page and the empty page that ends the list.
        radio.requests.clear()
        val addResult = session.saveRadioContact("W1AW", "Bill")
        assertNull(addResult) // success
        assertEquals(listOf(Msg.WRITE_MANY, Msg.READ_MANY, Msg.READ_MANY), radio.requests)
        val afterAdd = session.radioContacts.value
        assertEquals(1, afterAdd.size)
        assertEquals("W1AW", afterAdd[0].call)
        assertEquals("Bill", afterAdd[0].name)

        // Add another contact
        session.saveRadioContact("K3DEF", "Kevin")
        session.refreshRadioContacts()
        val afterAdd2 = session.radioContacts.value
        assertEquals(2, afterAdd2.size)
        assertEquals("K3DEF", afterAdd2[1].call)

        // Delete a contact
        radio.requests.clear()
        val deleteResult = session.deleteRadioContact(afterAdd2[0])
        assertNull(deleteResult) // success
        assertEquals(listOf(Msg.WRITE_MANY, Msg.READ_MANY, Msg.READ_MANY), radio.requests)
        val afterDelete = session.radioContacts.value
        assertEquals(1, afterDelete.size)
        assertEquals("K3DEF", afterDelete[0].call)
    }

    // ---- APRS-57 auto reply over the session (LINK-43 record) ----

    @Test fun mockAprsWriteReturnsOnlyStatus() {
        val request = Requests.writeRecord(What.APRS, 0, Requests.aprsRecordDefaults())
        val bytes = MockRadio().receive(LinkCodec.build(Msg.WRITE, 1, request)).single()
        assertArrayEquals(byteArrayOf(Status.Ok.code.toByte()), FrameAssembler().feed(bytes).single().payload)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun autoReplyChecksStatusWithoutAWriteCount() = runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        var response = byteArrayOf(Status.Ok.code.toByte())
        val transport = object : RadioTransport by mock {
            override suspend fun write(bytes: ByteArray) {
                val f = FrameAssembler().feed(bytes).single()
                if (f.type == Msg.WRITE) mock.push(listOf(LinkCodec.build(f.type or LinkCodec.ANSWER, f.seq, response)))
                else mock.write(bytes)
            }
        }
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        assertNull(session.saveAutoReply(AutoReply()))
        response = byteArrayOf(Status.Refused.code.toByte()) + "locked".toByteArray()
        assertEquals("locked", session.saveAutoReply(AutoReply()))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun radioSessionAutoReplyRoundTrip() = runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        session.refreshAutoReply()
        val initial = session.autoReply.value
        assertNotNull(initial)
        assertFalse(initial!!.on)

        radio.requests.clear()
        val result = session.saveAutoReply(AutoReply(on = true, delayIndex = 2, pattern = "VE7*", text = "Back at 8"))
        assertNull(result)
        assertEquals(listOf(Msg.READ, Msg.WRITE, Msg.READ), radio.requests)
        val after = session.autoReply.value
        assertNotNull(after)
        assertTrue(after!!.on)
        assertEquals(2, after.delayIndex)
        assertEquals("VE7*", after.pattern)
        assertEquals("Back at 8", after.text)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun radioSessionAutoReplyOffRoundTrip() = runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        session.connect("00:00:00:00:00:01")
        assertNull(session.saveAutoReply(AutoReply(on = false, delayIndex = 0, pattern = "", text = "")))
        session.refreshAutoReply()
        val after = session.autoReply.value
        assertNotNull(after)
        assertFalse(after!!.on)
        assertEquals("*", after.pattern)
    }
}
