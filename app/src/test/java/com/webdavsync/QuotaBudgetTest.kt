package com.webdavsync

import com.webdavsync.sync.QuotaBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
                } finally {
                    done.countDown()
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue("workers must finish", done.await(15, TimeUnit.SECONDS))
        workers.forEach { it.join(1_000L) }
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
                } finally {
                    refundDone.countDown()
                }
            }.also { it.start() }
        }
        refundStart.countDown()
        assertTrue("refunders must finish", refundDone.await(15, TimeUnit.SECONDS))
        refunders.forEach { it.join(1_000L) }
        assertEquals(Long.MAX_VALUE, saturated.remainingBytes())
        assertNotNull(saturated.remainingBytes())
    }
}
