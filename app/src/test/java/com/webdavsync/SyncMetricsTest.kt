package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.worker.SyncWorker
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferDiagnostics
import com.webdavsync.sync.TransferDiagnosticsCollector
import com.webdavsync.sync.TransferDiagnosticsTotals
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferErrorClass
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.ui.SyncPresentation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMetricsTest {

    private fun metric(
        timestamp: Long = 1L,
        ruleId: String? = "r1",
        outcome: String = SyncMetrics.Outcome.SUCCESS,
        durationMs: Long = 100L,
        uploaded: Int = 0,
        downloaded: Int = 0,
        conflicts: Int = 0,
        errors: Int = 0,
        retries: Int = 0,
        quotaBlocked: Int = 0,
        safetyBlocked: Boolean = false,
        paused: Boolean = false,
        cancelled: Boolean = false,
        deferredReason: String? = null,
        bytesUploaded: Long = 0L,
        bytesDownloaded: Long = 0L,
        wireBytesUploaded: Long = 0L,
        wireBytesDownloaded: Long = 0L,
        diagnosticsOmitted: Int = 0,
    ) = SyncRunMetric(
        timestampEpochMs = timestamp,
        ruleId = ruleId,
        outcome = outcome,
        durationMs = durationMs,
        uploaded = uploaded,
        downloaded = downloaded,
        conflicts = conflicts,
        errors = errors,
        retries = retries,
        quotaBlocked = quotaBlocked,
        safetyBlocked = safetyBlocked,
        paused = paused,
        cancelled = cancelled,
        deferredReason = deferredReason,
        bytesUploaded = bytesUploaded,
        bytesDownloaded = bytesDownloaded,
        wireBytesUploaded = wireBytesUploaded,
        wireBytesDownloaded = wireBytesDownloaded,
        diagnosticsOmitted = diagnosticsOmitted,
    )

    private fun diagnostic(
        path: String = "a.txt",
        direction: String = TransferDirection.UPLOAD,
        outcome: String = TransferOutcome.SUCCESS,
        localBytes: Long = 10L,
        wireBytes: Long = 10L,
        timestamp: Long = 1L,
        ruleId: String? = "r1",
        errorClass: String? = null,
        retries: Int = 0,
        attempts: Int = 1,
        quotaBlocked: Boolean = false,
    ) = TransferDiagnosticEntry(
        timestampEpochMs = timestamp,
        ruleId = ruleId,
        relativePath = path,
        direction = direction,
        localBytes = localBytes,
        wireBytes = wireBytes,
        durationMs = 25L,
        attempts = attempts,
        retries = retries,
        outcome = outcome,
        errorClass = errorClass,
        quotaBlocked = quotaBlocked,
    )

    // ---- pure metrics rules --------------------------------------------------

    @Test
    fun summarizeAggregatesRunsFilesBytesDurationAndOutcomes() {
        val history = listOf(
            metric(
                timestamp = 100L,
                ruleId = "r1",
                outcome = SyncMetrics.Outcome.SUCCESS,
                durationMs = 500L,
                uploaded = 2,
                downloaded = 1,
                bytesUploaded = 100L,
                bytesDownloaded = 50L,
                wireBytesUploaded = 150L,
                wireBytesDownloaded = 70L,
                retries = 1,
            ),
            metric(
                timestamp = 200L,
                ruleId = "r2",
                outcome = SyncMetrics.Outcome.CONFLICTS,
                durationMs = 1500L,
                conflicts = 2,
                errors = 0,
                retries = 2,
            ),
            metric(
                timestamp = 300L,
                ruleId = "r1",
                outcome = SyncMetrics.Outcome.DEFERRED,
                durationMs = 0L,
                deferredReason = "NETWORK",
            ),
            metric(
                timestamp = 400L,
                ruleId = null,
                outcome = SyncMetrics.Outcome.PAUSED,
                durationMs = 100L,
                paused = true,
            ),
            metric(
                timestamp = 500L,
                ruleId = "r2",
                outcome = SyncMetrics.Outcome.ERROR,
                durationMs = 900L,
                errors = 3,
                quotaBlocked = 1,
            ),
            metric(
                timestamp = 600L,
                ruleId = "r3",
                outcome = SyncMetrics.Outcome.SAFETY_BLOCKED,
                durationMs = 10L,
                safetyBlocked = true,
            ),
            metric(
                timestamp = 700L,
                ruleId = "r3",
                outcome = SyncMetrics.Outcome.CANCELLED,
                durationMs = 200L,
                cancelled = true,
            ),
        )
        val s = SyncMetrics.summarize(history)
        assertEquals(7, s.totalRuns)
        assertEquals(5, s.rulesRun) // r1 success, r2 conflicts/error, r3 safety/cancelled; deferred/app excluded
        assertEquals(1, s.successRuns)
        assertEquals(1, s.conflictRuns)
        assertEquals(1, s.errorRuns)
        assertEquals(1, s.pausedRuns)
        assertEquals(1, s.cancelledRuns)
        assertEquals(1, s.deferredRuns)
        assertEquals(1, s.safetyBlockedRuns)
        assertEquals(2, s.uploadedFiles)
        assertEquals(1, s.downloadedFiles)
        assertEquals(3, s.filesTransferred)
        assertEquals(2, s.conflicts)
        assertEquals(3, s.errors)
        assertEquals(3, s.retries)
        assertEquals(1, s.quotaBlocked)
        assertEquals(100L, s.bytesUploaded)
        assertEquals(50L, s.bytesDownloaded)
        assertEquals(150L, s.wireBytesUploaded)
        assertEquals(70L, s.wireBytesDownloaded)
        assertEquals(3210L, s.totalDurationMs)
        assertEquals(3210L / 7, s.averageDurationMs)
        assertEquals(700L, s.lastRunAtEpochMs)
        assertEquals("NETWORK", s.lastDeferredReason)
        // Per-rule aggregation is filtered and independent.
        val r1 = SyncMetrics.summarizeRule(history, "r1")
        assertEquals(2, r1.totalRuns)
        assertEquals(1, r1.successRuns)
        assertEquals(1, r1.deferredRuns)
        assertEquals(1, r1.rulesRun)
        assertEquals(100L, r1.bytesUploaded)
    }

    @Test
    fun summarizeEmptyIsZeroWithoutDivideByZero() {
        val s = SyncMetrics.summarize(emptyList())
        assertEquals(0, s.totalRuns)
        assertEquals(0, s.averageDurationMs)
        assertNull(s.lastRunAtEpochMs)
        assertNull(s.lastDeferredReason)
        assertEquals(0, SyncMetrics.summarizeRule(listOf(metric()), "missing").totalRuns)
    }

    @Test
    fun summarizeSaturatesOverflowAndIgnoresNegativeNormalizedValues() {
        val max = Long.MAX_VALUE
        val history = listOf(
            metric(
                timestamp = 2L,
                uploaded = Int.MAX_VALUE,
                errors = Int.MAX_VALUE,
                retries = Int.MAX_VALUE,
                durationMs = max,
                bytesUploaded = max,
                bytesDownloaded = max,
                wireBytesUploaded = max,
                wireBytesDownloaded = max,
            ),
            metric(
                timestamp = 1L,
                uploaded = Int.MAX_VALUE,
                errors = Int.MAX_VALUE,
                retries = Int.MAX_VALUE,
                durationMs = max,
                bytesUploaded = max,
                bytesDownloaded = max,
                wireBytesUploaded = max,
                wireBytesDownloaded = max,
            ),
            metric(
                timestamp = 3L,
                durationMs = -50L,
                uploaded = -4,
                errors = -2,
                retries = -1,
                bytesUploaded = -10L,
                bytesDownloaded = -20L,
                wireBytesUploaded = -30L,
                wireBytesDownloaded = -40L,
                diagnosticsOmitted = -3,
            ),
        )
        val s = SyncMetrics.summarize(history)
        assertEquals(Int.MAX_VALUE, s.uploadedFiles)
        assertEquals(Int.MAX_VALUE, s.errors)
        assertEquals(Int.MAX_VALUE, s.retries)
        assertEquals(Long.MAX_VALUE, s.totalDurationMs)
        assertEquals(Long.MAX_VALUE, s.bytesUploaded)
        assertEquals(Long.MAX_VALUE, s.bytesDownloaded)
        assertEquals(Long.MAX_VALUE, s.wireBytesUploaded)
        assertEquals(Long.MAX_VALUE, s.wireBytesDownloaded)
        assertEquals(0, SyncMetrics.normalizeMetric(history.last()).diagnosticsOmitted)
    }

    @Test
    fun latestDeferredReasonUsesNewestTimestampAndStableTieBreak() {
        val history = listOf(
            metric(timestamp = 10L, outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "BATTERY"),
            metric(timestamp = 20L, outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "NETWORK"),
            metric(timestamp = 20L, outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "POWER_SAVE"),
            metric(timestamp = 15L, outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "VPN"),
        )
        assertEquals("POWER_SAVE", SyncMetrics.summarize(history).lastDeferredReason)
    }

    @Test
    fun buildRunMetricMapsOutcomesAndTotalsDeterministically() {
        val totals = TransferDiagnosticsTotals(
            recorded = 3,
            retries = 4,
            uploadBytesLocal = 100L,
            uploadBytesWire = 160L,
            downloadBytesLocal = 50L,
            downloadBytesWire = 80L,
        )
        val success = SyncMetrics.buildRunMetric(
            ruleId = "r1",
            timestampEpochMs = 500L,
            durationMs = 1200L,
            summary = RunSummary(uploaded = 1, downloaded = 2),
            totals = totals,
            diagnosticsOmitted = 2,
        )
        assertEquals("r1", success.ruleId)
        assertEquals(SyncMetrics.Outcome.SUCCESS, success.outcome)
        assertEquals(500L, success.timestampEpochMs)
        assertEquals(1200L, success.durationMs)
        assertEquals(1, success.uploaded)
        assertEquals(2, success.downloaded)
        assertEquals(4, success.retries)
        assertEquals(100L, success.bytesUploaded)
        assertEquals(160L, success.wireBytesUploaded)
        assertEquals(50L, success.bytesDownloaded)
        assertEquals(80L, success.wireBytesDownloaded)
        assertEquals(2, success.diagnosticsOmitted)

        assertEquals(
            SyncMetrics.Outcome.CONFLICTS,
            SyncMetrics.buildRunMetric("r1", 1L, 0L, RunSummary(conflicts = 1), totals).outcome,
        )
        val quotaError = SyncMetrics.buildRunMetric(
            "r1", 1L, 0L, RunSummary(errors = 1, quotaBlockedUploads = 1), totals,
        )
        assertEquals(SyncMetrics.Outcome.ERROR, quotaError.outcome)
        assertEquals(1, quotaError.quotaBlocked)
        val paused = SyncMetrics.buildRunMetric(
            "r1", 1L, 0L, RunSummary(paused = true), totals,
        )
        assertEquals(SyncMetrics.Outcome.PAUSED, paused.outcome)
        assertTrue(paused.paused)
        val cancelled = SyncMetrics.buildRunMetric(
            "r1", 1L, 0L, RunSummary(cancelled = true), totals,
        )
        assertEquals(SyncMetrics.Outcome.CANCELLED, cancelled.outcome)
        assertTrue(cancelled.cancelled)
        val safety = SyncMetrics.buildRunMetric(
            "r1", 1L, 0L, RunSummary(safetyBlocked = true), totals,
        )
        assertEquals(SyncMetrics.Outcome.SAFETY_BLOCKED, safety.outcome)
        assertTrue(safety.safetyBlocked)
        // Pause/cancel/safety take precedence over counters for the primary outcome.
        assertEquals(
            SyncMetrics.Outcome.PAUSED,
            SyncMetrics.buildRunMetric("r1", 1L, 0L, RunSummary(errors = 2, paused = true), totals).outcome,
        )
        assertEquals(
            SyncMetrics.Outcome.SAFETY_BLOCKED,
            SyncMetrics.buildRunMetric("r1", 1L, 0L, RunSummary(errors = 2, safetyBlocked = true), totals).outcome,
        )
    }

    @Test
    fun deferredAndStopHelpersProduceSafeBoundedEntries() {
        val deferred = SyncMetrics.deferredMetric("r1", -5L, " NETWORK ")
        assertEquals(0L, deferred.timestampEpochMs)
        assertEquals("r1", deferred.ruleId)
        assertEquals(SyncMetrics.Outcome.DEFERRED, deferred.outcome)
        assertEquals("NETWORK", deferred.deferredReason)
        val blank = SyncMetrics.deferredMetric(null, 10L, "  ")
        assertNull(blank.ruleId)
        assertNull(blank.deferredReason)

        val paused = SyncMetrics.stopMetric(10L, paused = true)
        assertNull(paused.ruleId)
        assertEquals(SyncMetrics.Outcome.PAUSED, paused.outcome)
        assertTrue(paused.paused)
        assertFalse(paused.cancelled)
        val cancelled = SyncMetrics.stopMetric(10L, paused = false)
        assertEquals(SyncMetrics.Outcome.CANCELLED, cancelled.outcome)
        assertFalse(cancelled.paused)
        assertTrue(cancelled.cancelled)
    }

    @Test
    fun historyAndDiagnosticsAreBoundedAndNormalized() {
        val history = (1..SyncMetrics.MAX_HISTORY_ENTRIES + 5).map { i ->
            metric(timestamp = i.toLong(), ruleId = "r$i")
        }
        val merged = SyncMetrics.mergeHistory(emptyList(), history)
        assertEquals(SyncMetrics.MAX_HISTORY_ENTRIES, merged.size)
        assertEquals("r6", merged.first().ruleId)
        assertEquals("r${SyncMetrics.MAX_HISTORY_ENTRIES + 5}", merged.last().ruleId)
        assertEquals(emptyList<SyncRunMetric>(), SyncMetrics.normalizeHistory(history, maxEntries = 0))

        val diagnostics = (1..SyncMetrics.MAX_DIAGNOSTIC_ENTRIES + 7).map { i ->
            TransferDiagnosticEntry(timestampEpochMs = i.toLong(), relativePath = "f$i", ruleId = "r$i")
        }
        val normalized = SyncMetrics.normalizeDiagnostics(diagnostics)
        assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, normalized.size)
        assertEquals("f8", normalized.first().relativePath)
        val mergedDiag = SyncMetrics.mergeDiagnostics(
            listOf(TransferDiagnosticEntry(1L, relativePath = "old")),
            diagnostics,
        )
        assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, mergedDiag.size)
        assertTrue(mergedDiag.none { it.relativePath == "old" })
        assertEquals(emptyList<TransferDiagnosticEntry>(), SyncMetrics.normalizeDiagnostics(diagnostics, maxEntries = 0))

        val normalizedDiag = SyncMetrics.normalizeDiagnostic(
            TransferDiagnosticEntry(
                timestampEpochMs = -9L,
                ruleId = "   ",
                relativePath = "x",
                direction = " ",
                localBytes = -10L,
                wireBytes = -2L,
                durationMs = -3L,
                attempts = 0,
                retries = -1,
                outcome = "",
                errorClass = "  ",
                statusCode = 42,
            ),
        )
        assertEquals(0L, normalizedDiag.timestampEpochMs)
        assertNull(normalizedDiag.ruleId)
        assertEquals(TransferDirection.UPLOAD, normalizedDiag.direction)
        assertEquals(-1L, normalizedDiag.localBytes)
        assertEquals(-1L, normalizedDiag.wireBytes)
        assertEquals(0L, normalizedDiag.durationMs)
        assertEquals(1, normalizedDiag.attempts)
        assertEquals(0, normalizedDiag.retries)
        assertEquals(TransferOutcome.SUCCESS, normalizedDiag.outcome)
        assertNull(normalizedDiag.errorClass)
        assertNull(normalizedDiag.statusCode)

        val retried = SyncMetrics.normalizeDiagnostic(
            TransferDiagnosticEntry(timestampEpochMs = 1L, retries = 3, attempts = 1),
        )
        assertEquals(4, retried.attempts)
        assertEquals(3, retried.retries)
    }

    @Test
    fun recentOrderingUsesTimestampAndLaterIndexTieBreak() {
        val history = listOf(
            metric(timestamp = 10L, ruleId = "old"),
            metric(timestamp = 20L, ruleId = "tie-a"),
            metric(timestamp = 30L, ruleId = "newest"),
            metric(timestamp = 20L, ruleId = "tie-b"),
        )
        assertEquals(
            listOf("newest", "tie-b", "tie-a", "old"),
            SyncMetrics.recent(history, 10).map { it.ruleId },
        )
        assertEquals(emptyList<SyncRunMetric>(), SyncMetrics.recent(history, 0))

        val diagnostics = listOf(
            TransferDiagnosticEntry(10L, relativePath = "old"),
            TransferDiagnosticEntry(20L, relativePath = "tie-a"),
            TransferDiagnosticEntry(30L, relativePath = "newest"),
            TransferDiagnosticEntry(20L, relativePath = "tie-b"),
        )
        assertEquals(
            listOf("newest", "tie-b", "tie-a", "old"),
            SyncMetrics.recentDiagnostics(diagnostics, 10).map { it.relativePath },
        )
        assertEquals(emptyList<TransferDiagnosticEntry>(), SyncMetrics.recentDiagnostics(diagnostics, 0))
    }

    @Test
    fun formattingIsDeterministicAndUsesIecBytesAndDurationUnits() {
        assertEquals("unknown", SyncMetrics.formatDuration(-1L))
        assertEquals("0 ms", SyncMetrics.formatDuration(0L))
        assertEquals("999 ms", SyncMetrics.formatDuration(999L))
        assertEquals("1 s", SyncMetrics.formatDuration(1000L))
        assertEquals("1.5 s", SyncMetrics.formatDuration(1500L))
        assertEquals("59.9 s", SyncMetrics.formatDuration(59_900L))
        assertEquals("1 min", SyncMetrics.formatDuration(60_000L))
        assertEquals("1 min 5 s", SyncMetrics.formatDuration(65_000L))
        assertEquals("1 h", SyncMetrics.formatDuration(3_600_000L))
        assertEquals("2 h 3 min", SyncMetrics.formatDuration(2L * 3_600_000L + 3L * 60_000L))

        assertEquals("Unknown", SyncMetrics.formatBytes(-1L))
        assertEquals("0 B", SyncMetrics.formatBytes(0L))
        assertEquals("1.0 KiB", SyncMetrics.formatBytes(1024L))
        assertEquals("1.5 MiB", SyncMetrics.formatBytes(1536L * 1024L))

        assertEquals("Clean", SyncMetrics.outcomeLabel(SyncMetrics.Outcome.SUCCESS))
        assertEquals("Safety blocked", SyncMetrics.outcomeLabel(SyncMetrics.Outcome.SAFETY_BLOCKED))
        assertEquals("No runs", SyncMetrics.outcomeLabel(null))
        assertEquals("Other", SyncMetrics.outcomeLabel("UNKNOWN"))
        assertEquals("waiting for network", SyncMetrics.deferredReasonLabel("NETWORK"))
        assertEquals("waiting for battery/charging", SyncMetrics.deferredReasonLabel("BATTERY"))
        assertEquals("Unknown deferral reason", SyncMetrics.deferredReasonLabel("MY_CUSTOM_REASON"))
        assertEquals("Unknown deferral reason", SyncMetrics.deferredReasonLabel("SECRET password=hunter2"))
        assertNull(SyncMetrics.deferredReasonLabel("  "))

        val entry = metric(
            timestamp = 1L,
            outcome = SyncMetrics.Outcome.SUCCESS,
            durationMs = 1500L,
            uploaded = 2,
            downloaded = 1,
            bytesUploaded = 2048L,
            bytesDownloaded = 1024L,
            retries = 1,
            conflicts = 2,
            errors = 0,
            quotaBlocked = 1,
            diagnosticsOmitted = 3,
        )
        val row = SyncMetrics.formatHistoryRow(entry, "Photos")
        assertEquals(
            "Photos — Clean · 1.5 s · 3 files · ↑ 2.0 KiB ↓ 1.0 KiB · 2 conflicts · 1 retry · " +
                "1 quota blocked · 3 diagnostics omitted",
            row,
        )
        assertEquals(row, SyncMetrics.formatHistoryRow(entry, "Photos"))
        assertTrue(
            SyncMetrics.formatHistoryRow(
                metric(outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "THERMAL", ruleId = null),
            ).startsWith("All rules — Deferred (waiting for device to cool down)"),
        )
        assertTrue(
            SyncMetrics.formatHistoryRow(metric(ruleId = "r9"), ruleLabel = null).startsWith("Folder — Clean"),
        )
    }

    @Test
    fun presentationHelpersExposeMetricsSummaryAndDiagnostics() {
        val summary = SyncMetrics.summarize(
            listOf(
                metric(uploaded = 2, bytesUploaded = 2048L, retries = 1, errors = 1, quotaBlocked = 2),
                metric(outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "NETWORK"),
            ),
        )
        val lines = SyncPresentation.metricsSummaryLines(summary)
        assertTrue(lines.first().contains("2 runs"))
        assertTrue(lines.any { it.contains("↑ 2.0 KiB") && it.contains("1 retry") && it.contains("1 error") })
        assertTrue(lines.any { it.contains("1 deferred") && it.contains("2 quota blocked") })
        assertTrue(lines.any { it == "Last deferral: waiting for network" })
        assertEquals(emptyList<String>(), SyncPresentation.metricsSummaryLines(SyncMetrics.summarize(emptyList())))

        val diags = listOf(diagnostic(path = "x.txt", retries = 1, attempts = 2))
        assertEquals("x.txt", SyncPresentation.recentTransferDiagnostics(diags).single().relativePath)
        assertTrue(SyncPresentation.transferDiagnosticLine(diags.single()).contains("2 attempts"))
        assertTrue(SyncPresentation.transferDiagnosticSummary(diags).contains("1 uploaded"))
        assertTrue(SyncPresentation.historyRow(metric(), "Rule").startsWith("Rule — Clean"))
    }

    // ---- engine integration with deterministic clocks/fakes ------------------

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    @Test
    fun uploadRecordsPerTransferTimingRetriesBytesAndRunMetrics() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.monotonicNow = 10_000L
        f.remote.beforePut = {
            f.remote.reportedRetryCount += 1
            f.monotonicNow += 250L
        }

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        // Existing 200-log UX is not flooded by per-transfer diagnostics.
        assertEquals(1, f.store.state.logs.size)

        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(rule.id, diag.ruleId)
        assertEquals("a.txt", diag.relativePath)
        assertEquals(TransferDirection.UPLOAD, diag.direction)
        assertEquals(TransferOutcome.SUCCESS, diag.outcome)
        assertEquals(5L, diag.localBytes)
        assertEquals(5L, diag.wireBytes)
        assertEquals(250L, diag.durationMs)
        assertEquals(2, diag.attempts)
        assertEquals(1, diag.retries)
        assertFalse(diag.quotaBlocked)
        assertFalse(diag.checksumVerified)
        assertFalse(diag.encrypted)
        assertNull(diag.errorClass)
        assertNull(diag.statusCode)

        val run = f.store.state.runMetrics.single()
        assertEquals(rule.id, run.ruleId)
        assertEquals(SyncMetrics.Outcome.SUCCESS, run.outcome)
        assertEquals(1, run.uploaded)
        assertEquals(0, run.downloaded)
        assertEquals(1, run.retries)
        assertEquals(5L, run.bytesUploaded)
        assertEquals(5L, run.wireBytesUploaded)
        assertEquals(0L, run.bytesDownloaded)
        assertEquals(250L, run.durationMs)
        assertEquals(0, run.diagnosticsOmitted)
        assertEquals(f.now, run.timestampEpochMs)
    }

    @Test
    fun downloadRecordsChecksumVerificationAndMetricsBytes() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        f.setState(listOf(rule))
        val content = "abc".toByteArray()
        f.remote.addFile("docs/a.txt", content)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(content)
            .joinToString("") { "%02x".format(it) }
        f.remote.checksums["docs/a.txt"] = ServerChecksum(ChecksumAlgorithm.SHA256, digest)
        f.monotonicNow = 5_000L
        f.remote.beforeGet = { f.monotonicNow += 125L }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(TransferDirection.DOWNLOAD, diag.direction)
        assertEquals(TransferOutcome.SUCCESS, diag.outcome)
        assertEquals(3L, diag.localBytes)
        assertEquals(3L, diag.wireBytes)
        assertEquals(125L, diag.durationMs)
        assertEquals(1, diag.attempts)
        assertEquals(0, diag.retries)
        assertTrue(diag.checksumVerified)
        assertFalse(diag.resumeUsed)
        assertFalse(diag.encrypted)

        val run = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.SUCCESS, run.outcome)
        assertEquals(1, run.downloaded)
        assertEquals(3L, run.bytesDownloaded)
        assertEquals(3L, run.wireBytesDownloaded)
        assertEquals(125L, run.durationMs)
    }

    @Test
    fun encryptedUploadRecordsSeparatePlainAndWireBytes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "vault",
            encryption = true,
            passphrase = "correct horse battery",
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "secret.txt", "hello".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(5L, diag.localBytes)
        assertTrue(diag.wireBytes > diag.localBytes)
        assertTrue(diag.encrypted)
        assertEquals(diag.localBytes, f.store.state.runMetrics.single().bytesUploaded)
        assertEquals(diag.wireBytes, f.store.state.runMetrics.single().wireBytesUploaded)
    }

    @Test
    fun failedUploadMapsServerErrorRetriesAndIsAmbiguous() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.failPut = {
            f.remote.reportedRetryCount += 2
            HttpStatusException(503, "service unavailable")
        }
        f.monotonicNow = 2_000L

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(TransferOutcome.FAILURE, diag.outcome)
        assertEquals(TransferErrorClass.SERVER_ERROR, diag.errorClass)
        assertEquals(503, diag.statusCode)
        assertEquals(3, diag.attempts)
        assertEquals(2, diag.retries)
        assertTrue("503 on PUT is an ambiguous upload", diag.ambiguousUpload)
        assertFalse(diag.ambiguousRecovery)
        assertEquals(5L, diag.localBytes)
        assertEquals(-1L, diag.wireBytes)

        val run = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.ERROR, run.outcome)
        assertEquals(1, run.errors)
        assertEquals(2, run.retries)
        assertEquals(0L, run.bytesUploaded)
    }

    @Test
    fun quotaBlockedUploadRecordsDiagnosticAndMetricsWithoutTransfer() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "big.bin", "12345".toByteArray(), modified = 500L)
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 2L, usedBytes = 10L)

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(1, s.quotaBlockedUploads)
        assertTrue(f.remote.files.isEmpty())
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals("big.bin", diag.relativePath)
        assertEquals(TransferDirection.UPLOAD, diag.direction)
        assertEquals(TransferOutcome.FAILURE, diag.outcome)
        assertEquals(TransferErrorClass.QUOTA_BLOCKED, diag.errorClass)
        assertNull(diag.statusCode)
        assertTrue(diag.quotaBlocked)
        assertEquals(5L, diag.localBytes)
        assertEquals(5L, diag.wireBytes)
        assertEquals(0L, diag.durationMs)

        val run = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.ERROR, run.outcome)
        assertEquals(1, run.errors)
        assertEquals(1, run.quotaBlocked)
        assertEquals(0L, run.bytesUploaded)
    }

    @Test
    fun conflictAndDeletePropagationAreRecordedInDiagnosticsAndMetrics() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            propagateDeletions = true,
            allowMassDeletes = true,
        )
        f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        // Tracked remote file whose local copy was deleted -> remote deletion propagation.
        val gone = f.fs.addFile(root, "gone.txt", "gone".toByteArray(), modified = 400L)
        f.remote.addFile("sync/gone.txt", "gone".toByteArray())
        f.remote.etags["sync/gone.txt"] = "\"etag-gone\""
        val records = listOf(
            f.record(rule, gone, relativePath = "gone.txt", remoteEtag = "\"etag-gone\""),
        )
        f.fs.delete(gone)
        f.setState(listOf(rule), records)

        val s = sync(f.engine)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)

        val diagnostics = f.store.state.transferDiagnostics
        val conflictDiag = diagnostics.single { it.direction == TransferDirection.CONFLICT }
        assertEquals("c.txt", conflictDiag.relativePath)
        assertEquals(TransferOutcome.CONFLICT, conflictDiag.outcome)
        assertEquals(3L, conflictDiag.localBytes)
        assertEquals(10L, conflictDiag.wireBytes)

        val deleteDiag = diagnostics.single { it.direction == TransferDirection.DELETE }
        assertEquals("gone.txt", deleteDiag.relativePath)
        assertEquals(TransferOutcome.SUCCESS, deleteDiag.outcome)
        assertEquals(0L, deleteDiag.localBytes)
        assertEquals(0L, deleteDiag.wireBytes)
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("abc".toByteArray(), f.fs.allNodes.single { it.name == "c.txt" && it.exists() }.content)
        assertArrayEquals("0123456789".toByteArray(), f.remote.files["sync/c.txt"])

        val run = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.CONFLICTS, run.outcome)
        assertEquals(1, run.conflicts)
        assertEquals(0, run.errors)
        assertEquals(0, run.uploaded)
        assertEquals(0, run.downloaded)
        assertEquals(0L, run.bytesUploaded + run.bytesDownloaded)
    }

    @Test
    fun safetyBlockedAndPausedRunsRecordMetricsOutcomes() {
        // Safety blocked: 6 of 10 tracked deletions exceed default 25% brake.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true)
        val records = mutableListOf<com.webdavsync.data.SyncedFileRecord>()
        for (i in 1..10) {
            val name = "f$i.txt"
            val bytes = "v$i".toByteArray()
            val local = f.fs.addFile(root, name, bytes, modified = 500L + i)
            f.remote.addFile("sync/$name", bytes)
            records += f.record(rule, local, relativePath = name)
            if (i <= 6) f.fs.delete(local)
        }
        f.setState(listOf(rule), records)
        val blocked = sync(f.engine)
        assertTrue(blocked.safetyBlocked)
        val blockedRun = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.SAFETY_BLOCKED, blockedRun.outcome)
        assertTrue(blockedRun.safetyBlocked)
        assertEquals(0, blockedRun.errors)
        assertTrue(f.store.state.transferDiagnostics.isEmpty())
        assertEquals(LogOutcome.ERROR, f.store.state.logs.last().outcome)

        // Paused at a safe boundary (requested before scanning): PAUSED metric.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(gRule))
        g.fs.addFile(gRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        val control = TransferControl()
        control.requestPause()
        val paused = runBlocking {
            SyncEngine(g.deps, control = control).runAll()
        }
        assertTrue(paused.paused)
        val pausedRun = g.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.PAUSED, pausedRun.outcome)
        assertTrue(pausedRun.paused)
        assertFalse(pausedRun.cancelled)
        assertEquals(0, pausedRun.uploaded)
        assertTrue(g.remote.files.isEmpty())
    }

    @Test
    fun largeRunCapsDiagnosticsButMetricsStillCountEveryTransfer() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val total = TransferDiagnostics.MAX_ENTRIES_PER_RUN + 10
        for (i in 1..total) {
            f.fs.addFile(root, "f$i.txt", "x".toByteArray(), modified = 500L)
        }

        val s = sync(f.engine)
        assertEquals(total, s.uploaded)
        assertEquals(0, s.errors)
        val stored = f.store.state.transferDiagnostics
        assertEquals(TransferDiagnostics.MAX_ENTRIES_PER_RUN, stored.size)
        val sortedNames = (1..total).map { "f$it.txt" }.sorted()
        assertEquals(sortedNames.takeLast(TransferDiagnostics.MAX_ENTRIES_PER_RUN).first(), stored.first().relativePath)
        assertEquals(sortedNames.last(), stored.last().relativePath)

        val run = f.store.state.runMetrics.single()
        assertEquals(total, run.uploaded)
        assertEquals(total.toLong(), run.bytesUploaded)
        assertEquals(10, run.diagnosticsOmitted)
        // Logs stay bounded to one rule summary entry, not one per transfer.
        assertEquals(1, f.store.state.logs.size)
    }

    @Test
    fun multipleRulesRecordSeparateMetricsAndPreserveRecords() {
        val f = EngineFixture()
        val rootA = f.tree("primary:A")
        val rootB = f.tree("primary:B")
        val ruleA = f.rule(id = "rA", name = "Rule A", treeId = "primary:A", mode = SyncMode.UPLOAD_ONLY, remotePath = "a")
        val ruleB = f.rule(id = "rB", name = "Rule B", treeId = "primary:B", mode = SyncMode.UPLOAD_ONLY, remotePath = "b")
        f.setState(listOf(ruleA, ruleB))
        f.fs.addFile(rootA, "a.txt", "aa".toByteArray(), modified = 500L)
        f.fs.addFile(rootB, "b.txt", "bbb".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(2, s.uploaded)
        val metrics = f.store.state.runMetrics
        assertEquals(2, metrics.size)
        assertEquals(setOf("rA", "rB"), metrics.mapNotNull { it.ruleId }.toSet())
        assertEquals(2L, metrics.single { it.ruleId == "rA" }.bytesUploaded)
        assertEquals(3L, metrics.single { it.ruleId == "rB" }.bytesUploaded)
        val summary = SyncMetrics.summarize(metrics)
        assertEquals(2, summary.totalRuns)
        assertEquals(2, summary.rulesRun)
        assertEquals(5L, summary.bytesUploaded)
        assertEquals(2, f.store.state.syncedFiles.size)
        assertTrue(f.store.state.syncedFiles.all { it.ruleId in setOf("rA", "rB") })
        assertEquals(2, f.store.state.transferDiagnostics.size)
    }

    @Test
    fun downloadResumeAndAmbiguousUploadRecoveryAreReflectedInDiagnostics() {
        // Within-run Range resume: first response resets mid-stream, second
        // resumes from the received offset.
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = java.io.IOException("reset")),
                )
            } else {
                null
            }
        }
        val resumed = sync(f.engine)
        assertEquals(1, resumed.downloaded)
        assertEquals(0, resumed.errors)
        val diag = f.store.state.transferDiagnostics.single()
        assertEquals(TransferDirection.DOWNLOAD, diag.direction)
        assertEquals(TransferOutcome.SUCCESS, diag.outcome)
        assertTrue(diag.resumeUsed)
        assertEquals(2, diag.attempts)
        assertEquals(1, diag.retries)
        assertEquals(16L, diag.localBytes)
        assertEquals(16L, diag.wireBytes)
        val run = f.store.state.runMetrics.single()
        assertEquals(1, run.retries)
        assertEquals(16L, run.bytesDownloaded)

        // Ambiguous PUT (response lost after server stored the object) is
        // recovered via HEAD and flagged; it is not counted as a client retry.
        val g = EngineFixture()
        val root = g.tree()
        val uploadRule = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(uploadRule))
        g.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        g.remote.failPutAfterStore = { _, _ -> java.io.IOException("connection reset") }
        val recovered = sync(g.engine)
        assertEquals(1, recovered.uploaded)
        assertEquals(0, recovered.errors)
        val uploadDiag = g.store.state.transferDiagnostics.single()
        assertEquals(TransferDirection.UPLOAD, uploadDiag.direction)
        assertEquals(TransferOutcome.SUCCESS, uploadDiag.outcome)
        assertTrue(uploadDiag.ambiguousRecovery)
        assertFalse(uploadDiag.ambiguousUpload)
        assertEquals(1, uploadDiag.attempts)
        assertEquals(0, uploadDiag.retries)
    }

    @Test
    fun stateDefaultsRemainBackwardCompatibleWithoutObservabilityCollections() {
        val state = AppState(settings = AppSettings(logRedactionLevel = "PATHS"))
        assertTrue(state.transferDiagnostics.isEmpty())
        assertTrue(state.runMetrics.isEmpty())
        assertEquals(0, TransferDiagnosticsCollector().snapshot().size)
    }
    @Test
    fun normalizationCapsFieldsStripsControlsAndFailsClosedForUnknownEnums() {
        val hugePath = "dir/" + "x".repeat(10_000) + "/file.txt"
        val controlPath = "docs/\u0000evil\n/name\t.txt"
        val diag = SyncMetrics.normalizeDiagnostic(
            TransferDiagnosticEntry(
                timestampEpochMs = 5L,
                ruleId = "r".repeat(5_000),
                relativePath = hugePath,
                direction = "SECRET_DIRECTION",
                outcome = "SECRET_OUTCOME",
                errorClass = "SECRET_ERROR",
                localBytes = 1L,
                wireBytes = 2L,
            ),
        )
        assertTrue(diag.relativePath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
        assertTrue(diag.relativePath.endsWith("…[truncated]"))
        assertTrue(diag.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
        assertEquals(TransferDirection.UNKNOWN, diag.direction)
        assertEquals(TransferOutcome.UNKNOWN, diag.outcome)
        assertEquals(TransferErrorClass.UNKNOWN, diag.errorClass)

        val cleaned = SyncMetrics.normalizeDiagnostic(
            TransferDiagnosticEntry(timestampEpochMs = 1L, relativePath = controlPath),
        )
        assertFalse(cleaned.relativePath.contains('\u0000'))
        assertFalse(cleaned.relativePath.contains('\n'))
        assertFalse(cleaned.relativePath.contains('\t'))

        // Surrogate boundary: truncation must not split an emoji surrogate pair.
        val marker = "…[truncated]"
        val prefixLen = SyncMetrics.MAX_RELATIVE_PATH_CHARS - marker.length - 1
        val boundary = "a".repeat(prefixLen) + "😀" + "z".repeat(100)
        val bounded = SyncMetrics.sanitizeField(boundary, SyncMetrics.MAX_RELATIVE_PATH_CHARS)
        assertTrue(bounded != null)
        assertTrue(bounded!!.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
        assertTrue(bounded.endsWith(marker))
        var i = 0
        while (i < bounded.length) {
            val c = bounded[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < bounded.length && Character.isLowSurrogate(bounded[i + 1]))
                i += 2
            } else {
                assertFalse(Character.isLowSurrogate(c))
                i++
            }
        }

        val metric = SyncMetrics.normalizeMetric(
            SyncRunMetric(
                timestampEpochMs = 1L,
                ruleId = "id".repeat(5_000),
                outcome = "SECRET_OUTCOME",
                deferredReason = "SECRET_REASON",
            ),
        )
        assertTrue(metric.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
        assertEquals(SyncMetrics.Outcome.UNKNOWN, metric.outcome)
        assertEquals(SyncMetrics.DeferredReason.UNKNOWN, metric.deferredReason)
        assertEquals("Other", SyncMetrics.outcomeLabel(metric.outcome))
        assertEquals("Unknown deferral reason", SyncMetrics.deferredReasonLabel(metric.deferredReason))

        // Legacy valid values are preserved.
        val valid = SyncMetrics.normalizeDiagnostic(
            TransferDiagnosticEntry(
                timestampEpochMs = 1L,
                relativePath = "docs/a.txt",
                direction = TransferDirection.DOWNLOAD,
                outcome = TransferOutcome.FAILURE,
                errorClass = TransferErrorClass.NETWORK,
            ),
        )
        assertEquals(TransferDirection.DOWNLOAD, valid.direction)
        assertEquals(TransferOutcome.FAILURE, valid.outcome)
        assertEquals(TransferErrorClass.NETWORK, valid.errorClass)

        // Summary/history helpers never display arbitrary corrupt deferral prose.
        val corruptDeferred = metric(ruleId = "r1", outcome = SyncMetrics.Outcome.DEFERRED, deferredReason = "SECRET_REASON")
        val row = SyncMetrics.formatHistoryRow(corruptDeferred, "Folder")
        assertFalse(row.contains("SECRET"))
        assertTrue(row.contains("Unknown deferral reason"))
        val summary = SyncMetrics.Summary(totalRuns = 1, lastDeferredReason = "SECRET password=hunter2")
        val lines = SyncPresentation.metricsSummaryLines(summary)
        assertTrue(lines.any { it.contains("Unknown deferral reason") })
        assertFalse(lines.joinToString(" ").contains("hunter2"))
    }

    @Test
    fun mergeHistoryCoalescesRepeatedDeferralsPerRuleAndReason() {
        val first = SyncMetrics.deferredMetric("r1", 10L, "NETWORK")
        val mergedOne = SyncMetrics.mergeHistory(emptyList(), listOf(first))
        assertEquals(1, mergedOne.size)
        val second = SyncMetrics.deferredMetric("r1", 20L, "NETWORK")
        val mergedTwo = SyncMetrics.mergeHistory(mergedOne, listOf(second))
        assertEquals(1, mergedTwo.size)
        assertEquals(20L, mergedTwo.single().timestampEpochMs)
        assertEquals("NETWORK", mergedTwo.single().deferredReason)

        val changedReason = SyncMetrics.deferredMetric("r1", 30L, "BATTERY")
        val mergedThree = SyncMetrics.mergeHistory(mergedTwo, listOf(changedReason))
        assertEquals(2, mergedThree.size)
        val otherRule = SyncMetrics.deferredMetric("r2", 40L, "NETWORK")
        val mergedFour = SyncMetrics.mergeHistory(mergedThree, listOf(otherRule))
        assertEquals(3, mergedFour.size)
        // A real run after a deferral breaks the coalescing chain.
        val success = metric(timestamp = 50L, ruleId = "r1", outcome = SyncMetrics.Outcome.SUCCESS)
        val afterSuccess = SyncMetrics.mergeHistory(mergedFour, listOf(success))
        val deferredAgain = SyncMetrics.deferredMetric("r1", 60L, "NETWORK")
        assertEquals(5, SyncMetrics.mergeHistory(afterSuccess, listOf(deferredAgain)).size)

        // Coalescing moves the refreshed deferral to the newest/end position
        // so ordering/timestamps stay monotonic.
        val ordered = SyncMetrics.mergeHistory(
            listOf(
                SyncMetrics.deferredMetric("r1", 10L, "NETWORK"),
                metric(timestamp = 20L, ruleId = "r2"),
                metric(timestamp = 30L, ruleId = "r3"),
            ),
            listOf(SyncMetrics.deferredMetric("r1", 40L, "NETWORK")),
        )
        assertEquals(listOf("r2", "r3", "r1"), ordered.map { it.ruleId })
        assertEquals(40L, ordered.last().timestampEpochMs)
        assertTrue(ordered.zipWithNext().all { (a, b) -> a.timestampEpochMs <= b.timestampEpochMs })

        // Under the 50-entry cap, adding a second incoming entry forces real
        // eviction: the refreshed deferral is kept at the end and the oldest
        // remaining row (r2, present in fullHistory) is the one evicted.
        val fullHistory = buildList {
            add(SyncMetrics.deferredMetric("r1", 1L, "NETWORK"))
            add(metric(timestamp = 2L, ruleId = "r2"))
            for (i in 2 until SyncMetrics.MAX_HISTORY_ENTRIES) {
                add(metric(timestamp = (i + 1).toLong(), ruleId = "r${i + 1}"))
            }
        }
        assertEquals(SyncMetrics.MAX_HISTORY_ENTRIES, fullHistory.size)
        assertTrue(fullHistory.any { it.ruleId == "r2" })
        val coalescedFull = SyncMetrics.mergeHistory(
            fullHistory,
            listOf(
                metric(timestamp = 99L, ruleId = "rNew"),
                SyncMetrics.deferredMetric("r1", 100L, "NETWORK"),
            ),
        )
        assertEquals(SyncMetrics.MAX_HISTORY_ENTRIES, coalescedFull.size)
        assertEquals("r1", coalescedFull.last().ruleId)
        assertEquals(100L, coalescedFull.last().timestampEpochMs)
        assertEquals(1, coalescedFull.count { it.ruleId == "r1" })
        assertEquals("r3", coalescedFull.first().ruleId)
        assertTrue(coalescedFull.none { it.ruleId == "r2" })
        assertTrue(coalescedFull.any { it.ruleId == "rNew" })
    }

    @Test
    fun globalDiagnosticEvictionsAreCountedWithoutDoubleCountingPerRunOmitted() {
        val existing = (1..80).map { i ->
            TransferDiagnosticEntry(timestampEpochMs = i.toLong(), relativePath = "old$i")
        }
        val incoming = (1..40).map { i ->
            TransferDiagnosticEntry(timestampEpochMs = 100L + i, relativePath = "new$i")
        }
        val evicted = SyncMetrics.evictedDiagnosticsCount(existing, incoming)
        assertEquals(20, evicted)
        val merged = SyncMetrics.mergeDiagnostics(existing, incoming)
        assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, merged.size)
        assertEquals("old21", merged.first().relativePath)
        assertEquals("new40", merged.last().relativePath)
        assertTrue(merged.any { it.relativePath == "new1" })
        // Incoming already carries per-run omitted=3; global evictions add 20 once.
        val metric = metric(diagnosticsOmitted = 3)
        val adjusted = SyncMetrics.addDiagnosticsOmitted(listOf(metric), evicted)
        assertEquals(23, adjusted.single().diagnosticsOmitted)
        assertEquals(0, SyncMetrics.evictedDiagnosticsCount(emptyList(), listOf(diagnostic())))
        assertEquals(0, SyncMetrics.addDiagnosticsOmitted(emptyList(), 5).size)
        // Through the store boundary the newest run metric carries the count.
        val store = InMemorySyncStore()
        runBlocking {
            store.recordSyncObservability(
                diagnostics = existing,
                history = listOf(metric(timestamp = 1L, diagnosticsOmitted = 0)),
            )
            store.recordSyncObservability(
                diagnostics = incoming,
                history = listOf(metric(timestamp = 2L, diagnosticsOmitted = 3)),
            )
        }
        assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, store.state.transferDiagnostics.size)
        val latest = store.state.runMetrics.last()
        assertEquals(23, latest.diagnosticsOmitted)
        assertEquals(0, store.state.runMetrics.first().diagnosticsOmitted)
    }

    @Test
    fun midRunCancellationPreservesPartialUploadDiagnosticsAndMetrics() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 501L)
        f.fs.addFile(root, "c.txt", "cccc".toByteArray(), modified = 502L)
        var putCalls = 0
        f.remote.beforePut = {
            putCalls++
            if (putCalls == 3) throw CancellationException("cancelled mid-run")
        }
        var thrown = false
        try {
            sync(f.engine)
        } catch (_: CancellationException) {
            thrown = true
        }
        assertTrue("cancellation must propagate", thrown)
        assertEquals(2, f.remote.files.size)
        val diagnostics = f.store.state.transferDiagnostics
        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics.all { it.outcome == TransferOutcome.SUCCESS })
        val metric = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.CANCELLED, metric.outcome)
        assertTrue(metric.cancelled)
        assertEquals(2, metric.uploaded)
        assertEquals(0, metric.downloaded)
        assertEquals(0, metric.errors)
        assertEquals(5L, metric.bytesUploaded)
        assertEquals(5L, metric.wireBytesUploaded)
        assertEquals(2, f.store.state.syncedFiles.size)
    }

    @Test
    fun midRunExceptionAndPersistenceFailurePreservePartialCountsAndErrorLog() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "aa".toByteArray(), modified = 500L)
        f.fs.addFile(root, "c.txt", "cccc".toByteArray(), modified = 501L)
        f.remote.addFile("sync/b.txt", "bbb".toByteArray())
        f.remote.failPut = { path ->
            if (path.endsWith("c.txt")) HttpStatusException(503, "service unavailable") else null
        }
        f.store.updateSyncedIfRuleError = java.io.IOException("disk full during record merge")

        val summary = sync(f.engine)
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertEquals(2, summary.errors)

        val diagnostics = f.store.state.transferDiagnostics
        assertEquals(3, diagnostics.size)
        assertEquals(1, diagnostics.count { it.direction == TransferDirection.UPLOAD && it.outcome == TransferOutcome.SUCCESS })
        assertEquals(1, diagnostics.count { it.direction == TransferDirection.DOWNLOAD && it.outcome == TransferOutcome.SUCCESS })
        val failed = diagnostics.single { it.outcome == TransferOutcome.FAILURE }
        assertEquals(TransferDirection.UPLOAD, failed.direction)
        assertEquals(TransferErrorClass.SERVER_ERROR, failed.errorClass)

        val metric = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.ERROR, metric.outcome)
        assertEquals(1, metric.uploaded)
        assertEquals(1, metric.downloaded)
        assertEquals(2, metric.errors)
        assertEquals(2L, metric.bytesUploaded)
        assertEquals(3L, metric.bytesDownloaded)
        assertEquals(2L, metric.wireBytesUploaded)
        assertEquals(3L, metric.wireBytesDownloaded)

        // Existing error log behavior is preserved; failed merge kept records untouched.
        assertEquals(1, f.store.state.logs.size)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("disk full"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun duplicateQuotaBlockedConflictCopyIsRecordedOnceWithAccurateCounts() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY,
            remotePath = "sync",
            keepBothConflictCopies = true,
        )
        f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
        f.setState(listOf(rule))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 1L, usedBytes = 100L)

        val s = sync(f.engine)
        assertEquals(1, s.conflicts)
        assertEquals(1, s.errors)
        assertEquals(1, s.quotaBlockedUploads)
        val diagnostics = f.store.state.transferDiagnostics
        assertEquals(1, diagnostics.size)
        val diag = diagnostics.single()
        assertEquals("c.txt", diag.relativePath)
        assertEquals(TransferDirection.CONFLICT, diag.direction)
        assertEquals(TransferOutcome.FAILURE, diag.outcome)
        assertEquals(TransferErrorClass.QUOTA_BLOCKED, diag.errorClass)
        assertTrue(diag.quotaBlocked)
        val run = f.store.state.runMetrics.single()
        assertEquals(SyncMetrics.Outcome.ERROR, run.outcome)
        assertEquals(1, run.conflicts)
        assertEquals(1, run.errors)
        assertEquals(1, run.quotaBlocked)
        assertTrue(f.remote.files.keys.none { it.contains("conflict-phone") })
    }

    @Test
    fun encryptedUnknownRemoteSizeReportsUnknownWireBytesWhilePlainUsesPlaintext() {
        // Encrypted: unknown listing size must not report plaintext as wire bytes.
        val f = EngineFixture()
        val root = f.tree()
        val uploadRule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "vault",
            encryption = true,
            passphrase = "correct horse battery",
        )
        f.setState(listOf(uploadRule))
        val local = f.fs.addFile(root, "secret.txt", "hello".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        val remoteKey = f.remote.files.keys.single()
        f.remote.listedSizes[remoteKey] = -1L
        f.fs.delete(local)
        val downloadRule = uploadRule.copy(mode = SyncMode.DOWNLOAD_ONLY)
        f.setState(listOf(downloadRule))

        val downloaded = sync(f.engine)
        assertEquals(1, downloaded.downloaded)
        val diag = f.store.state.transferDiagnostics.last()
        assertEquals(TransferDirection.DOWNLOAD, diag.direction)
        assertEquals(5L, diag.localBytes)
        assertEquals(-1L, diag.wireBytes)
        assertTrue(diag.encrypted)
        val run = f.store.state.runMetrics.last()
        assertEquals(5L, run.bytesDownloaded)
        assertEquals(0L, run.wireBytesDownloaded)
        val record = f.store.state.syncedFiles.last()
        assertTrue("record remoteSize must stay non-negative", record.remoteSize >= 0L)
        assertEquals(5L, record.remoteSize)

        // Resulting record must satisfy ConfigArchive validation/export/import.
        val config = ConfigState(
            profiles = f.store.state.profiles,
            rules = f.store.state.rules,
            syncedFiles = f.store.state.syncedFiles,
        )
        val archive = ConfigArchive.export(config, "correct horse battery staple")
        val imported = ConfigArchive.importArchive(archive, "correct horse battery staple")
        assertEquals(5L, imported.state.syncedFiles.single().remoteSize)

        // Once the listing reports the known ciphertext size, propagate-edits
        // honestly observes the pre-existing fallback baseline difference
        // (localSize fallback vs known ciphertext) and performs one replacement,
        // which updates the record to the known ciphertext size; the following
        // run has no churn. (With propagateEdits=false both sides present is a
        // no-op regardless of the baseline, so that would not isolate this.)
        val remoteKey2 = f.remote.files.keys.single()
        val cipherSize = f.remote.files[remoteKey2]!!.size.toLong()
        f.remote.listedSizes[remoteKey2] = cipherSize
        val propagateRule = downloadRule.copy(propagateEdits = true)
        f.setState(listOf(propagateRule), f.store.state.syncedFiles)
        val second = sync(f.engine)
        assertEquals(1, second.downloaded)
        assertEquals(0, second.errors)
        assertEquals(0, second.conflicts)
        val updatedRecord = f.store.state.syncedFiles.single()
        assertTrue(updatedRecord.remoteSize >= 0L)
        assertEquals(cipherSize, updatedRecord.remoteSize)
        val third = sync(f.engine)
        assertEquals(0, third.downloaded)
        assertEquals(0, third.errors)
        assertEquals(0, third.conflicts)
        assertEquals(cipherSize, f.store.state.syncedFiles.single().remoteSize)

        // Plain unencrypted unknown listing size may use known plaintext bytes.
        val g = EngineFixture()
        g.tree()
        val plainRule = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(plainRule))
        g.remote.addFile("sync/plain.txt", "abc".toByteArray())
        g.remote.listedSizes["sync/plain.txt"] = -1L
        assertEquals(1, sync(g.engine).downloaded)
        val plainDiag = g.store.state.transferDiagnostics.single()
        assertEquals(3L, plainDiag.localBytes)
        assertEquals(3L, plainDiag.wireBytes)
        assertFalse(plainDiag.encrypted)
        val plainRun = g.store.state.runMetrics.single()
        assertEquals(3L, plainRun.bytesDownloaded)
        assertEquals(3L, plainRun.wireBytesDownloaded)
        assertEquals(3L, g.store.state.syncedFiles.single().remoteSize)
    }

    @Test
    fun cancellationAndExceptionPreserveNonZeroDeletedExpiredAndQuotaBlockedCounts() {
        for (cancel in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY,
                remotePath = "sync",
                deleteAfterDays = 1,
                allowMassDeletes = true,
            )
            val expiredBytes = "old".toByteArray()
            val expiredLocal = f.fs.addFile(root, "old.txt", expiredBytes, modified = 400L)
            f.remote.addFile("sync/old.txt", expiredBytes, modified = 400L)
            f.remote.etags["sync/old.txt"] = "\"etag-old\""
            val oldRecord = f.record(
                rule,
                expiredLocal,
                relativePath = "old.txt",
                syncedAt = f.now - 5L * 24L * 60L * 60L * 1000L,
                remoteSize = 3L,
                localSize = 3L,
                localModified = 400L,
                remoteModified = 400L,
                remoteEtag = "\"etag-old\"",
            )
            f.fs.addFile(root, "new.txt", "new".toByteArray(), modified = 500L)
            f.setState(listOf(rule), listOf(oldRecord))
            f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 1L, usedBytes = 100L)
            f.store.updateSyncedIfRuleError = if (cancel) {
                CancellationException("cancelled during merge")
            } else {
                java.io.IOException("merge failed")
            }
            val summary = if (cancel) {
                var thrown = false
                try {
                    sync(f.engine)
                } catch (_: CancellationException) {
                    thrown = true
                }
                assertTrue("cancellation must propagate", thrown)
                null
            } else {
                sync(f.engine)
            }
            val metric = f.store.state.runMetrics.single()
            assertEquals(1, metric.deletedExpired)
            assertEquals(1, metric.quotaBlocked)
            assertEquals(0, metric.uploaded)
            assertEquals(0, metric.downloaded)
            assertEquals(1, f.store.state.transferDiagnostics.size)
            assertEquals(
                TransferErrorClass.QUOTA_BLOCKED,
                f.store.state.transferDiagnostics.single().errorClass,
            )
            if (cancel) {
                assertEquals(SyncMetrics.Outcome.CANCELLED, metric.outcome)
                assertTrue(metric.cancelled)
                assertEquals(1, metric.errors)
            } else {
                assertEquals(SyncMetrics.Outcome.ERROR, metric.outcome)
                assertFalse(metric.cancelled)
                assertEquals(2, metric.errors)
                assertEquals(2, summary!!.errors)
                assertEquals(1, summary.deletedExpired)
                assertEquals(1, summary.quotaBlockedUploads)
            }
        }
    }

    @Test
    fun workerDeferredObservabilityRecordsAndCoalescesRepeatedGateRetries() = runBlocking {
        val f = EngineFixture()
        val ruleA = f.rule(id = "r1", name = "Rule 1")
        val ruleB = f.rule(id = "r2", name = "Rule 2")
        val blocked = listOf(
            ruleA to RuleConditions.Status.NETWORK,
            ruleB to RuleConditions.Status.BATTERY,
        )
        SyncWorker.recordDeferredObservability(f.store, blocked, nowMs = 100L)
        SyncWorker.recordDeferredObservability(f.store, blocked, nowMs = 200L)
        val metrics = f.store.state.runMetrics
        assertEquals(2, metrics.size)
        assertEquals(setOf("r1", "r2"), metrics.map { it.ruleId }.toSet())
        assertTrue(metrics.all { it.outcome == SyncMetrics.Outcome.DEFERRED })
        assertTrue(metrics.all { it.timestampEpochMs == 200L })
        assertEquals("NETWORK", metrics.single { it.ruleId == "r1" }.deferredReason)
        assertEquals("BATTERY", metrics.single { it.ruleId == "r2" }.deferredReason)
        assertTrue(f.store.state.transferDiagnostics.isEmpty())

        SyncWorker.recordDeferredObservability(
            f.store,
            listOf(ruleA to RuleConditions.Status.THERMAL),
            nowMs = 300L,
        )
        assertEquals(3, f.store.state.runMetrics.size)
        assertEquals(
            1,
            f.store.state.runMetrics.count {
                it.ruleId == "r1" && it.deferredReason == "THERMAL"
            },
        )
    }
}
