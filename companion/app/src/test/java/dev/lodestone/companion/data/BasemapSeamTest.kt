// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.repoFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Structure of the built seam binaries. Pixels are asserted on the map screen. */
class BasemapSeamTest {
    @Test fun testLatitude10LineRoundTrip() {
        val map = load("tools/lodestone/map/fixtures/seam-line-lat10.bin")
        assertEquals(0, map.kind)
        assertEquals(2, map.features.size)
        val east = map.features.first { feature -> feature.rings[0].points.any { it.second > 179.0 } }
        val west = map.features.first { feature -> feature.rings[0].points.any { it.second < -179.0 } }
        assertTrue(east.rings[0].points.any { abs(it.first - 10.0) < 1e-4 && abs(it.second - 180.0) < 1e-4 })
        assertTrue(west.rings[0].points.any { abs(it.first - 10.0) < 1e-4 && abs(it.second + 180.0) < 1e-4 })
        for (feature in map.features) {
            val pts = feature.rings.single().points
            for (i in 1 until pts.size) {
                val dLat = abs(pts[i].first - pts[i - 1].first)
                val dLon = abs(shortWay(pts[i - 1].second, pts[i].second))
                assertTrue("lat $dLat", dLat <= 20.0)
                assertTrue("lon $dLon", dLon <= 20.0)
            }
        }
    }

    @Test fun testLatitude10PolygonHoleRoundTrip() {
        val map = load("tools/lodestone/map/fixtures/seam-polygon-hole-lat10.bin")
        assertEquals(1, map.kind)
        assertEquals(2, map.features.size)
        val east = map.features.first { it.rings[0].points.any { p -> p.second > 0 } }
        val west = map.features.first { it.rings[0].points.any { p -> p.second < 0 } }
        for (feature in listOf(east, west)) {
            assertEquals(2, feature.rings.size)
            assertTrue(closed(feature.rings[0].points))
            assertTrue(closed(feature.rings[1].points))
            assertTrue(feature.rings.all { ring -> ring.points.all { it.second in -180.0..180.0 } })
        }
        assertTrue(inside(10.0 to 177.5, east.rings[0].points))
        assertTrue(inside(10.0 to 177.5, east.rings[1].points))
        assertTrue(!inside(10.0 to 177.5, west.rings[0].points))
        assertTrue(inside(10.0 to -177.5, west.rings[0].points))
        assertTrue(inside(10.0 to -177.5, west.rings[1].points))
    }

    @Test fun testPinnedLandPolarEdgeRoundTrip() {
        val map = load("companion/app/src/main/assets/basemap/land.bin")
        assertEquals(127, map.features.size)
        val ring = map.features[7].rings
        assertEquals(1, ring.size)
        val points = ring[0].points
        assertEquals(559, points.size)
        assertTrue(closed(points))
        assertTrue(points.any { abs(it.first + 90.0) < 1e-5 && abs(it.second - 180.0) < 1e-5 })
        assertTrue(points.any { abs(it.first + 90.0) < 1e-5 && abs(it.second + 180.0) < 1e-5 })
    }

    private fun load(relative: String): Basemap {
        val map = repoFile(relative).inputStream().use { Basemap.load(it) }
        assertNotNull(relative, map)
        return map!!
    }

    private fun closed(points: List<Pair<Double, Double>>): Boolean {
        val a = points.first()
        val b = points.last()
        return abs(a.first - b.first) < 1e-6 && abs(a.second - b.second) < 1e-6
    }

    private fun shortWay(a: Double, b: Double): Double {
        var r = (b - a + 540.0) % 360.0
        if (r < 0) r += 360.0
        return r - 180.0
    }

    private fun inside(point: Pair<Double, Double>, ring: List<Pair<Double, Double>>): Boolean {
        val x = point.second
        val y = point.first
        val body = if (closed(ring)) ring.dropLast(1) else ring
        var hit = false
        for (i in body.indices) {
            val a = body[i]
            val b = body[(i + 1) % body.size]
            if ((a.first > y) != (b.first > y)) {
                val xInt = a.second + (y - a.first) * (b.second - a.second) / (b.first - a.first)
                if (x < xInt) hit = !hit
            }
        }
        return hit
    }
}
