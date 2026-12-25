// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

private const val PAYLOAD_BYTES = 10
private const val CODEWORD_BYTES = 22
private const val TONE_COUNT = 79
private const val MAX22 = 4_194_304
private const val NTOKENS = 2_063_592
private const val MAXGRID4 = 32_400

private val ALPHANUM_SPACE = " $ALPHANUMERIC"
private val LETTERS_SPACE = " $LETTERS"

/**
 * Encodes one text message into the 79 FT8 tone numbers that carry it.
 *
 * The message is packed to 77 bits, extended with the 14-bit CRC, protected by the
 * (174, 91) LDPC code and Gray mapped onto the data symbols, with the three Costas
 * sync arrays at symbols 0, 36 and 72. Nothing here touches a radio or audio.
 */
internal fun encodeTones(input: String): IntArray {
    val payload = encodePayload(input)
    if (unpackMessage(payload, CallsignTable()) != input.trim()) {
        throw IllegalArgumentException("'$input' would not decode to the same text")
    }
    val withCrc = addCrc(payload)
    val codeword = encodeCodeword(withCrc)
    return mapTones(codeword)
}

// ---------------------------------------------------------------- payload packing

private fun encodePayload(input: String): ByteArray {
    val text = input.trim()
    if (text.isEmpty()) throw IllegalArgumentException("empty text is not a message")
    val cursor = Cursor(text)
    val callTo: String
    if (text.startsWith("CQ ")) {
        cursor.position = 3
        cursor.peekToken(12) // debug copy, as in the reference; it does not move the cursor
        callTo = if (parseCqModifier(text) >= 0) "CQ " + cursor.copyToken(9) else "CQ"
    } else {
        callTo = cursor.copyToken(12)
    }
    val callDe = cursor.copyToken(12)
    val extra = cursor.copyToken(20)

    if (cursor.rest()) {
        encodeStandard(callTo, callDe, extra)?.let { return it }
    }
    return encodeFree(text)
}

private class Cursor(val text: String) {
    var position = 0

    /** Reads one whitespace-delimited token without moving the cursor. */
    fun peekToken(length: Int): String {
        var end = position
        while (end < text.length && text[end] != ' ') end++
        val token = text.substring(position, end)
        return if (token.length <= length - 1) token else token.substring(0, length - 1)
    }

    /**
     * Copies one whitespace-delimited token, truncated to length-1 characters like the reference,
     * and skips trailing spaces.
     */
    fun copyToken(length: Int): String {
        val start = position
        var end = position
        while (end < text.length && text[end] != ' ') end++
        val token = text.substring(start, end)
        position = end
        while (position < text.length && text[position] == ' ') position++
        return if (token.length <= length - 1) token else token.substring(0, length - 1)
    }

    fun rest() = position >= text.length
}

private fun encodeStandard(callTo: String, callDe: String, extra: String): ByteArray? {
    val ipa = intArrayOf(0)
    val ipb = intArrayOf(0)
    val n28a = pack28(callTo, ipa) ?: return null
    val n28b = pack28(callDe, ipb) ?: return null

    var i3 = 1
    if (callTo.endsWith("/P") || callDe.endsWith("/P")) {
        i3 = 2
        if (callTo.endsWith("/R") || callDe.endsWith("/R")) return null
    }
    val slashDe = callDe.indexOf('/')
    val isCq = callTo == "CQ" || callTo.startsWith("CQ ")
    if (slashDe >= 2 && isCq && callDe.substring(slashDe) != "/P" && callDe.substring(slashDe) != "/R") {
        return null
    }

    val igrid4 = packGrid(extra) ?: return null
    var n29a = (n28a shl 1) or ipa[0]
    val n29b = (n28b shl 1) or ipb[0]
    if (callTo.endsWith("/R")) {
        n29a = n29a or 1
    } else if (callTo.endsWith("/P")) {
        n29a = n29a or 1
        i3 = 2
    }

    val payload = ByteArray(PAYLOAD_BYTES)
    payload[0] = (n29a shr 21).toByte()
    payload[1] = (n29a shr 13).toByte()
    payload[2] = (n29a shr 5).toByte()
    payload[3] = ((n29a shl 3) or (n29b shr 26)).toByte()
    payload[4] = (n29b shr 18).toByte()
    payload[5] = (n29b shr 10).toByte()
    payload[6] = (n29b shr 2).toByte()
    payload[7] = ((n29b shl 6) or (igrid4 shr 10)).toByte()
    payload[8] = (igrid4 shr 2).toByte()
    payload[9] = ((igrid4 shl 6) or (i3 shl 3)).toByte()
    return payload
}

private fun encodeFree(text: String): ByteArray {
    if (text.length > 13) throw IllegalArgumentException("free text is longer than 13 characters")
    val b71 = ByteArray(9)
    for (index in 0 until 13) {
        val c = if (index < text.length) text[index] else ' '
        val cid = FREE_TEXT_CHARACTERS.indexOf(c)
        if (cid < 0) throw IllegalArgumentException("character not allowed in free text: $c")
        var remainder = cid
        for (i in 8 downTo 0) {
            remainder += (b71[i].toInt() and 0xff) * 42
            b71[i] = (remainder and 0xff).toByte()
            remainder = remainder shr 8
        }
    }
    val payload = ByteArray(PAYLOAD_BYTES)
    var carry = 0
    for (i in 8 downTo 0) {
        payload[i] = (((b71[i].toInt() and 0xff) shl 1) or (carry shr 7)).toByte()
        carry = (b71[i].toInt() and 0xff) and 0x80
    }
    payload[9] = 0
    return payload
}

private fun pack28(callsign: String, ip: IntArray): Int? {
    ip[0] = 0
    when (callsign) {
        "DE" -> return 0
        "QRZ" -> return 1
        "CQ" -> return 2
    }
    if (callsign.startsWith("CQ ") && callsign.length < 8) {
        val modifier = parseCqModifier(callsign)
        if (modifier < 0) return null
        return 3 + modifier
    }

    var lengthBase = callsign.length
    if (callsign.endsWith("/P") || callsign.endsWith("/R")) {
        ip[0] = 1
        lengthBase -= 2
    }
    val base = packBasecall(callsign, lengthBase)
    if (base >= 0) return NTOKENS + MAX22 + base
    // A call that is not a standard base call would be hashed on the air and come back as
    // "<...>" or "<call>", never as the text that was typed, so it is refused.
    return null
}

private fun packBasecall(callsign: String, length: Int): Int {
    if (length <= 2) return -1
    val c6 = CharArray(6) { ' ' }
    when {
        callsign.startsWith("3DA0") && length > 4 && length <= 7 -> {
            "3D0".toCharArray().copyInto(c6, 0)
            callsign.substring(4, length).toCharArray().copyInto(c6, 3)
        }
        callsign.startsWith("3X") && callsign.length > 2 && isLetter(callsign[2]) && length <= 7 -> {
            c6[0] = 'Q'
            callsign.substring(2, length).toCharArray().copyInto(c6, 1)
        }
        isDigit(callsign[2]) && length <= 6 -> {
            callsign.substring(0, length).toCharArray().copyInto(c6, 0)
        }
        isDigit(callsign[1]) && length <= 5 -> {
            callsign.substring(0, length).toCharArray().copyInto(c6, 1)
        }
    }

    val i0 = nchar(c6[0], ALPHANUM_SPACE)
    val i1 = nchar(c6[1], ALPHANUMERIC)
    val i2 = nchar(c6[2], DIGITS)
    val i3 = nchar(c6[3], LETTERS_SPACE)
    val i4 = nchar(c6[4], LETTERS_SPACE)
    val i5 = nchar(c6[5], LETTERS_SPACE)
    if (i0 < 0 || i1 < 0 || i2 < 0 || i3 < 0 || i4 < 0 || i5 < 0) return -1

    var n = i0
    n = n * 36 + i1
    n = n * 10 + i2
    n = n * 27 + i3
    n = n * 27 + i4
    n = n * 27 + i5
    return n
}

private fun packGrid(grid4: String): Int? {
    if (grid4.isEmpty()) return MAXGRID4 + 1
    when (grid4) {
        "RRR" -> return MAXGRID4 + 2
        "RR73" -> return MAXGRID4 + 3
        "73" -> return MAXGRID4 + 4
    }
    if (isGrid(grid4)) return gridValue(grid4)
    val report = reportValue(grid4) ?: return null
    // Below -30 the field decodes as a grid or as RRR/RR73/73, not as the report that was typed.
    if (report < -30) return null
    val field = MAXGRID4 + 35 + report
    return if (grid4.startsWith("R")) field or 0x8000 else field
}

private fun isGrid(grid4: String): Boolean =
    grid4.length == 4 && grid4[0] in 'A'..'R' && grid4[1] in 'A'..'R' &&
        isDigit(grid4[2]) && isDigit(grid4[3])

private fun gridValue(grid4: String): Int {
    var value = grid4[0] - 'A'
    value = value * 18 + (grid4[1] - 'A')
    value = value * 10 + (grid4[2] - '0')
    value = value * 10 + (grid4[3] - '0')
    return value
}

private fun reportValue(grid4: String): Int? {
    val body = if (grid4.startsWith("R")) grid4.substring(1) else grid4
    if (body.length != 3) return null
    if (body[0] != '+' && body[0] != '-') return null
    if (!isDigit(body[1]) || !isDigit(body[2])) return null
    val value = (body[1] - '0') * 10 + (body[2] - '0')
    return if (body[0] == '-') -value else value
}

private fun parseCqModifier(string: String): Int {
    var digits = 0
    var letters = 0
    var m = 0
    var index = 3
    while (index < 8 && index < string.length && string[index] != ' ') {
        val c = string[index]
        when {
            isDigit(c) -> digits++
            isLetter(c) -> {
                letters++
                m = 27 * m + (c - 'A' + 1)
            }
            else -> return -1
        }
        index++
    }
    if (digits == 3 && letters == 0) return string.substring(3).takeWhile { it != ' ' }.toInt()
    if (digits == 0 && letters in 1..4) return 1000 + m
    return -1
}

private fun nchar(c: Char, table: String): Int = table.indexOf(c)
private fun isDigit(c: Char) = c in '0'..'9'
private fun isLetter(c: Char) = c in 'A'..'Z'

// ---------------------------------------------------------------- CRC and LDPC

private fun addCrc(payload: ByteArray): ByteArray {
    val a91 = ByteArray(12)
    for (i in 0 until PAYLOAD_BYTES) a91[i] = payload[i]
    a91[9] = (a91[9].toInt() and 0xF8).toByte()
    a91[10] = 0
    val checksum = crc14(a91, 82)
    a91[9] = ((a91[9].toInt() and 0xff) or (checksum shr 11)).toByte()
    a91[10] = (checksum shr 3).toByte()
    a91[11] = (checksum shl 5).toByte()
    return a91
}

private val ldpcGenerator = arrayOf(
    intArrayOf(131, 41, 206, 17, 191, 49, 234, 245, 9, 242, 127, 192),
    intArrayOf(118, 28, 38, 78, 37, 194, 89, 51, 84, 147, 19, 32),
    intArrayOf(220, 38, 89, 2, 251, 39, 124, 100, 16, 161, 189, 192),
    intArrayOf(27, 63, 65, 120, 88, 205, 45, 211, 62, 199, 246, 32),
    intArrayOf(9, 253, 164, 254, 224, 65, 149, 253, 3, 71, 131, 160),
    intArrayOf(7, 124, 204, 193, 27, 136, 115, 237, 92, 61, 72, 160),
    intArrayOf(41, 182, 42, 254, 60, 160, 54, 244, 254, 26, 157, 160),
    intArrayOf(96, 84, 250, 245, 243, 93, 150, 211, 176, 200, 195, 224),
    intArrayOf(226, 7, 152, 228, 49, 14, 237, 39, 136, 74, 233, 0),
    intArrayOf(119, 92, 156, 8, 232, 14, 38, 221, 174, 86, 49, 128),
    intArrayOf(176, 184, 17, 2, 140, 43, 249, 151, 33, 52, 135, 192),
    intArrayOf(24, 160, 201, 35, 31, 198, 10, 223, 92, 94, 163, 32),
    intArrayOf(118, 71, 30, 131, 2, 160, 114, 30, 1, 177, 43, 128),
    intArrayOf(255, 188, 203, 128, 202, 131, 65, 250, 251, 71, 178, 224),
    intArrayOf(102, 167, 42, 21, 143, 147, 37, 162, 191, 103, 23, 0),
    intArrayOf(196, 36, 54, 137, 254, 133, 177, 197, 19, 99, 161, 128),
    intArrayOf(13, 255, 115, 148, 20, 209, 161, 179, 75, 28, 39, 0),
    intArrayOf(21, 180, 136, 48, 99, 108, 139, 153, 137, 73, 114, 224),
    intArrayOf(41, 168, 156, 13, 61, 232, 29, 102, 84, 137, 176, 224),
    intArrayOf(79, 18, 111, 55, 250, 81, 203, 230, 27, 214, 185, 64),
    intArrayOf(153, 196, 114, 57, 208, 217, 125, 60, 132, 224, 148, 0),
    intArrayOf(25, 25, 183, 81, 25, 118, 86, 33, 187, 79, 30, 128),
    intArrayOf(9, 219, 18, 215, 49, 250, 238, 11, 134, 223, 107, 128),
    intArrayOf(72, 143, 195, 61, 244, 63, 189, 238, 164, 234, 251, 64),
    intArrayOf(130, 116, 35, 238, 64, 182, 117, 247, 86, 235, 95, 224),
    intArrayOf(171, 225, 151, 196, 132, 203, 116, 117, 113, 68, 169, 160),
    intArrayOf(43, 80, 14, 75, 192, 236, 90, 109, 43, 219, 221, 0),
    intArrayOf(196, 116, 170, 83, 215, 2, 24, 118, 22, 105, 54, 0),
    intArrayOf(142, 186, 26, 19, 219, 51, 144, 189, 103, 24, 206, 192),
    intArrayOf(117, 56, 68, 103, 58, 39, 120, 44, 196, 32, 18, 224),
    intArrayOf(6, 255, 131, 161, 69, 195, 112, 53, 165, 193, 38, 128),
    intArrayOf(59, 55, 65, 120, 88, 204, 45, 211, 62, 195, 246, 32),
    intArrayOf(154, 74, 90, 40, 238, 23, 202, 156, 50, 72, 66, 192),
    intArrayOf(188, 41, 244, 101, 48, 156, 151, 126, 137, 97, 10, 64),
    intArrayOf(38, 99, 174, 109, 223, 139, 92, 226, 187, 41, 72, 128),
    intArrayOf(70, 242, 49, 239, 228, 87, 3, 76, 24, 20, 65, 128),
    intArrayOf(63, 178, 206, 133, 171, 233, 176, 199, 46, 6, 251, 224),
    intArrayOf(222, 135, 72, 31, 40, 44, 21, 57, 113, 160, 162, 224),
    intArrayOf(252, 215, 204, 242, 60, 105, 250, 153, 187, 161, 65, 32),
    intArrayOf(240, 38, 20, 71, 233, 73, 12, 168, 228, 116, 206, 192),
    intArrayOf(68, 16, 17, 88, 24, 25, 111, 149, 205, 215, 1, 32),
    intArrayOf(8, 143, 195, 29, 244, 191, 189, 226, 164, 234, 251, 64),
    intArrayOf(184, 254, 241, 182, 48, 119, 41, 251, 10, 7, 140, 0),
    intArrayOf(90, 254, 167, 172, 204, 183, 123, 188, 157, 153, 169, 0),
    intArrayOf(73, 167, 1, 106, 198, 83, 246, 94, 205, 201, 7, 96),
    intArrayOf(25, 68, 208, 133, 190, 78, 125, 168, 214, 204, 125, 0),
    intArrayOf(37, 31, 98, 173, 196, 3, 47, 14, 231, 20, 0, 32),
    intArrayOf(86, 71, 31, 135, 2, 160, 114, 30, 0, 177, 43, 128),
    intArrayOf(43, 142, 73, 35, 242, 221, 81, 226, 213, 55, 250, 0),
    intArrayOf(107, 85, 10, 64, 166, 111, 71, 85, 222, 149, 194, 96),
    intArrayOf(161, 138, 210, 141, 78, 39, 254, 146, 164, 246, 200, 64),
    intArrayOf(16, 194, 229, 134, 56, 140, 184, 42, 61, 128, 117, 128),
    intArrayOf(239, 52, 164, 24, 23, 238, 2, 19, 61, 178, 235, 0),
    intArrayOf(126, 156, 12, 84, 50, 90, 156, 21, 131, 110, 0, 0),
    intArrayOf(54, 147, 229, 114, 209, 253, 228, 205, 240, 121, 232, 96),
    intArrayOf(191, 178, 206, 197, 171, 225, 176, 199, 46, 7, 251, 224),
    intArrayOf(126, 225, 130, 48, 197, 131, 204, 204, 87, 212, 176, 128),
    intArrayOf(160, 102, 203, 47, 237, 175, 201, 245, 38, 100, 18, 96),
    intArrayOf(187, 35, 114, 90, 188, 71, 204, 95, 76, 196, 205, 32),
    intArrayOf(222, 217, 219, 163, 190, 228, 12, 89, 181, 96, 155, 64),
    intArrayOf(217, 167, 1, 106, 198, 83, 230, 222, 205, 201, 3, 96),
    intArrayOf(154, 212, 106, 237, 95, 112, 127, 40, 10, 181, 252, 64),
    intArrayOf(229, 146, 28, 119, 130, 37, 135, 49, 109, 125, 60, 32),
    intArrayOf(79, 20, 218, 130, 66, 168, 184, 109, 202, 115, 53, 32),
    intArrayOf(139, 139, 80, 122, 212, 103, 212, 68, 29, 247, 112, 224),
    intArrayOf(34, 131, 28, 156, 241, 22, 148, 103, 173, 4, 182, 128),
    intArrayOf(33, 59, 131, 143, 226, 174, 84, 195, 142, 231, 24, 0),
    intArrayOf(93, 146, 107, 109, 215, 31, 8, 81, 129, 164, 225, 32),
    intArrayOf(102, 171, 121, 212, 178, 158, 230, 230, 149, 9, 229, 96),
    intArrayOf(149, 129, 72, 104, 45, 116, 138, 56, 221, 104, 186, 160),
    intArrayOf(184, 206, 2, 12, 240, 105, 195, 42, 114, 58, 177, 64),
    intArrayOf(244, 51, 29, 109, 70, 22, 7, 233, 87, 82, 116, 96),
    intArrayOf(109, 162, 59, 164, 36, 185, 89, 97, 51, 207, 156, 128),
    intArrayOf(166, 54, 188, 188, 123, 48, 197, 251, 234, 230, 127, 224),
    intArrayOf(92, 176, 216, 106, 7, 223, 101, 74, 144, 137, 162, 0),
    intArrayOf(241, 31, 16, 104, 72, 120, 15, 201, 236, 221, 128, 160),
    intArrayOf(31, 187, 83, 100, 251, 141, 44, 157, 115, 13, 91, 160),
    intArrayOf(252, 184, 107, 199, 10, 80, 201, 208, 42, 93, 3, 64),
    intArrayOf(165, 52, 67, 48, 41, 234, 193, 95, 50, 46, 52, 192),
    intArrayOf(201, 137, 217, 199, 195, 211, 184, 197, 93, 117, 19, 0),
    intArrayOf(123, 179, 139, 47, 1, 134, 212, 102, 67, 174, 150, 32),
    intArrayOf(38, 68, 235, 173, 235, 68, 185, 70, 125, 31, 66, 192),
    intArrayOf(96, 140, 200, 87, 89, 75, 251, 181, 93, 105, 96, 0)
)

private fun encodeCodeword(a91: ByteArray): ByteArray {
    val codeword = ByteArray(CODEWORD_BYTES)
    for (j in 0 until 12) codeword[j] = a91[j]
    var colMask = 0x80 shr (91 % 8)
    var colIndex = 11
    for (i in 0 until 83) {
        var nsum = 0
        for (j in 0 until 12) {
            nsum = nsum xor parity8((a91[j].toInt() and 0xff) and ldpcGenerator[i][j])
        }
        if (nsum and 1 != 0) {
            codeword[colIndex] = (codeword[colIndex].toInt() and 0xff or colMask).toByte()
        }
        colMask = colMask shr 1
        if (colMask == 0) {
            colMask = 0x80
            colIndex++
        }
    }
    return codeword
}

private fun parity8(x: Int): Int {
    var v = x
    v = v xor (v shr 4)
    v = v xor (v shr 2)
    v = v xor (v shr 1)
    return v and 1
}

// ---------------------------------------------------------------- tone mapping

private fun mapTones(codeword: ByteArray): IntArray {
    val tones = IntArray(TONE_COUNT)
    var mask = 0x80
    var byteIndex = 0
    for (iTone in 0 until TONE_COUNT) {
        when {
            iTone < 7 -> tones[iTone] = ft8Costas[0][iTone]
            iTone in 36..42 -> tones[iTone] = ft8Costas[0][iTone - 36]
            iTone >= 72 -> tones[iTone] = ft8Costas[0][iTone - 72]
            else -> {
                var bits3 = 0
                if (codeword[byteIndex].toInt() and mask != 0) bits3 = bits3 or 4
                mask = mask shr 1
                if (mask == 0) {
                    mask = 0x80
                    byteIndex++
                }
                if (codeword[byteIndex].toInt() and mask != 0) bits3 = bits3 or 2
                mask = mask shr 1
                if (mask == 0) {
                    mask = 0x80
                    byteIndex++
                }
                if (codeword[byteIndex].toInt() and mask != 0) bits3 = bits3 or 1
                mask = mask shr 1
                if (mask == 0) {
                    mask = 0x80
                    byteIndex++
                }
                tones[iTone] = ft8Gray[bits3]
            }
        }
    }
    return tones
}
