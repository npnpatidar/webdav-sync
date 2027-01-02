package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.ThemeMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigPayload
import com.webdavsync.sync.ConfigSecrets
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.ImportedSecrets
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.toConfigState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer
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
        allowWeakServerEtags = true,
        disableDepth0Stat = true,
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
    fun roundTripPreservesIntegrityMismatchMarker() {
        val state = fullState().copy(
            syncedFiles = listOf(
                record(relativePath = "corrupt.bin").copy(integrityMismatch = true),
            ),
        )
        val result = ConfigArchive.importArchive(export(state), passphrase)
        assertEquals(stripped(state), result.state)
        assertTrue(result.state.syncedFiles.single().integrityMismatch)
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
    fun capabilityLockFieldsRoundTripLegacyDefaultsAndCorruptTypesRejected() {
        val report = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "LOCK", "UNLOCK"),
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = true,
            lockDiscoverySupported = true,
            lockCoordinationSupported = true,
            notes = listOf("supportedlock advertises write lock scope(s): exclusive, shared (advisory; not used by sync engine)."),
        )
        val withReport = cleanProfile().copy(
            lastCapabilities = report,
            lastCapabilitiesAtEpochMs = 1_700_000_000_000L,
        )
        val imported = ConfigArchive.importArchive(
            export(ConfigState(profiles = listOf(withReport))),
            passphrase,
        )
        val caps = imported.state.profiles.single().lastCapabilities!!
        assertEquals(report, caps)
        assertTrue(caps.lockCoordinationSupported)
        assertEquals(true, caps.exclusiveWriteLockSupported)
        assertEquals(true, caps.sharedWriteLockSupported)
        assertEquals(true, caps.lockDiscoverySupported)
        assertEquals(1_700_000_000_000L, imported.state.profiles.single().lastCapabilitiesAtEpochMs)

        // Legacy payload/report lacking the DAV-07 L2 fields decodes with
        // conservative null/false defaults while preserving older semantics.
        val payload = ConfigPayload(profiles = listOf(withReport))
        val legacyRaw = transformPayload(payload) { obj ->
            obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { capsObj ->
                    for (field in listOf(
                        "exclusiveWriteLockSupported",
                        "sharedWriteLockSupported",
                        "lockDiscoverySupported",
                        "lockCoordinationSupported",
                    )) {
                        capsObj.remove(field)
                    }
                }
            }
        }
        val legacy = ConfigArchive.importArchive(
            ConfigArchive.sealRawPayload(legacyRaw, passphrase, created, version),
            passphrase,
        )
        val legacyCaps = legacy.state.profiles.single().lastCapabilities!!
        assertTrue(legacyCaps.lockSupported)
        assertTrue(legacyCaps.unlockSupported)
        assertNull(legacyCaps.exclusiveWriteLockSupported)
        assertNull(legacyCaps.sharedWriteLockSupported)
        assertNull(legacyCaps.lockDiscoverySupported)
        assertFalse(legacyCaps.lockCoordinationSupported)

        // Inconsistent persisted coordination true normalizes false fail-closed.
        val forgedRaw = transformPayload(payload) { obj ->
            obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { capsObj ->
                    capsObj["unlockSupported"] = JsonPrimitive(false)
                    capsObj["lockCoordinationSupported"] = JsonPrimitive(true)
                }
            }
        }
        val forged = ConfigArchive.importArchive(
            ConfigArchive.sealRawPayload(forgedRaw, passphrase, created, version),
            passphrase,
        )
        assertFalse(forged.state.profiles.single().lastCapabilities!!.lockCoordinationSupported)

        // Inconsistent persisted coordination false with all true prerequisites
        // is recomputed true fail-closed from the prerequisites.
        val forgedFalseRaw = transformPayload(payload) { obj ->
            obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { capsObj ->
                    capsObj["lockCoordinationSupported"] = JsonPrimitive(false)
                }
            }
        }
        val forgedFalse = ConfigArchive.importArchive(
            ConfigArchive.sealRawPayload(forgedFalseRaw, passphrase, created, version),
            passphrase,
        )
        val forgedFalseCaps = forgedFalse.state.profiles.single().lastCapabilities!!
        assertEquals(true, forgedFalseCaps.exclusiveWriteLockSupported)
        assertEquals(true, forgedFalseCaps.lockDiscoverySupported)
        assertTrue(forgedFalseCaps.lockCoordinationSupported)

        // Explicit JSON null for any new persisted field is rejected (legacy
        // missing keys remain accepted as verified above).
        for (field in listOf(
            "exclusiveWriteLockSupported",
            "sharedWriteLockSupported",
            "lockDiscoverySupported",
            "lockCoordinationSupported",
        )) {
            val nullRaw = transformPayload(payload) { obj ->
                obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                    p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { capsObj ->
                        capsObj[field] = JsonNull
                    }
                }
            }
            val nullErr = expectError {
                ConfigArchive.importArchive(
                    ConfigArchive.sealRawPayload(nullRaw, passphrase, created, version),
                    passphrase,
                )
            }
            assertEquals("explicit null should be rejected for $field", ConfigArchiveError.MALFORMED_PAYLOAD, nullErr.error)
        }

        // Strict non-boolean persisted types (string/number/object/array) are
        // rejected as malformed payloads for the new fields.
        val corruptCases = listOf(
            "exclusiveWriteLockSupported" to JsonPrimitive("yes"),
            "sharedWriteLockSupported" to JsonPrimitive(1),
            "lockDiscoverySupported" to JsonObject(emptyMap()),
            "lockCoordinationSupported" to JsonArray(emptyList()),
            "exclusiveWriteLockSupported" to JsonPrimitive("true"),
        )
        for ((field, value) in corruptCases) {
            val corruptRaw = transformPayload(payload) { obj ->
                obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                    p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { capsObj ->
                        capsObj[field] = value
                    }
                }
            }
            val corruptErr = expectError {
                ConfigArchive.importArchive(
                    ConfigArchive.sealRawPayload(corruptRaw, passphrase, created, version),
                    passphrase,
                )
            }
            assertEquals("corrupt $field should be malformed", ConfigArchiveError.MALFORMED_PAYLOAD, corruptErr.error)
        }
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
        // Invalid SYNC-11 safety settings and per-rule overrides are rejected.
        for (badSettings in listOf(
            settings().copy(massDeleteMaxPercent = 0),
            settings().copy(massDeleteMaxPercent = 101),
            settings().copy(massDeleteMaxCount = 0),
            settings().copy(massDeleteMaxCount = 10_001),
            settings().copy(massDeleteMinCountForPercent = 0),
            settings().copy(massDeleteMinCountForPercent = 10_001),
        )) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedImport(
                    ConfigPayload(
                        profiles = listOf(cleanProfile),
                        rules = listOf(cleanRule),
                        settings = badSettings,
                    ),
                ).error,
            )
        }
        for (badRule in listOf(
            cleanRule.copy(massDeleteMaxPercent = 0),
            cleanRule.copy(massDeleteMaxPercent = 101),
            cleanRule.copy(massDeleteMaxCount = 0),
            cleanRule.copy(massDeleteMaxCount = 10_001),
        )) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedImport(
                    ConfigPayload(
                        profiles = listOf(cleanProfile),
                        rules = listOf(badRule),
                    ),
                ).error,
            )
        }

        // Valid bounds and rule overrides are accepted by archive validation.
        val validArchive = ConfigArchive.sealPayload(
            ConfigPayload(
                profiles = listOf(cleanProfile),
                rules = listOf(
                    cleanRule.copy(
                        allowMassDeletes = true,
                        massDeleteMaxPercent = 100,
                        massDeleteMaxCount = 10_000,
                    ),
                ),
                settings = settings().copy(
                    massDeleteMaxPercent = 1,
                    massDeleteMaxCount = 1,
                    massDeleteMinCountForPercent = 10_000,
                ),
            ),
            passphrase,
            created,
            version,
        )
        val imported = ConfigArchive.importArchive(validArchive, passphrase)
        assertEquals(1, imported.state.settings.massDeleteMaxPercent)
        assertEquals(1, imported.state.settings.massDeleteMaxCount)
        assertEquals(10_000, imported.state.settings.massDeleteMinCountForPercent)
        assertEquals(100, imported.state.rules.single().massDeleteMaxPercent)
        assertEquals(10_000, imported.state.rules.single().massDeleteMaxCount)
        assertTrue(imported.state.rules.single().allowMassDeletes)
    }

    @Test
    fun bandwidthLimitsValidateStrictlyAndRoundTrip() {
        val cleanProfile = cleanProfile()
        val validRule = cleanRule().copy(
            uploadLimitKiBps = 0,
            downloadLimitKiBps = 512,
            meteredUploadLimitKiBps = null,
            meteredDownloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS,
        )
        val validSettings = settings().copy(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        val archive = export(
            ConfigState(
                profiles = listOf(cleanProfile),
                rules = listOf(validRule),
                settings = validSettings,
            ),
        )
        val imported = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(512, imported.state.settings.uploadLimitKiBps)
        assertEquals(0, imported.state.settings.downloadLimitKiBps)
        assertEquals(128, imported.state.settings.meteredUploadLimitKiBps)
        assertEquals(64, imported.state.settings.meteredDownloadLimitKiBps)
        val importedRule = imported.state.rules.single()
        assertEquals(0, importedRule.uploadLimitKiBps)
        assertEquals(512, importedRule.downloadLimitKiBps)
        assertNull(importedRule.meteredUploadLimitKiBps)
        assertEquals(Bandwidth.MAX_LIMIT_KIBPS, importedRule.meteredDownloadLimitKiBps)

        fun forgedImport(payload: ConfigPayload): ConfigArchiveException {
            val sealed = ConfigArchive.sealPayload(payload, passphrase, created, version)
            return expectError { ConfigArchive.importArchive(sealed, passphrase) }
        }

        // Strict rejection of invalid global bandwidth values (including
        // max+1 and negative) for every field.
        val badSettings = listOf(
            validSettings.copy(uploadLimitKiBps = -1),
            validSettings.copy(uploadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validSettings.copy(downloadLimitKiBps = -1),
            validSettings.copy(downloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validSettings.copy(meteredUploadLimitKiBps = -1),
            validSettings.copy(meteredUploadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validSettings.copy(meteredDownloadLimitKiBps = -1),
            validSettings.copy(meteredDownloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
        )
        for (bad in badSettings) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedImport(
                    ConfigPayload(
                        profiles = listOf(cleanProfile),
                        rules = listOf(validRule),
                        settings = bad,
                    ),
                ).error,
            )
        }
        // Strict rejection of invalid per-rule overrides (null and explicit 0
        // remain valid; negative/above-max are invalid for every field).
        val badRules = listOf(
            validRule.copy(uploadLimitKiBps = -1),
            validRule.copy(uploadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validRule.copy(downloadLimitKiBps = -1),
            validRule.copy(downloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validRule.copy(meteredUploadLimitKiBps = -1),
            validRule.copy(meteredUploadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
            validRule.copy(meteredDownloadLimitKiBps = -1),
            validRule.copy(meteredDownloadLimitKiBps = Bandwidth.MAX_LIMIT_KIBPS + 1),
        )
        for (bad in badRules) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedImport(
                    ConfigPayload(
                        profiles = listOf(cleanProfile),
                        rules = listOf(bad),
                    ),
                ).error,
            )
        }
        // Explicit export of invalid programmatic state is rejected too.
        val badExport = expectError {
            export(
                ConfigState(
                    profiles = listOf(cleanProfile),
                    rules = listOf(validRule),
                    settings = validSettings.copy(uploadLimitKiBps = -1),
                ),
            )
        }
        assertEquals(ConfigArchiveError.INVALID_CONFIG, badExport.error)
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
    fun openArchiveThenMergeWithFreshStateKeepsConcurrentRecordUpdatesAndExistingSecrets() {
        val incoming = ConfigState(
            profiles = listOf(profile(id = "p-new", name = "New server")),
            rules = listOf(rule(id = "r-new", profileId = "p-new", name = "New rule")),
        )
        val archive = export(incoming)
        // Decrypt/open once, then later merge against freshest state containing
        // a worker-updated synced record and retained device-bound secret.
        val opened = ConfigArchive.openArchive(archive, passphrase)
        assertEquals(stripped(incoming).profiles, opened.importedState.profiles)
        assertEquals(stripped(incoming).rules, opened.importedState.rules)

        val freshExisting = ConfigState(
            profiles = listOf(profile(id = "p-1", name = "Existing").copy(encryptedPassword = "LOCAL_DEVICE_PW")),
            rules = listOf(rule(id = "r-1", profileId = "p-1", name = "Existing rule")),
            settings = settings(),
            syncedFiles = listOf(record(ruleId = "r-1", relativePath = "worker-fresh.txt")),
        )
        val result = ConfigArchive.mergeArchive(
            opened = opened,
            existing = freshExisting,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
        )
        assertEquals(listOf("p-1", "p-new"), result.state.profiles.map { it.id })
        assertEquals("LOCAL_DEVICE_PW", result.state.profiles.first { it.id == "p-1" }.encryptedPassword)
        assertEquals("", result.state.profiles.first { it.id == "p-new" }.encryptedPassword)
        assertEquals(
            listOf("r-1" to "worker-fresh.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
        // Existing importArchive API still produces the same merged result.
        val viaImportArchive = ConfigArchive.importArchive(
            archive,
            passphrase,
            existing = freshExisting,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.FAIL),
        )
        assertEquals(result.state, viaImportArchive.state)
        assertEquals(result.secrets, viaImportArchive.secrets)
        // REPLACE through mergeArchive ignores existing state like importArchive.
        val replaced = ConfigArchive.mergeArchive(
            opened,
            freshExisting,
            ImportOptions(mode = ImportMode.REPLACE),
        )
        assertEquals(stripped(incoming).profiles, replaced.state.profiles)
        assertEquals(stripped(incoming).rules, replaced.state.rules)
        assertTrue(replaced.state.syncedFiles.isEmpty())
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

    // ---- review fix helpers --------------------------------------------------

    private fun cleanProfile(
        id: String = "p-1",
        name: String = "Server",
        baseUrl: String = "https://dav.example.com/remote.php/dav/files/me",
        username: String = "me",
    ) = profile(id = id, name = name, baseUrl = baseUrl, username = username).copy(
        encryptedPassword = "",
        encryptedClientP12 = null,
        encryptedClientCertPassword = null,
        encryptedProxyPassword = null,
    )

    private fun cleanRule(
        id: String = "r-1",
        profileId: String = "p-1",
        name: String = "Rule",
    ) = rule(id = id, profileId = profileId, name = name).copy(encryptedPassphrase = "")

    private val payloadJsonCodec = Json {
        encodeDefaults = true
        explicitNulls = true
        allowStructuredMapKeys = false
    }

    private fun payloadJson(payload: ConfigPayload): String =
        payloadJsonCodec.encodeToString(ConfigPayload.serializer(), payload)

    private fun transformJsonObject(
        raw: String,
        transform: (MutableMap<String, JsonElement>) -> Unit,
    ): String {
        val obj = strictJson.parseToJsonElement(raw).jsonObject.toMutableMap()
        transform(obj)
        return JsonObject(obj).toString()
    }

    private fun transformPayload(
        payload: ConfigPayload,
        transform: (MutableMap<String, JsonElement>) -> Unit,
    ): String = transformJsonObject(payloadJson(payload), transform)

    private fun mutateObject(
        element: JsonElement,
        transform: (MutableMap<String, JsonElement>) -> Unit,
    ): JsonObject {
        val obj = element.jsonObject.toMutableMap()
        transform(obj)
        return JsonObject(obj)
    }

    private fun mutateArrayElement(
        element: JsonElement,
        index: Int,
        transform: (MutableMap<String, JsonElement>) -> Unit,
    ): JsonArray {
        val elements = element.jsonArray.toMutableList()
        elements[index] = mutateObject(elements[index], transform)
        return JsonArray(elements)
    }

    private fun nonCanonicalPadBase64(value: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val idx = value.indexOfLast { it != '=' }
        val v = alphabet.indexOf(value[idx])
        val changed = alphabet[(v xor 1) and 63]
        return value.substring(0, idx) + changed + value.substring(idx + 1)
    }

    // ---- P1.1 merge account mismatch -----------------------------------------

    @Test
    fun mergeSkipExistingDifferentAccountSkipsImportedRulesRecordsAndSecrets() {
        val existing = ConfigState(
            profiles = listOf(
                profile(
                    id = "p-1",
                    name = "Existing server",
                    baseUrl = "https://old.example.com/dav",
                    username = "old",
                ).copy(encryptedPassword = "EXISTING_DEVICE_PW"),
            ),
            rules = listOf(
                rule(id = "r-existing", profileId = "p-1", name = "Existing rule").copy(
                    encryptedPassphrase = "EXISTING_DEVICE_RULE_PASS",
                ),
            ),
            settings = settings(),
            syncedFiles = listOf(record(ruleId = "r-existing", relativePath = "existing.txt")),
        )
        val incoming = ConfigState(
            profiles = listOf(
                profile(id = "p-1", name = "Archive server", baseUrl = "https://new.example.com/dav", username = "new"),
                profile(id = "p-2", name = "Other new server"),
            ),
            rules = listOf(
                rule(id = "r-skip", profileId = "p-1", name = "Must not attach to old account"),
                rule(id = "r-new", profileId = "p-2", name = "Allowed new rule"),
            ),
            settings = AppSettings(scheduleHours = 12),
            syncedFiles = listOf(
                record(ruleId = "r-skip", relativePath = "wrong-account.txt"),
                record(ruleId = "r-new", relativePath = "allowed.txt"),
            ),
        )
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to "archive-prof-pass", "p-2" to "new-prof-pass"),
            rulePassphrases = mapOf("r-skip" to "archive-rule-pass", "r-new" to "new-rule-pass"),
        )
        val result = ConfigArchive.importArchive(
            export(incoming, includeSecrets = true, secrets = secrets),
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.SKIP_EXISTING),
        )
        assertEquals(setOf("p-1"), result.skippedProfileIds)
        assertEquals(setOf("r-skip"), result.skippedRuleIds)
        assertTrue(result.replacedProfileIds.isEmpty())
        assertTrue(result.replacedRuleIds.isEmpty())

        assertEquals(listOf("p-1", "p-2"), result.state.profiles.map { it.id })
        assertEquals("Existing server", result.state.profiles[0].name)
        assertEquals("https://old.example.com/dav", result.state.profiles[0].baseUrl)
        assertEquals("old", result.state.profiles[0].username)
        assertEquals("EXISTING_DEVICE_PW", result.state.profiles[0].encryptedPassword)
        assertEquals("Other new server", result.state.profiles[1].name)
        assertEquals("", result.state.profiles[1].encryptedPassword)

        assertEquals(listOf("r-existing", "r-new"), result.state.rules.map { it.id })
        assertEquals("Existing rule", result.state.rules[0].name)
        assertEquals("EXISTING_DEVICE_RULE_PASS", result.state.rules[0].encryptedPassphrase)
        assertEquals("Allowed new rule", result.state.rules[1].name)
        assertEquals(
            listOf("r-existing" to "existing.txt", "r-new" to "allowed.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
        assertEquals(
            ImportedSecrets(
                profilePasswords = mapOf("p-2" to "new-prof-pass"),
                rulePassphrases = mapOf("r-new" to "new-rule-pass"),
            ),
            result.secrets,
        )
        assertTrue(result.warnings.isNotEmpty())
        val warningText = result.warnings.joinToString("\n")
        for (sensitive in listOf("p-1", "r-skip", "archive-prof-pass", "archive-rule-pass", "new.example.com")) {
            assertFalse("warning leaked $sensitive", warningText.contains(sensitive))
        }
        assertEquals(existing, existing.copy())
    }

    // ---- P1.2 overlap validation ---------------------------------------------

    @Test
    fun importRejectsOverlappingEnabledRulesAndAllowsDisjointOrDisabled() {
        val p1 = cleanProfile(id = "p-1")
        fun forged(
            profiles: List<ServerProfile>,
            rules: List<FolderRule>,
        ): ConfigArchiveException {
            val payload = ConfigPayload(profiles = profiles, rules = rules)
            return expectError {
                ConfigArchive.importArchive(
                    ConfigArchive.sealPayload(payload, passphrase, created, version),
                    passphrase,
                )
            }
        }

        val base = cleanRule(id = "r-a", profileId = "p-1").copy(
            enabled = true,
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            remotePath = "photos",
            includeExtensions = listOf("jpg"),
        )
        // Same local tree with overlapping extensions.
        val sameLocal = base.copy(
            id = "r-b",
            localTreeUri = base.localTreeUri,
            remotePath = "photos2",
            includeExtensions = listOf("jpg", "png"),
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(listOf(p1), listOf(base, sameLocal)).error)

        // Same remote path on the same profile account with overlapping extensions.
        val sameRemote = base.copy(
            id = "r-c",
            localTreeUri = "content://tree/other",
            remotePath = base.remotePath,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(listOf(p1), listOf(base, sameRemote)).error)

        // Nested local tree where ancestor is recursive.
        val root = base.copy(
            id = "r-root",
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            remotePath = "root",
            recursive = true,
        )
        val nested = base.copy(
            id = "r-nested",
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
            remotePath = "nested",
            recursive = false,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(listOf(p1), listOf(root, nested)).error)

        // Same server account through two profiles + same remote path.
        val p2 = cleanProfile(id = "p-2")
        val otherProfile = base.copy(
            id = "r-other-profile",
            profileId = "p-2",
            localTreeUri = "content://tree/different",
            remotePath = base.remotePath,
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forged(listOf(p1, p2), listOf(base, otherProfile)).error,
        )

        // Disabled rules never conflict.
        val disabled = ConfigArchive.importArchive(
            ConfigArchive.sealPayload(
                ConfigPayload(
                    profiles = listOf(p1),
                    rules = listOf(base.copy(enabled = false), base.copy(id = "r-disabled", enabled = false)),
                ),
                passphrase,
                created,
                version,
            ),
            passphrase,
        )
        assertEquals(2, disabled.state.rules.size)

        // Same local root with disjoint extension filters remains allowed per RuleOverlap.
        val jpg = base.copy(id = "r-jpg", localTreeUri = "tree://same-root", remotePath = "root", includeExtensions = listOf("jpg"))
        val pdf = base.copy(id = "r-pdf", localTreeUri = "tree://same-root", remotePath = "root", includeExtensions = listOf("pdf"))
        val disjoint = ConfigArchive.importArchive(
            ConfigArchive.sealPayload(
                ConfigPayload(profiles = listOf(p1), rules = listOf(jpg, pdf)),
                passphrase,
                created,
                version,
            ),
            passphrase,
        )
        assertEquals(listOf("r-jpg", "r-pdf"), disjoint.state.rules.map { it.id })
    }

    @Test
    fun mergeRejectsCrossOverlapBetweenExistingAndImportedRules() {
        val existingProfile = cleanProfile(id = "p-1")
        val existingRule = cleanRule(id = "r-existing", profileId = "p-1").copy(
            enabled = true,
            localTreeUri = "tree://shared-local",
            remotePath = "existing-remote",
            includeExtensions = listOf("jpg"),
        )
        val existing = ConfigState(profiles = listOf(existingProfile), rules = listOf(existingRule))
        val cases = listOf(
            // Cross overlap via same local tree.
            FolderRule(
                id = "r-in", profileId = "p-2", name = "Incoming local overlap",
                localTreeUri = "tree://shared-local", localLabel = "In", remotePath = "incoming-remote",
                includeExtensions = listOf("jpg"), enabled = true, recursive = false,
            ),
            // Cross overlap via same account remote path.
            FolderRule(
                id = "r-in", profileId = "p-2", name = "Incoming remote overlap",
                localTreeUri = "tree://other-local", localLabel = "In", remotePath = "existing-remote",
                includeExtensions = listOf("jpg"), enabled = true, recursive = false,
            ),
        )
        for (incomingRule in cases) {
            val incoming = ConfigState(
                profiles = listOf(cleanProfile(id = "p-2")),
                rules = listOf(incomingRule),
            )
            val archive = export(incoming)
            for (policy in MergeConflictPolicy.entries) {
                val err = expectError {
                    ConfigArchive.importArchive(
                        archive,
                        passphrase,
                        existing = existing,
                        options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = policy),
                    )
                }
                assertEquals(ConfigArchiveError.INVALID_CONFIG, err.error)
            }
        }
        assertEquals(listOf("r-existing"), existing.rules.map { it.id })
    }

    @Test
    fun mergeReplaceExistingRuleWithoutImportedRecordsClearsStaleRecords() {
        val existing = ConfigState(
            profiles = listOf(cleanProfile(id = "p-1")),
            rules = listOf(
                cleanRule(id = "r-1", profileId = "p-1", name = "Old r1"),
                cleanRule(id = "r-keep", profileId = "p-1", name = "Keep"),
            ),
            syncedFiles = listOf(
                record(ruleId = "r-1", relativePath = "stale.txt"),
                record(ruleId = "r-keep", relativePath = "keep.txt"),
            ),
        )
        val incoming = ConfigState(
            profiles = listOf(cleanProfile(id = "p-1")),
            rules = listOf(cleanRule(id = "r-1", profileId = "p-1", name = "Replaced r1")),
            syncedFiles = emptyList(),
        )
        val result = ConfigArchive.importArchive(
            export(incoming),
            passphrase,
            existing = existing,
            options = ImportOptions(mode = ImportMode.MERGE, conflictPolicy = MergeConflictPolicy.REPLACE_EXISTING),
        )
        assertEquals(setOf("r-1"), result.replacedRuleIds)
        assertEquals(listOf("r-1", "r-keep"), result.state.rules.map { it.id })
        assertEquals(
            listOf("r-keep" to "keep.txt"),
            result.state.syncedFiles.map { it.ruleId to it.relativePath },
        )
    }

    // ---- P2.3 strict JSON duplicate keys -------------------------------------

    @Test
    fun duplicateJsonKeysRejectedInEnvelopeAndPayloadIncludingNestedAndEscapedKeys() {
        val archive = export(fullState())
        val duplicateEnvelopeTop = archive.replaceFirst(
            "\"format\":\"${ConfigArchive.FORMAT}\"",
            "\"format\":\"${ConfigArchive.FORMAT}\",\"format\":\"other\"",
        )
        assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, expectError { ConfigArchive.importArchive(duplicateEnvelopeTop, passphrase) }.error)

        val duplicateEnvelopeNested = archive.replaceFirst(
            "\"iterations\":${ConfigArchive.KDF_DEFAULT_ITERATIONS}",
            "\"iterations\":${ConfigArchive.KDF_DEFAULT_ITERATIONS},\"iterations\":1",
        )
        assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, expectError { ConfigArchive.importArchive(duplicateEnvelopeNested, passphrase) }.error)

        val escapedEnvelopeKey = archive.replaceFirst(
            "\"format\":\"${ConfigArchive.FORMAT}\"",
            "\"format\":\"${ConfigArchive.FORMAT}\",\"\\u0066ormat\":\"other\"",
        )
        assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, expectError { ConfigArchive.importArchive(escapedEnvelopeKey, passphrase) }.error)

        val payload = ConfigPayload(
            profiles = listOf(cleanProfile()),
            rules = listOf(cleanRule()),
            settings = settings(),
            syncedFiles = listOf(record()),
        )
        val rawPayload = payloadJson(payload)
        assertEquals(1, ConfigArchive.importArchive(ConfigArchive.sealRawPayload(rawPayload, passphrase, created, version), passphrase).state.profiles.size)

        fun forged(raw: String): ConfigArchiveException = expectError {
            ConfigArchive.importArchive(ConfigArchive.sealRawPayload(raw, passphrase, created, version), passphrase)
        }

        val duplicatePayloadTop = "{\"profiles\":[]," + rawPayload.removePrefix("{")
        assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(duplicatePayloadTop).error)

        val duplicateProfileNested = rawPayload.replaceFirst(
            "\"id\":\"p-1\"",
            "\"id\":\"p-1\",\"id\":\"p-1\"",
        )
        assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(duplicateProfileNested).error)

        val escapedProfileKey = rawPayload.replaceFirst(
            "\"id\":\"p-1\"",
            "\"id\":\"p-1\",\"\\u0069d\":\"p-1\"",
        )
        assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(escapedProfileKey).error)

        val secretPayload = payload.copy(
            secrets = ConfigSecrets(rulePassphrases = mapOf("r-1" to "rule-secret-pass")),
        )
        val secretRaw = payloadJson(secretPayload)
        assertTrue(secretRaw.contains("\"rulePassphrases\":{\"r-1\":\"rule-secret-pass\"}"))
        val duplicateMapKey = secretRaw.replaceFirst(
            "\"rulePassphrases\":{",
            "\"rulePassphrases\":{\"\\u0072-1\":\"other\",",
        )
        assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(duplicateMapKey).error)

        // Non-duplicate escaped keys and strings with punctuation/escapes are valid JSON.
        val escapedValidKey = rawPayload.replaceFirst("\"profiles\"", "\"\\u0070rofiles\"")
        assertEquals(
            1,
            ConfigArchive.importArchive(ConfigArchive.sealRawPayload(escapedValidKey, passphrase, created, version), passphrase).state.profiles.size,
        )
        val punctuation = "Payload { \"quoted\" } [x] : , \\u0041 \n\t line ✓"
        val trickyState = fullState().let { state ->
            state.copy(profiles = state.profiles.map { it.copy(name = punctuation) })
        }
        val roundTrip = ConfigArchive.importArchive(export(trickyState), passphrase)
        assertEquals(punctuation, roundTrip.state.profiles.single().name)

        // Malformed JSON is still rejected.
        for (malformed in listOf("{", "{\"a\":\"\\u12\"}", "{\"a\":\"\\q\"}")) {
            assertEquals(ConfigArchiveError.MALFORMED_ARCHIVE, expectError { ConfigArchive.importArchive(malformed, passphrase) }.error)
        }
    }

    // ---- P2.4 validation parity ----------------------------------------------

    @Test
    fun importValidationMatchesRuntimeFiltersAndSchedules() {
        val p1 = cleanProfile(id = "p-1")
        fun payload(rule: FolderRule = cleanRule(), settings: AppSettings = settings()): ConfigPayload =
            ConfigPayload(profiles = listOf(p1), rules = listOf(rule), settings = settings)

        fun forgedError(payload: ConfigPayload): ConfigArchiveException = expectError {
            ConfigArchive.importArchive(
                ConfigArchive.sealPayload(payload, passphrase, created, version),
                passphrase,
            )
        }

        fun assertRuleAccepted(rule: FolderRule): ConfigState =
            ConfigArchive.importArchive(
                ConfigArchive.sealPayload(payload(rule), passphrase, created, version),
                passphrase,
            ).state

        // Regex: invalid/blank/over 256 rejected; 256 accepted.
        for (regex in listOf("[", "   ", "a".repeat(FileFilter.MAX_REGEX_LENGTH + 1))) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedError(payload(cleanRule().copy(includeRegex = regex))).error,
            )
        }
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedError(payload(cleanRule().copy(excludeRegex = "("))).error,
        )
        assertRuleAccepted(cleanRule().copy(includeRegex = "a".repeat(FileFilter.MAX_REGEX_LENGTH)))

        // Globs: blank, too long, too many rejected; exact limits accepted.
        for (patterns in listOf(
            listOf("   "),
            listOf("/"),
            listOf("a".repeat(FileFilter.MAX_PATTERN_LENGTH + 1)),
            (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "file$it.txt" },
        )) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedError(payload(cleanRule().copy(includePatterns = patterns))).error,
            )
        }
        assertRuleAccepted(cleanRule().copy(includePatterns = (1..FileFilter.MAX_PATTERN_COUNT).map { "f$it.txt" }))
        assertRuleAccepted(cleanRule().copy(includePatterns = listOf("a".repeat(FileFilter.MAX_PATTERN_LENGTH))))

        // Size and modified-date bounds: negative and reversed rejected; equal bounds accepted.
        for (rule in listOf(
            cleanRule().copy(minFileSizeBytes = -1L),
            cleanRule().copy(maxFileSizeBytes = -1L),
            cleanRule().copy(minFileSizeBytes = 10L, maxFileSizeBytes = 9L),
            cleanRule().copy(modifiedAfterEpochMs = -1L),
            cleanRule().copy(modifiedBeforeEpochMs = -1L),
            cleanRule().copy(modifiedAfterEpochMs = 2_000L, modifiedBeforeEpochMs = 1_000L),
        )) {
            assertEquals(ConfigArchiveError.INVALID_CONFIG, forgedError(payload(rule)).error)
        }
        assertRuleAccepted(cleanRule().copy(minFileSizeBytes = 10L, maxFileSizeBytes = 10L))
        assertRuleAccepted(cleanRule().copy(modifiedAfterEpochMs = 1_000L, modifiedBeforeEpochMs = 1_000L))

        // Schedule windows: start < end and bounds.
        for (spec in listOf(
            ScheduleSpec(windows = listOf(TimeWindow(600, 600))),
            ScheduleSpec(windows = listOf(TimeWindow(700, 600))),
            ScheduleSpec(windows = listOf(TimeWindow(0, 1441))),
            ScheduleSpec(windows = listOf(TimeWindow(-1, 10))),
        )) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedError(payload(cleanRule().copy(scheduleSpec = spec))).error,
            )
        }
        assertRuleAccepted(cleanRule().copy(scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(0, 1440)))))

        // Cron syntax/semantic validation via CronExpression/ScheduleEvaluator.
        for (spec in listOf(
            ScheduleSpec(cron = "not a cron"),
            ScheduleSpec(cron = "61 * * * *"),
            ScheduleSpec(cron = "0 0 31 2 *"),
            ScheduleSpec(cron = "0 9 * * 1", weekdays = setOf(2)),
            ScheduleSpec(cron = "0 9 * * *", windows = listOf(TimeWindow(600, 660))),
            ScheduleSpec(intervalMinutes = 14),
            ScheduleSpec(intervalMinutes = 10_081),
            ScheduleSpec(skipIfRecentMinutes = 0),
            ScheduleSpec(skipIfRecentMinutes = 10_081),
            ScheduleSpec(weekdays = setOf(0)),
            ScheduleSpec(weekdays = setOf(8)),
        )) {
            assertEquals(
                ConfigArchiveError.INVALID_CONFIG,
                forgedError(payload(cleanRule().copy(scheduleSpec = spec))).error,
            )
        }
        assertRuleAccepted(
            cleanRule().copy(
                scheduleSpec = ScheduleSpec(
                    cron = "0 9 * * 1-5",
                    weekdays = setOf(1, 5),
                    windows = listOf(TimeWindow(540, 541)),
                    intervalMinutes = 15,
                    skipIfRecentMinutes = 1,
                ),
            ),
        )
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedError(payload(settings = settings().copy(scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(100, 100)))))).error,
        )

        // List caps match backend: extensions allow MAX_LIST_ITEMS, patterns use FileFilter cap.
        assertRuleAccepted(cleanRule().copy(includeExtensions = List(ConfigArchive.MAX_LIST_ITEMS) { "jpg" }))
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            forgedError(payload(cleanRule().copy(includeExtensions = List(ConfigArchive.MAX_LIST_ITEMS + 1) { "jpg" }))).error,
        )
    }

    // ---- P2.5 passphrase policy / Unicode ------------------------------------

    @Test
    fun passphrasePolicyRejectsWeakBlankTooLongAndNormalizesNfc() {
        val empty = ConfigState()
        val weak = listOf("", " ", "        ", "short", "1234567", "\t\t\t\t")
        for (candidate in weak) {
            assertEquals(
                ConfigArchiveError.INVALID_PASSPHRASE,
                expectError { ConfigArchive.export(empty, candidate) }.error,
            )
        }
        val archive = export(empty)
        for (candidate in weak) {
            assertEquals(
                ConfigArchiveError.INVALID_PASSPHRASE,
                expectError { ConfigArchive.importArchive(archive, candidate) }.error,
            )
        }
        val minPass = "12345678"
        assertEquals(
            empty,
            ConfigArchive.importArchive(
                ConfigArchive.export(empty, minPass, createdAtEpochMs = created, appVersion = version),
                minPass,
            ).state,
        )
        val maxPass = "p".repeat(ConfigArchive.MAX_PASSPHRASE_CHARS)
        assertEquals(
            empty,
            ConfigArchive.importArchive(
                ConfigArchive.export(empty, maxPass, createdAtEpochMs = created, appVersion = version),
                maxPass,
            ).state,
        )
        assertEquals(
            ConfigArchiveError.INVALID_PASSPHRASE,
            expectError { ConfigArchive.export(empty, maxPass + "x") }.error,
        )

        val nfc = "café-päss-✓-secret"
        val nfd = Normalizer.normalize(nfc, Normalizer.Form.NFD)
        assertNotEquals(nfc, nfd)
        val archiveFromNfd = ConfigArchive.export(fullState(), nfd, createdAtEpochMs = created, appVersion = version)
        assertEquals(stripped(fullState()), ConfigArchive.importArchive(archiveFromNfd, nfc).state)
        val archiveFromNfc = ConfigArchive.export(fullState(), nfc, createdAtEpochMs = created, appVersion = version)
        assertEquals(stripped(fullState()), ConfigArchive.importArchive(archiveFromNfc, nfd).state)
        assertEquals(
            ConfigArchiveError.DECRYPT_FAILED,
            expectError { ConfigArchive.importArchive(archiveFromNfc, "café-päss-✓-secreu") }.error,
        )
    }

    // ---- P2.6 size boundaries / hygiene seams --------------------------------

    @Test
    fun sizeBoundariesAcceptExactCapsAndRejectOverCapsEarly() {
        val exactString = "x".repeat(ConfigArchive.MAX_ARCHIVE_BYTES)
        assertEquals(
            ConfigArchiveError.MALFORMED_ARCHIVE,
            expectError { ConfigArchive.importArchive(exactString, passphrase) }.error,
        )
        val exactBytes = ByteArray(ConfigArchive.MAX_ARCHIVE_BYTES) { 'x'.code.toByte() }
        assertEquals(
            ConfigArchiveError.MALFORMED_ARCHIVE,
            expectError { ConfigArchive.importArchive(exactBytes, passphrase) }.error,
        )
        val multiByte = "✓".repeat(ConfigArchive.MAX_ARCHIVE_BYTES / 3 + 1)
        assertTrue(multiByte.length < ConfigArchive.MAX_ARCHIVE_BYTES)
        assertEquals(
            ConfigArchiveError.OVERSIZED_ARCHIVE,
            expectError { ConfigArchive.importArchive(multiByte, passphrase) }.error,
        )

        val maxPayload = "x".repeat(ConfigArchive.MAX_PAYLOAD_BYTES)
        val maxPayloadArchive = ConfigArchive.sealRawPayload(maxPayload, passphrase, created, version)
        assertTrue(maxPayloadArchive.isNotEmpty())
        assertEquals(
            ConfigArchiveError.OVERSIZED_PAYLOAD,
            expectError {
                ConfigArchive.sealRawPayload("x".repeat(ConfigArchive.MAX_PAYLOAD_BYTES + 1), passphrase, created, version)
            }.error,
        )

        val payloadBytes = """{"profiles":[],"rules":[],"settings":{},"syncedFiles":[]}""".toByteArray(Charsets.UTF_8)
        val archiveFromBytes = ConfigArchive.sealRawPayloadBytes(payloadBytes, passphrase, created, version)
        assertTrue(payloadBytes.all { it == 0.toByte() })
        assertEquals(0, ConfigArchive.importArchive(archiveFromBytes, passphrase).state.profiles.size)
    }

    // ---- P2.7 base64 header variants -----------------------------------------

    @Test
    fun nonCanonicalBase64HeaderAndCiphertextVariantsAreRejected() {
        val archive = export(fullState())
        val env = strictJson.parseToJsonElement(archive).jsonObject
        val salt = env["kdf"]!!.jsonObject["salt"]!!.jsonPrimitive.content
        val nonce = env["cipher"]!!.jsonObject["nonce"]!!.jsonPrimitive.content
        val ciphertext = env["ciphertext"]!!.jsonPrimitive.content

        val saltVariants = listOf(
            salt.take(8) + "\n" + salt.drop(8),
            " $salt",
            "$salt ",
            salt.dropLast(2),
            nonCanonicalPadBase64(salt),
        )
        for (variant in saltVariants) {
            val tampered = mutateEnvelope(archive) { obj ->
                mutateNested(obj, "kdf") { it["salt"] = JsonPrimitive(variant) }
            }
            assertEquals(
                ConfigArchiveError.INVALID_KDF_PARAMETERS,
                expectError { ConfigArchive.importArchive(tampered, passphrase) }.error,
            )
        }
        val nonceVariants = listOf(
            nonce.take(4) + "\n" + nonce.drop(4),
            "$nonce==",
            nonce.dropLast(1),
            nonce + " ",
        )
        for (variant in nonceVariants) {
            val tampered = mutateEnvelope(archive) { obj ->
                mutateNested(obj, "cipher") { it["nonce"] = JsonPrimitive(variant) }
            }
            assertEquals(
                ConfigArchiveError.INVALID_HEADER,
                expectError { ConfigArchive.importArchive(tampered, passphrase) }.error,
            )
        }
        val ciphertextVariants = listOf(
            ciphertext.take(8) + "\n" + ciphertext.drop(8),
            " $ciphertext",
            ciphertext.dropLast(2),
        )
        for (variant in ciphertextVariants) {
            val tampered = mutateEnvelope(archive) { it["ciphertext"] = JsonPrimitive(variant) }
            assertEquals(
                ConfigArchiveError.MALFORMED_ARCHIVE,
                expectError { ConfigArchive.importArchive(tampered, passphrase) }.error,
            )
        }
    }

    // ---- P2.7 caps boundaries -------------------------------------------------

    @Test
    fun collectionAndStringCapsAcceptExactMaximumAndRejectOneOver() {
        val p1 = cleanProfile(id = "p-1")
        fun importPayload(payload: ConfigPayload) =
            ConfigArchive.importArchive(
                ConfigArchive.sealPayload(payload, passphrase, created, version),
                passphrase,
            )

        // Profiles exact max accepted; over rejected.
        val maxProfiles = importPayload(
            ConfigPayload(profiles = List(ConfigArchive.MAX_PROFILES) { cleanProfile(id = "p-$it") }),
        )
        assertEquals(ConfigArchive.MAX_PROFILES, maxProfiles.state.profiles.size)
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError {
                importPayload(ConfigPayload(profiles = List(ConfigArchive.MAX_PROFILES + 1) { cleanProfile(id = "p-$it") }))
            }.error,
        )

        // Rules exact max accepted; over rejected.
        fun minimalRule(id: String) = FolderRule(
            id = id,
            profileId = "p-1",
            name = "Rule",
            localTreeUri = "tree://r-$id",
            localLabel = "Rule",
            remotePath = "remote-$id",
            enabled = false,
        )
        val maxRules = importPayload(
            ConfigPayload(
                profiles = listOf(p1),
                rules = List(ConfigArchive.MAX_RULES) { minimalRule("r-$it") },
            ),
        )
        assertEquals(ConfigArchive.MAX_RULES, maxRules.state.rules.size)
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError {
                importPayload(
                    ConfigPayload(
                        profiles = listOf(p1),
                        rules = List(ConfigArchive.MAX_RULES + 1) { minimalRule("r-$it") },
                    ),
                )
            }.error,
        )

        // String exact max accepted; over rejected.
        val maxName = "x".repeat(ConfigArchive.MAX_NAME_CHARS)
        val maxNameState = importPayload(ConfigPayload(profiles = listOf(cleanProfile(name = maxName))))
        assertEquals(maxName, maxNameState.state.profiles.single().name)
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError {
                importPayload(ConfigPayload(profiles = listOf(cleanProfile(name = maxName + "x"))))
            }.error,
        )

        // Schedule windows exact max accepted; over rejected.
        val maxWindows = List(ConfigArchive.MAX_SCHEDULE_WINDOWS) { TimeWindow(0, 1440) }
        val maxWindowsState = importPayload(
            ConfigPayload(
                profiles = listOf(p1),
                rules = listOf(cleanRule().copy(scheduleSpec = ScheduleSpec(windows = maxWindows))),
            ),
        )
        assertEquals(maxWindows.size, maxWindowsState.state.rules.single().scheduleSpec!!.windows.size)
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError {
                importPayload(
                    ConfigPayload(
                        profiles = listOf(p1),
                        rules = listOf(
                            cleanRule().copy(
                                scheduleSpec = ScheduleSpec(windows = maxWindows + TimeWindow(0, 1440)),
                            ),
                        ),
                    ),
                )
            }.error,
        )
    }

    @Test
    fun maxSyncedRecordsBoundaryAcceptedAndOneOverRejected() {
        fun compactPayload(recordCount: Int): String {
            val estimated = 160 + recordCount * 100
            val sb = StringBuilder(estimated)
            sb.append("{\"profiles\":[{\"id\":\"p-1\",\"name\":\"P\",\"baseUrl\":\"https://dav.example.com/dav\",\"username\":\"u\"}],")
            sb.append("\"rules\":[{\"id\":\"r-1\",\"profileId\":\"p-1\",\"name\":\"R\",\"localTreeUri\":\"tree://r\",\"localLabel\":\"L\",\"remotePath\":\"remote\"}],")
            sb.append("\"settings\":{},\"syncedFiles\":[")
            for (i in 0 until recordCount) {
                if (i > 0) sb.append(',')
                sb.append("{\"localUri\":\"u\",\"ruleId\":\"r-1\",\"relativePath\":\"p")
                    .append(i)
                    .append("\",\"syncedAtEpochMs\":0,\"direction\":\"U\"}")
            }
            sb.append("]}")
            return sb.toString()
        }

        fun importCompact(count: Int) = ConfigArchive.importArchive(
            ConfigArchive.sealRawPayload(compactPayload(count), passphrase, created, version),
            passphrase,
        )

        val exact = importCompact(ConfigArchive.MAX_SYNCED_RECORDS)
        assertEquals(ConfigArchive.MAX_SYNCED_RECORDS, exact.state.syncedFiles.size)
        assertEquals("p0", exact.state.syncedFiles.first().relativePath)
        assertEquals("p${ConfigArchive.MAX_SYNCED_RECORDS - 1}", exact.state.syncedFiles.last().relativePath)
        assertEquals(
            ConfigArchiveError.INVALID_CONFIG,
            expectError { importCompact(ConfigArchive.MAX_SYNCED_RECORDS + 1) }.error,
        )
    }

    // ---- P2.7 payload structure + UTF-8 --------------------------------------

    @Test
    fun authenticatedPayloadRejectsUnknownMissingNestedFieldsAndInvalidUtf8() {
        val basePayload = ConfigPayload(
            profiles = listOf(cleanProfile()),
            rules = listOf(cleanRule()),
            settings = settings(),
            syncedFiles = listOf(record()),
        )
        val baseRaw = payloadJson(basePayload)
        assertEquals(
            1,
            ConfigArchive.importArchive(ConfigArchive.sealRawPayload(baseRaw, passphrase, created, version), passphrase).state.profiles.size,
        )

        fun forged(raw: String): ConfigArchiveException = expectError {
            ConfigArchive.importArchive(ConfigArchive.sealRawPayload(raw, passphrase, created, version), passphrase)
        }

        val unknownCases = listOf(
            transformPayload(basePayload) { it["extra"] = JsonPrimitive(true) },
            transformPayload(basePayload) { obj ->
                obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { it["future"] = JsonPrimitive(1) }
            },
            transformPayload(basePayload) { obj ->
                obj["rules"] = mutateArrayElement(obj["rules"]!!, 0) { it["future"] = JsonPrimitive(1) }
            },
            transformPayload(basePayload) { obj ->
                obj["settings"] = mutateObject(obj["settings"]!!) { it["future"] = JsonPrimitive("x") }
            },
            transformPayload(basePayload) { obj ->
                obj["syncedFiles"] = mutateArrayElement(obj["syncedFiles"]!!, 0) { it["future"] = JsonPrimitive("x") }
            },
            transformPayload(basePayload) { obj ->
                obj["rules"] = mutateArrayElement(obj["rules"]!!, 0) { r ->
                    r["scheduleSpec"] = mutateObject(r["scheduleSpec"]!!) { it["future"] = JsonPrimitive(1) }
                }
            },
            transformPayload(basePayload) { obj ->
                obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { p ->
                    p["lastCapabilities"] = mutateObject(p["lastCapabilities"]!!) { it["future"] = JsonPrimitive(1) }
                }
            },
            transformJsonObject(
                payloadJson(basePayload.copy(secrets = ConfigSecrets(profilePasswords = mapOf("p-1" to "pw")))),
            ) { obj ->
                obj["secrets"] = mutateObject(obj["secrets"]!!) { it["future"] = JsonObject(emptyMap()) }
            },
        )
        for (raw in unknownCases) {
            assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(raw).error)
        }

        val missingCases = listOf(
            transformPayload(basePayload) { obj ->
                obj["profiles"] = mutateArrayElement(obj["profiles"]!!, 0) { it.remove("baseUrl") }
            },
            transformPayload(basePayload) { obj ->
                obj["rules"] = mutateArrayElement(obj["rules"]!!, 0) { it.remove("localTreeUri") }
            },
            transformPayload(basePayload) { obj ->
                obj["syncedFiles"] = mutateArrayElement(obj["syncedFiles"]!!, 0) { it.remove("relativePath") }
            },
        )
        for (raw in missingCases) {
            assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, forged(raw).error)
        }

        val invalidUtf8Bytes = byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D)
        val forgedUtf8 = ConfigArchive.sealRawPayloadBytes(invalidUtf8Bytes, passphrase, created, version)
        assertEquals(ConfigArchiveError.MALFORMED_PAYLOAD, expectError { ConfigArchive.importArchive(forgedUtf8, passphrase) }.error)
    }

    // ---- P2.7 secret scanners / error hygiene --------------------------------

    @Test
    fun errorsHaveNullCauseAndSecretScannersCoverAllOutputChannels() {
        val state = fullState()
        val secrets = ConfigSecrets(
            profilePasswords = mapOf("p-1" to serverPassword()),
            profileClientP12 = mapOf("p-1" to clientP12()),
            profileClientCertPasswords = mapOf("p-1" to clientP12Password()),
            profileProxyPasswords = mapOf("p-1" to proxyPassword()),
            rulePassphrases = mapOf("r-1" to rulePassphrase()),
        )
        val archive = export(state, includeSecrets = true, secrets = secrets)
        val env = strictJson.parseToJsonElement(archive).jsonObject
        val header = JsonObject(env.filterKeys { it != "ciphertext" }).toString()
        val ciphertextB64 = env["ciphertext"]!!.jsonPrimitive.content
        val ciphertextBytes = Base64.getDecoder().decode(ciphertextB64)
        val ciphertextLatin1 = String(ciphertextBytes, Charsets.ISO_8859_1)
        val result = ConfigArchive.importArchive(archive, passphrase)
        val rendered = listOf(
            archive,
            header,
            ciphertextB64,
            ciphertextLatin1,
            String(ciphertextBytes, Charsets.UTF_8),
            result.toString(),
            result.state.toString(),
            result.metadata.toString(),
            result.secrets.toString(),
            result.secrets.asConfigSecrets().toString(),
            result.warnings.toString(),
        )
        val allSecrets = listOf(
            serverPassword(),
            clientP12(),
            clientP12Password(),
            proxyPassword(),
            rulePassphrase(),
            passphrase,
        )
        for (secret in allSecrets) {
            val base64Secret = Base64.getEncoder().encodeToString(secret.toByteArray(Charsets.UTF_8))
            assertFalse("raw archive leaked secret", archive.contains(secret))
            assertFalse("header leaked secret", header.contains(secret))
            assertFalse("ciphertext leaked secret", ciphertextLatin1.contains(secret))
            assertFalse("ciphertext base64 field leaked secret", ciphertextB64.contains(secret))
            assertFalse("base64 secret leaked in raw archive", archive.contains(base64Secret))
            assertFalse("base64 secret leaked in header", header.contains(base64Secret))
            assertFalse("base64 secret leaked in ciphertext", ciphertextLatin1.contains(base64Secret))
            for (text in rendered) {
                assertFalse("rendered string leaked secret", text.contains(secret))
            }
        }

        val attempted = "DefinitelyWrongSecret!999"
        val errors = listOf(
            expectError { ConfigArchive.importArchive(archive, attempted) },
            expectError { ConfigArchive.importArchive("not json", passphrase) },
            expectError { ConfigArchive.importArchive(archive, "short") },
            expectError {
                ConfigArchive.export(
                    ConfigState(profiles = listOf(profile(name = "x".repeat(ConfigArchive.MAX_NAME_CHARS + 1)))),
                    passphrase,
                )
            },
            expectError {
                ConfigArchive.export(
                    ConfigState(),
                    attempted,
                    includeSecrets = true,
                    secrets = ConfigSecrets(profilePasswords = mapOf("x" to serverPassword())),
                )
            },
        )
        for (err in errors) {
            assertNull(err.cause)
            val logText = listOf(err.toString(), err.message.orEmpty()).joinToString(" ")
            assertFalse(logText.contains(attempted))
            for (secret in allSecrets) {
                assertFalse(logText.contains(secret))
            }
        }
    }
    @Test
    fun observabilityCollectionsAreExcludedFromConfigArchive() {
        val base = fullState()
        val appState = AppState(
            profiles = base.profiles,
            rules = base.rules,
            settings = base.settings,
            syncedFiles = base.syncedFiles,
            logs = listOf(
                com.webdavsync.data.SyncLogEntry(
                    "l1", 1L, "Sync: Rule", "Uploaded 1", true,
                ),
            ),
            transferDiagnostics = listOf(
                com.webdavsync.data.TransferDiagnosticEntry(
                    timestampEpochMs = 1L,
                    ruleId = "r-1",
                    relativePath = "secret-dir/private.txt",
                    direction = "UPLOAD",
                    localBytes = 10L,
                    wireBytes = 10L,
                ),
            ),
            runMetrics = listOf(
                com.webdavsync.data.SyncRunMetric(
                    timestampEpochMs = 1L,
                    ruleId = "r-1",
                    outcome = "SUCCESS",
                    uploaded = 1,
                    bytesUploaded = 10L,
                ),
            ),
        )
        assertEquals(base, appState.toConfigState())
        val archive = export(appState.toConfigState())
        assertFalse(archive.contains("secret-dir"))
        assertFalse(archive.contains("private.txt"))
        assertFalse(archive.contains("transferDiagnostics"))
        assertFalse(archive.contains("runMetrics"))
        assertFalse(archive.contains("syncListingStates"))
        val imported = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(base), imported.state)
        // Imported state has no observability fields to carry; conversion
        // preserves only config collections and round-trips identically.
        val appImported = AppState(
            profiles = imported.state.profiles,
            rules = imported.state.rules,
            settings = imported.state.settings,
            syncedFiles = imported.state.syncedFiles,
        )
        assertEquals(imported.state, appImported.toConfigState())
    }

    @Test
    fun deviceLocalSyncListingStatesAreExcludedFromConfigArchive() {
        val base = fullState()
        val tokenMarker = "https://sync.example/TOKEN_SECRET_ARCHIVE_EXCLUSION"
        val pathMarker = "private-listing/path.txt"
        val appState = AppState(
            profiles = base.profiles,
            rules = base.rules,
            settings = base.settings,
            syncedFiles = base.syncedFiles,
            syncListingStates = mapOf(
                "r-1" to "{\"syncToken\":\"$tokenMarker\",\"relativePath\":\"$pathMarker\"}",
            ),
        )
        // Device-local listing snapshots/tokens never enter ConfigState.
        assertEquals(base, appState.toConfigState())
        val archive = export(appState.toConfigState())
        assertFalse(archive.contains(tokenMarker))
        assertFalse(archive.contains(pathMarker))
        assertFalse(archive.contains("syncListingStates"))
        val imported = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(base), imported.state)
        // Old/new archive roundtrip remains unaffected; imports have no listing state.
        assertEquals(ConfigState(), ConfigArchive.importArchive(export(ConfigState()), passphrase).state)
    }

    @Test
    fun mediaStoreRuleRoundTripsAndInvalidSourceCombinationsAreRejected() {
        val profile = cleanProfile(id = "p-1")
        val mediaRule = cleanRule(id = "r-media", profileId = "p-1").copy(
            localTreeUri = MediaStoreSource.IMAGES_AND_VIDEOS.treeUri,
            localLabel = MediaStoreSource.IMAGES_AND_VIDEOS.displayLabel,
            remotePath = "camera",
            mode = SyncMode.UPLOAD_ONLY,
            includeExtensions = listOf("jpg", "mp4"),
            mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
            mediaStoreDedupeByHash = false,
            enabled = true,
        )
        val state = ConfigState(profiles = listOf(profile), rules = listOf(mediaRule))
        val imported = ConfigArchive.importArchive(export(state), passphrase)
        assertEquals(mediaRule, imported.state.rules.single())
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, imported.state.rules.single().mediaStoreSource)
        assertFalse(imported.state.rules.single().mediaStoreDedupeByHash)

        fun forged(rule: FolderRule): ConfigArchiveException = expectError {
            ConfigArchive.importArchive(
                ConfigArchive.sealPayload(
                    ConfigPayload(profiles = listOf(profile), rules = listOf(rule)),
                    passphrase,
                    created,
                    version,
                ),
                passphrase,
            )
        }
        val mismatch = mediaRule.copy(
            localTreeUri = MediaStoreSource.IMAGES.treeUri,
            mediaStoreSource = MediaStoreSource.VIDEOS,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(mismatch).error)
        val sentinelWithoutSource = mediaRule.copy(mediaStoreSource = null)
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(sentinelWithoutSource).error)
        val sourceOnSaf = mediaRule.copy(
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            mediaStoreSource = MediaStoreSource.IMAGES,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(sourceOnSaf).error)
        val unknownSentinel = mediaRule.copy(
            localTreeUri = "mediastore://bogus",
            mediaStoreSource = null,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(unknownSentinel).error)
        val malformedSentinel = mediaRule.copy(
            localTreeUri = "mediastore://images/extra",
            mediaStoreSource = MediaStoreSource.IMAGES,
        )
        assertEquals(ConfigArchiveError.INVALID_CONFIG, forged(malformedSentinel).error)
    }
    @Test
    fun encryptedUnknownSizeFallbackRemoteSizeRecordValidatesAndRoundTrips() {
        val state = fullState().copy(
            syncedFiles = listOf(
                record(relativePath = "vault/secret.txt.enc", direction = "DOWNLOAD").copy(
                    localSize = 5L,
                    remoteSize = 5L,
                    remoteEtag = null,
                    localHash = null,
                ),
            ),
        )
        val archive = export(state)
        val imported = ConfigArchive.importArchive(archive, passphrase)
        assertEquals(stripped(state), imported.state)
        assertTrue(imported.state.syncedFiles.single().remoteSize >= 0L)
        assertEquals(5L, imported.state.syncedFiles.single().remoteSize)
        // Negative remoteSize remains rejected by archive validation.
        expectError {
            export(
                state.copy(
                    syncedFiles = listOf(record().copy(remoteSize = -1L)),
                ),
            )
        }
    }
}
