// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test

/**
 * The memory-file editor: a file with zones, unknown fields and a channel outside the US bands; an edit
 * changes only that `ch` line, keeps every unmodelled token, and a refused edit changes nothing.
 */
class MemoryFileEditorTest {

    private val area = """
        # Ferrite dump v1, firmware test
        zone 1 "Home" scan=on shown=on
        ch 1 "Calling" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 step=12.5kHz busy=on hidden
        ch 2 "My Repeater" 146.94000 offset=-0.60000 mode=FM tone=D023N power=high zone=1
        ch 3 "Guard" 121.50000 offset=simplex mode=AM power=mid
        end
    """.trimIndent() + "\n"

    private fun edit(
        number: Int = 1,
        name: String = "Calling",
        rx: Long = 14_652_000L,
        tx: Long = 14_652_000L,
        split: Boolean = false,
        rxOnly: Boolean = false,
        mode: String = "NFM",
        txTone: String = "off",
        rxTone: String = "off",
        power: String = "low",
        skip: String = "",
        zone: Int? = 1,
    ) = MemoryChannelEdit(name, rx, tx, split, rxOnly, mode, txTone, rxTone, power, skip, zone)

    private fun line(text: String, prefix: String): String =
        text.lines().first { it.startsWith(prefix) }

    @Test fun readsZonesChannelsAndFlags() {
        val e = MemoryEditor(area)
        assertEquals(listOf("Home"), e.zones)
        assertTrue(e.problems.toString(), e.problems.isEmpty())
        assertTrue(e.readable)
        val c = e.channel(1)!!
        assertEquals("Calling", c.name)
        assertEquals(14_652_000L, c.rx10Hz)
        assertEquals("NFM", c.mode)
        assertEquals("low", c.power)
        assertEquals(1, c.zone)
        assertTrue(c.editable)
        assertEquals("D023N", e.channel(2)!!.txTone)
        assertEquals("high", e.channel(2)!!.power)
        assertEquals(14_634_000L, e.channel(2)!!.tx10Hz)
    }

    @Test fun anEntryOutsideTheUsBandsIsNotEditable() {
        val e = MemoryEditor(area)
        val guard = e.channel(3)!!
        assertFalse(guard.editable)
        assertNotNull(guard.reason)
        assertTrue(guard.reason!!.contains("outside the US amateur bands"))
        assertEquals("Guard", guard.name)
    }

    @Test fun renderWithoutAnEditIsByteIdentical() {
        val e = MemoryEditor(area)
        assertEquals(area, e.render())
        assertFalse(e.dirty)
    }

    @Test fun anEditChangesOnlyThatChannelLine() {
        val e = MemoryEditor(area)
        assertNull(e.edit(1, edit(name = "Renamed", rx = 14_662_000L, mode = "FM", power = "high", skip = "skip")))
        val out = e.render()
        assertTrue(out, e.dirty)
        val l1 = line(out, "ch 1 ")
        assertTrue(l1, l1.contains("\"Renamed\""))
        assertTrue(l1, l1.contains("146.62000"))
        assertTrue(l1, l1.contains("mode=FM"))
        assertTrue(l1, l1.contains("power=high"))
        assertTrue(l1, l1.contains("skip"))
        assertTrue(l1, l1.contains("zone=1"))
        // Every token the editor does not model survives, in its own order.
        for (t in listOf("step=12.5kHz", "busy=on", "hidden")) assertTrue(l1, l1.contains(t))
        // The other lines are exactly as they were.
        assertEquals(line(area, "ch 2 "), line(out, "ch 2 "))
        assertEquals(line(area, "zone 1"), line(out, "zone 1"))
        assertEquals(line(area, "# Ferrite"), line(out, "# Ferrite"))
        assertEquals(line(area, "end"), line(out, "end"))
    }

    @Test fun aZoneEditWritesTheZoneWordLast() {
        val e = MemoryEditor(area)
        assertNull(e.edit(1, edit(zone = null)))
        val l1 = line(e.render(), "ch 1 ")
        assertTrue(l1, l1.trimEnd().endsWith("zone=none"))
        assertNull(e.edit(1, edit(zone = 1)))
        assertTrue(line(e.render(), "ch 1 ").trimEnd().endsWith("zone=1"))
    }

    @Test fun anUnknownZoneIsRefused() {
        val e = MemoryEditor(area)
        val refused = e.edit(1, edit(zone = 2))
        assertNotNull(refused)
        assertTrue(refused!!.contains("zone"))
        assertEquals(area, e.render())
    }

    @Test fun anOutOfBandEntryIsKeptUnchanged() {
        val e = MemoryEditor(area)
        val refused = e.edit(3, edit(name = "Dropped"))
        assertNotNull(refused)
        assertEquals(area, e.render())
        assertFalse(e.dirty)
    }

    @Test fun aRefusedEditLeavesTheFileExactlyAsItWas() {
        val e = MemoryEditor(area)
        assertNotNull(e.edit(1, edit(rx = 12_150_000L)))
        assertNotNull(e.edit(1, edit(mode = "DMR")))
        assertNotNull(e.edit(1, edit(txTone = "59.9")))
        assertNotNull(e.edit(1, edit(power = "max")))
        assertNotNull(e.edit(1, edit(name = "way too long a name")))
        assertEquals(area, e.render())
        assertFalse(e.dirty)
    }

    @Test fun anEditThatLeavesTheBandIsRefused() {
        val e = MemoryEditor(area)
        // Receive in 2 m, transmit in 70 cm.
        assertNotNull(e.edit(1, edit(rx = 14_662_000L, tx = 44_600_000L)))
        assertEquals(area, e.render())
    }

    @Test fun hfChannelsAreEditableButMustStaySimplex() {
        val hf = """
            # Ferrite dump v1
            zone 1 "HF"
            ch 1 "40m CW" 7.20000 offset=simplex mode=CW power=mid zone=1
            end
        """.trimIndent() + "\n"
        val e = MemoryEditor(hf)
        assertTrue(e.channel(1)!!.editable)
        assertNull(e.edit(1, edit(name = "40m CW", rx = 721_000L, tx = 721_000L, mode = "CW")))
        assertNotNull(e.edit(1, edit(name = "40m CW", rx = 721_000L, tx = 722_000L, mode = "CW")))
        assertNotNull(e.edit(1, edit(name = "40m FM", rx = 721_000L, tx = 721_000L, mode = "FM")))
    }

    @Test fun offFlagWordsMeanOff() {
        // term/cmd.rs field(): a bare flag is on, `flag=off` (or `no`) is off. The editor must not
        // read `rxonly=off`, `skip=off` or `priority=off` as on, or an edit writes the flag back on.
        val f = "# Ferrite dump v1\nzone 1 \"Home\"\nch 1 \"A\" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 rxonly=off skip=off priority=off\nend\n"
        val e = MemoryEditor(f)
        assertTrue(e.readable)
        val c = e.channel(1)!!
        assertFalse(c.rxOnly)
        assertEquals("", c.skip)
        assertNull(e.edit(1, edit(name = "B")))
        val l = line(e.render(), "ch 1 ")
        assertFalse(l, l.contains("rxonly"))
        assertFalse(l, l.contains(" skip"))
        assertFalse(l, l.contains(" priority"))
    }

    @Test fun skipAndPriorityAreTakenInOrder() {
        fun ch(line: String): String {
            val e = MemoryEditor("# Ferrite dump v1\nzone 1 \"Home\"\n$line\nend\n")
            return e.channel(1)!!.skip
        }
        val base = "ch 1 \"A\" 146.52000 offset=simplex mode=NFM tone=off power=low"
        assertEquals("priority", ch("$base skip priority"))
        assertEquals("skip", ch("$base priority skip"))
        assertEquals("priority", ch("$base skip=on priority=on"))
        assertEquals("skip", ch("$base priority=on skip=on"))
        assertEquals("", ch("$base skip=off priority=off"))
    }

    @Test fun flagWordsMeanOnUnlessOffOrNo() {
        // cmd.rs on_off(): a bare flag is on; a value is off only for `off` or `no`.
        fun rxOnlyOf(word: String): Boolean {
            val l = "ch 1 \"A\" 146.52000 offset=simplex mode=NFM tone=off power=low rxonly=$word zone=1"
            return MemoryEditor("# Ferrite dump v1\nzone 1 \"Home\"\n$l\nend\n").channel(1)!!.rxOnly
        }
        for (w in listOf("on", "yes", "1", "true", "", "ON", "Yes")) assertTrue("rxonly=$w", rxOnlyOf(w))
        for (w in listOf("off", "no", "OFF", "No")) assertFalse("rxonly=$w", rxOnlyOf(w))
    }

    @Test fun aLaterFlagWordWins() {
        fun ch(line: String) = MemoryEditor("# Ferrite dump v1\nzone 1 \"Home\"\n$line\nend\n").channel(1)!!
        val base = "ch 1 \"A\" 146.52000 offset=simplex mode=NFM tone=off power=low"
        assertFalse(ch("$base rxonly rxonly=off zone=1").rxOnly)
        assertTrue(ch("$base rxonly=off rxonly zone=1").rxOnly)
        assertEquals("", ch("$base skip skip=off zone=1").skip)
        assertEquals("skip", ch("$base skip=off skip zone=1").skip)
        // priority=off clears only a priority, so the earlier skip stands.
        assertEquals("skip", ch("$base skip priority=off zone=1").skip)
        assertEquals("skip", ch("$base priority=off skip zone=1").skip)
    }

    @Test fun aToneIsEditedAndADcsWordIsAccepted() {
        val e = MemoryEditor(area)
        assertNull(e.edit(1, edit(txTone = "100.0", rxTone = "100.0")))
        assertTrue(line(e.render(), "ch 1 ").contains("tone=100.0"))
        assertNull(e.edit(1, edit(txTone = "D023N", rxTone = "off")))
        val l1 = line(e.render(), "ch 1 ")
        assertTrue(l1, l1.contains("txtone=D023N"))
        assertTrue(l1, l1.contains("rxtone=off"))
    }

    @Test fun anUnreadableFileChangesNothing() {
        val cut = area.substringBefore("end")
        val e = MemoryEditor(cut)
        assertFalse(e.readable)
        assertTrue(e.problems.toString(), e.problems.isNotEmpty())
        assertNotNull(e.edit(1, edit(name = "Nope")))
        assertEquals(cut, e.render())
        val empty = MemoryEditor("")
        assertFalse(empty.readable)
        assertTrue(empty.problems.isNotEmpty())
        assertEquals("", empty.render())
    }

    @Test fun crlfFilesKeepTheirLineEndsOnAnEdit() {
        val crlf = area.replace("\n", "\r\n")
        val e = MemoryEditor(crlf)
        assertNull(e.edit(1, edit(name = "Renamed")))
        val out = e.render()
        assertTrue(out, out.contains("\r\n"))
        assertTrue(out, out.contains("\"Renamed\""))
        // No bare LF was introduced: every line still ends with CRLF.
        assertFalse(out, out.replace("\r\n", "").contains("\n"))
    }

    @Test fun aQuotedNameSurvivesATokenizerRoundTrip() {
        val e = MemoryEditor(area)
        val l1 = line(e.render(), "ch 2 ")
        assertTrue(l1, l1.contains("\"My Repeater\""))
        assertEquals("My Repeater", e.channel(2)!!.name)
    }

    @Test fun simplexFmIsRefusedInTheCwOnlySubBands() {
        val e = MemoryEditor(area)
        assertNotNull(e.edit(1, edit(rx = 14_405_000L, tx = 14_405_000L, mode = "FM")))
        assertNotNull(e.edit(1, edit(rx = 14_405_000L, tx = 14_405_000L, mode = "NFM")))
        assertNotNull(e.edit(1, edit(rx = 5_005_000L, tx = 5_005_000L, mode = "FM")))
        // 50.5 MHz is in the 6 m band but past the 50.0-50.1 MHz CW-only part: FM is allowed there.
        assertNull(e.edit(1, edit(rx = 5_050_000L, tx = 5_050_000L, mode = "FM")))
        // CW is not one of the non-HF slot modes, so the radio would refuse it above 6.4 MHz (H1).
        assertNotNull(e.edit(1, edit(rx = 14_405_000L, tx = 14_405_000L, mode = "CW")))
        assertNull(e.edit(1, edit(rx = 5_005_000L, tx = 5_005_000L, mode = "AM")))
    }

    @Test fun aNonHfChannelRefusesUsbLsbAndCw() {
        for (mode in listOf("USB", "LSB", "CW")) {
            val e = MemoryEditor(area)
            val reason = e.edit(1, edit(rx = 14_652_000L, tx = 14_652_000L, mode = mode))
            assertNotNull("$mode on 2 m must be refused", reason)
            assertTrue(reason, reason!!.contains("not accepted"))
            assertEquals(area, e.render())
        }
        val ok = MemoryEditor(area)
        assertNull(ok.edit(1, edit(rx = 14_652_000L, tx = 14_652_000L, mode = "NAM")))
    }

    @Test fun aHugeToneDoesNotThrow() {
        assertTrue(MemoryFileRules.toneOk("100.0"))
        assertFalse(MemoryFileRules.toneOk("9999999999"))
        assertFalse(MemoryFileRules.toneOk("999"))
    }

    @Test fun aZoneOutsideTheRadioRangeIsAProblemNotACrash() {
        for (z in listOf("0", "513")) {
            val e = MemoryEditor("zone $z \"Bad\"\n" + area)
            assertFalse(e.readable)
            assertTrue(e.problems.toString(), e.problems.isNotEmpty())
        }
    }

    @Test fun anEditThatWouldExceedTheLineBufferIsRefused() {
        val long = "note=" + "A".repeat(300)
        val f = "# Ferrite dump v1\nzone 1 \"Home\"\nch 1 \"C\" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1 $long\nend\n"
        val e = MemoryEditor(f)
        assertTrue(e.readable)
        val refused = e.edit(1, edit(name = "Renamed"))
        assertNotNull(refused)
        assertTrue(refused!!.contains("255"))
        assertEquals(f, e.render())
    }

    @Test fun duplicateChannelLinesAreAProblem() {
        val f = "# Ferrite dump v1\nzone 1 \"Home\"\nch 1 \"A\" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1\n" +
            "ch 1 \"B\" 146.52000 offset=simplex mode=NFM tone=off power=low zone=1\nend\n"
        val e = MemoryEditor(f)
        assertFalse(e.readable)
        assertTrue(e.problems.toString(), e.problems.any { it.contains("more than once") })
    }

    @Test fun anEditPushesSeparateTokens() {
        val e = MemoryEditor(area)
        assertNull(e.edit(1, edit(split = true, tx = 14_700_000L)))
        val toks = MemoryEditor.tokenize(line(e.render(), "ch 1 "))
        assertTrue(toks.contains("offset=split"))
        assertTrue(toks.contains("tx=147.00000"))
        assertTrue(toks.none { it.contains(" ") })
        assertNull(e.edit(1, edit(txTone = "D023N", rxTone = "off")))
        val toks2 = MemoryEditor.tokenize(line(e.render(), "ch 1 "))
        assertTrue(toks2.contains("txtone=D023N"))
        assertTrue(toks2.contains("rxtone=off"))
        assertTrue(toks2.none { it.contains(" ") })
    }
}
