// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.pocsag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The synthetic discriminator audio the radio's host decoder also decodes. */
class PocsagDecoderTest {
    /** FNV-1a over the whole file, the same digest `digimodes/upocsag/tests/fixture.rs` pins. */
    private fun digest(bytes: ByteArray): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (b in bytes) {
            h = h xor (b.toLong() and 0xFF)
            h *= 0x100000001b3L
        }
        return h
    }

    @Test fun tracksEarlyEdgesAt2400Baud() {
        val samples = fixtureSamples(javaClass.getResourceAsStream("/pocsag/test-1200.wav")!!.readBytes())
        val rx = Receiver(12_000)
        val pages = ArrayList<Message>()
        // Replay each ten-sample bit at double speed. Move one edge per byte two samples early.
        for (bit in 0 until samples.size / 10) {
            val width = when (bit % 8) {
                0 -> 3
                1 -> 7
                else -> 5
            }
            repeat(width) { rx.push(samples[bit * 10]) { pages.add(it) } }
        }
        rx.flush { pages.add(it) }
        val page = pages.single()
        assertEquals(2400, page.baud)
        assertEquals(1_234_567, page.address)
        assertTrue(page.alpha.startsWith("LODESTONE POCSAG TEST"))
    }

    @Test fun decodesTheSharedFixture() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/pocsag/test-1200.wav")) { "fixture" }.readBytes()
        assertEquals("the same bytes as the Rust fixture", -229769371015879373L, digest(bytes))
        val rx = Receiver(12_000)
        val pages = ArrayList<Message>()
        for (s in fixtureSamples(bytes)) rx.push(s) { pages.add(it) }
        rx.flush { pages.add(it) }
        assertEquals(1, pages.size)
        val p = pages[0]
        assertEquals(1_234_567, p.address)
        assertEquals(3, p.function)
        assertEquals(1200, p.baud)
        assertTrue(p.alpha.startsWith("LODESTONE POCSAG TEST"))
    }
}

internal fun fixtureSamples(bytes: ByteArray): ShortArray {
    assertTrue("a WAV header", bytes.size > 44)
    val n = (bytes.size - 44) / 2
    val out = ShortArray(n)
    for (i in 0 until n) {
        val lo = bytes[44 + i * 2].toInt() and 0xFF
        val hi = bytes[44 + i * 2 + 1].toInt()
        out[i] = ((hi shl 8) or lo).toShort()
    }
    return out
}
