// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.NearbyWire
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NearbyBankTest {
    private val device = "00:00:00:00:00:01"
    private val first = NearbyWire.Tuning(14_698_500, 14_638_500, false, 948, 1188, "TEST A")
    private val second = NearbyWire.Tuning(44_822_500, 44_322_500, true, 0, 1318, "TEST B")

    private suspend fun TestScope.connect(radio: MockRadio, mode: LinkMode = LinkMode.Link): RadioSession {
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, keepaliveMs = 1_000_000)
        session.connect(device, mode)
        assertEquals(Stage.Ready, session.connection.value.stage)
        return session
    }

    @Test fun readOnlyPreviewAndExactReadbackBeforeEachNextWrite() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockRadio(nearbyWritable = true).also { it.nearbyBusyReadsAfterApply = 2 }
        val session = connect(mock)
        val ordinary = mock.channels
        val preview = session.readNearbyBank { true }
        assertEquals(List(5) { null }, preview.slots.values.toList())
        assertTrue(mock.nearbyApplies.isEmpty())
        val report = session.applyNearbyPreview(preview, linkedMapOf(3995 to first, 3996 to second)) { true }
        assertNull(report.reason)
        assertEquals(listOf(3995, 3996), report.verified)
        assertEquals(listOf(3997, 3998, 3999), report.unchanged)
        assertTrue(report.unreadable.isEmpty())
        assertEquals(listOf(3995, 3996), mock.nearbyApplies)
        assertEquals(first, session.readNearbyBank { true }.slots[3995])
        assertEquals(second, session.readNearbyBank { true }.slots[3996])
        assertEquals(ordinary, mock.channels)
        assertFalse(mock.requests.contains(Msg.WRITE_MANY))
        assertFalse(mock.requests.contains(Msg.BEGIN))
    }

    @Test fun scopedRefusalStopsBatchAndOnlyFreshPreviewCanRetry() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockRadio(nearbyWritable = true).also { it.nearbyRefuseIndex = 3996 }
        val session = connect(mock)
        val preview = session.readNearbyBank { true }
        val intended = linkedMapOf(3995 to first, 3996 to second, 3997 to first.copy(name = "TEST C"))
        val partial = session.applyNearbyPreview(preview, intended) { true }
        assertNotNull(partial.reason)
        assertEquals(listOf(3995), partial.verified)
        assertEquals(listOf(3996), partial.unreadable)
        assertTrue(3997 in partial.unchanged)
        assertEquals(listOf(3995, 3996), mock.nearbyApplies)
        assertNotNull(session.applyNearbyPreview(preview, intended) { true }.reason)
        mock.nearbyRefuseIndex = null
        val retry = session.applyNearbyPreview(session.readNearbyBank { true }, intended) { true }
        assertNull(retry.reason)
        assertEquals(listOf(3996, 3997), retry.verified)
        assertEquals(listOf(3995, 3996, 3996, 3997), mock.nearbyApplies)
    }

    @Test fun mismatchedDurableReadbackNeverResendsOrWritesNextSlot() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockRadio(nearbyWritable = true).also { it.nearbyCorruptReadback = true }
        val session = connect(mock)
        val preview = session.readNearbyBank { true }
        val failure = session.applyNearbyPreview(preview, linkedMapOf(3995 to first, 3996 to second)) { true }
        assertNotNull(failure.reason)
        assertEquals(listOf(3995), failure.unreadable)
        assertTrue(failure.verified.isEmpty())
        assertEquals(listOf(3995), mock.nearbyApplies)
    }

    @Test fun freshnessIsRecheckedInSerializationAndLayoutChangeRefusesBeforeWriting() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockRadio(nearbyWritable = true)
        val session = connect(mock)
        val old = session.readNearbyBank { true }
        mock.nearbyLayout++
        assertNotNull(session.applyNearbyPreview(old, mapOf(3995 to first)) { true }.reason)
        assertTrue(mock.nearbyApplies.isEmpty())
        val fresh = session.readNearbyBank { true }
        var admissions = 0
        val expired = session.applyNearbyPreview(fresh, mapOf(3995 to first)) {
            // INFO and each of five READs check before and after. Expire at the APPLY guard.
            ++admissions <= 12
        }
        assertNotNull(expired.reason)
        assertTrue(mock.nearbyApplies.isEmpty())
    }

    @Test fun reconnectAndDifferentSessionCannotConsumeOldPreview() = runTest(UnconfinedTestDispatcher()) {
        val mock = MockRadio(nearbyWritable = true)
        val session = connect(mock)
        val other = connect(MockRadio(nearbyWritable = true))
        val old = session.readNearbyBank { true }
        assertNotNull(other.applyNearbyPreview(old, mapOf(3995 to first)) { true }.reason)
        session.disconnect()
        session.connect(device)
        assertNotNull(session.applyNearbyPreview(old, mapOf(3995 to first)) { true }.reason)
        assertTrue(mock.nearbyApplies.isEmpty())
    }

    @Test fun unsupportedReadOnlyNonUsAndBridgeModesNeverOfferBank() = runTest(UnconfinedTestDispatcher()) {
        for (mock in listOf(MockRadio(), MockRadio(nearbyWritable = false),
            MockRadio(nearbyWritable = true).also { it.nearbyRegion = 1 }
        )) {
            val session = connect(mock)
            assertTrue(runCatching { session.readNearbyBank { true } }.isFailure)
            assertTrue(mock.nearbyApplies.isEmpty())
        }
        for (mode in listOf(LinkMode.Cat, LinkMode.Kiss)) {
            val mock = MockRadio(mode, nearbyWritable = true)
            val session = connect(mock, mode)
            assertTrue(runCatching { session.readNearbyBank { true } }.isFailure)
            assertTrue(mock.requests.isEmpty())
        }
    }
}
