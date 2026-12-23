package dev.lodestone.companion.data

import kotlinx.coroutines.CancellationException

/**
 * Runs [block], letting a cancellation through and swallowing every other failure.
 *
 * `runCatching` catches `Throwable`, so a cancellation raised inside a suspending block is
 * swallowed too and the caller goes on as if the block had finished. That is wrong twice
 * over: the caller is not really finished, and it publishes state as though it were. This
 * is the shape every best-effort suspend call should use instead.
 */
internal suspend fun allowThrough(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The call is optional; the connection state and the next call show the failure.
    }
}
