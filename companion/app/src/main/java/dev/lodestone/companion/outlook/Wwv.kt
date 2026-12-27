// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.outlook

import java.io.IOException

/** One NOAA SWPC Geophysical Alert Message (wwv.txt) reading, as reported. */
data class WwvReport(
    val flux: Int,
    val aIndex: Int,
    val kIndex: Double,
    val issued: String? = null,
)

/**
 * Parses the plain-text wwv.txt product: the `Solar flux` and `A-index` line
 * and the `K-index ... was` line. Anything else is ignored. Empty, oversized
 * or index-less input fails loudly so the repository keeps the last good data.
 */
/** A wwv.txt answer that arrived but is not a readable report. An [IOException] so old callers still catch it. */
class ParseException(message: String) : IOException(message)

object WwvParser {
    /** wwv.txt is under a kilobyte; anything far past that is not wwv.txt. */
    const val MAX_CHARS = 16 * 1024

    private val FLUX = Regex("""Solar flux (\d+)""")
    private val A_INDEX = Regex("""A-index (\d+)""")
    private val K_INDEX = Regex("""K-index at \d{4} UTC on \d{1,2} \w+ was ([0-9]+(?:\.[0-9]+)?)""")
    private val ISSUED = Regex(""":Issued: ([^\n]+)""")

    fun parse(text: String): WwvReport {
        if (text.isEmpty()) throw ParseException("empty wwv.txt")
        if (text.length > MAX_CHARS) throw ParseException("wwv.txt too large (${text.length} chars)")
        val flux = FLUX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw ParseException("no solar flux line in wwv.txt")
        val aIndex = A_INDEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw ParseException("no A-index line in wwv.txt")
        val kIndex = K_INDEX.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: throw ParseException("no K-index line in wwv.txt")
        if (flux !in 1..999) throw ParseException("solar flux $flux out of range")
        if (aIndex !in 0..400) throw ParseException("A-index $aIndex out of range")
        if (kIndex !in 0.0..9.0) throw ParseException("K-index $kIndex out of range")
        return WwvReport(flux, aIndex, kIndex, ISSUED.find(text)?.groupValues?.get(1)?.trim())
    }
}
