// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.acars

import kotlin.math.PI

/**
 * ACARS from receiver audio, ported from the radio's host decoder
 * (`crates/ferrite-core/src/acars.rs` and `acarsrx.rs`): 2400 bit/s MSK on 1200 and
 * 2400 Hz tones to the frame's bytes after SOH, then the frame's fields.
 *
 * Receive only: the audio is read, never stored, and nothing here transmits or keys
 * the radio. The same audio fixture drives this port and the host decoder.
 */
data class AcarsFrame(
    val mode: Char,
    val reg: String,
    val ack: Char,
    val label: String,
    val block: Char,
    val msgno: String,
    val flight: String,
    val text: String,
    val up: Boolean,
    val more: Boolean,
    val crcOk: Boolean,
    val crc: Int,
    val parity: Int,
)

/** The ACARS receiver: samples in, each frame's bytes after SOH out, parsed. */
class AcarsDecoder(private val rateHz: Int = 24_000) {
    private val demod = Demod(rateHz)

    /** One whole buffer at [rateHz] (24 kHz by default: the fixtures and the host tests). */
    fun decode(samples: ShortArray): List<AcarsFrame> {
        val out = ArrayList<AcarsFrame>()
        demod.feed(samples) { raw -> parseFrame(raw)?.let { out.add(it) } }
        demod.finish { raw -> parseFrame(raw)?.let { out.add(it) } }
        return out
    }

    /** Streaming: feed samples as they arrive (the controller resamples to 12 kHz first). */
    fun feed(samples: ShortArray, found: (AcarsFrame) -> Unit) {
        demod.feed(samples) { raw -> parseFrame(raw)?.let(found) }
    }

    /** One sample at a time, for a streaming resampler. */
    fun feedSample(sample: Short, found: (AcarsFrame) -> Unit) {
        demod.push(sample) { raw -> parseFrame(raw)?.let(found) }
    }

    /** Flush a held copy when the audio ends. */
    fun finish(found: (AcarsFrame) -> Unit) {
        demod.finish { raw -> parseFrame(raw)?.let(found) }
    }
}

internal const val ACARS_HEAD = 12
internal const val ACARS_TEXT_MAX = 220
internal const val ACARS_FRAME_MAX = ACARS_HEAD + 1 + ACARS_TEXT_MAX + 1 + 2

private const val SOH = 0x01
private const val STX = 0x02
private const val ETX = 0x03
private const val SYN = 0x16
private const val ETB = 0x17

internal fun acarsCrc16(data: IntArray, lastInclusive: Int = data.size - 1): Int {
    var c = 0
    for (i in 0..lastInclusive) {
        c = c xor (data[i] and 0xFF)
        repeat(8) {
            c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1
        }
    }
    return c and 0xFFFF
}

private fun fieldText(v: IntArray): String {
    val end = v.indexOfFirst { (it and 0x7F) == 0 }.let { if (it < 0) v.size else it }
    return String(CharArray(end) { (v[it] and 0x7F).toChar() })
}

/** Parse the bytes after SOH (parity bits still set, ending at the CRC) into fields. */
internal fun parseFrame(b: IntArray): AcarsFrame? {
    if (b.size < ACARS_HEAD + 1 + 2) return null
    fun c(x: Int) = x and 0x7F
    val mode = c(b[0]).toChar()
    val regRaw = IntArray(7) { c(b[1 + it]) }
    val ack = c(b[8]).toChar()
    val label = String(charArrayOf(c(b[9]).toChar(), c(b[10]).toChar()))
    val block = c(b[11]).toChar()
    val start: Int
    val end: Int
    when (c(b[ACARS_HEAD])) {
        STX -> {
            start = ACARS_HEAD + 1
            end = (ACARS_HEAD + 1 until b.size).firstOrNull { c(b[it]) == ETX || c(b[it]) == ETB } ?: return null
        }
        ETX, ETB -> {
            start = ACARS_HEAD
            end = ACARS_HEAD
        }
        else -> return null
    }
    if (b.size < end + 3) return null
    val up = block !in '0'..'9'
    val more = c(b[end]) == ETB
    val crc = (b[end + 1] and 0xFF) or ((b[end + 2] and 0xFF) shl 8)
    val crcOk = acarsCrc16(b, end) == crc
    val parity = (0..end).count { Integer.bitCount(b[it] and 0xFF) % 2 == 0 }.coerceAtMost(255)

    var t = start
    var msgno = IntArray(0)
    var flight = IntArray(0)
    if (!up && start > ACARS_HEAD) {
        val n1 = minOf(end - t, 4)
        msgno = IntArray(n1) { c(b[t + it]) }
        t += n1
        val n2 = minOf(end - t, 6)
        flight = IntArray(n2) { c(b[t + it]) }
        t += n2
    }
    val n = minOf(end - t, ACARS_TEXT_MAX).coerceAtLeast(0)
    val text = String(CharArray(n) { c(b[t + it]).toChar() })

    // Rust trim_reg: drop leading dots, and trailing NULs/dots; the reg bytes are already parity-stripped.
    var s = regRaw.indexOfFirst { it != '.'.code }.let { if (it < 0) regRaw.size else it }
    var e = regRaw.indexOfLast { it != 0 && it != '.'.code }.let { if (it < 0) s else it + 1 }
    if (e < s) e = s
    val reg = String(CharArray(e - s) { regRaw[s + it].toChar() })
    return AcarsFrame(
        mode = mode,
        reg = reg,
        ack = ack,
        label = label,
        block = block,
        msgno = fieldText(msgno),
        flight = fieldText(flight),
        text = text,
        up = up,
        more = more,
        crcOk = crcOk,
        crc = crc,
        parity = parity,
    )
}

// ---- demodulator (crates/ferrite-core/src/acarsrx.rs) ----------------------------------------------

private const val LP_MBITS = 1200
private val SMOOTH_MBITS = intArrayOf(700, 1100)
private val PULL_SHIFT = intArrayOf(3, 2)
private const val CHAINS = 4
private const val BOX_MAX = 24
private const val FAST_EDGES = 8
private const val QUIET_BITS = 12
private const val HIST = 16
private const val REF_SHIFT = 2
private const val SYNC = 0x2A or (SYN shl 8) or (SYN shl 16)
private const val PREKEY_BITS = 32
private const val SYNC_AFTER = 40
private const val HOLD_BITS = 48

private fun uLess(a: Int, b: Int): Boolean =
    (a.toLong() and 0xFFFF_FFFFL) < (b.toLong() and 0xFFFF_FFFFL)

private fun samples(rate: Int, mbits: Int): Int =
    ((rate.toLong() * mbits + 1_200_000L) / 2_400_000L).toInt()

private fun phaseStep(fMhz: Long, rateMhz: Long): Int =
    ((fMhz shl 32) / rateMhz).toInt()

private object AcarsTrig {
    /** sin(2 pi k / 4096), Q15, k = 0..1024, as udsp::trig::SIN. */
    val sin: IntArray = IntArray(1025) { k ->
        val x = 2.0 * PI * k / 4096.0
        var s = 0.0
        var term = x
        var n = 1
        while (n < 30) {
            s += term
            term = -term * x * x / ((n + 1) * (n + 2))
            n += 2
        }
        val v = s * 32767.0 + 0.5
        if (v >= 32767.0) 32767 else v.toInt()
    }

    fun cosSin(k0: Int): Pair<Int, Int> {
        val k = k0 and 4095
        val q = k / 1024
        val r = k % 1024
        val s = sin[r]
        val c = sin[1024 - r]
        return when (q) {
            0 -> c to s
            1 -> -s to c
            2 -> -c to -s
            else -> s to -c
        }
    }
}

private class Boxcar(n: Int) {
    private val n = n.coerceIn(1, BOX_MAX)
    private var pos = 0
    private val ring = IntArray(BOX_MAX)
    private var sum = 0

    fun push(x: Int): Int {
        sum = sum + x - ring[pos]
        ring[pos] = x
        pos = if (pos + 1 == n) 0 else pos + 1
        return sum
    }
}

private class Chain(smoothN: Int, private val pullShift: Int) {
    val smooth = Boxcar(smoothN)
    val delay = ((smoothN.coerceIn(1, BOX_MAX) - 1) / 2).coerceAtMost(HIST - 1)
    private var clock = 0
    private var above = false
    private var quiet = 0
    private var fast = 0
    private var r0 = 0
    private var r1 = 0
    private var k = 0

    /** The discriminator's sample; true at each bit edge. */
    fun push(d: Int, step: Int): Boolean {
        val nowAbove = smooth.push(d) > 0
        if (nowAbove != above) {
            above = nowAbove
            if (quiet > QUIET_BITS) fast = FAST_EDGES
            quiet = 0
            val e = clock
            val pull = if (fast > 0) {
                fast -= 1
                e - (e shr 2)
            } else {
                e shr pullShift
            }
            clock -= pull
        }
        val before = clock
        clock += step
        if (uLess(clock, before)) {
            quiet = minOf(255, quiet + 1)
            return true
        }
        return false
    }

    /** The edge's mixed-down sample: quarter turns taken off, side of the reference, reference moved. */
    fun decide(z0: Int, z1: Int): Boolean {
        val w0: Int
        val w1: Int
        when (k and 3) {
            0 -> {
                w0 = z0
                w1 = z1
            }
            1 -> {
                w0 = z1
                w1 = -z0
            }
            2 -> {
                w0 = -z0
                w1 = -z1
            }
            else -> {
                w0 = -z1
                w1 = z0
            }
        }
        k = (k + 1) and 3
        val dot = w0.toLong() * r0 + w1.toLong() * r1
        val one = dot < 0
        val s0 = if (one) -w0 else w0
        val s1 = if (one) -w1 else w1
        r0 += (s0 - r0) shr REF_SHIFT
        r1 += (s1 - r1) shr REF_SHIFT
        return one
    }
}

private enum class DeframerState { Hunt, Soh, Body }

/** One slicer's frame reader. */
private class Deframer {
    private var shift = 0
    private var run = 0
    private var runBit = false
    var sincePk = 255
        private set
    private var pkBit = false
    private var inv = false
    private var state = DeframerState.Hunt
    private var nbit = 0
    private var cur = 0
    private var n = 0
    private var end = 0
    private val buf = IntArray(ACARS_FRAME_MAX)

    /** A data bit (either polarity: the sync says which); true when a frame is complete. */
    fun bit(d: Boolean): Boolean {
        shift = (shift ushr 1) or (if (d) 1 shl 23 else 0)
        if (d == runBit) {
            run = minOf(255, run + 1)
        } else {
            run = 1
            runBit = d
        }
        if (run >= PREKEY_BITS) {
            sincePk = 0
            pkBit = d
        } else {
            sincePk = minOf(255, sincePk + 1)
        }
        val invNow = shift != SYNC
        if (invNow && shift != (SYNC xor 0xFF_FFFF)) {
            if (state == DeframerState.Hunt) return false
        } else if (state == DeframerState.Hunt || (sincePk <= SYNC_AFTER && pkBit != invNow)) {
            inv = invNow
            state = DeframerState.Soh
            nbit = 0
            cur = 0
            return false
        }
        when (state) {
            DeframerState.Hunt -> return false
            DeframerState.Soh, DeframerState.Body -> {
                cur = cur or ((if (d xor inv) 1 else 0) shl nbit)
                nbit += 1
                if (nbit < 8) return false
                val c = cur and 0xFF
                nbit = 0
                cur = 0
                if (state == DeframerState.Soh) {
                    if (c == SOH) {
                        state = DeframerState.Body
                        n = 0
                        end = 0
                    } else {
                        hunt()
                    }
                    return false
                }
                return char(c)
            }
        }
    }

    /** A character after SOH; true when the frame is complete. */
    private fun char(c: Int): Boolean {
        val i = n
        if (i >= ACARS_FRAME_MAX) {
            hunt()
            return false
        }
        buf[i] = c
        n += 1
        val ch = c and 0x7F
        if (end == 0 && i >= ACARS_HEAD) {
            if (i == ACARS_HEAD && !(ch == STX || ch == ETX || ch == ETB)) {
                hunt()
                return false
            }
            if (ch == ETX || ch == ETB) end = i
        }
        if (end != 0 && n == end + 3) {
            hunt()
            return true
        }
        return false
    }

    private fun hunt() {
        state = DeframerState.Hunt
    }

    fun frame(): IntArray = buf.copyOfRange(0, n)

    fun crcOk(): Boolean {
        val e = end
        if (e + 2 >= n) return false
        return acarsCrc16(buf, e) == ((buf[e + 1] and 0xFF) or ((buf[e + 2] and 0xFF) shl 8))
    }
}

private class Demod(rateHz: Int) {
    private var nco = 0
    private val ncoStep: Int
    private val bitStep: Int
    private val lp = arrayOf(Boxcar(samples(rateHz, LP_MBITS)), Boxcar(samples(rateHz, LP_MBITS)))
    private var last0 = 0
    private var last1 = 0
    private val hist0 = IntArray(HIST)
    private val hist1 = IntArray(HIST)
    private var at = 0
    private val chains: Array<Chain>
    private val readers = Array(CHAINS) { Deframer() }
    private val held = IntArray(ACARS_FRAME_MAX)
    private var heldN = 0
    private var heldOk = false
    private var heldUntil = 0
    private var bits = 0

    init {
        val r = rateHz.toLong() * 1000L
        ncoStep = phaseStep(1_800_000L, r)
        bitStep = phaseStep(2_400_000L, r)
        chains = Array(CHAINS) { i ->
            Chain(samples(rateHz, SMOOTH_MBITS[i / PULL_SHIFT.size]), PULL_SHIFT[i % PULL_SHIFT.size])
        }
    }

    /** One sample; [found] gets each frame once. */
    fun push(x: Short, found: (IntArray) -> Unit) {
        val (c, s) = AcarsTrig.cosSin(nco ushr 20)
        nco += ncoStep
        val xi = x.toInt()
        val z0 = lp[0].push((xi * c) shr 15)
        val z1 = lp[1].push(-((xi * s) shr 15))
        val d = ((z1.toLong() * last0 - z0.toLong() * last1) shr 16).toInt()
        last0 = z0
        last1 = z1
        at = (at + 1) % HIST
        hist0[at] = z0
        hist1[at] = z1
        for (k in 0 until CHAINS) {
            if (!chains[k].push(d, bitStep)) continue
            val back = (at + HIST - chains[k].delay) % HIST
            val bit = chains[k].decide(hist0[back], hist1[back])
            if (k == 0) bits += 1
            val r = readers[k]
            if (!r.bit(bit)) continue
            val ok = r.crcOk()
            if (heldN == 0 || (ok && !heldOk)) {
                val f = r.frame()
                for (i in f.indices) held[i] = f[i]
                if (heldN == 0) heldUntil = bits + HOLD_BITS
                heldN = f.size
                heldOk = ok
            }
        }
        if (heldN != 0 && (bits - heldUntil).toLong().let { (it and 0xFFFF_FFFFL) } < 0x7FFF_FFFFL) {
            found(held.copyOfRange(0, heldN))
            heldN = 0
        }
    }

    fun feed(xs: ShortArray, found: (IntArray) -> Unit) {
        for (x in xs) push(x, found)
    }

    /** The audio ended: release a copy still waiting for a better one. */
    fun finish(found: (IntArray) -> Unit) {
        if (heldN != 0) {
            found(held.copyOfRange(0, heldN))
            heldN = 0
        }
    }
}
