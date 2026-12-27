// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The setup wizard's settings record (the radio wizard's callsign and region steps, SETUP-2 and
 * SETUP-3): the callsign at bytes [0..10) and the region at byte 71 of the `what::SETTINGS` record,
 * as the radio's `persist!(Settings { callsign, owner, boot_card, region, ... })` order has them.
 */
class SettingsWizardTest {
    private fun record(callsign: String = "N0CALL", region: Int = 1, size: Int = 300): ByteArray {
        val rec = ByteArray(size)
        val name = callsign.toByteArray(Charsets.US_ASCII).copyOf(10)
        name.copyInto(rec)
        rec[SettingsWizard.REGION_OFFSET] = region.toByte()
        return rec
    }

    @Test fun parsesCallsignAndRegionAtTheRadioOffsets() {
        val s = SettingsWizard.parseSettingsRecord(record("W1ABC", 4))!!
        assertEquals("W1ABC", s.callsign)
        assertEquals(4, s.region)
    }

    @Test fun shortRecordsDoNotParse() {
        assertNull(SettingsWizard.parseSettingsRecord(ByteArray(10)))
    }

    @Test fun patchUppercasesAndTruncatesTheCallsignAndKeepsTheRegion() {
        val rec = record("N0CALL", 4)
        val out = SettingsWizard.patchSettingsRecord(rec, "w1abc-defghij")
        assertEquals("W1ABC-DEFG", String(out.copyOfRange(0, 10), Charsets.US_ASCII))
        assertEquals(4, out[SettingsWizard.REGION_OFFSET].toInt() and 0xFF)
        assertEquals(rec.size, out.size)
    }

    @Test fun regionNamesMatchTheRadioLists() {
        assertEquals(8, SettingsWizard.REGION_NAMES.size)
        assertEquals("United States", SettingsWizard.REGION_NAMES[0])
    }
}
