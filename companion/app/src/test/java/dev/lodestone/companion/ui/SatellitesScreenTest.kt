// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.sat.*
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class SatellitesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun res(n: String) = javaClass.getResourceAsStream("/sat/$n")!!.readBytes().toString(Charsets.UTF_8)
    private val start = JSONObject(res("reference.json")).getDouble("start").toLong()
    private val state = SatState(OmmJson.parse(res("amateur.json")).sets, SatNogs.parse(res("satnogs-transmitters.json")), elementsSource = "CelesTrak", elementsAt = start - 600, transmittersAt = start - 600)
    private val ui = SatUiBuilder.build(state, 45.3, -75.7, SatSubsetParams(maxCount = 6), start)

    private class Rec : AppActions() {
        var synced = 0; var refreshed = 0; val pins = ArrayList<Int>()
        override fun satSync() { synced++ }
        override fun satRefresh() { refreshed++ }
        override fun satTogglePin(norad: Int) { pins.add(norad) }
    }

    private fun show(u: SatUi, c: ConnectionUi, a: AppActions) = rule.setContent { SatellitesScreen(u, c, a, ZoneOffset.UTC) }

    @Test fun connectedInLinkModeSends() {
        val a = Rec()
        show(ui, ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link), a)
        rule.onNodeWithTag("sat-sync").assertIsEnabled().assertTextContains("Send 6 satellites", substring = true).performScrollTo().performClick()
        assertEquals(1, a.synced)
        rule.onNodeWithTag("sat-refresh").performScrollTo().performClick(); assertEquals(1, a.refreshed)
        rule.onNodeWithTag("pin-27607").performScrollTo().performClick(); assertEquals(listOf(27607), a.pins)
        rule.onNodeWithTag("sat-credits").performScrollTo().assertTextContains("CC BY-SA 4.0", substring = true)
        rule.onAllNodesWithText("SO-50", substring = true).onFirst().assertExists()
        assertTrue(rule.onAllNodes(SemanticsMatcher("a pass of SO-50") { androidx.compose.ui.semantics.SemanticsProperties.TestTag in it.config && it.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag].startsWith("pass-27607-") }).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun kissAndDisconnectedDoNotSend() {
        show(ui, ConnectionUi(stage = Stage.Ready, mode = LinkMode.Kiss), Rec())
        rule.onNodeWithTag("sat-sync").assertIsNotEnabled()
        rule.onNodeWithText("KISS mode is on", substring = true).assertExists()
    }

    @Test fun offlineAndEmpty() {
        show(SatUi(lastError = "CelesTrak: Unable to resolve host"), ConnectionUi(), Rec())
        rule.onNodeWithTag("sat-offline").assertExists()
        rule.onNodeWithTag("sat-empty").performScrollTo().assertExists()
        rule.onNodeWithTag("sat-sync").assertIsNotEnabled()
    }
}
