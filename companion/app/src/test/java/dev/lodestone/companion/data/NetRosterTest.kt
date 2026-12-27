// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Lodestone companion, M12: import a net roster from CSV and list who has not checked in.
 * Pure, no Android types. The CSV carries quoted fields, blank lines and duplicate callsigns.
 */
class NetRosterTest {
    private val csv = """
        "N1ABC","Alice Example",,"Traffic"
        N2DEF,"Bob Example",,

        "n1abc","Alice Again",,"Priority"
        N3GHI,"Cara Example",,
    """.trimIndent()

    private fun entry(call: String, name: String, grid: String, checkedOut: Boolean = false) =
        NetEntry(callsign = call, nameNote = name, checkedInAtMs = 0L, checkedOutAtMs = if (checkedOut) 1L else null, gridSquare = grid)

    private fun session(entries: List<NetEntry>) = NetSession(id = 1L, name = "Net", frequencyMhz = 146.52, mode = "FM", openedAtMs = 0L, entries = entries)

    @Test fun aCsvGivesTheRosterWithQuotedFieldsAndBlankLinesSkipped() {
        val roster = NetRoster.parse(csv)
        assertEquals(listOf("N1ABC", "N2DEF", "N3GHI"), roster.map { it.callsign })
        assertEquals("Alice Example", roster[0].nameNote)
        assertEquals("", roster[0].gridSquare)
    }

    @Test fun missingListsExactlyTheAbsentCallsignsCaseInsensitively() {
        val roster = NetRoster.parse(csv)
        val checkedIn = setOf("N1ABC", "n3ghi")
        assertEquals(listOf("N2DEF"), NetRoster.missing(roster, checkedIn))
    }

    @Test fun duplicateCallsignsCollapseToTheFirstRow() {
        val roster = NetRoster.parse(csv)
        assertEquals(1, roster.count { it.callsign.equals("N1ABC", ignoreCase = true) })
        assertEquals("Alice Example", roster.first { it.callsign.equals("N1ABC", true) }.nameNote)
    }

    @Test fun missingComparesAgainstTheNetSessionEntries() {
        val roster = NetRoster.parse("N1ABC,Alice,,\nN2DEF,Bob,,")
        assertEquals(listOf("N2DEF"), NetRoster.missing(roster, NetRoster.checkedInCalls(session(listOf(entry("n1abc", "Alice", ""))))))
    }

    @Test fun aHeaderRowIsNotARosterEntry() {
        val roster = NetRoster.parse("callsign,name,grid,traffic\nN1ABC,Alice,,")
        assertEquals(listOf("N1ABC"), roster.map { it.callsign })
    }

    @Test fun oneRowPerLineIsFine() {
        val roster = NetRoster.parse("N1ABC,Alice,,\nN2DEF,Bob,,")
        assertEquals(listOf("N1ABC", "N2DEF"), NetRoster.missing(roster, emptySet()))
    }
}
