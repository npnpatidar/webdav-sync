package com.webdavsync.worker

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.webdavsync.automation.AutomationAction
import com.webdavsync.automation.AutomationAudit
import com.webdavsync.automation.AutomationCaller
import com.webdavsync.automation.AutomationWorkerInput
import com.webdavsync.automation.AutomationWorkerInputParser
import com.webdavsync.automation.AutomationWorkerInputResult
import com.webdavsync.automation.AutomationWorkerKeys
import com.webdavsync.automation.AutomationWorkerPlan
import com.webdavsync.automation.AutomationWorkerPlanner
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.Store
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.ActiveTransfer
import com.webdavsync.sync.ActiveTransferSnapshot
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.ScheduleEvaluator
import com.webdavsync.sync.SyncConstraints
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.TransferSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Pure worker result mapping (unit-testable on the JVM). */
object WorkerDecision {
    enum class Outcome { SUCCESS, RETRY, FAILURE }

    fun decide(
        summary: RunSummary,
        runAttemptCount: Int,
        automation: Boolean = false,
    ): Outcome = when {
        // Safety-blocked runs with no other errors already logged an
        // actionable error and made no destructive changes; return success so
        // WorkManager does not retry and flood logs/notifications. Mixed
        // safety-blocked + retryable errors fall through to normal retry logic
        // (a consumed one-shot approval cannot be replayed).
        summary.safetyBlocked && summary.errors == 0 -> Outcome.SUCCESS
        // Cooperative pause/cancel stops at a safe boundary: treat as success
        // so the periodic schedule stays intact; Resume/Retry enqueues a fresh
        // immediate one-time worker separately.
        summary.paused || summary.cancelled -> Outcome.SUCCESS
        // Automation requests are independent accepted requests, not periodic
        // ticks: busy must never turn into SUCCESS and silently drop the
        // request. Retry with the worker's short backoff until the mutex is
        // free (user/task cancellation still cancels the WorkManager job).
        summary.skippedBusy -> when {
            automation -> Outcome.RETRY
            runAttemptCount < MAX_DEFERRALS -> Outcome.RETRY
            else -> Outcome.SUCCESS
        }
        // Quota-blocked uploads need user action (free server space or adjust
        // files); retrying cannot fix server quota. Pure quota failures with no
        // completed transfers fail immediately without WorkManager backoff
        // churn. Mixed errors still use the bounded retry below.
        summary.errors > 0 && summary.uploaded == 0 && summary.downloaded == 0 &&
            summary.quotaBlockedUploads > 0 && summary.quotaBlockedUploads >= summary.errors ->
            Outcome.FAILURE
        // Automation requests have independent work items, so a real sync
        // error still retries only boundedly and cannot cancel other requests.
        summary.errors > 0 && summary.uploaded == 0 && summary.downloaded == 0 ->
            if (runAttemptCount < MAX_DEFERRALS) Outcome.RETRY else Outcome.FAILURE
        else -> Outcome.SUCCESS
    }

    /** Battery gate deferral: retry twice with backoff, then let the next period run. */
    fun decideDeferred(runAttemptCount: Int): Outcome =
        if (runAttemptCount < MAX_DEFERRALS) Outcome.RETRY else Outcome.FAILURE

    const val MAX_DEFERRALS = 2
}

/**
 * Pure scheduled-run gating (unit-testable on the JVM): maps rule statuses
 * into either the eligible rule ids to run or the blocked rules to defer.
 */
object WorkerGate {
    /** Manual/retry user actions bypass schedule/battery/network gates entirely. */
    fun requiresScheduleGate(manual: Boolean): Boolean = !manual

    data class Decision(
        val eligibleRuleIds: Set<String>,
        val blocked: List<Pair<FolderRule, RuleConditions.Status>>,
        /** Eligible ids ordered by priority descending, ties in stored rule order. */
        val orderedEligibleRuleIds: List<String> = eligibleRuleIds.toList(),
    ) {
        val hasEligible: Boolean get() = eligibleRuleIds.isNotEmpty()
    }

    fun evaluate(
        rules: List<FolderRule>,
        logs: List<SyncLogEntry>,
        settings: AppSettings,
        batteryPercent: Int,
        charging: Boolean,
        network: RuleConditions.NetworkSnapshot,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Decision {
        val lastRuns = RuleConditions.latestRunByRule(logs, nowMs)
        val evaluated = rules.filter { it.enabled }.map { rule ->
            rule to RuleConditions.status(
                rule = rule,
                settings = settings,
                lastRunAtMs = lastRuns[rule.id],
                nowMs = nowMs,
                batteryPercent = batteryPercent,
                charging = charging,
                network = network,
                zone = zone,
            )
        }
        val orderedEligible = evaluated.withIndex()
            .filter { it.value.second == RuleConditions.Status.ELIGIBLE }
            .sortedWith(
                compareByDescending<IndexedValue<Pair<FolderRule, RuleConditions.Status>>> {
                    ScheduleEvaluator.effectivePriority(it.value.first.priority)
                }.thenBy { it.index },
            )
            .map { it.value.first.id }
        val eligible = orderedEligible.toSet()
        // Only genuine transient deferrals (NETWORK/VPN/BATTERY/POWER_SAVE/
        // THERMAL/SPEED) block/retry/log DEFERRED. Routine schedule states and
        // INVALID_SCHEDULE are excluded by isDeferralStatus, so a tick with no
        // eligible rules returns success with no log/backoff churn.
        val blocked = if (eligible.isEmpty()) {
            evaluated.filter { (_, status) -> RuleConditions.isDeferralStatus(status) }
        } else {
            emptyList()
        }
        return Decision(eligible, blocked, orderedEligible)
    }
}

/**
 * Pure deferred-log attribution (unit-testable on the JVM). Keeps the
 * app-level summary log while also emitting one DEFERRED log per blocked
 * folder rule so per-rule health/inspector shows Deferred.
 */
object WorkerDeferrals {
    data class Notice(val ruleId: String?, val title: String, val message: String)

    fun notices(
        blocked: List<Pair<FolderRule, RuleConditions.Status>>,
        settings: AppSettings,
        runAttemptCount: Int,
    ): List<Notice> {
        if (blocked.isEmpty()) return emptyList()
        val next = when (WorkerDecision.decideDeferred(runAttemptCount)) {
            WorkerDecision.Outcome.RETRY -> "Will retry with backoff (attempt ${runAttemptCount + 1})."
            else -> "Skipped for this period; the next scheduled run will try again."
        }
        val reasons = blocked.joinToString("; ") { (rule, status) ->
            "${rule.name}: ${RuleConditions.describeStatus(status, rule, settings) ?: "waiting"}"
        }
        val summary = Notice(
            ruleId = null,
            title = "Sync deferred",
            message = "Scheduled sync postponed ($reasons). $next",
        )
        val perRule = blocked.map { (rule, status) ->
            val reason = RuleConditions.describeStatus(status, rule, settings) ?: "waiting"
            Notice(
                ruleId = rule.id,
                title = "Sync deferred: ${rule.name}",
                message = "Scheduled sync postponed: $reason. $next",
            )
        }
        return listOf(summary) + perRule
    }
}

/**
 * Periodic background sync, run as a long-running foreground worker so a
 * large transfer is not killed at WorkManager's ~10 minute non-foreground
 * limit.
 *
 * - Network/charging constraints are enforced by WorkManager; the custom
 *   minimum-battery-% rule is checked here BEFORE foreground promotion.
 * - The runtime foreground service type is passed explicitly
 *   (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`); omitting it (default 0) crashes
 *   the process on Android 14+ with InvalidForegroundServiceTypeException.
 * - Foreground promotion can be refused by the OS (Android 12+ background
 *   FGS-start restrictions, Android 15 dataSync budget, Android 16 quota).
 *   WorkManager tolerates that, so the run continues without foreground
 *   status and may be cut at ~10 minutes; we log a visible warning.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val store = Store(applicationContext)
        val state = try {
            store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure()
        }
        val settings = state.settings
        // Manual "Sync now" (user-initiated) bypasses battery/network gates;
        // scheduled runs enforce them. Automation runs enforce RuleConditions
        // by default and skip condition gates only when bypassConditions is
        // explicitly true (disabled rules and safety always apply).
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val retry = inputData.getBoolean(KEY_RETRY, false)
        val automationResult = AutomationWorkerInputParser.parse(
            automation = inputData.getBoolean(KEY_AUTOMATION, false),
            ruleId = inputData.getString(KEY_RULE_ID),
            bypassConditions = inputData.getBoolean(KEY_BYPASS_CONDITIONS, false),
        )
        if (automationResult is AutomationWorkerInputResult.Invalid) {
            runCatching {
                withContext(NonCancellable) {
                    store.appendAutomationAudit(
                        AutomationAudit.record(
                            caller = AutomationCaller.worker(),
                            action = null,
                            outcome = com.webdavsync.automation.AuditOutcome.FAILED,
                            targetRuleId = null,
                            detail = "Invalid automation worker input.",
                        ),
                    )
                }
            }
            return Result.success()
        }
        val automationInput: AutomationWorkerInput =
            (automationResult as AutomationWorkerInputResult.Valid).input
        val automation = automationInput.automation
        val source = TransferSource.fromWorkerFlags(
            manual = manual,
            retry = retry,
            automation = automation,
        )

        var eligibleIds: Set<String>? = null
        var eligibleOrder: List<String>? = null
        if (automation) {
            val battery = readBattery()
            val network = readNetworkSnapshot()
            val nowMs = System.currentTimeMillis()
            when (val plan = AutomationWorkerPlanner.plan(
                input = automationInput,
                rules = state.rules,
                logs = state.logs,
                settings = settings,
                batteryPercent = battery.percent,
                charging = battery.isCharging,
                network = network,
                nowMs = nowMs,
            )) {
                is AutomationWorkerPlan.Skip -> {
                    val action = if (automationInput.normalizedRuleId == null) {
                        AutomationAction.SYNC_ALL
                    } else {
                        AutomationAction.SYNC_RULE
                    }
                    runCatching {
                        withContext(NonCancellable) {
                            store.appendAutomationAudit(
                                AutomationAudit.record(
                                    caller = AutomationCaller.worker(),
                                    action = action,
                                    outcome = plan.outcome,
                                    targetRuleId = plan.targetRuleId,
                                    detail = plan.detail,
                                ),
                            )
                        }
                    }
                    return Result.success()
                }
                is AutomationWorkerPlan.Run -> {
                    eligibleIds = plan.ruleIds
                    eligibleOrder = plan.orderedRuleIds
                }
            }
        } else if (WorkerGate.requiresScheduleGate(manual)) {
            val battery = readBattery()
            val network = readNetworkSnapshot()
            val nowMs = System.currentTimeMillis()
            val gate = WorkerGate.evaluate(
                rules = state.rules,
                logs = state.logs,
                settings = settings,
                batteryPercent = battery.percent,
                charging = battery.isCharging,
                network = network,
                nowMs = nowMs,
            )
            if (!gate.hasEligible) {
                val blocked = gate.blocked
                if (blocked.isEmpty()) {
                    // Nothing due: routine waiting states (NOT_DUE, windows,
                    // weekdays, skip-recent), manual-only, or invalid schedule.
                    // Return success without DEFERRED logs/backoff churn; an
                    // invalid schedule stays diagnosable via RuleConditions
                    // describeStatus/validation errors rather than log floods.
                    return Result.success()
                }
                val decision = WorkerDecision.decideDeferred(runAttemptCount)
                runCatching {
                    withContext(NonCancellable) {
                        WorkerDeferrals.notices(blocked, settings, runAttemptCount).forEach { notice ->
                            store.addLog(
                                store.newLog(
                                    title = notice.title,
                                    message = notice.message,
                                    success = false,
                                    outcome = LogOutcome.DEFERRED,
                                    ruleId = notice.ruleId,
                                ),
                            )
                        }
                        recordDeferredObservability(
                            store = store,
                            blocked = blocked,
                            nowMs = System.currentTimeMillis(),
                        )
                    }
                }
                return when (decision) {
                    WorkerDecision.Outcome.RETRY -> Result.retry()
                    else -> Result.failure()
                }
            }
            eligibleIds = gate.eligibleRuleIds
            eligibleOrder = gate.orderedEligibleRuleIds
        }

        ensureChannels()
        val hideContent = settings.hideNotificationContent
        val runStartedAtMs = System.currentTimeMillis()
        val control = TransferControl()
        val registered = AtomicBoolean(false)
        val foreground = AtomicBoolean(true)
        val postProgressUpdates = AtomicBoolean(true)
        val runFinished = AtomicBoolean(false)
        val pausedRetained = AtomicBoolean(false)
        fun publishActive(snapshot: SyncProgressSnapshot) {
            if (!registered.get() || runFinished.get()) return
            if (control.isCancelled || snapshot.phase == SyncPhase.CANCELLED ||
                snapshot.phase == SyncPhase.DONE
            ) {
                ActiveTransfer.clearIfControl(control)
                return
            }
            ActiveTransfer.publishOwned(
                control = control,
                progress = snapshot,
                source = source,
                paused = control.isPaused || snapshot.phase == SyncPhase.PAUSED,
                cancelled = false,
                startedAtMs = runStartedAtMs,
            )
        }
        val tracker = TransferProgressTracker(clock = { System.currentTimeMillis() }) { snapshot ->
            publishActive(snapshot)
            // Terminal phases are posted explicitly below (paused notification
            // stays after WorkManager stops the foreground; done/cancel rely on
            // the result notification / foreground removal). Cancel is terminal:
            // once cancel is requested, no further non-terminal progress update
            // may be posted (avoid flicker after cancelProgress).
            val terminal = snapshot.phase == SyncPhase.PAUSED ||
                snapshot.phase == SyncPhase.DONE || snapshot.phase == SyncPhase.CANCELLED
            if (terminal || control.isCancelled) {
                if (snapshot.phase == SyncPhase.DONE || snapshot.phase == SyncPhase.CANCELLED) {
                    postProgressUpdates.set(false)
                }
                return@TransferProgressTracker
            }
            if (!NotificationUpdatePolicy.shouldPostProgress(
                    snapshot = snapshot,
                    controlCancelled = control.isCancelled,
                    updatesAllowed = postProgressUpdates.get(),
                    foreground = foreground.get(),
                    registered = registered.get(),
                )
            ) {
                return@TransferProgressTracker
            }
            NotificationHelper.withProgressActionLock {
                if (NotificationUpdatePolicy.shouldPostProgress(
                        snapshot = snapshot,
                        controlCancelled = control.isCancelled,
                        updatesAllowed = postProgressUpdates.get(),
                        foreground = foreground.get(),
                        registered = registered.get(),
                    )
                ) {
                    NotificationHelper.postProgress(
                        applicationContext,
                        NotificationContentBuilder.buildProgress(snapshot, hideContent),
                    )
                }
            }
        }
        val controlListener = TransferControl.Listener { snapshot ->
            if (!registered.get() || runFinished.get()) return@Listener
            if (snapshot.cancelled || control.isCancelled) {
                ActiveTransfer.clearIfControl(control)
                return@Listener
            }
            val latest = tracker.latest()
            if (latest.phase == SyncPhase.DONE || latest.phase == SyncPhase.CANCELLED) {
                ActiveTransfer.clearIfControl(control)
                return@Listener
            }
            ActiveTransfer.publishOwned(
                control = control,
                progress = latest,
                source = source,
                paused = snapshot.paused || latest.phase == SyncPhase.PAUSED,
                cancelled = false,
                startedAtMs = runStartedAtMs,
            )
        }
        val initialContent = NotificationContentBuilder.buildProgress(
            SyncProgressSnapshot(phase = SyncPhase.SCANNING),
            hideContent,
        )
        // Register before foreground setup and engine start so notification
        // Pause/Cancel actions can find the control immediately; beginRun only
        // promotes IDLE -> RUNNING, preserving an early cancel.
        registered.set(ActiveTransferControl.registerIfAbsent(control, source))
        control.addListener(controlListener)
        if (registered.get()) {
            NotificationHelper.cancelPaused(applicationContext)
            if (control.isCancelled) {
                ActiveTransfer.clearIfControl(control)
            } else {
                ActiveTransfer.publishOwned(
                    control = control,
                    progress = SyncProgressSnapshot(
                        phase = SyncPhase.SCANNING,
                        updatedAtMs = runStartedAtMs,
                    ),
                    source = source,
                    paused = control.isPaused,
                    cancelled = false,
                    startedAtMs = runStartedAtMs,
                )
            }
        }
        try {
            setForeground(createForegroundInfo(initialContent))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException / start restrictions:
            // keep syncing without foreground status (10-minute job limit).
            foreground.set(false)
        } catch (e: SecurityException) {
            foreground.set(false)
        }
        if (!foreground.get()) {
            withContext(NonCancellable) {
                runCatching {
                    store.addLog(
                        store.newLog(
                            title = "Background sync without foreground service",
                            message = "Android did not allow a foreground service (background restrictions, " +
                                "dataSync time budget or battery optimisation). Long transfers may be cut " +
                                "at ~10 minutes. Allow unrestricted battery usage for this app.",
                            success = false,
                            outcome = LogOutcome.ERROR,
                        ),
                    )
                }
            }
        }

        return try {
            val approval = readSafetyApproval()
            // XFER-04: choose the unmetered/Wi-Fi vs metered/mobile bandwidth
            // profile once per run from the current active network. Live
            // capabilities win when connected; if the snapshot is unavailable,
            // use the manual-sync input hint when present, else default
            // conservatively to the metered profile. The sample is taken once
            // per run: a mid-run network handoff keeps these effective limits
            // until the next worker run.
            val networkAtRun = runCatching { readNetworkSnapshot() }
                .getOrDefault(RuleConditions.NetworkSnapshot(connected = false))
            // Missing hint defaults to true (conservative metered), same as null.
            val meteredHint = inputData.getBoolean(KEY_METERED_NETWORK, true)
            val meteredNetwork = resolveMeteredNetwork(networkAtRun, meteredHint)
            val summary = SyncEngine(applicationContext, store, tracker, control)
                .runRules(
                    eligibleIds,
                    eligibleOrder,
                    approval,
                    meteredNetwork = meteredNetwork,
                )
            // Dedicated quota log hint (path/rule-name free) in addition to the
            // per-rule engine log, so background runs point users to remediation.
            NotificationContentBuilder.quotaRemediationHint(summary)?.let { quotaHint ->
                withContext(NonCancellable) {
                    runCatching {
                        store.addLog(
                            store.newLog(
                                title = "Upload blocked by server quota",
                                message = quotaHint,
                                success = false,
                                outcome = LogOutcome.ERROR,
                            ),
                        )
                    }
                }
            }
            // Clear the active control before posting the paused notification so
            // a Resume tap immediately enqueues a fresh worker instead of racing
            // a finished run.
            postProgressUpdates.set(false)
            if (registered.get()) {
                val released = ActiveTransferControl.releaseIfOwner(control)
                if (summary.paused) {
                    if (released) {
                        // Keep a paused card for the in-app dashboard; the worker is
                        // finished, so resume starts a fresh run (control = null).
                        // Publish only while this worker still owns the hub so a
                        // superseded old run can never overwrite a newer run.
                        val pausedProgress = tracker.latest().copy(
                            phase = SyncPhase.PAUSED,
                            currentRelativePath = null,
                            currentFileBytes = 0L,
                            currentFileTotal = null,
                            etaSeconds = null,
                        )
                        val published = ActiveTransfer.publishRetainedPaused(
                            control = control,
                            snapshot = ActiveTransferSnapshot(
                                progress = pausedProgress,
                                source = source,
                                paused = true,
                                cancelled = false,
                                startedAtMs = runStartedAtMs,
                                control = null,
                            ),
                        )
                        pausedRetained.set(published)
                    }
                } else {
                    ActiveTransfer.clearIfControl(control)
                }
            }
            runFinished.set(true)
            when {
                summary.paused -> {
                    // Paused run returned cleanly; show a persistent paused
                    // notification with Resume/Cancel actions. Cancel the
                    // ongoing progress slot (1001) explicitly before posting the
                    // paused notification (1003). The worker result is SUCCESS
                    // so periodic work stays scheduled.
                    val pausedContent = NotificationContentBuilder.buildProgress(
                        tracker.latest(),
                        hideContent,
                    )
                    NotificationHelper.withProgressActionLock {
                        NotificationHelper.cancelOngoingProgress(applicationContext)
                        NotificationHelper.postProgress(applicationContext, pausedContent)
                    }
                }
                summary.cancelled -> {
                    NotificationHelper.withProgressActionLock {
                        NotificationHelper.cancelProgress(applicationContext)
                    }
                }
                !manual -> notifyResult(store, summary)
            }
            when (WorkerDecision.decide(summary, runAttemptCount, automation = automation)) {
                WorkerDecision.Outcome.SUCCESS -> Result.success(safetyOutputData(summary))
                WorkerDecision.Outcome.RETRY -> Result.retry()
                WorkerDecision.Outcome.FAILURE -> Result.failure()
            }
        } catch (e: CancellationException) {
            // System stopped the worker (timeout, quota, constraints lost).
            postProgressUpdates.set(false)
            NotificationHelper.cancelProgress(applicationContext)
            withContext(NonCancellable) {
                runCatching {
                    store.addLog(
                        store.newLog(
                            title = "Background sync stopped by the system",
                            message = "The run was interrupted before finishing (time limit, quota or " +
                                "constraint change). Files already transferred in finished rules are recorded; " +
                                "unfinished rules will run again next time.",
                            success = false,
                            outcome = LogOutcome.ERROR,
                        ),
                    )
                }
            }
            throw e
        } catch (e: Exception) {
            postProgressUpdates.set(false)
            withContext(NonCancellable) {
                runCatching {
                    store.addLog(
                        store.newLog(
                            title = "Background sync failed",
                            message = e.message ?: e.toString(),
                            success = false,
                            outcome = LogOutcome.ERROR,
                        ),
                    )
                }
            }
            Result.failure()
        } finally {
            postProgressUpdates.set(false)
            control.removeListener(controlListener)
            if (registered.get()) {
                ActiveTransferControl.clear(control)
                if (!pausedRetained.get()) ActiveTransfer.clearIfControl(control)
            }
        }
    }

    private fun readSafetyApproval(): SafetyApproval? = SafetyApproval.parse(
        ruleId = inputData.getString(KEY_SAFETY_RULE_ID),
        fingerprint = inputData.getString(KEY_SAFETY_FINGERPRINT),
        expiresAtEpochMs = inputData.getLong(KEY_SAFETY_EXPIRES_AT, 0L),
        nonce = inputData.getString(KEY_SAFETY_NONCE),
        nowMs = System.currentTimeMillis(),
    )

    private fun safetyOutputData(summary: RunSummary): androidx.work.Data {
        if (!summary.safetyBlocked) return androidx.work.Data.EMPTY
        return workDataOf(
            OUTPUT_SAFETY_BLOCKED to true,
            OUTPUT_SAFETY_RULE_ID to (summary.safetyRuleId ?: ""),
            OUTPUT_SAFETY_RULE_NAME to (summary.safetyRuleName ?: ""),
            OUTPUT_SAFETY_REASON to (summary.safetyReason ?: ""),
            OUTPUT_SAFETY_DELETE_COUNT to summary.safetyDeleteCount,
            OUTPUT_SAFETY_TOTAL_COUNT to summary.safetyTotalCount,
            OUTPUT_SAFETY_PERCENT to summary.safetyPercent,
            OUTPUT_SAFETY_FINGERPRINT to (summary.safetyFingerprint ?: ""),
            OUTPUT_SAFETY_MESSAGE to (summary.safetyMessage ?: ""),
        )
    }

    private fun ensureChannels() {
        NotificationHelper.ensureChannels(applicationContext)
    }

    private fun createForegroundInfo(content: NotificationContent): ForegroundInfo {
        val notification = NotificationHelper.buildNotification(applicationContext, content)
        // Runtime FGS type is REQUIRED on Android 14+ (default 0 crashes);
        // the type parameter only exists from Android 10 (API 29).
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun notifyResult(store: Store, summary: RunSummary) {
        if (summary.skippedBusy) return
        val loaded = runCatching { store.load() }.getOrNull()
        val rules = loaded?.rules.orEmpty().filter { it.enabled }
        if (!WorkerNotificationPolicy.shouldNotify(rules, summary)) return
        val hideContent = loaded?.settings?.hideNotificationContent ?: false
        runCatching {
            val content = NotificationContentBuilder.buildResult(summary, hideContent)
            NotificationHelper.postResult(applicationContext, content)
        }
    }

    @SuppressLint("MissingPermission")
    private fun readNetworkSnapshot(): RuleConditions.NetworkSnapshot {
        return runCatching {
            val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
                ?: return RuleConditions.NetworkSnapshot(connected = false)
            val network = cm.activeNetwork ?: return RuleConditions.NetworkSnapshot(connected = false)
            val caps = cm.getNetworkCapabilities(network)
                ?: return RuleConditions.NetworkSnapshot(connected = false)
            val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val usb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
            } else {
                false
            }
            val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val roaming = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            } else {
                false
            }
            val speedKbps = runCatching { caps.linkDownstreamBandwidthKbps }
                .getOrNull()
                ?.takeIf { it > 0 }
            val powerManager = applicationContext.getSystemService(PowerManager::class.java)
            val powerSave = runCatching { powerManager?.isPowerSaveMode ?: false }.getOrDefault(false)
            val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
            } else {
                0
            }
            val wifiName = if (wifi) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        (caps.transportInfo as? WifiInfo)?.ssid
                            ?.trim('"')
                            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
                    } else {
                        @Suppress("DEPRECATION")
                        (applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                            ?.connectionInfo?.ssid)
                            ?.trim('"')
                            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
                    }
                }.getOrNull()
            } else {
                null
            }
            // metered mirrors !unmetered so WIFI_ONLY's conservative
            // (unmetered && !metered) check is coherent with capabilities.
            RuleConditions.NetworkSnapshot(
                connected = true,
                unmetered = unmetered,
                wifiName = wifiName,
                roaming = roaming,
                ethernet = ethernet,
                vpn = vpn,
                metered = !unmetered,
                usb = usb,
                networkSpeedKbps = speedKbps,
                powerSave = powerSave,
                thermalStatus = thermalStatus,
            )
        }.getOrDefault(RuleConditions.NetworkSnapshot(connected = false))
    }

    private data class Battery(val percent: Int, val isCharging: Boolean)

    private fun readBattery(): Battery {
        val sticky = applicationContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ) ?: return Battery(percent = 0, isCharging = false)
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isCharging = SyncConstraints.isCharging(
            plugged = plugged,
            status = status,
            statusCharging = BatteryManager.BATTERY_STATUS_CHARGING,
            statusFull = BatteryManager.BATTERY_STATUS_FULL,
        )
        return Battery(percent, isCharging)
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val KEY_RETRY = "retry"
        const val KEY_RULE_ID = AutomationWorkerKeys.KEY_RULE_ID
        const val KEY_BYPASS_CONDITIONS = AutomationWorkerKeys.KEY_BYPASS_CONDITIONS
        const val KEY_AUTOMATION = AutomationWorkerKeys.KEY_AUTOMATION
        const val KEY_SAFETY_RULE_ID = "safety_approval_rule_id"
        const val KEY_SAFETY_FINGERPRINT = "safety_approval_fingerprint"
        const val KEY_SAFETY_EXPIRES_AT = "safety_approval_expires_at"
        const val KEY_SAFETY_NONCE = "safety_approval_nonce"
        /** UI-computed metered-network hint (fallback when the worker cannot read capabilities). */
        const val KEY_METERED_NETWORK = "metered_network"

        /**
         * Records bounded per-rule DEFERRED history entries for a gate-blocked
         * tick. Repeated identical deferrals are coalesced by
         * [SyncMetrics.mergeHistory] into one row per rule/reason (updating its
         * timestamp) so WorkManager retries do not crowd the 50-run history.
         */
        internal suspend fun recordDeferredObservability(
            store: com.webdavsync.data.SyncStore,
            blocked: List<Pair<FolderRule, RuleConditions.Status>>,
            nowMs: Long,
        ) {
            if (blocked.isEmpty()) return
            store.recordSyncObservability(
                diagnostics = emptyList(),
                history = blocked.map { (rule, status) ->
                    SyncMetrics.deferredMetric(
                        ruleId = rule.id,
                        timestampEpochMs = nowMs,
                        reason = status.name,
                    )
                },
            )
        }

        /**
         * Pure XFER-04 metered-profile selection: a connected live snapshot
         * always takes precedence over the UI hint; otherwise (no
         * network/capabilities) use the hint when present and fail safe to
         * metered (true) when absent.
         */
        internal fun resolveMeteredNetwork(
            networkAtRun: RuleConditions.NetworkSnapshot,
            inputHint: Boolean?,
        ): Boolean = if (networkAtRun.connected) {
            Bandwidth.meteredFromSnapshot(networkAtRun.unmetered, networkAtRun.metered)
        } else {
            inputHint ?: true
        }
        const val OUTPUT_SAFETY_BLOCKED = "safety_blocked"
        const val OUTPUT_SAFETY_RULE_ID = "safety_rule_id"
        const val OUTPUT_SAFETY_RULE_NAME = "safety_rule_name"
        const val OUTPUT_SAFETY_REASON = "safety_reason"
        const val OUTPUT_SAFETY_DELETE_COUNT = "safety_delete_count"
        const val OUTPUT_SAFETY_TOTAL_COUNT = "safety_total_count"
        const val OUTPUT_SAFETY_PERCENT = "safety_percent"
        const val OUTPUT_SAFETY_FINGERPRINT = "safety_fingerprint"
        const val OUTPUT_SAFETY_MESSAGE = "safety_message"
        const val CHANNEL_ID = NotificationContentBuilder.PROGRESS_CHANNEL_ID
        const val STATUS_CHANNEL_ID = NotificationContentBuilder.RESULT_CHANNEL_ID
        const val NOTIFICATION_ID = NotificationContentBuilder.PROGRESS_NOTIFICATION_ID
    }
}
