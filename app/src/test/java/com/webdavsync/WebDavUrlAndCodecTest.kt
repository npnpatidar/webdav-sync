package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.ThemeMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.RetryAfterTracker
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.WebDavClientConfig
import com.webdavsync.sync.WebDavUrl
import com.webdavsync.ui.AppLockController
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.SecurityUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavUrlAndCodecTest {

    // ---- Base URL validation -------------------------------------------------

    @Test
    fun validUrlsAreNormalised() {
        assertEquals(
            "https://cloud.example.com/remote.php/dav/files/me",
            WebDavUrl.validateAndNormalize(" https://cloud.example.com/remote.php/dav/files/me/ ").normalized,
        )
        assertEquals(
            "https://cloud.example.com",
            WebDavUrl.validateAndNormalize("https://cloud.example.com/").normalized,
        )
        // Raw spaces in the path are percent-encoded by HttpUrl.
        assertEquals(
            "https://cloud.example.com/remote.php/dav/files/John%20Doe",
            WebDavUrl.validateAndNormalize("https://cloud.example.com/remote.php/dav/files/John Doe").normalized,
        )
        assertEquals("http://192.168.1.5:8080/dav", WebDavUrl.validateAndNormalize("http://192.168.1.5:8080/dav/").normalized)
    }

    @Test
    fun invalidUrlsAreRejectedWithReasons() {
        assertNotNull(WebDavUrl.validateAndNormalize("").error)
        assertNotNull(WebDavUrl.validateAndNormalize("ftp://host/dav").error)
        assertNotNull(WebDavUrl.validateAndNormalize("https://").error)
        assertNotNull(WebDavUrl.validateAndNormalize("https://host:99999/dav").error)
        assertNotNull(WebDavUrl.validateAndNormalize("not a url").error)
        val userinfo = WebDavUrl.validateAndNormalize("https://user:secret@host/dav")
        assertNull(userinfo.normalized)
        assertTrue(userinfo.error!!.contains("Remove the username/password"))
        val query = WebDavUrl.validateAndNormalize("https://host/dav?foo=1")
        assertTrue(query.error!!.contains("?query"))
        val fragment = WebDavUrl.validateAndNormalize("https://host/dav#frag")
        assertTrue(fragment.error!!.contains("#fragment"))
    }

    // ---- JSON codec / corruption fallback ------------------------------------

    @Test
    fun stateCodecRoundTripsEveryCollection() {
        val profiles = listOf(ServerProfile("p1", "Home", "https://h/dav", "me", "enc"))
        val rules = listOf(
            FolderRule(
                id = "r1", profileId = "p1", name = "Photos", localTreeUri = "content://tree/primary%3ADCIM",
                localLabel = "DCIM", remotePath = "photos", mode = SyncMode.TWO_WAY,
                includeExtensions = listOf("jpg"), excludeExtensions = listOf("tmp"), recursive = true,
                deleteAfterDays = 7, encryptionEnabled = true, encryptedPassphrase = "enc", enabled = true,
            ),
        )
        val settings = AppSettings(scheduleHours = 4, networkMode = NetworkMode.ANY_NETWORK, chargingOnly = true, minBatteryPercent = 20)
        val synced = listOf(SyncedFileRecord("content://doc/1", "r1", "a.jpg", 123L, "UPLOAD", 10, 20, 30, tombstone = true))
        val logs = listOf(
            SyncLogEntry("l1", 1L, "Sync: Photos", "ok", true),
            SyncLogEntry("l2", 2L, "Needs attention: Photos", "conflict", false, LogOutcome.CONFLICTS),
        )
        assertEquals(profiles, StateCodec.decodeProfiles(StateCodec.encodeProfiles(profiles)).value)
        assertEquals(rules, StateCodec.decodeRules(StateCodec.encodeRules(rules)).value)
        assertEquals(settings, StateCodec.decodeSettings(StateCodec.encodeSettings(settings)).value)
        assertEquals(synced, StateCodec.decodeSynced(StateCodec.encodeSynced(synced)).value)
        assertEquals(logs, StateCodec.decodeLogs(StateCodec.encodeLogs(logs)).value)
        assertTrue(StateCodec.decodeSettings(StateCodec.encodeSettings(settings)).ok)
    }

    @Test
    fun syncedRecordLocalHashRoundTripsAndLegacyDefaultsToNull() {
        val record = SyncedFileRecord(
            "content://doc/1", "r1", "a.jpg", 123L, "UPLOAD", 10, 20, 30,
            localHash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        )
        val roundTripped = StateCodec.decodeSynced(StateCodec.encodeSynced(listOf(record)))
        assertTrue(roundTripped.ok)
        assertEquals(record, roundTripped.value.single())
        assertEquals(record.localHash, roundTripped.value.single().localHash)

        val legacy = StateCodec.decodeSynced(
            """[{"localUri":"content://doc/1","ruleId":"r1","relativePath":"a.jpg","syncedAtEpochMs":1,"direction":"UPLOAD"}]""",
        )
        assertTrue(legacy.ok)
        assertNull(legacy.value.single().localHash)
    }

    @Test
    fun syncedRecordIntegrityMismatchRoundTripsAndLegacyDefaultsFalse() {
        val record = SyncedFileRecord(
            "content://doc/1", "r1", "a.jpg", 123L, "UPLOAD", 10, 20, 30,
            integrityMismatch = true,
        )
        val roundTripped = StateCodec.decodeSynced(StateCodec.encodeSynced(listOf(record)))
        assertTrue(roundTripped.ok)
        assertTrue(roundTripped.value.single().integrityMismatch)
        assertEquals(record, roundTripped.value.single())

        val legacy = StateCodec.decodeSynced(
            """[{"localUri":"content://doc/1","ruleId":"r1","relativePath":"a.jpg","syncedAtEpochMs":1,"direction":"UPLOAD"}]""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.single().integrityMismatch)
    }

    @Test
    fun corruptNonBooleanProfilePresetFieldsFailProfileDecode() {
        val fields = listOf(
            "\"allowWeakServerEtags\":\"yes\"",
            "\"allowWeakServerEtags\":1",
            "\"disableDepth0Stat\":\"true\"",
            "\"disableDepth0Stat\":0",
        )
        for (field in fields) {
            val decoded = StateCodec.decodeProfiles(
                """[{"id":"p1","name":"NAS","baseUrl":"https://h/dav","username":"me","encryptedPassword":"enc",$field}]""",
            )
            assertFalse("corrupt profile field should fail decode: $field", decoded.ok)
            assertTrue(decoded.value.isEmpty())
        }
    }

    @Test
    fun legacyLogEntriesWithoutOutcomeDecodeFromSuccessFlag() {
        val legacyJson = """[{"id":"a","timestampEpochMs":1,"title":"t","message":"m","success":true}]"""
        val decoded = StateCodec.decodeLogs(legacyJson)
        assertTrue(decoded.ok)
        assertEquals(LogOutcome.SUCCESS, decoded.value.single().outcome)
        assertEquals("CUSTOM", StateCodec.decodeLogs(
            """[{"id":"a","timestampEpochMs":1,"title":"t","message":"m","success":false,"outcome":"CUSTOM"}]""",
        ).value.single().outcome)
    }

    @Test
    fun corruptJsonFallsBackAndReportsFailure() {
        assertTrue(StateCodec.decodeRules(null).ok)
        assertEquals(emptyList<FolderRule>(), StateCodec.decodeRules(null).value)
        assertTrue(StateCodec.decodeLogs(null).ok)

        val corrupt = StateCodec.decodeRules("{not json!!")
        assertFalse(corrupt.ok)
        assertEquals(emptyList<FolderRule>(), corrupt.value)

        val corruptLogs = StateCodec.decodeLogs("[]garbage")
        assertFalse(corruptLogs.ok)
        assertEquals(emptyList<SyncLogEntry>(), corruptLogs.value)

        val corruptSettings = StateCodec.decodeSettings("{")
        assertFalse(corruptSettings.ok)
        // Whole-blob corruption fails closed for notification privacy.
        assertEquals(AppSettings(hideNotificationContent = true), corruptSettings.value)

        // Unknown keys are tolerated (forward compatibility).
        val unknown = StateCodec.decodeSettings("""{"scheduleHours":6,"futureField":true}""")
        assertTrue(unknown.ok)
        assertEquals(6, unknown.value.scheduleHours)
    }

    @Test
    fun appStateDefaultsAreEmptyAndConsistent() {
        val empty = AppState()
        assertTrue(empty.profiles.isEmpty() && empty.rules.isEmpty() && empty.logs.isEmpty())
        assertTrue(empty.transferDiagnostics.isEmpty() && empty.runMetrics.isEmpty())
        assertTrue(empty.syncListingStates.isEmpty())
        assertTrue(empty.corruptKeys.isEmpty())
        assertFalse(empty.storeReset)
    }

    @Test
    fun syncListingStatesCodecHasLegacyDefaultAndCorruptFailClosed() {
        val empty = AppState()
        assertTrue(empty.syncListingStates.isEmpty())
        val legacy = StateCodec.decodeSyncListingStates(null)
        assertTrue(legacy.ok && legacy.value.isEmpty())
        val emptyObject = StateCodec.decodeSyncListingStates("{}")
        assertTrue(emptyObject.ok && emptyObject.value.isEmpty())
        val corrupt = StateCodec.decodeSyncListingStates("{not json")
        assertFalse(corrupt.ok)
        assertTrue(corrupt.value.isEmpty())
        assertEquals("{}", StateCodec.encodeSyncListingStates(emptyMap()))
    }

    @Test
    fun observabilityCollectionsRoundTripLegacyDefaultsCorruptAndBounds() {
        val diagnostics = listOf(
            TransferDiagnosticEntry(
                timestampEpochMs = 1_700_000_000_000L,
                ruleId = "r1",
                relativePath = "docs/a.txt",
                direction = "DOWNLOAD",
                localBytes = 10L,
                wireBytes = 20L,
                durationMs = 125L,
                attempts = 2,
                retries = 1,
                outcome = "FAILURE",
                errorClass = "CHECKSUM_MISMATCH",
                statusCode = null,
                checksumVerified = false,
                quotaBlocked = false,
                resumeUsed = true,
                ambiguousUpload = false,
                ambiguousRecovery = false,
                encrypted = true,
            ),
        )
        val history = listOf(
            SyncRunMetric(
                timestampEpochMs = 1_700_000_000_000L,
                ruleId = "r1",
                outcome = "SUCCESS",
                durationMs = 500L,
                uploaded = 2,
                downloaded = 1,
                deletedExpired = 1,
                conflicts = 1,
                errors = 0,
                retries = 1,
                quotaBlocked = 2,
                safetyBlocked = false,
                paused = false,
                cancelled = false,
                deferredReason = null,
                bytesUploaded = 100L,
                bytesDownloaded = 50L,
                wireBytesUploaded = 120L,
                wireBytesDownloaded = 60L,
                diagnosticsOmitted = 3,
            ),
        )
        val diagDecoded = StateCodec.decodeTransferDiagnostics(
            StateCodec.encodeTransferDiagnostics(diagnostics),
        )
        assertTrue(diagDecoded.ok)
        assertEquals(diagnostics, diagDecoded.value)
        val historyDecoded = StateCodec.decodeRunMetrics(StateCodec.encodeRunMetrics(history))
        assertTrue(historyDecoded.ok)
        assertEquals(history, historyDecoded.value)

        // Missing/legacy storage defaults to empty ok=true.
        val legacyDiag = StateCodec.decodeTransferDiagnostics(null)
        assertTrue(legacyDiag.ok && legacyDiag.value.isEmpty())
        val legacyHistory = StateCodec.decodeRunMetrics(null)
        assertTrue(legacyHistory.ok && legacyHistory.value.isEmpty())
        assertTrue(StateCodec.decodeTransferDiagnostics("[]").ok)
        assertTrue(StateCodec.decodeRunMetrics("[]").ok)

        // Corrupt JSON fails closed to empty with ok=false.
        val corruptDiag = StateCodec.decodeTransferDiagnostics("{not json")
        assertFalse(corruptDiag.ok)
        assertTrue(corruptDiag.value.isEmpty())
        val corruptHistory = StateCodec.decodeRunMetrics("[broken")
        assertFalse(corruptHistory.ok)
        assertTrue(corruptHistory.value.isEmpty())

        // Unknown fields are tolerated (forward compatibility).
        val forwardDiag = StateCodec.decodeTransferDiagnostics(
            """[{"timestampEpochMs":1,"relativePath":"a","futureField":true}]""",
        )
        assertTrue(forwardDiag.ok)
        assertEquals("a", forwardDiag.value.single().relativePath)
        val forwardHistory = StateCodec.decodeRunMetrics(
            """[{"timestampEpochMs":1,"outcome":"SUCCESS","futureField":1}]""",
        )
        assertTrue(forwardHistory.ok)
        assertEquals("SUCCESS", forwardHistory.value.single().outcome)

        // Decode caps to newest N and normalizes corrupt numeric bounds.
        val manyDiag = (1..SyncMetrics.MAX_DIAGNOSTIC_ENTRIES + 5).map { i ->
            TransferDiagnosticEntry(timestampEpochMs = i.toLong(), relativePath = "f$i")
        }
        val cappedDiag = StateCodec.decodeTransferDiagnostics(
            StateCodec.encodeTransferDiagnostics(manyDiag),
        )
        assertTrue(cappedDiag.ok)
        assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, cappedDiag.value.size)
        assertEquals("f6", cappedDiag.value.first().relativePath)
        val manyHistory = (1..SyncMetrics.MAX_HISTORY_ENTRIES + 5).map { i ->
            SyncRunMetric(timestampEpochMs = i.toLong(), ruleId = "r$i")
        }
        val cappedHistory = StateCodec.decodeRunMetrics(
            StateCodec.encodeRunMetrics(manyHistory),
        )
        assertTrue(cappedHistory.ok)
        assertEquals(SyncMetrics.MAX_HISTORY_ENTRIES, cappedHistory.value.size)
        assertEquals("r6", cappedHistory.value.first().ruleId)

        val normalizedDiag = StateCodec.decodeTransferDiagnostics(
            """[{"timestampEpochMs":-1,"relativePath":"x","localBytes":-5,"wireBytes":-2,"durationMs":-4,"attempts":0,"retries":-3,"direction":"","outcome":"","statusCode":7}]""",
        )
        assertTrue(normalizedDiag.ok)
        val nd = normalizedDiag.value.single()
        assertEquals(0L, nd.timestampEpochMs)
        assertEquals(-1L, nd.localBytes)
        assertEquals(-1L, nd.wireBytes)
        assertEquals(0L, nd.durationMs)
        assertEquals(1, nd.attempts)
        assertEquals(0, nd.retries)
        assertEquals("UPLOAD", nd.direction)
        assertEquals("SUCCESS", nd.outcome)
        assertNull(nd.statusCode)
        val normalizedHistory = StateCodec.decodeRunMetrics(
            """[{"timestampEpochMs":-1,"durationMs":-5,"uploaded":-1,"bytesUploaded":-9,"outcome":""}]""",
        )
        assertTrue(normalizedHistory.ok)
        val nh = normalizedHistory.value.single()
        assertEquals(0L, nh.timestampEpochMs)
        assertEquals(0L, nh.durationMs)
        assertEquals(0, nh.uploaded)
        assertEquals(0L, nh.bytesUploaded)
        assertEquals("SUCCESS", nh.outcome)
    }

    @Test
    fun legacyUrlsEmbedCredentialsDetectedAndStripped() {
        val info = WebDavUrl.legacyUserInfo("https://alice:s3cret@cloud.example.com/remote.php/dav/files/alice")
        assertEquals("alice", info?.username)
        assertEquals("s3cret", info?.password)
        assertEquals(
            "https://cloud.example.com/remote.php/dav/files/alice",
            WebDavUrl.stripCredentials("https://alice:s3cret@cloud.example.com/remote.php/dav/files/alice/"),
        )
        // Nothing to migrate for clean URLs or unparsable strings.
        assertNull(WebDavUrl.legacyUserInfo("https://cloud.example.com/dav"))
        assertNull(WebDavUrl.stripCredentials("https://cloud.example.com/dav"))
        assertNull(WebDavUrl.legacyUserInfo("not a url"))
        assertNull(WebDavUrl.stripCredentials("not a url"))
    }

    @Test
    fun newRuleSettingsAndConflictFieldsRoundTripWithLegacyDefaults() {
        val rules = listOf(
            FolderRule(
                id = "r1", profileId = "p1", name = "Hidden", localTreeUri = "content://tree/x",
                localLabel = "X", remotePath = "sync", encryptionEnabled = true,
                encryptFilenames = true, padEncryptedSizes = true, encryptFolderNames = true,
                includeHidden = true, encryptedPassphrase = "enc",
                perFolderConditions = true, scheduleHours = 6, networkMode = NetworkMode.ANY_NETWORK,
                allowedWifiNames = listOf("HomeNet"), syncOnRoaming = true, chargingOnly = true,
                minBatteryPercent = 30, notifySuccess = false, notifyChanges = true, notifyErrors = false,
                trashRetentionDays = 7,
            ),
        )
        val decodedRules = StateCodec.decodeRules(StateCodec.encodeRules(rules))
        assertTrue(decodedRules.ok)
        assertEquals(rules, decodedRules.value)
        assertEquals(7, decodedRules.value.single().trashRetentionDays)
        assertTrue(decodedRules.value.single().padEncryptedSizes)
        assertTrue(decodedRules.value.single().encryptFolderNames)
        // Old rule JSON without trashRetentionDays (or the later padding/folder-name
        // flags) keeps safe defaults: 30 days trash, no padding, visible folders.
        val legacyRules = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacyRules.ok)
        assertEquals(30, legacyRules.value.single().trashRetentionDays)
        assertFalse(legacyRules.value.single().padEncryptedSizes)
        assertFalse(legacyRules.value.single().encryptFolderNames)
        assertFalse(legacyRules.value.single().encryptFilenames)
        // 0 (keep trash forever) round-trips explicitly.
        val forever = rules.single().copy(trashRetentionDays = 0)
        assertEquals(forever, StateCodec.decodeRules(StateCodec.encodeRules(listOf(forever))).value.single())

        val settings = AppSettings(themeMode = ThemeMode.DARK)
        assertEquals(settings, StateCodec.decodeSettings(StateCodec.encodeSettings(settings)).value)
        // Old settings JSON without themeMode keeps the system default.
        val legacySettings = StateCodec.decodeSettings("""{"scheduleHours":4,"networkMode":"ANY_NETWORK","chargingOnly":false,"minBatteryPercent":20}""")
        assertTrue(legacySettings.ok)
        assertEquals(ThemeMode.SYSTEM, legacySettings.value.themeMode)
        assertEquals(4, legacySettings.value.scheduleHours)

        val logs = listOf(
            SyncLogEntry(
                "c1", 1L, "Needs attention: X", "conflict", false, LogOutcome.CONFLICTS, "r1",
                conflicts = listOf(ConflictInfo("a.txt", 3, 10)),
            ),
        )
        assertEquals(logs, StateCodec.decodeLogs(StateCodec.encodeLogs(logs)).value)
        // Old log JSON without conflicts/defaults decodes with empty list.
        val legacyLog = StateCodec.decodeLogs("""[{"id":"a","timestampEpochMs":1,"title":"t","message":"m","success":true,"outcome":"SUCCESS","ruleId":"r1"}]""")
        assertTrue(legacyLog.ok)
        assertTrue(legacyLog.value.single().conflicts.isEmpty())
    }

    @Test
    fun verifyContentsDefaultsToFalseForLegacyRulesAndRoundTripsTrueWithoutChangingIdentity() {
        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.single().verifyContents)

        val enabled = legacy.value.single().copy(verifyContents = true)
        val roundTripped = StateCodec.decodeRules(StateCodec.encodeRules(listOf(enabled)))
        assertTrue(roundTripped.ok)
        assertTrue(roundTripped.value.single().verifyContents)
        assertEquals(enabled, roundTripped.value.single())
        // Detection-only flag: toggling must not invalidate synced records.
        assertTrue(RuleIdentity.sameIdentity(legacy.value.single(), enabled))
    }

    @Test
    fun allowWeakServerEtagsDefaultsFalseRoundTripsTrueAndKeepsIdentity() {
        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.single().allowWeakServerEtags)

        val enabled = legacy.value.single().copy(allowWeakServerEtags = true)
        val roundTripped = StateCodec.decodeRules(StateCodec.encodeRules(listOf(enabled)))
        assertTrue(roundTripped.ok)
        assertTrue(roundTripped.value.single().allowWeakServerEtags)
        assertEquals(enabled, roundTripped.value.single())
        // Compatibility-only flag: toggling must not invalidate synced records.
        assertTrue(RuleIdentity.sameIdentity(legacy.value.single(), enabled))
    }

    @Test
    fun tlsFingerprintHashAndProfileAuthFieldsRoundTrip() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            TlsCertificates.sha256Hex("abc".toByteArray()),
        )
        val profiles = listOf(
            ServerProfile(
                "p1", "NAS", "https://nas.local/dav", "me", "enc",
                auth = WebDavAuth.DIGEST,
                pinnedCertSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
        )
        val decoded = StateCodec.decodeProfiles(StateCodec.encodeProfiles(profiles))
        assertTrue(decoded.ok)
        assertEquals(profiles, decoded.value)
    }

    @Test
    fun profileCompatibilityPresetFieldsRoundTripAndLegacyDefaults() {
        val profiles = listOf(
            ServerProfile(
                "p1", "NAS", "https://nas.local/dav", "me", "enc",
                allowWeakServerEtags = true,
                disableDepth0Stat = true,
            ),
        )
        val decoded = StateCodec.decodeProfiles(StateCodec.encodeProfiles(profiles))
        assertTrue(decoded.ok)
        assertEquals(profiles, decoded.value)
        assertTrue(decoded.value.single().allowWeakServerEtags)
        assertTrue(decoded.value.single().disableDepth0Stat)
        val legacy = StateCodec.decodeProfiles(
            """[{"id":"p2","name":"Old","baseUrl":"https://h/dav","username":"me","encryptedPassword":"enc"}]""",
        )
        assertTrue(legacy.ok)
        val old = legacy.value.single()
        assertFalse(old.allowWeakServerEtags)
        assertFalse(old.disableDepth0Stat)
    }
    @Test
    fun profileTransportControlsRoundTripAndLegacyDefaults() {
        val legacy = StateCodec.decodeProfiles(
            """[{"id":"p1","name":"Old","baseUrl":"https://h/dav","username":"me","encryptedPassword":"enc"}]""",
        )
        assertTrue(legacy.ok)
        val decodedLegacy = legacy.value.single()
        assertEquals(15, decodedLegacy.connectTimeoutSeconds)
        assertEquals(120, decodedLegacy.readTimeoutSeconds)
        assertEquals(120, decodedLegacy.writeTimeoutSeconds)
        assertEquals(2, decodedLegacy.maxRequestAttempts)
        assertFalse(decodedLegacy.expectContinue)
        assertTrue(decodedLegacy.http2Enabled)
        assertFalse(decodedLegacy.requireHttps)

        val tuned = ServerProfile(
            "p1", "NAS", "https://nas.local/dav", "me", "enc",
            connectTimeoutSeconds = 30,
            readTimeoutSeconds = 300,
            writeTimeoutSeconds = 240,
            maxRequestAttempts = 5,
            expectContinue = true,
            http2Enabled = false,
            requireHttps = true,
        )
        val roundTripped = StateCodec.decodeProfiles(StateCodec.encodeProfiles(listOf(tuned)))
        assertTrue(roundTripped.ok)
        assertEquals(tuned, roundTripped.value.single())
        assertEquals(30, roundTripped.value.single().connectTimeoutSeconds)
        assertEquals(300, roundTripped.value.single().readTimeoutSeconds)
        assertEquals(240, roundTripped.value.single().writeTimeoutSeconds)
        assertEquals(5, roundTripped.value.single().maxRequestAttempts)
        assertTrue(roundTripped.value.single().expectContinue)
        assertFalse(roundTripped.value.single().http2Enabled)
        assertTrue(roundTripped.value.single().requireHttps)
    }

    @Test
    fun profileTlsProxyAndCapabilityFieldsRoundTripAndLegacyDefaults() {
        val legacy = StateCodec.decodeProfiles(
            """[{"id":"p1","name":"Old","baseUrl":"https://h/dav","username":"me","encryptedPassword":"enc"}]""",
        )
        assertTrue(legacy.ok)
        val decodedLegacy = legacy.value.single()
        assertNull(decodedLegacy.customCaPem)
        assertNull(decodedLegacy.encryptedClientP12)
        assertNull(decodedLegacy.encryptedClientCertPassword)
        assertNull(decodedLegacy.proxyType)
        assertNull(decodedLegacy.proxyHost)
        assertNull(decodedLegacy.proxyPort)
        assertNull(decodedLegacy.proxyUsername)
        assertNull(decodedLegacy.encryptedProxyPassword)
        assertNull(decodedLegacy.lastCapabilities)
        assertNull(decodedLegacy.lastCapabilitiesAtEpochMs)

        val report = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("OPTIONS", "PROPFIND", "PUT"),
            serverHeader = "TestServer",
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
            syncCollectionSupported = true,
            lockSupported = true,
            copySupported = true,
            moveSupported = true,
            mkcolSupported = true,
            deleteSupported = true,
            putSupported = true,
            quotaSupported = true,
            quotaAvailableBytes = 1234L,
            quotaUsedBytes = 5678L,
            supportedReports = setOf("sync-collection"),
            notes = listOf("note"),
            errors = listOf("error"),
        )
        val tuned = ServerProfile(
            "p1", "NAS", "https://nas.local/dav", "me", "enc",
            customCaPem = "-----BEGIN CERTIFICATE-----\nCA\n-----END CERTIFICATE-----",
            encryptedClientP12 = "enc-p12",
            encryptedClientCertPassword = "enc-cert-password",
            proxyType = "HTTP",
            proxyHost = "proxy.local",
            proxyPort = 8080,
            proxyUsername = "puser",
            encryptedProxyPassword = "enc-proxy-password",
            lastCapabilities = report,
            lastCapabilitiesAtEpochMs = 1_700_000_000_000L,
        )
        val roundTripped = StateCodec.decodeProfiles(StateCodec.encodeProfiles(listOf(tuned)))
        assertTrue(roundTripped.ok)
        assertEquals(tuned, roundTripped.value.single())
        assertEquals(report, roundTripped.value.single().lastCapabilities)
        assertEquals(EtagStrength.WEAK, roundTripped.value.single().lastCapabilities!!.etagStrength)
        // New profile fields must not affect account-overlap identity.
        assertTrue(
            RuleOverlap.sameProfileAccount(
                tuned,
                tuned.copy(
                    customCaPem = null,
                    proxyType = null,
                    proxyHost = null,
                    proxyPort = null,
                    lastCapabilities = null,
                    lastCapabilitiesAtEpochMs = null,
                ),
            ),
        )
    }

    @Test
    fun legacyRetryCountDecodesIntoMaxRequestAttemptsAndEncodesOnlyNewField() {
        val legacy = StateCodec.decodeProfiles(
            """[
                {"id":"p0","name":"Zero","baseUrl":"https://h/dav","username":"me","encryptedPassword":"e","retryCount":0},
                {"id":"p1","name":"One","baseUrl":"https://h/dav","username":"me","encryptedPassword":"e","retryCount":1},
                {"id":"p5","name":"Five","baseUrl":"https://h/dav","username":"me","encryptedPassword":"e","retryCount":5},
                {"id":"pnew","name":"NewWins","baseUrl":"https://h/dav","username":"me","encryptedPassword":"e","retryCount":9,"maxRequestAttempts":3}
            ]""",
        )
        assertTrue(legacy.ok)
        assertEquals(listOf(1, 1, 5, 3), legacy.value.map { it.maxRequestAttempts })
        val encoded = StateCodec.encodeProfiles(legacy.value)
        assertFalse(encoded.contains("retryCount"))
        assertEquals(legacy.value, StateCodec.decodeProfiles(encoded).value)

        // Released v0.6.0 profiles have neither field -> default 2 attempts.
        val v060 = StateCodec.decodeProfiles(
            """[{"id":"old","name":"V06","baseUrl":"https://h/dav","username":"me","encryptedPassword":"e"}]""",
        )
        assertTrue(v060.ok)
        assertEquals(2, v060.value.single().maxRequestAttempts)
    }

    @Test
    fun baseUrlUnicodeAndEdgeEncodingNormalisesOnce() {
        val unicode = WebDavUrl.validateAndNormalize("https://host/dav/José/")
        assertEquals("https://host/dav/Jos%C3%A9", unicode.normalized)
        val emoji = WebDavUrl.validateAndNormalize("https://host/dav/😀 folder")
        assertEquals("https://host/dav/%F0%9F%98%80%20folder", emoji.normalized)
        // Encoded input is not double-encoded.
        val encoded = WebDavUrl.validateAndNormalize("https://host/dav/Jos%C3%A9")
        assertEquals("https://host/dav/Jos%C3%A9", encoded.normalized)
    }

    @Test
    fun advancedFilterFieldsRoundTripAndLegacyRulesKeepDefaults() {
        val rule = FolderRule(
            id = "r1", profileId = "p1", name = "Filtered",
            localTreeUri = "content://tree/x", localLabel = "X", remotePath = "sync",
            includePatterns = listOf("docs/**", "keep*.txt"),
            excludePatterns = listOf("**/*.tmp", "docs/private/**"),
            includeRegex = ".*\\.txt",
            excludeRegex = ".*\\.bak",
            minFileSizeBytes = 10,
            maxFileSizeBytes = 1_000,
            modifiedAfterEpochMs = 1_000_000,
            modifiedBeforeEpochMs = 2_000_000,
        )
        val decoded = StateCodec.decodeRules(StateCodec.encodeRules(listOf(rule)))
        assertTrue(decoded.ok)
        assertEquals(listOf(rule), decoded.value)
        assertEquals(rule.includePatterns, decoded.value.single().includePatterns)
        assertEquals(rule.excludePatterns, decoded.value.single().excludePatterns)
        assertEquals(rule.includeRegex, decoded.value.single().includeRegex)
        assertEquals(rule.excludeRegex, decoded.value.single().excludeRegex)
        assertEquals(rule.minFileSizeBytes, decoded.value.single().minFileSizeBytes)
        assertEquals(rule.maxFileSizeBytes, decoded.value.single().maxFileSizeBytes)
        assertEquals(rule.modifiedAfterEpochMs, decoded.value.single().modifiedAfterEpochMs)
        assertEquals(rule.modifiedBeforeEpochMs, decoded.value.single().modifiedBeforeEpochMs)

        // Legacy rule JSON without the new fields decodes to safe defaults.
        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        val old = legacy.value.single()
        assertEquals(emptyList<String>(), old.includePatterns)
        assertEquals(emptyList<String>(), old.excludePatterns)
        assertNull(old.includeRegex)
        assertNull(old.excludeRegex)
        assertNull(old.minFileSizeBytes)
        assertNull(old.maxFileSizeBytes)
        assertNull(old.modifiedAfterEpochMs)
        assertNull(old.modifiedBeforeEpochMs)
        assertEquals(rule.copy(
            includePatterns = emptyList(), excludePatterns = emptyList(),
            includeRegex = null, excludeRegex = null,
            minFileSizeBytes = null, maxFileSizeBytes = null,
            modifiedAfterEpochMs = null, modifiedBeforeEpochMs = null,
            enabled = old.enabled,
        ).copy(id = old.id, name = old.name), old)
    }

    @Test
    fun scheduleSpecPriorityAndExpandedConditionsRoundTripWithLegacyDefaults() {
        val spec = ScheduleSpec(
            intervalMinutes = 30,
            weekdays = setOf(1, 2, 3, 4, 5),
            windows = listOf(TimeWindow(9 * 60, 17 * 60), TimeWindow(20 * 60, 22 * 60)),
            cron = null,
            skipIfRecentMinutes = 60,
        )
        val cronSpec = ScheduleSpec(cron = "*/15 9-17 * * 1-5", windows = listOf(TimeWindow(9 * 60, 18 * 60)))
        val rule = FolderRule(
            id = "r1", profileId = "p1", name = "Scheduled",
            localTreeUri = "content://tree/x", localLabel = "X", remotePath = "sync",
            perFolderConditions = true,
            scheduleSpec = spec,
            priority = 7,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 500,
        )
        val decodedRule = StateCodec.decodeRules(StateCodec.encodeRules(listOf(rule)))
        assertTrue(decodedRule.ok)
        assertEquals(rule, decodedRule.value.single())
        assertEquals(spec, decodedRule.value.single().scheduleSpec)
        assertEquals(7, decodedRule.value.single().priority)

        val cronRule = rule.copy(scheduleSpec = cronSpec, priority = -10)
        val decodedCron = StateCodec.decodeRules(StateCodec.encodeRules(listOf(cronRule)))
        assertTrue(decodedCron.ok)
        assertEquals(cronRule, decodedCron.value.single())
        assertEquals(cronSpec, decodedCron.value.single().scheduleSpec)

        val settings = AppSettings(
            scheduleSpec = spec,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 750,
        )
        val decodedSettings = StateCodec.decodeSettings(StateCodec.encodeSettings(settings))
        assertTrue(decodedSettings.ok)
        assertEquals(settings, decodedSettings.value)
        assertEquals(spec, decodedSettings.value.scheduleSpec)

        // Legacy JSON without the new fields keeps safe defaults.
        val legacyRule = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacyRule.ok)
        val oldRule = legacyRule.value.single()
        assertNull(oldRule.scheduleSpec)
        assertEquals(0, oldRule.priority)
        assertTrue(oldRule.allowEthernet)
        assertTrue(oldRule.allowUsb)
        assertTrue(oldRule.allowVpn)
        assertFalse(oldRule.pauseInPowerSave)
        assertFalse(oldRule.pauseOnThermalStress)
        assertEquals(0, oldRule.minNetworkSpeedKbps)

        val legacySettings = StateCodec.decodeSettings(
            """{"scheduleHours":4,"networkMode":"ANY_NETWORK","chargingOnly":false,"minBatteryPercent":20}""",
        )
        assertTrue(legacySettings.ok)
        val oldSettings = legacySettings.value
        assertNull(oldSettings.scheduleSpec)
        assertTrue(oldSettings.allowEthernet)
        assertTrue(oldSettings.allowUsb)
        assertTrue(oldSettings.allowVpn)
        assertFalse(oldSettings.pauseInPowerSave)
        assertFalse(oldSettings.pauseOnThermalStress)
        assertEquals(0, oldSettings.minNetworkSpeedKbps)
        assertTrue(RuleIdentity.sameIdentity(rule, rule.copy(
            scheduleSpec = null,
            priority = 0,
            allowEthernet = true,
            allowUsb = true,
            allowVpn = true,
            pauseInPowerSave = false,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 0,
        )))
    }

    @Test
    fun formPreservationKeepsNewSettingsAndRuleFieldsOnSave() {
        val spec = ScheduleSpec(
            intervalMinutes = 1440,
            weekdays = setOf(1, 3),
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
            cron = null,
            skipIfRecentMinutes = 30,
        )
        val existingSettings = AppSettings(
            scheduleHours = 4,
            networkMode = NetworkMode.WIFI_ONLY,
            chargingOnly = false,
            minBatteryPercent = 20,
            themeMode = ThemeMode.DARK,
            scheduleSpec = spec,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 750,
        )
        val savedSettings = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 12,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
            minBatteryPercent = 40,
            themeMode = ThemeMode.LIGHT,
        )
        // UI-edited legacy fields change; new flexible/condition fields survive.
        assertEquals(12, savedSettings.scheduleHours)
        assertEquals(NetworkMode.ANY_NETWORK, savedSettings.networkMode)
        assertTrue(savedSettings.chargingOnly)
        assertEquals(40, savedSettings.minBatteryPercent)
        assertEquals(ThemeMode.LIGHT, savedSettings.themeMode)
        assertEquals(spec, savedSettings.scheduleSpec)
        assertFalse(savedSettings.allowEthernet)
        assertFalse(savedSettings.allowUsb)
        assertFalse(savedSettings.allowVpn)
        assertTrue(savedSettings.pauseInPowerSave)
        assertTrue(savedSettings.pauseOnThermalStress)
        assertEquals(750, savedSettings.minNetworkSpeedKbps)

        val existingRule = FolderRule(
            id = "r1", profileId = "p1", name = "Old", localTreeUri = "content://tree/x",
            localLabel = "X", remotePath = "sync",
            scheduleSpec = spec,
            priority = 7,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 500,
        )
        val editedCandidate = existingRule.copy(
            name = "New",
            scheduleHours = 6,
            scheduleSpec = null,
            priority = 0,
            allowEthernet = true,
            allowUsb = true,
            allowVpn = true,
            pauseInPowerSave = false,
            pauseOnThermalStress = false,
            minNetworkSpeedKbps = 0,
        )
        val savedRule = FormPreservation.preserveRuleSchedulingFields(editedCandidate, existingRule)
        assertEquals("New", savedRule.name)
        assertEquals(6, savedRule.scheduleHours)
        assertEquals(spec, savedRule.scheduleSpec)
        assertEquals(7, savedRule.priority)
        assertFalse(savedRule.allowEthernet)
        assertFalse(savedRule.allowUsb)
        assertFalse(savedRule.allowVpn)
        assertTrue(savedRule.pauseInPowerSave)
        assertTrue(savedRule.pauseOnThermalStress)
        assertEquals(500, savedRule.minNetworkSpeedKbps)
        // New rule (no existing) keeps its candidate defaults.
        assertEquals(editedCandidate, FormPreservation.preserveRuleSchedulingFields(editedCandidate, null))
    }

    @Test
    fun securitySettingsRoundTripWithLegacyDefaultsAndSafeCorruptNormalization() {
        val settings = AppSettings(
            scheduleHours = 4,
            themeMode = ThemeMode.DARK,
            appLockEnabled = true,
            appLockTimeoutSeconds = 15,
            appLockOnScreenOff = true,
            logRedactionLevel = "STRICT",
        )
        val roundTripped = StateCodec.decodeSettings(StateCodec.encodeSettings(settings))
        assertTrue(roundTripped.ok)
        assertEquals(settings, roundTripped.value)
        assertEquals(15, roundTripped.value.appLockTimeoutSeconds)
        assertTrue(roundTripped.value.appLockEnabled)
        assertTrue(roundTripped.value.appLockOnScreenOff)
        assertEquals("STRICT", roundTripped.value.logRedactionLevel)

        // Legacy settings JSON without the Phase 3c fields keeps safe defaults.
        val legacy = StateCodec.decodeSettings(
            """{"scheduleHours":4,"networkMode":"ANY_NETWORK","chargingOnly":false,"minBatteryPercent":20}""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.appLockEnabled)
        assertEquals(60, legacy.value.appLockTimeoutSeconds)
        assertFalse(legacy.value.appLockOnScreenOff)
        assertEquals("NONE", legacy.value.logRedactionLevel)

        // Unknown/non-string redaction levels normalize fail-closed to PATHS
        // without failing the whole settings blob or losing other fields.
        val unknownLevel = StateCodec.decodeSettings(
            """{"scheduleHours":6,"logRedactionLevel":"BOGUS","themeMode":"DARK"}""",
        )
        assertTrue(unknownLevel.ok)
        assertEquals(6, unknownLevel.value.scheduleHours)
        assertEquals(ThemeMode.DARK, unknownLevel.value.themeMode)
        assertEquals("PATHS", unknownLevel.value.logRedactionLevel)
        val nonStringLevel = StateCodec.decodeSettings(
            """{"scheduleHours":3,"logRedactionLevel":42}""",
        )
        assertTrue(nonStringLevel.ok)
        assertEquals(3, nonStringLevel.value.scheduleHours)
        assertEquals("PATHS", nonStringLevel.value.logRedactionLevel)
        val lowerCaseLevel = StateCodec.decodeSettings(
            """{"logRedactionLevel":" strict "}""",
        )
        assertTrue(lowerCaseLevel.ok)
        assertEquals("STRICT", lowerCaseLevel.value.logRedactionLevel)

        // Corrupt non-boolean/non-number app-lock fields do not silently
        // disable the lock: enabled fails closed (true) with a valid timeout.
        val corruptFlags = StateCodec.decodeSettings(
            """{"appLockEnabled":"yes","appLockTimeoutSeconds":"soon","appLockOnScreenOff":"maybe"}""",
        )
        assertTrue(corruptFlags.ok)
        assertTrue(corruptFlags.value.appLockEnabled)
        assertEquals(60, corruptFlags.value.appLockTimeoutSeconds)
        assertFalse(corruptFlags.value.appLockOnScreenOff)

        // Out-of-range/non-allowed persisted timeouts normalize to the safe
        // default 60 on decode so corrupt/legacy values cannot cause an
        // unrecoverable fail-closed lockout; programmatic invalid values still
        // fail closed in AppLockPolicy (see AppLockUiTest).
        val invalidTimeout = StateCodec.decodeSettings(
            """{"appLockEnabled":true,"appLockTimeoutSeconds":45}""",
        )
        assertTrue(invalidTimeout.ok)
        assertEquals(60, invalidTimeout.value.appLockTimeoutSeconds)
        assertTrue(SecurityUi.toAppLockSettings(invalidTimeout.value).isValid())
        val coldLocked = AppLockController.fromAppSettings(invalidTimeout.value)
        assertTrue(coldLocked.requiresUnlock(0L))
        val unlocked = coldLocked.onAuthResult(true, 1000L)
        assertFalse(unlocked.requiresUnlock(1000L))
        for ((rawTimeout, expected) in listOf(
            "-1" to 60,
            "45" to 60,
            "90" to 60,
            "2147483648" to 60,
            "999999999999999999999999999999" to 60,
            "0" to 0,
            "15" to 15,
            "300" to 300,
        )) {
            val decoded = StateCodec.decodeSettings(
                """{"scheduleHours":5,"appLockEnabled":true,"appLockOnScreenOff":true,"appLockTimeoutSeconds":$rawTimeout}""",
            )
            assertTrue("$rawTimeout should decode", decoded.ok)
            assertEquals("timeout $rawTimeout", expected, decoded.value.appLockTimeoutSeconds)
            assertEquals(5, decoded.value.scheduleHours)
            assertTrue(decoded.value.appLockEnabled)
            assertTrue(decoded.value.appLockOnScreenOff)
        }
        // Programmatic invalid values still fail closed in the pure policy.
        val programmaticInvalid = SecurityUi.toAppLockSettings(
            AppSettings(appLockEnabled = true, appLockTimeoutSeconds = 45),
        )
        assertFalse(programmaticInvalid.isValid())
        assertTrue(
            AppLockController(
                settings = programmaticInvalid,
                state = com.webdavsync.sync.AppLockPolicy.initial(programmaticInvalid),
            ).requiresUnlock(0L),
        )

        // Still corrupt JSON falls back to defaults with ok=false, keeping
        // notification content hidden as a privacy fail-closed default.
        val corrupt = StateCodec.decodeSettings("{not json")
        assertFalse(corrupt.ok)
        assertEquals(AppSettings(hideNotificationContent = true), corrupt.value)
    }

    @Test
    fun formPreservationKeepsSecurityAndPrivacySettingsOnSave() {
        val existing = AppSettings(
            scheduleHours = 4,
            themeMode = ThemeMode.DARK,
            allowEthernet = false,
            minNetworkSpeedKbps = 250,
            appLockEnabled = true,
            appLockTimeoutSeconds = 30,
            appLockOnScreenOff = true,
            logRedactionLevel = "STRICT",
        )
        // Legacy callers that omit the new fields preserve stored values.
        val preserved = FormPreservation.preserveSettings(
            existing = existing,
            scheduleHours = 6,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
            minBatteryPercent = 10,
            themeMode = ThemeMode.LIGHT,
        )
        assertEquals(6, preserved.scheduleHours)
        assertEquals(ThemeMode.LIGHT, preserved.themeMode)
        assertTrue(preserved.appLockEnabled)
        assertEquals(30, preserved.appLockTimeoutSeconds)
        assertTrue(preserved.appLockOnScreenOff)
        assertEquals("STRICT", preserved.logRedactionLevel)
        assertFalse(preserved.allowEthernet)
        assertEquals(250, preserved.minNetworkSpeedKbps)

        // Explicit edits update all security/privacy fields.
        val edited = FormPreservation.preserveSettings(
            existing = existing,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = ThemeMode.DARK,
            appLockEnabled = false,
            appLockTimeoutSeconds = 120,
            appLockOnScreenOff = false,
            logRedactionLevel = "PATHS",
        )
        assertFalse(edited.appLockEnabled)
        assertEquals(120, edited.appLockTimeoutSeconds)
        assertFalse(edited.appLockOnScreenOff)
        assertEquals("PATHS", edited.logRedactionLevel)

        val canonical = FormPreservation.settingsFormState(edited)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, edited))
        val dirtyLock = canonical.copy(appLockEnabled = true)
        assertTrue(FormPreservation.isSettingsFormDirty(dirtyLock, edited))
        assertTrue(FormPreservation.isSettingsFormDirty(
            canonical.copy(appLockTimeoutSeconds = 60),
            edited,
        ))
        assertTrue(FormPreservation.isSettingsFormDirty(
            canonical.copy(appLockOnScreenOff = true),
            edited,
        ))
        assertTrue(FormPreservation.isSettingsFormDirty(
            canonical.copy(logRedactionLevel = "STRICT"),
            edited,
        ))
        // Canonical form state normalizes stored legacy/mixed-case level names.
        val normalized = FormPreservation.settingsFormState(
            edited.copy(logRedactionLevel = "strict"),
        )
        assertEquals("STRICT", normalized.logRedactionLevel)
    }

    @Test
    fun hideNotificationContentRoundTripsLegacyAndCorruptValues() {
        val on = AppSettings(hideNotificationContent = true)
        val encodedOn = StateCodec.encodeSettings(on)
        assertTrue(encodedOn.contains("hideNotificationContent"))
        val decodedOn = StateCodec.decodeSettings(encodedOn)
        assertTrue(decodedOn.ok)
        assertTrue(decodedOn.value.hideNotificationContent)

        val off = AppSettings(hideNotificationContent = false)
        val decodedOff = StateCodec.decodeSettings(StateCodec.encodeSettings(off))
        assertTrue(decodedOff.ok)
        assertFalse(decodedOff.value.hideNotificationContent)

        // Legacy settings JSON without the Phase 4a field keeps the safe default.
        val legacy = StateCodec.decodeSettings(
            """{"scheduleHours":4,"networkMode":"WIFI_ONLY","logRedactionLevel":"NONE"}""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.hideNotificationContent)
        assertEquals(4, legacy.value.scheduleHours)

        // Corrupt non-boolean persisted values fail closed to hidden content
        // without dropping the rest of the settings blob.
        val corruptString = StateCodec.decodeSettings(
            """{"scheduleHours":6,"hideNotificationContent":"true"}""",
        )
        assertTrue(corruptString.ok)
        assertTrue(corruptString.value.hideNotificationContent)
        assertEquals(6, corruptString.value.scheduleHours)

        val corruptNumber = StateCodec.decodeSettings(
            """{"hideNotificationContent":1,"themeMode":"DARK"}""",
        )
        assertTrue(corruptNumber.ok)
        assertTrue(corruptNumber.value.hideNotificationContent)
        assertEquals(ThemeMode.DARK, corruptNumber.value.themeMode)

        val corruptStringFalse = StateCodec.decodeSettings(
            """{"hideNotificationContent":"false"}""",
        )
        assertTrue(corruptStringFalse.ok)
        assertTrue(corruptStringFalse.value.hideNotificationContent)

        val corruptJson = StateCodec.decodeSettings("{not json")
        assertFalse(corruptJson.ok)
        // A corrupt whole settings blob is privacy-fail-closed (hide content);
        // only missing legacy fields/settings keep the visible default false.
        assertTrue(corruptJson.value.hideNotificationContent)
        val missingRaw = StateCodec.decodeSettings(null)
        assertTrue(missingRaw.ok)
        assertFalse(missingRaw.value.hideNotificationContent)
    }

    @Test
    fun clientConfigCarriesGlobalBackoffCapWithCompatibleDefault() {
        val defaults = WebDavClientConfig(
            baseUrl = "https://nas.example.com/dav",
            username = "alice",
            password = "secret",
        )
        assertEquals(
            RetryAfterTracker.DEFAULT_MAX_BACKOFF_SECONDS,
            defaults.globalBackoffMaxSeconds,
        )
        assertEquals(0L, defaults.copy(globalBackoffMaxSeconds = 0L).globalBackoffMaxSeconds)
        assertEquals(5L, defaults.copy(globalBackoffMaxSeconds = 5L).globalBackoffMaxSeconds)
        assertNotNull(defaults.create())

        val profile = ServerProfile(
            id = "p1",
            name = "NAS",
            baseUrl = "https://nas.example.com/dav",
            username = "alice",
            encryptedPassword = "enc",
        )
        assertEquals(
            RetryAfterTracker.DEFAULT_MAX_BACKOFF_SECONDS,
            WebDavClientConfig.fromProfile(profile, "pw").globalBackoffMaxSeconds,
        )
    }
    @Test
    fun mediaStoreSourceAndDedupeRoundTripWithSafeLegacyDefaults() {
        val mediaRule = FolderRule(
            id = "r-media", profileId = "p1", name = "Camera backup",
            localTreeUri = MediaStoreSource.IMAGES_AND_VIDEOS.treeUri,
            localLabel = MediaStoreSource.IMAGES_AND_VIDEOS.displayLabel,
            remotePath = "camera", mode = SyncMode.UPLOAD_ONLY,
            includeExtensions = listOf("jpg", "mp4"),
            mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
            mediaStoreDedupeByHash = false,
        )
        val decoded = StateCodec.decodeRules(StateCodec.encodeRules(listOf(mediaRule)))
        assertTrue(decoded.ok)
        assertEquals(mediaRule, decoded.value.single())
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, decoded.value.single().mediaStoreSource)
        assertFalse(decoded.value.single().mediaStoreDedupeByHash)

        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        assertNull(legacy.value.single().mediaStoreSource)
        assertTrue(legacy.value.single().mediaStoreDedupeByHash)
    }

    @Test
    fun corruptMediaStoreFieldsAreNormalizedWithoutFailingTheRuleList() {
        val decoded = StateCodec.decodeRules(
            """[
              {"id":"r1","profileId":"p1","name":"Bad source","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"a","mediaStoreSource":"BOGUS","mediaStoreDedupeByHash":"yes"},
              {"id":"r2","profileId":"p1","name":"SAF wins","localTreeUri":"content://tree/y","localLabel":"Y","remotePath":"b","mediaStoreSource":"IMAGES"},
              {"id":"r3","profileId":"p1","name":"Source wins","localTreeUri":"mediastore://images","localLabel":"Z","remotePath":"c","mediaStoreSource":"VIDEOS"},
              {"id":"r4","profileId":"p1","name":"Legacy sentinel","localTreeUri":"mediaSTORE://images-videos/","localLabel":"L","remotePath":"d"}
            ]""",
        )
        assertTrue(decoded.ok)
        assertEquals(4, decoded.value.size)
        val bad = decoded.value[0]
        assertNull(bad.mediaStoreSource)
        assertTrue(bad.mediaStoreDedupeByHash)
        assertEquals("content://tree/x", bad.localTreeUri)

        val safWins = decoded.value[1]
        assertNull(safWins.mediaStoreSource)
        assertEquals("content://tree/y", safWins.localTreeUri)

        val sourceWins = decoded.value[2]
        assertEquals(MediaStoreSource.VIDEOS, sourceWins.mediaStoreSource)
        assertEquals(MediaStoreSource.VIDEOS.treeUri, sourceWins.localTreeUri)

        val legacySentinel = decoded.value[3]
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, legacySentinel.mediaStoreSource)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS.treeUri, legacySentinel.localTreeUri)
    }

    @Test
    fun ruleIdentityIncludesMediaStoreSourceButNotDedupeFlag() {
        val saf = FolderRule(
            id = "r1", profileId = "p1", name = "R",
            localTreeUri = "content://tree/x", localLabel = "X", remotePath = "sync",
        )
        val images = saf.copy(
            localTreeUri = MediaStoreSource.IMAGES.treeUri,
            mediaStoreSource = MediaStoreSource.IMAGES,
        )
        val videos = images.copy(mediaStoreSource = MediaStoreSource.VIDEOS)
        assertFalse(RuleIdentity.sameIdentity(saf, images))
        assertFalse(RuleIdentity.sameIdentity(images, videos))
        // Same source + sentinel, toggling dedupe keeps records.
        assertTrue(RuleIdentity.sameIdentity(images, images.copy(mediaStoreDedupeByHash = false)))
    }

    @Test
    fun unknownMediaStoreSentinelsAreRejectedByCodecEvenWithoutSource() {
        val decoded = StateCodec.decodeRules(
            """[
              {"id":"r1","profileId":"p1","name":"Bogus","localTreeUri":"mediastore://bogus","localLabel":"X","remotePath":"a"}
            ]""",
        )
        assertFalse(decoded.ok)
        assertTrue(decoded.value.isEmpty())

        val bogusWithSource = StateCodec.decodeRules(
            """[
              {"id":"r2","profileId":"p1","name":"Bogus source","localTreeUri":"mediastore://bogus","localLabel":"X","remotePath":"b","mediaStoreSource":"IMAGES"}
            ]""",
        )
        assertFalse(bogusWithSource.ok)
        assertTrue(bogusWithSource.value.isEmpty())

        val malformed = StateCodec.decodeRules(
            """[
              {"id":"r3","profileId":"p1","name":"Extra","localTreeUri":"mediastore://images/extra","localLabel":"X","remotePath":"c","mediaStoreSource":null}
            ]""",
        )
        assertFalse(malformed.ok)
        // Valid legacy sentinel without source still normalizes to a valid rule.
        val legacy = StateCodec.decodeRules(
            """[
              {"id":"r4","profileId":"p1","name":"Legacy","localTreeUri":"mediaSTORE://images/","localLabel":"X","remotePath":"d"}
            ]""",
        )
        assertTrue(legacy.ok)
        assertEquals(MediaStoreSource.IMAGES, legacy.value.single().mediaStoreSource)
        assertEquals(MediaStoreSource.IMAGES.treeUri, legacy.value.single().localTreeUri)
    }

    @Test
    fun bandwidthSettingsRoundTripLegacyDefaultsAndCorruptNormalization() {
        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        val decoded = StateCodec.decodeSettings(StateCodec.encodeSettings(settings))
        assertTrue(decoded.ok)
        assertEquals(settings, decoded.value)

        // Legacy settings without XFER-04 fields keep unlimited defaults.
        val legacy = StateCodec.decodeSettings(
            """{"scheduleHours":4,"networkMode":"WIFI_ONLY","themeMode":"DARK"}""",
        )
        assertTrue(legacy.ok)
        assertEquals(0, legacy.value.uploadLimitKiBps)
        assertEquals(0, legacy.value.downloadLimitKiBps)
        assertEquals(0, legacy.value.meteredUploadLimitKiBps)
        assertEquals(0, legacy.value.meteredDownloadLimitKiBps)
        assertEquals(4, legacy.value.scheduleHours)

        // Corrupt/negative/out-of-range/non-numeric values normalize safely
        // (negative/wrong type -> 0 unlimited; above max -> clamped max)
        // without failing the rest of the settings blob.
        val corrupt = StateCodec.decodeSettings(
            """{"scheduleHours":6,"uploadLimitKiBps":-5,"downloadLimitKiBps":1000001,"meteredUploadLimitKiBps":"abc","meteredDownloadLimitKiBps":"512"}""",
        )
        assertTrue(corrupt.ok)
        assertEquals(6, corrupt.value.scheduleHours)
        assertEquals(0, corrupt.value.uploadLimitKiBps)
        assertEquals(com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS, corrupt.value.downloadLimitKiBps)
        assertEquals(0, corrupt.value.meteredUploadLimitKiBps)
        assertEquals(0, corrupt.value.meteredDownloadLimitKiBps)

        val overflow = StateCodec.decodeSettings(
            """{"uploadLimitKiBps":999999999999999999999,"downloadLimitKiBps":2147483647,"meteredUploadLimitKiBps":null}""",
        )
        assertTrue(overflow.ok)
        assertEquals(0, overflow.value.uploadLimitKiBps)
        assertEquals(com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS, overflow.value.downloadLimitKiBps)
        assertEquals(0, overflow.value.meteredUploadLimitKiBps)

        val boundary = StateCodec.decodeSettings(
            """{"uploadLimitKiBps":1000000,"downloadLimitKiBps":0,"meteredUploadLimitKiBps":1000000,"meteredDownloadLimitKiBps":0}""",
        )
        assertTrue(boundary.ok)
        assertEquals(com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS, boundary.value.uploadLimitKiBps)
        assertEquals(0, boundary.value.downloadLimitKiBps)
    }

    @Test
    fun ruleBandwidthOverridesRoundTripLegacyAndCorruptValuesDropToInherit() {
        val rule = FolderRule(
            id = "r1", profileId = "p1", name = "Limited",
            localTreeUri = "content://tree/x", localLabel = "X", remotePath = "sync",
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = null,
            meteredDownloadLimitKiBps = com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS,
        )
        val decoded = StateCodec.decodeRules(StateCodec.encodeRules(listOf(rule)))
        assertTrue(decoded.ok)
        assertEquals(rule, decoded.value.single())
        assertEquals(0, decoded.value.single().downloadLimitKiBps)

        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        val old = legacy.value.single()
        assertNull(old.uploadLimitKiBps)
        assertNull(old.downloadLimitKiBps)
        assertNull(old.meteredUploadLimitKiBps)
        assertNull(old.meteredDownloadLimitKiBps)

        val corrupt = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Corrupt","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync",
                "uploadLimitKiBps":-1,
                "downloadLimitKiBps":512,
                "meteredUploadLimitKiBps":"abc",
                "meteredDownloadLimitKiBps":1000001}]""",
        )
        assertTrue(corrupt.ok)
        val fixed = corrupt.value.single()
        assertEquals("Corrupt", fixed.name)
        assertNull(fixed.uploadLimitKiBps)
        assertEquals(512, fixed.downloadLimitKiBps)
        assertNull(fixed.meteredUploadLimitKiBps)
        assertNull(fixed.meteredDownloadLimitKiBps)

        val explicitZeroAndNull = StateCodec.decodeRules(
            """[{"id":"r2","profileId":"p1","name":"Nulls","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync",
                "uploadLimitKiBps":0,
                "downloadLimitKiBps":null,
                "meteredUploadLimitKiBps":"512",
                "meteredDownloadLimitKiBps":999999999999999999999}]""",
        )
        assertTrue(explicitZeroAndNull.ok)
        val fixed2 = explicitZeroAndNull.value.single()
        assertEquals(0, fixed2.uploadLimitKiBps)
        assertNull(fixed2.downloadLimitKiBps)
        assertNull(fixed2.meteredUploadLimitKiBps)
        assertNull(fixed2.meteredDownloadLimitKiBps)
    }
    @Test
    fun observabilityStateCodecBoundsOversizedFieldsAndFailsClosedForCorruptEnums() {
        val hugePath = "dir/" + "x".repeat(20_000) + "/password=hunter2/secret.txt"
        val hugeRuleId = "r".repeat(5_000)
        val json = """[{"timestampEpochMs":1,"ruleId":"$hugeRuleId","relativePath":"$hugePath","direction":"SECRET_DIRECTION","outcome":"SECRET_OUTCOME","errorClass":"SECRET_ERROR"}]"""
        val decoded = StateCodec.decodeTransferDiagnostics(json)
        assertTrue(decoded.ok)
        val diag = decoded.value.single()
        assertTrue(diag.relativePath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
        assertTrue(diag.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
        assertFalse(diag.relativePath.contains('\n'))
        assertEquals("UNKNOWN", diag.direction)
        assertEquals("UNKNOWN", diag.outcome)
        assertEquals("UNKNOWN", diag.errorClass)

        val encoded = StateCodec.encodeTransferDiagnostics(
            listOf(
                TransferDiagnosticEntry(
                    timestampEpochMs = 1L,
                    relativePath = "docs/\u0000bad\nname.txt",
                    direction = "not-a-direction",
                    outcome = "not-an-outcome",
                    errorClass = "not-an-error",
                ),
            ),
        )
        val redecoded = StateCodec.decodeTransferDiagnostics(encoded)
        assertTrue(redecoded.ok)
        val safe = redecoded.value.single()
        assertEquals("docs/badname.txt", safe.relativePath)
        assertEquals("UNKNOWN", safe.direction)
        assertEquals("UNKNOWN", safe.outcome)
        assertEquals("UNKNOWN", safe.errorClass)

        val encodedHistory = StateCodec.encodeRunMetrics(
            listOf(
                SyncRunMetric(
                    timestampEpochMs = 1L,
                    ruleId = hugeRuleId,
                    outcome = "SECRET_OUTCOME",
                    deferredReason = "SECRET_REASON",
                ),
            ),
        )
        assertFalse(encodedHistory.contains("SECRET_OUTCOME"))
        assertFalse(encodedHistory.contains("SECRET_REASON"))
        val history = StateCodec.decodeRunMetrics(encodedHistory)
        assertTrue(history.ok)
        val metric = history.value.single()
        assertTrue(metric.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
        assertEquals("UNKNOWN", metric.outcome)
        assertEquals("UNKNOWN", metric.deferredReason)
    }
}
