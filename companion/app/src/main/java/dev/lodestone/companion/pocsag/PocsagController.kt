// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.pocsag

import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.Resampler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One decoded page as the screen shows it. */
data class PocsagPage(
    val baud: Int,
    val address: Int,
    val function: Int,
    val alpha: String,
    val numeric: String,
    val errors: Int,
    val truncated: Boolean,
    val atMs: Long,
)

/** The screen's state. The pages stay in memory; nothing is written to storage. */
data class PocsagState(
    val listening: Boolean = false,
    val inputName: String? = null,
    val rateHz: Int? = null,
    val pages: List<PocsagPage> = emptyList(),
    val error: String? = null,
)

/**
 * Reads discriminator audio, resamples it to the decoder's 12 kHz and feeds [Receiver]. Receive
 * only: the audio is never stored, and the pages stay in memory for this session.
 */
class PocsagController(
    private val sourceFactory: () -> AudioSource,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val mutableState = MutableStateFlow(PocsagState())
    val state = mutableState.asStateFlow()
    private var capture: Capture? = null

    fun startListening() {
        synchronized(this) {
            if (capture?.isAlive == true) return
            mutableState.update { it.copy(listening = true, error = null) }
            Capture().also { capture = it; it.start() }
        }
    }

    fun stopListening() {
        val active = synchronized(this) {
            val c = capture ?: return
            c.stopped = true
            c
        }
        active.interruptInput()
        if (Thread.currentThread() != active) active.join(1_000)
        // The slot stays taken until the thread is gone, so a start cannot open a second capture
        // on the same input while the first is still draining a wedged read.
        synchronized(this) {
            if (capture !== active) return
            if (!active.isAlive) capture = null
            mutableState.update { it.copy(listening = false, inputName = null, rateHz = null) }
        }
    }

    override fun close() { stopListening() }

    private fun add(msg: Message) {
        mutableState.update { st ->
            val page = PocsagPage(
                baud = msg.baud,
                address = msg.address,
                function = msg.function,
                alpha = msg.alpha.trimEnd('\u0000'),
                numeric = msg.numeric.trim(),
                errors = msg.errors,
                truncated = msg.truncated,
                atMs = clock(),
            )
            st.copy(pages = (listOf(page) + st.pages).take(MAX_PAGES))
        }
    }

    private inner class Capture : Thread() {
        @Volatile var stopped = false
        @Volatile private var source: AudioSource? = null

        init { name = "POCSAG audio capture" }

        fun interruptInput() { runCatching { source?.stop() } }

        override fun run() {
            val input = try { sourceFactory() } catch (_: Exception) {
                mutableState.update { it.copy(listening = false, error = "Audio input is unavailable.") }
                return
            }
            source = input
            val receiver = Receiver(12_000)
            try {
                if (stopped) return
                val rate = try {
                    input.start(48_000); 48_000
                } catch (failed: IllegalStateException) {
                    if (stopped) throw failed
                    try {
                        input.start(44_100); 44_100
                    } catch (rejected: IllegalStateException) {
                        if (stopped) throw rejected
                        throw NoSupportedRate()
                    }
                }
                mutableState.update { it.copy(inputName = input.routedName(), rateHz = rate) }
                val buffer = ShortArray(rate / 50)
                val resampler = Resampler(rate)
                while (!stopped) {
                    val count = input.read(buffer)
                    if (stopped) return
                    if (count < 0) {
                        if (!stopped) {
                            mutableState.update { it.copy(error = "Audio input stopped.") }
                        }
                        return
                    }
                    if (count == 0) continue
                    resampler.feed(buffer, count) { sample ->
                        val s = (sample * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                        receiver.push(s) { msg -> add(msg) }
                    }
                }
            } catch (e: NoSupportedRate) {
                if (!stopped) mutableState.update { it.copy(listening = false, error = e.message) }
            } catch (_: Exception) {
                if (!stopped) mutableState.update { it.copy(error = "Audio input is unavailable.") }
            } finally {
                // A stopped read can outlive the caller's join timeout. Only this thread touches the receiver.
                try {
                    receiver.flush { msg -> add(msg) }
                } finally {
                    runCatching { input.close() }
                    source = null
                    mutableState.update { it.copy(listening = false) }
                }
            }
        }
    }

    companion object {
        /** The screen keeps the newest pages; the radio keeps its own log. */
        private const val MAX_PAGES = 50
    }

    /** Both rates the decoder can run at were rejected: the screen names them, not a vague failure. */
    private class NoSupportedRate :
        IllegalStateException("This input supports neither 48000 Hz nor 44100 Hz.")
}
