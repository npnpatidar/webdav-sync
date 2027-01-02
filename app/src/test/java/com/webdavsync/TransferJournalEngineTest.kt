package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.DebugBundleInput
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.EngineDeps
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.JournalAction
import com.webdavsync.sync.JournalEncodeResult
import com.webdavsync.sync.JournalEntry
import com.webdavsync.sync.JournalErrorClass
import com.webdavsync.sync.JournalOutcome
import com.webdavsync.sync.JournalOutcomeDirection
import com.webdavsync.sync.JournalRun
import com.webdavsync.sync.JournalRunPhase
import com.webdavsync.sync.JournalRunSource
import com.webdavsync.sync.JournalRunStatus
import com.webdavsync.sync.JournalRuleBinding
import com.webdavsync.sync.JournalStage
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import com.webdavsync.sync.TransferJournalHookPoint
import com.webdavsync.sync.TransferJournalHooks
import com.webdavsync.sync.toConfigState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * XFER-07 Slice S3a engine write-ahead journal tests (optional, default
 * disabled): disabled null store, intent-before-side-effect ordering for
 * uploads/replace uploads/remote deletes/local deletes/expiry, outcome before
 * record merge, failure/ambiguous/integrity markers, crash injection matrix,
 * run lifecycle retention vs clean trim, generation/rule/profile invalidation,
 * caps/TTL/prune/orphan cleanup, privacy/redaction/archive/debug exclusion,
 * and fail-safe journal store failures.
 */
class TransferJournalEngineTest {

    private val day = 24L * 60L * 60L * 1000L

    private class SimulatedCrash : Error("simulated process death")

    private fun sync(f: EngineFixture): RunSummary = runBlocking { f.engine.runAll() }

    private fun syncWithControl(f: EngineFixture, control: TransferControl): RunSummary =
        runBlocking { SyncEngine(f.deps, control = control).runAll() }

    private fun assertValidJournal(state: JournalState, label: String = "") {
        val error = TransferJournal.validateState(state)
        assertNull("$label journal state must be valid: $error", error)
        val encoded = TransferJournalCodec.encode(state)
        assertTrue("$label journal must encode: $encoded", encoded is JournalEncodeResult.Valid)
    }

    private fun journalJson(state: JournalState): String =
        (TransferJournalCodec.encode(state) as JournalEncodeResult.Valid).json

    private fun bindingOf(f: EngineFixture, rule: FolderRule): JournalRuleBinding =
        JournalRuleBinding.forRule(rule, f.profile)

    private fun runHeader(
        binding: JournalRuleBinding,
        runId: String,
        status: JournalRunStatus = JournalRunStatus.INTERRUPTED,
        updatedAt: Long = 5_000L,
    ): JournalRun {
        val started = maxOf(0L, updatedAt - 1_000L)
        return JournalRun(
            runId = runId,
            ruleId = binding.ruleId,
            profileId = binding.profileId,
            bindingHash = binding.bindingHash,
            ruleIdentityScope = binding.identityScope,
            startedAtEpochMs = started,
            updatedAtEpochMs = updatedAt,
            status = status,
            phase = JournalRunPhase.SCANNING,
            source = JournalRunSource.PERIODIC,
            completedCount = 0,
            lastHeartbeatEpochMs = updatedAt,
            pendingCleanup = false,
        )
    }

    private fun entry(
        binding: JournalRuleBinding,
        runId: String,
        relativePath: String = "a.txt",
        action: JournalAction = JournalAction.UPLOAD,
        stage: JournalStage = JournalStage.IN_FLIGHT,
        errorClass: JournalErrorClass? = null,
        outcome: JournalOutcome? = null,
        integrity: Boolean = false,
        updatedAt: Long = 5_000L,
        remoteEtag: String? = null,
        backupRef: String? = null,
    ): JournalEntry {
        val result = JournalEntry(
            entryKey = TransferJournal.entryKeyFor(binding.ruleId, relativePath, action),
            runId = runId,
            ruleId = binding.ruleId,
            profileId = binding.profileId,
            bindingHash = binding.bindingHash,
            relativePath = relativePath,
            action = action,
            stage = stage,
            localSize = 3L,
            localModified = 500L,
            localHash = "a".repeat(64),
            remoteSize = 3L,
            remoteEtag = remoteEtag,
            remoteModified = 500L,
            backupRef = backupRef,
            attemptCount = if (stage == JournalStage.PLANNED) 0 else 1,
            firstAttemptAtEpochMs = if (stage == JournalStage.PLANNED) 0L else updatedAt,
            updatedAtEpochMs = updatedAt,
            expiresAtEpochMs = TransferJournal.expiresAt(updatedAt),
            outcome = outcome,
            errorClass = errorClass,
            integrity = integrity,
        )
        val error = TransferJournal.validateEntry(result)
        require(error == null) { "invalid test journal entry fixture: $error" }
        return result
    }

    private fun seededState(
        generation: Long,
        runs: List<JournalRun>,
        entries: List<JournalEntry>,
    ): JournalState = JournalState(
        schemaVersion = TransferJournal.SCHEMA_VERSION,
        configGeneration = generation,
        updatedAtEpochMs = runs.maxOfOrNull { it.updatedAtEpochMs } ?: 0L,
        entries = entries,
        runs = runs,
    )

    private fun uploadRule(f: EngineFixture, root: FakeLocalFs.Node, name: String = "a.txt"):
        Pair<FolderRule, FakeLocalFs.Node> {
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        val local = f.fs.addFile(root, name, "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        return rule to local
    }

    // ---- default disabled ---------------------------------------------------

    @Test
    fun journalDisabledByDefaultNullStoreZeroJournalCallsAndUnchangedBehavior() {
        val f = EngineFixture()
        assertNull("EngineFixture must default journal disabled", f.deps.journalStore)
        assertNull(
            "EngineDeps must default journalStore to null",
            EngineDeps(
                store = f.store,
                fs = f.fs,
                remotes = { _, _ -> f.remote },
                secrets = f.secrets,
                clock = { f.now },
            ).journalStore,
        )
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/a.txt"])
        val record = f.store.state.syncedFiles.single()
        assertEquals("a.txt", record.relativePath)
        assertEquals(1, f.store.state.logs.size)
    }

    // ---- ordering: intent before side effect, outcome before merge ----------

    @Test
    fun uploadIntentBeforePutOutcomeBeforeRecordMergeAndSuccessTrimsMergedEntries() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.beforePut = { events += "put" }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val intentIndex = events.indexOf("journal:UPLOAD:IN_FLIGHT")
        val putIndex = events.indexOf("put")
        val outcomeIndex = events.indexOf("journal:UPLOAD:VERIFIED_DONE")
        val mergeIndex = events.indexOf("merge")
        assertTrue("intent must be committed before PUT: $events", intentIndex >= 0)
        assertTrue("PUT must follow intent: $events", putIndex > intentIndex)
        assertTrue("outcome must follow PUT: $events", outcomeIndex > putIndex)
        assertTrue("outcome must precede record merge: $events", mergeIndex > outcomeIndex)
        assertTrue("clean success trims merged entries", journal.state.entries.isEmpty())
        assertTrue("clean finished run header is pruned", journal.state.runs.isEmpty())
        assertValidJournal(journal.state, "after clean success")
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
    }

    @Test
    fun replaceUploadTrashFallbackOrdersTrashIntentStagesAndOutcomeBeforeMerge() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val local = f.fs.addFile(root, "rep.txt", "NEW".toByteArray(), modified = 900L)
        f.remote.addFile("sync/rep.txt", "OLD".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, local, relativePath = "rep.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.onMove = { _, _ -> events += "move" }
        f.remote.beforePut = { events += "put" }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val intent = events.indexOf("journal:REPLACE_UPLOAD:REMOTE_TRASH_INTENT")
        val move = events.indexOf("move")
        val trashed = events.indexOf("journal:REPLACE_UPLOAD:REMOTE_TRASHED")
        val inFlight = events.indexOf("journal:REPLACE_UPLOAD:IN_FLIGHT")
        val put = events.indexOf("put")
        val outcome = events.indexOf("journal:REPLACE_UPLOAD:VERIFIED_DONE")
        val merge = events.indexOf("merge")
        assertTrue("trash intent precedes MOVE: $events", intent >= 0 && intent < move)
        assertTrue("REMOTE_TRASHED follows MOVE: $events", trashed > move)
        assertTrue("IN_FLIGHT stage precedes PUT: $events", inFlight > trashed && inFlight < put)
        assertTrue("verified outcome follows PUT and precedes merge: $events",
            outcome > put && merge > outcome)
        assertTrue("only fallback trash move happened", f.remote.moveCalls.size == 1)
        val backup = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertArrayEquals("OLD".toByteArray(), f.remote.files[backup])
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/rep.txt"])
        assertEquals("NEW", String(local.content))
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after replace upload")
    }

    @Test
    fun replaceUploadStrongEtagIntentCarriesExpectedEtagBeforeConditionalPut() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
        )
        val local = f.fs.addFile(root, "rep.txt", "NEW".toByteArray(), modified = 900L)
        f.remote.addFile("sync/rep.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.etags["sync/rep.txt"] = "\"old-etag\""
        val rec = f.record(
            rule, local, relativePath = "rep.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            remoteEtag = "\"old-etag\"",
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.beforePutReplace = { _, _ -> events += "putReplace" }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val inFlight = events.indexOf("journal:REPLACE_UPLOAD:IN_FLIGHT")
        val put = events.indexOf("putReplace")
        val outcome = events.indexOf("journal:REPLACE_UPLOAD:VERIFIED_DONE")
        val merge = events.indexOf("merge")
        assertTrue("strong replace upload intent precedes conditional PUT: $events",
            inFlight >= 0 && put > inFlight)
        assertTrue("outcome precedes merge: $events", outcome > put && merge > outcome)
        assertTrue("no remote trash move for strong ETag replace", f.remote.moveCalls.isEmpty())
        assertEquals(listOf("sync/rep.txt" to "\"old-etag\""), f.remote.putReplaceCalls)
        val intentState = journal.committedStates.first { st ->
            st.entries.any { it.action == JournalAction.REPLACE_UPLOAD && it.stage == JournalStage.IN_FLIGHT }
        }
        val intent = intentState.entries.single()
        assertEquals("\"old-etag\"", intent.remoteEtag)
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after strong replace upload")
    }

    @Test
    fun deleteRemoteIntentBeforeMoveOutcomeBeforeMergeAndTrim() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        assertTrue(f.fs.delete(local))
        f.remote.onMove = { _, _ -> events += "move" }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(0, s.errors)
        val intent = events.indexOf("journal:DELETE_REMOTE:IN_FLIGHT")
        val move = events.indexOf("move")
        val outcome = events.indexOf("journal:DELETE_REMOTE:VERIFIED_DONE")
        val merge = events.indexOf("merge")
        assertTrue("delete-remote intent precedes MOVE: $events", intent >= 0 && intent < move)
        assertTrue("outcome follows MOVE and precedes merge: $events", outcome > move && merge > outcome)
        val backup = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertArrayEquals("old".toByteArray(), f.remote.files[backup])
        assertFalse(f.remote.files.containsKey("sync/gone.txt"))
        assertTrue("removed record", f.store.state.syncedFiles.none { it.relativePath == "gone.txt" })
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after delete remote")
    }

    @Test
    fun deleteLocalIntentBeforeTrashMoveOutcomeBeforeMergeAndTrim() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "local-del.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, local, relativePath = "local-del.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.renameOverride = { _, newName ->
            if (newName.startsWith(".wds-trash-")) events += "move"
            null
        }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(0, s.errors)
        val intent = events.indexOf("journal:DELETE_LOCAL:IN_FLIGHT")
        val move = events.indexOf("move")
        val outcome = events.indexOf("journal:DELETE_LOCAL:VERIFIED_DONE")
        val merge = events.indexOf("merge")
        assertTrue("delete-local intent precedes local move: $events", intent >= 0 && intent < move)
        assertTrue("outcome follows move and precedes merge: $events", outcome > move && merge > outcome)
        assertTrue(f.fs.children(root).none { it.name == "local-del.txt" })
        val trash = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (trash as FakeLocalFs.Node).content)
        assertTrue(f.store.state.syncedFiles.none { it.relativePath == "local-del.txt" })
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after delete local")
    }

    @Test
    fun expiryIntentBeforeFsDeleteOutcomeBeforeMergeAndTombstoneBaseline() {
        val events = mutableListOf<String>()
        val journal = FakeJournalStore()
        journal.onCommitted = { state ->
            state.entries.forEach { events += "journal:${it.action}:${it.stage}" }
        }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            deleteAfterDays = 7,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "expired.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/expired.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "expired.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.beforeDelete = { node -> if (node.name == "expired.txt") events += "delete" }
        f.store.beforeUpdateSyncedIfRule = { events += "merge" }
        val s = sync(f)
        assertEquals(0, s.errors)
        assertEquals(1, s.deletedExpired)
        val intent = events.indexOf("journal:EXPIRY_DELETE:IN_FLIGHT")
        val delete = events.indexOf("delete")
        val outcome = events.indexOf("journal:EXPIRY_DELETE:VERIFIED_DONE")
        val merge = events.indexOf("merge")
        assertTrue("expiry intent precedes fs.delete: $events", intent >= 0 && intent < delete)
        assertTrue("expiry outcome follows delete and precedes merge: $events",
            outcome > delete && merge > outcome)
        assertFalse(f.fs.children(root).any { it.name == "expired.txt" })
        assertTrue(f.store.state.syncedFiles.single().tombstone)
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after expiry delete")
    }

    // ---- intent write failure fails closed ----------------------------------

    @Test
    fun uploadIntentWriteFailureAbortsPutAndProtectsPath() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        journal.afterTransformFailure = { next ->
            next.entries.any { it.ruleId == rule.id && it.stage == JournalStage.IN_FLIGHT }
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertFalse("no PUT after failed intent", f.remote.files.containsKey("sync/a.txt"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue("intent must not be claimed committed", journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after failed intent")
    }

    @Test
    fun replaceUploadIntentWriteFailureAbortsTrashMoveAndPut() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val local = f.fs.addFile(root, "rep.txt", "NEW".toByteArray(), modified = 900L)
        f.remote.addFile("sync/rep.txt", "OLD".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, local, relativePath = "rep.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        journal.afterTransformFailure = { next ->
            next.entries.any {
                it.ruleId == rule.id && it.stage == JournalStage.REMOTE_TRASH_INTENT
            }
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue("no remote trash MOVE after failed intent", f.remote.moveCalls.isEmpty())
        assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/rep.txt"])
        assertFalse(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertEquals(listOf("rep.txt"), f.store.state.syncedFiles.map { it.relativePath })
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after failed replace intent")
    }

    @Test
    fun deleteRemoteIntentWriteFailureAbortsMoveAndKeepsRecord() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        assertTrue(f.fs.delete(local))
        journal.afterTransformFailure = { next ->
            next.entries.any { it.ruleId == rule.id && it.stage == JournalStage.IN_FLIGHT }
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue("no remote MOVE after failed intent", f.remote.moveCalls.isEmpty())
        assertArrayEquals("old".toByteArray(), f.remote.files["sync/gone.txt"])
        assertEquals(listOf("gone.txt"), f.store.state.syncedFiles.map { it.relativePath })
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after failed delete remote intent")
    }

    @Test
    fun deleteLocalIntentWriteFailureAbortsTrashMoveAndKeepsFileAndRecord() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "local-del.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, local, relativePath = "local-del.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        journal.afterTransformFailure = { next ->
            next.entries.any { it.ruleId == rule.id && it.stage == JournalStage.IN_FLIGHT }
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue(f.fs.children(root).any { it.name == "local-del.txt" })
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals(listOf("local-del.txt"), f.store.state.syncedFiles.map { it.relativePath })
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after failed delete local intent")
    }

    @Test
    fun expiryIntentWriteFailureAbortsDeleteAndKeepsTombstoneAbsent() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            deleteAfterDays = 7,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "expired.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/expired.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "expired.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        journal.afterTransformFailure = { next ->
            next.entries.any { it.ruleId == rule.id && it.stage == JournalStage.IN_FLIGHT }
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertEquals(0, s.deletedExpired)
        assertTrue(f.fs.children(root).any { it.name == "expired.txt" })
        val record = f.store.state.syncedFiles.single()
        assertFalse(
            "tombstone must not be written after failed expiry intent",
            record.tombstone,
        )
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after failed expiry intent")
    }

    // ---- outcome failures / failure + ambiguous + integrity markers ---------

    @Test
    fun outcomeWriteFailureAfterVerifiedUploadLeavesIntentAndNoRecord() {
        val journal = FakeJournalStore()
        lateinit var f: EngineFixture
        val hooks = TransferJournalHooks { point, _, _ ->
            if (point == TransferJournalHookPoint.AFTER_SIDE_EFFECT) {
                journal.afterTransformFailure = { next ->
                    next.entries.any {
                        it.relativePath == "a.txt" && it.stage != JournalStage.IN_FLIGHT
                    }
                }
            }
        }
        f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.errors)
        assertArrayEquals("side effect happened once", "abc".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue("no synced baseline after failed outcome", f.store.state.syncedFiles.isEmpty())
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.IN_FLIGHT, entry.stage)
        assertNull(entry.outcome)
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
        assertValidJournal(journal.state, "after outcome failure")
    }

    @Test
    fun deleteRemoteOutcomeWriteFailureLeavesIntentAndDoesNotRemoveRecord() {
        val journal = FakeJournalStore()
        val hooks = TransferJournalHooks { point, _, _ ->
            if (point == TransferJournalHookPoint.AFTER_SIDE_EFFECT) {
                journal.afterTransformFailure = { next ->
                    next.entries.any {
                        it.action == JournalAction.DELETE_REMOTE &&
                            it.stage != JournalStage.IN_FLIGHT
                    }
                }
            }
        }
        val f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        assertTrue(f.fs.delete(local))
        val s = sync(f)
        assertEquals(1, s.errors)
        val backup = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertArrayEquals("old".toByteArray(), f.remote.files[backup])
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.IN_FLIGHT, entry.stage)
        assertNull(entry.outcome)
        assertValidJournal(journal.state, "after delete remote outcome failure")
    }

    @Test
    fun explicitUploadFailureRecordsAllowlistedErrorClassAndRetainsFailedEntry() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.failPut = { HttpStatusException(412, "PRECONDITION FAILED raw body") }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.FAILED, entry.stage)
        assertEquals(JournalErrorClass.PRECONDITION_FAILED, entry.errorClass)
        assertNull(entry.outcome)
        assertValidJournal(journal.state, "after explicit failure")
        val json = journalJson(journal.state)
        assertFalse(json.contains("raw body"))
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
    }

    @Test
    fun ambiguousUploadFailureRecordsAmbiguousStageLeavingIntentForRecovery() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.failPut = { SocketTimeoutException("lost response after body secret") }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.AMBIGUOUS, entry.stage)
        assertNull(entry.errorClass)
        assertNull(entry.outcome)
        assertValidJournal(journal.state, "after ambiguous failure")
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
    }

    @Test
    fun integrityMismatchRecordsIntegrityMarkerEntryAndExistingMarkerRecord() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.putResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.INTEGRITY_MARKER, entry.stage)
        assertTrue(entry.integrity)
        assertEquals(JournalErrorClass.INTEGRITY_MISMATCH, entry.errorClass)
        val outcome = entry.outcome
        assertNotNull(outcome)
        assertTrue(outcome!!.integrityMismatch)
        assertValidJournal(journal.state, "after integrity marker")
        val record = f.store.state.syncedFiles.single()
        assertTrue("existing engine integrity marker record still persisted", record.integrityMismatch)
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
    }

    // ---- crash injection matrix ---------------------------------------------

    private fun crashOn(point: TransferJournalHookPoint): EngineFixture {
        val journal = FakeJournalStore()
        val hooks = TransferJournalHooks { p, _, _ ->
            if (p == point) throw SimulatedCrash()
        }
        val f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        return f
    }

    private fun runExpectingCrash(f: EngineFixture) {
        var crashed = false
        try {
            sync(f)
        } catch (_: SimulatedCrash) {
            crashed = true
        }
        assertTrue("expected simulated crash", crashed)
    }

    @Test
    fun crashAfterIntentBeforeSideEffectLeavesNoRemoteMutationAndPendingIntent() {
        val f = crashOn(TransferJournalHookPoint.AFTER_INTENT_COMMITTED)
        runExpectingCrash(f)
        assertFalse(f.remote.files.containsKey("sync/a.txt"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = (f.journalStore as FakeJournalStore).state.entries.single()
        assertEquals(JournalStage.IN_FLIGHT, entry.stage)
        assertNull(entry.outcome)
        assertEquals(JournalRunStatus.INTERRUPTED,
            (f.journalStore as FakeJournalStore).state.runs.single().status)
        assertValidJournal((f.journalStore as FakeJournalStore).state, "crash after intent")
    }

    @Test
    fun crashAfterSideEffectBeforeOutcomeLeavesIntentAndNoRecord() {
        val f = crashOn(TransferJournalHookPoint.AFTER_SIDE_EFFECT)
        runExpectingCrash(f)
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = (f.journalStore as FakeJournalStore).state.entries.single()
        assertEquals(JournalStage.IN_FLIGHT, entry.stage)
        assertNull(entry.outcome)
        assertValidJournal((f.journalStore as FakeJournalStore).state, "crash after side effect")
    }

    @Test
    fun crashAfterOutcomeBeforeRecordMergeLeavesVerifiedPendingOutcomeNoRecord() {
        val f = crashOn(TransferJournalHookPoint.AFTER_OUTCOME_COMMITTED)
        runExpectingCrash(f)
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = (f.journalStore as FakeJournalStore).state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertNotNull(entry.outcome)
        assertEquals(3L, entry.outcome!!.localSize)
        assertEquals(3L, entry.outcome.remoteSize)
        assertValidJournal((f.journalStore as FakeJournalStore).state, "crash after outcome")
    }

    @Test
    fun crashAfterRecordMergeBeforeTrimKeepsRecordsAndPendingOutcome() {
        val f = crashOn(TransferJournalHookPoint.AFTER_RECORD_MERGE)
        runExpectingCrash(f)
        assertArrayEquals("abc".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = (f.journalStore as FakeJournalStore).state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertNotNull(entry.outcome)
        assertValidJournal((f.journalStore as FakeJournalStore).state, "crash after merge")
    }

    @Test
    fun crashBeforeTrimKeepsRecordsAndPendingOutcome() {
        val f = crashOn(TransferJournalHookPoint.BEFORE_TRIM)
        runExpectingCrash(f)
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = (f.journalStore as FakeJournalStore).state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertValidJournal((f.journalStore as FakeJournalStore).state, "crash before trim")
    }

    @Test
    fun trimStoreFailureDuringFinishDoesNotCrashOrLoseEntries() {
        val journal = FakeJournalStore()
        val hooks = TransferJournalHooks { point, _, _ ->
            if (point == TransferJournalHookPoint.BEFORE_TRIM) {
                journal.afterTransformFailure = { next ->
                    next.entries.isEmpty()
                }
            }
        }
        val f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertValidJournal(journal.state, "after trim failure")
    }

    // ---- run lifecycle retention -------------------------------------------

    @Test
    fun pausedRunRetainsMergedEntryAndMarksRunPaused() {
        val journal = FakeJournalStore()
        val control = TransferControl()
        val hooks = TransferJournalHooks { point, _, path ->
            if (point == TransferJournalHookPoint.AFTER_OUTCOME_COMMITTED && path == "a.txt") {
                control.requestPause()
            }
        }
        val f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "def".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = syncWithControl(f, control)
        assertTrue(s.paused)
        assertFalse(f.remote.files.containsKey("sync/b.txt"))
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = journal.state.entries.single()
        assertEquals("a.txt", entry.relativePath)
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertEquals(JournalRunStatus.PAUSED, journal.state.runs.single().status)
        assertValidJournal(journal.state, "after paused run")
    }

    @Test
    fun cancelledRunRetainsMergedEntryAndMarksRunInterrupted() {
        val journal = FakeJournalStore()
        val control = TransferControl()
        val hooks = TransferJournalHooks { point, _, path ->
            if (point == TransferJournalHookPoint.AFTER_OUTCOME_COMMITTED && path == "a.txt") {
                control.requestCancel()
            }
        }
        val f = EngineFixture(journalStore = journal, journalHooks = hooks)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "def".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = syncWithControl(f, control)
        assertTrue(s.cancelled)
        assertFalse(f.remote.files.containsKey("sync/b.txt"))
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
        assertValidJournal(journal.state, "after cancelled run")
    }

    @Test
    fun errorRunRetainsSuccessfulAndFailedEntriesWithoutDuplicateBaselines() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.fs.addFile(root, "bad.txt", "bad".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.failPut = { path ->
            if (path == "sync/bad.txt") HttpStatusException(403, "forbidden") else null
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        assertEquals(1, s.uploaded)
        assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })
        assertEquals(2, journal.state.entries.size)
        val byPath = journal.state.entries.associateBy { it.relativePath }
        assertEquals(JournalStage.VERIFIED_DONE, byPath.getValue("a.txt").stage)
        assertEquals(JournalStage.FAILED, byPath.getValue("bad.txt").stage)
        assertEquals(JournalErrorClass.PERMISSION_DENIED, byPath.getValue("bad.txt").errorClass)
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
        assertValidJournal(journal.state, "after error run")
    }

    @Test
    fun safetyBlockedRunRetainsPreExistingPendingEntryAndDoesNotMutateRemote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = false,
        )
        val locals = mutableListOf<FakeLocalFs.Node>()
        val records = mutableListOf<SyncedFileRecord>()
        for (i in 0 until 6) {
            val name = "gone-$i.txt"
            val node = f.fs.addFile(root, name, "old".toByteArray(), modified = 500L)
            locals += node
            f.remote.addFile("sync/$name", "old".toByteArray())
            records += f.record(
                rule, node, relativePath = name, syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
        }
        f.setState(listOf(rule), records)
        locals.forEach { assertTrue(f.fs.delete(it)) }
        val binding = bindingOf(f, rule)
        val oldRun = runHeader(binding, "old-run", status = JournalRunStatus.ACTIVE, updatedAt = 2_000L)
        val oldEntry = entry(
            binding, "old-run", relativePath = "preexisting.txt",
            stage = JournalStage.IN_FLIGHT, updatedAt = 2_000L,
        )
        val journal = FakeJournalStore(seededState(0L, listOf(oldRun), listOf(oldEntry)))
        // Attach the seeded journal to the existing fixture via deps.copy.
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val s = runBlocking { engine.runAll() }
        assertTrue(s.safetyBlocked)
        assertTrue("safety-blocked run must not move remote files", f.remote.moveCalls.isEmpty())
        assertEquals(6, f.remote.files.count { it.key.startsWith("sync/gone-") })
        val retained = journal.state.entries.single { it.relativePath == "preexisting.txt" }
        assertEquals(JournalStage.IN_FLIGHT, retained.stage)
        val oldRetained = journal.state.runs.single { it.runId == "old-run" }
        assertEquals(JournalRunStatus.INTERRUPTED, oldRetained.status)
        assertValidJournal(journal.state, "after safety blocked run")
    }

    @Test
    fun failedRecordCommitRetainsVerifiedEntriesForRecovery() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.store.updateSyncedIfRuleError = IOException("store commit failed")
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val entry = journal.state.entries.single()
        assertEquals(JournalStage.VERIFIED_DONE, entry.stage)
        assertNotNull(entry.outcome)
        assertEquals(JournalRunStatus.INTERRUPTED, journal.state.runs.single().status)
        assertValidJournal(journal.state, "after failed record commit")
    }

    // ---- trim only current merged entries / repeated runs -------------------

    @Test
    fun successTrimsOnlyCurrentMergedEntriesAndRepeatedRunsDoNotDuplicate() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val binding = bindingOf(f, rule)
        val oldRun = runHeader(binding, "old-run", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldEntry = entry(
            binding, "old-run", relativePath = "attention.txt",
            action = JournalAction.DELETE_REMOTE, stage = JournalStage.NEEDS_ATTENTION,
            errorClass = JournalErrorClass.UNKNOWN, updatedAt = 5_000L,
        )
        val journal = FakeJournalStore(seededState(0L, listOf(oldRun), listOf(oldEntry)))
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val first = runBlocking { engine.runAll() }
        assertEquals(1, first.uploaded)
        assertEquals(0, first.errors)
        assertEquals(listOf("attention.txt"), journal.state.entries.map { it.relativePath })
        assertEquals(JournalStage.NEEDS_ATTENTION, journal.state.entries.single().stage)
        assertEquals(1, f.store.state.syncedFiles.size)
        val putsAfterFirst = f.remote.putWithChecksumCalls
        assertValidJournal(journal.state, "after trim with preexisting entry")
        val second = runBlocking { engine.runAll() }
        assertEquals(0, second.uploaded)
        assertEquals(0, second.errors)
        assertEquals(putsAfterFirst, f.remote.putWithChecksumCalls)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertEquals(listOf("attention.txt"), journal.state.entries.map { it.relativePath })
        assertValidJournal(journal.state, "after repeated run")
    }

    @Test
    fun cleanRepeatedRunLeavesEmptyValidJournalNoDuplicatePut() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val first = sync(f)
        assertEquals(1, first.uploaded)
        assertEquals(1, f.remote.putWithChecksumCalls)
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after first clean run")
        val second = sync(f)
        assertEquals(0, second.uploaded)
        assertEquals(0, second.errors)
        assertEquals(1, f.remote.putWithChecksumCalls)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after second clean run")
    }

    // ---- generation / rule / profile invalidation ---------------------------

    @Test
    fun generationMismatchInvalidatesOldEntriesGloballyAndRecordsCurrentGeneration() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.store.journalGeneration = 1L
        val binding = bindingOf(f, rule)
        val oldRun = runHeader(binding, "old-run", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldEntry = entry(
            binding, "old-run", relativePath = "stale.txt",
            stage = JournalStage.IN_FLIGHT, updatedAt = 5_000L,
        )
        val journal = FakeJournalStore(seededState(0L, listOf(oldRun), listOf(oldEntry)))
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val s = runBlocking { engine.runAll() }
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertEquals(1L, journal.state.configGeneration)
        assertTrue(journal.state.entries.isEmpty())
        assertTrue(journal.state.runs.isEmpty())
        assertValidJournal(journal.state, "after generation invalidation")
    }

    @Test
    fun ruleIdentityBindingMismatchInvalidatesStaleEntriesForFreshRule() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val oldBinding = JournalRuleBinding.forRule(rule.copy(remotePath = "oldsync"), f.profile)
        val oldRun = runHeader(oldBinding, "old-run", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldEntry = entry(
            oldBinding, "old-run", relativePath = "stale.txt",
            stage = JournalStage.IN_FLIGHT, updatedAt = 5_000L,
        )
        val journal = FakeJournalStore(seededState(0L, listOf(oldRun), listOf(oldEntry)))
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val s = runBlocking { engine.runAll() }
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertTrue(journal.state.entries.isEmpty())
        assertTrue(journal.state.runs.isEmpty())
        assertValidJournal(journal.state, "after binding mismatch invalidation")
    }

    @Test
    fun midRunRuleIdentityChangeClearsStaleRuleEntriesButPreservesOtherRules() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule1 = f.rule(id = "r1", mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        val rule2 = f.rule(id = "r2", mode = SyncMode.DOWNLOAD_ONLY, remotePath = "other")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule1, rule2))
        val binding1 = bindingOf(f, rule1)
        val binding2 = bindingOf(f, rule2)
        val oldRun1 = runHeader(binding1, "old-1", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldRun2 = runHeader(binding2, "old-2", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldEntry1 = entry(
            binding1, "old-1", relativePath = "stale-1.txt",
            action = JournalAction.DELETE_REMOTE, stage = JournalStage.NEEDS_ATTENTION,
            errorClass = JournalErrorClass.UNKNOWN, updatedAt = 5_000L,
        )
        val oldEntry2 = entry(
            binding2, "old-2", relativePath = "keep-2.txt",
            action = JournalAction.DELETE_REMOTE, stage = JournalStage.NEEDS_ATTENTION,
            errorClass = JournalErrorClass.UNKNOWN, updatedAt = 5_000L,
        )
        journal.state = seededState(
            0L,
            listOf(oldRun1, oldRun2),
            listOf(oldEntry1, oldEntry2),
        )
        f.remote.beforePut = { _ ->
            f.store.state = f.store.state.copy(
                rules = listOf(rule1.copy(remotePath = "changed"), rule2),
            )
        }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertTrue("stale rule journal entries cleared", journal.state.entries.none { it.ruleId == "r1" })
        assertEquals(listOf("keep-2.txt"), journal.state.entries.map { it.relativePath })
        assertTrue(journal.state.runs.none { it.ruleId == "r1" })
        assertValidJournal(journal.state, "after mid-run rule identity change")
    }

    @Test
    fun midRunProfileAccountChangeClearsStaleRuleEntries() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val binding = bindingOf(f, rule)
        val oldRun = runHeader(binding, "old-run", status = JournalRunStatus.INTERRUPTED, updatedAt = 5_000L)
        val oldEntry = entry(
            binding, "old-run", relativePath = "stale.txt",
            stage = JournalStage.IN_FLIGHT, updatedAt = 5_000L,
        )
        journal.state = seededState(0L, listOf(oldRun), listOf(oldEntry))
        f.remote.beforePut = { _ ->
            f.store.state = f.store.state.copy(
                profiles = listOf(
                    ServerProfile("p1", "Home", "https://other.example/dav", "me", "pw-password"),
                ),
            )
        }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertTrue("profile account change clears stale journal entries", journal.state.entries.isEmpty())
        assertTrue(journal.state.runs.isEmpty())
        assertValidJournal(journal.state, "after mid-run profile change")
    }

    @Test
    fun midRunRuleIdentityChangeWithClearRuleFailureNeverCrashes() {
        val journal = FakeJournalStore()
        journal.clearRuleError = IOException("clear failed")
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.beforePut = { _ ->
            f.store.state = f.store.state.copy(
                rules = listOf(rule.copy(enabled = false)),
            )
        }
        val s = sync(f)
        assertEquals(1, s.uploaded)
        assertTrue(journal.calls.any { it == "clearRule:r1" })
        // Stale entries may remain after a failed clear but must be valid and
        // are ignored fail-closed by binding/generation validation next time.
        assertValidJournal(journal.state, "after clearRule failure")
    }

    // ---- caps / TTL / prune / orphan cleanup --------------------------------

    @Test
    fun staleInterruptedRunAndOrphanEntryArePrunedAtRuleStart() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val binding = bindingOf(f, rule)
        val oldTimestamp = f.now - 8 * day
        val staleRun = runHeader(
            binding, "stale-run", status = JournalRunStatus.INTERRUPTED,
            updatedAt = oldTimestamp,
        )
        val expiredDone = entry(
            binding, "stale-run", relativePath = "expired-done.txt",
            stage = JournalStage.VERIFIED_DONE, updatedAt = oldTimestamp,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                localSize = 3L,
                localModified = 500L,
                remoteSize = 3L,
                remoteModified = 500L,
            ),
        )
        val orphan = entry(
            binding, "missing-run", relativePath = "orphan.txt",
            stage = JournalStage.IN_FLIGHT, updatedAt = 5_000L,
        )
        val initial = seededState(0L, listOf(staleRun), listOf(expiredDone, orphan))
        // Deliberately contains an orphan entry + expired evictable entry to
        // prove recorder start validation/prune cleans both before adding work.
        val journal = FakeJournalStore(initial)
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val s = runBlocking { engine.runAll() }
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        assertTrue("expired evicted-done entry pruned", journal.state.entries.isEmpty())
        assertTrue("stale interrupted run pruned", journal.state.runs.isEmpty())
        assertValidJournal(journal.state, "after stale/orphan prune")
    }

    @Test
    fun protectedEntryCapPressureFailsClosedWithoutDroppingRecoveryState() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "new.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val binding = bindingOf(f, rule)
        val runId = "full-run"
        val runs = listOf(runHeader(binding, runId, status = JournalRunStatus.ACTIVE, updatedAt = 5_000L))
        val entries = (0 until TransferJournal.MAX_ENTRIES_PER_RULE).map { index ->
            entry(
                binding, runId, relativePath = "p$index.txt",
                stage = JournalStage.IN_FLIGHT, updatedAt = 5_000L,
            )
        }
        val initial = seededState(0L, runs, entries)
        assertNull(TransferJournal.validateState(initial))
        val journal = FakeJournalStore(initial)
        val engine = SyncEngine(f.deps.copy(journalStore = journal))
        val s = runBlocking { engine.runAll() }
        assertEquals(1, s.errors)
        assertFalse("new upload must fail closed when journal is full", f.remote.files.containsKey("sync/new.txt"))
        assertEquals(TransferJournal.MAX_ENTRIES_PER_RULE, journal.state.entries.size)
        assertTrue(journal.state.entries.all { it.stage == JournalStage.IN_FLIGHT })
        assertTrue(journal.state.entries.none { it.relativePath == "new.txt" })
        assertValidJournal(journal.state, "at protected cap pressure")
    }

    // ---- privacy / redaction / exclusions ------------------------------------

    @Test
    fun journalSerializationExcludesSecretsUrlsUrisBodiesAndRedactsToString() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "sync",
            passphrase = "rule-passphrase-secret",
        )
        val secretProfile = ServerProfile(
            "p1",
            "Secret Home",
            "https://unique-secret-host.example/private-dav",
            "unique-secret-user",
            "pw-password",
        )
        val local = f.fs.addFile(
            root, "private-note.txt", "BODY-SECRET-TOKEN".toByteArray(), modified = 500L,
        )
        f.setState(listOf(rule), profile = secretProfile)
        f.remote.failPut = {
            IOException("RAW-SERVER-BODY-SECRET <html>password=hunter2</html>")
        }
        val s = sync(f)
        assertEquals(1, s.errors)
        val entry = journal.state.entries.single()
        assertEquals("private-note.txt", entry.relativePath)
        val json = journalJson(journal.state)
        val forbidden = listOf(
            secretProfile.baseUrl,
            "unique-secret-host.example",
            secretProfile.username,
            "pw-password",
            "rule-passphrase-secret",
            "content://",
            "primary:",
            local.uri,
            local.docId,
            "BODY-SECRET-TOKEN",
            "RAW-SERVER-BODY-SECRET",
            "hunter2",
            "<html>",
            "password=",
        )
        for (value in forbidden) {
            assertFalse("journal leaked [$value]: $json", json.contains(value))
        }
        val entryText = entry.toString()
        assertFalse(entryText.contains("private-note"))
        assertFalse(entryText.contains(rule.id))
        assertFalse(entryText.contains(f.profile.id))
        assertFalse(entryText.contains(entry.bindingHash))
        assertFalse(entryText.contains("hunter2"))
        val stateText = journal.state.toString()
        assertFalse(stateText.contains("private-note"))
        assertFalse(stateText.contains(rule.id))
        assertFalse(stateText.contains(f.profile.id))
        assertValidJournal(journal.state, "privacy run")
    }

    @Test
    fun blockedMarkerFileNameFailsClosedAndIsNotPersisted() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "http:secret.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.errors)
        assertTrue("prohibited marker path must not reach remote", f.remote.files.isEmpty())
        assertTrue(journal.state.entries.isEmpty())
        assertFalse(journalJson(journal.state).contains("http:secret.txt"))
        assertValidJournal(journal.state, "after blocked marker path")
    }

    @Test
    fun journalExcludedFromConfigStateArchiveAndDebugBundle() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        f.remote.failPut = { IOException("boom") }
        sync(f)
        assertTrue(journal.state.entries.isNotEmpty())
        val config = f.store.state.toConfigState()
        val configFields = config.javaClass.declaredFields.map { it.name.lowercase() }
        assertTrue("ConfigState must not contain journal fields: $configFields",
            configFields.none { it.contains("journal") || it.contains("entry") })
        ConfigArchive.export(config, "correct horse battery staple ✓")
        val bundle = DiagnosticsBundle.build(
            DebugBundleInput(
                appVersion = "0.8.0",
                androidVersion = "14",
                deviceModel = "Test",
                locale = "en-IN",
                timezone = "Asia/Kolkata",
                profileCount = 1,
                ruleCount = 1,
                logs = emptyList(),
                redactionLevel = LogRedactionLevel.PATHS,
                generatedAtEpochMs = 1_700_000_000_000L,
            ),
        )
        assertFalse(bundle.contains("journal"))
        assertFalse(bundle.contains("entryKey"))
        assertFalse(bundle.contains("configGeneration"))
        assertFalse(bundle.contains("a.txt"))
        assertTrue("journal itself still has the recorded entry for S3b",
            journal.state.entries.isNotEmpty())
        assertValidJournal(journal.state, "after archive/debug checks")
    }

    // ---- journal store failures fail-safe -----------------------------------

    @Test
    fun journalLoadFailureFailsClosedWithoutRemoteMutationOrCrash() {
        val journal = FakeJournalStore()
        journal.loadError = IOException("disk read failed")
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.errors)
        assertFalse(f.remote.files.containsKey("sync/a.txt"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after load failure")
    }

    @Test
    fun journalStartWriteFailureFailsClosedWithoutCrash() {
        val journal = FakeJournalStore()
        journal.beforeTryUpdate = { throw IOException("disk full") }
        val f = EngineFixture(journalStore = journal)
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.errors)
        assertFalse(f.remote.files.containsKey("sync/a.txt"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(journal.state.entries.isEmpty())
        assertValidJournal(journal.state, "after start write failure")
    }

    @Test
    fun negativeJournalGenerationSentinelFailsClosedWithoutJournalWrites() {
        val journal = FakeJournalStore()
        val f = EngineFixture(journalStore = journal)
        f.store.journalGenerationReadFailure = true
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        f.setState(listOf(rule))
        val s = sync(f)
        assertEquals(1, s.errors)
        assertFalse(f.remote.files.containsKey("sync/a.txt"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue("generation failure must not write journal", journal.calls.isEmpty())
        assertValidJournal(journal.state, "after generation sentinel")
    }
}
