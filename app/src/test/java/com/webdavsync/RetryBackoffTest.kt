package com.webdavsync

import com.webdavsync.sync.HttpDates
import com.webdavsync.sync.RetryAfterTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale
import java.util.TimeZone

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
            sleepMs = { ms -> sleeps += ms; now += ms },
        )

        // Non-429 responses never start a cooldown.
        assertEquals(0L, tracker.onHttpResponse(503, "30"))
        assertEquals(0L, tracker.cooldownRemainingMs())

        assertEquals(30_000L, tracker.recordRateLimit("30"))
        assertEquals(30_000L, tracker.cooldownRemainingMs())
        assertEquals(30_000L, tracker.awaitCooldown())
        assertEquals(listOf(30_000L), sleeps)
        assertEquals(0L, tracker.cooldownRemainingMs())

        // HTTP-date future.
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
            sleepMs = { ms -> sleeps += ms; now += ms },
        )
        assertEquals(60_000L, defaultCapped.recordRateLimit("999999"))
        defaultCapped.reset()

        // A zero cap disables the tracker without sleeping.
        val disabled = RetryAfterTracker(
            maxBackoffSeconds = 0L,
            clockMs = { now },
            sleepMs = { ms -> sleeps += ms; now += ms },
        )
        assertEquals(0L, disabled.recordRateLimit("30"))
        assertEquals(0L, disabled.awaitCooldown())
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun trackersAreIndependentAndInterruptedWaitIsReported() {
        val base = 1_700_000_000_000L
        var now = base
        val trackerA = RetryAfterTracker(clockMs = { now }, sleepMs = { })
        val trackerB = RetryAfterTracker(clockMs = { now }, sleepMs = { })
        assertEquals(30_000L, trackerA.recordRateLimit("30"))
        assertEquals(30_000L, trackerA.cooldownRemainingMs())
        assertEquals(0L, trackerB.cooldownRemainingMs())

        val interrupted = RetryAfterTracker(
            clockMs = { now },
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
}
