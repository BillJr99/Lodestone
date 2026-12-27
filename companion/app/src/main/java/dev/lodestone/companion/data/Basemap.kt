// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One ring. Points are (latitude, longitude) in degrees. */
data class Ring(val points: List<Pair<Double, Double>>)

/** One feature. For a polygon the first ring is the outer and later rings are holes. */
data class Feature(val rings: List<Ring>)

/** Longitude span treats 180 and -180 as the same meridian and keeps the smaller arc. */
data class Bounds(
    val latMin: Double,
    val latMax: Double,
    val lonWest: Double,
    val lonEast: Double,
    val lonDegrees: Double,
)

/** One binary layer. Kind 1 is a polygon fill. Kind 0 is a stroke. */
data class Layer(val source: Int, val kind: Int, val features: List<Feature>, val bounds: Bounds)

/** Every layer the map draws. [load] reads one layer and returns null on a bad file. */
class Basemap(val layers: List<Layer>) {
    val features: List<Feature> get() = layers.firstOrNull()?.features ?: emptyList()
    val bounds: Bounds get() = layers.firstOrNull()?.bounds ?: EMPTY_BOUNDS
    val kind: Int get() = layers.firstOrNull()?.kind ?: 0
    val source: Int get() = layers.firstOrNull()?.source ?: 0

    companion object {
        const val MAX_POINTS = 200_000
        const val MAX_RINGS = 10_000
        private val EMPTY_BOUNDS = Bounds(0.0, 0.0, 0.0, 0.0, 0.0)

        fun load(stream: InputStream): Basemap? = parse(stream.readBytes())?.let { Basemap(listOf(it)) }

        private fun parse(bytes: ByteArray): Layer? {
            if (bytes.size < 28) return null
            if (bytes[0] != 'L'.code.toByte() || bytes[1] != 'S'.code.toByte() ||
                bytes[2] != 'B'.code.toByte() || bytes[3] != 'M'.code.toByte()
            ) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(4)
            val version = buf.int
            if (version != 2) return null
            val source = buf.int
            val kind = buf.int
            val featureCount = buf.int
            val ringCount = buf.int
            val pointCount = buf.int
            if (featureCount < 0 || ringCount < 0 || pointCount < 0) return null
            if (pointCount > MAX_POINTS || ringCount > MAX_RINGS || featureCount > MAX_RINGS) return null
            if (kind != 0 && kind != 1) return null
            if (featureCount == 0 && (ringCount != 0 || pointCount != 0)) return null
            val expected = 28L + featureCount * 4L + ringCount * 4L + pointCount * 8L
            if (expected != bytes.size.toLong()) return null
            val featureAt = IntArray(featureCount) { buf.int }
            val ringAt = IntArray(ringCount) { buf.int }
            if (featureCount > 0 && featureAt[0] != 0) return null
            if (ringCount > 0 && ringAt[0] != 0) return null
            if (kind == 1 && featureCount > 0 && ringCount == 0) return null
            for (i in featureAt.indices) {
                if (i > 0 && featureAt[i] <= featureAt[i - 1]) return null
                val end = if (i + 1 < featureCount) featureAt[i + 1] else ringCount
                if (featureAt[i] > ringCount || end > ringCount || end <= featureAt[i]) return null
            }
            for (i in ringAt.indices) {
                if (i > 0 && ringAt[i] <= ringAt[i - 1]) return null
                val end = if (i + 1 < ringCount) ringAt[i + 1] else pointCount
                if (ringAt[i] > pointCount || end > pointCount || end - ringAt[i] < 4) return null
            }
            val points = ArrayList<Pair<Double, Double>>(pointCount)
            repeat(pointCount) {
                val lat = buf.int / 1e7
                val lon = buf.int / 1e7
                points.add(lat to lon)
            }
            val features = ArrayList<Feature>(featureCount)
            for (i in featureAt.indices) {
                val end = if (i + 1 < featureCount) featureAt[i + 1] else ringCount
                val rings = ArrayList<Ring>(end - featureAt[i])
                for (r in featureAt[i] until end) {
                    val stop = if (r + 1 < ringCount) ringAt[r + 1] else pointCount
                    rings.add(Ring(points.subList(ringAt[r], stop).toList()))
                }
                features.add(Feature(rings))
            }
            return Layer(source, kind, features, boundsOf(points))
        }

        private fun boundsOf(points: List<Pair<Double, Double>>): Bounds {
            if (points.isEmpty()) return EMPTY_BOUNDS
            var latMin = Double.POSITIVE_INFINITY
            var latMax = Double.NEGATIVE_INFINITY
            val longitudes = ArrayList<Double>(points.size)
            for ((lat, lon) in points) {
                if (lat < latMin) latMin = lat
                if (lat > latMax) latMax = lat
                val mapped = if (lon <= -180.0) 180.0 else lon.coerceIn(-180.0, 180.0)
                longitudes.add(mapped)
            }
            val unique = longitudes.distinct().sorted()
            if (unique.size <= 1) {
                val only = unique.firstOrNull() ?: 0.0
                return Bounds(latMin, latMax, only, only, 0.0)
            }
            var maxGap = unique[0] + 360.0 - unique.last()
            var gapAt = unique.lastIndex
            for (i in 0 until unique.lastIndex) {
                val gap = unique[i + 1] - unique[i]
                if (gap > maxGap) {
                    maxGap = gap
                    gapAt = i
                }
            }
            val west = if (gapAt == unique.lastIndex) unique[0] else unique[gapAt + 1]
            val east = unique[gapAt]
            return Bounds(latMin, latMax, west, east, 360.0 - maxGap)
        }
    }
}
