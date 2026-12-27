// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure geometry for the APRS radar: a fixed outer-ring radius (ExecPlan M1 Companion part), north-up by
 * default. A point outside the ring is hidden, never clamped to the edge; a point exactly on the ring
 * stays visible; a station at the origin sits in the middle with no bearing. [rotationDeg] rotates the
 * plot (a ground-track course for a future heading-up mode); with no course source the screen passes 0.
 */
object RadarGeometry {
    val RADIUS_STEPS_KM = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0)
    const val DEFAULT_RADIUS_KM = 10.0

    /** A plotted station: [x] east and [y] south in ring units (-1 to 1), so north is (0, -1). */
    data class Plot(val x: Double, val y: Double, val distanceKm: Double, val bearingDeg: Double?)

    fun normalizeDeg(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

    private fun sane(lat: Double, lon: Double) =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    /**
     * The plot for one station, or null when it cannot be shown at [radiusKm]: an invalid coordinate,
     * or a distance beyond the ring. Distances within a hair of the ring count as on it.
     */
    fun project(originLat: Double, originLon: Double, lat: Double, lon: Double, radiusKm: Double, rotationDeg: Double = 0.0): Plot? {
        if (!sane(originLat, originLon) || !sane(lat, lon) || !radiusKm.isFinite() || radiusKm <= 0.0) return null
        val km = Geo.distanceKm(originLat, originLon, lat, lon)
        if (!km.isFinite() || km > radiusKm * (1 + 1e-9)) return null
        if (km < 1e-9) return Plot(0.0, 0.0, 0.0, null)
        val bearing = Geo.bearingDeg(originLat, originLon, lat, lon)
        val shown = Math.toRadians(normalizeDeg(bearing - rotationDeg))
        val d = (km / radiusKm).coerceAtMost(1.0)
        return Plot(sin(shown) * d, -cos(shown) * d, km, bearing)
    }

    /** Positioned stations inside [radiusKm], nearest first; ties keep list order. No radius is derived from the stations. */
    fun place(originLat: Double, originLon: Double, stations: List<Station>, radiusKm: Double, rotationDeg: Double = 0.0): List<Pair<Station, Plot>> =
        stations.mapNotNull { s ->
            val la = s.lat; val lo = s.lon
            if (la == null || lo == null) null else project(originLat, originLon, la, lo, radiusKm, rotationDeg)?.let { s to it }
        }.sortedBy { it.second.distanceKm }
}
