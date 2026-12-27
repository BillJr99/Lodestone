// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.Writer
import dev.lodestone.companion.session.Diagnostics
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1200dp-hdpi")
class ReportScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val dev = "00:00:00:00:00:01"
    private val other = "00:00:00:00:00:02"

    @Test fun testLogNotReadUntilOptIn() {
        val radio = MockRadio()
        val harness = show(radio, route = null)
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.onNodeWithTag("more-Report").performScrollTo().performClick()
        rule.onNodeWithTag("screen-report").assertIsDisplayed()
        assertTrue(radio.logSeen.isEmpty())
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { radio.logSeen.isNotEmpty() }
        assertEquals(Msg.LOG_READ, radio.requests.last())
    }

    @Test fun testLogClearedOnDisconnectOrRadioChange() {
        val radio = MockRadio()
        radio.logScript.add(logPage(logRec(7)))
        val harness = show(radio)
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { nodeText("report-preview").contains("seq=7") }
        rule.runOnIdle { harness.session.disconnect() }
        rule.waitForIdle()
        rule.onNodeWithTag("report-cleared").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText("seq=7", substring = true).fetchSemanticsNodes().isEmpty())

        radio.logScript.add(logPage(logRec(8)))
        harness.scope.launch { harness.session.connect(dev) }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { nodeText("report-preview").contains("seq=8") }
        harness.scope.launch { harness.session.connect(other) }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.device?.id == other }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(rule.onAllNodesWithText("seq=8", substring = true).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("report-cleared").assertIsDisplayed()
    }

    @Test fun testPreviewCopyAndShareAreTheSameText() {
        val harness = show(MockRadio())
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.onNodeWithTag("report-did").performScrollTo().performTextInput("hello from the bench")
        rule.waitForIdle()
        val preview = nodeText("report-preview")
        assertTrue(preview.contains("hello from the bench"))
        rule.onNodeWithTag("report-copy").performScrollTo().performClick()
        val clip = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(preview, clip.primaryClip!!.getItemAt(0).text.toString())
        rule.onNodeWithTag("report-share").performScrollTo().performClick()
        val started = shadowOf(rule.activity).nextStartedActivity
        val inner = started.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) ?: started
        assertEquals(preview, inner.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("text/plain", inner.type)
    }

    @Test fun testPendingPageAfterOptOutIsDropped() {
        val late = lateRecord()
        val harness = show(MockRadio().also { it.holdLog = true; it.logScript.add(logPage(logRec(424242))) })
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { harness.radio.logSeen.isNotEmpty() }
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        harness.transport.push(harness.radio.releaseLog())
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertFalse(nodeText("report-preview").contains("424242"))
        assertFalse(harness.controller.acceptPage(harness.controller.token, dev, harness.session.session, listOf(late)))
    }

    @Test fun testPendingPageAfterDisconnectIsDropped() {
        val harness = show(MockRadio().also { it.holdLog = true; it.logScript.add(logPage(logRec(424242))) })
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { harness.radio.logSeen.isNotEmpty() }
        val started = harness.controller.token
        rule.runOnIdle { harness.session.disconnect() }
        harness.transport.push(harness.radio.releaseLog())
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertFalse(harness.controller.acceptPage(started, dev, harness.session.session, listOf(lateRecord())))
        assertFalse(nodeText("report-preview").contains("424242"))
    }

    @Test fun testPendingPageAfterRadioSwitchIsDropped() {
        val harness = show(MockRadio().also { it.holdLog = true; it.logScript.add(logPage(logRec(424242))) })
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { harness.radio.logSeen.isNotEmpty() }
        val started = harness.controller.token
        harness.scope.launch { harness.session.connect(other) }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.device?.id == other }
        harness.transport.push(harness.radio.releaseLog())
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertFalse(harness.controller.acceptPage(started, other, harness.session.session, listOf(lateRecord())))
        assertFalse(nodeText("report-preview").contains("424242"))
    }

    @Test fun testPendingPageAfterDisconnectAndNewReadyOnSameDeviceIsDropped() {
        val harness = show(MockRadio().also { it.holdLog = true; it.logScript.add(logPage(logRec(424242))) })
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { harness.radio.logSeen.isNotEmpty() }
        val started = harness.controller.token
        val generation = harness.session.session
        rule.runOnIdle { harness.session.disconnect() }
        harness.scope.launch { harness.session.connect(dev) }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        assertTrue(harness.session.session > generation)
        assertEquals(dev, started.deviceAddress)
        assertFalse(harness.controller.acceptPage(started, dev, harness.session.session, listOf(lateRecord())))
        assertFalse(nodeText("report-preview").contains("424242"))
    }

    @Test fun testAcceptPageRejectsNewSessionWhileLogStaysOn() {
        val box = ReportController()
        val started = box.onOptInChanged(true, dev, 4L)
        assertTrue(box.includeLog)
        val generation = box.optInGeneration
        assertFalse(box.acceptPage(started, dev, 5L, listOf(lateRecord())))
        assertEquals(generation, box.optInGeneration)
        assertTrue(box.includeLog)
        assertTrue(box.records.isEmpty())
        assertFalse(box.cleared)
    }

    @Test fun testClearedStaysHiddenWhenNothingWasRead() {
        val harness = show(MockRadio())
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText(Diagnostics.CLEARED, substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun testKissModeOptInSendsNothing() {
        val radio = MockRadio(mode = LinkMode.Kiss)
        val harness = show(radio, mode = LinkMode.Kiss)
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log-needs-link").assertIsDisplayed()
        rule.onNodeWithTag("report-log").assertIsNotEnabled()
        val writes = harness.transport.writes
        harness.controller.onOptInChanged(true, dev, harness.session.session)
        var refused = false
        harness.scope.launch {
            try {
                harness.session.readLog()
            } catch (e: RadioSession.RadioError) {
                refused = true
            }
        }
        rule.waitUntil(timeoutMillis = 5_000) { refused }
        assertTrue(radio.logSeen.isEmpty())
        assertTrue(radio.requests.none { it == Msg.LOG_READ })
        assertEquals(writes, harness.transport.writes)
    }

    @Test fun testPendingPageAfterTransportLossIsDropped() {
        val harness = show(MockRadio().also { it.holdLog = true; it.logScript.add(logPage(logRec(424242))) })
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        rule.waitForIdle()
        rule.onNodeWithTag("report-log").performScrollTo().performClick()
        rule.waitUntil(timeoutMillis = 5_000) { harness.radio.logSeen.isNotEmpty() }
        val started = harness.controller.token
        val generation = harness.session.session
        rule.runOnIdle { harness.transport.loseConnection() }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Failed }
        rule.waitForIdle()
        rule.onNodeWithTag("report-cleared").assertIsDisplayed()
        harness.transport.push(harness.radio.releaseLog())
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertFalse(nodeText("report-preview").contains("424242"))
        harness.scope.launch { harness.session.connect(dev) }
        rule.waitUntil(timeoutMillis = 5_000) { harness.session.connection.value.stage == Stage.Ready }
        assertTrue(harness.session.session > generation)
        assertFalse(harness.controller.acceptPage(started, dev, harness.session.session, listOf(lateRecord())))
        assertFalse(nodeText("report-preview").contains("424242"))
    }

    private class Harness(
        val radio: MockRadio,
        val transport: MockTransport,
        val session: RadioSession,
        val scope: CoroutineScope,
        val controller: ReportController,
    )

    private fun show(radio: MockRadio, route: Route? = Route.Report, mode: LinkMode = LinkMode.Link): Harness {
        val transport = MockTransport(radio)
        lateinit var session: RadioSession
        lateinit var scope: CoroutineScope
        val controller = ReportController()
        rule.setContent {
            scope = rememberCoroutineScope()
            session = remember {
                RadioSession(transport, scope, requestTimeoutMs = 2_000, keepaliveMs = 1_000_000).also { s ->
                    scope.launch { s.connect(dev, mode) }
                }
            }
            val conn by session.connection.collectAsState()
            val radioState by session.radio.collectAsState()
            val kiss by session.kiss.collectAsState()
            var nav by remember { mutableStateOf(Nav(Tab.More, route)) }
            val actions = remember(session, scope) {
                object : AppActions() {
                    override fun sessionId(): Long = session.session
                    override fun readLog(onResult: (Result<List<LogRecord>>) -> Unit) {
                        scope.launch { onResult(runCatching { session.readLog() }) }
                    }
                }
            }
            val ui = AppUiState(connection = conn, radio = radioState, kiss = kiss, settings = SettingsUi(versionName = "1.0.0", versionCode = 1))
            LodestoneTheme(false) {
                if (route == null) AppContent(ui, nav, { nav = it }, actions)
                else ReportScreen(ui, actions, controller)
            }
        }
        return Harness(radio, transport, session, scope, controller)
    }

    private fun nodeText(tag: String): String {
        val texts = rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty()
        return texts.joinToString("") { it.text }
    }

    private fun lateRecord() = LogRecord(424242, 1, 0, 0, 0, 14_652_000, 1, 0, 0, null, null, "", "")

    private fun logRec(seq: Long): ByteArray =
        Writer().u32(seq).u32(1).u8(0).u8(0).u8(0).u32(14_652_000).u32(1).u16(0).u16(0).text("").text("").toBytes()

    private fun logPage(record: ByteArray): ByteArray = Writer().u32(9).u16(1).u8(1).bytes(record).toBytes()
}
