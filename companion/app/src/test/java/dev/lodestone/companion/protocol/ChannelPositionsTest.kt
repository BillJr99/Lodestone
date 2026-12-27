// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/** The radio's per-channel positions (`what::POSITION`, LINK-53) and the local-zone sort. */
class ChannelPositionsTest {
    @Test fun parseManyReadsTheNextIndexAndEachPosition() {
        val payload = Writer()
            .u16(7)
            .u16(3).u8(8).bytes(Writer().u32(450_000_000L).u32(-750_000_000L and 0xFFFFFFFFL).toBytes())
            .toBytes()
        val (next, list) = ChannelPositions.parseMany(payload)
        assertEquals(7, next)
        assertEquals(listOf(ChannelPosition(3, 45.0, -75.0)), list)
    }

    @Test fun nearestSortsByDistanceAndDropsChannelsWithoutAPosition() {
        val channels = listOf(
            Channel(0, 0, 14_600_000, "far"),
            Channel(1, 0, 14_650_000, "near"),
            Channel(2, 0, 15_000_000, "unpositioned"),
        )
        val positions = mapOf(
            0 to ChannelPosition(0, 45.01, -75.0),
            1 to ChannelPosition(1, 45.001, -75.0),
        )
        val near = ChannelPositions.nearest(channels, positions, 45.0, -75.0, radiusKm = 50.0)
        assertEquals(listOf(1, 0), near.map { it.number })
    }

    @Test fun nearestKeepsOnlyChannelsInsideTheRadius() {
        val channels = listOf(Channel(0, 0, 14_600_000, "close"), Channel(1, 0, 14_650_000, "far"))
        val positions = mapOf(
            0 to ChannelPosition(0, 45.0, -75.0),
            1 to ChannelPosition(1, 46.0, -75.0),
        )
        val near = ChannelPositions.nearest(channels, positions, 45.0, -75.0, radiusKm = 50.0)
        assertEquals(listOf(0), near.map { it.number })
    }
}
