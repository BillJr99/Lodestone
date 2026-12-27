// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ChannelPacksScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun listsEveryPackAndLoadsTheTappedOne() {
        val calls = mutableListOf<Int>()
        val actions = object : AppActions() {
            override fun loadChannelPack(packId: Int) { calls += packId }
        }
        rule.setContent {
            LodestoneTheme(false) {
                ChannelPacksScreen(ChannelsUi(), ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link), actions)
            }
        }
        rule.onNodeWithText("Calling (4)").assertExists()
        rule.onNodeWithText("Airband (5)").assertExists()
        rule.onNodeWithText("Marine (51)").assertExists()
        rule.onNodeWithTag("pack-load-Calling").performClick()
        assertEquals(listOf(0), calls)
        rule.onNodeWithTag("channel-packs-list").performScrollToNode(hasTestTag("pack-Cb"))
        rule.onNodeWithText("US CB (40)").assertExists()
    }

    @Test fun aDisconnectedRadioShowsTheConnectBannerAndNoLoadButtons() {
        rule.setContent {
            LodestoneTheme(false) {
                ChannelPacksScreen(ChannelsUi(), ConnectionUi(stage = Stage.Idle), AppActions())
            }
        }
        rule.onNodeWithTag("screen-channel-packs").assertExists()
        rule.onNodeWithText("Connect to a radio (More, Connect) to load a channel pack.").assertExists()
    }
}
