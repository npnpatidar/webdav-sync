package com.webdavsync

import com.webdavsync.automation.AuditOutcome
import com.webdavsync.automation.AuditRecord
import com.webdavsync.automation.AutomationAction
import com.webdavsync.automation.AutomationAudit
import com.webdavsync.automation.AutomationCaller
import com.webdavsync.automation.AutomationCallerPolicy
import com.webdavsync.automation.AutomationContract
import com.webdavsync.automation.AutomationIntentMapping
import com.webdavsync.automation.AutomationIntentExtras
import com.webdavsync.automation.AutomationPlugin
import com.webdavsync.automation.AutomationPluginApprovals
import com.webdavsync.automation.AutomationPluginBypassPolicy
import com.webdavsync.automation.AutomationPluginGate
import com.webdavsync.automation.AutomationPluginPolicy
import com.webdavsync.automation.AutomationResultFinisher
import com.webdavsync.automation.PluginGateSession
import com.webdavsync.automation.AutomationResultSink
import com.webdavsync.automation.AuditRateLimiter
import com.webdavsync.automation.BoundedKeys
import com.webdavsync.automation.PluginQueryResponder
import com.webdavsync.automation.AutomationRequest
import com.webdavsync.automation.AutomationRequestParser
import com.webdavsync.automation.AutomationSecurity
import com.webdavsync.automation.AutomationValidation
import com.webdavsync.automation.AutomationWorkerInput
import com.webdavsync.automation.AutomationWorkerInputParser
import com.webdavsync.automation.AutomationWorkerInputResult
import com.webdavsync.automation.AutomationWorkerPlan
import com.webdavsync.automation.AutomationWorkerPlanner
import com.webdavsync.automation.AutomationWorkerKeys
import com.webdavsync.automation.CallerFacts
import com.webdavsync.automation.CallerIdentity
import com.webdavsync.automation.DeepLink
import com.webdavsync.automation.DeepLinkBuilder
import com.webdavsync.automation.DeepLinkErrorCode
import com.webdavsync.automation.DeepLinkIntentResult
import com.webdavsync.automation.PluginAction
import com.webdavsync.automation.PluginBundleCodec
import com.webdavsync.automation.PluginDecodeResult
import com.webdavsync.automation.PluginErrorCode
import com.webdavsync.automation.PluginExtrasConverter
import com.webdavsync.automation.PluginFireDecision
import com.webdavsync.automation.PluginNoticeBuilder
import com.webdavsync.automation.PluginRequest
import com.webdavsync.automation.AutomationAuthorization
import com.webdavsync.automation.AutomationDispatcher
import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.TransferSource
import com.webdavsync.ui.AutomationUi
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.TransferUi
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.SyncWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class AutomationRuntimeTest {

    private fun rule(
        id: String = "r-1",
        enabled: Boolean = true,
        priority: Int = 0,
        perFolder: Boolean = true,
        scheduleHours: Int = 4,
        allowMassDeletes: Boolean = false,
    ) = FolderRule(
        id = id,
        profileId = "p1",
        name = "Rule $id",
        localTreeUri = "content://tree/primary%3ATest",
        localLabel = "Test",
        remotePath = "sync",
        mode = SyncMode.TWO_WAY,
        enabled = enabled,
        priority = priority,
        perFolderConditions = perFolder,
        scheduleHours = scheduleHours,
        networkMode = NetworkMode.WIFI_ONLY,
        allowMassDeletes = allowMassDeletes,
    )

    private val now = 100_000_000_000L

    private fun planner(
        input: AutomationWorkerInput,
        rules: List<FolderRule> = listOf(rule()),
        logs: List<SyncLogEntry> = emptyList(),
        settings: AppSettings = AppSettings(scheduleHours = 0),
        batteryPercent: Int = 80,
        charging: Boolean = false,
        network: RuleConditions.NetworkSnapshot = RuleConditions.NetworkSnapshot(
            connected = true,
            unmetered = true,
            metered = false,
        ),
    ): AutomationWorkerPlan = AutomationWorkerPlanner.plan(
        input = input,
        rules = rules,
        logs = logs,
        settings = settings,
        batteryPercent = batteryPercent,
        charging = charging,
        network = network,
        nowMs = now,
        zone = ZoneOffset.UTC,
    )

    // ---- worker input / planner -------------------------------------------

    @Test
    fun workerInputDefaultsBypassFalseFiltersRulesAndValidatesIds() {
        val legacy = AutomationWorkerInputParser.parse(
            automation = false,
            ruleId = "not-a-rule-id!!",
            bypassConditions = true,
        )
        assertTrue(legacy is AutomationWorkerInputResult.Valid)
        val legacyInput = (legacy as AutomationWorkerInputResult.Valid).input
        assertFalse(legacyInput.automation)
        assertFalse(legacyInput.bypassConditions)
        assertNull(legacyInput.normalizedRuleId)
        assertTrue(legacyInput.requiresConditionGate(manual = false))
        assertFalse(legacyInput.requiresConditionGate(manual = true))

        val defaultAutomation = AutomationWorkerInputParser.parse(
            automation = true,
            ruleId = "r-1",
            bypassConditions = false,
        ) as AutomationWorkerInputResult.Valid
        assertTrue(defaultAutomation.input.automation)
        assertFalse(defaultAutomation.input.bypassConditions)
        assertEquals("r-1", defaultAutomation.input.normalizedRuleId)
        assertTrue(defaultAutomation.input.requiresConditionGate(manual = false))
        assertTrue("automation ignore manual bypass unless explicit", defaultAutomation.input.requiresConditionGate(manual = true))

        val bypass = AutomationWorkerInputParser.parse(
            automation = true,
            ruleId = "",
            bypassConditions = true,
        ) as AutomationWorkerInputResult.Valid
        assertTrue(bypass.input.bypassConditions)
        assertNull("blank rule id means all enabled rules", bypass.input.normalizedRuleId)
        assertFalse(bypass.input.requiresConditionGate(manual = false))

        val whitespace = AutomationWorkerInputParser.parse(true, "   ", false) as AutomationWorkerInputResult.Valid
        assertNull(whitespace.input.normalizedRuleId)

        assertTrue(AutomationWorkerInputParser.parse(true, "bad/id", false) is AutomationWorkerInputResult.Invalid)
        assertTrue(AutomationWorkerInputParser.parse(true, "bad path", false) is AutomationWorkerInputResult.Invalid)
        assertTrue(AutomationWorkerInputParser.parse(true, "r-1".repeat(100), false) is AutomationWorkerInputResult.Invalid)
        assertTrue(AutomationValidation.isValidRuleId("rule_1.a-b~9"))
        assertFalse(AutomationWorkerInput(automation = true, ruleId = "bad id").isValid)
        assertTrue(AutomationWorkerInput().isValid)

        assertEquals(SyncWorker.KEY_RULE_ID, AutomationWorkerKeys.KEY_RULE_ID)
        assertEquals(SyncWorker.KEY_BYPASS_CONDITIONS, AutomationWorkerKeys.KEY_BYPASS_CONDITIONS)
        assertEquals(SyncWorker.KEY_AUTOMATION, AutomationWorkerKeys.KEY_AUTOMATION)
        assertEquals(
            mapOf(
                SyncWorker.KEY_AUTOMATION to true,
                SyncWorker.KEY_RULE_ID to "r-1",
                SyncWorker.KEY_BYPASS_CONDITIONS to true,
            ),
            SyncScheduler.automationInputValues("r-1", true),
        )
        assertEquals("", SyncScheduler.automationInputValues(null, false)[SyncWorker.KEY_RULE_ID])
    }

    @Test
    fun automationPlannerRespectsConditionsByDefaultAndBypassesOnlyConditionsExplicitly() {
        val eligible = planner(AutomationWorkerInput(automation = true, ruleId = "r-1", bypassConditions = false))
        assertTrue(eligible is AutomationWorkerPlan.Run)
        val run = eligible as AutomationWorkerPlan.Run
        assertEquals(setOf("r-1"), run.ruleIds)
        assertFalse(run.bypassConditions)

        val metered = RuleConditions.NetworkSnapshot(
            connected = true,
            unmetered = false,
            metered = true,
        )
        val skipConditions = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1", bypassConditions = false),
            network = metered,
        )
        assertTrue(skipConditions is AutomationWorkerPlan.Skip)
        val skip = skipConditions as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NO_OP, skip.outcome)
        assertEquals("r-1", skip.targetRuleId)
        assertTrue(skip.detail.startsWith("Conditions not met:"))
        assertTrue(skip.detail.contains("NETWORK"))

        val bypass = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1", bypassConditions = true),
            network = metered,
        )
        assertTrue(bypass is AutomationWorkerPlan.Run)
        assertEquals(setOf("r-1"), (bypass as AutomationWorkerPlan.Run).ruleIds)
        assertTrue(bypass.bypassConditions)

        // Disabled target never runs, even with bypassConditions.
        val disabled = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1", bypassConditions = true),
            rules = listOf(rule(enabled = false)),
        ) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NO_OP, disabled.outcome)
        assertTrue(disabled.detail.contains("disabled"))

        val missing = planner(
            AutomationWorkerInput(automation = true, ruleId = "missing", bypassConditions = true),
        ) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NOT_FOUND, missing.outcome)

        val invalid = planner(AutomationWorkerInput(automation = true, ruleId = "bad id")) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.FAILED, invalid.outcome)

        // Manual-only schedule is a routine condition state -> NO_OP, no sync.
        val manualOnly = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1"),
            rules = listOf(rule(scheduleHours = 0)),
        ) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NO_OP, manualOnly.outcome)
        assertTrue(manualOnly.detail.contains("MANUAL_ONLY"))

        // Charging/battery condition respected.
        val chargingRule = rule().copy(chargingOnly = true, minBatteryPercent = 50)
        val batterySkip = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1"),
            rules = listOf(chargingRule),
            batteryPercent = 30,
            charging = false,
        ) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NO_OP, batterySkip.outcome)
        assertTrue(batterySkip.detail.contains("BATTERY"))
        val batteryRun = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-1"),
            rules = listOf(chargingRule),
            batteryPercent = 80,
            charging = true,
        )
        assertTrue(batteryRun is AutomationWorkerPlan.Run)
    }

    @Test
    fun automationPlannerFiltersTargetAndOrdersEnabledRulesByPriority() {
        val rules = listOf(
            rule("r-a", priority = 0),
            rule("r-b", priority = 5),
            rule("r-c", priority = 5),
            rule("r-off", enabled = false, priority = 9),
        )
        val filtered = planner(
            AutomationWorkerInput(automation = true, ruleId = "r-a"),
            rules = rules,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
        ) as AutomationWorkerPlan.Run
        assertEquals(listOf("r-a"), filtered.orderedRuleIds)

        val all = planner(
            AutomationWorkerInput(automation = true, ruleId = null, bypassConditions = true),
            rules = rules,
        ) as AutomationWorkerPlan.Run
        assertTrue(all.ruleIds.containsAll(listOf("r-a", "r-b", "r-c")))
        assertFalse(all.ruleIds.contains("r-off"))
        assertEquals(listOf("r-b", "r-c", "r-a"), all.orderedRuleIds)
        assertTrue(all.bypassConditions)

        val noneEnabled = planner(
            AutomationWorkerInput(automation = true, ruleId = null, bypassConditions = true),
            rules = listOf(rule("off", enabled = false)),
        ) as AutomationWorkerPlan.Skip
        assertEquals(AuditOutcome.NO_OP, noneEnabled.outcome)
        assertTrue(noneEnabled.detail.contains("No enabled rules"))
    }

    // ---- caller identity / extras -----------------------------------------

    @Test
    fun callerPolicyMapsBinderPackageFactsAndPrivilegedAllowlist() {
        val own = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 10100, packageNames = listOf("com.webdavsync"), permissionGranted = true, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertTrue(own.isSameApp)
        assertTrue(own.hasPermissionGranted)
        assertEquals("com.webdavsync", own.packageName)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Allowed, AutomationSecurity.authorize(own))

        val sameSigner = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 10200, packageNames = listOf("com.example.trusted"), permissionGranted = true, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertFalse(sameSigner.isSameApp)
        assertTrue(sameSigner.hasPermissionGranted)
        assertFalse(sameSigner.isPrivilegedSystem)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Allowed, AutomationSecurity.authorize(sameSigner))

        val privileged = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 1000, packageNames = listOf("android"), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertTrue(privileged.isPrivilegedSystem)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Allowed, AutomationSecurity.authorize(privileged))

        val spoofSystemUid = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 1000, packageNames = listOf("com.evil.app"), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertFalse(spoofSystemUid.isPrivilegedSystem)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Denied, AutomationSecurity.authorize(spoofSystemUid))

        val spoofPackage = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 10500, packageNames = listOf("android"), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertFalse(spoofPackage.isPrivilegedSystem)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Denied, AutomationSecurity.authorize(spoofPackage))

        val untrusted = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 10300, packageNames = listOf("com.example.other"), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Denied, AutomationSecurity.authorize(untrusted))
        val unknown = AutomationCallerPolicy.resolve(
            CallerFacts(uid = 10300, packageNames = emptyList(), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync"),
        )
        assertEquals(AutomationSecurity.UNKNOWN_PACKAGE, unknown.packageName)
        assertEquals(com.webdavsync.automation.AutomationAuthorization.Denied, AutomationSecurity.authorize(unknown))
        assertTrue(AutomationCallerPolicy.isPrivilegedSystem(0, "com.android.shell"))
        assertFalse(AutomationCallerPolicy.isPrivilegedSystem(-1, "android"))
        assertFalse(AutomationCallerPolicy.isPrivilegedSystem(10000, "android"))
    }

    @Test
    fun intentExtrasConversionPreservesStrictnessAndCapsHostileMaps() {
        assertTrue(AutomationIntentExtras.fromRaw(null).isEmpty())
        val valid = AutomationIntentExtras.fromRaw(
            mapOf(
                "com.webdavsync.automation.extra.RULE_ID" to "r-1",
                "com.webdavsync.automation.extra.BYPASS_CONDITIONS" to "true",
            ),
        )
        val parsed = AutomationRequestParser.parse(AutomationAction.SYNC_RULE.wireValue, valid)
        assertTrue(parsed is com.webdavsync.automation.AutomationParseResult.Success)
        assertEquals(
            AutomationRequest.SyncRule("r-1", bypassConditions = true),
            (parsed as com.webdavsync.automation.AutomationParseResult.Success).request,
        )

        // Non-string values become null, so allowlisted keys are rejected.
        val nonString = AutomationIntentExtras.fromRaw(
            mapOf(
                "com.webdavsync.automation.extra.RULE_ID" to 42,
                "com.webdavsync.automation.extra.BYPASS_CONDITIONS" to true,
            ),
        )
        assertNull(nonString["com.webdavsync.automation.extra.RULE_ID"])
        assertNull(nonString["com.webdavsync.automation.extra.BYPASS_CONDITIONS"])
        assertTrue(
            AutomationRequestParser.parse(AutomationAction.SYNC_RULE.wireValue, nonString)
                is com.webdavsync.automation.AutomationParseResult.Invalid,
        )
        val extra = AutomationIntentExtras.fromRaw(mapOf("unexpected" to "x"))
        assertTrue(
            AutomationRequestParser.parse(AutomationAction.SYNC_ALL.wireValue, extra)
                is com.webdavsync.automation.AutomationParseResult.Invalid,
        )
        val many = (1..(AutomationContract.MAX_EXTRAS_COUNT + 5)).associate { "k$it" to "v$it" }
        val capped = AutomationIntentExtras.fromRaw(many)
        assertEquals(AutomationContract.MAX_EXTRAS_COUNT + 1, capped.size)
        assertTrue(
            AutomationRequestParser.parse(AutomationAction.SYNC_ALL.wireValue, capped)
                is com.webdavsync.automation.AutomationParseResult.Invalid,
        )
    }

    @Test
    fun untrustedCallerIsDeniedBeforeParsingWhileAllowedCallerParses() {
        val denied = AutomationSecurity.parseAuthorizedRequest(
            caller = CallerFacts(uid = 10300, packageNames = listOf("com.evil"), permissionGranted = false, ownUid = 10100, ownPackage = "com.webdavsync")
                .let(AutomationCallerPolicy::resolve),
            action = AutomationAction.SYNC_RULE.wireValue,
            extras = mapOf("com.webdavsync.automation.extra.RULE_ID" to "r-1"),
        )
        assertEquals(com.webdavsync.automation.AuthorizedRequestResult.Denied, denied)
        val allowed = AutomationSecurity.parseAuthorizedRequest(
            caller = CallerFacts(uid = 10100, packageNames = listOf("com.webdavsync"), permissionGranted = true, ownUid = 10100, ownPackage = "com.webdavsync")
                .let(AutomationCallerPolicy::resolve),
            action = AutomationAction.SYNC_RULE.wireValue,
            extras = mapOf("com.webdavsync.automation.extra.RULE_ID" to "r-1"),
        )
        assertTrue(allowed is com.webdavsync.automation.AuthorizedRequestResult.Allowed)
    }

    // ---- deep links / UI ---------------------------------------------------

    @Test
    fun deepLinkIntentMappingAndRoutingNeverAutoSyncs() {
        assertTrue(AutomationIntentMapping.parseDeepLinkData(null) is DeepLinkIntentResult.None)
        assertTrue(AutomationIntentMapping.parseDeepLinkData("https://example.com/x") is DeepLinkIntentResult.None)
        assertTrue(AutomationIntentMapping.parseDeepLinkData("") is DeepLinkIntentResult.None)

        val settings = AutomationIntentMapping.parseDeepLinkData("webdavsync://settings")
        assertEquals(DeepLinkIntentResult.Valid(DeepLink.Settings), settings)
        assertEquals(
            DeepLinkIntentResult.Valid(DeepLink.SyncRule("r-1", true)),
            AutomationIntentMapping.parseDeepLinkData(DeepLinkBuilder.ruleSync("r-1", true)),
        )
        val invalid = AutomationIntentMapping.parseDeepLinkData("webdavsync://rule/../sync") as DeepLinkIntentResult.Invalid
        assertEquals(DeepLinkErrorCode.TRAVERSAL_NOT_ALLOWED, invalid.code)
        assertFalse(invalid.message.contains("r-secret"))

        assertEquals(
            AutomationUi.DeepLinkNavigation(AutomationUi.DeepLinkDestination.SETTINGS),
            AutomationUi.navigationFor(DeepLink.Settings),
        )
        assertEquals(
            AutomationUi.DeepLinkNavigation(AutomationUi.DeepLinkDestination.LOGS),
            AutomationUi.navigationFor(DeepLink.Logs),
        )
        assertEquals(
            AutomationUi.DeepLinkNavigation(AutomationUi.DeepLinkDestination.TRANSFER),
            AutomationUi.navigationFor(DeepLink.Transfer),
        )
        val ruleNav = AutomationUi.navigationFor(DeepLink.Rule("r-1"))
        assertEquals(AutomationUi.DeepLinkDestination.RULE, ruleNav.destination)
        assertEquals("r-1", ruleNav.ruleId)
        assertFalse(ruleNav.requiresUserConfirmation)

        val defaultSync = AutomationUi.navigationFor(DeepLink.SyncRule("r-1", false))
        assertEquals(AutomationUi.DeepLinkDestination.SYNC_CONFIRMATION, defaultSync.destination)
        assertTrue(defaultSync.requiresUserConfirmation)
        assertFalse(defaultSync.bypassConditions)

        val bypassSync = AutomationUi.navigationFor(DeepLink.SyncRule("r-1", true))
        assertEquals(AutomationUi.DeepLinkDestination.SYNC_CONFIRMATION, bypassSync.destination)
        assertTrue(bypassSync.requiresUserConfirmation)
        assertTrue(bypassSync.bypassConditions)
        assertFalse(com.webdavsync.automation.DeepLinkAccessPolicy.allowsUnconfirmedSync(DeepLink.SyncRule("r-1", true)))

        val defaultModel = AutomationUi.syncConfirmation("Photos", DeepLink.SyncRule("r-1", false))
        assertEquals("Confirm sync?", defaultModel.title)
        assertTrue(defaultModel.message.contains("Photos"))
        assertTrue(defaultModel.message.contains("conditions"))
        assertTrue(defaultModel.message.contains("nothing runs"))
        assertTrue(defaultModel.details.any { it.contains("Condition gates remain enforced") })
        assertEquals("Sync now", defaultModel.confirmLabel)
        assertEquals("Cancel", defaultModel.cancelLabel)

        val bypassModel = AutomationUi.syncConfirmation("Photos", DeepLink.SyncRule("r-1", true))
        assertEquals("Confirm bypass sync?", bypassModel.title)
        assertTrue(bypassModel.message.contains("bypass"))
        assertTrue(bypassModel.details.any { it.contains("bypass") })
        assertEquals("Sync and bypass conditions", bypassModel.confirmLabel)
        assertTrue(AutomationUi.DEEP_LINK_INVALID_MESSAGE.isNotBlank())
        assertTrue(AutomationUi.DEEP_LINK_RULE_NOT_FOUND_MESSAGE.contains("not found"))
        assertEquals("Sync requested.", AutomationUi.resultMessage(AutomationRequest.SyncRule("r-1"), "TRIGGERED"))
        assertEquals("Folder rule not found.", AutomationUi.resultMessage(AutomationRequest.SyncAll(), "NOT_FOUND"))
    }

    // ---- plugin runtime ----------------------------------------------------

    @Test
    fun pluginExtrasConversionRejectsNonStringUnknownOversizeAndAcceptsValid() {
        val valid = PluginBundleCodec.encodeBundle(PluginRequest.SyncRule("r-1", bypassConditions = true))
        assertEquals(
            PluginDecodeResult.Success(PluginRequest.SyncRule("r-1", true)),
            PluginExtrasConverter.fromRaw(valid),
        )
        assertEquals(PluginDecodeResult.Invalid(PluginErrorCode.EMPTY), PluginExtrasConverter.fromRaw(null))
        assertEquals(PluginDecodeResult.Invalid(PluginErrorCode.EMPTY), PluginExtrasConverter.fromRaw(emptyMap<String, Any?>()))
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.INVALID_VALUE),
            PluginExtrasConverter.fromRaw(
                valid.mapValues { (key, value) -> if (key == AutomationPlugin.VERSION_KEY) 1 else value },
            ),
        )
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.UNEXPECTED_KEY),
            PluginExtrasConverter.fromRaw(valid + ("unused" to 1)),
        )
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.UNEXPECTED_KEY),
            PluginExtrasConverter.fromRaw(valid + ("com.evil.extra" to "x")),
        )
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.INVALID_KEY),
            PluginExtrasConverter.fromRaw(mapOf(42 to "x")),
        )
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.TOO_MANY_ENTRIES),
            PluginExtrasConverter.fromRaw((1..(AutomationPlugin.MAX_BUNDLE_ENTRIES + 1)).associate { "k$it" to "v" }),
        )
        val oversized = valid.toMutableMap().apply { put(AutomationPlugin.ACTION_KEY, "x".repeat(AutomationPlugin.MAX_VALUE_CHARS + 1)) }
        assertEquals(
            PluginDecodeResult.Invalid(PluginErrorCode.INVALID_VALUE),
            PluginExtrasConverter.fromRaw(oversized),
        )
        // Missing version/action still rejected by the codec.
        assertTrue(
            PluginExtrasConverter.fromRaw(mapOf(AutomationPlugin.ACTION_KEY to "SYNC_ALL"))
                is PluginDecodeResult.Invalid,
        )
    }

    @Test
    fun pluginSecurityGateFailsClosedWhenDisabledOrMalformed() {
        val validDecode = PluginBundleCodec.decodeBundle(
            PluginBundleCodec.encodeBundle(PluginRequest.SyncAll()),
        )
        val disabled = AutomationPluginPolicy.evaluateFire(enabled = false, decode = validDecode)
        assertTrue(disabled is PluginFireDecision.Denied)
        assertEquals(AuditOutcome.DENIED, (disabled as PluginFireDecision.Denied).outcome)
        assertEquals(AutomationPluginPolicy.DISABLED_DETAIL, disabled.detail)

        val malformed = AutomationPluginPolicy.evaluateFire(
            enabled = true,
            decode = PluginDecodeResult.Invalid(PluginErrorCode.UNEXPECTED_KEY),
        ) as PluginFireDecision.Denied
        assertEquals(AuditOutcome.DENIED, malformed.outcome)
        assertTrue(malformed.detail.contains("UNEXPECTED_KEY"))
        assertFalse(malformed.detail.contains("secret"))

        val unapproved = AutomationPluginPolicy.evaluateFire(true, validDecode) as PluginFireDecision.Denied
        assertEquals(AuditOutcome.DENIED, unapproved.outcome)
        assertTrue(unapproved.detail.contains("approved"))
        val approvedHash = AutomationPluginApprovals.approvedBundleHash(PluginRequest.SyncAll())
        val allowed = AutomationPluginPolicy.evaluateFire(true, validDecode, setOf(approvedHash))
        assertTrue(allowed is PluginFireDecision.Allowed)
        val request = (allowed as PluginFireDecision.Allowed).request
        assertEquals(PluginAction.SYNC_ALL, request.action)
        assertEquals(AutomationRequest.SyncAll(false), request.toAutomationRequest())
        assertFalse(request.respectsConditions.not())
        // An approved non-bypass bundle must not authorize a crafted bypass.
        val craftedBypass = PluginBundleCodec.decodeBundle(
            PluginBundleCodec.encodeBundle(PluginRequest.SyncAll(bypassConditions = true)),
        )
        val craftedDecision = AutomationPluginPolicy.evaluateFire(
            true,
            craftedBypass,
            setOf(approvedHash),
        ) as PluginFireDecision.Denied
        assertEquals(AuditOutcome.DENIED, craftedDecision.outcome)
        // Disabled ignores approvals.
        val disabledWithApproval = AutomationPluginPolicy.evaluateFire(
            false,
            validDecode,
            setOf(approvedHash),
        ) as PluginFireDecision.Denied
        assertEquals(AutomationPluginPolicy.DISABLED_DETAIL, disabledWithApproval.detail)

        val bypassRequest = PluginRequest.SyncRule("r-1", bypassConditions = true)
        assertFalse(bypassRequest.respectsConditions)
        assertTrue(bypassRequest.toAutomationRequest() is AutomationRequest.SyncRule)
        assertTrue((bypassRequest.toAutomationRequest() as AutomationRequest.SyncRule).bypassConditions)

        for (action in PluginAction.entries) {
            assertTrue(AutomationUi.pluginActionLabel(action).isNotBlank())
            assertEquals(
                when (action) {
                    PluginAction.SYNC_RULE -> AutomationAction.SYNC_RULE
                    PluginAction.SYNC_ALL -> AutomationAction.SYNC_ALL
                    PluginAction.PAUSE_SYNC -> AutomationAction.PAUSE_SYNC
                    PluginAction.CANCEL_SYNC -> AutomationAction.CANCEL_SYNC
                    PluginAction.OPEN_RULE -> AutomationAction.OPEN_RULE
                },
                AutomationUi.pluginActionToAutomationAction(action),
            )
        }
        assertTrue(AutomationUi.pluginActionNeedsRule(PluginAction.SYNC_RULE))
        assertTrue(AutomationUi.pluginActionNeedsRule(PluginAction.OPEN_RULE))
        assertFalse(AutomationUi.pluginActionNeedsRule(PluginAction.PAUSE_SYNC))
        assertTrue(AutomationUi.pluginActionSupportsBypass(PluginAction.SYNC_ALL))
        assertFalse(AutomationUi.pluginActionSupportsBypass(PluginAction.OPEN_RULE))
        assertTrue(AutomationUi.pluginRequestSummary(PluginAction.SYNC_RULE, "Photos", true).contains("bypass"))
        assertTrue(AutomationUi.PLUGIN_BYPASS_WARNING.contains("Disabled rules"))
    }

    // ---- settings / audit --------------------------------------------------

    @Test
    fun automationPluginSettingDefaultsFalseAndCorruptValuesFailClosed() {
        assertFalse(AppSettings().automationPluginsEnabled)
        val enabled = AppSettings(automationPluginsEnabled = true)
        val decoded = StateCodec.decodeSettings(StateCodec.encodeSettings(enabled))
        assertTrue(decoded.ok)
        assertTrue(decoded.value.automationPluginsEnabled)

        val legacy = StateCodec.decodeSettings("""{"scheduleHours":4}""")
        assertTrue(legacy.ok)
        assertFalse(legacy.value.automationPluginsEnabled)

        for (corrupt in listOf("\"true\"", "1", "null", "[]", "{}")) {
            val result = StateCodec.decodeSettings("""{"scheduleHours":6,"automationPluginsEnabled":$corrupt}""")
            assertTrue("corrupt value $corrupt should normalize safely", result.ok)
            assertEquals(6, result.value.scheduleHours)
            assertFalse("corrupt value $corrupt must fail closed to false", result.value.automationPluginsEnabled)
        }
        val corruptBlob = StateCodec.decodeSettings("{not json")
        assertFalse(corruptBlob.ok)
        assertFalse(corruptBlob.value.automationPluginsEnabled)
        assertTrue(corruptBlob.value.hideNotificationContent)
    }

    @Test
    fun formPreservationIncludesAutomationPluginToggle() {
        val enabled = AppSettings(automationPluginsEnabled = true)
        val disabled = AppSettings(automationPluginsEnabled = false)
        val canonical = FormPreservation.settingsFormState(enabled)
        assertTrue(canonical.automationPluginsEnabled)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, enabled))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical, disabled))
        assertTrue(
            FormPreservation.isSettingsFormDirty(
                canonical.copy(automationPluginsEnabled = false),
                enabled,
            ),
        )
        val preserved = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
        )
        assertTrue("unspecified automationPluginsEnabled keeps existing", preserved.automationPluginsEnabled)
        val turnedOff = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
            automationPluginsEnabled = false,
        )
        assertFalse(turnedOff.automationPluginsEnabled)
        assertFalse(FormPreservation.settingsFormState(disabled).automationPluginsEnabled)
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("TRIGGER_AUTOMATION"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("conditions"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("confirmation"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("audited"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("safety"))
        assertTrue(AutomationUi.PLUGIN_ENABLE_WARNING.contains("any app"))
        assertTrue(AutomationUi.PLUGIN_SETTING_SUBTITLE.contains("Disabled by default"))
        assertTrue(AutomationUi.settingsAutomationSummary(true).contains("enabled"))
        assertEquals("Automation plugins disabled", AutomationUi.settingsAutomationSummary(false))
    }

    @Test
    fun auditLogEntryMappingIsSanitizedBoundedRulelessAndIgnoredByRuleHealth() {
        val caller = AutomationCaller.deepLink()
        val record = AutomationAudit.record(
            caller = caller,
            action = AutomationAction.SYNC_RULE,
            outcome = AuditOutcome.TRIGGERED,
            targetRuleId = "r-1",
            detail = "sync password=hunter2 rule /storage/emulated/0/secret.txt",
            timestampEpochMs = 1234L,
        )
        assertEquals("deep-link", record.callerPackage)
        assertEquals("SYNC_RULE", record.action)
        assertEquals("r-1", record.targetRuleId)
        val entry = AutomationAudit.logEntry(record)
        assertEquals("Automation: SYNC_RULE", entry.title)
        assertEquals(1234L, entry.timestampEpochMs)
        assertNull("audit entries must never be attributed to a rule", entry.ruleId)
        assertEquals(LogOutcome.SUCCESS, entry.outcome)
        assertTrue(entry.success)
        assertTrue(entry.message.contains("Caller deep-link"))
        assertTrue(entry.message.contains("outcome TRIGGERED"))
        assertTrue(entry.message.contains("rule r-1"))
        assertFalse(entry.message.contains("hunter2"))
        assertFalse(entry.message.contains("password=hunter2"))
        assertFalse(entry.conflicts.isNotEmpty())
        assertTrue(entry.message.length <= AutomationSecurity.MAX_AUDIT_LOG_MESSAGE_CHARS)
        assertNull(RuleConditions.latestRunByRule(listOf(entry))["r-1"])

        val denied = AutomationAudit.logEntry(
            AutomationAudit.record(
                caller = AutomationCaller.pluginHost(),
                action = null,
                outcome = AuditOutcome.DENIED,
                detail = "x".repeat(1000),
            ),
        )
        assertEquals("Automation: UNKNOWN", denied.title)
        assertEquals(LogOutcome.ERROR, denied.outcome)
        assertFalse(denied.success)
        assertEquals("plugin-host", AutomationCaller.pluginHost().packageName)
        assertTrue(AutomationSecurity.sanitizeAuditDetail("x".repeat(1000))!!.length <= AutomationSecurity.MAX_AUDIT_DETAIL_CHARS)
        assertEquals("automation-worker", AutomationCaller.worker().packageName)
        assertEquals("com.example.host", AutomationCaller.pluginHost("com.example.host").packageName)
    }

    @Test
    fun transferSourceMapsAutomationAndWorkerFlagsCompatibly() {
        assertEquals(TransferSource.AUTOMATION, TransferSource.fromWorkerFlags(false, false, automation = true))
        assertEquals(TransferSource.AUTOMATION, TransferSource.fromWorkerFlags(true, false, automation = true))
        assertEquals(TransferSource.RETRY, TransferSource.fromWorkerFlags(true, true, automation = true))
        assertEquals(TransferSource.MANUAL, TransferSource.fromWorkerFlags(true, false))
        assertEquals(TransferSource.PERIODIC, TransferSource.fromWorkerFlags(false, false))
        assertEquals("Automation", TransferUi.sourceLabel(TransferSource.AUTOMATION))
    }

    @Test
    fun manifestDeclaresProtectedAutomationSurfaceAndDeepLinkRoute() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
        assertNotNull("AndroidManifest.xml not found", manifest)
        val text = manifest!!.readText()
        val permission = Regex("""<permission\s+[^>]*android:name="com\.webdavsync\.permission\.TRIGGER_AUTOMATION"[^>]*>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.value
        assertNotNull("automation permission missing", permission)
        assertTrue(permission!!.contains("android:protectionLevel=\"signature\""))

        val receiver = Regex("""<receiver\s+[^>]*android:name="\.automation\.AutomationReceiver"[^>]*>.*?</receiver>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.value
        assertNotNull("AutomationReceiver missing", receiver)
        assertTrue(receiver!!.contains("android:exported=\"true\""))
        assertTrue(receiver.contains("android:permission=\"com.webdavsync.permission.TRIGGER_AUTOMATION\""))
        for (action in listOf("SYNC_RULE", "SYNC_ALL", "PAUSE_SYNC", "CANCEL_SYNC")) {
            assertTrue("missing $action", receiver.contains("com.webdavsync.automation.action.$action"))
        }
        assertFalse("OPEN actions must not be broadcast-filtered", receiver.contains("OPEN_RULE"))
        assertFalse(receiver.contains("OPEN_SETTINGS"))

        val mainActivity = Regex("""<activity\s+[^>]*android:name="\.MainActivity"[^>]*>.*?</activity>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.value
        assertNotNull("MainActivity missing", mainActivity)
        assertTrue(mainActivity!!.contains("android.intent.action.MAIN"))
        assertTrue(mainActivity.contains("android.intent.category.LAUNCHER"))
        assertTrue(mainActivity.contains("android.intent.action.VIEW"))
        assertTrue(mainActivity.contains("android.intent.category.BROWSABLE"))
        assertTrue(mainActivity.contains("android:scheme=\"webdavsync\""))
        assertTrue(mainActivity.contains("android:launchMode=\"singleTop\""))

        val pluginActivity = Regex("""<activity\s+[^>]*android:name="\.automation\.AutomationPluginActivity"[^>]*>.*?</activity>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.value
        assertNotNull("AutomationPluginActivity missing", pluginActivity)
        assertTrue(pluginActivity!!.contains("android:exported=\"true\""))
        assertTrue(pluginActivity.contains(AutomationPlugin.ACTION_EDIT_SETTING))
        assertTrue(pluginActivity.contains(AutomationPlugin.ACTION_REQUEST_QUERY))

        val fire = Regex("""<receiver\s+[^>]*android:name="\.automation\.AutomationPluginFireReceiver"[^>]*>.*?</receiver>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.value
        assertNotNull("AutomationPluginFireReceiver missing", fire)
        assertTrue(fire!!.contains("android:exported=\"true\""))
        assertTrue(fire.contains(AutomationPlugin.ACTION_FIRE_SETTING))

        // No broad storage permissions beyond the AUTO-09 read-only media baseline.
        val uses = Regex("""<uses-permission\s+android:name="([^"]+)""")
            .findAll(text).map { it.groupValues[1] }.toSet()
        assertTrue(uses.containsAll(setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        )))
        assertFalse(uses.any { it.contains("WRITE_EXTERNAL_STORAGE") || it.contains("MANAGE_EXTERNAL_STORAGE") })
        // Legacy read permission is bounded to API <= 32; API 33+ uses granular media permissions.
        assertTrue(
            Regex("""<uses-permission\s+android:name="android\.permission\.READ_EXTERNAL_STORAGE"\s+android:maxSdkVersion="32"\s*/>""")
                .containsMatchIn(text),
        )
    }

    // ---- v0.7 consolidated review fixes --------------------------------

    @Test
    fun receiverResultFinisherDeliversAndFinishesExactlyOnceSafely() {
        val calls = mutableListOf<String>()
        val throwingSink = object : AutomationResultSink {
            override fun setResult(resultCode: Int, resultData: String?) {
                calls += "set:$resultCode:$resultData"
                throw IllegalStateException("result setter failed")
            }

            override fun finish() {
                calls += "finish"
                throw IllegalStateException("finish failed")
            }
        }
        val finisher = AutomationResultFinisher(throwingSink)
        finisher.deliver(1, "first")
        finisher.deliver(2, "second")
        finisher.finish()
        finisher.finish()
        finisher.deliver(3, "after")
        assertEquals(listOf("set:1:first", "finish"), calls)
        assertTrue(finisher.delivered)
        assertTrue(finisher.finished)

        val nullFinisher = AutomationResultFinisher(null)
        nullFinisher.deliver(1, "x")
        nullFinisher.finish()
        assertTrue(nullFinisher.finished)

        // Finish before deliver suppresses late delivery.
        val lateCalls = mutableListOf<String>()
        val late = AutomationResultFinisher(object : AutomationResultSink {
            override fun setResult(resultCode: Int, resultData: String?) {
                lateCalls += "set"
            }

            override fun finish() {
                lateCalls += "finish"
            }
        })
        late.finish()
        late.deliver(1, "late")
        assertEquals(listOf("finish"), lateCalls)
    }

    @Test
    fun schedulerAutomationUsesIndependentPerRequestWorkAndKeepsDistinctInputs() {
        // Each accepted request gets its own unique KEEP work name: no
        // APPEND_OR_REPLACE dependency chain means an earlier failure/cancel
        // can never drop a queued automation request.
        assertEquals("KEEP", SyncScheduler.AUTOMATION_WORK_POLICY.name)
        val nameA = SyncScheduler.automationWorkName("token-a")
        val nameB = SyncScheduler.automationWorkName("token-b")
        assertTrue(nameA.startsWith(SyncScheduler.AUTOMATION_WORK_NAME))
        assertFalse(nameA == nameB)
        assertEquals(SyncScheduler.AUTOMATION_WORK_NAME + "-fixed", SyncScheduler.automationWorkName("fixed"))
        val tokens = (1..50).map { SyncScheduler.newAutomationToken() }.toSet()
        assertEquals("tokens must be unique per request", 50, tokens.size)

        val first = SyncScheduler.automationInputValues("r-1", false)
        val second = SyncScheduler.automationInputValues("r-2", false)
        val bypass = SyncScheduler.automationInputValues("r-1", true)
        assertEquals("r-1", first[SyncWorker.KEY_RULE_ID])
        assertEquals("r-2", second[SyncWorker.KEY_RULE_ID])
        assertEquals(true, bypass[SyncWorker.KEY_BYPASS_CONDITIONS])
        assertEquals(false, first[SyncWorker.KEY_BYPASS_CONDITIONS])
        assertTrue(first[SyncWorker.KEY_AUTOMATION] == true)
        assertEquals("", SyncScheduler.automationInputValues(null, false)[SyncWorker.KEY_RULE_ID])
        // Automation retries busy with a short linear backoff.
        assertTrue(SyncScheduler.AUTOMATION_BACKOFF_SECONDS in 10L..30L)
        assertTrue(SyncScheduler.AUTOMATION_ENQUEUE_TIMEOUT_MS in 1_000L..10_000L)
    }

    @Test
    fun automationDispatchOnlyAuditsTriggeredAfterAcceptedEnqueue() {
        val failedRule = AutomationDispatcher.syncDispatchResult(
            enqueueAccepted = false,
            bypassConditions = false,
            syncAll = false,
        )
        assertEquals(AuditOutcome.FAILED, failedRule.outcome)
        assertEquals(AutomationDispatcher.ENQUEUE_FAILED_DETAIL, failedRule.detail)
        val failedAll = AutomationDispatcher.syncDispatchResult(
            enqueueAccepted = false,
            bypassConditions = true,
            syncAll = true,
        )
        assertEquals(AuditOutcome.FAILED, failedAll.outcome)
        assertTrue(failedAll.detail!!.contains("Could not enqueue"))

        val triggeredRule = AutomationDispatcher.syncDispatchResult(
            enqueueAccepted = true,
            bypassConditions = false,
            syncAll = false,
        )
        assertEquals(AuditOutcome.TRIGGERED, triggeredRule.outcome)
        assertTrue(triggeredRule.detail!!.contains("conditions will be evaluated"))
        val triggeredBypass = AutomationDispatcher.syncDispatchResult(
            enqueueAccepted = true,
            bypassConditions = true,
            syncAll = true,
        )
        assertEquals(AuditOutcome.TRIGGERED, triggeredBypass.outcome)
        assertTrue(triggeredBypass.detail!!.contains("Sync all requested"))
        assertTrue(triggeredBypass.detail!!.contains("bypassed"))
    }

    @Test
    fun pluginApprovalsCanonicalHashBoundsAndPrune() {
        val syncAll = PluginRequest.SyncAll(false)
        val hash = AutomationPluginApprovals.approvedBundleHash(syncAll)
        assertEquals(64, hash.length)
        assertEquals(hash, PluginBundleCodec.approvedBundleHash(syncAll))
        assertTrue(AutomationPluginApprovals.isValidHash(hash))
        assertEquals(hash, AutomationPluginApprovals.approvedBundleHash(PluginRequest.SyncAll(false)))
        assertFalse(AutomationPluginApprovals.isValidHash(hash.uppercase()))
        assertFalse(AutomationPluginApprovals.isValidHash("abc"))
        assertFalse(
            "bypass must produce a different approval hash",
            hash == AutomationPluginApprovals.approvedBundleHash(PluginRequest.SyncAll(true)),
        )
        assertFalse(
            "rule id must be part of the canonical hash",
            AutomationPluginApprovals.approvedBundleHash(PluginRequest.SyncRule("r-1")) ==
                AutomationPluginApprovals.approvedBundleHash(PluginRequest.SyncRule("r-2")),
        )
        val approved = AutomationPluginApprovals.approve(emptyList(), syncAll)
        assertEquals(listOf(hash), approved)
        assertTrue(AutomationPluginApprovals.isApproved(approved, syncAll))
        assertFalse(AutomationPluginApprovals.isApproved(approved, PluginRequest.SyncAll(true)))
        // Duplicate approve replaces/moves to the end without growing.
        val duplicate = AutomationPluginApprovals.approve(approved, syncAll)
        assertEquals(listOf(hash), duplicate)
        // Bounded: 60 distinct requests keep only the newest 50 in order.
        var hashes = emptyList<String>()
        for (i in 0 until 60) {
            hashes = AutomationPluginApprovals.approve(hashes, PluginRequest.SyncRule("r-$i"))
        }
        assertEquals(AutomationPluginApprovals.MAX_APPROVALS, hashes.size)
        assertTrue(AutomationPluginApprovals.isApproved(hashes, PluginRequest.SyncRule("r-59")))
        assertFalse(AutomationPluginApprovals.isApproved(hashes, PluginRequest.SyncRule("r-0")))
        // Invalid entries are pruned and codec round-trips valid hashes.
        val encoded = AutomationPluginApprovals.encodeHashes(
            listOf("bad", "G".repeat(64), hash, hash, " " + hash + " "),
        )
        assertEquals(listOf(hash), AutomationPluginApprovals.decodeHashes(encoded))
        assertTrue(AutomationPluginApprovals.decodeHashes(null).isEmpty())
        assertTrue(AutomationPluginApprovals.prune(listOf(hash, hash), maxEntries = 0).isEmpty())
        // Unapproved request decision stays secret-free.
        val denied = AutomationPluginPolicy.evaluateFire(
            true,
            PluginDecodeResult.Success(PluginRequest.SyncRule("r-1")),
            emptySet(),
        ) as PluginFireDecision.Denied
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertFalse(denied.detail.contains("r-1"))
    }

    @Test
    fun callerIdentityPre34UsesPermissionVerifiedNeverOwnPackage() {
        var factsQueried = false
        val pre34 = AutomationCallerPolicy.resolveReceiverIdentity(
            sentFromUid = -1,
            permissionEnforced = true,
        ) {
            factsQueried = true
            error("must not query UID on pre-34 fallback")
        }
        assertFalse(factsQueried)
        assertEquals(AutomationSecurity.PERMISSION_VERIFIED_PACKAGE, pre34.packageName)
        assertEquals(-1, pre34.uid)
        assertFalse(pre34.isSameApp)
        assertTrue(pre34.permissionVerified)
        assertFalse(pre34.callerResolved)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(pre34))
        val audit = AutomationSecurity.auditRecord(
            timestampEpochMs = 1L,
            caller = pre34,
            action = AutomationAction.SYNC_RULE,
            outcome = AuditOutcome.TRIGGERED,
        )
        assertEquals("permission-verified", audit.callerPackage)

        val pre34NoPermission = AutomationCallerPolicy.resolveReceiverIdentity(
            sentFromUid = -1,
            permissionEnforced = false,
        ) { error("must not query UID") }
        assertEquals(AutomationSecurity.UNKNOWN_PACKAGE, pre34NoPermission.packageName)
        assertFalse(pre34NoPermission.isSameApp)
        assertFalse(pre34NoPermission.permissionVerified)
        assertEquals(AutomationAuthorization.Denied, AutomationSecurity.authorize(pre34NoPermission))

        // Even if facts try to claim the own package on an unresolved UID, it
        // must not become a same-app identity.
        val spoofedUnresolved = AutomationCallerPolicy.resolve(
            CallerFacts(
                uid = -1,
                packageNames = listOf("com.webdavsync"),
                permissionGranted = true,
                ownUid = 10100,
                ownPackage = "com.webdavsync",
                permissionVerified = true,
            ),
        )
        assertEquals("permission-verified", spoofedUnresolved.packageName)
        assertFalse(spoofedUnresolved.isSameApp)
        assertTrue(spoofedUnresolved.permissionVerified)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(spoofedUnresolved))
        val spoofedNoEvidence = AutomationCallerPolicy.resolve(
            CallerFacts(
                uid = -1,
                packageNames = listOf("com.webdavsync"),
                permissionGranted = true,
                ownUid = 10100,
                ownPackage = "com.webdavsync",
                permissionVerified = false,
            ),
        )
        assertEquals(AutomationSecurity.UNKNOWN_PACKAGE, spoofedNoEvidence.packageName)
        assertEquals(AutomationAuthorization.Denied, AutomationSecurity.authorize(spoofedNoEvidence))
        // Unresolved identities may not claim isSameApp to gain authorization.
        assertEquals(
            AutomationAuthorization.Denied,
            AutomationSecurity.authorize(
                CallerIdentity(
                    packageName = "com.webdavsync",
                    uid = -1,
                    isSameApp = true,
                    permissionVerified = true,
                    callerResolved = false,
                ),
            ),
        )

        // API 34+ resolved third-party caller keeps its own package and is
        // authorized only through permission/privileged evidence.
        val post34Other = AutomationCallerPolicy.resolveReceiverIdentity(
            sentFromUid = 10300,
            permissionEnforced = true,
        ) {
            CallerFacts(
                uid = 10300,
                packageNames = listOf("com.example.other"),
                permissionGranted = false,
                ownUid = 10100,
                ownPackage = "com.webdavsync",
            )
        }
        assertEquals("com.example.other", post34Other.packageName)
        assertFalse(post34Other.isSameApp)
        assertTrue(post34Other.callerResolved)
        assertFalse(post34Other.permissionVerified)
        assertEquals(AutomationAuthorization.Denied, AutomationSecurity.authorize(post34Other))
        val post34Own = AutomationCallerPolicy.resolveReceiverIdentity(
            sentFromUid = 10100,
            permissionEnforced = true,
        ) {
            CallerFacts(
                uid = 10100,
                packageNames = listOf("com.webdavsync"),
                permissionGranted = true,
                ownUid = 10100,
                ownPackage = "com.webdavsync",
            )
        }
        assertTrue(post34Own.isSameApp)
        assertEquals("com.webdavsync", post34Own.packageName)
        assertEquals(AutomationAuthorization.Allowed, AutomationSecurity.authorize(post34Own))
    }

    @Test
    fun auditRateLimiterCapsCooldownPerKeyAndBoundsState() {
        var now = 1_000L
        val limiter = AuditRateLimiter(cooldownMs = 60_000L, maxKeys = 2, clock = { now })
        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"))
        now += 59_999L
        assertFalse(limiter.tryAcquire("a"))
        now += 1L
        assertTrue(limiter.tryAcquire("a", now))
        // Inserting a third key evicts the eldest key, allowing it again.
        assertTrue(limiter.tryAcquire("c", now))
        assertTrue(limiter.tryAcquire("b", now))
        assertTrue(limiter.tryAcquire("d", now))
        // Single key spam: one audit per interval.
        val single = AuditRateLimiter(cooldownMs = 1_000L, maxKeys = 8, clock = { now })
        var accepted = 0
        repeat(20) { single.tryAcquire("k", now).let { if (it) accepted++ } }
        assertEquals(1, accepted)
        assertTrue(single.tryAcquire("k", now + 1_000L))
        single.reset()
        assertTrue(single.tryAcquire("k", now))
        assertEquals(60_000L, AuditRateLimiter.PLUGIN_FIRE_DENIED_COOLDOWN_MS)
    }

    @Test
    fun pluginEditorGateFailsClosedAndBypassRequiresFreshConfirmation() {
        assertFalse(
            AutomationPluginGate.editorVisible(
                AutomationPluginGate.phaseFor(
                    settingsLoaded = false,
                    appLockEnabled = true,
                    deviceSecure = true,
                    alreadyUnlocked = false,
                ),
            ),
        )
        assertEquals(
            AutomationPluginGate.Phase.UNLOCKED,
            AutomationPluginGate.phaseFor(true, appLockEnabled = false, deviceSecure = false, alreadyUnlocked = false),
        )
        assertEquals(
            AutomationPluginGate.Phase.NEED_UNLOCK,
            AutomationPluginGate.phaseFor(true, appLockEnabled = true, deviceSecure = true, alreadyUnlocked = false),
        )
        // Gate session is ViewModel-held (rotation survives, process death
        // resets): fresh sessions and auth failures stay locked.
        val freshSession = PluginGateSession()
        assertFalse(freshSession.alreadyUnlocked)
        assertFalse(freshSession.authFailed)
        val unlockedSession = freshSession.afterAuthResult(true)
        assertTrue(unlockedSession.alreadyUnlocked)
        assertFalse(unlockedSession.authFailed)
        val failedSession = freshSession.afterAuthResult(false)
        assertTrue(failedSession.authFailed)
        assertFalse(failedSession.alreadyUnlocked)
        val launchFailure = freshSession.afterLaunchFailure()
        assertTrue(launchFailure.authFailed)
        assertEquals(
            AutomationPluginGate.Phase.NEED_UNLOCK,
            AutomationPluginGate.phaseFor(
                settingsLoaded = true,
                appLockEnabled = true,
                deviceSecure = true,
                alreadyUnlocked = PluginGateSession().alreadyUnlocked,
            ),
        )
        val lockedInsecure = AutomationPluginGate.phaseFor(
            true,
            appLockEnabled = true,
            deviceSecure = false,
            alreadyUnlocked = false,
        )
        assertEquals(AutomationPluginGate.Phase.LOCKED, lockedInsecure)
        assertFalse(AutomationPluginGate.editorVisible(lockedInsecure))
        assertTrue(
            AutomationPluginGate.lockedMessage(lockedInsecure, deviceSecure = false, authFailed = false)!!
                .contains("screen lock"),
        )
        assertEquals(
            AutomationPluginGate.Phase.UNLOCKED,
            AutomationPluginGate.phaseFor(true, appLockEnabled = true, deviceSecure = true, alreadyUnlocked = true),
        )
        assertEquals(AutomationPluginGate.Phase.LOCKED, AutomationPluginGate.onAuthResult(false))
        assertEquals(AutomationPluginGate.Phase.UNLOCKED, AutomationPluginGate.onAuthResult(true))
        assertTrue(
            AutomationPluginGate.lockedMessage(
                AutomationPluginGate.Phase.NEED_UNLOCK,
                deviceSecure = true,
                authFailed = true,
            )!!.contains("locked"),
        )

        val pending = AutomationPluginBypassPolicy.initial(PluginRequest.SyncAll(true))
        assertFalse("incoming bypass must not pre-enable", pending.bypass)
        assertTrue("incoming bypass requires fresh confirmation", pending.requiresFreshConfirmation)
        assertFalse("Save stays disabled until confirmation", pending.canSave)
        val confirmed = AutomationPluginBypassPolicy.confirmed()
        assertTrue(confirmed.bypass)
        assertFalse(confirmed.requiresFreshConfirmation)
        assertTrue(confirmed.canSave)
        val declined = AutomationPluginBypassPolicy.declined()
        assertFalse(declined.bypass)
        assertFalse(declined.requiresFreshConfirmation)
        assertTrue(declined.canSave)
        val safe = AutomationPluginBypassPolicy.initial(PluginRequest.SyncRule("r-1", false))
        assertFalse(safe.bypass)
        assertFalse(safe.requiresFreshConfirmation)
        assertTrue(safe.canSave)
        val none = AutomationPluginBypassPolicy.initial(null)
        assertFalse(none.bypass)
        assertFalse(none.requiresFreshConfirmation)
        assertFalse(AutomationPluginBypassPolicy.disabled().bypass)
    }

    @Test
    fun deepLinkSaveableStatePreservesPendingConfirmationAndDirtyPrompt() {
        val validEvent = com.webdavsync.automation.AutomationDeepLinkEvent(
            7L,
            DeepLinkIntentResult.Valid(DeepLink.SyncRule("r-1", true)),
        )
        val encodedValid = AutomationUi.encodeDeepLinkEvent(validEvent)
        assertNotNull(encodedValid)
        assertEquals(validEvent, AutomationUi.decodeDeepLinkEvent(7L, encodedValid))
        assertNull(AutomationUi.decodeDeepLinkEvent(0L, encodedValid))
        assertNull(AutomationUi.decodeDeepLinkEvent(7L, null))
        assertNull(AutomationUi.decodeDeepLinkEvent(7L, "not-a-route"))
        assertNull(AutomationUi.encodeDeepLinkEvent(null))
        assertNull(
            AutomationUi.encodeDeepLinkEvent(
                com.webdavsync.automation.AutomationDeepLinkEvent(1L, DeepLinkIntentResult.None),
            ),
        )
        val invalidEvent = com.webdavsync.automation.AutomationDeepLinkEvent(
            8L,
            DeepLinkIntentResult.Invalid(DeepLinkErrorCode.TRAVERSAL_NOT_ALLOWED),
        )
        val encodedInvalid = AutomationUi.encodeDeepLinkEvent(invalidEvent)
        assertEquals(invalidEvent, AutomationUi.decodeDeepLinkEvent(8L, encodedInvalid))
        assertNull(AutomationUi.decodeDeepLinkEvent(8L, "invalid:NOT_A_CODE"))

        val pending = AutomationUi.pendingSyncConfirmation(DeepLink.SyncRule("r-1", true), "Photos")
        val restored = AutomationUi.pendingSyncConfirmationFromRoute(pending.route(), "Photos")
        assertEquals(pending, restored)
        assertEquals(
            AutomationUi.syncConfirmation("Photos", DeepLink.SyncRule("r-1", true)),
            restored!!.toModel(),
        )
        assertNull(AutomationUi.pendingSyncConfirmationFromRoute(null, "Photos"))
        assertNull(AutomationUi.pendingSyncConfirmationFromRoute("webdavsync://rule/r-1", "Photos"))
        assertNull(AutomationUi.pendingSyncConfirmationFromRoute("bad", "Photos"))

        val dirty = AutomationUi.ruleOpenDecision(ruleExists = true, dirtyFormOpen = true)
        assertTrue(dirty.consume)
        assertTrue(dirty.promptDiscard)
        assertFalse(dirty.openInspector)
        val clean = AutomationUi.ruleOpenDecision(ruleExists = true, dirtyFormOpen = false)
        assertTrue(clean.consume)
        assertFalse(clean.promptDiscard)
        assertTrue(clean.openInspector)
        val missing = AutomationUi.ruleOpenDecision(ruleExists = false, dirtyFormOpen = true)
        assertTrue(missing.consume)
        assertFalse(missing.promptDiscard)
        assertFalse(missing.openInspector)

        // Rotation/recreation: editingId is restored before FolderForm emits
        // its dirty state; the open-rule event must be deferred, not consumed
        // as if the form were clean.
        val uninitializedClean = AutomationUi.ruleOpenDecision(
            ruleExists = true,
            dirtyFormOpen = false,
            formOpen = true,
            formDirtyKnown = false,
        )
        assertFalse(uninitializedClean.consume)
        assertFalse(uninitializedClean.promptDiscard)
        assertFalse(uninitializedClean.openInspector)
        val uninitializedDirty = AutomationUi.ruleOpenDecision(
            ruleExists = true,
            dirtyFormOpen = true,
            formOpen = true,
            formDirtyKnown = false,
        )
        assertFalse(uninitializedDirty.consume)
        assertFalse(uninitializedDirty.promptDiscard)
        assertTrue(AutomationUi.ruleOpenDecision(
            ruleExists = true,
            dirtyFormOpen = true,
            formOpen = true,
            formDirtyKnown = true,
        ).let { it.consume && it.promptDiscard && !it.openInspector })
        // Deep-link caveat documented and approval clearing policy is explicit.
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("saved instance state"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("process"))
        assertTrue(AutomationUi.SETTINGS_SECURITY_HELP.contains("clears saved plugin approvals"))
    }

    @Test
    fun pluginQueryFastPathReturnsBoundedNoticeWithoutUi() {
        val request = PluginRequest.SyncRule("r-1", true)
        val validRaw: Map<*, *> = PluginBundleCodec.encodeBundle(request)
        val response = PluginQueryResponder.respond(validRaw)
        assertTrue(response.configured)
        assertEquals(PluginNoticeBuilder.blurb(request), response.blurb)
        assertEquals(PluginNoticeBuilder.build(request).description, response.description)
        assertTrue(response.blurb.length <= AutomationPlugin.MAX_BLURB_CHARS)
        assertTrue(response.description.length <= AutomationPlugin.MAX_DESCRIPTION_CHARS)

        val empty = PluginQueryResponder.respond(null)
        assertFalse(empty.configured)
        assertEquals(PluginQueryResponder.FALLBACK_BLURB, empty.blurb)
        assertTrue(empty.description.isNotBlank())
        val malformed = PluginQueryResponder.respond(mapOf("password" to "secret"))
        assertFalse(malformed.configured)
        assertFalse(malformed.description.contains("secret"))
        val tooMany = PluginQueryResponder.respond(
            (1..(AutomationPlugin.MAX_BUNDLE_ENTRIES + 2)).associate { "k$it" to "v" },
        )
        assertFalse(tooMany.configured)
    }

    @Test
    fun pluginApprovalsClearPolicyCoversDisableAndImport() {
        assertTrue(AutomationPluginApprovals.shouldClearOnDisable(previousEnabled = true, newEnabled = false))
        assertFalse(AutomationPluginApprovals.shouldClearOnDisable(previousEnabled = true, newEnabled = true))
        assertFalse(AutomationPluginApprovals.shouldClearOnDisable(previousEnabled = false, newEnabled = false))
        assertFalse(AutomationPluginApprovals.shouldClearOnDisable(previousEnabled = false, newEnabled = true))
    }

    @Test
    fun boundedKeysIterationStopsAtLimitWithoutMaterializingAll() {
        assertFalse(BoundedKeys.exceedsLimit(size = 8, limit = 8))
        assertTrue(BoundedKeys.exceedsLimit(size = 9, limit = 8))
        assertTrue(BoundedKeys.exceedsLimit(size = 1, limit = 0))
        val marker = BoundedKeys.overflowMarker(8)
        assertEquals(9, marker.size)
        assertTrue(marker.values.all { it == null })
        assertEquals(1, BoundedKeys.overflowMarker(0).size)
        assertEquals(1, BoundedKeys.overflowMarker(-5).size)
        var nextCalls = 0
        val iterator = object : Iterator<Int> {
            var current = 0
            override fun hasNext(): Boolean = current < 10_000
            override fun next(): Int {
                nextCalls++
                return current++
            }
        }
        val taken = BoundedKeys.take(iterator, 9)
        assertEquals(9, taken.size)
        assertEquals(9, nextCalls)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8), taken)
        assertTrue(BoundedKeys.take((1..1000).toSet(), 0).isEmpty())
        assertTrue(BoundedKeys.take((1..1000).toSet(), -3).isEmpty())
        assertEquals(9, BoundedKeys.take((1..1000).toSet(), 9).size)
        assertTrue(AutomationDispatcher.OPEN_RULE_REQUESTED_DETAIL.contains("best-effort"))
        assertFalse(AutomationDispatcher.OPEN_RULE_REQUESTED_DETAIL.contains("Opened rule"))
        assertTrue(AutomationDispatcher.OPEN_RULE_FAILED_DETAIL.isNotBlank())
    }

}
