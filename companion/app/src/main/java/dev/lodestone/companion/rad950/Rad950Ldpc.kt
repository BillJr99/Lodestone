// SPDX-License-Identifier: MIT
// Copyright (c) 2018 Kārlis Goba
// Copyright (c) 2026 RAD950-Mode Contributors
// RAD950 (184, 78) PEG LDPC decoder, ported from the radio's host decoder
// (digimodes/urad950/src/ldpc.rs, MIT, Copyright (c) 2018 Kārlis Goba; see THIRD-PARTY-LICENSES.md).
package dev.lodestone.companion.rad950

import kotlin.math.abs

internal const val K_BITS = 78
internal const val M_CHECKS = 106
internal const val N_BITS = K_BITS + M_CHECKS // 184
private const val MID_ROW = M_CHECKS / 2 // 53
internal const val N_EDGES = K_BITS * 4 + 3 + (M_CHECKS - 1) * 2 // 525

/// Row indices (`0..106`) of the four `1`s in each systematic message column `0..78` (PEG, seed 1).
internal val MSG_ROWS: Array<IntArray> = arrayOf(
    intArrayOf(17, 44, 79, 97), intArrayOf(6, 31, 66, 89), intArrayOf(28, 48, 59, 73), intArrayOf(11, 38, 56, 84),
    intArrayOf(24, 40, 91, 102), intArrayOf(4, 14, 22, 50), intArrayOf(61, 69, 81, 92), intArrayOf(2, 36, 64, 77),
    intArrayOf(8, 41, 52, 75), intArrayOf(13, 33, 70, 99), intArrayOf(27, 87, 96, 105), intArrayOf(3, 10, 46, 93),
    intArrayOf(19, 74, 83, 100), intArrayOf(34, 42, 58, 94), intArrayOf(16, 29, 39, 68), intArrayOf(21, 32, 62, 86),
    intArrayOf(23, 54, 65, 72), intArrayOf(49, 67, 78, 103), intArrayOf(7, 12, 63, 104), intArrayOf(47, 55, 90, 98),
    intArrayOf(5, 37, 95, 101), intArrayOf(15, 35, 82, 88), intArrayOf(1, 25, 30, 57), intArrayOf(43, 51, 71, 85),
    intArrayOf(20, 57, 76, 80), intArrayOf(0, 9, 18, 60), intArrayOf(26, 45, 49, 70), intArrayOf(20, 46, 53, 102),
    intArrayOf(62, 67, 83, 94), intArrayOf(0, 33, 39, 101), intArrayOf(4, 27, 34, 55), intArrayOf(13, 28, 66, 76),
    intArrayOf(12, 17, 54, 92), intArrayOf(30, 37, 47, 51), intArrayOf(11, 15, 32, 52), intArrayOf(7, 24, 35, 48),
    intArrayOf(64, 68, 71, 90), intArrayOf(2, 6, 60, 85), intArrayOf(40, 65, 79, 86), intArrayOf(10, 23, 29, 99),
    intArrayOf(21, 41, 81, 96), intArrayOf(3, 58, 91, 97), intArrayOf(16, 25, 42, 61), intArrayOf(8, 26, 84, 98),
    intArrayOf(1, 72, 88, 103), intArrayOf(5, 44, 77, 105), intArrayOf(19, 22, 38, 59), intArrayOf(9, 31, 45, 63),
    intArrayOf(18, 56, 75, 93), intArrayOf(43, 74, 80, 104), intArrayOf(50, 69, 73, 95), intArrayOf(14, 78, 87, 100),
    intArrayOf(36, 53, 89, 97), intArrayOf(25, 38, 44, 82), intArrayOf(12, 30, 73, 86), intArrayOf(9, 27, 68, 82),
    intArrayOf(59, 63, 88, 98), intArrayOf(2, 47, 70, 75), intArrayOf(4, 29, 36, 62), intArrayOf(33, 43, 65, 96),
    intArrayOf(14, 26, 58, 72), intArrayOf(17, 52, 67, 101), intArrayOf(32, 48, 92, 105), intArrayOf(7, 18, 42, 50),
    intArrayOf(16, 37, 66, 104), intArrayOf(21, 60, 78, 90), intArrayOf(31, 41, 54, 100), intArrayOf(11, 34, 45, 80),
    intArrayOf(10, 69, 79, 83), intArrayOf(1, 13, 55, 81), intArrayOf(8, 28, 71, 102), intArrayOf(5, 23, 61, 74),
    intArrayOf(39, 51, 77, 94), intArrayOf(24, 76, 84, 87), intArrayOf(40, 56, 89, 99), intArrayOf(15, 49, 57, 64),
    intArrayOf(3, 19, 95, 103), intArrayOf(0, 22, 66, 91),
)

private class CheckGraph(val offsets: IntArray, val cols: ByteArray)

private val GRAPH: CheckGraph = buildGraph()

private fun buildGraph(): CheckGraph {
    val counts = IntArray(M_CHECKS)
    for (c in 0 until K_BITS) for (k in 0 until 4) counts[MSG_ROWS[c][k]]++
    counts[0]++
    counts[MID_ROW]++
    counts[M_CHECKS - 1]++
    for (p in 1 until M_CHECKS) { counts[p - 1]++; counts[p]++ }
    val offsets = IntArray(M_CHECKS + 1)
    for (r in 0 until M_CHECKS) offsets[r + 1] = offsets[r] + counts[r]
    val cols = ByteArray(N_EDGES)
    val cur = offsets.copyOf()
    for (c in 0 until K_BITS) {
        for (k in 0 until 4) {
            val row = MSG_ROWS[c][k]
            cols[cur[row]++] = c.toByte()
        }
    }
    for (row in intArrayOf(0, MID_ROW, M_CHECKS - 1)) cols[cur[row]++] = K_BITS.toByte()
    for (p in 1 until M_CHECKS) {
        val col = (K_BITS + p).toByte()
        val r0 = p - 1
        val r1 = p
        cols[cur[r0]++] = col
        cols[cur[r1]++] = col
    }
    return CheckGraph(offsets, cols)
}

/// True when all 106 parity equations hold for `cw`.
internal fun checkSyndrome(cw: ByteArray): Boolean {
    for (r in 0 until M_CHECKS) {
        var x = 0
        for (e in GRAPH.offsets[r] until GRAPH.offsets[r + 1]) x = x xor (cw[GRAPH.cols[e].toInt() and 0xFF].toInt() and 1)
        if (x != 0) return false
    }
    return true
}

/// Normalized min-sum belief propagation (`llr > 0` favors bit 0). Returns the 78 systematic bits
/// once every parity check is satisfied, else null.
internal fun decodeBp(llr: ByteArray, maxIter: Int): ByteArray? {
    val post = IntArray(N_BITS) { llr[it].toInt() }
    val c2v = IntArray(N_EDGES)
    for (iter in 0 until maxIter) {
        val hard = ByteArray(N_BITS) { i -> if (post[i] < 0) 1 else 0 }
        if (checkSyndrome(hard)) return hard.copyOf(K_BITS)
        for (r in 0 until M_CHECKS) {
            val start = GRAPH.offsets[r]
            val end = GRAPH.offsets[r + 1]
            val deg = end - start
            var signNeg = 0
            var min1 = Int.MAX_VALUE
            var min2 = Int.MAX_VALUE
            var min1Idx = 0
            val v2c = IntArray(8)
            for (idx in 0 until deg) {
                val e = start + idx
                val col = GRAPH.cols[e].toInt() and 0xFF
                val m = post[col] - c2v[e]
                v2c[idx] = m
                if (m < 0) signNeg = signNeg xor 1
                val am = abs(m)
                if (am < min1) { min2 = min1; min1 = am; min1Idx = idx } else if (am < min2) { min2 = am }
            }
            for (idx in 0 until deg) {
                val e = start + idx
                val col = GRAPH.cols[e].toInt() and 0xFF
                val neg = signNeg xor (if (v2c[idx] < 0) 1 else 0)
                val rawMag = if (idx == min1Idx) min2 else min1
                val mag = ((rawMag * 3 + 2) shr 2).coerceAtMost(96)
                val newC2v = if (neg != 0) -mag else mag
                post[col] = (post[col] + (newC2v - c2v[e])).coerceIn(-2048, 2047)
                c2v[e] = newC2v
            }
        }
    }
    val hard = ByteArray(N_BITS) { i -> if (post[i] < 0) 1 else 0 }
    return if (checkSyndrome(hard)) hard.copyOf(K_BITS) else null
}
