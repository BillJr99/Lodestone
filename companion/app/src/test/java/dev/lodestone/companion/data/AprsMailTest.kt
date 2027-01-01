// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * APRSLink (WLNK-1) email exchange over APRS messages: compose line by line with the ack of that
 * line before each next one, `/EX` to finish, and the inbox read back from replies.
 *
 * The fake gateway below is the only Winlink stand-in here, and it behaves as the radio does: it
 * numbers every message it queues itself, transmits the first try at once and then repeats on the
 * radio's own schedule (`crates/ferrite-app/src/aprs.rs` `RETRY_S`: 30, 60, 120 and 240 seconds,
 * five tries), answers an ack only on [ackOnTry] tries, keeps other traffic coming between lines,
 * and ends its repeats at [stop]. Callsigns are invented; no test names a real person or address,
 * and each test generates its own temporary login input.
 *
 * `runTest` advances its virtual clock through `delay`, so the real schedule runs here in seconds:
 * a line waits up to 30 + 60 + 120 + 240 + 240 seconds before the radio gives up. The gateway ticks
 * on that same clock, which is what makes one transmission per line visible rather than assumed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AprsMailTest {
    private val loginInput = ('a'..'z').shuffled().take(10).joinToString("")


    /** One queued message of ours, as the radio holds it: its number, text, state and try count. */
    private class Out(
        val number: Int,
        val text: String,
        var state: MessageState = MessageState.Pending,
        var tries: Int = 0,
        var nextAt: Long = 0L,
    )

    /** A scripted gateway on the test's clock: it sends, repeats and stops like the radio. */
    private class FakeGateway(
        private val testScheduler: TestCoroutineScheduler,
        override val callsign: String = "WLNK-1",
        /** Which try gets the ack; null never answers. 1 is the first transmission. */
        var ackOnTry: Int? = 1,
        val tries: Int = TRIES,
        /** Extra reply for a message text, or null for none. */
        private val reply: (String) -> String? = { null },
    ) : AprsMailGateway {
        /** Every message handed to the radio, in order: the station and the text. */
        val sent = ArrayList<Pair<String, String>>()
        /** Every transmission the radio made of its own messages: (number, try). */
        val onAir = ArrayList<Pair<Int, Int>>()
        /** Every MSG_STOP: the station and the text asked to stop. */
        val stopped = ArrayList<Pair<String, String>>()
        /** Inbound text the exchange has seen, newest first, as the radio stores it. */
        val seen = ArrayList<AprsMessage>()
        /** Replies waiting for [nextInbound], in order. */
        private val queued = ArrayDeque<String>()
        var number = 1
        /** Set by a test to refuse the next send, as a busy radio would. */
        var fail: String? = null

        /** The radio's own messages, newest first, as MSGS reports them. */
        private val ours = ArrayList<Out>()

        /** The test scheduler's clock, which moves when a delay is awaited or time is advanced. */
        private fun now() = testScheduler.currentTime

        override suspend fun send(to: String, text: String): String? {
            sent += to to text
            fail?.let { fail = null; return null }
            // The radio takes the message and queues it: a number of its own, its first try now.
            val n = number++
            val m = Out(n, text, nextAt = now() + waitAfter(1))
            ours.add(m)
            m.tries = 1
            onAir += n to 1
            if (ackOnTry == 1) {
                queued.addLast("ack$n")
                m.state = MessageState.Acked
            }
            reply(text)?.let { queued.addLast(it) }
            return n.toString()
        }

        override val inbound: List<AprsMessage> get() = seen

        override fun queue(message: AprsMessage) {
            if (message.inbound && message.peer == callsign) {
                queued.addLast(message.text)
                seen.add(0, message)
            }
        }

        override fun unread(text: String): AprsMessage {
            val message = AprsMessage(true, MessageState.Unread, 0, 0, callsign, text)
            seen.add(0, message)
            return message
        }

        fun listReplies(vararg entries: String) {
            queue(AprsMessage(true, MessageState.Unread, 0, 0, callsign, "ack$number"))
            for (entry in entries) queue(AprsMessage(true, MessageState.Unread, 0, 0, callsign, entry))
        }

        /** Puts a message straight into what [AprsMail.received] and [AprsMail.list] see. */
        fun _push(message: AprsMessage) { seen.add(0, message) }

        private fun waitAfter(attempt: Int) =
            if (attempt == tries) RETRY_WAIT_MS.last() else RETRY_WAIT_MS[attempt - 1]

        override suspend fun nextInbound(timeoutMs: Long): String? {
            // A poll can time out before its delay returns. Check the clock at the next poll.
            val now = now()
            for (m in ours) {
                if (m.state != MessageState.Pending && m.state != MessageState.Retrying) continue
                while (now >= m.nextAt && m.tries < tries) {
                    m.tries++
                    m.nextAt += waitAfter(m.tries)
                    onAir += m.number to m.tries
                    if (m.tries == ackOnTry) {
                        m.state = MessageState.Acked
                        queued.addLast("ack${m.number}")
                        break
                    }
                    m.state = MessageState.Retrying
                }
                if (m.tries == tries && now >= m.nextAt) m.state = MessageState.Failed
            }
            if (queued.isEmpty()) delay(timeoutMs)
            return queued.removeFirstOrNull()
        }

        override suspend fun stop(to: String, text: String) {
            stopped += to to text
            // The radio stops trying that message, as MSG_STOP does: kept, cancelled.
            ours.firstOrNull { it.text == text && (it.state == MessageState.Pending || it.state == MessageState.Retrying) }
                ?.let { it.state = MessageState.Cancelled }
        }

        companion object {
            const val TRIES = 5
            /** The radio's waits between tries (`RETRY_S`), then the last wait before it gives up. */
            val RETRY_WAIT_MS = AprsMail.RETRY_WAITS_S.map { it * 1000L } + AprsMail.LAST_WAIT_S * 1000L
        }
    }

    /** The exchange under the test's own clock. */
    private fun TestScope.mail(g: FakeGateway, password: String = "", retries: Int = AprsMail.RETRIES) =
        AprsMail(g, password = password, retries = retries, clock = { testScheduler.currentTime })

    // ---- compose -------------------------------------------------------------------------

    @Test
    fun happyPathSendsEachLineOnceAndEndsWithEx() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Test Message"))
        assertTrue(m.sendLine("Some text for the body"))
        assertTrue(m.sendLine("Some more text"))
        assertTrue(m.finish())

        assertEquals(listOf("SP sam@example.test Test Message", "Some text for the body", "Some more text", "/EX"),
            g.sent.map { it.second })
        // Four messages went out, each answered on its first try: exactly four transmissions, so no
        // line was repeated by anyone but the gateway itself answering.
        assertEquals(listOf(1, 1, 1, 1), g.onAir.map { it.second })
        assertTrue(m.complete)
        assertNull(m.failure)
    }

    @Test
    fun theRadioRepeatsALineUntilItsAckComesAndTheAppSendsItOnce() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 3)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))

        assertTrue(m.sendLine("first"))

        // The radio repeated the line on its own schedule; the app handed it over once.
        assertEquals(1, g.sent.count { it.second == "first" })
        assertEquals(3, g.onAir.count { it.first == 2 })
    }

    @Test
    fun helpTextDuringAWaitGoesToTheInboxAndDoesNotEndTheWait() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1, reply = { "H or ? for help" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        // A help reply arrives with the SP's ack; it must not be taken for the line's answer.
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "H or ? for help"))
        assertTrue(m.sendLine("first"))

        assertTrue(m.received().any { it.text == "H or ? for help" })
        assertEquals(2, g.sent.size)          // SP + the line, one message each
    }

    @Test
    fun lostAckStopsNamesTheLineAndStopsTheRadio() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        g.ackOnTry = null
        assertFalse(m.sendLine("first"))

        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertTrue(m.failure!!.contains("line 1"))
        assertFalse(m.complete)
        assertFalse("a timed-out line closes the compose", m.composing)
        // The radio tried the line its whole schedule, and the exchange asked it to stop it.
        assertEquals(FakeGateway.TRIES, g.onAir.count { it.first == 2 })
        assertEquals(listOf("WLNK-1" to "first"), g.stopped)
    }

    @Test
    fun rejectStopsAndNamesTheLine() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null, reply = { text -> if (text.startsWith("SP ")) "ack1" else "rej2" })
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertFalse(m.sendLine("second"))

        assertTrue(m.failure!!.contains("rejected"))
        assertTrue(m.failure!!.contains("line 1"))
        assertFalse(m.complete)
        assertFalse("a rejected line closes the compose", m.composing)
    }

    @Test
    fun aStrayAckIsNamedWhenTheLineGetsNoAcknowledgement() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertTrue(m.begin("[EMAIL]", "Hi"))
        g.ackOnTry = null
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack99"))
        assertFalse(m.sendLine("first"))
        assertTrue(m.failure!!.contains("ack 99"))
        assertTrue(m.failure!!.contains("while 2 was expected"))
    }

    @Test
    fun aRadioRefusalStopsTheExchange() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        // The line is refused before it ever reaches the air.
        g.fail = "too long"
        assertFalse(m.sendLine("anything"))
        assertTrue(m.failure!!.contains("refused"))
        assertEquals(2, g.sent.size)              // the SP and the refused line
    }

    @Test
    fun cancelHalfWaySendsNothingFurtherAndStopsTheRadio() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        g.ackOnTry = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { m.sendLine("first") }
        m.cancel()
        job.join()

        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(listOf("WLNK-1" to "first"), g.stopped)
        assertTrue(!job.isActive)
    }

    @Test
    fun cancelDuringTheLoginPromptStopsTheRadioToo() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g, password = loginInput)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { m.login() }
        m.cancel()
        job.join()

        assertTrue(m.failure!!.contains("cancelled"))
        assertEquals(listOf("WLNK-1" to "any characters"), g.stopped)
    }

    @Test
    fun aLineThatIsOnlyACommandIsNotSent() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        for (bad in listOf("/EX", "P", "L", "R2", "K1", "r 2", "F3 user", "H", "?X", "AL", "SMS someone hello")) {
            assertTrue(m.begin("sam@example.test", "Hi"))
            val before = g.sent.size
            assertFalse(m.sendLine(bad))
            assertEquals(before, g.sent.size)     // nothing went out
        }
        // A refusal stops that compose; the next begin() opens a new one.
        assertTrue(m.begin("[EMAIL]", "Hi"))
    }

    @Test
    fun proseThatBeginsLikeACommandStillGoesOut() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))

        assertTrue(m.sendLine("SPRING cleaning is done"))
        assertTrue(m.sendLine("SMSes are not commands"))
        assertTrue(m.finish())

        assertTrue(g.sent.any { it.second == "SPRING cleaning is done" })
        assertTrue(g.sent.any { it.second == "SMSes are not commands" })
    }

    @Test
    fun aLongLineSplitsIntoAprsMessages() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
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
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        val subject = "S".repeat(90)
        assertFalse(m.begin("sam@example.test", subject))
        assertTrue(m.failure!!.contains("take off"))
        assertEquals(0, g.sent.size)
    }

    // ---- inbox ---------------------------------------------------------------------------

    @Test
    fun listIsNewestFirst() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("1 first", "2 second", "??? something else")
        assertTrue(m.refreshList())

        // The list is newest first, as the radio reports them.
        assertEquals(listOf("??? something else", "2 second", "1 first"), m.list().map { it.raw })
    }

    @Test
    fun onlyTheRepliesOfTheLastListAreRead() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("1 old batch")
        assertTrue(m.refreshList())
        g.listReplies("2 this batch")
        assertTrue(m.refreshList())

        assertEquals(listOf("2 this batch"), m.list().map { it.raw })
        g.listReplies()
        assertTrue(m.refreshList())
        assertTrue(m.list().isEmpty())
        assertEquals(listOf("L", "L", "L"), g.sent.map { it.second })
    }

    @Test
    fun aDuplicateReplyIsReportedOnce() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("1 same text", "1 same text")
        assertTrue(m.refreshList())
        assertEquals(1, m.list().size)
    }

    @Test
    fun aQueuedReplyIsHeardByReceived() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 parcels arrived"))
        assertTrue(m.received().any { it.text == "2 parcels arrived" })
    }

    @Test
    fun repliesOutOfOrderStillReadByTheirNumber() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("3 third", "1 first", "2 second")
        assertTrue(m.refreshList())
        val bodies = m.list().associate { it.number to it.raw }
        assertEquals("1 first", bodies["1"])
        assertEquals("2 second", bodies["2"])
        assertEquals("3 third", bodies["3"])
    }

    @Test
    fun readAsksTheGatewayForTheNumber() = runTest {
        // The gateway answers R2 with the reply itself, whose text begins with a digit, so reading
        // by the list line alone could not tell it from a numbered reply.
        val g = FakeGateway(testScheduler, ackOnTry = 1, reply = { text ->
            if (text == "R2") "2 the whole message body" else "ack1"
        })
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 the whole message body"))

        assertEquals("2 the whole message body", m.read(2))
        assertTrue(g.sent.any { it.second == "R2" })
    }

    // ---- login ---------------------------------------------------------------------------

    @Test
    fun loginWaitsForTheThreeDigitChallengeAndShufflesTheResponse() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1, reply = { text ->
            when {
                text == "any characters" -> "425"
                text.startsWith("RESP ") -> "ack2"
                else -> "ack1"
            }
        })
        val m = mail(g, password = loginInput)
        assertTrue(m.login())

        val resp = g.sent.map { it.second }.first { it.startsWith("RESP ") }.removePrefix("RESP ")
        assertEquals(6, resp.length)
        // Random filler may repeat one of the selected characters.
        assertTrue(listOf(4, 2, 5).all { loginInput[it - 1] in resp })
        assertTrue(resp.all { it.isLetterOrDigit() })
    }

    @Test
    fun aPasswordShorterThanAChallengePositionIsRefused() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1, reply = { "125" })   // positions 1, 2 and 5; the password has 2
        val m = mail(g, password = loginInput.take(2))
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("past the end"))
        assertEquals(1, g.sent.size)              // only LOGIN went out
    }

    @Test
    fun aLoginThatNeverCompletesReportsIt() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g, password = loginInput)
        assertFalse(m.login())
        assertTrue(m.failure!!.contains("challenge"))
    }

    @Test
    fun anAckBeforeTheChallengeIsNotTakenForIt() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g, password = loginInput)
        // An ack for the login prompt arrives first, then the challenge, then RESP's ack.
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack2"))
        assertTrue(m.login())
        assertTrue(g.sent.any { it.second.startsWith("RESP ") })
    }

    @Test
    fun thePasswordIsNeverWrittenToAMessageOrALog() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1, reply = { text ->
            when {
                text == "any characters" -> "425"
                text.startsWith("RESP ") -> "ack2"
                else -> "ack1"
            }
        })
        val m = mail(g, password = loginInput)
        assertTrue(m.login())
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertTrue(m.sendLine("body"))

        val everything = buildString {
            g.sent.forEach { append(it.first); append(' '); append(it.second); append('\n') }
            g.stopped.forEach { append(it.first); append(' '); append(it.second); append('\n') }
            m.failure?.let { append(it); append('\n') }
            m.received().forEach { append(it.text); append('\n') }
        }
        assertFalse(everything.contains(loginInput))
    }

    @Test
    fun theRespIsNotCarriedInAnyFailureText() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        val m = mail(g, password = loginInput)
        assertFalse(m.login())
        val resp = g.sent.single { it.second.startsWith("RESP ") }
        assertEquals(listOf(resp), g.stopped)
        assertTrue(m.failure!!.contains("no acknowledgement"))
        assertFalse(m.failure!!.contains("RESP"))
        assertFalse(m.failure!!.contains(resp.second))
        assertFalse(m.received().any { it.text.contains(resp.second) })
    }

    @Test
    fun aRadioEchoOfTheStopDoesNotPutTheRespInReceived() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        val m = mail(g, password = loginInput)
        assertFalse(m.login())
        val resp = g.sent.single { it.second.startsWith("RESP ") }
        // The radio echoes the stop back as an inbound message.
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", resp.second))
        assertFalse(m.received().any { it.text == resp.second })
    }

    @Test
    fun aNewExchangeSeesAMessageLikeTheOneItStopped() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "425"))
        val m = mail(g, password = loginInput)
        assertFalse(m.login())
        val resp = g.sent.single { it.second.startsWith("RESP ") }
        // The radio echoes the stop back as an inbound message; the exchange hides it.
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", resp.second))
        assertFalse(m.received().any { it.text == resp.second })

        // A new compose opens a new exchange; the same text is now an ordinary inbound message.
        g.ackOnTry = 1
        assertTrue(m.begin("[EMAIL]", "Hi"))
        assertTrue(m.received().any { it.text == resp.second })
    }

    @Test
    fun aBodyStartingWithADigitIsNeverAListEntry() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g)
        g._push(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 parcels arrived"))
        assertTrue(m.list().isEmpty())
    }

    @Test
    fun aChallengeHasOneDeadlineAfterThePromptAck() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g, password = loginInput)
        assertFalse(m.login())
        assertEquals(AprsMail.ACK_TIMEOUT_MS, testScheduler.currentTime)
        assertTrue(m.failure!!.contains("challenge"))
    }

    @Test
    fun aLateAckDoesNotAcceptTheNextLine() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        g.ackOnTry = null
        g.number = 42 // Other traffic used the intervening numbers.
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "N0CALL", "ack42"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "rej42"))
        assertFalse(m.sendLine("first"))
        assertTrue(m.failure!!.contains("rejected"))
        assertEquals(listOf("WLNK-1" to "first"), g.stopped)
        // A rejection ends the compose: no further line or /EX can go, and the screen's Send line
        // must not come back on.
        assertFalse("a rejection closes the compose", m.composing)
        assertFalse(m.finish())
    }

    @Test
    fun retryCountBoundsTheWait() = runTest {
        for (retries in 0..4) {
            val g = FakeGateway(testScheduler, ackOnTry = null, tries = retries + 1)
            val m = mail(g, retries = retries)
            val start = testScheduler.currentTime
            assertFalse(m.begin("sam@example.test", "Hi"))
            assertEquals(listOf(270_000L, 300_000L, 360_000L, 480_000L, 720_000L)[retries], testScheduler.currentTime - start)
            assertEquals(retries + 1, g.onAir.size)
        }
    }

    @Test
    fun cancelledLoginCannotRestartItself() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g, password = loginInput)
        m.cancel()
        assertFalse(m.login())
        assertTrue(g.sent.isEmpty())
        assertEquals("cancelled", m.failure)
    }

    @Test
    fun wrappingKeepsEveryCharacterOfACommandLikeSuffix() = runTest {
        val g = FakeGateway(testScheduler)
        val m = mail(g)
        val body = "x".repeat(67) + "R2"
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertTrue(m.sendLine(body))
        assertEquals(body, g.sent.drop(1).joinToString("") { it.second })
        assertTrue(g.sent.drop(1).none { AprsMail.isCommand(it.second) })
        assertEquals(listOf("x".repeat(67), "x"), AprsMail.wrap("x".repeat(68)))
    }

    @Test
    fun aQueuedReadBodyIsDeliveredByTheNextPoll() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack1"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 parcels arrived"))
        val m = mail(g)
        assertEquals("2 parcels arrived", m.read(5))
        assertEquals(listOf("WLNK-1" to "R5"), g.sent)
        assertTrue(m.list().isEmpty())
    }

    @Test
    fun readBodyDoesNotChangeTheNumberListedByTheGateway() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("5 Shipping")
        assertTrue(m.refreshList())
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "ack2"))
        g.queue(AprsMessage(true, MessageState.Unread, 0, 0, "WLNK-1", "2 parcels arrived"))
        assertEquals("2 parcels arrived", m.read(5))
        assertEquals(listOf(AprsMailReply("5", "5 Shipping")), m.list())
    }

    @Test
    fun aReplyNumberCarriedFromTheListLineBeatsTheBodyText() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = null)
        val m = mail(g)
        g.listReplies("2 parcels arrived{5")
        assertTrue(m.refreshList())
        assertEquals(listOf(AprsMailReply("5", "2 parcels arrived{5")), m.list())
    }

    @Test
    fun aLineOrFinishBeforeTheSpIsRefused() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertFalse(m.sendLine("first"))
        assertTrue(m.failure!!.contains("no compose is open"))
        assertTrue(g.sent.isEmpty())
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertTrue(m.composing)
        assertTrue(m.sendLine("first"))
        assertTrue(m.finish())
        assertFalse(m.composing)
    }

    @Test
    fun cancelAfterACompleteSendLeavesTheSuccess() = runTest {
        val g = FakeGateway(testScheduler, ackOnTry = 1)
        val m = mail(g)
        assertTrue(m.begin("sam@example.test", "Hi"))
        assertTrue(m.sendLine("first"))
        assertTrue(m.finish())
        m.cancel()
        assertTrue(m.complete)
        assertNull(m.failure)
    }
}
