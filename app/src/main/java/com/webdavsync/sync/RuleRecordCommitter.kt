package com.webdavsync.sync

import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.SyncedFileRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * ARCH-03 Slice B1 per-rule serialized record/hash-cache committer.
 *
 * Wraps a rule's record merge callback (normally
 * `SyncStore.updateSyncedIfRule` with the existing rule-identity/account
 * predicate and merge transform) and hash-cache callback (normally
 * `SyncStore.updateLocalHashCache`) behind one coroutine [Mutex], coalescing
 * pending hash-cache upserts/removals by path and batching completed records
 * until a count threshold, a time interval, or an explicit flush. This gives
 * B2 (and future parallel workers) a single ordered commit path per rule
 * without multiplying whole-store rewrites.
 *
 * Semantics (chosen to preserve the existing engine's final merge results
 * when wired in B2):
 * - All enqueue/flush operations are serialized by one coroutine [Mutex];
 *   callbacks run under that mutex (so store writes for one rule never
 *   overlap/reorder) but are suspending and never hold any blocking monitor
 *   across IO. The mutex is non-reentrant: callbacks must NOT call back into
 *   this committer (record/flush/pendingCounts/etc.) or they will deadlock;
 *   enqueue the follow-up work after the awaited call returns instead.
 * - Each queue is tracked independently: a successful records callback clears
 *   only pending records, a successful hash callback clears only hash
 *   pending state. An exception/cancellation retains only the failing queue so
 *   a retry never re-commits or duplicates an already-committed queue. If
 *   records fails with a non-cancellation exception the hash queue is still
 *   attempted, matching the existing independent store paths.
 * - Auto-flush return values are per-queue: [record] reports the records
 *   queue outcome and [recordHashUpsert]/[recordHashRemoval] report the hash
 *   queue outcome; a failure in the *other* queue is retained for the next
 *   flush and never causes an already-committed enqueue to look failed (which
 *   would invite duplicate retry). Explicit [flush]/[flushIfDue] throw any
 *   callback exception and return false when either queue was rejected.
 * - Callback `false` (rule deleted/disabled, identity changed or cache
 *   disabled mid-run) clears that pending queue and marks it rejected; later
 *   enqueues are ignored so stale records/cache are never resurrected. A
 *   rejected record commit does not prevent hash rejection/cleanup and vice
 *   versa, matching the existing independent store paths.
 * - Hash upserts/removals coalesce by path (last write wins, removal clears a
 *   pending upsert and upsert clears a pending removal) exactly like
 *   [HashCacheSession] staging. Record batches preserve enqueue order and are
 *   passed verbatim to [commitRecords] so the callback's existing replace-by-
 *   `(ruleId, localUri/relativePath)` and baseline-refresh logic produces the
 *   identical final state.
 * - [flushNonCancellable] wraps [flush] in NonCancellable for rule-end and
 *   cancellation/exception persistence; pending entries remain in memory until
 *   the callback confirms success, so a failed/aborted commit never loses
 *   records.
 * - [commitBatch] is a records-only atomic merge point: it appends [records]
 *   and invokes the records callback (even for an empty batch so rule-level
 *   prune/tombstone/baseline-refresh transforms run) while deliberately
 *   leaving any pending hash-cache queue untouched (no hash flush). Hash work
 *   is committed only by [flush]/[flushIfDue]/[flushHashOnly]/hash enqueue
 *   auto-flush, keeping the two queues independent. Callback `false` rejects
 *   the records queue; exceptions/cancellation retain pending records for
 *   retry.
 *
 * B2 wiring: the sequential engine creates one committer per rule run and
 * routes every rule-record merge through [commitBatch] (including the DAV-02
 * S5 atomic listing+records Store callback) and hash-cache persistence through
 * records-free hash queue enqueues plus [flushHashOnly]. Persistence timing is
 * unchanged from the previous direct sequential Store writes. The class is
 * pure JVM (no Android imports) and fully unit-testable.
 */
class RuleRecordCommitter(
    val ruleId: String,
    private val maxPendingRecords: Int = DEFAULT_MAX_PENDING_RECORDS,
    private val maxPendingHashEntries: Int = LocalHashCache.CHECKPOINT_ENTRY_INTERVAL,
    private val flushIntervalMs: Long = LocalHashCache.CHECKPOINT_TIME_INTERVAL_MS,
    private val clockMs: () -> Long = { defaultMonotonicClockMs() },
    private val commitRecords: suspend (List<SyncedFileRecord>) -> Boolean,
    private val commitHashCache: suspend (
        upserts: List<LocalHashCacheEntry>,
        removals: Set<String>,
    ) -> Boolean,
) {
    data class PendingCounts(
        val records: Int,
        val hashUpserts: Int,
        val hashRemovals: Int,
    ) {
        val isEmpty: Boolean get() = records == 0 && hashUpserts == 0 && hashRemovals == 0
    }

    private class QueueOutcome(
        val ok: Boolean,
        val error: Throwable? = null,
    )

    private data class FlushOutcome(
        val records: QueueOutcome,
        val hashCache: QueueOutcome,
    ) {
        val ok: Boolean get() = records.ok && hashCache.ok

        fun throwIfFailed() {
            val errors = listOfNotNull(records.error, hashCache.error)
            if (errors.isEmpty()) return
            val primary = errors.firstOrNull { it is CancellationException } ?: errors.first()
            for (error in errors) {
                if (error !== primary) primary.addSuppressed(error)
            }
            throw primary
        }
    }

    private val mutex = Mutex()
    private val pendingRecords = ArrayList<SyncedFileRecord>()
    private val pendingHashUpserts = LinkedHashMap<String, LocalHashCacheEntry>()
    private val pendingHashRemovals = LinkedHashSet<String>()
    private var lastFlushMs = clockMs()

    @Volatile
    var recordsRejected: Boolean = false
        private set

    @Volatile
    var hashCacheRejected: Boolean = false
        private set

    val isRejected: Boolean get() = recordsRejected && hashCacheRejected

    /**
     * Queues a completed record and flushes immediately when the record
     * threshold or time interval is reached. Returns false when records are
     * rejected or the triggered records commit was rejected; a records
     * callback exception propagates (retained for retry). A failure in the
     * independent hash queue is retained for the next flush instead of
     * failing this already-committed record enqueue (documented per-queue
     * auto-flush semantics).
     */
    suspend fun record(record: SyncedFileRecord): Boolean = mutex.withLock {
        if (recordsRejected) return false
        pendingRecords.add(record)
        if (dueByThresholdOrTimeLocked()) {
            val outcome = flushLocked()
            outcome.records.error?.let { throw it }
            outcome.records.ok
        } else {
            true
        }
    }

    /**
     * Queues/coalesces a hash cache upsert and flushes when due. Returns false
     * when hash writes are rejected or the triggered hash commit was rejected;
     * a hash callback exception propagates and is retained for retry. A
     * failure in the independent records queue is retained for the next
     * flush instead of failing this already-committed hash enqueue.
     */
    suspend fun recordHashUpsert(entry: LocalHashCacheEntry): Boolean = mutex.withLock {
        if (hashCacheRejected) return false
        pendingHashUpserts[entry.relativePath] = entry
        pendingHashRemovals.remove(entry.relativePath)
        if (dueByThresholdOrTimeLocked()) {
            val outcome = flushLocked()
            outcome.hashCache.error?.let { throw it }
            outcome.hashCache.ok
        } else {
            true
        }
    }

    /** Queues/coalesces a hash cache removal and flushes when due. */
    suspend fun recordHashRemoval(path: String): Boolean = mutex.withLock {
        if (hashCacheRejected) return false
        pendingHashUpserts.remove(path)
        pendingHashRemovals.add(path)
        if (dueByThresholdOrTimeLocked()) {
            val outcome = flushLocked()
            outcome.hashCache.error?.let { throw it }
            outcome.hashCache.ok
        } else {
            true
        }
    }

    /**
     * Flushes all pending records/hash updates now (force). Callbacks run in
     * order records -> hash cache under the committer mutex; each queue is
     * cleared independently on success so a later callback failure/cancel
     * retains only the failing queue for retry. Returns true only when both
     * queues are accepted (neither rejected) and this flush succeeded; false
     * when either queue rejected (including both rejected). Throws callback
     * exceptions after processing/retaining the failing queue.
     */
    suspend fun flush(): Boolean = mutex.withLock {
        val outcome = flushLocked()
        outcome.throwIfFailed()
        outcome.ok && !recordsRejected && !hashCacheRejected
    }

    /**
     * Flushes only when pending and either count threshold or time interval is
     * due; intended for B2 stage boundaries/periodic checks (no background
     * timer). Returns true when nothing needed flushing or both queues are
     * accepted and succeeded; false when either queue is rejected. Throws
     * callback exceptions after retaining the failing queue.
     */
    suspend fun flushIfDue(): Boolean = mutex.withLock {
        if (!dueByThresholdOrTimeLocked()) {
            return@withLock !recordsRejected && !hashCacheRejected
        }
        val outcome = flushLocked()
        outcome.throwIfFailed()
        outcome.ok && !recordsRejected && !hashCacheRejected
    }

    /** Flushes inside NonCancellable for rule end/cancellation/error persistence. */
    suspend fun flushNonCancellable(): Boolean = withContext(NonCancellable) {
        flush()
    }

    /**
     * ARCH-03 B2 rule-level records-only batch commit: atomically appends
     * [records] (in order) and runs one records commit even when [records] is
     * empty, so a caller can merge rule-level prune/tombstone/baseline-refresh
     * transforms with the same single serialized Store transaction. [commit]
     * is used as the records callback for this flush only, allowing the engine
     * to bind the current rule-run merge context while keeping one committer
     * instance per rule run.
     *
     * Records-only: pending hash upserts/removals are NOT flushed or modified
     * by this call (unlike [flush], which drains both queues); use
     * [flushHashOnly] for the hash queue. Returns false when record commits are
     * already rejected (in which case [records] are not enqueued and no
     * callback runs) or when the commit callback returns false (clears pending
     * records and marks the records queue rejected). Throws callback
     * exceptions/cancellation while retaining pending records for retry.
     */
    suspend fun commitBatch(
        records: List<SyncedFileRecord>,
        commit: suspend (List<SyncedFileRecord>) -> Boolean,
    ): Boolean = mutex.withLock {
        if (recordsRejected) return false
        pendingRecords.addAll(records)
        val outcome = flushLocked(
            forceRecords = true,
            commitRecordsOverride = commit,
            recordsOnly = true,
        )
        outcome.throwIfFailed()
        outcome.ok && !recordsRejected
    }

    /**
     * Flushes only pending hash upserts/removals (leaving any pending record
     * batch untouched for the record commit path). Used by the engine's
     * hash-cache session so a failed record commit is never retried by a
     * later hash checkpoint/flush. Returns false when hash writes are rejected;
     * throws hash callback exceptions while retaining the failing queue.
     */
    suspend fun flushHashOnly(): Boolean = mutex.withLock {
        val outcome = flushLocked(hashOnly = true)
        outcome.hashCache.error?.let { throw it }
        outcome.hashCache.ok && !hashCacheRejected
    }

    suspend fun pendingCounts(): PendingCounts = mutex.withLock {
        PendingCounts(
            records = pendingRecords.size,
            hashUpserts = pendingHashUpserts.size,
            hashRemovals = pendingHashRemovals.size,
        )
    }

    private fun dueByThresholdOrTimeLocked(): Boolean {
        val counts = PendingCounts(
            pendingRecords.size,
            pendingHashUpserts.size,
            pendingHashRemovals.size,
        )
        if (counts.isEmpty) return false
        if (pendingRecords.size >= maxPendingRecords.coerceAtLeast(1)) return true
        if (pendingHashUpserts.size + pendingHashRemovals.size >=
            maxPendingHashEntries.coerceAtLeast(1)
        ) {
            return true
        }
        if (flushIntervalMs <= 0L) return false
        return LocalHashCache.shouldCheckpoint(
            pendingCount = counts.records + counts.hashUpserts + counts.hashRemovals,
            lastCheckpointMs = lastFlushMs,
            nowMs = clockMs(),
            entryInterval = 0,
            timeIntervalMs = flushIntervalMs,
        )
    }

    /**
     * Called with [mutex] held. Processes each queue independently so a
     * success clears only that queue and a throw/cancellation retains only the
     * failing queue. Callback exceptions are returned in the outcome (the
     * public/auto callers decide whether to rethrow) so both queues can be
     * attempted when the failure is non-cancellation; cancellation skips the
     * hash queue and is propagated to the caller.
     */
    private suspend fun flushLocked(
        forceRecords: Boolean = false,
        commitRecordsOverride: (suspend (List<SyncedFileRecord>) -> Boolean)? = null,
        hashOnly: Boolean = false,
        recordsOnly: Boolean = false,
    ): FlushOutcome {
        val recordsCommit = commitRecordsOverride ?: commitRecords
        var recordsOutcome = QueueOutcome(ok = true)
        var hashOutcome = QueueOutcome(ok = true)
        var cancellation: Throwable? = null
        if (!hashOnly && (pendingRecords.isNotEmpty() || forceRecords) && !recordsRejected) {
            val batch = pendingRecords.toList()
            try {
                if (recordsCommit(batch)) {
                    pendingRecords.clear()
                } else {
                    pendingRecords.clear()
                    recordsRejected = true
                    recordsOutcome = QueueOutcome(ok = false)
                }
            } catch (e: CancellationException) {
                recordsOutcome = QueueOutcome(ok = false, error = e)
                cancellation = e
            } catch (e: Exception) {
                recordsOutcome = QueueOutcome(ok = false, error = e)
            }
        }
        val upserts = pendingHashUpserts.values.toList()
        val removals = pendingHashRemovals.toSet()
        if (cancellation != null) {
            hashOutcome = QueueOutcome(ok = false, error = cancellation)
        } else if (!recordsOnly &&
            (upserts.isNotEmpty() || removals.isNotEmpty()) &&
            !hashCacheRejected
        ) {
            try {
                if (commitHashCache(upserts, removals)) {
                    pendingHashUpserts.clear()
                    pendingHashRemovals.clear()
                } else {
                    pendingHashUpserts.clear()
                    pendingHashRemovals.clear()
                    hashCacheRejected = true
                    hashOutcome = QueueOutcome(ok = false)
                }
            } catch (e: CancellationException) {
                hashOutcome = QueueOutcome(ok = false, error = e)
            } catch (e: Exception) {
                hashOutcome = QueueOutcome(ok = false, error = e)
            }
        }
        lastFlushMs = clockMs()
        return FlushOutcome(recordsOutcome, hashOutcome)
    }

    companion object {
        const val DEFAULT_MAX_PENDING_RECORDS: Int = 64

        /** Default clock is monotonic (immune to wall-clock changes). */
        internal fun defaultMonotonicClockMs(): Long = System.nanoTime() / 1_000_000L
    }
}
