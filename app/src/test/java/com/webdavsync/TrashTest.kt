package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferProgressTracker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Trash / retention behavior for destructive operations (HANDOFF §10.2). */
class TrashTest {

    private val day = 24L * 60 * 60 * 1000
    private val fixedNow = Instant.parse("2026-12-26T12:34:56Z").toEpochMilli()

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun stamp(ms: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(ms))

    private fun conflictRecord(
        rule: FolderRule,
        node: FakeLocalFs.Node,
        relativePath: String,
        syncedAt: Long,
        localSize: Long = node.size,
        localModified: Long = node.modified,
        remoteSize: Long = node.size,
    ): SyncedFileRecord = SyncedFileRecord(
        localUri = node.uri,
        ruleId = rule.id,
        relativePath = relativePath,
        syncedAtEpochMs = syncedAt,
        direction = "UPLOAD",
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
    )

    // ---- local trash ---------------------------------------------------------

    @Test
    fun deletionPropagationMovesLocalFileToHiddenTrashSibling() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone-remote.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue(f.fs.children(root).none { it.name == "gone-remote.txt" })
        val trashed = f.fs.children(root).single { it.name == ".wds-trash-${stamp(f.now)}-gone-remote.txt" }
        assertArrayEquals("old".toByteArray(), (trashed as FakeLocalFs.Node).content)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun localTrashFallsBackToCopyThenDeleteWhenRenameUnsupported() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        f.fs.renameSupported = false
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertFalse("original is removed only after the copy succeeded", node.exists())
        val trashed = f.fs.children(root).single { it.name == ".wds-trash-${stamp(f.now)}-gone.txt" }
        assertArrayEquals("old".toByteArray(), (trashed as FakeLocalFs.Node).content)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun localTrashCopyFailureKeepsOriginalAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        f.fs.renameSupported = false
        f.fs.failOpenInputForNames += "gone.txt"
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(node.exists())
        assertArrayEquals("old".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("delete local gone.txt failed"))
    }

    @Test
    fun localTrashNeverDeletesOriginalIfCopyCannotBeConfirmed() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        f.fs.renameSupported = false
        f.fs.deleteFailsForNames += "gone.txt"
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(node.exists())
        assertTrue("partial trash copy is cleaned up", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
    }

    @Test
    fun localTrashCollisionUsesUniqueSuffix() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val existingName = ".wds-trash-${stamp(f.now)}-gone.txt"
        val blocker = f.fs.addFile(root, existingName, "existing".toByteArray(), modified = 500L)
        val blocker2 = f.fs.addFile(root, "$existingName-2", "second".toByteArray(), modified = 500L)
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertArrayEquals("existing".toByteArray(), blocker.content)
        assertArrayEquals("second".toByteArray(), blocker2.content)
        val moved = f.fs.children(root).single {
            it !== blocker && it !== blocker2 && (it.name ?: "").startsWith("$existingName-")
        }
        assertEquals("$existingName-3", moved.name)
        assertArrayEquals("old".toByteArray(), (moved as FakeLocalFs.Node).content)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    // ---- remote trash --------------------------------------------------------

    @Test
    fun remoteDeleteMovesToRemoteTrashWithIfMatchAndFailsSafely() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        f.remote.etags["sync/gone.txt"] = "\"etag-del\""
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)

        assertEquals(0, sync(f.engine).errors)
        val expectedDest = "sync/.wds-trash/${stamp(f.now)}-gone.txt"
        val call = f.remote.moveCalls.single()
        assertEquals("sync/gone.txt", call.from)
        assertEquals(expectedDest, call.to)
        assertEquals("\"etag-del\"", call.ifMatchEtag)
        assertTrue("sync/.wds-trash" in f.remote.ensuredCalls)
        assertNull(f.remote.files["sync/gone.txt"])
        assertArrayEquals("old".toByteArray(), f.remote.files[expectedDest])
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun remoteDeleteMoveFalseKeepsRemoteAndRecordAndLogsError() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        f.remote.moveResultOverride = false

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertArrayEquals("old".toByteArray(), f.remote.files["sync/gone.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("delete remote gone.txt failed"))
        assertTrue(log.message.contains("trash"))
    }

    @Test
    fun remoteDeleteMoveExceptionKeepsRemoteAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        f.remote.failMove = { _, _ -> IOException("MOVE 500") }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertArrayEquals("old".toByteArray(), f.remote.files["sync/gone.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.single().message.contains("MOVE 500"))
    }

    @Test
    fun remoteTrashCollisionRetriesWithUniqueSuffix() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val baseDest = "sync/.wds-trash/${stamp(f.now)}-gone.txt"
        f.remote.addFile(baseDest, "blocker".toByteArray())
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(2, f.remote.moveCalls.size)
        assertEquals(baseDest, f.remote.moveCalls[0].to)
        val movedDest = f.remote.moveCalls[1].to
        assertEquals("$baseDest-2", movedDest)
        assertArrayEquals("blocker".toByteArray(), f.remote.files[baseDest])
        assertArrayEquals("old".toByteArray(), f.remote.files[movedDest])
        assertNull(f.remote.files["sync/gone.txt"])
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun replaceUploadsNoEtagMovesOldRemoteToTrashBeforeCreate() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "oldold".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "oldold".toByteArray())
        val rec = conflictRecord(rule, node, "a.txt", f.now - day, localSize = 6, localModified = 500L, remoteSize = 6)
        f.setState(listOf(rule), listOf(rec))
        node.content = "newnew".toByteArray()
        node.modified = 900L

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertArrayEquals("newnew".toByteArray(), f.remote.files["sync/a.txt"])
        val trashed = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertTrue(trashed.endsWith("-a.txt"))
        assertArrayEquals("oldold".toByteArray(), f.remote.files[trashed])
        val call = f.remote.moveCalls.single()
        assertEquals("sync/a.txt", call.from)
        assertNull(call.ifMatchEtag)
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertEquals(6L, f.store.state.syncedFiles.single().remoteSize)
    }

    @Test
    fun replaceUploadsNoEtagMoveFailureLeavesRemoteUntouchedAndSkipsPut() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "oldold".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "oldold".toByteArray())
        val rec = conflictRecord(rule, node, "a.txt", f.now - day, localSize = 6, localModified = 500L, remoteSize = 6)
        f.setState(listOf(rule), listOf(rec))
        node.content = "newnew".toByteArray()
        node.modified = 900L
        var putCalled = false
        f.remote.beforePut = { putCalled = true }
        f.remote.failMove = { _, _ -> IOException("MOVE 409") }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertFalse(putCalled)
        assertArrayEquals("oldold".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.single().message.contains("propagate upload a.txt failed"))
    }

    @Test
    fun replaceDownloadKeepsOldFileInLocalTrashOnSuccess() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        val rec = conflictRecord(rule, node, "a.txt", f.now - day, localSize = 3, localModified = 500L, remoteSize = 3)
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        val children = f.fs.children(root)
        val current = children.single { it.name == "a.txt" }
        assertArrayEquals("abcdef".toByteArray(), (current as FakeLocalFs.Node).content)
        val trashed = children.single { (it.name ?: "").startsWith(".wds-trash-") && it.name!!.endsWith("-a.txt") }
        assertArrayEquals("abc".toByteArray(), (trashed as FakeLocalFs.Node).content)
    }

    @Test
    fun replaceDownloadRestoresBackupWhenPromoteFails() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        val rec = conflictRecord(rule, node, "a.txt", f.now - day, localSize = 3, localModified = 500L, remoteSize = 3)
        f.setState(listOf(rule), listOf(rec))
        f.fs.renameOverride = { renamed, newName ->
            if (newName == "a.txt" && (renamed.name ?: "").startsWith(".wds-part-")) false else null
        }
        f.fs.createFileFailsForNames += "a.txt"

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val children = f.fs.children(root)
        val restored = children.single()
        assertEquals("a.txt", restored.name)
        assertArrayEquals("abc".toByteArray(), (restored as FakeLocalFs.Node).content)
        assertTrue(f.store.state.logs.single().message.contains("previous file restored"))
    }

    // ---- conflict resolution -------------------------------------------------

    @Test
    fun resolveConflictsKeepLocalFailureKeepsRemoteAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val localNode = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        f.store.setSynced(listOf(f.record(rule, localNode, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)))
        f.remote.failMove = { _, _ -> IOException("MOVE boom") }

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("c.txt"))
        assertArrayEquals("0123456789".toByteArray(), f.remote.files["sync/c.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("c.txt"))
    }

    @Test
    fun resolveConflictsKeepRemoteFailureKeepsLocalAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val localNode = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        f.store.setSynced(listOf(f.record(rule, localNode, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)))
        f.fs.renameSupported = false
        f.fs.failOpenInputForNames += "c.txt"

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE)
        }
        assertTrue(result.isFailure)
        assertTrue(localNode.exists())
        assertArrayEquals("abc".toByteArray(), localNode.content)
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.single().message.contains("Could not move to trash"))
    }

    @Test
    fun resolveConflictsPartialFailureRemovesOnlySucceededRecords() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val local1 = f.fs.addFile(root, "c1.txt", "one".toByteArray(), modified = 500L)
        val local2 = f.fs.addFile(root, "c2.txt", "two".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c1.txt", "server one".toByteArray())
        f.remote.addFile("sync/c2.txt", "server two".toByteArray())
        f.store.setSynced(
            listOf(
                f.record(rule, local1, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L),
                f.record(rule, local2, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L),
            ),
        )
        f.remote.failMove = { from, _ -> if (from == "sync/c2.txt") IOException("MOVE c2 failed") else null }

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c1.txt", "c2.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(result.isFailure)
        assertNull(f.remote.files["sync/c1.txt"])
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") && it.endsWith("-c1.txt") })
        assertArrayEquals("server two".toByteArray(), f.remote.files["sync/c2.txt"])
        assertEquals("c2.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.single().message.contains("c2.txt"))
    }

    // ---- listing exclusions --------------------------------------------------

    @Test
    fun trashEntriesAreExcludedEvenWhenIncludeHiddenIsOn() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", includeHidden = true)
        f.setState(listOf(rule))
        val localTrashName = ".wds-trash-${stamp(f.now - 40 * day)}-old.txt"
        f.fs.addFile(root, localTrashName, "old local".toByteArray(), modified = f.now)
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        f.remote.addFile("sync/.wds-trash/${stamp(f.now - 40 * day)}-trashed.txt", "trashed".toByteArray())
        f.remote.addFile("sync/.hidden-remote", "hidden".toByteArray())
        f.remote.addFile("sync/b.txt", "b".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(2, s.downloaded)
        assertArrayEquals("a".toByteArray(), f.remote.files["sync/a.txt"])
        assertNull("local trash must never be uploaded", f.remote.files["sync/$localTrashName"])
        assertTrue(f.fs.children(root).none { it.name?.contains("trashed.txt") == true })
        assertArrayEquals("hidden".toByteArray(), (f.fs.children(root).single { it.name == ".hidden-remote" } as FakeLocalFs.Node).content)
        assertArrayEquals("b".toByteArray(), (f.fs.children(root).single { it.name == "b.txt" } as FakeLocalFs.Node).content)
    }

    @Test
    fun remoteFileNamedWdsTrashIsAlsoExcluded() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", includeHidden = true)
        f.setState(listOf(rule))
        f.remote.addFile("sync/.wds-trash", "not a folder".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.errors)
        assertTrue(f.fs.allNodes.none { it.name == ".wds-trash" && it.exists() })
    }

    // ---- retention sweeps ----------------------------------------------------

    @Test
    fun localTrashRetentionSweepRemovesOldKeepsNewAndZeroKeepsForever() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 30)
        f.setState(listOf(rule))
        val oldStamp = stamp(f.now - 40 * day)
        val newStamp = stamp(f.now - 1 * day)
        val oldFile = f.fs.addFile(root, ".wds-trash-$oldStamp-old.txt", "o".toByteArray(), modified = f.now - 40 * day)
        val newFile = f.fs.addFile(root, ".wds-trash-$newStamp-new.txt", "n".toByteArray(), modified = f.now - 1 * day)
        val notesFile = f.fs.addFile(root, ".wds-trash-bad-old.txt", "x".toByteArray(), modified = f.now - 40 * day)
        val fallbackNew = f.fs.addFile(root, ".wds-trash-bad-new.txt", "y".toByteArray(), modified = f.now - 1 * day)
        val nestedDir = f.fs.addDir(root, "sub")
        val nestedOld = f.fs.addFile(nestedDir, ".wds-trash-$oldStamp-nested.txt", "z".toByteArray(), modified = f.now - 40 * day)
        val normal = f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertFalse(oldFile.exists())
        assertTrue("files without a valid engine stamp must never be swept", notesFile.exists())
        assertFalse(nestedOld.exists())
        assertTrue(newFile.exists())
        assertTrue(fallbackNew.exists())
        assertTrue(normal.exists())
        assertArrayEquals("a".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.files.keys.none { it.contains(".wds-trash") })

        // 0 = keep trash forever (old entries survive a later run).
        val zeroOld = f.fs.addFile(root, ".wds-trash-$oldStamp-zero.txt", "q".toByteArray(), modified = f.now - 40 * day)
        f.store.setRules(listOf(rule.copy(trashRetentionDays = 0)))
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertTrue(zeroOld.exists())
    }

    @Test
    fun remoteTrashRetentionSweepUsesStampOnly() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 30)
        f.setState(listOf(rule))
        val oldPath = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old.txt"
        val newPath = "sync/.wds-trash/${stamp(f.now - 1 * day)}-new.txt"
        val legacyOldPath = "sync/.wds-trash/legacy-old.txt"
        val legacyUnknownPath = "sync/.wds-trash/legacy-unknown.txt"
        f.remote.addFile(oldPath, "old".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(newPath, "new".toByteArray(), modified = f.now - 1 * day)
        f.remote.addFile(legacyOldPath, "legacy old".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(legacyUnknownPath, "legacy unknown".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNull(f.remote.files[oldPath])
        assertArrayEquals("new".toByteArray(), f.remote.files[newPath])
        assertArrayEquals(
            "entries without an engine stamp are never deleted",
            "legacy old".toByteArray(),
            f.remote.files[legacyOldPath],
        )
        assertArrayEquals("no stamp and no mtime must be kept safely", "legacy unknown".toByteArray(), f.remote.files[legacyUnknownPath])

        // Disabled rules never sweep.
        val disabledOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-disabled.txt"
        f.remote.addFile(disabledOld, "d".toByteArray(), modified = f.now - 40 * day)
        f.store.setRules(listOf(rule.copy(enabled = false)))
        sync(f.engine)
        assertNotNull(f.remote.files[disabledOld])

        // 0 = keep trash forever.
        f.store.setRules(listOf(rule.copy(trashRetentionDays = 0)))
        val foreverOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-forever.txt"
        f.remote.addFile(foreverOld, "f".toByteArray(), modified = f.now - 40 * day)
        val s3 = sync(f.engine)
        assertEquals(0, s3.errors)
        assertNotNull(f.remote.files[foreverOld])
    }

    @Test
    fun remoteTrashSweepAgesByStampNotLastModified() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 30)
        f.setState(listOf(rule))
        val freshStampOldMtime = "sync/.wds-trash/${stamp(f.now - 1 * day)}-fresh-oldmtime.txt"
        val oldStampRecentMtime = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old-recentmtime.txt"
        val freshStampCollisionSuffix = "sync/.wds-trash/${stamp(f.now - 1 * day)}-fresh-2.txt-2"
        val oldStampCollisionSuffix = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old-2.txt-2"
        f.remote.addFile(freshStampOldMtime, "fresh".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(oldStampRecentMtime, "old".toByteArray(), modified = f.now - 1 * day)
        f.remote.addFile(freshStampCollisionSuffix, "fresh suffix".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(oldStampCollisionSuffix, "old suffix".toByteArray(), modified = f.now - 1 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertArrayEquals(
            "fresh trash stamp must win over old server mtime",
            "fresh".toByteArray(),
            f.remote.files[freshStampOldMtime],
        )
        assertNull("old trash stamp must expire even with recent mtime", f.remote.files[oldStampRecentMtime])
        assertArrayEquals("fresh collision suffix still parses stamp", "fresh suffix".toByteArray(), f.remote.files[freshStampCollisionSuffix])
        assertNull("old collision suffix still parses stamp", f.remote.files[oldStampCollisionSuffix])
    }

    @Test
    fun sameRunPropagationOfOldMtimeRemoteFileIsNotSwept() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = f.now - 40 * day)
        val rec = f.record(rule, node, relativePath = "gone.txt", syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        val expectedTrash = "sync/.wds-trash/${stamp(f.now)}-gone.txt"
        assertArrayEquals(
            "file trashed this run must survive the same run's retention sweep",
            "old".toByteArray(),
            f.remote.files[expectedTrash],
        )
        assertNull(f.remote.files["sync/gone.txt"])
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun remoteTrashSweepCapIgnoresFreshEntries() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        repeat(250) { i ->
            f.remote.addFile(
                "sync/.wds-trash/${stamp(f.now)}-fresh$i.txt",
                "n".toByteArray(),
                modified = f.now,
            )
        }
        val oldStamp = stamp(f.now - 40 * day)
        repeat(3) { i ->
            f.remote.addFile("sync/.wds-trash/$oldStamp-old$i.txt", "o".toByteArray(), modified = f.now - 40 * day)
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(250, f.remote.files.keys.count { it.contains("-fresh") })
        assertEquals(0, f.remote.files.keys.count { it.contains("-old") })
    }

    @Test
    fun remoteTrashRetentionSweepIsBoundedPerRun() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        val oldStamp = stamp(f.now - 40 * day)
        repeat(205) { i ->
            f.remote.addFile(
                "sync/.wds-trash/$oldStamp-f$i.txt",
                "x".toByteArray(),
                modified = f.now - 40 * day,
            )
        }
        sync(f.engine)
        assertEquals(5, f.remote.files.keys.count { it.startsWith("sync/.wds-trash/") })
        sync(f.engine)
        assertEquals(0, f.remote.files.keys.count { it.startsWith("sync/.wds-trash/") })
    }

    @Test
    fun trashSweepFailuresNeverFailTheSync() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        val localOldName = ".wds-trash-${stamp(f.now - 40 * day)}-undeletable.txt"
        val localOld = f.fs.addFile(root, localOldName, "x".toByteArray(), modified = f.now - 40 * day)
        f.fs.deleteFailsForNames += localOldName
        val remoteOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-remote.txt"
        f.remote.addFile(remoteOld, "r".toByteArray(), modified = f.now - 40 * day)
        f.remote.listErrors["sync/.wds-trash"] = IOException("sweep list failed")

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertTrue(localOld.exists())
        assertNotNull(f.remote.files[remoteOld])
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)
    }

    @Test
    fun downloadOnlyRuleDoesNotTouchRemoteTrashButStillSweepsLocalTrash() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        val remoteOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old.txt"
        f.remote.addFile(remoteOld, "old".toByteArray(), modified = f.now - 40 * day)
        val localOld = f.fs.addFile(
            root,
            ".wds-trash-${stamp(f.now - 40 * day)}-local.txt",
            "x".toByteArray(),
            modified = f.now - 40 * day,
        )

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNotNull("download-only must never delete remote trash", f.remote.files[remoteOld])
        assertTrue(
            "download-only must not PROPFIND remote trash",
            f.remote.listCalls.none { it == "sync/.wds-trash" },
        )
        assertFalse("local trash sweep still runs for download-only", localOld.exists())
    }

    @Test
    fun reservedRemoteNamesAreExcludedWithAndWithoutIncludeHidden() {
        for (includeHidden in listOf(false, true)) {
            val f = EngineFixture()
            f.tree()
            f.now = fixedNow
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync",
                includeHidden = includeHidden, trashRetentionDays = 0,
            )
            f.setState(listOf(rule))
            f.remote.addFile("sync/.wds-old-abc", "old".toByteArray())
            f.remote.addFile("sync/.wds-trash-x", "trash".toByteArray())
            f.remote.addFile("sync/.wds-part-y", "part".toByteArray())
            f.remote.addFile("sync/.wds-old-dir/inner.txt", "inner".toByteArray())
            f.remote.addFile("sync/.wds-trash-dir/inner2.txt", "inner2".toByteArray())
            f.remote.addFile("sync/.wds-part-dir/inner3.txt", "inner3".toByteArray())
            f.remote.addFile("sync/.hidden-ok", "hidden".toByteArray())
            f.remote.addFile("sync/sub/visible.txt", "visible".toByteArray())

            val s = sync(f.engine)
            assertEquals(0, s.errors)
            val names = f.fs.allNodes
                .filter { it.exists() && !it.isDirectory }
                .mapNotNull { it.name }
                .toSet()
            assertTrue("visible file downloads (hidden=$includeHidden)", "visible.txt" in names)
            assertEquals("normal hidden file behavior unchanged", includeHidden, ".hidden-ok" in names)
            for (reserved in listOf(".wds-old-abc", ".wds-trash-x", ".wds-part-y", "inner.txt", "inner2.txt", "inner3.txt")) {
                assertFalse("reserved '$reserved' excluded (hidden=$includeHidden)", reserved in names)
            }
        }
    }

    @Test
    fun reservedRemoteNamesAreSkippedBeforeEncryptedNameDecoding() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
            includeHidden = true, trashRetentionDays = 0,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/.wds-part-secret.enc", "garbage".toByteArray())
        f.remote.addFile("vault/.wds-old-secret.enc", "garbage".toByteArray())
        f.remote.addFile("vault/.wds-trash-secret.enc", "garbage".toByteArray())

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.errors)
        assertTrue(f.fs.allNodes.none { (it.name ?: "").startsWith(".wds-") && it.exists() })
    }

    @Test
    fun localTrashUnknownSizeCopyFallbackRefusesAndKeepsOriginal() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        node.sizeUnknown = true
        f.remote.addFile("sync/c.txt", "server".toByteArray())
        f.store.setSynced(
            listOf(f.record(rule, node, syncedAt = f.now - day, remoteSize = 3, localSize = 3, localModified = 500L)),
        )
        f.fs.renameSupported = false

        val result = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE)
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("unknown"))
        assertTrue(node.exists())
        assertArrayEquals("abc".toByteArray(), node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.single().message.contains("unknown"))
    }

    @Test
    fun replaceDownloadReportsTrashBackupWhenRestoreFails() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray())
        val rec = conflictRecord(rule, node, "a.txt", f.now - day, localSize = 3, localModified = 500L, remoteSize = 3)
        f.setState(listOf(rule), listOf(rec))
        f.fs.renameOverride = { renamed, newName ->
            val current = renamed.name ?: ""
            if (newName == "a.txt" && (current.startsWith(".wds-part-") || current.startsWith(".wds-trash-"))) {
                false
            } else {
                null
            }
        }
        f.fs.createFileFailsForNames += "a.txt"

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val children = f.fs.children(root)
        assertTrue("target must not be replaced after failed restore", children.none { it.name == "a.txt" })
        val backup = children.single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("abc".toByteArray(), (backup as FakeLocalFs.Node).content)
        val msg = f.store.state.logs.single().message
        assertFalse(msg.contains("previous file restored"))
        assertTrue(msg.contains("safely in trash"))
        assertTrue(msg.contains(backup.name!!))
    }

    @Test
    fun trashSweepSkippedWhenRuleIdentityChangesMidRun() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        val remoteOld = "sync/.wds-trash/${stamp(f.now - 40 * day)}-old.txt"
        f.remote.addFile(remoteOld, "old".toByteArray(), modified = f.now - 40 * day)
        f.remote.onList = { dir ->
            if (dir == "sync") f.store.setRules(listOf(rule.copy(remotePath = "other")))
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNotNull("rule identity changed mid-run: trash sweep must be skipped", f.remote.files[remoteOld])
        assertTrue(f.remote.listCalls.none { it == "sync/.wds-trash" })
    }

    @Test
    fun changedRemoteEtagBlocksDeleteRemotesAndDownloadsFreshRemote() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/gone.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"",
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertTrue("changed remote must never be moved to trash", f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/gone.txt"])
        val downloaded = f.fs.children(root).single { it.name == "gone.txt" && it.exists() }
        assertArrayEquals("NEW".toByteArray(), (downloaded as FakeLocalFs.Node).content)
        assertEquals(1, s.downloaded)
    }

    @Test
    fun changedRemoteEtagBlocksReplaceUploadAsConflict() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = conflictRecord(
            rule, node, "a.txt", f.now - day,
            localSize = 6, localModified = 500L, remoteSize = 6,
        ).copy(remoteModified = 500L, remoteEtag = "\"e1\"")
        f.setState(listOf(rule), listOf(rec))
        node.content = "ABCDEF".toByteArray()
        node.modified = 900L

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.conflicts)
        assertEquals(LogOutcome.CONFLICTS, f.store.state.logs.single().outcome)
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertArrayEquals("abcdef".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("ABCDEF".toByteArray(), node.content)
    }

    @Test
    fun changedRemoteEtagDownloadsRemoteEditWhenLocalUnchanged() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = conflictRecord(
            rule, node, "a.txt", f.now - day,
            localSize = 3, localModified = 500L, remoteSize = 3,
        ).copy(remoteModified = 500L, remoteEtag = "\"e1\"")
        f.setState(listOf(rule), listOf(rec))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        assertEquals(1, s.downloaded)
        assertEquals(LogOutcome.SUCCESS, f.store.state.logs.single().outcome)
        val children = f.fs.children(root)
        assertArrayEquals("NEW".toByteArray(), (children.single { it.name == "a.txt" } as FakeLocalFs.Node).content)
        val trashed = children.single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (trashed as FakeLocalFs.Node).content)
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        val updated = f.store.state.syncedFiles.single()
        assertEquals("\"e2\"", updated.remoteEtag)
        assertEquals(500L, updated.remoteModified)
    }

    @Test
    fun downloadStoresRemoteEtagBaselineInRecord() {
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.remote.etags["sync/a.txt"] = "\"e1\""

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals("\"e1\"", f.store.state.syncedFiles.single().remoteEtag)
    }

    @Test
    fun equalEtagStillAllowsDeletionPropagation() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true)
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.etags["sync/gone.txt"] = "\"e1\""
        val rec = f.record(
            rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e1\"",
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        val call = f.remote.moveCalls.single()
        assertEquals("sync/gone.txt", call.from)
        assertEquals("\"e1\"", call.ifMatchEtag)
        assertNull(f.remote.files["sync/gone.txt"])
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    // ---- encrypted names -----------------------------------------------------

    @Test
    fun remoteTrashRetentionSweepWorksForEncryptedRules() {
        val pass = "correct horse battery staple"
        val f = EngineFixture()
        f.tree()
        f.now = fixedNow
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, passphrase = pass,
            trashRetentionDays = 30,
        )
        f.setState(listOf(rule))
        val oldPath = "vault/.wds-trash/${stamp(f.now - 40 * day)}-wds1-oldtoken"
        val newPath = "vault/.wds-trash/${stamp(f.now - 1 * day)}-wds1-newtoken"
        f.remote.addFile(oldPath, "old".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(newPath, "new".toByteArray(), modified = f.now - 1 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNull(f.remote.files[oldPath])
        assertArrayEquals("new".toByteArray(), f.remote.files[newPath])
    }

    @Test
    fun encryptedTrashEntryNameDoesNotLeakOriginalBasename() {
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

        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        val remoteKey = f.remote.files.keys.single()
        val cipher = f.remote.files.getValue(remoteKey)

        f.fs.delete(node)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        val dest = f.remote.moveCalls.single().to
        assertTrue("trash entry must be under vault/.wds-trash/: $dest", dest.startsWith("vault/.wds-trash/"))
        assertFalse("trash entry must not leak plaintext basename: $dest", dest.contains("secret"))
        assertFalse(dest.contains(".txt"))
        assertArrayEquals(cipher, f.remote.files[dest])
        assertNull(f.remote.files[remoteKey])
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun cancelDuringLocalTrashSweepStopsRemainingDeletes() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        val oldStamp = stamp(f.now - 40 * day)
        val oldA = f.fs.addFile(root, ".wds-trash-$oldStamp-a.txt", "a".toByteArray(), modified = f.now - 40 * day)
        val oldB = f.fs.addFile(root, ".wds-trash-$oldStamp-b.txt", "b".toByteArray(), modified = f.now - 40 * day)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        var fired = false
        f.fs.beforeDelete = { node ->
            if (!fired && node.name == oldA.name) {
                fired = true
                control.requestCancel()
            }
        }
        val s = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(fired)
        assertTrue(s.cancelled)
        assertEquals(0, s.errors)
        assertFalse(oldA.exists())
        assertTrue("remaining local trash entry must survive deferred sweep", oldB.exists())
        assertTrue(f.store.state.logs.any { it.title == "Sync cancelled: Rule" })
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun cancelDuringRemoteTrashSweepStopsRemainingDeletesAndPreservesRecords() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = fixedNow
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", trashRetentionDays = 7)
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        val oldStamp = stamp(f.now - 40 * day)
        val oldA = "sync/.wds-trash/$oldStamp-a.txt"
        val oldB = "sync/.wds-trash/$oldStamp-b.txt"
        f.remote.addFile(oldA, "a".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(oldB, "b".toByteArray(), modified = f.now - 40 * day)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
        var fired = false
        f.remote.beforeDeleteRemote = { path ->
            if (!fired && path == oldA) {
                fired = true
                control.requestCancel()
            }
        }
        val s = runBlocking { SyncEngine(f.deps, tracker, control).runAll() }
        assertTrue(fired)
        assertTrue(s.cancelled)
        assertEquals(1, s.uploaded)
        assertNull(f.remote.files[oldA])
        assertNotNull("remaining remote trash entry must survive deferred sweep", f.remote.files[oldB])
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.store.state.logs.any { it.title == "Sync cancelled: Rule" })
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }
}
