// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8.audio

data class FrameClock(val framePosition: Long, val frameTimeNanos: Long, val nowNanos: Long)

interface AudioSource {
    /** Open the agreed rate. The capture thread calls start, read, and close. */
    fun start(rateHz: Int)
    fun read(into: ShortArray): Int
    fun routedName(): String
    fun frameClock(framesRead: Long): FrameClock

    /** Interrupt a blocking read. The owner calls this before joining the capture thread. */
    fun stop()
    fun close()
}
