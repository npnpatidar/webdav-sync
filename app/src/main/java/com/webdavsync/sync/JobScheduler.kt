package com.webdavsync.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * ARCH-03 Slice A pure-ish job scheduler (coroutines only; no Android/engine
 * wiring). Runs [AtomicJobGroup]s under bounded upload/download worker pools,
 * per-path locks, dependency ordering, stage-boundary pause/cancel, and
 * deterministic result order.
 *
 * Execution model:
 * - `uploadWorkers == 1 && downloadWorkers == 1` is the sequential mode:
 *   groups execute strictly one at a time in dependency-respecting input order
 *   (which is the current phase order from [JobGraphBuilder]), preserving
 *   current behavior.
 * - Group and job dependencies are enforced by the scheduler. Input groups are
 *   validated for missing dependencies and cycles (iteratively, depth-safe),
 *   then executed in a deterministic stable topological order; the ordered
 *   results still match the input list order. A group whose dependency did
 *   not succeed is never started: under CONTINUE it is SKIPPED with
 *   [ScheduleStopReason.DEPENDENCY_FAILED] and lifecycle [JobStage.BLOCKED],
 *   and its dependents transitively block too. Group and job dependencies
 *   combine into effective group edges, including across lanes/barriers.
 * - Otherwise transfer groups (UPLOAD/REPLACE_UPLOAD on the upload lane,
 *   DOWNLOAD/REPLACE_DOWNLOAD on the download lane) execute in parallel
 *   slices with bounded queues and per-lane worker counts. Per-lane insertion
 *   order follows the topological order, and both lanes may run concurrently.
 *   Dispatch is lane-fair and dependency-aware: admission tokens are shared
 *   (bounded total queue = [SchedulerOptions.maxQueuedGroups]) but the
 *   producer round-robins between ready lane heads, so a large upload backlog
 *   cannot starve downloads; dependents are not enqueued until their
 *   dependencies complete (preventing queue/dependency deadlocks).
 *   Delete/conflict/expiry groups ([JobLane.SERIAL]) are barriers: all prior
 *   parallel groups finish, then serial groups run one at a time.
 * - Each group is executed as one atomic unit by a single worker: its stages
 *   run sequentially in order (never interleaved), and all [AtomicJobGroup.pathKeys]
 *   are held via [PathLockRegistry] for the whole group. Same-path groups
 *   therefore serialize; zero concurrent duplicate paths are allowed. A
 *   defense-in-depth active-path guard rejects a duplicate active path if a
 *   custom lock registry ever bypasses locking.
 * - Queue admission is bounded by [SchedulerOptions.maxQueuedGroups]; the
 *   producer suspends when the queue is full (backpressure). [ScheduleResult.peakQueuedGroups]
 *   reports the observed peak queued count for tests.
 * - Worker caps are enforced per scheduler INSTANCE as well as per run:
 *   upload/download/serial [Semaphore]s are owned by the scheduler, so
 *   concurrent [run] calls on the same instance share the configured caps and
 *   serial exclusivity. Separate instances are independent. Per-run path locks
 *   are shared through the injected [PathLockRegistry].
 * - Pause/cancel/fail-fast are cooperative and checked ONLY before stages
 *   whose canonical [StageSpec.stoppableBefore] is true (never inside a
 *   non-stoppable atomic span). A stop stops scheduling new groups, lets the
 *   active stage finish, and finishes the current atomic span through its
 *   required commit boundary. A group either completes all stages including
 *   its terminal COMMIT (SUCCEEDED) or stops only at an allowed safe boundary
 *   (CANCELLED after starting; SKIPPED/CANCELLED before starting). Composite
 *   conflict-copy has an intermediate [StageKind.COMMIT_COPY] commit boundary:
 *   stopping before the canonical restore is PARTIAL_COMMIT with
 *   `committedStages = [COMMIT_COPY]` so the saved conflict copy record is
 *   never lost; stopping before backup/promote never leaves a destructive gap.
 * - Stage exceptions are isolated and recorded (FAILED); CONTINUE is default
 *   (other groups still run, no lost completions), FAIL_FAST requests stop and
 *   records the first failure. Caller coroutine cancellation propagates after
 *   structured cleanup (locks released, no leaked workers). Caller
 *   cancellation is an exception, not a [ScheduleStopReason], so there is no
 *   unreachable caller-cancelled result reason.
 * - Hooks are isolated: non-`afterStage`/`afterGroup` exceptions are recorded
 *   as [HookFailure] diagnostics; `afterStage`/`afterGroup` exceptions never
 *   change a committed group result or abort other groups. Cancellation from a
 *   hook is rethrown only when the scheduler/caller coroutine context itself is
 *   inactive; a synthetic `TimeoutCancellationException` while active is
 *   treated as an isolated hook failure. `beforeStage` failures fail only that
 *   stage/group (isolated from other groups) and are also recorded. `afterGroup`
 *   is invoked exactly once for every input group result, including groups
 *   implicitly filled as skipped/cancelled or rejected by input validation.
 *
 * Stop status contract:
 * - GroupStatus.SUCCEEDED: all stages completed (including COMMIT);
 *   outcome COMMITTED, lifecycle DONE.
 * - GroupStatus.FAILED: a stage/executor/beforeStage-hook threw a
 *   non-cancellation error or duplicate active path was rejected; outcome
 *   FAILED, lifecycle FAILED (committedStages may still show an earlier
 *   intermediate commit such as COMMIT_COPY).
 * - GroupStatus.CANCELLED: group was started and stopped at a safe boundary,
 *   or was stopped by explicit cancellation; outcome PARTIAL_COMMIT if an
 *   intermediate/final commit boundary already completed, STOPPED if stages
 *   ran without a commit, or NONE before any stage.
 * - GroupStatus.SKIPPED: group was never started because of pause, fail-fast,
 *   dependency failure, or invalid input validation; outcome NONE.
 * - firstFailure: under CONTINUE it is the failure of the lowest input group
 *   index (deterministic, independent of completion race); under FAIL_FAST it
 *   is the failure that triggered the stop (falling back to ordered).
 */
enum class SchedulerControlState { RUNNING, PAUSED, CANCELLED }

/** Injectable cooperative control checked at group/stage boundaries. */
fun interface SchedulerControl {
    fun state(): SchedulerControlState

    companion object {
        val NONE: SchedulerControl = SchedulerControl { SchedulerControlState.RUNNING }

        /** Adapter over the existing pure-JVM [TransferControl]. */
        fun fromTransferControl(control: TransferControl): SchedulerControl = SchedulerControl {
            when {
                control.isCancelled -> SchedulerControlState.CANCELLED
                control.isPaused -> SchedulerControlState.PAUSED
                else -> SchedulerControlState.RUNNING
            }
        }
    }
}

data class StageContext(
    val group: AtomicJobGroup,
    val groupIndex: Int,
    val stageIndex: Int,
    val stage: StageSpec,
) {
    val primaryJob: TransferJob get() = group.primaryJob
    val pathKeys: List<PathKey> get() = group.pathKeys
}

data class StageHookResult(
    val context: StageContext,
    val succeeded: Boolean,
    val error: Throwable? = null,
)

/** Test/integration hooks; hook exceptions are isolated and recorded as diagnostics. */
class SchedulerHooks(
    val beforeStage: (suspend (StageContext) -> Unit)? = null,
    val afterStage: (suspend (StageHookResult) -> Unit)? = null,
    val afterGroup: (suspend (GroupResult) -> Unit)? = null,
)

/** Executes one declared stage of an [AtomicJobGroup]. Engine wires this in Slice B. */
fun interface StageExecutor {
    suspend fun execute(context: StageContext)

    companion object {
        val NO_OP: StageExecutor = StageExecutor { }
    }
}

enum class GroupStatus { SUCCEEDED, FAILED, SKIPPED, CANCELLED }

enum class GroupOutcome { NONE, STOPPED, PARTIAL_COMMIT, FAILED, COMMITTED }

enum class ScheduleStopReason {
    NONE,
    PAUSED,
    CANCELLED,
    FAIL_FAST,
    INVALID_INPUT,
    DEPENDENCY_FAILED,
}

enum class HookKind { BEFORE_STAGE, AFTER_STAGE, AFTER_GROUP }

data class HookFailure(
    val hook: HookKind,
    val groupId: String,
    val groupIndex: Int,
    val stageIndex: Int? = null,
    val stageKind: StageKind? = null,
    val message: String,
    val errorClassName: String? = null,
    val error: Throwable? = null,
)

data class GroupFailure(
    val groupId: String,
    val groupIndex: Int,
    val stageIndex: Int? = null,
    val stageKind: StageKind? = null,
    val message: String,
    val errorClassName: String? = null,
    val error: Throwable? = null,
)

class GroupResult(
    val groupId: String,
    val groupIndex: Int,
    val status: GroupStatus,
    val completedStages: Int,
    val totalStages: Int,
    val failure: GroupFailure? = null,
    val stopReason: ScheduleStopReason = ScheduleStopReason.NONE,
    val outcome: GroupOutcome = GroupOutcome.NONE,
    committedStages: List<StageKind> = emptyList(),
    val lifecycleStage: JobStage = JobStage.DISCOVERED,
) {
    /** Defensive copy of durable commit boundaries reached by this group. */
    val committedStages: List<StageKind> = committedStages.toList()

    fun copy(
        groupId: String = this.groupId,
        groupIndex: Int = this.groupIndex,
        status: GroupStatus = this.status,
        completedStages: Int = this.completedStages,
        totalStages: Int = this.totalStages,
        failure: GroupFailure? = this.failure,
        stopReason: ScheduleStopReason = this.stopReason,
        outcome: GroupOutcome = this.outcome,
        committedStages: List<StageKind> = this.committedStages,
        lifecycleStage: JobStage = this.lifecycleStage,
    ): GroupResult = GroupResult(
        groupId = groupId, groupIndex = groupIndex, status = status,
        completedStages = completedStages, totalStages = totalStages,
        failure = failure, stopReason = stopReason, outcome = outcome,
        committedStages = committedStages, lifecycleStage = lifecycleStage,
    )

    override fun equals(other: Any?): Boolean =
        other is GroupResult &&
            groupId == other.groupId && groupIndex == other.groupIndex &&
            status == other.status && completedStages == other.completedStages &&
            totalStages == other.totalStages && failure == other.failure &&
            stopReason == other.stopReason && outcome == other.outcome &&
            committedStages == other.committedStages &&
            lifecycleStage == other.lifecycleStage

    override fun hashCode(): Int {
        var result = groupId.hashCode()
        result = 31 * result + groupIndex
        result = 31 * result + status.hashCode()
        result = 31 * result + completedStages
        result = 31 * result + totalStages
        result = 31 * result + (failure?.hashCode() ?: 0)
        result = 31 * result + stopReason.hashCode()
        result = 31 * result + outcome.hashCode()
        result = 31 * result + committedStages.hashCode()
        result = 31 * result + lifecycleStage.hashCode()
        return result
    }

    override fun toString(): String =
        "GroupResult(groupId=$groupId, groupIndex=$groupIndex, status=$status, " +
            "completedStages=$completedStages, totalStages=$totalStages, failure=$failure, " +
            "stopReason=$stopReason, outcome=$outcome, committedStages=$committedStages, " +
            "lifecycleStage=$lifecycleStage)"
}

class ScheduleResult(
    results: List<GroupResult>,
    val stopReason: ScheduleStopReason = ScheduleStopReason.NONE,
    val firstFailure: GroupFailure? = null,
    validationErrors: List<JobValidationError> = emptyList(),
    val peakQueuedGroups: Int = 0,
    hookFailures: List<HookFailure> = emptyList(),
) {
    /** Defensive copy: mutating the caller's list cannot desync the result. */
    val results: List<GroupResult> = results.toList()
    val validationErrors: List<JobValidationError> = validationErrors.toList()
    val hookFailures: List<HookFailure> = hookFailures.toList()

    val succeeded: Int get() = results.count { it.status == GroupStatus.SUCCEEDED }
    val failed: Int get() = results.count { it.status == GroupStatus.FAILED }
    val skipped: Int get() = results.count { it.status == GroupStatus.SKIPPED }
    val cancelled: Int get() = results.count { it.status == GroupStatus.CANCELLED }
    val allSucceeded: Boolean get() = results.all { it.status == GroupStatus.SUCCEEDED }

    fun resultFor(groupId: String): GroupResult? = results.firstOrNull { it.groupId == groupId }

    override fun equals(other: Any?): Boolean =
        other is ScheduleResult &&
            results == other.results && stopReason == other.stopReason &&
            firstFailure == other.firstFailure &&
            validationErrors == other.validationErrors &&
            peakQueuedGroups == other.peakQueuedGroups &&
            hookFailures == other.hookFailures

    override fun hashCode(): Int {
        var result = results.hashCode()
        result = 31 * result + stopReason.hashCode()
        result = 31 * result + (firstFailure?.hashCode() ?: 0)
        result = 31 * result + validationErrors.hashCode()
        result = 31 * result + peakQueuedGroups
        result = 31 * result + hookFailures.hashCode()
        return result
    }

    override fun toString(): String =
        "ScheduleResult(results=$results, stopReason=$stopReason, firstFailure=$firstFailure, " +
            "validationErrors=$validationErrors, peakQueuedGroups=$peakQueuedGroups, " +
            "hookFailures=$hookFailures)"
}

const val DEFAULT_SCHEDULER_QUEUE_CAPACITY = 64
const val MAX_SCHEDULER_QUEUE_CAPACITY = 4096

data class SchedulerOptions(
    val uploadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val downloadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val failurePolicy: FailurePolicy = FailurePolicy.CONTINUE,
    val maxQueuedGroups: Int = DEFAULT_SCHEDULER_QUEUE_CAPACITY,
    val dispatcher: CoroutineDispatcher? = null,
) {
    /** Defensive normalization: workers clamp 1..4, queue capacity 1..4096. */
    fun normalized(): SchedulerOptions = copy(
        uploadWorkers = TransferConcurrency.clampWorkers(uploadWorkers),
        downloadWorkers = TransferConcurrency.clampWorkers(downloadWorkers),
        maxQueuedGroups = maxQueuedGroups.coerceIn(1, MAX_SCHEDULER_QUEUE_CAPACITY),
    )
}

class DuplicateActivePathException(val pathKey: PathKey) :
    IllegalStateException("Duplicate active path rejected: ${pathKey.relativePath}")

/**
 * Bounded admission tracker: a token channel enforces the total queue capacity
 * and synchronized counters track queued/peak. A cancelled reservation returns
 * its token without decrementing queued (the entry was never enqueued), so
 * pending can never go below zero.
 */
internal class SchedulerAdmissionTracker(val capacity: Int) {
    val admission = Channel<Unit>(capacity = capacity)
    private val lock = Any()
    private var queued = 0
    private var peak = 0

    init {
        repeat(capacity) { admission.trySend(Unit) }
    }

    suspend fun acquireOrStop(stopSignal: CompletableDeferred<Unit>): Boolean = select {
        admission.onReceive { true }
        stopSignal.onAwait { false }
    }

    fun onEnqueued() {
        synchronized(lock) {
            queued++
            if (queued > peak) peak = queued
        }
    }

    fun onDequeued() {
        synchronized(lock) {
            if (queued > 0) queued--
        }
        admission.trySend(Unit)
    }

    fun onReservationCancelled() {
        admission.trySend(Unit)
    }

    fun queued(): Int = synchronized(lock) { queued }
    fun peak(): Int = synchronized(lock) { peak }
}

/**
 * Suspending bounded scheduler. Instance semaphores enforce worker caps and
 * serial-lane exclusivity across concurrent [run] calls on the same instance;
 * per-run active-path state is local to [run]. Reuse with distinct
 * [PathLockRegistry]s if runs must not share path exclusion, or share one
 * registry to keep multi-run path exclusion.
 */
class JobScheduler(
    private val pathLocks: PathLockRegistry = PathLockRegistry(),
    options: SchedulerOptions = SchedulerOptions(),
) {
    private val options: SchedulerOptions = options.normalized()
    private val uploadSemaphore = Semaphore(this.options.uploadWorkers)
    private val downloadSemaphore = Semaphore(this.options.downloadWorkers)
    private val serialSemaphore = Semaphore(1)

    private class HookFailureLog {
        private val lock = Any()
        private val entries = mutableListOf<HookFailure>()

        fun record(failure: HookFailure) {
            synchronized(lock) { entries += failure }
        }

        fun snapshot(): List<HookFailure> = synchronized(lock) {
            entries.sortedWith(
                compareBy<HookFailure>(
                    { it.groupIndex },
                    { it.stageIndex ?: -1 },
                    { it.hook.ordinal },
                    { it.message },
                ),
            )
        }
    }

    private class RunState {
        private val lock = Any()
        @Volatile
        var stopReason: ScheduleStopReason = ScheduleStopReason.NONE
            private set

        private var _firstFailure: GroupFailure? = null
        val firstFailure: GroupFailure? get() = synchronized(lock) { _firstFailure }

        val stopSignal = CompletableDeferred<Unit>()
        val hookLog = HookFailureLog()

        fun recordFailure(failure: GroupFailure) {
            synchronized(lock) {
                if (_firstFailure == null) _firstFailure = failure
            }
        }

        fun requestStop(reason: ScheduleStopReason, failure: GroupFailure? = null) {
            var complete = false
            synchronized(lock) {
                if (failure != null && _firstFailure == null) _firstFailure = failure
                if (reason != ScheduleStopReason.NONE && stopReason == ScheduleStopReason.NONE) {
                    stopReason = reason
                    complete = true
                }
            }
            if (complete) stopSignal.complete(Unit)
        }
    }

    private data class BoundaryStop(
        val status: GroupStatus,
        val reason: ScheduleStopReason,
    )

    /**
     * Validates scheduler input: each group model must be valid and group/job
     * ids must be unique in the batch, dependencies must exist and be acyclic
     * (group, job and combined effective-group dependencies), and job/group
     * self/duplicate dependencies are rejected by model validation. Same-path
     * groups are valid at input and serialize via path locks; duplicate
     * *active* paths are rejected at runtime. Errors are structured, never
     * thrown.
     */
    fun validateInput(groups: List<AtomicJobGroup>): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        val groupIds = HashMap<String, Int>()
        val jobIds = HashMap<String, Int>()
        groups.forEachIndexed { index, group ->
            errors += group.validate().map { it.withContext(index = index) }
            val prevGroup = groupIds.putIfAbsent(group.id, index)
            if (prevGroup != null) {
                errors += JobValidationError(
                    JobValidationCode.DUPLICATE_GROUP_ID,
                    "duplicate group id in scheduler input (also at index $prevGroup)",
                    groupId = group.id, index = index,
                )
            }
            for (job in group.jobs) {
                val prevJob = jobIds.putIfAbsent(job.id, index)
                if (prevJob != null) {
                    errors += JobValidationError(
                        JobValidationCode.DUPLICATE_JOB_ID,
                        "duplicate job id in scheduler input (also at group index $prevJob)",
                        groupId = group.id, jobId = job.id, index = index,
                    )
                }
            }
        }
        if (errors.any { it.code == JobValidationCode.DUPLICATE_GROUP_ID }) {
            return errors
        }
        val groupById = LinkedHashMap<String, AtomicJobGroup>()
        for (group in groups) groupById[group.id] = group
        val jobById = HashMap<String, TransferJob>()
        for (group in groups) for (job in group.jobs) jobById.putIfAbsent(job.id, job)

        for (group in groups) {
            for (dep in group.dependencies) {
                if (dep == group.id) continue // reported by group.validate
                if (dep !in groupById) {
                    errors += JobValidationError(
                        JobValidationCode.MISSING_DEPENDENCY,
                        "group dependency $dep does not exist",
                        groupId = group.id,
                    )
                }
            }
            for (job in group.jobs) {
                for (dep in job.dependencies) {
                    if (dep == job.id) continue // reported by job.validate
                    if (dep !in jobById) {
                        errors += JobValidationError(
                            JobValidationCode.MISSING_DEPENDENCY,
                            "job dependency $dep does not exist",
                            groupId = group.id, jobId = job.id,
                        )
                    }
                }
            }
        }
        JobDependencyValidation.detectCycles(
            nodes = groups.map { it.id }.distinct(),
            edges = { id ->
                groupById[id]?.dependencies.orEmpty().distinct()
                    .filter { it in groupById && it != id }
            },
            onCycle = { id ->
                errors += JobValidationError(
                    JobValidationCode.DEPENDENCY_CYCLE,
                    "group dependency cycle detected involving $id",
                    groupId = id,
                )
            },
        )
        JobDependencyValidation.detectCycles(
            nodes = jobById.keys.toList(),
            edges = { id ->
                jobById[id]?.dependencies.orEmpty().distinct()
                    .filter { it in jobById && it != id }
            },
            onCycle = { id ->
                errors += JobValidationError(
                    JobValidationCode.DEPENDENCY_CYCLE,
                    "job dependency cycle detected involving $id",
                    jobId = id,
                )
            },
        )
        // Combined effective group edges (group deps + cross-group job deps).
        val effectiveByName = combinedDependencyNames(groups)
        JobDependencyValidation.detectCycles(
            nodes = groups.map { it.id }.distinct(),
            edges = { id ->
                effectiveByName[id].orEmpty().filter { it in groupById && it != id }
            },
            onCycle = { id ->
                errors += JobValidationError(
                    JobValidationCode.DEPENDENCY_CYCLE,
                    "combined group/job dependency cycle detected involving $id",
                    groupId = id,
                )
            },
        )
        return errors
    }

    suspend fun run(
        groups: List<AtomicJobGroup>,
        executor: StageExecutor = StageExecutor.NO_OP,
        control: SchedulerControl = SchedulerControl.NONE,
        hooks: SchedulerHooks = SchedulerHooks(),
    ): ScheduleResult {
        val opts = options
        val input = groups.toList()
        val validationErrors = validateInput(input)
        if (validationErrors.isNotEmpty()) {
            val log = HookFailureLog()
            val results = input.mapIndexed { index, group ->
                GroupResult(
                    groupId = group.id,
                    groupIndex = index,
                    status = GroupStatus.SKIPPED,
                    completedStages = 0,
                    totalStages = group.stages.size,
                    failure = null,
                    stopReason = ScheduleStopReason.INVALID_INPUT,
                    outcome = GroupOutcome.NONE,
                    lifecycleStage = lifecycleFromDiscovered(JobStage.SKIPPED),
                )
            }
            for (result in results) {
                invokeAfterGroupIsolated(hooks, result, log)
            }
            return ScheduleResult(
                results = results,
                stopReason = ScheduleStopReason.INVALID_INPUT,
                firstFailure = null,
                validationErrors = validationErrors,
                peakQueuedGroups = 0,
                hookFailures = log.snapshot(),
            )
        }
        val dispatcher = opts.dispatcher
        return if (dispatcher != null) {
            withContext(dispatcher) {
                runInternal(input, opts, executor, control, hooks)
            }
        } else {
            runInternal(input, opts, executor, control, hooks)
        }
    }

    private suspend fun runInternal(
        groups: List<AtomicJobGroup>,
        opts: SchedulerOptions,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
    ): ScheduleResult {
        val results = AtomicReferenceArray<GroupResult?>(groups.size)
        val reported = AtomicIntegerArray(groups.size)
        val runState = RunState()
        val activePaths = HashSet<PathKey>()
        val activeLock = Any()
        val peakQueued = AtomicInteger(0)
        val sequentialMode = opts.uploadWorkers == 1 && opts.downloadWorkers == 1
        val effectiveDeps = effectiveDependencyIndices(groups)
        val order = topologicalOrder(groups.size, effectiveDeps)

        coroutineScope {
            var position = 0
            while (position < order.size) {
                if (runState.stopReason != ScheduleStopReason.NONE) break
                observeControl(control, runState)
                if (runState.stopReason != ScheduleStopReason.NONE) break
                val groupIndex = order[position]
                val group = groups[groupIndex]
                if (!sequentialMode && group.kind.lane != JobLane.SERIAL) {
                    var end = position + 1
                    while (end < order.size && groups[order[end]].kind.lane != JobLane.SERIAL) end++
                    val sliceIndices = order.subList(position, end).toList()
                    val peak = runParallelSlice(
                        groups = groups,
                        sliceIndices = sliceIndices,
                        effectiveDeps = effectiveDeps,
                        opts = opts,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        results = results,
                        reported = reported,
                    )
                    if (peak > peakQueued.get()) peakQueued.set(peak)
                    position = end
                } else {
                    val blocked = dependencyBlockedResult(
                        groupIndex = groupIndex,
                        groups = groups,
                        effectiveDeps = effectiveDeps,
                        results = results,
                        runState = runState,
                    )
                    if (blocked != null) {
                        recordResult(
                            results = results,
                            hooks = hooks,
                            reported = reported,
                            groupIndex = groupIndex,
                            result = blocked,
                            runState = runState,
                            onResult = {},
                        )
                    } else {
                        executeGroup(
                            group = group,
                            groupIndex = groupIndex,
                            executor = executor,
                            control = control,
                            hooks = hooks,
                            pathLocks = pathLocks,
                            activePaths = activePaths,
                            activeLock = activeLock,
                            runState = runState,
                            failurePolicy = opts.failurePolicy,
                            results = results,
                            reported = reported,
                            onResult = {},
                        )
                    }
                    position++
                }
            }
        }

        val finalStop = runState.stopReason
        val defaultStatus = when (finalStop) {
            ScheduleStopReason.CANCELLED -> GroupStatus.CANCELLED
            ScheduleStopReason.PAUSED, ScheduleStopReason.FAIL_FAST,
            ScheduleStopReason.INVALID_INPUT, ScheduleStopReason.DEPENDENCY_FAILED,
            ScheduleStopReason.NONE -> GroupStatus.SKIPPED
        }
        val defaultLifecycle = when (defaultStatus) {
            GroupStatus.CANCELLED -> lifecycleFromDiscovered(JobStage.CANCELLED)
            else -> lifecycleFromDiscovered(JobStage.SKIPPED)
        }
        val ordered = groups.mapIndexed { index, group ->
            results.get(index) ?: GroupResult(
                groupId = group.id,
                groupIndex = index,
                status = defaultStatus,
                completedStages = 0,
                totalStages = group.stages.size,
                failure = null,
                stopReason = finalStop,
                outcome = GroupOutcome.NONE,
                lifecycleStage = defaultLifecycle,
            )
        }
        // Lifecycle hook consistency: afterGroup is invoked exactly once for
        // every input group result, including implicitly filled skipped/
        // cancelled groups.
        for (result in ordered) {
            if (reported.compareAndSet(result.groupIndex, 0, 1)) {
                invokeAfterGroupIsolated(hooks, result, runState.hookLog)
            }
        }
        val firstFailure = if (opts.failurePolicy == FailurePolicy.FAIL_FAST) {
            runState.firstFailure ?: ordered.firstNotNullOfOrNull { it.failure }
        } else {
            ordered.firstNotNullOfOrNull { it.failure }
        }
        return ScheduleResult(
            results = ordered,
            stopReason = finalStop,
            firstFailure = firstFailure,
            validationErrors = emptyList(),
            peakQueuedGroups = peakQueued.get(),
            hookFailures = runState.hookLog.snapshot(),
        )
    }

    private suspend fun runParallelSlice(
        groups: List<AtomicJobGroup>,
        sliceIndices: List<Int>,
        effectiveDeps: Array<Set<Int>>,
        opts: SchedulerOptions,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        results: AtomicReferenceArray<GroupResult?>,
        reported: AtomicIntegerArray,
    ): Int {
        val uploadChannel = Channel<Int>(capacity = opts.maxQueuedGroups)
        val downloadChannel = Channel<Int>(capacity = opts.maxQueuedGroups)
        val tracker = SchedulerAdmissionTracker(opts.maxQueuedGroups)
        val uploadQueue = ArrayDeque<Int>()
        val downloadQueue = ArrayDeque<Int>()
        for (index in sliceIndices) {
            when (groups[index].kind.lane) {
                JobLane.UPLOAD -> uploadQueue.addLast(index)
                JobLane.DOWNLOAD -> downloadQueue.addLast(index)
                JobLane.SERIAL -> Unit
            }
        }
        val progressSignal = Channel<Unit>(Channel.CONFLATED)
        val onResult: () -> Unit = { progressSignal.trySend(Unit) }
        val hasUpload = uploadQueue.isNotEmpty()
        val hasDownload = downloadQueue.isNotEmpty()

        coroutineScope {
            repeat(if (hasUpload) opts.uploadWorkers else 0) {
                launch {
                    workerLoop(
                        channel = uploadChannel,
                        tracker = tracker,
                        groups = groups,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        failurePolicy = opts.failurePolicy,
                        results = results,
                        reported = reported,
                        onResult = onResult,
                    )
                }
            }
            repeat(if (hasDownload) opts.downloadWorkers else 0) {
                launch {
                    workerLoop(
                        channel = downloadChannel,
                        tracker = tracker,
                        groups = groups,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        failurePolicy = opts.failurePolicy,
                        results = results,
                        reported = reported,
                        onResult = onResult,
                    )
                }
            }
            try {
                var nextLane = JobLane.UPLOAD
                var stopped = false
                while ((uploadQueue.isNotEmpty() || downloadQueue.isNotEmpty()) && !stopped) {
                    observeControl(control, runState)
                    if (runState.stopReason != ScheduleStopReason.NONE) {
                        stopped = true
                        break
                    }
                    // Resolve dependency-blocked lane heads immediately (under
                    // CONTINUE) so independent groups keep progressing.
                    val blockedUpload = uploadQueue.firstOrNull()?.let { index ->
                        dependencyBlockedResult(index, groups, effectiveDeps, results, runState)
                    }
                    if (blockedUpload != null) {
                        val index = uploadQueue.removeFirst()
                        recordResult(
                            results = results,
                            hooks = hooks,
                            reported = reported,
                            groupIndex = index,
                            result = blockedUpload,
                            runState = runState,
                            onResult = onResult,
                        )
                        continue
                    }
                    val blockedDownload = downloadQueue.firstOrNull()?.let { index ->
                        dependencyBlockedResult(index, groups, effectiveDeps, results, runState)
                    }
                    if (blockedDownload != null) {
                        val index = downloadQueue.removeFirst()
                        recordResult(
                            results = results,
                            hooks = hooks,
                            reported = reported,
                            groupIndex = index,
                            result = blockedDownload,
                            runState = runState,
                            onResult = onResult,
                        )
                        continue
                    }
                    val uploadHead = uploadQueue.firstOrNull()
                    val downloadHead = downloadQueue.firstOrNull()
                    val uploadReady = uploadHead != null &&
                        effectiveDeps[uploadHead].all { results.get(it)?.status == GroupStatus.SUCCEEDED }
                    val downloadReady = downloadHead != null &&
                        effectiveDeps[downloadHead].all { results.get(it)?.status == GroupStatus.SUCCEEDED }
                    if (!uploadReady && !downloadReady) {
                        select<Unit> {
                            progressSignal.onReceive { }
                            runState.stopSignal.onAwait { stopped = true }
                        }
                        continue
                    }
                    val chosenLane = when {
                        nextLane == JobLane.UPLOAD && uploadReady -> JobLane.UPLOAD
                        nextLane == JobLane.DOWNLOAD && downloadReady -> JobLane.DOWNLOAD
                        uploadReady -> JobLane.UPLOAD
                        else -> JobLane.DOWNLOAD
                    }
                    val acquired = select {
                        tracker.admission.onReceive { true }
                        runState.stopSignal.onAwait { false }
                    }
                    if (!acquired || runState.stopReason != ScheduleStopReason.NONE) {
                        if (acquired) tracker.onReservationCancelled()
                        stopped = true
                        break
                    }
                    val groupIndex = if (chosenLane == JobLane.UPLOAD) {
                        uploadQueue.removeFirst()
                    } else {
                        downloadQueue.removeFirst()
                    }
                    tracker.onEnqueued()
                    val targetChannel = if (chosenLane == JobLane.UPLOAD) uploadChannel else downloadChannel
                    val sent = targetChannel.trySend(groupIndex)
                    if (sent.isFailure) {
                        // Should be unreachable because tokens bound channel
                        // content; revert the enqueue and retry later if the
                        // channel is unexpectedly unavailable.
                        tracker.onDequeued()
                        if (chosenLane == JobLane.UPLOAD) {
                            uploadQueue.addFirst(groupIndex)
                        } else {
                            downloadQueue.addFirst(groupIndex)
                        }
                        select<Unit> {
                            progressSignal.onReceive { }
                            runState.stopSignal.onAwait { stopped = true }
                        }
                        continue
                    }
                    nextLane = if (chosenLane == JobLane.UPLOAD) JobLane.DOWNLOAD else JobLane.UPLOAD
                }
            } finally {
                uploadChannel.close()
                downloadChannel.close()
            }
        }
        return tracker.peak()
    }

    private suspend fun workerLoop(
        channel: Channel<Int>,
        tracker: SchedulerAdmissionTracker,
        groups: List<AtomicJobGroup>,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        failurePolicy: FailurePolicy,
        results: AtomicReferenceArray<GroupResult?>,
        reported: AtomicIntegerArray,
        onResult: () -> Unit,
    ) {
        while (runState.stopReason == ScheduleStopReason.NONE) {
            val item = channel.receiveCatching().getOrNull() ?: break
            tracker.onDequeued()
            executeGroup(
                group = groups[item],
                groupIndex = item,
                executor = executor,
                control = control,
                hooks = hooks,
                pathLocks = pathLocks,
                activePaths = activePaths,
                activeLock = activeLock,
                runState = runState,
                failurePolicy = failurePolicy,
                results = results,
                reported = reported,
                onResult = onResult,
            )
        }
    }

    private suspend fun executeGroup(
        group: AtomicJobGroup,
        groupIndex: Int,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        failurePolicy: FailurePolicy,
        results: AtomicReferenceArray<GroupResult?>,
        reported: AtomicIntegerArray,
        onResult: () -> Unit,
    ): GroupResult {
        observeControl(control, runState)
        val preBoundary = boundaryStop(runState, stagesStarted = 0)
        if (preBoundary != null) {
            val result = earlyBoundaryResult(group, groupIndex, preBoundary)
            recordResult(results, hooks, reported, groupIndex, result, runState, onResult)
            return result
        }
        val result = when (group.kind.lane) {
            JobLane.UPLOAD -> uploadSemaphore.withPermit {
                executeGroupLocked(
                    group, groupIndex, executor, control, hooks, pathLocks,
                    activePaths, activeLock, runState, failurePolicy,
                )
            }
            JobLane.DOWNLOAD -> downloadSemaphore.withPermit {
                executeGroupLocked(
                    group, groupIndex, executor, control, hooks, pathLocks,
                    activePaths, activeLock, runState, failurePolicy,
                )
            }
            JobLane.SERIAL -> serialSemaphore.withPermit {
                executeGroupLocked(
                    group, groupIndex, executor, control, hooks, pathLocks,
                    activePaths, activeLock, runState, failurePolicy,
                )
            }
        }
        recordResult(results, hooks, reported, groupIndex, result, runState, onResult)
        return result
    }

    private suspend fun executeGroupLocked(
        group: AtomicJobGroup,
        groupIndex: Int,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        failurePolicy: FailurePolicy,
    ): GroupResult {
        val totalStages = group.stages.size
        observeControl(control, runState)
        val boundary = boundaryStop(runState, stagesStarted = 0)
        if (boundary != null) {
            return earlyBoundaryResult(group, groupIndex, boundary)
        }
        return pathLocks.withLocks(group.pathKeys) {
            val lockedBoundary = boundaryStop(runState, stagesStarted = 0)
            if (lockedBoundary != null) {
                return@withLocks earlyBoundaryResult(group, groupIndex, lockedBoundary)
            }
            val duplicate = synchronized(activeLock) {
                val existing = group.pathKeys.firstOrNull { it in activePaths }
                if (existing == null) activePaths.addAll(group.pathKeys)
                existing
            }
            if (duplicate != null) {
                val error = DuplicateActivePathException(duplicate)
                val failure = GroupFailure(
                    groupId = group.id,
                    groupIndex = groupIndex,
                    stageIndex = null,
                    stageKind = null,
                    message = boundedMessage(error),
                    errorClassName = error::class.java.simpleName,
                    error = error,
                )
                if (failurePolicy == FailurePolicy.FAIL_FAST) {
                    runState.requestStop(ScheduleStopReason.FAIL_FAST, failure)
                } else {
                    runState.recordFailure(failure)
                }
                return@withLocks GroupResult(
                    groupId = group.id,
                    groupIndex = groupIndex,
                    status = GroupStatus.FAILED,
                    completedStages = 0,
                    totalStages = totalStages,
                    failure = failure,
                    stopReason = ScheduleStopReason.NONE,
                    outcome = GroupOutcome.FAILED,
                    lifecycleStage = lifecycleFromDiscovered(JobStage.FAILED),
                )
            }
            try {
                runStages(
                    group = group,
                    groupIndex = groupIndex,
                    executor = executor,
                    control = control,
                    hooks = hooks,
                    runState = runState,
                    failurePolicy = failurePolicy,
                )
            } finally {
                synchronized(activeLock) {
                    activePaths.removeAll(group.pathKeys.toSet())
                }
            }
        }
    }

    private suspend fun runStages(
        group: AtomicJobGroup,
        groupIndex: Int,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        runState: RunState,
        failurePolicy: FailurePolicy,
    ): GroupResult {
        val totalStages = group.stages.size
        val lifecycle = JobLifecycle()
        var completed = 0
        var failure: GroupFailure? = null
        var stopBoundary: BoundaryStop? = null
        val committedStages = mutableListOf<StageKind>()

        for (stageIndex in group.stages.indices) {
            observeControl(control, runState)
            val stage = group.stages[stageIndex]
            if (stage.stoppableBefore) {
                val boundary = boundaryStop(runState, stagesStarted = stageIndex)
                if (boundary != null) {
                    stopBoundary = boundary
                    break
                }
            }
            // Advance the lightweight per-job lifecycle state machine.
            when (lifecycle.stage) {
                JobStage.DISCOVERED -> lifecycle.transition(JobStage.PREFLIGHT)
                JobStage.PREFLIGHT -> {
                    lifecycle.transition(JobStage.READY)
                    lifecycle.transition(JobStage.RUNNING)
                }
                JobStage.READY -> lifecycle.transition(JobStage.RUNNING)
                JobStage.RUNNING -> Unit
                else -> Unit
            }
            if (stage.kind == StageKind.COMMIT) {
                lifecycle.transition(JobStage.COMMITTING)
            }
            val context = StageContext(group, groupIndex, stageIndex, stage)
            var stageError: Throwable? = null
            val beforeError = invokeBeforeStage(hooks, context, runState.hookLog)
            if (beforeError != null) {
                stageError = beforeError
            } else {
                try {
                    executor.execute(context)
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    stageError = e
                } catch (t: Throwable) {
                    stageError = t
                }
            }
            if (stageError == null) {
                completed = stageIndex + 1
                if (stage.commitBoundary) committedStages += stage.kind
                when (stage.kind) {
                    StageKind.PREFLIGHT -> lifecycle.transition(JobStage.READY)
                    StageKind.COMMIT -> lifecycle.transition(JobStage.DONE)
                    else -> Unit
                }
                invokeAfterStageIsolated(
                    hooks,
                    StageHookResult(context, true, null),
                    runState.hookLog,
                )
            } else {
                invokeAfterStageIsolated(
                    hooks,
                    StageHookResult(context, false, stageError),
                    runState.hookLog,
                )
                val failureInfo = GroupFailure(
                    groupId = group.id,
                    groupIndex = groupIndex,
                    stageIndex = stageIndex,
                    stageKind = stage.kind,
                    message = boundedMessage(stageError),
                    errorClassName = stageError::class.java.simpleName,
                    error = stageError,
                )
                failure = failureInfo
                if (!JobStateMachine.isTerminal(lifecycle.stage)) {
                    lifecycle.transition(JobStage.FAILED)
                }
                if (failurePolicy == FailurePolicy.FAIL_FAST) {
                    runState.requestStop(ScheduleStopReason.FAIL_FAST, failureInfo)
                } else {
                    runState.recordFailure(failureInfo)
                }
                break
            }
        }

        if (failure != null) {
            return GroupResult(
                groupId = group.id,
                groupIndex = groupIndex,
                status = GroupStatus.FAILED,
                completedStages = completed,
                totalStages = totalStages,
                failure = failure,
                stopReason = ScheduleStopReason.NONE,
                outcome = GroupOutcome.FAILED,
                committedStages = committedStages,
                lifecycleStage = lifecycle.stage,
            )
        }
        if (stopBoundary != null) {
            val lifecycleTarget =
                if (stopBoundary.status == GroupStatus.SKIPPED) JobStage.SKIPPED else JobStage.CANCELLED
            if (!JobStateMachine.isTerminal(lifecycle.stage)) {
                lifecycle.transition(lifecycleTarget)
            }
            val outcome = when {
                committedStages.isNotEmpty() -> GroupOutcome.PARTIAL_COMMIT
                completed == 0 -> GroupOutcome.NONE
                else -> GroupOutcome.STOPPED
            }
            return GroupResult(
                groupId = group.id,
                groupIndex = groupIndex,
                status = stopBoundary.status,
                completedStages = completed,
                totalStages = totalStages,
                failure = null,
                stopReason = stopBoundary.reason,
                outcome = outcome,
                committedStages = committedStages,
                lifecycleStage = lifecycle.stage,
            )
        }
        // Group finished all stages (including COMMIT). Observe a late
        // pause/cancel for subsequent groups without changing this result.
        observeControl(control, runState)
        return GroupResult(
            groupId = group.id,
            groupIndex = groupIndex,
            status = GroupStatus.SUCCEEDED,
            completedStages = totalStages,
            totalStages = totalStages,
            failure = null,
            stopReason = ScheduleStopReason.NONE,
            outcome = GroupOutcome.COMMITTED,
            committedStages = committedStages,
            lifecycleStage = lifecycle.stage,
        )
    }

    private suspend fun recordResult(
        results: AtomicReferenceArray<GroupResult?>,
        hooks: SchedulerHooks,
        reported: AtomicIntegerArray,
        groupIndex: Int,
        result: GroupResult,
        runState: RunState,
        onResult: () -> Unit,
    ) {
        results.set(groupIndex, result)
        onResult()
        if (reported.compareAndSet(groupIndex, 0, 1)) {
            invokeAfterGroupIsolated(hooks, result, runState.hookLog)
        }
    }

    private suspend fun invokeBeforeStage(
        hooks: SchedulerHooks,
        context: StageContext,
        log: HookFailureLog,
    ): Throwable? {
        val hook = hooks.beforeStage ?: return null
        return try {
            hook(context)
            null
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            log.record(
                HookFailure(
                    hook = HookKind.BEFORE_STAGE,
                    groupId = context.group.id,
                    groupIndex = context.groupIndex,
                    stageIndex = context.stageIndex,
                    stageKind = context.stage.kind,
                    message = boundedMessage(e),
                    errorClassName = e::class.java.simpleName,
                    error = e,
                ),
            )
            e
        } catch (t: Throwable) {
            log.record(
                HookFailure(
                    hook = HookKind.BEFORE_STAGE,
                    groupId = context.group.id,
                    groupIndex = context.groupIndex,
                    stageIndex = context.stageIndex,
                    stageKind = context.stage.kind,
                    message = boundedMessage(t),
                    errorClassName = t::class.java.simpleName,
                    error = t,
                ),
            )
            t
        }
    }

    private suspend fun invokeAfterStageIsolated(
        hooks: SchedulerHooks,
        result: StageHookResult,
        log: HookFailureLog,
    ) {
        val hook = hooks.afterStage ?: return
        try {
            hook(result)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            log.record(
                HookFailure(
                    hook = HookKind.AFTER_STAGE,
                    groupId = result.context.group.id,
                    groupIndex = result.context.groupIndex,
                    stageIndex = result.context.stageIndex,
                    stageKind = result.context.stage.kind,
                    message = boundedMessage(e),
                    errorClassName = e::class.java.simpleName,
                    error = e,
                ),
            )
        } catch (t: Throwable) {
            log.record(
                HookFailure(
                    hook = HookKind.AFTER_STAGE,
                    groupId = result.context.group.id,
                    groupIndex = result.context.groupIndex,
                    stageIndex = result.context.stageIndex,
                    stageKind = result.context.stage.kind,
                    message = boundedMessage(t),
                    errorClassName = t::class.java.simpleName,
                    error = t,
                ),
            )
        }
    }

    private suspend fun invokeAfterGroupIsolated(
        hooks: SchedulerHooks,
        result: GroupResult,
        log: HookFailureLog,
    ) {
        val hook = hooks.afterGroup ?: return
        try {
            hook(result)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            log.record(
                HookFailure(
                    hook = HookKind.AFTER_GROUP,
                    groupId = result.groupId,
                    groupIndex = result.groupIndex,
                    message = boundedMessage(e),
                    errorClassName = e::class.java.simpleName,
                    error = e,
                ),
            )
        } catch (t: Throwable) {
            log.record(
                HookFailure(
                    hook = HookKind.AFTER_GROUP,
                    groupId = result.groupId,
                    groupIndex = result.groupIndex,
                    message = boundedMessage(t),
                    errorClassName = t::class.java.simpleName,
                    error = t,
                ),
            )
        }
    }

    private fun earlyBoundaryResult(
        group: AtomicJobGroup,
        groupIndex: Int,
        boundary: BoundaryStop,
    ): GroupResult {
        val lifecycleTarget =
            if (boundary.status == GroupStatus.CANCELLED) JobStage.CANCELLED else JobStage.SKIPPED
        return GroupResult(
            groupId = group.id,
            groupIndex = groupIndex,
            status = boundary.status,
            completedStages = 0,
            totalStages = group.stages.size,
            failure = null,
            stopReason = boundary.reason,
            outcome = GroupOutcome.NONE,
            lifecycleStage = lifecycleFromDiscovered(lifecycleTarget),
        )
    }

    private fun lifecycleFromDiscovered(target: JobStage): JobStage {
        val lifecycle = JobLifecycle()
        lifecycle.transition(target)
        return lifecycle.stage
    }

    private fun dependencyBlockedResult(
        groupIndex: Int,
        groups: List<AtomicJobGroup>,
        effectiveDeps: Array<Set<Int>>,
        results: AtomicReferenceArray<GroupResult?>,
        runState: RunState,
    ): GroupResult? {
        val deps = effectiveDeps[groupIndex]
        if (deps.isEmpty()) return null
        var blocked = false
        for (dep in deps) {
            val depResult = results.get(dep) ?: return null // still waiting
            if (depResult.status != GroupStatus.SUCCEEDED) {
                blocked = true
                break
            }
        }
        if (!blocked) return null
        val globalStop = runState.stopReason
        if (globalStop != ScheduleStopReason.NONE) return null
        val group = groups[groupIndex]
        return GroupResult(
            groupId = group.id,
            groupIndex = groupIndex,
            status = GroupStatus.SKIPPED,
            completedStages = 0,
            totalStages = group.stages.size,
            failure = null,
            stopReason = ScheduleStopReason.DEPENDENCY_FAILED,
            outcome = GroupOutcome.NONE,
            lifecycleStage = lifecycleFromDiscovered(JobStage.BLOCKED),
        )
    }

    private fun readControl(control: SchedulerControl): SchedulerControlState =
        try {
            control.state()
        } catch (_: Throwable) {
            SchedulerControlState.CANCELLED
        }

    private fun observeControl(control: SchedulerControl, runState: RunState) {
        requestControlStop(readControl(control), runState)
    }

    private fun requestControlStop(state: SchedulerControlState, runState: RunState) {
        when (state) {
            SchedulerControlState.CANCELLED -> runState.requestStop(ScheduleStopReason.CANCELLED)
            SchedulerControlState.PAUSED -> runState.requestStop(ScheduleStopReason.PAUSED)
            SchedulerControlState.RUNNING -> Unit
        }
    }

    private fun boundaryStop(runState: RunState, stagesStarted: Int): BoundaryStop? {
        val reason = runState.stopReason
        if (reason == ScheduleStopReason.NONE) return null
        val status = if (stagesStarted == 0) {
            when (reason) {
                ScheduleStopReason.CANCELLED -> GroupStatus.CANCELLED
                else -> GroupStatus.SKIPPED
            }
        } else {
            GroupStatus.CANCELLED
        }
        return BoundaryStop(status, reason)
    }

    private fun combinedDependencyNames(groups: List<AtomicJobGroup>): Map<String, Set<String>> {
        val groupIndexById = HashMap<String, Int>()
        groups.forEachIndexed { index, group -> groupIndexById.putIfAbsent(group.id, index) }
        val ownerByJob = HashMap<String, Int>()
        groups.forEachIndexed { index, group ->
            for (job in group.jobs) ownerByJob.putIfAbsent(job.id, index)
        }
        val effective = HashMap<String, MutableSet<String>>()
        groups.forEachIndexed { index, group ->
            val set = effective.getOrPut(group.id) { linkedSetOf() }
            for (dep in group.dependencies) {
                if (dep != group.id && dep in groupIndexById) set += dep
            }
            for (job in group.jobs) {
                for (dep in job.dependencies) {
                    if (dep == job.id) continue
                    val owner = ownerByJob[dep] ?: continue
                    if (owner != index) set += groups[owner].id
                }
            }
        }
        return effective
    }

    private fun effectiveDependencyIndices(groups: List<AtomicJobGroup>): Array<Set<Int>> {
        val indexById = HashMap<String, Int>()
        groups.forEachIndexed { index, group -> indexById.putIfAbsent(group.id, index) }
        val ownerByJob = HashMap<String, Int>()
        groups.forEachIndexed { index, group ->
            for (job in group.jobs) ownerByJob.putIfAbsent(job.id, index)
        }
        val deps = Array(groups.size) { mutableSetOf<Int>() }
        groups.forEachIndexed { index, group ->
            for (dep in group.dependencies) {
                val target = indexById[dep]
                if (target != null && target != index) deps[index] += target
            }
            for (job in group.jobs) {
                for (dep in job.dependencies) {
                    if (dep == job.id) continue
                    val target = ownerByJob[dep]
                    if (target != null && target != index) deps[index] += target
                }
            }
        }
        return Array(groups.size) { index -> deps[index].toSet() }
    }

    /** Deterministic stable topological order (ties broken by input index). */
    private fun topologicalOrder(
        groupCount: Int,
        effectiveDeps: Array<Set<Int>>,
    ): List<Int> {
        val indegree = IntArray(groupCount)
        val dependents = Array(groupCount) { mutableListOf<Int>() }
        for (index in 0 until groupCount) {
            for (dep in effectiveDeps[index]) {
                indegree[index]++
                dependents[dep].add(index)
            }
        }
        val ready = PriorityQueue<Int>(maxOf(1, groupCount))
        for (index in 0 until groupCount) {
            if (indegree[index] == 0) ready.add(index)
        }
        val order = ArrayList<Int>(groupCount)
        while (ready.isNotEmpty()) {
            val next = ready.poll() ?: break
            order.add(next)
            for (dependent in dependents[next]) {
                if (--indegree[dependent] == 0) ready.add(dependent)
            }
        }
        return order
    }

    private fun boundedMessage(error: Throwable): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        val cleaned = buildString(minOf(raw.length, 512)) {
            for (ch in raw) {
                if (length >= 512) break
                append(if (ch == '\u0000' || ch.isISOControl()) ' ' else ch)
            }
        }
        return cleaned.ifBlank { error::class.java.simpleName }
    }
}
