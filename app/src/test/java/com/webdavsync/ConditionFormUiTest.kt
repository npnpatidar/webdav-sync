package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.ConditionFormUi
import com.webdavsync.ui.ConditionFormUi.ConditionDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConditionFormUiTest {

    private fun rule() = FolderRule(
        id = "r1",
        profileId = "p1",
        name = "Rule",
        localTreeUri = "content://tree/x",
        localLabel = "X",
        remotePath = "sync",
        mode = SyncMode.TWO_WAY,
        perFolderConditions = true,
        allowEthernet = false,
        allowUsb = false,
        allowVpn = false,
        pauseInPowerSave = true,
        pauseOnThermalStress = true,
        minNetworkSpeedKbps = 750,
    )

    @Test
    fun speedParsingHandlesBlankZeroPositiveNegativeAndInvalidValues() {
        assertEquals(0 to null, ConditionFormUi.parseSpeedKbps(""))
        assertEquals(0 to null, ConditionFormUi.parseSpeedKbps("   "))
        assertEquals(0 to null, ConditionFormUi.parseSpeedKbps("0"))
        assertEquals(128 to null, ConditionFormUi.parseSpeedKbps("128"))
        assertEquals(100_000 to null, ConditionFormUi.parseSpeedKbps(" 100000 "))
        assertNull(ConditionFormUi.parseSpeedKbps("-1").first)
        assertTrue(ConditionFormUi.parseSpeedKbps("-1").second!!.contains("0 or more"))
        assertNull(ConditionFormUi.parseSpeedKbps("abc").first)
        assertTrue(ConditionFormUi.parseSpeedKbps("abc").second!!.contains("whole number"))
        assertNull(ConditionFormUi.parseSpeedKbps("1.5").first)
        // Int overflow is rejected rather than wrapped.
        assertNull(ConditionFormUi.parseSpeedKbps("999999999999999999999").first)
        assertTrue(ConditionFormUi.parseSpeedKbps("999999999999999999999").second != null)
    }

    @Test
    fun buildCopiesFieldsAndBlocksInvalidSpeed() {
        val defaults = ConditionDraft().build()
        assertTrue(defaults.valid)
        assertTrue(defaults.allowEthernet)
        assertTrue(defaults.allowUsb)
        assertTrue(defaults.allowVpn)
        assertFalse(defaults.pauseInPowerSave)
        assertFalse(defaults.pauseOnThermalStress)
        assertEquals(0, defaults.minNetworkSpeedKbps)
        assertTrue(defaults.errors.isEmpty())

        val custom = ConditionDraft(
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbpsText = " 512 ",
        ).build()
        assertTrue(custom.valid)
        assertFalse(custom.allowEthernet)
        assertFalse(custom.allowUsb)
        assertFalse(custom.allowVpn)
        assertTrue(custom.pauseInPowerSave)
        assertTrue(custom.pauseOnThermalStress)
        assertEquals(512, custom.minNetworkSpeedKbps)

        val invalid = ConditionDraft(minNetworkSpeedKbpsText = "-5").build()
        assertFalse(invalid.valid)
        assertEquals(0, invalid.minNetworkSpeedKbps)
        assertTrue(invalid.errors.single().contains("Minimum network speed"))

        // Blank speed behaves as 0 (off).
        val blank = ConditionDraft(minNetworkSpeedKbpsText = "").build()
        assertTrue(blank.valid)
        assertEquals(0, blank.minNetworkSpeedKbps)
    }

    @Test
    fun ruleAndSettingsDraftRoundTrip() {
        val r = rule()
        val draft = ConditionFormUi.draftFromRule(r)
        assertFalse(draft.allowEthernet)
        assertFalse(draft.allowUsb)
        assertFalse(draft.allowVpn)
        assertTrue(draft.pauseInPowerSave)
        assertTrue(draft.pauseOnThermalStress)
        assertEquals("750", draft.minNetworkSpeedKbpsText)
        val built = draft.build()
        assertEquals(r.allowEthernet, built.allowEthernet)
        assertEquals(r.allowUsb, built.allowUsb)
        assertEquals(r.allowVpn, built.allowVpn)
        assertEquals(r.pauseInPowerSave, built.pauseInPowerSave)
        assertEquals(r.pauseOnThermalStress, built.pauseOnThermalStress)
        assertEquals(r.minNetworkSpeedKbps, built.minNetworkSpeedKbps)

        // Null rule yields safe defaults.
        assertEquals(ConditionDraft(), ConditionFormUi.draftFromRule(null))

        val settings = AppSettings(
            allowEthernet = false,
            allowUsb = true,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 200,
        )
        val fromSettings = ConditionFormUi.draftFromSettings(settings)
        assertEquals(
            ConditionDraft(
                allowEthernet = false,
                allowUsb = true,
                allowVpn = false,
                pauseInPowerSave = true,
                pauseOnThermalStress = false,
                minNetworkSpeedKbpsText = "200",
            ),
            fromSettings,
        )
    }

    @Test
    fun activeChipsAndSummariesShowOnlyMeaningfulConditions() {
        assertTrue(
            ConditionFormUi.activeChips(
                true, true, true, false, false, 0,
            ).isEmpty(),
        )
        assertEquals(
            "Ethernet/USB/VPN allowed · no power/thermal/speed pauses",
            ConditionFormUi.summary(true, true, true, false, false, 0),
        )
        assertEquals(
            listOf("Ethernet blocked", "USB blocked", "VPN blocked", "Pause in battery saver",
                "Pause on thermal stress", "Min speed 750 kbps"),
            ConditionFormUi.activeChips(
                false, false, false, true, true, 750,
            ),
        )
        assertEquals(
            "VPN blocked · Min speed 100 kbps",
            ConditionFormUi.summary(true, true, false, false, false, 100),
        )
        assertEquals(
            "Pause on thermal stress",
            ConditionFormUi.summary(ConditionDraft(pauseOnThermalStress = true).build()),
        )
        assertEquals(
            listOf("Min speed 50 kbps"),
            ConditionFormUi.activeChips(rule().copy(minNetworkSpeedKbps = 50, allowEthernet = true, allowUsb = true, allowVpn = true, pauseInPowerSave = false, pauseOnThermalStress = false)),
        )
    }

    @Test
    fun effectiveSummaryUsesPerFolderRuleOrGlobalSettings() {
        val perFolderRule = rule()
        val globalSettings = AppSettings(
            allowEthernet = true,
            allowUsb = true,
            allowVpn = false,
            pauseInPowerSave = false,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 300,
        )
        assertEquals(
            "Ethernet blocked · USB blocked · VPN blocked · Pause in battery saver · " +
                "Pause on thermal stress · Min speed 750 kbps",
            ConditionFormUi.effectiveSummary(perFolderRule, globalSettings),
        )
        assertEquals(
            listOf("Ethernet blocked", "USB blocked", "VPN blocked", "Pause in battery saver",
                "Pause on thermal stress", "Min speed 750 kbps"),
            ConditionFormUi.effectiveChips(perFolderRule, globalSettings),
        )
        val globalRule = perFolderRule.copy(perFolderConditions = false)
        assertEquals(
            "VPN blocked · Pause on thermal stress · Min speed 300 kbps",
            ConditionFormUi.effectiveSummary(globalRule, globalSettings),
        )
        assertEquals(
            listOf("VPN blocked", "Pause on thermal stress", "Min speed 300 kbps"),
            ConditionFormUi.effectiveChips(globalRule, globalSettings),
        )
    }
}
