// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.protocol

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wizard's load and save against a fake radio at the frame layer. The fake models the radio's
 * own rules (crates/ferrite-app/src/link.rs `apply_settings`): windowed READ pages, windowed WRITE
 * chunks assemble, a changed region without remote keys refuses the whole record, and the region
 * never changes (`keep_protected`).
 */
class SettingsWizardLinkTest {
    private class FakeSettingsRadio(var record: ByteArray, var remoteKeys: Boolean = false) {
        var writes = 0
        private var assembling: ByteArray? = null
        private var assembledTotal = 0

        suspend fun exchange(op: Int, payload: ByteArray): WizardAnswer {
            val r = Reader(payload)
            val what = r.u8()
            val idx = r.u16()
            if (what != SettingsWizard.WHAT_SETTINGS || idx != 0) return WizardAnswer(Status.NotFound.code, ByteArray(0))
            return when (op) {
                Msg.READ -> {
                    val off = r.u16()
                    val len = r.u8()
                    if (off > record.size) return WizardAnswer(Status.BadArg.code, ByteArray(0))
                    val end = minOf(record.size, off + len)
                    WizardAnswer(Status.Ok.code, Writer().u16(record.size).bytes(record.copyOfRange(off, end)).toBytes())
                }
                Msg.WRITE -> {
                    val off = r.u16()
                    val total = r.u16()
                    val data = r.bytes(r.left)
                    if (total != record.size) return WizardAnswer(Status.BadArg.code, ByteArray(0))
                    val asm = (if (off == 0) ByteArray(total).also { assembling = it } else assembling)
                        ?: return WizardAnswer(Status.BadArg.code, ByteArray(0))
                    if (off + data.size > total) return WizardAnswer(Status.BadArg.code, ByteArray(0))
                    data.copyInto(asm, off)
                    assembledTotal = off + data.size
                    if (assembledTotal < total) return WizardAnswer(Status.Ok.code, ByteArray(0))
                    assembling = null
                    writes++
                    val changedRegion = asm[SettingsWizard.REGION_OFFSET] != record[SettingsWizard.REGION_OFFSET]
                    if (changedRegion && !remoteKeys) return WizardAnswer(Status.Refused.code, ByteArray(0))
                    val oldRegion = record[SettingsWizard.REGION_OFFSET]
                    asm.copyInto(record)
                    record[SettingsWizard.REGION_OFFSET] = oldRegion
                    WizardAnswer(Status.Ok.code, ByteArray(0))
                }
                else -> WizardAnswer(Status.UnknownType.code, ByteArray(0))
            }
        }
    }

    private fun record(callsign: String = "N0CALL", region: Int = 1) = ByteArray(300).also {
        callsign.toByteArray(Charsets.US_ASCII).copyInto(it)
        it[SettingsWizard.REGION_OFFSET] = region.toByte()
    }

    @Test fun loadPagesTheRecordThroughWindows() = runTest {
        val radio = FakeSettingsRadio(record("W1ABC", 4))
        val link = SettingsWizardLink(radio::exchange, window = 64)
        val s = link.load()
        assertEquals("W1ABC", s!!.callsign)
        assertEquals(4, s.region)
    }

    @Test fun saveWritesTheCallsignChunkedAndVerifiesTheReadBack() = runTest {
        val radio = FakeSettingsRadio(record("N0CALL", 1))
        val link = SettingsWizardLink(radio::exchange, window = 64)
        val result = link.save("w1abc", 1)
        assertTrue(result is WizardSaveResult.Saved)
        assertEquals("W1ABC", SettingsWizard.parseSettingsRecord(radio.record)!!.callsign)
        assertTrue(radio.writes >= 1)
    }

    /** L6: the wizard takes what the settings editor takes, and nothing else. */
    @Test fun saveRefusesACallTheEditorWouldRefuse() = runTest {
        for (bad in listOf("N0 CALL", "N0CALL!", "N0C\u00c4LL", "N0CALLN0CALL")) {
            val radio = FakeSettingsRadio(record("N0CALL", 1))
            val result = SettingsWizardLink(radio::exchange, window = 64).save(bad, 1)
            assertTrue(bad, result is WizardSaveResult.Refused)
            assertEquals(GeneralSettings.callsignProblem(bad) + " Nothing was written.", (result as WizardSaveResult.Refused).reason)
            assertEquals(0, radio.writes)
        }
        val radio = FakeSettingsRadio(record("N0CALL", 1))
        assertTrue(SettingsWizardLink(radio::exchange, window = 64).save("w1abc/p-7", 1) is WizardSaveResult.Saved)
    }

    @Test fun saveRefusesACallWhenTheRegionChangedWithoutRemoteKeys() = runTest {
        val radio = FakeSettingsRadio(record("N0CALL", 1))
        val link = SettingsWizardLink(radio::exchange, window = 64)
        val result = link.save("W1ABC", 4)
        assertTrue(result is WizardSaveResult.Refused)
        assertEquals("N0CALL", SettingsWizard.parseSettingsRecord(radio.record)!!.callsign)
        assertEquals(0, radio.writes)
    }

    @Test fun remoteKeysWriteKeepsTheOldRegion() = runTest {
        val radio = FakeSettingsRadio(record("N0CALL", 1), remoteKeys = true)
        val patched = SettingsWizard.patchSettingsRecord(record("N0CALL", 1), "W1ABC").also {
            it[SettingsWizard.REGION_OFFSET] = 4
        }
        var off = 0
        while (off < patched.size) {
            val end = minOf(patched.size, off + 64)
            val answer = radio.exchange(Msg.WRITE, Requests.writeRecord(SettingsWizard.WHAT_SETTINGS, 0, off, patched.size, patched.copyOfRange(off, end)))
            assertEquals(Status.Ok.code, answer.status)
            off = end
        }
        assertEquals("W1ABC", SettingsWizard.parseSettingsRecord(radio.record)!!.callsign)
        assertEquals(1, SettingsWizard.parseSettingsRecord(radio.record)!!.region)
        assertTrue(radio.writes >= 1)
    }

    @Test fun saveFailsWhenTheReadBackDiffers() = runTest {
        val radio = FakeSettingsRadio(record("N0CALL", 1))
        val corrupting: suspend (Int, ByteArray) -> WizardAnswer = { op, payload ->
            val answer = radio.exchange(op, payload)
            if (op == Msg.READ) {
                val patched = answer.data.copyOf()
                "XXXX".toByteArray(Charsets.US_ASCII).copyInto(patched, 2)
                WizardAnswer(answer.status, patched)
            } else answer
        }
        val link = SettingsWizardLink(corrupting, window = 64)
        val result = link.save("W1ABC", 1)
        assertTrue(result is WizardSaveResult.Failed)
    }

    @Test fun loadReturnsNullOnABadStatus() = runTest {
        val link = SettingsWizardLink({ _, _ -> WizardAnswer(Status.NotFound.code, ByteArray(0)) })
        assertNull(link.load())
    }

    @Test fun loadReturnsNullOnAnEmptyWindow() = runTest {
        var calls = 0
        val link = SettingsWizardLink({ op, _ ->
            calls++
            if (calls > 50) error("readRawRecord looped on an empty window")
            if (op == Msg.READ) WizardAnswer(Status.Ok.code, Writer().u16(300).toBytes())
            else WizardAnswer(Status.UnknownType.code, ByteArray(0))
        }, window = 64)
        assertNull(link.load())
    }
}
