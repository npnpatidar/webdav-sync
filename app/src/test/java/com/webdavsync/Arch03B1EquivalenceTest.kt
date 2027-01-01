package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.LocalHashCache
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ARCH-03 Slice B1 sequential equivalence/golden and cancellation persistence
 * tests: thread-safe engine primitives/wiring must leave sequential default
 * behavior (logs, diagnostics, metrics, records, progress snapshots) unchanged.
 */
class Arch03B1EquivalenceTest {

    private data class SequentialCapture(
        val summary: com.webdavsync.sync.RunSummary,
        val logs: List<com.webdavsync.data.SyncLogEntry>,
        val diagnostics: List<com.webdavsync.data.TransferDiagnosticEntry>,
        val metrics: List<com.webdavsync.data.SyncRunMetric>,
        val records: List<com.webdavsync.data.SyncedFileRecord>,
        val snapshots: List<SyncProgressSnapshot>,
    )

    private fun runSequentialScenario(): Pair<EngineFixture, SequentialCapture> {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aaaaa".toByteArray(), modified = 500L)
        f.remote.addFile("sync/b.txt", "bbbb".toByteArray(), modified = 600L)
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, TransferControl()).runAll()
        }
        val capture = SequentialCapture(
            summary = summary,
            // Log ids are random UUIDs; all other log fields must be identical.
            logs = f.store.state.logs.map { it.copy(id = "fixed-log-id") },
            diagnostics = f.store.state.transferDiagnostics.toList(),
            metrics = f.store.state.runMetrics.toList(),
            records = f.store.state.syncedFiles
                .sortedBy { it.relativePath }
                .map { it.copy(localUri = "uri") },
            snapshots = snapshots.toList(),
        )
        return f to capture
    }

    @Test
    fun sequentialRunProducesIdenticalLogsDiagnosticsMetricsRecordsAndProgress() {
        val (firstFixture, first) = runSequentialScenario()
        val (_, second) = runSequentialScenario()
        assertEquals(first, second)

        assertEquals(1, first.summary.uploaded)
        assertEquals(1, first.summary.downloaded)
        assertEquals(0, first.summary.errors)
        assertEquals(0, first.summary.conflicts)
        assertFalse(first.summary.paused)
        assertFalse(first.summary.cancelled)

        val log = first.logs.single()
        assertEquals(
            SyncLogEntry(
                id = "fixed-log-id",
                timestampEpochMs = 10_000_000_000L,
                title = "Sync: Rule",
                message = "Uploaded 1, downloaded 1, conflicts 0, expired-deleted 0, errors 0",
                success = true,
                outcome = LogOutcome.SUCCESS,
                ruleId = "r1",
                conflicts = emptyList(),
            ),
            log,
        )

        assertEquals(2, first.diagnostics.size)
        assertEquals(
            listOf(
                TransferDiagnosticEntry(
                    timestampEpochMs = 10_000_000_000L,
                    ruleId = "r1",
                    relativePath = "a.txt",
                    direction = TransferDirection.UPLOAD,
                    localBytes = 5L,
                    wireBytes = 5L,
                    durationMs = 0L,
                    attempts = 1,
                    retries = 0,
                    outcome = TransferOutcome.SUCCESS,
                ),
                TransferDiagnosticEntry(
                    timestampEpochMs = 10_000_000_000L,
                    ruleId = "r1",
                    relativePath = "b.txt",
                    direction = TransferDirection.DOWNLOAD,
                    localBytes = 4L,
                    wireBytes = 4L,
                    durationMs = 0L,
                    attempts = 1,
                    retries = 0,
                    outcome = TransferOutcome.SUCCESS,
                ),
            ),
            first.diagnostics,
        )

        val metric = first.metrics.single()
        assertEquals(
            SyncRunMetric(
                timestampEpochMs = 10_000_000_000L,
                ruleId = "r1",
                outcome = "SUCCESS",
                durationMs = 0L,
                uploaded = 1,
                downloaded = 1,
                deletedExpired = 0,
                conflicts = 0,
                errors = 0,
                retries = 0,
                quotaBlocked = 0,
                safetyBlocked = false,
                paused = false,
                cancelled = false,
                deferredReason = null,
                bytesUploaded = 5L,
                bytesDownloaded = 4L,
                wireBytesUploaded = 5L,
                wireBytesDownloaded = 4L,
                diagnosticsOmitted = 0,
            ),
            metric,
        )

        assertEquals(2, first.records.size)
        val uploadRecord = first.records.first { it.relativePath == "a.txt" }
        assertEquals("UPLOAD", uploadRecord.direction)
        assertEquals(5L, uploadRecord.localSize)
        assertEquals(5L, uploadRecord.remoteSize)
        assertEquals(10_000_000_000L, uploadRecord.syncedAtEpochMs)
        val downloadRecord = first.records.first { it.relativePath == "b.txt" }
        assertEquals("DOWNLOAD", downloadRecord.direction)
        assertEquals(4L, downloadRecord.localSize)
        assertEquals(4L, downloadRecord.remoteSize)
        assertEquals(10_000_000_000L, downloadRecord.syncedAtEpochMs)
        assertEquals(
            listOf("r1", "r1"),
            first.records.map { it.ruleId },
        )
        assertTrue(first.records.none { it.tombstone || it.integrityMismatch })

        val planned = first.snapshots.first { it.filesTotal == 2 }
        assertEquals(9L, planned.bytesTotal)
        val done = first.snapshots.last()
        assertEquals(
            SyncProgressSnapshot(
                phase = SyncPhase.DONE,
                ruleId = "r1",
                ruleName = "Rule",
                currentRelativePath = null,
                currentRuleIndex = 1,
                rulesTotal = 1,
                queuedRules = 0,
                filesCompleted = 2,
                filesTotal = 2,
                bytesTransferred = 9L,
                bytesTotal = 9L,
                currentFileBytes = 0L,
                currentFileTotal = null,
                speedBytesPerSec = 0L,
                etaSeconds = 0L,
                errors = 0,
                uploaded = 1,
                downloaded = 1,
                conflicts = 0,
                deletedExpired = 0,
                hashing = false,
                hashFilesCompleted = null,
                hashFilesTotal = null,
                updatedAtMs = 10_000_000_000L,
            ),
            done,
        )
        assertEquals(setOf("sync/a.txt", "sync/b.txt"), firstFixture.remote.files.keys)
        val root = firstFixture.fs.tree(firstFixture.fs.treeUriFor("primary:Test"))!!
        assertTrue(firstFixture.fs.children(root).any { it.name == "a.txt" })
        assertTrue(firstFixture.fs.children(root).any { it.name == "b.txt" })
    }

    @Test
    fun cancellationPersistsCompletedRecordAndHashCacheWithoutLoss() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule), settings = AppSettings(localHashCacheEnabled = true))
        f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
        val control = TransferControl()
        val tracker = TransferProgressTracker(clock = { f.now })
        f.remote.beforePut = { path ->
            if (path.endsWith("/a.txt")) control.requestCancel()
        }
        val summary = runBlocking {
            SyncEngine(f.deps, tracker, control).runAll()
        }
        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.files.containsKey("sync/a.txt"))
        assertFalse(f.remote.files.containsKey("sync/b.txt"))
        val record = f.store.state.syncedFiles.single()
        assertEquals("a.txt", record.relativePath)
        assertNotNull(record.localHash)
        val cacheEntry = f.store.state.localHashCache.single()
        assertEquals("r1", cacheEntry.ruleId)
        assertEquals("a.txt", cacheEntry.relativePath)
        assertEquals(record.localHash, cacheEntry.hash)
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
        val log = f.store.state.logs.single()
        assertEquals("Sync cancelled: Rule", log.title)
        assertTrue(log.message.contains("Cancelled at a safe file boundary"))
        assertNull(f.store.state.logs.firstOrNull { it.title.contains("failed") })
    }

    @Test
    fun conflictScenarioGoldenKeepsBothAndRecordsExpectedSummaryLogDiagnosticsAndMetric() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateEdits = true,
        )
        val local = f.fs.addFile(root, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        val baseline = f.record(
            rule, local, relativePath = "a.txt", syncedAt = f.now - 1_000L,
            remoteSize = 6, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = null,
            localHash = LocalHashCache.sha256Hex("h:AAAAA"),
        )
        f.setState(listOf(rule), listOf(baseline))
        val summary = runBlocking { SyncEngine(f.deps).runAll() }

        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(1, summary.conflicts)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.deletedExpired)
        assertFalse(summary.paused || summary.cancelled)

        val log = f.store.state.logs.single()
        assertEquals(
            SyncLogEntry(
                id = log.id,
                timestampEpochMs = 10_000_000_000L,
                title = "Needs attention: Rule",
                message = "Uploaded 0, downloaded 0, conflicts 1, expired-deleted 0, errors 0" +
                    "\n• Rule: server returns weak/missing/unusable ETags; replace/delete propagation on this server may stop safely until 'Allow weak/missing ETag servers' is enabled" +
                    "\n• Rule: local file a.txt changed since sync" +
                    "\n• Rule: conflict (kept both sides) a.txt",
                success = false,
                outcome = LogOutcome.CONFLICTS,
                ruleId = "r1",
                conflicts = log.conflicts,
            ),
            log,
        )
        assertEquals(1, log.conflicts.size)
        assertEquals("a.txt", log.conflicts.single().relativePath)
        assertEquals(5L, log.conflicts.single().localSize)
        assertEquals(6L, log.conflicts.single().remoteSize)

        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(
            TransferDiagnosticEntry(
                timestampEpochMs = 10_000_000_000L,
                ruleId = "r1",
                relativePath = "a.txt",
                direction = TransferDirection.CONFLICT,
                localBytes = 5L,
                wireBytes = 6L,
                durationMs = 0L,
                attempts = 1,
                retries = 0,
                outcome = TransferOutcome.CONFLICT,
                errorClass = null,
                statusCode = null,
            ),
            diag,
        )
        val metric = f.store.state.runMetrics.single()
        assertEquals("CONFLICTS", metric.outcome)
        assertEquals(1, metric.conflicts)
        assertEquals(0, metric.uploaded)
        assertEquals(0, metric.downloaded)
        assertEquals(0, metric.errors)
        assertEquals(10_000_000_000L, metric.timestampEpochMs)
        assertEquals("r1", metric.ruleId)
        // Both sides untouched.
        assertEquals("BBBBB", String(local.content))
        assertEquals("RRRRRR", String(f.remote.files["sync/a.txt"]!!))
    }

    @Test
    fun quotaBlockedScenarioGoldenRecordsErrorsLogDiagnosticsAndMetric() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        f.setState(listOf(rule))
        f.fs.addFile(root, "big.bin", "12345".toByteArray(), modified = 500L)
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 2L, usedBytes = 0L)
        val summary = runBlocking { SyncEngine(f.deps).runAll() }

        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertEquals(0, summary.conflicts)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())

        val log = f.store.state.logs.single()
        assertEquals("Sync: Rule", log.title)
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertFalse(log.success)
        assertEquals("r1", log.ruleId)
        assertEquals(10_000_000_000L, log.timestampEpochMs)
        assertTrue(
            log.message.startsWith(
                "Uploaded 0, downloaded 0, conflicts 0, expired-deleted 0, errors 1\n• ",
            ),
        )
        assertTrue(log.message.contains("Upload blocked: server quota remaining 2 bytes < planned 5 bytes"))
        assertEquals(
            listOf("big.bin"),
            f.store.state.transferDiagnostics.map { it.relativePath },
        )
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(TransferDirection.UPLOAD, diag.direction)
        assertEquals(TransferOutcome.FAILURE, diag.outcome)
        assertEquals("QUOTA_BLOCKED", diag.errorClass)
        assertNull(diag.statusCode)
        assertTrue(diag.quotaBlocked)
        assertEquals(5L, diag.localBytes)
        val metric = f.store.state.runMetrics.single()
        assertEquals("ERROR", metric.outcome)
        assertEquals(1, metric.errors)
        assertEquals(1, metric.quotaBlocked)
        assertEquals(0, metric.uploaded)
        assertEquals(0L, metric.bytesUploaded)
    }

    @Test
    fun expiryAndDeletePropagationScenariosGolden() {
        // Expiry: download once, then 8 days later delete locally and tombstone.
        val expiryFixture = EngineFixture()
        val expiryRoot = expiryFixture.tree()
        val expiryRule = expiryFixture.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            deleteAfterDays = 7,
        )
        expiryFixture.setState(listOf(expiryRule))
        expiryFixture.remote.addFile("sync/a.txt", "hello".toByteArray())
        val first = runBlocking { SyncEngine(expiryFixture.deps).runAll() }
        assertEquals(1, first.downloaded)
        val local = expiryFixture.fs.allNodes.single { it.name == "a.txt" }
        assertTrue(local.exists())

        expiryFixture.now += 8L * 24L * 60L * 60L * 1000L
        val second = runBlocking { SyncEngine(expiryFixture.deps).runAll() }
        assertEquals(0, second.uploaded)
        assertEquals(0, second.downloaded)
        assertEquals(1, second.deletedExpired)
        assertEquals(0, second.errors)
        assertFalse(local.exists())
        val tombstone = expiryFixture.store.state.syncedFiles.single()
        assertTrue(tombstone.tombstone)
        assertEquals(5L, tombstone.remoteSize)
        assertEquals("a.txt", tombstone.relativePath)
        val expiryLog = expiryFixture.store.state.logs.last()
        assertEquals(
            "Uploaded 0, downloaded 0, conflicts 0, expired-deleted 1, errors 0",
            expiryLog.message,
        )
        assertEquals(LogOutcome.SUCCESS, expiryLog.outcome)
        val expiryMetric = expiryFixture.store.state.runMetrics.last()
        assertEquals("SUCCESS", expiryMetric.outcome)
        assertEquals(1, expiryMetric.deletedExpired)
        assertEquals(0, expiryMetric.uploaded)
        assertEquals(0, expiryMetric.downloaded)

        // Deletion propagation: local gone moves remote to trash; remote gone
        // moves local copy to local trash.
        val deleteFixture = EngineFixture()
        val deleteRoot = deleteFixture.tree()
        val deleteRule = deleteFixture.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        val goneLocal = deleteFixture.fs.addFile(
            deleteRoot, "gone-local.txt", "old".toByteArray(), modified = 500L,
        )
        deleteFixture.remote.addFile("sync/gone-local.txt", "old".toByteArray())
        deleteFixture.remote.addFile("sync/gone-remote.txt", "old".toByteArray())
        val localOther = deleteFixture.fs.addFile(
            deleteRoot, "gone-remote.txt", "old".toByteArray(), modified = 500L,
        )
        val recLocal = deleteFixture.record(
            deleteRule, goneLocal, relativePath = "gone-local.txt",
            syncedAt = deleteFixture.now - 86_400_000L,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        val recRemote = deleteFixture.record(
            deleteRule, localOther, relativePath = "gone-remote.txt",
            syncedAt = deleteFixture.now - 86_400_000L,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        deleteFixture.setState(listOf(deleteRule), listOf(recLocal, recRemote))
        assertTrue(deleteFixture.fs.delete(goneLocal))
        deleteFixture.remote.files.remove("sync/gone-remote.txt")
        val deleted = runBlocking { SyncEngine(deleteFixture.deps).runAll() }
        assertEquals(0, deleted.uploaded)
        assertEquals(0, deleted.downloaded)
        assertEquals(0, deleted.errors)
        assertEquals(0, deleted.conflicts)
        assertTrue(deleteFixture.remote.files.keys.none { it == "sync/gone-local.txt" })
        val remoteTrash = deleteFixture.remote.files.keys.single {
            it.startsWith("sync/.wds-trash/") && it.endsWith("-gone-local.txt")
        }
        assertEquals("old", String(deleteFixture.remote.files[remoteTrash]!!))
        assertTrue(deleteFixture.fs.children(deleteRoot).none { it.name == "gone-remote.txt" })
        val localTrash = deleteFixture.fs.children(deleteRoot).single {
            (it.name ?: "").startsWith(".wds-trash-")
        }
        assertEquals("old", String((localTrash as FakeLocalFs.Node).content))
        assertTrue(deleteFixture.store.state.syncedFiles.isEmpty())
        val deleteLog = deleteFixture.store.state.logs.single()
        assertEquals(
            "Uploaded 0, downloaded 0, conflicts 0, expired-deleted 0, errors 0" +
                "\n• Rule: server returns weak/missing/unusable ETags; replace/delete propagation on this server may stop safely until 'Allow weak/missing ETag servers' is enabled" +
                "\n• Rule: local deletion propagated to server gone-local.txt" +
                "\n• Rule: remote deletion propagated to phone gone-remote.txt",
            deleteLog.message,
        )
        assertEquals(LogOutcome.SUCCESS, deleteLog.outcome)
    }

    @Test
    fun encryptedUploadScenarioGoldenRecordsWireSizesAndDecrypts() {
        val passphrase = "enc-pass"
        val payload = "plain secret".toByteArray()
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "vault",
            encryption = true,
            padEncryptedSizes = true,
            passphrase = passphrase,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "secret.txt", payload, modified = 500L)
        val summary = runBlocking { SyncEngine(f.deps).runAll() }

        val expectedWire = FileCrypto.encryptedSizePadded(payload.size.toLong())
        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.downloaded)
        val stored = f.remote.files["vault/secret.txt.enc"]!!
        assertEquals(expectedWire, stored.size.toLong())
        val decrypted = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(stored), decrypted, passphrase)
        assertArrayEquals(payload, decrypted.toByteArray())

        val record = f.store.state.syncedFiles.single()
        assertEquals("secret.txt", record.relativePath)
        assertEquals("UPLOAD", record.direction)
        assertEquals(payload.size.toLong(), record.localSize)
        assertEquals(expectedWire, record.remoteSize)
        assertEquals(10_000_000_000L, record.syncedAtEpochMs)
        assertFalse(record.integrityMismatch)

        val log = f.store.state.logs.single()
        assertEquals(
            "Uploaded 1, downloaded 0, conflicts 0, expired-deleted 0, errors 0",
            log.message,
        )
        assertEquals("Sync: Rule", log.title)
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)

        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(
            TransferDiagnosticEntry(
                timestampEpochMs = 10_000_000_000L,
                ruleId = "r1",
                relativePath = "secret.txt",
                direction = TransferDirection.UPLOAD,
                localBytes = payload.size.toLong(),
                wireBytes = expectedWire,
                durationMs = 0L,
                attempts = 1,
                retries = 0,
                outcome = TransferOutcome.SUCCESS,
                encrypted = true,
            ),
            diag,
        )
        val metric = f.store.state.runMetrics.single()
        assertEquals("SUCCESS", metric.outcome)
        assertEquals(1, metric.uploaded)
        assertEquals(0, metric.downloaded)
        assertEquals(payload.size.toLong(), metric.bytesUploaded)
        assertEquals(expectedWire, metric.wireBytesUploaded)
        assertEquals(0L, metric.bytesDownloaded)
        assertEquals(0L, metric.wireBytesDownloaded)
    }
}
