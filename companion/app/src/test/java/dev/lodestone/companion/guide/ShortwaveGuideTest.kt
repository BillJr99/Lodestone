// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * The shortwave guide's pure logic: the half-open UTC window (midnight wrap), the frequency tolerance,
 * and the CSV reader's caps. No Android, no radio.
 */
class ShortwaveGuideTest {
    private fun csv(header: String = "freq_khz,start_utc_hhmm,end_utc_hhmm,station", body: String = "") =
        listOf(header, body).filter { it.isNotEmpty() }.joinToString("\n")

    @Test fun a_window_that_ends_before_it_starts_wraps_midnight() {
        // 22:00 to 02:00: 23:00 and 01:00 are in, 12:00 and 21:59 are out.
        assertTrue(ShortwaveGuide.contains(22 * 60, 2 * 60, 23 * 60))
        assertTrue(ShortwaveGuide.contains(22 * 60, 2 * 60, 1 * 60))
        assertFalse(ShortwaveGuide.contains(22 * 60, 2 * 60, 12 * 60))
        assertFalse(ShortwaveGuide.contains(22 * 60, 2 * 60, 21 * 60 + 59))
        // A whole-day row (00:00 to 00:00) is always in.
        assertTrue(ShortwaveGuide.contains(0, 0, 0))
        assertTrue(ShortwaveGuide.contains(0, 0, 23 * 60 + 59))
    }

    @Test fun a_window_is_half_open_so_a_station_changes_on_the_boundary() {
        val rows = listOf(
            GuideRow(10_000, 0, 6 * 60, "Day"),
            GuideRow(10_000, 6 * 60, 12 * 60, "Night"),
        )
        assertEquals("Day", ShortwaveGuide.match(rows, 10_000, 5 * 60 + 59)?.station)
        assertEquals("Night", ShortwaveGuide.match(rows, 10_000, 6 * 60)?.station)
        assertEquals("Night", ShortwaveGuide.match(rows, 10_000, 11 * 60 + 59)?.station)
        assertNull(ShortwaveGuide.match(rows, 10_000, 12 * 60))
    }

    @Test fun the_match_is_limited_to_the_stated_frequency_tolerance() {
        val rows = listOf(GuideRow(10_000, 0, 0, "WWV"))
        assertNotNull(ShortwaveGuide.match(rows, 10_000, 12 * 60))
        assertNotNull(ShortwaveGuide.match(rows, 10_000 + ShortwaveGuide.TOLERANCE_KHZ, 12 * 60))
        assertNotNull(ShortwaveGuide.match(rows, 10_000 - ShortwaveGuide.TOLERANCE_KHZ, 12 * 60))
        assertNull(ShortwaveGuide.match(rows, 10_000 + ShortwaveGuide.TOLERANCE_KHZ + 1, 12 * 60))
        assertNull(ShortwaveGuide.match(rows, 10_000 - ShortwaveGuide.TOLERANCE_KHZ - 1, 12 * 60))
    }

    @Test fun a_row_outside_its_window_never_matches() {
        val rows = listOf(GuideRow(10_000, 6 * 60, 12 * 60, "Day"))
        assertNull(ShortwaveGuide.match(rows, 10_000, 5 * 60))
        assertNull(ShortwaveGuide.match(rows, 10_000, 12 * 60))
    }

    @Test fun bad_rows_are_counted_and_skipped_not_fatal() {
        val text = csv(
            body = """
                10000,0000,2359,Good
                not-a-frequency,0000,2359,Bad
                20000,2500,2359,Bad time
                30000,0000,2359,
                40000,0000,2359,Also good
            """.trimIndent(),
        )
        val r = ShortwaveGuide.parse(text)
        assertEquals(listOf("Good", "Also good"), r.rows.map { it.station })
        assertEquals(3, r.badRows)
        assertTrue(r.problems.any { it.startsWith("Line 3") })
        assertTrue(r.problems.any { it.startsWith("Line 4") })
        assertTrue(r.problems.any { it.startsWith("Line 5") })
    }

    @Test fun an_oversized_file_is_refused_whole() {
        val big = "x".repeat(ShortwaveGuide.MAX_BYTES + 1)
        val r = ShortwaveGuide.parse(csv(body = big))
        assertTrue(r.rows.isEmpty())
        assertTrue(r.problems.any { it.contains("larger than") })
    }

    @Test fun a_file_with_more_rows_than_the_cap_is_truncated() {
        val rows = (1..(ShortwaveGuide.MAX_ROWS + 10)).joinToString("\n") { "${1000 + it},0000,2359,S$it" }
        val r = ShortwaveGuide.parse(csv(body = rows))
        assertEquals(ShortwaveGuide.MAX_ROWS, r.rows.size)
        assertTrue(r.truncated)
    }

    @Test fun a_file_at_the_cap_with_only_junk_after_it_is_not_truncated() {
        val rows = (1..ShortwaveGuide.MAX_ROWS).joinToString("\n") { "${1000 + it},0000,2359,S$it" }
        val text = csv(body = rows) + "\n\nnot-a-frequency,0000,2359,Bad\n"
        val r = ShortwaveGuide.parse(text)
        assertEquals(ShortwaveGuide.MAX_ROWS, r.rows.size)
        assertFalse(r.truncated)
        assertEquals(1, r.badRows)
    }

    @Test fun a_hostile_frequency_near_long_max_never_matches_and_does_not_overflow() {
        val rows = listOf(GuideRow(Long.MAX_VALUE, 0, 0, "Hostile"))
        assertNull(ShortwaveGuide.match(rows, -1, 12 * 60))
    }

    @Test fun a_missing_or_wrong_header_is_refused() {
        assertTrue(ShortwaveGuide.parse("a,b,c,d\n1,2,3,4\n").rows.isEmpty())
        assertTrue(ShortwaveGuide.parse("").rows.isEmpty())
    }

    @Test fun a_utf8_byte_order_mark_is_ignored_and_reported() {
        val text = "\uFEFF" + csv(body = "10000,0000,2359,BOM")
        val r = ShortwaveGuide.parse(text)
        assertEquals(listOf("BOM"), r.rows.map { it.station })
        assertTrue(r.problems.any { it.contains("byte-order mark") })
    }

    @Test fun a_nan_frequency_is_counted_as_a_bad_row_not_fatal() {
        val r = ShortwaveGuide.parse(csv(body = "nan,0000,2359,Bad\n10000,0000,2359,Good\n"))
        assertEquals(listOf("Good"), r.rows.map { it.station })
        assertEquals(1, r.badRows)
    }

    @Test fun read_capped_stops_at_the_limit_and_keeps_the_extra_byte() {
        val bytes = ByteArray(ShortwaveGuide.MAX_BYTES + 10) { 'a'.code.toByte() }
        val text = ShortwaveGuide.readCapped(ByteArrayInputStream(bytes), ShortwaveGuide.MAX_BYTES + 1)
        assertEquals(ShortwaveGuide.MAX_BYTES + 1, text.toByteArray(Charsets.UTF_8).size)
        // A file over the cap reaches parse(), which refuses it whole.
        assertTrue(ShortwaveGuide.parse(text).rows.isEmpty())
    }

    @Test fun the_builtin_table_is_only_wwv_and_wwvh_and_matches_a_counter_frequency() {
        assertEquals(listOf("WWV", "WWVH"), ShortwaveGuide.BUILTIN.map { it.station }.distinct())
        // 10 MHz in 10 Hz units is 1,000,000; the guide works in kHz.
        val rows = ShortwaveGuide.BUILTIN
        assertEquals("WWV", ShortwaveGuide.match(rows, 10_000, 12 * 60)?.station)
        // 15 MHz carries both WWV and WWVH; minByOrNull keeps the first of equal keys (WWV).
        assertEquals("WWV", ShortwaveGuide.match(rows, 15_000, 12 * 60)?.station)
        assertNotNull(ShortwaveGuide.match(rows, 25_000, 12 * 60))
    }
}
