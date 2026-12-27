// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.pocsag

import dev.lodestone.companion.ft8.FakeAudioSource
import dev.lodestone.companion.ft8.FakeClock
import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.FrameClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PocsagControllerTest {
    /** A driver that accepts only the rate it was built for, so the other one is rejected. */
    private fun inputAt(rate: Int) = FakeAudioSource(FakeClock(), rate = rate)

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private fun inputWithOpenPage(onEnd: () -> Int): AudioSource {
        val samples = fixtureSamples(javaClass.getResourceAsStream("/pocsag/test-1200.wav")!!.readBytes())
        return object : AudioSource by inputAt(48_000) {
            var frame = 0
            override fun read(into: ShortArray): Int {
                // Stop inside the last message word, before the idle word at bit 1376.
                val count = minOf(into.size, 1360 * 40 - frame)
                if (count == 0) return onEnd()
                for (i in 0 until count) into[i] = samples[frame++ / 4]
                return count
            }
        }
    }

    @Test fun inputLossFinishesTheOpenPageOnce() {
        val controller = PocsagController({ inputWithOpenPage { -1 } })
        try {
            controller.startListening()
            await("input loss") { !controller.state.value.listening }
            val state = controller.state.value
            assertEquals("Audio input stopped.", state.error)
            assertTrue(state.pages.single().alpha.startsWith("LODESTONE"))
            controller.stopListening()
            assertEquals(state.pages, controller.state.value.pages)
        } finally {
            controller.close()
        }
    }

    @Test fun stoppingWithAStalledReadFinishesThePageAfterTheReadReturns() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val input = inputWithOpenPage {
            reading.countDown()
            release.await()
            -1
        }
        val controller = PocsagController({ input })
        try {
            controller.startListening()
            assertTrue("capture reached its stalled read", reading.await(5, TimeUnit.SECONDS))
            controller.stopListening()
            assertTrue("the caller must not flush the capture's page", controller.state.value.pages.isEmpty())

            release.countDown()
            await("the capture to finish its open page") { controller.state.value.pages.isNotEmpty() }
            controller.stopListening()
            assertTrue(controller.state.value.pages.single().alpha.startsWith("LODESTONE"))
            assertEquals(null, controller.state.value.error)
        } finally {
            release.countDown()
            controller.close()
        }
    }

    @Test fun fallsBackTo44kWhenTheDeviceRejects48k() {
        val input = inputAt(44_100)
        val controller = PocsagController({ input }) { 0L }
        try {
            controller.startListening()
            await("44.1 kHz") { controller.state.value.rateHz == 44_100 }
            assertEquals("Fake input", controller.state.value.inputName)
        } finally {
            controller.close()
        }
    }

    @Test fun namesBothRatesWhenTheDeviceRejectsBoth() {
        val input = inputAt(8_000)
        val controller = PocsagController({ input }) { 0L }
        try {
            controller.startListening()
            await("the rate error") { controller.state.value.error != null }
            val error = controller.state.value.error!!
            assertTrue("the error names 48 kHz: $error", error.contains("48000"))
            assertTrue("the error names 44.1 kHz: $error", error.contains("44100"))
            assertTrue("not listening", !controller.state.value.listening)
        } finally {
            controller.close()
        }
    }

    @Test fun doesNotStartASecondCaptureWhileTheFirstStillDrains() {
        val made = AtomicInteger()
        val wedged = WedgedSource()
        val controller = PocsagController({ made.incrementAndGet(); wedged }) { 0L }
        try {
            controller.startListening()
            await("the first read") { wedged.reads.get() >= 1 }
            controller.stopListening()
            controller.startListening()
            assertEquals("one capture only", 1, made.get())
        } finally {
            wedged.unblock()
            controller.close()
        }
    }

    /**
     * A driver whose `read` never returns on its own and whose `stop` cannot unblock it, the way a
     * device that wedges in the middle of a transfer does.
     */
    private class WedgedSource : AudioSource {
        val reads = AtomicInteger()
        private val release = CountDownLatch(1)

        override fun start(rateHz: Int) {
            check(rateHz == 48_000) { "only 48 kHz" }
        }

        override fun read(into: ShortArray): Int {
            reads.incrementAndGet()
            release.await()
            return -1
        }

        override fun routedName() = "Wedged input"
        override fun frameClock(framesRead: Long) = FrameClock(framesRead, 0L, 0L)
        override fun stop() {}
        override fun close() {}
        fun unblock() = release.countDown()
    }
}
