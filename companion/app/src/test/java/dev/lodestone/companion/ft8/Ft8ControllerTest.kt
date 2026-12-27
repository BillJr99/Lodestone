// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ft8ControllerTest {
    @Test fun decodesOneSlotAtItsEnd() {
        val clock = FakeClock()
        val pcm = upsample48k(readFixtureAudio(ft8Resource("191111_110130.wav")).samples)
        val input = FakeAudioSource(clock, sample = { pcm.getOrElse(it) { 0 } })
        using(clock, { input }) { controller ->
            controller.startListening()
            input.advance(749)
            await { controller.state.value.countdownMillis == 20L }
            assertTrue(controller.state.value.rows.isEmpty())
            input.advance(1)
            await { controller.state.value.rows.isNotEmpty() }
            val rows = controller.state.value.rows
            assertTrue(rows.any { it.decoded.text == "CQ TA6CQ KN70" })
            assertTrue(rows.all { it.slotStartMs == 60_000L })
            val utc = DateTimeFormatter.ofPattern("HHmmss").withZone(ZoneOffset.UTC)
            assertEquals("000100", utc.format(Instant.ofEpochMilli(rows.first().slotStartMs)))
        }
    }

    @Test fun midSlotStartWaitsForNextSlot() {
        val clock = FakeClock(60_400)
        val input = FakeAudioSource(clock)
        using(clock, { input }, ::accurate) { controller ->
            controller.startListening()
            input.advance(1)
            await { controller.state.value.waitingForNextSlot }
            input.advance(729)
            await { !controller.state.value.waitingForNextSlot }
            assertTrue(controller.state.value.rows.isEmpty())
            input.advance(750)
            await { controller.state.value.rows.isNotEmpty() }
            assertEquals(75_000L, controller.state.value.rows.first().slotStartMs)
        }
    }

    @Test fun stalledReadDoesNotMoveSlotEdges() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        using(clock, { input }, ::accurate) { controller ->
            controller.startListening()
            input.advance(1)
            await { controller.state.value.rateHz == 48_000 }
            input.stallMs = 8_000
            input.advance(749)
            await { controller.state.value.rows.isNotEmpty() }
            assertEquals(60_000L, controller.state.value.rows.first().slotStartMs)
            assertTrue(clock.timeMs >= 83_000L)
        }
    }

    @Test fun busyDecoderSkipsNextSlot() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decoder: (FloatArray, Ft8Mode) -> List<Decoded> = { audio, mode ->
            started.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            accurate(audio, mode)
        }
        try {
            using(clock, { input }, decoder) { controller ->
                controller.startListening()
                input.advance(750)
                assertTrue(started.await(6, TimeUnit.SECONDS))
                input.advance(750)
                await { controller.state.value.skippedSlots == 1 }
                release.countDown()
                await { controller.state.value.rows.isNotEmpty() }
                assertEquals(1, controller.state.value.skippedSlots)
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun stopReleasesSource() {
        val clock = FakeClock()
        val first = FakeAudioSource(clock)
        val second = FakeAudioSource(clock)
        val third = FakeAudioSource(clock)
        val inputs = listOf(first, second, third).iterator()
        using(clock, inputs::next, ::accurate) { controller ->
            controller.startListening()
            first.advance(1)
            await { controller.state.value.rateHz != null }
            controller.setMode(Ft8Mode.Ft4)
            assertEquals(1, first.stops.get())
            assertEquals(1, first.closes.get())
            second.advance(1)
            await { controller.state.value.rateHz != null }
            controller.stopListening()
            assertEquals(1, second.stops.get())
            assertEquals(1, second.closes.get())
            controller.startListening()
            third.advance(1)
            await { controller.state.value.rateHz != null }
            controller.close()
            assertEquals(1, third.stops.get())
            assertEquals(1, third.closes.get())
        }
    }

    @Test fun clockWarningAfterOffsetSlots() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        var offset = 0.9
        using(clock, { input }, { _, mode -> decoded(mode, offset) }) { controller ->
            controller.startListening()
            repeat(5) { index ->
                input.advance(750)
                await { controller.state.value.rows.size >= (index + 1) * 3 }
            }
            assertNotNull(controller.state.value.clockWarning)
            offset = 0.1
            repeat(5) { index ->
                input.advance(750)
                await { controller.state.value.rows.size >= (index + 6) * 3 }
            }
            assertNull(controller.state.value.clockWarning)
        }
    }

    @Test fun accurateClockRawTimeGivesNoWarning() {
        for (mode in Ft8Mode.entries) {
            val clock = FakeClock()
            val input = FakeAudioSource(clock)
            using(clock, { input }, ::accurate) { controller ->
                controller.setMode(mode)
                controller.startListening()
                repeat(5) { index ->
                    input.advance((mode.slotMillis / 20).toInt())
                    await { controller.state.value.rows.size >= (index + 1) * 3 }
                }
                assertTrue(abs(controller.state.value.medianDtSeconds!!) < 1e-8)
                assertNull(controller.state.value.clockWarning)
            }
        }
    }

    @Test fun rawTimeNotUsedForWarning() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        using(clock, { input }, { _, mode -> decoded(mode, .70) }) { controller ->
            controller.startListening()
            input.advance(750)
            await { controller.state.value.clockWarning != null }
            assertEquals(.70, controller.state.value.medianDtSeconds!!, 1e-8)
            assertEquals(1.36, controller.state.value.rows.first().decoded.rawTimeSec, 1e-8)
        }
    }

    @Test fun silenceAndClippingMessages() {
        for ((sample, message) in listOf(
            0.toShort() to "No audio. Check the volume and the cable.",
            Short.MIN_VALUE to "Input is clipping. Lower the radio volume.",
        )) {
            val clock = FakeClock()
            val input = FakeAudioSource(clock, sample = { sample }, rate = 44_100)
            using(clock, { input }, ::accurate) { controller ->
                controller.startListening()
                input.advance(750)
                await { controller.state.value.levelWarning != null }
                assertEquals(message, controller.state.value.levelWarning)
                assertEquals(44_100, controller.state.value.rateHz)
            }
        }
    }

    @Test fun sourceFailureShowsError() {
        val clock = FakeClock()
        using(clock, { throw IllegalStateException("Fake input failed") }) { controller ->
            controller.startListening()
            await { !controller.state.value.listening }
            assertEquals("Audio input is unavailable.", controller.state.value.error)
        }
    }

    @Test fun readsDoNotRepublishTheWholeStateFiftyTimesASecond() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        using(clock, { input }, ::accurate) { controller ->
            // Observe on the thread emitting the state so a delayed consumer cannot
            // conflate the initial value and the updates under build-host load.
            val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
            val emissions = AtomicInteger()
            val observedAudio = CountDownLatch(1)
            val job = scope.launch {
                controller.state.collect { state ->
                    emissions.incrementAndGet()
                    if (state.countdownMillis in 1L..14_000L) observedAudio.countDown()
                }
            }
            try {
                controller.startListening()
                input.advance(55)
                assertTrue("the collector did not observe one second of audio", observedAudio.await(8, TimeUnit.SECONDS))
                val count = emissions.get()
                assertTrue("$count state emissions for about one second of audio", count in 2..15)
            } finally {
                job.cancel()
                scope.cancel()
            }
        }
    }

    @Test fun driftingAudioClockDoesNotAccumulateGridError() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock, drift = 1.02)
        using(clock, { input }, ::accurate) { controller ->
            controller.startListening()
            var completed = 0
            var best = Double.MAX_VALUE
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (completed < 4 && System.nanoTime() < deadline) {
                input.advance(1)
                if (controller.state.value.rows.size >= (completed + 1) * 3) completed += 1
                if (completed >= 3) {
                    val now = clock.timeMs
                    val next = (now / 15_000L + 1) * 15_000L
                    val error = abs(controller.state.value.countdownMillis - (next - now))
                    best = minOf(best, error.toDouble())
                }
                Thread.sleep(1)
            }
            assertEquals(4, completed)
            assertTrue("smallest countdown error $best ms", best <= 700)
        }
    }

    @Test fun memoryBound() {
        val clock = FakeClock()
        val input = FakeAudioSource(clock)
        val runtime = Runtime.getRuntime()
        fun heap(): Long {
            runtime.gc()
            return runtime.totalMemory() - runtime.freeMemory()
        }
        using(clock, { input }, ::accurate) { controller ->
            controller.setMode(Ft8Mode.Ft4)
            controller.startListening()
            val before = heap()
            repeat(20) { index ->
                input.advance(375)
                await { controller.state.value.rows.size >= (index + 1) * 3 }
            }
            assertTrue(heap() - before < 32L * 1024 * 1024)
        }
    }

    private fun using(
        clock: Clock,
        source: () -> FakeAudioSource,
        decode: ((FloatArray, Ft8Mode) -> List<Decoded>)? = null,
        run: (Ft8Controller) -> Unit,
    ) {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val controller = Ft8Controller(scope, source, clock, decode)
        try {
            run(controller)
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    private fun await(ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!ready() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("Timed out waiting for capture or decoder", ready())
    }

    private fun accurate(audio: FloatArray, mode: Ft8Mode): List<Decoded> {
        check(audio.size == (mode.slotMillis * 12).toInt())
        return decoded(mode, 0.0)
    }

    private fun decoded(mode: Ft8Mode, offset: Double): List<Decoded> =
        List(3) { index -> Decoded("TEST $index", 1500.0 + index, .5 + mode.symbolPeriod + offset, offset, 10.0, 20) }
}
