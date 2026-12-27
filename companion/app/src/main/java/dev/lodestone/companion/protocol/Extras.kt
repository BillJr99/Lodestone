// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import kotlin.math.*

/** A channel as READ_MANY gives it: number (u16), zone (u16), receive frequency (u32, 10 Hz) and a 16-byte name at offset 8. */
data class Channel(val number: Int, val zone: Int, val freq10Hz: Long, val name: String) {
    val freqMhz: Double get() = freq10Hz / 100_000.0
    companion object {
        const val WHAT = 2
        fun parseRecord(index: Int, rec: ByteArray): Channel {
            val r = Reader(rec)
            r.u16(); val zone = r.u16(); val rx = r.u32()
            val name = if (rec.size >= 24) String(rec.copyOfRange(8, 24), Charsets.US_ASCII).trimEnd('\u0000', ' ') else ""
            return Channel(index, zone, rx, name)
        }

        /** READ_MANY's answer: the next index to ask from (u16), then each record held: index (u16), length (u8), the record. */
        fun parseMany(d: ByteArray): Pair<Int, List<Channel>> {
            val r = Reader(d)
            val next = r.u16()
            val out = ArrayList<Channel>()
            while (r.left >= 3) { val i = r.u16(); val n = r.u8(); out.add(parseRecord(i, r.bytes(n))) }
            return next to out
        }
    }
}

/** A saved radio GPS waypoint (LINK-55, GPS-10). */
data class GpsWaypoint(val index: Int, val name: String, val latitude: Double, val longitude: Double, val source: Int) {
    val sourceName: String get() = listOf("Mark", "APRS", "Link", "Grid").getOrElse(source) { "Unknown" }

    fun recordBytes(): ByteArray {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        require(source in 0..3)
        val nameBytes = name.toByteArray(Charsets.US_ASCII).copyOf(RECORD_LEN - 9)
        return Writer().bytes(nameBytes)
            .u32(Math.round(latitude * 1e7).toInt().toLong() and 0xFFFFFFFFL)
            .u32(Math.round(longitude * 1e7).toInt().toLong() and 0xFFFFFFFFL)
            .u8(source)
            .toBytes()
    }

    companion object {
        const val WHAT = 9
        const val MAX = 2032
        const val RECORD_LEN = 25

        fun parseRecord(index: Int, rec: ByteArray): GpsWaypoint {
            require(index in 0 until MAX)
            require(rec.size == RECORD_LEN) { "waypoint record must be $RECORD_LEN bytes" }
            val r = Reader(rec)
            val name = String(r.bytes(16), Charsets.US_ASCII).trimEnd('\u0000', ' ')
            val latitude = r.i32() / 1e7
            val longitude = r.i32() / 1e7
            val source = r.u8()
            require(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "waypoint coordinates are out of range" }
            require(source in 0..3) { "unknown waypoint source" }
            return GpsWaypoint(index, name, latitude, longitude, source)
        }

        /** READ_MANY's answer: the next index, then each held waypoint as index, length and record. */
        fun parseMany(d: ByteArray): Pair<Int, List<GpsWaypoint>> {
            val r = Reader(d)
            val next = r.u16()
            val out = ArrayList<GpsWaypoint>()
            while (r.left > 0) {
                require(r.left >= 3) { "truncated waypoint list" }
                val index = r.u16()
                val length = r.u8()
                out.add(parseRecord(index, r.bytes(length)))
            }
            return next to out
        }
    }
}

/** A station from the heard list (HEARD, LINK-44). */
data class Station(val call: String, val symbol: String, val agoSeconds: Long, val times: Int, val lat: Double?, val lon: Double?, val via: String, val comment: String) {
    companion object {
        val SYMBOLS = listOf("Car", "Home", "Digi", "WX", "HT", "iGate", "Truck", "Boat")

        fun parseOne(r: Reader): Station {
            val flags = r.u8(); val call = r.text()
            val sym = r.u8(); val ago = r.u32(); val times = r.u16()
            var lat: Double? = null; var lon: Double? = null
            if (flags and 1 != 0) { lat = r.i32() / 1e7; lon = r.i32() / 1e7 }
            if (flags and 2 != 0) r.bytes(4)
            if (flags and 4 != 0) r.bytes(4)
            val via = r.text(); val comment = r.text()
            return Station(call, SYMBOLS.getOrElse(sym) { "?" }, ago, times, lat, lon, via, comment)
        }

        /** HEARD's answer: the count, then as many stations as fit. */
        fun parsePage(d: ByteArray): Pair<Int, List<Station>> {
            val r = Reader(d)
            val n = r.u8()
            val out = ArrayList<Station>()
            while (r.left > 0) out.add(parseOne(r))
            return n to out
        }

        fun write(w: Writer, s: Station) {
            val has = s.lat != null && s.lon != null
            w.u8(if (has) 1 else 0).text(s.call).u8(SYMBOLS.indexOf(s.symbol).coerceAtLeast(0)).u32(s.agoSeconds).u16(s.times)
            if (has) w.u32(Math.round(s.lat!! * 1e7).toInt().toLong() and 0xFFFFFFFFL).u32(Math.round(s.lon!! * 1e7).toInt().toLong() and 0xFFFFFFFFL)
            w.text(s.via).text(s.comment)
        }
    }
}

/** Distance and bearing between two points, for the stations list and the radar. */
object Geo {
    private const val EARTH_KM = 6371.0
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 2 * EARTH_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** Initial bearing in degrees clockwise from north, 0 to 360. */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2); val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    fun compass(deg: Double): String = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[((deg + 22.5) / 45).toInt() % 8]
}

/** The Live View text (UI request): a more flag, then the radio's screen as text lines. */
object LiveView {
    fun parse(d: ByteArray): List<String> = if (d.isEmpty()) emptyList() else String(d, 1, d.size - 1, Charsets.US_ASCII).split('\n').dropLastWhile { it.isEmpty() }
}

/** SSTV modes the radio sends (its Send list) and their transmit times. */
enum class SstvMode(val label: String, val vis: Int, val seconds: Int) {
    Robot36("Robot 36", 8, 36), MartinM1("Martin M1", 44, 114), ScottieS1("Scottie S1", 60, 110), PD90("PD90", 99, 90), PD120("PD120", 95, 126);
    val radioSends get() = this != PD120
}

object SstvImage {
    const val WIDTH = 320
    const val HEIGHT = 256
    /** The largest rectangle with the radio's 5:4 shape that fits [w] x [h], centred: x, y, width, height of the crop. */
    fun crop(w: Int, h: Int): IntArray {
        val targetW = if (w * HEIGHT >= h * WIDTH) h * WIDTH / HEIGHT else w
        val targetH = if (w * HEIGHT >= h * WIDTH) h else w * HEIGHT / WIDTH
        return intArrayOf((w - targetW) / 2, (h - targetH) / 2, targetW, targetH)
    }
}
