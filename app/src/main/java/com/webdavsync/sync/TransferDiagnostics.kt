package com.webdavsync.sync

import com.webdavsync.data.TransferDiagnosticEntry
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Transfer directions used by [TransferDiagnosticEntry]. */
object TransferDirection {
    const val UPLOAD = "UPLOAD"
    const val DOWNLOAD = "DOWNLOAD"
    const val DELETE = "DELETE"
    const val CONFLICT = "CONFLICT"
    const val UNKNOWN = "UNKNOWN"

    val ALLOWED: Set<String> = setOf(UPLOAD, DOWNLOAD, DELETE, CONFLICT, UNKNOWN)
}

/** Transfer outcomes used by [TransferDiagnosticEntry]. */
object TransferOutcome {
    const val SUCCESS = "SUCCESS"
    const val FAILURE = "FAILURE"
    const val CONFLICT = "CONFLICT"
    const val UNKNOWN = "UNKNOWN"

    val ALLOWED: Set<String> = setOf(SUCCESS, FAILURE, CONFLICT, UNKNOWN)
}

/**
 * Stable XFER-09 transfer error categories. Stored as strings for
 * forward-compatible serialization (unknown persisted values are rendered
 * conservatively by [TransferDiagnostics.errorLabel]).
 */
object TransferErrorClass {
    const val AUTH = "AUTH"
    const val FORBIDDEN = "FORBIDDEN"
    const val NOT_FOUND = "NOT_FOUND"
    const val CONFLICT = "CONFLICT"
    const val PRECONDITION_FAILED = "PRECONDITION_FAILED"
    const val TOO_LARGE = "TOO_LARGE"
    const val LOCKED = "LOCKED"
    const val FAILED_DEPENDENCY = "FAILED_DEPENDENCY"
    const val RATE_LIMITED = "RATE_LIMITED"
    const val QUOTA_BLOCKED = "QUOTA_BLOCKED"
    const val SERVER_ERROR = "SERVER_ERROR"
    const val TIMEOUT = "TIMEOUT"
    const val NETWORK = "NETWORK"
    const val TLS = "TLS"
    const val CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH"
    const val SAFETY_BLOCKED = "SAFETY_BLOCKED"
    const val CANCELLED = "CANCELLED"
    const val PROTOCOL = "PROTOCOL"
    const val CLIENT_ERROR = "CLIENT_ERROR"
    const val IO = "IO"
    const val UNKNOWN = "UNKNOWN"

    val ALLOWED: Set<String> = setOf(
        AUTH, FORBIDDEN, NOT_FOUND, CONFLICT, PRECONDITION_FAILED, TOO_LARGE, LOCKED,
        FAILED_DEPENDENCY, RATE_LIMITED, QUOTA_BLOCKED, SERVER_ERROR, TIMEOUT, NETWORK, TLS,
        CHECKSUM_MISMATCH, SAFETY_BLOCKED, CANCELLED, PROTOCOL, CLIENT_ERROR, IO, UNKNOWN,
    )
}

/** Aggregated per-run diagnostic totals (including entries dropped by the per-run cap). */
data class TransferDiagnosticsTotals(
    /** Total diagnostic entries recorded (before per-run cap eviction). */
    val recorded: Int = 0,
    val retries: Int = 0,
    val uploadBytesLocal: Long = 0L,
    val uploadBytesWire: Long = 0L,
    val downloadBytesLocal: Long = 0L,
    val downloadBytesWire: Long = 0L,
)

/**
 * Bounded deterministic collector for one rule run. Keeps at most
 * [maxEntries] newest entries (default [TransferDiagnostics.MAX_ENTRIES_PER_RUN])
 * and separately accumulates totals over every recorded transfer so large runs
 * still have accurate metrics + an omitted count. Pure JVM-testable.
 *
 * ARCH-03 Slice B1: all operations are synchronized and entries are ordered by
 * an explicit [record] sequence (defaulting to the monotonic arrival counter,
 * ties broken by arrival order) rather than wall-clock timestamps, so
 * concurrent recording can never corrupt the deque and explicit sequences
 * produce deterministic bounded snapshots. Sequential insertion order is
 * unchanged. Note: [record] re-sorts the retained list on each call; this is
 * intentional and bounded because the list is capped at `maxEntries`
 * (default [TransferDiagnostics.MAX_ENTRIES_PER_RUN] = 50), so worst-case
 * work is O(cap log cap) per record and deterministic under explicit or
 * out-of-order sequences.
 */
class TransferDiagnosticsCollector(
    private val maxEntries: Int = TransferDiagnostics.MAX_ENTRIES_PER_RUN,
) {
    private data class SequencedEntry(
        val sequence: Long,
        val arrival: Long,
        val entry: TransferDiagnosticEntry,
    )

    private val lock = Any()
    private val entries = ArrayList<SequencedEntry>()
    private var nextSequence = 0L
    private var arrivalCounter = 0L
    private var recorded = 0
    private var omitted = 0
    private var retries = 0
    private var uploadBytesLocal = 0L
    private var uploadBytesWire = 0L
    private var downloadBytesLocal = 0L
    private var downloadBytesWire = 0L

    /**
     * Records [entry] with an optional explicit deterministic [sequence]
     * (null uses the next monotonic arrival sequence). The per-run cap evicts
     * the oldest sorted entries and counts them in [omittedCount]; totals
     * always include evicted entries.
     */
    fun record(entry: TransferDiagnosticEntry, sequence: Long? = null) {
        synchronized(lock) {
            val seq = sequence ?: nextSequence
            nextSequence = when {
                sequence == null -> saturatingAddLong(nextSequence, 1L)
                sequence >= nextSequence -> saturatingAddLong(sequence, 1L)
                else -> nextSequence
            }
            arrivalCounter = saturatingAddLong(arrivalCounter, 1L)
            recorded = saturatingAddInt(recorded, 1)
            retries = saturatingAddInt(retries, entry.retries.coerceAtLeast(0))
            if (entry.outcome == TransferOutcome.SUCCESS) {
                val local = entry.localBytes.takeIf { it >= 0L } ?: 0L
                val wire = entry.wireBytes.takeIf { it >= 0L } ?: 0L
                when (entry.direction) {
                    TransferDirection.UPLOAD -> {
                        uploadBytesLocal = saturatingAddLong(uploadBytesLocal, local)
                        uploadBytesWire = saturatingAddLong(uploadBytesWire, wire)
                    }
                    TransferDirection.DOWNLOAD -> {
                        downloadBytesLocal = saturatingAddLong(downloadBytesLocal, local)
                        downloadBytesWire = saturatingAddLong(downloadBytesWire, wire)
                    }
                }
            }
            val cap = maxEntries.coerceAtLeast(1)
            entries.add(
                SequencedEntry(
                    sequence = seq,
                    arrival = arrivalCounter,
                    entry = entry,
                ),
            )
            entries.sortWith(
                compareBy<SequencedEntry> { it.sequence }.thenBy { it.arrival },
            )
            while (entries.size > cap) {
                entries.removeAt(0)
                omitted = saturatingAddInt(omitted, 1)
            }
        }
    }

    /** Bounded recent entries (oldest-to-newest) for persistence/debug export. */
    fun snapshot(): List<TransferDiagnosticEntry> = synchronized(lock) {
        entries.map { it.entry }
    }

    /** Alias for [snapshot] matching diagnostics terminology. */
    fun entries(): List<TransferDiagnosticEntry> = snapshot()

    /** Number of entries evicted by the per-run cap. */
    fun omittedCount(): Int = synchronized(lock) { omitted }

    fun totals(): TransferDiagnosticsTotals = synchronized(lock) {
        TransferDiagnosticsTotals(
            recorded = recorded,
            retries = retries,
            uploadBytesLocal = uploadBytesLocal,
            uploadBytesWire = uploadBytesWire,
            downloadBytesLocal = downloadBytesLocal,
            downloadBytesWire = downloadBytesWire,
        )
    }

    /** Deterministic single-line summary over the current bounded snapshot. */
    fun summary(): String = TransferDiagnostics.formatSummary(snapshot())
}

/**
 * Pure XFER-09 classification and formatting helpers. No Android imports and
 * no telemetry/network access; safe error labels never include raw server
 * response bodies, URLs, paths outside the logical relative path, or exception
 * messages that could embed credentials.
 */
object TransferDiagnostics {

    /** Cap on individual diagnostic entries retained per rule run. */
    const val MAX_ENTRIES_PER_RUN: Int = 50

    data class ErrorInfo(
        val errorClass: String,
        val statusCode: Int? = null,
    )

    /**
     * Maps an exception to a stable [TransferErrorClass] plus HTTP status when
     * known. Inspects a bounded cause chain but returns only derived categories
     * (never the exception message).
     */
    fun classify(throwable: Throwable): ErrorInfo {
        var current: Throwable? = throwable
        var depth = 0
        var fallbackClass: String? = null
        while (current != null && depth < 6) {
            val e = current
            if (e is HttpStatusException) {
                return ErrorInfo(classifyStatus(e.code), e.code)
            }
            if (e is CancellationException) {
                return ErrorInfo(TransferErrorClass.CANCELLED)
            }
            if (e is SocketTimeoutException) {
                return ErrorInfo(TransferErrorClass.TIMEOUT)
            }
            if (e is SSLException) {
                return ErrorInfo(TransferErrorClass.TLS)
            }
            if (e is UnknownHostException || e is ConnectException || e is NoRouteToHostException) {
                return ErrorInfo(TransferErrorClass.NETWORK)
            }
            if (e is InvalidResponseException) {
                return ErrorInfo(TransferErrorClass.PROTOCOL)
            }
            val message = e.message?.lowercase() ?: ""
            if (message.contains("checksum mismatch") ||
                message.contains("checksum verification failed") ||
                message.contains("checksum could not be verified")
            ) {
                return ErrorInfo(TransferErrorClass.CHECKSUM_MISMATCH)
            }
            if (message.contains("partial failure (207)") || message.contains("not a webdav multistatus")) {
                return ErrorInfo(TransferErrorClass.PROTOCOL)
            }
            if (message.contains("remote file changed since listing") ||
                message.contains("precondition failed")
            ) {
                return ErrorInfo(TransferErrorClass.PRECONDITION_FAILED)
            }
            if (e is IOException) {
                if (fallbackClass == null) fallbackClass = TransferErrorClass.IO
                current = e.cause
                depth++
                continue
            }
            current = e.cause
            depth++
        }
        return ErrorInfo(fallbackClass ?: TransferErrorClass.UNKNOWN)
    }

    /** Maps an HTTP status code to a stable error category. */
    fun classifyStatus(code: Int): String = when (code) {
        401, 407 -> TransferErrorClass.AUTH
        403 -> TransferErrorClass.FORBIDDEN
        404 -> TransferErrorClass.NOT_FOUND
        408 -> TransferErrorClass.TIMEOUT
        409 -> TransferErrorClass.CONFLICT
        412 -> TransferErrorClass.PRECONDITION_FAILED
        413 -> TransferErrorClass.TOO_LARGE
        423 -> TransferErrorClass.LOCKED
        424 -> TransferErrorClass.FAILED_DEPENDENCY
        429 -> TransferErrorClass.RATE_LIMITED
        507 -> TransferErrorClass.QUOTA_BLOCKED
        in 500..599 -> TransferErrorClass.SERVER_ERROR
        in 400..499 -> TransferErrorClass.CLIENT_ERROR
        else -> TransferErrorClass.UNKNOWN
    }

    /** Safe human-readable label for an error class/status; null when no error. */
    fun errorLabel(errorClass: String?, statusCode: Int?): String? {
        if (errorClass.isNullOrBlank()) return statusCode?.let { "HTTP $it" }
        val base = when (errorClass) {
            TransferErrorClass.AUTH ->
                if (statusCode == 407) "Proxy authentication failed" else "Authentication failed"
            TransferErrorClass.FORBIDDEN -> "Forbidden"
            TransferErrorClass.NOT_FOUND -> "Not found"
            TransferErrorClass.CONFLICT -> "Conflict"
            TransferErrorClass.PRECONDITION_FAILED -> "Remote changed (precondition failed)"
            TransferErrorClass.TOO_LARGE -> "Upload too large"
            TransferErrorClass.LOCKED -> "Locked"
            TransferErrorClass.FAILED_DEPENDENCY -> "Failed dependency"
            TransferErrorClass.RATE_LIMITED -> "Rate limited"
            TransferErrorClass.QUOTA_BLOCKED ->
                if (statusCode == 507) "Server storage quota exceeded" else "Upload blocked by quota"
            TransferErrorClass.SERVER_ERROR -> when (statusCode) {
                502 -> "Bad gateway"
                503 -> "Server unavailable"
                504 -> "Gateway timeout"
                else -> "Server error"
            }
            TransferErrorClass.TIMEOUT -> "Timed out"
            TransferErrorClass.NETWORK -> "Network error"
            TransferErrorClass.TLS -> "TLS error"
            TransferErrorClass.CHECKSUM_MISMATCH -> "Checksum mismatch"
            TransferErrorClass.SAFETY_BLOCKED -> "Blocked by safety brake"
            TransferErrorClass.CANCELLED -> "Cancelled"
            TransferErrorClass.PROTOCOL -> "Protocol error"
            TransferErrorClass.CLIENT_ERROR -> "Request rejected"
            TransferErrorClass.IO -> "I/O error"
            TransferErrorClass.UNKNOWN -> "Unknown error"
            else -> "Unknown error"
        }
        return if (statusCode != null) "$base ($statusCode)" else base
    }

    /** Deterministic single-line summary for a diagnostic entry (pure, no redaction). */
    fun formatEntry(rawEntry: TransferDiagnosticEntry): String {
        val entry = SyncMetrics.normalizeDiagnostic(rawEntry)
        return buildString {
            append(entry.direction.ifBlank { "TRANSFER" })
            if (entry.relativePath.isNotBlank()) {
                append(' ')
                append(entry.relativePath)
            }
            append(" — ")
            append(
                when (entry.outcome) {
                    TransferOutcome.SUCCESS -> "success"
                    TransferOutcome.FAILURE -> "failed"
                    TransferOutcome.CONFLICT -> "conflict"
                    else -> "outcome unknown"
                },
            )
            errorLabel(entry.errorClass, entry.statusCode)?.let { append(" (").append(it).append(')') }
            if (entry.localBytes >= 0L) {
                append(" · ").append(SyncMetrics.formatBytes(entry.localBytes))
            }
            if (entry.wireBytes >= 0L && entry.wireBytes != entry.localBytes) {
                append(" wire ").append(SyncMetrics.formatBytes(entry.wireBytes))
            }
            append(" · ").append(SyncMetrics.formatDuration(entry.durationMs))
            val attempts = entry.attempts.coerceAtLeast(1)
            append(" · ").append(if (attempts == 1) "1 attempt" else "$attempts attempts")
            if (entry.retries > 0) append(" (").append(entry.retries).append(" retries)")
            if (entry.checksumVerified) append(" · checksum verified")
            if (entry.quotaBlocked) append(" · quota blocked")
            if (entry.resumeUsed) append(" · resumed")
            if (entry.ambiguousUpload) append(" · ambiguous PUT")
            if (entry.ambiguousRecovery) append(" · recovered")
            if (entry.encrypted) append(" · encrypted")
        }
    }

    /** Deterministic compact summary line for a list of diagnostics (bounded input expected). */
    fun formatSummary(rawEntries: List<TransferDiagnosticEntry>): String {
        if (rawEntries.isEmpty()) return "No transfer diagnostics recorded."
        val entries = rawEntries.map(SyncMetrics::normalizeDiagnostic)
        val uploads = entries.count { it.direction == TransferDirection.UPLOAD && it.outcome == TransferOutcome.SUCCESS }
        val downloads = entries.count { it.direction == TransferDirection.DOWNLOAD && it.outcome == TransferOutcome.SUCCESS }
        val failures = entries.count { it.outcome == TransferOutcome.FAILURE }
        val conflicts = entries.count { it.outcome == TransferOutcome.CONFLICT }
        val retries = entries.sumOf { it.retries.coerceAtLeast(0).toLong() }
        val checksumVerified = entries.count { it.checksumVerified }
        return buildString {
            append("$uploads uploaded, $downloads downloaded")
            if (conflicts > 0) append(", $conflicts conflicts")
            if (failures > 0) append(", $failures failed")
            if (retries > 0) append(", $retries retries")
            if (checksumVerified > 0) append(", $checksumVerified checksum verified")
        }
    }
}

private fun saturatingAddInt(a: Int, b: Int): Int {
    if (b <= 0) return a
    return if (a > Int.MAX_VALUE - b) Int.MAX_VALUE else a + b
}

private fun saturatingAddLong(a: Long, b: Long): Long {
    if (b <= 0L) return a
    return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
