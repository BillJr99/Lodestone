// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

/**
 * M15 row 95: the SI4732 receive frequency correction. The bench measures a known carrier (WWV/WWVH or a
 * signal generator) and records the offset in Hz; this turns it into the reference crystal's error in ppm,
 * rounded to the nearest ppm and kept inside the range the crystal can need. Receive only.
 */
object RxCAL {
    /** ssb::RX_PPM_MAX: the range the reference crystal's error can reach. */
    const val PPM_MAX = 50

    /** The ppm for [offsetHz] measured at [refHz] (both in Hz), or null when it is outside ±[PPM_MAX] or the
     * reference is not a positive frequency. */
    fun ppm(offsetHz: Long, refHz: Long): Int? {
        if (refHz <= 0) return null
        val num = offsetHz * 1_000_000L
        // Round half away from zero without kotlin.math.sign, which Int does not have here.
        val ppm = (num + if (num < 0) -(refHz / 2) else refHz / 2) / refHz
        return ppm.toInt().takeIf { it in -PPM_MAX..PPM_MAX }
    }
}
