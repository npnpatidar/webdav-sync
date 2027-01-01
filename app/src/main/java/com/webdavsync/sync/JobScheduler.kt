package com.webdavsync.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * ARCH-03 Slice A pure-ish job scheduler (coroutines only; no Android/engine
 * wiring). Runs [AtomicJobGroup]s under bounded upload/download worker pools,
 * per-path locks, stage-boundary pause/cancel, and deterministic result order.
 *
 * Execution model:
 * - `uploadWorkers == 1 && downloadWorkers == 1` is the sequential mode:
 *   groups execute strictly one at a time in the exact input order (which is
 *   the current phase order from [JobGraphBuilder]), preserving current
 *   behavior.
 * - Otherwise transfer groups (UPLOAD/REPLACE_UPLOAD on the upload lane,
 *   DOWNLOAD/REPLACE_DOWNLOAD on the download lane) execute in parallel
 *   slices with bounded FIFO queues and per-lane worker counts. Within each
 *   lane insertion order is preserved; both lanes may run concurrently.
 *   Delete/conflict/expiry groups ([JobLane.SERIAL]) are barriers: all prior
 *   parallel groups finish, then serial groups run one at a time (so
 *   destructive operations stay ordered behind transfers).
 * - Each group is executed as one atomic unit by a single worker: its stages
 *   run sequentially in order (never interleaved), and all [AtomicJobGroup.pathKeys]
 *   are held via [PathLockRegistry] for the whole group. Same-path groups
 *   therefore serialize; zero concurrent duplicate paths are allowed. A
 *   defense-in-depth active-path guard rejects a duplicate active path if a
 *   custom lock registry ever bypasses locking.
 * - Queue admission is bounded by [SchedulerOptions.maxQueuedGroups]; the
 *   producer suspends when the queue is full (backpressure). [ScheduleResult.peakQueuedGroups]
 *   reports the observed peak queued count for tests.
 * - Pause/cancel/fail-fast are cooperative and checked ONLY at stage
 *   boundaries (never mid-stage). A stop stops scheduling new groups, lets the
 *   active stage finish, and lets a group either finish its COMMIT stage
 *   (SUCCEEDED) or stop before the next stage (CANCELLED). Unstarted waiting
 *   groups are SKIPPED for pause/fail-fast and CANCELLED for explicit
 *   cancel; every input group always has exactly one ordered result.
 * - Stage exceptions are isolated and recorded (FAILED); CONTINUE is default
 *   (other groups still run, no lost completions), FAIL_FAST requests stop
 *   and records the first failure. Caller coroutine cancellation propagates
 *   after structured cleanup (locks released, no leaked workers).
 *
 * Stop status contract:
 * - GroupStatus.SUCCEEDED: all stages completed (including COMMIT).
 * - GroupStatus.FAILED: a stage/executor/hook threw a non-cancellation error
 *   or duplicate active path was rejected.
 * - GroupStatus.CANCELLED: group was started and stopped at a stage boundary
 *   before all stages, or was waiting when explicit cancellation was requested
 *   (or active paths duplicated).
 * - GroupStatus.SKIPPED: group was never started because of pause, fail-fast
 *   or invalid input validation.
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

/** Test/integration hooks; hook exceptions at stage boundaries are recorded as failures. */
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

enum class ScheduleStopReason {
    NONE,
    PAUSED,
    CANCELLED,
    CALLER_CANCELLED,
    FAIL_FAST,
    INVALID_INPUT,
}

data class GroupFailure(
    val groupId: String,
    val groupIndex: Int,
    val stageIndex: Int? = null,
    val stageKind: StageKind? = null,
    val message: String,
    val errorClassName: String? = null,
    val error: Throwable? = null,
)

data class GroupResult(
    val groupId: String,
    val groupIndex: Int,
    val status: GroupStatus,
    val completedStages: Int,
    val totalStages: Int,
    val failure: GroupFailure? = null,
    val stopReason: ScheduleStopReason = ScheduleStopReason.NONE,
)

data class ScheduleResult(
    val results: List<GroupResult>,
    val stopReason: ScheduleStopReason = ScheduleStopReason.NONE,
    val firstFailure: GroupFailure? = null,
    val validationErrors: List<JobValidationError> = emptyList(),
    val peakQueuedGroups: Int = 0,
) {
    val succeeded: Int get() = results.count { it.status == GroupStatus.SUCCEEDED }
    val failed: Int get() = results.count { it.status == GroupStatus.FAILED }
    val skipped: Int get() = results.count { it.status == GroupStatus.SKIPPED }
    val cancelled: Int get() = results.count { it.status == GroupStatus.CANCELLED }
    val allSucceeded: Boolean get() = results.all { it.status == GroupStatus.SUCCEEDED }

    fun resultFor(groupId: String): GroupResult? = results.firstOrNull { it.groupId == groupId }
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
 * Suspending bounded scheduler. Instances hold only the injected lock registry
 * and options; per-run active-path state is local to [run] (no cross-run
 * leakage). Reuse with distinct [PathLockRegistry]s if runs must not share
 * exclusion, or share one registry to keep multi-run path exclusion.
 */
class JobScheduler(
    private val pathLocks: PathLockRegistry = PathLockRegistry(),
    private val options: SchedulerOptions = SchedulerOptions(),
) {
    private class RunState {
        private val lock = Any()
        @Volatile
        var stopReason: ScheduleStopReason = ScheduleStopReason.NONE
            private set

        private var _firstFailure: GroupFailure? = null
        val firstFailure: GroupFailure? get() = synchronized(lock) { _firstFailure }

        val stopSignal = CompletableDeferred<Unit>()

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

    private class QueueTracker(private val capacity: Int) {
        val admission = Channel<Unit>(capacity = capacity)
        private val pending = AtomicInteger(0)
        private val peak = AtomicInteger(0)

        init {
            repeat(capacity) { admission.trySend(Unit) }
        }

        suspend fun acquireOrStop(stopSignal: CompletableDeferred<Unit>): Boolean = select {
            admission.onReceive { true }
            stopSignal.onAwait { false }
        }

        fun onEnqueued() {
            val now = pending.incrementAndGet()
            var previous = peak.get()
            while (now > previous && !peak.compareAndSet(previous, now)) {
                previous = peak.get()
            }
        }

        fun onDequeued() {
            pending.decrementAndGet()
            admission.trySend(Unit)
        }

        fun onReservationCancelled() {
            pending.decrementAndGet()
            admission.trySend(Unit)
        }

        fun peak(): Int = peak.get()
    }

    /**
     * Validates scheduler input: each group model must be valid and group/job
     * ids must be unique in the batch. Same-path groups are valid at input and
     * serialize via path locks; duplicate *active* paths are rejected at
     * runtime. Errors are returned structured, never thrown.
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
        return errors
    }

    suspend fun run(
        groups: List<AtomicJobGroup>,
        executor: StageExecutor = StageExecutor.NO_OP,
        control: SchedulerControl = SchedulerControl.NONE,
        hooks: SchedulerHooks = SchedulerHooks(),
    ): ScheduleResult {
        val opts = options.normalized()
        val input = groups.toList()
        val validationErrors = validateInput(input)
        if (validationErrors.isNotEmpty()) {
            val results = input.mapIndexed { index, group ->
                GroupResult(
                    groupId = group.id,
                    groupIndex = index,
                    status = GroupStatus.SKIPPED,
                    completedStages = 0,
                    totalStages = group.stages.size,
                    failure = null,
                    stopReason = ScheduleStopReason.INVALID_INPUT,
                )
            }
            return ScheduleResult(
                results = results,
                stopReason = ScheduleStopReason.INVALID_INPUT,
                firstFailure = null,
                validationErrors = validationErrors,
                peakQueuedGroups = 0,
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
        val runState = RunState()
        val activePaths = HashSet<PathKey>()
        val activeLock = Any()
        val peakQueued = AtomicInteger(0)
        val sequentialMode = opts.uploadWorkers == 1 && opts.downloadWorkers == 1

        fun currentPeak() = peakQueued.get()

        coroutineScope {
            var index = 0
            while (index < groups.size) {
                if (runState.stopReason == ScheduleStopReason.NONE) {
                    val controlState = readControl(control)
                    if (controlState == SchedulerControlState.CANCELLED) {
                        runState.requestStop(ScheduleStopReason.CANCELLED)
                    } else if (controlState == SchedulerControlState.PAUSED) {
                        runState.requestStop(ScheduleStopReason.PAUSED)
                    }
                }
                if (runState.stopReason != ScheduleStopReason.NONE) break

                val group = groups[index]
                if (!sequentialMode && group.kind.lane != JobLane.SERIAL) {
                    var end = index + 1
                    while (end < groups.size && groups[end].kind.lane != JobLane.SERIAL) end++
                    val peak = runParallelSlice(
                        groups = groups,
                        startIndex = index,
                        endIndex = end,
                        opts = opts,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        results = results,
                    )
                    if (peak > peakQueued.get()) peakQueued.set(peak)
                    index = end
                } else {
                    executeGroup(
                        group = group,
                        groupIndex = index,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        failurePolicy = opts.failurePolicy,
                        results = results,
                    )
                    index++
                }
            }
        }

        val finalStop = runState.stopReason
        val defaultStatus = when (finalStop) {
            ScheduleStopReason.CANCELLED, ScheduleStopReason.CALLER_CANCELLED -> GroupStatus.CANCELLED
            ScheduleStopReason.PAUSED, ScheduleStopReason.FAIL_FAST,
            ScheduleStopReason.INVALID_INPUT, ScheduleStopReason.NONE -> GroupStatus.SKIPPED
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
            )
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
            peakQueuedGroups = currentPeak(),
        )
    }

    private suspend fun runParallelSlice(
        groups: List<AtomicJobGroup>,
        startIndex: Int,
        endIndex: Int,
        opts: SchedulerOptions,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        results: AtomicReferenceArray<GroupResult?>,
    ): Int {
        val uploadChannel = Channel<IndexedValue<AtomicJobGroup>>(capacity = opts.maxQueuedGroups)
        val downloadChannel = Channel<IndexedValue<AtomicJobGroup>>(capacity = opts.maxQueuedGroups)
        val queue = QueueTracker(opts.maxQueuedGroups)
        val slice = groups.subList(startIndex, endIndex)
        val hasUpload = slice.any { it.kind.lane == JobLane.UPLOAD }
        val hasDownload = slice.any { it.kind.lane == JobLane.DOWNLOAD }

        coroutineScope {
            val uploadWorkers = if (hasUpload) opts.uploadWorkers else 0
            val downloadWorkers = if (hasDownload) opts.downloadWorkers else 0
            repeat(uploadWorkers) {
                launch {
                    workerLoop(
                        channel = uploadChannel,
                        queue = queue,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        failurePolicy = opts.failurePolicy,
                        results = results,
                    )
                }
            }
            repeat(downloadWorkers) {
                launch {
                    workerLoop(
                        channel = downloadChannel,
                        queue = queue,
                        executor = executor,
                        control = control,
                        hooks = hooks,
                        pathLocks = pathLocks,
                        activePaths = activePaths,
                        activeLock = activeLock,
                        runState = runState,
                        failurePolicy = opts.failurePolicy,
                        results = results,
                    )
                }
            }
            try {
                for (groupIndex in startIndex until endIndex) {
                    if (runState.stopReason != ScheduleStopReason.NONE) break
                    val controlState = readControl(control)
                    if (controlState != SchedulerControlState.RUNNING) {
                        requestControlStop(controlState, runState)
                        break
                    }
                    val group = groups[groupIndex]
                    val acquired = queue.acquireOrStop(runState.stopSignal)
                    if (!acquired) break
                    if (runState.stopReason != ScheduleStopReason.NONE) {
                        queue.onReservationCancelled()
                        break
                    }
                    queue.onEnqueued()
                    val item = IndexedValue(groupIndex, group)
                    val channel = if (group.kind.lane == JobLane.UPLOAD) uploadChannel else downloadChannel
                    val sent = channel.trySend(item)
                    if (sent.isFailure) {
                        queue.onReservationCancelled()
                        break
                    }
                }
            } finally {
                uploadChannel.close()
                downloadChannel.close()
            }
        }
        return queue.peak()
    }

    private suspend fun workerLoop(
        channel: Channel<IndexedValue<AtomicJobGroup>>,
        queue: QueueTracker,
        executor: StageExecutor,
        control: SchedulerControl,
        hooks: SchedulerHooks,
        pathLocks: PathLockRegistry,
        activePaths: HashSet<PathKey>,
        activeLock: Any,
        runState: RunState,
        failurePolicy: FailurePolicy,
        results: AtomicReferenceArray<GroupResult?>,
    ) {
        while (runState.stopReason == ScheduleStopReason.NONE) {
            val item = channel.receiveCatching().getOrNull() ?: break
            queue.onDequeued()
            executeGroup(
                group = item.value,
                groupIndex = item.index,
                executor = executor,
                control = control,
                hooks = hooks,
                pathLocks = pathLocks,
                activePaths = activePaths,
                activeLock = activeLock,
                runState = runState,
                failurePolicy = failurePolicy,
                results = results,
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
    ): GroupResult {
        val totalStages = group.stages.size
        val earlyBoundary = boundaryStop(control, runState, stagesStarted = 0)
        if (earlyBoundary != null) {
            val result = GroupResult(
                groupId = group.id,
                groupIndex = groupIndex,
                status = earlyBoundary.status,
                completedStages = 0,
                totalStages = totalStages,
                failure = null,
                stopReason = earlyBoundary.reason,
            )
            recordResult(results, hooks, groupIndex, result)
            return result
        }

        val result = pathLocks.withLocks(group.pathKeys) {
            val boundary = boundaryStop(control, runState, stagesStarted = 0)
            if (boundary != null) {
                return@withLocks GroupResult(
                    groupId = group.id,
                    groupIndex = groupIndex,
                    status = boundary.status,
                    completedStages = 0,
                    totalStages = totalStages,
                    failure = null,
                    stopReason = boundary.reason,
                )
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
        recordResult(results, hooks, groupIndex, result)
        return result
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
        var completed = 0
        var failure: GroupFailure? = null
        var stopBoundary: BoundaryStop? = null

        for (stageIndex in group.stages.indices) {
            val boundary = boundaryStop(control, runState, stagesStarted = stageIndex)
            if (boundary != null) {
                stopBoundary = boundary
                break
            }
            val stage = group.stages[stageIndex]
            val context = StageContext(group, groupIndex, stageIndex, stage)
            var stageError: Throwable? = null
            try {
                hooks.beforeStage?.invoke(context)
                executor.execute(context)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                stageError = e
            } catch (t: Throwable) {
                stageError = t
            }
            if (stageError == null) {
                try {
                    hooks.afterStage?.invoke(StageHookResult(context, true, null))
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    stageError = e
                } catch (t: Throwable) {
                    stageError = t
                }
            } else {
                try {
                    hooks.afterStage?.invoke(StageHookResult(context, false, stageError))
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                } catch (_: Throwable) {
                    // Preserve the original stage failure.
                }
            }
            if (stageError != null) {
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
                if (failurePolicy == FailurePolicy.FAIL_FAST) {
                    runState.requestStop(ScheduleStopReason.FAIL_FAST, failureInfo)
                } else {
                    runState.recordFailure(failureInfo)
                }
                break
            }
            completed = stageIndex + 1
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
            )
        }
        if (stopBoundary != null) {
            return GroupResult(
                groupId = group.id,
                groupIndex = groupIndex,
                status = stopBoundary.status,
                completedStages = completed,
                totalStages = totalStages,
                failure = null,
                stopReason = stopBoundary.reason,
            )
        }
        // Group finished all stages (including COMMIT). Observe a late
        // pause/cancel for subsequent groups without changing this result.
        val controlState = readControl(control)
        if (controlState != SchedulerControlState.RUNNING) {
            requestControlStop(controlState, runState)
        }
        return GroupResult(
            groupId = group.id,
            groupIndex = groupIndex,
            status = GroupStatus.SUCCEEDED,
            completedStages = totalStages,
            totalStages = totalStages,
            failure = null,
            stopReason = ScheduleStopReason.NONE,
        )
    }

    private suspend fun recordResult(
        results: AtomicReferenceArray<GroupResult?>,
        hooks: SchedulerHooks,
        groupIndex: Int,
        result: GroupResult,
    ) {
        results.set(groupIndex, result)
        try {
            hooks.afterGroup?.invoke(result)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Observability hook failures must not corrupt scheduler results.
        }
    }

    private fun readControl(control: SchedulerControl): SchedulerControlState =
        try {
            control.state()
        } catch (_: Throwable) {
            SchedulerControlState.CANCELLED
        }

    private fun requestControlStop(state: SchedulerControlState, runState: RunState) {
        when (state) {
            SchedulerControlState.CANCELLED -> runState.requestStop(ScheduleStopReason.CANCELLED)
            SchedulerControlState.PAUSED -> runState.requestStop(ScheduleStopReason.PAUSED)
            SchedulerControlState.RUNNING -> Unit
        }
    }

    private fun boundaryStop(
        control: SchedulerControl,
        runState: RunState,
        stagesStarted: Int,
    ): BoundaryStop? {
        val controlState = readControl(control)
        requestControlStop(controlState, runState)
        val reason = runState.stopReason
        if (reason == ScheduleStopReason.NONE) return null
        val status = if (stagesStarted == 0) {
            when (reason) {
                ScheduleStopReason.CANCELLED, ScheduleStopReason.CALLER_CANCELLED -> GroupStatus.CANCELLED
                else -> GroupStatus.SKIPPED
            }
        } else {
            GroupStatus.CANCELLED
        }
        return BoundaryStop(status, reason)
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
