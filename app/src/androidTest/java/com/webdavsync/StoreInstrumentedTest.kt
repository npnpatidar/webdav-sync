package com.webdavsync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.Store
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.ThemeMode
import com.webdavsync.data.WebDavAuth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Instrumented tests for [Store] persistence against a real Android DataStore
 * and AndroidKeyStore. Requires a device/emulator.
 *
 * Store always opens the process-wide production `webdav_sync` DataStore (no
 * injection seam yet), so these tests only run when that store is completely
 * empty/default (clean install or dedicated CI device). On a device with any
 * existing profiles, rules, records, logs, settings, reset warning or corrupt
 * backup the tests are skipped instead of risking user data. Each test uses
 * unique ids and restores the captured empty state in [tearDown] even when a
 * test fails.
 */
@RunWith(AndroidJUnit4::class)
class StoreInstrumentedTest {

    private lateinit var store: Store
    private var original: AppState? = null
    private var active = false

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val candidate = Store(context)
        // Read through stateFlow (not load()) so inspecting existing data does
        // not persist legacy URL migrations on a device with real user data.
        val state = candidate.stateFlow.first()
        val hasData = containsUserData(candidate, state)
        Assume.assumeTrue(
            "Skipping StoreInstrumentedTest: existing app data must not be touched",
            !hasData,
        )
        store = candidate
        original = state
        active = true
    }

    private suspend fun containsUserData(store: Store, state: AppState): Boolean {
        if (
            state.profiles.isNotEmpty() ||
            state.rules.isNotEmpty() ||
            state.syncedFiles.isNotEmpty() ||
            state.logs.isNotEmpty() ||
            state.settings != AppSettings() ||
            state.lastSeenLogId != null ||
            state.corruptKeys.isNotEmpty() ||
            state.storeReset
        ) {
            return true
        }
        return CORRUPT_BACKUP_NAMES.any { store.corruptBackup(it) != null }
    }

    @After
    fun tearDown() = runBlocking {
        val snapshot = original
        if (!active || snapshot == null) return@runBlocking
        var firstFailure: Throwable? = null
        suspend fun restore(step: suspend () -> Unit) {
            try {
                step()
            } catch (t: Throwable) {
                if (firstFailure == null) firstFailure = t
            }
        }
        try {
            // Attempt every collection even if one write fails, then surface
            // the first error so partial cleanup is visible to the test runner.
            restore { store.saveProfiles(snapshot.profiles) }
            restore { store.saveRules(snapshot.rules) }
            restore { store.saveSettings(snapshot.settings) }
            restore { store.saveSyncedFiles(snapshot.syncedFiles) }
            restore { store.saveLogs(snapshot.logs) }
        } finally {
            active = false
            original = null
        }
        firstFailure?.let { throw it }
    }

    private companion object {
        val CORRUPT_BACKUP_NAMES = listOf(
            "servers",
            "folder rules",
            "settings",
            "sync records",
            "logs",
        )
    }

    private fun profile(
        id: String,
        username: String = "alice",
        encryptedPassword: String = "",
    ) = ServerProfile(
        id = id,
        name = "Instrumented $id",
        baseUrl = "https://dav.example.com/remote.php/dav/files/$id",
        username = username,
        encryptedPassword = encryptedPassword,
        auth = WebDavAuth.DIGEST,
        pinnedCertSha256 = "ab".repeat(32),
    )

    private fun rule(id: String, profileId: String) = FolderRule(
        id = id,
        profileId = profileId,
        name = "Rule $id",
        localTreeUri = "content://com.example.document/tree/$id",
        localLabel = "Docs $id",
        remotePath = "sync/$id",
        mode = SyncMode.TWO_WAY,
        includeExtensions = listOf("jpg", "png"),
        excludeExtensions = listOf("tmp"),
        recursive = false,
        encryptionEnabled = true,
        encryptFilenames = true,
        propagateEdits = true,
        propagateDeletions = true,
        keepBothConflictCopies = true,
        deleteAfterDays = 7,
        includeHidden = true,
        enabled = true,
    )

    private fun record(ruleId: String, path: String, direction: String = "UPLOAD") =
        SyncedFileRecord(
            localUri = "content://com.example.document/tree/$ruleId/$path",
            ruleId = ruleId,
            relativePath = path,
            syncedAtEpochMs = 1_700_000_000_000L,
            direction = direction,
            localSize = 123L,
            localModified = 1_700_000_000_000L,
            remoteSize = 123L,
            remoteModified = 1_700_000_000_100L,
            remoteEtag = "\"etag-$path\"",
        )

    @Test
    fun saveAndLoadProfileRuleSettingsAndEncryptedSecrets() = runBlocking {
        val suffix = UUID.randomUUID().toString()
        val profileId = "itest-profile-$suffix"
        val ruleId = "itest-rule-$suffix"
        val password = "secret-$suffix"
        val profile = profile(
            id = profileId,
            encryptedPassword = KeystoreCrypto.encrypt(password, "profile:$profileId:password"),
        )
        store.saveProfile(profile, clearRecordsForProfile = false)

        val passphrase = "correct horse battery staple $suffix"
        val rule = rule(ruleId, profileId).copy(
            encryptedPassphrase = KeystoreCrypto.encrypt(passphrase, "rule:$ruleId:passphrase"),
        )
        store.saveRules(store.load().rules.filterNot { it.id == ruleId } + rule)

        val settings = AppSettings(
            scheduleHours = 6,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
            minBatteryPercent = 35,
            themeMode = ThemeMode.DARK,
        )
        store.saveSettings(settings)

        val loaded = store.load()
        val loadedProfile = loaded.profiles.firstOrNull { it.id == profileId }
        assertEquals(profile, loadedProfile)
        assertEquals(
            password,
            KeystoreCrypto.decrypt(
                loadedProfile!!.encryptedPassword,
                "profile:$profileId:password",
            ),
        )
        assertTrue(
            KeystoreCrypto.tryDecrypt(
                loadedProfile.encryptedPassword,
                "profile:other-$suffix:password",
            ).isFailure,
        )

        val loadedRule = loaded.rules.firstOrNull { it.id == ruleId }
        assertEquals(rule, loadedRule)
        assertEquals(
            passphrase,
            KeystoreCrypto.decrypt(
                loadedRule!!.encryptedPassphrase,
                "rule:$ruleId:passphrase",
            ),
        )
        assertEquals(settings, loaded.settings)

        // Clearing a stored secret persists as empty (no secret retained).
        store.saveProfile(profile.copy(encryptedPassword = ""), clearRecordsForProfile = false)
        val cleared = store.load().profiles.first { it.id == profileId }
        assertEquals("", cleared.encryptedPassword)
    }

    @Test
    fun saveProfileWithClearRecordsRemovesOnlyAffectedRules() = runBlocking {
        val suffix = UUID.randomUUID().toString()
        val p1 = "itest-p1-$suffix"
        val p2 = "itest-p2-$suffix"
        val r1 = "itest-r1-$suffix"
        val r2 = "itest-r2-$suffix"
        val otherRule = "itest-r-other-$suffix"

        store.saveProfile(profile(p1), clearRecordsForProfile = false)
        store.saveProfile(profile(p2), clearRecordsForProfile = false)
        val newRules = listOf(rule(r1, p1), rule(r2, p2))
        store.updateRulesAndSynced { rules, synced, profiles ->
            assertTrue(profiles.any { it.id == p1 })
            assertTrue(profiles.any { it.id == p2 })
            (rules.filterNot { r -> newRules.any { it.id == r.id } } + newRules) to synced
        }
        val newRecords = listOf(
            record(r1, "a.txt"),
            record(r2, "b.txt"),
            record(otherRule, "c.txt", direction = "DOWNLOAD"),
        )
        store.updateSynced { synced ->
            synced.filterNot { s -> newRecords.any { it.ruleId == s.ruleId && it.relativePath == s.relativePath } } + newRecords
        }

        // A normal edit (clearRecordsForProfile=false) keeps synced records.
        store.saveProfile(
            profile(p1, username = "alice-edited"),
            clearRecordsForProfile = false,
        )
        val afterEdit = store.load()
        assertEquals("alice-edited", afterEdit.profiles.first { it.id == p1 }.username)
        assertTrue(afterEdit.syncedFiles.any { it.ruleId == r1 && it.relativePath == "a.txt" })

        // Changing the account identity and clearing records removes only r1's records.
        store.saveProfile(
            profile(p1, username = "alice-moved"),
            clearRecordsForProfile = true,
        )
        val afterClear = store.load()
        assertEquals("alice-moved", afterClear.profiles.first { it.id == p1 }.username)
        assertFalse(afterClear.syncedFiles.any { it.ruleId == r1 })
        assertTrue(afterClear.syncedFiles.any { it.ruleId == r2 && it.relativePath == "b.txt" })
        assertTrue(afterClear.syncedFiles.any { it.ruleId == otherRule && it.relativePath == "c.txt" })
    }

    @Test
    fun updateSyncedIfRuleChecksFreshRuleAndSkipsTransformWhenStale() = runBlocking {
        val suffix = UUID.randomUUID().toString()
        val profileId = "itest-p-$suffix"
        val ruleId = "itest-r-$suffix"
        store.saveProfile(profile(profileId), clearRecordsForProfile = false)
        store.updateRulesAndSynced { rules, synced, _ ->
            (rules.filterNot { it.id == ruleId } + rule(ruleId, profileId)) to synced
        }

        val recorded = record(ruleId, "initial.txt")
        val applied = store.updateSyncedIfRule(
            ruleId = ruleId,
            ruleMatches = { freshRule, profiles ->
                freshRule != null && freshRule.enabled && profiles.any { it.id == profileId }
            },
            transform = { current -> current.filterNot { it.ruleId == ruleId } + recorded },
        )
        assertTrue(applied)
        assertTrue(store.load().syncedFiles.any { it.ruleId == ruleId && it.relativePath == "initial.txt" })

        // Rename the persisted rule so a predicate expecting the old name is stale.
        store.updateRulesAndSynced { rules, synced, _ ->
            rules.map { if (it.id == ruleId) it.copy(name = "Renamed rule") else it } to synced
        }
        var staleTransformCalled = false
        val staleApplied = store.updateSyncedIfRule(
            ruleId = ruleId,
            ruleMatches = { freshRule, _ -> freshRule?.name == "Old rule name" },
            transform = { current ->
                staleTransformCalled = true
                current + record(ruleId, "must-not-appear.txt")
            },
        )
        assertFalse(staleApplied)
        assertFalse(staleTransformCalled)
        assertFalse(
            store.load().syncedFiles.any {
                it.ruleId == ruleId && it.relativePath == "must-not-appear.txt"
            },
        )

        // The fresh rule name matches and the transform is persisted.
        assertTrue(
            store.updateSyncedIfRule(
                ruleId = ruleId,
                ruleMatches = { freshRule, _ -> freshRule?.name == "Renamed rule" },
                transform = { current -> current + record(ruleId, "applied.txt", "DOWNLOAD") },
            ),
        )
        val finalState = store.load()
        assertTrue(finalState.syncedFiles.any { it.ruleId == ruleId && it.relativePath == "applied.txt" })
        assertEquals(
            "Renamed rule",
            finalState.rules.first { it.id == ruleId }.name,
        )

        // Missing rule id never applies and the predicate receives null.
        var sawNullRule = false
        assertFalse(
            store.updateSyncedIfRule(
                ruleId = "missing-${UUID.randomUUID()}",
                ruleMatches = { freshRule, _ ->
                    if (freshRule == null) sawNullRule = true
                    freshRule != null
                },
                transform = { it },
            ),
        )
        assertTrue(sawNullRule)
    }

    @Test
    fun updateRulesAndSyncedSeesFreshProfilesAndPersistsBoth() = runBlocking {
        val suffix = UUID.randomUUID().toString()
        val profileId = "itest-p-$suffix"
        val ruleId = "itest-r-$suffix"
        store.saveProfile(profile(profileId), clearRecordsForProfile = false)
        store.updateRulesAndSynced { rules, synced, _ ->
            (rules.filterNot { it.id == ruleId } + rule(ruleId, profileId)) to synced
        }
        store.updateSynced { synced ->
            synced.filterNot { it.ruleId == ruleId } + record(ruleId, "before.txt")
        }

        store.updateRulesAndSynced { rules, synced, profiles ->
            assertEquals(profileId, profiles.first { it.id == profileId }.id)
            assertTrue(synced.any { it.ruleId == ruleId && it.relativePath == "before.txt" })
            val updatedRules = rules.map {
                if (it.id == ruleId) it.copy(name = "Updated rule", enabled = false) else it
            }
            val updatedSynced = synced.map {
                if (it.ruleId == ruleId) it.copy(remoteEtag = "\"updated\"") else it
            } + record(ruleId, "after.txt")
            updatedRules to updatedSynced
        }

        val loaded = store.load()
        val loadedRule = loaded.rules.first { it.id == ruleId }
        assertEquals("Updated rule", loadedRule.name)
        assertFalse(loadedRule.enabled)
        val ruleRecords = loaded.syncedFiles.filter { it.ruleId == ruleId }
        assertEquals(setOf("before.txt", "after.txt"), ruleRecords.map { it.relativePath }.toSet())
        assertTrue(ruleRecords.all { it.remoteEtag == "\"updated\"" || it.relativePath == "after.txt" })
    }

    @Test
    fun loadMigratesLegacyUrlCredentialsIntoEncryptedPassword() = runBlocking {
        val suffix = UUID.randomUUID().toString()
        val profileId = "itest-legacy-$suffix"
        val password = "legacy-pass-$suffix"
        val legacyUrl = "https://legacyuser:$password@dav.example.com/remote.php/dav/files/legacyuser"
        store.saveProfile(
            ServerProfile(
                id = profileId,
                name = "Legacy profile",
                baseUrl = legacyUrl,
                username = "",
                encryptedPassword = "",
            ),
            clearRecordsForProfile = false,
        )

        val migrated = store.load().profiles.first { it.id == profileId }
        assertEquals("https://dav.example.com/remote.php/dav/files/legacyuser", migrated.baseUrl)
        assertEquals("legacyuser", migrated.username)
        assertTrue(migrated.encryptedPassword.isNotEmpty())
        assertEquals(
            password,
            KeystoreCrypto.decrypt(migrated.encryptedPassword, "profile:$profileId:password"),
        )

        // Migration is persisted, not only applied to the returned copy.
        assertEquals(migrated, store.load().profiles.first { it.id == profileId })
    }
}
