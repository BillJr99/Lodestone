// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rad950

import android.os.SystemClock
import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.FrameClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class Rad950ControllerTest {
    /** A silent input that accepts any rate and never blocks. */
    private class ZeroSource : AudioSource {
        override fun start(rateHz: Int) {}
        override fun read(into: ShortArray): Int {
            for (i in into.indices) into[i] = 0
            return into.size
        }
        override fun routedName() = "Zero input"
        override fun frameClock(framesRead: Long) =
            FrameClock(framesRead, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos())
        override fun stop() {}
        override fun close() {}
    }

    private fun await(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    @Test fun rateHzAndInputArePublishedAfterOpen() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = Rad950Controller(scope, { ZeroSource() })
        try {
            controller.startListening()
            await { controller.state.value.rateHz != null }
            assertEquals(24_000, controller.state.value.rateHz ?: -1)
            assertEquals("Zero input", controller.state.value.inputName)
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test fun cancellationAfterStopPropagates() {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = Rad950Controller(scope, { ZeroSource() }, decode = { _, _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw CancellationException("cancelled")
        })
        try {
            controller.startListening()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            controller.stopListening()
            release.countDown()
            val decodeJob = Rad950Controller::class.java.getDeclaredField("decodeJob").apply { isAccessible = true }
            await { (decodeJob.get(controller) as? Job)?.isCancelled == true }
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test fun cancellationPropagatesOutOfDecode() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val called = CountDownLatch(1)
        val controller = Rad950Controller(scope, { ZeroSource() }, decode = { _, _, _ ->
            called.countDown()
            throw CancellationException("cancelled")
        })
        try {
            controller.startListening()
            assertTrue(called.await(5, TimeUnit.SECONDS))
            Thread.sleep(300)
            assertNull(controller.state.value.error)
        } finally {
            controller.close()
            scope.cancel()
        }
    }
}
