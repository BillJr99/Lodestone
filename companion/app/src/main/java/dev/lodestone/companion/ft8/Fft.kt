// Copyright (c) 2003-2010, Mark Borgerding. All rights reserved.
// SPDX-License-Identifier: BSD-3-Clause
// Ported from kissfft in ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Forward mixed-radix FFT with unscaled, separate real and imaginary output arrays. */
internal class Fft(private val size: Int) {
    private val cosines = FloatArray(size) { cos(-2 * PI * it / size).toFloat() }
    private val sines = FloatArray(size) { sin(-2 * PI * it / size).toFloat() }
    private val factors = buildList {
        var remaining = this@Fft.size
        var radix = 4
        while (remaining > 1) {
            while (remaining % radix != 0) {
                radix = when (radix) {
                    4 -> 2
                    2 -> 3
                    else -> radix + 2
                }
                if (radix > remaining / radix) radix = remaining
            }
            add(radix)
            remaining /= radix
        }
    }
    private val tempReal = FloatArray(factors.maxOrNull() ?: 1)
    private val tempImag = FloatArray(tempReal.size)

    fun transform(
        input: FloatArray,
        inputStride: Int,
        imaginaryOffset: Int?,
        real: FloatArray,
        imag: FloatArray,
    ) {
        work(input, inputStride, imaginaryOffset, real, imag, 0, 0, 1, size, 0)
    }

    private fun work(
        input: FloatArray, inputStride: Int, imaginaryOffset: Int?,
        real: FloatArray, imag: FloatArray, out: Int, first: Int,
        stride: Int, length: Int, stage: Int,
    ) {
        if (length == 1) {
            val source = first * inputStride
            real[out] = input[source]
            imag[out] = if (imaginaryOffset == null) 0f else input[source + imaginaryOffset]
            return
        }
        val radix = factors[stage]
        val subSize = length / radix
        for (sub in 0 until radix) {
            work(input, inputStride, imaginaryOffset, real, imag, out + sub * subSize,
                first + sub * stride, stride * radix, subSize, stage + 1)
        }

        // Kiss FFT's generic butterfly. The radix-2 shortcut avoids its repeated products.
        for (bin in 0 until subSize) {
            val base = out + bin
            if (radix == 2) {
                val next = base + subSize
                val twiddle = bin * stride
                val r = real[next] * cosines[twiddle] - imag[next] * sines[twiddle]
                val i = real[next] * sines[twiddle] + imag[next] * cosines[twiddle]
                real[next] = real[base] - r
                imag[next] = imag[base] - i
                real[base] += r
                imag[base] += i
                continue
            }
            for (sub in 0 until radix) {
                tempReal[sub] = real[base + sub * subSize]
                tempImag[sub] = imag[base + sub * subSize]
            }
            for (sub in 0 until radix) {
                val outputBin = bin + sub * subSize
                val step = stride * outputBin
                var r = tempReal[0]
                var i = tempImag[0]
                var twiddle = 0
                for (part in 1 until radix) {
                    twiddle += step
                    if (twiddle >= size) twiddle -= size
                    r += tempReal[part] * cosines[twiddle] - tempImag[part] * sines[twiddle]
                    i += tempReal[part] * sines[twiddle] + tempImag[part] * cosines[twiddle]
                }
                real[out + outputBin] = r
                imag[out + outputBin] = i
            }
        }
    }
}

/** Pack adjacent samples into a half-length complex FFT, then recover the real spectrum. */
internal class RealFft(private val size: Int) {
    private val half = size / 2
    private val fft = Fft(if (size % 2 == 0) half else size)
    private val tmpReal = FloatArray(half)
    private val tmpImag = FloatArray(half)
    private val superCos = FloatArray(half / 2 + 1) { cos(-PI * (it.toDouble() / half + .5)).toFloat() }
    private val superSin = FloatArray(half / 2 + 1) { sin(-PI * (it.toDouble() / half + .5)).toFloat() }
    private val oddReal = FloatArray(if (size % 2 != 0) size else 0)
    private val oddImag = FloatArray(oddReal.size)

    fun transform(input: FloatArray, real: FloatArray, imag: FloatArray) {
        if (size % 2 != 0) {
            fft.transform(input, 1, null, oddReal, oddImag)
            oddReal.copyInto(real, endIndex = half + 1)
            oddImag.copyInto(imag, endIndex = half + 1)
            return
        }
        fft.transform(input, 2, 1, tmpReal, tmpImag)
        real[0] = tmpReal[0] + tmpImag[0]
        real[half] = tmpReal[0] - tmpImag[0]
        imag[0] = 0f
        imag[half] = 0f
        for (bin in 1..half / 2) {
            val r = tmpReal[bin]
            val i = tmpImag[bin]
            val mirrorR = tmpReal[half - bin]
            val mirrorI = -tmpImag[half - bin]
            val sumR = r + mirrorR
            val sumI = i + mirrorI
            val diffR = r - mirrorR
            val diffI = i - mirrorI
            val twistR = diffR * superCos[bin] - diffI * superSin[bin]
            val twistI = diffR * superSin[bin] + diffI * superCos[bin]
            real[bin] = .5f * (sumR + twistR)
            imag[bin] = .5f * (sumI + twistI)
            real[half - bin] = .5f * (sumR - twistR)
            imag[half - bin] = .5f * (twistI - sumI)
        }
    }
}
