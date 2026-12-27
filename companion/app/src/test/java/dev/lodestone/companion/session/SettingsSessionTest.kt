// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.transport.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/**
 * The settings editor's radio I/O (lode-slim-30): chunked READ/WRITE of the
 * settings records (what 1 SETTINGS, 5 APRS, 14 RADIO, index 0) through a
 * fake radio that speaks the link's READ/WRITE contract from
 * crates/ferrite-app/src/link.rs read()/write().
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSessionTest {

    /** A fake radio that holds the three settings records and answers READ/WRITE for them. */
    private class FakeSettingsRadio(
        val settings: ByteArray = ByteArray(400) { (it * 7 % 251 + 1).toByte() },
        val aprs: ByteArray = ByteArray(AprsSettings.LEN) { 0 },
        val radio: ByteArray = ByteArray(RadioSettings.LEN) { 0 },
        var corruptReadback: Boolean = false,
    ) {
        var writes = 0
        private fun held(what: Int): ByteArray? = when (what) {
            1 -> settings
            5 -> aprs
            14 -> radio
            else -> null
        }

        fun answer(type: Int, seq: Int, payload: ByteArray): ByteArray {
            fun reply(status: Status, data: ByteArray = ByteArray(0)) =
                LinkCodec.build(type or LinkCodec.ANSWER, seq, byteArrayOf(status.code.toByte()) + data)
            return when (type) {
                Msg.READ -> {
                    if (payload.size != 6) return reply(Status.BadArg)
                    val r = Reader(payload)
                    val what = r.u8(); r.u16(); val off = r.u16(); val len = r.u8()
                    val held = held(what) ?: return reply(Status.BadArg)
                    if (off > held.size) return reply(Status.BadArg)
                    val got = minOf(len, held.size - off)
                    val win = held.copyOfRange(off, off + got)
                    if (corruptReadback && win.isNotEmpty()) win[0] = (win[0] + 1).toByte()
                    reply(Status.Ok, Writer().u16(held.size).bytes(win).toBytes())
                }
                Msg.WRITE -> {
                    writes++
                    if (payload.size < 7) return reply(Status.BadArg)
                    val r = Reader(payload)
                    val what = r.u8(); r.u16(); val off = r.u16(); val total = r.u16()
                    val data = r.bytes(r.left)
                    val held = held(what) ?: return reply(Status.BadArg)
                    if (total != held.size || off + data.size > held.size) return reply(Status.BadArg)
                    data.copyInto(held, off)
                    reply(Status.Ok)
                }
                else -> reply(Status.UnknownType)
            }
        }
    }

    /** Wraps a [MockTransport]: settings READ/WRITE go to the fake, everything else to the radio. */
    private class FakeTransport(val mock: MockTransport, val fake: FakeSettingsRadio) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            val wire = if (bytes.isNotEmpty() && bytes.last() == 0.toByte()) bytes.copyOf(bytes.size - 1) else bytes
            val f = LinkCodec.parse(wire)
            if (f != null && (f.type == Msg.READ || f.type == Msg.WRITE) && f.payload.isNotEmpty() &&
                (f.payload[0].toInt() and 0xFF) in listOf(1, 5, 14)
            ) {
                mock.push(listOf(fake.answer(f.type, f.seq, f.payload)))
            } else {
                mock.write(bytes)
            }
        }
    }

    private fun TestScope.sessionOf(fake: FakeSettingsRadio = FakeSettingsRadio()): Pair<RadioSession, FakeSettingsRadio> {
        val mock = MockTransport(MockRadio())
        val t = FakeTransport(mock, fake)
        val s = RadioSession(t, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        return s to fake
    }

    private suspend fun TestScope.connected(fake: FakeSettingsRadio = FakeSettingsRadio()): Pair<RadioSession, FakeSettingsRadio> {
        val (s, f) = sessionOf(fake)
        s.connect("00:00:00:00:00:01")
        assertEquals(Stage.Ready, s.connection.value.stage)
        return s to f
    }

    @Test fun readsPageALargeRecordInChunks() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected()
        val session = s.session
        val before = fake.settings.copyOf()
        val back = s.readSettingRecord(session, 1)
        assertArrayEquals(before, back)
    }

    @Test fun readsTheShortAprsAndRadioRecordsWhole() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected()
        val session = s.session
        fake.aprs[7] = 9
        fake.radio[0] = 2
        assertArrayEquals(fake.aprs, s.readSettingRecord(session, 5))
        assertArrayEquals(fake.radio, s.readSettingRecord(session, 14))
    }

    @Test fun writesRoundTripThroughAReadBack() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected()
        val session = s.session
        val current = s.readSettingRecord(session, 5)
        val edited = AprsSettings.parse(current).copy(ssid = 9).encode()
        assertNull(s.writeSettingRecord(session, 5, edited))
        assertArrayEquals(edited, fake.aprs)
        assertArrayEquals(edited, s.readSettingRecord(session, 5))
    }

    @Test fun writesKeepUntouchedBytesOfALargeRecord() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected()
        val session = s.session
        val current = s.readSettingRecord(session, 1)
        val edited = GeneralSettings.parse(current).withCallsign("N0CALL").record
        assertNull(s.writeSettingRecord(session, 1, edited))
        for (i in fake.settings.indices) {
            if (i in 0..9) continue
            assertEquals("byte $i moved", current[i], fake.settings[i])
        }
        assertEquals("N0CALL", GeneralSettings.parse(fake.settings).callsign)
    }

    @Test fun aCorruptReadBackAfterWriteIsReportedAndNothingIsClaimed() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected()
        val session = s.session
        fake.corruptReadback = true
        val err = s.writeSettingRecord(session, 14, RadioSettings.parse(ByteArray(14)).copy(watch = 1).encode())
        assertNotNull(err)
        assertTrue(err!!.contains("match"))
    }

    @Test fun anUnknownRecordIsRefused() = runTest(UnconfinedTestDispatcher()) {
        val (s, _) = connected()
        try {
            s.readSettingRecord(s.session, 99)
            fail("an unknown what should be refused")
        } catch (e: RadioSession.RadioError) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test fun ioNeedsTheSameLiveSession() = runTest(UnconfinedTestDispatcher()) {
        val (s, _) = connected()
        val stale = s.session - 1
        try {
            s.readSettingRecord(stale, 5)
            fail("a stale session should not read")
        } catch (e: RadioSession.RadioError) {
            assertTrue(e.message!!.isNotEmpty())
        }
        val err = s.writeSettingRecord(stale, 5, ByteArray(AprsSettings.LEN))
        assertNotNull(err)
    }

    @Test fun anEmptyWriteIsRefusedLocally() = runTest(UnconfinedTestDispatcher()) {
        val (s, _) = connected()
        assertNotNull(s.writeSettingRecord(s.session, 5, ByteArray(0)))
    }

    // The radio's own limit: RECORD_MAX in crates/ferrite-app/src/link.rs is 512 and
    // write() refuses a total above it, so a bigger record is refused here, before any WRITE.

    @Test fun aRecordOver512BytesIsRefusedWithTheMessageAndNothingIsSent() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected(FakeSettingsRadio(settings = ByteArray(513) { 1 }))
        val err = s.writeSettingRecord(s.session, 1, ByteArray(513) { 2 })
        assertEquals("A settings record holds at most 512 bytes, which is the radio's own limit.", err)
        assertEquals(0, fake.writes)
    }

    @Test fun aRecordOf512BytesIsSent() = runTest(UnconfinedTestDispatcher()) {
        val (s, fake) = connected(FakeSettingsRadio(settings = ByteArray(512) { 1 }))
        val rec = ByteArray(512) { 2 }
        assertNull(s.writeSettingRecord(s.session, 1, rec))
        assertTrue(fake.writes > 0)
        assertArrayEquals(rec, fake.settings)
    }
}
