// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.CatFrames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ExchangeResult {
    data class Reply(val bytes: ByteArray) : ExchangeResult
    data object Empty : ExchangeResult
    data object Failed : ExchangeResult
}

/** One raw CAT exchange per transport generation. Incoming notifications never block. */
class CatExchange(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val writer: suspend (ByteArray, Long) -> Boolean,
) {
    private class Pending(val opcode: CatFrames.Opcode) {
        val bytes = ByteArray(opcode.replyLength)
        var count = 0
        var overflow = false
        var lastByte: Long? = null
        var writtenAt: Long? = null
        var quietEnded = false
    }

    private val exchangeMutex = Mutex()
    private val lock = Any()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private var generation = 0L
    private var pending: Pending? = null
    private var drainSince: Long? = null

    @Volatile var lateReplies = 0L
        private set
    @Volatile var unsolicitedBytes = 0L
        private set

    fun reset(generation: Long) = synchronized(lock) {
        this.generation = generation
        pending = null
        drainSince = null
        changed.trySend(Unit)
        Unit
    }

    fun onBytes(generation: Long, bytes: ByteArray) = synchronized(lock) {
        if (generation != this.generation || bytes.isEmpty()) return@synchronized
        val reply = pending
        if (reply != null) {
            val now = clockMs()
            val start = reply.writtenAt
            val last = reply.lastByte
            if (reply.count == reply.bytes.size || reply.quietEnded) {
                unsolicitedBytes += bytes.size
            } else if ((last != null && now - last >= QUIET_MS) ||
                (last == null && start != null && reply.opcode.allowsEmpty && now - start >= QUIET_MS)
            ) {
                reply.quietEnded = true
                unsolicitedBytes += bytes.size
            } else if (start != null && now - start >= DEADLINE_MS) {
                pending = null
                drainSince = now
            } else {
                val length = minOf(bytes.size, reply.bytes.size - reply.count)
                bytes.copyInto(reply.bytes, reply.count, endIndex = length)
                reply.count += length
                if (length != bytes.size) reply.overflow = true
                reply.lastByte = now
            }
        } else if (drainSince != null) {
            drainSince = clockMs()
        } else {
            unsolicitedBytes += bytes.size
        }
        changed.trySend(Unit)
        Unit
    }

    suspend fun exchange(request: ByteArray, expect: CatFrames.Opcode, generation: Long): ExchangeResult {
        val frame = request.copyOf()
        if (CatFrames.requestOpcode(frame) != expect) return ExchangeResult.Failed
        return exchangeMutex.withLock {
            val reply = awaitQuiet(generation, expect) ?: return@withLock ExchangeResult.Failed
            var drain = true
            try {
                if (!writer(frame, generation)) {
                    drain = false
                    return@withLock ExchangeResult.Failed
                }
                val writtenAt = synchronized(lock) { clockMs().also { reply.writtenAt = it } }
                val result = waitForReply(reply, writtenAt) ?: return@withLock ExchangeResult.Failed
                drain = false
                result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ExchangeResult.Failed
            } finally {
                synchronized(lock) {
                    if (pending === reply) {
                        pending = null
                        if (drain) drainSince = clockMs()
                    }
                }
            }
        }
    }

    private suspend fun awaitQuiet(generation: Long, expect: CatFrames.Opcode): Pending? {
        while (true) {
            val wait = synchronized(lock) {
                if (generation != this.generation) return null
                val since = drainSince
                if (since == null || clockMs() - since >= QUIET_MS) {
                    if (since != null) lateReplies++
                    drainSince = null
                    return Pending(expect).also { pending = it }
                }
                QUIET_MS - (clockMs() - since)
            }
            withTimeoutOrNull(wait) { changed.receive() }
        }
    }

    private suspend fun waitForReply(reply: Pending, writtenAt: Long): ExchangeResult? {
        while (true) {
            val wait = synchronized(lock) {
                if (pending !== reply) return ExchangeResult.Failed
                if (reply.overflow) return null
                if (reply.count == reply.bytes.size) return ExchangeResult.Reply(reply.bytes)
                val now = clockMs()
                val deadlineLeft = DEADLINE_MS - (now - writtenAt)
                if (deadlineLeft <= 0) return null
                val quietLeft = QUIET_MS - (now - maxOf(writtenAt, reply.lastByte ?: writtenAt))
                if (reply.count > 0 && quietLeft <= 0) return ExchangeResult.Failed
                if (reply.count == 0 && reply.opcode.allowsEmpty && quietLeft <= 0) return ExchangeResult.Empty
                if (reply.count > 0 || reply.opcode.allowsEmpty) minOf(deadlineLeft, quietLeft) else deadlineLeft
            }
            withTimeoutOrNull(wait) { changed.receive() }
        }
    }

    private companion object {
        const val QUIET_MS = 200L
        const val DEADLINE_MS = 500L
    }
}
