// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Duplicate removal, the message number and the quick replies. Pure Kotlin: no Android, no network. */
class AprsMessagesTest {
    private fun message(agoSeconds: Long, text: String, peer: String = "W3ABC-9", inbound: Boolean = true) =
        AprsMessage(inbound, MessageState.Unread, 0, agoSeconds, peer, text)

    private fun entry(
        agoSeconds: Long,
        text: String,
        number: String = "",
        peer: String = "W3ABC-9",
        inbound: Boolean = true,
    ) = AprsListMessage(message(agoSeconds, text, peer, inbound), number)

    // -- duplicate removal --

    @Test
    fun a_repeat_inside_the_window_is_dropped() {
        // newest first, as the radio reports them: the same message 20 s apart
        val messages = listOf(entry(80, "Running late"), entry(100, "Running late"))
        assertEquals(listOf(entry(80, "Running late")), AprsMessages.dedup(messages))
    }

    @Test
    fun the_same_message_after_the_window_is_kept() {
        val messages = listOf(entry(60, "Running late"), entry(100, "Running late"))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun a_repeat_exactly_at_the_window_is_kept() {
        val messages = listOf(entry(70, "Running late"), entry(100, "Running late"))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun different_message_numbers_are_kept() {
        val messages = listOf(entry(80, "Running late", "AB12"), entry(100, "Running late", "CD34"))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun the_same_number_with_the_same_text_inside_the_window_is_dropped() {
        val messages = listOf(entry(80, "Running late", "AB12"), entry(100, "Running late", "AB12"))
        assertEquals(listOf(entry(80, "Running late", "AB12")), AprsMessages.dedup(messages))
    }

    @Test
    fun the_same_number_with_other_text_is_kept() {
        val messages = listOf(entry(80, "Running late", "AB12"), entry(100, "Something else", "AB12"))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun another_peers_same_text_is_kept() {
        val messages = listOf(entry(80, "Running late"), entry(100, "Running late", peer = "K3DEF"))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun an_inbound_copy_is_not_dropped_against_an_outgoing_one() {
        val messages = listOf(entry(80, "Yes", inbound = true), entry(100, "Yes", inbound = false))
        assertEquals(messages, AprsMessages.dedup(messages))
    }

    @Test
    fun an_empty_list_stays_empty() {
        assertEquals(emptyList<AprsListMessage>(), AprsMessages.dedup(emptyList()))
    }

    // -- the message number --

    @Test
    fun a_list_message_reads_its_number_from_the_text_when_not_given() {
        assertEquals("AB12", AprsListMessage(message(80, "Running late{AB12}")).number)
        assertEquals("", AprsListMessage(message(80, "Running late")).number)
    }

    @Test
    fun number_reads_a_wire_message_number() {
        assertEquals("AB12", aprsMessageNumber("hi{AB12"))
        assertEquals("AA", aprsMessageNumber("hi{AA}BB"))
        assertEquals("AB12", aprsMessageNumber("hi{AB12}"))
        assertEquals("AB12", aprsMessageNumber("Running late{AB12}"))
        assertEquals("7", aprsMessageNumber("Meet at 7{7}"))
    }

    @Test
    fun number_rejects_empty_over_long_non_alnum_and_mid_string_tags() {
        assertNull(aprsMessageNumber("no number"))
        assertNull(aprsMessageNumber("hi{"))
        assertNull(aprsMessageNumber("hi{ABCDEFG"))
        assertNull(aprsMessageNumber("hi{AB 12}"))
        assertNull(aprsMessageNumber("not at the end{AB12} x"))
    }

    // -- quick replies --

    @Test
    fun quick_replies_are_stable_in_order_and_fit_one_message() {
        val replies = AprsMessages.quickReplies()
        assertEquals(replies, AprsMessages.quickReplies())
        assertEquals(
            listOf(
                "73", "QSL, thanks", "On my way", "Call me", "Where are you?", "QRT for now",
                "Yes", "No", "Are you on the repeater?",
            ),
            replies,
        )
        for (reply in replies) assertTrue("too long: $reply", reply.length <= 67)
    }

    @Test
    fun quick_replies_are_not_mutable_through_a_cast() {
        val replies = AprsMessages.quickReplies()
        @Suppress("UNCHECKED_CAST")
        val mutable = replies as MutableList<String>
        mutable[0] = "changed"
        assertEquals("73", AprsMessages.quickReplies()[0])
    }
}
