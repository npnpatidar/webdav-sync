package com.webdavsync.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.webdavsync.data.AppSettings
import com.webdavsync.data.Store
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Exported=false broadcast receiver for notification actions (AUTO-07):
 * Pause/Resume/Cancel act on the process-local active [com.webdavsync.sync.TransferControl]; Retry
 * enqueues a unique immediate one-time SyncWorker. No extras are accepted
 * (the action is the intent action string), unknown actions are ignored, and
 * absent workers/processes are handled as safe no-ops or fresh work.
 */
class SyncNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val action = NotificationAction.fromWire(intent?.action) ?: return
        try {
            when (action) {
                NotificationAction.PAUSE -> {
                    ActiveTransferControl.current()?.let { control ->
                        if (control.state == TransferState.RUNNING || control.state == TransferState.PAUSED) {
                            control.requestPause()
                        }
                    }
                }
                NotificationAction.RESUME -> {
                    val active = ActiveTransferControl.current()
                    if (active != null && !active.isCancelled) {
                        if (active.state == TransferState.PAUSED) active.requestResume()
                        NotificationHelper.cancelPaused(appContext)
                    } else {
                        NotificationHelper.cancelPaused(appContext)
                        enqueueImmediate(appContext)
                    }
                }
                NotificationAction.CANCEL -> {
                    ActiveTransferControl.current()?.requestCancel()
                    NotificationHelper.cancelProgress(appContext)
                    runCatching { SyncScheduler.cancelRetry(appContext) }
                }
                NotificationAction.RETRY -> {
                    NotificationHelper.cancelPaused(appContext)
                    enqueueImmediate(appContext)
                }
                NotificationAction.CONFLICT_REVIEW -> Unit // handled by MainActivity PendingIntent
            }
        } catch (_: Exception) {
            // A broadcast receiver must never crash on missing state/worker.
        }
    }

    private fun enqueueImmediate(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val state = try {
                    Store(context).load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                SyncScheduler.enqueueRetry(
                    context,
                    state?.settings ?: AppSettings(),
                    state?.rules ?: emptyList(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Missing/corrupt state or WorkManager unavailable: no-op.
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
