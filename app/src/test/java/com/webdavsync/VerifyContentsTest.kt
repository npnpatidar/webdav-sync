package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.EncryptedNames
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Optional full content verification (step 4), fail-closed hash establishment
 * (step 5) and trash basename privacy under any encrypted rule (step 8).
 */
class VerifyContentsTest {

    private val day = 24L * 60 * 60 * 1000
    private val fixedNow = Instant.parse("2026-12-26T12:34:56Z").toEpochMilli()

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(value: String): String =
        ContentHash.sha256(ByteArrayInputStream(value.toByteArray()))

    private fun stamp(ms: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(ms))

    private fun encrypt(plain: String, passphrase: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain.toByteArray()), out, passphrase)
        return out.toByteArray()
    }

    private fun record(
        rule: com.webdavsync.data.FolderRule,
        path: String,
        localHash: String?,
        localSize: Long = 3L,
        localModified: Long = 500L,
        remoteSize: Long = 3L,
        remoteEtag: String? = "\"e1\"",
        remoteModified: Long = 500L,
    ) = SyncedFileRecord(
        localUri = "content://doc/$path",
        ruleId = rule.id,
        relativePath = path,
        syncedAtEpochMs = 1_000L,
        direction = "UPLOAD",
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        remoteEtag = remoteEtag,
        remoteModified = remoteModified,
        localHash = localHash,
    )

    // ---- Step 4: Planner -----------------------------------------------------

    @Test
    fun plannerVerifyContentsDetectsSameSizeSameMtimeEditInAllModes() {
        val local = LocalEntry("a.txt", 3L, 500L, contentHash = sha("NEW"))
        val remote = RemoteEntry("a.txt", 3L, 500L, etag = "\"e1\"")
        val rec = record(
            com.webdavsync.data.FolderRule(
                id = "r1", profileId = "p1", name = "R", localTreeUri = "content://tree/x",
                localLabel = "X", remotePath = "sync",
            ),
            "a.txt", localHash = sha("OLD"),
        )
        val records = mapOf("a.txt" to rec)

        for (mode in listOf(SyncMode.TWO_WAY, SyncMode.UPLOAD_ONLY, SyncMode.DOWNLOAD_ONLY)) {
            val plan = Planner.plan(
                mode = mode, locals = listOf(local), remotes = listOf(remote),
                includeExtensions = emptyList(), excludeExtensions = emptyList(),
                syncedRecords = records, propagateEdits = true, verifyContents = true,
            )
            assertTrue(plan.replaceDownloads.isEmpty())
            assertTrue(plan.deleteLocals.isEmpty())
            assertTrue(plan.deleteRemotes.isEmpty())
            if (mode == SyncMode.DOWNLOAD_ONLY) {
                assertEquals(listOf("a.txt"), plan.conflicts)
                assertTrue(plan.replaceUploads.isEmpty())
            } else {
                assertEquals(listOf("a.txt"), plan.replaceUploads)
                assertTrue(plan.conflicts.isEmpty())
            }

            // Without opt-in verification the same-size/same-mtime edit is invisible.
            val off = Planner.plan(
                mode = mode, locals = listOf(local), remotes = listOf(remote),
                includeExtensions = emptyList(), excludeExtensions = emptyList(),
                syncedRecords = records, propagateEdits = true, verifyContents = false,
            )
            assertTrue("verifyContents=false must be a no-op for $mode", off == SyncPlan())
        }
    }

    @Test
    fun plannerVerifyContentsMatchesHashesAndFallsBackWhenEitherHashIsNull() {
        val rule = com.webdavsync.data.FolderRule(
            id = "r1", profileId = "p1", name = "R", localTreeUri = "content://tree/x",
            localLabel = "X", remotePath = "sync",
        )
        val remote = RemoteEntry("a.txt", 3L, 500L, etag = "\"e1\"")
        fun planFor(local: LocalEntry, localHash: String?): SyncPlan = Planner.plan(
            mode = SyncMode.TWO_WAY,
            locals = listOf(local),
            remotes = listOf(remote),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to record(rule, "a.txt", localHash)),
            propagateEdits = true,
            verifyContents = true,
        )

        assertEquals(SyncPlan(), planFor(LocalEntry("a.txt", 3L, 500L, sha("OLD")), sha("OLD")))
        assertEquals(SyncPlan(), planFor(LocalEntry("a.txt", 3L, 500L, sha("NEW")), null))
        assertEquals(SyncPlan(), planFor(LocalEntry("a.txt", 3L, 500L, null), sha("OLD")))
        assertEquals(SyncPlan(), planFor(LocalEntry("a.txt", 3L, 500L, null), null))
    }

    @Test
    fun plannerVerifyContentsCombinesWithRemoteChangeAndEtags() {
        val rule = com.webdavsync.data.FolderRule(
            id = "r1", profileId = "p1", name = "R", localTreeUri = "content://tree/x",
            localLabel = "X", remotePath = "sync",
        )
        val rec = record(rule, "a.txt", localHash = sha("OLD"))
        val local = LocalEntry("a.txt", 3L, 500L, sha("NEW"))

        // Both sides changed -> conflict, never a destructive replacement.
        val both = Planner.plan(
            mode = SyncMode.TWO_WAY, locals = listOf(local),
            remotes = listOf(RemoteEntry("a.txt", 3L, 500L, etag = "\"e2\"")),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true, verifyContents = true,
        )
        assertEquals(listOf("a.txt"), both.conflicts)
        assertTrue(both.replaceUploads.isEmpty() && both.replaceDownloads.isEmpty())

        // Remote-only same-size ETag change with matching local hash -> replace download.
        val remoteEdit = Planner.plan(
            mode = SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 3L, 500L, sha("OLD"))),
            remotes = listOf(RemoteEntry("a.txt", 3L, 500L, etag = "\"e2\"")),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true, verifyContents = true,
        )
        assertEquals(listOf("a.txt"), remoteEdit.replaceDownloads)
        assertTrue(remoteEdit.replaceUploads.isEmpty() && remoteEdit.conflicts.isEmpty())
    }

    // ---- Step 4: Engine ------------------------------------------------------

    @Test
    fun verifyContentsOnDetectsSameSizeSameMtimeLocalEditForTwoWayAndUploadOnly() {
        for (mode in listOf(SyncMode.TWO_WAY, SyncMode.UPLOAD_ONLY)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = mode, remotePath = "sync", propagateEdits = true, verifyContents = true)
            f.setState(listOf(rule))
            val node = f.fs.addFile(root, "a.txt", "OLD".toByteArray(), modified = 500L)
            f.remote.etags["sync/a.txt"] = "\"e1\""

            val s1 = sync(f.engine)
            assertEquals(1, s1.uploaded)
            assertEquals(0, s1.errors)
            assertEquals(sha("OLD"), f.store.state.syncedFiles.single().localHash)

            node.content = "NEW".toByteArray()
            node.modified = 500L // same size, same mtime
            f.remote.etags["sync/a.txt"] = "\"e1\""

            val s2 = sync(f.engine)
            assertEquals(0, s2.errors)
            assertEquals(0, s2.conflicts)
            assertEquals(1, s2.uploaded)
            assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
            assertEquals(sha("NEW"), f.store.state.syncedFiles.single().localHash)
            assertTrue(
                f.store.state.logs.last().message.contains("edit propagated to server a.txt"),
            )
        }
    }

    @Test
    fun verifyContentsOnSameSizeLocalEditIsConflictInDownloadOnly() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = sha("OLD"), remoteEtag = "\"e1\"")))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.uploaded)
        assertEquals("NEW", String(node.content))
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun verifyContentsOffRegressionDoesNotHashAllLocalFiles() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = false)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = sha("OLD"), remoteEtag = "\"e1\"")))

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.conflicts)
        assertEquals("NEW", String(node.content))
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals("off must not stream-hash local files", readsBefore, f.fs.openInputCallCount)
    }

    @Test
    fun verifyContentsOnStreamsEveryLocalFile() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val a = f.fs.addFile(root, "a.txt", "AAA".toByteArray(), modified = 500L)
        val b = f.fs.addFile(root, "b.txt", "BBB".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "AAA".toByteArray(), modified = 500L)
        f.remote.addFile("sync/b.txt", "BBB".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.etags["sync/b.txt"] = "\"e2\""
        f.setState(listOf(rule), listOf(
            f.record(rule, a, localHash = sha("AAA"), remoteEtag = "\"e1\""),
            f.record(rule, b, localHash = sha("BBB"), remoteEtag = "\"e2\""),
        ))

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.conflicts)
        assertEquals("exactly one pre-hash read per visible local file", 2, f.fs.openInputCallCount - readsBefore)
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])
        assertEquals(1, f.fs.openInputAttemptsByName["b.txt"])
    }

    @Test
    fun verifyContentsRequiresPropagateEditsNoPrehashNoBehaviorChange() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = false, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = sha("OLD"), remoteEtag = "\"e1\"")))

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.conflicts)
        assertEquals("verifyContents without propagateEdits must not pre-hash", readsBefore, f.fs.openInputCallCount)
        assertEquals("NEW", String(node.content))
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals(sha("OLD"), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun verifyContentsHashesOnlyVisibleLocalFilesAndDetectsVisibleEdit() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
            exclude = listOf("bin"),
        )
        val visible = f.fs.addFile(root, "a.txt", "OLD".toByteArray(), modified = 500L)
        f.fs.addFile(root, "skip.bin", "XYZ".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.addFile("sync/skip.bin", "XYZ".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, visible, localHash = sha("OLD"), remoteEtag = "\"e1\"")))

        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.uploaded)
        assertEquals(0, s1.downloaded)
        assertEquals(0, s1.conflicts)
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])
        assertNull("excluded local file must not be hashed", f.fs.openInputAttemptsByName["skip.bin"])
        assertTrue(f.store.state.syncedFiles.none { it.relativePath == "skip.bin" })

        visible.content = "NEW".toByteArray()
        visible.modified = 500L // same size + same mtime
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals(sha("NEW"), f.store.state.syncedFiles.single().localHash)
        assertEquals(3, f.fs.openInputAttemptsByName["a.txt"]) // two pre-hashes + upload body
        assertNull("excluded local file must still never be hashed", f.fs.openInputAttemptsByName["skip.bin"])
    }

    @Test
    fun verifyContentsOnHashReadFailureFallsBackToMetadataWithoutFalseOverwrite() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = sha("OLD"), remoteEtag = "\"e1\"")))
        f.fs.openInputPredicate = { it.name == "a.txt" }

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.conflicts)
        assertEquals("unreadable local file must be attempted once", 1, f.fs.openInputCallCount - readsBefore)
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals("NEW", String(node.content))
        assertEquals(sha("OLD"), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun verifyContentsOnLegacyNullHashFallsBackThenDetectsNextSameSizeEditAfterMigration() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = null, remoteEtag = "\"e1\"")))

        // Legacy null baseline: no false replaceUpload; migration snapshots the hash.
        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.uploaded)
        assertEquals(sha("OLD"), f.store.state.syncedFiles.single().localHash)

        // Next same-size/same-mtime edit is now detectable via the migrated hash.
        node.content = "NEW".toByteArray()
        node.modified = 500L
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals(sha("NEW"), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun legacyMigrationReusesPrecomputedHashWithoutSecondOpen() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = null, remoteEtag = "\"e1\"")))

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals("migration must reuse the verify pre-hash (one open total)", 1, f.fs.openInputCallCount - readsBefore)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun legacyMigrationUnreadableFileIsNotReopened() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.setState(listOf(rule), listOf(f.record(rule, node, localHash = null, remoteEtag = "\"e1\"")))
        f.fs.openInputPredicate = { it.name == "a.txt" }

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals("unreadable legacy file must not be opened twice", 1, f.fs.openInputCallCount - readsBefore)
        assertNull(f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun verifyContentsPreHashCancellationPropagatesAndReleasesLock() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, verifyContents = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)

        val run = async(start = CoroutineStart.LAZY) { f.engine.runAll() }
        f.fs.onOpenInput = { node -> if (node.name == "a.txt") run.cancel() }
        run.start()
        val thrown = runCatching { run.await() }.exceptionOrNull()
        assertTrue("cancellation must propagate out of the pre-hash loop", thrown is CancellationException)
        assertTrue(run.isCancelled)
        assertEquals("opened input streams must be closed on cancellation", 0, f.fs.unclosedInputCount())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.isEmpty())

        // The run mutex must be released so a later run still works.
        f.fs.onOpenInput = null
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
    }

    // ---- Step 4b: baseline records for already-matching pairs ----------------

    @Test
    fun ambiguousRecoveryFailureThenBaselineAndDetectsSameSizeEdits() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        // Run 1: server stored the object but the response was lost before a
        // digest of the offered body could be captured -> fail closed.
        f.remote.beforePut = { path ->
            f.remote.files[path] = "hello".toByteArray()
            f.remote.etags[path] = "\"e1\""
            f.remote.lastModified[path] = 500L
        }
        f.remote.failPut = { IOException("timeout") }
        val s1 = sync(f.engine)
        assertEquals(0, s1.uploaded)
        assertEquals(1, s1.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())

        // Run 2: both sides now exist with the same size and no record. A
        // baseline record must be established (reusing the verify pre-hash)
        // without any transfer.
        f.remote.failPut = null
        f.remote.beforePut = null
        val readsBefore = f.fs.openInputCallCount
        val s2 = sync(f.engine)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.conflicts)
        assertEquals("baseline must reuse the verify pre-hash", 1, f.fs.openInputCallCount - readsBefore)
        val baseline = f.store.state.syncedFiles.single()
        assertEquals("BASELINE", baseline.direction)
        assertEquals(sha("hello"), baseline.localHash)
        assertEquals(5L, baseline.localSize)
        assertEquals(500L, baseline.localModified)
        assertEquals(5L, baseline.remoteSize)
        assertEquals("\"e1\"", baseline.remoteEtag)
        assertEquals(500L, baseline.remoteModified)
        assertEquals(node.uri, baseline.localUri)

        // Run 3: same-size/same-mtime local edit plus remote ETag change must
        // be detected as a conflict, never silently overwritten.
        node.content = "world".toByteArray()
        node.modified = 500L
        f.remote.files["sync/a.txt"] = "HELLO".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        f.remote.lastModified["sync/a.txt"] = 500L
        val s3 = sync(f.engine)
        assertEquals(0, s3.errors)
        assertEquals(1, s3.conflicts)
        assertEquals(0, s3.uploaded)
        assertEquals(0, s3.downloaded)
        assertEquals("world", String(node.content))
        assertArrayEquals("HELLO".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
    }

    @Test
    fun createBothSameSizeCreatesBaselineRecordWithoutTransfer() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "xyz".toByteArray(), modified = 600L)
        f.remote.etags["sync/a.txt"] = "\"r1\""

        val readsBefore = f.fs.openInputCallCount
        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        assertEquals("one-time baseline hash", 1, f.fs.openInputCallCount - readsBefore)
        val baseline = f.store.state.syncedFiles.single()
        assertEquals("BASELINE", baseline.direction)
        assertEquals("a.txt", baseline.relativePath)
        assertEquals(node.uri, baseline.localUri)
        assertEquals(sha("abc"), baseline.localHash)
        assertEquals(3L, baseline.localSize)
        assertEquals(500L, baseline.localModified)
        assertEquals(3L, baseline.remoteSize)
        assertEquals("\"r1\"", baseline.remoteEtag)
        assertEquals(600L, baseline.remoteModified)
        assertFalse(baseline.tombstone)
        assertEquals("abc", String(node.content))
        assertArrayEquals("xyz".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun baselineSkipsExcludedConflictAndErrorPathsAndSkipsUnreadableBaseline() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, verifyContents = true,
            exclude = listOf("bin"),
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "good.txt", "ok".toByteArray(), modified = 500L)
        f.fs.addFile(root, "skip.bin", "abc".toByteArray(), modified = 500L)
        f.fs.addFile(root, "conflict.txt", "abc".toByteArray(), modified = 500L)
        f.fs.addFile(root, "error.txt", "err".toByteArray(), modified = 500L)
        f.fs.addFile(root, "unreadable.txt", "hid".toByteArray(), modified = 500L)
        f.remote.addFile("sync/good.txt", "OK".toByteArray(), modified = 500L)
        f.remote.addFile("sync/skip.bin", "xyz".toByteArray(), modified = 500L)
        f.remote.addFile("sync/conflict.txt", "0123456789".toByteArray(), modified = 500L)
        f.remote.addFile("sync/unreadable.txt", "HID".toByteArray(), modified = 500L)
        f.remote.etags["sync/good.txt"] = "\"g1\""
        f.fs.openInputPredicate = { it.name == "unreadable.txt" }
        f.remote.failPut = { path -> if (path.endsWith("error.txt")) IOException("network down") else null }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        val baseline = f.store.state.syncedFiles.single()
        assertEquals("good.txt", baseline.relativePath)
        assertEquals("BASELINE", baseline.direction)
        assertEquals(sha("ok"), baseline.localHash)
        assertNull("excluded path must not be baselined", f.store.state.syncedFiles.firstOrNull { it.relativePath == "skip.bin" })
        assertNull("conflict path must not be baselined", f.store.state.syncedFiles.firstOrNull { it.relativePath == "conflict.txt" })
        assertNull("failed upload path must not be baselined", f.store.state.syncedFiles.firstOrNull { it.relativePath == "error.txt" })
        assertNull("unreadable file must not be baselined", f.store.state.syncedFiles.firstOrNull { it.relativePath == "unreadable.txt" })
        assertNull("excluded file must not be hashed", f.fs.openInputAttemptsByName["skip.bin"])
    }

    // ---- Step 5: fail closed when localHash cannot be established -------------

    @Test
    fun downloadTempHashFailureAbortsWithoutPromotingOrPersistingPlainRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.fs.openInputPredicate = { it.name?.startsWith(".wds-part-") == true }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("cannot verify content hash of downloaded a.txt"))
        assertTrue("no target may be created", f.fs.children(root).none { it.isFile })
        assertTrue("temps must be cleaned up", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
    }

    @Test
    fun downloadTempHashFailureAbortsForEncryptedPlaintextTemp() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        f.remote.addFile("vault/a.txt.enc", encrypt("hello", pass))
        // Fail only the decrypted plaintext temp hash read, not the cipher temp read.
        f.fs.openInputPredicate = { node ->
            node.name?.startsWith(".wds-part-") == true && String(node.content) == "hello"
        }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("cannot verify content hash of downloaded a.txt"))
        assertTrue(f.fs.children(root).none { it.isFile })
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
    }

    @Test
    fun downloadTempHashFailureDuringReplaceKeepsOldLocalFileAndBackupUntouched() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "LOC".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 600L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        f.setState(listOf(rule), listOf(
            f.record(rule, node, localHash = sha("LOC"), remoteSize = 3L, remoteEtag = "\"e1\""),
        ))
        f.fs.openInputPredicate = { it.name?.startsWith(".wds-part-") == true }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertEquals("LOC", String(node.content))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
        assertEquals(sha("LOC"), f.store.state.syncedFiles.single().localHash)
        assertTrue(f.store.state.logs.single().message.contains("cannot verify content hash of downloaded a.txt"))
    }

    @Test
    fun ambiguousPutRecoverySucceedsWhenUploadedBodyHashWasCaptured() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        // Body is fully written (digest captured), but the response is lost and
        // the source then changes same-size+same-mtime. The recorded digest
        // must be the bytes offered to the PUT, with no post-PUT re-read.
        f.remote.failPutAfterBody = { path, bytes ->
            f.remote.files[path] = bytes
            node.content = "world".toByteArray()
            node.modified = 500L
            IOException("timeout")
        }

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
        assertFalse(f.store.state.syncedFiles.single().localHash == sha("world"))
        assertEquals("world", String(node.content))
        assertEquals(1, f.fs.openInputAttemptsByName["a.txt"])
        assertArrayEquals("hello".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun spooledEncryptedPutRecoveryUsesPrecomputedDigest() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        f.fs.addFile(root, "secret.txt", "hello".toByteArray(), modified = 500L)
        val cipher = encrypt("hello", pass)
        // Make the source unreadable after spooling, before the PUT fails
        // ambiguously: recovery must reuse the spooled digest (one read total).
        f.remote.beforePut = { path ->
            f.remote.files[path] = cipher
            f.fs.openInputPredicate = { it.name == "secret.txt" }
        }
        f.remote.failPut = { IOException("timeout") }

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
        assertEquals(1, f.fs.openInputAttemptsByName["secret.txt"])
        assertArrayEquals(cipher, f.remote.files["vault/secret.txt.enc"])
    }

    @Test
    fun paddedEncryptedUploadStoresPlaintextDigest() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "padded.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["vault/padded.txt.enc"] = "\"p1\""
        f.remote.lastModified["vault/padded.txt.enc"] = 500L

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
        val cipher = f.remote.files.getValue("vault/padded.txt.enc")
        val out = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(cipher), out, pass)
        assertEquals("hello", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun plainSpooledUploadStoresUploadedDigest() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "big.bin", "hello".toByteArray(), modified = 500L)
        node.sizeUnknown = true // plain uploads spool only when size is unknown

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val rec = f.store.state.syncedFiles.single()
        assertEquals(sha("hello"), rec.localHash)
        assertEquals(5L, rec.remoteSize)
        assertEquals(-1L, rec.localSize)
        assertArrayEquals("hello".toByteArray(), f.remote.files["sync/big.bin"])
    }

    @Test
    fun successfulDownloadRecordsPlaintextHash() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        f.remote.addFile("vault/a.txt.enc", encrypt("hello", pass))

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals("hello", String(f.fs.children(root).single { it.isFile }.let { (it as FakeLocalFs.Node).content }))
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
    }

    // ---- Step 8: hide trash basenames under any encrypted rule ----------------

    @Test
    fun encryptedFolderNamesOnlyHidesRemoteTrashBasenameAndRetentionSweepsIt() {
        assertHiddenTrashNameAndRetention(encryptFilenames = false, encryptFolderNames = true)
    }

    @Test
    fun contentOnlyEncryptionHidesRemoteTrashBasenameAndRetentionSweepsIt() {
        assertHiddenTrashNameAndRetention(encryptFilenames = false, encryptFolderNames = false)
    }

    private fun assertHiddenTrashNameAndRetention(encryptFilenames: Boolean, encryptFolderNames: Boolean) {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, passphrase = pass,
            encryptFilenames = encryptFilenames, encryptFolderNames = encryptFolderNames,
            propagateDeletions = true, allowMassDeletes = true, trashRetentionDays = 30,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret-report.txt", "top secret".toByteArray(), modified = 500L)

        assertEquals(1, sync(f.engine).uploaded)
        f.fs.delete(node)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        val dest = f.remote.moveCalls.single().to
        assertTrue("trash entry must be under vault/.wds-trash/: $dest", dest.startsWith("vault/.wds-trash/"))
        val name = dest.substringAfter("vault/.wds-trash/")
        assertTrue("must start with a valid UTC stamp: $name", name.startsWith("${stamp(f.now)}-"))
        assertFalse("must not leak plaintext basename: $name", name.contains("secret"))
        assertFalse("must not leak plaintext extension: $name", name.contains(".txt"))
        if (encryptFilenames) {
            assertTrue("must be an encrypted-name token: $name", name.startsWith("${stamp(f.now)}-${EncryptedNames.PREFIX}"))
            assertEquals(
                "secret-report.txt",
                EncryptedNames.decryptFileName(name.substringAfter("${stamp(f.now)}-"), testFileKey(pass)),
            )
        } else {
            assertTrue("expected <stamp>-<randomHex(8)>: $name", name.matches(Regex("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}")))
        }

        f.now += 40 * day
        val s3 = sync(f.engine)
        assertEquals(0, s3.errors)
        assertTrue("expired hidden trash entry must be swept", f.remote.files.keys.none { it.startsWith("vault/.wds-trash/") })
    }

    @Test
    fun randomHexTrashBranchRetriesWithCollisionSuffix() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, passphrase = pass,
            encryptFilenames = false,
            propagateDeletions = true, allowMassDeletes = true,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret.txt", "top secret".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        f.fs.delete(node)

        // MOVE always returns false to exercise the random-hex collision path.
        f.remote.moveResultOverride = false
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val names = f.remote.moveCalls.map { it.to.substringAfter("vault/.wds-trash/") }
        assertEquals(4, names.size)
        assertEquals("all retry names must be distinct", names.size, names.toSet().size)
        names.forEachIndexed { index, name ->
            val suffix = if (index == 0) "" else "-${index + 1}"
            assertTrue(
                "must have UTC stamp, random hex, and collision suffix $suffix: $name",
                name.matches(Regex("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}${Regex.escape(suffix)}")),
            )
            assertFalse(name.contains("secret") || name.contains(".txt"))
        }
    }

    @Test
    fun encryptedFilenamesTrashTokenAndCollisionSuffixAreUnchanged() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
            propagateDeletions = true, allowMassDeletes = true,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret.txt", "top secret".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        f.fs.delete(node)

        // MOVE always returns false to exercise the collision suffix path.
        f.remote.moveResultOverride = false
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val names = f.remote.moveCalls.map { it.to.substringAfter("vault/.wds-trash/") }
        assertEquals(4, names.size)
        names.forEachIndexed { index, name ->
            val suffix = if (index == 0) "" else "-${index + 1}"
            assertTrue("must have UTC stamp and collision suffix $suffix: $name", name.startsWith("${stamp(f.now)}-") && name.endsWith(suffix))
            val token = name.removePrefix("${stamp(f.now)}-").removeSuffix(suffix)
            assertTrue("must be an encrypted-name token: $token", token.startsWith(EncryptedNames.PREFIX))
            assertEquals("secret.txt", EncryptedNames.decryptFileName(token, testFileKey(pass)))
            assertFalse(name.contains("secret") || name.contains(".txt"))
        }
    }

    @Test
    fun plaintextRuleKeepsBasenameInRemoteTrash() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret.txt", "top secret".toByteArray(), modified = 500L)

        assertEquals(1, sync(f.engine).uploaded)
        f.fs.delete(node)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals("sync/.wds-trash/${stamp(f.now)}-secret.txt", f.remote.moveCalls.single().to)
        assertNull(f.remote.files["sync/secret.txt"])
    }
}
