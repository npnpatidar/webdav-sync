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
        localTreeUri = "content://tree/primary%3APhotos-$id",
        localLabel = "Photos $id",
        remotePath = "photos/$id",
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

    @Test
    fun passphraseValidationMatchesRawAndNfcEngineBounds() {
        // Raw string over MAX must be rejected even when NFC normalization is shorter.
        val rawTooLongNfd = "a\u0301".repeat((ConfigArchive.MAX_PASSPHRASE_CHARS / 2) + 1)
        assertTrue(rawTooLongNfd.length > ConfigArchive.MAX_PASSPHRASE_CHARS)
        assertTrue(ConfigArchiveUi.normalizePassphrase(rawTooLongNfd).length <= ConfigArchive.MAX_PASSPHRASE_CHARS)
        assertNotNull(ConfigArchiveUi.validateImportPassphrase(rawTooLongNfd))
        assertNotNull(ConfigArchiveUi.validateNewPassphrase(rawTooLongNfd, rawTooLongNfd))

        // Raw under MAX but NFC expansion over MAX must also be rejected.
        val nfcTooLong = "\u0344" + "a".repeat(ConfigArchive.MAX_PASSPHRASE_CHARS - 1)
        assertEquals(ConfigArchive.MAX_PASSPHRASE_CHARS, nfcTooLong.length)
        assertTrue(ConfigArchiveUi.normalizePassphrase(nfcTooLong).length > ConfigArchive.MAX_PASSPHRASE_CHARS)
        assertNotNull(ConfigArchiveUi.validateImportPassphrase(nfcTooLong))

        // Engine and UI agree on these rejected passphrases.
        val state = ConfigState(profiles = listOf(profile()))
        for (candidate in listOf(rawTooLongNfd, nfcTooLong)) {
            val uiError = ConfigArchiveUi.validateImportPassphrase(candidate)
            assertNotNull(uiError)
            try {
                ConfigArchive.export(state, candidate)
                throw AssertionError("engine accepted passphrase rejected by UI")
            } catch (e: ConfigArchiveException) {
                assertEquals(ConfigArchiveError.INVALID_PASSPHRASE, e.error)
            }
        }
        assertNull(ConfigArchiveUi.validateImportPassphrase("valid passphrase"))
    }

    @Test
    fun defaultDisplayNameDecodesPercentButNeverFormPlus() {
        assertEquals("My Backup+final.json", ConfigArchiveUi.defaultDisplayName("content://docs/My%20Backup+final.json"))
        assertEquals("a+b", ConfigArchiveUi.defaultDisplayName("content://docs/a+b"))
        assertEquals("café.json", ConfigArchiveUi.defaultDisplayName("content://docs/caf%C3%A9.json"))
        assertEquals("100%.json", ConfigArchiveUi.defaultDisplayName("content://docs/100%.json"))
        assertEquals("bad%2.json", ConfigArchiveUi.defaultDisplayName("content://docs/bad%2.json"))
        assertNull(ConfigArchiveUi.defaultDisplayName("content://docs/"))
    }

    @Test
    fun mergeReencryptPreservesRetainedAndSkippedSecretsAndUpdatesNewOnly() {
        val existing = ConfigState(
            profiles = listOf(
                profile(
                    id = "p1",
                    name = "Existing",
                    encryptedPassword = "LOCAL_P1_PW",
                    clientP12 = "LOCAL_P1_P12",
                    certPassword = "LOCAL_P1_CERT",
                    proxyPassword = "LOCAL_P1_PROXY",
                ),
                profile(id = "p2", name = "Untouched", encryptedPassword = "LOCAL_P2_PW"),
            ),
            rules = listOf(
                rule(id = "r1", name = "Existing rule", encryptedPassphrase = "LOCAL_R1_PASS"),
                rule(id = "r2", name = "Untouched rule", encryptedPassphrase = "LOCAL_R2_PASS"),
            ),
        )
        val incoming = ConfigState(
            profiles = listOf(
                profile(id = "p1", name = "Archive P1"),
                profile(id = "p3", name = "New P3"),
            ),
            rules = listOf(
                rule(id = "r1", name = "Archive R1"),
                rule(id = "r3", name = "New R3"),
            ),
        )
        val archive = ConfigArchive.export(
            state = incoming,
            passphrase = "correct horse battery staple",
            includeSecrets = true,
            secrets = ConfigSecrets(
                profilePasswords = mapOf("p1" to "arch-p1", "p3" to "arch-p3"),
                rulePassphrases = mapOf("r1" to "arch-r1", "r3" to "arch-r3"),
            ),
        )
        // SKIP_EXISTING: p1/r1 skipped, p2/r2 untouched, p3/r3 added.
        val skipped = ConfigArchive.importArchive(
            archive = archive,
            passphrase = "correct horse battery staple",
            existing = existing,
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.SKIP_EXISTING),
        )
        assertEquals(setOf("p1"), skipped.skippedProfileIds)
        assertEquals(setOf("r1"), skipped.skippedRuleIds)
        assertEquals(setOf("p3"), skipped.secrets.profilePasswords.keys)
        assertEquals(setOf("r3"), skipped.secrets.rulePassphrases.keys)
        val reSkipped = ConfigArchiveUi.reencryptImportedSecrets(skipped.state, skipped.secrets) { _, context ->
            "enc($context)"
        }
        val byId = reSkipped.state.profiles.associateBy { it.id }
        assertEquals("LOCAL_P1_PW", byId.getValue("p1").encryptedPassword)
        assertEquals("LOCAL_P1_P12", byId.getValue("p1").encryptedClientP12)
        assertEquals("LOCAL_P1_CERT", byId.getValue("p1").encryptedClientCertPassword)
        assertEquals("LOCAL_P1_PROXY", byId.getValue("p1").encryptedProxyPassword)
        assertEquals("LOCAL_P2_PW", byId.getValue("p2").encryptedPassword)
        assertEquals("enc(profile:p3:password)", byId.getValue("p3").encryptedPassword)
        val rulesById = reSkipped.state.rules.associateBy { it.id }
        assertEquals("LOCAL_R1_PASS", rulesById.getValue("r1").encryptedPassphrase)
        assertEquals("LOCAL_R2_PASS", rulesById.getValue("r2").encryptedPassphrase)
        assertEquals("enc(rule:r3:passphrase)", rulesById.getValue("r3").encryptedPassphrase)
        assertEquals(2, reSkipped.encryptedCount)

        // REPLACE_EXISTING: p1/r1 replaced (blank archive fields get new secrets),
        // p2/r2 untouched retain local ciphertext, p3/r3 added get new secrets.
        val replaced = ConfigArchive.importArchive(
            archive = archive,
            passphrase = "correct horse battery staple",
            existing = existing,
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertEquals(setOf("p1"), replaced.replacedProfileIds)
        assertEquals(setOf("r1"), replaced.replacedRuleIds)
        val reReplaced = ConfigArchiveUi.reencryptImportedSecrets(replaced.state, replaced.secrets) { _, context ->
            "enc($context)"
        }
        val replacedById = reReplaced.state.profiles.associateBy { it.id }
        assertEquals("enc(profile:p1:password)", replacedById.getValue("p1").encryptedPassword)
        assertEquals("LOCAL_P2_PW", replacedById.getValue("p2").encryptedPassword)
        assertEquals("enc(profile:p3:password)", replacedById.getValue("p3").encryptedPassword)
        val replacedRules = reReplaced.state.rules.associateBy { it.id }
        assertEquals("enc(rule:r1:passphrase)", replacedRules.getValue("r1").encryptedPassphrase)
        assertEquals("LOCAL_R2_PASS", replacedRules.getValue("r2").encryptedPassphrase)
        assertEquals("enc(rule:r3:passphrase)", replacedRules.getValue("r3").encryptedPassphrase)
    }

    @Test
    fun importWithoutSecretsPreservesRetainedSecretsAndClearsReplacedEntries() {
        val existing = ConfigState(
            profiles = listOf(
                profile(id = "p1", name = "Replaced", encryptedPassword = "OLD_REPLACED_PW"),
                profile(id = "p2", name = "Retained", encryptedPassword = "OLD_RETAINED_PW", clientP12 = "OLD_RETAINED_P12"),
            ),
            rules = listOf(
                rule(id = "r1", name = "Replaced rule", encryptedPassphrase = "OLD_REPLACED_PASS"),
                rule(id = "r2", name = "Retained rule", encryptedPassphrase = "OLD_RETAINED_PASS"),
            ),
        )
        val incoming = ConfigState(
            profiles = listOf(
                profile(id = "p1", name = "Archive replaced"),
                profile(id = "p3", name = "Archive added"),
            ),
            rules = listOf(
                rule(id = "r1", name = "Archive replaced rule"),
                rule(id = "r3", name = "Archive added rule"),
            ),
        )
        val archive = ConfigArchive.export(
            state = incoming,
            passphrase = "correct horse battery staple",
            includeSecrets = false,
            secrets = ConfigSecrets(profilePasswords = mapOf("p1" to "should-not-export")),
        )
        val result = ConfigArchive.importArchive(
            archive = archive,
            passphrase = "correct horse battery staple",
            existing = existing,
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertTrue(result.secrets.isEmpty())
        val reencrypted = ConfigArchiveUi.reencryptImportedSecrets(result.state, result.secrets) { _, _ ->
            throw AssertionError("no secrets should be encrypted")
        }
        val byId = reencrypted.state.profiles.associateBy { it.id }
        // Replaced p1 and added p3 have blank archive fields; untouched p2 keeps its secrets.
        assertEquals("", byId.getValue("p1").encryptedPassword)
        assertNull(byId.getValue("p1").encryptedClientP12)
        assertEquals("OLD_RETAINED_PW", byId.getValue("p2").encryptedPassword)
        assertEquals("OLD_RETAINED_P12", byId.getValue("p2").encryptedClientP12)
        assertEquals("", byId.getValue("p3").encryptedPassword)
        val rulesById = reencrypted.state.rules.associateBy { it.id }
        assertEquals("", rulesById.getValue("r1").encryptedPassphrase)
        assertEquals("OLD_RETAINED_PASS", rulesById.getValue("r2").encryptedPassphrase)
        assertEquals("", rulesById.getValue("r3").encryptedPassphrase)
    }

    @Test
    fun reencryptFailureOnReplacedEntryLeavesBlankWithoutPlaintextOrOldCipher() {
        val state = ConfigState(
            profiles = listOf(
                profile(id = "p1", name = "Replaced", encryptedPassword = "", clientP12 = null, proxyPassword = null),
                profile(id = "p2", name = "Retained", encryptedPassword = "OLD_RETAINED_PW"),
            ),
            rules = listOf(
                rule(id = "r1", name = "Replaced rule", encryptedPassphrase = ""),
                rule(id = "r2", name = "Retained rule", encryptedPassphrase = "OLD_RETAINED_PASS"),
            ),
        )
        val secrets = ImportedSecrets(
            profilePasswords = mapOf("p1" to "PLAINTEXT_P1"),
            profileProxyPasswords = mapOf("p1" to "PLAINTEXT_PROXY"),
            rulePassphrases = mapOf("r1" to "PLAINTEXT_RULE"),
        )
        val result = ConfigArchiveUi.reencryptImportedSecrets(state, secrets) { plain, _ ->
            if (plain == "PLAINTEXT_PROXY") "enc-proxy" else throw IllegalStateException("keystore")
        }
        val byId = result.state.profiles.associateBy { it.id }
        assertEquals("", byId.getValue("p1").encryptedPassword)
        assertEquals("enc-proxy", byId.getValue("p1").encryptedProxyPassword)
        assertEquals("OLD_RETAINED_PW", byId.getValue("p2").encryptedPassword)
        val rulesById = result.state.rules.associateBy { it.id }
        assertEquals("", rulesById.getValue("r1").encryptedPassphrase)
        assertEquals("OLD_RETAINED_PASS", rulesById.getValue("r2").encryptedPassphrase)
        assertEquals(1, result.encryptedCount)
        assertEquals(2, result.failedCount)
        val rendered = result.state.toString() + result.warnings.joinToString("\n")
        listOf("PLAINTEXT_P1", "PLAINTEXT_PROXY", "PLAINTEXT_RULE").forEach {
            assertFalse(rendered.contains(it))
        }
        assertTrue(result.warnings.any { it.contains("Replaced") })
    }

    @Test
    fun exportAndImportGenerationTokensIgnoreStaleCompletionsAndApplyPhaseIsNonCancellable() {
        val summary = ConfigArchiveUi.ExportSummary(
            profileCount = 1,
            ruleCount = 0,
            syncedRecordCount = 0,
            includeSecretsRequested = false,
            includedSecretCount = 0,
        )
        val (e1, started1) = ConfigArchiveUi.startConfigExport(ConfigArchiveUi.ConfigExportState())
        assertTrue(started1)
        assertEquals(1L, e1.generation)
        val cancelledExport = ConfigArchiveUi.cancelConfigExport(e1)
        assertEquals(ConfigArchiveUi.ExportPhase.IDLE, cancelledExport.phase)
        assertEquals(2L, cancelledExport.generation)
        val (e2, started2) = ConfigArchiveUi.startConfigExport(cancelledExport)
        assertTrue(started2)
        assertEquals(3L, e2.generation)
        // Stale encryption completion/failure/cancel from generation 1 or 2 ignored.
        assertEquals(
            e2,
            ConfigArchiveUi.finishConfigExportEncryption(
                e2, "bytes".toByteArray(), 1L, summary, expectedGeneration = 1L,
            ),
        )
        assertEquals(
            e2,
            ConfigArchiveUi.failConfigExport(e2, "old error", expectedGeneration = 2L),
        )
        assertEquals(
            e2,
            ConfigArchiveUi.cancelConfigExport(e2, expectedGeneration = 1L),
        )
        val awaiting = ConfigArchiveUi.finishConfigExportEncryption(
            e2, "bytes".toByteArray(), 1L, summary, expectedGeneration = 3L,
        )
        assertEquals(ConfigArchiveUi.ExportPhase.AWAITING_LOCATION, awaiting.phase)
        val (pending, pickerOpen) = ConfigArchiveUi.beginConfigExportPickerLaunch(awaiting)
        assertNotNull(pending)
        val (written, writing) = ConfigArchiveUi.beginConfigExportWrite(pickerOpen)
        assertNotNull(written)
        val newExport = ConfigArchiveUi.cancelConfigExport(writing)
        val (freshExport, freshStarted) = ConfigArchiveUi.startConfigExport(newExport)
        assertTrue(freshStarted)
        assertEquals(freshExport, ConfigArchiveUi.configExportWriteSucceeded(freshExport, written!!, expectedGeneration = 3L))

        val bytes = "archive-bytes".toByteArray()
        val (read1, readStarted) = ConfigArchiveUi.startConfigImportRead(ConfigArchiveUi.ConfigImportState())
        assertTrue(readStarted)
        assertEquals(1L, read1.generation)
        val cancelledRead = ConfigArchiveUi.cancelConfigImport(read1)
        assertEquals(ConfigArchiveUi.ImportPhase.IDLE, cancelledRead.phase)
        assertEquals(2L, cancelledRead.generation)
        val (read2, read2Started) = ConfigArchiveUi.startConfigImportRead(cancelledRead)
        assertTrue(read2Started)
        assertEquals(3L, read2.generation)
        // Stale read completion from generation 1 cannot overwrite the new read.
        assertEquals(
            read2,
            ConfigArchiveUi.finishConfigImportRead(
                read2, bytes, "old.json", expectedGeneration = 1L,
            ),
        )
        assertEquals(
            read2,
            ConfigArchiveUi.failConfigImportRead(read2, "old read failure", expectedGeneration = 1L),
        )
        val ready = ConfigArchiveUi.finishConfigImportRead(read2, bytes, "Backup.json", expectedGeneration = 3L)
        assertEquals(ConfigArchiveUi.ImportPhase.READY, ready.phase)
        val (importing, applyStarted) = ConfigArchiveUi.startConfigImportApply(ready)
        assertTrue(applyStarted)
        assertEquals(4L, importing.generation)
        val (applying, applyingStarted) = ConfigArchiveUi.beginConfigImportApplying(
            importing,
            expectedGeneration = importing.generation,
        )
        assertTrue(applyingStarted)
        assertEquals(ConfigArchiveUi.ImportPhase.APPLYING, applying.phase)
        assertTrue(applying.busy)
        assertTrue(applying.applying)
        assertTrue(applying.dialogVisible)
        assertEquals("Saving imported configuration…", ConfigArchiveUi.importProgressLabel(applying))
        // Stop/cancel is ignored during APPLYING (same state/gen, no clobber).
        val cancelIgnored = ConfigArchiveUi.cancelConfigImport(applying)
        assertEquals(applying, cancelIgnored)
        assertEquals(ConfigArchiveUi.ImportPhase.APPLYING, cancelIgnored.phase)
        // Stale apply failure/finish from older generations ignored.
        assertEquals(applying, ConfigArchiveUi.failConfigImportApply(applying, "old", expectedGeneration = 3L))
        assertEquals(applying, ConfigArchiveUi.finishConfigImportApply(applying, ConfigArchiveUi.ImportSummary(
            mode = ImportMode.REPLACE,
            conflictPolicy = null,
            profileCount = 0,
            ruleCount = 0,
            syncedRecordCount = 0,
            skippedProfileIds = emptyList(),
            skippedRuleIds = emptyList(),
            replacedProfileIds = emptyList(),
            replacedRuleIds = emptyList(),
            warnings = emptyList(),
            archiveHadSecrets = false,
            reencryptedSecretCount = 0,
            failedSecretCount = 0,
        ), expectedGeneration = 3L))
        // Cancel/restart before apply: stale completion from old apply ignored.
        val cancelledImport = ConfigArchiveUi.cancelConfigImport(importing)
        assertEquals(ConfigArchiveUi.ImportPhase.IDLE, cancelledImport.phase)
        assertEquals(5L, cancelledImport.generation)
        val readyAgain = ConfigArchiveUi.finishConfigImportRead(
            ConfigArchiveUi.startConfigImportRead(cancelledImport).first,
            bytes,
            "Backup.json",
        )
        val (newApplying, newStarted) = ConfigArchiveUi.startConfigImportApply(readyAgain)
        assertTrue(newStarted)
        assertEquals(7L, newApplying.generation)
        val importSummary = ConfigArchiveUi.ImportSummary(
            mode = ImportMode.MERGE,
            conflictPolicy = MergeConflictPolicy.FAIL,
            profileCount = 1,
            ruleCount = 0,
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
        assertEquals(
            newApplying,
            ConfigArchiveUi.finishConfigImportApply(newApplying, importSummary, expectedGeneration = importing.generation),
        )
        val finished = ConfigArchiveUi.finishConfigImportApply(
            newApplying,
            importSummary,
            expectedGeneration = newApplying.generation,
        )
        assertEquals(ConfigArchiveUi.ImportPhase.IDLE, finished.phase)
        assertEquals(importSummary, finished.summary)
    }

    @Test
    fun freshStateMergeKeepsConcurrentRecordUpdatesAndRetainedSecrets() {
        val incoming = ConfigState(
            profiles = listOf(profile(id = "p-new", name = "Imported")),
            rules = listOf(rule(id = "r-new", name = "Imported rule").copy(profileId = "p-new")),
        )
        val archive = ConfigArchive.export(
            state = incoming,
            passphrase = "correct horse battery staple",
            includeSecrets = true,
            secrets = ConfigSecrets(
                profilePasswords = mapOf("p-new" to "new-pass"),
                rulePassphrases = mapOf("r-new" to "new-rule-pass"),
            ),
        )
        val opened = ConfigArchive.openArchive(archive, "correct horse battery staple")
        val preEncrypted = ConfigArchiveUi.preEncryptImportedSecrets(opened.secrets) { _, context ->
            "enc($context)"
        }
        val fresh = ConfigState(
            profiles = listOf(profile(id = "p1", name = "Existing", encryptedPassword = "LOCAL_PW")),
            rules = listOf(rule(id = "r1", name = "Existing rule", encryptedPassphrase = "LOCAL_PASS")),
            settings = AppSettings(scheduleHours = 4),
            syncedFiles = listOf(
                SyncedFileRecord(
                    localUri = "content://doc/fresh",
                    ruleId = "r1",
                    relativePath = "fresh-worker-update.txt",
                    syncedAtEpochMs = 99L,
                    direction = "UPLOAD",
                ),
            ),
        )
        val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
            freshExisting = fresh,
            opened = opened,
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.FAIL),
            preEncrypted = preEncrypted,
        )
        val byId = applied.reencrypted.state.profiles.associateBy { it.id }
        assertEquals("LOCAL_PW", byId.getValue("p1").encryptedPassword)
        assertEquals("enc(profile:p-new:password)", byId.getValue("p-new").encryptedPassword)
        val rulesById = applied.reencrypted.state.rules.associateBy { it.id }
        assertEquals("LOCAL_PASS", rulesById.getValue("r1").encryptedPassphrase)
        assertEquals("enc(rule:r-new:passphrase)", rulesById.getValue("r-new").encryptedPassphrase)
        assertEquals(
            listOf("fresh-worker-update.txt"),
            applied.reencrypted.state.syncedFiles.map { it.relativePath },
        )
        assertEquals(AppSettings(scheduleHours = 4), applied.reencrypted.state.settings)
    }

    @Test
    fun freshAppStateApplyPreservesFreshLogsLastSeenCorruptAndStoreReset() {
        val freshLog = SyncLogEntry("fresh-log", 50L, "Fresh title", "Fresh message", true)
        val freshRecord = SyncedFileRecord(
            localUri = "content://doc/fresh",
            ruleId = "r1",
            relativePath = "fresh.txt",
            syncedAtEpochMs = 60L,
            direction = "UPLOAD",
        )
        val fresh = AppState(
            profiles = listOf(profile(id = "old")),
            rules = listOf(rule(id = "old")),
            settings = AppSettings(scheduleHours = 4),
            syncedFiles = listOf(freshRecord),
            logs = listOf(freshLog),
            lastSeenLogId = "fresh-log",
            corruptKeys = listOf("logs"),
            storeReset = true,
        )
        val imported = ConfigState(
            profiles = listOf(profile(id = "p1")),
            rules = listOf(rule(id = "r1")),
            settings = AppSettings(hideNotificationContent = true),
            syncedFiles = listOf(freshRecord),
        )
        val applied = ConfigArchiveUi.applyImportedConfig(fresh, imported)
        assertEquals(imported.profiles, applied.profiles)
        assertEquals(imported.rules, applied.rules)
        assertEquals(imported.settings, applied.settings)
        assertEquals(imported.syncedFiles, applied.syncedFiles)
        assertEquals(listOf(freshLog), applied.logs)
        assertEquals("fresh-log", applied.lastSeenLogId)
        assertEquals(listOf("logs"), applied.corruptKeys)
        assertTrue(applied.storeReset)
    }

    @Test
    fun secretCollectionAndPreEncryptionHonorCancellationChecks() {
        val state = ConfigState(
            profiles = listOf(
                profile(id = "p1", encryptedPassword = "enc1"),
                profile(id = "p2", encryptedPassword = "enc2"),
            ),
        )
        var collectionChecks = 0
        var decryptCalls = 0
        try {
            ConfigArchiveUi.collectSecretsForExport(
                state = state,
                checkCancelled = {
                    collectionChecks++
                    if (collectionChecks >= 2) throw kotlinx.coroutines.CancellationException("stop")
                },
                decrypt = { _, _ ->
                    decryptCalls++
                    "plain"
                },
            )
            throw AssertionError("expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // expected
        }
        assertTrue(collectionChecks >= 2)
        assertEquals(0, decryptCalls)

        var encryptChecks = 0
        var encryptCalls = 0
        try {
            ConfigArchiveUi.preEncryptImportedSecrets(
                secrets = ImportedSecrets(
                    profilePasswords = mapOf("p1" to "a", "p2" to "b"),
                ),
                checkCancelled = {
                    encryptChecks++
                    if (encryptChecks >= 2) throw kotlinx.coroutines.CancellationException("stop")
                },
                encrypt = { _, _ ->
                    encryptCalls++
                    "enc"
                },
            )
            throw AssertionError("expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // expected
        }
        assertTrue(encryptChecks >= 2)
        assertTrue(encryptCalls <= 1)
    }

    @Test
    fun applyImportedConfigForcesAutomationPluginsDisabled() {
        val current = AppState(settings = AppSettings(automationPluginsEnabled = false))
        val imported = ConfigState(settings = AppSettings(automationPluginsEnabled = true))
        val applied = ConfigArchiveUi.applyImportedConfig(current, imported)
        assertFalse(applied.settings.automationPluginsEnabled)
        assertEquals(imported.settings.copy(automationPluginsEnabled = false), applied.settings)

        val archive = ConfigArchive.export(
            state = ConfigState(
                profiles = listOf(profile(id = "p1", name = "Home NAS")),
                rules = listOf(rule(id = "r1", name = "Photos")),
                settings = AppSettings(automationPluginsEnabled = true, hideNotificationContent = true),
            ),
            passphrase = "correct horse battery staple",
            includeSecrets = false,
            createdAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.7.0",
        )
        val opened = ConfigArchive.openArchive(archive, "correct horse battery staple")
        val preEncrypted = ConfigArchiveUi.preEncryptImportedSecrets(opened.secrets) { _, _ -> "enc" }
        // Direct helper surfaces the reset warning when either side had plugins
        // enabled (production uses the merge path below).
        val directEnabled = ConfigArchiveUi.applyImportedConfigWithWarnings(
            current = AppState(settings = AppSettings(automationPluginsEnabled = true)),
            imported = ConfigState(settings = AppSettings(automationPluginsEnabled = false)),
        )
        assertFalse(directEnabled.state.settings.automationPluginsEnabled)
        assertEquals(listOf(ConfigArchiveUi.AUTOMATION_PLUGINS_IMPORT_RESET_WARNING), directEnabled.warnings)
        assertTrue(directEnabled.warnings.single().contains("approvals were cleared"))
        val directImportedEnabled = ConfigArchiveUi.applyImportedConfigWithWarnings(
            current = AppState(settings = AppSettings(automationPluginsEnabled = false)),
            imported = ConfigState(settings = AppSettings(automationPluginsEnabled = true)),
        )
        assertEquals(listOf(ConfigArchiveUi.AUTOMATION_PLUGINS_IMPORT_RESET_WARNING), directImportedEnabled.warnings)
        val directNeither = ConfigArchiveUi.applyImportedConfigWithWarnings(
            current = AppState(settings = AppSettings(automationPluginsEnabled = false)),
            imported = ConfigState(settings = AppSettings(automationPluginsEnabled = false)),
        )
        assertTrue(directNeither.warnings.isEmpty())
        assertEquals(directEnabled.state, ConfigArchiveUi.applyImportedConfig(
            current = AppState(settings = AppSettings(automationPluginsEnabled = true)),
            imported = ConfigState(settings = AppSettings(automationPluginsEnabled = false)),
        ))

        val appliedMerge = ConfigArchiveUi.mergeAndApplyImportedConfig(
            freshExisting = ConfigState(),
            opened = opened,
            options = ImportOptions(ImportMode.REPLACE, MergeConflictPolicy.FAIL),
            preEncrypted = preEncrypted,
        )
        assertFalse(appliedMerge.reencrypted.state.settings.automationPluginsEnabled)
        assertTrue(appliedMerge.reencrypted.state.settings.hideNotificationContent)
        assertTrue(
            appliedMerge.result.warnings.any {
                it.contains("Automation plugins were disabled") && it.contains("Settings")
            },
        )
        assertTrue(ConfigArchiveUi.AUTOMATION_PLUGINS_IMPORT_RESET_WARNING.isNotBlank())
        val summary = ConfigArchiveUi.summarizeImport(appliedMerge.result, appliedMerge.reencrypted)
        assertTrue(summary.lines().any { it.contains("Automation plugins were disabled") })

        // Merge keeps existing settings but still forces the opt-in off and
        // warns if it had been enabled.
        val mergedExisting = ConfigArchiveUi.mergeAndApplyImportedConfig(
            freshExisting = ConfigState(settings = AppSettings(automationPluginsEnabled = true)),
            opened = opened,
            options = ImportOptions(ImportMode.MERGE, MergeConflictPolicy.FAIL),
            preEncrypted = preEncrypted,
        )
        assertFalse(mergedExisting.reencrypted.state.settings.automationPluginsEnabled)
        assertTrue(mergedExisting.result.warnings.any { it.contains("Automation plugins were disabled") })
    }

}
