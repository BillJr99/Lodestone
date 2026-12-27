// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.outlook

import dev.lodestone.companion.sat.FileSatCache
import dev.lodestone.companion.sat.MemorySatCache
import dev.lodestone.companion.sat.SatHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

/** Refresh, cache and offline behaviour, with a fake network: nothing here touches the internet. */
class OutlookRepositoryTest {
    private class FakeHttp(var answers: Map<String, String>) : SatHttp {
        val asked = ArrayList<String>()
        override fun getText(url: String, userAgent: String, maxBytes: Long): String {
            asked.add(url)
            return answers[url] ?: throw IOException("Unable to resolve host")
        }
    }

    private val good = mapOf(OutlookRepository.WWV_URL to GOOD_WWV)

    @Test fun loadDoesNotFetch() {
        val http = FakeHttp(good)
        val r = OutlookRepository(http, MemorySatCache())
        r.load()
        assertTrue(http.asked.isEmpty())
        assertNull(r.state.report)
    }

    @Test fun refreshStoresAndParses() {
        val cache = MemorySatCache()
        val http = FakeHttp(good)
        val r = OutlookRepository(http, cache)
        val msg = r.refresh()
        assertTrue(msg, msg.startsWith("Updated: flux 84"))
        assertEquals(listOf(OutlookRepository.WWV_URL), http.asked)
        assertEquals(84, r.state.report!!.flux)
        assertEquals(10, r.state.bands.size)
        assertNull(r.state.lastError)
        // a new process: the same report from the phone's files, without fetching
        val again = OutlookRepository(FakeHttp(emptyMap()), cache).load()
        assertEquals(r.state.report, again.report)
        assertEquals(r.state.bands, again.bands)
        assertTrue(http.asked.size == 1)
    }

    @Test fun offlineKeepsTheLastGoodData() {
        val cache = MemorySatCache()
        val http = FakeHttp(good)
        val r = OutlookRepository(http, cache)
        r.refresh()
        val before = r.state
        http.answers = emptyMap()
        val msg = r.refresh()
        assertTrue(msg, msg.startsWith("Offline"))
        assertTrue(msg, msg.contains("last report"))
        assertEquals(before.copy(lastError = r.state.lastError), r.state)
        assertEquals(before.report, r.state.report)
        assertEquals(before.bands, r.state.bands)
        // an empty or broken answer is no better than none
        http.answers = mapOf(OutlookRepository.WWV_URL to "<html>busy</html>")
        val msg2 = r.refresh()
        assertEquals(before.report, r.state.report)
        assertTrue(msg2, msg2.contains("unreadable"))
        assertTrue(msg2, !msg2.contains("last report"))
    }

    @Test fun cacheWriteFailureKeepsMemoryAndSaysSo() {
        val cache = object : dev.lodestone.companion.sat.SatCache {
            override fun read(name: String): String? = null
            override fun write(name: String, text: String) { throw IOException("No space left on device") }
        }
        val r = OutlookRepository(FakeHttp(good), cache)
        val msg = r.refresh()
        assertEquals(84, r.state.report!!.flux)
        assertTrue(msg, msg.contains("could not store"))
    }

    @Test fun unparseableFirstStartDoesNotClaimALastReport() {
        val r = OutlookRepository(FakeHttp(mapOf(OutlookRepository.WWV_URL to "<html>busy</html>")), MemorySatCache())
        val msg = r.refresh()
        assertNull(r.state.report)
        assertTrue(msg, msg.contains("No report yet"))
        assertTrue(msg, !msg.contains("last report"))
    }

    @Test fun oversizedIsRejected() {
        val cache = MemorySatCache()
        val http = FakeHttp(good)
        val r = OutlookRepository(http, cache)
        r.refresh()
        http.answers = mapOf(OutlookRepository.WWV_URL to "Solar flux 84 and estimated planetary A-index 7.\nThe estimated planetary K-index at 0000 UTC on 22 December was 1.0.\n".repeat(1024))
        val msg = r.refresh()
        assertTrue(msg, msg.contains("too large"))
        assertEquals(84, r.state.report!!.flux)
    }

    @Test fun firstStartOffline() {
        val r = OutlookRepository(FakeHttp(emptyMap()), MemorySatCache()).load()
        assertNull(r.report)
        assertTrue(r.bands.isEmpty())
        val msg = OutlookRepository(FakeHttp(emptyMap()), MemorySatCache()).refresh()
        assertTrue(msg, msg.startsWith("Offline"))
    }

    @Test fun fileCacheRoundTrips() {
        val dir = Files.createTempDirectory("outlook").toFile()
        val first = OutlookRepository(FakeHttp(good), FileSatCache(dir))
        first.refresh()
        val second = OutlookRepository(FakeHttp(emptyMap()), FileSatCache(dir)).load()
        assertEquals(first.state.report, second.report)
        assertEquals(first.state.bands, second.bands)
    }

    companion object {
        val GOOD_WWV = """
            :Product: Geophysical Alert Message wwv.txt
            :Issued: 2026 Dec 22 0010 UTC
            # Prepared by the US Dept. of Commerce, NOAA, Space Weather Prediction Center
            #
            #          Geophysical Alert Message
            #
            Solar-terrestrial indices for 21 December follow.
            Solar flux 84 and estimated planetary A-index 7.
            The estimated planetary K-index at 0000 UTC on 22 December was 1.33.

            No space weather storms were observed for the past 24 hours.

            No space weather storms are predicted for the next 24 hours.
        """.trimIndent()
    }
}
