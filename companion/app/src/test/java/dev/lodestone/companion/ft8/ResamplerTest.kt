// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import dev.lodestone.companion.ft8.audio.Resampler
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResamplerTest {
    @Test fun passbandAndAliasedTonesAtBothRates() {
        for (rate in listOf(48_000, 44_100)) {
            for (frequency in listOf(1_000, 3_200)) {
                val passband = toneGain(rate, frequency)
                assertTrue("$rate Hz at $frequency Hz, $passband dB", passband in -0.5..0.5)
            }
            for (frequency in listOf(5_000, 10_000, 11_000)) {
                val gain = toneGain(rate, frequency)
                assertTrue("$rate Hz at $frequency Hz, $gain dB", gain <= -40)
            }
        }
    }

    private fun toneGain(rate: Int, frequency: Int): Double {
        val samples = ShortArray(rate / 5) { (16_384 * sin(2 * PI * it * frequency / rate)).toInt().toShort() }
        val output = ArrayList<Float>()
        Resampler(rate).feed(samples, samples.size, output::add)
        assertEquals(2_400, output.size)
        val steady = output.drop(100)
        val rms = sqrt(steady.sumOf { (it * it).toDouble() } / steady.size)
        return 20 * log10(rms / (.5 / sqrt(2.0)))
    }
}

class ResamplerRoundTripTest {
    @Test fun strongReferenceStationsSurvive48k() {
        val fixture = readFixtureAudio(ft8Resource("191111_110130.wav"))
        val input = upsample48k(fixture.samples)
        val output = FloatArray(input.size / 4)
        var index = 0
        Resampler(48_000).feed(input, input.size) { output[index++] = it }
        val texts = Ft8Decoder().decode(output, Ft8Mode.Ft8).map { it.text }.toSet()
        assertTrue(texts.toString(), texts.containsAll(listOf("CQ TA6CQ KN70", "CQ R7IW LN35", "CQ DX R6WA LN32")))
    }
}

internal fun upsample48k(pcm: FloatArray): ShortArray = ShortArray(pcm.size * 4) { index ->
    val frame = index / 4
    val fraction = (index % 4) * 0.25f
    val next = pcm[minOf(frame + 1, pcm.lastIndex)]
    ((pcm[frame] * (1 - fraction) + next * fraction) * 32768f).toInt().coerceIn(-32768, 32767).toShort()
}
