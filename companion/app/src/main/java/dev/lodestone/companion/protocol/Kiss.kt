// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** KISS framing over the radio's serial bridge (port 0 only): FEND-delimited, FESC-escaped frames. */
object Kiss {
    const val FEND = 0xC0
    const val FESC = 0xDB
    const val TFEND = 0xDC
    const val TFESC = 0xDD

    const val CMD_DATA = 0
    const val CMD_TXDELAY = 1
    const val CMD_P = 2
    const val CMD_SLOTTIME = 3
    const val CMD_TXTAIL = 4
    const val CMD_FULLDUPLEX = 5

    /** A frame carrying [data] for command [cmd] on port 0. */
    fun encode(cmd: Int, data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(FEND)
        out.write(cmd and 0x0F) // port 0 in the high nibble
        for (b in data) {
            when (b.toInt() and 0xFF) {
                FEND -> { out.write(FESC); out.write(TFEND) }
                FESC -> { out.write(FESC); out.write(TFESC) }
                else -> out.write(b.toInt())
            }
        }
        out.write(FEND)
        return out.toByteArray()
    }

    /** TXDELAY is set in 10 ms units; P as 0-255; SLOTTIME in 10 ms units. */
    fun setTxDelayMs(ms: Int) = encode(CMD_TXDELAY, byteArrayOf((ms / 10).coerceIn(0, 255).toByte()))
    fun setP(p: Int) = encode(CMD_P, byteArrayOf(p.coerceIn(0, 255).toByte()))
    fun setSlotTimeMs(ms: Int) = encode(CMD_SLOTTIME, byteArrayOf((ms / 10).coerceIn(0, 255).toByte()))
}

/** One KISS frame as received: its command nibble, port, and unescaped data. */
data class KissFrame(val port: Int, val cmd: Int, val data: ByteArray) {
    override fun equals(other: Any?) = other is KissFrame && port == other.port && cmd == other.cmd && data.contentEquals(other.data)
    override fun hashCode() = (port * 31 + cmd) * 31 + data.contentHashCode()
}

/** Splits a byte stream into KISS frames. Empty frames (back-to-back FENDs) are skipped; a bad escape drops the frame. */
class KissDecoder {
    private val buf = java.io.ByteArrayOutputStream()
    private var inFrame = false
    private var escape = false
    private var broken = false
    var dropped = 0
        private set

    fun feed(bytes: ByteArray): List<KissFrame> {
        val out = ArrayList<KissFrame>()
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            if (b == Kiss.FEND) {
                if (inFrame && buf.size() > 0) {
                    if (broken || escape) dropped++ else {
                        val a = buf.toByteArray()
                        out.add(KissFrame(a[0].toInt() shr 4 and 0x0F, a[0].toInt() and 0x0F, a.copyOfRange(1, a.size)))
                    }
                }
                buf.reset(); inFrame = true; escape = false; broken = false
                continue
            }
            if (!inFrame) continue
            if (escape) {
                escape = false
                when (b) {
                    Kiss.TFEND -> buf.write(Kiss.FEND)
                    Kiss.TFESC -> buf.write(Kiss.FESC)
                    else -> broken = true
                }
            } else if (b == Kiss.FESC) escape = true else buf.write(b)
        }
        return out
    }
}

/** An AX.25 UI frame's addressing and text, for showing what the TNC heard or sent. */
data class Ax25Frame(val source: String, val destination: String, val via: List<String>, val control: Int, val pid: Int?, val info: String) {
    val header get() = buildString {
        append(source).append('>').append(destination)
        via.forEach { append(',').append(it) }
    }

    companion object {
        private fun call(b: ByteArray, at: Int): String {
            val name = String(CharArray(6) { ((b[at + it].toInt() and 0xFF) shr 1).toChar() }).trim()
            val ssid = (b[at + 6].toInt() shr 1) and 0x0F
            return if (ssid == 0) name else "$name-$ssid"
        }

        /** Parses a frame without its FCS; null when it is too short or the address field never ends. */
        fun parse(b: ByteArray): Ax25Frame? {
            if (b.size < 15) return null
            val calls = ArrayList<String>()
            var at = 0
            while (true) {
                if (at + 7 > b.size) return null
                calls.add(call(b, at))
                val last = b[at + 6].toInt() and 1 != 0
                at += 7
                if (last) break
                if (calls.size >= 10) return null
            }
            if (calls.size < 2 || at >= b.size) return null
            val control = b[at].toInt() and 0xFF
            at++
            val pid = if (control and 0xEF == 0x03 && at < b.size) b[at++].toInt() and 0xFF else null
            return Ax25Frame(calls[1], calls[0], calls.drop(2), control, pid, String(b, at, b.size - at, Charsets.ISO_8859_1))
        }

        /** An APRS UI frame (control 0x03, PID 0xF0) from [source] to [destination] with [info]. */
        fun encodeUi(source: String, destination: String, via: List<String>, info: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val all = listOf(destination, source) + via
            all.forEachIndexed { i, c ->
                val (name, ssid) = c.split('-').let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                val padded = name.uppercase().padEnd(6, ' ')
                padded.forEach { out.write(it.code shl 1) }
                out.write(0x60 or (ssid shl 1) or (if (i == all.lastIndex) 1 else 0))
            }
            out.write(0x03); out.write(0xF0)
            out.write(info.toByteArray(Charsets.ISO_8859_1))
            return out.toByteArray()
        }
    }
}
