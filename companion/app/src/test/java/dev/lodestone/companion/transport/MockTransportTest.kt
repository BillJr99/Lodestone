// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MockTransportTest {
    @Test
    fun everyIncomingFrameIsBufferedForASlowCollector() = runTest {
        val t = MockTransport()
        val received = ArrayList<ByteArray>()
        val collector = launch {
            t.incoming.collect { received.add(it); delay(1) }
        }
        advanceUntilIdle()
        repeat(300) { i -> t.push(listOf(byteArrayOf(i.toByte()))) }
        advanceUntilIdle()
        collector.cancel()
        assertEquals(300, received.size)
    }
}
