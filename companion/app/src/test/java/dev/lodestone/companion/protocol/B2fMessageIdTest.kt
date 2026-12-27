// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Generation and validation of B2F message IDs. Pure Kotlin: no Android, no network. */
class B2fMessageIdTest {

    @Test fun generatedIdsAreTwelveAllowedCharacters() {
        repeat(1000) {
            val mid = B2fMessageId.generate()
            assertEquals(B2fMessageId.LENGTH, mid.length)
            assertTrue("bad character in $mid", mid.all { it in B2fMessageId.ALPHABET })
        }
    }

    @Test fun tenThousandDrawsNeverRepeat() {
        val seen = HashSet<String>(10_000)
        repeat(10_000) {
            val mid = B2fMessageId.generate()
            assertTrue("repeated $mid", seen.add(mid))
        }
    }

    @Test fun validateAcceptsOnlyTwelveAllowedCharacters() {
        assertTrue(B2fMessageId.validate("ABCDEFGHIJKL"))
        assertTrue(B2fMessageId.validate("0123456789AB"))
        assertFalse(B2fMessageId.validate("ABCDEFGHIJK"))      // 11 characters
        assertFalse(B2fMessageId.validate("ABCDEFGHIJKLM"))    // 13 characters
        assertFalse(B2fMessageId.validate("abcdefghijkl"))     // lower case
        assertFalse(B2fMessageId.validate("ABCDEFGHIJK-"))     // dash
        assertFalse(B2fMessageId.validate("ABCDEFGHIJK "))     // space
        assertFalse(B2fMessageId.validate(""))
    }
}
