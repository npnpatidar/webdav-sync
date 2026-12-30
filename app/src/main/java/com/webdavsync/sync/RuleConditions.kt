package com.webdavsync.sync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncLogEntry
import java.time.ZoneId

/**
 * Per-folder scheduling/connection/device conditions evaluated before a
 * scheduled (WorkManager) sync run. Manual "Sync now" bypasses all of them.
 * Pure JVM logic, unit-testable.
 *
 * Scope precedence: a rule with [FolderRule.perFolderConditions] true uses its
 * own scheduleSpec (when non-null, otherwise legacy scheduleHours) and its own
 * condition fields. A rule with perFolderConditions false uses the global
 * [AppSettings] scheduleSpec (when non-null, otherwise scheduleHours) and the
 * global condition fields. Legacy behavior is unchanged when scheduleSpec is
 * null.
 */
object RuleConditions {

    /**
     * Snapshot of network/device state. All newer fields default to safe
     * legacy values so old tests/callers keep their previous behavior.
     * - [unmetered]/[metered]: ConnectivityManager NET_CAPABILITY_NOT_METERED.
     *   Production sync worker sets `metered = !unmetered` from capabilities;
     *   snapshots are treated conservatively as metered when either
     *   `metered == true` or `unmetered == false` (so conflicting fields such
     *   as unmetered=true, metered=true count as metered; legacy default
     *   `unmetered=false, metered=false` also counts as metered/unknown).
     *   ANY_NETWORK allows metered networks; WIFI_ONLY requires an unmetered
     *   link AND an allowed transport.
     * - [ethernet]/[usb]: active transport; allowed in both modes only when
     *   [Effective.allowEthernet]/[Effective.allowUsb] are true (legacy defaults
     *   true). Under WIFI_ONLY they also require an unmetered link.
     * - [vpn]: active VPN transport; deferred with [Status.VPN] when allowVpn is false.
     * - [networkSpeedKbps]: downstream link kbps (null/0 = unknown; unknown
     *   never defers against minNetworkSpeedKbps).
     * - [powerSave]/[thermalStatus]: PowerManager battery saver and thermal
     *   status (0 none .. 6 shutdown; >= [THERMAL_MODERATE] is "stress").
     */
    data class NetworkSnapshot(
        val connected: Boolean = true,
        val unmetered: Boolean = false,
        val wifiName: String? = null,
        val roaming: Boolean = false,
        val ethernet: Boolean = false,
        val vpn: Boolean = false,
        val metered: Boolean = false,
        val usb: Boolean = false,
        val networkSpeedKbps: Int? = null,
        val powerSave: Boolean = false,
        val thermalStatus: Int = 0,
    )

    data class Effective(
        val scheduleHours: Int,
        val networkMode: NetworkMode,
        val allowedWifiNames: List<String>,
        val syncOnRoaming: Boolean,
        val chargingOnly: Boolean,
        val minBatteryPercent: Int,
        val scheduleSpec: ScheduleSpec? = null,
        val allowEthernet: Boolean = true,
        val allowUsb: Boolean = true,
        val allowVpn: Boolean = true,
        val pauseInPowerSave: Boolean = false,
        val pauseOnThermalStress: Boolean = false,
        val minNetworkSpeedKbps: Int = 0,
    )

    enum class Status {
        ELIGIBLE,
        MANUAL_ONLY,
        NOT_DUE,
        NETWORK,
        VPN,
        BATTERY,
        POWER_SAVE,
        THERMAL,
        SPEED,
        SCHEDULE_WINDOW,
        SCHEDULE_WEEKDAY,
        SKIP_RECENT,
        INVALID_SCHEDULE,
    }

    /** Android PowerManager.THERMAL_STATUS_MODERATE = 2; >= this defers when enabled. */
    const val THERMAL_MODERATE = 2

    /**
     * True only for genuine transient deferrals worth logging and retrying
     * with WorkManager backoff (network/VPN/battery/power/thermal/speed).
     * Routine schedule states (NOT_DUE, MANUAL_ONLY, SCHEDULE_WINDOW,
     * SCHEDULE_WEEKDAY, SKIP_RECENT) and INVALID_SCHEDULE are normal
     * waiting/invalid states: the worker returns success without DEFERRED log
     * churn or retry backoff. INVALID_SCHEDULE stays diagnosable through
     * [describeStatus] (and schedule validation errors) without repeated logs.
     */
    fun isDeferralStatus(status: Status): Boolean = when (status) {
        Status.ELIGIBLE, Status.MANUAL_ONLY, Status.NOT_DUE, Status.SCHEDULE_WINDOW,
        Status.SCHEDULE_WEEKDAY, Status.SKIP_RECENT, Status.INVALID_SCHEDULE -> false
        Status.NETWORK, Status.VPN, Status.BATTERY, Status.POWER_SAVE, Status.THERMAL,
        Status.SPEED -> true
    }

    fun effective(rule: FolderRule, settings: AppSettings): Effective =
        if (!rule.perFolderConditions) {
            Effective(
                scheduleHours = settings.scheduleHours,
                networkMode = settings.networkMode,
                allowedWifiNames = emptyList(),
                syncOnRoaming = true,
                chargingOnly = settings.chargingOnly,
                minBatteryPercent = settings.minBatteryPercent,
                scheduleSpec = settings.scheduleSpec,
                allowEthernet = settings.allowEthernet,
                allowUsb = settings.allowUsb,
                allowVpn = settings.allowVpn,
                pauseInPowerSave = settings.pauseInPowerSave,
                pauseOnThermalStress = settings.pauseOnThermalStress,
                minNetworkSpeedKbps = settings.minNetworkSpeedKbps.coerceAtLeast(0),
            )
        } else {
            Effective(
                scheduleHours = rule.scheduleHours,
                networkMode = rule.networkMode,
                allowedWifiNames = rule.allowedWifiNames.map { it.trim() }.filter { it.isNotEmpty() },
                syncOnRoaming = rule.syncOnRoaming,
                chargingOnly = rule.chargingOnly,
                minBatteryPercent = rule.minBatteryPercent.coerceIn(0, 100),
                scheduleSpec = rule.scheduleSpec,
                allowEthernet = rule.allowEthernet,
                allowUsb = rule.allowUsb,
                allowVpn = rule.allowVpn,
                pauseInPowerSave = rule.pauseInPowerSave,
                pauseOnThermalStress = rule.pauseOnThermalStress,
                minNetworkSpeedKbps = rule.minNetworkSpeedKbps.coerceAtLeast(0),
            )
        }

    /**
     * Latest non-deferred log timestamp per rule id. DEFERRED entries are
     * recorded for health/inspector visibility but are not actual runs, so a
     * rule blocked by network/battery conditions stays eligible/blocked on
     * WorkManager retry instead of becoming NOT_DUE for a full schedule.
     * When [nowMs] is supplied, future timestamps (clock rollback/corrupt logs)
     * are ignored so they cannot stall a schedule; [status] and
     * [ScheduleEvaluator.evaluate] also defensively ignore future last-run
     * values. Limitation: [SyncLogEntry] has no trigger field, so a manual
     * "Sync now" run is indistinguishable from a scheduled run and does reset
     * the scheduled cadence (documented; UI/trigger metadata is a later phase).
     */
    fun latestRunByRule(logs: List<SyncLogEntry>, nowMs: Long? = null): Map<String, Long> =
        logs.filter { it.outcome != LogOutcome.DEFERRED }
            .filter { nowMs == null || it.timestampEpochMs <= nowMs }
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
        zone: ZoneId = ZoneId.systemDefault(),
    ): Status {
        if (!rule.enabled) return Status.MANUAL_ONLY
        val eff = effective(rule, settings)
        // Schedule/eligibility is evaluated before network connectivity so
        // manual-only and routine waiting states are reported accurately even
        // offline (e.g. MANUAL_ONLY rather than NETWORK).
        if (eff.scheduleSpec != null) {
            val evaluation = ScheduleEvaluator.evaluate(eff.scheduleSpec, nowMs, lastRunAtMs, zone)
            if (!evaluation.due) {
                return when (evaluation.block) {
                    ScheduleEvaluator.Block.WEEKDAY -> Status.SCHEDULE_WEEKDAY
                    ScheduleEvaluator.Block.WINDOW -> Status.SCHEDULE_WINDOW
                    ScheduleEvaluator.Block.SKIP_RECENT -> Status.SKIP_RECENT
                    ScheduleEvaluator.Block.INVALID,
                    ScheduleEvaluator.Block.IMPOSSIBLE,
                    null -> Status.INVALID_SCHEDULE
                    ScheduleEvaluator.Block.INTERVAL_NOT_DUE,
                    ScheduleEvaluator.Block.CRON_NOT_DUE -> Status.NOT_DUE
                }
            }
        } else {
            // Legacy scheduleHours applies to BOTH per-folder and global-scope
            // rules (global rules use settings.scheduleHours). 0 = manual only;
            // >0 = interval gated from the last actual non-DEFERRED run.
            if (eff.scheduleHours <= 0) return Status.MANUAL_ONLY
            val effectiveLast = lastRunAtMs?.takeIf { it <= nowMs }
            if (effectiveLast != null && nowMs - effectiveLast < eff.scheduleHours * 3_600_000L) {
                return Status.NOT_DUE
            }
        }
        if (!network.connected) return Status.NETWORK

        if (!eff.allowVpn && network.vpn) return Status.VPN
        // Transport allow flags apply in both modes; under WIFI_ONLY the link
        // must additionally be unmetered. Conservative metered check treats
        // conflicting snapshots as metered.
        if (network.ethernet && !eff.allowEthernet) return Status.NETWORK
        if (network.usb && !eff.allowUsb) return Status.NETWORK
        if (eff.networkMode == NetworkMode.WIFI_ONLY) {
            val unmetered = network.unmetered && !network.metered
            if (!unmetered) return Status.NETWORK
        }
        if (eff.allowedWifiNames.isNotEmpty()) {
            val name = network.wifiName?.trim()?.trim('"')
            if (name.isNullOrEmpty() || eff.allowedWifiNames.none { it.equals(name, ignoreCase = true) }) {
                return Status.NETWORK
            }
        }
        if (!eff.syncOnRoaming && network.roaming) return Status.NETWORK
        if (eff.minNetworkSpeedKbps > 0 &&
            network.networkSpeedKbps != null &&
            network.networkSpeedKbps > 0 &&
            network.networkSpeedKbps < eff.minNetworkSpeedKbps
        ) {
            return Status.SPEED
        }
        val batteryOk = SyncConstraints.shouldRunNow(
            batteryPercent = batteryPercent,
            isCharging = charging,
            minBatteryPercent = eff.minBatteryPercent,
            chargingOnly = eff.chargingOnly,
        )
        if (!batteryOk) return Status.BATTERY
        if (eff.pauseInPowerSave && network.powerSave) return Status.POWER_SAVE
        if (eff.pauseOnThermalStress && network.thermalStatus >= THERMAL_MODERATE) return Status.THERMAL
        return Status.ELIGIBLE
    }

    fun eligibleRuleIds(
        state: AppState,
        batteryPercent: Int,
        charging: Boolean,
        network: NetworkSnapshot,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Set<String> {
        val lastRuns = latestRunByRule(state.logs, nowMs)
        return state.rules.filter { it.enabled }.filter { rule ->
            status(
                rule = rule,
                settings = state.settings,
                lastRunAtMs = lastRuns[rule.id],
                nowMs = nowMs,
                batteryPercent = batteryPercent,
                charging = charging,
                network = network,
                zone = zone,
            ) == Status.ELIGIBLE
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
                !eff.syncOnRoaming -> "waiting for non-roaming network"
                eff.networkMode == NetworkMode.WIFI_ONLY -> {
                    val disabled = listOfNotNull(
                        if (!eff.allowEthernet) "Ethernet disabled" else null,
                        if (!eff.allowUsb) "USB disabled" else null,
                    )
                    "waiting for Wi-Fi / unmetered network" +
                        if (disabled.isEmpty()) "" else " (${disabled.joinToString(", ")})"
                }
                !eff.allowEthernet || !eff.allowUsb -> {
                    val disabled = listOfNotNull(
                        if (!eff.allowEthernet) "Ethernet disabled" else null,
                        if (!eff.allowUsb) "USB disabled" else null,
                    )
                    "waiting for allowed network transport (${disabled.joinToString(", ")})"
                }
                else -> "waiting for network"
            }
        }
        Status.VPN -> "waiting for VPN to be disabled"
        Status.BATTERY -> "waiting for battery/charging conditions"
        Status.POWER_SAVE -> "waiting for battery saver to be turned off"
        Status.THERMAL -> "waiting for device to cool down (thermal stress)"
        Status.SPEED -> {
            val eff = effective(rule, settings)
            "waiting for network speed (minimum ${eff.minNetworkSpeedKbps} kbps)"
        }
        Status.SCHEDULE_WINDOW -> "outside schedule window"
        Status.SCHEDULE_WEEKDAY -> "waiting for allowed weekday"
        Status.SKIP_RECENT -> {
            val minutes = effective(rule, settings).scheduleSpec?.skipIfRecentMinutes
            if (minutes != null) {
                "skip-if-recent: last run was within $minutes min"
            } else {
                "skip-if-recent"
            }
        }
        Status.INVALID_SCHEDULE -> {
            val spec = effective(rule, settings).scheduleSpec
            val errors = spec?.let { ScheduleEvaluator.validate(it) }.orEmpty()
            if (errors.isNotEmpty()) {
                "invalid schedule: ${errors.joinToString("; ")}"
            } else {
                "schedule has no upcoming run"
            }
        }
    }
}
