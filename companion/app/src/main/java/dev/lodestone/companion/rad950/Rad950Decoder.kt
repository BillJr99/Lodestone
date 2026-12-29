// SPDX-License-Identifier: MIT
// Copyright (c) 2018 Kārlis Goba
// Copyright (c) 2026 RAD950-Mode Contributors
// RAD950 streaming audio decoder, ported from the radio's host decoder
// (digimodes/urad950/src/rx.rs, MIT, Copyright (c) 2018 Kārlis Goba; see THIRD-PARTY-LICENSES.md).
//
// The phone hears the radio's speaker through its microphone or a USB-C audio adapter, so the
// receive path is the same 24 kHz 4-FSK signal the radio's own decoder consumes. Nothing is
// stored: a slot is decoded in memory and only the decoded frames are kept.
package dev.lodestone.companion.rad950

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

enum class Rad950Mode { Slot10s, Minute60s }

/** One decoded RAD950 frame with the physical-layer metadata the host decoder reports. */
data class Rad950Frame(
    val payload64: Long,
    val isRx: Boolean,
    val slotUtcS: Long,
    val audioHz: Int,
    val timeOffsetMs: Int,
    val snrDb: Int,
    val mode: Rad950Mode,
    val sender: String,
    val recipient: String?,
    val grid: String?,
    val reportSnrDb: Int?,
    val ack: Boolean,
    val txPwr: Int?,
)

internal const val N_SYMBOLS = 110
internal const val N_DATA_SYMS = 92
internal const val MAX_TRACKS = 8
internal const val MAX_DECODED = 8
internal const val LDPC_MAX_ITER = 35
internal const val RING_SYMS = 32
internal const val MIN_START_SYM = 1
internal const val NOMINAL_START_SYM = 5
internal const val MAX_START_SYM = 9
internal const val ACQUIRE_AT_SYM = MAX_START_SYM + 23 // 32

/** Optimal balanced non-repeating 4-ary sync sequences (`S0 @ 0..6`, `S1 @ 18..24`, `S2 @ 104..110`). */
internal val S0 = intArrayOf(0, 3, 0, 1, 3, 2)
internal val S1 = intArrayOf(3, 0, 3, 2, 0, 1)
internal val S2 = intArrayOf(3, 1, 0, 2, 3, 0)

internal const val INTERLEAVE_STRIDE = 37
internal fun interleaveIdx(codeBit: Int): Int = (codeBit * INTERLEAVE_STRIDE) % N_BITS

/** Map data symbol index `d in 0..92` to frame symbol index `0..110`. */
internal fun dataSymPos(d: Int): Int = if (d < 12) 6 + d else 24 + (d - 12)

/** Lowest-tone offsets in half-bin units for the four tones. */
private fun toneQOff(spacingHz: Int = 50): IntArray {
    val out = IntArray(4)
    for (t in 0 until 4) {
        out[t] = (t * spacingHz * FFT_N + PROC_RATE_HZ / 4) / (PROC_RATE_HZ / 2)
    }
    return out
}

private class Track {
    var active = false
    var startSym = 0
    var phase = 0
    var dtQ4 = 0
    var q0 = 0
    var dfQ2 = 0
    var onPwrSum = 0L
    var offPwrSum = 0L
}

/// Local receive decoder. Each call decodes one 10 s, 24 kHz slot (240,000 mono samples).
class Rad950Decoder(private val spacingHz: Int = 50) {
    private val toneQOff = toneQOff(spacingHz)
    private val decimTaps = lowpassTaps(2500.0 / INPUT_RATE_HZ)

    /** Decode one 10 s slot of 24 kHz mono PCM. `slotUtcS` labels the slot for display. */
    fun decodeSlot(samples: ShortArray, slotUtcS: Long = 0L, mode: Rad950Mode = Rad950Mode.Slot10s): List<Rad950Frame> {
        val pcm = decimate(samples)
        val bins = spectrogram(pcm)
        val tracks = acquire(bins)
        val out = ArrayList<Rad950Frame>()
        val seen = HashSet<Long>()
        for (tr in tracks) {
            if (!tr.active || out.size >= MAX_DECODED) continue
            val info = decodeTrack(tr, pcm) ?: continue
            if (!seen.add(info.payload64)) continue
            out.add(
                Rad950Frame(
                    payload64 = info.payload64,
                    isRx = info.isRx,
                    slotUtcS = slotUtcS,
                    audioHz = trackAudioHz(tr),
                    timeOffsetMs = (tr.startSym - NOMINAL_START_SYM) * 80 + tr.phase * 40,
                    snrDb = estimateSnr2500Db(tr.onPwrSum, tr.offPwrSum),
                    mode = mode,
                    sender = info.sender,
                    recipient = info.recipient,
                    grid = info.grid,
                    reportSnrDb = info.reportSnrDb,
                    ack = info.ack,
                    txPwr = info.txPwr,
                )
            )
        }
        return out
    }

    private fun decimate(samples: ShortArray): IntArray {
        val dec = Decimator(decimTaps)
        val out = IntArray(samples.size / DECIM_FACTOR)
        var n = 0
        for (s in samples) {
            val y = dec.push(s.toInt()) ?: continue
            if (n < out.size) out[n++] = y
        }
        return out.copyOf(n)
    }

    /** Log-power spectrogram, one 150-bin column per 40 ms half-symbol. */
    private fun spectrogram(pcm: IntArray): ArrayList<ByteArray> {
        val bins = ArrayList<ByteArray>()
        val ring = IntArray(SYM_SAMPLES)
        var pos = 0
        var count = 0L
        for (x in pcm) {
            ring[pos] = x
            pos = if (pos + 1 == SYM_SAMPLES) 0 else pos + 1
            count++
            if (count >= SYM_SAMPLES && (count - SYM_SAMPLES) % HALF_SAMPLES == 0L) {
                bins.add(computeBins(ring, pos))
            }
        }
        return bins
    }

    private fun binsAt(bins: ArrayList<ByteArray>, sym: Int, phase: Int): ByteArray {
        val h = sym * 2 + phase
        return if (h in bins.indices) bins[h] else ByteArray(N_BINS)
    }

    private fun sampleTone(bins: ByteArray, q0: Int, tone: Int): Int {
        val q = q0 + toneQOff[tone]
        val b = q shr 1
        if (b >= N_BINS) return 0
        val v0 = bins[b].toInt() and 0xFF
        return if (q and 1 == 0 || b + 1 >= N_BINS) v0 else (v0 + (bins[b + 1].toInt() and 0xFF) + 1) shr 1
    }

    private fun expandHalfBins(bins: ByteArray): IntArray {
        val h = IntArray(N_BINS * 2)
        for (b in 0 until N_BINS) {
            val v0 = bins[b].toInt() and 0xFF
            h[b * 2] = v0
            h[b * 2 + 1] = if (b + 1 < N_BINS) (v0 + (bins[b + 1].toInt() and 0xFF) + 1) shr 1 else v0
        }
        return h
    }

    private fun acquire(bins: ArrayList<ByteArray>): Array<Track> {
        val nQ = (((N_BINS - 2) * 2) - toneQOff[3] + 1).coerceAtMost(300)
        val bestScore = IntArray(nQ) { Int.MIN_VALUE + 1 }
        val bestSp = ByteArray(nQ)
        for (sym in 24..ACQUIRE_AT_SYM) {
            for (phase in 0 until 2) {
                val s = sym - 23
                acquireStep(bins, s, phase, nQ, bestScore, bestSp)
            }
        }
        return acquireFinish(bins, nQ, bestScore, bestSp)
    }

    private fun acquireStep(
        bins: ArrayList<ByteArray>,
        s: Int,
        phase: Int,
        nQ: Int,
        bestScore: IntArray,
        bestSp: ByteArray,
    ) {
        val o0 = toneQOff[0]; val o1 = toneQOff[1]; val o2 = toneQOff[2]; val o3 = toneQOff[3]
        val sp = (s shl 1) or phase
        val tile = 60
        var qBase = 0
        while (qBase < nQ) {
            val len = minOf(nQ - qBase, tile)
            val contrast = IntArray(len)
            val rawSum = IntArray(len)
            for (k in 0 until 6) {
                val row = expandHalfBins(binsAt(bins, s + k, phase))
                val w = S0[k]
                for (i in 0 until len) {
                    val q0 = qBase + i
                    val e0 = row[q0 + o0]; val e1 = row[q0 + o1]; val e2 = row[q0 + o2]; val e3 = row[q0 + o3]
                    val want = intArrayOf(e0, e1, e2, e3)[w]
                    contrast[i] += (4 * want - (e0 + e1 + e2 + e3)).coerceIn(-48, 48)
                    rawSum[i] += want
                }
            }
            for (k in 0 until 6) {
                val row = expandHalfBins(binsAt(bins, s + 18 + k, phase))
                val w = S1[k]
                for (i in 0 until len) {
                    val q0 = qBase + i
                    val e0 = row[q0 + o0]; val e1 = row[q0 + o1]; val e2 = row[q0 + o2]; val e3 = row[q0 + o3]
                    val want = intArrayOf(e0, e1, e2, e3)[w]
                    contrast[i] += (4 * want - (e0 + e1 + e2 + e3)).coerceIn(-48, 48)
                    rawSum[i] += want
                }
            }
            for (i in 0 until len) {
                val q0 = qBase + i
                val score = (contrast[i] * 8 + (rawSum[i] shr 4)).coerceIn(-32767, 32767)
                if (score > bestScore[q0]) {
                    bestScore[q0] = score
                    bestSp[q0] = sp.toByte()
                }
            }
            qBase += len
        }
    }

    private fun acquireFinish(
        bins: ArrayList<ByteArray>,
        nQ: Int,
        bestScore: IntArray,
        bestSp: ByteArray,
    ): Array<Track> {
        val tracks = Array(MAX_TRACKS) { Track() }
        var chosen = 0
        for (slot in 0 until MAX_TRACKS) {
            val minSep = if (slot < MAX_TRACKS - 2) 8 else 32
            var pickQ = -1
            var pickSc = 288
            for (q0 in 0 until nQ) {
                val sc = bestScore[q0]
                if (sc <= pickSc) continue
                if (q0 > 0 && bestScore[q0 - 1] > sc) continue
                if (q0 + 1 < nQ && bestScore[q0 + 1] >= sc) continue
                var tooClose = false
                for (prev in 0 until chosen) {
                    if (abs(tracks[prev].q0 - q0) < minSep) { tooClose = true; break }
                }
                if (!tooClose) { pickSc = sc; pickQ = q0 }
            }
            if (pickQ < 0) continue
            val sp = bestSp[pickQ].toInt() and 0xFF
            val startSym = sp shr 1
            val phase = sp and 1
            val tr = tracks[chosen]
            tr.active = true
            tr.startSym = startSym
            tr.phase = phase
            tr.q0 = pickQ
            tr.dfQ2 = refineDf(bins, startSym, phase, pickQ, nQ)
            tr.dtQ4 = refineDt(bins, startSym, phase, pickQ)
            accumulateSyncPower(bins, tr)
            chosen++
        }
        return tracks
    }

    private fun syncLogSum(bins: ArrayList<ByteArray>, s: Int, phase: Int, q: Int): Double {
        var acc = 0
        for (k in 0 until 6) acc += sampleTone(binsAt(bins, s + k, phase), q, S0[k])
        for (k in 0 until 6) acc += sampleTone(binsAt(bins, s + 18 + k, phase), q, S1[k])
        return acc.toDouble()
    }

    private fun refineDf(bins: ArrayList<ByteArray>, s: Int, phase: Int, q0: Int, nQ: Int): Int {
        if (q0 < 2 || q0 + 2 >= nQ) return 0
        val ym = syncLogSum(bins, s, phase, q0 - 2)
        val y0 = syncLogSum(bins, s, phase, q0)
        val yp = syncLogSum(bins, s, phase, q0 + 2)
        val denom = ym - 2.0 * y0 + yp
        if (denom >= -1e-3) return 0
        val deltaBins = (0.5 * (ym - yp) / denom).coerceIn(-0.5, 0.5)
        val dfHz = deltaBins * (PROC_RATE_HZ.toDouble() / FFT_N)
        val q2 = dfHz * 4.0 + if (dfHz >= 0.0) 0.5 else -0.5
        return q2.toInt().coerceIn(-24, 24)
    }

    private fun refineDt(bins: ArrayList<ByteArray>, s: Int, phase: Int, q0: Int): Int {
        val hStart = s * 2 + phase
        if (hStart < 2 || hStart > MAX_START_SYM * 2 + 1) return 0
        val hm = hStart - 1
        val hp = hStart + 1
        val tm = syncLogSum(bins, hm shr 1, hm and 1, q0)
        val t0 = syncLogSum(bins, s, phase, q0)
        val tp = syncLogSum(bins, hp shr 1, hp and 1, q0)
        val denom = tm - 2.0 * t0 + tp
        if (denom >= -1e-3) return 0
        val deltaHalf = (0.5 * (tm - tp) / denom).coerceIn(-0.5, 0.5)
        val dtSamp = deltaHalf * HALF_SAMPLES
        val q4 = dtSamp * 0.25 + if (dtSamp >= 0.0) 0.5 else -0.5
        return q4.toInt().coerceIn(-30, 30)
    }

    private fun accumulateSyncPower(bins: ArrayList<ByteArray>, tr: Track) {
        var on = 0L
        var off = 0L
        for (k in 0 until 6) {
            val b = binsAt(bins, tr.startSym + k, tr.phase)
            for (t in 0 until 4) {
                val p = linPower(sampleTone(b, tr.q0, t))
                if (t == S0[k]) on += p else off += p
            }
        }
        for (k in 0 until 6) {
            val b = binsAt(bins, tr.startSym + 18 + k, tr.phase)
            for (t in 0 until 4) {
                val p = linPower(sampleTone(b, tr.q0, t))
                if (t == S1[k]) on += p else off += p
            }
        }
        tr.onPwrSum = on
        tr.offPwrSum = off
    }

    private fun trackAudioHz(tr: Track): Int {
        val q0Hz = (2 * FIRST_BIN + tr.q0) * (PROC_RATE_HZ / 2.0) / FFT_N
        return (q0Hz + tr.dfQ2 * 0.25 + 0.5).toInt().coerceIn(0, 6000)
    }

    private fun baseFreqHz(tr: Track): Double {
        val q0Hz = (2 * FIRST_BIN + tr.q0) * (PROC_RATE_HZ / 2.0) / FFT_N
        return q0Hz + tr.dfQ2 * 0.25
    }

    private fun decodeTrack(tr: Track, pcm: IntArray): Rad950FrameInfo? {
        val dtSamp = tr.dtQ4 * 4
        val base = baseFreqHz(tr)
        val dfTone = if (toneQOff[3] == 26) 50.0 else toneQOff[3] * (PROC_RATE_HZ / (6.0 * FFT_N))
        var s2On = 0.0
        var s2Off = 0.0
        for (k in 0 until 6) {
            val h = (tr.startSym + 104 + k) * 2 + tr.phase
            val start = h * HALF_SAMPLES + dtSamp
            if (start < 0 || start + SYM_SAMPLES > pcm.size) continue
            val w = S2[k]
            for (t in 0 until 4) {
                val e = goertzelEnergy(pcm, start, base + t * dfTone)
                if (t == w) s2On += e else s2Off += e
            }
        }
        val n0 = max(s2Off / 18.0, 1.0)
        val gamma = ((s2On / 6.0) / n0 - 1.0).coerceIn(0.3, 20.0)
        val llr = ByteArray(N_BITS)
        for (d in 0 until N_DATA_SYMS) {
            val h = (tr.startSym + dataSymPos(d)) * 2 + tr.phase
            val start = h * HALF_SAMPLES + dtSamp
            if (start < 0 || start + SYM_SAMPLES > pcm.size) {
                llr[2 * d] = 0
                llr[2 * d + 1] = 0
                continue
            }
            val lp = DoubleArray(4) { t ->
                lnBesselI0(2.0 * sqrt(gamma * (goertzelEnergy(pcm, start, base + t * dfTone) / n0)))
            }
            val l0 = (logSumExp(lp[0], lp[1]) - logSumExp(lp[2], lp[3])) * 12.0
            val l1 = (logSumExp(lp[0], lp[3]) - logSumExp(lp[1], lp[2])) * 12.0
            llr[2 * d] = Math.round(l0).toInt().coerceIn(-120, 120).toByte()
            llr[2 * d + 1] = Math.round(l1).toInt().coerceIn(-120, 120).toByte()
        }
        val deinter = ByteArray(N_BITS) { llr[interleaveIdx(it)] }
        val bits = decodeBp(deinter, LDPC_MAX_ITER) ?: return null
        return frameFromBits78(bits)
    }

    private fun estimateSnr2500Db(onPwrSum: Long, offPwrSum: Long): Int {
        val n36 = max(offPwrSum, 1L)
        val sn36 = onPwrSum * 3
        val s36 = max(sn36 - n36, max(n36 shr 4, 1L))
        val diffQ8 = log2Q8(s36) - log2Q8(n36)
        val binSnrDbX10 = (diffQ8 * 301 + 1280) / 2560
        val snr2500X10 = binSnrDbX10 - 207
        val rounded = if (snr2500X10 >= 0) (snr2500X10 + 5) / 10 else (snr2500X10 - 5) / 10
        return rounded.coerceIn(-24, 20)
    }

    private fun lnBesselI0(x: Double): Double {
        if (x <= 0.0) return 0.0
        return if (x < 3.75) {
            val t = (x / 3.75) * (x / 3.75)
            val i0 = 1.0 + t * (3.5156229 + t * (3.0899424 + t * (1.2067492 + t * (0.2659732 + t * (0.0360768 + t * 0.0045813)))))
            ln(i0)
        } else {
            val t = 3.75 / x
            val p = 0.3989423 + t * (0.01328592 + t * (0.00225319 + t * (-0.00157565 + t * (0.00916281 +
                t * (-0.02057706 + t * (0.02635537 + t * (-0.01647633 + t * 0.00392377)))))))
            x + ln(max(p / sqrt(x), 1e-30))
        }
    }

    private fun logSumExp(a: Double, b: Double): Double {
        val m = max(a, b)
        val d = abs(a - b)
        return if (d > 12.0) m else m + ln(1.0 + exp(-d))
    }
}
