// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.protocol.Station
import dev.lodestone.companion.repoFile
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.TimeZone
import java.util.jar.JarFile
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NetControlTest {
    @get:Rule val temp = TemporaryFolder()
    private val start = 1_735_689_600_000L
    private var now = start

    @Test fun rollCallPutsPriorityFirstWithStableTiesAndOmitsCheckedOutStations() {
        val entries = listOf(
            NetEntry("N0AAAA", checkedInAtMs = 10),
            NetEntry("N0BBBB", checkedInAtMs = 20, traffic = Traffic.Priority),
            NetEntry("N0CCCC", checkedInAtMs = 20, traffic = Traffic.Priority),
            NetEntry("N0DDDD", checkedInAtMs = 0, checkedOutAtMs = 25, traffic = Traffic.Priority),
            NetEntry("N0EEEE", checkedInAtMs = 5),
        )
        assertEquals(listOf("N0BBBB", "N0CCCC", "N0EEEE", "N0AAAA"), rollCallOrder(entries).map { it.callsign })
    }

    @Test fun duplicateUpdatesOneEntryAndRevivalResetsRollCall() = runBlocking {
        val store = MemoryNetStore { now }
        store.startNet("Practice", 146.52, "FM")
        store.checkIn(" n0abcd ", "First note", null, null)
        store.answerRollCall("N0ABCD", true)
        // Sweep item 7: a second check-in updates the note and traffic but keeps the time of the first.
        val checkedIn = store.active().entries.single().checkedInAtMs
        now += 1_000
        store.checkIn("N0ABCD", "New note", 0.0, 0.0, Traffic.Priority)
        assertEquals(NetEntry("N0ABCD", "New note", checkedIn, traffic = Traffic.Priority,
            rollCall = RollCall.Answered, gridSquare = "JJ00aa"), store.active().entries.single())
        store.checkIn(" n0abcd ", "   ", null, null, Traffic.Traffic)
        assertEquals(NetEntry("N0ABCD", "New note", checkedIn, traffic = Traffic.Traffic,
            rollCall = RollCall.Answered, gridSquare = "JJ00aa"), store.active().entries.single())
        now += 1_000
        store.checkOut("n0abcd")
        assertEquals(now, store.active().entries.single().checkedOutAtMs)
        now += 1_000
        store.checkIn("N0ABCD", "Back", null, null, Traffic.Traffic)
        assertEquals(NetEntry("N0ABCD", "Back", now, traffic = Traffic.Traffic), store.active().entries.single())
    }

    @Test fun invalidStartsAndBlankCallsignsLeaveRosterUntouched() = runBlocking {
        val store = MemoryNetStore { now }
        for (frequency in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            store.startNet("Practice", frequency, "FM")
        }
        store.startNet("   ", 146.52, "FM")
        assertNull(store.state.value.activeNet)
        store.startNet("Practice", 146.52, "FM")
        store.checkIn("", "", null, null)
        store.checkIn(" \t ", "", null, null)
        store.startNet("Second net", 147.0, "FM")
        assertEquals("Practice", store.active().name)
        assertTrue(store.active().entries.isEmpty())
    }

    @Test fun gridAndHeardWindowHandleMissingPositionsAndBothEdges() = runBlocking {
        assertEquals("JJ00aa", gridSquare(0.0, 0.0))
        assertTrue(gridSquare(39.95, -75.16).startsWith("FM29"))
        assertTrue(gridSquare(40.01, -75.16).startsWith("FN20"))
        assertEquals("AA00aa", gridSquare(-90.0, -180.0))
        assertEquals("RR99xx", gridSquare(90.0, 180.0))
        assertEquals("", gridSquare(91.0, 0.0))
        assertEquals("", gridSquare(0.0, -180.1))
        assertEquals("", gridSquare(Double.NaN, 0.0))
        assertEquals("", gridSquare(null, 0.0))
        assertEquals("", gridSquare(0.0, null))

        val stations = listOf(station("N0AAAA", 540), station("N0BBBB", 600), station("N0CCCC", 660))
        assertEquals(stations.take(2), recentNetStations(stations))
        val heard = stations.first()
        val store = MemoryNetStore { now }
        store.startNet("Practice", 146.52, "FM")
        store.checkIn(heard.call, "", heard.lat, heard.lon)
        assertEquals("", store.active().entries.single().gridSquare)
    }

    @Test fun companionHasOneMaidenheadHelper() {
        val source = repoFile("companion/app/src/main/java/dev/lodestone/companion/data/NetControl.kt")
        val declarations = Regex("""(?m)^\s*(?:(?:public|private|internal)\s+)?fun\s+gridSquare\s*\(""")
        val count = checkNotNull(source.parentFile?.parentFile).walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sumOf { declarations.findAll(it.readText()).count() }
        assertEquals(1, count)
    }

    @Test fun fileReloadKeepsTheActiveNetHistoryAndLongTimestamps() = runBlocking {
        val path = File(temp.root, "net.json")
        val first = FileNetStore(path) { now }
        first.startNet("Closed", 146.52, "FM")
        first.checkIn("N0OLDD", "", null, null)
        now += 1_000
        first.closeNet()
        now += 1_000
        first.startNet("Active", 146.90, "NFM")
        val opened = now
        first.checkIn("N0ABCD", "Operator", 0.0, 0.0, Traffic.Priority)
        first.answerRollCall("N0ABCD", false)
        now += 1_000
        first.checkIn("N0DEFG", "", null, null)
        first.checkOut("N0DEFG")

        val reloaded = FileNetStore(path) { now }
        assertEquals(first.state.value, reloaded.state.value)
        assertEquals(opened, reloaded.active().openedAtMs)
        assertEquals(listOf("Closed"), reloaded.state.value.history.map { it.name })
        assertEquals(listOf("N0ABCD", "N0DEFG"), reloaded.active().entries.map { it.callsign })
    }

    @Test fun concurrentFileCheckInsKeepEveryEntry() = runBlocking {
        val path = File(temp.root, "net.json")
        val store = FileNetStore(path) { now }
        store.startNet("Practice", 146.52, "FM")
        coroutineScope {
            repeat(20) { i -> launch { store.checkIn("N0AAA${'A' + i}", "", null, null) } }
        }
        assertEquals((0 until 20).map { "N0AAA${'A' + it}" }.toSet(), FileNetStore(path).active().entries.map { it.callsign }.toSet())
    }

    @Test fun closeStampsAndFreezesTheNet() = runBlocking {
        val store = MemoryNetStore { now }
        store.startNet("Practice", 146.52, "FM")
        store.checkIn("N0ABCD", "", null, null)
        now += 5_000
        store.closeNet()
        val closed = store.state.value.history.single()
        assertEquals(now, closed.closedAtMs)
        assertNull(store.state.value.activeNet)
        store.checkIn("N0DEFG", "", null, null)
        store.setTraffic("N0ABCD", Traffic.Priority)
        store.answerRollCall("N0ABCD", true)
        store.checkOut("N0ABCD")
        store.closeNet()
        assertEquals(listOf(closed), store.state.value.history)
    }

    @Test fun historyCapDropsOnlyOldestClosedNet() = runBlocking {
        val path = File(temp.root, "net.json")
        val store = FileNetStore(path) { now }
        repeat(50) { i ->
            now += 1_000
            store.startNet("Net $i", 146.52, "FM")
            store.closeNet()
        }
        now += 1_000
        store.startNet("Net 50", 146.52, "FM")
        assertEquals((49 downTo 0).map { "Net $it" }, store.state.value.history.map { it.name })
        store.closeNet()
        assertEquals((50 downTo 1).map { "Net $it" }, FileNetStore(path).state.value.history.map { it.name })
    }

    @Test fun corruptFileLoadsEmptyAndCanBeRecovered() = runBlocking {
        val path = temp.newFile("net.json").apply { writeText("{broken") }
        val store = FileNetStore(path) { now }
        assertEquals(NetState(), store.state.value)
        store.startNet("New net", 146.52, "FM")
        assertEquals("New net", FileNetStore(path).active().name)
        val backup = File(path.parentFile, "net.json.corrupt")
        assertEquals("{broken", backup.readText())

        path.writeText("{broken again")
        FileNetStore(path).startNet("Another net", 146.52, "FM")
        assertEquals("{broken", backup.readText())
        assertEquals("{broken again", File(path.parentFile, "net.json.corrupt.1").readText())
    }

    @Test fun reportUsesUtcAndUsNumbersAndIncludesCheckedOutStations() {
        val oldZone = TimeZone.getDefault()
        val oldLocale = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            Locale.setDefault(Locale.FRANCE)
            val net = NetSession(
                1, "Practice", 146.52, "FM", start, start + 300_000,
                listOf(
                    NetEntry("N0ABCD", "Pat", start + 60_000, traffic = Traffic.Priority, rollCall = RollCall.Answered, gridSquare = "JJ00aa"),
                    NetEntry("N0DEFG", checkedInAtMs = start + 120_000, checkedOutAtMs = start + 240_000, rollCall = RollCall.NoAnswer),
                ),
            )
            assertEquals("""
                Net: Practice
                Frequency: 146.520 MHz
                Mode: FM
                Opened: 2025-01-01 00:00:00 UTC
                Closed: 2025-01-01 00:05:00 UTC

                Check-ins:
                  N0ABCD (Pat) [JJ00aa] | In: 2025-01-01 00:01:00 UTC | Out: None | Priority | Answered
                  N0DEFG | In: 2025-01-01 00:02:00 UTC | Out: 2025-01-01 00:04:00 UTC | No traffic | No answer
            """.trimIndent(), report(net))
        } finally {
            Locale.setDefault(oldLocale)
            TimeZone.setDefault(oldZone)
        }
    }

    private fun station(call: String, age: Long) = Station(call, "", age, 1, null, null, "", "")
    private fun NetStore.active(): NetSession = checkNotNull(state.value.activeNet)
}

class NetControlDependenciesTest {
    @Test fun compiledRosterAndScreenCannotReachRadioWrites() {
        val location = checkNotNull(NetSession::class.java.protectionDomain?.codeSource).location
        val classes = File(location.toURI())
        val pkg = "dev/lodestone/companion"
        val rosterClasses = listOf("Net", "Traffic", "RollCall", "RosterStore", "FileNetStore", "MemoryNetStore")
        fun roster(name: String) = rosterClasses.any { name.startsWith("$pkg/data/$it") }
        fun screen(name: String) = name.startsWith("$pkg/ui/NetControl")
        fun included(name: String) = name.endsWith(".class") && (roster(name) || screen(name))
        fun check(names: List<String>, open: (String) -> InputStream) {
            assertTrue("Compiled roster classes missing", names.any(::roster))
            assertTrue("Compiled screen classes missing", names.any(::screen))
            for (name in names) {
                val symbols = open(name).use(::classSymbols)
                val forbidden = symbols.filter { symbol ->
                    listOf("$pkg/session/RadioSession", "$pkg/transport/", "$pkg/AppViewModel",
                        "$pkg/protocol/Requests", "$pkg/protocol/Msg", "java/net/", "android/bluetooth/").any(symbol::contains)
                }
                assertTrue("$name refers to radio or network code: $forbidden", forbidden.isEmpty())
                val netActions = setOf("startNet", "checkIn", "setTraffic", "answerRollCall", "checkOut", "closeNet", "netReportText")
                val appActions = symbols.filter { it.startsWith("$pkg/ui/AppActions.") }
                assertTrue("$name invokes an unrelated app action: $appActions", appActions.all { it.substringAfterLast('.').substringBefore('$') in netActions })
            }
        }

        if (classes.isDirectory) {
            val names = classes.walkTopDown().filter(File::isFile)
                .map { it.relativeTo(classes).invariantSeparatorsPath }.filter(::included).toList()
            check(names) { classes.resolve(it).inputStream() }
        } else {
            JarFile(classes).use { jar ->
                val names = jar.entries().asSequence().map { it.name }.filter(::included).toList()
                check(names) { jar.getInputStream(jar.getJarEntry(it)) }
            }
        }
    }

    private fun classSymbols(input: InputStream): Set<String> = DataInputStream(input).use { data ->
        assertEquals(0xCAFEBABE.toInt(), data.readInt())
        data.readInt() // Minor and major version.
        val count = data.readUnsignedShort()
        val names = arrayOfNulls<String>(count)
        val classNames = mutableMapOf<Int, Int>()
        val methodNames = mutableMapOf<Int, Int>()
        val methods = mutableListOf<Pair<Int, Int>>()
        var index = 1
        while (index < count) {
            when (val tag = data.readUnsignedByte()) {
                1 -> names[index] = data.readUTF()
                3, 4 -> data.readInt()
                5, 6 -> { data.readLong(); index++ }
                7 -> classNames[index] = data.readUnsignedShort()
                8, 16, 19, 20 -> data.readUnsignedShort()
                10, 11 -> methods.add(data.readUnsignedShort() to data.readUnsignedShort())
                12 -> {
                    methodNames[index] = data.readUnsignedShort()
                    data.readUnsignedShort()
                }
                9, 17, 18 -> data.readInt()
                15 -> { data.readUnsignedByte(); data.readUnsignedShort() }
                else -> error("Unsupported class constant tag $tag")
            }
            index++
        }
        val symbols = classNames.values.mapNotNull { names[it] }.toMutableSet()
        for ((classIndex, methodIndex) in methods) {
            val owner = names[classNames.getValue(classIndex)]
            val method = names[methodNames.getValue(methodIndex)]
            symbols.add("$owner.$method")
        }
        symbols
    }
}
