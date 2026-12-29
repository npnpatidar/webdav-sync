package com.webdavsync.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.webdavsync.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Pure action filter for background schedule rescheduling (AUTO-08), unit
 * tested on the JVM. Actions are literal strings so the helper does not touch
 * Android classes in unit tests.
 */
object ScheduleReschedule {
    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    /** Intent.ACTION_TIME_CHANGED / broadcast action TIME_SET (clock/time-of-day manual change). */
    const val ACTION_TIME_CHANGED = "android.intent.action.TIME_SET"
    /** Defensive alias accepted for callers/tests using this literal. */
    const val ACTION_TIME_CHANGED_ALIAS = "android.intent.action.TIME_CHANGED"
    const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"

    fun shouldReschedule(action: String?): Boolean = when (action) {
        ACTION_BOOT_COMPLETED,
        ACTION_MY_PACKAGE_REPLACED,
        ACTION_TIME_CHANGED,
        ACTION_TIME_CHANGED_ALIAS,
        ACTION_TIMEZONE_CHANGED -> true
        else -> false
    }
}

/**
 * Re-applies [SyncScheduler.schedule] after reboot, app update or clock/timezone
 * changes so periodic work and local-time schedules stay correct. The receiver
 * only reads stored settings/rules and never touches sensitive data; failures
 * (missing/corrupt state, WorkManager unavailable) are swallowed safely and
 * the app self-heals on next launch. Manual "Sync now" already bypasses
 * conditions and is unaffected.
 */
class ScheduleRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        if (!ScheduleReschedule.shouldReschedule(intent?.action)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val state = Store(appContext).load()
                SyncScheduler.schedule(appContext, state.settings, state.rules)
            } catch (_: Exception) {
                // Never crash a broadcast receiver on missing/corrupt state.
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
