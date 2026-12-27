// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.pocsag

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PocsagScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun choosesNumericForFunctionZeroAndFiltersAlphaControls() {
        val numeric = PocsagPage(1200, 123, 0, "noise", "12345", 0, false, 0)
        val alpha = numeric.copy(address = 456, function = 3, alpha = "hel\u0001lo", numeric = "67890")
        rule.setContent { PocsagView(PocsagState(pages = listOf(numeric, alpha)), {}, {}) }
        rule.onNodeWithText("12345").assertExists()
        rule.onNodeWithText("hello").assertExists()
    }
}
