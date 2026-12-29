package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
