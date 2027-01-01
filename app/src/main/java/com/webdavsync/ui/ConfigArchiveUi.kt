package com.webdavsync.ui

import com.webdavsync.data.AppState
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
import com.webdavsync.sync.OpenedConfigArchive
import com.webdavsync.sync.ServerSecretContexts
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/**
 * Pure SEC-02 configuration backup UI helpers (no Android imports):
 * passphrase validation, archive bounded reads/names, mode/conflict choices
 * and confirmation rules, secret collection/re-encryption mapping with
 * injected crypto callbacks, state merging, summaries and pending SAF state
 * transitions for the Activity-scoped ConfigArchiveViewModel.
 *
 * Secret values are never included in messages, summaries, warnings or logs.
 */
object ConfigArchiveUi {

    const val CONFIG_MIME_TYPE = "application/json"
    const val EXPORT_CANCELLED_MESSAGE = "Configuration export cancelled."
    const val EXPORT_WRITE_ERROR_MESSAGE =
        "Could not save the configuration archive. Check the chosen location and try again."
    const val EXPORT_TOO_LARGE_MESSAGE = "The configuration archive is too large."
    const val IMPORT_CANCELLED_MESSAGE = "Configuration import cancelled."
    const val IMPORT_READ_ERROR_MESSAGE = "Could not read the configuration file."
    const val IMPORT_TOO_LARGE_MESSAGE = "The configuration file is too large."
    const val IMPORT_FAILED_MESSAGE = "Could not import the configuration."
    const val EXPORT_FAILED_MESSAGE = "Could not export the configuration."
    const val PICKER_ERROR_MESSAGE = "Could not open the file picker."
    const val EXPORT_SYNC_ACTIVE_MESSAGE =
        "Finish or stop the active sync before exporting the configuration."
    const val IMPORT_SYNC_ACTIVE_MESSAGE =
        "Finish or stop the active sync before importing the configuration."
    const val AUTOMATION_PLUGINS_IMPORT_RESET_WARNING =
        "Automation plugins were disabled and saved plugin approvals were cleared by this " +
            "import for security. Re-enable the plugin toggle explicitly in Settings and save " +
            "plugin actions again in the plugin editor if you still need it."

    const val SECRETS_NOT_INCLUDED_NOTE =
        "The archive did not include saved secrets. Saved server passwords, client certificates, " +
            "proxy passwords and folder passphrases are device-bound; re-enter them on the new device."

    const val PASSPHRASE_HELP =
        "Use at least ${ConfigArchive.MIN_PASSPHRASE_CHARS} characters (maximum " +
            "${ConfigArchive.MAX_PASSPHRASE_CHARS}); passphrases are Unicode NFC-normalized before " +
            "encryption. The passphrase is not stored and cannot be recovered."

    const val INCLUDE_SECRETS_DESCRIPTION =
        "Include saved server passwords, client certificates, proxy passwords and folder encryption " +
            "passphrases inside the encrypted archive. Secrets that cannot be read on this device are " +
            "skipped with a warning. Off by default."

    const val REPLACE_CONFIRMATION_TITLE = "Replace all saved configuration?"
    const val MERGE_REPLACE_CONFIRMATION_TITLE = "Replace existing entries while merging?"

    val DEFAULT_IMPORT_MODE: ImportMode = ImportMode.MERGE
    val DEFAULT_CONFLICT_POLICY: MergeConflictPolicy = MergeConflictPolicy.FAIL

    // ---- Passphrases -------------------------------------------------------

    /** Unicode NFC normalization matching the archive engine. */
    fun normalizePassphrase(passphrase: String): String = try {
        Normalizer.normalize(passphrase, Normalizer.Form.NFC)
    } catch (_: Exception) {
        passphrase
    }

    private fun validatePassphraseValue(passphrase: String): String? {
        // Match ConfigArchive.validatePassphrase exactly: reject the RAW string
        // over the maximum first, then validate the NFC-normalized value.
        if (passphrase.length > ConfigArchive.MAX_PASSPHRASE_CHARS) {
            return "The encryption passphrase is too long (maximum ${ConfigArchive.MAX_PASSPHRASE_CHARS} characters)."
        }
        val normalized = normalizePassphrase(passphrase)
        if (normalized.isBlank()) return "Enter an encryption passphrase."
        if (normalized.length < ConfigArchive.MIN_PASSPHRASE_CHARS) {
            return "The encryption passphrase must be at least ${ConfigArchive.MIN_PASSPHRASE_CHARS} characters."
        }
        if (normalized.length > ConfigArchive.MAX_PASSPHRASE_CHARS) {
            return "The encryption passphrase is too long (maximum ${ConfigArchive.MAX_PASSPHRASE_CHARS} characters)."
        }
        return null
    }

    /** Null when valid; error message is secret-free. */
    fun validateImportPassphrase(passphrase: String): String? = validatePassphraseValue(passphrase)

    /** Export requires a valid passphrase and matching confirmation (NFC-normalized compare). */
    fun validateNewPassphrase(passphrase: String, confirmation: String): String? {
        validatePassphraseValue(passphrase)?.let { return it }
        if (confirmation.isBlank()) return "Confirm the passphrase."
        if (normalizePassphrase(confirmation) != normalizePassphrase(passphrase)) {
            return "The passphrases do not match."
        }
        return null
    }

    // ---- Archive IO helpers ------------------------------------------------

    fun exportFileName(nowMs: Long): String = "webdav-sync-config-${nowMs.coerceAtLeast(0L)}.json"

    /**
     * Reads at most [maxBytes] from [input]; rejects oversized files before
     * buffering more than the cap so a huge picked file cannot OOM the app.
     */
    fun readArchiveBounded(
        input: InputStream,
        maxBytes: Int = ConfigArchive.MAX_ARCHIVE_BYTES,
    ): ByteArray {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (total > maxBytes - read) {
                throw ConfigArchiveException(
                    ConfigArchiveError.OVERSIZED_ARCHIVE,
                    "The configuration archive is too large.",
                )
            }
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    fun isArchiveSizeAllowed(size: Long?, maxBytes: Int = ConfigArchive.MAX_ARCHIVE_BYTES): Boolean =
        size == null || (size >= 0L && size <= maxBytes.toLong())

    // ---- Import mode / conflict policy ------------------------------------

    fun importModeLabel(mode: ImportMode): String = when (mode) {
        ImportMode.MERGE -> "Merge with this device"
        ImportMode.REPLACE -> "Replace this device's configuration"
    }

    fun importModeDescription(mode: ImportMode): String = when (mode) {
        ImportMode.MERGE -> "Keep existing settings and add archive entries. Colliding servers or folder " +
            "rules follow the conflict policy below; nothing is overwritten silently."
        ImportMode.REPLACE -> "Delete this device's saved servers, folder rules, settings and sync records " +
            "and replace them with the archive. Logs and last-seen state are kept. This cannot be undone " +
            "without a backup."
    }

    fun conflictPolicyLabel(policy: MergeConflictPolicy): String = when (policy) {
        MergeConflictPolicy.FAIL -> "Stop on conflict"
        MergeConflictPolicy.SKIP_EXISTING -> "Keep existing entries"
        MergeConflictPolicy.REPLACE_EXISTING -> "Replace existing entries"
    }

    fun conflictPolicyDescription(policy: MergeConflictPolicy): String = when (policy) {
        MergeConflictPolicy.FAIL -> "Fail the import if an imported server or folder rule id already exists " +
            "on this device (safest)."
        MergeConflictPolicy.SKIP_EXISTING -> "Keep existing servers and folder rules with the same id and " +
            "add only new entries; colliding imported entries are reported as skipped."
        MergeConflictPolicy.REPLACE_EXISTING -> "Delete and replace existing servers and folder rules with " +
            "the same id from the archive (destructive)."
    }

    fun optionsFor(mode: ImportMode, conflictPolicy: MergeConflictPolicy): ImportOptions =
        ImportOptions(
            mode = mode,
            conflictPolicy = if (mode == ImportMode.MERGE) conflictPolicy else MergeConflictPolicy.FAIL,
        )

    fun defaultImportOptions(): ImportOptions =
        ImportOptions(DEFAULT_IMPORT_MODE, DEFAULT_CONFLICT_POLICY)

    fun conflictPolicyApplies(mode: ImportMode): Boolean = mode == ImportMode.MERGE

    /** Dangerous choices need an explicit confirmation dialog before applying. */
    fun requiresExplicitConfirmation(mode: ImportMode, conflictPolicy: MergeConflictPolicy): Boolean =
        mode == ImportMode.REPLACE ||
            (mode == ImportMode.MERGE && conflictPolicy == MergeConflictPolicy.REPLACE_EXISTING)

    fun confirmationTitle(mode: ImportMode, conflictPolicy: MergeConflictPolicy): String? = when {
        mode == ImportMode.REPLACE -> REPLACE_CONFIRMATION_TITLE
        mode == ImportMode.MERGE && conflictPolicy == MergeConflictPolicy.REPLACE_EXISTING ->
            MERGE_REPLACE_CONFIRMATION_TITLE
        else -> null
    }

    fun confirmationMessage(mode: ImportMode, conflictPolicy: MergeConflictPolicy): String? = when {
        mode == ImportMode.REPLACE ->
            "Replacing deletes this device's saved servers, folder rules, settings and sync records before " +
                "applying the archive. Logs are kept. Continue only if you have a backup."
        mode == ImportMode.MERGE && conflictPolicy == MergeConflictPolicy.REPLACE_EXISTING ->
            "Merging with 'Replace existing entries' deletes and replaces existing servers and folder rules " +
                "whose ids match entries in the archive. Other existing entries are kept."
        else -> null
    }

    // ---- Secret collection (export) ---------------------------------------

    data class SecretCollection(
        val secrets: ConfigSecrets = ConfigSecrets(),
        val warnings: List<String> = emptyList(),
    ) {
        val includedCount: Int
            get() = secrets.profilePasswords.size + secrets.profileClientP12.size +
                secrets.profileClientCertPasswords.size + secrets.profileProxyPasswords.size +
                secrets.rulePassphrases.size
    }

    fun rulePassphraseContext(ruleId: String): String = "rule:$ruleId:passphrase"

    /**
     * Decrypts readable saved secrets for an export using [decrypt]
     * (`KeystoreCrypto.decrypt` in production, a fake in tests). Missing
     * secrets are simply omitted; unreadable secrets are skipped with a
     * secret-free warning so export never crashes or leaks plaintext/ciphertext.
     */
    fun collectSecretsForExport(
        state: ConfigState,
        checkCancelled: () -> Unit = {},
        decrypt: (encoded: String, context: String) -> String,
    ): SecretCollection {
        val profilePasswords = LinkedHashMap<String, String>()
        val profileClientP12 = LinkedHashMap<String, String>()
        val profileClientCertPasswords = LinkedHashMap<String, String>()
        val profileProxyPasswords = LinkedHashMap<String, String>()
        val rulePassphrases = LinkedHashMap<String, String>()
        val warnings = mutableListOf<String>()

        checkCancelled()
        fun decryptOrWarn(encoded: String, context: String, warning: String): String? = try {
            checkCancelled()
            decrypt(encoded, context).takeIf { it.isNotEmpty() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            warnings += warning
            null
        }

        for (profile in state.profiles) {
            checkCancelled()
            val name = profile.name.ifBlank { profile.id }
            if (profile.encryptedPassword.isNotEmpty()) {
                decryptOrWarn(
                    encoded = profile.encryptedPassword,
                    context = ServerSecretContexts.password(profile.id),
                    warning = "Saved password for server \"$name\" could not be read on this device " +
                        "and was not exported.",
                )?.let { profilePasswords[profile.id] = it }
            }
            val p12Cipher = profile.encryptedClientP12?.takeIf { it.isNotEmpty() }
            if (p12Cipher != null) {
                val p12 = decryptOrWarn(
                    encoded = p12Cipher,
                    context = ServerSecretContexts.clientP12(profile.id),
                    warning = "Saved client certificate for server \"$name\" could not be read on this " +
                        "device and was not exported.",
                )
                if (p12 != null) {
                    profileClientP12[profile.id] = p12
                    val certPasswordCipher = profile.encryptedClientCertPassword?.takeIf { it.isNotEmpty() }
                    if (certPasswordCipher != null) {
                        decryptOrWarn(
                            encoded = certPasswordCipher,
                            context = ServerSecretContexts.clientCertPassword(profile.id),
                            warning = "Saved client certificate password for server \"$name\" could not " +
                                "be read on this device and was not exported.",
                        )?.let { profileClientCertPasswords[profile.id] = it }
                    }
                }
            }
            val proxyCipher = profile.encryptedProxyPassword?.takeIf { it.isNotEmpty() }
            if (!profile.proxyType.isNullOrBlank() && proxyCipher != null) {
                decryptOrWarn(
                    encoded = proxyCipher,
                    context = ServerSecretContexts.proxyPassword(profile.id),
                    warning = "Saved proxy password for server \"$name\" could not be read on this " +
                        "device and was not exported.",
                )?.let { profileProxyPasswords[profile.id] = it }
            }
        }
        for (rule in state.rules) {
            checkCancelled()
            if (rule.encryptedPassphrase.isNotEmpty()) {
                val name = rule.name.ifBlank { rule.id }
                decryptOrWarn(
                    encoded = rule.encryptedPassphrase,
                    context = rulePassphraseContext(rule.id),
                    warning = "Saved encryption passphrase for folder rule \"$name\" could not be read on " +
                        "this device and was not exported.",
                )?.let { rulePassphrases[rule.id] = it }
            }
        }
        checkCancelled()
        return SecretCollection(
            secrets = ConfigSecrets(
                profilePasswords = profilePasswords,
                profileClientP12 = profileClientP12,
                profileClientCertPasswords = profileClientCertPasswords,
                profileProxyPasswords = profileProxyPasswords,
                rulePassphrases = rulePassphrases,
            ),
            warnings = warnings,
        )
    }

    // ---- Re-encryption mapping (import) -----------------------------------

    data class ReencryptResult(
        val state: ConfigState,
        val warnings: List<String> = emptyList(),
        val encryptedCount: Int = 0,
        val failedCount: Int = 0,
    )

    /**
     * Re-encrypts imported plaintext secrets with the local device Keystore
     * via injected [encrypt] (`KeystoreCrypto.encrypt` in production) using the
     * exact per-field AAD contexts. Only fields explicitly present in
     * [secrets] are updated:
     * - retained/untouched/skipped entries keep their existing device-bound
     *   ciphertext untouched (a MERGE import must never wipe saved secrets for
     *   entries it did not replace);
     * - added/replaced entries arrive with blank device-bound fields and get
     *   the newly encrypted values;
     * - if encryption of a present field fails, that field is left blank/null
     *   (never plaintext) and a secret-free warning is produced.
     */
    fun reencryptImportedSecrets(
        state: ConfigState,
        secrets: ImportedSecrets,
        checkCancelled: () -> Unit = {},
        encrypt: (plain: String, context: String) -> String,
    ): ReencryptResult {
        val profiles = state.profiles.associateBy { it.id }.toMutableMap()
        val rules = state.rules.associateBy { it.id }.toMutableMap()
        val warnings = mutableListOf<String>()
        var encryptedCount = 0
        var failedCount = 0

        checkCancelled()
        fun encryptField(
            plain: String,
            context: String,
            warning: String,
        ): String? {
            if (plain.isEmpty()) return null
            val encrypted = try {
                checkCancelled()
                encrypt(plain, context)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (encrypted.isNullOrEmpty()) {
                failedCount++
                warnings += warning
                return null
            }
            encryptedCount++
            return encrypted
        }

        for ((id, plain) in secrets.profilePasswords) {
            checkCancelled()
            val profile = profiles[id] ?: continue
            val name = profile.name.ifBlank { profile.id }
            profiles[id] = if (plain.isEmpty()) {
                profile.copy(encryptedPassword = "")
            } else {
                val encrypted = encryptField(
                    plain = plain,
                    context = ServerSecretContexts.password(id),
                    warning = "Could not save the imported password for server \"$name\" on this device — " +
                        "re-enter it in Servers.",
                )
                profile.copy(encryptedPassword = encrypted.orEmpty())
            }
        }
        for ((id, plain) in secrets.profileClientP12) {
            checkCancelled()
            val profile = profiles[id] ?: continue
            val name = profile.name.ifBlank { profile.id }
            profiles[id] = if (plain.isEmpty()) {
                profile.copy(encryptedClientP12 = null)
            } else {
                val encrypted = encryptField(
                    plain = plain,
                    context = ServerSecretContexts.clientP12(id),
                    warning = "Could not save the imported client certificate for server \"$name\" on this " +
                        "device — import the certificate again in Servers.",
                )
                profile.copy(encryptedClientP12 = encrypted)
            }
        }
        for ((id, plain) in secrets.profileClientCertPasswords) {
            checkCancelled()
            val profile = profiles[id] ?: continue
            val name = profile.name.ifBlank { profile.id }
            profiles[id] = if (plain.isEmpty()) {
                profile.copy(encryptedClientCertPassword = null)
            } else {
                val encrypted = encryptField(
                    plain = plain,
                    context = ServerSecretContexts.clientCertPassword(id),
                    warning = "Could not save the imported client certificate password for server \"$name\" " +
                        "on this device — re-enter it in Servers.",
                )
                profile.copy(encryptedClientCertPassword = encrypted)
            }
        }
        for ((id, plain) in secrets.profileProxyPasswords) {
            checkCancelled()
            val profile = profiles[id] ?: continue
            val name = profile.name.ifBlank { profile.id }
            profiles[id] = if (plain.isEmpty()) {
                profile.copy(encryptedProxyPassword = null)
            } else {
                val encrypted = encryptField(
                    plain = plain,
                    context = ServerSecretContexts.proxyPassword(id),
                    warning = "Could not save the imported proxy password for server \"$name\" on this " +
                        "device — re-enter it in Servers.",
                )
                profile.copy(encryptedProxyPassword = encrypted)
            }
        }
        for ((id, plain) in secrets.rulePassphrases) {
            checkCancelled()
            val rule = rules[id] ?: continue
            val name = rule.name.ifBlank { rule.id }
            rules[id] = if (plain.isEmpty()) {
                rule.copy(encryptedPassphrase = "")
            } else {
                val encrypted = encryptField(
                    plain = plain,
                    context = rulePassphraseContext(id),
                    warning = "Could not save the imported encryption passphrase for folder rule \"$name\" " +
                        "on this device — re-enter it in the folder rule.",
                )
                rule.copy(encryptedPassphrase = encrypted.orEmpty())
            }
        }
        checkCancelled()
        return ReencryptResult(
            state = state.copy(
                profiles = state.profiles.map { profiles.getValue(it.id) },
                rules = state.rules.map { rules.getValue(it.id) },
            ),
            warnings = warnings,
            encryptedCount = encryptedCount,
            failedCount = failedCount,
        )
    }

    /**
     * Encrypts every archive secret ahead of the atomic store transaction.
     * Each context maps to its ciphertext, or null when Keystore encryption
     * failed. Failed secrets are reported via the normal [reencryptImportedSecrets]
     * path only when the fresh merge actually includes that entry, and never
     * store plaintext.
     */
    data class PreEncryptedSecrets(
        val values: Map<String, String?> = emptyMap(),
    ) {
        fun encryptOrThrow(context: String): String {
            if (!values.containsKey(context)) {
                throw IllegalStateException("Missing pre-encrypted secret for context.")
            }
            return values[context] ?: throw IllegalStateException("Secret encryption failed.")
        }
    }

    fun preEncryptImportedSecrets(
        secrets: ImportedSecrets,
        checkCancelled: () -> Unit = {},
        encrypt: (plain: String, context: String) -> String,
    ): PreEncryptedSecrets {
        val values = LinkedHashMap<String, String?>()
        fun encryptOne(plain: String, context: String) {
            checkCancelled()
            if (plain.isEmpty()) {
                values[context] = null
                return
            }
            values[context] = try {
                encrypt(plain, context).takeIf { it.isNotEmpty() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            checkCancelled()
        }
        checkCancelled()
        for ((id, plain) in secrets.profilePasswords) encryptOne(plain, ServerSecretContexts.password(id))
        for ((id, plain) in secrets.profileClientP12) encryptOne(plain, ServerSecretContexts.clientP12(id))
        for ((id, plain) in secrets.profileClientCertPasswords) {
            encryptOne(plain, ServerSecretContexts.clientCertPassword(id))
        }
        for ((id, plain) in secrets.profileProxyPasswords) {
            encryptOne(plain, ServerSecretContexts.proxyPassword(id))
        }
        for ((id, plain) in secrets.rulePassphrases) encryptOne(plain, rulePassphraseContext(id))
        checkCancelled()
        return PreEncryptedSecrets(values)
    }

    data class ImportApplyResult(
        val result: ImportResult,
        val reencrypted: ReencryptResult,
    )

    /**
     * Pure fresh-state merge + pre-encrypted secret application used inside the
     * atomic Store transaction. The merge runs against [freshExisting] so
     * concurrent worker record updates are never overwritten by a stale
     * pre-decrypt snapshot.
     */
    fun mergeAndApplyImportedConfig(
        freshExisting: ConfigState,
        opened: OpenedConfigArchive,
        options: ImportOptions,
        preEncrypted: PreEncryptedSecrets,
    ): ImportApplyResult {
        val rawResult = ConfigArchive.mergeArchive(opened, freshExisting, options)
        val pluginsWereEnabled = rawResult.state.settings.automationPluginsEnabled ||
            opened.importedState.settings.automationPluginsEnabled
        val sanitizedState = rawResult.state.copy(
            settings = rawResult.state.settings.copy(automationPluginsEnabled = false),
        )
        val warnings = if (pluginsWereEnabled) {
            rawResult.warnings + AUTOMATION_PLUGINS_IMPORT_RESET_WARNING
        } else {
            rawResult.warnings
        }
        val result = rawResult.copy(state = sanitizedState, warnings = warnings)
        val reencrypted = reencryptImportedSecrets(
            state = result.state,
            secrets = result.secrets,
            encrypt = { _, context -> preEncrypted.encryptOrThrow(context) },
        )
        return ImportApplyResult(result, reencrypted)
    }

    /**
     * Direct imported-config apply result including the security warnings that
     * the production merge path reports in [ImportResult.warnings].
     */
    data class AppliedImportedConfig(
        val state: AppState,
        val warnings: List<String>,
    )

    /**
     * Direct-apply helper that also surfaces the automation-plugin reset
     * warning. Production imports always run through
     * [mergeAndApplyImportedConfig] inside the atomic Store transaction (which
     * emits the same warning in the import summary); this helper exists for
     * pure/direct callers so they cannot silently lose the warning channel.
     */
    fun applyImportedConfigWithWarnings(
        current: AppState,
        imported: ConfigState,
    ): AppliedImportedConfig {
        val pluginsWereEnabled = current.settings.automationPluginsEnabled ||
            imported.settings.automationPluginsEnabled
        val warnings = if (pluginsWereEnabled) {
            listOf(AUTOMATION_PLUGINS_IMPORT_RESET_WARNING)
        } else {
            emptyList()
        }
        return AppliedImportedConfig(
            state = current.copy(
                profiles = imported.profiles,
                rules = imported.rules,
                settings = imported.settings.copy(automationPluginsEnabled = false),
                syncedFiles = imported.syncedFiles,
                // SYNC-01/ARCH-04: derived local hash cache is cleared on every
                // import (REPLACE/MERGE); never carried by the archive.
                localHashCache = emptyList(),
                // DAV-02 S3: device-local listing snapshots/tokens are never
                // carried by the archive and are cleared on every import.
                syncListingStates = emptyMap(),
                // logs, lastSeenLogId, corruptKeys and storeReset are local-only and stay untouched.
            ),
            warnings = warnings,
        )
    }

    /**
     * Applies imported config collections while preserving local-only state.
     * Importing never re-enables automation plugins: the opted-in plugin fire
     * surface is forced off and must be explicitly re-enabled in Settings.
     * Production import uses [mergeAndApplyImportedConfig]; direct callers
     * that need the security warning should use [applyImportedConfigWithWarnings].
     */
    fun applyImportedConfig(current: AppState, imported: ConfigState): AppState =
        applyImportedConfigWithWarnings(current, imported).state

    // ---- Summaries ---------------------------------------------------------

    data class ExportSummary(
        val profileCount: Int,
        val ruleCount: Int,
        val syncedRecordCount: Int,
        val includeSecretsRequested: Boolean,
        val includedSecretCount: Int,
        val warnings: List<String> = emptyList(),
    ) {
        fun headline(): String = "Configuration exported: $profileCount server(s), $ruleCount folder rule(s)."

        fun lines(): List<String> = buildList {
            add("Exported $profileCount server(s), $ruleCount folder rule(s) and $syncedRecordCount sync record(s).")
            if (includeSecretsRequested) {
                if (includedSecretCount > 0) {
                    add("Included $includedSecretCount saved secret(s), encrypted inside the archive.")
                } else {
                    add("No readable saved secrets were included.")
                }
            } else {
                add(SECRETS_NOT_INCLUDED_NOTE)
            }
            if (warnings.isNotEmpty()) {
                add("Warnings:")
                warnings.forEach { add("• $it") }
            }
        }
    }

    fun summarizeExport(
        state: ConfigState,
        includeSecrets: Boolean,
        collection: SecretCollection? = null,
    ): ExportSummary = ExportSummary(
        profileCount = state.profiles.size,
        ruleCount = state.rules.size,
        syncedRecordCount = state.syncedFiles.size,
        includeSecretsRequested = includeSecrets,
        includedSecretCount = if (includeSecrets) collection?.includedCount ?: 0 else 0,
        warnings = if (includeSecrets) collection?.warnings.orEmpty() else emptyList(),
    )

    data class ImportSummary(
        val mode: ImportMode,
        val conflictPolicy: MergeConflictPolicy?,
        val profileCount: Int,
        val ruleCount: Int,
        val syncedRecordCount: Int,
        val skippedProfileIds: List<String>,
        val skippedRuleIds: List<String>,
        val replacedProfileIds: List<String>,
        val replacedRuleIds: List<String>,
        val warnings: List<String>,
        val archiveHadSecrets: Boolean,
        val reencryptedSecretCount: Int,
        val failedSecretCount: Int,
    ) {
        fun headline(): String =
            "Configuration imported: $profileCount server(s), $ruleCount folder rule(s)."

        fun lines(): List<String> = buildList {
            add("Imported $profileCount server(s), $ruleCount folder rule(s) and $syncedRecordCount sync record(s).")
            val policySuffix = conflictPolicy?.let { " · ${conflictPolicyLabel(it)}" }.orEmpty()
            add("Mode: ${importModeLabel(mode)}$policySuffix")
            if (skippedProfileIds.isNotEmpty()) {
                add("Skipped existing servers: ${skippedProfileIds.joinToString(", ")}")
            }
            if (skippedRuleIds.isNotEmpty()) {
                add("Skipped existing folder rules: ${skippedRuleIds.joinToString(", ")}")
            }
            if (replacedProfileIds.isNotEmpty()) {
                add("Replaced existing servers: ${replacedProfileIds.joinToString(", ")}")
            }
            if (replacedRuleIds.isNotEmpty()) {
                add("Replaced existing folder rules: ${replacedRuleIds.joinToString(", ")}")
            }
            when {
                !archiveHadSecrets -> add(SECRETS_NOT_INCLUDED_NOTE)
                reencryptedSecretCount == 0 && failedSecretCount == 0 ->
                    add("No saved secrets were applied to this device (entries may have been skipped).")
                failedSecretCount > 0 ->
                    add("Saved secrets: $reencryptedSecretCount encrypted, $failedSecretCount could not be " +
                        "encrypted and must be re-entered.")
                else ->
                    add("Saved secrets: $reencryptedSecretCount encrypted with this device's Keystore.")
            }
            if (warnings.isNotEmpty()) {
                add("Warnings:")
                warnings.forEach { add("• $it") }
            }
        }
    }

    fun summarizeImport(
        result: ImportResult,
        reencrypt: ReencryptResult? = null,
        conflictPolicy: MergeConflictPolicy? = null,
    ): ImportSummary = ImportSummary(
        mode = result.mode,
        conflictPolicy = if (result.mode == ImportMode.MERGE) {
            conflictPolicy ?: optionsPolicyFromResult(result)
        } else {
            null
        },
        profileCount = result.state.profiles.size,
        ruleCount = result.state.rules.size,
        syncedRecordCount = result.state.syncedFiles.size,
        skippedProfileIds = result.skippedProfileIds.sorted(),
        skippedRuleIds = result.skippedRuleIds.sorted(),
        replacedProfileIds = result.replacedProfileIds.sorted(),
        replacedRuleIds = result.replacedRuleIds.sorted(),
        warnings = result.warnings + reencrypt?.warnings.orEmpty(),
        archiveHadSecrets = result.metadata.secretIncluded,
        reencryptedSecretCount = reencrypt?.encryptedCount ?: 0,
        failedSecretCount = reencrypt?.failedCount ?: 0,
    )

    private fun optionsPolicyFromResult(result: ImportResult): MergeConflictPolicy = when {
        result.replacedProfileIds.isNotEmpty() || result.replacedRuleIds.isNotEmpty() ->
            MergeConflictPolicy.REPLACE_EXISTING
        result.skippedProfileIds.isNotEmpty() || result.skippedRuleIds.isNotEmpty() ->
            MergeConflictPolicy.SKIP_EXISTING
        else -> MergeConflictPolicy.FAIL
    }

    fun archiveErrorMessage(error: ConfigArchiveException): String =
        error.message?.takeIf { it.isNotBlank() } ?: IMPORT_FAILED_MESSAGE

    // ---- Pending SAF export state -----------------------------------------

    data class PendingConfigExport(
        val fileName: String,
        val bytes: ByteArray,
        val createdAtEpochMs: Long,
        val summary: ExportSummary,
    ) {
        val sizeBytes: Int get() = bytes.size
    }

    fun preparePendingConfigExport(
        bytes: ByteArray,
        createdAtEpochMs: Long,
        summary: ExportSummary,
    ): PendingConfigExport? {
        if (bytes.isEmpty() || bytes.size > ConfigArchive.MAX_ARCHIVE_BYTES) return null
        val fileName = exportFileName(createdAtEpochMs)
        if (fileName.isBlank()) return null
        return PendingConfigExport(
            fileName = fileName,
            bytes = bytes.copyOf(),
            createdAtEpochMs = createdAtEpochMs,
            summary = summary,
        )
    }

    enum class ExportPhase { IDLE, ENCRYPTING, AWAITING_LOCATION, PICKER_OPEN, WRITING }

    data class ConfigExportState(
        val phase: ExportPhase = ExportPhase.IDLE,
        val pending: PendingConfigExport? = null,
        val message: String? = null,
        val summary: ExportSummary? = null,
        /** Monotonic operation token; stale async completions carry an older value. */
        val generation: Long = 0L,
    ) {
        val busy: Boolean get() = phase != ExportPhase.IDLE
    }

    private fun exportGenerationMatches(state: ConfigExportState, expectedGeneration: Long?): Boolean =
        expectedGeneration == null || state.generation == expectedGeneration

    fun startConfigExport(state: ConfigExportState): Pair<ConfigExportState, Boolean> {
        if (state.phase != ExportPhase.IDLE) return state to false
        return state.copy(
            phase = ExportPhase.ENCRYPTING,
            pending = null,
            message = null,
            summary = null,
            generation = state.generation + 1L,
        ) to true
    }

    fun finishConfigExportEncryption(
        state: ConfigExportState,
        archiveBytes: ByteArray,
        createdAtEpochMs: Long,
        summary: ExportSummary,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        if (state.phase != ExportPhase.ENCRYPTING) return state
        val pending = preparePendingConfigExport(archiveBytes, createdAtEpochMs, summary)
            ?: return state.copy(
                phase = ExportPhase.IDLE,
                pending = null,
                message = EXPORT_TOO_LARGE_MESSAGE,
                summary = null,
            )
        return state.copy(
            phase = ExportPhase.AWAITING_LOCATION,
            pending = pending,
            message = null,
            summary = null,
        )
    }

    fun failConfigExport(
        state: ConfigExportState,
        message: String,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        return state.copy(
            phase = ExportPhase.IDLE,
            pending = null,
            message = message,
            summary = null,
        )
    }

    fun cancelConfigExport(
        state: ConfigExportState,
        message: String = EXPORT_CANCELLED_MESSAGE,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        return state.copy(
            phase = ExportPhase.IDLE,
            pending = null,
            message = message,
            summary = null,
            generation = state.generation + 1L,
        )
    }

    fun beginConfigExportPickerLaunch(
        state: ConfigExportState,
    ): Pair<String?, ConfigExportState> {
        val pending = state.pending
        if (state.phase != ExportPhase.AWAITING_LOCATION || pending == null) {
            return null to state
        }
        return pending.fileName to state.copy(phase = ExportPhase.PICKER_OPEN)
    }

    fun beginConfigExportWrite(
        state: ConfigExportState,
    ): Pair<PendingConfigExport?, ConfigExportState> {
        val pending = state.pending
        if (state.phase != ExportPhase.PICKER_OPEN || pending == null) {
            return null to state.copy(phase = ExportPhase.IDLE, pending = null)
        }
        return pending to state.copy(phase = ExportPhase.WRITING)
    }

    fun configExportWriteSucceeded(
        state: ConfigExportState,
        written: PendingConfigExport,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        if (state.pending !== written && !samePending(state.pending, written)) return state
        return state.copy(
            phase = ExportPhase.IDLE,
            pending = null,
            message = written.summary.headline(),
            summary = written.summary,
        )
    }

    fun configExportWriteFailed(
        state: ConfigExportState,
        written: PendingConfigExport,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        if (state.pending !== written && !samePending(state.pending, written)) return state
        return state.copy(
            phase = ExportPhase.IDLE,
            pending = null,
            message = EXPORT_WRITE_ERROR_MESSAGE,
            summary = null,
        )
    }

    fun configExportWriteCancelled(
        state: ConfigExportState,
        written: PendingConfigExport,
        expectedGeneration: Long? = null,
    ): ConfigExportState {
        if (!exportGenerationMatches(state, expectedGeneration)) return state
        if (state.pending !== written && !samePending(state.pending, written)) return state
        return state.copy(
            phase = ExportPhase.IDLE,
            pending = null,
            message = EXPORT_CANCELLED_MESSAGE,
            summary = null,
        )
    }

    fun exportProgressLabel(phase: ExportPhase): String? = when (phase) {
        ExportPhase.ENCRYPTING -> "Encrypting configuration…"
        ExportPhase.AWAITING_LOCATION, ExportPhase.PICKER_OPEN -> "Choose where to save the archive…"
        ExportPhase.WRITING -> "Saving configuration archive…"
        ExportPhase.IDLE -> null
    }

    fun clearExportMessage(state: ConfigExportState): ConfigExportState = state.copy(message = null)

    fun dismissExportSummary(state: ConfigExportState): ConfigExportState = state.copy(summary = null)

    private fun samePending(a: PendingConfigExport?, b: PendingConfigExport?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return a.fileName == b.fileName &&
            a.createdAtEpochMs == b.createdAtEpochMs &&
            a.bytes.contentEquals(b.bytes)
    }

    // ---- Pending SAF import state -----------------------------------------

    data class PendingConfigImport(
        val bytes: ByteArray,
        val displayName: String? = null,
    ) {
        val sizeBytes: Int get() = bytes.size
        val displayLabel: String get() = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: "configuration archive"
    }

    fun preparePendingConfigImport(bytes: ByteArray, displayName: String? = null): PendingConfigImport? {
        if (bytes.size > ConfigArchive.MAX_ARCHIVE_BYTES) return null
        return PendingConfigImport(bytes = bytes.copyOf(), displayName = displayName)
    }

    enum class ImportPhase { IDLE, READING, READY, IMPORTING, APPLYING }

    data class ConfigImportState(
        val phase: ImportPhase = ImportPhase.IDLE,
        val pending: PendingConfigImport? = null,
        val message: String? = null,
        val summary: ImportSummary? = null,
        /** Monotonic operation token; stale async completions carry an older value. */
        val generation: Long = 0L,
    ) {
        val dialogVisible: Boolean
            get() = (phase == ImportPhase.READY || phase == ImportPhase.IMPORTING ||
                phase == ImportPhase.APPLYING) && pending != null
        val busy: Boolean get() = phase == ImportPhase.READING ||
            phase == ImportPhase.IMPORTING || phase == ImportPhase.APPLYING
        val applying: Boolean get() = phase == ImportPhase.APPLYING
    }

    private fun importGenerationMatches(state: ConfigImportState, expectedGeneration: Long?): Boolean =
        expectedGeneration == null || state.generation == expectedGeneration

    fun startConfigImportRead(state: ConfigImportState): Pair<ConfigImportState, Boolean> {
        if (state.phase != ImportPhase.IDLE) return state to false
        return state.copy(
            phase = ImportPhase.READING,
            pending = null,
            message = null,
            summary = null,
            generation = state.generation + 1L,
        ) to true
    }

    fun finishConfigImportRead(
        state: ConfigImportState,
        bytes: ByteArray,
        displayName: String? = null,
        expectedGeneration: Long? = null,
    ): ConfigImportState {
        if (!importGenerationMatches(state, expectedGeneration)) return state
        if (state.phase != ImportPhase.READING) return state
        val pending = preparePendingConfigImport(bytes, displayName)
            ?: return state.copy(
                phase = ImportPhase.IDLE,
                pending = null,
                message = IMPORT_TOO_LARGE_MESSAGE,
                summary = null,
            )
        return state.copy(
            phase = ImportPhase.READY,
            pending = pending,
            message = null,
            summary = null,
        )
    }

    fun failConfigImportRead(
        state: ConfigImportState,
        message: String,
        expectedGeneration: Long? = null,
    ): ConfigImportState {
        if (!importGenerationMatches(state, expectedGeneration)) return state
        return state.copy(
            phase = ImportPhase.IDLE,
            pending = null,
            message = message,
            summary = null,
        )
    }

    fun cancelConfigImport(
        state: ConfigImportState,
        message: String = IMPORT_CANCELLED_MESSAGE,
        expectedGeneration: Long? = null,
    ): ConfigImportState {
        if (!importGenerationMatches(state, expectedGeneration)) return state
        // Applying persisted changes is deliberately non-cancellable: the
        // single atomic store write either completes or was never started.
        if (state.phase == ImportPhase.APPLYING) return state
        return state.copy(
            phase = ImportPhase.IDLE,
            pending = null,
            message = message,
            summary = null,
            generation = state.generation + 1L,
        )
    }

    fun startConfigImportApply(state: ConfigImportState): Pair<ConfigImportState, Boolean> {
        if (state.phase != ImportPhase.READY || state.pending == null) return state to false
        return state.copy(
            phase = ImportPhase.IMPORTING,
            message = null,
            summary = null,
            generation = state.generation + 1L,
        ) to true
    }

    /**
     * Transitions the cancellable decrypt/re-encrypt phase into the explicit
     * non-cancellable APPLYING phase (atomic store write). The UI hides the
     * Stop/Cancel control in this phase and cancel requests are ignored.
     */
    fun beginConfigImportApplying(
        state: ConfigImportState,
        expectedGeneration: Long? = null,
    ): Pair<ConfigImportState, Boolean> {
        if (!importGenerationMatches(state, expectedGeneration)) return state to false
        if (state.phase != ImportPhase.IMPORTING || state.pending == null) return state to false
        return state.copy(phase = ImportPhase.APPLYING, message = null, summary = null) to true
    }

    fun finishConfigImportApply(
        state: ConfigImportState,
        summary: ImportSummary,
        expectedGeneration: Long? = null,
    ): ConfigImportState {
        if (!importGenerationMatches(state, expectedGeneration)) return state
        if (state.phase != ImportPhase.IMPORTING && state.phase != ImportPhase.APPLYING) return state
        return state.copy(
            phase = ImportPhase.IDLE,
            pending = null,
            message = summary.headline(),
            summary = summary,
        )
    }

    fun failConfigImportApply(
        state: ConfigImportState,
        message: String,
        expectedGeneration: Long? = null,
    ): ConfigImportState {
        if (!importGenerationMatches(state, expectedGeneration)) return state
        if (state.phase != ImportPhase.IMPORTING && state.phase != ImportPhase.APPLYING) return state
        // Keep the picked archive so a wrong passphrase or transient failure can be retried.
        return state.copy(phase = ImportPhase.READY, message = message, summary = null)
    }

    fun importProgressLabel(state: ConfigImportState): String? = when (state.phase) {
        ImportPhase.READING -> "Reading configuration file…"
        ImportPhase.IMPORTING -> "Decrypting and importing configuration…"
        ImportPhase.APPLYING -> "Saving imported configuration…"
        else -> null
    }

    fun clearImportMessage(state: ConfigImportState): ConfigImportState = state.copy(message = null)

    fun dismissImportSummary(state: ConfigImportState): ConfigImportState = state.copy(summary = null)

    /** Short description of mode/policy choices for the import confirmation dialog. */
    fun importChoiceSummary(mode: ImportMode, conflictPolicy: MergeConflictPolicy): String {
        val base = "${importModeLabel(mode)}"
        return if (conflictPolicyApplies(mode)) {
            "$base · ${conflictPolicyLabel(conflictPolicy)}"
        } else {
            base
        }
    }

    fun defaultDisplayName(uriString: String?): String? {
        val tail = uriString?.substringAfterLast('/', "")?.takeIf { it.isNotBlank() } ?: return null
        return percentDecodePathSegment(tail).takeIf { it.isNotBlank() }
    }

    /**
     * Percent-decodes a URI path segment as UTF-8 without URL form-decoding
     * (`+` stays a literal plus, never a space). Malformed percent escapes are
     * kept literally; no exception escapes.
     */
    private fun percentDecodePathSegment(segment: String): String {
        if ('%' !in segment) return segment
        val out = ByteArrayOutputStream(segment.length)
        var i = 0
        while (i < segment.length) {
            val c = segment[i]
            if (c == '%' && i + 2 < segment.length) {
                val hi = hexDigit(segment[i + 1])
                val lo = hexDigit(segment[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val cp = segment.codePointAt(i)
            val chunk = String(Character.toChars(cp))
            out.write(chunk.toByteArray(Charsets.UTF_8))
            i += Character.charCount(cp)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun normalizedLocaleTag(): String = Locale.getDefault().toLanguageTag()
}
