// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.AutoReply
import dev.lodestone.companion.protocol.ChannelRecord
import dev.lodestone.companion.protocol.FrameAssembler
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.NearbyWire
import dev.lodestone.companion.protocol.RadioContact
import dev.lodestone.companion.protocol.RadioState
import dev.lodestone.companion.protocol.SettingWhat
import dev.lodestone.companion.protocol.WizardSaveResult
import dev.lodestone.companion.sat.SatWire
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A radio that stops answering, and a link that ends while an answer is awaited. Both end the request with a
 * CancellationException inside (the timeout's, or the waiting answer's), which must not be taken for "this coroutine
 * was cancelled": the caller would get no result, no message and a busy flag that never clears.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SilentRadioTest {
    private val device = "00:00:00:00:00:01"

    private suspend fun TestScope.connect(transport: RadioTransport): RadioSession {
        val s = RadioSession(transport, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        s.connect(device, LinkMode.Link)
        assertEquals(Stage.Ready, s.connection.value.stage)
        return s
    }

    /** What [op] came to: "returned: ..." or "threw: ...". */
    private suspend fun outcome(op: suspend () -> Any?): String =
        try { "returned: ${op()}" } catch (e: Throwable) { "threw: ${if (e is CancellationException) "cancellation " else ""}$e" }

    // The restore: whatever ends the link, the person reads what was written.

    private suspend fun TestScope.restoreStoppedBy(how: (MockRadio, MockTransport) -> Unit): String {
        val radio = MockRadio(); val t = MockTransport(radio)
        val s = connect(t)
        val snap = s.readSettingsSnapshot()!!
        return outcome { s.restoreSettingsSnapshot(snap) { done, _ -> if (done == 5) how(radio, t) } }
    }

    @Test fun aRadioThatGoesSilentDuringTheChannelsLeavesAReport() = runTest {
        val o = restoreStoppedBy { radio, _ -> radio.mode = LinkMode.Kiss }
        assertTrue(o, o.startsWith("returned: The radio did not answer.") && o.contains("Written: the settings record") && o.contains("Not sure: channel "))
    }

    @Test fun aLostLinkDuringTheChannelsLeavesAReport() = runTest {
        val o = restoreStoppedBy { _, t -> t.loseConnection() }
        assertTrue(o, o.startsWith("returned:") && o.contains("Written: the settings record"))
    }

    @Test fun aDisconnectWhileAnAnswerIsAwaitedLeavesAReport() = runTest {
        val radio = MockRadio(); val s = connect(MockTransport(radio))
        val snap = s.readSettingsSnapshot()!!
        var o = "never finished"
        val job = launch { o = outcome { s.restoreSettingsSnapshot(snap) { done, _ -> if (done == 5) radio.mode = LinkMode.Kiss } } }
        runCurrent()
        s.disconnect()
        job.join()
        assertTrue(o, o.startsWith("returned: The radio connection changed.") && o.contains("Written: the settings record") && o.contains("Not sure: channel "))
    }

    // Every other request that a screen waits for.

    private val sat = SatWire.Info(null, 0, 0)

    private val operations: Map<String, suspend (RadioSession) -> Any?> = mapOf(
        "quick message" to { it.saveQuickMessage(0, "hello") },
        "contact" to { it.saveRadioContact("N0CALL", "Test") },
        "contact delete" to { it.deleteRadioContact(RadioContact(0, "N0CALL", "Test")) },
        "auto reply" to { it.saveAutoReply(AutoReply(false, 0, "*", "")) },
        "satellites" to { it.syncSatellites(emptyList(), sat) },
        "editor save" to { it.writeSettingRecord(it.session, SettingWhat.RADIO, ByteArray(14)) },
        "settings record" to { it.writeSettingsRecord(SettingWhat.RADIO, ByteArray(14), "radio") },
        "channels" to { (it.writeAirbandChannels(listOf(ByteArray(ChannelRecord.LEN)), BooleanArray(ChannelRecord.MAX_CHANNELS)) as AirbandWrite.Refused).reason },
        "wizard save" to { (it.saveWizardSettings("N0CALL", 1) as WizardSaveResult.Failed).reason },
        "message" to { (it.sendMessage("N0CALL", "hi") as SendResult.Failed).reason },
        "step" to { it.step(0, 1) },
        "calibration" to { it.refreshRad950() },
    )
    private val reads: Map<String, suspend (RadioSession) -> Any?> = mapOf(
        "snapshot" to { it.readSettingsSnapshot() },
        "channel records" to { it.readChannelRecords() },
        "channel positions" to { it.readChannelPositions() },
        "used channels" to { it.usedChannels() },
        "frequencies" to { it.readAllChannelFrequencies() },
        "wizard" to { it.loadWizardSettings() },
    )
    /** These say so with an exception that a screen catches and shows. */
    private val throwing: Map<String, suspend (RadioSession) -> Any?> = mapOf(
        "waypoints" to { it.refreshWaypoints() },
        "editor read" to { it.readSettingRecord(it.session, SettingWhat.SETTINGS) },
        "log" to { it.readLog() },
        "nearby bank" to { it.readNearbyBank { true } },
    )

    private fun check(end: String, name: String, o: String) = when (name) {
        in operations -> assertTrue("$end, $name: $o", o.startsWith("returned: ") && !o.endsWith(" null") && "ancel" !in o && "Timed" !in o)
        in reads -> assertEquals("$end, $name", "returned: null", o)
        else -> assertTrue("$end, $name: $o", o.startsWith("threw: ") && "cancellation" !in o && "RadioSession" in o)
    }

    @Test fun aSilentRadioEndsEveryRequestWithAnAnswer() = runTest {
        for ((name, op) in operations + reads + throwing) {
            val radio = MockRadio(nearbyWritable = true); val s = connect(MockTransport(radio))
            radio.mode = LinkMode.Kiss
            check("silent", name, outcome { op(s) })
        }
    }

    @Test fun aDisconnectEndsEveryRequestWithAnAnswer() = runTest {
        for ((name, op) in operations + reads + throwing) {
            val radio = MockRadio(nearbyWritable = true); val s = connect(MockTransport(radio))
            radio.mode = LinkMode.Kiss
            var o = "never finished"
            val job = launch { o = outcome { op(s) } }
            runCurrent()
            s.disconnect()
            job.join()
            check("disconnect", name, o)
        }
    }

    /** The digipeater's read and write throw what its screen shows. */
    @Test fun aSilentRadioGivesTheDigipeaterScreenItsMessage() = runTest {
        val radio = MockRadio(digiCap = true); val s = connect(MockTransport(radio))
        radio.mode = LinkMode.Kiss
        for (o in listOf(outcome { s.readDigi(s.session) }, outcome { s.applyDigi(s.session, 0, 1) }))
            assertTrue(o, o.startsWith("threw: ") && "did not answer" in o && "cancellation" !in o)
    }

    @Test fun aNearbyUpdateThatLosesTheRadioReportsWhichSlotIsUnsure() = runTest {
        for (drop in listOf(false, true)) {
            val radio = MockRadio(nearbyWritable = true); val s = connect(MockTransport(radio))
            val bank = s.readNearbyBank { true }
            val want = mapOf(3995 to NearbyWire.Tuning(14_698_500, 14_638_500, false, 948, 1188, "TEST A"))
            radio.nearbyBusyReadsAfterApply = 1 // the read-back waits, and the radio goes silent meanwhile
            var o: NearbyWriteReport? = null
            val job = launch { o = s.applyNearbyPreview(bank, want) { if (radio.nearbyApplies.isNotEmpty()) radio.mode = LinkMode.Kiss; true } }
            runCurrent()
            testScheduler.advanceTimeBy(100)
            runCurrent()
            if (drop) s.disconnect()
            job.join()
            assertEquals("drop=$drop", listOf(3995), o?.unreadable)
            assertNotNull(o?.reason)
        }
    }

    /** A key that went out and got no answer may have worked: it is never called "not sent". */
    @Test fun aKeyWithoutAnAnswerIsUnknown() = runTest {
        for (drop in listOf(false, true)) {
            val radio = MockRadio().also { it.remoteKeys = true }; val s = connect(MockTransport(radio))
            s.enterLiveView()
            s.refreshScreen()
            val screen = s.mirror.value!!
            radio.mode = LinkMode.Kiss
            var r: KeyResult? = null
            val job = launch { r = s.key(1, Press.Short, screen) }
            runCurrent()
            if (drop) s.disconnect()
            job.join()
            assertEquals("drop=$drop", KeyResult.Unknown, r)
        }
    }

    /** Delivers an answer, and the connection is reset before the code that waits for it runs. */
    private class ResetAfterAnswer(private val mock: MockTransport) : RadioTransport by mock {
        var reset: (() -> Unit)? = null
        override val incoming: Flow<ByteArray> = flow { mock.incoming.collect { emit(it); reset?.invoke() } }
    }

    /** The radio acted on the key, so "not sent" would be wrong here too. */
    @Test fun aKeyAnsweredJustBeforeAResetIsUnknown() = runTest {
        val radio = MockRadio().also { it.remoteKeys = true }
        val t = ResetAfterAnswer(MockTransport(radio)); val s = connect(t)
        s.enterLiveView()
        s.refreshScreen()
        val screen = s.mirror.value!!
        t.reset = { s.disconnect() }
        assertEquals(KeyResult.Unknown, s.key(1, Press.Short, screen))
        assertEquals("the radio got the key", 1, radio.requests.count { it == Msg.KEY })
    }

    /** Takes the message, answers, and then goes silent. */
    private class SilentAfterMessage(private val mock: MockTransport) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            mock.write(bytes)
            if (FrameAssembler().feed(bytes).firstOrNull()?.type == Msg.MSG_SEND) mock.radio.mode = LinkMode.Kiss
        }
    }

    /** The radio has the message, so the app must not ask for it to be sent again. */
    @Test fun aQueuedMessageIsNotCalledFailedWhenTheListGetsNoAnswer() = runTest {
        val radio = MockRadio(); val s = connect(SilentAfterMessage(MockTransport(radio)))
        val r = s.sendMessage("N0CALL", "hi")
        assertTrue("$r", r is SendResult.Queued)
        assertEquals("sent once", 1, radio.requests.count { it == Msg.MSG_SEND })
    }

    /** Takes one request of [type], answers it, and then goes silent. */
    private class SilentAfter(private val mock: MockTransport, private val type: Int) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            mock.write(bytes)
            if (FrameAssembler().feed(bytes).firstOrNull()?.type == type) mock.radio.mode = LinkMode.Kiss
        }
    }

    /**
     * The radio said yes, and only the reading of its state afterwards got no answer. That is no failure of the change:
     * a second step would move the frequency twice. The state on show is marked, and read again by itself.
     */
    @Test fun anAcceptedChangeIsNotCalledFailedWhenTheStateGetsNoAnswer() = runTest {
        val changes: Map<String, Pair<Int, suspend (RadioSession) -> String?>> = mapOf(
            "step" to (Msg.TUNE to { it.step(0, 1) }),
            "channel" to (Msg.TUNE to { it.tuneChannel(0, 5) }),
            "frequency" to (Msg.SLOT to { it.setFrequency(0, 146.94) }),
            "mode" to (Msg.SLOT to { it.setMode(0, 2) }),
            "active slot" to (Msg.SLOT to { it.makeActive(1) }),
        )
        val wrong = ArrayList<String>()
        for ((name, change) in changes) {
            val (type, op) = change
            val radio = MockRadio(); val s = RadioSession(SilentAfter(MockTransport(radio), type), backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 5_000)
            s.connect(device, LinkMode.Link)
            val before = s.radio.value!!
            val why = op(s)
            if (why != null) wrong += "$name: called failed: $why"
            if (s.radio.value != before.copy(confirmed = false)) wrong += "$name: the old state is not marked"
            radio.mode = LinkMode.Link
            testScheduler.advanceTimeBy(12_000)
            runCurrent()
            if (s.radio.value?.confirmed != true || s.radio.value == before) wrong += "$name: the state was not read again"
            if (radio.requests.count { it == type } != 1) wrong += "$name: sent ${radio.requests.count { it == type }} times"
            s.disconnect()
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    /** The other answer: a refusal is a failure with its reason, and the state on show stays as good as it was. */
    @Test fun aRefusedChangeIsCalledFailed() = runTest {
        val radio = MockRadio(); val s = connect(MockTransport(radio))
        val before = s.radio.value
        val noSuchSlot = 3
        val results = mapOf(
            "step" to s.step(noSuchSlot, 1),
            "channel" to s.tuneChannel(noSuchSlot, 5),
            "frequency" to s.setFrequency(noSuchSlot, 146.94),
            "mode" to s.setMode(noSuchSlot, 2),
            "active slot" to s.makeActive(noSuchSlot),
        )
        assertEquals(results.keys.associateWith { "The radio refused the change (BadArg)." }, results)
        assertEquals(before, s.radio.value)
    }

    /** The test radio takes a channel as the radio does: it must hold it, and the slot gets what the channel says. */
    @Test fun theTestRadioTunesOnlyToAChannelItHolds() = runTest {
        val radio = MockRadio(); val s = connect(MockTransport(radio))
        val before = s.radio.value
        assertEquals("The radio refused the change (no channel by that number).", s.tuneChannel(0, 700))
        assertEquals(before, s.radio.value)
        assertNull(s.tuneChannel(0, 5))
        val slot = s.radio.value!!.slots[0]
        assertEquals(listOf(5, 44_325_000L, 1, "70CM CALL"), listOf(slot.channel, slot.freq10Hz, slot.mode, slot.name))
        assertTrue(slot.onChannel)
    }

    /** News of the battery says nothing about the slots. */
    @Test fun aRadioEventDoesNotConfirmTheSlots() {
        val old = MockRadio.demoState().copy(confirmed = false)
        assertEquals(false, RadioState.applyEvent(old, byteArrayOf(1) + ByteArray(RadioState.RADIO_LEN)).confirmed)
    }

    /** The other half: when the coroutine itself is cancelled, it stops, and nothing turns that into a result. */
    @Test fun aCancelledCallerStaysCancelled() = runTest {
        val radio = MockRadio(); val s = connect(MockTransport(radio))
        radio.mode = LinkMode.Kiss
        var o = "nothing returned"
        val job = launch { o = outcome { s.saveQuickMessage(0, "hello") } }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(o, o.startsWith("threw: cancellation"))
    }

    // A write session the radio opened is always closed.

    /** Takes BEGIN and loses its answer. */
    private class LostBegin(private val mock: MockTransport) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            if (FrameAssembler().feed(bytes).firstOrNull()?.type == Msg.BEGIN) mock.radio.receive(bytes) else mock.write(bytes)
        }
    }

    @Test fun aLostAnswerToBeginStillEndsTheSession() = runTest {
        val writes: Map<String, suspend (RadioSession) -> String?> = mapOf(
            "restore" to { s -> s.restoreSettingsSnapshot(s.readSettingsSnapshot()!!) },
            "satellites" to { it.syncSatellites(emptyList(), sat) },
            "channels" to { (it.writeAirbandChannels(listOf(ByteArray(ChannelRecord.LEN)), BooleanArray(ChannelRecord.MAX_CHANNELS)) as AirbandWrite.Refused).reason },
        )
        for ((name, op) in writes) {
            val radio = MockRadio(); val s = connect(LostBegin(MockTransport(radio)))
            val why = op(s).orEmpty()
            assertTrue("$name: $why", why.contains("did not answer"))
            if (name == "restore") assertTrue(why, why.endsWith("Nothing was written."))
            assertTrue("$name: END is sent", radio.requests.lastIndexOf(Msg.END) > radio.requests.indexOf(Msg.BEGIN))
        }
    }
}
