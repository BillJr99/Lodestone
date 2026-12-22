// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

private const val TOKENS = 2_063_592
private const val HASH_SPACE = 4_194_304
private const val GRID_SPACE = 32_400

internal fun unpackMessage(bytes: ByteArray, calls: CallsignTable): String? {
    fun field(start: Int, width: Int): Long {
        var value = 0L
        for (bit in start until start + width) {
            value = (value shl 1) or ((bytes[bit / 8].toInt() ushr (7 - bit % 8)) and 1).toLong()
        }
        return value
    }

    return when (val type = field(74, 3).toInt()) {
        1, 2 -> {
            val first = unpackCall(field(0, 28).toInt(), field(28, 1) != 0L, type, calls) ?: return null
            val second = unpackCall(field(29, 28).toInt(), field(57, 1) != 0L, type, calls) ?: return null
            val extra = unpackGrid(field(59, 15).toInt(), field(58, 1) != 0L)
            listOf(first, second, extra).filter(String::isNotEmpty).joinToString(" ")
        }
        4 -> {
            var value = field(12, 58)
            val decoded = CharArray(11)
            for (digit in decoded.indices.reversed()) {
                decoded[digit] = CALL_CHARACTERS[(value % 38).toInt()]
                value /= 38
            }
            val call = decoded.concatToString().trim()
            // Nonstandard callsign message decoding originated with KD8CEC in ft8_lib.
            calls.remember(call)
            val hashed = calls.lookup(field(0, 12).toInt(), 12)
            val flip = field(70, 1) != 0L
            val from = if (flip) hashed else call
            if (field(73, 1) != 0L) {
                "CQ $from"
            } else {
                val to = if (flip) call else hashed
                val report = listOf("", "RRR", "RR73", "73")[field(71, 2).toInt()]
                listOf(to, from, report).filter(String::isNotEmpty).joinToString(" ")
            }
        }
        0 -> {
            val data = IntArray(9)
            var carry = 0
            for (index in data.indices) {
                val raw = bytes[index].toInt() and 255
                data[index] = (carry shl 7) or (raw ushr 1)
                carry = raw and 1
            }
            when (field(71, 3).toInt()) {
                0 -> {
                    val output = CharArray(13)
                    for (index in output.indices.reversed()) {
                        var remainder = 0
                        for (digit in data.indices) {
                            val value = (remainder shl 8) or data[digit]
                            data[digit] = value / 42
                            remainder = value % 42
                        }
                        output[index] = FREE_TEXT_CHARACTERS[remainder]
                    }
                    output.concatToString().trim()
                }
                5 -> buildString {
                    val hex = "0123456789ABCDEF"
                    for (value in data) {
                        append(hex[value ushr 4])
                        append(hex[value and 15])
                    }
                }
                else -> null
            }
        }
        else -> null
    }
}

private fun unpackCall(number: Int, suffix: Boolean, type: Int, calls: CallsignTable): String? {
    if (number < TOKENS) {
        return when (number) {
            0 -> "DE"
            1 -> "QRZ"
            2 -> "CQ"
            in 3..1002 -> "CQ " + (number - 3).toString().padStart(3, '0')
            in 1003..532443 -> {
                var value = number - 1003
                val modifier = CharArray(4)
                for (i in modifier.indices.reversed()) {
                    modifier[i] = (" " + LETTERS)[value % 27]
                    value /= 27
                }
                "CQ " + modifier.concatToString().trimStart()
            }
            else -> null
        }
    }
    val token = number - TOKENS
    if (token < HASH_SPACE) return calls.lookup(token, 22)

    var value = token - HASH_SPACE
    val base = CharArray(6)
    for (i in 5 downTo 3) {
        base[i] = (" " + LETTERS)[value % 27]
        value /= 27
    }
    base[2] = DIGITS[value % 10]
    value /= 10
    base[1] = ALPHANUMERIC[value % 36]
    value /= 36
    base[0] = (" " + ALPHANUMERIC)[value % 37]
    val raw = base.concatToString()
    var call = when {
        raw.startsWith("3D0") && raw[3] != ' ' -> "3DA0" + raw.substring(3).trim()
        raw[0] == 'Q' && raw[1] in 'A'..'Z' -> "3X" + raw.substring(1).trim()
        else -> raw.trim()
    }
    if (call.length < 3) return null
    if (suffix) call += if (type == 1) "/R" else "/P"
    calls.remember(call)
    return call
}

private fun unpackGrid(grid: Int, reply: Boolean): String {
    if (grid <= GRID_SPACE) return buildString {
        if (reply) append("R ")
        append('A' + (grid / 1800 % 18))
        append('A' + (grid / 100 % 18))
        append('0' + (grid / 10 % 10))
        append('0' + (grid % 10))
    }
    return when (val report = grid - GRID_SPACE) {
        1 -> ""
        2 -> "RRR"
        3 -> "RR73"
        4 -> "73"
        else -> buildString {
            if (reply) append('R')
            val strength = report - 35
            append(if (strength < 0) '-' else '+')
            val magnitude = kotlin.math.abs(strength)
            append('0' + magnitude / 10)
            append('0' + magnitude % 10)
        }
    }
}
