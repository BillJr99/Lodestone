// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** The frequency kinds the extract keeps, in the plan's order (ExecPlan step 4). */
object AirportKinds {
    val LIST = listOf("UNIC", "A/D", "APP", "APP/DEP", "CTAF", "CTAF/UNICOM", "AWOS", "ASOS")

    /**
     * The kind a raw OurAirports `type` keeps, or null to drop the row: a whole-string case-insensitive match
     * on UNIC, A/D, APP, APP/DEP, CTAF or CTAF/UNICOM, else any type containing ASOS, else any containing AWOS.
     * The generator applies this rule; the shipping app reads its output.
     */
    fun keptKind(rawType: String): String? {
        val text = rawType.lowercase()
        EXACT[text]?.let { return it }
        if ("asos" in text) return "ASOS"
        if ("awos" in text) return "AWOS"
        return null
    }

    private val EXACT = linkedMapOf(
        "unic" to "UNIC",
        "a/d" to "A/D",
        "app" to "APP",
        "app/dep" to "APP/DEP",
        "ctaf" to "CTAF",
        "ctaf/unicom" to "CTAF/UNICOM",
    )

    fun rank(kind: String): Int = LIST.indexOf(kind).let { if (it < 0) LIST.size else it }

    /** The kind a 10 Hz frequency keeps when two kinds carry it: CTAF over UNIC, else the earlier kind. */
    fun winner(a: String, b: String): String {
        if (setOf(a, b) == setOf("CTAF", "UNIC")) return "CTAF"
        return if (rank(a) <= rank(b)) a else b
    }
}

/** One kept frequency of one US airport, as the asset stores it. */
data class AirportFreq(
    val ident: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val freq10Hz: Long,
    val kind: String,
)

/** One airport the picker offers. */
data class NearbyAirport(val ident: String, val name: String, val lat: Double, val lon: Double, val miles: Double)

/**
 * The phone's copy of the US airport frequency extract: public-domain OurAirports data, filtered and pinned at
 * build time by tools/lodestone/airports/build-airport-extract.py. [load] refuses a file over [MAX_BYTES], a bad
 * header, a header whose pin or histogram is not [COMMIT] and [HISTOGRAM], or a body that does not parse, and
 * then returns null: a refused asset is never used and nothing is written. The radio never holds this data.
 */
class AirportExtract private constructor(private val records: List<AirportFreq>) {
    val size: Int get() = records.size

    /** The kept rows of [ident], ordered by frequency then kind. */
    fun rows(ident: String): List<AirportFreq> =
        records.filter { it.ident == ident }.sortedWith(compareBy({ it.freq10Hz }, { AirportKinds.rank(it.kind) }))

    /**
     * The confirmed set (ExecPlan step 7): one row per 10 Hz frequency with the winning kind, the frequencies in
     * [held] dropped, ordered by frequency then kind, at most [CAP].
     */
    fun confirmed(ident: String, held: Set<Long>): List<AirportFreq> {
        val byFreq = LinkedHashMap<Long, AirportFreq>()
        for (r in rows(ident)) {
            val cur = byFreq[r.freq10Hz]
            byFreq[r.freq10Hz] = if (cur == null) r else cur.copy(kind = AirportKinds.winner(cur.kind, r.kind))
        }
        return byFreq.values
            .filter { it.freq10Hz !in held }
            .sortedWith(compareBy({ it.freq10Hz }, { AirportKinds.rank(it.kind) }))
            .take(CAP)
    }

    /** The airports within [RADIUS_MILES] miles of the fix, nearest first, at most [OFFERED]; ties by ident. */
    fun nearest(lat: Double, lon: Double): List<NearbyAirport> {
        val byIdent = LinkedHashMap<String, AirportFreq>()
        for (r in records) byIdent.putIfAbsent(r.ident, r)
        return byIdent.values
            .map { NearbyAirport(it.ident, it.name, it.lat, it.lon, miles(lat, lon, it.lat, it.lon)) }
            .filter { it.miles <= RADIUS_MILES }
            .sortedWith(compareBy({ it.miles }, { it.ident }))
            .take(OFFERED)
    }

    companion object {
        const val MAGIC = "LSAF"
        const val VERSION = 1
        const val COMMIT_LEN = 40
        /** The shipped asset, header included, is at most this many bytes. */
        const val MAX_BYTES = 1_048_576
        /** A record is 17 bytes at least (ident length, ident, name length, 12 bytes of position and frequency, kind), so a body over this many is refused before it allocates. */
        const val MAX_RECORDS = MAX_BYTES / 17
        /** Ports and airports further than this many miles are not offered. */
        const val RADIUS_MILES = 25.0
        /** How many airports the picker lists. */
        const val OFFERED = 5
        /** How many frequencies one confirm writes at most. */
        const val CAP = 8
        /** Great-circle statute miles use this many miles per radian. */
        const val EARTH_MILES = 3_958.8

        /** The pinned public-domain commit the asset was built from. */
        const val COMMIT = "21987acd95a115b5eed0238bf2a7efc07dbfd767"

        /**
         * The type histogram of every US frequency row at that commit: the raw type string to its count, sorted
         * by the type bytes. The extract header carries the same pairs and the test checks the two agree.
         */
        val HISTOGRAM: Map<String, Int> = mapOf(
            "A/D" to 1593,
            "A/G" to 11,
            "AAS" to 11,
            "ACC" to 3,
            "ACP" to 10,
            "APP" to 235,
            "APP (E)" to 1,
            "APP (W)" to 1,
            "APP/DEP" to 4,
            "APP/DEP Backup" to 1,
            "APP/DEP Backup2" to 1,
            "APPR" to 2,
            "APRCH" to 1,
            "ARCAL" to 1,
            "ARR" to 7,
            "ARTC" to 18,
            "ASOS" to 514,
            "ATIS" to 556,
            "ATIS/AWOS" to 1,
            "AWOS" to 967,
            "AWOS-3" to 2,
            "AWOS-3P" to 1,
            "App/Dep" to 2,
            "Appr & dep" to 1,
            "Awos" to 1,
            "C/D" to 1,
            "CLD" to 598,
            "CLNC DEL" to 1,
            "CLRD" to 1,
            "CLRN" to 1,
            "CLSB" to 3,
            "CNTR" to 1089,
            "COMD POST" to 1,
            "CTAF" to 1409,
            "CTAF FSS" to 1,
            "CTAF/UNICOM" to 3,
            "CTAF/UNICOM:" to 1,
            "CTR" to 11,
            "D-ATIS" to 1,
            "DEP" to 194,
            "DEP (E)" to 1,
            "DEP (W)" to 1,
            "DEPT" to 1,
            "EMERG" to 3,
            "EMR" to 2,
            "FCC" to 2,
            "FSS" to 170,
            "GCA" to 6,
            "GCCD" to 16,
            "GCO" to 6,
            "GND" to 640,
            "GROUND" to 1,
            "GTE" to 2,
            "HARE" to 1,
            "HEL" to 1,
            "ILS RWY14" to 1,
            "INFO" to 23,
            "MISC" to 157,
            "MULT" to 6,
            "Military tower" to 1,
            "Mill center" to 1,
            "OPS" to 191,
            "PMSV" to 121,
            "POST" to 81,
            "PTD" to 86,
            "RCO" to 33,
            "RDO" to 946,
            "RDR" to 1,
            "RFSS" to 10,
            "RMP" to 4,
            "SFA" to 4,
            "STAR" to 10,
            "TFC" to 1,
            "TOWER/CTAF" to 1,
            "TWR" to 696,
            "TWR2" to 1,
            "UNIC" to 2740,
            "UNICOM" to 9,
            "Unicom" to 1,
            "WHIDBEY  APP/DEP" to 1,
            "WX ASOS" to 1,
            "WXAS" to 2,
            "asos" to 1,
            "ukn" to 1,
        )

        /** Great-circle statute miles by haversine, the Earth's radius [EARTH_MILES]. */
        fun miles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_MILES * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }

        /** Reads and checks the asset; null when it is too large, malformed, or not the pinned build. */
        fun load(stream: InputStream): AirportExtract? = runCatching { parse(stream.readBytes()) }.getOrNull()

        /** The asset the app ships: `assets/airports/us-airport-freqs.bin`. */
        const val ASSET = "airports/us-airport-freqs.bin"

        private fun parse(bytes: ByteArray): AirportExtract? {
            if (bytes.size > MAX_BYTES) return null
            if (bytes.size < 12 + COMMIT_LEN) return null
            if (String(bytes, 0, 4, Charsets.US_ASCII) != MAGIC) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(4)
            if (buf.int != VERSION) return null
            val pin = String(bytes, 8, COMMIT_LEN, Charsets.US_ASCII)
            if (pin != COMMIT) return null
            buf.position(8 + COMMIT_LEN)
            val histCount = buf.int
            if (histCount != HISTOGRAM.size) return null
            val seen = HashMap<String, Int>(histCount)
            repeat(histCount) {
                val len = buf.get().toInt() and 0xFF
                if (len == 0 || buf.remaining() < len + 4) return null
                val raw = ByteArray(len).also { buf.get(it) }
                seen[String(raw, Charsets.UTF_8)] = buf.int
            }
            if (seen != HISTOGRAM) return null
            val recordCount = buf.int
            if (recordCount < 0) return null
            val out = ArrayList<AirportFreq>(minOf(recordCount, MAX_RECORDS))
            repeat(recordCount) {
                val identLen = buf.get().toInt() and 0xFF
                if (identLen == 0 || buf.remaining() < identLen + 2) return null
                val ident = String(ByteArray(identLen).also { buf.get(it) }, Charsets.US_ASCII)
                val nameLen = buf.get().toInt() and 0xFF
                val nameHi = buf.get().toInt() and 0xFF
                val n = nameLen or (nameHi shl 8)
                if (buf.remaining() < n + 12 + 1) return null
                val name = String(ByteArray(n).also { buf.get(it) }, Charsets.UTF_8)
                val lat = buf.int / 1e7
                val lon = buf.int / 1e7
                val freq = buf.int.toLong() and 0xFFFF_FFFFL
                val kindIndex = buf.get().toInt() and 0xFF
                if (kindIndex >= AirportKinds.LIST.size) return null
                out.add(AirportFreq(ident, name, lat, lon, freq, AirportKinds.LIST[kindIndex]))
            }
            if (buf.hasRemaining()) return null
            return AirportExtract(out)
        }
    }
}
