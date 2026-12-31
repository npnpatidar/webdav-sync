package com.webdavsync.automation

/**
 * Pure process-memory audit rate limiter. Used to bound DENIED audit writes
 * from exported automation entry points (for example the default-off plugin
 * fire receiver) so spam cannot flood the bounded log or do repeated DataStore
 * writes. Clock is injectable for tests.
 */
class AuditRateLimiter(
    private val cooldownMs: Long,
    private val maxKeys: Int = 64,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lastAuditMs = object : LinkedHashMap<String, Long>(16, 0.75f, true) {}

    fun tryAcquire(key: String, nowMs: Long = clock()): Boolean {
        synchronized(this) {
            val last = lastAuditMs[key]
            if (last != null) {
                val elapsed = nowMs - last
                if (elapsed in 0 until cooldownMs) return false
            }
            lastAuditMs[key] = nowMs
            while (lastAuditMs.size > maxKeys.coerceAtLeast(1)) {
                val eldest = lastAuditMs.keys.firstOrNull() ?: break
                lastAuditMs.remove(eldest)
            }
            return true
        }
    }

    fun reset() {
        synchronized(this) { lastAuditMs.clear() }
    }

    companion object {
        const val PLUGIN_FIRE_DENIED_COOLDOWN_MS: Long = 60_000L
        const val PLUGIN_FIRE_DENIED_KEY: String = "plugin-fire-denied"
    }
}
