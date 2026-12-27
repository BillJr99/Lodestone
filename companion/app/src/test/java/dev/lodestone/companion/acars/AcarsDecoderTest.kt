// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.acars

import dev.lodestone.companion.repoFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ACARS from audio: the same shared fixtures the radio's host decoder reads
 * (`tools/lodestone/tests/acars/acars_*.wav`, written by `gen_fixtures.py` beside them, host test
 * `crates/ferrite-core/tests/acars_fixtures.rs`). The host decoder decodes all three; this Kotlin
 * port must give the same registration, flight and text. The phone hears the radio's speaker, so
 * nothing here is stored and nothing keys the radio.
 */
class AcarsDecoderTest {
    private data class Fixture(val name: String, val reg: String, val flight: String, val text: String)

    private fun fixtures() = listOf(
        Fixture("acars_downlink", "C-FTJO", "AC0123", "HELLO FERRITE 0123456789"),
        Fixture("acars_uplink", "N123AB", "", ""),
        Fixture("acars_longest", "C-FTJO", "AC0123", (0 until 210).map { ('A' + it % 26) }.joinToString("")),
    )

    /** The fixture WAV's 24 kHz mono samples, read the way the radio's `read_wav` does. */
    private fun readWav(name: String): ShortArray {
        val file = repoFile("tools/lodestone/tests/acars/$name.wav")
        val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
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
                require(rate == 24_000 && length % 2 == 0)
                return ShortArray(length / 2) { bytes.short }
            }
            bytes.position(end + (length and 1))
        }
        error("ACARS fixture has no PCM data")
    }

    @Test
    fun everyFixtureDecodesLikeTheHostDecoder() {
        for (fixture in fixtures()) {
            val frames = AcarsDecoder().decode(readWav(fixture.name))
            assertEquals("${fixture.name}: one frame, got ${frames.size}", 1, frames.size)
            val frame = frames[0]
            assertEquals("${fixture.name}: registration", fixture.reg, frame.reg)
            assertEquals("${fixture.name}: flight", fixture.flight, frame.flight)
            assertEquals("${fixture.name}: text", fixture.text, frame.text)
            assertTrue("${fixture.name}: the CRC passes", frame.crcOk)
        }
    }

    @Test
    fun silenceNeverDecodes() {
        val frames = AcarsDecoder().decode(ShortArray(24_000))
        assertTrue("silence decoded: $frames", frames.isEmpty())
    }

}
