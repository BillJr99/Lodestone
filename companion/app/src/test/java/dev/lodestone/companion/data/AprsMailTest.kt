package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * APRSLink (WLNK-1) email exchange over APRS messages: compose line by line with the ack of that
 * line before each next one, `/EX` to finish, and the inbox read back from replies.
 *
 * The fake gateway below is the only Winlink stand-in here. Callsigns are invented; no test names
 * a real person or address, and the only password value is Winlink's own documented example.
 *
 * On the air one line waits 30 s for its ack and the radio then tries it again, four times over.
 * `runTest` runs on a fake clock that does not advance inside a suspending wait, so those waits
 * cannot be exercised as they happen on the radio. The tests therefore run one try per line
 * (`retries = 0`) with a short [TEST_ACK_TIMEOUT_MS], and the fake gateway answers while the
 * message is still going out, which is what a gateway on the air does. The production schedule is
 * [AprsMail.RETRIES] and [AprsMail.ACK_TIMEOUT_MS], the numbers the radio itself uses.
 */
class AprsMailTest {

    /** A scripted gateway: it numbers what it sends, records sends and stops, and answers in order. */
    private class FakeGateway(
        override val callsign: String = "WLNK-1",
        /** The reply to each message text, or null for none. */
        private val reply: (String) -> String? = { null },
    ) : AprsMailGateway {
        val sent = ArrayList<Pair<String, String>>()
        val stopped = ArrayList<Pair<String, String>>()
        var next: SendResult? = null
        private val queued = ArrayDeque<AprsMessage>()
        private val seen = ArrayList<AprsMessage>()
        private var number = 1

        override val inbound: List<AprsMessage> get() = seen
        override fun number(): String = (number++).toString()

        /** A real gateway answers while the message is still going out, so the reply is already queued. */
        override suspend fun send(to: String, text: String): SendResult {
            sent += to to text
            reply(text)?.let { queued.addLast(AprsMessage(true, MessageState.Unread, 0, 0, callsign, it)) }
            return next ?: SendResult.Queued(goesNow = true)
        }

        override fun queue(message: AprsMessage) { queued.addLast(message) }
        override fun unread(text: String) {
            seen.add(0, AprsMessage(true, MessageState.Unread, 0, 0, callsign, text))
        }

        /** Puts a message straight into what [AprsMail.received] and [AprsMail.list] see. */
        fun _push(message: AprsMessage) { seen.add(0, message) }

        override suspend fun nextInbound(timeoutMs: Long): String? {
            // A queued reply is there at once; with none, wait the slice on the test's clock, so
            // the exchange's wait stays open and Cancel has something to stop.
            while (queued.isEmpty()) delay(10)
            return queued.removeFirst().text
        }

        override suspend fun stop(to: String, text: String) { stopped += to to text }
    }

    /** One try per line, so a missing ack stops the exchange at once. */
    private fun mail(g: FakeGateway, password: String = "") =
        AprsMail(g, password = password, retries = 0, ackTimeoutMs = TEST_ACK_TIMEOUT_MS)

    /** The ack of the n-th message this gateway numbered, as APRS writes it ("ack3"). */
    private fun ackOf(n: Int) = "ack$n"

    // ---- compose -------------------------------------------------------------------------

    @Test
    fun happyPathSendsEachLineOnceAndEndsWithEx() = runTest {
        var sent = 0
        val g = FakeGateway(reply = { ackOf(++sent) })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Test Message"))
        assertTrue(m.sendLine("Some text for the body"))
        assertTrue(m.sendLine("Some more text"))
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
        val g = FakeGateway(reply = { "ack1" })     // always the ack of the first message
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        // Line 2 goes out with its own number (2); the only reply is the late ack of the SP (number 1).
        assertFalse(m.sendLine("first"))
        assertTrue(m.failure!!.contains("line 2"))
        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertEquals(2, g.sent.size)          // SP + the one try at line 2
    }

    @Test
    fun helpTextDuringAWaitGoesToTheInboxAndDoesNotEndTheWait() = runTest {
        val g = FakeGateway(reply = { if (it == "SP sam@example.test Hi") "ack1" else "ack2" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        // A help reply arrives while line 2 is going out; the line's own ack answers it.
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "H or ? for help"))
        assertTrue(m.sendLine("first"))

        assertTrue(m.received().any { it.text == "H or ? for help" })
        assertEquals(2, g.sent.size)          // SP + the line, sent once
    }

    @Test
    fun lostAckStopsAndNamesTheLine() = runTest {
        val g = FakeGateway(reply = { "ack1" })     // the SP is acked; the line never is
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertFalse(m.sendLine("first"))

        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertTrue(m.failure!!.contains("line 2"))
        assertFalse(m.complete)
    }

    @Test
    fun rejectStopsAndNamesTheLine() = runTest {
        val g = FakeGateway(reply = { if (it == "SP sam@example.test Hi") "ack1" else "rej2" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertFalse(m.sendLine("second"))

        assertTrue(m.failure!!.contains("rejected"))
        assertTrue(m.failure!!.contains("line 2"))
        assertFalse(m.complete)
    }

    @Test
    fun aRadioRefusalStopsTheExchange() = runTest {
        val g = FakeGateway(reply = { "ack1" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        g.next = SendResult.Failed("too long")
        assertFalse(m.sendLine("anything"))
        assertTrue(m.failure!!.contains("refused"))
        assertEquals(2, g.sent.size)              // the SP and the refused line
    }

    @Test
    fun cancelHalfWaySendsNothingFurther() = runTest {
        val g = FakeGateway(reply = { if (it.startsWith("SP ")) ackOf(1) else null })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { m.sendLine("first") }
        m.cancel()
        job.join()

        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(2, g.sent.size)
        assertTrue(!job.isActive)
    }

    @Test
    fun cancelDuringTheFirstWaitStopsTheRadioToo() = runTest {
        val g = FakeGateway(reply = { if (it.startsWith("SP ")) ackOf(1) else null })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { m.sendLine("first") }
        m.cancel()                                  // from the test's side, while the wait is open
        job.join()

        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(listOf("WLNK-1" to "first"), g.stopped)
        assertTrue(!job.isActive)
    }

    @Test
    fun aLineThatWouldEndOrRestartTheMailIsRefusedBeforeSending() = runTest {
        val g = FakeGateway(reply = { "ack1" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))

        for (bad in listOf("/EX", "P", "SP other@x.test again", "SMS someone hello")) {
            val before = g.sent.size
            assertFalse(m.sendLine(bad))
            assertTrue(m.failure!!.contains("end or restart"))
            assertEquals(before, g.sent.size)     // nothing went out
            m.cancel()                            // the refusal left the exchange stopped
        }
    }

    @Test
    fun aLongLineCannotBeSplitIntoSomethingThatLooksLikeACommand() = runTest {
        val g = FakeGateway(reply = { if (it.startsWith("SP ")) "ack1" else null })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        // 66 spaces then "P": the split makes a chunk exactly "P".
        val before = g.sent.size
        assertFalse(m.sendLine(" ".repeat(66) + "P"))
        assertTrue(m.failure!!.contains("\"P\""))
        assertEquals(before, g.sent.size)
    }

    @Test
    fun aLongPlainLineSplitsIntoAprsMessages() = runTest {
        var sent = 0
        val g = FakeGateway(reply = { ackOf(++sent) })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertTrue(m.sendLine("x".repeat(140)))

        val onAir = g.sent.drop(1).map { it.second }
        assertTrue(onAir.all { it.length <= 67 })
        assertEquals(3, onAir.size)               // 67 + 67 + 6
        assertEquals("x".repeat(140), onAir.joinToString(""))
    }

    @Test
    fun anOverlongSpLineIsRefusedWithTheNumberToTakeOff() = runTest {
        val g = FakeGateway(reply = { "ack1" })
        val m = mail(g)
        val subject = "S".repeat(90)
        assertFalse(m.begin("sam@example.test", subject))
        assertTrue(m.failure!!.contains("take off"))
        assertEquals(0, g.sent.size)
    }

    // ---- inbox ---------------------------------------------------------------------------

    @Test
    fun listIsNewestFirst() = runTest {
        val g = FakeGateway()
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "1 first"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 second"))
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "??? something else"))

        // The list is newest first, as the radio reports them.
        assertEquals(listOf("??? something else", "2 second", "1 first"), m.list().map { it.raw })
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
        val g = FakeGateway(reply = { text -> when {
            text == "any characters" -> "425"
            text.startsWith("RESP ") -> ackOf(2)
            else -> ackOf(3)
        } })
        val m = mail(g, password = "AbC123")
        assertTrue(m.login())

        val resp = g.sent[1].second.removePrefix("RESP ")
        assertEquals(6, resp.length)
        // the three positioned characters of AbC123 (1, b, 2) plus three others, any order
        assertEquals(("1b2" + resp.filterNot { it in "1b2" }).toSortedSet(), resp.toSortedSet())
        assertEquals(3, resp.count { it in "1b2" })
    }

    @Test
    fun aPasswordShorterThanAChallengePositionIsRefused() = runTest {
        val g = FakeGateway(reply = { "125" })   // positions 1, 2 and 5; the password has 2
        val m = mail(g, password = "Ab")
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("past the end"))
        assertEquals(1, g.sent.size)              // only LOGIN went out
    }

    @Test
    fun aLoginThatNeverCompletesReportsIt() = runTest {
        val g = FakeGateway()                     // no challenge ever comes
        val m = mail(g, password = "AbC123")
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("challenge"))
    }

    @Test
    fun anAckBeforeTheChallengeIsNotTakenForIt() = runTest {
        val g = FakeGateway()
        val m = mail(g, password = "AbC123")
        // An ack for the login prompt arrives first, then the challenge, then RESP's ack.
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack2"))
        assertTrue(m.login())
        assertEquals("RESP ", g.sent[1].second.substringBefore(' ') + " ")
    }

    @Test
    fun thePasswordIsNeverWrittenToAMessageOrALog() = runTest {
        val g = FakeGateway(reply = { text -> when {
            text == "any characters" -> "425"
            text.startsWith("RESP ") -> ackOf(2)
            else -> ackOf(3)
        } })
        val m = mail(g, password = "AbC123")
        assertTrue(m.login())
        assertTrue(m.sendLine("body"))

        val everything = buildString {
            g.sent.forEach { append(it.first); append(' '); append(it.second); append('\n') }
            m.failure?.let { append(it); append('\n') }
            m.received().forEach { append(it.text); append('\n') }
        }
        assertFalse(everything.contains("AbC123"))
    }

    private companion object {
        /** Short enough that a genuinely missing ack is quick under the test's fake clock. */
        const val TEST_ACK_TIMEOUT_MS = 50L
    }
}
