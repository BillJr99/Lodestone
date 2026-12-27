// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.mirror

import org.junit.Assert.*
import org.junit.Test

class MirrorPageTest {
    @Test fun wrapsAtFortyColumns() {
        val page = MirrorPages.layout(listOf("x".repeat(85)), false, 0).single()
        assertEquals(listOf(40, 40, 5), page.take(3).map { it.length })
        assertTrue(page.all { it.length <= MirrorPages.COLUMNS })
        assertEquals(MirrorPages.ROWS, page.size)
    }

    @Test fun pagesNeverClip() {
        val lines = (1..100).map { i -> "$i:" + "abcdefghij".repeat(5) }
        val pages = MirrorPages.layout(lines, false, 3)
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.size == MirrorPages.ROWS && it.all { r -> r.length <= MirrorPages.COLUMNS } })
        val body = pages.flatMap { it.take(MirrorPages.BODY_ROWS) }.joinToString("").replace(" ", "")
        assertEquals(lines.joinToString("").replace(" ", ""), body)
    }

    @Test fun footerCountsPages() {
        val pages = MirrorPages.layout((1..50).map { "line $it" }, false, 7)
        assertEquals(3, pages.size)
        assertEquals(listOf("page 1 of 3, age 7s", "page 2 of 3, age 7s", "page 3 of 3, age 7s"), pages.map { it.last() })
        assertEquals("page 1 of 1, age 0s, partial", MirrorPages.layout(listOf("a"), true, 0).single().last())
        assertTrue(MirrorPages.layout(emptyList(), false, 0).isEmpty())
    }
}
