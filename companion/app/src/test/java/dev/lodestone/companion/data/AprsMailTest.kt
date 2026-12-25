package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * APRSLink (WLNK-1) email exchange over APRS messages: compose line by line with the ack of that
 * line before each next one, `/EX` to finish, and the inbox read back from replies.
 *
 * The fake gateway below is the only Winlink stand-in here. Callsigns are invented; no test names
 * a real person or address, and the only password value is Winlink's own documented example.
 */
class AprsMailTest {

    /** A scripted gateway: it numbers what it sends, records sends and stops, and answers in order. */
    private class FakeGateway(
        override val callsign: String = "WLNK-1",
    ) : AprsMailGateway {
        val sent = ArrayList<Pair<String, String>>()
        val stopped = ArrayList<Pair<String, String>>()
        var next: SendResult? = null
        private val queued = ArrayDeque<AprsMessage>()
        private val seen = ArrayList<AprsMessage>()
        private var number = 1

        override val inbound: List<AprsMessage> get() = seen
        override fun number(): String = (number++).toString()
        override fun queue(message: AprsMessage) { queued.addLast(message) }
        override fun unread(text: String) {
            seen.add(0, AprsMessage(true, MessageState.Unread, 0, 0, callsign, text))
        }

        /** Puts a message straight into what [AprsMail.received] and [AprsMail.list] see. */
        fun _push(message: AprsMessage) { seen.add(0, message) }

        override suspend fun nextInbound(timeoutMs: Long): String? =
            if (queued.isEmpty()) null else queued.removeFirst().text

        override suspend fun stop(to: String, text: String) { stopped += to to text }

        override suspend fun send(to: String, text: String): SendResult {
            sent += to to text
            return next ?: SendResult.Queued(goesNow = true)
        }
    }

    private fun mail(g: FakeGateway, password: String = "") = AprsMail(g, password = password)

    /** The ack of the n-th message this gateway sent, as APRS writes it ("ack3"). */
    private fun ackOf(n: Int) = "ack$n"

    // ---- compose -------------------------------------------------------------------------

    @Test
    fun readReturnsTheReplyBodyUnchanged() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 Hello there"))
        assertEquals("1 Hello there", m.read(1))
        assertEquals(null, m.read(4))
    }

    @Test
    fun aDuplicateReplyIsReportedOnce() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 same text"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 1, "WLNK-1", "1 same text"))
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
    }

    // ---- login ---------------------------------------------------------------------------

    @Test
    fun loginWaitsForTheThreeDigitChallengeAndShufflesTheResponse() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))   // an ack first
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))    // the challenge
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack2"))   // RESP's ack
        assertTrue(m.login())

        val resp = g.sent[1].second.removePrefix("RESP ")
        assertEquals(6, resp.length)
        // the three positioned characters of AbC123 (1, b, 2) plus three others, any order
        assertEquals(("1b2" + resp.filterNot { it in "1b2" }).toSortedSet(), resp.toSortedSet())
        assertEquals(3, resp.count { it in "1b2" })
    }

    @Test
    fun aPasswordShorterThanAChallengePositionIsRefused() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "Ab")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "15"))
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("past the end"))
        assertEquals(1, g.sent.size)              // only LOGIN went out
    }

    @Test
    fun aLoginThatNeverCompletesReportsIt() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("challenge"))
    }

    @Test
    fun thePasswordIsNeverWrittenToAMessageOrALog() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack2"))
        m.login()
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(1)))
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(2)))
        m.sendLine("body")

        val everything = buildString {
            g.sent.forEach { append(it.first); append(' '); append(it.second); append('\n') }
            m.failure?.let { append(it); append('\n') }
            m.received().forEach { append(it.text); append('\n') }
        }
        assertFalse(everything.contains("AbC123"))
    }
}
}
