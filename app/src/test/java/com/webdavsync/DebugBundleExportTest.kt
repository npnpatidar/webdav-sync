package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.DebugBundleInput
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.ui.SecurityUi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugBundleExportTest {

    private val nowMs = 1_700_000_000_000L

    private val device = SecurityUi.DeviceInfo(
        androidVersion = "14",
        deviceModel = "Google Pixel 8",
        locale = "en-IN",
        timezone = "Asia/Kolkata",
    )

    private val logMessage = """
        Sync started for Home NAS profile "Home NAS" rule "Photos Backup"
        Uploaded docs/Secret Report.pdf (local /storage/emulated/0/Documents/TaxReturn.pdf)
        user alice_cloud on Wi-Fi HomeWiFi email alice@example.com
        URL https://alice_cloud:hunter2@dav.example.com/remote.php/dav/files/alice_cloud/docs/Secret Report.pdf?token=querysecret123&x=1
        Authorization: Bearer abcdefghijklmnop1234567890
        ETag: "etag-secret-value"
        password=hunter2
        cipher=ENC_PASSWORD_CIPHER_B64==
        -----BEGIN RSA PRIVATE KEY-----
        MIIEowIBAAKCAQEAPemSecretBodyLine
        -----END RSA PRIVATE KEY-----
    """.trimIndent()

    private fun realisticState(level: String = "PATHS"): AppState {
        val profile = ServerProfile(
            id = "p1",
            name = "Home NAS",
            baseUrl = "https://dav.example.com/remote.php/dav/files/alice_cloud",
            username = "alice_cloud",
            encryptedPassword = "ENC_PASSWORD_CIPHER_B64==",
            encryptedClientP12 = "ENC_CLIENT_P12_B64==",
            encryptedClientCertPassword = "ENC_CERT_PASS_B64==",
            proxyType = "HTTP",
            proxyHost = "proxy.internal",
            proxyPort = 8080,
            proxyUsername = "proxyuser",
            encryptedProxyPassword = "ENC_PROXY_CIPHER_B64==",
            pinnedCertSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        )
        val rule = FolderRule(
            id = "r1",
            profileId = "p1",
            name = "Photos Backup",
            localTreeUri = "content://tree/primary%3ADCIM",
            localLabel = "DCIM",
            remotePath = "photos/2026",
            allowedWifiNames = listOf("HomeWiFi"),
            encryptedPassphrase = "ENC_RULE_PASSPHRASE_B64==",
        )
        val records = listOf(
            SyncedFileRecord(
                localUri = "content://doc/1",
                ruleId = "r1",
                relativePath = "docs/Secret Report.pdf",
                syncedAtEpochMs = nowMs - 1000L,
                direction = "UPLOAD",
                localSize = 1234L,
                remoteSize = 2345L,
                remoteEtag = "etag-record-secret",
            ),
            SyncedFileRecord(
                localUri = "file:///storage/emulated/0/Documents/TaxReturn.pdf",
                ruleId = "r1",
                relativePath = "TaxReturn.pdf",
                syncedAtEpochMs = nowMs - 2000L,
                direction = "UPLOAD",
                localSize = 100L,
                remoteSize = 100L,
                tombstone = true,
            ),
        )
        val logs = listOf(
            SyncLogEntry(
                id = "log-1",
                timestampEpochMs = nowMs - 1000L,
                title = "Sync: Photos Backup",
                message = logMessage,
                success = false,
                outcome = LogOutcome.CONFLICTS,
                ruleId = "r1",
                conflicts = listOf(ConflictInfo("docs/Secret Report.pdf", 1234L, 2345L)),
            ),
        )
        return AppState(
            profiles = listOf(profile),
            rules = listOf(rule),
            settings = AppSettings(
                scheduleHours = 4,
                networkMode = com.webdavsync.data.NetworkMode.ANY_NETWORK,
                chargingOnly = true,
                minBatteryPercent = 20,
                themeMode = com.webdavsync.data.ThemeMode.DARK,
                appLockEnabled = true,
                appLockTimeoutSeconds = 30,
                appLockOnScreenOff = true,
                logRedactionLevel = level,
            ),
            syncedFiles = records,
            logs = logs,
        )
    }

    private fun inputFor(
        state: AppState,
        requestedLevel: LogRedactionLevel,
        extraNotes: List<String> = emptyList(),
        timestamp: Long = nowMs,
    ): DebugBundleInput = SecurityUi.buildDebugBundleInput(
        state = state,
        appVersion = "0.7.0",
        deviceInfo = device,
        redactionLevel = requestedLevel,
        nowMs = timestamp,
        extraNotes = extraNotes,
    )

    private fun parse(bundle: String): JsonObject {
        assertTrue(bundle.isNotBlank())
        return Json.parseToJsonElement(bundle).jsonObject
    }

    private fun assertAbsent(bundle: String, values: List<String>) {
        for (value in values) {
            assertFalse("bundle leaked [$value]", bundle.contains(value))
        }
    }

    @Test
    fun exportNeverLeaksSecretsAndRespectsEffectiveLevel() {
        val expectedLevels = mapOf(
            LogRedactionLevel.NONE to "PATHS",
            LogRedactionLevel.PATHS to "PATHS",
            LogRedactionLevel.STRICT to "STRICT",
        )
        for ((requested, expectedName) in expectedLevels) {
            val input = inputFor(realisticState(requested.name), requested)
            val bundle = DiagnosticsBundle.build(input)
            val root = parse(bundle)
            assertEquals(expectedName, input.redactionLevel.name)
            assertEquals(expectedName, root["redactionLevel"]!!.jsonPrimitive.content)

            // Secrets/ciphertexts/headers/PEM/query tokens never appear at any level.
            assertAbsent(
                bundle,
                listOf(
                    "hunter2",
                    "querysecret123",
                    "abcdefghijklmnop1234567890",
                    "MIIEowIBAAKCAQEAPemSecretBodyLine",
                    "BEGIN RSA PRIVATE KEY",
                    "etag-secret-value",
                    "etag-record-secret",
                    "ENC_PASSWORD_CIPHER_B64==",
                    "ENC_RULE_PASSPHRASE_B64==",
                    "ENC_PROXY_CIPHER_B64==",
                    "ENC_CLIENT_P12_B64==",
                    "ENC_CERT_PASS_B64==",
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ),
            )

            // Exported bundles are always at least PATHS: file paths/names hidden.
            assertAbsent(
                bundle,
                listOf(
                    "Secret Report.pdf",
                    "TaxReturn.pdf",
                    "/storage/emulated/0/Documents",
                    "photos/2026",
                ),
            )
            val logs = root["logs"]!!.jsonArray
            assertEquals(1, logs.size)
            val logJson = logs[0].jsonObject
            val logBlob = logJson.toString()
            assertFalse(logBlob.contains("Secret Report.pdf"))

            if (requested == LogRedactionLevel.STRICT) {
                assertAbsent(
                    bundle,
                    listOf(
                        "Home NAS",
                        "Photos Backup",
                        "alice_cloud",
                        "proxyuser",
                        "HomeWiFi",
                        "dav.example.com",
                        "proxy.internal",
                        "alice@example.com",
                    ),
                )
                val logText = logJson["message"]!!.jsonPrimitive.content +
                    " " + logJson["title"]!!.jsonPrimitive.content
                assertTrue(logText.contains("<name:") || logText.contains("<url:"))
                assertTrue(logJson["ruleId"]!!.jsonPrimitive.content.startsWith("<id:"))
            }
        }
    }

    @Test
    fun exportedBundleHasDeviceMetadataCountsSafeSettingsAndDeterministicJson() {
        val state = realisticState("STRICT")
        val input = inputFor(state, LogRedactionLevel.STRICT, timestamp = nowMs)
        val bundle = DiagnosticsBundle.build(input)
        val again = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.STRICT, timestamp = nowMs))
        assertEquals(bundle, again)

        val root = parse(bundle)
        assertEquals(DiagnosticsBundle.FORMAT, root["format"]!!.jsonPrimitive.content)
        assertEquals(DiagnosticsBundle.FORMAT_VERSION, root["formatVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(nowMs, root["generatedAtEpochMs"]!!.jsonPrimitive.content.toLong())

        val app = root["app"]!!.jsonObject
        assertEquals("0.7.0", app["version"]!!.jsonPrimitive.content)
        assertEquals("14", app["androidVersion"]!!.jsonPrimitive.content)
        assertEquals("Google Pixel 8", app["deviceModel"]!!.jsonPrimitive.content)
        assertEquals("en-IN", app["locale"]!!.jsonPrimitive.content)
        assertEquals("Asia/Kolkata", app["timezone"]!!.jsonPrimitive.content)

        val counts = root["counts"]!!.jsonObject
        assertEquals(1, counts["profiles"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, counts["rules"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, counts["logsTotal"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, counts["logsIncluded"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, counts["logsOmitted"]!!.jsonPrimitive.content.toInt())

        val settings = root["settings"]!!.jsonObject
        for (key in settings.keys) {
            assertTrue("unsafe exported setting key: $key", DiagnosticsBundle.isSafeSettingKey(key))
        }
        assertEquals("4", settings["scheduleHours"]!!.jsonPrimitive.content)
        assertEquals("ANY_NETWORK", settings["networkMode"]!!.jsonPrimitive.content)
        assertEquals("DARK", settings["themeMode"]!!.jsonPrimitive.content)
        assertEquals("true", settings["appLockEnabled"]!!.jsonPrimitive.content)
        assertEquals("30", settings["appLockTimeoutSeconds"]!!.jsonPrimitive.content)
        assertEquals("true", settings["appLockOnScreenOff"]!!.jsonPrimitive.content)
        assertEquals("STRICT", settings["logRedactionLevel"]!!.jsonPrimitive.content)
        assertEquals("2", settings["syncedRecords"]!!.jsonPrimitive.content)
        assertEquals("1", settings["tombstoneRecords"]!!.jsonPrimitive.content)
        // Secret-looking setting names/values are never present.
        for (key in settings.keys) {
            val lower = key.lowercase()
            assertFalse(lower.contains("password") || lower.contains("passphrase") ||
                lower.contains("ssid") || lower.contains("username") || lower.contains("cert"))
        }
        // Safe settings summary helper itself emits only safe keys.
        for (key in SecurityUi.safeSettingsSummary(state.settings).keys) {
            assertTrue(DiagnosticsBundle.isSafeSettingKey(key))
        }
    }

    @Test
    fun extraNotesAreRedactedAtExportLevel() {
        val state = realisticState("PATHS")
        val notes = listOf(
            "note docs/Secret Report.pdf password=hunter2 user alice_cloud",
        )
        val pathsBundle = DiagnosticsBundle.build(
            inputFor(state, LogRedactionLevel.PATHS, extraNotes = notes),
        )
        assertAbsent(pathsBundle, listOf("Secret Report.pdf", "hunter2"))
        val strictBundle = DiagnosticsBundle.build(
            inputFor(realisticState("STRICT"), LogRedactionLevel.STRICT, extraNotes = notes),
        )
        assertAbsent(strictBundle, listOf("Secret Report.pdf", "hunter2", "alice_cloud"))
    }

    @Test
    fun capsLogsConflictsAndBundleSizeWhileStayingValidJson() {
        val base = realisticState("PATHS")
        val manyLogs = base.copy(
            logs = (1..250).map { index ->
                SyncLogEntry(
                    id = "bulk-$index",
                    timestampEpochMs = index.toLong(),
                    title = "Sync: Photos Backup",
                    message = "Uploaded docs/Secret Report.pdf password=hunter2 " +
                        "Authorization: Bearer abcdefghijklmnop1234567890 " +
                        "x".repeat(1200),
                    success = true,
                    outcome = LogOutcome.SUCCESS,
                    ruleId = "r1",
                )
            },
        )
        val bundle = DiagnosticsBundle.build(inputFor(manyLogs, LogRedactionLevel.PATHS))
        assertTrue(bundle.toByteArray(Charsets.UTF_8).size <= DiagnosticsBundle.MAX_BUNDLE_BYTES)
        val root = parse(bundle)
        val counts = root["counts"]!!.jsonObject
        assertEquals(250, counts["logsTotal"]!!.jsonPrimitive.content.toInt())
        assertTrue(counts["logsIncluded"]!!.jsonPrimitive.content.toInt() <= DiagnosticsBundle.MAX_LOG_ENTRIES)
        assertTrue(counts["logsOmitted"]!!.jsonPrimitive.content.toInt() >= 50)
        val truncation = root["truncation"]!!.jsonObject
        assertTrue(truncation["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(root["logs"]!!.jsonArray.size <= DiagnosticsBundle.MAX_LOG_ENTRIES)
        assertAbsent(bundle, listOf("hunter2", "abcdefghijklmnop1234567890", "Secret Report.pdf"))

        // Conflict list cap is applied before redaction/JSON.
        val conflictEntry = base.logs.single().copy(
            id = "many-conflicts",
            conflicts = (1..30).map { ConflictInfo("docs/Secret Report.pdf", it.toLong(), it.toLong()) },
        )
        val capped = DiagnosticsBundle.build(
            inputFor(base.copy(logs = listOf(conflictEntry)), LogRedactionLevel.PATHS),
        )
        val cappedRoot = parse(capped)
        val exportedConflicts = cappedRoot["logs"]!!.jsonArray
            .single().jsonObject["conflicts"]!!.jsonArray
        assertTrue(exportedConflicts.size <= DiagnosticsBundle.MAX_CONFLICTS_PER_LOG)
        assertTrue(
            cappedRoot["truncation"]!!.jsonObject["truncated"]!!.jsonPrimitive.content.toBoolean(),
        )
        assertAbsent(capped, listOf("Secret Report.pdf"))
    }

    @Test
    fun bundleFileNamesAreSafeAndDeterministic() {
        val name = DiagnosticsBundle.fileName(nowMs)
        assertEquals("webdav-sync-debug-$nowMs.json", name)
        assertTrue(Regex("""[A-Za-z0-9._-]+""").matches(name))
        assertFalse(name.contains("/") || name.contains("\\"))
        assertEquals("webdav-sync-debug-0.json", DiagnosticsBundle.fileName(-5L))
        assertEquals(
            DiagnosticsBundle.fileName(nowMs),
            SecurityUi.buildDebugBundleInput(
                state = AppState(),
                appVersion = "0.7.0",
                deviceInfo = device,
                redactionLevel = LogRedactionLevel.PATHS,
                nowMs = nowMs,
            ).generatedAtEpochMs.let { DiagnosticsBundle.fileName(it) },
        )
    }

    @Test
    fun emptyStateStillBuildsValidSanitizedBundle() {
        val input = inputFor(AppState(), LogRedactionLevel.NONE)
        assertNull(input.metricsSummary)
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        assertEquals("PATHS", root["redactionLevel"]!!.jsonPrimitive.content)
        val counts = root["counts"]!!.jsonObject
        assertEquals(0, counts["profiles"]!!.jsonPrimitive.content.toInt())
        assertTrue((root["logs"] as JsonArray).isEmpty())
        assertTrue(root["settings"]!!.jsonObject.containsKey("logRedactionLevel"))
        // Legacy/empty state keeps the exact pre-observability shape.
        assertFalse(root.containsKey("metrics"))
        assertFalse(root.containsKey("transferDiagnostics"))
        assertFalse(counts.containsKey("diagnosticsTotal"))
        assertFalse(counts.containsKey("diagnosticsIncluded"))
        assertFalse(counts.containsKey("diagnosticsOmitted"))
        assertFalse(counts.containsKey("historyTotal"))
        assertFalse(counts.containsKey("historyIncluded"))
        assertFalse(counts.containsKey("historyOmitted"))
        val truncation = root["truncation"]!!.jsonObject
        assertFalse(truncation.containsKey("maxDiagnosticEntries"))
        assertFalse(truncation.containsKey("maxHistoryEntries"))
        // Same output whether legacy state has empty observability lists or
        // a caller explicitly passes an empty summary.
        assertEquals(
            bundle,
            DiagnosticsBundle.build(input.copy(metricsSummary = SyncMetrics.Summary())),
        )
    }

    @Test
    fun bundleNeverIncludesDeviceLocalSyncListingStatesTokensOrPaths() {
        val tokenMarker = "https://sync.example/TOKEN_SECRET_DEBUG_BUNDLE"
        val pathMarker = "secret-listing/private-file.txt"
        val state = realisticState("PATHS").copy(
            syncListingStates = mapOf(
                "r1" to "{\"syncToken\":\"$tokenMarker\",\"entries\":[{\"relativePath\":\"$pathMarker\"}]}",
            ),
        )
        val bundle = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.NONE))
        assertFalse(bundle.contains(tokenMarker))
        assertFalse(bundle.contains("TOKEN_SECRET_DEBUG_BUNDLE"))
        assertFalse(bundle.contains(pathMarker))
        assertFalse(bundle.contains("secret-listing"))
        assertFalse(bundle.contains("syncListingStates"))
        val root = parse(bundle)
        assertFalse(root.containsKey("syncListingStates"))
        // Same bundle shape/output as without listing states (excluded entirely).
        assertEquals(
            bundle,
            DiagnosticsBundle.build(inputFor(realisticState("PATHS"), LogRedactionLevel.NONE)),
        )
    }

    @Test
    fun forcedPathsBundleHidesUnsyncedFailedRunPathsAndRuleFolderMetadata() {
        val base = realisticState("PATHS")
        val profile = base.profiles.single().copy(
            baseUrl = "https://dav.example.com/private/rootpath",
        )
        val rule = base.rules.single().copy(
            localLabel = "My Private Folder",
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AMyPrivateFolder",
            remotePath = "secret-remote/2027",
        )
        val failedLog = SyncLogEntry(
            id = "failed-unsynced",
            timestampEpochMs = nowMs,
            title = "Sync: My Private Folder",
            message = """
                Failed upload secret-remote/2027/unsynced-notes.docx
                Folder list failed for My Private Folder at content://com.android.externalstorage.documents/tree/primary%3AMyPrivateFolder
                Remote secret-remote/2027 standalone failed-preview.png
                Base URL https://dav.example.com/private/rootpath and local /sdcard/Download/unsynced-sheet.xlsx
            """.trimIndent(),
            success = false,
            outcome = LogOutcome.ERROR,
            ruleId = "r1",
        )
        // Rule folder metadata exists only on the rule (no synced records).
        val state = base.copy(
            profiles = listOf(profile),
            rules = listOf(rule),
            syncedFiles = emptyList(),
            logs = listOf(failedLog),
        )
        val input = inputFor(state, LogRedactionLevel.NONE)
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        assertEquals("PATHS", root["redactionLevel"]!!.jsonPrimitive.content)
        assertAbsent(
            bundle,
            listOf(
                "My Private Folder",
                "MyPrivateFolder",
                "primary%3AMyPrivateFolder",
                "content://com.android.externalstorage.documents",
                "secret-remote/2027",
                "unsynced-notes.docx",
                "failed-preview.png",
                "private/rootpath",
                "/sdcard/Download/unsynced-sheet.xlsx",
                "unsynced-sheet.xlsx",
            ),
        )
        assertTrue(bundle.contains("<path:"))
    }

    @Test
    fun pendingDebugBundleValidationBoundsSizeAndCopiesBytes() {
        val state = realisticState("PATHS")
        val bytes = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.PATHS))
            .toByteArray(Charsets.UTF_8)
        val pending = SecurityUi.preparePendingDebugBundle(
            LogRedactionLevel.PATHS,
            bytes,
            nowMs,
        )!!
        assertEquals("PATHS", pending.levelName)
        assertEquals(LogRedactionLevel.PATHS, pending.level)
        assertEquals(DiagnosticsBundle.fileName(nowMs), pending.fileName)
        assertEquals(nowMs, pending.createdAtEpochMs)
        assertEquals(bytes.size, pending.sizeBytes)
        assertTrue(pending.bytes.contentEquals(bytes))

        // Defensive copy: mutating the caller buffer does not alter pending.
        val mutable = bytes.copyOf()
        val pending2 = SecurityUi.preparePendingDebugBundle(
            LogRedactionLevel.STRICT,
            mutable,
            nowMs + 1,
        )!!
        mutable[0] = 0
        assertFalse(pending2.bytes[0].toInt() == 0)
        assertFalse(pending.bytes.contentEquals(mutable))

        // Empty and oversized payloads are rejected (bounded, no Bundle risk).
        assertNull(SecurityUi.preparePendingDebugBundle(LogRedactionLevel.PATHS, ByteArray(0), nowMs))
        assertNull(
            SecurityUi.preparePendingDebugBundle(
                LogRedactionLevel.PATHS,
                ByteArray(DiagnosticsBundle.MAX_BUNDLE_BYTES + 1),
                nowMs,
            ),
        )
        assertTrue(
            SecurityUi.preparePendingDebugBundle(
                LogRedactionLevel.PATHS,
                ByteArray(DiagnosticsBundle.MAX_BUNDLE_BYTES) { ' '.code.toByte() },
                nowMs,
            ) != null,
        )
    }


    @Test
    fun debugBundleExportStateHandlesOverwriteConcurrencyAndWriteTransitions() {
        val state = realisticState("PATHS")
        val bytes1 = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.PATHS))
            .toByteArray(Charsets.UTF_8)
        val bytes2 = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.STRICT))
            .toByteArray(Charsets.UTF_8)

        // Prepare a first payload and overwrite an idle pending payload while
        // clearing any stale message.
        val pending1 = SecurityUi.preparePendingDebugBundle(
            LogRedactionLevel.PATHS,
            bytes1,
            nowMs,
        )!!
        val pending2 = SecurityUi.preparePendingDebugBundle(
            LogRedactionLevel.STRICT,
            bytes2,
            nowMs + 1,
        )!!
        val idleWithPending = SecurityUi.DebugBundleExportState(
            pending = pending1,
            exporting = false,
            message = "stale message",
        )
        val (preparedOverwrite, overwriteOk) = SecurityUi.prepareDebugBundleExport(
            idleWithPending,
            LogRedactionLevel.STRICT,
            bytes2,
            nowMs + 1,
        )
        assertTrue(overwriteOk)
        val stored2 = preparedOverwrite.pending!!
        assertEquals(LogRedactionLevel.STRICT, stored2.level)
        assertEquals(pending2.fileName, stored2.fileName)
        assertEquals(pending2.createdAtEpochMs, stored2.createdAtEpochMs)
        assertTrue(stored2.bytes.contentEquals(bytes2))
        assertTrue(preparedOverwrite.exporting)
        assertNull(preparedOverwrite.message)

        // Invalid payloads and concurrent prepare while exporting are rejected
        // without disturbing the current pending/export state.
        val (invalidNext, invalidOk) = SecurityUi.prepareDebugBundleExport(
            preparedOverwrite,
            LogRedactionLevel.PATHS,
            ByteArray(0),
            nowMs + 2,
        )
        assertFalse(invalidOk)
        assertEquals(preparedOverwrite, invalidNext)
        val oversized = ByteArray(DiagnosticsBundle.MAX_BUNDLE_BYTES + 1)
        val (oversizedNext, oversizedOk) = SecurityUi.prepareDebugBundleExport(
            preparedOverwrite,
            LogRedactionLevel.PATHS,
            oversized,
            nowMs + 3,
        )
        assertFalse(oversizedOk)
        assertEquals(preparedOverwrite, oversizedNext)
        val (concurrentNext, concurrentOk) = SecurityUi.prepareDebugBundleExport(
            preparedOverwrite,
            LogRedactionLevel.PATHS,
            bytes1,
            nowMs + 4,
        )
        assertFalse(concurrentOk)
        assertEquals(preparedOverwrite, concurrentNext)
        assertTrue(concurrentNext.exporting)
        assertEquals(stored2, concurrentNext.pending)

        // Write success clears the written payload, ends exporting and emits
        // the redaction-level success message once.
        val succeeded = SecurityUi.debugBundleExportWriteSucceeded(
            preparedOverwrite,
            pending2,
        )
        assertNull(succeeded.pending)
        assertFalse(succeeded.exporting)
        assertEquals(
            "Debug bundle exported with STRICT redaction.",
            succeeded.message,
        )
        val consumed = SecurityUi.clearDebugBundleExportMessage(succeeded)
        assertNull(consumed.message)
        assertNull(consumed.pending)
        assertFalse(consumed.exporting)
        // Consuming/clearing a message preserves pending/exporting state.
        val withMessage = SecurityUi.DebugBundleExportState(
            pending = pending1,
            exporting = true,
            message = "one-shot message",
        )
        val clearedOnly = SecurityUi.clearDebugBundleExportMessage(withMessage)
        assertNull(clearedOnly.message)
        assertEquals(pending1, clearedOnly.pending)
        assertTrue(clearedOnly.exporting)

        // Write error clears the failed payload and reports an error message.
        val failed = SecurityUi.debugBundleExportWriteFailed(
            preparedOverwrite,
            pending2,
        )
        assertNull(failed.pending)
        assertFalse(failed.exporting)
        assertEquals(SecurityUi.DEBUG_BUNDLE_EXPORT_ERROR_MESSAGE, failed.message)

        // Write cancellation clears the cancelled payload with cancel wording.
        val cancelledWrite = SecurityUi.debugBundleExportWriteCancelled(
            preparedOverwrite,
            pending2,
        )
        assertNull(cancelledWrite.pending)
        assertFalse(cancelledWrite.exporting)
        assertEquals(SecurityUi.DEBUG_BUNDLE_EXPORT_CANCELLED_MESSAGE, cancelledWrite.message)

        // Picker cancel / cancelPending clears pending/exporting and sets the
        // supplied or default cancelled message.
        val cancelled = SecurityUi.cancelDebugBundleExport(preparedOverwrite)
        assertNull(cancelled.pending)
        assertFalse(cancelled.exporting)
        assertEquals(SecurityUi.DEBUG_BUNDLE_EXPORT_CANCELLED_MESSAGE, cancelled.message)
        val customCancel = SecurityUi.cancelDebugBundleExport(
            preparedOverwrite,
            "Could not build the debug bundle.",
        )
        assertEquals("Could not build the debug bundle.", customCancel.message)

        // A late completion for an older payload must not clear a newer one.
        val newer = preparedOverwrite.copy(pending = pending1, exporting = true)
        assertEquals(
            newer,
            SecurityUi.debugBundleExportWriteSucceeded(newer, pending2),
        )
        assertEquals(
            newer,
            SecurityUi.debugBundleExportWriteFailed(newer, pending2),
        )
        assertEquals(
            newer,
            SecurityUi.debugBundleExportWriteCancelled(newer, pending2),
        )
    }

    @Test
    fun failedRunSpacedAndAtEqualsPathsAreRedactedInExportedBundle() {
        val base = realisticState("PATHS")
        val failedLog = SyncLogEntry(
            id = "failed-spaced-at",
            timestampEpochMs = nowMs,
            title = "Sync: Photos Backup failed",
            message = """
                Failed upload report (1).pdf docs/report (1).pdf docs/My Report final.pdf
                Multi photos/2026/My Report final.pdf C:\Users\A\My Report final.pdf \\server\share\My Report final.pdf a/b/My Report final.pdf
                URL https://example.com/report (1).pdf and https://example.com/docs/My Report final.pdf
                Local file:///storage/emulated/0/My Report final.pdf
                Wrapped <docs/My Report final.pdf> and "docs/My Report final.pdf" and docs/Bob's Report.pdf and docs/My "Report final".pdf
                At/eq /sdcard/Download/photo@2x.png C:\Users\A\report=final.txt photos/icon@2x.png backup=2026.zip
                Preserved handle user@host and mode=fast
            """.trimIndent(),
            success = false,
            outcome = LogOutcome.ERROR,
            ruleId = "r1",
            conflicts = listOf(
                ConflictInfo("docs/My Report final.pdf", 1L, 2L),
                ConflictInfo("photos/2026/My Report final.pdf", 1L, 2L),
            ),
        )
        val state = base.copy(
            profiles = emptyList(),
            rules = emptyList(),
            syncedFiles = emptyList(),
            logs = listOf(failedLog),
        )
        for (requested in listOf(
            LogRedactionLevel.NONE,
            LogRedactionLevel.PATHS,
            LogRedactionLevel.STRICT,
        )) {
            val bundle = DiagnosticsBundle.build(
                inputFor(state, requested),
            )
            parse(bundle)
            assertAbsent(
                bundle,
                listOf(
                    "report (1).pdf",
                    "docs/report (1).pdf",
                    "docs/My Report final.pdf",
                    "My Report final.pdf",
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
                ),
            )
            assertTrue(bundle.contains("<path:"))
            if (requested == LogRedactionLevel.STRICT) {
                assertFalse(bundle.contains("example.com"))
                assertTrue(bundle.contains("<url:"))
            } else {
                assertTrue(bundle.contains("example.com"))
            }
            assertTrue(bundle.contains("user@host"))
            assertTrue(bundle.contains("mode=fast"))
        }
    }

    @Test
    fun bundleExportWiresStateDiagnosticsAndRunMetricsWithRedaction() {
        val diag = TransferDiagnosticEntry(
            timestampEpochMs = nowMs - 500L,
            ruleId = "r1",
            relativePath = "docs/Secret Report.pdf",
            direction = "UPLOAD",
            localBytes = 1234L,
            wireBytes = 2345L,
            durationMs = 250L,
            attempts = 1,
            retries = 0,
            outcome = "SUCCESS",
        )
        val run = SyncRunMetric(
            timestampEpochMs = nowMs - 500L,
            ruleId = "r1",
            outcome = SyncMetrics.Outcome.SUCCESS,
            durationMs = 300L,
            uploaded = 1,
            bytesUploaded = 1234L,
            wireBytesUploaded = 2345L,
        )
        val state = realisticState("PATHS").copy(
            transferDiagnostics = listOf(diag),
            runMetrics = listOf(run),
        )
        val input = inputFor(state, LogRedactionLevel.NONE)
        assertEquals(listOf(diag), input.transferDiagnostics)
        assertEquals(listOf(run), input.runHistory)
        assertEquals(SyncMetrics.summarize(listOf(run)), input.metricsSummary)
        val bundle = DiagnosticsBundle.build(input)
        val root = parse(bundle)
        assertEquals("PATHS", root["redactionLevel"]!!.jsonPrimitive.content)
        assertTrue(root.containsKey("transferDiagnostics"))
        assertTrue(root.containsKey("metrics"))
        val summary = root["metrics"]!!.jsonObject["summary"]!!.jsonObject
        assertEquals(1, summary["totalRuns"]!!.jsonPrimitive.content.toInt())
        assertEquals(1234L, summary["bytesUploaded"]!!.jsonPrimitive.content.toLong())
        val exportedDiag = root["transferDiagnostics"]!!.jsonArray.single().jsonObject
        assertTrue(exportedDiag["relativePath"]!!.jsonPrimitive.content.contains("<path:"))
        assertEquals("r1", exportedDiag["ruleId"]!!.jsonPrimitive.content)
        assertAbsent(bundle, listOf("Secret Report.pdf", "docs/Secret"))

        val strict = DiagnosticsBundle.build(inputFor(state, LogRedactionLevel.STRICT))
        val strictRoot = parse(strict)
        val strictRuleId = strictRoot["transferDiagnostics"]!!.jsonArray.single()
            .jsonObject["ruleId"]!!.jsonPrimitive.content
        assertTrue(strictRuleId.matches(Regex("""<id:[0-9a-f]{12}>""")))
        assertAbsent(strict, listOf("Secret Report.pdf", "docs/Secret"))
        assertFalse(strict.contains("Photos Backup"))
        assertFalse(strict.contains("Home NAS"))
    }

}
