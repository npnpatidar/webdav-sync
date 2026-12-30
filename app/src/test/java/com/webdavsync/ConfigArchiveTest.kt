package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.ThemeMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigPayload
import com.webdavsync.sync.ConfigSecrets
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ImportedSecrets
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.toConfigState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ConfigArchiveTest {

    private val passphrase = "correct horse battery staple ✓"
    private val created = 1_700_000_000_000L
    private val version = "0.6.0"
    private val strictJson = Json { ignoreUnknownKeys = false }

    private fun serverPassword() = "SuperSecretPassword!42"
    private fun clientP12() = "MIIBfakeP12Base64SecretValue0123456789"
    private fun clientP12Password() = "CertSecret#99"
    private fun proxyPassword() = "ProxySecret\$77"
    private fun rulePassphrase() = "RulePassphrase^88"

    private fun profile(
        id: String = "p-1",
        name: String = "सर्वर ✓",
        baseUrl: String = "https://dav.example.com/remote.php/dav/files/me",
        username: String = "me",
    ) = ServerProfile(
        id = id,
        name = name,
        baseUrl = baseUrl,
        username = username,
        encryptedPassword = "DEVICE_PW_CIPHERTEXT_SECRET",
        auth = WebDavAuth.DIGEST,
        pinnedCertSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        connectTimeoutSeconds = 20,
        readTimeoutSeconds = 90,
        writeTimeoutSeconds = 90,
        maxRequestAttempts = 4,
        expectContinue = true,
        http2Enabled = false,
        requireHttps = true,
        customCaPem = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----",
        encryptedClientP12 = "DEVICE_P12_CIPHERTEXT_SECRET",
        encryptedClientCertPassword = "DEVICE_CERT_PW_CIPHERTEXT_SECRET",
        proxyType = "HTTP",
        proxyHost = "proxy.example.com",
        proxyPort = 8080,
        proxyUsername = "proxyuser",
        encryptedProxyPassword = "DEVICE_PROXY_PW_CIPHERTEXT_SECRET",
        lastCapabilities = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("OPTIONS", "PROPFIND", "PUT"),
            serverHeader = "nginx",
            syncCollectionSupported = true,
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            quotaAvailableBytes = 123_456L,
            notes = listOf("note ✓"),
        ),
        lastCapabilitiesAtEpochMs = 1_700_000_000_123L,
    )

    private fun rule(
        id: String = "r-1",
        profileId: String = "p-1",
        name: String = "Фото и документы ✓",
        remotePath: String = "photos/日本語",
        localTreeUri: String = "content://com.android.externalstorage.documents/tree/primary%3AФото",
    ) = FolderRule(
        id = id,
        profileId = profileId,
        name = name,
        localTreeUri = localTreeUri,
        localLabel = "Фото ✓",
        remotePath = remotePath,
        mode = SyncMode.UPLOAD_ONLY,
        includeExtensions = listOf("jpg", "png"),
        excludeExtensions = listOf("tmp"),
        recursive = false,
        deleteAfterDays = 14,
        trashRetentionDays = 7,
        encryptionEnabled = true,
        encryptFilenames = true,
        padEncryptedSizes = true,
        encryptFolderNames = true,
        propagateEdits = true,
        verifyContents = true,
        propagateDeletions = true,
        allowWeakServerEtags = true,
        keepBothConflictCopies = true,
        includeHidden = true,
        perFolderConditions = true,
        scheduleHours = 12,
        networkMode = NetworkMode.ANY_NETWORK,
        allowedWifiNames = listOf("Home ✓", "Office"),
        syncOnRoaming = true,
        chargingOnly = true,
        minBatteryPercent = 25,
        notifySuccess = false,
        encryptedPassphrase = "DEVICE_RULE_PASS_CIPHERTEXT_SECRET",
        enabled = false,
        includePatterns = listOf("**/*.jpg"),
        excludePatterns = listOf("**/cache/**"),
        includeRegex = ".*\\.jpg",
        excludeRegex = ".*\\.tmp",
        minFileSizeBytes = 10L,
        maxFileSizeBytes = 1_000_000L,
        modifiedAfterEpochMs = 100L,
        modifiedBeforeEpochMs = 9_999_999L,
        scheduleSpec = ScheduleSpec(
            intervalMinutes = 60,
            weekdays = setOf(1, 3, 5),
            windows = listOf(TimeWindow(480, 1080)),
            cron = "0 9 * * 1-5",
            skipIfRecentMinutes = 30,
        ),
        priority = -3,
        allowEthernet = false,
        allowUsb = false,
        allowVpn = false,
        pauseInPowerSave = true,
        pauseOnThermalStress = true,
        minNetworkSpeedKbps = 128,
    )

    private fun settings() = AppSettings(
        scheduleHours = 6,
        networkMode = NetworkMode.ANY_NETWORK,
        chargingOnly = true,
        minBatteryPercent = 40,
        themeMode = ThemeMode.DARK,
        scheduleSpec = ScheduleSpec(
            intervalMinutes = 120,
            weekdays = setOf(2, 4),
            windows = listOf(TimeWindow(0, 360), TimeWindow(1200, 1440)),
            skipIfRecentMinutes = 15,
        ),
        allowEthernet = false,
        allowUsb = false,
        allowVpn = false,
        pauseInPowerSave = true,
        pauseOnThermalStress = true,
        minNetworkSpeedKbps = 64,
        appLockEnabled = true,
        appLockTimeoutSeconds = 120,
        appLockOnScreenOff = true,
        logRedactionLevel = "STRICT",
    )

    private fun record(
        ruleId: String = "r-1",
        relativePath: String = "ドキュメント/résumé.txt",
        tombstone: Boolean = false,
        direction: String = "UPLOAD",
    ) = SyncedFileRecord(
        localUri = "content://com.android.externalstorage.documents/tree/primary%3AФото/document/primary%3AФото%2Frésumé.txt",
        ruleId = ruleId,
        relativePath = relativePath,
        syncedAtEpochMs = 1_700_000_000_456L,
        direction = direction,
        localSize = 42L,
        localModified = 1_699_999_999_000L,
        remoteSize = 42L,
        tombstone = tombstone,
        remoteModified = 1_699_999_999_500L,
        remoteEtag = "\"etag-✓-1\"",
        localHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
    )

    private fun fullState() = ConfigState(
        profiles = listOf(profile()),
        rules = listOf(rule()),
        settings = settings(),
        syncedFiles = listOf(
            record(),
            record(relativePath = "deleted/old.txt", tombstone = true, direction = "BASELINE"),
            record(relativePath = "download/file.bin", direction = "DOWNLOAD").copy(
                localSize = 0L,
                remoteSize = 99L,
                remoteEtag = null,
                localHash = null,
            ),
        ),
    )

    private fun stripped(state: ConfigState): ConfigState = state.copy(
        profiles = state.profiles.map {
            it.copy(
                encryptedPassword = "",
                encryptedClientP12 = null,
                encryptedClientCertPassword = null,
                encryptedProxyPassword = null,
            )
        },
        rules = state.rules.map { it.copy(encryptedPassphrase = "") },
    )

    private fun export(
        state: ConfigState,
        includeSecrets: Boolean = false,
        secrets: ConfigSecrets? = null,
    ): String = ConfigArchive.export(
        state = state,
        passphrase = passphrase,
        includeSecrets = includeSecrets,
        secrets = secrets,
        createdAtEpochMs = created,
        appVersion = version,
    )

    private fun expectError(block: () -> Unit): ConfigArchiveException {
        try {
            block()
        } catch (e: ConfigArchiveException) {
            return e
        }
        throw AssertionError("Expected ConfigArchiveException")
    }

    private fun mutateEnvelope(archive: String, transform: (MutableMap<String, JsonElement>) -> Unit): String {
        val obj = strictJson.parseToJsonElement(archive).jsonObject.toMutableMap()
        transform(obj)
        return JsonObject(obj).toString()
    }

    private fun mutateNested(
        obj: MutableMap<String, JsonElement>,
        key: String,
        transform: (MutableMap<String, JsonElement>) -> Unit,
    ) {
        val nested = obj[key]!!.jsonObject.toMutableMap()
        transform(nested)
        obj[key] = JsonObject(nested)
    }

    private fun assertHeaderShape(archive: String) {
        val env = strictJson.parseToJsonElement(archive).jsonObject
        assertEquals(ConfigArchive.FORMAT, env["format"]!!.jsonPrimitive.content)
        assertEquals(ConfigArchive.FORMAT_VERSION, env["formatVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(ConfigArchive.PAYLOAD_SCHEMA_VERSION, env["payloadSchemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(created, env["createdAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(version, env["appVersion"]!!.jsonPrimitive.content)
        val kdf = env["kdf"]!!.jsonObject
        assertEquals(ConfigArchive.KDF_ALGORITHM, kdf["algorithm"]!!.jsonPrimitive.content)
        assertEquals(ConfigArchive.KDF_DEFAULT_ITERATIONS, kdf["iterations"]!!.jsonPrimitive.content.toInt())
        assertEquals(ConfigArchive.SALT_BYTES, Base64.getDecoder().decode(kdf["salt"]!!.jsonPrimitive.content).size)
        val cipher = env["cipher"]!!.jsonObject
        assertEquals(ConfigArchive.CIPHER_ALGORITHM, cipher["algorithm"]!!.jsonPrimitive.content)
        assertEquals(ConfigArchive.NONCE_BYTES, Base64.getDecoder().decode(cipher["nonce"]!!.jsonPrimitive.content).size)
    }

    // ---- roundtrip -----------------------------------------------------------

    @Test
    fun roundTripPreservesAllPortableStateFieldsAndUnicode() {
        val state = fullState()
        val archive = export(state)
        assertHeaderShape(archive)
        val result = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(state), result.state)
        assertEquals(ImportMode.REPLACE, result.mode)
        assertTrue(result.secrets.isEmpty())
        assertEquals(created, result.metadata.createdAtEpochMs)
        assertEquals(version, result.metadata.appVersion)
        assertEquals(ConfigArchive.KDF_DEFAULT_ITERATIONS, result.metadata.kdfIterations)
        assertFalse(result.metadata.secretIncluded)
        assertEquals("सर्वर ✓", result.state.profiles.single().name)
        assertEquals("ドキュメント/résumé.txt", result.state.syncedFiles.first().relativePath)
        assertTrue(result.state.syncedFiles[1].tombstone)
    }

    @Test
    fun roundTripFromByteArrayAndAppStateConversion() {
        val state = fullState()
        val archive = export(state).toByteArray(Charsets.UTF_8)
        val result = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(state), result.state)
        val appState = AppState(
            profiles = state.profiles,
            rules = state.rules,
            settings = state.settings,
            syncedFiles = state.syncedFiles,
        )
        assertEquals(state, appState.toConfigState())
    }

    @Test
    fun emptyStateExportsAndImports() {
        val empty = ConfigState()
        val archive = export(empty)
        val result = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(empty, result.state)
        assertEquals(AppSettings(), result.state.settings)
        assertTrue(result.secrets.isEmpty())
        assertFalse(result.metadata.secretIncluded)
    }

    @Test
    fun defaultsAndLegacyMinimalProfileRuleRoundTrip() {
        val profile = ServerProfile(
            id = "legacy-p",
            name = "Legacy",
            baseUrl = "http://192.168.1.10/dav",
            username = "",
        )
        val rule = FolderRule(
            id = "legacy-r",
            profileId = "legacy-p",
            name = "Legacy rule",
            localTreeUri = "content://tree/legacy",
            localLabel = "Legacy",
            remotePath = "",
        )
        val state = ConfigState(profiles = listOf(profile), rules = listOf(rule))
        val result = ConfigArchive.importArchive(export(state), passphrase)
        assertEquals(state, result.state)
        assertEquals(AppSettings(), result.state.settings)
    }

    @Test
    fun twoExportsUseFreshSaltNonceAndCiphertextButBothDecrypt() {
        val state = fullState()
        val a = export(state)
        val b = export(state)
        assertNotEquals(a, b)
        val envA = strictJson.parseToJsonElement(a).jsonObject
        val envB = strictJson.parseToJsonElement(b).jsonObject
        val saltA = envA["kdf"]!!.jsonObject["salt"]!!.jsonPrimitive.content
        val saltB = envB["kdf"]!!.jsonObject["salt"]!!.jsonPrimitive.content
        val nonceA = envA["cipher"]!!.jsonObject["nonce"]!!.jsonPrimitive.content
        val nonceB = envB["cipher"]!!.jsonObject["nonce"]!!.jsonPrimitive.content
        val ctA = envA["ciphertext"]!!.jsonPrimitive.content
        val ctB = envB["ciphertext"]!!.jsonPrimitive.content
        assertNotEquals(saltA, saltB)
        assertNotEquals(nonceA, nonceB)
        assertNotEquals(ctA, ctB)
        assertEquals(stripped(state), ConfigArchive.importArchive(a, passphrase).state)
        assertEquals(stripped(state), ConfigArchive.importArchive(b, passphrase).state)
    }

    // ---- secrets -------------------------------------------------------------

    @Test
    fun defaultExportStripsDeviceBoundSecrets() {
        val state = fullState()
        val archive = export(state)
        val result = ConfigArchive.importArchive(archive, passphrase)
        val profile = result.state.profiles.single()
        assertEquals("", profile.encryptedPassword)
        assertEquals(null, profile.encryptedClientP12)
        assertEquals(null, profile.encryptedClientCertPassword)
        assertEquals(null, profile.encryptedProxyPassword)
        assertEquals("", result.state.rules.single().encryptedPassphrase)
        assertTrue(result.state.rules.single().encryptionEnabled)
        assertTrue(result.secrets.isEmpty())
        assertFalse(archive.contains("DEVICE_PW_CIPHERTEXT_SECRET"))
        assertFalse(archive.contains("DEVICE_P12_CIPHERTEXT_SECRET"))
        assertFalse(archive.contains("DEVICE_CERT_PW_CIPHERTEXT_SECRET"))
        assertFalse(archive.contains("DEVICE_PROXY_PW_CIPHERTEXT_SECRET"))
        assertFalse(archive.contains("DEVICE_RULE_PASS_CIPHERTEXT_SECRET"))
    }

    @Test
    fun includeSecretsRoundTripsSecretsSeparatelyAndNeverInHeaderOrPlaintextArchive() {
        val state = fullState()
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to serverPassword()),
            profileClientP12 = mapOf("p-1" to clientP12()),
            profileClientCertPasswords = mapOf("p-1" to clientP12Password()),
            profileProxyPasswords = mapOf("p-1" to proxyPassword()),
            rulePassphrases = mapOf("r-1" to rulePassphrase()),
        )
        val archive = export(state, includeSecrets = true, secrets = secrets)
        val expected = ImportedSecrets(
            profilePasswords = mapOf("p-1" to serverPassword()),
            profileClientP12 = mapOf("p-1" to clientP12()),
            profileClientCertPasswords = mapOf("p-1" to clientP12Password()),
            profileProxyPasswords = mapOf("p-1" to proxyPassword()),
            rulePassphrases = mapOf("r-1" to rulePassphrase()),
        )
        val result = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(state), result.state)
        assertEquals(expected, result.secrets)
        assertTrue(result.metadata.secretIncluded)
        // State itself never holds plaintext secrets.
        assertFalse(result.state.profiles.single().encryptedPassword.isNotEmpty())
        assertTrue(result.state.rules.single().encryptedPassphrase.isEmpty())

        val allSecrets = listOf(
            serverPassword(),
            clientP12(),
            clientP12Password(),
            proxyPassword(),
            rulePassphrase(),
        )
        val env = strictJson.parseToJsonElement(archive).jsonObject
        val header = JsonObject(env.filterKeys { it != "ciphertext" }).toString()
        val ciphertextBytes = Base64.getDecoder().decode(env["ciphertext"]!!.jsonPrimitive.content)
        val ciphertextLatin1 = String(ciphertextBytes, Charsets.ISO_8859_1)
        for (secret in allSecrets) {
            assertFalse("raw archive leaked secret", archive.contains(secret))
            assertFalse("header leaked secret", header.contains(secret))
            assertFalse("ciphertext leaked secret", ciphertextLatin1.contains(secret))
        }
    }

    @Test
    fun secretSuppliedWithoutIncludeSecretsFlagIsNotIncluded() {
        val secrets = ConfigSecrets(profilePasswords = mapOf("p-1" to serverPassword()))
        val archive = export(fullState(), includeSecrets = false, secrets = secrets)
        assertFalse(archive.contains(serverPassword()))
        val result = ConfigArchive.importArchive(archive, passphrase)
        assertTrue(result.secrets.isEmpty())
        assertFalse(result.metadata.secretIncluded)
    }

    @Test
    fun secretValueObjectsRedactToString() {
        val configSecrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to serverPassword()),
            rulePassphrases = mapOf("r-1" to rulePassphrase()),
        )
        val imported = ImportedSecrets(
            profilePasswords = mapOf("p-1" to serverPassword()),
            rulePassphrases = mapOf("r-1" to rulePassphrase()),
        )
        for (text in listOf(configSecrets.toString(), imported.toString())) {
            assertFalse(text.contains(serverPassword()))
            assertFalse(text.contains(rulePassphrase()))
        }
    }

    @Test
    fun invalidOrUnknownSecretsAreRejectedOnExportAndImport() {
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("missing-profile" to serverPassword()),
        )
        val exportError = expectError { export(fullState(), includeSecrets = true, secrets = secrets) }
        assertEquals(ConfigArchiveError.INVALID_CONFIG, exportError.error)
        assertFalse(exportError.message.orEmpty().contains(serverPassword()))

        val tooLong = ConfigSecrets(
            profilePasswords = mapOf("p-1" to "x".repeat(ConfigArchive.MAX_SECRET_CHARS + 1)),
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError { export(fullState(), includeSecrets = true, secrets = tooLong) }.error,
        )

        val invalidPayload = ConfigPayload(
            profiles = listOf(profile().copy(encryptedPassword = "", encryptedClientP12 = null, encryptedClientCertPassword = null, encryptedProxyPassword = null)),
            rules = listOf(rule().copy(encryptedPassphrase = "")),
            settings = settings(),
            secrets = ConfigSecrets(rulePassphrases = mapOf("unknown-rule" to rulePassphrase())),
        )
        val forged = ConfigArchive.sealPayload(invalidPayload, passphrase, created, version)
        val importError = expectError { ConfigArchive.importArchive(forged, passphrase) }
        assertEquals(ConfigArchiveError.INVALID_CONFIG, importError.error)
        assertFalse(importError.message.orEmpty().contains(rulePassphrase()))
    }

    // ---- tamper / malformed / bounds ----------------------------------------

    @Test
    fun wrongPassphraseAndTamperedCiphertextReturnIdenticalGenericFailure() {
        val archive = export(fullState())
        val env = strictJson.parseToJsonElement(archive).jsonObject
        val rawCipher = Base64.getDecoder().decode(env["ciphertext"]!!.jsonPrimitive.content)
        rawCipher[rawCipher.size - 1] = (rawCipher[rawCipher.size - 1].toInt() xor 0x01).toByte()
        val tampered = mutateEnvelope(archive) { obj ->
            obj["ciphertext"] = JsonPrimitive(Base64.getEncoder().encodeToString(rawCipher))
        }
        val attempted = "totally-wrong-attempt-xyz"
        val wrong = expectError { ConfigArchive.importArchive(archive, attempted) }
        val tamper = expectError { ConfigArchive.importArchive(tampered, passphrase) }
        assertEquals(ConfigArchiveError.DECRYPT_FAILED, wrong.error)
        assertEquals(ConfigArchiveError.DECRYPT_FAILED, tamper.error)
        assertEquals(wrong.message, tamper.message)
        assertFalse(wrong.message.orEmpty().contains(attempted))
    }

    @Test
    fun tamperedHeaderMetadataHeaderParametersAndAadFail() {
        val archive = export(fullState())
        fun check(expected: ConfigArchiveError, message: String? = null, mutate: (MutableMap<String, JsonElement>) -> Unit) {
            val err = expectError { ConfigArchive.importArchive(mutateEnvelope(archive, mutate), passphrase) }
            assertEquals(message ?: expected.name, expected, err.error)
        }
        check(ConfigArchiveError.UNSUPPORTED_FORMAT) { it["format"] = JsonPrimitive("other-format") }
        check(ConfigArchiveError.UNSUPPORTED_VERSION) { it["formatVersion"] = JsonPrimitive(2) }
        check(ConfigArchiveError.UNSUPPORTED_VERSION) { it["payloadSchemaVersion"] = JsonPrimitive(2) }
        check(ConfigArchiveError.INVALID_KDF_PARAMETERS) { obj ->
            mutateNested(obj, "kdf") { it["algorithm"] = JsonPrimitive("PBKDF2WithHmacSHA1") }
        }
        for (iterations in listOf(0, ConfigArchive.KDF_MIN_ITERATIONS - 1, ConfigArchive.KDF_MAX_ITERATIONS + 1, Int.MAX_VALUE)) {
            check(ConfigArchiveError.INVALID_KDF_PARAMETERS) { obj ->
                mutateNested(obj, "kdf") { it["iterations"] = JsonPrimitive(iterations) }
            }
        }
        check(ConfigArchiveError.INVALID_KDF_PARAMETERS) { obj ->
            mutateNested(obj, "kdf") { it["salt"] = JsonPrimitive("not-base64!") }
        }
        check(ConfigArchiveError.INVALID_KDF_PARAMETERS) { obj ->
            mutateNested(obj, "kdf") {
                it["salt"] = JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(15) { 7 }))
            }
        }
        check(ConfigArchiveError.INVALID_HEADER) { obj ->
            mutateNested(obj, "cipher") { it["algorithm"] = JsonPrimitive("AES-128-GCM") }
        }
        check(ConfigArchiveError.INVALID_HEADER) { obj ->
            mutateNested(obj, "cipher") { it["nonce"] = JsonPrimitive("bad") }
        }
        check(ConfigArchiveError.INVALID_HEADER) { obj ->
            mutateNested(obj, "cipher") {
                it["nonce"] = JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(11) { 3 }))
            }
        }
        // Structurally valid changes alter the key/nonce/AAD and fail authentication generically.
        check(ConfigArchiveError.DECRYPT_FAILED) { obj ->
            mutateNested(obj, "kdf") {
                it["salt"] = JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(16) { 9 }))
            }
        }
        check(ConfigArchiveError.DECRYPT_FAILED) { obj ->
            mutateNested(obj, "kdf") { it["iterations"] = JsonPrimitive(ConfigArchive.KDF_MIN_ITERATIONS) }
        }
        check(ConfigArchiveError.DECRYPT_FAILED) { obj ->
            mutateNested(obj, "cipher") {
                it["nonce"] = JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(12) { 5 }))
            }
        }
        check(ConfigArchiveError.DECRYPT_FAILED) { it["createdAtEpochMs"] = JsonPrimitive(created + 1) }
        check(ConfigArchiveError.DECRYPT_FAILED) { it["appVersion"] = JsonPrimitive("9.9.9") }
        check(ConfigArchiveError.INVALID_HEADER) { it["createdAtEpochMs"] = JsonPrimitive(-1) }
        check(ConfigArchiveError.INVALID_HEADER) { it["appVersion"] = JsonPrimitive("bad\nversion") }
    }

    @Test
    fun malformedEnvelopeTruncationExtraJunkBadBase64UnknownFieldsFail() {
        val archive = export(fullState())
        val env = strictJson.parseToJsonElement(archive).jsonObject
        val ciphertext = env["ciphertext"]!!.jsonPrimitive.content

        val cases = listOf(
            "not json",
            "{",
            archive.substring(0, archive.length / 2),
            archive + "junk",
            archive + "{\"extra\":true}",
            mutateEnvelope(archive) { it["extra"] = JsonPrimitive("unexpected") },
            mutateEnvelope(archive) { it.remove("ciphertext") },
            mutateEnvelope(archive) { it.remove("format") },
            mutateEnvelope(archive) { it["ciphertext"] = JsonPrimitive("@@@not*base64@@@") },
            mutateEnvelope(archive) { it["ciphertext"] = JsonPrimitive("") },
            mutateEnvelope(archive) { it["ciphertext"] = JsonPrimitive(ciphertext.dropLast(4)) },
            mutateEnvelope(archive) { it["format"] = JsonPrimitive(123) },
        )
        for (case in cases) {
            val err = expectError { ConfigArchive.importArchive(case, passphrase) }
            assertTrue(
                "unexpected error ${err.error} for $case",
                err.error == ConfigArchiveError.MALFORMED_ARCHIVE || err.error == ConfigArchiveError.DECRYPT_FAILED,
            )
        }
        val badUtf8 = expectError { ConfigArchive.importArchive(byteArrayOf(0xC3.toByte(), 0x28), passphrase) }
        assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, badUtf8.error)
        val trailingValidJson = expectError { ConfigArchive.importArchive(archive + "{}", passphrase) }
        assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, trailingValidJson.error)
    }

    @Test
    fun oversizedArchiveAndOversizedPayloadAreRejectedBeforeDecrypt() {
        val bigBytes = ByteArray(ConfigArchive.MAX_ARCHIVE_BYTES + 1)
        assertEquals(
            ConfigArchiveError.OVERSIZED_ARCHIVE,
            expectError { ConfigArchive.importArchive(bigBytes, passphrase) }.error,
        )
        val bigString = "x".repeat(ConfigArchive.MAX_ARCHIVE_BYTES + 1)
        assertEquals(
            ConfigArchiveError.OVERSIZED_ARCHIVE,
            expectError { ConfigArchive.importArchive(bigString, passphrase) }.error,
        )
        val archive = export(fullState())
        val maxCipherB64 = ((ConfigArchive.MAX_PAYLOAD_BYTES + 16 + 2) / 3) * 4
        val oversizedPayloadArchive = mutateEnvelope(archive) {
            it["ciphertext"] = JsonPrimitive("A".repeat(maxCipherB64 + 1))
        }
        val err = expectError { ConfigArchive.importArchive(oversizedPayloadArchive, passphrase) }
        assertEquals(ConfigArchiveError.OVERSIZED_PAYLOAD, err.error)
        val exportErr = expectError {
            ConfigArchive.sealRawPayload(
                "x".repeat(ConfigArchive.MAX_PAYLOAD_BYTES + 1),
                passphrase,
                created,
                version,
            )
        }
        assertEquals(ConfigArchiveError.OVERSIZED_PAYLOAD, exportErr.error)
    }

    @Test
    fun emptyPassphraseRejectedOnExportAndImport() {
        assertEquals(
            ConfigArchiveError.INVALID_PASSPHRASE,
            expectError { ConfigArchive.export(ConfigState(), "") }.error,
        )
        val archive = export(ConfigState())
        assertEquals(
            ConfigArchiveError.INVALID_PASSPHRASE,
            expectError { ConfigArchive.importArchive(archive, "") }.error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_PASSPHRASE,
            expectError {
                ConfigArchive.export(ConfigState(), "x".repeat(ConfigArchive.MAX_PASSPHRASE_CHARS + 1))
            }.error,
        )
    }

    @Test
    fun malformedAuthenticatedPayloadIsRejectedWithGenericError() {
        for (raw in listOf("not json", "{}", "[]", "{\"profiles\":[]}")) {
            val forged = ConfigArchive.sealRawPayload(raw, passphrase, created, version)
            val err = expectError { ConfigArchive.importArchive(forged, passphrase) }
            assertTrue(
                err.error == ConfigArchiveError.MALFORMED_PAYLOAD || err.error == ConfigArchiveError.INVALID_CONFIG,
            )
        }
    }

    @Test
    fun invalidPayloadConfigIsRejected() {
        val cleanProfile = profile().copy(
            encryptedPassword = "",
            encryptedClientP12 = null,
            encryptedClientCertPassword = null,
            encryptedProxyPassword = null,
        )
        val cleanRule = rule().copy(encryptedPassphrase = "")

        fun forgedImport(payload: ConfigPayload): ConfigArchiveException {
            val archive = ConfigArchive.sealPayload(payload, passphrase, created, version)
            return expectError { ConfigArchive.importArchive(archive, passphrase) }
        }

        // Duplicate profile ids.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(ConfigPayload(profiles = listOf(cleanProfile, cleanProfile))).error,
        )
        // Duplicate rule ids.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule, cleanRule),
                ),
            ).error,
        )
        // Rule references missing profile.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule.copy(profileId = "missing")),
                ),
            ).error,
        )
        // Record references missing rule.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule),
                    syncedFiles = listOf(record(ruleId = "missing-rule")),
                ),
            ).error,
        )
        // Duplicate record key.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule),
                    syncedFiles = listOf(record(), record()),
                ),
            ).error,
        )
        // Device-bound Keystore ciphertext in archived state is rejected.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(profile()),
                    rules = listOf(cleanRule),
                ),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(rule()),
                ),
            ).error,
        )
        // String, list and collection caps.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(profiles = listOf(cleanProfile.copy(name = "x".repeat(ConfigArchive.MAX_NAME_CHARS + 1)))),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(
                        cleanRule.copy(
                            includeExtensions = List(ConfigArchive.MAX_LIST_ITEMS + 1) { "jpg" },
                        ),
                    ),
                ),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = List(ConfigArchive.MAX_PROFILES + 1) { i ->
                        cleanProfile.copy(id = "p-$i")
                    },
                ),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = List(ConfigArchive.MAX_RULES + 1) { i ->
                        cleanRule.copy(id = "r-$i")
                    },
                ),
            ).error,
        )
        // Invalid URL / embedded credentials / proxy / schedule / settings.
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(ConfigPayload(profiles = listOf(cleanProfile.copy(baseUrl = "not-a-url")))).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(profiles = listOf(cleanProfile.copy(baseUrl = "https://user:pass@example.com/dav"))),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(ConfigPayload(profiles = listOf(cleanProfile.copy(proxyHost = null)))).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule.copy(scheduleHours = 99)),
                ),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule),
                    settings = settings().copy(logRedactionLevel = "BOGUS"),
                ),
            ).error,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedImport(
                ConfigPayload(
                    profiles = listOf(cleanProfile),
                    rules = listOf(cleanRule),
                    settings = settings().copy(appLockTimeoutSeconds = 999),
                ),
            ).error,
        )
    }

    @Test
    fun validationErrorsNeverContainSecretValues() {
        val secret = "DoNotLeakThisSecret!123"
        val state = ConfigState(
            profiles = listOf(profile(name = "x".repeat(ConfigArchive.MAX_NAME_CHARS + 1))),
        )
        val exportErr = expectError { export(state) }
        assertFalse(exportErr.message.orEmpty().contains(secret))
        val archive = export(ConfigState())
        val wrong = expectError { ConfigArchive.importArchive(archive, secret) }
        assertFalse(wrong.message.orEmpty().contains(secret))
        assertFalse(wrong.toString().contains(secret))
        val secrets = ConfigSecrets(profilePasswords = mapOf("p-1" to secret))
        val stateWithSecret = ConfigState(profiles = listOf(profile()))
        val secretArchive = export(stateWithSecret, includeSecrets = true, secrets = secrets)
        val tampered = mutateEnvelope(secretArchive) { it["formatVersion"] = JsonPrimitive(9) }
        val tamperErr = expectError { ConfigArchive.importArchive(tampered, secret) }
        assertFalse(tamperErr.message.orEmpty().contains(secret))
        assertFalse(tamperErr.toString().contains(secret))
    }

    // ---- merge / replace -----------------------------------------------------

    @Test
    fun replaceModeIgnoresExistingStateAndUsesArchiveSettings() {
        val existing = ConfigState(
            profiles = listOf(profile(id = "old-p", name = "Old")),
            rules = listOf(rule(id = "old-r", profileId = "old-p")),
            settings = AppSettings(scheduleHours = 1),
            syncedFiles = listOf(record(ruleId = "old-r", relativePath = "old.txt")),
        )
        val incoming = fullState()
        val archive = export(incoming)
        val result = ConfigArchive.importArchive(
            archive,
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.REPLACE),
        )
        assertEquals(stripped(incoming), result.state)
        assertEquals(existing, existing.copy())
    }

    @Test
    fun mergeFailPolicyRejectsProfileAndRuleCollisionsWithoutMutation() {
        val existingProfile = profile(id = "p-1", name = "Existing")
        val existing = ConfigState(
            profiles = listOf(existingProfile),
            rules = listOf(rule(id = "r-1", profileId = "p-1")),
            settings = settings(),
            syncedFiles = listOf(record(ruleId = "r-1", relativePath = "existing.txt")),
        )
        val snapshot = existing

        val profileCollisionArchive = export(fullState())
        val profileErr = expectError {
            ConfigArchive.importArchive(
                profileCollisionArchive,
                passphrase,
                existing = existing,
                options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
            )
        }
        assertEquals(ConfigArchiveError.CONFLICT, profileErr.error)

        val ruleCollisionIncoming = ConfigState(
            profiles = listOf(profile(id = "p-new", name = "New")),
            rules = listOf(rule(id = "r-1", profileId = "p-new")),
        )
        val ruleErr = expectError {
            ConfigArchive.importArchive(
                export(ruleCollisionIncoming),
                passphrase,
                existing = existing,
                options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
            )
        }
        assertEquals(ConfigArchiveError.CONFLICT, ruleErr.error)
        assertEquals(snapshot, existing)
        assertTrue(existing.profiles.single().encryptedPassword.isNotEmpty())
    }

    @Test
    fun mergeSkipExistingKeepsCollisionsAndOnlyAddsNewEntriesAndSecrets() {
        val existing = ConfigState(
            profiles = listOf(
                profile(id = "p-1", name = "Existing server").copy(
                    encryptedPassword = "EXISTING_DEVICE_PW",
                ),
            ),
            rules = listOf(
                rule(id = "r-1", profileId = "p-1", name = "Existing rule").copy(
                    encryptedPassphrase = "EXISTING_DEVICE_RULE_PASS",
                ),
            ),
            settings = AppSettings(scheduleHours = 1),
            syncedFiles = listOf(record(ruleId = "r-1", relativePath = "existing.txt")),
        )
        val incoming = ConfigState(
            profiles = listOf(
                profile(id = "p-1", name = "Incoming colliding server"),
                profile(id = "p-2", name = "New server"),
            ),
            rules = listOf(
                rule(id = "r-1", profileId = "p-1", name = "Incoming colliding rule"),
                rule(id = "r-2", profileId = "p-1", name = "New rule on existing server"),
            ),
            settings = AppSettings(scheduleHours = 12),
            syncedFiles = listOf(
                record(ruleId = "r-1", relativePath = "incoming-collision.txt"),
                record(ruleId = "r-2", relativePath = "new-rule.txt"),
            ),
        )
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to "skip-pass", "p-2" to "new-pass"),
            rulePassphrases = mapOf("r-1" to "skip-rule-pass", "r-2" to "new-rule-pass"),
        )
        val archive = export(incoming, includeSecrets = true, secrets = secrets)
        val result = ConfigArchive.importArchive(
            archive,
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.SKIP_EXISTING),
        )
        assertEquals(setOf("p-1"), result.skippedProfileIds)
        assertEquals(setOf("r-1"), result.skippedRuleIds)
        assertTrue(result.replacedProfileIds.isEmpty())
        assertTrue(result.replacedRuleIds.isEmpty())
        assertTrue(result.metadata.secretIncluded)

        assertEquals(listOf("p-1", "p-2"), result.state.profiles.map { it.id })
        assertEquals("Existing server", result.state.profiles[0].name)
        assertEquals("EXISTING_DEVICE_PW", result.state.profiles[0].encryptedPassword)
        assertEquals("New server", result.state.profiles[1].name)
        assertEquals("", result.state.profiles[1].encryptedPassword)

        assertEquals(listOf("r-1", "r-2"), result.state.rules.map { it.id })
        assertEquals("Existing rule", result.state.rules[0].name)
        assertEquals("EXISTING_DEVICE_RULE_PASS", result.state.rules[0].encryptedPassphrase)
        assertEquals("New rule on existing server", result.state.rules[1].name)
        assertEquals("", result.state.rules[1].encryptedPassphrase)

        assertEquals(AppSettings(scheduleHours = 1), result.state.settings)
        assertEquals(
            listOf("r-1" to "existing.txt", "r-2" to "new-rule.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
        assertEquals(
            ImportedSecrets(
                profilePasswords = mapOf("p-2" to "new-pass"),
                rulePassphrases = mapOf("r-2" to "new-rule-pass"),
            ),
            result.secrets,
        )
        assertEquals(existing, existing.copy())
    }

    @Test
    fun mergeReplaceExistingReplacesRulesAndRecordsExplicitly() {
        val existing = ConfigState(
            profiles = listOf(
                profile(id = "p-1", name = "Existing", baseUrl = "https://old.example.com/dav", username = "old"),
            ),
            rules = listOf(
                rule(id = "r-1", profileId = "p-1", name = "Existing rule 1"),
                rule(id = "r-keep", profileId = "p-1", name = "Existing rule 2"),
            ),
            settings = AppSettings(scheduleHours = 1),
            syncedFiles = listOf(
                record(ruleId = "r-1", relativePath = "old-r1.txt"),
                record(ruleId = "r-keep", relativePath = "old-rkeep.txt"),
            ),
        )
        val incomingRules = listOf(
            rule(id = "r-1", profileId = "p-1", name = "Replaced rule"),
            rule(id = "r-new", profileId = "p-1", name = "New rule"),
        )
        val incoming = ConfigState(
            profiles = listOf(
                profile(id = "p-1", name = "Replacement", baseUrl = "https://new.example.com/dav", username = "new"),
            ),
            rules = incomingRules,
            settings = AppSettings(scheduleHours = 24),
            syncedFiles = listOf(
                record(ruleId = "r-1", relativePath = "new-r1.txt"),
                record(ruleId = "r-new", relativePath = "new-rnew.txt"),
            ),
        )
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to "replacement-pass"),
            rulePassphrases = mapOf("r-1" to "replacement-rule-pass", "r-new" to "new-rule-pass"),
        )
        val result = ConfigArchive.importArchive(
            export(incoming, includeSecrets = true, secrets = secrets),
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertEquals(setOf("p-1"), result.replacedProfileIds)
        assertEquals(setOf("r-1"), result.replacedRuleIds)
        assertTrue(result.skippedProfileIds.isEmpty())
        assertTrue(result.skippedRuleIds.isEmpty())
        assertEquals(AppSettings(scheduleHours = 1), result.state.settings)
        assertEquals("Replacement", result.state.profiles.single().name)
        assertEquals("", result.state.profiles.single().encryptedPassword)
        assertEquals(listOf("r-1", "r-keep", "r-new"), result.state.rules.map { it.id })
        assertEquals("Replaced rule", result.state.rules[0].name)
        assertEquals("Existing rule 2", result.state.rules[1].name)
        assertEquals("New rule", result.state.rules[2].name)
        // r-keep records are cleared because profile p-1 changed account; r-1 records replaced.
        assertEquals(
            listOf("r-1" to "new-r1.txt", "r-new" to "new-rnew.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
        assertEquals(
            ImportedSecrets(
                profilePasswords = mapOf("p-1" to "replacement-pass"),
                rulePassphrases = mapOf("r-1" to "replacement-rule-pass", "r-new" to "new-rule-pass"),
            ),
            result.secrets,
        )
    }

    @Test
    fun mergeReplaceExistingSameAccountKeepsOtherRuleRecords() {
        val existing = ConfigState(
            profiles = listOf(profile(id = "p-1", name = "Existing")),
            rules = listOf(
                rule(id = "r-1", profileId = "p-1", name = "Existing rule 1"),
                rule(id = "r-keep", profileId = "p-1", name = "Existing rule 2"),
            ),
            syncedFiles = listOf(
                record(ruleId = "r-1", relativePath = "old-r1.txt"),
                record(ruleId = "r-keep", relativePath = "keep.txt"),
            ),
        )
        val incoming = ConfigState(
            profiles = listOf(profile(id = "p-1", name = "Renamed only").copy(encryptedPassword = "")),
            rules = listOf(rule(id = "r-1", profileId = "p-1", name = "Replaced rule")),
            syncedFiles = listOf(record(ruleId = "r-1", relativePath = "new-r1.txt")),
        )
        val result = ConfigArchive.importArchive(
            export(incoming),
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertEquals(setOf("p-1"), result.replacedProfileIds)
        assertEquals(setOf("r-1"), result.replacedRuleIds)
        assertEquals(
            listOf("r-keep" to "keep.txt", "r-1" to "new-r1.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
    }

    @Test
    fun mergeEmptyArchiveKeepsExistingStateAndSecrets() {
        val existing = ConfigState(
            profiles = listOf(profile().copy(encryptedPassword = "EXISTING_DEVICE_PW")),
            rules = listOf(rule().copy(encryptedPassphrase = "EXISTING_DEVICE_RULE_PASS")),
            settings = settings(),
            syncedFiles = listOf(record()),
        )
        val result = ConfigArchive.importArchive(
            export(ConfigState()),
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
        )
        assertEquals(existing, result.state)
        assertTrue(result.secrets.isEmpty())
        assertFalse(result.metadata.secretIncluded)
    }

    @Test
    fun mergeIntoEmptyExistingAddsArchiveWithDefaultExistingSettings() {
        val incoming = fullState()
        val result = ConfigArchive.importArchive(
            export(incoming),
            passphrase,
            existing = ConfigState(),
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
        )
        assertEquals(stripped(incoming).profiles, result.state.profiles)
        assertEquals(stripped(incoming).rules, result.state.rules)
        assertEquals(stripped(incoming).syncedFiles, result.state.syncedFiles)
        assertEquals(AppSettings(), result.state.settings)
    }

    @Test
    fun mergeRejectsInvalidExistingStateWithoutMutation() {
        val corruptExisting = ConfigState(
            rules = listOf(rule(id = "r-orphan", profileId = "missing-profile")),
        )
        val err = expectError {
            ConfigArchive.importArchive(
                export(ConfigState()),
                passphrase,
                existing = corruptExisting,
                options = ImportOptions(mode = ImportMode.MERGE),
            )
        }
        assertEquals(ConfigArchiveError.INVALID_CONFIG, err.error)
        assertEquals(1, corruptExisting.rules.size)
    }

    @Test
    fun performanceIsReasonableAndKdfBoundsRejectWithoutDerivation() {
        val state = fullState()
        val start = System.nanoTime()
        val archive = export(state)
        ConfigArchive.importArchive(archive, passphrase)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue("roundtrip took ${elapsedMs}ms", elapsedMs < 10_000L)

        val lowIterations = mutateEnvelope(archive) { obj ->
            mutateNested(obj, "kdf") { it["iterations"] = JsonPrimitive(1) }
        }
        val rejectStart = System.nanoTime()
        assertEquals(
            ConfigArchiveError.INVALID_KDF_PARAMETERS,
            expectError { ConfigArchive.importArchive(lowIterations, passphrase) }.error,
        )
        val rejectMs = (System.nanoTime() - rejectStart) / 1_000_000L
        assertTrue("KDF bound rejection took ${rejectMs}ms", rejectMs < 2_000L)
    }
}
