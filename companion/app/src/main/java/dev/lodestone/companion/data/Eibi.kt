package dev.lodestone.companion.data

import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * One EiBi season CSV line (README.TXT section C): frequency in kHz, a UTC time range, the days of operation, the
 * station's home ITU code, its name, its language and target-area codes, a transmitter-site code, a persistence code
 * and, for persistence 6, the start and end dates of the season it is valid in.
 *
 * [startMin] and [endMin] are minutes from midnight UTC. [endMin] 1440 is midnight at the end of the day.
 * A range whose end is at or before its start runs past midnight, so [endMin] stays as read and [at] decides which
 * side of midnight a time falls on.
 *
 */
data class EibiStation(
    val khz: Khz,
    val startMin: Int,
    val endMin: Int,
    val days: EibiDays,
    val itu: String,
    val station: String,
    val language: String,
    val target: String,
    val site: String,
    /** The day column as it stood in the file, so a token the reader cannot use can be shown. */
    val dayToken: String,
    val persistence: Int,
    /** Persistence 6 only: the first date it is valid, as month and day (0401 is 4 January). */
    val startDate: Int?,
    val endDate: Int?,
) {
    /** The season's validity dates as month and day, or null when the entry has none. */
    val dateLimits: Pair<Int, Int>? get() = if (startDate != null && endDate != null) startDate to endDate else null
}

/** The days of operation of one listing. A listing with no day restriction is [EveryDay]. */
sealed interface EibiDays {
    /** True when this listing is on at [dayOfWeek], 1 for Monday through 7 for Sunday. */
    fun onDay(dayOfWeek: Int): Boolean
    /** True when this listing is on at the given calendar date. */
    fun onDate(year: Int, month: Int, day: Int): Boolean
    data object EveryDay : EibiDays {
        override fun onDay(dayOfWeek: Int) = true
        override fun onDate(year: Int, month: Int, day: Int) = true
    }
    /** A fixed set of weekdays. Empty means the token named no day (a comment such as `irr`), so nothing matches. */
    data class Weekdays(val days: List<Int>) : EibiDays {
        override fun onDay(dayOfWeek: Int) = days.contains(dayOfWeek)
        override fun onDate(year: Int, month: Int, day: Int) = onDay(dayOfWeek(year, month, day))
    }
    /** The [nth] weekday of the month, 1 for the first. */
    data class NthWeekday(val nth: Int, val dayOfWeek: Int) : EibiDays {
        override fun onDay(dayOfWeek: Int) = false
        override fun onDate(year: Int, month: Int, day: Int): Boolean =
            dayOfWeek(year, month, day) == this.dayOfWeek && (day - 1) / 7 + 1 == nth
    }

    /** The last Sunday of the month. */
    data object Last7 : EibiDays {
        override fun onDay(dayOfWeek: Int) = false
        override fun onDate(year: Int, month: Int, day: Int): Boolean =
            dayOfWeek(year, month, day) == 7 && day + 7 > daysInMonth(year, month)
    }
    /** One named date of the year, as day then month (`15Sep` is 15 September, `23Dec` is 23 December). */
    data class DateOnly(val day: Int, val month: Int) : EibiDays {
        override fun onDay(dayOfWeek: Int) = false
        override fun onDate(year: Int, month: Int, day: Int) = month == this.month && day == this.day
    }

    companion object {
        private val MONTHS = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
            "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
        )
        private val NAMES = mapOf("mo" to 1, "tu" to 2, "we" to 3, "th" to 4, "fr" to 5, "sa" to 6, "su" to 7)

        /** The token of column 3, or [EveryDay] when it is blank. A comment token that names no day matches nothing. */
        fun parse(token: String): EibiDays {
            val t = token.trim()
            if (t.isEmpty()) return EveryDay
            val last7 = t.equals("Last7", ignoreCase = true)
            if (last7) return Last7
            val dateOnly = dateOnly(t)
            if (dateOnly != null) return dateOnly
            val nth = nthWeekday(t)
            if (nth != null) return nth
            val fixed = fixed(t)
            if (fixed != null) return Weekdays(fixed)
            return Weekdays(emptyList())
        }

        /** A `ddMon` date such as 24Dec, or null. */
        private fun dateOnly(t: String): DateOnly? {
            val m = Regex("^(\\d{1,2})([A-Za-z]{3})$").find(t) ?: return null
            val month = MONTHS[m.groupValues[2].lowercase()] ?: return null
            val day = m.groupValues[1].toInt()
            return if (day in 1..31) DateOnly(day, month) else null
        }

        /** An `n.Dy` token such as 1.Sa, or null. */
        private fun nthWeekday(t: String): NthWeekday? {
            val m = Regex("^([1-5])\\.([A-Za-z]{2})$").find(t) ?: return null
            val day = NAMES[m.groupValues[2].lowercase()] ?: return null
            return NthWeekday(m.groupValues[1].toInt(), day)
        }

        /**
         * A list of weekdays: commas separate, then a hyphen inside one part is a range, so
         * `Mo-Fr,Su` is Monday to Friday and Sunday and `Sa-Mo,We` is Saturday through Monday
         * and Wednesday. A range wraps, so `Sa-Mo` is 6, 7, 1. Digits 1 to 7 are the same
         * days, as in `1235`.
         */
        private fun fixed(t: String): List<Int>? {
            // Commas separate; a hyphen inside one part is a range.
            val parts = t.split(',').filter { it.isNotBlank() }
            if (parts.isEmpty()) return null
            val out = LinkedHashSet<Int>()
            for (part in parts) {
                if (part.contains('-')) {
                    val ends = part.split('-').filter { it.isNotBlank() }
                    if (ends.size != 2) return null
                    val a = weekday(ends[0]) ?: return null
                    val b = weekday(ends[1]) ?: return null
                    if (b < a) out.addAll((a..7).toList() + (1..b).toList()) else out.addAll((a..b).toList())
                } else {
                    val p = part.trim().lowercase()
                    when {
                        p.length == 2 && NAMES[p] != null -> out.add(NAMES[p]!!)
                        // A run of digits such as 1235 is those weekdays, not one number.
                        p.length > 1 && p.all { it in '1'..'7' } -> p.forEach { out.add(it - '0') }
                        p.length == 1 && p[0] in '1'..'7' -> out.add(p[0] - '0')
                        else -> return null
                    }
                }
            }
            return out.toList()
        }

        /** One weekday from a two-letter name or a digit, or null. */
        private fun weekday(t: String): Int? {
            val p = t.trim().lowercase()
            if (p.length == 2 && NAMES[p] != null) return NAMES[p]
            if (p.length == 1 && p[0] in '1'..'7') return p[0] - '0'
            return null
        }


        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31; 4, 6, 9, 11 -> 30; 2 -> if (isLeap(year)) 29 else 28; else -> 30
        }

        fun isLeap(year: Int) = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

        /** 1 for Monday through 7 for Sunday, from a civil date. */
        fun dayOfWeek(year: Int, month: Int, day: Int): Int {
            val a = (14 - month) / 12
            val y = year - a
            val m = month + 12 * a - 2
            val j = (day + y + y / 4 - y / 100 + y / 400 + 31 * m / 12) % 7 // 0 for Sunday
            return if (j == 0) 7 else j
        }
    }
}

/** The result of reading a season file: the listings, and how many lines were skipped. */
data class EibiResult(
    val stations: List<EibiStation> = emptyList(),
    val skipped: Int = 0,
    val warnings: List<String> = emptyList(),
    /**
     * Listings whose day column the reader could not use (`irr`, `alt`, `tent`). They match
     * nothing, so they are never "on", but the screen shows them rather than dropping them.
     */
    val uncertain: List<EibiStation> = emptyList(),
)

/** One listing and its place in a sorted result. */
data class EibiHit(val station: EibiStation, val distanceKhz: Double, val startsAtSec: Long = 0L)

/**
 * A frequency in kilohertz, held exactly as thousandths (`9600` and `9600.5` are 9_600_000 and 9_600_500). A Double
 * cannot hold `9600.5` apart from `9600.500000001`, and a listing is matched by its exact frequency, so the file's
 * decimal is read through [BigDecimal] like the rest of the app reads a frequency.
 *
 */
@JvmInline
value class Khz(val milli: Long) {
    companion object {
        /** [text] in kHz, or null when it is not a plain decimal frequency. */
        fun parse(text: String): Khz? {
            val t = text.trim()
            if (!Regex("^\\d{1,5}(\\.\\d{1,3})?$").matches(t)) return null
            val v = t.toBigDecimalOrNull() ?: return null
            return Khz(v.movePointRight(3).longValueExact())
        }

        /**
         * The radio's 10 Hz units (`freq10Hz`, as in [dev.lodestone.companion.protocol.SlotState]) as kHz: the
         * value counts 10 Hz steps, so one kHz is 100 of them and the exact kHz is `freq10Hz / 100`. 9600 kHz
         * (9.6 MHz) is 960_000 steps, and `Khz` holds thousandths of a kHz, so the milli value is that times 1000.
         */
        fun of10Hz(freq10Hz: Long): Khz = Khz(freq10Hz * 10)
    }
    /** This frequency as a Double in kHz, for showing and for the distance in kHz. */
    val khz: Double get() = milli / 1000.0
    /** The distance from [other] to this frequency, in kHz. */
    fun distanceFrom(other: Khz): Double = (milli - other.milli) / 1000.0
    override fun toString(): String = BigDecimal.valueOf(milli, 3).stripTrailingZeros().toPlainString()
}

/**
 * The EiBi shortwave schedule (Eike Bierwirth's season CSV, http://www.eibispace.de/dx/README.TXT). The app never
 * ships a season file: the owner imports one, or downloads the current one when the phone has a network. Nothing
 * here keys the radio or tunes it.
 *
 */
object Eibi {
    /** Listings this many kilohertz from the tuned frequency are "on the frequency". */
    const val NEAR_KHZ = 5.0
    /** Listings this many minutes away are "next". */
    const val NEXT_MINUTES = 60L
    /** No listing is on for longer than this (minutes), which keeps a bad range from hiding the rest. */
    private const val MAX_RANGE_MINUTES = 24 * 60
    /** A line has eleven semicolon-separated fields; the header and any other line is skipped. */
    private const val FIELDS = 11
    /** Persistence codes that are not listings for a listener: 8 is an inactive entry. */
    private const val PERSISTENCE_INACTIVE = 8
    /** Persistence 6: valid only between its two dates. 4 and 5: winter-only and summer-only. 90 adds a utility station. */
    private const val PERSISTENCE_PART = 6
    private const val PERSISTENCE_WINTER = 4
    private const val PERSISTENCE_SUMMER = 5
    private const val PERSISTENCE_UTILITY = 90
    /** The file's winter (B) and summer (A) halves of the year. */
    private val WINTER_MONTHS = setOf(10, 11, 12, 1, 2, 3)
    private val SUMMER_MONTHS = setOf(4, 5, 6, 7, 8, 9)
    val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    /**
     * Reads a season file. A line that is not a listing (the header, a blank line, a wrong field count, a frequency
     * outside 10 to 30000 kHz, a bad time range or an unreadable day token) is skipped and counted.
     *
     */
    fun parse(text: String): EibiResult {
        val out = ArrayList<EibiStation>()
        val uncertain = ArrayList<EibiStation>()
        val warnings = ArrayList<String>()
        var skipped = 0
        for (raw in text.split('\n')) {
            val s = raw.trimEnd('\r')
            if (s.isBlank()) continue
            val f = s.split(';')
            // The season file's own header names the columns (kHz:75;Time(UTC):93;...); it is not a listing.
            if (f[0].startsWith("kHz", ignoreCase = true)) continue
            if (f.size != FIELDS) { skipped++; continue }
            val khz = Khz.parse(f[0])
            if (khz == null || khz.khz < 10.0 || khz.khz > 30_000.0) { skipped++; continue }
            val range = timeRange(f[1].trim())
            if (range == null) { skipped++; continue }
            val persistence = f[8].trim().toIntOrNull()
            if (persistence == null || persistence == PERSISTENCE_INACTIVE) { skipped++; continue }
            val days = EibiDays.parse(f[2])
            val station = EibiStation(
                khz = khz, startMin = range.first, endMin = range.second, days = days,
                itu = f[3].trim(), station = f[4].trim(), language = f[5].trim(), target = f[6].trim(),
                site = f[7].trim(), dayToken = f[2].trim(), persistence = persistence,
                startDate = monthDay(f[9].trim()), endDate = monthDay(f[10].trim()),
            )
            // A token the reader cannot use (irr, alt, tent) matches nothing, but it is not a
            // bad line: keep it so the screen can say what the file said.
            if (days is EibiDays.Weekdays && days.days.isEmpty() && f[2].isNotBlank()) uncertain.add(station)
            out.add(station)
        }
        if (out.isEmpty() && skipped > 0) warnings.add("No listing in this file could be read ($skipped lines skipped).")
        return EibiResult(out, skipped, warnings, uncertain)
    }
    /** `1000-1100` as minutes from midnight, or null when it is not a time range. */
    private fun timeRange(token: String): Pair<Int, Int>? {
        val m = Regex("^(\\d{1,4})-(\\d{1,4})$").find(token) ?: return null
        val a = hhmm(m.groupValues[1]) ?: return null
        val b = hhmm(m.groupValues[2]) ?: return null
        if (a > MAX_RANGE_MINUTES || b > MAX_RANGE_MINUTES) return null
        return a to b
    }
    private fun hhmm(t: String): Int? {
        if (t.length <= 2) {
            val m = t.toIntOrNull() ?: return null
            return if (m in 0..59) m else null
        }
        val h = t.dropLast(2).toIntOrNull() ?: return null
        val m = t.takeLast(2).toIntOrNull() ?: return null
        if (h !in 0..24 || m !in 0..59) return null
        if (h == 24 && m != 0) return null
        return h * 60 + m
    }

    /**
     * An entry's start or end date, as month and day, from the file's `0401` form: the README reads it as "4th
     * January", so the first two digits are the day and the last two the month. A `[0212]` in brackets is a
     * last-heard note rather than a date and is ignored. Null when the field holds none.
     *
     */
    private fun monthDay(token: String): Int? {
        val t = token.removeSurrounding("[", "]").trim()
        val m = Regex("^(\\d{2})(\\d{2})$").find(t) ?: return null
        val day = m.groupValues[1].toIntOrNull() ?: return null
        val month = m.groupValues[2].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        return month * 100 + day
    }
    /**
     * The listing's start and end, in seconds after midnight UTC of the day it belongs to: `1000-1100` is
     * 36000 to 39600, `2200-0100` is 79200 to 90000 (its end is the next day), and `0000-2400` is 0 to 86400.
     * A range that ends at or before it starts runs past midnight. Whether it is on at a given time is [active]'s
     * question, not this one.
     */
    fun at(s: EibiStation): Pair<Long, Long> {
        val start = s.startMin * 60L
        val end = s.endMin * 60L
        return if (end > start) start to end else start to (end + 86_400L)
    }
    /** True when the listing is on at the given calendar date. */
    fun onDate(s: EibiStation, year: Int, month: Int, day: Int): Boolean {
        if (!s.days.onDate(year, month, day)) return false
        if (!inSeason(s, year, month, day)) return false
        val limits = s.dateLimits
        if (limits != null && s.persistence == PERSISTENCE_PART) {
            // The season's dates run day then month (0401 is 4 January), so a range may cross the year.
            if (!inDateRange(month, day, limits)) return false
        }
        return true
    }

    /** True for the date `month`/`day` between `limits` (month and day each), across the year. */
    private fun inDateRange(month: Int, day: Int, limits: Pair<Int, Int>): Boolean {
        val md = month * 100 + day
        return if (limits.first <= limits.second) md >= limits.first && md <= limits.second
        else md > limits.second && md < limits.first
    }

    /**
     * Persistence 4 is a winter-only listing and 5 a summer-only one, by the file's own convention (B is the winter
     * season, A the summer). The seasons change on the last Sunday of March and the last Sunday of October, not on
     * the 1st. 90 added to either keeps the same season.
     */
    private fun inSeason(s: EibiStation, year: Int, month: Int, day: Int): Boolean = when (s.persistence) {
        PERSISTENCE_WINTER, PERSISTENCE_WINTER + PERSISTENCE_UTILITY -> inWinter(year, month, day)
        PERSISTENCE_SUMMER, PERSISTENCE_SUMMER + PERSISTENCE_UTILITY -> !inWinter(year, month, day)
        else -> true
    }

    /** True between the last Sunday of October and the last Sunday of March, the file's winter (B) half. */
    private fun inWinter(year: Int, month: Int, day: Int): Boolean {
        val march = lastSunday(year, 3)
        val october = lastSunday(year, 10)
        // Late October to the end of the year, then the start of the year to late March.
        val md = month * 100 + day
        val afterOctober = month > 10 || month == 10 && day >= october
        val beforeMarch = month < 3 || month == 3 && day < march
        return afterOctober || beforeMarch
    }

    /** The last Sunday of `month` in `year`, as a day of the month. */
    private fun lastSunday(year: Int, month: Int): Int {
        val last = EibiDays.daysInMonth(year, month)
        // Day of week of the last day, then walk back to Sunday (7).
        val dow = EibiDays.dayOfWeek(year, month, last)
        return last - (dow % 7)
    }

    /**
     * The listings on now, nearest first, at most [NEAR_KHZ] from the tuned frequency. A listing a few kilohertz
     * off is still "on this frequency" to a listener, which is why the window is not the exact frequency.
     */
    fun nearby(r: EibiResult, khz: Khz, at: LocalDateTime): List<EibiHit> =
        onNow(r, khz, at).map { EibiHit(it, khz.distanceFrom(it.khz)) }
            .filter { kotlin.math.abs(it.distanceKhz) <= NEAR_KHZ }
            .sortedWith(compareBy({ kotlin.math.abs(it.distanceKhz) }, { it.station.khz.milli }, { it.station.station }))

    /** The listings exactly on the tuned frequency at [at] (UTC), nearest first. */
    fun active(r: EibiResult, khz: Khz, at: LocalDateTime): List<EibiStation> =
        onNow(r, khz, at).filter { it.khz == khz }

    /** Every listing on the air at [at] within [NEAR_KHZ] of [khz], any distance from it. */
    private fun onNow(r: EibiResult, khz: Khz, at: LocalDateTime): List<EibiStation> {
        val date = at.toLocalDate()
        return r.stations.filter { s ->
            kotlin.math.abs(khz.distanceFrom(s.khz)) <= NEAR_KHZ && onNow(s, date, seconds(at))
        }
    }

    /**
     * The listings near the tuned frequency whose start falls within [NEXT_MINUTES] of [at], soonest first. The
     * window is the same [NEAR_KHZ] as [nearby], so "next on this frequency" means next on this part of the band.
     * The next day is looked at too, so a start just past midnight is not missed.
     */
    fun next(r: EibiResult, khz: Khz, at: LocalDateTime): List<EibiHit> {
        val hits = ArrayList<EibiHit>()
        val now = at.toLocalDate()
        for (s in r.stations) {
            val distance = khz.distanceFrom(s.khz)
            if (kotlin.math.abs(distance) > NEAR_KHZ) continue
            val start = s.startMin * 60L
            val today = onNow(s, now, start)
            val tomorrow = onNow(s, now.plusDays(1), start)
            // Seconds from now to the start, on the day it is on.
            val wait = when {
                today && start > seconds(at) -> start - seconds(at)
                tomorrow -> start + 86_400L - seconds(at)
                else -> Long.MAX_VALUE
            }
            if (wait <= NEXT_MINUTES * 60L) hits.add(EibiHit(s, distance, start + if (tomorrow && !today) 86_400L else 0))
        }
        return hits.sortedWith(compareBy({ it.startsAtSec }, { it.station.station }))
    }

    /**
     * True when the listing is on at [sec] seconds after midnight UTC of [date]. A range that ends at or before it
     * starts runs past midnight, and then the early hours belong to the day before: the day and date limits are
     * checked on the listed day, which is the day before the clock's own day for those hours.
     */
    private fun onNow(s: EibiStation, date: java.time.LocalDate, sec: Long): Boolean {
        val start = s.startMin * 60L
        val end = s.endMin * 60L
        if (end > start) {
            // Same day: the listed day is the clock's day.
            return onDate(s, date.year, date.monthValue, date.dayOfMonth) && sec >= start && sec < end
        }
        if (end == start) {
            // A whole day: the listed day is the clock's day, and the next day's hours too.
            return (onDate(s, date.year, date.monthValue, date.dayOfMonth) && sec >= start) ||
                (sec < 86_400L && onDate(s, date.minusDays(1).year, date.minusDays(1).monthValue, date.minusDays(1).dayOfMonth))
        }
        // Past midnight: the listed day's late hours, or the previous listing day's early hours.
        if (sec >= start) return onDate(s, date.year, date.monthValue, date.dayOfMonth)
        val before = date.minusDays(1)
        return sec < end && onDate(s, before.year, before.monthValue, before.dayOfMonth)
    }


    private fun seconds(at: LocalDateTime): Long = at.hour * 3_600L + at.minute * 60L + at.second

    /**
     * Every listing matching [query], in file order. A bare word matches the station name, language, target or site;
     * `"quoted"` matches the station name exactly; `site:a` matches one transmitter-site code.
     */
    fun search(r: EibiResult, query: String): List<EibiStation> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val siteMatch = Regex("^site:(\\S+)$", RegexOption.IGNORE_CASE).find(q)
        if (siteMatch != null) {
            val want = siteMatch.groupValues[1].lowercase()
            return r.stations.filter { it.site.lowercase() == want }
        }
        if (q.length > 1 && q.startsWith("\"") && q.endsWith("\"")) {
            val want = q.removeSurrounding("\"").lowercase()
            return r.stations.filter { it.station.lowercase() == want }
        }
        val word = q.lowercase()
        return r.stations.filter {
            it.station.lowercase().contains(word) || it.language.lowercase().contains(word) ||
                it.target.lowercase().contains(word) || it.site.lowercase().contains(word)
        }
    }
    /** The UTC instant of a wall-clock reading, for tests and for the screen's clock. */
    fun toEpochSec(text: String): Long = LocalDateTime.parse(text, TIME).toEpochSecond(java.time.ZoneOffset.UTC)

    /**
     * The season file for a UTC instant: `sked-B<yy>.csv` is the winter (B) season, which runs from the last
     * Sunday of October to the last Sunday of March, and `sked-A<yy>.csv` the summer (A) one. January to March is
     * the winter file of the year before, so it does not run stale on the last Sunday of March.
     */
    fun seasonFile(epochSec: Long): String {
        val d = java.time.Instant.ofEpochSecond(epochSec).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val year = d.year
        val lastMarch = lastSunday(year, 3)
        val lastOctober = lastSunday(year, 10)
        val md = d.monthValue * 100 + d.dayOfMonth
        return when {
            // Winter of the year before: 1 January to the last Sunday of March.
            d.monthValue < 3 || d.monthValue == 3 && d.dayOfMonth < lastMarch -> "sked-B" + (year - 1).toString().takeLast(2) + ".csv"
            d.monthValue == 3 && d.dayOfMonth >= lastMarch -> "sked-A" + year.toString().takeLast(2) + ".csv"
            md < 1000 + lastOctober -> "sked-A" + year.toString().takeLast(2) + ".csv"
            else -> "sked-B" + year.toString().takeLast(2) + ".csv"
        }
    }

    /** The season a file name belongs to, for the screen ("Winter 2026/2027"). */
    fun seasonName(file: String): String {
        val m = Regex("^sked-([AB])(\\d{2})\\.csv$").find(file) ?: return file
        val (half, yy) = m.destructured
        val year = 2000 + yy.toInt()
        return if (half == "B") "Winter $year/${(year + 1).toString().takeLast(2)}" else "Summer $year"
    }
    /**
     * The season file before [file], for the days just after a change when the site has not published the new one
     * yet. A B (winter) file follows the A (summer) file of the same year, and an A file the B file of the year
     * before. Null when the name is not a season file.
     */
    fun previousSeasonFile(file: String): String? {
        val m = Regex("^sked-([AB])(\\d{2})\\.csv$").find(file) ?: return null
        val (half, yy) = m.destructured
        return if (half == "B") "sked-A$yy.csv" else "sked-B" + (yy.toInt() - 1).toString().takeLast(2) + ".csv"
    }
}
