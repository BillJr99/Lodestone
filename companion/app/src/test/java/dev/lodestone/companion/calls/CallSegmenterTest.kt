// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FakeCodec2Encoder : Codec2Encoder {
    override val samplesPerFrame = 160
    override val bytesPerFrame = 8
    private var counter = 0
    val sizes = mutableListOf<Int>()
    val callCount: Int get() = sizes.size

    override fun encode(pcm8k: ShortArray): ByteArray {
        sizes.add(pcm8k.size)
        val result = ByteArray(8)
        val firstSample = pcm8k[0].toInt()
        result[0] = (firstSample and 0xFF).toByte()
        result[1] = ((firstSample shr 8) and 0xFF).toByte()
        result[2] = (counter and 0xFF).toByte()
        result[3] = ((counter shr 8) and 0xFF).toByte()
        result[4] = ((counter shr 16) and 0xFF).toByte()
        result[5] = ((counter shr 24) and 0xFF).toByte()
        result[6] = 0
        result[7] = 0
        counter++
        return result
    }
}

class CallSegmenterTest {
    private fun createFrame(sqOpen: Boolean, atMs: Long, slot: String = "A", frequencyHz: Long = 145_520_000): RxFrame {
        val pcm12k = ShortArray(192) { 1000 }
        return RxFrame(pcm12k, sqOpen, slot, frequencyHz, atMs)
    }

    @Test fun kerchunkDropped() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        var clip: CallClip? = null
        for (i in 0 until 6) {
            clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = 6 * 16L))
        assertNull(clip)
    }

    @Test fun clipSplitsAtMax() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500, maxMs = 1_000)
        val clips = mutableListOf<CallClip>()
        for (i in 0 until 125) {
            val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
            if (clip != null) clips.add(clip)
        }
        val finalClip = segmenter.processFrame(createFrame(sqOpen = false, atMs = 125 * 16L))
        if (finalClip != null) clips.add(finalClip)
        assertTrue("Expected at least 2 clips, got ${clips.size}", clips.size >= 2)
        for (clip in clips) {
            assertTrue("Clip duration ${clip.durationMs} exceeds maxMs 1000", clip.durationMs <= 1_050)
        }
    }

    @Test fun slotChangeClosesClip() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        for (i in 0 until 38) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L, slot = "A"))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = 38 * 16L, slot = "B"))
        assertNotNull(clip)
        assertEquals("A", clip!!.slot)
        assertTrue(clip.durationMs >= 500)
    }

    @Test fun framesAre160SamplesEach() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        for (i in 0 until 38) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = 38 * 16L))
        assertNotNull(clip)
        for (frameBytes in clip!!.frames) {
            assertEquals(8, frameBytes.size)
        }
        assertTrue(clip.frames.size >= 28)
    }

    @Test fun closedSquelchEmitsClip() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        val clip1 = segmenter.processFrame(createFrame(sqOpen = false, atMs = 0))
        assertNull(clip1)
        for (i in 1 until 39) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip2 = segmenter.processFrame(createFrame(sqOpen = false, atMs = 39 * 16L))
        assertNotNull(clip2)
        assertEquals(16L, clip2!!.startMs)
        assertTrue(clip2.durationMs >= 500)
        assertEquals("A", clip2.slot)
        assertEquals(145_520_000, clip2.frequencyHz)
    }

    @Test fun encoderGets160SamplesPerCall() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        for (i in 0 until 38) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        segmenter.processFrame(createFrame(sqOpen = false, atMs = 38 * 16L))
        assertTrue("encoder was never called", fake.callCount > 0)
        assertTrue("encoder call sizes: ${fake.sizes}", fake.sizes.all { it == 160 })
    }

    @Test fun noEncodeWhileSquelchClosed() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        for (i in 0 until 63) {
            val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = i * 16L))
            assertNull(clip)
        }
        assertEquals(0, fake.callCount)
    }

    @Test fun aSquelchCloseKeepsWholeFramesAndDropsThePartialTail() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        val frameCount = 41
        for (i in 0 until frameCount) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = frameCount * 16L))
        assertNotNull(clip)
        val total8k = frameCount * 192 * 2 / 3
        assertTrue("the tail must be longer than a 40-sample pad threshold", total8k % 160 > 40)
        assertEquals("whole frames only, no padded last frame", total8k / 160, clip!!.frames.size)
    }

    @Test fun partialFrameCarriedAcrossCalls() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        val frameCount = 100
        for (i in 0 until frameCount) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = frameCount * 16L))
        assertNotNull(clip)
        val total8k = frameCount * 192 * 2 / 3
        val expected = total8k / 160
        assertTrue(
            "encoded ${clip!!.frames.size} frames, expected $expected +/- 1 from $total8k samples",
            abs(clip.frames.size - expected) <= 1,
        )
    }

    @Test fun exactDurationAndFrameCount() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        val openAtMs = 1_000L
        val openFrames = 63
        for (i in 0 until openFrames) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = openAtMs + i * 16L))
        }
        val lastOpenAtMs = openAtMs + (openFrames - 1) * 16L
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = lastOpenAtMs + 16L))
        assertNotNull(clip)
        assertEquals(lastOpenAtMs - openAtMs, clip!!.durationMs)
        assertTrue(
            "frames ${clip.frames.size} vs duration/20 ${clip.durationMs / 20}",
            abs(clip.frames.size - clip.durationMs / 20.0) <= 1.0,
        )
    }

    @Test fun frequencyChangeClosesClip() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500)
        for (i in 0 until 38) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L, frequencyHz = 145_520_000))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = 38 * 16L, frequencyHz = 146_520_000))
        assertNotNull(clip)
        assertEquals(145_520_000, clip!!.frequencyHz)
        assertTrue(clip.durationMs >= 500)
    }

    @Test fun defaultsMinMs500MaxMs120s() {
        val segmenter = CallSegmenter(FakeCodec2Encoder())
        for (i in 0 until 25) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val kerchunk = segmenter.processFrame(createFrame(sqOpen = false, atMs = 25 * 16L))
        assertNull(kerchunk)
        var splitClip: CallClip? = null
        val startMs = 10_000L
        val framesToMax = 7_501
        for (i in 0 until framesToMax) {
            val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = startMs + i * 16L))
            if (clip != null && splitClip == null) splitClip = clip
        }
        assertNotNull(splitClip)
        assertTrue("split duration ${splitClip!!.durationMs}", splitClip.durationMs in 119_000..120_100)
    }

    @Test fun closeCurrentClipEmitsOpenClip() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        val frames = 41
        for (i in 0 until frames) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip = segmenter.closeCurrentClip()
        assertNotNull(clip)
        assertEquals((frames - 1) * 16L, clip!!.durationMs)
        val total8k = frames * 192 * 2 / 3
        assertEquals("padded partial frame missing", total8k / 160 + 1, clip.frames.size)
        assertTrue(fake.sizes.all { it == 160 })
    }

    @Test fun emptyFrameIgnored() {
        val fake = FakeCodec2Encoder()
        val segmenter = CallSegmenter(fake, minMs = 500)
        for (i in 0 until 20) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        segmenter.processFrame(RxFrame(ShortArray(0), sqOpen = true, slot = "A", frequencyHz = 145_520_000, atMs = 20 * 16L))
        for (i in 21 until 41) {
            segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
        }
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = 41 * 16L))
        assertNotNull(clip)
        assertTrue(fake.sizes.all { it == 160 })
    }

    @Test fun splitClipDurationsExact() {
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500, maxMs = 1_000)
        val clips = mutableListOf<CallClip>()
        val openFrames = 125
        var splitFrameAtMs = -1L
        var prevAtMs = 0L
        for (i in 0 until openFrames) {
            val atMs = i * 16L
            val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = atMs))
            if (clip != null) {
                clips.add(clip)
                splitFrameAtMs = atMs
                prevAtMs = atMs - 16L
            }
        }
        val finalClip = segmenter.processFrame(createFrame(sqOpen = false, atMs = openFrames * 16L))
        if (finalClip != null) clips.add(finalClip)
        assertEquals(2, clips.size)
        val first = clips[0]
        assertTrue("first duration ${first.durationMs}", first.durationMs in 984..1_016)
        assertEquals(prevAtMs - first.startMs, first.durationMs)
        assertEquals(splitFrameAtMs, clips[1].startMs)
    }

    @Test fun oversizedFrameDoesNotThrow() {
        // A block larger than the ring's capacity must be handled, not thrown out of processFrame.
        // minMs 0: the clip's duration is measured between its frames, so a single block
        // would be 0 ms and dropped by the default 500 ms kerchunk rule.
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 0)
        // 16,384 samples at 12 kHz is 10,923 at 8 kHz, past the ring's 8,192: the
        // overflow path must be exercised, not skipped.
        val big = RxFrame(ShortArray(16_384) { 1000 }, sqOpen = true, slot = "A", frequencyHz = 145_520_000, atMs = 0)
        segmenter.processFrame(big)
        val clip = segmenter.processFrame(createFrame(sqOpen = false, atMs = 2_000L))
        assertNotNull(clip)
        assertTrue("frames ${clip!!.frames.size}", clip.frames.size > 0)
        // The tail beyond the ring's capacity is dropped, not thrown, and the rest is encoded.
        assertTrue("frames ${clip.frames.size} must be less than the full block", clip.frames.size < 10_923 / 160)
    }

    @Test fun tagChangeCloseIsNotOverwrittenByMaxSplit() {
        // A slot change and the max split falling on the same frame: the tag close's
        // clip must survive rather than be replaced by the max close's null.
        val segmenter = CallSegmenter(FakeCodec2Encoder(), minMs = 500, maxMs = 640)
        val clips = mutableListOf<CallClip>()
        for (i in 0 until 39) {
            val clip = segmenter.processFrame(createFrame(sqOpen = true, atMs = i * 16L))
            if (clip != null) clips.add(clip)
        }
        // 39 * 16 = 624, so the clip is 608 ms old: past maxMs 640? no, 608 < 640.
        // 40 * 16 = 640 is the frame that both changes slot and reaches maxMs.
        val closed = segmenter.processFrame(createFrame(sqOpen = true, atMs = 40 * 16L, slot = "B"))
        if (closed != null) clips.add(closed)
        val aClips = clips.filter { it.slot == "A" }
        assertTrue("the tag-change clip was lost; saw ${clips.size} clips", aClips.isNotEmpty())
        assertTrue("the A clip must be at least minMs", aClips.all { it.durationMs >= 500 })
    }
}
