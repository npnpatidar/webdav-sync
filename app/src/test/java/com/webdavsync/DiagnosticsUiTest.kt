package com.webdavsync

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
}
