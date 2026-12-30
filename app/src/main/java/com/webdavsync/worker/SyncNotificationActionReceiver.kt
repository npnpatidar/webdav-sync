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

/** Pure action routing for notification buttons (JVM-testable). */
object NotificationActionRouter {
    enum class Effect {
        PAUSE_ACTIVE,
        RESUME_ACTIVE,
        ACTIVE_NOOP,
        ENQUEUE_IMMEDIATE,
        CANCEL_ACTIVE,
        NONE,
    }

    fun decide(
        action: NotificationAction,
        activeState: TransferState?,
        activeCancelled: Boolean = activeState == TransferState.CANCELLED,
    ): Effect = when (action) {
        NotificationAction.PAUSE ->
            if (!activeCancelled && (activeState == TransferState.RUNNING ||
                    activeState == TransferState.PAUSED || activeState == TransferState.IDLE)
            ) {
                Effect.PAUSE_ACTIVE
            } else {
                Effect.NONE
            }
        NotificationAction.RESUME -> when {
            activeState == null || activeCancelled -> Effect.ENQUEUE_IMMEDIATE
            activeState == TransferState.PAUSED -> Effect.RESUME_ACTIVE
            else -> Effect.ACTIVE_NOOP
        }
        NotificationAction.CANCEL -> Effect.CANCEL_ACTIVE
        NotificationAction.RETRY -> Effect.ENQUEUE_IMMEDIATE
        NotificationAction.CONFLICT_REVIEW -> Effect.NONE
    }
}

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
            val active = ActiveTransferControl.current()
            val effect = NotificationActionRouter.decide(
                action = action,
                activeState = active?.state,
                activeCancelled = active?.isCancelled == true,
            )
            when (effect) {
                NotificationActionRouter.Effect.PAUSE_ACTIVE -> active?.requestPause()
                NotificationActionRouter.Effect.RESUME_ACTIVE -> {
                    active?.requestResume()
                    NotificationHelper.cancelPaused(appContext)
                }
                NotificationActionRouter.Effect.ACTIVE_NOOP -> NotificationHelper.cancelPaused(appContext)
                NotificationActionRouter.Effect.ENQUEUE_IMMEDIATE -> {
                    NotificationHelper.cancelPaused(appContext)
                    enqueueImmediate(appContext)
                }
                NotificationActionRouter.Effect.CANCEL_ACTIVE -> {
                    // Keep the cancel request and progress notification removal
                    // under the same lock as the worker's progress posts so no
                    // stale progress update can appear after cancel.
                    NotificationHelper.withProgressActionLock {
                        active?.requestCancel()
                        NotificationHelper.cancelProgress(appContext)
                    }
                    runCatching { SyncScheduler.cancelRetry(appContext) }
                }
                NotificationActionRouter.Effect.NONE -> Unit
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
