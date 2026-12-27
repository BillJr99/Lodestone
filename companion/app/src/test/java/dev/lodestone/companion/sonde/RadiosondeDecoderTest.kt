// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sonde

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The M10 audio path: a synthetic 101-byte frame modulated to 9615-baud GFSK at 24 kHz, demodulated by
 * [SondeSlot] and decoded to the same fix the radio's host decoder reports. The frame shape is the host
 * decoder's own (rs1729/RS `m10mod.c`), so both agree.
 */
class RadiosondeDecoderTest {
    // Exact vector pinned in the host sonde_m1_m10_checksum_then_position test.
    private fun hostFrame(): ByteArray = ByteArray(SondeSlot.M10_FRAME).also {
        it[0] = 0x64
        it[1] = 0x9F.toByte()
        writeBe(it, 0x0E, 549_397_867)
        writeBe(it, 0x12, -1_921_997_750)
        writeBe(it, 0x16, 2_841_000)
        it[99] = 0x9E.toByte()
        it[100] = 0x06
    }

    private fun writeBe(f: ByteArray, at: Int, v: Int) {
        f[at] = (v shr 24).toByte()
        f[at + 1] = (v shr 16).toByte()
        f[at + 2] = (v shr 8).toByte()
        f[at + 3] = v.toByte()
    }

    private fun modulate(frame: ByteArray): ShortArray {
        val out = ArrayList<Short>()
        var symbols = 0
        val perBit = 24_000.0 / 9615.0
        for (byte in frame) {
            for (k in 7 downTo 0) {
                val bit = (byte.toInt() shr k) and 1
                val amp = if (bit == 1) 9_000 else -9_000
                val start = kotlin.math.ceil(symbols * perBit).toInt()
                val end = kotlin.math.ceil(++symbols * perBit).toInt()
                val whole = end - start
                repeat(whole) { out.add(amp.toShort()) }
            }
        }
        return out.toShortArray()
    }

    private fun decode(pcm: ShortArray): SondeFix? {
        val slot = SondeSlot()
        slot.arm(SondeKind.M10)
        for (s in pcm) slot.pushSample(s.toInt())
        val raw = slot.m10Frame() ?: return null
        return SondeSlot.m10Fix(raw)
    }

    @Test fun aModulatedFrameDecodesToTheSameFix() {
        val fix = decode(modulate(hostFrame()))
        assertNotNull("a clean M10 frame must decode", fix)
        assertEquals(SondeKind.M10, fix!!.kind)
        assertTrue(fix.checksumOk)
        assertEquals(460_499_972, fix.latE7)
        assertEquals(-1_610_999_903, fix.lonE7)
        assertEquals(284_100, fix.altCm)
    }

    @Test fun theHostSymbolPeriodIsReproduced() {
        assertEquals(163_584, SondeSlot.samplesQ16(9_615))
    }

    @Test fun theHostChecksumIsReproduced() {
        assertEquals(0x9E06, SondeSlot.m10Checksum(hostFrame().copyOf(99)))
    }

    @Test fun theHostPositionIsReproducedWithoutDemodulation() {
        val fix = requireNotNull(SondeSlot.m10Fix(hostFrame()))
        assertEquals(460_499_972, fix.latE7)
        assertEquals(-1_610_999_903, fix.lonE7)
        assertEquals(284_100, fix.altCm)
    }

    @Test fun aBadChecksumIsRefusedAndTheFieldsAreZero() {
        val f = hostFrame()
        f[SondeSlot.M10_FRAME - 1] = (f[SondeSlot.M10_FRAME - 1].toInt() xor 0x01).toByte()
        val decoded = SondeSlot.m10Fix(f)
        assertNotNull(decoded)
        assertFalse("a wrong checksum must not report a fix", decoded!!.checksumOk)
        assertEquals(0, decoded.latE7)
        assertEquals(0, decoded.lonE7)
        assertEquals(0, decoded.altCm)
    }

    @Test fun theFrameMustCarryTheHeaderAndLength() {
        val f = hostFrame()
        f[0] = 0x00
        assertNull(SondeSlot.m10Fix(f))
        assertNull(SondeSlot.m10Fix(ByteArray(SondeSlot.M10_FRAME - 1)))
    }

    @Test fun theDemodRecoversTheFrameBytes() {
        val f = hostFrame()
        val slot = SondeSlot()
        slot.arm(SondeKind.M10)
        for (s in modulate(f)) slot.pushSample(s.toInt())
        assertArrayEquals(f, slot.m10Frame())
    }

    private fun modulateGfskAudio(
        frame: ByteArray,
        sampleRateHz: Int = M10AudioDecoder.SAMPLE_RATE_HZ,
        markHz: Double = M10AudioDecoder.MARK_HZ,
        spaceHz: Double = M10AudioDecoder.SPACE_HZ,
        leadInSamples: Int = 24,
        dcOffset: Int = 500,
    ): ShortArray {
        val out = ArrayList<Short>()
        var phase = 0.7
        val twoPiOverFs = 2.0 * kotlin.math.PI / sampleRateHz
        repeat(leadInSamples) {
            phase += twoPiOverFs * spaceHz
            out.add((12_000.0 * kotlin.math.sin(phase) + dcOffset).toInt().toShort())
        }
        var symbols = 0
        val perBit = sampleRateHz.toDouble() / 9_615.0
        for (byte in frame) {
            for (k in 7 downTo 0) {
                val bit = (byte.toInt() shr k) and 1
                val freq = if (bit == 1) markHz else spaceHz
                val start = kotlin.math.ceil(symbols * perBit).toInt()
                val end = kotlin.math.ceil(++symbols * perBit).toInt()
                repeat(end - start) {
                    phase += twoPiOverFs * freq
                    out.add((12_000.0 * kotlin.math.sin(phase) + dcOffset).toInt().toShort())
                }
            }
        }
        repeat(16) {
            phase += twoPiOverFs * spaceHz
            out.add((12_000.0 * kotlin.math.sin(phase) + dcOffset).toInt().toShort())
        }
        return out.toShortArray()
    }

    @Test fun aGfskAudioWaveformDecodesToTheSameFix() {
        val decoder = M10AudioDecoder()
        var fix: SondeFix? = null
        for (s in modulateGfskAudio(hostFrame())) {
            fix = decoder.pushSample(s.toInt()) ?: fix
        }
        assertNotNull("a continuous-phase GFSK audio waveform must decode", fix)
        assertTrue(fix!!.checksumOk)
        assertEquals(460_499_972, fix.latE7)
        assertEquals(-1_610_999_903, fix.lonE7)
        assertEquals(284_100, fix.altCm)
    }

    @Test fun anOutOfRangeLatitudeFrameIsRejected() {
        val f = hostFrame()
        // Raw latitude corresponding to +120 degrees (> +90 degrees valid range).
        val invalidLatRaw = ((120.0 / 90.0) * (1L shl 30)).toInt()
        writeBe(f, 0x0E, invalidLatRaw)
        val crc = SondeSlot.m10Checksum(f.copyOf(SondeSlot.M10_FRAME - 2))
        f[SondeSlot.M10_FRAME - 2] = ((crc shr 8) and 0xFF).toByte()
        f[SondeSlot.M10_FRAME - 1] = (crc and 0xFF).toByte()
        assertNull("checksum-valid frame with latitude outside [-90, 90] must be rejected", SondeSlot.m10Fix(f))
    }
}
