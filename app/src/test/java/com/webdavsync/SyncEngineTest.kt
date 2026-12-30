package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.EngineDeps
import com.webdavsync.sync.FileFilter
import com.webdavsync.worker.WorkerDecision
import com.webdavsync.worker.WorkerGate
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.time.ZoneOffset

/**
 * End-to-end tests for SyncEngine's data path (uploads, downloads, expiry,
 * tombstones, record merging, rule edits mid-run, encryption) against an
 * in-memory SAF-like filesystem and WebDAV fake. Pure JVM, no Android.
 */
class SyncEngineTest {

    private val day = 24L * 60 * 60 * 1000

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    // ---- basic transfer modes ------------------------------------------------

    @Test
    fun uploadOnlyUploadsRecordsAndCachesEnsuredDirectories() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        f.setState(listOf(rule))
        val a = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "world!".toByteArray(), modified = 600L)

        val s = sync(f.engine)
        assertEquals(2, s.uploaded)
        assertEquals(0, s.errors)
        assertArrayEquals("hello".toByteArray(), f.remote.files["photos/a.txt"])
        assertArrayEquals("world!".toByteArray(), f.remote.files["photos/b.txt"])
        // The remote directory is ensured once per rule, not once per file.
        assertEquals(listOf("photos"), f.remote.ensuredCalls)

        val records = f.store.state.syncedFiles.associateBy { it.relativePath }
        assertEquals(2, records.size)
        val recA = records.getValue("a.txt")
        assertEquals(a.uri, recA.localUri)
        assertEquals("UPLOAD", recA.direction)
        assertEquals(5L, recA.localSize)
        assertEquals(500L, recA.localModified)
        assertEquals(5L, recA.remoteSize)
        assertFalse(recA.tombstone)
        assertEquals(rule.id, recA.ruleId)

        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)
        assertEquals(rule.id, log.ruleId)
        assertEquals("Sync: Rule", log.title)
    }

    @Test
    fun downloadOnlyDownloadsNestedFilesAndNeverCallsEnsureCollection() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        f.setState(listOf(rule))
        f.remote.addFile("docs/sub/b.txt", "abc".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertTrue("download-only rules must not MKCOL", f.remote.ensuredCalls.isEmpty())

        val sub = f.fs.allNodes.single { it.name == "sub" }
        assertTrue(sub.isDirectory)
        val b = f.fs.allNodes.single { it.name == "b.txt" }
        assertArrayEquals("abc".toByteArray(), b.content)
        val rec = f.store.state.syncedFiles.single()
        assertEquals("sub/b.txt", rec.relativePath)
        assertEquals("DOWNLOAD", rec.direction)
        assertEquals(3L, rec.localSize)
        assertEquals(3L, rec.remoteSize)
        assertEquals(b.uri, rec.localUri)
    }

    @Test
    fun twoWayUploadsAndDownloadsMissingFilesAndKeepsConflicts() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "12345".toByteArray(), modified = 500L) // same size as remote -> in sync
        f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L) // conflict with remote 10-byte copy
        f.remote.addFile("sync/a.txt", "12345".toByteArray())
        f.remote.addFile("sync/b.txt", "wxyz".toByteArray())
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.errors)
        assertArrayEquals("wxyz".toByteArray(), f.fs.allNodes.single { it.name == "b.txt" }.content)
        // Conflict: neither side overwritten.
        assertArrayEquals("abc".toByteArray(), f.fs.allNodes.single { it.name == "c.txt" }.content)
        assertArrayEquals("0123456789".toByteArray(), f.remote.files["sync/c.txt"])
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.CONFLICTS, log.outcome)
        assertFalse(log.success)
        assertEquals("Needs attention: Rule", log.title)
        assertTrue(log.message.contains("conflict"))
    }

    @Test
    fun uploadRejectedByCreateOnlyGuardKeepsTheOtherDevicesCopy() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "x.txt", "mine".toByteArray(), modified = 500L)
        f.remote.beforePut = { path -> f.remote.files[path] = "other device".toByteArray() }

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertArrayEquals("other device".toByteArray(), f.remote.files["sync/x.txt"])
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("412"))
    }

    @Test
    fun uploadHeadSizeMismatchFailsWithoutRecordingOrDeletingRemote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.headOverrides["sync/a.txt"] = HeadResult.Size(999L)

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        // The remote object is NOT deleted (it could be another device's copy).
        assertNotNull(f.remote.files["sync/a.txt"])
        assertTrue(f.store.state.logs.single().message.contains("upload verification failed"))
    }

    @Test
    fun uploadHeadUnsupportedAndEncodedAreTolerated() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "world".toByteArray(), modified = 500L)
        f.remote.headOverrides["sync/a.txt"] = HeadResult.Unsupported(405)
        f.remote.headOverrides["sync/b.txt"] = HeadResult.Encoded

        val s = sync(f.engine)
        assertEquals(2, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals(2, f.store.state.syncedFiles.size)
    }

    @Test
    fun uploadHeadFailureLike403FailsVerification() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.headOverrides["sync/a.txt"] = HeadResult.Failed(403, "HEAD sync/a.txt: forbidden (403)")

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("forbidden (403)"))
    }

    @Test
    fun unknownLocalSizeIsSpooledWithRealLengthAndRecordedUnknown() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "big.bin", "12345".toByteArray(), modified = 500L)
        node.sizeUnknown = true

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertArrayEquals("12345".toByteArray(), f.remote.files["sync/big.bin"])
        val rec = f.store.state.syncedFiles.single()
        assertEquals(5L, rec.remoteSize)
        assertEquals(-1L, rec.localSize) // unknown size is recorded as-is and never auto-deleted
    }

    @Test
    fun leadingAndTrailingWhitespaceInNamesIsPreservedBothWays() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, " a.txt", "aaa".toByteArray(), modified = 500L)
        f.remote.addFile("sync/ b.txt", "bbb".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertArrayEquals("aaa".toByteArray(), f.remote.files["sync/ a.txt"])
        assertArrayEquals("bbb".toByteArray(), f.fs.allNodes.single { it.name == " b.txt" }.content)

        // Second run: nothing left to do (names round-trip exactly).
        val s2 = sync(f.engine)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.conflicts)
    }

    // ---- expiry / tombstones ---------------------------------------------------

    @Test
    fun expiredDownloadIsDeletedTombstonedNotReDownloadedAndRefreshedOnRemoteChange() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7)
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())

        assertEquals(1, sync(f.engine).downloaded)
        val node = f.fs.allNodes.single { it.name == "a.txt" }
        assertTrue(node.exists())

        // 8 days later.
        f.now += 8 * day
        val s2 = sync(f.engine)
        assertEquals(1, s2.deletedExpired)
        assertEquals(0, s2.errors)
        assertFalse("local file must be deleted after deleteAfterDays", node.exists())
        assertArrayEquals("remote copy must be untouched", "hello".toByteArray(), f.remote.files["sync/a.txt"])
        val rec = f.store.state.syncedFiles.single()
        assertTrue(rec.tombstone)
        assertEquals(5L, rec.remoteSize)

        // Next run: tombstone suppresses re-download while remote is unchanged.
        val s3 = sync(f.engine)
        assertEquals(0, s3.downloaded)
        assertFalse(node.exists())

        // Another device replaces the remote file with a bigger version.
        f.remote.files["sync/a.txt"] = "new version!".toByteArray()
        val s4 = sync(f.engine)
        assertEquals(1, s4.downloaded)
        val fresh = f.fs.allNodes.last { it.name == "a.txt" && it.exists() }
        assertArrayEquals("new version!".toByteArray(), fresh.content)
        assertFalse(f.store.state.syncedFiles.single().tombstone)
    }

    @Test
    fun expiryKeptWhenRemoteCopyMissingAndUploadFailsThisRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        // Remote copy vanished; the re-upload fails (network down).
        f.remote.failPut = { IOException("network down") }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.deletedExpired)
        assertTrue("local file must be kept when this run failed", node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertTrue(f.store.state.logs.single().message.contains("not cleanly synced this run"))
    }

    @Test
    fun expiryKeptWhenFileIsInConflictThisRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "0123456789".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.deletedExpired)
        assertTrue(node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertEquals(LogOutcome.CONFLICTS, f.store.state.logs.single().outcome)
        assertTrue(f.store.state.logs.single().message.contains("not cleanly synced this run"))
    }

    @Test
    fun expiryKeptWhenRemoteIsNoLongerListed() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        // No remote file exists any more.

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue(node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertTrue(f.store.state.logs.single().message.contains("remote copy not confirmed"))
    }

    @Test
    fun expiryKeepsSameSizeEditAndDropsItsRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        node.modified = 600L // same size, edited locally

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue(node.exists())
        assertTrue("edited file's record is dropped", f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("kept edited file"))
    }

    @Test
    fun expiryKeepsFilesWhenProviderReportsNoMtime() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        node.reportedModified = 0L // provider does not report mtime

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue("unknown mtime must never cause auto-deletion", node.exists())
    }

    @Test
    fun expiryNeverDeletesADirectoryAtTheRecordsUri() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val dir = f.fs.addDir(root, "a.txt")
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val rec = f.record(rule, dir, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 0, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue("a directory must never be deleted as if it were the file", dir.exists())
        assertTrue(dir.isDirectory)
        assertTrue(f.store.state.logs.single().message.contains("not the expected file"))
    }

    @Test
    fun expiryStopsWhenTheRuleIsDisabledDuringTheRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        // User disables the rule while the run is listing the remote folder.
        f.remote.onList = { f.store.setRules(listOf(rule.copy(enabled = false))) }

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue(node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertTrue(f.store.state.logs.single().message.contains("expiry stopped"))
    }

    @Test
    fun expiryOtherRuleGuardUsesDocumentIdentityNotRelativePath() {
        val f = EngineFixture()
        val rootA = f.tree("primary:A")
        val rootB = f.tree("primary:B")
        val ruleA = f.rule(id = "rA", name = "A", treeId = "primary:A", remotePath = "backupA", deleteAfterDays = 7)
        val ruleB = f.rule(id = "rB", name = "B", treeId = "primary:B", remotePath = "backupB", deleteAfterDays = 0)
        val nodeA = f.fs.addFile(rootA, "IMG_0001.jpg", "aaaa".toByteArray(), modified = 500L)
        val nodeB = f.fs.addFile(rootB, "IMG_0001.jpg", "bbbb".toByteArray(), modified = 500L)
        f.remote.addFile("backupA/IMG_0001.jpg", "aaaa".toByteArray())
        f.remote.addFile("backupB/IMG_0001.jpg", "bbbb".toByteArray())
        val recA = f.record(ruleA, nodeA, syncedAt = f.now - 8 * day, remoteSize = 4, localSize = 4, localModified = 500L)
        val recB = f.record(ruleB, nodeB, syncedAt = f.now, remoteSize = 4, localSize = 4, localModified = 500L)
        f.setState(listOf(ruleA, ruleB), listOf(recA, recB))

        val s = sync(f.engine)
        assertEquals(1, s.deletedExpired)
        // Unrelated rules with the same filename must NOT block each other's expiry.
        assertFalse("A's expired file should be deleted", nodeA.exists())
        assertTrue("B's file is a different document and must be kept", nodeB.exists())
        val aRec = f.store.state.syncedFiles.single { it.ruleId == "rA" }
        assertTrue(aRec.tombstone)
    }

    @Test
    fun expiryBlockedWhenAnotherEnabledRuleStillNeedsTheSameDocument() {
        val f = EngineFixture()
        val root = f.tree()
        val ruleA = f.rule(id = "rA", name = "A", remotePath = "syncA", include = listOf("jpg"), deleteAfterDays = 7)
        val ruleB = f.rule(id = "rB", name = "B", remotePath = "syncB", include = listOf("jpg"), deleteAfterDays = 0)
        val node = f.fs.addFile(root, "a.jpg", "aaaa".toByteArray(), modified = 500L)
        f.remote.addFile("syncA/a.jpg", "aaaa".toByteArray())
        f.remote.addFile("syncB/a.jpg", "aaaa".toByteArray())
        val recA = f.record(ruleA, node, syncedAt = f.now - 8 * day, remoteSize = 4, localSize = 4, localModified = 500L)
        val recB = f.record(ruleB, node, syncedAt = f.now, remoteSize = 4, localSize = 4, localModified = 500L)
        f.setState(listOf(ruleA, ruleB), listOf(recA, recB))

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue("another enabled rule needs this document", node.exists())
        assertFalse(f.store.state.syncedFiles.single { it.ruleId == "rA" }.tombstone)

        // Once the other rule is disabled, expiry proceeds.
        f.store.setRules(listOf(ruleA, ruleB.copy(enabled = false)))
        val s2 = sync(f.engine)
        assertEquals(1, s2.deletedExpired)
        assertFalse(node.exists())
    }

    // ---- mid-run rule edits / concurrency --------------------------------------

    @Test
    fun ruleEditedMidRunDoesNotResurrectClearedRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        // While the upload is in flight the user edits the rule (UI clears records).
        f.remote.beforePut = {
            f.store.setRules(listOf(rule.copy(remotePath = "newsync")))
            f.store.setSynced(emptyList())
        }

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertTrue("records of a rule whose identity changed mid-run must not be saved", f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun ruleDeletedMidRunDoesNotLeaveZombieRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.beforePut = {
            f.store.setRules(emptyList())
            f.store.setSynced(emptyList())
        }

        sync(f.engine)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun multiRuleRunKeepsEveryRulesRecords() {
        val f = EngineFixture()
        val rootA = f.tree("primary:A")
        val rootB = f.tree("primary:B")
        val ruleA = f.rule(id = "rA", name = "A", treeId = "primary:A", remotePath = "ra")
        val ruleB = f.rule(id = "rB", name = "B", treeId = "primary:B", remotePath = "rb")
        f.fs.addFile(rootA, "a.txt", "111".toByteArray(), modified = 500L)
        f.fs.addFile(rootB, "b.txt", "222".toByteArray(), modified = 500L)
        f.fs.addFile(rootB, "c.txt", "333".toByteArray(), modified = 500L)
        f.setState(listOf(ruleA, ruleB))

        val s = sync(f.engine)
        assertEquals(3, s.uploaded)
        assertEquals(0, s.errors)
        val records = f.store.state.syncedFiles
        assertEquals(3, records.size)
        assertEquals(1, records.count { it.ruleId == "rA" })
        assertEquals(2, records.count { it.ruleId == "rB" })
        assertEquals(2, f.store.state.logs.count { it.outcome == LogOutcome.SUCCESS })
    }

    @Test
    fun staleRecordsNotMatchingCurrentFiltersArePruned() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", include = listOf("png"))
        val oldJpg = f.fs.addFile(root, "old.jpg", "jpg".toByteArray(), modified = 500L)
        f.fs.addFile(root, "new.png", "png".toByteArray(), modified = 500L)
        val stale = f.record(rule, oldJpg, syncedAt = f.now, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(stale))

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        val records = f.store.state.syncedFiles
        assertEquals(listOf("new.png"), records.map { it.relativePath })
    }

    @Test
    fun earlyReturnFailuresAreLoggedWithRuleId() {
        val f = EngineFixture()
        val rule = f.rule(profileId = "missing-profile")
        f.store.state = AppState(profiles = emptyList(), rules = listOf(rule))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertEquals(rule.id, log.ruleId)
        assertTrue(log.message.contains("server profile is missing"))
    }

    @Test
    fun unreadableStoredSecretsAreReportedClearly() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(remotePath = "sync")
        f.setState(listOf(rule))
        f.secrets.unreadable += f.profile.encryptedPassword

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("cannot be read on this device"))
        assertTrue(msg.contains("re-enter the password"))
    }

    @Test
    fun unreadableStoredPassphraseIsReportedClearly() {
        val f = EngineFixture()
        f.tree()
        val pass = "correct horse battery staple"
        val rule = f.rule(remotePath = "sync", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        f.secrets.unreadable += pass

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("passphrase cannot be read"))
        assertTrue(msg.contains("re-enter the passphrase"))
    }

    @Test
    fun concurrentRunAllIsSkippedAsBusy() = runBlocking {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.remote.beforeGet = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }

        val first = async(Dispatchers.Default) { f.engine.runAll() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = f.engine.runAll()
        assertTrue("a concurrent run must be skipped", second.skippedBusy)
        assertTrue(second.messages.single().contains("already running"))
        release.countDown()
        val summary = first.await()
        assertEquals(1, summary.downloaded)
        assertFalse(summary.skippedBusy)
    }

    // ---- encryption -------------------------------------------------------------

    private fun encrypt(plain: ByteArray, passphrase: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), out, passphrase)
        return out.toByteArray()
    }

    private fun decrypt(cipher: ByteArray, passphrase: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(cipher), out, passphrase)
        return out.toByteArray()
    }

    @Test
    fun encryptedUploadCanBeDecryptedAndDownloadedByAnotherDevice() {
        val pass = "correct horse battery staple"
        val plain = ByteArray(1000) { (it % 251).toByte() }
        // Device A uploads.
        val a = EngineFixture()
        val rootA = a.tree()
        val ruleA = a.rule(id = "rA", mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        a.setState(listOf(ruleA))
        a.fs.addFile(rootA, "secret.txt", plain, modified = 500L)

        val sA = sync(a.engine)
        assertEquals(1, sA.uploaded)
        val cipher = a.remote.files["vault/secret.txt.enc"]!!
        assertFalse(cipher.contentEquals(plain))
        assertArrayEquals(plain, decrypt(cipher, pass))
        assertEquals(FileCrypto.encryptedSize(plain.size.toLong()), cipher.size.toLong())
        assertEquals(cipher.size.toLong(), a.store.state.syncedFiles.single().remoteSize)

        // Device B (fresh empty local folder) downloads the same rule.
        val b = EngineFixture(remote = a.remote)
        val rootB = b.tree("primary:DeviceB")
        val ruleB = b.rule(id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        b.store.state = AppState(profiles = listOf(b.profile), rules = listOf(ruleB))
        val sB = sync(b.engine)
        assertEquals(1, sB.downloaded)
        assertEquals(0, sB.errors)
        val downloaded = b.fs.allNodes.single { it.name == "secret.txt" }
        assertArrayEquals(plain, downloaded.content)
        assertEquals(cipher.size.toLong(), b.store.state.syncedFiles.single().remoteSize)
        assertTrue(b.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        assertTrue(rootB.exists())
    }

    @Test
    fun encryptedRuleIgnoresPlaintextRemoteFilesAndReportsIt() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        f.remote.addFile("vault/plain.txt", "not encrypted".toByteArray())
        f.remote.addFile("vault/real.txt.enc", encrypt("hello".toByteArray(), pass))

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertArrayEquals("hello".toByteArray(), f.fs.allNodes.single { it.name == "real.txt" }.content)
        assertNull(f.fs.allNodes.firstOrNull { it.name == "plain.txt" })
        assertTrue(f.store.state.logs.single().message.contains("ignored 1 remote file(s) without .enc"))
    }

    @Test
    fun wrongPassphraseDownloadFailsAndLeavesNoTargetOrTempBehind() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = "correct horse battery staple")
        f.setState(listOf(rule))
        f.remote.addFile("vault/x.txt.enc", encrypt("secret".toByteArray(), "another long passphrase"))

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue("no file may appear under the real or temp name", f.fs.children(root).isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("download x.txt failed"))
    }

    // ---- download safety -----------------------------------------------------------

    @Test
    fun downloadSizeMismatchFailsWithoutCreatingTargetOrTemp() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "1234567890".toByteArray())
        f.remote.listedSizes["sync/a.txt"] = 5L // listing lies / file changed mid-transfer

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("size mismatch"))
    }

    @Test
    fun downloadTargetRaceAbortsKeepingTheExistingFile() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "remote-data".toByteArray())
        f.remote.beforeGet = { path ->
            if (path == "sync/a.txt") f.fs.addFile(root, "a.txt", "my local edit".toByteArray(), modified = 700L)
        }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        val existing = f.fs.allNodes.single { it.name == "a.txt" }
        assertArrayEquals("somebody else's file must be kept", "my local edit".toByteArray(), existing.content)
        assertTrue("temp file must be removed", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("target appeared during download"))
    }

    @Test
    fun downloadFallsBackToCopyWhenProviderCannotRename() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        val node = f.fs.allNodes.single { it.name == "a.txt" }
        assertArrayEquals("hello".toByteArray(), node.content)
        assertEquals(node.uri, f.store.state.syncedFiles.single().localUri)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
    }

    @Test
    fun providerAutoRenamedDirectoryAbortsSafelyInsteadOfMisplacingFiles() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.autoRenameOnClash = true
        val blocker = f.fs.addFile(root, "photos", "i am a file".toByteArray(), modified = 500L)
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/photos/x.txt", "hi".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.logs.single().message.contains("Cannot create local folder 'photos'"))
        assertArrayEquals("the blocking file must be untouched", "i am a file".toByteArray(), blocker.content)
        assertTrue("no file may land in an auto-renamed folder", f.fs.allNodes.none { it.name == "x.txt" })
        assertTrue(f.fs.allNodes.none { it.name == "photos (1)" && it.exists() })
    }

    @Test
    fun staleHiddenTempFilesAreSweptButFreshOnesAreKept() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = 5_000_000_000L
        val oldTemp = f.fs.addFile(root, ".wds-part-old", "x".toByteArray(), modified = f.now - 2 * 60 * 60 * 1000)
        val freshTemp = f.fs.addFile(root, ".wds-part-fresh", "y".toByteArray(), modified = f.now)
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertFalse("stale temp file should be swept", oldTemp.exists())
        assertTrue("fresh temp file must be kept", freshTemp.exists())
        assertTrue(f.remote.files.isEmpty())
    }

    // ---- discovery ---------------------------------------------------------------

    @Test
    fun remoteListingFailureAbortsTheRule() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.failList = { dir -> if (dir == "sync") IOException("boom") else null }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.logs.single().message.contains("boom"))
    }

    @Test
    fun downloadsIntoTwoSiblingNestedDirectoriesReuseTheCachedAncestor() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/docs/2025/a.txt", "aaa".toByteArray())
        f.remote.addFile("sync/docs/2026/b.txt", "bbb".toByteArray())

        val s = sync(f.engine)
        assertEquals(2, s.downloaded)
        assertEquals(0, s.errors)
        val dirs = f.fs.allNodes.filter { it.isDirectory }.map { it.name }
        assertEquals(1, dirs.count { it == "docs" })
        assertEquals(1, dirs.count { it == "2025" })
        assertEquals(1, dirs.count { it == "2026" })
        // Second run sees everything in sync (no duplicate docs/docs tree).
        val s2 = sync(f.engine)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.errors)
        assertTrue(f.fs.allNodes.none { it.name == "docs" && it.parent?.name == "docs" })
    }

    @Test
    fun encryptedFileEditedDuringSpooledUploadIsRejectedAndNotRecorded() {
        val f = EngineFixture()
        val root = f.tree()
        val pass = "correct horse battery staple"
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret.txt", "original".toByteArray(), modified = 500L)
        // Edit in place (same size, new mtime) after the ciphertext was spooled
        // but before the post-upload stat.
        f.remote.beforePut = {
            node.content = "modified".toByteArray()
            node.modified = 900L
        }

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("changed during upload"))
    }

    @Test
    fun listedDownloadSizeAboveAbsoluteLimitIsRejectedBeforeGet() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/huge.bin", "tiny".toByteArray())
        f.remote.listedSizes["sync/huge.bin"] = Long.MAX_VALUE
        var getCalled = false
        f.remote.beforeGet = { getCalled = true }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertFalse("must reject before downloading", getCalled)
        assertTrue(f.store.state.logs.single().message.contains("8 GiB download limit"))
        assertTrue(f.fs.children(root).isEmpty())
    }

    @Test
    fun profileAccountChangedMidRunDoesNotResurrectOrRecordForOldServer() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.beforePut = {
            f.store.state = f.store.state.copy(
                profiles = listOf(f.profile.copy(baseUrl = "https://other.example.com/dav")),
                syncedFiles = emptyList(),
            )
        }

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertTrue("records for the old account must not be written", f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun expiryStopsWhenTheServerAccountChangesMidRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - 8 * day, remoteSize = 5, localSize = 5, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.remote.onList = {
            f.store.state = f.store.state.copy(
                profiles = listOf(f.profile.copy(username = "other-user")),
            )
        }

        val s = sync(f.engine)
        assertEquals(0, s.deletedExpired)
        assertTrue("local file must be kept when the account changed mid-run", node.exists())
        assertTrue(f.store.state.logs.single().message.contains("expiry stopped"))
    }

    @Test
    fun encryptedFilenamesHideBaseNamesAndDecryptOnAnotherDevice() {
        val pass = "correct horse battery staple"
        val plain = "top secret".toByteArray()
        val a = EngineFixture()
        val rootA = a.tree()
        val ruleA = a.rule(
            id = "rA", mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
        )
        a.setState(listOf(ruleA))
        a.fs.addFile(rootA, "secret.txt", plain, modified = 500L)

        val sA = sync(a.engine)
        assertEquals(1, sA.uploaded)
        assertEquals(1, a.remote.files.size)
        val remoteKey = a.remote.files.keys.single()
        assertTrue("remote name must hide the original name: $remoteKey", remoteKey.startsWith("vault/wds1-"))
        assertFalse(remoteKey.contains("secret"))
        assertTrue(remoteKey.endsWith(".enc"))
        val cipher = a.remote.files.getValue(remoteKey)
        assertFalse(cipher.contentEquals(plain))
        assertArrayEquals(plain, decrypt(cipher, pass))

        // Device B with the same passphrase decrypts the name and content.
        val b = EngineFixture(remote = a.remote)
        b.tree("primary:DeviceB")
        val ruleB = b.rule(
            id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
        )
        b.setState(listOf(ruleB))
        val sB = sync(b.engine)
        assertEquals(1, sB.downloaded)
        assertEquals(0, sB.errors)
        val downloaded = b.fs.allNodes.single { it.name == "secret.txt" }
        assertArrayEquals(plain, downloaded.content)
    }

    @Test
    fun encryptedFilenameRuleStillDownloadsLegacyPlaintextNameEncFile() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/legacy.txt.enc", encrypt("legacy body".toByteArray(), pass))

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertArrayEquals("legacy body".toByteArray(), f.fs.allNodes.single { it.name == "legacy.txt" }.content)
        assertTrue(root.exists())
    }

    @Test
    fun hiddenFilesAreSkippedByDefaultAndSyncedWhenIncludeHiddenIsOn() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, ".hidden-local", "h".toByteArray(), modified = 500L)
        f.fs.addFile(root, "visible.txt", "v".toByteArray(), modified = 500L)
        f.remote.addFile("sync/.hidden-remote", "r".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.downloaded)
        assertNull(f.remote.files["sync/.hidden-local"])
        assertNull(f.fs.allNodes.firstOrNull { it.name == ".hidden-remote" })

        // Fresh fixture with hidden support enabled (two-way syncs hidden files both ways).
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", includeHidden = true)
        g.setState(listOf(ruleG))
        g.fs.addFile(rootG, ".hidden-local", "h".toByteArray(), modified = 500L)
        g.fs.addFile(rootG, "visible.txt", "v".toByteArray(), modified = 500L)
        g.remote.addFile("sync/.hidden-remote", "r".toByteArray())

        val sG = sync(g.engine)
        assertEquals(2, sG.uploaded) // .hidden-local + visible? .hidden-remote exists remotely so local one absent -> conflict for hidden-local? no remote lacks .hidden-local; visible only local; remote has .hidden-remote only -> 2 uploads
        assertEquals(1, sG.downloaded)
        assertEquals(0, sG.errors)
        assertArrayEquals("h".toByteArray(), g.remote.files["sync/.hidden-local"])
        assertArrayEquals("r".toByteArray(), g.fs.allNodes.single { it.name == ".hidden-remote" }.content)
    }

    @Test
    fun conflictLogEntryCarriesPathAndSideSizes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())

        val s = sync(f.engine)
        assertEquals(1, s.conflicts)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.CONFLICTS, log.outcome)
        val info = log.conflicts.single()
        assertEquals("c.txt", info.relativePath)
        assertEquals(3L, info.localSize)
        assertEquals(10L, info.remoteSize)
    }

    @Test
    fun ambiguousUploadFailureWithoutUploadedHashFailsClosedAfterSizeRecovery() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        // Server stored the object but the response was lost before body.writeTo
        // completed, so no uploaded-byte digest was captured.
        f.remote.beforePut = { path -> f.remote.files[path] = "hello".toByteArray() }
        f.remote.failPut = { IOException("timeout") }

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(
            f.store.state.logs.single().message.contains("cannot confirm uploaded content hash after recovery"),
        )
    }

    @Test
    fun explicit412UploadFailureIsNeverTreatedAsRecovered() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        // Another device's file has the same size, but PUT failed with 412.
        f.remote.beforePut = { path -> f.remote.files[path] = "other".toByteArray() }
        f.remote.failPut = { IOException("PUT sync/a.txt: 412 precondition failed") }

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun conflictResolutionKeepsChosenSideAndRemovesOther() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val localNode = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        val rec = f.record(rule, localNode, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.store.setSynced(listOf(rec))
        // Keep local: remote copy deleted, next sync uploads the local copy.
        assertTrue(runBlocking { f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL) }.isSuccess)
        assertNull(f.remote.files["sync/c.txt"])
        val trashed = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertArrayEquals("0123456789".toByteArray(), f.remote.files[trashed])
        assertTrue(localNode.exists())
        runBlocking { f.engine.runAll() }
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/c.txt"])
    }

    @Test
    fun conflictResolutionKeepRemoteDeletesLocalAndNextSyncDownloads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val localNode = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        val rec = f.record(rule, localNode, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.store.setSynced(listOf(rec))
        assertTrue(runBlocking { f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE) }.isSuccess)
        assertTrue(
            "local copy must be moved to trash rather than left under its original name",
            f.fs.children(root).none { it.name == "c.txt" },
        )
        assertTrue(localNode.exists())
        assertTrue((localNode.name ?: "").startsWith(".wds-trash-"))
        assertNotNull(f.remote.files["sync/c.txt"])
        runBlocking { f.engine.runAll() }
        assertArrayEquals("0123456789".toByteArray(), f.fs.allNodes.first { it.name == "c.txt" && it.exists() && !it.isDirectory }.content)
    }

    @Test
    fun editPropagationUploadsOneSidedLocalEditOnlyWhenOptedIn() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 6, localSize = 6, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        // Local edit (same size, new mtime), remote unchanged. Opt-in off -> conflict.
        node.content = "ABCDEF".toByteArray(); node.modified = 900L
        val s1 = sync(f.engine)
        assertEquals(0, s1.conflicts)
        assertArrayEquals("abcdef".toByteArray(), f.remote.files["sync/a.txt"])
        // Opt-in on -> remote is replaced by the local edit.
        f.store.setRules(listOf(rule.copy(propagateEdits = true)))
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertArrayEquals("ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun editPropagationDownloadsRemoteEditWhenLocalUnchanged() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "0123456789".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        val fresh = f.fs.allNodes.last { it.name == "a.txt" && it.exists() && !it.isDirectory }
        assertArrayEquals("0123456789".toByteArray(), fresh.content)
    }

    @Test
    fun deletionPropagationIsOptInAndKeepsEditedSide() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone-local.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone-local.txt", "old".toByteArray())
        f.remote.addFile("sync/gone-remote.txt", "old".toByteArray())
        val localNode2 = f.fs.addFile(root, "gone-remote.txt", "old".toByteArray(), modified = 500L)
        val rec1 = f.record(rule, node, relativePath = "gone-local.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        val rec2 = f.record(rule, localNode2, relativePath = "gone-remote.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec1, rec2))
        // Local copy of gone-local deleted -> remote copy moved to remote trash.
        f.fs.delete(node)
        // Remote copy of gone-remote deleted -> local unchanged copy moved to local trash.
        f.remote.files.remove("sync/gone-remote.txt")
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNull(f.remote.files["sync/gone-local.txt"])
        val trashedRemote = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") && it.endsWith("-gone-local.txt") }
        assertArrayEquals("old".toByteArray(), f.remote.files[trashedRemote])
        assertTrue("local copy must be moved to trash, not left under its old name", f.fs.children(root).none { it.name == "gone-remote.txt" })
        val trashedLocal = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (trashedLocal as FakeLocalFs.Node).content)
        assertTrue(localNode2.exists())
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun editPropagationUsesConditionalReplaceWithBaselineEtag() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        f.remote.etags["sync/a.txt"] = "\"etag-1\""
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 6, localSize = 6, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        node.content = "ABCDEF".toByteArray(); node.modified = 900L
        assertEquals(0, sync(f.engine).errors)
        assertEquals("sync/a.txt" to "\"etag-1\"", f.remote.putReplaceCalls.single())
        assertArrayEquals("ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun editPropagationStopsOn412WithoutOverwritingRemote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        f.remote.etags["sync/a.txt"] = "\"etag-1\""
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 6, localSize = 6, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        node.content = "ABCDEF".toByteArray(); node.modified = 900L
        f.remote.putReplaceResult = false // another device changed remote since listing
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.logs.single().message.contains("412"))
        assertArrayEquals("abcdef".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun deletionPropagationMovesRemoteToTrashConditionally() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        f.remote.etags["sync/gone.txt"] = "\"etag-del\""
        val rec = f.record(rule, node, relativePath = "gone.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        assertEquals(0, sync(f.engine).errors)
        val call = f.remote.moveCalls.single()
        assertEquals("sync/gone.txt", call.from)
        assertTrue("destination must be in remote trash: ${call.to}", call.to.startsWith("sync/.wds-trash/"))
        assertEquals("\"etag-del\"", call.ifMatchEtag)
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertNull(f.remote.files["sync/gone.txt"])
        assertArrayEquals("old".toByteArray(), f.remote.files.getValue(call.to))
        assertTrue("trash collection must be created before MOVE", "sync/.wds-trash" in f.remote.ensuredCalls)
    }

    @Test
    fun keepBothConflictCopiesMovesPhoneEditAsideAndRestoresServerCopy() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        // Original name now holds the server copy locally and remotely.
        assertArrayEquals("server version".toByteArray(), f.fs.allNodes.first { it.name == "c.txt" && it.exists() && !it.isDirectory }.content)
        assertArrayEquals("server version".toByteArray(), f.remote.files["sync/c.txt"])
        // Phone version is preserved as a synced conflict copy.
        val conflictRemote = f.remote.files.keys.single { it.startsWith("sync/c.conflict-phone-") && it.endsWith(".txt") }
        assertArrayEquals("phone".toByteArray(), f.remote.files[conflictRemote])
        assertTrue(f.fs.allNodes.any { it.name?.startsWith("c.conflict-phone-") == true && it.exists() })
    }

    // ---- advanced filters (RULE-01 / RULE-04) --------------------------------

    @Test
    fun filteredRuleSyncsOnlyMatchingFilesAndNeverTouchesFilteredOutPaths() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync").copy(
            includePatterns = listOf("docs/**", "keep*.txt"),
            excludePatterns = listOf("**/*.tmp"),
            excludeRegex = """.*\.bak""",
            minFileSizeBytes = 10,
            maxFileSizeBytes = 50,
            modifiedAfterEpochMs = 1_000,
            modifiedBeforeEpochMs = 5_000,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "docs/a.txt", "0123456789".toByteArray(), modified = 2_000L)
        f.fs.addFile(root, "keep-me.txt", "0123456789".toByteArray(), modified = 2_000L)
        val skippedTmp = f.fs.addFile(root, "docs/b.tmp", "0123456789".toByteArray(), modified = 2_000L)
        val skippedSmall = f.fs.addFile(root, "docs/small.txt", "12345".toByteArray(), modified = 2_000L)
        val skippedLarge = f.fs.addFile(root, "docs/large.txt", "x".repeat(60).toByteArray(), modified = 2_000L)
        val skippedOld = f.fs.addFile(root, "docs/old.txt", "0123456789".toByteArray(), modified = 500L)
        val skippedBak = f.fs.addFile(root, "docs/local.bak", "0123456789".toByteArray(), modified = 2_000L)
        val skippedOther = f.fs.addFile(root, "other.txt", "0123456789".toByteArray(), modified = 2_000L)
        f.remote.addFile("sync/docs/r.txt", "abcdefghij".toByteArray(), modified = 2_000L)
        f.remote.addFile("sync/docs/remote.tmp", "abcdefghij".toByteArray(), modified = 2_000L)
        f.remote.addFile("sync/docs/remote.bak", "abcdefghij".toByteArray(), modified = 2_000L)
        f.remote.addFile("sync/docs/remote-small.txt", "12345".toByteArray(), modified = 2_000L)
        f.remote.addFile("sync/other-remote.txt", "abcdefghij".toByteArray(), modified = 2_000L)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(2, s.uploaded)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.conflicts)
        assertEquals(0, s.deletedExpired)
        assertArrayEquals("0123456789".toByteArray(), f.remote.files["sync/docs/a.txt"])
        assertArrayEquals("0123456789".toByteArray(), f.remote.files["sync/keep-me.txt"])
        assertArrayEquals(
            "abcdefghij".toByteArray(),
            f.fs.allNodes.single { it.name == "r.txt" && it.exists() }.content,
        )
        // Filtered-out local files are never uploaded or deleted.
        assertEquals(listOf("docs/a.txt", "docs/r.txt", "keep-me.txt"), f.store.state.syncedFiles.map { it.relativePath }.sorted())
        for (node in listOf(skippedTmp, skippedSmall, skippedLarge, skippedOld, skippedBak, skippedOther)) {
            assertTrue("filtered local ${node.name} must be untouched", node.exists())
        }
        assertFalse(f.remote.files.containsKey("sync/docs/b.tmp"))
        assertFalse(f.remote.files.containsKey("sync/docs/small.txt"))
        assertFalse(f.remote.files.containsKey("sync/docs/large.txt"))
        assertFalse(f.remote.files.containsKey("sync/docs/old.txt"))
        assertFalse(f.remote.files.containsKey("sync/docs/local.bak"))
        assertFalse(f.remote.files.containsKey("sync/other.txt"))
        // Filtered-out remote files are never downloaded or deleted.
        for (path in listOf(
            "sync/docs/remote.tmp",
            "sync/docs/remote.bak",
            "sync/docs/remote-small.txt",
            "sync/other-remote.txt",
        )) {
            assertTrue("filtered remote $path must stay untouched", f.remote.files.containsKey(path))
        }
        assertTrue(f.fs.allNodes.none { it.name in setOf("remote.tmp", "remote.bak", "remote-small.txt", "other-remote.txt") })
    }

    @Test
    fun filterExclusionsDoNotTriggerDeletePropagation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        ).copy(excludePatterns = listOf("excluded-*"))
        val localExcluded = f.fs.addFile(root, "excluded-local.txt", ByteArray(10), modified = 2_000L)
        f.remote.addFile("sync/excluded-remote.txt", ByteArray(10), modified = 2_000L)
        f.fs.addFile(root, "ok.txt", "ok".toByteArray(), modified = 2_000L)
        val localExcludedRec = f.record(
            rule, localExcluded, relativePath = "excluded-local.txt",
            remoteSize = 10, remoteModified = 2_000,
        )
        val remoteExcludedRec = SyncedFileRecord(
            localUri = "content://doc/excluded-remote.txt",
            ruleId = rule.id,
            relativePath = "excluded-remote.txt",
            syncedAtEpochMs = 1_000L,
            direction = "DOWNLOAD",
            localSize = 10,
            localModified = 2_000L,
            remoteSize = 10,
            remoteModified = 2_000L,
        )
        f.setState(listOf(rule), listOf(localExcludedRec, remoteExcludedRec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.downloaded)
        assertArrayEquals("ok".toByteArray(), f.remote.files["sync/ok.txt"])
        // Excluded paths must not be deleted on either side (no propagation).
        assertTrue(localExcluded.exists())
        assertTrue(f.remote.files.containsKey("sync/excluded-remote.txt"))
    }

    @Test
    fun metadataFilteredPathRecordStaysInertForExpiry() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            deleteAfterDays = 7,
        ).copy(maxFileSizeBytes = 10)
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 2_000L)
        assertEquals(1, sync(f.engine).downloaded)
        val node = f.fs.allNodes.single { it.name == "a.txt" && it.exists() }

        // 8 days later the rule's max size is reduced below the 5-byte file.
        // Even if a stale record still exists, expiry must not delete a
        // filtered-out file (it is invisible/inert).
        f.now += 8 * day
        f.store.state = f.store.state.copy(rules = listOf(rule.copy(maxFileSizeBytes = 3)))
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.deletedExpired)
        assertTrue("filtered-out file must not be expiry-deleted", node.exists())
        assertTrue(f.remote.files.containsKey("sync/a.txt"))
        val record = f.store.state.syncedFiles.single()
        assertFalse("record stays untouched/inert, not tombstoned", record.tombstone)
    }

    @Test
    fun invalidFilterRuleFailsSafelyBeforeNetworkOrRecordMutation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            .copy(includeRegex = "[")
        val local = f.fs.addFile(root, "a.txt", "hi".toByteArray(), modified = 2_000L)
        val rec = f.record(rule, local)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertTrue("no remote listing for invalid filter", f.remote.listCalls.isEmpty())
        assertTrue("no remote directory ensure for invalid filter", f.remote.ensuredCalls.isEmpty())
        assertTrue(f.remote.files.isEmpty())
        assertTrue(local.exists())
        assertEquals("records must be untouched on validation failure", listOf(rec), f.store.state.syncedFiles)
        val log = f.store.state.logs.last()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("invalid filters"))
        assertTrue(log.message.contains("Include regex"))
    }

    @Test
    fun metadataHiddenRecordStaysInertAndConflictsWhenVisibleAgain() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
            verifyContents = true,
        ).copy(maxFileSizeBytes = 10)
        f.setState(listOf(rule))
        val doc = f.fs.addFile(root, "doc.txt", "0123456789".toByteArray(), modified = 500L)
        val legacy = f.fs.addFile(root, "legacy.txt", "legacy0000".toByteArray(), modified = 500L)
        f.remote.addFile("sync/doc.txt", "0123456789".toByteArray(), modified = 500L)
        f.remote.etags["sync/doc.txt"] = "\"e1\""
        f.remote.addFile("sync/legacy.txt", "legacy0000".toByteArray(), modified = 500L)

        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        val recDoc = f.store.state.syncedFiles.single { it.relativePath == "doc.txt" }
        assertEquals("\"e1\"", recDoc.remoteEtag)
        assertEquals(500L, recDoc.remoteModified)
        assertNotNull(recDoc.localHash)
        // Simulate a legacy record with no hash for the migration skip check.
        val recLegacy = f.store.state.syncedFiles.single { it.relativePath == "legacy.txt" }
            .copy(localHash = null)
        f.store.state = f.store.state.copy(syncedFiles = listOf(recDoc, recLegacy))

        // Hide both files with max size 5; change remote same-size ETag/mtime
        // and local same-size/same-mtime content on doc.txt.
        f.store.state = f.store.state.copy(rules = listOf(rule.copy(maxFileSizeBytes = 5)))
        f.remote.addFile("sync/doc.txt", "abcdefghij".toByteArray(), modified = 700L)
        f.remote.etags["sync/doc.txt"] = "\"e2\""
        doc.content = "ABCDEFGHIJ".toByteArray()
        val docReadsBefore = f.fs.openInputAttemptsByName["doc.txt"] ?: 0
        val legacyReadsBefore = f.fs.openInputAttemptsByName["legacy.txt"] ?: 0
        val hiddenRun = sync(f.engine)
        assertEquals(0, hiddenRun.errors)
        assertEquals(0, hiddenRun.uploaded)
        assertEquals(0, hiddenRun.downloaded)
        assertEquals(0, hiddenRun.conflicts)
        assertEquals(
            "hidden files must not be opened/hashed",
            docReadsBefore,
            f.fs.openInputAttemptsByName["doc.txt"] ?: 0,
        )
        assertEquals(
            "hidden legacy records must not be opened for hash migration",
            legacyReadsBefore,
            f.fs.openInputAttemptsByName["legacy.txt"] ?: 0,
        )
        assertEquals(
            "stored doc record (etag/mtime/hash) must be unchanged while hidden",
            recDoc,
            f.store.state.syncedFiles.single { it.relativePath == "doc.txt" },
        )
        assertEquals(
            "stored legacy record must stay untouched (localHash still null) while hidden",
            recLegacy,
            f.store.state.syncedFiles.single { it.relativePath == "legacy.txt" },
        )
        assertTrue(doc.exists())
        assertTrue(legacy.exists())

        // Visible again: both local and remote changed (remote change happened
        // while hidden) => conflict rather than a silent replaceUpload.
        f.store.state = f.store.state.copy(rules = listOf(rule))
        val visibleRun = sync(f.engine)
        assertEquals(0, visibleRun.errors)
        assertEquals("both-side change must be a conflict", 1, visibleRun.conflicts)
        assertEquals(0, visibleRun.uploaded)
        assertEquals(0, visibleRun.downloaded)
        assertArrayEquals("ABCDEFGHIJ".toByteArray(), doc.content)
        assertArrayEquals("abcdefghij".toByteArray(), f.remote.files.getValue("sync/doc.txt"))
        val afterDoc = f.store.state.syncedFiles.single { it.relativePath == "doc.txt" }
        assertEquals("conflict keeps previous remote ETag baseline", "\"e1\"", afterDoc.remoteEtag)
        assertEquals("conflict keeps previous remote mtime baseline", 500L, afterDoc.remoteModified)
        assertEquals("conflict keeps previous local hash baseline", recDoc.localHash, afterDoc.localHash)
        val afterLegacy = f.store.state.syncedFiles.single { it.relativePath == "legacy.txt" }
        assertNotNull("visible legacy record is migrated again", afterLegacy.localHash)
    }

    @Test
    fun conflictCopyGenerationRespectsCurrentPathAndMetadataFilters() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            keepBothConflictCopies = true,
        ).copy(excludePatterns = listOf("**/*.conflict-*"))
        f.setState(listOf(rule))
        val localFile = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertArrayEquals("phone".toByteArray(), localFile.content)
        assertArrayEquals("server version".toByteArray(), f.remote.files.getValue("sync/c.txt"))
        assertTrue(
            "no local conflict copy",
            f.fs.allNodes.none { it.name?.contains(".conflict-") == true },
        )
        assertEquals("no remote conflict copy", setOf("sync/c.txt"), f.remote.files.keys)
        assertTrue(
            "no record for conflict copy",
            f.store.state.syncedFiles.none { it.relativePath.contains(".conflict-") },
        )
        assertTrue(f.store.state.logs.last().message.contains("skipped by current filters"))

        // Metadata date bounds also exclude the copy (created at `now`).
        val g = EngineFixture()
        val rootG = g.tree()
        val dateRule = g.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            keepBothConflictCopies = true,
        ).copy(modifiedBeforeEpochMs = g.now - 1_000)
        g.setState(listOf(dateRule))
        val localG = g.fs.addFile(rootG, "d.txt", "phone".toByteArray(), modified = 500L)
        g.remote.addFile("sync/d.txt", "server version".toByteArray(), modified = 500L)
        val gs = sync(g.engine)
        assertEquals(0, gs.errors)
        assertEquals(1, gs.conflicts)
        assertArrayEquals("phone".toByteArray(), localG.content)
        assertArrayEquals("server version".toByteArray(), g.remote.files.getValue("sync/d.txt"))
        assertTrue(g.fs.allNodes.none { it.name?.contains(".conflict-") == true })
        assertEquals(setOf("sync/d.txt"), g.remote.files.keys)
        assertTrue(g.store.state.syncedFiles.none { it.relativePath.contains(".conflict-") })
        assertTrue(g.store.state.logs.last().message.contains("skipped by current filters"))
    }

    @Test
    fun encryptedMetadataFiltersUseLocalPlaintextSizeAndMtime() {
        val pass = "correct horse battery staple"
        val plain = ByteArray(100) { (it % 251).toByte() }
        val cipherSize = FileCrypto.encryptedSize(plain.size.toLong())
        assertTrue(cipherSize > 100)

        // (a) Upload with plaintext in range stays included on the next run
        // even though ciphertext exceeds maxFileSizeBytes.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "vault",
            encryption = true,
            passphrase = pass,
            propagateEdits = true,
            verifyContents = true,
        ).copy(minFileSizeBytes = 50, maxFileSizeBytes = 100)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "secret.txt", plain, modified = 500L)
        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        assertEquals(cipherSize, f.store.state.syncedFiles.single().remoteSize)
        assertEquals(cipherSize, f.remote.files.getValue("vault/secret.txt.enc").size.toLong())

        // Same-size/same-mtime local edit: hidden under the old symmetric
        // wire-size semantics, detected when local plaintext governs.
        node.content = ByteArray(100) { ((it + 1) % 251).toByte() }
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals("encrypted local edit must still propagate despite wire size > max", 1, s2.uploaded)
        assertArrayEquals(node.content, decrypt(f.remote.files.getValue("vault/secret.txt.enc"), pass))
        assertEquals(cipherSize, f.store.state.syncedFiles.single().remoteSize)

        // (b) Remote-only encrypted path downloads despite wire size/mtime
        // outside bounds; afterwards local plaintext/mtime governs.
        val g = EngineFixture()
        val rootG = g.tree()
        val gRule = g.rule(
            mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "vault",
            encryption = true,
            passphrase = pass,
            deleteAfterDays = 7,
        ).copy(maxFileSizeBytes = 100, modifiedAfterEpochMs = g.now - 1_000)
        g.setState(listOf(gRule))
        val remotePlain = ByteArray(100) { (it % 251).toByte() }
        val cipher = encrypt(remotePlain, pass)
        assertTrue(cipher.size > 100)
        g.remote.addFile("vault/r.txt.enc", cipher, modified = 1L)
        val gs1 = sync(g.engine)
        assertEquals(1, gs1.downloaded)
        assertEquals(0, gs1.errors)
        val downloaded = g.fs.allNodes.single { it.name == "r.txt" }
        assertArrayEquals(remotePlain, downloaded.content)
        val recG = g.store.state.syncedFiles.single()
        assertEquals("r.txt", recG.relativePath)

        // Tighten max below local plaintext and advance past expiry: path is
        // hidden (inert) on both sides, not deleted or tombstoned.
        g.store.state = g.store.state.copy(rules = listOf(gRule.copy(maxFileSizeBytes = 50)))
        g.now += 8 * day
        val gs2 = sync(g.engine)
        assertEquals(0, gs2.errors)
        assertEquals(0, gs2.downloaded)
        assertEquals(0, gs2.deletedExpired)
        assertTrue("hidden encrypted local file must not be deleted", downloaded.exists())
        assertTrue(g.remote.files.containsKey("vault/r.txt.enc"))
        assertEquals("hidden record stays inert", recG, g.store.state.syncedFiles.single())

        // (c) Encrypted local out-of-range hides path from BOTH sides: no
        // upload/download/conflict even when remote ciphertext exists.
        val h = EngineFixture()
        val rootH = h.tree()
        val hRule = h.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "vault",
            encryption = true,
            passphrase = pass,
        ).copy(maxFileSizeBytes = 50)
        h.setState(listOf(hRule))
        val localPlain = ByteArray(100) { 1 }
        val localNode = h.fs.addFile(rootH, "both.txt", localPlain, modified = 500L)
        val remoteCipher = encrypt(ByteArray(100) { 2 }, pass)
        h.remote.addFile("vault/both.txt.enc", remoteCipher, modified = 500L)
        val hs = sync(h.engine)
        assertEquals(0, hs.errors)
        assertEquals(0, hs.uploaded)
        assertEquals(0, hs.downloaded)
        assertEquals(0, hs.conflicts)
        assertArrayEquals(localPlain, localNode.content)
        assertArrayEquals(remoteCipher, h.remote.files.getValue("vault/both.txt.enc"))
        assertTrue(h.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun invalidFilterVariantsFailBeforeNetworkOrRecordMutation() {
        val tooMany = (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "f$it.txt" }
        val cases: List<Pair<String, (FolderRule) -> FolderRule>> = listOf(
            "oversized pattern" to { r ->
                r.copy(includePatterns = listOf("a".repeat(FileFilter.MAX_PATTERN_LENGTH + 1)))
            },
            "too many patterns" to { r -> r.copy(includePatterns = tooMany) },
            "blank pattern" to { r -> r.copy(excludePatterns = listOf("   ")) },
            "negative min size" to { r -> r.copy(minFileSizeBytes = -1) },
            "inverted size bounds" to { r -> r.copy(minFileSizeBytes = 20, maxFileSizeBytes = 10) },
            "negative date" to { r -> r.copy(modifiedAfterEpochMs = -1) },
            "inverted date bounds" to { r ->
                r.copy(modifiedAfterEpochMs = 2_000, modifiedBeforeEpochMs = 1_000)
            },
        )
        for ((label, mutate) in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val base = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            val local = f.fs.addFile(root, "a.txt", "hi".toByteArray(), modified = 2_000L)
            val rec = f.record(base, local)
            val rule = mutate(base)
            f.setState(listOf(rule), listOf(rec))

            val s = sync(f.engine)
            assertEquals("$label: errors", 1, s.errors)
            assertEquals("$label: uploaded", 0, s.uploaded)
            assertEquals("$label: downloaded", 0, s.downloaded)
            assertTrue("$label: no remote listing", f.remote.listCalls.isEmpty())
            assertTrue("$label: no remote ensure", f.remote.ensuredCalls.isEmpty())
            assertTrue("$label: no remote files", f.remote.files.isEmpty())
            assertTrue("$label: local untouched", local.exists())
            assertEquals("$label: records untouched", listOf(rec), f.store.state.syncedFiles)
            val log = f.store.state.logs.last()
            assertEquals("$label: error log", LogOutcome.ERROR, log.outcome)
            assertTrue("$label: message", log.message.contains("invalid filters"))
        }
    }

    @Test
    fun resolveConflictsValidatesFiltersAndSkipsFilteredOutPaths() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val base = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
        f.remote.etags["sync/c.txt"] = "\"e1\""
        val rec = f.record(
            base, node, relativePath = "c.txt",
            remoteSize = 6, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"",
        )
        f.setState(listOf(base), listOf(rec))

        // Invalid filter: fail + log without any mutation or network move.
        f.store.state = f.store.state.copy(rules = listOf(base.copy(includeRegex = "[")))
        for (choice in listOf(
            SyncEngine.ConflictChoice.KEEP_LOCAL,
            SyncEngine.ConflictChoice.KEEP_REMOTE,
        )) {
            val r = f.engine.resolveConflicts(base.id, setOf("c.txt"), choice)
            assertTrue("invalid filter must fail for $choice", r.isFailure)
        }
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.containsKey("sync/c.txt"))
        assertTrue(node.exists())
        assertEquals(listOf(rec), f.store.state.syncedFiles)
        assertEquals(LogOutcome.ERROR, f.store.state.logs.last().outcome)
        assertTrue(f.store.state.logs.last().message.contains("invalid filters"))

        // Stale conflict log after adding an exclude filter: leave both sides
        // untouched, report failure with a filter explanation.
        f.store.state = f.store.state.copy(
            rules = listOf(base.copy(excludePatterns = listOf("c.txt"))),
        )
        for (choice in listOf(
            SyncEngine.ConflictChoice.KEEP_LOCAL,
            SyncEngine.ConflictChoice.KEEP_REMOTE,
        )) {
            val r = f.engine.resolveConflicts(base.id, setOf("c.txt"), choice)
            assertTrue("filtered path must fail for $choice", r.isFailure)
            assertTrue("no trash move for $choice", f.remote.moveCalls.isEmpty())
            assertTrue(f.remote.files.containsKey("sync/c.txt"))
            assertTrue("local untouched for $choice", node.exists())
            assertEquals(listOf(rec), f.store.state.syncedFiles)
            val log = f.store.state.logs.last()
            assertEquals(LogOutcome.ERROR, log.outcome)
            assertTrue(log.message.contains("excluded by current rule filters"))
        }

        // Non-filtered resolution still works.
        f.store.state = f.store.state.copy(rules = listOf(base))
        val ok = f.engine.resolveConflicts(base.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        assertTrue(ok.isSuccess)
        assertEquals(1, ok.getOrThrow())
        assertTrue(node.exists())
        assertFalse(f.remote.files.containsKey("sync/c.txt"))
        assertTrue(f.remote.moveCalls.isNotEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun resolveConflictsKeepLocalChecksFreshLocalMetadataInsteadOfStaleRecord() = runBlocking {
        val cases: List<Pair<String, (FolderRule) -> FolderRule>> = listOf(
            "max-size" to { r -> r.copy(maxFileSizeBytes = 10L) },
            "modified-before" to { r -> r.copy(modifiedBeforeEpochMs = 1_000L) },
        )
        for ((label, mutate) in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = mutate(f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync"))
            val localBytes = if (label == "max-size") ByteArray(20) { 1 } else ByteArray(5) { 1 }
            val localModified = if (label == "max-size") 500L else 2_000L
            val node = f.fs.addFile(root, "c.txt", localBytes, modified = localModified)
            f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
            f.remote.etags["sync/c.txt"] = "\"e1\""
            // Stale record metadata passes the active bound even though the
            // current local file no longer does.
            val staleRec = f.record(
                rule, node, relativePath = "c.txt",
                remoteSize = 6, localSize = 5, localModified = 500L,
                remoteModified = 500L, remoteEtag = "\"e1\"",
            )
            f.setState(listOf(rule), listOf(staleRec))

            val r = f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
            assertTrue("$label: must fail", r.isFailure)
            assertTrue("$label: remote left untouched", f.remote.files.containsKey("sync/c.txt"))
            assertTrue("$label: no trash move", f.remote.moveCalls.isEmpty())
            assertTrue("$label: local left untouched", node.exists())
            assertEquals("$label: record untouched", listOf(staleRec), f.store.state.syncedFiles)
            val log = f.store.state.logs.last()
            assertEquals("$label: error log", LogOutcome.ERROR, log.outcome)
            assertTrue("$label: filter explanation", log.message.contains("excluded by current rule filters"))

            // KEEP_REMOTE must not trash a local file whose fresh metadata is
            // out of bounds either.
            val remoteResult = f.engine.resolveConflicts(
                rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE,
            )
            assertTrue("$label: KEEP_REMOTE must fail", remoteResult.isFailure)
            assertTrue("$label: KEEP_REMOTE remote untouched", f.remote.files.containsKey("sync/c.txt"))
            assertTrue("$label: KEEP_REMOTE local untouched", node.exists())
            assertEquals("$label: KEEP_REMOTE record untouched", listOf(staleRec), f.store.state.syncedFiles)
        }
    }

    @Test
    fun resolveConflictsKeepLocalEncryptedWithoutRecordChecksFreshLocalMetadata() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", encryption = true, passphrase = "secret",
        ).copy(maxFileSizeBytes = 4L)
        val node = f.fs.addFile(root, "c.txt", "0123456789".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt.enc", "ciphertext".toByteArray(), modified = 500L)
        f.setState(listOf(rule), emptyList())

        val r = f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        assertTrue("encrypted local out-of-range must fail", r.isFailure)
        assertTrue("remote untouched", f.remote.files.containsKey("sync/c.txt.enc"))
        assertTrue("no trash move", f.remote.moveCalls.isEmpty())
        assertTrue("local untouched", node.exists())
        assertTrue("no record created", f.store.state.syncedFiles.isEmpty())
        val log = f.store.state.logs.last()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("excluded by current rule filters"))
    }

    @Test
    fun resolveConflictsKeepLocalInBoundsStillTrashesRemote() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            .copy(maxFileSizeBytes = 10L)
        val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
        f.remote.etags["sync/c.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, relativePath = "c.txt",
            remoteSize = 6, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"",
        )
        f.setState(listOf(rule), listOf(rec))

        val r = f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        assertTrue(r.isSuccess)
        assertEquals(1, r.getOrThrow())
        assertTrue(node.exists())
        assertFalse(f.remote.files.containsKey("sync/c.txt"))
        assertTrue(f.remote.moveCalls.isNotEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun priorityOrdersExecutionWithClampedValuesAndTieStabilityAndAcceptsWorkerOrder() {
        val f = EngineFixture()
        val t1 = f.tree("t1")
        val t2 = f.tree("t2")
        val t3 = f.tree("t3")
        val t4 = f.tree("t4")
        val rLow = f.rule(id = "r-low", name = "Low", treeId = "t1", remotePath = "low").copy(priority = -100)
        val rHighA = f.rule(id = "r-high-a", name = "HighA", treeId = "t2", remotePath = "high-a").copy(priority = 100)
        val rHighB = f.rule(id = "r-high-b", name = "HighB", treeId = "t3", remotePath = "high-b").copy(priority = 50)
        val rMid = f.rule(id = "r-mid", name = "Mid", treeId = "t4", remotePath = "mid").copy(priority = 0)
        f.fs.addFile(t1, "a.txt", "a".toByteArray(), modified = 500L)
        f.fs.addFile(t2, "b.txt", "b".toByteArray(), modified = 500L)
        f.fs.addFile(t3, "c.txt", "c".toByteArray(), modified = 500L)
        f.fs.addFile(t4, "d.txt", "d".toByteArray(), modified = 500L)
        val rules = listOf(rLow, rHighA, rHighB, rMid)
        f.setState(rules)
        val summary = sync(f.engine)
        assertEquals(4, summary.uploaded)
        val ids = rules.map { it.id }.toSet()
        val order = f.store.state.logs
            .filter { it.ruleId in ids && it.outcome == LogOutcome.SUCCESS }
            .map { it.ruleId }
        // 100 and 50 clamp to 10: ties preserve stored order; -100 clamps to -10.
        assertEquals(listOf("r-high-a", "r-high-b", "r-mid", "r-low"), order)

        // WorkerGate's orderedEligibleRuleIds matches and is honored by runRules.
        val gate = WorkerGate.evaluate(
            rules = f.store.state.rules,
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 1),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = 100_000_000_000L,
            zone = ZoneOffset.UTC,
        )
        assertEquals(listOf("r-high-a", "r-high-b", "r-mid", "r-low"), gate.orderedEligibleRuleIds)
        f.store.state = f.store.state.copy(logs = emptyList())
        runBlocking {
            f.engine.runRules(gate.eligibleRuleIds, gate.orderedEligibleRuleIds)
        }
        val ordered = f.store.state.logs
            .filter { it.ruleId in ids && it.outcome == LogOutcome.SUCCESS }
            .map { it.ruleId }
        assertEquals(listOf("r-high-a", "r-high-b", "r-mid", "r-low"), ordered)

        // Explicit order parameter is honored verbatim when supplied.
        f.store.state = f.store.state.copy(logs = emptyList())
        runBlocking {
            f.engine.runRules(ids, listOf("r-mid", "r-low", "r-high-b", "r-high-a"))
        }
        val custom = f.store.state.logs
            .filter { it.ruleId in ids && it.outcome == LogOutcome.SUCCESS }
            .map { it.ruleId }
        assertEquals(listOf("r-mid", "r-low", "r-high-b", "r-high-a"), custom)
    }

    // ---- v0.7 Phase 4a progress / pause / cancel ---------------------------

    @Test
    fun progressReportsPlanTotalsFilePhasesByteStreamsAndCompletionSummary() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "up.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/down.txt", "world!".toByteArray())

        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val engine = SyncEngine(f.deps, tracker, TransferControl())
        val summary = runBlocking { engine.runAll() }
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)

        val planned = snapshots.first { it.filesTotal == 2 }
        assertEquals(11L, planned.bytesTotal)
        assertEquals(0, planned.filesCompleted)
        assertTrue(snapshots.any {
            it.phase == SyncPhase.UPLOADING && it.currentRelativePath == "up.txt" &&
                it.currentFileBytes == 5L && it.currentFileTotal == 5L
        })
        assertTrue(snapshots.any {
            it.phase == SyncPhase.DOWNLOADING && it.currentRelativePath == "down.txt" &&
                it.currentFileBytes == 6L && it.currentFileTotal == 6L
        })
        val done = snapshots.last()
        assertEquals(SyncPhase.DONE, done.phase)
        assertEquals(2, done.filesCompleted)
        assertEquals(2, done.filesTotal)
        assertEquals(11L, done.bytesTransferred)
        assertEquals(11L, done.bytesTotal)
        assertEquals(1, done.uploaded)
        assertEquals(1, done.downloaded)
        assertEquals(0L, done.etaSeconds)
    }

    @Test
    fun progressIsSequentialPerRuleWithQueueIndexAndCount() {
        val f = EngineFixture()
        val t1 = f.tree("t1")
        val t2 = f.tree("t2")
        val r1 = f.rule(id = "r1", name = "One", treeId = "t1", remotePath = "one", mode = SyncMode.UPLOAD_ONLY)
            .copy(priority = 5)
        val r2 = f.rule(id = "r2", name = "Two", treeId = "t2", remotePath = "two", mode = SyncMode.UPLOAD_ONLY)
            .copy(priority = 0)
        f.fs.addFile(t1, "a.txt", "a".toByteArray(), modified = 500L)
        f.fs.addFile(t2, "b.txt", "b".toByteArray(), modified = 500L)
        f.setState(listOf(r1, r2))

        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, TransferControl()).runRules(setOf("r1", "r2"))
        }
        assertEquals(2, summary.uploaded)
        val starts = snapshots.filter { it.phase == SyncPhase.SCANNING && it.currentRuleIndex > 0 }
            .distinctBy { it.currentRuleIndex }
        assertEquals(listOf("r1", "r2"), starts.map { it.ruleId })
        assertEquals(listOf(1, 2), starts.map { it.currentRuleIndex })
        assertTrue(starts.all { it.rulesTotal == 2 })
        assertEquals(listOf(1, 0), starts.map { it.queuedRules })
        assertEquals(SyncPhase.DONE, tracker.latest().phase)
        assertEquals(2, tracker.latest().uploaded)
    }

    @Test
    fun pauseAtFileBoundaryCompletesCurrentFileStopsBeforeNextAndPersistsRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now })
        f.remote.beforePut = { path ->
            if (path.endsWith("/a.txt")) control.requestPause()
        }
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, control).runAll()
        }
        assertTrue(summary.paused)
        assertFalse(summary.cancelled)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.containsKey("sync/a.txt"))
        assertFalse(f.remote.files.containsKey("sync/b.txt"))
        assertTrue(f.store.state.syncedFiles.any { it.relativePath == "a.txt" })
        assertFalse(f.store.state.syncedFiles.any { it.relativePath == "b.txt" })
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)
        assertEquals("Sync paused: Rule", log.title)
        assertTrue(log.message.contains("Paused at a safe file boundary"))
        assertEquals(SyncPhase.PAUSED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringActiveFileCompletesItSafelyAndStopsAtNextBoundary() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val a = f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now })
        f.remote.beforePut = { path ->
            if (path.endsWith("/a.txt")) control.requestCancel()
        }
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, control).runAll()
        }
        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.containsKey("sync/a.txt"))
        assertFalse(f.remote.files.containsKey("sync/b.txt"))
        val rec = f.store.state.syncedFiles.single()
        assertEquals("a.txt", rec.relativePath)
        assertEquals(a.uri, rec.localUri)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertEquals("Sync cancelled: Rule", log.title)
        assertTrue(log.message.contains("Cancelled at a safe file boundary"))
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun earlyCancelBeforeEngineRunIsPreservedAndLoggedCooperatively() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        val control = TransferControl()
        // Cancel requested after worker registration but before engine beginRun.
        control.requestCancel()
        val summary = runBlocking { SyncEngine(f.deps, null, control).runAll() }
        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(0, summary.uploaded)
        assertTrue(f.remote.files.isEmpty())
        val logs = f.store.state.logs
        assertTrue(logs.any { it.title == "Sync cancelled" && it.outcome == LogOutcome.SUCCESS && it.success })
        assertFalse(logs.any { it.title.contains("stopped by the system") })
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(summary, runAttemptCount = 0))
        assertEquals(TransferState.CANCELLED, control.state)
    }

    @Test
    fun cooperativeCancelDuringDownloadLogsCancelledAndReturnsSuccessBoundary() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val control = TransferControl()
        f.remote.beforeGet = { path -> if (path == "sync/a.txt") control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, null, control).runAll() }
        assertTrue(summary.cancelled)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        val log = f.store.state.logs.single()
        assertEquals("Sync cancelled: Rule", log.title)
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertFalse(log.title.contains("stopped by the system"))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(summary, runAttemptCount = 2))
    }

    @Test
    fun pauseBetweenRulesLogsAppLevelStoppedOutcomeAndUpdatesNotificationSnapshot() {
        val f = EngineFixture()
        val t1 = f.tree("t1")
        val t2 = f.tree("t2")
        val r1 = f.rule(id = "r1", name = "One", treeId = "t1", remotePath = "one", mode = SyncMode.UPLOAD_ONLY)
            .copy(priority = 5)
        val r2 = f.rule(id = "r2", name = "Two", treeId = "t2", remotePath = "two", mode = SyncMode.UPLOAD_ONLY)
            .copy(priority = 0)
        f.fs.addFile(t1, "a.txt", "a".toByteArray(), modified = 500L)
        f.fs.addFile(t2, "b.txt", "b".toByteArray(), modified = 500L)
        f.setState(listOf(r1, r2))
        val control = TransferControl()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
        )
        // Pause exactly after r1's completion log is appended (true between-rules
        // boundary: r1 returned cleanly, r2 has not started).
        f.store.onAppendLog = { entry ->
            if (entry.ruleId == "r1") control.requestPause()
        }
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, control).runRules(setOf("r1", "r2"))
        }
        assertTrue(summary.paused)
        assertEquals(1, summary.uploaded)
        assertTrue(f.remote.files.containsKey("one/a.txt"))
        assertFalse(f.remote.files.containsKey("two/b.txt"))
        assertTrue(f.store.state.logs.any { it.title == "Sync paused" && it.ruleId == null })
        assertTrue(f.store.state.logs.any { it.title == "Sync: One" && it.ruleId == "r1" })
        // Snapshot must describe the next rule with zeroed progress, not stale r1.
        val stopped = tracker.latest()
        assertEquals(SyncPhase.PAUSED, stopped.phase)
        assertEquals("r2", stopped.ruleId)
        assertEquals("Two", stopped.ruleName)
        assertEquals(2, stopped.currentRuleIndex)
        assertEquals(0, stopped.queuedRules)
        assertNull(stopped.currentRelativePath)
        assertEquals(0, stopped.filesCompleted)
        assertEquals(0L, stopped.bytesTransferred)
    }

    // ---- review fixes: stop boundaries / expiry / sweep / progress --------

    @Test
    fun cancelDuringFinalFileIsHonoredAndReportedCancelled() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "only.txt", "data".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        f.remote.beforePut = { path -> if (path.endsWith("/only.txt")) control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.containsKey("sync/only.txt"))
        assertEquals("only.txt", f.store.state.syncedFiles.single().relativePath)
        val log = f.store.state.logs.single()
        assertEquals("Sync cancelled: Rule", log.title)
        assertTrue(log.message.contains("Cancelled at a safe file boundary"))
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringScanningListingStopsBeforePlanningOrTransfers() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        f.remote.onList = { dir -> if (dir == "sync") control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertEquals("Sync cancelled: Rule", f.store.state.logs.single().title)
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringFinalDownloadIsHonored() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        f.remote.beforeGet = { path -> if (path == "sync/a.txt") control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringReplaceDownloadIsHonoredAndPersistsRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "0123456789".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        f.remote.beforeGet = { path -> if (path == "sync/a.txt") control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        val fresh = f.fs.allNodes.last { it.name == "a.txt" && it.exists() && !it.isDirectory }
        assertArrayEquals("0123456789".toByteArray(), fresh.content)
        assertEquals(10L, f.store.state.syncedFiles.single().localSize)
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringDeleteLoopIsHonoredWithDeletingPhase() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(rule, node, relativePath = "gone.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        val control = TransferControl()
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        f.remote.onMove = { from, _ -> if (from == "sync/gone.txt") control.requestCancel() }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertNull(f.remote.files["sync/gone.txt"])
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") && it.endsWith("-gone.txt") })
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(
            "deletion phase must be reported distinctly",
            snapshots.any { it.phase == SyncPhase.DELETING && it.currentRelativePath == "gone.txt" },
        )
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringConflictCopyStopsBeforeCanonicalDownload() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true)
        f.setState(listOf(rule))
        val localNode = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        f.remote.beforePut = { path ->
            if (path.contains(".conflict-phone-")) control.requestCancel()
        }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.conflicts)
        // Phone copy uploaded; canonical server version was NOT downloaded over
        // the local file before the stop boundary.
        assertTrue(f.remote.files.keys.any { it.contains(".conflict-phone-") })
        assertArrayEquals("phone".toByteArray(), localNode.content)
        assertArrayEquals("server version".toByteArray(), f.remote.files.getValue("sync/c.txt"))
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringExpiryLoopStopsRemainingDeletesAndPreservesRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val a = f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        val b = f.fs.addFile(root, "b.txt", "b".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "a".toByteArray())
        f.remote.addFile("sync/b.txt", "b".toByteArray())
        val recA = f.record(rule, a, relativePath = "a.txt", syncedAt = f.now - 40 * day, remoteSize = 1, localSize = 1, localModified = 500L)
        val recB = f.record(rule, b, relativePath = "b.txt", syncedAt = f.now - 40 * day, remoteSize = 1, localSize = 1, localModified = 500L)
        f.setState(listOf(rule), listOf(recA, recB))
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        var hookFired = false
        f.fs.beforeDelete = { node ->
            if (!hookFired && node.name == "a.txt") {
                hookFired = true
                control.requestCancel()
            }
        }
        val summary = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(hookFired)
        assertTrue(summary.cancelled)
        assertEquals(1, summary.deletedExpired)
        assertEquals(0, summary.errors)
        assertFalse(a.exists())
        assertTrue("remaining expired file must survive deferred expiry", b.exists())
        val records = f.store.state.syncedFiles.associateBy { it.relativePath }
        assertTrue(records.getValue("a.txt").tombstone)
        assertFalse("unreached record must keep its non-tombstone baseline", records.getValue("b.txt").tombstone)
        assertEquals("Sync cancelled: Rule", f.store.state.logs.single().title)
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun pauseAndRetryResumesRemainingFilesWithoutReuploadingCompletedRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
        val control1 = TransferControl()
        f.remote.beforePut = { path -> if (path.endsWith("/a.txt")) control1.requestPause() }
        val first = runBlocking { SyncEngine(f.deps, null, control1).runAll() }
        assertTrue(first.paused)
        assertEquals(1, first.uploaded)
        assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })

        // Retry/Resume worker runs with manual=true (all rules, no gate) and
        // must keep the completed record and only transfer the remaining file.
        val control2 = TransferControl()
        f.remote.beforePut = null
        val second = runBlocking { SyncEngine(f.deps, null, control2).runAll() }
        assertFalse(second.paused)
        assertFalse(second.cancelled)
        assertEquals(1, second.uploaded)
        assertEquals(0, second.errors)
        assertEquals(setOf("a.txt", "b.txt"), f.store.state.syncedFiles.map { it.relativePath }.toSet())
        assertArrayEquals("aaa".toByteArray(), f.remote.files.getValue("sync/a.txt"))
        assertArrayEquals("bbb".toByteArray(), f.remote.files.getValue("sync/b.txt"))
    }

    @Test
    fun encryptedUploadProgressIsMappedToPlaintextTotalAndNeverOverReports() {
        val f = EngineFixture()
        val root = f.tree()
        val pass = "correct horse battery staple"
        val plain = ByteArray(300) { (it % 251).toByte() }
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "secret.bin", plain, modified = 500L)
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking { SyncEngine(f.deps, tracker, TransferControl()).runAll() }
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertTrue("wire ciphertext is larger than plaintext", f.remote.files.getValue("vault/secret.bin.enc").size > plain.size)
        val uploadSnapshots = snapshots.filter {
            it.phase == SyncPhase.UPLOADING && it.currentRelativePath == "secret.bin"
        }
        assertTrue(uploadSnapshots.isNotEmpty())
        assertTrue(uploadSnapshots.all { it.currentFileTotal == plain.size.toLong() })
        assertTrue(uploadSnapshots.all { it.currentFileBytes in 0L..plain.size.toLong() })
        assertTrue(uploadSnapshots.all { (it.bytesTransferred ?: 0L) <= plain.size.toLong() })
        assertTrue(
            "upload progress must be monotonic",
            uploadSnapshots.map { it.currentFileBytes }.zipWithNext().all { (a, b) -> b >= a },
        )
        assertTrue(uploadSnapshots.any { it.currentFileBytes > 0L })
        val done = tracker.latest()
        assertEquals(SyncPhase.DONE, done.phase)
        assertEquals(plain.size.toLong(), done.bytesTotal)
        assertEquals(plain.size.toLong(), done.bytesTransferred)
    }

    @Test
    fun full200GetFallbackKeepsProgressMonotonic() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = IOException("connection reset")),
                )
            } else {
                // Server ignores Range on retry and sends the full 200 body again.
                RangeGetResult.Full(scriptedResponseBody(content))
            }
        }
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking { SyncEngine(f.deps, tracker, TransferControl()).runAll() }
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        val fileSnapshots = snapshots.filter { it.phase == SyncPhase.DOWNLOADING && it.currentRelativePath == "a.bin" }
        assertTrue(fileSnapshots.isNotEmpty())
        assertTrue(
            "full-200 fallback must not rewind progress: ${fileSnapshots.map { it.currentFileBytes }}",
            fileSnapshots.map { it.currentFileBytes }.zipWithNext().all { (a, b) -> b >= a },
        )
        assertEquals(content.size.toLong(), tracker.latest().bytesTransferred)
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
    }

    @Test
    fun throwingEngineProgressListenerNeverAbortsTransfers() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        val engine = SyncEngine(
            f.deps,
            progressListener = { throw IllegalStateException("listener boom") },
            control = TransferControl(),
        )
        val summary = runBlocking { engine.runAll() }
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertArrayEquals("hello".toByteArray(), f.remote.files.getValue("sync/a.txt"))
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
    }
}
