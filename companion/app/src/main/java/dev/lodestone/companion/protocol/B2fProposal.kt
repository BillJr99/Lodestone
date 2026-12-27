// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** Wire codec for Winlink B2F message proposals, their block checksum, and proposal answers. */
object B2fProposal {
    private const val MAX_PROPOSALS = 5
    private const val HEX = "0123456789ABCDEF"
    private val midPattern = Regex("[A-Z0-9]{1,12}")
    private val proposalLine = Regex("FC EM ([A-Z0-9]{1,12}) ([0-9]+) ([0-9]+) 0")
    private val checksumLine = Regex("F> ([0-9A-F]{2})")

    data class Proposal(val mid: String, val uncompressed: Int, val compressed: Int)

    sealed interface Result {
        data class Block(val proposals: List<Proposal>, val checksumOk: Boolean) : Result
        data class Error(val reason: String) : Result
    }

    /** Formats one to five proposals. Every line, including the checksum, ends in CR. */
    fun formatBlock(proposals: List<Proposal>): String {
        require(proposals.size in 1..MAX_PROPOSALS) { "Expected one to five proposals" }
        val body = buildString {
            for ((mid, uncompressed, compressed) in proposals) {
                require(midPattern.matches(mid)) { "Invalid message ID" }
                require(uncompressed >= 0 && compressed >= 0) { "Invalid proposal size" }
                append("FC EM $mid $uncompressed $compressed 0\r")
            }
        }
        val check = checksum(body)
        return body + "F> ${HEX[check shr 4]}${HEX[check and 0x0F]}\r"
    }

    /** Returns proposals only after checking the CR framing, syntax and checksum. */
    fun parseBlock(text: String): Result {
        if (!text.endsWith('\r')) return Result.Error("Expected a CR-terminated proposal block")
        val lines = text.dropLast(1).split('\r', limit = MAX_PROPOSALS + 2)
        if (lines.size !in 2..MAX_PROPOSALS + 1) return Result.Error("Expected one to five proposals")
        val check = checksumLine.matchEntire(lines.last())?.groupValues?.get(1)?.toInt(16)
            ?: return Result.Error("Malformed proposal checksum line")
        val proposals = ArrayList<Proposal>(lines.size - 1)
        for (line in lines.dropLast(1)) {
            val match = proposalLine.matchEntire(line) ?: return Result.Error("Malformed FC proposal")
            val (mid, uncompressed, compressed) = match.destructured
            proposals.add(Proposal(
                mid,
                uncompressed.toIntOrNull() ?: return Result.Error("Invalid uncompressed size"),
                compressed.toIntOrNull() ?: return Result.Error("Invalid compressed size"),
            ))
        }
        val body = text.dropLast(lines.last().length + 1)
        if (checksum(body) != check) return Result.Error("Proposal checksum mismatch")
        return Result.Block(proposals, checksumOk = true)
    }

    /** Formats a CR-terminated FS line. The answers are accept (+), reject (-), and already have (=). */
    fun formatAnswer(chars: String): String {
        require(validAnswers(chars)) { "Expected one to five B2F answer characters" }
        return "FS $chars\r"
    }

    /** Parses a complete FS line, optionally including its CR, or returns null. */
    fun parseAnswer(text: String, count: Int): String? {
        if (!text.startsWith("FS ")) return null
        val chars = text.removeSuffix("\r").drop(3)
        return chars.takeIf { it.length == count && validAnswers(it) }
    }

    private fun validAnswers(chars: String): Boolean =
        chars.length in 1..MAX_PROPOSALS && chars.all { it in "+-=" }

    // Validated FC lines are ASCII, so character values equal the original wire bytes.
    private fun checksum(body: String): Int = -body.sumOf { it.code } and 0xFF
}
