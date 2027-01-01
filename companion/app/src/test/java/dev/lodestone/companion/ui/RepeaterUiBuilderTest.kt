// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import dev.lodestone.companion.data.SubsetResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The subset banner's text: both "never chosen" notes appear when both counts are above zero. */
class RepeaterUiBuilderTest {
    private fun summary(withoutPosition: Int, rxOnly: Int) = subsetSummary(
        SubsetResult(chosen = emptyList(), inRadius = 0, withoutPosition = withoutPosition, rxOnly = rxOnly, bytes = 0, budget = 0, limit = "none"),
    )

    @Test fun bothNotesAppearWhenBothCountsAreAboveZero() {
        val s = summary(withoutPosition = 2, rxOnly = 3)
        assertTrue(s, s.contains("no position (2) are never chosen"))
        assertTrue(s, s.contains("Receive-only repeaters (3) are never chosen"))
    }

    @Test fun eachNoteAlone() {
        val noPos = summary(withoutPosition = 2, rxOnly = 0)
        assertTrue(noPos, noPos.contains("no position (2)"))
        assertFalse(noPos, noPos.contains("Receive-only"))
        val rx = summary(withoutPosition = 0, rxOnly = 3)
        assertTrue(rx, rx.contains("Receive-only repeaters (3)"))
        assertFalse(rx, rx.contains("no position"))
    }
}
