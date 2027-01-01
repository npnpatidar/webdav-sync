package com.webdavsync

import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferProgressTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransferProgressTest {

    private class FakeClock(var now: Long = 0L)

    @Test
    fun throttlesListenerToAtMostOncePerSecondWhileLatestIsAlwaysFresh() {
        val clock = FakeClock(10_000L)
        val emitted = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { clock.now },
            minUpdateIntervalMs = 1_000L,
            listener = { emitted += it },
        )
        tracker.startRun(1)
        assertEquals(1, emitted.size)
        assertEquals(SyncPhase.SCANNING, emitted.single().phase)
        tracker.startRule("r1", "Rule One", 1, 1, 0)
        tracker.plan(1, 1_000L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 1_000L)
        tracker.updateCurrentFileBytes(100L)
        assertEquals("throttled updates must not emit within the interval", 1, emitted.size)
        assertEquals(100L, tracker.latest().currentFileBytes)
        assertEquals(100L, tracker.latest().bytesTransferred)
        assertEquals("a.bin", tracker.latest().currentRelativePath)

        clock.now += 500L
        tracker.updateCurrentFileBytes(200L)
        assertEquals(1, emitted.size)

        clock.now += 500L
        tracker.updateCurrentFileBytes(300L)
        assertEquals(2, emitted.size)
        assertEquals(11_000L, emitted.last().updatedAtMs)
        assertEquals(300L, emitted.last().bytesTransferred)
        assertEquals(300L, emitted.last().speedBytesPerSec)

        clock.now += 1_000L
        tracker.updateCurrentFileBytes(1_000L)
        assertEquals(3, emitted.size)
        assertTrue(emitted.zipWithNext().all { (a, b) -> b.updatedAtMs - a.updatedAtMs >= 1_000L })
        assertEquals(500L, emitted.last().speedBytesPerSec)
    }

    @Test
    fun speedAndEtaMathUsesInjectedClockAndHandlesCompletionSummary() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, 2_000L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 1_000L)
        clock.now = 2_000L
        tracker.updateCurrentFileBytes(1_000L)
        val first = tracker.latest()
        assertEquals(500L, first.speedBytesPerSec) // 1000 bytes / 2 s
        assertEquals(2L, first.etaSeconds) // 1000 remaining / 500 B/s
        assertNotNull(first.filesCompleted)
        tracker.completeFile()
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(1_000L, tracker.latest().bytesTransferred)

        tracker.startFile(SyncPhase.DOWNLOADING, "b.bin", 1_000L)
        clock.now = 3_000L
        tracker.updateCurrentFileBytes(500L)
        val second = tracker.latest()
        assertEquals(1_500L, second.bytesTransferred)
        assertEquals(500L, second.speedBytesPerSec)
        assertEquals(1L, second.etaSeconds)
        tracker.completeFile()

        tracker.markDone(uploaded = 1, downloaded = 1, conflicts = 0, deletedExpired = 0, errors = 0)
        val done = tracker.latest()
        assertEquals(SyncPhase.DONE, done.phase)
        assertEquals(2_000L, done.bytesTransferred)
        assertEquals(2, done.filesCompleted)
        assertEquals(0L, done.etaSeconds)
        assertEquals(0L, done.speedBytesPerSec)
        assertEquals(1, done.uploaded)
        assertEquals(1, done.downloaded)
    }

    @Test
    fun unknownAndZeroTotalsNeverDivideByZeroOrShowMisleadingEta() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, null)
        tracker.startFile(SyncPhase.DOWNLOADING, "unknown.bin", null)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(250L)
        val unknown = tracker.latest()
        assertNull(unknown.bytesTotal)
        assertNull(unknown.etaSeconds)
        assertEquals(250L, unknown.speedBytesPerSec)
        tracker.completeFile(actualBytes = 500L)
        assertEquals(500L, tracker.latest().bytesTransferred)

        // Zero elapsed time and zero totals must not throw or produce negatives.
        val zeroClock = FakeClock(5_000L)
        val zero = TransferProgressTracker(clock = { zeroClock.now })
        zero.startRun(1)
        zero.startRule("r1", "Rule", 1, 1, 0)
        zero.plan(0, 0L)
        assertEquals(0L, zero.latest().bytesTotal)
        assertEquals(0L, zero.latest().etaSeconds)
        zero.startFile(SyncPhase.UPLOADING, "empty.bin", 0L)
        zero.completeFile()
        zero.markDone(errors = 0)
        assertEquals(SyncPhase.DONE, zero.latest().phase)

        // Same clock instant after a byte update: zero elapsed cannot divide by zero.
        val instant = TransferProgressTracker(clock = { zeroClock.now })
        instant.startRun(1)
        instant.startRule("r1", "Rule", 1, 1, 0)
        instant.plan(1, 100L)
        instant.startFile(SyncPhase.UPLOADING, "a.bin", 100L)
        instant.updateCurrentFileBytes(50L)
        val noElapsed = instant.latest()
        assertEquals(50L, noElapsed.bytesTransferred)
        assertEquals(0L, noElapsed.speedBytesPerSec)
        assertNull(noElapsed.etaSeconds)
    }

    @Test
    fun currentFileUpdatesErrorsAndFilesCompletedProgress() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(3, null)
        tracker.startFile(SyncPhase.UPLOADING, "ok.txt", 10L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(10L)
        tracker.completeFile()
        tracker.startFile(SyncPhase.DOWNLOADING, "bad.txt", 20L)
        clock.now = 2_000L
        tracker.updateCurrentFileBytes(5L)
        tracker.failFile()
        tracker.startFile(null, "gone.txt", 0L)
        tracker.completeFile(0L)
        tracker.addError()
        val snapshot = tracker.latest()
        assertEquals(3, snapshot.filesCompleted)
        assertEquals(3, snapshot.filesTotal)
        assertEquals(15L, snapshot.bytesTransferred)
        assertEquals(2, snapshot.errors)
        assertNull(snapshot.currentRelativePath)
        assertEquals(0L, snapshot.currentFileBytes)
    }

    @Test
    fun pauseResumePreservesProgressAndExcludesPausedTimeFromSpeed() {
        val clock = FakeClock(0L)
        val emitted = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(clock = { clock.now }, listener = { emitted += it })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 1_000L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 1_000L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(400L)
        assertEquals(400L, tracker.latest().speedBytesPerSec)
        assertEquals(2L, tracker.latest().etaSeconds)

        tracker.markPaused()
        val paused = tracker.latest()
        assertEquals(SyncPhase.PAUSED, paused.phase)
        assertEquals(400L, paused.bytesTransferred)
        assertNull(paused.etaSeconds)
        assertEquals(SyncPhase.PAUSED, emitted.last().phase)

        // Paused for 4 seconds; speed time must exclude that interval.
        clock.now = 5_000L
        tracker.markResumed()
        assertEquals(SyncPhase.UPLOADING, tracker.latest().phase)
        assertEquals(400L, tracker.latest().bytesTransferred)
        clock.now = 6_000L
        tracker.updateCurrentFileBytes(600L)
        val resumed = tracker.latest()
        assertEquals(300L, resumed.speedBytesPerSec) // 600 bytes / 2 active seconds
        assertEquals(2L, resumed.etaSeconds) // 400 remaining / 300 B/s -> ceil 2
    }

    @Test
    fun cancellationClearsActiveEtaAndKeepsCompletedCounts() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, 2_000L)
        tracker.startFile(SyncPhase.DOWNLOADING, "a.bin", 1_000L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(500L)
        tracker.completeFile()
        tracker.startFile(SyncPhase.DOWNLOADING, "b.bin", 1_000L)
        clock.now = 2_000L
        tracker.updateCurrentFileBytes(100L)
        tracker.markCancelled()
        val cancelled = tracker.latest()
        assertEquals(SyncPhase.CANCELLED, cancelled.phase)
        assertNull(cancelled.etaSeconds)
        assertEquals(0L, cancelled.speedBytesPerSec)
        assertNull(cancelled.currentRelativePath)
        assertEquals(1, cancelled.filesCompleted)
        assertEquals(1_100L, cancelled.bytesTransferred)
        // Resume after cancellation must not revive the run.
        tracker.markResumed()
        assertEquals(SyncPhase.CANCELLED, tracker.latest().phase)
    }

    @Test
    fun queueAndCurrentRuleFieldsTrackSequentialRules() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(3)
        val started = tracker.latest()
        assertEquals(3, started.rulesTotal)
        assertEquals(3, started.queuedRules)
        assertEquals(0, started.currentRuleIndex)
        tracker.startRule("r1", "One", 1, 3, 2)
        val first = tracker.latest()
        assertEquals("r1", first.ruleId)
        assertEquals("One", first.ruleName)
        assertEquals(1, first.currentRuleIndex)
        assertEquals(3, first.rulesTotal)
        assertEquals(2, first.queuedRules)
        tracker.startRule("r2", "Two", 2, 3, 1)
        val second = tracker.latest()
        assertEquals("r2", second.ruleId)
        assertEquals(2, second.currentRuleIndex)
        assertEquals(1, second.queuedRules)
    }

    @Test
    fun privacyRedactionStripsRuleAndPathOnlyWhenHidden() {
        val snapshot = SyncProgressSnapshot(
            phase = SyncPhase.UPLOADING,
            ruleId = "rule-id",
            ruleName = "Private Rule",
            currentRelativePath = "secret/folder/file.txt",
            filesCompleted = 1,
            filesTotal = 4,
            bytesTransferred = 100L,
            bytesTotal = 400L,
            speedBytesPerSec = 50L,
            etaSeconds = 6L,
            errors = 1,
        )
        val visible = snapshot.forNotification(hideContent = false)
        assertEquals(snapshot, visible)
        val hidden = snapshot.forNotification(hideContent = true)
        assertNull(hidden.ruleId)
        assertNull(hidden.ruleName)
        assertNull(hidden.currentRelativePath)
        assertEquals(1, hidden.filesCompleted)
        assertEquals(4, hidden.filesTotal)
        assertEquals(100L, hidden.bytesTransferred)
        assertEquals(400L, hidden.bytesTotal)
        assertEquals(50L, hidden.speedBytesPerSec)
        assertEquals(6L, hidden.etaSeconds)
        assertEquals(1, hidden.errors)
    }

    @Test
    fun markDonePreservesActualCompletedAndBytesAfterFailuresAndUnknownSizes() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(3, 1_000L)
        tracker.startFile(SyncPhase.UPLOADING, "ok.bin", 400L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(400L)
        tracker.completeFile()
        tracker.startFile(SyncPhase.UPLOADING, "partial.bin", 600L)
        clock.now = 2_000L
        tracker.updateCurrentFileBytes(150L)
        tracker.failFile()
        tracker.addError()
        tracker.markDone(uploaded = 1, conflicts = 1, errors = 1)
        val done = tracker.latest()
        assertEquals(SyncPhase.DONE, done.phase)
        // Planned totals (3 files / 1000 bytes) must not overwrite actuals.
        assertEquals(3, done.filesTotal)
        assertEquals(2, done.filesCompleted)
        assertEquals(1_000L, done.bytesTotal)
        assertEquals(550L, done.bytesTransferred)
        assertEquals(1, done.errors)

        // Unknown sizes: completeFile(-1) keeps streamed bytes instead of resetting.
        val unknownClock = FakeClock(0L)
        val unknown = TransferProgressTracker(clock = { unknownClock.now })
        unknown.startRun(1)
        unknown.startRule("r1", "Rule", 1, 1, 0)
        unknown.plan(1, null)
        unknown.startFile(SyncPhase.UPLOADING, "unknown.bin", null)
        unknownClock.now = 1_000L
        unknown.updateCurrentFileBytes(300L)
        unknown.completeFile(-1L)
        assertEquals(300L, unknown.latest().bytesTransferred)
        unknown.markDone(uploaded = 1)
        assertEquals(300L, unknown.latest().bytesTransferred)
        assertEquals(1, unknown.latest().filesCompleted)
        assertNull(unknown.latest().bytesTotal)
    }

    @Test
    fun progressBytesAreMonotonicAcrossReplaysAndClampedToTotal() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 1_000L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 1_000L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(500L)
        assertEquals(500L, tracker.latest().currentFileBytes)
        // Retry/digest/417 replay restarts the callback from zero; progress stays monotonic.
        tracker.updateCurrentFileBytes(100L)
        assertEquals(500L, tracker.latest().currentFileBytes)
        assertEquals(500L, tracker.latest().bytesTransferred)
        tracker.updateCurrentFileBytes(700L)
        assertEquals(700L, tracker.latest().currentFileBytes)
        // Wire bytes larger than plaintext total are clamped, never over-reported.
        tracker.updateCurrentFileBytes(5_000L)
        assertEquals(1_000L, tracker.latest().currentFileBytes)
        assertEquals(1_000L, tracker.latest().bytesTransferred)
        tracker.completeFile()
        assertEquals(1_000L, tracker.latest().bytesTransferred)
        tracker.markDone(uploaded = 1)
        assertEquals(1_000L, tracker.latest().bytesTransferred)
    }

    @Test
    fun counterOverflowSaturatesInsteadOfWrappingNegative() {
        val tracker = TransferProgressTracker(clock = { 0L })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, null)
        tracker.startFile(SyncPhase.DOWNLOADING, "a", null)
        tracker.completeFile(actualBytes = Long.MAX_VALUE - 10L)
        tracker.startFile(SyncPhase.DOWNLOADING, "b", null)
        tracker.completeFile(actualBytes = 1_000L)
        assertEquals(Long.MAX_VALUE, tracker.latest().bytesTransferred)
        assertTrue((tracker.latest().bytesTransferred ?: -1L) >= 0L)
    }

    @Test
    fun throwingListenerNeverAbortsProgressOrTransfers() {
        val clock = FakeClock(0L)
        var calls = 0
        val tracker = TransferProgressTracker(
            clock = { clock.now },
            minUpdateIntervalMs = 0L,
            listener = {
                calls++
                throw IllegalStateException("listener boom")
            },
        )
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 100L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 100L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(50L)
        tracker.completeFile()
        tracker.markDone(uploaded = 1)
        assertTrue(calls > 0)
        assertEquals(SyncPhase.DONE, tracker.latest().phase)
        assertEquals(100L, tracker.latest().bytesTransferred)
    }

    @Test
    fun stopBetweenRulesReplacesPreviousRuleSnapshotWithNextRule() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(2)
        tracker.startRule("r1", "One", 1, 2, 1)
        tracker.plan(1, 100L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 100L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(100L)
        tracker.completeFile()
        tracker.markStoppedBetweenRules(
            ruleId = "r2",
            ruleName = "Two",
            currentRuleIndex = 2,
            rulesTotal = 2,
            queuedRules = 0,
            cancelled = false,
        )
        val paused = tracker.latest()
        assertEquals(SyncPhase.PAUSED, paused.phase)
        assertEquals("r2", paused.ruleId)
        assertEquals("Two", paused.ruleName)
        assertEquals(2, paused.currentRuleIndex)
        assertEquals(0, paused.queuedRules)
        assertNull(paused.currentRelativePath)
        assertNull(paused.bytesTotal)
        assertEquals(0L, paused.bytesTransferred)
        assertEquals(0, paused.filesCompleted)
        // Resume revives the next-rule scanning phase cleanly.
        tracker.markResumed()
        assertEquals(SyncPhase.SCANNING, tracker.latest().phase)
        assertEquals("Two", tracker.latest().ruleName)
    }

    @Test
    fun abandonFileAndPauseClearActiveFileWithoutFalseCompletionOrBytes() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, 1_000L)
        tracker.startFile(SyncPhase.UPLOADING, "done.bin", 400L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(400L)
        tracker.completeFile()
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(400L, tracker.latest().bytesTransferred)

        // Abandoning a pre-mutation active file clears it and commits no bytes.
        tracker.startFile(SyncPhase.UPLOADING, "guarded.bin", 600L)
        clock.now = 2_000L
        tracker.updateCurrentFileBytes(100L)
        tracker.abandonFile()
        val abandoned = tracker.latest()
        assertEquals(1, abandoned.filesCompleted)
        assertEquals(400L, abandoned.bytesTransferred)
        assertNull(abandoned.currentRelativePath)
        assertEquals(0L, abandoned.currentFileBytes)
        assertNull(abandoned.currentFileTotal)
        assertEquals(0, abandoned.errors)

        // markPaused also never leaves a stale active file indicator.
        tracker.startFile(SyncPhase.UPLOADING, "paused.bin", 600L)
        tracker.markPaused()
        val paused = tracker.latest()
        assertEquals(SyncPhase.PAUSED, paused.phase)
        assertEquals(1, paused.filesCompleted)
        assertEquals(400L, paused.bytesTransferred)
        assertNull(paused.currentRelativePath)
        assertEquals(0L, paused.currentFileBytes)
        assertNull(paused.currentFileTotal)
        assertNull(paused.etaSeconds)
    }

    @Test
    fun deletionPhaseIsTrackedDistinctlyFromUploadAndDownload() {
        val tracker = TransferProgressTracker(clock = { 0L })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 0L)
        tracker.startFile(SyncPhase.DELETING, "gone.txt", 0L)
        assertEquals(SyncPhase.DELETING, tracker.latest().phase)
        assertEquals("gone.txt", tracker.latest().currentRelativePath)
        tracker.completeFile(0L)
        assertEquals(1, tracker.latest().filesCompleted)
        tracker.markDone(deletedExpired = 1)
        assertEquals(SyncPhase.DONE, tracker.latest().phase)
        assertEquals(1, tracker.latest().deletedExpired)
    }

    @Test
    fun finishHashingClearsAndEmitsImmediatelyWithinThrottleWindow() {
        val clock = FakeClock(0L)
        val emitted = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { clock.now },
            minUpdateIntervalMs = 1_000L,
            listener = { emitted += it },
        )
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.startHashing(4)
        clock.now += 10L
        tracker.updateHashing(2, 4, "a.txt")
        val beforeFinish = emitted.size
        tracker.finishHashing()
        val latest = tracker.latest()
        assertFalse(latest.hashing)
        assertNull(latest.hashFilesCompleted)
        assertNull(latest.hashFilesTotal)
        assertNull(latest.currentRelativePath)
        assertTrue("finishHashing must emit promptly", emitted.size == beforeFinish + 1)
        assertFalse(emitted.last().hashing)
        // No-op finish does not spam listeners.
        tracker.finishHashing()
        assertEquals(beforeFinish + 1, emitted.size)
    }

    @Test
    fun resetClearsStateForNextRun() {
        val clock = FakeClock(100L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(2)
        tracker.startRule("r1", "One", 1, 2, 1)
        tracker.plan(1, 10L)
        tracker.startFile(SyncPhase.UPLOADING, "a", 10L)
        clock.now = 1_100L
        tracker.updateCurrentFileBytes(10L)
        tracker.markDone(uploaded = 1)
        tracker.reset()
        val reset = tracker.latest()
        assertEquals(SyncPhase.IDLE, reset.phase)
        assertNull(reset.ruleId)
        assertNull(reset.currentRelativePath)
        assertNull(reset.bytesTotal)
        assertEquals(0, reset.filesCompleted ?: 0)
        assertEquals(0L, reset.bytesTransferred ?: 0L)
    }

    @Test
    fun multiActiveTransfersAggregateConcurrentUpdatesAndCompletionsWithoutLostBytes() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(4, 400L)
        val threads = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers = (0 until threads).map { i ->
            Thread {
                start.await()
                try {
                    val id = tracker.startTransfer(
                        SyncPhase.UPLOADING, "f$i.bin", 100L, "job-$i",
                    )
                    assertEquals("job-$i", id)
                    for (step in 1..10) {
                        assertTrue(tracker.updateTransferBytes(id, step * 10L))
                    }
                    assertTrue(tracker.completeTransfer(id))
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

        val snapshot = tracker.latest()
        assertEquals(400L, snapshot.bytesTransferred)
        assertEquals(400L, snapshot.bytesTotal)
        assertEquals(4, snapshot.filesCompleted)
        assertEquals(0, snapshot.errors)
        assertTrue(tracker.activeTransfers().isEmpty())
        val multi = tracker.multiSnapshot()
        assertEquals(0, multi.activeCount)
        assertTrue(multi.activeTransfers.isEmpty())
        assertEquals(400L, multi.bytesTransferred)
        tracker.markDone(uploaded = 4)
        assertEquals(SyncPhase.DONE, tracker.latest().phase)
        assertEquals(4, tracker.latest().uploaded)
    }

    @Test
    fun multiActiveUnknownTotalsPreserveMonotonicPerJobAndAggregateBytes() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(3, null)
        val a = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", null, "a")
        val b = tracker.startTransfer(SyncPhase.UPLOADING, "b.bin", null, "b")
        val c = tracker.startTransfer(SyncPhase.UPLOADING, "c.bin", null, "c")
        clock.now = 1_000L
        assertTrue(tracker.updateTransferBytes(a, 50L))
        // Retry replay from zero stays monotonic for the job.
        assertTrue(tracker.updateTransferBytes(a, 20L))
        assertTrue(tracker.updateTransferBytes(b, 70L))
        assertTrue(tracker.updateTransferBytes(c, 30L))
        assertFalse(tracker.updateTransferBytes("missing", 99L))

        val snapshot = tracker.latest()
        assertEquals(150L, snapshot.bytesTransferred)
        assertNull(snapshot.bytesTotal)
        assertNull(snapshot.etaSeconds)
        assertEquals("a.bin", snapshot.currentRelativePath)
        assertEquals(50L, snapshot.currentFileBytes)
        assertTrue(snapshot.speedBytesPerSec >= 0L)
        val active = tracker.activeTransfers()
        assertEquals(listOf("a.bin", "b.bin", "c.bin"), active.map { it.relativePath })
        assertEquals(listOf(50L, 70L, 30L), active.map { it.bytesTransferred })
        assertEquals(3, tracker.multiSnapshot().activeCount)
        assertEquals(70L, tracker.activeTransfer(b)?.bytesTransferred)

        assertTrue(tracker.completeTransfer(a, actualBytes = 50L))
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(150L, tracker.latest().bytesTransferred)
        assertEquals("b.bin", tracker.latest().currentRelativePath)

        assertTrue(tracker.failTransfer(b))
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(1, tracker.latest().errors)
        assertEquals(150L, tracker.latest().bytesTransferred)
        assertEquals("c.bin", tracker.latest().currentRelativePath)

        assertTrue(tracker.abandonTransfer(c))
        assertFalse(tracker.abandonTransfer(c))
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(120L, tracker.latest().bytesTransferred)
        assertNull(tracker.latest().currentRelativePath)
        assertTrue(tracker.activeTransfers().isEmpty())
    }

    @Test
    fun multiActiveSnapshotListIsBoundedAndDeterministic() {
        val tracker = TransferProgressTracker(clock = { 0L })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(0, null)
        val count = TransferProgressTracker.MAX_ACTIVE_TRANSFERS + 5
        for (i in 0 until count) {
            tracker.startTransfer(SyncPhase.UPLOADING, "f$i.bin", 10L, "job-$i")
        }
        val active = tracker.activeTransfers()
        assertEquals(TransferProgressTracker.MAX_ACTIVE_TRANSFERS, active.size)
        assertEquals(
            TransferProgressTracker.MAX_ACTIVE_TRANSFERS,
            tracker.multiSnapshot().activeCount,
        )
        assertTrue(active.all { it.relativePath != null })
        assertEquals(active.map { it.relativePath }.distinct().size, active.size)
    }

    @Test
    fun multiActiveApiMatchesLegacySingleFileSnapshotsSequentially() {
        fun run(useMulti: Boolean): List<SyncProgressSnapshot> {
            val clock = FakeClock(0L)
            val emitted = mutableListOf<SyncProgressSnapshot>()
            val tracker = TransferProgressTracker(
                clock = { clock.now },
                minUpdateIntervalMs = 0L,
                listener = { emitted += it },
            )
            tracker.startRun(1)
            tracker.startRule("r1", "Rule", 1, 1, 0)
            tracker.plan(2, 300L)
            if (useMulti) {
                val a = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", 100L, "a")
                clock.now = 1_000L
                tracker.updateTransferBytes(a, 50L)
                clock.now = 2_000L
                tracker.updateTransferBytes(a, 100L)
                tracker.completeTransfer(a)
                val b = tracker.startTransfer(SyncPhase.DOWNLOADING, "b.bin", 200L, "b")
                clock.now = 3_000L
                tracker.updateTransferBytes(b, 120L)
                tracker.failTransfer(b)
                val c = tracker.startTransfer(SyncPhase.DELETING, "c.txt", 0L, "c")
                tracker.completeTransfer(c)
            } else {
                tracker.startFile(SyncPhase.UPLOADING, "a.bin", 100L)
                clock.now = 1_000L
                tracker.updateCurrentFileBytes(50L)
                clock.now = 2_000L
                tracker.updateCurrentFileBytes(100L)
                tracker.completeFile()
                tracker.startFile(SyncPhase.DOWNLOADING, "b.bin", 200L)
                clock.now = 3_000L
                tracker.updateCurrentFileBytes(120L)
                tracker.failFile()
                tracker.startFile(SyncPhase.DELETING, "c.txt", 0L)
                tracker.completeFile(0L)
            }
            tracker.markDone(uploaded = 1, downloaded = 0, errors = 1)
            return emitted.toList()
        }

        val legacy = run(useMulti = false)
        val multi = run(useMulti = true)
        assertEquals("sequential multi API must preserve exact snapshots", legacy, multi)
        val done = legacy.last()
        assertEquals(SyncPhase.DONE, done.phase)
        assertEquals(3, done.filesCompleted)
        assertEquals(1, done.errors)
        assertEquals(220L, done.bytesTransferred)
        assertEquals(300L, done.bytesTotal)
        assertEquals(0L, done.etaSeconds)
    }

    @Test
    fun pauseResumePreservesMultiActiveBytesAndMonotonicAggregate() {
        val clock = FakeClock(0L)
        val emitted = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { clock.now },
            minUpdateIntervalMs = 0L,
            listener = { emitted += it },
        )
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(3, 300L)
        val a = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", 100L, "a")
        val b = tracker.startTransfer(SyncPhase.UPLOADING, "b.bin", 100L, "b")
        emitted.clear()
        clock.now = 1_000L
        assertTrue(tracker.updateTransferBytes(a, 40L))
        assertTrue(tracker.updateTransferBytes(b, 60L))
        assertEquals(100L, tracker.latest().bytesTransferred)
        assertEquals(100L, tracker.latest().speedBytesPerSec)

        // Pause hides the active-file indicator but keeps the aggregate and
        // internally retains both active jobs/partial bytes.
        tracker.markPaused()
        val paused = tracker.latest()
        assertEquals(SyncPhase.PAUSED, paused.phase)
        assertEquals(100L, paused.bytesTransferred)
        assertNull(paused.currentRelativePath)
        assertEquals(0L, paused.currentFileBytes)
        assertNull(paused.currentFileTotal)
        assertEquals(listOf("a.bin", "b.bin"), tracker.activeTransfers().map { it.relativePath })
        assertEquals(
            listOf(40L, 60L),
            tracker.activeTransfers().map { it.bytesTransferred },
        )

        // Resume restores the primary active fields and excludes paused time.
        clock.now = 5_000L
        tracker.markResumed()
        val resumed = tracker.latest()
        assertEquals(SyncPhase.UPLOADING, resumed.phase)
        assertEquals(100L, resumed.bytesTransferred)
        assertEquals("a.bin", resumed.currentRelativePath)
        assertEquals(40L, resumed.currentFileBytes)
        assertEquals(100L, resumed.currentFileTotal)

        clock.now = 6_000L
        assertTrue(tracker.updateTransferBytes(a, 80L))
        assertEquals(140L, tracker.latest().bytesTransferred)
        assertEquals(70L, tracker.latest().speedBytesPerSec)
        assertTrue(tracker.updateTransferBytes(b, 100L))
        val updated = tracker.latest()
        assertEquals(180L, updated.bytesTransferred)
        assertEquals(90L, updated.speedBytesPerSec)
        assertEquals(2L, updated.etaSeconds)

        // Completions/failures after resume remain accurate and monotonic.
        assertTrue(tracker.completeTransfer(a))
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(200L, tracker.latest().bytesTransferred)
        assertEquals("b.bin", tracker.latest().currentRelativePath)
        assertTrue(tracker.failTransfer(b))
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(1, tracker.latest().errors)
        assertEquals(200L, tracker.latest().bytesTransferred)
        assertNull(tracker.latest().currentRelativePath)
        assertTrue(tracker.activeTransfers().isEmpty())

        val withBytes = emitted.filter { it.bytesTransferred != null }
        assertTrue(withBytes.isNotEmpty())
        assertTrue(
            "bytes must never drop across pause/resume",
            withBytes.zipWithNext().all { (x, y) ->
                (y.bytesTransferred ?: 0L) >= (x.bytesTransferred ?: 0L)
            },
        )
        assertTrue(
            "filesCompleted must be monotonic",
            emitted.zipWithNext().all { (x, y) ->
                (y.filesCompleted ?: 0) >= (x.filesCompleted ?: 0)
            },
        )
        assertTrue(
            "errors must be monotonic",
            emitted.zipWithNext().all { (x, y) -> y.errors >= x.errors },
        )
    }

    @Test
    fun mixedLegacyAfterMultiBridgesToPrimaryWithoutDoubleCounting() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 100L)
        val a = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", 100L, "a")
        clock.now = 1_000L
        assertTrue(tracker.updateTransferBytes(a, 40L))
        assertEquals(40L, tracker.latest().bytesTransferred)

        // Legacy update targets the primary named job instead of creating a
        // duplicate shadow job seeded from primary fields.
        tracker.updateCurrentFileBytes(60L)
        assertEquals(60L, tracker.latest().bytesTransferred)
        assertEquals(60L, tracker.latest().currentFileBytes)
        assertEquals(1, tracker.activeTransfers().size)
        assertEquals(60L, tracker.activeTransfer(a)?.bytesTransferred)

        // Legacy completion commits the primary named job once.
        tracker.completeFile()
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(100L, tracker.latest().bytesTransferred)
        assertTrue(tracker.activeTransfers().isEmpty())
        assertFalse(tracker.completeTransfer(a))
        assertFalse(tracker.failTransfer(a))
        assertEquals(100L, tracker.latest().bytesTransferred)
        assertEquals(1, tracker.latest().filesCompleted)
        tracker.markDone(uploaded = 1)
        assertEquals(100L, tracker.latest().bytesTransferred)
    }

    @Test
    fun mixedMultiAfterLegacyCompletesBothWithoutDoubleCounting() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, 200L)
        tracker.startFile(SyncPhase.UPLOADING, "a.bin", 100L)
        clock.now = 1_000L
        tracker.updateCurrentFileBytes(40L)
        val b = tracker.startTransfer(SyncPhase.DOWNLOADING, "b.bin", 100L, "b")
        clock.now = 2_000L
        assertTrue(tracker.updateTransferBytes(b, 30L))
        assertEquals(70L, tracker.latest().bytesTransferred)
        assertEquals("a.bin", tracker.latest().currentRelativePath)
        assertEquals(40L, tracker.latest().currentFileBytes)

        // Legacy bytes update the legacy job, not the named job.
        tracker.updateCurrentFileBytes(50L)
        assertEquals(50L, tracker.latest().currentFileBytes)
        assertEquals(30L, tracker.activeTransfer(b)?.bytesTransferred)
        assertEquals(80L, tracker.latest().bytesTransferred)

        // completeFile commits only the legacy file; named b remains active.
        tracker.completeFile()
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(130L, tracker.latest().bytesTransferred)
        assertEquals("b.bin", tracker.latest().currentRelativePath)
        assertEquals(listOf("b.bin"), tracker.activeTransfers().map { it.relativePath })

        // failFile when only named job remains fails the primary named job once.
        tracker.failFile()
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(1, tracker.latest().errors)
        assertEquals(130L, tracker.latest().bytesTransferred)
        assertNull(tracker.latest().currentRelativePath)
        assertTrue(tracker.activeTransfers().isEmpty())
        assertFalse(tracker.completeTransfer(b))
        assertEquals(130L, tracker.latest().bytesTransferred)
    }

    @Test
    fun mixedAbandonCoversBothApisWithoutLeavingOrCountingShadowJobs() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(2, null)
        val a = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", null, "a")
        val b = tracker.startTransfer(SyncPhase.UPLOADING, "b.bin", null, "b")
        clock.now = 1_000L
        assertTrue(tracker.updateTransferBytes(a, 10L))
        assertTrue(tracker.updateTransferBytes(b, 20L))
        assertEquals(30L, tracker.latest().bytesTransferred)

        // Mixed legacy update bridges to primary named a only.
        tracker.updateCurrentFileBytes(15L)
        assertEquals(15L, tracker.activeTransfer(a)?.bytesTransferred)
        assertEquals(20L, tracker.activeTransfer(b)?.bytesTransferred)
        assertEquals(35L, tracker.latest().bytesTransferred)
        assertEquals(2, tracker.activeTransfers().size)

        // abandonFile abandons the primary named job without committing bytes.
        tracker.abandonFile()
        assertEquals(20L, tracker.latest().bytesTransferred)
        assertEquals("b.bin", tracker.latest().currentRelativePath)
        assertEquals(listOf("b.bin"), tracker.activeTransfers().map { it.relativePath })

        assertTrue(tracker.abandonTransfer(b))
        assertEquals(0L, tracker.latest().bytesTransferred)
        assertNull(tracker.latest().currentRelativePath)
        assertTrue(tracker.activeTransfers().isEmpty())
        assertFalse(tracker.abandonTransfer(b))
        assertFalse(tracker.completeTransfer(b))
        assertFalse(tracker.failTransfer(b))
        assertEquals(0, tracker.latest().filesCompleted ?: 0)
        assertEquals(0, tracker.latest().errors)
    }

    @Test
    fun activeTransferOverflowRejectsNewJobWithoutEvictingOrLosingCounters() {
        val clock = FakeClock(0L)
        val tracker = TransferProgressTracker(clock = { clock.now })
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(TransferProgressTracker.MAX_ACTIVE_TRANSFERS + 2, null)
        val max = TransferProgressTracker.MAX_ACTIVE_TRANSFERS
        for (i in 0 until max) {
            assertEquals(
                "job-$i",
                tracker.startTransfer(SyncPhase.UPLOADING, "f$i.bin", 10L, "job-$i"),
            )
        }
        // 17th distinct start is rejected instead of evicting the oldest job.
        assertEquals(
            "",
            tracker.startTransfer(SyncPhase.UPLOADING, "overflow.bin", 10L, "overflow"),
        )
        assertFalse(tracker.updateTransferBytes("overflow", 5L))
        assertFalse(tracker.completeTransfer("overflow"))
        assertFalse(tracker.failTransfer("overflow"))
        assertFalse(tracker.abandonTransfer("overflow"))
        assertEquals(max, tracker.activeTransfers().size)
        assertEquals("f0.bin", tracker.activeTransfers().first().relativePath)
        assertNull(tracker.activeTransfer("overflow"))

        // The oldest retained job can still progress and complete accurately.
        clock.now = 1_000L
        assertTrue(tracker.updateTransferBytes("job-0", 4L))
        assertTrue(tracker.completeTransfer("job-0"))
        assertEquals(1, tracker.latest().filesCompleted)
        assertEquals(10L, tracker.latest().bytesTransferred)
        assertTrue(tracker.updateTransferBytes("job-1", 3L))
        assertTrue(tracker.failTransfer("job-1"))
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(1, tracker.latest().errors)
        assertEquals(13L, tracker.latest().bytesTransferred)
        assertEquals(max - 2, tracker.activeTransfers().size)

        // Freed capacity accepts new jobs until the bound is full again.
        assertEquals(
            "job-new",
            tracker.startTransfer(SyncPhase.UPLOADING, "new.bin", 10L, "job-new"),
        )
        assertEquals(max - 1, tracker.activeTransfers().size)
        assertEquals(
            "fill",
            tracker.startTransfer(SyncPhase.UPLOADING, "fill.bin", 10L, "fill"),
        )
        assertEquals(max, tracker.activeTransfers().size)

        // Reusing an already-active id is allowed even at capacity and commits
        // the replaced job's partial bytes (monotonic, no eviction).
        clock.now = 2_000L
        assertTrue(tracker.updateTransferBytes("job-2", 5L))
        assertEquals(
            "job-2",
            tracker.startTransfer(SyncPhase.UPLOADING, "f2-new.bin", 10L, "job-2"),
        )
        assertEquals(max, tracker.activeTransfers().size)
        assertEquals(0L, tracker.activeTransfer("job-2")?.bytesTransferred)
        assertEquals(18L, tracker.latest().bytesTransferred)
        assertEquals(2, tracker.latest().filesCompleted)
        assertEquals(1, tracker.latest().errors)
    }

    @Test
    fun missingJobAndNoOpAbandonDoNotEmitOrMutateSnapshot() {
        val clock = FakeClock(0L)
        val emitted = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { clock.now },
            minUpdateIntervalMs = 0L,
            listener = { emitted += it },
        )
        tracker.startRun(1)
        tracker.startRule("r1", "Rule", 1, 1, 0)
        tracker.plan(1, 100L)
        emitted.clear()
        val before = tracker.latest()

        assertFalse(tracker.updateTransferBytes("missing", 10L))
        assertFalse(tracker.completeTransfer("missing"))
        assertFalse(tracker.failTransfer("missing"))
        assertFalse(tracker.abandonTransfer("missing"))
        tracker.abandonFile()
        assertTrue("no-op forced mutations must not emit", emitted.isEmpty())
        assertEquals(before, tracker.latest())

        // First abandon of a real active job changes snapshot and emits; the
        // second absent abandon is a no-op with no forced emission.
        val id = tracker.startTransfer(SyncPhase.UPLOADING, "a.bin", 10L, "a")
        emitted.clear()
        assertTrue(tracker.abandonTransfer(id))
        assertEquals(1, emitted.size)
        assertFalse(tracker.abandonTransfer(id))
        assertTrue("repeat abandon must not emit", emitted.size == 1)
    }
}
