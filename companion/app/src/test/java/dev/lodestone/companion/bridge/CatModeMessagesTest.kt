// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.bridge

import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.sat.SatWire
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatModeMessagesTest {
    private val device = "00:00:00:00:00:01"
    @Test
    fun catConnectionHasItsOwnStatusAndNeverStartsLinkKeepalive() = runTest(UnconfinedTestDispatcher()) {
        val radio = MockRadio(LinkMode.Cat)
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, keepaliveMs = 20)
        session.connect(device, LinkMode.Cat, fast = true)
        advanceTimeBy(1_000)

        assertEquals(Stage.Ready, session.connection.value.stage)
        assertEquals(LinkMode.Cat, session.connection.value.mode)
        assertEquals(9600, session.connection.value.baud)
        assertNull(session.connection.value.hello)
        assertFalse(session.kiss.value.active)
        assertEquals(0, transport.writes)
        val message = session.syncSatellites(emptyList(), SatWire.Info(null, 0, 0))
        assertEquals("Satellites are sent in Link mode only (CAT mode is on).", message)
    }

    @Test
    fun switchingToCatCancelsTheOldLinkSpeedUnlock() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockTransport()
        var unlocks = 0
        val transport = object : RadioTransport by mock {
            override suspend fun unlockFastRate(): Boolean {
                unlocks += 1
                return true
            }
        }
        val session = RadioSession(transport, backgroundScope)
        val link = async { session.connect(device, LinkMode.Link, fast = true) }
        runCurrent()
        assertTrue(Msg.BAUD in mock.radio.requests)
        assertFalse(link.isCompleted)

        mock.radio.mode = LinkMode.Cat
        session.connect(device, LinkMode.Cat)
        advanceTimeBy(200)
        link.await()
        assertEquals(0, unlocks)
        assertEquals(Stage.Ready, session.connection.value.stage)
        assertTrue(mock.radio.catFrames.isEmpty())
    }

}
