package com.webdavsync.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.webdavsync.data.AppSettings
import com.webdavsync.data.Store
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferSource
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

    /**
     * Pure Cancel plan: an active retry worker must only receive a cooperative
     * [com.webdavsync.sync.TransferControl.requestCancel] so it reaches the
     * safe file boundary and returns Result.success. Cancelling its unique
     * WorkManager work would cancel the coroutine mid-transfer and log a
     * system-stop failure. Pending retry work is still cancelled for active
     * periodic/manual runs and when no run is active.
     */
    data class CancelPlan(
        val requestCancel: Boolean,
        val cancelRetryWork: Boolean,
    )

    fun decideCancel(
        activeState: TransferState?,
        activeSource: TransferSource? = null,
    ): CancelPlan {
        val activeRetryWorker = activeState != null && activeSource == TransferSource.RETRY
        return CancelPlan(
            requestCancel = activeState != null,
            cancelRetryWork = !activeRetryWorker,
        )
    }

    /**
     * Pure plan for cancelling a retained paused card from the in-app
     * dashboard. Always dismisses the paused notification and uses the same
     * safe retry-work guard as notification Cancel (never cancel a running
     * retry worker's unique work; cancel pending retry work otherwise).
     */
    data class PausedCardCancelPlan(
        val dismissPausedNotification: Boolean,
        val cancelRetryWork: Boolean,
    )

    fun decidePausedCardCancel(
        activeState: TransferState? = null,
        activeSource: TransferSource? = null,
    ): PausedCardCancelPlan {
        val plan = decideCancel(activeState = activeState, activeSource = activeSource)
        return PausedCardCancelPlan(
            dismissPausedNotification = true,
            cancelRetryWork = plan.cancelRetryWork,
        )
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
            val activeRun = ActiveTransferControl.currentRun()
            val active = activeRun?.control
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
                    val plan = NotificationActionRouter.decideCancel(
                        activeState = active?.state,
                        activeSource = activeRun?.source,
                    )
                    // Keep the cancel request and progress notification removal
                    // under the same lock as the worker's progress posts so no
                    // stale progress update can appear after cancel.
                    NotificationHelper.withProgressActionLock {
                        if (plan.requestCancel) active?.requestCancel()
                        NotificationHelper.cancelProgress(appContext)
                    }
                    if (plan.cancelRetryWork) {
                        runCatching { SyncScheduler.cancelRetry(appContext) }
                    }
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
