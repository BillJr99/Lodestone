// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Channel
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.MockRadio
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class ChannelsScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Shows one channel for [radio] under the line [hint], taps it and returns what was tuned. */
    private fun tap(radio: RadioState?, hint: String = "1 of 1 channels."): List<Pair<Int, Int>> {
        val tuned = mutableListOf<Pair<Int, Int>>()
        val actions = object : AppActions() { override fun tuneChannel(slot: Int, number: Int) { tuned += slot to number } }
        rule.setContent { LodestoneTheme(false) { ChannelsScreen(listOf(CHANNEL), radio, ConnectionUi(stage = Stage.Ready), actions) } }
        rule.onNodeWithText(hint).assertExists()
        rule.onNodeWithText(CHANNEL.name).performClick()
        rule.waitForIdle()
        return tuned
    }

    @Test fun aTapTunesTheSlotInUse() = assertEquals(listOf(1 to CHANNEL.number),
        tap(MockRadio.demoState().copy(activeSlot = 1), "1 of 1 channels. Tap one to tune slot B."))

    @Test fun aTapTunesNothingBeforeTheRadioHasAnswered() = assertEquals(emptyList<Pair<Int, Int>>(), tap(null))

    @Test fun aTapTunesNothingWhenTheSlotDoesNotExist() = assertEquals(emptyList<Pair<Int, Int>>(), tap(MockRadio.demoState().copy(activeSlot = 99)))

    private companion object { val CHANNEL = Channel(4, 0, 14_652_000, "Simplex") }
}
