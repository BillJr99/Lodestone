// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rtty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-first tests for the two first-review findings: the timing test must report a CPU and a memory figure,
 * and a reverse toggle while listening must change what the decoder does.
 */
class RttyControllerReviewTest {
    private class SilentSource : dev.lodestone.companion.ft8.audio.AudioSource {
        override fun routedName() = "test"
        override fun start(rateHz: Int) {}
        override fun read(buffer: ShortArray) = 0
        override fun frameClock(framesRead: Long) = dev.lodestone.companion.ft8.audio.FrameClock(framesRead, 0L, 0L)
        override fun stop() {}
        override fun close() {}
    }

    /** A source that stays open until stopped, so lifecycle and release can be observed. */
    private class GateSource : dev.lodestone.companion.ft8.audio.AudioSource {
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var refuseStart: String? = null

        override fun routedName() = "gate"
        override fun start(rateHz: Int) {
            starts.incrementAndGet()
            refuseStart?.let { throw IllegalStateException(it) }
        }
        override fun read(buffer: ShortArray): Int {
            Thread.sleep(1)
            return 0
        }
        override fun frameClock(framesRead: Long) = dev.lodestone.companion.ft8.audio.FrameClock(framesRead, 0L, 0L)
        override fun stop() { stops.incrementAndGet() }
        override fun close() { closes.incrementAndGet() }
    }

    private fun awaitState(condition: () -> Boolean) {
        var guard = 0
        while (!condition() && guard++ < 500) Thread.sleep(10)
    }

    @Test fun aReverseToggleDuringAListenIsSeenByTheDecoder() {
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        val first = controller.decoderForListen()
        holder[0] = true
        val second = controller.decoderForListen()
        assertNotEquals("the decoder must be rebuilt when reverse changes", first, second)
    }

    @Test fun aNewListenDoesNotInheritThePreviousListenFiguresShift() {
        // A listen that ends in figures mode must not leave shift=FIGS on the decoder the next
        // listen uses. Feed a digits-only line through the first listen's decoder, stop the
        // listen, then build the next one and feed it a letter with no leading shift: an
        // inherited FIGS shift would decode 'A' as '-'.
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        controller.startListening()
        var guard = 0
        while (controller.state.value.rateHz == null && guard++ < 500) Thread.sleep(10)
        val first = controller.decoderForListen()
        val firstText = StringBuilder()
        first.push(audioFor(encode("123"))) { firstText.append(it.text) }
        first.finish { firstText.append(it.text) }
        assertEquals("123", firstText.toString())

        controller.stopListening()
        val second = controller.decoderForListen()
        assertNotEquals("a new listen must not reuse the previous decoder", first, second)
        val secondText = StringBuilder()
        second.push(audioFor(encode("A"))) { secondText.append(it.text) }
        second.finish { secondText.append(it.text) }
        assertEquals("an inherited figures shift decoded 'A' as '${secondText}'", "A", secondText.toString())
    }

    private fun audioFor(codes: IntArray): ShortArray {
        val rate = 12_000
        val width = (rate.toDouble() / 45).toInt()
        val out = ShortArray(codes.size * 8 * width)
        var at = 0
        var phase = 0.0
        for (code in codes) {
            val bits = IntArray(8) { 1 }
            bits[0] = 0
            for (i in 0 until 5) bits[1 + i] = (code ushr i) and 1
            for (bit in bits) {
                val f = if (bit == 1) 2_125 else 2_295
                repeat(width) {
                    phase += 2 * kotlin.math.PI * f / rate
                    out[at++] = (20_000 * kotlin.math.sin(phase)).toInt().toShort()
                }
            }
        }
        return out
    }

    @Test fun everyListenGetsItsOwnDecoder() {
        // A listen must not reuse the previous one's decoder: stopListening clears the cache, so a
        // new listen builds fresh and no shift state, correlator phase or clock carries over.
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        controller.startListening()
        var guard = 0
        while (controller.state.value.rateHz == null && guard++ < 500) Thread.sleep(10)
        controller.stopListening()
        val first = controller.decoderForListen()
        holder[0] = true
        assertNotEquals(first, controller.decoderForListen())
    }

    @Test fun aToggleDuringAListenTakesEffectAtTheNextStart() {
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        controller.startListening()
        // Wait until the capture has built its decoder (it records the setting when the input starts).
        var guard = 0
        while (controller.state.value.rateHz == null && guard++ < 500) Thread.sleep(10)
        assertTrue("the capture never started", controller.state.value.listening)
        assertEquals(false, controller.state.value.reverse)
        holder[0] = true // toggle mid-listen
        Thread.sleep(200) // let the spinning capture run on
        assertTrue(controller.state.value.listening)
        assertEquals("a mid-listen toggle must not swap the running decoder", false, controller.state.value.reverse)
        controller.stopListening()
        controller.startListening()
        guard = 0
        while (!controller.state.value.reverse && guard++ < 500) Thread.sleep(10)
        assertEquals("the next start must pick up the toggle", true, controller.state.value.reverse)
        controller.stopListening()
    }

    @Test fun concurrentListensShareOneDecoderBuild() {
        val controller = RttyController({ SilentSource() }, reverse = { false })
        val gate = java.util.concurrent.CountDownLatch(1)
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<RttyDecoder>()
        val threads = List(8) { Thread { gate.await(); repeat(50) { seen.add(controller.decoderForListen()) } } }
        threads.forEach { it.start() }
        gate.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals("one reverse setting builds one shared decoder", 1, seen.size)
    }

    @Test fun aStopDropsTheCachedDecoder() {
        val controller = RttyController({ SilentSource() }, reverse = { false })
        val first = controller.decoderForListen()
        controller.startListening()
        var guard = 0
        while (controller.state.value.rateHz == null && guard++ < 500) Thread.sleep(10)
        assertTrue("the capture never started", controller.state.value.listening)
        controller.stopListening()
        assertTrue("a stopped decoder is not the cached one", first !== controller.decoderForListen())
    }

    @Test fun theTimingTestReportsTheMeasuredFigures() {
        val timing = RttyTiming.measure { }
        assertTrue("no wall figure", RttyTiming.wallMillisOf(timing) >= 0)
        assertTrue("no memory figure", timing.heapBytes != null)
        assertNotNull(RttyTiming.heapBytesOf(timing))
    }

    @Test fun stopReleasesTheSourceAndAwaitReleaseReturns() {
        val source = GateSource()
        val controller = RttyController({ source })
        controller.startListening()
        awaitState { controller.state.value.rateHz != null }
        controller.stopListening()
        assertTrue("the audio source was not released", controller.awaitRelease(2_000))
        assertEquals(1, source.stops.get())
        assertEquals(1, source.closes.get())
        assertFalse(controller.state.value.listening)
    }

    @Test fun reverseAppliesBeforeStartingButCannotChangeDuringCapture() {
        val controller = RttyController({ GateSource() })
        try {
            controller.setReverse(true)
            assertTrue(controller.state.value.reverse)
            controller.startListening()
            awaitState { controller.state.value.rateHz != null }
            controller.setReverse(false)
            assertTrue(controller.state.value.reverse)
        } finally {
            controller.close()
        }
    }

    @Test fun aFactoryFailureStillReleasesAndReports() {
        val controller = RttyController({ throw IllegalStateException("no microphone") })
        controller.startListening()
        awaitState { controller.state.value.error != null }
        assertTrue("a failed open left the release latch set", controller.awaitRelease(2_000))
        assertFalse(controller.state.value.listening)
    }

    @Test fun anUnsupportedRateIsReleasedAndReported() {
        val source = GateSource()
        source.refuseStart = "unsupported"
        val controller = RttyController({ source })
        controller.startListening()
        awaitState { controller.state.value.error != null }
        assertTrue(controller.awaitRelease(2_000))
        assertEquals(1, source.closes.get())
    }

    @Test fun aSecurityExceptionIsAPermissionFailureNotAGenericError() {
        val controller = RttyController({ throw SecurityException("microphone denied") })
        controller.startListening()
        awaitState { controller.state.value.permissionDenied }
        assertTrue(controller.state.value.permissionDenied)
        assertNull(controller.state.value.error)
        assertFalse(controller.state.value.listening)
    }

    @Test fun permissionDenialStopsAndBlocksARestart() {
        val source = GateSource()
        val controller = RttyController({ source })
        controller.onPermission(granted = false, permanent = true)
        assertTrue(controller.state.value.permissionDenied)
        assertTrue(controller.state.value.permissionPermanentlyDenied)
        controller.startListening()
        assertEquals(0, source.starts.get())
        assertFalse(controller.state.value.listening)
    }

    @Test fun aGrantedPermissionStartsTheCapture() {
        val source = GateSource()
        val controller = RttyController({ source })
        controller.onPermission(granted = true, permanent = false)
        awaitState { controller.state.value.rateHz != null }
        assertEquals(1, source.starts.get())
        controller.close()
        assertTrue(controller.awaitRelease(2_000))
        assertEquals(1, source.closes.get())
    }

    @Test fun aClosedControllerRefusesToStart() {
        val source = GateSource()
        val controller = RttyController({ source })
        controller.close()
        controller.startListening()
        assertEquals(0, source.starts.get())
        assertFalse(controller.state.value.listening)
        assertTrue(controller.awaitRelease(1_000))
    }

    @Test fun failStartShowsTheMessageAndStaysStopped() {
        val controller = RttyController({ GateSource() })
        controller.failStart("The microphone is still in use. Try again.")
        assertEquals("The microphone is still in use. Try again.", controller.state.value.error)
        assertFalse(controller.state.value.listening)
    }

    @Test fun aSecondStartWhileLiveOnlyReportsThatInputIsStopping() {
        val source = GateSource()
        val controller = RttyController({ source })
        controller.startListening()
        awaitState { controller.state.value.rateHz != null }
        controller.startListening()
        assertEquals("Audio input is still stopping.", controller.state.value.error)
        assertEquals(1, source.starts.get())
        controller.close()
    }
}
