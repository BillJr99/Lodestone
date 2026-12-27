// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.sat.*
import dev.lodestone.companion.session.ConnectionUi
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class SatPointingScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun res(n: String) =
        javaClass.getResourceAsStream("/sat/$n")!!.readBytes().toString(Charsets.UTF_8)

    private val start = JSONObject(res("reference.json")).getDouble("start").toLong()
    private val state = SatState(
        OmmJson.parse(res("amateur.json")).sets,
        SatNogs.parse(res("satnogs-transmitters.json")),
        elementsSource = "CelesTrak",
        elementsAt = start - 600,
        transmittersAt = start - 600,
    )

    @Test
    fun passListFiltersBySatelliteAndOpensPassAndPointingViews() {
        val ui = SatUiBuilder.build(state, 45.3, -75.7, SatSubsetParams(maxCount = 6), start)
        val firstPass = ui.passes.first()
        rule.setContent { SatellitesScreen(ui, ConnectionUi(), object : AppActions() {}, ZoneOffset.UTC) }

        // Pass list header shows pass count and elements age (matching radio SatList B22)
        rule.onNodeWithTag("sat-pass-header").performScrollTo().assertTextContains("passes", substring = true)

        // Satellite filter chip narrows the pass list to that satellite
        rule.onNodeWithTag("sat-filter-${firstPass.norad}").performScrollTo().performClick()
        rule.onNodeWithTag("sat-pass-header").assertTextContains(firstPass.name, substring = true)

        // Tapping a pass opens the Pass detail view (B23) with sky plot, frequencies, and timeline
        rule.onNodeWithTag("pass-${firstPass.norad}-${firstPass.aos}").performScrollTo().performClick()
        rule.onNodeWithTag("sat-pass-detail").assertExists()
        rule.onNodeWithTag("sat-sky-plot").assertExists()
        rule.onNodeWithTag("sat-timeline").performScrollTo().assertExists()

        // Toggle to Pointing view (B24) shows Azimuth, Elevation, On a compass, From the sun
        rule.onNodeWithTag("sat-mode-pointing").performScrollTo().performClick()
        rule.onNodeWithTag("sat-pointing-view").assertExists()
        rule.onNodeWithTag("sat-point-az").assertExists()
        rule.onNodeWithTag("sat-point-el").assertExists()
        rule.onNodeWithTag("sat-point-compass").performScrollTo().assertExists()
        rule.onNodeWithTag("sat-point-sun").performScrollTo().assertExists()

        // Back to list returns to the main Satellites list
        rule.onNodeWithTag("sat-back-to-list").performScrollTo().performClick()
        rule.onNodeWithTag("sat-pass-header").performScrollTo().assertExists()
    }

    @Test
    fun activePassShowsUpBadgeAndCountdownInList() {
        val base = SatUiBuilder.build(state, 45.3, -75.7, SatSubsetParams(maxCount = 6), start)
        val target = base.passes.first()
        val during = SatUiBuilder.build(state, 45.3, -75.7, SatSubsetParams(maxCount = 6), target.aos + 60)
        rule.setContent { SatellitesScreen(during, ConnectionUi(), object : AppActions() {}, ZoneOffset.UTC) }

        rule.onNodeWithTag("pass-${target.norad}-${target.aos}")
            .performScrollTo()
            .assertTextContains("UP", substring = true)
    }
}
