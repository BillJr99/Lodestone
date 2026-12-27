// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.acars

import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.Resampler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The ACARS screen's state. Frames stay in memory for this session; nothing is written to storage. */
data class AcarsState(
    val listening: Boolean = false,
    val inputName: String? = null,
    val rateHz: Int? = null,
    val frames: List<AcarsFrame> = emptyList(),
    val error: String? = null,
)

/**
 * Reads receiver audio, resamples it to the decoder's 12 kHz and feeds [AcarsDecoder].
 * Receive only: the audio is never stored, and the frames stay in memory.
 */
class AcarsController(
    private val sourceFactory: () -> AudioSource,
) : AutoCloseable {
    private val mutableState = MutableStateFlow(AcarsState())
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

    private fun add(frame: AcarsFrame) {
        mutableState.update { st -> st.copy(frames = (listOf(frame) + st.frames).take(MAX_FRAMES)) }
    }

    private inner class Capture : Thread() {
        @Volatile var stopped = false
        @Volatile private var source: AudioSource? = null

        init { name = "ACARS audio capture" }

        fun interruptInput() { runCatching { source?.stop() } }

        override fun run() {
            val input = try { sourceFactory() } catch (_: Exception) {
                mutableState.update { it.copy(listening = false, error = "Audio input is unavailable.") }
                return
            }
            source = input
            val decoder = AcarsDecoder(12_000)
            val found: (AcarsFrame) -> Unit = { frame -> add(frame) }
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
                        decoder.feedSample(s, found)
                    }
                }
            } catch (e: NoSupportedRate) {
                if (!stopped) mutableState.update { it.copy(listening = false, error = e.message) }
            } catch (_: Exception) {
                if (!stopped) mutableState.update { it.copy(error = "Audio input is unavailable.") }
            } finally {
                // A held copy goes out when the audio ends; only this thread touches the decoder.
                try {
                    decoder.finish(found)
                } finally {
                    runCatching { input.close() }
                    source = null
                    mutableState.update { it.copy(listening = false) }
                }
            }
        }
    }

    companion object {
        /** The screen keeps the newest frames. */
        private const val MAX_FRAMES = 50
    }

    private class NoSupportedRate :
        IllegalStateException("This input supports neither 48000 Hz nor 44100 Hz.")
}
