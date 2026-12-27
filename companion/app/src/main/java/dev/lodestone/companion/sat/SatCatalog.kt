// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.json.JSONArray
import org.json.JSONObject

/** A transponder's use, the radio's `Kind` (crates/ferrite-core/src/sat/mod.rs): 0 voice, 1 APRS, 2 beacon (receive only). */
enum class TpKind(val code: Int, val label: String) { Voice(0, "Voice"), Aprs(1, "APRS"), Beacon(2, "Beacon") }

/**
 * One transponder as the radio keeps it: uplink and downlink in Hz (uplink 0 = receive only), the uplink's access tone
 * and arming tone in 0.1 Hz (0 none), its use, and where it came from.
 */
data class Transponder(val upHz: Long, val downHz: Long, val toneDeci: Int = 0, val armDeci: Int = 0, val kind: TpKind = TpKind.Voice, val label: String = "") {
    /** SAT-13: both frequencies (where set) within 144-148 or 430-440 MHz. */
    val inBand: Boolean get() = Bands.ok(downHz) && (upHz == 0L || Bands.ok(upHz))
    /** Uplink and downlink on different bands (V/U or U/V). */
    val crossBand: Boolean get() = upHz != 0L && Bands.vhf(upHz) != Bands.vhf(downHz)
}

object Bands {
    fun vhf(hz: Long) = hz in 144_000_000L..148_000_000L
    fun uhf(hz: Long) = hz in 430_000_000L..440_000_000L
    fun ok(hz: Long) = vhf(hz) || uhf(hz)
}

/** A satellite ready for the radio: its elements, a name of up to 16 printable characters, its transponders (up to 5). */
data class Satellite(
    val elements: OrbitElements,
    val shortName: String,
    val transponders: List<Transponder>,
    /** Where the transponders came from: "SatNOGS DB", "custom" or "none". */
    val source: String,
    val flags: Int = 0,
) {
    val norad get() = elements.norad
}

/** A user's own entry for one satellite: it replaces whatever SatNOGS has for that catalogue number. */
data class CustomEntry(val norad: Int, val name: String?, val transponders: List<Transponder>) {
    fun toJson(): JSONObject = JSONObject().put("norad", norad).put("name", name ?: JSONObject.NULL).put("transponders", JSONArray().also { a ->
        transponders.forEach { t -> a.put(JSONObject().put("up", t.upHz).put("down", t.downHz).put("tone", t.toneDeci).put("arm", t.armDeci).put("kind", t.kind.code).put("label", t.label)) }
    })

    companion object {
        fun listToJson(list: List<CustomEntry>): String = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }.toString()
        fun listFromJson(text: String?): List<CustomEntry> {
            if (text.isNullOrBlank()) return emptyList()
            return try {
                val a = JSONArray(text)
                (0 until a.length()).mapNotNull { i ->
                    val o = a.optJSONObject(i) ?: return@mapNotNull null
                    val tps = o.optJSONArray("transponders") ?: JSONArray()
                    CustomEntry(o.getInt("norad"), o.optString("name").takeIf { !o.isNull("name") && it.isNotBlank() }, (0 until tps.length()).mapNotNull { k ->
                        val t = tps.optJSONObject(k) ?: return@mapNotNull null
                        Transponder(t.optLong("up"), t.getLong("down"), t.optInt("tone"), t.optInt("arm"), TpKind.entries.firstOrNull { it.code == t.optInt("kind") } ?: TpKind.Voice, t.optString("label"))
                    })
                }
            } catch (_: Exception) { emptyList() }
        }
    }
}

/**
 * SatNOGS DB transmitters (https://db.satnogs.org/api/transmitters/, CC BY-SA 4.0, Libre Space Foundation and
 * contributors) as the radio's transponders. Only what this FM radio can use is kept, alive and active, on 2 m or
 * 70 cm (SAT-13): FM voice through a transceiver or transponder (Voice), 1200 baud AFSK with an uplink (APRS),
 * and FM or 1200 baud AFSK downlinks with no uplink (Beacon, receive only). Linear (inverting or wide) transponders,
 * CW, PSK, GMSK and faster data are left out. The access tone is read from the description ("CTCSS 67.0 Hz"),
 * where SatNOGS has one.
 */
object SatNogs {
    /** The standard CTCSS tones in 0.1 Hz. */
    val CTCSS = intArrayOf(670, 693, 719, 744, 770, 797, 825, 854, 885, 915, 948, 974, 1000, 1035, 1072, 1109, 1148, 1188, 1230, 1273, 1318, 1365,
        1413, 1462, 1500, 1567, 1598, 1622, 1655, 1679, 1713, 1738, 1773, 1799, 1835, 1862, 1899, 1928, 1966, 1995, 2035, 2065, 2107, 2181, 2257, 2291, 2336, 2418, 2503, 2541)

    private val TONE = Regex("(?i)\\b(?:ctcss|pl|tone)\\b[^0-9]{0,12}(\\d{2,3}(?:\\.\\d)?)\\s*hz")

    /** The access tone a description names, in 0.1 Hz (0 none or not a standard tone). */
    fun toneFrom(description: String): Int {
        val m = TONE.find(description) ?: return 0
        val v = Math.round((m.groupValues[1].toDoubleOrNull() ?: return 0) * 10).toInt()
        return if (v in CTCSS) v else 0
    }

    /** The whole transmitter list as transponders by catalogue number, in SatNOGS's order. */
    fun parse(text: String): Map<Int, List<Transponder>> {
        val arr = JSONArray(text.trim())
        val out = LinkedHashMap<Int, MutableList<Transponder>>()
        for (k in 0 until arr.length()) {
            val o = arr.optJSONObject(k) ?: continue
            val norad = o.optInt("norad_cat_id", -1).takeIf { it > 0 } ?: continue
            val t = map(o) ?: continue
            out.getOrPut(norad) { ArrayList() }.add(t)
        }
        return out
    }

    /** One SatNOGS transmitter as a transponder, or null when this radio cannot use it. */
    fun map(o: JSONObject): Transponder? {
        if (!o.optBoolean("alive", false) || o.optString("status") != "active") return null
        if (o.optBoolean("invert", false)) return null
        val down = o.optLong("downlink_low", 0L).takeIf { !o.isNull("downlink_low") } ?: return null
        val downHigh = if (o.isNull("downlink_high")) down else o.optLong("downlink_high", down)
        val upLow = if (o.isNull("uplink_low")) 0L else o.optLong("uplink_low", 0L)
        val upHigh = if (o.isNull("uplink_high")) upLow else o.optLong("uplink_high", upLow)
        if (downHigh != down || upHigh != upLow) return null // a linear passband, not a channel
        val mode = o.optString("mode").uppercase()
        val baud = if (o.isNull("baud")) 0.0 else o.optDouble("baud", 0.0)
        val desc = o.optString("description")
        val kind = when {
            (mode == "FM" || mode == "FMN") && baud <= 0.0 -> if (upLow != 0L) TpKind.Voice else TpKind.Beacon
            mode == "AFSK" && baud == 1200.0 -> if (upLow != 0L) TpKind.Aprs else TpKind.Beacon
            else -> return null
        }
        val tp = Transponder(upLow, down, if (kind == TpKind.Voice) toneFrom(desc) else 0, 0, kind, desc.take(40))
        return tp.takeIf { it.inBand }
    }
}

/**
 * Builds the satellite list: CelesTrak's elements, with SatNOGS's transponders (or the user's own entry for that
 * catalogue number, which wins), keeping only satellites with at least one transponder this radio can use and an orbit
 * it can predict.
 */
object SatCatalog {
    /** Arming tones SatNOGS does not list (SAT-10): SO-50's 74.4 Hz, as Ferrite's sample satellites carry it (crates/ferrite-app/src/sat.rs). */
    val ARMING = mapOf(27_607 to 744)

    /** OSCAR names CelesTrak's names do not carry (matched by catalogue number in research.md, 2026-12-05). */
    val KNOWN_NAMES = mapOf(25_544 to "ISS", 43_017 to "AO-91", 43_678 to "PO-101")

    /** A name for the radio (1 to 16 printable ASCII): the OSCAR designation when the name carries one ("SAUDISAT 1C (SO-50)" is "SO-50"). */
    fun shortName(full: String, norad: Int): String {
        KNOWN_NAMES[norad]?.let { return it }
        val clean = full.filter { it.code in 0x20..0x7E }.trim()
        if (clean.startsWith("ISS")) return "ISS"
        val des = Regex("\\(([A-Z]{2,3}-\\d{1,3})\\)").find(clean)?.groupValues?.get(1)
        val name = des ?: clean
        return name.take(16).trim().ifEmpty { norad.toString().take(16) }
    }

    /** Voice first (cross-band before same-band), then APRS, then beacons; no repeats; at most 5. */
    fun order(tps: List<Transponder>): List<Transponder> =
        tps.distinctBy { Triple(it.upHz, it.downHz, it.kind) }
            .sortedWith(compareBy({ it.kind.code }, { if (it.crossBand) 0 else 1 }))
            .take(5)

    fun build(elements: List<OrbitElements>, satnogs: Map<Int, List<Transponder>>, custom: List<CustomEntry>): List<Satellite> {
        val mine = custom.associateBy { it.norad }
        return elements.distinctBy { it.norad }.mapNotNull { e ->
            if (e.deepSpace) return@mapNotNull null
            val c = mine[e.norad]
            val (raw, source) = if (c != null) c.transponders to "custom" else (satnogs[e.norad] ?: emptyList()) to "SatNOGS DB"
            val tps = order(raw.filter { it.inBand }).map { t ->
                val arm = ARMING[e.norad]
                if (c == null && arm != null && t.kind == TpKind.Voice && t.armDeci == 0 && t.upHz != 0L) t.copy(armDeci = arm) else t
            }
            if (tps.isEmpty()) return@mapNotNull null
            val flags = if (tps[0].crossBand) SatWire.UHF_ONLY else 0
            Satellite(e, (c?.name ?: shortName(e.name, e.norad)).let { shortName(it, -1) }, tps, source, flags)
        }
    }
}
