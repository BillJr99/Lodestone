package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.Ax25Frame
import dev.lodestone.companion.protocol.Kiss
import dev.lodestone.companion.protocol.KissDecoder
import dev.lodestone.companion.protocol.KissFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.LinkedHashMap
import kotlin.coroutines.coroutineContext

/** One link event the terminal records: what happened, and the word for the transcript. */
data class LinkEvent(
    val reason: String,
    /** True when the session is still up afterwards (a connect that succeeded). */
    val connected: Boolean = false,
)

/** The state of a connected-mode AX.25 session, as the UI reads it. */
enum class Ax25State {
    /** Not connected. */
    Disconnected,

    /** SABM sent, waiting for UA or timeout. */
    Connecting,

    /** UA received; I frames flow. */
    Connected,
}

/**
 * The KISS wire a session needs.
 *
 * A session never touches [RadioSession] or a radio bridge: it sends KISS frames and
 * receives them from the peer through this interface. That keeps the connected-mode
 * logic testable against an in-process mock BBS and leaves the radio a plain KISS TNC
 * (the FX.25 transmit path is unchanged).
 */
interface KissWire {
    /** Send one KISS frame to the peer. */
    fun send(kissBytes: ByteArray)

    /** Frames arriving from the peer. */
    val incoming: Channel<ByteArray>
}

/**
 * One connected-mode AX.25 session between [myCall] and [remoteCall].
 *
 * Mirrors `digimodes/uaprs/src/conn.rs`: a SABM handshake answered by UA, I frames
 * acknowledged with RR, and N3V (three) retransmissions on a T1 timer. All of this is
 * host-only; nothing transmits on its own and nothing persists between calls.
 */
class Ax25Session(
    private val wire: KissWire,
    private val scope: CoroutineScope,
    private val myCall: String,
    private val remoteCall: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Connection state for the UI. */
    val state = MutableStateFlow(Ax25State.Disconnected)

    /** Text lines delivered to the user, without their terminators. */
    val incoming = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /**
     * Why a session ended or failed, for the terminal's transcript: [LinkEvent.reason] is
     * "connected" when the peer answered, "timeout" when a connect or a reset SABM went
     * unanswered, "peer release" when the peer sent DISC, "local release" when the caller
     * disconnected, and "retry limit" when a frame was never acknowledged. A terminal
     * writes one visible line per event, so a dropped link is not silent.
     */
    val events = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16)

    /**
     * Publish one link event to [events]. Called outside [stateLock]: a collector that
     * immediately calls back into the session would otherwise deadlock.
     */
    private fun emitEvent(event: LinkEvent) {
        events.tryEmit(event)
    }

    /** Guards mutable link state shared between caller methods and the reader loop. */
    private val stateLock = Any()

    /** Highest outbound sequence acknowledged (host `va` / `tx_base`). */
    private var vsAcked = 0

    /** Next expected inbound sequence (host `vr`). */
    private var nrIn = 0

    /** Unacknowledged outbound frames, keyed by their N(S). */
    private val outstanding = LinkedHashMap<Int, ByteArray>()
    private var lastSent = byteArrayOf()
    private var lastSentAt = 0L
    private var retries = 0
    /** True while the outstanding handshake SABM carried P=1, so its UA must carry F=1. */
    private var handshakePolled = false
    /** Monotonic connection attempt identity so a retiring reader cannot mutate a later attempt. */
    private var attemptId = 0L
    @Volatile private var running = false
    private var reader: Job? = null

    /**
     * Open the connection. Returns true when UA arrived, false on timeout.
     */
    suspend fun connect(timeoutMs: Long = CONNECT_TIMEOUT_MS): Boolean {
        val myAttempt = synchronized(stateLock) {
            require(state.value == Ax25State.Disconnected) { "session already open" }
            attemptId += 1
            running = true
            state.value = Ax25State.Connecting
            resetLinkLocked()
            attemptId
        }
        // A frame queued by a previous attempt is stale: it must not be read as
        // this attempt's reply. Retire the old reader first, so it cannot deliver
        // one after the drain.
        synchronized(stateLock) { reader }?.cancelAndJoin()
        drainIncoming()
        startReader(myAttempt)
        sendControl(SABM)
        val deadline = clock() + timeoutMs
        try {
            while (state.value == Ax25State.Connecting && running) {
                if (clock() >= deadline) {
                    val activeReader = synchronized(stateLock) {
                        state.value = Ax25State.Disconnected
                        running = false
                        val current = reader
                        reader = null
                        resetLinkLocked()
                        current
                    }
                    activeReader?.cancel()
                    emitEvent(LinkEvent("timeout"))
                    return false
                }
                delay(20)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // A caller cancelling connect() must not leave a live reader or a
            // half-open session behind; the session stays usable afterwards.
            val activeReader = synchronized(stateLock) {
                running = false
                state.value = Ax25State.Disconnected
                val current = reader
                reader = null
                resetLinkLocked()
                current
            }
            activeReader?.cancel()
            throw cancelled
        }
        // The locked UA transition already cleared the handshake retry; clearing
        // it again here would erase a frame a Connected observer sent while
        // connect() was still in its delay.
        return state.value == Ax25State.Connected
    }

    /** Close the session: DISC, then back to disconnected. */
    fun disconnect() {
        val activeReader = synchronized(stateLock) {
            if (!running) return
            running = false
            val current = reader
            reader = null
            // Drop any half-sent line so a later connect cannot resurface it.
            outstanding.clear()
            lastSent = byteArrayOf()
            lastSentAt = 0L
            retries = 0
            state.value = Ax25State.Disconnected
            current
        }
        sendControl(DISC)
        activeReader?.cancel()
        if (activeReader != null) emitEvent(LinkEvent("local release"))
    }

    /** True while a session is open. */
    val isReceiving: Boolean get() = running

    /** Queue one line for the peer; returns false when not connected or window full. */
    fun send(text: String): Boolean {
        val frame = synchronized(stateLock) {
            if (!running || state.value != Ax25State.Connected) return false
            if (outstanding.size >= WINDOW) return false
            val ns = (vsAcked + outstanding.size) and 0x07
            val payload = text.toByteArray(Charsets.ISO_8859_1)
            outstanding[ns] = payload
            val built = infoFrame(ns, nrIn, payload)
            lastSent = built
            lastSentAt = clock()
            retries = 0
            built
        }
        wire.send(Kiss.encode(0, frame))
        return true
    }

    private fun startReader(myAttempt: Long) {
        // Only one reader per session: a reconnect retires the old loop so it
        // cannot keep polling and deliver frames from a dead link.
        val previous = synchronized(stateLock) { reader }
        previous?.cancel()
        val job = scope.launch {
            while (coroutineContext.isActive && running) {
                // Retransmit the oldest unacknowledged frame until N3V is used up.
                var retryBytes: ByteArray? = null
                var gaveUp = false
                var disconnected = false
                var event: LinkEvent? = null
                synchronized(stateLock) {
                    if (!running || attemptId != myAttempt) {
                        disconnected = true
                    } else if (lastSent.isNotEmpty() && clock() - lastSentAt >= T1_MS) {
                        if (retries >= N3V) {
                            if (state.value == Ax25State.Connecting) {
                                // Unanswered reset SABM exhausted N3V: drop the link
                                // cleanly instead of sticking in Connecting or bumping V(A).
                                running = false
                                resetLinkLocked()
                                state.value = Ax25State.Disconnected
                                reader = null
                                disconnected = true
                                event = LinkEvent("timeout")
                            } else {
                                // Give up on this I frame and release the window, so a
                                // later send() is not permanently blocked.
                                lastSent = byteArrayOf()
                                lastSentAt = 0L
                                val oldest = outstanding.keys.firstOrNull()
                                if (oldest != null) {
                                    outstanding.remove(oldest)
                                    vsAcked = (vsAcked + 1) and 0x07
                                }
                                gaveUp = true
                                event = LinkEvent("retry limit")
                            }
                        } else {
                            retries += 1
                            lastSentAt = clock()
                            retryBytes = lastSent
                        }
                    }
                }
                event?.let { emitEvent(it) }
                if (disconnected) break
                if (gaveUp) continue
                if (retryBytes != null) {
                    wire.send(Kiss.encode(0, retryBytes!!))
                }
                val kiss = kotlinx.coroutines.withTimeoutOrNull(POLL_MS) { wire.incoming.receive() } ?: continue
                val frame = decode(kiss) ?: continue
                handle(frame, myAttempt)
            }
        }
        synchronized(stateLock) {
            if (running && attemptId == myAttempt) {
                reader = job
            } else {
                job.cancel()
            }
        }
    }

    private fun decode(kiss: ByteArray): Ax25Frame? =
        KissDecoder().feed(kiss).firstNotNullOfOrNull { decoded ->
            decoded.data?.let { Ax25Frame.parse(it) }
        }

    private fun handle(frame: Ax25Frame, myAttempt: Long) {
        // A frame is ours only when it came from [remoteCall] and was addressed
        // to [myCall], SSID included. Anything else is another QSO on the radio.
        if (!matchesEndpoint(frame)) return
        when (frame.control) {
            // SABM with or without the poll bit: a reset sends 0x3F, and Kiss
            // preserves bit 4, so 0x3F must be recognised too.
            0x2F, 0x3F -> {
                val finalBit = frame.control and POLL != 0
                val shouldAnswer = synchronized(stateLock) {
                    if (running && attemptId == myAttempt && state.value == Ax25State.Connected) {
                        // conn.rs: a SABM in the information-transfer state resets the
                        // link and answers UA.
                        resetLinkLocked()
                        true
                    } else {
                        false
                    }
                }
                // conn.rs responds with UA as a Response and echoes F from our poll.
                if (shouldAnswer) sendResponse(UA, finalBit)
            }
            // UA, with or without the final bit echoing our poll (0x73).
            0x63, 0x73 -> {
                val connected = synchronized(stateLock) {
                    if (running && attemptId == myAttempt && state.value == Ax25State.Connecting) {
                        // conn.rs 6.3.5: only a UA with F completes a polled reset; a bare
                        // UA is a stray reply to an earlier SABM.
                        if (!handshakePolled || frame.control and POLL != 0) {
                            // Clear handshake retry state before publishing Connected so a
                            // synchronous StateFlow observer calling send() keeps its retry.
                            clearHandshakeRetryLocked()
                            handshakePolled = false
                            state.value = Ax25State.Connected
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
                if (connected) emitEvent(LinkEvent("connected", connected = true))
            }
            DISC -> {
                val shouldAnswer = synchronized(stateLock) {
                    if (!running || attemptId != myAttempt) {
                        false
                    } else {
                        running = false
                        state.value = Ax25State.Disconnected
                        outstanding.clear()
                        lastSent = byteArrayOf()
                        lastSentAt = 0L
                        retries = 0
                        reader = null
                        true
                    }
                }
                if (shouldAnswer) {
                    sendResponse(UA, frame.control and POLL != 0)
                    emitEvent(LinkEvent("peer release"))
                }
            }
            else -> handleInfoOrAck(frame, myAttempt)
        }
    }

    private fun handleInfoOrAck(frame: Ax25Frame, myAttempt: Long) {
        val control = frame.control
        var resetBytes: ByteArray? = null
        var rrToSend: Int? = null
        var emitText: String? = null
        synchronized(stateLock) {
            // conn.rs handles I and RR only in the information-transfer state. A
            // delayed RR during a reset must not acknowledge anything or re-arm it.
            if (!running || attemptId != myAttempt || state.value != Ax25State.Connected) return@synchronized
            // conn.rs Ctrl::from_byte: bit 0 clear is an I frame, set is supervisory.
            if (control and 0x01 != 0) {
                // conn.rs RR: (control & 0x0F) == 0x01. 6.4.11: an N(R) outside
                // V(A)..V(S) is a sequence error and starts a reset; acknowledging it
                // would silently clear frames that were never acked.
                if ((control and 0x0F) == 0x01) {
                    val nr = control ushr 5
                    if (inAckRangeLocked(nr)) acknowledgeLocked(nr) else resetBytes = startResetLocked()
                }
                return@synchronized
            }
            val piggybackNr = (control shr 5) and 0x07
            if (!inAckRangeLocked(piggybackNr)) {
                resetBytes = startResetLocked()
                return@synchronized
            }
            if (piggybackNr != vsAcked) acknowledgeLocked(piggybackNr)
            val ns = (control shr 1) and 0x07
            val delta = (ns - nrIn) and 0x07
            if (delta == 0) {
                // Fresh frame: accept it, then advance V(R) and acknowledge.
                val info = frame.info
                val body = if (info.startsWith("\u00f0")) info.drop(1) else info
                emitText = body.trimEnd('\r', '\n')
                nrIn = (ns + 1) and 0x07
                rrToSend = RR(nrIn)
            } else if (delta == 7) {
                // A retransmission of the last accepted frame: re-send the ack so
                // the peer can clear its T1 timer, without delivering twice.
                rrToSend = RR(nrIn)
            }
            // Anything else is out of window and ignored, as conn.rs does.
        }
        if (emitText != null) incoming.tryEmit(emitText!!)
        if (resetBytes != null) wire.send(Kiss.encode(0, resetBytes!!))
        if (rrToSend != null) sendControl(rrToSend!!)
    }

    /**
     * A fresh SABM from the peer restarts the link: both sides start again from
     * N(S)=0 and N(R)=0, so no counter from the old exchange can reject or
     * mis-order a frame on the new one.
     */
    private fun resetLinkLocked() {
        vsAcked = 0
        nrIn = 0
        outstanding.clear()
        lastSent = byteArrayOf()
        lastSentAt = 0L
        retries = 0
        handshakePolled = false
    }

    /**
     * conn.rs 6.4.11 `start_reset`: leave the information-transfer state through a
     * SABM exchange, keeping the connection. The pending frame is discarded, a
     * SABM with P=1 goes out (0x3F), and the link reconnects on the peer's
     * UA with F=1 (0x73).
     */
    private fun startResetLocked(): ByteArray {
        resetLinkLocked()
        handshakePolled = true
        state.value = Ax25State.Connecting
        // Retransmit this SABM on T1 until a UA arrives, exactly as conn.rs arms
        // its timer for an unanswered SABM.
        val bytes = addresses(myCall, remoteCall, response = false) + byteArrayOf((SABM or POLL).toByte())
        lastSent = bytes
        lastSentAt = clock()
        retries = 0
        return bytes
    }

    /** The peer answered a UA, so any outstanding handshake frame is cleared. */
    private fun clearHandshakeRetryLocked() {
        lastSent = byteArrayOf()
        retries = 0
        lastSentAt = 0L
    }

    /**
     * True when [nr] lies in the acknowledged window V(A)..V(S) inclusive, the
     * range conn.rs accepts; V(S) is the last sequence handed out.
     */
    private fun inAckRangeLocked(nr: Int): Boolean {
        val span = outstanding.size
        val delta = (nr - vsAcked) and 0x07
        return delta <= span
    }

    /** Advance V(A) over every acknowledged sequence number. */
    private fun acknowledgeLocked(nr: Int) {
        while (vsAcked != nr && outstanding.isNotEmpty()) {
            outstanding.remove(vsAcked)
            vsAcked = (vsAcked + 1) and 0x07
        }
        if (outstanding.isEmpty()) {
            lastSent = byteArrayOf()
            lastSentAt = 0L
        }
    }

    private fun sendControl(control: Int) {
        wire.send(Kiss.encode(0, addresses(myCall, remoteCall, response = false) + byteArrayOf(control.toByte())))
    }

    /**
     * A frame the peer sent us is answered as a Response: conn.rs sets the C bit
     * on the source and clears it on the destination, and its UA handler requires
     * `!command`. [finalBit] echoes the poll bit as F.
     */
    private fun sendResponse(control: Int, finalBit: Boolean) {
        val byte = (control or (if (finalBit) POLL else 0)).toByte()
        wire.send(Kiss.encode(0, addresses(myCall, remoteCall, response = true) + byteArrayOf(byte)))
    }

    /** Drop frames a previous attempt left queued, so they cannot answer this one. */
    private fun drainIncoming() {
        while (wire.incoming.tryReceive().isSuccess) Unit
    }

    /** An I frame: N(S), P=0, N(R), PID 0xF0, then the payload. */
    private fun infoFrame(ns: Int, nr: Int, payload: ByteArray): ByteArray {
        // N(R) in bits 5-7, N(S) in bits 1-3, P/F clear: i-3-5 is 0xA6.
        val control = (((nr shl 5) or (ns shl 1)) and 0xFF).toByte()
        return addresses(myCall, remoteCall, response = false) +
            byteArrayOf(control, 0xF0.toByte()) +
            payload + byteArrayOf('\r'.code.toByte())
    }

    /**
     * Destination first, then source, as AX.25 requires. The command frame sets
     * the destination's C bit (0x80); the source byte carries the last-address
     * bit (0x01).
     */
    private fun addresses(source: String, destination: String, response: Boolean): ByteArray =
        java.io.ByteArrayOutputStream().apply {
            write(address(destination, cBit = !response))
            write(address(source, cBit = response, last = true))
        }.toByteArray()

    /**
     * True when [frame] travels between this session's two stations: source is
     * [remoteCall] and destination is [myCall], both with their SSID.
     */
    private fun matchesEndpoint(frame: Ax25Frame): Boolean =
        // Ax25Frame already renders each address as CALL or CALL-SSID.
        frame.source == remoteCall && frame.destination == myCall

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

    companion object {
        /** N3V: three retransmission tries, per the plan. */
        const val N3V = 3

        /** T1 timer in milliseconds. */
        const val T1_MS = 1_500L

        /** Poll interval while connected. */
        const val POLL_MS = 100L

        /** Handshake timeout. */
        const val CONNECT_TIMEOUT_MS = 3_000L

        /** Unacknowledged window: one frame at a time. */
        const val WINDOW = 1

        const val SABM = 0x2F

        /** Poll bit; set on a SABM that starts a reset, echoed as F. */
        const val POLL = 0x10
        const val UA = 0x63
        const val DISC = 0x43

        /** RR for received sequence [nr], P/F clear (conn.rs's default). */
        fun RR(nr: Int): Int = ((nr shl 5) or 0x01) and 0xFF

        /** RR for N(R)=[nr] with P/F set, the poll form. */
        fun rrFinal(nr: Int): Int = (((nr shl 5) or 0x11) and 0xFF)

        /** I-frame control for N(S)=[ns], N(R)=[nr]: `(nr << 5) | (ns << 1)`. */
        fun iFrameControl(ns: Int, nr: Int): Int = ((nr shl 5) or (ns shl 1)) and 0xFF
    }
}
