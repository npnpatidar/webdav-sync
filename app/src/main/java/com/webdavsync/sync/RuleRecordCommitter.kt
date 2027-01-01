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
 * future B2 parallel workers a single ordered commit path per rule without
 * multiplying whole-store rewrites.
 *
 * Semantics (chosen to preserve the existing engine's final merge results
 * when wired in B2):
 * - All enqueue/flush operations are serialized by one mutex; callbacks run
 *   under that mutex (so store writes for one rule never overlap/reorder) but
 *   are suspending and never hold any blocking monitor across IO.
 * - A batch is removed from pending only after its callback returns `true`
 *   (records first, then hash cache); an exception or cancellation retains the
 *   uncommitted pending batch and propagates so the caller can retry or call
 *   [flushNonCancellable] in a cancellation/error `finally`.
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
 *
 * B1 wiring note: the sequential engine still calls its existing single
 * end-of-rule/cancellation merge points in [SyncEngine] (identical behavior,
 * zero persistence-timing change). B2 stage extraction should create one
 * committer per rule run, enqueue each completed job's record/hash update,
 * call [flushIfDue] at stage boundaries, and flush via [flushNonCancellable]
 * before expiry/sweep and in the rule-run `finally` while passing the existing
 * `updateSyncedIfRule`/`updateLocalHashCache` semantics as callbacks. The
 * class is pure JVM (no Android imports) and fully unit-testable.
 */
class RuleRecordCommitter(
    val ruleId: String,
    private val maxPendingRecords: Int = DEFAULT_MAX_PENDING_RECORDS,
    private val maxPendingHashEntries: Int = LocalHashCache.CHECKPOINT_ENTRY_INTERVAL,
    private val flushIntervalMs: Long = LocalHashCache.CHECKPOINT_TIME_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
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
     * threshold or time interval is reached. Returns false only when the queue
     * is rejected or an automatically triggered flush was rejected.
     */
    suspend fun record(record: SyncedFileRecord): Boolean = mutex.withLock {
        if (recordsRejected) return false
        pendingRecords.add(record)
        if (dueByThresholdOrTimeLocked()) flushLocked() else true
    }

    /**
     * Queues/coalesces a hash cache upsert and flushes when due. Returns false
     * when hash cache writes are rejected or an auto flush was rejected.
     */
    suspend fun recordHashUpsert(entry: LocalHashCacheEntry): Boolean = mutex.withLock {
        if (hashCacheRejected) return false
        pendingHashUpserts[entry.relativePath] = entry
        pendingHashRemovals.remove(entry.relativePath)
        if (dueByThresholdOrTimeLocked()) flushLocked() else true
    }

    /** Queues/coalesces a hash cache removal and flushes when due. */
    suspend fun recordHashRemoval(path: String): Boolean = mutex.withLock {
        if (hashCacheRejected) return false
        pendingHashUpserts.remove(path)
        pendingHashRemovals.add(path)
        if (dueByThresholdOrTimeLocked()) flushLocked() else true
    }

    /**
     * Flushes all pending records/hash updates now (force). Callbacks run in
     * order records -> hash cache under the committer mutex.
     */
    suspend fun flush(): Boolean = mutex.withLock { flushLocked() }

    /**
     * Flushes only when pending and either count threshold or time interval is
     * due; intended for B2 stage boundaries/periodic checks (no background
     * timer). Returns true when nothing needed flushing or flush succeeded.
     */
    suspend fun flushIfDue(): Boolean = mutex.withLock {
        if (dueByThresholdOrTimeLocked()) flushLocked() else true
    }

    /** Flushes inside NonCancellable for rule end/cancellation/error persistence. */
    suspend fun flushNonCancellable(): Boolean = withContext(NonCancellable) {
        flush()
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

    /** Called with [mutex] held. Retains uncommitted snapshots on throw/retry. */
    private suspend fun flushLocked(): Boolean {
        var ok = true
        if (pendingRecords.isNotEmpty() && !recordsRejected) {
            val batch = pendingRecords.toList()
            val applied = try {
                commitRecords(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFlushMs = clockMs()
                throw e
            }
            if (applied) {
                pendingRecords.clear()
            } else {
                pendingRecords.clear()
                recordsRejected = true
                ok = false
            }
        }
        val upserts = pendingHashUpserts.values.toList()
        val removals = pendingHashRemovals.toSet()
        if ((upserts.isNotEmpty() || removals.isNotEmpty()) && !hashCacheRejected) {
            val applied = try {
                commitHashCache(upserts, removals)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFlushMs = clockMs()
                throw e
            }
            if (applied) {
                pendingHashUpserts.clear()
                pendingHashRemovals.clear()
            } else {
                pendingHashUpserts.clear()
                pendingHashRemovals.clear()
                hashCacheRejected = true
                ok = false
            }
        }
        lastFlushMs = clockMs()
        return ok
    }

    companion object {
        const val DEFAULT_MAX_PENDING_RECORDS: Int = 64
    }
}
