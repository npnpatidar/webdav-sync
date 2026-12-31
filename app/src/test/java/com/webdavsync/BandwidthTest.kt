package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.BandwidthLimiter
import com.webdavsync.sync.EngineClock
import com.webdavsync.sync.EngineDeps
import com.webdavsync.sync.RemoteApi
import com.webdavsync.sync.RemoteFactory
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.ThrottledInputStream
import com.webdavsync.sync.ThrottledOutputStream
import com.webdavsync.sync.WebDavClientConfig
import kotlinx.coroutines.runBlocking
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

    @Test
    fun concurrentCallersShareAggregateRate() {
        val real = BandwidthLimiter(requestedBytesPerSecond = 512L * 1024L, maxBurstBytes = 1024L)
        val start = System.nanoTime()
        val threads = List(2) {
            Thread {
                real.acquire(32L * 1024L)
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        // Combined 64 KiB minus ~1 KiB burst at 512 KiB/s ≈ 126 ms.
        assertTrue("aggregate limiter too fast: ${elapsedMs}ms", elapsedMs >= 90L)
        assertTrue("aggregate limiter unexpectedly slow: ${elapsedMs}ms", elapsedMs < 3_000L)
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
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals(-1, input2.read())
        input2.close()
        assertTrue(delegate2.closed)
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
}
