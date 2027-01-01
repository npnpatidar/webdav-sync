package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.BandwidthLimiter
import com.webdavsync.sync.BandwidthRuntime
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.EngineClock
import com.webdavsync.sync.EngineDeps
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RemoteApi
import com.webdavsync.sync.RemoteFactory
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.ThrottledInputStream
import com.webdavsync.sync.ThrottledOutputStream
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.WebDavClientConfig
import com.webdavsync.sync.productionRemoteFactory
import com.webdavsync.sync.withBandwidthLimit
import com.webdavsync.ui.SyncViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BandwidthTest {

    private class FakeTime {
        var nowNanos = 0L
        val sleeps = mutableListOf<Long>()
        val clock: () -> Long = { nowNanos }
        val sleep: (Long) -> Unit = { nanos ->
            sleeps += nanos
            nowNanos += nanos
        }
    }

    private fun limiter(
        rate: Long,
        burst: Long = Bandwidth.DEFAULT_MAX_BURST_BYTES,
        time: FakeTime = FakeTime(),
        cancelled: () -> Boolean = { false },
    ): Pair<BandwidthLimiter, FakeTime> =
        BandwidthLimiter(
            requestedBytesPerSecond = rate,
            maxBurstBytes = burst,
            clockNanos = time.clock,
            sleepNanos = time.sleep,
            cancelled = cancelled,
        ) to time

    private fun rule(
        upload: Int? = null,
        download: Int? = null,
        meteredUpload: Int? = null,
        meteredDownload: Int? = null,
    ) = FolderRule(
        id = "r1",
        profileId = "p1",
        name = "Rule",
        localTreeUri = "content://tree/x",
        localLabel = "X",
        remotePath = "sync",
        uploadLimitKiBps = upload,
        downloadLimitKiBps = download,
        meteredUploadLimitKiBps = meteredUpload,
        meteredDownloadLimitKiBps = meteredDownload,
    )

    // ---- validation / normalization / resolution ----------------------------

    @Test
    fun validationBoundsNormalizationAndConversion() {
        assertTrue(Bandwidth.isValidKiBps(0))
        assertTrue(Bandwidth.isValidKiBps(512))
        assertTrue(Bandwidth.isValidKiBps(Bandwidth.MAX_LIMIT_KIBPS))
        assertTrue(Bandwidth.validateKiBps(Bandwidth.MAX_LIMIT_KIBPS) == null)
        assertNotNull(Bandwidth.validateKiBps(-1))
        assertNotNull(Bandwidth.validateKiBps(Bandwidth.MAX_LIMIT_KIBPS + 1))
        assertNotNull(Bandwidth.validateKiBps(Int.MIN_VALUE))
        assertNotNull(Bandwidth.validateKiBps(Int.MAX_VALUE))

        assertEquals(0, Bandwidth.normalizeKiBps(-5))
        assertEquals(Bandwidth.MAX_LIMIT_KIBPS, Bandwidth.normalizeKiBps(Bandwidth.MAX_LIMIT_KIBPS + 7))
        assertEquals(512, Bandwidth.normalizeKiBps(512))
        assertEquals(512L * 1024L, Bandwidth.kiBpsToBytesPerSec(512))
        assertEquals(0L, Bandwidth.kiBpsToBytesPerSec(-1))
        assertEquals(Bandwidth.MAX_LIMIT_BYTES_PER_SEC, Bandwidth.kiBpsToBytesPerSec(Int.MAX_VALUE))
        assertEquals(1_024_000_000L, Bandwidth.MAX_LIMIT_BYTES_PER_SEC)
    }

    @Test
    fun resolveUsesProfileFieldAndRuleOverrideWithExplicitZeroUnlimited() {
        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        // No rule: globals per profile.
        assertEquals(
            Bandwidth.EffectiveLimits(uploadBytesPerSec = 512L * 1024, downloadBytesPerSec = 256L * 1024),
            Bandwidth.resolve(null, settings, meteredNetwork = false),
        )
        assertEquals(
            Bandwidth.EffectiveLimits(uploadBytesPerSec = 128L * 1024, downloadBytesPerSec = 64L * 1024),
            Bandwidth.resolve(null, settings, meteredNetwork = true),
        )

        // Overrides apply independently; null inherits; explicit 0 = unlimited.
        val overridden = rule(upload = 1000, download = 0, meteredUpload = null, meteredDownload = 32)
        assertEquals(
            Bandwidth.EffectiveLimits(uploadBytesPerSec = 1000L * 1024, downloadBytesPerSec = 0L),
            Bandwidth.resolve(overridden, settings, meteredNetwork = false),
        )
        assertEquals(
            Bandwidth.EffectiveLimits(uploadBytesPerSec = 128L * 1024, downloadBytesPerSec = 32L * 1024),
            Bandwidth.resolve(overridden, settings, meteredNetwork = true),
        )

        // All-null rule inherits every global profile field.
        val inherited = rule()
        assertEquals(
            Bandwidth.resolve(null, settings, meteredNetwork = false),
            Bandwidth.resolve(inherited, settings, meteredNetwork = false),
        )
        assertEquals(
            Bandwidth.resolve(null, settings, meteredNetwork = true),
            Bandwidth.resolve(inherited, settings, meteredNetwork = true),
        )

        // Corrupt programmatic values normalize safely (negative -> 0,
        // over-max clamps) rather than overflowing or producing negative rates.
        val corruptSettings = AppSettings(
            uploadLimitKiBps = -10,
            downloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 5,
            meteredUploadLimitKiBps = Int.MAX_VALUE,
            meteredDownloadLimitKiBps = -1,
        )
        val corruptLimit = Bandwidth.resolve(null, corruptSettings, meteredNetwork = false)
        assertEquals(0L, corruptLimit.uploadBytesPerSec)
        assertEquals(Bandwidth.MAX_LIMIT_BYTES_PER_SEC, corruptLimit.downloadBytesPerSec)
        val corruptMetered = Bandwidth.resolve(null, corruptSettings, meteredNetwork = true)
        assertEquals(Bandwidth.MAX_LIMIT_BYTES_PER_SEC, corruptMetered.uploadBytesPerSec)
        assertEquals(0L, corruptMetered.downloadBytesPerSec)
    }

    @Test
    fun meteredNetworkMappingsAreConservativeForUnknownState() {
        assertEquals(false, Bandwidth.meteredFromCapabilities(true, connected = true))
        assertEquals(true, Bandwidth.meteredFromCapabilities(false, connected = true))
        assertEquals(true, Bandwidth.meteredFromCapabilities(null, connected = true))
        assertEquals(true, Bandwidth.meteredFromCapabilities(true, connected = false))

        assertEquals(false, Bandwidth.meteredFromSnapshot(unmetered = true, metered = false))
        assertEquals(true, Bandwidth.meteredFromSnapshot(unmetered = false, metered = true))
        assertEquals(true, Bandwidth.meteredFromSnapshot(unmetered = false, metered = false))
        // Conflicting snapshot fields are treated as metered conservatively.
        assertEquals(true, Bandwidth.meteredFromSnapshot(unmetered = true, metered = true))
    }

    @Test
    fun summariesFormatUnlimitedInheritAndProfiles() {
        assertEquals("Inherit", Bandwidth.formatKiBps(null))
        assertEquals("Unlimited", Bandwidth.formatKiBps(0))
        assertEquals("Unlimited", Bandwidth.formatKiBps(-3))
        assertEquals("512 KiB/s", Bandwidth.formatKiBps(512))

        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        assertEquals(
            "Upload 512 KiB/s (mobile 128 KiB/s) · Download 256 KiB/s (mobile 64 KiB/s)",
            Bandwidth.settingsSummary(settings),
        )
        val overridden = rule(upload = 1000, download = 0, meteredUpload = null, meteredDownload = 32)
        assertEquals(
            "Upload 1000 KiB/s (mobile 128 KiB/s) · Download Unlimited (mobile 32 KiB/s)",
            Bandwidth.ruleSummary(overridden, settings),
        )
        assertTrue(Bandwidth.hasRuleOverrides(overridden))
        assertFalse(Bandwidth.hasRuleOverrides(rule()))
        assertNull(Bandwidth.chipSummary(null, AppSettings()))
        assertNotNull(Bandwidth.chipSummary(overridden, settings))
        assertTrue(Bandwidth.chipSummary(overridden, settings)!!.startsWith("Bandwidth: "))
    }

    @Test
    fun ruleIdentityIgnoresAllBandwidthLimitFields() {
        val base = rule()
        val changed = base.copy(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 999,
        )
        assertTrue(RuleIdentity.sameIdentity(base, changed))
        assertTrue(RuleIdentity.sameIdentity(changed, base.copy(uploadLimitKiBps = 0)))
    }

    @Test
    fun clientConfigCarriesBandwidthRatesAndProfileDefaultsToUnlimited() {
        val profile = ServerProfile("p1", "Home", "https://dav.example.com/dav", "me", "enc")
        val base = WebDavClientConfig.fromProfile(profile, "pw")
        assertEquals(0L, base.uploadLimitBytesPerSec)
        assertEquals(0L, base.downloadLimitBytesPerSec)
        val limited = base.copy(uploadLimitBytesPerSec = 8192L, downloadLimitBytesPerSec = 4096L)
        assertEquals(8192L, limited.uploadLimitBytesPerSec)
        assertEquals(4096L, limited.downloadLimitBytesPerSec)
        assertNotNull(limited.create())
    }

    // ---- Rate limiter --------------------------------------------------------

    @Test
    fun unlimitedLimiterDoesNotSleepOrAllocateRateState() {
        val time = FakeTime()
        val limiter = BandwidthLimiter(0L, clockNanos = time.clock, sleepNanos = time.sleep)
        assertFalse(limiter.isLimited)
        assertEquals(0L, limiter.bytesPerSecond)
        assertEquals(0L, limiter.burstBytes)
        limiter.acquire(Long.MAX_VALUE)
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
        assertNull(BandwidthLimiter.forRate(0L, clockNanos = time.clock, sleepNanos = time.sleep))
        assertNull(BandwidthLimiter.forRate(-5L, clockNanos = time.clock, sleepNanos = time.sleep))
        assertNotNull(BandwidthLimiter.forRate(100L, clockNanos = time.clock, sleepNanos = time.sleep))
    }

    @Test
    fun tokenBucketAllowsBurstThenPacesAtConfiguredRate() {
        val (limiter, time) = limiter(1024L)
        assertEquals(1024L, limiter.burstBytes)
        limiter.acquire(1024L)
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
        limiter.acquire(1024L)
        // 1024 bytes at 1024 B/s = exactly 1 second, in <=50 ms chunks.
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals(20, time.sleeps.size)
        assertTrue(time.sleeps.all { it <= BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS })
        assertEquals(1_000_000_000L, time.sleeps.sum())
        limiter.acquire(512L)
        assertEquals(1_500_000_000L, time.nowNanos)
        limiter.acquire(0L)
        limiter.acquire(-10L)
        assertEquals(1_500_000_000L, time.nowNanos)
    }

    @Test
    fun burstCapIsConfigurableAndBoundedByOneSecondOfRate() {
        // Default burst is min(rate, 64 KiB).
        val (fast, fastTime) = limiter(1024L * 1024L)
        assertEquals(64L * 1024L, fast.burstBytes)
        fast.acquire(64L * 1024L)
        assertTrue(fastTime.sleeps.isEmpty())
        fast.acquire(1024L)
        // 1 KiB at 1 MiB/s = 976562.5 ns, rounded up to the next nanosecond.
        assertEquals(976_563L, fastTime.nowNanos)

        // Custom burst cap lower than one second of rate.
        val (smallBurst, smallTime) = limiter(10_000L, burst = 500L)
        assertEquals(500L, smallBurst.burstBytes)
        smallBurst.acquire(500L)
        assertTrue(smallTime.sleeps.isEmpty())
        smallBurst.acquire(500L)
        assertEquals(50_000_000L, smallTime.nowNanos)

        // Very low rate (< default burst cap) has a proportional burst.
        val (tiny, tinyTime) = limiter(10L)
        assertEquals(10L, tiny.burstBytes)
        tiny.acquire(10L)
        assertTrue(tinyTime.sleeps.isEmpty())
        tiny.acquire(1L)
        assertEquals(100_000_000L, tinyTime.nowNanos)
    }

    @Test
    fun tinyRateAndLargeChunkPaceAccuratelyWithoutOverflow() {
        val (limiter, time) = limiter(100L)
        assertEquals(100L, limiter.burstBytes)
        limiter.acquire(450L)
        // (450 - 100) bytes / 100 B/s = 3.5 seconds.
        assertEquals(3_500_000_000L, time.nowNanos)
        assertTrue(time.sleeps.all { it in 1L..BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS })
        assertEquals(70, time.sleeps.size)
    }

    @Test
    fun acquireLargerThanInternalChunkIsSplitAndOverflowSafe() {
        val (limiter, time) = limiter(1024L * 1024L, burst = 64L * 1024L)
        val bytes = 2L * 1024L * 1024L
        limiter.acquire(bytes)
        // (2 MiB - 64 KiB burst) / 1 MiB/s = 1.9375 seconds.
        assertEquals(1_937_500_000L, time.nowNanos)
        assertTrue(time.sleeps.isNotEmpty())
    }

    @Test
    fun limiterIsSharedAcrossSequentialStreams() {
        val (limiter, time) = limiter(1024L)
        val out1 = ThrottledOutputStream(ByteArrayOutputStream(), limiter)
        out1.write(ByteArray(1024))
        assertTrue(time.sleeps.isEmpty())
        val out2 = ThrottledOutputStream(ByteArrayOutputStream(), limiter)
        out2.write(ByteArray(1024))
        // Second stream shares the first stream's bucket debt: 1 second total.
        assertEquals(1_000_000_000L, time.nowNanos)
    }

    private fun ceilDiv(a: Long, b: Long): Long = a / b + if (a % b > 0L) 1L else 0L

    @Test
    fun concurrentCallersShareAggregateRateDeterministically() {
        // Deterministic fake-clock concurrency test: both callers reserve at
        // clock 0 and then block in the injected sleep until both have reserved.
        // No tight real-time thresholds, so this cannot flake under load.
        val rate = 512L * 1024L
        val burst = 1024L
        val bytes = 32L * 1024L
        val sleepStarted = CountDownLatch(2)
        val release = CountDownLatch(1)
        val totalsByThread = ConcurrentHashMap<String, Long>()
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = rate,
            maxBurstBytes = burst,
            clockNanos = { 0L },
            sleepNanos = { nanos ->
                val id = Thread.currentThread().name
                totalsByThread.merge(id, nanos) { a, b -> a + b }
                sleepStarted.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            },
        )
        val start = CountDownLatch(1)
        val failures = ConcurrentHashMap.newKeySet<Throwable>()
        val threads = List(2) {
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    limiter.acquire(bytes)
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        assertTrue("both callers should enter sleep", sleepStarted.await(5, TimeUnit.SECONDS))
        release.countDown()
        threads.forEach { it.join(5_000L) }
        assertTrue("thread failures: $failures", failures.isEmpty())
        assertTrue("threads did not finish", threads.none { it.isAlive })

        val nanosPerSecond = BandwidthLimiter.NANOS_PER_SECOND
        val expectedFirst = ceilDiv((bytes - burst) * nanosPerSecond, rate)
        val expectedSecond = ceilDiv((2 * bytes - burst) * nanosPerSecond, rate)
        assertEquals(listOf(expectedFirst, expectedSecond), totalsByThread.values.sorted())
        // The slower waiter's wait is the aggregate pacing for all 64 KiB.
        assertEquals(expectedSecond, totalsByThread.values.max())
    }

    @Test
    fun cancellationPredicateStopsSleepingEarly() {
        val time = FakeTime()
        var cancelled = false
        var sleepCalls = 0
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = 1024L,
            clockNanos = time.clock,
            sleepNanos = { nanos ->
                time.sleeps += nanos
                time.nowNanos += nanos
                sleepCalls++
                if (sleepCalls == 3) cancelled = true
            },
            cancelled = { cancelled },
        )
        limiter.acquire(1024L)
        try {
            limiter.acquire(1024L)
            fail("expected cancellation")
        } catch (_: InterruptedIOException) {
            // expected
        }
        assertEquals(3, time.sleeps.size)
        assertEquals(150_000_000L, time.nowNanos)
    }

    @Test
    fun abortedWaitRefundsDebtSoReusedLimiterPacesNextTransferCorrectly() {
        val time = FakeTime()
        var cancelled = false
        var sleepCalls = 0
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = 1024L,
            clockNanos = time.clock,
            sleepNanos = { nanos ->
                time.sleeps += nanos
                time.nowNanos += nanos
                sleepCalls++
                if (sleepCalls == 3) cancelled = true
            },
            cancelled = { cancelled },
        )
        limiter.acquire(1024L) // consume burst
        var aborted = false
        try {
            limiter.acquire(1024L)
        } catch (_: InterruptedIOException) {
            aborted = true
        }
        assertTrue(aborted)
        assertEquals(150_000_000L, time.nowNanos)
        val sleepsBeforeNext = time.sleeps.size
        cancelled = false
        limiter.acquire(1024L)
        // The aborted transfer's reserved debt was refunded; only the 150 ms
        // already elapsed plus the new 1024-byte transfer are paced (1 s total).
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals(850_000_000L, time.sleeps.drop(sleepsBeforeNext).sum())
    }

    @Test
    fun throwingSleepRefundsReservedDebtWithoutDoubleCharging() {
        val time = FakeTime()
        var failNextSleep = true
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = 1024L,
            clockNanos = time.clock,
            sleepNanos = { nanos ->
                if (failNextSleep) {
                    failNextSleep = false
                    throw InterruptedIOException("boom")
                }
                time.sleeps += nanos
                time.nowNanos += nanos
            },
        )
        limiter.acquire(1024L) // consume burst
        var failed = false
        try {
            limiter.acquire(1024L)
        } catch (_: InterruptedIOException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(0L, time.nowNanos)
        limiter.acquire(1024L)
        // Failed wait did not charge future transfers: exactly one second.
        assertEquals(1_000_000_000L, time.nowNanos)
    }

    @Test
    fun releasePredicateStopsWaitPromptlyAndRefundsUnservedDebt() {
        val time = FakeTime()
        var released = false
        var sleepCalls = 0
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = 1024L,
            clockNanos = time.clock,
            sleepNanos = { nanos ->
                time.sleeps += nanos
                time.nowNanos += nanos
                sleepCalls++
                if (sleepCalls == 3) released = true
            },
            released = { released },
        )
        limiter.acquire(1024L) // consume burst
        limiter.acquire(1024L) // release after 3 slices -> returns normally
        assertEquals(150_000_000L, time.nowNanos)
        assertTrue("released wait must stop without full sleep", time.sleeps.size == 3)
        released = false
        limiter.acquire(1024L)
        // Unserved debt was refunded; the resumed limiter does not double-charge.
        assertEquals(1_150_000_000L, time.nowNanos)
    }

    @Test
    fun interruptedSleepRestoresInterruptFlagAndThrowsIoException() {
        val limiter = BandwidthLimiter(
            requestedBytesPerSecond = 1024L,
            clockNanos = { 0L },
            sleepNanos = { throw InterruptedException("stop") },
        )
        limiter.acquire(1024L)
        try {
            limiter.acquire(1024L)
            fail("expected interruption")
        } catch (_: InterruptedIOException) {
            // expected
        }
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted() // clear for the shared test thread
    }

    @Test
    fun preInterruptedThreadFailsWaitWithoutSleeping() {
        val time = FakeTime()
        val (limiter, _) = limiter(1024L, time = time)
        limiter.acquire(1024L)
        Thread.currentThread().interrupt()
        try {
            limiter.acquire(1024L)
            fail("expected interruption")
        } catch (_: InterruptedIOException) {
            // expected
        }
        assertTrue(time.sleeps.isEmpty())
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted()
    }

    // ---- Java IO stream wrappers ---------------------------------------------

    private class RecordingOutputStream : ByteArrayOutputStream() {
        var flushes = 0
        var closed = false

        override fun flush() {
            flushes++
            super.flush()
        }

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class RecordingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false

        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun throttledOutputStreamPacesSingleAndArrayWritesAndPropagatesLifecycle() {
        val (limiter, time) = limiter(1024L)
        val delegate = RecordingOutputStream()
        val out = ThrottledOutputStream(delegate, limiter)
        out.write(1)
        assertTrue(time.sleeps.isEmpty())
        val chunk = ByteArray(1023) { (it % 251).toByte() }
        out.write(chunk)
        assertTrue(time.sleeps.isEmpty())
        val second = ByteArray(1024) { 7 }
        out.write(second)
        assertEquals(1_000_000_000L, time.nowNanos)
        out.write(second, 0, 0)
        assertEquals(1_000_000_000L, time.nowNanos)
        out.flush()
        out.close()
        assertEquals(1, delegate.flushes)
        assertTrue(delegate.closed)
        val expected = ByteArray(2048)
        expected[0] = 1
        chunk.copyInto(expected, 1)
        second.copyInto(expected, 1024)
        assertArrayEquals(expected, delegate.toByteArray())
    }

    @Test
    fun throttledInputStreamPacesReadsAndPropagatesSkipAndClose() {
        val (limiter, time) = limiter(1024L)
        val bytes2 = ByteArray(2049) { it.toByte() }
        val delegate2 = RecordingInputStream(bytes2)
        val input2 = ThrottledInputStream(delegate2, limiter)
        assertEquals(1L, input2.skip(1L))
        assertTrue(time.sleeps.isEmpty())
        assertEquals(bytes2[1].toInt() and 0xFF, input2.read())
        val target = ByteArray(1022)
        var read = 0
        while (read < target.size) {
            val n = input2.read(target, read, target.size - read)
            if (n < 0) break
            read += n
        }
        assertEquals(target.size, read)
        // Bytes actually read within the 1024-byte burst are free.
        assertTrue(time.sleeps.isEmpty())
        assertEquals(bytes2[1024].toInt() and 0xFF, input2.read())
        val rest = ByteArray(1024)
        assertEquals(1024, input2.read(rest))
        // skip(1) above is paced too: 1 + 1 + 1022 + 1 + 1024 = 2049 bytes
        // consumed against a 1024-byte burst -> 1025 paced bytes.
        assertEquals(1_000_976_563L, time.nowNanos)
        assertEquals(-1, input2.read())
        input2.close()
        assertTrue(delegate2.closed)
    }

    @Test
    fun throttledOutputStreamValidatesBoundsBeforeSleepOrDelegate() {
        val (limiter, time) = limiter(1024L)
        val delegate = RecordingOutputStream()
        val out = ThrottledOutputStream(delegate, limiter)
        val bytes = ByteArray(4)
        val invalid = listOf(
            -1 to 1,
            -1 to 0,
            0 to -1,
            1 to -1,
            5 to 0,
            0 to 5,
            3 to 2,
            Int.MAX_VALUE to 1,
            1 to Int.MAX_VALUE,
        )
        for ((off, len) in invalid) {
            try {
                out.write(bytes, off, len)
                fail("expected IndexOutOfBoundsException for off=$off len=$len")
            } catch (_: IndexOutOfBoundsException) {
                // expected
            }
        }
        assertTrue("bounds errors must not sleep", time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
        assertEquals(0, delegate.size())
        out.write(bytes, 4, 0) // valid zero-length write at end
        out.write(bytes, 0, 0)
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0, delegate.size())

        val first = ByteArray(1024)
        out.write(first, 0, first.size) // within burst
        assertTrue(time.sleeps.isEmpty())
        out.write(ByteArray(1024), 0, 1024) // paced
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals(2048, delegate.size())
    }

    @Test
    fun throttledInputStreamSkipIsPacedAndMarkResetDelegatesWithRepacing() {
        val (skipLimiter, skipTime) = limiter(1024L)
        val skipDelegate = RecordingInputStream(ByteArray(4096) { (it % 251).toByte() })
        val skipInput = ThrottledInputStream(skipDelegate, skipLimiter)
        assertEquals(1024L, skipInput.skip(1024L)) // consumes burst
        assertTrue(skipTime.sleeps.isEmpty())
        assertEquals(3072, skipInput.available())
        assertEquals(1024L, skipInput.skip(1024L)) // must pace skipped bytes
        assertEquals(1_000_000_000L, skipTime.nowNanos)
        assertTrue(skipTime.sleeps.all { it in 1L..BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS })
        assertEquals(0L, skipInput.skip(0L))
        skipInput.close()
        assertTrue(skipDelegate.closed)

        val (markLimiter, markTime) = limiter(1024L)
        val markDelegate = RecordingInputStream(ByteArray(2048) { (it % 241).toByte() })
        val markInput = ThrottledInputStream(markDelegate, markLimiter)
        assertTrue(markInput.markSupported())
        markInput.mark(2048)
        val first = ByteArray(512)
        assertEquals(512, markInput.read(first))
        markInput.reset()
        val again = ByteArray(512)
        assertEquals(512, markInput.read(again))
        assertArrayEquals(first, again)
        // 512 + 512 re-read bytes fit inside the 1024-byte burst; reset never
        // bypasses pacing because re-reads are charged again.
        assertTrue(markTime.sleeps.isEmpty())
        val extra = ByteArray(1)
        assertEquals(1, markInput.read(extra))
        assertEquals(976_563L, markTime.nowNanos)
        assertTrue(markTime.sleeps.isNotEmpty())
        markInput.close()
        assertTrue(markDelegate.closed)
    }

    @Test
    fun streamWrappersBypassWhenUnlimitedOrNull() {
        val time = FakeTime()
        val array = ByteArray(50_000) { (it % 127).toByte() }
        val outDelegate = ByteArrayOutputStream()
        val out = ThrottledOutputStream(
            outDelegate,
            BandwidthLimiter(0L, clockNanos = time.clock, sleepNanos = time.sleep),
        )
        out.write(array)
        assertArrayEquals(array, outDelegate.toByteArray())
        val input = ThrottledInputStream(ByteArrayInputStream(array), null)
        assertArrayEquals(array, input.readBytes())
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
    }

    // ---- Engine effective limit resolution -----------------------------------

    @Test
    fun enginePassesEffectiveLimitsForUnmeteredAndMeteredRuns() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY).copy(
            uploadLimitKiBps = 1000,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = null,
            meteredDownloadLimitKiBps = 0,
        )
        f.setState(listOf(rule))
        f.store.state = f.store.state.copy(
            settings = AppSettings(
                uploadLimitKiBps = 512,
                downloadLimitKiBps = 256,
                meteredUploadLimitKiBps = 128,
                meteredDownloadLimitKiBps = 64,
            ),
        )
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        val captured = mutableListOf<Bandwidth.EffectiveLimits>()
        val deps = EngineDeps(
            store = f.store,
            fs = f.fs,
            remotes = object : RemoteFactory {
                override fun create(profile: ServerProfile, password: String): RemoteApi = f.remote
                override fun create(
                    profile: ServerProfile,
                    password: String,
                    limits: Bandwidth.EffectiveLimits,
                ): RemoteApi {
                    captured += limits
                    return f.remote
                }
            },
            secrets = f.secrets,
            clock = EngineClock { f.now },
        )
        val engine = SyncEngine(deps)
        val unmetered = runBlocking { engine.runAll(meteredNetwork = false) }
        assertEquals(1, unmetered.uploaded)
        assertEquals(0, unmetered.errors)
        assertEquals(
            listOf(
                Bandwidth.EffectiveLimits(
                    uploadBytesPerSec = 1000L * 1024,
                    downloadBytesPerSec = 0L,
                ),
            ),
            captured,
        )

        // Second run on a metered network uses the mobile profile: metered
        // upload inherits 128 KiB/s; metered download explicit 0 override wins.
        val metered = runBlocking { engine.runAll(meteredNetwork = true) }
        assertEquals(0, metered.errors)
        assertEquals(2, captured.size)
        assertEquals(
            Bandwidth.EffectiveLimits(
                uploadBytesPerSec = 128L * 1024,
                downloadBytesPerSec = 0L,
            ),
            captured.last(),
        )
        assertArrayEquals("hello".toByteArray(), f.remote.files["sync/a.txt"])
    }

    // ---- Engine pause/cancel/worker integration -----------------------------

    private class ThrottledRemote(
        private val delegate: RemoteApi,
        private val uploadLimiter: BandwidthLimiter?,
        private val downloadLimiter: BandwidthLimiter?,
    ) : RemoteApi by delegate {
        private fun throttleUpload(body: RequestBody): RequestBody =
            uploadLimiter?.let { body.withBandwidthLimit(it) } ?: body

        private fun throttleRange(result: RangeGetResult): RangeGetResult = when (result) {
            is RangeGetResult.Full -> result.copy(
                body = downloadLimiter?.let { result.body.withBandwidthLimit(it) } ?: result.body,
            )
            is RangeGetResult.Partial -> result.copy(
                body = downloadLimiter?.let { result.body.withBandwidthLimit(it) } ?: result.body,
            )
            else -> result
        }

        override fun put(remoteRelativePath: String, body: RequestBody) =
            delegate.put(remoteRelativePath, throttleUpload(body))

        override fun putWithChecksum(remoteRelativePath: String, body: RequestBody) =
            delegate.putWithChecksum(remoteRelativePath, throttleUpload(body))

        override fun putWithProgress(remoteRelativePath: String, body: RequestBody, onProgress: (Long) -> Unit) =
            delegate.putWithProgress(remoteRelativePath, throttleUpload(body), onProgress)

        override fun putWithProgressAndChecksum(
            remoteRelativePath: String,
            body: RequestBody,
            onProgress: (Long) -> Unit,
        ) = delegate.putWithProgressAndChecksum(remoteRelativePath, throttleUpload(body), onProgress)

        override fun putReplace(
            remoteRelativePath: String,
            body: RequestBody,
            ifMatchEtag: String?,
        ) = delegate.putReplace(remoteRelativePath, throttleUpload(body), ifMatchEtag)

        override fun putReplaceWithChecksum(
            remoteRelativePath: String,
            body: RequestBody,
            ifMatchEtag: String?,
        ) = delegate.putReplaceWithChecksum(remoteRelativePath, throttleUpload(body), ifMatchEtag)

        override fun putReplaceWithProgress(
            remoteRelativePath: String,
            body: RequestBody,
            ifMatchEtag: String?,
            onProgress: (Long) -> Unit,
        ) = delegate.putReplaceWithProgress(remoteRelativePath, throttleUpload(body), ifMatchEtag, onProgress)

        override fun putReplaceWithProgressAndChecksum(
            remoteRelativePath: String,
            body: RequestBody,
            ifMatchEtag: String?,
            onProgress: (Long) -> Unit,
        ) = delegate.putReplaceWithProgressAndChecksum(
            remoteRelativePath, throttleUpload(body), ifMatchEtag, onProgress,
        )

        override fun openGet(remoteRelativePath: String): ResponseBody {
            val body = delegate.openGet(remoteRelativePath)
            return downloadLimiter?.let { body.withBandwidthLimit(it) } ?: body
        }

        override fun openGetRange(
            remoteRelativePath: String,
            offset: Long,
            ifMatchEtag: String?,
            ifRangeEtag: String?,
            expectedEtag: String?,
        ): RangeGetResult = throttleRange(
            delegate.openGetRange(remoteRelativePath, offset, ifMatchEtag, ifRangeEtag, expectedEtag),
        )

        override fun openGetRangeWithProgress(
            remoteRelativePath: String,
            offset: Long,
            ifMatchEtag: String?,
            ifRangeEtag: String?,
            expectedEtag: String?,
            onProgress: (Long) -> Unit,
        ): RangeGetResult = throttleRange(
            delegate.openGetRangeWithProgress(
                remoteRelativePath, offset, ifMatchEtag, ifRangeEtag, expectedEtag, onProgress,
            ),
        )
    }

    private fun throttledDeps(
        f: EngineFixture,
        time: FakeTime,
        onSleep: (() -> Unit)? = null,
        capturedRuntime: MutableList<BandwidthRuntime>? = null,
    ): EngineDeps = EngineDeps(
        store = f.store,
        fs = f.fs,
        remotes = object : RemoteFactory {
            override fun create(profile: ServerProfile, password: String): RemoteApi =
                create(profile, password, Bandwidth.EffectiveLimits(), BandwidthRuntime.NONE)

            override fun create(
                profile: ServerProfile,
                password: String,
                limits: Bandwidth.EffectiveLimits,
            ): RemoteApi = create(profile, password, limits, BandwidthRuntime.NONE)

            override fun create(
                profile: ServerProfile,
                password: String,
                limits: Bandwidth.EffectiveLimits,
                runtime: BandwidthRuntime,
            ): RemoteApi {
                capturedRuntime?.add(runtime)
                fun sleeper(): (Long) -> Unit = { nanos ->
                    time.sleeps += nanos
                    time.nowNanos += nanos
                    onSleep?.invoke()
                }
                val upload = BandwidthLimiter.forRate(
                    limits.uploadBytesPerSec,
                    clockNanos = time.clock,
                    sleepNanos = sleeper(),
                    // Model production WebDavClient upload safety: cancel and
                    // pause both release pacing, never abort mid-PUT.
                    cancelled = { false },
                    released = { runtime.released() || runtime.cancelled() },
                )
                val download = BandwidthLimiter.forRate(
                    limits.downloadBytesPerSec,
                    clockNanos = time.clock,
                    sleepNanos = sleeper(),
                    cancelled = runtime.cancelled,
                    released = runtime.released,
                )
                return ThrottledRemote(f.remote, upload, download)
            }
        },
        secrets = f.secrets,
        clock = EngineClock { f.now },
    )

    @Test
    fun engineManualPauseDuringThrottledUploadFinishesCompleteFileAtBoundary() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            .copy(uploadLimitKiBps = 32)
        f.setState(listOf(rule))
        val first = ByteArray(64 * 1024) { (it % 251).toByte() }
        val second = ByteArray(64 * 1024) { 7 }
        f.fs.addFile(root, "a.bin", first, modified = 500L)
        f.fs.addFile(root, "b.bin", second, modified = 500L)
        val time = FakeTime()
        val control = TransferControl()
        val capturedRuntime = mutableListOf<BandwidthRuntime>()
        val deps = throttledDeps(
            f, time,
            onSleep = { if (!control.isPaused) control.requestPause() },
            capturedRuntime = capturedRuntime,
        )
        val summary = SyncEngine(deps, control = control).runAll()

        assertTrue(summary.paused)
        assertFalse(summary.cancelled)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.errors)
        // The in-flight PUT completed whole and intact (no partial remote
        // object), then the engine stopped before the second file.
        assertArrayEquals(first, f.remote.files["sync/a.bin"])
        assertFalse(f.remote.files.containsKey("sync/b.bin"))
        assertEquals(listOf("a.bin"), f.store.state.syncedFiles.map { it.relativePath })
        assertTrue("pause should interrupt throttled wait", time.sleeps.isNotEmpty())
        assertTrue(
            "pause must release pacing promptly: ${time.nowNanos}ns",
            time.nowNanos <= BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS,
        )
        val runtime = capturedRuntime.single()
        assertTrue(runtime.released())
        assertFalse(runtime.cancelled())
        control.requestResume()
        assertFalse(runtime.released())
    }

    @Test
    fun engineManualCancelDuringThrottledDownloadFinishesCompleteFileAtBoundary() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            .copy(downloadLimitKiBps = 32)
        f.setState(listOf(rule))
        val payload = ByteArray(64 * 1024) { (it % 241).toByte() }
        f.remote.addFile("sync/a.bin", payload, modified = 500L)
        f.remote.addFile("sync/b.bin", ByteArray(64 * 1024) { 9 }, modified = 500L)
        val time = FakeTime()
        val control = TransferControl()
        val capturedRuntime = mutableListOf<BandwidthRuntime>()
        val deps = throttledDeps(
            f, time,
            onSleep = { if (!control.isCancelled) control.requestCancel() },
            capturedRuntime = capturedRuntime,
        )
        val summary = SyncEngine(deps, control = control).runAll()

        assertTrue(summary.cancelled)
        assertFalse(summary.paused)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        val downloaded = f.fs.children(root).single { it.name == "a.bin" } as FakeLocalFs.Node
        assertArrayEquals(payload, downloaded.content)
        assertFalse(f.fs.children(root).any { it.name == "b.bin" })
        // No partial temp/resume sidecar left behind by the released download.
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-") })
        val record = f.store.state.syncedFiles.single()
        assertEquals("a.bin", record.relativePath)
        assertEquals(payload.size.toLong(), record.localSize)
        assertEquals(payload.size.toLong(), record.remoteSize)
        assertTrue(time.sleeps.isNotEmpty())
        assertTrue(
            "cancel must release pacing promptly: ${time.nowNanos}ns",
            time.nowNanos <= BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS,
        )
        val runtime = capturedRuntime.single()
        assertTrue(runtime.released())
        assertFalse(runtime.cancelled())
    }

    @Test
    fun engineWorkerCancellationReleasesThrottledUploadAndPersistsCompleteFile() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            .copy(uploadLimitKiBps = 32)
        f.setState(listOf(rule))
        val payload = ByteArray(64 * 1024) { (it % 239).toByte() }
        f.fs.addFile(root, "a.bin", payload, modified = 500L)
        val time = FakeTime()
        val workerJob = Job()
        val capturedRuntime = mutableListOf<BandwidthRuntime>()
        val deps = throttledDeps(
            f, time,
            onSleep = { if (!workerJob.isCancelled) workerJob.cancel() },
            capturedRuntime = capturedRuntime,
        )
        val engine = SyncEngine(deps)
        val completed = CompletableDeferred<Result<RunSummary>>()
        val child = launch(workerJob) {
            completed.complete(runCatching { engine.runAll() })
        }
        val outcome = completed.await()
        child.join()

        assertTrue(outcome.isFailure)
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertArrayEquals(payload, f.remote.files["sync/a.bin"])
        val record = f.store.state.syncedFiles.single()
        assertEquals("a.bin", record.relativePath)
        assertTrue("worker cancellation should interrupt throttled wait", time.sleeps.isNotEmpty())
        assertTrue(
            "worker cancellation must release pacing promptly: ${time.nowNanos}ns",
            time.nowNanos <= 250_000_000L,
        )
        val runtime = capturedRuntime.single()
        assertTrue(runtime.cancelled())
        assertFalse("worker job cancel is hard-cancel, not control pause", runtime.released())
    }

    @Test
    fun engineThrottlesPlainUploadAndComposesDigestSetChecksumQuota() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
            .copy(uploadLimitKiBps = 32)
        f.setState(listOf(rule))
        val payload = ByteArray(64 * 1024) { (it % 247).toByte() }
        f.fs.addFile(root, "a.bin", payload, modified = 500L)
        val wire = payload.size.toLong()
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = wire * 2, usedBytes = 0L)
        f.remote.putResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val time = FakeTime()
        val summary = SyncEngine(throttledDeps(f, time)).runAll()

        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertArrayEquals(payload, f.remote.files["sync/a.bin"])
        val record = f.store.state.syncedFiles.single()
        assertEquals(wire, record.remoteSize)
        assertNotNull(record.localHash)
        assertTrue("plain upload should be paced", time.sleeps.isNotEmpty())
        // 64 KiB at 32 KiB/s with 32 KiB burst = ~1 s (chunk rounding <= 1 ms).
        assertTrue(
            "expected ~1s pacing for plain upload, got ${time.nowNanos}",
            time.nowNanos in 999_000_000L..1_001_000_000L,
        )
    }

    @Test
    fun engineThrottlesEncryptedUploadByCiphertextAndComposesQuotaChecksum() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val passphrase = "bandwidth-pass"
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY,
            remotePath = "vault",
            encryption = true,
            passphrase = passphrase,
        ).copy(uploadLimitKiBps = 1)
        f.setState(listOf(rule))
        val plain = ByteArray(1024) { (it % 251).toByte() }
        f.fs.addFile(root, "a.txt", plain, modified = 500L)
        val wire = FileCrypto.encryptedSize(plain.size.toLong())
        assertTrue("ciphertext ($wire) must exceed the plaintext burst", wire > 1024L)
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = wire * 2, usedBytes = 0L)
        f.remote.putResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val time = FakeTime()
        val deps = throttledDeps(f, time)
        val summary = SyncEngine(deps).runAll()

        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        val stored = f.remote.files["vault/a.txt.enc"]!!
        assertEquals(wire, stored.size.toLong())
        assertEquals("a.txt", f.store.state.syncedFiles.single().relativePath)
        assertEquals(wire, f.store.state.syncedFiles.single().remoteSize)
        assertTrue("encrypted upload must pace ciphertext bytes", time.sleeps.isNotEmpty())
        val rate = 1024L
        val expectedMin = ((wire - 1024L) * BandwidthLimiter.NANOS_PER_SECOND) / rate
        assertTrue(
            "pace time should reflect ciphertext size: ${time.nowNanos} < $expectedMin",
            time.nowNanos >= expectedMin,
        )
        assertTrue(
            "pace time should not wildly exceed ciphertext pacing: ${time.nowNanos}",
            time.nowNanos <= expectedMin + 1_000_000L + time.sleeps.size,
        )
        assertTrue(time.sleeps.all { it in 1L..BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS })
    }

    @Test
    fun verificationGetUsesConfiguredDownloadBandwidthLimiter() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            .copy(downloadLimitKiBps = 32)
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        f.fs.addFile(root, "a.bin", payload, modified = 500L)
        f.remote.addFile("sync/a.bin", payload, modified = 500L)
        f.setState(listOf(rule), settings = AppSettings(verifyRemoteContent = true))
        val time = FakeTime()
        val deps = throttledDeps(f, time)

        val summary = SyncEngine(deps).runAll()

        assertEquals(0, summary.errors)
        assertEquals(0, summary.conflicts)
        assertEquals(1, f.remote.rangeGetCalls.size)
        assertEquals("BASELINE", f.store.state.syncedFiles.single().direction)
        assertTrue("verification GET must be paced by the download limiter", time.sleeps.isNotEmpty())
        assertTrue("verification GET must account pacing time", time.nowNanos > 0L)
        assertEquals(0L, f.store.state.runMetrics.last().bytesDownloaded)
    }

    @Test
    fun engineResolveConflictsPassesMeteredBandwidthLimits() {
        fun capturedLimits(metered: Boolean): List<Bandwidth.EffectiveLimits> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync").copy(
                uploadLimitKiBps = 1000,
                downloadLimitKiBps = 0,
                meteredUploadLimitKiBps = 128,
                meteredDownloadLimitKiBps = 0,
            )
            f.setState(listOf(rule))
            f.store.state = f.store.state.copy(
                settings = AppSettings(
                    uploadLimitKiBps = 512,
                    downloadLimitKiBps = 256,
                    meteredUploadLimitKiBps = 64,
                    meteredDownloadLimitKiBps = 32,
                ),
            )
            val localNode = f.fs.addFile(root, "c.txt", "abc".toByteArray(), modified = 500L)
            f.remote.addFile("sync/c.txt", "0123456789".toByteArray())
            f.store.setSynced(
                listOf(
                    f.record(
                        rule, localNode,
                        syncedAt = f.now - 1_000_000L,
                        remoteSize = 3,
                        localSize = 3,
                        localModified = 500L,
                    ),
                ),
            )
            val captured = mutableListOf<Bandwidth.EffectiveLimits>()
            val deps = EngineDeps(
                store = f.store,
                fs = f.fs,
                remotes = object : RemoteFactory {
                    override fun create(profile: ServerProfile, password: String): RemoteApi = f.remote
                    override fun create(
                        profile: ServerProfile,
                        password: String,
                        limits: Bandwidth.EffectiveLimits,
                    ): RemoteApi = f.remote
                    override fun create(
                        profile: ServerProfile,
                        password: String,
                        limits: Bandwidth.EffectiveLimits,
                        runtime: BandwidthRuntime,
                    ): RemoteApi {
                        captured += limits
                        return f.remote
                    }
                },
                secrets = f.secrets,
                clock = EngineClock { f.now },
            )
            val result = runBlocking {
                SyncEngine(deps).resolveConflicts(
                    ruleId = rule.id,
                    relativePaths = setOf("c.txt"),
                    choice = SyncEngine.ConflictChoice.KEEP_LOCAL,
                    meteredNetwork = metered,
                )
            }
            assertTrue("resolveConflicts failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, captured.size)
            return captured
        }
        val expectedRule = rule().copy(
            uploadLimitKiBps = 1000,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 0,
        )
        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 64,
            meteredDownloadLimitKiBps = 32,
        )
        assertEquals(
            listOf(Bandwidth.resolve(expectedRule, settings, meteredNetwork = true)),
            capturedLimits(true),
        )
        assertEquals(
            listOf(Bandwidth.resolve(expectedRule, settings, meteredNetwork = false)),
            capturedLimits(false),
        )
    }

    @Test
    fun productionRemoteFactoryWiresCredentialsLimitsAndRuntime() {
        val server = MockWebServer()
        server.start()
        try {
            val profile = ServerProfile(
                "p1", "Home", server.url("/dav/").toString(), "alice", "enc-pw",
            )
            val factory = productionRemoteFactory(FakeSecrets())
            val expectedAuth = "Basic " +
                Base64.getEncoder().encodeToString("alice:s3cret".toByteArray(Charsets.UTF_8))
            val payload = ByteArray(64 * 1024) { (it % 251).toByte() }

            val time = FakeTime()
            val runtime = BandwidthRuntime(
                released = { false },
                cancelled = { false },
                clockNanos = time.clock,
                sleepNanos = time.sleep,
            )
            val remote = factory.create(
                profile,
                "s3cret",
                Bandwidth.EffectiveLimits(
                    uploadBytesPerSec = 32L * 1024L,
                    downloadBytesPerSec = 0L,
                ),
                runtime,
            )
            server.enqueue(MockResponse().setResponseCode(201))
            remote.put("a.bin", payload.toRequestBody("application/octet-stream".toMediaType()))
            assertTrue(time.sleeps.isNotEmpty())
            assertTrue(time.sleeps.all { it in 1L..BandwidthLimiter.MAX_SLEEP_CHUNK_NANOS })
            assertTrue(
                "expected ~1s fake pacing for 64 KiB at 32 KiB/s, got ${time.nowNanos}",
                time.nowNanos in 999_000_000L..1_001_000_000L,
            )
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PUT", first.method)
            assertEquals(expectedAuth, first.getHeader("Authorization"))
            assertArrayEquals(payload, first.body.readByteArray())

            // Pause via runtime predicate is wired through the production
            // factory/config into the client limiter: no pacing waits occur.
            val control = TransferControl()
            control.requestPause()
            val pausedTime = FakeTime()
            val pausedRuntime = BandwidthRuntime(
                released = { control.isPaused || control.isCancelled },
                cancelled = { false },
                clockNanos = pausedTime.clock,
                sleepNanos = pausedTime.sleep,
            )
            val pausedRemote = factory.create(
                profile,
                "s3cret",
                Bandwidth.EffectiveLimits(uploadBytesPerSec = 32L * 1024L),
                pausedRuntime,
            )
            server.enqueue(MockResponse().setResponseCode(201))
            pausedRemote.put("b.bin", payload.toRequestBody("application/octet-stream".toMediaType()))
            assertTrue("paused runtime must bypass pacing: ${pausedTime.sleeps}", pausedTime.sleeps.isEmpty())
            assertEquals(0L, pausedTime.nowNanos)
            val second = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(expectedAuth, second.getHeader("Authorization"))
            assertArrayEquals(payload, second.body.readByteArray())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun syncViewModelNetworkMeteredHelperIsConservative() {
        assertTrue(SyncViewModel.networkMeteredFromState(false, true, true))
        assertTrue(SyncViewModel.networkMeteredFromState(true, false, true))
        assertTrue(SyncViewModel.networkMeteredFromState(true, true, false))
        assertTrue(SyncViewModel.networkMeteredFromState(true, true, null))
        assertFalse(SyncViewModel.networkMeteredFromState(true, true, true))
    }
}
