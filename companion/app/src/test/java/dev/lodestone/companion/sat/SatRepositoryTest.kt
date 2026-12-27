// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Refresh, cache and offline behaviour, with a fake network: nothing here touches the internet. */
class SatRepositoryTest {
    private class FakeHttp(var answers: Map<String, String>) : SatHttp {
        val asked = ArrayList<String>()
        override fun getText(url: String, userAgent: String, maxBytes: Long): String {
            asked.add(url)
            return answers[url] ?: throw IOException("Unable to resolve host")
        }
    }

    private val good = mapOf(SatRepository.CELESTRAK_URL to satRes("amateur.json"), SatRepository.SATNOGS_URL to satRes("satnogs-transmitters.json"))
    private var t = 1_796_428_800L

    @Test fun refreshKeepsAndReadsBackTheData() {
        val cache = MemorySatCache()
        val http = FakeHttp(good)
        val r = SatRepository(http, cache) { t }
        assertTrue(r.refresh().startsWith("Updated: 97 orbits from CelesTrak, transmitters for 6 satellites from SatNOGS DB"))
        assertEquals(listOf(SatRepository.CELESTRAK_URL, SatRepository.SATNOGS_URL), http.asked)
        assertTrue(SatRepository.CELESTRAK_URL.startsWith("https://") && SatRepository.SATNOGS_URL.startsWith("https://"))
        assertEquals(6, r.state.satellites.size); assertNull(r.state.lastError); assertEquals(t, r.state.elementsAt)
        // a new process: the same satellites from the phone's files, the elements to the microsecond
        val again = SatRepository(FakeHttp(emptyMap()), cache) { t }.load()
        assertEquals(r.state.elements, again.elements)
        assertEquals(r.state.transmitters, again.transmitters)
        assertEquals(r.state.satellites.map { SatWire.encode(it).toList() }, again.satellites.map { SatWire.encode(it).toList() })
        assertEquals("CelesTrak", again.elementsSource)
    }

    /** Offline: the last good data stays, and the screen is told why. */
    @Test fun offlineKeepsTheLastGoodData() {
        val cache = MemorySatCache()
        val http = FakeHttp(good)
        val r = SatRepository(http, cache) { t }
        r.refresh()
        val before = r.state
        http.answers = emptyMap(); t += 3600
        val msg = r.refresh()
        assertTrue(msg, msg.startsWith("Offline or refused"))
        assertEquals(before.elements, r.state.elements); assertEquals(before.transmitters, r.state.transmitters); assertEquals(before.elementsAt, r.state.elementsAt)
        assertTrue(r.state.lastError!!.contains("CelesTrak") && r.state.lastError!!.contains("SatNOGS"))
        // an empty or broken answer is no better than none
        http.answers = mapOf(SatRepository.CELESTRAK_URL to "[]", SatRepository.SATNOGS_URL to "<html>busy</html>")
        r.refresh()
        assertEquals(before.elements, r.state.elements); assertEquals(6, r.state.satellites.size)
        // one of the two back: partly updated
        http.answers = mapOf(SatRepository.SATNOGS_URL to satRes("satnogs-transmitters.json"))
        assertTrue(r.refresh().startsWith("Partly updated"))
        assertEquals(t, r.state.transmittersAt)
    }

    /** A first start with no network: nothing, said plainly, and no crash. */
    @Test fun firstStartOffline() {
        val r = SatRepository(FakeHttp(emptyMap()), MemorySatCache()) { t }
        assertTrue(r.load().satellites.isEmpty())
        assertTrue(r.refresh().startsWith("Offline"))
        assertTrue(r.state.satellites.isEmpty())
    }

    @Test fun importAndCustomEntriesAndPins() {
        val cache = MemorySatCache()
        val r = SatRepository(FakeHttp(good), cache) { t }
        r.refresh()
        assertTrue(r.importElements("amateur.tle", satRes("amateur.tle")).startsWith("Imported 94 element sets from amateur.tle"))
        assertEquals("amateur.tle", r.state.elementsSource); assertEquals(94, r.state.elements.size)
        assertTrue(r.importElements("notes.txt", "hello").contains("No element sets"))
        assertEquals(94, r.state.elements.size)
        r.setCustom(CustomEntry(27607, null, listOf(Transponder(145_850_000, 436_795_000, 670, 744, TpKind.Voice, "custom"))))
        r.togglePin(43017)
        val back = SatRepository(FakeHttp(emptyMap()), cache) { t }.load()
        assertEquals(setOf(43017), back.pins); assertEquals("custom", back.satellites.first { it.norad == 27607 }.source)
        r.removeCustom(27607); r.togglePin(43017)
        val back2 = SatRepository(FakeHttp(emptyMap()), cache) { t }.load()
        assertTrue(back2.pins.isEmpty()); assertTrue(back2.custom.isEmpty())
    }

    /** A pin set while a refresh is downloading is not undone by it. */
    @Test fun refreshKeepsChangesMadeDuringIt() {
        val cache = MemorySatCache()
        lateinit var r: SatRepository
        val http = object : SatHttp {
            override fun getText(url: String, userAgent: String, maxBytes: Long): String {
                if (url == SatRepository.SATNOGS_URL) r.togglePin(25544)
                return good.getValue(url)
            }
        }
        r = SatRepository(http, cache) { t }
        r.refresh()
        assertEquals(setOf(25544), r.state.pins)
        assertEquals(setOf(25544), SatRepository(FakeHttp(emptyMap()), cache) { t }.load().pins)
    }

    @Test fun onlyHttps() {
        assertTrue(runCatching { HttpsSatHttp().getText("http://celestrak.org/x", "test", 10) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun fileCacheWritesWhole() {
        val dir = kotlin.io.path.createTempDirectory("satcache").toFile()
        val c = FileSatCache(java.io.File(dir, "sat"))
        assertNull(c.read("x"))
        c.write("x", "one"); c.write("x", "two")
        assertEquals("two", c.read("x"))
        assertEquals(listOf("x"), java.io.File(dir, "sat").list()!!.toList())
    }
}
