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
import com.webdavsync.automation.AutomationPluginPolicy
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
import com.webdavsync.automation.PluginRequest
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

        val allowed = AutomationPluginPolicy.evaluateFire(true, validDecode)
        assertTrue(allowed is PluginFireDecision.Allowed)
        val request = (allowed as PluginFireDecision.Allowed).request
        assertEquals(PluginAction.SYNC_ALL, request.action)
        assertEquals(AutomationRequest.SyncAll(false), request.toAutomationRequest())
        assertFalse(request.respectsConditions.not())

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

        // No dangerous permissions were added beyond the existing baseline.
        val uses = Regex("""<uses-permission\s+android:name="([^"]+)""")
            .findAll(text).map { it.groupValues[1] }.toSet()
        assertTrue(uses.containsAll(setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
        )))
        assertFalse(uses.any { it.contains("WRITE_EXTERNAL_STORAGE") || it.contains("READ_EXTERNAL_STORAGE") || it.contains("MANAGE_EXTERNAL_STORAGE") })
    }
}
