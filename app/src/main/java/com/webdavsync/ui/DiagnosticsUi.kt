package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ScheduleSpec

/**
 * Pure presentation helpers for AUTO-08 background reliability/diagnostics
 * onboarding and help snippets (no Android imports; testable on the JVM).
 */
object DiagnosticsUi {

    data class BatteryGuidance(
        /** True when exempt/unrestricted, false when optimized/restricted, null when unknown. */
        val exempt: Boolean?,
        val statusLabel: String,
        val guidance: String,
        val buttonLabel: String,
    )

    /**
     * Selects user-facing battery-optimization status/guidance strings for the
     * Settings reliability card. [exempt] comes from
     * `PowerManager.isIgnoringBatteryOptimizations(packageName)`; null is used
     * when the platform/query is unavailable.
     */
    fun batteryOptimizationGuidance(exempt: Boolean?): BatteryGuidance = when (exempt) {
        true -> BatteryGuidance(
            exempt = true,
            statusLabel = "Unrestricted (exempt from battery optimization)",
            guidance = "Background sync is less likely to be delayed by Doze. Android still schedules " +
                "periodic work inexactly and may defer runs for network, charging or system limits.",
            buttonLabel = "Review battery optimisation settings",
        )
        false -> BatteryGuidance(
            exempt = false,
            statusLabel = "Optimised (may delay background sync)",
            guidance = "Android battery optimisation (Doze) can postpone periodic checks until the device " +
                "is awake or charging. Open the system setting, choose WebDAV Sync and set it to " +
                "Unrestricted for more reliable background runs.",
            buttonLabel = "Open battery optimisation settings",
        )
        null -> BatteryGuidance(
            exempt = null,
            statusLabel = "Battery optimisation status unavailable",
            guidance = "Check the system battery optimisation setting and set WebDAV Sync to Unrestricted " +
                "if scheduled syncs are delayed.",
            buttonLabel = "Open battery optimisation settings",
        )
    }

    const val SCHEDULING_HELP: String =
        "Scheduled runs use WorkManager, which cannot run more often than every 15 minutes. " +
            "Intervals shorter than 15 minutes run on the 15-minute minimum; schedules with " +
            "weekdays, time windows or cron expressions are checked every 15 minutes so narrow " +
            "windows are not missed. Cron expressions are best-effort local-time rules with no " +
            "exact alarms; a missed run catches up on the next allowed check."

    const val RELIABILITY_HELP: String =
        "Battery optimisation (Doze), Android 15+ data-sync foreground limits, missing network, " +
            "roaming, VPN/transport restrictions, battery/charging thresholds, battery saver, thermal " +
            "stress and minimum network speed can defer a scheduled run. Deferred runs are retried " +
            "with backoff and show the reason in Logs and folder health. Sync now always bypasses " +
            "schedule and device conditions."

    fun workerTickDescription(tickMinutes: Int?): String =
        if (tickMinutes == null) {
            "No periodic background work is scheduled (manual only)."
        } else {
            "WorkManager periodic check: every ${ScheduleFormUi.formatTick(tickMinutes)} " +
                "(minimum 15 min; best-effort, may be delayed by Doze)."
        }

    /**
     * Shared startup/save notification-permission gate: advanced-only global
     * schedules (non-null [ScheduleSpec]) are scheduled just like legacy hours.
     */
    fun hasScheduledBackgroundWork(scheduleSpec: ScheduleSpec?, scheduleHours: Int): Boolean =
        scheduleSpec != null || scheduleHours > 0

    fun hasScheduledBackgroundWork(settings: AppSettings): Boolean =
        hasScheduledBackgroundWork(settings.scheduleSpec, settings.scheduleHours)

    data class WorkerTickPreview(
        val text: String,
        val fromDraft: Boolean,
    )

    /**
     * Settings card tick description derived from the valid edited draft when
     * available (updates live while editing), or clearly labelled as the
     * currently saved plan while the draft has validation errors.
     */
    fun settingsWorkerTickPreview(
        draft: AppSettings?,
        saved: AppSettings,
        rules: List<FolderRule>,
    ): WorkerTickPreview {
        if (draft != null) {
            val tick = ScheduleFormUi.workerTickMinutes(draft, rules)
            return WorkerTickPreview(
                text = "With these edits, if saved: ${workerTickDescription(tick)}",
                fromDraft = true,
            )
        }
        val tick = ScheduleFormUi.workerTickMinutes(saved, rules)
        return WorkerTickPreview(
            text = "Currently saved plan (fix errors above to preview edits): ${workerTickDescription(tick)}",
            fromDraft = false,
        )
    }

    fun deferralExplanation(): String = RELIABILITY_HELP
}
