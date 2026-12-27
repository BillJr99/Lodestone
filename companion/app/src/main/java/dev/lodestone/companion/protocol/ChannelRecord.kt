// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * The 41-byte channel record `WRITE_MANY` of `what::CHANNEL` carries, matching `channel_save`
 * (crates/ferrite-app/src/link.rs): number u16, zone u16, receive frequency u32 (10 Hz), a 16-byte name, then the
 * SlotCfg (mode, narrow, rx tone u16, tx tone u16, offset i32, power, step, squelch, busy, reverse/split byte),
 * the flags u8 and the tones u8.
 */
object ChannelRecord {
    const val LEN = 41
    /** `what::CHANNEL` (crates/ferrite-core/src/link.rs). */
    const val WHAT = 2
    /** `NO_ZONE`: the channel is unzoned. */
    const val NO_ZONE = 0xFFFF
    /** `FLAG_RX_ONLY`: the radio will not transmit on this channel. */
    const val FLAG_RX_ONLY = 4
    /** `NAM`, the airband's receive mode; `fold_bw` makes it narrow. */
    const val NAM = 7
    /** Index 11 of `STEPS`, 25 kHz: the airband step. */
    const val STEP_25K = 11
    /** The airband squelch level the plan fixes. */
    const val SQUELCH = 4
    /** `MAX_CHANNELS`: free channel numbers run 0 through 3999. */
    const val MAX_CHANNELS = 4000

    /** The 16 bytes the radio keeps for a name (shorter is padded with 0). */
    fun nameBytes(name: String): ByteArray = name.toByteArray(Charsets.US_ASCII).copyOf(16)

    /** Printable ASCII, 16 bytes at most, no trailing space. */
    fun printableName(name: String): Boolean =
        name.toByteArray(Charsets.US_ASCII).size <= 16 &&
            name.all { it.code in 0x20..0x7E } &&
            (name.isEmpty() || !name.endsWith(" "))

    /** The name the plan gives one record: `ident`, a space and the kind, else the ident alone when that does not fit. */
    fun channelName(ident: String, kind: String): String? {
        if (ident.isEmpty() || !printableName(ident) || ident.toByteArray(Charsets.US_ASCII).size > 16) return null
        val both = "$ident $kind"
        return if (printableName(both)) both else ident
    }

    /**
     * The receive-only airband record: unzoned, simplex, tones 0, NAM, narrow, the 25 kHz step, squelch 4, power 0,
     * busy 0, reverse and split clear, `FLAG_RX_ONLY` set, end tone and tail off. Nothing here keys the radio.
     */
    /**
     * One pack row as a storable record: mode and step from the row, the plan's default squelch (4), the row's
     * receive-only flag, and the other fields at their defaults. Nothing here tunes a slot or transmits.
     */
    fun packRow(
        number: Int,
        zone: Int,
        freq10Hz: Long,
        name: String,
        mode: Int,
        step: Int,
        rxOnly: Boolean,
    ): ByteArray {
        require(number in 0 until MAX_CHANNELS) { "channel number out of range" }
        require(freq10Hz in 0..0xFFFF_FFFFL) { "frequency out of range" }
        require(printableName(name)) { "name must be printable ASCII, 16 bytes at most, no trailing space" }
        return Writer()
            .u16(number)
            .u16(zone)
            .u32(freq10Hz)
            .bytes(nameBytes(name))
            .u8(mode)
            .u8(if (mode == NAM) 1 else 0) // narrow: NFM and NAM
            .u16(0) // rx tone
            .u16(0) // tx tone
            .u32(0) // offset: simplex
            .u8(0) // power
            .u8(step)
            .u8(SQUELCH)
            .u8(0) // busy
            .u8(0) // reverse | split << 1
            .u8(if (rxOnly) FLAG_RX_ONLY else 0)
            .u8(0) // tones: end tone and tail off
            .toBytes()
    }

    fun airbandRxOnly(number: Int, freq10Hz: Long, name: String): ByteArray {
        require(number in 0 until MAX_CHANNELS) { "channel number out of range" }
        require(freq10Hz in 0..0xFFFF_FFFFL) { "frequency out of range" }
        require(printableName(name)) { "name must be printable ASCII, 16 bytes at most, no trailing space" }
        return Writer()
            .u16(number)
            .u16(NO_ZONE)
            .u32(freq10Hz)
            .bytes(nameBytes(name))
            .u8(NAM)
            .u8(1) // narrow
            .u16(0) // rx tone
            .u16(0) // tx tone
            .u32(0) // offset: simplex
            .u8(0) // power
            .u8(STEP_25K)
            .u8(SQUELCH)
            .u8(0) // busy
            .u8(0) // reverse | split << 1
            .u8(FLAG_RX_ONLY)
            .u8(0) // tones: end tone and tail off
            .toBytes()
    }
}
