// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Streaming exact 3:2 rational resampler, 12 kHz ShortArray in -> 8 kHz ShortArray out, low-pass ~3.6 kHz, state kept across calls so no sample drops at frame edges. */
internal class Resample12to8 {
    private val phases = 2
    private val step = 3
    private val taps = 93
    private val input = FloatArray(taps)
    private var position = 0
    private var frames = 0L
    private var outputPhase = 0L

    private val kernels = Array(phases) { phase ->
        val cutoff = 3_600.0 / 12_000
        val center = (taps - 1) / 2.0 - phase.toDouble() / phases
        val filter = DoubleArray(taps) { tap ->
            val x = tap - center
            val sinc = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
            val angle = 2 * PI * tap / (taps - 1)
            sinc * (0.42 - 0.5 * cos(angle) + 0.08 * cos(2 * angle))
        }
        val gain = filter.sum()
        FloatArray(taps) { (filter[it] / gain).toFloat() }
    }

    /** Drop all filter history and phase state, as if newly constructed. */
    fun reset() {
        input.fill(0f)
        position = 0
        frames = 0L
        outputPhase = 0L
    }

    fun feed(samples: ShortArray, count: Int, output: (Short) -> Unit) {
        for (i in 0 until count) {
            input[position] = samples[i] / 32768f
            if (frames == outputPhase / phases) {
                val filter = kernels[(outputPhase % phases).toInt()]
                var value = 0f
                var index = position
                for (tap in 0 until taps) {
                    value += filter[tap] * input[index]
                    index = if (index == 0) taps - 1 else index - 1
                }
                output((value * 32768f).toInt().coerceIn(-32768, 32767).toShort())
                outputPhase += step
            }
            frames += 1
            position = if (position == taps - 1) 0 else position + 1
        }
    }
}
