// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.lodestone.companion.data.Basemap
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.Station
import dev.lodestone.companion.repoFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun testStationsWithoutPositionAreNotPlotted() {
        show(listOf(placed, unplaced), radio(0.0, 0.0), null, null)
        rule.onNodeWithTag("station-N0TST-1").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("station-N0TST-2").fetchSemanticsNodes().size)
        rule.onNodeWithTag("map-unpositioned").assertIsDisplayed()
    }

    @Test fun testNoPositionBanner() {
        show(listOf(placed), radio(null, null), null, null)
        rule.onNodeWithTag("map-no-position").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("station-N0TST-1").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("map-radio").fetchSemanticsNodes().size)
    }

    @Test fun testTapSelectsStation() {
        show(listOf(placed), radio(0.0, 0.0), null, null)
        rule.onNodeWithTag("station-label-N0TST-1").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("station-ring-N0TST-1").fetchSemanticsNodes().size)
        rule.onNodeWithTag("station-N0TST-1").performClick()
        rule.onNodeWithTag("map-card").assertIsDisplayed()
        rule.onNodeWithTag("station-ring-N0TST-1").assertIsDisplayed()
        assertEquals(2, rule.onAllNodesWithText("N0TST-1").fetchSemanticsNodes().size)
        rule.onNodeWithText("open ocean").assertIsDisplayed()
        rule.onNodeWithText("km", substring = true).assertIsDisplayed()
    }

    @Test fun testStationAcrossAntimeridianStaysOnScreen() {
        val across = Station("N0TST-1", "Boat", 30, 1, 0.0, -179.0, "WIDE1-1", "west")
        show(listOf(across), radio(0.0, 179.0), null, null)
        rule.onNodeWithTag("station-N0TST-1").assertIsDisplayed()
        rule.onNodeWithTag("station-label-N0TST-1").assertIsDisplayed()
        rule.onNodeWithTag("map-radio").assertIsDisplayed()
    }

    @Test fun testCreditLineNamesNaturalEarth() {
        show(emptyList(), radio(null, null), null, null)
        assertEquals("Natural Earth", textOf("map-credit"))
    }

    @Test fun testScaleBarLabelsMiles() {
        show(emptyList(), radio(0.0, -160.0), null, null)
        val label = textOf("map-scale")
        assertTrue(label, label.contains("mi"))
        assertFalse(label, label.contains("km"))
    }

    @Test fun testPolygonHoleIsSubtracted() {
        val poly = repoFile("tools/lodestone/map/fixtures/hole-pixel-poly.bin").inputStream().use { Basemap.load(it) }
        val line = repoFile("tools/lodestone/map/fixtures/hole-pixel-line.bin").inputStream().use { Basemap.load(it) }
        assertNotNull(poly)
        assertNotNull(line)
        val basemap = Basemap(poly!!.layers + line!!.layers)
        val holeView = View(10.0, 175.0, 3.0)
        val worldView = View(0.0, 0.0, 0.0)
        val camera = mutableStateOf(holeView)
        rule.setContent {
            LodestoneTheme(false) {
                MapScreen(emptyList(), null, basemap, forcedView = camera.value)
            }
        }
        rule.waitForIdle()
        val hole = colorAt(10.0, 177.5, holeView)
        val land = colorAt(10.0, 172.0, holeView)
        assertEquals("hole pixel ${hex(hole)}", MapInk.WATER, hole)
        assertEquals("land pixel ${hex(land)}", MapInk.LAND, land)
        camera.value = worldView
        rule.waitForIdle()
        val stroke = colorAt(40.0, 5.0, worldView)
        val above = colorAt(40.0, 5.0, worldView, dy = -12)
        assertEquals("stroke pixel ${hex(stroke)}", MapInk.STROKE, stroke)
        assertTrue("north pixel ${hex(above)}", above != MapInk.LAND)
        assertTrue("no edges", MapEdges.spans.isNotEmpty())
        assertTrue("canvas width ${MapEdges.width}", MapEdges.width / 2f < 250f)
        val wide = MapEdges.spans.filter { it > MapEdges.width / 2f }
        assertTrue("wide edges $wide", wide.isEmpty())
    }

    private val placed = Station("N0TST-1", "Boat", 30, 1, 0.2, 0.2, "WIDE1-1", "open ocean")
    private val unplaced = Station("N0TST-2", "Boat", 90, 1, null, null, "WIDE1-1", "no position")

    private fun radio(lat: Double?, lon: Double?) = RadioState(0, 0, 80, 7400, 2, 6, lat, lon, emptyList())

    private fun show(stations: List<Station>, radio: RadioState?, basemap: Basemap?, forced: View?) {
        rule.setContent {
            LodestoneTheme(false) {
                MapScreen(stations, radio, basemap, forcedView = forced)
            }
        }
        rule.waitForIdle()
    }

    private fun textOf(tag: String): String {
        val node = rule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
    }

    private fun colorAt(lat: Double, lon: Double, view: View, dy: Int = 0): Int {
        rule.waitForIdle()
        val bounds = rule.onNodeWithTag("map-canvas").fetchSemanticsNode().boundsInWindow
        val p = MapProjection.project(lat, lon, view, bounds.width, bounds.height)
        val bmp = grab()
        val x = (bounds.left + p.x).roundToInt()
        val y = (bounds.top + p.y).roundToInt() + dy
        assertTrue("pixel $x,$y outside ${bmp.width}x${bmp.height} bounds $bounds", x in 0 until bmp.width && y in 0 until bmp.height)
        return bmp.getPixel(x, y)
    }

    private fun grab(): Bitmap {
        rule.waitForIdle()
        val window = rule.activity.window
        val view = window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        var result = -1
        PixelCopy.request(window, bmp, { result = it }, Handler(Looper.getMainLooper()))
        shadowOf(Looper.getMainLooper()).idle()
        if (result != PixelCopy.SUCCESS) {
            bmp.eraseColor(0)
            view.draw(Canvas(bmp))
        }
        return bmp
    }

    private fun hex(color: Int) = Integer.toHexString(color)
}
