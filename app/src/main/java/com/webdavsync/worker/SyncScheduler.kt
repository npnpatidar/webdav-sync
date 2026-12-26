package com.webdavsync.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.webdavsync.data.AppSettings
import com.webdavsync.data.NetworkMode
import java.util.concurrent.TimeUnit

object SyncScheduler {

    private const val UNIQUE_NAME = "webdav-sync-periodic"

    /**
     * (Re)schedule periodic sync from [settings]; scheduleHours == 0 cancels
     * (manual insta-sync only). WorkManager enforces network + charging;
     * the minimum-battery-% check happens inside SyncWorker.
     */
    fun schedule(context: Context, settings: AppSettings) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (settings.scheduleHours <= 0) {
            workManager.cancelUniqueWork(UNIQUE_NAME)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (settings.networkMode == NetworkMode.WIFI_ONLY) {
                    NetworkType.UNMETERED
                } else {
                    NetworkType.CONNECTED
                },
            )
            .setRequiresCharging(settings.chargingOnly)
            // Don't start downloads/uploads when the device reports low storage.
            .setRequiresStorageNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            settings.scheduleHours.toLong(), TimeUnit.HOURS,
        )
            .setConstraints(constraints)
            // Battery-deferred runs retry in 30 min linear backoff, not the
            // 30 s exponential default that would wake the device repeatedly.
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }
}
