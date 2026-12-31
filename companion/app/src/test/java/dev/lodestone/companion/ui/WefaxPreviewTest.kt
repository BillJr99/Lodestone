// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.wefax.WefaxDecoder
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class WefaxPreviewTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** [rows] packed rows, every pixel black, with the final byte's spare bits left clear. */
    private fun blackRows(rows: Int): ByteArray {
        val bits = rows * WefaxDecoder.PIXELS_PER_LINE
        val out = ByteArray((bits + 7) / 8) { -1 }
        val used = bits % 8
        if (used != 0) out[out.size - 1] = (out.last().toInt() and (0xFF shl (8 - used))).toByte()
        return out
    }

    @Test fun anEmptyRasterSaysItIsWaiting() {
        rule.setContent { LodestoneTheme(false) { WefaxPreview(snapshot = ByteArray(0), lineCount = 0) } }
        rule.onNodeWithText("Waiting for weather fax").assertIsDisplayed()
        rule.onNodeWithTag("wefax-preview").assertDoesNotExist()
    }

    @Test fun zeroLineCountSaysItIsWaitingEvenWithPackedBytes() {
        rule.setContent { LodestoneTheme(false) { WefaxPreview(blackRows(2), lineCount = 0) } }
        rule.onNodeWithText("Waiting for weather fax").assertIsDisplayed()
        rule.onNodeWithTag("wefax-preview").assertDoesNotExist()
    }

    @Test fun aSyntheticRasterReportsEveryRowAndStopsWaiting() {
        rule.setContent { LodestoneTheme(false) { WefaxPreview(blackRows(3), lineCount = 3) } }
        rule.onNodeWithText("Waiting for weather fax").assertDoesNotExist()
        rule.onNodeWithTag("wefax-preview").assertIsDisplayed()
    }

    @Test fun theLineCountBoundsTheRowsWhenTheSnapshotHasMore() {
        assertEquals(2, weatherFaxBitmap(blackRows(3), 2)?.height)
    }

    @Test fun theRowCountCapsAtMaxLines() {
        val extra = WefaxDecoder.MAX_LINES + 1
        assertEquals(WefaxDecoder.MAX_LINES, weatherFaxBitmap(blackRows(extra), extra)?.height)
    }

    @Test fun onlyCompletePackedRowsAreDrawn() {
        assertEquals(1, weatherFaxBitmap(blackRows(1) + ByteArray(4), 2)?.height)
    }

    @Test fun theNextLineStartsInsideTheLastByteOfTheFirstLine() {
        val snapshot = ByteArray(blackRows(2).size)
        // Pixels 1808 and 1810 are black. Pixel 1809 starts the second row and is white.
        snapshot[226] = 0xA0.toByte()
        val image = checkNotNull(weatherFaxBitmap(snapshot, 2))
        assertEquals(Color.BLACK, image.getPixel(1808, 0))
        assertEquals(Color.WHITE, image.getPixel(0, 1))
        assertEquals(Color.BLACK, image.getPixel(1, 1))
    }
}
