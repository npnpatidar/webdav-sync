package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.SafetyBrake
import com.webdavsync.sync.SafetyReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SYNC-11/SYNC-15 engine integration: safety blocks before any destructive mutation. */
class EngineSafetyTest {

    private val day = 24L * 60 * 60 * 1000

    private fun sync(f: EngineFixture, approval: SafetyApproval? = null) =
        runBlocking { f.engine.runAll(approval) }

    /**
     * Creates [count] tracked local/remote pairs. When [deleteLocalIndexes] is
     * supplied those local files are removed after recording (planning remote
     * deletions); remote files stay unchanged.
     */
    private fun seedTracked(
        f: EngineFixture,
        rule: com.webdavsync.data.FolderRule,
        root: FakeLocalFs.Node,
        count: Int,
        deleteLocalIndexes: Set<Int> = emptySet(),
        deleteRemoteIndexes: Set<Int> = emptySet(),
        expired: Boolean = false,
    ) {
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..count) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("sync/$name", bytes)
            val rec = f.record(
                rule,
                local,
                relativePath = name,
                syncedAt = if (expired) f.now - 10 * day else f.now - day,
                remoteSize = bytes.size.toLong(),
                localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            records += rec
            if (i in deleteLocalIndexes) f.fs.delete(local)
            if (i in deleteRemoteIndexes) f.remote.files.remove("sync/$name")
        }
        f.setState(listOf(rule), records)
    }

    @Test
    fun massDeletePropagationBlockedBeforeAnyMoveOrRecordChange() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        // 6 of 10 deletions (60%) with floor 5 -> percent brake; sides non-empty.
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..6).toSet())
        val recordsBefore = f.store.state.syncedFiles.toList()
        val remoteBefore = f.remote.files.mapValues { it.value.copyOf() }

        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT.name, s.safetyReason)
        assertEquals(6, s.safetyDeleteCount)
        assertEquals(10, s.safetyTotalCount)
        assertTrue(s.safetyPercent > 25.0)
        assertEquals(6, s.safetyDeleteCount)
        assertNotNull(s.safetyFingerprint)
        assertEquals(0, s.errors)
        // No remote MOVE/trash/delete; no local trash rename/delete.
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals(remoteBefore.keys, f.remote.files.keys)
        for ((path, bytes) in remoteBefore) assertArrayEquals(bytes, f.remote.files[path])
        assertEquals(recordsBefore, f.store.state.syncedFiles)
        val log = f.store.state.logs.last()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.title.startsWith("Sync blocked by safety brake"))
        assertTrue(log.message.contains("Synced") || log.message.contains("Sync blocked by safety brake"))
        assertTrue(log.message.contains("No files were deleted"))
    }

    @Test
    fun countBrakeAndRuleOptOutAndOneShotApprovalAreExact() {
        val settings = AppSettings(massDeleteMaxPercent = 100, massDeleteMaxCount = 2, massDeleteMinCountForPercent = 100)
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..3).toSet())
        f.store.state = f.store.state.copy(settings = settings)
        val recordsBefore = f.store.state.syncedFiles.toList()

        val blocked = sync(f)
        assertTrue(blocked.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_COUNT.name, blocked.safetyReason)
        assertEquals(3, blocked.safetyDeleteCount)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertEquals(recordsBefore, f.store.state.syncedFiles)

        // Stale/wrong one-shot approval stays blocked.
        val wrong = sync(f, SafetyApproval("r1", "wrong-fingerprint", f.now + 60_000L))
        assertTrue(wrong.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, wrong.safetyReason)
        assertTrue(f.remote.moveCalls.isEmpty())

        // Expired approval with the right fingerprint stays blocked.
        val fp = blocked.safetyFingerprint!!
        val expired = sync(f, SafetyApproval("r1", fp, f.now - 1L))
        assertTrue(expired.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, expired.safetyReason)
        assertTrue(f.remote.moveCalls.isEmpty())

        // Matching one-shot approval runs exactly this plan.
        val allowed = sync(f, SafetyApproval("r1", fp, f.now + 60_000L))
        assertFalse(allowed.safetyBlocked)
        assertEquals(3, f.remote.moveCalls.size)
        assertEquals(7, f.store.state.syncedFiles.size)
        assertTrue(f.store.state.syncedFiles.none { it.relativePath in setOf("f1.txt", "f2.txt", "f3.txt") })
        assertTrue(f.store.state.logs.last().message.contains("one-shot approval"))
        assertTrue(f.store.state.logs.last().message.contains("safety brake bypassed"))

        // Opt-out rule bypasses with a clear log note.
        val g = EngineFixture()
        val root2 = g.tree()
        val optOut = g.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
        ).copy(allowMassDeletes = true)
        seedTracked(g, optOut, root2, count = 10, deleteLocalIndexes = (1..3).toSet())
        g.store.state = g.store.state.copy(settings = settings)
        val bypassed = sync(g)
        assertFalse(bypassed.safetyBlocked)
        assertEquals(3, g.remote.moveCalls.size)
        assertTrue(g.store.state.logs.last().message.contains("Allow mass deletes"))
    }

    @Test
    fun emptySideGuardBlocksRemoteAndLocalDeletionsAndLeavesEverythingUntouched() {
        // Remote side empty while tracked/local files exist -> local delete propagation blocked.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(f, rule, root, count = 2, deleteRemoteIndexes = (1..2).toSet())
        val recordsBefore = f.store.state.syncedFiles.toList()
        val nodesBefore = f.fs.children(root).map { it.name }.toSet()
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(SafetyReason.EMPTY_SIDE.name, s.safetyReason)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals(nodesBefore, f.fs.children(root).map { it.name }.toSet())
        assertEquals(recordsBefore, f.store.state.syncedFiles)

        // Local side empty while remote files/records exist -> remote deletion blocked.
        val g = EngineFixture()
        val root2 = g.tree()
        val rule2 = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(g, rule2, root2, count = 2, deleteLocalIndexes = (1..2).toSet())
        val rec2 = g.store.state.syncedFiles.toList()
        val s2 = sync(g)
        assertTrue(s2.safetyBlocked)
        assertEquals(SafetyReason.EMPTY_SIDE.name, s2.safetyReason)
        assertTrue(g.remote.moveCalls.isEmpty())
        assertEquals(rec2, g.store.state.syncedFiles)
    }

    @Test
    fun expiryDeletionsCountTowardBrakeAndNothingIsDeletedAfterBlock() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7,
        )
        seedTracked(f, rule, root, count = 6, expired = true)
        var deleteCalls = 0
        f.fs.beforeDelete = { deleteCalls++ }
        val recordsBefore = f.store.state.syncedFiles.toList()
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT.name, s.safetyReason)
        assertEquals(6, s.safetyDeleteCount)
        assertEquals(0, s.deletedExpired)
        assertEquals(0, deleteCalls)
        assertEquals(recordsBefore, f.store.state.syncedFiles)
        assertTrue(f.store.state.syncedFiles.none { it.tombstone })
        assertTrue(f.fs.children(root).all { it.exists() && it.isFile })

        // Explicit opt-out lets expiry proceed and tombstones records.
        val g = EngineFixture()
        val root2 = g.tree()
        val optOut = g.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7,
        ).copy(allowMassDeletes = true)
        seedTracked(g, optOut, root2, count = 6, expired = true)
        val s2 = sync(g)
        assertFalse(s2.safetyBlocked)
        assertEquals(6, s2.deletedExpired)
        assertTrue(g.fs.children(root2).none { it.isFile })
        assertTrue(g.fs.children(root2).isEmpty())
        assertTrue(g.fs.roots.values.any { it === root2 && it.exists() })
        assertEquals(6, g.store.state.syncedFiles.count { it.tombstone })
    }

    @Test
    fun trashBackedReplaceUploadsAreBlockedBeforePutOrMove() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..6) {
            val name = "f$i.txt"
            val local = f.fs.addFile(root, name, "old$i".toByteArray(), modified = 500L + i)
            f.remote.addFile("sync/$name", "old$i".toByteArray())
            records += f.record(
                rule, local, relativePath = name, syncedAt = f.now - day,
                remoteSize = 4, localSize = 4, localModified = 500L + i,
            )
            // Local edit -> planned replaceUploads (trash-backed fallback / putReplace).
            local.content = "new$i".toByteArray()
            local.modified = 900L + i
        }
        f.setState(listOf(rule), records)
        val remoteBefore = f.remote.files.mapValues { it.value.copyOf() }
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(6, s.safetyDeleteCount)
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys == remoteBefore.keys)
        for ((p, b) in remoteBefore) assertArrayEquals(b, f.remote.files[p])
        assertEquals(records, f.store.state.syncedFiles)
    }

    @Test
    fun unsafeCorruptedRecordAndRootTargetsBlockWithNoDeleteOrMoveCalls() {
        // Expired record with blank/root path -> ROOT_PROTECTED, run blocked before expiry.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node = f.fs.addFile(root, "victim.txt", "abc".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        var deleteCalls = 0
        f.fs.beforeDelete = { deleteCalls++ }
        val rootCallsBefore = f.remote.listCalls.size
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(SafetyReason.ROOT_PROTECTED.name, s.safetyReason)
        assertEquals(0, deleteCalls)
        assertTrue(node.exists())
        assertEquals(listOf(rec), f.store.state.syncedFiles)
        assertTrue(f.remote.listCalls.size >= rootCallsBefore)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertTrue(f.remote.files.containsKey("sync/victim.txt") || f.remote.files.isEmpty())

        // Traversal record -> UNSAFE_PATH blocked; no local/remote mutation.
        val g = EngineFixture()
        val root2 = g.tree()
        val rule2 = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val node2 = g.fs.addFile(root2, "victim.txt", "abc".toByteArray(), modified = 500L)
        val rec2 = g.record(
            rule2, node2, relativePath = "../escape.txt", syncedAt = g.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        g.setState(listOf(rule2), listOf(rec2))
        var deletes2 = 0
        g.fs.beforeDelete = { deletes2++ }
        val s2 = sync(g)
        assertTrue(s2.safetyBlocked)
        assertEquals(SafetyReason.UNSAFE_PATH.name, s2.safetyReason)
        assertEquals(0, deletes2)
        assertTrue(node2.exists())
        assertEquals(listOf(rec2), g.store.state.syncedFiles)

        // Expired safe record pointing at an outside/root document is skipped
        // defensively by applyExpiry too (no local delete).
        val h = EngineFixture()
        val root3 = h.tree()
        val rule3 = h.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val outsideRoot = h.fs.addTree("primary:Other")
        val outside = h.fs.addFile(outsideRoot, "victim.txt", "abc".toByteArray(), modified = 500L)
        val rec3 = h.record(
            rule3, outside, relativePath = "victim.txt", syncedAt = h.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        h.remote.addFile("sync/victim.txt", "abc".toByteArray())
        h.setState(listOf(rule3), listOf(rec3))
        var deletes3 = 0
        h.fs.beforeDelete = { deletes3++ }
        val s3 = sync(h)
        assertEquals(0, deletes3)
        assertTrue(outside.exists())
        // Stale record outside the rule tree is pruned as before, never tombstoned/deleted.
        assertTrue(h.store.state.syncedFiles.none { it.tombstone })
        assertFalse(h.store.state.syncedFiles.any { it.ruleId == rule3.id })
        assertEquals(0, s3.deletedExpired)
    }

    @Test
    fun unsafeLocalAndRemoteNamesFailSafelyBeforeAnyMutation() {
        // Local provider returns a ".." child name: collection fails before client/listing.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        f.setState(listOf(rule))
        val bad = f.fs.addFile(root, "..", "x".toByteArray(), modified = 500L)
        var deletes = 0
        f.fs.beforeDelete = { deletes++ }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue(f.remote.listCalls.isEmpty())
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.isEmpty())
        assertEquals(0, deletes)
        assertTrue(bad.exists())

        // Remote listing returns ".." as a file name: fails before planning/mutation.
        val g = EngineFixture()
        val root2 = g.tree()
        val rule2 = g.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        g.setState(listOf(rule2))
        g.fs.addFile(root2, "keep.txt", "k".toByteArray(), modified = 500L)
        g.remote.files["sync/.."] = "evil".toByteArray()
        var deletes2 = 0
        g.fs.beforeDelete = { deletes2++ }
        val s2 = sync(g)
        assertEquals(1, s2.errors)
        assertTrue(g.remote.moveCalls.isEmpty())
        assertTrue(g.remote.deleteConditionalCalls.isEmpty())
        assertEquals(0, deletes2)
        assertTrue(g.fs.children(root2).any { it.name == "keep.txt" && it.exists() })
        assertTrue(g.store.state.logs.last().message.contains("unsafe", ignoreCase = true))
    }

    @Test
    fun untrackedFilesAreNeverSilentlyDeletedAndRuleRootTreeIsNeverRemoved() {
        for (mode in listOf(SyncMode.TWO_WAY, SyncMode.UPLOAD_ONLY, SyncMode.DOWNLOAD_ONLY)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = mode, remotePath = "sync", propagateDeletions = true)
            f.setState(listOf(rule))
            val local = f.fs.addFile(root, "untracked-local.txt", "l".toByteArray(), modified = 500L)
            f.remote.addFile("sync/untracked-remote.txt", "r".toByteArray(), modified = 600L)
            val s = sync(f)
            assertEquals("$mode errors", 0, s.errors)
            assertFalse("$mode safely blocked", s.safetyBlocked)
            assertTrue("$mode local untracked preserved", local.exists())
            assertTrue("$mode remote untracked preserved", f.remote.files.containsKey("sync/untracked-remote.txt"))
            assertTrue(f.remote.moveCalls.isEmpty())
            assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
            assertTrue("$mode rule root tree directory remains", root.exists() && root.isDirectory)
        }

        // Expiry deletes all files; the rule root tree directory still exists.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7,
        ).copy(allowMassDeletes = true)
        seedTracked(f, rule, root, count = 3, expired = true)
        val s = sync(f)
        assertEquals(3, s.deletedExpired)
        assertTrue(f.fs.children(root).none { it.isFile })
        assertTrue("root tree must never be deleted", root.exists() && root.isDirectory)
        assertTrue(f.fs.roots.containsKey(f.fs.treeUriFor("primary:Test")))
    }

    @Test
    fun changedPlanAfterApprovalIsBlockedAgainWithNewFingerprint() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..6).toSet())
        val first = sync(f)
        assertTrue(first.safetyBlocked)
        val oldFp = first.safetyFingerprint!!

        // Plan changes: one of the deleted local files comes back -> now 5 planned deletions.
        val restored = f.fs.addFile(root, "f6.txt", "v6".toByteArray(), modified = 506L)
        val changed = sync(f, SafetyApproval("r1", oldFp, f.now + 60_000L))
        assertTrue(changed.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, changed.safetyReason)
        assertEquals(5, changed.safetyDeleteCount)
        assertNotNull(changed.safetyFingerprint)
        assertTrue(changed.safetyFingerprint != oldFp)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(restored.exists())

        // Confirming the new plan once succeeds.
        val approved = sync(f, SafetyApproval("r1", changed.safetyFingerprint!!, f.now + 60_000L))
        assertFalse(approved.safetyBlocked)
        assertEquals(5, f.remote.moveCalls.size)
    }

    @Test
    fun safeSmallDeletePropagationStillRunsWithoutConfirmation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(f, rule, root, count = 20, deleteLocalIndexes = (1..2).toSet())
        val s = sync(f)
        assertFalse(s.safetyBlocked)
        assertEquals(0, s.errors)
        assertEquals(2, f.remote.moveCalls.size)
        // Below percent floor (2 < 5) and below count limit: not blocked.
    }
}
