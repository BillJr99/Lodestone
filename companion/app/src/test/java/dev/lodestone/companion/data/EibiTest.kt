// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The EiBi season CSV (README.TXT sections C and D), parsed and matched. Every line here is made up: no EiBi
 * record, station name or schedule ships in the app or its tests.
 */
class EibiTest {
    private fun at(text: String) = LocalDateTime.parse(text, Eibi.TIME)

    private val header = "kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;\n"

    private fun csv(vararg lines: String) = header + lines.joinToString("\n") + "\n"

    private fun parse(text: String) = Eibi.parse(text)

    @Test fun readsEveryColumnAndSkipsNothingInACleanFile() {
        val r = parse(csv("9600;1000-1100;Mo,We;G;Test Berlin;D;Eu;b;1;;"))
        assertEquals(1, r.stations.size)
        assertEquals(0, r.skipped)
        val s = r.stations.single()
        assertEquals("9600", s.khz.toString())
        assertEquals(600, s.startMin); assertEquals(660, s.endMin)
        assertEquals(listOf(1, 3), (s.days as EibiDays.Weekdays).days)
        assertEquals("G", s.itu); assertEquals("Test Berlin", s.station)
        assertEquals("D", s.language); assertEquals("Eu", s.target); assertEquals("b", s.site)
        assertEquals(1, s.persistence)
    }

    @Test fun badLinesAreSkippedAndCounted() {
        val r = parse(csv(
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;",
            "",
            "only;two;fields",
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1", // ten semicolons, not eleven
            "abc;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;",
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;notanumber;;",
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;1201;1202;extra", // twelve semicolons
            "5;1000-1100;Mo;G;Too low;D;Eu;b;1;;",
            "40000;1000-1100;Mo;G;Too high;D;Eu;b;1;;",
            "9600;2500-2600;Mo;G;Bad time;D;Eu;b;1;;",
            "9600;1000-1100;89;G;Bad days;D;Eu;b;1;;",
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;8;;", // inactive entry
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;",
        ))
        // The blank line is not a line of the file, so nine of the twelve remaining lines are skipped and three
        // listings stand: the first, the `12` digit run (Monday and Tuesday, which is valid) and the last.
        assertEquals(3, r.stations.size)
        assertEquals(9, r.skipped)
        assertEquals("Test Berlin", r.stations.first().station)
    }

    @Test fun daysBlankMeansDailyAndWeekdayNamesAndNumbersAreRead() {
        val r = parse(csv(
            "9600;1000-1100;;G;Daily;D;Eu;b;1;;",
            "9610;1000-1100;Mo,Tu;G;Weekdays;D;Eu;b;1;;",
            "9620;1000-1100;Mo-Fr;G;Weekday range;D;Eu;b;1;;",
            "9630;1000-1100;Sa,Su;G;Weekend;D;Eu;b;1;;",
            "9640;1000-1100;1235;G;Digits;D;Eu;b;1;;",
            "9650;1000-1100;Su-Sa;G;Week wrap;D;Eu;b;1;;",
        ))
        assertEquals(6, r.stations.size)
        fun d(i: Int) = (r.stations[i].days as EibiDays.Weekdays).days
        // A blank day column means every day, not "no day".
        assertTrue(r.stations[0].days is EibiDays.EveryDay)
        assertEquals(listOf(1, 2), d(1))
        assertEquals(listOf(1, 2, 3, 4, 5), d(2))
        assertEquals(listOf(6, 7), d(3))
        assertEquals(listOf(1, 2, 3, 5), d(4))
        assertEquals(listOf(7, 1, 2, 3, 4, 5, 6), d(5))
    }

    @Test fun dayRangesWrapAcrossSunday() {
        assertEquals(listOf(6, 7, 1), (EibiDays.parse("Sa-Mo") as EibiDays.Weekdays).days)
        assertEquals(listOf(7, 1, 2, 3, 4, 5, 6), (EibiDays.parse("Su-Sa") as EibiDays.Weekdays).days)
    }

    @Test fun theWholeWeekRangeIsEveryDay() {
        val all = EibiDays.parse("Su-Sa") as EibiDays.Weekdays
        assertTrue(all.days.containsAll(listOf(1, 2, 3, 4, 5, 6, 7)))
    }

    @Test fun commentDayTokensMatchNothing() {
        for (token in listOf("alt", "altFr", "harm", "imod", "irr", "Haj", "MF-15", "Ram", "tent", "test", "LSB", "USB")) {
            val d = EibiDays.parse(token)
            assertTrue("$token must not be read as a day", d is EibiDays.Weekdays && (d as EibiDays.Weekdays).days.isEmpty())
        }
    }

    @Test fun onARangeEndMatchesEvenWhenItWraps() {
        val d = EibiDays.Weekdays(listOf(6, 7, 1))
        assertTrue(d.onDay(6))
        assertTrue(d.onDay(1))
        assertFalse(d.onDay(2))
        assertTrue(EibiDays.Weekdays(emptyList()).onDay(3).not())
    }

    @Test fun nthWeekdayAndTheLastSundayOfApril2026() {
        val apr = csv(
            "9600;1000-1100;1.Sa;G;First Saturday;D;Eu;b;1;;",
            "9610;1000-1100;2.Su;G;Second Sunday;D;Eu;b;1;;",
            "9620;1000-1100;Last7;G;Last Sunday;D;Eu;b;1;;",
        )
        assertEquals(3, parse(apr).stations.size)
        assertTrue(EibiDays.NthWeekday(1, 6).onDate(2026, 4, 4))
        assertFalse(EibiDays.NthWeekday(1, 6).onDate(2026, 4, 11))
        assertTrue(EibiDays.NthWeekday(2, 7).onDate(2026, 4, 12))
        assertFalse(EibiDays.NthWeekday(2, 7).onDate(2026, 4, 5))
        assertTrue(EibiDays.Last7.onDate(2026, 4, 26))
        assertFalse(EibiDays.Last7.onDate(2026, 4, 19))
    }

    @Test fun aDateOnlyEntryMatchesThatDateAlone() {
        assertTrue(EibiDays.DateOnly(24, 12).onDate(2026, 12, 24))
        assertFalse(EibiDays.DateOnly(24, 12).onDate(2026, 12, 25))
        assertFalse(EibiDays.DateOnly(24, 12).onDate(2026, 12, 23))
    }

    @Test fun aTimeRangeOverMidnightKeepsItsStartAndEnd() {
        val r = parse(csv("9600;2200-0100;Mo;G;Night owl;D;Eu;b;1;;"))
        val s = r.stations.single()
        assertEquals(1320, s.startMin); assertEquals(60, s.endMin)
        // The range runs past midnight: its end is 24:00 plus the next day's early minutes.
        val sec = Eibi.at(s)
        assertEquals(1320 * 60L, sec.first)
        assertEquals(24 * 3600L + 60 * 60L, sec.second)
    }

    @Test fun theSameTimeRangeIsFoundFromEitherSideOfMidnight() {
        val r = parse(csv("9600;2200-0100;Mo;G;Night owl;D;Eu;b;1;;"))
        val s = r.stations.single()
        val now = at("2026-06-01T23:30:00")
        val hit = Eibi.active(r, Khz.parse("9600.0")!!, now)
        assertEquals(1, hit.size); assertEquals("Night owl", hit.single().station)
        val late = at("2026-06-02T00:15:00")
        // The early hours belong to the day before, so the Monday listing is still on.
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, late).size)
        val daily = parse(csv("9600;2200-0100;;G;Every night;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(daily, Khz.parse("9600.0")!!, late).size)
    }

    @Test fun midnightToMidnightRunsTheWholeDay() {
        val r = parse(csv("9600;0000-2400;;G;All day;D;Eu;b;1;;"))
        val s = r.stations.single()
        assertEquals(0, s.startMin); assertEquals(1440, s.endMin)
        assertEquals(0L, Eibi.at(s).first)
        assertEquals(24 * 3600L, Eibi.at(s).second)
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-06-01T12:00:00")).size)
    }

    @Test fun persistenceSixUsesTheDateLimits() {
        val r = parse(csv("9600;1000-1100;Mo;G;Seasonal;D;Eu;b;6;1712;2412"))
        val s = r.stations.single()
        assertEquals(6, s.persistence)
        // 1712 to 2412 is 17 to 24 December, and the listing is Monday only: 21 Dec 2026 is a Monday.
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-12-21T10:30:00")).size)
        assertEquals(0, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-12-24T10:30:00")).size) // a Thursday
        assertEquals(0, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-12-16T10:30:00")).size) // before the window
        assertEquals(0, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-12-25T10:30:00")).size) // after it
    }

    @Test fun persistenceFourAndFiveFollowTheWinterAndSummerSeason() {
        val r = parse(csv(
            "9600;1000-1100;Mo;G;Winter only;D;Eu;b;4;;",
            "9610;1000-1100;Mo;G;Summer only;D;Eu;b;5;;",
        ))
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-01-12T10:30:00")).size)
        assertEquals(0, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-07-13T10:30:00")).size)
        assertEquals(1, Eibi.active(r, Khz.parse("9610.0")!!, at("2026-07-13T10:30:00")).size)
        assertEquals(0, Eibi.active(r, Khz.parse("9610.0")!!, at("2026-01-12T10:30:00")).size)
    }

    @Test fun persistenceNineZeroIsAUtilityStationAndIsStillListed() {
        val r = parse(csv("9600;1000-1100;Mo;G;Utility;D;Eu;b;90;;"))
        val s = r.stations.single()
        assertEquals(90, s.persistence)
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00")).size)
    }

    @Test fun matchingIsByExactKilohertzAndAnUnknownTimeMatchesNothing() {
        val r = parse(csv("9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;"))
        assertEquals(1, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00")).size)
        assertEquals(0, Eibi.active(r, Khz.parse("9600.5")!!, at("2026-06-01T10:30:00")).size)
        assertEquals(0, Eibi.active(r, Khz.parse("9600.0")!!, at("2026-06-01T11:00:00")).size)
    }

    @Test fun nearbyIsSortedByDistanceInKilohertzAndKeepsOnlyFiveKilohertz() {
        val r = parse(csv(
            "9620;1000-1100;Mo;G;Twenty up;D;Eu;b;1;;",
            "9580;1000-1100;Mo;G;Twenty down;D;Eu;b;1;;",
            "9600;1000-1100;Mo;G;On frequency;D;Eu;b;1;;",
            "9605;1000-1100;Mo;G;Five up;D;Eu;b;1;;",
            "9595;1000-1100;Mo;G;Five down;D;Eu;b;1;;",
            "9606;1000-1100;Mo;G;Six up;D;Eu;b;1;;",
            "9594;1000-1100;Mo;G;Six down;D;Eu;b;1;;",
        ))
        val near = Eibi.nearby(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00"))
        assertEquals(3, near.size)
        assertEquals(listOf(0.0, 5.0, -5.0), near.map { it.distanceKhz })
        assertTrue(near.all { kotlin.math.abs(it.distanceKhz) <= 5.0 })
        assertEquals("On frequency", near.first().station.station)
    }

    @Test fun nextStartsWithinTheHourAndIsSortedByStartTime() {
        val r = parse(csv(
            "9600;1000-1100;Mo;G;Now;D;Eu;b;1;;",
            "9604;1040-1200;Mo;G;Later;D;Eu;b;1;;",
            "9620;1140-1200;Mo;G;Too far;D;Eu;b;1;;",
        ))
        val next = Eibi.next(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00"))
        assertEquals(listOf("Later"), next.map { it.station.station })
        assertTrue(next.single().startsAtSec > 0)
    }

    @Test fun nextFindsTheSoonestStartsWithinTheHour() {
        val r = parse(csv(
            "9601;1045-1200;Mo;G;Later in the hour;D;Eu;b;1;;",
            "9602;1200-1300;Mo;G;Past the hour;D;Eu;b;1;;",
            "3900;1045-1200;Mo;G;Another band;D;Eu;b;1;;",
        ))
        val next = Eibi.next(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00"))
        assertEquals(listOf("Later in the hour"), next.map { it.station.station })
    }

    @Test fun aStationAlreadyRunningIsNotANextOne() {
        val r = parse(csv("9610;1000-1200;Mo;G;Running;D;Eu;b;1;;"))
        val next = Eibi.next(r, Khz.parse("9610.0")!!, at("2026-06-01T10:30:00"))
        assertTrue(next.isEmpty())
    }

    @Test fun searchingMatchesStationLanguageTargetAndSite() {
        val r = parse(csv(
            "9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;",
            "9610;1000-1100;Mo;G;Other Voice;E;WNA;a;1;;",
        ))
        assertEquals(1, Eibi.search(r, "Test").size)
        assertEquals(1, Eibi.search(r, "test berlin").size)
        assertEquals(1, Eibi.search(r, "\"Other Voice\"").size)
        assertEquals(1, Eibi.search(r, "WNA").size)
        assertEquals(1, Eibi.search(r, "voice").size)
        assertEquals(1, Eibi.search(r, "site:b").size)
        assertEquals(1, Eibi.search(r, "site:a").size)
        assertTrue(Eibi.search(r, "nothing").isEmpty())
        assertTrue(Eibi.search(r, "").isEmpty())
    }

    @Test fun aCommentTokenThatNamesNoDayMatchesNothing() {
        val r = parse(csv("9600;1000-1100;irr;G;Irregular;D;Eu;b;1;;"))
        assertTrue(r.stations.single().days is EibiDays.Weekdays)
        assertTrue((r.stations.single().days as EibiDays.Weekdays).days.isEmpty())
        assertTrue(Eibi.active(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00")).isEmpty())
        assertTrue(Eibi.nearby(r, Khz.parse("9600.0")!!, at("2026-06-01T10:30:00")).isEmpty())
    }

    @Test fun theSampleFileParsesAndLoads() {
        val r = Eibi.parse(sampleEibiCsv())
        assertEquals(6, r.stations.size)
        assertEquals(1, r.skipped)
        assertEquals("Test Berlin", r.stations.first().station)
        assertEquals("9600", r.stations.first().khz.toString())
    }

    @Test fun aFileWithNoUsableLineIsAnErrorNotATrow() {
        val r = Eibi.parse("kHz;Time;Days;ITU;Station;Lng;Target;Remarks;P;Start;Stop\n")
        assertTrue(r.stations.isEmpty()); assertEquals(0, r.skipped)
        assertTrue(Eibi.parse("").stations.isEmpty())
    }

    @Test fun timesAreReadAsUtcAndTheInstantMatches() {
        val r = parse(csv("9600;1000-1100;Mo;G;Test Berlin;D;Eu;b;1;;"))
        val s = r.stations.single()
        val sec = Eibi.at(s)
        assertEquals(10 * 3600L, sec.first)
        assertEquals(11 * 3600L, sec.second)
        assertEquals(at("2026-06-01T10:30:00"), Eibi.toEpochSec("2026-06-01T10:30:00").let {
            java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneOffset.UTC).toLocalDateTime()
        })
    }
}
