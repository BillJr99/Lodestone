// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
// Receive-only RAD950 audio capture for the Companion app. The phone hears the radio's speaker
// through its microphone or a USB-C audio adapter; nothing is recorded or stored.
package dev.lodestone.companion.rad950

import dev.lodestone.companion.ft8.Clock
import dev.lodestone.companion.ft8.SystemClock
import dev.lodestone.companion.ft8.audio.AudioSource
import kotlin.math.abs
import kotlin.math.roundToLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class Rad950Row(val slotStartMs: Long, val frame: Rad950Frame)

data class Rad950State(
    val listening: Boolean = false,
    val mode: Rad950Mode = Rad950Mode.Slot10s,
    val inputName: String? = null,
    val rateHz: Int? = null,
    val levelDbfs: Double? = null,
    val rows: List<Rad950Row> = emptyList(),
    val skippedSlots: Int = 0,
    val clockWarning: String? = null,
    val levelWarning: String? = null,
    val error: String? = null,
    val permissionDenied: Boolean = false,
    val permissionPermanentlyDenied: Boolean = false,
)

/**
 * Collects 24 kHz mono audio, cuts it on the UTC 10 s RAD950 slot grid, and decodes each slot.
 * Timing comes from the phone's own UTC clock (automatic date and time); the radio's NMEA anchor
 * is not used. The radio must be in USB/SSB mode with the SSB patch for the phone to hear the
 * RAD950 audio at all.
 */
class Rad950Controller(
    private val scope: CoroutineScope,
    private val sourceFactory: () -> AudioSource,
    private val clock: Clock = SystemClock,
    decode: ((ShortArray, Long, Rad950Mode) -> List<Rad950Frame>)? = null,
) : AutoCloseable {
    private val decoder = Rad950Decoder()
    private val decode = decode ?: { samples, slotUtcS, mode -> decoder.decodeSlot(samples, slotUtcS, mode) }
    private val lock = Any()
    private val mutableState = MutableStateFlow(Rad950State())
    val state = mutableState.asStateFlow()
    private var capture: Capture? = null
    private var decodeJob: Job? = null
    private var closed = false

    fun setMode(mode: Rad950Mode) {
        val restart = synchronized(lock) {
            if (mode == state.value.mode) return
            state.value.listening
        }
        stopListening()
        synchronized(lock) {
            mutableState.value = state.value.copy(mode = mode, rows = emptyList(), skippedSlots = 0,
                clockWarning = null, levelWarning = null)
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
            mutableState.value = state.value.copy(listening = true, inputName = null, rateHz = null,
                levelDbfs = null, clockWarning = null, levelWarning = null, skippedSlots = 0, error = null,
                permissionDenied = false)
            Capture(state.value.mode).also {
                capture = it
                it.thread.start()
            }
        }
    }

    fun stopListening() {
        val active = synchronized(lock) {
            mutableState.value = state.value.copy(listening = false)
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

    private inner class Capture(private val mode: Rad950Mode) {
        @Volatile var stopped = false
        @Volatile private var source: AudioSource? = null
        /** Counts down once the audio source is closed, so a handoff can wait for the release. */
        val releaseLatch = CountDownLatch(1)
        val thread = Thread({ run() }, "RAD950 audio capture")

        fun interruptInput() {
            runCatching { source?.stop() }
        }

        private fun run() {
            try {
                val input = sourceFactory()
                source = input
                if (stopped) return
                val rate = open(input)
                publish { it.copy(rateHz = rate, inputName = input.routedName()) }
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
                        mutableState.value = state.value.copy(listening = false)
                    }
                }
            }
        }

        private fun open(input: AudioSource): Int {
            try {
                input.start(INPUT_RATE_HZ)
                return INPUT_RATE_HZ
            } catch (failed: IllegalStateException) {
                if (stopped) throw failed
                input.start(48_000)
                return 48_000
            }
        }

        private fun captureFrames(input: AudioSource, rate: Int) {
            val buffer = ShortArray(rate / 50)
            val to24k = To24k(rate)
            val levels = InputLevels()
            var scheduler: Rad950SlotScheduler? = null
            var framesRead = 0L
            var wallMinusMonoMs = 0.0
            var publishedName: String? = null
            var publishedLevelWarning: String? = null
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
                    wallMinusMonoMs = clock.nowMs() - stamp.nowNanos / 1_000_000.0
                    Rad950SlotScheduler(10_000L, firstFrameMs).also { scheduler = it }
                }
                val streamMs = stamp.nowNanos / 1_000_000.0 + wallMinusMonoMs
                levels.add(buffer, count)
                to24k.feed(buffer, count) { sample ->
                    slots.accept(sample) { slotStart, audio ->
                        slots.realign(streamMs)
                        publish { it.copy(levelDbfs = levels.rmsDbfs, levelWarning = levels.warning) }
                        levels.clear()
                        decodeSlot(slotStart, audio)
                    }
                }
                val name = input.routedName()
                val levelWarning = levels.warning
                if (name != publishedName || levelWarning != publishedLevelWarning) {
                    publishedName = name
                    publishedLevelWarning = levelWarning
                    publish { it.copy(inputName = name, levelWarning = levelWarning) }
                }
            }
        }

        private fun decodeSlot(slotStartMs: Long, audio: ShortArray) {
            synchronized(lock) {
                if (stopped || closed || capture !== this) return
                if (decodeJob?.isCompleted == false) {
                    mutableState.value = state.value.copy(skippedSlots = state.value.skippedSlots + 1)
                    return
                }
                decodeJob = scope.launch(Dispatchers.Default) {
                    val result = runCatching { decode(audio, slotStartMs / 1_000L, mode) }
                    // Rethrow before publish: publish skips its callback once stopped, which would
                    // otherwise swallow the cancellation and let the decode job finish normally.
                    val failure = result.exceptionOrNull()
                    if (failure is CancellationException) throw failure
                    publish {
                        result.fold(
                            onSuccess = { frames ->
                                val rows = frames.map { f -> Rad950Row(slotStartMs, f) }
                                it.copy(rows = (rows + it.rows).take(200))
                            },
                            onFailure = { e ->
                                if (e is CancellationException) throw e
                                it.copy(error = "Could not decode audio.")
                            },
                        )
                    }
                }
            }
        }

        private fun publish(change: (Rad950State) -> Rad950State) {
            synchronized(lock) {
                if (capture === this && !stopped && !closed) mutableState.value = change(state.value)
            }
        }
    }

    private class To24k(rate: Int) {
        private val decimator = if (rate == 48_000) Decimator(lowpassTaps(2500.0 / 48_000.0)) else null

        fun feed(samples: ShortArray, count: Int, out: (Short) -> Unit) {
            if (decimator == null) {
                for (i in 0 until count) out(samples[i])
            } else {
                for (i in 0 until count) {
                    decimator.push(samples[i].toInt(), 2)?.let { out(it.toShort()) }
                }
            }
        }
    }
}

/** Cuts 24 kHz audio into UTC 10 s slots, re-anchoring each slot to the phone clock. */
internal class Rad950SlotScheduler(private val periodMs: Long, firstFrameMs: Double) {
    private val slotSamples = (periodMs * INPUT_RATE_HZ / 1000).toInt()
    var slotStartMs = Math.floorDiv(firstFrameMs.toLong(), periodMs) * periodMs
        private set
    private var offset = ((firstFrameMs - slotStartMs) * INPUT_RATE_HZ / 1000).roundToLong().toInt()
        .coerceIn(0, slotSamples - 1)
    private var slot: ShortArray? = if (firstFrameMs - slotStartMs > 3_000) null else ShortArray(slotSamples)
    var waitingForNextSlot = slot == null
        private set

    fun accept(sample: Short, complete: (Long, ShortArray) -> Unit) {
        // A first frame more than 3 s into a slot leaves slot null: drop that partial slot
        // (the offset still advances) and start the next one, as the FT8 scheduler does.
        val s = slot
        if (s != null) s[offset] = sample
        offset++
        if (offset == slotSamples) {
            slot = ShortArray(slotSamples)
            offset = 0
            val start = slotStartMs
            slotStartMs += periodMs
            waitingForNextSlot = false
            if (s != null) complete(start, s)
        }
    }

    fun realign(streamMs: Double) {
        if (slot == null) return
        val ideal = Math.floorDiv(streamMs.toLong(), periodMs) * periodMs
        val delta = streamMs - ideal
        if (abs(delta) > 2_000) return
        slotStartMs = ideal
        offset = (delta * INPUT_RATE_HZ / 1000).roundToLong().toInt().coerceIn(0, slotSamples - 1)
        waitingForNextSlot = false
    }
}

private class InputLevels {
    private var peak = 0.0
    private var squares = 0.0
    private var frames = 0

    val rmsDbfs: Double get() = dbfs(if (frames == 0) 0.0 else kotlin.math.sqrt(squares / frames))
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

    private fun dbfs(amplitude: Double) = if (amplitude == 0.0) -120.0 else 20 * kotlin.math.log10(amplitude)
}
