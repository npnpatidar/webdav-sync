package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.WebDavUrl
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
        assertEquals(AppSettings(), corruptSettings.value)

        // Unknown keys are tolerated (forward compatibility).
        val unknown = StateCodec.decodeSettings("""{"scheduleHours":6,"futureField":true}""")
        assertTrue(unknown.ok)
        assertEquals(6, unknown.value.scheduleHours)
    }

    @Test
    fun appStateDefaultsAreEmptyAndConsistent() {
        val empty = AppState()
        assertTrue(empty.profiles.isEmpty() && empty.rules.isEmpty() && empty.logs.isEmpty())
        assertTrue(empty.corruptKeys.isEmpty())
        assertFalse(empty.storeReset)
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
}
