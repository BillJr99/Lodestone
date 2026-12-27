// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

/**
 * lode-slim-20 part A: Morse practice logic for the phone, mirroring the
 * radio's ferrite-core cw thresholds.
 *
 * Timing (PARIS standard, as in cw.rs): at `wpm`, one dot is
 * 1200/wpm ms. The decoder classifies a mark as a dot below 2 dots
 * (scaled duration < 2400) and a dash at or above it; a character ends
 * after 2 dots of silence (scaled >= 2400) and a word gap after 5 dots
 * (scaled >= 6000), where scaled = elapsed_ms * wpm. Valid mark durations
 * start at 600 and end just below 4800. Other values invalidate the letter.
 */
object CwPractice {
    /** One key event: at `atMs` on a monotonic practice clock, key down or up. */
    data class Event(val atMs: Long, val down: Boolean)

    private val LETTERS = arrayOf(
        ".-", "-...", "-.-.", "-..", ".", "..-.", "--.", "....", "..", ".---",
        "-.-", ".-..", "--", "-.", "---", ".--.", "--.-", ".-.", "...", "-",
        "..-", "...-", ".--", "-..-", "-.--", "--..",
    )
    private val DIGITS = arrayOf(
        "-----", ".----", "..---", "...--", "....-", ".....", "-....", "--...", "---..", "----.",
    )

    internal fun patternOf(c: Char): String? = when (c.uppercaseChar()) {
        in 'A'..'Z' -> LETTERS[c.uppercaseChar() - 'A']
        in '0'..'9' -> DIGITS[c - '0']
        '/' -> "-..-."
        else -> null
    }

    fun dotMs(wpm: Int): Long = (1200 / wpm.coerceIn(5, 60)).toLong()

    /**
     * Encode text into timed key events. Unsupported characters are
     * skipped. Gaps: 1 dot between elements, 3 between letters,
     * 7 between words.
     */
    fun events(text: String, wpm: Int): List<Event> {
        val dot = dotMs(wpm)
        val out = ArrayList<Event>()
        var t = 0L
        for (word in text.uppercase().split(' ')) {
            var firstLetter = true
            for (ch in word) {
                val pat = patternOf(ch) ?: continue
                if (out.isNotEmpty()) t += if (firstLetter) 7 * dot else 3 * dot
                firstLetter = false
                for (el in pat) {
                    out.add(Event(t, true))
                    t += if (el == '-') 3 * dot else dot
                    out.add(Event(t, false))
                    t += dot
                }
                t -= dot // letter gap replaces the last element gap
            }
        }
        return out
    }
}

/** Incremental decoder mirroring ferrite-core cw::Decoder. */
class CwDecoder(wpm: Int, initialReleasedAt: Long? = null) {
    private val wpm = wpm.coerceIn(5, 60)
    private var pressedAt: Long? = null
    private var releasedAt: Long? = initialReleasedAt
    private var marks = StringBuilder()
    private var invalid = false

    val lastReleasedAt: Long? get() = releasedAt

    private fun scaled(elapsedMs: Long): Long = elapsedMs * wpm

    val letterGapMs = (2400L + this.wpm - 1) / this.wpm

    /** A press can finish a letter and start a new word at the same time. */
    fun edge(nowMs: Long, down: Boolean): String? {
        if (down) {
            if (pressedAt != null) return null
            val ch = tick(nowMs)?.toString()
            val wordGap = releasedAt?.let { scaled(nowMs - it) >= 6000 } == true
            releasedAt = null
            pressedAt = nowMs
            return if (wordGap) ch.orEmpty() + " " else ch
        }
        pressedAt?.let { start ->
            val d = scaled(nowMs - start)
            if (d !in 600 until 4800 || marks.length >= 5) {
                invalid = true
            } else {
                marks.append(if (d < 2400) '.' else '-')
            }
            releasedAt = nowMs
            pressedAt = null
        }
        return null
    }

    /** Finish a character after enough silence. */
    fun tick(nowMs: Long): Char? {
        val last = releasedAt ?: return null
        if (nowMs - last < letterGapMs) return null
        return flush()
    }

    /** Finish any open marks immediately (e.g. before changing speed), keeping [lastReleasedAt]. */
    fun flush(): Char? {
        if (marks.isEmpty() && !invalid) return null
        val symbol = if (invalid) '?' else decode(marks.toString())
        marks = StringBuilder()
        invalid = false
        // Keep the release time until the next press can measure the word gap.
        return symbol
    }

    private fun decode(pat: String): Char {
        for (i in 0..25) if (CwPractice.patternOf(('A' + i)) == pat) return 'A' + i
        for (d in 0..9) if (CwPractice.patternOf('0' + d) == pat) return '0' + d
        if (pat == "-..-.") return '/'
        return '?'
    }
}
