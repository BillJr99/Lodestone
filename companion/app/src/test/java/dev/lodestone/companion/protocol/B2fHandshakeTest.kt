// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import dev.lodestone.companion.protocol.B2fHandshake.Result
import dev.lodestone.companion.protocol.B2fHandshake.Sid
import org.junit.Assert.*
import org.junit.Test

class B2fHandshakeTest {
    @Test fun parsesTheWinlinkSid() {
        // WL2K's own SID: program, version, then the capability codes.
        assertEquals(
            Result.Parsed(Sid("WL2K", "5.0", "B2FWIHJM$")),
            B2fHandshake.parseSid("[WL2K-5.0-B2FWIHJM$]"),
        )
        // On the wire the line is CR-terminated.
        assertEquals(
            Result.Parsed(Sid("WL2K", "5.0", "B2FWIHJM$")),
            B2fHandshake.parseSid("[WL2K-5.0-B2FWIHJM$]\r"),
        )
    }

    @Test fun rejectsASidWithoutB2F() {
        val error = B2fHandshake.parseSid("[WL2K-5.0-WIHJM$]") as Result.Error
        assertTrue(error.reason.contains("B2F"))
    }

    @Test fun rejectsMalformedSidLines() {
        for (line in listOf(
            "",
            "WL2K-5.0-B2FWIHJM$",
            "[WL2K-5.0-B2FWIHJM$",
            "WL2K-5.0-B2FWIHJM$]",
            "[WL2K-B2FWIHJM$]",
            "[WL2K-5.0]",
            "[-5.0-B2FWIHJM$]",
            "[WL2K--B2FWIHJM$]",
            "[WL2K-5.0-]",
            "[WL2K-5.0-B2FWIHJM$] extra",
            "[;WL2K-5.0-B2FWIHJM$]",
        )) {
            assertTrue(line, B2fHandshake.parseSid(line) is Result.Error)
        }
    }

    @Test fun buildsTheCompanionSid() {
        assertEquals("[Lodestone-1.0-B2FHIM$]", B2fHandshake.buildSid("Lodestone", "B2FHIM"))
        assertEquals(
            Result.Parsed(Sid("Lodestone", "1.0", "B2FHIM$")),
            B2fHandshake.parseSid(B2fHandshake.buildSid("Lodestone", "B2FHIM")),
        )
        // The trailing $ (BID support) is mandatory and must stay last; a caller that passes it is not doubled.
        assertEquals("[Lodestone-1.0-B2FHIM$]", B2fHandshake.buildSid("Lodestone", "B2FHIM$"))
        assertEquals("[Lodestone-1.0-B2FHIM$]", B2fHandshake.buildSid("Lodestone", "b2fhim"))
    }

    @Test fun refusesASidTheRemoteWouldReject() {
        // No B2F flag, so the line could never be a B2F handshake.
        assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("Lodestone", "FHM") }
        assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("Lodestone", "") }
        // A blank or bracket/newline-carrying program name cannot frame a SID line.
        assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("", "B2FHIM") }
        assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("Bad]Name", "B2FHIM") }
        assertThrows(IllegalArgumentException::class.java) { B2fHandshake.buildSid("Bad\rName", "B2FHIM") }
    }

    @Test fun promptDetection() {
        assertTrue(B2fHandshake.isPrompt("; N0CALL DE WL2K>"))
        assertTrue(B2fHandshake.isPrompt(">"))
        assertTrue(B2fHandshake.isPrompt("; N0CALL DE WL2K>\r"))
        assertFalse(B2fHandshake.isPrompt("; N0CALL DE WL2K"))
        assertFalse(B2fHandshake.isPrompt(""))
        assertFalse(B2fHandshake.isPrompt("[WL2K-5.0-B2FWIHJM$]"))
    }

    @Test fun greetingSkipsTheControlCommentLines() {
        val handshake = "Welcome to the test BBS\r\n" +
            ";PQ: 1234ABCD\r\n" +
            ";FW: N0CALL|hash\r\n" +
            "\r\n" +
            "; an unknown comment\r\n" +
            "73 de N0CALL\r\n"
        assertEquals(
            listOf("Welcome to the test BBS", "", "73 de N0CALL"),
            B2fHandshake.parseGreeting(handshake),
        )
        // A comment line on its own contributes no greeting text.
        assertEquals(emptyList<String>(), B2fHandshake.parseGreeting(";PQ: 1234ABCD"))
        assertEquals(listOf("hello"), B2fHandshake.parseGreeting("hello\n"))
    }
}
