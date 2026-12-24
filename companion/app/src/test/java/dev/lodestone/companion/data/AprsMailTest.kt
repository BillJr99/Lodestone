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
    fun happyPathSendsEachLineOnceAndEndsWithEx() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Test Message"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(1)))
        assertTrue(m.sendLine("Some text for the body"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(2)))
        assertTrue(m.sendLine("Some more text"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(3)))
        assertTrue(m.finish())

        val onAir = g.sent.map { it.second }
        assertEquals(4, onAir.size)
        assertEquals("SP sam@example.test Test Message", onAir[0])
        assertEquals("Some text for the body", onAir[1])
        assertEquals("Some more text", onAir[2])
        assertEquals("/EX", onAir[3])
        assertTrue(m.complete)
        assertEquals(null, m.failure)
    }

    @Test
    fun aLateAckOfAnEarlierTryDoesNotAcknowledgeTheNextLine() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        // Line 2 goes out with its own number (2); the reply is the late ack of try 1 (number 1).
        assertFalse(m.sendLine("first"))
        assertTrue(m.failure!!.contains("line 2"))
        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertEquals(4, g.sent.size)          // SP + three attempts at line 2
    }

    @Test
    fun helpTextDuringAWaitGoesToTheInboxAndDoesNotEndTheWait() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "H or ? for help"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(2)))
        assertTrue(m.sendLine("first"))

        assertTrue(m.received().any { it.text == "H or ? for help" })
        assertEquals(3, g.sent.size)          // SP + the line, sent once
    }

    @Test
    fun lostAckStopsAndNamesTheLine() = runTest {
        val g = FakeGateway()                 // nothing ever comes back
        val m = mail(g)
        m.begin("sam@example.test", "Hi")     // no ack for SP either
        assertFalse(m.sendLine("first"))

        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertFalse(m.complete)
    }

    @Test
    fun rejectStopsAndNamesTheLine() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "rej2"))
        assertFalse(m.sendLine("second"))

        assertTrue(m.failure!!.contains("rejected"))
        assertTrue(m.failure!!.contains("line 2"))
        assertFalse(m.complete)
    }

    @Test
    fun cancelHalfWaySendsNothingFurther() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(1)))
        m.sendLine("first")
        m.cancel()

        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(2, g.sent.size)
    }
}
