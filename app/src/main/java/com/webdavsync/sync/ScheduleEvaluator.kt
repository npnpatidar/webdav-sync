package com.webdavsync.sync

import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.TimeWindow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Pure, JVM-testable evaluator for flexible schedules (AUTO-02).
 *
 * Model:
 * - Calendar filters: ISO [ScheduleSpec.weekdays] and half-open local
 *   [ScheduleSpec.windows] always constrain both occurrence generation and
 *   current eligibility.
 * - Cadence:
 *   * [ScheduleSpec.cron] defines occurrences at matching local minutes
 *     (minute precision), additionally filtered by weekdays/windows.
 *   * [ScheduleSpec.intervalMinutes] requires at least that many minutes
 *     between actual runs; the interval expiry is pushed forward to the next
 *     allowed weekday/window. With both cron and interval, runs may only start
 *     at cron occurrences and only after the interval elapsed.
 *   * Neither cron nor interval means any time allowed by weekdays/windows is
 *     eligible (subject to skip-if-recent).
 * - [ScheduleSpec.skipIfRecentMinutes] is an additional minimum gap measured
 *   from the last actual (non-DEFERRED) run.
 * - Due check: current local weekday/window must be allowed, and there must be
 *   a scheduled occurrence at or before now after the last actual run. A missed
 *   occurrence (device off/doze) therefore runs once on the next tick inside an
 *   allowed weekday/window; the run log timestamp moves the next occurrence
 *   forward, so the same minute cannot run twice. If there was never an actual
 *   run, interval/calendar-only schedules are due immediately while allowed;
 *   cron schedules are due once any cron occurrence earlier today (or at
 *   midnight) has passed while allowed. This gives new rules one catch-up run
 *   and avoids waiting an extra full cron period.
 * - Timezone/DST: all wall-clock fields use the supplied [ZoneId] (local
 *   device timezone in production). Nonexistent local times in a spring-forward
 *   gap are skipped; ambiguous fall-back local times fire once at the earlier
 *   offset. Intervals are absolute elapsed time.
 */
object ScheduleEvaluator {
    const val MIN_INTERVAL_MINUTES = 15
    const val MAX_INTERVAL_MINUTES = 10080
    const val MIN_SKIP_RECENT_MINUTES = 1
    const val MAX_SKIP_RECENT_MINUTES = 10080
    const val PRIORITY_MIN = -10
    const val PRIORITY_MAX = 10
    private const val MS_PER_MINUTE = 60_000L

    /**
     * Bounded search for next occurrences. 8 years comfortably covers Feb 29
     * including non-leap century years while keeping impossible schedules
     * cheap (date-level skipping).
     */
    private const val MAX_SEARCH_DAYS = 366 * 8 + 2

    enum class Block {
        INVALID,
        IMPOSSIBLE,
        WEEKDAY,
        WINDOW,
        SKIP_RECENT,
        INTERVAL_NOT_DUE,
        CRON_NOT_DUE,
    }

    data class Evaluation(
        val due: Boolean,
        val block: Block? = null,
        val detail: String? = null,
    )

    fun validate(spec: ScheduleSpec): List<String> = buildList {
        spec.intervalMinutes?.let {
            if (it !in MIN_INTERVAL_MINUTES..MAX_INTERVAL_MINUTES) {
                add("intervalMinutes must be between $MIN_INTERVAL_MINUTES and $MAX_INTERVAL_MINUTES")
            }
        }
        spec.weekdays.sorted().forEach { day ->
            if (day !in 1..7) add("weekdays: $day is not a valid ISO day (1=Mon..7=Sun)")
        }
        spec.windows.forEachIndexed { index, window ->
            val startOk = window.startMinute in 0..1439
            val endOk = window.endMinute in 1..1440
            if (!startOk) add("windows[$index].startMinute must be between 0 and 1439")
            if (!endOk) add("windows[$index].endMinute must be between 1 and 1440")
            if (startOk && endOk && window.startMinute >= window.endMinute) {
                add("windows[$index]: startMinute must be before endMinute (same-day windows; split overnight ranges)")
            }
        }
        spec.skipIfRecentMinutes?.let {
            if (it !in MIN_SKIP_RECENT_MINUTES..MAX_SKIP_RECENT_MINUTES) {
                add("skipIfRecentMinutes must be between $MIN_SKIP_RECENT_MINUTES and $MAX_SKIP_RECENT_MINUTES")
            }
        }
        spec.cron?.let { raw ->
            val parsed = CronExpression.parse(raw)
            addAll(parsed.errors)
            if (parsed.ok && parsed.parsed != null && spec.windows.isNotEmpty()) {
                val times = parsed.parsed.hours.flatMap { h -> parsed.parsed.minutes.map { m -> h * 60 + m } }
                val anyInWindow = times.any { minute ->
                    spec.windows.any { minute >= it.startMinute && minute < it.endMinute }
                }
                if (!anyInWindow) add("cron time never falls inside the configured time windows")
            }
        }
    }

    fun validatePriority(priority: Int): List<String> =
        if (priority !in PRIORITY_MIN..PRIORITY_MAX) {
            listOf("priority must be between $PRIORITY_MIN and $PRIORITY_MAX")
        } else {
            emptyList()
        }

    /** Human-readable summary for diagnostics/UI preview. */
    fun describe(spec: ScheduleSpec): String {
        val parts = mutableListOf<String>()
        when {
            spec.cron != null -> parts += "cron \"${spec.cron}\""
            spec.intervalMinutes != null -> parts += "every ${spec.intervalMinutes} min"
        }
        if (spec.weekdays.isNotEmpty()) {
            if (spec.weekdays == (1..7).toSet()) {
                parts += "every day"
            } else {
                val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                parts += "on " + spec.weekdays.sorted().joinToString(", ") { names[it - 1] }
            }
        }
        if (spec.windows.isNotEmpty()) {
            fun fmt(minute: Int): String {
                val h = minute / 60
                val m = minute % 60
                return "%02d:%02d".format(h, m)
            }
            parts += "during " + spec.windows.joinToString(", ") { "${fmt(it.startMinute)}-${fmt(it.endMinute)}" }
        }
        spec.skipIfRecentMinutes?.let { parts += "skip if ran within $it min" }
        return if (parts.isEmpty()) "always" else parts.joinToString(", ")
    }

    fun nextRun(
        spec: ScheduleSpec,
        afterMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (validate(spec).isNotEmpty()) return null
        val cron = spec.cron?.let { CronExpression.parse(it).parsed }
        val gapMs = minGapMs(spec)
        if (cron != null) {
            val threshold = if (gapMs > 0) safeAdd(afterMs, gapMs) ?: return null else afterMs
            return nextCronOccurrence(cron, spec, threshold, zone, inclusive = gapMs > 0)
        }
        if (spec.intervalMinutes != null) {
            val base = safeAdd(afterMs, gapMs) ?: return null
            return nextCalendarAllowedAtOrAfter(base, spec, zone)
        }
        val delta = if (gapMs > 0) gapMs else 1L
        val base = safeAdd(afterMs, delta) ?: return null
        return nextCalendarAllowedAtOrAfter(base, spec, zone)
    }

    fun evaluate(
        spec: ScheduleSpec,
        nowMs: Long,
        lastActualRunMs: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Evaluation {
        val errors = validate(spec)
        if (errors.isNotEmpty()) {
            return Evaluation(false, Block.INVALID, errors.joinToString("; "))
        }
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = nowZdt.toLocalDate()
        if (spec.weekdays.isNotEmpty() && today.dayOfWeek.value !in spec.weekdays) {
            return Evaluation(false, Block.WEEKDAY, "waiting for allowed weekday")
        }
        if (spec.windows.isNotEmpty()) {
            val minuteOfDay = nowZdt.hour * 60 + nowZdt.minute
            if (spec.windows.none { minuteOfDay >= it.startMinute && minuteOfDay < it.endMinute }) {
                return Evaluation(false, Block.WINDOW, "outside schedule window")
            }
        }
        val cron = spec.cron?.let { CronExpression.parse(it).parsed }

        if (lastActualRunMs != null) {
            val next = nextRun(spec, lastActualRunMs, zone)
                ?: return Evaluation(false, Block.IMPOSSIBLE, "schedule has no upcoming run")
            if (nowMs >= next) return Evaluation(true)
            val skipMs = spec.skipIfRecentMinutes?.let { it.toLong() * MS_PER_MINUTE }
            if (skipMs != null && lastActualRunMs <= nowMs && nowMs - lastActualRunMs < skipMs) {
                val elapsedMin = (nowMs - lastActualRunMs) / MS_PER_MINUTE
                return Evaluation(
                    false,
                    Block.SKIP_RECENT,
                    "skip-if-recent: last run was ${elapsedMin} min ago (minimum ${spec.skipIfRecentMinutes} min)",
                )
            }
            return if (cron != null) {
                Evaluation(false, Block.CRON_NOT_DUE, "not due yet (waiting for next scheduled time)")
            } else {
                Evaluation(false, Block.INTERVAL_NOT_DUE, "not due yet")
            }
        }

        if (cron != null) {
            // Never-run cron rule: earliest occurrence on today's local date
            // (including 00:00) acts as the catch-up anchor for the first run.
            val anchor = today.atStartOfDay(zone).toInstant().toEpochMilli() - 1L
            val next = nextCronOccurrence(cron, spec, anchor, zone, inclusive = false)
                ?: return Evaluation(false, Block.IMPOSSIBLE, "schedule has no upcoming run")
            return if (nowMs >= next) {
                Evaluation(true)
            } else {
                Evaluation(false, Block.CRON_NOT_DUE, "not due yet (waiting for next scheduled time)")
            }
        }

        // Interval-only / calendar-only with no prior actual run: interval and
        // skip-if-recent have nothing to measure from, so the rule is due now
        // while the weekday/window constraints allow.
        return Evaluation(true)
    }

    fun isDue(
        spec: ScheduleSpec,
        nowMs: Long,
        lastActualRunMs: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = evaluate(spec, nowMs, lastActualRunMs, zone).due

    private fun minGapMs(spec: ScheduleSpec): Long {
        val interval = spec.intervalMinutes?.let { it.toLong() * MS_PER_MINUTE }
        val skip = spec.skipIfRecentMinutes?.let { it.toLong() * MS_PER_MINUTE }
        return listOfNotNull(interval, skip).maxOrNull() ?: 0L
    }

    private fun safeAdd(base: Long, delta: Long): Long? {
        if (delta > 0 && base > Long.MAX_VALUE - delta) return null
        if (delta < 0 && base < Long.MIN_VALUE - delta) return null
        return base + delta
    }

    private fun instantAllowedByCalendar(spec: ScheduleSpec, nowMs: Long, zone: ZoneId): Boolean {
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        if (spec.weekdays.isNotEmpty() && zdt.dayOfWeek.value !in spec.weekdays) return false
        if (spec.windows.isNotEmpty()) {
            val minute = zdt.hour * 60 + zdt.minute
            if (spec.windows.none { minute >= it.startMinute && minute < it.endMinute }) return false
        }
        return true
    }

    private fun timeAllowed(spec: ScheduleSpec, hour: Int, minute: Int): Boolean {
        if (spec.windows.isEmpty()) return true
        val minuteOfDay = hour * 60 + minute
        return spec.windows.any { minuteOfDay >= it.startMinute && minuteOfDay < it.endMinute }
    }

    private fun dayAllowed(spec: ScheduleSpec, cron: CronExpression.Parsed, date: LocalDate): Boolean {
        if (spec.weekdays.isNotEmpty() && date.dayOfWeek.value !in spec.weekdays) return false
        return cron.matchesDate(date)
    }

    private fun nextCronOccurrence(
        cron: CronExpression.Parsed,
        spec: ScheduleSpec,
        afterMs: Long,
        zone: ZoneId,
        inclusive: Boolean,
    ): Long? {
        val timesOfDay = buildList {
            for (hour in cron.hours.sorted()) {
                for (minute in cron.minutes.sorted()) {
                    if (timeAllowed(spec, hour, minute)) add(hour * 60 + minute)
                }
            }
        }.sorted()
        if (timesOfDay.isEmpty()) return null

        val startDate = Instant.ofEpochMilli(afterMs).atZone(zone).toLocalDate()
        for (dayOffset in 0..MAX_SEARCH_DAYS) {
            val date = startDate.plusDays(dayOffset.toLong())
            if (!dayAllowed(spec, cron, date)) continue
            for (minuteOfDay in timesOfDay) {
                val local = date.atTime(minuteOfDay / 60, minuteOfDay % 60)
                val zdt = ZonedDateTime.of(local, zone)
                // Spring-forward gap: local wall time does not exist -> skip.
                if (zdt.toLocalDateTime() != local) continue
                // Fall-back ambiguity: ZonedDateTime.of picks the earlier offset,
                // so repeated wall times occur once.
                val instantMs = zdt.toInstant().toEpochMilli()
                if (if (inclusive) instantMs >= afterMs else instantMs > afterMs) return instantMs
            }
        }
        return null
    }

    /**
     * Earliest instant >= [targetMs] whose local weekday/window are allowed.
     */
    private fun nextCalendarAllowedAtOrAfter(
        targetMs: Long,
        spec: ScheduleSpec,
        zone: ZoneId,
    ): Long? {
        if (instantAllowedByCalendar(spec, targetMs, zone)) return targetMs
        val targetDate = Instant.ofEpochMilli(targetMs).atZone(zone).toLocalDate()
        val windows = if (spec.windows.isEmpty()) {
            listOf(TimeWindow(0, 1440))
        } else {
            spec.windows.sortedBy { it.startMinute }
        }
        for (dayOffset in 0..MAX_SEARCH_DAYS) {
            val date = targetDate.plusDays(dayOffset.toLong())
            if (spec.weekdays.isNotEmpty() && date.dayOfWeek.value !in spec.weekdays) continue
            for (window in windows) {
                val candidate = earliestInstantInWindow(date, window, zone) ?: continue
                if (candidate >= targetMs) return candidate
            }
        }
        return null
    }

    /**
     * Earliest instant on local [date] whose local time is in [window.start,
     * window.end). Handles spring-forward gaps (window start swallowed by the
     * gap starts at the transition instant if still before window end) and
     * fall-back overlaps deterministically (earlier offset for the start).
     */
    private fun earliestInstantInWindow(date: LocalDate, window: TimeWindow, zone: ZoneId): Long? {
        if (window.startMinute !in 0..1439 || window.endMinute !in 1..1440) return null
        if (window.startMinute >= window.endMinute) return null
        val startLocal = date.atTime(window.startMinute / 60, window.startMinute % 60)
        val zdt = ZonedDateTime.of(startLocal, zone)
        if (zdt.toLocalDateTime() == startLocal) {
            return zdt.toInstant().toEpochMilli()
        }
        val transition = zone.rules.getTransition(startLocal)
        if (transition != null && transition.isGap) {
            val after = transition.dateTimeAfter
            val afterMinute = after.hour * 60 + after.minute
            if (afterMinute < window.endMinute) {
                return transition.instant.toEpochMilli()
            }
        }
        return null
    }
}
