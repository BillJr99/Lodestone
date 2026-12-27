// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Streaming 12 kHz resampling with a Blackman-windowed sinc at each rational phase. */
internal class Resampler(private val rateHz: Int) {
    private val phases = if (rateHz == 48_000) 1 else 40
    private val step = if (rateHz == 48_000) 4 else 147
    private val taps = if (rateHz == 48_000) 101 else 93
    private val input = FloatArray(taps)
    private var position = 0
    private var frames = 0L
    private var outputPhase = 0L

    init {
        require(rateHz == 48_000 || rateHz == 44_100)
    }

    private val kernels = Array(phases) { phase ->
        val cutoff = 3_970.0 / rateHz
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

    fun feed(samples: ShortArray, count: Int, output: (Float) -> Unit) {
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
                output(value)
                outputPhase += step
            }
            frames += 1
            position = if (position == taps - 1) 0 else position + 1
        }
    }
}
