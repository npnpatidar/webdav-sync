package com.webdavsync.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.webdavsync.data.AppState
import com.webdavsync.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Pure action filter and state-load decision for background schedule
 * rescheduling (AUTO-08), unit tested on the JVM. Actions are literal strings
 * so the helper does not touch Android classes in unit tests.
 */
object ScheduleReschedule {
    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    /** Intent.ACTION_TIME_CHANGED / broadcast action TIME_SET (clock/time-of-day manual change). */
    const val ACTION_TIME_CHANGED = "android.intent.action.TIME_SET"
    const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"

    fun shouldReschedule(action: String?): Boolean = when (action) {
        ACTION_BOOT_COMPLETED,
        ACTION_MY_PACKAGE_REPLACED,
        ACTION_TIME_CHANGED,
        ACTION_TIMEZONE_CHANGED -> true
        else -> false
    }

    /**
     * Decision for a loaded [state]. A null state (load threw) or a state whose
     * settings/rules could not be decoded (corrupt JSON/store reset) is treated
     * as transient failure: skip both rescheduling and catch-up so existing
     * scheduled work is NOT cancelled with fallback empty defaults. A valid
     * genuinely-empty/manual-only state still updates the schedule (cancelling
     * periodic work) but does not enqueue a catch-up run.
     */
    data class RescheduleDecision(val updateSchedule: Boolean, val catchUp: Boolean)

    fun decide(state: AppState?): RescheduleDecision {
        if (state == null || state.storeReset) return RescheduleDecision(false, false)
        if ("settings" in state.corruptKeys || "folder rules" in state.corruptKeys) {
            return RescheduleDecision(false, false)
        }
        val scheduled = SyncScheduler.plan(state.settings, state.rules).scheduled
        return RescheduleDecision(updateSchedule = true, catchUp = scheduled)
    }
}

/**
 * Re-applies [SyncScheduler.schedule] and enqueues an immediate one-time
 * catch-up check after reboot, app update or clock/timezone changes so
 * periodic work and local-time schedules stay correct. The receiver only reads
 * stored settings/rules and never touches sensitive data; transient load
 * failures (missing/corrupt state, WorkManager unavailable) are skipped safely
 * (without cancelling existing work) and the app self-heals on next launch.
 * Manual "Sync now" already bypasses conditions and is unaffected.
 */
class ScheduleRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        if (!ScheduleReschedule.shouldReschedule(intent?.action)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val state = try {
                    Store(appContext).load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val decision = ScheduleReschedule.decide(state)
                if (decision.updateSchedule && state != null) {
                    // schedule() cancels any stale one-time catch-up; only enqueue
                    // a fresh immediate catch-up when a valid scheduled source exists.
                    SyncScheduler.schedule(appContext, state.settings, state.rules)
                    if (decision.catchUp) {
                        SyncScheduler.scheduleCatchUp(appContext, state.settings, state.rules)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never crash a broadcast receiver on missing/corrupt state.
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
