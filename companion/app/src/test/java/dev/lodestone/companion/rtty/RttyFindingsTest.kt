package dev.lodestone.companion.rtty

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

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
    @Test fun eachListenBuildsItsOwnDecoderSoNoStateCarriesOver() {
        // A fresh decoder is built inside the capture thread for every listen; there is no controller-level
        // decoder field to carry shift state or clock from one listen to the next.
        assertTrue("no controller-level decoder field may survive a listen",
            RttyController::class.java.declaredFields.none { it.type == RttyDecoder::class.java })
        val factory = RttyController::class.java.getDeclaredMethod("decoderForListen")
        assertTrue("decoderForListen must be callable", factory != null)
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
