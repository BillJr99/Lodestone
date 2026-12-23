package dev.lodestone.companion.rtty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

    @Test fun aReverseToggleDuringAListenIsSeenByTheDecoder() {
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        val first = controller.decoderForListen()
        holder[0] = true
        val second = controller.decoderForListen()
        assertNotEquals("the decoder must be rebuilt when reverse changes", first, second)
    }

    @Test fun aNewListenDoesNotInheritThePreviousListenFiguresShift() {
        // A listen that ends in figures mode must not leave shift=FIGS on the decoder the
        // next listen reuses. Feed a digits-only line through the first decoder, then ask
        // for the decoder for the next listen and feed it a letter with no leading shift:
        // an inherited FIGS shift would decode 'A' as '-'.
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        val first = controller.decoderForListen()
        val firstText = StringBuilder()
        first.push(audioFor(encode("123"))) { firstText.append(it.text) }
        first.finish { firstText.append(it.text) }
        assertEquals("123", firstText.toString())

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
        // A listen must not reuse the previous one's decoder: shift state, correlator
        // phase and bit clock all have to start clean.
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        val first = controller.decoderForListen()
        assertNotEquals("an unchanged reverse still builds a fresh decoder", first, controller.decoderForListen())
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

    @Test fun theTimingTestReportsTheMeasuredFigures() {
        val timing = RttyTiming.measure { }
        assertTrue("no wall figure", RttyTiming.wallMillisOf(timing) >= 0)
        assertTrue("no memory figure", timing.heapBytes != null)
        assertNotNull(RttyTiming.heapBytesOf(timing))
    }
}
