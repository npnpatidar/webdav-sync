package com.webdavsync.sync

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/** Pure JVM, thread-safe pause/resume/cancel control for one sync run. */
enum class TransferState { IDLE, RUNNING, PAUSED, CANCELLED }

/** Which worker entry point owns a run (used for notification Cancel routing). */
enum class TransferSource {
    PERIODIC,
    MANUAL,
    RETRY,
    AUTOMATION;

    companion object {
        fun fromWorkerFlags(
            manual: Boolean,
            retry: Boolean,
            automation: Boolean = false,
        ): TransferSource = when {
            retry -> RETRY
            automation -> AUTOMATION
            manual -> MANUAL
            else -> PERIODIC
        }
    }
}

/**
 * Thread-safe transfer control (XFER-02 foundation). Pause and cancel are
 * cooperative: the engine checks the state at safe file boundaries, so an
 * in-flight PUT/GET/delete completes or fails normally instead of being
 * aborted half-way and risking a partial remote/local object. Completed
 * records are persisted before a paused/cancelled run returns.
 *
 * All state transitions are atomic under one lock and listener/waiters are
 * notified outside the lock. Rules:
 * - [requestCancel] is terminal and wins over pause/resume (idempotent);
 * - [beginRun] only promotes IDLE -> RUNNING, so an early cancel/stop requested
 *   after worker registration and before the engine starts is never lost;
 * - [reset] explicitly clears terminal state between runs.
 *
 * The control intentionally has no Android dependencies and does not itself
 * wait for transfers; a run can either return at the next boundary (worker
 * pause/resume design) or await [awaitResumeOrCancel] if a caller wants to
 * suspend until resume/cancel.
 */
class TransferControl {
    data class Snapshot(
        val state: TransferState,
        val paused: Boolean = state == TransferState.PAUSED,
        val cancelled: Boolean = state == TransferState.CANCELLED,
    )

    fun interface Listener {
        fun onStateChanged(snapshot: Snapshot)
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val waiters = ArrayList<CancellableContinuation<Boolean>>()
    private var currentState: TransferState = TransferState.IDLE

    val state: TransferState
        get() = synchronized(lock) { currentState }

    val isPaused: Boolean
        get() = synchronized(lock) { currentState == TransferState.PAUSED }

    val isCancelled: Boolean
        get() = synchronized(lock) { currentState == TransferState.CANCELLED }

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(currentState) }

    /** Resets to idle and clears pause/cancel requests (between runs). */
    fun reset() = atomicTransition(TransferState.IDLE) { true }

    /**
     * Starts a fresh run. Only IDLE promotes to RUNNING; an early CANCELLED or
     * PAUSED state is preserved so actions taken right after worker
     * registration cannot be overwritten by engine startup.
     */
    fun beginRun() = atomicTransition(TransferState.RUNNING) { it == TransferState.IDLE }

    /**
     * Requests pause at the next safe boundary; idempotent. An early pause
     * before [beginRun] is preserved (IDLE -> PAUSED) so a notification Pause
     * tap during worker startup is not lost.
     */
    fun requestPause() = atomicTransition(TransferState.PAUSED) {
        it == TransferState.IDLE || it == TransferState.RUNNING
    }

    /** Resumes a paused run; idempotent and ignored after cancellation. */
    fun requestResume() = atomicTransition(TransferState.RUNNING) {
        it == TransferState.PAUSED
    }

    /** Requests cancellation; terminal for this run (cancel wins over pause). */
    fun requestCancel() = atomicTransition(TransferState.CANCELLED) {
        it != TransferState.CANCELLED
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Suspends while paused; returns true when running, false when cancelled.
     * Cancellation of the awaiting coroutine removes its waiter cleanly.
     */
    suspend fun awaitResumeOrCancel(): Boolean = suspendCancellableCoroutine { cont ->
        val immediate: Boolean? = synchronized(lock) {
            when (currentState) {
                TransferState.CANCELLED -> false
                TransferState.PAUSED -> {
                    waiters += cont
                    cont.invokeOnCancellation {
                        synchronized(lock) { waiters.remove(cont) }
                    }
                    null
                }
                else -> true
            }
        }
        if (immediate != null) cont.resume(immediate)
    }

    /**
     * Atomically applies a transition when [allowed] accepts the current state.
     * No state change means no notification (idempotent actions).
     */
    private fun atomicTransition(
        newState: TransferState,
        allowed: (TransferState) -> Boolean,
    ) {
        var snapshot: Snapshot? = null
        val toResume = ArrayList<Pair<CancellableContinuation<Boolean>, Boolean>>()
        synchronized(lock) {
            val oldState = currentState
            if (oldState == newState || !allowed(oldState)) return
            currentState = newState
            snapshot = Snapshot(newState)
            if (newState != TransferState.PAUSED) {
                val value = newState != TransferState.CANCELLED
                for (cont in waiters) {
                    if (cont.isActive) toResume += cont to value
                }
                waiters.clear()
            }
        }
        for ((cont, value) in toResume) {
            runCatching { cont.resume(value) }
        }
        val emitted = snapshot ?: return
        for (listener in listeners) {
            runCatching { listener.onStateChanged(emitted) }
        }
    }
}

/**
 * Process-local active run registry used by notification action broadcasts.
 * Only the worker-owned control of the currently active run is exposed;
 * actions with no active run safely see null.
 */
object ActiveTransferControl {
    data class ActiveRun(val control: TransferControl, val source: TransferSource)

    private val lock = Any()
    @Volatile
    private var current: ActiveRun? = null

    fun current(): TransferControl? = synchronized(lock) { current?.control }

    fun currentRun(): ActiveRun? = synchronized(lock) { current }

    /** Registers [control] only when no other run is active. Returns true on success. */
    fun registerIfAbsent(control: TransferControl, source: TransferSource): Boolean = synchronized(lock) {
        if (current != null) return false
        current = ActiveRun(control, source)
        true
    }

    fun register(control: TransferControl, source: TransferSource) {
        synchronized(lock) { current = ActiveRun(control, source) }
    }

    /** Clears the registry only when [control] is still the active control. */
    fun clear(control: TransferControl) {
        synchronized(lock) {
            if (current?.control === control) current = null
        }
    }

    /**
     * Clears the registry only if [control] is still the active control and
     * reports whether it was actually released (owner check for workers).
     */
    fun releaseIfOwner(control: TransferControl): Boolean = synchronized(lock) {
        if (current?.control === control) {
            current = null
            true
        } else {
            false
        }
    }

    fun clearAll() {
        synchronized(lock) { current = null }
    }
}
