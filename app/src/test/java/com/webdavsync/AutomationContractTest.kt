package com.webdavsync

import com.webdavsync.automation.AuditOutcome
import com.webdavsync.automation.AuditRecord
import com.webdavsync.automation.AutomationAction
import com.webdavsync.automation.AutomationAuthorization
import com.webdavsync.automation.AutomationContract
import com.webdavsync.automation.AutomationErrorCode
import com.webdavsync.automation.AutomationExtras
import com.webdavsync.automation.AutomationParseResult
import com.webdavsync.automation.AutomationRequest
import com.webdavsync.automation.AutomationRequestParser
import com.webdavsync.automation.AutomationSecurity
import com.webdavsync.automation.AutomationValidation
import com.webdavsync.automation.AuthorizedRequestResult
import com.webdavsync.automation.CallerIdentity
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RuleConditions
import com.webdavsync.ui.SyncHealth
import com.webdavsync.ui.SyncPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class AutomationContractTest {

    private val validRuleId = "r-1"
    private val secret = "super-secret-token-123"
    private val longRuleId = "a".repeat(AutomationContract.MAX_RULE_ID_CHARS)

    private fun parse(
        action: String?,
        extras: Map<String, String?> = emptyMap(),
    ): AutomationParseResult = AutomationRequestParser.parse(action, extras)

    private fun invalidCode(result: AutomationParseResult): AutomationErrorCode {
        assertTrue("expected Invalid but was $result", result is AutomationParseResult.Invalid)
        return (result as AutomationParseResult.Invalid).code
    }

    private fun request(result: AutomationParseResult): AutomationRequest {
        assertTrue("expected Success but was $result", result is AutomationParseResult.Success)
        return (result as AutomationParseResult.Success).request
    }

    private fun checkoutExtras(
        action: String,
        extras: Map<String, String?>,
        expected: AutomationErrorCode,
    ) {
        val result = parse(action, extras)
        val code = invalidCode(result)
        assertEquals(expected, code)
        val invalid = result as AutomationParseResult.Invalid
        assertEquals(code.message, invalid.message)
        assertFalse(invalid.message.contains(secret))
        assertFalse(invalid.message.contains("hunter2"))
        assertFalse(invalid.message.contains("r-secret"))
    }

    @Test
    fun actionAndPermissionConstantsAreStableAndDistinct() {
        assertEquals("com.webdavsync.permission.TRIGGER_AUTOMATION", AutomationContract.PERMISSION_TRIGGER_AUTOMATION)
        assertEquals(AutomationContract.PERMISSION_TRIGGER_AUTOMATION, AutomationSecurity.PERMISSION_TRIGGER_AUTOMATION)
        assertEquals(listOf(AutomationContract.PERMISSION_TRIGGER_AUTOMATION), AutomationSecurity.REQUIRED_PERMISSIONS)

        val wireValues = AutomationAction.entries.map { it.wireValue }
        assertEquals(wireValues.size, wireValues.toSet().size)
        for (action in AutomationAction.entries) {
            assertTrue(action.wireValue.startsWith("com.webdavsync.automation.action."))
            assertEquals(action, AutomationAction.fromWire(action.wireValue))
            // Automation actions never collide with private notification actions.
            assertFalse(action.wireValue.startsWith("com.webdavsync.action."))
        }
        assertEquals(
            "com.webdavsync.automation.extra.RULE_ID",
            AutomationExtras.RULE_ID,
        )
        assertEquals(
            "com.webdavsync.automation.extra.BYPASS_CONDITIONS",
            AutomationExtras.BYPASS_CONDITIONS,
        )
        assertNull(AutomationAction.fromWire(null))
        assertNull(AutomationAction.fromWire("com.webdavsync.automation.action.UNKNOWN"))
        assertNull(AutomationAction.fromWire("sync_rule"))
    }

    @Test
    fun syncRuleDefaultsToRespectingConditionsAndAcceptsExplicitBypassVariants() {
        val defaults = request(
            parse(
                AutomationAction.SYNC_RULE.wireValue,
                mapOf(AutomationExtras.RULE_ID to validRuleId),
            ),
        )
        assertEquals(AutomationRequest.SyncRule(validRuleId, bypassConditions = false), defaults)
        assertEquals(AutomationAction.SYNC_RULE, defaults.action)
        assertFalse(defaults.bypassConditions)
        assertTrue(defaults.respectsConditions)

        for (raw in listOf("false", "0")) {
            val parsed = request(
                parse(
                    AutomationAction.SYNC_RULE.wireValue,
                    mapOf(
                        AutomationExtras.RULE_ID to validRuleId,
                        AutomationExtras.BYPASS_CONDITIONS to raw,
                    ),
                ),
            ) as AutomationRequest.SyncRule
            assertFalse(parsed.bypassConditions)
            assertTrue(parsed.respectsConditions)
            assertEquals(validRuleId, parsed.ruleId)
        }
        for (raw in listOf("true", "1")) {
            val parsed = request(
                parse(
                    AutomationAction.SYNC_RULE.wireValue,
                    mapOf(
                        AutomationExtras.RULE_ID to validRuleId,
                        AutomationExtras.BYPASS_CONDITIONS to raw,
                    ),
                ),
            ) as AutomationRequest.SyncRule
            assertTrue(parsed.bypassConditions)
            assertFalse(parsed.respectsConditions)
        }

        val uuid = UUID.randomUUID().toString()
        assertEquals(
            AutomationRequest.SyncRule(uuid, bypassConditions = true),
            request(parse(AutomationAction.SYNC_RULE.wireValue, mapOf(
                AutomationExtras.RULE_ID to uuid,
                AutomationExtras.BYPASS_CONDITIONS to "true",
            ))),
        )
        val maxLength = request(parse(AutomationAction.SYNC_RULE.wireValue, mapOf(AutomationExtras.RULE_ID to longRuleId)))
        assertEquals(longRuleId, (maxLength as AutomationRequest.SyncRule).ruleId)
    }

    @Test
    fun syncAllAndOtherActionsParseWithoutExtras() {
        assertEquals(
            AutomationRequest.SyncAll(false),
            request(parse(AutomationAction.SYNC_ALL.wireValue)),
        )
        val bypass = request(parse(
            AutomationAction.SYNC_ALL.wireValue,
            mapOf(AutomationExtras.BYPASS_CONDITIONS to "1"),
        )) as AutomationRequest.SyncAll
        assertTrue(bypass.bypassConditions)
        assertFalse(bypass.respectsConditions)
        for (raw in listOf("false", "0")) {
            val parsed = request(parse(
                AutomationAction.SYNC_ALL.wireValue,
                mapOf(AutomationExtras.BYPASS_CONDITIONS to raw),
            )) as AutomationRequest.SyncAll
            assertFalse(parsed.bypassConditions)
            assertTrue(parsed.respectsConditions)
        }

        assertEquals(
            AutomationRequest.PauseSync,
            request(parse(AutomationAction.PAUSE_SYNC.wireValue)),
        )
        assertEquals(
            AutomationRequest.CancelSync,
            request(parse(AutomationAction.CANCEL_SYNC.wireValue)),
        )
        assertEquals(
            AutomationRequest.OpenRule(validRuleId),
            request(parse(AutomationAction.OPEN_RULE.wireValue, mapOf(AutomationExtras.RULE_ID to validRuleId))),
        )
        assertEquals(
            AutomationRequest.OpenSettings,
            request(parse(AutomationAction.OPEN_SETTINGS.wireValue)),
        )
        for (request in listOf(AutomationRequest.PauseSync, AutomationRequest.CancelSync, AutomationRequest.OpenSettings)) {
            assertFalse(request.bypassConditions)
            assertFalse(request.respectsConditions)
        }
        assertFalse(AutomationRequest.OpenRule(validRuleId).bypassConditions)
        assertFalse(AutomationRequest.OpenRule(validRuleId).respectsConditions)
    }

    @Test
    fun invalidAndUnknownActionsAreRejectedSecretFree() {
        assertEquals(AutomationErrorCode.MISSING_ACTION, invalidCode(parse(null)))
        assertEquals(AutomationErrorCode.MISSING_ACTION, invalidCode(parse("")))
        assertEquals(AutomationErrorCode.MISSING_ACTION, invalidCode(parse("   ")))
        assertEquals(
            AutomationErrorCode.ACTION_TOO_LONG,
            invalidCode(parse("a".repeat(AutomationContract.MAX_ACTION_CHARS + 1))),
        )
        assertEquals(
            AutomationErrorCode.UNKNOWN_ACTION,
            invalidCode(parse("com.webdavsync.automation.action.OPEN_SETTINGS_DELETE")),
        )
        assertEquals(
            AutomationErrorCode.UNKNOWN_ACTION,
            invalidCode(parse(AutomationAction.SYNC_RULE.wireValue.lowercase())),
        )
        assertEquals(
            AutomationErrorCode.UNKNOWN_ACTION,
            invalidCode(parse(secret)),
        )
        val tooLong = parse(secret + "x".repeat(AutomationContract.MAX_ACTION_CHARS))
        assertEquals(AutomationErrorCode.ACTION_TOO_LONG, invalidCode(tooLong))
        assertFalse((tooLong as AutomationParseResult.Invalid).message.contains(secret))
    }

    @Test
    fun ruleIdValidationRejectsBlankMalformedAndOversizedIds() {
        val invalidIds = listOf(
            "",
            " ",
            "   ",
            "r 1",
            " r-1",
            "r-1 ",
            "r-1\n",
            "r-1\r\n",
            "..",
            ".",
            ".hidden",
            "-leading",
            "_leading",
            "~leading",
            "a/b",
            "a\\b",
            "a:b",
            "a@b",
            "a%b",
            "a%2fb",
            "a?b",
            "a#b",
            "a&b",
            "a=b",
            "a b",
            "régle",
            "r-1🔐",
            "r-1;drop",
            "r-1(1)",
            "a".repeat(AutomationContract.MAX_RULE_ID_CHARS + 1),
        )
        for (id in invalidIds) {
            assertEquals(
                "id=$id",
                AutomationErrorCode.INVALID_RULE_ID,
                invalidCode(parse(AutomationAction.OPEN_RULE.wireValue, mapOf(AutomationExtras.RULE_ID to id))),
            )
        }
        // Missing vs null vs invalid distinctions.
        assertEquals(
            AutomationErrorCode.MISSING_RULE_ID,
            invalidCode(parse(AutomationAction.OPEN_RULE.wireValue)),
        )
        assertEquals(
            AutomationErrorCode.INVALID_RULE_ID,
            invalidCode(parse(AutomationAction.OPEN_RULE.wireValue, mapOf(AutomationExtras.RULE_ID to null))),
        )
        assertEquals(
            AutomationErrorCode.MISSING_RULE_ID,
            invalidCode(parse(AutomationAction.SYNC_RULE.wireValue)),
        )
        val secretId = parse(
            AutomationAction.OPEN_RULE.wireValue,
            mapOf(AutomationExtras.RULE_ID to "r-secret/hunter2"),
        ) as AutomationParseResult.Invalid
        assertFalse(secretId.message.contains("r-secret"))
        assertFalse(secretId.message.contains("hunter2"))

        assertTrue(AutomationValidation.isValidRuleId("r-1"))
        assertTrue(AutomationValidation.isValidRuleId("A_b.c~9"))
        assertTrue(AutomationValidation.isValidRuleId(longRuleId))
        assertFalse(AutomationValidation.isValidRuleId(null))
        assertFalse(AutomationValidation.isValidRuleId("a".repeat(AutomationContract.MAX_RULE_ID_CHARS + 1)))
    }

    @Test
    fun booleanExtrasRejectEveryNonCanonicalVariant() {
        val badValues: List<String?> = listOf(
            null,
            "",
            "TRUE",
            "True",
            "FALSE",
            "False",
            " true",
            "true ",
            "true\n",
            "false ",
            "yes",
            "no",
            "on",
            "off",
            "2",
            "-1",
            "1.0",
            "truefalse",
            secret,
        )
        for (bad in badValues) {
            for (action in listOf(
                AutomationAction.SYNC_RULE.wireValue to mapOf(
                    AutomationExtras.RULE_ID to validRuleId,
                    AutomationExtras.BYPASS_CONDITIONS to bad,
                ),
                AutomationAction.SYNC_ALL.wireValue to mapOf(
                    AutomationExtras.BYPASS_CONDITIONS to bad,
                ),
            )) {
                val result = parse(action.first, action.second)
                assertEquals(
                    "value=$bad action=${action.first}",
                    AutomationErrorCode.INVALID_BOOLEAN,
                    invalidCode(result),
                )
                assertFalse((result as AutomationParseResult.Invalid).message.contains(secret))
            }
        }
        assertEquals(true, AutomationValidation.parseBooleanExact("true"))
        assertEquals(true, AutomationValidation.parseBooleanExact("1"))
        assertEquals(false, AutomationValidation.parseBooleanExact("false"))
        assertEquals(false, AutomationValidation.parseBooleanExact("0"))
        assertEquals(null, AutomationValidation.parseBooleanExact("TRUE"))
        assertEquals(null, AutomationValidation.parseBooleanExact(null))
    }

    @Test
    fun unexpectedExtrasAndOversizedInputsAreRejectedSecretFree() {
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            mapOf("password" to secret),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            mapOf(AutomationExtras.RULE_ID to validRuleId),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.SYNC_ALL.wireValue,
            mapOf(AutomationExtras.RULE_ID to validRuleId),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.PAUSE_SYNC.wireValue,
            mapOf(AutomationExtras.BYPASS_CONDITIONS to "true"),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.CANCEL_SYNC.wireValue,
            mapOf(AutomationExtras.RULE_ID to validRuleId),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.OPEN_RULE.wireValue,
            mapOf(
                AutomationExtras.RULE_ID to validRuleId,
                AutomationExtras.BYPASS_CONDITIONS to "true",
            ),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.SYNC_RULE.wireValue,
            mapOf(
                AutomationExtras.RULE_ID to validRuleId,
                "url" to secret,
            ),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            mapOf(("k".repeat(AutomationContract.MAX_EXTRA_KEY_CHARS + 1)) to "v"),
            AutomationErrorCode.EXTRA_KEY_TOO_LONG,
        )
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            mapOf("x" to "v".repeat(AutomationContract.MAX_EXTRA_VALUE_CHARS + 1)),
            AutomationErrorCode.EXTRA_VALUE_TOO_LONG,
        )
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            (1..AutomationContract.MAX_EXTRAS_COUNT + 1).associate { "k$it" to "v$it" },
            AutomationErrorCode.EXTRAS_LIMIT_EXCEEDED,
        )
        // Null values are never treated as absent for allowlisted keys.
        checkoutExtras(
            AutomationAction.SYNC_RULE.wireValue,
            mapOf(
                AutomationExtras.RULE_ID to validRuleId,
                AutomationExtras.BYPASS_CONDITIONS to null,
            ),
            AutomationErrorCode.INVALID_BOOLEAN,
        )
        checkoutExtras(
            AutomationAction.OPEN_SETTINGS.wireValue,
            mapOf("password" to null),
            AutomationErrorCode.UNEXPECTED_EXTRA,
        )
    }

    @Test
    fun extraValueLengthLimitBoundaryIsExclusive() {
        val atLimitKey = "x".repeat(1)
        val atLimitValue = "v".repeat(AutomationContract.MAX_EXTRA_VALUE_CHARS)
        // Exactly 256 chars passes the generic value-length check and fails
        // action/key validation instead of EXTRA_VALUE_TOO_LONG.
        assertEquals(
            AutomationErrorCode.UNEXPECTED_EXTRA,
            invalidCode(parse(AutomationAction.OPEN_SETTINGS.wireValue, mapOf(atLimitKey to atLimitValue))),
        )
        assertEquals(
            AutomationErrorCode.INVALID_RULE_ID,
            invalidCode(parse(
                AutomationAction.OPEN_RULE.wireValue,
                mapOf(AutomationExtras.RULE_ID to "a".repeat(AutomationContract.MAX_EXTRA_VALUE_CHARS)),
            )),
        )
        // One char over the limit is rejected by the generic length check.
        assertEquals(
            AutomationErrorCode.EXTRA_VALUE_TOO_LONG,
            invalidCode(parse(
                AutomationAction.OPEN_SETTINGS.wireValue,
                mapOf(atLimitKey to atLimitValue + "v"),
            )),
        )
    }

    @Test
    fun directRequestConstructorsRejectInvalidRuleIds() {
        assertThrows(IllegalArgumentException::class.java) { AutomationRequest.SyncRule("") }
        assertThrows(IllegalArgumentException::class.java) { AutomationRequest.SyncRule("bad/id") }
        assertThrows(IllegalArgumentException::class.java) { AutomationRequest.OpenRule("../secret") }
        assertThrows(IllegalArgumentException::class.java) { AutomationRequest.OpenRule("x".repeat(129)) }
    }

    @Test
    fun trustedCallerPolicyAllowsOnlySameAppPermissionOrPrivilegedSystem() {
        val untrusted = CallerIdentity(packageName = "com.other.automation", uid = 10123)
        assertEquals(AutomationAuthorization.Denied, AutomationSecurity.authorize(untrusted))
        assertFalse(AutomationSecurity.isTrustedCaller(untrusted))
        assertEquals(AutomationAuthorization.Denied, AutomationSecurity.authorize(null))
        assertFalse(AutomationSecurity.isTrustedCaller(null))

        val sameApp = CallerIdentity("com.webdavsync", uid = 10001, isSameApp = true)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(sameApp))
        assertTrue(AutomationSecurity.isTrustedCaller(sameApp))

        val permitted = CallerIdentity("com.other.automation", uid = 10123, hasPermissionGranted = true)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(permitted))
        assertTrue(AutomationSecurity.isTrustedCaller(permitted))

        val privileged = CallerIdentity("android", uid = 1000, isPrivilegedSystem = true)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(privileged))
        assertTrue(AutomationSecurity.isTrustedCaller(privileged))

        val invalidCallers = listOf(
            CallerIdentity("", uid = 1, isSameApp = true, hasPermissionGranted = true, isPrivilegedSystem = true),
            CallerIdentity("1com.app", uid = 1, isSameApp = true),
            CallerIdentity(".com.app", uid = 1, isSameApp = true),
            CallerIdentity("com.app name", uid = 1, isSameApp = true),
            CallerIdentity("com.app/path", uid = 1, isSameApp = true),
            CallerIdentity("com.app\nInjected", uid = 1, isSameApp = true),
            CallerIdentity("a".repeat(AutomationSecurity.MAX_PACKAGE_CHARS + 1), uid = 1, isSameApp = true),
            CallerIdentity("com.app", uid = -1, isSameApp = true),
        )
        for (caller in invalidCallers) {
            assertEquals(
                "caller=$caller",
                AutomationAuthorization.Denied,
                AutomationSecurity.authorize(caller),
            )
        }
    }

    @Test
    fun authorizedRequestParsingRejectsUntrustedBeforeValidation() {
        val untrusted = CallerIdentity("com.other.automation", uid = 10123)
        val deniedInvalid = AutomationSecurity.parseAuthorizedRequest(
            untrusted,
            "not-an-action",
            mapOf("password" to secret),
        )
        assertTrue(deniedInvalid is AuthorizedRequestResult.Denied)
        assertEquals(AutomationSecurity.GENERIC_DENIED_MESSAGE, (deniedInvalid as AuthorizedRequestResult.Denied).message)
        assertFalse(deniedInvalid.message.contains(secret))

        val deniedValid = AutomationSecurity.parseAuthorizedRequest(
            untrusted,
            AutomationAction.SYNC_ALL.wireValue,
        )
        assertTrue(deniedValid is AuthorizedRequestResult.Denied)

        val sameApp = CallerIdentity("com.webdavsync", uid = 10001, isSameApp = true)
        val allowed = AutomationSecurity.parseAuthorizedRequest(
            sameApp,
            AutomationAction.SYNC_RULE.wireValue,
            mapOf(
                AutomationExtras.RULE_ID to validRuleId,
                AutomationExtras.BYPASS_CONDITIONS to "true",
            ),
        ) as AuthorizedRequestResult.Allowed
        assertEquals(AutomationRequest.SyncRule(validRuleId, true), allowed.request)

        val invalid = AutomationSecurity.parseAuthorizedRequest(
            sameApp,
            AutomationAction.SYNC_RULE.wireValue,
            mapOf(AutomationExtras.RULE_ID to "../path"),
        ) as AuthorizedRequestResult.Invalid
        assertEquals(AutomationErrorCode.INVALID_RULE_ID, invalid.code)
        assertEquals(AutomationErrorCode.INVALID_RULE_ID.message, invalid.message)
        assertFalse(invalid.message.contains("../path"))
    }

    @Test
    fun auditRecordSanitizesCallerActionTargetAndTimestamp() {
        val caller = CallerIdentity("com.other.automation", uid = 10123)
        val record = AutomationSecurity.auditRecord(
            timestampEpochMs = 123456789L,
            caller = caller,
            action = AutomationAction.SYNC_RULE,
            outcome = AuditOutcome.TRIGGERED,
            targetRuleId = validRuleId,
            detail = null,
        )
        assertEquals(123456789L, record.timestampEpochMs)
        assertEquals("com.other.automation", record.callerPackage)
        assertEquals("SYNC_RULE", record.action)
        assertEquals(validRuleId, record.targetRuleId)
        assertEquals(AuditOutcome.TRIGGERED, record.outcome)
        assertEquals(null, record.detail)

        val sanitizedCaller = AutomationSecurity.auditRecord(
            timestampEpochMs = -5L,
            caller = CallerIdentity("evil\npath /sdcard/x", uid = 1),
            action = null,
            outcome = AuditOutcome.DENIED,
            targetRuleId = "../outside",
            detail = null,
        )
        assertEquals(0L, sanitizedCaller.timestampEpochMs)
        assertEquals("unknown", sanitizedCaller.callerPackage)
        assertEquals("UNKNOWN", sanitizedCaller.action)
        assertEquals(null, sanitizedCaller.targetRuleId)
        assertEquals(AuditOutcome.DENIED, sanitizedCaller.outcome)

        val nullCaller = AutomationSecurity.auditRecord(
            1L,
            null,
            AutomationAction.OPEN_SETTINGS,
            AuditOutcome.ALLOWED,
            targetRuleId = "bad/id",
            detail = "   ",
        )
        assertEquals("unknown", nullCaller.callerPackage)
        assertEquals(null, nullCaller.targetRuleId)
        assertEquals(null, nullCaller.detail)
        assertEquals("unknown", AutomationSecurity.sanitizeCallerPackage(null))
        assertEquals("com.example.app", AutomationSecurity.sanitizeCallerPackage("com.example.app"))
        assertEquals("unknown", AutomationSecurity.sanitizeCallerPackage("com.example app"))
    }

    @Test
    fun auditDetailRedactsSecretsUrlsPathsAndIsBounded() {
        val raw = "Failed for /storage/emulated/0/Photos/secret.jpg " +
            "from https://bob:hunter2@dav.example.com/private?token=abc " +
            "Authorization: Bearer " + "A".repeat(40) + " password=hunter2 " +
            "content://media/external/images/secret.jpg"
        val sanitized = AutomationSecurity.sanitizeAuditDetail(raw)
        assertNotNull(sanitized)
        val safe = sanitized!!
        assertTrue(safe.length <= AutomationSecurity.MAX_AUDIT_DETAIL_CHARS)
        assertFalse(safe.contains("hunter2"))
        assertFalse(safe.contains("bob:"))
        assertFalse(safe.contains("dav.example.com"))
        assertFalse(safe.contains("secret.jpg"))
        assertFalse(safe.contains("/storage/emulated"))
        assertFalse(safe.contains("token=abc"))
        assertFalse(safe.contains("A".repeat(40)))
        assertTrue(safe.contains("<redacted>"))

        assertEquals(null, AutomationSecurity.sanitizeAuditDetail(null))
        assertEquals(null, AutomationSecurity.sanitizeAuditDetail(""))
        assertEquals(null, AutomationSecurity.sanitizeAuditDetail(" \n\t\r "))
        assertEquals("plain detail", AutomationSecurity.sanitizeAuditDetail(" plain\n\tdetail "))

        val longWithSecret = "x".repeat(5000) + " " + secret
        val bounded = AutomationSecurity.sanitizeAuditDetail(longWithSecret)!!
        assertTrue(bounded.length <= AutomationSecurity.MAX_AUDIT_DETAIL_CHARS)
        assertFalse(bounded.contains(secret))
        assertTrue(bounded.endsWith("…"))

        // Real boundary tests: redaction must happen before any truncation, so
        // a secret that starts at or straddles the old 2048-char input cap is
        // fully redacted instead of being cut below detection thresholds.
        val boundarySecret = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
        val atBoundaryRaw = " ".repeat(AutomationSecurity.MAX_AUDIT_DETAIL_INPUT_CHARS) + boundarySecret
        val atBoundary = AutomationSecurity.sanitizeAuditDetail(atBoundaryRaw)
        assertNotNull(atBoundary)
        assertEquals("<redacted>", atBoundary)
        assertFalse(atBoundary!!.contains(boundarySecret.take(8)))

        val straddlingRaw = " ".repeat(AutomationSecurity.MAX_AUDIT_DETAIL_INPUT_CHARS - 8) + boundarySecret
        val straddling = AutomationSecurity.sanitizeAuditDetail(straddlingRaw)
        assertNotNull(straddling)
        assertEquals("<redacted>", straddling)
        assertFalse(straddling!!.contains(boundarySecret.take(8)))

        val longSecret = boundarySecret + "Ab3".repeat(80)
        val longStraddling = AutomationSecurity.sanitizeAuditDetail(
            " ".repeat(AutomationSecurity.MAX_AUDIT_DETAIL_INPUT_CHARS - 8) + longSecret,
        )
        assertNotNull(longStraddling)
        assertEquals("<redacted>", longStraddling)
        assertFalse(longStraddling!!.contains(longSecret.take(8)))

        // Truncation around the 256-char output boundary stays well-formed.
        val atOutputBoundary = AutomationSecurity.sanitizeAuditDetail("x".repeat(254) + "\uD83D\uDE00" + "y")!!
        assertTrue(atOutputBoundary.length <= AutomationSecurity.MAX_AUDIT_DETAIL_CHARS)
        assertNoLoneSurrogates(atOutputBoundary)
    }

    @Test
    fun auditDetailStripsUnicodeControlsBidiAndUnpairedSurrogates() {
        val controlRaw = "safe \u202E evil \u2066 iso \u200B zero \uFEFF end " +
            "\u0085 next \u00A0 nbsp \u202F thin \u200F tail"
        val cleaned = AutomationSecurity.sanitizeAuditDetail(controlRaw)!!
        assertEquals("safe evil iso zero end next nbsp thin tail", cleaned)
        for (ch in cleaned) {
            assertFalse(
                "format/bidi control survived: U+${ch.code.toString(16)}",
                Character.getType(ch) == Character.FORMAT.toInt() ||
                    ch.code == 0x85 || ch.code == 0xA0,
            )
        }
        // Direction overrides are stripped rather than emitted.
        val override = AutomationSecurity.sanitizeAuditDetail("abc\u202Edef\u202C")!!
        assertEquals("abcdef", override)

        // Lone/unpaired surrogates are replaced; valid surrogate pairs survive.
        val surrogateRaw = "a\uD800b\uDC00c\uD83D\uDE00"
        val surrogateCleaned = AutomationSecurity.sanitizeAuditDetail(surrogateRaw)!!
        assertEquals("a\uFFFDb\uFFFDc\uD83D\uDE00", surrogateCleaned)
        assertNoLoneSurrogates(surrogateCleaned)
        assertFalse(surrogateCleaned.contains("\uD800"))
        assertFalse(surrogateCleaned.contains("\uDC00"))

        // Unpaired surrogate exactly at the input end and truncation boundary.
        val trailing = AutomationSecurity.sanitizeAuditDetail("ok\uD83D")!!
        assertEquals("ok\uFFFD", trailing)
        assertNoLoneSurrogates(trailing)
        val boundary = AutomationSecurity.sanitizeAuditDetail(
            "x".repeat(AutomationSecurity.MAX_AUDIT_DETAIL_CHARS - 2) + "\uD83D",
        )!!
        assertTrue(boundary.length <= AutomationSecurity.MAX_AUDIT_DETAIL_CHARS)
        assertNoLoneSurrogates(boundary)
    }

    @Test
    fun auditDetailUsesOptionalRedactionContextAndDefaultDoesNotInventIt() {
        val raw = "value $secret rule MyRule profile MyProfile ssid HomeNet path /data/user/0/app/files/notes.txt"
        // Default call has no supplied context: a bare unstructured token is
        // not magically known, while structured secrets/paths are still caught.
        assertEquals("hello $secret", AutomationSecurity.sanitizeAuditDetail("hello $secret"))
        val contextual = AutomationSecurity.sanitizeAuditDetail(
            raw,
            knownSecrets = listOf(secret),
            ruleNames = listOf("MyRule"),
            profileNames = listOf("MyProfile"),
            filePaths = listOf("/data/user/0/app/files/notes.txt"),
            sensitiveValues = listOf("HomeNet"),
        )!!
        assertFalse(contextual.contains(secret))
        assertFalse(contextual.contains("MyRule"))
        assertFalse(contextual.contains("MyProfile"))
        assertFalse(contextual.contains("HomeNet"))
        assertFalse(contextual.contains("notes.txt"))
        assertFalse(contextual.contains("/data/user/0"))
        assertTrue(contextual.contains("<redacted>"))
        assertTrue(contextual.contains("<name:"))
        assertTrue(contextual.contains("<path:"))

        // Context also flows through auditRecord/auditLogEntry.
        val record = AutomationSecurity.auditRecord(
            1L,
            CallerIdentity("com.other", 2),
            AutomationAction.SYNC_RULE,
            AuditOutcome.TRIGGERED,
            targetRuleId = validRuleId,
            detail = "known $secret HomeNet",
            knownSecrets = listOf(secret),
            sensitiveValues = listOf("HomeNet"),
        )
        assertFalse(record.detail!!.contains(secret))
        assertFalse(record.detail!!.contains("HomeNet"))
        val entry = AutomationSecurity.auditLogEntry(
            record,
            id = "ctx-1",
            knownSecrets = listOf(secret),
            sensitiveValues = listOf("HomeNet"),
        )
        assertFalse(entry.message.contains(secret))
        assertFalse(entry.message.contains("HomeNet"))
    }

    @Test
    fun auditLogEntriesAreNeverTreatedAsActualRuleRunsByHealthOrSchedule() {
        val rule = FolderRule(
            id = validRuleId,
            profileId = "p1",
            name = "Rule",
            localTreeUri = "content://tree/x",
            localLabel = "X",
            remotePath = "sync",
            mode = SyncMode.TWO_WAY,
            enabled = true,
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
        )
        val settings = AppSettings(scheduleHours = 4, networkMode = NetworkMode.ANY_NETWORK)
        val now = 100_000_000_000L
        val hour = 3_600_000L
        val caller = CallerIdentity("com.other", 7)
        val auditEntries = AuditOutcome.entries.mapIndexed { index, outcome ->
            AutomationSecurity.auditLogEntry(
                AutomationSecurity.auditRecord(
                    timestampEpochMs = now - hour + index,
                    caller = caller,
                    action = AutomationAction.SYNC_RULE,
                    outcome = outcome,
                    targetRuleId = validRuleId,
                    detail = "audit detail",
                ),
                id = "audit-$index",
            )
        }
        for (entry in auditEntries) {
            assertNull(entry.ruleId)
            assertTrue(entry.message.contains("rule $validRuleId"))
        }
        assertTrue(RuleConditions.latestRunByRule(auditEntries).isEmpty())
        assertNull(SyncPresentation.latestLogForRule(auditEntries, validRuleId))
        assertNull(SyncPresentation.latestActualRunForRule(auditEntries, validRuleId, now))
        assertEquals(SyncHealth.NO_RUN, SyncPresentation.healthLastRun(rule, auditEntries, busy = false).first)
        assertEquals(
            RuleConditions.Status.ELIGIBLE,
            SyncPresentation.scheduleStatus(rule, settings, auditEntries, now),
        )
        val noRunSummary = SyncPresentation.ruleHealthSummary(
            rule, auditEntries, emptyList(), busy = false, nowMs = now, settings = settings,
        )
        assertEquals(SyncHealth.NO_RUN, noRunSummary.health)
        assertNull(noRunSummary.lastRunAtEpochMs)
        assertNull(noRunSummary.lastActualRunAtEpochMs)
        assertEquals(RuleConditions.Status.ELIGIBLE, noRunSummary.scheduleStatus)

        // Real sync runs with ruleId still count, even when newer audit entries
        // (including success-shaped TRIGGERED/ALLOWED and error-shaped DENIED)
        // are appended after them.
        val realRun = SyncLogEntry(
            id = "real-run",
            timestampEpochMs = now - hour,
            title = "Sync: Rule",
            message = "done",
            success = true,
            outcome = LogOutcome.SUCCESS,
            ruleId = validRuleId,
        )
        val laterAudit = AutomationSecurity.auditLogEntry(
            AutomationSecurity.auditRecord(
                timestampEpochMs = now - 1,
                caller = caller,
                action = AutomationAction.SYNC_RULE,
                outcome = AuditOutcome.DENIED,
                targetRuleId = validRuleId,
            ),
            id = "later-denied",
        )
        val logs = auditEntries + realRun + laterAudit
        assertEquals(now - hour, RuleConditions.latestRunByRule(logs)[validRuleId])
        assertEquals("real-run", SyncPresentation.latestLogForRule(logs, validRuleId)?.id)
        assertEquals("real-run", SyncPresentation.latestActualRunForRule(logs, validRuleId, now)?.id)
        assertEquals(SyncHealth.CLEAN, SyncPresentation.healthLastRun(rule, logs, busy = false).first)
        assertEquals(RuleConditions.Status.NOT_DUE, SyncPresentation.scheduleStatus(rule, settings, logs, now))
        val withRunSummary = SyncPresentation.ruleHealthSummary(
            rule, logs, emptyList(), busy = false, nowMs = now, settings = settings,
        )
        assertEquals(SyncHealth.CLEAN, withRunSummary.health)
        assertEquals(now - hour, withRunSummary.lastRunAtEpochMs)
        assertEquals(now - hour, withRunSummary.lastActualRunAtEpochMs)
        assertEquals(RuleConditions.Status.NOT_DUE, withRunSummary.scheduleStatus)
    }

    @Test
    fun auditRecordToStringSanitizesAndSummarizesRawFields() {
        val crafted = AuditRecord(
            timestampEpochMs = -1L,
            callerPackage = "evil path /sdcard/secret",
            action = "token=" + secret,
            targetRuleId = "../secret.jpg",
            outcome = AuditOutcome.FAILED,
            detail = "https://bob:hunter2@dav.example.com/x password=hunter2 $secret",
        )
        val text = crafted.toString()
        assertTrue(text.contains("AuditRecord"))
        assertTrue(text.contains("unknown"))
        assertTrue(text.contains("UNKNOWN"))
        assertTrue(text.contains("FAILED"))
        assertFalse(text.contains(secret))
        assertFalse(text.contains("hunter2"))
        assertFalse(text.contains("secret.jpg"))
        assertFalse(text.contains("/sdcard/secret"))
        assertFalse(text.contains("dav.example.com"))
        assertTrue(text.length <= 512)

        val longDetail = AuditRecord(
            timestampEpochMs = 1L,
            callerPackage = "com.example.app",
            action = "SYNC_RULE",
            targetRuleId = validRuleId,
            outcome = AuditOutcome.TRIGGERED,
            detail = "x".repeat(5000),
        )
        val longText = longDetail.toString()
        assertFalse(longText.contains("xxxxxxxxxx"))
        assertTrue(longText.contains("com.example.app"))
        assertTrue(longText.contains(validRuleId))
        assertTrue(longText.length <= 512)

        val callerText = CallerIdentity("evil\npath /sdcard/secret", uid = 1).toString()
        assertTrue(callerText.contains("CallerIdentity"))
        assertTrue(callerText.contains("unknown"))
        assertFalse(callerText.contains("/sdcard/secret"))
        assertFalse(callerText.contains("evil"))
    }

    private fun assertNoLoneSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("lone high surrogate at $i", i + 1 < text.length && Character.isLowSurrogate(text[i + 1]))
                i += 2
            } else {
                assertFalse("lone low surrogate at $i", Character.isLowSurrogate(ch))
                i++
            }
        }
    }

    @Test
    fun auditLogEntryMapsExistingLogShapeAndDefensivelySanitizes() {
        val record = AutomationSecurity.auditRecord(
            timestampEpochMs = 42L,
            caller = CallerIdentity("com.other.automation", uid = 7),
            action = AutomationAction.SYNC_RULE,
            outcome = AuditOutcome.TRIGGERED,
            targetRuleId = validRuleId,
            detail = "password=hunter2 file /sdcard/private/photo.jpg https://u:p@host/x",
        )
        val entry = AutomationSecurity.auditLogEntry(record, id = "log-1")
        assertEquals("log-1", entry.id)
        assertEquals(42L, entry.timestampEpochMs)
        assertTrue(entry.success)
        assertEquals(LogOutcome.SUCCESS, entry.outcome)
        // Audit entries are never attributed as real rule runs (see P1); the
        // validated target remains safely visible in the message.
        assertNull(entry.ruleId)
        assertTrue(entry.message.contains("rule $validRuleId"))
        assertTrue(entry.title.contains("SYNC_RULE"))
        assertTrue(entry.message.contains("com.other.automation"))
        assertTrue(entry.message.contains("TRIGGERED"))
        assertTrue(entry.conflicts.isEmpty())
        assertFalse(entry.message.contains("hunter2"))
        assertFalse(entry.message.contains("/sdcard/private"))
        assertFalse(entry.message.contains("photo.jpg"))
        assertFalse(entry.message.contains("host/x"))
        assertFalse(entry.message.contains("u:p"))
        assertTrue(entry.message.length <= AutomationSecurity.MAX_AUDIT_LOG_MESSAGE_CHARS)

        val denied = AutomationSecurity.auditLogEntry(
            AutomationSecurity.auditRecord(
                1L,
                CallerIdentity("com.other", 2),
                null,
                AuditOutcome.DENIED,
                detail = "untrusted",
            ),
            id = "bad id/secret",
        )
        assertFalse(denied.success)
        assertEquals(LogOutcome.ERROR, denied.outcome)
        assertEquals(null, denied.ruleId)
        assertFalse(denied.id.contains("secret"))
        assertEquals(36, denied.id.length)
        assertTrue(denied.title.contains("UNKNOWN"))
        assertEquals(LogOutcome.SUCCESS, AuditOutcome.NO_OP.logOutcome)
        assertTrue(AuditOutcome.NO_OP.logSuccess)
        assertEquals(LogOutcome.ERROR, AuditOutcome.NOT_FOUND.logOutcome)
        assertFalse(AuditOutcome.FAILED.logSuccess)

        // Direct construction cannot bypass sanitization.
        val crafted = AuditRecord(
            timestampEpochMs = -1L,
            callerPackage = "evil path /sdcard/secret",
            action = "token=" + secret,
            targetRuleId = "../secret.jpg",
            outcome = AuditOutcome.FAILED,
            detail = "https://bob:hunter2@dav.example.com/x password=hunter2",
        )
        val craftedEntry = AutomationSecurity.auditLogEntry(crafted, id = "x".repeat(200))
        assertEquals(0L, craftedEntry.timestampEpochMs)
        assertTrue(craftedEntry.title.contains("UNKNOWN"))
        assertEquals(null, craftedEntry.ruleId)
        assertFalse(craftedEntry.message.contains("hunter2"))
        assertFalse(craftedEntry.message.contains("secret.jpg"))
        assertFalse(craftedEntry.message.contains("dav.example.com"))
        assertFalse(craftedEntry.message.contains(secret))
        assertTrue(craftedEntry.message.length <= AutomationSecurity.MAX_AUDIT_LOG_MESSAGE_CHARS)
        assertTrue(craftedEntry.title.length <= 64)
    }
}
