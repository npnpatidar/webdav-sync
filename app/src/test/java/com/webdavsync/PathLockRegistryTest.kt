package com.webdavsync

import com.webdavsync.sync.PathKey
import com.webdavsync.sync.PathLockRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class PathLockRegistryTest {

    private fun key(path: String, local: String? = null): PathKey =
        PathKey.create("acct-1", "sync", path, local).getOrThrow()

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withTimeout(5_000) {
            while (!predicate()) yield()
        }
    }

    @Test
    fun sameKeySerializesAndTracksActiveWaitingAndCleanup() = runBlocking {
        val registry = PathLockRegistry()
        val k = key("a.txt")
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val first = launch {
            registry.withLock(k) {
                events += "first-enter"
                firstEntered.complete(Unit)
                releaseFirst.await()
                events += "first-exit"
            }
        }
        firstEntered.await()
        assertEquals(setOf(k), registry.activeKeys())
        assertEquals(setOf(k), registry.snapshot().activeKeys)
        assertEquals(1, registry.snapshot().activeAcquisitions)
        assertTrue(registry.isHeld(k))

        val second = launch {
            registry.withLock(k) {
                events += "second-enter"
                secondEntered.complete(Unit)
            }
        }
        awaitCondition { registry.waitingKeys().contains(k) }
        assertEquals(setOf(k), registry.waitingKeys())
        assertEquals(1, registry.snapshot().waitingAcquisitions)
        assertFalse("second must wait while first holds key", secondEntered.isCompleted)
        assertEquals(listOf("first-enter"), events)

        releaseFirst.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf("first-enter", "first-exit", "second-enter"), events)
        assertTrue(registry.activeKeys().isEmpty())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(0, registry.snapshot().activeAcquisitions)
        assertEquals(0, registry.snapshot().trackedKeys)
    }

    @Test
    fun differentKeysAcquireInParallel() = runBlocking {
        val registry = PathLockRegistry()
        val k1 = key("a.txt")
        val k2 = key("b.txt")
        val aEntered = CompletableDeferred<Unit>()
        val bEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val a = launch {
            registry.withLock(k1) {
                aEntered.complete(Unit)
                bEntered.await()
                release.await()
            }
        }
        val b = launch {
            registry.withLock(k2) {
                bEntered.complete(Unit)
                aEntered.await()
                release.await()
            }
        }
        withTimeout(5_000) {
            aEntered.await()
            bEntered.await()
        }
        // Both critical sections are concurrently active because keys differ.
        assertEquals(setOf(k1, k2), registry.activeKeys())
        release.complete(Unit)
        a.join()
        b.join()
        assertTrue(registry.activeKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)
    }

    @Test
    fun multiKeyAcquisitionIsDeterministicallySortedAndHoldsAllKeys() = runBlocking {
        val registry = PathLockRegistry()
        val k1 = key("a.txt")
        val k2 = key("b.txt")
        val k3 = key("c.txt")
        val order = listOf(k3, k1, k2)
        registry.withLocks(order) {
            assertEquals(setOf(k1, k2, k3), registry.activeKeys())
            assertEquals(3, registry.snapshot().activeAcquisitions)
        }
        assertTrue(registry.activeKeys().isEmpty())

        // Overlapping symmetric requests in opposite orders serialize, never deadlock.
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        coroutineScope {
            val a = launch {
                registry.withLocks(listOf(k1, k2, k3)) {
                    val now = active.incrementAndGet()
                    maxActive.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    yield()
                    active.decrementAndGet()
                }
            }
            val b = launch {
                registry.withLocks(listOf(k3, k2, k1)) {
                    val now = active.incrementAndGet()
                    maxActive.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    yield()
                    active.decrementAndGet()
                }
            }
            a.join()
            b.join()
        }
        assertEquals(1, maxActive.get())
        assertTrue(registry.activeKeys().isEmpty())
    }

    @Test
    fun duplicateKeysInOneRequestAreDeduplicatedNotReentrantDeadlock() = runBlocking {
        val registry = PathLockRegistry()
        val k = key("a.txt")
        var entered = false
        registry.withLocks(listOf(k, k, k)) {
            entered = true
            assertEquals(setOf(k), registry.activeKeys())
            assertEquals(1, registry.snapshot().activeAcquisitions)
        }
        assertTrue(entered)
        assertTrue(registry.activeKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)
    }

    @Test
    fun nonReentrantSameKeyTimesOutWithoutDeadlockOrStateLeak() = runBlocking {
        val registry = PathLockRegistry()
        val k = key("reentrant.txt")
        var innerTimedOut = false
        val outer = launch {
            registry.withLock(k) {
                val innerResult = runCatching {
                    withTimeout(100) {
                        registry.withLock(k) {
                            throw AssertionError("non-reentrant lock must not re-enter")
                        }
                    }
                }
                innerTimedOut = innerResult.exceptionOrNull() is TimeoutCancellationException
            }
        }
        withTimeout(5_000) { outer.join() }
        assertTrue("nested acquisition should time out, not deadlock", innerTimedOut)
        assertTrue(registry.activeKeys().isEmpty())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)
        var acquiredAfter = false
        registry.withLock(k) { acquiredAfter = true }
        assertTrue(acquiredAfter)
    }

    @Test
    fun cancellationWhileWaitingReleasesPreviouslyAcquiredKeys() = runBlocking {
        val registry = PathLockRegistry()
        val k1 = key("a.txt")
        val k2 = key("b.txt")
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = launch {
            registry.withLock(k2) {
                holderEntered.complete(Unit)
                releaseHolder.await()
            }
        }
        holderEntered.await()
        val waiterEntered = CompletableDeferred<Unit>()
        val waiter = launch {
            // Sorted order: k1 first (acquired), then k2 (blocked by holder).
            registry.withLocks(listOf(k2, k1)) {
                waiterEntered.complete(Unit)
            }
        }
        awaitCondition {
            registry.activeKeys().containsAll(listOf(k1, k2)) &&
                registry.waitingKeys().contains(k2)
        }
        assertFalse(waiterEntered.isCompleted)
        waiter.cancel()
        waiter.join()
        assertFalse(waiterEntered.isCompleted)
        assertEquals("k1 must be released on cancellation", setOf(k2), registry.activeKeys())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(1, registry.snapshot().activeAcquisitions)

        var reacquired = false
        registry.withLock(k1) { reacquired = true }
        assertTrue(reacquired)
        releaseHolder.complete(Unit)
        holder.join()
        assertTrue(registry.activeKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)
    }

    @Test
    fun cancellationInsideBlockReleasesAllHeldKeys() = runBlocking {
        val registry = PathLockRegistry()
        val k1 = key("a.txt")
        val k2 = key("b.txt")
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            registry.withLocks(listOf(k1, k2)) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        assertEquals(setOf(k1, k2), registry.activeKeys())
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(registry.activeKeys().isEmpty())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)

        var reacquired = false
        registry.withLocks(listOf(k2, k1)) { reacquired = true }
        assertTrue(reacquired)
    }

    @Test
    fun concurrentStressNeverOverlapsSameKeyAndLeavesNoState() = runBlocking {
        val registry = PathLockRegistry()
        val keys = (0 until 8).map { key("f$it.txt") }
        val activePerKey = ConcurrentHashMap<PathKey, AtomicInteger>()
        val maxPerKey = ConcurrentHashMap<PathKey, AtomicInteger>()
        val completed = AtomicInteger(0)
        val totalTasks = 300

        coroutineScope {
            repeat(totalTasks) { taskIndex ->
                val random = Random(taskIndex * 31 + 7)
                val selected = keys.filter { random.nextBoolean() }
                    .ifEmpty { listOf(keys[taskIndex % keys.size]) }
                launch(Dispatchers.Default) {
                    registry.withLocks(selected) {
                        val touched = mutableListOf<PathKey>()
                        try {
                            for (k in selected) {
                                val current = activePerKey.computeIfAbsent(k) { AtomicInteger(0) }
                                    .incrementAndGet()
                                maxPerKey.computeIfAbsent(k) { AtomicInteger(0) }
                                    .accumulateAndGet(current, { a, b -> maxOf(a, b) })
                                touched += k
                                yield()
                                assertTrue("same key overlapped: $k", current == 1)
                            }
                        } finally {
                            for (k in touched) {
                                activePerKey.getValue(k).decrementAndGet()
                            }
                        }
                    }
                    completed.incrementAndGet()
                }
            }
        }
        assertEquals(totalTasks, completed.get())
        assertTrue(maxPerKey.values.all { it.get() == 1 })
        assertTrue(registry.activeKeys().isEmpty())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)
    }
}
