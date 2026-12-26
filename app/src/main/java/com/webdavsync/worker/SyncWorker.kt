package com.webdavsync.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.webdavsync.data.Store
import com.webdavsync.sync.SyncConstraints
import com.webdavsync.sync.SyncEngine

/**
 * Periodic background sync, run as a long-running foreground worker so a
 * large transfer is not killed at WorkManager's ~10 minute non-foreground
 * limit. Network/charging constraints are enforced by WorkManager; the
 * custom minimum-battery-% rule is checked here (WorkManager only offers
 * the binary requiresBatteryNotLow flag) and a deferral is Result.retry()
 * (bounded attempts, then failure; the next period still runs).
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        setForeground(createForegroundInfo())
        val store = Store(applicationContext)
        val state = store.load()
        val settings = state.settings

        val battery = readBattery()
        val shouldRun = SyncConstraints.shouldRunNow(
            batteryPercent = battery.percent,
            isCharging = battery.isCharging,
            minBatteryPercent = settings.minBatteryPercent,
            chargingOnly = settings.chargingOnly,
        )
        if (!shouldRun) {
            return if (runAttemptCount < 2) Result.retry() else Result.failure()
        }

        return runCatching {
            val summary = SyncEngine(applicationContext, store).runAll()
            if (summary.skippedBusy) {
                if (runAttemptCount < 2) Result.retry() else Result.success()
            } else if (summary.errors > 0 && summary.uploaded == 0 && summary.downloaded == 0) {
                Result.failure()
            } else {
                Result.success()
            }
        }.getOrElse { Result.failure() }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Background sync",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("WebDAV Sync")
            .setContentText("Syncing files in the background…")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private data class Battery(val percent: Int, val isCharging: Boolean)

    private fun readBattery(): Battery {
        val sticky = applicationContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        if (sticky == null) return Battery(100, false)
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return Battery(percent, isCharging)
    }

    companion object {
        private const val CHANNEL_ID = "background_sync"
        private const val NOTIFICATION_ID = 1001
    }
}
