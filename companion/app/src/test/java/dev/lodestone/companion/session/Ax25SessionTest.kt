// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.Ax25Frame
import dev.lodestone.companion.protocol.Kiss
import dev.lodestone.companion.protocol.KissDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Connected-mode AX.25 over KISS against an in-process mock BBS.
 *
 * The transport is [KissWire], so the session talks to a loopback channel: what
 * the station sends becomes the BBS's input and vice versa. The BBS mirrors the
 * host `digimodes/uaprs` behaviour (SABM handshake, I frames acked with RR,
 * login, list, read, logout).
 */
/** Decode one KISS frame, then parse it as AX.25. */
private fun parseWire(kiss: ByteArray): Ax25Frame? =
    KissDecoder().feed(kiss).singleOrNull()?.data?.let { Ax25Frame.parse(it) }


class Ax25SessionTest {


    /** Builds AX.25 control and I frames without touching the protocol file. */
    private object Fixtures {
        /** Destination first, source second, C bit on the command, last-address bit on the final byte. */
        private fun address(name: String, cBit: Boolean = false, last: Boolean = false): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val parts = name.split('-')
            val call = parts[0].uppercase().padEnd(6, ' ')
            call.forEach { out.write(it.code shl 1) }
            val ssid = parts.getOrNull(1)?.toIntOrNull() ?: 0
            var byte = 0x60 or (ssid shl 1)
            if (cBit) byte = byte or 0x80
            if (last) byte = byte or 0x01
            out.write(byte)
            return out.toByteArray()
        }

        private fun addresses(source: String, destination: String): ByteArray =
            java.io.ByteArrayOutputStream().apply {
                write(address(destination, cBit = true)); write(address(source, last = true))
            }.toByteArray()

        /** SABM/UA/DISC carry no PID; the control byte is the whole payload. */
        fun control(source: String, destination: String, control: Int): ByteArray {
            val bytes = addresses(source, destination) + byteArrayOf(control.toByte())
            return Kiss.encode(0, bytes)
        }

        /**
         * An I frame: N(R) in bits 5-7, N(S) in bits 1-3, P/F clear, then PID 0xF0,
         * then the text. `i-3-5` is therefore `(5 shl 5) | (3 shl 1)` = 0xA6.
         */
        fun info(source: String, destination: String, ns: Int, nr: Int, text: String): ByteArray {
            val c = ((nr shl 5) or (ns shl 1)) and 0xFF
            val bytes = addresses(source, destination) +
                byteArrayOf(c.toByte(), 0xF0.toByte()) +
                text.toByteArray(Charsets.ISO_8859_1)
            return Kiss.encode(0, bytes)
        }

        /** An RR acknowledgement for received sequence number [nr]; P/F clear by default. */
        fun rr(source: String, destination: String, nr: Int, finalBit: Boolean = false): ByteArray =
            control(source, destination,
                    ((nr shl 5) or (if (finalBit) 0x11 else 0x01)))

        /** The host's RR(N(R)=4) is 0x81 (P/F clear). */
        fun rrControl(nr: Int): Int = ((nr shl 5) or 0x01) and 0xFF

        /** The control bytes the host uses for the handshake. */
        fun sabm() = control("N0CALL", "BBS-1", 0x2F)
        fun ua(destination: String) = control("BBS-1", destination, 0x63)

        /** A UA answering a polled SABM echoes F: 0x63 | 0x10 = 0x73. */
        fun uaFinal(destination: String) = control("BBS-1", destination, 0x73)
        fun disc(destination: String) = control("BBS-1", destination, 0x43)

        /** i-3-5: N(S)=3, N(R)=5, which the host encodes as 0xA6. */
        fun iFrameControl(ns: Int, nr: Int) = ((nr shl 5) or (ns shl 1)) and 0xFF

        /** The raw AX.25 bytes of a KISS frame, for address-bit assertions. */
        fun wireBytes(kiss: ByteArray): ByteArray =
            KissDecoder().feed(kiss).singleOrNull()?.data ?: error("not a decodable KISS frame")

        /** The control byte at the end of a KISS data frame we built. */
        fun controlByte(kiss: ByteArray): Int {
            val decoded = KissDecoder().feed(kiss).singleOrNull()
                ?: error("not a decodable KISS frame")
            return decoded.data.last().toInt() and 0xFF
        }
    }

    private class Wire : dev.lodestone.companion.session.KissWire {
        override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        override fun send(kissBytes: ByteArray) { outgoing.trySend(kissBytes) }
        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
    }

    /**
     * A wire that holds the connect SABM's UA until [release] is called, so a test
     * can publish Connected while connect() is still inside its first delay.
     */
    private class GatedWire : dev.lodestone.companion.session.KissWire {
        override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
        val sent = ArrayList<ByteArray>()
        private var held: ByteArray? = null
        override fun send(kissBytes: ByteArray) {
            synchronized(sent) { sent.add(kissBytes.copyOf()) }
            outgoing.trySend(kissBytes)
            val frame = parseWire(kissBytes) ?: return
            if (frame.control == 0x2F) held = Fixtures.ua(frame.source)
        }

        /** Deliver the held UA, as a peer replying a moment later would. */
        fun release() {
            held?.let { incoming.trySend(it) }
            held = null
        }
    }

    /** A minimal connected-mode BBS, one station at a time. */
    private inner class MockBbs(private val wire: Wire, private val remoteCall: String) {
        /** The SABM this BBS answered, kept for endpoint assertions. */
        var lastSabm: Ax25Frame? = null
            private set
        private var peer: String? = null
        private var vsAcked = 0
        private var nrIn = 0
        private val messages = listOf("Hello from the test BBS", "Second message body")

        fun start(scope: CoroutineScope): MockBbs {
            scope.launch {
                for (kiss in wire.outgoing) {
                    val frame = parseWire(kiss) ?: continue
                    // Bit 0 clear is an I frame; bit 4 is P/F and does not change
                    // which control it is, so mask only that bit. Masking bit 0 too
                    // would turn a polled SABM (0x3F) into an I frame.
                    when (frame.control and 0x01) {
                        0 -> info(frame) // I frame
                        else -> when (frame.control and 0xEF) {
                            0x2F -> { lastSabm = frame; connect(frame.source, frame.control and 0x10 != 0) }
                            0x43 -> disconnect()
                            else -> Unit
                        }
                    }
                }
            }
            return this
        }

        private fun connect(source: String, finalBit: Boolean = false) {
            peer = source
            vsAcked = 0; nrIn = 0; sentCount = 0
            // A UA that answered an earlier SABM must not be mistaken for the
            // reply to this one, so anything already queued is dropped first.
            while (wire.incoming.tryReceive().isSuccess) Unit
            wire.incoming.trySend(if (finalBit) Fixtures.uaFinal(source) else Fixtures.ua(source))
            wire.incoming.trySend(Fixtures.info("BBS-1", source, nextNs(), 0, "\rCallsign: "))
        }

        private fun disconnect() {
            wire.incoming.trySend(Fixtures.info("BBS-1", peer!!, nextNs(), nrIn, "Logged out"))
            wire.incoming.trySend(Fixtures.control("BBS-1", peer!!, 0x43))
            peer = null
        }

        private fun info(frame: Ax25Frame) {
            // I frames have bit 0 clear; N(S) is bits 1-3, N(R) is bits 5-7.
            val control = frame.control
            if (control and 0x01 != 0) return
            val piggybackNr = (control shr 5) and 0x07
            if (piggybackNr != vsAcked) acknowledge(piggybackNr)
            val ns = (control shr 1) and 0x07
            val delta = (ns - nrIn) and 0x07
            if (delta != 0) return
            val raw = frame.info
            val payload = if (raw.startsWith("\u00f0")) raw.drop(1) else raw
            val text = payload.trim('\r', '\n')
            nrIn = (ns + 1) and 0x07
            wire.incoming.trySend(Fixtures.rr("BBS-1", peer!!, nrIn))
            if (text == "L") {
                messages.forEachIndexed { i, body ->
                    wire.incoming.trySend(Fixtures.info("BBS-1", peer!!, nextNs(), nrIn, "$i: $body"))
                }
            }
            prompt()
        }

        /** Advance V(A) over acknowledged sequences. */
        private fun acknowledge(nr: Int) {
            while (vsAcked != nr) {
                vsAcked = (vsAcked + 1) and 0x07
            }
        }

        /** N(S) of the next I frame: one counter advanced once per frame. */
        private fun nextNs(): Int {
            val ns = sentCount and 0x07
            sentCount = (sentCount + 1) and 0x07
            return ns
        }

        private var sentCount = 0

        private fun prompt() {
            wire.incoming.trySend(Fixtures.info("BBS-1", peer!!, nextNs(), nrIn, "> "))
        }

    }

    /** True when the control byte is an I frame (bit 0 clear, P/F in bit 4). */
    private fun isInfo(control: Int): Boolean = control and 0x01 == 0

    /** Pull outgoing KISS frames until one matches [predicate]. */
    private suspend fun awaitOutgoing(
        wire: Wire,
        predicate: (ByteArray) -> Boolean,
    ): ByteArray {
        while (true) {
            val kiss = wire.outgoing.receive()
            if (predicate(kiss)) return kiss
        }
    }

    /**
     * Records every frame the session sends and hands the same bytes to a peer
     * loop, so a test has one place to read them.
     */
    private class RecorderWire : dev.lodestone.companion.session.KissWire {
        override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        val peerSees = Channel<ByteArray>(Channel.UNLIMITED)
        val sent = ArrayList<ByteArray>()
        override fun send(kissBytes: ByteArray) {
            synchronized(sent) { sent.add(kissBytes.copyOf()) }
            peerSees.trySend(kissBytes.copyOf())
        }

        /**
         * Answer every SABM with a UA from [peerCall]; F echoes P so a reset
         * SABM (0x3F) is answered with 0x73.
         */
        fun autoAnswer(scope: CoroutineScope, peerCall: String) {
            scope.launch {
                for (kiss in peerSees) {
                    val frame = parseWire(kiss) ?: continue
                    if (frame.control and 0xEF == 0x2F) {  // SABM, with or without P
                        incoming.trySend(
                            Fixtures.control(peerCall, frame.source,
                                             0x63 or (frame.control and 0x10)),
                        )
                    }
                }
            }
        }

        /** A recorder whose peer answers only a polled SABM (0x3F) with F=1. */
        fun answerPolled(scope: CoroutineScope, peerCall: String) {
            scope.launch {
                for (kiss in peerSees) {
                    val frame = parseWire(kiss) ?: continue
                    if (frame.control == 0x3F) {
                        incoming.trySend(Fixtures.control(peerCall, frame.source, 0x73))
                    }
                }
            }
        }
    }

    /** Frames recorded so far whose decoded control matches [predicate]. */
    private fun recorded(wire: RecorderWire, predicate: (Int) -> Boolean): List<Ax25Frame> =
        synchronized(wire.sent) {
            wire.sent.mapNotNull { kiss -> parseWire(kiss)?.takeIf { predicate(it.control) } }
        }

    /** Wait until at least one matching recorded frame exists, or fail. */
    private suspend fun awaitRecorded(
        wire: RecorderWire,
        predicate: (Int) -> Boolean,
        label: String,
    ): Ax25Frame = withTimeoutOrNull(2_000) {
        while (true) {
            recorded(wire, predicate).firstOrNull()?.let { return@withTimeoutOrNull it }
            delay(10)
        }
        null
    } ?: error("$label never appeared; controls seen were " +
        "${recorded(wire) { true }.map { Integer.toHexString(it.control) }}")

    /** True when the KISS frame is an I frame (bit 0 clear). */
    private fun isInfoFrame(kiss: ByteArray): Boolean =
        (parseWire(kiss)?.control?.let { isInfoFrameControl(it) }) == true

    /** The text of an inbound or outbound I frame: strip the PID and terminator. */
    private fun payloadOf(frame: Ax25Frame): String {
        val body = if (frame.info.startsWith("\u00f0")) frame.info.drop(1) else frame.info
        return body.trimEnd('\r', '\n')
    }

    /** True for an I-frame control byte. */
    private fun isInfoFrameControl(control: Int): Boolean = control and 0x01 == 0



    @Test
    fun connect_login_list_and_logout() = runTest {
        val wire = Wire()
        val scope = backgroundScope
        val bbs = MockBbs(wire, "BBS-1")

        val session = Ax25Session(wire, this, "N0TEST", "BBS-1", clock = { testScheduler.currentTime })
        bbs.start(scope)
        val connected = session.connect(timeoutMs = 3_000)

        // The handshake is addressed to the configured station and from us.
        val sabm = bbs.lastSabm
        assertEquals("BBS-1", sabm?.destination)
        assertEquals("N0TEST", sabm?.source)
        check(connected) {
            "connect failed; state=${session.state.value}; " +
                "wire.incoming.isEmpty=${wire.incoming.isEmpty}; " +
                "outstanding=${wire.outgoing.tryReceive().getOrNull()?.size ?: -1}"
        }
        assertEquals(Ax25State.Connected, session.state.value)

        val seen = StringBuilder()
        val reader = launch { session.incoming.collect { seen.append(it).append('\n') } }

        assertTrue("first line must be accepted", session.send("HI"))
        awaitText(seen, "> ")
        assertTrue("list request must be accepted after the ack", session.send("L"))
        awaitText(seen, "0: Hello from the test BBS")
        session.disconnect()
        awaitState(session, Ax25State.Disconnected)

        assertTrue(seen.toString().contains("0: Hello from the test BBS"))
        assertFalse(session.isReceiving)
        reader.cancel()
        scope.cancel()
    }

    @Test
    fun host_sequence_vectors_hold() {
        // Vector 1: the first outbound I frame after UA is N(S)=0, N(R)=0 -> 0x00.
        assertEquals(0x00, Ax25Session.iFrameControl(0, 0))
        // Vector 2: RR(1) acknowledges N(S)=0 (N(R) is the next expected).
        assertEquals(0x21, Ax25Session.RR(1))
        // Vector 3: wraparound, N(S)=7 with N(R)=0 -> 0x0E.
        assertEquals(0x0E, Ax25Session.iFrameControl(7, 0))
        // The RR we send after accepting N(S)=0 carries V(R)=1 -> 0x21.
        assertEquals(0x21, Ax25Session.RR(1))
        // conn.rs also has the F=1 variant.
        assertEquals(0x31, Ax25Session.rrFinal(1))
    }

    @Test
    fun handshake_bytes_and_the_i_frame_control_match_the_host() {
        // The host encodes SABM, UA and DISC as these exact control bytes.
        assertEquals(0x2F, Fixtures.controlByte(Fixtures.sabm()))
        assertEquals(0x63, Fixtures.controlByte(Fixtures.ua("N0CALL")))
        assertEquals(0x43, Fixtures.controlByte(Fixtures.disc("N0CALL")))

        // conn.rs Self::I(ns, nr) = (nr << 5) | (ns << 1); i-3-5 is 0xA6.
        assertEquals(0xA6, Ax25Session.iFrameControl(3, 5))
        val decoded = KissDecoder()
                .feed(Fixtures.info("BBS-1", "N0TEST", 3, 5, "x"))
                .singleOrNull()
                ?: error("frame did not decode")
            val frame = Ax25Frame.parse(decoded.data) ?: error("frame did not parse")
        assertEquals(0xA6, frame.control)
        // RR(4): 0x81 with P/F clear, 0x91 with P/F set.
        assertEquals(0x81, Ax25Session.RR(4))
        assertEquals(0x91, Ax25Session.rrFinal(4))
    }

    @Test
    fun a_lost_i_frame_is_resent_with_the_same_payload() = runTest {
        val wire = Wire()
        // Answers SABM with UA, then never acks: every I frame is lost.
        val scope = backgroundScope
        scope.launch {
            for (kiss in wire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    wire.incoming.trySend(Fixtures.ua(frame.source))
                    return@launch
                }
            }
        }
        val session = Ax25Session(wire, scope, "N0TEST", "BBS-1", clock = { testScheduler.currentTime })
        assertTrue(session.connect(timeoutMs = 2_000))

        assertTrue(session.send("hello"))
        val firstKiss = awaitOutgoing(wire) { kiss ->
            parseWire(kiss)?.let { isInfo(it.control) } == true
        }
        val firstI = parseWire(firstKiss) ?: error("first I frame did not parse")
        advance(1_600) // past T1, far short of three retries

        val resent = awaitOutgoing(wire) { kiss ->
            parseWire(kiss)?.let { other ->
                isInfo(other.control) && other.info.contentEquals(firstI.info)
            } == true
        }
        val resentFrame = parseWire(resent) ?: error("retried frame did not parse")
        assertEquals(firstI.info, resentFrame.info)
        session.disconnect()
    }

    @Test
    fun a_reconnect_after_an_unacked_line_starts_clean() = runTest {
        val wire = Wire()
        val scope = backgroundScope
        // A BBS that answers SABM with UA and never acks: HI stays unacknowledged.
        scope.launch {
            var peer: String? = null
            for (kiss in wire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                when (frame.control) {
                    0x2F -> {
                        peer = frame.source
                        wire.incoming.trySend(Fixtures.ua(peer))
                    }
                }
            }
        }
        val session = Ax25Session(wire, scope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        assertTrue("first connect must succeed", session.connect(timeoutMs = 2_000))
        assertTrue(session.send("HI"))
        advance(6_000) // past three T1 retries
        session.disconnect()

        // Drain whatever the dead link left on the wire before the second try.
        while (wire.outgoing.tryReceive().isSuccess) Unit

        assertTrue("second connect must succeed", session.connect(timeoutMs = 2_000))
        // A reconnect retires the old reader and clears retry state, so no stale
        // I frame may appear on the wire again.
        val sent = mutableListOf<ByteArray>()
        val watcher = launch {
            while (true) sent.add(wire.outgoing.receive())
        }
        advance(2_000)
        watcher.cancel()
        assertTrue(
            "no stale I frame may be resent after reconnect",
            sent.none { kiss -> parseWire(kiss)?.let { isInfo(it.control) } == true },
        )
        session.disconnect()
    }

    @Test
    fun only_our_endpoint_is_answered() = runTest {
        // A UA addressed to someone else must not open our session.
        val strangerWire = Wire()
        val stranger = backgroundScope.launch {
            for (kiss in strangerWire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    strangerWire.incoming.trySend(
                        Fixtures.control("BBS-1", "W0XYZ", 0x63)
                    )
                    return@launch
                }
            }
        }
        val strangerSession = Ax25Session(strangerWire, backgroundScope, "N0TEST", "BBS-1",
                                           clock = { testScheduler.currentTime })
        assertFalse("a UA for another station must not connect us",
                    strangerSession.connect(timeoutMs = 900))
        stranger.cancel()

        // A UA from a different SSID of the right callsign is also rejected.
        val ssidWire = Wire()
        val ssidPeer = backgroundScope.launch {
            for (kiss in ssidWire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    ssidWire.incoming.trySend(Fixtures.control("BBS-9", frame.source, 0x63))
                    return@launch
                }
            }
        }
        val ssidSession = Ax25Session(ssidWire, backgroundScope, "N0TEST", "BBS-1",
                                      clock = { testScheduler.currentTime })
        assertFalse("a UA from another SSID must not connect us",
                    ssidSession.connect(timeoutMs = 900))
        ssidPeer.cancel()

        // A six-character callsign with a nonzero SSID still matches its own SSID.
        val ssidPairWire = Wire()
        val ssidPairPeer = backgroundScope.launch {
            for (kiss in ssidPairWire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    ssidPairWire.incoming.trySend(
                        Fixtures.control("W1ABC-4", frame.source, 0x63)
                    )
                    return@launch
                }
            }
        }
        val ssidPair = Ax25Session(ssidPairWire, backgroundScope, "W0XYZ-3", "W1ABC-4",
                                   clock = { testScheduler.currentTime })
        assertTrue("matching SSIDs must connect", ssidPair.connect(timeoutMs = 2_000))
        ssidPair.disconnect()
        ssidPairPeer.cancel()

        // The valid pair connects.
        val goodWire = Wire()
        val goodPeer = backgroundScope.launch {
            for (kiss in goodWire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    goodWire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x63))
                    return@launch
                }
            }
        }
        val goodSession = Ax25Session(goodWire, backgroundScope, "N0TEST", "BBS-1",
                                      clock = { testScheduler.currentTime })
        assertTrue("the configured endpoint must connect", goodSession.connect(timeoutMs = 2_000))
        goodSession.disconnect()
        goodPeer.cancel()
    }

    @Test
    fun cancelling_connect_stops_the_reader_and_keeps_the_session_usable() = runTest {
        val wire = Wire() // no peer at all, so connect() stays pending
        val session = Ax25Session(wire, backgroundScope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        val connecting = launch { session.connect(timeoutMs = 60_000) }
        advance(200)
        assertEquals(Ax25State.Connecting, session.state.value)
        connecting.cancelAndJoin()

        assertEquals(Ax25State.Disconnected, session.state.value)
        assertFalse(session.isReceiving)

        // The same session object can be reused for a real connection.
        val peer = backgroundScope.launch {
            for (kiss in wire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    wire.incoming.trySend(Fixtures.ua(frame.source))
                    return@launch
                }
            }
        }
        assertTrue("session must be reusable after a cancelled connect",
                   session.connect(timeoutMs = 2_000))
        session.disconnect()
        peer.cancel()
    }

    @Test
    fun aClosedWireEndsTheReaderWithoutCrashing() = runTest {
        val wire = object : KissWire {
            override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
            override fun send(kissBytes: ByteArray) {}
        }
        val session = Ax25Session(wire, backgroundScope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        val connecting = async { session.connect(timeoutMs = 1_000) }
        advance(20)
        assertEquals(Ax25State.Connecting, session.state.value)
        wire.incoming.close()
        assertFalse(connecting.await())
        assertEquals(Ax25State.Disconnected, session.state.value)
        assertFalse(session.isReceiving)
    }

    @Test
    fun a_sabm_from_the_peer_while_connected_restarts_the_link() = runTest {
        val wire = Wire()
        val scope = backgroundScope
        val bbs = MockBbs(wire, "BBS-1")
        bbs.start(scope)
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        assertTrue("first connect must succeed", session.connect(timeoutMs = 3_000))

        // Move traffic so V(S), V(A) and V(R) are all past zero.
        val seen = StringBuilder()
        val reader = launch { session.incoming.collect { seen.append(it).append('\n') } }
        assertTrue("first line must be accepted", session.send("HI"))
        awaitText(seen, "> ")

        // A fresh SABM from the same peer restarts the link and resets the
        // counters, so the very next inbound I frame must be N(S)=0.
        wire.incoming.trySend(Fixtures.control("BBS-1", "N0TEST", 0x2F))
        advance(300)
        assertEquals(Ax25State.Connected, session.state.value)

        // The restarted link expects N(S)=0 again. Without the reset the session
        // rejects that frame as out of window and this line never arrives.
        wire.incoming.trySend(Fixtures.info("BBS-1", "N0TEST", 0, 0, "\rRestarted> "))
        awaitText(seen, "Restarted>")
        reader.cancel()

        assertTrue("a line must be accepted after the restart", session.send("L"))
        val sabm = bbs.lastSabm
        assertEquals("N0TEST", sabm?.source)
        assertEquals("BBS-1", sabm?.destination)
        session.disconnect()
    }

    @Test
    fun a_sabm_from_the_peer_while_connected_is_answered_with_ua() = runTest {
        val wire = RecorderWire()
        val scope = backgroundScope
        wire.autoAnswer(scope, "BBS-1")
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue("connect must succeed", session.connect(timeoutMs = 3_000))
            assertEquals(0x2F, awaitRecorded(wire, { it == 0x2F }, "SABM").control)

            assertEquals(Ax25State.Connected, session.state.value)
            wire.incoming.trySend(Fixtures.control("BBS-1", "N0TEST", 0x2F))
            advance(400)
            val ua = awaitRecorded(wire, { it == 0x63 }, "UA after peer SABM")
            assertEquals("BBS-1", ua.destination)
            assertEquals("N0TEST", ua.source)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun an_invalid_nr_starts_a_reset_handshake_instead_of_acking_silently() = runTest {
        val wire = RecorderWire()
        wire.autoAnswer(backgroundScope, "BBS-1")
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            // N(R)=7 is outside V(A)=0..V(S)=0: conn.rs 6.4.11 start_reset().
            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7))
            advance(300)

            // The reset must be visible as a SECOND SABM (the first was the
            // connect handshake), not a silent clear.
            val sabms = withTimeoutOrNull(2_000) {
                while (true) {
                    val seen = recorded(wire) { it == 0x2F || it == 0x3F }
                    if (seen.size >= 2) return@withTimeoutOrNull seen[1]
                    delay(10)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: error("no reset SABM; saw " +
                recorded(wire) { true }.map { Integer.toHexString(it.control) })
            // The reset SABM carries the poll bit: 0x2F | 0x10 = 0x3F.
            assertEquals(0x3F, sabms.control)
            assertEquals("BBS-1", sabms.destination)
            assertEquals("N0TEST", sabms.source)
            // And no second copy of HI: the pending frame was discarded.
            assertTrue("the unacknowledged frame must be dropped by the reset",
                       recorded(wire) { isInfoFrameControl(it) }.size == 1)

            // Recovery: the peer's UA reconnects the link.
            // The peer's UA echoed F=1 (0x73); the link must be back.
            advance(400)
            assertEquals(Ax25State.Connected, session.state.value)
            assertTrue(session.send("L"))
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun an_unanswered_reset_sabm_retries_on_t1() = runTest {
        val wire = RecorderWire()
        // Answers the connect SABM, then stays silent through the reset.
        var firstS = true
        backgroundScope.launch {
            for (kiss in wire.peerSees) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control and 0xEF == 0x2F && firstS) {
                    firstS = false
                    wire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x63))
                }
            }
        }
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7)) // forces a reset
            advance(300)
            assertEquals(Ax25State.Connecting, session.state.value)
            val firstReset = withTimeoutOrNull(2_000) {
                while (true) {
                    val seen = recorded(wire) { it == 0x3F }
                    if (seen.size >= 2) return@withTimeoutOrNull seen.size
                    delay(10)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: error("the reset SABM was not sent twice")
            assertTrue("the reset SABM must be retried", firstReset >= 2)

            // And it gives up: no endless stream of SABMs.
            advance(6_000)
            val later = recorded(wire) { it == 0x3F }.size
            assertTrue("SABM retries stop after N3V, saw $later", later <= 4)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun an_unanswered_reset_disconnects_and_keeps_ns_zero_on_reconnect() = runTest {
        val wire = RecorderWire()
        var answerSabm = true
        backgroundScope.launch {
            for (kiss in wire.peerSees) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control and 0xEF == 0x2F && answerSabm) {
                    answerSabm = false
                    wire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x73))
                }
            }
        }
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            // Invalid N(R) triggers a reset SABM (0x3F); peer stays silent until N3V expires.
            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7))
            advance(300)
            assertEquals(Ax25State.Connecting, session.state.value)

            // After 3 retries (1.5s, 3.0s, 4.5s) and give-up (6.0s), the link must disconnect.
            advance(7_000)
            assertEquals(Ax25State.Disconnected, session.state.value)
            assertFalse(session.isReceiving)

            // A late UA must not resurrect the dead link or leave vsAcked bumped to 1.
            wire.incoming.trySend(Fixtures.control("BBS-1", "N0TEST", 0x73))
            advance(300)
            assertEquals(Ax25State.Disconnected, session.state.value)
            assertFalse(session.send("STALE"))

            // A fresh reconnect must start at N(S)=0.
            answerSabm = true
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("NEXT"))
            val infoFrames = withTimeoutOrNull(2_000) {
                while (true) {
                    val seen = recorded(wire) { isInfoFrameControl(it) }
                    if (seen.size >= 2) return@withTimeoutOrNull seen
                    delay(10)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: error("second I frame never sent")
            assertEquals(Ax25Session.iFrameControl(ns = 0, nr = 0), infoFrames[1].control)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun the_t1_baseline_is_taken_from_the_send_that_set_the_frame() = runTest {
        val wire = RecorderWire()
        val scope = backgroundScope
        wire.autoAnswer(scope, "BBS-1")
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))

            val firstFrame = withTimeoutOrNull(2_000) {
                while (true) {
                    val candidate = recorded(wire) { isInfoFrameControl(it) }
                    if (candidate.isNotEmpty()) return@withTimeoutOrNull candidate.first()
                    delay(10)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: error("no I frame sent")

            // Just under T1 nothing new may appear.
            advance(1_400)
            assertTrue("no retry before T1",
                       recorded(wire) { isInfoFrameControl(it) }.size == 1)

            // Past T1 the same bytes come back.
            advance(300)
            val retries = withTimeoutOrNull(2_000) {
                while (true) {
                    val frames = recorded(wire) { isInfoFrameControl(it) }
                    if (frames.size >= 2) return@withTimeoutOrNull frames
                    delay(10)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: error("no retry observed")
            assertEquals(payloadOf(firstFrame), payloadOf(retries[1]))
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_peer_disc_during_connect_fails_the_handshake() = runTest {
        val wire = Wire()
        val scope = backgroundScope
        scope.launch {
            for (kiss in wire.outgoing) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control == 0x2F) {
                    // A DISC instead of a UA means the station refuses us.
                    wire.incoming.trySend(Fixtures.disc(frame.source))
                    return@launch
                }
            }
        }
        val session = Ax25Session(wire, scope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        assertFalse(session.connect(timeoutMs = 2_000))
        assertEquals(Ax25State.Disconnected, session.state.value)
        assertFalse(session.isReceiving)
    }

    @Test
    fun an_unanswered_connect_fails() = runTest {
        val wire = Wire() // nobody answers
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1", clock = { testScheduler.currentTime })
        assertFalse(session.connect(timeoutMs = 900))
        assertEquals(Ax25State.Disconnected, session.state.value)
    }

    @Test
    fun a_polled_peer_sabm_is_answered_with_ua_final_and_response_bits() = runTest {
        val wire = RecorderWire()
        wire.autoAnswer(backgroundScope, "BBS-1")
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 3_000))
            assertEquals(Ax25State.Connected, session.state.value)
            val uasBefore = recorded(wire) { it == 0x63 || it == 0x73 }.size

            // The reset code sends a SABM with P=1 (0x3F); the answer must echo
            // F=1 (0x73), as conn.rs does with its poll bit.
            wire.incoming.trySend(Fixtures.control("BBS-1", "N0TEST", 0x3F))
            advance(400)
            val ua = awaitRecorded(wire, { it == 0x73 }, "UA final after polled SABM")
            assertEquals("BBS-1", ua.destination)
            assertEquals("N0TEST", ua.source)
            // Only the F=1 UA is new; a bare UA would mean the poll bit was dropped.
            assertEquals("the polled SABM must be answered by exactly one UA with F",
                         uasBefore + 1, recorded(wire) { it == 0x63 || it == 0x73 }.size)
            // conn.rs rejects a UA that is not a Response: destination C clear,
            // source C set.
            val raw = Fixtures.wireBytes(wire.sent.last { Fixtures.controlByte(it) == 0x73 })
            assertEquals("the UA destination must clear the C bit", 0x00, raw[6].toInt() and 0x80)
            assertEquals("the UA source must set the C bit", 0x80, raw[13].toInt() and 0x80)
            // The reset keeps the link, so the session stays Connected.
            assertEquals(Ax25State.Connected, session.state.value)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_delayed_rr_during_a_reset_does_not_disable_the_reset_retry() = runTest {
        val wire = RecorderWire()
        // Answers the connect SABM, then stays silent through the reset.
        var firstS = true
        backgroundScope.launch {
            for (kiss in wire.peerSees) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control and 0xEF == 0x2F && firstS) {
                    firstS = false
                    wire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x63))
                }
            }
        }
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7)) // reset, window empty, V(A)=0
            advance(300)
            assertEquals(Ax25State.Connecting, session.state.value)

            // A delayed RR(0) is in range for the now-empty window. It must not
            // clear the retry, or a silent peer would leave us in Connecting.
            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 0))
            advance(1_600) // one T1 after the RR: the retry must still be armed
            val afterRr = recorded(wire) { it == 0x3F }.size
            assertTrue("the reset SABM must be retried after the RR, saw $afterRr",
                       afterRr >= 2)

            // And it gives up after N3V, exactly as the silent-peer case does.
            advance(6_000)
            assertEquals(Ax25State.Disconnected, session.state.value)
            assertFalse(session.isReceiving)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_send_from_a_connected_observer_before_connect_returns_keeps_the_retry() = runTest {
        val wire = GatedWire()
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            // connect() is still in its first 20 ms delay when the UA lands.
            val connecting = launch { session.connect(timeoutMs = 3_000) }
            advance(10)
            assertEquals(Ax25State.Connecting, session.state.value)
            wire.release()
            testScheduler.runCurrent()
            assertTrue("connect() must still be active before its 20 ms delay expires",
                       connecting.isActive)
            assertEquals(Ax25State.Connected, session.state.value)
            assertTrue("a send from the Connected observer must be accepted",
                       session.send("EARLY"))
            advance(20)
            connecting.join()

            // The handshake cleanup must not have erased the I frame's retry, so
            // past T1 the same bytes come back.
            val first = withTimeoutOrNull(2_000) {
                while (true) {
                    synchronized(wire.sent) {
                        wire.sent.mapNotNull { parseWire(it) }
                            .firstOrNull { isInfoFrameControl(it.control) }
                            ?.let { return@withTimeoutOrNull it }
                    }
                    delay(10)
                }
                null
            } ?: error("the observer's frame was never sent")
            val before = synchronized(wire.sent) { wire.sent.size }
            advance(1_600) // past T1
            val retry = withTimeoutOrNull(2_000) {
                while (true) {
                    val frames = synchronized(wire.sent) { wire.sent.drop(before) }
                        .mapNotNull { parseWire(it) }
                        .filter { isInfoFrameControl(it.control) }
                    if (frames.isNotEmpty()) return@withTimeoutOrNull frames.first()
                    delay(10)
                }
                null
            } ?: error("the observer's frame was never retried")
            assertEquals(payloadOf(first), payloadOf(retry))
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_late_ua_cannot_complete_the_next_connect() = runTest {
        val wire = RecorderWire()
        val scope = backgroundScope
        // A peer that answers only the first SABM, then goes silent: the UA for
        // a later SABM can only arrive late, after the reset gave up.
        var answer = true
        scope.launch {
            for (kiss in wire.peerSees) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control and 0xEF == 0x2F && answer) {
                    answer = false
                    wire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x63))
                }
            }
        }
        val session = Ax25Session(wire, scope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue("first connect must succeed", session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            // Reset with a silent peer: it exhausts N3V and disconnects, leaving
            // the peer's late UA queued for the next attempt to consume.
            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7))
            advance(7_000)
            assertEquals(Ax25State.Disconnected, session.state.value)
            wire.incoming.trySend(Fixtures.uaFinal("N0TEST"))

            // The next connect must not be completed by that stale UA.
            assertFalse("a stale UA must not complete the next connect",
                        session.connect(timeoutMs = 900))
            assertEquals(Ax25State.Disconnected, session.state.value)

            // A bare UA (F clear) must not complete a polled reset either.
            wire.incoming.trySend(Fixtures.ua("N0TEST"))
            assertFalse("a bare UA must not complete a polled reset",
                        session.connect(timeoutMs = 900))
            assertEquals(Ax25State.Disconnected, session.state.value)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_delayed_ua_during_a_reset_is_ignored_and_not_consumed() = runTest {
        val wire = RecorderWire()
        val scope = backgroundScope
        var firstS = true
        scope.launch {
            for (kiss in wire.peerSees) {
                val frame = parseWire(kiss) ?: continue
                if (frame.control and 0xEF == 0x2F && firstS) {
                    firstS = false
                    wire.incoming.trySend(Fixtures.control("BBS-1", frame.source, 0x63))
                }
            }
        }
        val session = Ax25Session(wire, scope, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        try {
            assertTrue(session.connect(timeoutMs = 2_000))
            assertTrue(session.send("HI"))
            awaitRecorded(wire, { isInfoFrameControl(it) }, "first I frame")

            // Start a reset, then deliver a bare UA while the link is Connecting:
            // the reader has not polled yet, so this UA is read in this attempt.
            // A polled reset (0x3F) is answered only by a UA with F=1.
            wire.incoming.trySend(Fixtures.rr("BBS-1", "N0TEST", 7))
            wire.incoming.trySend(Fixtures.ua("N0TEST"))
            advance(200)
            assertEquals(Ax25State.Connecting, session.state.value)
            assertEquals("a UA during the reset must not complete it",
                         Ax25State.Connecting, session.state.value)

            // It must also be gone, so the next connect cannot be completed by it:
            // the reset gives up, then a silent peer makes that connect fail.
            advance(7_000)
            assertEquals("the reset must give up on a silent peer",
                         Ax25State.Disconnected, session.state.value)
            assertFalse("the delayed UA must not leak into the next connect",
                        session.connect(timeoutMs = 900))
            assertEquals(Ax25State.Disconnected, session.state.value)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun a_synchronous_connected_observer_send_keeps_the_retry() = runTest {
        val wire = GatedWire()
        val session = Ax25Session(wire, this, "N0TEST", "BBS-1",
                                  clock = { testScheduler.currentTime })
        var sentInline = false
        var sendAccepted = false
        val observer = backgroundScope.launch(Dispatchers.Unconfined) {
            session.state.collect { st ->
                if (st == Ax25State.Connected && !sentInline) {
                    sentInline = true
                    sendAccepted = session.send("INLINE")
                }
            }
        }
        try {
            val connecting = launch { session.connect(timeoutMs = 3_000) }
            advance(10)
            assertEquals(Ax25State.Connecting, session.state.value)
            wire.release()
            testScheduler.runCurrent()
            assertTrue("inline collector must have observed Connected and sent", sentInline)
            assertTrue("inline send from Connected collector must be accepted", sendAccepted)
            advance(20)
            connecting.join()

            val first = synchronized(wire.sent) {
                wire.sent.mapNotNull { parseWire(it) }.firstOrNull { isInfoFrameControl(it.control) }
            } ?: error("inline observer's frame was never sent")
            val before = synchronized(wire.sent) { wire.sent.size }
            advance(1_600) // past T1 against silent peer
            val retry = synchronized(wire.sent) { wire.sent.drop(before) }
                .mapNotNull { parseWire(it) }
                .firstOrNull { isInfoFrameControl(it.control) }
                ?: error("inline observer's frame was never retried after T1")
            assertEquals(payloadOf(first), payloadOf(retry))
        } finally {
            observer.cancel()
            session.disconnect()
        }
    }

    /** Wraps a Channel so a test can pause the reader right after receive() dequeues a frame. */
    private class PausingChannel(
        private val delegate: Channel<ByteArray> = Channel(Channel.UNLIMITED),
    ) : Channel<ByteArray> by delegate {
        @Volatile var onAfterDequeue: ((ByteArray) -> Unit)? = null
        override suspend fun receive(): ByteArray {
            val bytes = delegate.receive()
            onAfterDequeue?.invoke(bytes)
            return bytes
        }
    }

    @Test
    fun a_paused_old_reader_ua_cannot_complete_the_next_connect() = runBlocking {
        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        val sessionScope = CoroutineScope(dispatcher)
        val channel = PausingChannel()
        var answerFirst = true
        val wire = object : KissWire {
            override val incoming: Channel<ByteArray> = channel
            override fun send(kissBytes: ByteArray) {
                val frame = parseWire(kissBytes) ?: return
                if (frame.control and 0xEF == 0x2F && answerFirst) {
                    answerFirst = false
                    channel.trySend(Fixtures.ua(frame.source))
                }
            }
        }
        val session = Ax25Session(wire, sessionScope, "N0TEST", "BBS-1")
        val dequeued = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue("first connect must succeed", session.connect(timeoutMs = 2_000))

            // Pause the old reader right after it dequeues a stray UA, before handle() runs.
            channel.onAfterDequeue = {
                channel.onAfterDequeue = null
                dequeued.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            channel.trySend(Fixtures.ua("N0TEST"))
            assertTrue("old reader did not dequeue the stray UA", dequeued.await(2, TimeUnit.SECONDS))

            // Disconnect and start a silent reconnect while the old reader is still paused.
            session.disconnect()
            val reconnect = async(dispatcher) { session.connect(timeoutMs = 300) }
            val deadline = System.currentTimeMillis() + 2_000
            while (session.state.value != Ax25State.Connecting && System.currentTimeMillis() < deadline) {
                Thread.sleep(1)
            }
            assertEquals(Ax25State.Connecting, session.state.value)

            // Release the old reader: its already-dequeued UA must not complete the new attempt.
            release.countDown()
            assertFalse("a paused old reader's UA must not complete a silent reconnect",
                        reconnect.await())
            assertEquals(Ax25State.Disconnected, session.state.value)
        } finally {
            release.countDown()
            session.disconnect()
            sessionScope.cancel()
            executor.shutdownNow()
        }
    }

    /** Advance the injected clock and let pending coroutines run. */
    private fun kotlinx.coroutines.test.TestScope.advance(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    private suspend fun awaitText(buffer: StringBuilder, needle: String) {
        val found = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            while (!buffer.contains(needle)) delay(10)
            true
        }
        if (found != true) {
            throw AssertionError("expected the transcript to contain <$needle>; saw:\n$buffer")
        }
    }

    private suspend fun awaitState(session: Ax25Session, wanted: Ax25State) {
        var seen: Ax25State? = null
        kotlinx.coroutines.withTimeoutOrNull(3_000) {
            while (true) {
                val value = session.state.replayCache.lastOrNull() ?: session.state.value
                if (value == wanted) { seen = value; break }
                delay(10)
            }
        }
        assertEquals(wanted, seen ?: session.state.value)
    }

}
