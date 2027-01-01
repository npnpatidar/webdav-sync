package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.WebDavUrl
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.toConfigState
import com.webdavsync.ui.ConfigArchiveUi
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.HashCacheUi
import com.webdavsync.ui.SyncPresentation
import com.webdavsync.ui.TransferUi
import com.webdavsync.worker.NotificationContentBuilder
import com.webdavsync.sync.ActiveTransferSnapshot
import com.webdavsync.sync.TransferSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Locale

/** SYNC-01 / ARCH-04 pure local hash cache, codec, archive/UI/settings tests. */
class LocalHashCacheTest {

    private val scopeA = LocalHashCache.testScope("a")
    private val scopeB = LocalHashCache.testScope("b")
    private val passphrase = "correct horse battery staple"

    private fun sha(value: String): String =
        ContentHash.sha256(ByteArrayInputStream(value.toByteArray()))

    private fun entry(
        ruleId: String = "r1",
        path: String = "a.txt",
        scope: String = scopeA,
        size: Long = 3L,
        mtime: Long = 500L,
        hash: String = sha("abc"),
        updatedAt: Long = 1L,
        algorithm: String = LocalHashCache.ALGORITHM,
    ) = LocalHashCacheEntry(
        ruleId = ruleId,
        relativePath = path,
        scope = scope,
        fileSize = size,
        lastModifiedMs = mtime,
        hash = hash,
        algorithm = algorithm,
        updatedAtEpochMs = updatedAt,
    )

    private fun rule(
        id: String = "r1",
        profileId: String = "p1",
        tree: String = "content://tree/primary%3ATest",
        remotePath: String = "sync",
    ) = FolderRule(
        id = id, profileId = profileId, name = "Rule", localTreeUri = tree,
        localLabel = "Test", remotePath = remotePath,
    )

    private fun profile(
        id: String = "p1",
        baseUrl: String = "https://dav.example.com/dav",
        username: String = "me",
    ) = ServerProfile(id, "Home", baseUrl, username, "pw")

    /** Exact legacy v1 scope digest (joined list delimiters) for regression tests. */
    private fun legacyV1ScopeFor(rule: FolderRule, profile: ServerProfile?): String {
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

    // ---- Pure scope / lookup / bounds ---------------------------------------

    @Test
    fun scopeIsDeterministicAndBindsRuleIdentityAccountTreeAndSettings() {
        val baseRule = rule()
        val baseProfile = profile()
        val scope = LocalHashCache.scopeFor(baseRule, baseProfile)
        assertTrue(LocalHashCache.isValidScope(scope))
        assertEquals(scope, LocalHashCache.scopeFor(baseRule.copy(), baseProfile.copy()))
        // Non-identity presentation/scheduling fields keep the same scope.
        assertEquals(
            scope,
            LocalHashCache.scopeFor(
                baseRule.copy(name = "Renamed", priority = 5, scheduleHours = 24, verifyContents = true),
                baseProfile.copy(name = "Other server name"),
            ),
        )
        // Cross-rule/account/tree/remote/filter/encryption isolation.
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(id = "r2"), baseProfile))
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(profileId = "p2"), baseProfile.copy(id = "p2")))
        assertNotEquals(
            scope,
            LocalHashCache.scopeFor(baseRule, baseProfile.copy(baseUrl = "https://other.example.com/dav")),
        )
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule, baseProfile.copy(username = "other")))
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(localTreeUri = "content://tree/other"), baseProfile))
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(remotePath = "other"), baseProfile))
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(includeExtensions = listOf("jpg")), baseProfile))
        assertNotEquals(scope, LocalHashCache.scopeFor(baseRule.copy(encryptionEnabled = true), baseProfile))
        // URL normalization matches existing account comparison semantics.
        assertEquals(
            scope,
            LocalHashCache.scopeFor(baseRule, baseProfile.copy(baseUrl = "https://DAV.EXAMPLE.COM/dav/")),
        )
        val noProfileScope = LocalHashCache.scopeFor(baseRule, null)
        assertTrue(LocalHashCache.isValidScope(noProfileScope))
        assertNotEquals(scope, noProfileScope)
    }

    @Test
    fun entryValidationRejectsUnknownOddAndMalformedMetadata() {
        assertTrue(LocalHashCache.isValidEntry(entry()))
        assertTrue(LocalHashCache.isValidEntry(entry(size = 0L)))
        assertTrue(LocalHashCache.isValidEntry(entry(updatedAt = 0L)))
        listOf(
            entry(size = -1L),
            entry(mtime = 0L),
            entry(mtime = -5L),
            entry(updatedAt = -1L),
            entry(hash = "A".repeat(64)),
            entry(hash = "abc"),
            entry(scope = "short"),
            entry(scope = "g".repeat(64)),
            entry(algorithm = "sha256-v0"),
            entry(path = ""),
            entry(path = "/leading.txt"),
            entry(path = "trailing/"),
            entry(path = "a//b.txt"),
            entry(path = "bad\nname.txt"),
            entry(path = "x".repeat(LocalHashCache.MAX_PATH_CHARS + 1)),
            entry(ruleId = ""),
            entry(ruleId = "r".repeat(LocalHashCache.MAX_RULE_ID_CHARS + 1)),
        ).forEachIndexed { index, invalid ->
            assertFalse("entry $index must be rejected", LocalHashCache.isValidEntry(invalid))
            if (invalid.algorithm != LocalHashCache.ALGORITHM) {
                // entryFor always stamps the current algorithm; validate the
                // stale-algorithm rejection via invalid entry lookup instead.
                assertFalse(
                    LocalHashCache.isReusable(invalid, "r1", "a.txt", scopeA, 3L, 500L),
                )
                return@forEachIndexed
            }
            val built = LocalHashCache.entryFor(
                ruleId = invalid.ruleId,
                scope = invalid.scope,
                relativePath = invalid.relativePath,
                fileSize = invalid.fileSize,
                lastModifiedMs = invalid.lastModifiedMs,
                hash = invalid.hash,
                updatedAtEpochMs = invalid.updatedAtEpochMs,
            )
            if (invalid.updatedAtEpochMs < 0L) {
                // Clock weirdness clamps updatedAt to 0 instead of rejecting a
                // valid hash/metadata pair.
                assertNotNull("entryFor clamps invalid timestamp $index", built)
                assertEquals(0L, built!!.updatedAtEpochMs)
            } else {
                assertNull("entryFor must reject invalid metadata $index", built)
            }
        }
        val clamped = LocalHashCache.entryFor(
            "r1", scopeA, "a.txt", 3L, 500L, sha("abc"), -99L,
        )!!
        assertEquals(0L, clamped.updatedAtEpochMs)
        assertNull(LocalHashCache.entryFor("r1", scopeA, "a.txt", -1L, 500L, sha("abc"), 1L))
        assertNull(LocalHashCache.entryFor("r1", scopeA, "a.txt", 3L, 0L, sha("abc"), 1L))
    }

    @Test
    fun lookupReusesOnlyExactScopePathSizeMtimeAlgorithmAndHash() {
        val entry = entry()
        val list = listOf(entry)
        assertEquals(
            sha("abc"),
            LocalHashCache.lookup(list, "r1", "a.txt", scopeA, 3L, 500L),
        )
        assertNull(LocalHashCache.lookup(list, "r2", "a.txt", scopeA, 3L, 500L))
        assertNull(LocalHashCache.lookup(list, "r1", "b.txt", scopeA, 3L, 500L))
        assertNull(LocalHashCache.lookup(list, "r1", "a.txt", scopeB, 3L, 500L))
        assertNull(LocalHashCache.lookup(list, "r1", "a.txt", scopeA, 4L, 500L))
        assertNull(LocalHashCache.lookup(list, "r1", "a.txt", scopeA, 3L, 501L))
        // Unknown metadata (negative size / zero mtime / zero recorded mtime)
        // always fails closed to a fresh read.
        assertNull(LocalHashCache.lookup(list, "r1", "a.txt", scopeA, -1L, 500L))
        assertNull(LocalHashCache.lookup(list, "r1", "a.txt", scopeA, 3L, 0L))
        assertNull(
            LocalHashCache.lookup(
                listOf(entry(mtime = 0L)), "r1", "a.txt", scopeA, 3L, 0L,
            ),
        )
        assertNull(
            LocalHashCache.lookup(
                listOf(entry(algorithm = "legacy")), "r1", "a.txt", scopeA, 3L, 500L,
            ),
        )
        assertFalse(
            LocalHashCache.isReusable(entry, "r1", "a.txt", scopeA, 3L, 500L).not(),
        )
        assertNull(LocalHashCache.lookup(emptyList(), "r1", "a.txt", scopeA, 3L, 500L))
    }

    @Test
    fun normalizeDeduplicatesResolvesTiesAndEvictsPerRuleAndTotalDeterministically() {
        val dupOld = entry(path = "a.txt", updatedAt = 10L, hash = sha("old"))
        val dupNew = entry(path = "a.txt", updatedAt = 20L, hash = sha("new"))
        val dupTie = entry(path = "a.txt", updatedAt = 20L, hash = sha("tie"))
        val invalid = entry(path = "bad//path.txt")
        val normalized = LocalHashCache.normalize(listOf(dupOld, dupNew, dupTie, invalid))
        assertEquals(1, normalized.size)
        assertEquals(sha("tie"), normalized.single().hash)
        assertEquals(normalized, LocalHashCache.normalize(listOf(dupOld, dupNew, dupTie, invalid)))

        // Per-rule cap keeps the newest MAX_ENTRIES_PER_RULE deterministically.
        val many = (0 until LocalHashCache.MAX_ENTRIES_PER_RULE + 5).map { i ->
            entry(path = "f-$i.txt", updatedAt = i.toLong())
        }
        val perRule = LocalHashCache.normalize(many)
        assertEquals(LocalHashCache.MAX_ENTRIES_PER_RULE, perRule.size)
        assertTrue(perRule.none { it.relativePath == "f-0.txt" })
        assertTrue(perRule.any { it.relativePath == "f-${LocalHashCache.MAX_ENTRIES_PER_RULE + 4}.txt" })
        assertTrue(perRule.zipWithNext().all { (a, b) -> a.updatedAtEpochMs <= b.updatedAtEpochMs })

        // Total cap keeps the globally newest 50k after per-rule capping.
        val threeRules = (0 until 3).flatMap { r ->
            (0 until LocalHashCache.MAX_ENTRIES_PER_RULE).map { i ->
                entry(ruleId = "r$r", path = "f-$i.txt", scope = scopeA, updatedAt = i.toLong())
            }
        }
        val total = LocalHashCache.normalize(threeRules)
        assertEquals(LocalHashCache.MAX_ENTRIES, total.size)
        assertEquals(3, total.map { it.ruleId }.distinct().size)
        // 60k -> keep newest 50k drops the oldest 10k, so timestamps 0..3332
        // are fully evicted and one entry at 3333 is dropped.
        assertTrue(total.none { it.updatedAtEpochMs < 3333L })
        assertEquals(3333L, total.minOf { it.updatedAtEpochMs })
        assertTrue(total.zipWithNext().all { (a, b) ->
            compareValuesBy(a, b, { it.updatedAtEpochMs }, { it.ruleId }, { it.relativePath }) <= 0
        })
    }

    @Test
    fun applyUpdateAppliesRemovalsThenUpsertsAndIsolatesOtherRules() {
        val otherRule = entry(ruleId = "r2", path = "a.txt", updatedAt = 5L)
        val existing = listOf(
            entry(path = "a.txt", updatedAt = 1L, hash = sha("old")),
            entry(path = "b.txt", updatedAt = 2L),
            otherRule,
        )
        val updated = LocalHashCache.applyUpdate(
            existing = existing,
            ruleId = "r1",
            upserts = listOf(entry(path = "a.txt", updatedAt = 3L, hash = sha("fresh")), entry(path = "c.txt", updatedAt = 4L)),
            removals = setOf("a.txt", "b.txt"),
        )
        val byKey = updated.associateBy { it.ruleId to it.relativePath }
        assertEquals(setOf(("r1" to "a.txt"), ("r1" to "c.txt"), ("r2" to "a.txt")), byKey.keys)
        assertEquals(sha("fresh"), byKey["r1" to "a.txt"]!!.hash)
        assertEquals(otherRule, byKey["r2" to "a.txt"])
        // Upserts for a different rule id are ignored by applyUpdate's ruleId guard.
        val isolated = LocalHashCache.applyUpdate(
            existing = listOf(otherRule),
            ruleId = "r1",
            upserts = listOf(entry(ruleId = "r2", path = "evil.txt")),
            removals = emptySet(),
        )
        assertEquals(listOf(otherRule), isolated)
    }

    @Test
    fun removeAndRemoveRulesOnlyDropTargetedEntries() {
        val entries = listOf(
            entry(ruleId = "r1", path = "a.txt"),
            entry(ruleId = "r1", path = "b.txt"),
            entry(ruleId = "r2", path = "a.txt"),
        )
        assertEquals(
            listOf("r1" to "b.txt", "r2" to "a.txt"),
            LocalHashCache.remove(entries, "r1", setOf("a.txt")).map { it.ruleId to it.relativePath },
        )
        assertEquals(
            listOf("r2" to "a.txt"),
            LocalHashCache.removeRules(entries, setOf("r1")).map { it.ruleId to it.relativePath },
        )
        assertEquals(entries, LocalHashCache.removeRules(entries, emptySet()))
    }

    @Test
    fun checkpointPolicyIsBoundedClockSafeAndTimeBased() {
        assertFalse(LocalHashCache.shouldCheckpoint(0, 0L, 10_000L))
        assertTrue(LocalHashCache.shouldCheckpoint(LocalHashCache.CHECKPOINT_ENTRY_INTERVAL, 0L, 1L))
        assertFalse(LocalHashCache.shouldCheckpoint(1, 1_000L, 2_999L))
        assertTrue(LocalHashCache.shouldCheckpoint(1, 1_000L, 3_000L))
        // Backwards clock never triggers a time checkpoint; count still does.
        assertFalse(LocalHashCache.shouldCheckpoint(1, 5_000L, 1_000L))
        assertTrue(
            LocalHashCache.shouldCheckpoint(
                LocalHashCache.CHECKPOINT_ENTRY_INTERVAL, 5_000L, 1_000L,
            ),
        )
        // Overflow-safe near Long.MAX_VALUE and Long.MIN_VALUE.
        assertTrue(LocalHashCache.shouldCheckpoint(1, Long.MAX_VALUE - 10L, Long.MAX_VALUE))
        assertTrue(LocalHashCache.shouldCheckpoint(1, Long.MIN_VALUE, 0L))
        assertTrue(
            LocalHashCache.shouldCheckpoint(
                1, Long.MIN_VALUE, Long.MAX_VALUE, entryInterval = 0,
            ),
        )
        assertFalse(LocalHashCache.shouldCheckpoint(0, Long.MAX_VALUE, Long.MAX_VALUE))
        assertFalse(LocalHashCache.shouldCheckpoint(1, Long.MIN_VALUE, Long.MIN_VALUE, entryInterval = 0))
        // Adaptive entry threshold doubles and saturates safely.
        assertEquals(200, LocalHashCache.CHECKPOINT_ENTRY_INTERVAL)
        assertEquals(400, LocalHashCache.nextCheckpointEntryInterval(200))
        assertEquals(800, LocalHashCache.nextCheckpointEntryInterval(400))
        assertEquals(LocalHashCache.CHECKPOINT_MAX_ENTRY_INTERVAL,
            LocalHashCache.nextCheckpointEntryInterval(LocalHashCache.CHECKPOINT_MAX_ENTRY_INTERVAL / 2))
        assertEquals(LocalHashCache.CHECKPOINT_MAX_ENTRY_INTERVAL,
            LocalHashCache.nextCheckpointEntryInterval(Int.MAX_VALUE))
        assertEquals(200, LocalHashCache.nextCheckpointEntryInterval(0))
    }

    @Test
    fun legacyV1ScopeEntriesAreValidButNeverReusedAndPurgedOnScopedWrite() {
        val r = rule()
        val p = profile()
        val oldScope = legacyV1ScopeFor(r, p)
        val newScope = LocalHashCache.scopeFor(r, p)
        assertTrue(LocalHashCache.isValidScope(oldScope))
        assertNotEquals(oldScope, newScope)

        val old = entry(scope = oldScope)
        assertTrue("legacy v1 entries remain structurally valid", LocalHashCache.isValidEntry(old))
        val roundTrip = StateCodec.decodeLocalHashCache(StateCodec.encodeLocalHashCache(listOf(old)))
        assertTrue(roundTrip.ok)
        assertEquals(oldScope, roundTrip.value.single().scope)
        // Lookup/reuse fails closed on the current v2 scope.
        assertNull(LocalHashCache.lookup(listOf(old), "r1", "a.txt", newScope, 3L, 500L))
        assertFalse(LocalHashCache.isReusable(old, "r1", "a.txt", newScope, 3L, 500L))

        // Scoped updates purge obsolete-scope entries for that rule only.
        val otherRule = entry(ruleId = "r2", path = "b.txt", scope = scopeB)
        val fresh = entry(path = "a.txt", scope = newScope, hash = sha("new"), updatedAt = 5L)
        val updated = LocalHashCache.applyUpdate(
            listOf(old, otherRule), "r1", listOf(fresh), emptySet(), newScope,
        )
        assertEquals(
            listOf("r2" to "b.txt", "r1" to "a.txt"),
            updated.map { it.ruleId to it.relativePath },
        )
        assertEquals(sha("new"), updated.single { it.ruleId == "r1" }.hash)
        assertEquals(newScope, updated.single { it.ruleId == "r1" }.scope)
        assertTrue(updated.any { it == otherRule })
        // Mismatched-scope upserts passed with an explicit scope are ignored.
        val ignored = LocalHashCache.applyUpdate(
            emptyList(), "r1", listOf(old), emptySet(), newScope,
        )
        assertTrue(ignored.isEmpty())
    }

    @Test
    fun adaptiveCheckpointCadenceBoundsRewritesFor50kEntries() {
        var interval = LocalHashCache.CHECKPOINT_ENTRY_INTERVAL
        var pending = 0
        var lastCheckpoint = 0L
        var now = 0L
        var cacheSize = 0
        var checkpoints = 0
        var rewrittenEntries = 0L
        for (i in 1..50_000) {
            pending++
            if (LocalHashCache.shouldCheckpoint(pending, lastCheckpoint, now, entryInterval = interval)) {
                cacheSize += pending
                rewrittenEntries += cacheSize.toLong()
                pending = 0
                checkpoints++
                lastCheckpoint = now
                interval = LocalHashCache.nextCheckpointEntryInterval(interval)
            }
        }
        if (pending > 0) {
            cacheSize += pending
            rewrittenEntries += cacheSize.toLong()
        }
        assertEquals(50_000, cacheSize)
        // Old fixed 200-entry cadence did ~250 full rewrites / >3M entry
        // rewrites here; adaptive cadence stays logarithmic + bounded batches.
        assertTrue("checkpoints=$checkpoints", checkpoints <= 20)
        assertTrue("rewrittenEntries=$rewrittenEntries", rewrittenEntries < 1_000_000L)
    }

    @Test
    fun scopeLengthPrefixedListsAvoidDelimiterAmbiguityAndPathsAreSafetyHardened() {
        val baseRule = rule()
        val baseProfile = profile()
        // Previously joined with ","/"\u0000": these pairs collided in scope.
        assertNotEquals(
            LocalHashCache.scopeFor(baseRule.copy(includeExtensions = listOf("a,b")), baseProfile),
            LocalHashCache.scopeFor(baseRule.copy(includeExtensions = listOf("a", "b")), baseProfile),
        )
        assertNotEquals(
            LocalHashCache.scopeFor(baseRule.copy(includePatterns = listOf("a\u0000b")), baseProfile),
            LocalHashCache.scopeFor(baseRule.copy(includePatterns = listOf("a", "b")), baseProfile),
        )
        // Legitimate names/Unicode remain valid; traversal/backslash/root forms fail.
        assertTrue(LocalHashCache.isValidRelativePath("photos/फ़ोटो 2026/naïve.jpg"))
        assertTrue(LocalHashCache.isValidRelativePath("dir/ leading.dot.name "))
        listOf(
            ".", "..", "../a.txt", "a/../b.txt", "a/./b.txt", "a/..",
            "a\\b.txt", "a/b\\c.txt", "/a.txt", "a/", "a//b.txt", "a/\u0000b",
        ).forEach { invalid ->
            assertFalse("path must be rejected: $invalid", LocalHashCache.isValidRelativePath(invalid))
        }
    }

    @Test
    fun stateCodecLocalHashCacheRejectsDuplicateKeysDeepNestingAndUtf8ByteCap() {
        val validEntry = entry()
        val encoded = StateCodec.encodeLocalHashCache(listOf(validEntry))
        // Sanity: canonical list encode matches per-entry single-pass output.
        val expected = StateCodec.json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(LocalHashCacheEntry.serializer()),
            listOf(validEntry),
        )
        assertEquals(expected, encoded)

        // Duplicate object keys are rejected before kotlinx's last-wins decode.
        val validJson = encoded.removePrefix("[").removeSuffix("]")
        val duplicate = validJson.replaceFirst("{\"ruleId\":\"r1\"", "{\"ruleId\":\"r1\",\"ruleId\":\"r2\"")
        val dupDecoded = StateCodec.decodeLocalHashCache("[$duplicate]")
        assertFalse(dupDecoded.ok)
        assertTrue(dupDecoded.value.isEmpty())

        // Excessive nesting (>256) inside an unknown/extra value fails closed.
        val nested = "{\"ruleId\":\"r1\",\"relativePath\":\"a.txt\",\"scope\":\"$scopeA\"," +
            "\"fileSize\":3,\"lastModifiedMs\":500,\"hash\":\"${sha("abc")}\"," +
            "\"algorithm\":\"sha256-v1\",\"updatedAtEpochMs\":1,\"extra\":" +
            "[".repeat(300) + "]".repeat(300) + "}"
        val deepDecoded = StateCodec.decodeLocalHashCache("[$nested]")
        assertFalse(deepDecoded.ok)
        assertTrue(deepDecoded.value.isEmpty())

        // UTF-8 byte cap: a multibyte document under the char cap but over the
        // byte cap is rejected; encoding also trims by bytes, not UTF-16 chars.
        val multibyteOverCap = "[" + "文".repeat(LocalHashCache.MAX_SERIALIZED_BYTES / 3 + 16) + "]"
        assertTrue(multibyteOverCap.length < LocalHashCache.MAX_SERIALIZED_CHARS)
        assertTrue(multibyteOverCap.toByteArray(Charsets.UTF_8).size > LocalHashCache.MAX_SERIALIZED_BYTES)
        val overDecoded = StateCodec.decodeLocalHashCache(multibyteOverCap)
        assertFalse(overDecoded.ok)
        assertTrue(overDecoded.value.isEmpty())

        val longUnicodePath = "segment/" + "文".repeat(LocalHashCache.MAX_PATH_CHARS - 20)
        val many = (0 until 900).map { i ->
            entry(
                path = "${i.toString().padStart(5, '0')}-$longUnicodePath",
                updatedAt = i.toLong(),
            )
        }
        val capped = StateCodec.encodeLocalHashCache(many)
        assertTrue(capped.length < LocalHashCache.MAX_SERIALIZED_CHARS)
        assertTrue(
            "UTF-8 bytes ${capped.toByteArray(Charsets.UTF_8).size} must fit cap",
            capped.toByteArray(Charsets.UTF_8).size <= LocalHashCache.MAX_SERIALIZED_BYTES,
        )
        val cappedDecoded = StateCodec.decodeLocalHashCache(capped)
        assertTrue(cappedDecoded.ok)
        assertTrue(cappedDecoded.value.isNotEmpty())
        assertTrue(cappedDecoded.value.size < many.size)
        assertTrue(cappedDecoded.value.any { it.updatedAtEpochMs == 899L })
        assertTrue(cappedDecoded.value.none { it.updatedAtEpochMs == 0L })
    }

    @Test
    fun stateCodecLocalHashCache50kEncodingIsByteBoundedAndLinear() {
        val entries = (0 until 50_000).map { i ->
            entry(ruleId = "r1", path = "f-$i.txt", updatedAt = i.toLong())
        }
        val started = System.nanoTime()
        val encoded = StateCodec.encodeLocalHashCache(entries)
        val encodeMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= LocalHashCache.MAX_SERIALIZED_BYTES)
        val decoded = StateCodec.decodeLocalHashCache(encoded)
        assertTrue(decoded.ok)
        // 50k entries exceed the 8 MiB byte budget with normal path/hash fields;
        // oldest entries are trimmed and the newest are preserved.
        assertTrue(decoded.value.size in 1 until 50_000)
        assertTrue(decoded.value.any { it.updatedAtEpochMs == 49_999L })
        assertTrue(decoded.value.none { it.updatedAtEpochMs == 0L })
        assertTrue("50k encode took ${encodeMs}ms", encodeMs < 10_000L)
    }

    @Test
    fun incrementalApplyUpdateEvictsOldestAtPerRuleCapDuringCheckpoints() {
        var existing = emptyList<LocalHashCacheEntry>()
        val other = entry(ruleId = "r2", path = "keep.txt", updatedAt = 1L)
        existing = listOf(other)
        for (batch in 0 until 25) {
            val upserts = (0 until 1_000).map { i ->
                val seq = batch * 1_000 + i
                entry(path = "f-$seq.txt", updatedAt = seq.toLong())
            }
            existing = LocalHashCache.applyUpdate(existing, "r1", upserts, emptySet())
            assertTrue(existing.count { it.ruleId == "r1" } <= LocalHashCache.MAX_ENTRIES_PER_RULE)
            assertTrue(existing.any { it == other })
        }
        val r1 = existing.filter { it.ruleId == "r1" }
        assertEquals(LocalHashCache.MAX_ENTRIES_PER_RULE, r1.size)
        assertTrue(r1.none { it.updatedAtEpochMs < 5_000L })
        assertEquals(5_000L, r1.minOf { it.updatedAtEpochMs })
        assertEquals(other, existing.single { it.ruleId == "r2" })
    }

    // ---- StateCodec ---------------------------------------------------------

    @Test
    fun stateCodecLocalHashCacheLegacyCorruptSemanticAndOversizeHandling() {
        val missing = StateCodec.decodeLocalHashCache(null)
        assertTrue(missing.ok)
        assertTrue(missing.value.isEmpty())

        val legacyEmpty = StateCodec.decodeLocalHashCache("[]")
        assertTrue(legacyEmpty.ok)
        assertTrue(legacyEmpty.value.isEmpty())

        val corrupt = StateCodec.decodeLocalHashCache("{not json")
        assertFalse(corrupt.ok)
        assertTrue(corrupt.value.isEmpty())

        val encoded = StateCodec.encodeLocalHashCache(listOf(entry()))
        val roundTrip = StateCodec.decodeLocalHashCache(encoded)
        assertTrue(roundTrip.ok)
        assertEquals(listOf(entry()), roundTrip.value)

        // Any semantically invalid entry fails the whole decode closed.
        val invalidList = listOf(
            """{"ruleId":"r1","relativePath":"a.txt","scope":"$scopeA","fileSize":-1,"lastModifiedMs":500,"hash":"${sha("abc")}","algorithm":"sha256-v1","updatedAtEpochMs":1}""",
            """{"ruleId":"r1","relativePath":"a.txt","scope":"$scopeA","fileSize":3,"lastModifiedMs":0,"hash":"${sha("abc")}","algorithm":"sha256-v1","updatedAtEpochMs":1}""",
            """{"ruleId":"r1","relativePath":"a.txt","scope":"$scopeA","fileSize":3,"lastModifiedMs":500,"hash":"bad","algorithm":"sha256-v1","updatedAtEpochMs":1}""",
            """{"ruleId":"r1","relativePath":"a.txt","scope":"$scopeA","fileSize":3,"lastModifiedMs":500,"hash":"${sha("abc")}","algorithm":"other","updatedAtEpochMs":1}""",
        )
        for (raw in invalidList) {
            val decoded = StateCodec.decodeLocalHashCache("[$raw]")
            assertFalse("must fail closed: $raw", decoded.ok)
            assertTrue(decoded.value.isEmpty())
        }

        val oversized = "[" + " ".repeat(LocalHashCache.MAX_SERIALIZED_CHARS + 1) + "]"
        val tooBig = StateCodec.decodeLocalHashCache(oversized)
        assertFalse(tooBig.ok)
        assertTrue(tooBig.value.isEmpty())
    }

    @Test
    fun stateCodecLocalHashCacheRoundTrips10kEntriesAndDropsInvalidOnEncode() {
        val entries = (0 until 10_000).map { i ->
            entry(path = "folder-$i/file-$i.txt", updatedAt = i.toLong())
        }
        val encoded = StateCodec.encodeLocalHashCache(entries + entry(path = "bad\npath"))
        val decoded = StateCodec.decodeLocalHashCache(encoded)
        assertTrue(decoded.ok)
        assertEquals(10_000, decoded.value.size)
        assertEquals(encoded, StateCodec.encodeLocalHashCache(decoded.value))
        assertTrue(decoded.value.none { it.relativePath == "bad\npath" })
        assertTrue(decoded.value.any { it.relativePath == "folder-9999/file-9999.txt" })

        val normalized = StateCodec.encodeLocalHashCache(
            entries + entry(path = "folder-0/file-0.txt", updatedAt = 20_000L, hash = sha("newer")),
        )
        val deduped = StateCodec.decodeLocalHashCache(normalized).value
        assertEquals(10_000, deduped.size)
        assertEquals(sha("newer"), deduped.first { it.relativePath == "folder-0/file-0.txt" }.hash)
    }

    @Test
    fun stateCodecLocalHashCacheSerializedSizeCapDropsOldestEntries() {
        val longPath = "segment/" + "x".repeat(LocalHashCache.MAX_PATH_CHARS - 20)
        val entries = (0 until 2_200).map { i ->
            entry(path = "${i.toString().padStart(5, '0')}-$longPath", updatedAt = i.toLong())
        }
        val encoded = StateCodec.encodeLocalHashCache(entries)
        assertTrue(
            "encoded length ${encoded.length} must stay within cap",
            encoded.length <= LocalHashCache.MAX_SERIALIZED_CHARS,
        )
        val decoded = StateCodec.decodeLocalHashCache(encoded)
        assertTrue(decoded.ok)
        assertTrue(decoded.value.isNotEmpty())
        assertTrue(decoded.value.size < entries.size)
        // Newest entries are preserved; oldest prefix was evicted.
        assertTrue(decoded.value.any { it.updatedAtEpochMs == 2_199L })
        assertTrue(decoded.value.none { it.updatedAtEpochMs == 0L })
    }

    @Test
    fun settingsLocalHashCacheFlagRoundTripLegacyAndCorruptNormalization() {
        val enabled = AppSettings(localHashCacheEnabled = true)
        val decoded = StateCodec.decodeSettings(StateCodec.encodeSettings(enabled))
        assertTrue(decoded.ok)
        assertTrue(decoded.value.localHashCacheEnabled)

        val legacy = StateCodec.decodeSettings("""{"scheduleHours":4,"networkMode":"ANY_NETWORK"}""")
        assertTrue(legacy.ok)
        assertFalse(legacy.value.localHashCacheEnabled)
        assertEquals(4, legacy.value.scheduleHours)

        for (raw in listOf("\"yes\"", "1", "null", "[]", "{}")) {
            val corrupt = StateCodec.decodeSettings(
                """{"scheduleHours":6,"logRedactionLevel":"STRICT","localHashCacheEnabled":$raw}""",
            )
            assertTrue(corrupt.ok)
            assertFalse("corrupt $raw must fail closed off", corrupt.value.localHashCacheEnabled)
            assertEquals(6, corrupt.value.scheduleHours)
            assertEquals("STRICT", corrupt.value.logRedactionLevel)
        }
        val corruptWhole = StateCodec.decodeSettings("{not json")
        assertFalse(corruptWhole.ok)
        assertFalse(corruptWhole.value.localHashCacheEnabled)
    }

    // ---- ConfigArchive ------------------------------------------------------

    @Test
    fun configArchiveExcludesHashCacheButCarriesStrictSettingAndClearsOnImportApply() {
        val rule = rule()
        val synced = SyncedFileRecord(
            localUri = "content://doc/a.txt", ruleId = rule.id, relativePath = "a.txt",
            syncedAtEpochMs = 1L, direction = "UPLOAD", localSize = 3L, localModified = 500L,
            remoteSize = 3L, localHash = sha("abc"),
        )
        val cache = listOf(entry())
        val state = AppState(
            profiles = listOf(profile()),
            rules = listOf(rule),
            settings = AppSettings(localHashCacheEnabled = true, logRedactionLevel = "PATHS"),
            syncedFiles = listOf(synced),
            logs = emptyList(),
            localHashCache = cache,
        )
        val archive = ConfigArchive.export(
            state = state.toConfigState(),
            passphrase = passphrase,
            createdAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.8.0",
        )
        val opened = ConfigArchive.openArchive(archive, passphrase)
        assertTrue(opened.importedState.settings.localHashCacheEnabled)
        assertEquals("PATHS", opened.importedState.settings.logRedactionLevel)
        assertEquals(listOf(synced), opened.importedState.syncedFiles)
        val imported = ConfigArchive.importArchive(archive, passphrase)
        assertTrue(imported.state.settings.localHashCacheEnabled)
        // Pure direct apply preserves local-only collections but clears the
        // derived hash cache (imports never carry cache entries).
        val applied = ConfigArchiveUi.applyImportedConfig(state, imported.state)
        assertTrue(applied.localHashCache.isEmpty())
        // Export strips device-bound secrets; imported profiles carry blank ciphertext.
        assertEquals(state.profiles.map { it.copy(encryptedPassword = "") }, applied.profiles)
        assertEquals(state.rules, applied.rules)
        assertEquals(state.syncedFiles, applied.syncedFiles)

        // Old archives without the new setting default it off.
        val legacyPayload = """{"profiles":[],"rules":[],"settings":{},"syncedFiles":[]}"""
        val legacyArchive = ConfigArchive.sealRawPayload(
            legacyPayload, passphrase, 1_700_000_000_000L, "0.7.0",
        )
        val legacyOpened = ConfigArchive.openArchive(legacyArchive, passphrase)
        assertFalse(legacyOpened.importedState.settings.localHashCacheEnabled)

        // Non-boolean persisted setting is rejected strictly by archive decode.
        val invalidPayload =
            """{"profiles":[],"rules":[],"settings":{"localHashCacheEnabled":"yes"},"syncedFiles":[]}"""
        val invalidArchive = ConfigArchive.sealRawPayload(
            invalidPayload, passphrase, 1_700_000_000_000L, "0.8.0",
        )
        val failure = runCatching { ConfigArchive.openArchive(invalidArchive, passphrase) }.exceptionOrNull()
        assertTrue("non-boolean archive setting must be rejected", failure is ConfigArchiveException)
    }

    // ---- Progress / presentation / UI helpers / FormPreservation ------------

    @Test
    fun transferProgressHashingPhaseUpdatesThrottledAndClearsOnTransitions() {
        var now = 0L
        val tracker = TransferProgressTracker(clock = { now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.startHashing(3)
        var latest = tracker.latest()
        assertTrue(latest.hashing)
        assertEquals(0, latest.hashFilesCompleted)
        assertEquals(3, latest.hashFilesTotal)
        assertEquals(SyncPhase.SCANNING, latest.phase)

        tracker.updateHashing(1, 3, "a.txt")
        latest = tracker.latest()
        assertEquals(1, latest.hashFilesCompleted)
        assertEquals("a.txt", latest.currentRelativePath)
        tracker.updateHashing(99, 3, "b.txt")
        assertEquals(3, tracker.latest().hashFilesCompleted) // clamped to total

        tracker.finishHashing()
        latest = tracker.latest()
        assertFalse(latest.hashing)
        assertNull(latest.hashFilesCompleted)
        assertNull(latest.hashFilesTotal)
        assertNull(latest.currentRelativePath)

        // Pause/cancel/done clear the hashing indicator.
        tracker.startHashing(2)
        assertTrue(tracker.latest().hashing)
        tracker.markPaused()
        assertFalse(tracker.latest().hashing)
        assertNull(tracker.latest().hashFilesTotal)
        tracker.startHashing(2)
        tracker.markCancelled()
        assertFalse(tracker.latest().hashing)
        tracker.startHashing(2)
        tracker.markDone(uploaded = 1)
        assertFalse(tracker.latest().hashing)
        // Starting a file transfer also clears hashing fields.
        tracker.startHashing(2)
        tracker.startFile(SyncPhase.UPLOADING, "a.txt", 3L)
        assertFalse(tracker.latest().hashing)
        assertNull(tracker.latest().hashFilesCompleted)
    }

    @Test
    fun syncPresentationAndHashCacheUiPureHelpers() {
        assertNull(SyncPresentation.hashingProgressLabel(SyncProgressSnapshot()))
        assertEquals(
            "Hashing local files 2/5…",
            SyncPresentation.hashingProgressLabel(
                SyncProgressSnapshot(hashing = true, hashFilesCompleted = 2, hashFilesTotal = 5),
            ),
        )
        assertEquals(
            "Hashing local files…",
            SyncPresentation.hashingProgressLabel(SyncProgressSnapshot(hashing = true)),
        )
        assertEquals("0 cached hashes", HashCacheUi.entriesLabel(0))
        assertEquals("1 cached hash", HashCacheUi.entriesLabel(1))
        assertEquals("3 cached hashes", HashCacheUi.entriesLabel(3))
        assertEquals("Status: Off · 0 cached hashes", HashCacheUi.summary(false, 0))
        assertEquals("Status: On · 2 cached hashes", HashCacheUi.summary(true, 2))
        assertTrue(HashCacheUi.clearEnabled(entries = 1, saving = false, busy = false, syncActive = false))
        assertFalse(HashCacheUi.clearEnabled(entries = 0, saving = false, busy = false, syncActive = false))
        assertFalse(HashCacheUi.clearEnabled(entries = 1, saving = true, busy = false, syncActive = false))
        assertFalse(HashCacheUi.clearEnabled(entries = 1, saving = false, busy = true, syncActive = false))
        assertFalse(HashCacheUi.clearEnabled(entries = 1, saving = false, busy = false, syncActive = true))
        assertEquals("On", HashCacheUi.toggleSummary(true))
        assertEquals("Off", HashCacheUi.toggleSummary(false))
        assertTrue(HashCacheUi.HELP_TEXT.contains("never exported"))
        assertTrue(HashCacheUi.HELP_TEXT.contains("upload/download"))
        assertTrue(HashCacheUi.HELP_TEXT.contains("MediaStore"))
        assertTrue(HashCacheUi.HELP_TEXT.contains("dedupe"))
        assertTrue(HashCacheUi.HELP_TEXT.contains("conflict"))
        assertTrue(HashCacheUi.HELP_TEXT.contains("first-seen"))
        assertTrue(HashCacheUi.TRUST_WARNING.contains("same size"))
    }

    @Test
    fun hashingProgressIsWiredIntoTransferUiAndNotificationsWithoutPrivacyLeaks() {
        val hashing = SyncProgressSnapshot(
            phase = SyncPhase.SCANNING,
            ruleId = "r1",
            ruleName = "Private Rule",
            currentRelativePath = "secret/a.txt",
            hashing = true,
            hashFilesCompleted = 2,
            hashFilesTotal = 5,
        )
        val model = TransferUi.cardModel(
            ActiveTransferSnapshot(
                progress = hashing,
                source = TransferSource.MANUAL,
            ),
        )
        assertTrue(model.visible)
        assertEquals("Scanning", model.phaseLabel)
        assertEquals("Hashing local files 2/5…", model.hashingLabel)
        assertEquals("Hashing local files 2/5…", model.statusText)
        assertTrue(model.progressBar.determinate)
        assertEquals(2L, model.progressBar.current)
        assertEquals(5L, model.progressBar.max)
        assertEquals(40, model.progressBar.percent)
        // Non-hashing SCANNING keeps the historical scan label/model.
        val scanning = TransferUi.cardModel(
            ActiveTransferSnapshot(
                progress = SyncProgressSnapshot(phase = SyncPhase.SCANNING, ruleName = "Rule"),
                source = TransferSource.MANUAL,
            ),
        )
        assertEquals("Scanning files…", scanning.statusText)
        assertNull(scanning.hashingLabel)

        // Defensive gating: stale/inconsistent hashing flag outside SCANNING must
        // not leak hashing label/bar into transfer UI or notifications.
        val mismatched = hashing.copy(
            phase = SyncPhase.UPLOADING,
            currentRelativePath = null,
            filesCompleted = 1,
            filesTotal = 4,
            bytesTransferred = 50L,
            bytesTotal = 100L,
        )
        val uploadModel = TransferUi.cardModel(
            ActiveTransferSnapshot(progress = mismatched, source = TransferSource.MANUAL),
        )
        assertNull(uploadModel.hashingLabel)
        assertEquals("Uploading files…", uploadModel.statusText)
        assertTrue(uploadModel.progressBar.determinate)
        assertEquals(50L, uploadModel.progressBar.current)
        assertEquals(100L, uploadModel.progressBar.max)
        val uploadNotif = NotificationContentBuilder.buildProgress(mismatched, hideContent = false)
        assertFalse(uploadNotif.title.contains("Hashing"))
        assertFalse(uploadNotif.text.contains("Hashing"))
        assertEquals(50L, uploadNotif.progressCurrent)
        assertEquals(100L, uploadNotif.progressMax)

        val visible = NotificationContentBuilder.buildProgress(hashing, hideContent = false)
        assertEquals("Hashing local files: Private Rule", visible.title)
        assertTrue(visible.text.contains("Hashing local files 2/5"))
        assertFalse(visible.title.contains("secret/a.txt"))
        assertTrue(visible.showProgress)
        assertFalse(visible.indeterminate)
        assertEquals(2L, visible.progressCurrent)
        assertEquals(5L, visible.progressMax)

        val hidden = NotificationContentBuilder.buildProgress(hashing, hideContent = true)
        assertEquals("Hashing local files…", hidden.title)
        val hiddenText = listOfNotNull(hidden.title, hidden.text, hidden.bigText).joinToString("\n")
        assertFalse(hiddenText.contains("Private Rule"))
        assertFalse(hiddenText.contains("secret/a.txt"))
        assertTrue(hidden.text.contains("Hashing local files 2/5"))
        assertEquals(2L, hidden.progressCurrent)
        assertEquals(5L, hidden.progressMax)

        // Hashing counts clamp to total in label/notification/bar like other views.
        val overTotal = hashing.copy(hashFilesCompleted = 99, hashFilesTotal = 5)
        assertEquals("Hashing local files 5/5…", SyncPresentation.hashingProgressLabel(overTotal))
        val clampedNotif = NotificationContentBuilder.buildProgress(overTotal, hideContent = false)
        assertTrue(clampedNotif.text.contains("Hashing local files 5/5"))
        assertEquals(5L, clampedNotif.progressCurrent)
        assertEquals(5L, clampedNotif.progressMax)
        val clampedModel = TransferUi.cardModel(
            ActiveTransferSnapshot(progress = overTotal, source = TransferSource.MANUAL),
        )
        assertEquals("Hashing local files 5/5…", clampedModel.hashingLabel)
        assertEquals(5L, clampedModel.progressBar.current)

        // Existing SCANNING compatibility: non-hashing still says Scanning.
        val scanningNotif = NotificationContentBuilder.buildProgress(
            SyncProgressSnapshot(phase = SyncPhase.SCANNING, ruleName = "Scan Me"),
            hideContent = false,
        )
        assertEquals("Scanning: Scan Me", scanningNotif.title)
        assertTrue(scanningNotif.text.contains("Scanning files"))
        assertTrue(scanningNotif.indeterminate)
    }

    @Test
    fun formPreservationTracksLocalHashCacheSetting() {
        val enabled = AppSettings(localHashCacheEnabled = true)
        val canonical = FormPreservation.settingsFormState(enabled)
        assertTrue(canonical.localHashCacheEnabled)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, enabled))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical, AppSettings(localHashCacheEnabled = false)))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical.copy(localHashCacheEnabled = false), enabled))

        // Default preserveSettings carries the existing value; explicit edits win.
        val preserved = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
        )
        assertTrue(preserved.localHashCacheEnabled)
        val edited = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
            localHashCacheEnabled = false,
        )
        assertFalse(edited.localHashCacheEnabled)
        assertTrue(FormPreservation.isSettingsFormDirty(
            FormPreservation.settingsFormState(edited), enabled,
        ))
    }
}
