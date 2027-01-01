package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord

/**
 * XFER-07 S2 pure generation/invalidation helpers and atomic journal outcome
 * merge model (no Android imports; JVM-testable).
 *
 * ## Generation
 * The main `Store` keeps a monotonic `journal_generation` preference outside
 * `AppState`/`ConfigState`/ConfigArchive. Configuration operations that can
 * change what a journal entry means (import, rule delete/identity/scope/
 * account/enabled/record reset, profile delete/account change/record clear)
 * increment it atomically in the same DataStore edit. Recovery compares the
 * journal's `configGeneration` with [TransferJournal.isCurrentGeneration] and
 * discards mismatched entries/runs fail-closed via
 * [TransferJournal.invalidateForGeneration]; this stays safe even if the app
 * crashes between the main Store commit and a best-effort journal clear.
 *
 * ## Completions
 * A [JournalCompletion] is the validated record-update payload derived from a
 * verified journal outcome (or supplied by recovery after resolving a fresh
 * local URI). Completions are applied in one atomic Store edit:
 * - [JournalCompletion.removed]: removes only records matching the exact
 *   `(ruleId, relativePath)` key;
 * - [JournalCompletion.tombstone]: marks an existing matching record as a
 *   tombstone (preserving its baseline/local URI); no-op when absent; newer
 *   tombstone completions advance the stored timestamp so older upserts cannot
 *   clear the protection later;
 * - [JournalCompletion.integrityMismatch]: writes/updates an integrity marker
 *   matching engine marker semantics (direction `"UPLOAD"`, 0/null remote
 *   baseline on insert; existing markers preserve remote baseline and only
 *   update local fields when known); no-op when an existing record is newer and
 *   absent local URI never inserts;
 * - otherwise: inserts or replaces the record for `(ruleId, relativePath)`,
 *   using [JournalCompletion.localUri] when supplied or preserving the existing
 *   local URI on update; nullable sizes/mtimes preserve the existing baseline
 *   when unknown while legitimate zero sizes are applied; never inserts a new
 *   record without a local URI.
 *
 * Existing-record safety guard (matching engine DAV-09/verified transfer
 * semantics): a completion strictly older than the existing record is a no-op
 * and an equal-timestamp completion never clears existing protection or
 * replaces a clean baseline. Only a strictly newer clean transfer completion
 * (non-tombstone upsert) may replace a record and clear `integrityMismatch`
 * or `tombstone`, exactly like a fresh verified transfer/re-upload/re-download
 * record; protection-increasing completions (marker/tombstone) never clear the
 * other protection flag at equal or newer timestamps (an existing tombstone is
 * preserved by markers). Newer removals delete the matching record. [apply] itself enforces
 * [JournalMerge.MAX_COMPLETIONS], rejecting oversized batches unchanged.
 *
 * Duplicate completions for the same `(ruleId, relativePath)` are resolved
 * deterministically independent of input order: newest [JournalCompletion.syncedAtEpochMs]
 * first, then safety precedence (integrity marker > removal > tombstone >
 * upsert), then a stable full-field tie-break. Invalid or foreign-rule
 * completions are rejected/skipped and never mutate records. Application is
 * idempotent: re-applying the same completions yields identical records.
 */
data class JournalRuleBinding(
    val ruleId: String,
    val profileId: String,
    val bindingHash: String,
    val identityScope: String,
) {
    fun matches(rule: FolderRule, profile: ServerProfile): Boolean =
        ruleId == rule.id &&
            profileId == rule.profileId &&
            bindingHash == TransferJournal.bindingHashFor(rule, profile) &&
            identityScope == TransferJournal.ruleIdentityScopeFor(rule, profile)

    companion object {
        fun forRule(rule: FolderRule, profile: ServerProfile?): JournalRuleBinding =
            JournalRuleBinding(
                ruleId = rule.id,
                profileId = rule.profileId,
                bindingHash = TransferJournal.bindingHashFor(rule, profile),
                identityScope = TransferJournal.ruleIdentityScopeFor(rule, profile),
            )

        fun fromRun(run: JournalRun): JournalRuleBinding = JournalRuleBinding(
            ruleId = run.ruleId,
            profileId = run.profileId,
            bindingHash = run.bindingHash,
            identityScope = run.ruleIdentityScope,
        )
    }
}

/**
 * Validated synced-record completion. `direction` uses the existing
 * [SyncedFileRecord.direction] strings (`UPLOAD`, `DOWNLOAD`, `BASELINE`).
 * Numeric metadata is nullable: `null` means unknown/absent (preserve the
 * existing baseline on update), while `0` is a legitimate explicit value
 * (including zero-byte sizes; for modified timestamps 0 remains the existing
 * "unknown" convention on marker updates). At most one of [removed],
 * [tombstone] and [integrityMismatch] may be true.
 */
data class JournalCompletion(
    val ruleId: String,
    val relativePath: String,
    val syncedAtEpochMs: Long,
    val direction: String = "UPLOAD",
    val localUri: String? = null,
    val localSize: Long? = null,
    val localModified: Long? = null,
    val remoteSize: Long? = null,
    val remoteModified: Long? = null,
    val remoteEtag: String? = null,
    val localHash: String? = null,
    val tombstone: Boolean = false,
    val removed: Boolean = false,
    val integrityMismatch: Boolean = false,
    /** Diagnostic-only flags from the verified outcome; never used for merge conflict resolution. */
    val checksumVerified: Boolean = false,
    val ambiguousRecovery: Boolean = false,
) {
    /** Redacted: never prints paths, URIs, ETags or hashes. */
    override fun toString(): String =
        "JournalCompletion(kind=${when {
            removed -> "REMOVE"
            tombstone -> "TOMBSTONE"
            integrityMismatch -> "INTEGRITY_MARKER"
            else -> "UPSERT"
        }}, direction=$direction, localSize=${localSize ?: "unknown"}, " +
            "remoteSize=${remoteSize ?: "unknown"}, " +
            "hasLocalUri=${localUri != null}, hasRemoteEtag=${remoteEtag != null}, " +
            "hasLocalHash=${localHash != null})"
}

enum class JournalMergeStatus {
    APPLIED,
    RULE_MISSING,
    RULE_DISABLED,
    IDENTITY_MISMATCH,
    STALE_GENERATION,
    CORRUPT_SYNCED,
    CORRUPT_CONFIG,
    INVALID_COMPLETIONS,

    /** Unsafe/incomplete request (e.g. missing expected binding or generation). */
    INVALID_REQUEST,
    UNSUPPORTED,
}

/**
 * Result of [com.webdavsync.data.SyncStore.applyJournalCompletions]. `applied`
 * is the number of deterministic winners processed; `changed` is the number
 * of actual record mutations (inserted + updated + removed records).
 */
data class JournalCompletionResult(
    val status: JournalMergeStatus,
    val generation: Long = 0L,
    val applied: Int = 0,
    val changed: Int = 0,
    val inserted: Int = 0,
    val updated: Int = 0,
    val removed: Int = 0,
    val rejected: Int = 0,
) {
    val isApplied: Boolean get() = status == JournalMergeStatus.APPLIED

    /** Redacted: the generation counter is never rendered into logs. */
    override fun toString(): String =
        "JournalCompletionResult(status=$status, generation=<redacted>, " +
            "applied=$applied, changed=$changed, inserted=$inserted, " +
            "updated=$updated, removed=$removed, rejected=$rejected)"

    companion object {
        fun unsupported(): JournalCompletionResult =
            JournalCompletionResult(JournalMergeStatus.UNSUPPORTED)
    }
}

object JournalMerge {
    const val MAX_COMPLETIONS = TransferJournal.MAX_ENTRIES
    const val MAX_LOCAL_URI_CHARS = 4_096

    private val ALLOWED_DIRECTIONS = setOf("UPLOAD", "DOWNLOAD", "BASELINE")

    data class Outcome(
        val records: List<SyncedFileRecord>,
        val applied: Int = 0,
        val changed: Int = 0,
        val inserted: Int = 0,
        val updated: Int = 0,
        val removed: Int = 0,
        val rejected: Int = 0,
    )

    fun isValidCompletion(completion: JournalCompletion): Boolean {
        if (!TransferJournal.isValidRuleId(completion.ruleId)) return false
        if (!TransferJournal.isValidRelativePath(completion.relativePath)) return false
        if (completion.direction !in ALLOWED_DIRECTIONS) return false
        if (completion.syncedAtEpochMs < 0L) return false
        completion.localSize?.let { if (it < 0L) return false }
        completion.localModified?.let { if (it < 0L) return false }
        completion.remoteSize?.let { if (it < 0L) return false }
        completion.remoteModified?.let { if (it < 0L) return false }
        val flags = listOf(completion.removed, completion.tombstone, completion.integrityMismatch)
        if (flags.count { it } > 1) return false
        completion.localUri?.let { uri ->
            if (uri.isBlank() || uri.length > MAX_LOCAL_URI_CHARS) return false
            if (!TransferJournal.isWellFormedUtf16(uri)) return false
            if (uri.any { it.isISOControl() }) return false
        }
        completion.remoteEtag?.let { etag ->
            if (etag.isBlank() || etag.length > TransferJournal.MAX_ETAG_CHARS) return false
            if (!TransferJournal.isWellFormedUtf16(etag)) return false
            if (etag.any { it.isISOControl() }) return false
            if (TransferJournal.containsProhibitedContent(etag)) return false
        }
        completion.localHash?.let { hash ->
            if (!TransferJournal.isLowerHex(hash, TransferJournal.MAX_LOCAL_HASH_CHARS)) return false
        }
        return true
    }

    /** True when the whole completion batch can be accepted for [ruleId] fail-closed. */
    fun areValidForRule(ruleId: String, completions: List<JournalCompletion>): Boolean {
        if (completions.size > MAX_COMPLETIONS) return false
        return completions.all { it.ruleId == ruleId && isValidCompletion(it) }
    }

    /**
     * Maps a verified/terminal journal entry to deterministic completion
     * payload(s). Only `VERIFIED_DONE` and `INTEGRITY_MARKER` entries with an
     * outcome produce completions. Conflict entries produce both the copy
     * record (using [conflictCopyLocalUri]) and canonical record (using
     * [localUri]); a missing fresh local URI yields a completion that can
     * update an existing matching record but will not insert a new one.
     */
    fun completionsFromEntry(
        entry: JournalEntry,
        localUri: String? = null,
        conflictCopyLocalUri: String? = null,
        syncedAtEpochMs: Long = entry.updatedAtEpochMs,
    ): List<JournalCompletion> {
        val outcome = entry.outcome ?: return emptyList()
        when (entry.stage) {
            JournalStage.VERIFIED_DONE -> {
                val direction = outcome.direction.name
                val completion = when {
                    entry.action == JournalAction.EXPIRY_DELETE || outcome.tombstone -> {
                        JournalCompletion(
                            ruleId = entry.ruleId,
                            relativePath = entry.relativePath,
                            syncedAtEpochMs = syncedAtEpochMs,
                            direction = direction,
                            tombstone = true,
                            checksumVerified = outcome.checksumVerified,
                            ambiguousRecovery = outcome.ambiguousRecovery,
                        )
                    }
                    entry.action == JournalAction.DELETE_REMOTE ||
                        entry.action == JournalAction.DELETE_LOCAL ||
                        outcome.removedRelativePath != null -> {
                        JournalCompletion(
                            ruleId = entry.ruleId,
                            relativePath = outcome.removedRelativePath ?: entry.relativePath,
                            syncedAtEpochMs = syncedAtEpochMs,
                            direction = direction,
                            removed = true,
                            checksumVerified = outcome.checksumVerified,
                            ambiguousRecovery = outcome.ambiguousRecovery,
                        )
                    }
                    else -> completionFromOutcome(
                        ruleId = entry.ruleId,
                        relativePath = entry.relativePath,
                        outcome = outcome,
                        localUri = localUri,
                        syncedAtEpochMs = syncedAtEpochMs,
                    )
                }
                val result = ArrayList<JournalCompletion>(2)
                if (entry.action == JournalAction.CONFLICT_COPY ||
                    entry.action == JournalAction.CONFLICT_RESTORE
                ) {
                    val copyRel = entry.conflictCopyRel
                    val copyOutcome = entry.conflictCopyOutcome
                    if (copyRel != null && copyOutcome != null) {
                        result += completionFromOutcome(
                            ruleId = entry.ruleId,
                            relativePath = copyRel,
                            outcome = copyOutcome,
                            localUri = conflictCopyLocalUri,
                            syncedAtEpochMs = syncedAtEpochMs,
                        )
                    }
                }
                result += completion
                return result.filter(::isValidCompletion)
            }
            JournalStage.INTEGRITY_MARKER -> {
                val completion = completionFromOutcome(
                    ruleId = entry.ruleId,
                    relativePath = entry.relativePath,
                    outcome = outcome,
                    localUri = localUri,
                    syncedAtEpochMs = syncedAtEpochMs,
                ).copy(integrityMismatch = true, tombstone = false, removed = false)
                return if (isValidCompletion(completion)) listOf(completion) else emptyList()
            }
            else -> return emptyList()
        }
    }

    private fun completionFromOutcome(
        ruleId: String,
        relativePath: String,
        outcome: JournalOutcome,
        localUri: String?,
        syncedAtEpochMs: Long,
    ): JournalCompletion = JournalCompletion(
        ruleId = ruleId,
        relativePath = relativePath,
        syncedAtEpochMs = syncedAtEpochMs,
        direction = outcome.direction.name,
        localUri = localUri,
        localSize = outcome.localSize,
        localModified = outcome.localModified,
        remoteSize = outcome.remoteSize,
        remoteModified = outcome.remoteModified,
        remoteEtag = outcome.remoteEtag,
        localHash = outcome.localHash,
        tombstone = outcome.tombstone,
        removed = outcome.removedRelativePath != null,
        integrityMismatch = outcome.integrityMismatch,
        checksumVerified = outcome.checksumVerified,
        ambiguousRecovery = outcome.ambiguousRecovery,
    )

    /**
     * Deterministically applies [completions] for [ruleId] to [records].
     * Only records with exactly `ruleId == completion.ruleId` and
     * `relativePath == completion.relativePath` are touched. [protectedPaths]
     * paths are skipped (baseline preserved), and invalid/foreign completions
     * are counted as rejected without touching records.
     */
    fun apply(
        records: List<SyncedFileRecord>,
        ruleId: String,
        completions: List<JournalCompletion>,
        protectedPaths: Set<String> = emptySet(),
    ): Outcome {
        if (completions.size > MAX_COMPLETIONS) {
            return Outcome(records = records, rejected = completions.size)
        }
        val winnersByPath = LinkedHashMap<String, JournalCompletion>()
        var rejected = 0
        for (completion in completions) {
            if (completion.ruleId != ruleId || !isValidCompletion(completion)) {
                rejected++
                continue
            }
            if (completion.relativePath in protectedPaths) {
                rejected++
                continue
            }
            val existing = winnersByPath[completion.relativePath]
            if (existing == null || comparePrecedence(completion, existing) < 0) {
                winnersByPath[completion.relativePath] = completion
            }
        }
        val winners = winnersByPath.values.sortedBy { it.relativePath }
        val next = ArrayList<SyncedFileRecord>(records.size + winners.size)
        next.addAll(records)
        var applied = 0
        var changed = 0
        var inserted = 0
        var updated = 0
        var removed = 0
        for (completion in winners) {
            applied++
            val indices = next.indices.filter { index ->
                val record = next[index]
                record.ruleId == completion.ruleId &&
                    record.relativePath == completion.relativePath
            }
            when {
                completion.removed -> {
                    if (indices.isNotEmpty()) {
                        for (index in indices.asReversed()) {
                            val old = next[index]
                            // Older removals never delete a newer baseline; equal
                            // timestamp removals never clear existing protection.
                            if (completion.syncedAtEpochMs < old.syncedAtEpochMs) continue
                            if (completion.syncedAtEpochMs == old.syncedAtEpochMs &&
                                (old.integrityMismatch || old.tombstone)
                            ) {
                                continue
                            }
                            next.removeAt(index)
                            removed++
                            changed++
                        }
                    }
                }
                completion.tombstone -> {
                    for (index in indices) {
                        val old = next[index]
                        if (completion.syncedAtEpochMs < old.syncedAtEpochMs) continue
                        // Tombstones add protection and never clear an existing
                        // integrity marker; advance the timestamp so a later
                        // older upsert cannot clear the tombstone either.
                        val new = old.copy(
                            syncedAtEpochMs = maxOf(old.syncedAtEpochMs, completion.syncedAtEpochMs),
                            tombstone = true,
                        )
                        if (new != old) {
                            next[index] = new
                            updated++
                            changed++
                        }
                    }
                }
                completion.integrityMismatch -> {
                    if (indices.isNotEmpty()) {
                        for (index in indices) {
                            val old = next[index]
                            if (completion.syncedAtEpochMs < old.syncedAtEpochMs) continue
                            val new = old.copy(
                                ruleId = completion.ruleId,
                                relativePath = completion.relativePath,
                                syncedAtEpochMs = completion.syncedAtEpochMs,
                                direction = old.direction,
                                localUri = completion.localUri ?: old.localUri,
                                localSize = completion.localSize ?: old.localSize,
                                // 0 = unknown modified time in SyncedFileRecord;
                                // preserve the old baseline unless a real mtime
                                // was supplied (null and 0 both mean unknown).
                                localModified = completion.localModified?.takeIf { it > 0L }
                                    ?: old.localModified,
                                // Nullable: null preserves old; explicit 0 is a
                                // legitimate zero-byte remote size.
                                remoteSize = completion.remoteSize ?: old.remoteSize,
                                // Protection-increasing: markers never clear an
                                // existing tombstone at equal or newer timestamps.
                                tombstone = old.tombstone,
                                // Engine marker semantics preserve remote baseline.
                                remoteModified = old.remoteModified,
                                remoteEtag = old.remoteEtag,
                                localHash = old.localHash,
                                integrityMismatch = true,
                            )
                            if (new != old) {
                                next[index] = new
                                updated++
                                changed++
                            }
                        }
                    } else {
                        val uri = completion.localUri
                        if (uri != null) {
                            next += SyncedFileRecord(
                                localUri = uri,
                                ruleId = completion.ruleId,
                                relativePath = completion.relativePath,
                                syncedAtEpochMs = completion.syncedAtEpochMs,
                                // Engine marker insertion always creates an
                                // UPLOAD marker with empty remote baseline.
                                direction = "UPLOAD",
                                localSize = completion.localSize ?: 0L,
                                localModified = completion.localModified ?: 0L,
                                remoteSize = completion.remoteSize
                                    ?: completion.localSize
                                    ?: 0L,
                                tombstone = false,
                                remoteModified = 0L,
                                remoteEtag = null,
                                localHash = null,
                                integrityMismatch = true,
                            )
                            inserted++
                            changed++
                        }
                    }
                }
                else -> {
                    if (indices.isNotEmpty()) {
                        // Replace the first matching record; leave unrelated
                        // records in place. (Invariant: at most one record per
                        // rule/path in persisted state.)
                        val index = indices.first()
                        val old = next[index]
                        // Existing-record safety guard: older/equal clean
                        // completions never replace baseline metadata or clear
                        // protection; only a strictly newer clean transfer
                        // completion (verified re-upload/download) may replace
                        // the record and clear tombstone/integrityMismatch.
                        if (completion.syncedAtEpochMs > old.syncedAtEpochMs) {
                            val new = old.copy(
                                localUri = completion.localUri ?: old.localUri,
                                ruleId = completion.ruleId,
                                relativePath = completion.relativePath,
                                syncedAtEpochMs = completion.syncedAtEpochMs,
                                direction = completion.direction,
                                localSize = completion.localSize ?: old.localSize,
                                localModified = completion.localModified ?: old.localModified,
                                remoteSize = completion.remoteSize ?: old.remoteSize,
                                tombstone = false,
                                remoteModified = completion.remoteModified ?: old.remoteModified,
                                remoteEtag = completion.remoteEtag,
                                localHash = completion.localHash,
                                integrityMismatch = false,
                            )
                            if (new != old) {
                                next[index] = new
                                updated++
                                changed++
                            }
                        }
                    } else {
                        val uri = completion.localUri
                        if (uri != null) {
                            next += SyncedFileRecord(
                                localUri = uri,
                                ruleId = completion.ruleId,
                                relativePath = completion.relativePath,
                                syncedAtEpochMs = completion.syncedAtEpochMs,
                                direction = completion.direction,
                                localSize = completion.localSize ?: 0L,
                                localModified = completion.localModified ?: 0L,
                                remoteSize = completion.remoteSize ?: 0L,
                                tombstone = false,
                                remoteModified = completion.remoteModified ?: 0L,
                                remoteEtag = completion.remoteEtag,
                                localHash = completion.localHash,
                                integrityMismatch = false,
                            )
                            inserted++
                            changed++
                        }
                    }
                }
            }
        }
        return Outcome(
            records = next,
            applied = applied,
            changed = changed,
            inserted = inserted,
            updated = updated,
            removed = removed,
            rejected = rejected,
        )
    }

    /**
     * Ordering for duplicate completions on the same `(ruleId, relativePath)`:
     * newest `syncedAtEpochMs` wins, then safety precedence, then a stable
     * full-field comparison. Lower comparator value wins.
     */
    private fun comparePrecedence(a: JournalCompletion, b: JournalCompletion): Int {
        var result = b.syncedAtEpochMs.compareTo(a.syncedAtEpochMs)
        if (result != 0) return result
        result = kindRank(b).compareTo(kindRank(a))
        if (result != 0) return result
        result = compareNullable(a.localUri, b.localUri)
        if (result != 0) return result
        result = a.direction.compareTo(b.direction)
        if (result != 0) return result
        result = compareNullable(a.localSize, b.localSize)
        if (result != 0) return result
        result = compareNullable(a.localModified, b.localModified)
        if (result != 0) return result
        result = compareNullable(a.remoteSize, b.remoteSize)
        if (result != 0) return result
        result = compareNullable(a.remoteModified, b.remoteModified)
        if (result != 0) return result
        result = compareNullable(a.remoteEtag, b.remoteEtag)
        if (result != 0) return result
        result = compareNullable(a.localHash, b.localHash)
        if (result != 0) return result
        result = a.checksumVerified.compareTo(b.checksumVerified)
        if (result != 0) return result
        return a.ambiguousRecovery.compareTo(b.ambiguousRecovery)
    }

    private fun kindRank(completion: JournalCompletion): Int = when {
        completion.integrityMismatch -> 3
        completion.removed -> 2
        completion.tombstone -> 1
        else -> 0
    }

    private fun compareNullable(a: String?, b: String?): Int = when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> a.compareTo(b)
    }

    private fun compareNullable(a: Long?, b: Long?): Int = when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> a.compareTo(b)
    }
}
