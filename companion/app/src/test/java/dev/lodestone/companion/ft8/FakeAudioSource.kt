// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.FrameClock
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

internal class FakeClock(@Volatile var timeMs: Long = 60_000L) : Clock {
    override fun nowMs() = timeMs
}

internal class FakeAudioSource(
    private val clock: FakeClock,
    private val initialMs: Long = clock.nowMs(),
    private val sample: (Int) -> Short = { 0 },
    private val rate: Int = 48_000,
    /** Wall-clock milliseconds per audio millisecond: 1.02 is an audio clock 2 % slow. */
    private val drift: Double = 1.0,
) : AudioSource {
    private val permits = Semaphore(0)
    private var frames = 0
    @Volatile private var stopped = false
    val stops = AtomicInteger()
    val closes = AtomicInteger()

    override fun start(rateHz: Int) {
        check(rateHz == rate) { "Unsupported fake input rate." }
    }

    fun advance(chunks: Int) = permits.release(chunks)

    override fun read(into: ShortArray): Int {
        permits.acquire()
        if (stopped) return -1
        for (i in into.indices) into[i] = sample(frames + i)
        frames += into.size
        clock.timeMs = initialMs + (frames * 1000L / rate * drift).toLong() + stallMs
        return into.size
    }

    @Volatile var stallMs = 0L

    override fun routedName() = "Fake input"
    override fun frameClock(framesRead: Long): FrameClock =
        FrameClock(framesRead, (initialMs * 1_000 + framesRead * 1_000_000L / rate) * 1_000,
            clock.nowMs() * 1_000_000)

    override fun stop() {
        stopped = true
        stops.incrementAndGet()
        permits.release()
    }

    override fun close() {
        closes.incrementAndGet()
    }
}
