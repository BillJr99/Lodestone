// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstantsTest {
    @Test fun checkRowsMatchPinnedParityVectors() {
        assertEquals(83, checkBits.size)
        assertEquals(174, bitChecks.size)
        assertEquals(10, ft4Xor.size)
        for ((bit, checks) in bitChecks.withIndex()) {
            assertEquals(3, checks.size)
            assertEquals(checks.toSet(), checkBits.indices.filter { bit in checkBits[it] }.toSet())
        }
        for (informationBit in 0 until BITS_WITH_CRC) {
            val codeword = IntArray(BITS_PER_CODEWORD)
            codeword[informationBit] = 1
            for ((index, vector) in referenceParityGenerator.withIndex()) {
                codeword[BITS_WITH_CRC + index] = vector[informationBit / 8] ushr (7 - informationBit % 8) and 1
            }
            assertTrue("Information bit $informationBit", checkBits.all { row -> row.sumOf { codeword[it] } % 2 == 0 })
        }
    }
}
