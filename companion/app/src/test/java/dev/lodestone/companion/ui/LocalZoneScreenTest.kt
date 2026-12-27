// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Channel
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
class LocalZoneScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun locateAsksForThePhoneFix() {
        val calls = mutableListOf<Int>()
        val actions = object : AppActions() {
            override fun localZoneLocate() { calls += 1 }
        }
        rule.setContent {
            LodestoneTheme(false) {
                LocalZoneScreen(ChannelsUi(), ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link), actions)
            }
        }
        rule.onNodeWithTag("local-zone-locate").performClick()
        assertEquals(listOf(1), calls)
    }

    @Test fun showsTheSortedNearestChannels() {
        val channels = listOf(
            Channel(4, 0, 14_650_000, "near"),
            Channel(9, 0, 15_000_000, "far"),
        )
        rule.setContent {
            LodestoneTheme(false) {
                LocalZoneScreen(
                    ChannelsUi(localChannels = channels),
                    ConnectionUi(stage = Stage.Ready, mode = LinkMode.Link),
                    AppActions(),
                )
            }
        }
        rule.onNodeWithTag("local-zone-5").assertExists()
        rule.onNodeWithTag("local-zone-10").assertExists()
    }

    @Test fun aDisconnectedRadioShowsTheConnectBanner() {
        rule.setContent {
            LodestoneTheme(false) {
                LocalZoneScreen(ChannelsUi(), ConnectionUi(stage = Stage.Idle), AppActions())
            }
        }
        rule.onNodeWithText("Connect to a radio (More, Connect) to read the local zone.").assertExists()
    }
}
