package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.AppSettings
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.Store
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.ConfigArchiveUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** SYNC-01/ARCH-04 engine + Store integration tests for the local hash cache. */
class HashCacheIntegrationTest {

    private val cacheOn = AppSettings(localHashCacheEnabled = true)
    private val day = 24L * 60 * 60 * 1000

    private fun sha(value: String): String =
        ContentHash.sha256(ByteArrayInputStream(value.toByteArray()))

    private fun sync(f: EngineFixture) = runBlocking { f.engine.runAll() }

    private fun cacheEntry(
        f: EngineFixture,
        path: String,
        ruleId: String = "r1",
    ): LocalHashCacheEntry? =
        f.store.state.localHashCache.firstOrNull { it.ruleId == ruleId && it.relativePath == path }

    private fun expectedScope(f: EngineFixture, ruleId: String = "r1"): String {
        val rule = f.store.state.rules.first { it.id == ruleId }
        val profile = f.store.state.profiles.first { it.id == rule.profileId }
        return LocalHashCache.scopeFor(rule, profile)
    }

    private fun cacheEntryFor(
        f: EngineFixture,
        ruleId: String,
        path: String,
        size: Long,
        mtime: Long,
        hash: String,
        updatedAt: Long = 100L,
    ) = LocalHashCache.entryFor(
        ruleId = ruleId,
        scope = expectedScope(f, ruleId),
        relativePath = path,
        fileSize = size,
        lastModifiedMs = mtime,
        hash = hash,
        updatedAtEpochMs = updatedAt,
    )!!

    // ---- Engine reuse / recompute / invalidation ----------------------------

    @Test
    fun verifyContentsReusesMetadataMatchingCacheAndRecomputesOnEdit() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, localHash = sha("hello"), remoteEtag = "\"e1\"",
                    remoteModified = 500L,
                ),
            ),
            settings = cacheOn,
        )

        val s1 = sync(f)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.uploaded)
        assertEquals(0, s1.downloaded)
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])
        val cached = cacheEntry(f, "a.txt")
        assertNotNull(cached)
        assertEquals(sha("hello"), cached!!.hash)
        assertEquals(expectedScope(f), cached.scope)
        assertEquals(5L, cached.fileSize)
        assertEquals(500L, cached.lastModifiedMs)

        val readsBefore = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.downloaded)
        assertEquals("cache hit must avoid opening the local file", readsBefore, f.fs.openInputCallCount)
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])

        // Metadata change -> cache miss -> fresh hash detects edit and uploads;
        // the cache entry is replaced with the new hash/size/mtime.
        node.content = "world".toByteArray()
        node.modified = 600L
        val s3 = sync(f)
        assertEquals(0, s3.errors)
        assertEquals(1, s3.uploaded)
        assertTrue(f.fs.openInputAttemptsByName["a.txt"]!! >= 3)
        assertTrue(f.fs.openInputCallCount > readsBefore)
        assertArrayEquals("world".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals(sha("world"), f.store.state.syncedFiles.single().localHash)
        val updated = cacheEntry(f, "a.txt")!!
        assertEquals(sha("world"), updated.hash)
        assertEquals(600L, updated.lastModifiedMs)
        assertEquals(5L, updated.fileSize)
    }

    @Test
    fun disabledCachePreservesFreshReadHashBehaviorAndLeavesCacheEmpty() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, localHash = sha("hello"), remoteEtag = "\"e1\"",
                    remoteModified = 500L,
                ),
            ),
            settings = AppSettings(localHashCacheEnabled = false),
        )
        assertEquals(0, sync(f).errors)
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])
        assertEquals(0, sync(f).errors)
        assertEquals("cache disabled must keep re-reading", 2, f.fs.openInputAttemptsByName["a.txt"])
        assertTrue(f.store.state.localHashCache.isEmpty())
    }

    @Test
    fun uploadSeedsCacheAndSecondVerifiedRunAvoidsRepeatReads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        f.setState(listOf(rule), settings = cacheOn)
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.lastModified["sync/a.txt"] = 500L
        val s1 = sync(f)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        // Pre-hash read + upload body read.
        assertEquals(2, f.fs.openInputAttemptsByName["a.txt"])
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
        assertEquals(sha("hello"), cacheEntry(f, "a.txt")!!.hash)

        val readsBefore = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals(readsBefore, f.fs.openInputCallCount)
        assertEquals(2, f.fs.openInputAttemptsByName["a.txt"])
    }

    @Test
    fun encryptedRuleCachesPlaintextHashAndReusesIt() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
            propagateEdits = true, verifyContents = true,
        )
        f.setState(listOf(rule), settings = cacheOn)
        f.fs.addFile(root, "secret.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["vault/secret.txt.enc"] = "\"e1\""
        f.remote.lastModified["vault/secret.txt.enc"] = 500L
        val s1 = sync(f)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        val entry = cacheEntry(f, "secret.txt")!!
        assertEquals("plaintext hash must be cached", sha("hello"), entry.hash)
        val readsBefore = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals("encrypted verifyContents pre-hash must reuse cache", readsBefore, f.fs.openInputCallCount)
    }

    @Test
    fun legacyMigrationAndBaselineRecordsUseCachedHashes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, localHash = null, remoteEtag = "\"e1\"", remoteModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec), settings = cacheOn)
        // Prepopulated cache entry avoids the legacy-hash migration read.
        val pre = cacheEntryFor(f, rule.id, "a.txt", node.size, node.lastModified, sha("hello"))
        f.store.state = f.store.state.copy(localHashCache = listOf(pre))
        val readsBefore = f.fs.openInputCallCount
        val s1 = sync(f)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.uploaded)
        assertEquals("cached legacy hash must avoid a local read", readsBefore, f.fs.openInputCallCount)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)

        // BASELINE for an unrecorded matching pair also reuses the cache.
        f.store.state = f.store.state.copy(syncedFiles = emptyList())
        val readsBeforeBaseline = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals("cached baseline hash must avoid a local read", readsBeforeBaseline, f.fs.openInputCallCount)
        val baseline = f.store.state.syncedFiles.single()
        assertEquals("BASELINE", baseline.direction)
        assertEquals(sha("hello"), baseline.localHash)
    }

    @Test
    fun baselineHashResumesAfterCancelAndReusesCompletedEntries() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        val files = 8
        for (i in 0 until files) {
            val bytes = "content-$i".toByteArray()
            f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
            f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
        }
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { System.currentTimeMillis() })
        val engine = SyncEngine(f.deps, progress = tracker, control = control)
        var opened = 0
        var sawHashingProgress = false
        f.fs.onOpenInput = {
            opened++
            val snap = tracker.latest()
            if (snap.hashing && snap.hashFilesTotal == files) sawHashingProgress = true
            if (opened == 4) control.requestCancel()
        }
        val s1 = runBlocking { engine.runAll() }
        assertTrue("run must stop cancelled at safe boundary", s1.cancelled)
        assertEquals(0, s1.errors)
        assertEquals(4, opened)
        assertTrue("progress must expose hashing phase/counts", sawHashingProgress)
        assertEquals(4, f.store.state.localHashCache.size)
        assertTrue("cancelled baseline must not persist premature records", f.store.state.syncedFiles.isEmpty())

        f.fs.onOpenInput = null
        control.reset()
        val s2 = runBlocking { engine.runAll() }
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals("resume must only read the remaining 4 files", files, f.fs.openInputCallCount)
        assertEquals(files, f.store.state.localHashCache.size)
        assertEquals(files, f.store.state.syncedFiles.size)
        assertTrue(f.store.state.syncedFiles.all { it.direction == "BASELINE" && it.localHash != null })
        for (i in 0 until files) {
            assertEquals(1, f.fs.openInputAttemptsByName["f$i.txt"])
        }
    }

    @Test
    fun progressiveBaselineCheckpointsBatchesAndBoundsWrites() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        val files = 250
        for (i in 0 until files) {
            val bytes = "x$i".toByteArray()
            f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
            f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
        }
        val batches = mutableListOf<Int>()
        f.store.onUpdateLocalHashCache = { entries, removals ->
            if (entries.isNotEmpty() || removals.isNotEmpty()) {
                batches += entries.size
                assertTrue("upsert batch stays bounded", entries.size <= LocalHashCache.MAX_ENTRIES)
            }
        }
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(files, f.store.state.localHashCache.size)
        assertEquals(listOf(LocalHashCache.CHECKPOINT_ENTRY_INTERVAL, files - LocalHashCache.CHECKPOINT_ENTRY_INTERVAL), batches)
    }

    @Test
    fun cacheWriteFailureIsSwallowedAndNeverFailsSync() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.store.onUpdateLocalHashCache = { _, _ -> throw IOException("disk full") }
        val s = sync(f)
        assertEquals(0, s.errors)
        val baseline = f.store.state.syncedFiles.single()
        assertEquals("BASELINE", baseline.direction)
        assertEquals(sha("hello"), baseline.localHash)
        assertTrue("failed cache writes must not persist", f.store.state.localHashCache.isEmpty())
    }

    @Test
    fun wrongScopeOrOtherRuleEntryIsNeverReused() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, localHash = sha("hello"), remoteEtag = "\"e1\"",
                    remoteModified = 500L,
                ),
            ),
            settings = cacheOn,
        )
        val wrongScope = cacheEntryFor(f, rule.id, "a.txt", node.size, node.lastModified, sha("hello"))
            .copy(scope = LocalHashCache.testScope("other-tree"))
        val otherRule = cacheEntryFor(f, rule.id, "a.txt", node.size, node.lastModified, sha("hello"))
            .copy(ruleId = "other-rule")
        f.store.state = f.store.state.copy(localHashCache = listOf(wrongScope, otherRule))
        assertEquals(0, sync(f).errors)
        assertEquals("scope mismatch must recompute", 1, f.fs.openInputAttemptsByName["a.txt"])
        val entries = f.store.state.localHashCache
        assertEquals(1, entries.count { it.ruleId == rule.id && it.relativePath == "a.txt" })
        assertEquals(expectedScope(f), entries.first { it.ruleId == rule.id }.scope)

        // Profile account change changes the scope and forces a fresh read.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        val gNode = g.fs.addFile(gRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        g.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        g.remote.etags["sync/a.txt"] = "\"e1\""
        g.setState(
            listOf(gRule),
            listOf(
                g.record(
                    gRule, gNode, localHash = sha("hello"), remoteEtag = "\"e1\"",
                    remoteModified = 500L,
                ),
            ),
            settings = cacheOn,
        )
        g.store.state = g.store.state.copy(
            localHashCache = listOf(cacheEntryFor(g, gRule.id, "a.txt", gNode.size, gNode.lastModified, sha("hello"))),
            profiles = listOf(g.profile.copy(baseUrl = "https://other.example.com/dav")),
        )
        assertEquals(0, sync(g).errors)
        assertEquals(1, g.fs.openInputAttemptsByName["a.txt"])
    }

    @Test
    fun renamePrunesOldCachePathAndHashesNewPath() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        f.setState(listOf(rule), settings = cacheOn)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        val s1 = sync(f)
        assertEquals(0, s1.errors)
        assertNotNull(cacheEntry(f, "a.txt"))
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])

        node.name = "b.txt"
        f.remote.files.remove("sync/a.txt")
        f.remote.addFile("sync/b.txt", "hello".toByteArray(), modified = 500L)
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals("renamed path must be hashed fresh", 1, f.fs.openInputAttemptsByName["b.txt"])
        assertEquals("old path must not be read again", 1, f.fs.openInputAttemptsByName["a.txt"])
        val paths = f.store.state.localHashCache.filter { it.ruleId == rule.id }.map { it.relativePath }
        assertEquals(listOf("b.txt"), paths)
        assertNotNull(cacheEntry(f, "b.txt"))
        assertNull(cacheEntry(f, "a.txt"))
    }

    @Test
    fun downloadSeedsCacheAndAffectedPathsInvalidateOnDeleteAndExpiry() {
        // Download seeds the cache with the promoted file's plaintext hash.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        f.setState(listOf(rule), settings = cacheOn)
        f.remote.addFile("sync/a.txt", "remote".toByteArray(), modified = 600L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val s1 = sync(f)
        assertEquals(1, s1.downloaded)
        assertEquals(0, s1.errors)
        val downloaded = cacheEntry(f, "a.txt")
        assertNotNull(downloaded)
        assertEquals(sha("remote"), downloaded!!.hash)
        assertEquals(sha("remote"), f.store.state.syncedFiles.single().localHash)
        val readsBefore = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.downloaded)
        assertEquals("downloaded cache entry must avoid next pre-hash read", readsBefore, f.fs.openInputCallCount)

        // Local delete propagation (remote deletion) trashes local + drops cache.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true, propagateDeletions = true,
            allowMassDeletes = true,
        )
        val gNode = g.fs.addFile(gRoot, "gone.txt", "old".toByteArray(), modified = 500L)
        g.setState(
            listOf(gRule),
            listOf(
                g.record(
                    gRule, gNode, localHash = sha("old"), remoteModified = 500L,
                ),
            ),
            settings = cacheOn,
        )
        g.store.state = g.store.state.copy(
            localHashCache = listOf(cacheEntryFor(g, gRule.id, "gone.txt", gNode.size, gNode.lastModified, sha("old"))),
        )
        // generate the remote record baseline expectation: remote side absent
        val s3 = sync(g)
        assertEquals(0, s3.errors)
        assertFalse(g.fs.children(gRoot).any { it.isFile && it.name == "gone.txt" })
        assertNull(cacheEntry(g, "gone.txt"))

        // Expiry deletion drops the cache entry too.
        val e = EngineFixture()
        val eRoot = e.tree()
        val eRule = e.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync",
            deleteAfterDays = 1, allowMassDeletes = true,
        )
        val oldBytes = "old".toByteArray()
        val expiredLocal = e.fs.addFile(eRoot, "old.txt", oldBytes, modified = 400L)
        e.remote.addFile("sync/old.txt", oldBytes, modified = 400L)
        e.remote.etags["sync/old.txt"] = "\"etag-old\""
        val oldRecord = e.record(
            eRule, expiredLocal, relativePath = "old.txt",
            syncedAt = e.now - 5L * 24L * 60L * 60L * 1000L,
            remoteSize = 3L, localSize = 3L, localModified = 400L,
            remoteModified = 400L, remoteEtag = "\"etag-old\"", localHash = sha("old"),
        )
        e.setState(listOf(eRule), listOf(oldRecord), settings = cacheOn)
        e.store.state = e.store.state.copy(
            localHashCache = listOf(cacheEntryFor(e, eRule.id, "old.txt", 3L, 400L, sha("old"))),
        )
        val s4 = sync(e)
        assertEquals(0, s4.errors)
        assertEquals(1, s4.deletedExpired)
        assertFalse(e.fs.children(eRoot).any { it.isFile && it.name == "old.txt" })
        assertNull(cacheEntry(e, "old.txt"))
    }

    @Test
    fun conflictLocalHashUsesCacheHitAndRecomputesOnMetadataMismatch() {
        for (cacheMatches in listOf(true, false)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true,
            )
            val local = f.fs.addFile(root, "a.txt", "local".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "remote!".toByteArray(), modified = 600L)
            f.setState(listOf(rule), settings = cacheOn)
            val cached = cacheEntryFor(
                f, rule.id, "a.txt", local.size,
                if (cacheMatches) 500L else 499L,
                sha("local"),
            )
            f.store.state = f.store.state.copy(localHashCache = listOf(cached))
            f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 0L, usedBytes = 10L)
            val s = sync(f)
            assertEquals(1, s.conflicts)
            if (cacheMatches) {
                assertNull("conflict local hash cache hit must avoid read", f.fs.openInputAttemptsByName["a.txt"])
            } else {
                assertEquals("metadata mismatch must recompute conflict local hash", 1, f.fs.openInputAttemptsByName["a.txt"])
            }
        }
    }

    @Test
    fun conflictCopyWithKeepBothSeedsCacheForCopyAndRestoredFile() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true,
        )
        f.fs.addFile(root, "a.txt", "local".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "remote!".toByteArray(), modified = 600L)
        f.setState(listOf(rule), settings = cacheOn)
        val s = sync(f)
        assertEquals(0, s.errors)
        val copy = f.store.state.localHashCache.firstOrNull {
            it.ruleId == rule.id && it.relativePath.startsWith("a.conflict-phone-")
        }
        assertNotNull("conflict copy upload should seed the cache", copy)
        assertEquals(sha("local"), copy!!.hash)
        assertEquals(sha("remote!"), cacheEntry(f, "a.txt")!!.hash)
    }

    @Test
    fun largeBaselineProgressiveCheckpointingIsAdaptiveAndNotQuadratic() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        val files = 10_000
        for (i in 0 until files) {
            val bytes = "x$i".toByteArray()
            f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
            f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
        }
        val batches = mutableListOf<Int>()
        var rewritten = 0L
        f.store.onUpdateLocalHashCache = { entries, removals ->
            if (entries.isNotEmpty() || removals.isNotEmpty()) {
                batches += entries.size
                rewritten += f.store.state.localHashCache.size + entries.size
                assertTrue(
                    "batch ${entries.size} exceeds adaptive max",
                    entries.size <= LocalHashCache.CHECKPOINT_MAX_ENTRY_INTERVAL,
                )
            }
        }
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(files, f.store.state.localHashCache.size)
        assertEquals(files, batches.sum())
        assertTrue("too many checkpoints: $batches", batches.size <= 8)
        assertEquals(LocalHashCache.CHECKPOINT_ENTRY_INTERVAL, batches.first())
        // Adaptive thresholds grow between checkpoints (last entry is the exit flush).
        assertTrue(batches.dropLast(1).zipWithNext().all { (a, b) -> b >= a })
        // Old fixed 200-entry cadence rewrote ~250k entries for 10k files.
        assertTrue("rewritten entries $rewritten look quadratic", rewritten <= 50_000L)
    }

    @Test
    fun timeBasedCheckpointTriggersBeforeEntryThresholdWithSlowHashing() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        val files = 3
        for (i in 0 until files) {
            val bytes = "t$i".toByteArray()
            f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
            f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
        }
        val batches = mutableListOf<Int>()
        f.store.onUpdateLocalHashCache = { entries, removals ->
            if (entries.isNotEmpty() || removals.isNotEmpty()) batches += entries.size
        }
        var opened = 0
        f.fs.onOpenInput = {
            opened++
            if (opened == 2) f.monotonicNow += LocalHashCache.CHECKPOINT_TIME_INTERVAL_MS + 1L
        }
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(files, f.store.state.localHashCache.size)
        assertEquals(listOf(2, 1), batches)
    }

    @Test
    fun recordKnownSeedsCheckpointProgressivelyForUploadsAndDownloads() {
        // Uploads: recordKnown-driven adaptive checkpoints [200, 400, 50].
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        val uploads = 650
        for (i in 0 until uploads) {
            f.fs.addFile(root, "f$i.txt", "u$i".toByteArray(), modified = 500L)
        }
        val uploadBatches = mutableListOf<Int>()
        f.store.onUpdateLocalHashCache = { entries, removals ->
            if (entries.isNotEmpty() || removals.isNotEmpty()) uploadBatches += entries.size
        }
        val up = sync(f)
        assertEquals(0, up.errors)
        assertEquals(uploads, up.uploaded)
        assertEquals(uploads, f.store.state.localHashCache.size)
        assertEquals(listOf(200, 400, 50), uploadBatches)

        // Downloads: recordKnown in the download path checkpoints at 200 then flushes.
        val g = EngineFixture()
        g.tree()
        val downRule = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(downRule), settings = cacheOn)
        val downloads = 250
        for (i in 0 until downloads) {
            g.remote.addFile("sync/d$i.txt", "d$i".toByteArray(), modified = 500L)
        }
        val downloadBatches = mutableListOf<Int>()
        g.store.onUpdateLocalHashCache = { entries, removals ->
            if (entries.isNotEmpty() || removals.isNotEmpty()) downloadBatches += entries.size
        }
        val down = sync(g)
        assertEquals(0, down.errors)
        assertEquals(downloads, down.downloaded)
        assertEquals(downloads, g.store.state.localHashCache.size)
        assertEquals(listOf(200, 50), downloadBatches)
        assertNotNull(cacheEntry(g, "d0.txt"))
    }

    @Test
    fun midRunRuleChangeAndSettingOptOutRejectLateCacheWrites() {
        fun runCase(mutate: (EngineFixture, com.webdavsync.data.FolderRule) -> Unit) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            f.setState(listOf(rule), settings = cacheOn)
            for (i in 0 until 6) {
                val bytes = "m$i".toByteArray()
                f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
                f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
            }
            var opened = 0
            var attempts = 0
            f.store.onUpdateLocalHashCache = { _, _ -> attempts++ }
            f.fs.onOpenInput = {
                if (++opened == 2) mutate(f, rule)
            }
            val s = sync(f)
            assertEquals(0, s.errors)
            assertTrue("late cache writes must be rejected", f.store.state.localHashCache.isEmpty())
            assertEquals(0, attempts)
        }
        runCase { f, _ -> f.store.state = f.store.state.copy(rules = emptyList()) }
        runCase { f, rule -> f.store.state = f.store.state.copy(rules = listOf(rule.copy(enabled = false))) }
        runCase { f, _ ->
            f.store.state = f.store.state.copy(
                profiles = listOf(f.profile.copy(baseUrl = "https://other.example.com/dav")),
            )
        }
        runCase { f, _ ->
            f.store.state = f.store.state.copy(
                settings = AppSettings(localHashCacheEnabled = false),
            )
        }
    }

    @Test
    fun legacyMigrationHonorsPauseCancelAndCleansHashingSnapshot() {
        fun setup(withRecords: Boolean = true): Pair<EngineFixture, com.webdavsync.data.FolderRule> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
            for (i in 0 until 8) {
                val bytes = "content-$i".toByteArray()
                val node = f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
                f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
                records += f.record(
                    rule, node, relativePath = "f$i.txt", syncedAt = f.now - day,
                    remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                    localModified = 500L, remoteModified = 500L,
                    remoteEtag = "\"e$i\"", localHash = null,
                )
            }
            f.setState(
                rules = listOf(rule),
                synced = if (withRecords) records else emptyList(),
                settings = cacheOn,
            )
            return f to rule
        }

        for (pause in listOf(true, false)) {
            val (f, _) = setup()
            val control = TransferControl()
            val tracker = TransferProgressTracker(clock = { System.currentTimeMillis() })
            val engine = SyncEngine(f.deps, progress = tracker, control = control)
            var opened = 0
            var sawMigrationHashing = false
            f.fs.onOpenInput = {
                opened++
                val snap = tracker.latest()
                if (snap.hashing && snap.hashFilesTotal == 8) sawMigrationHashing = true
                if (opened == 4) {
                    if (pause) control.requestPause() else control.requestCancel()
                }
            }
            val s1 = runBlocking { engine.runAll() }
            assertEquals(pause, s1.paused)
            assertEquals(!pause, s1.cancelled)
            assertEquals(0, s1.errors)
            assertEquals(4, opened)
            assertTrue("migration must expose hashing progress", sawMigrationHashing)
            assertFalse("hashing indicator must clear on stop", tracker.latest().hashing)
            assertNull(tracker.latest().hashFilesTotal)
            assertEquals(4, f.store.state.localHashCache.size)
            assertTrue("stopped migration must not persist premature records",
                f.store.state.syncedFiles.all { it.localHash == null })

            f.fs.onOpenInput = null
            control.reset()
            val s2 = runBlocking { engine.runAll() }
            assertEquals(0, s2.errors)
            assertEquals(0, s2.uploaded)
            assertEquals(8, f.fs.openInputCallCount)
            assertEquals(8, f.store.state.localHashCache.size)
            assertTrue(f.store.state.syncedFiles.all { it.localHash != null })
            assertFalse(tracker.latest().hashing)
        }

        // Exception/coroutine cancellation during migration cleans progress and flushes staged hashes.
        val (g, _) = setup()
        val tracker = TransferProgressTracker(clock = { System.currentTimeMillis() })
        val engine = SyncEngine(g.deps, progress = tracker)
        var opened = 0
        g.fs.onOpenInput = {
            opened++
            if (opened == 3) throw kotlinx.coroutines.CancellationException("cancel migration")
        }
        val failure = runCatching { runBlocking { engine.runAll() } }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertFalse("exception must clear hashing snapshot", tracker.latest().hashing)
        assertNull(tracker.latest().hashFilesTotal)
        assertEquals(2, g.store.state.localHashCache.size)
    }

    @Test
    fun pauseDuringBaselineHashingPersistsProgressAndResumes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule), settings = cacheOn)
        for (i in 0 until 6) {
            val bytes = "p$i".toByteArray()
            f.fs.addFile(root, "f$i.txt", bytes, modified = 500L)
            f.remote.addFile("sync/f$i.txt", bytes, modified = 500L)
        }
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { System.currentTimeMillis() })
        val engine = SyncEngine(f.deps, progress = tracker, control = control)
        var opened = 0
        f.fs.onOpenInput = {
            if (++opened == 3) control.requestPause()
        }
        val s1 = runBlocking { engine.runAll() }
        assertTrue(s1.paused)
        assertEquals(0, s1.errors)
        assertEquals(3, f.store.state.localHashCache.size)
        assertFalse(tracker.latest().hashing)
        f.fs.onOpenInput = null
        control.reset()
        val s2 = runBlocking { engine.runAll() }
        assertEquals(0, s2.errors)
        assertEquals(6, f.fs.openInputCallCount)
        assertEquals(6, f.store.state.localHashCache.size)
        assertEquals(6, f.store.state.syncedFiles.size)
    }

    @Test
    fun cachePreloadCannotBypassFreshReadReplaceAndDeleteGuards() {
        // Replace-download guard: stale cached hash says unchanged; fresh read sees local edit.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "LOC".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec), settings = cacheOn)
        f.store.state = f.store.state.copy(
            localHashCache = listOf(
                cacheEntryFor(f, rule.id, "a.txt", 3L, 500L, sha("old")),
            ),
        )
        val replaceRun = sync(f)
        assertEquals(0, replaceRun.errors)
        assertEquals(1, replaceRun.conflicts)
        assertEquals(0, replaceRun.downloaded)
        assertArrayEquals("LOC".toByteArray(), node.content)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.store.state.logs.last().message.contains("changed since sync"))

        // Delete-local guard: fresh read catches changed local content despite stale cache hit.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        )
        val gNode = g.fs.addFile(gRoot, "a.txt", "NEW".toByteArray(), modified = 500L)
        val gRec = g.record(
            gRule, gNode, relativePath = "a.txt", syncedAt = g.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            localHash = sha("old"),
        )
        g.setState(listOf(gRule), listOf(gRec), settings = cacheOn)
        g.store.state = g.store.state.copy(
            localHashCache = listOf(
                cacheEntryFor(g, gRule.id, "a.txt", 3L, 500L, sha("old")),
            ),
        )
        val deleteRun = sync(g)
        assertEquals(0, deleteRun.errors)
        assertEquals(0, deleteRun.deletedExpired)
        assertTrue(gNode.exists())
        assertEquals("NEW", String(gNode.content))
        assertTrue(g.store.state.logs.last().message.contains("local file content changed since sync"))
        assertTrue("delete guard reason must come from fresh read", g.fs.openInputCallCount > 0)

        // Download guard/seed: stale preloaded hash for the destination path is ignored;
        // fresh post-download hash and record use the downloaded bytes.
        val h = EngineFixture()
        h.tree()
        val hRule = h.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        h.setState(listOf(hRule), settings = cacheOn)
        h.remote.addFile("sync/d.txt", "REMOTE".toByteArray(), modified = 600L)
        h.store.state = h.store.state.copy(
            localHashCache = listOf(
                cacheEntryFor(h, hRule.id, "d.txt", 6L, 600L, sha("stale")),
            ),
        )
        val downloadRun = sync(h)
        assertEquals(0, downloadRun.errors)
        assertEquals(1, downloadRun.downloaded)
        assertEquals(sha("REMOTE"), h.store.state.syncedFiles.single().localHash)
        assertEquals(sha("REMOTE"), cacheEntry(h, "d.txt")!!.hash)

        // Restore-download guard inside keep-both conflict: conflict local hash may
        // reuse the cache for the non-destructive copy, but the destructive restore
        // still hashes the local file freshly and refuses to overwrite an edit.
        val i = EngineFixture()
        val iRoot = i.tree()
        val iRule = i.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, keepBothConflictCopies = true,
        )
        val iNode = i.fs.addFile(iRoot, "a.txt", "LOCAL".toByteArray(), modified = 500L)
        i.remote.addFile("sync/a.txt", "REMOTE!".toByteArray(), modified = 600L)
        i.remote.etags["sync/a.txt"] = "\"e2\""
        val iRec = i.record(
            iRule, iNode, relativePath = "a.txt", syncedAt = i.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        i.setState(listOf(iRule), listOf(iRec), settings = cacheOn)
        i.store.state = i.store.state.copy(
            localHashCache = listOf(
                cacheEntryFor(i, iRule.id, "a.txt", 5L, 500L, sha("old")),
            ),
        )
        val restoreRun = sync(i)
        assertEquals(1, restoreRun.errors)
        assertArrayEquals("LOCAL".toByteArray(), iNode.content)
        assertArrayEquals("REMOTE!".toByteArray(), i.remote.files["sync/a.txt"])
        assertTrue(i.store.state.logs.last().message.contains("local file changed during download"))
    }

    @Test
    fun keepRemoteConflictResolutionCleansLocalHashCache() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray())
        val rec = f.record(
            rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3,
            localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec), settings = cacheOn)
        f.store.state = f.store.state.copy(
            localHashCache = listOf(
                cacheEntryFor(f, rule.id, "c.txt", node.size, node.lastModified, sha("abc")),
            ),
        )
        assertTrue(
            runBlocking {
                f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE)
            }.isSuccess,
        )
        assertTrue(f.store.state.localHashCache.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.fs.children(root).none { it.name == "c.txt" })
    }

    @Test
    fun mediaStoreDedupeReusesUploadedAndCachedHashes() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES
        val root = f.fs.addTree("primary:Media")
        f.fs.roots[source.treeUri] = root
        f.fs.addFile(root, "b.jpg", "same".toByteArray(), modified = 100L)
        f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 100L)
        f.fs.addFile(root, "c.jpg", "other".toByteArray(), modified = 100L)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        f.setState(listOf(rule), settings = cacheOn)
        val s1 = sync(f)
        assertEquals(0, s1.errors)
        assertEquals(2, s1.uploaded)
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertFalse(f.remote.files.containsKey("camera/b.jpg"))
        assertTrue(s1.messages.any { it.contains("skipped 1 duplicate media file") })
        assertEquals(sha("same"), cacheEntry(f, "a.jpg")!!.hash)
        assertEquals(sha("same"), cacheEntry(f, "b.jpg")!!.hash)
        assertEquals(sha("other"), cacheEntry(f, "c.jpg")!!.hash)
        val readsAfterFirst = f.fs.openInputCallCount
        val s2 = sync(f)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
        assertEquals("media dedupe second run must reuse cached hashes", readsAfterFirst, f.fs.openInputCallCount)
    }

    // ---- Store persistence / atomicity / invalidation ------------------------

    private class StoreFixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-store-hash").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(dir, "webdav_sync_hash_test.preferences_pb") },
        )
        val store = Store(dataStore, true)
        val cacheKey = stringPreferencesKey("local_hash_cache_json")

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun profile(id: String = "p1", baseUrl: String = "https://dav.example.com/dav") =
        ServerProfile(id, "Home $id", baseUrl, "me", "pw")

    private fun rule(
        id: String = "r1",
        profileId: String = "p1",
        tree: String = "content://tree/primary%3ATest",
        remotePath: String = "sync",
    ) = com.webdavsync.data.FolderRule(
        id = id, profileId = profileId, name = "Rule $id", localTreeUri = tree,
        localLabel = "Test", remotePath = remotePath,
    )

    private fun entry(
        ruleId: String,
        path: String,
        scope: String,
        hash: String = sha("abc"),
        updatedAt: Long = 1L,
    ) = LocalHashCacheEntry(
        ruleId = ruleId, relativePath = path, scope = scope,
        fileSize = 3L, lastModifiedMs = 500L, hash = hash,
        algorithm = LocalHashCache.ALGORITHM, updatedAtEpochMs = updatedAt,
    )

    @Test
    fun storePersistsAtomicMergesValidatesScopeBacksUpCorruptAndClearsOnlyCache() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1")
            val r2 = rule("r2", "p1", remotePath = "other")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSettings(cacheOn)
            val s1 = LocalHashCache.scopeFor(r1, p1)
            val s2 = LocalHashCache.scopeFor(r2, p1)
            assertTrue(
                f.store.updateLocalHashCache("r1", s1, listOf(entry("r1", "a.txt", s1)), emptySet()),
            )
            assertTrue(
                f.store.updateLocalHashCache("r2", s2, listOf(entry("r2", "b.txt", s2)), emptySet()),
            )
            // Concurrent batches merge atomically without clobbering other rules.
            (0 until 10).map { i ->
                async(Dispatchers.IO) {
                    f.store.updateLocalHashCache(
                        "r1", s1, listOf(entry("r1", "f$i.txt", s1, updatedAt = i.toLong())), emptySet(),
                    )
                }
            }.awaitAll()
            var state = f.store.load()
            assertEquals(12, state.localHashCache.size)
            assertEquals(11, state.localHashCache.count { it.ruleId == "r1" })

            // Scope mismatch / wrong rule / disabled / deleted reject writes.
            assertFalse(f.store.updateLocalHashCache("r1", LocalHashCache.testScope("bad"), listOf(entry("r1", "x.txt", LocalHashCache.testScope("bad"))), emptySet()))
            assertFalse(f.store.updateLocalHashCache("r1", s1, listOf(entry("r2", "evil.txt", s2)), emptySet()))
            assertFalse(f.store.updateLocalHashCache("missing", s1, listOf(entry("missing", "x.txt", s1)), emptySet()))

            // Path removal keeps other rules intact.
            f.store.removeLocalHashCachePaths("r1", setOf("a.txt"))
            state = f.store.load()
            assertTrue(state.localHashCache.none { it.ruleId == "r1" && it.relativePath == "a.txt" })
            assertTrue(state.localHashCache.any { it.ruleId == "r2" && it.relativePath == "b.txt" })

            // Corrupt cache decodes empty with corrupt key and is backed up before clear.
            f.dataStore.edit { prefs -> prefs[f.cacheKey] = "{bad-cache" }
            val corrupt = f.store.load()
            assertTrue("local hash cache" in corrupt.corruptKeys)
            assertTrue(corrupt.localHashCache.isEmpty())
            f.store.clearLocalHashCache()
            val clearBackup = f.store.corruptBackup("local hash cache")
            assertEquals("{bad-cache", clearBackup)
            val cleared = f.store.load()
            assertTrue(cleared.localHashCache.isEmpty())
            assertTrue(cleared.corruptKeys.isEmpty())
            assertTrue(cleared.rules.isNotEmpty())
            assertTrue(cleared.settings.localHashCacheEnabled)
            // preserveCorruptBackups knows the new key too.
            f.dataStore.edit { prefs -> prefs[f.cacheKey] = "[bad-again" }
            f.store.preserveCorruptBackups()
            assertTrue("local hash cache" in f.store.load().corruptKeys)
            assertEquals("{bad-cache", f.store.corruptBackup("local hash cache"))
        }
    }

    @Test
    fun storeClearsCacheForAffectedRulesProfileChangesAndConfigImport() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val p2 = profile("p2", "https://two.example.com/dav")
            var r1 = rule("r1", "p1")
            var r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1, p2))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSettings(cacheOn)
            fun scope(r: com.webdavsync.data.FolderRule, p: ServerProfile) = LocalHashCache.scopeFor(r, p)
            suspend fun seedAll() {
                f.store.clearLocalHashCache()
                assertTrue(f.store.updateLocalHashCache("r1", scope(r1, p1), listOf(entry("r1", "a.txt", scope(r1, p1))), emptySet()))
                assertTrue(f.store.updateLocalHashCache("r2", scope(r2, p2), listOf(entry("r2", "b.txt", scope(r2, p2))), emptySet()))
            }
            suspend fun paths(ruleId: String): List<String> =
                f.store.load().localHashCache.filter { it.ruleId == ruleId }.map { it.relativePath }

            seedAll()
            // Non-identity rule rename keeps cache for both rules.
            r1 = r1.copy(name = "Renamed")
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1 else it }) to synced
            }
            assertEquals(listOf("a.txt"), paths("r1"))
            assertEquals(listOf("b.txt"), paths("r2"))

            // Disabling a rule clears only that rule's cache.
            val disabled = r1.copy(enabled = false)
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") disabled else it }) to synced
            }
            assertTrue(paths("r1").isEmpty())
            assertEquals(listOf("b.txt"), paths("r2"))
            // Disabled rule rejects direct cache updates.
            assertFalse(f.store.updateLocalHashCache("r1", scope(disabled, p1), listOf(entry("r1", "a.txt", scope(disabled, p1))), emptySet()))

            // Re-enable + reseed, then identity/remote path change clears cache.
            r1 = disabled.copy(enabled = true)
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1 else it }) to synced
            }
            assertTrue(f.store.updateLocalHashCache("r1", scope(r1, p1), listOf(entry("r1", "a.txt", scope(r1, p1))), emptySet()))
            r1 = r1.copy(remotePath = "changed")
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1 else it }) to synced
            }
            assertTrue(paths("r1").isEmpty())
            assertEquals(listOf("b.txt"), paths("r2"))

            // Profile account change clears rules on that profile even without record clear.
            f.store.saveProfile(p2.copy(baseUrl = "https://changed.example.com/dav"), clearRecordsForProfile = false)
            assertTrue(paths("r2").isEmpty())
            val p2Changed = p2.copy(baseUrl = "https://changed.example.com/dav")
            assertTrue(f.store.updateLocalHashCache("r2", scope(r2, p2Changed), listOf(entry("r2", "b.txt", scope(r2, p2Changed))), emptySet()))
            // Removing a profile clears its rules' cache.
            f.store.updateProfiles { profiles -> profiles.filterNot { it.id == "p2" } }
            assertTrue(paths("r2").isEmpty())

            // Configuration import (REPLACE/MERGE through Store) clears all cache atomically.
            f.store.saveRules(listOf(r1))
            assertTrue(f.store.updateLocalHashCache("r1", scope(r1, p1), listOf(entry("r1", "a.txt", scope(r1, p1))), emptySet()))
            f.store.appendLog(f.store.newLog("keep", "me", success = true))
            f.store.applyConfigImport { fresh: ConfigState ->
                fresh.copy(settings = fresh.settings.copy(scheduleHours = 1)) to "ok"
            }
            val imported = f.store.load()
            assertTrue("config import must clear local hash cache", imported.localHashCache.isEmpty())
            assertEquals(1, imported.logs.size)
            assertEquals("keep", imported.logs.single().title)
            assertEquals(1, imported.settings.scheduleHours)
            assertTrue(imported.settings.localHashCacheEnabled)
        }
    }

    @Test
    fun storeRejectsScopeMismatchDisabledLateWritesAndBacksUpCorruptOnUpdateRemove() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSettings(cacheOn)
            val scope = LocalHashCache.scopeFor(r1, p1)
            assertTrue(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "a.txt", scope, hash = sha("good"))), emptySet(),
                ),
            )
            // Mismatched-scope entries cannot overwrite/evict a valid entry,
            // even when mixed in the same batch as valid scope entries.
            val wrongScope = LocalHashCache.testScope("evil-scope")
            assertFalse(
                f.store.updateLocalHashCache(
                    "r1", scope,
                    listOf(
                        entry("r1", "a.txt", wrongScope, hash = sha("evil"), updatedAt = 99L),
                    ),
                    emptySet(),
                ),
            )
            var state = f.store.load()
            assertEquals(sha("good"), state.localHashCache.single().hash)
            assertTrue(
                f.store.updateLocalHashCache(
                    "r1", scope,
                    listOf(
                        entry("r1", "b.txt", scope, updatedAt = 2L),
                        entry("r1", "a.txt", wrongScope, hash = sha("evil"), updatedAt = 99L),
                    ),
                    emptySet(),
                ),
            )
            state = f.store.load()
            assertEquals(setOf("a.txt", "b.txt"), state.localHashCache.map { it.relativePath }.toSet())
            assertEquals(sha("good"), state.localHashCache.single { it.relativePath == "a.txt" }.hash)
            assertTrue(state.localHashCache.all { it.scope == scope })

            // Mid-run/settings-disabled rejection leaves cache untouched.
            f.store.saveSettings(AppSettings(localHashCacheEnabled = false))
            assertFalse(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "c.txt", scope)), emptySet(),
                ),
            )
            state = f.store.load()
            assertTrue(state.localHashCache.none { it.relativePath == "c.txt" })
            f.store.saveSettings(cacheOn)

            // Corrupt raw cache is backed up before update replacement.
            f.dataStore.edit { prefs -> prefs[f.cacheKey] = "{bad-update" }
            assertTrue(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "c.txt", scope)), emptySet(),
                ),
            )
            assertEquals("{bad-update", f.store.corruptBackup("local hash cache"))
            state = f.store.load()
            assertEquals(listOf("c.txt"), state.localHashCache.map { it.relativePath })
            assertTrue(state.corruptKeys.isEmpty())

            // Corrupt raw cache is also backed up before remove.
            f.dataStore.edit { prefs -> prefs[f.cacheKey] = "{bad-remove" }
            f.store.removeLocalHashCachePaths("r1", setOf("c.txt"))
            assertEquals("{bad-remove", f.store.corruptBackup("local hash cache"))
            assertTrue(f.store.load().localHashCache.isEmpty())

            // Direct rule deletion clears cache and rejects late writes.
            assertTrue(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "a.txt", scope)), emptySet(),
                ),
            )
            f.store.updateRulesAndSynced { rules, synced, _ ->
                rules.filterNot { it.id == "r1" } to synced
            }
            assertTrue(f.store.load().localHashCache.isEmpty())
            assertFalse(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "a.txt", scope)), emptySet(),
                ),
            )

            // Scope-bound write upgrades/purges legacy/mismatched-scope entries
            // for that rule while preserving valid entries.
            f.store.saveRules(listOf(r1))
            val legacyScope = LocalHashCache.testScope("legacy-v1")
            f.store.saveLocalHashCache(
                listOf(
                    entry("r1", "legacy.txt", legacyScope),
                    entry("r1", "keep.txt", scope),
                ),
            )
            assertTrue(
                f.store.updateLocalHashCache(
                    "r1", scope, listOf(entry("r1", "new.txt", scope)), emptySet(),
                ),
            )
            val upgraded = f.store.load().localHashCache
            assertTrue(upgraded.none { it.relativePath == "legacy.txt" })
            assertEquals(setOf("keep.txt", "new.txt"), upgraded.map { it.relativePath }.toSet())
            assertTrue(upgraded.all { it.scope == scope })
        }
    }

    @Test
    fun storeTrimmedDecodedCacheMatchesPersistedBlobAcross50kByteCapAndRestart() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p1", remotePath = "sync2")
            val r3 = rule("r3", "p1", remotePath = "sync3")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2, r3))
            f.store.saveSettings(cacheOn)
            val hash = sha("shared")
            fun ruleScope(r: com.webdavsync.data.FolderRule) = LocalHashCache.scopeFor(r, p1)
            fun batch(r: com.webdavsync.data.FolderRule) = (0 until LocalHashCache.MAX_ENTRIES_PER_RULE).map { i ->
                LocalHashCacheEntry(
                    ruleId = r.id,
                    relativePath = "f-$i.txt",
                    scope = ruleScope(r),
                    fileSize = 3L,
                    lastModifiedMs = 500L,
                    hash = hash,
                    algorithm = LocalHashCache.ALGORITHM,
                    updatedAtEpochMs = i.toLong(),
                )
            }
            // 3 rules x 20k entries = 60k attempted -> total 50k cap then 8 MiB
            // UTF-8 byte trimming still drops oldest entries.
            for (r in listOf(r1, r2, r3)) {
                assertTrue(f.store.updateLocalHashCache(r.id, ruleScope(r), batch(r), emptySet()))
            }
            var state = f.store.load()
            val raw = f.dataStore.data.first()[f.cacheKey]!!
            assertTrue(raw.toByteArray(Charsets.UTF_8).size <= LocalHashCache.MAX_SERIALIZED_BYTES)
            val persisted = StateCodec.decodeLocalHashCache(raw)
            assertTrue(persisted.ok)
            assertTrue("byte/total caps must trim below 50k", state.localHashCache.size < LocalHashCache.MAX_ENTRIES)
            assertTrue(state.localHashCache.isNotEmpty())
            assertEquals("in-memory cache must match persisted decoded blob", persisted.value, state.localHashCache)

            // A following merge keeps memory identical to the persisted trimmed set.
            val extra = LocalHashCache.entryFor(
                "r1", ruleScope(r1), "new.txt", 3L, 500L, hash, 99_999L,
            )!!
            assertTrue(f.store.updateLocalHashCache("r1", ruleScope(r1), listOf(extra), emptySet()))
            state = f.store.load()
            val raw2 = f.dataStore.data.first()[f.cacheKey]!!
            assertTrue(raw2.toByteArray(Charsets.UTF_8).size <= LocalHashCache.MAX_SERIALIZED_BYTES)
            val persisted2 = StateCodec.decodeLocalHashCache(raw2)
            assertTrue(persisted2.ok)
            assertEquals(persisted2.value, state.localHashCache)
            assertTrue(state.localHashCache.any { it.ruleId == "r1" && it.relativePath == "new.txt" })

            // Cold Store instance (decoded-cache restart) returns the same bounded set.
            val restarted = Store(f.dataStore, true)
            val restartedState = restarted.load()
            assertEquals(persisted2.value, restartedState.localHashCache)
            assertEquals(state.localHashCache, restartedState.localHashCache)
        }
    }

    @Test
    fun productionConfigImportMergeAndReplaceClearsCacheAtomically() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSettings(cacheOn)
            val scope = LocalHashCache.scopeFor(r1, p1)
            suspend fun seed(): Boolean = f.store.updateLocalHashCache(
                "r1", scope, listOf(entry("r1", "a.txt", scope)), emptySet(),
            )
            assertTrue(seed())
            val importedState = ConfigState(
                profiles = listOf(p1),
                rules = listOf(r1),
                settings = cacheOn.copy(scheduleHours = 5),
                syncedFiles = emptyList(),
            )
            val pass = "correct horse battery staple"
            val archive = ConfigArchive.export(
                importedState, pass,
                createdAtEpochMs = 1_700_000_000_000L,
                appVersion = "0.8.0",
            )
            val opened = ConfigArchive.openArchive(archive, pass)

            // Production REPLACE path inside the Store transaction.
            f.store.applyConfigImport { fresh ->
                val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                    freshExisting = fresh,
                    opened = opened,
                    options = ImportOptions(mode = ImportMode.REPLACE),
                    preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                )
                applied.result.state to applied.result
            }
            var state = f.store.load()
            assertTrue("REPLACE import must clear hash cache", state.localHashCache.isEmpty())
            assertEquals(5, state.settings.scheduleHours)
            assertTrue(state.settings.localHashCacheEnabled)

            // Production MERGE/SKIP path also clears derived cache, preserves logs.
            assertTrue(seed())
            f.store.appendLog(f.store.newLog("keep", "me", success = true))
            f.store.applyConfigImport { fresh ->
                val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                    freshExisting = fresh,
                    opened = opened,
                    options = ImportOptions(
                        mode = ImportMode.MERGE,
                        conflictPolicy = MergeConflictPolicy.SKIP_EXISTING,
                    ),
                    preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                )
                applied.result.state to applied.result
            }
            state = f.store.load()
            assertTrue("MERGE import must clear hash cache", state.localHashCache.isEmpty())
            assertEquals(1, state.logs.size)
            assertEquals("keep", state.logs.single().title)
            assertEquals(5, state.settings.scheduleHours)
        }
    }
}
