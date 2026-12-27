// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w320dp-h891dp-mdpi", fontScale = 2f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AprsTabFitTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun testSevenAprsLabelsFitAt320dpFontScale2() {
        rule.setContent {
            LodestoneTheme(false) {
                AprsScreen(AprsTab.Stations, {}, ConnectionUi(), null, emptyList(), emptyList(), null, AppActions()) {}
            }
        }
        rule.waitForIdle()
        val row = rule.onNodeWithTag("aprs-tabs").fetchSemanticsNode().boundsInRoot
        assertEquals(7, AprsTab.entries.size)
        for (tab in AprsTab.entries) {
            val node = rule.onNodeWithText(tab.label).fetchSemanticsNode()
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
            assertEquals(tab.label, text)
            assertFalse(text.contains("\u2026"))
            assertFalse(text.contains("..."))
            val bounds = node.boundsInRoot
            assertTrue("left $bounds vs $row", bounds.left >= row.left - 1f)
            assertTrue("right $bounds vs $row", bounds.right <= row.right + 1f)
            assertTrue("top $bounds vs $row", bounds.top >= row.top - 1f)
            assertTrue("bottom $bounds vs $row", bounds.bottom <= row.bottom + 1f)
            assertTrue("width ${bounds.width}", bounds.width > 4f)
        }
    }
}
