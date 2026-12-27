// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.calls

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

/** The real file store for recent call clips on a temp directory (Robolectric supplies org.json). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RecentCallStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val callsDir by lazy { tmp.newFolder("recent-calls") }
    private fun dir() = callsDir
    private fun store() = FileRecentCallStore(dir())
    private fun r(id: String, startMs: Long = 1000L, durationMs: Long = 5000L, slot: String = "1", frequencyHz: Long = 146520000L, label: String = "Test", bytes: Int = 64) =
        RecentCall(id, startMs, durationMs, slot, frequencyHz, label, bytes)
    private fun aside() = dir().listFiles { f -> f.name.contains(".corrupt-") }!!.toList()

    @Test fun roundTripKeepsEveryField() = runBlocking {
        val full = RecentCall("a", 1_700_000_000_000L, 10000L, "2", 146520000L, "Full Test", 256)
        store().add(full, listOf(ByteArray(8), ByteArray(8)))
        assertEquals(listOf(full), store().list())
        
        val bare = r("b", 2000L, 3000L, "3", 146530000L, "Bare", 128)
        store().add(bare, listOf(ByteArray(8)))
        assertEquals(listOf(bare, full).sortedByDescending { it.startMs }, store().list())
    }

    @Test fun listIsNewestFirst() = runBlocking {
        val s = store()
        s.add(r("old", 1000L), listOf(ByteArray(8)))
        s.add(r("new", 3000L), listOf(ByteArray(8)))
        s.add(r("mid", 2000L), listOf(ByteArray(8)))
        assertEquals(listOf("new", "mid", "old"), s.list().map { it.id })
    }

    @Test fun evictsOldestOverMaxBytes() = runBlocking {
        val s = FileRecentCallStore(dir(), 16) // Two eight-byte frames fit exactly.
        s.add(r("call1", 1000L, 1000L, "1", 146520000L, "Call1", 16), listOf(ByteArray(8), ByteArray(8)))
        s.add(r("call2", 2000L, 1000L, "2", 146520000L, "Call2", 16), listOf(ByteArray(8), ByteArray(8)))
        s.add(r("call3", 3000L, 1000L, "3", 146520000L, "Call3", 16), listOf(ByteArray(8), ByteArray(8)))
        
        // Should only have the newest call that fits within the byte limit
        val remaining = s.list()
        assertEquals(1, remaining.size)
        assertEquals("call3", remaining[0].id)
    }

    @Test fun keepsAllClipsThatFitAndIgnoresAnOversizedArrival() = runBlocking {
        val s = FileRecentCallStore(dir(), 16)
        for (i in 1..3) s.add(r("call$i", i.toLong()), listOf(ByteArray(8)))
        s.add(r("late", 0L), listOf(ByteArray(8)))
        s.add(r("big", 4L), List(3) { ByteArray(8) })
        assertEquals(listOf("call3", "call2"), s.list().map { it.id })
        assertEquals(setOf("call3.c2", "call2.c2"), dir().listFiles()!!.map { it.name }.filter { it.endsWith(".c2") }.toSet())
    }

    @Test fun deleteAndClear() = runBlocking {
        val s = store()
        s.add(r("1"), listOf(ByteArray(8)))
        s.add(r("2"), listOf(ByteArray(8)))
        assertEquals(2, s.list().size)
        
        s.delete("1")
        assertEquals(1, s.list().size)
        assertEquals("2", s.list()[0].id)
        
        s.clear()
        assertTrue(s.list().isEmpty())
    }

    @Test fun corruptIndexMovedAside() = runBlocking {
        val indexFile = File(dir(), "recent-call-index.json")
        indexFile.writeText("{ this is not json")
        val s = store()
        assertTrue(s.list().isEmpty())
        assertEquals(1, aside().size)
        assertEquals("{ this is not json", aside()[0].readText())
        
        s.add(r("new"), listOf(ByteArray(8)))
        assertEquals(listOf("new"), s.list().map { it.id })
        assertEquals("{ this is not json", aside()[0].readText())
    }

    @Test fun truncatedClipSkipped() = runBlocking {
        val s = store()
        s.add(r("ok"), listOf(ByteArray(8)))
        
        // Truncate the clip file
        val clipFile = File(dir(), "ok.c2")
        clipFile.writeBytes(ByteArray(4)) // Truncated, should be 8 bytes
        
        // Should return null for truncated clip
        assertNull(s.read("ok"))
        assertEquals(1, aside().size)
        assertTrue(aside()[0].name.startsWith("ok.c2.corrupt-"))
    }

    @Test fun oddLengthClipRejected() = runBlocking {
        val s = store()
        
        // This should throw an exception because frame is not 8 bytes
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { s.add(r("bad"), listOf(ByteArray(4))) }
        }
        
        // Should not have added the call
        assertTrue(s.list().isEmpty())
        assertFalse(File(dir(), "bad.c2").exists())
        assertFalse(File(dir(), "bad.c2.tmp").exists())
        assertFalse(File(dir(), "recent-call-index.json").exists())
    }

    @Test fun unreadableIndexRefusesToSaveInsteadOfOverwriting() = runBlocking {
        val indexFile = File(dir(), "recent-call-index.json")
        // Create a directory where the index file should be
        assertTrue(indexFile.mkdir())
        
        val s = store()
        assertThrows(java.io.IOException::class.java) { 
            runBlocking { s.add(r("test"), listOf(ByteArray(8))) }
        }
        
        assertTrue(indexFile.isDirectory)
        assertTrue(s.list().isEmpty())
    }

    @Test fun readReturnsNullForMissingClip() = runBlocking {
        val s = store()
        assertNull(s.read("nonexistent"))
    }

    @Test fun concurrentAddsAreAllKept() = runBlocking {
        val s = store()
        (0 until 20).map { i -> 
            async(kotlinx.coroutines.Dispatchers.IO) { 
                s.add(r("id$i", i.toLong()), listOf(ByteArray(8))) 
            } 
        }.awaitAll()
        
        assertEquals(20, s.list().size)
        assertEquals(20, s.list().map { it.id }.toSet().size)
    }

    @Test fun deleteAlsoRemovesClipFile() = runBlocking {
        val s = store()
        s.add(r("test"), listOf(ByteArray(8)))
        assertTrue(File(dir(), "test.c2").exists())
        
        s.delete("test")
        assertFalse(File(dir(), "test.c2").exists())
        assertTrue(s.list().isEmpty())
    }

    @Test fun clearRemovesAllFiles() = runBlocking {
        val s = store()
        s.add(r("test1"), listOf(ByteArray(8)))
        s.add(r("test2"), listOf(ByteArray(8)))
        
        val indexFile = File(dir(), "recent-call-index.json")
        val clipFile1 = File(dir(), "test1.c2")
        val clipFile2 = File(dir(), "test2.c2")
        
        assertTrue(indexFile.exists())
        assertTrue(clipFile1.exists())
        assertTrue(clipFile2.exists())
        
        s.clear()
        
        assertFalse(indexFile.exists())
        assertFalse(clipFile1.exists())
        assertFalse(clipFile2.exists())
        assertTrue(s.list().isEmpty())
    }

    @Test fun zeroLengthIndexIsKeptAside() = runBlocking {
        val indexFile = File(dir(), "recent-call-index.json")
        indexFile.writeText("")
        store().add(r("new"), listOf(ByteArray(8)))
        assertEquals(1, aside().size)
    }

    @Test fun writeLeavesNoTempFile() = runBlocking {
        store().add(r("test"), listOf(ByteArray(8)))
        assertFalse(File(dir(), "recent-call-index.json.tmp").exists())
        assertTrue(File(dir(), "recent-call-index.json").readText().startsWith("["))
    }

    @Test fun staleTempFilesAreSweptOnWrite() = runBlocking {
        val s = store()
        s.add(r("ok"), listOf(ByteArray(8)))
        File(dir(), "recent-call-index.json.tmp").writeText("partial index")
        File(dir(), "leftover.c2.tmp").writeBytes(ByteArray(8))

        s.add(r("next", 2000L), listOf(ByteArray(8)))

        assertFalse(File(dir(), "recent-call-index.json.tmp").exists())
        assertFalse(File(dir(), "leftover.c2.tmp").exists())
        assertEquals(listOf("next", "ok"), s.list().map { it.id })
    }

    @Test fun listDropsEntriesWhoseClipFileIsMissing() = runBlocking {
        val s = store()
        s.add(r("old", 1000L), listOf(ByteArray(8)))
        s.add(r("new", 2000L), listOf(ByteArray(8)))
        File(dir(), "old.c2").delete()

        assertEquals(listOf("new"), s.list().map { it.id })
    }

    @Test fun readDuringDeleteDoesNotThrow() = runBlocking {
    val s = store()
    val ids = (0 until 200).map { i -> "c$i" }
    ids.forEachIndexed { i, id -> s.add(r(id, i.toLong()), listOf(ByteArray(8))) }
    val failures = mutableListOf<Throwable>()
    val jobs = ids.flatMap { id ->
        listOf(
            async(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { s.read(id) }.onFailure { failures.add(it) }
            },
            async(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { s.delete(id) }.onFailure { failures.add(it) }
            },
        )
    }
    jobs.awaitAll()
    assertEquals("unexpected failures: $failures", 0, failures.size)
}

    @Test fun missingClipFileStillCountsAgainstCapacity() = runBlocking {
    val s = FileRecentCallStore(dir(), 16)
    s.add(r("old", 1000L, 8), listOf(ByteArray(8)))
    s.add(r("mid", 2000L, 8), listOf(ByteArray(8)))
    File(dir(), "old.c2").delete()

    s.add(r("new", 3000L, 8), listOf(ByteArray(8)))

    assertEquals(listOf("new", "mid"), s.list().map { it.id })
    assertFalse(File(dir(), "old.c2").exists())
}

    @Test fun incompleteClipRemovedFromIndexAfterRead() = runBlocking {
    val s = store()
    s.add(r("ok"), listOf(ByteArray(8)))
    File(dir(), "ok.c2").writeBytes(ByteArray(4))

    assertNull(s.read("ok"))

    assertTrue(s.list().isEmpty())
    assertEquals(1, aside().size)
}


    @Test fun corruptIndexOrphanClipsAreCleared() = runBlocking {
        val s = FileRecentCallStore(dir(), 64)
        s.add(r("a"), listOf(ByteArray(8)))
        s.add(r("b"), listOf(ByteArray(8)))
        File(dir(), "recent-call-index.json").writeText("{ not json")

        s.add(r("new"), listOf(ByteArray(8)))

        val clips = dir().listFiles()!!.filter { it.name.endsWith(".c2") }.map { it.name }
        assertEquals(listOf("new.c2"), clips)
    }

    @Test fun indexEntryWithPathInIdIsDroppedNotFollowed() = runBlocking {
        val outside = File(tmp.root, "escaped.c2")
        outside.writeBytes(ByteArray(8))
        File(dir(), "recent-call-index.json").writeText(
            """[{"id":"../escaped","startMs":1,"durationMs":1,"slot":"1","frequencyHz":1,"label":"x","bytes":8},""" +
                """{"id":"ok","startMs":2,"durationMs":1,"slot":"1","frequencyHz":1,"label":"y","bytes":8}]""",
        )

        val s = FileRecentCallStore(dir(), 16)
        s.add(r("new", 3L, 8), listOf(ByteArray(8)))

        assertTrue(outside.exists())
        assertFalse(s.list().any { it.id == "../escaped" })
    }

    @Test fun validIdHoldingCorruptDashIsSweptAndCleared() = runBlocking {
        val s = store()
        // A call id may itself contain ".corrupt-" (isSafeId allows it). Its clip and its
        // interrupted temp file must be treated as this call's files, not as quarantine.
        s.add(r("a.corrupt-1", 1000L), listOf(ByteArray(8)))
        File(dir(), "a.corrupt-1.c2.tmp").writeBytes(ByteArray(8))
        assertTrue(File(dir(), "a.corrupt-1.c2").exists())
        assertTrue(File(dir(), "a.corrupt-1.c2.tmp").exists())

        // A damaged index means nothing is known: the sweep must take the clip and the temp.
        File(dir(), "recent-call-index.json").writeText("not json")
        File(dir(), "recent-call-index.json").readText()
        s.clear()

        assertFalse(File(dir(), "a.corrupt-1.c2").exists())
        assertFalse(File(dir(), "a.corrupt-1.c2.tmp").exists())
        assertTrue(s.list().isEmpty())
    }
}
