// SPDX-License-Identifier: MIT
// Copyright (c) 2018 Kārlis Goba
// Copyright (c) 2026 RAD950-Mode Contributors
// RAD950 physical-layer DSP primitives, ported from the radio's host decoder
// (digimodes/urad950/src/dsp.rs, MIT, Copyright (c) 2018 Kārlis Goba; see THIRD-PARTY-LICENSES.md).
//
// The integer FFT, log-power quantizer, FIR decimator and tone scorer are kept bit-for-bit
// compatible with the host decoder so the two agree on the same audio.
package dev.lodestone.companion.rad950

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

internal const val INPUT_RATE_HZ = 24_000
internal const val DECIM_FACTOR = 4
internal const val PROC_RATE_HZ = INPUT_RATE_HZ / DECIM_FACTOR // 6,000 Hz
internal const val SYM_SAMPLES = 480 // 80 ms at 6 kHz
internal const val HALF_SAMPLES = 240 // 40 ms at 6 kHz
internal const val FFT_N = 512
internal const val FFT_M = FFT_N / 2
internal const val FIRST_BIN = 50
internal const val N_BINS = 150

/// Quarter-wave sine table (`0..=1024` covering `0..=PI/2` of a 4096-step circle) in Q15.
private val SIN_QTR = IntArray(1025) { i ->
    (sin(i * (PI / 2) / 1024.0) * 32767.0 + 0.5).toInt()
}

/// Fast sine lookup for a 12-bit angle `k` (`0..4096` = `0..2π`), Q15.
private fun sin4096(k: Int): Int {
    val idx = k and 4095
    return when (idx shr 10) {
        0 -> SIN_QTR[idx]
        1 -> SIN_QTR[2048 - idx]
        2 -> -SIN_QTR[idx - 2048]
        else -> -SIN_QTR[4096 - idx]
    }
}

/// `(cos, sin)` in Q15 for a 12-bit angle `k`.
private fun cosSin(k: Int): Pair<Int, Int> = sin4096((k + 1024) and 4095) to sin4096(k)

/// Windowed-sinc linear-phase lowpass FIR tap designer in Q15 (Blackman window, unity DC gain).
/// `cutoff` is normalized frequency `fc / fs`.
internal fun lowpassTaps(cutoff: Double, n: Int = 31): IntArray {
    val f = DoubleArray(n)
    val mid = (n - 1) * 0.5
    var sum = 0.0
    for (i in 0 until n) {
        val d = i - mid
        val sinc = if (d == 0.0) 2.0 * cutoff else sin(2.0 * PI * cutoff * d) / (PI * d)
        val a = 2.0 * PI * i / (n - 1)
        val win = 0.42 - 0.5 * cos(a) + 0.08 * cos(2.0 * a)
        f[i] = sinc * win
        sum += f[i]
    }
    return IntArray(n) { i ->
        val q = f[i] / sum * 32767.0
        if (q >= 0.0) (q + 0.5).toInt() else (q - 0.5).toInt()
    }
}

/// Symmetric-folded FIR decimator (`n` taps, `n` odd). Emits one output every `factor` inputs.
internal class Decimator(private val taps: IntArray) {
    private val n = taps.size
    private val half = n / 2
    private val buf = IntArray(n)
    private var pos = 0
    private var phase = 0

    fun reset() {
        buf.fill(0)
        pos = 0
        phase = 0
    }

    /** Push one input sample; returns the filtered output every `factor` inputs, else null. */
    fun push(x: Int, factor: Int = DECIM_FACTOR): Int? {
        buf[pos] = x
        pos++
        if (pos == n) pos = 0
        phase++
        if (phase < factor) return null
        phase = 0
        var acc = 0L
        var idxLo = if (pos == 0) n - 1 else pos - 1
        var idxHi = pos
        for (k in 0 until half) {
            val pair = buf[idxLo] + buf[idxHi]
            acc += pair.toLong() * taps[k]
            idxLo = if (idxLo == 0) n - 1 else idxLo - 1
            idxHi = if (idxHi + 1 == n) 0 else idxHi + 1
        }
        if (n % 2 == 1) acc += buf[idxLo].toLong() * taps[half]
        return ((acc + 16_384) shr 15).coerceIn(-32768, 32767).toInt()
    }
}

/// In-place block-floating-point radix-2 DIT complex FFT on interleaved `[re0, im0, ...]` of length `2 * m`.
/// Returns the total right-shift exponent.
internal fun cfft(z: IntArray, m: Int): Int {
    if (m <= 1) return 0
    val log2m = Integer.numberOfTrailingZeros(m)
    for (i in 0 until m) {
        val j = Integer.reverse(i) ushr (32 - log2m)
        if (j > i) {
            var t = z[2 * i]; z[2 * i] = z[2 * j]; z[2 * j] = t
            t = z[2 * i + 1]; z[2 * i + 1] = z[2 * j + 1]; z[2 * j + 1] = t
        }
    }
    var shift = 0
    var half = 1
    while (half < m) {
        val step = half shl 1
        var maxAbs = 0
        for (v in z) { val a = abs(v); if (a > maxAbs) maxAbs = a }
        val scale = if (half == 1) {
            if (maxAbs > 16_383) 1 else 0
        } else if (maxAbs > 27_144) 2 else if (maxAbs > 13_572) 1 else 0
        shift += scale
        val angStep = 4096 / step
        for (k in 0 until half) {
            val (wr, wiPos) = cosSin(k * angStep)
            val wi = -wiPos
            var base = 0
            while (base < m) {
                val ia = 2 * (base + k)
                val ib = 2 * (base + k + half)
                val ar = z[ia] shr scale
                val ai = z[ia + 1] shr scale
                val br = z[ib] shr scale
                val bi = z[ib + 1] shr scale
                val tr = (br * wr - bi * wi + 16_384) shr 15
                val ti = (br * wi + bi * wr + 16_384) shr 15
                z[ia] = (ar + tr).coerceIn(-32768, 32767)
                z[ia + 1] = (ai + ti).coerceIn(-32768, 32767)
                z[ib] = (ar - tr).coerceIn(-32768, 32767)
                z[ib + 1] = (ai - ti).coerceIn(-32768, 32767)
                base += step
            }
        }
        half = step
    }
    return shift
}

/// Unpack real-input FFT bin power `|X[k]|^2` from a half-size complex FFT. Calls `cb(bin, power)`.
internal fun realPower(z: IntArray, m: Int, firstBin: Int, step: Int, count: Int, cb: (Int, Long) -> Unit) {
    val angPerBin = 4096 / (2 * m)
    var k = firstBin
    for (i in 0 until count) {
        val pwr = if (k == 0) {
            val dc = z[0].toLong() + z[1].toLong()
            dc * dc
        } else if (k == m) {
            val nyq = z[0].toLong() - z[1].toLong()
            nyq * nyq
        } else {
            val km = m - k
            val zr = z[2 * k]
            val zi = z[2 * k + 1]
            val cr = z[2 * km]
            val ci = z[2 * km + 1]
            val er = (zr + cr) shr 1
            val ei = (zi - ci) shr 1
            val or_ = (zi + ci) shr 1
            val oi = (cr - zr) shr 1
            val (wr, wiPos) = cosSin(k * angPerBin)
            val wi = -wiPos
            val tr = (or_ * wr - oi * wi + 16_384) shr 15
            val ti = (or_ * wi + oi * wr + 16_384) shr 15
            val xr = er + tr
            val xi = ei + ti
            xr.toLong() * xr + xi.toLong() * xi
        }
        cb(k, pwr)
        k += step
    }
}

/// 64-entry `const` LUT of `256 * log2(1 + i/64)`.
private val LOG2_LUT = IntArray(65) { i ->
    val y = 1.0 + i / 64.0
    (ln(y) / ln(2.0) * 256.0 + 0.5).toInt()
}

/// Fast fixed-point `256 * log2(x)` (Q8).
internal fun log2Q8(x: Long): Int {
    if (x <= 1) return 0
    val exp = 63 - java.lang.Long.numberOfLeadingZeros(x)
    val norm = x shl (63 - exp)
    val idx = ((norm shr 57) and 63).toInt()
    val frac = ((norm shr 49) and 255).toInt()
    val y0 = LOG2_LUT[idx]
    val y1 = LOG2_LUT[idx + 1]
    val mant = y0 + (((y1 - y0) * frac + 128) shr 8)
    return (exp shl 8) + mant
}

/// 480-sample Hann window in Q15.
internal val HANN_480 = IntArray(SYM_SAMPLES) { n ->
    val v = 0.5 * (1.0 - cos(2.0 * PI * n / SYM_SAMPLES))
    (v * 32767.0 + 0.5).toInt().coerceAtMost(32767)
}

/// `2^(k/8) * 256` for `k = 0..8`, used to reconstruct linear power from a `1/8`-octave log byte.
internal val EXP8 = intArrayOf(256, 279, 304, 332, 362, 395, 431, 470)

/// Reconstruct scaled linear power from a quantized `1/8`-octave log-power byte.
internal fun linPower(lp: Int): Long {
    val oct = (lp shr 3).coerceAtMost(31)
    val frac = lp and 7
    return EXP8[frac].toLong() shl oct
}

/// Compute the 150 log-power bins (`586..2,344 Hz`) of the current 480-sample window.
internal fun computeBins(ring: IntArray, oldest: Int): ByteArray {
    val z = IntArray(FFT_N)
    var idx = oldest
    for (n in 0 until SYM_SAMPLES) {
        val s = ring[idx]
        idx = if (idx + 1 == SYM_SAMPLES) 0 else idx + 1
        z[n] = (s * HANN_480[n] + 16_384) shr 15
    }
    val shift = cfft(z, FFT_M)
    val out = ByteArray(N_BINS)
    var i = 0
    realPower(z, FFT_M, FIRST_BIN, 1, N_BINS) { _, pwr ->
        val lp = (log2Q8(pwr.coerceAtLeast(1L)) + ((2 * shift - 13) shl 8)) shr 5
        out[i] = lp.coerceIn(0, 255).toByte()
        i++
    }
    return out
}

/// Rectangular 480-sample Goertzel tone energy at `freqHz` over `pcm` starting at `start`.
internal fun goertzelEnergy(pcm: IntArray, start: Int, freqHz: Double): Double {
    val w = 2.0 * PI * freqHz / PROC_RATE_HZ
    val c2 = 2.0 * cos(w)
    var s1 = 0.0
    var s2 = 0.0
    var idx = start
    for (i in 0 until SYM_SAMPLES) {
        val s0 = pcm[idx] + c2 * s1 - s2
        s2 = s1
        s1 = s0
        idx++
    }
    val e = s1 * s1 + s2 * s2 - c2 * s1 * s2
    return if (e > 1.0) e else 1.0
}
