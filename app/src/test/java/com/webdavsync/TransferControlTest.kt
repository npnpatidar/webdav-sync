package com.webdavsync

import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferSource
import com.webdavsync.sync.TransferState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransferControlTest {

    @After
    fun cleanRegistry() {
        ActiveTransferControl.clearAll()
    }

    @Test
    fun pauseResumeCancelTransitionsAndResetAreIdempotent() {
        val control = TransferControl()
        assertEquals(TransferState.IDLE, control.state)
        assertFalse(control.isPaused)
        assertFalse(control.isCancelled)
        // Early pause before beginRun is accepted and preserved by beginRun.
        control.requestPause()
        assertTrue(control.isPaused)
        assertEquals(TransferState.PAUSED, control.state)
        control.beginRun()
        assertTrue("beginRun must preserve early pause", control.isPaused)
        assertEquals(TransferState.PAUSED, control.state)
        control.requestResume()
        assertEquals(TransferState.RUNNING, control.state)
        control.requestPause()
        assertTrue(control.isPaused)
        assertEquals(TransferState.PAUSED, control.state)
        control.requestPause()
        assertTrue(control.isPaused)
        control.requestResume()
        assertEquals(TransferState.RUNNING, control.state)
        control.requestResume() // idempotent no-op
        assertEquals(TransferState.RUNNING, control.state)

        control.requestPause()
        control.requestCancel()
        assertTrue(control.isCancelled)
        assertFalse(control.isPaused)
        control.requestResume() // cancel wins
        assertEquals(TransferState.CANCELLED, control.state)
        control.requestPause() // cancel wins
        assertEquals(TransferState.CANCELLED, control.state)
        control.requestCancel()
        assertEquals(TransferState.CANCELLED, control.state)

        control.reset()
        assertEquals(TransferState.IDLE, control.state)
        control.beginRun()
        assertEquals(TransferState.RUNNING, control.state)
        assertFalse(control.isPaused)
        assertFalse(control.isCancelled)
    }

    @Test
    fun listenersReceiveSnapshotsAndCanBeRemoved() {
        val control = TransferControl()
        val snapshots = mutableListOf<TransferControl.Snapshot>()
        val listener = TransferControl.Listener { snapshots += it }
        control.addListener(listener)
        control.beginRun()
        control.requestPause()
        control.requestResume()
        control.requestCancel()
        control.removeListener(listener)
        control.beginRun()
        assertEquals(
            listOf(TransferState.RUNNING, TransferState.PAUSED, TransferState.RUNNING, TransferState.CANCELLED),
            snapshots.map { it.state },
        )
        assertTrue(snapshots[1].paused)
        assertTrue(snapshots[2].paused.not())
        assertTrue(snapshots[3].cancelled)
    }

    @Test
    fun awaitResumeOrCancelSuspendsThenResumesAndCancels() = runBlocking {
        val control = TransferControl()
        control.beginRun()
        assertTrue(control.awaitResumeOrCancel())

        control.requestPause()
        // UNDISPATCHED runs until the first suspension, so the waiter is
        // registered deterministically before we resume/cancel (no sleeps).
        val waitingResume = async(start = CoroutineStart.UNDISPATCHED) {
            control.awaitResumeOrCancel()
        }
        assertFalse(waitingResume.isCompleted)
        control.requestResume()
        assertTrue(waitingResume.await())
        assertTrue(control.awaitResumeOrCancel())

        control.requestPause()
        val waitingCancel = async(start = CoroutineStart.UNDISPATCHED) {
            control.awaitResumeOrCancel()
        }
        assertFalse(waitingCancel.isCompleted)
        control.requestCancel()
        assertFalse(waitingCancel.await())
        assertFalse(control.awaitResumeOrCancel())
    }

    @Test
    fun cancelAndPauseTransitionsAreAtomicAndBeginRunPreservesEarlyCancel() {
        val control = TransferControl()
        val snapshots = AtomicInteger()
        control.addListener { snapshots.incrementAndGet() }
        // Early cancel before engine startup (between register and beginRun).
        control.requestCancel()
        assertEquals(TransferState.CANCELLED, control.state)
        assertEquals(1, snapshots.get())
        control.beginRun() // must not overwrite terminal cancel
        assertEquals(TransferState.CANCELLED, control.state)
        assertEquals(1, snapshots.get())
        control.requestPause()
        control.requestResume()
        assertEquals(TransferState.CANCELLED, control.state)
        assertEquals(1, snapshots.get())
        control.requestCancel() // idempotent
        assertEquals(1, snapshots.get())

        // Reset explicitly clears and beginRun promotes only IDLE -> RUNNING.
        control.reset()
        assertEquals(TransferState.IDLE, control.state)
        control.beginRun()
        assertEquals(TransferState.RUNNING, control.state)
        control.beginRun() // idempotent
        assertEquals(TransferState.RUNNING, control.state)
        control.requestPause()
        assertEquals(TransferState.PAUSED, control.state)
        control.beginRun() // preserves paused state
        assertEquals(TransferState.PAUSED, control.state)
        control.requestResume()
        assertEquals(TransferState.RUNNING, control.state)
    }

    @Test
    fun concurrentCancelWinsOverPauseResumeWithoutLockedListeners() {
        val control = TransferControl()
        control.beginRun()
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val order = CountDownLatch(1)
        val listenerGotSnapshot = CountDownLatch(1)
        // Listener calls back into the control while holding no lock.
        control.addListener { snapshot ->
            if (snapshot.state == TransferState.CANCELLED) {
                // Must be able to re-enter control methods without deadlocking.
                control.snapshot()
                listenerGotSnapshot.countDown()
            }
        }
        val executor = Executors.newFixedThreadPool(threads)
        repeat(threads) { index ->
            executor.execute {
                try {
                    start.await()
                    if (index == threads - 1) {
                        // One deterministic cancel; others race pause/resume.
                        order.await()
                        control.requestCancel()
                    } else {
                        order.countDown()
                        repeat(200) { step ->
                            if ((index + step) % 2 == 0) control.requestPause() else control.requestResume()
                        }
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        // Give non-cancel threads a head start, then cancel deterministically.
        order.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        executor.shutdownNow()
        assertTrue(listenerGotSnapshot.await(1, TimeUnit.SECONDS))
        assertEquals(TransferState.CANCELLED, control.state)
        assertTrue(control.isCancelled)
    }

    @Test
    fun activeControlRegistryTracksOneRunAtATimeAndClearsOnlyOwner() {
        ActiveTransferControl.clearAll()
        val first = TransferControl()
        val second = TransferControl()
        assertNull(ActiveTransferControl.current())
        assertNull(ActiveTransferControl.currentRun())
        assertTrue(ActiveTransferControl.registerIfAbsent(first, TransferSource.RETRY))
        assertSame(first, ActiveTransferControl.current())
        assertEquals(TransferSource.RETRY, ActiveTransferControl.currentRun()?.source)
        assertFalse(ActiveTransferControl.registerIfAbsent(second, TransferSource.PERIODIC))
        assertSame(first, ActiveTransferControl.current())
        assertEquals(TransferSource.RETRY, ActiveTransferControl.currentRun()?.source)
        ActiveTransferControl.clear(second)
        assertSame(first, ActiveTransferControl.current())
        assertEquals(TransferSource.RETRY, ActiveTransferControl.currentRun()?.source)
        ActiveTransferControl.clear(first)
        assertNull(ActiveTransferControl.current())
        assertNull(ActiveTransferControl.currentRun())
        assertTrue(ActiveTransferControl.registerIfAbsent(second, TransferSource.MANUAL))
        assertSame(second, ActiveTransferControl.current())
        assertEquals(TransferSource.MANUAL, ActiveTransferControl.currentRun()?.source)
        ActiveTransferControl.register(first, TransferSource.PERIODIC)
        assertSame(first, ActiveTransferControl.current())
        assertEquals(TransferSource.PERIODIC, ActiveTransferControl.currentRun()?.source)
        ActiveTransferControl.clearAll()
        assertNull(ActiveTransferControl.current())
        assertNull(ActiveTransferControl.currentRun())
    }

    @Test
    fun transferSourceDerivesRetryOverManualAndDefaultsToPeriodic() {
        assertEquals(TransferSource.RETRY, TransferSource.fromWorkerFlags(manual = true, retry = true))
        assertEquals(TransferSource.RETRY, TransferSource.fromWorkerFlags(manual = false, retry = true))
        assertEquals(TransferSource.MANUAL, TransferSource.fromWorkerFlags(manual = true, retry = false))
        assertEquals(TransferSource.PERIODIC, TransferSource.fromWorkerFlags(manual = false, retry = false))
    }

    @Test
    fun cancelledControlWaitersAreResumedFalseEvenIfCancelledTwice() = runBlocking {
        val control = TransferControl()
        control.beginRun()
        control.requestPause()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { control.awaitResumeOrCancel() }
        assertFalse(waiter.isCompleted)
        control.requestCancel()
        control.requestCancel()
        assertFalse(waiter.await())
    }
}
