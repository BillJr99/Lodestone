// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

class FftTest {
    @Test fun realAndComplexTransformsMatchNaiveDft() {
        val random = Random(521)
        for (size in listOf(8, 15, 3840, 1152, 1920, 576)) {
            val input = FloatArray(size) { random.nextFloat() - .5f }
            val real = FloatArray(size / 2 + 1)
            val imag = FloatArray(real.size)
            RealFft(size).transform(input, real, imag)
            for (bin in real.indices) {
                val angle = -2 * PI * bin / size
                var expectedR = 0.0
                var expectedI = 0.0
                for (i in input.indices) {
                    expectedR += input[i] * cos(angle * i)
                    expectedI += input[i] * sin(angle * i)
                }
                val error = hypot(real[bin] - expectedR, imag[bin] - expectedI)
                assertTrue("N=$size bin=$bin error=$error", error <= 1e-4 * maxOf(1.0, hypot(expectedR, expectedI)))
            }
        }
    }
}
