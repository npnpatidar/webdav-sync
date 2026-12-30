package com.webdavsync.automation

import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import java.util.UUID

/**
 * Pure trusted-caller model (SEC-08). Android integration must construct this
 * from real caller facts (`Binder.getCallingUid()`, PackageManager permission
 * checks, own package/UID, and a documented privileged system allowlist) and
 * never from Intent extras. This module deliberately cannot query
 * PackageManager.
 */
data class CallerIdentity(
    val packageName: String,
    val uid: Int,
    val isSameApp: Boolean = false,
    val hasPermissionGranted: Boolean = false,
    val isPrivilegedSystem: Boolean = false,
)

sealed interface AutomationAuthorization {
    data object Allowed : AutomationAuthorization
    data object Denied : AutomationAuthorization
}

sealed interface AuthorizedRequestResult {
    data class Allowed(val request: AutomationRequest) : AuthorizedRequestResult

    data object Denied : AuthorizedRequestResult {
        val message: String get() = AutomationSecurity.GENERIC_DENIED_MESSAGE
    }

    data class Invalid(val code: AutomationErrorCode) : AuthorizedRequestResult {
        val message: String get() = code.message
    }
}

/** Outcome values for automation audit entries and their SyncLogEntry shape. */
enum class AuditOutcome(
    val wireValue: String,
    val logOutcome: String,
    val logSuccess: Boolean,
) {
    ALLOWED("ALLOWED", LogOutcome.SUCCESS, true),
    DENIED("DENIED", LogOutcome.ERROR, false),
    TRIGGERED("TRIGGERED", LogOutcome.SUCCESS, true),
    NO_OP("NO_OP", LogOutcome.SUCCESS, true),
    NOT_FOUND("NOT_FOUND", LogOutcome.ERROR, false),
    FAILED("FAILED", LogOutcome.ERROR, false),
}

/**
 * Sanitized, bounded audit record for external automation attempts. The
 * public data class is re-sanitized by [AutomationSecurity.auditLogEntry] so
 * direct construction cannot bypass redaction.
 */
data class AuditRecord(
    val timestampEpochMs: Long,
    val callerPackage: String,
    val action: String,
    val targetRuleId: String?,
    val outcome: AuditOutcome,
    val detail: String? = null,
)

/**
 * Pure permission-protection and audit policy for the automation surface
 * (SEC-08).
 *
 * Trust policy: allow only a valid caller identity that is the same app,
 * explicitly granted the custom trigger permission, or a documented privileged
 * system caller. Everything else gets the same generic denial result. The
 * manifest permission protectionLevel and exported component declarations are
 * integration-phase decisions; this pure layer only centralizes the policy.
 */
object AutomationSecurity {
    const val PERMISSION_TRIGGER_AUTOMATION: String =
        AutomationContract.PERMISSION_TRIGGER_AUTOMATION
    const val GENERIC_DENIED_MESSAGE: String = "Automation request rejected."
    const val MAX_PACKAGE_CHARS: Int = 128
    const val UNKNOWN_PACKAGE: String = "unknown"
    const val UNKNOWN_ACTION: String = "UNKNOWN"
    const val MAX_AUDIT_DETAIL_CHARS: Int = 256
    const val MAX_AUDIT_DETAIL_INPUT_CHARS: Int = 2048
    const val MAX_AUDIT_LOG_MESSAGE_CHARS: Int = 512

    val REQUIRED_PERMISSIONS: List<String> = listOf(PERMISSION_TRIGGER_AUTOMATION)

    fun authorize(caller: CallerIdentity?): AutomationAuthorization {
        if (caller == null) return AutomationAuthorization.Denied
        if (!isValidCallerPackage(caller.packageName)) return AutomationAuthorization.Denied
        if (caller.uid < 0) return AutomationAuthorization.Denied
        val allowed = caller.isSameApp ||
            caller.hasPermissionGranted ||
            caller.isPrivilegedSystem
        return if (allowed) AutomationAuthorization.Allowed else AutomationAuthorization.Denied
    }

    fun isTrustedCaller(caller: CallerIdentity?): Boolean =
        authorize(caller) == AutomationAuthorization.Allowed

    /**
     * Authenticate first, then parse. Untrusted callers always receive the
     * generic denial and never learn whether their action/extras were valid.
     */
    fun parseAuthorizedRequest(
        caller: CallerIdentity?,
        action: String?,
        extras: Map<String, String?> = emptyMap(),
    ): AuthorizedRequestResult {
        if (authorize(caller) != AutomationAuthorization.Allowed) {
            return AuthorizedRequestResult.Denied
        }
        return when (val parsed = AutomationRequestParser.parse(action, extras)) {
            is AutomationParseResult.Success -> AuthorizedRequestResult.Allowed(parsed.request)
            is AutomationParseResult.Invalid -> AuthorizedRequestResult.Invalid(parsed.code)
        }
    }

    /**
     * Builds a sanitized audit record. Caller package falls back to `unknown`
     * when malformed, only valid opaque rule ids are kept, and detail is
     * strictly redacted and bounded. Audit fields never include server URLs,
     * credentials, secret values or file paths.
     */
    fun auditRecord(
        timestampEpochMs: Long,
        caller: CallerIdentity?,
        action: AutomationAction?,
        outcome: AuditOutcome,
        targetRuleId: String? = null,
        detail: String? = null,
    ): AuditRecord = AuditRecord(
        timestampEpochMs = timestampEpochMs.coerceAtLeast(0L),
        callerPackage = sanitizeCallerPackage(caller?.packageName),
        action = action?.name ?: UNKNOWN_ACTION,
        targetRuleId = targetRuleId?.takeIf { AutomationValidation.isValidRuleId(it) },
        outcome = outcome,
        detail = sanitizeAuditDetail(detail),
    )

    fun sanitizeCallerPackage(raw: String?): String =
        if (raw != null && isValidCallerPackage(raw)) raw else UNKNOWN_PACKAGE

    /**
     * Strict, bounded detail sanitization. Control characters/newlines are
     * collapsed, secrets/URLs/paths/structured credentials are redacted via
     * [LogRedaction] at STRICT level, and output is capped to
     * [MAX_AUDIT_DETAIL_CHARS].
     */
    fun sanitizeAuditDetail(raw: String?): String? {
        if (raw == null) return null
        val cleaned = StringBuilder()
        val limit = minOf(raw.length, MAX_AUDIT_DETAIL_INPUT_CHARS)
        var end = limit
        if (end < raw.length && end > 0 && Character.isHighSurrogate(raw[end - 1])) end--
        var pendingSpace = false
        for (i in 0 until end) {
            val ch = raw[i]
            if (ch.code < 0x20 || ch.code == 0x7F || ch.isWhitespace()) {
                if (cleaned.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    cleaned.append(' ')
                    pendingSpace = false
                }
                cleaned.append(ch)
            }
        }
        val collapsed = cleaned.toString().trim()
        if (collapsed.isEmpty()) return null
        val redacted = LogRedaction.redactText(collapsed, LogRedactionLevel.STRICT).trim()
        if (redacted.isEmpty()) return null
        return capSafe(redacted, MAX_AUDIT_DETAIL_CHARS)
    }

    /**
     * Maps an [AuditRecord] into the existing pure [SyncLogEntry] model without
     * any Android dependency. Fields are re-sanitized defensively. Audit
     * entries are ordinary log entries (so the existing 200-entry cap applies)
     * and never attach conflict paths.
     */
    fun auditLogEntry(
        record: AuditRecord,
        id: String = UUID.randomUUID().toString(),
    ): SyncLogEntry {
        val safePackage = sanitizeCallerPackage(record.callerPackage)
        val safeAction = normalizeActionForAudit(record.action)
        val safeRuleId = record.targetRuleId?.takeIf { AutomationValidation.isValidRuleId(it) }
        val safeDetail = sanitizeAuditDetail(record.detail)
        val safeId = id.takeIf { isValidLogId(it) } ?: UUID.randomUUID().toString()
        val title = "Automation: $safeAction"
        val message = buildString {
            append("Caller ")
            append(safePackage)
            append("; outcome ")
            append(record.outcome.wireValue)
            if (safeRuleId != null) {
                append("; rule ")
                append(safeRuleId)
            }
            if (safeDetail != null) {
                append("; ")
                append(safeDetail)
            }
        }
        return SyncLogEntry(
            id = safeId,
            timestampEpochMs = record.timestampEpochMs.coerceAtLeast(0L),
            title = capSafe(title, 64),
            message = capSafe(message, MAX_AUDIT_LOG_MESSAGE_CHARS),
            success = record.outcome.logSuccess,
            outcome = record.outcome.logOutcome,
            ruleId = safeRuleId,
            conflicts = emptyList(),
        )
    }

    private fun normalizeActionForAudit(raw: String): String =
        AutomationAction.entries.firstOrNull { it.name == raw }?.name
            ?: AutomationAction.fromWire(raw)?.name
            ?: UNKNOWN_ACTION

    private fun isValidLogId(value: String): Boolean {
        if (value.isEmpty() || value.length > 128) return false
        for (c in value) {
            val ok = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == ':'
            if (!ok) return false
        }
        return true
    }

    private fun isValidCallerPackage(value: String?): Boolean {
        if (value.isNullOrEmpty() || value.length > MAX_PACKAGE_CHARS) return false
        val first = value[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return false
        for (i in 1 until value.length) {
            val c = value[i]
            val ok = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '.' || c == '_' || c == '-'
            if (!ok) return false
        }
        return true
    }

    private fun capSafe(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return "…".take(maxChars)
        var end = maxChars - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        var prefix = text.substring(0, end).trimEnd()
        // Avoid leaving a half-cut `<url:...>` style redaction placeholder.
        val lastOpen = prefix.lastIndexOf('<')
        val lastClose = prefix.lastIndexOf('>')
        if (lastOpen > lastClose) prefix = prefix.substring(0, lastOpen).trimEnd()
        return prefix + "…"
    }
}
