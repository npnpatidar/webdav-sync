package com.webdavsync.sync

import java.io.IOException

/**
 * Per-client global rate-limit (HTTP 429) cooldown state. When any response
 * is 429, [onHttpResponse] records a cooldown until `now + delay`, where delay
 * comes from `Retry-After` (delta-seconds or HTTP-date via [RetryAfter]) with
 * a fallback to [DEFAULT_RATE_LIMIT_BACKOFF_SECONDS] when the header is
 * missing/invalid. The delay is capped at [maxBackoffSeconds] (default 60 s;
 * 0 disables the tracker). Existing per-request retry sleeps in
 * [WebDavClient]'s retry interceptor remain capped at 2 s.
 *
 * Clock and sleep are injectable so JVM tests can verify waiting
 * deterministically without real delays. Hidden requests (control/fallback
 * requests such as capability probes) also wait; callers can pass 0 or
 * [reset] when rate-limit waiting is intentionally not desired.
 */
class RetryAfterTracker(
    maxBackoffSeconds: Long = DEFAULT_MAX_BACKOFF_SECONDS,
    defaultBackoffSeconds: Long = DEFAULT_RATE_LIMIT_BACKOFF_SECONDS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
) {
    private val capSeconds: Long = maxBackoffSeconds.coerceIn(0L, RetryAfter.MAX_SECONDS)
    private val fallbackSeconds: Long = defaultBackoffSeconds.coerceIn(0L, RetryAfter.MAX_SECONDS)
    private val lock = Any()
    private var cooldownUntilEpochMs: Long = 0L

    /**
     * Observes an HTTP response. For 429 records/extends the cooldown from
     * [retryAfterHeader] (or the default fallback) and returns the remaining
     * cooldown in milliseconds; any other status returns 0 and leaves state
     * untouched.
     */
    fun onHttpResponse(statusCode: Int, retryAfterHeader: String?): Long {
        if (statusCode != 429) return 0L
        val now = clockMs()
        val parsed = RetryAfter.parseSeconds(retryAfterHeader, now)
        val seconds = (parsed ?: fallbackSeconds).coerceIn(0L, capSeconds)
        if (seconds <= 0L) return 0L
        val delayMs = seconds * 1_000L
        val until = if (now > Long.MAX_VALUE - delayMs) Long.MAX_VALUE else now + delayMs
        synchronized(lock) {
            if (until > cooldownUntilEpochMs) cooldownUntilEpochMs = until
        }
        return cooldownRemainingMs()
    }

    /** Convenience for recording a 429 response directly. */
    fun recordRateLimit(retryAfterHeader: String?): Long = onHttpResponse(429, retryAfterHeader)

    /** Remaining cooldown in milliseconds (0 when expired/unset). */
    fun cooldownRemainingMs(): Long {
        val now = clockMs()
        return synchronized(lock) { (cooldownUntilEpochMs - now).coerceAtLeast(0L) }
    }

    /**
     * Waits once for any remaining cooldown using the injectable sleeper and
     * returns the slept duration in milliseconds (0 when not cooling down).
     */
    fun awaitCooldown(): Long {
        val remaining = cooldownRemainingMs()
        if (remaining <= 0L) return 0L
        try {
            sleepMs(remaining)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Rate-limit backoff interrupted", e)
        }
        return remaining
    }

    /** Clears any active cooldown (used by tests/diagnostics). */
    fun reset() {
        synchronized(lock) { cooldownUntilEpochMs = 0L }
    }

    companion object {
        const val DEFAULT_MAX_BACKOFF_SECONDS = 60L
        const val DEFAULT_RATE_LIMIT_BACKOFF_SECONDS = 1L
    }
}
