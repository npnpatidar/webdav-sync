package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.ArchiveMetadata
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigSecrets
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.ImportResult
import com.webdavsync.sync.ImportedSecrets
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.ServerSecretContexts
import com.webdavsync.ui.ConfigArchiveUi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ConfigArchiveUiTest {

    private fun profile(
        id: String = "p1",
        name: String = "Home NAS",
        encryptedPassword: String = "",
        clientP12: String? = null,
        certPassword: String? = null,
        proxyType: String? = "HTTP",
        proxyPassword: String? = null,
    ) = ServerProfile(
        id = id,
        name = name,
        baseUrl = "https://dav.example.com/remote.php/dav/files/alice",
        username = "alice",
        encryptedPassword = encryptedPassword,
        encryptedClientP12 = clientP12,
        encryptedClientCertPassword = certPassword,
        proxyType = proxyType,
        proxyHost = if (proxyType != null) "proxy.internal" else null,
        proxyPort = if (proxyType != null) 8080 else null,
        encryptedProxyPassword = proxyPassword,
    )

    private fun rule(id: String = "r1", name: String = "Photos", encryptedPassphrase: String = "") = FolderRule(
        id = id,
        profileId = "p1",
        name = name,
        localTreeUri = "content://tree/primary%3APhotos",
        localLabel = "Photos",
        remotePath = "photos",
        encryptedPassphrase = encryptedPassphrase,
    )

    @Test
    fun validatesPassphraseLengthNfcAndConfirmation() {
        assertNotNull(ConfigArchiveUi.validateImportPassphrase(""))
        assertNotNull(ConfigArchiveUi.validateImportPassphrase("   "))
        assertNotNull(ConfigArchiveUi.validateImportPassphrase("short"))
        assertNotNull(ConfigArchiveUi.validateImportPassphrase("x".repeat(ConfigArchive.MAX_PASSPHRASE_CHARS + 1)))
        assertNull(ConfigArchiveUi.validateImportPassphrase("correct horse battery staple"))

        val nfc = "passcaf\u00e9word"
        val nfd = "passcafe\u0301word"
        assertEquals(ConfigArchiveUi.normalizePassphrase(nfc), ConfigArchiveUi.normalizePassphrase(nfd))
        assertNull(ConfigArchiveUi.validateImportPassphrase(nfc))
        assertNull(ConfigArchiveUi.validateNewPassphrase(nfc, nfd))
        assertNotNull(ConfigArchiveUi.validateNewPassphrase(nfc, "different pass"))
        assertNotNull(ConfigArchiveUi.validateNewPassphrase("valid passphrase", ""))
        assertNotNull(ConfigArchiveUi.validateNewPassphrase("short", "short"))
    }

    @Test
    fun buildsSafeExportFileNameAndChecksSizes() {
        assertEquals("webdav-sync-config-1234.json", ConfigArchiveUi.exportFileName(1234L))
        assertEquals("webdav-sync-config-0.json", ConfigArchiveUi.exportFileName(-9L))
        assertTrue(ConfigArchiveUi.isArchiveSizeAllowed(null))
        assertTrue(ConfigArchiveUi.isArchiveSizeAllowed(0L))
        assertTrue(ConfigArchiveUi.isArchiveSizeAllowed(ConfigArchive.MAX_ARCHIVE_BYTES.toLong()))
        assertFalse(ConfigArchiveUi.isArchiveSizeAllowed(ConfigArchive.MAX_ARCHIVE_BYTES + 1L))
        assertFalse(ConfigArchiveUi.isArchiveSizeAllowed(-1L))
        assertEquals("My Backup.json", ConfigArchiveUi.defaultDisplayName("content://docs/My%20Backup.json"))
        assertNull(ConfigArchiveUi.defaultDisplayName(null))
    }

    @Test
    fun readArchiveBoundedAcceptsUpToLimitAndRejectsOversizedBeforeBuffering() {
        val data = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(data, ConfigArchiveUi.readArchiveBounded(ByteArrayInputStream(data), maxBytes = 4))
        assertArrayEquals(data, ConfigArchiveUi.readArchiveBounded(ByteArrayInputStream(data)))
        try {
            ConfigArchiveUi.readArchiveBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)), maxBytes = 4)
            throw AssertionError("expected oversized archive error")
        } catch (e: ConfigArchiveException) {
            assertEquals(ConfigArchiveError.OVERSIZED_ARCHIVE, e.error)
            assertFalse(e.message.orEmpty().contains("5"))
        }
    }

    @Test
    fun collectsReadableSecretsWithExactContextsAndWarnsWithoutLeaks() {
        val state = ConfigState(
            profiles = listOf(
                profile(
                    id = "p1",
                    encryptedPassword = "encP1Pass",
                    clientP12 = "encP1P12",
                    certPassword = "encP1CertPw",
                    proxyType = "HTTP",
                    proxyPassword = "encP1Proxy",
                ),
                profile(id = "p2", name = "Broken", encryptedPassword = "encP2Pass"),
                profile(
                    id = "p3",
                    name = "No Proxy",
                    proxyType = null,
                    proxyPassword = "encP3ProxyIgnored",
                ),
            ),
            rules = listOf(
                rule(id = "r1", name = "Photos", encryptedPassphrase = "encR1Pass"),
                rule(id = "r2", name = "Broken Rule", encryptedPassphrase = "encR2Pass"),
            ),
        )
        val values = mapOf(
            "encP1Pass" to "server-secret-pass",
            "encP1P12" to "client-p12-base64-secret",
            "encP1CertPw" to "client-cert-secret",
            "encP1Proxy" to "proxy-secret",
            "encR1Pass" to "rule-secret-passphrase",
        )
        val calls = mutableListOf<Pair<String, String>>()
        val collection = ConfigArchiveUi.collectSecretsForExport(state) { encoded, context ->
            calls += encoded to context
            if (encoded == "encP2Pass" || encoded == "encR2Pass") {
                throw IllegalStateException("keystore unavailable")
            }
            values.getValue(encoded)
        }
        assertEquals("server-secret-pass", collection.secrets.profilePasswords["p1"])
        assertEquals("client-p12-base64-secret", collection.secrets.profileClientP12["p1"])
        assertEquals("client-cert-secret", collection.secrets.profileClientCertPasswords["p1"])
        assertEquals("proxy-secret", collection.secrets.profileProxyPasswords["p1"])
        assertEquals("rule-secret-passphrase", collection.secrets.rulePassphrases["r1"])
        assertFalse(collection.secrets.profilePasswords.containsKey("p2"))
        assertFalse(collection.secrets.profilePasswords.containsKey("p3"))
        assertFalse(collection.secrets.profileProxyPasswords.containsKey("p3"))
        assertFalse(collection.secrets.rulePassphrases.containsKey("r2"))
        assertTrue(collection.secrets.profileProxyPasswords.containsKey("p1"))
        assertEquals(5, collection.includedCount)
        assertTrue(
            calls.contains("encP1Pass" to ServerSecretContexts.password("p1")),
        )
        assertTrue(calls.contains("encP1P12" to ServerSecretContexts.clientP12("p1")))
        assertTrue(calls.contains("encP1CertPw" to ServerSecretContexts.clientCertPassword("p1")))
        assertTrue(calls.contains("encP1Proxy" to ServerSecretContexts.proxyPassword("p1")))
        assertTrue(calls.contains("encR1Pass" to ConfigArchiveUi.rulePassphraseContext("r1")))
        assertEquals("rule:r1:passphrase", ConfigArchiveUi.rulePassphraseContext("r1"))
        assertEquals(2, collection.warnings.size)
        val joined = collection.warnings.joinToString("\n")
        assertTrue(joined.contains("Broken"))
        assertTrue(joined.contains("Broken Rule"))
        listOf(
            "server-secret-pass", "client-p12-base64-secret", "client-cert-secret",
            "proxy-secret", "rule-secret-passphrase", "encP1Pass", "encP2Pass", "encR2Pass",
        ).forEach { secret ->
            assertFalse("warning leaked $secret", joined.contains(secret))
        }
    }

    @Test
    fun reencryptsImportedSecretsWithExactContextsAndClearsOldFields() {
        val state = ConfigState(
            profiles = listOf(
                profile(
                    id = "p1",
                    encryptedPassword = "old-cipher",
                    clientP12 = "old-p12",
                    certPassword = "old-cert-pw",
                    proxyPassword = "old-proxy-pw",
                ),
            ),
            rules = listOf(rule(id = "r1", encryptedPassphrase = "old-rule-pass")),
        )
        val secrets = ImportedSecrets(
            profilePasswords = mapOf("p1" to "plain-password"),
            profileClientP12 = mapOf("p1" to "plain-p12"),
            profileClientCertPasswords = mapOf("p1" to "plain-cert-password"),
            profileProxyPasswords = mapOf("p1" to "plain-proxy-password"),
            rulePassphrases = mapOf("r1" to "plain-rule-passphrase"),
        )
        val calls = mutableListOf<Pair<String, String>>()
        val result = ConfigArchiveUi.reencryptImportedSecrets(state, secrets) { plain, context ->
            calls += plain to context
            "enc($context)"
        }
        val p = result.state.profiles.single()
        assertEquals("enc(profile:p1:password)", p.encryptedPassword)
        assertEquals("enc(profile:p1:client-p12)", p.encryptedClientP12)
        assertEquals("enc(profile:p1:client-cert-password)", p.encryptedClientCertPassword)
        assertEquals("enc(profile:p1:proxy-password)", p.encryptedProxyPassword)
        assertEquals("enc(rule:r1:passphrase)", result.state.rules.single().encryptedPassphrase)
        assertTrue(
            calls.contains("plain-password" to ServerSecretContexts.password("p1")),
        )
        assertTrue(calls.contains("plain-p12" to ServerSecretContexts.clientP12("p1")))
        assertTrue(calls.contains("plain-cert-password" to ServerSecretContexts.clientCertPassword("p1")))
        assertTrue(calls.contains("plain-proxy-password" to ServerSecretContexts.proxyPassword("p1")))
        assertTrue(calls.contains("plain-rule-passphrase" to "rule:r1:passphrase"))
        assertEquals(5, result.encryptedCount)
        assertEquals(0, result.failedCount)
        assertTrue(result.warnings.isEmpty())
        val rendered = result.state.toString()
        listOf("plain-password", "plain-p12", "plain-cert-password", "plain-proxy-password", "plain-rule-passphrase")
            .forEach { assertFalse(rendered.contains(it)) }
    }

    @Test
    fun reencryptFailureNeverStoresPlaintextAndWarnsPerSecret() {
        val state = ConfigState(
            profiles = listOf(profile(id = "p1", name = "Home NAS")),
            rules = listOf(rule(id = "r1", name = "Photos")),
        )
        val secrets = ImportedSecrets(
            profilePasswords = mapOf("p1" to "secret-profile-pw"),
            profileProxyPasswords = mapOf("p1" to "secret-proxy-pw"),
            rulePassphrases = mapOf("r1" to "secret-rule-pass"),
        )
        val result = ConfigArchiveUi.reencryptImportedSecrets(state, secrets) { plain, context ->
            if (plain == "secret-profile-pw") return@reencryptImportedSecrets ""
            if (plain == "secret-proxy-pw") throw IllegalStateException("keystore error")
            "enc($context)"
        }
        val p = result.state.profiles.single()
        assertEquals("", p.encryptedPassword)
        assertNull(p.encryptedProxyPassword)
        assertEquals("enc(rule:r1:passphrase)", result.state.rules.single().encryptedPassphrase)
        assertEquals(1, result.encryptedCount)
        assertEquals(2, result.failedCount)
        assertEquals(2, result.warnings.size)
        val rendered = result.state.toString() + result.warnings.joinToString("\n")
        assertFalse(rendered.contains("secret-profile-pw"))
        assertFalse(rendered.contains("secret-proxy-pw"))
        assertFalse(rendered.contains("secret-rule-pass"))
        assertTrue(result.warnings.any { it.contains("Home NAS") })
        assertTrue(result.warnings.any { it.contains("re-enter") })
    }

    @Test
    fun applyImportedConfigPreservesLocalOnlyState() {
        val localLog = SyncLogEntry("log1", 10L, "Title", "Message", true)
        val current = AppState(
            profiles = listOf(profile(id = "old")),
            rules = listOf(rule(id = "old")),
            settings = AppSettings(scheduleHours = 4),
            syncedFiles = emptyList(),
            logs = listOf(localLog),
            lastSeenLogId = "log1",
            corruptKeys = listOf("logs"),
            storeReset = true,
        )
        val imported = ConfigState(
            profiles = listOf(profile(id = "p1")),
            rules = listOf(rule(id = "r1")),
            settings = AppSettings(hideNotificationContent = true),
            syncedFiles = listOf(
                SyncedFileRecord(
                    localUri = "content://doc/1",
                    ruleId = "r1",
                    relativePath = "a.txt",
                    syncedAtEpochMs = 5L,
                    direction = "UPLOAD",
                ),
            ),
        )
        val applied = ConfigArchiveUi.applyImportedConfig(current, imported)
        assertEquals(imported.profiles, applied.profiles)
        assertEquals(imported.rules, applied.rules)
        assertEquals(imported.settings, applied.settings)
        assertEquals(imported.syncedFiles, applied.syncedFiles)
        assertEquals(listOf(localLog), applied.logs)
        assertEquals("log1", applied.lastSeenLogId)
        assertEquals(listOf("logs"), applied.corruptKeys)
        assertTrue(applied.storeReset)
    }

    @Test
    fun encryptedArchiveRoundTripDrivesExportImportSummaryAndSecrets() {
        val state = ConfigState(
            profiles = listOf(profile(id = "p1", name = "Home NAS")),
            rules = listOf(rule(id = "r1", name = "Photos")),
            settings = AppSettings(hideNotificationContent = true),
            syncedFiles = listOf(
                SyncedFileRecord(
                    localUri = "content://doc/1",
                    ruleId = "r1",
                    relativePath = "a.txt",
                    syncedAtEpochMs = 5L,
                    direction = "UPLOAD",
                ),
            ),
        )
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p1" to "server-password"),
            rulePassphrases = mapOf("r1" to "rule-passphrase"),
        )
        val createdAt = 1_700_000_000_000L
        val archive = ConfigArchive.export(
            state = state,
            passphrase = "correct horse battery staple",
            includeSecrets = true,
            secrets = secrets,
            createdAtEpochMs = createdAt,
            appVersion = "0.7.0",
        )
        val exportSummary = ConfigArchiveUi.summarizeExport(
            state,
            includeSecrets = true,
            collection = ConfigArchiveUi.SecretCollection(secrets),
        )
        assertEquals(1, exportSummary.profileCount)
        assertEquals(1, exportSummary.ruleCount)
        assertEquals(1, exportSummary.syncedRecordCount)
        assertEquals(2, exportSummary.includedSecretCount)
        assertTrue(exportSummary.lines().any { it.contains("2 saved secret") })
        assertTrue(exportSummary.headline().contains("Configuration exported"))

        val result = ConfigArchive.importArchive(
            archive = archive,
            passphrase = "correct horse battery staple",
            existing = ConfigState(settings = AppSettings(hideNotificationContent = true)),
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.FAIL),
        )
        val reencrypted = ConfigArchiveUi.reencryptImportedSecrets(result.state, result.secrets) { _, context ->
            "enc($context)"
        }
        val importSummary = ConfigArchiveUi.summarizeImport(
            result,
            reencrypted,
            MergeConflictPolicy.FAIL,
        )
        assertEquals(ImportMode.MERGE, importSummary.mode)
        assertEquals(MergeConflictPolicy.FAIL, importSummary.conflictPolicy)
        assertEquals(1, importSummary.profileCount)
        assertEquals(1, importSummary.ruleCount)
        assertEquals(1, importSummary.syncedRecordCount)
        assertTrue(importSummary.archiveHadSecrets)
        assertEquals(2, importSummary.reencryptedSecretCount)
        assertEquals(0, importSummary.failedSecretCount)
        assertTrue(importSummary.lines().any { it.contains("2 encrypted") })
        assertTrue(reencrypted.state.settings.hideNotificationContent)
        assertEquals(
            "enc(profile:p1:password)",
            reencrypted.state.profiles.single().encryptedPassword,
        )
        assertEquals(
            "enc(rule:r1:passphrase)",
            reencrypted.state.rules.single().encryptedPassphrase,
        )
    }

    @Test
    fun summariesListCountsSkippedReplacedWarningsAndMissingSecretsNote() {
        val summary = ConfigArchiveUi.summarizeExport(
            ConfigState(),
            includeSecrets = false,
            collection = null,
        )
        assertTrue(summary.lines().contains(ConfigArchiveUi.SECRETS_NOT_INCLUDED_NOTE))

        val result = ImportResult(
            state = ConfigState(
                profiles = listOf(profile(id = "p1")),
                rules = listOf(rule(id = "r1")),
            ),
            secrets = ImportedSecrets(),
            metadata = ArchiveMetadata(
                format = ConfigArchive.FORMAT,
                formatVersion = ConfigArchive.FORMAT_VERSION,
                payloadSchemaVersion = ConfigArchive.PAYLOAD_SCHEMA_VERSION,
                kdfIterations = ConfigArchive.KDF_DEFAULT_ITERATIONS,
                createdAtEpochMs = 1L,
                appVersion = "0.7.0",
                secretIncluded = false,
            ),
            mode = ImportMode.MERGE,
            skippedProfileIds = setOf("old-p"),
            skippedRuleIds = setOf("old-r"),
            replacedProfileIds = setOf("replaced-p"),
            replacedRuleIds = setOf("replaced-r"),
            warnings = listOf("Account mismatch rule skipped"),
        )
        val importSummary = ConfigArchiveUi.summarizeImport(
            result,
            reencrypt = null,
            conflictPolicy = MergeConflictPolicy.SKIP_EXISTING,
        )
        assertEquals(MergeConflictPolicy.SKIP_EXISTING, importSummary.conflictPolicy)
        assertEquals(listOf("old-p"), importSummary.skippedProfileIds)
        assertEquals(listOf("old-r"), importSummary.skippedRuleIds)
        assertEquals(listOf("replaced-p"), importSummary.replacedProfileIds)
        assertEquals(listOf("replaced-r"), importSummary.replacedRuleIds)
        val lines = importSummary.lines()
        assertTrue(lines.any { it.contains("old-p") && it.contains("Skipped existing servers") })
        assertTrue(lines.any { it.contains("old-r") && it.contains("Skipped existing folder rules") })
        assertTrue(lines.any { it.contains("replaced-p") && it.contains("Replaced existing servers") })
        assertTrue(lines.any { it.contains("replaced-r") && it.contains("Replaced existing folder rules") })
        assertTrue(lines.contains(ConfigArchiveUi.SECRETS_NOT_INCLUDED_NOTE))
        assertTrue(lines.any { it.contains("Warnings:") })
        assertTrue(lines.any { it.contains("Account mismatch rule skipped") })
    }

    @Test
    fun importModeConflictDescriptionsAndConfirmationFlags() {
        val defaults = ConfigArchiveUi.defaultImportOptions()
        assertEquals(ImportMode.MERGE, defaults.mode)
        assertEquals(MergeConflictPolicy.FAIL, defaults.conflictPolicy)
        assertFalse(ConfigArchiveUi.requiresExplicitConfirmation(ImportMode.MERGE, MergeConflictPolicy.FAIL))
        assertFalse(ConfigArchiveUi.requiresExplicitConfirmation(ImportMode.MERGE, MergeConflictPolicy.SKIP_EXISTING))
        assertTrue(
            ConfigArchiveUi.requiresExplicitConfirmation(
                ImportMode.MERGE,
                MergeConflictPolicy.REPLACE_EXISTING,
            ),
        )
        assertTrue(ConfigArchiveUi.requiresExplicitConfirmation(ImportMode.REPLACE, MergeConflictPolicy.FAIL))
        assertNull(ConfigArchiveUi.confirmationTitle(ImportMode.MERGE, MergeConflictPolicy.FAIL))
        assertEquals(
            ConfigArchiveUi.MERGE_REPLACE_CONFIRMATION_TITLE,
            ConfigArchiveUi.confirmationTitle(ImportMode.MERGE, MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertEquals(
            ConfigArchiveUi.REPLACE_CONFIRMATION_TITLE,
            ConfigArchiveUi.confirmationTitle(ImportMode.REPLACE, MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertNotNull(ConfigArchiveUi.confirmationMessage(ImportMode.REPLACE, MergeConflictPolicy.FAIL))

        val replaceOptions = ConfigArchiveUi.optionsFor(ImportMode.REPLACE, MergeConflictPolicy.SKIP_EXISTING)
        assertEquals(ImportMode.REPLACE, replaceOptions.mode)
        assertEquals(MergeConflictPolicy.FAIL, replaceOptions.conflictPolicy)
        val mergeOptions = ConfigArchiveUi.optionsFor(ImportMode.MERGE, MergeConflictPolicy.SKIP_EXISTING)
        assertEquals(MergeConflictPolicy.SKIP_EXISTING, mergeOptions.conflictPolicy)
        assertTrue(ConfigArchiveUi.conflictPolicyApplies(ImportMode.MERGE))
        assertFalse(ConfigArchiveUi.conflictPolicyApplies(ImportMode.REPLACE))
        ImportMode.entries.forEach {
            assertTrue(ConfigArchiveUi.importModeLabel(it).isNotBlank())
            assertTrue(ConfigArchiveUi.importModeDescription(it).isNotBlank())
        }
        MergeConflictPolicy.entries.forEach {
            assertTrue(ConfigArchiveUi.conflictPolicyLabel(it).isNotBlank())
            assertTrue(ConfigArchiveUi.conflictPolicyDescription(it).isNotBlank())
        }
        assertTrue(ConfigArchiveUi.importChoiceSummary(ImportMode.MERGE, MergeConflictPolicy.FAIL).contains("Merge"))
    }

    @Test
    fun pendingExportStateSurvivesRotationWithoutRelaunchingPicker() {
        val summary = ConfigArchiveUi.ExportSummary(
            profileCount = 2,
            ruleCount = 3,
            syncedRecordCount = 4,
            includeSecretsRequested = false,
            includedSecretCount = 0,
        )
        val (encrypting, started) = ConfigArchiveUi.startConfigExport(ConfigArchiveUi.ConfigExportState())
        assertTrue(started)
        assertEquals(ConfigArchiveUi.ExportPhase.ENCRYPTING, encrypting.phase)
        assertTrue(encrypting.busy)
        val (again, startedAgain) = ConfigArchiveUi.startConfigExport(encrypting)
        assertFalse(startedAgain)
        assertEquals(encrypting, again)

        val bytes = "encrypted-archive".toByteArray()
        val awaiting = ConfigArchiveUi.finishConfigExportEncryption(encrypting, bytes, 1234L, summary)
        assertEquals(ConfigArchiveUi.ExportPhase.AWAITING_LOCATION, awaiting.phase)
        assertNotNull(awaiting.pending)
        assertEquals(ConfigArchiveUi.exportFileName(1234L), awaiting.pending!!.fileName)
        assertArrayEquals(bytes, awaiting.pending!!.bytes)
        assertEquals(summary, awaiting.pending!!.summary)

        val (fileName, pickerOpen) = ConfigArchiveUi.beginConfigExportPickerLaunch(awaiting)
        assertEquals(ConfigArchiveUi.exportFileName(1234L), fileName)
        assertEquals(ConfigArchiveUi.ExportPhase.PICKER_OPEN, pickerOpen.phase)
        // Rotation recomposes Settings while the SAF picker is open: no second launch.
        val (secondFileName, stillOpen) = ConfigArchiveUi.beginConfigExportPickerLaunch(pickerOpen)
        assertNull(secondFileName)
        assertEquals(ConfigArchiveUi.ExportPhase.PICKER_OPEN, stillOpen.phase)

        val (written, writing) = ConfigArchiveUi.beginConfigExportWrite(stillOpen)
        assertNotNull(written)
        assertEquals(ConfigArchiveUi.ExportPhase.WRITING, writing.phase)
        val succeeded = ConfigArchiveUi.configExportWriteSucceeded(writing, written!!)
        assertEquals(ConfigArchiveUi.ExportPhase.IDLE, succeeded.phase)
        assertNull(succeeded.pending)
        assertEquals(summary.headline(), succeeded.message)
        assertEquals(summary, succeeded.summary)
        assertEquals(ConfigArchiveUi.EXPORT_CANCELLED_MESSAGE, ConfigArchiveUi.cancelConfigExport(writing).message)
        assertEquals(ConfigArchiveUi.EXPORT_WRITE_ERROR_MESSAGE, ConfigArchiveUi.configExportWriteFailed(writing, written).message)

        assertNull(ConfigArchiveUi.preparePendingConfigExport(ByteArray(0), 1L, summary))
        val tooLarge = ConfigArchiveUi.preparePendingConfigExport(
            ByteArray(ConfigArchive.MAX_ARCHIVE_BYTES + 1),
            1L,
            summary,
        )
        assertNull(tooLarge)
        val emptyFailure = ConfigArchiveUi.finishConfigExportEncryption(encrypting, ByteArray(0), 1L, summary)
        assertEquals(ConfigArchiveUi.ExportPhase.IDLE, emptyFailure.phase)
        assertEquals(ConfigArchiveUi.EXPORT_TOO_LARGE_MESSAGE, emptyFailure.message)
        assertNull(ConfigArchiveUi.dismissExportSummary(succeeded).summary)
        assertNull(ConfigArchiveUi.clearExportMessage(succeeded).message)
    }

    @Test
    fun pendingImportStateCoversReadApplyFailureRetryAndCancel() {
        val initial = ConfigArchiveUi.ConfigImportState()
        assertFalse(initial.dialogVisible)
        val (reading, started) = ConfigArchiveUi.startConfigImportRead(initial)
        assertTrue(started)
        assertEquals(ConfigArchiveUi.ImportPhase.READING, reading.phase)
        assertEquals("Reading configuration file…", ConfigArchiveUi.importProgressLabel(reading))
        val (again, startedAgain) = ConfigArchiveUi.startConfigImportRead(reading)
        assertFalse(startedAgain)
        assertEquals(reading, again)

        val bytes = "archive-bytes".toByteArray()
        val ready = ConfigArchiveUi.finishConfigImportRead(reading, bytes, "Backup.json")
        assertEquals(ConfigArchiveUi.ImportPhase.READY, ready.phase)
        assertTrue(ready.dialogVisible)
        assertEquals("Backup.json", ready.pending!!.displayLabel)
        assertArrayEquals(bytes, ready.pending!!.bytes)

        val (importing, applying) = ConfigArchiveUi.startConfigImportApply(ready)
        assertTrue(applying)
        assertEquals(ConfigArchiveUi.ImportPhase.IMPORTING, importing.phase)
        assertTrue(importing.dialogVisible)
        assertTrue(importing.busy)
        assertEquals("Decrypting and importing configuration…", ConfigArchiveUi.importProgressLabel(importing))

        val failed = ConfigArchiveUi.failConfigImportApply(importing, "Wrong passphrase or modified file.")
        assertEquals(ConfigArchiveUi.ImportPhase.READY, failed.phase)
        assertEquals("Wrong passphrase or modified file.", failed.message)
        assertNotNull(failed.pending)
        assertTrue(failed.dialogVisible)

        val (retry, retryStarted) = ConfigArchiveUi.startConfigImportApply(failed)
        assertTrue(retryStarted)
        val summary = ConfigArchiveUi.ImportSummary(
            mode = ImportMode.MERGE,
            conflictPolicy = MergeConflictPolicy.FAIL,
            profileCount = 1,
            ruleCount = 1,
            syncedRecordCount = 0,
            skippedProfileIds = emptyList(),
            skippedRuleIds = emptyList(),
            replacedProfileIds = emptyList(),
            replacedRuleIds = emptyList(),
            warnings = emptyList(),
            archiveHadSecrets = false,
            reencryptedSecretCount = 0,
            failedSecretCount = 0,
        )
        val finished = ConfigArchiveUi.finishConfigImportApply(retry, summary)
        assertEquals(ConfigArchiveUi.ImportPhase.IDLE, finished.phase)
        assertNull(finished.pending)
        assertEquals(summary, finished.summary)
        assertEquals(summary.headline(), finished.message)
        assertFalse(finished.dialogVisible)
        assertNull(ConfigArchiveUi.dismissImportSummary(finished).summary)
        assertNull(ConfigArchiveUi.clearImportMessage(finished).message)
        assertEquals(
            ConfigArchiveUi.IMPORT_CANCELLED_MESSAGE,
            ConfigArchiveUi.cancelConfigImport(ready).message,
        )
        assertNull(ConfigArchiveUi.cancelConfigImport(ready).pending)
        assertEquals(
            ConfigArchiveUi.IMPORT_READ_ERROR_MESSAGE,
            ConfigArchiveUi.failConfigImportRead(reading, ConfigArchiveUi.IMPORT_READ_ERROR_MESSAGE).message,
        )
        val emptyImport = ConfigArchiveUi.preparePendingConfigImport(ByteArray(0))
        assertNotNull(emptyImport)
        assertEquals(0, emptyImport!!.sizeBytes)
        assertTrue(
            ConfigArchiveUi.archiveErrorMessage(
                ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, ""),
            ).isNotBlank(),
        )
        assertEquals(
            "Safe error",
            ConfigArchiveUi.archiveErrorMessage(ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, "Safe error")),
        )
    }
}
