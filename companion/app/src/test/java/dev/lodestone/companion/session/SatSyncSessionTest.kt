// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.sat.*
import dev.lodestone.companion.transport.*
import dev.lodestone.companion.ui.SatUiBuilder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Sending satellites over the link to the mock radio, which checks each record as the firmware does
 * (crates/ferrite-app/src/link/lists.rs:218-255, the `what::SAT` and `what::SAT_INFO` arms) and keeps them as its
 * store would. No radio, no transmitting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SatSyncSessionTest {
    private val dev = "00:00:00:00:00:01"
    private fun TestScope.session(t: MockTransport) = RadioSession(t, backgroundScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)

    private val state = SatState(OmmJson.parse(satRes("amateur.json")).sets, SatNogs.parse(satRes("satnogs-transmitters.json")))
    private val sats = state.satellites
    private val info = SatWire.Info(null, 1_796_400_000, 1_796_428_800)

    @Test fun clearThenEachThenInfoThenReadBack() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val recs = sats.map { SatWire.encode(it) }
        val progress = ArrayList<Pair<Int, Int>>()
        assertNull(s.syncSatellites(recs, info) { d, n -> progress.add(d to n) })
        val w = t.radio.satWrites
        assertEquals(Triple(Msg.WHAT_SAT, Msg.ADD_INDEX, 0), w.first())
        assertEquals(recs.indices.map { Triple(Msg.WHAT_SAT, it, 152) }, w.subList(1, 1 + recs.size))
        assertEquals(Triple(Msg.WHAT_SAT_INFO, 0, 16), w.last())
        assertEquals(1, t.radio.sessions)
        assertEquals(recs.size + 2, progress.last().first); assertEquals(recs.size + 2, progress.last().second)
        for (k in recs.indices) assertArrayEquals(recs[k], t.radio.sats[k])
        assertArrayEquals(SatWire.encodeInfo(info), t.radio.satInfo)
        assertEquals(recs.size, s.readSatellites().size)
        assertEquals(info, s.readSatInfo())
        // every frame fits the link (MAX_PAYLOAD 240): one 152-byte record is 156 bytes of WRITE_MANY
        assertEquals(156, Requests.writeMany(Msg.WHAT_SAT, 0, recs[0]).size)
        assertEquals(4, Requests.writeMany(Msg.WHAT_SAT, Msg.ADD_INDEX, ByteArray(0)).size)
    }

    @Test fun syncSendsPredictedPassesEvenWhenTheScreenOmitsTheRows() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val params = SatSubsetParams(maxCount = 6, minEl = 0.0)
        val view = SatUiBuilder.build(state, 40.19, -75.46, params, info.written, maxPasses = 0)
        assertTrue(view.passes.isEmpty())
        assertNull(s.syncSatellites(view.syncRecords(info.written), info))
        assertTrue(s.readSatellites().values.any { it[71] == 1.toByte() })

        val noPosition = SatUiBuilder.build(state, null, null, params, info.written)
        val records = noPosition.syncRecords(info.written)
        assertNull(s.syncSatellites(records, info))
        val back = s.readSatellites()
        assertEquals(noPosition.chosen.size, back.size)
        noPosition.chosen.forEachIndexed { index, sat -> assertArrayEquals(SatWire.encode(sat), back[index]) }
    }

    /** A shorter list replaces a longer one: nothing of the old list is left past it. */
    @Test fun aShorterListLeavesNothingBehind() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val recs = sats.map { SatWire.encode(it) }
        assertNull(s.syncSatellites(recs, info))
        assertNull(s.syncSatellites(recs.take(2), info))
        assertEquals(setOf(0, 1), s.readSatellites().keys)
        assertTrue((2 until Msg.SATS_MAX).all { t.radio.sats[it] == null })
    }

    /** A record the radio would refuse (SAT-13) is caught before anything is deleted; the reason reaches the screen. */
    @Test fun aRefusalIsShownBeforeTheClear() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        assertNull(s.syncSatellites(listOf(SatWire.encode(sats[0])), info))
        val bad = SatWire.encode(sats[0]).also { b -> val f = 2_940_000L; for (k in 0 until 4) b[76 + k] = (f shr (8 * k)).toByte() }
        t.radio.satWrites.clear()
        val err = s.syncSatellites(listOf(SatWire.encode(sats[1]), bad), info)
        assertNotNull(err); assertTrue(err!!, err.contains("Satellite 2") && err.contains("SAT-13") && err.contains("Nothing was sent"))
        assertTrue(t.radio.satWrites.isEmpty()); assertNotNull(t.radio.sats[0])
    }

    /** The radio answers Busy while its store writes each staged satellite (link.rs Status::Busy: send again). */
    @Test fun busyIsSentAgain() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        t.radio.satBusyAnswers = 3
        val recs = sats.map { SatWire.encode(it) }
        assertNull(s.syncSatellites(recs, info))
        assertEquals(3 * recs.size, t.radio.satBusyCount)
        for (k in recs.indices) assertArrayEquals(recs[k], t.radio.sats[k])
        // a store that stays busy past 3 s: a plain message, and the session still ends
        val u = MockTransport(); val su = session(u); su.connect(dev)
        u.radio.satBusyAnswers = 1_000
        assertTrue(su.syncSatellites(recs, info)!!.contains("busy"))
    }

    /** The clear runs later in the radio's store task: the records go only once the list reads back empty, so an identical record is not lost to it. */
    @Test fun recordsWaitForTheClear() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        val recs = sats.map { SatWire.encode(it) }
        assertNull(s.syncSatellites(recs, info))
        t.radio.satClearLagReads = 4
        assertNull(s.syncSatellites(recs, info))
        for (k in recs.indices) assertArrayEquals(recs[k], t.radio.sats[k])
    }

    /** The radio's magnetic declination stays when the app sends none. */
    @Test fun declinationIsKept() = runTest(UnconfinedTestDispatcher()) {
        val t = MockTransport(); val s = session(t); s.connect(dev)
        t.radio.satInfo = SatWire.encodeInfo(SatWire.Info(-130, 1, 2))
        assertNull(s.syncSatellites(listOf(SatWire.encode(sats[0])), info))
        assertEquals(info.copy(decl = -130), s.readSatInfo())
        assertNull(s.syncSatellites(listOf(SatWire.encode(sats[0])), info.copy(decl = 55)))
        assertEquals(55, s.readSatInfo()!!.decl)
    }

    @Test fun notInKissModeNorWhenNotConnectedNorTooMany() = runTest(UnconfinedTestDispatcher()) {
        val recs = sats.map { SatWire.encode(it) }
        val k = MockTransport(MockRadio(mode = LinkMode.Kiss)); val sk = session(k); sk.connect(dev, LinkMode.Kiss)
        assertTrue(sk.syncSatellites(recs, info)!!.contains("KISS"))
        assertEquals(0, k.radio.satWrites.size)
        val t = MockTransport(); val s = session(t)
        assertTrue(s.syncSatellites(recs, info)!!.contains("Connect"))
        s.connect(dev)
        assertTrue(s.syncSatellites(List(33) { recs[0] }, info)!!.contains("32"))
        assertTrue(s.syncSatellites(listOf(ByteArray(10)), info)!!.contains("152"))
        assertEquals(0, t.radio.satWrites.size)
    }
}
