package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.FileFilter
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

    /** Rules whose latest run needs attention (errors or conflicts), newest log first. */
    fun rulesNeedingReview(rules: List<FolderRule>, logs: List<SyncLogEntry>): List<FolderRule> =
        rules.filter { rule ->
            rule.enabled && latestLogForRule(logs, rule.id)?.outcome?.let { it != LogOutcome.SUCCESS } == true
        }

    /** One-line dashboard summary: "Ready" / "Needs review: N" / "All rules are off". */
    fun dashboardHeadline(
        profiles: Int,
        rules: List<FolderRule>,
        logs: List<SyncLogEntry>,
        busy: Boolean,
    ): String {
        if (profiles == 0) return "Add a server to get started"
        if (rules.isEmpty()) return "Add a folder to sync"
        if (rules.none { it.enabled }) return "All folder rules are off"
        if (busy) return "Syncing…"
        val needsReview = rulesNeedingReview(rules, logs)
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
    )

    /** Effective interval for a rule: per-folder override when enabled, else app-wide. */
    fun effectiveScheduleHours(rule: FolderRule, appScheduleHours: Int): Int =
        if (rule.perFolderConditions) rule.scheduleHours else appScheduleHours

    /**
     * Effective periodic WorkManager interval in hours: the minimum positive
     * interval among the app-wide schedule and enabled per-folder schedules
     * (mirrors SyncScheduler). 0 when no periodic work is scheduled. Global
     * rules are evaluated on every worker tick, so this is their real cadence.
     */
    fun workerIntervalHours(settings: AppSettings, rules: List<FolderRule>): Int {
        val intervals = buildList {
            if (settings.scheduleHours > 0) add(settings.scheduleHours)
            rules.filter { it.enabled && it.perFolderConditions && it.scheduleHours > 0 }
                .forEach { add(it.scheduleHours) }
        }
        return intervals.minOrNull() ?: 0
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
     * Approximate next-run wording matching scheduler semantics:
     * - Disabled rules are disabled; schedule <= 0 is manual only.
     * - Global (app-wide) rules run on every WorkManager tick at the shortest
     *   scheduled interval (global or per-folder), not from the rule's last
     *   log timestamp, so [backgroundIntervalHours] is shown approximated.
     * - Per-folder scheduled rules are due from their latest non-deferred log
     *   timestamp (or immediately eligible when no log exists); wording
     *   remains approximate because WorkManager constraints/Doze can delay
     *   background runs.
     */
    fun nextRunExpectation(
        nowMs: Long,
        lastRunAtEpochMs: Long?,
        scheduleHours: Int,
        enabled: Boolean,
        perFolderConditions: Boolean,
        backgroundIntervalHours: Int = scheduleHours,
    ): Pair<String, Long?> {
        if (!enabled) return "Disabled" to null
        if (!perFolderConditions) {
            val interval = when {
                backgroundIntervalHours > 0 -> backgroundIntervalHours
                scheduleHours > 0 -> scheduleHours
                else -> 0
            }
            if (interval <= 0) return "Manual only" to null
            return "Background schedule (approx.) · about every $interval h" to null
        }
        if (scheduleHours <= 0) return "Manual only" to null
        if (lastRunAtEpochMs == null) {
            // RuleConditions.status returns ELIGIBLE when a per-folder
            // scheduled rule has no prior log.
            return "Eligible now (next background run)" to null
        }
        val next = lastRunAtEpochMs + scheduleHours * 3_600_000L
        if (next <= nowMs) {
            val label = if (nowMs - next <= 60_000L) {
                "Due now (next background run)"
            } else {
                "Overdue — eligible at next background run"
            }
            return label to next
        }
        val diff = next - nowMs
        val minutes = diff / 60_000L
        val hours = diff / 3_600_000L
        val days = diff / 86_400_000L
        val label = when {
            minutes < 60L -> "in about ${minutes.coerceAtLeast(1)} min"
            hours < 24L -> "in about $hours h"
            days == 1L -> "in about 1 day"
            days < 7L -> "in about $days days"
            else -> "around " + java.text.SimpleDateFormat("dd MMM yyyy", Locale.getDefault())
                .format(java.util.Date(next))
        }
        return label to next
    }

    /** Per-rule health summary for cards and the inspector overview. */
    fun ruleHealthSummary(
        rule: FolderRule,
        logs: List<SyncLogEntry>,
        syncedFiles: List<SyncedFileRecord>,
        busy: Boolean,
        nowMs: Long,
        effectiveScheduleHours: Int,
        workerIntervalHours: Int = effectiveScheduleHours,
    ): RuleHealthSummary {
        val lastRun = latestLogForRule(logs, rule.id)
        val next = nextRunExpectation(
            nowMs = nowMs,
            lastRunAtEpochMs = lastRun?.timestampEpochMs,
            scheduleHours = effectiveScheduleHours,
            enabled = rule.enabled,
            perFolderConditions = rule.perFolderConditions,
            backgroundIntervalHours = workerIntervalHours,
        )
        val tracked = trackedTotals(syncedFiles, rule.id, rules = listOf(rule))
        return RuleHealthSummary(
            health = health(rule, lastRun, busy),
            lastRunAtEpochMs = lastRun?.timestampEpochMs,
            lastOutcome = lastRun?.outcome,
            statusLabel = outcomeStatus(lastRun?.outcome),
            conflictCount = lastRun?.conflicts?.size ?: 0,
            nextRunLabel = next.first,
            nextRunAtEpochMs = next.second,
            trackedFiles = tracked.files,
            trackedBytes = tracked.bytes,
        )
    }
}
