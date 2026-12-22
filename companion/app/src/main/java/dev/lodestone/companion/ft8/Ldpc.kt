// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

/** Belief propagation on the (174, 91) FT8/FT4 parity matrix. */
internal fun decodeParity(likelihood: FloatArray): ByteArray? {
    val toBit = FloatArray(BITS_PER_CODEWORD * 3)
    val toCheck = FloatArray(checkBits.size * 7)
    val decisions = IntArray(BITS_PER_CODEWORD)

    repeat(25) {
        var ones = 0
        for (bit in decisions.indices) {
            val base = bit * 3
            decisions[bit] = if (likelihood[bit] + toBit[base] + toBit[base + 1] + toBit[base + 2] > 0) 1 else 0
            ones += decisions[bit]
        }
        // The all-zero word passes the parity matrix but is not a message.
        if (ones == 0) return null

        var valid = true
        for (row in checkBits) {
            var parity = 0
            for (bit in row) parity = parity xor decisions[bit]
            if (parity != 0) {
                valid = false
                break
            }
        }
        if (valid) {
            val bytes = ByteArray((BITS_WITH_CRC + 7) / 8)
            for (bit in 0 until BITS_WITH_CRC) {
                if (decisions[bit] == 1) {
                    val index = bit / 8
                    bytes[index] = (bytes[index].toInt() or (128 ushr (bit % 8))).toByte()
                }
            }
            return bytes
        }

        for ((check, row) in checkBits.withIndex()) {
            for ((edge, bit) in row.withIndex()) {
                var sum = likelihood[bit]
                for ((index, other) in bitChecks[bit].withIndex()) {
                    if (other != check) sum += toBit[bit * 3 + index]
                }
                toCheck[check * 7 + edge] = fastTanh(-sum / 2)
            }
        }
        for ((bit, checks) in bitChecks.withIndex()) {
            for ((index, check) in checks.withIndex()) {
                var product = 1f
                for ((edge, other) in checkBits[check].withIndex()) {
                    if (other != bit) product *= toCheck[check * 7 + edge]
                }
                toBit[bit * 3 + index] = -2 * fastAtanh(product)
            }
        }
    }
    return null
}

private fun fastTanh(x: Float): Float {
    if (x < -4.97f) return -1f
    if (x > 4.97f) return 1f
    val x2 = x * x
    return x * (945f + x2 * (105f + x2)) / (945f + x2 * (420f + x2 * 15f))
}

private fun fastAtanh(x: Float): Float {
    val x2 = x * x
    return x * (945f + x2 * (-735f + x2 * 64f)) / (945f + x2 * (-1050f + x2 * 225f))
}
