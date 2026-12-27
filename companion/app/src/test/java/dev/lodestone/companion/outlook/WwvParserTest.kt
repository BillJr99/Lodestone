// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.outlook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** The wwv.txt parser reads the flux, A-index and K-index lines and rejects the rest. */
class WwvParserTest {
    private val good = """
        :Product: Geophysical Alert Message wwv.txt
        :Issued: 2026 Dec 22 0010 UTC
        # Prepared by the US Dept. of Commerce, NOAA, Space Weather Prediction Center
        #
        #          Geophysical Alert Message
        #
        Solar-terrestrial indices for 21 December follow.
        Solar flux 84 and estimated planetary A-index 7.
        The estimated planetary K-index at 0000 UTC on 22 December was 1.33.

        No space weather storms were observed for the past 24 hours.

        No space weather storms are predicted for the next 24 hours.
    """.trimIndent()

    @Test fun goodReportParses() {
        val r = WwvParser.parse(good)
        assertEquals(84, r.flux)
        assertEquals(7, r.aIndex)
        assertEquals(1.33, r.kIndex, 0.0)
        assertEquals("2026 Dec 22 0010 UTC", r.issued)
    }

    @Test fun savedMessageParses() {
        val text = WwvParserTest::class.java.getResourceAsStream("/outlook/wwv.txt")!!.readBytes().toString(Charsets.UTF_8)
        val r = WwvParser.parse(text)
        assertEquals(84, r.flux)
        assertEquals(7, r.aIndex)
        assertEquals(1.33, r.kIndex, 0.0)
        assertEquals("2026 Dec 22 0010 UTC", r.issued)
    }

    @Test fun emptyIsAnError() {
        try {
            WwvParser.parse("")
            fail("empty text must not parse")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("empty"))
        }
    }

    @Test fun malformedNamesWhatIsMissing() {
        try {
            WwvParser.parse("Solar flux 84 and estimated planetary A-index 7.\n")
            fail("a missing K-index must not parse")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("K-index"))
        }
        try {
            WwvParser.parse("nothing to see here\n")
            fail("a missing flux must not parse")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("flux"))
        }
    }

    @Test fun oversizedIsAnError() {
        try {
            WwvParser.parse("Solar flux 84\n".repeat(8192))
            fail("an oversized file must not parse")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("too large"))
        }
    }

    @Test fun issuedIsOptional() {
        val r = WwvParser.parse("Solar flux 120 and estimated planetary A-index 5.\nThe estimated planetary K-index at 1200 UTC on 22 December was 2.0.\n")
        assertEquals(120, r.flux)
        assertNull(r.issued)
    }
}
