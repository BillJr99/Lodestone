// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import dev.lodestone.companion.protocol.B2fProposal.Proposal
import dev.lodestone.companion.protocol.B2fProposal.Result
import org.junit.Assert.*
import org.junit.Test

class B2fProposalTest {
    @Test fun singleProposalChecksumIncludesCarriageReturn() {
        // FC EM A 1 1 0 plus CR sums to 667 in ASCII. Its low byte is 0x9B, so the checksum is 0x65.
        val wire = "FC EM A 1 1 0\rF> 65\r"
        val proposal = Proposal("A", 1, 1)
        assertEquals(wire, B2fProposal.formatBlock(listOf(proposal)))
        assertEquals(Result.Block(listOf(proposal), checksumOk = true), B2fProposal.parseBlock(wire))
    }

    @Test fun fiveProposalsRoundTripInOrder() {
        val proposals = (1..5).map { Proposal("MID$it", it * 100, it * 27) }
        assertEquals(
            Result.Block(proposals, checksumOk = true),
            B2fProposal.parseBlock(B2fProposal.formatBlock(proposals)),
        )
    }

    @Test fun refusesMoreThanFiveProposals() {
        val proposal = Proposal("A", 1, 1)
        assertThrows(IllegalArgumentException::class.java) { B2fProposal.formatBlock(List(6) { proposal }) }
        assertTrue(B2fProposal.parseBlock("FC EM A 1 1 0\r".repeat(6) + "F> 5E\r") is Result.Error)
    }

    @Test fun detectsAWellFormedButWrongChecksum() {
        val result = B2fProposal.parseBlock("FC EM A 1 1 0\rF> 66\r") as Result.Error
        assertTrue(result.reason.contains("checksum", ignoreCase = true))
    }

    @Test fun rejectsMalformedProposalAndFraming() {
        assertThrows(IllegalArgumentException::class.java) {
            B2fProposal.formatBlock(listOf(Proposal("bad-mid", 1, 1)))
        }
        for (wire in listOf(
            "FC EM bad-mid 1 1 0\rF> 65\r",
            "FC EM ABCDEFGHIJKLM 1 1 0\rF> 65\r",
            "FC EM A 2147483648 1 0\rF> 65\r",
            "FC EM A -1 1 0\rF> 65\r",
            "FC EM A 1 1 1\rF> 65\r",
            "FC EM A 1 1 0\rF> ZZ\r",
            "FC EM A 1 1 0\nF> 65\n",
        )) {
            assertTrue(wire, B2fProposal.parseBlock(wire) is Result.Error)
        }
    }

    @Test fun answerRoundTrip() {
        assertEquals("FS +-=\r", B2fProposal.formatAnswer("+-="))
        assertEquals("+-=", B2fProposal.parseAnswer("FS +-=", 3))
        assertEquals("+-=", B2fProposal.parseAnswer("FS +-=\r", 3))
    }

    @Test fun rejectsWrongAnswerLengthOrAlphabet() {
        assertNull(B2fProposal.parseAnswer("FS +-=", 2))
        assertNull(B2fProposal.parseAnswer("FS +?=", 3))
        assertNull(B2fProposal.parseAnswer("FS +-=\r\r", 3))
        assertThrows(IllegalArgumentException::class.java) { B2fProposal.formatAnswer("+?=") }
    }
}
