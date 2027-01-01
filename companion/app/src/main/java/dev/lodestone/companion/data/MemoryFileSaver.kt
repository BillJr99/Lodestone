// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.ContentResolver
import android.net.Uri
import java.io.File

/**
 * The in-place save of an open memory file: the old bytes are backed up, the new bytes are staged in the cache,
 * the write goes through [Io], and a write that opened but failed rolls the file back. A file that could not be
 * opened was never touched, so the original stays intact and no rollback is attempted. Without a backup and a
 * staged copy nothing is written.
 */
class MemoryFileSaver(private val io: Io, private val backupDir: File, private val cacheDir: File) {
    /** The outcome of one write. [NOT_OPENED] means the file was never touched. */
    enum class Write { WROTE, NOT_OPENED, FAILED }
    enum class Result { SAVED, RESTORED, UNRECOVERED, UNCHANGED }

    interface Io {
        fun read(uri: Uri): ByteArray?
        fun write(uri: Uri, bytes: ByteArray): Write
    }

    fun save(uri: Uri, name: String, old: ByteArray, bytes: ByteArray): Result {
        val tmp = File(cacheDir, "memory-save-${System.currentTimeMillis()}.tmp")
        return try {
            // Full or missing storage: stop before the file is opened, so it stays as it was.
            val staged = runCatching {
                backupDir.mkdirs()
                File(backupDir, "$name-${System.currentTimeMillis()}.txt").writeBytes(old)
                tmp.writeBytes(bytes)
                tmp.readBytes()
            }.getOrNull() ?: return Result.UNCHANGED
            when (io.write(uri, staged)) {
                Write.WROTE -> Result.SAVED
                Write.NOT_OPENED -> Result.UNCHANGED
                Write.FAILED -> if (io.write(uri, old) == Write.WROTE) Result.RESTORED else Result.UNRECOVERED
            }
        } finally {
            tmp.delete()
        }
    }
}

/** The phone's [ContentResolver] as a [MemoryFileSaver.Io]. */
class ContentResolverMemoryFileIo(private val resolver: ContentResolver) : MemoryFileSaver.Io {
    override fun read(uri: Uri): ByteArray? =
        runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()

    override fun write(uri: Uri, bytes: ByteArray): MemoryFileSaver.Write {
        val out = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull() ?: return MemoryFileSaver.Write.NOT_OPENED
        return runCatching { out.use { it.write(bytes) } }
            .let { if (it.isSuccess) MemoryFileSaver.Write.WROTE else MemoryFileSaver.Write.FAILED }
    }
}
