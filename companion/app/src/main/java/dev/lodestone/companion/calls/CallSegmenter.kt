// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

/** One 12 kHz receive block. The PCM payload is compared by content, not by array identity. */
data class RxFrame(val pcm12k: ShortArray, val sqOpen: Boolean, val slot: String, val frequencyHz: Long, val atMs: Long) {
    override fun equals(other: Any?): Boolean =
        other is RxFrame && pcm12k.contentEquals(other.pcm12k) && sqOpen == other.sqOpen &&
            slot == other.slot && frequencyHz == other.frequencyHz && atMs == other.atMs

    override fun hashCode(): Int {
        var h = pcm12k.contentHashCode()
        h = 31 * h + sqOpen.hashCode()
        h = 31 * h + slot.hashCode()
        h = 31 * h + frequencyHz.hashCode()
        h = 31 * h + atMs.hashCode()
        return h
    }

    override fun toString(): String {
        val count = pcm12k.size
        return "RxFrame($count samples, sqOpen=$sqOpen, slot=$slot, frequencyHz=$frequencyHz, atMs=$atMs)"
    }
}

/** One closed call: its Codec 2 frames are compared by content, not by array identity. */
data class CallClip(val startMs: Long, val durationMs: Long, val slot: String, val frequencyHz: Long, val frames: List<ByteArray>) {
    override fun equals(other: Any?): Boolean =
        other is CallClip && startMs == other.startMs && durationMs == other.durationMs &&
            slot == other.slot && frequencyHz == other.frequencyHz &&
            frames.size == other.frames.size && frames.indices.all { frames[it].contentEquals(other.frames[it]) }

    override fun hashCode(): Int {
        var h = startMs.hashCode()
        h = 31 * h + durationMs.hashCode()
        h = 31 * h + slot.hashCode()
        h = 31 * h + frequencyHz.hashCode()
        for (frame in frames) h = 31 * h + frame.contentHashCode()
        return h
    }

    override fun toString(): String {
        val count = frames.size
        return "CallClip(startMs=$startMs, durationMs=$durationMs, slot=$slot, frequencyHz=$frequencyHz, $count frames)"
    }
}

class CallSegmenter(
    private val codec2Encoder: Codec2Encoder,
    private val minMs: Long = 500,
    private val maxMs: Long = 120_000
) {
    private val resampler = Resample12to8()
    private val buffer = ShortArrayRingBuffer()
    private var open: OpenClip? = null
    private var lastFrameAtMs = 0L

    private class OpenClip(
        val startMs: Long,
        val slot: String,
        val frequencyHz: Long,
        val frames: MutableList<ByteArray> = mutableListOf(),
    )

    fun processFrame(frame: RxFrame): CallClip? {
        var closed: CallClip? = null
        val current = open

        if (current != null && (current.slot != frame.slot || current.frequencyHz != frame.frequencyHz)) {
            closed = closeClip(lastFrameAtMs)
        }
        val afterTagClose = open
        if (afterTagClose != null && frame.atMs - afterTagClose.startMs >= maxMs) {
            // Only replace an earlier close when this one actually produced a clip:
            // the max close after a tag close finds `open` already null and returns null,
            // which would otherwise discard the tag close's clip.
            closed = closeClip(lastFrameAtMs) ?: closed
        }

        if (!frame.sqOpen) {
            if (open != null) {
                val squelchClip = closeClip(lastFrameAtMs)
                lastFrameAtMs = frame.atMs
                return squelchClip ?: closed
            }
            lastFrameAtMs = frame.atMs
            return closed
        }

        if (open == null) {
            open = OpenClip(frame.atMs, frame.slot, frame.frequencyHz)
            buffer.clear()
            resampler.reset()
        }
        lastFrameAtMs = frame.atMs

        val clip = open ?: return closed
        // A block larger than the ring's capacity is malformed, not fatal: the ring drops
        // its oldest sample as it fills, so the newest samples survive and processFrame
        // never throws. A normal 192-sample block never reaches this.
        resampler.feed(frame.pcm12k, frame.pcm12k.size) { sample ->
            buffer.add(sample)
        }
        while (buffer.size >= codec2Encoder.samplesPerFrame) {
            clip.frames.add(codec2Encoder.encode(buffer.take(codec2Encoder.samplesPerFrame)))
        }
        return closed
    }

    /**
     * Close the clip the radio closed: squelch dropped, the slot or frequency changed,
     * or the clip reached [maxMs]. A trailing partial frame is not encoded here; the
     * last whole frame stands as the end of the call. See [closeCurrentClip] for the
     * explicit "end now" path, which does pad a tail.
     */
    private fun closeClip(endMs: Long): CallClip? {
        val clip = open ?: return null
        val durationMs = maxOf(0L, endMs - clip.startMs)
        open = null
        buffer.clear()
        return if (durationMs >= minMs) {
            CallClip(clip.startMs, durationMs, clip.slot, clip.frequencyHz, clip.frames.toList())
        } else {
            null
        }
    }

    /**
     * End the call on purpose. A trailing partial frame of more than 40 samples (a
     * quarter frame) is padded with zeros and encoded, so the last thing said is not
     * lost; a shorter tail would be mostly silence, so it is dropped. A clip too short
     * to keep spends no encode call.
     */
    fun closeCurrentClip(): CallClip? {
        val clip = open ?: return null
        val durationMs = maxOf(0L, lastFrameAtMs - clip.startMs)
        open = null
        return if (durationMs >= minMs) {
            if (buffer.size > 40) {
                val padded = ShortArray(codec2Encoder.samplesPerFrame)
                for (i in 0 until buffer.size) padded[i] = buffer[i]
                clip.frames.add(codec2Encoder.encode(padded))
            }
            buffer.clear()
            CallClip(clip.startMs, durationMs, clip.slot, clip.frequencyHz, clip.frames.toList())
        } else {
            buffer.clear()
            null
        }
    }
}


/** Fixed-capacity ring buffer of 8 kHz samples pending encoding. */
internal class ShortArrayRingBuffer(capacity: Int = 8_192) {
    private val data = ShortArray(capacity)
    private var head = 0
    var size = 0
        private set

    val full: Boolean get() = size >= data.size

    /**
     * Append one sample. A block larger than the ring's capacity overflows it: drop the
     * oldest sample so the newest frames survive, instead of throwing.
     */
    fun add(sample: Short) {
        if (full) drop(1)
        data[(head + size) % data.size] = sample
        size++
    }

    operator fun get(index: Int): Short {
        require(index in 0 until size)
        return data[(head + index) % data.size]
    }

    fun take(count: Int): ShortArray {
        require(count in 0..size)
        val out = ShortArray(count)
        for (i in 0 until count) out[i] = data[(head + i) % data.size]
        head = (head + count) % data.size
        size -= count
        return out
    }

    /** Drop [count] samples from the head. */
    fun drop(count: Int) {
        require(count in 0..size)
        head = (head + count) % data.size
        size -= count
    }

    fun clear() {
        head = 0
        size = 0
    }
}
