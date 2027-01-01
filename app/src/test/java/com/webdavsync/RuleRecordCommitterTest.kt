package com.webdavsync

import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.RuleRecordCommitter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** ARCH-03 Slice B1 [RuleRecordCommitter] tests. */
class RuleRecordCommitterTest {

    private val scope = LocalHashCache.testScope("committer")

    private fun record(path: String, localUri: String = "content://doc/$path") = SyncedFileRecord(
        localUri = localUri,
        ruleId = "r1",
        relativePath = path,
        syncedAtEpochMs = 100L,
        direction = "UPLOAD",
        localSize = 5L,
        localModified = 500L,
        remoteSize = 5L,
        remoteModified = 600L,
        remoteEtag = "\"e-$path\"",
        localHash = LocalHashCache.sha256Hex("h:$path"),
    )

    private fun hashEntry(path: String, seed: String = path): LocalHashCacheEntry =
        LocalHashCache.entryFor(
            ruleId = "r1",
            scope = scope,
            relativePath = path,
            fileSize = 5L,
            lastModifiedMs = 500L,
            hash = LocalHashCache.sha256Hex("h:$seed"),
            updatedAtEpochMs = 100L,
        )!!

    @Test
    fun concurrentEnqueuesSerializeCommitCallbacksAndNeverLoseRecords() {
        val committed = Collections.synchronizedList(mutableListOf<SyncedFileRecord>())
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 2,
            maxPendingHashEntries = 100,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                yield()
                committed.addAll(batch)
                active.decrementAndGet()
                true
            },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            val jobs = (0 until 12).map { i ->
                launch(Dispatchers.Default) {
                    assertTrue(committer.record(record("f$i.txt")))
                }
            }
            jobs.forEach { it.join() }
            assertTrue(committer.flush())
        }
        assertEquals("all records committed exactly once", 12, committed.size)
        assertEquals(
            (0 until 12).map { "f$it.txt" }.toSet(),
            committed.map { it.relativePath }.toSet(),
        )
        assertEquals("commit callback must never overlap", 1, maxActive.get())
        assertEquals(
            RuleRecordCommitter.PendingCounts(0, 0, 0),
            runBlocking { committer.pendingCounts() },
        )
    }

    @Test
    fun recordThresholdAndHashThresholdBatchAndCoalesceDeterministically() {
        val recordBatches = mutableListOf<List<String>>()
        val hashBatches = mutableListOf<Pair<List<String>, Set<String>>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 3,
            maxPendingHashEntries = 2,
            flushIntervalMs = 10_000L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordBatches += batch.map { it.relativePath }
                true
            },
            commitHashCache = { upserts, removals ->
                hashBatches += upserts.map { it.relativePath } to removals
                true
            },
        )
        runBlocking {
            assertTrue(committer.record(record("r1.txt")))
            assertTrue(committer.record(record("r2.txt")))
            assertTrue(recordBatches.isEmpty())
            assertTrue(committer.record(record("r3.txt")))
            assertEquals(listOf(listOf("r1.txt", "r2.txt", "r3.txt")), recordBatches)

            assertTrue(committer.recordHashUpsert(hashEntry("a.txt", "a1")))
            assertTrue(committer.recordHashUpsert(hashEntry("b.txt", "b1")))
            assertEquals(1, hashBatches.size)
            assertEquals(listOf("a.txt", "b.txt"), hashBatches.single().first)
            assertTrue(hashBatches.single().second.isEmpty())
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun coalescesHashUpsertsAndRemovalsLastWriteWins() {
        val hashBatches = mutableListOf<Pair<List<LocalHashCacheEntry>, Set<String>>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 10_000L,
            clockMs = { 0L },
            commitRecords = { true },
            commitHashCache = { upserts, removals ->
                hashBatches += upserts to removals
                true
            },
        )
        runBlocking {
            committer.recordHashUpsert(hashEntry("a.txt", "a1"))
            committer.recordHashUpsert(hashEntry("a.txt", "a2"))
            committer.recordHashRemoval("b.txt")
            committer.recordHashUpsert(hashEntry("b.txt", "b2"))
            committer.recordHashRemoval("c.txt")
            committer.recordHashRemoval("c.txt")
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 2, 1),
                committer.pendingCounts(),
            )
            assertTrue(committer.flush())
        }
        val batch = hashBatches.single()
        assertEquals(listOf("a.txt", "b.txt"), batch.first.map { it.relativePath })
        assertEquals(hashEntry("a.txt", "a2").hash, batch.first.first { it.relativePath == "a.txt" }.hash)
        assertEquals(hashEntry("b.txt", "b2").hash, batch.first.first { it.relativePath == "b.txt" }.hash)
        assertEquals(setOf("c.txt"), batch.second)
        assertEquals(
            RuleRecordCommitter.PendingCounts(0, 0, 0),
            runBlocking { committer.pendingCounts() },
        )
    }

    @Test
    fun timeIntervalUsesInjectedClockAndFlushIfDueDoesNotSleep() {
        var now = 0L
        val batches = mutableListOf<List<String>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 1_000L,
            clockMs = { now },
            commitRecords = { batch ->
                batches += batch.map { it.relativePath }
                true
            },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            assertTrue(committer.record(record("r1.txt")))
            now = 999L
            assertTrue(committer.record(record("r2.txt")))
            assertTrue(committer.flushIfDue())
            assertTrue("not due before interval", batches.isEmpty())
            now = 1_000L
            assertTrue(committer.flushIfDue())
            assertEquals(listOf(listOf("r1.txt", "r2.txt")), batches)
            assertTrue(committer.record(record("r3.txt")))
            assertTrue(batches.size == 1)
            now = 2_000L
            assertTrue(committer.flushIfDue())
            assertEquals(listOf("r3.txt"), batches.last())
        }
    }

    @Test
    fun exceptionDuringCommitRetainsPendingAndRetryCommitsWithoutLoss() {
        var failOnce = true
        val committed = mutableListOf<String>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 1,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                if (failOnce) {
                    failOnce = false
                    throw IOException("store busy")
                }
                committed += batch.map { it.relativePath }
                true
            },
            commitHashCache = { _, _ -> true },
        )
        try {
            runBlocking { committer.record(record("a.txt")) }
            fail("expected commit failure")
        } catch (_: IOException) {
            // Expected: pending batch must be retained.
        }
        assertEquals(
            RuleRecordCommitter.PendingCounts(1, 0, 0),
            runBlocking { committer.pendingCounts() },
        )
        runBlocking { assertTrue(committer.flush()) }
        assertEquals(listOf("a.txt"), committed)
        assertEquals(
            RuleRecordCommitter.PendingCounts(0, 0, 0),
            runBlocking { committer.pendingCounts() },
        )
    }

    @Test
    fun cancellationDuringFlushRetainsPendingUntilNonCancellableFlush() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val committed = mutableListOf<String>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                calls++
                if (calls == 1) {
                    entered.complete(Unit)
                    gate.await()
                }
                committed += batch.map { it.relativePath }
                true
            },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            committer.record(record("a.txt"))
            val flushJob = launch(Dispatchers.Default) {
                try {
                    committer.flush()
                } catch (e: CancellationException) {
                    throw e
                }
            }
            entered.await()
            flushJob.cancel()
            flushJob.join()
            assertEquals(1, committer.pendingCounts().records)
            assertTrue(committer.flushNonCancellable())
        }
        assertEquals(listOf("a.txt"), committed)
        assertEquals(0, runBlocking { committer.pendingCounts().records })
    }

    @Test
    fun flushNonCancellablePersistsInsideCancelledCoroutineContext() {
        val committed = Collections.synchronizedList(mutableListOf<String>())
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                committed.addAll(batch.map { it.relativePath })
                true
            },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            val job = launch(Dispatchers.Default) {
                committer.record(record("cancelled.txt"))
                coroutineContext[Job]!!.cancel()
                assertTrue(committer.flushNonCancellable())
            }
            job.join()
        }
        assertEquals(listOf("cancelled.txt"), committed)
    }

    @Test
    fun rejectedCallbacksClearPendingAndStopFurtherWritesIndependently() {
        var recordCalls = 0
        var hashCalls = 0
        val recordRejected = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 1,
            maxPendingHashEntries = 1,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = {
                recordCalls++
                false
            },
            commitHashCache = { _, _ ->
                hashCalls++
                true
            },
        )
        runBlocking {
            assertFalse(recordRejected.record(record("a.txt")))
            assertTrue(recordRejected.recordsRejected)
            assertFalse(recordRejected.hashCacheRejected)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                recordRejected.pendingCounts(),
            )
            // Further record enqueues are ignored without invoking callbacks.
            assertFalse(recordRejected.record(record("b.txt")))
            assertEquals(1, recordCalls)
            // Hash path remains independent and still commits.
            assertTrue(recordRejected.recordHashUpsert(hashEntry("h.txt")))
            assertEquals(1, hashCalls)
        }

        var hashRejectCalls = 0
        val hashRejected = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 1,
            maxPendingHashEntries = 1,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { true },
            commitHashCache = { _, _ ->
                hashRejectCalls++
                false
            },
        )
        runBlocking {
            assertFalse(hashRejected.recordHashUpsert(hashEntry("x.txt")))
            assertTrue(hashRejected.hashCacheRejected)
            assertFalse(hashRejected.recordHashUpsert(hashEntry("y.txt")))
            assertFalse(hashRejected.recordHashRemoval("z.txt"))
            assertEquals(1, hashRejectCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                hashRejected.pendingCounts(),
            )
        }
    }

    @Test
    fun recordBatchAndHashBatchCommitInDeterministicOrder() {
        val events = mutableListOf<String>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                events += "records:" + batch.joinToString(",") { it.relativePath }
                true
            },
            commitHashCache = { upserts, removals ->
                events += "hash:" + upserts.joinToString(",") { it.relativePath } +
                    "|remove:" + removals.sorted().joinToString(",")
                true
            },
        )
        runBlocking {
            committer.record(record("b.txt"))
            committer.record(record("a.txt"))
            committer.recordHashRemoval("gone.txt")
            committer.recordHashUpsert(hashEntry("a.txt"))
            assertTrue(committer.flush())
        }
        assertEquals(
            listOf(
                "records:b.txt,a.txt",
                "hash:a.txt|remove:gone.txt",
            ),
            events,
        )
    }

    @Test
    fun hashFailureAfterRecordsCommitRetainsOnlyFailingQueueWithoutDuplicateRetry() {
        var failHash = true
        val recordBatches = mutableListOf<List<String>>()
        val hashBatches = mutableListOf<List<String>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordBatches += batch.map { it.relativePath }
                true
            },
            commitHashCache = { upserts, _ ->
                hashBatches += upserts.map { it.relativePath }
                if (failHash) {
                    failHash = false
                    throw IOException("hash cache busy")
                }
                true
            },
        )
        runBlocking {
            assertTrue(committer.record(record("a.txt")))
            assertTrue(committer.recordHashUpsert(hashEntry("a.txt")))
            try {
                committer.flush()
                fail("expected hash failure")
            } catch (_: IOException) {
                // Expected: records already committed, hash retained.
            }
            assertEquals(listOf(listOf("a.txt")), recordBatches)
            assertEquals(1, hashBatches.size)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 1, 0),
                committer.pendingCounts(),
            )
            // Retry commits only the retained hash queue; records are not re-sent.
            assertTrue(committer.flush())
            assertEquals(listOf(listOf("a.txt")), recordBatches)
            assertEquals(2, hashBatches.size)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun hashCancellationAfterRecordsCommitRetainsHashQueueUntilRetry() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val recordBatches = mutableListOf<List<String>>()
        var hashCalls = 0
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordBatches += batch.map { it.relativePath }
                true
            },
            commitHashCache = { _, _ ->
                hashCalls++
                if (hashCalls == 1) {
                    entered.complete(Unit)
                    gate.await()
                }
                true
            },
        )
        runBlocking {
            assertTrue(committer.record(record("a.txt")))
            assertTrue(committer.recordHashUpsert(hashEntry("a.txt")))
            val flushJob = launch(Dispatchers.Default) {
                try {
                    committer.flush()
                } catch (e: CancellationException) {
                    throw e
                }
            }
            entered.await()
            flushJob.cancel()
            flushJob.join()
            assertEquals(listOf(listOf("a.txt")), recordBatches)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 1, 0),
                committer.pendingCounts(),
            )
            assertTrue(committer.flushNonCancellable())
            assertEquals(listOf(listOf("a.txt")), recordBatches)
            assertEquals(2, hashCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun recordsFailureRetainsOnlyRecordsWhileHashQueueStillCommits() {
        var failRecords = true
        var recordCalls = 0
        var hashCalls = 0
        val committedRecords = mutableListOf<String>()
        val committedHash = mutableListOf<String>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordCalls++
                if (failRecords) {
                    failRecords = false
                    throw IOException("records busy")
                }
                committedRecords += batch.map { it.relativePath }
                true
            },
            commitHashCache = { upserts, _ ->
                hashCalls++
                committedHash += upserts.map { it.relativePath }
                true
            },
        )
        runBlocking {
            assertTrue(committer.record(record("r.txt")))
            assertTrue(committer.recordHashUpsert(hashEntry("h.txt")))
            try {
                committer.flush()
                fail("expected records failure")
            } catch (_: IOException) {
                // Expected: failing records retained; hash independently committed.
            }
            assertEquals(
                RuleRecordCommitter.PendingCounts(1, 0, 0),
                committer.pendingCounts(),
            )
            assertEquals(listOf("h.txt"), committedHash)
            assertTrue(committer.flush())
            assertEquals(listOf("r.txt"), committedRecords)
            assertEquals(1, hashCalls)
            assertEquals(2, recordCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun bothQueuesRejectedReturnsFalseAndRemainsRejected() {
        var recordCalls = 0
        var hashCalls = 0
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = {
                recordCalls++
                false
            },
            commitHashCache = { _, _ ->
                hashCalls++
                false
            },
        )
        runBlocking {
            assertTrue(committer.record(record("a.txt")))
            assertTrue(committer.recordHashUpsert(hashEntry("a.txt")))
            assertFalse(committer.flush())
            assertTrue(committer.recordsRejected)
            assertTrue(committer.hashCacheRejected)
            assertTrue(committer.isRejected)
            assertEquals(1, recordCalls)
            assertEquals(1, hashCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
            // Once both queues are rejected flush still reports not accepted.
            assertFalse(committer.flush())
            assertFalse(committer.record(record("b.txt")))
            assertFalse(committer.recordHashUpsert(hashEntry("b.txt")))
            assertEquals(1, recordCalls)
            assertEquals(1, hashCalls)
        }
    }

    @Test
    fun autoFlushFailureInOtherQueueIsRetainedWithoutFailingCommittedEnqueue() {
        var hashCalls = 0
        var recordCalls = 0
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 1,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordCalls++
                assertEquals(listOf("a.txt"), batch.map { it.relativePath })
                true
            },
            commitHashCache = { _, _ ->
                hashCalls++
                if (hashCalls == 1) throw IOException("hash cache busy")
                true
            },
        )
        runBlocking {
            assertTrue(committer.recordHashUpsert(hashEntry("a.txt")))
            // Record threshold auto-flush commits records then hash fails; the
            // already-committed record enqueue still reports true (per-queue
            // semantics) and the hash queue stays pending for retry.
            assertTrue(committer.record(record("a.txt")))
            assertEquals(1, recordCalls)
            assertEquals(1, hashCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 1, 0),
                committer.pendingCounts(),
            )
            assertTrue(committer.flush())
            assertEquals(1, recordCalls)
            assertEquals(2, hashCalls)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun commitBatchFalseRejectsRecordsWithoutFlushingPendingHashQueue() {
        var recordCalls = 0
        val hashBatches = mutableListOf<List<String>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { throw IllegalStateException("override expected") },
            commitHashCache = { upserts, _ ->
                hashBatches += upserts.map { it.relativePath }
                true
            },
        )
        runBlocking {
            assertTrue(committer.recordHashUpsert(hashEntry("h.txt")))
            assertFalse(committer.commitBatch(listOf(record("a.txt"))) { batch ->
                recordCalls++
                assertEquals(listOf("a.txt"), batch.map { it.relativePath })
                false
            })
            assertTrue(committer.recordsRejected)
            assertFalse(committer.hashCacheRejected)
            assertEquals(
                "pending hash queue is records-only untouched by commitBatch",
                RuleRecordCommitter.PendingCounts(0, 1, 0),
                committer.pendingCounts(),
            )
            // Rejected record queue ignores later commitBatch overrides.
            assertFalse(committer.commitBatch(listOf(record("b.txt"))) {
                recordCalls++
                true
            })
            assertEquals(1, recordCalls)
            assertTrue("hash queue remains independent", committer.flushHashOnly())
            assertEquals(listOf(listOf("h.txt")), hashBatches)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun commitBatchExceptionRetainsPendingRecordsAndRetryCommitsAllWithoutDuplicate() {
        var failOnce = true
        val committed = mutableListOf<List<String>>()
        val hashBatches = mutableListOf<List<String>>()
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { throw IllegalStateException("override expected") },
            commitHashCache = { upserts, _ ->
                hashBatches += upserts.map { it.relativePath }
                true
            },
        )
        runBlocking {
            assertTrue(committer.recordHashUpsert(hashEntry("h.txt")))
            try {
                committer.commitBatch(listOf(record("a.txt"))) { batch ->
                    if (failOnce) {
                        failOnce = false
                        throw IOException("store busy")
                    }
                    committed += batch.map { it.relativePath }
                    true
                }
                fail("expected commitBatch failure")
            } catch (_: IOException) {
                // Expected: pending records retained for retry.
            }
            assertEquals(
                RuleRecordCommitter.PendingCounts(1, 1, 0),
                committer.pendingCounts(),
            )
            // Retry appends new records to the retained batch in enqueue order.
            assertTrue(committer.commitBatch(listOf(record("b.txt"))) { batch ->
                committed += batch.map { it.relativePath }
                true
            })
            assertEquals(listOf(listOf("a.txt", "b.txt")), committed)
            assertEquals(
                "hash queue still pending after records-only commits",
                RuleRecordCommitter.PendingCounts(0, 1, 0),
                committer.pendingCounts(),
            )
            assertTrue(committer.flushHashOnly())
            assertEquals(listOf(listOf("h.txt")), hashBatches)
        }
    }

    @Test
    fun commitBatchCancellationRetainsPendingRecordsUntilNonCancellableFlush() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val committed = mutableListOf<String>()
        var calls = 0
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { throw IllegalStateException("override expected") },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            val job = launch(Dispatchers.Default) {
                try {
                    committer.commitBatch(listOf(record("a.txt"), record("b.txt"))) { batch ->
                        calls++
                        if (calls == 1) {
                            entered.complete(Unit)
                            gate.await()
                        }
                        committed += batch.map { it.relativePath }
                        true
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
            entered.await()
            job.cancel()
            job.join()
            assertEquals(
                RuleRecordCommitter.PendingCounts(2, 0, 0),
                committer.pendingCounts(),
            )
            assertTrue(committer.commitBatch(emptyList()) { batch ->
                committed += batch.map { it.relativePath }
                true
            })
            assertEquals(listOf("a.txt", "b.txt"), committed)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun flushHashOnlyRejectionMarksHashRejectedWithoutTouchingPendingRecords() {
        val recordBatches = mutableListOf<List<String>>()
        var hashCalls = 0
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 0L,
            clockMs = { 0L },
            commitRecords = { batch ->
                recordBatches += batch.map { it.relativePath }
                true
            },
            commitHashCache = { _, _ ->
                hashCalls++
                false
            },
        )
        runBlocking {
            assertTrue(committer.record(record("r.txt")))
            assertTrue(committer.recordHashUpsert(hashEntry("h.txt")))
            assertFalse(committer.flushHashOnly())
            assertTrue(committer.hashCacheRejected)
            assertFalse(committer.recordsRejected)
            assertEquals(
                RuleRecordCommitter.PendingCounts(1, 0, 0),
                committer.pendingCounts(),
            )
            assertFalse(committer.recordHashUpsert(hashEntry("h2.txt")))
            assertEquals(1, hashCalls)
            // Records still commit independently; hash rejection keeps result false.
            assertFalse(committer.flush())
            assertEquals(listOf(listOf("r.txt")), recordBatches)
            assertEquals(
                RuleRecordCommitter.PendingCounts(0, 0, 0),
                committer.pendingCounts(),
            )
        }
    }

    @Test
    fun defaultClockIsMonotonicNanoTimeBased() {
        val before = System.nanoTime() / 1_000_000L
        val value = RuleRecordCommitter.defaultMonotonicClockMs()
        val after = System.nanoTime() / 1_000_000L
        assertTrue("default clock must be near monotonic nanoTime ms", value in before..after)
        // Default-constructed committer with an injected-like long interval can
        // enqueue and flush without sleeping/using wall clock.
        val committer = RuleRecordCommitter(
            ruleId = "r1",
            maxPendingRecords = 10,
            maxPendingHashEntries = 10,
            flushIntervalMs = 60_000L,
            commitRecords = { true },
            commitHashCache = { _, _ -> true },
        )
        runBlocking {
            assertTrue(committer.record(record("clock.txt")))
            assertTrue(committer.flushIfDue())
            assertEquals(1, committer.pendingCounts().records)
            assertTrue(committer.flush())
            assertEquals(0, committer.pendingCounts().records)
        }
    }
}
