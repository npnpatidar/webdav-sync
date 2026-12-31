package com.webdavsync

import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.DebugBundleInput
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.buildDiagnosticsBundle
import com.webdavsync.sync.diagnosticsBundleFileName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsBundleTest {

    private val pem = """
        -----BEGIN RSA PRIVATE KEY-----
        MIIEowIBAAKCAQEAPemSecretBodyLine
        -----END RSA PRIVATE KEY-----
    """.trimIndent()

    private fun baseInput(
        settingsSummary: Map<String, String> = linkedMapOf(
            "scheduleHours" to "4",
            "networkMode" to "WIFI_ONLY",
            "themeMode" to "SYSTEM",
        ),
    ) = DebugBundleInput(
        appVersion = "0.7.0",
        androidVersion = "14",
        deviceModel = "Pixel 8",
        locale = "en-IN",
        timezone = "Asia/Kolkata",
        profileCount = 2,
        ruleCount = 3,
        settingsSummary = settingsSummary,
        logs = listOf(
            SyncLogEntry(
                id = "log-1",
                timestampEpochMs = 1700000000000L,
                title = "Sync: Photos Sync",
                message = "Uploaded 4, downloaded 1, conflicts 0, errors 0",
                success = true,
                outcome = "SUCCESS",
                ruleId = "rule-uuid-1234",
            ),
        ),
        redactionLevel = LogRedactionLevel.PATHS,
        ruleNames = listOf("Photos Sync"),
        profileNames = listOf("Home NAS"),
        filePaths = listOf("/storage/emulated/0/Documents/Report.pdf"),
        sensitiveValues = listOf("HomeWiFi"),
        extraNotes = emptyList(),
        generatedAtEpochMs = 1700000000000L,
    )

    private fun parse(bundle: String): JsonObject {
        assertTrue(bundle.isNotBlank())
        return Json.parseToJsonElement(bundle).jsonObject
    }

    private fun assertNoSecrets(bundle: String, secrets: Collection<String>) {
        for (secret in secrets) {
            assertFalse("bundle leaked [$secret]", bundle.contains(secret))
        }
    }

    @Test
    fun buildsValidJsonWithExpectedSectionsCountsAndVersions() {
        val bundle = DiagnosticsBundle.build(baseInput())
        val root = parse(bundle)
        assertEquals(DiagnosticsBundle.FORMAT, root["format"]!!.jsonPrimitive.content)
        assertEquals(DiagnosticsBundle.FORMAT_VERSION, root["formatVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(1700000000000L, root["generatedAtEpochMs"]!!.jsonPrimitive.content.toLong())

        val app = root["app"]!!.jsonObject
        assertEquals("0.7.0", app["version"]!!.jsonPrimitive.content)
        assertEquals("14", app["androidVersion"]!!.jsonPrimitive.content)
        assertEquals("Pixel 8", app["deviceModel"]!!.jsonPrimitive.content)
        assertEquals("en-IN", app["locale"]!!.jsonPrimitive.content)
        assertEquals("Asia/Kolkata", app["timezone"]!!.jsonPrimitive.content)

        val counts = root["counts"]!!.jsonObject
        assertEquals(2, counts["profiles"]!!.jsonPrimitive.content.toInt())
        assertEquals(3, counts["rules"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, counts["logsTotal"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, counts["logsIncluded"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, counts["logsOmitted"]!!.jsonPrimitive.content.toInt())

        assertEquals("PATHS", root["redactionLevel"]!!.jsonPrimitive.content)
        val settings = root["settings"]!!.jsonObject
        assertEquals("4", settings["scheduleHours"]!!.jsonPrimitive.content)
        assertEquals("WIFI_ONLY", settings["networkMode"]!!.jsonPrimitive.content)
        assertEquals("SYSTEM", settings["themeMode"]!!.jsonPrimitive.content)

        val logs = root["logs"]!!.jsonArray
        assertEquals(1, logs.size)
        val log = logs[0].jsonObject
        assertEquals("log-1", log["id"]!!.jsonPrimitive.content)
        assertEquals("rule-uuid-1234", log["ruleId"]!!.jsonPrimitive.content)
        assertEquals("SUCCESS", log["outcome"]!!.jsonPrimitive.content)
        assertEquals(true, log["success"]!!.jsonPrimitive.content.toBoolean())

        val truncation = root["truncation"]!!.jsonObject
        assertEquals(false, truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, truncation["sizeLimited"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(DiagnosticsBundle.MAX_LOG_ENTRIES, truncation["maxLogEntries"]!!.jsonPrimitive.content.toInt())
        assertEquals(DiagnosticsBundle.MAX_BUNDLE_BYTES, truncation["maxBundleBytes"]!!.jsonPrimitive.content.toInt())
        assertEquals(bundle, buildDiagnosticsBundle(baseInput()))
    }

    @Test
    fun settingsSummaryRejectsSecretLookingKeysAndRedactsValues() {
        val settings = linkedMapOf(
            "scheduleHours" to "4",
            "networkMode" to "WIFI_ONLY",
            "themeMode" to "https://user:s3cr3t@dav.example.com/remote.php/dav/files/me/Private/Report.pdf?token=abc123",
            "password" to "pw-secret-123",
            "passphrase" to "pp-secret-123",
            "secret" to "secret-123",
            "token" to "token-123",
            "apiToken" to "api-token-123",
            "clientCert" to "cert-secret",
            "keystoreKey" to "keystore-secret",
            "username" to "alice-user",
            "hunter2" to "known-secret-key-value",
            "foo.bar" to "dotted-key-value",
            "serverUrl" to "https://dav.example.com",
            "serverHost" to "nas.local",
            "bad key" to "value",
            "9startsDigit" to "value",
        )
        val input = baseInput(settings).copy(
            knownSecrets = listOf("pw-secret-123", "s3cr3t", "abc123", "token-123", "hunter2"),
        )
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        val outSettings = root["settings"]!!.jsonObject
        assertTrue(outSettings.containsKey("scheduleHours"))
        assertTrue(outSettings.containsKey("networkMode"))
        assertTrue(outSettings.containsKey("themeMode"))
        for (forbidden in listOf(
            "password",
            "passphrase",
            "secret",
            "token",
            "apiToken",
            "clientCert",
            "keystoreKey",
            "username",
            "hunter2",
            "foo.bar",
            "serverUrl",
            "serverHost",
            "bad key",
            "9startsDigit",
        )) {
            assertFalse("settings leaked key $forbidden", outSettings.containsKey(forbidden))
        }
        val themeValue = outSettings["themeMode"]!!.jsonPrimitive.content
        assertTrue(themeValue.startsWith("https://<redacted>@dav.example.com/<path:"))
        assertTrue(themeValue.contains("?<redacted>"))
        assertNoSecrets(bundle, listOf(
            "pw-secret-123",
            "pp-secret-123",
            "secret-123",
            "token-123",
            "api-token-123",
            "cert-secret",
            "keystore-secret",
            "alice-user",
            "known-secret-key-value",
            "s3cr3t",
            "abc123",
            "Report.pdf",
            "Private",
        ))
        assertTrue(bundle.contains("<path:"))
    }

    @Test
    fun secretScannerAcrossLogsMetadataNotesSettingsAndPem() {
        val secrets = listOf(
            "hunter2",
            "s3cr3tPass",
            "BearerSecretToken123456",
            "cookie-secret-value",
            "api-key-secret-value",
            "MyPassphrase!",
            "PemSecretBodyLine",
            "query-token-value",
            "oauth-code-value",
        )
        val logMessage = """
            GET https://bob:s3cr3tPass@dav.example.com/remote.php/dav/files/bob/Private/Report.pdf?token=query-token-value&x=1
            Authorization: Bearer BearerSecretToken123456
            Cookie: session=cookie-secret-value; theme=dark
            X-Api-Key: api-key-secret-value
            password=hunter2 passphrase=MyPassphrase! code=oauth-code-value
            $pem
            profile note with MyPassphrase!
        """.trimIndent()
        val input = DebugBundleInput(
            appVersion = "0.7.0-secret-$pem",
            androidVersion = "14",
            deviceModel = "Pixel 8 hunter2",
            locale = "en-IN",
            timezone = "Asia/Kolkata",
            profileCount = 1,
            ruleCount = 1,
            settingsSummary = mapOf(
                "themeMode" to "Authorization: Bearer BearerSecretToken123456",
                "chargingOnly" to "true",
                "note" to logMessage,
            ),
            logs = listOf(
                SyncLogEntry(
                    id = "log-secret-hunter2",
                    timestampEpochMs = 1L,
                    title = "Sync $pem",
                    message = logMessage,
                    success = false,
                    outcome = "ERROR",
                    ruleId = "rule-1",
                    conflicts = listOf(ConflictInfo("Private/Report.pdf", 10L, 20L)),
                ),
            ),
            redactionLevel = LogRedactionLevel.PATHS,
            knownSecrets = secrets + listOf("hunter2", "s3cr3tPass"),
            extraNotes = listOf("extra $logMessage"),
            generatedAtEpochMs = 5L,
        )
        val bundle = DiagnosticsBundle.build(input)
        parse(bundle) // valid JSON
        assertNoSecrets(bundle, secrets)
        assertNoSecrets(bundle, listOf("Private", "Report.pdf", "dav.example.com/remote.php"))
        assertFalse(bundle.contains("PemSecretBodyLine"))
        assertFalse(bundle.contains("-----BEGIN"))
        assertTrue(bundle.contains("<path:"))
        assertTrue(bundle.contains("<redacted>"))
    }

    @Test
    fun redactionLevelsDifferAndAlwaysRedactSecrets() {
        val message = "Uploaded 4, downloaded 1. " +
            "GET https://user:s3cr3t@dav.example.com/remote.php/dav/files/me/Private/Report.pdf?token=abc123\n" +
            "Sync: Photos Sync profile Home NAS wifi HomeWiFi path /storage/emulated/0/Documents/Report.pdf"
        val base = baseInput().copy(
            logs = listOf(
                SyncLogEntry(
                    id = "log-1",
                    timestampEpochMs = 1L,
                    title = "Sync: Photos Sync",
                    message = message,
                    success = true,
                ),
            ),
            knownSecrets = listOf("s3cr3t", "abc123"),
        )
        val secrets = listOf("s3cr3t", "abc123")

        val none = DiagnosticsBundle.build(base.copy(redactionLevel = LogRedactionLevel.NONE))
        val paths = DiagnosticsBundle.build(base.copy(redactionLevel = LogRedactionLevel.PATHS))
        val strict = DiagnosticsBundle.build(base.copy(redactionLevel = LogRedactionLevel.STRICT))

        parse(none); parse(paths); parse(strict)
        assertNoSecrets(none, secrets)
        assertNoSecrets(paths, secrets)
        assertNoSecrets(strict, secrets)
        assertNotEquals(none, paths)
        assertNotEquals(paths, strict)

        assertTrue(none.contains("Report.pdf"))
        assertTrue(none.contains("Photos Sync"))
        assertTrue(none.contains("dav.example.com"))
        assertTrue(none.contains("HomeWiFi"))

        assertFalse(paths.contains("Report.pdf"))
        assertFalse(paths.contains("Private"))
        assertTrue(paths.contains("Photos Sync"))
        assertTrue(paths.contains("dav.example.com"))
        assertTrue(paths.contains("Uploaded 4, downloaded 1"))

        assertFalse(strict.contains("Report.pdf"))
        assertFalse(strict.contains("Photos Sync"))
        assertFalse(strict.contains("Home NAS"))
        assertFalse(strict.contains("HomeWiFi"))
        assertFalse(strict.contains("dav.example.com"))
        assertTrue(strict.contains("Uploaded 4, downloaded 1"))
        assertTrue(strict.contains("<url:") || strict.contains("<host:"))
    }

    @Test
    fun deterministicOutputSameInputAndSameSettingsRegardlessOfMapOrder() {
        val a = baseInput(
            linkedMapOf("scheduleHours" to "4", "networkMode" to "WIFI_ONLY", "themeMode" to "SYSTEM"),
        )
        val b = baseInput(
            linkedMapOf("themeMode" to "SYSTEM", "networkMode" to "WIFI_ONLY", "scheduleHours" to "4"),
        )
        assertEquals(DiagnosticsBundle.build(a), DiagnosticsBundle.build(a))
        assertEquals(DiagnosticsBundle.build(a), DiagnosticsBundle.build(b))

        val differentTimestamp = a.copy(generatedAtEpochMs = 1700000000001L)
        assertNotEquals(DiagnosticsBundle.build(a), DiagnosticsBundle.build(differentTimestamp))
    }

    @Test
    fun truncatesLogCountToNewestAndReportsOmittedCount() {
        val logs = (0 until DiagnosticsBundle.MAX_LOG_ENTRIES + 50).map { i ->
            SyncLogEntry(
                id = "log-$i",
                timestampEpochMs = i.toLong(),
                title = "Run $i",
                message = "Uploaded $i files",
                success = true,
            )
        }
        val input = baseInput().copy(logs = logs, redactionLevel = LogRedactionLevel.PATHS)
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        assertEquals(logs.size, counts["logsTotal"]!!.jsonPrimitive.content.toInt())
        assertEquals(DiagnosticsBundle.MAX_LOG_ENTRIES, counts["logsIncluded"]!!.jsonPrimitive.content.toInt())
        assertEquals(50, counts["logsOmitted"]!!.jsonPrimitive.content.toInt())

        val outLogs = root["logs"]!!.jsonArray
        assertEquals(DiagnosticsBundle.MAX_LOG_ENTRIES, outLogs.size)
        assertEquals("log-50", outLogs.first().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("log-${logs.size - 1}", outLogs.last().jsonObject["id"]!!.jsonPrimitive.content)

        val truncation = root["truncation"]!!.jsonObject
        assertEquals(true, truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(50, truncation["logsOmitted"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun enforcesBundleSizeLimitWithNewestLogsAndIndicator() {
        val logs = (0 until 60).map { i ->
            SyncLogEntry(
                id = "log-$i",
                timestampEpochMs = i.toLong(),
                title = "Run $i",
                message = "A".repeat(3900) + " secret-marker-xyz",
                success = true,
            )
        }
        val input = baseInput().copy(
            logs = logs,
            knownSecrets = listOf("secret-marker-xyz"),
            redactionLevel = LogRedactionLevel.PATHS,
        )
        val bundle = DiagnosticsBundle.build(input)
        assertTrue(bundle.length <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        assertFalse(bundle.contains("secret-marker-xyz"))
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        val included = counts["logsIncluded"]!!.jsonPrimitive.content.toInt()
        val omitted = counts["logsOmitted"]!!.jsonPrimitive.content.toInt()
        assertTrue(included in 1 until logs.size)
        assertEquals(logs.size, included + omitted)
        val outLogs = root["logs"]!!.jsonArray
        assertEquals(included, outLogs.size)
        assertEquals("log-59", outLogs.last().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("log-${60 - included}", outLogs.first().jsonObject["id"]!!.jsonPrimitive.content)
        val truncation = root["truncation"]!!.jsonObject
        assertEquals(true, truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, truncation["sizeLimited"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun capsFieldLengthsSettingsEntriesAndNotesWithIndicators() {
        val hugeSecretText = "B".repeat(5000) + " topsecretvalue"
        val manySettings = linkedMapOf<String, String>().apply {
            for (i in 0 until DiagnosticsBundle.MAX_SETTING_ENTRIES + 20) {
                put("setting$i", "value$i")
            }
            put("themeMode", hugeSecretText)
        }
        val notes = (0 until DiagnosticsBundle.MAX_NOTES + 10).map { i ->
            "note $i $hugeSecretText"
        }
        val input = baseInput(manySettings).copy(
            deviceModel = hugeSecretText,
            logs = listOf(
                SyncLogEntry(
                    id = "very-long-log-id",
                    timestampEpochMs = 1L,
                    title = hugeSecretText,
                    message = hugeSecretText,
                    success = true,
                ),
            ),
            extraNotes = notes,
            knownSecrets = listOf("topsecretvalue"),
            generatedAtEpochMs = 1L,
        )
        val bundle = DiagnosticsBundle.build(input)
        assertTrue(bundle.length <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        assertFalse(bundle.contains("topsecretvalue"))
        val root = parse(bundle)
        val app = root["app"]!!.jsonObject
        assertTrue(app["deviceModel"]!!.jsonPrimitive.content.length <= DiagnosticsBundle.MAX_METADATA_CHARS)
        val settings = root["settings"]!!.jsonObject
        assertTrue(settings.size <= DiagnosticsBundle.MAX_SETTING_ENTRIES)
        val notesArr = root["notes"]!!.jsonArray
        assertTrue(notesArr.size <= DiagnosticsBundle.MAX_NOTES)
        for (note in notesArr) {
            assertTrue(note.jsonPrimitive.content.length <= DiagnosticsBundle.MAX_NOTE_CHARS)
            assertTrue(note.jsonPrimitive.content.endsWith("…[truncated]"))
        }
        val log = root["logs"]!!.jsonArray[0].jsonObject
        assertTrue(log["title"]!!.jsonPrimitive.content.length <= DiagnosticsBundle.MAX_LOG_TITLE_CHARS)
        assertTrue(log["message"]!!.jsonPrimitive.content.length <= DiagnosticsBundle.MAX_LOG_MESSAGE_CHARS)
        val truncation = root["truncation"]!!.jsonObject
        assertEquals(true, truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, truncation["fieldsTruncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun handlesEmptyAndInvalidValuesSafely() {
        val minimal = DebugBundleInput(
            appVersion = "",
            androidVersion = "",
            deviceModel = "",
            locale = "",
            timezone = "",
            profileCount = -5,
            ruleCount = -1,
            settingsSummary = mapOf(
                "bad key" to "x",
                "" to "x",
                "a".repeat(200) to "x",
                "__proto__" to "x",
            ),
            generatedAtEpochMs = 0L,
        )
        val bundle = DiagnosticsBundle.build(minimal)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        assertEquals(0, counts["profiles"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, counts["rules"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, counts["logsTotal"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, root["settings"]!!.jsonObject.size)
        assertEquals(0, root["logs"]!!.jsonArray.size)
        assertEquals(0, root["notes"]!!.jsonArray.size)
    }

    @Test
    fun jsonEscapesNewlinesAndControlCharacters() {
        val tricky = "line1\nline2\t\"quote\" \\ back \u0000 \u001b[31m"
        val input = baseInput().copy(
            extraNotes = listOf(tricky),
            settingsSummary = mapOf("themeMode" to tricky),
            redactionLevel = LogRedactionLevel.NONE,
            logs = listOf(
                SyncLogEntry(
                    id = "log-tricky",
                    timestampEpochMs = 1L,
                    title = "title\n$tricky",
                    message = "message\r\n$tricky",
                    success = true,
                ),
            ),
        )
        val bundle = DiagnosticsBundle.build(input)
        assertFalse(bundle.contains('\u0000'))
        val root = parse(bundle)
        assertEquals(tricky, root["notes"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals(tricky, root["settings"]!!.jsonObject["themeMode"]!!.jsonPrimitive.content)
        assertEquals("title\n$tricky", root["logs"]!!.jsonArray[0].jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals("message\r\n$tricky", root["logs"]!!.jsonArray[0].jsonObject["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun settingKeyFilterAndBundleFileName() {
        assertTrue(DiagnosticsBundle.isSafeSettingKey("scheduleHours"))
        assertTrue(DiagnosticsBundle.isSafeSettingKey("networkMode"))
        assertTrue(DiagnosticsBundle.isSafeSettingKey("chargingOnly"))
        assertTrue(DiagnosticsBundle.isSafeSettingKey("minBatteryPercent"))
        assertTrue(DiagnosticsBundle.isSafeSettingKey("themeMode"))
        for (bad in listOf(
            "password", "passwd", "passphrase", "secret", "token", "apiKey",
            "cert", "clientCert", "key", "keystore", "p12", "username", "user",
            "ssid", "serverHost", "baseUrl", "folderPath", "has space", "", "1abc", "foo.bar",
        )) {
            assertFalse("key $bad should be rejected", DiagnosticsBundle.isSafeSettingKey(bad))
        }

        assertEquals("webdav-sync-debug-123456.json", DiagnosticsBundle.fileName(123456L))
        assertEquals(DiagnosticsBundle.fileName(123456L), diagnosticsBundleFileName(123456L))
        assertEquals("webdav-sync-debug-0.json", DiagnosticsBundle.fileName(-10L))
        assertTrue(DiagnosticsBundle.fileName(42L).matches(Regex("""[A-Za-z0-9._-]+""")))
    }

    @Test
    fun enforcesUtf8ByteCapForMultibyteContent() {
        val logs = (0 until 20).map { i ->
            SyncLogEntry(
                id = "log-$i",
                timestampEpochMs = i.toLong(),
                title = "Run $i",
                message = "😀".repeat(1900),
                success = true,
            )
        }
        val input = baseInput().copy(logs = logs, redactionLevel = LogRedactionLevel.PATHS)
        val bundle = DiagnosticsBundle.build(input)
        val bytes = bundle.toByteArray(Charsets.UTF_8).size
        assertTrue("bundle bytes $bytes exceeded cap", bytes <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        val included = counts["logsIncluded"]!!.jsonPrimitive.content.toInt()
        val omitted = counts["logsOmitted"]!!.jsonPrimitive.content.toInt()
        assertTrue(included in 1 until logs.size)
        assertEquals(logs.size, included + omitted)
        assertEquals(true, root["truncation"]!!.jsonObject["sizeLimited"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(
            DiagnosticsBundle.MAX_BUNDLE_BYTES,
            root["truncation"]!!.jsonObject["maxBundleBytes"]!!.jsonPrimitive.content.toInt(),
        )
    }

    @Test
    fun negativeGeneratedTimestampIsCoercedConsistentlyInJsonAndFilename() {
        val input = baseInput().copy(generatedAtEpochMs = -123456L)
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        assertEquals(0L, root["generatedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals("webdav-sync-debug-0.json", DiagnosticsBundle.fileName(-123456L))
        assertEquals(DiagnosticsBundle.fileName(-1L), DiagnosticsBundle.fileName(0L))
        val fallback = DiagnosticsBundle.minimalFallback(input, 1, 1, 0)
        assertEquals(0L, parse(fallback)["generatedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        // Default remains 0.
        assertEquals(0L, DebugBundleInput("v", "14", "m", "en", "UTC", 0, 0).generatedAtEpochMs)
    }

    @Test
    fun duplicateTrimmedSettingsKeysAreDeterministicRegardlessOfMapOrder() {
        val first = linkedMapOf(
            "themeMode" to "zzz",
            " themeMode " to "aaa",
            "networkMode" to "WIFI_ONLY",
            "networkMode " to "ANY",
        )
        val second = linkedMapOf(
            " networkMode " to "ANY",
            "networkMode" to "WIFI_ONLY",
            " themeMode " to "aaa",
            "themeMode" to "zzz",
        )
        val hashMap = HashMap<String, String>().apply {
            put("themeMode", "zzz")
            put(" themeMode ", "aaa")
            put("networkMode", "WIFI_ONLY")
            put("networkMode ", "ANY")
        }
        val a = DiagnosticsBundle.build(baseInput(first))
        val b = DiagnosticsBundle.build(baseInput(second))
        val c = DiagnosticsBundle.build(baseInput(hashMap))
        assertEquals(a, b)
        assertEquals(a, c)
        val settings = parse(a)["settings"]!!.jsonObject
        assertEquals("aaa", settings["themeMode"]!!.jsonPrimitive.content)
        assertEquals("ANY", settings["networkMode"]!!.jsonPrimitive.content)
        assertEquals(2, settings.size)
    }

    @Test
    fun expandedSecretSettingKeysAreRejectedAndDocumentedWifiNameIsSensitive() {
        for (bad in listOf(
            "sessionId", "session", "jwt", "bearer", "salt", "passwordHash",
            "hash", "login", "pw", "wifiName", "wifi_name", "wifi-name",
            "myWifiName", "wifiNameSuffix",
        )) {
            assertFalse("key $bad should be rejected", DiagnosticsBundle.isSafeSettingKey(bad))
        }
        for (good in listOf("scheduleHours", "networkMode", "themeMode", "wifiOnly")) {
            assertTrue("key $good should be allowed", DiagnosticsBundle.isSafeSettingKey(good))
        }
        val bundle = DiagnosticsBundle.build(
            baseInput(linkedMapOf("themeMode" to "SYSTEM", "wifiName" to "HomeNetwork")),
        )
        val settings = parse(bundle)["settings"]!!.jsonObject
        assertTrue(settings.containsKey("themeMode"))
        assertFalse(settings.containsKey("wifiName"))
        assertFalse(bundle.contains("HomeNetwork"))
    }

    @Test
    fun structuralSecretsAreAbsentWithoutKnownSecretsIncludingCaseAndEncodedVariants() {
        val structuralSecrets = listOf(
            "dXNlcjpwYXNzd29yZA==",
            "headerApiKey",
            "cookieSecret",
            "jsonSecret",
            "singleQuotedSecret",
            "xmlSecret",
            "xmlTokenSecret",
            "angleSecret",
            "upperSecretValue",
            "prefixedSecret",
            "secretKeyValue",
            "bearerTokenSecret123",
            "urlUser",
            "urlPass",
            "encodedQuerySecret",
            "sessionQuerySecret",
            "bracketQuerySecret",
            "authSessionSecret",
            "PemBodySecretLine",
            "UPPER_CASE_SECRET",
        )
        val message = """
            GET //urlUser:urlPass@10.0.0.5/private/Report.pdf?%74oken=encodedQuerySecret;session=sessionQuerySecret&user%5Bpassword%5D=bracketQuerySecret&auth[session]=authSessionSecret&x=1
            Authorization: Basic dXNlcjpwYXNzd29yZA==
            X_API_KEY: headerApiKey
            Set_Cookie: sid=cookieSecret; HttpOnly
            {"password":"jsonSecret"} {'token': 'singleQuotedSecret'}
            <password>xmlSecret</password><token>xmlTokenSecret</token>
            password=<angleSecret> PASSWORD=UPPER_CASE_SECRET password=upperSecretValue
            my_password=prefixedSecret secret_key=secretKeyValue
            Authorization: Bearer bearerTokenSecret123
            $pem
        """.trimIndent()
        for (level in LogRedactionLevel.values()) {
            val input = DebugBundleInput(
                appVersion = "0.7.0",
                androidVersion = "14",
                deviceModel = "Pixel 8",
                locale = "en-IN",
                timezone = "Asia/Kolkata",
                profileCount = 1,
                ruleCount = 1,
                settingsSummary = linkedMapOf("themeMode" to message, "scheduleHours" to "4"),
                logs = listOf(
                    SyncLogEntry(
                        id = "log-structural",
                        timestampEpochMs = 1L,
                        title = "Sync $message",
                        message = message,
                        success = false,
                        outcome = "ERROR",
                        conflicts = listOf(ConflictInfo("private/Report.pdf", 1L, 2L)),
                    ),
                ),
                redactionLevel = level,
                knownSecrets = emptyList(),
                extraNotes = listOf("note $message"),
                generatedAtEpochMs = 1L,
            )
            val bundle = DiagnosticsBundle.build(input)
            parse(bundle)
            assertNoSecrets(bundle, structuralSecrets)
            assertFalse("$level leaked PEM header", bundle.contains("-----BEGIN"))
            assertTrue("$level produced no redaction marker", bundle.contains("<redacted>"))
        }
    }

    @Test
    fun zeroIncludedLogsFallbackAndMinimalFallbackStayValidAndSafe() {
        val heavy = "\u0abc".repeat(512)
        val manySettings = linkedMapOf<String, String>().apply {
            for (i in 0 until DiagnosticsBundle.MAX_SETTING_ENTRIES) {
                put("setting$i", heavy)
            }
        }
        val heavyNotes = (0 until DiagnosticsBundle.MAX_NOTES).map {
            "\u0abc".repeat(DiagnosticsBundle.MAX_NOTE_CHARS)
        }
        val logs = listOf(
            SyncLogEntry(
                id = "log-1",
                timestampEpochMs = 1L,
                title = "One",
                message = "Message one",
                success = true,
            ),
            SyncLogEntry(
                id = "log-2",
                timestampEpochMs = 2L,
                title = "Two",
                message = "Message two",
                success = true,
            ),
        )
        val input = baseInput(manySettings).copy(
            logs = logs,
            extraNotes = heavyNotes,
            knownSecrets = listOf("heavy-secret"),
            generatedAtEpochMs = 1L,
        )
        val bundle = DiagnosticsBundle.build(input)
        assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        assertEquals(0, counts["logsIncluded"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, counts["logsOmitted"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, root["logs"]!!.jsonArray.size)
        val truncation = root["truncation"]!!.jsonObject
        assertEquals(true, truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, truncation["sizeLimited"]!!.jsonPrimitive.content.toBoolean())

        val fallbackInput = DebugBundleInput(
            appVersion = "0.7.0 token=hidden",
            androidVersion = "14",
            deviceModel = "Pixel",
            locale = "en-IN",
            timezone = "Asia/Kolkata",
            profileCount = 1,
            ruleCount = 2,
            logs = logs,
            knownSecrets = listOf("hidden"),
            generatedAtEpochMs = -5L,
            redactionLevel = LogRedactionLevel.NONE,
        )
        val minimal = DiagnosticsBundle.minimalFallback(fallbackInput, 1, 2, logs.size)
        assertTrue(minimal.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val minimalRoot = parse(minimal)
        assertEquals(0L, minimalRoot["generatedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(0, minimalRoot["counts"]!!.jsonObject["logsIncluded"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, minimalRoot["truncation"]!!.jsonObject["sizeLimited"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(minimal.contains("hidden"))
    }


    @Test
    fun capsHugeConflictListsBoundedAndKeepsValidJson() {
        val hugeConflicts = (0 until 5000).map { i ->
            ConflictInfo("dir/huge-conflict-$i.txt", i.toLong(), i.toLong() + 1)
        }
        val single = baseInput().copy(
            logs = listOf(
                SyncLogEntry(
                    id = "log-huge-conflicts",
                    timestampEpochMs = 1L,
                    title = "Conflict storm",
                    message = "Many conflicts",
                    success = false,
                    outcome = "CONFLICT",
                    conflicts = hugeConflicts,
                ),
            ),
            generatedAtEpochMs = 1L,
        )
        val bundle = DiagnosticsBundle.build(single)
        val root = parse(bundle)
        val outConflicts = root["logs"]!!.jsonArray[0].jsonObject["conflicts"]!!.jsonArray
        assertTrue(outConflicts.size <= DiagnosticsBundle.MAX_CONFLICTS_PER_LOG)
        assertEquals(DiagnosticsBundle.MAX_CONFLICTS_PER_LOG, outConflicts.size)
        assertEquals(true, root["truncation"]!!.jsonObject["fieldsTruncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)

        // Total conflict cap across many log entries.
        val manyLogs = (0 until 20).map { logIndex ->
            SyncLogEntry(
                id = "log-$logIndex",
                timestampEpochMs = logIndex.toLong(),
                title = "Log $logIndex",
                message = "Conflicts",
                success = false,
                outcome = "CONFLICT",
                conflicts = (0 until 50).map { i ->
                    ConflictInfo("d$logIndex/f$i.txt", i.toLong(), i.toLong())
                },
            )
        }
        val totalInput = baseInput().copy(logs = manyLogs, generatedAtEpochMs = 1L)
        val totalBundle = DiagnosticsBundle.build(totalInput)
        val totalRoot = parse(totalBundle)
        var totalConflicts = 0
        for (log in totalRoot["logs"]!!.jsonArray) {
            val conflicts = log.jsonObject["conflicts"]!!.jsonArray
            assertTrue(conflicts.size <= DiagnosticsBundle.MAX_CONFLICTS_PER_LOG)
            totalConflicts += conflicts.size
        }
        assertTrue(totalConflicts <= DiagnosticsBundle.MAX_CONFLICTS_TOTAL)
        assertEquals(DiagnosticsBundle.MAX_CONFLICTS_TOTAL, totalConflicts)
        assertEquals(true, totalRoot["truncation"]!!.jsonObject["fieldsTruncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(totalBundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        assertEquals(totalBundle, DiagnosticsBundle.build(totalInput))
    }

    @Test
    fun longJsonSecretValuesInBundleAreRedactedBeforeFieldCaps() {
        val longSecret = "s".repeat(100_000) + "BundleTailSecret"
        val jsonValue = "{\"password\":\"$longSecret\"}"
        val unclosed = "{\"token\":\"$longSecret"
        val input = baseInput().copy(
            appVersion = jsonValue,
            deviceModel = unclosed,
            extraNotes = listOf(jsonValue, unclosed),
            logs = listOf(
                SyncLogEntry(
                    id = "log-json",
                    timestampEpochMs = 1L,
                    title = jsonValue,
                    message = "$jsonValue\n$unclosed",
                    success = false,
                    outcome = "ERROR",
                ),
            ),
            knownSecrets = listOf("BundleTailSecret"),
            redactionLevel = LogRedactionLevel.NONE,
            generatedAtEpochMs = 1L,
        )
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        assertFalse(bundle.contains("BundleTailSecret"))
        assertFalse(bundle.contains("s".repeat(1000)))
        assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val log = root["logs"]!!.jsonArray[0].jsonObject
        assertTrue(log["message"]!!.jsonPrimitive.content.length <= DiagnosticsBundle.MAX_LOG_MESSAGE_CHARS)
        assertTrue(log["message"]!!.jsonPrimitive.content.contains("<redacted>"))
        assertTrue(root["app"]!!.jsonObject["version"]!!.jsonPrimitive.content.contains("<redacted>"))
    }

    @Test
    fun documentedConservativeSettingKeyFalsePositivesStayDropped() {
        for (key in listOf("keyboardLayout", "monkeyMode", "hashtagFilter", "authorName")) {
            assertFalse("key $key is intentionally dropped conservatively", DiagnosticsBundle.isSafeSettingKey(key))
        }
    }


    @Test
    fun genericPathHeuristicRedactsUnsyncedPathsAndNamesAtPaths() {
        val message = """
            Failed upload photos/2026/new.jpg and report.pdf
            Folder list failed at content://tree/primary%3ADCIM
            Windows C:\Users\Alice\Documents\secret.txt and /sdcard/Download/notes.txt
            Spaced docs/My Report.pdf docs/My Report final.pdf report (1).pdf docs/report (1).pdf
            Multi photos/2026/My Report final.pdf C:\Users\A\My Report final.pdf \\server\share\My Report final.pdf a/b/My Report final.pdf
            URL https://example.com/report (1).pdf and https://example.com/docs/My Report final.pdf
            Local URI file:///storage/emulated/0/My Report final.pdf
            Wrapped <docs/My Report final.pdf> and "docs/My Report final.pdf" and docs/Bob's Report.pdf and docs/My "Report final".pdf
            At/eq /sdcard/Download/photo@2x.png C:\Users\A\report=final.txt photos/icon@2x.png backup=2026.zip
            unicode 📁/фото/кот.jpg handle user@host mode=fast
        """.trimIndent()
        val input = baseInput().copy(
            filePaths = emptyList(),
            logs = listOf(
                SyncLogEntry(
                    id = "log-generic-paths",
                    timestampEpochMs = 2L,
                    title = "Sync failed",
                    message = message,
                    success = false,
                    outcome = "ERROR",
                ),
            ),
            extraNotes = listOf("note content://tree/primary%3ADCIM and backup.tar.gz"),
            redactionLevel = LogRedactionLevel.PATHS,
        )
        val bundle = DiagnosticsBundle.build(input)
        parse(bundle)
        assertNoSecrets(bundle, listOf(
            "photos/2026/new.jpg",
            "new.jpg",
            "report.pdf",
            "DCIM",
            "primary%3ADCIM",
            "content://tree/primary%3ADCIM",
            "backup.tar.gz",
            "C:\\Users\\Alice\\Documents\\secret.txt",
            "secret.txt",
            "/sdcard/Download/notes.txt",
            "notes.txt",
            "docs/My Report.pdf",
            "My Report.pdf",
            "docs/My Report final.pdf",
            "My Report final.pdf",
            "report (1).pdf",
            "docs/report (1).pdf",
            "photos/2026/My Report final.pdf",
            "C:\\Users\\A\\My Report final.pdf",
            "\\\\server\\share\\My Report final.pdf",
            "a/b/My Report final.pdf",
            "https://example.com/report (1).pdf",
            "https://example.com/docs/My Report final.pdf",
            "file:///storage/emulated/0/My Report final.pdf",
            "<docs/My Report final.pdf>",
            "\"docs/My Report final.pdf\"",
            "docs/Bob's Report.pdf",
            "Bob's Report",
            "Report final\".pdf",
            "/sdcard/Download/photo@2x.png",
            "photo@2x.png",
            "C:\\Users\\A\\report=final.txt",
            "report=final.txt",
            "photos/icon@2x.png",
            "backup=2026.zip",
            "2026.zip",
            "📁/фото/кот.jpg",
            "кот.jpg",
        ))
        assertTrue(bundle.contains("<path:"))
        assertTrue(bundle.contains("example.com"))
        assertTrue(bundle.contains("user@host"))
        assertTrue(bundle.contains("mode=fast"))
    }


    @Test
    fun debugBundleIncludesRedactedTransferDiagnosticsAndMetricsSummary() {
        val diag = TransferDiagnosticEntry(
            timestampEpochMs = 1_700_000_000_000L,
            ruleId = "rule-uuid-1234",
            relativePath = "secret-dir/Secret Report.pdf",
            direction = "UPLOAD",
            localBytes = 2048L,
            wireBytes = 4096L,
            durationMs = 1500L,
            attempts = 2,
            retries = 1,
            outcome = "SUCCESS",
            checksumVerified = true,
            encrypted = true,
        )
        val run = SyncRunMetric(
            timestampEpochMs = 1_700_000_000_000L,
            ruleId = "rule-uuid-1234",
            outcome = SyncMetrics.Outcome.ERROR,
            durationMs = 2500L,
            uploaded = 1,
            errors = 1,
            retries = 1,
            quotaBlocked = 2,
            bytesUploaded = 2048L,
            wireBytesUploaded = 4096L,
            diagnosticsOmitted = 3,
        )
        val log = baseInput().logs.single().copy(
            message = "Uploaded secret-dir/Secret Report.pdf password=hunter2",
        )
        for (level in LogRedactionLevel.values()) {
            val input = baseInput().copy(
                logs = listOf(log),
                transferDiagnostics = listOf(diag),
                runHistory = listOf(run),
                metricsSummary = SyncMetrics.summarize(listOf(run)),
                redactionLevel = level,
                knownSecrets = listOf("hunter2"),
                filePaths = listOf("secret-dir/Secret Report.pdf"),
            )
            val bundle = DiagnosticsBundle.build(input)
            assertNoSecrets(bundle, listOf("hunter2"))
            assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
            val root = parse(bundle)
            val counts = root["counts"]!!.jsonObject
            assertEquals(1, counts["diagnosticsTotal"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, counts["diagnosticsIncluded"]!!.jsonPrimitive.content.toInt())
            assertEquals(0, counts["diagnosticsOmitted"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, counts["historyTotal"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, counts["historyIncluded"]!!.jsonPrimitive.content.toInt())
            val diagnostics = root["transferDiagnostics"]!!.jsonArray
            assertEquals(1, diagnostics.size)
            val exported = diagnostics.single().jsonObject
            assertEquals(1500L, exported["durationMs"]!!.jsonPrimitive.content.toLong())
            assertEquals(2, exported["attempts"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, exported["retries"]!!.jsonPrimitive.content.toInt())
            assertEquals(true, exported["checksumVerified"]!!.jsonPrimitive.content.toBoolean())
            assertEquals(true, exported["encrypted"]!!.jsonPrimitive.content.toBoolean())
            val metrics = root["metrics"]!!.jsonObject
            val summary = metrics["summary"]!!.jsonObject
            assertEquals(1, summary["totalRuns"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, summary["errorRuns"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, summary["quotaBlocked"]!!.jsonPrimitive.content.toInt())
            assertEquals(2048L, summary["bytesUploaded"]!!.jsonPrimitive.content.toLong())
            assertEquals(4096L, summary["wireBytesUploaded"]!!.jsonPrimitive.content.toLong())
            assertEquals(1, metrics["runHistory"]!!.jsonArray.size)
            val exportedRun = metrics["runHistory"]!!.jsonArray.single().jsonObject
            assertEquals(3, exportedRun["diagnosticsOmitted"]!!.jsonPrimitive.content.toInt())
            assertEquals(
                DiagnosticsBundle.MAX_DIAGNOSTIC_ENTRIES,
                root["truncation"]!!.jsonObject["maxDiagnosticEntries"]!!.jsonPrimitive.content.toInt(),
            )
            assertEquals(
                DiagnosticsBundle.MAX_HISTORY_ENTRIES,
                root["truncation"]!!.jsonObject["maxHistoryEntries"]!!.jsonPrimitive.content.toInt(),
            )
            val exportedPath = exported["relativePath"]!!.jsonPrimitive.content
            val exportedRuleId = if (exported["ruleId"] is kotlinx.serialization.json.JsonNull) {
                null
            } else {
                exported["ruleId"]!!.jsonPrimitive.content
            }
            when (level) {
                LogRedactionLevel.NONE -> {
                    assertEquals("secret-dir/Secret Report.pdf", exportedPath)
                    assertEquals("rule-uuid-1234", exportedRuleId)
                    assertTrue(bundle.contains("secret-dir/Secret Report.pdf"))
                }
                LogRedactionLevel.PATHS -> {
                    assertTrue(exportedPath.contains("<path:"))
                    assertFalse(bundle.contains("secret-dir"))
                    assertFalse(bundle.contains("Report.pdf"))
                    assertEquals("rule-uuid-1234", exportedRuleId)
                }
                LogRedactionLevel.STRICT -> {
                    assertTrue(exportedPath.contains("<path:"))
                    assertTrue(exportedRuleId!!.matches(Regex("""<id:[0-9a-f]{12}>""")))
                    assertFalse(bundle.contains("rule-uuid-1234"))
                    assertFalse(bundle.contains("secret-dir"))
                    assertFalse(bundle.contains("Report.pdf"))
                }
            }
        }
    }

    @Test
    fun debugBundleCapsHugeDiagnosticsAndHistoryUnderSizeLimit() {
        val longText = "x".repeat(500)
        val diagnostics = (0 until DiagnosticsBundle.MAX_DIAGNOSTIC_ENTRIES + 150).map { i ->
            TransferDiagnosticEntry(
                timestampEpochMs = i.toLong(),
                ruleId = "r$i-${"i".repeat(120)}",
                relativePath = "dir/$i-$longText.txt",
                direction = "UPLOAD-$longText",
                outcome = "OUTCOME-$longText",
                errorClass = "CLASS-$longText",
                durationMs = 10L,
            )
        }
        val history = (0 until DiagnosticsBundle.MAX_HISTORY_ENTRIES + 20).map { i ->
            SyncRunMetric(
                timestampEpochMs = i.toLong(),
                ruleId = "r$i-${"h".repeat(120)}",
                outcome = SyncMetrics.Outcome.SUCCESS,
                durationMs = 100L,
                uploaded = 1,
                bytesUploaded = 10L,
                wireBytesUploaded = 20L,
            )
        }
        val input = baseInput(
            linkedMapOf("scheduleHours" to "4", "networkMode" to "WIFI_ONLY"),
        ).copy(
            logs = emptyList(),
            transferDiagnostics = diagnostics,
            runHistory = history,
            metricsSummary = SyncMetrics.summarize(history),
            redactionLevel = LogRedactionLevel.NONE,
            filePaths = emptyList(),
            generatedAtEpochMs = 1L,
        )
        val bundle = DiagnosticsBundle.build(input)
        val bytes = bundle.toByteArray(Charsets.UTF_8).size
        assertTrue("bundle bytes $bytes exceeded cap", bytes <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        assertEquals(diagnostics.size, counts["diagnosticsTotal"]!!.jsonPrimitive.content.toInt())
        val included = counts["diagnosticsIncluded"]!!.jsonPrimitive.content.toInt()
        val omitted = counts["diagnosticsOmitted"]!!.jsonPrimitive.content.toInt()
        assertTrue(included <= DiagnosticsBundle.MAX_DIAGNOSTIC_ENTRIES)
        assertEquals(diagnostics.size, included + omitted)
        assertEquals(history.size, counts["historyTotal"]!!.jsonPrimitive.content.toInt())
        val includedHistory = counts["historyIncluded"]!!.jsonPrimitive.content.toInt()
        assertTrue(includedHistory <= DiagnosticsBundle.MAX_HISTORY_ENTRIES)
        assertTrue(root["transferDiagnostics"]!!.jsonArray.size <= DiagnosticsBundle.MAX_DIAGNOSTIC_ENTRIES)
        assertTrue(root["metrics"]!!.jsonObject["runHistory"]!!.jsonArray.size <= DiagnosticsBundle.MAX_HISTORY_ENTRIES)
        val truncation = root["truncation"]!!.jsonObject
        assertTrue(truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(truncation["sizeLimited"]!!.jsonPrimitive.content.toBoolean())
        // Deterministic output.
        assertEquals(bundle, DiagnosticsBundle.build(input))
    }

    @Test
    fun failedRunBundleHidesSpacedUrlFileUriAndDelimitedPaths() {
        val message = """
            Failed upload photos/2026/My Report final.pdf and C:\Users\A\My Report final.pdf
            URL https://example.com/report (1).pdf and https://example.com/docs/My Report final.pdf
            Local file:///storage/emulated/0/My Report final.pdf
            Wrapped <docs/My Report final.pdf> "docs/My Report final.pdf" docs/Bob's Report.pdf
            Prose user@host mode=fast
        """.trimIndent()
        val input = baseInput().copy(
            filePaths = emptyList(),
            logs = listOf(
                SyncLogEntry(
                    id = "forced-paths-spaced",
                    timestampEpochMs = 5L,
                    title = "Sync failed",
                    message = message,
                    success = false,
                    outcome = "ERROR",
                ),
            ),
            redactionLevel = LogRedactionLevel.PATHS,
        )
        val bundle = DiagnosticsBundle.build(input)
        parse(bundle)
        assertNoSecrets(bundle, listOf(
            "photos/2026/My Report final.pdf",
            "My Report final.pdf",
            "C:\\Users\\A\\My Report final.pdf",
            "https://example.com/report (1).pdf",
            "https://example.com/docs/My Report final.pdf",
            "file:///storage/emulated/0/My Report final.pdf",
            "<docs/My Report final.pdf>",
            "\"docs/My Report final.pdf\"",
            "docs/Bob's Report.pdf",
            "Bob's Report",
        ))
        assertTrue(bundle.contains("<path:"))
        assertTrue(bundle.contains("user@host"))
        assertTrue(bundle.contains("mode=fast"))
    }

    @Test
    fun emptySuppliedSummaryIsAbsentAndOversizedDiagnosticsAreBoundedRedacted() {
        val plain = DiagnosticsBundle.build(baseInput())
        val withEmptySummary = DiagnosticsBundle.build(
            baseInput().copy(metricsSummary = SyncMetrics.Summary()),
        )
        assertEquals(plain, withEmptySummary)
        val plainRoot = parse(plain)
        assertFalse(plainRoot.containsKey("metrics"))
        assertFalse(plainRoot.containsKey("transferDiagnostics"))
        val plainCounts = plainRoot["counts"]!!.jsonObject
        assertFalse(plainCounts.containsKey("diagnosticsTotal"))
        assertFalse(plainCounts.containsKey("historyTotal"))
        val plainTruncation = plainRoot["truncation"]!!.jsonObject
        assertFalse(plainTruncation.containsKey("maxDiagnosticEntries"))
        assertFalse(plainTruncation.containsKey("maxHistoryEntries"))

        val hugePath = "SecretDir/SecretReport.pdf/password=hunter2/" + "x".repeat(10_000)
        val diag = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            ruleId = "r".repeat(5000),
            relativePath = hugePath,
            direction = "SECRET_DIRECTION_PROSE",
            outcome = "SECRET_OUTCOME_PROSE",
            errorClass = "SECRET_ERROR_PROSE",
        )
        val log = baseInput().logs.single().copy(
            message = "Failed upload SecretDir/SecretReport.pdf password=hunter2",
        )
        for (level in LogRedactionLevel.values()) {
            val input = baseInput().copy(
                logs = listOf(log),
                transferDiagnostics = listOf(diag),
                redactionLevel = level,
                knownSecrets = listOf("hunter2"),
            )
            val bundle = DiagnosticsBundle.build(input)
            assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
            assertNoSecrets(bundle, listOf("hunter2", "SECRET_DIRECTION_PROSE", "SECRET_OUTCOME_PROSE", "SECRET_ERROR_PROSE"))
            val root = parse(bundle)
            val exported = root["transferDiagnostics"]!!.jsonArray.single().jsonObject
            val exportedPath = exported["relativePath"]!!.jsonPrimitive.content
            val exportedRuleId = exported["ruleId"]!!.jsonPrimitive.content
            assertTrue(exportedPath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
            assertTrue(exportedRuleId.length <= DiagnosticsBundle.MAX_ID_CHARS)
            assertEquals("UNKNOWN", exported["direction"]!!.jsonPrimitive.content)
            assertEquals("UNKNOWN", exported["outcome"]!!.jsonPrimitive.content)
            assertEquals("UNKNOWN", exported["errorClass"]!!.jsonPrimitive.content)
            assertEquals(true, root["truncation"]!!.jsonObject["fieldsTruncated"]!!.jsonPrimitive.content.toBoolean())
            when (level) {
                LogRedactionLevel.NONE -> assertTrue(bundle.contains("SecretDir/SecretReport.pdf"))
                LogRedactionLevel.PATHS, LogRedactionLevel.STRICT -> {
                    assertTrue(exportedPath.contains("<path:"))
                    assertFalse(bundle.contains("SecretDir"))
                    assertFalse(bundle.contains("SecretReport.pdf"))
                }
            }
        }
    }
}
