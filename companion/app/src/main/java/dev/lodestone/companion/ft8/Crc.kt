// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

internal fun crc14(bytes: ByteArray, bitCount: Int): Int {
    var remainder = 0
    for (bit in 0 until bitCount) {
        if (bit % 8 == 0) remainder = remainder xor ((bytes[bit / 8].toInt() and 255) shl 6)
        val polynomial = if (remainder and 0x2000 != 0) 0x2757 else 0
        remainder = (remainder shl 1) xor polynomial
    }
    return remainder and 0x3fff
}
