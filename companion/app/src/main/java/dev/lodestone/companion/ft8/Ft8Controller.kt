// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.Resampler
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

data class Ft8Row(val slotStartMs: Long, val decoded: Decoded)

data class Ft8State(
    val listening: Boolean = false,
    val mode: Ft8Mode = Ft8Mode.Ft8,
    val inputName: String? = null,
    val rateHz: Int? = null,
    val levelDbfs: Double? = null,
    val countdownMillis: Long = 0,
    val waitingForNextSlot: Boolean = false,
    val rows: List<Ft8Row> = emptyList(),
    val skippedSlots: Int = 0,
    val medianDtSeconds: Double? = null,
    val clockWarning: String? = null,
    val levelWarning: String? = null,
    val error: String? = null,
    val permissionDenied: Boolean = false,
    val permissionPermanentlyDenied: Boolean = false,
)

class Ft8Controller(
    private val scope: CoroutineScope,
    private val sourceFactory: () -> AudioSource,
    private val clock: Clock = SystemClock,
    decode: ((FloatArray, Ft8Mode) -> List<Decoded>)? = null,
) : AutoCloseable {
    private val decoder = Ft8Decoder()
    private val decode = decode ?: decoder::decode
    private val lock = Any()
    private val mutableState = MutableStateFlow(Ft8State())
    val state = mutableState.asStateFlow()
    private val recentOffsets = ArrayDeque<Double>(5)
    private var capture: Capture? = null
    private var decodeJob: Job? = null
    private var closed = false

    /** A transmit result for the screen (M16 slice 3): null clears it. */
    fun setStatus(message: String?) {
        synchronized(lock) { mutableState.value = mutableState.value.copy(error = message) }
    }

    fun setMode(mode: Ft8Mode) {
        val restart = synchronized(lock) {
            if (mode == state.value.mode) return
            state.value.listening
        }
        stopListening()
        synchronized(lock) {
            recentOffsets.clear()
            mutableState.value = state.value.copy(mode = mode, rows = emptyList(), skippedSlots = 0,
                medianDtSeconds = null, clockWarning = null, levelWarning = null)
        }
        if (restart) startListening()
    }

    fun onPermission(granted: Boolean, permanent: Boolean) {
        if (!granted) stopListening()
        synchronized(lock) {
            mutableState.value = state.value.copy(permissionDenied = !granted,
                permissionPermanentlyDenied = !granted && permanent)
        }
        if (granted) startListening()
    }

    fun startListening() {
        synchronized(lock) {
            if (closed || state.value.listening || state.value.permissionPermanentlyDenied) return
            if (capture?.thread?.isAlive == true) {
                mutableState.value = state.value.copy(error = "Audio input is still stopping.")
                return
            }
            decoder.reset()
            recentOffsets.clear()
            mutableState.value = state.value.copy(listening = true, inputName = null, rateHz = null,
                countdownMillis = 0, levelDbfs = null, waitingForNextSlot = false, skippedSlots = 0,
                medianDtSeconds = null, clockWarning = null, levelWarning = null, error = null, permissionDenied = false)
            Capture(state.value.mode).also {
                capture = it
                it.thread.start()
            }
        }
    }

    fun stopListening() {
        val active = synchronized(lock) {
            mutableState.value = state.value.copy(listening = false, waitingForNextSlot = false, countdownMillis = 0)
            capture?.takeUnless { it.stopped }?.also { it.stopped = true }
        } ?: return
        active.interruptInput()
        if (Thread.currentThread() != active.thread) active.thread.join(1_000)
    }

    /** Wait until the stopped capture has really released its audio source. */
    fun awaitRelease(timeoutMs: Long): Boolean {
        val active = capture ?: return true
        return active.releaseLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Refuse to start (a visible message) when the microphone is still held. */
    fun failStart(message: String) {
        synchronized(lock) { mutableState.value = state.value.copy(listening = false, error = message) }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        stopListening()
    }

    private inner class Capture(private val mode: Ft8Mode) {
        @Volatile var stopped = false
        @Volatile private var source: AudioSource? = null
        /** Counts down once the audio source is closed, so a handoff can wait for the release. */
        val releaseLatch = CountDownLatch(1)
        val thread = Thread({ run() }, "FT8 audio capture")

        fun interruptInput() {
            runCatching { source?.stop() }
        }

        private fun run() {
            try {
                val input = sourceFactory()
                source = input
                if (stopped) return
                val rate = open(input)
                captureFrames(input, rate)
            } catch (_: SecurityException) {
                publish { it.copy(listening = false, permissionDenied = true) }
            } catch (_: Exception) {
                publish { it.copy(error = "Audio input is unavailable.") }
            } finally {
                runCatching { source?.close() }
                source = null
                releaseLatch.countDown()
                synchronized(lock) {
                    if (capture === this) {
                        capture = null
                        mutableState.value = state.value.copy(listening = false, waitingForNextSlot = false,
                            countdownMillis = 0)
                    }
                }
            }
        }

        private fun open(input: AudioSource): Int {
            try {
                input.start(48_000)
                return 48_000
            } catch (failed: IllegalStateException) {
                if (stopped) throw failed
                input.start(44_100)
                return 44_100
            }
        }

        private fun captureFrames(input: AudioSource, rate: Int) {
            val buffer = ShortArray(rate / 50)
            val resampler = Resampler(rate)
            val levels = InputLevels()
            var scheduler: SlotScheduler? = null
            var framesRead = 0L
            var wallMinusMonoMs = 0.0
            var publishedName: String? = null
            var publishedWaiting: Boolean? = null
            var publishedCountdown = -1L
            while (!stopped) {
                val count = input.read(buffer)
                if (count < 0) {
                    if (!stopped) publish { it.copy(error = "Audio input stopped.") }
                    return
                }
                if (count == 0) continue
                framesRead += count
                val stamp = input.frameClock(framesRead)
                val slots = scheduler ?: run {
                    val firstFrameMs = clock.nowMs() - (stamp.nowNanos - stamp.frameTimeNanos) / 1_000_000.0 -
                        stamp.framePosition * 1000.0 / rate
                    // Fixed offset between the phone clock and the monotonic clock, taken once: a later
                    // clock step must not move the slot grid.
                    wallMinusMonoMs = clock.nowMs() - stamp.nowNanos / 1_000_000.0
                    SlotScheduler(mode, firstFrameMs).also { scheduler = it }
                }
                val streamMs = stamp.nowNanos / 1_000_000.0 + wallMinusMonoMs
                levels.add(buffer, count)
                resampler.feed(buffer, count) { sample ->
                    slots.accept(sample) { slotStart, audio ->
                        // Re-anchor every new slot to the grid, so audio-clock drift stays bounded to one
                        // slot instead of moving every later slot and reading as a phone clock error.
                        slots.realign(streamMs)
                        publish { it.copy(levelDbfs = levels.rmsDbfs, levelWarning = levels.warning) }
                        levels.clear()
                        decodeSlot(slotStart, audio)
                    }
                }
                // About 50 reads a second would republish the whole app state for a countdown. Publish
                // only when a visible field changes: 200 ms countdown steps, the input name or the phase,
                // and every step inside the last 200 ms so the countdown still ends precisely.
                val name = input.routedName()
                val waiting = slots.waitingForNextSlot
                val countdown = slots.countdownMillis
                if (name != publishedName || waiting != publishedWaiting || countdown / 200 != publishedCountdown ||
                    countdown < 200) {
                    publishedName = name
                    publishedWaiting = waiting
                    publishedCountdown = countdown / 200
                    publish { it.copy(inputName = name, rateHz = rate, waitingForNextSlot = waiting,
                        countdownMillis = countdown) }
                }
            }
        }

        private fun publish(change: (Ft8State) -> Ft8State) {
            synchronized(lock) {
                if (capture === this && !stopped && !closed) mutableState.value = change(state.value)
            }
        }

        private fun decodeSlot(slotStart: Long, audio: FloatArray) {
            synchronized(lock) {
                if (stopped || closed || capture !== this) return
                if (decodeJob?.isCompleted == false) {
                    mutableState.value = state.value.copy(skippedSlots = state.value.skippedSlots + 1)
                    return
                }
                decodeJob = scope.launch(Dispatchers.Default) {
                    val result = runCatching { decode(audio, mode) }
                    publish {
                        result.fold(
                            onSuccess = { decoded ->
                                val rows = decoded.map { row -> Ft8Row(slotStart, row) }
                                val offset = updateMedian(decoded)
                                val warning = offset?.takeIf { value -> abs(value) > if (mode == Ft8Mode.Ft8) .5 else .3 }
                                it.copy(rows = (rows + it.rows).take(500), medianDtSeconds = offset,
                                    clockWarning = warning?.let { value ->
                                        String.format(Locale.US,
                                            "Your phone clock may be off by about %.1f s. Turn on automatic date and time.", abs(value))
                                    })
                            },
                            onFailure = { _ -> it.copy(error = "Could not decode audio.") },
                        )
                    }
                }
            }
        }
    }

    private fun updateMedian(decoded: List<Decoded>): Double? {
        if (decoded.size >= 3) {
            if (recentOffsets.size == 5) recentOffsets.removeFirst()
            recentOffsets.addLast(decoded.map { it.dtSeconds }.median())
        }
        return recentOffsets.takeIf { it.isNotEmpty() }?.toList()?.median()
    }

    private fun List<Double>.median(): Double {
        val values = sorted()
        return (values[(values.size - 1) / 2] + values[values.size / 2]) / 2
    }
}

private class InputLevels {
    private var peak = 0.0
    private var squares = 0.0
    private var frames = 0

    val rmsDbfs: Double get() = dbfs(if (frames == 0) 0.0 else sqrt(squares / frames))
    val warning: String? get() = when {
        dbfs(peak) < -60 -> "No audio. Check the volume and the cable."
        dbfs(peak) >= -1 -> "Input is clipping. Lower the radio volume."
        else -> null
    }

    fun add(input: ShortArray, count: Int) {
        for (i in 0 until count) {
            val sample = input[i] / 32768.0
            peak = maxOf(peak, abs(sample))
            squares += sample * sample
        }
        frames += count
    }

    fun clear() {
        peak = 0.0
        squares = 0.0
        frames = 0
    }

    private fun dbfs(amplitude: Double) = if (amplitude == 0.0) -120.0 else 20 * log10(amplitude)
}
