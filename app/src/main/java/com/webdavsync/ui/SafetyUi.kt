package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.SafetyBrake
import com.webdavsync.sync.SafetyLimits
import com.webdavsync.sync.SafetyReason

/**
 * Pure SYNC-11 UI helpers (JVM unit-testable, no Android/Compose imports):
 * settings validation, formatting, blocked-log detection, dialog model and
 * one-shot confirmation intent.
 */
object SafetyUi {
    const val BLOCKED_LOG_TITLE_PREFIX = "Sync blocked by safety brake"
    const val CONFIRM_ONCE_LABEL = "Delete and sync once"
    const val CANCEL_LABEL = "Cancel"
    const val OPT_OUT_WARNING =
        "Bypasses the mass-delete and empty-side brakes for this rule only (logged every run). " +
            "Path/root safety is never bypassed."
    const val SCOPE_NOTE =
        "Trash-retention cleanup (bounded by its configured retention) and explicit per-path " +
            "conflict resolution are not counted toward this brake."

    data class SettingsValidation(
        val maxPercent: Int? = null,
        val maxCount: Int? = null,
        val minCountForPercent: Int? = null,
        val percentError: String? = null,
        val countError: String? = null,
        val minCountError: String? = null,
    ) {
        val valid: Boolean get() = percentError == null && countError == null && minCountError == null &&
            maxPercent != null && maxCount != null && minCountForPercent != null
        val firstError: String? get() = percentError ?: countError ?: minCountError
    }

    fun validateSettings(
        maxPercentText: String,
        maxCountText: String,
        minCountText: String,
    ): SettingsValidation {
        fun parse(text: String, label: String, valid: (Int?) -> Boolean, range: String): Pair<Int?, String?> {
            val value = text.trim().toIntOrNull()
            return when {
                !text.trim().matches(Regex("-?\\d+")) || value == null ->
                    null to "$label must be a whole number ($range)."
                !valid(value) -> null to "$label must be $range."
                else -> value to null
            }
        }
        val (percent, percentError) = parse(
            maxPercentText,
            "Max delete percent",
            SafetyLimits::isValidPercent,
            "1–${SafetyLimits.MAX_PERCENT}",
        )
        val (count, countError) = parse(
            maxCountText,
            "Max delete count",
            SafetyLimits::isValidCount,
            "1–${SafetyLimits.MAX_COUNT}",
        )
        val (minCount, minError) = parse(
            minCountText,
            "Percent floor",
            SafetyLimits::isValidMinCount,
            "1–${SafetyLimits.MAX_MIN_COUNT}",
        )
        return SettingsValidation(
            maxPercent = percent,
            maxCount = count,
            minCountForPercent = minCount,
            percentError = percentError,
            countError = countError,
            minCountError = minError,
        )
    }

    data class RuleOverrideValidation(
        val maxPercent: Int? = null,
        val maxCount: Int? = null,
        val percentError: String? = null,
        val countError: String? = null,
    ) {
        val valid: Boolean get() = percentError == null && countError == null
        val firstError: String? get() = percentError ?: countError
    }

    /** Blank override = null (use global). Non-blank must be a valid in-range integer. */
    fun validateRuleOverrides(maxPercentText: String, maxCountText: String): RuleOverrideValidation {
        fun parseOptional(text: String, label: String, valid: (Int?) -> Boolean, range: String): Pair<Int?, String?> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null to null
            val value = trimmed.toIntOrNull()
            return when {
                !trimmed.matches(Regex("-?\\d+")) || value == null ->
                    null to "$label must be blank or a whole number ($range)."
                !valid(value) -> null to "$label must be blank or $range."
                else -> value to null
            }
        }
        val (percent, percentError) = parseOptional(
            maxPercentText,
            "Rule max delete percent",
            SafetyLimits::isValidPercent,
            "1–${SafetyLimits.MAX_PERCENT}",
        )
        val (count, countError) = parseOptional(
            maxCountText,
            "Rule max delete count",
            SafetyLimits::isValidCount,
            "1–${SafetyLimits.MAX_COUNT}",
        )
        return RuleOverrideValidation(percent, count, percentError, countError)
    }

    fun reasonLabel(reason: String?): String = when (runCatching { SafetyReason.valueOf(reason.orEmpty()) }.getOrNull()) {
        SafetyReason.ROOT_PROTECTED -> "Root deletion blocked"
        SafetyReason.UNSAFE_PATH -> "Unsafe path blocked"
        SafetyReason.EMPTY_SIDE -> "Empty-side guard"
        SafetyReason.MASS_DELETE_COUNT -> "Delete count limit"
        SafetyReason.MASS_DELETE_PERCENT -> "Delete percentage limit"
        SafetyReason.APPROVAL_MISMATCH -> "Approval no longer matches"
        SafetyReason.APPROVAL_REPLAY -> "Approval already used"
        SafetyReason.ALLOWED -> "Allowed"
        null -> "Safety brake"
    }

    fun isSafetyBlockedLog(log: SyncLogEntry?): Boolean =
        log != null && log.title.startsWith(BLOCKED_LOG_TITLE_PREFIX)

    /** One-line effective safety policy for settings/inspector display. */
    fun effectivePolicySummary(rule: FolderRule?, settings: AppSettings): String {
        val maxPercent = SafetyLimits.effectiveMaxPercent(rule ?: DummyRule, settings)
        val maxCount = SafetyLimits.effectiveMaxCount(rule ?: DummyRule, settings)
        val minCount = SafetyLimits.effectiveMinCount(settings)
        val base = "Block when > $maxCount destructive operations, or > $maxPercent% " +
            "once at least $minCount operations are planned"
        return if (rule?.allowMassDeletes == true) {
            "$base · bypassed: 'Allow mass deletes' is ON for this rule"
        } else {
            base
        }
    }

    /** Sentinel for [effectivePolicySummary] when showing global settings only. */
    private val DummyRule = FolderRule(
        id = "",
        profileId = "",
        name = "",
        localTreeUri = "",
        localLabel = "",
        remotePath = "",
    )

    data class BlockedDialogModel(
        val ruleId: String,
        val ruleName: String,
        val reason: String?,
        val reasonLabel: String,
        val deleteCount: Int,
        val totalCount: Int,
        val percent: Double,
        val percentLabel: String,
        val fingerprint: String,
        val fingerprintShort: String,
        val title: String,
        val message: String,
        val details: List<String>,
        val confirmLabel: String = CONFIRM_ONCE_LABEL,
        val cancelLabel: String = CANCEL_LABEL,
    )

    fun blockedDialogModel(
        ruleId: String,
        ruleName: String,
        reason: String?,
        deleteCount: Int,
        totalCount: Int,
        percent: Double,
        fingerprint: String,
        message: String?,
    ): BlockedDialogModel {
        val safeName = ruleName.trim().ifEmpty { "Folder rule" }
        val pct = SafetyBrake.formatPercent(percent)
        val fp = fingerprint.trim()
        val shortened = if (fp.length > 12) fp.take(12) + "…" else fp
        val details = listOf(
            "Rule: $safeName",
            "Why: ${reasonLabel(reason)}",
            "Affected destructive operations: $deleteCount of $totalCount items ($pct)",
            "Plan fingerprint: ${if (shortened.isBlank()) "(missing)" else shortened}",
            "Scope: blocked rule only; earlier rules in the same run may have completed, later rules were not run.",
        )
        return BlockedDialogModel(
            ruleId = ruleId.trim(),
            ruleName = safeName,
            reason = reason,
            reasonLabel = reasonLabel(reason),
            deleteCount = deleteCount,
            totalCount = totalCount,
            percent = percent,
            percentLabel = pct,
            fingerprint = fp,
            fingerprintShort = shortened,
            title = "Sync blocked by safety brake",
            message = message?.trim()?.takeIf { it.isNotEmpty() }
                ?: "This run would make $deleteCount destructive change(s) ($pct of $totalCount items) " +
                    "for the blocked rule. Nothing was deleted or changed for that rule; engine temp " +
                    "cleanup is deferred.",
            details = details,
            confirmLabel = CONFIRM_ONCE_LABEL,
            cancelLabel = CANCEL_LABEL,
        )
    }

    /**
     * Path/root-safety blocks are never confirmable; only brake/approval
     * conditions with a non-blank rule id + fingerprint can be confirmed once.
     */
    fun canConfirm(model: BlockedDialogModel): Boolean =
        model.ruleId.isNotBlank() &&
            model.fingerprint.isNotBlank() &&
            model.reason != SafetyReason.ROOT_PROTECTED.name &&
            model.reason != SafetyReason.UNSAFE_PATH.name

    /**
     * One-shot confirmation intent: non-blank rule id + fingerprint produce an
     * approval valid until [nowMs] + [ttlMs]. Returns null when the plan is not
     * confirmable (fail closed).
     */
    fun confirmationApproval(
        model: BlockedDialogModel,
        nowMs: Long,
        ttlMs: Long = SafetyApproval.DEFAULT_TTL_MS,
    ): SafetyApproval? {
        if (!canConfirm(model)) return null
        if (nowMs < 0L || ttlMs <= 0L || ttlMs > SafetyApproval.MAX_TTL_MS) return null
        return SafetyApproval(
            ruleId = model.ruleId,
            fingerprint = model.fingerprint,
            expiresAtEpochMs = nowMs + ttlMs,
            nonce = java.util.UUID.randomUUID().toString(),
        )
    }

    fun blockedSummaryMessage(
        deleteCount: Int,
        totalCount: Int,
        percent: Double,
        reason: String?,
    ): String = "${reasonLabel(reason)}: $deleteCount of $totalCount item(s) " +
        "(${SafetyBrake.formatPercent(percent)}) would be deleted, moved or replaced."
}
