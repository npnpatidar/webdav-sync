package com.webdavsync.ui

import com.webdavsync.sync.ActiveTransferSnapshot
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferSource
import java.util.Locale

/**
 * Pure presentation helpers for the in-app active transfer dashboard
 * (XFER-02/03, AUTO-07 UI). No Android imports so formatting, progress math,
 * button visibility, redaction and card-model decisions are JVM-testable.
 */
object TransferUi {

    data class ProgressBarModel(
        val determinate: Boolean,
        val current: Long,
        val max: Long,
        val percent: Int?,
    )

    data class TransferCardModel(
        val visible: Boolean,
        val title: String,
        val phaseLabel: String,
        val statusText: String,
        val hashingLabel: String?,
        val currentPath: String?,
        val queueLabel: String?,
        val sourceLabel: String,
        val filesLabel: String?,
        val bytesLabel: String?,
        val percentLabel: String?,
        val speedLabel: String?,
        val etaLabel: String?,
        val errorsLabel: String?,
        val errorDetails: List<String>,
        val progressBar: ProgressBarModel,
        val paused: Boolean,
        val resumeStartsNewRun: Boolean,
        val canPause: Boolean,
        val canResume: Boolean,
        val canCancel: Boolean,
        val startedAtMs: Long,
        val source: TransferSource,
    ) {
        companion object {
            val HIDDEN = TransferCardModel(
                visible = false,
                title = "",
                phaseLabel = "",
                statusText = "",
                hashingLabel = null,
                currentPath = null,
                queueLabel = null,
                sourceLabel = "",
                filesLabel = null,
                bytesLabel = null,
                percentLabel = null,
                speedLabel = null,
                etaLabel = null,
                errorsLabel = null,
                errorDetails = emptyList(),
                progressBar = ProgressBarModel(false, 0L, 0L, null),
                paused = false,
                resumeStartsNewRun = false,
                canPause = false,
                canResume = false,
                canCancel = false,
                startedAtMs = 0L,
                source = TransferSource.PERIODIC,
            )
        }
    }

    fun phaseLabel(phase: SyncPhase): String = when (phase) {
        SyncPhase.IDLE -> "Idle"
        SyncPhase.SCANNING -> "Scanning"
        SyncPhase.UPLOADING -> "Uploading"
        SyncPhase.DOWNLOADING -> "Downloading"
        SyncPhase.DELETING -> "Deleting"
        SyncPhase.CONFLICT -> "Resolving conflicts"
        SyncPhase.DONE -> "Finished"
        SyncPhase.PAUSED -> "Paused"
        SyncPhase.CANCELLED -> "Cancelled"
    }

    fun sourceLabel(source: TransferSource): String = when (source) {
        TransferSource.PERIODIC -> "Scheduled sync"
        TransferSource.MANUAL -> "Manual sync"
        TransferSource.RETRY -> "Retry"
        TransferSource.AUTOMATION -> "Automation"
    }

    /**
     * Binary byte formatting used by the dashboard (unknown/negative becomes a
     * dash). Promotes units when rounding reaches 1024 so e.g. 1048575 bytes
     * renders as "1.0 MiB", never "1024.0 KiB".
     */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "—"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024.0
        var index = 0
        while (index < units.lastIndex) {
            val factor = if (value >= 100.0) 1.0 else 10.0
            val rounded = Math.round(value * factor) / factor
            if (value >= 1024.0 || rounded >= 1024.0) {
                value /= 1024.0
                index++
            } else {
                break
            }
        }
        return if (value >= 100.0) {
            String.format(Locale.US, "%.0f %s", value, units[index])
        } else {
            String.format(Locale.US, "%.1f %s", value, units[index])
        }
    }

    /** Null when speed is unknown/zero so the UI can omit a noisy label. */
    fun formatSpeed(bytesPerSecond: Long): String? {
        if (bytesPerSecond <= 0L) return null
        return "${formatBytes(bytesPerSecond)}/s"
    }

    /** Human-readable ETA; null when unknown. */
    fun formatEta(seconds: Long?): String? {
        if (seconds == null || seconds < 0L) return null
        if (seconds < 60L) return "${seconds}s"
        val minutes = seconds / 60L
        val secs = seconds % 60L
        if (minutes < 60L) return if (secs == 0L) "${minutes}m" else "${minutes}m ${secs}s"
        val hours = minutes / 60L
        val mins = minutes % 60L
        if (hours < 24L) return if (mins == 0L) "${hours}h" else "${hours}h ${mins}m"
        val days = hours / 24L
        val hrs = hours % 24L
        return if (hrs == 0L) "${days}d" else "${days}d ${hrs}h"
    }

    /**
     * Overall determinate bar prefers bytes when a positive byte total is
     * known, then file totals; otherwise indeterminate (never divide by zero).
     */
    fun progressBar(snapshot: SyncProgressSnapshot): ProgressBarModel {
        if (snapshot.hashing && snapshot.phase == SyncPhase.SCANNING) {
            val hashTotal = snapshot.hashFilesTotal
            if (hashTotal != null && hashTotal > 0) {
                val current = (snapshot.hashFilesCompleted ?: 0).coerceIn(0, hashTotal).toLong()
                return ProgressBarModel(
                    determinate = true,
                    current = current,
                    max = hashTotal.toLong(),
                    percent = ((current.toDouble() / hashTotal.toDouble()) * 100.0).toInt().coerceIn(0, 100),
                )
            }
            return ProgressBarModel(determinate = false, current = 0L, max = 0L, percent = null)
        }
        val bytesTotal = snapshot.bytesTotal
        if (bytesTotal != null && bytesTotal > 0L) {
            val current = (snapshot.bytesTransferred ?: 0L).coerceIn(0L, bytesTotal)
            return ProgressBarModel(
                determinate = true,
                current = current,
                max = bytesTotal,
                percent = ((current.toDouble() / bytesTotal.toDouble()) * 100.0).toInt().coerceIn(0, 100),
            )
        }
        val filesTotal = snapshot.filesTotal
        if (filesTotal != null && filesTotal > 0) {
            val current = (snapshot.filesCompleted ?: 0).coerceIn(0, filesTotal).toLong()
            return ProgressBarModel(
                determinate = true,
                current = current,
                max = filesTotal.toLong(),
                percent = ((current.toDouble() / filesTotal.toDouble()) * 100.0).toInt().coerceIn(0, 100),
            )
        }
        return ProgressBarModel(determinate = false, current = 0L, max = 0L, percent = null)
    }

    private fun redacted(text: String?, context: SecurityUi.RedactionUiContext?): String? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return context?.let { SecurityUi.redactTextForDisplay(trimmed, it) } ?: trimmed
    }

    /**
     * Builds the dashboard model from the hub snapshot. Paths/rule names and
     * the optional last-log detail are passed through the existing display
     * redaction context so privacy settings (PATHS/STRICT) hide them exactly
     * like logs; in-app UI still shows progress/counts (unlike notification
     * content hiding, which is a separate notification-only setting).
     */
    fun cardModel(
        active: ActiveTransferSnapshot?,
        redactionContext: SecurityUi.RedactionUiContext? = null,
        lastLogMessage: String? = null,
    ): TransferCardModel {
        if (active == null) return TransferCardModel.HIDDEN
        val snapshot = active.progress
        val terminal = active.cancelled || snapshot.phase == SyncPhase.DONE ||
            snapshot.phase == SyncPhase.CANCELLED || snapshot.phase == SyncPhase.IDLE
        // A terminal snapshot never becomes a paused card just because a stale
        // paused flag is set; only non-terminal runs/retained pauses are shown.
        val paused = !terminal && (active.paused || snapshot.phase == SyncPhase.PAUSED)
        val visible = !terminal && (active.isActive || paused)
        if (!visible) return TransferCardModel.HIDDEN

        val ruleName = redacted(snapshot.ruleName ?: snapshot.ruleId, redactionContext)
        val path = redacted(snapshot.currentRelativePath, redactionContext)
        val hashingLabel = if (snapshot.phase == SyncPhase.SCANNING) {
            SyncPresentation.hashingProgressLabel(snapshot)
        } else {
            null
        }
        val status = when {
            paused && snapshot.phase != SyncPhase.PAUSED -> "Pausing after the current file…"
            snapshot.phase == SyncPhase.PAUSED -> "Paused — progress saved"
            hashingLabel != null -> hashingLabel
            snapshot.phase == SyncPhase.SCANNING -> "Scanning files…"
            snapshot.phase == SyncPhase.UPLOADING ->
                if (path != null) "Uploading $path" else "Uploading files…"
            snapshot.phase == SyncPhase.DOWNLOADING ->
                if (path != null) "Downloading $path" else "Downloading files…"
            snapshot.phase == SyncPhase.DELETING ->
                if (path != null) "Deleting $path" else "Deleting files…"
            snapshot.phase == SyncPhase.CONFLICT ->
                if (path != null) "Resolving conflict: $path" else "Resolving conflicts…"
            snapshot.phase == SyncPhase.DONE -> "Finished"
            snapshot.phase == SyncPhase.CANCELLED -> "Cancelled — completed files saved"
            else -> "Starting sync…"
        }
        val phase = when {
            paused && snapshot.phase != SyncPhase.PAUSED -> "Pausing…"
            else -> phaseLabel(snapshot.phase)
        }
        val queueParts = buildList {
            if (snapshot.currentRuleIndex > 0 && snapshot.rulesTotal > 0) {
                add("Rule ${snapshot.currentRuleIndex}/${snapshot.rulesTotal}")
            } else if (snapshot.rulesTotal > 0) {
                add("${snapshot.rulesTotal} rule${if (snapshot.rulesTotal == 1) "" else "s"}")
            }
            if (snapshot.queuedRules > 0) add("${snapshot.queuedRules} queued")
        }
        val filesTotal = snapshot.filesTotal
        val filesDone = snapshot.filesCompleted
        val filesLabel = when {
            filesTotal != null -> "${filesDone ?: 0}/$filesTotal files"
            filesDone != null && filesDone > 0 -> "$filesDone files processed"
            else -> null
        }
        val bytesDone = snapshot.bytesTransferred
        val bytesTotal = snapshot.bytesTotal
        val bytesLabel = when {
            bytesTotal != null && bytesTotal > 0L ->
                "${formatBytes(bytesDone ?: 0L)} / ${formatBytes(bytesTotal)}"
            bytesTotal != null && bytesDone != null -> "${formatBytes(bytesDone)} of 0 B"
            bytesDone != null && bytesDone > 0L -> "${formatBytes(bytesDone)} transferred"
            else -> null
        }
        val bar = progressBar(snapshot)
        val percentLabel = bar.percent?.let { "$it%" }
        val speedLabel = if (paused || snapshot.phase == SyncPhase.DONE ||
            snapshot.phase == SyncPhase.CANCELLED
        ) {
            null
        } else {
            formatSpeed(snapshot.speedBytesPerSec)
        }
        val etaLabel = when {
            paused || snapshot.phase == SyncPhase.CANCELLED -> null
            snapshot.phase == SyncPhase.DONE -> "ETA 0s"
            snapshot.etaSeconds != null -> formatEta(snapshot.etaSeconds)?.let { "ETA $it" }
            else -> null
        }
        val errorsLabel = if (snapshot.errors > 0) {
            "${snapshot.errors} error${if (snapshot.errors == 1) "" else "s"}"
        } else {
            null
        }
        val detailLog = redacted(lastLogMessage, redactionContext)
        val details = buildList {
            if (snapshot.errors > 0) {
                add("${snapshot.errors} error${if (snapshot.errors == 1) "" else "s"} reported in this run.")
            }
            if (detailLog != null) add(detailLog)
        }
        val canPause = !paused && !terminal
        val canResume = paused && !terminal
        val canCancel = !terminal && (canPause || paused)
        return TransferCardModel(
            visible = true,
            title = ruleName ?: "Active sync",
            phaseLabel = phase,
            statusText = status,
            hashingLabel = hashingLabel,
            currentPath = path,
            queueLabel = queueParts.takeIf { it.isNotEmpty() }?.joinToString(" · "),
            sourceLabel = sourceLabel(active.source),
            filesLabel = filesLabel,
            bytesLabel = bytesLabel,
            percentLabel = percentLabel,
            speedLabel = speedLabel,
            etaLabel = etaLabel,
            errorsLabel = errorsLabel,
            errorDetails = details,
            progressBar = bar,
            paused = paused,
            resumeStartsNewRun = paused && active.control == null,
            canPause = canPause,
            canResume = canResume,
            canCancel = canCancel,
            startedAtMs = active.startedAtMs,
            source = active.source,
        )
    }
}
