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
 *   Open reservations stay bound to this budget and are reconciled against
 *   the fresh value: the returned available bytes always subtract their
 *   still-open reserved amounts, so a fresh fetch cannot over-authorize new
 *   work while earlier reservations are in flight. Settling an open
 *   reservation afterwards adjusts only the actual delta (no double credit or
 *   debit).
 *
 * All operations are synchronized on a single lock so multiple concurrent
 * callers (future B2 upload jobs/conflict copies) can safely check/reserve/
 * spend/refund without double-spending a known budget. Handles are bound to
 * the owning budget instance: settling a handle through another budget is a
 * no-op that never mutates either budget or closes the original handle. Pure
 * JVM, no Android.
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
        internal val owner: Any,
    ) {
        @Volatile
        internal var open: Boolean = tracked && granted

        val isPending: Boolean get() = open
        val isUnknown: Boolean get() = granted && !tracked
    }

    private val lock = Any()
    private val owner = Any()
    /** Remaining bytes before subtracting still-open reservations. */
    private var baseRemaining: Long? = Quota.normalizeBytes(initialRemainingBytes)
    private val openReservations = HashSet<QuotaReservation>()

    private fun availableLocked(): Long? {
        val base = baseRemaining ?: return null
        var reserved = 0L
        for (reservation in openReservations) {
            val amount = reservation.amountBytes?.takeIf { it > 0L } ?: continue
            reserved = saturatingAdd(reserved, amount)
            if (reserved >= base) return 0L
        }
        return if (reserved >= base) 0L else base - reserved
    }

    /**
     * Current known available remaining bytes (excluding bytes held by open
     * reservations), or null when quota is unknown (fail-open).
     */
    fun remainingBytes(): Long? = synchronized(lock) { availableLocked() }

    fun isKnown(): Boolean = remainingBytes() != null

    /**
     * Replaces the known remaining budget (fresh quota fetch). Null or negative
     * values mean unknown/unsupported -> fail-open. Existing open reservations
     * remain valid and are reconciled against the fresh value: their reserved
     * bytes are subtracted from [remainingBytes] until settled, and consume/
     * refund later apply only the actual delta. Settling while unknown marks
     * the handle closed without changing the unknown budget.
     */
    fun updateRemainingBytes(bytes: Long?) {
        synchronized(lock) { baseRemaining = Quota.normalizeBytes(bytes) }
    }

    /**
     * Directly deducts confirmed transferred bytes (actual remote/wire size)
     * from a known budget. Null/negative amounts are ignored; deduction
     * saturates at 0. Unknown budgets stay unknown (fail-open).
     */
    fun spend(amountBytes: Long?) {
        val amount = normalizeAmount(amountBytes) ?: return
        synchronized(lock) {
            val current = baseRemaining ?: return
            baseRemaining = if (amount >= current) 0L else current - amount
        }
    }

    /**
     * Atomically checks and pre-deducts [amountBytes]. Unknown budget or
     * unknown/negative amount fails open with an untracked granted handle.
     */
    fun reserve(amountBytes: Long?): QuotaReservation {
        val amount = normalizeAmount(amountBytes)
        synchronized(lock) {
            if (baseRemaining == null || amount == null) {
                return QuotaReservation(
                    amountBytes = amount,
                    granted = true,
                    tracked = false,
                    owner = owner,
                )
            }
            val available = availableLocked()
            if (available != null && amount <= available) {
                val reservation = QuotaReservation(
                    amountBytes = amount,
                    granted = true,
                    tracked = true,
                    owner = owner,
                )
                openReservations += reservation
                return reservation
            }
            return QuotaReservation(
                amountBytes = amount,
                granted = false,
                tracked = false,
                owner = owner,
            )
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
        if (reservation.owner !== owner) return false
        if (!reservation.open || !reservation.tracked || !reservation.granted) return false
        reservation.open = false
        openReservations.remove(reservation)
        val actual = normalizeAmount(actualBytes) ?: 0L
        val current = baseRemaining ?: return true
        baseRemaining = if (actual >= current) 0L else current - actual
        true
    }

    /**
     * Releases a tracked reservation in full (failed/cancelled upload). Returns
     * true only when this call actually refunded an open tracked reservation.
     */
    fun refund(reservation: QuotaReservation): Boolean = synchronized(lock) {
        if (reservation.owner !== owner) return false
        if (!reservation.open || !reservation.tracked || !reservation.granted) return false
        reservation.open = false
        openReservations.remove(reservation)
        // Releasing a reservation leaves baseRemaining untouched: the reserved
        // bytes were never deducted from base, so availability rises naturally.
        true
    }

    /** Directly refunds bytes to a known budget with saturating addition. */
    fun refundBytes(amountBytes: Long?) {
        val amount = normalizeAmount(amountBytes) ?: return
        synchronized(lock) {
            val current = baseRemaining ?: return
            baseRemaining = saturatingAdd(current, amount)
        }
    }

    private fun normalizeAmount(amountBytes: Long?): Long? =
        amountBytes?.takeIf { it >= 0L }

    private fun saturatingAdd(current: Long, amount: Long): Long {
        if (amount <= 0L) return current
        return if (current > Long.MAX_VALUE - amount) Long.MAX_VALUE else current + amount
    }
}
