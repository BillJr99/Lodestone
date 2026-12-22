// Copyright (c) 2018 Kārlis Goba
// SPDX-License-Identifier: MIT
// Ported from ft8_lib at 9fec6ca. See THIRD-PARTY-LICENSES.md.
package dev.lodestone.companion.ft8

enum class Ft8Mode(val symbolPeriod: Double, val slotMillis: Long) {
    Ft8(0.160, 15_000),
    Ft4(0.048, 7_500),
}

data class Decoded(
    val text: String,
    val freqHz: Double,
    val rawTimeSec: Double,
    val dtSeconds: Double,
    val syncScore: Double,
    val score: Int,
)

internal fun displayTime(rawTimeSec: Double, mode: Ft8Mode): Double = rawTimeSec - .5 - mode.symbolPeriod

/** Local receive decoder. Each call analyzes one 12 kHz audio slot. */
class Ft8Decoder {
    @Volatile private var callsigns = CallsignTable()

    fun reset() {
        callsigns = CallsignTable()
    }

    fun decode(samples12k: FloatArray, mode: Ft8Mode): List<Decoded> =
        decodeAtSampleRate(samples12k, mode, SAMPLE_RATE)

    // Pinned reference files also include native 6.4 kHz FT8 recordings.
    internal fun decodeAtSampleRate(samples: FloatArray, mode: Ft8Mode, sampleRate: Int): List<Decoded> {
        require(sampleRate == SAMPLE_RATE || (sampleRate == 6400 && mode == Ft8Mode.Ft8))
        val calls = callsigns
        val waterfall = Waterfall(mode, samples, sampleRate)
        if (waterfall.blocks == 0) return emptyList()
        val payloads = ArrayList<ByteArray>()
        val recovered = ArrayList<Pair<Candidate, ByteArray>>()
        for (candidate in candidates(waterfall)) {
            val payload = decodeCandidate(waterfall, candidate) ?: continue
            if (payloads.any { it.contentEquals(payload) }) continue
            payloads.add(payload)
            recovered.add(candidate to payload)
            if (payloads.size == 50) break
        }
        return synchronized(calls) {
            val decoded = recovered.mapNotNull { (candidate, payload) ->
                val text = unpackMessage(payload, calls) ?: return@mapNotNull null
                val frequency = (waterfall.firstBin + candidate.freq + candidate.freqSub * .5) / mode.symbolPeriod
                val time = (candidate.time + candidate.timeSub * .5) * mode.symbolPeriod
                Decoded(text, frequency, time, displayTime(time, mode), candidate.score * .5, candidate.score)
            }
            calls.age()
            decoded
        }
    }
}
