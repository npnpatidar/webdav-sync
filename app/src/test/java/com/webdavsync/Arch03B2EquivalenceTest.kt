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
import com.webdavsync.sync.AtomicJobGroup
import com.webdavsync.sync.JobKind
import com.webdavsync.sync.JobKeys
import com.webdavsync.sync.JobScope
import com.webdavsync.sync.JobStages
import com.webdavsync.sync.JobValidationCode
import com.webdavsync.sync.JobValidationException
import com.webdavsync.sync.PathKey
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
import com.webdavsync.sync.TransferJob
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

    private fun assertPausedProgressSnapshots(
        snapshots: List<SyncProgressSnapshot>,
        expectedCompleted: Int? = null,
    ) {
        val firstPaused = snapshots.indexOfFirst { it.phase == SyncPhase.PAUSED }
        assertTrue("expected a PAUSED snapshot", firstPaused >= 0)
        assertTrue(
            "no snapshot after PAUSED may show a different phase",
            snapshots.subList(firstPaused, snapshots.size).all { it.phase == SyncPhase.PAUSED },
        )
        val pausedSnapshot = snapshots.last()
        assertNull(pausedSnapshot.currentRelativePath)
        assertEquals(0L, pausedSnapshot.currentFileBytes)
        if (expectedCompleted != null) assertEquals(expectedCompleted, pausedSnapshot.filesCompleted)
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
    fun encryptedAndRemoteVerifiedScenarioMatchesExplicitGoldenAndIsDeterministic() {
        val passphrase = "enc-pass"
        lateinit var captured: Capture
        lateinit var fixture: EngineFixture
        assertStableGolden {
            val f = EngineFixture()
            fixture = f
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
            captureRun(f).also { captured = it }
        }
        // Explicit golden values (not only run-to-run determinism).
        val summary = captured.summary
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(0, summary.conflicts)
        assertEquals(0, summary.deletedExpired)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.quotaBlockedUploads)
        assertFalse(summary.paused || summary.cancelled || summary.safetyBlocked)
        assertTrue(summary.messages.isEmpty())

        val log = captured.logs.single()
        assertEquals("Sync: Rule", log.title)
        assertEquals(
            "Uploaded 1, downloaded 0, conflicts 0, expired-deleted 0, errors 0",
            log.message,
        )
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)
        assertEquals("r1", log.ruleId)
        assertTrue(log.conflicts.isEmpty())

        val diag = captured.diagnostics.single()
        assertEquals("r1", diag.ruleId)
        assertEquals("docs/secret.txt", diag.relativePath)
        assertEquals(TransferDirection.UPLOAD, diag.direction)
        assertEquals(12L, diag.localBytes)
        assertEquals(4176L, diag.wireBytes)
        assertEquals(0L, diag.durationMs)
        assertEquals(1, diag.attempts)
        assertEquals(0, diag.retries)
        assertEquals(TransferOutcome.SUCCESS, diag.outcome)
        assertNull(diag.errorClass)
        assertTrue(diag.encrypted)
        assertFalse(diag.checksumVerified)
        assertFalse(diag.ambiguousRecovery)

        val metric = captured.metrics.single()
        assertEquals("r1", metric.ruleId)
        assertEquals("SUCCESS", metric.outcome)
        assertEquals(1, metric.uploaded)
        assertEquals(0, metric.downloaded)
        assertEquals(0, metric.deletedExpired)
        assertEquals(0, metric.conflicts)
        assertEquals(0, metric.errors)
        assertEquals(0, metric.retries)
        assertEquals(0, metric.quotaBlocked)
        assertFalse(metric.safetyBlocked || metric.paused || metric.cancelled)
        assertEquals(12L, metric.bytesUploaded)
        assertEquals(4176L, metric.wireBytesUploaded)
        assertEquals(0L, metric.bytesDownloaded)
        assertEquals(0L, metric.wireBytesDownloaded)
        assertEquals(0, metric.diagnosticsOmitted)
        assertEquals(fixture.now, metric.timestampEpochMs)

        val rec = captured.records.single()
        assertEquals("r1", rec.ruleId)
        assertEquals("docs/secret.txt", rec.relativePath)
        assertEquals("UPLOAD", rec.direction)
        assertEquals(12L, rec.localSize)
        assertEquals(500L, rec.localModified)
        assertEquals(4176L, rec.remoteSize)
        assertFalse(rec.tombstone)
        assertEquals(0L, rec.remoteModified)
        assertNull(rec.remoteEtag)
        assertEquals(
            "de4d9cac4c50fa76fc185927d91cc6b111e53bf660064dbac72f214a3719a92d",
            rec.localHash,
        )
        assertFalse(rec.integrityMismatch)

        // Encrypted names/folders and padded wire size on the fake server.
        val remoteKey = fixture.remote.files.keys.single()
        assertTrue(remoteKey.startsWith("vault/"))
        assertFalse(remoteKey.contains("docs"))
        assertFalse(remoteKey.contains("secret"))
        assertEquals(4176, fixture.remote.files.getValue(remoteKey).size)
        assertEquals(SyncPhase.DONE, captured.snapshots.last().phase)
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

    // ---- consolidated review fix regressions --------------------------------

    @Test
    fun pauseBeforeConflictCopyLocalCompletesCopyCommitsRecordAndKeepsConflictUnresolved() {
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
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
        )
        val engine = com.webdavsync.sync.SyncEngine(f.deps, tracker, control)
        var copyLocalHookRan = false
        engine.testSchedulerHooks = SchedulerHooks(
            beforeStage = { ctx ->
                if (ctx.group.kind == JobKind.CONFLICT_COPY &&
                    ctx.stage.kind == StageKind.COPY_LOCAL
                ) {
                    copyLocalHookRan = true
                    control.requestPause()
                }
            },
        )
        val summary = runBlocking { engine.runAll() }
        assertTrue(copyLocalHookRan)
        assertPausedProgressSnapshots(snapshots)
        assertTrue(summary.paused)
        assertFalse(summary.cancelled)
        assertEquals(1, summary.conflicts)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(0, summary.errors)
        val copyRemote = f.remote.files.keys.single { it.contains("a.conflict-phone-") }
        assertArrayEquals("PHONE".toByteArray(), f.remote.files[copyRemote])
        assertArrayEquals("SERVER".toByteArray(), f.remote.files["sync/a.txt"])
        assertArrayEquals("PHONE".toByteArray(), local.content)
        val records = f.store.state.syncedFiles
        assertTrue(records.any { it.relativePath.contains("a.conflict-phone-") })
        assertTrue(records.any { it.relativePath == "a.txt" })
        val log = f.store.state.logs.single()
        assertEquals("Sync paused: Rule", log.title)
        assertTrue(log.message.contains("conflict copy saved; restoring server version deferred"))
        assertTrue(log.message.contains("conflict (kept both sides) a.txt"))
        assertEquals(
            listOf(
                TransferDirection.UPLOAD to copyRemote.removePrefix("sync/"),
                TransferDirection.CONFLICT to "a.txt",
            ),
            f.store.state.transferDiagnostics.map { it.direction to it.relativePath },
        )
    }

    @Test
    fun pauseDuringDownloadAndReplaceActionsCompletesStartedActionOnly() {
        // Planned download: pause during a.txt GET completes a.txt only.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.remote.addFile("sync/a.txt", "aaa".toByteArray())
            f.remote.addFile("sync/b.txt", "bbb".toByteArray())
            f.setState(listOf(rule))
            val control = TransferControl()
            f.remote.beforeGet = { path ->
                if (path == "sync/a.txt") control.requestPause()
            }
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
            }
            assertTrue(summary.paused)
            assertEquals(1, summary.downloaded)
            assertEquals(0, summary.errors)
            assertNotNull(f.fs.children(root).firstOrNull { it.name == "a.txt" })
            assertNull(f.fs.children(root).firstOrNull { it.name == "b.txt" })
            assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })
            // Progress ordering: completion of the in-flight file is published
            // before PAUSED; no paused snapshot carries stale active-file fields.
            assertPausedProgressSnapshots(snapshots, expectedCompleted = 1)
        }
        // Replace upload: pause during first replacement PUT completes it.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateEdits = true, allowWeakServerEtags = true,
            )
            val l1 = f.fs.addFile(root, "r1.txt", "NEW".toByteArray(), modified = 900L)
            val l2 = f.fs.addFile(root, "r2.txt", "NEW".toByteArray(), modified = 900L)
            f.remote.addFile("sync/r1.txt", "OLD".toByteArray(), modified = 500L)
            f.remote.addFile("sync/r2.txt", "OLD".toByteArray(), modified = 500L)
            val rec1 = f.record(
                rule, l1, relativePath = "r1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "r2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            val control = TransferControl()
            f.remote.beforePut = { path ->
                if (path == "sync/r1.txt") control.requestPause()
            }
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
            }
            assertTrue(summary.paused)
            assertPausedProgressSnapshots(snapshots, expectedCompleted = 1)
            assertEquals(1, summary.uploaded)
            assertEquals(0, summary.errors)
            assertArrayEquals("NEW".toByteArray(), f.remote.files["sync/r1.txt"])
            assertArrayEquals("OLD".toByteArray(), f.remote.files["sync/r2.txt"])
            assertEquals("NEW", String(l1.content))
            assertEquals("NEW", String(l2.content))
        }
        // Replace download: pause during first replacement GET completes it.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateEdits = true, allowWeakServerEtags = true,
            )
            val l1 = f.fs.addFile(root, "d1.txt", "OLD".toByteArray(), modified = 500L)
            val l2 = f.fs.addFile(root, "d2.txt", "OLD".toByteArray(), modified = 500L)
            f.remote.addFile("sync/d1.txt", "NEWER".toByteArray(), modified = 900L)
            f.remote.addFile("sync/d2.txt", "NEWER".toByteArray(), modified = 900L)
            val rec1 = f.record(
                rule, l1, relativePath = "d1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "d2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L, remoteModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            val control = TransferControl()
            f.remote.beforeGet = { path ->
                if (path == "sync/d1.txt") control.requestPause()
            }
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
            }
            assertTrue(summary.paused)
            assertPausedProgressSnapshots(snapshots, expectedCompleted = 1)
            assertEquals(1, summary.downloaded)
            assertEquals(0, summary.errors)
            val d1After = f.fs.children(root).single { it.isFile && it.name == "d1.txt" }
            val d2After = f.fs.children(root).single { it.isFile && it.name == "d2.txt" }
            assertArrayEquals("NEWER".toByteArray(), (d1After as FakeLocalFs.Node).content)
            assertArrayEquals("OLD".toByteArray(), (d2After as FakeLocalFs.Node).content)
        }
    }

    @Test
    fun pauseDuringDeletePropagationAndExpiryActionsCompletesOrStopsAtSafeBoundary() {
        // Remote delete: pause during first trash MOVE completes first commit.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val l1 = f.fs.addFile(root, "gone1.txt", "old".toByteArray(), modified = 500L)
            val l2 = f.fs.addFile(root, "gone2.txt", "old".toByteArray(), modified = 500L)
            f.remote.addFile("sync/gone1.txt", "old".toByteArray())
            f.remote.addFile("sync/gone2.txt", "old".toByteArray())
            val rec1 = f.record(
                rule, l1, relativePath = "gone1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "gone2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            assertTrue(f.fs.delete(l1))
            assertTrue(f.fs.delete(l2))
            val control = TransferControl()
            f.remote.onMove = { from, _ ->
                if (from == "sync/gone1.txt") control.requestPause()
            }
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
            }
            assertTrue(summary.paused)
            assertPausedProgressSnapshots(snapshots, expectedCompleted = 1)
            assertEquals(0, summary.errors)
            assertFalse(f.remote.files.containsKey("sync/gone1.txt"))
            assertTrue(f.remote.files.containsKey("sync/gone2.txt"))
            assertTrue(f.remote.files.keys.any { it.endsWith("-gone1.txt") })
            assertEquals(listOf("gone2.txt"), f.store.state.syncedFiles.map { it.relativePath })
            assertEquals(
                listOf(TransferDirection.DELETE to "gone1.txt"),
                f.store.state.transferDiagnostics.map { it.direction to it.relativePath },
            )
        }
        // Local delete: pause during first rename completes first commit.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val l1 = f.fs.addFile(root, "gone1.txt", "old".toByteArray(), modified = 500L)
            val l2 = f.fs.addFile(root, "gone2.txt", "old".toByteArray(), modified = 500L)
            val rec1 = f.record(
                rule, l1, relativePath = "gone1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "gone2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            val control = TransferControl()
            f.fs.renameOverride = { node, _ ->
                if (node.name == "gone1.txt") control.requestPause()
                null
            }
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
            }
            assertTrue(summary.paused)
            assertPausedProgressSnapshots(snapshots, expectedCompleted = 1)
            assertEquals(0, summary.errors)
            assertNull(f.fs.children(root).firstOrNull { it.name == "gone1.txt" })
            assertTrue(l2.exists())
            assertTrue(f.fs.children(root).any {
                (it.name ?: "").startsWith(".wds-trash-") && (it.name ?: "").endsWith("-gone1.txt")
            })
            assertFalse(f.fs.children(root).any {
                (it.name ?: "").startsWith(".wds-trash-") && (it.name ?: "").endsWith("-gone2.txt")
            })
            assertEquals(listOf("gone2.txt"), f.store.state.syncedFiles.map { it.relativePath })
        }
        // Expiry: pause requested after preflight stops at the pre-delete safe
        // boundary without deleting either file.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7,
            )
            val e1 = f.fs.addFile(root, "exp1.txt", "exp".toByteArray(), modified = 500L)
            val e2 = f.fs.addFile(root, "exp2.txt", "exp".toByteArray(), modified = 500L)
            f.remote.addFile("sync/exp1.txt", "exp".toByteArray())
            f.remote.addFile("sync/exp2.txt", "exp".toByteArray())
            val rec1 = f.record(
                rule, e1, relativePath = "exp1.txt", syncedAt = f.now - 10 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            val rec2 = f.record(
                rule, e2, relativePath = "exp2.txt", syncedAt = f.now - 10 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            val control = TransferControl()
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val engine = com.webdavsync.sync.SyncEngine(f.deps, tracker, control)
            engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (ctx.group.kind == JobKind.EXPIRE_LOCAL &&
                        ctx.stage.kind == StageKind.VERIFY_BASELINE &&
                        ctx.group.primaryJob.pathKey.relativePath == "exp1.txt"
                    ) {
                        control.requestPause()
                    }
                },
            )
            val summary = runBlocking { engine.runAll() }
            assertTrue(summary.paused)
            assertPausedProgressSnapshots(snapshots)
            assertEquals(0, summary.deletedExpired)
            assertEquals(0, summary.errors)
            assertTrue(e1.exists())
            assertTrue(e2.exists())
            assertEquals(
                listOf("exp1.txt", "exp2.txt"),
                f.store.state.syncedFiles.filter { !it.tombstone }.map { it.relativePath }.sorted(),
            )
            assertEquals("Sync paused: Rule", f.store.state.logs.single().title)
        }
    }

    @Test
    fun expiryStopBoundaryAfterVerifyOrBeforeDeleteDoesNotMutate() {
        for (mode in listOf("afterVerify", "beforeDelete")) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7,
            )
            val local = f.fs.addFile(root, "exp.txt", "exp".toByteArray(), modified = 500L)
            f.remote.addFile("sync/exp.txt", "exp".toByteArray())
            val rec = f.record(
                rule, local, relativePath = "exp.txt", syncedAt = f.now - 10 * day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec))
            val control = TransferControl()
            val snapshots = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
            )
            val engine = com.webdavsync.sync.SyncEngine(f.deps, tracker, control)
            var hookFired = false
            engine.testSchedulerHooks = if (mode == "afterVerify") {
                SchedulerHooks(
                    afterStage = { result ->
                        if (result.succeeded &&
                            result.context.group.kind == JobKind.EXPIRE_LOCAL &&
                            result.context.stage.kind == StageKind.VERIFY_BASELINE &&
                            result.context.groupIndex == 0
                        ) {
                            hookFired = true
                            control.requestPause()
                        }
                    },
                )
            } else {
                SchedulerHooks(
                    beforeStage = { ctx ->
                        if (ctx.group.kind == JobKind.EXPIRE_LOCAL &&
                            ctx.stage.kind == StageKind.DELETE_LOCAL &&
                            ctx.groupIndex == 0
                        ) {
                            hookFired = true
                            control.requestPause()
                        }
                    },
                )
            }
            val summary = runBlocking { engine.runAll() }
            assertTrue("$mode hook must fire", hookFired)
            assertTrue("$mode must pause", summary.paused)
            assertFalse("$mode must not cancel", summary.cancelled)
            assertEquals("$mode must not delete", 0, summary.deletedExpired)
            assertEquals("$mode must record no error", 0, summary.errors)
            assertTrue("$mode must keep the local file", local.exists())
            assertArrayEquals("exp".toByteArray(), local.content)
            val stored = f.store.state.syncedFiles.single()
            assertEquals("exp.txt", stored.relativePath)
            assertFalse("$mode must not tombstone", stored.tombstone)
            assertTrue("$mode must emit no success diagnostic", f.store.state.transferDiagnostics.isEmpty())
            assertPausedProgressSnapshots(snapshots)
            val log = f.store.state.logs.single()
            assertEquals("Sync paused: Rule", log.title)
            assertTrue(log.message.contains("Paused at a safe file boundary"))
        }
    }

    @Test
    fun pausedProgressNeverRegressesToConflictPhaseAfterEarlierPhaseStop() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            keepBothConflictCopies = true,
            propagateEdits = true,
            allowWeakServerEtags = true,
        )
        f.fs.addFile(root, "up.txt", "UP".toByteArray(), modified = 500L)
        val conflictLocal = f.fs.addFile(root, "conf.txt", "PHONE".toByteArray(), modified = 900L)
        f.remote.addFile("sync/conf.txt", "SERVER".toByteArray(), modified = 700L)
        val rec = f.record(
            rule, conflictLocal, relativePath = "conf.txt", syncedAt = f.now - day,
            remoteSize = 7, localSize = 5, localModified = 500L, remoteModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        val control = TransferControl()
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now }, minUpdateIntervalMs = 0L, listener = { snapshots += it },
        )
        f.remote.beforePut = { path ->
            if (path == "sync/up.txt") control.requestPause()
        }
        val summary = runBlocking {
            com.webdavsync.sync.SyncEngine(f.deps, tracker, control).runAll()
        }
        assertTrue(summary.paused)
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.conflicts)
        assertEquals(0, summary.errors)
        // Pause happened during upload; conflictPaths was non-empty but the
        // progress phase must stay PAUSED and never switch to CONFLICT.
        assertPausedProgressSnapshots(snapshots)
        assertTrue(
            "paused run must never expose CONFLICT progress phase",
            snapshots.none { it.phase == SyncPhase.CONFLICT },
        )
        assertArrayEquals("PHONE".toByteArray(), conflictLocal.content)
        assertArrayEquals("SERVER".toByteArray(), f.remote.files["sync/conf.txt"])
        assertTrue(f.remote.files.keys.none { it.contains(".conflict-phone-") })
        val storedConflict = f.store.state.syncedFiles.single { it.relativePath == "conf.txt" }
        assertEquals("protected conflict baseline must not refresh", 500L, storedConflict.remoteModified)
        val log = f.store.state.logs.single()
        assertEquals("Sync paused: Rule", log.title)
        assertTrue(log.message.contains("conflict (kept both sides) conf.txt"))
    }

    @Test
    fun escapingHookFailurePersistsCompletedRemoteLocalDeleteAndExpiryTombstones() {
        // Completed remote delete survives a later escaping stage/hook failure.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val l1 = f.fs.addFile(root, "gone1.txt", "old".toByteArray(), modified = 500L)
            val l2 = f.fs.addFile(root, "gone2.txt", "old".toByteArray(), modified = 500L)
            f.remote.addFile("sync/gone1.txt", "old".toByteArray())
            f.remote.addFile("sync/gone2.txt", "old".toByteArray())
            val rec1 = f.record(
                rule, l1, relativePath = "gone1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "gone2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            assertTrue(f.fs.delete(l1))
            assertTrue(f.fs.delete(l2))
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (ctx.group.kind == JobKind.DELETE_REMOTE &&
                        ctx.stage.kind == StageKind.TRASH_REMOTE &&
                        ctx.group.primaryJob.pathKey.relativePath == "gone2.txt"
                    ) {
                        throw IOException("remote delete hook failure")
                    }
                },
            )
            val summary = sync(f)
            assertEquals(1, summary.errors)
            assertFalse(f.remote.files.containsKey("sync/gone1.txt"))
            assertTrue(f.remote.files.containsKey("sync/gone2.txt"))
            assertTrue(f.remote.files.keys.any { it.endsWith("-gone1.txt") })
            assertEquals(listOf("gone2.txt"), f.store.state.syncedFiles.map { it.relativePath })
            assertEquals(1, f.store.state.transferDiagnostics.size)
            assertEquals("gone1.txt", f.store.state.transferDiagnostics.single().relativePath)
        }
        // Completed local delete survives a later escaping stage/hook failure.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val l1 = f.fs.addFile(root, "gone1.txt", "old".toByteArray(), modified = 500L)
            val l2 = f.fs.addFile(root, "gone2.txt", "old".toByteArray(), modified = 500L)
            val rec1 = f.record(
                rule, l1, relativePath = "gone1.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            val rec2 = f.record(
                rule, l2, relativePath = "gone2.txt", syncedAt = f.now - day,
                remoteSize = 3, localSize = 3, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (ctx.group.kind == JobKind.DELETE_LOCAL &&
                        ctx.stage.kind == StageKind.TRASH_LOCAL &&
                        ctx.group.primaryJob.pathKey.relativePath == "gone2.txt"
                    ) {
                        throw IOException("local delete hook failure")
                    }
                },
            )
            val summary = sync(f)
            assertEquals(1, summary.errors)
            assertNull(f.fs.children(root).firstOrNull { it.name == "gone1.txt" })
            assertTrue(l2.exists())
            assertTrue(f.fs.children(root).any {
                (it.name ?: "").startsWith(".wds-trash-") && (it.name ?: "").endsWith("-gone1.txt")
            })
            assertEquals(listOf("gone2.txt"), f.store.state.syncedFiles.map { it.relativePath })
        }
        // Completed expiry deletion tombstone survives a later hook failure.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7,
            )
            val e1 = f.fs.addFile(root, "exp1.txt", "e1".toByteArray(), modified = 500L)
            val e2 = f.fs.addFile(root, "exp2.txt", "e2".toByteArray(), modified = 500L)
            f.remote.addFile("sync/exp1.txt", "e1".toByteArray())
            f.remote.addFile("sync/exp2.txt", "e2".toByteArray())
            val rec1 = f.record(
                rule, e1, relativePath = "exp1.txt", syncedAt = f.now - 10 * day,
                remoteSize = 2, localSize = 2, localModified = 500L,
            )
            val rec2 = f.record(
                rule, e2, relativePath = "exp2.txt", syncedAt = f.now - 10 * day,
                remoteSize = 2, localSize = 2, localModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec1, rec2))
            f.engine.testSchedulerHooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (ctx.group.kind == JobKind.EXPIRE_LOCAL &&
                        ctx.stage.kind == StageKind.DELETE_LOCAL &&
                        ctx.group.primaryJob.pathKey.relativePath == "exp2.txt"
                    ) {
                        throw IOException("expiry hook failure")
                    }
                },
            )
            val summary = sync(f)
            assertEquals(1, summary.errors)
            assertFalse(e1.exists())
            assertTrue(e2.exists())
            val stored = f.store.state.syncedFiles.associateBy { it.relativePath }
            assertTrue(stored.getValue("exp1.txt").tombstone)
            assertFalse(stored.getValue("exp2.txt").tombstone)
        }
    }

    @Test
    fun escapingHookFailurePersistsCompletedRecordsAndDoesNotAdvanceS5Token() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedListingState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
        f.now += 1_000L
        val oldRaw = f.store.state.syncListingStates[rule.id]
        val a = f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
        f.engine.testSchedulerHooks = SchedulerHooks(
            beforeStage = { ctx ->
                if (ctx.group.kind == JobKind.UPLOAD &&
                    ctx.stage.kind == StageKind.COMMIT &&
                    ctx.group.primaryJob.pathKey.relativePath == "b.txt"
                ) {
                    throw IOException("hook boom after a.txt committed")
                }
            },
        )
        val failed = sync(f)
        assertEquals(1, failed.errors)
        assertEquals(1, failed.uploaded)
        assertArrayEquals("aaa".toByteArray(), f.remote.files["sync/a.txt"])
        assertArrayEquals("bbb".toByteArray(), f.remote.files["sync/b.txt"])
        assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })
        assertEquals(rule.id, f.store.state.syncedFiles.single().ruleId)
        assertEquals(a.uri, f.store.state.syncedFiles.single().localUri)
        assertEquals(oldRaw, f.store.state.syncListingStates[rule.id])
        assertEquals(token1, storedListingState(f)!!.syncToken)
        val log = f.store.state.logs.single()
        assertEquals("Sync failed: Rule", log.title)
        assertEquals(LogOutcome.ERROR, log.outcome)

        f.engine.testSchedulerHooks = null
        f.remote.onReportSyncCollection = {
            SyncCollectionReportResult.Fallback(
                reason = SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
                httpStatus = 405,
            )
        }
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
        val recovered = sync(f)
        assertEquals(0, recovered.errors)
        assertEquals(token2, storedListingState(f)!!.syncToken)
        assertEquals(
            setOf("a.txt", "b.txt"),
            f.store.state.syncedFiles.filter { !it.tombstone }.map { it.relativePath }.toSet(),
        )
    }

    @Test
    fun invalidRuleScopeFailsClosedRecordsErrorAndKeepsS5State() {
        val f = EngineFixture()
        f.tree()
        val valid = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(valid), profile = profile)
        seedListingState(f, valid, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
        val badRule = valid.copy(remotePath = "../escape")
        f.store.state = f.store.state.copy(rules = listOf(badRule))
        val oldState = f.store.state.syncListingStates
        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertTrue(summary.messages.single().contains("Job validation failed"))
        assertEquals(oldState, f.store.state.syncListingStates)
        val log = f.store.state.logs.single()
        assertEquals("Sync failed: Rule", log.title)
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertEquals(1, f.store.state.runMetrics.single().errors)
    }

    @Test
    fun expiryHaltSkipsRemainingGroupsWithoutHooksAndSameFinalState() {
        fun runScenario(withHooks: Boolean): Pair<com.webdavsync.sync.RunSummary, List<String>> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7,
            )
            val e1 = f.fs.addFile(root, "exp1.txt", "e1".toByteArray(), modified = 500L)
            val e2 = f.fs.addFile(root, "exp2.txt", "e2".toByteArray(), modified = 500L)
            val e3 = f.fs.addFile(root, "exp3.txt", "e3".toByteArray(), modified = 500L)
            f.remote.addFile("sync/exp1.txt", "e1".toByteArray())
            f.remote.addFile("sync/exp2.txt", "e2".toByteArray())
            f.remote.addFile("sync/exp3.txt", "e3".toByteArray())
            val records = listOf(e1, e2, e3).mapIndexed { i, node ->
                f.record(
                    rule, node, relativePath = "exp${i + 1}.txt",
                    syncedAt = f.now - 10 * day, remoteSize = 2, localSize = 2,
                    localModified = 500L,
                )
            }
            f.setState(listOf(rule), records)
            val hookEvents = mutableListOf<String>()
            f.fs.beforeDelete = { node ->
                if (node.name == "exp1.txt") {
                    f.store.state = f.store.state.copy(
                        rules = f.store.state.rules.map { it.copy(enabled = false) },
                    )
                }
            }
            if (withHooks) {
                f.engine.testSchedulerHooks = SchedulerHooks(
                    beforeStage = { ctx ->
                        hookEvents += "before:${ctx.groupIndex}:${ctx.stage.kind}"
                    },
                    afterGroup = { res ->
                        hookEvents += "group:${res.groupIndex}"
                    },
                )
            }
            val summary = sync(f)
            val recordStates = f.store.state.syncedFiles
                .sortedBy { it.relativePath }
                .map { "${it.relativePath}:tombstone=${it.tombstone}" }
            if (!withHooks) return summary to recordStates
            assertTrue(hookEvents.isNotEmpty())
            assertTrue(
                "remaining groups must not receive hooks: $hookEvents",
                hookEvents.none { it.contains(":2") || it.contains(":3") },
            )
            assertTrue(
                "halted group remainder must not receive hooks: $hookEvents",
                hookEvents.none {
                    it.startsWith("before:1:VERIFY_BASELINE") ||
                        it.startsWith("before:1:DELETE_LOCAL")
                },
            )
            assertTrue(hookEvents.contains("before:1:PREFLIGHT"))
            return summary to recordStates
        }
        val (summaryWithHooks, statesWithHooks) = runScenario(withHooks = true)
        val (summaryNoHooks, statesNoHooks) = runScenario(withHooks = false)
        assertEquals(summaryNoHooks, summaryWithHooks)
        assertEquals(statesNoHooks, statesWithHooks)
        assertEquals(1, summaryWithHooks.deletedExpired)
        assertEquals(0, summaryWithHooks.errors)
        assertEquals(
            listOf(
                "exp1.txt:tombstone=true",
                "exp2.txt:tombstone=false",
                "exp3.txt:tombstone=false",
            ),
            statesWithHooks,
        )
        assertTrue(summaryWithHooks.messages.any { it.contains("expiry stopped (rule was changed") })
    }

    @Test
    fun deleteLocalFailureInjectionPreservesLocalAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, local, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.renameSupported = false
        f.fs.openInputPredicate = { it.name == "gone.txt" }
        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertTrue(local.exists())
        assertArrayEquals("old".toByteArray(), local.content)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(TransferDirection.DELETE, diag.direction)
        assertEquals(TransferOutcome.FAILURE, diag.outcome)
        assertEquals("gone.txt", diag.relativePath)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("delete local gone.txt failed"))
        assertEquals(1, f.store.state.runMetrics.single().errors)
    }

    @Test
    fun expireLocalFailureInjectionKeepsFileAndRecordUntombstoned() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", deleteAfterDays = 7,
        )
        val local = f.fs.addFile(root, "expired.txt", "exp".toByteArray(), modified = 500L)
        f.remote.addFile("sync/expired.txt", "exp".toByteArray())
        val rec = f.record(
            rule, local, relativePath = "expired.txt", syncedAt = f.now - 10 * day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.deleteFailsForNames += "expired.txt"
        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.deletedExpired)
        assertTrue(local.exists())
        assertArrayEquals("exp".toByteArray(), local.content)
        val stored = f.store.state.syncedFiles.single()
        assertEquals("expired.txt", stored.relativePath)
        assertFalse(stored.tombstone)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("delete expired expired.txt failed"))
        val metric = f.store.state.runMetrics.single()
        assertEquals(1, metric.errors)
        assertEquals(0, metric.deletedExpired)
    }

    @Test
    fun conflictCopyUploadAndRestoreFailureInjectionPreserveBothSides() {
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                keepBothConflictCopies = true, propagateEdits = true,
                allowWeakServerEtags = true,
            )
            val local = f.fs.addFile(root, "a.txt", "PHONE".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "SERVER".toByteArray(), modified = 700L)
            val rec = f.record(
                rule, local, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 7, localSize = 5, localModified = 500L, remoteModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec))
            f.remote.failPut = { path ->
                if (path.contains(".conflict-phone-")) IOException("copy put failed") else null
            }
            val summary = sync(f)
            assertEquals(1, summary.errors)
            assertEquals(1, summary.conflicts)
            assertEquals(0, summary.uploaded)
            assertEquals(0, summary.downloaded)
            assertArrayEquals("PHONE".toByteArray(), local.content)
            assertArrayEquals("SERVER".toByteArray(), f.remote.files["sync/a.txt"])
            assertTrue(f.remote.files.keys.none { it.contains(".conflict-phone-") })
            assertTrue(f.fs.children(root).none { (it.name ?: "").contains(".conflict-phone-") })
            assertEquals(listOf("a.txt"), f.store.state.syncedFiles.map { it.relativePath })
            val preserved = f.store.state.syncedFiles.single { it.relativePath == "a.txt" }
            assertEquals("protected conflict baseline must not refresh", 500L, preserved.remoteModified)
            assertEquals(7L, preserved.remoteSize)
            assertEquals(5L, preserved.localSize)
            val diagnostics = f.store.state.transferDiagnostics
            assertEquals(2, diagnostics.size)
            assertTrue(diagnostics[0].relativePath.contains(".conflict-phone-"))
            assertEquals(TransferOutcome.FAILURE, diagnostics[0].outcome)
            assertEquals(TransferDirection.CONFLICT, diagnostics[1].direction)
            assertEquals("a.txt", diagnostics[1].relativePath)
            assertTrue(f.store.state.logs.single().message.contains("conflict copy a.txt failed: copy put failed"))
        }
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                keepBothConflictCopies = true, propagateEdits = true,
                allowWeakServerEtags = true,
            )
            val local = f.fs.addFile(root, "a.txt", "PHONE".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "SERVER".toByteArray(), modified = 700L)
            val rec = f.record(
                rule, local, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 7, localSize = 5, localModified = 500L, remoteModified = 500L,
            )
            f.setState(listOf(rule), listOf(rec))
            f.remote.getErrors["sync/a.txt"] = IOException("restore get failed")
            val summary = sync(f)
            assertEquals(1, summary.errors)
            assertEquals(1, summary.conflicts)
            assertEquals(1, summary.uploaded)
            assertEquals(0, summary.downloaded)
            assertArrayEquals("PHONE".toByteArray(), local.content)
            assertArrayEquals("SERVER".toByteArray(), f.remote.files["sync/a.txt"])
            val copyRemote = f.remote.files.keys.single { it.contains(".conflict-phone-") }
            assertArrayEquals("PHONE".toByteArray(), f.remote.files[copyRemote])
            val records = f.store.state.syncedFiles
            val preserved = records.single { it.relativePath == "a.txt" }
            assertEquals("protected conflict baseline must not refresh", 500L, preserved.remoteModified)
            assertTrue(records.any { it.relativePath.contains(".conflict-phone-") })
            val diagnostics = f.store.state.transferDiagnostics
            assertEquals(3, diagnostics.size)
            assertEquals(TransferOutcome.SUCCESS, diagnostics[0].outcome)
            assertEquals(TransferOutcome.FAILURE, diagnostics[1].outcome)
            assertEquals(TransferDirection.DOWNLOAD, diagnostics[1].direction)
            assertEquals(TransferDirection.CONFLICT, diagnostics[2].direction)
            val log = f.store.state.logs.single()
            assertEquals(LogOutcome.ERROR, log.outcome)
            assertTrue(log.message.contains("conflict copy a.txt failed: restore get failed"))
            assertTrue(log.message.contains("conflict (kept both sides) a.txt"))
        }
    }

    @Test
    fun executorValidationErrorsRejectFailClosedAndInvalidScopesDoNotCollapse() = runBlocking {
        val scope = JobScope(
            profileAccount = JobKeys.accountBinding("https://dav.example.com/dav", "me"),
            remoteRoot = "sync",
            localIdentity = "content://tree/primary%3ATest",
        )
        val executor = RuleJobExecutor(scope)
        var stageCalls = 0
        var hookCalls = 0
        executor.testGroupBuilder = { kind, path, index, extras ->
            val key = PathKey.create(
                scope.profileAccount, scope.remoteRoot, path, scope.localIdentity,
            ).getOrThrow()
            AtomicJobGroup(
                id = "grp-$kind-$index",
                kind = kind,
                jobs = listOf(TransferJob("job-$kind-$index", kind, key)),
                stages = emptyList(),
                extraPathKeys = extras.map {
                    PathKey.create(
                        scope.profileAccount, scope.remoteRoot, it, scope.localIdentity,
                    ).getOrThrow()
                },
            )
        }
        try {
            executor.runPhase(
                JobKind.UPLOAD,
                listOf("a.txt"),
                SchedulerControl.NONE,
                hooks = SchedulerHooks(
                    beforeStage = { hookCalls++ },
                    afterStage = { hookCalls++ },
                    afterGroup = { hookCalls++ },
                ),
            ) { _, _ ->
                stageCalls++
            }
            org.junit.Assert.fail("expected JobValidationException")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_STAGE_LIST in e.codes)
        } finally {
            executor.testGroupBuilder = null
        }
        assertEquals("invalid group must not execute stages", 0, stageCalls)
        assertEquals("invalid group must not invoke scheduler hooks", 0, hookCalls)

        for (badPath in listOf("", "../escape", "a//b", "a\\b")) {
            try {
                executor.runPhase(JobKind.UPLOAD, listOf(badPath), SchedulerControl.NONE) { _, _ -> }
                org.junit.Assert.fail("expected invalid relative path rejection for '$badPath'")
            } catch (e: JobValidationException) {
                assertTrue(
                    JobValidationCode.INVALID_RELATIVE_PATH in e.codes ||
                        JobValidationCode.ROOT_PATH_NOT_ALLOWED in e.codes,
                )
            }
        }
        val badRootExecutor = RuleJobExecutor(scope.copy(remoteRoot = "../escape"))
        try {
            badRootExecutor.runPhase(JobKind.UPLOAD, listOf("a.txt"), SchedulerControl.NONE) { _, _ -> }
            org.junit.Assert.fail("expected invalid remote root rejection")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_REMOTE_ROOT in e.codes)
        }
        val badLocalExecutor = RuleJobExecutor(scope.copy(localIdentity = "bad\u0001local"))
        try {
            badLocalExecutor.runPhase(JobKind.UPLOAD, listOf("a.txt"), SchedulerControl.NONE) { _, _ -> }
            org.junit.Assert.fail("expected invalid local identity rejection")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_LOCAL_IDENTITY in e.codes)
        }

        val variants = listOf(
            scope,
            scope.copy(profileAccount = JobKeys.accountBinding("https://dav.example.com/dav", "other")),
            scope.copy(remoteRoot = "other-root"),
            scope.copy(localIdentity = "content://tree/primary%3AOther"),
            scope.copy(localIdentity = null),
        )
        val keys = variants.map { variant ->
            var key: PathKey? = null
            RuleJobExecutor(variant).runPhase(
                JobKind.UPLOAD, listOf("a.txt"), SchedulerControl.NONE,
            ) { ctx, _ ->
                key = ctx.primaryJob.pathKey
            }
            requireNotNull(key)
        }
        assertEquals(variants.size, keys.toSet().size)
        assertEquals(scope.profileAccount, keys[0].profileAccount)
        assertEquals("sync", keys[0].remoteRoot)
        assertEquals("a.txt", keys[0].relativePath)
        assertEquals(scope.localIdentity, keys[0].localIdentity)
        assertEquals("other-root", keys[2].remoteRoot)
        assertEquals("content://tree/primary%3AOther", keys[3].localIdentity)

        val f = EngineFixture()
        val rule = f.rule(remotePath = "/sync/", treeId = "primary:Test")
        val bound = RuleJobExecutor.scopeFor(f.profile, rule)
        assertEquals(JobKeys.accountBinding(f.profile.baseUrl, f.profile.username), bound.profileAccount)
        assertEquals("sync", bound.remoteRoot)
        assertEquals(rule.localTreeUri, bound.localIdentity)
        try {
            RuleJobExecutor.scopeFor(f.profile, rule.copy(remotePath = "../bad"))
            org.junit.Assert.fail("expected invalid rule remote root")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_REMOTE_ROOT in e.codes)
        }
        try {
            RuleJobExecutor.scopeFor(f.profile, rule.copy(localTreeUri = "bad\u0001uri"))
            org.junit.Assert.fail("expected invalid rule local identity")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_LOCAL_IDENTITY in e.codes)
        }
        for (blankLocal in listOf("", "   ")) {
            try {
                RuleJobExecutor.scopeFor(f.profile, rule.copy(localTreeUri = blankLocal))
                org.junit.Assert.fail("expected blank rule local identity rejection for '$blankLocal'")
            } catch (e: JobValidationException) {
                assertTrue(JobValidationCode.INVALID_LOCAL_IDENTITY in e.codes)
            }
        }
    }

    @Test
    fun executorExtraPathsScopeBindingWorkersAndLargePlanCost() = runBlocking {
        val scope = JobScope(
            profileAccount = JobKeys.accountBinding("https://dav.example.com/dav", "me"),
            remoteRoot = "sync",
            localIdentity = "content://tree/primary%3ATest",
        )
        val executor = RuleJobExecutor(scope)
        for (workers in listOf(0, 2, 4)) {
            var rejected = false
            try {
                RuleJobExecutor(scope, downloadWorkers = workers)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("downloadWorkers=$workers must be rejected in B2", rejected)
        }

        val seenKeys = mutableMapOf<String, List<PathKey>>()
        executor.runPhase(
            kind = JobKind.CONFLICT_COPY,
            paths = listOf("a.txt", "b.txt"),
            control = SchedulerControl.NONE,
            extraPathsByIndex = mapOf(
                1 to listOf("copy.txt", "b.txt", "copy.txt", "other.txt"),
            ),
        ) { ctx, _ ->
            if (ctx.stage.kind == StageKind.PREFLIGHT) {
                seenKeys[ctx.primaryJob.pathKey.relativePath] = ctx.group.pathKeys
            }
        }
        assertEquals(listOf("a.txt"), seenKeys.getValue("a.txt").map { it.relativePath })
        assertEquals(
            listOf("b.txt", "copy.txt", "other.txt"),
            seenKeys.getValue("b.txt").map { it.relativePath },
        )
        for (key in seenKeys.getValue("b.txt")) {
            assertEquals(scope.profileAccount, key.profileAccount)
            assertEquals("sync", key.remoteRoot)
            assertEquals(scope.localIdentity, key.localIdentity)
        }
        var ran = false
        try {
            executor.runPhase(
                kind = JobKind.UPLOAD,
                paths = listOf("a.txt"),
                control = SchedulerControl.NONE,
                extraPathsByIndex = mapOf(0 to listOf("../escape")),
            ) { _, _ -> ran = true }
            org.junit.Assert.fail("expected invalid extra path rejection")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_RELATIVE_PATH in e.codes)
        }
        assertFalse(ran)
        // Over-limit extra paths fail closed instead of silently truncating.
        var ranOverLimit = false
        try {
            executor.runPhase(
                kind = JobKind.UPLOAD,
                paths = listOf("main.txt"),
                control = SchedulerControl.NONE,
                extraPathsByIndex = mapOf(0 to (0 until 16).map { "extra$it.txt" }),
            ) { _, _ -> ranOverLimit = true }
            org.junit.Assert.fail("expected over-limit extra path rejection")
        } catch (e: JobValidationException) {
            assertTrue(JobValidationCode.INVALID_PATH_GROUP in e.codes)
        }
        assertFalse(ranOverLimit)
        // Exactly the maximum 15 extra paths is accepted.
        var maxExtraGroups = 0
        executor.runPhase(
            kind = JobKind.UPLOAD,
            paths = listOf("main.txt"),
            control = SchedulerControl.NONE,
            extraPathsByIndex = mapOf(0 to (0 until 15).map { "extra$it.txt" }),
        ) { ctx, _ ->
            if (ctx.stage.kind == StageKind.PREFLIGHT) {
                assertEquals(16, ctx.group.pathKeys.size)
                maxExtraGroups++
            }
        }
        assertEquals(1, maxExtraGroups)

        val paths = (0 until 10_000).map { "f$it.txt" }
        var uploadStages = 0
        val started = System.nanoTime()
        val result = executor.runPhase(
            kind = JobKind.UPLOAD,
            paths = paths,
            control = SchedulerControl.NONE,
        ) { ctx, _ ->
            if (ctx.stage.kind == StageKind.UPLOAD) uploadStages++
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(10_000, result.results.size)
        assertTrue(result.allSucceeded)
        assertEquals(10_000, uploadStages)
        assertTrue("10k path plan took ${elapsedMs}ms", elapsedMs < 30_000L)
    }

    @Test
    fun guardedRuleRunCollectionMutationAndViewSemanticsFailClosed() {
        val list = RuleRunList<Int>()
        val set = RuleRunSet<Int>()
        val map = RuleRunMap<Int, Int>()
        list.addAll(listOf(1, 2, 3))
        list.addAll(1, listOf(10, 11))
        assertEquals(listOf(1, 10, 11, 2, 3), list.snapshot())
        // Empty addAll still validates the index like ArrayList.
        assertFalse(list.addAll(0, emptyList()))
        assertFalse(list.addAll(list.size, emptyList()))
        assertEquals(listOf(1, 10, 11, 2, 3), list.snapshot())
        for (badIndex in listOf(-1, list.size + 1)) {
            try {
                list.addAll(badIndex, emptyList())
                org.junit.Assert.fail("empty addAll at $badIndex must validate index")
            } catch (_: IndexOutOfBoundsException) {
                // Expected.
            }
        }
        assertEquals(listOf(1, 10, 11, 2, 3), list.snapshot())
        assertTrue(list.remove(11))
        assertTrue(list.removeAll(listOf(2, 10)))
        assertEquals(listOf(1, 3), list.snapshot())
        list.addAll(listOf(2, 4))
        list.retainAll(listOf(1, 2, 3))
        assertEquals(listOf(1, 3, 2), list.snapshot())
        val listIterator = list.iterator()
        listIterator.next()
        try {
            listIterator.remove()
            org.junit.Assert.fail("snapshot iterator remove must fail closed")
        } catch (_: UnsupportedOperationException) {
            // Expected.
        }
        assertEquals(listOf(1, 3, 2), list.snapshot())

        set.addAll(listOf(1, 2, 3, 4))
        assertTrue(set.removeAll(listOf(2, 4)))
        assertEquals(setOf(1, 3), set.snapshot())
        assertTrue(set.addAll(listOf(2, 5)))
        assertTrue(set.retainAll(listOf(1, 2, 5)))
        assertEquals(setOf(1, 2, 5), set.snapshot())
        val setIterator = set.iterator()
        setIterator.next()
        try {
            setIterator.remove()
            org.junit.Assert.fail("snapshot iterator remove must fail closed")
        } catch (_: UnsupportedOperationException) {
            // Expected.
        }
        assertEquals(setOf(1, 2, 5), set.snapshot())

        map[1] = 10
        map[2] = 20
        assertEquals(setOf(1, 2), map.keys.toSet())
        assertEquals(listOf(10, 20), map.values.toList())
        assertEquals(listOf(1 to 10, 2 to 20), map.entries.map { it.key to it.value })
        for (mutation in listOf<() -> Unit>(
            { map.keys.add(3) },
            { map.keys.remove(1) },
            { map.keys.clear() },
            { map.values.add(30) },
            { map.values.remove(10) },
            { map.values.clear() },
            { map.entries.clear() },
            { map.entries.iterator().next().setValue(99) },
        )) {
            try {
                mutation()
                org.junit.Assert.fail("map view mutation must fail closed")
            } catch (_: UnsupportedOperationException) {
                // Expected.
            }
        }
        val entryIterator = map.entries.iterator()
        try {
            entryIterator.remove()
            org.junit.Assert.fail("map view iterator remove must fail closed")
        } catch (_: UnsupportedOperationException) {
            // Expected.
        }
        assertEquals(mapOf(1 to 10, 2 to 20), map.snapshot())
        val snapshot = map.snapshot()
        map[3] = 30
        assertEquals(mapOf(1 to 10, 2 to 20), snapshot)
        assertEquals(3, map.size)
        assertFalse(map.keys.contains(99))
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
