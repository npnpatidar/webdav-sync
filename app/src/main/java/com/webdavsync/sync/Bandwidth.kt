package com.webdavsync.sync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.Timeout
import okio.buffer
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream

/**
 * XFER-04 bandwidth limits: pure validation/resolution/formatting plus a
 * token-bucket byte rate limiter and streaming wrappers.
 *
 * Decisions:
 * - Units are KiB/s (1024 bytes/s); 0 means unlimited in both globals and
 *   overrides. Global/rule values are valid in 0..[MAX_LIMIT_KIBPS]
 *   (1_000_000 KiB/s ≈ 1 GiB/s).
 * - Unmetered/Wi-Fi uses `uploadLimitKiBps`/`downloadLimitKiBps`; metered/
 *   mobile uses `meteredUploadLimitKiBps`/`meteredDownloadLimitKiBps`.
 * - A rule override (non-null, including explicit 0 = unlimited) wins over the
 *   app-wide field for that profile; null inherits.
 * - Unknown network state is treated as metered conservatively (see
 *   [meteredFromCapabilities] / [meteredFromSnapshot]) so limited mobile
 *   profiles are used rather than accidentally bypassing caps.
 * - Limits pace file body bytes only (PUT upload streams / GET response
 *   bodies) and are shared across transfers within one rule run. Control
 *   requests are never throttled. Existing rule schedules decide when sync
 *   runs; there is no separate bandwidth schedule.
 * - The Wi-Fi/metered profile is sampled ONCE per rule run (at run start from
 *   the network snapshot/worker hint) and the resulting effective limits are
 *   passed unchanged to that run's client. A mid-run network handoff (e.g.
 *   Wi-Fi -> mobile) does not re-sample the profile until the next run.
 * - Cooperative pause/cancel releases throttling (bypasses remaining waits)
 *   so the in-flight PUT/GET finishes at full link speed to the next safe
 *   file boundary; it never aborts a PUT mid-body. This protects remote PUT
 *   integrity and keeps download temp/resume sidecars coherent. Residual
 *   limitation: the current file still transfers its remaining bytes at
 *   link speed (bounded by the network, not by the configured cap), and the
 *   engine stops before the next file; a resume/fresh run picks up the next
 *   rules. Hard cancellation (thread interrupt or the test-only cancelled
 *   predicate) aborts a wait promptly after refunding reserved debt.
 * - Limited fail-open limitation (unchanged, documented explicitly):
 *   corrupt persisted bandwidth values never fail sync. StateCodec drops
 *   corrupt/out-of-range rule overrides to null (inherit the app-wide value)
 *   and normalizes corrupt/out-of-range global values to 0 (unlimited) or
 *   MAX, so a damaged settings blob can effectively disable a cap until the
 *   user re-enters a valid limit. This is intentional fail-open availability,
 *   not a security boundary.
 */
object Bandwidth {
    const val BYTES_PER_KIB = 1024L
    const val MAX_LIMIT_KIBPS = 1_000_000
    const val MAX_LIMIT_BYTES_PER_SEC = MAX_LIMIT_KIBPS * BYTES_PER_KIB
    const val DEFAULT_MAX_BURST_BYTES = 64L * 1024L

    /** Returns null for a valid KiB/s value (0..MAX), else a user-safe error. */
    fun validateKiBps(value: Int): String? = when {
        value < 0 -> "Bandwidth limit must be 0 or more KiB/s (0 = unlimited)."
        value > MAX_LIMIT_KIBPS ->
            "Bandwidth limit must be at most $MAX_LIMIT_KIBPS KiB/s."
        else -> null
    }

    fun isValidKiBps(value: Int): Boolean = validateKiBps(value) == null

    /** Safe normalization for persisted/programmatic values (0..MAX). */
    fun normalizeKiBps(value: Int): Int = value.coerceIn(0, MAX_LIMIT_KIBPS)

    /** Converts a KiB/s value to bytes/sec, normalizing out-of-range values. */
    fun kiBpsToBytesPerSec(value: Int): Long =
        normalizeKiBps(value).toLong() * BYTES_PER_KIB

    /** Effective rate limits in bytes/second for one rule run. */
    data class EffectiveLimits(
        val uploadBytesPerSec: Long = 0L,
        val downloadBytesPerSec: Long = 0L,
    ) {
        val uploadLimited: Boolean get() = uploadBytesPerSec > 0L
        val downloadLimited: Boolean get() = downloadBytesPerSec > 0L
        val hasAnyLimit: Boolean get() = uploadLimited || downloadLimited
    }

    /**
     * Resolves effective limits for [rule] (null = settings only), [settings]
     * and the current network's metered state. Each profile independently
     * applies the rule override when non-null, otherwise the global field.
     * Corrupt persisted values were already normalized fail-open by StateCodec
     * (invalid rule override -> null/inherit, invalid global -> 0/unlimited or
     * MAX), so this function always returns non-negative safe rates.
     */
    fun resolve(
        rule: FolderRule?,
        settings: AppSettings,
        meteredNetwork: Boolean,
    ): EffectiveLimits {
        val uploadKiBps = if (meteredNetwork) {
            rule?.meteredUploadLimitKiBps ?: settings.meteredUploadLimitKiBps
        } else {
            rule?.uploadLimitKiBps ?: settings.uploadLimitKiBps
        }
        val downloadKiBps = if (meteredNetwork) {
            rule?.meteredDownloadLimitKiBps ?: settings.meteredDownloadLimitKiBps
        } else {
            rule?.downloadLimitKiBps ?: settings.downloadLimitKiBps
        }
        return EffectiveLimits(
            uploadBytesPerSec = kiBpsToBytesPerSec(uploadKiBps),
            downloadBytesPerSec = kiBpsToBytesPerSec(downloadKiBps),
        )
    }

    /**
     * Conservative mapping from a [RuleConditions.NetworkSnapshot]: metered
     * when either field reports metered or unmetered is false/unknown (mirrors
     * WIFI_ONLY's `unmetered && !metered` eligibility check).
     */
    fun meteredFromSnapshot(unmetered: Boolean, metered: Boolean): Boolean =
        metered || !unmetered

    /**
     * Conservative mapping from Android capabilities. Unknown/unavailable
     * network or missing NET_CAPABILITY_NOT_METERED is treated as metered so
     * mobile limits are applied (never silently unlimited on an unknown link).
     */
    fun meteredFromCapabilities(
        notMeteredCapabilityPresent: Boolean?,
        connected: Boolean = true,
    ): Boolean = !connected || notMeteredCapabilityPresent != true

    /** Human label for a KiB/s value: "Unlimited", "Inherit" or "N KiB/s". */
    fun formatKiBps(kibps: Int?): String = when {
        kibps == null -> "Inherit"
        kibps <= 0 -> "Unlimited"
        else -> "$kibps KiB/s"
    }

    /** One-line summary of a global/rule pair, e.g. "Upload 512 KiB/s (mobile 128 KiB/s) · ...". */
    fun summary(rule: FolderRule?, settings: AppSettings): String = summary(
        unmeteredUpload = rule?.uploadLimitKiBps ?: settings.uploadLimitKiBps,
        unmeteredDownload = rule?.downloadLimitKiBps ?: settings.downloadLimitKiBps,
        meteredUpload = rule?.meteredUploadLimitKiBps ?: settings.meteredUploadLimitKiBps,
        meteredDownload = rule?.meteredDownloadLimitKiBps ?: settings.meteredDownloadLimitKiBps,
    )

    fun summary(
        unmeteredUpload: Int,
        unmeteredDownload: Int,
        meteredUpload: Int,
        meteredDownload: Int,
    ): String = "Upload ${formatKiBps(unmeteredUpload)} (mobile ${formatKiBps(meteredUpload)}) · " +
        "Download ${formatKiBps(unmeteredDownload)} (mobile ${formatKiBps(meteredDownload)})"

    fun settingsSummary(settings: AppSettings): String = summary(null, settings)

    /** Effective summary for [rule] + [settings] (rule overrides applied). */
    fun ruleSummary(rule: FolderRule, settings: AppSettings): String = summary(rule, settings)

    /** Non-null when at least one profile has a limit (for compact cards/chips). */
    fun chipSummary(rule: FolderRule?, settings: AppSettings): String? {
        val unmeteredUpload = rule?.uploadLimitKiBps ?: settings.uploadLimitKiBps
        val unmeteredDownload = rule?.downloadLimitKiBps ?: settings.downloadLimitKiBps
        val meteredUpload = rule?.meteredUploadLimitKiBps ?: settings.meteredUploadLimitKiBps
        val meteredDownload = rule?.meteredDownloadLimitKiBps ?: settings.meteredDownloadLimitKiBps
        if (unmeteredUpload <= 0 && unmeteredDownload <= 0 &&
            meteredUpload <= 0 && meteredDownload <= 0
        ) {
            return null
        }
        return "Bandwidth: ${summary(rule, settings)}"
    }

    fun hasRuleOverrides(rule: FolderRule): Boolean =
        rule.uploadLimitKiBps != null ||
            rule.downloadLimitKiBps != null ||
            rule.meteredUploadLimitKiBps != null ||
            rule.meteredDownloadLimitKiBps != null
}

/**
 * Per-rule-run runtime controls wired into a [WebDavClient]'s shared bandwidth
 * limiters. Production supplies cooperative [released] (TransferControl pause/
 * cancel -> finish current file at full speed to the safe boundary) and hard
 * [cancelled] (cancelled worker coroutine; WebDavClient applies it as release
 * for uploads so PUT bodies never abort mid-write, and as a hard wait abort
 * for downloads whose temp/resume cleanup already handles partial bodies).
 * Tests can inject deterministic [clockNanos]/[sleepNanos]. The default has
 * no controls and real time so existing call sites behave unchanged.
 */
class BandwidthRuntime(
    val released: () -> Boolean = { false },
    val cancelled: () -> Boolean = { false },
    val clockNanos: () -> Long = { System.nanoTime() },
    val sleepNanos: (Long) -> Unit = BandwidthLimiter.DEFAULT_SLEEP_NANOS,
) {
    companion object {
        /** Shared inert default so data-class config equality stays stable. */
        val NONE: BandwidthRuntime = BandwidthRuntime()
    }
}

/**
 * Thread-safe token-bucket byte rate limiter.
 *
 * The bucket holds up to `min(rateBytesPerSecond, maxBurstBytes)` bytes
 * (default burst cap 64 KiB) of burst credit. [acquire] deducts the requested
 * bytes (going into bounded virtual debt for chunks larger than the bucket)
 * and sleeps only the time needed to repay the deficit; concurrent callers
 * reserve their own debt so aggregate throughput across streams is bounded by
 * [bytesPerSecond]. A rate of 0 disables throttling with no sleeps, and
 * callers that need zero allocation can pass a null limiter.
 *
 * Time and sleeping are injectable for deterministic JVM tests. Sleeps happen
 * in small chunks (<= [MAX_SLEEP_CHUNK_NANOS]) and are cancellation/interrupt
 * aware: an interrupted thread restores its interrupt flag and throws
 * [InterruptedIOException]; an injected cancellation predicate throws the same
 * before each chunk.
 */
class BandwidthLimiter(
    requestedBytesPerSecond: Long,
    maxBurstBytes: Long = Bandwidth.DEFAULT_MAX_BURST_BYTES,
    private val clockNanos: () -> Long = { System.nanoTime() },
    private val sleepNanos: (Long) -> Unit = DEFAULT_SLEEP_NANOS,
    /**
     * Hard cancellation: throws [InterruptedIOException] promptly (after
     * refunding the reserved debt for the aborted acquire). Used for tests
     * and non-cooperative stops; production cooperative pause/cancel uses
     * [released] instead so an in-flight PUT is never aborted mid-body.
     */
    private val cancelled: () -> Boolean = { false },
    /**
     * Cooperative throttle release (pause/cancel/system stop): stops waiting
     * and bypasses the remaining pacing without throwing. Checked before each
     * reserve and before every <=50 ms sleep slice. The current chunk's
     * unserved reservation debt is refunded before returning so a resumed
     * limiter is not left over-throttled.
     */
    private val released: () -> Boolean = { false },
) {
    val bytesPerSecond: Long = requestedBytesPerSecond.coerceAtLeast(0L)
    private val burstCapBytes: Long = maxBurstBytes.coerceAtLeast(1L)
    val burstBytes: Long = if (bytesPerSecond > 0L) {
        minOf(bytesPerSecond, burstCapBytes).coerceAtLeast(1L)
    } else {
        0L
    }
    private val creditCap: Long = saturatedMul(burstBytes, NANOS_PER_SECOND)
    private var credit: Long = creditCap
    private var lastNanos: Long = clockNanos()

    val isLimited: Boolean get() = bytesPerSecond > 0L

    /**
     * Reserves [bytes] and waits until their pacing time has elapsed.
     * No-op for unlimited limiters or non-positive byte counts. Returns
     * immediately when [released] is true (throttle bypass), and refunds all
     * reservations made by this call if a wait is cancelled/interrupted/
     * throws so a reused limiter never carries phantom debt.
     */
    fun acquire(bytes: Long) {
        if (!isLimited || bytes <= 0L) return
        // Cooperative release wins over pacing, but an explicit hard-cancel
        // predicate still aborts (cancelled checked before released in waits).
        if (released() && !cancelled()) return
        var remaining = bytes
        var reservedCost = 0L
        try {
            while (remaining > 0L) {
                if (released() && !cancelled()) return
                val chunk = minOf(remaining, MAX_ACQUIRE_CHUNK_BYTES)
                val waitNanos = reserveWaitNanos(chunk)
                reservedCost = saturatedAdd(
                    reservedCost,
                    saturatedMul(chunk, NANOS_PER_SECOND),
                )
                if (waitNanos > 0L) {
                    if (!sleepWait(waitNanos)) return
                }
                remaining -= chunk
            }
        } catch (t: Throwable) {
            // Aborted mid-acquire: undo the full reservation(s) from this
            // call. Elapsed time will still refill the bucket on the next
            // reserve (capped to one burst), so subsequent transfers are not
            // double-charged for bytes that were never handed to a delegate.
            refundReserved(reservedCost)
            throw t
        }
    }

    @Synchronized
    private fun refundReserved(cost: Long) {
        if (cost <= 0L) return
        credit = saturatedAdd(credit, cost).coerceAtMost(creditCap)
    }

    /** Refunds only the unserved wait portion of a released current chunk. */
    @Synchronized
    private fun refundPartialWait(remainingNanos: Long) {
        if (remainingNanos <= 0L || bytesPerSecond <= 0L) return
        val refund = saturatedMul(remainingNanos, bytesPerSecond)
        credit = saturatedAdd(credit, refund).coerceAtMost(creditCap)
    }

    @Synchronized
    private fun reserveWaitNanos(bytes: Long): Long {
        val now = clockNanos()
        val elapsed = if (now >= lastNanos) now - lastNanos else 0L
        lastNanos = if (now >= lastNanos) now else lastNanos
        if (elapsed > 0L) {
            val refill = saturatedMul(elapsed, bytesPerSecond)
            credit = saturatedAdd(credit, refill).coerceAtMost(creditCap)
        }
        val cost = saturatedMul(bytes, NANOS_PER_SECOND)
        credit = saturatedAdd(credit, -cost)
        if (credit >= 0L) return 0L
        val deficit = -credit
        val quotient = deficit / bytesPerSecond
        val remainder = deficit % bytesPerSecond
        return quotient + if (remainder > 0L) 1L else 0L
    }

    /**
     * Sleeps up to [totalNanos] in <=50 ms slices checking cancellation and
     * release each slice. Returns true when the full wait completed, false
     * when cooperation released the throttle (partial debt refunded).
     */
    private fun sleepWait(totalNanos: Long): Boolean {
        var remaining = totalNanos
        while (remaining > 0L) {
            if (cancelled()) {
                throw InterruptedIOException("Bandwidth limit wait cancelled")
            }
            if (released()) {
                refundPartialWait(remaining)
                return false
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Bandwidth limit wait interrupted")
            }
            val chunk = minOf(remaining, MAX_SLEEP_CHUNK_NANOS)
            try {
                sleepNanos(chunk)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Bandwidth limit wait interrupted").also { it.initCause(e) }
            }
            remaining -= chunk
        }
        return true
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val MAX_SLEEP_CHUNK_NANOS = 50_000_000L
        const val MAX_ACQUIRE_CHUNK_BYTES = 1_048_576L
        private const val MAX_DEBT_CREDIT = -(Long.MAX_VALUE / 2L)

        /** Default cancellation/interrupt-aware sleeper (sub-millisecond precision). */
        val DEFAULT_SLEEP_NANOS: (Long) -> Unit = { nanos ->
            val millis = nanos / 1_000_000L
            val remainder = (nanos % 1_000_000L).toInt()
            try {
                Thread.sleep(millis, remainder)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Bandwidth limit wait interrupted").also { it.initCause(e) }
            }
        }

        /**
         * Returns null for an unlimited/non-positive rate so callers can take
         * a zero-allocation fast path, else a configured limiter.
         */
        fun forRate(
            bytesPerSecond: Long,
            maxBurstBytes: Long = Bandwidth.DEFAULT_MAX_BURST_BYTES,
            clockNanos: () -> Long = { System.nanoTime() },
            sleepNanos: (Long) -> Unit = DEFAULT_SLEEP_NANOS,
            cancelled: () -> Boolean = { false },
            released: () -> Boolean = { false },
        ): BandwidthLimiter? = if (bytesPerSecond <= 0L) {
            null
        } else {
            BandwidthLimiter(
                requestedBytesPerSecond = bytesPerSecond,
                maxBurstBytes = maxBurstBytes,
                clockNanos = clockNanos,
                sleepNanos = sleepNanos,
                cancelled = cancelled,
                released = released,
            )
        }

        private fun saturatedMul(a: Long, b: Long): Long {
            if (a <= 0L || b <= 0L) return 0L
            return if (a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b
        }

        private fun saturatedAdd(a: Long, b: Long): Long {
            if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
            if (b < 0L && a < MAX_DEBT_CREDIT - b) return MAX_DEBT_CREDIT
            return a + b
        }
    }
}

/**
 * Java-IO upload stream wrapper: paces bytes before writing them to the
 * delegate. Null/unlimited limiter is a no-op fast path.
 */
class ThrottledOutputStream(
    private val delegate: OutputStream,
    limiter: BandwidthLimiter?,
) : OutputStream() {
    private val active: BandwidthLimiter? = limiter?.takeIf { it.isLimited }

    override fun write(b: Int) {
        active?.acquire(1L)
        delegate.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        // Validate the OutputStream contract BEFORE any pacing/sleep or
        // delegate mutation. off > b.size - len avoids int overflow.
        if (off < 0 || len < 0 || off > b.size - len) {
            throw IndexOutOfBoundsException(
                "write bounds out of range: off=$off, len=$len, size=${b.size}",
            )
        }
        if (len == 0) return
        active?.acquire(len.toLong())
        delegate.write(b, off, len)
    }

    override fun flush() = delegate.flush()

    override fun close() = delegate.close()
}

/**
 * Java-IO download stream wrapper: paces bytes read or skipped from the
 * delegate. Null/unlimited limiter is a no-op fast path.
 *
 * `skip` delegates the skip to the underlying stream and paces the number of
 * bytes actually skipped (same accounting as reads), so callers cannot bypass
 * the download rate by skipping. `mark`/`markSupported`/`reset` pass through
 * to the delegate: resetting a mark lets the caller re-read bytes, and those
 * re-reads are paced again (pacing is per returned/skipped byte, so reset
 * never bypasses the limiter; it can only charge the same bytes twice).
 */
class ThrottledInputStream(
    private val delegate: InputStream,
    limiter: BandwidthLimiter?,
) : InputStream() {
    private val active: BandwidthLimiter? = limiter?.takeIf { it.isLimited }

    override fun read(): Int {
        val value = delegate.read()
        if (value >= 0) active?.acquire(1L)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) active?.acquire(n.toLong())
        return n
    }

    override fun skip(n: Long): Long {
        val skipped = delegate.skip(n)
        if (skipped > 0L) active?.acquire(skipped)
        return skipped
    }

    override fun available(): Int = delegate.available()

    override fun markSupported(): Boolean = delegate.markSupported()

    override fun mark(readlimit: Int) = delegate.mark(readlimit)

    override fun reset() = delegate.reset()

    override fun close() = delegate.close()
}

/**
 * Wraps an Okio [okio.Sink] with upload pacing. Bytes are charged before they
 * are handed to the delegate (wire upload order). Returns this sink unchanged
 * when the limiter is unlimited.
 */
internal fun okio.Sink.withBandwidthLimit(limiter: BandwidthLimiter): okio.Sink {
    if (!limiter.isLimited) return this
    val delegate = this
    return object : okio.Sink {
        override fun write(source: Buffer, byteCount: Long) {
            limiter.acquire(byteCount)
            delegate.write(source, byteCount)
        }

        override fun flush() = delegate.flush()

        override fun timeout(): Timeout = delegate.timeout()

        override fun close() = delegate.close()
    }
}

/**
 * Wraps an Okio [okio.Source] with download pacing. Body bytes are charged as
 * they are read (wire download order). Returns this source unchanged when the
 * limiter is unlimited.
 */
internal fun okio.Source.withBandwidthLimit(limiter: BandwidthLimiter): okio.Source {
    if (!limiter.isLimited) return this
    val delegate = this
    return object : okio.Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            val n = delegate.read(sink, byteCount)
            if (n > 0L) limiter.acquire(n)
            return n
        }

        override fun timeout(): Timeout = delegate.timeout()

        override fun close() = delegate.close()
    }
}

/**
 * RequestBody wrapper pacing the wire body bytes (ciphertext for encrypted
 * uploads). Preserves content type/length/one-shot/duplex flags and creates no
 * extra whole-body copy; progress/checksum wrappers compose outside/inside
 * without changing their byte accounting.
 */
internal fun RequestBody.withBandwidthLimit(limiter: BandwidthLimiter): RequestBody {
    if (!limiter.isLimited) return this
    val delegate = this
    return object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun isOneShot(): Boolean = delegate.isOneShot()
        override fun isDuplex(): Boolean = delegate.isDuplex()
        override fun writeTo(sink: BufferedSink) {
            val throttled = object : okio.Sink {
                override fun write(source: Buffer, byteCount: Long) {
                    limiter.acquire(byteCount)
                    sink.write(source, byteCount)
                }

                override fun flush() = sink.flush()

                override fun timeout(): Timeout = sink.timeout()

                override fun close() {
                    // Owned by the HTTP call; like the progress wrapper do not
                    // close the transport sink early.
                }
            }
            val buffered = throttled.buffer()
            delegate.writeTo(buffered)
            buffered.flush()
        }
    }
}

/**
 * ResponseBody wrapper pacing GET response body bytes as the consumer reads
 * them (streaming, no whole-file buffering). Returns this body unchanged when
 * the limiter is unlimited.
 */
internal fun ResponseBody.withBandwidthLimit(limiter: BandwidthLimiter): ResponseBody {
    if (!limiter.isLimited) return this
    val delegate = this
    return object : ResponseBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun source() = delegate.source().withBandwidthLimit(limiter).buffer()
    }
}
