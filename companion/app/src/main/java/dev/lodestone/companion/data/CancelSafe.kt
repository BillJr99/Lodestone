// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Runs [block], letting a cancellation through and returning every other failure.
 *
 * `runCatching` catches `Throwable`, so a cancellation raised inside a suspending block is
 * swallowed too and the caller goes on as if the block had finished. That is wrong twice
 * over: the caller is not really finished, and it publishes state as though it were. A
 * failure that is not a cancellation is still the original failure, so the caller can show
 * its message.
 */
internal suspend fun <T> allowThrough(block: suspend () -> T): Result<T> {
    try {
        return Result.success(block())
    } catch (e: TimeoutCancellationException) {
        // `withTimeout` ends with a TimeoutCancellationException, which is a
        // CancellationException: without this arm the wait is rethrown as a cancellation and
        // the caller never reaches its failure state. A timeout is the block's own answer,
        // not the caller leaving, unless the caller really did leave.
        coroutineContext.ensureActive()
        return Result.failure(e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Result.failure(e)
    }
}
