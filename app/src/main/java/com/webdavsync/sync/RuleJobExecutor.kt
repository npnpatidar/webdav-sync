package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import java.util.AbstractMap
import java.util.Locale

/**
 * ARCH-03 Slice B2 thread-safe mutable collections used for per-rule-run
 * engine state. Sequential execution preserves exact insertion order while
 * every operation and snapshot iterator is guarded by one short-lived monitor,
 * so future B3 parallel workers cannot corrupt the collections or throw
 * concurrent-modification errors (iterators always walk an immutable
 * snapshot; mutation through a snapshot iterator is rejected).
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

    override fun removeAt(index: Int): T = synchronized(lock) { items.removeAt(index) }
    override fun set(index: Int, element: T): T = synchronized(lock) { items.set(index, element) }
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
        val snapshot = elements.toList()
        items.removeAll(snapshot.toSet())
    }

    override fun retainAll(elements: Collection<T>): Boolean = synchronized(lock) {
        val snapshot = elements.toList()
        items.retainAll(snapshot.toSet())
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
        get() = synchronized(lock) { LinkedHashSet(items.keys) }
    override val values: MutableCollection<V>
        get() = synchronized(lock) { ArrayList(items.values) }
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = synchronized(lock) {
            items.entries.mapTo(LinkedHashSet()) { AbstractMap.SimpleEntry(it.key, it.value) }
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
 * previous local collections.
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
 * concurrency (1 upload / 1 download / [FailurePolicy.CONTINUE]) and adapts
 * each engine action phase into canonical [AtomicJobGroup]s (one group per
 * planned path, [JobStages.forKind] stage list). The engine passes a stage
 * callback keyed by [StageContext.stage] to execute its existing per-action
 * logic at the canonical safe/atomic boundaries. The richer dynamic engine
 * data (remote/local listing snapshots, conflict-copy names generated during
 * execution, per-action failure bookkeeping, encrypted folder caches) stays
 * in the engine callback rather than forcing it into [JobPlanInput]; path keys
 * are built with the same account/root/local binding rules as
 * [JobGraphBuilder] and [PathKey] while preserving planner order exactly
 * (including duplicate plan paths that JobGraphBuilder intentionally rejects).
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
     * additional per-path lock keys (conflict-copy path) when known upfront.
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
            buildGroup(kind, path, index, extraPathsByIndex[index].orEmpty())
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
        val executor = StageExecutor { context ->
            stage(context, paths[context.groupIndex])
        }
        val result = scheduler.run(
            groups = groups,
            executor = executor,
            control = control,
            hooks = hooks ?: SchedulerHooks(),
        )
        val failure = result.firstFailure?.error
            ?: result.results.firstNotNullOfOrNull { it.failure?.error }
        if (failure != null) throw failure
        return result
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
            .take(TransferJobLimits.MAX_PATHS_PER_GROUP - 1)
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

    private fun pathKeyFor(path: String): PathKey {
        val normalized = JobPaths.normalizeRelativePath(path).getOrNull()
            ?: JobKeys.sha256Hex("path:$path")
        return PathKey.create(
            profileAccount = scope.profileAccount,
            remoteRoot = scope.remoteRoot,
            relativePath = normalized,
            localIdentity = scope.localIdentity,
        ).getOrElse {
            PathKey.create(
                profileAccount = JobKeys.sha256Hex("account:${scope.profileAccount}"),
                remoteRoot = "",
                relativePath = normalized,
                localIdentity = null,
            ).getOrElse {
                PathKey.create(
                    profileAccount = JobKeys.sha256Hex("account"),
                    remoteRoot = "",
                    relativePath = JobKeys.sha256Hex(path),
                    localIdentity = null,
                ).getOrThrow()
            }
        }
    }

    companion object {
        fun scopeFor(profile: ServerProfile, rule: FolderRule): JobScope {
            val account = JobKeys.accountBinding(profile.baseUrl, profile.username)
            val root = JobPaths.normalizeRemoteRoot(rule.remotePath).getOrNull() ?: ""
            val localIdentity = rule.localTreeUri
                .takeIf { it.isNotBlank() && JobPaths.validateLocalIdentity(it) == null }
            return JobScope(
                profileAccount = account,
                remoteRoot = root,
                localIdentity = localIdentity,
            )
        }
    }
}
