// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

/** Monotonic milliseconds: the clock a [Snapshot]'s age is read on (it ignores wall-clock changes). */
fun monotonicMs(): Long = System.nanoTime() / 1_000_000

/**
 * What the radio's screen text said at one moment. [session] is [RadioSession.session] and [routeEpoch] the Live View
 * visit it was read for; a snapshot from another session or visit is never published. [partial] means the radio had
 * more text than the continuation cap read.
 */
data class Snapshot(
    val lines: List<String>,
    val partial: Boolean,
    val session: Long,
    val routeEpoch: Long,
    val seq: Long,
    val observedAt: Long,
) {
    fun ageMs(now: Long) = (now - observedAt).coerceAtLeast(0)
    fun expired(now: Long) = ageMs(now) > EXPIRY_MS

    companion object { const val EXPIRY_MS = 3_000L }
}

/** The keypad actions the radio's `KEY` takes (ferrite-core `link::key`). */
enum class Press(val wire: Int) { Up(0), Down(1), Short(2), Long(3) }

/** One hold-to-talk press. The gesture makes it synchronously and [release] marks it for ever, so a quick tap
 * cannot send `KEY` PTT `ON` after the finger is gone. */
class PttPress {
    @Volatile var released = false
    fun release() { released = true }
}

/** What the hold-to-talk button shows: whether a press is sending, and why it cannot start. */
data class PttUi(val active: Boolean = false, val disabledReason: String? = null)

/** What a [RadioSession.key] call came to. Nothing here says the key did what the user meant: the next refresh shows that. */
sealed class KeyResult(val message: String?) {
    object Ok : KeyResult(null)
    object Refused : KeyResult("Remote keys is off on the radio.")
    object Busy : KeyResult("Busy")
    object BadArg : KeyResult("The radio rejected that key.")
    class Invalid(reason: String) : KeyResult(reason)
    /** Nothing was sent: the mirror, the route or the link was not valid at the write. */
    class NotSent(reason: String) : KeyResult(reason)
    /** The request may or may not have reached the radio (no answer in time). It is never sent again. */
    object Unknown : KeyResult("No answer. Not sent again.")
}
