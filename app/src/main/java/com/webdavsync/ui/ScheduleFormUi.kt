package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.TimeWindow
import com.webdavsync.sync.CronExpression
import com.webdavsync.sync.ScheduleEvaluator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure, JVM-testable helpers for the flexible schedule form (AUTO-02/UX-07):
 * draft parsing/formatting, validation, spec building, next-run previews,
 * summaries and the pure WorkManager periodic tick mirror. All wall-clock
 * operations take explicit [ZoneId], locale and clock values so tests are
 * deterministic and helpers never read the system clock.
 */
object ScheduleFormUi {

    const val MIN_INTERVAL_MINUTES = ScheduleEvaluator.MIN_INTERVAL_MINUTES
    const val MAX_INTERVAL_MINUTES = ScheduleEvaluator.MAX_INTERVAL_MINUTES
    const val MIN_SKIP_RECENT_MINUTES = ScheduleEvaluator.MIN_SKIP_RECENT_MINUTES
    const val MAX_SKIP_RECENT_MINUTES = ScheduleEvaluator.MAX_SKIP_RECENT_MINUTES
    const val PRIORITY_MIN = ScheduleEvaluator.PRIORITY_MIN
    const val PRIORITY_MAX = ScheduleEvaluator.PRIORITY_MAX
    const val MIN_PERIODIC_INTERVAL_MINUTES = 15
    const val MAX_PERIODIC_INTERVAL_MINUTES = 365 * 24 * 60

    /** ISO day names in display order (1=Mon..7=Sun), locale-independent. */
    val weekdayNames: List<Pair<Int, String>> = listOf(
        1 to "Mon", 2 to "Tue", 3 to "Wed", 4 to "Thu", 5 to "Fri", 6 to "Sat", 7 to "Sun",
    )

    data class TimeWindowDraft(
        val startText: String = "",
        val endText: String = "",
    )

    /**
     * Complete editable schedule state. Data-class equality gives dirty
     * detection for every schedule field (including raw cron whitespace and
     * disabled-draft text kept for re-enabling).
     */
    data class ScheduleDraft(
        val enabled: Boolean = false,
        val intervalText: String = "",
        /** ISO weekdays; empty = every day. */
        val weekdays: Set<Int> = emptySet(),
        val windows: List<TimeWindowDraft> = emptyList(),
        val cronText: String = "",
        val skipRecentText: String = "",
        val priorityText: String = "0",
    ) {
        fun build(): ScheduleBuild = ScheduleFormUi.build(this)

        fun configuredSpecCount(): Int = listOf(
            intervalText.isNotBlank(),
            weekdays.isNotEmpty(),
            windows.isNotEmpty(),
            cronText.isNotBlank(),
            skipRecentText.isNotBlank(),
        ).count { it }
    }

    data class TimeParse(val minute: Int?, val error: String?)

    /**
     * Result of building the schedule form. [spec] is null when the spec is
     * disabled or invalid; [errors] includes per-field messages in stable
     * order. [specErrors] excludes the rule priority so global settings can
     * reuse the same editor without a priority field.
     */
    data class ScheduleBuild(
        val spec: ScheduleSpec?,
        val priority: Int,
        val specErrors: List<String> = emptyList(),
        val intervalError: String? = null,
        val windowErrors: List<String?> = emptyList(),
        val cronError: String? = null,
        val skipRecentError: String? = null,
        val priorityError: String? = null,
        /**
         * True only for a cheap placeholder returned while a non-blank cron
         * expression is being validated off the main thread. Spec is null and
         * cron errors are not yet known; non-cron errors are already populated.
         */
        val cronPending: Boolean = false,
    ) {
        val errors: List<String>
            get() = (
                listOfNotNull(intervalError, cronError, skipRecentError) +
                    windowErrors.filterNotNull() +
                    specErrors +
                    listOfNotNull(priorityError)
                ).distinct()
    }

    fun parseTime(text: String, isEnd: Boolean = false): TimeParse {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return TimeParse(null, "Enter a time as HH:mm (for example 09:00)")
        }
        val match = TIME_PATTERN.matchEntire(trimmed)
            ?: return TimeParse(null, "Use 24-hour HH:mm (for example 09:00)")
        val hour = match.groupValues[1].toIntOrNull()
        val minute = match.groupValues[2].toIntOrNull()
        if (hour == null || minute == null) {
            return TimeParse(null, "Use 24-hour HH:mm (for example 09:00)")
        }
        if (minute !in 0..59) {
            return TimeParse(null, "Minutes must be 00–59")
        }
        if (hour == 24) {
            if (isEnd && minute == 0) return TimeParse(1440, null)
            return TimeParse(null, "Hours must be 00–23" + if (isEnd) " (or 24:00 for end of day)" else "")
        }
        if (hour !in 0..23) {
            return TimeParse(null, "Hours must be 00–23")
        }
        return TimeParse(hour * 60 + minute, null)
    }

    /** Locale-independent 24-hour formatting; 1440 renders as 24:00. */
    fun formatTime(minuteOfDay: Int): String =
        String.format(Locale.US, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)

    fun parseOptionalInt(
        text: String,
        fieldLabel: String,
        min: Int,
        max: Int,
    ): Pair<Int?, String?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null to null
        val value = trimmed.toIntOrNull()
        if (value == null) {
            return null to "$fieldLabel: enter a whole number from $min to $max, or leave blank"
        }
        if (value !in min..max) {
            return null to "$fieldLabel: must be between $min and $max"
        }
        return value to null
    }

    fun fromSpec(spec: ScheduleSpec?, priority: Int = 0): ScheduleDraft {
        if (spec == null) {
            return ScheduleDraft(enabled = false, priorityText = priority.toString())
        }
        return ScheduleDraft(
            enabled = true,
            intervalText = spec.intervalMinutes?.toString() ?: "",
            weekdays = spec.weekdays,
            windows = spec.windows.map { TimeWindowDraft(formatTime(it.startMinute), formatTime(it.endMinute)) },
            cronText = spec.cron ?: "",
            skipRecentText = spec.skipIfRecentMinutes?.toString() ?: "",
            priorityText = priority.toString(),
        )
    }

    /**
     * Builds and validates a [ScheduleSpec] + priority from form text. Cron is
     * trimmed for validation/storage while the draft keeps the raw input.
     */
    fun build(draft: ScheduleDraft): ScheduleBuild = buildInternal(draft, validateCron = true)

    /**
     * Cheap synchronous build used while the full [build] runs off the main
     * thread. Non-cron validation stays immediate; a non-blank cron expression
     * yields [ScheduleBuild.cronPending] instead of parsing/scanning the
     * calendar table on the UI thread.
     */
    fun buildQuick(draft: ScheduleDraft): ScheduleBuild = buildInternal(draft, validateCron = false)

    private fun buildInternal(draft: ScheduleDraft, validateCron: Boolean): ScheduleBuild {
        val specErrors = mutableListOf<String>()
        var intervalError: String? = null
        var cronError: String? = null
        var skipRecentError: String? = null
        val windowErrors = mutableListOf<String?>()
        var parsedInterval: Int? = null
        val parsedWindows = mutableListOf<TimeWindow>()
        var parsedSkip: Int? = null
        var trimmedCron: String? = null
        var specCandidateValid = true
        var cronPending = false

        if (draft.enabled) {
            val interval = parseOptionalInt(
                draft.intervalText,
                "Interval minutes",
                MIN_INTERVAL_MINUTES,
                MAX_INTERVAL_MINUTES,
            )
            parsedInterval = interval.first
            intervalError = interval.second
            if (intervalError != null) specCandidateValid = false

            val badDays = draft.weekdays.filter { it !in 1..7 }.sorted()
            if (badDays.isNotEmpty()) {
                specErrors += "Weekdays: invalid day ${badDays.joinToString(", ")} (use 1=Mon..7=Sun)"
                specCandidateValid = false
            }

            draft.windows.forEachIndexed { index, windowDraft ->
                val start = parseTime(windowDraft.startText, isEnd = false)
                val end = parseTime(windowDraft.endText, isEnd = true)
                val error = when {
                    start.error != null -> "Window ${index + 1} start: ${start.error}"
                    end.error != null -> "Window ${index + 1} end: ${end.error}"
                    start.minute != null && end.minute != null && start.minute >= end.minute ->
                        "Window ${index + 1}: start time must be before end time " +
                            "(same-day windows; split overnight ranges)"
                    else -> null
                }
                windowErrors += error
                if (error != null) {
                    specCandidateValid = false
                } else if (start.minute != null && end.minute != null) {
                    parsedWindows += TimeWindow(start.minute, end.minute)
                }
            }

            val cronRaw = draft.cronText.trim()
            if (cronRaw.isNotEmpty()) {
                if (validateCron) {
                    trimmedCron = cronRaw
                    val cronErrors = CronExpression.validate(cronRaw)
                    if (cronErrors.isNotEmpty()) {
                        cronError = "Cron: ${cronErrors.joinToString("; ")}"
                        specErrors += cronError
                        specCandidateValid = false
                    }
                } else {
                    // Deferred off-main: full build will validate cron and any
                    // cron/weekday/window intersections.
                    cronPending = true
                }
            }

            val skip = parseOptionalInt(
                draft.skipRecentText,
                "Skip if recent",
                MIN_SKIP_RECENT_MINUTES,
                MAX_SKIP_RECENT_MINUTES,
            )
            parsedSkip = skip.first
            skipRecentError = skip.second
            if (skipRecentError != null) specCandidateValid = false
        }

        val priorityText = draft.priorityText.trim()
        val priorityValue = priorityText.toIntOrNull()
        val priorityError: String? = when {
            priorityText.isEmpty() -> "Priority: enter a whole number from $PRIORITY_MIN to $PRIORITY_MAX"
            priorityValue == null -> "Priority: enter a whole number from $PRIORITY_MIN to $PRIORITY_MAX"
            priorityValue !in PRIORITY_MIN..PRIORITY_MAX ->
                "Priority: must be between $PRIORITY_MIN and $PRIORITY_MAX"
            else -> null
        }
        val priority = priorityValue ?: 0

        var spec: ScheduleSpec? = null
        if (draft.enabled && specCandidateValid && !cronPending) {
            val candidate = ScheduleSpec(
                intervalMinutes = parsedInterval,
                weekdays = draft.weekdays,
                windows = parsedWindows,
                cron = trimmedCron,
                skipIfRecentMinutes = parsedSkip,
            )
            val crossErrors = ScheduleEvaluator.validate(candidate)
                .filterNot { error ->
                    error.startsWith("intervalMinutes") && intervalError != null ||
                        error.startsWith("weekdays") && specErrors.any { it.startsWith("Weekdays") } ||
                        error.startsWith("skipIfRecentMinutes") && skipRecentError != null ||
                        error.startsWith("Cron") && cronError != null
                }
            if (crossErrors.isNotEmpty()) {
                val cronOnly = crossErrors.all {
                    it.startsWith("cron ") || it.startsWith("cron")
                }
                if (cronOnly) {
                    val message = "Cron: ${crossErrors.joinToString("; ")}"
                    cronError = cronError ?: message
                    if (cronError == message) {
                        specErrors += message
                    } else {
                        specErrors += crossErrors
                    }
                } else {
                    specErrors += crossErrors
                }
            } else if (windowErrors.all { it == null }) {
                spec = candidate
            }
        }

        return ScheduleBuild(
            spec = spec,
            priority = priority,
            specErrors = specErrors.distinct(),
            intervalError = intervalError,
            windowErrors = windowErrors,
            cronError = cronError,
            skipRecentError = skipRecentError,
            priorityError = priorityError,
            cronPending = draft.enabled && cronPending,
        )
    }

    /** Human-readable description of a cron expression; null when invalid/blank. */
    fun cronDescription(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val parsed = CronExpression.parse(trimmed)
        if (!parsed.ok || parsed.parsed == null) return null
        val cron = parsed.parsed
        val minutes = cron.minutes.sorted()
        val hours = cron.hours.sorted()
        val timeText = when {
            hours.size == 24 && minutes.size == 1 ->
                "Every hour at :${String.format(Locale.US, "%02d", minutes.single())}"
            hours.size == 24 && minutes.size == 60 -> "Every minute"
            else -> {
                val times = hours.flatMap { h -> minutes.map { m -> h * 60 + m } }.sorted()
                if (times.size <= 8) {
                    "At " + times.joinToString(", ") { formatTime(it) }
                } else {
                    "At ${minutes.size} minute value${if (minutes.size == 1) "" else "s"} " +
                        "in ${hours.size} hour${if (hours.size == 1) "" else "s"}"
                }
            }
        }
        val parts = mutableListOf(timeText)
        if (cron.months != (1..12).toSet()) {
            parts += "in month${if (cron.months.size == 1) "" else "s"} ${cron.months.sorted().joinToString(", ")}"
        }
        val domText = if (cron.domRestricted) "day ${cron.daysOfMonth.sorted().joinToString(", ")}" else null
        val dowText = if (cron.dowRestricted) {
            val isoDays = cron.daysOfWeek.map { if (it == 0) 7 else it }.toSortedSet()
            formatWeekdaySet(isoDays)
        } else {
            null
        }
        when {
            // Vixie star-flag semantics: both explicit = OR, otherwise AND.
            domText != null && dowText != null -> parts += "on $domText or $dowText"
            domText != null -> parts += "on $domText"
            dowText != null -> parts += "on $dowText"
        }
        return parts.joinToString(" ")
    }

    /**
     * Deterministic next-run preview starting at [nowMs] in [zone]. Uses
     * [ScheduleEvaluator.nextRun] with the last actual run so cadence matches
     * the evaluator; returns at most [count] strictly increasing instants.
     * Calendar-only specs (no cron/interval/skip) allow any instant inside
     * their weekday/window constraints, so they preview a single next allowed
     * instant instead of synthesizing duplicate millisecond-spaced entries.
     */
    fun previewRuns(
        spec: ScheduleSpec,
        nowMs: Long,
        zone: ZoneId,
        lastActualRunMs: Long? = null,
        count: Int = 3,
    ): List<Long> {
        if (count <= 0 || ScheduleEvaluator.validate(spec).isNotEmpty()) return emptyList()
        val cronBlank = spec.cron.isNullOrBlank()
        if (cronBlank && spec.intervalMinutes == null && spec.skipIfRecentMinutes == null) {
            val next = ScheduleEvaluator.nextRun(spec, nowMs, zone) ?: return emptyList()
            return listOf(next)
        }
        val result = mutableListOf<Long>()
        var after = nowMs
        var last = lastActualRunMs
        repeat(count) {
            val next = ScheduleEvaluator.nextRun(spec, after, zone, last) ?: return result
            if (result.isNotEmpty() && next <= result.last()) {
                // Keep strictly increasing even if the evaluator returns the
                // current eligible instant for the first preview entry.
                after = result.last() + 1L
                last = result.last()
                val retry = ScheduleEvaluator.nextRun(spec, after, zone, last) ?: return result
                if (retry <= result.last()) return result
                result += retry
            } else {
                result += next
            }
            after = result.last()
            last = result.last()
        }
        return result
    }

    fun formatRunDateTime(epochMs: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
        DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", locale)
            .format(Instant.ofEpochMilli(epochMs).atZone(zone))

    fun formatRunTime(epochMs: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
        DateTimeFormatter.ofPattern("HH:mm", locale)
            .format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** Preview labels for the next [count] runs (empty when invalid). */
    fun previewRunLabels(
        spec: ScheduleSpec,
        nowMs: Long,
        zone: ZoneId,
        lastActualRunMs: Long? = null,
        count: Int = 3,
        locale: Locale = Locale.getDefault(),
    ): List<String> = previewRuns(spec, nowMs, zone, lastActualRunMs, count)
        .map { formatRunDateTime(it, zone, locale) }

    // ---- summaries/formatting ---------------------------------------------

    fun legacySummary(scheduleHours: Int): String =
        if (scheduleHours <= 0) "Manual only" else "Every $scheduleHours h"

    /** Compact locale-independent weekday label in ISO order (Mon..Sun). */
    fun formatWeekdaySet(isoDays: Set<Int>): String {
        val days = isoDays.filter { it in 1..7 }.toSortedSet()
        if (days.isEmpty() || days.size == 7) return "Every day"
        val groups = mutableListOf<Pair<Int, Int>>()
        for (day in days) {
            val last = groups.lastOrNull()
            if (last != null && day == last.second + 1) {
                groups[groups.lastIndex] = last.first to day
            } else {
                groups += day to day
            }
        }
        return groups.joinToString(", ") { (start, end) ->
            val startName = weekdayNames[start - 1].second
            val endName = weekdayNames[end - 1].second
            if (start == end) startName else "$startName–$endName"
        }
    }

    fun formatWindows(windows: List<TimeWindow>): String =
        windows.sortedWith(compareBy<TimeWindow> { it.startMinute }.thenBy { it.endMinute })
            .joinToString(", ") { window ->
                if (window.startMinute !in 0..1439 || window.endMinute !in 1..1440) {
                    "invalid(window ${window.startMinute}-${window.endMinute})"
                } else {
                    "${formatTime(window.startMinute)}–${formatTime(window.endMinute)}"
                }
            }

    fun formatPriority(priority: Int): String = if (priority == 0) "" else "Priority $priority"

    private fun intervalAmount(minutes: Int): String =
        if (minutes > 0 && minutes % 60 == 0) "${minutes / 60} h" else "$minutes min"

    /** Concise schedule summary for a non-null spec. */
    fun describeSpec(spec: ScheduleSpec): String {
        val parts = mutableListOf<String>()
        val cron = spec.cron?.trim()
        if (!cron.isNullOrEmpty()) parts += "Cron $cron"
        spec.intervalMinutes?.let { minutes ->
            parts += if (!cron.isNullOrEmpty()) {
                "interval ≥ ${intervalAmount(minutes)}"
            } else {
                "Every ${intervalAmount(minutes)}"
            }
        }
        val calendarParts = mutableListOf<String>()
        if (spec.weekdays.isNotEmpty()) {
            val label = formatWeekdaySet(spec.weekdays)
            if (label != "Every day") calendarParts += label
        }
        if (spec.windows.isNotEmpty()) {
            calendarParts += formatWindows(spec.windows)
        }
        if (calendarParts.isNotEmpty()) {
            parts += if (parts.isEmpty()) calendarParts.joinToString(" ") else calendarParts.joinToString(" · ")
        }
        spec.skipIfRecentMinutes?.let { parts += "Skip if run within $it min" }
        return if (parts.isEmpty()) "Any time" else parts.joinToString(" · ")
    }

    /**
     * Summary for a spec-or-legacy scope: spec wins when non-null; otherwise
     * legacy hours (0 = manual only). Priority is appended when non-zero.
     */
    fun summary(spec: ScheduleSpec?, legacyHours: Int, priority: Int = 0): String {
        val base = if (spec != null) describeSpec(spec) else legacySummary(legacyHours)
        val priorityLabel = formatPriority(priority)
        return if (priorityLabel.isEmpty()) base else "$base · $priorityLabel"
    }

    /**
     * Effective schedule summary for a rule using the same scope precedence as
     * [com.webdavsync.sync.RuleConditions]: per-folder rules use their own
     * spec/hours; global rules use the app settings spec/hours.
     */
    fun effectiveScheduleSummary(rule: FolderRule, settings: AppSettings): String {
        val spec = if (rule.perFolderConditions) rule.scheduleSpec else settings.scheduleSpec
        val hours = if (rule.perFolderConditions) rule.scheduleHours else settings.scheduleHours
        val base = if (spec != null) describeSpec(spec) else legacySummary(hours)
        val prefixed = if (!rule.perFolderConditions && (spec != null || hours > 0)) {
            "App schedule: $base"
        } else {
            base
        }
        val priority = formatPriority(rule.priority)
        return if (priority.isEmpty()) prefixed else "$prefixed · $priority"
    }

    /** Global settings summary (Settings review + Home overview). */
    fun globalScheduleSummary(settings: AppSettings): String =
        if (settings.scheduleSpec != null) describeSpec(settings.scheduleSpec)
        else legacySummary(settings.scheduleHours)

    // ---- pure WorkManager tick mirror -------------------------------------

    /**
     * Mirrors `SyncScheduler.plan(...).intervalMinutes` without Android
     * imports. Returns null when no periodic work is scheduled (manual only).
     * Sources and rules match the worker plan exactly:
     * - global settings: scheduleSpec (validated) or legacy scheduleHours > 0;
     * - enabled rules with perFolderConditions: rule spec (validated) or
     *   legacy scheduleHours > 0;
     * - invalid scheduleSpec is not scheduled;
     * - legacy hours N -> N*60 clamped to 15..MAX;
     * - spec with any calendar restriction (cron/weekdays/windows) -> 15 min;
     * - interval-only spec -> intervalMinutes clamped to 15..MAX;
     * - empty/other spec -> 15 min;
     * - minimum across active sources, clamped to >= 15.
     */
    fun workerTickMinutes(settings: AppSettings, rules: List<FolderRule>): Int? {
        val sources = mutableListOf<Int>()
        val globalSpec = settings.scheduleSpec
        val globalScheduled = if (globalSpec != null) {
            ScheduleEvaluator.validate(globalSpec).isEmpty()
        } else {
            settings.scheduleHours > 0
        }
        if (globalScheduled) {
            sources += sourceIntervalMinutes(settings.scheduleHours, globalSpec)
        }
        rules.filter { it.enabled && it.perFolderConditions }.forEach { rule ->
            val spec = rule.scheduleSpec
            val scheduled = if (spec != null) {
                ScheduleEvaluator.validate(spec).isEmpty()
            } else {
                rule.scheduleHours > 0
            }
            if (scheduled) {
                sources += sourceIntervalMinutes(rule.scheduleHours, spec)
            }
        }
        if (sources.isEmpty()) return null
        return sources.minOf { it }.coerceAtLeast(MIN_PERIODIC_INTERVAL_MINUTES)
    }

    fun workerTickLabel(tickMinutes: Int?): String =
        if (tickMinutes == null) "Manual only" else "Every ${formatTick(tickMinutes)}"

    /** Formats a periodic tick; shows minutes when shorter than an hour. */
    fun formatTick(minutes: Int): String {
        if (minutes < 60) return "$minutes min"
        val hours = minutes / 60
        val rem = minutes % 60
        return when {
            rem == 0 -> "$hours h"
            else -> "$hours h $rem min"
        }
    }

    private fun sourceIntervalMinutes(scheduleHours: Int, spec: ScheduleSpec?): Int {
        if (spec == null) {
            val minutes = scheduleHours.coerceAtLeast(0).toLong() * 60L
            return minutes.coerceIn(
                MIN_PERIODIC_INTERVAL_MINUTES.toLong(),
                MAX_PERIODIC_INTERVAL_MINUTES.toLong(),
            ).toInt()
        }
        if (!spec.cron.isNullOrBlank() || spec.weekdays.isNotEmpty() || spec.windows.isNotEmpty()) {
            return MIN_PERIODIC_INTERVAL_MINUTES
        }
        spec.intervalMinutes?.let {
            return it.coerceIn(MIN_PERIODIC_INTERVAL_MINUTES, MAX_PERIODIC_INTERVAL_MINUTES)
        }
        return MIN_PERIODIC_INTERVAL_MINUTES
    }

    // ---- legacy/advanced precedence + saveable draft codec -----------------

    /** Legacy simple schedule chips/rows are editable only when advanced is off. */
    fun legacyControlsEnabled(advancedEnabled: Boolean): Boolean = !advancedEnabled

    /** Inline note shown while the advanced schedule overrides the simple one. */
    fun legacyOverrideNote(advancedEnabled: Boolean, legacyLabel: String): String? =
        if (!advancedEnabled) {
            null
        } else {
            "Advanced schedule overrides the simple schedule. " +
                "The simple selection ($legacyLabel) is kept if you turn advanced off."
        }

    private const val DRAFT_WINDOW_ROW_SEP = '\u001f'
    private const val DRAFT_WINDOW_FIELD_SEP = '\u001e'

    private fun escapeDraftField(text: String): String = buildString {
        for (ch in text) {
            when (ch) {
                '\\' -> append("\\\\")
                DRAFT_WINDOW_ROW_SEP -> append("\\f")
                DRAFT_WINDOW_FIELD_SEP -> append("\\e")
                else -> append(ch)
            }
        }
    }

    private fun unescapeDraftField(text: String): String = buildString {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (ch == '\\' && index + 1 < text.length) {
                when (text[index + 1]) {
                    '\\' -> append('\\')
                    'f' -> append(DRAFT_WINDOW_ROW_SEP)
                    'e' -> append(DRAFT_WINDOW_FIELD_SEP)
                    else -> {
                        append(ch)
                        append(text[index + 1])
                    }
                }
                index += 2
            } else {
                append(ch)
                index++
            }
        }
    }

    /**
     * Saveable-state encoder for [ScheduleDraft]. Window fields are escaped so
     * delimiter characters typed into a window field round-trip losslessly.
     */
    fun encodeDraft(draft: ScheduleDraft): List<Any> = listOf(
        draft.enabled,
        draft.intervalText,
        draft.weekdays.sorted().joinToString(","),
        draft.windows.joinToString(DRAFT_WINDOW_ROW_SEP.toString()) { window ->
            escapeDraftField(window.startText) + DRAFT_WINDOW_FIELD_SEP +
                escapeDraftField(window.endText)
        },
        draft.cronText,
        draft.skipRecentText,
        draft.priorityText,
    )

    fun decodeDraft(saved: List<Any>): ScheduleDraft {
        val windowsRaw = saved.getOrElse(3) { "" } as? String ?: ""
        return ScheduleDraft(
            enabled = saved.getOrElse(0) { false } as? Boolean ?: false,
            intervalText = saved.getOrElse(1) { "" } as? String ?: "",
            weekdays = ((saved.getOrElse(2) { "" } as? String) ?: "")
                .split(',')
                .mapNotNull { it.trim().toIntOrNull() }
                .toSet(),
            windows = if (windowsRaw.isEmpty()) {
                emptyList()
            } else {
                windowsRaw.split(DRAFT_WINDOW_ROW_SEP).map { row ->
                    val separator = row.indexOf(DRAFT_WINDOW_FIELD_SEP)
                    if (separator < 0) {
                        TimeWindowDraft(unescapeDraftField(row), "")
                    } else {
                        TimeWindowDraft(
                            unescapeDraftField(row.substring(0, separator)),
                            unescapeDraftField(row.substring(separator + 1)),
                        )
                    }
                }
            },
            cronText = saved.getOrElse(4) { "" } as? String ?: "",
            skipRecentText = saved.getOrElse(5) { "" } as? String ?: "",
            priorityText = saved.getOrElse(6) { "0" } as? String ?: "0",
        )
    }

    private val TIME_PATTERN = Regex("""^(\d{1,2}):(\d{2})$""")
}
