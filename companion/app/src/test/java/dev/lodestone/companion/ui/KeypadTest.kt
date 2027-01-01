// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import dev.lodestone.companion.protocol.Info
import dev.lodestone.companion.protocol.Writer
import dev.lodestone.companion.session.KeyResult
import dev.lodestone.companion.session.Press
import dev.lodestone.companion.session.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeypadTest {
    private val mirror = Snapshot(listOf("screen home"), false, 0, 0, 1, 0)
    private fun infoStart() = Writer().text("1.0").u16(1).u16(2).u8(3).u16(4).u8(5).text("N0CALL")
    private fun infoTail() = infoStart().u8(1).bytes(ByteArray(12)).u8(0).u8(0)

    @Test fun infoBit0SetOffersKeypadBit0ClearDoesNot() = runTest {
        val enabled = Info.parse(infoTail().u8(0x81).toBytes()).remoteKeys
        val disabled = Info.parse(infoTail().u8(0x80).toBytes()).remoteKeys
        assertTrue(Keypad.available(enabled, mirror, 0))
        assertFalse(Keypad.available(disabled, mirror, 0))
        assertEquals("Remote keys is off on the radio.", Keypad.unavailable(disabled))
        assertNull(Keypad.PressCycle().run(Keypad.available(disabled, mirror, 0), Press.Short,
            { error("Unexpected key") }, { error("Unexpected refresh") }))
    }

    @Test fun missingFlagsByteDoesNotOffer() = runTest {
        for (payload in listOf(infoStart().toBytes(), infoTail().toBytes())) {
            val reported = Info.parse(payload).remoteKeys
            assertNull(reported)
            assertEquals("The radio did not report Remote keys.", Keypad.unavailable(reported))
            assertNull(Keypad.PressCycle().run(Keypad.available(reported, mirror, 0), Press.Short,
                { error("Unexpected key") }, { error("Unexpected refresh") }))
        }
    }

    @Test fun infoBit1ReportsPhonePtt() = runTest {
        val both = Info.parse(infoTail().u8(0x83).toBytes())
        val keysOnly = Info.parse(infoTail().u8(0x81).toBytes())
        val neither = Info.parse(infoTail().u8(0x80).toBytes())
        assertEquals(true, both.phonePtt)
        assertEquals(false, keysOnly.phonePtt)
        assertEquals(false, neither.phonePtt)
        assertEquals(true, both.remoteKeys)
    }

    @Test fun busyMapsToGenericLabel() { assertEquals("Busy", KeyResult.Busy.message) }
    @Test fun invalidShowsRadioText() { assertEquals("Test radio text", KeyResult.Invalid("Test radio text").message) }
    @Test fun okIsSuccess() { assertNull(KeyResult.Ok.message) }
    @Test fun badArgHasNoRadioSentence() { assertEquals("The radio rejected that key.", KeyResult.BadArg.message) }

    @Test fun refusedDoesNotRetry() = once(KeyResult.Refused, "Remote keys is off on the radio.")
    @Test fun timeoutDoesNotReplay() = once(KeyResult.Unknown, "No answer. Not sent again.")

    private fun once(result: KeyResult, message: String) = runTest {
        var writes = 0
        var refreshes = 0
        val returned = Keypad.PressCycle().run(true, Press.Short, { writes++; result }, { refreshes++ })
        assertEquals(message, returned?.message)
        assertEquals(1, writes)
        assertEquals(1, refreshes)
    }

    @Test fun secondTapDoesNotCallKey() = runTest(UnconfinedTestDispatcher()) {
        val cycle = Keypad.PressCycle()
        val answer = CompletableDeferred<KeyResult>()
        val running = async { cycle.run(true, Press.Short, { answer.await() }, {}) }
        assertTrue(cycle.busy)
        assertNull(cycle.run(true, Press.Short, { error("Unexpected second key") }, {}))
        answer.complete(KeyResult.Ok)
        assertSame(KeyResult.Ok, running.await())
        assertFalse(cycle.busy)
    }

    @Test fun expiredSnapshotDoesNotSendKey() = runTest {
        assertNull(Keypad.PressCycle().run(Keypad.available(true, mirror, 3001), Press.Short,
            { error("Unexpected key") }, { error("Unexpected refresh") }))
    }

    @Test fun aDefiniteLongRefusalRefreshesWithoutTheHoldDelay() = runTest {
        for (result in listOf(KeyResult.Busy, KeyResult.Refused, KeyResult.BadArg)) {
            val started = testScheduler.currentTime
            var refreshed = false
            Keypad.PressCycle().run(true, Press.Long, { result }, { refreshed = true })
            assertTrue(refreshed)
            assertEquals(started, testScheduler.currentTime)
        }
    }

    @Test fun longRefreshIsOneDelay() = runTest(UnconfinedTestDispatcher()) {
        var refreshes = 0
        var writes = 0
        val cycle = Keypad.PressCycle()
        val running = async {
            cycle.run(true, Press.Long, { writes++; KeyResult.Ok }, { refreshes++ })
        }
        assertEquals(1, writes)
        advanceTimeBy(749)
        runCurrent()
        assertEquals(0, refreshes)
        assertNull(cycle.run(true, Press.Short, { error("Unexpected key during LONG") }, {}))
        advanceTimeBy(1)
        runCurrent()
        assertSame(KeyResult.Ok, running.await())
        assertEquals(1, refreshes)
        assertEquals(1, writes)
    }
}
