package com.webdavsync.sync

/**
 * Parser for the HTTP `Retry-After` header (RFC 9110 §10.2.3): either
 * non-negative delta-seconds or an HTTP-date (IMF-fixdate, RFC 850 or
 * asctime). Past dates mean "retry immediately" (0 seconds). Values are
 * capped at [MAX_SECONDS] so a hostile/far-future header can never cause an
 * unbounded wait.
 *
 * Documented limitation: [WebDavClient]'s automatic retry sleeps at most
 * 2 seconds per retry (Retry-After delta-seconds/date are further capped
 * there), rather than honouring very long Retry-After values.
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
