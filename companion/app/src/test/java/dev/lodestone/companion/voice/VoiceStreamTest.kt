// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceStreamTest {
    private class Cap(val frames: ArrayDeque<ByteArray> = ArrayDeque()) : VoiceCapture {
        var stops = 0
        override fun next() = frames.removeFirstOrNull()
        override fun stop() { stops++ }
    }

    private class Play : VoicePlayback {
        val got = mutableListOf<ByteArray>()
        var stops = 0
        override fun play(payload: ByteArray) { got += payload }
        override fun stop() { stops++ }
    }

    private class Link : VoiceLink {
        val sent = mutableListOf<ByteArray>()
        override fun send(frame: ByteArray) { sent += frame }
    }

    private var now = 0L
    private val cap = Cap()
    private val play = Play()
    private val link = Link()
    private val s = VoiceStream(cap, play, link, { now }, maxKeyMs = 1000)

    private fun inFrame(seq: Int, vararg p: Int): ByteArray = wireFrame(seq, 0, *p)

    /** The exact bytes `ferrite_core::voiceframe::encode` writes: sequence, codec, length, payload. */
    private fun wireFrame(seq: Int, codec: Int, vararg p: Int): ByteArray =
        byteArrayOf(seq.toByte(), codec.toByte(), p.size.toByte()) + p.map { it.toByte() }.toByteArray()

    @Test fun radioToPhoneAcceptsTheConfiguredWireCodec() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(wireFrame(5, 0, 9)))
        assertEquals(1, play.got.size)
        assertArrayEquals(byteArrayOf(9), play.got[0])
        assertEquals(0, s.rejected)
    }

    @Test fun aMismatchedCodecIsRejectedBeforeSequenceState() {
        s.startRadioToPhone()
        assertFalse(s.onLinkFrame(wireFrame(6, 1, 7)))
        assertEquals(1, s.rejected)
        assertTrue(play.got.isEmpty())
        assertEquals(0, s.duplicates)
        assertEquals(0, s.gaps)
        // The refused frame did not consume its sequence number.
        assertTrue(s.onLinkFrame(wireFrame(6, 0, 8)))
        assertEquals(1, play.got.size)
        assertArrayEquals(byteArrayOf(8), play.got[0])
        assertEquals(1, s.rejected)
    }

    @Test fun aNonZeroConfiguredCodecMatchesTheRustRoundTripId() {
        val p = Play()
        val rx = VoiceStream(cap, p, link, { now }, maxKeyMs = 1000, codec = 2)
        rx.startRadioToPhone()
        // voiceframe.rs round_trip encodes seq 7, codec 2, payload [1, 2, 3] as these bytes.
        assertFalse(rx.onLinkFrame(wireFrame(5, 0, 1)))
        assertEquals(1, rx.rejected)
        assertTrue(p.got.isEmpty())
        assertTrue(rx.onLinkFrame(byteArrayOf(7, 2, 3, 1, 2, 3)))
        assertEquals(1, p.got.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), p.got[0])
    }

    @Test fun aHighBitConfiguredCodecMatchesItsWireByte() {
        val p = Play()
        val rx = VoiceStream(cap, p, link, { now }, maxKeyMs = 1000, codec = 0xC8)
        rx.startRadioToPhone()
        assertFalse(rx.onLinkFrame(wireFrame(5, 0, 1)))
        assertEquals(1, rx.rejected)
        assertTrue(rx.onLinkFrame(wireFrame(6, 0xC8, 4, 5, 6)))
        assertEquals(1, p.got.size)
        assertArrayEquals(byteArrayOf(4, 5, 6), p.got[0])
    }

    @Test fun phoneToRadioFramesWithSequence() {
        s.startPhoneToRadio()
        cap.frames += byteArrayOf(1, 2)
        cap.frames += byteArrayOf(3)
        assertTrue(s.pump()); assertTrue(s.pump()); assertFalse(s.pump())
        assertArrayEquals(byteArrayOf(0, 0, 2, 1, 2), link.sent[0])
        assertArrayEquals(byteArrayOf(1, 0, 1, 3), link.sent[1])
    }

    @Test fun nothingSentWhileIdleOrRadioToPhone() {
        cap.frames += byteArrayOf(1)
        assertFalse(s.pump())
        s.startRadioToPhone()
        assertFalse(s.pump())
        assertTrue(link.sent.isEmpty())
    }

    @Test fun radioToPhonePlaysPayloadAndCountsGapAndDuplicate() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(inFrame(5, 9)))
        assertFalse(s.onLinkFrame(inFrame(5, 9)))
        assertTrue(s.onLinkFrame(inFrame(8, 7)))
        assertEquals(1, s.duplicates)
        assertEquals(2, s.gaps)
        assertEquals(2, play.got.size)
        assertArrayEquals(byteArrayOf(7), play.got[1])
    }

    @Test fun delayedFramesDoNotRewindPlaybackOrAddGaps() {
        for (first in listOf(10, 0)) {
            s.startRadioToPhone()
            assertTrue(s.onLinkFrame(inFrame(first, 1)))
            assertFalse(s.onLinkFrame(inFrame((first - 1) and 255, 2)))
            assertTrue(s.onLinkFrame(inFrame(first + 1, 3)))
            assertEquals(0, s.gaps)
            assertEquals(listOf(1, 3), play.got.map { it.single().toInt() })
            s.stop()
            play.got.clear()
        }
    }

    @Test fun onlyForwardDistancesBelowHalfTheSequenceSpaceAdvancePlayback() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(inFrame(0, 1)))
        assertFalse(s.onLinkFrame(inFrame(128, 2)))
        assertFalse(s.onLinkFrame(inFrame(129, 3)))
        assertFalse(s.onLinkFrame(inFrame(0, 4)))
        assertTrue(s.onLinkFrame(inFrame(127, 5)))
        assertEquals(126, s.gaps)
        assertEquals(2, s.rejected)
        assertEquals(1, s.duplicates)
        assertEquals(listOf(1, 5), play.got.map { it.single().toInt() })
    }

    @Test fun restartingReceptionAcceptsAnyInitialSequence() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(inFrame(200, 1)))
        assertFalse(s.onLinkFrame(inFrame(199, 2)))
        s.stop()
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(inFrame(199, 3)))
        assertTrue(s.onLinkFrame(inFrame(200, 4)))
        assertEquals(0, s.gaps)
        assertEquals(listOf(1, 3, 4), play.got.map { it.single().toInt() })
    }

    @Test fun badFramesAreRejected() {
        s.startRadioToPhone()
        assertFalse(s.onLinkFrame(byteArrayOf(1, 0)))
        assertFalse(s.onLinkFrame(byteArrayOf(1, 0, 3, 1)))
        assertFalse(s.onLinkFrame(byteArrayOf(1, 0, 0)))
        assertEquals(3, s.rejected)
        assertTrue(play.got.isEmpty())
    }

    @Test fun framesIgnoredUnlessRadioToPhone() {
        assertFalse(s.onLinkFrame(inFrame(0, 1)))
        s.startPhoneToRadio()
        assertFalse(s.onLinkFrame(inFrame(0, 1)))
        assertTrue(play.got.isEmpty())
    }

    @Test fun switchingDirectionStopsTheFirst() {
        s.startRadioToPhone()
        s.startPhoneToRadio()
        assertEquals(1, play.stops)
        s.startRadioToPhone()
        assertEquals(1, cap.stops)
    }

    @Test fun faultStopsBothAndBlocksUntilCleared() {
        s.startPhoneToRadio()
        s.fault()
        assertEquals(VoiceDirection.FAULT, s.direction)
        assertEquals(1, cap.stops); assertEquals(1, play.stops)
        cap.frames += byteArrayOf(1)
        assertFalse(s.pump())
        assertFalse(s.startPhoneToRadio())
        assertFalse(s.startRadioToPhone())
        assertTrue(link.sent.isEmpty())
        s.clearFault()
        assertTrue(s.startPhoneToRadio())
    }

    @Test fun maxKeyTimeStopsPhoneToRadio() {
        s.startPhoneToRadio()
        cap.frames += byteArrayOf(1)
        now = 1000
        assertFalse(s.pump())
        assertEquals(VoiceDirection.IDLE, s.direction)
        assertTrue(link.sent.isEmpty())
    }

    @Test fun sequenceWrapsAt256() {
        s.startPhoneToRadio()
        repeat(257) { cap.frames += byteArrayOf(1); s.pump() }
        assertEquals(0, link.sent[256][0].toInt())
    }

    @Test fun radioToPhoneSequenceWrapsFrom255To0() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(inFrame(255, 1)))
        assertTrue(s.onLinkFrame(inFrame(0, 2)))
        assertEquals(2, play.got.size)
        assertArrayEquals(byteArrayOf(2), play.got[1])
        assertEquals(0, s.gaps)
        assertEquals(0, s.duplicates)
        assertEquals(0, s.rejected)
    }

    @Test fun radioToPhoneCountsAGapAcrossWrap() {
        s.startRadioToPhone()
        // 255 and 0 never arrived: 254 -> 1 is a wrapped distance of 3.
        assertTrue(s.onLinkFrame(inFrame(254, 1)))
        assertTrue(s.onLinkFrame(inFrame(1, 2)))
        assertEquals(2, s.gaps)
        assertEquals(2, play.got.size)
        assertEquals(0, s.duplicates)
    }

    @Test fun aMismatchedCodecDoesNotAdvanceTheExpectedSequence() {
        s.startRadioToPhone()
        assertTrue(s.onLinkFrame(wireFrame(10, 0, 1)))
        // Codec 1 is refused, and its sequence 11 must not be consumed as a gap.
        assertFalse(s.onLinkFrame(wireFrame(11, 1, 2)))
        assertTrue(s.onLinkFrame(wireFrame(11, 0, 3)))
        assertEquals(1, s.rejected)
        assertEquals(0, s.gaps)
        assertEquals(0, s.duplicates)
        assertEquals(2, play.got.size)
    }

    @Test fun repeatedStartPhoneToRadioDoesNotRestartTheKeyTimer() {
        s.startPhoneToRadio()
        now = 600
        assertTrue(s.startPhoneToRadio())
        now = 1000
        cap.frames += byteArrayOf(1)
        assertFalse(s.pump())
        assertEquals(VoiceDirection.IDLE, s.direction)
    }

    @Test fun repeatedStartRadioToPhoneKeepsGapTracking() {
        s.startRadioToPhone()
        s.onLinkFrame(inFrame(5, 9))
        assertTrue(s.startRadioToPhone())
        assertFalse(s.onLinkFrame(inFrame(5, 9)))
        assertEquals(1, s.duplicates)
        assertEquals(0, play.stops)
    }
}
