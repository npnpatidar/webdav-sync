package com.webdavsync.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.sync.ScheduleEvaluator
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object SyncScheduler {

    const val PERIODIC_WORK_NAME = "webdav-sync-periodic"
    /** One-time catch-up check enqueued by the boot/package/time/timezone receiver. */
    const val CATCH_UP_WORK_NAME = "webdav-sync-catch-up"
    /** Unique immediate retry/resume worker enqueued by notification actions. */
    const val RETRY_WORK_NAME = "webdav-sync-retry"
    /** Prefix for per-request immediate automation workers (broadcasts / confirmed deep links). */
    const val AUTOMATION_WORK_NAME = "webdav-sync-automation"
    const val AUTOMATION_WORK_TAG = "automation-sync"
    /** Short linear backoff for automation helpers that hit the SyncEngine mutex. */
    const val AUTOMATION_BACKOFF_SECONDS = 15L
    /** Upper bound for awaiting WorkManager enqueue completion before auditing failure. */
    const val AUTOMATION_ENQUEUE_TIMEOUT_MS = 5_000L
    /**
     * Every accepted automation request gets its own unique work name (prefix +
     * random token) and KEEP policy. There is no dependency chain, so an
     * earlier run's failure/cancellation/busy result can never cancel or drop
     * a later queued automation request. Pending requests that overlap are
     * serialized by SyncEngine's process-wide run mutex and the automation
     * worker retries while busy (no max-deferral skip). Completed unique-work
     * history is pruned opportunistically on later enqueues.
     */
    val AUTOMATION_WORK_POLICY: ExistingWorkPolicy = ExistingWorkPolicy.KEEP

    /** Pure per-request unique work name helper (JVM-testable). */
    fun automationWorkName(token: String): String = "$AUTOMATION_WORK_NAME-$token"

    /** Fresh opaque token so distinct requests never share a unique work name. */
    fun newAutomationToken(): String = UUID.randomUUID().toString()
    const val MIN_PERIODIC_INTERVAL_MINUTES = 15
    /** Defensive upper bound for corrupt legacy scheduleHours values (1 year). */
    const val MAX_PERIODIC_INTERVAL_MINUTES = 365 * 24 * 60

    /**
     * Pure scheduling plan (JVM-testable). WorkManager periodic work cannot
     * run more often than every 15 minutes, so every scheduled source is
     * clamped to >= 15 min and to [MAX_PERIODIC_INTERVAL_MINUTES]:
     * - legacy scheduleHours N -> N*60 minutes (Long math, defensive clamp);
     * - scheduleSpec with ANY calendar restriction (cron, weekdays, windows)
     *   -> 15 minutes; a fixed long interval would otherwise run at a fixed
     *   phase that can permanently miss narrow windows or allowed weekdays;
     * - scheduleSpec with only intervalMinutes (no calendar restrictions) ->
     *   that interval (minimum 15), so e.g. interval 60 ticks every 60 min;
     * - scheduleSpec with only skipIfRecentMinutes/no fields -> 15 minutes so
     *   the worker can check eligibility on each periodic tick.
     *
     * A non-null scheduleSpec governs its scope instead of scheduleHours. An
     * invalid scheduleSpec is not scheduled (avoiding a noisy worker); the
     * UI/validation should surface its errors before saving.
     */
    data class Plan(
        val scheduled: Boolean,
        val intervalMinutes: Int,
        val requireNetworkConnected: Boolean,
        val requiresCharging: Boolean,
    )

    private data class Source(
        val intervalMinutes: Int,
        val networkMode: NetworkMode,
        val chargingOnly: Boolean,
    )

    fun plan(settings: AppSettings, rules: List<FolderRule>): Plan {
        val sources = mutableListOf<Source>()
        val globalSpec = settings.scheduleSpec
        val globalScheduled = if (globalSpec != null) {
            ScheduleEvaluator.validate(globalSpec).isEmpty()
        } else {
            settings.scheduleHours > 0
        }
        if (globalScheduled) {
            sources += Source(
                intervalMinutes = sourceIntervalMinutes(settings.scheduleHours, globalSpec),
                networkMode = settings.networkMode,
                chargingOnly = settings.chargingOnly,
            )
        }
        rules.filter { it.enabled && it.perFolderConditions }.forEach { rule ->
            val spec = rule.scheduleSpec
            val scheduled = if (spec != null) {
                ScheduleEvaluator.validate(spec).isEmpty()
            } else {
                rule.scheduleHours > 0
            }
            if (scheduled) {
                sources += Source(
                    intervalMinutes = sourceIntervalMinutes(rule.scheduleHours, spec),
                    networkMode = rule.networkMode,
                    chargingOnly = rule.chargingOnly,
                )
            }
        }
        if (sources.isEmpty()) {
            return Plan(
                scheduled = false,
                intervalMinutes = 0,
                requireNetworkConnected = false,
                requiresCharging = false,
            )
        }
        val intervalMinutes = sources.minOf { it.intervalMinutes }
            .coerceAtLeast(MIN_PERIODIC_INTERVAL_MINUTES)
        val anyNetwork = sources.any { it.networkMode == NetworkMode.ANY_NETWORK }
        val anyNotCharging = sources.any { !it.chargingOnly }
        return Plan(
            scheduled = true,
            intervalMinutes = intervalMinutes,
            requireNetworkConnected = anyNetwork,
            requiresCharging = !anyNotCharging,
        )
    }

    private fun sourceIntervalMinutes(scheduleHours: Int, spec: ScheduleSpec?): Int {
        if (spec == null) {
            // Long math prevents Int overflow for corrupt large scheduleHours
            // values; clamp to WorkManager's valid periodic interval range.
            val minutes = scheduleHours.coerceAtLeast(0).toLong() * 60L
            return minutes.coerceIn(
                MIN_PERIODIC_INTERVAL_MINUTES.toLong(),
                MAX_PERIODIC_INTERVAL_MINUTES.toLong(),
            ).toInt()
        }
        // Any calendar restriction must be checked on a bounded cadence rather
        // than the full interval (a 24h interval + 09:00-10:00 window would
        // otherwise miss the window forever due to fixed periodic phase).
        if (!spec.cron.isNullOrBlank() || spec.weekdays.isNotEmpty() || spec.windows.isNotEmpty()) {
            return MIN_PERIODIC_INTERVAL_MINUTES
        }
        spec.intervalMinutes?.let {
            return it.coerceIn(MIN_PERIODIC_INTERVAL_MINUTES, MAX_PERIODIC_INTERVAL_MINUTES)
        }
        return MIN_PERIODIC_INTERVAL_MINUTES
    }

    private fun constraintsFor(plan: Plan): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(
                if (plan.requireNetworkConnected) NetworkType.CONNECTED else NetworkType.UNMETERED,
            )
            .setRequiresCharging(plan.requiresCharging)
            // Don't start downloads/uploads when the device reports low storage.
            .setRequiresStorageNotLow(true)
            .build()

    /**
     * (Re)schedule periodic sync from [settings] and [rules]; no scheduled
     * source cancels the periodic work (manual insta-sync only). WorkManager
     * enforces network + charging; the finer per-rule conditions are checked
     * inside SyncWorker. ExistingPeriodicWorkPolicy.UPDATE reconfigures the
     * interval/constraints whenever rules/settings change.
     */
    fun schedule(context: Context, settings: AppSettings, rules: List<FolderRule> = emptyList()) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val plan = plan(settings, rules)
        // A one-time catch-up was enqueued under the previous schedule/constraints;
        // cancel it so it cannot wake up after switching to manual-only or after
        // schedule changes. The reschedule receiver explicitly enqueues a fresh
        // catch-up afterwards when still scheduled.
        workManager.cancelUniqueWork(CATCH_UP_WORK_NAME)
        if (!plan.scheduled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        // Relax WorkManager constraints only when an active scheduled source
        // allows it; stricter per-folder conditions are checked in SyncWorker.
        val constraints = constraintsFor(plan)
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            plan.intervalMinutes.toLong(), TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            // Battery-deferred runs retry in 30 min linear backoff, not the
            // 30 s exponential default that would wake the device repeatedly.
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    /**
     * Enqueues an immediate one-time catch-up check in addition to periodic
     * rescheduling (boot/package/time/timezone changes). Uses a unique work
     * name with ExistingWorkPolicy.KEEP so repeated broadcasts do not stack
     * duplicate catch-up jobs; SyncEngine's mutex also prevents overlapping
     * syncs with a running periodic/manual job (busy runs retry with backoff).
     * Same constraints/backoff policy as periodic work; only enqueued when a
     * valid scheduled source exists.
     */
    fun scheduleCatchUp(context: Context, settings: AppSettings, rules: List<FolderRule> = emptyList()) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val plan = plan(settings, rules)
        if (!plan.scheduled) {
            workManager.cancelUniqueWork(CATCH_UP_WORK_NAME)
            return
        }
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraintsFor(plan))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniqueWork(CATCH_UP_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Pure policy for notification Retry/Resume actions: user-initiated, so
     * the worker runs with the manual flag (bypassing schedule/battery/network
     * condition gates, including paused/manual-only/failed rules) and only
     * relaxed immediate constraints (any connected network, storage not low;
     * charging not required). Completed records remain persisted so the run
     * resumes remaining work instead of re-transferring finished files.
     */
    data class RetryWorkPolicy(
        val manualInput: Boolean = true,
        val retryInput: Boolean = true,
        val requireNetworkConnected: Boolean = true,
        val requiresCharging: Boolean = false,
        val requiresStorageNotLow: Boolean = true,
    )

    val RETRY_WORK_POLICY = RetryWorkPolicy()

    /** Pure input flags for the notification Retry/Resume worker. */
    fun retryInputFlags(policy: RetryWorkPolicy = RETRY_WORK_POLICY): Map<String, Boolean> =
        mapOf(
            SyncWorker.KEY_MANUAL to policy.manualInput,
            SyncWorker.KEY_RETRY to policy.retryInput,
        )

    /**
     * Enqueues an immediate one-time worker for notification Retry/Resume
     * actions (AUTO-07). Sets KEY_MANUAL=true so WorkerGate deferrals
     * (NOT_DUE/MANUAL_ONLY/paused/error conditions) cannot block the user's
     * explicit action; uses CONNECTED (not UNMETERED) + storage-not-low
     * constraints so metered/manual-only configurations can run immediately.
     * Unique retry work name (no conflict with catch-up/periodic/manual work)
     * and ExistingWorkPolicy.KEEP so repeated taps do not stack jobs.
     */
    fun enqueueRetry(context: Context, settings: AppSettings, rules: List<FolderRule> = emptyList()) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val policy = RETRY_WORK_POLICY
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (policy.requireNetworkConnected) NetworkType.CONNECTED else NetworkType.UNMETERED,
            )
            .setRequiresCharging(policy.requiresCharging)
            .setRequiresStorageNotLow(policy.requiresStorageNotLow)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_MANUAL to policy.manualInput,
                    SyncWorker.KEY_RETRY to policy.retryInput,
                ),
            )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /** Cancels a pending notification-triggered retry/resume job (Cancel action). */
    fun cancelRetry(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(RETRY_WORK_NAME)
    }

    /** Pure input map for automation workers (ruleId blank/null = all enabled rules). */
    fun automationInputValues(
        ruleId: String?,
        bypassConditions: Boolean,
    ): Map<String, Any> = mapOf(
        SyncWorker.KEY_AUTOMATION to true,
        SyncWorker.KEY_RULE_ID to (ruleId ?: ""),
        SyncWorker.KEY_BYPASS_CONDITIONS to bypassConditions,
    )

    /**
     * Enqueues a one-time automation SyncWorker (AUTO-04). It is NOT marked
     * manual: the worker enforces RuleConditions unless bypassConditions is
     * explicitly true, while disabled rules and sync safety always apply.
     * Uses relaxed immediate constraints (any connected network, storage not
     * low) like retry work. Each accepted request is its own independent
     * unique work item (random token name, KEEP) with its own input data and a
     * 15 s linear retry backoff for busy/transient retries; there is no
     * dependency chain between requests and no application-level queue cap
     * (bounded only by WorkManager/system storage). SyncEngine's mutex plus the
     * worker's unbounded automation busy retry serialize overlapping runs.
     * Suspends off the main thread until WorkManager accepts the enqueue
     * (bounded timeout) and returns false on timeout/work-manager rejection or
     * exception, so callers only audit TRIGGERED after acceptance.
     */
    suspend fun enqueueAutomation(
        context: Context,
        ruleId: String?,
        bypassConditions: Boolean,
        token: String = newAutomationToken(),
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val workManager = WorkManager.getInstance(context.applicationContext)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresCharging(false)
                .setRequiresStorageNotLow(true)
                .build()
            val values = automationInputValues(ruleId, bypassConditions)
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(*values.entries.map { it.key to it.value }.toTypedArray()))
                .setConstraints(constraints)
                .addTag(AUTOMATION_WORK_TAG)
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    AUTOMATION_BACKOFF_SECONDS,
                    TimeUnit.SECONDS,
                )
                .build()
            val operation = workManager.enqueueUniqueWork(
                automationWorkName(token),
                AUTOMATION_WORK_POLICY,
                request,
            )
            val completed = withTimeoutOrNull(AUTOMATION_ENQUEUE_TIMEOUT_MS) {
                operation.await()
            }
            if (completed == null) {
                false
            } else {
                // Best-effort bounded cleanup of old finished unique work
                // entries; this request is still pending so it cannot be
                // pruned by this call.
                runCatching { workManager.pruneWork() }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}
