package com.webdavsync.sync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Strict RFC 9110 §5.6.7 IMF-fixdate formatter used for `If-Unmodified-Since`
 * (and other conditional date headers). Always UTC/GMT, English weekday/month
 * names, four-digit year, and second precision (milliseconds are truncated by
 * HTTP-date precision; invalid/out-of-range timestamps return null).
 */
object HttpDates {
    private const val IMF_FIXDATE = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
    private val IMF_SHAPE = Regex("""^[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT$""")

    /** Formats [epochMs] as an IMF-fixdate GMT value, or null when out of range. */
    fun formatGmt(epochMs: Long): String? = try {
        val fmt = SimpleDateFormat(IMF_FIXDATE, Locale.US)
        fmt.isLenient = false
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        val text = fmt.format(Date(epochMs))
        if (!IMF_SHAPE.matches(text)) {
            null
        } else {
            val parsed = PropfindParser.parseHttpDate(text)
            val truncated = Math.floorDiv(epochMs, 1000L) * 1000L
            if (parsed == null || parsed != truncated) null else text
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Formats [epochMs] for a conditional header, throwing
     * [IllegalArgumentException] before any network request when invalid.
     */
    fun requireFormatGmt(epochMs: Long, what: String): String =
        formatGmt(epochMs) ?: throw IllegalArgumentException(
            "$what: invalid If-Unmodified-Since date (must be a valid GMT HTTP-date)",
        )
}

/**
 * Parser for the HTTP `Retry-After` header (RFC 9110 §10.2.3): either
 * non-negative delta-seconds or an HTTP-date (IMF-fixdate, RFC 850 or
 * asctime). Past dates mean "retry immediately" (0 seconds). Values are
 * capped at [MAX_SECONDS] so a hostile/far-future header can never cause an
 * unbounded wait.
 *
 * Per-request automatic retry sleeps at most 2 seconds per retry
 * ([WebDavClient]'s retry interceptor). Independently, the per-client global
 * 429 cooldown tracker ([RetryAfterTracker]) honours Retry-After up to its
 * own configurable cap (default 60 s).
 */
object RetryAfter {
    const val MAX_SECONDS = 3600L

    /**
     * Returns the delay in seconds, or null when [header] is missing or
     * malformed. [nowEpochMs] is injectable for deterministic tests.
     */
    fun parseSeconds(header: String?, nowEpochMs: Long = System.currentTimeMillis()): Long? {
        val raw = header?.trim() ?: return null
        if (raw.isEmpty()) return null
        if (raw.all { it in '0'..'9' }) {
            val seconds = raw.toLongOrNull() ?: return MAX_SECONDS
            return seconds.coerceAtMost(MAX_SECONDS)
        }
        val dateMs = PropfindParser.parseHttpDate(raw) ?: return null
        val deltaMs = dateMs - nowEpochMs
        if (deltaMs <= 0L) return 0L
        val seconds = (deltaMs + 999L) / 1000L
        return seconds.coerceIn(0L, MAX_SECONDS)
    }
}
