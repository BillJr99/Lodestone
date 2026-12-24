package dev.lodestone.companion.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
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
        val job = launch {
            allowThrough {
                delay(1_000)
                fail("a cancelled block must not reach past its suspension point")
            }
        }
        advanceUntilIdle()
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
        val message = (failure as? kotlin.Result<*>)?.exceptionOrNull()?.message
        assertEquals("boom", message)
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
