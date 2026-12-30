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
 *   a scheduled occurrence at or before now after the last actual run. For
 *   interval/calendar specs a missed expiry runs once on the next tick inside
 *   an allowed weekday/window. For cron specs only the current local date's
 *   matching cron occurrences (filtered by weekday/window/cadence) qualify, so
 *   a missed occurrence from an earlier day never fires at a later day's
 *   window opening before that day's actual cron time; a cron occurrence
 *   missed earlier today (while the window is still open) catches up once on
 *   the next tick. The run log timestamp moves the next occurrence forward,
 *   so the same minute cannot run twice. If there was never an actual run,
 *   interval/calendar-only schedules are due immediately while allowed; cron
 *   schedules are due once today's first matching cron occurrence has passed
 *   while allowed. This gives new rules a catch-up run without firing before
 *   their configured cron time.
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
     * Bounded search for next occurrences: a full Gregorian 400-year cycle
     * (146097 days) covers every possible month/day/weekday alignment,
     * including Feb 29 + a specific weekday and century non-leap gaps (e.g.
     * 2096 -> 2104). Date matching runs at day level before any ZonedDateTime
     * construction, so impossible/rare schedules stay cheap.
     */
    private const val MAX_SEARCH_DAYS = 146_097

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
            if (parsed.ok && parsed.parsed != null) {
                val cron = parsed.parsed
                val validWeekdays = spec.weekdays.all { it in 1..7 }
                if (spec.weekdays.isNotEmpty() && validWeekdays &&
                    !CronExpression.hasPossibleDate(cron, spec.weekdays)
                ) {
                    add("cron day-of-month/day-of-week never intersects configured weekdays")
                }
                if (spec.windows.isNotEmpty()) {
                    val times = cron.hours.flatMap { h -> cron.minutes.map { m -> h * 60 + m } }
                    val anyInWindow = times.any { minute ->
                        spec.windows.any { minute >= it.startMinute && minute < it.endMinute }
                    }
                    if (!anyInWindow) add("cron time never falls inside the configured time windows")
                }
            }
        }
    }

    fun validatePriority(priority: Int): List<String> =
        if (priority !in PRIORITY_MIN..PRIORITY_MAX) {
            listOf("priority must be between $PRIORITY_MIN and $PRIORITY_MAX")
        } else {
            emptyList()
        }

    /**
     * Clamps persisted/corrupt priority values into [PRIORITY_MIN]..[PRIORITY_MAX]
     * for deterministic engine/worker ordering. Validation still reports the
     * out-of-range value through [validatePriority] for form/UI diagnostics.
     */
    fun effectivePriority(priority: Int): Int = priority.coerceIn(PRIORITY_MIN, PRIORITY_MAX)

    /** Human-readable summary for diagnostics/UI preview (never crashes on invalid raw values). */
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
                val rendered = spec.weekdays.sorted().joinToString(", ") { day ->
                    if (day in 1..7) names[day - 1] else "invalid($day)"
                }
                parts += "on $rendered"
            }
        }
        if (spec.windows.isNotEmpty()) {
            fun fmt(minute: Int): String {
                val h = minute / 60
                val m = minute % 60
                return "%02d:%02d".format(h, m)
            }
            parts += "during " + spec.windows.joinToString(", ") { window ->
                val startOk = window.startMinute in 0..1439
                val endOk = window.endMinute in 1..1440
                if (startOk && endOk) {
                    "${fmt(window.startMinute)}-${fmt(window.endMinute)}"
                } else {
                    "invalid(window ${window.startMinute}-${window.endMinute})"
                }
            }
        }
        spec.skipIfRecentMinutes?.let { parts += "skip if ran within $it min" }
        return if (parts.isEmpty()) "always" else parts.joinToString(", ")
    }

    /**
     * Next scheduled instant strictly after [afterMs] when [lastActualRunMs] is
     * null (existing behavior). When [lastActualRunMs] is supplied (UI preview
     * use case), computes the next run time at or after [afterMs] given the
     * last actual run: a future last-run timestamp (clock rollback/corrupt log)
     * is ignored; an already-due schedule returns [afterMs] when the current
     * local weekday/window allows it, otherwise the next actual scheduled
     * occurrence satisfying the weekday/window constraints (for cron+calendar
     * this is the next matching cron occurrence, not merely the window start);
     * and an occurrence still in the future is returned directly. Cron catch-up
     * matches [evaluate]: only today's matching occurrences qualify for a
     * due-now result, so the preview never points at a later window opening
     * before that day's cron occurrence.
     */
    fun nextRun(
        spec: ScheduleSpec,
        afterMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        lastActualRunMs: Long? = null,
    ): Long? {
        if (validate(spec).isNotEmpty()) return null
        if (lastActualRunMs != null) {
            val effectiveLast = lastActualRunMs.takeIf { it <= afterMs }
            if (effectiveLast != null) {
                val cron = spec.cron?.let { CronExpression.parse(it).parsed }
                if (cron != null) {
                    val gapMs = minGapMs(spec)
                    val gapThreshold = if (gapMs > 0) {
                        safeAdd(effectiveLast, gapMs) ?: return null
                    } else {
                        null
                    }
                    val afterExclusive = if (gapMs > 0) null else effectiveLast
                    val dueNow = instantAllowedByCalendar(spec, afterMs, zone) &&
                        latestCronOccurrenceToday(
                            cron = cron,
                            spec = spec,
                            nowMs = afterMs,
                            zone = zone,
                            afterExclusiveMs = afterExclusive,
                            thresholdInclusiveMs = gapThreshold,
                        ) != null
                    if (dueNow) return afterMs
                    val futureThreshold = if (gapThreshold != null && gapThreshold > afterMs) {
                        gapThreshold
                    } else {
                        afterMs
                    }
                    val futureInclusive = gapThreshold != null && gapThreshold > afterMs
                    return nextCronOccurrence(
                        cron = cron,
                        spec = spec,
                        afterMs = futureThreshold,
                        zone = zone,
                        inclusive = futureInclusive,
                    )
                }
                val dueAt = nextAfter(spec, effectiveLast, zone) ?: return null
                if (dueAt > afterMs) return dueAt
                if (instantAllowedByCalendar(spec, afterMs, zone)) return afterMs
                return nextCalendarAllowedAtOrAfter(afterMs, spec, zone)
            }
        }
        return nextAfter(spec, afterMs, zone)
    }

    private fun nextAfter(spec: ScheduleSpec, afterMs: Long, zone: ZoneId): Long? {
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
        // Clock rollback or a corrupt future log timestamp must not stall a
        // schedule until wall-clock catches up: ignore future last-run values
        // for due/skip checks (display can still show the raw log entry).
        val effectiveLastRunMs = lastActualRunMs?.takeIf { it <= nowMs }

        if (cron != null) {
            val gapMs = minGapMs(spec)
            val occurrence = if (effectiveLastRunMs != null) {
                val gapThreshold = if (gapMs > 0) {
                    safeAdd(effectiveLastRunMs, gapMs)
                        ?: return Evaluation(false, Block.IMPOSSIBLE, "schedule has no upcoming run")
                } else {
                    null
                }
                latestCronOccurrenceToday(
                    cron = cron,
                    spec = spec,
                    nowMs = nowMs,
                    zone = zone,
                    afterExclusiveMs = if (gapMs > 0) null else effectiveLastRunMs,
                    thresholdInclusiveMs = gapThreshold,
                )
            } else {
                // Never-run cron rule: the first today occurrence that has
                // already passed acts as the catch-up anchor, but never before
                // that occurrence's own cron time (not merely window opening).
                latestCronOccurrenceToday(cron, spec, nowMs, zone)
            }
            if (occurrence != null) return Evaluation(true)
            if (effectiveLastRunMs != null) {
                val skipMs = spec.skipIfRecentMinutes?.let { it.toLong() * MS_PER_MINUTE }
                if (skipMs != null && nowMs - effectiveLastRunMs < skipMs) {
                    val elapsedMin = (nowMs - effectiveLastRunMs) / MS_PER_MINUTE
                    return Evaluation(
                        false,
                        Block.SKIP_RECENT,
                        "skip-if-recent: last run was ${elapsedMin} min ago (minimum ${spec.skipIfRecentMinutes} min)",
                    )
                }
            }
            if (nextRun(spec, nowMs, zone, effectiveLastRunMs) == null) {
                return Evaluation(false, Block.IMPOSSIBLE, "schedule has no upcoming run")
            }
            return Evaluation(false, Block.CRON_NOT_DUE, "not due yet (waiting for next scheduled time)")
        }

        if (effectiveLastRunMs != null) {
            val next = nextRun(spec, effectiveLastRunMs, zone)
                ?: return Evaluation(false, Block.IMPOSSIBLE, "schedule has no upcoming run")
            if (nowMs >= next) return Evaluation(true)
            val skipMs = spec.skipIfRecentMinutes?.let { it.toLong() * MS_PER_MINUTE }
            if (skipMs != null && nowMs - effectiveLastRunMs < skipMs) {
                val elapsedMin = (nowMs - effectiveLastRunMs) / MS_PER_MINUTE
                return Evaluation(
                    false,
                    Block.SKIP_RECENT,
                    "skip-if-recent: last run was ${elapsedMin} min ago (minimum ${spec.skipIfRecentMinutes} min)",
                )
            }
            return Evaluation(false, Block.INTERVAL_NOT_DUE, "not due yet")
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

    private fun cronTimesOfDay(cron: CronExpression.Parsed, spec: ScheduleSpec): List<Int> =
        buildList {
            for (hour in cron.hours.sorted()) {
                for (minute in cron.minutes.sorted()) {
                    if (timeAllowed(spec, hour, minute)) add(hour * 60 + minute)
                }
            }
        }.sorted()

    /**
     * Latest cron occurrence on the current local date at or before [nowMs]
     * that satisfies the spec's weekday/window filters plus optional cadence
     * bounds. Only today's calendar day participates, so catching up a missed
     * occurrence never fires at a later day's window opening before that day's
     * actual cron time.
     */
    private fun latestCronOccurrenceToday(
        cron: CronExpression.Parsed,
        spec: ScheduleSpec,
        nowMs: Long,
        zone: ZoneId,
        afterExclusiveMs: Long? = null,
        thresholdInclusiveMs: Long? = null,
    ): Long? {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        if (!dayAllowed(spec, cron, today)) return null
        val timesOfDay = cronTimesOfDay(cron, spec)
        if (timesOfDay.isEmpty()) return null
        var latest: Long? = null
        for (minuteOfDay in timesOfDay) {
            val local = today.atTime(minuteOfDay / 60, minuteOfDay % 60)
            val zdt = ZonedDateTime.of(local, zone)
            // Spring-forward gap: local wall time does not exist -> skip.
            if (zdt.toLocalDateTime() != local) continue
            // Fall-back ambiguity: ZonedDateTime.of picks the earlier offset,
            // so repeated wall times occur once.
            val instantMs = zdt.toInstant().toEpochMilli()
            if (instantMs > nowMs) continue
            if (afterExclusiveMs != null && instantMs <= afterExclusiveMs) continue
            if (thresholdInclusiveMs != null && instantMs < thresholdInclusiveMs) continue
            if (latest == null || instantMs > latest) latest = instantMs
        }
        return latest
    }

    private fun nextCronOccurrence(
        cron: CronExpression.Parsed,
        spec: ScheduleSpec,
        afterMs: Long,
        zone: ZoneId,
        inclusive: Boolean,
    ): Long? {
        val timesOfDay = cronTimesOfDay(cron, spec)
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
