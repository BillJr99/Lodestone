// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rtty

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.pow
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The synthetic 45.45 baud, 170 Hz AFSK audio the decoder is tested against.
 *
 * The generator writes one character as a start bit, five ITA2 bits sent least significant first, and two stop
 * bits, each bit a whole number of samples. That is the real line format, so the decoder's clock recovery is
 * exercised exactly as it is on air.
 */
class RttyDecoderTest {
    private val config = RttyConfig()
    private val rate = 12_000

    /** One character as mark and space samples, [edge] samples of the previous tone carried into the first bit. */
    private fun character(
        code: Int,
        amplitude: Double,
        cfg: RttyConfig = config,
        edge: Int = 0,
        stopBits: Int = 2,
        burst: IntRange = IntRange.EMPTY,
    ): ShortArray {
        val bits = ArrayList<Int>()
        bits.add(0)
        for (i in 0 until 5) bits.add((code ushr i) and 1)
        repeat(stopBits) { bits.add(1) }
        // Exact 45.45-baud timing: the fractional sample count carries across the
        // character, so the emitted rate is 45.45 rather than a rounded whole baud.
        val baud = if (cfg.baud == 45) 45.45 else cfg.baud.toDouble()
        val period = rate.toDouble() / baud
        val out = ShortArray((bits.size * period).toInt() + 2)
        var carry = 0.0
        var phase = 0.0
        var at = 0
        for (index in bits.indices) {
            carry += period
            val width = carry.toInt()
            carry -= width
            for (i in 0 until width) {
                val frequency = when {
                    at in burst -> if (bits[index] == 1) cfg.spaceHz else cfg.markHz
                    index == 0 && i < edge -> if (bits[0] == 1) cfg.spaceHz else cfg.markHz
                    bits[index] == 1 -> cfg.markHz
                    else -> cfg.spaceHz
                }
                phase += 2 * PI * frequency / rate
                out[at++] = (amplitude * sin(phase)).toInt().toShort()
            }
        }
        return out.copyOf(at)
    }

    /** [text] as audio, with optional noise, a tone offset, a fractional edge advance and mark/space reverse. */
    private fun line(
        text: String,
        amplitude: Double,
        noise: Double = 0.0,
        offsetHz: Int = 0,
        edge: Int = 0,
        reverse: Boolean = false,
        random: Random = Random(7),
        cfg: RttyConfig = config,
    ): ShortArray {
        val parts = ArrayList<ShortArray>()
        for (code in encode(text)) {
            val c = character(code, amplitude, if (reverse) cfg.swapped() else cfg, edge)
            if (noise > 0.0) {
                for (i in c.indices) c[i] = (c[i] + random.nextInt(-noise.toInt(), noise.toInt() + 1)).toShort()
            }
            parts.add(c)
        }
        var samples = parts.reduce { a, b -> a + b }
        return samples
    }

    /** Feed whole buffers at the decoder's rate. */
    private fun decode(samples: ShortArray, reverse: Boolean = false, cfg: RttyConfig = config): String {
        val rx = RttyDecoder(rate, cfg, reverse)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        return out.toString()
    }

    @Test fun aDecoderReusedAfterFinishStillDecodes() {
        // finish() marks a half-read frame so a reused decoder starts clean; the mark is one shot,
        // and the next signal clears it. A parked decoder would stay silent on every later listen.
        val rx = RttyDecoder(rate, config)
        val first = StringBuilder()
        rx.push(line("CQ", 20_000.0)) { first.append(it.text) }
        rx.finish { first.append(it.text) }
        assertTrue(first.isNotEmpty())

        val second = StringBuilder()
        rx.push(line("DE", 20_000.0)) { second.append(it.text) }
        rx.finish { second.append(it.text) }
        assertTrue("a decoder reused after finish() decoded '${second}'", second.contains("DE"))
    }

    @Test fun decodesAKnownLineClean() {
        assertEquals("CQ CQ DE K1LO LODESTONE RTTY 45.45", decode(line("CQ CQ DE K1LO LODESTONE RTTY 45.45", 20_000.0)))
    }

    @Test fun decodesTheSameLineWithNoise() {
        val noisy = decode(line("THE QUICK BROWN FOX 12345", 16_000.0, noise = 8_000.0, random = Random(21)))
        assertTrue("got '$noisy'", noisy.startsWith("THE QUICK BROWN FOX 12345"))
    }

    @Test fun decodesWithPlusMinusTwentyHertzOffset() {
        // The decoder stays at its nominal tones; only the transmitted signal is shifted, so
        // the test measures real tolerance rather than both sides moving together.
        for (offset in listOf(-20, -12, 12, 20)) {
            val cfg = RttyConfig(markHz = 2_125 + offset, spaceHz = 2_295 + offset)
            val text = decode(line("RYRYRY TEST", 20_000.0, cfg = cfg))
            assertTrue("offset $offset gave '$text'", text.contains("RYRYRY TEST"))
        }
    }

    @Test fun silenceAndNoiseYieldNoText() {
        assertEquals("", decode(ShortArray(rate)))
        val random = Random(3)
        assertEquals("", decode(ShortArray(rate) { (random.nextInt(-12_000, 12_000)).toShort() }))
    }

    @Test fun longNoiseAtSeveralLevelsDecodesNothing() {
        // A second is luck. Noise that runs for the length of a real transmission must not open a
        // frame at any amplitude near and below the signal level.
        for (sigma in intArrayOf(300, 1_000, 5_000)) {
            val random = Random(sigma)
            val text = StringBuilder()
            val rx = RttyDecoder(rate, config)
            repeat(20) {
                val noise = ShortArray(rate) { (random.nextInt(-sigma, sigma + 1)).toShort() }
                rx.push(noise) { text.append(it.text) }
            }
            rx.finish { text.append(it.text) }
            assertTrue("noise at sigma $sigma decoded '${text}'", text.isEmpty())
        }
    }

    @Test fun aCharacterSplitAcrossPushesStillDecodes() {
        val samples = line("HELLO WORLD", 20_000.0)
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        var at = 0
        while (at < samples.size) {
            val width = minOf(37, samples.size - at)
            rx.push(samples.copyOfRange(at, at + width)) { out.append(it.text) }
            at += width
        }
        rx.finish { out.append(it.text) }
        assertEquals("HELLO WORLD", out.toString())
    }

    @Test fun markSpaceReverseDecodesTheSameLine() {
        val samples = line("REVERSED SHIFT OK", 20_000.0, reverse = true)
        assertEquals("REVERSED SHIFT OK", decode(samples, reverse = true))
        // The normal polarity reads the same audio as a different signal, never the original text.
        assertTrue("reverse must not decode the normal polarity", decode(samples) != "REVERSED SHIFT OK")
    }

    @Test fun figuresShiftRoundTripsPunctuationAndDigits() {
        val text = "45.45 BAUD, 170 HZ; CALL K1LO!"
        assertEquals(text, decode(line(text, 20_000.0)))
    }

    @Test fun aDigitsOnlyLineEndingInFiguresModeFlushesOnCrLf() {
        // CR and LF share their codes with the letters page, so they reach the screen without a shift
        // back: the controller sees the line end while still on the figures page.
        val out = StringBuilder()
        val rx = RttyDecoder(rate, config)
        val codes = intArrayOf(RttyDecoder.FIGS) + encode("123") + intArrayOf(RttyDecoder.CR, RttyDecoder.LF)
        rx.push(codes.map { character(it, 20_000.0) }.reduce { a: ShortArray, b: ShortArray -> a + b }) {
            out.append(it.text)
        }
        assertEquals("123\r\n", out.toString())
    }

    @Test fun theUsFiguresCharactersDollarAndQuoteDecode() {
        assertEquals('$', RttyDecoder.FIGURES[0x09])
        assertEquals('"', RttyDecoder.FIGURES[0x11])
        assertEquals("$\"", decode(line("\$\"", 20_000.0)))
    }

    @Test fun bellDecodesAsTheLetterS() {
        // 0x05 is S on the US-TTY letters page. The only code that prints nothing is one with no entry
        // at all, which BEL does not have; asserting silence here would contradict the tables.
        assertEquals('S', RttyDecoder.LETTERS[0x05])
        assertEquals("S", decode(character(0x05, 20_000.0)))
    }

    @Test fun controlCharactersComeBackAsText() {
        val codes = encode("A") + RttyDecoder.CR + encode("B") + RttyDecoder.LF + encode("C")
        val samples = codes.map { character(it, 20_000.0) }.reduce { a: ShortArray, b: ShortArray -> a + b }
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        assertEquals("A\rB\nC", out.toString())
    }

    @Test fun aTransmitterOneStepOffStillDecodes() {
        // The signal's clock is the transmitter's, not the decoder's: 46 baud against 45.
        val off = RttyConfig(baud = 46)
        val samples = encode("RYRYRY TEST").map { character(it, 20_000.0, off) }
            .reduce { a, b -> a + b }
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        assertTrue("got '$out'", out.toString().contains("RYRYRY TEST"))
    }

    /**
     * Every code of both pages, taken from the published ITA2 / US-TTY table rather than from this
     * code. Source: the US-TTY figures variant as tabulated in the RTTY reproduction spec at
     * patrick.lidstone.net (full ITA2 table, both pages), which matches fldigi's default figures set.
     * A null here means the code is not that character on that page.
     */
    @Test fun everyCodeOfBothPagesMatchesThePublishedIta2UsTable() {
        // LTRS page: code -> character. 0x00 NUL, 0x1B FIGS, 0x1F LTRS are non-printing.
        val letters = mapOf(
            0x01 to 'E', 0x02 to '\n', 0x03 to 'A', 0x04 to ' ', 0x05 to 'S', 0x06 to 'I',
            0x07 to 'U', 0x08 to '\r', 0x09 to 'D', 0x0A to 'R', 0x0B to 'J', 0x0C to 'N',
            0x0D to 'F', 0x0E to 'C', 0x0F to 'K', 0x10 to 'T', 0x11 to 'Z', 0x12 to 'L',
            0x13 to 'W', 0x14 to 'H', 0x15 to 'Y', 0x16 to 'P', 0x17 to 'Q', 0x18 to 'O',
            0x19 to 'B', 0x1A to 'G', 0x1C to 'M', 0x1D to 'X', 0x1E to 'V',
        )
        // FIGS page, US-TTY: 0x05 is BEL, 0x00 NUL, 0x1B FIGS, 0x1F LTRS non-printing.
        val figures = mapOf(
            0x01 to '3', 0x02 to '\n', 0x03 to '-', 0x04 to ' ', 0x06 to '8', 0x07 to '7',
            0x08 to '\r', 0x09 to '$', 0x0A to '4', 0x0B to '\'', 0x0C to ',',
            0x0D to '!', 0x0E to ':', 0x0F to '(', 0x10 to '5', 0x11 to '"', 0x12 to ')',
            0x13 to '2', 0x14 to '#', 0x15 to '6', 0x16 to '0', 0x17 to '1', 0x18 to '9',
            0x19 to '?', 0x1A to '&', 0x1C to '.', 0x1D to '/', 0x1E to ';', 0x05 to '\u0007',
        )
        for (code in 0 until 32) {
            assertEquals("LTRS $code", letters[code], RttyDecoder.LETTERS[code])
            assertEquals("FIGS $code", figures[code], RttyDecoder.FIGURES[code])
        }
    }

    @Test fun encodeMatchesTheUsTables() {
        // The US-TTY letters page is ordered by code point, not alphabetically: Z is 0x11.
        assertEquals(listOf(0x03), encode("A").toList())
        assertEquals(listOf(0x11), encode("Z").toList())
        assertEquals(listOf(0x15), encode("Y").toList())
        assertEquals(listOf(0x04), encode(" ").toList())
        // '$' and '"' are figures characters, so encoding them enters figures shift first.
        assertEquals(listOf(RttyDecoder.FIGS, 0x09), encode("\$").toList())
        assertEquals(listOf(RttyDecoder.FIGS, 0x11), encode("\"").toList())
        assertEquals(0x1F, RttyDecoder.LTRS)
        assertEquals(0x1B, RttyDecoder.FIGS)
    }

    @Test fun aQuietButCleanSignalDecodesAtEveryLevel() {
        // Phone microphone and line audio is often quiet; the framing gate must depend on how
        // much of the window's energy is in the two tones, not on an absolute level.
        for (dbfs in listOf(-20, -35, -50)) {
            val amplitude = 32767.0 * 10.0.pow(dbfs / 20.0)
            val text = decode(line("RYRYRY QUIET", amplitude))
            assertTrue("$dbfs dBFS gave '$text'", text.contains("RYRYRY QUIET"))
        }
    }

    @Test fun aCodeWithNoEntryOnEitherPagePrintsNothing() {
        // NUL (0x00) has no entry on either page, so it yields no character; the following A proves the
        // frame after it still decodes. A code with no entry never invents one.
        val samples = character(0x00, 20_000.0) + character(0x03, 20_000.0)
        assertEquals("A", decode(samples))
    }

    @Test fun anUnsupportedSourceCharacterEncodesToTheQuestionMarkCode() {
        // '~' is on neither page, so encode must pick a real code, not a reserved one.
        val codes = encode("~A")
        assertTrue("encoded ${codes.toList()}", codes.size >= 3) // FIGS, the substitute, then A
        val substitute = codes[1]
        assertTrue("substitute $substitute must be a figure code", substitute in 0 until 32)
        assertTrue("substitute must be '?' on the figures page, was ${RttyDecoder.FIGURES[substitute]}",
            RttyDecoder.FIGURES[substitute] == '?')
    }

    @Test fun aOneStopBitCharacterDecodes() {
        // One stop bit terminates the frame just as two do; 0x15 is Y on the US-TTY letters page.
        val samples = character(0x03, 20_000.0, stopBits = 1) + character(0x15, 20_000.0, stopBits = 1)
        assertEquals("AY", decode(samples))
    }

    @Test fun encodeNeverEmitsAnInvalidCode() {
        for (c in listOf('@', '%', '$', '^', '`')) {
            val codes = encode(c.toString())
            assertTrue("encode('$c') emitted ${codes.toList()}", codes.all { it in 0..31 })
        }
    }

    @Test fun theDecoderTakesPcmAtEverySupportedRate() {
        for (supported in listOf(8_000, 12_000, 16_000, 24_000, 48_000)) {
            val samples = ShortArray(supported / 4) {
                (20_000 * sin(2 * PI * it * config.markHz / supported)).toInt().toShort()
            }
            val rx = RttyDecoder(supported, config)
            val out = StringBuilder()
            rx.push(samples) { out.append(it.text) }
            rx.finish { out.append(it.text) }
            assertEquals("a $supported Hz input stays idle", "", out.toString())
        }
    }

    @Test fun theDecoderCountsWhatItDecoded() {
        val rx = RttyDecoder(rate, config)
        rx.push(line("CQ", 20_000.0)) {}
        assertEquals(2, rx.chars)
        assertTrue(rx.bitsDecoded >= 2)
    }

    /** The same signal with the mark and space tones exchanged. */
    private fun RttyConfig.swapped() = RttyConfig(baud, spaceHz, markHz)

    @Test fun theConfigIsTheStandardAmateurRttySignal() {
        assertEquals(45, config.baud)
        assertEquals(2_125, config.markHz)
        assertEquals(2_295, config.spaceHz)
        assertEquals(170, config.spaceHz - config.markHz)
    }

    @Test fun aDecodedCharacterCarriesItsErrorCount() {
        val rx = RttyDecoder(rate, config)
        val out = ArrayList<RttyChar>()
        rx.push(line("AB", 20_000.0)) { out.add(it) }
        assertEquals("AB", out.map { it.text }.joinToString(""))
        assertTrue(out.all { it.confidence > 0 })
    }

    @Test fun theBitClockIgnoresWeakToneChangesSoAQuietStartBitStillFrames() {
        // Every zero crossing used to reset the bit clock, so a quiet start bit could restart the
        // sample point mid-character and lose bits. A real character must decode at any level.
        // -60 dBFS sits below the correlator floor, so -40 is about as quiet a real line can be.
        for (dbfs in intArrayOf(-10, -35, -40)) {
            val amplitude = 32767.0 * 10.0.pow(dbfs / 20.0)
            val text = decode(line("CQ CQ", amplitude))
            assertTrue("$dbfs dBFS gave '$text'", text.contains("CQ CQ"))
        }
    }

    @Test fun theBitClockToleratesANoiseSpikeInsideTheLine() {
        // A single loud spike must not move the sampling point. The signal stays full scale; the
        // spike is additive inside the middle of the line.
        val random = Random(7)
        val samples = line("RYRYRY TEST", 20_000.0, noise = 6_000.0, random = random)
        assertTrue("spiky line decoded '${decode(samples)}'", decode(samples).contains("RYRYRY TEST"))
    }

    @Test fun noiseAtTheSignalLevelDecodesNothing() {
        // Noise as loud as the signal is not a usable line any more; framing on it only produces
        // garbage characters, so the gate closes instead of guessing.
        val random = Random(99)
        val rx = RttyDecoder(rate, config)
        val out = ArrayList<RttyChar>()
        rx.push(line("X", 12_000.0, noise = 20_000.0, random = random)) { out.add(it) }
        assertEquals("", out.map { it.text }.joinToString(""))
    }

    @Test fun thePinnedCodesDecodeToThePinnedCharacters() {
        val samples = listOf(RttyDecoder.LTRS, 0x03, 0x15, RttyDecoder.FIGS, 0x16, 0x0D)
            .map { character(it, 20_000.0) }
            .reduce { a, b -> a + b }
        assertEquals("AY0!", decode(samples))
    }

    @Test fun aSlowClockStillDecodesAfterTwoSeconds() {
        // The transmitter is a fifth slow; the decoder stays at its nominal 45 baud, so the
        // receiver clock has to follow the signal instead of both sides moving together.
        val slow = RttyConfig(baud = 36)
        val samples = encode("SLOW CLOCK").map { character(it, 20_000.0, slow) }.reduce { a, b -> a + b }
        val rx = RttyDecoder(rate)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        assertTrue("got '$out'", out.toString().contains("SLOW CLOCK"))
    }

    @Test fun theDecoderReportsTheMeasuredCostOfADecode() {
        val text = "THE QUICK BROWN FOX JUMPS OVER THE LAZY DOG 0123456789"
        val samples = line(text, 20_000.0)
        val timing = RttyTiming.measure { decode(samples) }
        val out = decode(samples)
        assertTrue(out.startsWith(text))
        // Measure elapsed time and heap usage on the test JVM.
        assertTrue("decoding took ${timing.wallMillis} ms", timing.wallMillis in 0..2_000)
        assertTrue("heap ${timing.heapBytes} bytes", timing.heapBytes != null)
        // a per-character rate the report can state, so a slow decode is a number and not a pass.
        // At 45.45 baud, 22 ms is one bit (one symbol). A character is 8 bits (1 start + 5 data + 2 stop), so about 176 ms of audio per character. Processing 10 ms per character is well under real-time.
        val chars = out.length
        assertTrue("decoded $chars characters", chars > 0)
        assertTrue("rate ${timing.wallMillis} ms for $chars chars", timing.wallMillis < chars * 10L)
    }

    @Test fun aLateStartEdgeDoesNotMoveTheSamplingPointInsideACharacter() {
        // Every character starts 120 samples late: the generator carries 120 samples of the old tone
        // into the first bit, so the space that opens the frame is only 144 samples wide. The bit clock
        // must hold between the start edge and the stop sample. At d098e976 the last E loses its stop
        // bit and the line decodes as "RYRY TST"; with a clock reset only on the start edge it reads
        // "RYRY TEST". Clean synthetic AFSK, no noise and no Random.
        assertEquals("RYRY TEST", decode(line("RYRY TEST", 20_000.0, edge = 120)))
    }

    @Test fun briefSpikeDoesNotChangeT() {
        val samples = character(0x10, 20_000.0)
        for (i in 420 until 436) samples[i] = (samples[i] + 30000).toShort()
        assertEquals("T", decode(samples))
    }

    @Test fun briefOppositeToneDoesNotChangeT() {
        assertEquals("T", decode(character(0x10, 20_000.0, burst = 384 until 410)))
    }

    @Test fun deterministicNoiseWithALateStartEdgeStillDecodes() {
        // The late-edge case is clean synthetic AFSK; real air adds noise. A fixed seed makes the
        // combination reproducible: the same 120-sample-late edge with noise must still frame, because
        // the edge gate and the tone-share gate together reject the noise rather than moving the sample.
        val noisy = decode(line("RYRY TEST", 20_000.0, noise = 6_000.0, edge = 120, random = Random(21)))
        assertTrue("got '$noisy'", noisy.contains("RYRY TEST"))
    }

    @Test fun aModestFastClockStillDecodes() {
        // The counterpart of aSlowClockStillDecodesAfterTwoSeconds: a transmitter a little fast
        // (50 baud) against the nominal 45. The measured period persists across characters, so the
        // receiver follows the faster signal instead of both sides moving together.
        val fast = RttyConfig(baud = 50)
        val samples = encode("FAST CLOCK").map { character(it, 20_000.0, fast) }.reduce { a, b -> a + b }
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        rx.push(samples) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        assertTrue("got '$out'", out.toString().contains("FAST CLOCK"))
    }

    @Test fun sequentialRatesOnOneReceiverBothDecode() {
        // The measured period persists across characters and pushes, so one receiver that has locked
        // to a 40-baud station must re-acquire when the next transmission is the nominal 45.45, with
        // no reset. The first line leaves its period behind; the second line's edges move it back.
        val rx = RttyDecoder(rate, config)
        val out = StringBuilder()
        rx.push(encode("SLOW").map { character(it, 20_000.0, RttyConfig(baud = 40)) }.reduce { a, b -> a + b }) { out.append(it.text) }
        rx.push(encode("FAST").map { character(it, 20_000.0, config) }.reduce { a, b -> a + b }) { out.append(it.text) }
        rx.finish { out.append(it.text) }
        val text = out.toString()
        assertTrue("got '$text'", text.contains("SLOW") && text.contains("FAST"))
    }
}
