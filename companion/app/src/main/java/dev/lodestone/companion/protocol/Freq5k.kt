// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * A typed frequency in the radio's 5 kHz units (`f5k`, MHz times 200). The text is read as a decimal, never through a
 * Double: 144.39 times 200 is 28877.999... in a Double, and cutting that saved 144.385 MHz. A frequency between two
 * steps is refused, not moved.
 */
object Freq5k {
    private val number = Regex("[0-9]{1,5}(\\.[0-9]*)?|\\.[0-9]+")
    private val stepsPerMhz = BigDecimal(200)

    /** How far from a step still counts as on it: 0.1 Hz, for text that came out of a Double. */
    private val noise = BigDecimal("0.00002")

    /** The units the radio takes for APRS, 64 to 300 MHz. */
    val APRS_BAND = 12_800..60_000

    /** The units [text] stands for, or a failure whose message says why it can not be taken. */
    fun parse(text: String): Result<Int> {
        fun bad(why: String) = Result.failure<Int>(IllegalArgumentException(why))
        val typed = text.trim()
        if (!number.matches(typed)) return bad("The frequency is a number in MHz, like 144.39.")
        val steps = typed.toBigDecimal() * stepsPerMhz
        val near = steps.setScale(0, RoundingMode.HALF_UP)
        if ((steps - near).abs() > noise) {
            val below = steps.setScale(0, RoundingMode.FLOOR).toInt()
            val use = listOf(below, below + 1).filter { it in APRS_BAND }
            return bad("$typed MHz is not on a 5 kHz step. " + if (use.isEmpty()) "APRS takes 64-300 MHz." else "Use ${use.joinToString(" or ") { text(it) }}.")
        }
        if (near.signum() == 0) return bad("The frequency is not 0; leave it blank to keep the region's.")
        return Result.success(near.toInt())
    }

    /** [f5k] as MHz with no trailing zeros, which [parse] reads back to the same units. */
    fun text(f5k: Int): String = BigDecimal(f5k).divide(stepsPerMhz).stripTrailingZeros().toPlainString()
}
