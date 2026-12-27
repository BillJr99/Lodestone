// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GpsWaypointTest {
    @Test fun parsesReadManyPageWithSignedCoordinates() {
        val name = ByteArray(16).also { "Camp".toByteArray().copyInto(it) }
        val record = Writer().bytes(name).u32(454_215_000L).u32((-756_972_000).toLong() and 0xFFFF_FFFFL).u8(1).toBytes()
        val page = Writer().u16(2).u16(1).u8(25).bytes(record).toBytes()

        val (next, waypoints) = GpsWaypoint.parseMany(page)

        assertEquals(2, next)
        assertEquals(1, waypoints.size)
        assertEquals(1, waypoints.single().index)
        assertEquals("Camp", waypoints.single().name)
        assertEquals(45.4215, waypoints.single().latitude, 1e-7)
        assertEquals(-75.6972, waypoints.single().longitude, 1e-7)
        assertEquals("APRS", waypoints.single().sourceName)
    }

    @Test fun refusesMalformedWaypointRecords() {
        assertThrows(IllegalArgumentException::class.java) { GpsWaypoint.parseRecord(0, ByteArray(24)) }
        val badSource = Writer().bytes(ByteArray(16)).u32(0L).u32(0L).u8(4).toBytes()
        assertThrows(IllegalArgumentException::class.java) { GpsWaypoint.parseRecord(0, badSource) }
    }
}