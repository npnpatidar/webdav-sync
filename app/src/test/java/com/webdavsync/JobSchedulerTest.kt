package com.webdavsync

import com.webdavsync.sync.AtomicJobGroup
import com.webdavsync.sync.DuplicateActivePathException
import com.webdavsync.sync.FailurePolicy
import com.webdavsync.sync.GroupResult
import com.webdavsync.sync.GroupStatus
import com.webdavsync.sync.JobGraphBuilder
import com.webdavsync.sync.JobKind
import com.webdavsync.sync.JobPlanInput
import com.webdavsync.sync.JobScope
import com.webdavsync.sync.JobStages
import com.webdavsync.sync.JobValidationCode
import com.webdavsync.sync.JobValidationException
import com.webdavsync.sync.JobScheduler
import com.webdavsync.sync.PathKey
import com.webdavsync.sync.PathLockRegistry
import com.webdavsync.sync.ScheduleResult
import com.webdavsync.sync.ScheduleStopReason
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        val release = CompletableDeferred<Unit>()
        val started = Collections.synchronizedList(mutableListOf<String>())

        val executor = StageExecutor { ctx ->
            if (ctx.stageIndex == 0) started += ctx.group.id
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
        yield()
        yield()
        assertEquals(listOf(groups[0].id), started.toList())
        release.complete(Unit)
        val result = run.await()
        assertTrue(result.allSucceeded)
        assertEquals(groups.map { it.id }, result.results.map { it.groupId })
        assertEquals("at most maxQueuedGroups=1 group may wait queued", 1, result.peakQueuedGroups)
    }

    // ---- Pause / cancel at stage boundaries --------------------------------

    @Test
    fun pauseAndCancelStopAtStageBoundaryWithoutAbortingActiveStage() = runBlocking {
        // Pause mid-stage: current stage finishes, next stage does not start.
        run {
            val control = MutableControl()
            val groups = uploadGroups("p", 2)
            val executed = mutableListOf<String>()
            val afterStage = mutableListOf<StageHookResult>()
            val executor = StageExecutor { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}"
                if (ctx.groupIndex == 0 && ctx.stageIndex == 1) {
                    control.current = SchedulerControlState.PAUSED
                }
                yield()
            }
            val hooks = SchedulerHooks(afterStage = { afterStage += it })
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control, hooks)

            assertEquals(ScheduleStopReason.PAUSED, result.stopReason)
            assertNull(result.firstFailure)
            assertEquals(listOf("${groups[0].id}#0", "${groups[0].id}#1"), executed)
            val first = result.results[0]
            assertEquals(GroupStatus.CANCELLED, first.status)
            assertEquals(2, first.completedStages)
            assertEquals(ScheduleStopReason.PAUSED, first.stopReason)
            val second = result.results[1]
            assertEquals(GroupStatus.SKIPPED, second.status)
            assertEquals(0, second.completedStages)
            assertEquals(ScheduleStopReason.PAUSED, second.stopReason)
            // The in-flight stage completed normally (no mid-stage abort).
            assertEquals(2, afterStage.size)
            assertTrue(afterStage.all { it.succeeded })
        }

        // Cancel mid-stage: same boundary behavior, waiting groups CANCELLED.
        run {
            val control = MutableControl()
            val groups = uploadGroups("c", 2)
            val executed = mutableListOf<String>()
            val executor = StageExecutor { ctx ->
                executed += "${ctx.group.id}#${ctx.stageIndex}"
                if (ctx.groupIndex == 0 && ctx.stageIndex == 1) {
                    control.current = SchedulerControlState.CANCELLED
                }
                yield()
            }
            val scheduler = JobScheduler(options = SchedulerOptions())
            val result = scheduler.run(groups, executor, control)
            assertEquals(ScheduleStopReason.CANCELLED, result.stopReason)
            assertEquals(listOf("${groups[0].id}#0", "${groups[0].id}#1"), executed)
            assertEquals(GroupStatus.CANCELLED, result.results[0].status)
            assertEquals(2, result.results[0].completedStages)
            assertEquals(ScheduleStopReason.CANCELLED, result.results[0].stopReason)
            assertEquals(GroupStatus.CANCELLED, result.results[1].status)
            assertEquals(ScheduleStopReason.CANCELLED, result.results[1].stopReason)
            assertEquals(2, result.cancelled)
            assertEquals(0, result.succeeded)
            assertEquals(0, result.failed)
            assertEquals(0, result.skipped)
            assertEquals(2, result.cancelled + result.succeeded + result.failed + result.skipped)
        }

        // Pause requested during the last (COMMIT) stage: group completes SUCCEEDED,
        // later groups are skipped.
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
            assertEquals(GroupStatus.SUCCEEDED, result.results[0].status)
            assertEquals(4, result.results[0].completedStages)
            assertEquals(GroupStatus.SKIPPED, result.results[1].status)
            assertEquals(4, executed.count { it.startsWith(groups[0].id) })
            assertTrue(executed.none { it.startsWith(groups[1].id) })
        }

        // Parallel active groups both reach their boundary after pause is set.
        run {
            val control = MutableControl()
            val groups = uploadGroups("par", 2)
            val gate = CompletableDeferred<Unit>()
            val bothInStage = CompletableDeferred<Unit>()
            val enteredStage = AtomicInteger(0)
            val executedStage2 = AtomicInteger(0)
            val executor = StageExecutor { ctx ->
                if (ctx.stageIndex == 2) executedStage2.incrementAndGet()
                if (ctx.stage.kind == StageKind.UPLOAD) {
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
            assertEquals(0, executedStage2.get())
            for (r in result.results) {
                assertEquals(GroupStatus.CANCELLED, r.status)
                assertEquals(2, r.completedStages)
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
    fun failFastParallelLetsActiveStageFinishAtBoundaryAndDoesNotAbortMidStage() = runBlocking {
        val groups = uploadGroups("ffp", 4)
        val bothInStage = CompletableDeferred<Unit>()
        val failSignal = CompletableDeferred<Unit>()
        val stage2OrLater = AtomicInteger(0)
        val executor = StageExecutor { ctx ->
            if (ctx.stageIndex >= 2) stage2OrLater.incrementAndGet()
            if (ctx.stage.kind == StageKind.UPLOAD) {
                if (ctx.groupIndex == 0) {
                    bothInStage.await()
                    failSignal.complete(Unit)
                    throw IllegalStateException("first parallel failure")
                } else if (ctx.groupIndex == 1) {
                    bothInStage.complete(Unit)
                    failSignal.await()
                    // stage finishes normally; stop happens before stage 2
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
        assertEquals(GroupStatus.CANCELLED, result.results[1].status)
        assertEquals(2, result.results[1].completedStages)
        assertEquals(ScheduleStopReason.FAIL_FAST, result.results[1].stopReason)
        assertEquals(GroupStatus.SKIPPED, result.results[2].status)
        assertEquals(GroupStatus.SKIPPED, result.results[3].status)
        assertEquals(0, stage2OrLater.get())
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
    }
}
