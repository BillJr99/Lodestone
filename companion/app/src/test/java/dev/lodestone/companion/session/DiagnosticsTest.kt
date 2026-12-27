// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsTest {
    private val pin = "The radio wants its PIN first."
    private val caveat = "Notes are scrubbed for obvious callsigns and coordinates. The scrub is best effort. Leftover free text can survive."

    @Test fun testDefaultReportOmitsCallsignPositionsNamesAndText() {
        val text = report()
        assertFalse(text.contains("N0CALL-7"))
        assertFalse(text.contains("51.5074"))
        assertFalse(text.contains("-0.1278"))
        assertFalse(text.contains("TowerName"))
        assertFalse(text.contains("EventName"))
        assertFalse(text.contains("EventText"))
        assertTrue(text.contains("Callsign omitted"))
        assertTrue(text.contains("Positions omitted"))
        assertTrue(text.contains("Event log not included"))
    }

    @Test fun testEachSwitchAddsOnlyItsField() {
        val call = report(options = ReportOptions(callsign = true), callsign = "W1AW")
        assertTrue(call.contains("W1AW"))
        assertFalse(call.contains("TowerName"))
        assertFalse(call.contains("EventName"))
        assertFalse(call.contains("EventText"))

        val names = report(options = ReportOptions(names = true, includeLog = true), callsign = "W1AW")
        assertTrue(names.contains("TowerName"))
        assertTrue(names.contains("EventName"))
        assertFalse(names.contains("W1AW"))
        assertFalse(names.contains("EventText"))

        val eventText = report(options = ReportOptions(text = true, includeLog = true), callsign = "W1AW")
        assertTrue(eventText.contains("EventText"))
        assertFalse(eventText.contains("EventName"))
        assertFalse(eventText.contains("W1AW"))
        assertFalse(eventText.contains("TowerName"))

        val log = report(options = ReportOptions(includeLog = true))
        assertTrue(log.contains("seq=42"))
        assertFalse(log.contains("EventName"))
        assertFalse(log.contains("EventText"))
        assertFalse(log.contains("3735928559"))
    }

    @Test fun testOwnerCallsignComesFromInfoNotState() {
        val text = report(options = ReportOptions(callsign = true), callsign = "W1AW", slotName = "N0CALL")
        assertTrue(text.contains("Owner callsign: W1AW"))
        assertFalse(text.contains("N0CALL"))
    }

    @Test fun testNotesCaveatIsPrinted() {
        assertTrue(report().contains(caveat))
    }

    @Test fun testObviousCallsignInNotesIsRemoved() {
        val text = report(notes = ReportNotes("Worked N0CALL on the way home", "", ""))
        assertFalse(text.contains("N0CALL"))
        assertTrue(text.contains("on the way home"))
    }

    @Test fun testObviousLatLonInNotesIsRemoved() {
        val text = report(notes = ReportNotes(
            "Stopped at 51.5074, -0.1278 and at 40.1N, 75.2W",
            "Marked 51.5N 0.1W and N40.123 W75.456 on the sheet",
            "lat 40.123456 lon -75.123456",
        ))
        assertFalse(text.contains("51.5074"))
        assertFalse(text.contains("-0.1278"))
        assertFalse(text.contains("51.5N"))
        assertFalse(text.contains("0.1W"))
        assertFalse(text.contains("40.1N"))
        assertFalse(text.contains("75.2W"))
        assertFalse(text.contains("N40.123"))
        assertFalse(text.contains("W75.456"))
        assertFalse(text.contains("40.123456"))
        assertFalse(text.contains("-75.123456"))
        assertTrue(text.contains("Stopped"))
        assertTrue(text.contains("on the sheet"))
        val hf = report(notes = ReportNotes("Heard 14.070, 7.074 on HF", "", ""))
        assertFalse(hf.contains("14.070"))
        assertFalse(hf.contains("7.074"))
        assertTrue(hf.contains("on HF"))
    }

    @Test fun testVersionAndAdjacentFrequenciesStayInNotes() {
        val text = report(notes = ReportNotes("firmware 0.1.0 2.4.6 tuned 146.520 145.230 then", "", ""))
        assertTrue(text.contains("firmware 0.1.0 2.4.6 tuned 146.520 145.230 then"))
    }

    @Test fun testUncompressedAprsPositionInNotesIsRemoved() {
        val text = report(notes = ReportNotes(
            "Copied 4012.34N/07530.12W> then firmware 0.1.0 tuned 146.520 145.230",
            "Also 4012.34N\\07530.12W done",
            "",
        ))
        assertFalse(text.contains("4012.34N/07530.12W"))
        assertFalse(text.contains("4012.34N\\07530.12W"))
        assertFalse(text.contains("4012.34"))
        assertFalse(text.contains("07530.12"))
        assertTrue(text.contains("> then"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
        assertTrue(text.contains("Copied"))
        assertTrue(text.contains("done"))
    }

    @Test fun testOverlayTableAprsPositionInNotesIsRemoved() {
        val text = report(notes = ReportNotes(
            "Copied 4012.34NL07530.12W# then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("4012.34"))
        assertFalse(text.contains("07530.12"))
        assertFalse(text.contains("NL07530"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
        assertTrue(text.contains("Copied"))
    }

    @Test fun testOverlayTableInProseStays() {
        val text = report(notes = ReportNotes(
            "Saw 4012.34N then table L and 07530.12W as separate notes, firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertTrue(text.contains("4012.34N"))
        assertTrue(text.contains("07530.12W"))
        assertTrue(text.contains("table L"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testAmbiguityAprsPositionInNotesIsRemoved() {
        // Ambiguity 2: two spaces after the dot, the spacing position() writes.
        val text = report(notes = ReportNotes(
            "Copied =4012.  N/07530.  W[left then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("4012"))
        assertFalse(text.contains("07530"))
        assertTrue(text.contains("left"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testAmbiguitySpacingInProseStays() {
        val text = report(notes = ReportNotes(
            "Met at 4012.  and left the note there, firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertTrue(text.contains("4012."))
        assertTrue(text.contains("and left"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testLowercaseHemisphereAprsPositionInNotesIsRemoved() {
        val text = report(notes = ReportNotes(
            "Copied 4012.34n/07530.12w> then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("4012.34"))
        assertFalse(text.contains("07530.12"))
        assertTrue(text.contains("> then"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testLowercaseHemisphereInProseStays() {
        val text = report(notes = ReportNotes(
            "Wrote 4012.34n in the margin and stopped, firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertTrue(text.contains("4012.34n"))
        assertTrue(text.contains("in the margin"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testMicEPacketInNotesIsRemoved() {
        // 45 N, 75 W, no speed, symbol [ and table /, as mic_e writes the two fields.
        val info = "`gX\u001c\u001c\u001c\u001c[/"
        val text = report(notes = ReportNotes(
            "Heard N0CALL>TU0P0P:$info then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("TU0P0P"))
        assertFalse(text.contains("N0CALL"))
        assertFalse(text.contains("`gX"))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testMicEDestinationInProseStays() {
        val text = report(notes = ReportNotes(
            "The label TU0P0P is not a packet, nor is TU0P0P-1, and a mark `note is prose. firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertTrue(text.contains("TU0P0P"))
        assertTrue(text.contains("TU0P0P-1"))
        assertTrue(text.contains("`note"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testMicEApostropheAndSsidInNotesIsRemoved() {
        // Kenwood-style info starts with an apostrophe. The destination may carry an SSID.
        val tick = "`gX\u001c\u001c\u001c\u001c[/"
        val apos = "'gX\u001c\u001c\u001c\u001c[/"
        val text = report(notes = ReportNotes(
            "Heard N0CALL>TU0P0P-1:$tick and N0CALL>TU0P0P:$apos then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("TU0P0P"))
        assertFalse(text.contains("`gX"))
        assertFalse(text.contains("'gX"))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("and"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testMicEDigipeaterStarInNotesIsRemoved() {
        // A used digipeater carries a star. Both info starters.
        val tick = "`gX\u001c\u001c\u001c\u001c[/"
        val apos = "'gX\u001c\u001c\u001c\u001c[/"
        val text = report(notes = ReportNotes(
            "Heard N0CALL>TU0P0P,WIDE1-1*,WIDE2-1:$tick and N0CALL>TU0P0P,WIDE1-1*,WIDE2-1:$apos then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("TU0P0P"))
        assertFalse(text.contains("`gX"))
        assertFalse(text.contains("'gX"))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("and"))
        assertTrue(text.contains("then"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testCompressedAprsFieldInNotesIsRemoved() {
        // Whole info field for 0 N 0 E with no course, the shape compressed() writes. Not a 4-character run.
        val text = report(notes = ReportNotes(
            "Pasted =/NN!!NN!!>  C hiking then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains("NN!!"))
        assertFalse(text.contains("=/NN"))
        assertTrue(text.contains("hiking"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testCompressedAprsPacketInNotesIsRemoved() {
        // Pasted TNC-2: the type byte follows ':'. Both '!' and '='.
        val equals = "=/5L!!<*e7>7P["
        val bang = "!/5L!!<*e7>7P["
        val text = report(notes = ReportNotes(
            "Heard N0CALL>APRS:$equals ab C then firmware 0.1.0 tuned 146.520 145.230",
            "Also N0CALL>APRS,WIDE1-1:$bang ab C done",
            "",
        ))
        assertFalse(text.contains("5L!!"))
        assertFalse(text.contains("<*e7"))
        assertFalse(text.contains(equals))
        assertFalse(text.contains(bang))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("ab C"))
        assertTrue(text.contains("WIDE1-1"))
        assertTrue(text.contains("done"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testTimestampedCompressedAprsInNotesIsRemoved() {
        val body = "/5L!!<*e7>7P["
        val text = report(notes = ReportNotes(
            "Copied @092345z${body}ab C then firmware 0.1.0 tuned 146.520 145.230",
            "Also N0CALL>APRS:/092345h${body} trail",
            "And /092345/$body kept the local stamp",
        ))
        assertFalse(text.contains("5L!!"))
        assertFalse(text.contains("<*e7"))
        assertFalse(text.contains("@092345z"))
        assertFalse(text.contains("/092345h"))
        assertFalse(text.contains("/092345/"))
        assertTrue(text.contains("Copied"))
        assertTrue(text.contains("trail"))
        assertTrue(text.contains("kept the local stamp"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testCompressedFragmentInProseStays() {
        val text = report(notes = ReportNotes(
            "The fragment NN!! is not a position, nor is 5L!!. A bare /5L!!<*e7>7P[ is not a type byte. firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertTrue(text.contains("NN!!"))
        assertTrue(text.contains("5L!!"))
        assertTrue(text.contains("/5L!!<*e7>7P["))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testGridShapedCompressedAprsInNotesIsRemoved() {
        // A Maidenhead-shaped run inside compressed lat or lon must not split the field.
        val text = report(notes = ReportNotes(
            "Heard N0CALL>APRS:!/FN20<*e7>7P[comment then firmware 0.1.0 tuned 146.520 145.230",
            "Also N0CALL>APRS:!/5L!!FN20>7P[comment done",
            "",
        ))
        assertFalse(text.contains("<*e7"))
        assertFalse(text.contains(">7P["))
        assertFalse(text.contains("5L!!"))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("comment"))
        assertTrue(text.contains("done"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testGridShapedMicEDestinationInNotesIsRemoved() {
        val info = "`gX\u001c\u001c\u001c\u001c[/"
        val text = report(notes = ReportNotes(
            "Heard N0CALL>LP00AA:$info then firmware 0.1.0 tuned 146.520 145.230",
            "",
            "",
        ))
        assertFalse(text.contains(info))
        assertFalse(text.contains("`gX"))
        assertTrue(text.contains("Heard"))
        assertTrue(text.contains("then"))
        assertTrue(text.contains("firmware 0.1.0 tuned 146.520 145.230"))
    }

    @Test fun testObviousMaidenheadInNotesIsRemoved() {
        val text = report(
            notes = ReportNotes("Copied FN20 then FN20xr and FN20ab12 off the MENU", "", ""),
            radioOn = false,
            callsign = "",
            model = "phone",
        )
        assertFalse(text.contains("FN20"))
        assertFalse(text.contains("FN20xr"))
        assertFalse(text.contains("FN20ab12"))
        assertFalse(text.contains("xr"))
        assertFalse(text.contains("ab12"))
        assertTrue(text.contains("MENU"))
        assertTrue(text.contains("off the"))
    }

    @Test fun testRefusalUsesTheAppsFixedPinMessage() {
        val text = report(options = ReportOptions(includeLog = true), logError = pin)
        assertTrue(text.contains(pin))
    }

    @Test fun testReportIsCappedAt300Lines() {
        val note = (1..400).joinToString("\n") { "line $it" }
        val text = report(notes = ReportNotes(note, "", ""))
        assertTrue(text.lines().size <= 300)
        assertTrue(text.contains("truncated"))
        assertTrue(text.contains("Lodestone Companion report"))
    }

    @Test fun testReportIsCappedAt32KB() {
        val text = report(notes = ReportNotes("A".repeat(40_000) + " N0CALL", "", ""))
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 32 * 1024)
        assertTrue(text.contains("truncated"))
        assertTrue(text.contains("Lodestone Companion report"))
        assertFalse(text.contains("N0CALL"))
    }

    @Test fun testCoordinatesNeverAppearUnderAnyOption() {
        for (opt in combos()) {
            val text = report(options = opt, records = listOf(sentinel()))
            assertFalse(text.contains("51.5074"))
            assertFalse(text.contains("-0.1278"))
            assertFalse(text.contains("515074000"))
            assertFalse(text.contains("-1278000"))
        }
    }

    @Test fun testTransportIdentifierNeverAppears() {
        for (opt in combos()) {
            val text = report(options = opt, deviceName = "walkie-secret", deviceId = "AA:BB:CC:DD:EE:FF")
            assertFalse(text.contains("walkie-secret"))
            assertFalse(opt.toString(), text.contains("AA:BB:CC:DD:EE:FF"))
        }
    }

    @Test fun testEmptyRadioSectionStillRenders() {
        val text = report(radioOn = false)
        assertTrue(text.contains("Radio"))
        assertTrue(text.contains("No radio state."))
    }

    @Test fun testErrorIsReportedAsCategoryOnly() {
        val cases = listOf(
            "The connection to the radio was lost. N0CALL" to "connection lost",
            "That PIN was refused for N0CALL" to "pairing or PIN",
            "The radio did not answer (walkie-secret)" to "timeout",
            "Location permission missing at 51.5074, -0.1278" to "permission",
            "link down AA:BB:CC:DD:EE:FF" to "transport failed",
        )
        for ((err, category) in cases) {
            val text = report(error = err, deviceName = "phone", deviceId = "1")
            assertTrue(text.contains("Error $category"))
            assertFalse(text.contains(err))
            assertFalse(text.contains("N0CALL"))
            assertFalse(text.contains("walkie-secret"))
            assertFalse(text.contains("51.5074"))
            assertFalse(text.contains("AA:BB:CC:DD:EE:FF"))
        }
    }

    @Test fun testSlotNamesOmittedByDefault() {
        val names = listOf("N0CALL", "AA:BB:CC:DD:EE:FF", "51.5N 0.1W")
        val off = report(slotName = names[0], extraSlots = names.drop(1))
        names.forEach { assertFalse(off.contains(it)) }
        val on = report(options = ReportOptions(names = true), slotName = names[0], extraSlots = names.drop(1))
        names.forEach { assertTrue(on.contains(it)) }
    }

    @Test fun testEventIdIsNeverEmitted() {
        val row = sentinel()
        for (opt in combos()) {
            val text = report(options = opt, records = listOf(row), slotName = "SlotA")
            assertFalse(text.contains("3735928559"))
            assertFalse(text.contains("deadbeef", ignoreCase = true))
            assertFalse(text.contains("24601"))
            assertFalse(text.contains("24602"))
        }
        val shown = report(options = ReportOptions(includeLog = true), records = listOf(row), slotName = "SlotA")
        assertTrue(shown.contains("seq=${row.seq}"))
        assertTrue(shown.contains("ago=${row.agoSeconds}"))
        assertTrue(shown.contains("source=${row.source}"))
        assertTrue(shown.contains("slot=${row.slot}"))
        assertTrue(shown.contains("flags=${row.flags}"))
        assertTrue(shown.contains("freq=${row.frequency10Hz}"))
        assertFalse(shown.contains("SENTINELNAME"))
        assertFalse(shown.contains("SENTINELTEXT"))
        assertFalse(shown.contains("515074000"))
    }

    private fun sentinel() = LogRecord(
        seq = 42, agoSeconds = 7, source = 3, slot = 1, flags = 5, frequency10Hz = 14_652_000,
        id = 3735928559L, x = 24601, y = 24602, lat = 515074000, lon = -1278000,
        name = "SENTINELNAME", text = "SENTINELTEXT",
    )

    private fun combos(): List<ReportOptions> {
        val out = ArrayList<ReportOptions>()
        for (c in listOf(false, true)) for (n in listOf(false, true)) for (t in listOf(false, true)) for (g in listOf(false, true)) {
            out.add(ReportOptions(c, n, t, g))
        }
        return out
    }

    private fun report(
        options: ReportOptions = ReportOptions(),
        notes: ReportNotes = ReportNotes("", "", ""),
        records: List<LogRecord> = listOf(LogRecord(42, 7, 0, 0, 1, 14_652_000, 99, 0, 0, 515074000, -1278000, "EventName", "EventText")),
        error: String? = null,
        callsign: String = "N0CALL-7",
        slotName: String = "TowerName",
        extraSlots: List<String> = listOf("B", "C"),
        deviceName: String = "walkie-secret",
        deviceId: String = "AA:BB:CC:DD:EE:FF",
        radioOn: Boolean = true,
        model: String = "phone",
        logError: String? = null,
    ): String {
        val slots = listOf(slot(slotName)) + extraSlots.map { slot(it) }
        val radio = if (radioOn) RadioState(0, 0, 80, 7400, 2, 6, 51.5074, -0.1278, slots) else null
        val connection = ConnectionUi(
            stage = Stage.Ready,
            device = Device(deviceId, deviceName, -40),
            mode = LinkMode.Link,
            hello = Hello(1, 240, true, "mock", 1, 4),
            info = Info("mock", 10, 2, 1, callsign),
            error = error,
        )
        return Diagnostics.build(
            DeviceFacts("14", 34, model, "1.0.0", 3),
            connection,
            radio,
            KissUi(),
            if (options.includeLog) records else emptyList(),
            options,
            notes,
            logError,
        )
    }

    private fun slot(name: String) = SlotState(1, 11, 0, 14_652_000, 0, 2, -70, name)
}
