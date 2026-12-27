// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.CatFrames
import dev.lodestone.companion.protocol.CatFrames.Opcode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatExchangeTest {
    @Test fun exactReplyCanArriveInFragments() = runTest {
        val exchange = CatExchange({ currentTime }) { _, _ -> true }
        val pending = async { exchange.exchange(CatFrames.encodeReadFreqMode(), Opcode.ReadFreqMode, 0) }
        runCurrent()
        val body = CatFrames.encodeFrequency(145_500_000L) + 8.toByte()
        exchange.onBytes(0, body.copyOfRange(0, 2))
        advanceTimeBy(150)
        exchange.onBytes(0, body.copyOfRange(2, 5))
        assertArrayEquals(body, (pending.await() as ExchangeResult.Reply).bytes)
    }

    @Test fun deadlineStartsAfterWriteAndLateBytesExtendDrain() = runTest {
        val writes = mutableListOf<Long>()
        val exchange = CatExchange({ currentTime }) { _, _ ->
            writes += currentTime
            if (writes.size == 1) delay(250)
            true
        }
        val pending = async { exchange.exchange(CatFrames.encodeTxStatus(), Opcode.TxStatus, 0) }
        advanceTimeBy(749)
        assertFalse(pending.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ExchangeResult.Failed, pending.await())
        val next = async { exchange.exchange(CatFrames.encodeRxStatus(), Opcode.RxStatus, 0) }
        advanceTimeBy(100)
        exchange.onBytes(0, byteArrayOf(0xFF.toByte()))
        advanceTimeBy(199)
        assertEquals(listOf(0L), writes)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(0L, 1050L), writes)
        assertEquals(1L, exchange.lateReplies)
        exchange.onBytes(0, byteArrayOf(9))
        assertArrayEquals(byteArrayOf(9), (next.await() as ExchangeResult.Reply).bytes)
    }

    @Test fun emptyAndShortRepliesAreDistinctAndPartialBytesAreForgotten() = runTest {
        val exchange = CatExchange({ currentTime }) { _, _ -> true }
        assertEquals(ExchangeResult.Empty, exchange.exchange(CatFrames.encodeVfoQuery(), Opcode.VfoQuery, 0))
        assertEquals(200L, currentTime)
        val short = async { exchange.exchange(CatFrames.encodeVfoQuery(), Opcode.VfoQuery, 0) }
        runCurrent()
        exchange.onBytes(0, byteArrayOf(1))
        assertEquals(ExchangeResult.Failed, short.await())
        assertEquals(400L, currentTime)
        exchange.onBytes(0, byteArrayOf(0))
        assertEquals(1L, exchange.unsolicitedBytes)
        val next = async { exchange.exchange(CatFrames.encodeVfoQuery(), Opcode.VfoQuery, 0) }
        runCurrent()
        exchange.onBytes(0, byteArrayOf(0, 0))
        assertArrayEquals(byteArrayOf(0, 0), (next.await() as ExchangeResult.Reply).bytes)
    }

    @Test fun lateReplyIsNotTheNextResult() = runTest {
        val writes = mutableListOf<Long>()
        val exchange = CatExchange({ currentTime }) { _, _ ->
            writes += currentTime
            true
        }
        val frame = CatFrames.encodeReadFreqMode()
        val first = async { exchange.exchange(frame, Opcode.ReadFreqMode, 0) }
        for (interval in listOf(100L, 150L, 150L)) {
            advanceTimeBy(interval)
            exchange.onBytes(0, byteArrayOf(0))
        }
        assertEquals(ExchangeResult.Failed, first.await())
        assertEquals(500L, currentTime)
        val next = async { exchange.exchange(frame, Opcode.ReadFreqMode, 0) }
        advanceTimeBy(100)
        exchange.onBytes(0, CatFrames.encodeFrequency(145_500_000) + 8.toByte())
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(0L, 800L), writes)
        val reply = CatFrames.encodeFrequency(146_520_000) + 8.toByte()
        exchange.onBytes(0, reply)
        assertArrayEquals(reply, (next.await() as ExchangeResult.Reply).bytes)
        assertEquals(1L, exchange.lateReplies)
    }

    @Test fun resetFailsPendingAndQueuedExchangesWithoutWritingStaleGeneration() = runTest {
        val writes = mutableListOf<Long>()
        val exchange = CatExchange({ currentTime }) { _, generation -> writes.add(generation); true }
        val first = async { exchange.exchange(CatFrames.encodeReadFreqMode(), Opcode.ReadFreqMode, 0) }
        val queued = async { exchange.exchange(CatFrames.encodeReadFreqMode(), Opcode.ReadFreqMode, 0) }
        runCurrent()
        exchange.onBytes(0, byteArrayOf(1, 2))
        exchange.reset(1)
        assertEquals(ExchangeResult.Failed, first.await())
        assertEquals(ExchangeResult.Failed, queued.await())
        val valid = async { exchange.exchange(CatFrames.encodeVfoQuery(), Opcode.VfoQuery, 1) }
        runCurrent()
        exchange.onBytes(0, byteArrayOf(1, 0))
        exchange.onBytes(1, byteArrayOf(0, 0))
        assertArrayEquals(byteArrayOf(0, 0), (valid.await() as ExchangeResult.Reply).bytes)
        assertEquals(listOf(0L, 1L), writes)
    }

    @Test fun writeFailureReturnsFailureAndAllowsNextExchange() = runTest {
        var throwOnWrite = true
        val exchange = CatExchange({ currentTime }) { _, _ ->
            if (throwOnWrite) throw SecurityException("Permission revoked")
            true
        }
        val frame = CatFrames.encodeTxStatus()
        assertEquals(ExchangeResult.Failed, exchange.exchange(frame, Opcode.TxStatus, 0))
        throwOnWrite = false
        val next = async { exchange.exchange(frame, Opcode.TxStatus, 0) }
        advanceTimeBy(200)
        runCurrent()
        exchange.onBytes(0, byteArrayOf(0xFF.toByte()))
        assertArrayEquals(byteArrayOf(0xFF.toByte()), (next.await() as ExchangeResult.Reply).bytes)
    }

    @Test fun frameCodecValidatesBcdAndExcludesPtt() {
        val frame = CatFrames.encodeSetFreq(408_000_000)
        assertArrayEquals(byteArrayOf(0x40, 0x80.toByte(), 0, 0, 1), frame)
        assertEquals(408_000_000L, CatFrames.decodeFrequency(frame))
        assertEquals(Opcode.SetFreq, CatFrames.requestOpcode(frame))
        val bcdContainsPttByte = CatFrames.encodeSetFreq(145_500_080)
        assertEquals(8.toByte(), bcdContainsPttByte[3])
        assertEquals(Opcode.SetFreq, CatFrames.requestOpcode(bcdContainsPttByte))
        assertNull(CatFrames.decodeFrequency(byteArrayOf(0xFA.toByte(), 0, 0, 0)))
        assertNull(CatFrames.requestOpcode(byteArrayOf(0, 0, 0, 0, 8)))
        assertNull(CatFrames.requestOpcode(byteArrayOf(0, 0, 0, 0, 0x88.toByte())))
        assertNull(CatFrames.requestOpcode(byteArrayOf(0, 0x56, 0, 0, 0xBB.toByte())))
    }
}
