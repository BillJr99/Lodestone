// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

internal class Waterfall(val mode: Ft8Mode, samples: FloatArray, sampleRate: Int) {
    private val blockSamples = (sampleRate * mode.symbolPeriod).toInt()
    private val subblockSamples = blockSamples / 2
    private val fftSize = blockSamples * 2
    val blocks = minOf(samples.size / blockSamples, (mode.slotMillis * sampleRate / 1000 / blockSamples).toInt())
    val firstBin = (200 * mode.symbolPeriod).toInt()
    val bins = (3000 * mode.symbolPeriod).toInt() + 1 - firstBin
    val stride = 4 * bins
    private val magnitudes = ByteArray(stride * blocks)

    init {
        val fft = RealFft(fftSize)
        val frame = FloatArray(fftSize)
        val windowed = FloatArray(fftSize)
        val window = FloatArray(fftSize) {
            val value = sin(PI.toFloat() * it / fftSize)
            (2f / fftSize) * (value * value)
        }
        val real = FloatArray(fftSize / 2 + 1)
        val imag = FloatArray(real.size)
        var offset = 0
        for (start in 0 until blocks * blockSamples step subblockSamples) {
            frame.copyInto(frame, destinationOffset = 0, startIndex = subblockSamples)
            samples.copyInto(frame, fftSize - subblockSamples, start, start + subblockSamples)
            for (i in frame.indices) windowed[i] = frame[i] * window[i]
            fft.transform(windowed, real, imag)
            for (freqSub in 0..1) {
                for (bin in firstBin until firstBin + bins) {
                    val source = bin * 2 + freqSub
                    val power = imag[source] * imag[source] + real[source] * real[source]
                    val db = 10f * log10(1e-12f + power)
                    magnitudes[offset++] = (2 * db + 240).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
    }

    fun mag(offset: Int): Int = magnitudes[offset].toInt() and 255
}
