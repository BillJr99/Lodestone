// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** The receive/control subset of the radio's five-byte CAT protocol. */
object CatFrames {
    enum class Opcode(val wire: Int, val replyLength: Int, val allowsEmpty: Boolean = false) {
        SetFreq(0x01, 1), SetMode(0x07, 1), ReadFreqMode(0x03, 5, true),
        VfoQuery(0xBB, 2, true), ToggleVfo(0x81, 1), RxStatus(0xE7, 1), TxStatus(0xF7, 1),
    }

    enum class Mode(val wire: Int) { Am(0x04), Fm(0x08) }

    data class FrequencyMode(val hz: Long, val mode: Mode?)

    internal val scanBands = listOf(
        1_800_000L until 30_000_000L, 50_000_000L until 54_000_000L,
        108_000_000L until 137_000_000L, 137_000_000L until 156_000_000L,
        156_000_000L until 163_000_000L, 220_000_000L until 225_000_000L,
        400_000_000L until 520_000_000L,
    )

    fun isScannable(hz: Long) = hz % 10 == 0L && scanBands.any { hz in it }

    fun encodeFrequency(hz: Long): ByteArray {
        require(hz in 0..999_999_990 && hz % 10 == 0L)
        var units = hz / 10
        return ByteArray(4).also { bytes ->
            for (i in bytes.indices.reversed()) {
                val pair = (units % 100).toInt()
                bytes[i] = ((pair / 10 shl 4) or (pair % 10)).toByte()
                units /= 100
            }
        }
    }

    fun decodeFrequency(bytes: ByteArray): Long? {
        if (bytes.size < 4) return null
        var units = 0L
        for (i in 0..3) {
            val high = (bytes[i].toInt() and 0xFF) shr 4
            val low = bytes[i].toInt() and 0xF
            if (high > 9 || low > 9) return null
            units = units * 100 + high * 10 + low
        }
        return units * 10
    }

    fun modeFromWire(value: Int): Mode? = Mode.entries.firstOrNull { it.wire == value }

    fun parseReply(bytes: ByteArray): FrequencyMode? {
        if (bytes.size != Opcode.ReadFreqMode.replyLength) return null
        return FrequencyMode(decodeFrequency(bytes) ?: return null, modeFromWire(bytes[4].toInt() and 0xFF))
    }

    fun encodeSetFreq(hz: Long) = encodeFrequency(hz) + Opcode.SetFreq.wire.toByte()
    fun encodeSetMode(mode: Mode) = frame(Opcode.SetMode, first = mode.wire)
    fun encodeReadFreqMode() = frame(Opcode.ReadFreqMode)
    fun encodeVfoQuery() = frame(Opcode.VfoQuery, second = 0x55)
    fun encodeToggleVfo() = frame(Opcode.ToggleVfo)
    fun encodeRxStatus() = frame(Opcode.RxStatus)
    fun encodeTxStatus() = frame(Opcode.TxStatus)

    fun requestOpcode(bytes: ByteArray): Opcode? {
        if (bytes.size != 5) return null
        val op = Opcode.entries.firstOrNull { it.wire == (bytes[4].toInt() and 0xFF) } ?: return null
        return op.takeIf {
            when (it) {
                Opcode.SetFreq -> decodeFrequency(bytes)?.let(::isScannable) == true
                Opcode.SetMode -> modeFromWire(bytes[0].toInt())?.let { mode -> bytes.contentEquals(encodeSetMode(mode)) } == true
                Opcode.VfoQuery -> bytes.contentEquals(encodeVfoQuery())
                else -> bytes.contentEquals(frame(op))
            }
        }
    }

    private fun frame(op: Opcode, first: Int = 0, second: Int = 0) =
        byteArrayOf(first.toByte(), second.toByte(), 0, 0, op.wire.toByte())
}
