package dev.lodestone.companion.data

import kotlinx.coroutines.CancellationException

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
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Result.failure(e)
    }
}
