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
    fun wifiOnlyRequiresUnmeteredLinkAndAllowedTransport() {
        val wifiOnly = rule(network = NetworkMode.WIFI_ONLY)
        assertEquals(Status.NETWORK, status(wifiOnly, network = mobile))
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = wifi))

        val meteredEthernet = RuleConditions.NetworkSnapshot(
            connected = true, ethernet = true, unmetered = false, metered = true,
        )
        val unmeteredEthernet = RuleConditions.NetworkSnapshot(
            connected = true, ethernet = true, unmetered = true, metered = false,
        )
        // Metered Ethernet is rejected by WIFI_ONLY even with allowEthernet.
        assertEquals(Status.NETWORK, status(wifiOnly, network = meteredEthernet))
        // Unmetered Ethernet is accepted only when allowEthernet is true.
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = unmeteredEthernet))
        assertEquals(
            Status.NETWORK,
            status(wifiOnly.copy(allowEthernet = false), network = unmeteredEthernet),
        )

        val meteredUsb = RuleConditions.NetworkSnapshot(
            connected = true, usb = true, unmetered = false, metered = true,
        )
        val unmeteredUsb = RuleConditions.NetworkSnapshot(
            connected = true, usb = true, unmetered = true, metered = false,
        )
        assertEquals(Status.NETWORK, status(wifiOnly, network = meteredUsb))
        assertEquals(Status.ELIGIBLE, status(wifiOnly, network = unmeteredUsb))
        assertEquals(
            Status.NETWORK,
            status(wifiOnly.copy(allowUsb = false), network = unmeteredUsb),
        )
    }

    @Test
    fun anyNetworkAllowsMeteredButStillHonorsTransportAllowFlags() {
        val any = rule(network = NetworkMode.ANY_NETWORK)
        val meteredEthernet = RuleConditions.NetworkSnapshot(
            connected = true, ethernet = true, unmetered = false, metered = true,
        )
        val meteredUsb = RuleConditions.NetworkSnapshot(
            connected = true, usb = true, unmetered = false, metered = true,
        )
        assertEquals(Status.ELIGIBLE, status(any, network = mobile))
        assertEquals(Status.ELIGIBLE, status(any, network = meteredEthernet))
        assertEquals(Status.ELIGIBLE, status(any, network = meteredUsb))
        assertEquals(
            Status.NETWORK,
            status(any.copy(allowEthernet = false), network = meteredEthernet),
        )
        assertEquals(
            Status.NETWORK,
            status(any.copy(allowUsb = false), network = meteredUsb),
        )
        // VPN allow flag applies in both network modes.
        assertEquals(
            Status.VPN,
            status(any.copy(allowVpn = false), network = wifi.copy(vpn = true)),
        )
        // Conflicting snapshot (unmetered=true, metered=true) is treated as
        // metered conservatively; legacy default unmetered=false is metered too.
        assertEquals(
            Status.NETWORK,
            status(
                rule(network = NetworkMode.WIFI_ONLY),
                network = wifi.copy(unmetered = true, metered = true),
            ),
        )
        assertEquals(
            Status.NETWORK,
            status(
                rule(network = NetworkMode.WIFI_ONLY),
                network = RuleConditions.NetworkSnapshot(connected = true),
            ),
        )
    }

    @Test
    fun meteredWifiRoamingAndDescribeOrderingBehaviorIsDocumented() {
        val wifiOnly = rule(network = NetworkMode.WIFI_ONLY)
        // Metered Wi-Fi/mobile is not "unmetered": WIFI_ONLY blocks it, ANY allows it.
        assertEquals(Status.NETWORK, status(wifiOnly, network = mobile))
        assertEquals(
            Status.ELIGIBLE,
            status(rule(network = NetworkMode.ANY_NETWORK), network = mobile),
        )
        // Roaming still uses the per-folder syncOnRoaming flag, and its reason
        // wins over the generic WIFI_ONLY message in diagnostics.
        val roamingRule = rule(network = NetworkMode.ANY_NETWORK).copy(syncOnRoaming = false)
        assertEquals(Status.NETWORK, status(roamingRule, network = mobile.copy(roaming = true)))
        val roamingWifiOnly = rule(network = NetworkMode.WIFI_ONLY).copy(syncOnRoaming = false)
        assertTrue(
            RuleConditions.describeStatus(Status.NETWORK, roamingWifiOnly, settings)!!
                .startsWith("waiting for non-roaming network"),
        )
        // Transport allow flags are mentioned when disabled.
        val noTransports = rule(network = NetworkMode.WIFI_ONLY, allowEthernet = false, allowUsb = false)
            .copy(syncOnRoaming = true)
        val noTransportMsg = RuleConditions.describeStatus(Status.NETWORK, noTransports, settings)!!
        assertTrue(noTransportMsg.contains("Ethernet disabled"))
        assertTrue(noTransportMsg.contains("USB disabled"))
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
            scheduleHours = 4,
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

        // Global rule with null scheduleSpec is gated by global scheduleHours:
        // 12h interval from last actual run -> NOT_DUE before 12h, ELIGIBLE after.
        val legacySettings = AppSettings(scheduleHours = 12, scheduleSpec = null)
        assertEquals(
            Status.NOT_DUE,
            status(globalRule, legacySettings, lastRun = now - minute, now = now),
        )
        assertEquals(
            Status.ELIGIBLE,
            status(globalRule, legacySettings, lastRun = now - 13 * 60 * minute, now = now),
        )
        // Global scheduleHours=0 is genuinely manual-only, even offline.
        val offline = wifi.copy(connected = false)
        assertEquals(
            Status.MANUAL_ONLY,
            status(
                globalRule,
                AppSettings(scheduleHours = 0, scheduleSpec = null),
                network = offline,
                now = now,
            ),
        )
        assertNull(RuleConditions.describeStatus(Status.ELIGIBLE, globalRule, globalSettings))
    }

    @Test
    fun mixedScopesGateGlobalLegacyAndPerFolderFlexibleIndependently() {
        // Monday 2026-01-05 11:00 UTC.
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, utc)
            .toInstant().toEpochMilli()
        val minute = 60_000L
        val flexiblePerFolder = rule(
            id = "flex",
            perFolder = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
            network = NetworkMode.ANY_NETWORK,
        )
        val globalRule = rule(id = "global", perFolder = false, network = NetworkMode.ANY_NETWORK)

        // Global manual-only must not run just because a sibling per-folder
        // rule ticks every 15 minutes.
        val manualGlobal = AppSettings(scheduleHours = 0, scheduleSpec = null)
        assertEquals(Status.ELIGIBLE, status(flexiblePerFolder, manualGlobal, now = now))
        assertEquals(Status.MANUAL_ONLY, status(globalRule, manualGlobal, now = now))

        // Global legacy 24h rule: NOT_DUE until 24h after its last actual run.
        val dailyGlobal = AppSettings(scheduleHours = 24, scheduleSpec = null)
        assertEquals(Status.ELIGIBLE, status(flexiblePerFolder, dailyGlobal, now = now))
        assertEquals(
            Status.NOT_DUE,
            status(globalRule, dailyGlobal, lastRun = now - 23 * 60 * minute, now = now),
        )
        assertEquals(
            Status.ELIGIBLE,
            status(globalRule, dailyGlobal, lastRun = now - 25 * 60 * minute, now = now),
        )

        // DEFERRED logs do not count as the global rule's last actual run.
        val logs = listOf(
            com.webdavsync.data.SyncLogEntry(
                "d1", now - 30 * minute, "Sync deferred: global", "battery", false,
                com.webdavsync.data.LogOutcome.DEFERRED, "global",
            ),
        )
        val state = com.webdavsync.data.AppState(
            settings = dailyGlobal,
            rules = listOf(globalRule),
            logs = logs,
        )
        assertEquals(
            setOf("global"),
            RuleConditions.eligibleRuleIds(
                state, batteryPercent = 80, charging = false, network = wifi, nowMs = now, zone = utc,
            ),
        )
    }

    @Test
    fun futureLastRunLogDoesNotStallScheduling() {
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, utc)
            .toInstant().toEpochMilli()
        val future = now + 7 * 24 * 60 * 60_000L
        val interval = rule(
            perFolder = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        // Future timestamp is ignored (treated as no prior run) -> eligible.
        assertEquals(Status.ELIGIBLE, status(interval, lastRun = future, now = now))
        val latest = RuleConditions.latestRunByRule(
            listOf(
                com.webdavsync.data.SyncLogEntry(
                    "f", future, "t", "m", true, com.webdavsync.data.LogOutcome.SUCCESS, "r1",
                ),
            ),
            nowMs = now,
        )
        assertTrue(latest.isEmpty())
    }
}
