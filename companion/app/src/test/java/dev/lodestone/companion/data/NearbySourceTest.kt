// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NearbySourceTest {
    private val initial = Instant.parse("2026-12-06T14:00:00Z")

    private class Ledger(var now: Instant) {
        var retryAt: Instant = Instant.EPOCH

        fun source(transport: () -> NearbySourceResponse) = NearbySource(
            now = { now },
            nextAttempt = { retryAt },
            saveNextAttempt = { retryAt = it; true },
            transport = transport,
        )
    }

    private fun listing(
        id: Int = 1,
        city: String = "Example, PA",
        lat: Double = 40.0,
        lon: Double = -75.0,
        restriction: String = "",
        decode: String = "94.8",
        offset: Int = -600_000,
    ) = """{"id":$id,"city":"$city","latitude":$lat,"longitude":$lon,"callsign":"EXAMPLE",
        "mode":"FM","encode":"118.8","decode":"$decode","frequency":146985000,"offset":$offset,
        "operational":1,"restriction":"$restriction"}"""

    private fun snapshot(vararg rows: String) =
        NearbySourceResponse(200, body = rows.joinToString(",", "[", "]").toByteArray())

    @Test
    fun projectsExactHzAndDirectionWithoutInventingAccessOrMissingTone() = runBlocking {
        val source = Ledger(initial).source {
            snapshot(listing(), listing(id = 2, restriction = "CLOSED", decode = ""),
                listing(id = 3, restriction = " open ", offset = 600_000))
        }
        val result = source.fetchOnTap() as NearbyFetchResult.Success
        assertEquals(initial, result.fetchedAt)
        assertEquals(3, result.rows.size)
        val first = result.rows[0]
        assertEquals("146.985", first.rxMhz)
        assertEquals("146.385", first.txMhz)
        assertEquals("94.8", first.rxTone)
        assertEquals("118.8", first.txTone)
        assertEquals("", first.access)
        assertEquals("restricted", result.rows[1].access)
        assertEquals("", result.rows[1].rxTone)
        assertEquals("open", result.rows[2].access)
        assertEquals("147.585", result.rows[2].txMhz)
    }

    @Test
    fun demandsStateSuffixAndCoordinateMatch() = runBlocking {
        val source = Ledger(initial).source {
            snapshot(listing(), listing(id = 2, city = "Example, ON"),
                listing(id = 3, city = "Example, PA", lon = 1.0),
                listing(id = 4, city = "Example", lat = 40.0))
        }
        val result = source.fetchOnTap() as NearbyFetchResult.Success
        assertEquals(listOf("1"), result.rows.map { it.sourceId })
    }

    @Test
    fun reservesAttemptBeforeFailureAndHonorsLongerRetryAfterAcrossInstances() = runBlocking {
        val ledger = Ledger(initial)
        var requests = 0
        val first = ledger.source { requests++; NearbySourceResponse(429, retryAfter = "172800") }
        val second = ledger.source { requests++; snapshot(listing()) }
        assertEquals(NearbyFetchResult.Failed, first.fetchOnTap())
        val retryAt = initial.plusSeconds(172_800)
        assertEquals(NearbyFetchResult.Refused(retryAt), second.fetchOnTap())
        ledger.now = initial.plusSeconds(86_400)
        assertEquals(NearbyFetchResult.Refused(retryAt), second.fetchOnTap())
        ledger.now = retryAt
        assertTrue(second.fetchOnTap() is NearbyFetchResult.Success)
        assertEquals(2, requests)
    }

    @Test
    fun refusesSecondRequestWhileFirstIsRunningEvenIfWallClockAdvances() = runBlocking {
        val ledger = Ledger(initial)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = async {
            ledger.source {
                started.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
                snapshot(listing())
            }.fetchOnTap()
        }
        try {
            withTimeout(5_000) { while (started.count != 0L) yield() }
            ledger.now = initial.plusSeconds(172_801)
            val second = withTimeout(5_000) {
                ledger.source { error("Second request escaped the guard") }.fetchOnTap()
            }
            assertTrue(second is NearbyFetchResult.Refused)
        } finally {
            finish.countDown()
        }
        assertTrue(first.await() is NearbyFetchResult.Success)
    }

    @Test
    fun rejectsMalformedPartialAndStaleResponses() = runBlocking {
        val valid = snapshot(listing())
        for (response in listOf(
            valid.copy(body = "[${listing()}".toByteArray()),
            valid.copy(body = "[${listing()},42]".toByteArray()),
            valid.copy(body = "[${listing()}] nonsense".toByteArray()),
            valid.copy(body = byteArrayOf(0xc3.toByte(), 0x28)),
            valid.copy(date = "Sun, 29 Nov 2026 14:00:00 GMT"),
            valid.copy(age = "604800"),
            valid.copy(status = 302),
        )) {
            val ledger = Ledger(initial)
            val source = ledger.source { response }
            assertEquals(NearbyFetchResult.Failed, source.fetchOnTap())
            assertEquals(NearbyFetchResult.Refused(initial.plusSeconds(86_400)), source.fetchOnTap())
        }
    }

    @Test
    fun dateAndAgeNeverMakeAnOlderResponseFresh() = runBlocking {
        val ledger = Ledger(initial)
        val source = ledger.source {
            snapshot(listing()).copy(date = "Sun, 06 Dec 2026 13:30:00 GMT", age = "180")
        }
        val result = source.fetchOnTap() as NearbyFetchResult.Success
        assertEquals(initial.minusSeconds(1_800), result.fetchedAt)
    }

    @Test(expected = IOException::class)
    fun capsUnknownLengthStream() {
        NearbySource.readBody(ByteArrayInputStream(ByteArray(21)), limit = 20)
    }
}
