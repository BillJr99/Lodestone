// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The in-place memory-file save: the backup, the rollback after a write that opened and failed, and the intact
 * original when the file could not be opened. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MemoryFileSaverTest {
    @get:Rule val tmp = TemporaryFolder()

    private val uri = Uri.parse("file:///memory.txt")
    private val old = "old".toByteArray(Charsets.UTF_8)
    private val bytes = "new".toByteArray(Charsets.UTF_8)

    private inner class FakeIo(private val result: () -> MemoryFileSaver.Write) : MemoryFileSaver.Io {
        val writes = mutableListOf<String>()
        override fun read(uri: Uri) = old
        override fun write(uri: Uri, bytes: ByteArray): MemoryFileSaver.Write {
            writes.add(String(bytes, Charsets.UTF_8))
            return result()
        }
    }

    private fun saver(io: FakeIo) = MemoryFileSaver(io, File(tmp.root, "memory-backups"), tmp.root)

    private fun backup() = File(tmp.root, "memory-backups").listFiles()!!.single().readText()

    @Test fun aGoodWriteSavesAndLeavesNoTempFile() {
        val io = FakeIo { MemoryFileSaver.Write.WROTE }
        assertEquals(MemoryFileSaver.Result.SAVED, saver(io).save(uri, "memory.txt", old, bytes))
        assertEquals(listOf("new"), io.writes)
        assertTrue(tmp.root.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
        assertEquals("old", backup())
    }

    @Test fun aFailedWriteIsRolledBackAndTheBackupKeepsTheOldBytes() {
        val io = FakeIo { MemoryFileSaver.Write.FAILED }
        assertEquals(MemoryFileSaver.Result.UNRECOVERED, saver(io).save(uri, "memory.txt", old, bytes))
        assertEquals(listOf("new", "old"), io.writes)
        assertEquals("old", backup())
    }

    @Test fun aWriteThatOpensAndFailsOnceIsRestored() {
        val calls = intArrayOf(0)
        val io = FakeIo { if (calls[0]++ == 0) MemoryFileSaver.Write.FAILED else MemoryFileSaver.Write.WROTE }
        assertEquals(MemoryFileSaver.Result.RESTORED, saver(io).save(uri, "memory.txt", old, bytes))
        assertEquals(listOf("new", "old"), io.writes)
    }

    @Test fun aWriteThatNeverOpenedLeavesTheOriginalIntactAndNoRollback() {
        val io = FakeIo { MemoryFileSaver.Write.NOT_OPENED }
        assertEquals(MemoryFileSaver.Result.UNCHANGED, saver(io).save(uri, "memory.txt", old, bytes))
        assertEquals(listOf("new"), io.writes)
        assertEquals("old", backup())
    }

    @Test fun aBackupThatCannotBeWrittenLeavesTheFileUntouched() {
        val io = FakeIo { MemoryFileSaver.Write.WROTE }
        val notAFolder = tmp.newFile("memory-backups")
        assertEquals(
            MemoryFileSaver.Result.UNCHANGED,
            MemoryFileSaver(io, notAFolder, tmp.root).save(uri, "memory.txt", old, bytes),
        )
        assertEquals(emptyList<String>(), io.writes)
    }

    @Test fun aStagedCopyThatCannotBeWrittenLeavesTheFileUntouched() {
        val io = FakeIo { MemoryFileSaver.Write.WROTE }
        val missing = File(tmp.root, "no-such-folder")
        assertEquals(
            MemoryFileSaver.Result.UNCHANGED,
            MemoryFileSaver(io, File(tmp.root, "memory-backups"), missing).save(uri, "memory.txt", old, bytes),
        )
        assertEquals(emptyList<String>(), io.writes)
    }
}
