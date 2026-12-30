package com.webdavsync.worker

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.webdavsync.MainActivity
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.Store
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.ScheduleEvaluator
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.SyncConstraints
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Pure worker result mapping (unit-testable on the JVM). */
object WorkerDecision {
    enum class Outcome { SUCCESS, RETRY, FAILURE }

    fun decide(summary: RunSummary, runAttemptCount: Int): Outcome = when {
        summary.skippedBusy -> if (runAttemptCount < MAX_DEFERRALS) Outcome.RETRY else Outcome.SUCCESS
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
        // scheduled runs enforce them.
        val manual = inputData.getBoolean(KEY_MANUAL, false)

        var eligibleIds: Set<String>? = null
        var eligibleOrder: List<String>? = null
        if (!manual) {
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
        var foreground = true
        try {
            setForeground(createForegroundInfo())
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException / start restrictions:
            // keep syncing without foreground status (10-minute job limit).
            foreground = false
        } catch (e: SecurityException) {
            foreground = false
        }
        if (!foreground) {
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
            val summary = SyncEngine(applicationContext, store).runRules(eligibleIds, eligibleOrder)
            if (!manual) notifyResult(store, summary)
            when (WorkerDecision.decide(summary, runAttemptCount)) {
                WorkerDecision.Outcome.SUCCESS -> Result.success()
                WorkerDecision.Outcome.RETRY -> Result.retry()
                WorkerDecision.Outcome.FAILURE -> Result.failure()
            }
        } catch (e: CancellationException) {
            // System stopped the worker (timeout, quota, constraints lost).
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
        }
    }

    private fun ensureChannels() {
        val manager = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Background sync", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL_ID, "Sync results", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            applicationContext, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("WebDAV Sync")
            .setContentText("Syncing files in the background…")
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setSilent(true)
            .build()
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
        val rules = runCatching { store.load().rules }.getOrDefault(emptyList())
            .filter { it.enabled }
        val cleanRun = summary.errors == 0 && summary.conflicts == 0
        val anyPerFolder = rules.any { it.perFolderConditions }
        val allowNotification = !anyPerFolder || when {
            !cleanRun -> rules.any { !it.perFolderConditions || it.notifyErrors }
            summary.uploaded + summary.downloaded > 0 ->
                rules.any { !it.perFolderConditions || it.notifySuccess || it.notifyChanges }
            else -> rules.any { !it.perFolderConditions || it.notifySuccess }
        }
        if (!allowNotification) return
        runCatching {
            val text = "Uploaded ${summary.uploaded}, downloaded ${summary.downloaded}" +
                (if (summary.conflicts > 0) ", conflicts ${summary.conflicts}" else "") +
                (if (summary.errors > 0) ", errors ${summary.errors}" else "") +
                (if (summary.deletedExpired > 0) ", expired-deleted ${summary.deletedExpired}" else "")
            val clean = summary.errors == 0 && summary.conflicts == 0
            val notification = NotificationCompat.Builder(applicationContext, STATUS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(if (clean) "WebDAV Sync finished" else "WebDAV Sync needs attention")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent())
                .setAutoCancel(true)
                .build()
            val manager = NotificationManagerCompat.from(applicationContext)
            if (manager.areNotificationsEnabled()) {
                manager.notify(STATUS_NOTIFICATION_ID, notification)
            }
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
        const val CHANNEL_ID = "background_sync"
        const val STATUS_CHANNEL_ID = "sync_status"
        const val NOTIFICATION_ID = 1001
        private const val STATUS_NOTIFICATION_ID = 1002
    }
}
