// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Test

class TimeConventionTest {
    @Test fun displayTimeIsRelativeToExpectedSignalStart() {
        assertEquals(0.0, displayTime(.66, Ft8Mode.Ft8), 1e-12)
        assertEquals(0.0, displayTime(.548, Ft8Mode.Ft4), 1e-12)
        assertEquals(.70, displayTime(1.36, Ft8Mode.Ft8), 1e-12)
    }
}
