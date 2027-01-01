package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.JobKind
import com.webdavsync.sync.JobKeys
import com.webdavsync.sync.JobScope
import com.webdavsync.sync.JobStages
import com.webdavsync.sync.RuleJobExecutor
import com.webdavsync.sync.RuleRecordCommitter
import com.webdavsync.sync.RuleRunList
import com.webdavsync.sync.RuleRunMap
import com.webdavsync.sync.RuleRunSet
import com.webdavsync.sync.SchedulerControl
import com.webdavsync.sync.StageKind
import com.webdavsync.sync.SchedulerHooks
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.SyncCollectionFallbackReason
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncListingBinding
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingEntry
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.SyncTokenFetchResult
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.baselineFromFullListing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * ARCH-03 Slice B2 equivalence and stage-boundary safety tests: extracting
 * engine actions into sequential JobScheduler stage groups (workers 1/1) and
 * wiring RuleRecordCommitter must preserve sequential logs/diagnostics/
 * metrics/records/summary/progress and every safety/data invariant.
 */
class Arch03B2EquivalenceTest {

    private val day = 24L * 60 * 60 * 1000L

    private fun sync(f: EngineFixture) = runBlocking { f.engine.runAll() }

    private data class Capture(
        val summary: com.webdavsync.sync.RunSummary,
        val logs: List<SyncLogEntry>,
        val diagnostics: List<TransferDiagnosticEntry>,
        val metrics: List<SyncRunMetric>,
        val records: List<SyncedFileRecord>,
        val snapshots: List<SyncProgressSnapshot>,
    )

    private fun captureRun(f: EngineFixture): Capture {
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking {
            com.webdavsync.sync.SyncEngine(f.deps, tracker, TransferControl()).runAll()
        }
        return Capture(
            summary = summary,
            logs = f.store.state.logs.map { it.copy(id = "fixed-log-id") },
            diagnostics = f.store.state.transferDiagnostics.toList(),
            metrics = f.store.state.runMetrics.toList(),
            records = f.store.state.syncedFiles.sortedBy { it.relativePath }
                .map { it.copy(localUri = "uri") },
            snapshots = snapshots.toList(),
        )
    }

    private fun assertStableGolden(build: () -> Capture) {
        val first = build()
        val second = build()
        assertEquals("staged sequential run must be deterministic", first, second)
        assertFalse(first.summary.paused)
        assertFalse(first.summary.cancelled)
    }

    // ---- golden sequential scenarios ----------------------------------------

    @Test
    fun replaceUploadAndReplaceDownloadGoldenSummaryLogsDiagnosticsMetricsRecordsProgress() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val upNode = f.fs.addFile(root, "rep-up.txt", "NEW".toByteArray(), modified = 900L)
        val downNode = f.fs.addFile(root, "rep-down.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.addFile("sync/rep-up.txt", "OLD".toByteArray(), modified = 500L)
        f.remote.addFile("sync/rep-down.txt", "NEWER".toByteArray(), modified = 900L)
        val recUp = f.record(
            rule, upNode, relativePath = "rep-up.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
        )
        val recDown = f.record(
            rule, downNode, relativePath = "rep-down.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
        )
        f.setState(listOf(rule), listOf(recUp, recDown))
        val progress = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now }, minUpdateIntervalMs = 0L, listener = { progress += it },
        )
        val summary = runBlocking {
            com.webdavsync.sync.SyncEngine(f.deps, tracker, TransferControl()).runAll()
        }
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.conflicts)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.deletedExpired)
        assertFalse(summary.paused || summary.cancelled)

        // Replace upload without a strong ETag uses safe trash-then-PUT fallback.
        val remoteTrash = f.remote.files.keys.single {
            it.startsWith("sync/.wds-trash/") && it.endsWith("-rep-up.txt")
        }
        assertArrayEquals("OLD".toByteArray(), f.remote.files[remoteTrash])
        assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/rep-up.txt"])
        // Replace download backs up the old local file into local trash first.
        val localTrash = f.fs.children(root).single {
            (it.name ?: "").startsWith(".wds-trash-") && it.name!!.endsWith("-rep-down.txt")
        }
        assertArrayEquals("OLD".toByteArray(), (localTrash as FakeLocalFs.Node).content)
        val freshDown = f.fs.children(root).single { it.isFile && it.name == "rep-down.txt" }
        assertArrayEquals("NEWER".toByteArray(), (freshDown as FakeLocalFs.Node).content)

        val log = f.store.state.logs.single()
        assertEquals("Sync: Rule", log.title)
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertEquals(
            "Uploaded 1, downloaded 1, conflicts 0, expired-deleted 0, errors 0" +
                "\n• Rule: edit propagated to server rep-up.txt" +
                "\n• Rule: weak-server compatibility used for replace download on rep-down.txt" +
                "\n• Rule: remote edit propagated to phone rep-down.txt",
            log.message,
        )
        assertEquals(
            listOf(
                TransferDirection.UPLOAD to "rep-up.txt",
                TransferDirection.DOWNLOAD to "rep-down.txt",
            ),
            f.store.state.transferDiagnostics.map { it.direction to it.relativePath },
        )
        assertTrue(f.store.state.transferDiagnostics.all { it.outcome == TransferOutcome.SUCCESS })
        val metric = f.store.state.runMetrics.single()
        assertEquals("SUCCESS", metric.outcome)
        assertEquals(1, metric.uploaded)
        assertEquals(1, metric.downloaded)
        assertEquals(0, metric.errors)
        assertEquals(3L, metric.bytesUploaded)
        assertEquals(5L, metric.bytesDownloaded)
        assertEquals(setOf("rep-up.txt", "rep-down.txt"), f.store.state.syncedFiles.map { it.relativePath }.toSet())
        assertTrue(progress.any { it.filesTotal == 2 })
        assertEquals(SyncPhase.DONE, progress.last().phase)
    }

    @Test
    fun deletePropagationAndExpiryGoldenProgressAndTrash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
            deleteAfterDays = 7,
        )
        val goneLocal = f.fs.addFile(root, "gone-local.txt", "old".toByteArray(), modified = 500L)
        val goneRemote = f.fs.addFile(root, "gone-remote.txt", "old".toByteArray(), modified = 500L)
        val expired = f.fs.addFile(root, "expired.txt", "exp".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone-local.txt", "old".toByteArray())
        f.remote.addFile("sync/gone-remote.txt", "old".toByteArray())
        f.remote.addFile("sync/expired.txt", "exp".toByteArray())
        val rec1 = f.record(
            rule, goneLocal, relativePath = "gone-local.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        val rec2 = f.record(
            rule, goneRemote, relativePath = "gone-remote.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        val rec3 = f.record(
            rule, expired, relativePath = "expired.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec1, rec2, rec3))
        assertTrue(f.fs.delete(goneLocal))
        f.remote.files.remove("sync/gone-remote.txt")
        val progress = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now }, minUpdateIntervalMs = 0L, listener = { progress += it },
        )
        val summary = runBlocking {
            com.webdavsync.sync.SyncEngine(f.deps, tracker, TransferControl()).runAll()
        }
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(1, summary.deletedExpired)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.keys.none { it == "sync/gone-local.txt" })
        val remoteTrash = f.remote.files.keys.single {
            it.startsWith("sync/.wds-trash/") && it.endsWith("-gone-local.txt")
        }
        assertArrayEquals("old".toByteArray(), f.remote.files[remoteTrash])
        val localTrash = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (localTrash as FakeLocalFs.Node).content)
        assertFalse(expired.exists())
        val tombstone = f.store.state.syncedFiles.single { it.relativePath == "expired.txt" }
        assertTrue(tombstone.tombstone)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertEquals(
            "Uploaded 0, downloaded 0, conflicts 0, expired-deleted 1, errors 0" +
                "\n• Rule: server returns weak/missing/unusable ETags; replace/delete propagation on this server may stop safely until 'Allow weak/missing ETag servers' is enabled" +
                "\n• Rule: local deletion propagated to server gone-local.txt" +
                "\n• Rule: remote deletion propagated to phone gone-remote.txt",
            log.message,
        )
        assertEquals(
            listOf(TransferDirection.DELETE, TransferDirection.DELETE),
            f.store.state.transferDiagnostics.map { it.direction },
        )
        assertEquals(1, f.store.state.runMetrics.single().deletedExpired)
        assertEquals(SyncPhase.DONE, progress.last().phase)
        assertTrue(progress.any { it.currentRelativePath == "gone-local.txt" })
    }

    @Test
    fun encryptedAndRemoteVerifiedScenarioMatchesDeterministicGoldenCapture() {
        val passphrase = "enc-pass"
        assertStableGolden {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY,
                remotePath = "vault",
                encryption = true,
                encryptFilenames = true,
                encryptFolderNames = true,
                padEncryptedSizes = true,
                passphrase = passphrase,
                propagateEdits = true,
                allowWeakServerEtags = true,
            )
            f.setState(listOf(rule), settings = AppSettings(verifyRemoteContent = true))
            val dir = f.fs.addDir(root, "docs")
            f.fs.addFile(dir, "secret.txt", "plain secret".toByteArray(), modified = 500L)
            captureRun(f)
        }
    }

    @Test
    fun safetyBlockedScenarioGoldenLeavesEverythingUntouched() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        val records = mutableListOf<SyncedFileRecord>()
        for (i in 1..10) {
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, "f$i.txt", bytes, modified = 500L + i)
            f.remote.addFile("sync/f$i.txt", bytes)
            records += f.record(
                rule, local, relativePath = "f$i.txt", syncedAt = f.now - day,
                remoteSize = bytes.size.toLong(), localSize = bytes.size.toLong(),
                localModified = 500L + i,
            )
            if (i <= 6) f.fs.delete(local)
        }
        f.setState(listOf(rule), records)
        val recordsBefore = f.store.state.syncedFiles.toList()
        val summary = sync(f)
        assertTrue(summary.safetyBlocked)
        assertEquals(6, summary.safetyDeleteCount)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertEquals(recordsBefore, f.store.state.syncedFiles)
        val log = f.store.state.logs.single()
        assertEquals("Sync blocked by safety brake: Rule", log.title)
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(f.store.state.runMetrics.single().safetyBlocked)
        assertTrue(f.store.state.transferDiagnostics.isEmpty())
    }

    @Test
    fun pauseAtSafeBoundarySavesCompletedUploadsAndSkipsDestructiveExpiry() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            deleteAfterDays = 7,
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val oldLocal = f.fs.addFile(root, "old.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/old.txt", "old".toByteArray())
        val rec = f.record(
            rule, oldLocal, relativePath = "old.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.fs.addFile(root, "a.txt", "aa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bb".toByteArray(), modified = 500L)
        f.setState(listOf(rule), listOf(rec))
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now })
        f.remote.beforePut = { path ->
            if (path == "sync/a.txt") control.requestPause()
        }
        val summary = runBlocking {
            com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
        }
        assertTrue(summary.paused)
        assertFalse(summary.cancelled)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertNotNull(f.remote.files["sync/a.txt"])
        assertNull(f.remote.files["sync/b.txt"])
        assertTrue("expiry must wait for a later complete run", oldLocal.exists())
        assertEquals(
            "a.txt",
            f.store.state.syncedFiles.single { it.relativePath == "a.txt" && !it.tombstone }.relativePath,
        )
        assertEquals(SyncPhase.PAUSED, tracker.latest().phase)
        val log = f.store.state.logs.single()
        assertEquals("Sync paused: Rule", log.title)
        assertTrue(log.message.contains("Paused at a safe file boundary"))
    }

    // ---- sync-collection incremental/fallback/removal through committer --

    private val token1 = "https://sync.example/token/1"
    private val token2 = "https://sync.example/token/2"
    private val token3 = "https://sync.example/token/3"

    private fun capsProfile(f: EngineFixture, supported: Boolean? = true): ServerProfile {
        val caps = supported?.let { ServerCapabilities(syncCollectionSupported = it) }
        return f.profile.copy(lastCapabilities = caps)
    }

    private fun fileEntry(
        path: String,
        size: Long = 5L,
        etag: String? = "\"e-$path\"",
        modified: Long? = 1_000L,
    ) = SyncListingEntry(
        relativePath = path, isCollection = false, size = size, etag = etag,
        lastModifiedEpochMs = modified,
    )

    private fun dirEntry(path: String) = SyncListingEntry(
        relativePath = path, isCollection = true, size = -1L,
    )

    private fun withParentCollections(entries: List<SyncListingEntry>): List<SyncListingEntry> {
        val byPath = LinkedHashMap<String, SyncListingEntry>()
        for (entry in entries) {
            val parts = entry.relativePath.split('/')
            for (i in 1 until parts.size) {
                val dir = parts.take(i).joinToString("/")
                byPath.putIfAbsent(dir, dirEntry(dir))
            }
            byPath[entry.relativePath] = entry
        }
        return byPath.values.sortedBy { it.relativePath }
    }

    private fun seedListingState(
        f: EngineFixture,
        rule: FolderRule,
        profile: ServerProfile,
        entries: List<SyncListingEntry>,
        token: String = token1,
        nowMs: Long = f.now,
    ): SyncListingState {
        val identity = requireNotNull(SyncListingBinding.identityFor(rule, profile))
        val baseline = baselineFromFullListing(
            identity = identity,
            fullListing = withParentCollections(entries),
            syncToken = token,
            nowMs = nowMs,
            syncLevel = SyncLevel.forRecursive(rule.recursive),
        )
        require(baseline.commitAllowed) { "baseline failed: ${baseline.error}" }
        val state = requireNotNull(baseline.state)
        val encoded = requireNotNull(SyncListingCodec.encode(state))
        f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to encoded))
        return state
    }

    private fun storedListingState(f: EngineFixture, ruleId: String = "r1"): SyncListingState? =
        runBlocking { f.store.loadSyncListingState(ruleId) }

    private fun rootPath(rule: FolderRule): String =
        "/" + WebDavPaths.normalizeRemotePath(rule.remotePath)

    private fun reportHref(rule: FolderRule, relativePath: String): String {
        val root = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val encodedRel = relativePath.split('/').joinToString("/") { pctEncode(it) }
        return if (root.isEmpty()) "/$encodedRel" else "/$root/$encodedRel"
    }

    private fun removedXml(rule: FolderRule, path: String): String =
        "<D:response><D:href>${reportHref(rule, path)}</D:href>" +
            "<D:status>HTTP/1.1 404 Not Found</D:status></D:response>"

    private fun reportResult(
        rule: FolderRule,
        responses: List<String>,
        token: String,
    ): SyncCollectionReportResult.Multistatus {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
            responses.forEach { append(it) }
            append("<D:sync-token>").append(token).append("</D:sync-token></D:multistatus>")
        }
        val parsed = com.webdavsync.sync.SyncCollection.parse(
            xml = body,
            requestPath = rootPath(rule),
            expectedOrigin = "https://dav.example.com",
            initialSync = false,
        )
        assertTrue("test XML should parse: ${parsed.error}", parsed.error == null)
        return SyncCollectionReportResult.Multistatus(parsed)
    }

    @Test
    fun syncCollectionIncrementalFallbackAndRemovalCommitAtomicallyThroughCommitter() {
        // Incremental no-op run commits new listing token atomically (empty record batch).
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedListingState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.now += 1_000L
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            val summary = sync(f)
            assertEquals(0, summary.errors)
            assertTrue(f.remote.reportCalls.isNotEmpty())
            assertTrue(f.remote.listCalls.none { it == "sync" })
            assertEquals(token2, storedListingState(f)!!.syncToken)
            assertTrue(f.store.state.syncedFiles.isEmpty())
        }
        // REPORT fallback after a new remote file uses authoritative full listing
        // and atomically commits listing state + downloaded record.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedListingState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.now += 1_000L
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.onReportSyncCollection = {
                SyncCollectionReportResult.Fallback(
                    reason = SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
                    httpStatus = 405,
                )
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
            val summary = sync(f)
            assertEquals(0, summary.errors)
            assertEquals(1, summary.downloaded)
            assertTrue(f.remote.listCalls.contains("sync"))
            assertEquals(token3, storedListingState(f)!!.syncToken)
            val record = f.store.state.syncedFiles.single()
            assertEquals("a.txt", record.relativePath)
            assertArrayEquals("hello".toByteArray(), (f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node).content)
            assertTrue(f.store.state.logs.single().message.contains("sync-collection"))
        }
        // Removed member confirmation: full listing confirms absence, advances
        // token atomically, and never synthesizes a remote delete.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedListingState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)),
                token = token1, nowMs = f.now - 1_000L,
            )
            f.now += 1_000L
            var remoteDeletes = 0
            f.remote.beforeDeleteRemote = { remoteDeletes++ }
            f.remote.onReportSyncCollection = {
                reportResult(rule, listOf(removedXml(rule, "a.txt")), token2)
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            val summary = sync(f)
            assertEquals(0, summary.errors)
            assertEquals(0, remoteDeletes)
            val state = storedListingState(f)!!
            assertEquals(token2, state.syncToken)
            assertTrue(state.entries.isEmpty())
            assertTrue(f.store.state.logs.single().message.contains("removed members"))
        }
    }

    @Test
    fun syncCollectionAtomicCommitRejectedWhenRuleChangesMidRunKeepsOldStateAndRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedListingState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
        f.now += 1_000L
        val oldRaw = f.store.state.syncListingStates[rule.id]
        f.fs.addFile(root, "a.txt", "aa".toByteArray(), modified = 500L)
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
        f.remote.beforePut = { _ ->
            // Disable the rule mid-run; the committer's Store callback must
            // reject both records and listing state atomically.
            f.store.state = f.store.state.copy(rules = listOf(rule.copy(enabled = false)))
        }
        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertEquals(oldRaw, f.store.state.syncListingStates[rule.id])
    }

    // ---- stage-boundary injection safety ------------------------------------

    @Test
    fun uploadStageBoundaryInjectionLeavesNoRecordAndNextRunConverges() {
        for (injectStage in listOf(StageKind.UPLOAD, StageKind.COMMIT)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            val local = f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
            f.setState(listOf(rule))
            var injected = false
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (!injected && ctx.stage.kind == injectStage) {
                        injected = true
                        throw IOException("injected at $injectStage")
                    }
                },
            )
            val failed = sync(f)
            assertEquals("$injectStage injection must fail the run", 1, failed.errors)
            assertFalse(f.remote.files.containsKey("sync/a.txt") && injectStage == StageKind.UPLOAD)
            // No record for the uncommitted transfer.
            assertTrue(f.store.state.syncedFiles.isEmpty())
            assertEquals("aaa", String(local.content))
            if (injectStage == StageKind.COMMIT) {
                assertArrayEquals("aaa".toByteArray(), f.remote.files["sync/a.txt"])
            }
            // Next run without injection converges and commits exactly one record.
            f.engine.testSchedulerHooks = null
            val recovered = sync(f)
            assertEquals(0, recovered.errors)
            assertArrayEquals("aaa".toByteArray(), f.remote.files["sync/a.txt"])
            val record = f.store.state.syncedFiles.single()
            assertEquals("a.txt", record.relativePath)
            assertFalse(record.integrityMismatch)
        }
    }

    @Test
    fun replaceUploadTrashAndCommitBoundaryInjectionPreservesBackupAndConverges() {
        for (injectStage in listOf(StageKind.TRASH_REMOTE, StageKind.UPLOAD)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateEdits = true, allowWeakServerEtags = true,
            )
            val local = f.fs.addFile(root, "rep.txt", "NEW".toByteArray(), modified = 900L)
            f.remote.addFile("sync/rep.txt", "OLD".toByteArray(), modified = 500L)
            val rec = f.record(
                rule, local, relativePath = "rep.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec))
            var injected = false
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (!injected && ctx.stage.kind == injectStage) {
                        injected = true
                        throw IOException("injected at $injectStage")
                    }
                },
            )
            val failed = sync(f)
            assertEquals(1, failed.errors)
            assertTrue("old remote must never be lost", f.remote.files.keys.any { it.contains("rep.txt") })
            if (injectStage == StageKind.TRASH_REMOTE) {
                assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/rep.txt"])
                assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
            } else {
                val backup = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
                assertArrayEquals("OLD".toByteArray(), f.remote.files[backup])
                assertFalse(f.remote.files.containsKey("sync/rep.txt"))
            }
            assertEquals(listOf("rep.txt"), f.store.state.syncedFiles.map { it.relativePath })
            assertEquals("NEW", String(local.content))
            f.engine.testSchedulerHooks = null
            val recovered = sync(f)
            assertEquals(0, recovered.errors)
            assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/rep.txt"])
            assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
            assertEquals("NEW", String((f.fs.children(root).single { it.name == "rep.txt" } as FakeLocalFs.Node).content))
        }
    }

    @Test
    fun replaceDownloadPromoteAndCommitBoundaryInjectionPreservesOldLocalAndBackup() {
        for (injectStage in listOf(StageKind.PROMOTE_LOCAL, StageKind.COMMIT)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateEdits = true, keepBothConflictCopies = true,
            )
            val node = f.fs.addFile(root, "a.txt", "OLD".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "NEWER".toByteArray())
            f.remote.etags["sync/a.txt"] = "\"e2\""
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec))
            var injected = false
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (!injected && ctx.stage.kind == injectStage) {
                        injected = true
                        throw IOException("injected at $injectStage")
                    }
                },
            )
            val failed = sync(f)
            assertEquals(1, failed.errors)
            if (injectStage == StageKind.PROMOTE_LOCAL) {
                assertArrayEquals("OLD".toByteArray(), node.content)
                assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
            } else {
                val backup = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") }
                assertArrayEquals("OLD".toByteArray(), (backup as FakeLocalFs.Node).content)
                val current = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
                assertArrayEquals("NEWER".toByteArray(), (current as FakeLocalFs.Node).content)
            }
            assertArrayEquals("NEWER".toByteArray(), f.remote.files["sync/a.txt"])
            // Previous baseline record remains until the commit boundary is reached.
            assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
            f.engine.testSchedulerHooks = null
            val recovered = sync(f)
            assertEquals(0, recovered.errors)
            val current = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
            assertArrayEquals("NEWER".toByteArray(), (current as FakeLocalFs.Node).content)
            val trash = f.fs.children(root).filter { (it.name ?: "").startsWith(".wds-trash-") }
            assertTrue(trash.any { String((it as FakeLocalFs.Node).content) == "OLD" })
            assertEquals(
                "NEWER".length.toLong(),
                f.store.state.syncedFiles.single { it.relativePath == "a.txt" }.remoteSize,
            )
        }
    }

    @Test
    fun deleteRemoteCommitBoundaryInjectionPreservesTrashBackupAndConverges() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        assertTrue(f.fs.delete(local))
        var injected = false
        f.engine.testSchedulerHooks = SchedulerHooks(
            beforeStage = { ctx ->
                if (!injected && ctx.stage.kind == StageKind.COMMIT &&
                    ctx.group.kind == JobKind.DELETE_REMOTE
                ) {
                    injected = true
                    throw IOException("injected before delete commit")
                }
            },
        )
        val failed = sync(f)
        assertEquals(1, failed.errors)
        val backupKey = f.remote.files.keys.single { it.startsWith("sync/.wds-trash/") }
        assertArrayEquals("old".toByteArray(), f.remote.files[backupKey])
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        f.engine.testSchedulerHooks = null
        val recovered = sync(f)
        assertEquals(0, recovered.errors)
        assertFalse(f.remote.files.containsKey("sync/gone.txt"))
        assertTrue(f.remote.files.containsKey(backupKey))
    }

    @Test
    fun conflictRestoreBoundaryCancelCommitsCopyRecordDefersRestoreAndConverges() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            keepBothConflictCopies = true,
            propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val local = f.fs.addFile(root, "a.txt", "PHONE".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "SERVER".toByteArray(), modified = 700L)
        val rec = f.record(
            rule, local, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 7, localSize = 5, localModified = 500L, remoteModified = 500L,
            localHash = com.webdavsync.sync.LocalHashCache.sha256Hex("h:AAAAA"),
        )
        f.setState(listOf(rule), listOf(rec))
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now })
        val engine = com.webdavsync.sync.SyncEngine(f.deps, tracker, control)
        engine.testSchedulerHooks = SchedulerHooks(
            beforeStage = { ctx ->
                if (ctx.group.kind == JobKind.CONFLICT_COPY && ctx.stage.kind == StageKind.DOWNLOAD) {
                    control.requestCancel()
                }
            },
        )
        val first = runBlocking { engine.runAll() }
        assertTrue(first.cancelled)
        assertEquals(1, first.conflicts)
        assertEquals(1, first.uploaded)
        assertEquals(0, first.downloaded)
        assertArrayEquals("PHONE".toByteArray(), local.content)
        assertArrayEquals("SERVER".toByteArray(), f.remote.files["sync/a.txt"])
        val copyRemote = f.remote.files.keys.single { it.contains("a.conflict-phone-") }
        assertArrayEquals("PHONE".toByteArray(), f.remote.files[copyRemote])
        assertTrue(f.store.state.syncedFiles.any { it.relativePath.contains("a.conflict-phone-") })
        val log = f.store.state.logs.single()
        assertEquals("Sync cancelled: Rule", log.title)
        assertTrue(log.message.contains("conflict copy saved; restoring server version deferred"))

        // Next run without control/hook restores the canonical server copy and keeps phone edit.
        engine.testSchedulerHooks = null
        control.reset()
        val second = runBlocking { engine.runAll() }
        assertEquals(0, second.errors)
        assertEquals(0, second.conflicts)
        val restored = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals("SERVER".toByteArray(), (restored as FakeLocalFs.Node).content)
        val copies = f.fs.children(root).filter {
            (it.name ?: "").contains("a.conflict-phone-") && it.isFile
        }
        assertTrue(copies.isNotEmpty())
        assertTrue(copies.any { String((it as FakeLocalFs.Node).content) == "PHONE" })
    }

    // ---- committer API wiring behavior -------------------------------------

    @Test
    fun committerCommitBatchRecordsOnlyAndHashOnlyQueuesStayIndependent() = runBlocking {
        val scope = com.webdavsync.sync.LocalHashCache.testScope("b2")
        val records = mutableListOf<List<String>>()
        val hashes = mutableListOf<Pair<List<String>, Set<String>>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = Int.MAX_VALUE,
            maxPendingHashEntries = Int.MAX_VALUE,
            flushIntervalMs = 0L,
            commitRecords = { throw IllegalStateException("override expected") },
            commitHashCache = { upserts, removals ->
                hashes += upserts.map { it.relativePath } to removals
                true
            },
        )
        fun rec(path: String) = SyncedFileRecord(
            localUri = "content://doc/$path", ruleId = "r1", relativePath = path,
            syncedAtEpochMs = 100L, direction = "UPLOAD", localSize = 5L,
            localModified = 500L, remoteSize = 5L, remoteModified = 600L,
            remoteEtag = "\"e\"", localHash = com.webdavsync.sync.LocalHashCache.sha256Hex("h"),
        )
        fun hash(path: String) = LocalHashCacheEntry(
            ruleId = "r1", relativePath = path, scope = scope,
            fileSize = 5L, lastModifiedMs = 500L,
            hash = com.webdavsync.sync.LocalHashCache.sha256Hex("h:$path"),
            algorithm = com.webdavsync.sync.LocalHashCache.ALGORITHM,
            updatedAtEpochMs = 100L,
        )
        // Hash-only flush does not run pending records.
        assertTrue(committer.recordHashUpsert(hash("a.txt")))
        assertTrue(committer.flushHashOnly())
        assertEquals(listOf(listOf("a.txt") to emptySet<String>()), hashes)
        // Empty commitBatch still invokes the records merge transform (rule-level prune/refresh).
        assertTrue(committer.commitBatch(emptyList()) { batch ->
            records += batch.map { it.relativePath }
            true
        })
        assertEquals(listOf(emptyList<String>()), records)
        // Records-only commitBatch does not flush pending hash state.
        assertTrue(committer.recordHashUpsert(hash("b.txt")))
        assertTrue(committer.commitBatch(listOf(rec("r.txt"))) { batch ->
            records += batch.map { it.relativePath }
            true
        })
        assertEquals(listOf(emptyList(), listOf("r.txt")), records)
        assertEquals(1, hashes.size)
        assertTrue(committer.flushHashOnly())
        assertEquals(listOf("b.txt"), hashes.last().first)
    }

    @Test
    fun sequentialJobExecutorRunsCanonicalStagesInPlannerOrderAtWorkersOneOne() = runBlocking {
        val scope = JobScope(
            profileAccount = JobKeys.accountBinding("https://dav.example.com/dav", "me"),
            remoteRoot = "sync",
            localIdentity = "content://tree/primary%3ATest",
        )
        val executor = RuleJobExecutor(scope)
        assertEquals(1, executor.uploadWorkers)
        assertEquals(1, executor.downloadWorkers)
        val seen = mutableListOf<String>()
        val result = executor.runPhase(
            kind = JobKind.CONFLICT_COPY,
            paths = listOf("a.txt"),
            control = SchedulerControl.NONE,
        ) { ctx, path ->
            seen += "${ctx.stage.kind.name}:$path"
        }
        assertEquals(
            JobStages.forKind(JobKind.CONFLICT_COPY).map { "${it.kind.name}:a.txt" },
            seen,
        )
        assertEquals(1, result.succeeded)
        // Planner/engine order and duplicates are preserved by the adapter.
        val dup = mutableListOf<String>()
        executor.runPhase(
            kind = JobKind.UPLOAD,
            paths = listOf("b.txt", "a.txt", "b.txt"),
            control = SchedulerControl.NONE,
        ) { ctx, path ->
            if (ctx.stage.kind == StageKind.UPLOAD) dup += path
        }
        assertEquals(listOf("b.txt", "a.txt", "b.txt"), dup)
        // B2 stays hardcoded sequential; parallel worker configuration is rejected.
        for (workers in listOf(0, 2, 4)) {
            var rejected = false
            try {
                RuleJobExecutor(scope, uploadWorkers = workers)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("uploadWorkers=$workers must be rejected in B2", rejected)
        }
    }

    @Test
    fun guardedRuleRunCollectionsAreSafeForConcurrentStageAccess() = runBlocking {
        val list = RuleRunList<Int>()
        val set = RuleRunSet<Int>()
        val map = RuleRunMap<Int, Int>()
        val jobs = (0 until 100).map { i ->
            launch(Dispatchers.Default) {
                list += i
                set += i
                map[i] = i * 2
                // Snapshot iteration must never throw under concurrent mutation.
                list.toList()
                set.toList()
                map.snapshot()
            }
        }
        jobs.forEach { it.join() }
        assertEquals(100, list.size)
        assertEquals((0 until 100).toSet(), list.toSet())
        assertEquals(100, set.size)
        assertEquals((0 until 100).toSet(), set.toSet())
        assertEquals(100, map.size)
        assertEquals(198, map[99])
        // Mutating a snapshot iterator is rejected instead of corrupting state.
        val iterator = list.iterator()
        iterator.next()
        var rejected = false
        try {
            iterator.remove()
        } catch (_: UnsupportedOperationException) {
            rejected = true
        }
        assertTrue(rejected)
    }
}
