// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.ui.MessageNotifications
import dev.lodestone.companion.ui.ReplyReceiver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/**
 * Inbound unread APRS messages post one real notification with a quick-reply action, through the
 * existing message path: an outbound message does not, a repeat inside the dedup window does not,
 * and a typed reply goes out through the same send path as the Messages screen.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], shadows = [AprsNotificationTest.CountingShadow::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AprsNotificationTest {
    private val dev = "00:00:00:00:00:01"
    private var now = 0L

    /** Counts notify calls: the manager keeps one entry per tag and id, so it cannot show a repeat post. */
    @Implements(NotificationManager::class)
    class CountingShadow : ShadowNotificationManager() {
        companion object {
            val calls = mutableListOf<Pair<String?, Int>>()
        }

        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification) {
            calls += tag to id
            super.notify(tag, id, notification)
        }
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun TestScope.session(t: MockTransport): RadioSession {
        val notifications = MessageNotifications(context)
        return RadioSession(
            t,
            backgroundScope,
            requestTimeoutMs = 1_000,
            keepaliveMs = 1_000_000,
            clock = { now },
            notifier = RadioSession.InboundNotifier { notifications.post(it) },
        )
    }

    private fun inbound(text: String, peer: String = "W3ABC-9", ago: Long = 0) =
        AprsMessage(true, MessageState.Unread, 0, ago, peer, text)

    @Before
    fun reset() {
        CountingShadow.calls.clear()
        MessageNotifications.replyHandler = null
        now = 0
    }

    @After
    fun clearHandler() {
        MessageNotifications.replyHandler = null
    }

    @Test
    fun incomingUnreadMessagePostsOneNotification() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)
        val baseline = s.messages.value.size

        t.push(t.radio.pushMessage(inbound("Net starts at 8 on the repeater", ago = 120)))

        assertEquals(baseline + 1, s.messages.value.size)
        assertEquals("one inbound unread message => one notify call", 1, CountingShadow.calls.size)
        val nm = context.getSystemService(NotificationManager::class.java)
        val n = nm.activeNotifications.single().notification
        assertEquals("W3ABC-9", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Net starts at 8 on the repeater", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun notificationCarriesAQuickReplyRemoteInput() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)

        t.push(t.radio.pushMessage(inbound("Can you copy?")))

        val nm = context.getSystemService(NotificationManager::class.java)
        val n = nm.activeNotifications.single().notification
        val reply = n.actions.single()
        assertEquals(MessageNotifications.KEY_REPLY, reply.remoteInputs.single().resultKey)
        assertNotNull(n.contentIntent)
    }

    @Test
    fun outboundMessageDoesNotPostNotification() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)
        val baseline = s.messages.value.size

        t.push(t.radio.pushMessage(AprsMessage(false, MessageState.Pending, 1, 0, "W3ABC-9", "QSL, I will be there")))

        assertEquals(baseline + 1, s.messages.value.size)
        assertEquals("outbound message must not notify", 0, CountingShadow.calls.size)
    }

    @Test
    fun duplicateInsideTheWindowPostsOnce_evenWhenInterleaved() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)

        t.push(t.radio.pushMessage(inbound("OK")))
        now = 1_000
        t.push(t.radio.pushMessage(inbound("Can you copy now?")))
        now = 2_000
        t.push(t.radio.pushMessage(inbound("OK")))

        assertEquals("A, B, A posts A and B only", 2, CountingShadow.calls.size)
    }

    @Test
    fun sameTextAfterTheWindowNotifiesAgain() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)

        t.push(t.radio.pushMessage(inbound("OK")))
        now = RadioSession.NOTIFY_DEDUP_MS + 1
        t.push(t.radio.pushMessage(inbound("OK")))

        assertEquals(2, CountingShadow.calls.size)
    }

    @Test
    fun reconnectingClearsTheDedupMemory() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)
        t.push(t.radio.pushMessage(inbound("OK")))

        s.disconnect()
        s.connect(dev)
        t.push(t.radio.pushMessage(inbound("OK")))

        assertEquals(2, CountingShadow.calls.size)
    }

    @Test
    fun messagesFromOnePeerCollapseToOneActiveNotification() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)

        t.push(t.radio.pushMessage(inbound("first")))
        t.push(t.radio.pushMessage(inbound("second")))
        t.push(t.radio.pushMessage(inbound("other station", peer = "K3XYZ")))

        assertEquals("every distinct message posts", 3, CountingShadow.calls.size)
        val active = context.getSystemService(NotificationManager::class.java).activeNotifications
        assertEquals("one entry per peer, not per message", 2, active.size)
    }

    @Test
    fun refusedNotificationPermissionPostsNothing() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport()
        val s = session(t)
        s.connect(dev)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val baseline = s.messages.value.size

        t.push(t.radio.pushMessage(inbound("Can you copy?")))

        assertEquals("the message still arrives", baseline + 1, s.messages.value.size)
        assertEquals("a refused grant means no notify call", 0, CountingShadow.calls.size)
    }

    @Test
    fun replyReceiverHandsTheTypedTextToTheSendPathAndClearsTheNotification() {
        val nm = context.getSystemService(NotificationManager::class.java)
        MessageNotifications(context).post(inbound("Can you copy?"))
        assertEquals(1, nm.activeNotifications.size)
        var sent: Pair<String, String>? = null
        MessageNotifications.replyHandler = { peer, text -> sent = peer to text }

        val intent = Intent(context, ReplyReceiver::class.java).putExtra(MessageNotifications.EXTRA_PEER, "W3ABC-9")
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(MessageNotifications.KEY_REPLY).build()),
            intent,
            Bundle().apply { putCharSequence(MessageNotifications.KEY_REPLY, "Yes, loud and clear") },
        )
        ReplyReceiver().onReceive(context, intent)

        assertEquals("W3ABC-9" to "Yes, loud and clear", sent)
        assertTrue("the answered notification is dismissed", nm.activeNotifications.isEmpty())
    }

    @Test
    fun replyReceiverIgnoresAnEmptyReply() {
        var sent: Pair<String, String>? = null
        MessageNotifications.replyHandler = { peer, text -> sent = peer to text }
        val intent = Intent(context, ReplyReceiver::class.java).putExtra(MessageNotifications.EXTRA_PEER, "W3ABC-9")

        ReplyReceiver().onReceive(context, intent)

        assertNull(sent)
    }
}
