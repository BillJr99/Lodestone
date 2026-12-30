// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.GeneralSettings
import dev.lodestone.companion.protocol.FrameAssembler
import dev.lodestone.companion.protocol.LinkCodec
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.transport.MockRadio
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** lode-sweep-3 slice 1c: the companion data and update faults, one regression test per finding. */
class Sweep1cTest {
    private val chirpHeader = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,Mode,TStep,Skip,Comment,Latitude,Longitude,Nearest City"

    // 1: safeBenchText leaked a file:/// scheme and its directory.
    @Test fun aFileSchemePathIsRedactedWhole() {
        val out = safeBenchText("saved under file:///home/alice/backup.bin")
        assertFalse("the scheme survived: $out", out.contains("file:///"))
        assertFalse("a directory survived: $out", out.contains("/home/alice"))
        assertFalse(out.contains("backup.bin"))
        assertTrue(out.contains("[path redacted]"))
    }

    // 2: reassemble accepted 1/3 with 3/3 and dropped the missing middle part.
    @Test fun reassemblyRefusesAMissingMiddlePart() {
        assertNull(reassemble(listOf("ICS213 1/3: A", "ICS213 3/3: C")))
        assertEquals("ABC", reassemble(listOf("ICS213 1/3: A", "ICS213 2/3: B", "ICS213 3/3: C")))
    }

    // 6: a record that stops at byte 95 still carries the three FM fields, but not the sleep timer.
    @Test fun aRecordThatEndsAfterTheFmBlockShowsTheThreeFmFieldsAndNoSleep() {
        // A record the radio can send: the shortest one already holds the FM block, and the sleep byte is far later.
        val rec = ByteArray(GeneralSettings.MIN_LEN)
        rec[GeneralSettings.FM_STEP_AT] = 2
        rec[GeneralSettings.FM_AGC_AT] = 7
        rec[GeneralSettings.FM_MONITOR_AT] = 1
        val g = GeneralSettings.parse(rec)
        assertTrue(g.fmFieldsPresent)
        assertEquals(2, g.fmStep)
        assertEquals(7, g.fmAgc)
        assertTrue(g.fmMonitor)
        assertFalse("the sleep byte is past this record", g.fmSleepPresent)
        assertEquals(-1, g.fmSleep)
        // A longer record that ends just past the FM block still shows the three fields and still hides the sleep.
        val mid = GeneralSettings.parse(ByteArray(GeneralSettings.FM_MONITOR_AT + 40))
        assertTrue(mid.fmFieldsPresent)
        assertFalse(mid.fmSleepPresent)
        val full = ByteArray(GeneralSettings.FM_SLEEP_AT + 1)
        full[GeneralSettings.FM_SLEEP_AT] = 6
        assertTrue(GeneralSettings.parse(full).fmSleepPresent)
        assertEquals(6, GeneralSettings.parse(full).fmSleep)
    }

    // 7: a second check-in keeps the time the station first checked in.
    @Test fun aSecondCheckInKeepsTheFirstCheckInTime() = runBlocking {
        var now = 1_000L
        val store = MemoryNetStore { now }
        store.startNet("Practice", 146.52, "FM")
        store.checkIn("N0CALL", "", null, null)
        val first = store.state.value.activeNet!!.entries.single().checkedInAtMs
        now = 9_000L
        store.checkIn("N0CALL", "", null, null, Traffic.Priority)
        val entry = store.state.value.activeNet!!.entries.single()
        assertEquals("the check-in time moved", first, entry.checkedInAtMs)
        assertEquals(Traffic.Priority, entry.traffic)
    }

    // 8: the key does not change with the phone's locale, and a DTCS row keeps its code.
    @Test fun aRepeaterKeyIsLocaleIndependentAndADtcsRowKeepsItsCode() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val r = Repeater("N0CALL", rxMhz = 146.94, toneMode = "DTCS", toneHz = 23.0)
            assertEquals("N0CALL|146.94000", r.key)
            assertEquals("146.5200", ChirpCsv.parse("$chirpHeader\r\n0,,146.52,,0.6,,88.5,88.5,,,FM,5.00,,,\r\n")
                .repeaters.single().name)
            val dtcs = ChirpCsv.parse("$chirpHeader\r\n0,W3XYZ,146.94,-,0.6,DTCS,88.5,88.5,023,NN,FM,5.00,,,\r\n").repeaters.single()
            assertEquals("DTCS", dtcs.toneMode)
            assertEquals("the DCS code is kept, not the CTCSS tone", 23.0, dtcs.toneHz!!, 1e-9)
            val tone = ChirpCsv.parse("$chirpHeader\r\n0,W3XYZ,146.94,-,0.6,Tone,141.3,88.5,023,NN,FM,5.00,,,\r\n").repeaters.single()
            assertEquals(141.3, tone.toneHz!!, 1e-9)
        } finally {
            Locale.setDefault(saved)
        }
    }

    // 10: an empty page list gives one final page, not an exception.
    @Test fun anEmptyPageListStillReadsOneFinalPage() {
        val radio = MockRadio().also { it.screenPages = emptyList() }
        val answer = FrameAssembler().feed(radio.receive(LinkCodec.build(Msg.UI, 1)).single()).single()
        assertEquals(Msg.UI or LinkCodec.ANSWER, answer.type)
        assertEquals(0, answer.payload[0].toInt())          // Status.Ok
        assertEquals("the page is marked final", 0, answer.payload[1].toInt())
        assertTrue(String(answer.payload, 2, answer.payload.size - 2, Charsets.US_ASCII).startsWith("screen home"))
    }
}
