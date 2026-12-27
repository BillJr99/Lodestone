// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.DigiRecord
import dev.lodestone.companion.protocol.LinkCodec
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.SettingsRecords
import dev.lodestone.companion.protocol.Status
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * lode-slim-33 fix round: the restore path must read every settings record back
 * after writing it, and malformed or empty records must fail loudly, never silently.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SnapshotSessionTest {
    private val device = "00:00:00:00:00:01"

    private suspend fun TestScope.connect(radio: MockRadio): RadioSession {
        val transport = MockTransport(radio)
        val session = RadioSession(transport, backgroundScope, keepaliveMs = 1_000_000)
        session.connect(device, LinkMode.Link)
        assertEquals(Stage.Ready, session.connection.value.stage)
        return session
    }

    /** Records as long as a real radio's, with values it can hold: SETTINGS takes more than one READ/WRITE frame. */
    private fun seedSettings(radio: MockRadio) {
        val settings = radio.settingsStore.getValue(1)
        "N0CALL".toByteArray().copyInto(settings)
        for (i in 98 until 250) settings[i] = (i * 7).toByte()
        settings[THEME] = 3
        val aprs = radio.settingsStore.getValue(5)
        "On the hill".toByteArray().copyInto(aprs, COMMENT)
    }

    /** A radio with everything a restore has to put back already disturbed: theme, APRS comment, Watch. */
    private fun disturb(radio: MockRadio) {
        radio.settingsStore.getValue(1)[THEME] = 5
        radio.settingsStore.getValue(5)[COMMENT] = 'X'.code.toByte()
        radio.settingsStore.getValue(14)[0] = 2
    }

    private fun assertRestored(radio: MockRadio) {
        assertEquals("theme", 3, radio.settingsStore.getValue(1)[THEME].toInt())
        assertEquals("APRS comment", 'O'.code.toByte(), radio.settingsStore.getValue(5)[COMMENT])
        assertEquals("Watch", 1, radio.settingsStore.getValue(14)[0].toInt())
    }

    /** The status the radio answers one raw frame with. */
    private fun status(radio: MockRadio, frame: ByteArray): Int {
        val out = radio.receive(frame).single()
        return LinkCodec.parse(if (out.last() == 0.toByte()) out.copyOf(out.size - 1) else out)!!.payload[0].toInt()
    }

    private companion object {
        const val THEME = 79
        const val COMMENT = 29
        const val LPM = 306
    }

    /** H2, trace A: the radio recomputes the fix and its age on every read, so record 14 never reads back as sent. */
    @Test fun restoreWithAGpsFixIsASuccess() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        disturb(radio)
        assertNull(session.restoreSettingsSnapshot(snap))
        assertRestored(radio)
    }

    /** H2, trace B, the advertised use: save, update to firmware with more settings, restore. */
    @Test fun restoreAfterAnUpdateThatAddedSettingsPutsEverythingBack() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        disturb(radio)
        radio.settingsStore[1] = radio.settingsStore.getValue(1) + byteArrayOf(7, 8)
        radio.settingsStore[5] = radio.settingsStore.getValue(5) + byteArrayOf(9)
        assertNull(session.restoreSettingsSnapshot(snap))
        assertRestored(radio)
        assertEquals("the new settings keep the radio's values", listOf<Byte>(7, 8), radio.settingsStore.getValue(1).takeLast(2))
        assertEquals(9.toByte(), radio.settingsStore.getValue(5).last())
    }

    /** H2, trace C: fields the link never changes differ; the radio keeps its own and that is no failure. */
    @Test fun restoreLeavesTheProtectedFieldsAndSucceeds() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        disturb(radio)
        val now = radio.settingsStore.getValue(1)
        now[71] = 3 // the region
        now[251] = 1 // the cable port
        assertNull(session.restoreSettingsSnapshot(snap))
        assertRestored(radio)
        assertEquals("the region is the radio's", 3, radio.settingsStore.getValue(1)[71].toInt())
        assertEquals("the cable port is the radio's", 1, radio.settingsStore.getValue(1)[251].toInt())
    }

    /** A record the radio will refuse is found before a channel is written or cleared. */
    @Test fun aRestoreTheRadioWouldRefuseTouchesNothing() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        radio.settingsStore.getValue(5)[2] = 4 // beacon on in the snapshot
        val full = session.readSettingsSnapshot()!!
        val snap = full.copy(channels = full.channels - full.channels.keys.last()) // one channel would be cleared
        radio.settingsStore.getValue(5)[2] = 0 // and off now, with Remote keys off
        val writes = radio.channelWrites.size
        val before = radio.channels
        val why = session.restoreSettingsSnapshot(snap)
        assertNotNull(why)
        assertTrue(why!!, why.contains("beacon") && why.contains("Remote keys") && why.contains("othing was written"))
        assertEquals(writes, radio.channelWrites.size)
        assertEquals(before, radio.channels)
        assertFalse(radio.requests.any { it == Msg.BEGIN || it == Msg.WRITE })
    }

    /** A refusal nobody could foresee (a newer firmware's check) still costs no channel, and the message says what was written. */
    @Test fun anUnforeseenRefusalLeavesTheChannelsAndSaysWhatWasWritten() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        disturb(radio)
        radio.refuseSettingsWrite = 5
        val why = session.restoreSettingsSnapshot(snap)!!
        assertTrue(radio.channelWrites.isEmpty())
        assertTrue(why, why.contains("Written: the settings record."))
        assertTrue(why, why.contains("Not written: the APRS record, the radio record and the channels."))
    }

    @Test fun restoreReadsBackEverySettingsRecordItWrote() = runTest {
        val radio = MockRadio()
        seedSettings(radio)
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()
        assertNotNull(snap)
        // Disturb the radio, then put the snapshot back: the restore must succeed ...
        radio.settingsStore.getValue(1)[0] = ('A'.code).toByte()
        assertNull(session.restoreSettingsSnapshot(snap!!))
        assertTrue(radio.settingsStore.getValue(1).contentEquals(snap.settings))
        // ... and every settings WRITE must have been followed by a settings READ before END.
        val types = radio.requests
        val lastWrite = types.indexOfLast { it == Msg.WRITE }
        assertTrue(lastWrite >= 0)
        assertTrue(types.drop(lastWrite + 1).takeWhile { it != Msg.END }.any { it == Msg.READ })
    }

    @Test fun restoreReportsAStaleReadBack() = runTest {
        val radio = MockRadio().also { it.corruptSettingsWrites = true }
        seedSettings(radio)
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()
        assertNotNull(snap)
        val err = session.restoreSettingsSnapshot(snap!!)
        assertNotNull(err)
        assertTrue(err!!.contains("read back"))
    }

    @Test fun aLongerAnswerThanItsTotalIsARadioError() = runTest {
        val radio = MockRadio()
        radio.settingsStore[1] = ByteArray(10) { it.toByte() }
        radio.lieSettingsTotal = 5
        val session = connect(radio)
        try {
            session.readSettingsRecord(1)
            fail("a 10-byte answer to a 5-byte total must not parse")
        } catch (e: RadioSession.RadioError) {
            assertTrue(e.message!!.contains("longer than asked"))
        }
    }

    @Test fun anEmptySnapshotRecordWritesNothing() = runTest {
        val radio = MockRadio()
        seedSettings(radio)
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()
        assertNotNull(snap)
        val bad = snap!!.copy(settings = ByteArray(0))
        val err = session.restoreSettingsSnapshot(bad)
        assertNotNull(err)
        assertTrue(err!!.contains("empty"))
        assertFalse(radio.requests.any { it == Msg.BEGIN || it == Msg.WRITE || it == Msg.WRITE_MANY })
    }

    @Test fun readSettingsSnapshotRejectsEmptySettingsRecord() = runTest {
        val radio = MockRadio()
        seedSettings(radio)
        radio.settingsStore[1] = ByteArray(0)
        val session = connect(radio)
        try {
            session.readSettingsRecord(1)
            fail("an empty settings record must not be accepted")
        } catch (e: RadioSession.RadioError) {
            assertTrue(e.message!!.contains("empty"))
        }
        assertNull(session.readSettingsSnapshot())
    }

    @Test fun readSettingsSnapshotAbortsWhenConnectionChangesBetweenRecords() = runTest {
        val radio = MockRadio()
        seedSettings(radio)
        val session = connect(radio)
        var disconnected = false
        val snap = session.readSettingsSnapshot { done, _ ->
            if (done == 1 && !disconnected) {
                disconnected = true
                session.disconnect()
            }
        }
        assertTrue(disconnected)
        assertNull(snap)
    }

    @Test fun restoreSettingsSnapshotAbortsWhenConnectionChangesBeforeSettingsWrite() = runTest {
        val radio = MockRadio()
        seedSettings(radio)
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()
        assertNotNull(snap)
        radio.settingsStore.getValue(1)[0] = (radio.settingsStore.getValue(1)[0] + 1).toByte()
        val before = radio.settingsStore.getValue(1).copyOf()
        var disconnected = false
        val err = session.restoreSettingsSnapshot(snap!!) { done, _ ->
            if (done == 0 && !disconnected) { // everything is checked and the settings record is next
                disconnected = true
                session.disconnect()
            }
        }
        assertTrue(disconnected)
        assertNotNull(err)
        assertTrue(radio.settingsStore.getValue(1).contentEquals(before))
    }

    @Test fun aDropDuringTheChannelsSaysWhatWasWritten() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        val why = session.restoreSettingsSnapshot(snap) { done, _ -> if (done == 5) session.disconnect() }!!
        assertEquals(2, radio.channelWrites.size)
        assertTrue(why, why.contains("Written: the settings record, the APRS record, the radio record and 2 of ${snap.channels.size} channels."))
        assertTrue(why, why.contains("Not written: ${snap.channels.size - 3} channels."))
        assertTrue(why, why.contains("Not sure: channel "))
    }

    @Test fun theOutcomeNamesEveryPart() {
        val all = listOf("settings", "APRS", "radio")
        assertEquals(" Nothing was written. Not written: the settings record, the APRS record, the radio record and the channels.", restoreOutcome(all, emptyList(), 4, 0, 0, 0, null))
        assertEquals(" Written: the settings record. Not written: the radio record and the channels. Not sure: the APRS record.", restoreOutcome(all, all.take(1), 4, 0, 0, 0, "the APRS record"))
        assertEquals(
            " Written: the settings record, the APRS record, the radio record, 4 of 4 channels and the clearing of 1 of 3 channels added since. Not written: the clearing of 1 channel added since. Not sure: channel 9.",
            restoreOutcome(all, all, 4, 4, 3, 1, "channel 9"),
        )
        assertEquals(
            " Written: the settings record, the APRS record, the radio record and 1 of 4 channels. Refused by the radio: channel 7 (why). Not written: 1 channel. Not sure: channel 9.",
            restoreOutcome(all, all, 4, 1, 0, 0, "channel 9", listOf("7 (why)")),
        )
    }

    /** M1: records of one radio do not go onto another. */
    @Test fun aSnapshotOfAnotherRadioIsRefusedAndNothingIsWritten() = runTest {
        val snap = connect(MockRadio().also { seedSettings(it) }).readSettingsSnapshot()!!
        assertEquals("4d4f434b5241444f00000001", snap.uid)
        val other = MockRadio(uid = "4d4f434b5241444f00000002")
        val session = connect(other)
        val why = session.restoreSettingsSnapshot(snap, radioConfirmed = true)!!
        assertTrue(why, why.contains("another radio"))
        assertFalse(other.requests.any { it == Msg.BEGIN || it == Msg.WRITE || it == Msg.WRITE_MANY })
    }

    /** M1: with no ID on either side the app does not guess: it needs the person's word for this radio. */
    @Test fun withoutAnIdTheRadioMustBeConfirmed() = runTest {
        for ((savedId, radioId) in listOf(null to "4d4f434b5241444f00000001", "4d4f434b5241444f00000001" to null, null to null)) {
            val radio = MockRadio(uid = radioId).also { seedSettings(it) }
            val session = connect(radio)
            val snap = session.readSettingsSnapshot()!!.copy(uid = savedId)
            disturb(radio)
            val why = session.restoreSettingsSnapshot(snap)!!
            assertTrue(why, why.contains("Confirm the radio by name"))
            assertFalse(radio.requests.any { it == Msg.BEGIN || it == Msg.WRITE || it == Msg.WRITE_MANY })
            assertNull(session.restoreSettingsSnapshot(snap, radioConfirmed = true))
            assertRestored(radio)
        }
    }

    @Test fun whatStaysOnTheRadioIsReported() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        radio.settingsStore.getValue(1)[71] = 3
        radio.settingsStore.getValue(1)[375] = 1
        var kept = emptyList<String>()
        assertNull(session.restoreSettingsSnapshot(snap, onKept = { kept = it }))
        assertEquals(listOf("region", "KISS port"), kept)
    }

    /** The Full digipeater's options are in their own record, and the radio refuses a change through the APRS one. */
    @Test fun aFullDigipeaterStaysAsItIsAndTheRestWorks() = runTest {
        val radio = MockRadio(digiCap = true).also { seedSettings(it) }
        radio.remoteKeys = true
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        assertEquals(Status.Ok.code, status(radio, LinkCodec.build(Msg.WRITE, 1, DigiRecord.writeRequest(0, 5)))) // Full
        disturb(radio)
        var kept = emptyList<String>()
        assertNull(session.restoreSettingsSnapshot(snap, onKept = { kept = it }))
        assertEquals(listOf("digipeater"), kept)
        assertRestored(radio)
    }

    /** A channel the radio will never take (its zone was deleted) must not keep the ones after it from coming back. */
    @Test fun aRefusedChannelIsNamedAndTheRestGoesOn() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        val snap = session.readSettingsSnapshot()!!
        disturb(radio)
        radio.zones = 2 // channels 9 and 10 are in the third zone
        radio.channelStore.remove(9)
        radio.channelStore[20] = dev.lodestone.companion.protocol.Channel(20, 0, 14_652_000, "ADDED")
        val steps = ArrayList<Pair<Int, Int>>()
        val why = session.restoreSettingsSnapshot(snap) { done, total -> steps += done to total }!!
        assertEquals("The radio refused 2 of 10 channels: 9 (zone: no such zone) and 10 (zone: no such zone). Everything else in the snapshot was restored.", why)
        assertRestored(radio)
        assertFalse("the clearing still ran", 20 in radio.channelStore)
        assertEquals("the progress reaches its end", steps.last().second, steps.last().first)
        radio.zones = 3
        assertNull("a retry after the zone is back", session.restoreSettingsSnapshot(snap))
        assertTrue(9 in radio.channelStore)
    }

    /** Low Power Mode turns Bluetooth off, which would end the restore before the channels. */
    @Test fun aRestoreNeverPutsTheRadioIntoLowPowerMode() = runTest {
        // saved (mode, level) and held (mode, level), then what the radio holds after and whether it is named
        val off = 0; val on = 1; val auto = 2
        for ((saved, held, after) in listOf(
            Triple(auto to 40, off to 40, off to 40),
            Triple(on to 40, off to 40, off to 40),
            Triple(on to 40, auto to 40, auto to 40),
            Triple(auto to 60, auto to 40, auto to 40), // the battery may be between the two levels
            Triple(auto to 30, auto to 40, auto to 30), // a lower level can not start it
            Triple(off to 40, auto to 40, off to 40),
        )) {
            val radio = MockRadio().also { seedSettings(it) }
            val session = connect(radio)
            fun set(v: Pair<Int, Int>) = radio.settingsStore.getValue(1).let { it[LPM] = v.first.toByte(); it[LPM + 1] = v.second.toByte() }
            set(saved)
            val snap = session.readSettingsSnapshot()!!
            set(held)
            disturb(radio)
            var kept = emptyList<String>()
            assertNull(session.restoreSettingsSnapshot(snap, onKept = { kept = it }))
            val now = radio.settingsStore.getValue(1)
            assertEquals("$saved onto $held", after, now[LPM].toInt() to now[LPM + 1].toInt())
            assertEquals("$saved onto $held", if (after == saved) emptyList<String>() else listOf("Low Power Mode"), kept)
            assertRestored(radio)
        }
    }

    /** The records and answers are the firmware's own list, so a rule that is wrong in the app can not pass here. */
    @Test fun theTestRadioJudgesAprsRecordsAsTheFirmwareDoes() {
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val lines = dev.lodestone.companion.repoFile("crates/ferrite-app/src/link/tests/aprs_records.txt").readLines()
        val base = hex(lines.single { it.startsWith("base ") }.drop(5))
        assertTrue("the defaults", base.contentEquals(MockRadio().settingsStore.getValue(5)))
        val cases = lines.filter { it.startsWith("ok ") || it.startsWith("no ") }
        assertTrue(cases.size > 60)
        for (line in cases) {
            val rec = base.copyOf()
            for (c in line.substringBefore(" #").drop(3).split(' ')) hex(c.substringAfter('=')).copyInto(rec, c.substringBefore('=').toInt())
            val radio = MockRadio().also { it.remoteKeys = true }
            val want = if (line.startsWith("ok")) Status.Ok else Status.Invalid
            assertEquals(line, want.code, status(radio, LinkCodec.build(Msg.WRITE, 1, dev.lodestone.companion.protocol.Requests.writeSetting(5, 0, 0, rec.size, rec))))
            val why = runCatching { dev.lodestone.companion.protocol.AprsSettings.parse(rec).validate() }.getOrElse { it.message }
            assertEquals("the editor, $line", line.startsWith("ok"), why == null)
        }
    }

    /** M2: the mock takes and refuses what the firmware does, or the tests above prove nothing. */
    @Test fun theMockAppliesTheRadiosRules() = runTest {
        val radio = MockRadio().also { seedSettings(it) }
        val session = connect(radio)
        suspend fun write(what: Int, change: (ByteArray) -> Unit): String? {
            val rec = session.readSettingsRecord(what).also(change)
            return session.writeSettingsRecord(what, rec, "x", region = 1)
        }
        assertTrue("region", write(1) { it[71] = 4 }!!.contains("Refused"))
        assertTrue("VOX", write(1) { it[389] = 1 }!!.contains("Refused"))
        assertTrue("transmit while scanning", write(1) { it[345] = 0x10 }!!.contains("Refused"))
        assertTrue("beacon", write(5) { it[2] = 4 }!!.contains("Refused"))
        assertTrue("after voice", write(5) { it[6] = 1 }!!.contains("Refused"))
        assertTrue("digipeater", write(5) { it[5] = 1 }!!.contains("Refused"))
        assertTrue("TX delay", write(5) { it[27] = 1 }!!.contains("TX delay"))
        assertTrue("a short APRS record", session.writeSettingsRecord(5, ByteArray(100), "x")!!.contains("BadArg"))
        assertNull("the region's frequency", write(5) { it[0] = 0xCE.toByte(); it[1] = 0x70 })
        assertEquals(listOf<Byte>(0, 0), radio.settingsStore.getValue(5).take(2))
        assertNull("capitals", write(1) { "n0call".toByteArray().copyInto(it) })
        assertEquals("N0CALL", radio.settingsStore.getValue(1).copyOf(6).toString(Charsets.US_ASCII))
        radio.remoteKeys = true
        assertNull("Remote keys on", write(5) { it[2] = 4 })
        // parts out of order, or of another record, are not taken
        val rec = radio.settingsStore.getValue(1)
        fun part(what: Int, off: Int, total: Int) = LinkCodec.build(Msg.WRITE, 1, SettingsRecords.writeRequest(what, 0, off, total, rec.copyOfRange(off, off + 100)))
        assertEquals(Status.BadArg.code, status(radio, part(1, 100, rec.size)))
        assertEquals(Status.Ok.code, status(radio, part(1, 0, rec.size)))
        assertEquals(Status.BadArg.code, status(radio, part(1, 200, rec.size)))
        assertEquals(Status.BadArg.code, status(radio, part(1, 0, 513)))
    }
}
