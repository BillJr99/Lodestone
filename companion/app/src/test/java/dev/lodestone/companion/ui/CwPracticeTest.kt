// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.data.CwDecoder
import dev.lodestone.companion.data.CwPractice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * lode-slim-20 part A: Morse practice on the phone. The keyer turns text
 * into timed key-down/key-up events; the decoder turns timed edges back
 * into text (mirroring ferrite-core cw::Encoder/Decoder thresholds).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class CwPracticeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun keyerEncodesSosAtTwentyWpm() {
        val ev = CwPractice.events("SOS", wpm = 20)
        // S (...), O (---), S (...) = 9 elements; 20 wpm dot is 60 ms.
        assertEquals(18, ev.size)
        assertEquals(0L, ev[0].atMs)
        assertTrue(ev[0].down)
        assertEquals(60L, ev[1].atMs)
        assertTrue(!ev[1].down)
    }

    @Test
    fun decoderReadsSosBack() {
        val dec = CwDecoder(wpm = 20)
        val out = StringBuilder()
        for (e in CwPractice.events("SOS", wpm = 20)) {
            dec.edge(e.atMs, e.down)?.let { out.append(it) }
        }
        dec.tick(10_000)?.let { out.append(it) }
        assertEquals("SOS", out.toString())
    }

    @Test
    fun screenShowsKeyPadAndDecodedText() {
        var keyed = false
        rule.setContent {
            LodestoneTheme(false) {
                CwPracticeScreen(onKey = { keyed = true })
            }
        }
        rule.onNodeWithTag("cw-key").assertIsDisplayed().assertIsEnabled().performClick()
        assertTrue(keyed)
        rule.onNodeWithText("Morse practice").assertIsDisplayed()
    }

    @Test
    fun accessibilityDotCallsOnKeyOnceAndFinishesTheLetter() {
        var calls = 0
        rule.setContent { LodestoneTheme(false) { CwPracticeScreen(onKey = { calls++ }) } }
        rule.onNodeWithTag("cw-key").performSemanticsAction(SemanticsActions.OnClick) {
            assertTrue(it())
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
        assertEquals(1, calls)
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: E")
    }

    @Test
    fun accessibilityDotCannotInterruptAHeldKey() {
        var calls = 0
        rule.setContent { LodestoneTheme(false) { CwPracticeScreen(onKey = { calls++ }) } }
        val key = rule.onNodeWithTag("cw-key")
        key.performTouchInput { down(center) }
        key.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(!it()) }
        key.performTouchInput {
            advanceEventTime(180)
            up()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
        assertEquals(1, calls)
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: T")
    }

    @Test
    fun wordGapKeepsTheLastLetterWithOrWithoutAnEarlierTick() {
        for (flush in listOf(false, true)) {
            val decoder = CwDecoder(20)
            val text = buildString {
                for (event in CwPractice.events("CQ DE", 20)) {
                    if (flush) decoder.tick(event.atMs)?.let { append(it) }
                    decoder.edge(event.atMs, event.down)?.let { append(it) }
                }
                decoder.tick(10000)?.let { append(it) }
            }
            assertEquals("CQ DE", text)
        }
    }

    @Test
    fun unsupportedWordsAddNoDelay() {
        assertEquals(CwPractice.events("A B", 20), CwPractice.events("!!! A !!! B", 20))
    }

    @Test
    fun onePressShowsOneFinalLetterWithoutAnotherPress() {
        var calls = 0
        rule.setContent { LodestoneTheme(false) { CwPracticeScreen(onKey = { calls++ }) } }
        rule.onNodeWithTag("cw-key").performTouchInput {
            down(center)
            advanceEventTime(60)
            up()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
        assertEquals(1, calls)
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: E")
    }

    @Test
    fun speedChangesTimingAndClearDiscardsThePracticeTextDecodedSoFar() {
        rule.setContent { LodestoneTheme(false) { CwPracticeScreen() } }
        rule.onNodeWithText("Faster").performClick()
        rule.onNodeWithText("21 wpm").assertExists()
        rule.onNodeWithTag("cw-key").performTouchInput {
            down(center)
            advanceEventTime(115)
            up()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: T")
        rule.onNodeWithText("Clear").performClick()
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: ")
    }

    @Test
    fun speedChangeFlushesOpenLetterAndPreservesEarnedWordGap() {
        rule.setContent { LodestoneTheme(false) { CwPracticeScreen() } }
        val key = rule.onNodeWithTag("cw-key")
        // Key one dot (E) and tap Faster before the letter gap elapses: open marks must flush.
        key.performTouchInput {
            down(center)
            advanceEventTime(60)
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithText("Faster").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: E")

        // Wait past a word gap, tap Slower, then key another dot: earned word gap must survive.
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Slower").performClick()
        rule.waitForIdle()
        key.performTouchInput {
            down(center)
            advanceEventTime(60)
            up()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
        rule.onNodeWithTag("cw-decoded").assertTextEquals("Decoded: E E")
    }

    @Test
    fun screenColumnSupportsVerticalScroll() {
        rule.setContent {
            LodestoneTheme(false) {
                Box(Modifier.height(160.dp)) {
                    CwPracticeScreen()
                }
            }
        }
        rule.onNodeWithTag("screen-cw-practice").assert(hasScrollAction())
        rule.onNodeWithTag("cw-decoded").performScrollTo().assertIsDisplayed()
    }
}
