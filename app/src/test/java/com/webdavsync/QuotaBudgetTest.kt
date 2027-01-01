package com.webdavsync

import com.webdavsync.sync.QuotaBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** ARCH-03 Slice B1 pure thread-safe upload quota budget tests. */
class QuotaBudgetTest {

    @Test
    fun unknownBudgetAndUnknownAmountsFailOpenAndNormalizeNegatives() {
        val unknown = QuotaBudget()
        assertNull(unknown.remainingBytes())
        assertFalse(unknown.isKnown())
        unknown.spend(100L)
        unknown.refundBytes(50L)
        assertNull(unknown.remainingBytes())
        val unknownReservation = unknown.reserve(100L)
        assertTrue(unknownReservation.granted)
        assertFalse(unknownReservation.tracked)
        assertTrue(unknownReservation.isUnknown)
        assertFalse(unknownReservation.isPending)
        assertFalse(unknown.consume(unknownReservation, 40L))
        assertFalse(unknown.refund(unknownReservation))

        val negative = QuotaBudget(-5L)
        assertNull(negative.remainingBytes())

        val known = QuotaBudget(100L)
        assertEquals(100L, known.remainingBytes())
        assertTrue(known.isKnown())
        // Negative/null spend/refund are ignored.
        known.spend(null)
        known.spend(-1L)
        known.refundBytes(null)
        known.refundBytes(-1L)
        assertEquals(100L, known.remainingBytes())
        // Unknown/negative amount reserves fail open untracked.
        val nullAmount = known.reserve(null)
        assertTrue(nullAmount.granted)
        assertFalse(nullAmount.tracked)
        assertNull(nullAmount.amountBytes)
        val negAmount = known.reserve(-3L)
        assertTrue(negAmount.granted)
        assertFalse(negAmount.tracked)
        assertEquals(100L, known.remainingBytes())
        // Fresh fetch can move known -> unknown (fail-open) and back.
        known.updateRemainingBytes(-9L)
        assertNull(known.remainingBytes())
        known.updateRemainingBytes(42L)
        assertEquals(42L, known.remainingBytes())
    }

    @Test
    fun spendAndRefundSaturateAndIgnoreUnknownBudgets() {
        val budget = QuotaBudget(10L)
        budget.spend(3L)
        assertEquals(7L, budget.remainingBytes())
        budget.spend(0L)
        assertEquals(7L, budget.remainingBytes())
        budget.spend(20L)
        assertEquals(0L, budget.remainingBytes())
        budget.spend(1L)
        assertEquals(0L, budget.remainingBytes())

        budget.updateRemainingBytes(5L)
        budget.refundBytes(3L)
        assertEquals(8L, budget.remainingBytes())
        budget.updateRemainingBytes(Long.MAX_VALUE - 5L)
        budget.refundBytes(10L)
        assertEquals(Long.MAX_VALUE, budget.remainingBytes())
        budget.refundBytes(Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, budget.remainingBytes())

        // Refund/spend on an unknown budget stay unknown (fail-open).
        val unknown = QuotaBudget()
        unknown.updateRemainingBytes(null)
        unknown.refundBytes(100L)
        assertNull(unknown.remainingBytes())
        unknown.spend(100L)
        assertNull(unknown.remainingBytes())
    }

    @Test
    fun reserveConsumeAndRefundHandleGrantedBlockedAndUnknownReservations() {
        val budget = QuotaBudget(100L)
        val first = budget.reserve(60L)
        assertTrue(first.granted)
        assertTrue(first.tracked)
        assertTrue(first.isPending)
        assertFalse(first.isUnknown)
        assertEquals(40L, budget.remainingBytes())

        // Concurrent/second reservation that does not fit is denied without
        // touching the remaining budget.
        val denied = budget.reserve(50L)
        assertFalse(denied.granted)
        assertFalse(denied.tracked)
        assertFalse(denied.isPending)
        assertEquals(40L, budget.remainingBytes())

        // Consuming less than reserved refunds the difference.
        assertTrue(budget.consume(first, actualBytes = 50L))
        assertFalse(first.isPending)
        assertEquals(50L, budget.remainingBytes())
        // Double settlement/refund are no-ops.
        assertFalse(budget.consume(first, actualBytes = 10L))
        assertFalse(budget.refund(first))
        assertEquals(50L, budget.remainingBytes())

        // Refund releases a failed/cancelled upload reservation in full.
        val failed = budget.reserve(30L)
        assertTrue(failed.granted)
        assertEquals(20L, budget.remainingBytes())
        assertTrue(budget.refund(failed))
        assertEquals(50L, budget.remainingBytes())
        assertFalse(budget.refund(failed))
        assertEquals(50L, budget.remainingBytes())

        // Consuming more than reserved deducts the extra amount and saturates.
        val over = budget.reserve(20L)
        assertEquals(30L, budget.remainingBytes())
        assertTrue(budget.consume(over, actualBytes = 45L))
        assertEquals(5L, budget.remainingBytes())

        val saturating = budget.reserve(5L)
        assertEquals(0L, budget.remainingBytes())
        assertTrue(budget.consume(saturating, actualBytes = 100L))
        assertEquals(0L, budget.remainingBytes())

        // Unknown actual bytes refunds the full tracked reservation.
        budget.updateRemainingBytes(25L)
        val unknownActual = budget.reserve(10L)
        assertEquals(15L, budget.remainingBytes())
        assertTrue(budget.consume(unknownActual, actualBytes = null))
        assertEquals(25L, budget.remainingBytes())
    }

    @Test
    fun concurrentReservationsNeverDoubleSpendAndTrackRefunds() {
        val budget = QuotaBudget(1_000L)
        val granted = AtomicInteger()
        val denied = AtomicInteger()
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers = (0 until threads).map {
            Thread {
                start.await()
                try {
                    repeat(200) {
                        val reservation = budget.reserve(1L)
                        if (reservation.granted) {
                            granted.incrementAndGet()
                            assertTrue(budget.consume(reservation, 1L))
                        } else {
                            denied.incrementAndGet()
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    done.countDown()
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue("workers must finish", done.await(15, TimeUnit.SECONDS))
        workers.forEach { it.join(1_000L) }
        failures.firstOrNull()?.let { throw AssertionError("worker failed", it) }
        assertEquals("exactly known budget units granted", 1_000, granted.get())
        assertEquals("excess attempts denied", threads * 200 - 1_000, denied.get())
        assertEquals(0L, budget.remainingBytes())

        // Concurrent refunds saturate instead of wrapping negative.
        val saturated = QuotaBudget(Long.MAX_VALUE - 10L)
        val refundStart = CountDownLatch(1)
        val refundDone = CountDownLatch(threads)
        val refunders = (0 until threads).map {
            Thread {
                refundStart.await()
                try {
                    saturated.refundBytes(Long.MAX_VALUE / 2L)
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    refundDone.countDown()
                }
            }.also { it.start() }
        }
        refundStart.countDown()
        assertTrue("refunders must finish", refundDone.await(15, TimeUnit.SECONDS))
        refunders.forEach { it.join(1_000L) }
        failures.firstOrNull()?.let { throw AssertionError("refunder failed", it) }
        assertEquals(Long.MAX_VALUE, saturated.remainingBytes())
    }

    @Test
    fun updateWithOpenReservationReconcilesWithoutOverAuthorizingOrDoubleCounting() {
        // Regression scenario: start 100, reserve(80) -> 20; fresh update(100)
        // must not make 100 available while 80 is still reserved.
        val budget = QuotaBudget(100L)
        val open = budget.reserve(80L)
        assertEquals(20L, budget.remainingBytes())
        budget.updateRemainingBytes(100L)
        assertEquals(20L, budget.remainingBytes())
        val concurrent = budget.reserve(100L)
        assertFalse(concurrent.granted)
        assertTrue(open.isPending)
        assertTrue(budget.consume(open, 80L))
        assertEquals(20L, budget.remainingBytes())
        // Single settlement: no credit/debit on repeated consume/refund.
        assertFalse(budget.consume(open, 80L))
        assertFalse(budget.refund(open))
        assertEquals(20L, budget.remainingBytes())

        // Repeated fresh updates subtract the same open reservation once.
        val repeated = QuotaBudget(100L)
        val held = repeated.reserve(80L)
        repeated.updateRemainingBytes(100L)
        repeated.updateRemainingBytes(100L)
        assertEquals(20L, repeated.remainingBytes())
        assertTrue(repeated.refund(held))
        assertEquals(100L, repeated.remainingBytes())

        // Fresh lower than the open reservation must not create phantom credit
        // when the reservation settles below its reserved amount.
        val lower = QuotaBudget(100L)
        val big = lower.reserve(80L)
        lower.updateRemainingBytes(10L)
        assertEquals(0L, lower.remainingBytes())
        assertFalse(lower.reserve(1L).granted)
        assertTrue(lower.consume(big, 5L))
        assertEquals(5L, lower.remainingBytes())

        // Unknown/negative fresh update makes the budget unknown; settling an
        // open handle closes it without resurrecting a known value.
        val unknown = QuotaBudget(100L)
        val openUnknown = unknown.reserve(40L)
        unknown.updateRemainingBytes(null)
        assertNull(unknown.remainingBytes())
        assertTrue(unknown.consume(openUnknown, 10L))
        assertNull(unknown.remainingBytes())
        assertFalse(unknown.consume(openUnknown, 10L))
        unknown.updateRemainingBytes(30L)
        assertEquals(30L, unknown.remainingBytes())

        // Negative update behaves like unknown (fail-open).
        val negative = QuotaBudget(100L)
        val openNegative = negative.reserve(25L)
        negative.updateRemainingBytes(-1L)
        assertNull(negative.remainingBytes())
        assertTrue(negative.refund(openNegative))
        assertNull(negative.remainingBytes())
    }

    @Test
    fun reservationHandlesAreBoundToOwningBudgetAndCannotMutateOthers() {
        val a = QuotaBudget(100L)
        val b = QuotaBudget(100L)
        val fromA = a.reserve(60L)
        assertEquals(40L, a.remainingBytes())
        assertEquals(100L, b.remainingBytes())

        // Foreign consume/refund must be no-ops that do not touch B or close A.
        assertFalse(b.consume(fromA, 30L))
        assertFalse(b.refund(fromA))
        assertTrue(fromA.isPending)
        assertEquals(40L, a.remainingBytes())
        assertEquals(100L, b.remainingBytes())

        // A's own settlement still works and does not affect B.
        assertTrue(a.consume(fromA, 50L))
        assertEquals(50L, a.remainingBytes())
        assertEquals(100L, b.remainingBytes())
        assertFalse(b.consume(fromA, 50L))

        // A denied handle from A cannot be consumed/refunded via B.
        val denied = a.reserve(60L)
        assertFalse(denied.granted)
        assertFalse(b.consume(denied, 0L))
        assertFalse(b.refund(denied))
        assertEquals(50L, a.remainingBytes())
        assertEquals(100L, b.remainingBytes())

        // Untracked fail-open handles are rejected by every budget.
        val unknown = QuotaBudget()
        val untracked = unknown.reserve(10L)
        assertTrue(untracked.isUnknown)
        assertFalse(a.consume(untracked, 10L))
        assertFalse(b.refund(untracked))
        assertEquals(50L, a.remainingBytes())
        assertEquals(100L, b.remainingBytes())
    }

    @Test
    fun concurrentReservationsWithFreshUpdateAndSettlementStayWithinBudget() {
        val failures = ConcurrentLinkedQueue<Throwable>()
        repeat(40) { iteration ->
            val budget = QuotaBudget(100L)
            val openCount = 8
            val openAmount = 5L
            val reservations = (0 until openCount).map {
                val reservation = budget.reserve(openAmount)
                assertTrue("iteration $iteration open reserved", reservation.granted)
                reservation
            }
            // Fresh quota fetch while every reservation is still open.
            budget.updateRemainingBytes(100L)
            assertEquals(60L, budget.remainingBytes())

            val newGranted = AtomicInteger()
            val settledOld = AtomicInteger()
            val start = CountDownLatch(1)
            val done = CountDownLatch(openCount + 4)
            val workers = ArrayList<Thread>()
            for (reservation in reservations) {
                workers += Thread {
                    start.await()
                    try {
                        if (budget.consume(reservation, openAmount)) settledOld.incrementAndGet()
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        done.countDown()
                    }
                }.also { it.start() }
            }
            repeat(4) { worker ->
                workers += Thread {
                    start.await()
                    try {
                        repeat(40) {
                            val fresh = budget.reserve(7L)
                            if (fresh.granted) {
                                newGranted.incrementAndGet()
                                assertTrue(budget.consume(fresh, 7L))
                            }
                        }
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        done.countDown()
                    }
                }.also { it.start() }
            }
            start.countDown()
            assertTrue("iteration $iteration workers must finish", done.await(15, TimeUnit.SECONDS))
            workers.forEach { it.join(1_000L) }

            assertEquals(openCount, settledOld.get())
            val grantedBytes = newGranted.get() * 7L
            val remaining = budget.remainingBytes()
            assertNotNull(remaining)
            assertTrue("remaining must not be negative", remaining!! >= 0L)
            // Old settled actuals (40) + new settled actuals + remaining == fresh 100.
            assertEquals(
                "iteration $iteration accounting must conserve the fresh budget",
                100L,
                8 * openAmount + grantedBytes + remaining,
            )
            // Only floor(60/7)=8 new reservations of 7 bytes fit after update.
            assertTrue("iteration $iteration over-authorized ${newGranted.get()}", newGranted.get() <= 8)
        }
        failures.firstOrNull()?.let { throw AssertionError("worker failed", it) }
    }
}
