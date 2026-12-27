// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `lode-cancel-swallow`: a best-effort suspend call must let a cancellation through. `runCatching`
 * catches `Throwable`, so the cancellation is swallowed and the caller carries on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CancelSafeTest {
    @Test
    fun aCancellationInsideAllowThroughIsNotSwallowed() = runTest {
        val started = CompletableDeferred<Unit>()
        val job = launch {
            allowThrough {
                started.complete(Unit)
                delay(60_000)
                fail("a cancelled block must not reach past its suspension point")
            }
        }
        // Cancel while the block is suspended. Advancing to idle first would finish the delay
        // and hit the fail() above, which is not a cancellation.
        started.await()
        job.cancelAndJoin()
        assertTrue("a cancelled best-effort block must not carry on", job.isCancelled)
    }

    @Test
    fun anOrdinaryFailureInsideAllowThroughIsSwallowed() = runTest {
        var reached = false
        allowThrough {
            delay(10)
            reached = true
        }
        assertTrue("the block ran", reached)
    }

    @Test
    fun anOrdinaryFailureKeepsItsMessage() = runTest {
        val failure = allowThrough { throw IllegalStateException("boom") }
        // Result is a value class: a cast to Result does not see a failure at runtime.
        assertEquals("boom", failure.exceptionOrNull()?.message)
    }

    @Test
    fun runCatchingWouldSwallowTheSameCancellation() = runTest {
        // The behaviour this helper replaces: runCatching keeps going after a cancel.
        var wentOn = false
        val job = launch {
            runCatching { delay(1_000) }
            wentOn = true
        }
        advanceUntilIdle()
        job.cancelAndJoin()
        assertEquals(true, wentOn)
    }

    @Test
    fun aTimeoutInsideAllowThroughIsAFailureNotACancellation() = runTest {
        val result = allowThrough { withTimeout(10) { delay(1_000) } }
        assertTrue("a timeout must be a failure, not a rethrow: $result", result.isFailure)
        assertTrue(result.exceptionOrNull() is TimeoutCancellationException)
    }

    @Test
    fun aTimeoutWhileTheCallerIsCancelledStillThrows() = runTest {
        val timeout = allowThrough { withTimeout(10) { delay(1_000) } }.exceptionOrNull()!!
        var wentOn = false
        launch {
            allowThrough<Unit> {
                currentCoroutineContext().cancel()
                throw timeout
            }
            wentOn = true
        }
        advanceUntilIdle()
        assertEquals("the caller had left", false, wentOn)
    }

    @Test
    fun aCancellationExceptionIsItselfRethrown() = runTest {
        val thrown = ArrayList<CancellationException>()
        val job = launch {
            try {
                allowThrough { throw CancellationException("inside the block") }
            } catch (e: CancellationException) {
                thrown.add(e)
            }
        }
        advanceUntilIdle()
        job.join()
        assertEquals(1, thrown.size)
    }
}
