// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.sonde.SondeFix
import dev.lodestone.companion.sonde.SondeKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RadiosondeScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun listenTogglesAndListsAFix() {
        val calls = mutableListOf<Boolean>()
        val actions = object : AppActions() {
            override fun radiosondeListen(enabled: Boolean) { calls += enabled }
        }
        val fix = SondeFix(SondeKind.M10, 7, 460_500_000, -1_611_000_000, 284_100, checksumOk = true, monoMs = 0)
        rule.setContent {
            LodestoneTheme(false) {
                RadiosondeScreen(RadiosondeUi(listening = false, fixes = listOf(fix)), actions)
            }
        }
        rule.onNodeWithTag("screen-radiosonde").assertExists()
        rule.onNodeWithTag("radiosonde-fix").assertExists()
        rule.onNodeWithTag("radiosonde-listen").performClick()
        assertEquals(listOf(true), calls)
    }

    @Test fun outOfRangeFixDoesNotRenderRawCoordinates() {
        val bad = SondeFix(SondeKind.M10, 9, 1_200_000_000, -1_611_000_000, 284_100, checksumOk = true, monoMs = 0)
        rule.setContent {
            LodestoneTheme(false) {
                RadiosondeScreen(RadiosondeUi(listening = false, fixes = listOf(bad)), object : AppActions() {})
            }
        }
        rule.onNodeWithText("120.00000", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Invalid position").assertExists()
    }
}
