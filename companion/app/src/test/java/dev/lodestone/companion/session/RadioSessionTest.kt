// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.repoFile
import dev.lodestone.companion.sat.SatWire
import dev.lodestone.companion.transport.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioSessionTest {
    private val dev = "00:00:00:00:00:01"

    private fun TestScope.session(t: RadioTransport) = RadioSession(t, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)

    @Test fun connectsAndLoadsEverything() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t)
        s.startScan()
        assertEquals(Stage.Scanning, s.connection.value.stage); assertEquals(2, s.connection.value.devices.size)
        s.connect(dev)
        val c = s.connection.value
        assertEquals(Stage.Ready, c.stage); assertEquals("N0CALL-7", c.info!!.callsign); assertEquals("Lodestone 0.1.0 (mock)", c.hello!!.version); assertEquals(9600, c.baud)
        assertEquals(3, s.radio.value!!.slots.size); assertEquals(146.52, s.radio.value!!.slots[0].freqMhz, 1e-9)
        assertEquals(4, s.messages.value.size); assertEquals(10, s.channels.value.size); assertEquals(6, s.stations.value.size)
    }

    // Only this test peer speaks binary frames. The production terminal bridge accepts lines.
    @Test fun loadsAprsMessagesAndHeardStationsOverLoopback() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val radio = MockRadio()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = socket.getInputStream().read(buffer)
                        if (n < 0) break
                        radio.receive(buffer.copyOf(n)).forEach { socket.getOutputStream().write(it) }
                    }
                }
            }
            val transport = LocalTransport(this, port = server.localPort)
            val session = RadioSession(transport, this)
            try {
                withTimeout(10_000) { session.connect("127.0.0.1:${server.localPort}") }
                assertEquals(Stage.Ready, session.connection.value.stage)
                assertTrue(session.messages.value.any {
                    it.inbound && it.peer == "N0CALL-1" && it.text == "Net starts at 8 on the repeater"
                })
                assertTrue(session.stations.value.any { it.call == "N0CALL-2" && it.comment == "Home station" })
            } finally {
                session.disconnect()
                coroutineContext.cancelChildren()
            }
        }
    }

    @Test fun readsRadioWaypointsOverLink() = runTest(UnconfinedTestDispatcher()) {
        val expected = listOf(
            GpsWaypoint(0, "Camp", 45.4215, -75.6972, 1),
            GpsWaypoint(1, "Summit", 45.5, -75.8, 0),
        )
        val s = session(MockTransport(MockRadio(waypoints = expected.toMutableList())))
        s.connect(dev)

        s.refreshWaypoints()

        assertEquals(expected, s.waypoints.value)
    }

    @Test fun sendingAMessageQueuesItAndShowsItInTheInbox() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val r = s.sendMessage("w3abc-9", "see you at 8")
        assertEquals(SendResult.Queued(true, 1), r)
        val top = s.messages.value.first()
        assertFalse(top.inbound); assertEquals("W3ABC-9", top.peer); assertEquals(MessageState.Pending, top.state)
        assertEquals(5, s.messages.value.size)
    }

    @Test fun messageNumbersRunOneTo99AndWrapToOne() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        var last = 0
        repeat(99) { last = (s.sendMessage("w3abc-9", "m$it") as SendResult.Queued).id!! }
        assertEquals(99, last)
        // The firmware wraps at 99 (crates/ferrite-app/src/aprs_live.rs: id >= 99 -> 1), so the mock must too.
        assertEquals(1, (s.sendMessage("w3abc-9", "after the wrap") as SendResult.Queued).id)
    }

    @Test fun composeChecksAreLocalAndClear() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val before = t.writes
        assertTrue((s.sendMessage("", "x") as SendResult.Failed).reason.contains("callsign"))
        assertTrue((s.sendMessage("W3ABC", " ") as SendResult.Failed).reason.contains("message"))
        assertTrue((s.sendMessage("W3ABC", "x".repeat(68)) as SendResult.Failed).reason.contains("67"))
        assertEquals(before, t.writes)
    }

    @Test fun deletingAMessage() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        s.deleteMessage(s.messages.value.first { it.peer == "N0CALL-2" })
        assertEquals(3, s.messages.value.size)
    }

    /** LINK-49: stopping one of ours mid send marks it cancelled; a message no longer being tried is not found. */
    @Test fun stoppingASendCancelsItAndAnOlderOneIsNotFound() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        val t = MockTransport(radio); val s = session(t); s.connect(dev)
        s.sendMessage("w3abc-9", "hi")
        val sent = s.messages.value.first { !it.inbound && it.text == "hi" }
        assertEquals(MessageState.Pending, sent.state)

        assertNull(s.stopSending("W3ABC-9", "hi"))
        assertEquals(MessageState.Cancelled, radio.messages.first { it.text == "hi" }.state)
        // Nothing to that station with that text is being tried now, so the radio answers Invalid.
        assertNotNull(s.stopSending("W3ABC-9", "hi"))
        // The stop named exactly what was queued, and asked for nothing else.
        assertEquals(listOf("W3ABC-9" to "hi"), radio.sentMessages)
    }

    @Test fun pinLockNeedsTheRightPin() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(MockRadio(pin = "1234")); val s = session(t)
        s.connect(dev)
        assertEquals(Stage.NeedsPin, s.connection.value.stage)
        s.connect(dev, pin = "9999")
        assertEquals(Stage.NeedsPin, s.connection.value.stage); assertTrue(s.connection.value.error!!.contains("refused"))
        s.connect(dev, pin = "1234")
        assertEquals(Stage.Ready, s.connection.value.stage)
    }

    @Test fun aFailedConnectIsShownAndReleasesItsReader() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport(failConnect = "Could not connect (status 133).")
        val frames = MutableSharedFlow<ByteArray>()
        val transport = object : RadioTransport by mock {
            override val incoming = frames
        }
        val s = RadioSession(transport, backgroundScope)
        s.connect(dev, LinkMode.Cat)
        assertEquals(Stage.Failed, s.connection.value.stage)
        assertEquals("Could not connect (status 133).", s.connection.value.error)
        assertEquals(0, frames.subscriptionCount.value)

        mock.failConnect = null
        s.connect(dev, LinkMode.Cat)
        assertEquals(Stage.Ready, s.connection.value.stage)
        assertEquals(1, frames.subscriptionCount.value)
    }

    @Test fun aSupersededConnectDoesNotCancelTheNewReader() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        val frames = MutableSharedFlow<ByteArray>()
        val oldConnect = CompletableDeferred<Unit>()
        val transport = object : RadioTransport by mock {
            override val incoming = frames

            override suspend fun connect(deviceId: String) {
                if (deviceId == "old") oldConnect.await() else mock.connect(deviceId)
            }
        }
        val s = RadioSession(transport, backgroundScope)
        val old = async { s.connect("old", LinkMode.Cat) }
        assertEquals(1, frames.subscriptionCount.value)
        s.connect(dev, LinkMode.Cat)
        oldConnect.complete(Unit)
        old.await()
        assertEquals(Stage.Ready, s.connection.value.stage)
        assertEquals(1, frames.subscriptionCount.value)
    }

    @Test fun anUnansweredRequestTimesOutWithAHelpfulMessage() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio(mode = LinkMode.Kiss)   // a radio with KISS on never answers link frames
        val t = MockTransport(radio); val s = session(t)
        s.connect(dev, LinkMode.Link)
        assertEquals(Stage.Failed, s.connection.value.stage); assertTrue(s.connection.value.error!!.contains("0 5 8"))
    }

    @Test fun steppingAndTuningChangeTheRadio() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        assertNull(s.step(1, 2)); assertEquals(26, s.radio.value!!.slots[1].channel); assertEquals("CH 27", s.radio.value!!.slots[1].name)
        assertNull(s.makeActive(2)); assertEquals(2, s.radio.value!!.activeSlot)
        assertNull(s.setFrequency(2, 145.5)); assertEquals(145.5, s.radio.value!!.slots[2].freqMhz, 1e-9)
        assertNull(s.setMode(2, 2)); assertEquals("AM", s.radio.value!!.slots[2].modeName)
        assertNull(s.beacon()); assertEquals(1, t.radio.beacons)
    }

    @Test fun pushedMessagesArriveAsEvents() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        t.push(t.radio.pushMessage(AprsMessage(true, MessageState.Unread, 0, 0, "W3NEW", "just now")))
        assertEquals("W3NEW", s.messages.value.first().peer); assertEquals(5, s.messages.value.size)
    }

    @Test fun pushedStateEventsUpdateTheSlots() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        t.radio.state = t.radio.state.copy(slots = t.radio.state.slots.mapIndexed { i, sl -> if (i == 0) sl.copy(signalDbm = -50) else sl })
        t.push(t.radio.stateEvent())
        assertEquals(-50, s.radio.value!!.slots[0].signalDbm)
    }

    @Test fun fastLinkUnlocksAndRaisesTheBaud() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t)
        s.connect(dev, fast = true)
        assertEquals(115_200, s.connection.value.baud); assertEquals(115_200, t.radio.baud); assertEquals(Stage.Ready, s.connection.value.stage)
    }

    @Test fun liveViewReadsTheScreenText() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        s.refreshScreen()
        assertTrue(s.screen.value.first().startsWith("screen home")); assertTrue(s.screen.value.any { it.startsWith("card A active=1") })
    }

    // Live View mirror and the single-flight key path (no UI calls key yet).

    private var now = 0L

    private fun TestScope.mirrorSession(t: RadioTransport) =
        RadioSession(t, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000, clock = { now })

    /** Holds the write of one request type until [release] completes; counts and optionally swallows it. */
    private class Gate(private val mock: MockTransport, val type: Int, val swallow: Boolean = false) : RadioTransport by mock {
        val release = CompletableDeferred<Unit>()
        @Volatile var armed = false
        var held = 0
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (armed && f?.type == type) {
                held++
                if (swallow) return
                release.await()
            }
            mock.write(bytes)
        }
    }

    /** Answers `READ_MANY` of `what::POSITION` using [handler], forwarding every other frame to [mock]. */
    private class PositionTransport(
        private val mock: MockTransport,
        private val afterPush: () -> Unit = {},
        private val handler: (first: Int, count: Int) -> Pair<Status, ByteArray>,
    ) : RadioTransport by mock {
        val pagesRequested = ArrayList<Int>()
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (f != null && f.type == Msg.READ_MANY && f.payload.isNotEmpty() && (f.payload[0].toInt() and 0xFF) == ChannelPositions.WHAT) {
                val r = Reader(f.payload)
                r.u8()
                val first = r.u16()
                val count = r.u16()
                pagesRequested += first
                val (status, data) = handler(first, count)
                mock.push(listOf(LinkCodec.build(f.type or LinkCodec.ANSWER, f.seq, byteArrayOf(status.code.toByte()) + data)))
                afterPush()
                return
            }
            mock.write(bytes)
        }
    }

    private fun positionPage(next: Int, vararg entries: Pair<Int, Pair<Double, Double>>): ByteArray {
        val w = Writer().u16(next)
        for ((index, coords) in entries) {
            val lat = (coords.first * 1e7).toInt().toLong() and 0xFFFF_FFFFL
            val lon = (coords.second * 1e7).toInt().toLong() and 0xFFFF_FFFFL
            val rec = Writer().u32(lat).u32(lon).toBytes()
            w.u16(index).u8(rec.size).bytes(rec)
        }
        return w.toBytes()
    }

    @Test fun readChannelPositionsRethrowsCancellation() = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.READ_MANY); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        val job = async { s.readChannelPositions() }
        assertEquals(1, g.held)
        job.cancelAndJoin()
        assertTrue("a cancelled read must stay cancelled, not return null", job.isCancelled)
    }

    @Test fun aCancelledConnectDoesNotPublishReady() = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.READ_MANY); val s = mirrorSession(g)
        g.armed = true
        val job = async { s.connect(dev) }
        assertEquals(1, g.held)
        job.cancelAndJoin()
        assertTrue("a cancelled connect must stay cancelled", job.isCancelled)
        assertNotSame(Stage.Ready, s.connection.value.stage)
    }

    @Test fun aCancelledTuneStaysCancelled() = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.TUNE); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        val job = async { s.tuneChannel(1, 2) }
        assertEquals(1, g.held)
        job.cancelAndJoin()
        assertTrue("a cancelled tune must stay cancelled", job.isCancelled)
    }

    @Test fun readChannelPositionsPaginatesMultiplePagesAndDecodesCoords() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        val transport = PositionTransport(mock) { first, _ ->
            when (first) {
                0 -> Status.Ok to positionPage(64, 0 to (40.1234 to -75.4321))
                64 -> Status.Ok to positionPage(ChannelRecord.MAX_CHANNELS, 70 to (40.1200 to -75.4000))
                else -> Status.Ok to positionPage(ChannelRecord.MAX_CHANNELS)
            }
        }
        val s = mirrorSession(transport)
        s.connect(dev)
        val positions = checkNotNull(s.readChannelPositions())
        assertEquals(listOf(0, 64), transport.pagesRequested)
        assertEquals(setOf(0, 70), positions.keys)
        assertEquals(40.1234, positions.getValue(0).latDeg, 1e-6)
        assertEquals(-75.4321, positions.getValue(0).lonDeg, 1e-6)
        assertEquals(40.1200, positions.getValue(70).latDeg, 1e-6)
        assertEquals(-75.4000, positions.getValue(70).lonDeg, 1e-6)
    }

    @Test fun readChannelPositionsReturnsNullOnNonAdvancingPage() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        val transport = PositionTransport(mock) { first, _ ->
            Status.Ok to positionPage(first, 0 to (40.1234 to -75.4321))
        }
        val s = mirrorSession(transport)
        s.connect(dev)
        assertNull(s.readChannelPositions())
        assertEquals(listOf(0), transport.pagesRequested)
    }

    @Test fun readChannelPositionsReturnsNullOnRadioError() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        val transport = PositionTransport(mock) { _, _ -> Status.Refused to ByteArray(0) }
        val s = mirrorSession(transport)
        s.connect(dev)
        assertNull(s.readChannelPositions())
    }

    @Test fun readChannelPositionsReturnsNullWhenSessionChangesMidRead() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        lateinit var s: RadioSession
        val transport = PositionTransport(
            mock,
            afterPush = {
                // Bump session generation after the final page is delivered so `if (session != generation)` drops the stale map.
                val field = RadioSession::class.java.getDeclaredField("session").apply { isAccessible = true }
                field.setLong(s, field.getLong(s) + 1L)
            },
        ) { _, _ ->
            Status.Ok to positionPage(ChannelRecord.MAX_CHANNELS, 0 to (40.1234 to -75.4321))
        }
        s = mirrorSession(transport)
        s.connect(dev)
        assertNull(s.readChannelPositions())
    }

    @Test fun staleRefreshAfterReconnectIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.UI); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        val stale = async { runCatching { s.refreshScreen() } }
        assertEquals(1, g.held)
        val again = async { s.connect(dev) }
        g.release.complete(Unit)
        stale.await(); again.await()
        assertNull(s.mirror.value); assertTrue(s.screen.value.isEmpty())
    }

    @Test fun demoSwitchInvalidatesMirror() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = mirrorSession(t); s.connect(dev)
        s.refreshScreen()
        assertNotNull(s.mirror.value)
        s.disconnect()   // what the demo switch does first
        assertNull(s.mirror.value); assertTrue(s.screen.value.isEmpty())
        val before = t.writes
        assertTrue(s.key(5, Press.Short, s.mirror.value) is KeyResult.NotSent)
        assertEquals(before, t.writes)
    }

    @Test fun duplicateTapSendsOneRequest() = runTest(UnconfinedTestDispatcher()) {
        val mock = keypadTransport(); val g = Gate(mock, Msg.KEY); val s = mirrorSession(g); s.connect(dev)
        s.refreshScreen()
        g.armed = true
        val first = async { s.key(5, Press.Short, s.mirror.value) }
        val second = async { s.key(5, Press.Short, s.mirror.value) }
        assertEquals(1, g.held)
        g.release.complete(Unit)
        assertSame(KeyResult.Ok, first.await()); assertSame(KeyResult.Ok, second.await())
        assertEquals(1, mock.radio.keys.size)
        assertArrayEquals(byteArrayOf(5, 2), mock.radio.keys.single())
    }

    @Test fun expiredSnapshotBlocksControl() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport(); val s = mirrorSession(t); s.connect(dev)
        s.refreshScreen()
        now = 3_000
        assertSame(KeyResult.Ok, s.key(5, Press.Short, s.mirror.value))
        now = 3_001
        assertTrue(s.mirror.value!!.expired(now))
        assertTrue(s.key(5, Press.Short, s.mirror.value) is KeyResult.NotSent)
        assertEquals(1, t.radio.keys.size)
        assertNotNull(s.mirror.value)   // Screenshot reads this and stays allowed
    }

    @Test fun routeExitWithInFlightReplyDropsIt() = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.UI); val s = mirrorSession(g); s.connect(dev)
        s.enterLiveView()
        g.armed = true
        val inFlight = async { s.refreshScreen() }
        assertEquals(1, g.held)
        s.leaveLiveView(); s.enterLiveView()   // a new visit: the old visit's reply must not land in it
        g.release.complete(Unit)
        inFlight.await()
        assertNull(s.mirror.value)
    }

    @Test fun controlQueuedBehindUnrelatedCommandRechecksAfterMutex() = runTest(UnconfinedTestDispatcher()) {
        val mock = keypadTransport(); val g = Gate(mock, Msg.STATE); val s = mirrorSession(g); s.connect(dev)
        s.refreshScreen()
        g.armed = true
        val slow = async { s.refreshState() }
        assertEquals(1, g.held)
        val key = async { s.key(5, Press.Short, s.mirror.value) }
        now = 5_000   // the snapshot expires while the key waits for the lock
        g.release.complete(Unit)
        slow.await()
        assertTrue(key.await() is KeyResult.NotSent)
        assertTrue(mock.radio.keys.isEmpty())
    }

    @Test fun noReplayAfterAmbiguousTimeout() = runTest(UnconfinedTestDispatcher()) {
        val mock = keypadTransport(); val g = Gate(mock, Msg.KEY, swallow = true); val s = mirrorSession(g); s.connect(dev)
        s.refreshScreen()
        g.armed = true
        assertSame(KeyResult.Unknown, s.key(5, Press.Short, s.mirror.value))
        assertEquals(1, g.held)
        assertTrue(mock.radio.keys.isEmpty())
    }

    @Test fun keyRefusedWhenNotLinkMode() = runTest(UnconfinedTestDispatcher()) {
        for (mode in listOf(LinkMode.Cat, LinkMode.Kiss)) {
            val t = MockTransport(MockRadio(mode = mode)); val s = mirrorSession(t)
            s.connect(dev, mode)
            val before = t.writes
            assertTrue(s.key(5, Press.Short, s.mirror.value) is KeyResult.NotSent)
            assertEquals(before, t.writes)
        }
    }

    @Test fun keyMapsTheRadiosAnswerAndNeverSendsAPttCode() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport(); val s = mirrorSession(t); s.connect(dev)
        s.refreshScreen()
        t.radio.refuseKeys = true
        assertSame(KeyResult.Refused, s.key(5, Press.Short, s.mirror.value))
        for (code in listOf(22, 24, 25, 26, 0x80, 0x81, -1)) assertTrue(s.key(code, Press.Short, s.mirror.value) is KeyResult.NotSent)
        assertEquals(1, t.radio.keys.size)
    }

    @Test fun holdToTalkSendsOnThenAliveAndReleaseSendsOneOff() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        val press = PttPress()
        val down = async { s.pttDown(press, Msg.PTT_ACTIVE) { true } }
        runCurrent()
        assertEquals(1, t.radio.keys.size)
        assertArrayEquals(byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_ON.toByte(), Msg.PTT_ACTIVE.toByte()), t.radio.keys.single())
        now += 500; advanceTimeBy(500); runCurrent()
        now += 500; advanceTimeBy(500); runCurrent()
        assertEquals("ON then two ALIVEs", 3, t.radio.keys.size)
        assertTrue(s.connection.value.ptt.active)
        s.pttUp(press); runCurrent()
        assertEquals(4, t.radio.keys.size)
        assertArrayEquals(byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_OFF.toByte()), t.radio.keys.last())
        now += 2_000; advanceTimeBy(2_000); runCurrent()
        assertEquals("the keepalive stopped", 4, t.radio.keys.size)
        assertFalse(s.connection.value.ptt.active)
        assertSame(KeyResult.Ok, down.await())
    }

    @Test fun aQuickTapCannotKeyAfterTheFingerIsGone() = runTest(UnconfinedTestDispatcher()) {
        val mock = pttTransport(); val gate = Gate(mock, Msg.READ); val s = mirrorSession(gate); s.connect(dev)
        now = 1_000
        val press = PttPress()
        // Hold the hold-cap read so pttDown is still waiting when the gesture releases: the ON must not go out.
        gate.armed = true
        val down = async { s.pttDown(press, Msg.PTT_ACTIVE) { true } }
        runCurrent()
        val up = async { s.pttUp(press) }   // the gesture releases before pttDown's ON goes out
        runCurrent()
        gate.release.complete(Unit)
        runCurrent()
        up.await()
        assertTrue("no ON after the release", mock.radio.keys.none { it.size == 3 && it[1] == Msg.PTT_ON.toByte() })
        assertTrue(down.await() is KeyResult.NotSent)
    }

    @Test fun aReleaseWhileTheHoldCapIsReadSendsNoOn() = runTest(UnconfinedTestDispatcher()) {
        val mock = pttTransport(); val gate = Gate(mock, Msg.READ); val s = mirrorSession(gate); s.connect(dev)
        now = 1_000
        gate.armed = true
        val press = PttPress()
        val down = async { s.pttDown(press, Msg.PTT_ACTIVE) { true } }
        runCurrent()   // pttDown is held reading the hold cap
        val up = async { s.pttUp(press) } // the gesture releases while that read is in flight
        runCurrent()
        gate.release.complete(Unit)
        runCurrent()
        up.await()
        assertTrue("no ON after the release", mock.radio.keys.none { it.size == 3 && it[1] == Msg.PTT_ON.toByte() })
        assertTrue(down.await() is KeyResult.NotSent)
    }

    @Test fun aCancelWhileTheHoldCapIsReadSendsNoOn() = runTest(UnconfinedTestDispatcher()) {
        val mock = pttTransport(); val gate = Gate(mock, Msg.READ); val s = mirrorSession(gate); s.connect(dev)
        now = 1_000
        gate.armed = true
        val down = async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true } }
        runCurrent()
        down.cancel()
        gate.release.complete(Unit)
        runCurrent()
        assertTrue("no ON after a cancel", mock.radio.keys.none { it.size == 3 && it[1] == Msg.PTT_ON.toByte() })
    }

    @Test fun aNewPressClearsTheOldCutMessage() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true } }
        runCurrent()
        t.radio.refuseKeys = true
        now += 500; advanceTimeBy(500); runCurrent()
        now += 500; advanceTimeBy(500); runCurrent()
        assertNotNull("the cut left a message", s.connection.value.pttMessage)
        t.radio.refuseKeys = false
        async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true } }
        runCurrent()
        assertNull("a new press clears the old message", s.connection.value.pttMessage)
    }

    @Test fun aSecondPressReplacesTheFirstAndTheOldLoopStops() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        val first = PttPress()
        async { s.pttDown(first, Msg.PTT_ACTIVE) { true } }
        runCurrent()
        now += 500; advanceTimeBy(500); runCurrent()   // one ALIVE for the first press
        val second = PttPress()
        async { s.pttDown(second, Msg.PTT_ACTIVE) { true } }
        runCurrent()
        s.pttUp(first); runCurrent()   // releasing the old press must not cut the new one
        val held = t.radio.keys.size
        now += 1_000; advanceTimeBy(1_000); runCurrent()
        assertTrue("the new press keeps sending ALIVE: ${t.radio.keys.size}", t.radio.keys.size > held)
        s.pttUp(second); runCurrent()
    }

    @Test fun aRefusedOnDoesNotLatchAndALaterPressWorks() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        t.radio.keyAnswer = Status.Refused
        assertSame(KeyResult.Refused, s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true })
        now += 2_000; advanceTimeBy(2_000); runCurrent()
        assertEquals("no keepalive after a refusal", 1, t.radio.keys.size)
        t.radio.keyAnswer = null
        val press = PttPress()
        assertSame(KeyResult.Ok, s.pttDown(press, Msg.PTT_ACTIVE) { true })
        s.pttUp(press); runCurrent()
    }

    @Test fun anUnansweredOnSendsOffAtOnce() = runTest(UnconfinedTestDispatcher()) {
        val t = SilentKeyTransport(MockTransport(MockRadio().apply { remoteKeys = true; phonePtt = true }))
        val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        assertSame(KeyResult.Unknown, s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true })
        assertEquals("ON then OFF", 2, t.ptt.size)
        assertArrayEquals(byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_ON.toByte(), Msg.PTT_ACTIVE.toByte()), t.ptt[0])
        assertArrayEquals(byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_OFF.toByte()), t.ptt[1])
    }

    @Test fun aStaleFingerTokenBeforeOnSendsNothing() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        val down = async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { false } }   // the gesture is already gone
        runCurrent()
        assertTrue(t.radio.keys.isEmpty())
        assertTrue(down.await() is KeyResult.NotSent)
    }

    @Test fun twoRefusedKeepalivesLetGoAndShowWhy() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        val press = PttPress()
        async { s.pttDown(press, Msg.PTT_ACTIVE) { true } }
        runCurrent()
        t.radio.refuseKeys = true
        now += 500; advanceTimeBy(500); runCurrent()
        now += 500; advanceTimeBy(500); runCurrent()
        assertTrue("OFF after two refused ALIVEs", t.radio.keys.any { it.size == 2 && it[1] == Msg.PTT_OFF.toByte() })
        assertFalse(s.connection.value.ptt.active)
        assertNotNull(s.connection.value.pttMessage)
        t.radio.refuseKeys = false
    }

    @Test fun disconnectStopsTheKeepaliveAndSendsNothingMore() = runTest(UnconfinedTestDispatcher()) {
        val t = pttTransport(); val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true } }
        runCurrent()
        now += 500; advanceTimeBy(500); runCurrent()
        val held = t.radio.keys.size
        s.disconnect()
        now += 2_000; advanceTimeBy(2_000); runCurrent()
        assertEquals("no ALIVE or OFF after the session is gone", held, t.radio.keys.size)
    }

    @Test fun aWriteDisablesTheButtonWithAReason() = runTest(UnconfinedTestDispatcher()) {
        val mock = pttTransport(); val gate = Gate(mock, Msg.WRITE); val s = mirrorSession(gate); s.connect(dev)
        now = 1_000
        val record = s.readSettingsRecord(SettingsRecords.WHAT_SETTINGS)
        gate.armed = true
        val job = async { s.writeSettingsRecord(SettingsRecords.WHAT_SETTINGS, record, "settings") }
        runCurrent()
        assertEquals("The radio is busy writing. Try again.", s.connection.value.ptt.disabledReason)
        gate.release.complete(Unit)
        job.await()
        assertNull(s.connection.value.ptt.disabledReason)
    }

    @Test fun aSlowRadioStillGetsItsAliveInTime() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport(MockRadio().apply { remoteKeys = true; phonePtt = true })
        val t = DelayedKeyTransport(mock, 600)
        val s = mirrorSession(t); s.connect(dev)
        now = 1_000
        async { s.pttDown(PttPress(), Msg.PTT_ACTIVE) { true } }
        runCurrent()
        now += 600; advanceTimeBy(600); runCurrent()   // the ON lands, the keepalive starts
        now += 1_100; advanceTimeBy(1_100); runCurrent() // the 500 ms delay plus the ALIVE's own 600 ms
        val ptt = mock.radio.keys
        assertTrue("ON then ALIVE: ${ptt.size}", ptt.size >= 2)
        assertArrayEquals(byteArrayOf(Msg.KEY_PTT.toByte(), Msg.PTT_ALIVE.toByte()), ptt[1])
    }

    private fun keypadTransport() = MockTransport(MockRadio().apply { remoteKeys = true })

    private fun pttTransport() = MockTransport(MockRadio().apply { remoteKeys = true; phonePtt = true })

    /** Records the KEY payloads and answers none of them, so a hold times out. */
    private class SilentKeyTransport(private val mock: MockTransport) : RadioTransport by mock {
        val ptt = ArrayList<ByteArray>()
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (f != null && f.type == Msg.KEY) { ptt += f.payload; return }
            mock.write(bytes)
        }
    }

    /** Delays every KEY answer, so a hold's keepalive queues behind an ON still in flight. */
    private class DelayedKeyTransport(private val mock: MockTransport, val delayMs: Long) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (f != null && f.type == Msg.KEY) {
                delay(delayMs)
                mock.write(bytes)
            } else mock.write(bytes)
        }
    }

    @Test fun keypadSecondTapWritesOnce() = runTest(UnconfinedTestDispatcher()) {
        val mock = keypadTransport()
        val gate = Gate(mock, Msg.KEY)
        val s = mirrorSession(gate)
        s.connect(dev)
        s.refreshScreen()
        gate.armed = true
        val first = async { s.knob(-1, s.mirror.value) }
        val second = async { s.key(5, Press.Short, s.mirror.value) }
        assertEquals(1, gate.held)
        gate.release.complete(Unit)
        assertSame(KeyResult.Ok, first.await())
        assertSame(KeyResult.Ok, second.await())
        assertEquals(1, mock.radio.keyWrites)
        assertArrayEquals(byteArrayOf(0x81.toByte(), -1), mock.radio.keys.single())
    }

    @Test fun keypadLongBusyUntilVirtualClock() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport()
        val s = mirrorSession(t)
        s.connect(dev)
        s.refreshScreen()
        assertSame(KeyResult.Ok, s.key(6, Press.Long, s.mirror.value))
        assertEquals(1, t.radio.keyWrites)
        assertArrayEquals(byteArrayOf(6, 3), t.radio.keys.single())
        t.radio.nowMs = 749
        assertSame(KeyResult.Busy, s.knob(1, s.mirror.value))
        t.radio.nowMs = 750
        assertSame(KeyResult.Ok, s.key(6, Press.Short, s.mirror.value))
        assertEquals(3, t.radio.keyWrites)
    }

    @Test fun keypadForcedAnswerIsNotFirmware() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport()
        val s = mirrorSession(t)
        s.connect(dev)
        s.refreshScreen()
        t.radio.keyAnswer = Status.Invalid
        t.radio.keyAnswerText = "Mock test text".toByteArray(Charsets.US_ASCII)
        assertEquals("Mock test text", (s.key(6, Press.Short, s.mirror.value) as KeyResult.Invalid).message)
        assertSame(KeyResult.Ok, s.key(6, Press.Short, s.mirror.value))
    }

    @Test fun refreshReadsOnceAndRejectsWhenRemoteKeysWasTurnedOff() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport()
        val s = mirrorSession(t)
        s.connect(dev)
        assertEquals(true, s.connection.value.info?.remoteKeys)
        val infoCount = t.radio.requests.count { it == Msg.INFO }
        t.radio.remoteKeys = false
        s.refreshScreen()
        assertEquals(infoCount + 1, t.radio.requests.count { it == Msg.INFO })
        assertEquals(false, s.connection.value.info?.remoteKeys)
        assertTrue(s.key(6, Press.Short, s.mirror.value) is KeyResult.NotSent)
        assertTrue(s.knob(-1, s.mirror.value) is KeyResult.NotSent)
        assertEquals(0, t.radio.keyWrites)
    }

    @Test fun queuedKeyUsesRemoteKeysFlagFromInFlightRefresh() = runTest(UnconfinedTestDispatcher()) {
        val t = keypadTransport()
        val gate = Gate(t, Msg.INFO)
        val s = mirrorSession(gate)
        s.connect(dev)
        s.refreshScreen()
        assertEquals(true, s.connection.value.info?.remoteKeys)

        t.radio.remoteKeys = false
        gate.armed = true
        val refresh = async { s.refreshScreen() }
        assertEquals(1, gate.held)
        val key = async { s.key(6, Press.Short, s.mirror.value) }
        gate.release.complete(Unit)
        assertEquals("Remote keys is off on the radio.", key.await().message)
        refresh.await()
        assertEquals(false, s.connection.value.info?.remoteKeys)
        assertEquals(0, t.radio.keyWrites)
    }

    @Test fun refreshThatReplacesTheTappedSnapshotRefusesQueuedKeyAndKnob() = runTest(UnconfinedTestDispatcher()) {
        val transport = keypadTransport()
        val gate = Gate(transport, Msg.INFO)
        val s = mirrorSession(gate)
        s.connect(dev)
        s.refreshScreen()
        val tapped = checkNotNull(s.mirror.value)
        gate.armed = true
        val refresh = async { s.refreshScreen() }
        assertEquals(1, gate.held)
        val key = async { s.key(8, Press.Short, tapped) }
        gate.release.complete(Unit)
        refresh.await()

        assertNotSame(tapped, s.mirror.value)
        assertTrue(key.await() is KeyResult.NotSent)
        assertTrue(s.knob(1, tapped) is KeyResult.NotSent)
        assertEquals(0, transport.radio.keyWrites)
        assertSame(KeyResult.Ok, s.key(8, Press.Short, s.mirror.value))
    }

    @Test fun anotherRefreshTickDoesNotCancelSlowInfoRead() = runTest(UnconfinedTestDispatcher()) {
        val transport = keypadTransport()
        val gate = Gate(transport, Msg.INFO)
        val s = mirrorSession(gate)
        s.connect(dev)
        s.enterLiveView()
        gate.armed = true
        s.launchRefreshScreen()
        runCurrent()
        assertEquals(1, gate.held)
        repeat(3) { s.launchRefreshScreen(); runCurrent() }
        assertEquals(1, gate.held)
        assertNull(s.mirror.value)

        gate.release.complete(Unit)
        runCurrent()
        val first = checkNotNull(s.mirror.value)
        s.launchRefreshScreen()
        runCurrent()
        assertEquals(2, gate.held)
        assertNotSame(first, s.mirror.value)
    }

    @Test fun keyMapsWireBusyAndBadArgAndEmptyInvalid() = runTest(UnconfinedTestDispatcher()) {
        val transport = keypadTransport()
        val s = mirrorSession(transport)
        s.connect(dev)
        s.refreshScreen()
        val tapped = checkNotNull(s.mirror.value)
        for ((status, expected) in listOf(Status.Busy to KeyResult.Busy,
            Status.BadArg to KeyResult.BadArg, Status.Invalid to KeyResult.BadArg)) {
            transport.radio.keyAnswer = status
            assertSame(expected, s.key(6, Press.Short, tapped))
        }
        for (steps in listOf(0, -21, 21)) {
            assertEquals("That is not a knob step.", s.knob(steps, tapped).message)
            assertTrue(s.knob(steps, tapped) is KeyResult.NotSent)
        }
        assertEquals(3, transport.radio.keyWrites)
    }

    @Test fun sessionCounterHasOneIncrementSite() = runTest(UnconfinedTestDispatcher()) {
        val src = repoFile("companion/app/src/main/java/dev/lodestone/companion/session/RadioSession.kt").readText()
        assertEquals(1, Regex("""\bsession\s*\+=\s*1\b|\+\+\s*session\b|\bsession\s*\+\+""").findAll(src).count())
        val reset = src.substringAfter("private fun resetConnection").substringBefore("private fun revokeDesktopWaiter")
        assertTrue(reset.contains("session += 1"))
        val t = MockTransport(); val s = mirrorSession(t)
        val start = s.session
        s.connect(dev)
        assertEquals(start + 1, s.session)
        s.disconnect()
        assertEquals(start + 2, s.session)
    }

    @Test fun moreFlagContinuationsJoined() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = mirrorSession(t); s.connect(dev)
        t.radio.screenPages = listOf("a\nb\n", "c\nd\n", "e\n")
        s.refreshScreen()
        assertEquals(listOf("a", "b", "c", "d", "e"), s.mirror.value!!.lines)
        assertFalse(s.mirror.value!!.partial)
        assertEquals(2, t.radio.requests.count { it == Msg.MORE })
    }

    /** Sweep item 10: a radio with no screen pages answers one final page, not an exception. */
    @Test fun anEmptyPageListReadsOneFinalPage() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = mirrorSession(t); s.connect(dev)
        t.radio.screenPages = emptyList()
        s.refreshScreen()
        assertEquals("screen home", s.mirror.value!!.lines.first())
        assertFalse(s.mirror.value!!.partial)
        assertEquals(0, t.radio.requests.count { it == Msg.MORE })
    }

    @Test fun moreCapMarksPartial() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = mirrorSession(t); s.connect(dev)
        t.radio.screenPages = (1..12).map { "line $it\n" }
        s.refreshScreen()
        assertTrue(s.mirror.value!!.partial)
        assertEquals(9, s.mirror.value!!.lines.size)
        assertEquals(8, t.radio.requests.count { it == Msg.MORE })
    }

    @Test fun kissModeSendsFramesAndShowsWhatTheRadioHeard() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio(mode = LinkMode.Kiss); val t = MockTransport(radio); val s = session(t)
        s.connect(dev, LinkMode.Kiss)
        assertEquals(Stage.Ready, s.connection.value.stage); assertTrue(s.kiss.value.active); assertNull(s.radio.value)
        s.kissSendUi("N0CALL-7", "APLDST", listOf("WIDE1-1"), ">hi")
        assertEquals(1, radio.kissTxFrames); assertEquals(1, s.kiss.value.txFrames)
        assertEquals(">hi", Ax25Frame.parse(radio.kissSent.single())!!.info)
        s.kissSetParams(250, 40, 80)
        assertEquals(250, radio.kissTxDelayMs); assertEquals(40, radio.kissP); assertEquals(80, radio.kissSlotMs)
        t.push(listOf(radio.kissHeard(Ax25Frame.encodeUi("W3ABC-9", "APRS", listOf("WIDE2-1"), "!4012.60N/07522.20W>"))))
        val k = s.kiss.value
        assertEquals(1, k.rxFrames); assertEquals("W3ABC-9>APRS,WIDE2-1", k.heard.first().header); assertFalse(k.heard.first().outgoing)
    }

    @Test fun digipeaterCompareAndSetReadsBackAndRejectsStaleEdit() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(MockRadio(digiCap = true))
        val s = session(t)
        s.connect(dev)
        val generation = s.session
        val original = s.readDigi(generation)
        val desired = DigiRecord.desired(DigipeatMode.Full, true, 2, 2, true)
        val updated = s.applyDigi(generation, original.bits, desired)
        assertEquals(DigipeatMode.Full, updated.mode)
        assertEquals(2, updated.wait)
        assertTrue(updated.viscous)
        assertFalse(updated.armed)
        assertTrue(runCatching { s.applyDigi(generation, original.bits, 0) }.isFailure)
        assertEquals(desired, s.readDigi(generation).bits)
        s.disconnect()
        s.connect(dev)
        val before = t.writes
        assertTrue(runCatching { s.applyDigi(generation, desired, 0) }.isFailure)
        assertEquals(before, t.writes)
    }

    @Test fun queuedDigipeaterEditDoesNotWriteAfterSwitchingModes() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport(MockRadio(digiCap = true))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdWrite = false
        var laterWrites = 0
        val transport = object : RadioTransport by mock {
            override suspend fun write(bytes: ByteArray) {
                if (!holdWrite) {
                    mock.write(bytes)
                } else if (entered.complete(Unit)) {
                    release.await()
                } else {
                    laterWrites++
                }
            }
        }
        val s = RadioSession(transport, backgroundScope)
        s.connect(dev)
        val generation = s.session
        holdWrite = true
        val current = async { runCatching { s.refreshState() } }
        try {
            entered.await()
            val edit = async { runCatching { s.applyDigi(generation, 0, 1) } }
            assertFalse(edit.isCompleted)
            s.connect(dev, LinkMode.Cat)
            release.complete(Unit)
            assertTrue(current.await().isFailure)
            assertTrue(edit.await().isFailure)
            assertEquals(0, laterWrites)
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun digipeaterRejectsDemoOldFirmwareAndUnauthorisedLinkWithoutWriting() = runTest(UnconfinedTestDispatcher()) {
        for (radio in listOf(MockRadio(), MockRadio(digiCap = true, pin = "1234"))) {
            val t = MockTransport(radio)
            val s = session(t)
            s.connect(dev)
            val before = t.writes
            assertTrue(runCatching { s.applyDigi(s.session, 0, 1) }.isFailure)
            assertEquals(before, t.writes)
        }
        val t = MockTransport(MockRadio(digiCap = true))
        val s = session(t)
        s.demo = true
        s.connect(dev)
        val before = t.writes
        assertTrue(runCatching { s.readDigi(s.session) }.isFailure)
        assertEquals(before, t.writes)
    }

    @Test fun disconnectClearsEverything() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        s.disconnect()
        assertEquals(Stage.Idle, s.connection.value.stage); assertNull(s.radio.value); assertTrue(s.messages.value.isEmpty()); assertTrue(s.channels.value.isEmpty())
    }

    @Test fun rad950CalibrationAndTelemetryRoundTrip() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.rad950Attempts.add(Rad950Attempt(1700000010L, 1700000009L, 0, 2, -240, -10, 1, 1, 1, 1, 0))
        radio.rad950TotalAttempts = 1L
        val s = session(MockTransport(radio)); s.connect(dev)

        val initial = s.getRad950Cal()
        assertFalse(initial.calibrated); assertEquals(0, initial.offsetMs)

        val updated = s.setRad950Cal(240)
        assertTrue(updated.calibrated); assertEquals(240, updated.offsetMs)

        val page = s.readRad950Telemetry()
        assertEquals(1, page.entries.size); assertEquals(-240, page.entries.first().decodeDtMs)

        val cleared = s.clearRad950Telemetry()
        assertEquals(0, cleared.ringLen)
    }

    /** Cancels [call] while the radio is silent. The page's buttons must work again. */
    private fun rad950CancelledCallFreesTheButtons(call: suspend RadioSession.() -> String?) = runTest(UnconfinedTestDispatcher()) {
        val g = Gate(MockTransport(), Msg.RAD950_CAL, swallow = true); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        val job = async { s.call() }
        assertTrue("the call waits for the radio", s.rad950.value.busy)
        job.cancelAndJoin()
        assertFalse(s.rad950.value.busy)
    }

    @Test fun aCancelledRad950RefreshFreesTheButtons() = rad950CancelledCallFreesTheButtons { refreshRad950() }

    @Test fun aCancelledRad950OffsetFreesTheButtons() = rad950CancelledCallFreesTheButtons { applyRad950Offset(100) }

    @Test fun aCancelledRad950ClearFreesTheButtons() = rad950CancelledCallFreesTheButtons { resetRad950Telemetry() }

    /** The radio takes the first write and then says nothing more, so the refresh after a save waits. */
    private class SilentAfterWrite(private val mock: MockTransport) : RadioTransport by mock {
        var silent = false
        override suspend fun write(bytes: ByteArray) {
            if (silent) return
            val type = FrameAssembler().feed(bytes).firstOrNull()?.type
            mock.write(bytes)
            if (type == Msg.WRITE || type == Msg.WRITE_MANY) silent = true
        }
    }

    /** Cancels [save] while it re-reads the list. The caller must stop there, not go on as if it had finished. */
    private fun cancelledSaveStops(save: suspend RadioSession.() -> String?) = runTest(UnconfinedTestDispatcher()) {
        val t = SilentAfterWrite(MockTransport()); val s = mirrorSession(t); s.connect(dev)
        var wentOn = false
        val job = async { s.save(); wentOn = true }
        assertTrue("the write reached the radio", t.silent); assertFalse(wentOn)
        job.cancelAndJoin()
        assertFalse(wentOn)
    }

    @Test fun aCancelledQuickMessageSaveStops() = cancelledSaveStops { saveQuickMessage(0, "TEST") }

    @Test fun aCancelledContactSaveStops() = cancelledSaveStops { saveRadioContact("N0CALL", "Test") }

    @Test fun aCancelledContactDeleteStops() = cancelledSaveStops { deleteRadioContact(RadioContact(0, "N0CALL", "Test")) }

    @Test fun aCancelledAutoReplySaveStops() = cancelledSaveStops { saveAutoReply(AutoReply(true, 0, "", "TEST")) }

    @Test fun aCancelledSatelliteSyncSendsTheRadioNothingMore() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport(); val g = Gate(mock, Msg.READ_MANY, swallow = true); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        val before = mock.radio.requests.size
        val job = async { s.syncSatellites(emptyList(), SatWire.Info(null, 0, 0)) }
        assertEquals("the sync waits for the radio's satellite data", 1, g.held)
        job.cancelAndJoin()
        assertEquals(emptyList<Int>(), mock.radio.requests.drop(before))
    }

    /** Cancels [write] while the radio has not answered BEGIN. END must still go out, or the radio stays in its write screens. */
    private fun cancelledWriteEndsTheSession(write: suspend RadioSession.() -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport(); val g = Gate(mock, Msg.BEGIN, swallow = true); val s = mirrorSession(g); s.connect(dev)
        g.armed = true
        var wentOn = false
        val job = async { s.write(); wentOn = true }
        assertEquals("the write waits for the answer to BEGIN", 1, g.held)
        val before = mock.radio.requests.size
        job.cancelAndJoin()
        assertFalse(wentOn)
        assertEquals(1, mock.radio.requests.drop(before).count { it == Msg.END })
    }

    @Test fun aCancelledSatelliteSyncEndsTheSession() = cancelledWriteEndsTheSession { syncSatellites(emptyList(), SatWire.Info(0, 0, 0)) }

    @Test fun aCancelledAirbandWriteEndsTheSession() = cancelledWriteEndsTheSession {
        writeAirbandChannels(listOf(ByteArray(ChannelRecord.LEN)), BooleanArray(ChannelRecord.MAX_CHANNELS))
    }

    @Test fun aCancelledSnapshotRestoreEndsTheSession() = cancelledWriteEndsTheSession { restoreSettingsSnapshot(readSettingsSnapshot()!!) }

    @Test fun testReadLogPagesUntilEmpty() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.logScript.add(logPage(30, logRec(20), logRec(10)))
        radio.logScript.add(logPage(30))
        val s = session(MockTransport(radio))
        s.connect(dev)
        val mark = radio.requests.size
        val rows = s.readLog()
        assertEquals(listOf(20L, 10L), rows.map { it.seq })
        assertTrue(radio.requests.drop(mark).all { it == Msg.LOG_READ })
        assertEquals(0xFFFF_FFFFL, radio.logSeen.first().first)
        assertTrue(radio.logSeen.all { it.second in 1..8 })
    }

    @Test fun testReadLogStopsAtCap() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        repeat(6) { i -> radio.logScript.add(logPage(100, logRec(80L - i))) }
        val s = session(MockTransport(radio))
        s.connect(dev)
        val rows = s.readLog(maxRequests = 2)
        assertEquals(2, rows.size)
        assertEquals(2, radio.logSeen.size)
        assertEquals(4, radio.logScript.size)

        radio.logScript.clear()
        radio.logSeen.clear()
        repeat(6) { page ->
            val start = 400L - page * 8
            radio.logScript.add(logPage(900, *(0 until 8).map { logRec(start - it) }.toTypedArray()))
        }
        val capped = s.readLog(maxRequests = 10)
        assertEquals(40, capped.size)
        assertEquals(5, radio.logSeen.size)
    }

    @Test fun testReadLogDerivesNextBeforeFromLastRecord() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.logScript.add(logPage(12, logRec(8), logRec(0)))
        radio.logScript.add(logPage(12))
        val s = session(MockTransport(radio))
        s.connect(dev)
        val rows = s.readLog()
        assertEquals(listOf(8L, 0L), rows.map { it.seq })
        assertEquals(0L, radio.logSeen[1].first)
    }

    @Test fun testReadLogRejectsNonProgressingPage() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.logScript.add(logPage(5, logRec(30)))
        radio.logScript.add(logPage(5, logRec(30)))
        val s = session(MockTransport(radio))
        s.connect(dev)
        val err = expectReadLogError(s)
        assertTrue(err.message!!.contains("did not move backward"))
    }

    @Test fun testReadLogRejectsTruncatedPage() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.logScript.add(Writer().u32(1).u16(1).u8(1).bytes(ByteArray(4)).toBytes())
        val s = session(MockTransport(radio))
        s.connect(dev)
        val err = expectReadLogError(s)
        assertTrue(err.message!!.contains("truncated"))
    }

    @Test fun testReadLogInKissModeSendsNothing() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio(mode = LinkMode.Kiss)
        val t = MockTransport(radio)
        val s = session(t)
        s.connect(dev, LinkMode.Kiss)
        val writes = t.writes
        val err = expectReadLogError(s)
        assertTrue(err.message!!.contains("Link mode"))
        assertTrue(radio.logSeen.isEmpty())
        assertTrue(radio.requests.none { it == Msg.LOG_READ })
        assertEquals(writes, t.writes)
    }

    @Test fun testReadLogNotAuthorisedShowsAppsFixedPinMessage() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.refuseLog = true
        val s = session(MockTransport(radio))
        s.connect(dev)
        val err = expectReadLogError(s)
        assertEquals("The radio wants its PIN first.", err.message)
    }

    /** An empty store still answers every index, so the walk ends at MAX_CHANNELS, and a channel at the very end is listed. */
    @Test fun refreshChannelsEndsAtMaxChannelsAndListsTheLastChannel() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.channelStore.clear() // the demo channels fill whole frames, and each full frame costs one ask more
        radio.channelStore[3_999] = Channel(3_999, 0, 444_000_000, "LAST")
        val t = RecordingTransport(MockTransport(radio))
        val s = session(t)
        s.connect(dev)
        val before = t.channelAsks.size // connect() already walked the store once

        s.refreshChannels()

        org.junit.Assert.assertTrue(
            "channel 3,999 is listed: ${s.channels.value.map { it.number }}",
            s.channels.value.any { it.number == 3_999 },
        )
        // The radio answers where it stopped, past any gap, so an empty page is no end: one walk asks
        // 4,000 / 64 = 62.5 -> 63 pages, never more.
        val asks = t.channelAsks.size - before
        org.junit.Assert.assertTrue("the walk ended in at most 63 asks: $asks", asks <= 63)
        org.junit.Assert.assertTrue("the walk actually asked: $asks", asks > 0)
    }

    /** The walk reads past the old 1,000 bound (the mock holds a channel there). */
    @Test fun refreshChannelsReadsPastIndex1000() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio()
        radio.channelStore[2_000] = Channel(2_000, 0, 147_000_000, "FAR IN")
        val t = RecordingTransport(MockTransport(radio))
        val s = session(t)
        s.connect(dev)

        s.refreshChannels()

        // The listing is the whole store, not a prefix: a channel past 1,000 is listed.
        org.junit.Assert.assertTrue(
            "channel 2,000 is listed: ${s.channels.value.map { it.number }}",
            s.channels.value.any { it.number == 2_000 },
        )
        org.junit.Assert.assertTrue(
            "the walk asked past index 1,000: ${t.channelAsks}",
            t.channelAsks.any { it > 1_000 },
        )
    }

    /** Records every `READ_MANY` of channels the app sent, and forwards to the mock. */
    private class RecordingTransport(private val mock: MockTransport) : RadioTransport by mock {
        val channelAsks = ArrayList<Int>()
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (f != null && f.type == Msg.READ_MANY && f.payload.isNotEmpty()
                && (f.payload[0].toInt() and 0xFF) == What.CHANNEL
            ) {
                val r = Reader(f.payload); r.u8(); channelAsks += r.u16(); r.u16()
            }
            mock.write(bytes)
        }
    }

    private suspend fun expectReadLogError(s: RadioSession): RadioSession.RadioError {
        try {
            s.readLog()
        } catch (e: RadioSession.RadioError) {
            return e
        }
        throw AssertionError("readLog returned")
    }

    private fun logRec(seq: Long): ByteArray =
        Writer().u32(seq).u32(1).u8(0).u8(0).u8(0).u32(14_652_000).u32(1).u16(0).u16(0).text("").text("").toBytes()

    private fun logPage(top: Long, vararg records: ByteArray): ByteArray {
        val w = Writer().u32(top).u16(records.size).u8(records.size)
        records.forEach { w.bytes(it) }
        return w.toBytes()
    }
}
