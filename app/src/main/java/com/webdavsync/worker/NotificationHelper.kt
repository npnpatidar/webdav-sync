package com.webdavsync.worker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.webdavsync.MainActivity

/**
 * Android notification rendering/update helper for AUTO-07 progress/actions
 * and SEC-04 content privacy. Pure text/action/grouping decisions live in
 * [NotificationContentBuilder] and are JVM-tested separately.
 */
object NotificationHelper {
    const val PROGRESS_CHANNEL_ID = NotificationContentBuilder.PROGRESS_CHANNEL_ID
    const val RESULT_CHANNEL_ID = NotificationContentBuilder.RESULT_CHANNEL_ID
    private const val REQUEST_CONTENT = 0
    private const val REQUEST_CONFLICT_REVIEW = 1
    /** Serializes progress posts with cancel/pause actions to avoid stale flicker. */
    private val progressActionLock = Any()

    fun <T> withProgressActionLock(block: () -> T): T = synchronized(progressActionLock, block)

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val progress = NotificationChannel(
            PROGRESS_CHANNEL_ID,
            "Sync progress",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Ongoing background sync progress and controls"
            setShowBadge(false)
        }
        val results = NotificationChannel(
            RESULT_CHANNEL_ID,
            "Sync results",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Sync completion summaries, conflicts and errors"
        }
        manager.createNotificationChannel(progress)
        manager.createNotificationChannel(results)
    }

    fun canNotify(context: Context): Boolean = try {
        val permissionOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        permissionOk && NotificationManagerCompat.from(context).areNotificationsEnabled()
    } catch (_: Exception) {
        false
    }

    fun buildNotification(context: Context, content: NotificationContent): Notification {
        val builder = NotificationCompat.Builder(context, content.channelId)
            .setSmallIcon(
                if (content.channelId == RESULT_CHANNEL_ID) android.R.drawable.stat_sys_upload_done
                else android.R.drawable.stat_sys_upload,
            )
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.bigText ?: content.text))
            .setContentIntent(contentIntent(context))
            .setOngoing(content.ongoing)
            .setAutoCancel(content.autoCancel)
            .setSilent(content.silent)
            .setOnlyAlertOnce(content.ongoing || content.silent)
            .setGroup(content.groupKey)
            .setGroupSummary(content.groupSummary)
            .setPriority(
                if (content.channelId == PROGRESS_CHANNEL_ID) NotificationCompat.PRIORITY_LOW
                else NotificationCompat.PRIORITY_DEFAULT,
            )
            .setCategory(
                if (content.channelId == PROGRESS_CHANNEL_ID) NotificationCompat.CATEGORY_PROGRESS
                else NotificationCompat.CATEGORY_STATUS,
            )
        if (content.showProgress) {
            val max = content.progressMax.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val current = content.progressCurrent.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            builder.setProgress(max, current, content.indeterminate)
        }
        for (action in content.actions) {
            builder.addAction(0, action.label, actionIntent(context, content, action))
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun postProgress(context: Context, content: NotificationContent) {
        if (!canNotify(context)) return
        withProgressActionLock {
            runCatching {
                val manager = NotificationManagerCompat.from(context)
                for (staleId in NotificationContentBuilder.staleNotificationIdsFor(content)) {
                    manager.cancel(staleId)
                }
                manager.notify(
                    content.notificationId,
                    buildNotification(context, content),
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun postResult(context: Context, content: NotificationContent) {
        if (!canNotify(context)) return
        runCatching {
            NotificationManagerCompat.from(context).notify(
                content.notificationId,
                buildNotification(context, content),
            )
        }
    }

    fun cancelProgress(context: Context) {
        withProgressActionLock {
            runCatching {
                val manager = NotificationManagerCompat.from(context)
                manager.cancel(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID)
                manager.cancel(NotificationContentBuilder.PAUSED_NOTIFICATION_ID)
            }
        }
    }

    fun cancelPaused(context: Context) {
        withProgressActionLock {
            runCatching {
                NotificationManagerCompat.from(context)
                    .cancel(NotificationContentBuilder.PAUSED_NOTIFICATION_ID)
            }
        }
    }

    /** Cancels only the ongoing progress notification (1001) when pausing. */
    fun cancelOngoingProgress(context: Context) {
        withProgressActionLock {
            runCatching {
                NotificationManagerCompat.from(context)
                    .cancel(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID)
            }
        }
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context,
            REQUEST_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun conflictIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context,
            REQUEST_CONFLICT_REVIEW,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun actionIntent(
        context: Context,
        content: NotificationContent,
        action: NotificationAction,
    ): PendingIntent {
        if (action == NotificationAction.CONFLICT_REVIEW) return conflictIntent(context)
        val intent = Intent(context, SyncNotificationActionReceiver::class.java)
            .setAction(action.wireValue)
        val requestCode = ((content.notificationId * 31) + action.ordinal) and 0x7fffffff
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
