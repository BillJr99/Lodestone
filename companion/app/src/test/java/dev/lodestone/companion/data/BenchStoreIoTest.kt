// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The stored bench session must survive a new store (an app kill), and clear must forget it. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class BenchStoreIoTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun marks_notes_and_readbacks_survive_a_new_store() {
        val key = "radio-a"
        val cases = mapOf(
            "B01" to BenchCaseState(mark = BenchMark.Pass, seconds = 5L, evidence = "ok", note = "first", before = "fw=1", after = "fw=2"),
            "R01" to BenchCaseState(mark = BenchMark.Unknown, note = "undecided"),
        )
        val telemetry = RecoveryTelemetry(board = "V2", uid = "0011223344556677")
        val json = persistBench(42L, "half done", telemetry, BluetoothThroughput("100", "10"), cases)
        val io = PrefsBenchStoreIo(context)
        io.clear(key)
        assertEquals(true, io.save(key, json))

        // A second store over the same phone storage stands in for a killed and reopened app.
        val reopened = PrefsBenchStoreIo(context).load(key)
        assertNotNull(reopened)
        val loaded = loadPersistedBench(reopened!!)
        assertNotNull(loaded)
        assertEquals(42L, loaded!!.elapsed)
        assertEquals("half done", loaded.note)
        assertEquals(BenchMark.Pass, loaded.cases["B01"]?.mark)
        assertEquals("first", loaded.cases["B01"]?.note)
        assertEquals("fw=1", loaded.cases["B01"]?.before)
        assertEquals("fw=2", loaded.cases["B01"]?.after)
        assertEquals("undecided", loaded.cases["R01"]?.note)
        assertEquals("V2", loaded.telemetry.board)
        assertEquals("100", loaded.throughput.bytes)
    }

    @Test
    fun clear_forgets_one_radio_without_touching_another() {
        val a = PrefsBenchStoreIo(context)
        a.save("radio-a", persistBench(1L, "a", RecoveryTelemetry(), BluetoothThroughput(), emptyMap()))
        a.save("radio-b", persistBench(2L, "b", RecoveryTelemetry(), BluetoothThroughput(), emptyMap()))
        a.clear("radio-a")
        assertNull(a.load("radio-a"))
        assertNotNull(a.load("radio-b"))
    }

    @Test
    fun a_broken_document_does_not_load() {
        assertNull(loadPersistedBench("not json"))
        assertNull(loadPersistedBench("{\"v\":2}"))
    }
}
