package com.webdavsync.sync

import kotlinx.coroutines.sync.Mutex

/**
 * ARCH-03 Slice A per-path mutual exclusion registry.
 *
 * Lock keys are canonical [PathKey]s (including the optional local document
 * identity). Callers request one or more keys; keys are deduplicated and
 * acquired in deterministic canonical sorted order, so two requests with
 * overlapping keys in any order can never deadlock. Locks are released in
 * reverse acquisition order in `finally`, including when the block throws or
 * the calling coroutine is cancelled while waiting or while holding locks.
 *
 * Reentrancy: this registry is intentionally NON-REENTRANT. Calling
 * [withLocks] recursively from inside a block for a key already held by the
 * same coroutine will suspend/deadlock (same as a plain [Mutex]). Requesting
 * the same key multiple times in a single [withLocks] call is deduplicated
 * and is not reentrancy. Callers should acquire all paths for an atomic job
 * group in one multi-key call (a group lock).
 *
 * Thread-safe: internal bookkeeping is synchronized; acquisition waits are
 * cancellable coroutine [Mutex] locks. [snapshot]/[activeKeys] expose
 * deterministic stats for tests and diagnostics; entries are removed once no
 * coroutine is holding or waiting on a key.
 */
open class PathLockRegistry {
    data class Snapshot(
        val activeKeys: Set<PathKey>,
        val waitingKeys: Set<PathKey>,
        val activeAcquisitions: Int,
        val waitingAcquisitions: Int,
        val trackedKeys: Int,
    )

    private class Entry(val mutex: Mutex = Mutex()) {
        /** Holders + waiters currently referencing this entry. */
        var refs: Int = 0
    }

    private val stateLock = Any()
    private val entries = HashMap<PathKey, Entry>()
    private val held = HashMap<PathKey, Int>()
    private val waiting = HashMap<PathKey, Int>()

    /** Acquires all [keys] in canonical sorted order and runs [block]. */
    open suspend fun <T> withLocks(keys: Collection<PathKey>, block: suspend () -> T): T {
        val uniqueSorted = keys.distinct().sorted()
        if (uniqueSorted.isEmpty()) return block()

        val acquired = ArrayList<Pair<PathKey, Entry>>(uniqueSorted.size)
        try {
            for (key in uniqueSorted) {
                val entry = synchronized(stateLock) {
                    val e = entries.getOrPut(key) { Entry() }
                    e.refs++
                    waiting[key] = (waiting[key] ?: 0) + 1
                    e
                }
                var locked = false
                try {
                    entry.mutex.lock()
                    locked = true
                    synchronized(stateLock) {
                        decrement(waiting, key)
                        held[key] = (held[key] ?: 0) + 1
                        acquired += key to entry
                    }
                } finally {
                    if (!locked) {
                        synchronized(stateLock) {
                            decrement(waiting, key)
                            releaseEntryLocked(key, entry)
                        }
                    }
                }
            }
            return block()
        } finally {
            for (index in acquired.indices.reversed()) {
                val (key, entry) = acquired[index]
                synchronized(stateLock) {
                    decrement(held, key)
                }
                entry.mutex.unlock()
                synchronized(stateLock) {
                    releaseEntryLocked(key, entry)
                }
            }
        }
    }

    suspend fun <T> withLocks(vararg keys: PathKey, block: suspend () -> T): T =
        withLocks(keys.toList(), block)

    suspend fun <T> withLock(key: PathKey, block: suspend () -> T): T =
        withLocks(listOf(key), block)

    fun snapshot(): Snapshot = synchronized(stateLock) {
        Snapshot(
            activeKeys = held.keys.toSortedSet(),
            waitingKeys = waiting.keys.toSortedSet(),
            activeAcquisitions = held.values.sum(),
            waitingAcquisitions = waiting.values.sum(),
            trackedKeys = entries.size,
        )
    }

    fun activeKeys(): Set<PathKey> = snapshot().activeKeys

    fun waitingKeys(): Set<PathKey> = snapshot().waitingKeys

    fun isHeld(key: PathKey): Boolean = synchronized(stateLock) { (held[key] ?: 0) > 0 }

    private fun releaseEntryLocked(key: PathKey, entry: Entry) {
        entry.refs--
        if (entry.refs <= 0 && entries[key] === entry) {
            entries.remove(key)
        }
    }

    private fun decrement(map: HashMap<PathKey, Int>, key: PathKey) {
        val current = map[key] ?: return
        if (current <= 1) map.remove(key) else map[key] = current - 1
    }
}
