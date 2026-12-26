package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppState
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Regression tests for the final design/implementation review fixes. */
class FinalReviewFixesTest {

    private val day = 24L * 60 * 60 * 1000
    private val fixedNow = Instant.parse("2026-12-26T12:34:56Z").toEpochMilli()

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun stamp(ms: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(ms))

    private fun encryptBytes(plain: ByteArray, passphrase: String, format: String): ByteArray {
        val out = ByteArrayOutputStream()
        when (format) {
            "WDS4" -> FileCrypto.encryptPadded(
                ByteArrayInputStream(plain), out, passphrase, plain.size.toLong(),
            )
            else -> FileCrypto.encrypt(ByteArrayInputStream(plain), out, passphrase)
        }
        return out.toByteArray()
    }

    // ---- P0-1 post-upload baseline ------------------------------------------

    @Test
    fun uploadStoresRemoteBaselineAndSameSizeEditConflictsNextRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.lastModified["sync/a.txt"] = 500L

        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        val rec = f.store.state.syncedFiles.single()
        assertEquals("\"e1\"", rec.remoteEtag)
        assertEquals(500L, rec.remoteModified)

        // Same size + same mtime remote edit, only the ETag changed.
        f.remote.files["sync/a.txt"] = "NEW".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.conflicts)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.downloaded)
        assertEquals(LogOutcome.CONFLICTS, f.store.state.logs.last().outcome)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertArrayEquals("old".toByteArray(), (f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node).content)
    }

    @Test
    fun uploadBaselineBlocksLocalAndRemoteConcurrentEditOverwrite() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.lastModified["sync/a.txt"] = 500L
        assertEquals(1, sync(f.engine).uploaded)

        // Both sides edited (same size); ETag baseline detects remote change.
        node.content = "LOC".toByteArray()
        node.modified = 900L
        f.remote.files["sync/a.txt"] = "NEW".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        f.remote.lastModified["sync/a.txt"] = 500L
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertArrayEquals("LOC".toByteArray(), node.content)
    }

    @Test
    fun uploadBaselinePreventsDeleteRemotesOfChangedRemote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.lastModified["sync/a.txt"] = 500L
        assertEquals(1, sync(f.engine).uploaded)

        f.fs.delete(node)
        f.remote.files["sync/a.txt"] = "NEW".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        val restored = f.fs.children(root).single { it.name == "a.txt" }
        assertArrayEquals("NEW".toByteArray(), (restored as FakeLocalFs.Node).content)
    }

    @Test
    fun uploadWithoutStatKeepsNullBaselineAndDoesNotCrash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.statOverrides["sync/a.txt"] = null

        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        val rec = f.store.state.syncedFiles.single()
        assertNull(rec.remoteEtag)
        assertEquals(0L, rec.remoteModified)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.uploaded)
    }

    @Test
    fun conflictCopyUploadRecordStoresRemoteBaseline() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray())
        f.remote.etags["sync/c.txt"] = "\"ecanon\""
        f.remote.beforePut = { path ->
            if (path.contains("c.conflict-phone-")) {
                f.remote.etags[path] = "\"ecopy\""
                f.remote.lastModified[path] = 700L
            }
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        val copyRec = f.store.state.syncedFiles.single { it.relativePath.startsWith("c.conflict-phone-") }
        assertEquals("\"ecopy\"", copyRec.remoteEtag)
        assertEquals(700L, copyRec.remoteModified)
    }

    // ---- P0-2 one-way deletion propagation -----------------------------------

    @Test
    fun uploadOnlyPropagateDeletionsTrashesRemoteButReuploadsLocal() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", propagateDeletions = true)
        val localDeleted = f.fs.addFile(root, "deleted-local.txt", "old".toByteArray(), modified = 500L)
        val remoteGoneLocal = f.fs.addFile(root, "remote-gone.txt", "keep".toByteArray(), modified = 500L)
        f.remote.addFile("sync/deleted-local.txt", "old".toByteArray())
        val rec1 = f.record(rule, localDeleted, relativePath = "deleted-local.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        val rec2 = f.record(rule, remoteGoneLocal, relativePath = "remote-gone.txt", syncedAt = f.now - day, remoteSize = 4, localSize = 4, localModified = 500L)
        f.setState(listOf(rule), listOf(rec1, rec2))
        f.fs.delete(localDeleted)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertNull("local deletion should move the remote copy to trash", f.remote.files["sync/deleted-local.txt"])
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") && it.endsWith("-deleted-local.txt") })
        assertArrayEquals("keep".toByteArray(), f.remote.files["sync/remote-gone.txt"])
        assertTrue("upload-only must not trash local file on remote deletion", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(remoteGoneLocal.exists())
    }

    @Test
    fun downloadOnlyPropagateDeletionsTrashesLocalButNeverMutatesRemoteTrash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateDeletions = true)
        val remoteDeletedLocal = f.fs.addFile(root, "remote-deleted.txt", "old".toByteArray(), modified = 500L)
        val localDeletedNode = f.fs.addFile(root, "local-deleted.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/local-deleted.txt", "server".toByteArray())
        val recA = f.record(rule, remoteDeletedLocal, relativePath = "remote-deleted.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        val recB = f.record(rule, localDeletedNode, relativePath = "local-deleted.txt", syncedAt = f.now - day, remoteSize = 6, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(recA, recB))
        f.fs.delete(localDeletedNode)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertTrue("remote deletion trashes unchanged local copy", f.fs.children(root).none { it.name == "remote-deleted.txt" })
        val trashedLocal = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (trashedLocal as FakeLocalFs.Node).content)
        assertArrayEquals("server".toByteArray(), f.remote.files["sync/local-deleted.txt"])
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash") })
        assertTrue("download-only never MKCOLs remote trash", f.remote.ensuredCalls.none { it.contains(".wds-trash") })
        val redownloaded = f.fs.children(root).single { it.name == "local-deleted.txt" }
        assertArrayEquals("server".toByteArray(), (redownloaded as FakeLocalFs.Node).content)
    }

    // ---- P1-3 weak/non-strong ETags -----------------------------------------

    @Test
    fun weakOrMalformedEtagsNeverSentInReplaceUploadOrDelete() {
        val badEtags = listOf("W/\"e1\"", "*", "e1", "\"\"", "\"bad\"tag\"")
        for (etag in badEtags) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
            val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            f.remote.etags["sync/a.txt"] = etag
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 6, localSize = 6, localModified = 500L,
                remoteModified = 500L, remoteEtag = etag,
            )
            f.setState(listOf(rule), listOf(rec))
            node.content = "ABCDEF".toByteArray()
            node.modified = 900L

            val s = sync(f.engine)
            assertEquals("etag=$etag", 0, s.errors)
            assertEquals("etag=$etag", 1, s.uploaded)
            assertTrue("etag=$etag must use trash fallback, not putReplace", f.remote.putReplaceCalls.isEmpty())
            val call = f.remote.moveCalls.single()
            assertNull("etag=$etag", call.ifMatchEtag)
            assertArrayEquals("etag=$etag", "ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])
            assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })

            val d = EngineFixture()
            val rootD = d.tree()
            val ruleD = d.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
            val nodeD = d.fs.addFile(rootD, "gone.txt", "old".toByteArray(), modified = 500L)
            d.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
            d.remote.etags["sync/gone.txt"] = etag
            val recD = d.record(
                ruleD, nodeD, relativePath = "gone.txt", syncedAt = d.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, remoteEtag = etag,
            )
            d.setState(listOf(ruleD), listOf(recD))
            d.fs.delete(nodeD)
            val sd = sync(d.engine)
            assertEquals("etag=$etag", 0, sd.errors)
            val moveD = d.remote.moveCalls.single()
            assertNull("etag=$etag", moveD.ifMatchEtag)
            assertNull(d.remote.files["sync/gone.txt"])
            assertTrue(d.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        }
    }

    @Test
    fun weakOrMalformedEtagReplaceDownloadStartsFreshWithoutIfMatch() {
        val badEtags = listOf("W/\"e1\"", "*", "e1", "\"\"", "\"bad\"tag\"")
        for (etag in badEtags) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
            val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 600L)
            f.remote.etags["sync/a.txt"] = etag
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, remoteEtag = etag,
            )
            f.setState(listOf(rule), listOf(rec))

            val s = sync(f.engine)
            assertEquals("etag=$etag", 0, s.errors)
            assertEquals("etag=$etag", 1, s.downloaded)
            val call = f.remote.rangeGetCalls.single()
            assertEquals("etag=$etag", 0L, call.offset)
            assertNull("etag=$etag", call.ifMatchEtag)
            assertNull("etag=$etag", call.ifRangeEtag)
            val current = f.fs.children(root).single { it.name == "a.txt" }
            assertArrayEquals("etag=$etag", "NEW".toByteArray(), (current as FakeLocalFs.Node).content)
            val trashed = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
            assertArrayEquals("etag=$etag", "old".toByteArray(), (trashed as FakeLocalFs.Node).content)
        }
    }

    // ---- P1-4 shared retention across sibling rules -------------------------

    @Test
    fun sharedTrashKeepForeverProtectsSiblingRuleTrash() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val ruleZero = f.rule(id = "r0", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", include = listOf("jpg"), trashRetentionDays = 0)
        val rule30 = f.rule(id = "r30", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", include = listOf("png"), trashRetentionDays = 30)
        f.setState(listOf(ruleZero, rule30))
        val localOld = f.fs.addFile(root, ".wds-trash-${stamp(f.now - 40 * day)}-old.txt", "x".toByteArray(), modified = f.now - 40 * day)
        val remoteOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old.txt"
        f.remote.addFile(remoteOld, "r".toByteArray(), modified = f.now - 40 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue("keep-forever sibling must block local sweep", localOld.exists())
        assertNotNull("keep-forever sibling must block remote sweep", f.remote.files[remoteOld])
    }

    @Test
    fun sharedTrashRetentionUsesMaximumDays() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule30 = f.rule(id = "r30", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", include = listOf("jpg"), trashRetentionDays = 30)
        val rule60 = f.rule(id = "r60", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", include = listOf("png"), trashRetentionDays = 60)
        f.setState(listOf(rule30, rule60))
        val local45 = f.fs.addFile(root, ".wds-trash-${stamp(f.now - 45 * day)}-a.txt", "a".toByteArray(), modified = f.now - 45 * day)
        val local65 = f.fs.addFile(root, ".wds-trash-${stamp(f.now - 65 * day)}-b.txt", "b".toByteArray(), modified = f.now - 65 * day)
        val remote45 = "sync/.wds-trash/${stamp(f.now - 45 * day)}-a.txt"
        val remote65 = "sync/.wds-trash/${stamp(f.now - 65 * day)}-b.txt"
        f.remote.addFile(remote45, "a".toByteArray(), modified = f.now - 45 * day)
        f.remote.addFile(remote65, "b".toByteArray(), modified = f.now - 65 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue("45-day entry must be kept by 60-day sibling", local45.exists())
        assertFalse(local65.exists())
        assertNotNull(f.remote.files[remote45])
        assertNull(f.remote.files[remote65])
    }

    @Test
    fun differentRootsAndTreesDoNotShareTrashRetention() {
        val f = EngineFixture()
        val rootA = f.tree("primary:A")
        val rootB = f.tree("primary:B")
        f.now = fixedNow
        val ruleA = f.rule(id = "rA", mode = SyncMode.UPLOAD_ONLY, remotePath = "syncA", treeId = "primary:A", trashRetentionDays = 0)
        val ruleB = f.rule(id = "rB", mode = SyncMode.UPLOAD_ONLY, remotePath = "syncB", treeId = "primary:B", trashRetentionDays = 30)
        f.setState(listOf(ruleA, ruleB))
        val localA = f.fs.addFile(rootA, ".wds-trash-${stamp(f.now - 40 * day)}-a.txt", "a".toByteArray(), modified = f.now - 40 * day)
        val localB = f.fs.addFile(rootB, ".wds-trash-${stamp(f.now - 40 * day)}-b.txt", "b".toByteArray(), modified = f.now - 40 * day)
        val remoteA = "syncA/.wds-trash/${stamp(f.now - 40 * day)}-a.txt"
        val remoteB = "syncB/.wds-trash/${stamp(f.now - 40 * day)}-b.txt"
        f.remote.addFile(remoteA, "a".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(remoteB, "b".toByteArray(), modified = f.now - 40 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue(localA.exists())
        assertNotNull(f.remote.files[remoteA])
        assertFalse(localB.exists())
        assertNull(f.remote.files[remoteB])
    }

    // ---- P1-5 reserved names and stamp-only sweeps --------------------------

    @Test
    fun exactLocalWdsTrashIsSkippedEvenWithIncludeHidden() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", includeHidden = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, ".wds-trash", "user trash file".toByteArray(), modified = 500L)
        val sub = f.fs.addDir(root, "sub")
        f.fs.addFile(sub, ".wds-trash", "nested user trash".toByteArray(), modified = 500L)
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(setOf("sync/a.txt"), f.remote.files.keys)
    }

    @Test
    fun stampOnlySweepsLeaveUnknownOldEntriesUntouched() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        val localNotes = f.fs.addFile(root, ".wds-trash-notes", "notes".toByteArray(), modified = f.now - 40 * day)
        val localStamped = f.fs.addFile(root, ".wds-trash-${stamp(f.now - 40 * day)}-old.txt", "o".toByteArray(), modified = f.now - 40 * day)
        val remoteNotes = "sync/.wds-trash/notes.txt"
        f.remote.addFile(remoteNotes, "notes".toByteArray(), modified = f.now - 40 * day)
        val remoteStamped = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old.txt"
        f.remote.addFile(remoteStamped, "o".toByteArray(), modified = f.now - 40 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue(localNotes.exists())
        assertFalse(localStamped.exists())
        assertNotNull(f.remote.files[remoteNotes])
        assertNull(f.remote.files[remoteStamped])
    }

    // ---- P1-6 keep-both only for two-way ------------------------------------

    @Test
    fun keepBothConflictCopiesIgnoredForOneWayRules() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", keepBothConflictCopies = true)
        f.setState(listOf(rule))
        val local = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertArrayEquals("phone".toByteArray(), local.content)
        assertArrayEquals("server version".toByteArray(), f.remote.files["sync/c.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").contains("conflict-phone") })
        assertTrue(f.remote.files.keys.none { it.contains("conflict-phone") })
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.CONFLICTS, log.outcome)
        assertTrue(log.message.contains("conflict (kept both sides)"))

        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", keepBothConflictCopies = true)
        g.setState(listOf(ruleG))
        val localG = g.fs.addFile(rootG, "c.txt", "phone".toByteArray(), modified = 500L)
        g.remote.addFile("sync/c.txt", "server version".toByteArray())

        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        assertEquals(1, sg.conflicts)
        assertEquals(0, sg.uploaded)
        assertEquals(0, sg.downloaded)
        assertArrayEquals("phone".toByteArray(), localG.content)
        assertArrayEquals("server version".toByteArray(), g.remote.files["sync/c.txt"])
        assertTrue(g.fs.children(rootG).none { (it.name ?: "").contains("conflict-phone") })
    }

    // ---- P1-7 cancellation persistence --------------------------------------

    @Test
    fun cancelDuringSecondUploadPersistsFirstRecord() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "one".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "two".toByteArray(), modified = 500L)
        lateinit var job: Job
        f.remote.beforePut = { path -> if (path == "sync/a.txt") job.cancel() }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertNotNull(f.remote.files["sync/a.txt"])
        assertNull(f.remote.files["sync/b.txt"])
        assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })
    }

    @Test
    fun cancelDuringReplaceDownloadPersistsCompletedUploadRecord() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "new".toByteArray(), modified = 500L)
        val nodeB = f.fs.addFile(root, "b.txt", "local-old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/b.txt", "remote-new".toByteArray())
        val recB = f.record(
            rule, nodeB, relativePath = "b.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = nodeB.size, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(recB))
        lateinit var job: Job
        f.remote.beforeGet = { path -> if (path == "sync/b.txt") job.cancel() }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertNotNull(f.remote.files["sync/a.txt"])
        assertNotNull(f.store.state.syncedFiles.firstOrNull { it.relativePath == "a.txt" })
        assertArrayEquals("local-old".toByteArray(), nodeB.content)
    }

    @Test
    fun cancelDuringSweepStillPersistsCompletedRecords() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        lateinit var job: Job
        f.remote.onList = { dir -> if (dir == "sync/.wds-trash") job.cancel() }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertNotNull(f.remote.files["sync/a.txt"])
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
    }

    // ---- P1-8 unknown temp size ---------------------------------------------

    @Test
    fun unknownTempSizeWorksForKnownAndUnknownListingPlaintext() {
        for (knownListing in listOf(true, false)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", "abcdef".toByteArray())
            if (!knownListing) f.remote.listedSizes["sync/a.bin"] = -1L
            f.fs.reportUnknownSizeForTemps = true
            val s = sync(f.engine)
            assertEquals("known=$knownListing", 0, s.errors)
            assertEquals("known=$knownListing", 1, s.downloaded)
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("abcdef".toByteArray(), (local as FakeLocalFs.Node).content)
            val rec = f.store.state.syncedFiles.single()
            assertEquals(6L, rec.localSize)
            assertTrue(f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        }
    }

    @Test
    fun unknownTempSizeWorksForEncryptedWds3AndWds4Downloads() {
        val pass = "correct horse battery staple"
        for (format in listOf("WDS3", "WDS4")) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
                encryption = true, padEncryptedSizes = format == "WDS4", passphrase = pass,
            )
            f.setState(listOf(rule))
            val plain = "encrypted padded test payload".toByteArray()
            val cipher = encryptBytes(plain, pass, format)
            f.remote.addFile("vault/a.bin.enc", cipher)
            f.fs.reportUnknownSizeForTemps = true
            val s = sync(f.engine)
            assertEquals("format=$format", 0, s.errors)
            assertEquals("format=$format", 1, s.downloaded)
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("format=$format", plain, (local as FakeLocalFs.Node).content)
            val rec = f.store.state.syncedFiles.single()
            assertEquals("format=$format", plain.size.toLong(), rec.localSize)
            assertEquals("format=$format", cipher.size.toLong(), rec.remoteSize)
            assertTrue("format=$format", f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        }
    }

    // ---- P1-9 resolveConflicts robustness -----------------------------------

    @Test
    fun keepRemoteWorksWithMissingProfileOrUnreadablePassword() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.store.state = AppState(profiles = emptyList(), rules = listOf(rule), syncedFiles = listOf(rec))

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE)
        }
        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrNull())
        assertTrue(f.fs.children(root).none { it.name == "c.txt" })
        assertTrue(f.fs.children(root).any { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.store.state.syncedFiles.isEmpty())

        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val nodeG = g.fs.addFile(rootG, "c.txt", "abc".toByteArray(), modified = 500L)
        val recG = g.record(ruleG, nodeG, syncedAt = g.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        g.setState(listOf(ruleG), listOf(recG))
        g.secrets.unreadable += g.profile.encryptedPassword
        val resultG = runBlocking {
            g.engine.resolveConflicts(ruleG.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE)
        }
        assertTrue(resultG.isSuccess)
        assertEquals(1, resultG.getOrNull())
        assertTrue(g.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun keepLocalUnreadablePasswordReturnsClearErrorAndChangesNothing() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.secrets.unreadable += f.profile.encryptedPassword

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message.contains("cannot be read on this device"))
        assertTrue(message.contains("re-enter the password"))
        assertTrue(node.exists())
        assertArrayEquals("abc".toByteArray(), node.content)
        assertArrayEquals("server".toByteArray(), f.remote.files["sync/c.txt"])
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
    }

    @Test
    fun resolveConflictsIdentityChangeMidResolveKeepsRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val node = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.remote.onMove = { _, _ -> f.store.setRules(listOf(rule.copy(remotePath = "other"))) }

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(result.isSuccess)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)
    }

    @Test
    fun resolveConflictsFailsFastWhenSyncBusy() = runBlocking {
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
        val job = launch(Dispatchers.Default) { f.engine.runAll() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            val result = f.engine.resolveConflicts(
                rule.id, setOf("a.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE,
            )
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("already running"))
        } finally {
            release.countDown()
            job.join()
        }
    }

    // ---- P2-11 stream leaks / conflict orphan -------------------------------

    @Test
    fun conflictCopyOutputOpenFailureRemovesPartialCopyAndClosesInput() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true)
        f.setState(listOf(rule))
        val local = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray())
        f.fs.openOutputPredicate = { node, _ -> (node.name ?: "").startsWith("c.conflict-phone-") }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(1, s.conflicts)
        assertArrayEquals("phone".toByteArray(), local.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").contains("conflict-phone") })
        assertTrue(f.remote.files.keys.none { it.contains("conflict-phone") })
        assertEquals(0, f.fs.unclosedInputCount())
    }

    @Test
    fun localTrashCopyFallbackClosesInputWhenOutputFails() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.renameSupported = false
        f.fs.openOutputPredicate = { candidate, _ -> (candidate.name ?: "").startsWith(".wds-trash-") }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(node.exists())
        assertArrayEquals("old".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        assertEquals(0, f.fs.unclosedInputCount())
    }

    @Test
    fun downloadCopyFallbackClosesInputWhenOutputFails() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.fs.renameSupported = false
        f.fs.openOutputPredicate = { node, _ -> node.name == "a.txt" }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue(f.fs.children(root).none { it.name == "a.txt" })
        assertTrue(f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        assertEquals(0, f.fs.unclosedInputCount())
    }

    // ---- P2-12 padding fallback visibility ----------------------------------

    @Test
    fun paddingSkippedNoteLoggedOnlyForUnpaddedFallback() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val unknown = f.fs.addFile(root, "unknown.txt", "abc".toByteArray(), modified = 500L)
        unknown.sizeUnknown = true

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertTrue(f.store.state.logs.single().message.contains("size padding skipped for unknown.txt"))
        assertTrue(f.store.state.logs.single().message.contains("uploaded unpadded"))

        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        g.setState(listOf(ruleG))
        g.fs.addFile(rootG, "known.txt", "abc".toByteArray(), modified = 500L)
        val sg = sync(g.engine)
        assertEquals(1, sg.uploaded)
        assertFalse(g.store.state.logs.single().message.contains("size padding skipped"))
    }
}
