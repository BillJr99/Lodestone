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

    @Test fun theControllerRebuildsOnlyWhenReverseChanges() {
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        val first = controller.decoderForListen()
        assertEquals("an unchanged reverse keeps the decoder", first, controller.decoderForListen())
        holder[0] = true
        assertNotEquals(first, controller.decoderForListen())
        assertEquals(controller.decoderForListen(), controller.decoderForListen())
    }

    @Test fun theTimingTestReportsTheMeasuredFigures() {
        val timing = RttyTiming.measure { }
        assertTrue("no wall figure", RttyTiming.wallMillisOf(timing) >= 0)
        assertTrue("no memory figure", timing.heapBytes != null)
        assertNotNull(RttyTiming.heapBytesOf(timing))
    }
}
