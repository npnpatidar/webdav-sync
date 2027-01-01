package com.webdavsync

import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.sync.HashCacheSession
import com.webdavsync.sync.LocalHashCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** ARCH-03 Slice B1 thread-safe [HashCacheSession] unit tests. */
class HashCacheSessionTest {

    private val scope = LocalHashCache.testScope("session")

    private fun hash(seed: String): String = LocalHashCache.sha256Hex("h:$seed")

    private fun entry(
        path: String,
        size: Long = 5L,
        mtime: Long = 500L,
        hash: String = hash(path),
        entryScope: String = scope,
    ): LocalHashCacheEntry = LocalHashCache.entryFor(
        ruleId = "r1",
        scope = entryScope,
        relativePath = path,
        fileSize = size,
        lastModifiedMs = mtime,
        hash = hash,
        updatedAtEpochMs = 100L,
    )!!

    private class FakePersist(
        private val ruleId: String,
        private val scope: String,
    ) {
        val upsertsByPath = LinkedHashMap<String, LocalHashCacheEntry>()
        val removedPaths = LinkedHashSet<String>()
        val calls = mutableListOf<Pair<List<String>, Set<String>>>()
        var result: Boolean = true
        var exception: Exception? = null
        var firstCallHook: (suspend () -> Unit)? = null
        private var callCount = 0

        suspend fun persist(upserts: List<LocalHashCacheEntry>, removals: Set<String>): Boolean {
            val call = ++callCount
            calls += upserts.map { it.relativePath } to removals.toSet()
            if (call == 1) firstCallHook?.invoke()
            exception?.let {
                exception = null
                throw it
            }
            if (!result) return false
            for (path in removals) {
                upsertsByPath.remove(path)
                removedPaths.add(path)
            }
            for (entry in upserts) {
                upsertsByPath[entry.relativePath] = entry
                removedPaths.remove(entry.relativePath)
            }
            return true
        }
    }

    private fun session(
        persist: FakePersist,
        enabled: Boolean = true,
        initial: List<LocalHashCacheEntry> = emptyList(),
        nowMs: () -> Long = { 100L },
        monotonicNowMs: () -> Long = { 1_000L },
    ) = HashCacheSession(
        ruleId = "r1",
        scope = scope,
        enabled = enabled,
        initialEntries = initial,
        nowMs = nowMs,
        monotonicNowMs = monotonicNowMs,
        persist = { upserts, removals -> persist.persist(upserts, removals) },
    )

    @Test
    fun disabledSessionAlwaysComputesWithoutStagingOrPersistence() {
        val persist = FakePersist("r1", scope)
        val session = session(persist, enabled = false, initial = listOf(entry("a")))
        var computes = 0
        runBlocking {
            assertEquals("computed-1", session.cachedOrHash("a", 5L, 500L) {
                computes++
                "computed-1"
            })
            assertEquals("computed-2", session.cachedOrHash("a", 5L, 500L) {
                computes++
                "computed-2"
            })
            session.recordKnown("b", 5L, 500L, hash("b"))
            session.invalidate("a")
            session.retainLocalPaths(emptySet())
            assertFalse(session.checkpoint())
            session.flush()
        }
        assertEquals(2, computes)
        assertFalse(session.isActive())
        assertTrue(persist.calls.isEmpty())
        assertTrue(persist.upsertsByPath.isEmpty())
    }

    @Test
    fun matchingInitialEntryIsReusedAndMetadataChangeRecomputesAndPersists() {
        val persist = FakePersist("r1", scope)
        val initial = entry("a", size = 5L, mtime = 500L)
        val wrongScope = LocalHashCache.testScope("other")
        val session = session(
            persist,
            initial = listOf(initial, entry("wrong-scope", entryScope = wrongScope)),
        )
        var computes = 0
        val replacement = hash("a-v2")
        runBlocking {
            assertEquals(initial.hash, session.cachedOrHash("a", 5L, 500L) {
                computes++
                hash("unexpected")
            })
            // Wrong-scope initial entries are ignored and recomputed.
            assertEquals(hash("wrong-scope"), session.cachedOrHash("wrong-scope", 5L, 500L) {
                computes++
                hash("wrong-scope")
            })
            assertEquals(1, computes)

            // Size change misses cache, computes and stages a replacement.
            assertEquals(replacement, session.cachedOrHash("a", 6L, 500L) {
                computes++
                replacement
            })
            assertEquals(2, computes)
            // New metadata now hits the staged entry without recomputing.
            assertEquals(replacement, session.cachedOrHash("a", 6L, 500L) {
                computes++
                hash("never")
            })
            assertEquals(2, computes)
            session.flush()
        }
        assertEquals(1, persist.calls.size)
        assertEquals(replacement, persist.upsertsByPath["a"]?.hash)
        assertEquals(hash("wrong-scope"), persist.upsertsByPath["wrong-scope"]?.hash)
    }

    @Test
    fun recordInvalidateAndRetainCoalesceBeforeSingleFlush() {
        val persist = FakePersist("r1", scope)
        val session = session(persist, initial = listOf(entry("a"), entry("b"), entry("gone")))
        runBlocking {
            session.recordKnown("a", 5L, 500L, hash("a-new"))
            session.recordKnown("b", 5L, 500L, hash("b-new"))
            session.recordKnown("null-hash", 5L, 500L, null)
            session.invalidate("a")
            session.recordKnown("a", 5L, 500L, hash("a-final"))
            // b is no longer present locally -> staged removal overrides upsert.
            session.retainLocalPaths(setOf("a"))
            session.flush()
            // No pending entries remains -> flush is a no-op.
            session.flush()
            session.checkpoint()
        }
        assertEquals(1, persist.calls.size)
        val batch = persist.calls.single()
        assertEquals(listOf("a"), batch.first)
        assertEquals(setOf("b", "gone"), batch.second)
        assertEquals(hash("a-final"), persist.upsertsByPath["a"]?.hash)
        assertFalse(persist.upsertsByPath.containsKey("b"))
        assertFalse(persist.upsertsByPath.containsKey("gone"))
        assertTrue(persist.removedPaths.containsAll(setOf("b", "gone")))
    }

    @Test
    fun storeExceptionRetainsPendingAndRejectionStopsFutureWrites() {
        val persist = FakePersist("r1", scope)
        persist.exception = IOException("disk full")
        val session = session(persist)
        runBlocking {
            session.recordKnown("a", 5L, 500L, hash("a"))
            assertFalse(session.checkpoint())
            assertTrue(session.isActive())
            // Retry succeeds and persists the retained entry (not lost).
            assertTrue(session.checkpoint())
        }
        assertEquals(hash("a"), persist.upsertsByPath["a"]?.hash)

        // Store rejection (rule deleted/disabled or scope changed) clears and
        // permanently stops cache writes without resurrecting stale entries.
        val rejectedPersist = FakePersist("r1", scope)
        rejectedPersist.result = false
        val rejected = session(rejectedPersist)
        var computes = 0
        runBlocking {
            rejected.recordKnown("b", 5L, 500L, hash("b"))
            assertFalse(rejected.checkpoint())
            assertFalse(rejected.isActive())
            rejected.recordKnown("c", 5L, 500L, hash("c"))
            rejected.invalidate("a")
            rejected.retainLocalPaths(emptySet())
            assertFalse(rejected.checkpoint())
            rejected.flush()
            assertEquals("direct", rejected.cachedOrHash("b", 5L, 500L) {
                computes++
                "direct"
            })
        }
        assertEquals(1, computes)
        assertEquals(1, rejectedPersist.calls.size)
        assertTrue(rejectedPersist.upsertsByPath.isEmpty())
    }

    @Test
    fun cancellationDuringCheckpointRetainsPendingForLaterFlush() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val persist = FakePersist("r1", scope)
        persist.firstCallHook = {
            entered.complete(Unit)
            gate.await()
        }
        val session = session(persist)
        runBlocking {
            session.recordKnown("a", 5L, 500L, hash("a"))
            val checkpoint = launch(Dispatchers.Default) {
                try {
                    session.checkpoint()
                } catch (e: CancellationException) {
                    throw e
                }
            }
            entered.await()
            checkpoint.cancel()
            checkpoint.join()
            assertTrue(session.isActive())
            // Pending entry was retained across cancellation and persists now.
            assertTrue(session.checkpoint())
        }
        assertEquals(hash("a"), persist.upsertsByPath["a"]?.hash)
        assertEquals(2, persist.calls.size)
    }

    @Test
    fun concurrentStagingDuringInFlightCheckpointDoesNotLoseNewerWrites() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val persist = FakePersist("r1", scope)
        persist.firstCallHook = {
            entered.complete(Unit)
            gate.await()
        }
        val session = session(persist)
        val hashA1 = hash("a-v1")
        val hashA2 = hash("a-v2")
        val hashC = hash("c")
        runBlocking {
            session.recordKnown("a", 5L, 500L, hashA1)
            val checkpoint = launch(Dispatchers.Default) { session.checkpoint() }
            entered.await()
            // Stage writes/removals while the store write is suspended.
            session.invalidate("b")
            val writerA = launch(start = CoroutineStart.UNDISPATCHED) {
                session.recordKnown("a", 6L, 600L, hashA2)
            }
            val writerC = launch(start = CoroutineStart.UNDISPATCHED) {
                session.recordKnown("c", 7L, 700L, hashC)
            }
            gate.complete(Unit)
            checkpoint.join()
            writerA.join()
            writerC.join()
            session.flush()
        }
        assertEquals(listOf("a"), persist.calls.first().first)
        assertEquals(hashA2, persist.upsertsByPath["a"]?.hash)
        assertEquals(hashC, persist.upsertsByPath["c"]?.hash)
        assertTrue(persist.removedPaths.contains("b"))
    }

    @Test
    fun adaptiveEntryThresholdStillTriggersBoundedProgressiveCheckpoint() {
        val persist = FakePersist("r1", scope)
        val session = session(persist)
        val total = LocalHashCache.CHECKPOINT_ENTRY_INTERVAL
        runBlocking {
            for (i in 0 until total - 1) {
                session.recordKnown("f$i.txt", 5L, 500L, hash("f$i"))
            }
            assertEquals("below threshold must not flush", 0, persist.calls.size)
            session.recordKnown("f${total - 1}.txt", 5L, 500L, hash("last"))
        }
        assertEquals(1, persist.calls.size)
        assertEquals(total, persist.upsertsByPath.size)
        assertTrue(persist.upsertsByPath.containsKey("f${total - 1}.txt"))
        assertNull(persist.upsertsByPath["missing"])
    }

    @Test
    fun wrongRuleInitialEntriesAreIgnoredAndRecomputed() {
        val persist = FakePersist("r1", scope)
        val wrongRule = LocalHashCache.entryFor(
            ruleId = "other-rule",
            scope = scope,
            relativePath = "a",
            fileSize = 5L,
            lastModifiedMs = 500L,
            hash = hash("wrong-rule"),
            updatedAtEpochMs = 100L,
        )!!
        val session = session(persist, initial = listOf(wrongRule))
        var computes = 0
        runBlocking {
            assertEquals(hash("a"), session.cachedOrHash("a", 5L, 500L) {
                computes++
                hash("a")
            })
            assertEquals(1, computes)
            // Reuses the freshly computed staged entry, not the wrong-rule one.
            assertEquals(hash("a"), session.cachedOrHash("a", 5L, 500L) {
                computes++
                hash("never")
            })
            assertEquals(1, computes)
            session.flush()
        }
        assertEquals(hash("a"), persist.upsertsByPath["a"]?.hash)
        assertEquals(1, persist.calls.size)
    }

    @Test
    fun adaptiveCheckpointThresholdDoublesAndTimeIntervalTriggers() {
        var monotonic = 1_000L
        val persist = FakePersist("r1", scope)
        val session = session(persist, monotonicNowMs = { monotonic })
        var index = 0
        fun addEntries(count: Int) {
            repeat(count) {
                val path = "f${index++}.txt"
                runBlocking { session.recordKnown(path, 5L, 500L, hash(path)) }
            }
        }
        addEntries(LocalHashCache.CHECKPOINT_ENTRY_INTERVAL)
        assertEquals(1, persist.calls.size)
        // First successful entry checkpoint doubled the threshold to 400.
        addEntries(399)
        assertEquals(1, persist.calls.size)
        addEntries(1)
        assertEquals(2, persist.calls.size)
        // Second successful entry checkpoint doubled it to 800.
        addEntries(799)
        assertEquals(2, persist.calls.size)
        addEntries(1)
        assertEquals(3, persist.calls.size)
        // Persisted batches match the growing thresholds.
        assertEquals(200, persist.calls[0].first.size)
        assertEquals(400, persist.calls[1].first.size)
        assertEquals(800, persist.calls[2].first.size)
        assertEquals(1_400, persist.upsertsByPath.size)

        // Slow path: a single pending entry flushes once the time interval elapses.
        var time = 1_000L
        val timedPersist = FakePersist("r1", scope)
        val timed = session(timedPersist, monotonicNowMs = { time })
        runBlocking {
            timed.recordKnown("t1", 5L, 500L, hash("t1"))
            assertEquals(0, timedPersist.calls.size)
            time += LocalHashCache.CHECKPOINT_TIME_INTERVAL_MS - 1L
            timed.recordKnown("t2", 5L, 500L, hash("t2"))
            assertEquals(0, timedPersist.calls.size)
            time += 1L
            timed.recordKnown("t3", 5L, 500L, hash("t3"))
        }
        assertEquals(1, timedPersist.calls.size)
        assertEquals(setOf("t1", "t2", "t3"), timedPersist.upsertsByPath.keys)

        // Helper edges: near-Long.MAX with now == last is not due; adaptive
        // interval saturates at its cap.
        assertFalse(
            LocalHashCache.shouldCheckpoint(
                pendingCount = 1,
                lastCheckpointMs = Long.MAX_VALUE - 5L,
                nowMs = Long.MAX_VALUE - 5L,
                entryInterval = 0,
                timeIntervalMs = 10L,
            ),
        )
        assertTrue(
            LocalHashCache.shouldCheckpoint(
                1,
                lastCheckpointMs = Long.MAX_VALUE - 15L,
                nowMs = Long.MAX_VALUE - 5L,
                entryInterval = 0,
                timeIntervalMs = 10L,
            ),
        )
        assertTrue(
            LocalHashCache.shouldCheckpoint(
                1,
                lastCheckpointMs = Long.MIN_VALUE,
                nowMs = 0L,
                entryInterval = 0,
                timeIntervalMs = 10L,
            ),
        )
        assertEquals(LocalHashCache.CHECKPOINT_ENTRY_INTERVAL, LocalHashCache.nextCheckpointEntryInterval(0))
        assertEquals(400, LocalHashCache.nextCheckpointEntryInterval(200))
        assertEquals(800, LocalHashCache.nextCheckpointEntryInterval(400))
        assertEquals(1_600, LocalHashCache.nextCheckpointEntryInterval(800))
        assertEquals(3_200, LocalHashCache.nextCheckpointEntryInterval(1_600))
        assertEquals(4_000, LocalHashCache.nextCheckpointEntryInterval(3_200))
        assertEquals(4_000, LocalHashCache.nextCheckpointEntryInterval(4_000))
        assertEquals(300, LocalHashCache.nextCheckpointEntryInterval(200, maxInterval = 300))
    }

    @Test
    fun invalidateDuringInFlightComputePreventsStaleCacheResurrection() = runBlocking {
        val persist = FakePersist("r1", scope)
        val session = session(persist)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var computes = 0
        val job = async(Dispatchers.Default) {
            session.cachedOrHash("a", 5L, 500L) {
                computes++
                started.complete(Unit)
                gate.await()
                hash("a-old")
            }
        }
        started.await()
        session.invalidate("a")
        gate.complete(Unit)
        assertEquals(hash("a-old"), job.await())
        assertEquals(1, computes)

        // Stale compute must not stage an upsert after the invalidation; only
        // the staged removal is persisted.
        assertTrue(session.checkpoint())
        assertEquals(1, persist.calls.size)
        assertTrue(persist.calls[0].first.isEmpty())
        assertEquals(setOf("a"), persist.calls[0].second)
        assertFalse(persist.upsertsByPath.containsKey("a"))

        // A later lookup recomputes instead of hitting a resurrected value.
        assertEquals(hash("a-new"), session.cachedOrHash("a", 5L, 500L) {
            computes++
            hash("a-new")
        })
        assertEquals(2, computes)
        session.flush()
        assertEquals(hash("a-new"), persist.upsertsByPath["a"]?.hash)
    }

    @Test
    fun retainDuringInFlightComputeCancelsStaleStagingForRemovedPaths() = runBlocking {
        val persist = FakePersist("r1", scope)
        val session = session(persist, initial = listOf(entry("a", size = 5L, mtime = 500L)))
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var computes = 0
        val job = async(Dispatchers.Default) {
            session.cachedOrHash("a", 6L, 500L) {
                computes++
                started.complete(Unit)
                gate.await()
                hash("a-old")
            }
        }
        started.await()
        session.retainLocalPaths(emptySet())
        gate.complete(Unit)
        assertEquals(hash("a-old"), job.await())
        assertEquals(1, computes)
        assertTrue(session.checkpoint())
        assertEquals(1, persist.calls.size)
        assertTrue(persist.calls[0].first.isEmpty())
        assertEquals(setOf("a"), persist.calls[0].second)
        assertFalse(persist.upsertsByPath.containsKey("a"))

        assertEquals(hash("a-new"), session.cachedOrHash("a", 6L, 500L) {
            computes++
            hash("a-new")
        })
        assertEquals(2, computes)

        // Even a path that was never committed (absent from entries) has its
        // in-flight compute canceled when retain prunes it from the listing.
        val freshPersist = FakePersist("r1", scope)
        val fresh = session(freshPersist)
        val freshStarted = CompletableDeferred<Unit>()
        val freshGate = CompletableDeferred<Unit>()
        var freshComputes = 0
        val freshJob = async(Dispatchers.Default) {
            fresh.cachedOrHash("new-path", 5L, 500L) {
                freshComputes++
                freshStarted.complete(Unit)
                freshGate.await()
                hash("new-old")
            }
        }
        freshStarted.await()
        fresh.retainLocalPaths(emptySet())
        freshGate.complete(Unit)
        assertEquals(hash("new-old"), freshJob.await())
        assertTrue(fresh.checkpoint())
        assertTrue(freshPersist.calls.isEmpty())
        assertEquals(hash("new-new"), fresh.cachedOrHash("new-path", 5L, 500L) {
            freshComputes++
            hash("new-new")
        })
        assertEquals(2, freshComputes)
    }

    @Test
    fun newerRecordKnownDuringInFlightComputeWinsOverStaleStage() = runBlocking {
        val persist = FakePersist("r1", scope)
        val session = session(persist)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val job = async(Dispatchers.Default) {
            session.cachedOrHash("a", 5L, 500L) {
                started.complete(Unit)
                gate.await()
                hash("old")
            }
        }
        started.await()
        session.recordKnown("a", 5L, 500L, hash("new"))
        gate.complete(Unit)
        assertEquals(hash("old"), job.await())

        var computes = 0
        assertEquals(hash("new"), session.cachedOrHash("a", 5L, 500L) {
            computes++
            hash("never")
        })
        assertEquals(0, computes)
        session.flush()
        assertEquals(hash("new"), persist.upsertsByPath["a"]?.hash)
    }
}
