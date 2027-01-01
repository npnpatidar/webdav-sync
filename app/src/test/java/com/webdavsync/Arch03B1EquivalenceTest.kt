package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.sync.TransferProgressTracker
import kotlinx.coroutines.runBlocking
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
        assertEquals("Sync: Rule", log.title)
        assertEquals(LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.success)
        assertTrue(
            log.message.startsWith(
                "Uploaded 1, downloaded 1, conflicts 0, expired-deleted 0, errors 0",
            ),
        )

        assertEquals(2, first.diagnostics.size)
        assertEquals(
            listOf("a.txt" to TransferDirection.UPLOAD, "b.txt" to TransferDirection.DOWNLOAD),
            first.diagnostics.map { it.relativePath to it.direction },
        )
        assertTrue(first.diagnostics.all { it.outcome == TransferOutcome.SUCCESS })
        assertEquals(5L, first.diagnostics[0].localBytes)
        assertEquals(5L, first.diagnostics[0].wireBytes)
        assertEquals(4L, first.diagnostics[1].localBytes)
        assertEquals(4L, first.diagnostics[1].wireBytes)

        val metric = first.metrics.single()
        assertEquals("r1", metric.ruleId)
        assertEquals("SUCCESS", metric.outcome)
        assertEquals(1, metric.uploaded)
        assertEquals(1, metric.downloaded)
        assertEquals(0, metric.errors)
        assertEquals(5L, metric.bytesUploaded)
        assertEquals(4L, metric.bytesDownloaded)

        assertEquals(2, first.records.size)
        val uploadRecord = first.records.first { it.relativePath == "a.txt" }
        assertEquals("UPLOAD", uploadRecord.direction)
        assertEquals(5L, uploadRecord.localSize)
        assertEquals(5L, uploadRecord.remoteSize)
        val downloadRecord = first.records.first { it.relativePath == "b.txt" }
        assertEquals("DOWNLOAD", downloadRecord.direction)
        assertEquals(4L, downloadRecord.localSize)
        assertEquals(4L, downloadRecord.remoteSize)

        val planned = first.snapshots.first { it.filesTotal == 2 }
        assertEquals(9L, planned.bytesTotal)
        val done = first.snapshots.last()
        assertEquals(SyncPhase.DONE, done.phase)
        assertEquals(2, done.filesCompleted)
        assertEquals(2, done.filesTotal)
        assertEquals(9L, done.bytesTransferred)
        assertEquals(9L, done.bytesTotal)
        assertEquals(1, done.uploaded)
        assertEquals(1, done.downloaded)
        assertEquals(0L, done.etaSeconds)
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
}
