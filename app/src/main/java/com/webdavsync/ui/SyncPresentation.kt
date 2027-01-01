package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.ScheduleEvaluator
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferDiagnostics
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One text health state per folder rule (never colour-only). */
enum class SyncHealth(val label: String) {
    NEEDS_REVIEW("Needs review"),
    SYNCING("Syncing"),
    DISABLED("Disabled"),
    NO_RUN("Not synced yet"),
    CLEAN("Last run clean"),
}

/** Pure presentation helpers for per-rule health and activity (unit-testable). */
object SyncPresentation {

    /**
     * Latest log entry matching [predicate] by timestamp. Ties prefer the
     * later-appended entry (stable with legacy logs whose timestamps tie).
     */
    fun latestLogWhere(
        logs: List<SyncLogEntry>,
        predicate: (SyncLogEntry) -> Boolean,
    ): SyncLogEntry? =
        logs.withIndex()
            .filter { predicate(it.value) }
            .maxWithOrNull(
                compareBy<IndexedValue<SyncLogEntry>> { it.value.timestampEpochMs }
                    .thenBy { it.index },
            )
            ?.value

    /** Latest log entry overall by timestamp (later-index tie-break). */
    fun latestLog(logs: List<SyncLogEntry>): SyncLogEntry? = latestLogWhere(logs) { true }

    /**
     * Latest log entry that belongs to [ruleId] by timestamp (legacy entries
     * without ruleId are ignored). Uses the same ordering (max timestamp,
     * later-index tie-break) as [RuleConditions.latestRunByRule], which
     * ignores DEFERRED entries for scheduling; presentation still shows the
     * latest DEFERRED status for health/inspector.
     */
    fun latestLogForRule(logs: List<SyncLogEntry>, ruleId: String): SyncLogEntry? =
        latestLogWhere(logs) { it.ruleId == ruleId }

    /** All logs newest-first by timestamp (later-index tie-break). */
    fun newestFirst(logs: List<SyncLogEntry>): List<SyncLogEntry> =
        logs.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<SyncLogEntry>> { it.value.timestampEpochMs }
                    .thenByDescending { it.index },
            )
            .map { it.value }

    /** Newest [max] logs by timestamp, newest first. */
    fun latestLogs(logs: List<SyncLogEntry>, max: Int): List<SyncLogEntry> =
        newestFirst(logs).take(max)

    fun health(rule: FolderRule, lastRun: SyncLogEntry?, busy: Boolean): SyncHealth = when {
        !rule.enabled -> SyncHealth.DISABLED
        busy -> SyncHealth.SYNCING
        lastRun == null -> SyncHealth.NO_RUN
        lastRun.outcome != LogOutcome.SUCCESS -> SyncHealth.NEEDS_REVIEW
        else -> SyncHealth.CLEAN
    }

    fun healthLastRun(rule: FolderRule, logs: List<SyncLogEntry>, busy: Boolean): Pair<SyncHealth, SyncLogEntry?> {
        val last = latestLogForRule(logs, rule.id)
        return health(rule, last, busy) to last
    }

    /**
     * Rules whose latest run needs attention (errors/conflicts) or whose
     * effective schedule is invalid (when [settings] is supplied).
     */
    fun rulesNeedingReview(
        rules: List<FolderRule>,
        logs: List<SyncLogEntry>,
        settings: AppSettings? = null,
    ): List<FolderRule> =
        rules.filter { rule ->
            rule.enabled && (
                latestLogForRule(logs, rule.id)?.outcome?.let { it != LogOutcome.SUCCESS } == true ||
                    (settings != null && ruleScheduleErrors(rule, settings).isNotEmpty())
                )
        }

    /** One-line dashboard summary: "Ready" / "Needs review: N" / "All rules are off". */
    fun dashboardHeadline(
        profiles: Int,
        rules: List<FolderRule>,
        logs: List<SyncLogEntry>,
        busy: Boolean,
        settings: AppSettings? = null,
    ): String {
        if (profiles == 0) return "Add a server to get started"
        if (rules.isEmpty()) return "Add a folder to sync"
        if (rules.none { it.enabled }) return "All folder rules are off"
        if (busy) return "Syncing…"
        val needsReview = rulesNeedingReview(rules, logs, settings)
        if (needsReview.isNotEmpty()) return "Needs review: ${needsReview.size} folder${if (needsReview.size == 1) "" else "s"}"
        return "Ready to sync"
    }

    /** "3 min ago" / "2 h ago" / "Yesterday" / date, for compact supporting lines. */
    fun relativeTime(nowMs: Long, thenMs: Long): String {
        val diff = nowMs - thenMs
        if (diff < 0) return "just now"
        val minutes = diff / 60_000
        val hours = diff / 3_600_000
        val days = diff / 86_400_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            hours < 24 -> "$hours h ago"
            days == 1L -> "yesterday"
            days < 7 -> "$days days ago"
            else -> java.text.SimpleDateFormat("dd MMM yyyy", java.util.Locale.getDefault())
                .format(java.util.Date(thenMs))
        }
    }

    /**
     * SYNC-01 hash-progress label for UI/notifications when the progressive
     * local hash baseline/cache phase is active; null outside that phase.
     * Never exposes file paths or cached hashes.
     */
    fun hashingProgressLabel(snapshot: SyncProgressSnapshot): String? {
        if (!snapshot.hashing) return null
        val total = snapshot.hashFilesTotal?.coerceAtLeast(0)
        val done = (snapshot.hashFilesCompleted ?: 0).coerceAtLeast(0).let { value ->
            if (total != null) value.coerceIn(0, total) else value
        }
        return if (total != null) {
            "Hashing local files $done/$total…"
        } else {
            "Hashing local files…"
        }
    }

    /** Human-readable byte sizes (binary units, one decimal for >= 1 KiB). */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "unknown"
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024.0
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (value >= 100) String.format(java.util.Locale.US, "%.0f %s", value, units[unit])
        else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }

    /** Counts per outcome for the Logs filter chips. */
    data class OutcomeCounts(
        val all: Int,
        val success: Int,
        val conflicts: Int,
        val errors: Int,
        val deferred: Int = 0,
    ) {
        val issues: Int get() = conflicts + errors + deferred
    }

    fun outcomeCounts(logs: List<SyncLogEntry>): OutcomeCounts = OutcomeCounts(
        all = logs.size,
        success = logs.count { it.outcome == LogOutcome.SUCCESS },
        conflicts = logs.count { it.outcome == LogOutcome.CONFLICTS },
        errors = logs.count { it.outcome == LogOutcome.ERROR },
        deferred = logs.count { it.outcome == LogOutcome.DEFERRED },
    )

    enum class LogFilter(val label: String) {
        ALL("All"), ISSUES("Issues"), FAILED("Failed"), CONFLICTS("Conflicts"), SUCCESS("Success"),
    }

    /** Newest non-clean entries first (for the attention strip), capped at [max]. */
    fun attentionLogs(logs: List<SyncLogEntry>, max: Int = 3): List<SyncLogEntry> =
        newestFirst(logs.filter { it.outcome != LogOutcome.SUCCESS }).take(max)

    data class LogDay(val key: String, val label: String, val logs: List<SyncLogEntry>)

    /**
     * Groups logs into calendar days (local time), newest day first and each
     * day's entries newest first. Labels: "Today", "Yesterday" or "dd MMM yyyy".
     */
    fun groupLogsByDay(
        logs: List<SyncLogEntry>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): List<LogDay> {
        if (logs.isEmpty()) return emptyList()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val formatter = DateTimeFormatter.ofPattern("dd MMM yyyy", locale)
        return newestFirst(logs)
            .groupBy { Instant.ofEpochMilli(it.timestampEpochMs).atZone(zone).toLocalDate() }
            .entries
            .sortedByDescending { it.key }
            .map { (date, entries) ->
                val label = when (date) {
                    today -> "Today"
                    today.minusDays(1) -> "Yesterday"
                    else -> date.format(formatter)
                }
                LogDay(date.toString(), label, entries)
            }
    }

    fun filterLogs(logs: List<SyncLogEntry>, filter: LogFilter, query: String): List<SyncLogEntry> {
        val q = query.trim().lowercase()
        return logs.filter { log ->
            val matchesFilter = when (filter) {
                LogFilter.ALL -> true
                LogFilter.ISSUES -> log.outcome != LogOutcome.SUCCESS
                LogFilter.FAILED -> log.outcome == LogOutcome.ERROR
                LogFilter.CONFLICTS -> log.outcome == LogOutcome.CONFLICTS
                LogFilter.SUCCESS -> log.outcome == LogOutcome.SUCCESS
            }
            val matchesQuery = q.isEmpty() || log.title.lowercase().contains(q) || log.message.lowercase().contains(q)
            matchesFilter && matchesQuery
        }
    }

    // ---- RULE-06 rule health dashboard helpers -----------------------------

    data class TrackedTotals(val files: Int, val bytes: Long)

    data class RuleHealthSummary(
        val health: SyncHealth,
        val lastRunAtEpochMs: Long?,
        val lastOutcome: String?,
        val statusLabel: String,
        val conflictCount: Int,
        val nextRunLabel: String,
        val nextRunAtEpochMs: Long?,
        val trackedFiles: Int,
        val trackedBytes: Long,
        /** Latest log timestamp excluding DEFERRED and future entries (cadence source). */
        val lastActualRunAtEpochMs: Long? = null,
        /** Concise effective schedule summary (spec or legacy, plus priority). */
        val scheduleSummary: String = "",
        /** Neutral schedule-only status (conditions not evaluated; see [scheduleReason]). */
        val scheduleStatus: RuleConditions.Status? = null,
        /** Why the rule is not schedule-eligible right now (null when eligible). */
        val scheduleReason: String? = null,
        /** Effective schedule validation error(s), if any. */
        val scheduleError: String? = null,
        /** Effective periodic WorkManager tick in minutes (null = manual only). */
        val workerTickMinutes: Int? = null,
    )

    /** Effective legacy interval for a rule: per-folder override when enabled, else app-wide. */
    fun effectiveScheduleHours(rule: FolderRule, appScheduleHours: Int): Int =
        if (rule.perFolderConditions) rule.scheduleHours else appScheduleHours

    /**
     * Legacy hours-only helper kept for compatibility. Prefer
     * [workerTickMinutes] / [ScheduleFormUi.workerTickMinutes], which mirror
     * `SyncScheduler.plan` including flexible specs and 15-minute ticks.
     */
    fun workerIntervalHours(settings: AppSettings, rules: List<FolderRule>): Int {
        val intervals = buildList {
            if (settings.scheduleHours > 0) add(settings.scheduleHours)
            rules.filter { it.enabled && it.perFolderConditions && it.scheduleHours > 0 }
                .forEach { add(it.scheduleHours) }
        }
        return intervals.minOrNull() ?: 0
    }

    /** Accurate periodic WorkManager tick in minutes (null = manual only). */
    fun workerTickMinutes(settings: AppSettings, rules: List<FolderRule>): Int? =
        ScheduleFormUi.workerTickMinutes(settings, rules)

    /** Effective schedule validation errors for a rule (empty when none/legacy). */
    fun ruleScheduleErrors(rule: FolderRule, settings: AppSettings): List<String> {
        val spec = RuleConditions.effective(rule, settings).scheduleSpec
        return spec?.let { ScheduleEvaluator.validate(it) }.orEmpty()
    }

    /**
     * Latest actual (non-DEFERRED, non-future) log entry for [ruleId].
     * Mirrors `RuleConditions.latestRunByRule(logs, nowMs)` for cadence while
     * keeping the later-index tie-break used by presentation helpers.
     */
    fun latestActualRunForRule(logs: List<SyncLogEntry>, ruleId: String, nowMs: Long): SyncLogEntry? =
        latestLogWhere(logs) {
            it.ruleId == ruleId && it.outcome != LogOutcome.DEFERRED && it.timestampEpochMs <= nowMs
        }

    /**
     * Optimistic device snapshot used to derive schedule-only status/reason
     * without pretending to know real network/battery state. Network and
     * charging gates are satisfied; schedule/manual/invalid/skip states remain
     * accurate.
     */
    private fun neutralNetworkSnapshot(rule: FolderRule, settings: AppSettings): RuleConditions.NetworkSnapshot {
        val eff = RuleConditions.effective(rule, settings)
        return RuleConditions.NetworkSnapshot(
            connected = true,
            unmetered = true,
            wifiName = eff.allowedWifiNames.firstOrNull(),
            roaming = false,
            ethernet = false,
            vpn = false,
            metered = false,
            usb = false,
            networkSpeedKbps = null,
            powerSave = false,
            thermalStatus = 0,
        )
    }

    /** Schedule-only status for a rule using actual run history (conditions neutralized). */
    fun scheduleStatus(
        rule: FolderRule,
        settings: AppSettings,
        logs: List<SyncLogEntry>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): RuleConditions.Status {
        val actual = latestActualRunForRule(logs, rule.id, nowMs)?.timestampEpochMs
        return RuleConditions.status(
            rule = rule,
            settings = settings,
            lastRunAtMs = actual,
            nowMs = nowMs,
            batteryPercent = 100,
            charging = true,
            network = neutralNetworkSnapshot(rule, settings),
            zone = zone,
        )
    }

    /**
     * Active (non-tombstone) synced files, optionally for one rule, with
     * local plaintext-size bytes. A known local size (>= 0, including real
     * 0-byte files) always wins. Unknown local sizes (< 0) fall back to remote
     * size only when it is meaningful plaintext (unencrypted or no matching
     * rule supplied); for encrypted rules the remote size is ciphertext so it
     * is not counted and the file contributes 0 bytes (remaining
     * approximation). When [rules] are supplied, records hidden by the rule's
     * path or metadata filters (e.g. inert filtered-out records) are skipped
     * using the same [FileFilter] side semantics as the engine.
     */
    fun trackedTotals(
        syncedFiles: List<SyncedFileRecord>,
        ruleId: String? = null,
        rules: List<FolderRule> = emptyList(),
    ): TrackedTotals {
        val rulesById = if (rules.isEmpty()) emptyMap() else rules.associateBy { it.id }
        val filtersById = rulesById.mapValues { (_, rule) -> FileFilter.fromRule(rule) }
        var files = 0
        var bytes = 0L
        for (record in syncedFiles) {
            if (record.tombstone) continue
            if (ruleId != null && record.ruleId != ruleId) continue
            val rule = rulesById[record.ruleId]
            if (rule != null) {
                val filter = filtersById.getValue(record.ruleId)
                if (!filter.matchesPath(record.relativePath)) continue
                if (filter.hasMetadataFilter) {
                    val visible = filter.matchesMetadataForSides(
                        encrypted = rule.encryptionEnabled,
                        hasLocal = true,
                        localSizeBytes = record.localSize,
                        localModifiedMs = record.localModified,
                        hasRemote = !rule.encryptionEnabled,
                        remoteSizeBytes = record.remoteSize,
                        remoteModifiedMs = record.remoteModified,
                    )
                    if (!visible) continue
                }
            }
            files++
            val size = when {
                record.localSize >= 0L -> record.localSize
                rule?.encryptionEnabled == true -> 0L
                else -> record.remoteSize.coerceAtLeast(0L)
            }
            bytes += size.coerceAtLeast(0L)
        }
        return TrackedTotals(files, bytes)
    }

    /** Text status for a log outcome (never colour-only). */
    fun outcomeStatus(outcome: String?): String = when (outcome) {
        null -> "No runs"
        LogOutcome.SUCCESS -> "Clean"
        LogOutcome.CONFLICTS -> "Conflict"
        LogOutcome.DEFERRED -> "Deferred"
        LogOutcome.ERROR -> "Error"
        else -> "Other"
    }

    /**
     * Approximate next-run wording using actual backend scheduling semantics:
     * - Disabled rules are disabled; manual-only scope/schedule returns
     *   "Manual only".
     * - A non-null effective [scheduleSpec] is validated with
     *   [ScheduleEvaluator.validate] (invalid -> error label) and evaluated /
     *   previewed with [ScheduleEvaluator.evaluate]/[ScheduleEvaluator.nextRun]
     *   in [zone], using the last actual (non-DEFERRED, non-future) run.
     * - Legacy [scheduleHours] applies to both per-folder and global scope from
     *   the last actual non-DEFERRED run; no log means eligible now (never a
     *   stale "after first run" claim).
     * - Labels are minute-precision estimates because WorkManager/Doze may
     *   delay execution until the next periodic check; callers display the
     *   separate `workerTickMinutes` plan for that check cadence.
     * - Date/time is formatted in [locale]/[zone].
     */
    fun nextRunExpectation(
        nowMs: Long,
        lastActualRunMs: Long?,
        scheduleHours: Int,
        enabled: Boolean,
        scheduleSpec: ScheduleSpec? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): Pair<String, Long?> {
        if (!enabled) return "Disabled" to null
        val effectiveLast = lastActualRunMs?.takeIf { it <= nowMs }
        if (scheduleSpec != null) {
            val errors = ScheduleEvaluator.validate(scheduleSpec)
            if (errors.isNotEmpty()) return "Invalid schedule: ${errors.first()}" to null
            val evaluation = ScheduleEvaluator.evaluate(scheduleSpec, nowMs, effectiveLast, zone)
            if (evaluation.due) {
                return if (effectiveLast == null) {
                    "Eligible now (next background run)" to null
                } else {
                    "Due now (next background run)" to nowMs
                }
            }
            if (evaluation.block == ScheduleEvaluator.Block.INVALID ||
                evaluation.block == ScheduleEvaluator.Block.IMPOSSIBLE
            ) {
                return "Schedule has no upcoming run" to null
            }
            val next = ScheduleEvaluator.nextRun(scheduleSpec, nowMs, zone, effectiveLast)
                ?: return "Schedule has no upcoming run" to null
            return formatNextRunLabel(next, nowMs, zone, locale) to next
        }
        if (scheduleHours <= 0) return "Manual only" to null
        if (effectiveLast == null) {
            // RuleConditions.status returns ELIGIBLE when a scheduled rule has
            // no prior actual log (manual runs bypass conditions and count).
            return "Eligible now (next background run)" to null
        }
        val next = effectiveLast + scheduleHours * 3_600_000L
        if (next <= nowMs) {
            val label = if (nowMs - next <= 60_000L) {
                "Due now (next background run)"
            } else {
                "Overdue — eligible at next background run"
            }
            return label to next
        }
        return formatNextRunLabel(next, nowMs, zone, locale) to next
    }

    private fun formatNextRunLabel(
        nextMs: Long,
        nowMs: Long,
        zone: ZoneId,
        locale: Locale,
    ): String {
        if (nextMs <= nowMs) return "Due now (next background run)"
        val diff = nextMs - nowMs
        val minutes = diff / 60_000L
        val hours = diff / 3_600_000L
        val days = diff / 86_400_000L
        val time = ScheduleFormUi.formatRunTime(nextMs, zone, locale)
        return when {
            minutes < 60L -> "in about ${minutes.coerceAtLeast(1)} min (approx. $time)"
            hours < 24L -> "in about $hours h (approx. $time)"
            days == 1L -> "in about 1 day (approx. ${ScheduleFormUi.formatRunDateTime(nextMs, zone, locale)})"
            days < 7L -> "in about $days days (approx. ${ScheduleFormUi.formatRunDateTime(nextMs, zone, locale)})"
            else -> "around ${ScheduleFormUi.formatRunDateTime(nextMs, zone, locale)} (approx.)"
        }
    }

    /** First non-blank trimmed line of a log message (null when absent/blank). */
    fun firstNonBlankLine(message: String?): String? =
        message?.lineSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }

    // ---- SEC-04 log display redaction helpers -----------------------------

    /**
     * Redacts log entries for display using an already-built state-derived
     * [SecurityUi.RedactionUiContext] (preferred in composables/lists so the
     * dictionaries are built once). Placeholders are stable/idempotent.
     */
    fun redactLogsForDisplay(
        logs: List<SyncLogEntry>,
        context: SecurityUi.RedactionUiContext,
    ): List<SyncLogEntry> = SecurityUi.redactLogsForDisplay(logs, context)

    /** Builds the state-derived context and redacts [logs] for display. */
    fun redactLogsForDisplay(
        state: AppState,
        logs: List<SyncLogEntry> = state.logs,
    ): List<SyncLogEntry> = SecurityUi.redactLogsForDisplay(state, logs)

    fun redactLogForDisplay(
        log: SyncLogEntry,
        context: SecurityUi.RedactionUiContext,
    ): SyncLogEntry = SecurityUi.redactLogForDisplay(log, context)

    fun redactLogForDisplay(log: SyncLogEntry, state: AppState): SyncLogEntry =
        SecurityUi.redactLogForDisplay(log, state)

    // ---- ARCH-08 local metrics/history + XFER-09 diagnostics helpers --------

    /** Recent run history newest-first for dashboard/Logs display (bounded). */
    fun recentRunMetrics(history: List<SyncRunMetric>, max: Int = 5): List<SyncRunMetric> =
        SyncMetrics.recent(history, max)

    /** Recent transfer diagnostics newest-first for Logs display (bounded). */
    fun recentTransferDiagnostics(
        entries: List<TransferDiagnosticEntry>,
        max: Int = 5,
    ): List<TransferDiagnosticEntry> = SyncMetrics.recentDiagnostics(entries, max)

    /** Pure summary lines for the local metrics card (empty when no history). */
    fun metricsSummaryLines(summary: SyncMetrics.Summary): List<String> {
        if (summary.totalRuns == 0) return emptyList()
        val lines = mutableListOf<String>()
        lines += buildString {
            append("${summary.totalRuns} run${if (summary.totalRuns == 1) "" else "s"}")
            append(" · ${summary.rulesRun} rule run${if (summary.rulesRun == 1) "" else "s"}")
            append(" · ${summary.filesTransferred} file${if (summary.filesTransferred == 1) "" else "s"}")
            if (summary.totalDurationMs > 0L) {
                append(" · ").append(SyncMetrics.formatDuration(summary.totalDurationMs)).append(" total")
            }
        }
        val transferBits = buildList {
            if (summary.bytesUploaded > 0L) add("↑ ${SyncMetrics.formatBytes(summary.bytesUploaded)}")
            if (summary.bytesDownloaded > 0L) add("↓ ${SyncMetrics.formatBytes(summary.bytesDownloaded)}")
            if (summary.retries > 0) add("${summary.retries} retr${if (summary.retries == 1) "y" else "ies"}")
            if (summary.conflicts > 0) add("${summary.conflicts} conflict${if (summary.conflicts == 1) "" else "s"}")
            if (summary.errors > 0) add("${summary.errors} error${if (summary.errors == 1) "" else "s"}")
        }
        if (transferBits.isNotEmpty()) lines += transferBits.joinToString(" · ")
        val healthBits = buildList {
            if (summary.pausedRuns > 0) add("${summary.pausedRuns} paused")
            if (summary.cancelledRuns > 0) add("${summary.cancelledRuns} cancelled")
            if (summary.deferredRuns > 0) add("${summary.deferredRuns} deferred")
            if (summary.safetyBlockedRuns > 0) add("${summary.safetyBlockedRuns} safety blocked")
            if (summary.quotaBlocked > 0) add("${summary.quotaBlocked} quota blocked")
        }
        if (healthBits.isNotEmpty()) lines += healthBits.joinToString(" · ")
        summary.lastDeferredReason?.let { reason ->
            SyncMetrics.deferredReasonLabel(reason)?.let { lines += "Last deferral: $it" }
        }
        return lines
    }

    /** Deterministic redacted-ready one-line history row. */
    fun historyRow(metric: SyncRunMetric, ruleLabel: String? = null): String =
        SyncMetrics.formatHistoryRow(metric, ruleLabel)

    /** Deterministic redacted-ready one-line transfer diagnostic. */
    fun transferDiagnosticLine(entry: TransferDiagnosticEntry): String =
        TransferDiagnostics.formatEntry(entry)

    /** Compact diagnostics summary line for a bounded list. */
    fun transferDiagnosticSummary(entries: List<TransferDiagnosticEntry>): String =
        TransferDiagnostics.formatSummary(entries)

    /**
     * Log search/filter helper matching against the **redacted display text**
     * (title/message), so a search query cannot be used to probe hidden
     * paths/secrets that are no longer shown. Filtering on raw logs would leak
     * presence of hidden values through match/no-match results.
     */
    fun filterLogsForDisplay(
        state: AppState,
        logs: List<SyncLogEntry> = state.logs,
        filter: LogFilter,
        query: String,
    ): List<SyncLogEntry> =
        filterLogs(redactLogsForDisplay(state, logs), filter, query)

    data class WhyNotRun(
        val message: String,
        /** True when derived from the neutral schedule-only snapshot, not runtime state. */
        val scheduleOnly: Boolean,
    )

    /**
     * Pure "Why didn't it run?" card helper. Healthy rules that are merely
     * waiting for the next scheduled occurrence (NOT_DUE/ELIGIBLE) return null
     * to avoid noisy call-to-action text; disabled/invalid schedules, runtime
     * deferred/error logs, and schedule-constrained waiting states are shown.
     * Schedule-only reasons are explicitly labelled because real device
     * network/battery conditions are not evaluated here.
     */
    fun whyDidntRun(
        rule: FolderRule,
        healthSummary: RuleHealthSummary?,
        lastRun: SyncLogEntry?,
    ): WhyNotRun? {
        if (!rule.enabled) return WhyNotRun("rule is disabled", scheduleOnly = false)
        healthSummary?.scheduleError?.let { error ->
            return WhyNotRun("invalid schedule: $error", scheduleOnly = false)
        }
        if (lastRun?.outcome == LogOutcome.DEFERRED) {
            val detail = firstNonBlankLine(lastRun.message)
                ?: "last scheduled run was deferred (see Logs for the runtime reason)"
            return WhyNotRun(detail, scheduleOnly = false)
        }
        if (lastRun?.let { SafetyUi.isSafetyBlockedLog(it) } == true) {
            val detail = firstNonBlankLine(lastRun.message)
                ?: "last run was blocked before any destructive changes"
            return WhyNotRun("blocked by safety brake: $detail", scheduleOnly = false)
        }
        if (lastRun?.outcome == LogOutcome.ERROR || lastRun?.outcome == LogOutcome.CONFLICTS) {
            val detail = firstNonBlankLine(lastRun.message)
            val label = if (lastRun.outcome == LogOutcome.ERROR) "last run failed" else "last run had conflicts"
            return WhyNotRun(
                if (detail != null) "$label: $detail" else label,
                scheduleOnly = false,
            )
        }
        val status = healthSummary?.scheduleStatus ?: return null
        if (status == RuleConditions.Status.ELIGIBLE || status == RuleConditions.Status.NOT_DUE) {
            return null
        }
        if (status == RuleConditions.Status.MANUAL_ONLY) {
            return WhyNotRun(
                "Manual sync only — start from the rule's Sync now button",
                scheduleOnly = false,
            )
        }
        val reason = healthSummary.scheduleReason ?: return null
        if (status == RuleConditions.Status.INVALID_SCHEDULE) {
            return WhyNotRun("invalid schedule: $reason", scheduleOnly = false)
        }
        return WhyNotRun(
            "schedule only: $reason (device conditions not evaluated)",
            scheduleOnly = true,
        )
    }

    /**
     * Inspector schedule-check text. Runtime deferred/error logs take
     * precedence; otherwise the reason comes from the neutral schedule-only
     * snapshot and is labelled as such.
     */
    fun inspectorScheduleCheck(
        rule: FolderRule,
        healthSummary: RuleHealthSummary,
        lastRun: SyncLogEntry?,
    ): String {
        if (!rule.enabled) return "Rule is disabled — enable it to run on its schedule."
        healthSummary.scheduleError?.let { return "Invalid schedule: $it" }
        if (lastRun?.outcome == LogOutcome.DEFERRED) {
            val detail = firstNonBlankLine(lastRun.message)
                ?: "Last scheduled run was deferred (see Logs for the runtime reason)."
            return "Last scheduled run was deferred: $detail"
        }
        if (lastRun?.let { SafetyUi.isSafetyBlockedLog(it) } == true) {
            val detail = firstNonBlankLine(lastRun.message)
                ?: "Nothing was deleted for the blocked rule; confirm in the app if intended."
            return "Last run was blocked by the safety brake: $detail"
        }
        if (lastRun?.outcome == LogOutcome.ERROR || lastRun?.outcome == LogOutcome.CONFLICTS) {
            val detail = firstNonBlankLine(lastRun.message)
                ?: "See Logs for details."
            return "Last run ${if (lastRun.outcome == LogOutcome.ERROR) "failed" else "had conflicts"}: $detail"
        }
        return when (healthSummary.scheduleStatus) {
            RuleConditions.Status.ELIGIBLE ->
                "Schedule-eligible now (schedule-only check; network, battery and device conditions may still defer it)."
            RuleConditions.Status.MANUAL_ONLY ->
                "Manual sync only — start from the rule's Sync now button."
            RuleConditions.Status.INVALID_SCHEDULE ->
                "Invalid schedule: ${healthSummary.scheduleError ?: healthSummary.scheduleReason ?: "schedule cannot run"}"
            else ->
                "Schedule-only check: ${healthSummary.scheduleReason ?: "waiting for the next allowed schedule check"} " +
                    "(runtime network/battery conditions not evaluated)."
        }
    }

    /** Label clarifies schedule-only when there is no runtime deferral/failure log. */
    fun inspectorWhyNotRunLabel(
        lastRun: SyncLogEntry?,
        scheduleStatus: RuleConditions.Status? = null,
    ): String {
        val hasRuntimeSnapshot = lastRun != null && (
            SafetyUi.isSafetyBlockedLog(lastRun) ||
                lastRun.outcome == LogOutcome.DEFERRED ||
                lastRun.outcome == LogOutcome.ERROR ||
                lastRun.outcome == LogOutcome.CONFLICTS
            )
        val manualOnly = scheduleStatus == RuleConditions.Status.MANUAL_ONLY
        return if (hasRuntimeSnapshot || manualOnly) "Why didn't it run?" else "Why didn't it run? (schedule only)"
    }

    /**
     * Per-rule health summary for cards and the inspector overview. Uses the
     * effective scope precedence from [RuleConditions.effective]: per-folder
     * rules use their own schedule/conditions; global rules use app settings.
     * Cadence uses the latest actual (non-DEFERRED, non-future) run, while
     * latest status still shows a Deferred log; invalid effective schedules
     * flag the rule as needing review even without an error log.
     */
    fun ruleHealthSummary(
        rule: FolderRule,
        logs: List<SyncLogEntry>,
        syncedFiles: List<SyncedFileRecord>,
        busy: Boolean,
        nowMs: Long,
        settings: AppSettings,
        workerTickMinutes: Int? = ScheduleFormUi.workerTickMinutes(settings, listOf(rule)),
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): RuleHealthSummary {
        val lastRun = latestLogForRule(logs, rule.id)
        val actualRun = latestActualRunForRule(logs, rule.id, nowMs)
        val effective = RuleConditions.effective(rule, settings)
        val errors = effective.scheduleSpec?.let { ScheduleEvaluator.validate(it) }.orEmpty()
        val next = nextRunExpectation(
            nowMs = nowMs,
            lastActualRunMs = actualRun?.timestampEpochMs,
            scheduleHours = effective.scheduleHours,
            enabled = rule.enabled,
            scheduleSpec = effective.scheduleSpec,
            zone = zone,
            locale = locale,
        )
        val baseHealth = health(rule, lastRun, busy)
        val effectiveHealth = if (rule.enabled && errors.isNotEmpty() && baseHealth != SyncHealth.SYNCING) {
            SyncHealth.NEEDS_REVIEW
        } else {
            baseHealth
        }
        val status = scheduleStatus(rule, settings, logs, nowMs, zone)
        val reason = if (rule.enabled) RuleConditions.describeStatus(status, rule, settings) else null
        val tracked = trackedTotals(syncedFiles, rule.id, rules = listOf(rule))
        return RuleHealthSummary(
            health = effectiveHealth,
            lastRunAtEpochMs = lastRun?.timestampEpochMs,
            lastOutcome = lastRun?.outcome,
            statusLabel = outcomeStatus(lastRun?.outcome),
            conflictCount = lastRun?.conflicts?.size ?: 0,
            nextRunLabel = next.first,
            nextRunAtEpochMs = next.second,
            trackedFiles = tracked.files,
            trackedBytes = tracked.bytes,
            lastActualRunAtEpochMs = actualRun?.timestampEpochMs,
            scheduleSummary = ScheduleFormUi.effectiveScheduleSummary(rule, settings),
            scheduleStatus = status,
            scheduleReason = reason,
            scheduleError = errors.takeIf { it.isNotEmpty() }?.joinToString("; "),
            workerTickMinutes = workerTickMinutes,
        )
    }
}
