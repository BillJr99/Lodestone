// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.acars

import dev.lodestone.companion.repoFile
import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.FrameClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The capture thread resamples 48 kHz phone audio to 12 kHz and decodes the shared fixture. */
class AcarsControllerTest {
    private fun readWav(name: String): ShortArray {
        val bytes = ByteBuffer.wrap(repoFile("tools/lodestone/tests/acars/$name.wav").readBytes())
            .order(ByteOrder.LITTLE_ENDIAN)
        fun tag(): String = ByteArray(4).also { bytes.get(it) }.decodeToString()
        require(tag() == "RIFF")
        bytes.int
        require(tag() == "WAVE")
        var rate = 0
        while (bytes.remaining() >= 8) {
            val id = tag()
            val length = bytes.int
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

    /** The 24 kHz fixture as if a 48 kHz microphone heard it: each sample held for two input samples. */
    private fun fixtureAt48k(name: String): AudioSource {
        val samples = readWav(name)
        return object : AudioSource {
            private var frame = 0
            private var done = false
            override fun start(rateHz: Int) {
                check(rateHz == 48_000) { "only 48 kHz" }
            }
            override fun read(into: ShortArray): Int {
                if (frame >= samples.size * 2) {
                    done = true
                    return -1
                }
                for (i in into.indices) {
                    into[i] = samples[(frame / 2).coerceAtMost(samples.size - 1)]
                    frame++
                }
                return into.size
            }
            override fun routedName() = "Fake input"
            override fun frameClock(framesRead: Long) = FrameClock(framesRead, 0, 0)
            override fun stop() {}
            override fun close() { check(done || frame > 0) }
        }
    }

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test fun decodesTheDownlinkFixtureFromResampledCapture() {
        val controller = AcarsController({ fixtureAt48k("acars_downlink") })
        try {
            controller.startListening()
            await("the decoded frame") { controller.state.value.frames.isNotEmpty() || !controller.state.value.listening }
            val state = controller.state.value
            assertTrue("no frame decoded: $state", state.frames.isNotEmpty())
            val frame = state.frames.first()
            assertEquals("C-FTJO", frame.reg)
            assertEquals("AC0123", frame.flight)
            assertEquals("HELLO FERRITE 0123456789", frame.text)
            assertTrue(frame.crcOk)
        } finally {
            controller.close()
        }
    }

    @Test fun namesBothRatesWhenTheDeviceRejectsBoth() {
        val input = object : AudioSource {
            override fun start(rateHz: Int) { error("unsupported") }
            override fun read(into: ShortArray): Int = -1
            override fun routedName() = "Fake"
            override fun frameClock(framesRead: Long) = FrameClock(framesRead, 0, 0)
            override fun stop() {}
            override fun close() {}
        }
        val controller = AcarsController({ input })
        try {
            controller.startListening()
            await("the rate error") { controller.state.value.error != null }
            val error = controller.state.value.error!!
            assertTrue("the error names 48 kHz: $error", error.contains("48000"))
            assertTrue("the error names 44.1 kHz: $error", error.contains("44100"))
            assertTrue("not listening", !controller.state.value.listening)
        } finally {
            controller.close()
        }
    }
}
