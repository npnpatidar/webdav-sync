package com.webdavsync.sync

import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import java.util.Locale

/**
 * ARCH-08 local observability metrics/history helpers. Pure JVM-testable,
 * deterministic and bounded; no telemetry or network access.
 *
 * History holds at most [MAX_HISTORY_ENTRIES] newest run entries; individual
 * transfer diagnostics hold at most [MAX_DIAGNOSTIC_ENTRIES] newest entries
 * globally (and [TransferDiagnostics.MAX_ENTRIES_PER_RUN] per rule run;
 * omitted entries are still counted in the run metrics summary). All fields
 * are normalized/bounded at this persistence boundary: relative paths are
 * capped to [MAX_RELATIVE_PATH_CHARS] characters, rule ids to
 * [MAX_RULE_ID_CHARS], control characters are stripped, and enum-like fields
 * are mapped onto stable allowlisted constants (unknown values become
 * [TransferDirection.UNKNOWN]/[TransferOutcome.UNKNOWN]/
 * [TransferErrorClass.UNKNOWN]/[DeferredReason.UNKNOWN]) so corrupt state can
 * never persist arbitrary prose or oversized strings. Global diagnostic-cap
 * evictions are counted in [diagnosticsOmitted] on the newest run metric of
 * the recording batch without double-counting per-run evictions; a diagnostics
 * batch recorded with no history metric has no row to carry that count, so
 * its global-eviction count is dropped (callers normally pass a run metric).
 * Repeated identical per-rule deferred rows are coalesced by [mergeHistory]
 * to one newest row per rule/reason moved to the end of history.
 */
object SyncMetrics {

    const val MAX_DIAGNOSTIC_ENTRIES: Int = 100
    const val MAX_HISTORY_ENTRIES: Int = 50

    /** Persisted field bounds (character counts, surrogate-safe truncation). */
    const val MAX_RELATIVE_PATH_CHARS: Int = 512
    const val MAX_RULE_ID_CHARS: Int = 128
    const val MAX_ENUM_FIELD_CHARS: Int = 64
    private const val FIELD_TRUNCATION_MARKER = "…[truncated]"

    /** Outcome strings stored in [SyncRunMetric.outcome]. */
    object Outcome {
        const val SUCCESS = "SUCCESS"
        const val CONFLICTS = "CONFLICTS"
        const val ERROR = "ERROR"
        const val PAUSED = "PAUSED"
        const val CANCELLED = "CANCELLED"
        const val DEFERRED = "DEFERRED"
        const val SAFETY_BLOCKED = "SAFETY_BLOCKED"
        const val UNKNOWN = "UNKNOWN"

        val ALLOWED: Set<String> = setOf(
            SUCCESS, CONFLICTS, ERROR, PAUSED, CANCELLED, DEFERRED, SAFETY_BLOCKED, UNKNOWN,
        )
    }

    /** Deferral reason strings stored in [SyncRunMetric.deferredReason]. */
    object DeferredReason {
        const val UNKNOWN = "UNKNOWN"

        val ALLOWED: Set<String> = buildSet {
            add(UNKNOWN)
            for (status in RuleConditions.Status.values()) add(status.name)
        }
    }

    data class Summary(
        val totalRuns: Int = 0,
        /** Rule runs attempted (excludes app-level stops and deferred skips). */
        val rulesRun: Int = 0,
        val successRuns: Int = 0,
        val conflictRuns: Int = 0,
        val errorRuns: Int = 0,
        val pausedRuns: Int = 0,
        val cancelledRuns: Int = 0,
        val deferredRuns: Int = 0,
        val safetyBlockedRuns: Int = 0,
        val uploadedFiles: Int = 0,
        val downloadedFiles: Int = 0,
        val deletedExpiredFiles: Int = 0,
        val conflicts: Int = 0,
        val errors: Int = 0,
        val retries: Int = 0,
        val quotaBlocked: Int = 0,
        val bytesUploaded: Long = 0L,
        val bytesDownloaded: Long = 0L,
        val wireBytesUploaded: Long = 0L,
        val wireBytesDownloaded: Long = 0L,
        val totalDurationMs: Long = 0L,
        val averageDurationMs: Long = 0L,
        val lastRunAtEpochMs: Long? = null,
        val lastDeferredReason: String? = null,
    ) {
        val filesTransferred: Int get() = saturatingAddInt(uploadedFiles, downloadedFiles)
    }

    /** Builds one run metric from an engine summary plus collected diagnostics totals. */
    fun buildRunMetric(
        ruleId: String?,
        timestampEpochMs: Long,
        durationMs: Long,
        summary: RunSummary,
        totals: TransferDiagnosticsTotals,
        diagnosticsOmitted: Int = 0,
        deferredReason: String? = null,
    ): SyncRunMetric = normalizeMetric(
        SyncRunMetric(
            timestampEpochMs = timestampEpochMs,
            ruleId = ruleId,
            outcome = when {
                summary.safetyBlocked -> Outcome.SAFETY_BLOCKED
                summary.paused -> Outcome.PAUSED
                summary.cancelled -> Outcome.CANCELLED
                summary.errors > 0 -> Outcome.ERROR
                summary.conflicts > 0 -> Outcome.CONFLICTS
                else -> Outcome.SUCCESS
            },
            durationMs = durationMs,
            uploaded = summary.uploaded,
            downloaded = summary.downloaded,
            deletedExpired = summary.deletedExpired,
            conflicts = summary.conflicts,
            errors = summary.errors,
            retries = totals.retries,
            quotaBlocked = summary.quotaBlockedUploads,
            safetyBlocked = summary.safetyBlocked,
            paused = summary.paused,
            cancelled = summary.cancelled,
            deferredReason = deferredReason,
            bytesUploaded = totals.uploadBytesLocal,
            bytesDownloaded = totals.downloadBytesLocal,
            wireBytesUploaded = totals.uploadBytesWire,
            wireBytesDownloaded = totals.downloadBytesWire,
            diagnosticsOmitted = diagnosticsOmitted,
        ),
    )

    /** Builds a deferred entry for a rule skipped by worker conditions. */
    fun deferredMetric(
        ruleId: String?,
        timestampEpochMs: Long,
        reason: String?,
    ): SyncRunMetric = normalizeMetric(
        SyncRunMetric(
            timestampEpochMs = timestampEpochMs,
            ruleId = ruleId,
            outcome = Outcome.DEFERRED,
            deferredReason = reason?.trim()?.takeIf { it.isNotEmpty() },
        ),
    )

    /** Builds an app-level paused/cancelled stop entry (no file transfer occurred). */
    fun stopMetric(
        timestampEpochMs: Long,
        paused: Boolean,
    ): SyncRunMetric = normalizeMetric(
        SyncRunMetric(
            timestampEpochMs = timestampEpochMs,
            ruleId = null,
            outcome = if (paused) Outcome.PAUSED else Outcome.CANCELLED,
            paused = paused,
            cancelled = !paused,
        ),
    )

    /** Normalizes and bounds diagnostics to the newest [maxEntries]. */
    fun normalizeDiagnostics(
        entries: List<TransferDiagnosticEntry>,
        maxEntries: Int = MAX_DIAGNOSTIC_ENTRIES,
    ): List<TransferDiagnosticEntry> =
        entries.takeLast(maxEntries.coerceAtLeast(0)).map(::normalizeDiagnostic)

    /** Normalizes and bounds history to the newest [maxEntries]. */
    fun normalizeHistory(
        entries: List<SyncRunMetric>,
        maxEntries: Int = MAX_HISTORY_ENTRIES,
    ): List<SyncRunMetric> =
        entries.takeLast(maxEntries.coerceAtLeast(0)).map(::normalizeMetric)

    fun mergeDiagnostics(
        existing: List<TransferDiagnosticEntry>,
        incoming: List<TransferDiagnosticEntry>,
        maxEntries: Int = MAX_DIAGNOSTIC_ENTRIES,
    ): List<TransferDiagnosticEntry> =
        normalizeDiagnostics(existing + incoming, maxEntries)

    /**
     * Number of diagnostics evicted by the global [maxEntries] cap when
     * merging [existing] and [incoming]. Per-run evictions are already counted
     * separately by [TransferDiagnosticsCollector.omittedCount], so this only
     * counts entries dropped at the global merge boundary.
     */
    fun evictedDiagnosticsCount(
        existing: List<TransferDiagnosticEntry>,
        incoming: List<TransferDiagnosticEntry>,
        maxEntries: Int = MAX_DIAGNOSTIC_ENTRIES,
    ): Int {
        val total = existing.size.toLong() + incoming.size.toLong()
        val evicted = (total - maxEntries.coerceAtLeast(0)).coerceAtLeast(0L)
        return evicted.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Adds global diagnostic evictions to the newest incoming run metric.
     * Limitation: when [history] is empty there is no run metric to carry the
     * count, so it is dropped (the diagnostics themselves are still merged);
     * batches recorded without a history metric therefore lose only the
     * global-eviction accounting, never diagnostics or per-run omitted counts.
     */
    fun addDiagnosticsOmitted(
        history: List<SyncRunMetric>,
        omitted: Int,
    ): List<SyncRunMetric> {
        if (omitted <= 0 || history.isEmpty()) return history
        val lastIndex = history.lastIndex
        return history.mapIndexed { index, entry ->
            if (index == lastIndex) {
                entry.copy(
                    diagnosticsOmitted = saturatingAddInt(
                        entry.diagnosticsOmitted.coerceAtLeast(0),
                        omitted,
                    ),
                )
            } else {
                entry
            }
        }
    }

    fun mergeHistory(
        existing: List<SyncRunMetric>,
        incoming: List<SyncRunMetric>,
        maxEntries: Int = MAX_HISTORY_ENTRIES,
    ): List<SyncRunMetric> {
        // Coalesce repeated worker deferrals for the same rule/reason into the
        // latest row so gate retries do not crowd the bounded 50-run history.
        val result = existing.map(::normalizeMetric).toMutableList()
        for (raw in incoming) {
            val entry = normalizeMetric(raw)
            val lastForRule = result.indexOfLast { it.ruleId == entry.ruleId }
            if (entry.outcome == Outcome.DEFERRED && lastForRule >= 0) {
                val previous = result[lastForRule]
                if (previous.outcome == Outcome.DEFERRED &&
                    previous.deferredReason == entry.deferredReason
                ) {
                    // Move the refreshed deferral to the newest/end position so
                    // timestamps stay monotonic and the refreshed row is not
                    // evicted ahead of older entries at the history cap.
                    result.removeAt(lastForRule)
                    result.add(entry)
                    continue
                }
            }
            result.add(entry)
        }
        return normalizeHistory(result, maxEntries)
    }

    fun normalizeDiagnostic(entry: TransferDiagnosticEntry): TransferDiagnosticEntry {
        val local = if (entry.localBytes < 0L) -1L else entry.localBytes
        val wire = if (entry.wireBytes < 0L) -1L else entry.wireBytes
        val retries = entry.retries.coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE - 1)
        val attempts = maxOf(entry.attempts.coerceAtLeast(1), retries + 1)
        val ruleId = sanitizeField(entry.ruleId, MAX_RULE_ID_CHARS)
        val errorClass = normalizeErrorClass(entry.errorClass)
        val status = entry.statusCode?.takeIf { it in 100..999 }
        return entry.copy(
            timestampEpochMs = entry.timestampEpochMs.coerceAtLeast(0L),
            ruleId = ruleId,
            relativePath = sanitizeField(entry.relativePath, MAX_RELATIVE_PATH_CHARS) ?: "",
            direction = normalizeDirection(entry.direction),
            localBytes = local,
            wireBytes = wire,
            durationMs = entry.durationMs.coerceAtLeast(0L),
            attempts = attempts,
            retries = retries,
            outcome = normalizeTransferOutcome(entry.outcome),
            errorClass = errorClass,
            statusCode = status,
        )
    }

    fun normalizeMetric(entry: SyncRunMetric): SyncRunMetric = entry.copy(
        timestampEpochMs = entry.timestampEpochMs.coerceAtLeast(0L),
        ruleId = sanitizeField(entry.ruleId, MAX_RULE_ID_CHARS),
        outcome = normalizeRunOutcome(entry.outcome),
        durationMs = entry.durationMs.coerceAtLeast(0L),
        uploaded = entry.uploaded.coerceAtLeast(0),
        downloaded = entry.downloaded.coerceAtLeast(0),
        deletedExpired = entry.deletedExpired.coerceAtLeast(0),
        conflicts = entry.conflicts.coerceAtLeast(0),
        errors = entry.errors.coerceAtLeast(0),
        retries = entry.retries.coerceAtLeast(0),
        quotaBlocked = entry.quotaBlocked.coerceAtLeast(0),
        deferredReason = normalizeDeferredReason(entry.deferredReason),
        bytesUploaded = entry.bytesUploaded.coerceAtLeast(0L),
        bytesDownloaded = entry.bytesDownloaded.coerceAtLeast(0L),
        wireBytesUploaded = entry.wireBytesUploaded.coerceAtLeast(0L),
        wireBytesDownloaded = entry.wireBytesDownloaded.coerceAtLeast(0L),
        diagnosticsOmitted = entry.diagnosticsOmitted.coerceAtLeast(0),
    )

    private fun normalizeDirection(raw: String): String {
        val value = sanitizeField(raw, MAX_ENUM_FIELD_CHARS) ?: return TransferDirection.UPLOAD
        return if (value in TransferDirection.ALLOWED) value else TransferDirection.UNKNOWN
    }

    private fun normalizeTransferOutcome(raw: String): String {
        val value = sanitizeField(raw, MAX_ENUM_FIELD_CHARS) ?: return TransferOutcome.SUCCESS
        return if (value in TransferOutcome.ALLOWED) value else TransferOutcome.UNKNOWN
    }

    private fun normalizeErrorClass(raw: String?): String? {
        val value = sanitizeField(raw, MAX_ENUM_FIELD_CHARS) ?: return null
        return if (value in TransferErrorClass.ALLOWED) value else TransferErrorClass.UNKNOWN
    }

    private fun normalizeRunOutcome(raw: String): String {
        val value = sanitizeField(raw, MAX_ENUM_FIELD_CHARS) ?: return Outcome.SUCCESS
        return if (value in Outcome.ALLOWED) value else Outcome.UNKNOWN
    }

    private fun normalizeDeferredReason(raw: String?): String? {
        val value = sanitizeField(raw, MAX_ENUM_FIELD_CHARS) ?: return null
        return if (value in DeferredReason.ALLOWED) value else DeferredReason.UNKNOWN
    }

    /** Trims, strips ASCII control characters and safely truncates to [maxChars]. */
    internal fun sanitizeField(raw: String?, maxChars: Int): String? {
        if (raw == null) return null
        val cleaned = StringBuilder(raw.length.coerceAtMost(maxChars + 16))
        for (c in raw) {
            val code = c.code
            if (code >= 0x20 && code != 0x7F) cleaned.append(c)
        }
        val trimmed = cleaned.toString().trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= maxChars) return trimmed
        if (maxChars <= FIELD_TRUNCATION_MARKER.length) {
            return truncateSafe(trimmed, maxChars)
        }
        return truncateSafe(trimmed, maxChars - FIELD_TRUNCATION_MARKER.length) + FIELD_TRUNCATION_MARKER
    }

    private fun truncateSafe(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        var end = maxChars.coerceAtLeast(0)
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end)
    }

    /** Aggregates a bounded history list into an overflow-safe summary. */
    fun summarize(history: List<SyncRunMetric>): Summary {
        if (history.isEmpty()) return Summary()
        var rulesRun = 0
        var success = 0
        var conflictsRuns = 0
        var errorRuns = 0
        var pausedRuns = 0
        var cancelledRuns = 0
        var deferredRuns = 0
        var safetyRuns = 0
        var uploaded = 0
        var downloaded = 0
        var deletedExpired = 0
        var conflicts = 0
        var errors = 0
        var retries = 0
        var quotaBlocked = 0
        var bytesUploaded = 0L
        var bytesDownloaded = 0L
        var wireBytesUploaded = 0L
        var wireBytesDownloaded = 0L
        var totalDuration = 0L
        var lastRunAt: Long? = null
        var lastDeferredReason: String? = null
        var lastDeferredAt: Long? = null
        var lastDeferredIndex = -1
        for ((index, raw) in history.withIndex()) {
            val entry = normalizeMetric(raw)
            when (entry.outcome) {
                Outcome.SUCCESS -> success = saturatingAddInt(success, 1)
                Outcome.CONFLICTS -> conflictsRuns = saturatingAddInt(conflictsRuns, 1)
                Outcome.ERROR -> errorRuns = saturatingAddInt(errorRuns, 1)
                Outcome.PAUSED -> pausedRuns = saturatingAddInt(pausedRuns, 1)
                Outcome.CANCELLED -> cancelledRuns = saturatingAddInt(cancelledRuns, 1)
                Outcome.DEFERRED -> deferredRuns = saturatingAddInt(deferredRuns, 1)
                Outcome.SAFETY_BLOCKED -> Unit
                Outcome.UNKNOWN -> Unit
            }
            if (entry.outcome != Outcome.DEFERRED && entry.ruleId != null) {
                rulesRun = saturatingAddInt(rulesRun, 1)
            }
            if (entry.safetyBlocked || entry.outcome == Outcome.SAFETY_BLOCKED) {
                safetyRuns = saturatingAddInt(safetyRuns, 1)
            }
            uploaded = saturatingAddInt(uploaded, entry.uploaded)
            downloaded = saturatingAddInt(downloaded, entry.downloaded)
            deletedExpired = saturatingAddInt(deletedExpired, entry.deletedExpired)
            conflicts = saturatingAddInt(conflicts, entry.conflicts)
            errors = saturatingAddInt(errors, entry.errors)
            retries = saturatingAddInt(retries, entry.retries)
            quotaBlocked = saturatingAddInt(quotaBlocked, entry.quotaBlocked)
            bytesUploaded = saturatingAddLong(bytesUploaded, entry.bytesUploaded)
            bytesDownloaded = saturatingAddLong(bytesDownloaded, entry.bytesDownloaded)
            wireBytesUploaded = saturatingAddLong(wireBytesUploaded, entry.wireBytesUploaded)
            wireBytesDownloaded = saturatingAddLong(wireBytesDownloaded, entry.wireBytesDownloaded)
            totalDuration = saturatingAddLong(totalDuration, entry.durationMs)
            val previousLast = lastRunAt
            if (previousLast == null || entry.timestampEpochMs >= previousLast) {
                lastRunAt = entry.timestampEpochMs
            }
            if (entry.outcome == Outcome.DEFERRED && entry.deferredReason != null) {
                val previousAt = lastDeferredAt
                if (previousAt == null || entry.timestampEpochMs > previousAt ||
                    (entry.timestampEpochMs == previousAt && index >= lastDeferredIndex)
                ) {
                    lastDeferredAt = entry.timestampEpochMs
                    lastDeferredIndex = index
                    lastDeferredReason = entry.deferredReason
                }
            }
        }
        val totalRuns = history.size
        return Summary(
            totalRuns = totalRuns,
            rulesRun = rulesRun,
            successRuns = success,
            conflictRuns = conflictsRuns,
            errorRuns = errorRuns,
            pausedRuns = pausedRuns,
            cancelledRuns = cancelledRuns,
            deferredRuns = deferredRuns,
            safetyBlockedRuns = safetyRuns,
            uploadedFiles = uploaded,
            downloadedFiles = downloaded,
            deletedExpiredFiles = deletedExpired,
            conflicts = conflicts,
            errors = errors,
            retries = retries,
            quotaBlocked = quotaBlocked,
            bytesUploaded = bytesUploaded,
            bytesDownloaded = bytesDownloaded,
            wireBytesUploaded = wireBytesUploaded,
            wireBytesDownloaded = wireBytesDownloaded,
            totalDurationMs = totalDuration,
            averageDurationMs = if (totalRuns > 0) totalDuration / totalRuns.toLong() else 0L,
            lastRunAtEpochMs = lastRunAt,
            lastDeferredReason = lastDeferredReason,
        )
    }

    /** Aggregates only history entries belonging to [ruleId]. */
    fun summarizeRule(history: List<SyncRunMetric>, ruleId: String): Summary =
        summarize(history.filter { normalizeMetric(it).ruleId == ruleId })

    /** Newest history entries first (max timestamp, later-index tie-break). */
    fun recent(history: List<SyncRunMetric>, max: Int = 10): List<SyncRunMetric> {
        if (max <= 0) return emptyList()
        return history.map(::normalizeMetric).withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<SyncRunMetric>> { it.value.timestampEpochMs }
                    .thenByDescending { it.index },
            )
            .take(max)
            .map { it.value }
    }

    /** Newest diagnostics first (max timestamp, later-index tie-break). */
    fun recentDiagnostics(
        entries: List<TransferDiagnosticEntry>,
        max: Int = 20,
    ): List<TransferDiagnosticEntry> {
        if (max <= 0) return emptyList()
        return entries.map(::normalizeDiagnostic).withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<TransferDiagnosticEntry>> { it.value.timestampEpochMs }
                    .thenByDescending { it.index },
            )
            .take(max)
            .map { it.value }
    }

    /** Deterministic duration formatting: ms, seconds, minutes, hours. */
    fun formatDuration(durationMs: Long): String {
        if (durationMs < 0L) return "unknown"
        if (durationMs < 1_000L) return "$durationMs ms"
        val totalSeconds = durationMs / 1_000L
        if (totalSeconds < 60L) {
            val tenths = ((durationMs % 1_000L) / 100L)
            return if (tenths == 0L) "$totalSeconds s" else "$totalSeconds.${tenths} s"
        }
        val totalMinutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        if (totalMinutes < 60L) {
            return if (seconds == 0L) "$totalMinutes min" else "$totalMinutes min $seconds s"
        }
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return if (minutes == 0L) "$hours h" else "$hours h $minutes min"
    }

    /** IEC byte formatting reused from [Quota] (1024-based, deterministic). */
    fun formatBytes(bytes: Long): String = Quota.formatBytes(bytes)

    fun outcomeLabel(outcome: String?): String = when (outcome) {
        null -> "No runs"
        Outcome.SUCCESS -> "Clean"
        Outcome.CONFLICTS -> "Conflicts"
        Outcome.ERROR -> "Error"
        Outcome.PAUSED -> "Paused"
        Outcome.CANCELLED -> "Cancelled"
        Outcome.DEFERRED -> "Deferred"
        Outcome.SAFETY_BLOCKED -> "Safety blocked"
        else -> "Other"
    }

    /** Human-readable label for a persisted RuleConditions.Status deferral reason. */
    fun deferredReasonLabel(reason: String?): String? {
        val raw = sanitizeField(reason, MAX_ENUM_FIELD_CHARS) ?: return null
        return when (raw) {
            "NETWORK" -> "waiting for network"
            "VPN" -> "waiting for VPN off"
            "BATTERY" -> "waiting for battery/charging"
            "POWER_SAVE" -> "waiting for battery saver off"
            "THERMAL" -> "waiting for device to cool down"
            "SPEED" -> "waiting for network speed"
            "SCHEDULE_WINDOW" -> "outside schedule window"
            "SCHEDULE_WEEKDAY" -> "waiting for allowed weekday"
            "SKIP_RECENT" -> "skipped as recent"
            "INVALID_SCHEDULE" -> "invalid schedule"
            "NOT_DUE" -> "not due yet"
            "MANUAL_ONLY" -> "manual sync only"
            else -> "Unknown deferral reason"
        }
    }

    /** Deterministic one-line history row (rule name resolved by caller, redacted separately). */
    fun formatHistoryRow(metric: SyncRunMetric, ruleLabel: String? = null): String {
        val entry = normalizeMetric(metric)
        val label = ruleLabel?.takeIf { it.isNotBlank() } ?: if (entry.ruleId == null) "All rules" else "Folder"
        return buildString {
            append(label)
            append(" — ")
            append(outcomeLabel(entry.outcome))
            if (entry.outcome == Outcome.DEFERRED) {
                deferredReasonLabel(entry.deferredReason)?.let { append(" (").append(it).append(')') }
            }
            append(" · ").append(formatDuration(entry.durationMs))
            val files = saturatingAddInt(entry.uploaded, entry.downloaded)
            if (files > 0) append(" · ").append(files).append(if (files == 1) " file" else " files")
            if (entry.bytesUploaded > 0L || entry.bytesDownloaded > 0L) {
                append(" · ")
                if (entry.bytesUploaded > 0L) append("↑ ").append(formatBytes(entry.bytesUploaded))
                if (entry.bytesUploaded > 0L && entry.bytesDownloaded > 0L) append(" ")
                if (entry.bytesDownloaded > 0L) append("↓ ").append(formatBytes(entry.bytesDownloaded))
            }
            if (entry.conflicts > 0) {
                append(" · ").append(entry.conflicts)
                    .append(if (entry.conflicts == 1) " conflict" else " conflicts")
            }
            if (entry.errors > 0) {
                append(" · ").append(entry.errors)
                    .append(if (entry.errors == 1) " error" else " errors")
            }
            if (entry.retries > 0) {
                append(" · ").append(entry.retries)
                    .append(if (entry.retries == 1) " retry" else " retries")
            }
            if (entry.quotaBlocked > 0) append(" · ").append(entry.quotaBlocked).append(" quota blocked")
            if (entry.safetyBlocked) append(" · safety blocked")
            if (entry.diagnosticsOmitted > 0) {
                append(" · ").append(entry.diagnosticsOmitted)
                    .append(if (entry.diagnosticsOmitted == 1) " diagnostic omitted" else " diagnostics omitted")
            }
        }
    }
}

private fun saturatingAddInt(a: Int, b: Int): Int {
    if (b <= 0) return a
    return if (a > Int.MAX_VALUE - b) Int.MAX_VALUE else a + b
}

private fun saturatingAddLong(a: Long, b: Long): Long {
    if (b <= 0L) return a
    return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
