// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.Writer
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The read-only radio pages: the event log over LOG_READ, and the diagnostics, About, key and status views of the state. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class RadioPagesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val dev = "00:00:00:00:00:01"

    private class Harness(val radio: MockRadio, val session: RadioSession, val scope: CoroutineScope)

    private fun show(radio: MockRadio, route: Route, screenLines: List<String> = emptyList(), connect: Boolean = true): Harness {
        val transport = MockTransport(radio)
        lateinit var session: RadioSession
        lateinit var scope: CoroutineScope
        rule.setContent {
            scope = rememberCoroutineScope()
            session = remember {
                RadioSession(transport, scope, requestTimeoutMs = 2_000, keepaliveMs = 1_000_000).also { s ->
                    if (connect) scope.launch { s.connect(dev, LinkMode.Link) }
                }
            }
            val conn by session.connection.collectAsState()
            val radioState by session.radio.collectAsState()
            var nav by remember { mutableStateOf(Nav(Tab.More, route)) }
            val actions = remember(session, scope) {
                object : AppActions() {
                    override fun sessionId(): Long = session.session
                    override fun readLog(onResult: (Result<List<LogRecord>>) -> Unit) {
                        scope.launch { onResult(runCatching { session.readLog() }) }
                    }
                }
            }
            val ui = AppUiState(connection = conn, radio = radioState, settings = SettingsUi(versionName = "1.0.0", versionCode = 1), screenLines = screenLines)
            LodestoneTheme(false) { AppContent(ui, nav, { nav = it }, actions) }
        }
        return Harness(radio, session, scope)
    }

    private fun ready(h: Harness) {
        rule.waitUntil(timeoutMillis = 5_000) { h.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
    }

    @Test fun eventLogReadsRecordsOverLink() {
        val radio = MockRadio()
        radio.logScript.add(logPage(9, 2, logRec(7, name = "W3ABC-9", text = "Net at 8"), logRec(3, name = "K3DEF", text = "QSL")))
        val h = show(radio, Route.EventLog)
        ready(h)
        rule.waitUntil(timeoutMillis = 5_000) { radio.logSeen.isNotEmpty() }
        rule.waitUntil(timeoutMillis = 5_000) { rule.onAllNodesWithText("W3ABC-9").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithText("APRS").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("Net at 8").fetchSemanticsNodes().isNotEmpty())
        // Newest first: seq 7 is above seq 3.
        val seven = rule.onNodeWithTag("event-7").fetchSemanticsNode().boundsInRoot.top
        val three = rule.onNodeWithTag("event-3").fetchSemanticsNode().boundsInRoot.top
        assertTrue("newest first", seven < three)
        assertEquals(0xFFFF_FFFFL, radio.logSeen.first().first)
        assertEquals(8, radio.logSeen.first().second)
        assertEquals(Msg.LOG_READ, radio.requests.last())
    }

    @Test fun eventLogReloadsAfterReconnect() {
        val radio = MockRadio()
        radio.logScript.add(logPage(9, 1, logRec(7, name = "W3ABC-9", text = "Net at 8")))
        val h = show(radio, Route.EventLog)
        ready(h)
        rule.waitUntil(timeoutMillis = 5_000) { radio.logSeen.isNotEmpty() }
        val first = radio.logSeen.size
        rule.runOnIdle { h.session.disconnect() }
        rule.waitUntil(timeoutMillis = 5_000) { h.session.connection.value.stage != Stage.Ready }
        rule.runOnIdle { h.scope.launch { h.session.connect(dev, LinkMode.Link) } }
        rule.waitUntil(timeoutMillis = 5_000) { h.session.connection.value.stage == Stage.Ready }
        // The screen is still open, so the reconnect must load without a Refresh tap.
        rule.waitUntil(timeoutMillis = 5_000) { radio.logSeen.size > first }
    }

    @Test fun keyTestScreenHidesAnotherScreenUntilTheRadioIsOnTheKeyTestPage() {
        val home = "screen Home title=\"Home\""
        val h = show(MockRadio(), Route.KeyTest, screenLines = listOf(home, "card A"))
        ready(h)
        rule.onNodeWithTag("screen-key-test").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText(home, substring = true).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Open Key test on the radio", substring = true).assertIsDisplayed()
    }

    @Test fun keyTestScreenShowsTheKeyTestScreenText() {
        val keyTest = "screen KeyTest title=\"Key test\""
        val h = show(MockRadio(), Route.KeyTest, screenLines = listOf(keyTest, "Press a key"))
        ready(h)
        rule.onNodeWithText("Press a key", substring = true).assertIsDisplayed()
    }

    @Test fun statusPageHandlesAnOutOfRangeActiveSlot() {
        val radio = MockRadio(state = MockRadio.demoState().copy(activeSlot = 7))
        val h = show(radio, Route.Status)
        ready(h)
        rule.onNodeWithTag("screen-status").assertIsDisplayed()
        rule.onNodeWithText("Unknown").assertIsDisplayed()
    }

    @Test fun aboutShowsTheDisconnectedBanner() {
        val h = show(MockRadio(), Route.About, connect = false)
        rule.onNodeWithTag("screen-about").assertIsDisplayed()
        rule.onNodeWithText("Connect to a radio", substring = true).assertIsDisplayed()
    }

    @Test fun diagnosticsShowsSlotSignalAndSquelch() {
        val h = show(MockRadio(), Route.Diagnostics)
        ready(h)
        rule.onNodeWithTag("screen-diagnostics").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText("Heard").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("Squelch closed").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("S8", substring = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun diagnosticsShowsLinkFactsAndKissWithoutTheRawUid() {
        val uid = "4d4f434b5241444f00000001"
        val h = show(MockRadio(uid = uid), Route.Diagnostics)
        ready(h)
        rule.onNodeWithTag("screen-diagnostics").assertIsDisplayed()
        rule.onNodeWithTag("diag-protocol").assertTextEquals("1")
        rule.onNodeWithTag("diag-capabilities").assertTextEquals("4")
        rule.onNodeWithTag("diag-authorised").assertTextEquals("yes")
        rule.onNodeWithTag("diag-uid").assertTextEquals("present")
        rule.onNodeWithTag("diag-kiss").assertTextEquals("active=false rx=0 tx=0 bad=0")
        assertTrue(rule.onAllNodesWithText(uid, substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aboutNoteCorrectsTheUidAndDoesNotShowIt() {
        val uid = "4d4f434b5241444f00000001"
        val h = show(MockRadio(uid = uid), Route.About)
        ready(h)
        rule.onNodeWithTag("screen-about").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText("unique ID is in the Link record", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText(uid, substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aboutShowsHelloInfoAndState() {
        val h = show(MockRadio(), Route.About)
        ready(h)
        rule.onNodeWithTag("screen-about").assertIsDisplayed()
        rule.onNodeWithText("Lodestone 0.1.0 (mock)").assertIsDisplayed()
        rule.onNodeWithText("N0CALL-7").assertIsDisplayed()
        rule.onNodeWithText("120 / 4 / 2").assertIsDisplayed()
        rule.onNodeWithText("78%  7.6 V").assertIsDisplayed()
    }

    @Test fun keyTestShowsRemoteKeysAndTheMap() {
        val radio = MockRadio()
        radio.remoteKeys = true
        val h = show(radio, Route.KeyTest)
        ready(h)
        rule.onNodeWithTag("screen-key-test").assertIsDisplayed()
        rule.onNodeWithText("On").assertIsDisplayed()
        rule.onNodeWithText("SIDE1").assertIsDisplayed()
        rule.onNodeWithText("HASH").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText("code 21", substring = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun statusShowsTheStateRows() {
        val h = show(MockRadio(), Route.Status)
        ready(h)
        rule.onNodeWithTag("screen-status").assertIsDisplayed()
        rule.onNodeWithText("78%  7.6 V").assertIsDisplayed()
        rule.onNodeWithText("fix (9 satellites)").assertIsDisplayed()
        rule.onNodeWithText("A  146.52000 MHz").assertIsDisplayed()
        rule.onNodeWithText("Ready").assertIsDisplayed()
    }

    @Test fun slotReasonFollowsTheRadioPriority() {
        val base = MockRadio.demoState().slots[0]
        assertEquals("Heard", slotReason(base))
        assertEquals("Slot off", slotReason(base.copy(flags = base.flags or 128)))
        assertEquals("Muted", slotReason(base.copy(flags = base.flags or 64)))
        assertEquals("Transmitting", slotReason(base.copy(flags = base.flags or 8)))
        assertEquals("Scanning", slotReason(base.copy(flags = base.flags or 2)))
        assertEquals("Squelch closed", slotReason(base.copy(flags = base.flags and 4.inv())))
        assertEquals("No signal", slotReason(base.copy(signalDbm = null)))
    }

    private fun logRec(seq: Long, name: String, text: String): ByteArray =
        Writer().u32(seq).u32(1).u8(0).u8(0).u8(0).u32(14_652_000).u32(1).u16(0).u16(0).text(name).text(text).toBytes()

    private fun logPage(top: Long, kept: Int, vararg records: ByteArray): ByteArray {
        val w = Writer().u32(top).u16(kept).u8(records.size)
        records.forEach { w.bytes(it) }
        return w.toBytes()
    }
}
