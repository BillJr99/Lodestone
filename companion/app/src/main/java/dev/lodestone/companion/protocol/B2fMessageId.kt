// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * Winlink B2F message IDs. A MID is [LENGTH] characters drawn from [ALPHABET]; [generate] makes a fresh one,
 * and [validate] accepts only the exact form, so a stored or received ID is checked before it is used again.
 */
object B2fMessageId {
    const val LENGTH = 12
    const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    private val random = java.security.SecureRandom()

    /** A fresh message ID: [LENGTH] characters drawn uniformly from [ALPHABET]. */
    fun generate(): String = buildString {
        repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }

    /** True when [mid] is exactly [LENGTH] characters, each from [ALPHABET]. */
    fun validate(mid: String): Boolean = mid.length == LENGTH && mid.all { it in ALPHABET }
}
