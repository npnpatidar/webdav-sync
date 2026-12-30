package com.webdavsync

import com.webdavsync.automation.AutomationPlugin
import com.webdavsync.automation.AutomationRequest
import com.webdavsync.automation.DeepLink
import com.webdavsync.automation.DeepLinkAccessPolicy
import com.webdavsync.automation.DeepLinkBuilder
import com.webdavsync.automation.DeepLinkErrorCode
import com.webdavsync.automation.DeepLinkParseResult
import com.webdavsync.automation.DeepLinkParser
import com.webdavsync.automation.PluginAction
import com.webdavsync.automation.PluginBundleCodec
import com.webdavsync.automation.PluginDecodeResult
import com.webdavsync.automation.PluginErrorCode
import com.webdavsync.automation.PluginNoticeBuilder
import com.webdavsync.automation.PluginRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class AutomationLinksAndPluginTest {

    private val validRuleId = "r-1"
    private val secret = "super-secret-token-123"

    private fun parseLink(uri: String): DeepLinkParseResult = DeepLinkParser.parse(uri)

    private fun linkError(uri: String): DeepLinkErrorCode {
        val result = parseLink(uri)
        assertTrue("expected Invalid for '$uri' but was $result", result is DeepLinkParseResult.Invalid)
        val invalid = result as DeepLinkParseResult.Invalid
        assertEquals(invalid.code.message, invalid.message)
        assertFalse(invalid.message.contains(secret))
        assertFalse(invalid.message.contains("hunter2"))
        assertFalse(invalid.message.contains("r-secret"))
        return invalid.code
    }

    private fun link(uri: String): DeepLink {
        val result = parseLink(uri)
        assertTrue("expected Success for '$uri' but was $result", result is DeepLinkParseResult.Success)
        return (result as DeepLinkParseResult.Success).link
    }

    private fun assertLinkError(uri: String, code: DeepLinkErrorCode) {
        assertEquals("uri=$uri", code, linkError(uri))
    }

    @Test
    fun canonicalDeepLinksBuildAndRoundTrip() {
        assertEquals("webdavsync://settings", DeepLinkBuilder.settings())
        assertEquals("webdavsync://logs", DeepLinkBuilder.logs())
        assertEquals("webdavsync://transfer", DeepLinkBuilder.transfer())
        assertEquals("webdavsync://rule/r-1", DeepLinkBuilder.rule(validRuleId))
        assertEquals(
            "webdavsync://rule/r-1/sync?action=sync&bypassConditions=false",
            DeepLinkBuilder.ruleSync(validRuleId),
        )
        assertEquals(
            "webdavsync://rule/r-1/sync?action=sync&bypassConditions=true",
            DeepLinkBuilder.ruleSync(validRuleId, bypassConditions = true),
        )

        val all = listOf(
            DeepLink.Settings,
            DeepLink.Logs,
            DeepLink.Transfer,
            DeepLink.Rule(validRuleId),
            DeepLink.SyncRule(validRuleId, bypassConditions = false),
            DeepLink.SyncRule(UUID.randomUUID().toString(), bypassConditions = true),
        )
        for (expected in all) {
            val built = DeepLinkBuilder.build(expected)
            assertEquals(expected, link(built))
        }
        assertEquals(DeepLink.Settings, link("WEBDAVSYNC://settings"))
        assertEquals(DeepLink.Settings, link("webdavsync://SETTINGS"))
        assertEquals(DeepLink.SyncRule("r-1", true), link("webdavsync://rule/r-1/sync?action=sync&bypassConditions=true"))
        assertEquals(DeepLink.Rule("rule_1.a-b~9"), link("webdavsync://rule/rule_1.a-b~9"))
    }

    @Test
    fun deepLinkSyncQueryDefaultsSafeAndAcceptsAllowedVariants() {
        assertEquals(DeepLink.SyncRule(validRuleId, false), link("webdavsync://rule/r-1/sync"))
        assertEquals(DeepLink.SyncRule(validRuleId, false), link("webdavsync://rule/r-1/sync?action=sync"))
        assertEquals(DeepLink.SyncRule(validRuleId, false), link("webdavsync://rule/r-1/sync?bypassConditions=false"))
        assertEquals(DeepLink.SyncRule(validRuleId, false), link("webdavsync://rule/r-1/sync?bypassConditions=0"))
        assertEquals(DeepLink.SyncRule(validRuleId, true), link("webdavsync://rule/r-1/sync?bypassConditions=true"))
        assertEquals(DeepLink.SyncRule(validRuleId, true), link("webdavsync://rule/r-1/sync?bypassConditions=1"))
        assertEquals(
            DeepLink.SyncRule(validRuleId, true),
            link("webdavsync://rule/r-1/sync?bypassConditions=true&action=sync"),
        )
        // Percent-encoded query keys/values and unreserved rule id characters.
        assertEquals(
            DeepLink.SyncRule(validRuleId, true),
            link("webdavsync://rule/%72-1/sync?%61ction=%73ync&bypassConditions=%74rue"),
        )
        assertEquals(
            DeepLink.SyncRule(validRuleId, false),
            link("webdavsync://rule/r-1/sync?bypassConditions=%30"),
        )
        // Duplicate detection happens after percent decoding.
        assertLinkError(
            "webdavsync://rule/r-1/sync?action=sync&%61ction=sync",
            DeepLinkErrorCode.DUPLICATE_QUERY_KEY,
        )
        assertLinkError(
            "webdavsync://rule/r-1/sync?action=sync&action=sync",
            DeepLinkErrorCode.DUPLICATE_QUERY_KEY,
        )
    }

    @Test
    fun deepLinkBypassIsOnlyARequestAndRequiresUserConfirmation() {
        val bypass = link("webdavsync://rule/r-1/sync?action=sync&bypassConditions=true") as DeepLink.SyncRule
        assertTrue(bypass.bypassConditions)
        assertTrue(bypass.requestsSync)
        assertTrue(bypass.bypassConditionsRequested)
        assertTrue(bypass.requiresUserConfirmation)
        assertTrue(DeepLinkAccessPolicy.bypassConditionsRequested(bypass))
        assertTrue(DeepLinkAccessPolicy.requiresUserConfirmation(bypass))
        assertFalse(DeepLinkAccessPolicy.allowsUnconfirmedSync(bypass))

        val safeSync = link("webdavsync://rule/r-1/sync?bypassConditions=false") as DeepLink.SyncRule
        assertFalse(safeSync.bypassConditions)
        assertTrue(safeSync.requestsSync)
        assertFalse(safeSync.bypassConditionsRequested)
        assertTrue(safeSync.requiresUserConfirmation)
        assertFalse(DeepLinkAccessPolicy.bypassConditionsRequested(safeSync))
        assertTrue(DeepLinkAccessPolicy.requiresUserConfirmation(safeSync))
        assertFalse(DeepLinkAccessPolicy.allowsUnconfirmedSync(safeSync))

        for (nav in listOf(
            link("webdavsync://settings"),
            link("webdavsync://logs"),
            link("webdavsync://transfer"),
            link("webdavsync://rule/r-1"),
        )) {
            assertFalse(nav.requestsSync)
            assertFalse(nav.bypassConditionsRequested)
            assertFalse(nav.requiresUserConfirmation)
            assertFalse(DeepLinkAccessPolicy.bypassConditionsRequested(nav))
            assertFalse(DeepLinkAccessPolicy.requiresUserConfirmation(nav))
            assertFalse(DeepLinkAccessPolicy.allowsUnconfirmedSync(nav))
        }
        // Even a link built in-app is still only a request.
        val built = link(DeepLinkBuilder.ruleSync(validRuleId, bypassConditions = true)) as DeepLink.SyncRule
        assertTrue(built.bypassConditionsRequested)
        assertTrue(built.requiresUserConfirmation)
        assertFalse(DeepLinkAccessPolicy.allowsUnconfirmedSync(built))
    }

    @Test
    fun deepLinkLengthLimitBoundaryIsExclusive() {
        val prefix = "webdavsync://rule/"
        val atLimit = prefix + "a".repeat(DeepLinkParser.MAX_LINK_CHARS - prefix.length)
        assertEquals(DeepLinkParser.MAX_LINK_CHARS, atLimit.length)
        // Exact limit reaches content validation (not TOO_LONG); one over is rejected.
        val result = parseLink(atLimit)
        assertTrue(result is DeepLinkParseResult.Invalid)
        assertEquals(DeepLinkErrorCode.INVALID_RULE_ID, (result as DeepLinkParseResult.Invalid).code)
        assertLinkError(atLimit + "a", DeepLinkErrorCode.TOO_LONG)
    }

    @Test
    fun deepLinkRejectsMalformedSchemesRoutesAndLengths() {
        assertLinkError("", DeepLinkErrorCode.EMPTY)
        assertLinkError("   ", DeepLinkErrorCode.EMPTY)
        assertLinkError("x".repeat(DeepLinkParser.MAX_LINK_CHARS + 1), DeepLinkErrorCode.TOO_LONG)
        assertLinkError("https://example.com/settings", DeepLinkErrorCode.UNSUPPORTED_SCHEME)
        assertLinkError("http://webdavsync/settings", DeepLinkErrorCode.UNSUPPORTED_SCHEME)
        assertLinkError("webdavsync:/settings", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync:settings", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync:///settings", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://settings/", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://settings//", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://settings/extra", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://logs/extra", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://transfer/extra", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://unknown", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://rule", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://rule/r-1/extra", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://rule/r-1/sync/extra", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        assertLinkError("webdavsync://rule/r-1/sync/", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://settings#frag", DeepLinkErrorCode.FRAGMENT_NOT_ALLOWED)
        assertLinkError("webdavsync://rule/r-1#frag", DeepLinkErrorCode.FRAGMENT_NOT_ALLOWED)
        assertLinkError("webdavsync://user@settings", DeepLinkErrorCode.USERINFO_NOT_ALLOWED)
        assertLinkError("webdavsync://user:pass@rule/r-1", DeepLinkErrorCode.USERINFO_NOT_ALLOWED)
        assertLinkError("webdavsync://settings?x=1", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1?action=sync", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://logs?x=1", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://transfer?x=1", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync/", DeepLinkErrorCode.MALFORMED)
        assertLinkError("webdavsync://rule/r-1/sync?action=sync#frag", DeepLinkErrorCode.FRAGMENT_NOT_ALLOWED)
        // Raw invalid characters: spaces, controls, non-ASCII, backslashes.
        assertLinkError(" webdavsync://settings", DeepLinkErrorCode.INVALID_CHARACTER)
        assertLinkError("webdavsync://settings ", DeepLinkErrorCode.INVALID_CHARACTER)
        assertLinkError("webdavsync://set\ttings", DeepLinkErrorCode.INVALID_CHARACTER)
        assertLinkError("webdavsync://rule/r-1\n", DeepLinkErrorCode.INVALID_CHARACTER)
        assertLinkError("webdavsync://rule/régle", DeepLinkErrorCode.INVALID_CHARACTER)
        assertLinkError("webdavsync://rule/r-1\\x", DeepLinkErrorCode.INVALID_CHARACTER)
    }

    @Test
    fun deepLinkRejectsTraversalEncodedSlashesAndDestructiveRoutes() {
        for (uri in listOf(
            "webdavsync://rule/..",
            "webdavsync://rule/.",
            "webdavsync://rule/%2e%2e",
            "webdavsync://rule/%2E%2E",
            "webdavsync://rule/.%2e",
            "webdavsync://rule/%2e.",
            "webdavsync://rule/a%2Fb",
            "webdavsync://rule/a%2fb",
            "webdavsync://rule/a%5Cb",
            "webdavsync://rule/a%5cb",
        )) {
            assertLinkError(uri, DeepLinkErrorCode.TRAVERSAL_NOT_ALLOWED)
        }
        for (uri in listOf(
            "webdavsync://rule/.hidden",
            "webdavsync://rule/-r1",
            "webdavsync://rule/r%20one",
            "webdavsync://rule/r%3Aone",
            "webdavsync://rule/r%40one",
            "webdavsync://rule/r%C3%A9gle",
            "webdavsync://rule/${"a".repeat(129)}",
        )) {
            assertLinkError(uri, DeepLinkErrorCode.INVALID_RULE_ID)
        }
        for (uri in listOf(
            "webdavsync://rule/r-1/sync?action=sync&url=https%3A%2F%2Fevil.example",
            "webdavsync://rule/r-1/sync?password=" + secret,
            "webdavsync://rule/r-1/sync?unknown=1",
        )) {
            assertLinkError(uri, DeepLinkErrorCode.UNSUPPORTED_QUERY_PARAMETER)
        }
        // No destructive operation route exists.
        for (route in listOf("delete", "remove", "reset", "import", "wipe")) {
            assertLinkError("webdavsync://rule/r-1/$route", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
            assertLinkError("webdavsync://$route", DeepLinkErrorCode.UNSUPPORTED_ROUTE)
            assertLinkError(
                "webdavsync://rule/r-1/sync?action=$route",
                DeepLinkErrorCode.UNSUPPORTED_ACTION,
            )
        }
    }

    @Test
    fun deepLinkValidatesQuerySyntaxBooleanAndPercentDecoding() {
        assertLinkError("webdavsync://rule/r-1/sync?", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?&", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?action=sync&", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?action=sync&&bypassConditions=true", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?bypassConditions", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?=true", DeepLinkErrorCode.INVALID_QUERY)
        assertLinkError("webdavsync://rule/r-1/sync?action=", DeepLinkErrorCode.UNSUPPORTED_ACTION)
        assertLinkError("webdavsync://rule/r-1/sync?action=delete", DeepLinkErrorCode.UNSUPPORTED_ACTION)
        assertLinkError("webdavsync://rule/r-1/sync?action=SYNC", DeepLinkErrorCode.UNSUPPORTED_ACTION)
        assertLinkError("webdavsync://rule/r-1/sync?action=sync&action=sync", DeepLinkErrorCode.DUPLICATE_QUERY_KEY)
        assertLinkError("webdavsync://rule/r-1/sync?bypassConditions=true&bypassConditions=false", DeepLinkErrorCode.DUPLICATE_QUERY_KEY)
        assertLinkError("webdavsync://rule/r-1/sync?action=sync?x=1", DeepLinkErrorCode.INVALID_QUERY)
        for (value in listOf(
            "TRUE",
            "True",
            "false%20",
            "yes",
            "on",
            "2",
            "",
            "+true",
            "null",
            secret,
        )) {
            assertLinkError(
                "webdavsync://rule/r-1/sync?bypassConditions=$value",
                DeepLinkErrorCode.INVALID_BOOLEAN,
            )
        }
        // Strict percent decoding: malformed escapes, invalid UTF-8, NUL, control.
        for (uri in listOf(
            "webdavsync://rule/r%",
            "webdavsync://rule/r%2",
            "webdavsync://rule/r%ZZ",
            "webdavsync://rule/r%C3%28",
            "webdavsync://rule/r%00x",
            "webdavsync://rule/r-1/sync?bypassConditions=%GG",
            "webdavsync://rule/r-1/sync?bypassConditions=%",
            "webdavsync://rule/r-1/sync?bypassConditions=%00",
            "webdavsync://rule/r-1/sync?bypassConditions=true%0A",
        )) {
            assertLinkError(uri, DeepLinkErrorCode.MALFORMED)
        }
        assertLinkError(
            "webdavsync://rule/r-1/sync?action=sync&bypassConditions=1&action=sync",
            DeepLinkErrorCode.DUPLICATE_QUERY_KEY,
        )
    }

    @Test
    fun deepLinkBuildersRejectInvalidRuleIds() {
        assertThrows(IllegalArgumentException::class.java) { DeepLinkBuilder.rule("") }
        assertThrows(IllegalArgumentException::class.java) { DeepLinkBuilder.rule("bad/id") }
        assertThrows(IllegalArgumentException::class.java) { DeepLinkBuilder.ruleSync("../secret") }
        assertThrows(IllegalArgumentException::class.java) { DeepLinkBuilder.ruleSync("x".repeat(129)) }
        assertThrows(IllegalArgumentException::class.java) { DeepLink.Rule("bad id") }
        assertThrows(IllegalArgumentException::class.java) { DeepLink.SyncRule("") }
    }

    @Test
    fun localePluginConstantsAreStandardStrings() {
        assertEquals("com.webdavsync.plugin.VERSION", AutomationPlugin.VERSION_KEY)
        assertEquals("com.webdavsync.plugin.ACTION", AutomationPlugin.ACTION_KEY)
        assertEquals("com.webdavsync.plugin.RULE_ID", AutomationPlugin.RULE_ID_KEY)
        assertEquals("com.webdavsync.plugin.BYPASS_CONDITIONS", AutomationPlugin.BYPASS_CONDITIONS_KEY)
        assertEquals("com.twofortyfouram.locale.intent.action.EDIT_SETTING", AutomationPlugin.ACTION_EDIT_SETTING)
        assertEquals(AutomationPlugin.ACTION_EDIT_SETTING, AutomationPlugin.ACTION_EDIT_SETTINGS)
        assertEquals("com.twofortyfouram.locale.intent.action.REQUEST_QUERY", AutomationPlugin.ACTION_REQUEST_QUERY)
        assertEquals("com.twofortyfouram.locale.intent.action.FIRE_SETTING", AutomationPlugin.ACTION_FIRE_SETTING)
        assertEquals("com.twofortyfouram.locale.intent.action.QUERY_CONDITION", AutomationPlugin.ACTION_QUERY_CONDITION)
        assertEquals("com.twofortyfouram.locale.intent.extra.BUNDLE", AutomationPlugin.EXTRA_BUNDLE)
        assertEquals("com.twofortyfouram.locale.intent.extra.STRING_BLURB", AutomationPlugin.EXTRA_STRING_BLURB)
        assertEquals("com.webdavsync.plugin.VERSION", AutomationPlugin.VERSION_KEY)
        assertTrue(AutomationPlugin.ALLOWED_BUNDLE_KEYS.containsAll(listOf(
            AutomationPlugin.VERSION_KEY,
            AutomationPlugin.ACTION_KEY,
            AutomationPlugin.RULE_ID_KEY,
            AutomationPlugin.BYPASS_CONDITIONS_KEY,
        )))
    }

    private fun pluginBundleError(bundle: Map<String, String?>): PluginErrorCode {
        val result = PluginBundleCodec.decodeBundle(bundle)
        assertTrue("expected Invalid but was $result", result is PluginDecodeResult.Invalid)
        val invalid = result as PluginDecodeResult.Invalid
        assertEquals(invalid.code.message, invalid.message)
        assertFalse(invalid.message.contains(secret))
        assertFalse(invalid.message.contains("hunter2"))
        return invalid.code
    }

    private fun pluginJsonError(json: String?): PluginErrorCode {
        val result = PluginBundleCodec.decodeJson(json)
        assertTrue("expected Invalid but was $result", result is PluginDecodeResult.Invalid)
        val invalid = result as PluginDecodeResult.Invalid
        assertEquals(invalid.code.message, invalid.message)
        assertFalse(invalid.message.contains(secret))
        return invalid.code
    }

    private fun assertPluginDecode(bundle: Map<String, String?>, expected: PluginRequest) {
        val result = PluginBundleCodec.decodeBundle(bundle)
        assertTrue("expected Success but was $result", result is PluginDecodeResult.Success)
        assertEquals(expected, (result as PluginDecodeResult.Success).request)
    }

    @Test
    fun pluginBundleAndJsonRoundTripAllSupportedActions() {
        val requests = listOf(
            PluginRequest.SyncRule(validRuleId, bypassConditions = false),
            PluginRequest.SyncRule(UUID.randomUUID().toString(), bypassConditions = true),
            PluginRequest.SyncAll(bypassConditions = false),
            PluginRequest.SyncAll(bypassConditions = true),
            PluginRequest.PauseSync,
            PluginRequest.CancelSync,
            PluginRequest.OpenRule(validRuleId),
        )
        for (request in requests) {
            val bundle = PluginBundleCodec.encodeBundle(request)
            assertEquals("1", bundle[AutomationPlugin.VERSION_KEY])
            assertEquals(request.action.wireValue, bundle[AutomationPlugin.ACTION_KEY])
            assertTrue(bundle.size <= 4)
            assertPluginDecode(bundle, request)
            val json = PluginBundleCodec.encodeJson(request)
            val decodedJson = PluginBundleCodec.decodeJson(json)
            assertTrue("json=$json result=$decodedJson", decodedJson is PluginDecodeResult.Success)
            assertEquals(request, (decodedJson as PluginDecodeResult.Success).request)
            // Whitespace around/inside a JSON object is valid JSON.
            val spaced = json.replace(":", " : ").replace(",", " , ")
            assertEquals(request, (PluginBundleCodec.decodeJson(spaced) as PluginDecodeResult.Success).request)
        }

        assertEquals(
            mapOf(
                AutomationPlugin.VERSION_KEY to "1",
                AutomationPlugin.ACTION_KEY to "SYNC_RULE",
                AutomationPlugin.RULE_ID_KEY to "r-1",
                AutomationPlugin.BYPASS_CONDITIONS_KEY to "false",
            ),
            PluginBundleCodec.encodeBundle(PluginRequest.SyncRule(validRuleId)),
        )
        assertEquals(
            mapOf(
                AutomationPlugin.VERSION_KEY to "1",
                AutomationPlugin.ACTION_KEY to "PAUSE_SYNC",
            ),
            PluginBundleCodec.encodeBundle(PluginRequest.PauseSync),
        )
        assertTrue(PluginRequest.SyncRule(validRuleId).respectsConditions)
        assertFalse(PluginRequest.SyncRule(validRuleId, true).respectsConditions)
        assertTrue(PluginRequest.SyncAll(false).respectsConditions)
        assertFalse(PluginRequest.SyncAll(true).respectsConditions)
        assertFalse(PluginRequest.OpenRule(validRuleId).respectsConditions)
        assertFalse(PluginRequest.PauseSync.respectsConditions)

        assertEquals(
            AutomationRequest.SyncRule(validRuleId, true),
            PluginRequest.SyncRule(validRuleId, true).toAutomationRequest(),
        )
        assertEquals(AutomationRequest.SyncAll(true), PluginRequest.SyncAll(true).toAutomationRequest())
        assertEquals(AutomationRequest.PauseSync, PluginRequest.PauseSync.toAutomationRequest())
        assertEquals(AutomationRequest.CancelSync, PluginRequest.CancelSync.toAutomationRequest())
        assertEquals(AutomationRequest.OpenRule(validRuleId), PluginRequest.OpenRule(validRuleId).toAutomationRequest())
    }

    @Test
    fun directPluginRequestConstructorsRejectInvalidRuleIds() {
        for (bad in listOf("", "bad/id", "../secret", "r 1", "x".repeat(129))) {
            assertThrows(IllegalArgumentException::class.java) { PluginRequest.SyncRule(bad) }
            assertThrows(IllegalArgumentException::class.java) { PluginRequest.SyncRule(bad, true) }
            assertThrows(IllegalArgumentException::class.java) { PluginRequest.OpenRule(bad) }
        }
        val max = "a".repeat(128)
        assertEquals(max, PluginRequest.SyncRule(max).ruleId)
        assertEquals(max, PluginRequest.OpenRule(max).ruleId)
    }

    @Test
    fun pluginBundleRejectsInvalidKeysValuesVersionsAndSecrets() {
        val base = mapOf(
            AutomationPlugin.VERSION_KEY to "1",
            AutomationPlugin.ACTION_KEY to "SYNC_ALL",
        )
        assertEquals(PluginErrorCode.EMPTY, pluginBundleError(emptyMap()))
        assertEquals(
            PluginErrorCode.TOO_MANY_ENTRIES,
            pluginBundleError((1..AutomationPlugin.MAX_BUNDLE_ENTRIES + 1).associate { "k$it" to "v$it" }),
        )
        assertEquals(
            PluginErrorCode.INVALID_KEY,
            pluginBundleError(mapOf("" to "v")),
        )
        assertEquals(
            PluginErrorCode.INVALID_KEY,
            pluginBundleError(base + (("k".repeat(AutomationPlugin.MAX_KEY_CHARS + 1)) to "v")),
        )
        assertEquals(
            PluginErrorCode.INVALID_VALUE,
            pluginBundleError(base + ("extra" to "v".repeat(AutomationPlugin.MAX_VALUE_CHARS + 1))),
        )
        assertEquals(
            PluginErrorCode.UNEXPECTED_KEY,
            pluginBundleError(base + ("password" to secret)),
        )
        assertEquals(
            PluginErrorCode.UNEXPECTED_KEY,
            pluginBundleError(base + (AutomationPlugin.RULE_ID_KEY to validRuleId)),
        )
        assertEquals(
            PluginErrorCode.UNEXPECTED_KEY,
            pluginBundleError(mapOf(
                AutomationPlugin.VERSION_KEY to "1",
                AutomationPlugin.ACTION_KEY to "PAUSE_SYNC",
                AutomationPlugin.BYPASS_CONDITIONS_KEY to "true",
            )),
        )
        assertEquals(
            PluginErrorCode.UNEXPECTED_KEY,
            pluginBundleError(mapOf(
                AutomationPlugin.VERSION_KEY to "1",
                AutomationPlugin.ACTION_KEY to "OPEN_RULE",
                AutomationPlugin.RULE_ID_KEY to validRuleId,
                AutomationPlugin.BYPASS_CONDITIONS_KEY to "true",
            )),
        )
        assertEquals(
            PluginErrorCode.MISSING_VERSION,
            pluginBundleError(mapOf(AutomationPlugin.ACTION_KEY to "SYNC_ALL")),
        )
        assertEquals(
            PluginErrorCode.INVALID_VALUE,
            pluginBundleError(mapOf(
                AutomationPlugin.VERSION_KEY to null,
                AutomationPlugin.ACTION_KEY to "SYNC_ALL",
            )),
        )
        for (version in listOf("2", "0", "01", " 1", "1 ", "", "v1")) {
            assertEquals(
                "version=$version",
                PluginErrorCode.UNSUPPORTED_VERSION,
                pluginBundleError(mapOf(
                    AutomationPlugin.VERSION_KEY to version,
                    AutomationPlugin.ACTION_KEY to "SYNC_ALL",
                )),
            )
        }
        assertEquals(
            PluginErrorCode.MISSING_ACTION,
            pluginBundleError(mapOf(AutomationPlugin.VERSION_KEY to "1")),
        )
        assertEquals(
            PluginErrorCode.INVALID_VALUE,
            pluginBundleError(mapOf(AutomationPlugin.VERSION_KEY to "1", AutomationPlugin.ACTION_KEY to null)),
        )
        for (action in listOf("sync_all", "DELETE", "", secret, "com.webdavsync.automation.action.SYNC_ALL")) {
            assertEquals(
                "action=$action",
                PluginErrorCode.UNKNOWN_ACTION,
                pluginBundleError(base + (AutomationPlugin.ACTION_KEY to action)),
            )
        }
        for (bundle in listOf(
            base + (AutomationPlugin.ACTION_KEY to "SYNC_RULE"),
            base + (AutomationPlugin.ACTION_KEY to "OPEN_RULE"),
        )) {
            assertEquals(PluginErrorCode.MISSING_RULE_ID, pluginBundleError(bundle))
        }
        for (id in listOf("", " ", null, "../x", "a/b", "../$secret", "$secret/bad", "a".repeat(129))) {
            assertEquals(
                "id=$id",
                PluginErrorCode.INVALID_RULE_ID,
                pluginBundleError(base + mapOf(
                    AutomationPlugin.ACTION_KEY to "SYNC_RULE",
                    AutomationPlugin.RULE_ID_KEY to id,
                )),
            )
        }
        for (bad in listOf("TRUE", "True", " true", "yes", "on", "2", "", null, secret)) {
            assertEquals(
                "bool=$bad",
                PluginErrorCode.INVALID_BOOLEAN,
                pluginBundleError(base + (AutomationPlugin.BYPASS_CONDITIONS_KEY to bad)),
            )
        }
    }

    @Test
    fun pluginJsonCodecIsStrictAboutFormatDuplicatesAndBounds() {
        val validJson = PluginBundleCodec.encodeJson(PluginRequest.SyncRule(validRuleId, true))
        assertEquals(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"SYNC_RULE\"," +
                "\"com.webdavsync.plugin.RULE_ID\":\"r-1\",\"com.webdavsync.plugin.BYPASS_CONDITIONS\":\"true\"}",
            validJson,
        )
        assertEquals(PluginErrorCode.EMPTY, pluginJsonError(null))
        assertEquals(PluginErrorCode.EMPTY, pluginJsonError(""))
        assertEquals(PluginErrorCode.EMPTY, pluginJsonError("   "))
        assertEquals(PluginErrorCode.EMPTY, pluginJsonError("{}"))
        assertEquals(PluginErrorCode.TOO_LARGE, pluginJsonError(" ".repeat(AutomationPlugin.MAX_JSON_CHARS + 1)))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("[]"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("\"text\""))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{}{}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"b\"} trailing"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"b\",}"))
        assertEquals(PluginErrorCode.INVALID_KEY, pluginJsonError("{a:\"b\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"b\" \"c\":\"d\"}"))
        assertEquals(PluginErrorCode.INVALID_KEY, pluginJsonError("{1:\"b\"}"))
        assertEquals(PluginErrorCode.INVALID_KEY, pluginJsonError("{\"\":\"b\"}"))
        assertEquals(PluginErrorCode.UNEXPECTED_KEY, pluginJsonError("{\"a\":\"b\"}"))
        assertEquals(PluginErrorCode.INVALID_VALUE, pluginJsonError("{\"a\":1}"))
        assertEquals(PluginErrorCode.INVALID_VALUE, pluginJsonError("{\"a\":true}"))
        assertEquals(PluginErrorCode.INVALID_VALUE, pluginJsonError("{\"a\":null}"))
        assertEquals(PluginErrorCode.INVALID_VALUE, pluginJsonError("{\"a\":{}}"))
        assertEquals(PluginErrorCode.INVALID_VALUE, pluginJsonError("{\"a\":[\"b\"]}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"line\nbreak\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"\\x\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"\\u12\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"\\uZZZZ\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"\\uD800\"}"))
        assertEquals(PluginErrorCode.INVALID_FORMAT, pluginJsonError("{\"a\":\"\\uDC00\"}"))
        assertEquals(PluginErrorCode.DUPLICATE_KEY, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"SYNC_ALL\"," +
                "\"com.webdavsync.plugin.ACTION\":\"PAUSE_SYNC\"}",
        ))
        // Escaped-equivalent key duplicate must be detected after decoding.
        assertEquals(PluginErrorCode.DUPLICATE_KEY, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"SYNC_ALL\"," +
                "\"\\u0063om.webdavsync.plugin.ACTION\":\"PAUSE_SYNC\"}",
        ))
        // Unknown keys still rejected after valid JSON parsing.
        assertEquals(PluginErrorCode.UNEXPECTED_KEY, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"PAUSE_SYNC\",\"password\":\"" + secret + "\"}",
        ))
        // Escaped key decoding is accepted when it maps to a valid key.
        val escapedKeyJson = "{\"\\u0063om.webdavsync.plugin.VERSION\":\"1\"," +
            "\"com.webdavsync.plugin.ACTION\":\"SYNC_ALL\"}"
        val escapedResult = PluginBundleCodec.decodeJson(escapedKeyJson)
        assertTrue(escapedResult is PluginDecodeResult.Success)
        assertEquals(PluginRequest.SyncAll(false), (escapedResult as PluginDecodeResult.Success).request)
        // Valid JSON surrogate pairs decode to one supplementary code point and
        // then fail rule-id validation (not INVALID_FORMAT).
        assertEquals(PluginErrorCode.INVALID_RULE_ID, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"OPEN_RULE\"," +
                "\"com.webdavsync.plugin.RULE_ID\":\"\\uD83D\\uDE00\"}",
        ))
        assertEquals(PluginErrorCode.INVALID_RULE_ID, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"OPEN_RULE\"," +
                "\"com.webdavsync.plugin.RULE_ID\":\"\uD83D\uDE00\"}",
        ))
        // Valid surrogate pair in an escaped key also decodes normally.
        assertEquals(PluginErrorCode.UNEXPECTED_KEY, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"PAUSE_SYNC\"," +
                "\"\\uD83D\\uDE00\":\"v\"}",
        ))
        // Valid JSON string escapes decode strictly and then fail validation generically.
        assertEquals(PluginErrorCode.INVALID_RULE_ID, pluginJsonError(
            "{\"com.webdavsync.plugin.VERSION\":\"1\",\"com.webdavsync.plugin.ACTION\":\"OPEN_RULE\"," +
                "\"com.webdavsync.plugin.RULE_ID\":\"r\\/1\"}",
        ))
    }

    @Test
    fun pluginNoticeBlurbsAreDeterministicSecretFreeAndBounded() {
        val longId = "a".repeat(128)
        val expectations = listOf(
            PluginRequest.SyncRule(validRuleId, false) to "Sync rule r-1",
            PluginRequest.SyncRule(validRuleId, true) to "Sync rule r-1 (bypass conditions)",
            PluginRequest.SyncAll(false) to "Sync all rules",
            PluginRequest.SyncAll(true) to "Sync all rules (bypass conditions)",
            PluginRequest.PauseSync to "Pause active sync",
            PluginRequest.CancelSync to "Cancel active sync",
            PluginRequest.OpenRule(validRuleId) to "Open rule r-1",
        )
        for ((request, expectedBlurb) in expectations) {
            val notice = PluginNoticeBuilder.build(request)
            assertEquals(expectedBlurb, notice.blurb)
            assertEquals(expectedBlurb, PluginNoticeBuilder.blurb(request))
            assertTrue(notice.blurb.length <= AutomationPlugin.MAX_BLURB_CHARS)
            assertTrue(notice.description.length <= AutomationPlugin.MAX_DESCRIPTION_CHARS)
            assertTrue(notice.description.isNotBlank())
            assertFalse(notice.blurb.contains("http"))
            assertFalse(notice.description.contains("http"))
            assertFalse(notice.description.contains("password"))
        }
        val longRule = PluginNoticeBuilder.build(PluginRequest.SyncRule(longId, true))
        assertTrue(longRule.blurb.length <= AutomationPlugin.MAX_BLURB_CHARS)
        assertTrue(longRule.description.length <= AutomationPlugin.MAX_DESCRIPTION_CHARS)
        val longAll = PluginNoticeBuilder.build(PluginRequest.OpenRule(longId))
        assertTrue(longAll.blurb.length <= AutomationPlugin.MAX_BLURB_CHARS)
        assertTrue(PluginNoticeBuilder.build(PluginRequest.SyncRule(validRuleId, false)).description.contains("eligible"))
        assertTrue(PluginNoticeBuilder.build(PluginRequest.SyncRule(validRuleId, true)).description.contains("safety"))
        assertTrue(PluginNoticeBuilder.build(PluginRequest.CancelSync).description.contains("safe"))
        assertFalse(PluginNoticeBuilder.build(PluginRequest.PauseSync).blurb.contains(secret))
    }
}
