package dev.lodestone.companion.rtty

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * RTTY from receiver audio: 45.45 baud, 170 Hz shift, ITA2 with the US figures arrangement.
 *
 * Receive only. The audio is read and decoded, never stored, and nothing here transmits, keys the radio or
 * writes storage. The phone side exists because the radio's flash is nearly full.
 *
 * A correlator at each tone mixes the signal down and averages over a window a little shorter than a bit, so
 * the two tone envelopes follow the signal. Their difference is the discriminator. Every zero crossing of
 * the discriminator resets the bit clock, so a signal a few hertz off frequency, a little noisy, or a little
 * off speed still decodes; each bit is read half a period after the crossing. A character ends at the first
 * stop sample, so one stop bit and two stop bits both decode.
 */
data class RttyConfig(
    /**
     * The symbol rate in whole baud. 45 is the amateur 45.45 baud standard rounded down. The bit
     * period restarts at each tone change, so the clock follows the signal's own edges rather than
     * free-running at this rate; the ~1% difference is absorbed that way.
     */
    val baud: Int = 45,
    /** The mark (binary 1) tone in hertz. */
    val markHz: Int = 2_125,
    /** The space (binary 0) tone in hertz. */
    val spaceHz: Int = 2_295,
    /** The correlator's averaging length, in samples. */
    val average: Int = 48,
) {
    init {
        require(baud > 0)
        require(markHz > 0 && spaceHz > 0 && markHz != spaceHz)
        require(average > 0)
    }
}

/** One decoded ITA2 character. A code with no entry on the current page produces nothing at all. */
data class RttyChar(
    val code: Int,
    val text: Char,
    /** The mean distance of the five data bits from zero, as a fraction of the signal level. */
    val confidence: Double,
)

/**
 * Streaming RTTY decoder. Feed PCM at [rateHz] with [push], one buffer at a time, in any split; each
 * character is handed to [found] as it is decoded. [finish] closes an interrupted transmission.
 */
class RttyDecoder(
    private val rateHz: Int,
    private val config: RttyConfig = RttyConfig(),
    /** True when the tones are reversed: the space tone carries mark and the mark tone carries space. */
    private val reverse: Boolean = false,
) {
    private val markStep = phase(config.markHz)
    private val spaceStep = phase(config.spaceHz)
    /** Samples per bit at the configured baud. */
    private val nominalPeriod = (rateHz.toDouble() / config.baud).roundToInt().coerceAtLeast(8)

    /**
     * The bit period actually in force. Every edge resets the clock but does not move it: a transmitter
     * whose clock is a few percent slow would otherwise drift its later bits out of the sampling point.
     * Instead each measured edge spacing eases this toward what the signal says, within a band around
     * [nominalPeriod], and [half] follows it.
     */
    private var period = nominalPeriod
        private set
    private var half = period / 2
        private set

    /** How far [period] may leave [nominalPeriod]: half again, or twice as long. */
    private val shortestPeriod = max(8, nominalPeriod / 2)
    private val longestPeriod = nominalPeriod * 2

    /** Sample index of the most recent discriminator zero crossing, used to measure a bit's width. */
    private var lastEdgeSample = -1
    private val average = config.average.coerceIn(1, 4096)

    /** Samples the residual energy is averaged over, about four bits. */
    private val residualAverage = (average * 4).coerceIn(8, 16_384)

    private var markPhase = 0L
    private var spacePhase = 0L
    private var markI = 0.0
    private var markQ = 0.0
    private var spaceI = 0.0
    private var spaceQ = 0.0
    private var markPower = 0.0
    private var spacePower = 0.0
    private var louderTone = 0.0
    private var windowPower = 0.0

    private var clock = 0
    private var previous = 0.0
    private var bits = 0
    private var word = 0
    private var shift = LTRS

    /** Running sample index; [lastEdgeSample] is one point on it. */
    private var sampleIndex = 0
    private var confidenceSum = 0.0
    private var confidenceCount = 0

    /** Characters decoded so far. */
    var chars = 0
        private set

    /** Bits taken so far, including start and stop bits. */
    var bitsDecoded = 0
        private set

    /** Feed one buffer of 16-bit PCM samples at [rateHz]. */
    fun push(samples: ShortArray, found: (RttyChar) -> Unit) {
        for (sample in samples) step(sample.toInt(), found)
    }

    /**
     * Close an interrupted transmission: drop the half-read frame and return to the letters page.
     * Nothing is in hand once the frame is dropped, so there is no character left to emit.
     */
    fun finish(found: (RttyChar) -> Unit) {
        bits = 0
        word = 0
        shift = LTRS
        confidenceSum = 0.0
        confidenceCount = 0
    }

    private fun step(sample: Int, found: (RttyChar) -> Unit) {
        correlate(sample)
        val now = discriminator()
        // Peak-to-average ratio of the louder tone against the window. One tone holds a real line, so
        // the ratio is high; noise shares its energy evenly and stays near one no matter the level.
        // The absolute floor still catches digital silence.
        val share = 2.0 * louderTone / (average * average * windowPower)
        if (louderTone < SILENCE_FLOOR || windowPower <= 0.0 || share < TONE_SHARE) {
            // Out of signal: stop counting a bit period and forget the half-read frame, so noise
            // cannot open one. The tone averages keep running to stay centred when signal returns.
            bits = 0
            word = 0
            clock = 0
            previous = 0.0
            lastEdgeSample = -1
            return
        }
        sampleIndex++
        val crossing = previous < 0 && now >= 0 || previous > 0 && now <= 0
        // A crossing only resets the clock when it carries enough signal to be a real bit edge: a
        // weak wiggle near the correlator's zero must not move the sampling point, or a quiet start
        // bit loses its place and whole characters drop.
        val realEdge = crossing && abs(now) > EDGE_FLOOR * average.toDouble()
        if (realEdge) {
            if (bits > 0 && lastEdgeSample >= 0) {
                val gap = sampleIndex - lastEdgeSample
                if (gap >= 2) {
                    val steps = max(1, round(gap.toDouble() / period).toInt())
                    val measured = gap.toDouble() / steps
                    period = min(longestPeriod, max(shortestPeriod,
                        (period * SMOOTHING + measured).toInt() / (SMOOTHING + 1)))
                    half = period / 2
                }
            }
            lastEdgeSample = sampleIndex
            clock = 0
        }
        if (clock == half) {
            takeBit(now, found)
        }
        clock++
        if (clock >= period) clock -= period
        previous = now
    }

    /** The space power minus the mark power, or the reverse when [reverse] is set. */
    private fun discriminator(): Double = if (reverse) markPower - spacePower else spacePower - markPower

    private fun correlate(sample: Int) {
        markPhase += markStep
        spacePhase += spaceStep
        if (markPhase >= PHASE) markPhase -= PHASE
        if (spacePhase >= PHASE) spacePhase -= PHASE
        markI += sample * cosine(markPhase) - markI / average
        markQ += sample * sine(markPhase) - markQ / average
        spaceI += sample * cosine(spacePhase) - spaceI / average
        spaceQ += sample * sine(spacePhase) - spaceQ / average
        markPower = markI * markI + markQ * markQ
        spacePower = spaceI * spaceI + spaceQ * spaceQ
        // Slow averages for the framing gate only: about four bits. A short average lets one loud
        // burst look like signal and open a frame, which is how long noise used to decode.
        louderTone += (max(markPower, spacePower) - louderTone) / residualAverage
        windowPower += (sample.toDouble() * sample - windowPower) / residualAverage
    }

    private fun takeBit(value: Double, found: (RttyChar) -> Unit) {
        // The discriminator is the space power minus the mark power, so a mark (binary 1) reads negative.
        val bit = if (value < 0) 1 else 0
        if (bits == 0 && bit == 1) return // a start bit must be space
        bitsDecoded++
        if (bits == 0) {
            bits = 1
            word = 0
            confidenceSum = 0.0
            confidenceCount = 0
            return
        }
        if (bits <= 5) {
            word = word or (bit shl (bits - 1))
            confidenceSum += abs(value)
            confidenceCount++
        }
        bits++
        // The first stop sample ends the character: a second stop bit is ignored, so a 1-stop-bit and a
        // 1.5-stop-bit transmission decode as well as the 2-stop-bit line format.
        if (bits < 7) return
        bits = 0
        if (bit == 0) return // a stop bit must be mark
        emit(word, found)
    }

    private fun emit(code: Int, found: (RttyChar) -> Unit) {
        when (code) {
            LTRS -> shift = LTRS
            FIGS -> shift = FIGS
            else -> {
                // A code with no entry on this page prints nothing; there is never a substitute
                // character. On the letters page 0x05 is S; on the figures page it is BEL, which the
                // table does carry, so only an absent entry is silent here.
                val text = (if (shift == FIGS) FIGURES else LETTERS)[code] ?: return
                chars++
                found(RttyChar(
                    code,
                    text,
                    if (confidenceCount == 0) 0.0 else confidenceSum / confidenceCount / (markPower + spacePower + 1.0),
                ))
            }
        }
    }

    private fun phase(frequency: Int): Long = (frequency.toLong() shl 32) / rateHz

    private fun cosine(phase: Long): Double = cos(2 * PI * phase / PHASE.toDouble())

    private fun sine(phase: Long): Double = sin(2 * PI * phase / PHASE.toDouble())

    companion object {
        private const val PHASE = 1L shl 32

        /** Absolute floor below which the window is treated as digital silence. */
        private const val SILENCE_FLOOR = 1.0e6

        /** How heavily an edge measurement outweighs the current period: three parts old, one part new. */
        private const val SMOOTHING = 3

        /** Share of the window's energy that must sit in the two tones for framing to run. */
        /** Fraction of a steady tone's discriminator swing a crossing must carry to be a bit edge. */
        private const val EDGE_FLOOR = 0.15

        private const val TONE_SHARE = 0.25

        /** Shift to letters. */
        const val LTRS = 0x1F

        /** Shift to figures. */
        const val FIGS = 0x1B

        /** The figures code for a character with no ITA2 equivalent: a question mark. */
        const val UNKNOWN_CHAR: Int = 0x19

        /** Carriage return, in both shifts. */
        const val CR = 0x08

        /** Line feed, in both shifts. */
        const val LF = 0x02

        /** Code point of the space character. */
        const val SPACE = 0x04

        /**
         * The letters shift, ITA2, first data bit as the least significant bit: code point to character.
         * A null entry is not a letter. NUL (0x00), FIGS (0x1B) and LTRS (0x1F) are non-printing.
         * Source: the published ITA2 / US-TTY table (patrick.lidstone.net RTTY reproduction spec, both
         * pages), which matches fldigi's default figures set.
         */
        val LETTERS: Array<Char?> = arrayOfNulls<Char>(32).also {
            it[0x03] = 'A'; it[0x19] = 'B'; it[0x0E] = 'C'; it[0x09] = 'D'; it[0x01] = 'E'
            it[0x0D] = 'F'; it[0x1A] = 'G'; it[0x14] = 'H'; it[0x06] = 'I'; it[0x0B] = 'J'
            it[0x0F] = 'K'; it[0x12] = 'L'; it[0x1C] = 'M'; it[0x0C] = 'N'; it[0x18] = 'O'
            it[0x16] = 'P'; it[0x17] = 'Q'; it[0x0A] = 'R'; it[0x05] = 'S'; it[0x10] = 'T'
            it[0x07] = 'U'; it[0x1E] = 'V'; it[0x13] = 'W'; it[0x1D] = 'X'; it[0x11] = 'Z'
            it[0x15] = 'Y'; it[SPACE] = ' '; it[0x08] = '\r'; it[0x02] = '\n'
        }

        /**
         * The figures shift, US arrangement: code point to character. A null entry is not a figure.
         * The US set moves eight figures from ITA2: D, F, G, H, J, S, V and Z; Z is '"' and Y is '6'.
         * Carriage return, line feed and space read in both shifts, as on the wire.
         */
        val FIGURES: Array<Char?> = arrayOfNulls<Char>(32).also {
            it[0x03] = '-'; it[0x19] = '?'; it[0x0E] = ':'; it[0x0D] = '!'; it[0x01] = '3'
            it[0x1A] = '&'; it[0x14] = '#'; it[0x06] = '8'; it[0x0B] = '\''; it[0x0F] = '('
            it[0x12] = ')'; it[0x1C] = '.'; it[0x0C] = ','; it[0x18] = '9'; it[0x16] = '0'
            it[0x17] = '1'; it[0x0A] = '4'; it[0x10] = '5'; it[0x07] = '7'; it[0x1E] = ';'
            it[0x13] = '2'; it[0x1D] = '/'; it[0x11] = '"'; it[0x15] = '6'; it[SPACE] = ' '
            it[0x09] = '$'; it[0x05] = '\u0007'; it[0x08] = '\r'; it[0x02] = '\n'
        }
    }
}

/**
 * Encode text as ITA2 with the US figures arrangement: a FIGS shift before each run of figures and an LTRS
 * shift before each run of letters. Spaces, carriage returns and line feeds need no shift.
 */
fun encode(text: String): IntArray {
    val out = ArrayList<Int>()
    var figures = false
    for (character in text) {
        val upper = if (character in 'a'..'z') character.uppercaseChar() else character
        val letter = RttyDecoder.LETTERS.indexOfFirst { it == upper }
        val figure = RttyDecoder.FIGURES.indexOfFirst { it == upper }
        when {
            upper == '\r' -> out.add(RttyDecoder.CR)
            upper == '\n' -> out.add(RttyDecoder.LF)
            upper == ' ' -> {
                if (figures) { out.add(RttyDecoder.LTRS); figures = false }
                out.add(RttyDecoder.SPACE)
            }
            letter >= 0 -> {
                if (figures) { out.add(RttyDecoder.LTRS); figures = false }
                out.add(letter)
            }
            else -> {
                if (!figures) { out.add(RttyDecoder.FIGS); figures = true }
                // A character with no ITA2 equivalent reads as a question mark, never an invalid code.
                out.add(if (figure >= 0) figure else RttyDecoder.UNKNOWN_CHAR)
            }
        }
    }
    return out.toIntArray()
}
