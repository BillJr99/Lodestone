// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test

/** Card lode-pa-cal: the `pa ...` state line the radio answers. */
class PaCalStateTest {
    @Test fun parsesTheSessionLine() {
        val s = PaCalState.parse("pa active=1 point=2 keyed=0 gate=10 calibrated=1 readings=5,6,s,-,25,36 table=0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,255")
        assertNotNull(s)
        requireNotNull(s)
        assertTrue(s.active)
        assertEquals(2, s.point)
        assertFalse(s.keyed)
        assertEquals(10, s.gate)
        assertTrue(s.calibrated)
        assertEquals(listOf(5, 6, null, null, 25, 36), s.readings)
        assertEquals(listOf(false, false, true, false, false, false), s.skipped)
        assertEquals(17, s.table.size)
        assertEquals(255, s.table.last())
    }

    @Test fun aForeignLineIsNotASession() {
        assertNull(PaCalState.parse("ok"))
        assertNull(PaCalState.parse(""))
    }
}
