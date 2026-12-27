// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The real file store on a temp directory (Robolectric supplies org.json). Calls are N0TEST-style: never issuable. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FileContactLogStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.root, "contact-log.json")
    private fun store() = FileContactLogStore(file())
    private fun c(id: String, ms: Long = 1000L, mhz: Double = 146.52) = Contact(id, "N0TEST", ms, mhz, "FM")
    private fun aside() = tmp.root.listFiles { f -> f.name.startsWith("contact-log.json.corrupt-") }!!.toList()

    @Test fun roundTripKeepsEveryField() = runBlocking {
        val full = Contact("a", "N0TEST", 1_700_000_000_000L, 146.52125, "USB", "59", "57", "Pat", "hello", 40.0, -75.0, 39.9, -75.1)
        store().add(full)
        assertEquals(listOf(full), store().loadAll())
        val bare = c("b", 2000L)
        store().add(bare)
        assertEquals(listOf(bare, full).sortedByDescending { it.epochMs }, store().loadAll())
    }

    @Test fun loadAllIsNewestFirstEvenWhenAddedOutOfOrder() = runBlocking {
        val s = store()
        s.add(c("old", 1000L)); s.add(c("new", 3000L)); s.add(c("mid", 2000L))
        assertEquals(listOf("new", "mid", "old"), s.loadAll().map { it.id })
    }

    @Test fun updateAndDeleteById() = runBlocking {
        val s = store()
        s.add(c("1")); s.add(c("2", 2000L))
        s.update(c("1").copy(callsign = "N0DEMO"))
        assertEquals("N0DEMO", s.loadAll().single { it.id == "1" }.callsign)
        s.delete("1")
        assertEquals(listOf("2"), s.loadAll().map { it.id })
        s.clear()
        assertTrue(s.loadAll().isEmpty())
    }

    @Test fun corruptFileIsKeptAsideAndNotOverwritten() = runBlocking {
        file().writeText("{ this is not json")
        val s = store()
        assertTrue(s.loadAll().isEmpty())
        assertEquals(1, aside().size)
        assertEquals("{ this is not json", aside()[0].readText())
        s.add(c("new"))
        assertEquals(listOf("new"), s.loadAll().map { it.id })
        assertEquals("{ this is not json", aside()[0].readText())
    }

    @Test fun zeroLengthFileIsKeptAside() = runBlocking {
        file().writeText("")
        store().add(c("x"))
        assertEquals(1, aside().size)
    }

    @Test fun oneBadElementIsSkippedNotTheWholeLog() = runBlocking {
        file().writeText("[{\"id\":\"ok\",\"callsign\":\"N0TEST\",\"epochMs\":5,\"freqMhz\":146.52,\"mode\":\"FM\"}, 7, {\"callsign\":\"noid\"}]")
        assertEquals(listOf("ok"), store().loadAll().map { it.id })
        assertTrue(aside().isEmpty())
    }

    @Test fun skippedElementIsKeptInACorruptCopyBeforeTheNextWrite() = runBlocking {
        val text = "[{\"id\":\"ok\",\"callsign\":\"N0TEST\",\"epochMs\":5,\"freqMhz\":146.52,\"mode\":\"FM\"}, 7]"
        file().writeText(text)
        val s = store()
        s.loadAll()
        assertTrue("a plain read must not copy", aside().isEmpty())
        s.add(c("new", 9))
        assertEquals(setOf("ok", "new"), s.loadAll().map { it.id }.toSet())
        assertEquals(text, aside().single().readText())
    }

    @Test fun unreadableLogRefusesToSaveInsteadOfOverwriting() {
        // A directory where the file should be: exists, but cannot be read as text (an I/O error, not corruption).
        assertTrue(file().mkdir())
        val s = store()
        assertThrows(java.io.IOException::class.java) { runBlocking { s.add(c("lost")) } }
        assertTrue(file().isDirectory)
        assertTrue(aside().isEmpty())
    }

    @Test fun writeLeavesNoTempFile() = runBlocking {
        store().add(c("1"))
        assertFalse(File(tmp.root, "contact-log.json.tmp").exists())
        assertTrue(file().readText().startsWith("["))
    }

    @Test fun concurrentAddsAreAllKept() = runBlocking {
        val s = store()
        (0 until 50).map { i -> async(kotlinx.coroutines.Dispatchers.IO) { s.add(c("id$i", i.toLong())) } }.awaitAll()
        assertEquals(50, s.loadAll().size)
        assertEquals(50, s.loadAll().map { it.id }.toSet().size)
    }

    @Test fun capDropsTheOldestByTimeNotByInsertion() = runBlocking {
        val s = store()
        file().writeText((0 until 2000).joinToString(",", "[", "]") { i ->
            "{\"id\":\"$i\",\"callsign\":\"N0TEST\",\"epochMs\":${10_000L + i},\"freqMhz\":146.52,\"mode\":\"FM\"}"
        })
        s.add(c("backdated", 5L))
        val all = s.loadAll()
        assertEquals(2000, all.size)
        assertNull(all.firstOrNull { it.id == "backdated" })
        assertEquals("1999", all[0].id)
    }

    @Test fun nonFiniteOrAbsurdFrequencyIsRejectedByBothStores() {
        for (bad in listOf(Double.POSITIVE_INFINITY, Double.NaN, 0.0, -1.0, 1e300)) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store().add(c("x", mhz = bad)) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { MemoryContactLogStore().add(c("x", mhz = bad)) } }
        }
        assertFalse(file().exists())
    }

    @Test fun memoryStoreSeededBeforePublishing() = runBlocking {
        val s = MemoryContactLogStore(listOf(c("a", 1L), c("b", 2L)))
        assertEquals(listOf("b", "a"), s.loadAll().map { it.id })
    }

    @Test fun validContactFreqBounds() {
        assertTrue(validContactFreq(146.52))
        assertTrue(validContactFreq(MIN_CONTACT_MHZ))
        assertFalse(validContactFreq(0.1))
        assertFalse(validContactFreq(MAX_CONTACT_MHZ + 1))
        assertFalse(validContactFreq(Double.NaN))
    }
}
