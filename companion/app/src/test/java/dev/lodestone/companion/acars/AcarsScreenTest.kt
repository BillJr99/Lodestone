// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.acars

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.ui.AppActions
import dev.lodestone.companion.ui.AppContent
import dev.lodestone.companion.ui.AppUiState
import dev.lodestone.companion.ui.LodestoneTheme
import dev.lodestone.companion.ui.Nav
import dev.lodestone.companion.ui.Tab
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class AcarsScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun frame() = AcarsFrame(
        mode = '2', reg = "C-FTJO", ack = '5', label = "H1", block = '1',
        msgno = "M01A", flight = "AC0123", text = "HELLO FERRITE 0123456789",
        up = false, more = false, crcOk = true, crc = 0, parity = 0,
    )

    @Test fun showsTheDecodedRegistrationFlightAndText() {
        rule.setContent { AcarsView(AcarsState(frames = listOf(frame())), {}, {}) }
        rule.onNodeWithTag("screen-acars").assertExists()
        rule.onNodeWithText("HELLO FERRITE 0123456789").assertExists()
        rule.onNodeWithTag("acars-frame-0").assertExists()
    }

    @Test fun moreOpensAcarsFromTheMenu() {
        rule.setContent {
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) { AppContent(AppUiState(), nav, { nav = it }, object : AppActions() {}) }
        }
        rule.onNodeWithTag("more-Pocsag").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("more-Acars").performScrollTo().performClick()
        rule.onNodeWithTag("screen-acars").assertIsDisplayed()
    }
}
