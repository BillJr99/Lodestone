// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.outlook

import dev.lodestone.companion.sat.FileSatCache
import dev.lodestone.companion.sat.MemorySatCache
import dev.lodestone.companion.sat.SatCache
import dev.lodestone.companion.sat.SatHttp
import java.io.IOException

/** A per-band HF outlook. Every rating is a rough estimate from the indices, not a forecast. */
enum class BandRating { GOOD, FAIR, POOR }

data class BandOutlook(val band: String, val rating: BandRating)

/**
 * Estimates conditions on each US amateur HF band. A K index of 5 or higher
 * rates every band Poor. A K index of at least 3 but below 5 rates every band Fair.
 * Below 3, high flux favors higher bands and low flux favors lower bands.
 */
object BandRater {
    /** Which third of the HF range a band sits in; the rating rule reads it. */
    enum class Group { HIGH, MID, LOW }

    data class Band(val name: String, val group: Group)

    /** Low to high, US amateur HF bands. */
    val BANDS = listOf(
        Band("160m", Group.LOW),
        Band("80m", Group.LOW),
        Band("60m", Group.LOW),
        Band("40m", Group.LOW),
        Band("30m", Group.LOW),
        Band("20m", Group.MID),
        Band("17m", Group.MID),
        Band("15m", Group.HIGH),
        Band("12m", Group.HIGH),
        Band("10m", Group.HIGH),
    )

    fun rate(report: WwvReport): List<BandOutlook> {
        val ratingFor: (Band) -> BandRating = when {
            report.kIndex >= 5.0 -> ({ _ -> BandRating.POOR })
            report.kIndex >= 3.0 -> ({ _ -> BandRating.FAIR })
            else -> { band ->
                when (band.group) {
                    Group.HIGH -> when {
                        report.flux >= 120 -> BandRating.GOOD
                        report.flux >= 90 -> BandRating.FAIR
                        else -> BandRating.POOR
                    }
                    Group.MID -> when {
                        report.flux >= 100 -> BandRating.GOOD
                        report.flux >= 70 -> BandRating.FAIR
                        else -> BandRating.POOR
                    }
                    Group.LOW -> if (report.flux >= 150) BandRating.FAIR else BandRating.GOOD
                }
            }
        }
        return BANDS.map { BandOutlook(it.name, ratingFor(it)) }
    }
}

/** The last parsed outlook: the report, its per-band ratings, and when it fetched. */
data class OutlookState(
    val report: WwvReport? = null,
    val bands: List<BandOutlook> = emptyList(),
    val at: Long? = null,
    val source: String? = null,
    val lastError: String? = null,
)

/**
 * The HF outlook cache and fetcher. Mirrors the satellite repository seam:
 * `load()` only reads the phone's files (never the network), and `refresh()`
 * fetches on tap, keeps the last good report on any failure, and says why.
 */
class OutlookRepository(
    private val http: SatHttp,
    private val cache: SatCache,
    private val userAgent: String = "Lodestone-Companion",
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    companion object {
        const val WWV_URL = "https://services.swpc.noaa.gov/text/wwv.txt"
        private const val TEXT_KEY = "wwv.txt"
        private const val META_KEY = "wwv.meta"
    }

    private val lock = Any()

    @Volatile var state: OutlookState = load()
        private set

    fun load(): OutlookState = synchronized(lock) {
        val text = cache.read(TEXT_KEY) ?: return OutlookState()
        val report = runCatching { WwvParser.parse(text) }.getOrNull() ?: return OutlookState()
        val meta = cache.read(META_KEY)?.split("|")
        state = OutlookState(report, BandRater.rate(report), meta?.getOrNull(0)?.toLongOrNull(), meta?.getOrNull(1), null)
        return state
    }

    /**
     * Fetches wwv.txt now; only call from the Refresh action. Never throws: a network,
     * parse or store failure keeps the last good report and says why.
     */
    fun refresh(): String = synchronized(lock) {
        val text = try {
            http.getText(WWV_URL, userAgent, WwvParser.MAX_CHARS.toLong())
        } catch (e: Exception) {
            // the fetch failed: never touch the last good report, and say it was the network
            return offline("Offline: ${e.message}")
        }
        // A fetch that answers with something else (a captive portal's page, a truncated body) is not a
        // network error: parse it and let WwvParser decide, so a busy or unreadable answer is its own message
        // and not "offline".
        val report = try {
            WwvParser.parse(text)
        } catch (e: Exception) {
            val suffix = if (state.report == null) "No report yet." else "Keeping the earlier report."
            state = state.copy(lastError = "The outlook answer was unreadable (${e.message}). $suffix")
            return state.lastError!!
        }
        val at = clock()
        try {
            cache.write(TEXT_KEY, text)
            cache.write(META_KEY, "$at|NOAA SWPC")
        } catch (e: Exception) {
            state = OutlookState(report, BandRater.rate(report), at, "NOAA SWPC", null)
            return "Updated: flux ${report.flux}, A-index ${report.aIndex}, K-index ${report.kIndex} (the phone could not store it: ${e.message})."
        }
        state = OutlookState(report, BandRater.rate(report), at, "NOAA SWPC", null)
        return "Updated: flux ${report.flux}, A-index ${report.aIndex}, K-index ${report.kIndex}."
    }

    private fun offline(reason: String): String {
        val suffix = if (state.report == null) "No report yet." else "Showing the last report."
        state = state.copy(lastError = "$reason $suffix")
        return state.lastError!!
    }
}
