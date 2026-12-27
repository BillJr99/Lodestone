// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.AprsSettings
import dev.lodestone.companion.protocol.GeneralSettings
import dev.lodestone.companion.protocol.RadioSettings
import dev.lodestone.companion.protocol.SettingWhat
import dev.lodestone.companion.protocol.SettingsKeep
import dev.lodestone.companion.protocol.LinkCodec
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.transport.RadioTransport
import dev.lodestone.companion.protocol.Reader
import dev.lodestone.companion.protocol.Status
import dev.lodestone.companion.protocol.Writer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val APRS_REPLY_TO_AT = 73
private const val REPLY_TO_LEN = 9

/**
 * RED for lode-slim-30 round 5: the settings read-back must accept what the radio
 * itself normalizes, or a save the radio took is reported as a failure.
 *
 * The cases are the radio's own rules:
 *  - `aprs_apply` (crates/ferrite-app/src/link/sub.rs): an `f5k` equal to the region's is
 *    stored as 0 ("the region's, kept as such"), and an empty `reply_to` is stored as `*`;
 *  - `radio_record` (crates/ferrite-app/src/link.rs): the fix kind, position and age are
 *    recomputed from the live fix on every read, and `radio_apply` ignores them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsNormalizationRedTest {

    /**
     * A fake radio that holds the three records and applies the firmware's normalization when a
     * WRITE lands, so the read-back can be compared honestly: `aprs_apply` stores an `f5k` equal to
     * the region's as 0 and an empty `reply_to` as `*`, and `radio_record` recomputes the fix fields.
     */
    private class NormalizingRadio(
        val settings: ByteArray = ByteArray(400),
        val aprs: ByteArray = ByteArray(AprsSettings.LEN),
        val radio: ByteArray = ByteArray(RadioSettings.LEN),
    ) {
        var writes = 0

        init {
            // Region 1 (the US), at REGION_AT, so a frequency equal to its APRS one normalizes.
            settings[GeneralSettings.REGION_AT] = 1
        }

        private fun held(what: Int): ByteArray? = when (what) {
            SettingWhat.SETTINGS -> settings
            SettingWhat.APRS -> aprs
            SettingWhat.RADIO -> radio
            else -> null
        }

        /** What the radio keeps after a write of [data] at [off]: the firmware's normalization. */
        private fun keep(what: Int, off: Int, data: ByteArray, regionKhz: Int): ByteArray {
            val out = data.copyOf()
            if (what != SettingWhat.APRS) return out
            // f5k (bytes 0-1): a frequency equal to the region's is stored as 0.
            if (off <= 1 && out.size >= 2) {
                val f5k = (out[0].toInt() and 0xFF) or ((out[1].toInt() and 0xFF) shl 8)
                if (f5k != 0 && (144_000 + regionKhz) / 5 == f5k) {
                    out[0] = 0; out[1] = 0
                }
            }
            // reply_to: nine zero bytes become REPLY_TO_DEFAULT ("*").
            val start = APRS_REPLY_TO_AT - off
            val end = minOf(APRS_REPLY_TO_AT + REPLY_TO_LEN - off, out.size)
            if (start in out.indices && start < end && out.copyOfRange(start, end).all { it == 0.toByte() }) {
                out[start] = '*'.code.toByte()
            }
            return out
        }

        fun answer(type: Int, seq: Int, payload: ByteArray, regionKhz: Int): ByteArray {
            fun reply(status: Status, data: ByteArray = ByteArray(0)) =
                LinkCodec.build(type or LinkCodec.ANSWER, seq, byteArrayOf(status.code.toByte()) + data)
            return when (type) {
                Msg.READ -> {
                    if (payload.size != 6) return reply(Status.BadArg)
                    val r = Reader(payload)
                    val what = r.u8(); r.u16(); val off = r.u16(); val len = r.u8()
                    val h = held(what) ?: return reply(Status.BadArg)
                    if (off > h.size) return reply(Status.BadArg)
                    if (what == SettingWhat.RADIO) { // radio_record: the fix, position and age as they are now
                        for (i in listOf(2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13)) h[i] = (h[i] + 1).toByte()
                    }
                    val got = minOf(len, h.size - off)
                    reply(Status.Ok, Writer().u16(h.size).bytes(h.copyOfRange(off, off + got)).toBytes())
                }
                Msg.WRITE -> {
                    writes++
                    if (payload.size < 7) return reply(Status.BadArg)
                    val r = Reader(payload)
                    val what = r.u8(); r.u16(); val off = r.u16(); val total = r.u16()
                    val data = r.bytes(r.left)
                    val h = held(what) ?: return reply(Status.BadArg)
                    if (total != h.size || off + data.size > h.size) return reply(Status.BadArg)
                    keep(what, off, data, regionKhz).copyInto(h, off)
                    reply(Status.Ok)
                }
                else -> reply(Status.UnknownType)
            }
        }
    }

    /** The region the fake radio is set to: 1 is the US (`Region::ALL`), whose APRS frequency is 144.390 MHz. */
    private val region = 1

    private class FakeTransport(val mock: MockTransport, val fake: NormalizingRadio, val region: Int) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            val wire = if (bytes.isNotEmpty() && bytes.last() == 0.toByte()) bytes.copyOf(bytes.size - 1) else bytes
            val f = LinkCodec.parse(wire)
            if (f != null && (f.type == Msg.READ || f.type == Msg.WRITE) && f.payload.isNotEmpty() &&
                (f.payload[0].toInt() and 0xFF) in listOf(SettingWhat.SETTINGS, SettingWhat.APRS, SettingWhat.RADIO)
            ) {
                mock.push(listOf(fake.answer(f.type, f.seq, f.payload, regionKhz(region))))
            } else {
                mock.write(bytes)
            }
        }
    }

    private suspend fun TestScope.connected(fake: NormalizingRadio): Pair<RadioSession, NormalizingRadio> {
        val s = RadioSession(FakeTransport(MockTransport(MockRadio()), fake, region), backgroundScope,
            requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        s.connect("00:00:00:00:00:01")
        return s to fake
    }

    /** Typing the US region's own APRS frequency: the radio stores 0, so only that field may differ. */
    @Test fun anAprsFrequencyEqualToTheRegionsReadsBackNormalizedNotAsAFailure() = runTest(UnconfinedTestDispatcher()) {
        val f5k = 28_878 // 144.390 MHz, the US region's own APRS frequency, in 5 kHz units
        val sent = AprsSettings.parse(ByteArray(AprsSettings.LEN)).copy(f5k = f5k).encode()
        val (s, fake) = connected(NormalizingRadio(aprs = ByteArray(AprsSettings.LEN)))
        assertNull(s.writeSettingRecord(s.session, SettingWhat.APRS, sent, region))
        assertTrue("the record was written", fake.writes > 0)
        assertEquals("the radio holds \"the region's\"", listOf<Byte>(0, 0), fake.aprs.take(2))
    }

    /** Both at once: each rule alone does not explain the read-back. */
    @Test fun theRegionsFrequencyAndAClearedReplyToTogetherAreNotAFailure() = runTest(UnconfinedTestDispatcher()) {
        val sent = AprsSettings.parse(ByteArray(AprsSettings.LEN)).copy(f5k = 28_878, replyTo = ByteArray(9)).encode()
        val (s, fake) = connected(NormalizingRadio(aprs = ByteArray(AprsSettings.LEN)))
        assertNull(s.writeSettingRecord(s.session, SettingWhat.APRS, sent, region))
        assertEquals(listOf<Byte>(0, 0), fake.aprs.take(2))
        assertEquals('*'.code.toByte(), fake.aprs[APRS_REPLY_TO_AT])
    }

    /** Another region's frequency is not one the radio rewrites: a read-back of 0 for it is a failure. */
    @Test fun anotherRegionsFrequencyMustReadBackAsSent() {
        val sent = ByteArray(AprsSettings.LEN).also { it[0] = (28_960 and 0xFF).toByte(); it[1] = (28_960 shr 8).toByte(); it[APRS_REPLY_TO_AT] = '*'.code.toByte() }
        val back = sent.copyOf().also { it.fill(0, 0, 2) }
        assertFalse(SettingsKeep.matches(SettingWhat.APRS, sent, back, region = 1))
        assertTrue(SettingsKeep.matches(SettingWhat.APRS, sent, back, region = 4))
    }

    /** Clearing Reply to sends nine zero bytes; the radio keeps `*`, so only that field may differ. */
    @Test fun clearingReplyToReadsBackAsTheRadiosDefaultNotAsAFailure() = runTest(UnconfinedTestDispatcher()) {
        val current = AprsSettings.parse(ByteArray(AprsSettings.LEN))
            .copy(replyTo = "*".toByteArray(Charsets.US_ASCII) + ByteArray(8)).encode()
        val sent = AprsSettings.parse(current).copy(replyTo = ByteArray(9)).encode()
        val (s, fake) = connected(NormalizingRadio(aprs = current))
        assertNull(s.writeSettingRecord(s.session, SettingWhat.APRS, sent, region))
        assertArrayEquals(byteArrayOf('*'.code.toByte()), byteArrayOf(fake.aprs[APRS_REPLY_TO_AT]))
    }

    /** Watch and Battery save read back exactly; the fix fields are the radio's own, so they do not fail the save. */
    @Test fun aRadioRecordWithALiveFixReadsBackItsRecomputedFieldsNotAsAFailure() = runTest(UnconfinedTestDispatcher()) {
        val sent = RadioSettings.parse(ByteArray(RadioSettings.LEN)).copy(watch = 1, batterySave = 2, sound = 3).encode()
        val (s, _) = connected(NormalizingRadio(radio = sent))
        assertNull(s.writeSettingRecord(s.session, SettingWhat.RADIO, sent, region))
    }

    /** The message sound sits between the fix kind and the position: a wrong one is still a failure. */
    @Test fun aWrongMessageSoundIsAFailureEvenWithALiveFix() {
        val sent = ByteArray(RadioSettings.LEN)
        for (i in 0 until RadioSettings.LEN) {
            val back = sent.copyOf().also { it[i] = 1 }
            assertEquals("byte $i", i !in listOf(0, 1, 3), SettingsKeep.matches(SettingWhat.RADIO, sent, back, region))
        }
    }
}

/** `region_freq` from aprs.rs as kHz above 144 MHz: US and Canada 390, UK and Europe 800, Australia 1175, New Zealand 575, Japan 640. */
private fun regionKhz(region: Int): Int = when (region) {
    3, 4 -> 800
    5 -> 1175
    6 -> 575
    7 -> 640
    else -> 390
}
