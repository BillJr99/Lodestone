// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh

/** A pixel in the map canvas. */
data class Pt(val x: Float, val y: Float)

/** Camera: center latitude, center longitude, Web Mercator zoom. */
data class View(val lat: Double, val lon: Double, val zoom: Double)

/**
 * Web Mercator for the station map. No Android types. Longitude is not normalised here:
 * a value outside [-180, 180] is the unwrapped side of a seam, and the draw uses that.
 */
object MapProjection {
    const val MAX_LAT = 85.0511287798066
    private const val METRES_PER_PIXEL_Z0 = 156543.03392804097

    fun world(zoom: Double): Double = 256.0 * 2.0.pow(zoom)

    fun project(lat: Double, lon: Double, view: View, width: Float, height: Float): Pt {
        val w = world(view.zoom)
        val x = mercX(lon, w)
        val y = mercY(lat, w)
        val vx = mercX(view.lon, w)
        val vy = mercY(view.lat, w)
        return Pt((width / 2.0 + (x - vx)).toFloat(), (height / 2.0 + (y - vy)).toFloat())
    }

    /** Camera after a drag of [panX], [panY] pixels. Y grows downward. The shift uses [unproject]. */
    fun dragged(view: View, panX: Float, panY: Float, width: Float, height: Float, zoom: Double): View {
        val w = width.coerceAtLeast(1f)
        val h = height.coerceAtLeast(1f)
        val (lat, lon) = unproject(Pt(w / 2f - panX, h / 2f - panY), view, w, h)
        return View(lat.coerceIn(-MAX_LAT, MAX_LAT), wrapLon(lon), zoom)
    }

    fun unproject(p: Pt, view: View, width: Float, height: Float): Pair<Double, Double> {
        val w = world(view.zoom)
        val x = mercX(view.lon, w) + (p.x - width / 2.0)
        val y = mercY(view.lat, w) + (p.y - height / 2.0)
        val lon = x / w * 360.0 - 180.0
        val lat = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / w))))
        return lat to lon
    }

    fun metresPerPixel(lat: Double, zoom: Double): Double {
        val clamped = lat.coerceIn(-MAX_LAT, MAX_LAT)
        return METRES_PER_PIXEL_Z0 * cos(Math.toRadians(clamped)) / 2.0.pow(zoom)
    }

    /** Short-way longitude difference in (-180, 180]. A result of 0 is not a divisor. */
    fun shortWay(a: Double, b: Double): Double {
        var r = (b - a + 540.0) % 360.0
        if (r < 0) r += 360.0
        return r - 180.0
    }

    fun wrapLon(lon: Double): Double {
        var x = lon
        while (x > 180.0) x -= 360.0
        while (x < -180.0) x += 360.0
        return x
    }

    /**
     * Drop vertices closer than [minPx] to the previous kept vertex. The first and last
     * points always stay. This is draw-time only: it does not change the fill.
     */
    fun thin(
        points: List<Pair<Double, Double>>,
        view: View,
        width: Float,
        height: Float,
        minPx: Float,
    ): List<Pair<Double, Double>> {
        if (points.size <= 2) return points
        val out = ArrayList<Pair<Double, Double>>(points.size)
        out.add(points[0])
        var last = project(points[0].first, points[0].second, view, width, height)
        val min2 = minPx * minPx
        for (i in 1 until points.lastIndex) {
            val p = project(points[i].first, points[i].second, view, width, height)
            val dx = p.x - last.x
            val dy = p.y - last.y
            if (dx * dx + dy * dy >= min2) {
                out.add(points[i])
                last = p
            }
        }
        out.add(points.last())
        return out
    }

    fun decimate(
        points: List<Pair<Double, Double>>,
        view: View,
        width: Float,
        height: Float,
        minPx: Float,
    ): List<Pt> = thin(points, view, width, height, minPx).map { project(it.first, it.second, view, width, height) }

    private fun mercX(lon: Double, world: Double): Double = (lon + 180.0) / 360.0 * world

    private fun mercY(lat: Double, world: Double): Double {
        val c = lat.coerceIn(-MAX_LAT, MAX_LAT)
        val s = sin(Math.toRadians(c))
        return (0.5 - ln((1.0 + s) / (1.0 - s)) / (4.0 * PI)) * world
    }
}
