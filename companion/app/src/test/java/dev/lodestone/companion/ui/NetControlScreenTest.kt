// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.data.NetEntry
import dev.lodestone.companion.data.NetSession
import dev.lodestone.companion.data.RollCall
import dev.lodestone.companion.data.Traffic
import dev.lodestone.companion.protocol.Station
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-hdpi")
class NetControlScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun await(predicate: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            predicate()
        }
    }

    @Test fun frequencyRequiresPositiveFiniteMhz() {
        for (text in listOf("", "abc", "0", "-1", "146,52", "NaN", "Infinity")) {
            assertNull(text, parseNetFrequency(text))
        }
        assertEquals(146.52, requireNotNull(parseNetFrequency(" 146.52 ")), 0.0)
    }

    @Test fun heardListDisablesCheckedInStationAndOffersNewStation() {
        fun station(call: String, ago: Long) = Station(call, "", ago, 1, 40.0, -75.0, "", "")
        val net = NetSession(1, "Practice", 146.52, "FM", 0,
            entries = listOf(NetEntry("N0NORT", checkedInAtMs = 0)))
        val stations = listOf(station("N0NORT", 30), station("N0SOUT", 60), station("N0LATE", 601))
        var checkedIn: Triple<String, Double?, Double?>? = null
        val actions = object : AppActions() {
            override fun checkIn(callsign: String, nameNote: String, lat: Double?, lon: Double?, traffic: Traffic?) {
                checkedIn = Triple(callsign, lat, lon)
            }
        }
        rule.setContent {
            LodestoneTheme(false) {
                CompositionLocalProvider(LocalStaticProgress provides true) {
                    NetControlScreen(net, emptyList(), stations, null, null, actions, {})
                }
            }
        }

        val list = rule.onNodeWithTag("screen-net-control")
        list.performScrollToNode(hasText("Heard stations in the last ten minutes"))
        rule.onNodeWithText("Heard stations in the last ten minutes").assertIsDisplayed()
        list.performScrollToNode(hasText("Checked in"))
        rule.onNodeWithText("Checked in").assertIsNotEnabled()
        list.performScrollToNode(hasText("Check in"))
        rule.onNodeWithText("Check in").assertIsEnabled().performClick()
        rule.onNodeWithText("N0LATE").assertDoesNotExist()
        rule.runOnIdle { assertEquals(Triple("N0SOUT", 40.0, -75.0), checkedIn) }
    }

    @Test fun rapidRealRosterEditsApplyInTapOrder() {
        val app = rule.activity.application
        AppPrefs(app).apply { dailyCheck = false; demo = false }
        lateinit var vm: AppViewModel
        rule.runOnUiThread {
            vm = AppViewModel(app)
            vm.actions.startNet("Order exercise", 146.52, "FM")
            vm.actions.checkIn("N0NORT", "", null, null)
            vm.actions.setTraffic("N0NORT", Traffic.Priority)
            vm.actions.answerRollCall("N0NORT", true)
            vm.actions.closeNet()
        }
        await { vm.ui.value.netHistory.firstOrNull()?.name == "Order exercise" }
        val entry = vm.ui.value.netHistory.first().entries.single()
        assertEquals(Traffic.Priority, entry.traffic)
        assertEquals(RollCall.Answered, entry.rollCall)
    }

    @Test fun demoNetClosesAndSharesTheActualReport() {
        val app = rule.activity.application
        AppPrefs(app).apply { dailyCheck = false; demo = true }
        lateinit var vm: AppViewModel
        rule.setContent {
            vm = remember { AppViewModel(app) }
            val ui by vm.ui.collectAsState()
            var nav by remember { mutableStateOf(Nav(tab = Tab.More)) }
            LodestoneTheme(false) {
                CompositionLocalProvider(LocalStaticProgress provides true) {
                    AppContent(ui, nav, { nav = it }, vm.actions)
                }
            }
        }
        await { vm.ui.value.netHistory.size == 1 }
        rule.onNodeWithTag("more-NetControl").performScrollTo().performClick()
        rule.onNodeWithText("Closed nets").assertIsDisplayed()
        // Drive the form action directly; Robolectric's Compose dialog window does not settle.
        rule.runOnIdle { vm.actions.startNet("Demo exercise", 146.5125, "FM") }
        await { vm.ui.value.netActive != null }

        rule.runOnIdle { vm.actions.checkIn("N0NORT", "North", null, null, Traffic.Priority) }
        await { vm.ui.value.netActive?.entries?.size == 1 }
        rule.runOnIdle { vm.actions.checkIn("N0SOUT", "South", null, null) }
        await { vm.ui.value.netActive?.entries?.size == 2 }
        rule.runOnIdle {
            vm.actions.answerRollCall("N0NORT", true)
            vm.actions.checkOut("N0SOUT")
        }
        await {
            val entries = vm.ui.value.netActive?.entries
            entries?.firstOrNull()?.rollCall == RollCall.Answered && entries?.getOrNull(1)?.checkedOutAtMs != null
        }
        val id = vm.ui.value.netActive!!.id
        rule.runOnIdle { vm.actions.closeNet() }
        await { vm.ui.value.netActive == null && vm.ui.value.netHistory.firstOrNull()?.id == id }
        val shareTag = "net-share-$id"
        rule.onNodeWithTag("screen-net-control").performScrollToNode(androidx.compose.ui.test.hasTestTag(shareTag))
        rule.onNodeWithTag(shareTag).performClick()
        val chooser = shadowOf(rule.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        val text = requireNotNull(send.getStringExtra(Intent.EXTRA_TEXT))
        assertTrue(text.contains("Frequency: 146.5125 MHz"))
        assertTrue(text.contains("N0NORT (North)") && text.contains("Priority | Answered"))
        assertTrue(text.contains("N0SOUT (South)") && text.contains(" UTC | No traffic | Pending"))
    }
}
