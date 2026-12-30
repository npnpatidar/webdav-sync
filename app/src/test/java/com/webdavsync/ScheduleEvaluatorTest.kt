package com.webdavsync

import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.TimeWindow
import com.webdavsync.sync.ScheduleEvaluator
import com.webdavsync.sync.ScheduleEvaluator.Block
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class ScheduleEvaluatorTest {

    private fun ms(
        zone: ZoneId,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int = 0,
        laterOffset: Boolean = false,
    ): Long {
        var zdt = ZonedDateTime.of(year, month, day, hour, minute, second, 0, zone)
        if (laterOffset) zdt = zdt.withLaterOffsetAtOverlap()
        return zdt.toInstant().toEpochMilli()
    }

    private val utc = ZoneOffset.UTC
    private val minute = 60_000L

    @Test
    fun validationCoversIntervalsWeekdaysWindowsCronSkipAndPriority() {
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec()).isEmpty())
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(intervalMinutes = 15)).isEmpty())
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(intervalMinutes = 10080)).isEmpty())
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(intervalMinutes = 14)).any { it.contains("intervalMinutes") })
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(intervalMinutes = 10081)).any { it.contains("intervalMinutes") })

        val badDays = ScheduleEvaluator.validate(ScheduleSpec(weekdays = setOf(0, 1, 8)))
        assertEquals(2, badDays.size)
        assertTrue(badDays.all { it.contains("weekdays") })
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(weekdays = (1..7).toSet())).isEmpty())

        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(windows = listOf(TimeWindow(0, 1440)))).isEmpty())
        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(windows = listOf(TimeWindow(600, 600))))
                .any { it.contains("before endMinute") },
        )
        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(windows = listOf(TimeWindow(700, 600))))
                .any { it.contains("before endMinute") },
        )
        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(windows = listOf(TimeWindow(-1, 60))))
                .any { it.contains("startMinute") },
        )
        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(windows = listOf(TimeWindow(0, 1441))))
                .any { it.contains("endMinute") },
        )

        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(skipIfRecentMinutes = 0))
                .any { it.contains("skipIfRecentMinutes") },
        )
        assertTrue(
            ScheduleEvaluator.validate(ScheduleSpec(skipIfRecentMinutes = 10081))
                .any { it.contains("skipIfRecentMinutes") },
        )
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(skipIfRecentMinutes = 1)).isEmpty())
        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(skipIfRecentMinutes = 10080)).isEmpty())

        assertTrue(ScheduleEvaluator.validate(ScheduleSpec(cron = "not a cron")).any { it.contains("exactly 5 fields") })
        val noOverlap = ScheduleEvaluator.validate(
            ScheduleSpec(cron = "0 9 * * *", windows = listOf(TimeWindow(600, 660))),
        )
        assertTrue(noOverlap.any { it.contains("never falls inside") })

        assertTrue(ScheduleEvaluator.validatePriority(-10).isEmpty())
        assertTrue(ScheduleEvaluator.validatePriority(10).isEmpty())
        assertTrue(ScheduleEvaluator.validatePriority(-11).isNotEmpty())
        assertTrue(ScheduleEvaluator.validatePriority(11).isNotEmpty())
    }

    @Test
    fun intervalSpecIsDueAfterIntervalAndNeverRunIsImmediatelyDue() {
        val spec = ScheduleSpec(intervalMinutes = 15)
        val t = ms(utc, 2026, 1, 5, 10, 0)
        assertTrue(ScheduleEvaluator.isDue(spec, t, null, utc))
        assertFalse(ScheduleEvaluator.isDue(spec, t + 15 * minute - 1, t, utc))
        assertTrue(ScheduleEvaluator.isDue(spec, t + 15 * minute, t, utc))
        assertEquals(t + 15 * minute, ScheduleEvaluator.nextRun(spec, t, utc))
        // Strictly after the supplied anchor.
        assertEquals(t + 30 * minute, ScheduleEvaluator.nextRun(spec, t + 15 * minute, utc))
        val notDue = ScheduleEvaluator.evaluate(spec, t + 1 * minute, t, utc)
        assertFalse(notDue.due)
        assertEquals(Block.INTERVAL_NOT_DUE, notDue.block)
    }

    @Test
    fun intervalExpiryOutsideWindowWaitsForNextWindow() {
        val spec = ScheduleSpec(
            intervalMinutes = 15,
            windows = listOf(TimeWindow(9 * 60, 17 * 60)),
        )
        val last = ms(utc, 2026, 1, 5, 16, 50)
        // 16:50 + 15 min = 17:05, outside window -> next day 09:00.
        val expected = ms(utc, 2026, 1, 6, 9, 0)
        assertEquals(expected, ScheduleEvaluator.nextRun(spec, last, utc))
        // Outside the window the current time constraint blocks even when elapsed.
        val eval = ScheduleEvaluator.evaluate(spec, ms(utc, 2026, 1, 5, 17, 10), last, utc)
        assertFalse(eval.due)
        assertEquals(Block.WINDOW, eval.block)
        // Inside tomorrow's window after the scheduled occurrence -> due.
        assertTrue(ScheduleEvaluator.isDue(spec, ms(utc, 2026, 1, 6, 9, 0), last, utc))
    }

    @Test
    fun weekdayAndMultipleWindowsBoundaries() {
        val mondayOnly = ScheduleSpec(weekdays = setOf(1))
        val monday = ms(utc, 2026, 1, 5, 10, 0) // 2026-01-05 is Monday
        val tuesday = ms(utc, 2026, 1, 6, 10, 0)
        assertTrue(ScheduleEvaluator.isDue(mondayOnly, monday, null, utc))
        val tueEval = ScheduleEvaluator.evaluate(mondayOnly, tuesday, null, utc)
        assertFalse(tueEval.due)
        assertEquals(Block.WEEKDAY, tueEval.block)
        assertEquals(
            ms(utc, 2026, 1, 12, 0, 0),
            ScheduleEvaluator.nextRun(mondayOnly, tuesday, utc),
        )

        val windows = ScheduleSpec(
            windows = listOf(TimeWindow(9 * 60, 10 * 60), TimeWindow(20 * 60, 21 * 60)),
        )
        fun evalAt(h: Int, m: Int, s: Int = 0) =
            ScheduleEvaluator.evaluate(windows, ms(utc, 2026, 1, 5, h, m, s), null, utc)
        assertEquals(Block.WINDOW, evalAt(8, 59).block)
        assertTrue(evalAt(9, 0).due)
        assertTrue(evalAt(9, 59, 59).due)
        // Half-open: 10:00 is outside.
        assertEquals(Block.WINDOW, evalAt(10, 0).block)
        assertEquals(Block.WINDOW, evalAt(19, 59).block)
        assertTrue(evalAt(20, 0).due)
        assertEquals(Block.WINDOW, evalAt(21, 0).block)
        assertEquals(
            ms(utc, 2026, 1, 5, 9, 0),
            ScheduleEvaluator.nextRun(windows, ms(utc, 2026, 1, 5, 8, 0), utc),
        )
        assertEquals(
            ms(utc, 2026, 1, 5, 20, 0),
            ScheduleEvaluator.nextRun(windows, ms(utc, 2026, 1, 5, 10, 30), utc),
        )
    }

    @Test
    fun cronDueCatchesUpMissedOccurrenceWithoutDuplicates() {
        val spec = ScheduleSpec(cron = "*/15 * * * *")
        val ten = ms(utc, 2026, 1, 5, 10, 0)
        assertFalse(ScheduleEvaluator.isDue(spec, ten, ten, utc)) // no duplicate same minute
        assertEquals(ten + 15 * minute, ScheduleEvaluator.nextRun(spec, ten, utc))
        assertFalse(ScheduleEvaluator.isDue(spec, ten + 14 * minute + 59_000, ten, utc))
        assertEquals(
            Block.CRON_NOT_DUE,
            ScheduleEvaluator.evaluate(spec, ten + 14 * minute, ten, utc).block,
        )
        assertTrue(ScheduleEvaluator.isDue(spec, ten + 15 * minute, ten, utc))

        // Missed occurrences while the device was off run once on the next tick.
        val twelveOhSeven = ms(utc, 2026, 1, 5, 12, 7)
        assertTrue(ScheduleEvaluator.isDue(spec, twelveOhSeven, ten, utc))
        // After that actual run, next occurrence is 12:15 (not a second catch-up).
        assertEquals(twelveOhSeven + 8 * minute, ScheduleEvaluator.nextRun(spec, twelveOhSeven, utc))
        assertFalse(ScheduleEvaluator.isDue(spec, twelveOhSeven, twelveOhSeven, utc))
    }

    @Test
    fun cronNeverRunWaitsForFirstOccurrenceTodayAndCatchesUpAfterIt() {
        val daily = ScheduleSpec(cron = "0 12 * * *")
        assertFalse(ScheduleEvaluator.isDue(daily, ms(utc, 2026, 1, 5, 11, 59), null, utc))
        assertTrue(ScheduleEvaluator.isDue(daily, ms(utc, 2026, 1, 5, 12, 0), null, utc))
        // Never-run rule still catches up the occurrence that already passed today.
        assertTrue(ScheduleEvaluator.isDue(daily, ms(utc, 2026, 1, 5, 13, 0), null, utc))
    }

    @Test
    fun cronCombinesWithWeekdaysWindowsAndInterval() {
        val workLunch = ScheduleSpec(
            cron = "0 12 * * *",
            weekdays = setOf(1, 2, 3, 4, 5),
            windows = listOf(TimeWindow(11 * 60, 14 * 60)),
        )
        // Monday 2026-01-05 12:00
        assertTrue(ScheduleEvaluator.isDue(workLunch, ms(utc, 2026, 1, 5, 12, 0), null, utc))
        // Sunday is blocked by weekdays even though cron would match.
        val sunday = ScheduleEvaluator.evaluate(workLunch, ms(utc, 2026, 1, 4, 12, 0), null, utc)
        assertFalse(sunday.due)
        assertEquals(Block.WEEKDAY, sunday.block)
        // Outside the window on Monday is blocked.
        val evening = ScheduleEvaluator.evaluate(workLunch, ms(utc, 2026, 1, 5, 15, 0), null, utc)
        assertFalse(evening.due)
        assertEquals(Block.WINDOW, evening.block)
        // Next weekday occurrence at noon from Tuesday midnight is Tuesday noon.
        assertEquals(
            ms(utc, 2026, 1, 6, 12, 0),
            ScheduleEvaluator.nextRun(workLunch, ms(utc, 2026, 1, 6, 0, 0), utc),
        )
        // From Friday afternoon the next run skips the weekend to Monday noon.
        assertEquals(
            ms(utc, 2026, 1, 12, 12, 0),
            ScheduleEvaluator.nextRun(workLunch, ms(utc, 2026, 1, 9, 15, 0), utc),
        )

        val cronWithInterval = ScheduleSpec(cron = "*/15 * * * *", intervalMinutes = 60)
        val ten = ms(utc, 2026, 1, 5, 10, 0)
        assertEquals(ms(utc, 2026, 1, 5, 11, 0), ScheduleEvaluator.nextRun(cronWithInterval, ten, utc))
        assertFalse(ScheduleEvaluator.isDue(cronWithInterval, ms(utc, 2026, 1, 5, 10, 45), ten, utc))
        assertTrue(ScheduleEvaluator.isDue(cronWithInterval, ms(utc, 2026, 1, 5, 11, 0), ten, utc))

        val skipSpec = ScheduleSpec(cron = "*/15 * * * *", skipIfRecentMinutes = 30)
        assertEquals(ms(utc, 2026, 1, 5, 10, 30), ScheduleEvaluator.nextRun(skipSpec, ten, utc))
        assertEquals(
            Block.SKIP_RECENT,
            ScheduleEvaluator.evaluate(skipSpec, ms(utc, 2026, 1, 5, 10, 15), ten, utc).block,
        )
        assertTrue(ScheduleEvaluator.isDue(skipSpec, ms(utc, 2026, 1, 5, 10, 30), ten, utc))
    }

    @Test
    fun skipIfRecentAppliesWithIntervalAndNeverRunIgnoresIt() {
        val spec = ScheduleSpec(intervalMinutes = 15, skipIfRecentMinutes = 60)
        val ten = ms(utc, 2026, 1, 5, 10, 0)
        assertEquals(ten + 60 * minute, ScheduleEvaluator.nextRun(spec, ten, utc))
        val eval = ScheduleEvaluator.evaluate(spec, ten + 30 * minute, ten, utc)
        assertFalse(eval.due)
        assertEquals(Block.SKIP_RECENT, eval.block)
        assertTrue(eval.detail!!.contains("skip-if-recent"))
        assertTrue(ScheduleEvaluator.isDue(spec, ten + 60 * minute, ten, utc))
        // No previous actual run: nothing to skip against.
        assertTrue(ScheduleEvaluator.isDue(spec, ten, null, utc))
    }

    @Test
    fun calendarOnlySpecIsDueWheneverAllowedAndNextRunIsImmediate() {
        val spec = ScheduleSpec(windows = listOf(TimeWindow(10 * 60, 11 * 60)))
        val ten = ms(utc, 2026, 1, 5, 10, 0)
        assertTrue(ScheduleEvaluator.isDue(spec, ten, null, utc))
        assertTrue(ScheduleEvaluator.isDue(spec, ten + 5 * minute, ten, utc))
        assertEquals(ten + 1L, ScheduleEvaluator.nextRun(spec, ten, utc))
        val before = ScheduleEvaluator.evaluate(spec, ten - minute, ten, utc)
        assertEquals(Block.WINDOW, before.block)
    }

    @Test
    fun timezonesAndCronUseLocalWallClock() {
        val newYork = ZoneId.of("America/New_York")
        val kolkata = ZoneId.of("Asia/Kolkata")
        val after = ms(utc, 2026, 1, 5, 0, 0)
        val spec = ScheduleSpec(cron = "0 9 * * *")
        // 09:00 in New York (EST, UTC-5) = 14:00 UTC.
        assertEquals(ms(utc, 2026, 1, 5, 14, 0), ScheduleEvaluator.nextRun(spec, after, newYork))
        // 09:00 in Kolkata (UTC+5:30) = 03:30 UTC.
        assertEquals(ms(utc, 2026, 1, 5, 3, 30), ScheduleEvaluator.nextRun(spec, after, kolkata))
    }

    @Test
    fun dstSpringForwardSkipsNonexistentLocalTimesAndStartsGapWindowsAtTransition() {
        val ny = ZoneId.of("America/New_York")
        // 2026-03-08 02:00 -> 03:00 local.
        val cron = ScheduleSpec(cron = "30 2 * * *")
        val after = ms(ny, 2026, 3, 7, 3, 0)
        val expected = ms(ny, 2026, 3, 9, 2, 30)
        assertEquals(expected, ScheduleEvaluator.nextRun(cron, after, ny))
        // A last run on Mar 7 still does not make Mar 8 03:30 due; the 02:30
        // occurrence did not exist and the next is Mar 9.
        val last = ms(ny, 2026, 3, 7, 2, 30)
        assertFalse(ScheduleEvaluator.isDue(cron, ms(ny, 2026, 3, 8, 3, 30), last, ny))

        // Window 02:30-04:00 starts in the gap: earliest allowed instant is
        // the transition instant (03:00 EDT) = 07:00 UTC.
        val gapWindow = ScheduleSpec(
            intervalMinutes = 15,
            windows = listOf(TimeWindow(2 * 60 + 30, 4 * 60)),
        )
        val base = ms(ny, 2026, 3, 8, 1, 45)
        assertEquals(ms(ny, 2026, 3, 8, 3, 0), ScheduleEvaluator.nextRun(gapWindow, base, ny))

        // Window 02:30-02:45 is entirely swallowed by the gap on Mar 8.
        val swallowed = ScheduleSpec(
            intervalMinutes = 15,
            windows = listOf(TimeWindow(2 * 60 + 30, 2 * 60 + 45)),
        )
        assertEquals(
            ms(ny, 2026, 3, 9, 2, 30),
            ScheduleEvaluator.nextRun(swallowed, base, ny),
        )
    }

    @Test
    fun dstFallBackFiresRepeatedWallTimeOnceAtEarlierOffset() {
        val ny = ZoneId.of("America/New_York")
        // 2026-11-01 02:00 -> 01:00 local; 01:30 occurs twice.
        val spec = ScheduleSpec(cron = "30 1 * * *")
        val after = ms(ny, 2026, 11, 1, 0, 0)
        val earlier = ms(ny, 2026, 11, 1, 1, 30, laterOffset = false)
        val later = ms(ny, 2026, 11, 1, 1, 30, laterOffset = true)
        assertTrue(earlier < later)
        assertEquals(earlier, ScheduleEvaluator.nextRun(spec, after, ny))
        val next = ScheduleEvaluator.nextRun(spec, earlier, ny)!!
        assertEquals(ms(ny, 2026, 11, 2, 1, 30), next)
        assertTrue(next > later)
        // The repeated 01:30 is not a second occurrence.
        assertFalse(ScheduleEvaluator.isDue(spec, later, earlier, ny))
    }

    @Test
    fun domDowOrSemanticsDeterminesNextRun() {
        // 2026-01-01 is Thursday; 2026-01-05 is Monday.
        val spec = ScheduleSpec(cron = "0 0 1 * 1")
        val after = ms(utc, 2026, 1, 2, 0, 0)
        assertEquals(ms(utc, 2026, 1, 5, 0, 0), ScheduleEvaluator.nextRun(spec, after, utc))
        val domOnly = ScheduleSpec(cron = "0 0 1 * *")
        assertEquals(ms(utc, 2026, 2, 1, 0, 0), ScheduleEvaluator.nextRun(domOnly, after, utc))
    }

    @Test
    fun impossibleDatesReturnNullAndLeapDaySearchesBeyondOneYear() {
        val feb30 = ScheduleSpec(cron = "0 0 30 2 *")
        assertTrue(ScheduleEvaluator.validate(feb30).isNotEmpty())
        assertNull(ScheduleEvaluator.nextRun(feb30, ms(utc, 2026, 1, 1, 0, 0), utc))
        val eval = ScheduleEvaluator.evaluate(feb30, ms(utc, 2026, 1, 1, 0, 0), null, utc)
        assertFalse(eval.due)
        assertEquals(Block.INVALID, eval.block)

        val leap = ScheduleSpec(cron = "0 0 29 2 *")
        assertTrue(ScheduleEvaluator.validate(leap).isEmpty())
        assertEquals(
            ms(utc, 2028, 2, 29, 0, 0),
            ScheduleEvaluator.nextRun(leap, ms(utc, 2026, 3, 1, 0, 0), utc),
        )
        assertTrue(ScheduleEvaluator.isDue(leap, ms(utc, 2028, 2, 29, 1, 0), null, utc))
    }

    @Test
    fun describeSummarizesAllSpecComponents() {
        val spec = ScheduleSpec(
            cron = "0 9 * * 1",
            weekdays = setOf(1, 3),
            windows = listOf(TimeWindow(9 * 60, 10 * 60 + 30)),
            skipIfRecentMinutes = 30,
        )
        val text = ScheduleEvaluator.describe(spec)
        assertTrue(text.contains("cron \"0 9 * * 1\""))
        assertTrue(text.contains("Mon, Wed"))
        assertTrue(text.contains("09:00-10:30"))
        assertTrue(text.contains("skip if ran within 30 min"))
        assertEquals("every 15 min", ScheduleEvaluator.describe(ScheduleSpec(intervalMinutes = 15)))
        assertEquals("always", ScheduleEvaluator.describe(ScheduleSpec()))
        assertTrue(ScheduleEvaluator.describe(ScheduleSpec(weekdays = (1..7).toSet())).contains("every day"))
    }

    @Test
    fun cronAndWeekdayContradictionsAreRejectedWhileIntersectionsValidate() {
        val impossible = ScheduleEvaluator.validate(
            ScheduleSpec(weekdays = setOf(1), cron = "0 9 * * 2"),
        )
        assertTrue(impossible.any { it.contains("weekday") })
        // Tuesday-only cron with Monday-only weekdays also impossible via OR
        // expression whose DOM branch can only hit days outside weekdays.
        val domContradiction = ScheduleEvaluator.validate(
            ScheduleSpec(weekdays = setOf(2), cron = "0 9 1 2 *"),
        )
        // Feb 1 can fall on a Tuesday across the 400-year cycle, so this one
        // is actually possible; keep a genuinely impossible Feb-30 case.
        assertTrue(domContradiction.isEmpty())
        val feb30Monday = ScheduleEvaluator.validate(
            ScheduleSpec(weekdays = setOf(2), cron = "0 9 30 2 1"),
        )
        // 30 Feb never exists; OR Monday only matches Mondays, not Tuesdays.
        assertTrue(feb30Monday.any { it.contains("weekday") })
        assertTrue(
            ScheduleEvaluator.validate(
                ScheduleSpec(weekdays = setOf(1), cron = "0 9 * * 1"),
            ).isEmpty(),
        )
        assertTrue(ScheduleEvaluator.validatePriority(11).any { it.contains("priority") })
        assertEquals(10, ScheduleEvaluator.effectivePriority(999))
        assertEquals(-10, ScheduleEvaluator.effectivePriority(-999))
        assertEquals(3, ScheduleEvaluator.effectivePriority(3))
    }

    @Test
    fun leapDayPlusWeekdaySearchesFullGregorianCycleAndIsFastEnough() {
        // 2026 -> 2044 is 18 years: beyond the old 8-year bound.
        val feb29Monday = ScheduleSpec(cron = "0 0 29 2 *", weekdays = setOf(1))
        assertTrue(ScheduleEvaluator.validate(feb29Monday).isEmpty())
        val from = ms(utc, 2026, 3, 1, 0, 0)
        val started = System.nanoTime()
        val next = ScheduleEvaluator.nextRun(feb29Monday, from, utc)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(ms(utc, 2044, 2, 29, 0, 0), next)
        // Generous sanity bound (not wall-clock tight): day-level skipping keeps
        // this well under a second on normal CI hardware.
        assertTrue("nextRun took ${elapsedMs}ms", elapsedMs < 5_000)

        // Century non-leap gap: 2100 is not a leap year -> next is 2104.
        val leap = ScheduleSpec(cron = "0 0 29 2 *")
        assertEquals(
            ms(utc, 2104, 2, 29, 0, 0),
            ScheduleEvaluator.nextRun(leap, ms(utc, 2097, 1, 1, 0, 0), utc),
        )
        // Next Feb-29 Monday after 2044 is 2072 (28-year gap within the cycle).
        assertEquals(
            ms(utc, 2072, 2, 29, 0, 0),
            ScheduleEvaluator.nextRun(feb29Monday, ms(utc, 2044, 3, 1, 0, 0), utc),
        )
    }

    @Test
    fun futureLastRunIsIgnoredForDueChecksAndPreview() {
        val t = ms(utc, 2026, 1, 5, 10, 0)
        val future = t + 30 * 24 * 60 * minute
        val interval = ScheduleSpec(intervalMinutes = 60)
        assertTrue(ScheduleEvaluator.isDue(interval, t, future, utc))
        assertEquals(
            ScheduleEvaluator.nextRun(interval, t, utc),
            ScheduleEvaluator.nextRun(interval, t, utc, lastActualRunMs = future),
        )
        // Future log cannot skip via skipIfRecent either.
        val skip = ScheduleSpec(intervalMinutes = 15, skipIfRecentMinutes = 60)
        assertTrue(ScheduleEvaluator.isDue(skip, t, future, utc))
        // Cron catch-up still works when the future timestamp is discarded.
        val daily = ScheduleSpec(cron = "0 12 * * *")
        assertTrue(
            ScheduleEvaluator.isDue(daily, ms(utc, 2026, 1, 5, 13, 0), future, utc),
        )
    }

    @Test
    fun nextRunPreviewAcceptsLastActualRunAndClampsFuture() {
        val last = ms(utc, 2026, 1, 5, 10, 0)
        val interval = ScheduleSpec(intervalMinutes = 60)
        // From 10:30 with last at 10:00 -> next due 11:00.
        assertEquals(
            ms(utc, 2026, 1, 5, 11, 0),
            ScheduleEvaluator.nextRun(interval, ms(utc, 2026, 1, 5, 10, 30), utc, lastActualRunMs = last),
        )
        // Already due at 11:30 -> earliest allowed instant is now (11:30).
        assertEquals(
            ms(utc, 2026, 1, 5, 11, 30),
            ScheduleEvaluator.nextRun(interval, ms(utc, 2026, 1, 5, 11, 30), utc, lastActualRunMs = last),
        )
        // Cron preview from last occurrence.
        val daily = ScheduleSpec(cron = "0 12 * * *")
        val yesterdayNoon = ms(utc, 2026, 1, 4, 12, 0)
        assertEquals(
            ms(utc, 2026, 1, 5, 12, 0),
            ScheduleEvaluator.nextRun(daily, ms(utc, 2026, 1, 5, 11, 0), utc, lastActualRunMs = yesterdayNoon),
        )
        assertEquals(
            ms(utc, 2026, 1, 5, 13, 0),
            ScheduleEvaluator.nextRun(daily, ms(utc, 2026, 1, 5, 13, 0), utc, lastActualRunMs = yesterdayNoon),
        )
        // Outside a window an overdue schedule points at the next allowed window.
        val windowed = ScheduleSpec(
            intervalMinutes = 60,
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val lastNine = ms(utc, 2026, 1, 5, 9, 0)
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 0),
            ScheduleEvaluator.nextRun(windowed, ms(utc, 2026, 1, 5, 12, 0), utc, lastActualRunMs = lastNine),
        )
    }

    @Test
    fun describeHandlesInvalidWeekdaysWindowsAndRangesWithoutCrashing() {
        val weird = ScheduleSpec(
            intervalMinutes = 0,
            weekdays = setOf(0, 8, 1),
            windows = listOf(TimeWindow(-5, 2000)),
            skipIfRecentMinutes = 5,
        )
        val text = ScheduleEvaluator.describe(weird)
        assertTrue(text.contains("invalid(0)"))
        assertTrue(text.contains("invalid(8)"))
        assertTrue(text.contains("Mon"))
        assertTrue(text.contains("invalid(window -5-2000)"))
        // Out-of-range windows alone do not throw either.
        assertTrue(ScheduleEvaluator.describe(ScheduleSpec(windows = listOf(TimeWindow(0, 5000)))).contains("invalid(window"))
    }

    @Test
    fun nextRunWithCronAndCalendarPrefersNextCronOccurrenceAfterMissedWindow() {
        // Missed 09:30 occurrence, now 10:30 outside the 09:00-10:00 window.
        val spec = ScheduleSpec(
            cron = "30 9 * * *",
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = ms(utc, 2026, 1, 4, 9, 30)
        val after = ms(utc, 2026, 1, 5, 10, 30)
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, after, utc, lastActualRunMs = last),
        )
        // Without a last-run anchor the existing strictly-after behavior holds.
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, after, utc),
        )
        // Inside the allowed window after the missed cron minute from the
        // previous day, catch-up is due now (preview returns the current instant).
        val previousDayLast = ms(utc, 2026, 1, 4, 9, 30)
        val inside = ms(utc, 2026, 1, 5, 9, 45)
        assertEquals(
            inside,
            ScheduleEvaluator.nextRun(spec, inside, utc, lastActualRunMs = previousDayLast),
        )
        // After an actual run at 09:30 today, the next occurrence is tomorrow.
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, inside, utc, lastActualRunMs = ms(utc, 2026, 1, 5, 9, 30)),
        )

        // Weekday + window: Friday missed run previews Monday 09:30, not Monday 09:00.
        val weekday = ScheduleSpec(
            cron = "30 9 * * 1-5",
            weekdays = setOf(1, 2, 3, 4, 5),
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val thursdayLast = ms(utc, 2026, 1, 8, 9, 30)
        val fridayAfter = ms(utc, 2026, 1, 9, 10, 30)
        assertEquals(
            ms(utc, 2026, 1, 12, 9, 30),
            ScheduleEvaluator.nextRun(weekday, fridayAfter, utc, lastActualRunMs = thursdayLast),
        )

        // Cron + window + interval: cadence threshold is respected and preview
        // still lands on an actual cron occurrence inside the window.
        val withInterval = ScheduleSpec(
            cron = "*/15 * * * *",
            intervalMinutes = 60,
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val nine = ms(utc, 2026, 1, 5, 9, 0)
        // 10:00 is the exclusive window end, so the next eligible cron is tomorrow 09:00.
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 0),
            ScheduleEvaluator.nextRun(withInterval, ms(utc, 2026, 1, 5, 9, 30), utc, lastActualRunMs = nine),
        )
        // After 60+ min inside the window, catch-up is due now.
        val tenThirtyOutside = ms(utc, 2026, 1, 5, 10, 30)
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 0),
            ScheduleEvaluator.nextRun(withInterval, tenThirtyOutside, utc, lastActualRunMs = nine),
        )
        val lastAt840 = ms(utc, 2026, 1, 5, 8, 40)
        // Missed 09:45 occurrence while now outside the window -> tomorrow 09:00.
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 0),
            ScheduleEvaluator.nextRun(withInterval, ms(utc, 2026, 1, 5, 10, 30), utc, lastActualRunMs = lastAt840),
        )
        val dueInside = ms(utc, 2026, 1, 5, 9, 50)
        assertEquals(
            dueInside,
            ScheduleEvaluator.nextRun(withInterval, dueInside, utc, lastActualRunMs = lastAt840),
        )
    }

    @Test
    fun nextRunCronAndCalendarRespectsTimezoneAndDstGaps() {
        val kolkata = ZoneId.of("Asia/Kolkata")
        val spec = ScheduleSpec(
            cron = "30 9 * * *",
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = ms(kolkata, 2026, 1, 5, 9, 30)
        val after = ms(kolkata, 2026, 1, 5, 10, 30)
        assertEquals(
            ms(kolkata, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, after, kolkata, lastActualRunMs = last),
        )

        // Spring-forward gap swallows 02:30 on 2026-03-08 in New York, so a
        // missed Mar 7 occurrence previews Mar 9 02:30, still inside the window.
        val ny = ZoneId.of("America/New_York")
        val dst = ScheduleSpec(
            cron = "30 2 * * *",
            windows = listOf(TimeWindow(2 * 60, 3 * 60)),
        )
        val mar6Last = ms(ny, 2026, 3, 6, 2, 30)
        val mar7After = ms(ny, 2026, 3, 7, 3, 10)
        assertEquals(
            ms(ny, 2026, 3, 9, 2, 30),
            ScheduleEvaluator.nextRun(dst, mar7After, ny, lastActualRunMs = mar6Last),
        )

        // Fall-back repeated wall time still fires once at the earlier offset.
        val fallback = ScheduleSpec(
            cron = "30 1 * * *",
            windows = listOf(TimeWindow(1 * 60, 2 * 60)),
        )
        val oct31Last = ms(ny, 2026, 10, 31, 1, 30)
        val beforeEarlier = ms(ny, 2026, 11, 1, 1, 0, laterOffset = false)
        val earlier130 = ms(ny, 2026, 11, 1, 1, 30, laterOffset = false)
        assertEquals(
            earlier130,
            ScheduleEvaluator.nextRun(fallback, beforeEarlier, ny, lastActualRunMs = oct31Last),
        )
    }

    @Test
    fun dstFallBackIntervalIsAbsoluteAndWindowFiresDeterministically() {
        val ny = ZoneId.of("America/New_York")
        // 2026-11-01 02:00 -> 01:00 local; 01:00 occurs twice.
        val earlierOne = ms(ny, 2026, 11, 1, 1, 0, laterOffset = false)
        val laterOne = ms(ny, 2026, 11, 1, 1, 0, laterOffset = true)
        val interval = ScheduleSpec(intervalMinutes = 60)
        assertEquals(60 * minute, laterOne - earlierOne)
        // Elapsed time is absolute: 60 min after the earlier 01:00 is the
        // repeated later 01:00, not a duplicate wall clock day jump.
        assertEquals(laterOne, ScheduleEvaluator.nextRun(interval, earlierOne, ny))
        assertTrue(ScheduleEvaluator.isDue(interval, laterOne, earlierOne, ny))

        val windowed = ScheduleSpec(
            intervalMinutes = 15,
            windows = listOf(TimeWindow(1 * 60 + 30, 1 * 60 + 50)),
        )
        val beforeWindow = ms(ny, 2026, 11, 1, 1, 0, laterOffset = false)
        val earlier0130 = ms(ny, 2026, 11, 1, 1, 30, laterOffset = false)
        assertEquals(earlier0130, ScheduleEvaluator.nextRun(windowed, beforeWindow, ny))
        // 15 absolute minutes later is earlier-offset 01:45 (still in window).
        val earlier0145 = ms(ny, 2026, 11, 1, 1, 45, laterOffset = false)
        assertEquals(earlier0145, ScheduleEvaluator.nextRun(windowed, earlier0130, ny))
        // Ambiguous fall-back window occurrences fire once at the earlier
        // offset: 15 min after earlier-offset 01:45 points at the next day's
        // window (not a second run in the repeated later-offset window).
        val later0145 = ms(ny, 2026, 11, 1, 1, 45, laterOffset = true)
        assertEquals(
            ms(ny, 2026, 11, 2, 1, 30),
            ScheduleEvaluator.nextRun(windowed, earlier0145, ny),
        )
        assertFalse(ScheduleEvaluator.isDue(windowed, later0145, earlier0145, ny))
        assertFalse(ScheduleEvaluator.isDue(windowed, later0145, later0145, ny))
    }

    @Test
    fun cronWindowPreviewAndEvaluateAlignAtCronOccurrenceNotWindowOpening() {
        val spec = ScheduleSpec(
            cron = "30 9 * * *",
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = ms(utc, 2026, 1, 3, 9, 30)

        // Before the window, preview points at the actual cron occurrence
        // inside the window (09:30), while evaluate is window-blocked.
        val preWindow = ms(utc, 2026, 1, 5, 8, 30)
        assertEquals(
            ms(utc, 2026, 1, 5, 9, 30),
            ScheduleEvaluator.nextRun(spec, preWindow, utc, lastActualRunMs = last),
        )
        assertEquals(
            Block.WINDOW,
            ScheduleEvaluator.evaluate(spec, preWindow, last, utc).block,
        )

        // Window opening 09:00 is NOT due for a stale missed occurrence from
        // an earlier day: preview and evaluate both wait for today's 09:30.
        val windowOpen = ms(utc, 2026, 1, 5, 9, 0)
        assertEquals(
            ms(utc, 2026, 1, 5, 9, 30),
            ScheduleEvaluator.nextRun(spec, windowOpen, utc, lastActualRunMs = last),
        )
        assertFalse(ScheduleEvaluator.isDue(spec, windowOpen, last, utc))
        assertEquals(
            Block.CRON_NOT_DUE,
            ScheduleEvaluator.evaluate(spec, windowOpen, last, utc).block,
        )

        // At the cron occurrence itself, preview is due now and evaluate is due.
        val occurrence = ms(utc, 2026, 1, 5, 9, 30)
        assertEquals(
            occurrence,
            ScheduleEvaluator.nextRun(spec, occurrence, utc, lastActualRunMs = last),
        )
        assertTrue(ScheduleEvaluator.isDue(spec, occurrence, last, utc))

        // Missed today's 09:30 while the window is still open: both catch up
        // once at the tick (09:45), then advance to tomorrow 09:30 without a
        // duplicate within the same minute/window.
        val missedTick = ms(utc, 2026, 1, 5, 9, 45)
        assertEquals(
            missedTick,
            ScheduleEvaluator.nextRun(spec, missedTick, utc, lastActualRunMs = last),
        )
        assertTrue(ScheduleEvaluator.isDue(spec, missedTick, last, utc))
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, missedTick, utc, lastActualRunMs = missedTick),
        )
        assertFalse(ScheduleEvaluator.isDue(spec, missedTick, missedTick, utc))

        // Outside the window after the missed occurrence, preview points at
        // the next cron occurrence (tomorrow 09:30), not tomorrow's window
        // opening, and evaluate is window-blocked.
        val outside = ms(utc, 2026, 1, 5, 10, 30)
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, outside, utc, lastActualRunMs = last),
        )
        assertEquals(
            Block.WINDOW,
            ScheduleEvaluator.evaluate(spec, outside, last, utc).block,
        )

        // Next day's window opening still waits for its own cron occurrence.
        val nextOpen = ms(utc, 2026, 1, 6, 9, 0)
        assertEquals(
            ms(utc, 2026, 1, 6, 9, 30),
            ScheduleEvaluator.nextRun(spec, nextOpen, utc, lastActualRunMs = last),
        )
        assertFalse(ScheduleEvaluator.isDue(spec, nextOpen, last, utc))
    }

    @Test
    fun cronWithoutWindowDoesNotRunBeforeTodaysCronOccurrenceOnCatchUp() {
        val daily = ScheduleSpec(cron = "0 12 * * *")
        val last = ms(utc, 2026, 1, 3, 12, 0)
        val morning = ms(utc, 2026, 1, 5, 9, 0)
        assertFalse(ScheduleEvaluator.isDue(daily, morning, last, utc))
        assertEquals(
            ms(utc, 2026, 1, 5, 12, 0),
            ScheduleEvaluator.nextRun(daily, morning, utc, lastActualRunMs = last),
        )
        // After today's noon occurrence passed, both agree it is due now and
        // catch up once at the tick.
        val afterNoon = ms(utc, 2026, 1, 5, 12, 30)
        assertTrue(ScheduleEvaluator.isDue(daily, afterNoon, last, utc))
        assertEquals(
            afterNoon,
            ScheduleEvaluator.nextRun(daily, afterNoon, utc, lastActualRunMs = last),
        )
        assertEquals(
            ms(utc, 2026, 1, 6, 12, 0),
            ScheduleEvaluator.nextRun(daily, afterNoon, utc, lastActualRunMs = afterNoon),
        )
    }

    @Test
    fun intervalWindowPreviewAndEvaluateAlignAtWindowOpening() {
        val spec = ScheduleSpec(
            intervalMinutes = 60,
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = ms(utc, 2026, 1, 4, 9, 0)
        val beforeWindow = ms(utc, 2026, 1, 5, 8, 30)
        val opening = ms(utc, 2026, 1, 5, 9, 0)
        assertEquals(
            opening,
            ScheduleEvaluator.nextRun(spec, beforeWindow, utc, lastActualRunMs = last),
        )
        assertEquals(
            Block.WINDOW,
            ScheduleEvaluator.evaluate(spec, beforeWindow, last, utc).block,
        )
        assertTrue(ScheduleEvaluator.isDue(spec, opening, last, utc))
        assertEquals(
            opening,
            ScheduleEvaluator.nextRun(spec, opening, utc, lastActualRunMs = last),
        )
        assertFalse(ScheduleEvaluator.isDue(spec, opening, opening, utc))
    }
}
