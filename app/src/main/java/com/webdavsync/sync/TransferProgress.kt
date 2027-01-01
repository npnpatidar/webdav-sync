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
class TransferProgressTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val minUpdateIntervalMs: Long = 1_000L,
    private val listener: ((SyncProgressSnapshot) -> Unit)? = null,
) {
    private val lock = Any()
    private var snapshot = SyncProgressSnapshot()
    private var lastEmitAtMs: Long? = null
    private var bytesCommitted: Long = 0L
    private var speedStartMs: Long? = null
    private var pausedAtMs: Long? = null
    private var phaseBeforePause: SyncPhase? = null

    fun latest(): SyncProgressSnapshot = synchronized(lock) { snapshot }

    /** Starts a new run with [rulesTotal] eligible rules queued. */
    fun startRun(rulesTotal: Int) {
        val now = clock()
        val total = rulesTotal.coerceAtLeast(0)
        synchronized(lock) {
            bytesCommitted = 0L
            pausedAtMs = null
            phaseBeforePause = null
            speedStartMs = now
        }
        mutate(force = true) {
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
        synchronized(lock) {
            bytesCommitted = 0L
            pausedAtMs = null
            phaseBeforePause = null
            speedStartMs = now
        }
        mutate(force = false) { current ->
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
        synchronized(lock) {
            if (speedStartMs == null) speedStartMs = now
        }
        mutate(force = false) { current ->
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
        synchronized(lock) {
            bytesCommitted = 0L
            if (speedStartMs == null) speedStartMs = now
        }
        mutate(force = false) { current ->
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
        synchronized(lock) {
            bytesCommitted = snapshot.bytesTransferred ?: 0L
            if (speedStartMs == null) speedStartMs = now
        }
        mutate(force = false) { current ->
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

    /** Reports cumulative bytes transferred for the current file (clamped when total known). */
    fun updateCurrentFileBytes(bytes: Long) {
        val now = clock()
        mutate(force = false) { current ->
            val requested = bytes.coerceAtLeast(0L)
            // Retries/digest replays/full-200 fallbacks may restart the byte
            // stream from zero; keep progress monotonic for the current file.
            val monotonic = maxOf(current.currentFileBytes.coerceAtLeast(0L), requested)
            val clamped = if (current.currentFileTotal != null) {
                monotonic.coerceIn(0L, current.currentFileTotal)
            } else {
                monotonic
            }
            current.copy(
                currentFileBytes = clamped,
                bytesTransferred = clampToPlannedTotal(current, safeAdd(bytesCommitted, clamped)),
                updatedAtMs = now,
            )
        }
    }

    /** Completes the current file; [actualBytes] is used when no total was known. */
    fun completeFile(actualBytes: Long? = null) {
        val now = clock()
        mutate(force = false) { current ->
            val added = current.currentFileTotal
                ?: actualBytes?.takeIf { it >= 0L }
                ?: current.currentFileBytes.coerceAtLeast(0L)
            synchronized(lock) {
                bytesCommitted = safeAdd(bytesCommitted, added.coerceAtLeast(0L))
            }
            current.copy(
                filesCompleted = (current.filesCompleted ?: 0) + 1,
                bytesTransferred = clampToPlannedTotal(current, bytesCommitted),
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                updatedAtMs = now,
            )
        }
        drainPendingEmission()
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
            current.copy(
                bytesTransferred = clampToPlannedTotal(current, bytesCommitted),
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                updatedAtMs = now,
            )
        }
    }

    /** Marks the current file as failed: counts the processed file and increments errors. */
    fun failFile() {
        val now = clock()
        mutate(force = false) { current ->
            synchronized(lock) {
                bytesCommitted = safeAdd(bytesCommitted, current.currentFileBytes.coerceAtLeast(0L))
            }
            current.copy(
                filesCompleted = (current.filesCompleted ?: 0) + 1,
                bytesTransferred = clampToPlannedTotal(current, bytesCommitted),
                currentRelativePath = null,
                currentFileBytes = 0L,
                currentFileTotal = null,
                errors = current.errors + 1,
                updatedAtMs = now,
            )
        }
        drainPendingEmission()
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
     * Pauses progress without losing completed counts/bytes; emits immediately.
     * Clears any active-file indicator so a paused snapshot never shows a stale
     * current file (the engine stops at file boundaries; this is defensive for
     * abandoned pre-mutation guards and direct tracker use).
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
        val pausedAt: Long?
        synchronized(lock) {
            pausedAt = pausedAtMs
            if (pausedAt != null) {
                val start = speedStartMs
                if (start != null) speedStartMs = start + (now - pausedAt)
                pausedAtMs = null
            }
        }
        mutate(force = true) { current ->
            if (current.phase != SyncPhase.PAUSED) current.copy(updatedAtMs = now)
            else current.copy(
                phase = phaseBeforePause ?: SyncPhase.SCANNING,
                updatedAtMs = now,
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
        synchronized(lock) {
            bytesCommitted = 0L
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
        }
        mutate(force = true) { current ->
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
        synchronized(lock) {
            speedStartMs = null
            pausedAtMs = null
        }
        mutate(force = true) { current ->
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
        synchronized(lock) {
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
        }
        mutate(force = true) { current ->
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
        synchronized(lock) {
            bytesCommitted = 0L
            speedStartMs = null
            pausedAtMs = null
            phaseBeforePause = null
            lastEmitAtMs = null
        }
        mutate(force = true) { SyncProgressSnapshot(updatedAtMs = now) }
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
            val updated = recompute(transform(snapshot).copy(updatedAtMs = now), now)
            snapshot = updated
            if (shouldEmit(now, force)) {
                lastEmitAtMs = now
                emitted = updated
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
