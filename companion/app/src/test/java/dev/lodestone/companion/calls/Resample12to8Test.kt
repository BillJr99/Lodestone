// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Resample12to8Test {
    @Test fun toneSurvives() {
        // 1 kHz tone in, peak 1 kHz +/- 25 Hz out
        // 3 in : 2 out sample count over 1 s, no drops across 192-sample chunk edges
        
        val sampleRate12k = 12_000
        val sampleRate8k = 8_000
        val frequency = 1_000
        
        // Generate 1 second of 1 kHz tone at 12 kHz
        val samples12k = ShortArray(sampleRate12k) { i ->
            (16_384 * sin(2 * PI * i * frequency / sampleRate12k)).toInt().toShort()
        }
        
        val resampler = Resample12to8()
        val output = mutableListOf<Short>()
        
        // Feed in chunks of 192 samples (16ms) to test edge handling
        var index = 0
        while (index < samples12k.size) {
            val chunkSize = minOf(192, samples12k.size - index)
            val chunk = samples12k.sliceArray(index until index + chunkSize)
            resampler.feed(chunk, chunkSize) { output.add(it) }
            index += chunkSize
        }
        
        // Check sample count: 3 in : 2 out over 1 s
        assertEquals(8_000, output.size)
        
        // Find peak frequency via simple DFT (Goertzel-like)
        var bestFreq = 0
        var bestMagnitude = 0.0
        
        for (freq in 0..4_000 step 25) {
            var real = 0.0
            var imag = 0.0
            for (i in output.indices) {
                val angle = 2 * PI * i * freq / sampleRate8k
                real += output[i] * kotlin.math.cos(angle)
                imag += output[i] * kotlin.math.sin(angle)
            }
            val magnitude = kotlin.math.sqrt(real * real + imag * imag)
            if (magnitude > bestMagnitude) {
                bestMagnitude = magnitude
                bestFreq = freq
            }
        }
        
        // Peak should be at 1 kHz +/- 25 Hz
        assertTrue("Peak frequency $bestFreq Hz not within 1 kHz +/- 25 Hz", 
            abs(bestFreq - frequency) <= 25)
    }
}
