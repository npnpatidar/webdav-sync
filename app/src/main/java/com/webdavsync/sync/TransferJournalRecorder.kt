package com.webdavsync.sync

import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.JournalUpdateResult
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncStore
import com.webdavsync.data.TransferJournalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

internal const val JOURNAL_UNAVAILABLE_ERROR = "transfer journal unavailable"
internal const val JOURNAL_WRITE_FAILED_ERROR = "transfer journal update failed"

/** Optional test-only observation/crash injection points for journal writes. */
enum class TransferJournalHookPoint {
    AFTER_INTENT_COMMITTED,
    AFTER_SIDE_EFFECT,
    AFTER_OUTCOME_COMMITTED,
    AFTER_RECORD_MERGE,
    BEFORE_TRIM,
}

/**
 * Test seam for XFER-07 S3a journal ordering/crash tests. Never configured by
 * production settings/UI; default [NONE] is a no-op. Hooks may throw a
 * non-Exception [Error] to simulate process death without engine catches.
 */
fun interface TransferJournalHooks {
    fun onPoint(
        point: TransferJournalHookPoint,
        action: JournalAction?,
        relativePath: String?,
    )

    companion object {
        val NONE: TransferJournalHooks = TransferJournalHooks { _, _, _ -> }
    }
}

/**
 * Privacy-safe pre-action snapshots stored in a journal intent. Only logical
 * paths (entry key), logical backup/trash references, sizes/timestamps,
 * bounded printable ETags and lowercase SHA-256 hashes are persisted; URLs,
 * credentials, SAF/local URIs, bodies and exception prose are never included.
 */
data class JournalSnapshot(
    val localSize: Long = 0L,
    val localModified: Long = 0L,
    val localHash: String? = null,
    val remoteSize: Long? = null,
    val remoteEtag: String? = null,
    val remoteModified: Long? = null,
    val backupRef: String? = null,
) {
    /** Redacted: never prints ETags, hashes or backup references. */
    override fun toString(): String =
        "JournalSnapshot(localSize=$localSize, localModified=$localModified, " +
            "remoteSize=${remoteSize ?: "unknown"}, " +
            "hasLocalHash=${localHash != null}, hasRemoteEtag=${remoteEtag != null}, " +
            "hasBackupRef=${backupRef != null})"
}

/**
 * XFER-07 Slice S3a optional engine write-ahead recorder (default disabled:
 * `EngineDeps.journalStore == null`). It records intents before journaled side
 * effects (upload, replace upload, remote/local delete propagation, expiry
 * local delete), verified outcomes/failures afterwards, run headers/status,
 * bounds/pruning and merged-entry trimming after successful record merges.
 *
 * S3a deliberately does NOT recover/apply pending entries or mutate synced
 * records from journal completions; reconciliation/merge recovery is S3b.
 * S3a also does not yet journal downloads, conflict-copy transactions,
 * explicit resolveConflicts, or temp/spool cleanup scheduling (S4/S5).
 *
 * Fail-safe semantics:
 * - A journal store read/write failure, full/invalid journal, invalid entry
 *   path/field, or unavailable (negative) config generation never crashes
 *   sync and never proceeds with a journaled side effect whose durable intent
 *   could not be committed (`beginIntent` returns false before mutation).
 * - A stage/outcome persistence failure after a side effect leaves the last
 *   durable intent in place and makes the engine protect the path/record an
 *   error without advancing the synced baseline.
 * - Outcomes are recorded before engine record merges; entries are trimmed
 *   only after a clean, successful record merge on a non-stopped/error run.
 *   Paused/cancelled/failed/safety-blocked/error runs retain entries for S3b.
 */
class TransferJournalRecorder(
    private val journalStore: TransferJournalStore,
    private val syncStore: SyncStore,
    private val rule: FolderRule,
    private val profile: ServerProfile,
    private val clock: () -> Long,
    private val hooks: TransferJournalHooks = TransferJournalHooks.NONE,
    private val runSource: JournalRunSource = JournalRunSource.PERIODIC,
) {
    val binding: JournalRuleBinding = JournalRuleBinding.forRule(rule, profile)
    val runId: String = UUID.randomUUID().toString()

    @Volatile
    var isStarted: Boolean = false
        private set

    @Volatile
    private var lastMergeSucceeded: Boolean = false

    val recordMergeSucceeded: Boolean
        get() = lastMergeSucceeded

    @Volatile
    private var expectedGeneration: Long = TransferJournal.CONFIG_GENERATION_UNAVAILABLE

    private var startedAtMs: Long = 0L
    @Volatile
    private var lastTimestampMs: Long = 0L
    @Volatile
    private var currentPhase: JournalRunPhase = JournalRunPhase.SCANNING
    @Volatile
    private var currentStatus: JournalRunStatus = JournalRunStatus.ACTIVE
    private val knownStagesLock = Any()
    private val knownStages = object : LinkedHashMap<String, JournalStage>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, JournalStage>?,
        ): Boolean = size > MAX_KNOWN_STAGE_KEYS
    }
    private val failedWriteKeys = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Boolean>?,
        ): Boolean = size > MAX_KNOWN_STAGE_KEYS
    }

    /** Test/observability helper: bounded per-run known-stage tracking size. */
    internal val knownStageCount: Int
        get() = synchronized(knownStagesLock) { knownStages.size }

    /** Redacted: never prints IDs, paths, bindings or counters. */
    override fun toString(): String =
        "TransferJournalRecorder(started=$isStarted, phase=$currentPhase, " +
            "status=$currentStatus, binding=<redacted>, run=<redacted>)"

    private fun knownStage(entryKey: String): JournalStage? =
        synchronized(knownStagesLock) { knownStages[entryKey] }

    private fun rememberKnownStage(entryKey: String, stage: JournalStage) {
        synchronized(knownStagesLock) { knownStages[entryKey] = stage }
    }

    private fun markFailedWrite(entryKey: String) {
        synchronized(knownStagesLock) { failedWriteKeys[entryKey] = true }
    }

    private fun failedWriteProtected(entryKey: String): Boolean =
        synchronized(knownStagesLock) { failedWriteKeys.containsKey(entryKey) }

    private fun clearStageTracking() {
        synchronized(knownStagesLock) {
            knownStages.clear()
            failedWriteKeys.clear()
        }
    }

    /**
     * Loads/validates the journal for a rule run: reads the expected main
     * Store generation (negative sentinel fails closed), loads journal state,
     * invalidates stale generations fail-closed, drops entries/runs for
     * missing/disabled/identity-mismatched rules/profiles without mixing
     * rules, marks old ACTIVE runs INTERRUPTED, creates this run's ACTIVE
     * header and prunes bounds. Returns false fail-closed on any failure.
     */
    suspend fun start(freshState: AppState): Boolean {
        if (isStarted) return true
        val now = nextTimestamp()
        return try {
            val generation = withContext(NonCancellable) {
                syncStore.currentJournalGeneration()
            }
            if (generation < 0L) return false
            expectedGeneration = generation
            // Explicit per-rule-run journal load (also detects corrupt/oversize
            // raw data; store contract returns empty fail-closed).
            withContext(NonCancellable) { journalStore.load() }
            startedAtMs = now
            currentPhase = JournalRunPhase.SCANNING
            currentStatus = JournalRunStatus.ACTIVE
            val result = withContext(NonCancellable) {
                journalStore.tryUpdate { current ->
                    var state = if (current.configGeneration == generation) {
                        current
                    } else {
                        TransferJournal.invalidateForGeneration(current, generation)
                    }
                    state = retainValidRuleBindings(state, freshState)
                    state = TransferJournal.markInterruptedRuns(state, now)
                    // Make room for this run's header before adding it so a
                    // journal at/above MAX_RUNS cannot wedge forever with a
                    // CAP_EXCEEDED rejection. Protected entries/runs are never
                    // dropped; if they alone fill the cap the subsequent
                    // encode still fails closed.
                    state = TransferJournal.prune(
                        state,
                        now,
                        maxRuns = (TransferJournal.MAX_RUNS - 1).coerceAtLeast(0),
                    )
                    state = ensureRunHeader(state, now)
                    state = TransferJournal.prune(state, now)
                    state
                }
            }
            val committed = result as? JournalUpdateResult.Committed
            if (committed == null) return false
            val stored = committed.state.runs.firstOrNull { it.runId == runId }
            if (stored == null || stored.status != JournalRunStatus.ACTIVE) {
                return false
            }
            isStarted = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** Best-effort run phase update (journal failure never fails sync). */
    suspend fun setPhase(phase: JournalRunPhase): Boolean {
        if (!isStarted) return false
        currentPhase = phase
        return persistState { current, now ->
            ensureRunHeader(current, now)
        } != null
    }

    /**
     * Durably records the pre-action intent entry. Returns false fail-closed
     * (no side effect may proceed) on store/schema/cap/generation failure, an
     * invalid/rejected entry or an unresolved protected prior-run entry for the
     * same action/path. The AFTER_INTENT_COMMITTED hook runs after commit.
     */
    suspend fun beginIntent(
        action: JournalAction,
        relativePath: String,
        snapshot: JournalSnapshot,
        stage: JournalStage = JournalStage.IN_FLIGHT,
    ): Boolean {
        if (!isStarted) return false
        if (action == JournalAction.CONFLICT_COPY || action == JournalAction.CONFLICT_RESTORE) {
            return false
        }
        if (stage != JournalStage.IN_FLIGHT &&
            stage != JournalStage.REMOTE_TRASH_INTENT &&
            stage != JournalStage.PLANNED
        ) {
            return false
        }
        if (!TransferJournal.isValidRelativePath(relativePath)) return false
        if (snapshot.backupRef != null && sanitizeRef(snapshot.backupRef) == null) {
            return false
        }
        val entryKey = TransferJournal.entryKeyFor(rule.id, relativePath, action)
        val now = nextTimestamp()
        val entry = buildIntentEntry(entryKey, relativePath, action, stage, snapshot, now)
        if (!TransferJournal.isValidEntry(entry)) return false
        val state = persistState { current, _ ->
            val existing = TransferJournal.findEntry(current, entryKey)
            if (existing != null && existing.runId == runId) {
                // One action may not create a second intent for the same
                // stable key within one run.
                return@persistState null
            }
            // Keep any recovery-critical prior-run entry for the same logical
            // path untouched until S3b reconciles it, regardless of which
            // action created it. VERIFIED_DONE is retained too so an
            // unmerged prior outcome is never silently overwritten. Only
            // evictable PLANNED/FAILED attempts may be superseded.
            val blockedPrior = current.entries.any { prior ->
                prior.runId != runId &&
                    prior.ruleId == rule.id &&
                    prior.relativePath == relativePath &&
                    prior.stage != JournalStage.PLANNED &&
                    prior.stage != JournalStage.FAILED
            }
            if (blockedPrior) return@persistState null
            var next = ensureRunHeader(current, now)
            next = TransferJournal.upsertEntry(next, entry)
            next
        } ?: return false
        val stored = TransferJournal.findEntry(state, entryKey) ?: return false
        if (stored.runId != runId || stored.stage != stage || stored.action != action) {
            return false
        }
        rememberKnownStage(entryKey, stage)
        hooks.onPoint(TransferJournalHookPoint.AFTER_INTENT_COMMITTED, action, relativePath)
        return true
    }

    /**
     * Advances an intent entry to the next stage (for example
     * REMOTE_TRASH_INTENT -> REMOTE_TRASHED -> IN_FLIGHT) preserving snapshot
     * and optional logical backup reference. Validates model transitions.
     */
    suspend fun updateStage(
        action: JournalAction,
        relativePath: String,
        stage: JournalStage,
        backupRef: String? = null,
    ): Boolean {
        if (!isStarted) return false
        val entryKey = TransferJournal.entryKeyFor(rule.id, relativePath, action)
        val sanitizedBackupRef = if (backupRef != null) {
            sanitizeRef(backupRef) ?: run {
                markFailedWrite(entryKey)
                return false
            }
        } else {
            null
        }
        val now = nextTimestamp()
        var target: JournalEntry? = null
        val state = persistState { current, _ ->
            val existing = TransferJournal.findEntry(current, entryKey)
            if (existing == null || existing.runId != runId) return@persistState null
            val updatedAt = maxOf(existing.updatedAtEpochMs, now)
            val newEntry = existing.copy(
                stage = stage,
                backupRef = sanitizedBackupRef ?: existing.backupRef,
                updatedAtEpochMs = updatedAt,
                expiresAtEpochMs = TransferJournal.expiresAt(updatedAt),
            )
            if (TransferJournal.validateTransition(existing, newEntry) != null) {
                return@persistState null
            }
            if (!TransferJournal.isValidEntry(newEntry)) return@persistState null
            target = newEntry
            var next = ensureRunHeader(current, now)
            next = TransferJournal.upsertEntry(next, newEntry)
            next
        }
        if (state == null) {
            markFailedWrite(entryKey)
            return false
        }
        val stored = TransferJournal.findEntry(state, entryKey) ?: run {
            markFailedWrite(entryKey)
            return false
        }
        val expected = target ?: return false
        if (stored.runId != runId || stored.stage != expected.stage ||
            stored.updatedAtEpochMs != expected.updatedAtEpochMs
        ) {
            markFailedWrite(entryKey)
            return false
        }
        rememberKnownStage(entryKey, stage)
        return true
    }

    /**
     * Records a verified terminal outcome (default VERIFIED_DONE) before any
     * engine record merge/commit. The AFTER_OUTCOME_COMMITTED hook runs after
     * durable commit and before the engine commits its in-memory record.
     */
    suspend fun recordOutcome(
        action: JournalAction,
        relativePath: String,
        outcome: JournalOutcome,
        stage: JournalStage = JournalStage.VERIFIED_DONE,
        backupRef: String? = null,
    ): Boolean {
        if (!isStarted) return false
        val entryKey = TransferJournal.entryKeyFor(rule.id, relativePath, action)
        val sanitizedBackupRef = if (backupRef != null) {
            sanitizeRef(backupRef) ?: run {
                markFailedWrite(entryKey)
                return false
            }
        } else {
            null
        }
        val known = knownStage(entryKey)
        if (known == stage) return true
        if (known == JournalStage.VERIFIED_DONE || known == JournalStage.INTEGRITY_MARKER) {
            return true
        }
        val now = nextTimestamp()
        val sanitizedOutcome = sanitizeOutcome(outcome)
        var target: JournalEntry? = null
        val state = persistState { current, _ ->
            val existing = TransferJournal.findEntry(current, entryKey)
            if (existing == null || existing.runId != runId) return@persistState null
            if (existing.stage == JournalStage.VERIFIED_DONE ||
                existing.stage == JournalStage.INTEGRITY_MARKER
            ) {
                if (existing.stage == stage && existing.outcome == sanitizedOutcome) {
                    target = existing
                    return@persistState current
                }
                return@persistState null
            }
            val updatedAt = maxOf(existing.updatedAtEpochMs, now)
            val newEntry = existing.copy(
                stage = stage,
                outcome = sanitizedOutcome,
                errorClass = null,
                integrity = false,
                backupRef = sanitizedBackupRef ?: existing.backupRef,
                updatedAtEpochMs = updatedAt,
                expiresAtEpochMs = TransferJournal.expiresAt(updatedAt),
            )
            if (TransferJournal.validateTransition(existing, newEntry) != null) {
                return@persistState null
            }
            if (!TransferJournal.isValidEntry(newEntry)) return@persistState null
            target = newEntry
            var next = ensureRunHeader(
                current,
                now,
                completedIncrement = stage == JournalStage.VERIFIED_DONE,
            )
            next = TransferJournal.upsertEntry(next, newEntry)
            next
        }
        if (state == null) {
            markFailedWrite(entryKey)
            return false
        }
        val stored = TransferJournal.findEntry(state, entryKey) ?: run {
            markFailedWrite(entryKey)
            return false
        }
        val expected = target ?: return false
        if (stored.runId != runId || stored.stage != expected.stage ||
            stored.outcome != expected.outcome
        ) {
            markFailedWrite(entryKey)
            return false
        }
        rememberKnownStage(entryKey, stage)
        hooks.onPoint(TransferJournalHookPoint.AFTER_OUTCOME_COMMITTED, action, relativePath)
        return true
    }

    /**
     * Records a failed/ambiguous terminal attempt. FAILED requires an
     * allowlisted [JournalErrorClass] (UNKNOWN fallback); AMBIGUOUS stores no
     * error class per schema. Leaves the entry for S3b reconciliation and
     * never regresses an already-recorded verified outcome.
     */
    suspend fun recordFailure(
        action: JournalAction,
        relativePath: String,
        errorClass: JournalErrorClass?,
        stage: JournalStage = JournalStage.FAILED,
        backupRef: String? = null,
        clearBackupRef: Boolean = false,
    ): Boolean {
        if (!isStarted) return false
        if (stage != JournalStage.FAILED &&
            stage != JournalStage.AMBIGUOUS &&
            stage != JournalStage.NEEDS_ATTENTION
        ) {
            return false
        }
        val entryKey = TransferJournal.entryKeyFor(rule.id, relativePath, action)
        val sanitizedBackupRef = if (backupRef != null) {
            sanitizeRef(backupRef) ?: return false
        } else {
            null
        }
        if (failedWriteProtected(entryKey)) {
            // A failed stage/outcome write after a side effect must leave the
            // last durable intent intact; never overwrite it with FAILED.
            return true
        }
        val known = knownStage(entryKey)
        if (known == JournalStage.VERIFIED_DONE || known == JournalStage.INTEGRITY_MARKER ||
            known == JournalStage.FAILED || known == JournalStage.AMBIGUOUS ||
            known == JournalStage.NEEDS_ATTENTION
        ) {
            return true
        }
        val normalizedError = if (stage == JournalStage.AMBIGUOUS) {
            null
        } else {
            errorClass ?: JournalErrorClass.UNKNOWN
        }
        val now = nextTimestamp()
        val state = persistState { current, _ ->
            val existing = TransferJournal.findEntry(current, entryKey)
            if (existing == null || existing.runId != runId) return@persistState null
            if (existing.stage == JournalStage.VERIFIED_DONE ||
                existing.stage == JournalStage.INTEGRITY_MARKER
            ) {
                return@persistState null
            }
            val updatedAt = maxOf(existing.updatedAtEpochMs, now)
            val newEntry = existing.copy(
                stage = stage,
                outcome = null,
                errorClass = normalizedError,
                integrity = false,
                backupRef = if (clearBackupRef) {
                    null
                } else {
                    sanitizedBackupRef ?: existing.backupRef
                },
                updatedAtEpochMs = updatedAt,
                expiresAtEpochMs = TransferJournal.expiresAt(updatedAt),
            )
            if (TransferJournal.validateTransition(existing, newEntry) != null) {
                return@persistState null
            }
            if (!TransferJournal.isValidEntry(newEntry)) return@persistState null
            var next = ensureRunHeader(current, now)
            next = TransferJournal.upsertEntry(next, newEntry)
            next
        } ?: return false
        val stored = TransferJournal.findEntry(state, entryKey) ?: return false
        if (stored.runId != runId || stored.stage != stage || stored.errorClass != normalizedError) {
            return false
        }
        rememberKnownStage(entryKey, stage)
        return true
    }

    /**
     * Records a durable DAV-09 integrity-marker journal outcome after a
     * post-PUT checksum mismatch (INTEGRITY_MARKER stage, integrity=true,
     * outcome.integrityMismatch=true, errorClass=INTEGRITY_MISMATCH).
     */
    suspend fun recordIntegrityMarker(
        action: JournalAction,
        relativePath: String,
        snapshot: JournalSnapshot,
        remoteSize: Long? = null,
    ): Boolean {
        if (!isStarted) return false
        if (snapshot.backupRef != null && sanitizeRef(snapshot.backupRef) == null) {
            return false
        }
        val entryKey = TransferJournal.entryKeyFor(rule.id, relativePath, action)
        val known = knownStage(entryKey)
        if (known == JournalStage.INTEGRITY_MARKER || known == JournalStage.VERIFIED_DONE) {
            return true
        }
        val now = nextTimestamp()
        val outcome = JournalOutcome(
            direction = JournalOutcomeDirection.UPLOAD,
            localSize = snapshot.localSize.coerceAtLeast(0L),
            localModified = snapshot.localModified.coerceAtLeast(0L),
            remoteSize = (remoteSize?.takeIf { it >= 0L }
                ?: snapshot.remoteSize?.takeIf { it >= 0L }
                ?: 0L),
            remoteModified = sanitizeOptionalNonNegative(snapshot.remoteModified) ?: 0L,
            remoteEtag = sanitizeEtag(snapshot.remoteEtag),
            localHash = sanitizeHash(snapshot.localHash),
            integrityMismatch = true,
            tombstone = false,
            removedRelativePath = null,
            checksumVerified = false,
            ambiguousRecovery = false,
        )
        val state = persistState { current, _ ->
            val existing = TransferJournal.findEntry(current, entryKey)
            if (existing == null || existing.runId != runId) return@persistState null
            val updatedAt = maxOf(existing.updatedAtEpochMs, now)
            val newEntry = existing.copy(
                stage = JournalStage.INTEGRITY_MARKER,
                outcome = outcome,
                errorClass = JournalErrorClass.INTEGRITY_MISMATCH,
                integrity = true,
                backupRef = sanitizeRef(snapshot.backupRef) ?: existing.backupRef,
                updatedAtEpochMs = updatedAt,
                expiresAtEpochMs = TransferJournal.expiresAt(updatedAt),
            )
            if (TransferJournal.validateTransition(existing, newEntry) != null) {
                return@persistState null
            }
            if (!TransferJournal.isValidEntry(newEntry)) return@persistState null
            var next = ensureRunHeader(current, now)
            next = TransferJournal.upsertEntry(next, newEntry)
            next
        } ?: return false
        val stored = TransferJournal.findEntry(state, entryKey) ?: return false
        if (stored.runId != runId || stored.stage != JournalStage.INTEGRITY_MARKER ||
            !stored.integrity || stored.outcome != outcome
        ) {
            return false
        }
        rememberKnownStage(entryKey, JournalStage.INTEGRITY_MARKER)
        hooks.onPoint(TransferJournalHookPoint.AFTER_OUTCOME_COMMITTED, action, relativePath)
        return true
    }

    /** Invokes the after-side-effect hook (no journal store write). */
    fun afterSideEffect(action: JournalAction, relativePath: String) {
        hooks.onPoint(TransferJournalHookPoint.AFTER_SIDE_EFFECT, action, relativePath)
    }

    /**
     * Called after an engine record merge/commit completes. Tracks whether the
     * latest merge actually persisted (true) and invokes the after-merge hook.
     */
    fun onRecordMerge(ruleId: String, succeeded: Boolean) {
        if (!isStarted || ruleId != rule.id) return
        lastMergeSucceeded = succeeded
        if (succeeded) {
            hooks.onPoint(TransferJournalHookPoint.AFTER_RECORD_MERGE, null, null)
        }
    }

    /**
     * Finalizes the run header and (only for a clean normal success whose
     * record merge succeeded) trims this run's verified entries. Paused/
     * cancelled/error/safety-blocked/failed-commit runs retain entries for
     * S3b. Stale generation/rule-identity/profile state is invalidated or
     * cleared fail-closed. Never crashes sync on store failures.
     */
    suspend fun finish(status: JournalRunStatus, trimMerged: Boolean) {
        if (!isStarted) return
        try {
            withContext(NonCancellable) {
                val freshGeneration = try {
                    syncStore.currentJournalGeneration()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    TransferJournal.CONFIG_GENERATION_UNAVAILABLE
                }
                if (freshGeneration < 0L) return@withContext
                if (freshGeneration != expectedGeneration) {
                    invalidateForGeneration(freshGeneration)
                    return@withContext
                }
                val freshState = try {
                    syncStore.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return@withContext // freshness unavailable: fail closed, retain entries/no trim
                val freshRule = freshState.rules.firstOrNull { it.id == rule.id }
                val freshProfile = freshState.profiles.firstOrNull { it.id == rule.profileId }
                val stillValid = freshRule != null && freshRule.enabled &&
                    freshProfile != null && binding.matches(freshRule, freshProfile)
                if (!stillValid) {
                    clearRuleFailSafe(rule.id)
                    return@withContext
                }
                if (trimMerged) {
                    hooks.onPoint(TransferJournalHookPoint.BEFORE_TRIM, null, null)
                    currentStatus = JournalRunStatus.FINISHED
                    persistState { current, now ->
                        val toRemove = current.entries
                            .filter {
                                it.runId == runId &&
                                    (it.stage == JournalStage.VERIFIED_DONE ||
                                        it.stage == JournalStage.INTEGRITY_MARKER)
                            }
                            .mapTo(HashSet()) { it.entryKey }
                        var next = TransferJournal.removeEntries(current, toRemove)
                        next = ensureRunHeader(next, now)
                        next
                    }
                } else {
                    currentStatus = status
                    persistState { current, now ->
                        ensureRunHeader(current, now)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Journal lifecycle persistence is fail-safe and never crashes sync.
        } finally {
            clearStageTracking()
        }
    }

    private suspend fun invalidateForGeneration(freshGeneration: Long) {
        val now = nextTimestamp()
        try {
            withContext(NonCancellable) {
                journalStore.tryUpdate { current ->
                    val invalidated = TransferJournal.reconcileConfigGeneration(
                        current,
                        freshGeneration,
                    )
                    TransferJournal.prune(invalidated, now)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort invalidation; stale generation is ignored on next start.
        }
    }

    private suspend fun clearRuleFailSafe(ruleId: String) {
        try {
            withContext(NonCancellable) { journalStore.clearRule(ruleId) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Stale rule entries are ignored fail-closed on the next recovery/start.
        }
    }

    private suspend fun persistState(
        transform: (JournalState, Long) -> JournalState?,
    ): JournalState? {
        val now = nextTimestamp()
        var generationMismatch = false
        var noOp = false
        val result = try {
            withContext(NonCancellable) {
                journalStore.tryUpdate { current ->
                    if (current.configGeneration != expectedGeneration) {
                        generationMismatch = true
                        return@tryUpdate current
                    }
                    val transformed = transform(current, now)
                    if (transformed == null) {
                        noOp = true
                        return@tryUpdate current
                    }
                    TransferJournal.prune(transformed, now)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (generationMismatch || noOp) return null
        return (result as? JournalUpdateResult.Committed)?.state
    }

    private fun ensureRunHeader(
        state: JournalState,
        now: Long,
        completedIncrement: Boolean = false,
    ): JournalState {
        val existing = state.runs.firstOrNull { it.runId == runId }
        val safeNow = maxOf(now, startedAtMs)
        val header = if (existing != null) {
            val updated = maxOf(existing.updatedAtEpochMs, safeNow)
            val heartbeat = maxOf(existing.lastHeartbeatEpochMs, minOf(updated, safeNow))
            val nextCompleted = if (completedIncrement) {
                minOf(TransferJournal.MAX_COMPLETED_COUNT, existing.completedCount + 1)
            } else {
                existing.completedCount
            }
            existing.copy(
                updatedAtEpochMs = updated,
                lastHeartbeatEpochMs = maxOf(heartbeat, existing.startedAtEpochMs),
                status = currentStatus,
                phase = currentPhase,
                completedCount = nextCompleted,
            )
        } else {
            val start = if (startedAtMs > 0L) startedAtMs else safeNow
            val updated = maxOf(start, safeNow)
            JournalRun(
                runId = runId,
                ruleId = rule.id,
                profileId = profile.id,
                bindingHash = binding.bindingHash,
                ruleIdentityScope = binding.identityScope,
                startedAtEpochMs = start,
                updatedAtEpochMs = updated,
                status = currentStatus,
                phase = currentPhase,
                source = runSource,
                completedCount = if (completedIncrement) 1 else 0,
                lastHeartbeatEpochMs = maxOf(start, minOf(updated, safeNow)),
                pendingCleanup = false,
            )
        }
        return TransferJournal.addOrReplaceRun(state, header)
    }

    private fun retainValidRuleBindings(state: JournalState, freshState: AppState): JournalState {
        val bindings = HashMap<String, JournalRuleBinding>()
        for (freshRule in freshState.rules) {
            if (!freshRule.enabled) continue
            val freshProfile = freshState.profiles.firstOrNull { it.id == freshRule.profileId }
                ?: continue
            bindings[freshRule.id] = JournalRuleBinding.forRule(freshRule, freshProfile)
        }
        val runs = state.runs.filter { run ->
            val expected = bindings[run.ruleId] ?: return@filter false
            run.profileId == expected.profileId &&
                run.bindingHash == expected.bindingHash &&
                run.ruleIdentityScope == expected.identityScope
        }
        val runsById = runs.associateBy { it.runId }
        val entries = state.entries.filter { entry ->
            val run = runsById[entry.runId] ?: return@filter false
            val expected = bindings[entry.ruleId] ?: return@filter false
            entry.ruleId == run.ruleId &&
                entry.profileId == run.profileId &&
                entry.bindingHash == run.bindingHash &&
                entry.profileId == expected.profileId &&
                entry.bindingHash == expected.bindingHash
        }
        return state.copy(
            entries = entries.sortedBy { it.entryKey },
            runs = runs.sortedBy { it.runId },
        )
    }

    private fun buildIntentEntry(
        entryKey: String,
        relativePath: String,
        action: JournalAction,
        stage: JournalStage,
        snapshot: JournalSnapshot,
        now: Long,
    ): JournalEntry {
        val attemptAt = if (stage == JournalStage.PLANNED) 0L else now
        val attemptCount = if (stage == JournalStage.PLANNED) 0 else 1
        return JournalEntry(
            entryKey = entryKey,
            runId = runId,
            ruleId = rule.id,
            profileId = profile.id,
            bindingHash = binding.bindingHash,
            relativePath = relativePath,
            action = action,
            stage = stage,
            localSize = snapshot.localSize.coerceAtLeast(0L),
            localModified = snapshot.localModified.coerceAtLeast(0L),
            localHash = sanitizeHash(snapshot.localHash),
            remoteSize = sanitizeOptionalNonNegative(snapshot.remoteSize),
            remoteEtag = sanitizeEtag(snapshot.remoteEtag),
            remoteModified = sanitizeOptionalNonNegative(snapshot.remoteModified),
            backupRef = sanitizeRef(snapshot.backupRef),
            attemptCount = attemptCount,
            firstAttemptAtEpochMs = attemptAt,
            updatedAtEpochMs = now,
            expiresAtEpochMs = TransferJournal.expiresAt(now),
        )
    }

    private fun sanitizeOutcome(outcome: JournalOutcome): JournalOutcome = outcome.copy(
        localSize = outcome.localSize.coerceAtLeast(0L),
        localModified = outcome.localModified.coerceAtLeast(0L),
        remoteSize = outcome.remoteSize.coerceAtLeast(0L),
        remoteModified = outcome.remoteModified.coerceAtLeast(0L),
        remoteEtag = sanitizeEtag(outcome.remoteEtag),
        localHash = sanitizeHash(outcome.localHash),
    )

    private fun sanitizeOptionalNonNegative(value: Long?): Long? =
        value?.takeIf { it >= 0L }

    private fun sanitizeHash(value: String?): String? =
        value?.takeIf { TransferJournal.isLowerHex(it, TransferJournal.MAX_LOCAL_HASH_CHARS) }

    private fun sanitizeEtag(value: String?): String? {
        if (value == null) return null
        if (value.isBlank() || value.length > TransferJournal.MAX_ETAG_CHARS) return null
        if (!TransferJournal.isWellFormedUtf16(value)) return null
        if (value.any { it.isISOControl() }) return null
        if (TransferJournal.containsProhibitedContent(value)) return null
        return value
    }

    private fun sanitizeRef(value: String?): String? {
        if (value == null) return null
        if (value.isBlank() || value.length > TransferJournal.MAX_REF_CHARS) return null
        if (!TransferJournal.isWellFormedUtf16(value)) return null
        if (value.any { it.isISOControl() }) return null
        if (!TransferJournal.isValidRelativePath(value)) return null
        if (TransferJournal.containsProhibitedContent(value)) return null
        return value
    }

    private fun nextTimestamp(): Long = synchronized(this) {
        val raw = try {
            clock()
        } catch (_: Exception) {
            0L
        }
        val safe = if (raw < 0L) 0L else raw
        val next = maxOf(safe, lastTimestampMs)
        lastTimestampMs = next
        next
    }

    companion object {
        /** Bounded per-run in-memory stage/failed-write tracking entries. */
        private const val MAX_KNOWN_STAGE_KEYS = TransferJournal.MAX_ENTRIES

        /**
         * Maps an exception to a stable allowlisted journal error class using
         * derived categories only (never exception prose or server bodies).
         */
        fun errorClassFor(error: Throwable): JournalErrorClass {
            val info = TransferDiagnostics.classify(error)
            return when (info.errorClass) {
                TransferErrorClass.CHECKSUM_MISMATCH -> JournalErrorClass.INTEGRITY_MISMATCH
                TransferErrorClass.CONFLICT -> JournalErrorClass.CONFLICT
                TransferErrorClass.PRECONDITION_FAILED -> JournalErrorClass.PRECONDITION_FAILED
                TransferErrorClass.QUOTA_BLOCKED -> JournalErrorClass.QUOTA
                TransferErrorClass.TIMEOUT -> JournalErrorClass.TIMEOUT
                TransferErrorClass.NETWORK,
                TransferErrorClass.SERVER_ERROR,
                TransferErrorClass.RATE_LIMITED,
                TransferErrorClass.TLS,
                TransferErrorClass.PROTOCOL,
                -> JournalErrorClass.NETWORK
                TransferErrorClass.AUTH,
                TransferErrorClass.FORBIDDEN,
                -> JournalErrorClass.PERMISSION_DENIED
                TransferErrorClass.CANCELLED -> JournalErrorClass.CANCELLED
                TransferErrorClass.SAFETY_BLOCKED -> JournalErrorClass.PERMISSION_DENIED
                TransferErrorClass.TOO_LARGE -> JournalErrorClass.UNSUPPORTED
                TransferErrorClass.IO,
                TransferErrorClass.CLIENT_ERROR,
                -> JournalErrorClass.IO
                else -> JournalErrorClass.UNKNOWN
            }
        }
    }
}
