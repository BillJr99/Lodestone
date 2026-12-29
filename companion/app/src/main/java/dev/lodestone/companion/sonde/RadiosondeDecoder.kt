// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.sonde

/**
 * M10 radiosonde audio decoder, ported from the radio's host decoder
 * (crates/ferrite-core/src/sonde.rs, facts from rs1729/RS `m10mod.c`; see README). The phone hears the
 * sonde's 9615-baud GFSK through its microphone or a USB-C adapter, receive only; nothing is stored.
 * DFM and RS41 are follow-ups.
 */
enum class SondeKind { M10 }

/** One verified M10 fix. [altCm] is 0 when the frame carried no altitude. */
data class SondeFix(
    val kind: SondeKind,
    val frameNo: Int,
    val latE7: Int,
    val lonE7: Int,
    val altCm: Int,
    val checksumOk: Boolean,
    val monoMs: Int,
) {
    val coordinates: Pair<Int, Int>?
        get() = if (latE7 in -900_000_000..900_000_000 && lonE7 in -1_800_000_000..1_800_000_000) {
            latE7 to lonE7
        } else {
            null
        }
}

/** Integrate-and-dump symbol clock: [push] dumps a symbol when the Q16 phase reaches its period. */
class SymbolClock(step: Int, initialPhase: Int = 0) {
    private var phase = initialPhase
    private val step = step
    private var acc = 0
    private var flip = false

    /** Feed one sample; returns the dumped bit, or null while the symbol is filling. */
    fun push(sample: Int): Boolean? {
        acc += if (flip) -sample else sample
        phase += 1 shl 16
        if (phase >= step) {
            phase -= step
            val bit = acc >= 0
            acc = 0
            return bit
        }
        return null
    }
}

/** The M10 frame acquire state: hunt `0x64 0x9F`, then collect 101 bytes MSB-first. */
class SondeSlot(
    private val sampleRateHz: Int = 24_000,
    private val initialPhase: Int = 0,
) {
    private var kind: SondeKind = SondeKind.M10
    private var clock = SymbolClock(samplesQ16(9615, sampleRateHz), initialPhase)
    private var shift = 0
    private var synced = false
    private var frame = ByteArray(M10_FRAME)
    private var filled = 0

    /** Select the sonde family; M10 is the only one decoded so far. */
    fun arm(kind: SondeKind) {
        this.kind = kind
        reset()
    }

    /** One 24 kHz sample. Returns true when a frame boundary is reached. */
    fun pushSample(sample: Int): Boolean {
        val sym = clock.push(sample) ?: return false
        if (!synced) {
            shift = (shift shl 1) or if (sym) 1 else 0
            if (shift and 0xFFFF == M10_HEADER) {
                frame[0] = (M10_HEADER shr 8).toByte()
                frame[1] = (M10_HEADER and 0xFF).toByte()
                filled = 16
                synced = true
            }
            return false
        }
        appendMsb(sym)
        filled++
        return filled == M10_FRAME * 8
    }

    fun ready(): Boolean = filled == M10_FRAME * 8

    fun reset() {
        clock = SymbolClock(samplesQ16(9615, sampleRateHz), initialPhase)
        shift = 0
        synced = false
        frame = ByteArray(M10_FRAME)
        filled = 0
    }

    /** The verified M10 frame, or null when the length/type bytes or the checksum do not hold. */
    fun m10Frame(): ByteArray? {
        if (kind != SondeKind.M10 || !ready()) return null
        if (frame[0].toInt() and 0xFF != 0x64 || frame[1].toInt() and 0xFF != 0x9F) return null
        val stored = ((frame[M10_FRAME - 2].toInt() and 0xFF) shl 8) or (frame[M10_FRAME - 1].toInt() and 0xFF)
        return if (m10Checksum(frame.copyOfRange(0, M10_FRAME - 2)) == stored) frame.copyOf() else null
    }

    private fun appendMsb(bit: Boolean) {
        val i = filled / 8
        if (i >= M10_FRAME) return
        if (bit) frame[i] = (frame[i].toInt() or (1 shl (7 - (filled % 8)))).toByte()
    }

    companion object {
        const val M10_FRAME = 101
        const val M10_HEADER = 0x649F

        fun samplesQ16(symbolHz: Int, sampleRateHz: Int = 24_000): Int =
            ((sampleRateHz.toLong() shl 16) / symbolHz).toInt()

        /** The M10 checksum: a 16-bit linear function, one byte at a time (rs1729/RS `update_checkM10`). */
        fun m10ChecksumUpdate(c: Int, b: Int): Int {
            val c1 = c and 0xFF
            var b = ((b and 0xFF) ushr 1) or ((b and 1) shl 7)
            b = b xor (b shr 2)
            val t6 = (c and 1) xor ((c shr 2) and 1) xor ((c shr 4) and 1)
            val t7 = ((c shr 1) and 1) xor ((c shr 3) and 1) xor ((c shr 5) and 1)
            val t = (c and 0x3F) or (t6 shl 6) or (t7 shl 7)
            val s = ((c shr 7) and 0xFF) xor (((c shr 7) and 0xFF) shr 2)
            val c0 = (b xor t xor s) and 0xFFFF
            return ((c1 shl 8) or (c0 and 0xFF)) and 0xFFFF
        }

        fun m10Checksum(frame: ByteArray): Int {
            var c = 0
            for (b in frame) c = m10ChecksumUpdate(c, b.toInt() and 0xFF)
            return c
        }

        /** Decode a verified M10 frame into a fix, or null when it is not a standard or valid position frame. */
        fun m10Fix(frame: ByteArray, monoMs: Int = 0): SondeFix? {
            if (frame.size < M10_FRAME) return null
            if (frame[0].toInt() and 0xFF != 0x64 || frame[1].toInt() and 0xFF != 0x9F) return null
            val stored = ((frame[M10_FRAME - 2].toInt() and 0xFF) shl 8) or (frame[M10_FRAME - 1].toInt() and 0xFF)
            val checksumOk = m10Checksum(frame.copyOfRange(0, M10_FRAME - 2)) == stored
            val fix = SondeFix(
                kind = SondeKind.M10,
                frameNo = ((frame[0x3B].toInt() and 0xFF) shl 8) or (frame[0x3C].toInt() and 0xFF),
                latE7 = if (checksumOk) toE7(rawBe(frame, 0x0E)) else 0,
                lonE7 = if (checksumOk) toE7(rawBe(frame, 0x12)) else 0,
                altCm = if (checksumOk) rawBe(frame, 0x16) / 10 else 0,
                checksumOk = checksumOk,
                monoMs = monoMs,
            )
            if (checksumOk && fix.coordinates == null) return null
            return fix
        }

        /** Host signed conversion from raw binary degrees to degrees times ten million. */
        private fun toE7(raw: Int): Int = (raw.toLong() * 90 * 10_000_000 / (1L shl 30)).toInt()

        private fun rawBe(frame: ByteArray, at: Int): Int {
            var v = 0
            for (i in 0 until 4) v = (v shl 8) or (frame[at + i].toInt() and 0xFF)
            return v
        }
    }
}

/**
 * Quadrature FM discriminator for 16-bit audio PCM: removes DC, mixes down by [centerHz],
 * suppresses the 2*[centerHz] image with a 4-tap boxcar shorter than one 9615-baud bit at 48 kHz,
 * and outputs signed instantaneous frequency deviation for [SymbolClock].
 */
class GfskDiscriminator(
    private val sampleRateHz: Int = M10AudioDecoder.SAMPLE_RATE_HZ,
    private val centerHz: Double = M10AudioDecoder.CENTER_HZ,
) {
    private var dc = 0.0
    private var loPhase = 0.0
    private val loStep = 2.0 * kotlin.math.PI * centerHz / sampleRateHz
    private val iBuf = DoubleArray(4)
    private val qBuf = DoubleArray(4)
    private var bufIdx = 0
    private var prevI = 0.0
    private var prevQ = 0.0

    fun push(sample: Int): Int {
        val sf = sample.toDouble()
        dc += (sf - dc) * 0.02
        val x = sf - dc
        val ir = x * kotlin.math.cos(loPhase)
        val qr = -x * kotlin.math.sin(loPhase)
        loPhase += loStep
        if (loPhase >= 2.0 * kotlin.math.PI) loPhase -= 2.0 * kotlin.math.PI
        iBuf[bufIdx] = ir
        qBuf[bufIdx] = qr
        bufIdx = (bufIdx + 1) and 3
        val ii = iBuf[0] + iBuf[1] + iBuf[2] + iBuf[3]
        val qq = qBuf[0] + qBuf[1] + qBuf[2] + qBuf[3]
        val omega = kotlin.math.atan2(qq * prevI - ii * prevQ, ii * prevI + qq * prevQ)
        prevI = ii
        prevQ = qq
        return (omega * 10_000.0).toInt()
    }

    fun reset() {
        dc = 0.0
        loPhase = 0.0
        iBuf.fill(0.0)
        qBuf.fill(0.0)
        bufIdx = 0
        prevI = 0.0
        prevQ = 0.0
    }
}

/**
 * Audio-path M10 decoder for 16-bit microphone / USB PCM input: discriminates GFSK tones and feeds
 * three phase-staggered [SondeSlot] clocks so frames lock regardless of arrival timing.
 */
class M10AudioDecoder(
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    val centerHz: Double = CENTER_HZ,
) {
    private val discriminator = GfskDiscriminator(sampleRateHz, centerHz)
    private val step = SondeSlot.samplesQ16(9_615, sampleRateHz)
    private val slots = Array(3) { k ->
        SondeSlot(sampleRateHz, initialPhase = (k * step) / 3).apply { arm(SondeKind.M10) }
    }

    fun pushSample(sample: Int, monoMs: Int = 0): SondeFix? {
        val disc = discriminator.push(sample)
        for (slot in slots) {
            if (!slot.pushSample(disc)) continue
            val raw = slot.m10Frame()
            slot.reset()
            val fix = raw?.let { SondeSlot.m10Fix(it, monoMs) }
            if (fix != null && fix.checksumOk && fix.coordinates != null) {
                for (other in slots) other.reset()
                return fix
            }
        }
        return null
    }

    fun reset() {
        discriminator.reset()
        for (slot in slots) slot.reset()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 48_000
        const val CENTER_HZ = 6_000.0
        const val MARK_HZ = 8_400.0
        const val SPACE_HZ = 3_600.0
    }
}
