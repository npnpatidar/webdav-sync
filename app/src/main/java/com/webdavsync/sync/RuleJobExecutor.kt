package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import java.util.AbstractMap
import java.util.Locale

/**
 * ARCH-03 Slice B2 thread-safe mutable collections used for per-rule-run
 * engine state. Sequential execution preserves exact insertion order while
 * every individual operation and snapshot iterator is guarded by one
 * short-lived monitor, so future B3 parallel workers cannot corrupt the
 * collections or throw concurrent-modification errors.
 *
 * API/mutation semantics: individual list mutations (including index addAll,
 * remove(element), removeAll and retainAll) are atomic under the monitor;
 * iterators and subList/listIterator views are not live. [iterator] walks an
 * immutable snapshot and rejects `remove()` (fail closed rather than silently
 * mutating a detached copy). Callers must not rely on iterator removal,
 * `removeIf` predicates or compound check-then-act operations (for example
 * `get` + `add` or read-index + set) being atomic across separate calls;
 * future parallel workers (Slice C/D) that need compound atomicity must use
 * an external lock or explicit atomic helper methods.
 */
internal class RuleRunList<T> : AbstractMutableList<T>() {
    private val lock = Any()
    private val items = ArrayList<T>()

    override val size: Int get() = synchronized(lock) { items.size }
    override fun get(index: Int): T = synchronized(lock) { items[index] }
    override fun add(index: Int, element: T) {
        synchronized(lock) { items.add(index, element) }
    }

    override fun add(element: T): Boolean = synchronized(lock) {
        items.add(element)
        true
    }

    override fun addAll(elements: Collection<T>): Boolean = synchronized(lock) {
        if (elements.isEmpty()) false else items.addAll(elements)
    }

    override fun addAll(index: Int, elements: Collection<T>): Boolean = synchronized(lock) {
        // Validate index even for an empty range, matching ArrayList.
        if (index < 0 || index > items.size) {
            throw IndexOutOfBoundsException("Index: $index, Size: ${items.size}")
        }
        if (elements.isEmpty()) false else {
            items.addAll(index, elements)
            true
        }
    }

    override fun removeAt(index: Int): T = synchronized(lock) { items.removeAt(index) }
    override fun set(index: Int, element: T): T = synchronized(lock) { items.set(index, element) }

    override fun remove(element: T): Boolean = synchronized(lock) { items.remove(element) }

    override fun removeAll(elements: Collection<T>): Boolean = synchronized(lock) {
        if (elements.isEmpty()) false else items.removeAll(elements.toSet())
    }

    override fun retainAll(elements: Collection<T>): Boolean = synchronized(lock) {
        items.retainAll(elements.toSet())
    }

    override fun clear() = synchronized(lock) { items.clear() }
    override fun contains(element: T): Boolean = synchronized(lock) { items.contains(element) }
    override fun containsAll(elements: Collection<T>): Boolean =
        synchronized(lock) { items.containsAll(elements) }

    override fun iterator(): MutableIterator<T> {
        val snapshot = synchronized(lock) { items.toList() }
        val iterator = snapshot.iterator()
        return object : MutableIterator<T> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): T = iterator.next()
            override fun remove(): Unit = throw UnsupportedOperationException("snapshot iterator")
        }
    }

    fun snapshot(): List<T> = synchronized(lock) { items.toList() }
    override fun toString(): String = synchronized(lock) { items.toString() }
    override fun hashCode(): Int = synchronized(lock) { items.hashCode() }
    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is RuleRunList<*> -> snapshot() == other.snapshot()
        other is List<*> -> snapshot() == other
        else -> false
    }
}

/**
 * Guarded insertion-ordered set for per-rule state. Individual set operations
 * are synchronized and atomic; [iterator] walks an immutable snapshot whose
 * `remove()` throws [UnsupportedOperationException] (fail closed). Bulk
 * `removeAll`/`retainAll`/`addAll` are overridden to operate atomically under
 * the monitor rather than through the read-only snapshot iterator. As with
 * [RuleRunList], compound check-then-act sequences across separate calls are
 * the caller's responsibility (B2 is sequential; Slice C/D needs external
 * locking or atomic helpers for parallel jobs).
 */
internal class RuleRunSet<T> : AbstractMutableSet<T>() {
    private val lock = Any()
    private val items = LinkedHashSet<T>()

    override val size: Int get() = synchronized(lock) { items.size }
    override fun add(element: T): Boolean = synchronized(lock) { items.add(element) }
    override fun addAll(elements: Collection<T>): Boolean = synchronized(lock) {
        var changed = false
        for (element in elements) changed = items.add(element) || changed
        changed
    }

    override fun remove(element: T): Boolean = synchronized(lock) { items.remove(element) }
    override fun removeAll(elements: Collection<T>): Boolean = synchronized(lock) {
        if (elements.isEmpty()) false else items.removeAll(elements.toSet())
    }

    override fun retainAll(elements: Collection<T>): Boolean = synchronized(lock) {
        items.retainAll(elements.toSet())
    }

    override fun clear() = synchronized(lock) { items.clear() }
    override fun contains(element: T): Boolean = synchronized(lock) { items.contains(element) }
    override fun containsAll(elements: Collection<T>): Boolean =
        synchronized(lock) { items.containsAll(elements) }

    override fun iterator(): MutableIterator<T> {
        val snapshot = synchronized(lock) { items.toList() }
        val iterator = snapshot.iterator()
        return object : MutableIterator<T> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): T = iterator.next()
            override fun remove(): Unit = throw UnsupportedOperationException("snapshot iterator")
        }
    }

    fun snapshot(): Set<T> = synchronized(lock) { LinkedHashSet(items) }
    override fun toString(): String = synchronized(lock) { items.toString() }
    override fun hashCode(): Int = synchronized(lock) { items.hashCode() }
    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is RuleRunSet<*> -> snapshot() == other.snapshot()
        other is Set<*> -> snapshot() == other
        else -> false
    }
}

/** Fail-closed read-only set snapshot used for guarded map views. */
private class ReadOnlyRuleRunSet<E>(snapshot: Collection<E>) : AbstractMutableSet<E>() {
    private val items: Set<E> = LinkedHashSet(snapshot)
    override val size: Int get() = items.size
    override fun contains(element: E): Boolean = items.contains(element)
    override fun containsAll(elements: Collection<E>): Boolean = items.containsAll(elements)
    override fun iterator(): MutableIterator<E> {
        val iterator = items.iterator()
        return object : MutableIterator<E> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): E = iterator.next()
            override fun remove(): Unit = throw UnsupportedOperationException("read-only map view")
        }
    }
    override fun add(element: E): Boolean = throw UnsupportedOperationException("read-only map view")
    override fun addAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun remove(element: E): Boolean = throw UnsupportedOperationException("read-only map view")
    override fun removeAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun retainAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun clear(): Unit = throw UnsupportedOperationException("read-only map view")
    override fun toString(): String = items.toString()
}

/** Fail-closed read-only collection snapshot used for guarded map views. */
private class ReadOnlyRuleRunCollection<E>(snapshot: Collection<E>) : AbstractMutableCollection<E>() {
    private val items: List<E> = snapshot.toList()
    override val size: Int get() = items.size
    override fun contains(element: E): Boolean = items.contains(element)
    override fun containsAll(elements: Collection<E>): Boolean = items.containsAll(elements)
    override fun iterator(): MutableIterator<E> {
        val iterator = items.iterator()
        return object : MutableIterator<E> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): E = iterator.next()
            override fun remove(): Unit = throw UnsupportedOperationException("read-only map view")
        }
    }
    override fun add(element: E): Boolean = throw UnsupportedOperationException("read-only map view")
    override fun addAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun remove(element: E): Boolean = throw UnsupportedOperationException("read-only map view")
    override fun removeAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun retainAll(elements: Collection<E>): Boolean =
        throw UnsupportedOperationException("read-only map view")
    override fun clear(): Unit = throw UnsupportedOperationException("read-only map view")
    override fun toString(): String = items.toString()
}

/**
 * Guarded insertion-ordered map for per-rule caches/state. Every single-key
 * operation (`get`, `put`, `remove`, `putAll`, `clear`, contains, size,
 * `snapshot`) is synchronized on one monitor. [keys], [values] and [entries]
 * return detached, fail-closed read-only snapshots: any mutation or iterator
 * `remove`/entry `setValue` throws [UnsupportedOperationException] instead of
 * silently mutating a copy. This intentionally does NOT provide live Java
 * MutableMap view semantics.
 *
 * Check-then-act sequences such as Kotlin's `getOrPut`, `putIfAbsent`,
 * `computeIfAbsent`, engine `cache.get` then `cache.put`, or `ensureLocalDir`/
 * `ensureRemoteDir` multi-step cache lookups are NOT atomic across calls.
 * B2 executes sequential/serial groups and those helpers are intentionally
 * unguarded across calls; parallel workers in Slice C/D must add atomic
 * helpers or external locking (documented limitation).
 */
internal class RuleRunMap<K, V> : MutableMap<K, V> {
    private val lock = Any()
    private val items = LinkedHashMap<K, V>()

    override val size: Int get() = synchronized(lock) { items.size }
    override fun isEmpty(): Boolean = synchronized(lock) { items.isEmpty() }
    override fun containsKey(key: K): Boolean = synchronized(lock) { items.containsKey(key) }
    override fun containsValue(value: V): Boolean = synchronized(lock) { items.containsValue(value) }
    override fun get(key: K): V? = synchronized(lock) { items[key] }
    override fun put(key: K, value: V): V? = synchronized(lock) { items.put(key, value) }
    override fun remove(key: K): V? = synchronized(lock) { items.remove(key) }
    override fun putAll(from: Map<out K, V>) {
        synchronized(lock) { items.putAll(from) }
    }

    override fun clear() = synchronized(lock) { items.clear() }
    override val keys: MutableSet<K>
        get() = synchronized(lock) { ReadOnlyRuleRunSet(items.keys) }
    override val values: MutableCollection<V>
        get() = synchronized(lock) { ReadOnlyRuleRunCollection(items.values) }
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = synchronized(lock) {
            // SimpleImmutableEntry rejects setValue instead of mutating a copy.
            items.entries.mapTo(LinkedHashSet()) {
                AbstractMap.SimpleImmutableEntry(it.key, it.value)
            }.let { ReadOnlyRuleRunSet(it) }
        }

    fun snapshot(): Map<K, V> = synchronized(lock) { LinkedHashMap(items) }
    override fun toString(): String = synchronized(lock) { items.toString() }
    override fun hashCode(): Int = synchronized(lock) { items.hashCode() }
    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is RuleRunMap<*, *> -> snapshot() == other.snapshot()
        other is Map<*, *> -> snapshot() == other
        else -> false
    }
}

/**
 * Shared mutable per-rule-run collections guarded for stage execution.
 * Sequential phases observe identical ordering/mutation behavior as the
 * previous local collections. B2 executes all phases with one worker per
 * lane (sequential), so compound read-modify-write sequences in the engine
 * remain safe; individual guarded operations are ready for future B3 workers.
 */
internal class RuleRunState {
    val messages = RuleRunList<String>()
    val newRecords = RuleRunList<SyncedFileRecord>()
    val protectedPaths = RuleRunSet<String>()
    val removedRelativePaths = RuleRunSet<String>()
    val lateConflicts = RuleRunList<String>()
    val handledConflictPaths = RuleRunSet<String>()
    val quotaBlockedConflictPaths = RuleRunSet<String>()
    val dirCache = RuleRunMap<String, FsNode>()
    val remoteDirCache = RuleRunMap<String, String>()
    val ensuredDirs = RuleRunSet<String>()
}

/**
 * ARCH-03 Slice B2 sequential job-stage executor adapter.
 *
 * Wraps the existing pure-JVM [JobScheduler] with hardcoded sequential
 * concurrency (1 upload / 1 download) and adapts each engine action phase into
 * canonical [AtomicJobGroup]s (one group per planned path,
 * [JobStages.forKind] stage list). The engine passes a stage callback keyed by
 * [StageContext.stage] to execute its existing per-action logic at the
 * canonical safe/atomic boundaries. The richer dynamic engine data (remote/
 * local listing snapshots, conflict-copy names generated during execution,
 * per-action failure bookkeeping, encrypted folder caches) stays in the
 * engine callback rather than forcing it into [JobPlanInput].
 *
 * Failure policy is deliberately [FailurePolicy.FAIL_FAST] inside the
 * scheduler, while per-action failures are caught and recorded by the engine
 * stage handlers (so sequential CONTINUE semantics across actions are
 * preserved). A failure escaping a stage/hook or a manually thrown
 * cancellation stops scheduling and is rethrown to the engine; scheduler
 * validation errors (including invalid/out-of-scope paths or groups) fail
 * closed by throwing [JobValidationException] rather than returning a clean
 * result.
 *
 * Path keys bind the exact scope identity (profile account, normalized remote
 * root and optional local identity) through [PathKey.create]. There are NO
 * lossy fallbacks: invalid relative paths, invalid remote roots or invalid
 * local identities fail closed with [JobValidationException] instead of
 * hashing/collapsing identity and risking cross-account/root/local lock
 * collisions. Extra per-path keys ([extraPathsByIndex]) are built with the
 * same scope identity; conflict-copy extra keys are not known upfront in B2
 * (copy names are generated during PREFLIGHT) and are not passed by the
 * engine — the serial CONFLICT_COPY lane makes that safe only while workers
 * stay sequential, and Slice C/D parallel execution must bind the generated
 * copy path key or otherwise lock it.
 *
 * Pause/cancel boundaries are aligned with the engine's original sequential
 * action loops: a stop is observed only before a new action starts and at the
 * conflict-copy post-copy commit safe boundary (plus expiry's pre-delete safe
 * boundary); once an action has started its mutation/commit stages run to
 * completion without an extra post-PREFLIGHT stop boundary. The scheduler's
 * internal `observeControl` calls before non-stoppable stages therefore see
 * RUNNING while an action is in flight, avoiding premature progress
 * pause/cancel snapshots. Canonical stage boundaries that are no-ops for a
 * given engine action are documented in [SyncEngine]'s phase KDocs.
 *
 * Concurrency is intentionally fixed at 1/1 (no settings/UI/parallel enablement
 * in B2). Parallel worker pools, fail-fast policy and richer graph fields are
 * deferred to Slice C/D.
 */
internal class RuleJobExecutor(
    private val scope: JobScope,
    val uploadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val downloadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
) {
    init {
        require(uploadWorkers == TransferConcurrency.DEFAULT_WORKERS) {
            "ARCH-03 B2 job executor is sequential only (uploadWorkers=1)"
        }
        require(downloadWorkers == TransferConcurrency.DEFAULT_WORKERS) {
            "ARCH-03 B2 job executor is sequential only (downloadWorkers=1)"
        }
    }

    /**
     * Internal test seam: optional group builder override used only by unit
     * tests to exercise scheduler validation-error fail-closed handling; never
     * set in production.
     */
    internal var testGroupBuilder: ((JobKind, String, Int, List<String>) -> AtomicJobGroup)? = null

    private val scheduler = JobScheduler(
        options = SchedulerOptions(
            uploadWorkers = uploadWorkers,
            downloadWorkers = downloadWorkers,
            // Per-action failures are caught and recorded inside engine stage
            // handlers (continue semantics identical to the old loops); a
            // failure escaping a stage/hook or a manually thrown
            // CancellationException must stop scheduling immediately and be
            // rethrown to the engine (FAIL_FAST + rethrow below).
            failurePolicy = FailurePolicy.FAIL_FAST,
        ),
    )

    /**
     * Runs one engine action phase in planner order through [JobScheduler].
     * [stage] runs for each canonical stage; [extraPathsByIndex] supplies
     * additional per-path lock keys (validated with the same account/root/
     * local scope binding) when known upfront.
     *
     * Throws [JobValidationException] when group construction fails or when
     * the scheduler reports validation errors, and rethrows any escaping
     * stage/hook failure (FAIL_FAST). Duplicate plan paths remain supported
     * because group/job ids are indexed and planner order is preserved.
     */
    suspend fun runPhase(
        kind: JobKind,
        paths: List<String>,
        control: SchedulerControl,
        hooks: SchedulerHooks? = null,
        extraPathsByIndex: Map<Int, List<String>> = emptyMap(),
        stage: suspend (StageContext, String) -> Unit,
    ): ScheduleResult {
        val groups = paths.mapIndexed { index, path ->
            val extras = extraPathsByIndex[index].orEmpty()
            testGroupBuilder?.invoke(kind, path, index, extras)
                ?: buildGroup(kind, path, index, extras)
        }
        if (groups.isEmpty()) {
            return ScheduleResult(
                results = emptyList(),
                stopReason = ScheduleStopReason.NONE,
                firstFailure = null,
                validationErrors = emptyList(),
                peakQueuedGroups = 0,
                hookFailures = emptyList(),
            )
        }
        // Validate before entering the scheduler: invalid group input must fail
        // closed with no stage callbacks, afterGroup hooks or side effects.
        val validationErrors = scheduler.validateInput(groups)
        if (validationErrors.isNotEmpty()) {
            throw JobValidationException(validationErrors)
        }
        val alignedControl = AlignedActionControl(control, kind)
        val executor = StageExecutor { context ->
            try {
                stage(context, paths[context.groupIndex])
            } finally {
                alignedControl.afterStage(context)
            }
        }
        val result = scheduler.run(
            groups = groups,
            executor = executor,
            control = alignedControl,
            hooks = hooks ?: SchedulerHooks(),
        )
        if (result.validationErrors.isNotEmpty()) {
            // Fail closed: a scheduler-invalid input batch must never look like
            // a clean/skipped phase that lets the engine advance S5 tokens.
            throw JobValidationException(result.validationErrors)
        }
        val failure = result.firstFailure?.error
            ?: result.results.firstNotNullOfOrNull { it.failure?.error }
        if (failure != null) throw failure
        return result
    }

    /**
     * Maps scheduler control observations to the base engine loop boundaries:
     * - All action kinds: stop may be observed before PREFLIGHT (top of loop);
     *   once PREFLIGHT starts the action runs through COMMIT without a stop.
     * - CONFLICT_COPY: the post-copy safe boundary is the COMMIT_COPY commit;
     *   stop may be observed before the restore PROMOTE_LOCAL starts (the
     *   intervening canonical DOWNLOAD/VERIFY_DOWNLOAD/BACKUP_LOCAL stages are
     *   no-op stubs in the engine, so stopping at their boundary still happens
     *   before any restore mutation). Once restore starts it runs through
     *   COMMIT.
     * - EXPIRE_LOCAL: PREFLIGHT + VERIFY_BASELINE run as one action and stop
     *   may be observed before stage index 2 DELETE_LOCAL (the original loop's
     *   pre-delete safe boundary); boundary 3 COMMIT is not a stop point (the
     *   mutation already happened in DELETE_LOCAL).
     *
     * While the next canonical stage boundary is not aligned (`state()` returns
     * RUNNING without invoking the delegate), the scheduler's internal
     * observeControl before non-stoppable stages cannot mark progress
     * paused/cancelled prematurely or trigger extra post-PREFLIGHT stop
     * boundaries that skip mutations the old loop would have completed.
     */
    private class AlignedActionControl(
        private val delegate: SchedulerControl,
        kind: JobKind,
    ) : SchedulerControl {
        private val terminalIndex = JobStages.forKind(kind).size
        // Only these canonical stage boundaries align with the base loop:
        // before PREFLIGHT (top of each action loop), the conflict-copy
        // post-copy safe boundary (before restore PROMOTE_LOCAL; DOWNLOAD and
        // BACKUP_LOCAL are the stoppable no-op boundaries preceding restore in
        // the canonical plan), and expiry's pre-delete boundary.
        private val allowedBoundaries: Set<Int> = when (kind) {
            JobKind.CONFLICT_COPY -> setOf(0, 5, 7)
            JobKind.EXPIRE_LOCAL -> setOf(0, 2)
            else -> setOf(0)
        }
        @Volatile
        private var currentGroupIndex = -1
        @Volatile
        private var nextStageIndex = 0

        override fun state(): SchedulerControlState {
            val allowed = nextStageIndex == terminalIndex ||
                nextStageIndex in allowedBoundaries
            return if (allowed) delegate.state() else SchedulerControlState.RUNNING
        }

        fun afterStage(context: StageContext) {
            if (context.groupIndex != currentGroupIndex) {
                currentGroupIndex = context.groupIndex
            }
            nextStageIndex = context.stageIndex + 1
        }
    }

    private fun buildGroup(
        kind: JobKind,
        path: String,
        index: Int,
        extraPaths: List<String>,
    ): AtomicJobGroup {
        val pathKey = pathKeyFor(path)
        val extraKeys = extraPaths
            .map { pathKeyFor(it) }
            .filter { it != pathKey }
            .distinct()
        if (extraKeys.size > TransferJobLimits.MAX_PATHS_PER_GROUP - 1) {
            throw JobValidationException(
                listOf(
                    JobValidationError(
                        JobValidationCode.INVALID_PATH_GROUP,
                        "extraPathKeys must be distinct and bounded by " +
                            "${TransferJobLimits.MAX_PATHS_PER_GROUP - 1} extra paths " +
                            "(group paths are capped at ${TransferJobLimits.MAX_PATHS_PER_GROUP})",
                    ),
                ),
            )
        }
        val kindTag = kind.name.lowercase(Locale.ROOT)
        val job = TransferJob(
            id = "job-$kindTag-$index",
            kind = kind,
            pathKey = pathKey,
            dependencies = emptyList(),
        )
        return AtomicJobGroup(
            id = "grp-$kindTag-$index",
            kind = kind,
            jobs = listOf(job),
            stages = JobStages.forKind(kind),
            extraPathKeys = extraKeys,
            dependencies = emptyList(),
        )
    }

    /**
     * Builds the exact path identity for [path] from the bound [scope]. Fails
     * closed on invalid account/root/path/local identity; never hashes or
     * drops identity components into lossy fallback keys.
     */
    private fun pathKeyFor(path: String): PathKey =
        PathKey.create(
            profileAccount = scope.profileAccount,
            remoteRoot = scope.remoteRoot,
            relativePath = path,
            localIdentity = scope.localIdentity,
        ).getOrThrow()

    companion object {
        /**
         * Binds a rule to an opaque account/root/local scope. Invalid rule
         * remote paths and invalid/blank local identities fail closed with
         * [JobValidationException] instead of being normalized to account root
         * or dropped (which would collapse distinct rule scopes).
         */
        fun scopeFor(profile: ServerProfile, rule: FolderRule): JobScope {
            val account = JobKeys.accountBinding(profile.baseUrl, profile.username)
            val root = JobPaths.normalizeRemoteRoot(rule.remotePath).getOrThrow()
            val localIdentity = rule.localTreeUri
            JobPaths.validateLocalIdentity(localIdentity)?.let { error ->
                throw JobValidationException(listOf(error))
            }
            return JobScope(
                profileAccount = account,
                remoteRoot = root,
                localIdentity = localIdentity,
            )
        }
    }
}
