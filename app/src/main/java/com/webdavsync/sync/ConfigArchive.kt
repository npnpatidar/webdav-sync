package com.webdavsync.sync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.Destroyable

/**
 * Portable configuration collections (no logs or corruption metadata).
 * Device-local derived state — local hash cache, sync run metrics, transfer
 * diagnostics, DAV-02 per-rule sync-listing snapshots/tokens
 * (`AppState.syncListingStates`) and the XFER-07 transfer journal plus its
 * main-Store journal/config generation counter — is never part of [ConfigState]
 * and never exported; raw corrupt collection backups (`*_corrupt_backup`) are
 * device-local diagnostics and also excluded. Imports clear/invalidate derived
 * state atomically (via the generation counter) so no stale token or journal
 * entry crosses configs; the Store's journal-generation read-failure sentinel
 * is never exported or treated as a valid generation.
 */
data class ConfigState(
    val profiles: List<ServerProfile> = emptyList(),
    val rules: List<FolderRule> = emptyList(),
    val settings: AppSettings = AppSettings(),
    /**
     * Sync baseline records, including tombstones (trash metadata). Physical
     * trash files (`wds-trash-*` folders on SAF/remote servers) and resume
     * sidecars are filesystem/transport state, not part of AppState, and are
     * not exported.
     */
    val syncedFiles: List<SyncedFileRecord> = emptyList(),
)

/**
 * Converts persisted state for configuration export. Logs, `lastSeenLogId`,
 * corruption markers, derived local hash cache, observability collections,
 * DAV-02 device-local sync listing states/tokens and the separate XFER-07
 * transfer journal (with its main-Store generation counter) are deliberately
 * excluded. Corrupt raw collection backups are diagnostic-only and never part
 * of an export.
 * Device-bound Keystore ciphertext fields are left in place here and stripped
 * by [ConfigArchive.export] unless plaintext secrets are explicitly included.
 */
fun AppState.toConfigState(): ConfigState = ConfigState(
    profiles = profiles,
    rules = rules,
    settings = settings,
    syncedFiles = syncedFiles,
)

/** Plaintext secrets supplied by the caller for an encrypted config export. */
@Serializable
data class ConfigSecrets(
    /** profile id -> plaintext server password (context `profile:<id>:password`). */
    val profilePasswords: Map<String, String> = emptyMap(),
    /** profile id -> Base64 PKCS#12 client certificate (context `profile:<id>:client-p12`). */
    val profileClientP12: Map<String, String> = emptyMap(),
    /** profile id -> client certificate password (context `profile:<id>:client-cert-password`). */
    val profileClientCertPasswords: Map<String, String> = emptyMap(),
    /** profile id -> proxy password (context `profile:<id>:proxy-password`). */
    val profileProxyPasswords: Map<String, String> = emptyMap(),
    /** folder rule id -> encryption passphrase (context `rule:<id>:passphrase`). */
    val rulePassphrases: Map<String, String> = emptyMap(),
) {
    fun isEmpty(): Boolean =
        profilePasswords.isEmpty() && profileClientP12.isEmpty() &&
            profileClientCertPasswords.isEmpty() && profileProxyPasswords.isEmpty() &&
            rulePassphrases.isEmpty()

    /** Never render secret values or keys in logs. */
    override fun toString(): String =
        "ConfigSecrets(profilePasswords=${profilePasswords.size}, " +
            "profileClientP12=${profileClientP12.size}, " +
            "profileClientCertPasswords=${profileClientCertPasswords.size}, " +
            "profileProxyPasswords=${profileProxyPasswords.size}, " +
            "rulePassphrases=${rulePassphrases.size})"
}

/**
 * Plaintext secrets decrypted by [ConfigArchive.importArchive], returned
 * separately so the UI phase can re-encrypt them with the local device
 * Keystore. They are never written into [ImportResult.state]:
 *
 * - `profilePasswords[id]` -> `KeystoreCrypto.encrypt(value, ServerSecretContexts.password(id))`
 *   -> `ServerProfile.encryptedPassword`
 * - `profileClientP12[id]` -> `ServerSecretContexts.clientP12(id)` -> `encryptedClientP12`
 * - `profileClientCertPasswords[id]` -> `ServerSecretContexts.clientCertPassword(id)`
 *   -> `encryptedClientCertPassword`
 * - `profileProxyPasswords[id]` -> `ServerSecretContexts.proxyPassword(id)` -> `encryptedProxyPassword`
 * - `rulePassphrases[id]` -> `KeystoreCrypto.encrypt(value, "rule:<id>:passphrase")`
 *   -> `FolderRule.encryptedPassphrase`
 *
 * Entries omitted here (for example a skipped merge collision) must keep the
 * existing device secret or prompt the user to re-enter it.
 */
data class ImportedSecrets(
    val profilePasswords: Map<String, String> = emptyMap(),
    val profileClientP12: Map<String, String> = emptyMap(),
    val profileClientCertPasswords: Map<String, String> = emptyMap(),
    val profileProxyPasswords: Map<String, String> = emptyMap(),
    val rulePassphrases: Map<String, String> = emptyMap(),
) {
    fun isEmpty(): Boolean =
        profilePasswords.isEmpty() && profileClientP12.isEmpty() &&
            profileClientCertPasswords.isEmpty() && profileProxyPasswords.isEmpty() &&
            rulePassphrases.isEmpty()

    fun asConfigSecrets(): ConfigSecrets = ConfigSecrets(
        profilePasswords = profilePasswords,
        profileClientP12 = profileClientP12,
        profileClientCertPasswords = profileClientCertPasswords,
        profileProxyPasswords = profileProxyPasswords,
        rulePassphrases = rulePassphrases,
    )

    /** Never render secret values or keys in logs. */
    override fun toString(): String =
        "ImportedSecrets(profilePasswords=${profilePasswords.size}, " +
            "profileClientP12=${profileClientP12.size}, " +
            "profileClientCertPasswords=${profileClientCertPasswords.size}, " +
            "profileProxyPasswords=${profileProxyPasswords.size}, " +
            "rulePassphrases=${rulePassphrases.size})"
}

/** Authenticated archive metadata (bound into GCM AAD, never secret). */
data class ArchiveMetadata(
    val format: String,
    val formatVersion: Int,
    val payloadSchemaVersion: Int,
    val kdfIterations: Int,
    val createdAtEpochMs: Long,
    val appVersion: String,
    /** True when the decrypted payload actually carried at least one secret. */
    val secretIncluded: Boolean,
)

/**
 * Decrypted, fully validated archive contents before they are merged with the
 * local state. Splitting decryption from [ConfigArchive.mergeArchive] lets the
 * UI run the slow KDF/decrypt work off the main thread (and cancellably) while
 * applying the merge against the FRESH persisted state in one atomic store
 * transaction.
 */
data class OpenedConfigArchive(
    val importedState: ConfigState,
    val secrets: ImportedSecrets,
    val metadata: ArchiveMetadata,
)

enum class ImportMode { REPLACE, MERGE }

/** Collision handling for [ImportMode.MERGE]. No policy overwrites silently. */
enum class MergeConflictPolicy {
    /** Default: any profile/rule id collision fails the import. */
    FAIL,
    /**
     * Keep existing colliding profiles/rules (and their records/secrets).
     * Imported rules for a skipped profile are only added when the archive
     * profile points at the same account (base URL/username) as the existing
     * profile; otherwise those rules, their records and secrets are skipped
     * and reported through [ImportResult.skippedRuleIds]/[ImportResult.warnings].
     */
    SKIP_EXISTING,
    /** Explicitly replace colliding profiles/rules (archived secrets clear them). */
    REPLACE_EXISTING,
}

data class ImportOptions(
    val mode: ImportMode = ImportMode.REPLACE,
    val conflictPolicy: MergeConflictPolicy = MergeConflictPolicy.FAIL,
)

data class ImportResult(
    val state: ConfigState,
    val secrets: ImportedSecrets,
    val metadata: ArchiveMetadata,
    val mode: ImportMode,
    val skippedProfileIds: Set<String> = emptySet(),
    val skippedRuleIds: Set<String> = emptySet(),
    val replacedProfileIds: Set<String> = emptySet(),
    val replacedRuleIds: Set<String> = emptySet(),
    /** Secret-free, id-free notes about entries skipped for safety (for example account mismatch). */
    val warnings: List<String> = emptyList(),
)

enum class ConfigArchiveError {
    INVALID_PASSPHRASE,
    OVERSIZED_ARCHIVE,
    OVERSIZED_PAYLOAD,
    MALFORMED_ARCHIVE,
    MALFORMED_PAYLOAD,
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_VERSION,
    INVALID_HEADER,
    INVALID_KDF_PARAMETERS,
    DECRYPT_FAILED,
    INVALID_CONFIG,
    CONFLICT,
}

/** Secret-free archive failure. Messages never include values, paths or ids. */
class ConfigArchiveException(
    val error: ConfigArchiveError,
    message: String,
) : Exception(message)

@Serializable
internal data class ConfigPayload(
    val profiles: List<ServerProfile> = emptyList(),
    val rules: List<FolderRule> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val syncedFiles: List<SyncedFileRecord> = emptyList(),
    val secrets: ConfigSecrets? = null,
) {
    override fun toString(): String =
        "ConfigPayload(profiles=${profiles.size}, rules=${rules.size}, " +
            "syncedFiles=${syncedFiles.size}, secrets=${secrets != null})"
}

@Serializable
private data class ArchiveEnvelope(
    val format: String,
    val formatVersion: Int,
    val kdf: ArchiveKdf,
    val cipher: ArchiveCipher,
    val createdAtEpochMs: Long,
    val appVersion: String,
    val payloadSchemaVersion: Int,
    val ciphertext: String,
)

@Serializable
private data class ArchiveKdf(
    val algorithm: String,
    val salt: String,
    val iterations: Int,
)

@Serializable
private data class ArchiveCipher(
    val algorithm: String,
    val nonce: String,
)

/**
 * SEC-02 encrypted configuration export/import engine (pure JVM).
 *
 * ## Format
 * Versioned JSON envelope:
 * `format="webdav-sync-config"`, `formatVersion=1`,
 * `kdf={algorithm="PBKDF2WithHmacSHA256", salt=Base64(16 random bytes),
 * iterations=310000}`, `cipher={algorithm="AES-256-GCM",
 * nonce=Base64(12 random bytes)}`, `createdAtEpochMs`, `appVersion`,
 * `payloadSchemaVersion=1`, and `ciphertext=Base64(AES-GCM ciphertext+tag)`.
 *
 * The key is PBKDF2-HMAC-SHA256 (256-bit) with a fresh random salt; each
 * export uses a fresh random nonce. GCM AAD binds every header field
 * (format, versions, KDF algorithm/salt/iterations, cipher algorithm, nonce,
 * timestamp, app version and payload schema version), so header/payload
 * tampering fails authentication. Import enforces KDF iteration bounds
 * ([KDF_MIN_ITERATIONS]..[KDF_MAX_ITERATIONS]), strict canonical Base64,
 * strict UTF-8/JSON with duplicate object keys rejected (including nested
 * objects and escaped-equivalent keys, scanned before validation), and
 * byte/count/string caps; decryption failures return one generic
 * [ConfigArchiveError.DECRYPT_FAILED] error (wrong passphrase and tampering
 * are indistinguishable).
 *
 * ## Passphrase
 * Passphrases are Unicode NFC-normalized before key derivation, so NFC and
 * NFD spellings of the same passphrase interoperate. They must be non-blank,
 * at least [MIN_PASSPHRASE_CHARS] characters and at most
 * [MAX_PASSPHRASE_CHARS] characters after normalization; blank or too-short
 * passphrases fail with [ConfigArchiveError.INVALID_PASSPHRASE].
 *
 * ## Validation parity
 * Imported and merged state is validated against the same pure rules used by
 * the runtime: KDF/header bounds, [FileFilter.validate] (regex length/compile,
 * glob list count/length/blank rules, size/date bounds), [ScheduleSpec]
 * validation via [ScheduleEvaluator.validate]/[CronExpression] (interval,
 * weekday, window start<end, cron syntax and calendar/window intersections),
 * and enabled-rule overlap via [RuleOverlap]. Overlapping enabled rules are
 * rejected with [ConfigArchiveError.INVALID_CONFIG] for both REPLACE and
 * MERGE (including cross overlap between existing and imported rules);
 * disabled rules never conflict, and same-root rules with disjoint extension
 * filters remain allowed per [RuleOverlap].
 *
 * ## Secrets
 * Device-bound Keystore ciphertext fields (`encryptedPassword`,
 * `encryptedClientP12`, `encryptedClientCertPassword`,
 * `encryptedProxyPassword`, `encryptedPassphrase`) are always cleared in the
 * archived state and are rejected if present in an imported payload. Plaintext
 * secrets are included only when `includeSecrets=true` and are encrypted
 * inside the GCM payload (never in the plaintext header); import returns them
 * separately in [ImportResult.secrets] for the caller to re-encrypt with the
 * local device Keystore.
 *
 * ## Import modes
 * - [ImportMode.REPLACE]: result state is the archive state exactly (empty
 *   archive restores default settings/empty collections).
 * - [ImportMode.MERGE]: existing settings are kept; colliding profile/rule ids
 *   follow [MergeConflictPolicy] (default [MergeConflictPolicy.FAIL], never
 *   silent overwrite). Imported rules that are added/replaced take their
 *   imported sync records (replacing existing records for that rule id; if
 *   the archive has no records for an imported rule, any existing records
 *   for that rule id are cleared so no stale baseline survives); skipped
 *   rules keep existing records; replacing a profile with a changed
 *   account (base URL/username) clears existing records for rules on that
 *   profile. When [MergeConflictPolicy.SKIP_EXISTING] keeps an existing
 *   profile whose account differs from the archive profile, imported rules
 *   for that profile id are skipped too (with their records and secrets) and
 *   reported in [ImportResult.skippedRuleIds]/[ImportResult.warnings]; when
 *   the account matches, new imported rules/records attach to the existing
 *   profile. The merged result is revalidated (including enabled-rule
 *   overlap); the operation is pure and either returns a complete consistent
 *   state or throws without mutation. Returned secrets only cover
 *   profiles/rules that were actually added or replaced.
 *
 * ## Memory hygiene / limitations
 * Decrypted payload bytes and UTF-8 payload encode buffers are zeroed in
 * `finally` on success and failure; temporary passphrase `char[]` and
 * PBEKeySpec/derived key material are cleared/destroyed best-effort. JVM
 * `String` instances (archive text, decrypted payload JSON, passphrase) are
 * immutable and cannot be reliably zeroized, and callers holding archive or
 * secret strings should avoid logging them.
 *
 * ## Trash/version notes
 * [SyncedFileRecord] fields (including tombstones, sizes, ETags, hashes,
 * integrity-mismatch markers and timestamps) are included. AppState has no separate version/trash metadata
 * collection; physical trash folders and sync resume sidecars live on the
 * SAF/remote filesystem and are not part of this archive. Logs, local
 * transfer diagnostics (XFER-09), sync history/metrics (ARCH-08), the
 * device-local derived local hash cache/index (SYNC-01/ARCH-04) and
 * corruption flags are not config and are excluded (archives remain
 * backward-compatible; logs and the local observability collections are never
 * read or modified by import). The opt-in
 * [AppSettings.localHashCacheEnabled] setting is a normal strict-boolean
 * setting and is included/validated like every other setting; cache entries
 * themselves are never exported and production import clears the local cache
 * atomically so no stale pre-import hash can be reused. Likewise the SYNC-02
 * [AppSettings.verifyRemoteContent] opt-in is a normal strict-boolean setting
 * (old archives without it decode to default false; non-boolean archive
 * values are rejected as malformed payloads). The DAV-02 S5 per-rule
 * [FolderRule.useSyncCollection] opt-in is likewise a normal strict-boolean
 * rule field included by `encodeDefaults=true`; old archives without it
 * decode to default false, non-boolean archive values are rejected as
 * malformed payloads, and the device-local sync-listing snapshots/tokens it
 * enables remain excluded from archives (import clears them so sync falls
 * back to a full listing).
 *
 * Forward-compatibility limitation (SYNC-01/ARCH-04): [PAYLOAD_SCHEMA_VERSION]
 * intentionally stays 1, matching the existing pattern where every new
 * [AppSettings] field is emitted by `encodeDefaults=true`. Consequently
 * archives exported by this version always include `localHashCacheEnabled`
 * and `verifyRemoteContent`, and older strict readers (`ignoreUnknownKeys=false`) treat those newer
 * archives as malformed. Backward compatibility is preserved: old archives
 * without the field decode with the safe default (disabled). Bumping the
 * schema version was deliberately avoided to keep the archive format and
 * existing version-compatibility behavior unchanged.
 */
object ConfigArchive {
    const val FORMAT = "webdav-sync-config"
    const val FORMAT_VERSION = 1
    const val PAYLOAD_SCHEMA_VERSION = 1
    const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val CIPHER_ALGORITHM = "AES-256-GCM"
    const val KDF_MIN_ITERATIONS = 210_000
    const val KDF_MAX_ITERATIONS = 310_000
    const val KDF_DEFAULT_ITERATIONS = 310_000
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val MAX_ARCHIVE_BYTES = 16 * 1024 * 1024
    const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024
    const val MIN_PASSPHRASE_CHARS = 8
    const val MAX_PASSPHRASE_CHARS = 1024
    const val MAX_APP_VERSION_CHARS = 64
    const val MAX_PROFILES = 200
    const val MAX_RULES = 1_000
    const val MAX_SYNCED_RECORDS = 50_000
    const val MAX_LIST_ITEMS = 1_024
    const val MAX_SCHEDULE_WINDOWS = 256
    const val MAX_ID_CHARS = 128
    const val MAX_NAME_CHARS = 512
    const val MAX_URL_CHARS = 2_048
    const val MAX_PATH_CHARS = 8_192
    const val MAX_FIELD_CHARS = 64 * 1024
    const val MAX_SHORT_FIELD_CHARS = 1_024
    const val MAX_SECRET_CHARS = 4_096
    const val MAX_CLIENT_P12_CHARS = 512 * 1024
    const val MAX_ENCRYPTED_SECRET_CHARS = 1_000_000

    private const val PEM_FIELD_CHARS = MAX_FIELD_CHARS
    private const val TAG_BYTES = TAG_BITS / 8
    private const val MAX_CIPHERTEXT_BYTES = MAX_PAYLOAD_BYTES + TAG_BYTES
    private const val AAD_DOMAIN = "webdav-sync-config-aad-v1"
    private const val MAX_JSON_DEPTH = 256
    private val REQUIRED_PAYLOAD_KEYS = listOf("profiles", "rules", "settings", "syncedFiles")

    private val archiveJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        allowStructuredMapKeys = false
    }

    /**
     * Exports [state] to an encrypted JSON archive.
     *
     * Device-bound secret fields are stripped from the archived profiles/rules
     * even when [secrets] is supplied. Plaintext [secrets] are embedded only
     * when [includeSecrets] is true (and encrypted inside the payload).
     * [appVersion] is caller-supplied metadata; [createdAtEpochMs] defaults to
     * the current wall clock.
     */
    fun export(
        state: ConfigState,
        passphrase: String,
        includeSecrets: Boolean = false,
        secrets: ConfigSecrets? = null,
        createdAtEpochMs: Long = System.currentTimeMillis(),
        appVersion: String = "",
    ): String {
        validatePassphrase(passphrase)
        validateState(state, rejectDeviceBoundSecrets = false)
        val stripped = stripDeviceBoundSecrets(state)
        validateState(stripped, rejectDeviceBoundSecrets = true)
        val profileIds = stripped.profiles.mapTo(HashSet()) { it.id }
        val ruleIds = stripped.rules.mapTo(HashSet()) { it.id }
        val archivedSecrets = if (includeSecrets && secrets != null) {
            normalizeExportSecrets(secrets, profileIds, ruleIds)
        } else {
            null
        }
        val payload = ConfigPayload(
            profiles = stripped.profiles,
            rules = stripped.rules,
            settings = stripped.settings,
            syncedFiles = stripped.syncedFiles,
            secrets = archivedSecrets,
        )
        val payloadJson = archiveJson.encodeToString(ConfigPayload.serializer(), payload)
        return sealRawPayload(payloadJson, passphrase, createdAtEpochMs, appVersion)
    }

    /**
     * Encrypts an already-built payload without config validation. Internal so
     * format/import tests can produce authenticated invalid payloads; normal
     * callers must use [export].
     */
    internal fun sealPayload(
        payload: ConfigPayload,
        passphrase: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): String {
        validatePassphrase(passphrase)
        validateArchiveMetadata(createdAtEpochMs, appVersion)
        val payloadJson = archiveJson.encodeToString(ConfigPayload.serializer(), payload)
        return sealRawPayload(payloadJson, passphrase, createdAtEpochMs, appVersion)
    }

    /** Internal format seam: encrypts raw payload JSON after size validation. */
    internal fun sealRawPayload(
        payloadJson: String,
        passphrase: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): String {
        val normalizedPassphrase = validatePassphrase(passphrase)
        validateArchiveMetadata(createdAtEpochMs, appVersion)
        if (payloadJson.length > MAX_PAYLOAD_BYTES) throw oversizedPayload()
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        try {
            return sealPayloadBytes(payloadBytes, normalizedPassphrase, createdAtEpochMs, appVersion)
        } finally {
            payloadBytes.fill(0)
        }
    }

    /**
     * Internal format/test seam: encrypts raw payload bytes (which are zeroed
     * in `finally` on success and failure). Used to forge authenticated
     * invalid-UTF-8 payload tests.
     */
    internal fun sealRawPayloadBytes(
        payloadBytes: ByteArray,
        passphrase: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): String {
        val normalizedPassphrase = validatePassphrase(passphrase)
        validateArchiveMetadata(createdAtEpochMs, appVersion)
        try {
            return sealPayloadBytes(payloadBytes, normalizedPassphrase, createdAtEpochMs, appVersion)
        } finally {
            payloadBytes.fill(0)
        }
    }

    private fun sealPayloadBytes(
        payloadBytes: ByteArray,
        normalizedPassphrase: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): String {
        if (payloadBytes.size > MAX_PAYLOAD_BYTES) throw oversizedPayload()
        val salt = randomBytes(SALT_BYTES)
        val nonce = randomBytes(NONCE_BYTES)
        val iterations = KDF_DEFAULT_ITERATIONS
        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val nonceB64 = Base64.getEncoder().encodeToString(nonce)
        val aad = buildAad(
            format = FORMAT,
            formatVersion = FORMAT_VERSION,
            kdfAlgorithm = KDF_ALGORITHM,
            saltB64 = saltB64,
            iterations = iterations,
            cipherAlgorithm = CIPHER_ALGORITHM,
            nonceB64 = nonceB64,
            createdAtEpochMs = createdAtEpochMs,
            appVersion = appVersion,
            payloadSchemaVersion = PAYLOAD_SCHEMA_VERSION,
        )
        val ciphertext = try {
            encryptAesGcm(payloadBytes, normalizedPassphrase, salt, iterations, nonce, aad)
        } catch (_: Exception) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_CONFIG,
                "Could not encrypt the configuration archive.",
            )
        }
        val envelope = ArchiveEnvelope(
            format = FORMAT,
            formatVersion = FORMAT_VERSION,
            kdf = ArchiveKdf(KDF_ALGORITHM, saltB64, iterations),
            cipher = ArchiveCipher(CIPHER_ALGORITHM, nonceB64),
            createdAtEpochMs = createdAtEpochMs,
            appVersion = appVersion,
            payloadSchemaVersion = PAYLOAD_SCHEMA_VERSION,
            ciphertext = Base64.getEncoder().encodeToString(ciphertext),
        )
        return archiveJson.encodeToString(ArchiveEnvelope.serializer(), envelope)
    }

    /**
     * Decrypts and validates a JSON archive string without merging it into any
     * local state. Pure: no state is mutated. Use [mergeArchive] with the
     * freshest persisted state immediately before applying.
     */
    fun openArchive(
        archive: String,
        passphrase: String,
    ): OpenedConfigArchive {
        if (archive.length > MAX_ARCHIVE_BYTES || utf8ByteLengthExceeds(archive, MAX_ARCHIVE_BYTES)) {
            throw oversizedArchive()
        }
        return openArchiveText(archive, passphrase)
    }

    /** Decrypts and validates a UTF-8 archive byte array. Pure: no state is mutated. */
    fun openArchive(
        archive: ByteArray,
        passphrase: String,
    ): OpenedConfigArchive {
        if (archive.size > MAX_ARCHIVE_BYTES) throw oversizedArchive()
        val text = decodeUtf8Strict(archive) ?: throw malformedArchive()
        return openArchiveText(text, passphrase)
    }

    /**
     * Resolves [opened] against [existing] using [options]. Pure: no state is
     * mutated. REPLACE ignores existing state; MERGE validates and merges with
     * the supplied state, so callers passing freshly loaded state cannot
     * overwrite concurrent record updates.
     */
    fun mergeArchive(
        opened: OpenedConfigArchive,
        existing: ConfigState? = null,
        options: ImportOptions = ImportOptions(),
    ): ImportResult = when (options.mode) {
        ImportMode.REPLACE -> {
            validateState(opened.importedState, rejectDeviceBoundSecrets = true)
            ImportResult(
                state = opened.importedState,
                secrets = opened.secrets,
                metadata = opened.metadata,
                mode = ImportMode.REPLACE,
            )
        }
        ImportMode.MERGE -> merge(
            existing = existing ?: ConfigState(),
            imported = opened.importedState,
            importedSecrets = opened.secrets,
            metadata = opened.metadata,
            conflictPolicy = options.conflictPolicy,
        )
    }

    /** Imports a JSON archive string. Pure: no state is mutated. */
    fun importArchive(
        archive: String,
        passphrase: String,
        existing: ConfigState? = null,
        options: ImportOptions = ImportOptions(),
    ): ImportResult = mergeArchive(openArchive(archive, passphrase), existing, options)

    /** Imports a UTF-8 archive byte array. Pure: no state is mutated. */
    fun importArchive(
        archive: ByteArray,
        passphrase: String,
        existing: ConfigState? = null,
        options: ImportOptions = ImportOptions(),
    ): ImportResult = mergeArchive(openArchive(archive, passphrase), existing, options)

    private fun openArchiveText(
        archive: String,
        passphrase: String,
    ): OpenedConfigArchive {
        val normalizedPassphrase = validatePassphrase(passphrase)
        if (!hasUniqueJsonKeys(archive)) throw malformedArchive()
        val envelope = try {
            archiveJson.decodeFromString(ArchiveEnvelope.serializer(), archive)
        } catch (_: Exception) {
            throw malformedArchive()
        }
        if (envelope.format != FORMAT) {
            throw ConfigArchiveException(
                ConfigArchiveError.UNSUPPORTED_FORMAT,
                "This file is not a WebDAV Sync configuration archive.",
            )
        }
        if (envelope.formatVersion != FORMAT_VERSION || envelope.payloadSchemaVersion != PAYLOAD_SCHEMA_VERSION) {
            throw ConfigArchiveException(
                ConfigArchiveError.UNSUPPORTED_VERSION,
                "This archive version is not supported by this app version.",
            )
        }
        if (envelope.kdf.algorithm != KDF_ALGORITHM) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_KDF_PARAMETERS,
                "Unsupported archive key-derivation algorithm.",
            )
        }
        val iterations = envelope.kdf.iterations
        if (iterations < KDF_MIN_ITERATIONS || iterations > KDF_MAX_ITERATIONS) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_KDF_PARAMETERS,
                "Archive key-derivation parameters are outside the allowed range.",
            )
        }
        val salt = decodeStrictBase64Exact(envelope.kdf.salt, SALT_BYTES)
            ?: throw ConfigArchiveException(
                ConfigArchiveError.INVALID_KDF_PARAMETERS,
                "Archive key-derivation salt is invalid.",
            )
        if (envelope.cipher.algorithm != CIPHER_ALGORITHM) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_HEADER,
                "Unsupported archive encryption algorithm.",
            )
        }
        val nonce = decodeStrictBase64Exact(envelope.cipher.nonce, NONCE_BYTES)
            ?: throw ConfigArchiveException(
                ConfigArchiveError.INVALID_HEADER,
                "Archive encryption nonce is invalid.",
            )
        validateArchiveMetadata(envelope.createdAtEpochMs, envelope.appVersion)
        val maxCipherB64 = ((MAX_CIPHERTEXT_BYTES + 2) / 3) * 4
        if (envelope.ciphertext.length > maxCipherB64) throw oversizedPayload()
        val ciphertext = decodeStrictBase64Any(envelope.ciphertext, maxCipherB64)
            ?: throw malformedArchive()
        if (ciphertext.size > MAX_CIPHERTEXT_BYTES) throw oversizedPayload()
        if (ciphertext.size <= TAG_BYTES) throw malformedArchive()
        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val nonceB64 = Base64.getEncoder().encodeToString(nonce)
        val aad = buildAad(
            format = envelope.format,
            formatVersion = envelope.formatVersion,
            kdfAlgorithm = envelope.kdf.algorithm,
            saltB64 = saltB64,
            iterations = iterations,
            cipherAlgorithm = envelope.cipher.algorithm,
            nonceB64 = nonceB64,
            createdAtEpochMs = envelope.createdAtEpochMs,
            appVersion = envelope.appVersion,
            payloadSchemaVersion = envelope.payloadSchemaVersion,
        )
        val plaintext = try {
            decryptAesGcm(ciphertext, normalizedPassphrase, salt, iterations, nonce, aad)
        } catch (_: Exception) {
            throw decryptFailed()
        }
        val payloadText = try {
            if (plaintext.isEmpty()) throw malformedPayload()
            decodeUtf8Strict(plaintext) ?: throw malformedPayload()
        } finally {
            plaintext.fill(0)
        }
        if (!hasUniqueJsonKeys(payloadText)) throw malformedPayload()
        val payloadElement = try {
            archiveJson.parseToJsonElement(payloadText)
        } catch (_: Exception) {
            throw malformedPayload()
        }
        if (payloadElement !is JsonObject) throw malformedPayload()
        for (key in REQUIRED_PAYLOAD_KEYS) {
            if (key !in payloadElement) throw malformedPayload()
        }
        // Strict boolean validation for DAV-02 S5 opt-in rule fields before
        // kotlinx decoding can coerce/ignore a non-boolean JSON value.
        if (!hasStrictRuleBooleanFields(payloadElement)) throw malformedPayload()
        val payload = try {
            archiveJson.decodeFromJsonElement(ConfigPayload.serializer(), payloadElement)
        } catch (_: Exception) {
            throw malformedPayload()
        }
        validateArchivePayload(payload)

        val importedState = ConfigState(
            profiles = payload.profiles.map(::normalizeImportedProfile),
            rules = payload.rules.map(::normalizeImportedRule),
            settings = payload.settings,
            syncedFiles = payload.syncedFiles,
        )
        val allImportedSecrets = normalizeImportedSecrets(payload.secrets)
        val metadata = ArchiveMetadata(
            format = envelope.format,
            formatVersion = envelope.formatVersion,
            payloadSchemaVersion = envelope.payloadSchemaVersion,
            kdfIterations = iterations,
            createdAtEpochMs = envelope.createdAtEpochMs,
            appVersion = envelope.appVersion,
            secretIncluded = !allImportedSecrets.isEmpty(),
        )

        return OpenedConfigArchive(
            importedState = importedState,
            secrets = allImportedSecrets,
            metadata = metadata,
        )
    }

    private fun merge(
        existing: ConfigState,
        imported: ConfigState,
        importedSecrets: ImportedSecrets,
        metadata: ArchiveMetadata,
        conflictPolicy: MergeConflictPolicy,
    ): ImportResult {
        validateState(existing, rejectDeviceBoundSecrets = false)
        val existingProfileIndex = existing.profiles.withIndex().associate { (i, p) -> p.id to i }
        val existingRuleIndex = existing.rules.withIndex().associate { (i, r) -> r.id to i }
        val profileCollisions = imported.profiles.filter { it.id in existingProfileIndex }
        val ruleCollisions = imported.rules.filter { it.id in existingRuleIndex }
        if (conflictPolicy == MergeConflictPolicy.FAIL &&
            (profileCollisions.isNotEmpty() || ruleCollisions.isNotEmpty())
        ) {
            throw ConfigArchiveException(
                ConfigArchiveError.CONFLICT,
                "Import conflicts with existing servers or folder rules. Choose replace or skip.",
            )
        }

        val mergedProfiles = existing.profiles.toMutableList()
        val importedProfileIds = linkedSetOf<String>()
        val skippedProfileIds = linkedSetOf<String>()
        val replacedProfileIds = linkedSetOf<String>()
        val accountChangedProfileIds = HashSet<String>()
        val accountMismatchedSkippedProfileIds = HashSet<String>()
        for (profile in imported.profiles) {
            val idx = existingProfileIndex[profile.id]
            if (idx == null) {
                mergedProfiles += profile
                importedProfileIds += profile.id
            } else {
                when (conflictPolicy) {
                    MergeConflictPolicy.FAIL -> throw ConfigArchiveException(
                        ConfigArchiveError.CONFLICT,
                        "Import conflicts with existing servers or folder rules. Choose replace or skip.",
                    )
                    MergeConflictPolicy.SKIP_EXISTING -> {
                        skippedProfileIds += profile.id
                        if (!RuleOverlap.sameProfileAccount(existing.profiles[idx], profile)) {
                            accountMismatchedSkippedProfileIds += profile.id
                        }
                    }
                    MergeConflictPolicy.REPLACE_EXISTING -> {
                        val old = mergedProfiles[idx]
                        if (!RuleOverlap.sameProfileAccount(old, profile)) {
                            accountChangedProfileIds += profile.id
                        }
                        mergedProfiles[idx] = profile
                        importedProfileIds += profile.id
                        replacedProfileIds += profile.id
                    }
                }
            }
        }

        val mergedRules = existing.rules.toMutableList()
        val importedRuleIds = linkedSetOf<String>()
        val skippedRuleIds = linkedSetOf<String>()
        val replacedRuleIds = linkedSetOf<String>()
        for (rule in imported.rules) {
            val idx = existingRuleIndex[rule.id]
            if (idx == null) {
                if (rule.profileId in accountMismatchedSkippedProfileIds) {
                    // The retained existing profile points at a different account:
                    // attaching archive rules/records would reuse archive ETags/hashes
                    // against the wrong server/account. Skip the rule, its records
                    // and its secrets (imported records/secrets are filtered below).
                    skippedRuleIds += rule.id
                } else {
                    mergedRules += rule
                    importedRuleIds += rule.id
                }
            } else {
                when (conflictPolicy) {
                    MergeConflictPolicy.FAIL -> throw ConfigArchiveException(
                        ConfigArchiveError.CONFLICT,
                        "Import conflicts with existing servers or folder rules. Choose replace or skip.",
                    )
                    MergeConflictPolicy.SKIP_EXISTING -> skippedRuleIds += rule.id
                    MergeConflictPolicy.REPLACE_EXISTING -> {
                        mergedRules[idx] = rule
                        importedRuleIds += rule.id
                        replacedRuleIds += rule.id
                    }
                }
            }
        }

        val existingRulesById = existing.rules.associateBy { it.id }
        val keptExistingRecords = existing.syncedFiles.filter { record ->
            if (record.ruleId in importedRuleIds) {
                false
            } else {
                val profileId = existingRulesById[record.ruleId]?.profileId
                profileId == null || profileId !in accountChangedProfileIds
            }
        }
        val importedRecords = imported.syncedFiles.filter { it.ruleId in importedRuleIds }
        val mergedState = ConfigState(
            profiles = mergedProfiles,
            rules = mergedRules,
            settings = existing.settings,
            syncedFiles = keptExistingRecords + importedRecords,
        )
        validateState(mergedState, rejectDeviceBoundSecrets = false)
        val resultSecrets = filterImportedSecrets(importedSecrets, importedProfileIds, importedRuleIds)
        val warnings = if (accountMismatchedSkippedProfileIds.isEmpty()) {
            emptyList()
        } else {
            listOf(
                "Imported rules and records for a skipped server profile with a different account were skipped.",
            )
        }
        return ImportResult(
            state = mergedState,
            secrets = resultSecrets,
            metadata = metadata,
            mode = ImportMode.MERGE,
            skippedProfileIds = skippedProfileIds,
            skippedRuleIds = skippedRuleIds,
            replacedProfileIds = replacedProfileIds,
            replacedRuleIds = replacedRuleIds,
            warnings = warnings,
        )
    }

    private fun filterImportedSecrets(
        secrets: ImportedSecrets,
        profileIds: Set<String>,
        ruleIds: Set<String>,
    ): ImportedSecrets = ImportedSecrets(
        profilePasswords = secrets.profilePasswords.filterKeys { it in profileIds },
        profileClientP12 = secrets.profileClientP12.filterKeys { it in profileIds },
        profileClientCertPasswords = secrets.profileClientCertPasswords.filterKeys { it in profileIds },
        profileProxyPasswords = secrets.profileProxyPasswords.filterKeys { it in profileIds },
        rulePassphrases = secrets.rulePassphrases.filterKeys { it in ruleIds },
    )

    /**
     * Strictly validates DAV-02 S5 rule boolean fields in the raw payload
     * element: when present `useSyncCollection` must be a JSON boolean
     * (`true`/`false`), never a string/number/null/object/array. Missing
     * fields keep the legacy default false. Returns false on malformed shape
     * so the caller rejects the payload.
     */
    private fun hasStrictRuleBooleanFields(payload: JsonObject): Boolean {
        val rules = payload["rules"] ?: return true
        if (rules !is kotlinx.serialization.json.JsonArray) return true
        for (item in rules) {
            if (item !is JsonObject) continue
            val raw = item["useSyncCollection"] ?: continue
            val primitive = raw as? kotlinx.serialization.json.JsonPrimitive ?: return false
            if (primitive.isString) return false
            if (primitive.content != "true" && primitive.content != "false") return false
        }
        return true
    }

    private fun validateArchivePayload(payload: ConfigPayload) {
        validateState(
            ConfigState(
                profiles = payload.profiles,
                rules = payload.rules,
                settings = payload.settings,
                syncedFiles = payload.syncedFiles,
            ),
            rejectDeviceBoundSecrets = true,
        )
        validateSecrets(
            payload.secrets,
            payload.profiles.mapTo(HashSet()) { it.id },
            payload.rules.mapTo(HashSet()) { it.id },
        )
    }

    private fun validateState(state: ConfigState, rejectDeviceBoundSecrets: Boolean) {
        if (state.profiles.size > MAX_PROFILES) invalid("Too many server profiles in the configuration.")
        if (state.rules.size > MAX_RULES) invalid("Too many folder rules in the configuration.")
        if (state.syncedFiles.size > MAX_SYNCED_RECORDS) invalid("Too many sync records in the configuration.")
        val profileIds = HashSet<String>()
        for (profile in state.profiles) {
            validateProfile(profile, rejectDeviceBoundSecrets)
            if (!profileIds.add(profile.id)) invalid("Duplicate server profile id in the configuration.")
        }
        val ruleIds = HashSet<String>()
        for (rule in state.rules) {
            validateRule(rule, rejectDeviceBoundSecrets)
            if (!ruleIds.add(rule.id)) invalid("Duplicate folder rule id in the configuration.")
        }
        for (rule in state.rules) {
            if (rule.profileId !in profileIds) invalid("A folder rule references a missing server profile.")
        }
        val enabledRules = ArrayList<FolderRule>()
        for (rule in state.rules) {
            if (!rule.enabled) continue
            if (RuleOverlap.conflictsWith(rule, enabledRules, state.profiles).isNotEmpty()) {
                invalid("Enabled folder rules overlap.")
            }
            enabledRules += rule
        }
        validateSettings(state.settings)
        val recordKeys = HashSet<Pair<String, String>>()
        for (record in state.syncedFiles) {
            validateRecord(record)
            if (record.ruleId !in ruleIds) invalid("A sync record references a missing folder rule.")
            if (!recordKeys.add(record.ruleId to record.relativePath)) {
                invalid("Duplicate sync record for the same rule and path.")
            }
        }
    }

    private fun validateProfile(profile: ServerProfile, rejectDeviceBoundSecrets: Boolean) {
        requireId(profile.id, "server profile")
        requireBounded(profile.name, MAX_NAME_CHARS, "Server profile name")
        if (profile.baseUrl.length > MAX_URL_CHARS) invalid("Server profile Base URL is too long.")
        if (WebDavUrl.legacyUserInfo(profile.baseUrl) != null) {
            invalid("Server profile Base URL must not contain embedded credentials.")
        }
        if (WebDavUrl.validateAndNormalize(profile.baseUrl).error != null) {
            invalid("Server profile Base URL is invalid.")
        }
        requireBounded(profile.username, MAX_SHORT_FIELD_CHARS, "Server profile username")
        validateDeviceBoundSecret(
            profile.encryptedPassword,
            rejectDeviceBoundSecrets,
        )
        requireBounded(profile.pinnedCertSha256, MAX_SHORT_FIELD_CHARS, "Server certificate pin")
        if (profile.connectTimeoutSeconds !in 1..600 ||
            profile.readTimeoutSeconds !in 1..600 ||
            profile.writeTimeoutSeconds !in 1..600
        ) {
            invalid("Server profile timeout settings are invalid.")
        }
        if (profile.maxRequestAttempts !in 1..10) invalid("Server profile retry setting is invalid.")
        if (ProxyConfig.validate(
                profile.proxyType,
                profile.proxyHost,
                profile.proxyPort,
                profile.proxyUsername,
            ) != null
        ) {
            invalid("Server profile proxy settings are invalid.")
        }
        profile.proxyHost?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Proxy host") }
        profile.proxyUsername?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Proxy username") }
        profile.customCaPem?.let { requireBounded(it, PEM_FIELD_CHARS, "Custom CA certificate") }
        validateDeviceBoundSecret(profile.encryptedClientP12, rejectDeviceBoundSecrets)
        validateDeviceBoundSecret(profile.encryptedClientCertPassword, rejectDeviceBoundSecrets)
        validateDeviceBoundSecret(profile.encryptedProxyPassword, rejectDeviceBoundSecrets)
        validateCapabilities(profile)
    }

    private fun validateCapabilities(profile: ServerProfile) {
        val caps = profile.lastCapabilities ?: return
        if (caps.davClasses.size > MAX_LIST_ITEMS ||
            caps.allowedMethods.size > MAX_LIST_ITEMS ||
            caps.supportedReports.size > MAX_LIST_ITEMS ||
            caps.notes.size > MAX_LIST_ITEMS ||
            caps.errors.size > MAX_LIST_ITEMS
        ) {
            invalid("Server capability metadata is too large.")
        }
        caps.allowedMethods.forEach { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Capability method") }
        caps.supportedReports.forEach { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Capability report") }
        caps.notes.forEach { requireBounded(it, MAX_FIELD_CHARS, "Capability note") }
        caps.errors.forEach { requireBounded(it, MAX_FIELD_CHARS, "Capability error") }
        caps.serverHeader?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Server header") }
        caps.msAuthorVia?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Server header") }
        // DAV-07 L2 derived lock coordination must never claim support without
        // the three proven prerequisites (the model and serializer already
        // normalize fail-closed; this is defense in depth for persisted state).
        if (caps.lockCoordinationSupported &&
            !(caps.unlockSupported &&
                caps.lockDiscoverySupported == true &&
                caps.exclusiveWriteLockSupported == true)
        ) {
            invalid("Server capability lock coordination metadata is invalid.")
        }
        profile.lastCapabilitiesAtEpochMs?.let {
            if (it < 0L) invalid("Server capability timestamp is invalid.")
        }
    }

    private fun validateRule(rule: FolderRule, rejectDeviceBoundSecrets: Boolean) {
        requireId(rule.id, "folder rule")
        requireId(rule.profileId, "folder rule server profile")
        requireBounded(rule.name, MAX_NAME_CHARS, "Folder rule name")
        requireBounded(rule.localTreeUri, MAX_PATH_CHARS, "Folder rule local folder")
        requireBounded(rule.localLabel, MAX_NAME_CHARS, "Folder rule local label")
        requireBounded(rule.remotePath, MAX_PATH_CHARS, "Folder rule remote path")
        if (MediaStoreRuleConfig.validate(rule) != null) {
            invalid("Folder rule local source is invalid.")
        }
        if (rule.deleteAfterDays < 0) invalid("Folder rule retention setting is invalid.")
        if (rule.trashRetentionDays < 0) invalid("Folder rule trash retention setting is invalid.")
        validateStringList(rule.includeExtensions, "Folder rule include extensions")
        validateStringList(rule.excludeExtensions, "Folder rule exclude extensions")
        validateStringList(rule.allowedWifiNames, "Folder rule Wi-Fi names")
        validateStringList(rule.includePatterns, "Folder rule include patterns")
        validateStringList(rule.excludePatterns, "Folder rule exclude patterns")
        if (FileFilter.fromRule(rule).validate().isNotEmpty()) {
            invalid("Folder rule filter settings are invalid.")
        }
        if (rule.priority !in -10..10) invalid("Folder rule priority is invalid.")
        if (rule.scheduleHours !in 0..24) invalid("Folder rule schedule setting is invalid.")
        if (rule.minBatteryPercent !in 0..100) invalid("Folder rule battery threshold is invalid.")
        if (rule.minNetworkSpeedKbps < 0) invalid("Folder rule network speed setting is invalid.")
        for (value in listOf(
            rule.uploadLimitKiBps,
            rule.downloadLimitKiBps,
            rule.meteredUploadLimitKiBps,
            rule.meteredDownloadLimitKiBps,
        )) {
            if (value != null && !Bandwidth.isValidKiBps(value)) {
                invalid("Folder rule bandwidth limit setting is invalid.")
            }
        }
        if (SafetyLimits.validateRule(rule).isNotEmpty()) {
            invalid("Folder rule safety settings are invalid.")
        }
        validateScheduleSpec(rule.scheduleSpec)
        validateDeviceBoundSecret(rule.encryptedPassphrase, rejectDeviceBoundSecrets)
    }

    private fun validateSettings(settings: AppSettings) {
        if (settings.scheduleHours !in 0..24) invalid("Global schedule setting is invalid.")
        if (settings.minBatteryPercent !in 0..100) invalid("Global battery threshold is invalid.")
        if (settings.minNetworkSpeedKbps < 0) invalid("Global network speed setting is invalid.")
        for (value in listOf(
            settings.uploadLimitKiBps,
            settings.downloadLimitKiBps,
            settings.meteredUploadLimitKiBps,
            settings.meteredDownloadLimitKiBps,
        )) {
            if (!Bandwidth.isValidKiBps(value)) invalid("Global bandwidth limit setting is invalid.")
        }
        val levels = LogRedactionLevel.entries.map { it.name }
        if (settings.logRedactionLevel !in levels) invalid("Log redaction setting is invalid.")
        if (settings.appLockTimeoutSeconds !in AppLockPolicy.ALLOWED_TIMEOUT_SECONDS) {
            invalid("App lock timeout setting is invalid.")
        }
        if (SafetyLimits.validate(settings).isNotEmpty()) {
            invalid("Global safety settings are invalid.")
        }
        validateScheduleSpec(settings.scheduleSpec)
    }

    private fun validateScheduleSpec(spec: ScheduleSpec?) {
        if (spec == null) return
        if (spec.windows.size > MAX_SCHEDULE_WINDOWS) invalid("Too many schedule windows.")
        spec.cron?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Schedule cron expression") }
        if (ScheduleEvaluator.validate(spec).isNotEmpty()) {
            invalid("Schedule settings are invalid.")
        }
    }

    private fun validateRecord(record: SyncedFileRecord) {
        requireBounded(record.localUri, MAX_PATH_CHARS, "Sync record local URI")
        requireId(record.ruleId, "sync record folder rule")
        requireBounded(record.relativePath, MAX_PATH_CHARS, "Sync record relative path")
        if (record.syncedAtEpochMs < 0L) invalid("Sync record timestamp is invalid.")
        requireBounded(record.direction, MAX_SHORT_FIELD_CHARS, "Sync record direction")
        if (record.localSize < 0L || record.remoteSize < 0L) invalid("Sync record size is invalid.")
        if (record.localModified < 0L || record.remoteModified < 0L) {
            invalid("Sync record modified time is invalid.")
        }
        record.remoteEtag?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Sync record ETag") }
        record.localHash?.let { requireBounded(it, MAX_SHORT_FIELD_CHARS, "Sync record content hash") }
    }

    private fun validateSecrets(
        secrets: ConfigSecrets?,
        profileIds: Set<String>,
        ruleIds: Set<String>,
    ) {
        if (secrets == null) return
        validateSecretMap(secrets.profilePasswords, profileIds, MAX_SECRET_CHARS)
        validateSecretMap(secrets.profileClientP12, profileIds, MAX_CLIENT_P12_CHARS)
        validateSecretMap(secrets.profileClientCertPasswords, profileIds, MAX_SECRET_CHARS)
        validateSecretMap(secrets.profileProxyPasswords, profileIds, MAX_SECRET_CHARS)
        validateSecretMap(secrets.rulePassphrases, ruleIds, MAX_SECRET_CHARS)
    }

    private fun validateSecretMap(map: Map<String, String>, validIds: Set<String>, maxChars: Int) {
        for ((id, value) in map) {
            if (id.isBlank() || id.length > MAX_ID_CHARS || id !in validIds) {
                invalid("Archive secrets reference an unknown entry.")
            }
            if (value.length > maxChars) invalid("A secret value in the archive is too large.")
        }
    }

    private fun normalizeExportSecrets(
        secrets: ConfigSecrets,
        profileIds: Set<String>,
        ruleIds: Set<String>,
    ): ConfigSecrets? {
        validateSecrets(secrets, profileIds, ruleIds)
        val normalized = ConfigSecrets(
            profilePasswords = secrets.profilePasswords.filterValues { it.isNotEmpty() },
            profileClientP12 = secrets.profileClientP12.filterValues { it.isNotEmpty() },
            profileClientCertPasswords = secrets.profileClientCertPasswords.filterValues { it.isNotEmpty() },
            profileProxyPasswords = secrets.profileProxyPasswords.filterValues { it.isNotEmpty() },
            rulePassphrases = secrets.rulePassphrases.filterValues { it.isNotEmpty() },
        )
        return if (normalized.isEmpty()) null else normalized
    }

    private fun normalizeImportedSecrets(secrets: ConfigSecrets?): ImportedSecrets {
        if (secrets == null) return ImportedSecrets()
        return ImportedSecrets(
            profilePasswords = secrets.profilePasswords.filterValues { it.isNotEmpty() },
            profileClientP12 = secrets.profileClientP12.filterValues { it.isNotEmpty() },
            profileClientCertPasswords = secrets.profileClientCertPasswords.filterValues { it.isNotEmpty() },
            profileProxyPasswords = secrets.profileProxyPasswords.filterValues { it.isNotEmpty() },
            rulePassphrases = secrets.rulePassphrases.filterValues { it.isNotEmpty() },
        )
    }

    private fun stripDeviceBoundSecrets(state: ConfigState): ConfigState = ConfigState(
        profiles = state.profiles.map { profile ->
            profile.copy(
                encryptedPassword = "",
                encryptedClientP12 = null,
                encryptedClientCertPassword = null,
                encryptedProxyPassword = null,
            )
        },
        rules = state.rules.map { it.copy(encryptedPassphrase = "") },
        settings = state.settings,
        syncedFiles = state.syncedFiles,
    )

    private fun normalizeImportedProfile(profile: ServerProfile): ServerProfile = profile.copy(
        encryptedPassword = "",
        encryptedClientP12 = profile.encryptedClientP12?.takeIf { it.isNotEmpty() },
        encryptedClientCertPassword = profile.encryptedClientCertPassword?.takeIf { it.isNotEmpty() },
        encryptedProxyPassword = profile.encryptedProxyPassword?.takeIf { it.isNotEmpty() },
    )

    private fun normalizeImportedRule(rule: FolderRule): FolderRule =
        rule.copy(encryptedPassphrase = "")

    private fun validateDeviceBoundSecret(value: String?, rejectInArchive: Boolean) {
        if (value == null) return
        if (value.length > MAX_ENCRYPTED_SECRET_CHARS) invalid("Device-bound secret data is too large.")
        if (rejectInArchive && value.isNotEmpty()) {
            invalid("Configuration archive contains device-bound secret data.")
        }
    }

    private fun requireId(value: String, label: String) {
        if (value.isBlank() || value.length > MAX_ID_CHARS) invalid("A $label id is missing or too long.")
    }

    private fun requireBounded(value: String, maxChars: Int, label: String) {
        if (value.length > maxChars) invalid("$label is too long.")
    }

    private fun validateStringList(list: List<String>, label: String) {
        if (list.size > MAX_LIST_ITEMS) invalid("$label list is too long.")
        for (item in list) {
            if (item.length > MAX_SHORT_FIELD_CHARS) invalid("$label contains an entry that is too long.")
        }
    }

    /**
     * Validates and returns the Unicode NFC-normalized passphrase. Requires a
     * non-blank passphrase of at least [MIN_PASSPHRASE_CHARS] and at most
     * [MAX_PASSPHRASE_CHARS] characters; never includes the value in errors.
     */
    private fun validatePassphrase(passphrase: String): String {
        if (passphrase.length > MAX_PASSPHRASE_CHARS) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_PASSPHRASE,
                "The encryption passphrase is too long.",
            )
        }
        val normalized = try {
            Normalizer.normalize(passphrase, Normalizer.Form.NFC)
        } catch (_: Exception) {
            passphrase
        }
        if (normalized.isBlank()) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_PASSPHRASE,
                "Enter an encryption passphrase.",
            )
        }
        if (normalized.length < MIN_PASSPHRASE_CHARS) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_PASSPHRASE,
                "The encryption passphrase must be at least $MIN_PASSPHRASE_CHARS characters.",
            )
        }
        if (normalized.length > MAX_PASSPHRASE_CHARS) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_PASSPHRASE,
                "The encryption passphrase is too long.",
            )
        }
        return normalized
    }

    private fun validateArchiveMetadata(createdAtEpochMs: Long, appVersion: String) {
        if (createdAtEpochMs < 0L) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_HEADER,
                "Archive timestamp metadata is invalid.",
            )
        }
        if (appVersion.length > MAX_APP_VERSION_CHARS ||
            appVersion.any { it.code < 0x20 || it.code > 0x7E }
        ) {
            throw ConfigArchiveException(
                ConfigArchiveError.INVALID_HEADER,
                "Archive app version metadata is invalid.",
            )
        }
    }

    private fun invalid(message: String): Nothing =
        throw ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, message)

    private fun oversizedArchive(): ConfigArchiveException = ConfigArchiveException(
        ConfigArchiveError.OVERSIZED_ARCHIVE,
        "The configuration archive is too large.",
    )

    private fun oversizedPayload(): ConfigArchiveException = ConfigArchiveException(
        ConfigArchiveError.OVERSIZED_PAYLOAD,
        "The configuration archive payload is too large.",
    )

    private fun malformedArchive(): ConfigArchiveException = ConfigArchiveException(
        ConfigArchiveError.MALFORMED_ARCHIVE,
        "This file is not a valid configuration archive.",
    )

    private fun malformedPayload(): ConfigArchiveException = ConfigArchiveException(
        ConfigArchiveError.MALFORMED_PAYLOAD,
        "The decrypted configuration payload is invalid.",
    )

    private fun decryptFailed(): ConfigArchiveException = ConfigArchiveException(
        ConfigArchiveError.DECRYPT_FAILED,
        "Could not decrypt the archive: wrong passphrase or the file was modified.",
    )

    private fun buildAad(
        format: String,
        formatVersion: Int,
        kdfAlgorithm: String,
        saltB64: String,
        iterations: Int,
        cipherAlgorithm: String,
        nonceB64: String,
        createdAtEpochMs: Long,
        appVersion: String,
        payloadSchemaVersion: Int,
    ): ByteArray {
        val fields = listOf(
            format,
            formatVersion.toString(),
            kdfAlgorithm,
            saltB64,
            iterations.toString(),
            cipherAlgorithm,
            nonceB64,
            createdAtEpochMs.toString(),
            appVersion,
            payloadSchemaVersion.toString(),
        )
        val builder = StringBuilder(AAD_DOMAIN).append('\n')
        for (field in fields) {
            builder.append(field.length).append(':').append(field).append('\n')
        }
        return builder.toString().toByteArray(Charsets.UTF_8)
    }

    private fun randomBytes(size: Int): ByteArray =
        ByteArray(size).also { SecureRandom().nextBytes(it) }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val chars = passphrase.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        try {
            val generated = SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec)
            try {
                val encoded = generated.encoded
                try {
                    return SecretKeySpec(encoded, "AES")
                } finally {
                    encoded.fill(0)
                }
            } finally {
                destroySecretBestEffort(generated)
            }
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun destroySecretBestEffort(secret: Any?) {
        if (secret is Destroyable) {
            runCatching { secret.destroy() }
        }
    }

    private fun encryptAesGcm(
        plaintext: ByteArray,
        passphrase: String,
        salt: ByteArray,
        iterations: Int,
        nonce: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(plaintext)
        } finally {
            destroySecretBestEffort(key)
        }
    }

    private fun decryptAesGcm(
        ciphertext: ByteArray,
        passphrase: String,
        salt: ByteArray,
        iterations: Int,
        nonce: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        } finally {
            destroySecretBestEffort(key)
        }
    }

    private fun decodeStrictBase64Exact(value: String, expectedBytes: Int): ByteArray? {
        val expectedLength = ((expectedBytes + 2) / 3) * 4
        if (value.length != expectedLength) return null
        val decoded = decodeStrictBase64Any(value, expectedLength) ?: return null
        return if (decoded.size == expectedBytes) decoded else null
    }

    private fun decodeStrictBase64Any(value: String, maxChars: Int): ByteArray? {
        if (value.isEmpty() || value.length > maxChars) return null
        val decoded = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (Base64.getEncoder().encodeToString(decoded) != value) return null
        return decoded
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    /** Exact UTF-8 byte length without allocating an encoded copy (saturates at Int.MAX_VALUE). */
    internal fun utf8ByteLength(text: String): Int {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                // JVM UTF-8 replaces an unpaired surrogate with '?' (one byte).
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes >= Int.MAX_VALUE) return Int.MAX_VALUE
            i += step
        }
        return bytes.toInt()
    }

    /** Exact UTF-8 byte-length precheck without allocating an encoded copy. */
    internal fun utf8ByteLengthExceeds(text: String, limit: Int): Boolean {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                // JVM UTF-8 replaces an unpaired surrogate with '?' (one byte).
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes > limit) return true
            i += step
        }
        return false
    }

    private class JsonObjectFrame {
        val keys = HashSet<String>()
        var expectKey = true
    }

    private val JSON_ARRAY_FRAME = Any()

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Bounded linear lexical scan rejecting duplicate object keys (including
     * nested objects and escaped-equivalent keys) before kotlinx's last-wins
     * decoder can hide them. Returns false for malformed JSON or excessive
     * nesting as well; callers map false to the appropriate malformed error.
     */
    internal fun hasUniqueJsonKeys(json: String): Boolean {
        val stack = ArrayList<Any>(8)
        var i = 0
        val n = json.length
        var started = false
        while (i < n) {
            val c = json[i]
            when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> i++
                c == '"' -> {
                    if (stack.isEmpty()) {
                        if (started) return false
                        started = true
                    }
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    val isKey = frame != null && frame.expectKey
                    val key = if (isKey) StringBuilder() else null
                    i++
                    var closed = false
                    while (i < n) {
                        val ch = json[i]
                        when {
                            ch == '"' -> {
                                i++
                                closed = true
                            }
                            ch == '\\' -> {
                                i++
                                if (i >= n) return false
                                val esc = json[i]
                                when (esc) {
                                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                                        key?.append(
                                            when (esc) {
                                                'b' -> '\b'
                                                'f' -> '\u000C'
                                                'n' -> '\n'
                                                'r' -> '\r'
                                                't' -> '\t'
                                                else -> esc
                                            },
                                        )
                                        i++
                                    }
                                    'u' -> {
                                        if (i + 4 >= n) return false
                                        var code = 0
                                        for (k in 1..4) {
                                            val digit = hexDigit(json[i + k])
                                            if (digit < 0) return false
                                            code = (code shl 4) or digit
                                        }
                                        key?.append(code.toChar())
                                        i += 5
                                    }
                                    else -> return false
                                }
                            }
                            ch.code < 0x20 -> return false
                            else -> {
                                key?.append(ch)
                                i++
                            }
                        }
                        if (closed) break
                    }
                    if (!closed) return false
                    if (isKey) {
                        if (!frame!!.keys.add(key.toString())) return false
                        frame.expectKey = false
                    }
                }
                c == '{' -> {
                    if (stack.isEmpty()) {
                        if (started) return false
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) return false
                    if (stack.size >= MAX_JSON_DEPTH) return false
                    stack.add(JsonObjectFrame())
                    i++
                }
                c == '}' -> {
                    if (stack.isEmpty() || stack.last() !is JsonObjectFrame) return false
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == '[' -> {
                    if (stack.isEmpty()) {
                        if (started) return false
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) return false
                    if (stack.size >= MAX_JSON_DEPTH) return false
                    stack.add(JSON_ARRAY_FRAME)
                    i++
                }
                c == ']' -> {
                    if (stack.isEmpty() || stack.last() !== JSON_ARRAY_FRAME) return false
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == ',' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = true
                    i++
                }
                c == ':' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = false
                    i++
                }
                else -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    if (frame != null && frame.expectKey) return false
                    if (stack.isEmpty()) {
                        if (started) return false
                        started = true
                    }
                    var j = i + 1
                    while (j < n) {
                        val cj = json[j]
                        if (cj == ' ' || cj == '\t' || cj == '\n' || cj == '\r' ||
                            cj == '{' || cj == '}' || cj == '[' || cj == ']' ||
                            cj == ',' || cj == ':' || cj == '"'
                        ) {
                            break
                        }
                        j++
                    }
                    i = j
                }
            }
        }
        return stack.isEmpty()
    }
}
