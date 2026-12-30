package com.webdavsync

import com.webdavsync.sync.CronExpression
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class CronExpressionTest {

    @Test
    fun parsesListsRangesStepsAndNormalizesSunday() {
        val every15 = CronExpression.parse("*/15 * * * *")
        assertTrue(every15.ok)
        assertEquals(setOf(0, 15, 30, 45), every15.parsed!!.minutes)
        assertEquals((0..23).toSet(), every15.parsed!!.hours)

        val workHours = CronExpression.parse("0,30 9-17 * * 1-5")
        assertTrue(workHours.ok)
        assertEquals(setOf(0, 30), workHours.parsed!!.minutes)
        assertEquals((9..17).toSet(), workHours.parsed!!.hours)
        assertEquals(setOf(1, 2, 3, 4, 5), workHours.parsed!!.daysOfWeek)
        assertFalse(workHours.parsed!!.domRestricted)
        assertTrue(workHours.parsed!!.dowRestricted)

        val stepped = CronExpression.parse("0-10/5 8,20 * 1,6 0,7")
        assertTrue(stepped.ok)
        assertEquals(setOf(0, 5, 10), stepped.parsed!!.minutes)
        assertEquals(setOf(8, 20), stepped.parsed!!.hours)
        assertEquals(setOf(1, 6), stepped.parsed!!.months)
        // Both 0 and 7 normalize to Sunday.
        assertEquals(setOf(0), stepped.parsed!!.daysOfWeek)
    }

    @Test
    fun matchesTimeAndMonthAndWeekdayRestrictions() {
        val parsed = CronExpression.parse("15 9-17 * * 1-5").parsed!!
        assertTrue(parsed.matches(LocalDateTime.of(2026, 1, 5, 9, 15))) // Monday
        assertFalse(parsed.matches(LocalDateTime.of(2026, 1, 5, 8, 15)))
        assertFalse(parsed.matches(LocalDateTime.of(2026, 1, 5, 9, 16)))
        assertFalse(parsed.matches(LocalDateTime.of(2026, 1, 4, 9, 15))) // Sunday
        assertTrue(parsed.matchesDate(LocalDate.of(2026, 1, 5)))
        assertFalse(parsed.matchesDate(LocalDate.of(2026, 1, 4)))

        val monthOnly = CronExpression.parse("0 0 * 2 *").parsed!!
        assertTrue(monthOnly.matchesDate(LocalDate.of(2026, 2, 10)))
        assertFalse(monthOnly.matchesDate(LocalDate.of(2026, 3, 10)))
    }

    @Test
    fun domAndDowUseVixieOrSemanticsWhenBothRestricted() {
        val both = CronExpression.parse("0 0 1 * 1").parsed!!
        assertTrue(both.domRestricted && both.dowRestricted)
        // 2026-01-01 is Thursday: matches day-of-month 1.
        assertTrue(both.matchesDate(LocalDate.of(2026, 1, 1)))
        // 2026-01-05 is Monday: matches day-of-week 1 even though DOM != 1.
        assertTrue(both.matchesDate(LocalDate.of(2026, 1, 5)))
        // 2026-01-06 is Tuesday and not the 1st.
        assertFalse(both.matchesDate(LocalDate.of(2026, 1, 6)))

        val domOnly = CronExpression.parse("0 0 1 * *").parsed!!
        assertTrue(domOnly.matchesDate(LocalDate.of(2026, 1, 1)))
        assertFalse(domOnly.matchesDate(LocalDate.of(2026, 1, 5)))

        val dowOnly = CronExpression.parse("0 0 * * 1").parsed!!
        assertTrue(dowOnly.matchesDate(LocalDate.of(2026, 1, 5)))
        assertFalse(dowOnly.matchesDate(LocalDate.of(2026, 1, 1)))

        val all = CronExpression.parse("0 0 * * *").parsed!!
        assertTrue(all.matchesDate(LocalDate.of(2026, 1, 1)))
        assertTrue(all.matchesDate(LocalDate.of(2026, 1, 4)))
    }

    @Test
    fun invalidSyntaxAndRangesAreRejectedWithClearErrors() {
        fun errors(expr: String) = CronExpression.validate(expr)
        assertTrue(errors("").single().contains("blank"))
        assertTrue(errors("* * * *").single().contains("exactly 5 fields"))
        assertTrue(errors("* * * * * *").single().contains("exactly 5 fields"))
        assertTrue(errors("60 * * * *").any { it.contains("minute") && it.contains("0..59") })
        assertTrue(errors("* 24 * * *").any { it.contains("hour") && it.contains("0..23") })
        assertTrue(errors("* * 0 * *").any { it.contains("day-of-month") && it.contains("1..31") })
        assertTrue(errors("* * 32 * *").any { it.contains("day-of-month") && it.contains("1..31") })
        assertTrue(errors("* * * 0 *").any { it.contains("month") && it.contains("1..12") })
        assertTrue(errors("* * * 13 *").any { it.contains("month") && it.contains("1..12") })
        assertTrue(errors("* * * * 8").any { it.contains("day-of-week") && it.contains("0..7") })
        assertTrue(errors("10-5 * * * *").any { it.contains("start must be <= end") })
        assertTrue(errors("*/0 * * * *").any { it.contains("step") })
        assertTrue(errors("*/61 * * * *").any { it.contains("step") })
        assertTrue(errors("*/x * * * *").any { it.contains("step") })
        assertTrue(errors("5/2 * * * *").any { it.contains("step requires") })
        assertTrue(errors("1, * * * *").any { it.contains("empty list item") })
        assertTrue(errors("MON * * * *").any { it.contains("invalid value") })
        assertTrue(errors("? * * * *").any { it.contains("invalid value") })
        assertTrue(errors("0 0 ? * *").any { it.contains("invalid value") })
        assertTrue(errors("1-2-3 * * * *").any { it.contains("invalid range") })
        assertTrue(errors("1- * * * *").any { it.contains("invalid range") })
        assertNull(CronExpression.parse("60 * * * *").parsed)
    }

    @Test
    fun impossibleCalendarDatesAreRejectedButLeapDayIsValid() {
        val feb30 = CronExpression.parse("0 0 30 2 *")
        assertFalse(feb30.ok)
        assertTrue(feb30.errors.any { it.contains("never occurs") })
        assertFalse(CronExpression.parse("0 0 31 4 *").ok)
        assertFalse(CronExpression.parse("0 0 31 2,4,6,9,11 *").ok)

        val leap = CronExpression.parse("0 0 29 2 *")
        assertTrue(leap.ok)
        assertTrue(leap.parsed!!.matchesDate(LocalDate.of(2028, 2, 29)))
        assertFalse(leap.parsed!!.matchesDate(LocalDate.of(2028, 2, 28)))

        // With DOW also restricted explicitly (no star flag), Vixie OR means
        // Monday matches even though Feb 30 is impossible, so it is valid.
        assertTrue(CronExpression.parse("0 0 30 2 1").ok)
        // A star step (dow star flag) switches to AND, so Feb 30 is impossible.
        assertFalse(CronExpression.parse("0 0 30 2 */1").ok)
    }

    @Test
    fun vixieStarFlagMakesDomStepAndDowMatchTogether() {
        // DOM starts with '*' (star flag), DOW does not -> AND semantics:
        // odd day-of-month AND Monday.
        val stepped = CronExpression.parse("0 9 */2 * 1")
        assertTrue(stepped.ok)
        val parsed = stepped.parsed!!
        assertFalse("*/2 has the star flag, so it is not explicitly restricted", parsed.domRestricted)
        assertTrue(parsed.dowRestricted)
        // 2026-01-05 is Monday and odd -> matches.
        assertTrue(parsed.matchesDate(LocalDate.of(2026, 1, 5)))
        // 2026-01-12 is Monday but even -> does not match.
        assertFalse(parsed.matchesDate(LocalDate.of(2026, 1, 12)))
        // 2026-01-07 is odd but Wednesday -> does not match.
        assertFalse(parsed.matchesDate(LocalDate.of(2026, 1, 7)))
        // 2026-01-01 is odd Thursday -> does not match.
        assertFalse(parsed.matchesDate(LocalDate.of(2026, 1, 1)))

        // Both explicit (no star flag) stays OR.
        val orSpec = CronExpression.parse("0 9 1 * 1").parsed!!
        assertTrue(orSpec.domRestricted && orSpec.dowRestricted)
        assertTrue(orSpec.matchesDate(LocalDate.of(2026, 1, 1))) // DOM 1
        assertTrue(orSpec.matchesDate(LocalDate.of(2026, 1, 5))) // Monday
    }

    @Test
    fun hasPossibleDateChecksGregorianWeekdayIntersections() {
        val feb29 = CronExpression.parse("0 0 29 2 *").parsed!!
        // Feb 29 falls on every weekday across the 400-year cycle.
        assertTrue(CronExpression.hasPossibleDate(feb29, setOf(1)))
        val mondays = CronExpression.parse("0 9 * * 1").parsed!!
        assertFalse(CronExpression.hasPossibleDate(mondays, setOf(2)))
        assertTrue(CronExpression.hasPossibleDate(mondays, setOf(1)))
        // 30 Feb only matches Monday via OR; Tuesday is impossible.
        val feb30OrMonday = CronExpression.parse("0 0 30 2 1").parsed!!
        assertTrue(CronExpression.hasPossibleDate(feb30OrMonday, setOf(1)))
        assertFalse(CronExpression.hasPossibleDate(feb30OrMonday, setOf(2)))
    }

    @Test
    fun parseCachesByTrimmedExpressionWithoutChangingResults() {
        val first = CronExpression.parse("  0 9 * * 1-5  ")
        val second = CronExpression.parse("0 9 * * 1-5")
        assertSame(first, second)
        assertTrue(first.ok)
        assertEquals(setOf(1, 2, 3, 4, 5), first.parsed!!.daysOfWeek)

        val badFirst = CronExpression.parse("bad")
        val badSecond = CronExpression.parse(" bad ")
        assertSame(badFirst, badSecond)
        assertFalse(badFirst.ok)
        assertTrue(badFirst.errors.isNotEmpty())

        val other = CronExpression.parse("*/15 * * * *")
        assertTrue(other.ok)
        assertEquals(setOf(0, 15, 30, 45), other.parsed!!.minutes)
    }
}
