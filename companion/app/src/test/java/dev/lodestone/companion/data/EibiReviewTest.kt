// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

/** The review findings on the EiBi matcher: the early hours of a wrapped range belong to the day
 * before, `next` reaches past midnight, the season file name follows the year, and a day token
 * that cannot be read is shown rather than dropped. */
class EibiReviewTest {
    private val header = "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n"
    private fun csv(vararg lines: String) = header + lines.joinToString("\n") + "\n"
    private fun at(text: String) = LocalDateTime.parse(text, Eibi.TIME)

    // H2: 2200-0100 on Friday is on at Friday 22:30 and at Saturday 00:30, and off at
    // Saturday 22:30 and Sunday 00:30.
    @Test fun aWrappedRangeOnTheListedDayAndTheNextMorning() {
        val r = Eibi.parse(csv("9600;2200-0100;Fr;G;Night owl;D;Eu;b;1;;"))
        val s = r.stations.single()
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-05T22:30:00")).size)  // Fri 22:30
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-06T00:30:00")).size)  // Sat 00:30
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-06T22:30:00")).size)  // Sat 22:30, not Friday
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-07T00:30:00")).size)  // Sun 00:30
    }

    // H2: the early hours belong to the day before, so a Thursday listing is on at Friday 00:30
    // and a Friday listing is off then.
    @Test fun theEarlyHoursFollowTheDayBeforeNotTheClockDay() {
        val thu = Eibi.parse(csv("9600;2200-0100;Th;G;Thursday;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(thu, Khz.parse("9600")!!, at("2026-06-05T00:30:00")).size)  // Fri 00:30, still Thursday's listing
        assertEquals(1, Eibi.active(thu, Khz.parse("9600")!!, at("2026-06-04T23:30:00")).size)  // Thu 23:30
        assertEquals(0, Eibi.active(thu, Khz.parse("9600")!!, at("2026-06-05T23:30:00")).size)  // Fri 23:30, not Thursday
        val fri = Eibi.parse(csv("9600;2200-0100;Fr;G;Friday;D;Eu;b;1;;"))
        assertEquals(0, Eibi.active(fri, Khz.parse("9600")!!, at("2026-06-05T00:30:00")).size)  // Fri 00:30, belongs to Thursday
        assertEquals(1, Eibi.active(fri, Khz.parse("9600")!!, at("2026-06-06T00:30:00")).size)  // Sat 00:30, belongs to Friday
    }

    // H2: the date limits apply to the listed day, so a seasonal entry runs past midnight on its
    // last date and not on the day after.
    @Test fun theDateLimitsFollowTheListedDay() {
        val r = Eibi.parse(csv("9600;2200-0100;Th;G;Seasonal;D;Eu;b;6;2412;2612"))
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-24T23:30:00")).size)
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-25T00:30:00")).size)  // still 24 Dec's listing
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-26T00:30:00")).size)  // 25 Dec, outside
    }

    // H2: a date range that crosses the year (1 Dec to 15 Jan) is on at both ends.
    @Test fun aDateRangeCrossingNewYearCoversBothEnds() {
        val r = Eibi.parse(csv("9600;1000-1100;Mo;G;Winter;D;Eu;b;6;0112;1501"))
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-21T10:30:00")).size)  // 21 Dec, a Monday
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-15T10:30:00")).size)  // 15 June, a Monday, outside
    }

    // H2: a whole-day range is on only on its listed day, and a wrapped range crossing the
    // year boundary keeps the day before at the new year's first minutes.
    @Test fun aWholeDayRangeAndTheYearBoundary() {
        val all = Eibi.parse(csv("9600;0000-2400;Sa;G;Saturday;D;Eu;b;1;;"))
        assertEquals(0, Eibi.active(all, Khz.parse("9600")!!, at("2026-12-31T23:59:00")).size)  // New Year's Eve, a Thursday
        assertEquals(1, Eibi.active(all, Khz.parse("9600")!!, at("2027-01-02T12:00:00")).size)  // the first Saturday of 2027
        val newYear = Eibi.parse(csv("9600;2200-0100;Th;G;New Year;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(newYear, Khz.parse("9600")!!, at("2026-12-31T23:30:00")).size)  // Thu 23:30
        assertEquals(1, Eibi.active(newYear, Khz.parse("9600")!!, at("2027-01-01T00:30:00")).size)  // Fri 00:30, still 31 Dec's listing
        assertEquals(0, Eibi.active(newYear, Khz.parse("9600")!!, at("2027-01-01T23:30:00")).size)  // Fri 23:30, not Thursday
    }

    // H2: a whole-day row written 0000-0000 is on its listed day only, not the next one.
    @Test fun aWholeDayZeroRangeIsOnTheListedDayOnly() {
        val r = Eibi.parse(csv("9600;0000-0000;Fr;G;Friday;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-05T12:00:00")).size)  // Fri
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-06T12:00:00")).size)  // Sat
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-06-04T12:00:00")).size)  // Thu
    }

    // H3: next() looks past midnight, at the next day's own onDate.
    @Test fun nextReachesPastMidnight() {
        val r = Eibi.parse(csv(
            "9600;0010-0100;Sa;G;Just after midnight;D;Eu;b;1;;",
        ))
        // Fri 23:30: the Saturday listing starts at 00:10, 40 minutes away.
        val next = Eibi.next(r, Khz.parse("9600")!!, at("2026-06-05T23:30:00"))
        assertEquals(listOf("Just after midnight"), next.map { it.station.station })
    }

    // H3: a daily listing whose start has already passed today is next tomorrow, at tomorrow's start.
    @Test fun nextUsesTomorrowsStartWhenTodaysHasPassed() {
        val r = Eibi.parse(csv("9600;0010-0100;;G;Daily;D;Eu;b;1;;"))
        val next = Eibi.next(r, Khz.parse("9600")!!, at("2026-06-05T23:30:00"))
        assertEquals(1, next.size)
        assertEquals(600L + 86_400L, next.single().startsAtSec)
    }

    // H3: a listing whose next-day start is out of the window is not next.
    @Test fun nextDoesNotReachBeyondTheHour() {
        val r = Eibi.parse(csv("9600;0130-0200;Sa;G;Too far;D;Eu;b;1;;"))
        assertTrue(Eibi.next(r, Khz.parse("9600")!!, at("2026-06-05T23:30:00")).isEmpty())
    }

    // H3: the same listing is not next when the clock is already past its start.
    @Test fun nextSkipsAListingAlreadyStarted() {
        val r = Eibi.parse(csv("9600;0000-0100;Sa;G;Started;D;Eu;b;1;;"))
        assertTrue(Eibi.next(r, Khz.parse("9600")!!, at("2026-06-06T00:30:00")).isEmpty())
    }

    // M1: the season file name follows the year, from the last Sundays.
    @Test fun theSeasonNameFollowsTheYear() {
        assertEquals("sked-B25.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-01-15T00:00:00")))
        assertEquals("sked-A26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-03-29T00:00:00")))  // the last Sunday of March
        assertEquals("sked-A26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-03-30T00:00:00")))
        assertEquals("sked-B26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-10-25T00:00:00")))  // the last Sunday of October
        assertEquals("sked-B26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-10-26T00:00:00")))
        assertEquals("sked-A27.csv", Eibi.seasonFile(Eibi.toEpochSec("2027-03-28T00:00:00")))  // the last Sunday of March
        assertEquals("sked-A27.csv", Eibi.seasonFile(Eibi.toEpochSec("2027-03-29T00:00:00")))
    }

    // M2: the HTTP fallback is only for an SSL failure, not for every IOException.
    @Test fun theFallbackIsOnlyForAnSslFailure() {
        // An SSL failure on https drops to plain HTTP.
        val ssl = SeasonHttp(opener = { url, _, _ ->
            if (url.startsWith("https://")) throw javax.net.ssl.SSLException("certificate for another host")
            "body"
        })
        assertEquals("body" to true, ssl.getText("https://www.eibispace.de/dx/sked-B26.csv", "ua", 1000))

        // Any other IOException surfaces; it is not a reason to retry without encryption.
        val timeout = SeasonHttp(opener = { _, _, _ -> throw java.io.IOException("timeout") })
        var thrown: java.io.IOException? = null
        try {
            timeout.getText("https://www.eibispace.de/dx/sked-B26.csv", "ua", 1000)
        } catch (e: java.io.IOException) {
            thrown = e
        }
        assertNotNull(thrown)
        assertEquals("timeout", thrown!!.message)
    }

    // M3: commas split first, then a hyphen is a range inside one part.
    @Test fun commasSplitFirstThenHyphensRange() {
        fun d(t: String) = (EibiDays.parse(t) as EibiDays.Weekdays).days
        assertEquals(listOf(1, 2, 3, 4, 5, 7), d("Mo-Fr,Su"))
        assertEquals(listOf(6, 7, 1, 3), d("Sa-Mo,We"))
        assertEquals(listOf(1, 2, 3, 4, 5), d("Mo-Fr"))
        assertEquals(listOf(1, 2, 7), d("Mo,Tu,Su"))
    }

    // M4: a token that cannot be read is kept as text and matches nothing.
    @Test fun anUnreadableDayTokenIsNamedAndMatchesNothing() {
        val r = Eibi.parse(csv(
            "9600;1000-1100;irr;G;Irregular;D;Eu;b;1;;",
            "9610;1000-1100;alt;G;Alternate;D;Eu;b;1;;",
            "9620;1000-1100;tent;G;Tentative;D;Eu;b;1;;",
        ))
        assertEquals(listOf("irr", "alt", "tent"), r.stations.map { it.dayToken })
        assertTrue(r.stations.all { it.days is EibiDays.Weekdays && (it.days as EibiDays.Weekdays).days.isEmpty() })
        assertTrue(Eibi.active(r, Khz.parse("9600")!!, at("2026-06-01T10:30:00")).isEmpty())
        // The screen shows them, so the uncertain list is not empty.
        assertTrue(r.uncertain.isNotEmpty())
    }

    /** Two rows can both be on the air at once, and both are read from the same file. */
    @Test fun bothListingsOnAFrequencyAreReported() {
        val r = Eibi.parse(csv(
            "9600;1000-1100;Mo;G;First;D;Eu;b;1;;",
            "9610;1000-1100;Mo;G;Second;D;Eu;b;1;;",
        ))
        assertEquals(2, r.stations.size)
        val monday = at("2026-03-30T10:30:00")
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, monday).size)
        assertEquals(1, Eibi.active(r, Khz.parse("9610")!!, monday).size)
    }
}
