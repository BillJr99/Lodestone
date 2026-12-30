// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rtty

import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.Resampler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.jvm.Volatile

/** One decoded line of RTTY text as the screen shows it. */
data class RttyLine(
    val text: String,
    val chars: Int,
    val atMs: Long,
)

/** The RTTY screen's state. The lines stay in memory; nothing is written to storage. */
data class RttyState(
    val listening: Boolean = false,
    val inputName: String? = null,
    val rateHz: Int? = null,
    val reverse: Boolean = false,
    val lines: List<RttyLine> = emptyList(),
    val chars: Int = 0,
    val error: String? = null,
    val permissionDenied: Boolean = false,
    val permissionPermanentlyDenied: Boolean = false,
)

/**
 * Reads receiver audio, resamples it to the decoder's rate and feeds [RttyDecoder]. Receive only: the
 * audio is never stored, and the decoded lines stay in memory for this session.
 */
class RttyController(
    private val sourceFactory: () -> AudioSource,
    private val reverse: (() -> Boolean)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val lock = Any()
    private val mutableState = MutableStateFlow(RttyState())
    val state = mutableState.asStateFlow()
    @Volatile private var capture: Capture? = null

    /** Set by [close]; a closed controller refuses to start and keeps its decoder dropped. */
    @Volatile private var closed = false

    /** The decoder built for the last listen, and the reverse setting it was built with. */
    @Volatile private var decoder: RttyDecoder? = null
    @Volatile private var decoderReverse: Boolean? = null

    /**
     * The decoder for a listen, rebuilt when the reverse setting changed since the last build or when
     * the last listen stopped, so a toggle during a running listen takes effect at the next start
     * (the running capture keeps its copy) and no shift carries into the next listen.
     */
    fun decoderForListen(): RttyDecoder {
        val wanted = (reverse?.invoke() ?: mutableState.value.reverse)
        synchronized(lock) {
            val current = decoder
            if (current == null || decoderReverse != wanted) {
                val fresh = RttyDecoder(DECODE_RATE, RttyConfig(), wanted)
                decoder = fresh
                decoderReverse = wanted
                return fresh
            }
            return current
        }
    }

    fun setReverse(enabled: Boolean) = synchronized(lock) {
        if (!closed && !mutableState.value.listening) mutableState.update { it.copy(reverse = enabled) }
    }

    fun startListening() {
        synchronized(lock) {
            if (closed || mutableState.value.permissionPermanentlyDenied) return
            if (capture?.isAlive == true) {
                mutableState.update { it.copy(error = "Audio input is still stopping.") }
                return
            }
            mutableState.update { it.copy(listening = true, error = null, permissionDenied = false) }
            Capture().also { capture = it; it.start() }
        }
    }

    fun stopListening() {
        val active = synchronized(lock) {
            val c = capture ?: return
            c.stopped = true
            c
        }
        active.interruptInput()
        if (Thread.currentThread() != active) active.join(1_000)
        synchronized(lock) {
            if (capture !== active) return
            if (!active.isAlive) capture = null
            // A stopped listen never reuses its decoder: the next start builds fresh in
            // letters, so a FIGS shift at the end of one listen cannot leak into the next.
            decoder = null
            decoderReverse = null
            mutableState.update { it.copy(listening = false, inputName = null, rateHz = null) }
        }
    }

    /** Wait until the stopped capture has really released its audio source. */
    fun awaitRelease(timeoutMs: Long): Boolean {
        val active = capture ?: return true
        return active.releaseLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Refuse to start, with a visible message, when the microphone is still held. */
    fun failStart(message: String) {
        synchronized(lock) { mutableState.update { it.copy(listening = false, error = message) } }
    }

    fun onPermission(granted: Boolean, permanent: Boolean) {
        if (!granted) stopListening()
        synchronized(lock) {
            mutableState.update {
                it.copy(permissionDenied = !granted, permissionPermanentlyDenied = !granted && permanent)
            }
        }
        if (granted) startListening()
    }

    override fun close() {
        synchronized(lock) { closed = true }
        stopListening()
    }

    private fun add(line: RttyLine) {
        mutableState.update { st ->
            st.copy(lines = (listOf(line) + st.lines).take(MAX_LINES), chars = st.chars + line.chars)
        }
    }

    private inner class Capture : Thread() {
        @Volatile var stopped = false
        @Volatile private var source: AudioSource? = null
        /** Counts down once the audio source is closed, on success and on every error path. */
        val releaseLatch = CountDownLatch(1)

        init { name = "RTTY audio capture" }

        fun interruptInput() { runCatching { source?.stop() } }

        override fun run() {
            var input: AudioSource? = null
            try {
                val opened = try {
                    sourceFactory()
                } catch (_: SecurityException) {
                    if (!stopped) mutableState.update {
                        it.copy(listening = false, permissionDenied = true)
                    }
                    return
                } catch (_: Exception) {
                    if (!stopped) mutableState.update {
                        it.copy(listening = false, error = "Audio input is unavailable.")
                    }
                    return
                }
                input = opened
                source = opened
                val decoder = decoderForListen()
                val found: (RttyChar) -> Unit = { character ->
                    line.append(character.text)
                    chars++
                    if (character.text == '\n' || line.length >= LINE_MAX) {
                        val text = line.toString().trimEnd('\r')
                        line.setLength(0)
                        add(RttyLine(text, chars, clock()))
                        chars = 0
                    }
                }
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
                    mutableState.update { it.copy(inputName = input.routedName(), rateHz = rate, reverse = (reverse?.invoke() ?: mutableState.value.reverse)) }
                    val buffer = ShortArray(rate / 50)
                    val resampler = Resampler(rate)
                    val decoded = ShortArray(DECODE_RATE / 50)
                    while (!stopped) {
                        val count = input.read(buffer)
                        if (stopped) return
                        if (count < 0) {
                            if (!stopped) mutableState.update { it.copy(error = "Audio input stopped.") }
                            return
                        }
                        if (count == 0) {
                            Thread.sleep(5)
                            continue
                        }
                        var at = 0
                        resampler.feed(buffer, count) { sample ->
                            decoded[at++] = (sample * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                        }
                        if (at > 0) decoder.push(decoded.copyOf(at)) { found(it) }
                    }
                } catch (_: SecurityException) {
                    if (!stopped) mutableState.update { it.copy(permissionDenied = true) }
                } catch (e: NoSupportedRate) {
                    if (!stopped) mutableState.update { it.copy(listening = false, error = e.message) }
                } catch (_: Exception) {
                    if (!stopped) mutableState.update { it.copy(error = "Audio input is unavailable.") }
                } finally {
                    decoder.finish { found(it) }
                    if (line.isNotEmpty()) {
                        val text = line.toString().trimEnd('\r')
                        line.setLength(0)
                        add(RttyLine(text, chars, clock()))
                        chars = 0
                    }
                }
            } finally {
                runCatching { input?.close() }
                source = null
                synchronized(lock) {
                    decoder = null
                    decoderReverse = null
                    mutableState.update { it.copy(listening = false, inputName = null, rateHz = null) }
                    capture = null
                    releaseLatch.countDown()
                }
            }
        }

        private val line = StringBuilder()
        private var chars = 0
    }

    private class NoSupportedRate : IllegalStateException("No supported input rate: 48000 or 44100 Hz.")

    companion object {
        /** The decoder's rate: the resampler's 12 kHz output. */
        const val DECODE_RATE = 12_000

        /** A line is flushed at this many characters even without a line feed. */
        const val LINE_MAX = 80

        /** The most lines kept in memory. */
        const val MAX_LINES = 100
    }
}
