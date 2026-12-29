package com.webdavsync.sync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.SyncLogEntry

/**
 * Per-folder scheduling/connection conditions evaluated before a scheduled
 * (WorkManager) sync run. Manual "Sync now" bypasses all of them.
 * Pure JVM logic, unit-testable.
 */
object RuleConditions {

    data class NetworkSnapshot(
        val connected: Boolean = true,
        val unmetered: Boolean = false,
        val wifiName: String? = null,
        val roaming: Boolean = false,
    )

    data class Effective(
        val scheduleHours: Int,
        val networkMode: NetworkMode,
        val allowedWifiNames: List<String>,
        val syncOnRoaming: Boolean,
        val chargingOnly: Boolean,
        val minBatteryPercent: Int,
    )

    enum class Status { ELIGIBLE, MANUAL_ONLY, NOT_DUE, NETWORK, BATTERY }

    fun effective(rule: FolderRule, settings: AppSettings): Effective =
        if (!rule.perFolderConditions) {
            Effective(
                scheduleHours = settings.scheduleHours,
                networkMode = settings.networkMode,
                allowedWifiNames = emptyList(),
                syncOnRoaming = true,
                chargingOnly = settings.chargingOnly,
                minBatteryPercent = settings.minBatteryPercent,
            )
        } else {
            Effective(
                scheduleHours = rule.scheduleHours,
                networkMode = rule.networkMode,
                allowedWifiNames = rule.allowedWifiNames.map { it.trim() }.filter { it.isNotEmpty() },
                syncOnRoaming = rule.syncOnRoaming,
                chargingOnly = rule.chargingOnly,
                minBatteryPercent = rule.minBatteryPercent.coerceIn(0, 100),
            )
        }

    /**
     * Latest non-deferred log timestamp per rule id. DEFERRED entries are
     * recorded for health/inspector visibility but are not actual runs, so a
     * rule blocked by network/battery conditions stays eligible/blocked on
     * WorkManager retry instead of becoming NOT_DUE for a full schedule.
     */
    fun latestRunByRule(logs: List<SyncLogEntry>): Map<String, Long> =
        logs.filter { it.outcome != LogOutcome.DEFERRED }
            .mapNotNull { entry -> entry.ruleId?.let { it to entry.timestampEpochMs } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.max() }

    fun status(
        rule: FolderRule,
        settings: AppSettings,
        lastRunAtMs: Long?,
        nowMs: Long,
        batteryPercent: Int,
        charging: Boolean,
        network: NetworkSnapshot,
    ): Status {
        if (!rule.enabled) return Status.MANUAL_ONLY
        if (!network.connected) return Status.NETWORK
        val eff = effective(rule, settings)
        if (rule.perFolderConditions) {
            if (eff.scheduleHours <= 0) return Status.MANUAL_ONLY
            if (lastRunAtMs != null && nowMs - lastRunAtMs < eff.scheduleHours * 3_600_000L) {
                return Status.NOT_DUE
            }
        }
        if (eff.networkMode == NetworkMode.WIFI_ONLY && !network.unmetered) return Status.NETWORK
        if (eff.allowedWifiNames.isNotEmpty()) {
            val name = network.wifiName?.trim()?.trim('"')
            if (name.isNullOrEmpty() || eff.allowedWifiNames.none { it.equals(name, ignoreCase = true) }) {
                return Status.NETWORK
            }
        }
        if (!eff.syncOnRoaming && network.roaming) return Status.NETWORK
        val batteryOk = SyncConstraints.shouldRunNow(
            batteryPercent = batteryPercent,
            isCharging = charging,
            minBatteryPercent = eff.minBatteryPercent,
            chargingOnly = eff.chargingOnly,
        )
        if (!batteryOk) return Status.BATTERY
        return Status.ELIGIBLE
    }

    fun eligibleRuleIds(
        state: AppState,
        batteryPercent: Int,
        charging: Boolean,
        network: NetworkSnapshot,
        nowMs: Long,
    ): Set<String> {
        val lastRuns = latestRunByRule(state.logs)
        return state.rules.filter { it.enabled }.filter { rule ->
            status(rule, state.settings, lastRuns[rule.id], nowMs, batteryPercent, charging, network) == Status.ELIGIBLE
        }.map { it.id }.toSet()
    }

    /** Human-readable deferral reason for Logs (null when eligible). */
    fun describeStatus(status: Status, rule: FolderRule, settings: AppSettings): String? = when (status) {
        Status.ELIGIBLE -> null
        Status.MANUAL_ONLY -> "manual sync only"
        Status.NOT_DUE -> "not due yet"
        Status.NETWORK -> {
            val eff = effective(rule, settings)
            when {
                eff.allowedWifiNames.isNotEmpty() -> "waiting for allowed Wi-Fi (${eff.allowedWifiNames.joinToString(", ")})"
                eff.networkMode == NetworkMode.WIFI_ONLY -> "waiting for Wi-Fi / unmetered network"
                !eff.syncOnRoaming -> "waiting for non-roaming network"
                else -> "waiting for network"
            }
        }
        Status.BATTERY -> "waiting for battery/charging conditions"
    }
}
