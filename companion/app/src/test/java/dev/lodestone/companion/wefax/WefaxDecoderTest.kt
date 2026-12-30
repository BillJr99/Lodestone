// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.wefax

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class WefaxDecoderTest {
    private fun tone(hz: Int) = ShortArray(6000) { (16000 * sin(2 * PI * hz * it / 12000)).toInt().toShort() }

    @Test fun usbPolarityAndChunking() {
        val d = WefaxDecoder()
        d.start()
        val samples = tone(1500) + tone(2300) + tone(1500)
        for (i in samples.indices step 257) d.push(samples.copyOfRange(i, minOf(i + 257, samples.size)))
        assertEquals(3, d.lineCount)
        val counts = List(3) { d.line(it).sum() }
        assertTrue(d.hasSignal(0))
        assertTrue(counts[0] > 1790 && counts[1] < 19 && counts[2] > 1790)
        assertEquals(679, d.snapshot().size)
    }

    @Test fun exactLimitStopsWithoutAnotherLine() {
        val d = WefaxDecoder(maxLines = 2)
        d.start()
        d.push(ShortArray(11999))
        assertEquals(1, d.lineCount)
        d.push(shortArrayOf(0))
        assertEquals(2, d.silentLineCount)
        assertFalse(d.hasSignal(1))
        assertTrue(d.capped)
        assertFalse(d.running)
    }

    @Test fun reverseAndRestart() {
        val d = WefaxDecoder(blackIsLow = false)
        d.start()
        d.push(tone(2300))
        assertTrue(d.line(0).sum() > 1790)
        d.start()
        d.push(ShortArray(6000))
        assertEquals(0, d.line(0).sum())
    }

    @Test fun silenceAndLowNoiseAreBlank() {
        val d = WefaxDecoder()
        d.start()
        d.push(ShortArray(6000) { ((it * 17 % 61) - 30).toShort() })
        assertFalse(d.hasSignal(0))
        assertEquals(0, d.line(0).sum())
    }

    @Test fun snapshotsExcludePartialLinesAndSurviveRestart() {
        val d = WefaxDecoder()
        d.start()
        d.push(tone(1500) + ShortArray(5999))
        val before = d.snapshot()
        assertEquals(227, before.size)
        assertEquals(0, before.last().toInt() and 127)
        d.stop()
        d.push(tone(1500))
        assertEquals(1, d.lineCount)
        d.start()
        assertEquals(0, d.snapshot().size)
        assertTrue(before.any { it != 0.toByte() })
    }

    @Test fun noRowBeyondTheFullCaptureBudget() {
        val d = WefaxDecoder()
        d.start()
        val black = tone(1500)
        repeat(1801) { d.push(black) }
        assertEquals(1800, d.lineCount)
        assertEquals(407025, d.snapshot().size)
        assertTrue(d.capped)
    }
    @Test fun everyRowRemainsBlackThroughTheLimit() {
        val d = WefaxDecoder()
        d.start()
        val black = tone(1500)
        repeat(1800) { i ->
            d.push(black)
            assertTrue(d.hasSignal(i))
            // Allow one startup miss in the first 16 samples (five pixels), never later.
            val row = d.line(i)
            val warmup = if (i == 0) 5 else 0
            if (i == 0) assertTrue(row.take(warmup).sum() >= 4)
            for (x in warmup until row.size) {
                if (row[x].toInt() != 1) fail("unexpected white pixel at $x on line $i")
            }
            if (i == 1798) {
                val image = d.snapshot()
                assertEquals(406799, image.size)
                assertEquals(254, image.last().toInt() and 255)
            }
        }
        assertEquals(407025, d.snapshot().size)
        assertEquals(-1, d.snapshot().last().toInt())
    }

    @Test fun chunkSizesDoNotChangeTheImage() {
        val audio = tone(1510) + tone(2290) + tone(1500)
        val d = WefaxDecoder()
        d.start()
        d.push(audio)
        val expected = d.snapshot()
        assertTrue(d.line(0).sum() > 1790)
        assertTrue(d.line(1).sum() < 19)
        for (size in listOf(1, 3, 997, 6000, 6001)) {
            d.start()
            for (i in audio.indices step size) d.push(audio.copyOfRange(i, minOf(i + size, audio.size)))
            assertArrayEquals(expected, d.snapshot())
        }
    }

    @Test fun restartAfterCapAndClearPartialRow() {
        val d = WefaxDecoder(maxLines = 1)
        d.start()
        d.push(tone(1500))
        assertTrue(d.capped)
        d.start()
        assertFalse(d.capped)
        d.push(tone(1500).copyOf(3000))
        d.clear()
        d.push(ShortArray(6000))
        assertEquals(1, d.lineCount)
        assertFalse(d.hasSignal(0))
        assertEquals(0, d.line(0).sum())
    }

    @Test fun silentHalfDoesNotRepeatTheLastTone() {
        val d = WefaxDecoder()
        d.start()
        d.push(tone(1500).copyOf(3000) + ShortArray(3000))
        assertTrue(d.hasSignal(0))
        assertTrue(d.line(0).take(900).sum() > 890)
        assertEquals(0, d.line(0).takeLast(900).sum())
    }

    @Test fun polaritySwitchAffectsOnlyLaterPixels() {
        val d = WefaxDecoder()
        val half = tone(1500).copyOf(3000)
        d.start()
        d.push(half)
        d.blackIsLow = false
        d.push(half)
        assertTrue(d.line(0).take(900).sum() > 890)
        assertEquals(0, d.line(0).takeLast(900).sum())
    }

    @Test fun snapshotsMatchTheSerialPrefixDuringCapture() {
        val audio = tone(1500) + tone(2300)
        val reference = WefaxDecoder()
        reference.start()
        val frames = List(40) { reference.push(audio); reference.snapshot() }
        val d = WefaxDecoder()
        d.start()
        val worker = java.util.concurrent.FutureTask<Unit> { repeat(40) { d.push(audio) } }
        Thread(worker).start()
        var previous = 0
        do {
            val image = d.snapshot()
            val lines = d.lineCount
            assertTrue(lines >= previous)
            previous = lines
            if (image.isNotEmpty()) assertArrayEquals(frames.first { it.size == image.size }, image)
            if (lines > 0) {
                assertTrue(d.hasSignal(lines - 1))
                assertArrayEquals(reference.line(lines - 1), d.line(lines - 1))
            }
            Thread.yield()
        } while (!worker.isDone)
        worker.get()
        assertArrayEquals(reference.snapshot(), d.snapshot())
    }

    @Test fun lineRmsThresholdIncludesExactly64() {
        val d = WefaxDecoder()
        d.start()
        for (level in 63..65) d.push(ShortArray(6000) { level.toShort() })
        assertFalse(d.hasSignal(0))
        assertTrue(d.hasSignal(1))
        assertTrue(d.hasSignal(2))
    }

    @Test fun nearBandEdgesOnBothPolarities() {
        val errors = mutableListOf<String>()
        for (low in listOf(true, false)) {
            val d = WefaxDecoder(blackIsLow = low)
            for (hz in listOf(1690, 1710, 2090, 2110)) {
                d.start()
                val samples = tone(hz)
                d.push(samples)
                d.push(samples)
                assertTrue(d.hasSignal(1))
                val count = d.line(1).sum()
                val black = if (low) hz < 1700 else hz > 2100
                val wrong = if (black) 1809 - count else count
                if (wrong > 18) errors += "low=$low hz=$hz wrong=$wrong/1809"
            }
        }
        assertTrue(errors.joinToString(), errors.isEmpty())
    }

    @Test fun steadyGrayStaysBlankOnBothPolarities() {
        for (low in listOf(true, false)) {
            val d = WefaxDecoder(blackIsLow = low)
            for (hz in listOf(1800, 1900, 2000)) {
                d.start()
                val samples = tone(hz)
                repeat(12) { d.push(samples) }
                for (i in 1 until d.lineCount) {
                    assertTrue(d.hasSignal(i))
                    assertEquals("gray $hz line $i", 0, d.line(i).sum())
                }
            }
        }
    }

    @Test fun startupErrorsStayInTheFirstFivePixelsAtEightPhases() {
        for (phase in 0..7) for (hz in listOf(1500, 2300)) {
            val d = WefaxDecoder()
            d.start()
            val samples = ShortArray(6000) {
                (16000 * sin(2 * PI * hz * it / 12000 + phase * PI / 4)).toInt().toShort()
            }
            d.push(samples)
            val expected = if (hz == 1500) 1 else 0
            for ((x, pixel) in d.line(0).withIndex()) {
                if (x >= 5 && pixel.toInt() != expected) fail("phase $phase Hz $hz pixel $x")
            }
        }
    }

    @Test fun exactBandEndpointsAreUnknownRegardlessOfPolarity() {
        for (low in listOf(true, false)) {
            for (hz in listOf(1700.0, 1900.0, 2100.0)) {
                assertEquals(-1, WefaxDecoder.classify(hz, 500.0, low).toInt())
            }
        }
    }
}
