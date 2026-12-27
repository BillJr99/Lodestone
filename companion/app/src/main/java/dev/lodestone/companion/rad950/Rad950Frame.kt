// SPDX-License-Identifier: MIT
// Copyright (c) 2018 Kārlis Goba
// Copyright (c) 2026 RAD950-Mode Contributors
// RAD950 64-bit CQ/RX frame codec, ported from the radio's host decoder
// (digimodes/urad950/src/frame.rs, MIT, Copyright (c) 2018 Kārlis Goba; see THIRD-PARTY-LICENSES.md).
package dev.lodestone.companion.rad950

/** A decoded RAD950 frame with the display fields already unpacked. */
data class Rad950FrameInfo(
    val payload64: Long,
    val isRx: Boolean,
    val sender: String,
    val recipient: String?,
    val grid: String?,
    val reportSnrDb: Int?,
    val txPwr: Int?,
    val ack: Boolean,
)

/// CRC-14 generator polynomial (0x2757).
private const val CRC14_POLY = 0x2757
private const val EXT_MARKER_BITS = 0x3F

/// CRC-14 over a 64-bit MSB-first word, init 0x3FFF.
internal fun crc14(w: Long): Int {
    var reg = 0x3FFF
    for (i in 0 until 64) {
        val bit = ((w shr (63 - i)) and 1).toInt()
        val top = (reg shr 13) and 1
        reg = (reg shl 1) and 0x3FFF
        if ((bit xor top) != 0) reg = reg xor CRC14_POLY
    }
    return reg
}

private fun decodeCallsign(raw: Long): String? {
    if (raw > 37L * 36 * 10 * 27 * 27 * 27 - 1) return null
    var v = raw
    val c5 = (v % 27).toInt(); v /= 27
    val c4 = (v % 27).toInt(); v /= 27
    val c3 = (v % 27).toInt(); v /= 27
    val c2 = (v % 10).toInt(); v /= 10
    val c1 = (v % 36).toInt(); v /= 36
    val c0 = v.toInt()
    val chars = charArrayOf(
        if (c0 == 0) ' ' else if (c0 <= 26) 'A' + (c0 - 1) else '0' + (c0 - 27),
        if (c1 <= 25) 'A' + c1 else '0' + (c1 - 26),
        '0' + c2,
        if (c3 == 0) ' ' else 'A' + (c3 - 1),
        if (c4 == 0) ' ' else 'A' + (c4 - 1),
        if (c5 == 0) ' ' else 'A' + (c5 - 1),
    )
    val s = chars.joinToString("").trim()
    return s
}

private fun decodeGrid4(v: Int): String? {
    if (v > 32_399) return null
    val d1 = v % 10
    val d0 = (v / 10) % 10
    val f1 = (v / 100) % 18
    val f0 = v / 1800
    return "${('A' + f0)}${('A' + f1)}${('0' + d0)}${('0' + d1)}"
}

private fun decodeSnrDb(code: Int): Int = (code and 0x1F) - 24

/// Unpack a 64-bit payload into display fields, or null when it is not a legacy CQ/RX frame.
internal fun unpackFrame(payload64: Long): Rad950FrameInfo? {
    val typ = (payload64 shr 63) and 1
    if (typ == 1L && ((payload64 shr 57) and 0x3F) == EXT_MARKER_BITS.toLong()) return null
    val sRaw = (payload64 shr 35) and 0x0FFF_FFFFL
    val sender = decodeCallsign(sRaw) ?: return null
    if (typ == 0L) {
        val grid4 = ((payload64 shr 20) and 0x7FFF).toInt()
        val txPwr = ((payload64 shr 16) and 0x0F).toInt()
        return Rad950FrameInfo(payload64, false, sender, null, decodeGrid4(grid4), null, txPwr, false)
    }
    val rRaw = (payload64 shr 7) and 0x0FFF_FFFFL
    val recipient = decodeCallsign(rRaw) ?: return null
    val snrDb = decodeSnrDb(((payload64 shr 2) and 0x1F).toInt())
    val ack = ((payload64 shr 1) and 1) == 1L
    return Rad950FrameInfo(payload64, true, sender, recipient, null, snrDb, null, ack)
}

/// Verify CRC-14 and unpack 78 systematic bits into display fields.
internal fun frameFromBits78(bits: ByteArray): Rad950FrameInfo? {
    var w = 0L
    for (i in 0 until 64) w = (w shl 1) or (bits[i].toLong() and 1)
    var rxCrc = 0
    for (i in 0 until 14) rxCrc = (rxCrc shl 1) or (bits[64 + i].toInt() and 1)
    if (crc14(w) != rxCrc) return null
    return unpackFrame(w)
}
