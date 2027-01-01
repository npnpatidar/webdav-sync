package com.webdavsync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.ceil

/** High-level phase shown in progress UI/notifications (XFER-02/03). */
enum class SyncPhase {
    IDLE,
    SCANNING,
    UPLOADING,
    DOWNLOADING,
    DELETING,
    CONFLICT,
    DONE,
    PAUSED,
    CANCELLED,
}

/**
 * Immutable progress snapshot for one sync run (pure JVM, no Android).
 * File/byte totals are for the current rule run; rule index/queue fields
 * describe sequential rule execution (parallel transfers remain future
 * XFER-01 work). Nullable totals mean "unknown" so callers never divide by
 * zero or show a misleading percentage.
 */
data class SyncProgressSnapshot(
    val phase: SyncPhase = SyncPhase.IDLE,
    val ruleId: String? = null,
    val ruleName: String? = null,
    val currentRelativePath: String? = null,
    /** 1-based index of the running rule; 0 when no rule is active. */
    val currentRuleIndex: Int = 0,
    val rulesTotal: Int = 0,
    /** Eligible rules waiting behind the current rule. */
    val queuedRules: Int = 0,
    val filesCompleted: Int? = null,
    val filesTotal: Int? = null,
    /** Overall bytes completed (including current-file progress) across this rule. */
    val bytesTransferred: Long? = null,
    /** Overall bytes planned for this rule; null when any planned size is unknown. */
    val bytesTotal: Long? = null,
    val currentFileBytes: Long = 0L,
    val currentFileTotal: Long? = null,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long? = null,
    val errors: Int = 0,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val conflicts: Int = 0,
    val deletedExpired: Int = 0,
    /** SYNC-01: true while hashing local files into the progressive hash baseline/cache. */
    val hashing: Boolean = false,
    val hashFilesCompleted: Int? = null,
    val hashFilesTotal: Int? = null,
    val updatedAtMs: Long = 0L,
) {
    /**
     * SEC-04 notification privacy: when [hideContent] is true, strip rule
     * identifiers/names and current relative paths so notification builders
     * cannot display them.
     */
    fun forNotification(hideContent: Boolean): SyncProgressSnapshot =
        if (!hideContent) this
        else copy(ruleId = null, ruleName = null, currentRelativePath = null)
}

/**
 * Pure testable progress tracker with injected clock. Listener updates are
 * throttled to at most one per [minUpdateIntervalMs] (default 1 s); terminal
 * events (pause/resume/cancel/done) are delivered immediately so actions and
 * completion summaries are not delayed. Speed is average bytes/second over
 * the active transfer time (paused time is excluded on resume), avoiding
 * divide-by-zero for zero elapsed time or unknown/zero totals.
 */
/**
 * ARCH-03 Slice B1 per-active-transfer contribution for multi-file progress.
 * [relativePath] is null only for a legacy implicit update after pause/cancel.
 */
data class ActiveFileProgress(
    val relativePath: String?,
    val phase: SyncPhase? = null,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long? = null,
)

/**
 * Aggregate multi-active snapshot bounded to
 * [TransferProgressTracker.MAX_ACTIVE_TRANSFERS] entries in deterministic
 * start order. Single-file [SyncProgressSnapshot] fields remain the canonical
 * UI/notification input; this API exposes per-job contributions for future
 * parallel workers/tests without changing sequential output.
 */
data class MultiTransferProgressSnapshot(
    val activeTransfers: List<ActiveFileProgress>,
    val activeCount: Int,
    val bytesTransferred: Long?,
    val bytesTotal: Long?,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
    val filesCompleted: Int?,
    val filesTotal: Int?,
    val errors: Int,
    val updatedAtMs: Long,
)

/**
 * Pure testable progress tracker with injected clock. Listener updates are
 * throttled to at most one per [minUpdateIntervalMs] (default 1 s); terminal
 * events (pause/resume/cancel/done) are delivered immediately so actions and
 * completion summaries are not delayed. Speed is average bytes/second over
 * the active transfer time (paused time is excluded on resume), avoiding
 * divide-by-zero for zero elapsed time or unknown/zero totals.
 *
 * ARCH-03 Slice B1: all state is guarded by a single monitor and the tracker
 * internally keeps per-job active contributions (bounded to
 * [MAX_ACTIVE_TRANSFERS]), so concurrent `startTransfer`/`updateTransferBytes`/
 * `completeTransfer`/`failTransfer`/`abandonTransfer` calls cannot lose bytes
 * or corrupt counters. The legacy single-file methods retain their exact
 * sequential semantics and snapshot fields/notifications/UI output; [activeTransfers]
 * and [multiSnapshot] expose the multi-active view.
 */
class TransferProgressTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val minUpdateIntervalMs: Long = 1_000L,
    private val listener: ((SyncProgressSnapshot) -> Unit)? = null,
) {
    private data class ActiveJob(
        val jobId: String,
        val relativePath: String?,
        val phase: SyncPhase?,
        val totalBytes: Long?,
        var bytesTransferred: Long,
        val sequence: Long,
    )

    private val lock = Any()
    private var snapshot = SyncProgressSnapshot()
    private var lastEmitAtMs: Long? = null
    private var bytesCommitted: Long = 0L
    private var speedStartMs: Long? = null
    private var pausedAtMs: Long? = null
    private var phaseBeforePause: SyncPhase? = null
    private val activeJobs = LinkedHashMap<String, ActiveJob>()
    private var nextActiveSequence: Long = 0L
    private var nextJobNumber: Long = 0L

    fun latest(): SyncProgressSnapshot = synchronized(lock) { snapshot }

    /** Current active transfer contributions in deterministic start order. */
    fun activeTransfers(): List<ActiveFileProgress> = synchronized(lock) { activeProgressLocked() }

    /** Aggregate multi-active snapshot (bounded active list, deterministic order). */
    fun multiSnapshot(): MultiTransferProgressSnapshot = synchronized(lock) {
        MultiTransferProgressSnapshot(
            activeTransfers = activeProgressLocked(),
            activeCount = activeJobs.size,
            bytesTransferred = snapshot.bytesTransferred,
            bytesTotal = snapshot.bytesTotal,
            speedBytesPerSec = snapshot.speedBytesPerSec,
            etaSeconds = snapshot.etaSeconds,
            filesCompleted = snapshot.filesCompleted,
            filesTotal = snapshot.filesTotal,
            errors = snapshot.errors,
            updatedAtMs = snapshot.updatedAtMs,
        )
    }

    /** Active contribution for one job id, or null when not active. */
    fun activeTransfer(jobId: String): ActiveFileProgress? = synchronized(lock) {
        activeJobs[jobId]?.let { progressOf(it) }
    }

    private fun activeProgressLocked(): List<ActiveFileProgress> =
        activeJobs.values
            .sortedBy { it.sequence }
            .take(MAX_ACTIVE_TRANSFERS)
            .map { progressOf(it) }

    private fun progressOf(job: ActiveJob): ActiveFileProgress = ActiveFileProgress(
        relativePath = job.relativePath,
        phase = job.phase,
        bytesTransferred = job.bytesTransferred.coerceAtLeast(0L),
        totalBytes = job.totalBytes,
    )

    private fun activeSumLocked(): Long {
        var sum = 0L
        for (job in activeJobs.values) {
            sum = safeAdd(sum, job.bytesTransferred.coerceAtLeast(0L))
        }
        return sum
    }

    private fun primaryActiveLocked(): ActiveJob? =
        activeJobs.values.minByOrNull { it.sequence }

    private fun applyPrimaryFieldsLocked(current: SyncProgressSnapshot): SyncProgressSnapshot {
        // A paused snapshot never exposes an active-file indicator while the
        // active jobs themselves are retained across pause/resume.
        if (current.phase == SyncPhase.PAUSED) {
            return current.copy(
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
            )
        }
        val primary = primaryActiveLocked()
        return current.copy(
            currentRelativePath = primary?.relativePath,
            currentFileBytes = primary?.bytesTransferred?.coerceAtLeast(0L) ?: 0L,
            currentFileTotal = primary?.totalBytes,
        )
    }

    private fun nextJobId(): String = synchronized(lock) { nextJobIdLocked() }

    private fun nextJobIdLocked(): String = "job-${nextJobNumber++}"

    private fun addActiveLocked(job: ActiveJob): Boolean {
        if (job.jobId !in activeJobs && activeJobs.size >= MAX_ACTIVE_TRANSFERS) {
            // Reject overflow instead of silently evicting an active job:
            // eviction would lose its later completion/error accounting.
            return false
        }
        activeJobs[job.jobId] = job
        return true
    }

    /** Starts a new run with [rulesTotal] eligible rules queued. */
    fun startRun(rulesTotal: Int) {
        val now = clock()
        val total = rulesTotal.coerceAtLeast(0)
        mutate(force = true) {
            bytesCommitted = 0L
            pausedAtMs = null
            phaseBeforePause = null
            speedStartMs = now
            activeJobs.clear()
            nextActiveSequence = 0L
            SyncProgressSnapshot(
                phase = SyncPhase.SCANNING,
                rulesTotal = total,
                queuedRules = total,
                filesCompleted = 0,
                updatedAtMs = now,
            )
        }
    }

    /** Starts a rule (1-based [currentRuleIndex]) and resets per-rule progress. */
    fun startRule(
        ruleId: String,
        ruleName: String,
        currentRuleIndex: Int,
        rulesTotal: Int,
        queuedRules: Int,
    ) {
        val now = clock()
        mutate(force = false) { current ->
            bytesCommitted = 0L
            pausedAtMs = null
            phaseBeforePause = null
            speedStartMs = now
            activeJobs.clear()
            nextActiveSequence = 0L
            current.copy(
                phase = SyncPhase.SCANNING,
                ruleId = ruleId,
                ruleName = ruleName,
                currentRelativePath = null,
                currentRuleIndex = currentRuleIndex.coerceAtLeast(0),
                rulesTotal = rulesTotal.coerceAtLeast(0),
                queuedRules = queuedRules.coerceAtLeast(0),
                filesCompleted = 0,
                filesTotal = null,
                bytesTransferred = 0L,
                bytesTotal = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                etaSeconds = null,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /**
     * SYNC-01 progressive hash baseline phase: reported while local files are
     * being hashed (or cache hits counted) during scanning/planning. Reuses
     * [SyncPhase.SCANNING] so existing phase consumers/notifications remain
     * compatible; [SyncProgressSnapshot.hashing] plus counts let UI helpers
     * show distinct hashing progress. Updates are throttled like all other
     * progress mutations.
     */
    fun startHashing(totalFiles: Int) {
        val now = clock()
        val total = totalFiles.coerceAtLeast(0)
        mutate(force = false) { current ->
            if (speedStartMs == null) speedStartMs = now
            if (current.phase == SyncPhase.PAUSED || current.phase == SyncPhase.CANCELLED) {
                current.copy(updatedAtMs = now)
            } else {
                current.copy(
                    phase = SyncPhase.SCANNING,
                    hashing = true,
                    hashFilesCompleted = 0,
                    hashFilesTotal = total,
                    updatedAtMs = now,
                )
            }
        }
    }

    fun updateHashing(completed: Int, totalFiles: Int? = null, currentRelativePath: String? = null) {
        val now = clock()
        mutate(force = false) { current ->
            if (current.phase == SyncPhase.PAUSED || current.phase == SyncPhase.CANCELLED) {
                current.copy(updatedAtMs = now)
            } else {
                val total = (totalFiles ?: current.hashFilesTotal)?.coerceAtLeast(0)
                val done = completed.coerceAtLeast(0).let { value ->
                    if (total != null) value.coerceIn(0, total) else value
                }
                current.copy(
                    hashing = true,
                    hashFilesCompleted = done,
                    hashFilesTotal = total,
                    currentRelativePath = currentRelativePath ?: current.currentRelativePath,
                    updatedAtMs = now,
                )
            }
        }
    }

    fun finishHashing() {
        val now = clock()
        val hadHashing = synchronized(lock) {
            snapshot.hashing || snapshot.hashFilesCompleted != null || snapshot.hashFilesTotal != null
        }
        if (!hadHashing) return
        // Clearing the hashing indicator is a phase transition: emit
        // immediately so UI/notifications never remain stuck on hashing while
        // throttled scanning/plan updates wait for the next interval.
        mutate(force = true) { current ->
            current.copy(
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                currentRelativePath = null,
                updatedAtMs = now,
            )
        }
    }

    /** Records the planned file/byte totals after planning. */
    fun plan(filesTotal: Int, bytesTotal: Long?) {
        val now = clock()
        val totalBytes = bytesTotal?.takeIf { it >= 0L }
        mutate(force = false) { current ->
            bytesCommitted = 0L
            if (speedStartMs == null) speedStartMs = now
            activeJobs.clear()
            nextActiveSequence = 0L
            current.copy(
                filesCompleted = 0,
                filesTotal = filesTotal.coerceAtLeast(0),
                bytesTransferred = 0L,
                bytesTotal = totalBytes,
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /** Starts a file transfer; [phase] null keeps the current phase (delete actions). */
    fun startFile(phase: SyncPhase?, relativePath: String, totalBytes: Long? = null) {
        val now = clock()
        val total = totalBytes?.takeIf { it >= 0L }
        mutate(force = false) { current ->
            bytesCommitted = current.bytesTransferred ?: 0L
            if (speedStartMs == null) speedStartMs = now
            activeJobs.clear()
            activeJobs[LEGACY_JOB_ID] = ActiveJob(
                jobId = LEGACY_JOB_ID,
                relativePath = relativePath,
                phase = phase,
                totalBytes = total,
                bytesTransferred = 0L,
                sequence = nextActiveSequence++,
            )
            current.copy(
                phase = phase ?: current.phase,
                currentRelativePath = relativePath,
                currentFileBytes = 0L,
                currentFileTotal = total,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /**
     * Starts a named active transfer for concurrent/multi-file work. Returns
     * [jobId] (auto-generated when not supplied), or an empty string when the
     * [MAX_ACTIVE_TRANSFERS] bound is full and a new job was rejected (existing
     * active jobs are never silently evicted). Reusing an already-active
     * [jobId] replaces that job and commits its partial bytes. Legacy
     * [startFile] methods remain the sequential single-current-file API and
     * bridge safely with named jobs: legacy updates/completions target the
     * legacy job if present, otherwise the primary (oldest) named job.
     */
    fun startTransfer(
        phase: SyncPhase?,
        relativePath: String,
        totalBytes: Long? = null,
        jobId: String = nextJobId(),
    ): String {
        val now = clock()
        val total = totalBytes?.takeIf { it >= 0L }
        val id = jobId.ifBlank { nextJobId() }
        var accepted = false
        mutate(force = false) { current ->
            val existing = activeJobs[id]
            if (existing == null && activeJobs.size >= MAX_ACTIVE_TRANSFERS) {
                return@mutate current
            }
            if (speedStartMs == null) speedStartMs = now
            if (existing != null) {
                activeJobs.remove(id)
                bytesCommitted = safeAdd(
                    bytesCommitted,
                    existing.bytesTransferred.coerceAtLeast(0L),
                )
            }
            if (!addActiveLocked(
                    ActiveJob(
                        jobId = id,
                        relativePath = relativePath,
                        phase = phase,
                        totalBytes = total,
                        bytesTransferred = 0L,
                        sequence = nextActiveSequence++,
                    ),
                )
            ) {
                return@mutate current
            }
            accepted = true
            val primary = primaryActiveLocked()
            current.copy(
                phase = phase ?: current.phase,
                currentRelativePath = primary?.relativePath ?: current.currentRelativePath,
                currentFileBytes = primary?.bytesTransferred?.coerceAtLeast(0L) ?: 0L,
                currentFileTotal = primary?.totalBytes,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
        return if (accepted) id else ""
    }

    /**
     * Reports cumulative bytes transferred for the current legacy file. If a
     * named job is currently primary (no legacy job), updates that primary job
     * in place instead of creating a duplicate shadow job.
     */
    fun updateCurrentFileBytes(bytes: Long) {
        val now = clock()
        mutate(force = false) { current ->
            val job = activeJobs[LEGACY_JOB_ID]
                ?: primaryActiveLocked()
                ?: ActiveJob(
                    jobId = LEGACY_JOB_ID,
                    relativePath = current.currentRelativePath,
                    phase = null,
                    totalBytes = current.currentFileTotal,
                    bytesTransferred = current.currentFileBytes.coerceAtLeast(0L),
                    sequence = nextActiveSequence++,
                ).also { activeJobs[LEGACY_JOB_ID] = it }
            applyUpdatedBytesLocked(current, job, bytes, now)
        }
    }

    /**
     * Reports cumulative bytes transferred for a named active job. Returns
     * false (no-op) when the job is not active. Updates are monotonic per job
     * and clamped to the job/planned total.
     */
    fun updateTransferBytes(jobId: String, bytes: Long): Boolean {
        val now = clock()
        var updated = false
        mutate(force = false) { current ->
            val job = activeJobs[jobId]
            if (job == null) {
                current
            } else {
                updated = true
                applyUpdatedBytesLocked(current, job, bytes, now)
            }
        }
        return updated
    }

    private fun applyUpdatedBytesLocked(
        current: SyncProgressSnapshot,
        job: ActiveJob,
        bytes: Long,
        now: Long,
    ): SyncProgressSnapshot {
        val requested = bytes.coerceAtLeast(0L)
        // Retries/digest replays/full-200 fallbacks may restart the byte
        // stream from zero; keep progress monotonic for the active job.
        val monotonic = maxOf(job.bytesTransferred.coerceAtLeast(0L), requested)
        val clamped = if (job.totalBytes != null) {
            monotonic.coerceIn(0L, job.totalBytes)
        } else {
            monotonic
        }
        job.bytesTransferred = clamped
        val aggregate = clampToPlannedTotal(
            current,
            safeAdd(bytesCommitted, activeSumLocked()),
        )
        return applyPrimaryFieldsLocked(
            current.copy(
                bytesTransferred = aggregate,
                updatedAtMs = now,
            ),
        )
    }

    /** Removes the legacy job, or the primary named job when legacy is absent. */
    private fun removeCurrentJobLocked(): ActiveJob? {
        activeJobs.remove(LEGACY_JOB_ID)?.let { return it }
        val primary = primaryActiveLocked() ?: return null
        activeJobs.remove(primary.jobId)
        return primary
    }

    /** Completes the current file; [actualBytes] is used when no total was known. */
    fun completeFile(actualBytes: Long? = null) {
        val now = clock()
        mutate(force = false) { current ->
            val job = removeCurrentJobLocked()
            val total = job?.totalBytes ?: current.currentFileTotal
            val currentBytes = job?.bytesTransferred ?: current.currentFileBytes.coerceAtLeast(0L)
            val added = total
                ?: actualBytes?.takeIf { it >= 0L }
                ?: currentBytes
            bytesCommitted = safeAdd(bytesCommitted, added.coerceAtLeast(0L))
            applyPrimaryFieldsLocked(
                current.copy(
                    filesCompleted = (current.filesCompleted ?: 0) + 1,
                    bytesTransferred = clampToPlannedTotal(
                        current,
                        safeAdd(bytesCommitted, activeSumLocked()),
                    ),
                    updatedAtMs = now,
                ),
            )
        }
        drainPendingEmission()
    }

    /**
     * Completes a named active job, committing [actualBytes] (or its known
     * total / current bytes). Returns false when the job is not active.
     */
    fun completeTransfer(jobId: String, actualBytes: Long? = null): Boolean {
        val now = clock()
        var completed = false
        mutate(force = false) { current ->
            val job = activeJobs.remove(jobId)
            if (job == null) {
                current
            } else {
                completed = true
                val added = job.totalBytes
                    ?: actualBytes?.takeIf { it >= 0L }
                    ?: job.bytesTransferred.coerceAtLeast(0L)
                bytesCommitted = safeAdd(bytesCommitted, added.coerceAtLeast(0L))
                val updated = applyPrimaryFieldsLocked(
                    current.copy(
                        filesCompleted = (current.filesCompleted ?: 0) + 1,
                        bytesTransferred = clampToPlannedTotal(
                            current,
                            safeAdd(bytesCommitted, activeSumLocked()),
                        ),
                        updatedAtMs = now,
                    ),
                )
                if (activeJobs.isEmpty()) {
                    updated.copy(phase = current.phase)
                } else {
                    updated
                }
            }
        }
        if (completed) drainPendingEmission()
        return completed
    }

    /**
     * Abandons the current file without counting it as completed or failed and
     * without committing any in-progress bytes. Used when pause/cancel stops at
     * a pre-mutation verification guard before the mutation starts: clears the
     * active path/file fields, leaves filesCompleted and bytesTransferred (the
     * last committed value) unchanged, and emits promptly so a paused run never
     * shows a stale active file.
     */
    fun abandonFile() {
        val now = clock()
        mutate(force = true) { current ->
            removeCurrentJobLocked() ?: return@mutate current
            applyPrimaryFieldsLocked(
                current.copy(
                    bytesTransferred = clampToPlannedTotal(
                        current,
                        safeAdd(bytesCommitted, activeSumLocked()),
                    ),
                    updatedAtMs = now,
                ),
            )
        }
    }

    /** Abandons a named active job without committing its bytes. */
    fun abandonTransfer(jobId: String): Boolean {
        val now = clock()
        var abandoned = false
        mutate(force = true) { current ->
            val removed = activeJobs.remove(jobId)
            if (removed == null) {
                current
            } else {
                abandoned = true
                applyPrimaryFieldsLocked(
                    current.copy(
                        bytesTransferred = clampToPlannedTotal(
                            current,
                            safeAdd(bytesCommitted, activeSumLocked()),
                        ),
                        updatedAtMs = now,
                    ),
                )
            }
        }
        return abandoned
    }

    /** Marks the current file as failed: counts the processed file and increments errors. */
    fun failFile() {
        val now = clock()
        mutate(force = false) { current ->
            val job = removeCurrentJobLocked()
            val currentBytes = job?.bytesTransferred ?: current.currentFileBytes.coerceAtLeast(0L)
            bytesCommitted = safeAdd(bytesCommitted, currentBytes)
            applyPrimaryFieldsLocked(
                current.copy(
                    filesCompleted = (current.filesCompleted ?: 0) + 1,
                    bytesTransferred = clampToPlannedTotal(
                        current,
                        safeAdd(bytesCommitted, activeSumLocked()),
                    ),
                    errors = current.errors + 1,
                    updatedAtMs = now,
                ),
            )
        }
        drainPendingEmission()
    }

    /** Marks a named active job as failed (commits transferred bytes, errors++). */
    fun failTransfer(jobId: String): Boolean {
        val now = clock()
        var failed = false
        mutate(force = false) { current ->
            val job = activeJobs.remove(jobId)
            if (job == null) {
                current
            } else {
                failed = true
                bytesCommitted = safeAdd(
                    bytesCommitted,
                    job.bytesTransferred.coerceAtLeast(0L),
                )
                applyPrimaryFieldsLocked(
                    current.copy(
                        filesCompleted = (current.filesCompleted ?: 0) + 1,
                        bytesTransferred = clampToPlannedTotal(
                            current,
                            safeAdd(bytesCommitted, activeSumLocked()),
                        ),
                        errors = current.errors + 1,
                        updatedAtMs = now,
                    ),
                )
            }
        }
        if (failed) drainPendingEmission()
        return failed
    }

    fun addError() {
        val now = clock()
        mutate(force = false) { current ->
            current.copy(errors = current.errors + 1, updatedAtMs = now)
        }
    }

    fun enterPhase(phase: SyncPhase) {
        val now = clock()
        mutate(force = false) { current ->
            current.copy(
                phase = phase,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /**
     * Pauses progress without losing completed counts/bytes or active partial
     * bytes; emits immediately. Active jobs are retained internally (with
     * their paused-time speed excluded on resume) while the snapshot hides any
     * active-file indicator so a paused snapshot never shows a stale current
     * file. Resume restores the primary active-file fields and keeps the
     * aggregate byte total monotonic across updates/completions.
     */
    fun markPaused() {
        val now = clock()
        mutate(force = true) { current ->
            if (current.phase == SyncPhase.PAUSED || current.phase == SyncPhase.CANCELLED) {
                current.copy(
                    currentRelativePath = null,
                    currentFileBytes = 0L,
                    currentFileTotal = null,
                    updatedAtMs = now,
                )
            } else {
                phaseBeforePause = current.phase
                pausedAtMs = now
                current.copy(
                    phase = SyncPhase.PAUSED,
                    currentRelativePath = null,
                    currentFileBytes = 0L,
                    currentFileTotal = null,
                    hashing = false,
                    hashFilesCompleted = null,
                    hashFilesTotal = null,
                    updatedAtMs = now,
                )
            }
        }
    }

    /** Resumes from pause; active-transfer speed time excludes the paused interval. */
    fun markResumed() {
        val now = clock()
        mutate(force = true) { current ->
            val pausedAt = pausedAtMs
            if (pausedAt != null) {
                val start = speedStartMs
                if (start != null) speedStartMs = start + (now - pausedAt)
                pausedAtMs = null
            }
            if (current.phase != SyncPhase.PAUSED) current.copy(updatedAtMs = now)
            else applyPrimaryFieldsLocked(
                current.copy(
                    phase = phaseBeforePause ?: SyncPhase.SCANNING,
                    updatedAtMs = now,
                ),
            )
        }
    }

    /**
     * Marks a stop (pause/cancel) requested between rules: replaces the
     * previous rule's snapshot with the next rule's identity and zeroed
     * per-rule counters so paused notifications do not show stale progress.
     */
    fun markStoppedBetweenRules(
        ruleId: String?,
        ruleName: String?,
        currentRuleIndex: Int,
        rulesTotal: Int,
        queuedRules: Int,
        cancelled: Boolean,
    ) {
        val now = clock()
        mutate(force = true) { current ->
            bytesCommitted = 0L
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
            activeJobs.clear()
            current.copy(
                phase = if (cancelled) SyncPhase.CANCELLED else SyncPhase.PAUSED,
                ruleId = ruleId,
                ruleName = ruleName,
                currentRelativePath = null,
                currentRuleIndex = currentRuleIndex.coerceAtLeast(0),
                rulesTotal = rulesTotal.coerceAtLeast(0),
                queuedRules = queuedRules.coerceAtLeast(0),
                filesCompleted = 0,
                filesTotal = null,
                bytesTransferred = 0L,
                bytesTotal = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                etaSeconds = null,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /** Marks the run cancelled; emits immediately and clears transfer ETA. */
    fun markCancelled() {
        val now = clock()
        mutate(force = true) { current ->
            speedStartMs = null
            pausedAtMs = null
            // Preserve still-active partial bytes as committed so the aggregate
            // stays monotonic even if the tracker is reused for another job.
            bytesCommitted = safeAdd(bytesCommitted, activeSumLocked())
            activeJobs.clear()
            current.copy(
                phase = SyncPhase.CANCELLED,
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                etaSeconds = null,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /**
     * Marks completion with summary counts; emits terminal snapshot immediately.
     * Actual completed-file/byte counters are preserved (never overwritten with
     * planned totals), so failed/partial/unknown-size runs report truthfully.
     */
    fun markDone(
        uploaded: Int = 0,
        downloaded: Int = 0,
        conflicts: Int = 0,
        deletedExpired: Int = 0,
        errors: Int = 0,
    ) {
        val now = clock()
        mutate(force = true) { current ->
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
            bytesCommitted = safeAdd(bytesCommitted, activeSumLocked())
            activeJobs.clear()
            current.copy(
                phase = SyncPhase.DONE,
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                etaSeconds = 0L,
                uploaded = uploaded,
                downloaded = downloaded,
                conflicts = conflicts,
                deletedExpired = deletedExpired,
                errors = errors,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /** Clears all state for a new run. */
    fun reset() {
        val now = clock()
        mutate(force = true) {
            bytesCommitted = 0L
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
            lastEmitAtMs = null
            activeJobs.clear()
            nextActiveSequence = 0L
            SyncProgressSnapshot(updatedAtMs = now)
        }
    }

    private fun drainPendingEmission() {
        // A pending throttled update is emitted on the next interval only; no
        // timers are started here. Callers can force a terminal update via
        // markDone/markPaused/markCancelled.
        val emitNow: SyncProgressSnapshot? = synchronized(lock) {
            val now = clock()
            val last = lastEmitAtMs
            if (last == null || now - last >= minUpdateIntervalMs) {
                lastEmitAtMs = now
                snapshot.copy(updatedAtMs = now)
            } else {
                null
            }
        }
        emitNow?.let { notifyListener(it) }
    }

    private fun mutate(
        force: Boolean,
        transform: (SyncProgressSnapshot) -> SyncProgressSnapshot,
    ) {
        val now = clock()
        var emitted: SyncProgressSnapshot? = null
        synchronized(lock) {
            val next = transform(snapshot)
            if (next != snapshot) {
                val updated = recompute(next.copy(updatedAtMs = now), now)
                snapshot = updated
                if (shouldEmit(now, force)) {
                    lastEmitAtMs = now
                    emitted = updated
                }
            }
        }
        emitted?.let { notifyListener(it) }
    }

    /** Listener failures must never abort a transfer or corrupt tracker state. */
    private fun notifyListener(snapshot: SyncProgressSnapshot) {
        val callback = listener ?: return
        runCatching { callback(snapshot) }
    }

    private fun clampToPlannedTotal(current: SyncProgressSnapshot, value: Long): Long {
        val total = current.bytesTotal ?: return value
        return value.coerceAtMost(total)
    }

    private fun shouldEmit(now: Long, force: Boolean): Boolean {
        if (force) return true
        val last = lastEmitAtMs ?: return true
        if (now < last) return true
        return now - last >= minUpdateIntervalMs
    }

    private fun recompute(current: SyncProgressSnapshot, now: Long): SyncProgressSnapshot {
        val done = current.bytesTransferred
        val start = speedStartMs
        val elapsedMs = if (start != null && done != null && done > 0L) now - start else 0L
        val speed = if (elapsedMs > 0L && done != null && done > 0L) {
            val raw = done.toDouble() * 1000.0 / elapsedMs.toDouble()
            when {
                raw <= 0.0 -> 0L
                raw >= Long.MAX_VALUE.toDouble() -> Long.MAX_VALUE
                else -> raw.toLong()
            }
        } else {
            0L
        }
        val total = current.bytesTotal
        val eta: Long? = when {
            current.phase == SyncPhase.DONE -> 0L
            current.phase == SyncPhase.PAUSED || current.phase == SyncPhase.CANCELLED -> null
            total == null -> null
            else -> {
                val remaining = (total - (done ?: 0L)).coerceAtLeast(0L)
                when {
                    remaining == 0L -> 0L
                    speed <= 0L -> null
                    else -> {
                        val seconds = ceil(remaining.toDouble() / speed.toDouble())
                        if (seconds >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else seconds.toLong()
                    }
                }
            }
        }
        return current.copy(speedBytesPerSec = speed, etaSeconds = eta)
    }

    private fun safeAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (sum < a) Long.MAX_VALUE else sum
    }

    companion object {
        /** Bound on simultaneously tracked active transfers / snapshot list. */
        const val MAX_ACTIVE_TRANSFERS: Int = 16
        private const val LEGACY_JOB_ID = "\u0000legacy-current"

        /** Human-readable byte count used by pure notification content tests/helpers. */
        fun formatBytes(bytes: Long): String {
            if (bytes < 0L) return "?"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var index = 0
            while (value >= 1024.0 && index < units.lastIndex) {
                value /= 1024.0
                index++
            }
            return if (index == 0) "${bytes} ${units[index]}"
            else String.format(Locale.US, "%.1f %s", value, units[index])
        }
    }
}

/**
 * Process-local snapshot of the currently active transfer for in-app UI
 * (XFER-02/03). Extends the tracker progress with the run source, pause/cancel
 * state, start time and (while a worker still owns the run) the cooperative
 * [TransferControl]. Kept pure JVM/thread-safe with no Android dependencies so
 * it can be unit-tested and observed from Compose.
 */
data class ActiveTransferSnapshot(
    val progress: SyncProgressSnapshot = SyncProgressSnapshot(),
    val source: TransferSource = TransferSource.PERIODIC,
    val paused: Boolean = false,
    val cancelled: Boolean = false,
    val startedAtMs: Long = 0L,
    val control: TransferControl? = null,
) {
    /** True while the run should be surfaced in the in-app dashboard. */
    val isActive: Boolean
        get() = !cancelled && progress.phase != SyncPhase.IDLE &&
            progress.phase != SyncPhase.DONE && progress.phase != SyncPhase.CANCELLED
}

/**
 * Process-local observable hub for the active transfer dashboard. Workers (or
 * any manual run using the engine hooks) publish throttled tracker snapshots
 * here; terminal phases clear it so stale cards never linger. Paused runs may
 * be retained after the worker returns with `control = null` so the UI can
 * offer Resume (starting a fresh run) / dismiss, matching the paused
 * notification behavior.
 */
object ActiveTransfer {
    private val lock = Any()
    private val _state = MutableStateFlow<ActiveTransferSnapshot?>(null)
    val state: StateFlow<ActiveTransferSnapshot?> = _state.asStateFlow()

    fun current(): ActiveTransferSnapshot? = synchronized(lock) { _state.value }

    fun publish(snapshot: ActiveTransferSnapshot) {
        synchronized(lock) { _state.value = snapshot }
    }

    fun publish(
        progress: SyncProgressSnapshot,
        source: TransferSource,
        paused: Boolean = false,
        cancelled: Boolean = false,
        startedAtMs: Long = 0L,
        control: TransferControl? = null,
    ) {
        publish(
            ActiveTransferSnapshot(
                progress = progress,
                source = source,
                paused = paused,
                cancelled = cancelled,
                startedAtMs = startedAtMs,
                control = control,
            ),
        )
    }

    fun clear() {
        synchronized(lock) { _state.value = null }
    }

    /** Clears only when the active snapshot is still owned by [control]. */
    fun clearIfControl(control: TransferControl) {
        synchronized(lock) {
            if (_state.value?.control === control) _state.value = null
        }
    }

    /**
     * Publishes [snapshot] only when no other run owns the dashboard (or this
     * [control] already owns it / only a retained paused snapshot with
     * control=null is present). An older worker can never overwrite a newer
     * run's card. Returns true when published.
     */
    fun publishOwned(
        control: TransferControl,
        snapshot: ActiveTransferSnapshot,
    ): Boolean = synchronized(lock) {
        val current = _state.value
        if (current?.control != null && current.control !== control) return false
        _state.value = snapshot.copy(control = control)
        true
    }

    fun publishOwned(
        control: TransferControl,
        progress: SyncProgressSnapshot,
        source: TransferSource,
        paused: Boolean = false,
        cancelled: Boolean = false,
        startedAtMs: Long = 0L,
    ): Boolean = publishOwned(
        control,
        ActiveTransferSnapshot(
            progress = progress,
            source = source,
            paused = paused,
            cancelled = cancelled,
            startedAtMs = startedAtMs,
            control = control,
        ),
    )

    /**
     * Publishes a retained paused snapshot (control=null) only when no other
     * run has claimed the hub. If a newer run already published, this is a
     * no-op so a paused old worker cannot overwrite it.
     */
    fun publishRetainedPaused(
        control: TransferControl,
        snapshot: ActiveTransferSnapshot,
    ): Boolean = synchronized(lock) {
        val current = _state.value
        if (current?.control != null && current.control !== control) return false
        _state.value = snapshot.copy(control = null, paused = true)
        true
    }
}
