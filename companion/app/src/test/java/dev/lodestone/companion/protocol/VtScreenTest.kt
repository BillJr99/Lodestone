// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lode-slim-10: the app terminal draws the radio's VT100 page stream.
 * The stream below is the head of the radio's recorded pages golden
 * (`term/golden/pages.txt`, 80x24 plain pass): splash, help, menu.
 * Expected cells match the radio host renderer's Vt model.
 */
class VtScreenTest {
    private fun unescape(s: String): ByteArray {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\') {
                out.add(c.code.toByte())
                i++
            } else {
                when (s[i + 1]) {
                    'x' -> {
                        out.add(s.substring(i + 2, i + 4).toInt(16).toByte())
                        i += 4
                    }
                    'n' -> { out.add('\n'.code.toByte()); i += 2 }
                    'r' -> { out.add('\r'.code.toByte()); i += 2 }
                    't' -> { out.add('\t'.code.toByte()); i += 2 }
                    '\'' -> { out.add('\''.code.toByte()); i += 2 }
                    '"' -> { out.add('"'.code.toByte()); i += 2 }
                    '\\' -> { out.add('\\'.code.toByte()); i += 2 }
                    else -> { out.add(s[i + 1].code.toByte()); i += 2 }
                }
            }
        }
        return out.toByteArray()
    }

    private fun recorded(): ByteArray {
        val lines = javaClass.getResourceAsStream("/vt/pages-head.txt")!!
            .readBytes().decodeToString().lines()
        val out = ArrayList<Byte>()
        for (line in lines) {
            val t = line.trim()
            if (t.startsWith("\"") || t.startsWith(">")) continue
            if (t.isEmpty()) continue
            out.addAll(unescape(t).toList())
        }
        return out.toByteArray()
    }

    @Test
    fun recordedStreamRendersSplashHelpAndMenu() {
        // The recorded stream is a sequence of pages; each page redraws the
        // screen, so earlier pages are gone by the end. Assert each page at
        // its frame boundary, and the final Channels page in full.
        val frames = javaClass.getResourceAsStream("/vt/pages-head.txt")!!
            .readBytes().decodeToString().lines()
            .filter { val t = it.trim(); t.isNotEmpty() && !t.startsWith("\"") && !t.startsWith(">") }
            .map { unescape(it.trim()) }
        val screen = VtScreen(80, 24)
        val seen = mutableListOf<String>()
        for (frame in frames) {
            screen.feed(frame)
            seen += screen.text()
        }
        assertTrue(seen.any { it.contains("LODESTONE") && it.contains("Press Enter") })
        assertTrue(seen.any { it.contains("Lodestone terminal") })
        assertTrue(seen.any { it.contains("Channels") })
        assertTrue(screen.line(0).contains("Lodestone"))
        assertTrue(screen.line(1).contains("Channels"))
    }

    @Test
    fun recordedStreamMatchesHostVtCellsAndReverseAtEveryFrame() {
        // Round 5 M1 + L1: verify exact 80x24 cell text and reverse-video parity against the
        // host Vt model (crates/ferrite-app/src/term/tests.rs) at every frame boundary, including
        // reverse-video spaces extending to col 79 on header, footer, and selected menu rows.
        val frames = javaClass.getResourceAsStream("/vt/pages-head.txt")!!
            .readBytes().decodeToString().lines()
            .filter { val t = it.trim(); t.isNotEmpty() && !t.startsWith("\"") && !t.startsWith(">") }
            .map { unescape(it.trim()) }
        val expectedLines = javaClass.getResourceAsStream("/vt/pages-head.expected.txt")!!
            .readBytes().decodeToString().lines().filter { it.isNotEmpty() }
        val screen = VtScreen(80, 24)
        var cursor = 0
        for ((idx, frame) in frames.withIndex()) {
            screen.feed(frame)
            assertEquals("=== FRAME $idx ===", expectedLines[cursor++])
            for (r in 0 until 24) {
                val expText = expectedLines[cursor++].removePrefix("T:")
                val expRev = expectedLines[cursor++].removePrefix("R:")
                assertEquals("frame $idx row $r text", expText, screen.line(r))
                val gotRev = CharArray(80) { c -> if (screen.reversed(r, c)) 'R' else '.' }.concatToString()
                assertEquals("frame $idx row $r rev", expRev, gotRev)
            }
        }
        assertEquals(expectedLines.size, cursor)
    }

    @Test
    fun reverseVideoCellsAreMarked() {
        val screen = VtScreen(80, 24)
        screen.feed(recorded())
        // The header row and the selected menu row are reverse video.
        val headerRev = (0 until 80).count { screen.reversed(0, it) }
        assertTrue("header row reverse cells: $headerRev", headerRev > 10)
    }

    @Test
    fun splitFeedsMatchWholeFeedCells() {
        // Medium (cheap review): a Link read can split an escape sequence across
        // chunks; the result must equal feeding the whole stream at once.
        val whole = VtScreen(80, 24).apply { feed(recorded()) }
        val split = VtScreen(80, 24)
        val bytes = recorded()
        for (chunk in bytes.asSequence().chunked(7)) split.feed(chunk.toByteArray())
        for (r in 0 until 24) {
            assertEquals("row $r", whole.line(r), split.line(r))
            for (c in 0 until 80) assertEquals("rev[$r][$c]", whole.reversed(r, c), split.reversed(r, c))
        }
        assertEquals(whole.cursorRow, split.cursorRow)
        assertEquals(whole.cursorCol, split.cursorCol)
    }

    @Test
    fun incompleteEscapeAtBufferEndIsKeptForTheNextFeed() {
        val s = VtScreen(80, 24)
        s.feed(unescape("ab\\x1b[2;"))
        s.feed(unescape("5Hhi"))
        assertEquals("hi", s.line(1).trim())
        assertEquals(1, s.cursorRow)
    }

    @Test
    fun multiLineFeedDoesNotStaircase() {
        // Round 2 H1: TerminalScreen joins session lines with "\n"; LF must also
        // return the cursor to column 0, or every later line shifts right.
        val s = VtScreen(80, 24)
        s.feed(listOf("Row 0", "Row 1", "Row 2").joinToString("\n").toByteArray(Charsets.US_ASCII))
        assertEquals("Row 0", s.line(0))
        assertEquals("Row 1", s.line(1))
        assertEquals("Row 2", s.line(2))
    }

    @Test
    fun malformedCsiIsAbortedAndDoesNotSwallowLaterOutput() {
        // Round 2 M1: an unterminated CSI held in pending must not grow forever
        // or swallow later output when a new ESC arrives.
        val s = VtScreen(80, 24)
        s.feed(unescape("ab\\x1b[999999999999999999999999999999999999999"))
        s.feed(unescape("\\x1b[1;1Hok"))
        assertEquals("ok", s.line(0).trim())
    }

    @Test
    fun clearWholeLineIgnoresEarlierCells() {
        // Round 2 L1: ESC[2K clears the whole line even mid-line.
        val s = VtScreen(80, 24)
        s.feed(unescape("\\x1b[1;1Hhello\\x1b[1;3H\\x1b[2Kbye"))
        assertEquals("bye", s.line(0).trim())
    }

    @Test
    fun cursorMovesAndClearWork() {
        val screen = VtScreen(80, 24)
        screen.feed(unescape("\\x1b[2;5Hhi\\x1b[2;1H\\x1b[2Kbye"))
        assertEquals("bye", screen.line(1).trim())
        assertEquals(1, screen.cursorRow)
        assertEquals(3, screen.cursorCol)
    }

    @Test
    fun truncatedTrailingCsiAbortsOnNewlineAndBoundsPending() {
        // M1: a truncated CSI (<= 32 bytes) followed by a newline must abort at the control byte
        // instead of swallowing the newline and first character of the next line.
        val s = VtScreen(80, 24)
        s.feed(unescape("ab\\x1b[1;2"))
        s.feed(unescape("\\nok"))
        assertEquals("ab", s.line(0))
        assertEquals("ok", s.line(1))

        // And a truncated CSI fed in small chunks totaling > 32 non-final bytes is dropped.
        s.feed(unescape("\\x1b[1;2"))
        repeat(4) { s.feed("0123456789".toByteArray(Charsets.US_ASCII)) }
        s.feed(unescape("\\x1b[3;1Hdone"))
        assertEquals("done", s.line(2))
    }

    @Test
    fun clearScreenAndLineParamsRespectVt100() {
        // M2 + L1: ESC[1K clears 0..curCol; ESC[0J clears cursor..end; ESC[1J clears start..cursor.
        val s = VtScreen(80, 24)
        s.feed(unescape("AAAA\\nBBBB\\nCCCC\\x1b[2;3H\\x1b[1K"))
        assertEquals("AAAA", s.line(0))
        assertEquals("   B", s.line(1))
        assertEquals("CCCC", s.line(2))

        val s0 = VtScreen(80, 24)
        s0.feed(unescape("AAAA\\nBBBB\\nCCCC\\x1b[2;3H\\x1b[0J"))
        assertEquals("AAAA", s0.line(0))
        assertEquals("BB", s0.line(1))
        assertEquals("", s0.line(2))

        val s1 = VtScreen(80, 24)
        s1.feed(unescape("AAAA\\nBBBB\\nCCCC\\x1b[2;3H\\x1b[1J"))
        assertEquals("", s1.line(0))
        assertEquals("   B", s1.line(1))
        assertEquals("CCCC", s1.line(2))
    }

    @Test
    fun inclusiveEraseAtRightEdgeDoesNotThrow() {
        // Eighty printable bytes leave curCol == cols; ESC[1J and ESC[1K must not
        // index cells[curRow][cols].
        val s = VtScreen(80, 24)
        s.feed("A".repeat(80).toByteArray(Charsets.US_ASCII))
        s.feed(unescape("\\x1b[1J"))
        s.feed(unescape("\\x1b[1K"))
        assertEquals("", s.line(0))
    }

    @Test
    fun rowSpansTrimsTrailingUnreversedSpacesButKeepsReversedCells() {
        // Round 6 L1: non-reversed trailing spaces must not be padded out to cols,
        // while reverse-video cells (including trailing reversed spaces) are preserved.
        val s = VtScreen(80, 24)
        s.feed(unescape("\\x1b[1;1Hhello\\x1b[2;1H\\x1b[7mhdr  \\x1b[0m\\x1b[3;1H\\x1b[7mhi\\x1b[0m  ok"))
        assertEquals(listOf("hello" to false), s.rowSpans(0))
        assertEquals(listOf("hdr  " to true), s.rowSpans(1))
        assertEquals(listOf("hi" to true, "  ok" to false), s.rowSpans(2))
        assertEquals(emptyList<Pair<String, Boolean>>(), s.rowSpans(3))
    }

    @Test
    fun rowSpansPreservesReversedSpacesAtRightEdgeAfterPlainText() {
        val screen = VtScreen(5, 1)
        screen.feed(unescape("abc\\x1b[7m  \\x1b[0m"))
        assertEquals(listOf("abc" to false, "  " to true), screen.rowSpans(0))
    }
}
