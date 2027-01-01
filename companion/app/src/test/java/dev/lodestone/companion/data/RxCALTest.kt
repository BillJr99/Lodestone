// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M15 row 95: the measured offset in Hz to the crystal's error in ppm. */
class RxCALTest {
    @Test fun ppmComesFromTheOffsetAndTheReference() {
        assertEquals(42, RxCAL.ppm(297, 7_074_000))
        assertEquals(-42, RxCAL.ppm(-297, 7_074_000))
        assertEquals(0, RxCAL.ppm(0, 10_000_000))
    }

    @Test fun halvesRoundAwayFromZero() {
        assertEquals(6, RxCAL.ppm(1, 160_000))
        assertEquals(-6, RxCAL.ppm(-1, 160_000))
        assertEquals(5, RxCAL.ppm(1, 200_000))
        assertEquals(-5, RxCAL.ppm(-1, 200_000))
    }

    @Test fun outOfRangeIsRefused() {
        assertNull(RxCAL.ppm(600_000, 10_000_000))
        assertNull(RxCAL.ppm(-600_000, 10_000_000))
        assertEquals(50, RxCAL.ppm(500_000, 10_000_000))
        assertEquals(-50, RxCAL.ppm(-500_000, 10_000_000))
    }

    @Test fun aBadReferenceIsRefused() {
        assertNull(RxCAL.ppm(1, 0))
        assertNull(RxCAL.ppm(1, -5))
    }
}
