// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

/**
 * A VT100 cell screen for the radio's cable-terminal pages (lode-slim-10):
 * VT100 bytes are fed in, cells and reverse-video come out. Mirrors the radio
 * host renderer's Vt model (crates/ferrite-app/src/term/tests.rs) on cursor
 * addressing (ESC[row;colH), clear screen (ESC[0J / ESC[1J / ESC[2J), clear
 * line (ESC[0K / ESC[1K / ESC[2K), SGR reverse (ESC[7m / ESC[0m),
 * save/restore cursor (ESC7/ESC8), and ignoring the size query (ESC[6n,
 * caller-owned).
 *
 * Intentional divergence from host Vt: bare LF (0x0A) also homes curCol = 0
 * so TerminalScreen's "\n"-joined Link screen-description lines render without
 * staircasing. The host Vt only increments the row on LF; the recorded cable
 * terminal golden (term/golden/pages.txt) uses explicit ESC[row;colH
 * addressing and contains no bare LF.
 *
 * Unknown CSI finals, truncated CSIs, and stray control bytes are dropped
 * rather than fatal, so a newer radio build cannot wedge the app terminal.
 */
class VtScreen(val cols: Int, val rows: Int) {
    private val cells = Array(rows) { CharArray(cols) { ' ' } }
    private val rev = Array(rows) { BooleanArray(cols) }
    private var curRow = 0
    private var curCol = 0
    private var savedRow = 0
    private var savedCol = 0
    private var attrRev = false

    val cursorRow: Int get() = curRow
    val cursorCol: Int get() = curCol

    fun reversed(row: Int, col: Int): Boolean = rev[row][col]

    fun line(row: Int): String = String(cells[row]).trimEnd()

    /**
     * Returns contiguous (text, reversed) runs for [row], stopping after the
     * last non-space or reversed cell so un-reversed trailing spaces are not
     * padded out to [cols].
     */
    fun rowSpans(row: Int): List<Pair<String, Boolean>> {
        var lastCol = -1
        for (cc in cols - 1 downTo 0) {
            if (cells[row][cc] != ' ' || rev[row][cc]) {
                lastCol = cc
                break
            }
        }
        if (lastCol < 0) return emptyList()
        val out = ArrayList<Pair<String, Boolean>>()
        var start = 0
        var inRev = rev[row][0]
        for (cc in 1..lastCol + 1) {
            val r = cc <= lastCol && rev[row][cc]
            if (r != inRev || cc == lastCol + 1) {
                out.add(String(cells[row], start, cc - start) to inRev)
                start = cc
                inRev = r
            }
        }
        return out
    }

    fun text(): String = (0 until rows).joinToString("\n") { line(it) }

    /** Incomplete escape bytes held from the previous feed (a read split it). */
    private var pending = ByteArray(0)

    fun feed(bytes: ByteArray) {
        val all = if (pending.isEmpty()) bytes else pending + bytes
        pending = ByteArray(0)
        var i = 0
        while (i < all.size) {
            val buf = all
            val c = buf[i].toInt() and 0xFF
            if (c == 0x1B) {
                if (i + 1 >= buf.size) { pending = buf.copyOfRange(i, buf.size); break }
                when (buf[i + 1].toInt().toChar()) {
                    '7' -> {
                        savedRow = curRow
                        savedCol = curCol
                        i += 2
                    }
                    '8' -> {
                        curRow = savedRow
                        curCol = savedCol
                        i += 2
                    }
                    '[' -> {
                        var end = i + 2
                        while (end < buf.size && (buf[end].toInt() and 0xFF) in 0x20..0x3F) end++
                        // Malformed/long CSI (> 32 bytes): drop the whole malformed sequence.
                        if (end - i > 32) {
                            if (end >= buf.size) { pending = ByteArray(0); break }
                            val b = buf[end].toInt() and 0xFF
                            i = if (b in 0x40..0x7E) end + 1 else end
                            continue
                        }
                        if (end >= buf.size) { pending = buf.copyOfRange(i, buf.size); break }
                        val finalByte = buf[end].toInt() and 0xFF
                        // Control byte (including ESC, CR, LF) aborts a truncated CSI so later output renders.
                        if (finalByte !in 0x40..0x7E) { i = end; continue }
                        val params = String(buf, i + 2, end - (i + 2), Charsets.US_ASCII)
                        val nums = params.split(';').map { it.toIntOrNull() ?: 0 }
                        when (finalByte.toChar()) {
                            'H' -> {
                                val r = (nums.getOrElse(0) { 1 }).coerceAtLeast(1)
                                val col = (nums.getOrElse(1) { 1 }).coerceAtLeast(1)
                                curRow = (r - 1).coerceAtMost(rows - 1)
                                curCol = (col - 1).coerceAtMost(cols - 1)
                            }
                            'J' -> {
                                when (nums.firstOrNull() ?: 0) {
                                    0 -> {
                                        for (cc in curCol until cols) { cells[curRow][cc] = ' '; rev[curRow][cc] = false }
                                        for (r in curRow + 1 until rows) { cells[r].fill(' '); rev[r].fill(false) }
                                    }
                                    1 -> {
                                        for (r in 0 until curRow) { cells[r].fill(' '); rev[r].fill(false) }
                                        for (cc in 0..curCol.coerceAtMost(cols - 1)) { cells[curRow][cc] = ' '; rev[curRow][cc] = false }
                                    }
                                    else -> {
                                        for (r in 0 until rows) { cells[r].fill(' '); rev[r].fill(false) }
                                    }
                                }
                            }
                            'K' -> {
                                val range = when (nums.firstOrNull() ?: 0) {
                                    1 -> 0..curCol.coerceAtMost(cols - 1)
                                    2 -> 0 until cols
                                    else -> curCol until cols
                                }
                                for (cc in range) {
                                    cells[curRow][cc] = ' '
                                    rev[curRow][cc] = false
                                }
                            }
                            'm' -> {
                                for (p in nums) {
                                    when (p) {
                                        0 -> attrRev = false
                                        7 -> attrRev = true
                                    }
                                }
                            }
                            else -> Unit // includes ESC[6n size query: caller-owned
                        }
                        i = end + 1
                    }
                    else -> i += 2
                }
                continue
            }
            when (c) {
                13 -> curCol = 0
                10 -> { curRow = (curRow + 1).coerceAtMost(rows - 1); curCol = 0 }
                else -> {
                    if (c in 32..126 && curCol < cols) {
                        cells[curRow][curCol] = c.toChar()
                        rev[curRow][curCol] = attrRev
                        curCol++
                    }
                }
            }
            i++
        }
    }
}
