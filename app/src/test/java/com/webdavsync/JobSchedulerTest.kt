package com.webdavsync

import com.webdavsync.sync.AtomicJobGroup
import com.webdavsync.sync.DuplicateActivePathException
import com.webdavsync.sync.FailurePolicy
import com.webdavsync.sync.GroupOutcome
import com.webdavsync.sync.GroupResult
import com.webdavsync.sync.GroupStatus
import com.webdavsync.sync.HookKind
import com.webdavsync.sync.JobGraphBuilder
import com.webdavsync.sync.JobKind
import com.webdavsync.sync.JobPlanInput
import com.webdavsync.sync.JobScope
import com.webdavsync.sync.JobStage
import com.webdavsync.sync.JobStages
import com.webdavsync.sync.JobValidationCode
import com.webdavsync.sync.JobValidationException
import com.webdavsync.sync.JobScheduler
import com.webdavsync.sync.PathKey
import com.webdavsync.sync.PathLockRegistry
import com.webdavsync.sync.ScheduleResult
import com.webdavsync.sync.ScheduleStopReason
import com.webdavsync.sync.SchedulerAdmissionTracker
import com.webdavsync.sync.SchedulerControl
import com.webdavsync.sync.SchedulerControlState
import com.webdavsync.sync.SchedulerHooks
import com.webdavsync.sync.SchedulerOptions
import com.webdavsync.sync.StageContext
import com.webdavsync.sync.StageExecutor
import com.webdavsync.sync.StageHookResult
import com.webdavsync.sync.StageKind
import com.webdavsync.sync.StageSpec
import com.webdavsync.sync.TransferConcurrency
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferJob
import com.webdavsync.sync.MAX_SCHEDULER_QUEUE_CAPACITY
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class JobSchedulerTest {

    private val scope = JobScope(profileAccount = "acct-1", remoteRoot = "sync")

    private fun key(path: String): PathKey =
        PathKey.create("acct-1", "sync", path).getOrThrow()

    private fun group(
        id: String,
        kind: JobKind = JobKind.UPLOAD,
        path: String,
        stages: List<StageSpec> = JobStages.forKind(kind),
        extraPathKeys: List<PathKey> = emptyList(),
        dependencies: List<String> = emptyList(),
    ): AtomicJobGroup = AtomicJobGroup(
        id = id,
        kind = kind,
        jobs = listOf(
            TransferJob(
                id = "job-$id",
                kind = kind,
                pathKey = key(path),
                destructive = kind.destructive,
            ),
        ),
        stages = stages,
        destructive = kind.destructive,
        dependencies = dependencies,
        extraPathKeys = extraPathKeys,
    )

    private fun uploadGroups(prefix: String = "u", count: Int = 3): List<AtomicJobGroup> =
        (0 until count).map { group("g-$prefix$it", JobKind.UPLOAD, "$prefix$it.txt") }

    private fun downloadGroups(prefix: String = "d", count: Int = 2): List<AtomicJobGroup> =
        (0 until count).map { group("g-$prefix$it", JobKind.DOWNLOAD, "$prefix$it.txt") }

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withTimeout(5_000) {
            while (!predicate()) yield()
        }
    }

    private class MutableControl(
        @Volatile var current: SchedulerControlState = SchedulerControlState.RUNNING,
    ) : SchedulerControl {
        override fun state(): SchedulerControlState = current
    }

    private class BypassLockRegistry : PathLockRegistry() {
        override suspend fun <T> withLocks(keys: Collection<PathKey>, block: suspend () -> T): T =
            block()
    }

    // ---- Sequential default / exact phase order ---------------------------

    @Test
    fun concurrencyOneExecutesGroupsSequentiallyInExactGraphPhaseOrder() = runBlocking {
            val graph = JobGraphBuilder.build(
            scope,
            JobPlanInput(
                uploads = listOf("u2.txt", "u1.txt"),
                downloads = listOf("d2.txt", "d1.txt"),
                replaceUploads = listOf("ru.txt"),
                replaceDownloads = listOf("rd.txt"),
                deleteRemotes = listOf("dr.txt"),
                deleteLocals = listOf("dl.txt"),
                conflicts = listOf("c.txt"),
                expiryPaths = listOf("e.txt"),
                keepBothConflictCopies = true,
                baselines = mapOf(
                    "dr.txt" to com.webdavsync.sync.JobBaseline(),
                    "dl.txt" to com.webdavsync.sync.JobBaseline(),
                    "e.txt" to com.webdavsync.sync.JobBaseline(),
                ),
            ),
        ).getOrThrow()

        val executed = mutableListOf<String>()
        val enteredStages = Collections.synchronizedList(mutableListOf<String>())
        val stageExecutor = StageExecutor { ctx ->
            if (ctx.stageIndex == 0) enteredStages += ctx.group.id
            yield()
        }
        val activeGroups = AtomicInteger(0)
        val maxActiveGroups = AtomicInteger(0)
        val hooks = SchedulerHooks(
            beforeStage = { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}:${ctx.stage.kind}"
                if (ctx.stageIndex == 0) {
                    val now = activeGroups.incrementAndGet()
                    maxActiveGroups.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                }
            },
            afterStage = { result ->
                if (result.context.stageIndex == result.context.group.stages.lastIndex) {
                    activeGroups.decrementAndGet()
                }
                assertTrue(result.succeeded)
                assertNull(result.error)
            },
        )
        val scheduler = JobScheduler(options = SchedulerOptions(
            uploadWorkers = 1,
            downloadWorkers = 1,
            dispatcher = Dispatchers.Unconfined,
        ))
        val result = scheduler.run(graph.groups, stageExecutor, SchedulerControl.NONE, hooks)

        assertEquals(ScheduleStopReason.NONE, result.stopReason)
        assertTrue(result.allSucceeded)
        assertEquals(graph.groups.size, result.results.size)
        assertEquals(graph.groups.map { it.id }, result.results.map { it.groupId })
        assertEquals(graph.groups.map { it.id }, enteredStages)
        assertEquals(graph.groups.map { it.id }, executed.filter { it.contains("#0:") }
            .map { it.substringBefore("#") })
        assertEquals(1, maxActiveGroups.get())
        assertEquals(0, activeGroups.get())
        assertEquals(0, result.peakQueuedGroups)

        // Every group's stages ran once, in order.
        val expectedStageEvents = graph.groups.flatMap { g ->
            g.stages.mapIndexed { i, s -> "${g.id}#$i:${s.kind}" }
        }
        assertEquals(expectedStageEvents, executed)
        for ((index, group) in graph.groups.withIndex()) {
            val r = result.results[index]
            assertEquals(GroupStatus.SUCCEEDED, r.status)
            assertEquals(group.stages.size, r.completedStages)
            assertEquals(group.stages.size, r.totalStages)
            assertNull(r.failure)
        }
    }

    // ---- Bounded worker caps ----------------------------------------------

    @Test
    fun uploadWorkerCapNeverExceededAndReachesConfiguredConcurrency() = runBlocking {
        val groups = uploadGroups("u", 6)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        var violations = 0
        val twoActive = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val executed = ConcurrentHashMap<String, AtomicInteger>()

        val executor = StageExecutor { ctx ->
            executed.computeIfAbsent(ctx.group.id) { AtomicInteger(0) }.incrementAndGet()
            if (ctx.stage.kind == StageKind.UPLOAD) {
                val now = active.incrementAndGet()
                if (now > 2) violations++
                maxActive.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                if (now == 2) twoActive.complete(Unit)
                try {
                    release.await()
                } finally {
                    active.decrementAndGet()
                }
            }
            yield()
        }
        val scheduler = JobScheduler(options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1))
        val run = async { scheduler.run(groups, executor) }
        withTimeout(5_000) { twoActive.await() }
        assertEquals(2, active.get())
        assertEquals(2, maxActive.get())
        release.complete(Unit)
        val result = run.await()

        assertEquals(0, violations)
        assertEquals(2, maxActive.get())
        assertEquals(0, active.get())
        assertEquals(ScheduleStopReason.NONE, result.stopReason)
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertEquals(6, result.results.size)
        for (g in groups) {
            assertEquals(g.stages.size, executed.getValue(g.id).get())
        }
    }

    @Test
    fun uploadAndDownloadPoolsHaveIndependentCapsAndRunConcurrentlyInParallelMode() = runBlocking {
        val uploads = uploadGroups("u", 3)
        val downloads = downloadGroups("d", 2)
        val groups = uploads + downloads

        val activeUploads = AtomicInteger(0)
        val maxUploads = AtomicInteger(0)
        val activeDownloads = AtomicInteger(0)
        val maxDownloads = AtomicInteger(0)
        var violations = 0
        val uploadsAtCap = CompletableDeferred<Unit>()
        val downloadStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val executor = StageExecutor { ctx ->
            when (ctx.stage.kind) {
                StageKind.UPLOAD -> {
                    val now = activeUploads.incrementAndGet()
                    if (now > 2) violations++
                    maxUploads.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    if (now == 2) uploadsAtCap.complete(Unit)
                    try {
                        release.await()
                    } finally {
                        activeUploads.decrementAndGet()
                    }
                }
                StageKind.DOWNLOAD -> {
                    val now = activeDownloads.incrementAndGet()
                    if (now > 1) violations++
                    maxDownloads.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    downloadStarted.complete(Unit)
                    try {
                        yield()
                        release.await()
                    } finally {
                        activeDownloads.decrementAndGet()
                    }
                }
                else -> Unit
            }
        }
        val scheduler = JobScheduler(options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1))
        val run = async { scheduler.run(groups, executor) }
        withTimeout(5_000) {
            uploadsAtCap.await()
            downloadStarted.await()
        }
        // Both directions run at once and each stays within its own pool cap.
        assertEquals(2, activeUploads.get())
        assertEquals(1, activeDownloads.get())
        assertEquals(2, maxUploads.get())
        assertEquals(1, maxDownloads.get())
        yield()
        assertEquals(1, activeDownloads.get())
        release.complete(Unit)
        val result = run.await()
        assertEquals(0, violations)
        assertEquals(2, maxUploads.get())
        assertEquals(1, maxDownloads.get())
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
    }

    // ---- Per-path exclusion and group atomicity ----------------------------

    @Test
    fun samePathGroupsSerializeAndNeverInterleaveStages() = runBlocking {
        val path = "same.txt"
        val pathKey = key(path)
        val g1 = group("g-first", JobKind.UPLOAD, path)
        val g2 = group("g-second", JobKind.UPLOAD, path)
        val registry = PathLockRegistry()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val activeOnPath = AtomicInteger(0)
        val maxOnPath = AtomicInteger(0)
        val firstHolding = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val activeByGroup = ConcurrentHashMap<String, AtomicInteger>()

        val executor = StageExecutor { ctx ->
            val groupActive = activeByGroup.computeIfAbsent(ctx.group.id) { AtomicInteger(0) }
            if (ctx.stageIndex == 0) {
                groupActive.set(1)
                val now = activeOnPath.incrementAndGet()
                maxOnPath.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                events += "${ctx.group.id}:start"
            }
            events += "${ctx.group.id}:stage${ctx.stageIndex}"
            if (ctx.group.id == "g-first" && ctx.stage.kind == StageKind.UPLOAD) {
                firstHolding.complete(Unit)
                releaseFirst.await()
            }
            yield()
            if (ctx.stageIndex == ctx.group.stages.lastIndex) {
                events += "${ctx.group.id}:end"
                groupActive.set(0)
                activeOnPath.decrementAndGet()
            }
        }
        val scheduler = JobScheduler(
            pathLocks = registry,
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1),
        )
        val run = async { scheduler.run(listOf(g1, g2), executor) }
        withTimeout(5_000) { firstHolding.await() }
        // The second group is queued on the same path lock (defense: no overlap).
        awaitCondition { registry.waitingKeys().contains(pathKey) }
        assertFalse(events.any { it.startsWith("g-second:") })
        assertEquals(setOf(pathKey), registry.activeKeys())
        yield()
        assertFalse(events.any { it.startsWith("g-second:") })

        releaseFirst.complete(Unit)
        val result = run.await()
        assertTrue(result.allSucceeded)
        assertEquals(1, maxOnPath.get())
        assertEquals(0, activeOnPath.get())
        assertTrue(registry.activeKeys().isEmpty())

        // Exact contiguous block per group; no stage of g2 appears inside g1.
        val firstStart = events.indexOf("g-first:start")
        val firstEnd = events.indexOf("g-first:end")
        val secondStart = events.indexOf("g-second:start")
        val secondEnd = events.indexOf("g-second:end")
        assertTrue(firstStart in 0 until firstEnd)
        assertTrue(firstEnd < secondStart)
        assertTrue(secondStart < secondEnd)
        assertEquals(listOf(
            "g-first:start", "g-first:stage0", "g-first:stage1", "g-first:stage2",
            "g-first:stage3", "g-first:end", "g-second:start", "g-second:stage0",
            "g-second:stage1", "g-second:stage2", "g-second:stage3", "g-second:end",
        ), events.toList())
    }

    @Test
    fun differentPathGroupsRunConcurrentlyWhileEachGroupStagesStayOrdered() = runBlocking {
        val g1 = group("g-slow", JobKind.UPLOAD, "slow.txt")
        val g2 = group("g-fast", JobKind.UPLOAD, "fast.txt")
        val slowInUpload = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val fastDone = CompletableDeferred<Unit>()
        val perGroupStages = ConcurrentHashMap<String, MutableList<Int>>()
        val executor = StageExecutor { ctx ->
            val list = perGroupStages.computeIfAbsent(ctx.group.id) {
                Collections.synchronizedList(mutableListOf())
            }
            list += ctx.stageIndex
            if (ctx.group.id == "g-slow" && ctx.stage.kind == StageKind.UPLOAD) {
                slowInUpload.complete(Unit)
                releaseSlow.await()
            }
            yield()
        }
        val hooks = SchedulerHooks(
            afterGroup = { result ->
                if (result.groupId == "g-fast" && result.status == GroupStatus.SUCCEEDED) {
                    fastDone.complete(Unit)
                }
            },
        )
        val scheduler = JobScheduler(options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1))
        val run = async { scheduler.run(listOf(g1, g2), executor, SchedulerControl.NONE, hooks) }
        withTimeout(5_000) {
            slowInUpload.await()
            fastDone.await()
        }
        assertFalse(run.isCompleted)
        releaseSlow.complete(Unit)
        val result = run.await()
        assertTrue(result.allSucceeded)
        assertEquals(listOf(0, 1, 2, 3), perGroupStages.getValue("g-slow").toList())
        assertEquals(listOf(0, 1, 2, 3), perGroupStages.getValue("g-fast").toList())
    }

    @Test
    fun blockedGroupDoesNotStarveLaterGroupsInSameDirection() = runBlocking {
        val groups = uploadGroups("u", 4)
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val started = Collections.synchronizedList(mutableListOf<String>())

        val executor = StageExecutor { ctx ->
            if (ctx.stageIndex == 0) started += ctx.group.id
            if (ctx.groupIndex == 0 && ctx.stage.kind == StageKind.UPLOAD) {
                blocked.complete(Unit)
                release.await()
            }
            yield()
        }
        val hooks = SchedulerHooks(
            afterGroup = { r ->
                if (r.groupIndex == 1 && r.status == GroupStatus.SUCCEEDED) secondDone.complete(Unit)
            },
        )
        val scheduler = JobScheduler(options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1))
        val run = async { scheduler.run(groups, executor, SchedulerControl.NONE, hooks) }
        withTimeout(5_000) {
            blocked.await()
            secondDone.await()
        }
        // Second worker made progress while the first group is blocked.
        assertTrue(started.contains(groups[1].id))
        release.complete(Unit)
        val result = run.await()
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        // Every group started exactly once; insertion order is followed by the FIFO queue.
        assertEquals(groups.map { it.id }.toSet(), started.toSet())
        assertEquals(groups.size, started.size)
        assertEquals(groups[0].id, started.first())
    }

    // ---- Queue bound / backpressure ----------------------------------------

    @Test
    fun queueIsBoundedAndAppliesBackpressure() = runBlocking {
        val groups = uploadGroups("q", 6)
        val firstStageStarted = CompletableDeferred<Unit>()
        val secondStageStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val started = Collections.synchronizedList(mutableListOf<String>())

        val executor = StageExecutor { ctx ->
            if (ctx.stageIndex == 0) {
                started += ctx.group.id
                if (ctx.groupIndex == 1) secondStageStarted.complete(Unit)
            }
            if (ctx.groupIndex == 0 && ctx.stage.kind == StageKind.UPLOAD) {
                firstStageStarted.complete(Unit)
                release.await()
            }
            yield()
        }
        val scheduler = JobScheduler(
            options = SchedulerOptions(
                uploadWorkers = 1,
                // Any non-1/1 combination uses the parallel slice pipeline with the bounded queue.
                downloadWorkers = 2,
                maxQueuedGroups = 1,
            ),
        )
        val run = async { scheduler.run(groups, executor) }
        withTimeout(5_000) { firstStageStarted.await() }
        // Deterministic wait/no-start check instead of relying on yield count.
        assertNull(withTimeoutOrNull(150) { secondStageStarted.await() })
        assertEquals(listOf(groups[0].id), started.toList())
        release.complete(Unit)
        val result = run.await()
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertEquals("at most maxQueuedGroups=1 group may wait queued", 1, result.peakQueuedGroups)
    }

    // ---- Pause / cancel at stage boundaries --------------------------------

    @Test
    fun pauseAndCancelStopAtSafeStageBoundaryWithoutAbortingActiveSpan() = runBlocking {
        // Pause mid-PREFLIGHT: preflight finishes, next safe boundary
        // (before UPLOAD) stops; no mutating stage ran.
        run {
            val control = MutableControl()
            val groups = uploadGroups("p", 2)
            val executed = mutableListOf<String>()
            val afterStage = mutableListOf<StageHookResult>()
            val executor = StageExecutor { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}"
                if (ctx.groupIndex == 0 && ctx.stageIndex == 0) {
                    control.current = SchedulerControlState.PAUSED
                }
                yield()
            }
            val hooks = SchedulerHooks(afterStage = { afterStage += it })
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control, hooks)

            assertEquals(ScheduleStopReason.PAUSED, result.stopReason)
            assertNull(result.firstFailure)
            assertEquals(listOf("${groups[0].id}#0"), executed)
            val first = result.results[0]
            assertEquals(GroupStatus.CANCELLED, first.status)
            assertEquals(1, first.completedStages)
            assertEquals(GroupOutcome.STOPPED, first.outcome)
            assertEquals(JobStage.CANCELLED, first.lifecycleStage)
            assertEquals(ScheduleStopReason.PAUSED, first.stopReason)
            val second = result.results[1]
            assertEquals(GroupStatus.SKIPPED, second.status)
            assertEquals(0, second.completedStages)
            assertEquals(GroupOutcome.NONE, second.outcome)
            assertEquals(ScheduleStopReason.PAUSED, second.stopReason)
            // The in-flight stage completed normally (no mid-stage abort).
            assertEquals(1, afterStage.size)
            assertTrue(afterStage.all { it.succeeded })
        }

        // Cancel mid-PREFLIGHT: same safe boundary, waiting groups CANCELLED.
        run {
            val control = MutableControl()
            val groups = uploadGroups("c", 2)
            val executed = mutableListOf<String>()
            val executor = StageExecutor { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}"
                if (ctx.groupIndex == 0 && ctx.stageIndex == 0) {
                    control.current = SchedulerControlState.CANCELLED
                }
                yield()
            }
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control)
            assertEquals(ScheduleStopReason.CANCELLED, result.stopReason)
            assertEquals(listOf("${groups[0].id}#0"), executed)
            assertEquals(GroupStatus.CANCELLED, result.results[0].status)
            assertEquals(1, result.results[0].completedStages)
            assertEquals(ScheduleStopReason.CANCELLED, result.results[0].stopReason)
            assertEquals(GroupStatus.CANCELLED, result.results[1].status)
            assertEquals(ScheduleStopReason.CANCELLED, result.results[1].stopReason)
            assertEquals(2, result.cancelled)
            assertEquals(0, result.succeeded)
            assertEquals(0, result.failed)
            assertEquals(0, result.skipped)
            assertEquals(2, result.cancelled + result.succeeded + result.failed + result.skipped)
        }

        // Pause requested during the last (COMMIT) stage: group completes
        // SUCCEEDED (commit done), later groups are skipped.
        run {
            val control = MutableControl()
            val groups = uploadGroups("last", 2)
            val executed = mutableListOf<String>()
            val executor = StageExecutor { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}"
                if (ctx.groupIndex == 0 && ctx.stage.kind == StageKind.COMMIT) {
                    control.current = SchedulerControlState.PAUSED
                }
            }
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control)
            assertEquals(ScheduleStopReason.PAUSED, result.stopReason)
            val first = result.results[0]
            assertEquals(GroupStatus.SUCCEEDED, first.status)
            assertEquals(4, first.completedStages)
            assertEquals(GroupOutcome.COMMITTED, first.outcome)
            assertEquals(listOf(StageKind.COMMIT), first.committedStages)
            assertEquals(JobStage.DONE, first.lifecycleStage)
            assertEquals(GroupStatus.SKIPPED, result.results[1].status)
            assertEquals(4, executed.count { it.startsWith(groups[0].id) })
            assertTrue(executed.none { it.startsWith(groups[1].id) })
        }

        // Cancel requested during the final COMMIT stage: commit still
        // completes and later groups are CANCELLED.
        run {
            val control = MutableControl()
            val groups = uploadGroups("last-cancel", 2)
            val executor = StageExecutor { ctx ->
                if (ctx.groupIndex == 0 && ctx.stage.kind == StageKind.COMMIT) {
                    control.current = SchedulerControlState.CANCELLED
                }
            }
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control)
            assertEquals(ScheduleStopReason.CANCELLED, result.stopReason)
            assertEquals(GroupStatus.SUCCEEDED, result.results[0].status)
            assertEquals(4, result.results[0].completedStages)
            assertEquals(GroupOutcome.COMMITTED, result.results[0].outcome)
            assertEquals(GroupStatus.CANCELLED, result.results[1].status)
            assertEquals(ScheduleStopReason.CANCELLED, result.results[1].stopReason)
        }

        // Parallel active groups both reach their safe boundary after pause is set.
        run {
            val control = MutableControl()
            val groups = uploadGroups("par", 2)
            val gate = CompletableDeferred<Unit>()
            val bothInStage = CompletableDeferred<Unit>()
            val enteredStage = AtomicInteger(0)
            val laterStageEntered = AtomicInteger(0)
            val executor = StageExecutor { ctx ->
                if (ctx.stageIndex >= 1) laterStageEntered.incrementAndGet()
                if (ctx.stage.kind == StageKind.PREFLIGHT) {
                    if (ctx.groupIndex == 0) {
                        bothInStage.await()
                    } else {
                        control.current = SchedulerControlState.PAUSED
                        bothInStage.complete(Unit)
                    }
                    enteredStage.incrementAndGet()
                    gate.await()
                }
            }
            val scheduler = JobScheduler(options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1))
            val run = async { scheduler.run(groups, executor, control) }
            awaitCondition { enteredStage.get() == 2 }
            gate.complete(Unit)
            val result = run.await()
            assertEquals(ScheduleStopReason.PAUSED, result.stopReason)
            assertEquals(0, laterStageEntered.get())
            for (r in result.results) {
                assertEquals(GroupStatus.CANCELLED, r.status)
                assertEquals(1, r.completedStages)
                assertEquals(GroupOutcome.STOPPED, r.outcome)
                assertEquals(ScheduleStopReason.PAUSED, r.stopReason)
            }
        }
    }

    @Test
    fun transferControlAdapterStopsAtBoundaryAndPausedStartSkipsEverything() = runBlocking {
        val control = TransferControl()
        val adapter = SchedulerControl.fromTransferControl(control)
        assertEquals(SchedulerControlState.RUNNING, adapter.state())
        control.requestPause()
        assertEquals(SchedulerControlState.PAUSED, adapter.state())
        control.requestResume()
        assertEquals(SchedulerControlState.RUNNING, adapter.state())
        control.requestCancel()
        assertEquals(SchedulerControlState.CANCELLED, adapter.state())

        val groups = uploadGroups("tc", 2)
        var executed = 0
        val executor = StageExecutor { executed++ }
        val scheduler = JobScheduler()

        val pausedControl = TransferControl()
        pausedControl.requestPause()
        val paused = scheduler.run(groups, executor, SchedulerControl.fromTransferControl(pausedControl))
        assertEquals(0, executed)
        assertEquals(ScheduleStopReason.PAUSED, paused.stopReason)
        assertEquals(listOf(GroupStatus.SKIPPED, GroupStatus.SKIPPED), paused.results.map { it.status })

        val cancelledControl = TransferControl()
        cancelledControl.requestCancel()
        val cancelled = scheduler.run(groups, executor, SchedulerControl.fromTransferControl(cancelledControl))
        assertEquals(0, executed)
        assertEquals(ScheduleStopReason.CANCELLED, cancelled.stopReason)
        assertEquals(listOf(GroupStatus.CANCELLED, GroupStatus.CANCELLED), cancelled.results.map { it.status })
    }

    // ---- Failure policy ----------------------------------------------------

    @Test
    fun failContinueIsDefaultIsolatesFailuresAndKeepsAllCompletions() = runBlocking {
        val groups = uploadGroups("fc", 4)
        val executedPerGroup = ConcurrentHashMap<String, AtomicInteger>()
        val failureEvents = Collections.synchronizedList(mutableListOf<String>())
        val executor = StageExecutor { ctx ->
            executedPerGroup.computeIfAbsent(ctx.group.id) { AtomicInteger(0) }.incrementAndGet()
            if (ctx.groupIndex == 1 && ctx.stage.kind == StageKind.UPLOAD) {
                throw IllegalStateException("simulated upload failure")
            }
            yield()
        }
        val hooks = SchedulerHooks(
            afterStage = { r ->
                if (!r.succeeded) {
                    failureEvents += "${r.context.group.id}#${r.context.stageIndex}:${r.error?.message}"
                }
            },
        )
        val scheduler = JobScheduler(options = SchedulerOptions()) // default CONTINUE
        val result = scheduler.run(groups, executor, SchedulerControl.NONE, hooks)

        assertEquals(ScheduleStopReason.NONE, result.stopReason)
        assertEquals(
            listOf(GroupStatus.SUCCEEDED, GroupStatus.FAILED, GroupStatus.SUCCEEDED, GroupStatus.SUCCEEDED),
            result.results.map { it.status },
        )
        assertEquals(1, result.failed)
        assertEquals(3, result.succeeded)
        val failed = result.results[1]
        assertEquals(1, failed.completedStages)
        assertEquals(4, failed.totalStages)
        assertNotNull(failed.failure)
        assertEquals(1, failed.failure!!.stageIndex)
        assertEquals(StageKind.UPLOAD, failed.failure!!.stageKind)
        assertEquals("simulated upload failure", failed.failure!!.message)
        assertEquals("IllegalStateException", failed.failure!!.errorClassName)
        assertEquals(failed.failure, result.firstFailure)
        assertEquals(listOf("${groups[1].id}#1:simulated upload failure"), failureEvents)
        // Every group ran exactly once, no lost completion results.
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertEquals(groups.map { it.id }.toSet(), executedPerGroup.keys)
        assertEquals(4, executedPerGroup.getValue(groups[0].id).get())
        // Failed group stops at failed stage (stages 0 and 1 executed, not 2/3).
        assertEquals(2, executedPerGroup.getValue(groups[1].id).get())
        assertEquals(4, executedPerGroup.getValue(groups[2].id).get())
        assertEquals(4, executedPerGroup.getValue(groups[3].id).get())
    }

    @Test
    fun failFastStopsNewGroupsAndRecordsFirstFailure() = runBlocking {
        val groups = uploadGroups("ff", 4)
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val executor = StageExecutor { ctx ->
            executed += "${ctx.group.id}#${ctx.stageIndex}"
            if (ctx.groupIndex == 1 && ctx.stage.kind == StageKind.UPLOAD) {
                throw RuntimeException("boom-fast")
            }
        }
        val scheduler = JobScheduler(
            options = SchedulerOptions(
                uploadWorkers = 1,
                downloadWorkers = 1,
                failurePolicy = FailurePolicy.FAIL_FAST,
            ),
        )
        val result = scheduler.run(groups, executor)
        assertEquals(ScheduleStopReason.FAIL_FAST, result.stopReason)
        assertEquals(
            listOf(GroupStatus.SUCCEEDED, GroupStatus.FAILED, GroupStatus.SKIPPED, GroupStatus.SKIPPED),
            result.results.map { it.status },
        )
        assertEquals(groups[1].id, result.firstFailure?.groupId)
        assertEquals(1, result.firstFailure?.stageIndex)
        assertEquals("RuntimeException", result.firstFailure?.errorClassName)
        for (idx in 2..3) {
            assertEquals(ScheduleStopReason.FAIL_FAST, result.results[idx].stopReason)
            assertEquals(0, result.results[idx].completedStages)
        }
        assertTrue(executed.none { it.startsWith(groups[2].id) || it.startsWith(groups[3].id) })
        // Stages after the failure in group 1 did not run.
        assertEquals(2, executed.count { it.startsWith(groups[1].id) })
    }

    @Test
    fun failFastParallelLetsActiveSafeSpanFinishThroughCommitAndSkipsQueued() = runBlocking {
        val groups = uploadGroups("ffp", 4)
        val bothInStage = CompletableDeferred<Unit>()
        val failSignal = CompletableDeferred<Unit>()
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val executor = StageExecutor { ctx ->
            executed += "${ctx.group.id}#${ctx.stageIndex}"
            if (ctx.stage.kind == StageKind.UPLOAD) {
                if (ctx.groupIndex == 0) {
                    bothInStage.await()
                    failSignal.complete(Unit)
                    throw IllegalStateException("first parallel failure")
                } else if (ctx.groupIndex == 1) {
                    bothInStage.complete(Unit)
                    failSignal.await()
                    // stage finishes normally; once past its safe boundary it
                    // must finish the whole non-stoppable verify+commit span.
                }
            }
        }
        val scheduler = JobScheduler(
            options = SchedulerOptions(
                uploadWorkers = 2,
                downloadWorkers = 1,
                failurePolicy = FailurePolicy.FAIL_FAST,
            ),
        )
        val result = scheduler.run(groups, executor)
        assertEquals(ScheduleStopReason.FAIL_FAST, result.stopReason)
        assertEquals(GroupStatus.FAILED, result.results[0].status)
        assertEquals(GroupStatus.SUCCEEDED, result.results[1].status)
        assertEquals(4, result.results[1].completedStages)
        assertEquals(GroupOutcome.COMMITTED, result.results[1].outcome)
        assertEquals(GroupStatus.SKIPPED, result.results[2].status)
        assertEquals(GroupStatus.SKIPPED, result.results[3].status)
        assertTrue(executed.none { it.startsWith(groups[2].id) || it.startsWith(groups[3].id) })
        assertEquals(4, executed.count { it.startsWith(groups[1].id) })
        // Failed group stops at its failed stage (stages 0 and 1 executed).
        assertEquals(2, executed.count { it.startsWith(groups[0].id) })
        assertEquals(groups[0].id, result.firstFailure?.groupId)
    }

    // ---- Duplicate active path / validation --------------------------------

    @Test
    fun duplicateActivePathIsRejectedByDefenseGuardAndDuplicateIdsRejectedAtInput() = runBlocking {
        val path = "dup.txt"
        val g1 = group("g-dup1", JobKind.UPLOAD, path)
        val g2 = group("g-dup2", JobKind.UPLOAD, path)
        val registry = BypassLockRegistry()
        val firstStageStarted = CompletableDeferred<Unit>()
        val secondFailed = CompletableDeferred<GroupResult>()
        val releaseFirst = CompletableDeferred<Unit>()
        val executed = AtomicInteger(0)
        val executor = StageExecutor { ctx ->
            executed.incrementAndGet()
            if (ctx.group.id == "g-dup1" && ctx.stage.kind == StageKind.UPLOAD) {
                firstStageStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        val hooks = SchedulerHooks(
            afterGroup = { r ->
                if (r.groupId == "g-dup2" && r.status == GroupStatus.FAILED) secondFailed.complete(r)
            },
        )
        val scheduler = JobScheduler(
            pathLocks = registry,
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1),
        )
        val run = async { scheduler.run(listOf(g1, g2), executor, SchedulerControl.NONE, hooks) }
        withTimeout(5_000) {
            firstStageStarted.await()
            secondFailed.await()
        }
        val rejected = secondFailed.await()
        assertTrue(rejected.failure!!.message.contains("Duplicate active path"))
        assertEquals("DuplicateActivePathException", rejected.failure!!.errorClassName)
        releaseFirst.complete(Unit)
        val result = run.await()
        assertEquals(GroupStatus.SUCCEEDED, result.results[0].status)
        assertEquals(GroupStatus.FAILED, result.results[1].status)
        assertEquals(4, executed.get()) // only g-dup1's four stages ran
        assertEquals(ScheduleStopReason.NONE, result.stopReason)
        assertEquals(rejected.failure, result.firstFailure)

        // Duplicate group ids / invalid groups are structured validation failures; nothing executes.
        var neverRan = false
        val duplicateIdGroups = listOf(
            group("same-id", JobKind.UPLOAD, "a.txt"),
            group("same-id", JobKind.UPLOAD, "b.txt"),
        )
        val dupResult = JobScheduler().run(duplicateIdGroups, StageExecutor { neverRan = true })
        assertFalse(neverRan)
        assertEquals(ScheduleStopReason.INVALID_INPUT, dupResult.stopReason)
        assertTrue(dupResult.validationErrors.any { it.code == JobValidationCode.DUPLICATE_GROUP_ID })
        assertEquals(listOf(GroupStatus.SKIPPED, GroupStatus.SKIPPED), dupResult.results.map { it.status })

        val invalidGroup = group(
            id = "invalid-stages",
            path = "invalid.txt",
            stages = listOf(StageSpec(StageKind.PREFLIGHT)),
        )
        val invalidResult = JobScheduler().run(listOf(invalidGroup), StageExecutor { neverRan = true })
        assertFalse(neverRan)
        assertEquals(ScheduleStopReason.INVALID_INPUT, invalidResult.stopReason)
        assertTrue(invalidResult.validationErrors.any { it.code == JobValidationCode.INVALID_STAGE_LIST })
    }

    @Test
    fun schedulerOptionsNormalizeBounds() {
        val normalized = SchedulerOptions(
            uploadWorkers = 99,
            downloadWorkers = -10,
            maxQueuedGroups = 0,
        ).normalized()
        assertEquals(TransferConcurrency.MAX_WORKERS, normalized.uploadWorkers)
        assertEquals(1, normalized.downloadWorkers)
        assertEquals(1, normalized.maxQueuedGroups)
        assertEquals(
            MAX_SCHEDULER_QUEUE_CAPACITY,
            SchedulerOptions(maxQueuedGroups = Int.MAX_VALUE).normalized().maxQueuedGroups,
        )
        assertEquals(4, SchedulerOptions(uploadWorkers = 4, downloadWorkers = 4).normalized().uploadWorkers)
    }

    // ---- Hooks / cancellation / stress -------------------------------------

    @Test
    fun beforeAndAfterStageHooksObserveOrderFailuresAndAfterGroupRunsOnce() = runBlocking {
        val groups = uploadGroups("hk", 2)
        val before = mutableListOf<Pair<String, Int>>()
        val after = mutableListOf<Triple<String, Int, Boolean>>()
        val afterGroups = mutableListOf<GroupResult>()
        val executor = StageExecutor { ctx ->
            if (ctx.groupIndex == 0 && ctx.stageIndex == 1) throw IllegalArgumentException("hook-fail")
        }
        val hooks = SchedulerHooks(
            beforeStage = { ctx ->
                before += ctx.group.id to ctx.stageIndex
                if (ctx.groupIndex == 1 && ctx.stageIndex == 1) {
                    throw IllegalStateException("before-hook-fail")
                }
            },
            afterStage = { r ->
                after += Triple(r.context.group.id, r.context.stageIndex, r.succeeded)
            },
            afterGroup = { r -> afterGroups += r },
        )
        val result = JobScheduler().run(groups, executor, SchedulerControl.NONE, hooks)
        assertEquals(2, result.failed)
        assertEquals(0, result.succeeded)
        assertEquals(
            listOf(
                groups[0].id to 0, groups[0].id to 1,
                groups[1].id to 0, groups[1].id to 1,
            ),
            before,
        )
        assertEquals(
            listOf(
                Triple(groups[0].id, 0, true),
                Triple(groups[0].id, 1, false),
                Triple(groups[1].id, 0, true),
                Triple(groups[1].id, 1, false),
            ),
            after,
        )
        // afterGroup called once per group, matching results.
        assertEquals(result.results, afterGroups)
        assertEquals("hook-fail", result.firstFailure?.message)
        assertEquals("before-hook-fail", result.results[1].failure?.message)
        assertEquals("IllegalStateException", result.results[1].failure?.errorClassName)
    }

    @Test
    fun callerCancellationReleasesLocksPropagatesAndLeavesNoLeakedWork() = runBlocking {
        val registry = PathLockRegistry()
        val path = "cancel.txt"
        val pathKey = key(path)
        val groups = listOf(
            group("g-cancel1", JobKind.UPLOAD, path),
            group("g-cancel2", JobKind.UPLOAD, path),
        )
        val firstStarted = CompletableDeferred<Unit>()
        val executor = StageExecutor { ctx ->
            if (ctx.groupIndex == 0 && ctx.stage.kind == StageKind.UPLOAD) {
                firstStarted.complete(Unit)
                awaitCancellation()
            }
        }
        val scheduler = JobScheduler(
            pathLocks = registry,
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1),
        )
        val job = launch { scheduler.run(groups, executor) }
        withTimeout(5_000) {
            firstStarted.await()
            // Second same-path group is waiting for the lock while first holds it.
            while (registry.waitingKeys().none { it == pathKey }) yield()
        }
        assertEquals(setOf(pathKey), registry.activeKeys())
        assertEquals(setOf(pathKey), registry.waitingKeys())

        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(registry.activeKeys().isEmpty())
        assertTrue(registry.waitingKeys().isEmpty())
        assertEquals(0, registry.snapshot().trackedKeys)

        // Scheduler + registry remain usable after a cancelled run.
        var ran = false
        val result = scheduler.run(
            listOf(group("g-after", JobKind.UPLOAD, path)),
            StageExecutor { ran = true },
        )
        assertTrue(ran)
        assertTrue(result.allSucceeded)
        assertTrue(registry.activeKeys().isEmpty())
    }

    @Test
    fun seededParallelStressPreservesInvariantsNoLostOrDuplicateExecution() = runBlocking {
        val uploadKinds = listOf(
            "s-u0.txt", "s-u1.txt", "s-u2.txt", "s-u3.txt", "s-u4.txt", "s-u5.txt",
        )
        val downloadKinds = listOf(
            "s-d0.txt", "s-d1.txt", "s-d2.txt", "s-d3.txt", "s-d4.txt",
        )

        repeat(5) { iteration ->
            val groups = mutableListOf<AtomicJobGroup>()
            // Uploads include deliberate same-path groups to exercise serialization.
            for (i in 0 until 14) {
                val path = uploadKinds[i % uploadKinds.size]
                groups += group("g-u$i-$iteration", JobKind.UPLOAD, path)
            }
            for (i in 0 until 10) {
                val path = downloadKinds[i % downloadKinds.size]
                groups += group("g-d$i-$iteration", JobKind.DOWNLOAD, path)
            }
            val registry = PathLockRegistry()
            val options = SchedulerOptions(
                uploadWorkers = 3,
                downloadWorkers = 2,
                maxQueuedGroups = 8,
                dispatcher = Dispatchers.Default,
            )
            val scheduler = JobScheduler(registry, options)
            val executedPerGroup = ConcurrentHashMap<String, AtomicInteger>()
            val stagesPerGroup = ConcurrentHashMap<String, MutableList<Int>>()
            val activeOnPath = ConcurrentHashMap<PathKey, AtomicInteger>()
            val maxOnPath = ConcurrentHashMap<PathKey, AtomicInteger>()
            val activeUploads = AtomicInteger(0)
            val activeDownloads = AtomicInteger(0)
            val maxUploads = AtomicInteger(0)
            val maxDownloads = AtomicInteger(0)
            val beforeStageCount = AtomicInteger(0)
            val afterStageCount = AtomicInteger(0)
            val violations = Collections.synchronizedList(mutableListOf<String>())

            val executor = StageExecutor { ctx ->
                executedPerGroup.computeIfAbsent(ctx.group.id) { AtomicInteger(0) }.incrementAndGet()
                val stages = stagesPerGroup.computeIfAbsent(ctx.group.id) {
                    Collections.synchronizedList(mutableListOf())
                }
                synchronized(stages) {
                    stages += ctx.stageIndex
                }
                if (ctx.stageIndex == 0) {
                    for (k in ctx.group.pathKeys) {
                        val now = activeOnPath.computeIfAbsent(k) { AtomicInteger(0) }.incrementAndGet()
                        maxOnPath.computeIfAbsent(k) { AtomicInteger(0) }.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                        if (now > 1) violations += "path overlap ${k.relativePath}"
                    }
                    when (ctx.group.kind.lane) {
                        com.webdavsync.sync.JobLane.UPLOAD -> {
                            val now = activeUploads.incrementAndGet()
                            maxUploads.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                            if (now > 3) violations += "upload cap exceeded: $now"
                        }
                        com.webdavsync.sync.JobLane.DOWNLOAD -> {
                            val now = activeDownloads.incrementAndGet()
                            maxDownloads.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                            if (now > 2) violations += "download cap exceeded: $now"
                        }
                        com.webdavsync.sync.JobLane.SERIAL -> Unit
                    }
                }
                val rnd = Random(iteration * 1000 + ctx.groupIndex * 37 + ctx.stageIndex)
                if (rnd.nextInt(3) == 0) yield()
                if (ctx.stageIndex == ctx.group.stages.lastIndex) {
                    for (k in ctx.group.pathKeys) {
                        activeOnPath.getValue(k).decrementAndGet()
                    }
                    when (ctx.group.kind.lane) {
                        com.webdavsync.sync.JobLane.UPLOAD -> activeUploads.decrementAndGet()
                        com.webdavsync.sync.JobLane.DOWNLOAD -> activeDownloads.decrementAndGet()
                        com.webdavsync.sync.JobLane.SERIAL -> Unit
                    }
                }
            }
            val hooks = SchedulerHooks(
                beforeStage = { _ -> beforeStageCount.incrementAndGet() },
                afterStage = { r ->
                    afterStageCount.incrementAndGet()
                    if (!r.succeeded) violations += "stage failed"
                },
            )
            val result = scheduler.run(groups, executor, SchedulerControl.NONE, hooks)
            val context = "iteration=$iteration violations=$violations"
            assertTrue(context, violations.isEmpty())
            assertTrue(context, result.allSucceeded)
            assertEquals(context, groups.map { it.id }, result.results.map { it.groupId })
            assertEquals(context, groups.size, result.results.size)
            assertEquals(context, groups.sumOf { it.stages.size }, beforeStageCount.get())
            assertEquals(context, groups.sumOf { it.stages.size }, afterStageCount.get())
            for ((index, g) in groups.withIndex()) {
                val r = result.results[index]
                assertEquals(context, GroupStatus.SUCCEEDED, r.status)
                assertEquals(context, g.stages.size, r.completedStages)
                assertEquals(context, g.stages.size, executedPerGroup.getValue(g.id).get())
                assertEquals(context, g.stages.indices.toList(), stagesPerGroup.getValue(g.id).toList())
            }
            assertTrue(context, maxUploads.get() in 1..3)
            assertTrue(context, maxDownloads.get() in 1..2)
            assertTrue(context, maxOnPath.values.all { it.get() == 1 })
            assertTrue(context, result.peakQueuedGroups in 0..8)
            assertTrue(context, registry.activeKeys().isEmpty())
            assertTrue(context, registry.waitingKeys().isEmpty())
            assertEquals(context, 0, registry.snapshot().trackedKeys)
        }
    }

    @Test
    fun stageListExecutesInDeclaredOrderAndCompositeGroupStaysAtomic() = runBlocking {
        val conflictGroup = JobGraphBuilder.build(
            scope,
            JobPlanInput(conflicts = listOf("photo.jpg"), keepBothConflictCopies = true),
        ).getOrThrow().groups.single()
        val second = group("g-after-conflict", JobKind.EXPIRE_LOCAL, "old.txt")
        val executedKinds = mutableListOf<StageKind>()
        val executor = StageExecutor { ctx ->
            if (ctx.group.id == conflictGroup.id) {
                executedKinds += ctx.stage.kind
                yield()
            }
        }
        val registry = PathLockRegistry()
        val scheduler = JobScheduler(
            pathLocks = registry,
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 2),
        )
        val result = scheduler.run(listOf(conflictGroup, second), executor)
        assertTrue(result.allSucceeded)
        assertEquals(conflictGroup.stages.map { it.kind }, executedKinds)
        assertTrue(registry.activeKeys().isEmpty())
        // Serial barrier group runs after the parallel conflict group and in input order.
        assertEquals(listOf(conflictGroup.id, second.id), result.results.map { it.groupId })
        assertEquals(GroupOutcome.COMMITTED, result.results[0].outcome)
        assertEquals(listOf(StageKind.COMMIT_COPY, StageKind.COMMIT), result.results[0].committedStages)
    }

    // ---- Safe-boundary / atomic span / commit boundary semantics -----------

    @Test
    fun everyStageStopBoundaryIsSafeAcrossAllJobKinds() = runBlocking {
        val modes = listOf(SchedulerControlState.PAUSED, SchedulerControlState.CANCELLED)
        for (kind in JobKind.entries) {
            val stages = JobStages.forKind(kind)
            val path = "safe-${kind.name.lowercase()}.txt"
            // Stop before the group starts.
            for (mode in modes) {
                val control = MutableControl(mode)
                val executed = mutableListOf<Int>()
                val executor = StageExecutor { ctx -> executed += ctx.stageIndex }
                val result = JobScheduler().run(
                    listOf(group("g-$kind-pre", kind, path)),
                    executor,
                    control,
                )
                val r = result.results.single()
                assertTrue("$kind pre-start executed=$executed", executed.isEmpty())
                val expectedStatus =
                    if (mode == SchedulerControlState.CANCELLED) GroupStatus.CANCELLED else GroupStatus.SKIPPED
                assertEquals(kind.name, expectedStatus, r.status)
                assertEquals(kind.name, 0, r.completedStages)
                assertEquals(kind.name, GroupOutcome.NONE, r.outcome)
                assertTrue(kind.name, r.committedStages.isEmpty())
                val expectedReason = if (mode == SchedulerControlState.CANCELLED) {
                    ScheduleStopReason.CANCELLED
                } else {
                    ScheduleStopReason.PAUSED
                }
                assertEquals(kind.name, expectedReason, r.stopReason)
            }
            // Stop requested during every stage: the group must finish its
            // current non-stoppable span and stop only at the next allowed
            // boundary, or run all the way through COMMIT.
            for (mode in modes) {
                for (stageIndex in stages.indices) {
                    val control = MutableControl()
                    val executed = mutableListOf<Int>()
                    val executor = StageExecutor { ctx ->
                        executed += ctx.stageIndex
                        if (ctx.stageIndex == stageIndex) control.current = mode
                        yield()
                    }
                    val result = JobScheduler().run(
                        listOf(group("g-$kind-$stageIndex", kind, path)),
                        executor,
                        control,
                    )
                    val r = result.results.single()
                    val stopIndex = (stageIndex + 1 until stages.size)
                        .firstOrNull { stages[it].stoppableBefore }
                    val label = "$kind mode=$mode stage=$stageIndex stop=$stopIndex"
                    if (stopIndex == null) {
                        assertEquals(label, stages.indices.toList(), executed)
                        assertEquals(label, GroupStatus.SUCCEEDED, r.status)
                        assertEquals(label, stages.size, r.completedStages)
                        assertEquals(label, GroupOutcome.COMMITTED, r.outcome)
                        assertEquals(
                            label,
                            stages.filter { it.commitBoundary }.map { it.kind },
                            r.committedStages,
                        )
                        assertEquals(label, JobStage.DONE, r.lifecycleStage)
                        val expectedLateReason = if (mode == SchedulerControlState.CANCELLED) {
                            ScheduleStopReason.CANCELLED
                        } else {
                            ScheduleStopReason.PAUSED
                        }
                        // A late stop request is observed for subsequent groups
                        // even though this group completed its final commit.
                        assertEquals(label, expectedLateReason, result.stopReason)
                    } else {
                        assertTrue(label, stages[stopIndex].stoppableBefore)
                        assertEquals(label, (0 until stopIndex).toList(), executed)
                        assertEquals(label, GroupStatus.CANCELLED, r.status)
                        assertEquals(label, stopIndex, r.completedStages)
                        val expectedReason = if (mode == SchedulerControlState.CANCELLED) {
                            ScheduleStopReason.CANCELLED
                        } else {
                            ScheduleStopReason.PAUSED
                        }
                        assertEquals(label, expectedReason, r.stopReason)
                        val expectedCommitted = stages.take(stopIndex)
                            .filter { it.commitBoundary }.map { it.kind }
                        assertEquals(label, expectedCommitted, r.committedStages)
                        val expectedOutcome = when {
                            expectedCommitted.isNotEmpty() -> GroupOutcome.PARTIAL_COMMIT
                            stopIndex == 0 -> GroupOutcome.NONE
                            else -> GroupOutcome.STOPPED
                        }
                        assertEquals(label, expectedOutcome, r.outcome)
                        assertEquals(label, JobStage.CANCELLED, r.lifecycleStage)
                    }
                    // Data-safety invariants: once a destructive/mutating span
                    // starts it must reach its commit or copy commit; no
                    // destructive gap is ever left open by a stop.
                    val executedKinds = executed.map { stages[it].kind }
                    if (kind == JobKind.CONFLICT_COPY && StageKind.COPY_LOCAL in executedKinds) {
                        assertTrue(label, StageKind.COMMIT_COPY in r.committedStages)
                        if (StageKind.BACKUP_LOCAL in executedKinds) {
                            assertEquals(label, GroupStatus.SUCCEEDED, r.status)
                            assertTrue(label, StageKind.COMMIT in r.committedStages)
                        }
                    }
                    if (kind == JobKind.REPLACE_UPLOAD && StageKind.TRASH_REMOTE in executedKinds) {
                        assertEquals(label, GroupStatus.SUCCEEDED, r.status)
                        assertEquals(label, stages.size, r.completedStages)
                        assertTrue(label, StageKind.COMMIT in r.committedStages)
                    }
                    if (kind == JobKind.REPLACE_DOWNLOAD && StageKind.BACKUP_LOCAL in executedKinds) {
                        assertEquals(label, GroupStatus.SUCCEEDED, r.status)
                        assertEquals(label, stages.size, r.completedStages)
                        assertTrue(label, StageKind.COMMIT in r.committedStages)
                    }
                    if ((kind == JobKind.DELETE_REMOTE || kind == JobKind.DELETE_LOCAL ||
                            kind == JobKind.EXPIRE_LOCAL) &&
                        (StageKind.TRASH_REMOTE in executedKinds ||
                            StageKind.TRASH_LOCAL in executedKinds ||
                            StageKind.DELETE_LOCAL in executedKinds)
                    ) {
                        assertEquals(label, GroupStatus.SUCCEEDED, r.status)
                        assertTrue(label, StageKind.COMMIT in r.committedStages)
                    }
                    if (kind == JobKind.REPLACE_UPLOAD && StageKind.UPLOAD in executedKinds) {
                        // Never stop between trash and replacement PUT/verify.
                        assertTrue(label, StageKind.VERIFY_UPLOAD in executedKinds)
                        assertTrue(label, StageKind.COMMIT in r.committedStages)
                    }
                }
            }
        }
    }

    // ---- Dependency ordering and failure blocking --------------------------

    @Test
    fun dependenciesRunBeforeDependentsRegardlessOfInputOrderAndLanes() = runBlocking {
        for (options in listOf(
            SchedulerOptions(),
            SchedulerOptions(uploadWorkers = 2, downloadWorkers = 2),
        )) {
            val dependency = group("g-dep", JobKind.DOWNLOAD, "dep.txt")
            val dependent = group(
                "g-dependent",
                JobKind.UPLOAD,
                "dependent.txt",
                dependencies = listOf("g-dep"),
            )
            val executed = Collections.synchronizedList(mutableListOf<String>())
            val executor = StageExecutor { ctx ->
                if (ctx.stageIndex == 0) executed += ctx.group.id
                yield()
            }
            val result = JobScheduler(options = options).run(
                listOf(dependent, dependency),
                executor,
            )
            assertTrue(result.allSucceeded)
            // Results preserve input order.
            assertEquals(listOf(dependent.id, dependency.id), result.results.map { it.groupId })
            // Dependency executes first even though it was listed later.
            assertEquals(dependency.id, executed.first())
            assertTrue(executed.indexOf(dependency.id) < executed.indexOf(dependent.id))
        }

        // Cross-group job dependencies are enforced too.
        val jobDependencyGroup = AtomicJobGroup(
            id = "g-job-dep",
            kind = JobKind.UPLOAD,
            jobs = listOf(
                TransferJob(id = "j-job-dep", kind = JobKind.UPLOAD, pathKey = key("jd.txt")),
            ),
        )
        val jobDependentGroup = AtomicJobGroup(
            id = "g-job-dependent",
            kind = JobKind.UPLOAD,
            jobs = listOf(
                TransferJob(
                    id = "j-job-dependent",
                    kind = JobKind.UPLOAD,
                    pathKey = key("ja.txt"),
                    dependencies = listOf("j-job-dep"),
                ),
            ),
        )
        val jobOrder = Collections.synchronizedList(mutableListOf<String>())
        val jobResult = JobScheduler().run(
            listOf(jobDependentGroup, jobDependencyGroup),
            StageExecutor { ctx -> if (ctx.stageIndex == 0) jobOrder += ctx.group.id },
        )
        assertTrue(jobResult.allSucceeded)
        assertEquals(
            listOf(jobDependentGroup.id, jobDependencyGroup.id),
            jobResult.results.map { it.groupId },
        )
        assertEquals(jobDependencyGroup.id, jobOrder.first())
    }

    @Test
    fun dependencyFailureBlocksDependentsTransitivelyUnderContinue() = runBlocking {
        val failing = group("g-fail", JobKind.UPLOAD, "fail.txt")
        val blocked = group(
            "g-blocked",
            JobKind.UPLOAD,
            "blocked.txt",
            dependencies = listOf("g-fail"),
        )
        val blockedTransitive = group(
            "g-blocked2",
            JobKind.UPLOAD,
            "blocked2.txt",
            dependencies = listOf("g-blocked"),
        )
        val independent = group("g-ind", JobKind.UPLOAD, "ind.txt")
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val executor = StageExecutor { ctx ->
            if (ctx.stageIndex == 0) executed += ctx.group.id
            if (ctx.group.id == "g-fail" && ctx.stage.kind == StageKind.UPLOAD) {
                throw IllegalStateException("dependency failed")
            }
        }
        val result = JobScheduler(
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1),
        ).run(listOf(failing, blocked, blockedTransitive, independent), executor)

        assertEquals(ScheduleStopReason.NONE, result.stopReason)
        assertEquals(
            listOf(
                GroupStatus.FAILED,
                GroupStatus.SKIPPED,
                GroupStatus.SKIPPED,
                GroupStatus.SUCCEEDED,
            ),
            result.results.map { it.status },
        )
        for (idx in listOf(1, 2)) {
            val r = result.results[idx]
            assertEquals(ScheduleStopReason.DEPENDENCY_FAILED, r.stopReason)
            assertEquals(GroupOutcome.NONE, r.outcome)
            assertEquals(JobStage.BLOCKED, r.lifecycleStage)
            assertEquals(0, r.completedStages)
        }
        assertFalse(executed.contains(blocked.id))
        assertFalse(executed.contains(blockedTransitive.id))
        assertTrue(executed.contains(independent.id))
        assertEquals(failing.id, result.firstFailure?.groupId)

        // Missing dependency and cycles are structured validation errors.
        val missing = group(
            "g-missing-dep",
            JobKind.UPLOAD,
            "m.txt",
            dependencies = listOf("does-not-exist"),
        )
        val missingErrors = JobScheduler().validateInput(listOf(missing))
        assertTrue(missingErrors.any { it.code == JobValidationCode.MISSING_DEPENDENCY })
        val cycleA = group(
            "g-cycle-a", JobKind.UPLOAD, "ca.txt", dependencies = listOf("g-cycle-b"),
        )
        val cycleB = group(
            "g-cycle-b", JobKind.UPLOAD, "cb.txt", dependencies = listOf("g-cycle-a"),
        )
        val cycleErrors = JobScheduler().validateInput(listOf(cycleA, cycleB))
        assertTrue(cycleErrors.any { it.code == JobValidationCode.DEPENDENCY_CYCLE })
        val cycleRun = JobScheduler().run(listOf(cycleA, cycleB), StageExecutor { fail("must not run") })
        assertEquals(ScheduleStopReason.INVALID_INPUT, cycleRun.stopReason)
    }

    @Test
    fun combinedGroupAndJobDependenciesCannotFormACycle() = runBlocking {
        val groupA = AtomicJobGroup(
            id = "g-combined-a",
            kind = JobKind.UPLOAD,
            jobs = listOf(
                TransferJob(
                    id = "j-combined-a",
                    kind = JobKind.UPLOAD,
                    pathKey = key("comb-a.txt"),
                ),
            ),
            dependencies = listOf("g-combined-b"),
        )
        val groupB = AtomicJobGroup(
            id = "g-combined-b",
            kind = JobKind.UPLOAD,
            jobs = listOf(
                TransferJob(
                    id = "j-combined-b",
                    kind = JobKind.UPLOAD,
                    pathKey = key("comb-b.txt"),
                    dependencies = listOf("j-combined-a"),
                ),
            ),
        )
        val errors = JobScheduler().validateInput(listOf(groupA, groupB))
        assertTrue(errors.any { it.code == JobValidationCode.DEPENDENCY_CYCLE })
    }

    @Test
    fun serialBarrierSeparatesParallelSlicesAndRespectsDependencies() = runBlocking {
        val u1 = group("g-bar-u1", JobKind.UPLOAD, "bu1.txt")
        val d1 = group("g-bar-d1", JobKind.DOWNLOAD, "bd1.txt")
        val serial = group("g-bar-s", JobKind.DELETE_REMOTE, "bs.txt")
        val u2 = group(
            "g-bar-u2", JobKind.UPLOAD, "bu2.txt", dependencies = listOf("g-bar-s"),
        )
        val d2 = group("g-bar-d2", JobKind.DOWNLOAD, "bd2.txt")
        val groups = listOf(u1, d1, serial, u2, d2)
        val firstIds = setOf(u1.id, d1.id)
        val parallelStarted = AtomicInteger(0)
        val bothFirstStarted = CompletableDeferred<Unit>()
        val serialStarted = CompletableDeferred<Unit>()
        val serialCommitted = AtomicBoolean(false)
        val releaseFirst = CompletableDeferred<Unit>()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val violations = Collections.synchronizedList(mutableListOf<String>())

        val executor = StageExecutor { ctx ->
            val id = ctx.group.id
            if (ctx.stageIndex == 0) {
                events += "start:$id"
                when {
                    id in firstIds -> {
                        if (parallelStarted.incrementAndGet() == 2) bothFirstStarted.complete(Unit)
                    }
                    id == serial.id -> {
                        if (parallelStarted.get() != 2) violations += "serial started before prior slice"
                    }
                    else -> {
                        if (!serialCommitted.get()) violations += "later slice started before serial commit"
                    }
                }
            }
            if (id in firstIds && (ctx.stage.kind == StageKind.UPLOAD ||
                    ctx.stage.kind == StageKind.DOWNLOAD)
            ) {
                releaseFirst.await()
            }
            yield()
            if (ctx.stage.kind == StageKind.COMMIT) {
                events += "commit:$id"
                if (id == serial.id) serialCommitted.set(true)
            }
        }
        val scheduler = JobScheduler(
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 2),
        )
        val run = async { scheduler.run(groups, executor) }
        withTimeout(5_000) { bothFirstStarted.await() }
        assertNull(withTimeoutOrNull(150) { serialStarted.await() })
        releaseFirst.complete(Unit)
        val result = withTimeout(5_000) { run.await() }

        assertTrue(violations.toString(), violations.isEmpty())
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertTrue(events.indexOf("start:${serial.id}") > events.indexOf("commit:${u1.id}"))
        assertTrue(events.indexOf("start:${serial.id}") > events.indexOf("commit:${d1.id}"))
        assertTrue(events.indexOf("start:${u2.id}") > events.indexOf("commit:${serial.id}"))
        assertTrue(events.indexOf("start:${d2.id}") > events.indexOf("commit:${serial.id}"))
    }

    // ---- Fair lane admission and queue stats --------------------------------

    @Test
    fun fairLaneAdmissionPreventsDownloadStarvationBehindLargeUploadBacklog() = runBlocking {
        val uploadCount = 100
        val uploads = uploadGroups("fair-u", uploadCount)
        val downloads = downloadGroups("fair-d", 2)
        val groups = uploads + downloads
        val activeUploads = AtomicInteger(0)
        val maxActiveUploads = AtomicInteger(0)
        val uploadsInStage = AtomicInteger(0)
        val uploadsWhenBothDownloadsStarted = AtomicInteger(-1)
        val downloadsStarted = AtomicInteger(0)
        val bothDownloadsStarted = CompletableDeferred<Unit>()

        val executor = StageExecutor { ctx ->
            when (ctx.stage.kind) {
                StageKind.UPLOAD -> {
                    uploadsInStage.incrementAndGet()
                    val now = activeUploads.incrementAndGet()
                    maxActiveUploads.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    try {
                        bothDownloadsStarted.await()
                    } finally {
                        activeUploads.decrementAndGet()
                    }
                }
                StageKind.DOWNLOAD -> {
                    val count = downloadsStarted.incrementAndGet()
                    if (count == 2) {
                        uploadsWhenBothDownloadsStarted.set(uploadsInStage.get())
                        bothDownloadsStarted.complete(Unit)
                    }
                    yield()
                }
                else -> Unit
            }
        }
        val scheduler = JobScheduler(
            options = SchedulerOptions(
                uploadWorkers = 2,
                downloadWorkers = 1,
                maxQueuedGroups = 4,
            ),
        )
        val result = withTimeout(10_000) { scheduler.run(groups, executor) }
        assertTrue(result.allSucceeded)
        assertEquals(2, downloadsStarted.get())
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertTrue(
            "downloads must start before the upload backlog is admitted",
            uploadsWhenBothDownloadsStarted.get() in 1..2,
        )
        assertTrue(maxActiveUploads.get() <= 2)
        assertTrue(result.peakQueuedGroups <= 4)
    }

    @Test
    fun admissionTrackerCancelledReservationNeverDecrementsQueuedBelowZero() {
        val tracker = SchedulerAdmissionTracker(capacity = 1)
        assertTrue(tracker.admission.tryReceive().isSuccess)
        tracker.onReservationCancelled() // before any onEnqueued
        assertEquals(0, tracker.queued())
        assertEquals(0, tracker.peak())
        assertTrue("cancelled reservation must return its token", tracker.admission.tryReceive().isSuccess)
        tracker.onEnqueued()
        assertEquals(1, tracker.queued())
        assertEquals(1, tracker.peak())
        tracker.onDequeued()
        assertEquals(0, tracker.queued())
        assertEquals(1, tracker.peak())
        assertTrue("dequeue must return its token", tracker.admission.tryReceive().isSuccess)
    }

    // ---- Hook isolation / lifecycle consistency -----------------------------

    @Test
    fun hookExceptionsAreIsolatedAndRecordedWithoutChangingCommittedResults() = runBlocking {
        // Ordinary exceptions from afterStage (including during COMMIT) and
        // afterGroup must not change committed outcomes or abort other groups.
        run {
            val groups = uploadGroups("hk-iso", 2)
            val hooks = SchedulerHooks(
                afterStage = { result ->
                    if (result.context.stage.kind == StageKind.COMMIT) {
                        throw IllegalStateException("after-commit-hook-fail")
                    }
                    throw IllegalStateException("after-stage-hook-fail")
                },
                afterGroup = { throw IllegalStateException("after-group-hook-fail") },
            )
            val result = JobScheduler().run(groups, StageExecutor.NO_OP, hooks = hooks)
            assertTrue(result.allSucceeded)
            assertEquals(0, result.failed)
            assertEquals(ScheduleStopReason.NONE, result.stopReason)
            for (r in result.results) {
                assertEquals(GroupStatus.SUCCEEDED, r.status)
                assertEquals(GroupOutcome.COMMITTED, r.outcome)
                assertEquals(listOf(StageKind.COMMIT), r.committedStages)
                assertEquals(JobStage.DONE, r.lifecycleStage)
                assertNull(r.failure)
            }
            val afterStageFailures = result.hookFailures.filter { it.hook == HookKind.AFTER_STAGE }
            assertEquals(groups.size * 4, afterStageFailures.size)
            assertTrue(afterStageFailures.any {
                it.stageKind == StageKind.COMMIT && it.message.contains("after-commit-hook-fail")
            })
            assertEquals(
                2,
                result.hookFailures.count { it.hook == HookKind.AFTER_GROUP },
            )
        }

        // Synthetic TimeoutCancellationException from hooks during an active
        // run is isolated (not treated as caller cancellation).
        run {
            val groups = uploadGroups("hk-timeout", 2)
            val hooks = SchedulerHooks(
                afterStage = { result ->
                    if (result.context.groupIndex == 0 && result.context.stage.kind == StageKind.COMMIT) {
                        withTimeout(1) { delay(100) }
                    }
                },
                afterGroup = { result ->
                    if (result.groupIndex == 0) withTimeout(1) { delay(100) }
                },
            )
            val result = JobScheduler().run(groups, StageExecutor.NO_OP, hooks = hooks)
            assertTrue(result.allSucceeded)
            assertEquals(ScheduleStopReason.NONE, result.stopReason)
            assertTrue(
                result.hookFailures.any {
                    it.hook == HookKind.AFTER_STAGE &&
                        it.error is TimeoutCancellationException
                },
            )
            assertTrue(
                result.hookFailures.any {
                    it.hook == HookKind.AFTER_GROUP &&
                        it.error is TimeoutCancellationException
                },
            )
        }

        // beforeStage TimeoutCancellationException while active fails only
        // that stage/group and leaves later groups running.
        run {
            val groups = uploadGroups("hk-before", 2)
            val hooks = SchedulerHooks(
                beforeStage = { ctx ->
                    if (ctx.groupIndex == 0 && ctx.stageIndex == 0) {
                        withTimeout(1) { delay(100) }
                    }
                },
            )
            val result = JobScheduler().run(groups, StageExecutor.NO_OP, hooks = hooks)
            assertEquals(GroupStatus.FAILED, result.results[0].status)
            assertEquals(0, result.results[0].completedStages)
            assertEquals("TimeoutCancellationException", result.results[0].failure?.errorClassName)
            assertEquals(GroupStatus.SUCCEEDED, result.results[1].status)
            assertEquals(ScheduleStopReason.NONE, result.stopReason)
            assertTrue(
                result.hookFailures.any {
                    it.hook == HookKind.BEFORE_STAGE &&
                        it.error is TimeoutCancellationException
                },
            )
        }

        // Real caller cancellation while an afterGroup hook is suspended still
        // propagates out of run().
        run {
            val hookEntered = CompletableDeferred<Unit>()
            val group = group("g-hook-cancel", JobKind.UPLOAD, "hook-cancel.txt")
            val scheduler = JobScheduler()
            val job = launch {
                scheduler.run(
                    listOf(group),
                    StageExecutor.NO_OP,
                    hooks = SchedulerHooks(
                        afterGroup = {
                            hookEntered.complete(Unit)
                            awaitCancellation()
                        },
                    ),
                )
            }
            withTimeout(5_000) { hookEntered.await() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        }
    }

    @Test
    fun afterGroupRunsExactlyOnceForEveryGroupIncludingImplicitAndInvalid() = runBlocking {
        // Pause during first group leaves second group implicitly skipped.
        run {
            val control = MutableControl()
            val groups = uploadGroups("ag-p", 2)
            val reported = Collections.synchronizedList(mutableListOf<GroupResult>())
            val hooks = SchedulerHooks(afterGroup = { reported += it })
            val executor = StageExecutor { ctx ->
                if (ctx.groupIndex == 0 && ctx.stageIndex == 0) {
                    control.current = SchedulerControlState.PAUSED
                }
            }
            val result = JobScheduler().run(groups, executor, control, hooks)
            assertEquals(result.results, reported)
            assertEquals(2, reported.size)
            assertEquals(
                listOf(GroupStatus.CANCELLED, GroupStatus.SKIPPED),
                reported.map { it.status },
            )
        }
        // Explicit cancel before start fills both implicitly as CANCELLED.
        run {
            val groups = uploadGroups("ag-c", 2)
            val reported = Collections.synchronizedList(mutableListOf<GroupResult>())
            val result = JobScheduler().run(
                groups,
                StageExecutor { fail("must not run") },
                MutableControl(SchedulerControlState.CANCELLED),
                SchedulerHooks(afterGroup = { reported += it }),
            )
            assertEquals(result.results, reported)
            assertEquals(listOf(GroupStatus.CANCELLED, GroupStatus.CANCELLED), reported.map { it.status })
        }
        // Dependency-blocked group reports afterGroup too.
        run {
            val failing = group("ag-fail", JobKind.UPLOAD, "ag-f.txt")
            val blocked = group(
                "ag-blocked", JobKind.UPLOAD, "ag-b.txt", dependencies = listOf("ag-fail"),
            )
            val reported = Collections.synchronizedList(mutableListOf<GroupResult>())
            val result = JobScheduler().run(
                listOf(failing, blocked),
                StageExecutor { ctx ->
                    if (ctx.group.id == failing.id && ctx.stage.kind == StageKind.UPLOAD) {
                        throw IllegalStateException("blocked dep")
                    }
                },
                hooks = SchedulerHooks(afterGroup = { reported += it }),
            )
            assertEquals(result.results, reported)
            assertEquals(
                listOf(ScheduleStopReason.DEPENDENCY_FAILED),
                reported.filter { it.status == GroupStatus.SKIPPED }.map { it.stopReason },
            )
        }
        // Invalid input still invokes afterGroup once per skipped result.
        run {
            val duplicateIds = listOf(
                group("same-hook-id", JobKind.UPLOAD, "h1.txt"),
                group("same-hook-id", JobKind.UPLOAD, "h2.txt"),
            )
            val reported = Collections.synchronizedList(mutableListOf<GroupResult>())
            val result = JobScheduler().run(
                duplicateIds,
                StageExecutor { fail("must not run") },
                hooks = SchedulerHooks(afterGroup = { reported += it }),
            )
            assertEquals(ScheduleStopReason.INVALID_INPUT, result.stopReason)
            assertEquals(result.results, reported)
            assertEquals(2, reported.size)
        }
        // Unreachable caller-cancelled stop reason was removed (caller
        // cancellation propagates as an exception).
        assertTrue(ScheduleStopReason.entries.none { it.name == "CALLER_CANCELLED" })
    }

    // ---- Instance-level caps, determinism, failure isolation, scale ---------

    @Test
    fun instanceWorkerCapsApplyAcrossConcurrentRuns() = runBlocking {
        // Upload cap shared across two concurrent run() calls.
        run {
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val executor = StageExecutor { ctx ->
                if (ctx.stage.kind == StageKind.UPLOAD) {
                    val now = active.incrementAndGet()
                    maxActive.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    if (now == 1) firstStarted.complete(Unit)
                    if (now >= 2) secondEntered.complete(Unit)
                    try {
                        gate.await()
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
            val scheduler = JobScheduler(
                options = SchedulerOptions(uploadWorkers = 1, downloadWorkers = 1),
            )
            val runA = async { scheduler.run(uploadGroups("ic-a", 1), executor) }
            val runB = async { scheduler.run(uploadGroups("ic-b", 1), executor) }
            withTimeout(5_000) { firstStarted.await() }
            assertNull(withTimeoutOrNull(150) { secondEntered.await() })
            gate.complete(Unit)
            val resultA = withTimeout(5_000) { runA.await() }
            val resultB = withTimeout(5_000) { runB.await() }
            assertTrue(resultA.allSucceeded)
            assertTrue(resultB.allSucceeded)
            assertEquals(1, maxActive.get())
        }
        // Download cap shared across two concurrent run() calls.
        run {
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val executor = StageExecutor { ctx ->
                if (ctx.stage.kind == StageKind.DOWNLOAD) {
                    val now = active.incrementAndGet()
                    maxActive.accumulateAndGet(now, { a, b -> maxOf(a, b) })
                    if (now == 1) firstStarted.complete(Unit)
                    if (now >= 2) secondEntered.complete(Unit)
                    try {
                        gate.await()
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
            val scheduler = JobScheduler(
                options = SchedulerOptions(uploadWorkers = 1, downloadWorkers = 1),
            )
            val runA = async { scheduler.run(downloadGroups("ic-da", 1), executor) }
            val runB = async { scheduler.run(downloadGroups("ic-db", 1), executor) }
            withTimeout(5_000) { firstStarted.await() }
            assertNull(withTimeoutOrNull(150) { secondEntered.await() })
            gate.complete(Unit)
            val resultA = withTimeout(5_000) { runA.await() }
            val resultB = withTimeout(5_000) { runB.await() }
            assertTrue(resultA.allSucceeded)
            assertTrue(resultB.allSucceeded)
            assertEquals(1, maxActive.get())
        }
    }

    @Test
    fun continueFirstFailureIsDeterministicByInputOrderAndParallelContinueIsolates() = runBlocking {
        // Group 1 fails first chronologically; CONTINUE still reports the
        // lowest input index failure deterministically; FAIL_FAST reports the
        // failure that triggered the stop.
        val continueGroups = uploadGroups("ffc", 2)
        val group1Failed = CompletableDeferred<Unit>()
        val continueExecutor = StageExecutor { ctx ->
            if (ctx.stage.kind == StageKind.UPLOAD) {
                if (ctx.groupIndex == 1) {
                    try {
                        throw IllegalStateException("fail-1")
                    } finally {
                        group1Failed.complete(Unit)
                    }
                } else if (ctx.groupIndex == 0) {
                    group1Failed.await()
                    delay(50)
                    throw IllegalStateException("fail-0")
                }
            }
        }
        val continueResult = JobScheduler(
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 1),
        ).run(continueGroups, continueExecutor)
        assertEquals(2, continueResult.failed)
        assertEquals(ScheduleStopReason.NONE, continueResult.stopReason)
        assertEquals(continueGroups[0].id, continueResult.firstFailure?.groupId)
        assertEquals("fail-0", continueResult.firstFailure?.message)

        val failFastGroups = uploadGroups("fff", 2)
        val failFastGroup1Failed = CompletableDeferred<Unit>()
        val failFastExecutor = StageExecutor { ctx ->
            if (ctx.stage.kind == StageKind.UPLOAD) {
                if (ctx.groupIndex == 1) {
                    try {
                        throw IllegalStateException("fail-fast-1")
                    } finally {
                        failFastGroup1Failed.complete(Unit)
                    }
                } else if (ctx.groupIndex == 0) {
                    failFastGroup1Failed.await()
                    delay(50)
                    throw IllegalStateException("fail-fast-0")
                }
            }
        }
        val failFastResult = JobScheduler(
            options = SchedulerOptions(
                uploadWorkers = 2,
                downloadWorkers = 1,
                failurePolicy = FailurePolicy.FAIL_FAST,
            ),
        ).run(failFastGroups, failFastExecutor)
        assertEquals(ScheduleStopReason.FAIL_FAST, failFastResult.stopReason)
        assertEquals(failFastGroups[1].id, failFastResult.firstFailure?.groupId)
        assertEquals("fail-fast-1", failFastResult.firstFailure?.message)

        // Parallel CONTINUE isolates one failure without losing other work.
        val uploads = uploadGroups("pc-u", 3)
        val downloads = downloadGroups("pc-d", 2)
        val parallelGroups = uploads + downloads
        val parallelExecutor = StageExecutor { ctx ->
            if (ctx.group.id == uploads[1].id && ctx.stage.kind == StageKind.UPLOAD) {
                throw IllegalStateException("one parallel failure")
            }
            yield()
        }
        val parallelResult = JobScheduler(
            options = SchedulerOptions(uploadWorkers = 2, downloadWorkers = 2),
        ).run(parallelGroups, parallelExecutor)
        assertEquals(ScheduleStopReason.NONE, parallelResult.stopReason)
        assertEquals(1, parallelResult.failed)
        assertEquals(4, parallelResult.succeeded)
        assertEquals(GroupStatus.FAILED, parallelResult.results[1].status)
        assertEquals(parallelGroups.map { it.id }, parallelResult.results.map { it.groupId })
        assertEquals(uploads[1].id, parallelResult.firstFailure?.groupId)
    }

    @Test
    fun schedulerHandlesTenThousandGroupsAndDeepValidationIteratively() = runBlocking {
        val count = 10_000
        val groups = (0 until count).map { index ->
            group("g-scale-$index", JobKind.UPLOAD, "scale/f$index.txt")
        }
        val startNanos = System.nanoTime()
        val result = JobScheduler(options = SchedulerOptions()).run(groups, StageExecutor.NO_OP)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertTrue(result.allSucceeded)
        assertEquals(count, result.results.size)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertEquals(0, result.failed)
        assertTrue("10k scheduler run took ${elapsedMs}ms", elapsedMs < 20_000)

        val chainCount = 5_000
        val chain = (0 until chainCount).map { index ->
            group(
                "g-chain-$index",
                JobKind.UPLOAD,
                "chain/f$index.txt",
                dependencies = if (index == 0) emptyList() else listOf("g-chain-${index - 1}"),
            )
        }
        val chainErrors = JobScheduler().validateInput(chain)
        assertTrue(chainErrors.isEmpty())
    }
}
