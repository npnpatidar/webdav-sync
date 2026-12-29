package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.RuleConditions.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ExpandedConditionsTest {

    private val utc = ZoneOffset.UTC

    private fun rule(
        id: String = "r1",
        perFolder: Boolean = true,
        scheduleHours: Int = 4,
        network: NetworkMode = NetworkMode.ANY_NETWORK,
        scheduleSpec: ScheduleSpec? = null,
        allowEthernet: Boolean = true,
        allowUsb: Boolean = true,
        allowVpn: Boolean = true,
        pauseInPowerSave: Boolean = false,
        pauseOnThermalStress: Boolean = false,
        minNetworkSpeedKbps: Int = 0,
    ) = FolderRule(
        id = id, profileId = "p1", name = "Rule $id", localTreeUri = "content://tree/x",
        localLabel = "X", remotePath = "sync", mode = SyncMode.TWO_WAY,
        perFolderConditions = perFolder, scheduleHours = scheduleHours, networkMode = network,
        scheduleSpec = scheduleSpec, allowEthernet = allowEthernet, allowUsb = allowUsb,
        allowVpn = allowVpn, pauseInPowerSave = pauseInPowerSave,
        pauseOnThermalStress = pauseOnThermalStress, minNetworkSpeedKbps = minNetworkSpeedKbps,
    )

    private val settings = AppSettings(scheduleHours = 0)

    private val wifi = RuleConditions.NetworkSnapshot(
        connected = true, unmetered = true, wifiName = "HomeNet",
    )
    private val mobile = RuleConditions.NetworkSnapshot(
        connected = true, unmetered = false, metered = true,
    )

    private fun status(
        rule: FolderRule,
        settings: AppSettings = this.settings,
        network: RuleConditions.NetworkSnapshot = wifi,
        lastRun: Long? = null,
        now: Long = 10_000_000L,
        battery: Int = 80,
        charging: Boolean = false,
    ) = RuleConditions.status(
        rule, settings, lastRun, now, battery, charging, network, utc,
    )

    @Test
    fun wifiOnlyAcceptsEthernetAndUsbWhenAllowedWithLegacyDefaults() {
        val wifiOnly = rule(network = NetworkMode.WIFI_ONLY)
        assertEquals(Status.NETWORK, status(wifiOnly, network = mobile))
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = wifi))

        val ethernet = RuleConditions.NetworkSnapshot(connected = true, ethernet = true, unmetered = false)
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = ethernet))
        assertEquals(
            Status.NETWORK,
            status(wifiOnly.copy(allowEthernet = false), network = ethernet),
        )
        // allowEthernet=false blocks even if the Ethernet network reports unmetered.
        assertEquals(
            Status.NETWORK,
            status(wifiOnly.copy(allowEthernet = false), network = ethernet.copy(unmetered = true)),
        )

        val usb = RuleConditions.NetworkSnapshot(connected = true, usb = true, unmetered = false)
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = usb))
        assertEquals(
            Status.NETWORK,
            status(wifiOnly.copy(allowUsb = false), network = usb),
        )
        // ANY_NETWORK ignores transport restrictions.
        assertEquals(
            Status.ELIGIBLE,
            status(rule(network = NetworkMode.ANY_NETWORK), network = mobile),
        )
    }

    @Test
    fun meteredMeteredWifiAndRoamingBehaviorIsPreservedAndDocumented() {
        val wifiOnly = rule(network = NetworkMode.WIFI_ONLY)
        // Metered Wi-Fi/mobile is not "unmetered": WIFI_ONLY blocks it, ANY allows it.
        assertEquals(Status.NETWORK, status(wifiOnly, network = mobile))
        assertEquals(
            Status.ELIGIBLE,
            status(rule(network = NetworkMode.ANY_NETWORK), network = mobile),
        )
        // Allowed Ethernet is accepted even on a metered link.
        assertEquals(
            Status.ELIGIBLE,
            status(wifiOnly, network = mobile.copy(ethernet = true)),
        )
        // Roaming still uses the per-folder syncOnRoaming flag.
        val roamingRule = rule(network = NetworkMode.ANY_NETWORK).copy(syncOnRoaming = false)
        assertEquals(Status.NETWORK, status(roamingRule, network = mobile.copy(roaming = true)))
        // SSID allow-list still requires a matching Wi-Fi name.
        val ssidRule = rule(network = NetworkMode.WIFI_ONLY).copy(allowedWifiNames = listOf("Office"))
        assertEquals(Status.NETWORK, status(ssidRule, network = wifi))
        assertEquals(Status.ELIGIBLE, status(ssidRule, network = wifi.copy(wifiName = "office")))
    }

    @Test
    fun vpnPowerSaveThermalAndSpeedConditionsDeferWithClearReasons() {
        val base = rule(pauseOnThermalStress = true, pauseInPowerSave = true, minNetworkSpeedKbps = 1000)

        // VPN: allowed by default; disallowed defers with VPN status.
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(vpn = true)))
        val noVpn = base.copy(allowVpn = false)
        assertEquals(Status.VPN, status(noVpn, network = wifi.copy(vpn = true)))
        assertEquals(Status.ELIGIBLE, status(noVpn, network = wifi.copy(vpn = false)))
        assertTrue(
            RuleConditions.describeStatus(Status.VPN, noVpn, settings)!!.contains("VPN"),
        )

        // Battery saver.
        assertEquals(Status.ELIGIBLE, status(rule(), network = wifi.copy(powerSave = true)))
        assertEquals(Status.POWER_SAVE, status(base, network = wifi.copy(powerSave = true)))
        assertTrue(
            RuleConditions.describeStatus(Status.POWER_SAVE, base, settings)!!.contains("battery saver"),
        )

        // Thermal: only >= MODERATE (2) defers when enabled.
        assertEquals(2, RuleConditions.THERMAL_MODERATE)
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(thermalStatus = 0)))
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(thermalStatus = 1)))
        assertEquals(Status.THERMAL, status(base, network = wifi.copy(thermalStatus = 2)))
        assertEquals(Status.THERMAL, status(base, network = wifi.copy(thermalStatus = 6)))
        assertEquals(
            Status.ELIGIBLE,
            status(rule(pauseOnThermalStress = false), network = wifi.copy(thermalStatus = 6)),
        )
        assertTrue(
            RuleConditions.describeStatus(Status.THERMAL, base, settings)!!.contains("thermal"),
        )

        // Speed: unknown (null) and 0 never defer; known low speed does.
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(networkSpeedKbps = null)))
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(networkSpeedKbps = 0)))
        assertEquals(Status.SPEED, status(base, network = wifi.copy(networkSpeedKbps = 999)))
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(networkSpeedKbps = 1000)))
        assertEquals(Status.ELIGIBLE, status(base, network = wifi.copy(networkSpeedKbps = 5000)))
        assertEquals(
            Status.ELIGIBLE,
            status(rule(minNetworkSpeedKbps = 0), network = wifi.copy(networkSpeedKbps = 10)),
        )
        assertTrue(
            RuleConditions.describeStatus(Status.SPEED, base, settings)!!.contains("1000 kbps"),
        )
    }

    @Test
    fun conditionFlagsUseRuleWhenPerFolderAndGlobalSettingsOtherwise() {
        val globalSettings = AppSettings(
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 500,
        )
        val globalRule = rule(
            perFolder = false,
            allowEthernet = true,
            allowVpn = true,
            pauseInPowerSave = false,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 0,
        )
        val effGlobal = RuleConditions.effective(globalRule, globalSettings)
        assertFalse(effGlobal.allowEthernet)
        assertFalse(effGlobal.allowUsb)
        assertFalse(effGlobal.allowVpn)
        assertTrue(effGlobal.pauseInPowerSave)
        assertTrue(effGlobal.pauseOnThermalStress)
        assertEquals(500, effGlobal.minNetworkSpeedKbps)

        // The global flags block a global-scope rule even though its own fields differ.
        val busySnap = wifi.copy(vpn = true, powerSave = true, thermalStatus = 2, networkSpeedKbps = 100)
        assertEquals(Status.VPN, status(globalRule, globalSettings, busySnap))

        val perFolderRule = rule(
            perFolder = true,
            allowVpn = true,
            pauseInPowerSave = false,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 0,
        )
        val effRule = RuleConditions.effective(perFolderRule, globalSettings)
        assertTrue(effRule.allowVpn)
        assertFalse(effRule.pauseInPowerSave)
        assertFalse(effRule.pauseOnThermalStress)
        assertEquals(0, effRule.minNetworkSpeedKbps)
        // Its own permissive flags let it run despite the global strict flags.
        assertEquals(Status.ELIGIBLE, status(perFolderRule, globalSettings, busySnap))
    }

    @Test
    fun flexibleScheduleStatusesExposeSpecificDeferralReasons() {
        // Monday 2026-01-05 11:00 UTC.
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, utc)
            .toInstant().toEpochMilli()
        val minute = 60_000L

        val outsideWindow = rule(
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        assertEquals(Status.SCHEDULE_WINDOW, status(outsideWindow, now = now))
        assertEquals(
            "outside schedule window",
            RuleConditions.describeStatus(Status.SCHEDULE_WINDOW, outsideWindow, settings),
        )

        val tuesdayOnly = rule(scheduleSpec = ScheduleSpec(weekdays = setOf(2)))
        assertEquals(Status.SCHEDULE_WEEKDAY, status(tuesdayOnly, now = now))
        assertEquals(
            "waiting for allowed weekday",
            RuleConditions.describeStatus(Status.SCHEDULE_WEEKDAY, tuesdayOnly, settings),
        )

        val skipRecent = rule(
            scheduleSpec = ScheduleSpec(intervalMinutes = 15, skipIfRecentMinutes = 60),
        )
        assertEquals(
            Status.SKIP_RECENT,
            status(skipRecent, lastRun = now - 30 * minute, now = now),
        )
        assertTrue(
            RuleConditions.describeStatus(Status.SKIP_RECENT, skipRecent, settings)!!
                .contains("skip-if-recent"),
        )

        val interval = rule(scheduleSpec = ScheduleSpec(intervalMinutes = 15))
        assertEquals(Status.NOT_DUE, status(interval, lastRun = now - 5 * minute, now = now))
        assertEquals(
            Status.ELIGIBLE,
            status(interval, lastRun = now - 15 * minute, now = now),
        )

        val invalid = rule(scheduleSpec = ScheduleSpec(cron = "not a cron"))
        assertEquals(Status.INVALID_SCHEDULE, status(invalid, now = now))
        assertTrue(
            RuleConditions.describeStatus(Status.INVALID_SCHEDULE, invalid, settings)!!
                .contains("invalid schedule"),
        )

        val disabled = rule(scheduleSpec = ScheduleSpec(intervalMinutes = 15)).copy(enabled = false)
        assertEquals(Status.MANUAL_ONLY, status(disabled, now = now))
        // A non-null scheduleSpec governs even when legacy scheduleHours is manual.
        val specOverridesManual = rule(
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        assertEquals(Status.ELIGIBLE, status(specOverridesManual, now = now))
        // Null spec preserves legacy manual-only behavior.
        assertEquals(Status.MANUAL_ONLY, status(rule(scheduleHours = 0), now = now))
    }

    @Test
    fun globalScheduleSpecRestrictsGlobalRulesAndPerFolderSpecWins() {
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, utc)
            .toInstant().toEpochMilli()
        val minute = 60_000L
        val globalSettings = AppSettings(
            scheduleHours = 12,
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        val globalRule = rule(perFolder = false)
        // Global scheduleSpec gates global-scope rules (11:00 is outside 9-10).
        assertEquals(Status.SCHEDULE_WINDOW, status(globalRule, globalSettings, now = now))
        assertEquals(
            Status.ELIGIBLE,
            status(
                globalRule,
                globalSettings,
                now = java.time.ZonedDateTime.of(2026, 1, 5, 9, 30, 0, 0, utc)
                    .toInstant().toEpochMilli(),
            ),
        )

        // Per-folder rule with its own spec uses that spec, not global settings.
        val ownSpec = rule(
            perFolder = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        assertEquals(Status.NOT_DUE, status(ownSpec, globalSettings, lastRun = now - 5 * minute, now = now))
        // Per-folder legacy schedule ignores the global scheduleSpec window.
        val legacyPerFolder = rule(perFolder = true, scheduleHours = 4)
        assertEquals(Status.ELIGIBLE, status(legacyPerFolder, globalSettings, now = now))

        // Global rule with null scheduleSpec preserves legacy no-interval gating.
        val legacyGlobal = status(
            globalRule,
            AppSettings(scheduleHours = 12, scheduleSpec = null),
            lastRun = now - minute,
            now = now,
        )
        assertEquals(Status.ELIGIBLE, legacyGlobal)
        assertNull(RuleConditions.describeStatus(Status.ELIGIBLE, globalRule, globalSettings))
    }
}
