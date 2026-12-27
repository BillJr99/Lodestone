// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MapProjectionTest {
    @Test fun testCentreProjectsToScreenCentre() {
        val view = View(20.0, -30.0, 2.0)
        val p = MapProjection.project(20.0, -30.0, view, 400f, 800f)
        assertEquals(200f, p.x, 0.01f)
        assertEquals(400f, p.y, 0.01f)
    }

    @Test fun testEquatorAndPrimeMeridian() {
        val view = View(0.0, 0.0, 0.0)
        val origin = MapProjection.project(0.0, 0.0, view, 256f, 256f)
        assertEquals(128f, origin.x, 0.01f)
        assertEquals(128f, origin.y, 0.01f)
        val east = MapProjection.project(0.0, 180.0, view, 256f, 256f)
        assertEquals(256f, east.x, 0.05f)
        assertEquals(128f, east.y, 0.05f)
    }

    @Test fun testZoomAddsOneBitPerLevel() {
        assertEquals(MapProjection.world(0.0) * 2.0, MapProjection.world(1.0), 1e-9)
        val low = MapProjection.project(0.0, 10.0, View(0.0, 0.0, 0.0), 200f, 200f)
        val high = MapProjection.project(0.0, 10.0, View(0.0, 0.0, 1.0), 200f, 200f)
        assertEquals((low.x - 100f) * 2f, high.x - 100f, 0.05f)
    }

    @Test fun testMercatorLatitudeClamp() {
        val view = View(0.0, 0.0, 1.0)
        val clamped = MapProjection.project(89.0, 0.0, view, 100f, 100f)
        val limit = MapProjection.project(MapProjection.MAX_LAT, 0.0, view, 100f, 100f)
        val past = MapProjection.project(90.0, 0.0, view, 100f, 100f)
        assertEquals(limit.y, past.y, 0.001f)
        assertEquals(clamped.y, past.y, 0.001f)
        val below = MapProjection.project(80.0, 0.0, view, 100f, 100f)
        assertTrue(abs(below.y - limit.y) > 0.5f)
    }

    @Test fun testUnprojectRoundTrip() {
        val view = View(12.0, -40.0, 3.0)
        val centre = MapProjection.project(12.0, -40.0, view, 411f, 800f)
        val back = MapProjection.unproject(centre, view, 411f, 800f)
        assertEquals(12.0, back.first, 1e-6)
        assertEquals(-40.0, back.second, 1e-6)
        val off = MapProjection.project(40.0, 10.0, view, 411f, 800f)
        val again = MapProjection.unproject(off, view, 411f, 800f)
        assertEquals(40.0, again.first, 1e-4)
        assertEquals(10.0, again.second, 1e-4)
    }

    @Test fun testDragFollowsMercatorNotLinearLatitude() {
        val view = View(50.0, -20.0, 3.0)
        val next = MapProjection.dragged(view, 0f, 48f, 400f, 600f, view.zoom)
        val linear = view.lat + 48.0 / MapProjection.world(view.zoom) * 180.0
        assertTrue(next.lat > view.lat)
        assertEquals(view.lon, next.lon, 1e-6)
        assertTrue(abs(next.lat - linear) > 0.05)
        val still = MapProjection.dragged(view, 0f, 0f, 400f, 600f, view.zoom)
        assertEquals(view.lat, still.lat, 1e-6)
        assertEquals(view.lon, still.lon, 1e-6)
    }

    @Test fun testShortWayStaysUnwrappedPastTheAntimeridian() {
        val camera = 179.0
        val plotted = camera + MapProjection.shortWay(camera, -179.0)
        assertEquals(181.0, plotted, 1e-9)
        assertTrue(plotted > 180.0)
    }

    @Test fun testDecimationKeepsSegmentEnds() {
        val view = View(0.0, 0.0, 4.0)
        val points = (0..40).map { 0.0 to it * 0.02 }
        val kept = MapProjection.decimate(points, view, 400f, 400f, 0.75f)
        val first = MapProjection.project(points.first().first, points.first().second, view, 400f, 400f)
        val last = MapProjection.project(points.last().first, points.last().second, view, 400f, 400f)
        assertEquals(first.x, kept.first().x, 0.01f)
        assertEquals(first.y, kept.first().y, 0.01f)
        assertEquals(last.x, kept.last().x, 0.01f)
        assertEquals(last.y, kept.last().y, 0.01f)
        assertTrue(kept.size < points.size)
        assertTrue(kept.size >= 2)
    }
}
