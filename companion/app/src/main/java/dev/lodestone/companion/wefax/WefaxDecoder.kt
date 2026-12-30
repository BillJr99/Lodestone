// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.wefax

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.jvm.Volatile

/**
 * Standalone receive-only WEFAX decoder core. Pure Kotlin: no Android types, no audio source, no
 * storage, nothing transmitted. Feed 12 kHz 16-bit PCM with [push] after [start]; the decoder
 * phase-detects the FM subcarrier, clocks one picture element at a time and packs black pixels into
 * a bounded 1-bit raster.
 *
 * Signal assumptions (NOAA weather.gov marine FAQ): USB, black is 1500 Hz, gray is 1900 Hz and
 * white is 2300 Hz. Scan rate is 120 lines per minute, so one line is 6000 samples at 12 kHz.
 * One line carries [PIXELS_PER_LINE] = 1809 picture elements, and the raster stops at
 * [MAX_LINES] = 1800 lines. A line below the RMS silence threshold is counted as silent and
 * packed as white rather than as chart content.
 *
 * Feed chunks from one capture thread. Snapshot reads share the decoder lock.
 */
class WefaxDecoder(
    /** PCM rate. The phase tables and line timing are built for 12 kHz; other rates throw. */
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    /** Picture elements in one line. 1809 at the assumed scan rate. */
    val pixelsPerLine: Int = PIXELS_PER_LINE,
    /** Hard raster height. Reception stops adding lines at this limit. */
    val maxLines: Int = MAX_LINES,
    /** True when the lower tone (1500 Hz) is black. False swaps black and white. */
    @Volatile var blackIsLow: Boolean = true,
) {
    init {
        require(sampleRateHz == SAMPLE_RATE_HZ) { "WEFAX core expects 12000 Hz PCM" }
        require(pixelsPerLine in 1..PIXELS_PER_LINE && maxLines in 1..MAX_LINES)
    }

    companion object {
        const val SAMPLE_RATE_HZ = 12_000
        const val LINE_RATE_PER_MINUTE = 120
        const val PIXELS_PER_LINE = 1_809
        const val MAX_LINES = 1_800

        /** Centre (gray) frequency of the FM subcarrier. */
        const val GRAY_HZ = 1_900.0

        /** A tone further than this many hertz from gray is a real black or white level. */
        const val UNKNOWN_BAND_HZ = 200.0

        /** Pixel RMS below this is treated as no signal and packed white. */
        const val SILENCE_RMS = 64.0

        /** Single-pole low-pass coefficient for the mixed I and Q arms. */
        const val LOWPASS_ALPHA = 0.25

        /** Both endpoints belong to the unknown band. Unknown pixels render white in either polarity. */
        internal fun classify(hz: Double, rms: Double, blackIsLow: Boolean): Byte = when {
            rms < SILENCE_RMS -> -1
            hz < GRAY_HZ - UNKNOWN_BAND_HZ -> if (blackIsLow) 1 else 0
            hz > GRAY_HZ + UNKNOWN_BAND_HZ -> if (blackIsLow) 0 else 1
            else -> -1
        }

        private const val TWO_PI = 6.283_185_307_179_586

        /** Samples in one 120 LPM line. */
        val SAMPLES_PER_LINE: Int = SAMPLE_RATE_HZ * 60 / LINE_RATE_PER_MINUTE

        /** The 1900 Hz local oscillator repeats every 120 samples at 12 kHz. */
        private const val LO_PERIOD = SAMPLE_RATE_HZ / 100

        private val LO_COS = DoubleArray(LO_PERIOD) { cos(TWO_PI * GRAY_HZ * it / SAMPLE_RATE_HZ) }
        private val LO_SIN = DoubleArray(LO_PERIOD) { sin(TWO_PI * GRAY_HZ * it / SAMPLE_RATE_HZ) }
    }

    /** Packed rows, row-major, most significant bit first within each byte. Bit 1 is black. */
    private val raster = ByteArray((pixelsPerLine * maxLines + 7) / 8)

    /** Per-line flag: 1 when the line carried signal above the silence floor. */
    private val signalLine = ByteArray(maxLines)

    /** Number of complete lines written, at most [maxLines]. */
    val lineCount: Int get() = rasterLines
    @Volatile private var rasterLines = 0

    /** True once reception reached [maxLines] and dropped further lines. */
    val capped: Boolean get() = cappedFlag
    @Volatile private var cappedFlag = false

    /** Lines whose signal stayed under the silence floor. */
    val silentLineCount: Int get() = silentLines
    @Volatile private var silentLines = 0

    /** True between [start] and [stop]. */
    @Volatile var running: Boolean = false
        private set

    // FM discriminator state.
    // The real mixer also produces a sum tone near 3800 Hz. Two three-sample
    // averages suppress it before phase measurement. The common gain cancels in atan2.
    private class Arm {
        private var a = 0.0
        private var b = 0.0
        private var c = 0.0
        private var d = 0.0

        fun filter(x: Double): Double {
            val result = x + 2 * a + 3 * b + 2 * c + d
            d = c
            c = b
            b = a
            a = x
            return result
        }
    }

    private var iFilter = Arm()
    private var qFilter = Arm()
    private var loPhase = 0
    private var iArm = 0.0
    private var qArm = 0.0
    private var previousPhase = 0.0
    private var hasPreviousPhase = false

    // Pixel clock and line assembly.
    private var pixelClock = 0
    private var rowPosition = 0
    private val row = ByteArray(pixelsPerLine) // 1 black, 0 white, -1 unknown
    private var pixelFrequencySum = 0.0
    private var pixelSamples = 0
    private var pixelSquareSum = 0.0
    private var lineSquares = 0.0
    private var lineSamples = 0

    /** Begin a fresh capture. Clears any earlier raster and decoding phase. */
    @Synchronized fun start() {
        clear()
        running = true
    }

    /** Stop consuming audio. The raster and counters stay readable. */
    @Synchronized fun stop() {
        running = false
    }

    /** Forget the raster and all decoder state. Does not change [running]. */
    @Synchronized fun clear() {
        for (i in raster.indices) raster[i] = 0
        for (i in signalLine.indices) signalLine[i] = 0
        rasterLines = 0
        cappedFlag = false
        silentLines = 0
        loPhase = 0
        iFilter = Arm()
        qFilter = Arm()
        iArm = 0.0
        qArm = 0.0
        previousPhase = 0.0
        hasPreviousPhase = false
        pixelClock = 0
        rowPosition = 0
        pixelFrequencySum = 0.0
        pixelSamples = 0
        pixelSquareSum = 0.0
        lineSquares = 0.0
        lineSamples = 0
    }

    /**
     * Decode one buffer of 12 kHz PCM. Samples are consumed in order; a pixel is classified when
     * the exact rational pixel clock reaches it, and a line is packed when its [pixelsPerLine]
     * pixels are complete. Calling this before [start] ignores the samples.
     */
    @Synchronized fun push(samples: ShortArray) {
        if (!running || cappedFlag) return
        for (sample in samples) {
            val x = sample.toDouble()
            lineSquares += x * x
            lineSamples++
            pixelSquareSum += x * x

            // Mix with the 1900 Hz local oscillator and low-pass both arms. The tones land at
            // -400 Hz (black) and +400 Hz (white) around DC.
            iArm += (x * LO_COS[loPhase] - iArm) * LOWPASS_ALPHA
            qArm += (x * LO_SIN[loPhase] - qArm) * LOWPASS_ALPHA
            loPhase = if (loPhase + 1 == LO_PERIOD) 0 else loPhase + 1

            // Instantaneous frequency from the phase step of the baseband phasor.
            val phase = atan2(qFilter.filter(qArm), iFilter.filter(iArm))
            if (hasPreviousPhase) {
                var step = phase - previousPhase
                if (step > PI) step -= TWO_PI else if (step < -PI) step += TWO_PI
                // The mixer puts the black tone below gray, so the sign is negative:
                // frequency = gray - phase step scaled to hertz.
                pixelFrequencySum += GRAY_HZ - step * sampleRateHz / TWO_PI
                pixelSamples++
            }
            previousPhase = phase
            hasPreviousPhase = true

            // Exact rational pixel clock: pixelsPerLine emissions per SAMPLES_PER_LINE samples.
            pixelClock += pixelsPerLine
            while (pixelClock >= SAMPLES_PER_LINE) {
                pixelClock -= SAMPLES_PER_LINE
                finishPixel()
                if (rowPosition == pixelsPerLine) finishLine()
                if (cappedFlag) return
            }
        }
    }

    /** Classify and store one picture element. Unknown levels become white and are not signal. */
    private fun finishPixel() {
        val rms = if (pixelSamples == 0) 0.0 else sqrt(pixelSquareSum / pixelSamples)
        val average = if (pixelSamples == 0) GRAY_HZ else pixelFrequencySum / pixelSamples
        row[rowPosition++] = classify(average, rms, blackIsLow)
        pixelFrequencySum = 0.0
        pixelSamples = 0
        pixelSquareSum = 0.0
    }

    /** Decide whether the line held signal, pack it, and honour the line cap. */
    private fun finishLine() {
        rowPosition = 0
        val rms = if (lineSamples == 0) 0.0 else sqrt(lineSquares / lineSamples)
        lineSquares = 0.0
        lineSamples = 0
        val signal = rms >= SILENCE_RMS
        if (!signal) silentLines++
        signalLine[rasterLines] = if (signal) 1 else 0
        // Pack one row, unknown pixels as white. Bit 1 is black, most significant first.
        val base = rasterLines * pixelsPerLine
        for (pixel in 0 until pixelsPerLine) {
            val black = signal && row[pixel] == 1.toByte()
            if (black) {
                val index = base + pixel
                raster[index / 8] = (raster[index / 8].toInt() or (1 shl (7 - index % 8))).toByte()
            }
        }
        rasterLines++
        if (rasterLines == maxLines) {
            cappedFlag = true
            running = false
        }
    }

    /** Copy of the packed raster, [lineCount] lines worth. Caller may keep or export it. */
    @Synchronized fun snapshot(): ByteArray = raster.copyOf((rasterLines * pixelsPerLine + 7) / 8)

    /** One unpacked line as 0/1 bytes, 1 for black. Unknown and silent pixels read as 0. */
    @Synchronized fun line(index: Int): ByteArray {
        require(index in 0 until rasterLines)
        val out = ByteArray(pixelsPerLine)
        val base = index * pixelsPerLine
        for (pixel in 0 until pixelsPerLine) {
            val bit = raster[(base + pixel) / 8].toInt() shr (7 - (base + pixel) % 8) and 1
            out[pixel] = bit.toByte()
        }
        return out
    }

    /** True when line [index] carried signal above the silence floor. */
    @Synchronized fun hasSignal(index: Int): Boolean {
        require(index in 0 until rasterLines)
        return signalLine[index] == 1.toByte()
    }
}
