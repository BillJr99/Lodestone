// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** Versioned Nearby commands. The opaque compare token is taken only from a successful READ. */
object NearbyWire {
    const val MESSAGE = 0x68
    const val INFO = 0
    const val READ = 1
    const val APPLY = 2
    const val VERSION = 1
    const val US = 0
    const val TOKEN_BYTES = 64
    const val BANK_SIZE = 5
    const val CHANNEL_BYTES = 29

    data class Capability(val writable: Boolean, val region: Int, val layout: Long, val indices: List<Int>) {
        init {
            require(region in 0..255 && layout in 0..0xFFFF_FFFFL)
            require(indices.size == BANK_SIZE && indices.distinct().size == BANK_SIZE)
            require(indices.all { it in 0 until ChannelRecord.MAX_CHANNELS })
        }

        val canApply get() = writable && region == US

        fun encode(): ByteArray = Writer().u8(VERSION).u8(if (writable) 1 else 0).u8(region).u32(layout)
            .also { w -> indices.forEach { w.u16(it) } }.toBytes()
    }

    data class Tuning(
        val rx10Hz: Long,
        val tx10Hz: Long,
        val narrow: Boolean,
        val rxToneTenths: Int,
        val txToneTenths: Int,
        val name: String,
    ) {
        init {
            require(inUsBand(rx10Hz) && inUsBand(tx10Hz) && rx10Hz != tx10Hz)
            require((rx10Hz < 14_800_000L) == (tx10Hz < 14_800_000L))
            require(validTone(rxToneTenths) && validTone(txToneTenths))
            require(name.isNotBlank() && ChannelRecord.printableName(name))
        }

        fun encode(): ByteArray = Writer().u32(rx10Hz).u32(tx10Hz).u8(if (narrow) 1 else 0)
            .u16(rxToneTenths).u16(txToneTenths).bytes(ChannelRecord.nameBytes(name)).toBytes()
    }

    class Snapshot internal constructor(private val token: ByteArray, val tuning: Tuning?) {
        init { require(token.size == TOKEN_BYTES) }
        fun matches(other: Snapshot): Boolean = token.contentEquals(other.token) && tuning == other.tuning
        internal fun putToken(writer: Writer): Writer = writer.bytes(token)
    }

    fun parseCapability(payload: ByteArray): Capability {
        val r = Reader(payload)
        require(r.u8() == VERSION)
        val flags = r.u8()
        require(flags in 0..1)
        val result = Capability(flags == 1, r.u8(), r.u32(), List(BANK_SIZE) { r.u16() })
        require(r.left == 0)
        return result
    }

    fun parseSnapshot(payload: ByteArray): Snapshot {
        val r = Reader(payload)
        val token = r.bytes(TOKEN_BYTES)
        val tuning = when (r.u8()) {
            0 -> null
            1 -> parseTuning(r)
            else -> throw IllegalArgumentException("Unknown Nearby record state")
        }
        require(r.left == 0)
        return Snapshot(token, tuning)
    }

    fun parseTuning(r: Reader): Tuning {
        val rx = r.u32()
        val tx = r.u32()
        val mode = r.u8()
        require(mode in 0..1)
        val rxTone = r.u16()
        val txTone = r.u16()
        val bytes = r.bytes(16)
        val length = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        require(bytes.take(length).all { it.toInt() in 0x20..0x7e } && bytes.drop(length).all { it == 0.toByte() })
        return Tuning(rx, tx, mode == 1, rxTone, txTone, String(bytes, 0, length, Charsets.US_ASCII))
    }

    fun read(capability: Capability, index: Int): ByteArray =
        Writer().u8(READ).u32(capability.layout).u16(index).toBytes()

    fun apply(capability: Capability, index: Int, old: Snapshot, replacement: Tuning): ByteArray =
        old.putToken(Writer().u8(APPLY).u32(capability.layout).u16(index)).bytes(replacement.encode()).toBytes()

    private fun validTone(value: Int) = value == 0 || value in 600..2600

    private fun inUsBand(value: Long) =
        value in 14_400_000L until 14_800_000L || value in 42_000_000L until 45_000_000L
}
