package com.webdavsync.automation

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.ScheduleEvaluator
import java.time.ZoneId

/** Shared input-data keys for automation-triggered SyncWorker jobs. */
object AutomationWorkerKeys {
    const val KEY_RULE_ID: String = "automation_rule_id"
    const val KEY_BYPASS_CONDITIONS: String = "automation_bypass_conditions"
    const val KEY_AUTOMATION: String = "automation_trigger"
}

/** Validated worker input for automation-triggered runs. */
data class AutomationWorkerInput(
    val automation: Boolean = false,
    val ruleId: String? = null,
    val bypassConditions: Boolean = false,
) {
    /** Blank rule ids mean all enabled rules; whitespace-only is treated as blank. */
    val normalizedRuleId: String? get() = ruleId?.takeIf { it.isNotBlank() }

    val isValid: Boolean
        get() {
            if (!automation) return true
            val id = normalizedRuleId ?: return true
            return AutomationValidation.isValidRuleId(id)
        }

    /**
     * Whether RuleConditions/schedule gates must be evaluated before syncing.
     * Existing manual/retry runs bypass all condition gates; automation runs
     * respect them unless the explicit bypassConditions flag is set.
     */
    fun requiresConditionGate(manual: Boolean): Boolean =
        if (automation) !bypassConditions else !manual
}

sealed interface AutomationWorkerInputResult {
    data class Valid(val input: AutomationWorkerInput) : AutomationWorkerInputResult

    data object Invalid : AutomationWorkerInputResult
}

object AutomationWorkerInputParser {
    /**
     * Parses Android worker input keys. Missing automation=false preserves the
     * exact existing scheduled/manual/retry behavior and ignores stray keys.
     */
    fun parse(
        automation: Boolean,
        ruleId: String?,
        bypassConditions: Boolean,
    ): AutomationWorkerInputResult {
        if (!automation) {
            return AutomationWorkerInputResult.Valid(AutomationWorkerInput(automation = false))
        }
        val normalized = ruleId?.takeIf { it.isNotBlank() }
        if (normalized != null && !AutomationValidation.isValidRuleId(normalized)) {
            return AutomationWorkerInputResult.Invalid
        }
        return AutomationWorkerInputResult.Valid(
            AutomationWorkerInput(
                automation = true,
                ruleId = normalized,
                bypassConditions = bypassConditions,
            ),
        )
    }
}

sealed interface AutomationWorkerPlan {
    data class Run(
        val ruleIds: Set<String>,
        val orderedRuleIds: List<String>,
        val bypassConditions: Boolean,
    ) : AutomationWorkerPlan

    data class Skip(
        val outcome: AuditOutcome,
        val detail: String,
        val targetRuleId: String? = null,
    ) : AutomationWorkerPlan
}

/**
 * Pure automation worker gate. Disabled rules are never run (even with
 * bypassConditions); bypass only skips schedule/device condition gates.
 * Conditions default to enforced when bypassConditions=false.
 */
object AutomationWorkerPlanner {
    fun plan(
        input: AutomationWorkerInput,
        rules: List<FolderRule>,
        logs: List<SyncLogEntry>,
        settings: AppSettings,
        batteryPercent: Int,
        charging: Boolean,
        network: RuleConditions.NetworkSnapshot,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): AutomationWorkerPlan {
        if (!input.automation || !input.isValid) {
            return AutomationWorkerPlan.Skip(
                AuditOutcome.FAILED,
                "Invalid automation worker input.",
            )
        }
        val target = input.normalizedRuleId
        val candidates = if (target != null) rules.filter { it.id == target } else rules
        if (target != null && candidates.isEmpty()) {
            return AutomationWorkerPlan.Skip(
                AuditOutcome.NOT_FOUND,
                "Target rule was not found.",
                target,
            )
        }
        val enabled = candidates.filter { it.enabled }
        if (enabled.isEmpty()) {
            return AutomationWorkerPlan.Skip(
                AuditOutcome.NO_OP,
                if (target != null) "Target rule is disabled." else "No enabled rules.",
                target,
            )
        }
        if (input.bypassConditions) {
            val ordered = orderByPriority(enabled)
            return AutomationWorkerPlan.Run(
                ruleIds = ordered.toSet(),
                orderedRuleIds = ordered,
                bypassConditions = true,
            )
        }
        val lastRuns = RuleConditions.latestRunByRule(logs, nowMs)
        val evaluated = enabled.withIndex().map { (index, rule) ->
            Triple(
                index,
                rule,
                RuleConditions.status(
                    rule = rule,
                    settings = settings,
                    lastRunAtMs = lastRuns[rule.id],
                    nowMs = nowMs,
                    batteryPercent = batteryPercent,
                    charging = charging,
                    network = network,
                    zone = zone,
                ),
            )
        }
        val eligible = evaluated.filter { it.third == RuleConditions.Status.ELIGIBLE }
        if (eligible.isEmpty()) {
            val reasons = evaluated.joinToString(", ") { it.third.name }
            return AutomationWorkerPlan.Skip(
                AuditOutcome.NO_OP,
                "Conditions not met: $reasons",
                target,
            )
        }
        val ordered = eligible
            .sortedWith(
                compareByDescending<Triple<Int, FolderRule, RuleConditions.Status>> {
                    ScheduleEvaluator.effectivePriority(it.second.priority)
                }.thenBy { it.first },
            )
            .map { it.second.id }
        return AutomationWorkerPlan.Run(
            ruleIds = ordered.toSet(),
            orderedRuleIds = ordered,
            bypassConditions = false,
        )
    }

    private fun orderByPriority(rules: List<FolderRule>): List<String> =
        rules.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<FolderRule>> {
                    ScheduleEvaluator.effectivePriority(it.value.priority)
                }.thenBy { it.index },
            )
            .map { it.value.id }
}

/** Raw caller facts resolved at the Android boundary from Binder/PackageManager. */
data class CallerFacts(
    val uid: Int,
    val packageNames: List<String>,
    val permissionGranted: Boolean,
    val ownUid: Int,
    val ownPackage: String,
    /**
     * True when the receiver was reached through the manifest signature
     * permission and the sender UID could not be resolved (pre-API 34).
     */
    val permissionVerified: Boolean = false,
)

/**
 * Pure caller identity mapping (SEC-08). Caller identity is derived from UID,
 * PackageManager package ownership and permission state, never Intent extras.
 */
object AutomationCallerPolicy {
    const val SYSTEM_UID_MAX: Int = 9999

    /**
     * Documented privileged-system allowlist. Only system UIDs carrying one of
     * these packages is treated as privileged; arbitrary apps cannot qualify.
     */
    val PRIVILEGED_SYSTEM_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.shell",
        "com.android.settings",
    )

    fun isPrivilegedSystem(uid: Int, packageName: String): Boolean =
        uid in 0..SYSTEM_UID_MAX && packageName in PRIVILEGED_SYSTEM_PACKAGES

    fun resolve(facts: CallerFacts): CallerIdentity {
        if (facts.uid < 0) {
            // Never fall back to Binder/myUid: an unresolved caller cannot be
            // the same app, privileged, or claim package ownership. Only the
            // manifest permission evidence may authorize it.
            return if (facts.permissionVerified) {
                CallerIdentity(
                    packageName = AutomationSecurity.PERMISSION_VERIFIED_PACKAGE,
                    uid = -1,
                    isSameApp = false,
                    hasPermissionGranted = false,
                    isPrivilegedSystem = false,
                    permissionVerified = true,
                    callerResolved = false,
                )
            } else {
                CallerIdentity(
                    packageName = AutomationSecurity.UNKNOWN_PACKAGE,
                    uid = -1,
                    isSameApp = false,
                    hasPermissionGranted = false,
                    isPrivilegedSystem = false,
                    permissionVerified = false,
                    callerResolved = false,
                )
            }
        }
        val sameApp = facts.uid == facts.ownUid
        val packages = facts.packageNames.map { it.trim() }.filter { it.isNotEmpty() }
        val selected = when {
            sameApp && facts.ownPackage in packages -> facts.ownPackage
            else -> packages.firstOrNull() ?: AutomationSecurity.UNKNOWN_PACKAGE
        }
        val privileged = !sameApp && packages.any { isPrivilegedSystem(facts.uid, it) }
        return CallerIdentity(
            packageName = selected,
            uid = facts.uid,
            isSameApp = sameApp,
            hasPermissionGranted = facts.permissionGranted,
            isPrivilegedSystem = privileged,
            permissionVerified = false,
            callerResolved = true,
        )
    }

    /**
     * Pure receiver identity resolver. API 34+ supplies a real sentFromUid;
     * pre-34 returns -1 and only the manifest signature-permission evidence is
     * used (never Binder.getCallingUid/Process.myUid fallback).
     */
    fun resolveReceiverIdentity(
        sentFromUid: Int,
        permissionEnforced: Boolean,
        factsForUid: (Int) -> CallerFacts,
    ): CallerIdentity {
        if (sentFromUid >= 0) {
            val facts = factsForUid(sentFromUid)
            return resolve(facts.copy(uid = sentFromUid, permissionVerified = false))
        }
        return resolve(
            CallerFacts(
                uid = -1,
                packageNames = emptyList(),
                permissionGranted = false,
                ownUid = -1,
                ownPackage = "",
                permissionVerified = permissionEnforced,
            ),
        )
    }
}

/** Synthetic audit-only caller identities for non-broadcast sources. */
object AutomationCaller {
    const val DEEP_LINK_PACKAGE: String = "deep-link"
    const val PLUGIN_PACKAGE: String = "plugin-host"
    const val WORKER_PACKAGE: String = "automation-worker"

    fun deepLink(): CallerIdentity = CallerIdentity(DEEP_LINK_PACKAGE, uid = -1)

    fun pluginHost(packageName: String? = null, uid: Int = -1): CallerIdentity =
        CallerIdentity(
            packageName = packageName?.takeIf { it.isNotBlank() } ?: PLUGIN_PACKAGE,
            uid = uid,
        )

    fun worker(): CallerIdentity = CallerIdentity(WORKER_PACKAGE, uid = -1)
}

/** Pure conversion of Android Intent extras into the strict parser map. */
object AutomationIntentExtras {
    /**
     * Preserves presence of non-string values as null so allowlisted keys are
     * rejected by strict parsers instead of being coerced. Caps iteration so a
     * hostile Bundle cannot cause unbounded work; overflow still exceeds the
     * parser's extras limit.
     */
    fun fromRaw(raw: Map<String, Any?>?): Map<String, String?> {
        if (raw == null || raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String?>()
        for ((key, value) in raw) {
            if (out.size >= AutomationContract.MAX_EXTRAS_COUNT + 1) break
            out[key] = value as? String
        }
        return out
    }
}

/** Pure mapping of an Intent's data URI into a parsed deep link result. */
sealed interface DeepLinkIntentResult {
    data object None : DeepLinkIntentResult
    data class Valid(val link: DeepLink) : DeepLinkIntentResult
    data class Invalid(val code: DeepLinkErrorCode) : DeepLinkIntentResult {
        val message: String get() = code.message
    }
}

data class AutomationDeepLinkEvent(
    val id: Long,
    val result: DeepLinkIntentResult,
)

object AutomationIntentMapping {
    /**
     * Parses only our own `webdavsync:` scheme; other/missing Intent data is
     * ignored as None (no UI change), while malformed webdavsync links yield a
     * safe Invalid message.
     */
    fun parseDeepLinkData(data: String?): DeepLinkIntentResult {
        if (data.isNullOrEmpty()) return DeepLinkIntentResult.None
        if (!data.startsWith("${DeepLinkParser.SCHEME}:", ignoreCase = true)) {
            return DeepLinkIntentResult.None
        }
        return when (val parsed = DeepLinkParser.parse(data)) {
            is DeepLinkParseResult.Success -> DeepLinkIntentResult.Valid(parsed.link)
            is DeepLinkParseResult.Invalid -> DeepLinkIntentResult.Invalid(parsed.code)
        }
    }
}

/** Strict conversion of raw Android Bundle maps into plugin codec input. */
object PluginExtrasConverter {
    /**
     * Accepts only string keys/values, bounded entry count/key/value sizes and
     * allowlisted keys before delegating to [PluginBundleCodec]. Never coerces
     * numbers/booleans/Bundles/arrays to strings.
     */
    fun fromRaw(raw: Map<*, *>?): PluginDecodeResult {
        if (raw == null || raw.isEmpty()) return PluginDecodeResult.Invalid(PluginErrorCode.EMPTY)
        if (raw.size > AutomationPlugin.MAX_BUNDLE_ENTRIES) {
            return PluginDecodeResult.Invalid(PluginErrorCode.TOO_MANY_ENTRIES)
        }
        val converted = LinkedHashMap<String, String?>()
        for ((rawKey, rawValue) in raw) {
            val key = rawKey as? String
                ?: return PluginDecodeResult.Invalid(PluginErrorCode.INVALID_KEY)
            if (key.isEmpty() || key.length > AutomationPlugin.MAX_KEY_CHARS) {
                return PluginDecodeResult.Invalid(PluginErrorCode.INVALID_KEY)
            }
            if (key !in AutomationPlugin.ALLOWED_BUNDLE_KEYS) {
                return PluginDecodeResult.Invalid(PluginErrorCode.UNEXPECTED_KEY)
            }
            val value = rawValue as? String
                ?: return PluginDecodeResult.Invalid(PluginErrorCode.INVALID_VALUE)
            if (value.length > AutomationPlugin.MAX_VALUE_CHARS) {
                return PluginDecodeResult.Invalid(PluginErrorCode.INVALID_VALUE)
            }
            converted[key] = value
        }
        return PluginBundleCodec.decodeBundle(converted)
    }
}

/** Pure opt-in/malformed security gate for plugin FIRE_SETTING. */
sealed interface PluginFireDecision {
    data class Allowed(val request: PluginRequest) : PluginFireDecision

    data class Denied(val outcome: AuditOutcome, val detail: String) : PluginFireDecision
}

object AutomationPluginPolicy {
    const val DISABLED_DETAIL: String = "Automation plugins are disabled in settings."
    const val UNAPPROVED_DETAIL: String =
        "Plugin bundle is not an approved configuration saved in the plugin editor."

    /**
     * Opt-in plus explicit per-bundle approval is the primary control:
     * Locale/Tasker has no caller signature protocol, so when enabled any
     * installed app can replay any bundle the user explicitly saved/approved
     * in the plugin editor. Unapproved, malformed, or disabled requests fail
     * closed with an audit DENIED. Disabled ignores stored approvals.
     */
    fun evaluateFire(
        enabled: Boolean,
        decode: PluginDecodeResult,
        approvedHashes: Set<String> = emptySet(),
    ): PluginFireDecision {
        if (!enabled) {
            return PluginFireDecision.Denied(AuditOutcome.DENIED, DISABLED_DETAIL)
        }
        return when (decode) {
            is PluginDecodeResult.Invalid -> PluginFireDecision.Denied(
                AuditOutcome.DENIED,
                "Plugin bundle rejected: ${decode.code.name}",
            )
            is PluginDecodeResult.Success -> {
                if (AutomationPluginApprovals.approvedBundleHash(decode.request) in approvedHashes) {
                    PluginFireDecision.Allowed(decode.request)
                } else {
                    PluginFireDecision.Denied(AuditOutcome.DENIED, UNAPPROVED_DETAIL)
                }
            }
        }
    }
}

/** Pure audit construction convenience wrapping [AutomationSecurity]. */
object AutomationAudit {
    fun record(
        caller: CallerIdentity?,
        action: AutomationAction?,
        outcome: AuditOutcome,
        targetRuleId: String? = null,
        detail: String? = null,
        timestampEpochMs: Long = System.currentTimeMillis(),
    ): AuditRecord = AutomationSecurity.auditRecord(
        timestampEpochMs = timestampEpochMs,
        caller = caller,
        action = action,
        outcome = outcome,
        targetRuleId = targetRuleId,
        detail = detail,
    )

    fun logEntry(record: AuditRecord): SyncLogEntry = AutomationSecurity.auditLogEntry(record)
}
