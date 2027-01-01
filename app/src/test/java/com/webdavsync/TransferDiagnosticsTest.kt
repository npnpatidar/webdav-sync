package com.webdavsync

import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.InvalidResponseException
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.TransferDiagnostics
import com.webdavsync.sync.TransferDiagnosticsCollector
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferErrorClass
import com.webdavsync.sync.TransferOutcome
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class TransferDiagnosticsTest {

    @Test
    fun classifyMapsHttpStatusesToStableCategoriesAndCodes() {
        val cases = listOf(
            401 to TransferErrorClass.AUTH,
            407 to TransferErrorClass.AUTH,
            403 to TransferErrorClass.FORBIDDEN,
            404 to TransferErrorClass.NOT_FOUND,
            408 to TransferErrorClass.TIMEOUT,
            409 to TransferErrorClass.CONFLICT,
            412 to TransferErrorClass.PRECONDITION_FAILED,
            413 to TransferErrorClass.TOO_LARGE,
            423 to TransferErrorClass.LOCKED,
            424 to TransferErrorClass.FAILED_DEPENDENCY,
            429 to TransferErrorClass.RATE_LIMITED,
            507 to TransferErrorClass.QUOTA_BLOCKED,
            400 to TransferErrorClass.CLIENT_ERROR,
            500 to TransferErrorClass.SERVER_ERROR,
            502 to TransferErrorClass.SERVER_ERROR,
            503 to TransferErrorClass.SERVER_ERROR,
            504 to TransferErrorClass.SERVER_ERROR,
            599 to TransferErrorClass.SERVER_ERROR,
            302 to TransferErrorClass.UNKNOWN,
        )
        for ((code, expected) in cases) {
            val info = TransferDiagnostics.classify(HttpStatusException(code, "secret-body"))
            assertEquals("status $code", expected, info.errorClass)
            assertEquals(code, info.statusCode)
        }
    }

    @Test
    fun classifyMapsNetworkTlsProtocolCancellationAndChecksumErrors() {
        assertEquals(
            TransferErrorClass.TIMEOUT,
            TransferDiagnostics.classify(SocketTimeoutException("timeout")).errorClass,
        )
        assertEquals(
            TransferErrorClass.TLS,
            TransferDiagnostics.classify(SSLHandshakeException("bad cert")).errorClass,
        )
        assertEquals(
            TransferErrorClass.NETWORK,
            TransferDiagnostics.classify(UnknownHostException("secret-host")).errorClass,
        )
        assertEquals(
            TransferErrorClass.NETWORK,
            TransferDiagnostics.classify(ConnectException("refused")).errorClass,
        )
        assertEquals(
            TransferErrorClass.PROTOCOL,
            TransferDiagnostics.classify(InvalidResponseException("malformed")).errorClass,
        )
        assertEquals(
            TransferErrorClass.CHECKSUM_MISMATCH,
            TransferDiagnostics.classify(IOException("download checksum mismatch for secret.bin")).errorClass,
        )
        assertEquals(
            TransferErrorClass.CHECKSUM_MISMATCH,
            TransferDiagnostics.classify(IOException("upload checksum could not be verified")).errorClass,
        )
        assertEquals(
            TransferErrorClass.CANCELLED,
            TransferDiagnostics.classify(CancellationException("cancelled")).errorClass,
        )
        assertEquals(
            TransferErrorClass.IO,
            TransferDiagnostics.classify(IOException("local file failed")).errorClass,
        )
        assertEquals(
            TransferErrorClass.UNKNOWN,
            TransferDiagnostics.classify(IllegalStateException("boom")).errorClass,
        )
        // Cause chain is inspected without copying secret prose into the result.
        val wrapped = IOException("outer", HttpStatusException(429, "token=secret"))
        val info = TransferDiagnostics.classify(wrapped)
        assertEquals(TransferErrorClass.RATE_LIMITED, info.errorClass)
        assertEquals(429, info.statusCode)
    }

    @Test
    fun errorLabelsAreSafeAndHumanReadable() {
        assertEquals("Authentication failed", TransferDiagnostics.errorLabel(TransferErrorClass.AUTH, null))
        assertEquals(
            "Proxy authentication failed (407)",
            TransferDiagnostics.errorLabel(TransferErrorClass.AUTH, 407),
        )
        assertEquals(
            "Upload too large (413)",
            TransferDiagnostics.errorLabel(TransferErrorClass.TOO_LARGE, 413),
        )
        assertEquals(
            "Server storage quota exceeded (507)",
            TransferDiagnostics.errorLabel(TransferErrorClass.QUOTA_BLOCKED, 507),
        )
        assertEquals(
            "Upload blocked by quota",
            TransferDiagnostics.errorLabel(TransferErrorClass.QUOTA_BLOCKED, null),
        )
        assertEquals("Locked (423)", TransferDiagnostics.errorLabel(TransferErrorClass.LOCKED, 423))
        assertEquals("Rate limited (429)", TransferDiagnostics.errorLabel(TransferErrorClass.RATE_LIMITED, 429))
        assertEquals("Bad gateway (502)", TransferDiagnostics.errorLabel(TransferErrorClass.SERVER_ERROR, 502))
        assertEquals("Server unavailable (503)", TransferDiagnostics.errorLabel(TransferErrorClass.SERVER_ERROR, 503))
        assertEquals("Gateway timeout (504)", TransferDiagnostics.errorLabel(TransferErrorClass.SERVER_ERROR, 504))
        assertEquals("Checksum mismatch", TransferDiagnostics.errorLabel(TransferErrorClass.CHECKSUM_MISMATCH, null))
        assertEquals("HTTP 418", TransferDiagnostics.errorLabel(null, 418))
        assertNull(TransferDiagnostics.errorLabel(null, null))
        // Arbitrary/corrupt persisted prose never leaks into labels.
        val secretLabel = TransferDiagnostics.errorLabel("CUSTOM_SECRET_CLASS_name=secret", null)
        assertEquals("Unknown error", secretLabel)
        assertEquals("Unknown error (500)", TransferDiagnostics.errorLabel("secret-prose", 500))
    }

    @Test
    fun formatEntryIsDeterministicAndIncludesKnownFields() {
        val entry = TransferDiagnosticEntry(
            timestampEpochMs = 1000L,
            ruleId = "r1",
            relativePath = "docs/a.pdf",
            direction = TransferDirection.UPLOAD,
            localBytes = 2048L,
            wireBytes = 4096L,
            durationMs = 1500L,
            attempts = 3,
            retries = 2,
            outcome = TransferOutcome.SUCCESS,
            checksumVerified = true,
            resumeUsed = true,
            ambiguousRecovery = true,
            encrypted = true,
        )
        val line = TransferDiagnostics.formatEntry(entry)
        assertEquals(
            "UPLOAD docs/a.pdf — success · 2.0 KiB wire 4.0 KiB · 1.5 s · 3 attempts (2 retries) · " +
                "checksum verified · resumed · recovered · encrypted",
            line,
        )
        assertEquals(line, TransferDiagnostics.formatEntry(entry.copy()))

        val failed = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            relativePath = "x.bin",
            direction = TransferDirection.DOWNLOAD,
            localBytes = -1L,
            wireBytes = -1L,
            durationMs = 5L,
            attempts = 1,
            retries = 0,
            outcome = TransferOutcome.FAILURE,
            errorClass = TransferErrorClass.QUOTA_BLOCKED,
            statusCode = 507,
            quotaBlocked = true,
            ambiguousUpload = true,
        )
        val failedLine = TransferDiagnostics.formatEntry(failed)
        assertTrue(failedLine.contains("failed (Server storage quota exceeded (507))"))
        assertTrue(failedLine.contains("1 attempt"))
        assertTrue(failedLine.contains("quota blocked"))
        assertTrue(failedLine.contains("ambiguous PUT"))
        assertFalse(failedLine.contains("checksum verified"))

        val conflict = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            relativePath = "",
            direction = TransferDirection.CONFLICT,
            durationMs = 0L,
            attempts = 1,
            outcome = TransferOutcome.CONFLICT,
        )
        assertEquals("CONFLICT — conflict · 0 ms · 1 attempt", TransferDiagnostics.formatEntry(conflict))
    }

    @Test
    fun formatSummaryCountsBoundedEntries() {
        val entries = listOf(
            TransferDiagnosticEntry(1L, relativePath = "a", direction = TransferDirection.UPLOAD, outcome = TransferOutcome.SUCCESS, checksumVerified = true),
            TransferDiagnosticEntry(2L, relativePath = "b", direction = TransferDirection.UPLOAD, outcome = TransferOutcome.SUCCESS),
            TransferDiagnosticEntry(3L, relativePath = "c", direction = TransferDirection.DOWNLOAD, outcome = TransferOutcome.SUCCESS),
            TransferDiagnosticEntry(4L, relativePath = "d", direction = TransferDirection.DOWNLOAD, outcome = TransferOutcome.FAILURE, retries = 2, attempts = 3),
            TransferDiagnosticEntry(5L, relativePath = "e", direction = TransferDirection.CONFLICT, outcome = TransferOutcome.CONFLICT),
        )
        assertEquals(
            "2 uploaded, 1 downloaded, 1 conflicts, 1 failed, 2 retries, 1 checksum verified",
            TransferDiagnostics.formatSummary(entries),
        )
        assertEquals("No transfer diagnostics recorded.", TransferDiagnostics.formatSummary(emptyList()))
    }

    @Test
    fun collectorCapsEntriesButKeepsAccurateTotalsAndOmittedCount() {
        val collector = TransferDiagnosticsCollector(maxEntries = 2)
        collector.record(
            TransferDiagnosticEntry(
                timestampEpochMs = 1L,
                relativePath = "one",
                direction = TransferDirection.UPLOAD,
                localBytes = 100L,
                wireBytes = 150L,
                outcome = TransferOutcome.SUCCESS,
                retries = 1,
                attempts = 2,
            ),
        )
        collector.record(
            TransferDiagnosticEntry(
                timestampEpochMs = 2L,
                relativePath = "two",
                direction = TransferDirection.DOWNLOAD,
                localBytes = 50L,
                wireBytes = 70L,
                outcome = TransferOutcome.SUCCESS,
            ),
        )
        collector.record(
            TransferDiagnosticEntry(
                timestampEpochMs = 3L,
                relativePath = "three",
                direction = TransferDirection.UPLOAD,
                localBytes = 10L,
                wireBytes = 10L,
                outcome = TransferOutcome.FAILURE,
                retries = 2,
                attempts = 3,
                errorClass = TransferErrorClass.NETWORK,
            ),
        )
        assertEquals(listOf("two", "three"), collector.snapshot().map { it.relativePath })
        assertEquals(1, collector.omittedCount())
        val totals = collector.totals()
        assertEquals(3, totals.recorded)
        assertEquals(3, totals.retries)
        // Failed entry bytes are not counted as transferred.
        assertEquals(100L, totals.uploadBytesLocal)
        assertEquals(150L, totals.uploadBytesWire)
        assertEquals(50L, totals.downloadBytesLocal)
        assertEquals(70L, totals.downloadBytesWire)
    }

    @Test
    fun collectorSaturatesTotalsAndHandlesZeroCapSafely() {
        val collector = TransferDiagnosticsCollector(maxEntries = 0)
        collector.record(
            TransferDiagnosticEntry(
                1L,
                relativePath = "a",
                direction = TransferDirection.UPLOAD,
                localBytes = Long.MAX_VALUE,
                wireBytes = Long.MAX_VALUE,
                outcome = TransferOutcome.SUCCESS,
                retries = Int.MAX_VALUE - 1,
            ),
        )
        collector.record(
            TransferDiagnosticEntry(
                2L,
                relativePath = "b",
                direction = TransferDirection.UPLOAD,
                localBytes = Long.MAX_VALUE,
                wireBytes = Long.MAX_VALUE,
                outcome = TransferOutcome.SUCCESS,
                retries = Int.MAX_VALUE - 1,
            ),
        )
        val totals = collector.totals()
        assertEquals(Long.MAX_VALUE, totals.uploadBytesLocal)
        assertEquals(Long.MAX_VALUE, totals.uploadBytesWire)
        assertEquals(Int.MAX_VALUE, totals.retries)
        assertEquals(1, collector.snapshot().size)
        assertEquals("b", collector.snapshot().single().relativePath)
        assertEquals(1, collector.omittedCount())
        // Negative unknown sizes never reduce/overflow totals.
        val unknown = TransferDiagnosticsCollector()
        unknown.record(
            TransferDiagnosticEntry(
                1L,
                relativePath = "u",
                direction = TransferDirection.DOWNLOAD,
                localBytes = -1L,
                wireBytes = -1L,
                outcome = TransferOutcome.SUCCESS,
            ),
        )
        assertEquals(0L, unknown.totals().downloadBytesLocal)
        assertEquals(0L, unknown.totals().downloadBytesWire)
    }

    @Test
    fun corruptEnumLikeDiagnosticFieldsNormalizeAndDisplaySafely() {
        val huge = "dir/" + "x".repeat(10_000) + " password=hunter2"
        val corrupt = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            ruleId = "r".repeat(10_000),
            relativePath = huge,
            direction = "SECRET_DIRECTION_PROSE",
            outcome = "SECRET_OUTCOME_PROSE",
            errorClass = "SECRET_ERROR_PROSE",
            localBytes = -5L,
            wireBytes = -7L,
        )
        val safe = SyncMetrics.normalizeDiagnostic(corrupt)
        assertEquals(TransferDirection.UNKNOWN, safe.direction)
        assertEquals(TransferOutcome.UNKNOWN, safe.outcome)
        assertEquals(TransferErrorClass.UNKNOWN, safe.errorClass)
        assertTrue(safe.relativePath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
        assertTrue(safe.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
        assertFalse(safe.relativePath.contains('\n'))
        val line = TransferDiagnostics.formatEntry(corrupt)
        assertFalse(line.contains("SECRET_DIRECTION_PROSE"))
        assertFalse(line.contains("SECRET_OUTCOME_PROSE"))
        assertFalse(line.contains("SECRET_ERROR_PROSE"))
        assertTrue(line.contains("Unknown error"))
        assertTrue(line.contains("outcome unknown"))
        assertTrue(line.length < 2_000)
        val summary = TransferDiagnostics.formatSummary(listOf(corrupt))
        assertTrue(summary.contains("0 uploaded, 0 downloaded"))
        assertFalse(summary.contains("SECRET"))
    }

    private fun diagnostic(path: String, retries: Int = 0): TransferDiagnosticEntry =
        TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            relativePath = path,
            direction = TransferDirection.UPLOAD,
            localBytes = 10L,
            wireBytes = 20L,
            outcome = TransferOutcome.SUCCESS,
            retries = retries,
        )

    @Test
    fun collectorExplicitSequencesAreDeterministicThreadSafeAndCapped() {
        val threads = 8
        val perThread = 50
        val total = threads * perThread
        val collector = TransferDiagnosticsCollector(maxEntries = total)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers = (0 until threads).map { t ->
            Thread {
                start.await()
                try {
                    for (j in 0 until perThread) {
                        val seq = j * threads + t
                        collector.record(
                            diagnostic("t$t-$j", retries = 1),
                            sequence = seq.toLong(),
                        )
                    }
                } catch (e: Throwable) {
                    failures += e
                } finally {
                    done.countDown()
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue("workers must finish", done.await(15, TimeUnit.SECONDS))
        workers.forEach { it.join(1_000L) }
        failures.firstOrNull()?.let { throw AssertionError("worker failed", it) }

        val snapshot = collector.snapshot()
        assertEquals(total, snapshot.size)
        assertEquals(
            (0 until total).map { seq -> "t${seq % threads}-${seq / threads}" },
            snapshot.map { it.relativePath },
        )
        val totals = collector.totals()
        assertEquals(total, totals.recorded)
        assertEquals(total, totals.retries)
        assertEquals(total * 10L, totals.uploadBytesLocal)
        assertEquals(total * 20L, totals.uploadBytesWire)
        assertEquals(0, collector.omittedCount())
        assertEquals(TransferDiagnostics.formatSummary(snapshot), collector.summary())
        assertEquals(snapshot, collector.entries())

        // Explicit ordering (not wall-clock timestamp) picks newest sequences
        // for the bounded snapshot and evicts the oldest deterministically.
        val bounded = TransferDiagnosticsCollector(maxEntries = 2)
        bounded.record(diagnostic("two"), sequence = 20L)
        bounded.record(diagnostic("zero"), sequence = 0L)
        bounded.record(diagnostic("one"), sequence = 10L)
        assertEquals(listOf("one", "two"), bounded.snapshot().map { it.relativePath })
        assertEquals(1, bounded.omittedCount())
        assertEquals(3, bounded.totals().recorded)
        // Equal explicit sequences preserve arrival order deterministically.
        val tie = TransferDiagnosticsCollector(maxEntries = 3)
        tie.record(diagnostic("first"), sequence = 5L)
        tie.record(diagnostic("second"), sequence = 5L)
        assertEquals(listOf("first", "second"), tie.snapshot().map { it.relativePath })
    }

    @Test
    fun collectorConcurrentDefaultRecordingKeepsTotalsAccurateAndDequeBounded() {
        val threads = 4
        val perThread = 50
        val total = threads * perThread
        val collector = TransferDiagnosticsCollector(maxEntries = 50)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers = (0 until threads).map { t ->
            Thread {
                start.await()
                try {
                    for (j in 0 until perThread) {
                        collector.record(diagnostic("c$t-$j", retries = 2))
                    }
                } catch (e: Throwable) {
                    failures += e
                } finally {
                    done.countDown()
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue("workers must finish", done.await(15, TimeUnit.SECONDS))
        workers.forEach { it.join(1_000L) }
        failures.firstOrNull()?.let { throw AssertionError("worker failed", it) }

        val totals = collector.totals()
        assertEquals(total, totals.recorded)
        assertEquals(total * 2, totals.retries)
        assertEquals(total * 10L, totals.uploadBytesLocal)
        assertEquals(total * 20L, totals.uploadBytesWire)
        assertEquals(50, collector.snapshot().size)
        assertEquals(total - 50, collector.omittedCount())
    }
}
