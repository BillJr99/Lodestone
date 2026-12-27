// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** RadarGeometry: fixed outer ring, hidden (never clamped) out-of-range points, north-up by default. */
class RadarGeometryTest {
    private fun station(call: String, lat: Double?, lon: Double?) = Station(call, "Car", 60, 1, lat, lon, "direct", "")

    private fun assertPlot(p: RadarGeometry.Plot?, x: Double, y: Double) {
        assertNotNull(p)
        assertEquals(x, p!!.x, 0.02); assertEquals(y, p.y, 0.02)
    }

    @Test fun radiusStepsAndDefault() {
        assertEquals(listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0), RadarGeometry.RADIUS_STEPS_KM)
        assertEquals(10.0, RadarGeometry.DEFAULT_RADIUS_KM, 0.0)
        assertTrue(RadarGeometry.DEFAULT_RADIUS_KM in RadarGeometry.RADIUS_STEPS_KM)
    }

    @Test fun cardinalAxes() {
        val big = 500.0 // wide enough that a 1-degree offset (about 111 km) sits inside
        assertPlot(RadarGeometry.project(0.0, 0.0, 1.0, 0.0, big), 0.0, -0.22)   // north: up
        assertPlot(RadarGeometry.project(0.0, 0.0, 0.0, 1.0, big), 0.22, 0.0)    // east: right
        assertPlot(RadarGeometry.project(0.0, 0.0, -1.0, 0.0, big), 0.0, 0.22)   // south: down
        assertPlot(RadarGeometry.project(0.0, 0.0, 0.0, -1.0, big), -0.22, 0.0)  // west: left
        assertEquals(0.0, RadarGeometry.project(0.0, 0.0, 1.0, 0.0, big)!!.bearingDeg!!, 0.5)
        assertEquals(180.0, RadarGeometry.project(0.0, 0.0, -1.0, 0.0, big)!!.bearingDeg!!, 0.5)
    }

    @Test fun centeredStationHasNoBearing() {
        val p = RadarGeometry.project(40.0, -75.0, 40.0, -75.0, 10.0)
        assertNotNull(p); assertEquals(0.0, p!!.x, 0.0); assertEquals(0.0, p.y, 0.0)
        assertEquals(0.0, p.distanceKm, 0.0); assertNull(p.bearingDeg)
    }

    @Test fun boundaryVisibleBeyondHidden() {
        val km = Geo.distanceKm(0.0, 0.0, 0.0, 1.0)
        val on = RadarGeometry.project(0.0, 0.0, 0.0, 1.0, km)
        assertNotNull(on); assertEquals(1.0, abs(on!!.x), 0.001)
        assertNull(RadarGeometry.project(0.0, 0.0, 0.0, 1.0, km * 0.999))
        assertNull(RadarGeometry.project(0.0, 0.0, 0.0, 1.0, 10.0))
    }

    @Test fun antimeridianCrossesShortWay() {
        val p = RadarGeometry.project(0.0, 179.9, 0.0, -179.9, 50.0)
        assertNotNull(p)
        assertTrue("east across the antimeridian plots right, got $p", p!!.x > 0)
        assertEquals(22.2, p.distanceKm, 1.0)
        assertEquals(90.0, p.bearingDeg!!, 1.0)
    }

    @Test fun normalizeAndRotationWrap() {
        assertEquals(10.0, RadarGeometry.normalizeDeg(-350.0), 1e-9)
        assertEquals(0.0, RadarGeometry.normalizeDeg(360.0), 1e-9)
        assertEquals(359.0, RadarGeometry.normalizeDeg(-1.0), 1e-9)
        // A station just west of north rotated by a near-north course stays near the top, not wrapped to the bottom.
        val p = RadarGeometry.project(0.0, 0.0, 1.0, -0.02, 500.0, rotationDeg = 359.0)
        assertNotNull(p); assertTrue(p!!.y < -0.2); assertTrue(abs(p.x) < 0.05)
        // Rotating by the course puts a station on that bearing at the top (heading-up math, no course source ships yet).
        val east = RadarGeometry.project(0.0, 0.0, 0.0, 1.0, 500.0, rotationDeg = 90.0)
        assertPlot(east, 0.0, -0.22)
    }

    @Test fun invalidInputRejected() {
        assertNull(RadarGeometry.project(0.0, 0.0, 91.0, 0.0, 10.0))
        assertNull(RadarGeometry.project(0.0, 0.0, 0.0, 181.0, 10.0))
        assertNull(RadarGeometry.project(Double.NaN, 0.0, 0.0, 0.0, 10.0))
        assertNull(RadarGeometry.project(0.0, 0.0, 0.0, 0.0, 0.0))
        assertNull(RadarGeometry.project(0.0, 0.0, 0.0, 0.0, Double.NaN))
    }

    @Test fun placeSortsNearestAndRadiusIsStable() {
        val near = station("NEAR", 0.0, 0.01)    // about 1.1 km east
        val mid = station("MID", 0.05, 0.0)      // about 5.6 km north
        val far = station("FAR", 0.0, 1.0)       // about 111 km east, outside 10 km
        val nopos = station("NOPOS", null, null)
        val placed = RadarGeometry.place(0.0, 0.0, listOf(far, mid, nopos, near), 10.0)
        assertEquals(listOf("NEAR", "MID"), placed.map { it.first.call })
        // The same station plots at the same place whatever else is in the list: the radius never follows the farthest station.
        val alone = RadarGeometry.place(0.0, 0.0, listOf(near), 10.0).single().second
        assertEquals(alone.x, placed[0].second.x, 1e-12); assertEquals(alone.y, placed[0].second.y, 1e-12)
        // Stale or fresh, age does not move a point: agoSeconds is display text only.
        val stale = RadarGeometry.place(0.0, 0.0, listOf(near.copy(agoSeconds = 86_400)), 10.0).single().second
        assertEquals(alone.x, stale.x, 1e-12); assertEquals(alone.distanceKm, stale.distanceKm, 1e-12)
    }

    @Test fun antipodalDistanceStaysFinite() {
        val d = Geo.distanceKm(0.0, 0.0, 0.0, 180.0)
        assertTrue(d.isFinite()); assertEquals(20_015.0, d, 5.0)
    }
}
