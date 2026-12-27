// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import dev.lodestone.companion.data.ChirpCsv
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** H1: a typed frequency reaches the radio as typed, or is refused; it is never moved to another step. */
class Freq5kTest {
    /** Every 5 kHz step of the 2 m and 70 cm bands, in kHz. */
    private val steps = (144_000..148_000 step 5) + (420_000..450_000 step 5)

    private fun f5k(text: String) = Freq5k.parse(text).getOrThrow()

    @Test fun everyStepGoesThroughTextAndBack() {
        for (khz in steps) {
            val unit = khz / 5
            for (text in listOf(
                "%d.%03d".format(Locale.US, khz / 1000, khz % 1000), // as people type it: 144.390
                Freq5k.text(unit), // as the editor shows it: 144.39
                (khz / 1000.0).toString(), // what a Double prints
                (unit / 200.0).toString(),
            )) assertEquals(text, unit, f5k(text))
            assertEquals(unit, f5k(Freq5k.text(unit)))
        }
    }

    @Test fun theUsAprsFrequencyIsExact() {
        assertEquals(28_878, f5k("144.39"))
        assertEquals(28_878, f5k(" 144.390 "))
        assertEquals("144.39", Freq5k.text(28_878))
        assertEquals("146", Freq5k.text(29_200))
        assertEquals("144.8", Freq5k.text(28_960))
    }

    @Test fun onlyFloatNoiseIsRounded() {
        assertEquals(28_878, f5k("144.38999999999999"))
        assertEquals(28_878, f5k("144.39000000000001"))
        for (between in listOf("144.391", "144.3925", "144.3899", "144.3901", "144.39001")) {
            val why = Freq5k.parse(between).exceptionOrNull()?.message.orEmpty()
            assertTrue("$between: $why", why.contains("5 kHz step"))
        }
        assertTrue(Freq5k.parse("144.3925").exceptionOrNull()!!.message!!.contains("Use 144.39 or 144.395"))
    }

    /** The steps a refusal names are ones the radio takes: APRS is 64 to 300 MHz. */
    @Test fun theStepsNamedAreInTheBand() {
        fun why(text: String) = Freq5k.parse(text).exceptionOrNull()?.message.orEmpty()
        assertTrue(why("300.001"), why("300.001").endsWith("Use 300."))
        assertTrue(why("299.999"), why("299.999").endsWith("Use 299.995 or 300."))
        assertTrue(why("63.999"), why("63.999").endsWith("Use 64."))
        for (far in listOf("0.001", "12.001", "446.001")) assertTrue(why(far), why(far).endsWith("APRS takes 64-300 MHz."))
    }

    @Test fun whatIsNotAFrequencyIsRefused() {
        for (bad in listOf("", "abc", "-144.39", "144,39", "1e2", "NaN", "144.39.0", "0", "0.000", ".", "999999999"))
            assertTrue(bad, Freq5k.parse(bad).isFailure)
    }

    /** The other ways a frequency gets in: the CHIRP import keeps a Double, which the VFO rounds to 10 Hz. None may lose a step. */
    @Test fun importedFrequenciesKeepEveryStepOnTheWayToTheVfo() {
        val csv = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,Mode,TStep,Skip,Comment\n" +
            steps.joinToString("\n") { "0,R$it,%d.%06d,+,0.600000,,88.5,88.5,023,NN,FM,5.00,,".format(Locale.US, it / 1000, it % 1000 * 1000) }
        val rows = ChirpCsv.parse(csv).repeaters
        assertEquals(steps.size, rows.size)
        for ((khz, row) in steps.zip(rows)) {
            assertEquals("$khz kHz", khz * 100L, Math.round(row.rxMhz * 100_000))
            assertEquals("$khz kHz and its offset", khz * 100L + 60_000, Math.round(row.txMhz * 100_000))
        }
    }
}
