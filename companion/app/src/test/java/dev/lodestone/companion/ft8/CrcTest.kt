// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Test

class CrcTest {
    @Test fun pinnedReferenceVector() {
        // Input from ft8_lib test/test.c test3. The pinned crc.c returns 0x2e63.
        val bytes = byteArrayOf(0x11, 0, 0, 0, 0, 0x0e, 0x10, 0x04, 0x01, 0)
        assertEquals(0x2e63, crc14(bytes, 76))
    }
}
