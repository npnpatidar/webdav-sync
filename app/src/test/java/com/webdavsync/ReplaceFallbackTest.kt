package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ContentHash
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** Replace-existing copy backup/promote fallback when provider rename is unsupported. */
class ReplaceFallbackTest {

    private val day = 24L * 60 * 60 * 1000

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(bytes: ByteArray): String =
        ContentHash.sha256(ByteArrayInputStream(bytes))

    private fun tempName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-part-" + SyncEngine.resumeKeyFor(ruleId, relativePath, remotePath)

    private fun sidecarName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-resume-" + SyncEngine.resumeKeyFor(ruleId, relativePath, remotePath)

    private fun assertNoDownloadResidue(f: EngineFixture) {
        assertTrue(
            "no temp/sidecar residue",
            f.fs.allNodes.none {
                it.existsFlag && ((it.name ?: "").startsWith(".wds-part-") ||
                    (it.name ?: "").startsWith(".wds-resume-"))
            },
        )
    }

    @Test
    fun replaceDownloadSucceedsWithCopyBackupAndCopyPromoteWhenRenameUnsupported() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "old-data".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val new = "new-remote-content".toByteArray()
        f.remote.addFile("sync/a.txt", new)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = old.size.toLong(), localSize = old.size.toLong(), localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        val current = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(new, (current as FakeLocalFs.Node).content)
        val trashed = f.fs.children(root).single {
            (it.name ?: "").startsWith(".wds-trash-") && it.name!!.endsWith("-a.txt")
        }
        assertArrayEquals("old content preserved in local trash", old, (trashed as FakeLocalFs.Node).content)
        assertFalse("original must be removed only after verified trash copy", node.exists())
        assertNoDownloadResidue(f)
        val record = f.store.state.syncedFiles.single()
        assertEquals(sha(new), record.localHash)
        assertEquals(new.size.toLong(), record.localSize)
        assertEquals(current.uri, record.localUri)
        assertTrue(f.fs.unclosedInputCount() == 0)
    }

    @Test
    fun keepBothConflictCanonicalRestoreSucceedsWhenRenameUnsupported() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        val serverContent = "server version 1234".toByteArray()
        f.remote.addFile("sync/c.txt", serverContent)
        f.remote.etags["sync/c.txt"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L && f.remote.rangeGetCalls.size == 1) {
                com.webdavsync.sync.RangeGetResult.Full(
                    scriptedResponseBody(serverContent, deliverBytes = 5, error = IOException("reset")),
                )
            } else {
                null
            }
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertEquals(listOf(0L, 5L), f.remote.rangeGetCalls.map { it.offset })
        val restored = f.fs.children(root).single { it.isFile && it.name == "c.txt" }
        assertArrayEquals(serverContent, (restored as FakeLocalFs.Node).content)
        val trashed = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("phone".toByteArray(), (trashed as FakeLocalFs.Node).content)
        val phoneRemote = f.remote.files.keys.single {
            it.startsWith("sync/c.conflict-phone-") && it.endsWith(".txt")
        }
        assertArrayEquals("phone".toByteArray(), f.remote.files[phoneRemote])
        assertNoDownloadResidue(f)
    }

    @Test
    fun promotionCopyFailureRestoresOldFileAndReportsError() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val new = "abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", new)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        var failedOnce = false
        f.fs.openOutputPredicate = { target, mode ->
            if (target.name == "a.txt" && mode == "wt" && !failedOnce) {
                failedOnce = true
                true
            } else {
                false
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        val restored = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals("previous file restored", old, (restored as FakeLocalFs.Node).content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("previous file restored"))
        assertTrue(msg.contains("a.txt"))
    }

    @Test
    fun failedPromotionAndRestoreLeavesBackupSafelyInTrash() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val new = "abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", new)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        // Target creation works, but writing either the promoted replacement
        // or the copy-back restore fails.
        f.fs.failOpenOutputForNames += "a.txt"

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        val children = f.fs.children(root)
        assertTrue("target must not exist after failed restore", children.none { it.name == "a.txt" })
        val backup = children.single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals(old, (backup as FakeLocalFs.Node).content)
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("safely in trash"))
        assertTrue(msg.contains(backup.name!!))
        assertFalse(msg.contains("previous file restored"))
    }

    @Test
    fun unknownSizeExistingWithRenameUnsupportedFailsSafelyWithoutDeletingOriginal() {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val new = "abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", new)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        // Size becomes unknown after planning but before the replace backup.
        f.remote.beforeGet = { path -> if (path == "sync/a.txt") node.sizeUnknown = true }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("original must survive", node.exists())
        assertArrayEquals(old, node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("could not back up existing a.txt"))
        assertTrue(msg.contains("unknown"))
    }

    // ---- consolidated review fixes (A4/A7/A9) -------------------------------

    private fun replaceFixture(renameSupported: Boolean = false): Triple<EngineFixture, FakeLocalFs.Node, String> {
        val f = EngineFixture()
        val root = f.tree()
        f.fs.renameSupported = renameSupported
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "old-data".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val new = "new-remote-content".toByteArray()
        f.remote.addFile("sync/a.txt", new)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                    remoteSize = old.size.toLong(), localSize = old.size.toLong(),
                    localModified = 500L, remoteModified = 500L, remoteEtag = "\"e1\"",
                    localHash = sha(old),
                ),
            ),
        )
        return Triple(f, node, "new-remote-content")
    }

    @Test
    fun backupCopyFallbackCorruptedContentKeepsOriginal() {
        val (f, node, _) = replaceFixture()
        val root = f.fs.roots.values.single()
        f.fs.afterOutputClosed = { n ->
            if ((n.name ?: "").startsWith(".wds-trash-")) {
                val corrupted = n.content.copyOf()
                if (corrupted.isNotEmpty()) {
                    corrupted[0] = (corrupted[0].toInt() xor 0x01).toByte()
                }
                n.content = corrupted
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("original must survive mismatched trash copy", node.exists())
        assertArrayEquals("old-data".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("could not back up existing a.txt"))
        assertTrue(msg.contains("content does not match original"))
    }

    @Test
    fun backupCopyFallbackWriteFailureKeepsOriginal() {
        val (f, node, _) = replaceFixture()
        val root = f.fs.roots.values.single()
        f.fs.openOutputPredicate = { target, _ ->
            (target.name ?: "").startsWith(".wds-trash-")
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("original must survive failed trash copy", node.exists())
        assertArrayEquals("old-data".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("could not back up existing a.txt"))
    }

    @Test
    fun cancellationDuringReplacePromoteRestoresBackupAndResumesCompletePairWithoutGet() = runBlocking {
        val (f, node, newText) = replaceFixture()
        val root = f.fs.roots.values.single()
        val new = newText.toByteArray()
        val rule = f.store.state.rules.single()
        val stableName = tempName(rule.id, "a.txt", "sync/a.txt")
        lateinit var job: Job
        var completeOpens = 0
        f.fs.onOpenInput = { n ->
            if (n.name == stableName && n.content.size == new.size) {
                completeOpens++
                if (completeOpens == 2) job.cancel()
            }
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)

        // NonCancellable restore put the old file back, and the complete pair
        // is kept for the next run's promotion.
        val restored = f.fs.children(root).single { it.isFile && it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals("old-data".toByteArray(), restored.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        val temp = f.fs.children(root).single { it.name == stableName } as FakeLocalFs.Node
        assertArrayEquals(new, temp.content)
        assertNotNull(f.fs.children(root).firstOrNull { it.name == sidecarName(rule.id, "a.txt", "sync/a.txt") })
        assertEquals(sha("old-data".toByteArray()), f.store.state.syncedFiles.single().localHash)
        // The provider copy-back restore rewrote the old file: put its mtime
        // back to the recorded snapshot so the next run sees it unchanged.
        restored.modified = 500L

        f.fs.onOpenInput = null
        f.fs.afterOutputClosed = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertTrue("complete adopted temp promotes without GET", f.remote.rangeGetCalls.isEmpty())
        val final = f.fs.children(root).single { it.isFile && it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals(new, final.content)
        val trash = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old-data".toByteArray(), (trash as FakeLocalFs.Node).content)
        assertNoDownloadResidue(f)
    }

    @Test
    fun backupCopySourceChangedDuringCopyKeepsCurrentOriginal() {
        val (f, node, _) = replaceFixture()
        val root = f.fs.roots.values.single()
        f.fs.afterOutputClosed = { n ->
            if ((n.name ?: "").startsWith(".wds-trash-")) {
                node.content = "XXXX-data".toByteArray()
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("original must not be deleted after concurrent change", node.exists())
        assertArrayEquals("XXXX-data".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertNoDownloadResidue(f)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("content does not match original"))
    }
}
