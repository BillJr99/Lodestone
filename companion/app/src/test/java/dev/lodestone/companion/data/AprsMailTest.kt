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

    @Test
    fun cancelDuringTheFirstWaitStopsTheRadioToo() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")     // no ack for SP, so this stops at once
        val job = launch(start = CoroutineStart.UNDISPATCHED) { m.sendLine("first") }
        yield()                                // the line goes out and starts its wait
        m.cancel()                             // from the test's side, mid-wait

        assertTrue(job.isCancelled || !job.isActive)
        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(listOf("WLNK-1" to "first"), g.stopped)
    }

    @Test
    fun aLineThatWouldEndOrRestartTheMailIsRefusedBeforeSending() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")

        for (bad in listOf("/EX", "P", "SP other@x.test again", "SMS someone hello")) {
            val before = g.sent.size
            assertFalse(m.sendLine(bad))     // it must be refused
            assertTrue(m.failure!!.contains("end or restart"))
            assertEquals(before, g.sent.size)     // nothing went out
        }
    }

    @Test
    fun aLongLineCannotBeSplitIntoSomethingThatLooksLikeACommand() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        // 66 spaces then "P": the split makes a chunk exactly "P".
        val before = g.sent.size
        assertFalse(m.sendLine(" ".repeat(66) + "P"))
        assertTrue(m.failure!!.contains("\"P\""))
        assertEquals(before, g.sent.size)
    }

    @Test
    fun aLongPlainLineSplitsIntoAprsMessages() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        val ids = listOf(2, 3, 4)
        ids.forEach { g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", ackOf(it))) }
        assertTrue(m.sendLine("x".repeat(140)))

        val onAir = g.sent.drop(1).map { it.second }
        assertTrue(onAir.all { it.length <= 67 })
        assertEquals(3, onAir.size)               // 67 + 67 + 6
        assertEquals("x".repeat(140), onAir.joinToString(""))
    }

    @Test
    fun anOverlongSpLineIsRefusedWithTheNumberToTakeOff() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        val subject = "S".repeat(90)
        assertFalse(m.begin("sam@example.test", subject))
        assertNotNull(m.failure)
        assertTrue(m.failure!!.contains("take off"))
        assertEquals(0, g.sent.size)
    }

    @Test
    fun aRadioRefusalStopsTheExchange() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        m.begin("sam@example.test", "Hi")
        g.next = SendResult.Failed("too long")
        assertFalse(m.sendLine("anything"))
        assertTrue(m.failure!!.contains("refused"))
        assertEquals(1, g.sent.size)              // the SP only
    }

    // ---- inbox ---------------------------------------------------------------------------

    @Test
    fun listIsNewestFirstWithUnnumberedTextLast() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "??? something else"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 second"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 first"))

        val list = m.list()
        assertEquals(listOf("??? something else", "2 second", "1 first"), list.map { it.raw })
    }

    @Test
    fun onlyTheRepliesOfTheLastListAreRead() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "9 old batch"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 this batch"))
        m.markListed(listOf(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 this batch")))

        assertEquals(listOf("2 this batch"), m.list().map { it.raw })
    }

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
