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
import java.util.concurrent.TimeUnit

object SyncScheduler {

    const val PERIODIC_WORK_NAME = "webdav-sync-periodic"

    /**
     * (Re)schedule periodic sync from [settings]; scheduleHours == 0 cancels
     * (manual insta-sync only). WorkManager enforces network + charging;
     * the minimum-battery-% check happens inside SyncWorker.
     */
    fun schedule(context: Context, settings: AppSettings, rules: List<FolderRule> = emptyList()) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val activeRules = rules.filter { it.enabled }
        val globalScheduled = settings.scheduleHours > 0
        val perFolderScheduled = activeRules.filter { it.perFolderConditions && it.scheduleHours > 0 }
        val intervals = buildList {
            if (globalScheduled) add(settings.scheduleHours)
            perFolderScheduled.forEach { add(it.scheduleHours) }
        }
        if (intervals.isEmpty()) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        val intervalHours = intervals.min()
        // Relax WorkManager constraints only when an active scheduled source
        // allows it; stricter per-folder conditions are checked in SyncWorker.
        val anyNetwork = (globalScheduled && settings.networkMode == NetworkMode.ANY_NETWORK) ||
            perFolderScheduled.any { it.networkMode == NetworkMode.ANY_NETWORK }
        val anyNotCharging = (globalScheduled && !settings.chargingOnly) ||
            perFolderScheduled.any { !it.chargingOnly }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (anyNetwork) NetworkType.CONNECTED else NetworkType.UNMETERED)
            .setRequiresCharging(!anyNotCharging)
            // Don't start downloads/uploads when the device reports low storage.
            .setRequiresStorageNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            intervalHours.toLong(), TimeUnit.HOURS,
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
