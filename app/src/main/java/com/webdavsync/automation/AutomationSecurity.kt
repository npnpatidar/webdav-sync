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
    /**
     * True only when the receiver was reached through the manifest signature
     * permission on Android < 14, where the sender UID cannot be resolved.
     * This is permission evidence, never a spoofable package identity.
     */
    val permissionVerified: Boolean = false,
    /**
     * False when Android could not resolve the sender UID (pre-34 broadcasts).
     * Such identities must never claim same-app or privileged status.
     */
    val callerResolved: Boolean = true,
) {
    /** Defensive summary: malformed/raw caller strings never appear in logs. */
    override fun toString(): String =
        "CallerIdentity(" +
            "packageName=${AutomationSecurity.sanitizeCallerPackage(packageName)}, " +
            "uid=$uid, isSameApp=$isSameApp, " +
            "hasPermissionGranted=$hasPermissionGranted, " +
            "isPrivilegedSystem=$isPrivilegedSystem, " +
            "permissionVerified=$permissionVerified, " +
            "callerResolved=$callerResolved)"
}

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
) {
    /**
     * Sanitized, bounded summary. Default data-class toString would dump raw
     * caller/action/target/detail fields (which may contain secrets, paths or
     * control characters), so detail is omitted and other fields are
     * re-sanitized exactly like [AutomationSecurity.auditRecord].
     */
    override fun toString(): String {
        val safePackage = AutomationSecurity.sanitizeCallerPackage(callerPackage)
        val safeAction = AutomationSecurity.normalizeActionForAudit(action)
        val safeRuleId = targetRuleId?.takeIf { AutomationValidation.isValidRuleId(it) }
        val detailSummary = if (detail == null) "null" else "<${detail.length} chars>"
        return "AuditRecord(" +
            "timestampEpochMs=$timestampEpochMs, callerPackage=$safePackage, " +
            "action=$safeAction, targetRuleId=$safeRuleId, " +
            "outcome=$outcome, detail=$detailSummary)"
    }
}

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
    const val PERMISSION_VERIFIED_PACKAGE: String = "permission-verified"
    const val UNKNOWN_ACTION: String = "UNKNOWN"
    const val MAX_AUDIT_DETAIL_CHARS: Int = 256
    const val MAX_AUDIT_DETAIL_INPUT_CHARS: Int = 2048
    const val MAX_AUDIT_LOG_MESSAGE_CHARS: Int = 512

    val REQUIRED_PERMISSIONS: List<String> = listOf(PERMISSION_TRIGGER_AUTOMATION)

    fun authorize(caller: CallerIdentity?): AutomationAuthorization {
        if (caller == null) return AutomationAuthorization.Denied
        if (!isValidCallerPackage(caller.packageName)) return AutomationAuthorization.Denied
        if (!caller.callerResolved) {
            // Pre-34 broadcast receivers cannot resolve the sender UID. The
            // manifest signature permission is the only trusted evidence; an
            // unresolved identity may not claim same-app/privileged status.
            if (caller.isSameApp) return AutomationAuthorization.Denied
            return if (caller.permissionVerified) {
                AutomationAuthorization.Allowed
            } else {
                AutomationAuthorization.Denied
            }
        }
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
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): AuditRecord = AuditRecord(
        timestampEpochMs = timestampEpochMs.coerceAtLeast(0L),
        callerPackage = sanitizeCallerPackage(caller?.packageName),
        action = action?.name ?: UNKNOWN_ACTION,
        targetRuleId = targetRuleId?.takeIf { AutomationValidation.isValidRuleId(it) },
        outcome = outcome,
        detail = sanitizeAuditDetail(
            detail,
            knownSecrets,
            ruleNames,
            profileNames,
            filePaths,
            sensitiveValues,
        ),
    )

    fun sanitizeCallerPackage(raw: String?): String =
        if (raw != null && isValidCallerPackage(raw)) raw else UNKNOWN_PACKAGE

    /**
     * Strict, bounded detail sanitization. Input is redacted FIRST (at
     * [LogRedactionLevel.STRICT] with optional caller-supplied context) before
     * any truncation, so secrets straddling a length boundary cannot be cut
     * below detection thresholds. Invisible Unicode format/bidi controls are
     * stripped, C0/DEL/whitespace (including NBSP and line/paragraph
     * separators) is collapsed, unpaired surrogates are replaced with U+FFFD,
     * and a second redaction pass catches secrets that controls may have
     * split. Output is safe-boundary truncated to [MAX_AUDIT_DETAIL_CHARS].
     */
    fun sanitizeAuditDetail(
        raw: String?,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): String? {
        if (raw == null) return null
        // LogRedaction bounds very large inputs safely (never cutting a known
        // secret or partial URL/token) and removes secrets before we shorten.
        val redacted = LogRedaction.redactText(
            raw,
            LogRedactionLevel.STRICT,
            knownSecrets = knownSecrets,
            ruleNames = ruleNames,
            profileNames = profileNames,
            filePaths = filePaths,
            sensitiveValues = sensitiveValues,
        )
        val collapsed = stripUnsafeControls(redacted)
        if (collapsed.isEmpty()) return null
        // Strip first, redact again: invisible format controls inside a secret
        // could otherwise evade the first pass and re-join afterwards.
        val cleaned = LogRedaction.redactText(
            collapsed,
            LogRedactionLevel.STRICT,
            knownSecrets = knownSecrets,
            ruleNames = ruleNames,
            profileNames = profileNames,
            filePaths = filePaths,
            sensitiveValues = sensitiveValues,
        ).trim()
        if (cleaned.isEmpty()) return null
        return capSafe(cleaned, MAX_AUDIT_DETAIL_CHARS)
    }

    /**
     * Removes Unicode format/bidi controls, collapses ASCII/C1 controls and
     * Unicode whitespace (including NBSP), and replaces unpaired surrogate
     * code units so the result is always well-formed UTF-16 without invisible
     * direction overrides.
     */
    private fun stripUnsafeControls(text: String): String {
        val out = StringBuilder(minOf(text.length, MAX_AUDIT_DETAIL_INPUT_CHARS * 4))
        var pendingSpace = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(ch)
                    out.append(text[i + 1])
                    i += 2
                    continue
                }
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append('\uFFFD')
                i++
                continue
            }
            if (Character.isLowSurrogate(ch)) {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append('\uFFFD')
                i++
                continue
            }
            when {
                isAuditFormatControl(ch) -> Unit
                isAuditWhitespaceOrControl(ch) -> {
                    if (out.isNotEmpty()) pendingSpace = true
                }
                else -> {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(ch)
                }
            }
            i++
        }
        return out.toString()
    }

    private fun isAuditFormatControl(ch: Char): Boolean =
        Character.getType(ch) == Character.FORMAT.toInt() ||
            ch == '\u061C' || // Arabic letter mark (bidi)
            ch == '\u180E' // Mongolian vowel separator

    private fun isAuditWhitespaceOrControl(ch: Char): Boolean {
        val code = ch.code
        return code < 0x20 || code == 0x7F || code in 0x80..0x9F ||
            Character.isWhitespace(ch) || Character.isSpaceChar(ch)
    }

    /**
     * Maps an [AuditRecord] into the existing pure [SyncLogEntry] model without
     * any Android dependency. Fields are re-sanitized defensively. Audit
     * entries are ordinary log entries (so the existing 200-entry cap applies)
     * and never attach conflict paths.
     *
     * The log entry's `ruleId` is always `null`: consumers such as
     * `RuleConditions.latestRunByRule` and `SyncPresentation.latestLogForRule`
     * treat any attributed non-DEFERRED entry as an actual sync run. Audit
     * entries (including ALLOWED/TRIGGERED/NO_OP and denied/open/pause
     * attempts) are not sync runs and must never reset a schedule or change
     * rule health. The validated target rule id is still recorded safely in
     * the sanitized message text.
     */
    fun auditLogEntry(
        record: AuditRecord,
        id: String = UUID.randomUUID().toString(),
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): SyncLogEntry {
        val safePackage = sanitizeCallerPackage(record.callerPackage)
        val safeAction = normalizeActionForAudit(record.action)
        val safeRuleId = record.targetRuleId?.takeIf { AutomationValidation.isValidRuleId(it) }
        val safeDetail = sanitizeAuditDetail(
            record.detail,
            knownSecrets,
            ruleNames,
            profileNames,
            filePaths,
            sensitiveValues,
        )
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
            ruleId = null,
            conflicts = emptyList(),
        )
    }

    internal fun normalizeActionForAudit(raw: String): String =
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
