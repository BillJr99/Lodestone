// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Test

class CallsignTableTest {
    @Test fun entrySurvivesElevenCleanupsAndIsDroppedOnTheTwelfth() {
        val calls = CallsignTable()
        calls.remember("K1ABC")
        val hash = hash12("K1ABC")
        assertEquals("<K1ABC>", calls.lookup(hash, 12))
        repeat(11) { calls.age() }
        assertEquals("the reference keeps an entry while its age is at most 10", "<K1ABC>", calls.lookup(hash, 12))
        calls.age()
        assertEquals("<...>", calls.lookup(hash, 12))
    }

    @Test fun unknownHashStaysUnresolved() {
        assertEquals("<...>", CallsignTable().lookup(1, 12))
    }

    /** The reference 12-bit hash (ft8_lib save_callsign), written here as an independent oracle. */
    private fun hash12(callsign: String): Int {
        var encoded = 0L
        for (position in 0 until 11) {
            val digit = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ/".indexOf(callsign.getOrElse(position) { ' ' })
            encoded = 38 * encoded + digit
        }
        return ((47_055_833_459L * encoded) ushr 42).toInt() ushr 10
    }
}
