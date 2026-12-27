// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.sat

import org.json.JSONArray
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Element sets read from a file or a download, and what was skipped (with why, for the screen). */
data class ElementsRead(val sets: List<OrbitElements>, val skipped: Int, val warnings: List<String>)

/**
 * Two-line element sets (CelesTrak's FORMAT=tle, or a file the user imports), with or without name lines, CR LF or
 * LF. Catalogue numbers above 99999 are read in Alpha-5 (a letter for the ten-thousands: A = 10 ... Z = 33, without
 * I and O). A line whose checksum is wrong is skipped.
 */
object TleParser {
    fun parse(text: String): ElementsRead {
        val lines = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val out = ArrayList<OrbitElements>()
        val warnings = ArrayList<String>()
        var skipped = 0
        var i = 0
        while (i < lines.size) {
            val a = lines[i]
            if (a.startsWith("1 ") && i + 1 < lines.size && lines[i + 1].startsWith("2 ")) {
                val name = if (i > 0 && !lines[i - 1].startsWith("1 ") && !lines[i - 1].startsWith("2 ")) lines[i - 1] else ""
                val e = parsePair(name, a, lines[i + 1])
                if (e == null) { skipped++; if (warnings.size < 5) warnings.add("Skipped a malformed element set near \"${a.take(24)}\".") } else out.add(e)
                i += 2
            } else {
                if (a.startsWith("1 ") || a.startsWith("2 ")) { skipped++; if (warnings.size < 5) warnings.add("Skipped a line without its pair: \"${a.take(24)}\".") }
                i++
            }
        }
        return ElementsRead(out, skipped, warnings)
    }

    /** The checksum of a TLE line: digits add their value, a minus sign adds 1, over the first 68 columns. */
    fun checksum(line: String): Int = line.take(68).sumOf { c -> when { c.isDigit() -> c - '0'; c == '-' -> 1; else -> 0 } } % 10

    private fun checksumOk(line: String) = line.length < 69 || !line[68].isDigit() || checksum(line) == line[68] - '0'

    /** A catalogue number field ("25544", "A0123", " 7530"); null when it is not one. */
    fun catalog(field: String): Int? {
        val f = field.trim()
        if (f.isEmpty()) return null
        val c = f[0]
        if (c.isLetter()) {
            val up = c.uppercaseChar()
            if (up == 'I' || up == 'O' || up !in 'A'..'Z') return null
            val v = 10 + (up - 'A') - (if (up > 'I') 1 else 0) - (if (up > 'O') 1 else 0)
            val rest = f.substring(1).toIntOrNull() ?: return null
            if (f.length != 5) return null
            return v * 10_000 + rest
        }
        return f.toIntOrNull()
    }

    fun parsePair(nameLine: String, l1: String, l2: String): OrbitElements? {
        if (l1.length < 63 || l2.length < 63 || !checksumOk(l1) || !checksumOk(l2)) return null
        val id = catalog(l1.substring(2, 7)) ?: return null
        if (catalog(l2.substring(2, 7)) != id) return null
        val yy = l1.substring(18, 20).trim().toIntOrNull() ?: return null
        val year = if (yy < 57) 2000 + yy else 1900 + yy
        val doy = l1.substring(20, 32).trim().toDoubleOrNull() ?: return null
        if (doy < 1.0 || doy >= 367.0) return null
        val jan1 = LocalDateTime.of(year, 1, 1, 0, 0).toEpochSecond(ZoneOffset.UTC)
        val epochMicros = jan1 * 1_000_000L + Math.round((doy - 1.0) * 86_400e6)
        val bstar = expField(l1.substring(53, 61)) ?: return null
        val incl = l2.substring(8, 16).trim().toDoubleOrNull() ?: return null
        val raan = l2.substring(17, 25).trim().toDoubleOrNull() ?: return null
        val ecc = ("0." + l2.substring(26, 33).trim()).toDoubleOrNull() ?: return null
        val argp = l2.substring(34, 42).trim().toDoubleOrNull() ?: return null
        val ma = l2.substring(43, 51).trim().toDoubleOrNull() ?: return null
        val n = l2.substring(52, 63).trim().toDoubleOrNull() ?: return null
        if (n <= 0.0) return null
        val name = nameLine.removePrefix("0 ").trim().ifEmpty { id.toString() }
        return OrbitElements(id, name, epochMicros, incl, raan, ecc, argp, ma, n, bstar)
    }

    /** B* as a TLE writes it: " 12291-3" is 0.12291e-3. */
    fun expField(s0: String): Double? {
        val s = s0.trim()
        if (s.isEmpty()) return null
        val neg = s.startsWith("-")
        val body = s.removePrefix("-").removePrefix("+")
        if (body.length < 2) return null
        val m = body.dropLast(2)
        val e = body.takeLast(2)
        val mant = ("0." + m).toDoubleOrNull() ?: return null
        val ex = when (e[0]) { '-' -> -(e[1].digitToIntOrNull() ?: return null); '+', ' ' -> e[1].digitToIntOrNull() ?: return null; else -> return null }
        val v = mant * Math.pow(10.0, ex.toDouble())
        return if (neg) -v else v
    }
}

/**
 * CelesTrak's OMM in JSON (FORMAT=json), the preferred download: it keeps catalogue numbers above 99999, which its
 * TLE form drops (three of 97 amateur objects on 2026-12-05).
 */
object OmmJson {
    fun parse(text: String): ElementsRead {
        val arr = try { JSONArray(text.trim()) } catch (e: Exception) { return ElementsRead(emptyList(), 0, listOf("The file is not CelesTrak JSON.")) }
        val out = ArrayList<OrbitElements>()
        var skipped = 0
        val warnings = ArrayList<String>()
        for (k in 0 until arr.length()) {
            val o = arr.optJSONObject(k)
            val e = try {
                if (o == null) null else OrbitElements(
                    norad = o.getInt("NORAD_CAT_ID"),
                    name = o.optString("OBJECT_NAME", "").trim(),
                    epochMicros = epochMicros(o.getString("EPOCH")) ?: throw IllegalArgumentException("epoch"),
                    inclDeg = o.getDouble("INCLINATION"),
                    raanDeg = o.getDouble("RA_OF_ASC_NODE"),
                    ecc = o.getDouble("ECCENTRICITY"),
                    argpDeg = o.getDouble("ARG_OF_PERICENTER"),
                    maDeg = o.getDouble("MEAN_ANOMALY"),
                    meanMotion = o.getDouble("MEAN_MOTION"),
                    bstar = o.optDouble("BSTAR", 0.0),
                )
            } catch (_: Exception) { null }
            if (e == null || e.meanMotion <= 0.0 || e.ecc < 0.0 || e.ecc >= 1.0) { skipped++; if (warnings.size < 5) warnings.add("Skipped entry ${k + 1}: not a complete element set.") } else out.add(e)
        }
        return ElementsRead(out, skipped, warnings)
    }

    /** "2026-12-04T06:32:01.158432" (UTC) as microseconds since 1970. */
    fun epochMicros(s: String): Long? = try {
        val t = s.trim().removeSuffix("Z")
        val dot = t.indexOf('.')
        val whole = LocalDateTime.parse(if (dot < 0) t else t.substring(0, dot)).toEpochSecond(ZoneOffset.UTC)
        val frac = if (dot < 0) 0L else (t.substring(dot + 1).take(6).padEnd(6, '0')).toLong()
        whole * 1_000_000L + frac
    } catch (_: Exception) { null }
}

/** Either form, by its first character: JSON starts with "[". */
fun parseElements(text: String): ElementsRead = if (text.trimStart().startsWith("[")) OmmJson.parse(text) else TleParser.parse(text)
