package com.webdavsync

import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferState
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
        control.requestPause() // ignored while idle
        assertEquals(TransferState.IDLE, control.state)

        control.beginRun()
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
        val waitingResume = async { control.awaitResumeOrCancel() }
        Thread.sleep(30)
        assertFalse(waitingResume.isCompleted)
        control.requestResume()
        assertTrue(waitingResume.await())
        assertTrue(control.awaitResumeOrCancel())

        control.requestPause()
        val waitingCancel = async { control.awaitResumeOrCancel() }
        Thread.sleep(30)
        assertFalse(waitingCancel.isCompleted)
        control.requestCancel()
        assertFalse(waitingCancel.await())
        assertFalse(control.awaitResumeOrCancel())
    }

    @Test
    fun concurrentCommandsLeaveAValidTerminalState() {
        val control = TransferControl()
        control.beginRun()
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val transitions = AtomicInteger()
        val executor = Executors.newFixedThreadPool(threads)
        repeat(threads) { index ->
            executor.execute {
                try {
                    start.await()
                    repeat(200) { step ->
                        when ((index + step) % 3) {
                            0 -> control.requestPause()
                            1 -> control.requestResume()
                            else -> control.requestCancel()
                        }
                        transitions.incrementAndGet()
                        control.snapshot()
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        executor.shutdownNow()
        assertEquals(threads * 200, transitions.get())
        assertEquals(TransferState.CANCELLED, control.state)
        assertTrue(control.isCancelled)
    }

    @Test
    fun activeControlRegistryTracksOneRunAtATimeAndClearsOnlyOwner() {
        ActiveTransferControl.clearAll()
        val first = TransferControl()
        val second = TransferControl()
        assertNull(ActiveTransferControl.current())
        assertTrue(ActiveTransferControl.registerIfAbsent(first))
        assertSame(first, ActiveTransferControl.current())
        assertFalse(ActiveTransferControl.registerIfAbsent(second))
        assertSame(first, ActiveTransferControl.current())
        ActiveTransferControl.clear(second)
        assertSame(first, ActiveTransferControl.current())
        ActiveTransferControl.clear(first)
        assertNull(ActiveTransferControl.current())
        assertTrue(ActiveTransferControl.registerIfAbsent(second))
        assertSame(second, ActiveTransferControl.current())
        ActiveTransferControl.register(first)
        assertSame(first, ActiveTransferControl.current())
        ActiveTransferControl.clearAll()
        assertNull(ActiveTransferControl.current())
    }

    @Test
    fun cancelledControlWaitersAreResumedFalseEvenIfCancelledTwice() = runBlocking {
        val control = TransferControl()
        control.beginRun()
        control.requestPause()
        val waiter = async { control.awaitResumeOrCancel() }
        Thread.sleep(20)
        control.requestCancel()
        control.requestCancel()
        assertFalse(waiter.await())
    }
}
