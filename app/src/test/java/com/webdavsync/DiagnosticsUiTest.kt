package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.DiagnosticsUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsUiTest {

    @Test
    fun batteryGuidanceSelectsDistinctLabelsAndGuidanceForAllStates() {
        val exempt = DiagnosticsUi.batteryOptimizationGuidance(true)
        assertEquals(true, exempt.exempt)
        assertTrue(exempt.statusLabel.contains("Unrestricted"))
        assertTrue(exempt.guidance.contains("Doze"))
        assertTrue(exempt.buttonLabel.contains("battery", ignoreCase = true))

        val optimized = DiagnosticsUi.batteryOptimizationGuidance(false)
        assertEquals(false, optimized.exempt)
        assertTrue(optimized.statusLabel.contains("Optimised"))
        assertTrue(optimized.guidance.contains("Unrestricted"))
        assertTrue(optimized.buttonLabel.contains("Open battery", ignoreCase = true))

        val unknown = DiagnosticsUi.batteryOptimizationGuidance(null)
        assertNull(unknown.exempt)
        assertTrue(unknown.statusLabel.contains("unavailable"))
        assertTrue(unknown.guidance.contains("battery optimisation", ignoreCase = true))

        // All three states produce distinct status text.
        assertEquals(setOf(exempt.statusLabel, optimized.statusLabel, unknown.statusLabel).size, 3)
        assertFalse(exempt.guidance == optimized.guidance)
    }

    @Test
    fun workerTickDescriptionCoversManualAndMinuteHourFormatting() {
        val manual = DiagnosticsUi.workerTickDescription(null)
        assertTrue(manual.contains("No periodic background work"))
        val fifteen = DiagnosticsUi.workerTickDescription(15)
        assertTrue(fifteen.contains("every 15 min"))
        assertTrue(fifteen.contains("15 min"))
        assertTrue(fifteen.contains("Doze"))
        val ninety = DiagnosticsUi.workerTickDescription(90)
        assertTrue(ninety.contains("every 1 h 30 min"))
    }

    @Test
    fun schedulingAndReliabilityHelpMentionRequiredLimitsAndReasons() {
        assertTrue(DiagnosticsUi.SCHEDULING_HELP.contains("15 minutes"))
        assertTrue(DiagnosticsUi.SCHEDULING_HELP.contains("cron", ignoreCase = true))
        assertTrue(DiagnosticsUi.SCHEDULING_HELP.contains("best-effort"))
        assertTrue(DiagnosticsUi.SCHEDULING_HELP.contains("exact alarms"))

        val reliability = DiagnosticsUi.RELIABILITY_HELP
        assertTrue(reliability.contains("Doze"))
        assertTrue(reliability.contains("VPN"))
        assertTrue(reliability.contains("thermal"))
        assertTrue(reliability.contains("network speed"))
        assertTrue(reliability.contains("Logs"))
        assertTrue(reliability.contains("Sync now"))
        assertEquals(reliability, DiagnosticsUi.deferralExplanation())
    }

    @Test
    fun diagnosticsStructureIsStableBeyondIncidentalSubstrings() {
        val exempt = DiagnosticsUi.batteryOptimizationGuidance(true)
        val optimized = DiagnosticsUi.batteryOptimizationGuidance(false)
        val unknown = DiagnosticsUi.batteryOptimizationGuidance(null)
        assertEquals(true, exempt.exempt)
        assertEquals(false, optimized.exempt)
        assertNull(unknown.exempt)
        assertEquals("Review battery optimisation settings", exempt.buttonLabel)
        assertEquals("Open battery optimisation settings", optimized.buttonLabel)
        assertEquals(optimized.buttonLabel, unknown.buttonLabel)
        assertTrue(exempt.guidance.startsWith("Background sync is less likely"))
        assertTrue(optimized.guidance.startsWith("Android battery optimisation"))
        assertTrue(unknown.guidance.startsWith("Check the system battery optimisation"))
        assertEquals(
            "No periodic background work is scheduled (manual only).",
            DiagnosticsUi.workerTickDescription(null),
        )
        assertEquals(
            "WorkManager periodic check: every 15 min (minimum 15 min; best-effort, may be delayed by Doze).",
            DiagnosticsUi.workerTickDescription(15),
        )
        assertEquals(
            "WorkManager periodic check: every 1 h 30 min (minimum 15 min; best-effort, may be delayed by Doze).",
            DiagnosticsUi.workerTickDescription(90),
        )
        assertTrue(DiagnosticsUi.SCHEDULING_HELP.endsWith("next allowed check."))
        assertTrue(DiagnosticsUi.RELIABILITY_HELP.contains("Sync now always bypasses"))
    }

    @Test
    fun settingsWorkerTickPreviewUsesEditedDraftAndLabelsSavedFallback() {
        val saved = AppSettings(scheduleHours = 12)
        val draft = saved.copy(scheduleHours = 1)
        val fromDraft = DiagnosticsUi.settingsWorkerTickPreview(draft, saved, emptyList())
        assertTrue(fromDraft.fromDraft)
        assertTrue(fromDraft.text.startsWith("With these edits, if saved:"))
        assertTrue(fromDraft.text.contains("every 1 h"))
        assertFalse(fromDraft.text.contains("every 12 h"))

        // Live update: advanced cron draft previews the 15-minute calendar tick.
        val advancedDraft = saved.copy(scheduleSpec = ScheduleSpec(cron = "0 9 * * *"))
        val advanced = DiagnosticsUi.settingsWorkerTickPreview(advancedDraft, saved, emptyList())
        assertTrue(advanced.fromDraft)
        assertTrue(advanced.text.contains("every 15 min"))

        // Invalid draft (null) must clearly label the persisted plan.
        val fallback = DiagnosticsUi.settingsWorkerTickPreview(null, saved, emptyList())
        assertFalse(fallback.fromDraft)
        assertTrue(fallback.text.startsWith("Currently saved plan"))
        assertTrue(fallback.text.contains("every 12 h"))

        // Per-folder rule sources participate in the draft preview too.
        val perFolderMin = FolderRule(
            id = "r1",
            profileId = "p1",
            name = "Rule",
            localTreeUri = "content://tree/x",
            localLabel = "X",
            remotePath = "sync",
            mode = SyncMode.TWO_WAY,
            enabled = true,
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(intervalMinutes = 45),
        )
        val withRule = DiagnosticsUi.settingsWorkerTickPreview(saved, saved, listOf(perFolderMin))
        assertTrue(withRule.text.contains("every 45 min"))
    }

    @Test
    fun startupNotificationPermissionHelperCoversAdvancedOnlyAndLegacySchedules() {
        // Advanced-only global schedule (scheduleHours = 0) still prompts.
        assertTrue(
            DiagnosticsUi.hasScheduledBackgroundWork(
                ScheduleSpec(cron = "0 9 * * *"),
                scheduleHours = 0,
            ),
        )
        assertTrue(DiagnosticsUi.hasScheduledBackgroundWork(AppSettings(scheduleSpec = ScheduleSpec(intervalMinutes = 30))))
        // Legacy hours schedule prompts.
        assertTrue(DiagnosticsUi.hasScheduledBackgroundWork(null, scheduleHours = 4))
        assertTrue(DiagnosticsUi.hasScheduledBackgroundWork(AppSettings(scheduleHours = 1, scheduleSpec = null)))
        // Manual-only settings do not prompt.
        assertFalse(DiagnosticsUi.hasScheduledBackgroundWork(null, scheduleHours = 0))
        assertFalse(DiagnosticsUi.hasScheduledBackgroundWork(AppSettings(scheduleHours = 0, scheduleSpec = null)))
        assertFalse(DiagnosticsUi.hasScheduledBackgroundWork(AppSettings()))
    }
}
