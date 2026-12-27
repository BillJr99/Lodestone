// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.runBlocking

/** Form validation, the numbered-part split, and the wire text. Pure Kotlin: no Android, no network. */
class Ics213Test {
    private val form = Ics213Form(
        to = "w3abc-9", from = "Dana Ruiz, Duty Officer", subject = "Fuel status",
        message = "Generator fuel lasts until 0600 local. Request resupply at the morning changeover.",
        reply = "Confirm the resupply window.", approvedBy = "Avery Stone, Chief",
    )

    // -- validation --

    @Test
    fun valid_form_has_no_problems() {
        assertEquals(emptyList<String>(), ics213Validate(form))
    }

    @Test
    fun each_required_blank_field_is_reported() {
        val problems = ics213Validate(Ics213Form())
        assertTrue(problems.any { it.contains("who the message goes to") })
        assertTrue(problems.any { it.contains("who the message is from") })
        assertTrue(problems.any { it.contains("subject") })
        assertTrue(problems.any { it.contains("message body") })
        assertEquals(4, problems.size)
    }

    @Test
    fun the_addressee_is_capped_at_nine_characters() {
        assertTrue(ics213Validate(form.copy(to = "W3ABC-9XYZ")).any { it.contains("9 characters") })
        assertTrue(ics213Validate(form.copy(to = "W3ABC-9 ")).isEmpty())   // trim first, then judge
    }

    @Test
    fun an_over_long_body_is_refused_not_cut() {
        val long = "x".repeat(ICS213_MAX_MESSAGE + 1)
        assertTrue(ics213Validate(form.copy(message = long)).any { it.contains("$ICS213_MAX_MESSAGE characters") })
    }

    @Test
    fun a_body_that_would_need_too_many_parts_is_refused() {
        // long words wrap one to a part; with the header fields this body (587 characters, under the cap) needs 23 parts
        val long = List(21) { "w".repeat(27) }.joinToString(" ")
        assertTrue(ics213Validate(form.copy(message = long)).any { it.contains("$ICS213_MAX_PARTS APRS messages") })
    }

    @Test
    fun optional_lines_have_caps() {
        assertTrue(ics213Validate(form.copy(reply = "r".repeat(121))).any { it.contains("reply line") })
        assertTrue(ics213Validate(form.copy(approvedBy = "a".repeat(61))).any { it.contains("approved-by") })
    }

    // -- splitting and the wire parts --

    @Test
    fun a_short_message_is_one_numbered_part() {
        val parts = ics213Parts("Coffee arrived.")
        assertEquals(listOf("ICS213 1/1: Coffee arrived."), parts)
    }

    @Test
    fun every_part_fits_one_aprs_message_and_reassembles() {
        val body = "Generator fuel lasts until 0600 local. Request resupply. Shelter population is 42. " +
            "The radio net moves to the backup frequency at dusk. Bring printed forms."
        val parts = ics213Parts(body)
        assertTrue(parts.size in 2..ICS213_MAX_PARTS)
        for (part in parts) {
            assertTrue("too long: $part", part.length <= 67)
        }
        assertEquals(body, reassemble(parts))
        for ((index, part) in parts.withIndex()) {
            val parsed = parseIcs213Part(part)
            assertNotNull(parsed)
            assertEquals(index + 1, parsed!!.number)
            assertEquals(parts.size, parsed.total)
        }
    }

    @Test
    fun a_word_longer_than_the_width_is_hard_broken() {
        val word = "F".repeat(120)
        val parts = ics213Parts(word)
        assertTrue(parts.size > 1)
        for (part in parts) assertTrue(part.length <= 67)
        assertEquals(word, reassemble(parts))
    }

    @Test
    fun the_split_breaks_on_spaces_not_mid_word_when_it_can() {
        val words = setOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india", "juliet", "kilo", "lima")
        val parts = ics213Parts("alpha bravo charlie delta echo foxtrot golf hotel india juliet kilo lima")
        for (part in parts.dropLast(1)) {           // every part but the last must end on a word boundary
            val payload = parseIcs213Part(part)!!.payload
            val last = payload.substringAfterLast(' ')
            assertTrue("part ends mid-word: $payload", last in words)
        }
        assertEquals(ics213Body("alpha bravo charlie delta echo foxtrot golf hotel india juliet kilo lima"), reassemble(parts))
    }

    @Test
    fun whitespace_runs_collapse_so_reassembly_matches_the_parts() {
        val body = "line one.\n\nline two\ttabbed   spaces."
        val parts = ics213Parts(body)
        assertEquals("line one. line two tabbed spaces.", reassemble(parts))
    }

    @Test
    fun reassembly_rejects_malformed_missing_and_inconsistent_parts() {
        assertNull(reassemble(emptyList()))
        assertNull(reassemble(listOf("no prefix here")))
        assertNull(reassemble(listOf("ICS213 1/2: first")))                       // part 2 missing
        assertNull(reassemble(listOf("ICS213 2/2: second", "ICS213 2/2: second"))) // dedupes to one part, and part 1 is missing
        assertEquals("firstsecond", reassemble(listOf("ICS213 2/2: second", "ICS213 1/2: first")))  // order is fixed by the part numbers
        assertNull(parseIcs213Part("ICS213 0/2: zero"))
        assertNull(parseIcs213Part("ICS213 3/2: past the end"))
        assertNull(parseIcs213Part("ICS213 x/y: not numbers"))
    }

    // -- the plain-text wire form --

    @Test
    fun the_wire_text_holds_every_heading() {
        val text = ics213Wire(form.copy(dateUtc = "2026-12-07 18:00:00"))
        for (heading in listOf("ICS-213 GENERAL MESSAGE", "To: W3ABC-9", "From: Dana Ruiz, Duty Officer",
                "Date/time: 2026-12-07 18:00:00 UTC", "Subject: Fuel status",
                "Generator fuel lasts until 0600 local", "Confirm the resupply window.", "Approved by: Avery Stone, Chief")) {
            assertTrue("missing: $heading", text.contains(heading))
        }
    }

    @Test
    fun blank_optional_lines_and_the_date_are_left_out() {
        val text = ics213Wire(Ics213Form(to = "W3ABC", from = "X", subject = "S", message = "M"))
        assertFalse(text.contains("Reply"))
        assertFalse(text.contains("Approved by"))
        assertTrue(text.contains("Date/time: not set UTC"))
    }

    @Test
    fun the_summary_line_counts_the_parts_on_the_air() {
        // the count is what the send really queues: the header fields add parts
        assertEquals("ICS-213 to W3ABC-9: Fuel status (4 parts)", ics213SummaryLine(form.copy(message = "one two three four five six seven eight nine ten eleven twelve")))
        assertEquals("ICS-213 to W3ABC-9: Fuel status (3 parts)", ics213SummaryLine(form.copy(message = "short")))
    }

    // -- fix round 1 --

    @Test
    fun the_header_fields_lead_what_goes_on_the_air() {
        val full = ics213FullText(form)
        assertTrue(full.contains("From: Dana Ruiz, Duty Officer"))
        assertTrue(full.contains("Subj: Fuel status"))
        assertTrue(full.contains("Reply: Confirm the resupply window."))
        assertTrue(full.contains("Approved by: Avery Stone, Chief"))
        assertTrue(full.contains("Generator fuel lasts until 0600 local"))
        // the numbered parts carry the whole form and reassemble to it exactly
        val parts = ics213Parts(full)
        assertTrue(parts.size in 2..ICS213_MAX_PARTS)
        for (part in parts) assertTrue("too long: $part", part.length <= 67)
        assertEquals(full, reassemble(parts))
    }

    @Test
    fun the_send_loop_waits_for_a_free_queue_slot() = runBlocking {
        val parts = listOf("ICS213 1/2: a", "ICS213 2/2: b")
        val sent = mutableListOf<String>()
        var polls = 0
        val waits = mutableListOf<Long>()
        val report = ics213SendParts(
            parts, maxInFlight = 2,
            send = { part -> sent += part; SendResult.Queued(true) },
            inFlight = { polls++; if (sent.size >= 1 && polls < 3) 2 else 0 },
            waitMs = 10, maxWaitMs = 10_000,
            sleep = { waits += it },
        )
        assertTrue("the loop must wait for a slot before part 2", waits.isNotEmpty())
        assertEquals(listOf("ICS213 1/2: a", "ICS213 2/2: b"), sent)
        assertTrue(report.complete)
        assertEquals(2, report.sent)
    }

    @Test
    fun the_send_loop_stops_when_the_queue_stays_full() = runBlocking {
        val parts = listOf("ICS213 1/3: a", "ICS213 2/3: b", "ICS213 3/3: c")
        val sent = mutableListOf<String>()
        val report = ics213SendParts(
            parts, maxInFlight = 2,
            send = { part -> sent += part; SendResult.Queued(true) },
            inFlight = { 2 },
            waitMs = 10, maxWaitMs = 50,
            sleep = { },
        )
        assertEquals(listOf("ICS213 1/3: a"), sent)   // part 1 queued; nothing else
        assertEquals(1, report.sent)
        assertFalse(report.complete)
        assertTrue(report.whyStopped!!.contains("part 2 was not sent"))
    }

    @Test
    fun a_refused_part_stops_the_loop_and_says_what_went_out() = runBlocking {
        val parts = listOf("ICS213 1/3: a", "ICS213 2/3: b", "ICS213 3/3: c")
        val sent = mutableListOf<String>()
        val report = ics213SendParts(
            parts, maxInFlight = 4,
            send = { part -> if (part.startsWith("ICS213 2/")) SendResult.Failed("busy") else { sent += part; SendResult.Queued(true) } },
            inFlight = { 0 },
        )
        assertEquals(listOf("ICS213 1/3: a"), sent)
        assertEquals(1, report.sent)
        assertFalse(report.complete)
        assertTrue(report.whyStopped!!.contains("part 2 was refused"))
        assertTrue(report.whyStopped!!.contains("busy"))
    }

    @Test
    fun the_send_note_says_what_went_out() {
        assertEquals(
            "Sent ICS-213 to W3ABC-9: Fuel status (2 parts); all 2 parts went out.",
            ics213SendNote(Ics213SendReport(2, 2, null), "ICS-213 to W3ABC-9: Fuel status (2 parts)"),
        )
        val partial = ics213SendNote(
            Ics213SendReport(1, 2, "the radio's outgoing queue stayed full, so part 2 was not sent"),
            "ICS-213 to W3ABC-9: Fuel status (2 parts)",
        )
        assertTrue(partial.startsWith("Sent parts 1-1 of 2"))
        assertTrue(partial.contains("part 2 was not sent"))
        assertEquals("Nothing was sent: part 1 was refused: busy.", ics213SendNote(Ics213SendReport(0, 2, "part 1 was refused: busy"), "x"))
    }

    @Test
    fun the_date_is_stamped_when_the_form_left_it_blank() {
        assertEquals("2026-12-07 18:00:00", ics213WithDate(form.copy(dateUtc = ""), "2026-12-07 18:00:00").dateUtc)
        assertEquals("already set", ics213WithDate(form.copy(dateUtc = "already set"), "2026-12-07 18:00:00").dateUtc)
    }

    @Test
    fun the_radio_refuses_pipe_tilde_and_brace_so_validation_does_too() {
        for (bad in listOf("pipe | here", "tilde ~ here", "brace { here")) {
            assertTrue(ics213Validate(form.copy(message = bad)).any { it.contains("plain ASCII") })
        }
    }

    @Test
    fun accented_or_dash_punctuated_text_is_refused() {
        assertTrue(ics213Validate(form.copy(message = "caf\u00e9 open at six")).any { it.contains("plain ASCII") })
        assertTrue(ics213Validate(form.copy(from = "Dana Ruiz \u2013 duty officer")).any { it.contains("plain ASCII") })
    }

    @Test
    fun the_addressee_takes_callsign_characters_only() {
        assertTrue(ics213Validate(form.copy(to = "W3 ABC")).any { it.contains("letters, numbers and dashes") })
        assertTrue(ics213Validate(form.copy(to = "W3ABC-9!")).any { it.contains("letters, numbers and dashes") })
        assertTrue(ics213Validate(form.copy(to = "w3abc-9")).isEmpty())
    }

    @Test
    fun a_repeated_identical_part_is_counted_once_but_a_conflict_is_refused() {
        assertEquals("firstsecond", reassemble(listOf("ICS213 1/2: first", "ICS213 2/2: second", "ICS213 2/2: second")))
        assertNull(reassemble(listOf("ICS213 1/2: first", "ICS213 2/2: second", "ICS213 2/2: different text")))
    }

    // -- fix round 2 --

    @Test
    fun the_queue_count_spans_every_peer_and_ignores_finished_messages() {
        val messages = listOf(
            AprsMessage(false, MessageState.Pending, 1, 10, "W3ABC-9", "to a"),
            AprsMessage(false, MessageState.Retrying, 3, 20, "K1XYZ-1", "to b, another station"),
            AprsMessage(false, MessageState.Acked, 1, 30, "W3ABC-9", "acknowledged"),
            AprsMessage(false, MessageState.Failed, 9, 40, "K1XYZ-1", "given up"),
            AprsMessage(true, MessageState.Unread, 0, 50, "W3ABC-9", "inbound from the station"),
            AprsMessage(false, MessageState.Read, 0, 60, "W3ABC-9", "read"),
        )
        assertEquals(2, ics213InFlight(messages))
        assertEquals(0, ics213InFlight(emptyList()))
    }

    @Test
    fun the_send_loop_reports_each_part_as_it_starts() = runBlocking {
        val seen = mutableListOf<Pair<Int, Int>>()
        val report = ics213SendParts(
            listOf("ICS213 1/2: a", "ICS213 2/2: b"),
            send = { SendResult.Queued(true) },
            inFlight = { 0 },
            onPart = { k, n -> seen += k to n },
        )
        assertEquals(listOf(1 to 2, 2 to 2), seen)
        assertTrue(report.complete)
    }

    @Test
    fun a_second_start_while_a_send_is_running_is_refused() {
        val guard = Ics213SendGuard()
        assertTrue(guard.tryBegin())
        assertFalse("the second tap must be ignored while a send runs", guard.tryBegin())
        guard.end()
        assertTrue(guard.tryBegin())
    }
}
