// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test

class B2fEdgeTest {
    @Test fun refusesUnframeableFlags() {
        for (bad in listOf("B2F HIM","B2F-HIM","B2F]\r>","B2F\u0000","B2F\$\$","B2F\$H","B2Fß")) {
            assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("Test", bad) }
        }
    }

    @Test fun onlyOneTrailingBidFlag() {
        for (bad in listOf("B2F\$\$", "B2F\$HI")) {
            assertTrue(B2fHandshake.parseSid("[Test-1.0-$bad]") is B2fHandshake.Result.Error)
        }
    }

    @Test fun plainTextDoesNotBecomeAPrompt() {
        for (line in listOf("hello>", "x\r>", ";PQ: test>", ";FW: test>", "abc\u0000>")) {
            assertFalse(B2fHandshake.isPrompt(line))
        }
    }

    @Test fun greetingStopsAtPromptAndHidesControlLines() {
        val input = "Hello\r;PQ: dummy\r;FW: dummy\rMore\r; N0CALL DE WL2K>\rNext session"
        assertEquals(listOf("Hello","More"), B2fHandshake.parseGreeting(input))
        assertEquals(emptyList<String>(), B2fHandshake.parseGreeting(""))
    }

    @Test fun builderOnlyEmitsParsableFrames() {
        for (flags in listOf("B2F", "b2fhim", "B2FHIM$", "AB2FC")) {
            val frame = B2fHandshake.buildSid("Test", flags)
            assertTrue(B2fHandshake.parseSid(frame) is B2fHandshake.Result.Parsed)
        }
    }

    @Test fun acceptsOnlyCompleteLines() {
        assertTrue(B2fHandshake.isPrompt("; N0CALL-1 DE WL2K>\r"))
        assertFalse(B2fHandshake.isPrompt(">\r\r"))
        for (suffix in listOf("\n", "\r\n", "\r\r", "\u0000")) {
            assertTrue(B2fHandshake.parseSid("[Test-1.0-B2F$]" + suffix) is B2fHandshake.Result.Error)
        }
    }
}
