package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.ServerProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Locale

/**
 * SYNC-01 / ARCH-04 pure local hash cache/index.
 *
 * Entries are device-local derived state keyed by `(ruleId, relativePath)`
 * and bound by a SHA-256 [scope] digest covering rule identity, profile
 * account (canonical base URL + username), local tree/MediaStore source,
 * remote path and encryption/filter settings. A cached hash is reused only
 * when the scope, path, algorithm, size and mtime match exactly; unknown or
 * odd metadata (size < 0, mtime <= 0) never matches and is never cached.
 *
 * Trust model / safety: this is a metadata heuristic in the same class as the
 * existing size+mtime sync baselines; a file replaced with identical size and
 * mtime can reuse a stale hash. The cache is opt-in
 * (`AppSettings.localHashCacheEnabled`, default false) and is used only for
 * non-destructive local comparisons/baseline hashing (verifyContents/planner
 * pre-hash, BASELINE/migration snapshots, MediaStore dedupe, conflict local
 * hash, upload/download cache seeding). Post-download verification, restore
 * verification and destructive pre-mutation guards (replace/delete/expiry)
 * always hash the actual file freshly.
 *
 * Memory/storage is bounded: duplicate keys and invalid entries are dropped
 * on normalization, at most [MAX_ENTRIES_PER_RULE] newest entries per rule and
 * [MAX_ENTRIES] newest entries overall are kept (oldest `updatedAtEpochMs`,
 * ties broken deterministically by rule id/path), and the encoded JSON is
 * capped at [MAX_SERIALIZED_BYTES] UTF-8 bytes (the legacy constant name
 * [MAX_SERIALIZED_CHARS] is kept as an alias). No plaintext secrets are
 * stored.
 */
object LocalHashCache {
    const val ALGORITHM = "sha256-v1"
    const val MAX_ENTRIES = 50_000
    const val MAX_ENTRIES_PER_RULE = 20_000
    const val MAX_RULE_ID_CHARS = 128
    const val MAX_PATH_CHARS = 4_096
    const val MAX_SCOPE_CHARS = 64
    const val MAX_HASH_CHARS = 64
    /** Upper bound for the persisted JSON string in UTF-8 bytes (~codec decode rejects larger). */
    const val MAX_SERIALIZED_BYTES = 8 * 1024 * 1024
    /** Compatibility alias for [MAX_SERIALIZED_BYTES]; the cap is enforced in UTF-8 bytes. */
    const val MAX_SERIALIZED_CHARS = MAX_SERIALIZED_BYTES
    /**
     * Progressive checkpoint policy: initial flush threshold in staged
     * entries. Successful entry-count checkpoints double this threshold up to
     * [CHECKPOINT_MAX_ENTRY_INTERVAL] so large baselines do not rewrite the
     * full cache after every small batch (avoiding quadratic work).
     */
    const val CHECKPOINT_ENTRY_INTERVAL = 200
    /** Upper bound for the adaptive entry-count checkpoint threshold. */
    const val CHECKPOINT_MAX_ENTRY_INTERVAL = 4_000
    /** ...or after this much monotonic time once at least one entry is pending (slow hashing). */
    const val CHECKPOINT_TIME_INTERVAL_MS = 2_000L

    private fun isHex(value: String, length: Int): Boolean {
        if (value.length != length) return false
        for (c in value) {
            if (c !in '0'..'9' && c !in 'a'..'f') return false
        }
        return true
    }

    private fun hasControl(value: String): Boolean =
        value.any { it.code < 0x20 || it.code == 0x7F }

    fun isValidRuleId(ruleId: String): Boolean =
        ruleId.isNotBlank() && ruleId.length <= MAX_RULE_ID_CHARS && !hasControl(ruleId)

    fun isValidRelativePath(path: String): Boolean =
        path.isNotBlank() &&
            path.length <= MAX_PATH_CHARS &&
            SafetyPaths.isSafeRelativePath(path)

    fun isValidScope(scope: String): Boolean = isHex(scope, MAX_SCOPE_CHARS)

    fun isValidHash(hash: String): Boolean = isHex(hash, MAX_HASH_CHARS)

    /** Strict persisted-entry validation used by the codec and merge functions. */
    fun isValidEntry(entry: LocalHashCacheEntry): Boolean =
        isValidRuleId(entry.ruleId) &&
            isValidRelativePath(entry.relativePath) &&
            isValidScope(entry.scope) &&
            isValidHash(entry.hash) &&
            entry.fileSize >= 0L &&
            entry.lastModifiedMs > 0L &&
            entry.updatedAtEpochMs >= 0L &&
            entry.algorithm == ALGORITHM

    /**
     * Deterministic cache scope digest for [rule] on [profile]. Includes the
     * rule id (cache ownership key), profile id + canonical account identity,
     * local tree/MediaStore source, remote path, mode and all identity/filter/
     * encryption fields so a rule edit, tree change or profile account change
     * never reuses another scope's entries. The plaintext passphrase/ciphertext
     * is only hashed into the digest, never stored in cache entries.
     */
    fun scopeFor(rule: FolderRule, profile: ServerProfile?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.US_ASCII))
            digest.update(bytes)
            digest.update('\n'.code.toByte())
        }
        fun updateBool(value: Boolean) = update(if (value) "1" else "0")
        fun updateList(values: List<String>) {
            update(values.size.toString())
            for (value in values) update(value)
        }
        update("wds-local-hash-cache-scope-v2")
        update(rule.id)
        update(rule.profileId)
        val canonicalBase = profile?.let { p ->
            WebDavUrl.validateAndNormalize(p.baseUrl).normalized
                ?: p.baseUrl.trim().trimEnd('/')
        }.orEmpty()
        update(canonicalBase.lowercase(Locale.ROOT))
        update(profile?.username?.trim().orEmpty())
        update(rule.localTreeUri.trim())
        update(rule.mediaStoreSource?.name.orEmpty())
        update(WebDavPaths.normalizeRemotePath(rule.remotePath))
        update(rule.mode.name)
        updateBool(rule.recursive)
        updateBool(rule.includeHidden)
        updateList(
            rule.includeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }
                .toSet().sorted(),
        )
        updateList(
            rule.excludeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }
                .toSet().sorted(),
        )
        updateList(
            rule.includePatterns.map { FileFilter.normalizePattern(it) ?: it }
                .toSet().sorted(),
        )
        updateList(
            rule.excludePatterns.map { FileFilter.normalizePattern(it) ?: it }
                .toSet().sorted(),
        )
        update(rule.includeRegex.orEmpty())
        update(rule.excludeRegex.orEmpty())
        update(rule.minFileSizeBytes?.toString().orEmpty())
        update(rule.maxFileSizeBytes?.toString().orEmpty())
        update(rule.modifiedAfterEpochMs?.toString().orEmpty())
        update(rule.modifiedBeforeEpochMs?.toString().orEmpty())
        updateBool(rule.encryptionEnabled)
        updateBool(rule.encryptFilenames)
        updateBool(rule.padEncryptedSizes)
        updateBool(rule.encryptFolderNames)
        update(rule.encryptedPassphrase)
        return ContentHash.hex(digest.digest())
    }

    fun key(ruleId: String, relativePath: String): String = "$ruleId\u0000$relativePath"

    /**
     * A cached hash is reusable only when every binding field matches exactly
     * and metadata is fully known: size >= 0, mtime > 0, same size/mtime,
     * same lowercase SHA-256 hash, algorithm and scope. Anything unknown or
     * changed fails closed to a fresh read.
     */
    fun isReusable(
        entry: LocalHashCacheEntry?,
        ruleId: String,
        relativePath: String,
        scope: String,
        fileSize: Long,
        lastModifiedMs: Long,
    ): Boolean {
        if (entry == null) return false
        if (fileSize < 0L || lastModifiedMs <= 0L) return false
        if (!isValidEntry(entry)) return false
        return entry.ruleId == ruleId &&
            entry.relativePath == relativePath &&
            entry.scope == scope &&
            entry.fileSize == fileSize &&
            entry.lastModifiedMs == lastModifiedMs
    }

    /** Reusable cached hash for a file, or null (cache miss/fail-safe). */
    fun lookup(
        entries: List<LocalHashCacheEntry>,
        ruleId: String,
        relativePath: String,
        scope: String,
        fileSize: Long,
        lastModifiedMs: Long,
    ): String? {
        val entry = entries.firstOrNull {
            it.ruleId == ruleId && it.relativePath == relativePath
        } ?: return null
        return if (isReusable(entry, ruleId, relativePath, scope, fileSize, lastModifiedMs)) {
            entry.hash
        } else {
            null
        }
    }

    /**
     * Builds a valid cache entry for a freshly read/known hash. Returns null
     * when metadata or hash cannot be represented safely (unknown size/mtime,
     * oversized/invalid path, bad hash/scope). Negative/overflowing clock
     * values clamp updatedAt to 0 (deterministic eviction still works).
     */
    fun entryFor(
        ruleId: String,
        scope: String,
        relativePath: String,
        fileSize: Long,
        lastModifiedMs: Long,
        hash: String,
        updatedAtEpochMs: Long,
    ): LocalHashCacheEntry? {
        if (!isValidRuleId(ruleId) || !isValidRelativePath(relativePath)) return null
        if (!isValidScope(scope) || !isValidHash(hash)) return null
        if (fileSize < 0L || lastModifiedMs <= 0L) return null
        val entry = LocalHashCacheEntry(
            ruleId = ruleId,
            relativePath = relativePath,
            scope = scope,
            fileSize = fileSize,
            lastModifiedMs = lastModifiedMs,
            hash = hash,
            algorithm = ALGORITHM,
            updatedAtEpochMs = updatedAtEpochMs.coerceAtLeast(0L),
        )
        return entry.takeIf(::isValidEntry)
    }

    /**
     * Normalizes entries deterministically: invalid entries dropped, duplicate
     * `(ruleId, path)` keys resolved by newest `updatedAtEpochMs` (ties keep
     * the later element), per-rule cap and total cap evict oldest updated
     * entries first (ties by rule id then path). Output is sorted oldest first
     * so bounded prefix-dropping preserves the newest entries.
     */
    fun normalize(entries: List<LocalHashCacheEntry>): List<LocalHashCacheEntry> {
        if (entries.isEmpty()) return emptyList()
        val dedup = LinkedHashMap<String, LocalHashCacheEntry>()
        for (entry in entries) {
            if (!isValidEntry(entry)) continue
            val key = key(entry.ruleId, entry.relativePath)
            val previous = dedup[key]
            if (previous == null || entry.updatedAtEpochMs >= previous.updatedAtEpochMs) {
                dedup[key] = entry
            }
        }
        return capAndSort(dedup.values)
    }

    /** Deterministic sort and per-rule/total caps for already unique valid entries. */
    private fun capAndSort(unique: Collection<LocalHashCacheEntry>): List<LocalHashCacheEntry> {
        if (unique.isEmpty()) return emptyList()
        val sorted = unique.sortedWith(
            compareBy<LocalHashCacheEntry> { it.updatedAtEpochMs }
                .thenBy { it.ruleId }
                .thenBy { it.relativePath },
        )
        val perRuleKept = HashMap<String, Int>()
        val afterPerRule = ArrayList<LocalHashCacheEntry>(sorted.size)
        for (entry in sorted.asReversed()) {
            val count = (perRuleKept[entry.ruleId] ?: 0) + 1
            if (count <= MAX_ENTRIES_PER_RULE) {
                perRuleKept[entry.ruleId] = count
                afterPerRule += entry
            }
        }
        afterPerRule.reverse()
        if (afterPerRule.size <= MAX_ENTRIES) return afterPerRule
        return afterPerRule.takeLast(MAX_ENTRIES)
    }

    /** Applies one atomic cache update: removals then upserts, then normalized caps. */
    fun applyUpdate(
        existing: List<LocalHashCacheEntry>,
        ruleId: String,
        upserts: List<LocalHashCacheEntry>,
        removals: Set<String>,
        scope: String? = null,
    ): List<LocalHashCacheEntry> {
        if (!isValidRuleId(ruleId)) return normalize(existing)
        if (upserts.isEmpty() && removals.isEmpty()) return normalize(existing)
        val byKey = LinkedHashMap<String, LocalHashCacheEntry>()
        for (entry in existing) {
            if (!isValidEntry(entry)) continue
            // Scope-aware updates fail safe: entries for this rule bound to an
            // obsolete/mismatched scope can never be reused and are purged on
            // write/upgrade instead of consuming cap/memory.
            if (scope != null && entry.ruleId == ruleId && entry.scope != scope) continue
            val key = key(entry.ruleId, entry.relativePath)
            val previous = byKey[key]
            if (previous == null || entry.updatedAtEpochMs >= previous.updatedAtEpochMs) {
                byKey[key] = entry
            }
        }
        for (path in removals) {
            byKey.remove(key(ruleId, path))
        }
        for (entry in upserts) {
            if (!isValidEntry(entry) || entry.ruleId != ruleId) continue
            if (scope != null && entry.scope != scope) continue
            byKey[key(entry.ruleId, entry.relativePath)] = entry
        }
        return capAndSort(byKey.values)
    }

    /** Removes all entries for [ruleId] at the given paths. */
    fun remove(
        existing: List<LocalHashCacheEntry>,
        ruleId: String,
        paths: Set<String>,
    ): List<LocalHashCacheEntry> {
        if (paths.isEmpty()) return normalize(existing)
        return normalize(
            existing.filterNot { it.ruleId == ruleId && it.relativePath in paths },
        )
    }

    /** Removes every entry belonging to any id in [ruleIds]. */
    fun removeRules(
        existing: List<LocalHashCacheEntry>,
        ruleIds: Set<String>,
    ): List<LocalHashCacheEntry> {
        if (ruleIds.isEmpty()) return normalize(existing)
        return normalize(existing.filterNot { it.ruleId in ruleIds })
    }

    /** Deterministic progressive checkpoint decision (entry count or elapsed time). */
    fun shouldCheckpoint(
        pendingCount: Int,
        lastCheckpointMs: Long,
        nowMs: Long,
        entryInterval: Int = CHECKPOINT_ENTRY_INTERVAL,
        timeIntervalMs: Long = CHECKPOINT_TIME_INTERVAL_MS,
    ): Boolean {
        if (pendingCount <= 0) return false
        if (entryInterval > 0 && pendingCount >= entryInterval) return true
        // Backwards or unchanged clock (including now == last near
        // Long.MAX_VALUE) is never a due time checkpoint.
        if (timeIntervalMs <= 0L || nowMs <= lastCheckpointMs) return false
        // Overflow-safe near Long.MAX_VALUE: conservatively treat a last
        // checkpoint within the interval of the maximum as due once time moved
        // forward (legacy bounded-policy behavior).
        if (lastCheckpointMs > Long.MAX_VALUE - timeIntervalMs) return true
        // Saturating subtraction: Long.MIN_VALUE last/positive now must not
        // wrap negative and suppress a due time checkpoint.
        val elapsed = if (lastCheckpointMs < 0L &&
            nowMs > Long.MAX_VALUE + lastCheckpointMs
        ) {
            Long.MAX_VALUE
        } else {
            nowMs - lastCheckpointMs
        }
        return elapsed >= timeIntervalMs
    }

    /**
     * Next adaptive entry-count checkpoint threshold: starts at
     * [CHECKPOINT_ENTRY_INTERVAL], doubles after each successful entry-count
     * checkpoint and saturates at [CHECKPOINT_MAX_ENTRY_INTERVAL]. Bounds both
     * per-checkpoint loss on interruption and total rewrites on large caches.
     */
    fun nextCheckpointEntryInterval(
        current: Int,
        maxInterval: Int = CHECKPOINT_MAX_ENTRY_INTERVAL,
    ): Int {
        if (current <= 0) return CHECKPOINT_ENTRY_INTERVAL
        val cap = maxInterval.coerceAtLeast(CHECKPOINT_ENTRY_INTERVAL)
        if (current >= cap) return cap
        return if (current > cap / 2) cap else (current * 2).coerceAtMost(cap)
    }

    /** Lowercase 64-char SHA-256 of a UTF-8 string (test/helper). */
    internal fun sha256Hex(value: String): String =
        ContentHash.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    /** Stable synthetic scope for tests/fixtures (64 lowercase hex). */
    internal fun testScope(seed: String): String = sha256Hex("wds-test-scope-v1\n$seed")
}

/**
 * ARCH-03 Slice B1 thread-safe per-rule local hash cache session.
 *
 * Internal state (`entries`, pending upserts/removals, checkpoint timers,
 * rejection flag) is guarded by a short-lived monitor lock; hashing and the
 * suspend store persistence callback always run OUTSIDE that monitor (store
 * flushes are additionally serialized by a coroutine [Mutex]) so concurrent
 * `cachedOrHash`/`recordKnown`/`invalidate`/`retainLocalPaths`/checkpoint/flush
 * calls cannot corrupt maps or lose staged entries:
 * - After a successful store write only the exact snapshot values still
 *   pending are cleared; entries/removals staged concurrently while the write
 *   was in flight remain pending for the next checkpoint/flush.
 * - Store rejection (`false`) clears pending state and permanently stops
 *   further cache writes (rule deleted/disabled, scope changed or cache
 *   disabled mid-run), never resurrecting stale entries.
 * - Store exceptions/errors swallow as failed checkpoint and retain pending
 *   entries for retry/flush; cancellation propagates after leaving pending
 *   state intact.
 * - Disabled or rejected sessions bypass the cache: `cachedOrHash` computes
 *   directly and all writes/invalidations are no-ops, preserving the opt-in
 *   cache-off path/behavior.
 */
internal class HashCacheSession(
    private val ruleId: String,
    val scope: String,
    val enabled: Boolean,
    initialEntries: List<LocalHashCacheEntry>,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicNowMs: () -> Long = { nowMs() },
    private val persist: suspend (
        upserts: List<LocalHashCacheEntry>,
        removals: Set<String>,
    ) -> Boolean,
) {
    private data class CheckpointPlan(
        val upserts: List<LocalHashCacheEntry>,
        val removals: Set<String>,
        val byEntries: Boolean,
    )

    /**
     * Tracks an in-flight [cachedOrHash] computation so a concurrent
     * invalidate/retain/newer write can cancel stale staging (compute-vs-
     * invalidate/retain TOCTOU). Guarded by [stateLock].
     */
    private class ComputeToken(val path: String) {
        var canceled: Boolean = false
    }

    private val stateLock = Any()
    private val checkpointMutex = Mutex()
    private val entries = HashMap<String, LocalHashCacheEntry>()
    private val pendingUpserts = LinkedHashMap<String, LocalHashCacheEntry>()
    private val pendingRemovals = LinkedHashSet<String>()
    private val inFlightComputes = HashMap<String, MutableList<ComputeToken>>()
    private var lastCheckpointMs = monotonicNowMs()
    private var lastCheckpointFailed = false
    private var entryCheckpointInterval = LocalHashCache.CHECKPOINT_ENTRY_INTERVAL

    @Volatile
    private var rejected = false

    init {
        if (enabled) {
            for (entry in initialEntries) {
                if (entry.ruleId == ruleId && entry.scope == scope &&
                    LocalHashCache.isValidEntry(entry)
                ) {
                    entries[entry.relativePath] = entry
                }
            }
        }
    }

    private fun activeLocked(): Boolean = enabled && !rejected

    /** Lock-free volatile fast path so disabled sessions avoid all locking/allocation. */
    fun isActive(): Boolean = enabled && !rejected

    private fun registerComputeLocked(path: String): ComputeToken {
        val token = ComputeToken(path)
        inFlightComputes.getOrPut(path) { ArrayList(1) }.add(token)
        return token
    }

    private fun removeComputeLocked(token: ComputeToken) {
        val list = inFlightComputes[token.path] ?: return
        list.remove(token)
        if (list.isEmpty()) inFlightComputes.remove(token.path)
    }

    private fun cancelComputesLocked(path: String) {
        inFlightComputes[path]?.forEach { it.canceled = true }
    }

    private fun cancelComputesExceptLocked(localPaths: Set<String>) {
        for ((path, list) in inFlightComputes) {
            if (path !in localPaths) list.forEach { it.canceled = true }
        }
    }

    private fun cachedHashLocked(path: String, size: Long, mtime: Long): String? {
        val entry = entries[path] ?: return null
        return if (LocalHashCache.isReusable(entry, ruleId, path, scope, size, mtime)) {
            entry.hash
        } else {
            null
        }
    }

    /**
     * Returns a reusable cached hash, otherwise computes it with [computeHash]
     * (outside all locks) and stages it. Disabled/rejected sessions always call
     * [computeHash] directly with no staging, locking or extra allocation.
     *
     * A compute token is registered before hashing and checked when staging:
     * a concurrent [invalidate], [retainLocalPaths] (path pruned) or newer
     * staged write cancels the token, so a stale in-flight computation never
     * resurrects invalidated entries or overwrites a newer hash (the freshly
     * computed value is still returned to the caller).
     */
    suspend fun cachedOrHash(
        relativePath: String,
        fileSize: Long,
        lastModifiedMs: Long,
        computeHash: suspend () -> String?,
    ): String? {
        if (!isActive()) return computeHash()
        var hit: String? = null
        val token: ComputeToken? = synchronized(stateLock) {
            if (!activeLocked()) return@synchronized null
            val cached = cachedHashLocked(relativePath, fileSize, lastModifiedMs)
            if (cached != null) {
                hit = cached
                null
            } else {
                registerComputeLocked(relativePath)
            }
        }
        if (hit != null) return hit
        if (token == null) return computeHash()
        val hash = try {
            computeHash()
        } catch (e: Throwable) {
            synchronized(stateLock) { removeComputeLocked(token) }
            throw e
        }
        if (hash == null) {
            synchronized(stateLock) { removeComputeLocked(token) }
            return null
        }
        val entry = LocalHashCache.entryFor(
            ruleId = ruleId,
            scope = scope,
            relativePath = relativePath,
            fileSize = fileSize,
            lastModifiedMs = lastModifiedMs,
            hash = hash,
            updatedAtEpochMs = nowMs(),
        )
        val staged = synchronized(stateLock) {
            removeComputeLocked(token)
            if (token.canceled || !activeLocked() || entry == null) {
                false
            } else {
                entries[relativePath] = entry
                pendingUpserts[relativePath] = entry
                pendingRemovals.remove(relativePath)
                // A newer staged value wins over any other in-flight computes.
                cancelComputesLocked(relativePath)
                true
            }
        }
        if (staged) maybeCheckpoint()
        return hash
    }

    /** Seeds a hash already computed while streaming an upload/download. */
    suspend fun recordKnown(path: String, size: Long, mtime: Long, hash: String?) {
        if (!isActive() || hash == null) return
        if (stageUpsert(path, size, mtime, hash)) maybeCheckpoint()
    }

    private fun stageUpsert(path: String, size: Long, mtime: Long, hash: String): Boolean {
        val entry = LocalHashCache.entryFor(
            ruleId = ruleId,
            scope = scope,
            relativePath = path,
            fileSize = size,
            lastModifiedMs = mtime,
            hash = hash,
            updatedAtEpochMs = nowMs(),
        ) ?: return false
        synchronized(stateLock) {
            if (!activeLocked()) return false
            entries[path] = entry
            pendingUpserts[path] = entry
            pendingRemovals.remove(path)
            cancelComputesLocked(path)
            return true
        }
    }

    fun invalidate(path: String) {
        synchronized(stateLock) {
            if (!activeLocked()) return
            entries.remove(path)
            pendingUpserts.remove(path)
            pendingRemovals.add(path)
            cancelComputesLocked(path)
        }
    }

    /**
     * Prunes cached paths no longer present in the rule's current local
     * listing (deleted/renamed files) so a later new file reusing the old
     * path/size/mtime can never observe a stale hash. Staged as removals and
     * persisted with the normal checkpoint/flush.
     */
    fun retainLocalPaths(localPaths: Set<String>) {
        synchronized(stateLock) {
            if (!activeLocked()) return
            for (path in entries.keys.toList()) {
                if (path !in localPaths) {
                    entries.remove(path)
                    pendingUpserts.remove(path)
                    pendingRemovals.add(path)
                }
            }
            // Also cancel in-flight computes for paths not present in the
            // current listing (they may not have reached entries yet).
            cancelComputesExceptLocked(localPaths)
        }
    }

    private fun pendingCountLocked(): Int = pendingUpserts.size + pendingRemovals.size

    private suspend fun maybeCheckpoint() {
        checkpointMutex.withLock {
            val plan = synchronized(stateLock) {
                if (!activeLocked()) return@withLock
                val pending = pendingCountLocked()
                if (pending == 0) return@withLock
                val now = monotonicNowMs()
                val byEntries = !lastCheckpointFailed &&
                    entryCheckpointInterval > 0 &&
                    pending >= entryCheckpointInterval
                val due = if (lastCheckpointFailed) {
                    LocalHashCache.shouldCheckpoint(
                        pendingCount = pending,
                        lastCheckpointMs = lastCheckpointMs,
                        nowMs = now,
                        entryInterval = 0,
                    )
                } else {
                    LocalHashCache.shouldCheckpoint(
                        pendingCount = pending,
                        lastCheckpointMs = lastCheckpointMs,
                        nowMs = now,
                        entryInterval = entryCheckpointInterval,
                    )
                }
                if (!due) return@withLock
                CheckpointPlan(
                    upserts = pendingUpserts.values.toList(),
                    removals = pendingRemovals.toSet(),
                    byEntries = byEntries,
                )
            }
            commitPlan(plan)
        }
    }

    suspend fun checkpoint(): Boolean {
        if (!isActive()) return false
        return checkpointMutex.withLock {
            val plan = synchronized(stateLock) {
                if (!activeLocked()) return@withLock false
                if (pendingUpserts.isEmpty() && pendingRemovals.isEmpty()) return@withLock true
                CheckpointPlan(
                    upserts = pendingUpserts.values.toList(),
                    removals = pendingRemovals.toSet(),
                    byEntries = false,
                )
            }
            commitPlan(plan)
        }
    }

    suspend fun flush() {
        if (!isActive()) return
        checkpointMutex.withLock {
            val plan = synchronized(stateLock) {
                if (!activeLocked()) return@withLock
                if (pendingUpserts.isEmpty() && pendingRemovals.isEmpty()) return@withLock
                CheckpointPlan(
                    upserts = pendingUpserts.values.toList(),
                    removals = pendingRemovals.toSet(),
                    byEntries = false,
                )
            }
            commitPlan(plan)
        }
    }

    /**
     * Called with [checkpointMutex] held; persist runs outside [stateLock] but
     * intentionally still under [checkpointMutex] so store writes/checkpoint
     * snapshots remain serialized per session without blocking concurrent
     * state staging/invalidation on [stateLock].
     */
    private suspend fun commitPlan(plan: CheckpointPlan): Boolean {
        val result: Boolean? = try {
            persist(plan.upserts, plan.removals)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return synchronized(stateLock) {
            when (result) {
                true -> {
                    for (entry in plan.upserts) {
                        val path = entry.relativePath
                        val current = pendingUpserts[path]
                        if (current === entry || current == entry) {
                            pendingUpserts.remove(path)
                        }
                    }
                    for (path in plan.removals) {
                        if (path in pendingRemovals) pendingRemovals.remove(path)
                    }
                    lastCheckpointMs = monotonicNowMs()
                    lastCheckpointFailed = false
                    if (plan.byEntries) {
                        entryCheckpointInterval =
                            LocalHashCache.nextCheckpointEntryInterval(entryCheckpointInterval)
                    }
                    true
                }
                false -> {
                    // Rule deleted/disabled or scope changed mid-run: never
                    // resurrect stale cache entries.
                    pendingUpserts.clear()
                    pendingRemovals.clear()
                    rejected = true
                    false
                }
                null -> {
                    lastCheckpointMs = monotonicNowMs()
                    lastCheckpointFailed = true
                    false
                }
            }
        }
    }
}
