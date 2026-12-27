// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF), the link frame's checksum. */
object Crc16 {
    fun compute(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }
}

/** Consistent Overhead Byte Stuffing: the encoded bytes never hold a 0x00, so 0x00 can delimit frames. */
object Cobs {
    fun encode(src: ByteArray): ByteArray {
        val out = ArrayList<Byte>(src.size + src.size / 254 + 2)
        out.add(0)
        var codeAt = 0
        var code = 1
        for (b in src) {
            if (b.toInt() == 0) {
                out[codeAt] = code.toByte()
                codeAt = out.size
                out.add(0)
                code = 1
            } else {
                out.add(b)
                code++
                if (code == 0xFF) {
                    out[codeAt] = code.toByte()
                    codeAt = out.size
                    out.add(0)
                    code = 1
                }
            }
        }
        out[codeAt] = code.toByte()
        return out.toByteArray()
    }

    /** The decoded bytes, or null when the input is malformed. */
    fun decode(src: ByteArray): ByteArray? {
        val out = ArrayList<Byte>(src.size)
        var i = 0
        while (i < src.size) {
            val code = src[i].toInt() and 0xFF
            if (code == 0 || i + code > src.size) return null
            for (k in 1 until code) out.add(src[i + k])
            i += code
            if (code < 0xFF && i < src.size) out.add(0)
        }
        return out.toByteArray()
    }
}

/** A decoded link frame: its type, sequence number and payload (the CRC already checked). */
data class Frame(val type: Int, val seq: Int, val payload: ByteArray) {
    override fun equals(other: Any?) = other is Frame && type == other.type && seq == other.seq && payload.contentEquals(other.payload)
    override fun hashCode() = (type * 31 + seq) * 31 + payload.contentHashCode()
}

/** The link's wire format: COBS(type, seq, payload, crc16 little-endian) followed by 0x00. */
object LinkCodec {
    const val PROTOCOL = 1
    const val MAX_PAYLOAD = 240
    const val ANSWER = 0x80

    /** The frame on the wire, delimiter included. Throws when the payload is too long. */
    fun build(type: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "payload too long: ${payload.size}" }
        val body = ByteArray(payload.size + 4)
        body[0] = type.toByte()
        body[1] = seq.toByte()
        payload.copyInto(body, 2)
        val crc = Crc16.compute(body, 0, payload.size + 2)
        body[payload.size + 2] = (crc and 0xFF).toByte()
        body[payload.size + 3] = (crc shr 8).toByte()
        return Cobs.encode(body) + byteArrayOf(0)
    }

    /** One frame's bytes (no delimiter), or null when COBS, the length or the CRC is wrong. */
    fun parse(wire: ByteArray): Frame? {
        val body = Cobs.decode(wire) ?: return null
        if (body.size < 4 || body.size > MAX_PAYLOAD + 4) return null
        val n = body.size
        val crc = (body[n - 2].toInt() and 0xFF) or ((body[n - 1].toInt() and 0xFF) shl 8)
        if (Crc16.compute(body, 0, n - 2) != crc) return null
        return Frame(body[0].toInt() and 0xFF, body[1].toInt() and 0xFF, body.copyOfRange(2, n - 2))
    }
}

/** Splits a byte stream into link frames at the 0x00 delimiters; counts what could not be read. */
class FrameAssembler {
    private var buf = ByteArray(0)
    var bad = 0
        private set

    fun feed(bytes: ByteArray): List<Frame> {
        val out = ArrayList<Frame>()
        for (b in bytes) {
            if (b.toInt() == 0) {
                if (buf.isNotEmpty()) {
                    val f = LinkCodec.parse(buf)
                    if (f != null) out.add(f) else bad++
                    buf = ByteArray(0)
                }
            } else {
                buf += b
                if (buf.size > 400) { buf = ByteArray(0); bad++ }
            }
        }
        return out
    }
}
