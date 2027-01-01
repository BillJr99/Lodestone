// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.lodestone.companion.protocol.Geo
import java.util.Locale

/**
 * The phone keeps the whole repeater list (thousands of entries from RepeaterBook or CHIRP files); the radio has
 * little room, so only a small subset chosen from the radio's own position is ever sent to it.
 */
data class Repeater(
    val name: String,
    val rxMhz: Double,
    /** "", "+", "-" or "split". */
    val duplex: String = "",
    val offsetMhz: Double = 0.0,
    /** "", "Tone", "TSQL" or "DTCS". */
    val toneMode: String = "",
    /** The CTCSS tone in Hz, or the DCS code (CHIRP's DtcsCode) when [toneMode] is "DTCS". */
    val toneHz: Double? = null,
    val mode: String = "FM",
    val comment: String = "",
    val city: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    /** CHIRP's Duplex "off": the transmit is inhibited. Never sent to the radio as a transmit channel. */
    val rxOnly: Boolean = false,
) {
    val txMhz: Double get() = when (duplex) { "+" -> rxMhz + offsetMhz; "-" -> rxMhz - offsetMhz; "split" -> offsetMhz; else -> rxMhz }
    val hasPosition get() = lat != null && lon != null
    val key get() = "%s|%.5f".format(Locale.US, name.uppercase(Locale.US), rxMhz)
}

// CHIRP CSV

data class ChirpResult(val repeaters: List<Repeater>, val skipped: Int, val warnings: List<String>, val withPosition: Int)

/**
 * Reads a CHIRP generic CSV (Location, Name, Frequency, Duplex, Offset, Tone, rToneFreq, cToneFreq, DtcsCode, ... Mode,
 * ..., Comment). Columns are found by their header names. RepeaterBook's own CSV also carries Latitude and Longitude
 * columns (and Nearest City); when they are there they are kept, and without them a repeater has no position and is
 * never chosen for the radio by distance.
 */
object ChirpCsv {
    fun parse(text: String): ChirpResult {
        val rows = splitCsv(text)
        if (rows.isEmpty()) return ChirpResult(emptyList(), 0, listOf("The file is empty."), 0)
        val header = rows[0].map { it.trim().lowercase() }
        fun col(vararg names: String) = names.firstNotNullOfOrNull { n -> header.indexOf(n).takeIf { it >= 0 } }
        val cFreq = col("frequency", "freq", "output") ?: return ChirpResult(emptyList(), 0, listOf("No Frequency column: this is not a CHIRP CSV."), 0)
        val cName = col("name", "callsign"); val cDup = col("duplex"); val cOff = col("offset"); val cTone = col("tone")
        val cRTone = col("rtonefreq", "tone freq", "pl output tone"); val cMode = col("mode"); val cComment = col("comment")
        val cDtcs = col("dtcscode", "dtcs code", "dcs code")
        val cLat = col("latitude", "lat"); val cLon = col("longitude", "lon", "long"); val cCity = col("nearest city", "city")
        val out = ArrayList<Repeater>(); val warn = ArrayList<String>(); var skipped = 0
        for ((i, row) in rows.drop(1).withIndex()) {
            val line = i + 2
            if (row.all { it.isBlank() }) continue
            fun f(c: Int?) = c?.let { row.getOrNull(it)?.trim() } ?: ""
            val freq = f(cFreq).toDoubleOrNull()
            if (freq == null || freq < 18.0 || freq > 1300.0) { skipped++; if (warn.size < 20) warn.add("Line $line: no usable frequency (\"${f(cFreq)}\")."); continue }
            val duplexRaw = f(cDup)
            // CHIRP's Duplex "off" inhibits the transmit; it is not a simplex channel.
            val rxOnly = duplexRaw.equals("off", ignoreCase = true)
            val duplex = if (duplexRaw == "+" || duplexRaw == "-" || duplexRaw == "split") duplexRaw else ""
            val off = f(cOff).toDoubleOrNull() ?: 0.0
            val lat = f(cLat).toDoubleOrNull()?.takeIf { abs(it) <= 90 }; val lon = f(cLon).toDoubleOrNull()?.takeIf { abs(it) <= 180 }
            val hasPos = lat != null && lon != null && !(lat == 0.0 && lon == 0.0)
            out.add(Repeater(
                name = f(cName).ifBlank { "%.4f".format(Locale.US, freq) }.take(16), rxMhz = freq, duplex = duplex, offsetMhz = off,
                toneMode = f(cTone).let { if (it in listOf("Tone", "TSQL", "DTCS", "Cross")) it else "" },
                // Sweep item 8: a DTCS row carries its code in DtcsCode, not a CTCSS frequency in rToneFreq.
                toneHz = if (f(cTone) == "DTCS") f(cDtcs).toDoubleOrNull() else f(cRTone).toDoubleOrNull(),
                mode = f(cMode).ifBlank { "FM" }, comment = f(cComment), city = f(cCity),
                lat = if (hasPos) lat else null, lon = if (hasPos) lon else null,
                rxOnly = rxOnly,
            ))
        }
        return ChirpResult(out, skipped, warn, out.count { it.hasPosition })
    }

    private fun abs(d: Double) = if (d < 0) -d else d

    /** A small CSV reader: quoted fields, doubled quotes, commas and newlines inside quotes. */
    fun splitCsv(text: String, strict: Boolean = false): List<List<String>> {
        val rows = ArrayList<List<String>>(); var row = ArrayList<String>(); val cur = StringBuilder(); var q = false; var i = 0
        var closed = false
        val s = text.removePrefix("﻿")
        while (i < s.length) {
            val ch = s[i]
            when {
                q && ch == '"' && s.getOrNull(i + 1) == '"' -> { cur.append('"'); i++ }
                ch == '"' -> {
                    if (strict && !q && (closed || cur.isNotEmpty())) return emptyList()
                    q = !q
                    closed = !q
                }
                !q && ch == ',' -> { row.add(cur.toString()); cur.clear(); closed = false }
                !q && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && s.getOrNull(i + 1) == '\n') i++
                    row.add(cur.toString()); cur.clear(); rows.add(row); row = ArrayList(); closed = false
                }
                strict && closed -> return emptyList()
                else -> cur.append(ch)
            }
            i++
        }
        if (strict && q) return emptyList()
        if (cur.isNotEmpty() || row.isNotEmpty() || (strict && closed)) { row.add(cur.toString()); rows.add(row) }
        return rows
    }
}

// Subset selection

/** What the radio may be given: at most [maxCount] repeaters within [radiusKm] of its position, and at most [byteBudget] bytes. */
data class SubsetParams(val radiusKm: Double = 50.0, val maxCount: Int = 20, val byteBudget: Int = 1024, val bytesPer: Int = RECORD_BYTES) {
    companion object {
        /** The radio-side size of one repeater entry the planner assumes: a 16 byte name, frequencies, tone and flags. */
        const val RECORD_BYTES = 32
    }
}

data class Chosen(val repeater: Repeater, val distanceKm: Double, val bearingDeg: Double)

data class SubsetResult(
    val chosen: List<Chosen>, val inRadius: Int, val withoutPosition: Int, val rxOnly: Int, val bytes: Int, val budget: Int,
    /** Why the list stopped: "count", "bytes", "radius" (all in range were taken) or "none". */
    val limit: String,
)

object SubsetSelector {
    /** The nearest repeaters first, kept within the radius, the count cap and the byte budget. Repeaters with no position, and receive-only ones (which cannot be sent as a transmit channel), are never chosen. */
    fun select(all: List<Repeater>, lat: Double, lon: Double, p: SubsetParams): SubsetResult {
        val withPos = all.filter { it.hasPosition && !it.rxOnly }
        val near = withPos.map { Chosen(it, Geo.distanceKm(lat, lon, it.lat!!, it.lon!!), Geo.bearingDeg(lat, lon, it.lat, it.lon)) }
            .filter { it.distanceKm <= p.radiusKm }.sortedWith(compareBy({ it.distanceKm }, { it.repeater.rxMhz }, { it.repeater.name }))
        val perRecord = p.bytesPer.coerceAtLeast(1)
        val byBytes = p.byteBudget / perRecord
        val take = minOf(near.size, p.maxCount.coerceAtLeast(0), byBytes)
        val limit = when { near.isEmpty() -> "none"; take == near.size -> "radius"; byBytes <= p.maxCount -> "bytes"; else -> "count" }
        return SubsetResult(near.take(take), near.size, all.count { !it.hasPosition },
            all.count { it.rxOnly }, take * perRecord, p.byteBudget, limit)
    }
}

/** When the radio has moved far enough that the subset should be chosen again. */
object RefreshPolicy {
    fun shouldRefresh(lastLat: Double?, lastLon: Double?, lat: Double?, lon: Double?, thresholdKm: Double): Boolean {
        if (lat == null || lon == null) return false
        if (lastLat == null || lastLon == null) return true
        return Geo.distanceKm(lastLat, lastLon, lat, lon) >= thresholdKm
    }
}

// Storage

interface RepeaterStore {
    fun all(): List<Repeater>
    fun count(): Int
    /** Adds [list], replacing an entry with the same name and frequency. Returns how many were new. */
    fun addAll(list: List<Repeater>): Int
    fun clear()
}

class MemoryRepeaterStore : RepeaterStore {
    private val map = LinkedHashMap<String, Repeater>()
    override fun all() = map.values.toList()
    override fun count() = map.size
    override fun addAll(list: List<Repeater>): Int { var n = 0; list.forEach { if (map.put(it.key, it) == null) n++ }; return n }
    override fun clear() = map.clear()
}

/** The phone's own SQLite database (private to the app). */
class SqliteRepeaterStore(context: Context, name: String? = "repeaters.db") : RepeaterStore {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE repeater (k TEXT PRIMARY KEY, name TEXT, rx REAL, duplex TEXT, off REAL, tmode TEXT, tone REAL, mode TEXT, comment TEXT, city TEXT, lat REAL, lon REAL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
    }

    override fun all(): List<Repeater> = helper.readableDatabase.rawQuery("SELECT name,rx,duplex,off,tmode,tone,mode,comment,city,lat,lon FROM repeater ORDER BY rx, name", null).use { c ->
        val out = ArrayList<Repeater>()
        while (c.moveToNext()) {
            // Duplex "off" in the column is a receive-only entry (Repeater has no "off" duplex).
            val duplex = c.getString(2)
            out.add(Repeater(c.getString(0), c.getDouble(1), if (duplex == "off") "" else duplex, c.getDouble(3), c.getString(4),
                if (c.isNull(5)) null else c.getDouble(5), c.getString(6), c.getString(7), c.getString(8),
                if (c.isNull(9)) null else c.getDouble(9), if (c.isNull(10)) null else c.getDouble(10), duplex == "off"))
        }
        out
    }

    override fun count(): Int = helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM repeater", null).use { it.moveToFirst(); it.getInt(0) }

    override fun addAll(list: List<Repeater>): Int {
        val db = helper.writableDatabase
        val before = count()
        db.beginTransaction()
        try {
            for (r in list) db.insertWithOnConflict("repeater", null, ContentValues().apply {
                put("k", r.key); put("name", r.name); put("rx", r.rxMhz); put("duplex", if (r.rxOnly) "off" else r.duplex); put("off", r.offsetMhz); put("tmode", r.toneMode)
                put("tone", r.toneHz); put("mode", r.mode); put("comment", r.comment); put("city", r.city); put("lat", r.lat); put("lon", r.lon)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return count() - before
    }

    override fun clear() { helper.writableDatabase.delete("repeater", null, null) }
}

fun sampleChirpCsv(): String = """Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,DtcsCode,DtcsPolarity,Mode,TStep,Skip,Comment,Latitude,Longitude,Nearest City
0,N0CALL-1,146.520000,,0.600000,,88.5,88.5,023,NN,FM,5.00,,Simplex calling,38.0000,-123.0000,Open water
1,N0CALL-2,146.940000,-,0.600000,Tone,141.3,88.5,023,NN,FM,5.00,,North hill,38.0100,-123.0100,North hill
2,N0CALL-3,147.060000,+,0.600000,Tone,127.3,88.5,023,NN,FM,5.00,,Far east,37.9900,-122.9900,Far east
3,N0CALL-4,444.250000,+,5.000000,Tone,131.8,88.5,023,NN,FM,5.00,,Linked system,38.0200,-123.0200,North hill
4,N0CALL-5,145.230000,-,0.600000,Tone,107.2,88.5,023,NN,FM,5.00,,Skywarn,37.9800,-123.0300,Open water
5,N0CALL-6,224.640000,-,1.600000,,88.5,88.5,023,NN,FM,5.00,,1.25 m,38.0300,-122.9800,Far east
6,N0CALL-7,442.100000,+,5.000000,TSQL,114.8,114.8,023,NN,FM,5.00,,Mountain site,38.0400,-123.0400,North hill
7,NOLOC,146.700000,-,0.600000,Tone,100.0,88.5,023,NN,FM,5.00,,No coordinates given,,,
""".trimIndent()
