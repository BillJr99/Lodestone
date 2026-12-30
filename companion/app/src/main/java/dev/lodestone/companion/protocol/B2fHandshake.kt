// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * Winlink B2F handshake: the bracketed SID line, the `>` prompt, and the greeting text that follows.
 * A SID is `[PROGRAM-VERSION-FLAGS]`; only flags carrying `B2F` open a B2F session.
 */
object B2fHandshake {
    private const val VERSION = "1.0"
    private const val B2F = "B2F"
    private const val BID = "\$"
    private val programName = Regex("[A-Za-z0-9]+")
    private val capabilities = Regex("[A-Za-z0-9]+")
    private val prompt = Regex(";[ ]+[A-Za-z0-9/-]+[ ]+DE[ ]+[A-Za-z0-9/-]+>")
    private val sidLine = Regex("""\[([A-Za-z0-9]+)-([A-Za-z0-9.]+)-([A-Za-z0-9]+[${BID}]?)\]""")

    data class Sid(val program: String, val version: String, val flags: String)

    sealed interface Result {
        data class Parsed(val sid: Sid) : Result
        data class Error(val reason: String) : Result
    }

    /** Parses a CR-terminated SID line, or returns the reason it cannot open a B2F session. */
    fun parseSid(line: String): Result {
        val match = sidLine.matchEntire(line.removeSuffix("\r"))
            ?: return Result.Error("Malformed SID line")
        val (program, version, flags) = match.destructured
        if (B2F !in flags) return Result.Error("SID flags lack B2F")
        return Result.Parsed(Sid(program, version, flags))
    }

    /** Formats the companion SID. The trailing `$` (BID support) is mandatory and kept last. */
    fun buildSid(program: String, flags: String): String {
        require(programName.matches(program)) { "Invalid program name" }
        val codes = flags.removeSuffix(BID)
        require(capabilities.matches(codes)) { "Invalid SID flags" }
        val upper = codes.uppercase()
        require(B2F in upper) { "SID flags lack B2F" }
        return "[$program-$VERSION-$upper$BID]"
    }

    /** Accept a bare prompt or an addressed station prompt on one complete line. */
    fun isPrompt(line: String): Boolean {
        val text = line.removeSuffix("\r")
        return text == ">" || prompt.matches(text)
    }

    /** Only display greeting lines before the prompt. Control comments stay private. */
    fun parseGreeting(handshake: String): List<String> =
        handshake.lineSequence().takeWhile { !isPrompt(it) }.filterNot { it.startsWith(";") }
            .toList().dropLastWhile { it.isEmpty() }
}
