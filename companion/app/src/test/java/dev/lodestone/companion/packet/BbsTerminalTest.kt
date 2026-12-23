package dev.lodestone.companion.packet

import dev.lodestone.companion.session.Ax25Session
import dev.lodestone.companion.session.KissDecoder
import dev.lodestone.companion.session.KissWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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

    private fun frame(text: String): ByteArray =
        Kiss.encode(0, byteArrayOf(0xF0.toByte()) + text.toByteArray(Charsets.ISO_8859_1))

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

        assertTrue(session.connect(500))
        val job = launch {
            for (kiss in wire.outgoing) {
                // the peer answers I frames with text and acknowledges
                val decoded = KissDecoder().feed(kiss).singleOrNull() ?: continue
                if (decoded.data.size > 0 && decoded.data[0].toInt() == 0xA6) {
                    wire.incoming.trySend(frame("Hello from the BBS"))
                }
            }
        }
        terminal.sendShortcut(listOf("NAME" to "Bill", "?" to "?"))
        advanceUntilIdle()
        assertTrue(terminal.transcript.value.any { it.contains("Hello from the BBS") })
        session.disconnect()
        job.cancel()
    }

    @Test
    fun a_link_drop_writes_a_visible_line() = runTest {
        val wire = Wire()
        val (terminal, session) = newTerminal(wire)
        terminal.start()
        assertTrue(session.connect(500))
        // the peer releases the link instead of answering
        wire.incoming.trySend(control(0x43))
        advanceUntilIdle()
        assertTrue(
            terminal.transcript.value.any { it.contains("release") || it.contains("ended") },
            "expected a visible line, got ${terminal.transcript.value}",
        )
    }

    @Test
    fun a_long_line_is_refused_with_an_error() = runTest {
        val wire = Wire()
        val (terminal, session) = newTerminal(wire)
        terminal.start()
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
        assertTrue(lines.size <= BbsTerminal.MAX_LINES, "size cap not kept: ${lines.size}")
        val again = newTerminal(wire, file).first
        again.start()
        assertEquals(lines.size, again.transcript.value.size)
    }
}
