// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * The radio's per-channel positions (`what::POSITION`, LINK-53): latitude and longitude as i32 in 1e-7
 * degree. The local zone sorts channels by these. `READ_MANY` answers only the channels that have one.
 */
data class ChannelPosition(val number: Int, val latDeg: Double, val lonDeg: Double)

object ChannelPositions {
    const val WHAT = 7

    fun parseRecord(index: Int, rec: ByteArray): ChannelPosition {
        val r = Reader(rec)
        val lat = r.i32() / 1e7
        val lon = r.i32() / 1e7
        return ChannelPosition(index, lat, lon)
    }

    /** READ_MANY's answer: the next index to ask from (u16), then each record: index (u16), length (u8), bytes. */
    fun parseMany(d: ByteArray): Pair<Int, List<ChannelPosition>> {
        val r = Reader(d)
        val next = r.u16()
        val out = ArrayList<ChannelPosition>()
        while (r.left >= 3) {
            val i = r.u16()
            val n = r.u8()
            out.add(parseRecord(i, r.bytes(n)))
        }
        return next to out
    }

    /**
     * The channels nearest a fix first, within [radiusKm] (the radio's local zone is 50 km), using the
     * positions the radio holds. Channels without a position are left out.
     */
    fun nearest(
        channels: List<Channel>,
        positions: Map<Int, ChannelPosition>,
        latDeg: Double,
        lonDeg: Double,
        radiusKm: Double = 50.0,
    ): List<Channel> {
        return channels.mapNotNull { ch ->
            val p = positions[ch.number] ?: return@mapNotNull null
            val km = Geo.distanceKm(latDeg, lonDeg, p.latDeg, p.lonDeg)
            if (km <= radiusKm) ch to km else null
        }.sortedBy { it.second }.map { it.first }
    }
}
