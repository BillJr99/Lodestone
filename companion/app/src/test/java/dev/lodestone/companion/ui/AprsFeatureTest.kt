// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Geo
import dev.lodestone.companion.protocol.QuickMessage
import dev.lodestone.companion.protocol.RadioContact
import dev.lodestone.companion.protocol.Station
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AprsFeatureTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** The screens read and edit the radio's lists only in Link mode, so their tests connect as one. */
    private val linked = ConnectionUi(Stage.Ready, mode = LinkMode.Link)

    @Test fun quickMessagesTabHasTestTag() {
        rule.setContent {
            QuickMessagesScreen(emptyList(), ConnectionUi(), AppActions())
        }
        rule.waitForIdle()
        rule.onNodeWithTag("quick-messages-tab").assertIsDisplayed()
        rule.onNodeWithText("Quick Messages").assertIsDisplayed()
    }

    @Test fun quickMessageShowsItsTextAndOwner() {
        rule.setContent {
            QuickMessagesScreen(listOf(QuickMessage(0, own = true, text = "Need a relay")), linked, AppActions())
        }
        rule.waitForIdle()
        rule.onNodeWithText("Need a relay").assertIsDisplayed()
        rule.onNodeWithText("Your text").assertIsDisplayed()
        rule.onNodeWithTag("quick-edit-0").assertIsDisplayed()
    }

    @Test fun contactsListHasTestTag() {
        rule.setContent {
            ContactsScreen(emptyList(), ConnectionUi(), AppActions())
        }
        rule.waitForIdle()
        rule.onNodeWithTag("contacts-list").assertIsDisplayed()
        rule.onNodeWithText("Contacts").assertIsDisplayed()
    }

    @Test fun contactShowsItsCallsignAndName() {
        rule.setContent {
            ContactsScreen(listOf(RadioContact(0, "VE3NEW", "New one")), linked, AppActions())
        }
        rule.waitForIdle()
        rule.onNodeWithText("VE3NEW").assertIsDisplayed()
        rule.onNodeWithText("New one").assertIsDisplayed()
        rule.onNodeWithTag("contact-delete-0").assertIsDisplayed()
    }

    @Test fun stationHasSymbolAndComment() {
        val station = Station(
            call = "W1AW",
            symbol = "Car",
            agoSeconds = 300,
            times = 1,
            lat = null,
            lon = null,
            via = "",
            comment = "APRS Gateway"
        )
        assertTrue(station.symbol == "Car")
        assertTrue(station.comment == "APRS Gateway")
    }

    @Test fun geoDistanceAndBearing() {
        val distance = Geo.distanceKm(40.7128, -74.0060, 34.0522, -118.2437)
        val bearing = Geo.bearingDeg(40.7128, -74.0060, 34.0522, -118.2437)
        assertTrue(distance > 0)
        assertTrue(bearing >= 0 && bearing <= 360)
    }

    // ---- APRS-57 auto reply settings ----

    @Test fun autoReplySettingsHasTestTag() {
        rule.setContent { AutoReplySettingsScreen(null, linked, AppActions()) }
        rule.waitForIdle()
        rule.onNodeWithTag("auto-reply-settings").assertIsDisplayed()
        rule.onNodeWithText("Auto reply").assertIsDisplayed()
    }

    @Test fun autoReplySettingsShowsTheRadioValues() {
        val r = dev.lodestone.companion.protocol.AutoReply(on = true, delayIndex = 1, pattern = "VE7*", text = "Back at 8")
        rule.setContent { AutoReplySettingsScreen(r, linked, AppActions()) }
        rule.waitForIdle()
        rule.onNodeWithText("Back at 8").assertIsDisplayed()
        rule.onNodeWithTag("auto-reply-on").assertIsDisplayed()
        rule.onNodeWithTag("auto-reply-pattern").assertIsDisplayed()
    }

    @Test fun autoReplySettingsNeedsALink() {
        rule.setContent { AutoReplySettingsScreen(null, ConnectionUi(), AppActions()) }
        rule.waitForIdle()
        rule.onNodeWithTag("auto-reply-settings").assertIsDisplayed()
    }
}
