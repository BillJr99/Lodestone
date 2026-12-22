// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

import kotlin.math.sqrt

internal data class Candidate(val time: Int, val freq: Int, val timeSub: Int, val freqSub: Int, val score: Int) {
    fun offset(waterfall: Waterfall): Int =
        ((time * 2 + timeSub) * 2 + freqSub) * waterfall.bins + freq
}

internal fun candidates(waterfall: Waterfall): List<Candidate> {
    val limit = 140
    val heap = ArrayList<Candidate>(limit)
    val isFt4 = waterfall.mode == Ft8Mode.Ft4
    val patterns = if (isFt4) ft4Costas else ft8Costas
    val firstSync = if (isFt4) 1 else 0
    val spacing = if (isFt4) 33 else 36
    val tones = if (isFt4) 4 else 8

    fun down(size: Int) {
        var current = 0
        while (true) {
            val left = 2 * current + 1
            val right = left + 1
            var smallest = current
            if (left < size && heap[left].score < heap[smallest].score) smallest = left
            if (right < size && heap[right].score < heap[smallest].score) smallest = right
            if (smallest == current) return
            val saved = heap[smallest]
            heap[smallest] = heap[current]
            heap[current] = saved
            current = smallest
        }
    }

    for (timeSub in 0..1) for (freqSub in 0..1) {
        for (time in -10 until 20) for (freq in 0..waterfall.bins - tones) {
            val offset = ((time * 2 + timeSub) * 2 + freqSub) * waterfall.bins + freq
            var score = 0
            var count = 0
            for ((group, pattern) in patterns.withIndex()) {
                for (symbol in pattern.indices) {
                    val block = firstSync + group * spacing + symbol
                    val absolute = time + block
                    if (absolute < 0) continue
                    if (absolute >= waterfall.blocks) break
                    val tone = pattern[symbol]
                    val position = offset + block * waterfall.stride + tone
                    val magnitude = waterfall.mag(position)
                    if (tone > 0) {
                        score += magnitude - waterfall.mag(position - 1)
                        count++
                    }
                    if (tone < tones - 1) {
                        score += magnitude - waterfall.mag(position + 1)
                        count++
                    }
                    if (symbol > 0 && absolute > 0) {
                        score += magnitude - waterfall.mag(position - waterfall.stride)
                        count++
                    }
                    if (symbol + 1 < pattern.size && absolute + 1 < waterfall.blocks) {
                        score += magnitude - waterfall.mag(position + waterfall.stride)
                        count++
                    }
                }
            }
            if (count == 0 || score / count < 10) continue
            val average = score / count
            // Keep the reference heap's tie order so the same duplicate wins.
            if (heap.size == limit && average > heap[0].score) {
                heap[0] = heap.removeAt(heap.lastIndex)
                down(heap.size)
            }
            if (heap.size < limit) {
                heap.add(Candidate(time, freq, timeSub, freqSub, average))
                var current = heap.lastIndex
                while (current > 0) {
                    val parent = (current - 1) / 2
                    if (heap[current].score >= heap[parent].score) break
                    val saved = heap[parent]
                    heap[parent] = heap[current]
                    heap[current] = saved
                    current = parent
                }
            }
        }
    }
    for (end in heap.lastIndex downTo 1) {
        val saved = heap[end]
        heap[end] = heap[0]
        heap[0] = saved
        down(end)
    }
    return heap
}

internal fun decodeCandidate(waterfall: Waterfall, candidate: Candidate): ByteArray? {
    val isFt4 = waterfall.mode == Ft8Mode.Ft4
    val gray = if (isFt4) ft4Gray else ft8Gray
    val bitsPerSymbol = if (isFt4) 2 else 3
    val likelihood = FloatArray(BITS_PER_CODEWORD)
    val start = candidate.offset(waterfall)
    for (symbol in 0 until BITS_PER_CODEWORD / bitsPerSymbol) {
        val relative = if (isFt4) symbol + 5 + 4 * (symbol / 29) else symbol + 7 + 7 * (symbol / 29)
        if (candidate.time + relative !in 0 until waterfall.blocks) continue
        val offset = start + relative * waterfall.stride
        for (bit in 0 until bitsPerSymbol) {
            val bitMask = gray.size ushr (bit + 1)
            var zero = 0
            var one = 0
            for (tone in gray.indices) {
                val magnitude = waterfall.mag(offset + gray[tone])
                if (tone and bitMask == 0) zero = maxOf(zero, magnitude) else one = maxOf(one, magnitude)
            }
            likelihood[symbol * bitsPerSymbol + bit] = (one - zero) * .5f
        }
    }
    var sum = 0f
    var squares = 0f
    for (value in likelihood) {
        sum += value
        squares += value * value
    }
    val inverseCount = 1f / BITS_PER_CODEWORD
    val variance = (squares - sum * sum * inverseCount) * inverseCount
    if (variance <= 0f) return null
    val scale = sqrt(24f / variance)
    for (bit in likelihood.indices) likelihood[bit] *= scale
    val bytes = decodeParity(likelihood) ?: return null
    val receivedCrc = ((bytes[9].toInt() and 7) shl 11) or
        ((bytes[10].toInt() and 255) shl 3) or ((bytes[11].toInt() and 255) ushr 5)
    bytes[9] = (bytes[9].toInt() and 0xf8).toByte()
    bytes[10] = 0
    if (crc14(bytes, 82) != receivedCrc) return null
    return ByteArray(10) { if (isFt4) (bytes[it].toInt() xor ft4Xor[it]).toByte() else bytes[it] }
}
