// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

internal const val DIGITS = "0123456789"
internal const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
internal const val ALPHANUMERIC = DIGITS + LETTERS
internal const val CALL_CHARACTERS = " " + ALPHANUMERIC + "/"
internal const val FREE_TEXT_CHARACTERS = " " + ALPHANUMERIC + "+-./?"

/** Fixed-size callsign cache using the reference probe order and age limit. */
internal class CallsignTable {
    private data class Call(val text: String, val hash: Int, var age: Int = 0)
    private val calls = arrayOfNulls<Call>(256)

    fun remember(text: String) {
        if (text.length !in 3..11) return
        var encoded = 0L
        for (position in 0 until 11) {
            val digit = CALL_CHARACTERS.indexOf(text.getOrElse(position) { ' ' })
            if (digit < 0) return
            encoded = 38 * encoded + digit
        }
        val hash = ((47_055_833_459L * encoded) ushr 42).toInt()
        val start = ((hash ushr 12) * 23) % calls.size
        var oldest = start
        for (step in calls.indices) {
            val index = (start + step) % calls.size
            val call = calls[index]
            if (call == null || (call.text == text && call.hash == hash)) {
                calls[index] = Call(text, hash)
                return
            }
            if (call.age > checkNotNull(calls[oldest]).age) oldest = index
        }
        // A full table still needs a bounded update.
        calls[oldest] = Call(text, hash)
    }

    fun lookup(hash: Int, hashBits: Int): String {
        val start = ((hash ushr (hashBits - 10)) * 23) % calls.size
        for (step in calls.indices) {
            val call = calls[(start + step) % calls.size] ?: break
            if (call.hash ushr (22 - hashBits) == hash) return "<${call.text}>"
        }
        return "<...>"
    }

    fun age() {
        for (index in calls.indices) {
            val call = calls[index] ?: continue
            // The reference keeps an entry while its age is at most 10 and drops it on the next slot.
            if (call.age > 10) calls[index] = null else call.age++
        }
    }
}
