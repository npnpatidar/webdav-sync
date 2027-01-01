package com.webdavsync.sync

/**
 * ARCH-03 Slice B1 thread-safe per-rule upload quota budget (DAV-08).
 *
 * Replaces the engine's plain `quotaRemainingBytes` mutable var. The budget is
 * either unknown (`null`, fail-open: never blocks and never spends) or a
 * non-negative known remaining byte count. Negative/overflowing fetch values
 * normalize to unknown (same as [Quota.normalizeBytes]).
 *
 * Semantics:
 * - [spend] deducts confirmed transferred bytes from a known budget and
 *   saturates at 0. Unknown/negative/null amounts are no-ops (fail-open).
 * - [refund] adds bytes back to a known budget with saturating addition at
 *   [Long.MAX_VALUE]. Unknown budgets stay unknown.
 * - [reserve] atomically checks and pre-deducts an amount for a future
 *   transfer. It returns a [QuotaReservation] handle:
 *   - granted+tracked: amount was deducted; the caller must settle it with
 *     [consume] (actual bytes) or release it with [refund].
 *   - granted+untracked: budget or amount is unknown -> fail-open upload may
 *     proceed and settle/refund are no-ops.
 *   - not granted: known budget is insufficient; no bytes were deducted.
 * - [consume] settles a tracked reservation against the actual transferred
 *   bytes: less than reserved refunds the difference, more deducts the extra
 *   (saturating at 0), null/negative actual refunds the full reservation.
 *   Settling is idempotent per reservation.
 * - [refund] releases a tracked reservation in full (failed/cancelled upload).
 *   Releasing/consuming the same reservation twice is a no-op.
 * - [updateRemainingBytes] learns a fresh server value (lazy late-conflict
 *   quota fetch); `null`/negative makes the budget unknown again (fail-open).
 *
 * All operations are synchronized on a single lock so multiple concurrent
 * callers (future B2 upload jobs/conflict copies) can safely check/reserve/
 * spend/refund without double-spending a known budget. Pure JVM, no Android.
 */
class QuotaBudget(initialRemainingBytes: Long? = null) {
    /**
     * Handle for a [QuotaBudget.reserve] call. Mutated only under the owning
     * budget's lock; [isOpen] is volatile for safe inspection/tests.
     */
    class QuotaReservation internal constructor(
        val amountBytes: Long?,
        val granted: Boolean,
        val tracked: Boolean,
    ) {
        @Volatile
        internal var open: Boolean = tracked && granted

        val isPending: Boolean get() = open
        val isUnknown: Boolean get() = granted && !tracked
    }

    private val lock = Any()
    private var remaining: Long? = Quota.normalizeBytes(initialRemainingBytes)

    /** Current known remaining bytes, or null when quota is unknown (fail-open). */
    fun remainingBytes(): Long? = synchronized(lock) { remaining }

    fun isKnown(): Boolean = remainingBytes() != null

    /**
     * Replaces the known remaining budget (fresh quota fetch). Null or negative
     * values mean unknown/unsupported -> fail-open. Existing open reservations
     * keep their handle; settling/refunding them while unknown is a no-op.
     */
    fun updateRemainingBytes(bytes: Long?) {
        synchronized(lock) { remaining = Quota.normalizeBytes(bytes) }
    }

    /**
     * Directly deducts confirmed transferred bytes (actual remote/wire size)
     * from a known budget. Null/negative amounts are ignored; deduction
     * saturates at 0. Unknown budgets stay unknown (fail-open).
     */
    fun spend(amountBytes: Long?) {
        val amount = normalizeAmount(amountBytes) ?: return
        synchronized(lock) {
            val current = remaining ?: return
            remaining = if (amount >= current) 0L else current - amount
        }
    }

    /**
     * Atomically checks and pre-deducts [amountBytes]. Unknown budget or
     * unknown/negative amount fails open with an untracked granted handle.
     */
    fun reserve(amountBytes: Long?): QuotaReservation {
        val amount = normalizeAmount(amountBytes)
        synchronized(lock) {
            val current = remaining
            if (current == null || amount == null) {
                return QuotaReservation(amountBytes = amount, granted = true, tracked = false)
            }
            if (amount <= current) {
                remaining = current - amount
                return QuotaReservation(amountBytes = amount, granted = true, tracked = true)
            }
            return QuotaReservation(amountBytes = amount, granted = false, tracked = false)
        }
    }

    /**
     * Settles a tracked reservation with [actualBytes]. Returns true only when
     * this call actually settled an open tracked reservation.
     */
    fun consume(
        reservation: QuotaReservation,
        actualBytes: Long? = reservation.amountBytes,
    ): Boolean = synchronized(lock) {
        if (!reservation.open || !reservation.tracked || !reservation.granted) return false
        reservation.open = false
        val reserved = reservation.amountBytes ?: 0L
        val actual = normalizeAmount(actualBytes) ?: 0L
        val current = remaining ?: return true
        remaining = when {
            actual < reserved -> saturatingAdd(current, reserved - actual)
            actual > reserved -> {
                val extra = actual - reserved
                if (extra >= current) 0L else current - extra
            }
            else -> current
        }
        true
    }

    /**
     * Releases a tracked reservation in full (failed/cancelled upload). Returns
     * true only when this call actually refunded an open tracked reservation.
     */
    fun refund(reservation: QuotaReservation): Boolean = synchronized(lock) {
        if (!reservation.open || !reservation.tracked || !reservation.granted) return false
        reservation.open = false
        val reserved = reservation.amountBytes ?: 0L
        val current = remaining ?: return true
        remaining = saturatingAdd(current, reserved)
        true
    }

    /** Directly refunds bytes to a known budget with saturating addition. */
    fun refundBytes(amountBytes: Long?) {
        val amount = normalizeAmount(amountBytes) ?: return
        synchronized(lock) {
            val current = remaining ?: return
            remaining = saturatingAdd(current, amount)
        }
    }

    private fun normalizeAmount(amountBytes: Long?): Long? =
        amountBytes?.takeIf { it >= 0L }

    private fun saturatingAdd(current: Long, amount: Long): Long {
        if (amount <= 0L) return current
        return if (current > Long.MAX_VALUE - amount) Long.MAX_VALUE else current + amount
    }
}
