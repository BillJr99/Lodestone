// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private data class Reference(val text: String, val frequency: Int, val time: Double, val sync: Double)

internal data class FixtureAudio(val rate: Int, val samples: FloatArray)

internal fun readFixtureAudio(input: InputStream): FixtureAudio {
    val bytes = ByteBuffer.wrap(input.use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(): String = ByteArray(4).also { bytes.get(it) }.decodeToString()
    require(tag() == "RIFF")
    bytes.int
    require(tag() == "WAVE")
    var rate = 0
    while (bytes.remaining() >= 8) {
        val id = tag()
        val length = bytes.int
        require(length in 0..bytes.remaining())
        val end = bytes.position() + length
        if (id == "fmt ") {
            require(length >= 16 && bytes.short.toInt() == 1 && bytes.short.toInt() == 1)
            rate = bytes.int
            bytes.int
            require(bytes.short.toInt() == 2 && bytes.short.toInt() == 16)
        } else if (id == "data") {
            require(rate > 0 && length % 2 == 0)
            return FixtureAudio(rate, FloatArray(length / 2) { bytes.short / 32768f })
        }
        bytes.position(end + (length and 1))
    }
    error("WAV fixture has no PCM data")
}

internal fun ft8Resource(name: String): InputStream =
    checkNotNull(FixtureAudio::class.java.getResourceAsStream("/ft8/$name")) { "Missing fixture $name" }

class DecoderParityTest {
    private val sparse = listOf("191111_110115", "191111_110130", "191111_110145")
    private val busy = listOf("test_01", "test_02", "test_03")

    private fun reference(lines: List<String>): List<Reference> = lines.filter { it.isNotBlank() }.map { line ->
        val values = line.trim().split(Regex("\\s+"), limit = 6)
        Reference(values[5], values[3].toInt(), values[2].toDouble(), values[1].toDouble())
    }

    private fun compare(name: String, mode: Ft8Mode, file: (String) -> InputStream): List<Decoded> {
        val wav = readFixtureAudio(file("$name.wav"))
        val golden = reference(file("$name.golden").bufferedReader().use { it.readLines() })
        val actual = Ft8Decoder().decodeAtSampleRate(wav.samples, mode, wav.rate)
        val extras = actual.toMutableList()
        val missed = golden.filter { row ->
            val match = extras.indexOfFirst { candidate ->
                candidate.text == row.text && Math.rint(candidate.freqHz).toInt() == row.frequency &&
                    abs(candidate.rawTimeSec - row.time) <= 0.02001 &&
                    abs(candidate.syncScore - row.sync) <= 0.10001
            }
            if (match >= 0) extras.removeAt(match)
            match < 0
        }
        println("PARITY $name C=${golden.size} Kotlin=${actual.size} missed=${missed.size} extras=${extras.size}")
        if (name == "191111_110130" || mode == Ft8Mode.Ft4) {
            for (row in actual) println("TIME $name ${row.freqHz} ${row.rawTimeSec} ${row.dtSeconds} ${row.text}")
        }
        assertTrue("$name missed=$missed extra=$extras", missed.isEmpty() && extras.isEmpty())
        if (mode == Ft8Mode.Ft4) {
            assertTrue("Expected an FT4 decode within 0.1 s of the slot start", actual.any { abs(it.dtSeconds) <= 0.1 })
        }
        return actual
    }

    @Test fun ft8_sparse_fixtures_match_c_golden() = sparse.forEach { compare(it, Ft8Mode.Ft8, ::ft8Resource) }
    @Test fun ft8_busy_fixtures_match_c_golden() = busy.forEach { compare(it, Ft8Mode.Ft8, ::ft8Resource) }
    @Test fun ft4_synthetic_fixtures_match_c_golden() =
        listOf("ft4_a", "ft4_b").forEach { compare(it, Ft8Mode.Ft4, ::ft8Resource) }

    // WSJT-X decodes these lines and the pinned C reference does not. Pinned per fixture so a change
    // that makes the port miss a message it used to decode, or that adds a new miss, fails the test.
    private val referenceMisses = mapOf(
        "191111_110115" to setOf("GJ0KYZ RK9AX MO05"),
        "191111_110130" to setOf("TK4LS YC1MRF 73"),
        "191111_110145" to emptySet(),
        "test_01" to setOf(
            "R1CBP SP9LKP RR73", "CQ E75C JN93", "<...> SQ9JJR JO90", "JA1FWS HA7CH JN97",
            "CQ HA1BF JN86", "MM0IMC 4U1A -06", "CQ 4U1A JN88", "F1BHB SP4TXI 73",
        ),
        "test_02" to setOf(
            "CQ RV6AFG KN95", "JR1MVA DL4GBA JN47", "ES3AT OE3MLC -15", "OK2BJ JG1SRO -15", "CQ LZ365BM",
        ),
        "test_03" to setOf(
            "CT3HF YO7IUN KN24", "<...> E77VM R-11", "EA2DIC R7NO -25", "CQ HA1BF JN86",
            "CQ 4U1A JN88", "CQ OE8GMQ JN66", "EA5OL DJ4TM 73",
        ),
    )

    /** Every message WSJT-X decodes is either decoded here with the same DT, or a pinned C-reference miss. */
    @Test fun everyWsjtxMessageIsDecodedOrAPinnedReferenceMiss() {
        for (name in sparse + busy) {
            val wav = readFixtureAudio(ft8Resource("$name.wav"))
            val actual = Ft8Decoder().decodeAtSampleRate(wav.samples, Ft8Mode.Ft8, wav.rate)
            val pinned = referenceMisses.getValue(name)
            val missed = mutableSetOf<String>()
            for (line in ft8Resource("$name.txt").bufferedReader().use { it.readLines() }) {
                val columns = line.trim().split(Regex("\\s+"), limit = 6)
                val frequency = columns.getOrNull(3)?.toIntOrNull() ?: continue
                val message = columns.getOrNull(5) ?: continue
                val row = actual.firstOrNull {
                    message.startsWith(it.text) && abs(Math.rint(it.freqHz).toInt() - frequency) <= 3
                }
                if (row == null) {
                    assertTrue("$name: $message is neither decoded nor a pinned reference miss", message in pinned)
                    missed += message
                    continue
                }
                val dt = columns.getOrNull(2)?.toDoubleOrNull() ?: continue
                assertTrue("$name ${row.text}: dt ${row.dtSeconds} vs WSJT-X $dt", abs(row.dtSeconds - dt) <= 0.1)
            }
            assertEquals("$name: the set of messages the reference misses changed", pinned, missed)
        }
    }

    @Test fun sync_score_matchesTheReferenceTable() {
        for (name in sparse + busy) {
            val wav = readFixtureAudio(ft8Resource("$name.wav"))
            val actual = Ft8Decoder().decodeAtSampleRate(wav.samples, Ft8Mode.Ft8, wav.rate)
            val golden = reference(ft8Resource("$name.golden").bufferedReader().use { it.readLines() })
            for (row in golden) {
                val match = actual.firstOrNull { it.text == row.text && Math.rint(it.freqHz).toInt() == row.frequency }
                assertNotNull("$name ${row.text}: no decode to compare with the C sync column", match)
                assertTrue("$name ${row.text}: sync ${match!!.syncScore} vs C ${row.sync}",
                    abs(match.syncScore - row.sync) <= 0.05)
            }
        }
    }

    @Test fun fullPinnedCorpusWhenProvided() {
        val dir = System.getenv("FT8_FULL_CORPUS")?.let(::File) ?: return
        val fixtures = dir.listFiles { p -> p.extension == "wav" && !p.name.endsWith(".raw.wav") }.orEmpty()
        check(fixtures.size == 69)
        for (fixture in fixtures.sortedBy { it.name }) {
            compare(fixture.nameWithoutExtension, Ft8Mode.Ft8) { File(dir, it).inputStream() }
        }
    }
}

class DecoderNoiseTest {
    @Test fun emptyForNoiseAndSilence() {
        val random = Random(301)
        val decoder = Ft8Decoder()
        assertTrue(decoder.decode(FloatArray(180_000), Ft8Mode.Ft8).isEmpty())
        assertTrue(decoder.decode(FloatArray(180_000) { (random.nextFloat() - 0.5f) / 64 }, Ft8Mode.Ft8).isEmpty())
    }
}

class DecoderBoundsTest {
    @Test fun toleratesShortAndOddPcm() {
        val decoder = Ft8Decoder()
        listOf(17, 175_200, 175_201).forEach { decoder.decode(FloatArray(it), Ft8Mode.Ft8) }
    }
}

class DecoderSpeedTest {
    @Test fun busySlotDecodesWithinBudget() {
        for ((name, mode, budget) in listOf(
            Triple("test_01", Ft8Mode.Ft8, 10_000L), Triple("ft4_a", Ft8Mode.Ft4, 5_000L)
        )) {
            val audio = readFixtureAudio(ft8Resource("$name.wav"))
            val elapsed = measureTimeMillis {
                assertTrue(Ft8Decoder().decode(audio.samples, mode).isNotEmpty())
            }
            println("SPEED $name ${elapsed}ms")
            assertTrue("$name: ${elapsed}ms > ${budget}ms", elapsed < budget)
        }
    }
}
