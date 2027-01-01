package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * XFER-07 S1: pure transfer journal model and lifecycle helpers (no Android
 * imports; unit-testable on the JVM).
 *
 * ## What is persisted (allowlist)
 * A [JournalState] is a small, bounded write-ahead journal of *engaged*
 * actions only. Persisted fields are limited to:
 * - opaque IDs/bindings: rule id, profile id, opaque run id, stable entry key
 *   hash, 128-bit binding hash and 256-bit rule identity scope (hashes only);
 * - logical relative paths ([JournalEntry.relativePath], conflict copy path,
 *   optional logical backup reference) and bounded printable ETags;
 * - bounded numeric snapshots/timestamps/sizes, stage/action/outcome/error
 *   enums, attempt count, integrity flag, and optional opaque resume/spool/
 *   chunk references (hex/opaque basenames).
 *
 * Deliberately never persisted: server base URLs, usernames, passwords,
 * passphrases, auth headers, proxy/TLS material, raw request/response bodies
 * or XML errors, exception prose, absolute paths/SAF tree or document URIs,
 * file contents, local hash cache/listing snapshots or one-shot safety
 * approvals/nonces. The privacy guards reject control characters, unpaired
 * surrogates and obvious URL/credential/body markers in every persisted
 * string; this is a defense-in-depth allowlist, not a general DLP scanner.
 *
 * ## Canonicalization and caps
 * [TransferJournalCodec.encode] emits compact canonical JSON (schema v1,
 * fields in declaration order, defaults and explicit nulls included) after
 * validating and deterministically sorting runs by run id and entries by
 * entry key. [TransferJournalCodec.decode] rejects empty/invalid-UTF-8/oversized
 * input, duplicate object keys (including nested/escaped-equivalent keys),
 * excessive nesting, unsupported schema versions, unknown fields, invalid
 * enums/paths/fields and cap violations. Unknown fields in v1 are rejected
 * fail-closed; future schema changes must bump `schemaVersion` instead of
 * adding unchecked fields.
 *
 * Retention defaults: entries expire after [DEFAULT_ENTRY_TTL_MS] (7 days,
 * aligned with the 7-day resume-sidecar retention); unreferenced runs are
 * pruned after [DEFAULT_RUN_TTL_MS]. [TransferJournal.prune] is deterministic,
 * drops expired entries first, then evicts only non-protected stages
 * (`PLANNED`, `FAILED`, `VERIFIED_DONE`) oldest/tier-first to meet entry,
 * per-rule and serialized-byte caps. Protected stages (in-flight/trash/
 * backed-up/promoted/ambiguous/integrity/needs-attention) are never evicted;
 * if they alone exceed a cap the caller must fail closed (the codec rejects the
 * oversized state).
 */
object TransferJournal {
    const val SCHEMA_VERSION = 1
    const val MAX_ENTRIES = 256
    const val MAX_ENTRIES_PER_RULE = 128
    const val MAX_RUNS = 8
    const val MAX_SERIALIZED_BYTES = 256 * 1024
    const val MAX_JSON_DEPTH = 16
    const val MAX_ID_CHARS = 128
    const val MAX_RELATIVE_PATH_CHARS = 512
    const val MAX_ETAG_CHARS = 512
    const val MAX_REF_CHARS = 512
    const val MAX_LOCAL_HASH_CHARS = 64
    const val MAX_ENTRY_KEY_CHARS = 64
    const val MAX_BINDING_HASH_CHARS = 32
    const val MAX_SCOPE_CHARS = 64
    const val MAX_RESUME_KEY_CHARS = 32
    const val MAX_ATTEMPT_COUNT = 1_000
    const val MAX_COMPLETED_COUNT = 1_000_000
    const val DEFAULT_ENTRY_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_RUN_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_RUN_STALE_MS = 15L * 60L * 1000L

    /** Domain-separated SHA-256 helpers (length-prefixed fields like ResumeSidecar). */
    private const val ENTRY_KEY_DOMAIN = "wds-transfer-journal-entry-key-v1"
    private const val BINDING_HASH_DOMAIN = "wds-transfer-journal-binding-v1"
    private const val CONFIG_KEY_DOMAIN = "wds-transfer-journal-config-key-v1"

    /** Lower-case markers rejected in every persisted string field. */
    private val PROHIBITED_MARKERS = listOf(
        "://",
        "-----begin",
        "authorization:",
        "proxy-authorization:",
        "bearer ",
        "basic ",
        "password=",
        "passwd=",
        "passphrase=",
        "secret=",
        "token=",
        "approval=",
        "nonce=",
        "password:",
        "passphrase:",
        "secret:",
        "token:",
        "cookie:",
        "set-cookie:",
        "<?xml",
        "<d:error",
        "<html",
        "http/1.",
    )

    fun expiresAt(nowMs: Long): Long {
        val base = if (nowMs < 0L) 0L else nowMs
        return if (base > Long.MAX_VALUE - DEFAULT_ENTRY_TTL_MS) Long.MAX_VALUE
        else base + DEFAULT_ENTRY_TTL_MS
    }

    fun sha256Hex(bytes: ByteArray): String =
        toHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * Deterministic SHA-256 hex over a domain and length-prefixed UTF-8 fields.
     * Length prefixes make concatenation unambiguous (field boundaries and
     * domain separation are covered by the digest).
     */
    fun domainHashHex(domain: String, vararg fields: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(StandardCharsets.US_ASCII))
            digest.update(bytes)
            digest.update('\n'.code.toByte())
        }
        update(domain)
        fields.forEach(::update)
        return toHexLower(digest.digest())
    }

    /**
     * Stable 256-bit entry key from `(ruleId, relativePath, action,
     * conflictCopyRel?)`. Runs are intentionally not part of the key so a
     * restarted rule cannot create a second intent for the same engaged action;
     * conflict transactions include their deterministic copy path.
     */
    fun entryKeyFor(
        ruleId: String,
        relativePath: String,
        action: JournalAction,
        conflictCopyRel: String? = null,
    ): String = domainHashHex(
        ENTRY_KEY_DOMAIN,
        ruleId,
        relativePath,
        action.name,
        if (conflictCopyRel == null) "0" else "1",
        conflictCopyRel.orEmpty(),
    )

    /**
     * 128-bit opaque rule/profile binding hash: SHA-256 of the rule identity
     * scope (which already covers rule id, profile id, canonical account URL,
     * username, local tree/source, remote path, mode, filters and encryption
     * settings) plus the profile auth scheme. Only the truncated digest is
     * persisted; no URL, username, tree URI or passphrase is stored.
     */
    fun bindingHashFor(rule: FolderRule, profile: ServerProfile?): String =
        domainHashHex(
            BINDING_HASH_DOMAIN,
            rule.id,
            rule.profileId,
            LocalHashCache.scopeFor(rule, profile),
            profile?.auth?.name.orEmpty().trim().uppercase(Locale.ROOT),
        ).take(MAX_BINDING_HASH_CHARS)

    fun ruleIdentityScopeFor(rule: FolderRule, profile: ServerProfile?): String =
        LocalHashCache.scopeFor(rule, profile)

    /** Domain-separated invalidation key bound to a config generation and rule. */
    fun configKeyFor(configGeneration: Long, ruleId: String): String =
        domainHashHex(CONFIG_KEY_DOMAIN, configGeneration.toString(), ruleId)

    fun isLowerHex(value: String, length: Int): Boolean {
        if (value.length != length) return false
        for (c in value) {
            if (c !in '0'..'9' && c !in 'a'..'f') return false
        }
        return true
    }

    fun isValidRuleId(ruleId: String): Boolean =
        checkText(ruleId, MAX_ID_CHARS) == null && ruleId.isNotBlank()

    fun isValidRelativePath(path: String): Boolean =
        checkRelativePath(path, MAX_RELATIVE_PATH_CHARS) == null

    fun containsProhibitedContent(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        return PROHIBITED_MARKERS.any { lower.contains(it) }
    }

    fun isValidOutcome(outcome: JournalOutcome): Boolean = validateOutcome(outcome) == null

    fun isValidRun(run: JournalRun): Boolean = validateRun(run) == null

    fun isValidEntry(entry: JournalEntry): Boolean = validateEntry(entry) == null

    fun isValidState(state: JournalState): Boolean = validateState(state) == null

    /**
     * Canonical ordering only: runs sorted by run id, entries sorted by entry
     * key. Does not drop or repair anything; invalid/duplicate states remain
     * invalid and are rejected by the codec/validator.
     */
    fun normalizeState(state: JournalState): JournalState = state.copy(
        runs = state.runs.sortedBy { it.runId },
        entries = state.entries.sortedBy { it.entryKey },
    )

    fun findEntry(state: JournalState, entryKey: String): JournalEntry? =
        state.entries.firstOrNull { it.entryKey == entryKey }

    fun findEntry(
        state: JournalState,
        ruleId: String,
        relativePath: String,
        action: JournalAction,
        conflictCopyRel: String? = null,
    ): JournalEntry? = findEntry(
        state,
        entryKeyFor(ruleId, relativePath, action, conflictCopyRel),
    )

    fun entriesForRule(state: JournalState, ruleId: String): List<JournalEntry> =
        state.entries.filter { it.ruleId == ruleId }.sortedBy { it.entryKey }

    fun runsForRule(state: JournalState, ruleId: String): List<JournalRun> =
        state.runs.filter { it.ruleId == ruleId }.sortedBy { it.runId }

    /** Deterministic rule grouping (sorted rule ids, sorted entries per rule). */
    fun entriesGroupedByRule(state: JournalState): Map<String, List<JournalEntry>> =
        state.entries.sortedWith(compareBy({ it.ruleId }, { it.entryKey }))
            .groupBy { it.ruleId }

    fun addOrReplaceRun(state: JournalState, run: JournalRun): JournalState {
        if (!isValidRun(run)) return state
        val replaced = state.runs.filterNot { it.runId == run.runId } + run
        return state.copy(
            updatedAtEpochMs = maxOf(state.updatedAtEpochMs, run.updatedAtEpochMs),
            runs = replaced.sortedBy { it.runId },
        )
    }

    /**
     * Inserts/replaces [entry] by its stable entry key. Invalid entries are
     * ignored fail-closed (the stored state is returned unchanged). Callers
     * remain responsible for [prune]/cap enforcement on new intents.
     */
    fun upsertEntry(state: JournalState, entry: JournalEntry): JournalState {
        if (!isValidEntry(entry)) return state
        val replaced = state.entries.filterNot { it.entryKey == entry.entryKey } + entry
        return state.copy(
            updatedAtEpochMs = maxOf(state.updatedAtEpochMs, entry.updatedAtEpochMs),
            entries = replaced.sortedBy { it.entryKey },
        )
    }

    fun removeEntries(state: JournalState, entryKeys: Set<String>): JournalState {
        if (entryKeys.isEmpty()) return state
        return state.copy(entries = state.entries.filterNot { it.entryKey in entryKeys })
    }

    /**
     * Removes all entries and run headers owned by [ruleId]. Other rules and
     * the corrupt backup/state metadata are untouched.
     */
    fun removeRule(state: JournalState, ruleId: String): JournalState {
        if (ruleId.isBlank()) return state
        return state.copy(
            entries = state.entries.filterNot { it.ruleId == ruleId },
            runs = state.runs.filterNot { it.ruleId == ruleId },
        )
    }

    /**
     * Config generation mismatch invalidates the whole journal fail-closed:
     * entries/runs are discarded and the expected generation is recorded; a
     * matching generation returns the state unchanged.
     */
    fun reconcileConfigGeneration(state: JournalState, expectedGeneration: Long): JournalState {
        if (state.configGeneration == expectedGeneration) return state
        return JournalState(
            schemaVersion = SCHEMA_VERSION,
            configGeneration = expectedGeneration,
            updatedAtEpochMs = state.updatedAtEpochMs,
            entries = emptyList(),
            runs = emptyList(),
        )
    }

    /** Marks previous-process ACTIVE runs as INTERRUPTED deterministically. */
    fun markInterruptedRuns(state: JournalState, nowMs: Long): JournalState {
        val ts = if (nowMs < 0L) 0L else nowMs
        var changed = false
        val next = state.runs.map { run ->
            if (run.status == JournalRunStatus.ACTIVE) {
                changed = true
                run.copy(
                    status = JournalRunStatus.INTERRUPTED,
                    updatedAtEpochMs = maxOf(run.updatedAtEpochMs, ts),
                )
            } else {
                run
            }
        }.sortedBy { it.runId }
        if (!changed) return state
        return state.copy(runs = next, updatedAtEpochMs = maxOf(state.updatedAtEpochMs, ts))
    }

    fun staleActiveRuns(
        state: JournalState,
        nowMs: Long,
        staleAfterMs: Long = DEFAULT_RUN_STALE_MS,
    ): List<JournalRun> {
        val window = if (staleAfterMs < 0L) 0L else staleAfterMs
        return state.runs.filter { run ->
            run.status == JournalRunStatus.ACTIVE &&
                nowMs >= run.lastHeartbeatEpochMs &&
                nowMs - run.lastHeartbeatEpochMs >= window
        }.sortedBy { it.runId }
    }

    fun entriesAwaitingMerge(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            it.stage == JournalStage.VERIFIED_DONE ||
                it.stage == JournalStage.INTEGRITY_MARKER
        }

    fun entriesInFlight(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.IN_FLIGHT,
                JournalStage.REMOTE_TRASH_INTENT,
                JournalStage.REMOTE_TRASHED,
                JournalStage.LOCAL_BACKED_UP,
                JournalStage.PROMOTED,
                -> true
                else -> false
            }
        }

    fun entriesNeedingReconciliation(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.IN_FLIGHT,
                JournalStage.REMOTE_TRASH_INTENT,
                JournalStage.REMOTE_TRASHED,
                JournalStage.LOCAL_BACKED_UP,
                JournalStage.PROMOTED,
                JournalStage.VERIFIED_DONE,
                JournalStage.INTEGRITY_MARKER,
                JournalStage.AMBIGUOUS,
                -> true
                else -> false
            }
        }

    fun entriesAmbiguous(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.AMBIGUOUS }

    fun entriesFailed(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.FAILED }

    fun entriesNeedingAttention(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.FAILED,
                JournalStage.NEEDS_ATTENTION,
                JournalStage.AMBIGUOUS,
                -> true
                else -> false
            }
        }

    fun entriesWithTrashIntent(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.REMOTE_TRASH_INTENT }

    fun orphanEntries(state: JournalState): List<JournalEntry> {
        val runIds = state.runs.mapTo(HashSet()) { it.runId }
        return sortedEntries(state) { it.runId !in runIds }
    }

    fun orphanRuns(state: JournalState): List<JournalRun> {
        val referenced = state.entries.mapTo(HashSet()) { it.runId }
        return state.runs.filter { it.runId !in referenced }.sortedBy { it.runId }
    }

    fun activeRuns(state: JournalState): List<JournalRun> =
        state.runs.filter {
            it.status == JournalRunStatus.ACTIVE || it.status == JournalRunStatus.PAUSED
        }.sortedBy { it.runId }

    fun terminalRuns(state: JournalState): List<JournalRun> =
        state.runs.filter { it.status == JournalRunStatus.FINISHED }.sortedBy { it.runId }

    fun runsWithPendingCleanup(state: JournalState): List<JournalRun> =
        state.runs.filter { it.pendingCleanup }.sortedBy { it.runId }

    private fun sortedEntries(
        state: JournalState,
        predicate: (JournalEntry) -> Boolean,
    ): List<JournalEntry> = state.entries.filter(predicate).sortedBy { it.entryKey }

    /**
     * Deterministic bounded pruning (no clock extension on rollback: negative
     * ages are clamped by only expiring when `now >= expiresAt`).
     *
     * 1. Deduplicate runs/entries deterministically, drop orphan/mismatched
     *    entries, expired entries (`expiresAtEpochMs <= nowMs`) and stale
     *    unreferenced runs.
     * 2. Enforce [maxRuns]: runs with protected entries are retained; other
     *    runs are kept newest-first then by run id deterministically, and
     *    non-protected entries of dropped runs are discarded.
     * 3. Enforce [maxEntriesPerRule], then [maxEntries], by evicting only
     *    evictable stages in deterministic `(tier, updatedAt, entryKey)`
     *    order; protected entries are never evicted.
     * 4. Enforce [maxBytes] by evicting remaining evictable entries in the
     *    same order. If protected entries/runs alone exceed a cap the state is
     *    returned over cap so the codec fails closed instead of losing
     *    recovery-critical intents.
     */
    fun prune(
        state: JournalState,
        nowMs: Long,
        maxEntries: Int = MAX_ENTRIES,
        maxEntriesPerRule: Int = MAX_ENTRIES_PER_RULE,
        maxRuns: Int = MAX_RUNS,
        maxBytes: Int = MAX_SERIALIZED_BYTES,
    ): JournalState {
        val now = if (nowMs < 0L) 0L else nowMs
        val safeMaxEntries = maxEntries.coerceAtLeast(0)
        val safePerRule = maxEntriesPerRule.coerceAtLeast(0)
        val safeMaxRuns = maxRuns.coerceAtLeast(0)
        val safeMaxBytes = maxBytes.coerceAtLeast(0)

        // Deterministic duplicate resolution: newest updatedAt wins, then
        // fixed tie-breaks independent of input order.
        val dedupRuns = state.runs
            .sortedWith(
                compareByDescending<JournalRun> { it.updatedAtEpochMs }
                    .thenBy { it.runId }
                    .thenBy { it.status.ordinal }
                    .thenBy { it.phase.ordinal }
                    .thenBy { it.startedAtEpochMs }
                    .thenBy { it.completedCount }
                    .thenBy { if (it.pendingCleanup) 1 else 0 },
            )
            .distinctBy { it.runId }
            .sortedBy { it.runId }
        val runsById = dedupRuns.associateBy { it.runId }
        var entries = state.entries
            .sortedWith(
                compareByDescending<JournalEntry> { it.updatedAtEpochMs }
                    .thenBy { it.entryKey }
                    .thenBy { it.runId }
                    .thenBy { it.stage.ordinal }
                    .thenBy { it.conflictStage?.ordinal ?: -1 }
                    .thenBy { it.attemptCount }
                    .thenBy { it.expiresAtEpochMs },
            )
            .distinctBy { it.entryKey }
            .filter { entry ->
                val run = runsById[entry.runId] ?: return@filter false
                entry.ruleId == run.ruleId &&
                    entry.profileId == run.profileId &&
                    entry.bindingHash == run.bindingHash &&
                    entry.expiresAtEpochMs > now
            }
            .sortedBy { it.entryKey }

        var runs = pruneRunsAgainstEntries(dedupRuns, entries, now, safeMaxRuns)
        val keptRunIds = runs.mapTo(HashSet()) { it.runId }
        entries = entries.filter { it.runId in keptRunIds }

        // Per-rule cap: evict only evictable stages in deterministic order.
        val toDrop = HashSet<String>()
        for ((_, group) in entries.groupBy { it.ruleId }) {
            if (group.size <= safePerRule) continue
            var remaining = group.size
            for (candidate in group.filter(::isEvictable).sortedWith(evictionOrder())) {
                if (remaining <= safePerRule) break
                toDrop.add(candidate.entryKey)
                remaining--
            }
        }
        if (toDrop.isNotEmpty()) entries = entries.filterNot { it.entryKey in toDrop }

        // Global entry cap.
        if (entries.size > safeMaxEntries) {
            val current = entries.toMutableList()
            for (candidate in entries.filter(::isEvictable).sortedWith(evictionOrder())) {
                if (current.size <= safeMaxEntries) break
                current.removeAll { it.entryKey == candidate.entryKey }
            }
            entries = current
        }

        // Recompute run headers after entry eviction and enforce the run cap
        // again; protected entries always keep their run header.
        runs = pruneRunsAgainstEntries(runs, entries, now, safeMaxRuns)
        val finalRunIds = runs.mapTo(HashSet()) { it.runId }
        entries = entries.filter { it.runId in finalRunIds }

        var result = state.copy(
            schemaVersion = SCHEMA_VERSION,
            runs = runs.sortedBy { it.runId },
            entries = entries.sortedBy { it.entryKey },
        )

        // Byte cap: only evictable entries can be removed; compute exact
        // encoded byte sizes once (bounded after the count caps).
        if (TransferJournalCodec.encodedStateBytes(result) > safeMaxBytes) {
            result = evictForBytes(result, safeMaxBytes)
        }
        return normalizeState(result)
    }

    private fun pruneRunsAgainstEntries(
        runs: List<JournalRun>,
        entries: List<JournalEntry>,
        now: Long,
        maxRuns: Int,
    ): List<JournalRun> {
        val referenced = entries.mapTo(HashSet()) { it.runId }
        val hasProtected = entries.filter { isProtectedFromEviction(it) }
            .mapTo(HashSet()) { it.runId }
        val retained = runs.filter { run ->
            run.runId in referenced ||
                run.status == JournalRunStatus.ACTIVE ||
                run.status == JournalRunStatus.PAUSED ||
                !(run.status == JournalRunStatus.FINISHED ||
                    (now >= run.updatedAtEpochMs &&
                        now - run.updatedAtEpochMs >= DEFAULT_RUN_TTL_MS))
        }
        if (retained.size <= maxRuns) return retained.sortedBy { it.runId }
        val ordered = retained.sortedWith(
            compareByDescending<JournalRun> { it.runId in hasProtected }
                .thenByDescending { it.runId in referenced }
                .thenByDescending {
                    it.status == JournalRunStatus.ACTIVE || it.status == JournalRunStatus.PAUSED
                }
                .thenByDescending { it.updatedAtEpochMs }
                .thenBy { it.runId },
        )
        val kept = ordered.take(maxRuns).mapTo(HashSet()) { it.runId }
        // Protected entries' runs must never be silently orphaned; keep them
        // so the caller can fail closed rather than lose recovery state.
        val forced = hasProtected - kept
        val result = retained.filter { it.runId in kept || it.runId in forced }
        return result.sortedBy { it.runId }
    }

    private fun evictForBytes(state: JournalState, maxBytes: Int): JournalState {
        val entries = state.entries.toMutableList()
        val candidates = entries.filter(::isEvictable).sortedWith(evictionOrder())
        if (candidates.isEmpty()) return state
        // Compute exact byte contribution per entry once; state overhead is
        // the same JSON with an empty entries array.
        val overhead = TransferJournalCodec.encodedStateBytes(state.copy(entries = emptyList()))
        val sizes = HashMap<String, Int>()
        for (entry in entries) {
            sizes[entry.entryKey] = TransferJournalCodec.encodedEntryBytes(entry)
        }
        var total = overhead + sizes.values.sum() + maxOf(0, entries.size - 1)
        for (candidate in candidates) {
            if (total <= maxBytes) break
            val removedSize = sizes[candidate.entryKey] ?: 0
            entries.removeAll { it.entryKey == candidate.entryKey }
            total -= removedSize + if (entries.isNotEmpty()) 1 else 0
            if (total < 0) total = 0
        }
        return state.copy(entries = entries.sortedBy { it.entryKey })
    }

    /** Evictable stages only; protected recovery stages are never evicted. */
    fun isProtectedFromEviction(entry: JournalEntry): Boolean = !isEvictable(entry)

    fun isEvictable(entry: JournalEntry): Boolean = when (entry.stage) {
        JournalStage.PLANNED,
        JournalStage.FAILED,
        JournalStage.VERIFIED_DONE,
        -> true
        else -> false
    }

    private fun evictionTier(stage: JournalStage): Int = when (stage) {
        JournalStage.PLANNED -> 0
        JournalStage.FAILED -> 1
        JournalStage.VERIFIED_DONE -> 2
        else -> Int.MAX_VALUE
    }

    private fun evictionOrder(): Comparator<JournalEntry> =
        compareBy<JournalEntry> { evictionTier(it.stage) }
            .thenBy { it.updatedAtEpochMs }
            .thenBy { it.entryKey }

    /** Stage classification helpers for recovery/UI callers. */
    fun isTerminalStage(stage: JournalStage): Boolean = when (stage) {
        JournalStage.VERIFIED_DONE,
        JournalStage.INTEGRITY_MARKER,
        JournalStage.FAILED,
        JournalStage.NEEDS_ATTENTION,
        -> true
        else -> false
    }

    fun isActiveStage(stage: JournalStage): Boolean = when (stage) {
        JournalStage.PLANNED,
        JournalStage.IN_FLIGHT,
        JournalStage.REMOTE_TRASH_INTENT,
        JournalStage.REMOTE_TRASHED,
        JournalStage.LOCAL_BACKED_UP,
        JournalStage.PROMOTED,
        JournalStage.AMBIGUOUS,
        -> true
        else -> false
    }

    fun isActiveRun(run: JournalRun): Boolean =
        run.status == JournalRunStatus.ACTIVE || run.status == JournalRunStatus.PAUSED

    fun isTerminalRun(run: JournalRun): Boolean = run.status == JournalRunStatus.FINISHED

    fun validateOutcome(outcome: JournalOutcome): JournalCodecError? {
        if (outcome.localSize < 0L || outcome.localModified < 0L ||
            outcome.remoteSize < 0L || outcome.remoteModified < 0L
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        outcome.remoteEtag?.let { checkText(it, MAX_ETAG_CHARS)?.let { e -> return e } }
        outcome.localHash?.let {
            if (!isLowerHex(it, MAX_LOCAL_HASH_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        outcome.removedRelativePath?.let {
            checkRelativePath(it, MAX_RELATIVE_PATH_CHARS)?.let { e -> return e }
        }
        if (outcome.tombstone && outcome.removedRelativePath != null) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateRun(run: JournalRun): JournalCodecError? {
        checkText(run.runId, MAX_ID_CHARS)?.let { return it }
        if (run.runId.isBlank()) return JournalCodecError.INVALID_FIELD
        checkText(run.ruleId, MAX_ID_CHARS)?.let { return it }
        if (run.ruleId.isBlank()) return JournalCodecError.INVALID_FIELD
        checkText(run.profileId, MAX_ID_CHARS)?.let { return it }
        if (run.profileId.isBlank()) return JournalCodecError.INVALID_FIELD
        if (!isLowerHex(run.bindingHash, MAX_BINDING_HASH_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        if (!isLowerHex(run.ruleIdentityScope, MAX_SCOPE_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        if (run.startedAtEpochMs < 0L || run.updatedAtEpochMs < run.startedAtEpochMs ||
            run.lastHeartbeatEpochMs < run.startedAtEpochMs
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        if (run.completedCount !in 0..MAX_COMPLETED_COUNT) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateEntry(entry: JournalEntry): JournalCodecError? {
        checkText(entry.entryKey, MAX_ENTRY_KEY_CHARS)?.let { return it }
        if (!isLowerHex(entry.entryKey, MAX_ENTRY_KEY_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        checkText(entry.runId, MAX_ID_CHARS)?.let { return it }
        if (entry.runId.isBlank()) return JournalCodecError.INVALID_FIELD
        checkText(entry.ruleId, MAX_ID_CHARS)?.let { return it }
        if (entry.ruleId.isBlank()) return JournalCodecError.INVALID_FIELD
        checkText(entry.profileId, MAX_ID_CHARS)?.let { return it }
        if (entry.profileId.isBlank()) return JournalCodecError.INVALID_FIELD
        if (!isLowerHex(entry.bindingHash, MAX_BINDING_HASH_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        checkRelativePath(entry.relativePath, MAX_RELATIVE_PATH_CHARS)?.let { return it }
        if (entry.localSize < 0L || entry.localModified < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.remoteSize != null && entry.remoteSize < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.remoteModified != null && entry.remoteModified < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        entry.localHash?.let {
            if (!isLowerHex(it, MAX_LOCAL_HASH_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        entry.remoteEtag?.let { checkText(it, MAX_ETAG_CHARS)?.let { e -> return e } }
        entry.resumeKey?.let {
            if (!isLowerHex(it, MAX_RESUME_KEY_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        if ((entry.sidecarPresent || entry.tempNameKind != JournalTempNameKind.NONE) &&
            entry.resumeKey == null
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        entry.spoolRef?.let { checkOpaqueRef(it, MAX_REF_CHARS)?.let { e -> return e } }
        entry.backupRef?.let { checkRelativePath(it, MAX_REF_CHARS)?.let { e -> return e } }
        entry.chunkRef?.let { checkOpaqueRef(it, MAX_REF_CHARS)?.let { e -> return e } }
        entry.conflictCopyRel?.let {
            checkRelativePath(it, MAX_RELATIVE_PATH_CHARS)?.let { e -> return e }
        }
        entry.conflictCopyOutcome?.let { validateOutcome(it)?.let { e -> return e } }
        entry.outcome?.let { validateOutcome(it)?.let { e -> return e } }

        if (entry.attemptCount !in 0..MAX_ATTEMPT_COUNT) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.firstAttemptAtEpochMs < 0L || entry.updatedAtEpochMs < 0L ||
            entry.expiresAtEpochMs < 0L
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.firstAttemptAtEpochMs > entry.updatedAtEpochMs ||
            entry.expiresAtEpochMs < entry.updatedAtEpochMs
        ) {
            return JournalCodecError.INVALID_FIELD
        }

        val conflictAction = entry.action == JournalAction.CONFLICT_COPY ||
            entry.action == JournalAction.CONFLICT_RESTORE
        if (conflictAction) {
            if (entry.conflictCopyRel == null || entry.conflictStage == null) {
                return JournalCodecError.INVALID_FIELD
            }
            if (entry.conflictCopyRel == entry.relativePath) {
                return JournalCodecError.INVALID_FIELD
            }
        } else {
            if (entry.conflictCopyRel != null || entry.conflictStage != null ||
                entry.conflictCopyOutcome != null
            ) {
                return JournalCodecError.INVALID_FIELD
            }
        }
        val copyOutcomeAllowed = conflictAction &&
            entry.conflictStage!!.ordinal >= JournalConflictStage.COPY_UPLOADED.ordinal
        val copyOutcomeRequired = copyOutcomeAllowed &&
            entry.stage != JournalStage.INTEGRITY_MARKER &&
            entry.stage != JournalStage.PLANNED
        if (entry.conflictCopyOutcome != null && !copyOutcomeAllowed) {
            return JournalCodecError.INVALID_FIELD
        }
        if (copyOutcomeRequired && entry.conflictCopyOutcome == null) {
            return JournalCodecError.INVALID_FIELD
        }

        when (entry.stage) {
            JournalStage.PLANNED -> {
                if (entry.outcome != null || entry.conflictCopyOutcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount != 0) return JournalCodecError.INVALID_FIELD
            }
            JournalStage.VERIFIED_DONE -> {
                val outcome = entry.outcome ?: return JournalCodecError.INVALID_FIELD
                if (outcome.integrityMismatch || entry.integrity) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.errorClass != null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
                when (entry.action) {
                    JournalAction.EXPIRY_DELETE -> {
                        if (!outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    JournalAction.DELETE_REMOTE,
                    JournalAction.DELETE_LOCAL,
                    -> {
                        if (outcome.tombstone ||
                            outcome.removedRelativePath != entry.relativePath
                        ) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    JournalAction.CONFLICT_COPY,
                    JournalAction.CONFLICT_RESTORE,
                    -> {
                        if (entry.conflictStage != JournalConflictStage.DONE) {
                            return JournalCodecError.INVALID_FIELD
                        }
                        if (entry.conflictCopyOutcome == null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                        if (outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    else -> {
                        if (outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                }
            }
            JournalStage.INTEGRITY_MARKER -> {
                val outcome = entry.outcome ?: return JournalCodecError.INVALID_FIELD
                if (!entry.integrity || !outcome.integrityMismatch) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.errorClass != JournalErrorClass.INTEGRITY_MISMATCH) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
                if (conflictAction && entry.conflictCopyOutcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
            }
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
            -> {
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.errorClass == null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
            JournalStage.AMBIGUOUS -> {
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
            else -> {
                // IN_FLIGHT, REMOTE_TRASH_INTENT, REMOTE_TRASHED,
                // LOCAL_BACKED_UP, PROMOTED.
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
        }

        if (conflictAction) {
            val conflictStage = entry.conflictStage!!
            if (conflictStage == JournalConflictStage.DONE &&
                entry.stage != JournalStage.VERIFIED_DONE
            ) {
                return JournalCodecError.INVALID_FIELD
            }
        }

        if (entry.entryKey != entryKeyFor(
                entry.ruleId,
                entry.relativePath,
                entry.action,
                entry.conflictCopyRel,
            )
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateState(state: JournalState): JournalCodecError? {
        if (state.schemaVersion != SCHEMA_VERSION) return JournalCodecError.UNSUPPORTED_VERSION
        if (state.configGeneration < 0L || state.updatedAtEpochMs < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        if (state.runs.size > MAX_RUNS) return JournalCodecError.CAP_EXCEEDED
        if (state.entries.size > MAX_ENTRIES) return JournalCodecError.CAP_EXCEEDED
        val runIds = HashSet<String>()
        for (run in state.runs) {
            validateRun(run)?.let { return it }
            if (!runIds.add(run.runId)) return JournalCodecError.DUPLICATE_RUN
        }
        val runsById = state.runs.associateBy { it.runId }
        val entryKeys = HashSet<String>()
        val perRule = HashMap<String, Int>()
        for (entry in state.entries) {
            validateEntry(entry)?.let { return it }
            if (!entryKeys.add(entry.entryKey)) return JournalCodecError.DUPLICATE_ENTRY
            val run = runsById[entry.runId] ?: return JournalCodecError.ORPHAN_ENTRY
            if (entry.ruleId != run.ruleId || entry.profileId != run.profileId ||
                entry.bindingHash != run.bindingHash
            ) {
                return JournalCodecError.INVALID_STATE
            }
            val count = (perRule[entry.ruleId] ?: 0) + 1
            if (count > MAX_ENTRIES_PER_RULE) return JournalCodecError.CAP_EXCEEDED
            perRule[entry.ruleId] = count
        }
        return null
    }

    /**
     * Validates an entry stage transition. Same-stage updates are allowed;
     * otherwise transitions follow a conservative forward DAG and conflict
     * transactions must never move their [JournalConflictStage] backward.
     * Immutable identity/binding fields and attempt counts must not regress.
     */
    fun validateTransition(from: JournalEntry, to: JournalEntry): JournalTransitionError? {
        if (!isValidEntry(to)) return JournalTransitionError.INVALID_TARGET
        if (from.entryKey != to.entryKey ||
            from.runId != to.runId ||
            from.ruleId != to.ruleId ||
            from.profileId != to.profileId ||
            from.bindingHash != to.bindingHash ||
            from.relativePath != to.relativePath ||
            from.action != to.action ||
            from.conflictCopyRel != to.conflictCopyRel
        ) {
            return JournalTransitionError.INVALID_TRANSITION
        }
        if (to.attemptCount < from.attemptCount) return JournalTransitionError.INVALID_TRANSITION
        if (to.stage != from.stage && to.stage !in allowedNextStages(from.stage)) {
            return JournalTransitionError.INVALID_TRANSITION
        }
        val fromConflict = from.conflictStage
        val toConflict = to.conflictStage
        if (fromConflict != null && toConflict != null &&
            toConflict.ordinal < fromConflict.ordinal
        ) {
            return JournalTransitionError.INVALID_CONFLICT_TRANSITION
        }
        return null
    }

    fun canTransition(from: JournalEntry, to: JournalEntry): Boolean =
        validateTransition(from, to) == null

    private fun allowedNextStages(stage: JournalStage): Set<JournalStage> = when (stage) {
        JournalStage.PLANNED -> setOf(
            JournalStage.IN_FLIGHT,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.IN_FLIGHT -> setOf(
            JournalStage.REMOTE_TRASH_INTENT,
            JournalStage.REMOTE_TRASHED,
            JournalStage.LOCAL_BACKED_UP,
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.REMOTE_TRASH_INTENT -> setOf(
            JournalStage.REMOTE_TRASHED,
            JournalStage.IN_FLIGHT,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.REMOTE_TRASHED -> setOf(
            JournalStage.LOCAL_BACKED_UP,
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
            JournalStage.IN_FLIGHT,
        )
        JournalStage.LOCAL_BACKED_UP -> setOf(
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.PROMOTED -> setOf(
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.AMBIGUOUS -> setOf(
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.VERIFIED_DONE,
        JournalStage.INTEGRITY_MARKER,
        JournalStage.FAILED,
        JournalStage.NEEDS_ATTENTION,
        -> emptySet()
    }

    private fun checkRelativePath(value: String, maxChars: Int): JournalCodecError? {
        checkText(value, maxChars)?.let { return it }
        if (value.isBlank() || !SafetyPaths.isSafeRelativePath(value)) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    private fun checkOpaqueRef(value: String, maxChars: Int): JournalCodecError? {
        checkText(value, maxChars)?.let { return it }
        if (value.isBlank() || !SafetyPaths.isSafeSegment(value)) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    private fun checkText(value: String, maxChars: Int): JournalCodecError? {
        if (!isWellFormedUtf16(value)) return JournalCodecError.INVALID_UTF8
        if (value.length > maxChars) return JournalCodecError.CAP_EXCEEDED
        if (value.any { it.isISOControl() }) return JournalCodecError.INVALID_FIELD
        if (containsProhibitedContent(value)) return JournalCodecError.PROHIBITED_CONTENT
        return null
    }

    internal fun isWellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) {
                    return false
                }
                i += 2
            } else if (Character.isLowSurrogate(c)) {
                return false
            } else {
                i++
            }
        }
        return true
    }

    internal fun toHexLower(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}

@Serializable
enum class JournalAction {
    UPLOAD,
    REPLACE_UPLOAD,
    DOWNLOAD,
    REPLACE_DOWNLOAD,
    DELETE_REMOTE,
    DELETE_LOCAL,
    EXPIRY_DELETE,
    CONFLICT_COPY,
    CONFLICT_RESTORE,
}

@Serializable
enum class JournalStage {
    PLANNED,
    IN_FLIGHT,
    REMOTE_TRASH_INTENT,
    REMOTE_TRASHED,
    LOCAL_BACKED_UP,
    PROMOTED,
    VERIFIED_DONE,
    INTEGRITY_MARKER,
    AMBIGUOUS,
    FAILED,
    NEEDS_ATTENTION,
}

@Serializable
enum class JournalConflictStage {
    INTENT,
    COPY_LOCAL,
    COPY_UPLOADED,
    CANONICAL_RESTORE_STARTED,
    CANONICAL_RESTORED,
    DONE,
}

@Serializable
enum class JournalRunStatus { ACTIVE, INTERRUPTED, PAUSED, FINISHED }

@Serializable
enum class JournalRunPhase { SCANNING, TRANSFERRING, CONFLICT, DELETING, CLEANUP }

@Serializable
enum class JournalRunSource { PERIODIC, MANUAL, RETRY, AUTOMATION }

@Serializable
enum class JournalOutcomeDirection { UPLOAD, DOWNLOAD, BASELINE }

@Serializable
enum class JournalErrorClass {
    NETWORK,
    TIMEOUT,
    CONFLICT,
    PRECONDITION_FAILED,
    INTEGRITY_MISMATCH,
    PERMISSION_DENIED,
    QUOTA,
    IO,
    STORAGE_FULL,
    JOURNAL_FULL,
    UNSUPPORTED,
    INTERRUPTED,
    CANCELLED,
    UNKNOWN,
}

@Serializable
enum class JournalTempNameKind { NONE, STABLE, RANDOM }

@Serializable
enum class JournalTransitionError {
    INVALID_TARGET,
    INVALID_TRANSITION,
    INVALID_CONFLICT_TRANSITION,
}

@Serializable
data class JournalOutcome(
    val direction: JournalOutcomeDirection,
    val localSize: Long = 0L,
    val localModified: Long = 0L,
    val remoteSize: Long = 0L,
    val remoteModified: Long = 0L,
    val remoteEtag: String? = null,
    val localHash: String? = null,
    val integrityMismatch: Boolean = false,
    val tombstone: Boolean = false,
    val removedRelativePath: String? = null,
    val checksumVerified: Boolean = false,
    val ambiguousRecovery: Boolean = false,
) {
    /** Redacted: never prints paths, ETags or hashes. */
    override fun toString(): String =
        "JournalOutcome(direction=$direction, localSize=$localSize, " +
            "remoteSize=$remoteSize, integrityMismatch=$integrityMismatch, " +
            "tombstone=$tombstone, removed=${removedRelativePath != null}, " +
            "checksumVerified=$checksumVerified, ambiguousRecovery=$ambiguousRecovery)"
}

@Serializable
data class JournalEntry(
    val entryKey: String,
    val runId: String,
    val ruleId: String,
    val profileId: String,
    val bindingHash: String,
    val relativePath: String,
    val action: JournalAction,
    val stage: JournalStage,
    val conflictStage: JournalConflictStage? = null,
    val localSize: Long = 0L,
    val localModified: Long = 0L,
    val localHash: String? = null,
    val remoteSize: Long? = null,
    val remoteEtag: String? = null,
    val remoteModified: Long? = null,
    val resumeKey: String? = null,
    val tempNameKind: JournalTempNameKind = JournalTempNameKind.NONE,
    val sidecarPresent: Boolean = false,
    val spoolRef: String? = null,
    val conflictCopyRel: String? = null,
    val backupRef: String? = null,
    val chunkRef: String? = null,
    val attemptCount: Int = 0,
    val firstAttemptAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long = 0L,
    val outcome: JournalOutcome? = null,
    val conflictCopyOutcome: JournalOutcome? = null,
    val errorClass: JournalErrorClass? = null,
    val integrity: Boolean = false,
) {
    /** Redacted: never prints paths, refs, ETags, hashes or secrets. */
    override fun toString(): String =
        "JournalEntry(entryKey=${entryKey.take(8)}, runId=${runId.take(8)}, " +
            "ruleId=${ruleId.take(8)}, action=$action, stage=$stage, " +
            "conflictStage=$conflictStage, attemptCount=$attemptCount, " +
            "updatedAtEpochMs=$updatedAtEpochMs, expiresAtEpochMs=$expiresAtEpochMs, " +
            "integrity=$integrity, hasOutcome=${outcome != null})"
}

@Serializable
data class JournalRun(
    val runId: String,
    val ruleId: String,
    val profileId: String,
    val bindingHash: String,
    val ruleIdentityScope: String,
    val startedAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val status: JournalRunStatus = JournalRunStatus.ACTIVE,
    val phase: JournalRunPhase = JournalRunPhase.SCANNING,
    val source: JournalRunSource = JournalRunSource.PERIODIC,
    val completedCount: Int = 0,
    val lastHeartbeatEpochMs: Long = startedAtEpochMs,
    val pendingCleanup: Boolean = false,
) {
    /** Redacted: only opaque short IDs and counts/enums. */
    override fun toString(): String =
        "JournalRun(runId=${runId.take(8)}, ruleId=${ruleId.take(8)}, " +
            "status=$status, phase=$phase, source=$source, " +
            "completedCount=$completedCount, pendingCleanup=$pendingCleanup, " +
            "updatedAtEpochMs=$updatedAtEpochMs)"
}

@Serializable
data class JournalState(
    val schemaVersion: Int = TransferJournalCodec.SCHEMA_VERSION,
    val configGeneration: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val entries: List<JournalEntry> = emptyList(),
    val runs: List<JournalRun> = emptyList(),
) {
    /** Redacted: counts only; never paths/refs/secrets. */
    override fun toString(): String =
        "JournalState(schemaVersion=$schemaVersion, " +
            "configGeneration=$configGeneration, updatedAtEpochMs=$updatedAtEpochMs, " +
            "entries=${entries.size}, runs=${runs.size})"
}

sealed interface JournalDecodeResult {
    data class Valid(val state: JournalState) : JournalDecodeResult
    data class Invalid(val reason: JournalCodecError) : JournalDecodeResult
}

sealed interface JournalEncodeResult {
    data class Valid(val json: String) : JournalEncodeResult
    data class Invalid(val reason: JournalCodecError) : JournalEncodeResult
}

enum class JournalCodecError {
    EMPTY,
    INVALID_UTF8,
    OVERSIZED,
    MALFORMED_JSON,
    DUPLICATE_KEY,
    DEPTH_EXCEEDED,
    UNSUPPORTED_VERSION,
    INVALID_SCHEMA,
    INVALID_FIELD,
    PROHIBITED_CONTENT,
    CAP_EXCEEDED,
    DUPLICATE_ENTRY,
    DUPLICATE_RUN,
    ORPHAN_ENTRY,
    INVALID_STATE,
}

/**
 * Strict deterministic codec for the schema-v1 transfer journal.
 *
 * Decode accepts only schemaVersion=1 JSON with no unknown fields, no duplicate
 * object keys, bounded nesting/size/fields and fully valid entries/runs. Any
 * failure returns [JournalDecodeResult.Invalid] with a stable reason and never
 * throws for untrusted input. Encode validates/canonicalizes and rejects
 * prohibited content, invalid states, cap violations or oversized output.
 */
object TransferJournalCodec {
    const val SCHEMA_VERSION = TransferJournal.SCHEMA_VERSION

    private val journalJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        allowStructuredMapKeys = false
    }

    fun encode(state: JournalState): JournalEncodeResult {
        TransferJournal.validateState(state)?.let { return JournalEncodeResult.Invalid(it) }
        val canonical = TransferJournal.normalizeState(state)
        val json = try {
            journalJson.encodeToString(JournalState.serializer(), canonical)
        } catch (_: Exception) {
            return JournalEncodeResult.Invalid(JournalCodecError.INVALID_STATE)
        }
        if (utf8ByteLengthExceeds(json, TransferJournal.MAX_SERIALIZED_BYTES)) {
            return JournalEncodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        return JournalEncodeResult.Valid(json)
    }

    fun encodeOrNull(state: JournalState): String? =
        (encode(state) as? JournalEncodeResult.Valid)?.json

    fun decode(raw: String?): JournalDecodeResult {
        if (raw == null || raw.isEmpty()) return JournalDecodeResult.Invalid(JournalCodecError.EMPTY)
        if (raw.length > TransferJournal.MAX_SERIALIZED_BYTES ||
            utf8ByteLengthExceeds(raw, TransferJournal.MAX_SERIALIZED_BYTES)
        ) {
            return JournalDecodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        if (!TransferJournal.isWellFormedUtf16(raw)) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_UTF8)
        }
        scanJson(raw)?.let { return JournalDecodeResult.Invalid(it) }
        val element = try {
            journalJson.parseToJsonElement(raw)
        } catch (_: Exception) {
            return JournalDecodeResult.Invalid(JournalCodecError.MALFORMED_JSON)
        }
        if (element !is JsonObject) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        }
        val versionElement = element["schemaVersion"]
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        val versionPrimitive = versionElement as? JsonPrimitive
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        if (versionPrimitive.isString) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        }
        val version = versionPrimitive.content.toIntOrNull()
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        if (version != SCHEMA_VERSION) {
            return JournalDecodeResult.Invalid(JournalCodecError.UNSUPPORTED_VERSION)
        }
        validateRawShape(element)?.let { return JournalDecodeResult.Invalid(it) }
        val state = try {
            journalJson.decodeFromJsonElement(JournalState.serializer(), element)
        } catch (_: Exception) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        }
        TransferJournal.validateState(state)?.let {
            return JournalDecodeResult.Invalid(it)
        }
        return JournalDecodeResult.Valid(TransferJournal.normalizeState(state))
    }

    fun decode(bytes: ByteArray?): JournalDecodeResult {
        if (bytes == null || bytes.isEmpty()) {
            return JournalDecodeResult.Invalid(JournalCodecError.EMPTY)
        }
        if (bytes.size > TransferJournal.MAX_SERIALIZED_BYTES) {
            return JournalDecodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        val text = decodeUtf8Strict(bytes)
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_UTF8)
        return decode(text)
    }

    // Schema v1 requires the exact canonical field set at every object level;
    // missing fields (which kotlinx would otherwise default) and unknown
    // fields both fail closed.
    private val STATE_KEYS = setOf(
        "schemaVersion", "configGeneration", "updatedAtEpochMs", "entries", "runs",
    )
    private val RUN_KEYS = setOf(
        "runId", "ruleId", "profileId", "bindingHash", "ruleIdentityScope",
        "startedAtEpochMs", "updatedAtEpochMs", "status", "phase", "source",
        "completedCount", "lastHeartbeatEpochMs", "pendingCleanup",
    )
    private val ENTRY_KEYS = setOf(
        "entryKey", "runId", "ruleId", "profileId", "bindingHash", "relativePath",
        "action", "stage", "conflictStage", "localSize", "localModified",
        "localHash", "remoteSize", "remoteEtag", "remoteModified", "resumeKey",
        "tempNameKind", "sidecarPresent", "spoolRef", "conflictCopyRel",
        "backupRef", "chunkRef", "attemptCount", "firstAttemptAtEpochMs",
        "updatedAtEpochMs", "expiresAtEpochMs", "outcome", "conflictCopyOutcome",
        "errorClass", "integrity",
    )
    private val OUTCOME_KEYS = setOf(
        "direction", "localSize", "localModified", "remoteSize", "remoteModified",
        "remoteEtag", "localHash", "integrityMismatch", "tombstone",
        "removedRelativePath", "checksumVerified", "ambiguousRecovery",
    )

    private fun hasExactKeys(obj: JsonObject, expected: Set<String>): Boolean =
        obj.size == expected.size && obj.keys.containsAll(expected)

    private fun validateRawShape(root: JsonObject): JournalCodecError? {
        if (!hasExactKeys(root, STATE_KEYS)) return JournalCodecError.INVALID_SCHEMA
        val entries = root["entries"] as? JsonArray ?: return JournalCodecError.INVALID_SCHEMA
        for (item in entries) {
            val entry = item as? JsonObject ?: return JournalCodecError.INVALID_SCHEMA
            if (!hasExactKeys(entry, ENTRY_KEYS)) return JournalCodecError.INVALID_SCHEMA
            if (!hasValidOutcomeShape(entry["outcome"])) return JournalCodecError.INVALID_SCHEMA
            if (!hasValidOutcomeShape(entry["conflictCopyOutcome"])) {
                return JournalCodecError.INVALID_SCHEMA
            }
        }
        val runs = root["runs"] as? JsonArray ?: return JournalCodecError.INVALID_SCHEMA
        for (item in runs) {
            val run = item as? JsonObject ?: return JournalCodecError.INVALID_SCHEMA
            if (!hasExactKeys(run, RUN_KEYS)) return JournalCodecError.INVALID_SCHEMA
        }
        return null
    }

    private fun hasValidOutcomeShape(element: Any?): Boolean =
        when (element) {
            JsonNull -> true
            is JsonObject -> hasExactKeys(element, OUTCOME_KEYS)
            else -> false
        }

    internal fun encodedEntryBytes(entry: JournalEntry): Int =
        utf8ByteLength(journalJson.encodeToString(JournalEntry.serializer(), entry))

    internal fun encodedStateBytes(state: JournalState): Int =
        utf8ByteLength(journalJson.encodeToString(JournalState.serializer(), state))

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    private fun utf8ByteLength(text: String): Int {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes >= Int.MAX_VALUE) return Int.MAX_VALUE
            i += step
        }
        return bytes.toInt()
    }

    private fun utf8ByteLengthExceeds(text: String, limit: Int): Boolean {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes > limit) return true
            i += step
        }
        return false
    }

    private class JsonObjectFrame {
        val keys = HashSet<String>()
        var expectKey = true
    }

    private val JSON_ARRAY_FRAME = Any()

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Bounded linear lexical scan rejecting duplicate object keys (including
     * nested objects and escaped-equivalent keys), excessive nesting and
     * unescaped control characters before kotlinx's last-wins decoder can
     * hide them. Returns null for a lexically plausible document; malformed
     * syntax is then rejected by the JSON parser.
     */
    private fun scanJson(json: String): JournalCodecError? {
        val stack = ArrayList<Any>(8)
        var i = 0
        val n = json.length
        var started = false
        while (i < n) {
            val c = json[i]
            when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> i++
                c == '"' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    val isKey = frame != null && frame.expectKey
                    val key = if (isKey) StringBuilder() else null
                    i++
                    var closed = false
                    while (i < n) {
                        val ch = json[i]
                        when {
                            ch == '"' -> {
                                i++
                                closed = true
                            }
                            ch == '\\' -> {
                                i++
                                if (i >= n) return JournalCodecError.MALFORMED_JSON
                                val esc = json[i]
                                when (esc) {
                                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                                        key?.append(
                                            when (esc) {
                                                'b' -> '\b'
                                                'f' -> '\u000C'
                                                'n' -> '\n'
                                                'r' -> '\r'
                                                't' -> '\t'
                                                else -> esc
                                            },
                                        )
                                        i++
                                    }
                                    'u' -> {
                                        if (i + 4 >= n) return JournalCodecError.MALFORMED_JSON
                                        var code = 0
                                        for (k in 1..4) {
                                            val digit = hexDigit(json[i + k])
                                            if (digit < 0) {
                                                return JournalCodecError.MALFORMED_JSON
                                            }
                                            code = (code shl 4) or digit
                                        }
                                        key?.append(code.toChar())
                                        i += 5
                                    }
                                    else -> return JournalCodecError.MALFORMED_JSON
                                }
                            }
                            ch.code < 0x20 -> return JournalCodecError.MALFORMED_JSON
                            else -> {
                                key?.append(ch)
                                i++
                            }
                        }
                        if (closed) break
                    }
                    if (!closed) return JournalCodecError.MALFORMED_JSON
                    if (isKey) {
                        if (!frame!!.keys.add(key.toString())) {
                            return JournalCodecError.DUPLICATE_KEY
                        }
                        frame.expectKey = false
                    }
                }
                c == '{' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.size >= TransferJournal.MAX_JSON_DEPTH) {
                        return JournalCodecError.DEPTH_EXCEEDED
                    }
                    stack.add(JsonObjectFrame())
                    i++
                }
                c == '}' -> {
                    if (stack.isEmpty() || stack.last() !is JsonObjectFrame) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == '[' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.size >= TransferJournal.MAX_JSON_DEPTH) {
                        return JournalCodecError.DEPTH_EXCEEDED
                    }
                    stack.add(JSON_ARRAY_FRAME)
                    i++
                }
                c == ']' -> {
                    if (stack.isEmpty() || stack.last() !== JSON_ARRAY_FRAME) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == ',' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = true
                    i++
                }
                c == ':' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = false
                    i++
                }
                else -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    if (frame != null && frame.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    var j = i + 1
                    while (j < n) {
                        val cj = json[j]
                        if (cj == ' ' || cj == '\t' || cj == '\n' || cj == '\r' ||
                            cj == '{' || cj == '}' || cj == '[' || cj == ']' ||
                            cj == ',' || cj == ':' || cj == '"'
                        ) {
                            break
                        }
                        j++
                    }
                    i = j
                }
            }
        }
        if (stack.isNotEmpty()) return JournalCodecError.MALFORMED_JSON
        return null
    }
}
