package com.webdavsync.worker

import com.webdavsync.data.FolderRule
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.SafetyReason
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferProgressTracker

/** Notification actions (AUTO-07) with explicit-safe wire strings. */
enum class NotificationAction(val wireValue: String, val label: String) {
    PAUSE("com.webdavsync.action.SYNC_PAUSE", "Pause"),
    RESUME("com.webdavsync.action.SYNC_RESUME", "Resume"),
    CANCEL("com.webdavsync.action.SYNC_CANCEL", "Cancel"),
    CONFLICT_REVIEW("com.webdavsync.action.REVIEW_CONFLICTS", "Review"),
    RETRY("com.webdavsync.action.SYNC_RETRY", "Retry"),
    ;

    companion object {
        fun fromWire(value: String?): NotificationAction? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Pure, Android-free notification content model for JVM tests. */
data class NotificationContent(
    val channelId: String,
    val notificationId: Int,
    val groupKey: String,
    val groupSummary: Boolean,
    val title: String,
    val text: String,
    val bigText: String? = null,
    val ongoing: Boolean = false,
    val autoCancel: Boolean = true,
    val silent: Boolean = true,
    val showProgress: Boolean = false,
    val indeterminate: Boolean = false,
    val progressCurrent: Long = 0L,
    val progressMax: Long = 0L,
    val actions: List<NotificationAction> = emptyList(),
    val errorRemediationHint: String? = null,
    val openMainActivityOnTap: Boolean = true,
)

/**
 * Pure notification content/action builder (AUTO-07/SEC-04): progress speed,
 * ETA/current path, pause/resume/cancel actions, completion summary, conflict
 * review/retry actions and privacy redaction when content hiding is enabled.
 */
object NotificationContentBuilder {
    const val PROGRESS_CHANNEL_ID = "background_sync"
    const val RESULT_CHANNEL_ID = "sync_status"
    const val PROGRESS_NOTIFICATION_ID = 1001
    const val PAUSED_NOTIFICATION_ID = 1003
    const val RESULT_SUMMARY_NOTIFICATION_ID = 1002
    private const val GROUP_PREFIX = "com.webdavsync.sync"
    private const val REMEDIATION_HINT =
        "Check the app Logs for details, then retry. Verify network and server settings."

    /**
     * Dedicated, path/name-free quota remediation wording shared by result
     * notifications and background worker logs. Null when no uploads were
     * quota-blocked.
     */
    fun quotaRemediationHint(summary: RunSummary): String? {
        if (summary.quotaBlockedUploads <= 0) return null
        val count = summary.quotaBlockedUploads
        return "Server quota blocked $count upload${if (count == 1) "" else "s"}. " +
            "Free space on the server or exclude some files, then retry."
    }

    fun progressGroupKey(ruleId: String?): String =
        if (ruleId.isNullOrBlank()) "$GROUP_PREFIX.progress"
        else "$GROUP_PREFIX.progress.${stableHash(ruleId)}"

    fun resultGroupKey(ruleId: String?): String =
        if (ruleId.isNullOrBlank()) "$GROUP_PREFIX.results"
        else "$GROUP_PREFIX.result.${stableHash(ruleId)}"

    fun resultNotificationId(ruleId: String?): Int =
        if (ruleId.isNullOrBlank()) RESULT_SUMMARY_NOTIFICATION_ID
        else 2000 + (Math.floorMod(ruleId.hashCode(), 100_000))

    fun progressNotificationId(phase: SyncPhase): Int =
        if (phase == SyncPhase.PAUSED) PAUSED_NOTIFICATION_ID else PROGRESS_NOTIFICATION_ID

    /**
     * Stale progress notification IDs that must be cancelled before posting
     * [content]; keeps the paused (1003) and ongoing progress (1001) slots from
     * showing stale duplicate state after pause/resume/cancel transitions.
     */
    fun staleNotificationIdsFor(content: NotificationContent): List<Int> =
        when (content.notificationId) {
            PROGRESS_NOTIFICATION_ID -> listOf(PAUSED_NOTIFICATION_ID)
            PAUSED_NOTIFICATION_ID -> listOf(PROGRESS_NOTIFICATION_ID)
            else -> emptyList()
        }

    fun buildProgress(snapshot: SyncProgressSnapshot, hideContent: Boolean): NotificationContent {
        val safe = snapshot.forNotification(hideContent)
        val ruleName = safe.ruleName?.trim()?.takeIf { it.isNotEmpty() }
        val path = safe.currentRelativePath?.trim()?.takeIf { it.isNotEmpty() }
        val phase = snapshot.phase
        val hashing = snapshot.hashing && phase == SyncPhase.SCANNING
        val title = when (phase) {
            SyncPhase.PAUSED -> if (ruleName != null) "Sync paused: $ruleName" else "Sync paused"
            SyncPhase.CANCELLED -> if (ruleName != null) "Sync cancelled: $ruleName" else "Sync cancelled"
            SyncPhase.DONE -> if (ruleName != null) "Sync finished: $ruleName" else "WebDAV Sync finished"
            SyncPhase.SCANNING -> when {
                hashing -> if (ruleName != null) "Hashing local files: $ruleName" else "Hashing local files…"
                ruleName != null -> "Scanning: $ruleName"
                else -> "Syncing…"
            }
            SyncPhase.UPLOADING -> when {
                path != null -> "Uploading $path"
                ruleName != null -> "Uploading: $ruleName"
                else -> "Uploading files…"
            }
            SyncPhase.DOWNLOADING -> when {
                path != null -> "Downloading $path"
                ruleName != null -> "Downloading: $ruleName"
                else -> "Downloading files…"
            }
            SyncPhase.DELETING -> when {
                path != null -> "Deleting $path"
                ruleName != null -> "Deleting: $ruleName"
                else -> "Deleting files…"
            }
            SyncPhase.CONFLICT -> when {
                path != null -> "Conflict: $path"
                ruleName != null -> "Resolving conflicts: $ruleName"
                else -> "Resolving conflicts…"
            }
            SyncPhase.IDLE -> "WebDAV Sync"
        }

        val parts = mutableListOf<String>()
        val status = when (phase) {
            SyncPhase.SCANNING -> if (hashing) {
                val total = snapshot.hashFilesTotal?.coerceAtLeast(0)
                val rawDone = (snapshot.hashFilesCompleted ?: 0).coerceAtLeast(0)
                val done = if (total != null) rawDone.coerceIn(0, total) else rawDone
                if (total != null) "Hashing local files $done/$total" else "Hashing local files"
            } else {
                "Scanning files"
            }
            SyncPhase.UPLOADING -> "Uploading"
            SyncPhase.DOWNLOADING -> "Downloading"
            SyncPhase.DELETING -> "Deleting"
            SyncPhase.CONFLICT -> "Resolving conflicts"
            SyncPhase.PAUSED -> "Paused — progress saved"
            SyncPhase.CANCELLED -> "Cancelled — completed files saved"
            SyncPhase.DONE -> "Finished"
            SyncPhase.IDLE -> "Idle"
        }
        if (phase == SyncPhase.UPLOADING || phase == SyncPhase.DOWNLOADING ||
            phase == SyncPhase.DELETING || phase == SyncPhase.CONFLICT
        ) {
            if (path != null) parts += "$status $path" else parts += status
        } else {
            parts += status
        }
        if (snapshot.currentRuleIndex > 0 && snapshot.rulesTotal > 1) {
            parts += "Rule ${snapshot.currentRuleIndex}/${snapshot.rulesTotal}"
        }
        if (snapshot.queuedRules > 0) {
            parts += "${snapshot.queuedRules} queued"
        }
        if (!hashing) progressSummary(snapshot)?.let { parts += it }
        if (snapshot.errors > 0) parts += "errors ${snapshot.errors}"
        val text = parts.joinToString(" · ")

        val bar = progressBar(snapshot, phase)
        val actions = when (phase) {
            SyncPhase.PAUSED -> listOf(NotificationAction.RESUME, NotificationAction.CANCEL)
            SyncPhase.CANCELLED, SyncPhase.DONE -> emptyList()
            else -> listOf(NotificationAction.PAUSE, NotificationAction.CANCEL)
        }
        return NotificationContent(
            channelId = PROGRESS_CHANNEL_ID,
            notificationId = progressNotificationId(phase),
            groupKey = progressGroupKey(safe.ruleId),
            groupSummary = false,
            title = title,
            text = text,
            bigText = text,
            ongoing = phase != SyncPhase.CANCELLED && phase != SyncPhase.DONE,
            autoCancel = phase == SyncPhase.DONE || phase == SyncPhase.CANCELLED,
            silent = true,
            showProgress = bar.show,
            indeterminate = bar.indeterminate,
            progressCurrent = bar.current,
            progressMax = bar.max,
            actions = actions,
        )
    }

    fun buildResult(
        summary: RunSummary,
        hideContent: Boolean,
        ruleId: String? = null,
        ruleName: String? = null,
    ): NotificationContent {
        val rawRuleName = ruleName ?: summary.safetyRuleName
        val safeName = if (hideContent) null else rawRuleName?.trim()?.takeIf { it.isNotEmpty() }
        val clean = summary.errors == 0 && summary.conflicts == 0 && !summary.safetyBlocked
        val baseTitle = if (clean) "WebDAV Sync finished" else "WebDAV Sync needs attention"
        val title = if (safeName != null) "$baseTitle: $safeName" else baseTitle
        val text = buildString {
            if (summary.safetyBlocked) {
                val pct = com.webdavsync.sync.SafetyBrake.formatPercent(summary.safetyPercent)
                val ruleLabel = if (!hideContent) {
                    summary.safetyRuleName?.trim()?.takeIf { it.isNotEmpty() }?.let { " for $it" }.orEmpty()
                } else {
                    ""
                }
                append("Blocked by safety brake$ruleLabel: ${summary.safetyDeleteCount} destructive operation(s) " +
                    "($pct of ${summary.safetyTotalCount} items); this rule's files were not changed")
                val otherChanges = summary.uploaded > 0 || summary.downloaded > 0 ||
                    summary.deletedExpired > 0 || summary.conflicts > 0
                if (otherChanges) append("; other rules in the same run may have completed")
            } else {
                append("Uploaded ${summary.uploaded}, downloaded ${summary.downloaded}")
            }
            if (summary.conflicts > 0) append(", conflicts ${summary.conflicts}")
            if (summary.errors > 0) append(", errors ${summary.errors}")
            if (summary.quotaBlockedUploads > 0) {
                append(", quota-blocked uploads ${summary.quotaBlockedUploads}")
            }
            if (summary.deletedExpired > 0) append(", expired-deleted ${summary.deletedExpired}")
        }
        val hint = when {
            summary.safetyBlocked -> {
                val reason = summary.safetyReason
                if (reason == SafetyReason.ROOT_PROTECTED.name || reason == SafetyReason.UNSAFE_PATH.name) {
                    "Open the app to review the blocked path/root target. Path/root safety cannot be " +
                        "bypassed or approved away; rename or remove the unsafe entry."
                } else {
                    "Open the app to review the blocked rule. This rule's files were not deleted; " +
                        "confirm the one-shot approval or change the rule if intended. " +
                        "Earlier rules in the same run may have completed."
                }
            }
            summary.quotaBlockedUploads > 0 -> {
                val quotaHint = quotaRemediationHint(summary).orEmpty()
                if (summary.errors > summary.quotaBlockedUploads) {
                    "$quotaHint Check Logs for other errors."
                } else {
                    quotaHint
                }
            }
            summary.errors > 0 -> REMEDIATION_HINT
            summary.conflicts > 0 -> "Open the app to review and resolve conflicts."
            else -> null
        }
        val actions = buildList {
            if (summary.conflicts > 0) add(NotificationAction.CONFLICT_REVIEW)
            if (summary.errors > 0) add(NotificationAction.RETRY)
        }
        return NotificationContent(
            channelId = RESULT_CHANNEL_ID,
            notificationId = resultNotificationId(ruleId),
            groupKey = resultGroupKey(ruleId),
            groupSummary = ruleId.isNullOrBlank(),
            title = title,
            text = text,
            bigText = if (hint != null) "$text\n$hint" else text,
            ongoing = false,
            autoCancel = true,
            silent = false,
            showProgress = false,
            actions = actions,
            errorRemediationHint = hint,
        )
    }

    /** Pure byte/ETA/speed summary used in notification text. */
    private fun progressSummary(snapshot: SyncProgressSnapshot): String? {
        val parts = mutableListOf<String>()
        val filesTotal = snapshot.filesTotal
        val filesDone = snapshot.filesCompleted
        if (filesTotal != null) {
            if (filesDone != null) parts += "$filesDone/$filesTotal files" else parts += "$filesTotal files"
        } else if (filesDone != null && filesDone > 0) {
            parts += "$filesDone files"
        }
        val bytesTotal = snapshot.bytesTotal
        val bytesDone = snapshot.bytesTransferred
        if (bytesTotal != null && bytesTotal > 0L && bytesDone != null) {
            parts += "${TransferProgressTracker.formatBytes(bytesDone)}/${TransferProgressTracker.formatBytes(bytesTotal)}"
        } else if (bytesDone != null && bytesDone > 0L) {
            parts += TransferProgressTracker.formatBytes(bytesDone)
        }
        if (snapshot.phase != SyncPhase.PAUSED && snapshot.phase != SyncPhase.CANCELLED &&
            snapshot.speedBytesPerSec > 0L
        ) {
            parts += "${TransferProgressTracker.formatBytes(snapshot.speedBytesPerSec)}/s"
        }
        if (snapshot.etaSeconds != null && snapshot.phase != SyncPhase.DONE &&
            snapshot.phase != SyncPhase.CANCELLED
        ) {
            parts += "ETA ${formatEta(snapshot.etaSeconds)}"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private data class Bar(
        val show: Boolean,
        val indeterminate: Boolean,
        val current: Long,
        val max: Long,
    )

    private fun progressBar(snapshot: SyncProgressSnapshot, phase: SyncPhase): Bar {
        val show = phase == SyncPhase.IDLE || phase == SyncPhase.SCANNING ||
            phase == SyncPhase.UPLOADING || phase == SyncPhase.DOWNLOADING ||
            phase == SyncPhase.DELETING || phase == SyncPhase.CONFLICT || phase == SyncPhase.PAUSED
        if (!show) return Bar(false, false, 0L, 0L)
        if (snapshot.hashing && phase == SyncPhase.SCANNING) {
            val hashTotal = snapshot.hashFilesTotal
            if (hashTotal != null && hashTotal > 0) {
                val current = (snapshot.hashFilesCompleted ?: 0).coerceIn(0, hashTotal)
                return Bar(true, false, current.toLong(), hashTotal.toLong())
            }
            return Bar(true, true, 0L, 0L)
        }
        val bytesTotal = snapshot.bytesTotal
        if (bytesTotal != null && bytesTotal > 0L) {
            val current = (snapshot.bytesTransferred ?: 0L).coerceIn(0L, bytesTotal)
            return Bar(true, false, current, bytesTotal)
        }
        val filesTotal = snapshot.filesTotal
        if (filesTotal != null && filesTotal > 0) {
            val current = (snapshot.filesCompleted ?: 0).coerceIn(0, filesTotal).toLong()
            return Bar(true, false, current, filesTotal.toLong())
        }
        return Bar(true, true, 0L, 0L)
    }

    private fun formatEta(seconds: Long): String {
        if (seconds < 0L) return "?"
        if (seconds < 60L) return "${seconds}s"
        val minutes = seconds / 60L
        val secs = seconds % 60L
        if (minutes < 60L) return if (secs == 0L) "${minutes}m" else "${minutes}m ${secs}s"
        val hours = minutes / 60L
        val mins = minutes % 60L
        return if (mins == 0L) "${hours}h" else "${hours}h ${mins}m"
    }

    private fun stableHash(value: String): String =
        Integer.toHexString(value.hashCode())
}

/**
 * Pure decision for posting non-terminal progress updates from the worker's
 * tracker listener. Cancel is terminal and must never be followed by stale
 * progress notifications; paused/done/cancelled phases are posted explicitly
 * by the worker/summary paths instead.
 */
object NotificationUpdatePolicy {
    fun shouldPostProgress(
        snapshot: SyncProgressSnapshot,
        controlCancelled: Boolean,
        updatesAllowed: Boolean,
        foreground: Boolean,
        registered: Boolean,
    ): Boolean {
        if (controlCancelled || !updatesAllowed || !foreground || !registered) return false
        return snapshot.phase != SyncPhase.PAUSED &&
            snapshot.phase != SyncPhase.DONE &&
            snapshot.phase != SyncPhase.CANCELLED
    }
}

/**
 * Pure per-rule notification preference filter (preserves legacy behavior).
 * Result notifications are app-level aggregate summaries only: [RunSummary]
 * carries no per-rule outcome list, so per-folder notify* flags decide whether
 * the aggregate summary is posted (any rule matching the outcome kind enables
 * it). Per-rule result notifications remain a documented limitation rather
 * than posting partial/incorrect per-rule counts.
 */
object WorkerNotificationPolicy {
    fun shouldNotify(rules: List<FolderRule>, summary: RunSummary): Boolean {
        if (summary.skippedBusy || summary.paused || summary.cancelled) return false
        val cleanRun = summary.errors == 0 && summary.conflicts == 0 && !summary.safetyBlocked
        val anyPerFolder = rules.any { it.perFolderConditions }
        return !anyPerFolder || when {
            !cleanRun -> rules.any { !it.perFolderConditions || it.notifyErrors }
            summary.uploaded + summary.downloaded > 0 ->
                rules.any { !it.perFolderConditions || it.notifySuccess || it.notifyChanges }
            else -> rules.any { !it.perFolderConditions || it.notifySuccess }
        }
    }
}
