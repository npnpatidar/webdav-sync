package com.webdavsync.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.sync.ScheduleEvaluator
import java.util.concurrent.TimeUnit

object SyncScheduler {

    const val PERIODIC_WORK_NAME = "webdav-sync-periodic"
    const val MIN_PERIODIC_INTERVAL_MINUTES = 15

    /**
     * Pure scheduling plan (JVM-testable). WorkManager periodic work cannot
     * run more often than every 15 minutes, so every scheduled source is
     * clamped to >= 15 min:
     * - legacy scheduleHours N -> N*60 minutes;
     * - scheduleSpec with cron -> 15 minutes (best-effort minute precision:
     *   the worker tick may be late and catches up any occurrence <= now, but
     *   WorkManager is not an exact alarm and cron runs can be delayed);
     * - scheduleSpec with intervalMinutes -> that interval (minimum 15);
     * - scheduleSpec with only weekdays/windows/skipIfRecent -> 15 minutes so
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
            return (scheduleHours.coerceAtLeast(1) * 60)
        }
        if (!spec.cron.isNullOrBlank()) return MIN_PERIODIC_INTERVAL_MINUTES
        spec.intervalMinutes?.let { return it.coerceAtLeast(MIN_PERIODIC_INTERVAL_MINUTES) }
        return MIN_PERIODIC_INTERVAL_MINUTES
    }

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
        if (!plan.scheduled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        // Relax WorkManager constraints only when an active scheduled source
        // allows it; stricter per-folder conditions are checked in SyncWorker.
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (plan.requireNetworkConnected) NetworkType.CONNECTED else NetworkType.UNMETERED,
            )
            .setRequiresCharging(plan.requiresCharging)
            // Don't start downloads/uploads when the device reports low storage.
            .setRequiresStorageNotLow(true)
            .build()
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
}
