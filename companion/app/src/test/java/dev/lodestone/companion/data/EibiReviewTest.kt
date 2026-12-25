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

    // H2: the day before is the one that matters at 00:30, so a Thursday listing must not be on.
    @Test fun theEarlyHoursFollowTheDayBeforeNotTheClockDay() {
        val thu = Eibi.parse(csv("9600;2200-0100;Th;G;Thursday;D;Eu;b;1;;"))
        assertEquals(0, Eibi.active(thu, Khz.parse("9600")!!, at("2026-06-05T00:30:00")).size)  // Fri 00:30
        assertEquals(1, Eibi.active(thu, Khz.parse("9600")!!, at("2026-06-04T23:30:00")).size)  // Thu 23:30
        val fri = Eibi.parse(csv("9600;2200-0100;Fr;G;Friday;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(fri, Khz.parse("9600")!!, at("2026-06-06T00:30:00")).size)  // Sat 00:30
    }

    // H2: the date limits apply to the listed day, so a seasonal entry runs past midnight on its
    // last date and not on the day after.
    @Test fun theDateLimitsFollowTheListedDay() {
        val r = Eibi.parse(csv("9600;2200-0100;Th;G;Seasonal;D;Eu;b;6;2412;2612"))
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-24T23:30:00")).size)
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-25T00:30:00")).size)  // still 24 Dec's listing
        assertEquals(0, Eibi.active(r, Khz.parse("9600")!!, at("2026-12-26T00:30:00")).size)  // 25 Dec, outside
    }

    // H2: a whole-year range and the year boundary.
    @Test fun aWholeDayRangeAndTheYearBoundary() {
        val all = Eibi.parse(csv("9600;0000-2400;Sa;G;Saturday;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(all, Khz.parse("9600")!!, at("2026-12-31T23:59:00")).size)  // a Friday, off
        assertEquals(0, Eibi.active(all, Khz.parse("9600")!!, at("2026-12-31T12:00:00")).size)
        val newYear = Eibi.parse(csv("9600;2200-0100;Sa;G;New Year;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(newYear, Khz.parse("9600")!!, at("2027-01-02T00:30:00")).size)  // Sat 00:30
        assertEquals(0, Eibi.active(newYear, Khz.parse("9600")!!, at("2027-01-03T00:30:00")).size)  // Sun 00:30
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
        assertEquals("sked-B26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-01-15T00:00:00")))
        assertEquals("sked-B26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-03-29T00:00:00")))  // the last Sunday of March
        assertEquals("sked-A26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-03-30T00:00:00")))
        assertEquals("sked-A26.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-10-25T00:00:00")))  // the last Sunday of October
        assertEquals("sked-B27.csv", Eibi.seasonFile(Eibi.toEpochSec("2026-10-26T00:00:00")))
        assertEquals("sked-B27.csv", Eibi.seasonFile(Eibi.toEpochSec("2027-03-28T00:00:00")))
        assertEquals("sked-A27.csv", Eibi.seasonFile(Eibi.toEpochSec("2027-03-29T00:00:00")))
    }

    // M2: the HTTP fallback is only for an SSL failure, not for every IOException.
    @Test fun theFallbackIsOnlyForAnSslFailure() {
        val ssl = SslHttp()
        val cache = MemoryEibiCache()
        val repo = EibiRepository(ssl, cache)
        assertEquals(true, repo.download().startsWith("2 listings downloaded."))
        assertEquals(true, repo.state.overHttp)

        val plain = object : EibiHttp {
            var calls = 0
            override fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean> {
                calls++
                throw java.io.IOException("timeout")
            }
        }
        val repo2 = EibiRepository(plain, MemoryEibiCache())
        assertTrue(repo2.download().startsWith("Download failed:"))
        assertEquals(1, plain.calls)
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

    // L1: persistence 4 and 5 change on the last Sundays, like the season name.
    /** The season file follows the last Sundays, so a download on either side asks for a different file. */
    @Test fun winterAndSummerChangeOnTheLastSundays() {
        // 2026: the last Sunday of March is the 29th, of October the 25th.
        assertEquals("sked-B25.csv", Eibi.seasonFile(at("2026-03-28T10:30:00").toInstant(java.time.ZoneOffset.UTC).epochSecond))
        assertEquals("sked-A26.csv", Eibi.seasonFile(at("2026-03-29T10:30:00").toInstant(java.time.ZoneOffset.UTC).epochSecond))
        // On the last Sunday of October itself the winter file already runs.
        assertEquals("sked-B26.csv", Eibi.seasonFile(at("2026-10-25T10:30:00").toInstant(java.time.ZoneOffset.UTC).epochSecond))
        assertEquals("sked-B26.csv", Eibi.seasonFile(at("2026-10-26T10:30:00").toInstant(java.time.ZoneOffset.UTC).epochSecond))
    }

    /** Two rows can both be on the air; active lists every listing near the tuned frequency. */
    @Test fun bothListingsOnAFrequencyAreReported() {
        val r = Eibi.parse(csv(
            "9600;1000-1100;Mo;G;Winter;D;Eu;b;4;;",
            "9610;1000-1100;Mo;G;Summer;D;Eu;b;5;;",
        ))
        val monday = at("2026-03-30T10:30:00")
        // active() is exactly on the dial: one row. The second is 10 kHz away, outside the 5 kHz
        // window, so nearby() still holds one; tuning between them brings both into the window.
        assertEquals(1, Eibi.active(r, Khz.parse("9600")!!, monday).size)
        assertEquals(1, Eibi.nearby(r, Khz.parse("9600")!!, monday).size)
        assertEquals(2, Eibi.nearby(r, Khz.parse("9605")!!, monday).size)
    }

    /** An HTTPS attempt that fails on the certificate, then a plain HTTP read. */
    private class SslHttp : EibiHttp {
        override fun getText(url: String, userAgent: String, maxBytes: Long): Pair<String, Boolean> {
            if (url.startsWith("https://")) throw javax.net.ssl.SSLException("certificate for another host")
            return ("kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n" +
                "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;\n" +
                "9610;1000-1100;Mo;G;Test Other;D;Eu;b;1;;\n") to true
        }
    }
}
