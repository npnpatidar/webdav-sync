package com.webdavsync

import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.RemoteStat
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Content-hash baselines and weak/missing ETag hardening regressions. */
class HashHardeningTest {

    private val day = 24L * 60 * 60 * 1000

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(text: String): String =
        ContentHash.sha256(ByteArrayInputStream(text.toByteArray()))

    // ---- A1/A3/A4/A6: model hash, records, migration ------------------------

    @Test
    fun plainUploadReplaceConflictCopyRecordsStoreLocalHash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)

        assertEquals(1, sync(f.engine).uploaded)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)

        // Replace-upload records the new local hash.
        node.content = "world!".toByteArray()
        node.modified = 900L
        assertEquals(1, sync(f.engine).uploaded)
        assertEquals(sha("world!"), f.store.state.syncedFiles.single().localHash)

        // Replace-download records the downloaded plaintext hash.
        f.remote.files["sync/a.txt"] = "REMOTE-NEW".toByteArray()
        f.remote.lastModified["sync/a.txt"] = 1_000L
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(sha("REMOTE-NEW"), f.store.state.syncedFiles.single().localHash)

        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true)
        g.setState(listOf(ruleG))
        g.fs.addFile(rootG, "c.txt", "phone".toByteArray(), modified = 500L)
        g.remote.addFile("sync/c.txt", "server version".toByteArray())
        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        val copyRec = g.store.state.syncedFiles.single { it.relativePath.startsWith("c.conflict-phone-") }
        assertEquals(sha("phone"), copyRec.localHash)
        val canonical = g.store.state.syncedFiles.single { it.relativePath == "c.txt" }
        assertEquals(sha("server version"), canonical.localHash)
    }

    @Test
    fun encryptedUploadsAndDownloadsStorePlaintextHashForWds3AndWds4() {
        val pass = "correct horse battery staple"
        for (padded in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
                encryption = true, padEncryptedSizes = padded, passphrase = pass,
            )
            f.setState(listOf(rule))
            f.fs.addFile(root, "secret.txt", "plain-secret".toByteArray(), modified = 500L)
            assertEquals("padded=$padded", 1, sync(f.engine).uploaded)
            assertEquals("padded=$padded", sha("plain-secret"), f.store.state.syncedFiles.single().localHash)

            val g = EngineFixture(remote = f.remote)
            g.tree("primary:DeviceB")
            val ruleG = g.rule(
                id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY,
                remotePath = "vault", encryption = true, padEncryptedSizes = padded,
                passphrase = pass,
            )
            g.setState(listOf(ruleG))
            assertEquals("padded=$padded", 1, sync(g.engine).downloaded)
            assertEquals("padded=$padded", sha("plain-secret"), g.store.state.syncedFiles.single().localHash)
        }
    }

    @Test
    fun migrationPopulatesMissingLocalHashForUnchangedLegacyRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 5, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"",
        )
        assertNull(rec.localHash)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        val migrated = f.store.state.syncedFiles.single()
        assertEquals(sha("hello"), migrated.localHash)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertEquals(0, sync(f.engine).uploaded)
        assertEquals(sha("hello"), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun legacyRecordWithoutHashAllowsReplaceAndStoresNewHash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "LOC".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = null,
        )
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        assertEquals(1, s.downloaded)
        val current = f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals("NEW".toByteArray(), current.content)
        assertEquals(sha("NEW"), f.store.state.syncedFiles.single().localHash)
        val trash = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") } as FakeLocalFs.Node
        assertArrayEquals("LOC".toByteArray(), trash.content)
    }

    // ---- A5/A6: hash verification before replaceDownloads -------------------

    @Test
    fun sameSizeSameMtimeLocalEditBeforeReplaceBecomesLateConflict() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        // Same size + same mtime local edit (metadata says unchanged).
        node.content = "LOC".toByteArray()

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.uploaded)
        assertEquals("LOC", String(node.content))
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.CONFLICTS, log.outcome)
        assertTrue(log.message.contains("changed since sync"))
        assertFalse(log.message.contains("changed since sync — kept both sides"))
        assertEquals("a.txt", log.conflicts.single().relativePath)
        val stored = f.store.state.syncedFiles.single()
        assertEquals("\"e1\"", stored.remoteEtag)
        assertEquals(500L, stored.remoteModified)
        assertEquals(sha("old"), stored.localHash)

        // Run 2 still conflicts; no overwrite/trash, baseline unchanged.
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.conflicts)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.uploaded)
        assertEquals("LOC", String(node.content))
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        val stored2 = f.store.state.syncedFiles.single()
        assertEquals("\"e1\"", stored2.remoteEtag)
        assertEquals(500L, stored2.remoteModified)
        assertEquals(sha("old"), stored2.localHash)
    }

    @Test
    fun lateConflictWithKeepBothCopiesResolvesKeepingBothSides() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, keepBothConflictCopies = true,
        )
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        node.content = "LOC".toByteArray()

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        assertEquals(1, s.uploaded)
        assertEquals(1, s.downloaded)
        val canonical = f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals("NEW".toByteArray(), canonical.content)
        val copy = f.fs.children(root).single { (it.name ?: "").contains("a.conflict-phone-") } as FakeLocalFs.Node
        assertArrayEquals("LOC".toByteArray(), copy.content)
        assertTrue(f.remote.files.keys.any { it.contains("a.conflict-phone-") })
        assertTrue(f.store.state.syncedFiles.any { it.relativePath.startsWith("a.conflict-phone-") })
    }

    @Test
    fun sameSizeSameMtimeLocalEditDuringReplaceDownloadHashGuardAborts() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.beforeGet = { path ->
            if (path == "sync/a.txt") {
                node.content = "LOC".toByteArray()
                // keep size 3 and mtime 500 unchanged: hash guard alone catches it
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertEquals("LOC", String(node.content))
        assertEquals(500L, node.modified)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        assertTrue(f.store.state.logs.single().message.contains("local file changed during download"))
        val stored = f.store.state.syncedFiles.single()
        assertEquals("\"e1\"", stored.remoteEtag)
        assertEquals(sha("old"), stored.localHash)
    }

    // ---- A7: deleteLocals hash guard -----------------------------------------

    @Test
    fun deleteLocalsHashMismatchKeepsLocalRemovesRecordAndNextRunUploads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))

        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.uploaded)
        assertEquals("NEW", String(node.content))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("local file content changed since sync"))

        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun deleteLocalsHashMismatchDownloadOnlyKeepsLocalWithoutRemoteMutation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))

        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertTrue("mismatched local file must be kept", node.exists())
        assertEquals("NEW", String(node.content))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.store.state.syncedFiles.isEmpty())

        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.uploaded)
        assertTrue("download-only keeps local file on later runs too", node.exists())
        assertEquals("NEW", String(node.content))
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.remote.moveCalls.isEmpty())
    }

    // ---- B1: expectedEtag on replace downloads ------------------------------

    @Test
    fun replaceDownloadsPassListingEtagAsExpectedResponseEtag() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "W/\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 600L, remoteEtag = "W/\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        val call = f.remote.rangeGetCalls.single()
        assertEquals("W/\"e2\"", call.expectedEtag)
        assertNull(call.ifMatchEtag)
        assertNull(call.ifRangeEtag)

        val g = EngineFixture()
        g.tree()
        val ruleG = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(ruleG))
        g.remote.addFile("sync/new.txt", "hello".toByteArray())
        assertEquals(1, sync(g.engine).downloaded)
        assertNull("plain new downloads must not require response ETag", g.remote.rangeGetCalls.single().expectedEtag)
    }

    @Test
    fun keepBothCanonicalRestorePassesListingEtagAsExpectedResponseEtag() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            keepBothConflictCopies = true,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)
        f.remote.etags["sync/c.txt"] = "\"e9\""
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        val canonicalCall = f.remote.rangeGetCalls.single { it.path == "sync/c.txt" }
        assertEquals("\"e9\"", canonicalCall.expectedEtag)
        assertEquals("\"e9\"", canonicalCall.ifMatchEtag)
    }

    // ---- B2: pre-mutation stat re-probe -------------------------------------

    @Test
    fun replaceUploadFallbackStatReprobeAbortsOnMismatchAndProceedsWhenUnchanged() {
        data class Case(val listingEtag: String?, val stat: RemoteStat?)
        val cases = listOf(
            Case(null, RemoteStat(7, 500L, null)),
            Case(null, RemoteStat(6, 600L, null)),
            Case(null, RemoteStat(null, 500L, null)),
            Case(null, null),
            Case("W/\"e1\"", RemoteStat(6, 500L, "W/\"e2\"")),
            Case("W/\"e1\"", RemoteStat(6, 500L, null)),
            Case("bad", RemoteStat(6, 500L, null)),
        )
        for (case in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
            val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            if (case.listingEtag != null) f.remote.etags["sync/a.txt"] = case.listingEtag
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 6, localSize = 6, localModified = 500L,
                remoteModified = 500L, remoteEtag = case.listingEtag, localHash = sha("ABCDEF"),
            )
            f.setState(listOf(rule), listOf(rec))
            f.remote.statOverrides["sync/a.txt"] = case.stat

            val s = sync(f.engine)
            assertEquals("case=$case", 1, s.errors)
            assertEquals("case=$case", 0, s.uploaded)
            assertTrue("case=$case", f.remote.moveCalls.isEmpty())
            assertTrue("case=$case", f.remote.putReplaceCalls.isEmpty())
            assertArrayEquals("case=$case", "abcdef".toByteArray(), f.remote.files["sync/a.txt"])
            assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
            val stored = f.store.state.syncedFiles.single()
            assertEquals("case=$case", case.listingEtag, stored.remoteEtag)
        }

        // Matching stat (listing weak etag + same size/mtime) proceeds with trash fallback.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "W/\"e1\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 6, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("ABCDEF"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.statOverrides["sync/a.txt"] = RemoteStat(6, 500L, "W/\"e1\"")
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(1, f.remote.moveCalls.size)
        assertNull(f.remote.moveCalls.single().ifMatchEtag)
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertArrayEquals("ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun deleteRemotesWeakEtagStatReprobeAbortsOnMismatchAndProceedsWhenUnchanged() {
        for (stat in listOf(
            RemoteStat(4, 500L, "W/\"e2\""),
            RemoteStat(3, 500L, "W/\"e2\""),
            RemoteStat(3, 500L, null),
            RemoteStat(4, 500L, null),
            null,
        )) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
            val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
            f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
            f.remote.etags["sync/gone.txt"] = "W/\"e1\""
            val rec = f.record(
                rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("old"),
            )
            f.setState(listOf(rule), listOf(rec))
            f.fs.delete(node)
            f.remote.statOverrides["sync/gone.txt"] = stat

            val s = sync(f.engine)
            assertEquals("stat=$stat", 1, s.errors)
            assertTrue("stat=$stat", f.remote.moveCalls.isEmpty())
            assertArrayEquals("stat=$stat", "old".toByteArray(), f.remote.files["sync/gone.txt"])
            assertEquals("stat=$stat", "gone.txt", f.store.state.syncedFiles.single().relativePath)
            assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        }

        // Listing omits ETag: size and known mtime are both required.
        for (stat in listOf(
            RemoteStat(null, 500L, null),
            RemoteStat(-1L, 500L, null),
            RemoteStat(3L, null, null),
            RemoteStat(3L, 0L, null),
            RemoteStat(3L, 600L, null),
        )) {
            val fn = EngineFixture()
            val rootN = fn.tree()
            val ruleN = fn.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
            val nodeN = fn.fs.addFile(rootN, "gone.txt", "old".toByteArray(), modified = 500L)
            fn.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
            fn.setState(listOf(ruleN), listOf(
                fn.record(
                    ruleN, nodeN, relativePath = "gone.txt", syncedAt = fn.now - day,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("old"),
                ),
            ))
            fn.fs.delete(nodeN)
            fn.remote.statOverrides["sync/gone.txt"] = stat
            val sn = sync(fn.engine)
            assertEquals("stat=$stat", 1, sn.errors)
            assertTrue("stat=$stat", fn.remote.moveCalls.isEmpty())
            assertArrayEquals("stat=$stat", "old".toByteArray(), fn.remote.files["sync/gone.txt"])
        }

        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/gone.txt"] = "W/\"e1\""
        val rec = f.record(
            rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        f.remote.statOverrides["sync/gone.txt"] = RemoteStat(3, 500L, "W/\"e1\"")
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, f.remote.moveCalls.size)
        assertNull(f.remote.moveCalls.single().ifMatchEtag)
        assertNull(f.remote.files["sync/gone.txt"])
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
    }

    @Test
    fun resolveConflictsKeepLocalWeakEtagStatReprobeChecksBeforeMove() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
        f.remote.etags["sync/c.txt"] = "W/\"e1\""
        f.store.setSynced(
            listOf(f.record(rule, node, relativePath = "c.txt", syncedAt = f.now - day, remoteSize = 6, localSize = 5, localModified = 500L, remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("phone"))),
        )
        f.remote.statOverrides["sync/c.txt"] = RemoteStat(6, 500L, "W/\"e2\"")
        val failed = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull()!!.message!!.contains("c.txt"))
        assertTrue(f.remote.moveCalls.isEmpty())
        assertArrayEquals("server".toByteArray(), f.remote.files["sync/c.txt"])
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)

        f.remote.statOverrides["sync/c.txt"] = RemoteStat(6, 500L, "W/\"e1\"")
        val ok = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(ok.isSuccess)
        assertEquals(1, f.remote.moveCalls.size)
        assertNull(f.remote.moveCalls.single().ifMatchEtag)
        assertNull(f.remote.files["sync/c.txt"])
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
    }

    // ---- P1 upload digest uses bytes actually uploaded ----------------------

    @Test
    fun uploadHashReflectsUploadedBytesWhenLocalEditedSameSizeMtimeDuringUpload() {
        // Plain non-spool upload: source stream snapshots old bytes, then the
        // live node is edited same-size+same-mtime before upload completes.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "a.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.remote.lastModified["sync/a.txt"] = 500L
        f.fs.onOpenInput = { opened ->
            if (opened.name == "a.txt") {
                opened.content = "NEW".toByteArray()
                opened.modified = 500L
            }
        }
        assertEquals(1, sync(f.engine).uploaded)
        assertEquals("NEW", String(node.content))
        val stored = f.store.state.syncedFiles.single()
        assertEquals(sha("OLD"), stored.localHash)
        assertFalse(stored.localHash == sha("NEW"))
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/a.txt"])

        // Next same-size remote edit sees local content no longer matches the
        // recorded hash baseline -> late conflict, never overwrite.
        f.fs.onOpenInput = null
        f.remote.files["sync/a.txt"] = "REM".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.conflicts)
        assertEquals(0, s2.downloaded)
        assertEquals(0, s2.uploaded)
        assertEquals("NEW", String(node.content))
        assertArrayEquals("REM".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })

        // Encrypted spool path: plaintext is spooled before PUT, then local is
        // edited same-size+same-mtime while PUT is in flight.
        val pass = "correct horse battery staple"
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
        )
        g.setState(listOf(ruleG))
        val nodeG = g.fs.addFile(rootG, "secret.txt", "OLD".toByteArray(), modified = 500L)
        g.remote.beforePut = { path ->
            if (path == "vault/secret.txt.enc") {
                nodeG.content = "NEW".toByteArray()
                nodeG.modified = 500L
            }
        }
        assertEquals(1, sync(g.engine).uploaded)
        assertEquals("NEW", String(nodeG.content))
        val storedG = g.store.state.syncedFiles.single()
        assertEquals(sha("OLD"), storedG.localHash)
        assertFalse(storedG.localHash == sha("NEW"))
    }

    @Test
    fun encryptedConflictCopyAndCanonicalRecordsStorePlaintextHash() {
        val pass = "correct horse battery staple"
        for (padded in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "vault",
                encryption = true, padEncryptedSizes = padded,
                keepBothConflictCopies = true, passphrase = pass,
            )
            f.setState(listOf(rule))
            f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
            // Server plaintext crosses the 4 KiB padding bucket, so its
            // ciphertext size differs from the local file's expected size.
            val serverText = if (padded) "server version".repeat(500) else "server version"
            val serverCipher = encryptPaddedOrPlain(serverText, pass, padded)
            f.remote.addFile("vault/c.txt.enc", serverCipher, modified = 500L)
            val s = sync(f.engine)
            assertEquals("padded=$padded", 0, s.errors)
            assertEquals("padded=$padded", 0, s.conflicts)
            val copyRec = f.store.state.syncedFiles.single { it.relativePath.startsWith("c.conflict-phone-") }
            assertEquals("padded=$padded", sha("phone"), copyRec.localHash)
            val canonical = f.store.state.syncedFiles.single { it.relativePath == "c.txt" }
            assertEquals("padded=$padded", sha(serverText), canonical.localHash)
        }
    }

    private fun encryptPaddedOrPlain(text: String, pass: String, padded: Boolean): ByteArray {
        val plain = text.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        if (padded) {
            com.webdavsync.crypto.FileCrypto.encryptPadded(
                ByteArrayInputStream(plain), out, pass, plain.size.toLong(),
            )
        } else {
            com.webdavsync.crypto.FileCrypto.encrypt(ByteArrayInputStream(plain), out, pass)
        }
        return out.toByteArray()
    }

    // ---- P1 expiry hash guard ------------------------------------------------

    @Test
    fun expiryHashGuardKeepsEditedOrUnreadableFileAndDeletesUnchanged() {
        // Same-size+same-mtime content edit: metadata matches, hash stops expiry.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.setState(listOf(rule), listOf(
            f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - 8 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, localHash = sha("old"),
            ),
        ))
        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(0, s1.deletedExpired)
        assertTrue("edited content must be kept by expiry hash guard", node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertTrue(f.store.state.logs.single().message.contains("content changed since sync"))

        // Unreadable hash: fail safe, keep file + record.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val nodeG = g.fs.addFile(rootG, "a.txt", "old".toByteArray(), modified = 500L)
        g.remote.addFile("sync/a.txt", "old".toByteArray(), modified = 500L)
        g.setState(listOf(ruleG), listOf(
            g.record(
                ruleG, nodeG, relativePath = "a.txt", syncedAt = g.now - 8 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, localHash = sha("old"),
            ),
        ))
        g.fs.failOpenInputForNames += "a.txt"
        val s2 = sync(g.engine)
        assertEquals(0, s2.errors)
        assertEquals(0, s2.deletedExpired)
        assertTrue(nodeG.exists())
        assertFalse(g.store.state.syncedFiles.single().tombstone)

        // Unchanged hash: expiry deletes and tombstones as before.
        val h = EngineFixture()
        val rootH = h.tree()
        val ruleH = h.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val nodeH = h.fs.addFile(rootH, "a.txt", "old".toByteArray(), modified = 500L)
        h.remote.addFile("sync/a.txt", "old".toByteArray(), modified = 500L)
        h.setState(listOf(ruleH), listOf(
            h.record(
                ruleH, nodeH, relativePath = "a.txt", syncedAt = h.now - 8 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, localHash = sha("old"),
            ),
        ))
        val s3 = sync(h.engine)
        assertEquals(0, s3.errors)
        assertEquals(1, s3.deletedExpired)
        assertFalse(nodeH.exists())
        assertTrue(h.store.state.syncedFiles.single().tombstone)
    }

    @Test
    fun expiryUsesMigratedHashToCatchSameRunEditAndStillDeletesUnchangedLegacy() {
        // Legacy null-hash expired record: migration snapshots the old hash at
        // run start, then an upload callback edits the file same-size+same-mtime
        // before expiry runs. Expiry must keep file + record, not tombstone.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7)
        val nodeOld = f.fs.addFile(root, "old.txt", "old".toByteArray(), modified = 500L)
        f.fs.addFile(root, "trigger.txt", "trigger".toByteArray(), modified = 500L)
        f.remote.addFile("sync/old.txt", "old".toByteArray(), modified = 500L)
        f.setState(listOf(rule), listOf(
            f.record(
                rule, nodeOld, relativePath = "old.txt", syncedAt = f.now - 8 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, localHash = null,
            ),
        ))
        f.remote.beforePut = { path ->
            if (path == "sync/trigger.txt") {
                nodeOld.content = "NEW".toByteArray()
                nodeOld.modified = 500L
            }
        }

        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.deletedExpired)
        assertTrue("edited expired file must be kept", nodeOld.exists())
        assertEquals("NEW", String(nodeOld.content))
        val kept = f.store.state.syncedFiles.single { it.relativePath == "old.txt" }
        assertFalse("edited expired file must not be tombstoned", kept.tombstone)
        assertEquals(sha("old"), kept.localHash)
        assertTrue(f.store.state.logs.single().message.contains("content changed since sync"))

        // Baseline: legacy null-hash expired file unchanged still expires and
        // deletes after migration snapshots its matching hash.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7)
        val nodeG = g.fs.addFile(rootG, "old.txt", "old".toByteArray(), modified = 500L)
        g.fs.addFile(rootG, "trigger.txt", "trigger".toByteArray(), modified = 500L)
        g.remote.addFile("sync/old.txt", "old".toByteArray(), modified = 500L)
        g.setState(listOf(ruleG), listOf(
            g.record(
                ruleG, nodeG, relativePath = "old.txt", syncedAt = g.now - 8 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
                remoteModified = 500L, localHash = null,
            ),
        ))

        val s2 = sync(g.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertEquals(1, s2.deletedExpired)
        assertFalse("unchanged legacy expired file must still be deleted", nodeG.exists())
        assertTrue(g.store.state.syncedFiles.single { it.relativePath == "old.txt" }.tombstone)
    }

    // ---- P1 migrated hashes guard same-run destructive operations -----------

    @Test
    fun legacyMigratedHashCatchesEditBeforeReplaceDownloadSameRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val nodeA = f.fs.addFile(root, "a.txt", "new".toByteArray(), modified = 500L)
        val nodeB = f.fs.addFile(root, "b.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/b.txt", "NEW".toByteArray(), modified = 600L)
        f.remote.etags["sync/b.txt"] = "\"e2\""
        val recB = f.record(
            rule, nodeB, relativePath = "b.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = null,
        )
        f.setState(listOf(rule), listOf(recB))
        f.remote.beforePut = { path ->
            if (path == "sync/a.txt") nodeB.content = "LOC".toByteArray()
        }
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.downloaded)
        assertEquals("LOC", String(nodeB.content))
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/b.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        val storedB = f.store.state.syncedFiles.single { it.relativePath == "b.txt" }
        assertEquals("\"e1\"", storedB.remoteEtag)
        assertEquals(sha("old"), storedB.localHash)
        assertNotNull(nodeA)
    }

    @Test
    fun legacyMigratedHashCatchesEditBeforeDeleteLocalsSameRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        f.fs.addFile(root, "a.txt", "new".toByteArray(), modified = 500L)
        val nodeB = f.fs.addFile(root, "b.txt", "old".toByteArray(), modified = 500L)
        val recB = f.record(
            rule, nodeB, relativePath = "b.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, localHash = null,
        )
        f.setState(listOf(rule), listOf(recB))
        f.remote.beforePut = { path ->
            if (path == "sync/a.txt") nodeB.content = "NEW".toByteArray()
        }
        val s1 = sync(f.engine)
        assertEquals(0, s1.errors)
        assertEquals(1, s1.uploaded)
        assertEquals("NEW", String(nodeB.content))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.store.state.syncedFiles.none { it.relativePath == "b.txt" })
        assertTrue(f.store.state.logs.single().message.contains("local file content changed since sync"))

        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/b.txt"])
    }

    // ---- P2 migration negative + extra guards -------------------------------

    @Test
    fun migrationNegativeCasesDoNotOverwriteOrHashChangedMetadata() {
        // Changed local metadata -> no migration.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.setState(listOf(rule), listOf(
            f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 5, localSize = 5, localModified = 500L,
                remoteModified = 500L, localHash = null,
            ),
        ))
        sync(f.engine)
        assertNull(f.store.state.syncedFiles.single().localHash)

        // Existing non-null hash is not overwritten by migration.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        val nodeG = g.fs.addFile(rootG, "a.txt", "hello".toByteArray(), modified = 500L)
        g.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        val sentinel = "f".repeat(64)
        g.setState(listOf(ruleG), listOf(
            g.record(
                ruleG, nodeG, relativePath = "a.txt", syncedAt = g.now - day,
                remoteSize = 5, localSize = 5, localModified = 500L,
                remoteModified = 500L, localHash = sentinel,
            ),
        ))
        sync(g.engine)
        assertEquals(sentinel, g.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun migratedPersistedHashTriggersLateConflictOnLaterSameSizeMtimeEdit() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = null,
        )
        f.setState(listOf(rule), listOf(rec))
        sync(f.engine)
        assertEquals(sha("old"), f.store.state.syncedFiles.single().localHash)

        node.content = "LOC".toByteArray()
        f.remote.files["sync/a.txt"] = "NEW".toByteArray()
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.conflicts)
        assertEquals(0, s2.downloaded)
        assertEquals("LOC", String(node.content))
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun keepBothHashUnavailableWithUnknownMetadataAbortsFailSafe() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            keepBothConflictCopies = true, propagateEdits = true,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        node.sizeUnknown = true
        f.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)
        f.remote.etags["sync/c.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "c.txt", syncedAt = f.now - day,
            remoteSize = 5, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("phone"),
        )
        f.setState(listOf(rule), listOf(rec))
        // 1st openInput is the canonical snapshot hash; make it unavailable.
        // The conflict-copy read (2nd call) still succeeds, then the restore
        // guard sees null hash + unknown metadata and aborts fail-safe.
        f.fs.openInputCallCount = 0
        f.fs.failOpenInputOnCall = 1

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.downloaded)
        assertEquals("phone", String(node.content))
        assertArrayEquals("server version".toByteArray(), f.remote.files["sync/c.txt"])
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("cannot confirm local file unchanged during download"))
        val canonical = f.store.state.syncedFiles.single { it.relativePath == "c.txt" }
        assertEquals("\"e1\"", canonical.remoteEtag)
        assertEquals(500L, canonical.remoteModified)
    }

    @Test
    fun strongEtagPathsDoNotRequireStatProbe() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/gone.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        f.remote.statOverrides["sync/gone.txt"] = null
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, f.remote.moveCalls.size)
        assertEquals("\"e1\"", f.remote.moveCalls.single().ifMatchEtag)
        assertTrue(f.remote.statCalls.none { it == "sync/gone.txt" })

        // Strong-ETag replace upload also uses If-Match without a stat probe.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val nodeG = g.fs.addFile(rootG, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        g.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        g.remote.etags["sync/a.txt"] = "\"e1\""
        g.setState(listOf(ruleG), listOf(
            g.record(
                ruleG, nodeG, relativePath = "a.txt", syncedAt = g.now - day,
                remoteSize = 6, localSize = 6, localModified = 500L,
                remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("ABCDEF"),
            ),
        ))
        g.remote.statOverrides["sync/a.txt"] = null
        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        assertEquals(1, sg.uploaded)
        assertEquals(listOf("sync/a.txt" to "\"e1\""), g.remote.putReplaceCalls)
        // Only the post-upload baseline stat runs; no pre-mutation stat probe.
        assertEquals(1, g.remote.statCalls.count { it == "sync/a.txt" })
        assertArrayEquals("ABCDEF".toByteArray(), g.remote.files["sync/a.txt"])
    }

    @Test
    fun resolveConflictsNoEtagStatReprobeRequiresConfirmedSizeAndMtime() {
        data class Case(val stat: RemoteStat?, val shouldSucceed: Boolean)
        val cases = listOf(
            Case(RemoteStat(7, 500L, null), false),      // size mismatch
            Case(RemoteStat(6, 600L, null), false),      // mtime mismatch
            Case(RemoteStat(6, null, null), false),      // missing mtime
            Case(null, false),                           // no stat
            Case(RemoteStat(6, 500L, null), true),       // confirmed
        )
        for (case in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            f.setState(listOf(rule))
            val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
            f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
            f.store.setSynced(
                listOf(f.record(rule, node, relativePath = "c.txt", syncedAt = f.now - day, remoteSize = 6, localSize = 5, localModified = 500L, remoteModified = 500L, localHash = sha("phone"))),
            )
            f.remote.statOverrides["sync/c.txt"] = case.stat
            val result = runBlocking {
                f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
            }
            assertEquals("case=$case", case.shouldSucceed, result.isSuccess)
            if (!case.shouldSucceed) {
                assertTrue("case=$case", f.remote.moveCalls.isEmpty())
                assertArrayEquals("case=$case", "server".toByteArray(), f.remote.files["sync/c.txt"])
            } else {
                assertEquals("case=$case", 1, f.remote.moveCalls.size)
                assertNull("case=$case", f.remote.moveCalls.single().ifMatchEtag)
                assertNull("case=$case", f.remote.files["sync/c.txt"])
            }
        }
    }
}
