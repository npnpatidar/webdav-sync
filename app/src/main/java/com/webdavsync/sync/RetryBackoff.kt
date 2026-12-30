package com.webdavsync.sync

import java.io.IOException

/**
 * Per-client global rate-limit (HTTP 429) cooldown state. When any response
 * is 429, [onHttpResponse] records a cooldown until `monoNow + delay`, where
 * delay comes from `Retry-After` (delta-seconds or HTTP-date via [RetryAfter])
 * with a fallback to [DEFAULT_RATE_LIMIT_BACKOFF_SECONDS] when the header is
 * missing/invalid. The delay is capped at [maxBackoffSeconds] (default 60 s;
 * 0 disables the tracker). Existing per-request retry sleeps in
 * [WebDavClient]'s retry interceptor remain capped at 2 s.
 *
 * Timekeeping: the cooldown deadline uses a monotonic clock ([clockMs],
 * default `System.nanoTime() / 1_000_000`) so wall-clock/NTP rollback cannot
 * lengthen a wait. The wall clock ([wallClockMs]) is used ONLY to convert an
 * HTTP-date `Retry-After` into a delta at response time. Clock and sleep are
 * injectable so JVM tests can verify waiting deterministically without real
 * delays.
 *
 * Waiting: [awaitCooldown] waits in small [WAIT_CHUNK_MS] slices and
 * recomputes the remaining time each iteration, so a concurrent 429 or
 * shutdown/control extension is observed promptly. Between slices it checks
 * [cancelCheck] (e.g. OkHttp `chain.call().isCanceled()`) and the thread
 * interrupt flag, throwing `IOException("Canceled")` or
 * `IOException("Rate-limit backoff interrupted", ...)` (restoring the
 * interrupt flag) instead of blocking for up to 60 s. Hidden requests
 * (control/fallback requests such as capability probes) also respect and
 * record the cooldown; callers can pass [reset] or configure 0 when
 * rate-limit waiting is intentionally not desired.
 *
 * Scope: cooldown state is per [RetryAfterTracker] instance (one per
 * [WebDavClient]), held only in process memory, and is not persisted across
 * process restarts. [reset] clears the test/diagnostic state; there is no
 * public client-level reset API.
 */
class RetryAfterTracker(
    maxBackoffSeconds: Long = DEFAULT_MAX_BACKOFF_SECONDS,
    defaultBackoffSeconds: Long = DEFAULT_RATE_LIMIT_BACKOFF_SECONDS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
) {
    private val capSeconds: Long = maxBackoffSeconds.coerceIn(0L, RetryAfter.MAX_SECONDS)
    private val fallbackSeconds: Long = defaultBackoffSeconds.coerceIn(0L, RetryAfter.MAX_SECONDS)
    private val capMs: Long = capSeconds * 1_000L
    private val lock = Any()
    private var cooldownUntilMonoMs: Long = 0L

    /**
     * Observes an HTTP response. For 429 records/extends the cooldown from
     * [retryAfterHeader] (or the default fallback) and returns the remaining
     * cooldown in milliseconds; any other status returns 0 and leaves state
     * untouched. Concurrent extensions only move the monotonic deadline
     * forward and are bounded by the configured cap.
     */
    fun onHttpResponse(statusCode: Int, retryAfterHeader: String?): Long {
        if (statusCode != 429) return 0L
        val parsed = RetryAfter.parseSeconds(retryAfterHeader, wallClockMs())
        val seconds = (parsed ?: fallbackSeconds).coerceIn(0L, capSeconds)
        if (seconds <= 0L) return 0L
        val delayMs = seconds * 1_000L
        val now = clockMs()
        val until = saturatingAdd(now, delayMs)
        synchronized(lock) {
            if (until > cooldownUntilMonoMs) cooldownUntilMonoMs = until
        }
        return cooldownRemainingMs()
    }

    /** Convenience for recording a 429 response directly. */
    fun recordRateLimit(retryAfterHeader: String?): Long = onHttpResponse(429, retryAfterHeader)

    /** Remaining cooldown in milliseconds (0 when expired/unset), capped to the configured max. */
    fun cooldownRemainingMs(): Long {
        val now = clockMs()
        return synchronized(lock) {
            val until = cooldownUntilMonoMs
            if (until <= now) return@synchronized 0L
            val diff = when {
                until == Long.MAX_VALUE && now < 0L -> Long.MAX_VALUE
                else -> until - now
            }
            diff.coerceAtMost(capMs)
        }
    }

    /**
     * Waits for any remaining cooldown in small cancellable slices, using the
     * injectable sleeper, and returns the total slept duration in milliseconds
     * (0 when not cooling down). Concurrent cooldown extensions are observed
     * on the next slice. [cancelCheck] is evaluated between slices; when true
     * this throws `IOException("Canceled")`. Interrupting the wait restores
     * the interrupt flag and throws an IOException.
     */
    fun awaitCooldown(cancelCheck: () -> Boolean = { false }): Long {
        var sleptMs = 0L
        while (true) {
            val remaining = cooldownRemainingMs()
            if (remaining <= 0L) return sleptMs
            if (Thread.currentThread().isInterrupted) {
                throw IOException("Rate-limit backoff interrupted")
            }
            if (cancelCheck()) throw IOException("Canceled")
            val chunk = minOf(remaining, WAIT_CHUNK_MS)
            try {
                sleepMs(chunk)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Rate-limit backoff interrupted", e)
            }
            sleptMs = saturatingAdd(sleptMs, chunk)
        }
    }

    /** Clears any active cooldown (used by tests/diagnostics; not a public client API). */
    fun reset() {
        synchronized(lock) { cooldownUntilMonoMs = 0L }
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
        return a + b
    }

    companion object {
        const val DEFAULT_MAX_BACKOFF_SECONDS = 60L
        const val DEFAULT_RATE_LIMIT_BACKOFF_SECONDS = 1L

        /** Maximum sleep slice used by [awaitCooldown] so cancellation stays responsive. */
        const val WAIT_CHUNK_MS = 50L
    }
}
