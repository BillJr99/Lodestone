// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/**
 * The season file's download, cache and import. The network is faked: no test touches eibispace.de. Every file
 * is made up.
 */
class EibiRepositoryTest {
    private class FakeHttp(var answer: Pair<String, Boolean>?, var fail: IOException? = null) : EibiHttp {
        val asked = ArrayList<String>()
        override fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean> {
            asked.add(url)
            fail?.let { throw it }
            return answer ?: throw IOException("nothing")
        }
    }

    private val file = "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
        "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;\n"

    @Test fun downloadKeepsTheFileAndSaysSo() {
        val http = FakeHttp(file to false)
        val repo = EibiRepository(http, MemoryEibiCache()) { 1_767_000_000L }
        val msg = repo.download()
        assertEquals("1 listings downloaded.", msg)
        assertTrue(msg.contains("1"))
        assertTrue(repo.state.loaded)
        assertFalse(repo.state.overHttp)
        assertEquals(listOf(EibiRepository.SEASON_URL), http.asked)
        assertEquals(1, repo.state.parsed.stations.size)
        assertEquals(1_767_000_000L, repo.state.downloadedAt)
    }

    @Test fun aDownloadOverHttpIsFlaggedAndSurvivesARestart() {
        val cache = MemoryEibiCache()
        val repo = EibiRepository(FakeHttp(file to true), cache)
        repo.download()
        assertTrue(repo.state.overHttp)
        assertTrue(repo.overHttp)
        // A restart with no network still knows the file came over plain HTTP.
        val reopened = EibiRepository(FakeHttp(null, IOException("down")), cache).load()
        assertTrue(reopened.overHttp)
    }

    @Test fun aFailedDownloadKeepsTheLastGoodFileAndSaysWhy() {
        val cache = MemoryEibiCache()
        cache.write(EibiRepository.F_SEASON, file)
        val repo = EibiRepository(FakeHttp(null, IOException("HTTP 404")), cache)
        repo.load()
        val msg = repo.download()
        assertTrue(msg.startsWith("Download failed:"))
        assertTrue(msg.contains("404"))
        assertTrue(repo.state.loaded)
        assertEquals(1, repo.state.parsed.stations.size)
        assertEquals(file, cache.read(EibiRepository.F_SEASON))
    }

    @Test fun anUnreadableDownloadIsRefusedAndKeepsTheOldFile() {
        val cache = MemoryEibiCache()
        cache.write(EibiRepository.F_SEASON, file)
        val repo = EibiRepository(FakeHttp("not a season file" to false), cache)
        repo.load()
        val msg = repo.download()
        assertTrue(msg.startsWith("Download failed:"))
        assertEquals(file, cache.read(EibiRepository.F_SEASON))
    }

    @Test fun importReplacesTheFileAndClearsTheHttpFlag() {
        val cache = MemoryEibiCache()
        val repo = EibiRepository(FakeHttp(null, IOException("down")), cache)
        repo.load()
        // A file already downloaded over HTTP is replaced by one the owner picked, so the flag clears.
        val overHttp = repo.overHttp
        val msg = repo.import(file)
        assertEquals("1 listings imported.", msg)
        assertTrue(repo.state.loaded)
        assertFalse(overHttp && repo.state.overHttp)
        assertFalse(repo.overHttp)
        assertEquals(file, cache.read(EibiRepository.F_SEASON))
    }

    @Test fun aBadImportIsRefused() {
        val repo = EibiRepository(FakeHttp(null, IOException("down")), MemoryEibiCache())
        val msg = repo.import("a;b\n1;2\n")
        assertTrue(msg.startsWith("Import failed:"))
        assertFalse(repo.state.loaded)
    }

    @Test fun clearDropsTheListings() {
        val repo = EibiRepository(FakeHttp(file to false), MemoryEibiCache())
        repo.download()
        repo.clear()
        assertFalse(repo.state.loaded)
        assertTrue(repo.state.parsed.stations.isEmpty())
        assertFalse(repo.overHttp)
    }

    @Test fun theFileCacheWritesAndReadsBack() {
        val dir = createTempDir("eibi")
        val cache = FileEibiCache(dir)
        assertNull(cache.read(EibiRepository.F_SEASON))
        cache.write(EibiRepository.F_SEASON, file)
        assertEquals(file, cache.read(EibiRepository.F_SEASON))
        cache.write(EibiRepository.F_SEASON, "second")
        assertEquals("second", cache.read(EibiRepository.F_SEASON))
        // No half-written file is left behind.
        assertEquals(listOf(EibiRepository.F_SEASON), dir.list()!!.toList().sorted())
    }

    @Test fun theSeasonUrlNamesTheSeasonOfTheDefaultClock() {
        // 1_767_000_000 is 2025-12-29: the winter half of 2025, before the last Sunday of March 2026.
        assertEquals("sked-B25.csv", Eibi.seasonFile(1_767_000_000L))
        assertEquals(EibiRepository.SEASON_DIR + "sked-B25.csv", EibiRepository.SEASON_URL)
        assertTrue(EibiRepository.SEASON_URL.startsWith("https://www.eibispace.de/dx/"))
    }

    // M1: a new season is not on the site yet for a few days, so the download takes the one before and says so.
    @Test fun anUnpublishedNewSeasonFallsBackToTheOneBefore() {
        val http = object : EibiHttp {
            val asked = ArrayList<String>()
            override fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean> {
                asked.add(url)
                if (url.endsWith("sked-A27.csv")) throw IOException("HTTP 404")
                return (file to false)
            }
        }
        val repo = EibiRepository(http, MemoryEibiCache()) { Eibi.toEpochSec("2027-04-05T00:00:00") }
        val msg = repo.download()
        assertTrue(msg, msg.startsWith("1 listings downloaded"))
        assertTrue(msg, msg.contains("sked-B26.csv"))
        assertEquals("sked-B26.csv", repo.state.seasonFile)
        assertEquals(listOf("sked-A27.csv", "sked-B26.csv"), http.asked.map { it.substringAfterLast('/') })
    }

    // M1: a failure of both seasons is still the failure it is, and the last good file stays.
    @Test fun aFailureOfBothSeasonsKeepsTheLastGoodFile() {
        val cache = MemoryEibiCache()
        cache.write(EibiRepository.F_SEASON, file)
        val repo = EibiRepository(FakeHttp(null, IOException("HTTP 500")), cache)
        repo.load()
        val msg = repo.download()
        assertTrue(msg.startsWith("Download failed:"))
        assertTrue(msg.contains("500"))
        assertEquals(file, cache.read(EibiRepository.F_SEASON))
    }

    @Test fun theSeasonNameComesFromTheFileName() {
        assertEquals("Winter 2026/2027", Eibi.seasonName("sked-B26.csv"))
        assertEquals("Summer 2027", Eibi.seasonName("sked-A27.csv"))
        assertEquals("other.csv", Eibi.seasonName("other.csv"))
    }

    @Test fun theSeasonBeforeEachFileIsTheOneThatRunsBeforeIt() {
        assertEquals("sked-A26.csv", Eibi.previousSeasonFile("sked-B26.csv"))
        assertEquals("sked-B25.csv", Eibi.previousSeasonFile("sked-A26.csv"))
        assertNull(Eibi.previousSeasonFile("other.csv"))
    }

    private fun createTempDir(name: String) = java.io.File(System.getProperty("java.io.tmpdir"), "$name-${System.nanoTime()}").also { it.mkdirs() }
}
