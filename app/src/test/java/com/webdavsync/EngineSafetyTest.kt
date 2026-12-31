package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.SafetyBrake
import com.webdavsync.sync.SafetyReason
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.worker.WorkerDecision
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
        assertEquals("Sync blocked by safety brake: Rule", log.title)
        val expectedMessage =
            "Sync blocked by safety brake: 6 deletions (60% of 10 items) — " +
                "exceeds the 25% limit (floor 5 operations; 6 planned)\n" +
                "Anomaly: MASS_DELETE_PERCENT: deleteCount=6 totalCount=10 percent=60% " +
                "maxPercent=25 maxCount=50 minCountForPercent=5 local=4 remote=10 tracked=10 " +
                "fingerprint=${s.safetyFingerprint!!.take(16)}\n" +
                "No synced or user files were deleted, moved or replaced by this rule and its sync " +
                "records/baselines were left untouched. Engine temp/partial-download cleanup is deferred.\n" +
                "To proceed, run Sync now and confirm the one-shot approval, or enable 'Allow mass deletes' " +
                "in Edit rule for this explicit opt-out."
        assertEquals(expectedMessage, log.message)
        assertEquals(1, s.safetyBlockedCount)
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
        val wrong = sync(f, SafetyApproval("r1", "wrong-fingerprint", f.now + 60_000L, "n-wrong"))
        assertTrue(wrong.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, wrong.safetyReason)
        assertTrue(f.remote.moveCalls.isEmpty())

        // Expired approval with the right fingerprint stays blocked.
        val fp = blocked.safetyFingerprint!!
        val expired = sync(f, SafetyApproval("r1", fp, f.now - 1L, "n-expired"))
        assertTrue(expired.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, expired.safetyReason)
        assertTrue(f.remote.moveCalls.isEmpty())

        // Matching one-shot approval runs exactly this plan.
        val matchingApproval = SafetyApproval("r1", fp, f.now + 60_000L, "n-allowed-once")
        val allowed = sync(f, matchingApproval)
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
        f.remote.addFile("sync/victim.txt", "abc".toByteArray(), modified = 600L)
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
        assertEquals(setOf("sync/victim.txt"), f.remote.files.keys)
        assertArrayEquals("abc".toByteArray(), f.remote.files.getValue("sync/victim.txt"))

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
        assertTrue("unsafe local name is a non-retryable path block", s.safetyBlocked)
        assertEquals(SafetyReason.UNSAFE_PATH.name, s.safetyReason)
        assertEquals(0, s.errors)
        assertEquals(1, s.safetyBlockedCount)
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(s, 0))
        assertTrue(f.remote.listCalls.isEmpty())
        assertTrue(f.remote.ensuredCalls.isEmpty())
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.isEmpty())
        assertEquals(0, deletes)
        assertTrue(bad.exists())
        val localLog = f.store.state.logs.last()
        assertTrue(localLog.title.startsWith("Sync blocked by safety brake"))
        assertTrue(localLog.message.contains("unsafe", ignoreCase = true))
        assertTrue(localLog.message.contains("Path/root safety cannot be confirmed"))
        assertFalse(localLog.message.contains("confirm the one-shot approval"))
        assertFalse(localLog.message.contains("run Sync now and confirm"))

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
        assertTrue(s2.safetyBlocked)
        assertEquals(SafetyReason.UNSAFE_PATH.name, s2.safetyReason)
        assertEquals(0, s2.errors)
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(s2, 0))
        assertTrue(g.remote.ensuredCalls.isEmpty())
        assertTrue(g.remote.moveCalls.isEmpty())
        assertTrue(g.remote.deleteConditionalCalls.isEmpty())
        assertEquals(0, deletes2)
        assertTrue(g.fs.children(root2).any { it.name == "keep.txt" && it.exists() })
        assertTrue(g.store.state.logs.last().message.contains("unsafe", ignoreCase = true))
        assertFalse(g.store.state.logs.last().message.contains("confirm the one-shot approval"))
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
        val changed = sync(f, SafetyApproval("r1", oldFp, f.now + 60_000L, "n-old-plan"))
        assertTrue(changed.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_MISMATCH.name, changed.safetyReason)
        assertEquals(5, changed.safetyDeleteCount)
        assertNotNull(changed.safetyFingerprint)
        assertTrue(changed.safetyFingerprint != oldFp)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(restored.exists())

        // Confirming the new plan once succeeds.
        val approved = sync(f, SafetyApproval("r1", changed.safetyFingerprint!!, f.now + 60_000L, "n-new-plan"))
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

    private fun stamp(ms: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(ms))

    @Test
    fun expiryClockAdvancingDuringTransfersNeverDeletesUnapprovedTargets() {
        // A: near-boundary records crossing expiry during an upload transfer are
        // NOT part of the approved plan, so they must not be expired-deleted.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        val nearNodes = mutableListOf<FakeLocalFs.Node>()
        for (i in 1..5) {
            val name = "near$i.txt"
            val bytes = "n$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("sync/$name", bytes)
            records += f.record(
                rule, local, relativePath = name,
                syncedAt = f.now - 7 * day + 1_000L,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            nearNodes += local
        }
        f.setState(listOf(rule), records)
        f.fs.addFile(root, "trigger.txt", "t".toByteArray(), modified = 900L)
        f.remote.beforePut = { path -> if (path == "sync/trigger.txt") f.now += 10_000L }
        val s = sync(f)
        assertFalse(s.safetyBlocked)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.deletedExpired)
        assertTrue("crossing expiry during transfer must not delete unplanned files", nearNodes.all { it.exists() })
        assertEquals(0, f.store.state.syncedFiles.count { it.tombstone })

        // B: an approved exact expiry plan deletes exactly its approved targets;
        // records that cross the boundary during transfers are NOT deleted.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val recordsG = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        val expiredNodes = mutableListOf<FakeLocalFs.Node>()
        val boundaryNodes = mutableListOf<FakeLocalFs.Node>()
        for (i in 1..5) {
            val name = "old$i.txt"
            val bytes = "o$i".toByteArray()
            val local = g.fs.addFile(rootG, name, bytes, modified = 400L + i)
            g.remote.addFile("sync/$name", bytes)
            recordsG += g.record(
                ruleG, local, relativePath = name,
                syncedAt = g.now - 8 * day,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 400L + i,
            )
            expiredNodes += local
        }
        for (i in 1..5) {
            val name = "boundary$i.txt"
            val bytes = "b$i".toByteArray()
            val local = g.fs.addFile(rootG, name, bytes, modified = 500L + i)
            g.remote.addFile("sync/$name", bytes)
            recordsG += g.record(
                ruleG, local, relativePath = name,
                syncedAt = g.now - 7 * day + 1_000L,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            boundaryNodes += local
        }
        g.setState(listOf(ruleG), recordsG)
        g.fs.addFile(rootG, "trigger.txt", "t".toByteArray(), modified = 900L)
        val blocked = sync(g)
        assertTrue(blocked.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT.name, blocked.safetyReason)
        assertEquals(5, blocked.safetyDeleteCount)
        val fp = blocked.safetyFingerprint!!
        g.remote.beforePut = { path -> if (path == "sync/trigger.txt") g.now += 10_000L }
        val approved = sync(g, SafetyApproval(ruleG.id, fp, g.now + 60_000L, "n-expiry-approved"))
        assertFalse(approved.safetyBlocked)
        assertEquals(1, approved.uploaded)
        assertEquals(5, approved.deletedExpired)
        assertTrue(expiredNodes.none { it.exists() })
        assertTrue("boundary-crossing records were not approved", boundaryNodes.all { it.exists() })
        assertEquals(5, g.store.state.syncedFiles.count { it.tombstone })
        assertTrue(
            g.store.state.syncedFiles.filter { !it.tombstone }
                .map { it.relativePath }.containsAll((1..5).map { "boundary$it.txt" }),
        )

        // C: clock advancing before the brake is evaluated is captured in the
        // same cutoff and blocks a crossing plan (count/fingerprint include them).
        val h = EngineFixture()
        val rootH = h.tree()
        val ruleH = h.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val recordsH = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        val nodesH = mutableListOf<FakeLocalFs.Node>()
        for (i in 1..10) {
            val name = "cross$i.txt"
            val bytes = "c$i".toByteArray()
            val local = h.fs.addFile(rootH, name, bytes, modified = 500L + i)
            h.remote.addFile("sync/$name", bytes)
            recordsH += h.record(
                ruleH, local, relativePath = name,
                syncedAt = h.now - 7 * day + 1_000L,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            nodesH += local
        }
        h.setState(listOf(ruleH), recordsH)
        h.remote.onList = { dir -> if (dir == "sync") h.now += 10_000L }
        val blockedAtCutoff = sync(h)
        assertTrue(blockedAtCutoff.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT.name, blockedAtCutoff.safetyReason)
        assertEquals(10, blockedAtCutoff.safetyDeleteCount)
        assertTrue(nodesH.all { it.exists() })
        assertEquals(0, h.store.state.syncedFiles.count { it.tombstone })
    }

    @Test
    fun otherRuleChangeMidRunCannotUnprotectOrDeleteBeyondApprovedExpiryPlan() {
        val f = EngineFixture()
        val root = f.tree()
        val ruleA = f.rule(id = "rA", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val ruleB = f.rule(id = "rB", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 0)
        val shared = f.fs.addFile(root, "shared.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/shared.txt", "abc".toByteArray())
        val recA = f.record(
            ruleA, shared, relativePath = "shared.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        val recB = f.record(
            ruleB, shared, relativePath = "shared.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(ruleA, ruleB), listOf(recA, recB))
        f.fs.addFile(root, "trigger.txt", "t".toByteArray(), modified = 900L)
        var changed = false
        f.remote.beforePut = { path ->
            if (path == "sync/trigger.txt") {
                changed = true
                // Mid-run: disable the other protecting rule and change its
                // expiry so a fresh-state-only check would allow deletion.
                f.store.state = f.store.state.copy(
                    rules = listOf(ruleA, ruleB.copy(enabled = false, deleteAfterDays = 1)),
                )
            }
        }
        val s = runBlocking { f.engine.runRules(onlyRuleIds = setOf("rA")) }
        assertFalse(s.safetyBlocked)
        assertTrue(changed)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.deletedExpired)
        assertTrue("planning snapshot protection must still keep the shared document", shared.exists())
        assertTrue(f.store.state.syncedFiles.first { it.ruleId == "rA" }.tombstone.not())
    }

    @Test
    fun blockedRuleRunHasNoRemoteDirOrTempCleanupSideEffects() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = 10_000_000_000L
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "newdir", propagateDeletions = true,
        )
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..10) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("newdir/$name", bytes)
            records += f.record(
                rule, local, relativePath = name, syncedAt = f.now - day,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            if (i <= 6) f.fs.delete(local)
        }
        val staleTemp = f.fs.addFile(root, ".wds-part-oldkey", "part".toByteArray(), modified = f.now - 10 * day)
        val staleSide = f.fs.addFile(root, ".wds-resume-oldkey", "v=1".toByteArray(), modified = f.now - 10 * day)
        f.setState(listOf(rule), records)
        val recordsBefore = f.store.state.syncedFiles.toList()

        val blocked = sync(f)
        assertTrue(blocked.safetyBlocked)
        assertTrue("blocked run must not MKCOL the remote folder", f.remote.ensuredCalls.isEmpty())
        assertTrue("blocked run must defer engine temp cleanup", staleTemp.exists() && staleSide.exists())
        assertTrue(f.remote.moveCalls.isEmpty())
        assertEquals(recordsBefore, f.store.state.syncedFiles)

        // Once safety allows the same rule, cleanup and remote root creation run.
        f.store.setRules(listOf(rule.copy(allowMassDeletes = true)))
        val allowed = sync(f)
        assertFalse(allowed.safetyBlocked)
        assertFalse(staleTemp.exists())
        assertFalse(staleSide.exists())
        assertTrue("newdir" in f.remote.ensuredCalls)
        assertEquals(6, f.remote.moveCalls.size)
    }

    @Test
    fun replaceDownloadsAndConflictCopiesAreCountedAndBlockedBeforeMutation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        val locals = mutableListOf<FakeLocalFs.Node>()
        for (i in 1..6) {
            val name = "r$i.txt"
            val local = f.fs.addFile(root, name, "old".toByteArray(), modified = 500L + i)
            locals += local
            f.remote.addFile("sync/$name", "new-longer-$i".toByteArray())
            records += f.record(
                rule, local, relativePath = name, syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L + i,
            )
        }
        f.setState(listOf(rule), records)
        val remoteBefore = f.remote.files.mapValues { it.value.copyOf() }
        val blockedReplace = sync(f)
        assertTrue(blockedReplace.safetyBlocked)
        assertEquals(6, blockedReplace.safetyDeleteCount)
        assertEquals(0, blockedReplace.downloaded)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(locals.all { it.exists() && it.content.contentEquals("old".toByteArray()) })
        assertEquals(records, f.store.state.syncedFiles)
        for ((p, b) in remoteBefore) assertArrayEquals(b, f.remote.files[p])

        // Conflict copies (keep-both opt-in) are destructive replacements too.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true,
        )
        g.setState(listOf(ruleG))
        for (i in 1..6) {
            g.fs.addFile(rootG, "c$i.txt", "phone".toByteArray(), modified = 500L)
            g.remote.addFile("sync/c$i.txt", "server-version".toByteArray(), modified = 600L)
        }
        val remoteG = g.remote.files.mapValues { it.value.copyOf() }
        val blockedConflict = sync(g)
        assertTrue(blockedConflict.safetyBlocked)
        assertEquals(6, blockedConflict.safetyDeleteCount)
        assertEquals(0, blockedConflict.conflicts)
        assertTrue(g.remote.files.keys.none { it.contains(".conflict-phone-") })
        assertTrue(g.fs.children(rootG).none { (it.name ?: "").contains(".conflict-phone-") })
        assertTrue(g.fs.children(rootG).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(g.remote.moveCalls.isEmpty())
        assertTrue(g.remote.putReplaceCalls.isEmpty())
        assertEquals(remoteG.keys, g.remote.files.keys)
        assertTrue(g.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun resolveConflictsRejectsUnsafePathsAndAllowsExplicitMultiplePaths() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val c1 = f.fs.addFile(root, "c1.txt", "one".toByteArray(), modified = 500L)
        val c2 = f.fs.addFile(root, "c2.txt", "two".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c1.txt", "r1".toByteArray())
        f.remote.addFile("sync/c2.txt", "r2".toByteArray())
        f.setState(listOf(rule), emptyList())

        val bad = runBlocking {
            f.engine.resolveConflicts(
                rule.id,
                setOf("../escape.txt", "", "a/../c1.txt", "/abs"),
                SyncEngine.ConflictChoice.KEEP_REMOTE,
            )
        }
        assertTrue(bad.isFailure)
        assertTrue(c1.exists() && c2.exists())
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })

        // Explicit per-path resolution is user-confirmed and not counted by the
        // mass-delete brake even with tiny thresholds.
        f.store.state = f.store.state.copy(
            settings = AppSettings(
                massDeleteMaxPercent = 1,
                massDeleteMaxCount = 1,
                massDeleteMinCountForPercent = 1,
            ),
        )
        val ok = runBlocking {
            f.engine.resolveConflicts(
                rule.id, setOf("c1.txt", "c2.txt"), SyncEngine.ConflictChoice.KEEP_REMOTE,
            )
        }
        assertEquals(2, ok.getOrThrow())
        val remaining = f.fs.children(root).mapNotNull { it.name }
        assertFalse("c1.txt" in remaining)
        assertFalse("c2.txt" in remaining)
        assertTrue(c1.exists() && c1.name!!.startsWith(".wds-trash-"))
        assertTrue(c2.exists() && c2.name!!.startsWith(".wds-trash-"))
        assertEquals(2, f.fs.children(root).count { (it.name ?: "").startsWith(".wds-trash-") })

        val badKeepLocal = runBlocking {
            f.engine.resolveConflicts(
                rule.id, setOf("../escape.txt", ""), SyncEngine.ConflictChoice.KEEP_LOCAL,
            )
        }
        assertTrue(badKeepLocal.isFailure)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.containsKey("sync/c1.txt"))
        assertTrue(f.remote.files.containsKey("sync/c2.txt"))
    }

    @Test
    fun blockedRunSkipsTrashRetentionSweep() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = 10_000_000_000L
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, trashRetentionDays = 7,
        )
        val oldStamp = stamp(f.now - 40 * day)
        val oldLocal = f.fs.addFile(root, ".wds-trash-$oldStamp-old.txt", "old".toByteArray(), modified = f.now - 40 * day)
        val oldRemote = "sync/.wds-trash/$oldStamp-old.txt"
        f.remote.addFile(oldRemote, "old".toByteArray(), modified = f.now - 40 * day)
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..6).toSet())
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertTrue("blocked run must not sweep local trash", oldLocal.exists())
        assertNotNull("blocked run must not sweep remote trash", f.remote.files[oldRemote])
        assertTrue(f.remote.listCalls.none { it.contains(".wds-trash") })
    }

    @Test
    fun proxyEmptyListingFailsClosedAndMissingWritableRootIsCreatedAfterSafety() {
        // Partial PROPFIND without self-entry: fail closed, never treat as empty.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "a".toByteArray(), modified = 500L)
        f.remote.omitSelfEntry = true
        val s = sync(f)
        assertEquals(1, s.errors)
        assertFalse(s.safetyBlocked)
        assertEquals(0, s.uploaded)
        assertTrue(f.remote.ensuredCalls.isEmpty())
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.last().message.contains("missing the folder entry"))

        // Missing writable remote root (404): listed as empty, created only
        // after safety allows, then upload proceeds.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "newdir")
        g.setState(listOf(ruleG))
        g.fs.addFile(rootG, "a.txt", "a".toByteArray(), modified = 500L)
        g.remote.failList = { dir -> if (dir == "newdir") HttpStatusException(404, "not found") else null }
        val s2 = sync(g)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertEquals(listOf("newdir"), g.remote.ensuredCalls)
        assertArrayEquals("a".toByteArray(), g.remote.files["newdir/a.txt"])

        // Download-only missing root still fails without MKCOL.
        val h = EngineFixture()
        h.tree()
        val ruleH = h.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "missing")
        h.setState(listOf(ruleH))
        h.remote.failList = { dir -> if (dir == "missing") HttpStatusException(404, "not found") else null }
        val s3 = sync(h)
        assertEquals(1, s3.errors)
        assertTrue(h.remote.ensuredCalls.isEmpty())
    }

    @Test
    fun legalFilenameEdgesSyncAndUnsafeControlNameIsNonRetryablePathBlock() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", includeHidden = true)
        f.setState(listOf(rule))
        val names = listOf(
            " leading.txt",
            "trailing.txt ",
            ".hidden",
            "file:name.txt",
            "100%.txt",
            "a b.txt",
            "日本語 😀.txt",
        )
        names.forEach { f.fs.addFile(root, it, "x".toByteArray(), modified = 500L) }
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(names.size, s.uploaded)
        for (name in names) {
            assertTrue("legal name '$name' uploaded", f.remote.files.containsKey("sync/$name"))
        }

        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(ruleG))
        val bad = g.fs.addFile(rootG, "a\u0001b", "x".toByteArray(), modified = 500L)
        val s2 = sync(g)
        assertTrue(s2.safetyBlocked)
        assertEquals(SafetyReason.UNSAFE_PATH.name, s2.safetyReason)
        assertEquals(0, s2.errors)
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(s2, 0))
        assertTrue(bad.exists())
        assertTrue(g.remote.ensuredCalls.isEmpty())
        val log = g.store.state.logs.last()
        assertTrue(log.message.contains("unsafe", ignoreCase = true))
        assertTrue(log.message.contains("Path/root safety cannot be confirmed"))
        assertFalse(log.message.contains("confirm the one-shot approval"))
    }

    @Test
    fun multiRuleBlockedStopsLaterRulesAndMixedErrorsFollowRetryLogic() {
        val f = EngineFixture()
        val tree1 = f.tree("primary:One")
        val tree2 = f.tree("primary:Two")
        val tree3 = f.tree("primary:Three")
        val safeFirst = f.rule(
            id = "r1", name = "First", treeId = "primary:One", remotePath = "one",
            mode = SyncMode.UPLOAD_ONLY,
        ).copy(priority = 10)
        val blocked = f.rule(
            id = "r2", name = "Blocked", treeId = "primary:Two", remotePath = "two",
            mode = SyncMode.TWO_WAY, propagateDeletions = true,
        ).copy(priority = 5)
        val safeLater = f.rule(
            id = "r3", name = "Later", treeId = "primary:Three", remotePath = "three",
            mode = SyncMode.UPLOAD_ONLY,
        ).copy(priority = 1)
        f.fs.addFile(tree1, "first.txt", "1".toByteArray(), modified = 500L)
        f.fs.addFile(tree3, "later.txt", "3".toByteArray(), modified = 500L)
        val blockedRecords = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..10) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(tree2, name, bytes, modified = 500L + i)
            f.remote.addFile("two/$name", bytes)
            blockedRecords += f.record(
                blocked, local, relativePath = name, syncedAt = f.now - day,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            if (i <= 6) f.fs.delete(local)
        }
        f.setState(listOf(safeFirst, blocked, safeLater), blockedRecords)

        val summary = sync(f)
        assertTrue(summary.safetyBlocked)
        assertEquals(1, summary.safetyBlockedCount)
        assertEquals("r2", summary.safetyRuleId)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(summary, 0))
        assertTrue(f.remote.files.containsKey("one/first.txt"))
        assertTrue("rules after the blocked rule must not run", !f.remote.files.containsKey("three/later.txt"))
        assertTrue(f.remote.moveCalls.isEmpty())
        val content = com.webdavsync.worker.NotificationContentBuilder.buildResult(
            summary, hideContent = false, ruleName = null,
        )
        assertTrue(content.text.contains("Blocked"))
        assertTrue(content.text.contains("for Blocked"))
        assertTrue(content.text.contains("other rules in the same run may have completed"))
        assertTrue(content.bigText!!.contains("Earlier rules in the same run may have completed"))

        // Mixed safetyBlocked + another rule's retryable error follows retry logic.
        val g = EngineFixture()
        val treeG = g.tree()
        val broken = g.rule(
            id = "bad", name = "Broken", treeId = "primary:Test", remotePath = "bad",
            mode = SyncMode.UPLOAD_ONLY,
        ).copy(priority = 10, profileId = "missing-profile")
        val blockedG = g.rule(
            id = "blocked", name = "Blocked Two", treeId = "primary:Test", remotePath = "sync",
            mode = SyncMode.TWO_WAY, propagateDeletions = true,
        ).copy(priority = 5)
        val recs = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..10) {
            val name = "g$i.txt"
            val bytes = "g$i".toByteArray()
            val local = g.fs.addFile(treeG, name, bytes, modified = 500L + i)
            g.remote.addFile("sync/$name", bytes)
            recs += g.record(
                blockedG, local, relativePath = name, syncedAt = g.now - day,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            if (i <= 6) g.fs.delete(local)
        }
        g.setState(listOf(broken, blockedG), recs)
        val mixed = sync(g)
        assertTrue(mixed.safetyBlocked)
        assertEquals(0, mixed.uploaded)
        assertEquals(1, mixed.errors)
        assertEquals(1, mixed.safetyBlockedCount)
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(mixed, 0))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(mixed, 2))
    }

    @Test
    fun approvedOneShotApprovalIsSingleUseAndReplayIsBlocked() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..6).toSet())
        val blocked = sync(f)
        assertTrue(blocked.safetyBlocked)
        val fp = blocked.safetyFingerprint!!
        val approval = SafetyApproval("r1", fp, f.now + 60_000L, "n-single-use")
        // First approved run consumes the approval even though destructive
        // moves fail, leaving the same plan pending for the next run.
        f.remote.failMove = { _, _ -> IOException("simulated move failure") }
        val approved = sync(f, approval)
        assertFalse(approved.safetyBlocked)
        assertEquals(6, approved.errors)
        val movesAfterFirst = f.remote.moveCalls.size
        assertEquals(6, movesAfterFirst)
        assertTrue(f.remote.files.containsKey("sync/f1.txt"))

        val replay = sync(f, approval)
        assertTrue(replay.safetyBlocked)
        assertEquals(SafetyReason.APPROVAL_REPLAY.name, replay.safetyReason)
        assertEquals(movesAfterFirst, f.remote.moveCalls.size)
        assertTrue(f.remote.files.containsKey("sync/f1.txt"))
        val log = f.store.state.logs.last()
        assertTrue(log.message.contains("already used"))
        assertTrue(log.message.contains("No synced or user files were deleted"))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(replay, 0))
    }
    // ---- AUTO-09 MediaStore rules / dedupe integration ---------------------

    private fun addMediaTree(
        f: EngineFixture,
        source: MediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
    ): FakeLocalFs.Node {
        val root = f.fs.addTree("primary:Media")
        f.fs.roots[source.treeUri] = root
        return root
    }

    @Test
    fun mediaStoreRuleSkipsDuplicateContentByHashBeforeUpload() {
        val f = EngineFixture()
        val root = addMediaTree(f)
        f.fs.addFile(root, "b.jpg", "same".toByteArray(), modified = 100L)
        f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 100L)
        f.fs.addFile(root, "c.jpg", "other".toByteArray(), modified = 100L)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = MediaStoreSource.IMAGES_AND_VIDEOS.treeUri,
        ).copy(
            mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
            mediaStoreDedupeByHash = true,
        )
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(2, s.uploaded)
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertTrue(f.remote.files.containsKey("camera/c.jpg"))
        assertFalse(f.remote.files.containsKey("camera/b.jpg"))
        assertTrue(s.messages.any { it.contains("skipped 1 duplicate media file by content hash") })
        assertEquals(setOf("a.jpg", "c.jpg"), f.store.state.syncedFiles.map { it.relativePath }.toSet())
    }

    @Test
    fun mediaStoreDedupeCanBeDisabledAndSafRulesNeverDedupe() {
        val f = EngineFixture()
        val root = addMediaTree(f, MediaStoreSource.IMAGES)
        f.fs.addFile(root, "b.jpg", "same".toByteArray())
        f.fs.addFile(root, "a.jpg", "same".toByteArray())
        val mediaRule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = MediaStoreSource.IMAGES.treeUri,
        ).copy(
            mediaStoreSource = MediaStoreSource.IMAGES,
            mediaStoreDedupeByHash = false,
        )
        f.setState(listOf(mediaRule))
        val s = sync(f)
        assertEquals(2, s.uploaded)
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertTrue(f.remote.files.containsKey("camera/b.jpg"))
        assertTrue(s.messages.none { it.contains("duplicate media") })

        // Non-MediaStore rules keep uploading both identical files even with
        // the default dedupe flag true.
        val g = EngineFixture()
        val safRoot = g.tree()
        g.fs.addFile(safRoot, "b.jpg", "same".toByteArray())
        g.fs.addFile(safRoot, "a.jpg", "same".toByteArray())
        val safRule = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "camera", include = listOf("jpg"))
        g.setState(listOf(safRule))
        val safSummary = sync(g)
        assertEquals(2, safSummary.uploaded)
        assertTrue(g.remote.files.containsKey("camera/a.jpg"))
        assertTrue(g.remote.files.containsKey("camera/b.jpg"))
    }

    @Test
    fun mediaStoreRuleFailsClearlyOnMissingPermissionAndSourceMismatch() {
        val f = EngineFixture()
        val root = addMediaTree(f)
        f.fs.addFile(root, "a.jpg", "x".toByteArray())
        f.fs.canReadTrees = false
        val deniedRule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            treeUri = MediaStoreSource.IMAGES_AND_VIDEOS.treeUri,
        ).copy(mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS)
        f.setState(listOf(deniedRule))
        val denied = sync(f)
        assertEquals(1, denied.errors)
        assertEquals(0, denied.uploaded)
        assertTrue(denied.messages.single().contains("MediaStore permission required"))

        val g = EngineFixture()
        g.fs.canReadTrees = true
        val mismatch = g.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            treeUri = MediaStoreSource.IMAGES.treeUri,
        ).copy(mediaStoreSource = MediaStoreSource.VIDEOS)
        g.setState(listOf(mismatch))
        val bad = sync(g)
        assertEquals(1, bad.errors)
        assertTrue(bad.messages.single().contains("does not match"))
        assertTrue(g.remote.files.isEmpty())
    }

    @Test
    fun mediaStoreTwoWayDeletionHonorsMassDeleteBrake() {
        val f = EngineFixture()
        val root = addMediaTree(f)
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            treeUri = MediaStoreSource.IMAGES_AND_VIDEOS.treeUri,
        ).copy(
            mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
            mediaStoreDedupeByHash = false,
        )
        seedTracked(f, rule, root, count = 10, deleteLocalIndexes = (1..6).toSet())
        val s = sync(f)
        assertTrue(s.safetyBlocked)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT.name, s.safetyReason)
        assertEquals(6, s.safetyDeleteCount)
        assertTrue(s.uploaded == 0)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertEquals(10, f.store.state.syncedFiles.size)
    }

    private fun sha256Hex(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun dedupeSkippedLocalPreservesTwoWayAndPropagateDeletionState() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES_AND_VIDEOS
        val root = addMediaTree(f, source)
        val localA = f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 100L)
        val localB = f.fs.addFile(root, "b.jpg", "same".toByteArray(), modified = 100L)
        f.remote.addFile("camera/a.jpg", "same".toByteArray())
        f.remote.addFile("camera/b.jpg", "DIFFERENT".toByteArray())
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "camera",
            include = listOf("jpg"),
            propagateDeletions = true,
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        val recordB = f.record(
            rule = rule,
            node = localB,
            relativePath = "b.jpg",
            syncedAt = f.now - day,
            remoteSize = 9,
            localSize = 4,
            localModified = 100L,
            localHash = sha256Hex("same"),
        )
        f.setState(listOf(rule), listOf(recordB))

        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.conflicts)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertFalse(f.remote.files.containsKey("camera/0.jpg"))
        assertArrayEquals("DIFFERENT".toByteArray(), f.remote.files["camera/b.jpg"])
        assertArrayEquals("same".toByteArray(), localB.content)
        assertTrue(localB.exists())
        assertTrue(localA.exists())
        assertTrue("skipped duplicate must not be downloaded/replaced", f.fs.createdTempNames.isEmpty())
        val keptRecordB = f.store.state.syncedFiles.single { it.relativePath == "b.jpg" }
        assertEquals(recordB, keptRecordB)
        assertFalse(keptRecordB.tombstone)
    }

    @Test
    fun dedupeSkippedLocalIsNotUploadedOrConflictedInUploadOnly() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES
        val root = addMediaTree(f, source)
        val localA = f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 100L)
        val localB = f.fs.addFile(root, "b.jpg", "same".toByteArray(), modified = 100L)
        f.remote.addFile("camera/b.jpg", "REMOTE-DIFF".toByteArray())
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        val recordB = f.record(
            rule = rule,
            node = localB,
            relativePath = "b.jpg",
            syncedAt = f.now - day,
            remoteSize = 11,
            localSize = 4,
            localModified = 100L,
            localHash = sha256Hex("same"),
        )
        f.setState(listOf(rule), listOf(recordB))

        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.conflicts)
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertArrayEquals("REMOTE-DIFF".toByteArray(), f.remote.files["camera/b.jpg"])
        assertTrue(localA.exists())
        assertTrue(localB.exists())
        assertTrue(f.fs.createdTempNames.isEmpty())
        assertEquals(recordB, f.store.state.syncedFiles.single { it.relativePath == "b.jpg" })
    }

    @Test
    fun smallerDuplicateAppearingWithDedupeToggledOnLeavesExistingSkippedRecordsUntouched() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES_AND_VIDEOS
        val root = addMediaTree(f, source)
        val localA = f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 1000L)
        val localB = f.fs.addFile(root, "b.jpg", "same".toByteArray(), modified = 1000L)
        var rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "camera",
            include = listOf("jpg"),
            propagateDeletions = true,
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = false)
        f.setState(listOf(rule))
        val first = sync(f)
        assertEquals(0, first.errors)
        assertEquals(2, first.uploaded)
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertTrue(f.remote.files.containsKey("camera/b.jpg"))
        val recordA = f.store.state.syncedFiles.single { it.relativePath == "a.jpg" }
        val recordB = f.store.state.syncedFiles.single { it.relativePath == "b.jpg" }

        // A lexicographically smaller duplicate appears and dedupe is toggled on.
        val localZero = f.fs.addFile(root, "0.jpg", "same".toByteArray(), modified = 1000L)
        rule = rule.copy(mediaStoreDedupeByHash = true)
        f.setState(listOf(rule), f.store.state.syncedFiles)
        val second = sync(f)
        assertEquals(0, second.errors)
        assertEquals(0, second.downloaded)
        assertEquals(0, second.conflicts)
        assertEquals(1, second.uploaded)
        assertTrue(f.remote.files.containsKey("camera/0.jpg"))
        assertTrue(f.remote.files.containsKey("camera/a.jpg"))
        assertTrue(f.remote.files.containsKey("camera/b.jpg"))
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.deleteConditionalCalls.isEmpty())
        assertTrue(localA.exists())
        assertTrue(localB.exists())
        assertTrue(localZero.exists())
        assertEquals(recordA, f.store.state.syncedFiles.single { it.relativePath == "a.jpg" })
        assertEquals(recordB, f.store.state.syncedFiles.single { it.relativePath == "b.jpg" })
    }

    @Test
    fun expiryDeleteFailureLogsErrorProtectsRecordAndKeepsCompletedTransfers() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..2) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("sync/$name", bytes)
            records += f.record(
                rule,
                local,
                relativePath = name,
                syncedAt = f.now - 10 * day,
                remoteSize = bytes.size.toLong(),
                localSize = bytes.size.toLong(),
                localModified = 500L + i,
                localHash = sha256Hex("v$i"),
            )
        }
        f.fs.addFile(root, "new.txt", "new".toByteArray(), modified = 777L)
        f.setState(listOf(rule), records)
        f.fs.beforeDelete = { node ->
            if (node.name == "f2.txt") throw SecurityException("ownership/consent denied")
        }
        val before = f.store.state.syncedFiles.associateBy { it.relativePath }

        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(1, s.deletedExpired)
        assertEquals(1, s.errors)
        assertTrue(f.remote.files.containsKey("sync/new.txt"))
        assertTrue(s.messages.any {
            it.contains("delete expired f2.txt failed") && it.contains("ownership/consent denied")
        })
        val byPath = f.store.state.syncedFiles.associateBy { it.relativePath }
        // Completed upload record persisted despite the expiry failure.
        assertTrue(byPath.containsKey("new.txt"))
        assertFalse(byPath.getValue("new.txt").tombstone)
        // Successful expiry tombstoned; failed one stays untouched and retryable.
        assertTrue(byPath.getValue("f1.txt").tombstone)
        assertEquals(before.getValue("f2.txt"), byPath.getValue("f2.txt"))
        assertFalse(byPath.getValue("f2.txt").tombstone)
        assertTrue(f.fs.find(before.getValue("f2.txt").localUri)!!.exists())
        val log = f.store.state.logs.last()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("delete expired f2.txt failed"))
    }

    @Test
    fun expiryLookupFailureLogsErrorProtectsRecordAndKeepsCompletedTransfers() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7)
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        var failNode: FakeLocalFs.Node? = null
        for (i in 1..2) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("sync/$name", bytes, modified = 800L + i)
            records += f.record(
                rule,
                local,
                relativePath = name,
                syncedAt = f.now - 10 * day,
                remoteSize = bytes.size.toLong(),
                localSize = bytes.size.toLong(),
                localModified = 500L + i,
                remoteModified = 0L,
                localHash = sha256Hex("v$i"),
            )
            if (i == 2) failNode = local
        }
        f.fs.addFile(root, "new.txt", "new".toByteArray(), modified = 777L)
        f.setState(listOf(rule), records)
        f.fs.singleErrorsByUri[failNode!!.uri] = IOException("MediaStore permission revoked")
        val before = f.store.state.syncedFiles.associateBy { it.relativePath }

        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(1, s.deletedExpired)
        assertEquals(1, s.errors)
        assertTrue(f.remote.files.containsKey("sync/new.txt"))
        assertTrue(s.messages.any {
            it.contains("check expired f2.txt failed") && it.contains("MediaStore permission revoked")
        })
        val byPath = f.store.state.syncedFiles.associateBy { it.relativePath }
        // Completed upload record persisted despite the expiry lookup failure.
        assertTrue(byPath.containsKey("new.txt"))
        assertFalse(byPath.getValue("new.txt").tombstone)
        // Successful expiry tombstoned; failed lookup record stays untouched/retryable.
        assertTrue(byPath.getValue("f1.txt").tombstone)
        assertEquals(before.getValue("f2.txt"), byPath.getValue("f2.txt"))
        assertFalse(byPath.getValue("f2.txt").tombstone)
        assertTrue(f.fs.find(before.getValue("f2.txt").localUri)!!.exists())
        val log = f.store.state.logs.last()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("check expired f2.txt failed"))
    }

    @Test
    fun unreadableMediaDedupeReadsOnceAndSkipsMigrationAndBaselineRehash() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES
        val root = addMediaTree(f, source)
        val recordedBytes = "recorded".toByteArray()
        val recordedLocal = f.fs.addFile(root, "recorded.jpg", recordedBytes, modified = 1000L)
        f.remote.addFile("camera/recorded.jpg", recordedBytes)
        val unrecordedBytes = "unrecorded".toByteArray()
        f.fs.addFile(root, "unrecorded.jpg", unrecordedBytes, modified = 2000L)
        f.remote.addFile("camera/unrecorded.jpg", unrecordedBytes)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        val legacyRecord = f.record(
            rule = rule,
            node = recordedLocal,
            relativePath = "recorded.jpg",
            syncedAt = f.now - day,
            remoteSize = recordedBytes.size.toLong(),
            localSize = recordedBytes.size.toLong(),
            localModified = 1000L,
            localHash = null,
        )
        f.setState(listOf(rule), listOf(legacyRecord))
        f.fs.failOpenInputForNames += setOf("recorded.jpg", "unrecorded.jpg")

        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        // One dedupe-pass read each; migration/baseline must not re-read them.
        assertEquals(1, f.fs.openInputAttemptsByName["recorded.jpg"])
        assertEquals(1, f.fs.openInputAttemptsByName["unrecorded.jpg"])
        val stored = f.store.state.syncedFiles.single()
        assertEquals(legacyRecord, stored)
        assertNull(stored.localHash)
    }

    @Test
    fun dedupeReusesRecordHashWhenMetadataMatchesAndRepersistsComputedHashes() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES
        val root = addMediaTree(f, source)
        val local = f.fs.addFile(root, "a.jpg", "same".toByteArray(), modified = 1000L)
        f.remote.addFile("camera/a.jpg", "same".toByteArray())
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        val rec = f.record(
            rule = rule,
            node = local,
            relativePath = "a.jpg",
            syncedAt = f.now - day,
            remoteSize = 4,
            localSize = 4,
            localModified = 1000L,
            localHash = sha256Hex("same"),
        )
        f.setState(listOf(rule), listOf(rec))
        val first = sync(f)
        assertEquals(0, first.errors)
        assertNull(f.fs.openInputAttemptsByName["a.jpg"])
        assertEquals(rec, f.store.state.syncedFiles.single { it.relativePath == "a.jpg" })

        // Metadata changed -> content hash must be recomputed (one read).
        local.modified = 2000L
        val second = sync(f)
        assertEquals(0, second.errors)
        assertEquals(1, f.fs.openInputAttemptsByName["a.jpg"])

        // Computed hash is persisted into a matching legacy record without one.
        val g = EngineFixture()
        val gRoot = addMediaTree(g, source)
        val gLocal = g.fs.addFile(gRoot, "a.jpg", "same".toByteArray(), modified = 1000L)
        g.remote.addFile("camera/a.jpg", "same".toByteArray())
        val gRule = g.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "camera",
            include = listOf("jpg"),
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = true)
        val legacyRec = g.record(
            rule = gRule,
            node = gLocal,
            relativePath = "a.jpg",
            syncedAt = g.now - day,
            remoteSize = 4,
            localSize = 4,
            localModified = 1000L,
            localHash = null,
        )
        g.setState(listOf(gRule), listOf(legacyRec))
        val migrated = sync(g)
        assertEquals(0, migrated.errors)
        assertEquals(sha256Hex("same"), g.store.state.syncedFiles.single { it.relativePath == "a.jpg" }.localHash)
    }

    @Test
    fun mediaStoreExpirySkippedWhileAnyOtherEnabledRuleExists() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES_AND_VIDEOS
        val root = addMediaTree(f, source)
        val mediaRule = f.rule(
            id = "media",
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "sync",
            deleteAfterDays = 7,
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = false)
        seedTracked(f, mediaRule, root, count = 1, expired = true)
        val records = f.store.state.syncedFiles
        val otherRoot = f.tree("primary:Other")
        f.fs.addFile(otherRoot, "doc.txt", "doc".toByteArray(), modified = 500L)
        val otherRule = f.rule(
            id = "other",
            treeId = "primary:Other",
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "docs",
        )
        f.setState(listOf(mediaRule, otherRule), records)
        val mediaLocal = f.fs.children(root).single { it.isFile }

        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(0, s.deletedExpired)
        assertFalse(s.safetyBlocked)
        assertTrue(mediaLocal.exists())
        assertTrue(s.messages.any { it.contains("delete-after-sync for MediaStore is skipped") })
        assertFalse(f.store.state.syncedFiles.any { it.tombstone })

        // Disabling the other rule allows conservative expiry again.
        f.setState(listOf(mediaRule, otherRule.copy(enabled = false)), f.store.state.syncedFiles)
        val again = sync(f)
        assertEquals(0, again.errors)
        assertEquals(1, again.deletedExpired)
        assertFalse(mediaLocal.exists())
        assertTrue(f.store.state.syncedFiles.single { it.ruleId == "media" }.tombstone)
    }

    @Test
    fun mediaStoreDownloadUsesFinalExtensionAndMimeForMediaTempsAndRejectsUnknown() {
        val f = EngineFixture()
        val source = MediaStoreSource.IMAGES_AND_VIDEOS
        val root = addMediaTree(f, source)
        f.remote.addFile("sync/photo.png", "PNGDATA".toByteArray())
        f.remote.addFile("sync/clip.mp4", "MP4DATA".toByteArray())
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "sync",
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = false)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(2, s.downloaded)
        val created = f.fs.createdFileMimes
        assertEquals(2, created.size)
        assertTrue(created.any { (name, mime) ->
            name.startsWith(".wds-part-") && name.endsWith(".png") && mime == "image/png"
        })
        assertTrue(created.any { (name, mime) ->
            name.startsWith(".wds-part-") && name.endsWith(".mp4") && mime == "video/mp4"
        })
        assertTrue(created.none { it.second == "image/jpeg" || it.second == "application/octet-stream" })
        assertArrayEquals(
            "PNGDATA".toByteArray(),
            (f.fs.children(root).single { it.name == "photo.png" } as FakeLocalFs.Node).content,
        )
        assertArrayEquals(
            "MP4DATA".toByteArray(),
            (f.fs.children(root).single { it.name == "clip.mp4" } as FakeLocalFs.Node).content,
        )
        assertTrue(f.fs.createdTempNames.all { it.endsWith(".png") || it.endsWith(".mp4") })

        // Unknown/unsupported media type is rejected clearly before any write.
        val g = EngineFixture()
        val gRoot = addMediaTree(g, source)
        g.remote.addFile("sync/mystery.bin", "???".toByteArray())
        val gRule = g.rule(
            mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "sync",
            treeUri = source.treeUri,
        ).copy(mediaStoreSource = source, mediaStoreDedupeByHash = false)
        g.setState(listOf(gRule))
        val bad = sync(g)
        assertEquals(1, bad.errors)
        assertEquals(0, bad.downloaded)
        assertTrue(bad.messages.any { it.contains("Unsupported media type") })
        assertTrue(g.fs.children(gRoot).none { it.name == "mystery.bin" })
        assertTrue(g.fs.createdFileMimes.isEmpty())
        assertTrue(g.fs.createdTempNames.isEmpty())
    }
}
