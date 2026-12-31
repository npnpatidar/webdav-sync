package com.webdavsync.ui

import com.webdavsync.automation.AutomationAction
import com.webdavsync.automation.AutomationDeepLinkEvent
import com.webdavsync.automation.AutomationRequest
import com.webdavsync.automation.DeepLink
import com.webdavsync.automation.DeepLinkAccessPolicy
import com.webdavsync.automation.DeepLinkBuilder
import com.webdavsync.automation.DeepLinkErrorCode
import com.webdavsync.automation.DeepLinkIntentResult
import com.webdavsync.automation.DeepLinkParseResult
import com.webdavsync.automation.DeepLinkParser
import com.webdavsync.automation.PluginAction

/**
 * Pure UI helpers for AUTO-04 deep-link navigation/confirmation and the
 * automation settings/plugin surface. Android/Compose wiring lives in App.kt
 * and AutomationPluginActivity.kt.
 */
object AutomationUi {
    const val DEEP_LINK_INVALID_MESSAGE: String = "This WebDAV Sync link is not valid."
    const val DEEP_LINK_RULE_NOT_FOUND_MESSAGE: String = "Folder rule not found."

    const val SETTINGS_SECURITY_HELP: String =
        "External broadcasts are protected by the signature permission " +
            "com.webdavsync.permission.TRIGGER_AUTOMATION (same-signer callers only). " +
            "On Android 14+ caller identity comes from the system-supplied sender UID; on older " +
            "Android versions the caller package cannot be resolved, so the manifest signature " +
            "permission is the primary control and Logs show \"permission-verified\" rather than " +
            "a package name. Automation sync requests respect each rule's schedule and device " +
            "conditions unless BYPASS_CONDITIONS is explicitly true; disabled rules and all sync " +
            "safety checks always apply. Pause/Cancel only ask the active transfer to stop at a safe " +
            "file boundary. Audited interactions: broadcasts, automation worker runs, plugin fire " +
            "attempts (disabled/malformed/unapproved denials are rate-limited), and deep-link sync " +
            "confirm/cancel/not-found outcomes; navigation links, invalid links and plugin editor " +
            "interactions are not audited. Logs never include secrets or raw extras. Deep links " +
            "(webdavsync://) never sync automatically: sync links always require in-app " +
            "confirmation after app lock. Pending deep-link confirmations are kept only in " +
            "Android saved instance state; if the task is cleared or the system kills the process, " +
            "the pending confirmation is lost and the link must be opened again. " +
            "Tasker/MacroDroid/Locale plugin actions are disabled by " +
            "default and only bundles explicitly saved in the plugin editor are accepted; plugin " +
            "hosts have no caller authentication, so when enabled any installed app can replay an " +
            "approved bundle you configured. Keep the toggle off if you do not use automation " +
            "plugins. Importing a configuration archive always disables automation plugins and " +
            "clears saved plugin approvals; turning the plugin toggle off and saving also clears " +
            "saved approvals. Re-enable the toggle explicitly in Settings and save plugin actions " +
            "again in the plugin editor if needed."

    const val PLUGIN_SETTING_SUBTITLE: String =
        "Allow Locale/Tasker/MacroDroid-compatible plugins to run actions you saved in the " +
            "plugin editor. Disabled by default; unapproved bundles are rejected and accepted " +
            "triggers are audited."

    const val PLUGIN_ENABLE_WARNING: String =
        "Security limits: plugin hosts are not authenticated by Android, so while this is on " +
            "any app on this device could send a plugin fire request and replay any bundle you " +
            "approved in the plugin editor. Unapproved bundles are rejected; denied attempts are " +
            "rate-limited in Logs. Configured actions respect conditions unless you explicitly " +
            "choose bypass in the plugin editor; disabled rules and safety brakes still apply. " +
            "Audit entries are written to Logs."

    const val PLUGIN_BYPASS_WARNING: String =
        "Bypass conditions? This plugin action will skip the rule's schedule and device " +
            "condition gates (Wi-Fi/network, battery, charging, power-save, thermal, speed). " +
            "Disabled rules and sync safety checks still apply. The approved bundle includes " +
            "bypass, and any installed app can replay that approved bundle while plugin actions " +
            "are enabled. Only enable this if you trust every automation that can edit or fire " +
            "this plugin."

    const val PLUGIN_EDITOR_TITLE: String = "WebDAV Sync action"
    const val PLUGIN_EDITOR_SYNC_NOTE: String =
        "Sync actions respect schedule and device conditions by default. Disabled rules and " +
            "safety checks always apply."

    enum class DeepLinkDestination {
        SETTINGS,
        LOGS,
        TRANSFER,
        RULE,
        SYNC_CONFIRMATION,
    }

    data class DeepLinkNavigation(
        val destination: DeepLinkDestination,
        val ruleId: String? = null,
        val bypassConditions: Boolean = false,
        val requiresUserConfirmation: Boolean = false,
    )

    fun navigationFor(link: DeepLink): DeepLinkNavigation = when (link) {
        DeepLink.Settings -> DeepLinkNavigation(DeepLinkDestination.SETTINGS)
        DeepLink.Logs -> DeepLinkNavigation(DeepLinkDestination.LOGS)
        DeepLink.Transfer -> DeepLinkNavigation(DeepLinkDestination.TRANSFER)
        is DeepLink.Rule -> DeepLinkNavigation(DeepLinkDestination.RULE, ruleId = link.ruleId)
        is DeepLink.SyncRule -> DeepLinkNavigation(
            destination = DeepLinkDestination.SYNC_CONFIRMATION,
            ruleId = link.ruleId,
            bypassConditions = link.bypassConditions,
            requiresUserConfirmation = DeepLinkAccessPolicy.requiresUserConfirmation(link),
        )
    }

    data class SyncConfirmationModel(
        val ruleId: String,
        val bypassConditions: Boolean,
        val title: String,
        val message: String,
        val details: List<String>,
        val confirmLabel: String,
        val cancelLabel: String,
    )

    fun syncConfirmation(ruleName: String?, link: DeepLink.SyncRule): SyncConfirmationModel {
        val safeName = ruleName?.trim()?.takeIf { it.isNotEmpty() }
        val target = safeName ?: link.ruleId
        val message = if (link.bypassConditions) {
            "Sync \"$target\" now? This link asks to bypass the rule's schedule and device " +
                "conditions. Disabled rules, sync safety brakes, trash-before-delete and " +
                "encryption checks still apply."
        } else {
            "Sync \"$target\" now? The rule's schedule and device conditions are checked " +
                "first; if they are not met, nothing runs. Sync safety checks always apply."
        }
        val details = buildList {
            add("Requested by an external webdavsync:// link.")
            if (link.bypassConditions) {
                add("Conditions bypass requested — confirm only if you trust this link.")
            } else {
                add("Condition gates remain enforced (default).")
            }
            add("Nothing runs until you confirm.")
        }
        return SyncConfirmationModel(
            ruleId = link.ruleId,
            bypassConditions = link.bypassConditions,
            title = if (link.bypassConditions) "Confirm bypass sync?" else "Confirm sync?",
            message = message,
            details = details,
            confirmLabel = if (link.bypassConditions) "Sync and bypass conditions" else "Sync now",
            cancelLabel = "Cancel",
        )
    }

    fun pluginActionLabel(action: PluginAction): String = when (action) {
        PluginAction.SYNC_RULE -> "Sync one folder rule"
        PluginAction.SYNC_ALL -> "Sync all enabled rules"
        PluginAction.PAUSE_SYNC -> "Pause active sync"
        PluginAction.CANCEL_SYNC -> "Cancel active sync"
        PluginAction.OPEN_RULE -> "Open a folder rule"
    }

    fun pluginActionNeedsRule(action: PluginAction): Boolean =
        action == PluginAction.SYNC_RULE || action == PluginAction.OPEN_RULE

    fun pluginActionSupportsBypass(action: PluginAction): Boolean =
        action == PluginAction.SYNC_RULE || action == PluginAction.SYNC_ALL

    fun pluginActionToAutomationAction(action: PluginAction): AutomationAction = when (action) {
        PluginAction.SYNC_RULE -> AutomationAction.SYNC_RULE
        PluginAction.SYNC_ALL -> AutomationAction.SYNC_ALL
        PluginAction.PAUSE_SYNC -> AutomationAction.PAUSE_SYNC
        PluginAction.CANCEL_SYNC -> AutomationAction.CANCEL_SYNC
        PluginAction.OPEN_RULE -> AutomationAction.OPEN_RULE
    }

    fun pluginRequestSummary(
        action: PluginAction,
        ruleName: String?,
        bypassConditions: Boolean,
    ): String = buildString {
        append(pluginActionLabel(action))
        if (ruleName != null && ruleName.isNotBlank()) append(": $ruleName")
        if (pluginActionSupportsBypass(action) && bypassConditions) append(" (bypass conditions)")
    }

    /** Safe user-visible result message for a dispatched automation request. */
    fun resultMessage(request: AutomationRequest, outcome: String): String = when (outcome) {
        "TRIGGERED" -> if (request is AutomationRequest.SyncRule || request is AutomationRequest.SyncAll) {
            "Sync requested."
        } else {
            "Automation request sent."
        }
        "NO_OP" -> "Automation request had nothing to do."
        "NOT_FOUND" -> "Folder rule not found."
        "FAILED" -> "Automation request failed."
        else -> "Automation request processed."
    }

    fun settingsAutomationSummary(enabled: Boolean): String =
        if (enabled) "Automation plugins enabled (audited)" else "Automation plugins disabled"

    fun pluginEnabledStatus(enabled: Boolean): String =
        if (enabled) "Enabled — any installed app can fire configured plugin actions" else "Disabled"

    /**
     * Pending deep-link sync confirmation model state that is safe to restore
     * from saved instance state: only the canonical route + rule name (no
     * secrets). The confirmation model is rebuilt deterministically.
     */
    data class PendingSyncConfirmation(
        val ruleId: String,
        val bypassConditions: Boolean,
        val ruleName: String? = null,
    ) {
        fun toModel(): SyncConfirmationModel = syncConfirmation(
            ruleName = ruleName,
            link = DeepLink.SyncRule(ruleId, bypassConditions),
        )

        fun route(): String = DeepLinkBuilder.ruleSync(ruleId, bypassConditions)
    }

    fun pendingSyncConfirmation(link: DeepLink.SyncRule, ruleName: String?): PendingSyncConfirmation =
        PendingSyncConfirmation(
            ruleId = link.ruleId,
            bypassConditions = link.bypassConditions,
            ruleName = ruleName,
        )

    fun pendingSyncConfirmationFromRoute(route: String?, ruleName: String?): PendingSyncConfirmation? {
        if (route.isNullOrEmpty()) return null
        val parsed = DeepLinkParser.parse(route) as? DeepLinkParseResult.Success ?: return null
        val link = parsed.link as? DeepLink.SyncRule ?: return null
        return PendingSyncConfirmation(link.ruleId, link.bypassConditions, ruleName)
    }

    private const val DEEP_LINK_INVALID_EVENT_PREFIX = "invalid:"

    /** Saveable encoding of a pending deep-link event (route or safe error code). */
    fun encodeDeepLinkEvent(event: AutomationDeepLinkEvent?): String? {
        if (event == null) return null
        return when (val result = event.result) {
            is DeepLinkIntentResult.None -> null
            is DeepLinkIntentResult.Valid -> DeepLinkBuilder.build(result.link)
            is DeepLinkIntentResult.Invalid ->
                DEEP_LINK_INVALID_EVENT_PREFIX + result.code.name
        }
    }

    fun decodeDeepLinkEvent(id: Long, encoded: String?): AutomationDeepLinkEvent? {
        if (id <= 0L || encoded.isNullOrEmpty()) return null
        val result: DeepLinkIntentResult = if (encoded.startsWith(DEEP_LINK_INVALID_EVENT_PREFIX)) {
            val codeName = encoded.removePrefix(DEEP_LINK_INVALID_EVENT_PREFIX)
            val code = DeepLinkErrorCode.entries.firstOrNull { it.name == codeName } ?: return null
            DeepLinkIntentResult.Invalid(code)
        } else {
            when (val parsed = DeepLinkParser.parse(encoded)) {
                is DeepLinkParseResult.Success -> DeepLinkIntentResult.Valid(parsed.link)
                is DeepLinkParseResult.Invalid -> return null
            }
        }
        return AutomationDeepLinkEvent(id, result)
    }

    data class RuleOpenDecision(
        val consume: Boolean,
        val openInspector: Boolean,
        val promptDiscard: Boolean,
    )

    /**
     * Pure decision for a deep-link `rule/<id>` when a folder-rule form may be
     * open. A dirty form must never be silently discarded: consume the event
     * and prompt the discard confirmation instead of clearing editingId.
     * When a form is open but its dirty state has not been emitted yet after
     * rotation/recreation ([formDirtyKnown] false), defer the decision without
     * consuming the event so restored editingId/ruleToInspect are not cleared
     * before the dirty prompt can be shown.
     */
    fun ruleOpenDecision(
        ruleExists: Boolean,
        dirtyFormOpen: Boolean,
        formOpen: Boolean = false,
        formDirtyKnown: Boolean = true,
    ): RuleOpenDecision = when {
        formOpen && !formDirtyKnown ->
            RuleOpenDecision(consume = false, openInspector = false, promptDiscard = false)
        !ruleExists -> RuleOpenDecision(consume = true, openInspector = false, promptDiscard = false)
        dirtyFormOpen -> RuleOpenDecision(consume = true, openInspector = false, promptDiscard = true)
        else -> RuleOpenDecision(consume = true, openInspector = true, promptDiscard = false)
    }

}
