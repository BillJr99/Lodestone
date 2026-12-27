// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Snapshot and restore of the settings and channel records (lode-slim-33): fake records only, no radio. */
class SettingsSnapshotTest {
    private fun settingsBytes(seed: Int, len: Int = 64): ByteArray = ByteArray(len) { ((seed + it) and 0xFF).toByte() }

    private fun channelBytes(number: Int, seed: Int): ByteArray {
        val w = Writer().u16(number).u16(0xFFFF).u32(146_520_000L).bytes(ByteArray(16) { 65 })
        repeat(17) { w.u8(seed + it) }
        return w.toBytes()
    }

    private fun fullSnapshot(seed: Int = 7): SettingsSnapshot = SettingsSnapshot(
        settings = settingsBytes(seed),
        aprs = settingsBytes(seed + 1, 32),
        radio = settingsBytes(seed + 2, 14),
        channels = mapOf(0 to channelBytes(0, seed), 3 to channelBytes(3, seed)),
    )

    @Test fun readRequestCarriesWhatIndexOffsetAndLength() {
        val got = SettingsRecords.readRequest(SettingsRecords.WHAT_SETTINGS, 0, 0, 240)
        val r = Reader(got)
        assertEquals(1, r.u8())
        assertEquals(0, r.u16())
        assertEquals(0, r.u16())
        assertEquals(240, r.u8())
        assertEquals(0, r.left)
    }

    @Test fun writeRequestCarriesWhatIndexOffsetTotalAndData() {
        val chunk = byteArrayOf(9, 8, 7)
        val got = SettingsRecords.writeRequest(SettingsRecords.WHAT_APRS, 0, 10, 100, chunk)
        val r = Reader(got)
        assertEquals(5, r.u8())
        assertEquals(0, r.u16())
        assertEquals(10, r.u16())
        assertEquals(100, r.u16())
        assertEquals(3, r.left)
    }

    @Test fun readAnswerSplitsTotalFromBytes() {
        val body = Writer().u16(64).bytes(settingsBytes(1, 10)).toBytes()
        val (total, bytes) = SettingsRecords.parseReadAnswer(body)
        assertEquals(64, total)
        assertEquals(10, bytes.size)
    }

    @Test fun readPlanCoversTheWholeRecordInFittingParts() {
        val parts = SettingsRecords.readPlan(total = 100, maxLen = 60)
        assertEquals(listOf(0 to 60, 60 to 40), parts)
        assertEquals(100, parts.sumOf { it.second })
    }

    @Test fun writePlanRefusesAFrameThatCannotHoldItsOwnHeader() {
        for (maxFrame in intArrayOf(0, 7, -1)) {
            val e = runCatching { SettingsRecords.writePlan(total = 100, maxFrame = maxFrame) }.exceptionOrNull()
            assertTrue("maxFrame $maxFrame refused", e is IllegalArgumentException)
        }
        assertEquals(listOf(0 to 100), SettingsRecords.writePlan(total = 100, maxFrame = 107))
    }

    @Test fun writePlanKeepsEveryChunkInsideOneFrame() {
        val parts = SettingsRecords.writePlan(total = 500, maxFrame = LinkCodec.MAX_PAYLOAD)
        assertTrue(parts.isNotEmpty())
        assertEquals(500, parts.sumOf { it.second })
        for ((off, len) in parts) {
            assertTrue("chunk at $off of length $len fits one WRITE frame", 7 + len <= LinkCodec.MAX_PAYLOAD)
        }
        assertEquals(0, parts.first().first)
    }

    @Test fun identicalSnapshotsDiffClean() {
        val diff = diffSnapshots(fullSnapshot(), fullSnapshot())
        assertTrue(diff.isClean)
        assertTrue(diff.added.isEmpty())
        assertTrue(diff.removed.isEmpty())
        assertTrue(diff.changed.isEmpty())
    }

    @Test fun aChangedSettingsByteShowsUp() {
        val after = fullSnapshot().copy(settings = settingsBytes(8))
        val diff = diffSnapshots(fullSnapshot(), after)
        assertFalse(diff.isClean)
        assertTrue(diff.settingsChanged)
        assertFalse(diff.aprsChanged)
        assertFalse(diff.radioChanged)
    }

    @Test fun aChangedAprsAndRadioByteShowsUp() {
        val before = fullSnapshot()
        val after = before.copy(aprs = settingsBytes(99, 32), radio = settingsBytes(100, 14))
        val diff = diffSnapshots(before, after)
        assertTrue(diff.aprsChanged)
        assertTrue(diff.radioChanged)
        assertFalse(diff.settingsChanged)
    }

    @Test fun addedRemovedAndChangedChannelsAreListed() {
        val before = fullSnapshot()
        val after = before.copy(
            channels = mapOf(0 to channelBytes(0, 7), 5 to channelBytes(5, 7), 3 to channelBytes(3, 99)),
        )
        val diff = diffSnapshots(before, after)
        assertFalse(diff.isClean)
        assertEquals(listOf(5), diff.added)
        assertEquals(emptyList<Int>(), diff.removed)
        assertEquals(listOf(3), diff.changed)
    }

    @Test fun aChannelGoneAfterTheSnapshotCountsAsRemoved() {
        val diff = diffSnapshots(fullSnapshot(), fullSnapshot().copy(channels = mapOf(0 to channelBytes(0, 7))))
        assertEquals(listOf(3), diff.removed)
        assertTrue(diff.added.isEmpty() && diff.changed.isEmpty())
    }

    @Test fun channelManyRawKeepsTheBytesForRestore() {
        val a = channelBytes(2, 1)
        val b = channelBytes(9, 2)
        val body = Writer().u16(10).u16(2).u8(a.size).bytes(a).u16(9).u8(b.size).bytes(b).toBytes()
        val (next, records) = SettingsRecords.parseChannelManyRaw(body)
        assertEquals(10, next)
        assertEquals(listOf(2, 9), records.keys.sorted())
        assertTrue(a.contentEquals(records.getValue(2)))
        assertTrue(b.contentEquals(records.getValue(9)))
    }

    @Test fun snapshotCountsItsChannelsAndSettings() {
        val snap = fullSnapshot()
        assertEquals(2, snap.channels.size)
        assertEquals(3, snap.recordCount - snap.channels.size)
    }

    @Test fun snapshotEncodesAndDecodesForDiskPersistence() {
        val snap = fullSnapshot()
        val raw = SettingsSnapshot.encode(snap)
        assertEquals(snap, SettingsSnapshot.decode(raw))
        assertNull(SettingsSnapshot.decode(ByteArray(0)))
        assertNull(SettingsSnapshot.decode(raw.copyOfRange(0, raw.size - 1)))
        assertNull(SettingsSnapshot.decode(raw.copyOf().also { it[0] = 0 }))
    }

    @Test fun theRadiosIdIsKeptAndTheFirstFormatStillReads() {
        val snap = SettingsSnapshot(ByteArray(439) { 1 }, ByteArray(130) { 2 }, ByteArray(14) { 3 }, mapOf(7 to ByteArray(ChannelRecord.LEN) { 4 }), uid = "00112233445566778899aabb")
        val bytes = SettingsSnapshot.encode(snap)
        assertEquals(snap, SettingsSnapshot.decode(bytes))
        val old = "LSS1".toByteArray() + bytes.copyOfRange(4 + 1 + 24, bytes.size)
        assertEquals(snap.copy(uid = null), SettingsSnapshot.decode(old))
    }

    @Test fun infoGivesTheUniqueIdUnlessItIsZeros() {
        fun info(id: ByteArray) = Info.parse(Writer().text("x").u16(1).u16(1).u8(1).u16(1).u8(1).text("N0CALL").u8(0).bytes(id).u8(0).u8(0).u8(1).toBytes())
        assertEquals("000102030405060708090a0b", info(ByteArray(12) { it.toByte() }).uid)
        assertEquals(true, info(ByteArray(12) { it.toByte() }).remoteKeys)
        assertNull(info(ByteArray(12)).uid)
    }

    /** The live position and settings that only the newer firmware has are not changes; everything else is. */
    @Test fun theDiffIgnoresTheFixAndNewerSettings() {
        val before = SettingsSnapshot(ByteArray(439), ByteArray(130), ByteArray(14), emptyMap())
        val moved = ByteArray(14) { if (it in listOf(0, 1, 3)) 0 else 9 }
        assertTrue(diffSnapshots(before, before.copy(settings = ByteArray(441) { if (it >= 439) 5 else 0 }, radio = moved)).isClean)
        assertTrue(diffSnapshots(before, before.copy(radio = ByteArray(14).also { it[3] = 1 })).radioChanged)
        assertTrue(diffSnapshots(before, before.copy(settings = ByteArray(439).also { it[71] = 1 })).settingsChanged)
        assertTrue(diffSnapshots(before, before.copy(aprs = ByteArray(130).also { it[0] = 1 })).aprsChanged)
    }
}
