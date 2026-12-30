// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rtty

import dev.lodestone.companion.ft8.audio.AudioSource
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** A source that reads no audio and never ends, so a capture thread spins until it is stopped. */
private class SilentSource : AudioSource {
    override fun start(rateHz: Int) {}
    override fun read(into: ShortArray) = 0
    override fun routedName() = "silent"
    override fun frameClock(framesRead: Long) = dev.lodestone.companion.ft8.audio.FrameClock(framesRead, 0L, 0L)
    override fun stop() {}
    override fun close() {}
}

/**
 * Red-first tests for the four Low findings in the delta review.
 */
class RttyFindingsTest {
    private val config = RttyConfig()
    private val rate = 12_000

    private fun character(code: Int, amplitude: Double): ShortArray {
        val bits = IntArray(8) { 1 }
        bits[0] = 0
        for (i in 0 until 5) bits[1 + i] = (code ushr i) and 1
        val width = (rate.toDouble() / config.baud).toInt()
        val out = ShortArray(bits.size * width)
        var phase = 0.0
        var at = 0
        for (bit in bits) {
            val frequency = if (bit == 1) config.markHz else config.spaceHz
            repeat(width) {
                phase += 2 * PI * frequency / rate
                out[at++] = (amplitude * sin(phase)).toInt().toShort()
            }
        }
        return out
    }

    private fun line(text: String, amplitude: Double, noise: Double = 0.0, random: Random = Random(7)): ShortArray {
        val parts = ArrayList<ShortArray>()
        for (code in encode(text)) {
            val c = character(code, amplitude)
            if (noise > 0.0) {
                for (i in c.indices) c[i] = (c[i] + random.nextInt(-noise.toInt(), noise.toInt() + 1)).toShort()
            }
            parts.add(c)
        }
        return parts.reduce { a, b -> a + b }
    }

    private fun decode(samples: ShortArray): String {
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        return out.toString()
    }
    @Test fun aStoppedListenClearsTheCachedDecoderSoShiftStateCannotCarryOver() {
        // The controller keeps one decoder for the running listen, so stopping must drop it: the
        // next listen rebuilds fresh and cannot inherit a figures shift from the last one.
        val holder = booleanArrayOf(false)
        val controller = RttyController({ SilentSource() }, reverse = { holder[0] })
        controller.startListening()
        var guard = 0
        while (controller.state.value.rateHz == null && guard++ < 500) Thread.sleep(10)
        val first = controller.decoderForListen()
        controller.stopListening()
        assertTrue("a stopped listen must drop its decoder", first !== controller.decoderForListen())
    }

    @Test fun theHeapFigureIsMeasuredAfterReclaimingTheHeap() {
        // a heap delta read after reclaim is not negative on a quiet JVM
        val first = RttyTiming.measure { }
        val second = RttyTiming.measure { }
        assertNotNull(first.heapBytes)
        assertTrue("heap delta ${second.heapBytes} is negative", second.heapBytes!! >= 0)
    }

    @Test fun theMeasuredCostCanBePrintedAsAReportLine() {
        val timing = RttyTiming.measure { }
        val line = RttyTiming.reportLine(timing)
        assertTrue("report line '$line' lacks wall", "ms" in line && timing.wallMillis.toString() in line)
        assertTrue("report line '$line' lacks heap", "bytes" in line && timing.heapBytes.toString() in line)
    }

    @Test fun heavyNoiseIsStillAssertedOnTheCharacterItShouldProduce() {
        // a moderate noise level where the tone is still audible must decode the character
        val random = Random(99)
        val out = decode(line("X", 12_000.0, noise = 6_000.0, random = random))
        assertTrue("got '$out'", out.contains('X'))
    }
}
