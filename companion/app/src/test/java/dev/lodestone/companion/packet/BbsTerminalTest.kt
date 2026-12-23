package dev.lodestone.companion.packet

import dev.lodestone.companion.protocol.Ax25Frame
import dev.lodestone.companion.protocol.Kiss
import dev.lodestone.companion.protocol.KissDecoder
import dev.lodestone.companion.session.Ax25Session
import dev.lodestone.companion.session.KissWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * RED for lode-m5-connected slice 1: a phone-side BBS terminal model over an [Ax25Session].
 *
 * The terminal keeps a bounded transcript, saves it to a file (temp then rename), sends the
 * user's shortcuts, and writes one visible line when the link drops.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BbsTerminalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A loopback wire: what the session sends lands here; [bbs] can answer it. */
    private class Wire : KissWire {
        override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
        override fun send(kissBytes: ByteArray) { outgoing.trySend(kissBytes) }
    }

    /** One AX.25 address: six shifted characters, then the SSID byte ([last] sets the extension bit). */
    private fun address(name: String, last: Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        name.uppercase().padEnd(6, ' ').forEach { out.write(it.code shl 1) }
        out.write(0x60 or (if (last) 1 else 0))
        return out.toByteArray()
    }

    /** A control frame from the peer to us: destination first, source second, then the control byte. */
    private fun control(control: Int, source: String = "BBS-1", destination: String = "N0CALL"): ByteArray =
        Kiss.encode(0, address(destination, last = false) + address(source, last = true) + byteArrayOf(control.toByte()))

    /**
     * A test BBS on [wire]: answers the SABM with UA, acknowledges our I frames with RR, and
     * answers each with one line of text. It runs on its own dispatcher: the session's clock and
     * delays are real, so a peer on the test scheduler would never be advanced while connect()
     * waits. Call [Job.cancel] when the test is done.
     */
    private fun startBbs(wire: Wire): Job =
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            var nrIn = 0
            for (kiss in wire.outgoing) {
                val decoded = KissDecoder().feed(kiss).singleOrNull() ?: continue
                val frame = Ax25Frame.parse(decoded.data) ?: continue
                when (frame.control and 0x01) {
                    0 -> { // an I frame from us: acknowledge it, then answer with a line of text
                        val ns = (frame.control shr 1) and 0x07
                        nrIn = (ns + 1) and 0x07
                        wire.incoming.trySend(control(0x01 or (nrIn shl 5)))
                        wire.incoming.trySend(info("Hello from the BBS", nrIn))
                    }
                    else -> when (frame.control and 0xEF) {
                        0x2F -> wire.incoming.trySend(control(0x63))
                        else -> Unit
                    }
                }
            }
        }

    /** An I frame from the peer with [text]: N(S) 0, N(R) [nr]. */
    private fun info(text: String, nr: Int): ByteArray =
        Kiss.encode(0, address("N0CALL", last = false) + address("BBS-1", last = true) +
            byteArrayOf((nr shl 5).toByte(), 0xF0.toByte()) + text.toByteArray(Charsets.ISO_8859_1))

    private fun newTerminal(wire: Wire, file: File? = null): Pair<BbsTerminal, Ax25Session> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = Ax25Session(wire, scope, "N0CALL", "BBS-1")
        return BbsTerminal(session, file) to session
    }

    @Test
    fun connect_send_shortcut_receive_and_disconnect() = runTest {
        val wire = Wire()
        val (terminal, session) = newTerminal(wire, tmp.newFile("transcript.txt"))
        terminal.start()
        val bbs = startBbs(wire)

        assertTrue(session.connect(500))
        terminal.sendShortcut(listOf("NAME" to "Bill", "?" to "?"))
        // The peer runs on a real dispatcher, so wait real time for its reply rather than
        // advancing the test scheduler.
        withTimeoutOrNull(2_000) {
            while (terminal.transcript.value.none { it.contains("Hello from the BBS") }) delay(20)
        }
        assertTrue(
            "transcript was ${terminal.transcript.value}",
            terminal.transcript.value.any { it.contains("Hello from the BBS") },
        )
        session.disconnect()
        bbs.cancel()
    }

    @Test
    fun a_link_drop_writes_a_visible_line() = runTest {
        val wire = Wire()
        val (terminal, session) = newTerminal(wire)
        terminal.start()
        startBbs(wire)
        assertTrue(session.connect(500))
        // the peer releases the link
        wire.incoming.trySend(control(0x43))
        withTimeoutOrNull(2_000) {
            while (terminal.transcript.value.none { it.contains("release") || it.contains("ended") }) delay(20)
        }
        assertTrue(
            "expected a visible line, got ${terminal.transcript.value}",
            terminal.transcript.value.any { it.contains("release") || it.contains("ended") },
        )
    }

    @Test
    fun a_long_line_is_refused_with_an_error() = runTest {
        val wire = Wire()
        val (terminal, session) = newTerminal(wire)
        terminal.start()
        startBbs(wire)
        assertTrue(session.connect(500))
        val long = "x".repeat(400)
        assertFalse(terminal.sendLine(long))
        assertTrue(terminal.error.value != null)
    }

    @Test
    fun the_transcript_reloads_after_a_restart_and_keeps_its_size_cap() = runTest {
        val file = tmp.newFile("saved.txt")
        file.writeText("old line\n")
        val wire = Wire()
        val (terminal, _) = newTerminal(wire, file)
        terminal.start()
        assertTrue(terminal.transcript.value.first().contains("old line"))
        repeat(300) { terminal.append("line $it") }
        terminal.saveNow()
        val lines = file.readLines()
        assertTrue("size cap not kept: ${lines.size}", lines.size <= BbsTerminal.MAX_LINES)
        val again = newTerminal(wire, file).first
        again.start()
        assertEquals(lines.size, again.transcript.value.size)
    }
}
