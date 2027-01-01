package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.ServerProfile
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
 * ties broken deterministically by rule id/path), and [MAX_SERIALIZED_CHARS]
 * caps the encoded JSON. No plaintext secrets are stored.
 */
object LocalHashCache {
    const val ALGORITHM = "sha256-v1"
    const val MAX_ENTRIES = 50_000
    const val MAX_ENTRIES_PER_RULE = 20_000
    const val MAX_RULE_ID_CHARS = 128
    const val MAX_PATH_CHARS = 4_096
    const val MAX_SCOPE_CHARS = 64
    const val MAX_HASH_CHARS = 64
    /** Upper bound for the persisted JSON string (~codec decode rejects larger). */
    const val MAX_SERIALIZED_CHARS = 8 * 1024 * 1024
    /** Progressive checkpoint policy: flush after this many staged entries... */
    const val CHECKPOINT_ENTRY_INTERVAL = 200
    /** ...or after this much monotonic time once at least one entry is pending. */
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
            !hasControl(path) &&
            !path.startsWith("/") &&
            !path.endsWith("/") &&
            !path.contains("//")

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
        update("wds-local-hash-cache-scope-v1")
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
        update(
            rule.includeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }
                .toSet().sorted().joinToString(","),
        )
        update(
            rule.excludeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }
                .toSet().sorted().joinToString(","),
        )
        update(
            rule.includePatterns.map { FileFilter.normalizePattern(it) ?: it }
                .toSet().sorted().joinToString("\u0000"),
        )
        update(
            rule.excludePatterns.map { FileFilter.normalizePattern(it) ?: it }
                .toSet().sorted().joinToString("\u0000"),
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
        if (dedup.isEmpty()) return emptyList()
        val sorted = dedup.values.sortedWith(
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
    ): List<LocalHashCacheEntry> {
        if (!isValidRuleId(ruleId)) return normalize(existing)
        if (upserts.isEmpty() && removals.isEmpty()) return normalize(existing)
        val byKey = LinkedHashMap<String, LocalHashCacheEntry>()
        for (entry in normalize(existing)) {
            byKey[key(entry.ruleId, entry.relativePath)] = entry
        }
        for (path in removals) {
            byKey.remove(key(ruleId, path))
        }
        for (entry in upserts) {
            if (!isValidEntry(entry) || entry.ruleId != ruleId) continue
            byKey[key(entry.ruleId, entry.relativePath)] = entry
        }
        return normalize(byKey.values.toList())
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
        if (timeIntervalMs <= 0L || nowMs < lastCheckpointMs) return false
        return if (lastCheckpointMs > Long.MAX_VALUE - timeIntervalMs) {
            true
        } else {
            nowMs - lastCheckpointMs >= timeIntervalMs
        }
    }

    /** Lowercase 64-char SHA-256 of a UTF-8 string (test/helper). */
    internal fun sha256Hex(value: String): String =
        ContentHash.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    /** Stable synthetic scope for tests/fixtures (64 lowercase hex). */
    internal fun testScope(seed: String): String = sha256Hex("wds-test-scope-v1\n$seed")
}
