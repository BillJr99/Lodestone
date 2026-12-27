// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The counter and tone-search lines the radio's screen text sends (LINK-19). */
class ProbeResultsTest {
    @Test fun counterLineParses() {
        val c = ProbeResults.counter(listOf("counter freq=146.52000 s=\"S9\" meter=17 live=1 hold=0"))!!
        assertEquals(14_652_000L, c.freq10Hz)
        assertEquals("S9", c.signal)
        assertEquals(17, c.meter)
        assertEquals(true, c.live)
        assertEquals(false, c.hold)
    }

    @Test fun counterListeningHasNoReading() {
        val c = ProbeResults.counter(listOf("counter freq=0 s=\"\" meter=0 live=0 hold=0"))!!
        assertEquals(0L, c.freq10Hz)
        assertEquals("", c.signal)
        assertEquals(0, c.meter)
        assertEquals(false, c.live)
        assertEquals(false, c.hold)
    }

    @Test fun toneSearchLineParsesQuotedValuesAndHits() {
        val t = ProbeResults.toneSearch(listOf("tsearch slot=A found=\"T 100.0\" open=1 s=\"S9\" ask=0 hits=\"T 100.0,T 107.0\""))!!
        assertEquals("A", t.slot)
        assertEquals("T 100.0", t.found)
        assertEquals(true, t.open)
        assertEquals("S9", t.signal)
        assertEquals(false, t.askTx)
        assertEquals(listOf("T 100.0", "T 107.0"), t.hits)
    }

    @Test fun toneSearchSearchingAndDcs() {
        val t = ProbeResults.toneSearch(listOf("tsearch slot=B found=\"D023N\" open=0 s=\"+10\" ask=1 hits=\"\""))!!
        assertEquals("B", t.slot)
        assertEquals("D023N", t.found)
        assertEquals(false, t.open)
        assertEquals("+10", t.signal)
        assertEquals(true, t.askTx)
        assertEquals(emptyList<String>(), t.hits)
    }

    @Test fun otherScreensHaveNoResult() {
        assertNull(ProbeResults.counter(listOf("home freq=146.52000", "screen home")))
        assertNull(ProbeResults.toneSearch(listOf("counter freq=146.52000 s=\"S9\" meter=17 live=1 hold=0")))
    }
}
