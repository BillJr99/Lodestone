// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.sat

/**
 * The radio's satellite records on the link, byte for byte as crates/ferrite-core/src/sat/wire.rs has them
 * (`what::SAT`, 152 bytes, and `what::SAT_INFO`, 16 bytes; little-endian throughout). The radio checks every record it
 * is sent the same way [decode] does (SAT-2, SAT-13), so a record this app would refuse never leaves the phone.
 *
 * `what::SAT`: 0 status (0 active), 1 flags (bit 0 half duplex, bit 1 Doppler on the 70 cm side only), 2 transponders
 * used (0-5), 3 zero, 4-7 NORAD catalogue number (u32: numbers above 99999 fit), 8-23 name (printable ASCII,
 * NUL-padded), 24-27 epoch (seconds since 2000-01-01 UTC), 28-29 epoch milliseconds, 30-31 zero, 32-47 inclination,
 * RAAN, argument of perigee, mean anomaly (u32 each, 1e-7 degree), 48-51 eccentricity (1e-7), 52-55 mean motion
 * (1e-8 revolution a day), 56-59 B* (f32 bits), 60-71 optional pass, then 16 bytes per transponder: uplink u32
 * (10 Hz, 0 receive only), downlink u32 (10 Hz), access tone u16 (0.1 Hz), arming tone u16 (0.1 Hz), kind u8, 3 zero.
 * Pass: 60-63 rise (u32 seconds since 1970-01-01 UTC), 64-65 duration, 66-67 peak offset (u16 seconds each),
 * 68 peak elevation in degrees, 69 rise and 70 set azimuth in 2° units, 71 tag 1. All twelve bytes are zero without a pass.
 */
object SatWire {
    const val REC_LEN = 152
    const val INFO_LEN = 16
    const val TPS = 5
    const val HD = 1
    const val UHF_ONLY = 2
    const val NO_DECL = 0x7FFF
    // Leave room for the radio's final 15-second track step without overflowing its clock.
    private const val MAX_PASS_LOS = 0xFFFF_FFFFL - 15
    /** Seconds from 1970 to 2000-01-01 00:00 UTC. */
    const val Y2000 = 946_684_800L

    /** The record's integers (what the radio keeps), from an element set. */
    data class Wire(
        val status: Int, val flags: Int, val norad: Long, val name: String,
        val epoch: Long, val epochMs: Int, val incl: Long, val raan: Long, val argp: Long, val ma: Long, val ecc: Long, val n: Long, val bstarBits: Int,
        val tps: List<Transponder>,
    )

    private fun e7(deg: Double): Long = Math.round(((deg % 360.0) + 360.0) % 360.0 * 1e7).let { if (it >= 3_600_000_000L) it - 3_600_000_000L else it }

    fun toWire(s: Satellite): Wire {
        val e = s.elements
        val secs = Math.floorDiv(e.epochMicros, 1_000_000L)
        val ms = (Math.floorMod(e.epochMicros, 1_000_000L) / 1000).toInt()
        return Wire(
            status = 0, flags = s.flags and (HD or UHF_ONLY), norad = e.norad.toLong(), name = s.shortName,
            epoch = secs - Y2000, epochMs = ms,
            incl = Math.round(e.inclDeg * 1e7), raan = e7(e.raanDeg), argp = e7(e.argpDeg), ma = e7(e.maDeg),
            ecc = Math.round(e.ecc * 1e7), n = Math.round(e.meanMotion * 1e8), bstarBits = java.lang.Float.floatToRawIntBits(e.bstar.toFloat()),
            tps = s.transponders.take(TPS),
        )
    }

    fun encode(s: Satellite): ByteArray = encode(toWire(s))

    fun encode(s: Satellite, passes: List<SatPass>, now: Long): ByteArray {
        val b = encode(s)
        val pass = passes.asSequence().filter {
            it.norad == s.norad && it.los > now && it.aos in 1L..MAX_PASS_LOS && it.los <= MAX_PASS_LOS &&
                it.durationS in 1L..0xFFFFL && it.maxEl.isFinite() && it.aosAz.isFinite() && it.losAz.isFinite()
        }.minByOrNull { it.aos } ?: return b
        val peakOffset = if (pass.tca in pass.aos..pass.los) pass.tca - pass.aos else pass.durationS / 2
        put32(b, 60, pass.aos)
        put16(b, 64, pass.durationS.toInt())
        put16(b, 66, peakOffset.toInt())
        b[68] = Math.round(pass.maxEl.coerceIn(0.0, 90.0)).toByte()
        b[69] = azimuth2(pass.aosAz)
        b[70] = azimuth2(pass.losAz)
        b[71] = 1
        return b
    }

    private fun azimuth2(degrees: Double): Byte = Math.floorMod(Math.round(degrees / 2.0), 180L).toByte()

    fun encode(w: Wire): ByteArray {
        val b = ByteArray(REC_LEN)
        b[0] = w.status.toByte(); b[1] = w.flags.toByte(); b[2] = w.tps.size.coerceAtMost(TPS).toByte()
        put32(b, 4, w.norad)
        val name = w.name.toByteArray(Charsets.US_ASCII)
        require(name.isNotEmpty() && name.size <= 16 && name.all { it in 0x20..0x7E }) { "name: 1 to 16 printable characters" }
        name.copyInto(b, 8)
        put32(b, 24, w.epoch); put16(b, 28, w.epochMs)
        listOf(w.incl, w.raan, w.argp, w.ma, w.ecc, w.n, w.bstarBits.toLong() and 0xFFFF_FFFFL).forEachIndexed { k, v -> put32(b, 32 + 4 * k, v) }
        w.tps.take(TPS).forEachIndexed { k, t ->
            val o = 72 + 16 * k
            put32(b, o, Math.round(t.upHz / 10.0)); put32(b, o + 4, Math.round(t.downHz / 10.0))
            put16(b, o + 8, t.toneDeci); put16(b, o + 10, t.armDeci); b[o + 12] = t.kind.code.toByte()
        }
        return b
    }

    /** A record read back, checked as the radio's `wire::decode` checks it: the reason when it is not one. */
    fun decode(b: ByteArray): Result<Wire> {
        fun bad(why: String) = Result.failure<Wire>(IllegalArgumentException(why))
        if (b.size != REC_LEN) return bad("a satellite record is 152 bytes")
        if (b[0].toInt() !in 0..2) return bad("status: 0 active, 1 inactive, 2 unknown")
        val ntp = b[2].toInt() and 0xFF
        if (ntp > TPS) return bad("5 transponders at most")
        val nameBytes = b.copyOfRange(8, 24)
        val n = nameBytes.indexOfFirst { it.toInt() == 0 }.let { if (it < 0) 16 else it }
        if (n == 0 || !nameBytes.take(n).all { it in 0x20..0x7E } || nameBytes.drop(n).any { it.toInt() != 0 }) return bad("name: 1 to 16 printable characters")
        val w = { k: Int -> get32(b, 32 + 4 * k) }
        val epochMs = get16(b, 28)
        val bst = java.lang.Float.intBitsToFloat(w(6).toInt())
        if (w(5) == 0L || w(4) >= 10_000_000L || w(0) > 1_800_000_000L || epochMs > 999 || !bst.isFinite()) return bad("elements out of range")
        val tps = (0 until ntp).map { k ->
            val o = 72 + 16 * k
            val kind = TpKind.entries.firstOrNull { it.code == b[o + 12].toInt() } ?: return bad("transponder kind: 0 voice, 1 APRS, 2 beacon")
            val t = Transponder(get32(b, o) * 10, get32(b, o + 4) * 10, get16(b, o + 8), get16(b, o + 10), kind)
            if (!t.inBand) return bad("transponders: 144-148 and 430-440 MHz only (SAT-13)")
            if (t.toneDeci > 2_541 || t.armDeci > 2_541) return bad("tones: 254.1 Hz at most")
            t
        }
        if ((60 until 72).any { b[it].toInt() != 0 }) {
            val aos = get32(b, 60)
            val duration = get16(b, 64)
            if (b[71].toInt() != 1 || aos == 0L || duration == 0 || aos + duration > MAX_PASS_LOS ||
                get16(b, 66) > duration || (b[68].toInt() and 0xFF) > 90 ||
                (b[69].toInt() and 0xFF) >= 180 || (b[70].toInt() and 0xFF) >= 180
            ) return bad("invalid phone pass")
        }
        return Result.success(Wire(b[0].toInt(), b[1].toInt() and (HD or UHF_ONLY), get32(b, 4), String(nameBytes, 0, n, Charsets.US_ASCII),
            get32(b, 24), epochMs, w(0), w(1), w(2), w(3), w(4), w(5), w(6).toInt(), tps))
    }

    /** `what::SAT_INFO`: declination in 0.1 degree (null none), when the data was built and when it was written (UTC seconds). */
    data class Info(val decl: Int?, val stamp: Long, val written: Long)

    fun encodeInfo(i: Info): ByteArray {
        val b = ByteArray(INFO_LEN)
        // Sweep item 9: the radio (and decodeInfo) refuse a declination outside -180.0..180.0, so never write one.
        val decl = i.decl?.coerceIn(-1_800, 1_800) ?: NO_DECL
        put16(b, 0, decl and 0xFFFF)
        put32(b, 4, i.stamp); put32(b, 8, i.written)
        return b
    }

    fun decodeInfo(b: ByteArray): Result<Info> {
        if (b.size != INFO_LEN) return Result.failure(IllegalArgumentException("the satellite info is 16 bytes"))
        val d = get16(b, 0).toShort().toInt()
        if (d != NO_DECL && kotlin.math.abs(d) > 1_800) return Result.failure(IllegalArgumentException("declination: -180.0 to 180.0 degrees"))
        return Result.success(Info(if (d == NO_DECL) null else d, get32(b, 4), get32(b, 8)))
    }

    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Long) { for (k in 0 until 4) b[o + k] = (v shr (8 * k)).toByte() }
    private fun get16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun get32(b: ByteArray, o: Int): Long = (0 until 4).fold(0L) { a, k -> a or ((b[o + k].toLong() and 0xFF) shl (8 * k)) }
}
