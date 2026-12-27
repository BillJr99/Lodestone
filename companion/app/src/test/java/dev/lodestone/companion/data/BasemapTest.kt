// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class BasemapTest {
    @Test fun testSyntheticAssetLoads() {
        val square = listOf(0.0 to 0.0, 0.0 to 10.0, 10.0 to 10.0, 10.0 to 0.0, 0.0 to 0.0)
        val loaded = Basemap.load(ByteArrayInputStream(layer(1, intArrayOf(0), intArrayOf(0), square)))
        assertNotNull(loaded)
        assertEquals(1, loaded!!.kind)
        assertEquals(1, loaded.features.size)
        assertEquals(5, loaded.features[0].rings[0].points.size)
        assertEquals(10.0, loaded.bounds.lonDegrees, 0.01)
        assertEquals(0.0, loaded.bounds.lonWest, 0.01)
        assertEquals(10.0, loaded.bounds.lonEast, 0.01)
    }

    @Test fun testBadMagicIsRefused() {
        val good = layer(1, intArrayOf(0), intArrayOf(0), square())
        val badMagic = good.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertNull(Basemap.load(ByteArrayInputStream(badMagic)))
        val badVersion = good.copyOf()
        ByteBuffer.wrap(badVersion).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 1)
        assertNull(Basemap.load(ByteArrayInputStream(badVersion)))
    }

    @Test fun testPointCapIsEnforced() {
        assertNull(Basemap.load(ByteArrayInputStream(header(1, 1, Basemap.MAX_POINTS + 1))))
    }

    @Test fun testByteCountMatchesHeader() {
        val extra = layer(1, intArrayOf(0), intArrayOf(0), square()) + byteArrayOf(0)
        assertNull(Basemap.load(ByteArrayInputStream(extra)))
    }

    @Test fun testTruncatedPointCountIsRefused() {
        val full = layer(1, intArrayOf(0), intArrayOf(0), square())
        assertNull(Basemap.load(ByteArrayInputStream(full.copyOf(full.size / 2))))
    }

    @Test fun testOversizedSegmentCountIsRefused() {
        assertNull(Basemap.load(ByteArrayInputStream(header(1, Basemap.MAX_RINGS + 1, 4))))
    }

    @Test fun testNonIncreasingRingIndexIsRefused() {
        val points = List(8) { 0.0 to it.toDouble() }
        val bytes = layer(0, intArrayOf(0), intArrayOf(0, 0), points)
        assertNull(Basemap.load(ByteArrayInputStream(bytes)))
    }

    @Test fun testPolygonWithoutRingsIsRefused() {
        val bytes = layer(1, intArrayOf(0), intArrayOf(), emptyList())
        assertNull(Basemap.load(ByteArrayInputStream(bytes)))
    }

    @Test fun testBoundsIgnoreWrappedDuplicates() {
        val ring = listOf(
            -90.0 to 180.0,
            -90.0 to -180.0,
            -89.0 to 179.5,
            -89.0 to 180.0,
            -90.0 to 180.0,
        )
        val loaded = Basemap.load(ByteArrayInputStream(layer(1, intArrayOf(0), intArrayOf(0), ring)))
        assertNotNull(loaded)
        assertTrue("span ${loaded!!.bounds.lonDegrees}", loaded.bounds.lonDegrees < 2.0)
        assertTrue("west ${loaded.bounds.lonWest}", loaded.bounds.lonWest > 170.0)
    }

    private fun square() = listOf(0.0 to 0.0, 0.0 to 10.0, 10.0 to 10.0, 10.0 to 0.0, 0.0 to 0.0)

    private fun header(featureCount: Int, ringCount: Int, pointCount: Int, kind: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("LSBM".toByteArray(Charsets.US_ASCII))
        buf.putInt(2)
        buf.putInt(1)
        buf.putInt(kind)
        buf.putInt(featureCount)
        buf.putInt(ringCount)
        buf.putInt(pointCount)
        return buf.array()
    }

    private fun layer(kind: Int, features: IntArray, rings: IntArray, points: List<Pair<Double, Double>>): ByteArray {
        val buf = ByteBuffer.allocate(28 + features.size * 4 + rings.size * 4 + points.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("LSBM".toByteArray(Charsets.US_ASCII))
        buf.putInt(2)
        buf.putInt(1)
        buf.putInt(kind)
        buf.putInt(features.size)
        buf.putInt(rings.size)
        buf.putInt(points.size)
        features.forEach { buf.putInt(it) }
        rings.forEach { buf.putInt(it) }
        points.forEach { (lat, lon) ->
            buf.putInt((lat * 1e7).roundToInt())
            buf.putInt((lon * 1e7).roundToInt())
        }
        return buf.array()
    }
}
