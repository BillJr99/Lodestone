// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The [SessionAprsMailGateway] adapter: a WLNK-1 reply reaches the channel, an unread reply does not, the inbound
 * list is bounded, and [SessionAprsMailGateway.send] reports the number the radio's APRS task gave the message
 * (HF-19.2), which is what its ack carries.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionAprsMailGatewayTest {
    private val device = "00:00:00:00:00:01"

    private fun TestScope.session() =
        RadioSession(MockTransport(), backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)

    private fun msg(t: String) = AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", t)

    @Test fun aWlmkReplyReachesTheChannelAndAnUnreadDoesNot() = runTest {
        val s = session(); s.connect(device)
        val flow = MutableSharedFlow<AprsMessage>(replay = 64)
        val g = SessionAprsMailGateway(s, flow, this)
        yield()
        flow.tryEmit(msg("ack1"))
        assertEquals("ack1", g.nextInbound(500))
        g.unread("help")
        assertTrue(g.inbound.any { it.text == "help" })
        // unread feeds the receipt list only: a wait never reads the same stray twice.
        assertNull(g.nextInbound(200))
        g.close()
    }

    @Test fun aReplyFromAnotherStationDoesNotReachTheChannel() = runTest {
        val s = session(); s.connect(device)
        val flow = MutableSharedFlow<AprsMessage>(replay = 64)
        val g = SessionAprsMailGateway(s, flow, this)
        yield()
        flow.tryEmit(AprsMessage(true, MessageState.Unread, 0, 0, "N0CALL", "hello"))
        assertNull(g.nextInbound(200))
        assertTrue(g.inbound.any { it.text == "hello" })
        g.close()
    }

    @Test fun theInboundListIsBounded() = runTest {
        val s = session(); s.connect(device)
        val flow = MutableSharedFlow<AprsMessage>(replay = 64)
        val g = SessionAprsMailGateway(s, flow, this)
        yield()
        repeat(60) { flow.tryEmit(msg("m$it")) }
        advanceUntilIdle()
        assertEquals(50, g.inbound.size)
        g.close()
    }

    @Test fun sendReportsTheNumberTheRadioGaveTheMessage() = runTest {
        val s = session(); s.connect(device)
        val flow = MutableSharedFlow<AprsMessage>(replay = 64)
        val g = SessionAprsMailGateway(s, flow, this)
        assertEquals("1", g.send("WLNK-1", "hi"))
        g.close()
    }
}
