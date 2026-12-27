// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.data.Basemap
import dev.lodestone.companion.data.Feature
import dev.lodestone.companion.protocol.Geo
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.Station
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** Opaque map colors. Tests compare these ARGB values to the bitmap. */
object MapInk {
    val WATER: Int = 0xFFD7E7F2.toInt()
    val LAND: Int = 0xFFC8D7A8.toInt()
    val STROKE: Int = 0xFF1C3D5A.toInt()
}

/** Screen-x span of each path edge from the last [MapScreen] draw. The test reads this. */
object MapEdges {
    val spans = ArrayList<Float>()
    var width: Float = 0f
    fun clear() {
        spans.clear()
        width = 0f
    }
}

private const val METERS_PER_MILE = 1609.344
private val SCALE_MILES = doubleArrayOf(0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0)

/**
 * Offline station map. [forcedView] pins the camera for tests; gestures and the three
 * buttons then do nothing. The phone's location is never read.
 */
@Composable
fun MapScreen(
    stations: List<Station>,
    radio: RadioState?,
    basemap: Basemap?,
    modifier: Modifier = Modifier.fillMaxSize(),
    forcedView: View? = null,
) {
    val radioLat = radio?.latitude
    val radioLon = radio?.longitude
    val hasRadio = radioLat != null && radioLon != null
    // First fix centers. Later coordinate jitter must not throw away a pan or zoom.
    var view by remember(hasRadio) { mutableStateOf(initialView(radioLat, radioLon)) }
    val camera = forcedView ?: view
    val latest = rememberUpdatedState(view)
    var selected by remember { mutableStateOf<Station?>(null) }
    val density = LocalDensity.current
    val missing = stations.count { it.lat == null || it.lon == null }

    Box(modifier.clipToBounds()) {
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag("map-canvas")
                .pointerInput(forcedView) {
                    if (forcedView != null) return@pointerInput
                    detectTransformGestures { _, pan, zoom, _ ->
                        val cur = latest.value
                        val z = (cur.zoom + ln(zoom.toDouble()) / ln(2.0)).coerceIn(0.0, 12.0)
                        view = MapProjection.dragged(cur, pan.x, pan.y, size.width.toFloat(), size.height.toFloat(), z)
                    }
                },
        ) {
            val native = drawContext.canvas.nativeCanvas
            MapEdges.clear()
            MapEdges.width = size.width
            native.drawRect(0f, 0f, size.width, size.height, fill(MapInk.WATER))
            // Compose Canvas does not clip nativeCanvas. Land and coast stay inside the map.
            native.save()
            native.clipRect(0f, 0f, size.width, size.height)
            try {
                val layers = basemap?.layers.orEmpty()
                for (layer in layers) {
                    if (layer.kind != 1) continue
                    for (feature in layer.features) {
                        native.drawPath(polygonPath(feature, camera, size.width, size.height), fill(MapInk.LAND))
                    }
                }
                val stroke = stroke()
                for (layer in layers) {
                    if (layer.kind != 0) continue
                    for (feature in layer.features) {
                        for (ring in feature.rings) {
                            val path = Path()
                            linePath(path, ring.points, camera, size.width, size.height, close = false)
                            native.drawPath(path, stroke)
                        }
                    }
                }
            } finally {
                native.restore()
            }
        }
        Box(Modifier.fillMaxSize().clipToBounds()) {
            if (hasRadio) {
                val rw = radioLon
                val rh = radioLat
                stations.forEach { station ->
                    val lat = station.lat ?: return@forEach
                    val lon = station.lon ?: return@forEach
                    BoxWithConstraintsProject(camera, lat, lon) { pt ->
                        val half = with(density) { 8.dp.roundToPx() }
                        Box(Modifier.offset { IntOffset(pt.x.roundToInt() - half, pt.y.roundToInt() - half) }) {
                            if (selected?.call == station.call) {
                                Box(
                                    Modifier
                                        .offset((-5).dp, (-5).dp)
                                        .size(26.dp)
                                        .border(2.dp, Color(MapInk.STROKE), CircleShape)
                                        .testTag("station-ring-${station.call}"),
                                )
                            }
                            Box(
                                Modifier
                                    .size(16.dp)
                                    .background(Color(MapInk.STROKE), CircleShape)
                                    .clickable { selected = station }
                                    .testTag("station-${station.call}"),
                            )
                            Text(
                                station.call,
                                modifier = Modifier.offset(x = 20.dp).testTag("station-label-${station.call}"),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
                BoxWithConstraintsProject(camera, rh, rw) { pt ->
                    val half = with(density) { 6.dp.roundToPx() }
                    Box(
                        Modifier
                            .offset { IntOffset(pt.x.roundToInt() - half, pt.y.roundToInt() - half) }
                            .size(12.dp)
                            .background(Color(0xFF8C2F2F), CircleShape)
                            .testTag("map-radio"),
                    )
                }
            }
        }
        if (!hasRadio) {
            Text(
                "No radio position. The basemap is shown. This phone's location is not used.",
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(8.dp)
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    .padding(8.dp)
                    .testTag("map-no-position"),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val picked = selected
            if (hasRadio && picked != null) {
                StationCard(picked, radioLat, radioLon)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (forcedView == null) view = view.copy(zoom = (view.zoom + 1.0).coerceAtMost(12.0)) }, modifier = Modifier.testTag("map-zoom-in")) { Text("In") }
                Button(onClick = { if (forcedView == null) view = view.copy(zoom = (view.zoom - 1.0).coerceAtLeast(0.0)) }, modifier = Modifier.testTag("map-zoom-out")) { Text("Out") }
                Button(onClick = { if (forcedView == null) view = initialView(radioLat, radioLon) }, modifier = Modifier.testTag("map-recenter")) { Text("Center") }
            }
            val (label, barPx) = scaleBar(camera)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .width(with(density) { barPx.toDp() })
                        .height(4.dp)
                        .background(MaterialTheme.colorScheme.onSurface),
                )
                Text(label, modifier = Modifier.testTag("map-scale"), fontWeight = FontWeight.Medium)
            }
            Text("Natural Earth", modifier = Modifier.testTag("map-credit"), style = MaterialTheme.typography.bodySmall)
            if (hasRadio && missing > 0) {
                val noun = if (missing == 1) "station has" else "stations have"
                Text(
                    "$missing $noun no position",
                    modifier = Modifier.testTag("map-unpositioned"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun BoxWithConstraintsProject(camera: View, lat: Double, lon: Double, content: @Composable (Pt) -> Unit) {
    // Short side of the antimeridian. Do not wrap the sum: an out-of-range longitude is that side.
    val plottedLon = camera.lon + MapProjection.shortWay(camera.lon, lon)
    Box(Modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val pt = MapProjection.project(lat, plottedLon, camera, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            content(pt)
        }
    }
}

@Composable
private fun StationCard(station: Station, radioLat: Double, radioLon: Double) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(8.dp).testTag("map-card")) {
        Text(station.call, fontWeight = FontWeight.Bold)
        Text(station.comment.ifBlank { station.symbol }, style = MaterialTheme.typography.bodySmall)
        val lat = station.lat
        val lon = station.lon
        if (lat != null && lon != null) {
            Text(String.format(Locale.US, "%.1f km", Geo.distanceKm(radioLat, radioLon, lat, lon)), fontWeight = FontWeight.Medium)
            val bearing = Geo.bearingDeg(radioLat, radioLon, lat, lon)
            Text("${bearing.roundToInt()}° ${Geo.compass(bearing)}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun initialView(lat: Double?, lon: Double?): View =
    if (lat != null && lon != null) View(lat, lon, 3.0) else View(0.0, 0.0, 1.0)

private fun scaleBar(view: View): Pair<String, Float> {
    val metresPerPixel = MapProjection.metresPerPixel(view.lat, view.zoom).coerceAtLeast(1e-6)
    var miles = SCALE_MILES.last()
    var pixels = (miles * METERS_PER_MILE / metresPerPixel).toFloat()
    for (candidate in SCALE_MILES) {
        val px = candidate * METERS_PER_MILE / metresPerPixel
        if (px >= 96.0) {
            miles = candidate
            pixels = px.toFloat()
            break
        }
    }
    val label = if (miles < 1.0) String.format(Locale.US, "%.1f mi", miles) else String.format(Locale.US, "%.0f mi", miles)
    return label to pixels.coerceIn(8f, 280f)
}

private fun fill(color: Int) = Paint().apply {
    isAntiAlias = false
    style = Paint.Style.FILL
    this.color = color
}

private fun stroke() = Paint().apply {
    isAntiAlias = false
    style = Paint.Style.STROKE
    strokeWidth = 5f
    strokeCap = Paint.Cap.BUTT
    strokeJoin = Paint.Join.MITER
    color = MapInk.STROKE
}

private fun polygonPath(feature: Feature, view: View, width: Float, height: Float): Path {
    val path = Path()
    path.fillType = Path.FillType.EVEN_ODD
    for (ring in feature.rings) {
        linePath(path, ring.points, view, width, height, close = true)
    }
    return path
}

/**
 * Walk [points] in short-way longitude. A 0 difference is never a divisor.
 * A polar break (short-way 0, raw gap over 180) is not a segment: a closed ring
 * is rotated so that break lies between the contour ends. The fill meets there,
 * and [MapEdges] does not record an edge across the world.
 */
private fun linePath(
    path: Path,
    points: List<Pair<Double, Double>>,
    view: View,
    width: Float,
    height: Float,
    close: Boolean,
) {
    val thin = MapProjection.thin(points, view, width, height, 0.75f)
    if (thin.isEmpty()) return
    val src = if (close) rotateClosedPolar(thin) else thin
    var prevLon = src[0].second
    var unwrapped = prevLon
    var prev = MapProjection.project(src[0].first, unwrapped, view, width, height)
    val first = prev
    path.moveTo(prev.x, prev.y)
    for (i in 1 until src.size) {
        val cur = src[i]
        unwrapped += MapProjection.shortWay(prevLon, cur.second)
        val next = MapProjection.project(cur.first, unwrapped, view, width, height)
        MapEdges.spans.add(abs(next.x - prev.x))
        path.lineTo(next.x, next.y)
        prevLon = cur.second
        prev = next
    }
    if (close) {
        val span = abs(first.x - prev.x)
        val halfWorld = (MapProjection.world(view.zoom) / 2.0).toFloat()
        if (span <= halfWorld) {
            MapEdges.spans.add(span)
            path.close()
        }
    }
}

/** True when the segment is the pinned pole edge: same meridian, opposite labels. */
private fun polarBreak(a: Pair<Double, Double>, b: Pair<Double, Double>): Boolean {
    if (abs(b.second - a.second) <= 180.0) return false
    return abs(MapProjection.shortWay(a.second, b.second)) < 1e-6
}

/**
 * Put a polar break between the last point and the first. The coast then runs
 * one way around the primary world, and the pole is the contour join.
 */
private fun rotateClosedPolar(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
    var at = -1
    for (i in 1 until points.size) {
        if (polarBreak(points[i - 1], points[i])) at = i
    }
    if (at <= 0) return points
    val out = ArrayList<Pair<Double, Double>>(points.size)
    out.addAll(points.subList(at, points.size))
    val head = points.subList(0, at)
    if (out.isNotEmpty() && head.isNotEmpty()) {
        val last = out.last()
        val start = head.first()
        if (abs(last.first - start.first) < 1e-6 && abs(last.second - start.second) < 1e-6) {
            out.removeAt(out.lastIndex)
        }
    }
    out.addAll(head)
    return out
}
