// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rad950

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The audio fixtures are the radio host decoder's published golden interoperability vectors
 * (crates/ferrite-core/src/rad950rx.rs tests and sim/tests/rad950.rs). The host decoder decodes
 * both vectors; the Companion port must agree on the payload and the unpacked fields.
 */
class Rad950DecoderTest {
    private fun readWav(name: String): ShortArray {
        val input: InputStream = checkNotNull(
            javaClass.getResourceAsStream("/rad950/$name")
        ) { "missing fixture $name" }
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
                require(rate == 24_000 && length % 2 == 0)
                return ShortArray(length / 2) { bytes.short }
            }
            bytes.position(end + (length and 1))
        }
        error("RAD950 fixture has no PCM data")
    }

    @Test
    fun v1_fixture_decodes_like_the_host_decoder() {
        val frames = Rad950Decoder().decodeSlot(readWav("rad950_v1_10s.wav"), slotUtcS = 1_791_400_000L)
        assertEquals("expected exactly one 10 s RAD950 frame, got $frames", 1, frames.size)
        val f = frames[0]
        assertEquals(0x30DDC102171B0000L, f.payload64)
        assertEquals("NQ6N", f.sender)
        assertEquals("EN61", f.grid)
        assertEquals(null, f.recipient)
        assertTrue("CQ frame must not be an RX report", !f.ack)
        assertEquals(1_791_400_000L, f.slotUtcS)
    }

    @Test
    fun v2_fixture_decodes_like_the_host_decoder() {
        val frames = Rad950Decoder().decodeSlot(readWav("rad950_v2_10s.wav"), slotUtcS = 1_791_400_010L)
        assertEquals("expected exactly one 10 s RAD950 frame, got $frames", 1, frames.size)
        val f = frames[0]
        assertEquals(0xB0DDC1000F2C50B2u.toLong(), f.payload64)
        assertEquals("NQ6N", f.sender)
        assertEquals("K1ABC", f.recipient)
        assertEquals(-12, f.reportSnrDb)
        assertTrue("V2 vector is an ACK report", f.ack)
        assertEquals(null, f.grid)
    }

    @Test
    fun silence_never_decodes() {
        val frames = Rad950Decoder().decodeSlot(ShortArray(240_000))
        assertTrue("silence decoded: $frames", frames.isEmpty())
    }

    @Test
    fun unpacked_fields_match_the_host_frame_codec() {
        val cq = unpackFrame(0x30DDC102171B0000L)
        assertNotNull(cq)
        assertEquals("NQ6N", cq!!.sender)
        assertEquals("EN61", cq.grid)
        val rx = unpackFrame(0xB0DDC1000F2C50B2u.toLong())
        assertNotNull(rx)
        assertEquals("K1ABC", rx!!.recipient)
        assertEquals(-12, rx.reportSnrDb)
        assertTrue(rx.ack)
    }
}
