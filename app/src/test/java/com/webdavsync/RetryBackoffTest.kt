package com.webdavsync

import com.webdavsync.sync.HttpDates
import com.webdavsync.sync.RetryAfterTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class RetryBackoffTest {

    @Test
    fun httpDatesFormatStrictGmtWithSecondPrecisionRegardlessOfDefaultZone() {
        val oldTz = TimeZone.getDefault()
        val oldLocale = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            Locale.setDefault(Locale.FRANCE)
            assertEquals(
                "Sun, 06 Nov 1994 08:49:37 GMT",
                HttpDates.formatGmt(784111777000L),
            )
            assertEquals(
                "Thu, 01 Jan 1970 00:00:00 GMT",
                HttpDates.formatGmt(0L),
            )
            // Sub-second milliseconds are truncated by HTTP-date precision.
            assertEquals(
                HttpDates.formatGmt(784111777000L),
                HttpDates.formatGmt(784111777999L),
            )
            assertEquals(
                "Sun, 06 Nov 1994 08:49:37 GMT",
                HttpDates.requireFormatGmt(784111777123L, "DELETE a.txt"),
            )
        } finally {
            TimeZone.setDefault(oldTz)
            Locale.setDefault(oldLocale)
        }
        assertNull(HttpDates.formatGmt(Long.MIN_VALUE))
        assertNull(HttpDates.formatGmt(Long.MAX_VALUE))
        val e = assertThrows(IllegalArgumentException::class.java) {
            HttpDates.requireFormatGmt(Long.MAX_VALUE, "PUT a.txt")
        }
        assertTrue(e.message!!.contains("If-Unmodified-Since"))
    }

    @Test
    fun trackerHonorsSecondsHttpDatePastFutureAndDefaultBackoff() {
        val base = 1_700_000_000_000L
        var now = base
        val sleeps = mutableListOf<Long>()
        val tracker = RetryAfterTracker(
            maxBackoffSeconds = 60L,
            clockMs = { now },
            wallClockMs = { now },
            sleepMs = { ms -> sleeps += ms; now += ms },
        )

        // Non-429 responses never start a cooldown.
        assertEquals(0L, tracker.onHttpResponse(503, "30"))
        assertEquals(0L, tracker.cooldownRemainingMs())

        assertEquals(30_000L, tracker.recordRateLimit("30"))
        assertEquals(30_000L, tracker.cooldownRemainingMs())
        assertEquals(30_000L, tracker.awaitCooldown())
        assertEquals(30_000L, sleeps.sum())
        assertTrue("expected small cancellable chunks", sleeps.all { it <= RetryAfterTracker.WAIT_CHUNK_MS })
        assertEquals(0L, tracker.cooldownRemainingMs())
        sleeps.clear()

        // HTTP-date future uses the wall clock only to compute the delta.
        val future = HttpDates.formatGmt(now + 30_000L)!!
        assertEquals(30_000L, tracker.recordRateLimit(future))
        tracker.reset()
        assertEquals(0L, tracker.cooldownRemainingMs())

        // HTTP-date in the past -> retry immediately (no cooldown).
        val past = HttpDates.formatGmt(now - 10_000L)!!
        assertEquals(0L, tracker.recordRateLimit(past))
        assertEquals(0L, tracker.cooldownRemainingMs())

        // Explicit zero also means no cooldown.
        assertEquals(0L, tracker.recordRateLimit("0"))

        // Missing/malformed header falls back to the bounded default (1s).
        assertEquals(1_000L, tracker.recordRateLimit(null))
        tracker.reset()
        assertEquals(1_000L, tracker.recordRateLimit("garbage"))
        assertEquals(1_000L, tracker.awaitCooldown())
        assertEquals(1_000L, sleeps.sum())
        tracker.reset()
    }

    @Test
    fun trackerCapsBackoffAndExtendsButNeverShortensCooldown() {
        val base = 1_700_000_000_000L
        var now = base
        val sleeps = mutableListOf<Long>()
        val tracker = RetryAfterTracker(
            maxBackoffSeconds = 5L,
            clockMs = { now },
            wallClockMs = { now },
            sleepMs = { ms -> sleeps += ms; now += ms },
        )
        assertEquals(5_000L, tracker.recordRateLimit("120"))
        assertEquals(5_000L, tracker.cooldownRemainingMs())
        tracker.reset()

        val farFuture = HttpDates.formatGmt(now + 10_000_000L)!!
        assertEquals(5_000L, tracker.recordRateLimit(farFuture))
        tracker.reset()

        // Larger new delay extends, smaller does not shorten.
        assertEquals(4_000L, tracker.recordRateLimit("4"))
        assertEquals(4_000L, tracker.recordRateLimit("2"))
        assertEquals(4_000L, tracker.cooldownRemainingMs())
        assertEquals(5_000L, tracker.recordRateLimit("5"))
        tracker.reset()

        // Default cap is 60s.
        val defaultCapped = RetryAfterTracker(
            clockMs = { now },
            wallClockMs = { now },
            sleepMs = { ms -> sleeps += ms; now += ms },
        )
        assertEquals(60_000L, defaultCapped.recordRateLimit("999999"))
        defaultCapped.reset()

        // A zero cap disables the tracker without sleeping.
        val disabled = RetryAfterTracker(
            maxBackoffSeconds = 0L,
            clockMs = { now },
            wallClockMs = { now },
            sleepMs = { ms -> sleeps += ms; now += ms },
        )
        assertEquals(0L, disabled.recordRateLimit("30"))
        assertEquals(0L, disabled.awaitCooldown())
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun concurrentExtensionDuringWaitIsObservedAndWallClockRollbackIsIgnored() {
        var mono = 10_000L
        var wall = 1_700_000_000_000L
        val sleeps = mutableListOf<Long>()
        var trackerRef: RetryAfterTracker? = null
        val tracker = RetryAfterTracker(
            maxBackoffSeconds = 5L,
            clockMs = { mono },
            wallClockMs = { wall },
            sleepMs = { ms ->
                sleeps += ms
                mono += ms
                wall += ms
                // Simulate a concurrent 429 extending the cooldown after 5 chunks.
                if (sleeps.size == 5) trackerRef?.recordRateLimit("2")
            },
        ).also { trackerRef = it }
        assertEquals(1_000L, tracker.recordRateLimit("1"))
        val slept = tracker.awaitCooldown()
        // 5 chunks (250ms) elapsed, then a fresh 2s cooldown extended the wait.
        assertEquals(2_250L, slept)
        assertEquals(2_250L, sleeps.sum())
        assertTrue(sleeps.all { it <= RetryAfterTracker.WAIT_CHUNK_MS })
        assertEquals(0L, tracker.cooldownRemainingMs())

        // Wall-clock rollback must not extend or shorten the monotonic deadline.
        var mono2 = 1_000L
        var wall2 = 1_700_000_000_000L
        val rollbackTracker = RetryAfterTracker(
            maxBackoffSeconds = 5L,
            clockMs = { mono2 },
            wallClockMs = { wall2 },
            sleepMs = { },
        )
        assertEquals(3_000L, rollbackTracker.recordRateLimit("3"))
        wall2 -= 10_000_000L
        mono2 += 1_000L
        assertEquals(2_000L, rollbackTracker.cooldownRemainingMs())

        // Even if an injected monotonic clock jumps backwards, remaining is capped.
        val weirdClock = RetryAfterTracker(
            maxBackoffSeconds = 5L,
            clockMs = { mono2 },
            wallClockMs = { wall2 },
            sleepMs = { },
        )
        mono2 = 1_000L
        assertEquals(5_000L, weirdClock.recordRateLimit("5"))
        mono2 = -1_000_000L
        assertEquals(5_000L, weirdClock.cooldownRemainingMs())
    }

    @Test
    fun awaitCooldownIsCancellableAndInterruptible() {
        var mono = 1_000L
        val sleeps = mutableListOf<Long>()
        val tracker = RetryAfterTracker(
            maxBackoffSeconds = 30L,
            clockMs = { mono },
            wallClockMs = { 1_700_000_000_000L },
            sleepMs = { ms -> sleeps += ms; mono += ms },
        )
        tracker.recordRateLimit("5")
        var checks = 0
        val canceled = assertThrows(IOException::class.java) {
            tracker.awaitCooldown {
                checks++
                checks > 2
            }
        }
        assertTrue(canceled.message!!.contains("Canceled"))
        assertEquals(2, sleeps.size)
        assertEquals(100L, sleeps.sum())
        assertEquals(4_900L, tracker.cooldownRemainingMs())

        // Already-cancelled wait throws before sleeping.
        sleeps.clear()
        val immediate = assertThrows(IOException::class.java) {
            tracker.awaitCooldown { true }
        }
        assertTrue(immediate.message!!.contains("Canceled"))
        assertTrue(sleeps.isEmpty())

        // Interrupted thread is detected between chunks and keeps the flag set.
        val interruptedTracker = RetryAfterTracker(
            maxBackoffSeconds = 30L,
            clockMs = { mono },
            wallClockMs = { 1_700_000_000_000L },
            sleepMs = { ms -> sleeps += ms; mono += ms },
        )
        interruptedTracker.recordRateLimit("5")
        Thread.currentThread().interrupt()
        try {
            val e = assertThrows(IOException::class.java) { interruptedTracker.awaitCooldown() }
            assertTrue(e.message!!.contains("interrupted"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun trackersAreIndependentAndInterruptedWaitIsReported() {
        val base = 1_700_000_000_000L
        var now = base
        val trackerA = RetryAfterTracker(clockMs = { now }, wallClockMs = { now }, sleepMs = { })
        val trackerB = RetryAfterTracker(clockMs = { now }, wallClockMs = { now }, sleepMs = { })
        assertEquals(30_000L, trackerA.recordRateLimit("30"))
        assertEquals(30_000L, trackerA.cooldownRemainingMs())
        assertEquals(0L, trackerB.cooldownRemainingMs())

        val interrupted = RetryAfterTracker(
            clockMs = { now },
            wallClockMs = { now },
            sleepMs = { throw InterruptedException("stop") },
        )
        interrupted.recordRateLimit("5")
        try {
            val e = assertThrows(IOException::class.java) { interrupted.awaitCooldown() }
            assertTrue(e.message!!.contains("interrupted"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun concurrentRateLimitUpdatesAreThreadSafeAndBounded() {
        val mono = AtomicLong(1_000L)
        val tracker = RetryAfterTracker(
            maxBackoffSeconds = 5L,
            clockMs = { mono.get() },
            wallClockMs = { 1_700_000_000_000L },
            sleepMs = { },
        )
        val threads = 8
        val iterations = 250
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val workers = (0 until threads).map { t ->
            Thread {
                try {
                    start.await()
                    for (i in 0 until iterations) {
                        mono.addAndGet(1L)
                        val remaining = tracker.recordRateLimit(if ((t + i) % 2 == 0) "5" else "1")
                        assertTrue("remaining out of range: $remaining", remaining in 0L..5_000L)
                        val observed = tracker.cooldownRemainingMs()
                        assertTrue("observed out of range: $observed", observed in 0L..5_000L)
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                }
            }.also { it.start() }
        }
        start.countDown()
        workers.forEach { it.join(5_000) }
        assertNull(failure.get())
        assertFalse(workers.any { it.isAlive })
        val finalRemaining = tracker.cooldownRemainingMs()
        assertTrue(finalRemaining in 0L..5_000L)
    }
}
