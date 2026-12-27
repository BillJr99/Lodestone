// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

interface Codec2Encoder {
    val samplesPerFrame: Int /*160*/
    val bytesPerFrame: Int /*8*/
    fun encode(pcm8k: ShortArray): ByteArray
}
