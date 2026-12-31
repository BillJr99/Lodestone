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
    // --- synthetic line-alignment and raster regressions (host tests only) ---------

    /** A 300-sample black preamble ends at the same picture element on every line, even when the
     *  carrier phase resets at each line boundary. */
    @Test fun lineStartMarkerEndsAtTheSamePixelAcrossCarrierPhases() {
        val lines = 5
        val audio = ShortArray(lines * WefaxDecoder.SAMPLES_PER_LINE)
        for (i in 0 until lines) {
            val phase = i * PI / 3
            for (t in 0 until WefaxDecoder.SAMPLES_PER_LINE) {
                val hz = if (t < 300) 1500 else 2300
                audio[i * WefaxDecoder.SAMPLES_PER_LINE + t] =
                    (16000 * sin(2 * PI * hz * t / 12000 + phase)).toInt().toShort()
            }
        }
        val d = WefaxDecoder()
        d.start()
        d.push(audio)
        assertEquals(lines, d.lineCount)
        val ends = mutableListOf<Int>()
        for (i in 0 until lines) {
            assertTrue("line $i signal", d.hasSignal(i))
            val row = d.line(i)
            val last = row.indexOfLast { it.toInt() == 1 }
            assertTrue("line $i preamble end $last", last in 87..93)
            for (x in 96 until row.size) assertEquals("line $i tail pixel $x", 0, row[x].toInt())
            ends += last
        }
        val spread = ends.sorted().let { it.last() - it.first() }
        assertTrue("preamble sheared: $ends", spread <= 2)
    }

    /** A mid-line stripe keeps its columns across lines drawn with different carrier phases. */
    @Test fun verticalStripeKeepsItsColumnsAcrossCarrierPhases() {
        val lines = 4
        val startSample = 200 * WefaxDecoder.SAMPLES_PER_LINE / WefaxDecoder.PIXELS_PER_LINE
        val endSample = 300 * WefaxDecoder.SAMPLES_PER_LINE / WefaxDecoder.PIXELS_PER_LINE
        val audio = ShortArray(lines * WefaxDecoder.SAMPLES_PER_LINE)
        for (i in 0 until lines) {
            val phase = i * PI / 3
            for (t in 0 until WefaxDecoder.SAMPLES_PER_LINE) {
                val hz = if (t in startSample until endSample) 1500 else 2300
                audio[i * WefaxDecoder.SAMPLES_PER_LINE + t] =
                    (16000 * sin(2 * PI * hz * t / 12000 + phase)).toInt().toShort()
            }
        }
        val d = WefaxDecoder()
        d.start()
        d.push(audio)
        assertEquals(lines, d.lineCount)
        assertEquals(0, d.silentLineCount)
        val starts = mutableListOf<Int>()
        val ends = mutableListOf<Int>()
        for (i in 0 until lines) {
            assertTrue("line $i signal", d.hasSignal(i))
            val row = d.line(i)
            val from = row.withIndex().firstOrNull { it.index >= 8 && it.value.toInt() == 1 }?.index ?: -1
            val to = row.indexOfLast { it.toInt() == 1 }
            assertTrue("line $i stripe start $from", from in 197..205)
            assertTrue("line $i stripe end $to", to in 294..304)
            assertTrue("line $i stripe width ${to - from + 1}", to - from + 1 in 95..105)
            starts += from
            ends += to
        }
        val startSpread = starts.sorted().let { it.last() - it.first() }
        val endSpread = ends.sorted().let { it.last() - it.first() }
        assertTrue("stripe sheared: starts $starts", startSpread <= 2)
        assertTrue("stripe sheared: ends $ends", endSpread <= 2)
    }

    /** One unpacked snapshot row, straight from the packed raster. */
    private fun snapshotBits(image: ByteArray, lineIndex: Int): BooleanArray {
        val out = BooleanArray(WefaxDecoder.PIXELS_PER_LINE)
        val base = lineIndex * WefaxDecoder.PIXELS_PER_LINE
        for (x in out.indices) {
            val index = base + x
            out[x] = ((image[index / 8].toInt() shr (7 - index % 8)) and 1) == 1
        }
        return out
    }

    @Test fun unpackedRowsMatchSnapshotAndSignal() {
        val d = WefaxDecoder(maxLines = 3)
        d.start()
        d.push(tone(1500))
        d.push(tone(1900))                                  // gray: signal above silence, no black pixels
        d.push(tone(1500))
        assertEquals(3, d.lineCount)
        assertTrue(d.capped)
        assertEquals(0, d.silentLineCount)
        val image = d.snapshot()
        assertEquals((3 * WefaxDecoder.PIXELS_PER_LINE + 7) / 8, image.size)
        assertEquals(679, image.size)
        assertEquals(0, image.last().toInt() and 0x1F)       // three used bits in the final byte
        val full = Array(d.lineCount) { d.line(it) }
        for (i in 0 until d.lineCount) {
            val bits = snapshotBits(image, i)
            val row = d.line(i)
            for (x in 0 until WefaxDecoder.PIXELS_PER_LINE) {
                assertEquals("snapshot row $i pixel $x", row[x].toInt() == 1, bits[x])
            }
            assertTrue("line $i signal", d.hasSignal(i))
        }
        for (x in 8 until WefaxDecoder.PIXELS_PER_LINE) {   // ignore the bounded startup transient
            assertTrue("row 0 pixel $x", full[0][x].toInt() == 1)
            assertFalse("row 1 pixel $x", full[1][x].toInt() == 1)
            assertTrue("row 2 pixel $x", full[2][x].toInt() == 1)
        }
    }

    /** A silent line stays blank, is counted, and never claims signal. */
    @Test fun silentLineIsCountedAndBlank() {
        val d = WefaxDecoder(maxLines = 3)
        d.start()
        d.push(tone(1500))
        d.push(ShortArray(WefaxDecoder.SAMPLES_PER_LINE))
        d.push(tone(1500))
        assertEquals(3, d.lineCount)
        assertTrue(d.hasSignal(0))
        assertFalse(d.hasSignal(1))
        assertTrue(d.hasSignal(2))
        assertEquals(1, d.silentLineCount)
        assertFalse(d.line(1).any { it.toInt() == 1 })
        assertTrue(d.line(0).any { it.toInt() == 1 })
        assertTrue(d.line(2).any { it.toInt() == 1 })
        assertEquals((3 * WefaxDecoder.PIXELS_PER_LINE + 7) / 8, d.snapshot().size)
    }

    /** The pixel clock, not a marker detector: a long run whose carrier phase rotates every line still puts the
     *  black-to-white transition on the same columns, with no shear from line to line. */
    @Test fun pixelClockKeepsTransitionAlignedAcrossRotatingPhases() {
        val lines = 40
        val audio = ShortArray(lines * WefaxDecoder.SAMPLES_PER_LINE)
        for (i in 0 until lines) {
            val phase = i * PI / 7.0
            for (t in 0 until WefaxDecoder.SAMPLES_PER_LINE) {
                val hz = if (t < 300) 1500 else 2300
                audio[i * WefaxDecoder.SAMPLES_PER_LINE + t] =
                    (16000 * sin(2 * PI * hz * t / 12000 + phase)).toInt().toShort()
            }
        }
        val d = WefaxDecoder()
        d.start()
        d.push(audio)
        assertEquals(lines, d.lineCount)
        val ends = mutableListOf<Int>()
        for (i in 0 until lines) {
            assertTrue("line $i signal", d.hasSignal(i))
            val row = d.line(i)
            val last = row.indexOfLast { it.toInt() == 1 }
            assertTrue("line $i transition end $last", last in 87..93)
            for (x in 96 until row.size) assertEquals("line $i tail pixel $x", 0, row[x].toInt())
            ends += last
        }
        val spread = ends.sorted().let { it.last() - it.first() }
        assertTrue("transition sheared over $lines lines: $ends", spread <= 2)
    }

    @Test fun defaultRasterCapsAndMatchesSnapshot() {
        val d = WefaxDecoder()
        d.start()
        val black = tone(1500)
        repeat(WefaxDecoder.MAX_LINES) { d.push(black) }
        assertEquals(WefaxDecoder.MAX_LINES, d.lineCount)
        assertTrue(d.capped)
        assertFalse(d.running)
        val image = d.snapshot()
        assertEquals(407025, image.size)
        for (i in listOf(0, 1, WefaxDecoder.MAX_LINES / 2, WefaxDecoder.MAX_LINES - 1)) {
            val bits = snapshotBits(image, i)
            val row = d.line(i)
            for (x in 0 until WefaxDecoder.PIXELS_PER_LINE) {
                assertEquals("snapshot row $i pixel $x", row[x].toInt() == 1, bits[x])
            }
            assertTrue("line $i signal", d.hasSignal(i))
        }
    }

    @Test fun snapshotIsIndependentOfNewLinesAndCallerEdits() {
        val d = WefaxDecoder(maxLines = 2)
        d.start()
        assertTrue(d.snapshot().isEmpty())
        d.push(tone(1500))
        val first = d.snapshot()
        val saved = first.copyOf()
        d.push(tone(1500))
        assertTrue(first.contentEquals(saved))
        val both = d.snapshot()
        val expected = both.copyOf()
        both.fill(0)
        assertTrue(expected.any { it.toInt() != 0 })
        assertTrue(d.snapshot().contentEquals(expected))
    }
}
