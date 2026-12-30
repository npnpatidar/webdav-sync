package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RuleConditions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleConditionsTest {

    private val now = 100_000_000_000L
    private val hour = 3_600_000L

    private fun rule(
        id: String = "r1",
        enabled: Boolean = true,
        perFolder: Boolean = true,
        scheduleHours: Int = 4,
        network: NetworkMode = NetworkMode.WIFI_ONLY,
        wifi: List<String> = emptyList(),
        roaming: Boolean = false,
        charging: Boolean = false,
        minBattery: Int = 0,
    ) = FolderRule(
        id = id, profileId = "p1", name = "Rule $id", localTreeUri = "content://tree/x",
        localLabel = "X", remotePath = "sync", mode = SyncMode.TWO_WAY, enabled = enabled,
        perFolderConditions = perFolder, scheduleHours = scheduleHours, networkMode = network,
        allowedWifiNames = wifi, syncOnRoaming = roaming, chargingOnly = charging,
        minBatteryPercent = minBattery,
    )

    private val settings = AppSettings(
        scheduleHours = 4, networkMode = NetworkMode.WIFI_ONLY,
        chargingOnly = false, minBatteryPercent = 0,
    )

    private val wifiNet = RuleConditions.NetworkSnapshot(
        connected = true, unmetered = true, wifiName = "HomeNet", roaming = false,
    )
    private val mobileNet = RuleConditions.NetworkSnapshot(
        connected = true, unmetered = false, wifiName = null, roaming = false,
    )

    @Test
    fun perFolderScheduleRespectsManualOnlyAndInterval() {
        fun status(rule: FolderRule, lastRun: Long?) = RuleConditions.status(
            rule, settings, lastRun, now, batteryPercent = 80, charging = false, network = wifiNet,
        )
        assertEquals(RuleConditions.Status.MANUAL_ONLY, status(rule(scheduleHours = 0), null))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(scheduleHours = 4), null))
        assertEquals(RuleConditions.Status.NOT_DUE, status(rule(scheduleHours = 4), now - hour))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(scheduleHours = 4), now - 5 * hour))
        // A global rule uses global settings.scheduleHours and is gated the
        // same way (no more always-eligible global legacy behavior).
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(perFolder = false, scheduleHours = 0), null))
        assertEquals(RuleConditions.Status.NOT_DUE, status(rule(perFolder = false, scheduleHours = 0), now - hour))
        assertEquals(
            RuleConditions.Status.MANUAL_ONLY,
            RuleConditions.status(
                rule(perFolder = false, scheduleHours = 4),
                AppSettings(scheduleHours = 0),
                null, now, 80, false, wifiNet,
            ),
        )
        // Manual-only is reported even when offline (not NETWORK).
        val offline = wifiNet.copy(connected = false)
        assertEquals(
            RuleConditions.Status.MANUAL_ONLY,
            RuleConditions.status(rule(scheduleHours = 0), settings, null, now, 80, false, offline),
        )
        assertEquals(
            RuleConditions.Status.NETWORK,
            RuleConditions.status(rule(scheduleHours = 4), settings, null, now, 80, false, offline),
        )
    }

    @Test
    fun perFolderNetworkConditionsCoverWifiAllowedNamesAndRoaming() {
        fun status(rule: FolderRule, net: RuleConditions.NetworkSnapshot) = RuleConditions.status(
            rule, settings, null, now, 80, false, net,
        )
        assertEquals(RuleConditions.Status.NETWORK, status(rule(network = NetworkMode.WIFI_ONLY), mobileNet))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(network = NetworkMode.ANY_NETWORK), mobileNet))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(wifi = listOf("HomeNet", "Office")), wifiNet))
        assertEquals(RuleConditions.Status.NETWORK, status(rule(wifi = listOf("Office")), wifiNet))
        // Wi-Fi name unavailable (permission/unknown): an allowed list cannot be satisfied.
        assertEquals(
            RuleConditions.Status.NETWORK,
            status(rule(wifi = listOf("HomeNet")), wifiNet.copy(wifiName = null)),
        )
        assertEquals(
            RuleConditions.Status.NETWORK,
            status(rule(network = NetworkMode.ANY_NETWORK, roaming = false), mobileNet.copy(roaming = true)),
        )
        assertEquals(
            RuleConditions.Status.ELIGIBLE,
            status(rule(network = NetworkMode.ANY_NETWORK, roaming = true), mobileNet.copy(roaming = true)),
        )
        // Disconnected network blocks everything.
        assertEquals(RuleConditions.Status.NETWORK, status(rule(network = NetworkMode.ANY_NETWORK), mobileNet.copy(connected = false)))
    }

    @Test
    fun perFolderBatteryAndChargingConditions() {
        fun status(rule: FolderRule, battery: Int, charging: Boolean) = RuleConditions.status(
            rule, settings, null, now, battery, charging, wifiNet,
        )
        assertEquals(RuleConditions.Status.BATTERY, status(rule(minBattery = 50), 30, false))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(minBattery = 50), 30, true))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(minBattery = 50), 80, false))
        assertEquals(RuleConditions.Status.BATTERY, status(rule(charging = true), 90, false))
        assertEquals(RuleConditions.Status.ELIGIBLE, status(rule(charging = true), 10, true))
    }

    @Test
    fun eligibleRuleIdsFiltersDisabledNotDueAndBlockedRules() {
        val due = rule(id = "due", scheduleHours = 1, network = NetworkMode.ANY_NETWORK)
        val notDue = rule(id = "notDue", scheduleHours = 12)
        val blocked = rule(id = "blocked", network = NetworkMode.WIFI_ONLY)
        val disabled = rule(id = "disabled", enabled = false, scheduleHours = 1)
        val state = AppState(
            settings = settings,
            rules = listOf(due, notDue, blocked, disabled),
            logs = listOf(SyncLogEntry("l1", now - hour, "t", "m", true, LogOutcome.SUCCESS, "notDue")),
        )
        val eligible = RuleConditions.eligibleRuleIds(state, 80, false, wifiNet, now)
        assertEquals(setOf("due", "blocked"), eligible)
        val eligibleMobile = RuleConditions.eligibleRuleIds(state, 80, false, mobileNet, now)
        assertEquals(setOf("due"), eligibleMobile)
        assertTrue(RuleConditions.eligibleRuleIds(state.copy(rules = listOf(disabled)), 80, false, wifiNet, now).isEmpty())
    }

    @Test
    fun effectiveConditionsFallBackToGlobalAndDescribeReasons() {
        val globalRule = rule(perFolder = false, scheduleHours = 0, network = NetworkMode.WIFI_ONLY)
        val eff = RuleConditions.effective(globalRule, settings.copy(networkMode = NetworkMode.ANY_NETWORK))
        assertEquals(NetworkMode.ANY_NETWORK, eff.networkMode)
        assertEquals(4, eff.scheduleHours)
        assertTrue(eff.allowedWifiNames.isEmpty())
        assertTrue(eff.syncOnRoaming)

        val custom = rule(network = NetworkMode.WIFI_ONLY, wifi = listOf(" HomeNet ", ""), charging = true)
        val effCustom = RuleConditions.effective(custom, settings)
        assertEquals(listOf("HomeNet"), effCustom.allowedWifiNames)
        assertNull(RuleConditions.describeStatus(RuleConditions.Status.ELIGIBLE, custom, settings))
        assertEquals("manual sync only", RuleConditions.describeStatus(RuleConditions.Status.MANUAL_ONLY, custom, settings))
        assertEquals("waiting for allowed Wi-Fi (HomeNet)", RuleConditions.describeStatus(RuleConditions.Status.NETWORK, custom, settings))
        assertTrue(RuleConditions.describeStatus(RuleConditions.Status.BATTERY, custom, settings)!!.contains("battery"))
        assertFalse(RuleConditions.describeStatus(RuleConditions.Status.NOT_DUE, custom, settings)!!.isEmpty())
    }

    @Test
    fun latestRunByRuleUsesNewestEntryPerRuleAndIgnoresAppLevelLogs() {
        val logs = listOf(
            SyncLogEntry("a", 100, "t", "m", true, LogOutcome.SUCCESS, "r1"),
            SyncLogEntry("b", 300, "t", "m", true, LogOutcome.DEFERRED, null),
            SyncLogEntry("c", 200, "t", "m", true, LogOutcome.ERROR, "r1"),
            SyncLogEntry("d", 50, "t", "m", true, LogOutcome.SUCCESS, "r2"),
        )
        val latest = RuleConditions.latestRunByRule(logs)
        assertEquals(200L, latest["r1"])
        assertEquals(50L, latest["r2"])
        assertEquals(2, latest.size)
        // Future/corrupt timestamps are ignored when nowMs is supplied.
        val future = logs + SyncLogEntry("z", 9999, "t", "m", true, LogOutcome.SUCCESS, "r1")
        assertEquals(200L, RuleConditions.latestRunByRule(future, nowMs = 1000)["r1"])
    }

    @Test
    fun perRuleDeferredLogsDoNotCountAsActualRunsForScheduling() {
        val rule = rule(scheduleHours = 4, network = NetworkMode.ANY_NETWORK)
        val deferredOnly = listOf(
            SyncLogEntry("d1", now - hour, "Sync deferred: Rule r1", "battery", false, LogOutcome.DEFERRED, "r1"),
            SyncLogEntry("d2", now - 30 * 60_000L, "Sync deferred: Rule r1", "battery", false, LogOutcome.DEFERRED, "r1"),
        )
        // Deferred logs stay visible to health, but are not actual runs, so
        // the rule is not NOT_DUE on a WorkManager retry.
        assertNull(RuleConditions.latestRunByRule(deferredOnly)["r1"])
        assertEquals(
            RuleConditions.Status.ELIGIBLE,
            RuleConditions.status(rule, settings, null, now, 80, false, wifiNet),
        )

        // After a real run, the schedule interval applies normally.
        val withRealRun = deferredOnly + SyncLogEntry(
            "ok", now - hour, "Sync: Rule r1", "done", true, LogOutcome.SUCCESS, "r1",
        )
        val last = RuleConditions.latestRunByRule(withRealRun)["r1"]
        assertEquals(now - hour, last)
        assertEquals(
            RuleConditions.Status.NOT_DUE,
            RuleConditions.status(rule, settings, last, now, 80, false, wifiNet),
        )
    }
}
