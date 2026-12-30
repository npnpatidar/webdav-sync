package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule

/**
 * Pure, JVM-testable helpers for the expanded network/device condition fields
 * (AUTO-03 UI): Ethernet/USB/VPN allow toggles, power-save/thermal pauses and
 * optional minimum network speed. Mirrors [RuleConditions] scope precedence.
 */
object ConditionFormUi {

    data class ConditionDraft(
        val allowEthernet: Boolean = true,
        val allowUsb: Boolean = true,
        val allowVpn: Boolean = true,
        val pauseInPowerSave: Boolean = false,
        val pauseOnThermalStress: Boolean = false,
        val minNetworkSpeedKbpsText: String = "0",
    ) {
        fun build(): ConditionBuild = ConditionFormUi.build(this)
    }

    data class ConditionBuild(
        val allowEthernet: Boolean,
        val allowUsb: Boolean,
        val allowVpn: Boolean,
        val pauseInPowerSave: Boolean,
        val pauseOnThermalStress: Boolean,
        val minNetworkSpeedKbps: Int,
        val speedError: String? = null,
    ) {
        val errors: List<String>
            get() = listOfNotNull(speedError)
        val valid: Boolean get() = errors.isEmpty()
    }

    fun parseSpeedKbps(text: String): Pair<Int?, String?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0 to null
        val value = trimmed.toIntOrNull()
            ?: return null to "Minimum network speed: enter a whole number of kbps (0 = off)"
        if (value < 0) {
            return null to "Minimum network speed: must be 0 or more (0 = off)"
        }
        return value to null
    }

    fun build(draft: ConditionDraft): ConditionBuild {
        val (speed, error) = parseSpeedKbps(draft.minNetworkSpeedKbpsText)
        return ConditionBuild(
            allowEthernet = draft.allowEthernet,
            allowUsb = draft.allowUsb,
            allowVpn = draft.allowVpn,
            pauseInPowerSave = draft.pauseInPowerSave,
            pauseOnThermalStress = draft.pauseOnThermalStress,
            minNetworkSpeedKbps = speed ?: 0,
            speedError = error,
        )
    }

    fun draftFromRule(rule: FolderRule?): ConditionDraft = if (rule == null) {
        ConditionDraft()
    } else {
        ConditionDraft(
            allowEthernet = rule.allowEthernet,
            allowUsb = rule.allowUsb,
            allowVpn = rule.allowVpn,
            pauseInPowerSave = rule.pauseInPowerSave,
            pauseOnThermalStress = rule.pauseOnThermalStress,
            minNetworkSpeedKbpsText = rule.minNetworkSpeedKbps.toString(),
        )
    }

    fun draftFromSettings(settings: AppSettings): ConditionDraft = ConditionDraft(
        allowEthernet = settings.allowEthernet,
        allowUsb = settings.allowUsb,
        allowVpn = settings.allowVpn,
        pauseInPowerSave = settings.pauseInPowerSave,
        pauseOnThermalStress = settings.pauseOnThermalStress,
        minNetworkSpeedKbpsText = settings.minNetworkSpeedKbps.toString(),
    )

    /** Saveable-state encoder for [ConditionDraft] (raw text preserved). */
    fun encodeDraft(draft: ConditionDraft): List<Any> = listOf(
        draft.allowEthernet,
        draft.allowUsb,
        draft.allowVpn,
        draft.pauseInPowerSave,
        draft.pauseOnThermalStress,
        draft.minNetworkSpeedKbpsText,
    )

    fun decodeDraft(saved: List<Any>): ConditionDraft = ConditionDraft(
        allowEthernet = saved.getOrElse(0) { true } as? Boolean ?: true,
        allowUsb = saved.getOrElse(1) { true } as? Boolean ?: true,
        allowVpn = saved.getOrElse(2) { true } as? Boolean ?: true,
        pauseInPowerSave = saved.getOrElse(3) { false } as? Boolean ?: false,
        pauseOnThermalStress = saved.getOrElse(4) { false } as? Boolean ?: false,
        minNetworkSpeedKbpsText = saved.getOrElse(5) { "0" } as? String ?: "0",
    )

    /** Non-default status chips for cards/summaries (empty when all defaults). */
    fun activeChips(
        allowEthernet: Boolean,
        allowUsb: Boolean,
        allowVpn: Boolean,
        pauseInPowerSave: Boolean,
        pauseOnThermalStress: Boolean,
        minNetworkSpeedKbps: Int,
    ): List<String> = buildList {
        if (!allowEthernet) add("Ethernet blocked")
        if (!allowUsb) add("USB blocked")
        if (!allowVpn) add("VPN blocked")
        if (pauseInPowerSave) add("Pause in battery saver")
        if (pauseOnThermalStress) add("Pause on thermal stress")
        if (minNetworkSpeedKbps > 0) add("Min speed $minNetworkSpeedKbps kbps")
    }

    fun activeChips(build: ConditionBuild): List<String> = activeChips(
        build.allowEthernet,
        build.allowUsb,
        build.allowVpn,
        build.pauseInPowerSave,
        build.pauseOnThermalStress,
        build.minNetworkSpeedKbps,
    )

    fun activeChips(rule: FolderRule): List<String> = activeChips(
        rule.allowEthernet,
        rule.allowUsb,
        rule.allowVpn,
        rule.pauseInPowerSave,
        rule.pauseOnThermalStress,
        rule.minNetworkSpeedKbps,
    )

    fun summary(
        allowEthernet: Boolean,
        allowUsb: Boolean,
        allowVpn: Boolean,
        pauseInPowerSave: Boolean,
        pauseOnThermalStress: Boolean,
        minNetworkSpeedKbps: Int,
    ): String {
        val chips = activeChips(
            allowEthernet,
            allowUsb,
            allowVpn,
            pauseInPowerSave,
            pauseOnThermalStress,
            minNetworkSpeedKbps,
        )
        return if (chips.isEmpty()) {
            "Ethernet/USB/VPN allowed · no power/thermal/speed pauses"
        } else {
            chips.joinToString(" · ")
        }
    }

    fun summary(build: ConditionBuild): String = summary(
        build.allowEthernet,
        build.allowUsb,
        build.allowVpn,
        build.pauseInPowerSave,
        build.pauseOnThermalStress,
        build.minNetworkSpeedKbps,
    )

    /** Effective condition summary for a rule (per-folder override or global). */
    fun effectiveSummary(rule: FolderRule, settings: AppSettings): String =
        if (rule.perFolderConditions) {
            summary(
                rule.allowEthernet,
                rule.allowUsb,
                rule.allowVpn,
                rule.pauseInPowerSave,
                rule.pauseOnThermalStress,
                rule.minNetworkSpeedKbps,
            )
        } else {
            summary(
                settings.allowEthernet,
                settings.allowUsb,
                settings.allowVpn,
                settings.pauseInPowerSave,
                settings.pauseOnThermalStress,
                settings.minNetworkSpeedKbps,
            )
        }

    fun effectiveChips(rule: FolderRule, settings: AppSettings): List<String> =
        if (rule.perFolderConditions) {
            activeChips(rule)
        } else {
            activeChips(
                settings.allowEthernet,
                settings.allowUsb,
                settings.allowVpn,
                settings.pauseInPowerSave,
                settings.pauseOnThermalStress,
                settings.minNetworkSpeedKbps,
            )
        }
}
