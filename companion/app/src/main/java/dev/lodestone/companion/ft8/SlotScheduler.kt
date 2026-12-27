// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import kotlin.math.abs
import kotlin.math.roundToLong

internal class SlotScheduler(mode: Ft8Mode, firstFrameMs: Double) {
    private val period = mode.slotMillis
    private val slotFrames = (period * 12).toInt()
    var slotStartMs = Math.floorDiv(firstFrameMs.toLong(), period) * period
        private set
    private var offset = ((firstFrameMs - slotStartMs) * 12).roundToLong().toInt().coerceIn(0, slotFrames - 1)
    var waitingForNextSlot = firstFrameMs - slotStartMs > 300
        private set
    val countdownMillis: Long get() = (slotFrames - offset + 11L) / 12L
    private var slot = if (waitingForNextSlot) null else FloatArray(slotFrames)

    /** Accept consecutive 12 kHz frames. Wall-clock changes inside a slot never move its edges. */
    fun accept(sample: Float, complete: (Long, FloatArray) -> Unit) {
        slot?.set(offset, sample)
        offset += 1
        if (offset == slotFrames) {
            val finished = slot
            val start = slotStartMs
            slot = FloatArray(slotFrames)
            offset = 0
            slotStartMs += period
            waitingForNextSlot = false
            if (finished != null) complete(start, finished)
        }
    }

    /**
     * Re-anchor a freshly started slot to the UTC grid, given the phone-clock time of its first frame.
     * Called at a slot boundary only. The audio clock drifts against the phone clock, so without this
     * every later slot start would move further from the grid and the offset would be read as a phone
     * clock error. More than two seconds off is a lost audio burst or a clock step, not drift: leave
     * the edges alone rather than jumping a slot.
     */
    fun realign(streamMs: Double) {
        if (slot == null) return
        val ideal = (streamMs / period).roundToLong() * period
        val delta = streamMs - ideal
        if (abs(delta) > 2_000) return
        slotStartMs = ideal
        offset = (delta * 12).roundToLong().toInt().coerceIn(0, slotFrames - 1)
        waitingForNextSlot = false
    }
}
