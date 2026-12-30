package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.ThemeMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.ui.ConditionDraftSaver
import com.webdavsync.ui.ConditionFormUi
import com.webdavsync.ui.ConditionFormUi.ConditionDraft
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.ScheduleDraftSaver
import com.webdavsync.ui.ScheduleFormUi
import com.webdavsync.ui.ScheduleFormUi.ScheduleDraft
import com.webdavsync.ui.ScheduleFormUi.TimeWindowDraft
import com.webdavsync.worker.SyncScheduler
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

class ScheduleFormUiTest {

    private val utc = ZoneOffset.UTC
    private val kolkata = ZoneId.of("Asia/Kolkata")
    private val newYork = ZoneId.of("America/New_York")
    private val locale = Locale.US

    private fun ms(
        zone: ZoneId,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun rule(
        id: String = "r1",
        perFolder: Boolean = false,
        scheduleHours: Int = 0,
        scheduleSpec: ScheduleSpec? = null,
        priority: Int = 0,
    ) = FolderRule(
        id = id,
        profileId = "p1",
        name = "Rule",
        localTreeUri = "content://tree/x",
        localLabel = "X",
        remotePath = "sync",
        mode = SyncMode.TWO_WAY,
        perFolderConditions = perFolder,
        scheduleHours = scheduleHours,
        scheduleSpec = scheduleSpec,
        priority = priority,
    )

    @Test
    fun timeParsingAndFormattingAreLocaleIndependentAndBounded() {
        assertEquals(0, ScheduleFormUi.parseTime("00:00").minute)
        assertEquals(540, ScheduleFormUi.parseTime("09:00").minute)
        assertEquals(545, ScheduleFormUi.parseTime("9:05").minute)
        assertEquals(1440, ScheduleFormUi.parseTime("24:00", isEnd = true).minute)
        assertEquals(540, ScheduleFormUi.parseTime("09:00", isEnd = true).minute)
        assertNull(ScheduleFormUi.parseTime("24:00", isEnd = false).minute)
        assertNotNull(ScheduleFormUi.parseTime("24:00", isEnd = false).error)
        assertNotNull(ScheduleFormUi.parseTime("24:01", isEnd = true).error)
        assertNotNull(ScheduleFormUi.parseTime("25:00").error)
        assertNotNull(ScheduleFormUi.parseTime("09:60").error)
        assertNotNull(ScheduleFormUi.parseTime("9").error)
        assertNotNull(ScheduleFormUi.parseTime("").error)
        assertEquals("00:00", ScheduleFormUi.formatTime(0))
        assertEquals("09:30", ScheduleFormUi.formatTime(570))
        assertEquals("17:00", ScheduleFormUi.formatTime(17 * 60))
        assertEquals("24:00", ScheduleFormUi.formatTime(1440))
    }

    @Test
    fun validSpecRoundTripsThroughDraftAndBuild() {
        val spec = ScheduleSpec(
            intervalMinutes = 90,
            weekdays = setOf(1, 3, 5),
            windows = listOf(TimeWindow(9 * 60, 12 * 60), TimeWindow(14 * 60, 17 * 60)),
            cron = null,
            skipIfRecentMinutes = 30,
        )
        val draft = ScheduleFormUi.fromSpec(spec, priority = 5)
        assertTrue(draft.enabled)
        assertEquals("90", draft.intervalText)
        assertEquals(setOf(1, 3, 5), draft.weekdays)
        assertEquals(
            listOf(TimeWindowDraft("09:00", "12:00"), TimeWindowDraft("14:00", "17:00")),
            draft.windows,
        )
        assertEquals("", draft.cronText)
        assertEquals("30", draft.skipRecentText)
        assertEquals("5", draft.priorityText)
        assertEquals(4, draft.configuredSpecCount())

        val build = draft.build()
        assertTrue(build.errors.toString(), build.errors.isEmpty())
        assertEquals(spec, build.spec)
        assertEquals(5, build.priority)

        // Disabled draft means null spec regardless of leftover text, priority kept.
        val disabled = ScheduleDraft(enabled = false, intervalText = "bad", priorityText = "7").build()
        assertNull(disabled.spec)
        assertEquals(7, disabled.priority)
        assertTrue(disabled.errors.isEmpty())

        // Null spec form round-trips to disabled draft.
        assertFalse(ScheduleFormUi.fromSpec(null).enabled)
        assertEquals("0", ScheduleFormUi.fromSpec(null).priorityText)
    }

    @Test
    fun buildTrimsCronForValidationAndStorageButKeepsDraftText() {
        val draft = ScheduleDraft(enabled = true, cronText = "  0 9 * * 1-5  ")
        val build = draft.build()
        assertTrue(build.errors.toString(), build.errors.isEmpty())
        assertEquals("0 9 * * 1-5", build.spec?.cron)
        // Raw draft text is untouched for the input field.
        assertEquals("  0 9 * * 1-5  ", draft.cronText)
        val draftRound = ScheduleFormUi.fromSpec(build.spec, 0)
        assertEquals("0 9 * * 1-5", draftRound.cronText)
    }

    @Test
    fun intervalSkipAndPriorityParsingValidation() {
        fun errors(interval: String = "", skip: String = "", priority: String = "0"): List<String> =
            ScheduleDraft(
                enabled = true,
                intervalText = interval,
                skipRecentText = skip,
                priorityText = priority,
            ).build().errors

        assertTrue(errors(interval = "").isEmpty())
        assertTrue(errors(interval = "15").isEmpty())
        assertTrue(errors(interval = "10080").isEmpty())
        assertTrue(errors(interval = "14").any { it.contains("Interval minutes") && it.contains("between") })
        assertTrue(errors(interval = "10081").any { it.contains("Interval minutes") })
        assertTrue(errors(interval = "abc").any { it.contains("whole number") })
        assertTrue(errors(interval = "-5").any { it.contains("Interval minutes") })

        assertTrue(errors(skip = "").isEmpty())
        assertTrue(errors(skip = "1").isEmpty())
        assertTrue(errors(skip = "10080").isEmpty())
        assertTrue(errors(skip = "0").any { it.contains("Skip if recent") })
        assertTrue(errors(skip = "10081").any { it.contains("Skip if recent") })
        assertTrue(errors(skip = "abc").any { it.contains("whole number") })

        assertTrue(errors(priority = "-10").isEmpty())
        assertTrue(errors(priority = "10").isEmpty())
        assertTrue(errors(priority = "").any { it.contains("Priority") })
        assertTrue(errors(priority = "abc").any { it.contains("Priority") })
        assertTrue(errors(priority = "-11").any { it.contains("Priority") })
        assertTrue(errors(priority = "11").any { it.contains("Priority") })

        // Priority error does not hide a valid parsed spec, but blocks saving.
        val build = ScheduleDraft(enabled = true, intervalText = "30", priorityText = "11").build()
        assertEquals(ScheduleSpec(intervalMinutes = 30), build.spec)
        assertNotNull(build.priorityError)
        assertFalse(build.errors.isEmpty())
    }

    @Test
    fun windowValidationCoversHalfOpenBoundsFormatsAndMultipleWindows() {
        fun build(vararg windows: TimeWindowDraft) =
            ScheduleDraft(enabled = true, windows = windows.toList()).build()

        // Empty enabled draft has no errors and yields an empty spec.
        val empty = ScheduleDraft(enabled = true).build()
        assertTrue(empty.errors.toString(), empty.errors.isEmpty())
        assertEquals(ScheduleSpec(), empty.spec)

        val equal = build(TimeWindowDraft("09:00", "09:00"))
        assertEquals(1, equal.windowErrors.size)
        assertTrue(equal.windowErrors[0]!!.contains("start time must be before end time"))
        assertNull(equal.spec)
        assertTrue(build(TimeWindowDraft("10:00", "09:00")).windowErrors[0]!!.contains("before end time"))
        assertTrue(build(TimeWindowDraft("24:00", "24:30")).windowErrors[0]!!.contains("Hours must be 00–23"))
        assertTrue(build(TimeWindowDraft("09:00", "25:00")).windowErrors[0]!!.contains("Hours"))
        assertTrue(build(TimeWindowDraft("9:0", "17:00")).windowErrors[0]!!.contains("HH:mm"))
        assertTrue(build(TimeWindowDraft("", "")).windowErrors[0]!!.contains("HH:mm"))

        val valid = build(
            TimeWindowDraft("14:00", "17:00"),
            TimeWindowDraft("09:00", "12:00"),
            TimeWindowDraft("20:00", "24:00"),
        )
        assertTrue(valid.errors.toString(), valid.errors.isEmpty())
        assertEquals(
            listOf(TimeWindow(14 * 60, 17 * 60), TimeWindow(9 * 60, 12 * 60), TimeWindow(20 * 60, 1440)),
            valid.spec?.windows,
        )
        // Display summary sorts windows without mutating stored order.
        assertEquals(
            "09:00–12:00, 14:00–17:00, 20:00–24:00",
            ScheduleFormUi.formatWindows(valid.spec!!.windows),
        )

        // One bad window alongside a good one blocks the whole build.
        val mixed = build(TimeWindowDraft("09:00", "12:00"), TimeWindowDraft("17:00", "16:00"))
        assertNull(mixed.spec)
        assertNull(mixed.windowErrors[0])
        assertNotNull(mixed.windowErrors[1])
    }

    @Test
    fun weekdaysValidateIsoRangeAndCronIntersections() {
        val invalidDays = ScheduleDraft(enabled = true, weekdays = setOf(0, 8)).build()
        assertNull(invalidDays.spec)
        assertTrue(invalidDays.errors.any { it.contains("invalid day 0, 8") })
        val validDays = ScheduleDraft(enabled = true, weekdays = setOf(7, 1, 3)).build()
        assertTrue(validDays.errors.toString(), validDays.errors.isEmpty())
        assertEquals("Mon, Wed, Sun", ScheduleFormUi.formatWeekdaySet(validDays.spec!!.weekdays))
        assertEquals("Every day", ScheduleFormUi.formatWeekdaySet((1..7).toSet()))
        assertEquals("Every day", ScheduleFormUi.formatWeekdaySet(emptySet()))
        assertEquals("Mon–Fri", ScheduleFormUi.formatWeekdaySet((1..5).toSet()))
        assertEquals("Mon–Fri, Sun", ScheduleFormUi.formatWeekdaySet(setOf(1, 2, 3, 4, 5, 7)))

        val badCron = ScheduleDraft(enabled = true, cronText = "not a cron").build()
        assertNull(badCron.spec)
        assertTrue(badCron.cronError!!.contains("Cron:"))
        assertTrue(badCron.errors.any { it.contains("Cron:") })

        val noWindowOverlap = ScheduleDraft(
            enabled = true,
            cronText = "0 9 * * *",
            windows = listOf(TimeWindowDraft("10:00", "11:00")),
        ).build()
        assertNull(noWindowOverlap.spec)
        assertTrue(noWindowOverlap.cronError!!.contains("never falls inside"))

        val noWeekdayOverlap = ScheduleDraft(
            enabled = true,
            cronText = "0 9 * * 1", // Mondays
            weekdays = setOf(2), // Tuesdays only
        ).build()
        assertNull(noWeekdayOverlap.spec)
        assertTrue(noWeekdayOverlap.cronError!!.contains("never intersects"))

        val validCombo = ScheduleDraft(
            enabled = true,
            cronText = "0 9 * * 1-5",
            weekdays = setOf(1, 2, 3, 4, 5),
            windows = listOf(TimeWindowDraft("09:00", "10:00")),
            skipRecentText = "60",
            priorityText = "-3",
        ).build()
        assertTrue(validCombo.errors.toString(), validCombo.errors.isEmpty())
        assertEquals("0 9 * * 1-5", validCombo.spec?.cron)
        assertEquals(ScheduleSpec(
            weekdays = setOf(1, 2, 3, 4, 5),
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
            cron = "0 9 * * 1-5",
            skipIfRecentMinutes = 60,
        ), validCombo.spec)
    }

    @Test
    fun cronDescriptionsAreHumanReadableAndSafeOnInvalidInput() {
        assertNull(ScheduleFormUi.cronDescription(""))
        assertNull(ScheduleFormUi.cronDescription("   "))
        assertNull(ScheduleFormUi.cronDescription("bad"))
        val weekday = ScheduleFormUi.cronDescription("0 9 * * 1-5")!!
        assertTrue(weekday.contains("At 09:00"))
        assertTrue(weekday.contains("Mon–Fri"))
        val everyMinute = ScheduleFormUi.cronDescription("* * * * *")!!
        assertTrue(everyMinute.contains("Every minute"))
        val hourly = ScheduleFormUi.cronDescription("15 * * * *")!!
        assertTrue(hourly.contains("Every hour at :15"))
        val multi = ScheduleFormUi.cronDescription("0,30 9,17 * * *")!!
        assertTrue(multi.contains("At 09:00"))
        assertTrue(multi.contains("17:30"))
        val dom = ScheduleFormUi.cronDescription("0 0 1,15 * *")!!
        assertTrue(dom.contains("day 1, 15"))
        val months = ScheduleFormUi.cronDescription("0 0 1 1,6 *")!!
        assertTrue(months.contains("month"))
    }

    @Test
    fun previewRunsAreDeterministicWithInjectedClockZoneAndLastRun() {
        val now = ms(utc, 2026, 1, 5, 10, 7)
        val interval = ScheduleSpec(intervalMinutes = 15)
        // Last actual run at 10:00 -> next due 10:15, then 10:30, 10:45.
        val runs = ScheduleFormUi.previewRuns(interval, now, utc, lastActualRunMs = now - 7 * 60_000L, count = 3)
        assertEquals(
            listOf(
                ms(utc, 2026, 1, 5, 10, 15),
                ms(utc, 2026, 1, 5, 10, 30),
                ms(utc, 2026, 1, 5, 10, 45),
            ),
            runs,
        )
        assertEquals(
            listOf(
                "Mon 5 Jan 2026, 10:15",
                "Mon 5 Jan 2026, 10:30",
                "Mon 5 Jan 2026, 10:45",
            ),
            ScheduleFormUi.previewRunLabels(
                interval, now, utc, lastActualRunMs = now - 7 * 60_000L, count = 3, locale = locale,
            ),
        )
        // Explicit Kolkata zone shifts wall-clock labels and is independent of device zone.
        val kolkataRuns = ScheduleFormUi.previewRuns(
            ScheduleSpec(cron = "0 9 * * *"),
            ms(kolkata, 2026, 1, 5, 10, 0),
            kolkata,
            count = 2,
        )
        assertEquals(
            listOf(ms(kolkata, 2026, 1, 6, 9, 0), ms(kolkata, 2026, 1, 7, 9, 0)),
            kolkataRuns,
        )

        // DST spring-forward gap: 02:30 does not exist on 2026-03-08 in New York.
        val beforeGap = ms(newYork, 2026, 3, 7, 12, 0)
        val dstRuns = ScheduleFormUi.previewRuns(
            ScheduleSpec(cron = "30 2 * * *"), beforeGap, newYork, count = 1,
        )
        assertEquals(listOf(ms(newYork, 2026, 3, 9, 2, 30)), dstRuns)

        // Invalid spec yields no preview labels and never throws.
        assertTrue(ScheduleFormUi.previewRuns(ScheduleSpec(cron = "bad"), now, utc).isEmpty())
        assertTrue(ScheduleFormUi.previewRunLabels(ScheduleSpec(cron = "bad"), now, utc).isEmpty())
        assertTrue(ScheduleFormUi.previewRuns(interval, now, utc, count = 0).isEmpty())
    }

    @Test
    fun previewCalendarOnlyEmptyAndCronPlusWindowAreDistinctAndMeaningful() {
        // Empty/calendar-only specs return a single next allowed instant instead
        // of duplicate millisecond-spaced labels at the same wall-clock minute.
        val now = ms(utc, 2026, 1, 5, 10, 7)
        val emptyLabels = ScheduleFormUi.previewRunLabels(ScheduleSpec(), now, utc, count = 3, locale = locale)
        assertEquals(1, emptyLabels.size)
        assertEquals("Mon 5 Jan 2026, 10:07", emptyLabels.single())
        assertEquals(
            listOf(now + 1L),
            ScheduleFormUi.previewRuns(ScheduleSpec(), now, utc, count = 3),
        )

        // Calendar-only windowed spec before the window previews its opening once.
        val windowSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60)))
        val beforeWindow = ms(utc, 2026, 1, 5, 8, 0)
        assertEquals(
            listOf(ms(utc, 2026, 1, 5, 9, 0)),
            ScheduleFormUi.previewRuns(windowSpec, beforeWindow, utc, count = 3),
        )
        // Past today's window previews the next day's window start once.
        val afterWindow = ms(utc, 2026, 1, 5, 12, 0)
        assertEquals(
            listOf(ms(utc, 2026, 1, 6, 9, 0)),
            ScheduleFormUi.previewRuns(windowSpec, afterWindow, utc, count = 3),
        )
        // Thursday with Monday-only weekdays -> next Monday 00:00 once.
        val weekdayOnly = ScheduleSpec(weekdays = setOf(1))
        assertEquals(
            listOf(ms(utc, 2026, 1, 12, 0, 0)),
            ScheduleFormUi.previewRuns(weekdayOnly, ms(utc, 2026, 1, 8, 10, 0), utc, count = 3),
        )

        // Cron + window after a missed occurrence previews the next cron
        // occurrence inside the window (09:30), not the window start (09:00).
        val cronWindow = ScheduleSpec(
            cron = "30 9 * * *",
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = ms(utc, 2026, 1, 4, 9, 30)
        val afterMiss = ms(utc, 2026, 1, 5, 10, 30)
        assertEquals(
            listOf(
                ms(utc, 2026, 1, 6, 9, 30),
                ms(utc, 2026, 1, 7, 9, 30),
                ms(utc, 2026, 1, 8, 9, 30),
            ),
            ScheduleFormUi.previewRuns(cronWindow, afterMiss, utc, lastActualRunMs = last, count = 3),
        )
        // When the missed occurrence is still inside the window, the first
        // preview is due-now followed by strictly increasing occurrences.
        val insideDue = ms(utc, 2026, 1, 5, 9, 45)
        assertEquals(
            listOf(
                insideDue,
                ms(utc, 2026, 1, 6, 9, 30),
                ms(utc, 2026, 1, 7, 9, 30),
            ),
            ScheduleFormUi.previewRuns(cronWindow, insideDue, utc, lastActualRunMs = last, count = 3),
        )
        // Interval + cron previews strictly increasing cron occurrences at the interval cadence.
        val cronInterval = ScheduleSpec(cron = "*/15 * * * *", intervalMinutes = 60)
        val ten = ms(utc, 2026, 1, 5, 10, 0)
        assertEquals(
            listOf(
                ms(utc, 2026, 1, 5, 11, 0),
                ms(utc, 2026, 1, 5, 12, 0),
                ms(utc, 2026, 1, 5, 13, 0),
            ),
            ScheduleFormUi.previewRuns(cronInterval, ten + 7 * 60_000L, utc, lastActualRunMs = ten, count = 3),
        )
    }

    @Test
    fun corruptPersistedSpecsFlowThroughFromSpecSummaryAndPreviewSafely() {
        val corrupt = ScheduleSpec(
            intervalMinutes = 5,
            weekdays = setOf(0, 8, 1),
            windows = listOf(TimeWindow(-5, 2000)),
            cron = "not a cron",
            skipIfRecentMinutes = 0,
        )
        val draft = ScheduleFormUi.fromSpec(corrupt, priority = 99)
        assertTrue(draft.enabled)
        assertEquals("5", draft.intervalText)
        assertEquals(setOf(0, 8, 1), draft.weekdays)
        assertEquals(listOf(TimeWindowDraft("00:-5", "33:20")), draft.windows)
        assertEquals("not a cron", draft.cronText)
        assertEquals("0", draft.skipRecentText)
        assertEquals("99", draft.priorityText)
        val build = draft.build()
        assertNull(build.spec)
        assertTrue(build.errors.isNotEmpty())
        assertTrue(build.cronError != null)
        assertTrue(build.priorityError != null)

        val summary = ScheduleFormUi.describeSpec(corrupt)
        assertTrue(summary.contains("Cron not a cron"))
        assertTrue(summary.contains("interval ≥ 5 min"))
        assertTrue(summary.contains("invalid(window -5-2000)"))
        assertTrue(summary.contains("Skip if run within 0 min"))
        assertEquals(summary, ScheduleFormUi.effectiveScheduleSummary(
            rule(perFolder = true, scheduleSpec = corrupt),
            AppSettings(),
        ))
        assertTrue(ScheduleFormUi.previewRuns(corrupt, ms(utc, 2026, 1, 5, 10, 0), utc).isEmpty())
        assertTrue(ScheduleFormUi.previewRunLabels(corrupt, ms(utc, 2026, 1, 5, 10, 0), utc).isEmpty())
        // Invalid priority is clamped elsewhere, but draft/summary must not crash.
        assertEquals("Cron not a cron · interval ≥ 5 min · Mon · invalid(window -5-2000) · Skip if run within 0 min",
            ScheduleFormUi.describeSpec(corrupt))
    }

    @Test
    fun summariesCoverLegacySpecCalendarCronPriorityAndScope() {
        assertEquals("Manual only", ScheduleFormUi.legacySummary(0))
        assertEquals("Every 6 h", ScheduleFormUi.legacySummary(6))
        assertEquals("Manual only", ScheduleFormUi.summary(null, 0))
        assertEquals("Every 4 h", ScheduleFormUi.summary(null, 4))
        assertEquals("Every 4 h · Priority 5", ScheduleFormUi.summary(null, 4, 5))

        assertEquals("Any time", ScheduleFormUi.describeSpec(ScheduleSpec()))
        assertEquals(
            "Mon 09:00–17:00",
            ScheduleFormUi.describeSpec(
                ScheduleSpec(weekdays = setOf(1), windows = listOf(TimeWindow(9 * 60, 17 * 60))),
            ),
        )
        assertEquals(
            "Mon–Fri 09:00–17:00",
            ScheduleFormUi.describeSpec(
                ScheduleSpec(weekdays = (1..5).toSet(), windows = listOf(TimeWindow(9 * 60, 17 * 60))),
            ),
        )
        assertEquals(
            "Every 2 h",
            ScheduleFormUi.describeSpec(ScheduleSpec(intervalMinutes = 120)),
        )
        assertEquals(
            "Every 90 min",
            ScheduleFormUi.describeSpec(ScheduleSpec(intervalMinutes = 90)),
        )
        assertEquals(
            "Cron 0 9 * * 1-5",
            ScheduleFormUi.describeSpec(ScheduleSpec(cron = " 0 9 * * 1-5 ")),
        )
        assertEquals(
            "Cron 0 9 * * * · interval ≥ 90 min",
            ScheduleFormUi.describeSpec(ScheduleSpec(cron = "0 9 * * *", intervalMinutes = 90)),
        )
        assertEquals(
            "Cron 0 9 * * * · interval ≥ 2 h",
            ScheduleFormUi.describeSpec(ScheduleSpec(cron = "0 9 * * *", intervalMinutes = 120)),
        )
        assertEquals(
            "Cron 0 9 * * * · interval ≥ 30 min · Mon · 09:00–17:00",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(
                    perFolder = true,
                    scheduleSpec = ScheduleSpec(
                        cron = "0 9 * * *",
                        intervalMinutes = 30,
                        weekdays = setOf(1),
                        windows = listOf(TimeWindow(9 * 60, 17 * 60)),
                    ),
                ),
                AppSettings(),
            ),
        )
        assertEquals(
            "Every 30 min · Mon · 09:00–12:00, 14:00–17:00 · Skip if run within 15 min",
            ScheduleFormUi.describeSpec(
                ScheduleSpec(
                    intervalMinutes = 30,
                    weekdays = setOf(1),
                    windows = listOf(TimeWindow(14 * 60, 17 * 60), TimeWindow(9 * 60, 12 * 60)),
                    skipIfRecentMinutes = 15,
                ),
            ),
        )
        // Every day (all 7 or empty) is omitted from compact summaries.
        assertEquals("Every 1 h", ScheduleFormUi.describeSpec(
            ScheduleSpec(intervalMinutes = 60, weekdays = (1..7).toSet()),
        ))
        assertEquals(
            "Cron 0 9 * * * · Priority -2",
            ScheduleFormUi.summary(ScheduleSpec(cron = "0 9 * * *"), 0, -2),
        )

        val globalSpec = ScheduleSpec(weekdays = setOf(1), windows = listOf(TimeWindow(9 * 60, 17 * 60)))
        val globalSettings = AppSettings(scheduleHours = 12, scheduleSpec = globalSpec)
        assertEquals(
            "App schedule: Mon 09:00–17:00",
            ScheduleFormUi.effectiveScheduleSummary(rule(perFolder = false), globalSettings),
        )
        assertEquals(
            "Manual only",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(perFolder = false), AppSettings(scheduleHours = 0, scheduleSpec = null),
            ),
        )
        assertEquals(
            "App schedule: Every 12 h · Priority 4",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(perFolder = false, priority = 4),
                AppSettings(scheduleHours = 12, scheduleSpec = null),
            ),
        )
        assertEquals(
            "Every 6 h · Priority 2",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(perFolder = true, scheduleHours = 6, priority = 2), globalSettings,
            ),
        )
        assertEquals(
            "Cron 0 9 * * * · Priority -1",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(perFolder = true, scheduleSpec = ScheduleSpec(cron = "0 9 * * *"), priority = -1),
                globalSettings,
            ),
        )
        assertEquals(
            "Mon 09:00–17:00",
            ScheduleFormUi.globalScheduleSummary(AppSettings(scheduleSpec = globalSpec)),
        )
        assertEquals("Manual only", ScheduleFormUi.globalScheduleSummary(AppSettings(scheduleHours = 0)))
        assertEquals("Every 6 h", ScheduleFormUi.globalScheduleSummary(AppSettings(scheduleHours = 6)))
    }

    @Test
    fun formPreservationSupportsEditedSchedulingFieldsAndLegacyCallers() {
        val spec = ScheduleSpec(intervalMinutes = 30, weekdays = setOf(1, 3))
        val existingSettings = AppSettings(
            scheduleHours = 4,
            scheduleSpec = null,
            allowEthernet = true,
            allowUsb = true,
            allowVpn = true,
            pauseInPowerSave = false,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 0,
        )
        val savedSettings = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 6,
            networkMode = oldNetworkMode(),
            chargingOnly = true,
            minBatteryPercent = 20,
            themeMode = com.webdavsync.data.ThemeMode.DARK,
            scheduleSpec = spec,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 500,
        )
        assertEquals(6, savedSettings.scheduleHours)
        assertEquals(spec, savedSettings.scheduleSpec)
        assertFalse(savedSettings.allowEthernet)
        assertFalse(savedSettings.allowUsb)
        assertFalse(savedSettings.allowVpn)
        assertTrue(savedSettings.pauseInPowerSave)
        assertTrue(savedSettings.pauseOnThermalStress)
        assertEquals(500, savedSettings.minNetworkSpeedKbps)

        val existingRule = rule("r1", perFolder = true, scheduleSpec = null).copy(
            scheduleHours = 4,
            priority = 1,
            allowEthernet = true,
        )
        val candidate = existingRule.copy(
            name = "Edited",
            scheduleSpec = spec,
            priority = 9,
            allowEthernet = false,
            allowVpn = false,
            minNetworkSpeedKbps = 300,
        )
        val edited = FormPreservation.preserveRuleSchedulingFields(
            candidate, existingRule, updateSchedulingFields = true,
        )
        assertEquals(candidate, edited)
        // Legacy callers that do not edit scheduling fields still keep stored values.
        val legacy = FormPreservation.preserveRuleSchedulingFields(candidate, existingRule)
        assertEquals(null, legacy.scheduleSpec)
        assertEquals(1, legacy.priority)
        assertTrue(legacy.allowEthernet)
        assertTrue(legacy.allowVpn)
        assertEquals(0, legacy.minNetworkSpeedKbps)
        assertEquals("Edited", legacy.name)
    }

    private fun oldNetworkMode() = com.webdavsync.data.NetworkMode.ANY_NETWORK

    @Test
    fun workerTickMinutesMirrorsSyncSchedulerPlan() {
        // Manual settings alone = no periodic work.
        assertNull(ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 0), emptyList()))
        assertEquals(720, ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 12), emptyList()))
        assertEquals(60, ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 1), emptyList()))

        // Enabled per-folder legacy hours only; disabled and manual ignored.
        val disabledShort = rule("off", perFolder = true, scheduleHours = 1).copy(enabled = false)
        val manualPerFolder = rule("manual", perFolder = true, scheduleHours = 0)
        assertEquals(
            720,
            ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 12), listOf(disabledShort, manualPerFolder)),
        )
        assertEquals(
            120,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(scheduleHours = 12),
                listOf(disabledShort, rule("short", perFolder = true, scheduleHours = 2)),
            ),
        )
        assertEquals(
            120,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(scheduleHours = 0),
                listOf(rule("short", perFolder = true, scheduleHours = 2)),
            ),
        )

        // Per-folder flexible specs: interval-only uses interval, calendar
        // restriction always uses 15 minutes.
        assertEquals(
            30,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(rule("i", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 30))),
            ),
        )
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(rule("w", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 120, weekdays = setOf(1)))),
            ),
        )
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(rule("c", perFolder = true, scheduleSpec = ScheduleSpec(cron = "0 9 * * *"))),
            ),
        )
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(rule("win", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 60, windows = listOf(TimeWindow(9 * 60, 10 * 60))))),
            ),
        )
        // Empty (calendar/unbounded) spec ticks at the 15-minute minimum.
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(rule("empty", perFolder = true, scheduleSpec = ScheduleSpec())),
            ),
        )

        // Global spec governs global settings; legacy scheduleHours ignored when spec set.
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 12, scheduleSpec = ScheduleSpec(cron = "0 9 * * *")), emptyList()),
        )
        assertEquals(
            30,
            ScheduleFormUi.workerTickMinutes(AppSettings(scheduleHours = 12, scheduleSpec = ScheduleSpec(intervalMinutes = 30)), emptyList()),
        )
        // Invalid spec is not scheduled (mirrors SyncScheduler); no rules -> null.
        assertNull(
            ScheduleFormUi.workerTickMinutes(
                AppSettings(scheduleHours = 12, scheduleSpec = ScheduleSpec(intervalMinutes = 5)),
                emptyList(),
            ),
        )
        // Invalid per-folder spec is ignored, valid sibling still scheduled.
        assertEquals(
            120,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(),
                listOf(
                    rule("bad", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 5)),
                    rule("ok", perFolder = true, scheduleHours = 2),
                ),
            ),
        )
        // Mixed minimum across global + per-folder sources.
        assertEquals(
            45,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(scheduleHours = 12),
                listOf(rule("i", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 45))),
            ),
        )
        assertEquals(
            15,
            ScheduleFormUi.workerTickMinutes(
                AppSettings(scheduleSpec = ScheduleSpec(intervalMinutes = 45)),
                listOf(rule("w", perFolder = true, scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))))),
            ),
        )

        assertEquals("Manual only", ScheduleFormUi.workerTickLabel(null))
        assertEquals("Every 15 min", ScheduleFormUi.workerTickLabel(15))
        assertEquals("Every 1 h", ScheduleFormUi.workerTickLabel(60))
        assertEquals("Every 1 h 30 min", ScheduleFormUi.workerTickLabel(90))
        assertEquals("1 h", ScheduleFormUi.formatTick(60))
        assertEquals("1 h 30 min", ScheduleFormUi.formatTick(90))
        assertEquals("15 min", ScheduleFormUi.formatTick(15))
    }

    @Test
    fun workerTickMinutesMatchesSyncSchedulerPlanIncludingOverflowAndLegacyClamp() {
        fun assertMatches(settings: AppSettings, rules: List<FolderRule>) {
            val plan = SyncScheduler.plan(settings, rules)
            val expected = if (plan.scheduled) plan.intervalMinutes else null
            val actual = ScheduleFormUi.workerTickMinutes(settings, rules)
            assertEquals("settings=$settings rules=$rules", expected, actual)
        }
        val cases = listOf(
            AppSettings(scheduleHours = 0) to emptyList(),
            AppSettings(scheduleHours = 1) to emptyList(),
            AppSettings(scheduleHours = 12) to listOf(rule("p", perFolder = true, scheduleHours = 2)),
            AppSettings(scheduleSpec = ScheduleSpec(cron = "0 9 * * *")) to emptyList(),
            AppSettings(scheduleSpec = ScheduleSpec(intervalMinutes = 30)) to emptyList(),
            AppSettings(scheduleSpec = ScheduleSpec(intervalMinutes = 5)) to emptyList(),
            AppSettings(scheduleSpec = ScheduleSpec(weekdays = setOf(1))) to emptyList(),
            AppSettings() to listOf(
                rule("bad", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 5)),
                rule("ok", perFolder = true, scheduleSpec = ScheduleSpec(intervalMinutes = 45)),
                rule("off", perFolder = true, scheduleHours = 1).copy(enabled = false),
            ),
        )
        cases.forEach { (settings, rules) -> assertMatches(settings, rules) }

        // Int overflow / corrupt legacy hours clamp safely to the 1-year max.
        val huge = AppSettings(scheduleHours = Int.MAX_VALUE)
        assertEquals(525_600, ScheduleFormUi.workerTickMinutes(huge, emptyList()))
        assertMatches(huge, emptyList())
        val hugeRule = rule("huge", perFolder = true, scheduleHours = Int.MAX_VALUE)
        assertEquals(525_600, ScheduleFormUi.workerTickMinutes(AppSettings(), listOf(hugeRule)))
        assertMatches(AppSettings(), listOf(hugeRule))
        val negative = AppSettings(scheduleHours = Int.MIN_VALUE)
        assertNull(ScheduleFormUi.workerTickMinutes(negative, emptyList()))
        assertMatches(negative, emptyList())
        val negativeRule = rule("neg", perFolder = true, scheduleHours = Int.MIN_VALUE)
        assertNull(ScheduleFormUi.workerTickMinutes(AppSettings(), listOf(negativeRule)))
        assertMatches(AppSettings(), listOf(negativeRule))
        // Legacy hours below 15 minutes clamp to the 15-minute periodic minimum.
        val tooShort = AppSettings(scheduleHours = 1)
        assertMatches(tooShort, emptyList())
    }

    @Test
    fun scheduleAndConditionDraftSaversRoundTripIncludingDelimiterCharacters() {
        val scheduleDraft = ScheduleDraft(
            enabled = true,
            intervalText = " 30 ",
            weekdays = setOf(7, 1, 3),
            windows = listOf(
                TimeWindowDraft("09:00", "12:00"),
                TimeWindowDraft("a\u001fb\u001ec\\d", "x\u001f\u001ey\\"),
            ),
            cronText = " 0 9 * * 1-5 ",
            skipRecentText = " 15 ",
            priorityText = "-4",
        )
        val scheduleSaverScope = object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = true
        }
        val savedSchedule = with(ScheduleDraftSaver) { scheduleSaverScope.save(scheduleDraft) }
        assertNotNull(savedSchedule)
        val restoredSchedule = ScheduleDraftSaver.restore(savedSchedule!!)
        assertEquals(scheduleDraft, restoredSchedule)

        // Empty windows/flags also round-trip through the saver delegates.
        val emptyDraft = ScheduleDraft(enabled = false, priorityText = "0")
        val savedEmpty = with(ScheduleDraftSaver) { scheduleSaverScope.save(emptyDraft) }!!
        assertEquals(emptyDraft, ScheduleDraftSaver.restore(savedEmpty))

        val conditionDraft = ConditionDraft(
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbpsText = " 750 ",
        )
        val savedCondition = with(ConditionDraftSaver) { scheduleSaverScope.save(conditionDraft) }
        assertNotNull(savedCondition)
        assertEquals(conditionDraft, ConditionDraftSaver.restore(savedCondition!!))
        // Pure codec directly round-trips default and delimiter-heavy values.
        assertEquals(
            ConditionDraft(minNetworkSpeedKbpsText = "a\u001fb\u001ec"),
            ConditionFormUi.decodeDraft(
                ConditionFormUi.encodeDraft(ConditionDraft(minNetworkSpeedKbpsText = "a\u001fb\u001ec")),
            ),
        )
        assertEquals(scheduleDraft, ScheduleFormUi.decodeDraft(ScheduleFormUi.encodeDraft(scheduleDraft)))
    }

    @Test
    fun canonicalSavedSettingsClearDirtyAfterRawInputNormalization() {
        val saved = AppSettings(
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
            minBatteryPercent = 30,
            themeMode = ThemeMode.DARK,
            scheduleSpec = ScheduleSpec(
                cron = "0 9 * * *",
                intervalMinutes = 30,
                windows = listOf(TimeWindow(9 * 60, 10 * 60)),
            ),
            allowEthernet = false,
            minNetworkSpeedKbps = 100,
        )
        val canonical = FormPreservation.settingsFormState(saved)
        // Raw user input with whitespace/non-canonical formatting.
        val raw = FormPreservation.SettingsFormState(
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
            minBatteryText = " 30 ",
            themeMode = ThemeMode.DARK,
            scheduleDraft = ScheduleDraft(
                enabled = true,
                intervalText = " 30 ",
                windows = listOf(TimeWindowDraft("9:00", "10:00")),
                cronText = " 0 9 * * * ",
                priorityText = "0",
            ),
            conditionDraft = ConditionDraft(
                allowEthernet = false,
                minNetworkSpeedKbpsText = " 100 ",
            ),
        )
        // Before save the normalized raw input is dirty vs the old baseline.
        assertTrue(FormPreservation.isSettingsFormDirty(raw, AppSettings(scheduleHours = 4)))
        // Build the canonical saved settings from the raw form exactly like saveSettings.
        val builtSchedule = raw.scheduleDraft.build()
        assertTrue(builtSchedule.errors.toString(), builtSchedule.errors.isEmpty())
        val builtCondition = raw.conditionDraft.build()
        assertTrue(builtCondition.errors.toString(), builtCondition.errors.isEmpty())
        val newSettings = FormPreservation.preserveSettings(
            existing = AppSettings(scheduleHours = 4),
            scheduleHours = raw.scheduleHours,
            networkMode = raw.networkMode,
            chargingOnly = raw.chargingOnly,
            minBatteryPercent = raw.minBatteryText.trim().toInt(),
            themeMode = raw.themeMode,
            scheduleSpec = builtSchedule.spec,
            allowEthernet = builtCondition.allowEthernet,
            allowUsb = builtCondition.allowUsb,
            allowVpn = builtCondition.allowVpn,
            pauseInPowerSave = builtCondition.pauseInPowerSave,
            pauseOnThermalStress = builtCondition.pauseOnThermalStress,
            minNetworkSpeedKbps = builtCondition.minNetworkSpeedKbps,
        )
        assertEquals(saved, newSettings)
        val rebased = FormPreservation.settingsFormState(newSettings)
        assertFalse(FormPreservation.isSettingsFormDirty(rebased, newSettings))
        assertEquals("30", rebased.minBatteryText)
        assertEquals(" 0 9 * * * ".trim(), rebased.scheduleDraft.cronText)
        assertEquals(listOf(TimeWindowDraft("09:00", "10:00")), rebased.scheduleDraft.windows)
        assertEquals("100", rebased.conditionDraft.minNetworkSpeedKbpsText)
        // The old raw form is still dirty vs saved baseline, proving rebase mattered.
        assertTrue(FormPreservation.isSettingsFormDirty(raw, newSettings))
    }

    @Test
    fun hiddenPerFolderDraftsRebaseOnToggleOffAndDoNotStayDirty() {
        val baselineSchedule = ScheduleFormUi.fromSpec(
            ScheduleSpec(cron = "0 9 * * *"),
            priority = 2,
        )
        val baselineCondition = ConditionFormUi.draftFromRule(
            rule(perFolder = true).copy(allowVpn = true, minNetworkSpeedKbps = 0),
        )
        val editedSchedule = baselineSchedule.copy(
            cronText = " 30 10 * * * ",
            priorityText = "7",
        )
        val editedCondition = baselineCondition.copy(minNetworkSpeedKbpsText = " 500 ")

        // Toggling on leaves drafts untouched.
        val on = FormPreservation.reconcilePerFolderDrafts(
            perFolderConditions = true,
            scheduleDraft = editedSchedule,
            conditionDraft = editedCondition,
            baselineScheduleDraft = baselineSchedule,
            baselineConditionDraft = baselineCondition,
        )
        assertEquals(editedSchedule, on.scheduleDraft)
        assertEquals(editedCondition, on.conditionDraft)
        assertFalse(on.discardedSchedule)
        assertFalse(on.discardedConditions)

        // Toggling off rebases hidden fields to saved baseline, keeps visible priority,
        // and reports that edits were discarded (no silent loss).
        val off = FormPreservation.reconcilePerFolderDrafts(
            perFolderConditions = false,
            scheduleDraft = editedSchedule,
            conditionDraft = editedCondition,
            baselineScheduleDraft = baselineSchedule,
            baselineConditionDraft = baselineCondition,
        )
        assertTrue(off.discardedSchedule)
        assertTrue(off.discardedConditions)
        assertEquals("0 9 * * *", off.scheduleDraft.cronText)
        assertEquals("7", off.scheduleDraft.priorityText)
        assertEquals(baselineCondition, off.conditionDraft)

        // Only priority edits while off do not count as discarded hidden schedule edits.
        val priorityOnly = FormPreservation.reconcilePerFolderDrafts(
            perFolderConditions = false,
            scheduleDraft = baselineSchedule.copy(priorityText = "8"),
            conditionDraft = baselineCondition,
            baselineScheduleDraft = baselineSchedule,
            baselineConditionDraft = baselineCondition,
        )
        assertFalse(priorityOnly.discardedSchedule)
        assertFalse(priorityOnly.discardedConditions)
        assertEquals("8", priorityOnly.scheduleDraft.priorityText)

        // Dirty snapshots ignore hidden drafts while off but keep priority edits.
        assertEquals(
            baselineSchedule.copy(priorityText = "7"),
            FormPreservation.scheduleDraftForDirty(editedSchedule, baselineSchedule, perFolderConditions = false),
        )
        assertEquals(
            baselineCondition,
            FormPreservation.conditionDraftForDirty(editedCondition, baselineCondition, perFolderConditions = false),
        )
        assertEquals(
            editedSchedule,
            FormPreservation.scheduleDraftForDirty(editedSchedule, baselineSchedule, perFolderConditions = true),
        )
    }

    @Test
    fun quickBuildDefersCronValidationWhileKeepingOtherErrorsImmediate() {
        val quick = ScheduleFormUi.buildQuick(
            ScheduleDraft(
                enabled = true,
                cronText = " 0 9 * * 1-5 ",
                intervalText = "5",
                priorityText = "11",
            ),
        )
        assertTrue(quick.cronPending)
        assertNull(quick.spec)
        assertNull(quick.cronError)
        assertNotNull(quick.intervalError)
        assertNotNull(quick.priorityError)
        assertTrue(quick.errors.any { it.contains("Interval minutes") })
        assertTrue(quick.errors.any { it.contains("Priority") })

        // Blank cron needs no off-main cron work: quick build equals full build.
        val noCronDraft = ScheduleDraft(
            enabled = true,
            intervalText = "30",
            windows = listOf(TimeWindowDraft("09:00", "17:00")),
            priorityText = "4",
        )
        val noCronFull = noCronDraft.build()
        assertEquals(noCronFull, ScheduleFormUi.buildQuick(noCronDraft))
        assertFalse(noCronFull.cronPending)

        // Disabled advanced schedule with leftover invalid cron text is not
        // pending and matches the existing disabled-draft behavior.
        val disabled = ScheduleDraft(enabled = false, cronText = "bad", priorityText = "2")
        val disabledFull = disabled.build()
        assertEquals(disabledFull, ScheduleFormUi.buildQuick(disabled))
        assertFalse(disabledFull.cronPending)
        assertTrue(disabledFull.errors.isEmpty())
        assertNull(disabledFull.spec)

        // Full build resolves cron validation and reports errors normally.
        val badFull = ScheduleDraft(enabled = true, cronText = "bad").build()
        assertFalse(badFull.cronPending)
        assertNotNull(badFull.cronError)
        val goodFull = ScheduleDraft(enabled = true, cronText = "  0 9 * * 1-5  ").build()
        assertFalse(goodFull.cronPending)
        assertEquals("0 9 * * 1-5", goodFull.spec?.cron)
    }

    @Test
    fun hiddenPerFolderLegacyConnectionAndNotificationFieldsResetAndSaveStoredValues() {
        val existing = rule("r1", perFolder = true, scheduleHours = 4, priority = 2).copy(
            networkMode = NetworkMode.WIFI_ONLY,
            allowedWifiNames = listOf("Home", "Office"),
            syncOnRoaming = false,
            chargingOnly = true,
            minBatteryPercent = 25,
            notifySuccess = true,
            notifyChanges = false,
            notifyErrors = true,
        )
        val baseline = FormPreservation.perFolderConditionFields(existing)
        assertEquals(4, baseline.scheduleHours)
        assertEquals(NetworkMode.WIFI_ONLY, baseline.networkMode)
        assertEquals("Home, Office", baseline.allowedWifiText)
        assertFalse(baseline.syncOnRoaming)
        assertTrue(baseline.chargingOnly)
        assertEquals("25", baseline.minBatteryText)
        assertTrue(baseline.notifySuccess)
        assertFalse(baseline.notifyChanges)
        assertTrue(baseline.notifyErrors)

        val edited = FormPreservation.PerFolderConditionFields(
            scheduleHours = 12,
            networkMode = NetworkMode.ANY_NETWORK,
            allowedWifiText = "Cafe",
            syncOnRoaming = true,
            chargingOnly = false,
            minBatteryText = " 50 ",
            notifySuccess = false,
            notifyChanges = true,
            notifyErrors = false,
        )

        // Toggling on leaves every field untouched.
        val on = FormPreservation.reconcilePerFolderConditionFields(true, edited, baseline)
        assertEquals(edited, on.fields)
        assertFalse(on.discardedFields)

        // Toggling off rebases all hidden legacy/connection/notification fields
        // to stored values and reports the discarded edits.
        val off = FormPreservation.reconcilePerFolderConditionFields(false, edited, baseline)
        assertEquals(baseline, off.fields)
        assertTrue(off.discardedFields)
        assertEquals(4, off.fields.scheduleHours)
        assertEquals(NetworkMode.WIFI_ONLY, off.fields.networkMode)
        assertEquals("Home, Office", off.fields.allowedWifiText)
        assertFalse(off.fields.syncOnRoaming)
        assertTrue(off.fields.chargingOnly)
        assertEquals("25", off.fields.minBatteryText)
        assertTrue(off.fields.notifySuccess)
        assertFalse(off.fields.notifyChanges)
        assertTrue(off.fields.notifyErrors)

        // Unchanged fields while off report no discard.
        val unchanged = FormPreservation.reconcilePerFolderConditionFields(false, baseline, baseline)
        assertFalse(unchanged.discardedFields)
        assertEquals(baseline, unchanged.fields)

        // Dirty comparison and saves use stored baseline values while off,
        // and edited values while on (notifications included).
        assertEquals(
            baseline,
            FormPreservation.resolvedPerFolderConditionFields(false, edited, baseline),
        )
        assertEquals(
            edited,
            FormPreservation.resolvedPerFolderConditionFields(true, edited, baseline),
        )

        // Priority stays visible and survives the toggle-off draft reconcile.
        val baselineSchedule = ScheduleFormUi.fromSpec(null, priority = 2)
        val draftReset = FormPreservation.reconcilePerFolderDrafts(
            perFolderConditions = false,
            scheduleDraft = ScheduleDraft(enabled = true, cronText = "30 10 * * *", priorityText = "8"),
            conditionDraft = ConditionDraft(allowVpn = false),
            baselineScheduleDraft = baselineSchedule,
            baselineConditionDraft = ConditionDraft(),
        )
        assertEquals("8", draftReset.scheduleDraft.priorityText)
        assertFalse(draftReset.scheduleDraft.enabled)
        assertTrue(draftReset.discardedSchedule)
        assertEquals(ConditionDraft(), draftReset.conditionDraft)
        assertTrue(draftReset.discardedConditions)

        // Simulated save candidate: hidden fields use the stored baseline,
        // priority uses the visible edited value.
        val savedFields = FormPreservation.resolvedPerFolderConditionFields(false, edited, baseline)
        val saved = existing.copy(
            perFolderConditions = false,
            scheduleHours = savedFields.scheduleHours,
            networkMode = savedFields.networkMode,
            allowedWifiNames = savedFields.allowedWifiText
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() },
            syncOnRoaming = savedFields.syncOnRoaming,
            chargingOnly = savedFields.chargingOnly,
            minBatteryPercent = savedFields.minBatteryText.trim().toInt(),
            notifySuccess = savedFields.notifySuccess,
            notifyChanges = savedFields.notifyChanges,
            notifyErrors = savedFields.notifyErrors,
            priority = 8,
        )
        assertEquals(4, saved.scheduleHours)
        assertEquals(NetworkMode.WIFI_ONLY, saved.networkMode)
        assertEquals(listOf("Home", "Office"), saved.allowedWifiNames)
        assertFalse(saved.syncOnRoaming)
        assertTrue(saved.chargingOnly)
        assertEquals(25, saved.minBatteryPercent)
        assertTrue(saved.notifySuccess)
        assertFalse(saved.notifyChanges)
        assertTrue(saved.notifyErrors)
        assertEquals(8, saved.priority)
    }

    @Test
    fun legacyControlsDisableAndAdvancedScheduleOverridesSummaryWhilePreservingLegacyValue() {
        assertTrue(ScheduleFormUi.legacyControlsEnabled(advancedEnabled = false))
        assertFalse(ScheduleFormUi.legacyControlsEnabled(advancedEnabled = true))
        assertNull(ScheduleFormUi.legacyOverrideNote(advancedEnabled = false, legacyLabel = "Every 6 h"))
        val note = ScheduleFormUi.legacyOverrideNote(advancedEnabled = true, legacyLabel = "Every 6 h")!!
        assertTrue(note.contains("Advanced schedule overrides"))
        assertTrue(note.contains("Every 6 h"))

        val advanced = ScheduleSpec(cron = "0 9 * * *")
        assertEquals("Cron 0 9 * * *", ScheduleFormUi.summary(advanced, legacyHours = 12))
        assertEquals(
            "App schedule: Cron 0 9 * * *",
            ScheduleFormUi.effectiveScheduleSummary(
                rule(perFolder = false),
                AppSettings(scheduleHours = 12, scheduleSpec = advanced),
            ),
        )
        // Saved legacy value is preserved alongside an active advanced spec.
        val saved = FormPreservation.preserveSettings(
            existing = AppSettings(scheduleHours = 12),
            scheduleHours = 12,
            networkMode = NetworkMode.WIFI_ONLY,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = ThemeMode.SYSTEM,
            scheduleSpec = advanced,
        )
        assertEquals(12, saved.scheduleHours)
        assertEquals(advanced, saved.scheduleSpec)
        // Turning advanced off falls back to the preserved legacy value.
        val disabled = saved.copy(scheduleSpec = null)
        assertEquals("Every 12 h", ScheduleFormUi.globalScheduleSummary(disabled))
    }
}
