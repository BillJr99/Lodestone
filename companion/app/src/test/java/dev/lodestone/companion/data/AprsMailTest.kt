package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * APRSLink (WLNK-1) email exchange over APRS messages: compose line by line with an ack before
 * each next line, `/EX` to finish, and the inbox read back from replies.
 *
 * The fake gateway below is the only Winlink stand-in here. Callsigns are invented; no test
 * names a real person or address, and no password value appears in this file.
 */
class AprsMailTest {

    /** What the gateway sends for each message it receives, consumed in order. */
    private class FakeGateway(
        override val callsign: String = "WLNK-1",
        val ackTimeoutMs: Long = 0L,
    ) : AprsMailGateway {
        val sent = ArrayList<Pair<String, String>>()
        val inbox = ArrayDeque<AprsMessage>()
        private val _inbound = ArrayList<AprsMessage>()
        var next: SendResult? = null

        override val inbound: List<AprsMessage> get() = _inbound

        override fun queue(message: AprsMessage) { inbox.addLast(message) }

        /** Puts a message straight into what [AprsMail.received] and [AprsMail.list] see. */
        fun _push(message: AprsMessage) { _inbound.add(0, message) }

        override suspend fun nextInbound(timeoutMs: Long): String? {
            if (inbox.isEmpty()) return null
            val m = inbox.removeFirst()
            _inbound.add(0, m)
            return m.text
        }

        override suspend fun send(to: String, text: String): SendResult {
            sent += to to text
            return next ?: SendResult.Queued(goesNow = true)
        }
    }

    private fun mail(g: FakeGateway, password: String = "") =
        AprsMail(g, password = password, retries = 2, ackTimeoutMs = g.ackTimeoutMs)

    // ---- compose -------------------------------------------------------------------------

    @Test
    fun happyPathSendsEachLineOnceAndEndsWithEx() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        assertTrue(m.begin("sam@example.test", "Test Message"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M1: ok"))
        assertTrue(m.sendLine("Some text for the body"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M2: ok"))
        assertTrue(m.sendLine("Some more text"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M3: ok"))
        assertTrue(m.finish())

        assertEquals(listOf("SP sam@example.test Test Message", "Some text for the body",
            "Some more text", "/EX"), g.sent.map { it.second })
        assertTrue(m.complete)
        assertEquals(null, m.failure)
    }

    @Test
    fun eachLineIsAckedBeforeTheNextOneGoesOut() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))   // ack for SP
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M1: accepted"))
        m.sendLine("first")
        assertEquals(2, g.sent.size)          // SP + first line
        assertTrue(m.hasPendingLine().not())
    }

    @Test
    fun lostAckStopsAndNamesTheLine() = runTest {
        val g = FakeGateway()                 // nothing ever comes back
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        assertFalse(m.sendLine("first"))      // never acked, so it stops

        assertEquals(4, g.sent.size)          // SP + three attempts at the first line
        assertFalse(m.complete)
        // The line is recorded before it is sent, so the failed one is line 2 of the compose.
        assertTrue(m.failure!!.contains("line 2"))
        assertTrue(m.failure!!.contains("no acknowledgement"))
    }

    @Test
    fun rejectStopsAndNamesTheLine() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "REJ second line refused"))
        m.sendLine("second")

        assertFalse(m.complete)
        assertTrue(m.failure!!.contains("second"))
        assertTrue(m.failure!!.contains("rejected"))
    }

    @Test
    fun aCancelHalfWayLeavesTheRestUnsent() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))   // ack for SP
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M1: accepted"))
        m.sendLine("first")
        m.cancel()

        assertEquals(2, g.sent.size)
        assertFalse(m.complete)
        assertTrue(m.failure!!.contains("cancelled"))
    }

    @Test
    fun aLineLongerThanOneAprsMessageIsSplitBeforeSending() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        for (i in 1..3) g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M$i: ok"))
        m.sendLine("x".repeat(140))

        val onAir = g.sent.drop(1).map { it.second }
        assertTrue(onAir.all { it.length <= 67 })
        assertEquals(3, onAir.size)           // 67 + 67 + 6
        assertEquals("x".repeat(140), onAir.joinToString(""))
    }

    @Test
    fun aRadioRefusalStopsTheExchange() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        g.next = SendResult.Failed("too long")
        m.sendLine("anything")
        assertFalse(m.complete)
        assertTrue(m.failure!!.contains("refused"))
        assertEquals(2, g.sent.size)          // the SP and the refused attempt
    }

    // ---- inbox ---------------------------------------------------------------------------

    @Test
    fun listKeepsUnknownReplyTextAsItCame() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 Winlink msg from bob@example.test"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 Winlink msg from ann@example.test"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "??? something else"))

        val list = m.list(dedupSeconds = 0)
        assertEquals(3, list.size)
        assertEquals("1", list[0].number)
        assertEquals("??? something else", list[2].raw)
        assertEquals("1 Winlink msg from bob@example.test", list[0].raw)
    }

    @Test
    fun readReturnsTheReplyBodyUnchanged() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 Hello there"))
        assertEquals("1 Hello there", m.read(1))
    }

    @Test
    fun aDuplicateReplyIsReportedOnce() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "same text"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 1, "WLNK-1", "same text"))
        assertEquals(1, m.list().size)
    }

    @Test
    fun repliesOutOfOrderStillReadByTheirNumber() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "3 third"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 first"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 second"))
        assertEquals("1 first", m.read(1))
        assertEquals("2 second", m.read(2))
        assertEquals("3 third", m.read(3))
        assertEquals(null, m.read(4))
    }

    // ---- login ---------------------------------------------------------------------------

    @Test
    fun loginChallengeAnsweredWithThePositionedCharacters() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "accepted"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "logged in"))
        assertTrue(m.login())

        assertEquals("any characters", g.sent[0].second)   // LOGIN opens the challenge
        val resp = g.sent[1].second.removePrefix("RESP ")
        assertEquals("1b2Qz5", resp)                        // 4th, 2nd, 5th of AbC123, plus Qz5
    }

    @Test
    fun aLoginThatNeverCompletesReportsIt() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("login"))
    }

    @Test
    fun thePasswordIsNeverWrittenToAMessageOrALog() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "accepted"))
        m.login()
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M0: ok"))
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "M1: ok"))
        m.sendLine("body")

        val everything = buildString {
            g.sent.forEach { append(it.first); append(' '); append(it.second); append('\n') }
            m.failure?.let { append(it); append('\n') }
            m.received().forEach { append(it.text); append('\n') }
        }
        assertFalse(everything.contains("AbC123"))
    }
}
