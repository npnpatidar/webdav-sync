package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.DataStoreTransferJournalStore
import com.webdavsync.data.FolderRule
import com.webdavsync.data.JournalUpdateResult
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.Store
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.SyncStore
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.JournalAction
import com.webdavsync.sync.JournalCompletion
import com.webdavsync.sync.JournalCompletionResult
import com.webdavsync.sync.JournalConflictStage
import com.webdavsync.sync.JournalDecodeResult
import com.webdavsync.sync.JournalEntry
import com.webdavsync.sync.JournalErrorClass
import com.webdavsync.sync.JournalMerge
import com.webdavsync.sync.JournalMergeStatus
import com.webdavsync.sync.JournalOutcome
import com.webdavsync.sync.JournalOutcomeDirection
import com.webdavsync.sync.JournalRuleBinding
import com.webdavsync.sync.JournalRun
import com.webdavsync.sync.JournalRunPhase
import com.webdavsync.sync.JournalRunSource
import com.webdavsync.sync.JournalRunStatus
import com.webdavsync.sync.JournalStage
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.Planner
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import com.webdavsync.sync.toConfigState
import com.webdavsync.ui.ConfigArchiveUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * XFER-07 S2: main Store journal generation/invalidation and atomic journal
 * completion merge integration tests (real temp DataStore + InMemory fake).
 */
class TransferJournalStoreIntegrationTest {
    private val now = 1_700_000_000_000L
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    private class StoreFixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-store-journal-int").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataFile = File(dir, "webdav_sync_journal_test.preferences_pb")
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { dataFile },
        )
        val store = Store(dataStore, true)
        val generationKey = stringPreferencesKey("journal_generation")
        val syncedKey = stringPreferencesKey("synced_json")
        val rulesKey = stringPreferencesKey("rules_json")
        val profilesKey = stringPreferencesKey("profiles_json")
        val syncedBackupKey = stringPreferencesKey("synced_json_corrupt_backup")
        val rulesBackupKey = stringPreferencesKey("rules_json_corrupt_backup")
        val profilesBackupKey = stringPreferencesKey("profiles_json_corrupt_backup")

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private class JournalFixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-journal-int-journal").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val backupFile = File(dir, DataStoreTransferJournalStore.CORRUPT_BACKUP_FILE_NAME)
        val dataStore: DataStore<Preferences> = DataStoreTransferJournalStore.createDataStore(
            produceFile = { File(dir, DataStoreTransferJournalStore.FILE_NAME) },
            corruptBackupFile = backupFile,
            scope = scope,
        )
        val store = DataStoreTransferJournalStore(dataStore, true, backupFile)

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun profile(
        id: String = "p1",
        name: String = "Home $id",
        baseUrl: String = "https://dav.example.com/dav",
        username: String = "me",
    ) = ServerProfile(id, name, baseUrl, username, "pw")

    private fun rule(
        id: String = "r1",
        profileId: String = "p1",
        name: String = "Rule $id",
        tree: String = "content://tree/primary%3ATest",
        remotePath: String = "sync",
        mode: SyncMode = SyncMode.TWO_WAY,
        enabled: Boolean = true,
    ) = FolderRule(
        id = id,
        profileId = profileId,
        name = name,
        localTreeUri = tree,
        localLabel = "Test",
        remotePath = remotePath,
        mode = mode,
        enabled = enabled,
    )

    private fun record(
        ruleId: String,
        path: String,
        localUri: String = "content://doc/$ruleId/$path",
        direction: String = "UPLOAD",
        localSize: Long = 10L,
        remoteSize: Long = 10L,
        remoteEtag: String? = "\"etag-$path\"",
        localHash: String? = null,
        integrityMismatch: Boolean = false,
        tombstone: Boolean = false,
        syncedAtEpochMs: Long = now - 10_000L,
    ) = SyncedFileRecord(
        localUri = localUri,
        ruleId = ruleId,
        relativePath = path,
        syncedAtEpochMs = syncedAtEpochMs,
        direction = direction,
        localSize = localSize,
        localModified = 500L,
        remoteSize = remoteSize,
        tombstone = tombstone,
        remoteModified = 600L,
        remoteEtag = remoteEtag,
        localHash = localHash,
        integrityMismatch = integrityMismatch,
    )

    private fun completion(
        ruleId: String = "r1",
        path: String = "docs/new.txt",
        syncedAtEpochMs: Long = now,
        direction: String = "UPLOAD",
        localUri: String? = "content://doc/$ruleId/$path",
        localSize: Long? = 11L,
        localModified: Long? = 700L,
        remoteSize: Long? = 21L,
        remoteModified: Long? = 800L,
        remoteEtag: String? = "\"new-$path\"",
        localHash: String? = hashA,
        tombstone: Boolean = false,
        removed: Boolean = false,
        integrityMismatch: Boolean = false,
    ) = JournalCompletion(
        ruleId = ruleId,
        relativePath = path,
        syncedAtEpochMs = syncedAtEpochMs,
        direction = direction,
        localUri = localUri,
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        remoteModified = remoteModified,
        remoteEtag = remoteEtag,
        localHash = localHash,
        tombstone = tombstone,
        removed = removed,
        integrityMismatch = integrityMismatch,
    )

    private fun binding(rule: FolderRule, profile: ServerProfile) =
        JournalRuleBinding.forRule(rule, profile)

    private fun mkRun(
        runId: String = "run-1",
        ruleId: String = "r1",
        profileId: String = "p1",
        bindingHash: String = "c".repeat(32),
    ) = JournalRun(
        runId = runId,
        ruleId = ruleId,
        profileId = profileId,
        bindingHash = bindingHash,
        ruleIdentityScope = "d".repeat(64),
        startedAtEpochMs = now - 1_000L,
        updatedAtEpochMs = now - 1_000L,
        status = JournalRunStatus.ACTIVE,
        phase = JournalRunPhase.TRANSFERRING,
        source = JournalRunSource.PERIODIC,
        lastHeartbeatEpochMs = now - 1_000L,
    )

    private fun mkEntry(
        run: JournalRun = mkRun(),
        ruleId: String? = null,
        relativePath: String = "docs/file.txt",
        action: JournalAction = JournalAction.UPLOAD,
        stage: JournalStage = JournalStage.IN_FLIGHT,
        outcome: JournalOutcome? = null,
        conflictStage: JournalConflictStage? = null,
        conflictCopyRel: String? = null,
        conflictCopyOutcome: JournalOutcome? = null,
        integrity: Boolean = false,
        errorClass: JournalErrorClass? = null,
    ): JournalEntry {
        val effectiveRuleId = ruleId ?: run.ruleId
        return JournalEntry(
            entryKey = TransferJournal.entryKeyFor(effectiveRuleId, relativePath, action, conflictCopyRel),
            runId = run.runId,
            ruleId = effectiveRuleId,
            profileId = run.profileId,
            bindingHash = run.bindingHash,
            relativePath = relativePath,
            action = action,
            stage = stage,
            conflictStage = conflictStage,
            conflictCopyRel = conflictCopyRel,
            localSize = 10L,
            localModified = 500L,
            localHash = null,
            remoteSize = 20L,
            remoteEtag = "\"etag\"",
            remoteModified = 600L,
            attemptCount = if (stage == JournalStage.PLANNED) 0 else 1,
            firstAttemptAtEpochMs = if (stage == JournalStage.PLANNED) 0L else now,
            updatedAtEpochMs = now,
            expiresAtEpochMs = TransferJournal.expiresAt(now),
            outcome = outcome,
            conflictCopyOutcome = conflictCopyOutcome,
            errorClass = errorClass,
            integrity = integrity,
        )
    }

    private fun journalStateWithEntry(
        configGeneration: Long,
        ruleId: String = "r1",
    ): JournalState {
        val run = mkRun(ruleId = ruleId)
        val entry = mkEntry(run = run, ruleId = ruleId)
        return JournalState(
            schemaVersion = TransferJournal.SCHEMA_VERSION,
            configGeneration = configGeneration,
            updatedAtEpochMs = now,
            entries = listOf(entry),
            runs = listOf(run),
        )
    }

    // ---- generation triggers / persistence ---------------------------------

    @Test
    fun generationDefaultsZeroPersistsAndBumpsOnRuleLifecycleAndRecordResets() = runBlocking {
        StoreFixture().use { f ->
            assertEquals(0L, f.store.currentJournalGeneration())
            val p1 = profile()
            val r1 = rule("r1")
            var r2 = rule("r2", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSyncedFiles(listOf(record("r1", "a.txt"), record("r2", "b.txt")))
            assertEquals("seeding initial collections must not bump", 0L, f.store.currentJournalGeneration())
            assertEquals("cold Store reads persisted generation", 0L, Store(f.dataStore, true).currentJournalGeneration())

            suspend fun expectBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                val after = f.store.currentJournalGeneration()
                assertEquals("$label should bump exactly once", before + 1, after)
            }
            suspend fun expectNoBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should not bump", before, f.store.currentJournalGeneration())
            }

            // saveRules: rename-only/add keep generation; enabled/identity/removal bump.
            expectNoBump("saveRules rename") { f.store.saveRules(listOf(r1.copy(name = "Renamed"), r2)) }
            expectNoBump("saveRules add") { f.store.saveRules(listOf(r1, r2, rule("r3", remotePath = "sync3"))) }
            expectBump("saveRules disable") { f.store.saveRules(listOf(r1.copy(enabled = false), r2, rule("r3", remotePath = "sync3"))) }
            expectBump("saveRules re-enable") { f.store.saveRules(listOf(r1, r2, rule("r3", remotePath = "sync3"))) }
            expectBump("saveRules identity change") {
                f.store.saveRules(listOf(r1.copy(remotePath = "moved"), r2, rule("r3", remotePath = "sync3")))
            }
            expectBump("saveRules delete") {
                f.store.saveRules(listOf(r1.copy(remotePath = "moved"), r2))
            }
            // Restore r1/r3 as needed and verify updateRulesAndSynced triggers.
            f.store.saveRules(listOf(r1, r2))
            expectNoBump("updateRulesAndSynced rename") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r1") it.copy(name = "Still renamed") else it }) to synced
                }
            }
            expectNoBump("updateRulesAndSynced add") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules + rule("r3", remotePath = "sync3")) to synced
                }
            }
            expectBump("updateRulesAndSynced disable") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r1") it.copy(enabled = false) else it }) to synced
                }
            }
            expectBump("updateRulesAndSynced re-enable") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r1") it.copy(enabled = true) else it }) to synced
                }
            }
            expectBump("updateRulesAndSynced identity/mode") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r1") it.copy(mode = SyncMode.UPLOAD_ONLY) else it }) to synced
                }
            }
            expectBump("updateRulesAndSynced record reset") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    rules to synced.filterNot { it.ruleId == "r1" }
                }
            }
            expectBump("updateRulesAndSynced rule delete") {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    rules.filterNot { it.id == "r3" } to synced
                }
            }
            // saveSyncedFiles: unchanged/adding records keeps generation; clearing a rule's records bumps.
            expectNoBump("saveSyncedFiles unchanged") {
                f.store.saveSyncedFiles(listOf(record("r2", "b.txt")))
            }
            expectNoBump("saveSyncedFiles add record") {
                f.store.saveSyncedFiles(listOf(record("r2", "b.txt"), record("r2", "c.txt")))
            }
            expectBump("saveSyncedFiles rule records cleared") {
                f.store.saveSyncedFiles(listOf(record("r2", "b.txt")))
            }
            expectBump("saveSyncedFiles explicit empty reset") {
                f.store.saveSyncedFiles(emptyList())
            }
            expectNoBump("saveSyncedFiles empty no-op") {
                f.store.saveSyncedFiles(emptyList())
            }
        }
    }

    @Test
    fun generationBumpsOnProfileAccountChangesDeletesAndRecordClears() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val p2 = profile("p2", baseUrl = "https://two.example.com/dav", username = "me2")
            val r1 = rule("r1", "p1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1, p2))
            f.store.saveRules(listOf(r1, r2))
            assertEquals(0L, f.store.currentJournalGeneration())
            suspend fun expectBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should bump exactly once", before + 1, f.store.currentJournalGeneration())
            }
            suspend fun expectNoBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should not bump", before, f.store.currentJournalGeneration())
            }

            // saveProfile: rename/no-op keep; account username/base URL and record clear bump.
            expectNoBump("saveProfile name-only") {
                f.store.saveProfile(p1.copy(name = "Renamed"), clearRecordsForProfile = false)
            }
            expectBump("saveProfile username change") {
                f.store.saveProfile(p1.copy(username = "other"), clearRecordsForProfile = false)
            }
            var p1Current = p1.copy(username = "other")
            expectNoBump("saveProfile identical") {
                f.store.saveProfile(p1Current, clearRecordsForProfile = false)
            }
            expectBump("saveProfile base URL change") {
                f.store.saveProfile(p1Current.copy(baseUrl = "https://moved.example.com/dav"), clearRecordsForProfile = false)
            }
            p1Current = p1Current.copy(baseUrl = "https://moved.example.com/dav")
            expectNoBump("saveProfile same base URL normalized") {
                f.store.saveProfile(p1Current.copy(baseUrl = "https://moved.example.com/dav/"), clearRecordsForProfile = false)
            }
            expectBump("saveProfile records cleared") {
                f.store.saveProfile(p1Current, clearRecordsForProfile = true)
            }
            // saveProfiles: rename/add keep; delete/account change bump.
            expectNoBump("saveProfiles rename") {
                f.store.saveProfiles(listOf(p1Current.copy(name = "Home renamed"), p2))
            }
            expectNoBump("saveProfiles add") {
                f.store.saveProfiles(listOf(p1Current.copy(name = "Home renamed"), p2, profile("p3")))
            }
            expectBump("saveProfiles account change") {
                f.store.saveProfiles(
                    listOf(p1Current, p2.copy(username = "changed"), profile("p3")),
                )
            }
            var p2Current = p2.copy(username = "changed")
            expectBump("saveProfiles delete") {
                f.store.saveProfiles(listOf(p1Current, p2Current))
            }
            expectBump("saveProfiles base URL change") {
                f.store.saveProfiles(
                    listOf(p1Current, p2Current.copy(baseUrl = "https://three.example.com/dav")),
                )
            }
            p2Current = p2Current.copy(baseUrl = "https://three.example.com/dav")
            // updateProfiles: rename/add keep; account change/delete bump.
            expectNoBump("updateProfiles rename") {
                f.store.updateProfiles { profiles ->
                    profiles.map { if (it.id == "p2") it.copy(name = "Renamed 2") else it }
                }
            }
            expectNoBump("updateProfiles add") {
                f.store.updateProfiles { profiles -> profiles + profile("p4") }
            }
            expectBump("updateProfiles account change") {
                f.store.updateProfiles { profiles ->
                    profiles.map { if (it.id == "p2") it.copy(username = "changed-again") else it }
                }
            }
            expectBump("updateProfiles delete") {
                f.store.updateProfiles { profiles -> profiles.filterNot { it.id == "p4" } }
            }
            expectBump("updateProfiles base URL change") {
                f.store.updateProfiles { profiles ->
                    profiles.map { if (it.id == "p1") it.copy(baseUrl = "https://four.example.com/dav") else it }
                }
            }
            // Explicit records reset through saveSyncedFiles after valid records.
            f.store.saveSyncedFiles(listOf(record("r1", "a.txt"), record("r2", "b.txt")))
            expectBump("profile-driven records cleared via saveProfile") {
                f.store.saveProfile(p1Current, clearRecordsForProfile = true)
            }
        }
    }

    @Test
    fun unrelatedEditsDoNotBumpGenerationAndFailedImportKeepsIt() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record("r1", "a.txt")))
            f.store.appendLog(f.store.newLog("log", "message", success = true))
            val before = f.store.currentJournalGeneration()
            assertEquals(0L, before)
            f.store.saveSettings(AppSettings(scheduleHours = 4, localHashCacheEnabled = true))
            f.store.saveLogs(listOf(SyncLogEntry("l2", 2L, "t", "m", true)))
            f.store.markLogSeen("l2")
            f.store.recordSyncObservability(
                diagnostics = listOf(
                    TransferDiagnosticEntry(
                        timestampEpochMs = 1L,
                        ruleId = "r1",
                        relativePath = "a.txt",
                        direction = "UPLOAD",
                        outcome = "SUCCESS",
                        localBytes = 1L,
                        wireBytes = 1L,
                    ),
                ),
                history = listOf(
                    SyncRunMetric(
                        timestampEpochMs = 1L,
                        ruleId = "r1",
                        outcome = "SUCCESS",
                        uploaded = 1,
                    ),
                ),
            )
            f.store.saveLocalHashCache(emptyList())
            f.store.clearLocalHashCache()
            f.store.updateSynced { it + record("r1", "b.txt") }
            f.store.updateSyncedIfRule(
                ruleId = "r1",
                ruleMatches = { fresh, _ -> fresh?.id == "r1" },
                transform = { it + record("r1", "c.txt") },
            )
            f.store.acknowledgeStoreReset()
            try {
                f.store.applyConfigImport<Unit> {
                    throw ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, "invalid")
                }
                throw AssertionError("expected import failure")
            } catch (_: ConfigArchiveException) {
            }
            assertEquals(before, f.store.currentJournalGeneration())
            assertEquals(0L, before)
            // Other edits did not disturb logs/rules/records/settings.
            val state = f.store.load()
            assertEquals("l2", state.logs.single().id)
            assertEquals(4, state.settings.scheduleHours)
            assertEquals(listOf("r1"), state.rules.map { it.id })
            assertTrue(state.syncedFiles.any { it.relativePath == "c.txt" })
            assertTrue(state.corruptKeys.isEmpty())
        }
    }

    @Test
    fun generationConcurrentEditsSerializeWithoutMissedBumps() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val imports = 16
            val unrelated = 16
            (0 until imports + unrelated).map { i ->
                async(Dispatchers.IO) {
                    if (i < imports) {
                        f.store.applyConfigImport { fresh ->
                            fresh.copy(
                                settings = fresh.settings.copy(scheduleHours = (i % 24) + 1),
                            ) to Unit
                        }
                    } else {
                        f.store.appendLog(
                            SyncLogEntry("concurrent-$i", i.toLong(), "t", "m", true),
                        )
                    }
                }
            }.awaitAll()
            assertEquals(imports.toLong(), f.store.currentJournalGeneration())
            assertEquals(imports.toLong(), Store(f.dataStore, true).currentJournalGeneration())
        }
    }

    @Test
    fun generationOverflowCorruptValuesAndColdReloadAreSafe() = runBlocking {
        // Pure overflow/normalization helpers.
        assertEquals(0L, TransferJournal.normalizeConfigGeneration(null))
        assertEquals(0L, TransferJournal.normalizeConfigGeneration(-5L))
        assertEquals(0L, TransferJournal.parseConfigGeneration(null))
        assertEquals(0L, TransferJournal.parseConfigGeneration("garbage"))
        assertEquals(0L, TransferJournal.parseConfigGeneration("-9"))
        assertEquals("42", TransferJournal.formatConfigGeneration(42L))
        assertEquals("0", TransferJournal.formatConfigGeneration(-1L))
        assertEquals(1L, TransferJournal.nextConfigGeneration(0L))
        assertEquals(1L, TransferJournal.nextConfigGeneration(-5L))
        assertEquals(Long.MAX_VALUE, TransferJournal.nextConfigGeneration(Long.MAX_VALUE - 1L))
        assertEquals(Long.MAX_VALUE, TransferJournal.nextConfigGeneration(Long.MAX_VALUE))

        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            // Corrupt persisted generation falls back to 0 then increments safely.
            f.dataStore.edit { prefs -> prefs[f.generationKey] = "not-a-number" }
            assertEquals(0L, f.store.currentJournalGeneration())
            f.store.applyConfigImport { it to Unit }
            assertEquals(1L, f.store.currentJournalGeneration())
            // Saturation at Long.MAX_VALUE never wraps negative.
            f.dataStore.edit { prefs -> prefs[f.generationKey] = Long.MAX_VALUE.toString() }
            assertEquals(Long.MAX_VALUE, f.store.currentJournalGeneration())
            f.store.applyConfigImport { it to Unit }
            assertEquals(Long.MAX_VALUE, f.store.currentJournalGeneration())
            assertTrue(f.store.currentJournalGeneration() >= 0L)
        }
    }

    // ---- journal generation invalidation / archive -------------------------

    @Test
    fun generationInvalidationHelperDiscardsOldEntriesKeepsSameAndCodecStable() {
        val state = journalStateWithEntry(configGeneration = 3L)
        assertTrue(TransferJournal.isCurrentGeneration(state, 3L))
        assertFalse(TransferJournal.isCurrentGeneration(state, 4L))
        assertEquals(state, TransferJournal.invalidateForGeneration(state, 3L))
        val invalidated = TransferJournal.invalidateForGeneration(state, 4L)
        assertEquals(4L, invalidated.configGeneration)
        assertTrue(invalidated.entries.isEmpty())
        assertTrue(invalidated.runs.isEmpty())
        assertEquals(state.updatedAtEpochMs, invalidated.updatedAtEpochMs)
        val encoded = TransferJournalCodec.encodeOrNull(invalidated)
        assertTrue(encoded != null)
        val decoded = TransferJournalCodec.decode(encoded)
        assertTrue(decoded is JournalDecodeResult.Valid)
        assertEquals(invalidated, (decoded as JournalDecodeResult.Valid).state)
        // Negative expected generation normalizes fail-closed to 0.
        assertEquals(0L, TransferJournal.invalidateForGeneration(state, -2L).configGeneration)
        // Schema version is unchanged by S2.
        assertEquals(1, TransferJournal.SCHEMA_VERSION)
        assertEquals(1, TransferJournalCodec.SCHEMA_VERSION)
    }

    @Test
    fun configImportBumpsGenerationExcludesJournalFromArchiveAndCrashBeforeClearInvalidates() = runBlocking {
        val p1 = profile()
        val r1 = rule("r1")
        val config = ConfigState(
            profiles = listOf(p1),
            rules = listOf(r1),
            settings = AppSettings(scheduleHours = 2),
            syncedFiles = listOf(record("r1", "a.txt")),
        )
        val pass = "correct horse battery staple"
        val archive = ConfigArchive.export(
            config,
            pass,
            createdAtEpochMs = now,
            appVersion = "0.8.0",
        )
        assertFalse(archive.contains("transfer_journal"))
        assertFalse(archive.contains("configGeneration"))
        assertFalse(archive.contains("journal_generation"))
        assertEquals(1, ConfigArchive.FORMAT_VERSION)
        assertEquals(1, ConfigArchive.PAYLOAD_SCHEMA_VERSION)
        val opened = ConfigArchive.openArchive(archive, pass)

        StoreFixture().use { f ->
            JournalFixture().use { jf ->
                val appState = AppState(
                    profiles = config.profiles,
                    rules = config.rules,
                    settings = config.settings,
                    syncedFiles = config.syncedFiles,
                    logs = listOf(SyncLogEntry("l1", 1L, "keep", "me", true)),
                    transferDiagnostics = listOf(
                        TransferDiagnosticEntry(
                            timestampEpochMs = 1L,
                            ruleId = "r1",
                            relativePath = "a.txt",
                            direction = "UPLOAD",
                            outcome = "SUCCESS",
                            localBytes = 1L,
                            wireBytes = 1L,
                        ),
                    ),
                    runMetrics = listOf(SyncRunMetric(1L, "r1", "SUCCESS", uploaded = 1)),
                    localHashCache = emptyList(),
                    syncListingStates = mapOf("r1" to "{\"marker\":\"hidden\"}"),
                )
                assertEquals(config, appState.toConfigState())

                f.store.saveProfiles(listOf(p1))
                f.store.saveRules(listOf(r1))
                f.store.appendLog(SyncLogEntry("keep", 1L, "keep", "me", true))
                assertEquals(0L, f.store.currentJournalGeneration())
                // Journal has entries at generation 0. Simulate crash before any
                // best-effort journal clear: main Store import bumps generation.
                val seeded = journalStateWithEntry(configGeneration = 0L)
                assertTrue(jf.store.tryUpdate { seeded } is JournalUpdateResult.Committed)
                f.store.applyConfigImport { fresh ->
                    val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                        freshExisting = fresh,
                        opened = opened,
                        options = ImportOptions(mode = ImportMode.REPLACE),
                        preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                    )
                    applied.reencrypted.state to applied.result
                }
                assertEquals(1L, f.store.currentJournalGeneration())
                assertTrue(f.store.load().logs.any { it.id == "keep" })
                // Journal file still has generation 0 entries (no clear ran),
                // but reconciliation with main generation discards them.
                val stillStored = jf.store.load()
                assertEquals(0L, stillStored.configGeneration)
                assertTrue(stillStored.entries.isNotEmpty())
                val reconciled = TransferJournal.invalidateForGeneration(
                    stillStored,
                    f.store.currentJournalGeneration(),
                )
                assertEquals(1L, reconciled.configGeneration)
                assertTrue(reconciled.entries.isEmpty())
                assertTrue(reconciled.runs.isEmpty())

                // MERGE import also bumps and invalidates by generation.
                val committed = jf.store.tryUpdate { reconciled }
                assertTrue(committed is JournalUpdateResult.Committed)
                f.store.applyConfigImport { fresh ->
                    val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                        freshExisting = fresh,
                        opened = opened,
                        options = ImportOptions(
                            mode = ImportMode.MERGE,
                            conflictPolicy = MergeConflictPolicy.SKIP_EXISTING,
                        ),
                        preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                    )
                    applied.reencrypted.state to applied.result
                }
                assertEquals(2L, f.store.currentJournalGeneration())
                val afterMergeJournal = jf.store.load()
                assertEquals(1L, afterMergeJournal.configGeneration)
                val reconciledMerge = TransferJournal.invalidateForGeneration(
                    afterMergeJournal,
                    f.store.currentJournalGeneration(),
                )
                assertTrue(reconciledMerge.entries.isEmpty())
                assertEquals(2L, reconciledMerge.configGeneration)

                // Failed import aborts the edit before the generation bump and
                // leaves the journal state intact for the matching generation.
                assertTrue(jf.store.tryUpdate { reconciledMerge } is JournalUpdateResult.Committed)
                val beforeFail = f.store.currentJournalGeneration()
                try {
                    f.store.applyConfigImport<Unit> {
                        throw ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, "invalid")
                    }
                    throw AssertionError("expected import failure")
                } catch (_: ConfigArchiveException) {
                }
                assertEquals(beforeFail, f.store.currentJournalGeneration())
                assertEquals(reconciledMerge, jf.store.load())
                assertEquals(
                    reconciledMerge,
                    TransferJournal.invalidateForGeneration(
                        jf.store.load(),
                        f.store.currentJournalGeneration(),
                    ),
                )
            }
        }
    }

    // ---- atomic journal completion merge -----------------------------------

    @Test
    fun applyCompletionsInsertsUpdatesTombstonesRemovesAndMarksIntegrity() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            val r2 = rule("r2", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            val baselineA = record("r1", "a.txt", localUri = "content://doc/r1/a-old", localHash = hashB)
            val baselineB = record("r1", "b.txt", remoteEtag = "\"old-b\"", localHash = hashB)
            val otherRule = record("r2", "a.txt", localUri = "content://doc/r2/a")
            f.store.saveSyncedFiles(listOf(baselineA, baselineB, otherRule))
            val b1 = binding(r1, p1)

            // Insert new record.
            var result = f.store.applyJournalCompletions(
                ruleId = "r1",
                expectedBinding = b1,
                expectedGeneration = 0L,
                completions = listOf(
                    completion(
                        ruleId = "r1",
                        path = "new.txt",
                        direction = "DOWNLOAD",
                        localUri = "content://doc/r1/new",
                        remoteEtag = "\"new-etag\"",
                        localHash = hashA,
                    ),
                ),
            )
            assertEquals(JournalMergeStatus.APPLIED, result.status)
            assertEquals(0L, result.generation)
            assertEquals(1, result.inserted)
            assertEquals(1, result.changed)
            var records = f.store.load().syncedFiles
            val inserted = records.single { it.ruleId == "r1" && it.relativePath == "new.txt" }
            assertEquals("content://doc/r1/new", inserted.localUri)
            assertEquals("DOWNLOAD", inserted.direction)
            assertEquals(hashA, inserted.localHash)
            assertEquals("\"new-etag\"", inserted.remoteEtag)
            assertEquals(11L, inserted.localSize)
            assertEquals(700L, inserted.localModified)
            assertEquals(21L, inserted.remoteSize)
            assertEquals(800L, inserted.remoteModified)
            assertFalse(inserted.tombstone)
            assertFalse(inserted.integrityMismatch)

            // Update existing path: null localUri preserves existing localUri.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "a.txt",
                        localUri = null,
                        direction = "UPLOAD",
                        localSize = 99L,
                        remoteSize = 101L,
                        remoteEtag = "\"updated-a\"",
                        localHash = hashA,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            assertEquals(1, result.updated)
            records = f.store.load().syncedFiles
            val updatedA = records.single { it.ruleId == "r1" && it.relativePath == "a.txt" }
            assertEquals("content://doc/r1/a-old", updatedA.localUri)
            assertEquals(99L, updatedA.localSize)
            assertEquals("\"updated-a\"", updatedA.remoteEtag)
            assertEquals(hashA, updatedA.localHash)

            // Update with fresh localUri replaces it.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "a.txt",
                        localUri = "content://doc/r1/a-new",
                        localSize = 100L,
                        syncedAtEpochMs = now + 1_000L,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            records = f.store.load().syncedFiles
            assertEquals(
                "content://doc/r1/a-new",
                records.single { it.ruleId == "r1" && it.relativePath == "a.txt" }.localUri,
            )

            // Upsert with no localUri on absent path does not insert.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(completion(ruleId = "r1", path = "missing-local.txt", localUri = null)),
            )
            assertTrue(result.isApplied)
            assertEquals(0, result.changed)
            assertTrue(f.store.load().syncedFiles.none { it.relativePath == "missing-local.txt" })

            // Tombstone existing path preserves baseline fields.
            val beforeTombstone = f.store.load().syncedFiles
                .single { it.ruleId == "r1" && it.relativePath == "b.txt" }
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "b.txt",
                        direction = "UPLOAD",
                        localUri = null,
                        tombstone = true,
                        remoteEtag = null,
                        localHash = null,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            records = f.store.load().syncedFiles
            val tombstoned = records.single { it.ruleId == "r1" && it.relativePath == "b.txt" }
            assertTrue(tombstoned.tombstone)
            assertEquals(beforeTombstone.localUri, tombstoned.localUri)
            assertEquals(beforeTombstone.remoteEtag, tombstoned.remoteEtag)
            assertEquals(beforeTombstone.localHash, tombstoned.localHash)
            // Tombstone absent path is a no-op and never inserts a record.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(completion(ruleId = "r1", path = "ghost.txt", tombstone = true, localUri = null)),
            )
            assertTrue(result.isApplied)
            assertEquals(0, result.changed)
            assertTrue(f.store.load().syncedFiles.none { it.relativePath == "ghost.txt" })

            // Integrity marker on existing record preserves baseline fields.
            val beforeMarker = f.store.load().syncedFiles
                .single { it.ruleId == "r1" && it.relativePath == "a.txt" }
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "a.txt",
                        localUri = "content://doc/r1/a-fresh",
                        localSize = 50L,
                        localModified = 900L,
                        remoteSize = 55L,
                        integrityMismatch = true,
                        remoteEtag = "\"ignored\"",
                        localHash = null,
                        syncedAtEpochMs = now + 2_000L,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            records = f.store.load().syncedFiles
            val marker = records.single { it.ruleId == "r1" && it.relativePath == "a.txt" }
            assertTrue(marker.integrityMismatch)
            assertFalse(marker.tombstone)
            assertEquals("content://doc/r1/a-fresh", marker.localUri)
            assertEquals(beforeMarker.direction, marker.direction)
            assertEquals(beforeMarker.remoteEtag, marker.remoteEtag)
            assertEquals(beforeMarker.remoteModified, marker.remoteModified)
            assertEquals(beforeMarker.localHash, marker.localHash)
            assertEquals(50L, marker.localSize)
            assertEquals(900L, marker.localModified)
            assertEquals(55L, marker.remoteSize)

            // Integrity marker inserts when localUri available, no-op without.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "marker-new.txt",
                        localUri = "content://doc/r1/marker-new",
                        integrityMismatch = true,
                        remoteEtag = null,
                        localHash = null,
                        remoteSize = 0L,
                        localSize = 12L,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            records = f.store.load().syncedFiles
            val newMarker = records.single { it.ruleId == "r1" && it.relativePath == "marker-new.txt" }
            assertTrue(newMarker.integrityMismatch)
            // Explicit zero remote size is legitimate and stays 0 (not replaced
            // by localSize) matching engine marker insertion zero semantics.
            assertEquals(0L, newMarker.remoteSize)
            assertEquals("UPLOAD", newMarker.direction)
            assertEquals(0L, newMarker.remoteModified)
            assertEquals(null, newMarker.remoteEtag)
            assertEquals(null, newMarker.localHash)

            // Remove touches only the exact (rule, path) record.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion(
                        ruleId = "r1",
                        path = "marker-new.txt",
                        removed = true,
                        localUri = null,
                        syncedAtEpochMs = now + 1_000L,
                    ),
                ),
            )
            assertTrue(result.isApplied)
            assertEquals(1, result.removed)
            records = f.store.load().syncedFiles
            assertTrue(records.none { it.ruleId == "r1" && it.relativePath == "marker-new.txt" })
            assertTrue(records.any { it.ruleId == "r1" && it.relativePath == "b.txt" })
            assertTrue(records.any { it.ruleId == "r2" && it.relativePath == "a.txt" })
            assertEquals(
                otherRule.localUri,
                records.single { it.ruleId == "r2" && it.relativePath == "a.txt" }.localUri,
            )

            // Idempotent repeated batch yields identical records and no changes.
            val batch = listOf(
                completion(ruleId = "r1", path = "idem-insert.txt", localUri = "content://doc/r1/idem"),
                completion(
                    ruleId = "r1",
                    path = "a.txt",
                    localUri = "content://doc/r1/a-idem",
                    localSize = 77L,
                    syncedAtEpochMs = now + 3_000L,
                ),
                completion(ruleId = "r1", path = "b.txt", tombstone = true, localUri = null),
            )
            val first = f.store.applyJournalCompletions("r1", b1, 0L, batch)
            assertEquals(JournalMergeStatus.APPLIED, first.status)
            assertTrue(first.changed > 0)
            val afterFirst = f.store.load().syncedFiles
            val second = f.store.applyJournalCompletions("r1", b1, 0L, batch)
            assertEquals(JournalMergeStatus.APPLIED, second.status)
            assertEquals(0, second.changed)
            assertEquals(0, second.inserted)
            assertEquals(0, second.updated)
            assertEquals(0, second.removed)
            assertEquals(afterFirst, f.store.load().syncedFiles)
            // Other rule's records were never modified by any r1 completion.
            assertEquals(
                otherRule,
                f.store.load().syncedFiles.single { it.ruleId == "r2" && it.relativePath == "a.txt" },
            )
            // Generation was not modified by record merges.
            assertEquals(0L, f.store.currentJournalGeneration())
        }
    }

    @Test
    fun applyCompletionsDuplicateOrderingProtectedPathsAndMappingAreDeterministic() = runBlocking {
        // Pure mapping from verified journal entries.
        val uploadEntry = mkEntry(
            relativePath = "up.txt",
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                localSize = 10L,
                localModified = 500L,
                remoteSize = 20L,
                remoteModified = 600L,
                remoteEtag = "\"etag\"",
                localHash = hashA,
                checksumVerified = true,
            ),
        )
        val mapped = JournalMerge.completionsFromEntry(uploadEntry, localUri = "content://doc/up.txt")
        assertEquals(1, mapped.size)
        assertEquals("up.txt", mapped.single().relativePath)
        assertEquals("UPLOAD", mapped.single().direction)
        assertEquals("content://doc/up.txt", mapped.single().localUri)
        assertEquals(hashA, mapped.single().localHash)

        val expiryEntry = mkEntry(
            relativePath = "exp.txt",
            action = JournalAction.EXPIRY_DELETE,
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                tombstone = true,
                localSize = 10L,
            ),
        )
        assertTrue(JournalMerge.completionsFromEntry(expiryEntry).single().tombstone)

        val deleteEntry = mkEntry(
            relativePath = "del.txt",
            action = JournalAction.DELETE_LOCAL,
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                removedRelativePath = "del.txt",
            ),
        )
        val deleteCompletion = JournalMerge.completionsFromEntry(deleteEntry).single()
        assertTrue(deleteCompletion.removed)
        assertEquals("del.txt", deleteCompletion.relativePath)

        val integrityEntry = mkEntry(
            relativePath = "bad.txt",
            stage = JournalStage.INTEGRITY_MARKER,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                localSize = 10L,
                remoteSize = 20L,
                integrityMismatch = true,
            ),
            integrity = true,
            errorClass = JournalErrorClass.INTEGRITY_MISMATCH,
        )
        val integrityCompletion = JournalMerge.completionsFromEntry(
            integrityEntry,
            localUri = "content://doc/bad.txt",
        ).single()
        assertTrue(integrityCompletion.integrityMismatch)

        val conflictEntry = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_RESTORE,
            stage = JournalStage.VERIFIED_DONE,
            conflictStage = JournalConflictStage.DONE,
            conflictCopyRel = "docs/copy.txt",
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.DOWNLOAD,
                localSize = 11L,
                remoteSize = 22L,
            ),
            conflictCopyOutcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                localSize = 33L,
                remoteSize = 44L,
            ),
        )
        val conflictCompletions = JournalMerge.completionsFromEntry(
            conflictEntry,
            localUri = "content://doc/docs/conflict.txt",
            conflictCopyLocalUri = "content://doc/docs/copy.txt",
        )
        assertEquals(setOf("docs/conflict.txt", "docs/copy.txt"), conflictCompletions.map { it.relativePath }.toSet())
        // Non-terminal entries produce nothing.
        assertTrue(
            JournalMerge.completionsFromEntry(
                mkEntry(relativePath = "inflight.txt", stage = JournalStage.IN_FLIGHT),
            ).isEmpty(),
        )

        // Deterministic duplicate resolution independent of input order.
        val older = completion("r1", "dup.txt", syncedAtEpochMs = now - 10L, localSize = 1L)
        val newer = completion("r1", "dup.txt", syncedAtEpochMs = now, localSize = 2L)
        val pureBase = JournalMerge.apply(emptyList(), "r1", listOf(older, newer))
        val pureReversed = JournalMerge.apply(emptyList(), "r1", listOf(newer, older))
        assertEquals(pureBase.records, pureReversed.records)
        assertEquals(2L, pureBase.records.single().localSize)
        assertEquals(1, pureBase.applied)
        val sameTimeUpsert = completion("r1", "same.txt", syncedAtEpochMs = now, localSize = 1L)
        val sameTimeRemove = completion(
            "r1", "same.txt", syncedAtEpochMs = now, removed = true, localUri = null,
        )
        val sameTimeMarker = completion(
            "r1", "same.txt", syncedAtEpochMs = now, integrityMismatch = true, localUri = "content://doc/m",
        )
        val sameTimeTombstone = completion(
            "r1", "same.txt", syncedAtEpochMs = now, tombstone = true, localUri = null,
        )
        val orderedA = JournalMerge.apply(
            listOf(record("r1", "same.txt")),
            "r1",
            listOf(sameTimeUpsert, sameTimeRemove, sameTimeMarker, sameTimeTombstone),
        )
        val orderedB = JournalMerge.apply(
            listOf(record("r1", "same.txt")),
            "r1",
            listOf(sameTimeTombstone, sameTimeMarker, sameTimeRemove, sameTimeUpsert),
        )
        assertEquals(orderedA.records, orderedB.records)
        assertTrue(orderedA.records.single().integrityMismatch)
        // Foreign rule and invalid completions never touch records.
        val foreign = JournalMerge.apply(
            listOf(record("r1", "a.txt"), record("r2", "a.txt")),
            "r1",
            listOf(
                completion("r2", "a.txt", removed = true),
                JournalCompletion("r1", "a.txt", now, localSize = -1L),
            ),
        )
        assertEquals(2, foreign.records.size)
        assertEquals(2, foreign.rejected)
        assertEquals(0, foreign.changed)

        // Store-level duplicate batch is idempotent/deterministic and
        // protected paths are skipped preserving their baseline.
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record("r1", "same.txt"), record("r1", "protected.txt")))
            val b1 = binding(r1, p1)
            var result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(sameTimeUpsert, sameTimeRemove, sameTimeMarker, sameTimeTombstone, older, newer),
            )
            assertEquals(JournalMergeStatus.APPLIED, result.status)
            assertEquals(2, result.applied)
            assertTrue(
                f.store.load().syncedFiles.single { it.relativePath == "same.txt" }.integrityMismatch,
            )
            assertEquals(
                2L,
                f.store.load().syncedFiles.single { it.relativePath == "dup.txt" }.localSize,
            )
            val beforeProtected = f.store.load().syncedFiles
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(completion("r1", "protected.txt", removed = true, localUri = null)),
                protectedPaths = setOf("protected.txt"),
            )
            assertEquals(JournalMergeStatus.APPLIED, result.status)
            assertEquals(0, result.changed)
            assertEquals(1, result.rejected)
            assertEquals(beforeProtected, f.store.load().syncedFiles)
            // Invalid completion rejects the whole batch with no writes.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(
                    completion("r1", "valid.txt"),
                    JournalCompletion("r1", "bad.txt", now, localSize = -1L),
                ),
            )
            assertEquals(JournalMergeStatus.INVALID_COMPLETIONS, result.status)
            assertEquals(beforeProtected, f.store.load().syncedFiles)
            // Foreign rule completion rejects the whole batch with no writes.
            result = f.store.applyJournalCompletions(
                "r1", b1, 0L,
                listOf(completion("r2", "a.txt")),
            )
            assertEquals(JournalMergeStatus.INVALID_COMPLETIONS, result.status)
            assertEquals(beforeProtected, f.store.load().syncedFiles)
        }
    }

    @Test
    fun applyCompletionsRejectsStaleGenerationMissingDisabledOrChangedRuleAndCorruptSynced() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val baseRecords = listOf(record("r1", "a.txt"))
            f.store.saveSyncedFiles(baseRecords)
            val b1 = binding(r1, p1)
            val c = completion("r1", "new.txt")

            // Stale generation: no writes.
            var result = f.store.applyJournalCompletions("r1", b1, 1L, listOf(c))
            assertEquals(JournalMergeStatus.STALE_GENERATION, result.status)
            assertEquals(0L, result.generation)
            assertEquals(1, result.rejected)
            assertEquals(baseRecords, f.store.load().syncedFiles)

            // Missing rule (fresh binding + generation required).
            val missingBinding = binding(rule("missing"), p1)
            result = f.store.applyJournalCompletions("missing", missingBinding, 0L, listOf(c))
            assertEquals(JournalMergeStatus.RULE_MISSING, result.status)
            assertEquals(baseRecords, f.store.load().syncedFiles)

            // Identity mismatch variants.
            result = f.store.applyJournalCompletions(
                "r1",
                b1.copy(bindingHash = "e".repeat(32)),
                0L,
                listOf(c),
            )
            assertEquals(JournalMergeStatus.IDENTITY_MISMATCH, result.status)
            result = f.store.applyJournalCompletions(
                "r1",
                b1.copy(profileId = "other"),
                0L,
                listOf(c),
            )
            assertEquals(JournalMergeStatus.IDENTITY_MISMATCH, result.status)
            result = f.store.applyJournalCompletions(
                "r1",
                b1,
                0L,
                listOf(c),
                ruleMatches = { _, _ -> false },
            )
            assertEquals(JournalMergeStatus.IDENTITY_MISMATCH, result.status)
            assertEquals(baseRecords, f.store.load().syncedFiles)

            // Disable rule (bumps generation) -> matching generation/binding
            // still rejects disabled rule with no writes.
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") it.copy(enabled = false) else it }) to synced
            }
            val genAfterDisable = f.store.currentJournalGeneration()
            assertEquals(1L, genAfterDisable)
            val disabledRule = f.store.load().rules.single()
            val disabledBinding = binding(disabledRule, p1)
            result = f.store.applyJournalCompletions(
                "r1", disabledBinding, genAfterDisable, listOf(c),
            )
            assertEquals(JournalMergeStatus.RULE_DISABLED, result.status)
            assertEquals(baseRecords, f.store.load().syncedFiles)

            // Re-enable, then account change makes old binding+generation stale.
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") it.copy(enabled = true) else it }) to synced
            }
            val genBeforeAccount = f.store.currentJournalGeneration()
            val enabledBinding = binding(f.store.load().rules.single(), p1)
            f.store.updateProfiles { profiles ->
                profiles.map { if (it.id == "p1") it.copy(username = "changed") else it }
            }
            val genAfterAccount = f.store.currentJournalGeneration()
            assertEquals(genBeforeAccount + 1, genAfterAccount)
            result = f.store.applyJournalCompletions(
                "r1", enabledBinding, genBeforeAccount, listOf(c),
            )
            assertEquals(JournalMergeStatus.STALE_GENERATION, result.status)
            assertEquals(genAfterAccount, result.generation)
            // Null expected generation is rejected fail-closed (S3/S4 must
            // always pass both fresh binding AND generation).
            result = f.store.applyJournalCompletions("r1", enabledBinding, null, listOf(c))
            assertEquals(JournalMergeStatus.INVALID_REQUEST, result.status)
            // Null expected binding is likewise rejected even with matching gene.
            result = f.store.applyJournalCompletions(
                "r1", null, genAfterAccount, listOf(c),
            )
            assertEquals(JournalMergeStatus.INVALID_REQUEST, result.status)
            // Negative sentinel is treated as stale/error and never matches 0.
            result = f.store.applyJournalCompletions(
                "r1", enabledBinding, TransferJournal.CONFIG_GENERATION_UNAVAILABLE, listOf(c),
            )
            assertEquals(JournalMergeStatus.STALE_GENERATION, result.status)
            assertEquals(baseRecords, f.store.load().syncedFiles)

            // Corrupt synced raw is backed up fail-closed and never overwritten.
            f.dataStore.edit { prefs -> prefs[f.syncedKey] = "{corrupt-synced" }
            val currentRule = f.store.load().rules.single()
            val currentProfile = f.store.load().profiles.single()
            result = f.store.applyJournalCompletions(
                "r1",
                binding(currentRule, currentProfile),
                genAfterAccount,
                listOf(completion("r1", "never.txt")),
            )
            assertEquals(JournalMergeStatus.CORRUPT_SYNCED, result.status)
            assertEquals("{corrupt-synced", f.store.corruptBackup("sync records"))
            assertEquals("{corrupt-synced", f.dataStore.data.first()[f.syncedKey])
            // Raw preference still corrupt (not overwritten by empty records);
            // load reports the corrupt collection.
            assertTrue("sync records" in f.store.load().corruptKeys)
        }
    }

    @Test
    fun applyCompletionsConcurrentUiEditsArePreserved() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            val r2 = rule("r2", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSyncedFiles(listOf(record("r1", "base.txt")))
            val b1 = binding(r1, p1)
            val count = 12
            val jobs = (0 until count).map { i ->
                async(Dispatchers.IO) {
                    if (i % 2 == 0) {
                        // Simulated UI/engine edit on another rule/path.
                        f.store.updateSynced { records ->
                            records + record("r2", "ui-$i.txt")
                        }
                    } else {
                        val result = f.store.applyJournalCompletions(
                            "r1", b1, 0L,
                            listOf(
                                completion(
                                    "r1",
                                    "journal-$i.txt",
                                    localUri = "content://doc/r1/journal-$i.txt",
                                ),
                            ),
                        )
                        assertEquals(JournalMergeStatus.APPLIED, result.status)
                    }
                }
            } + async(Dispatchers.IO) {
                // Concurrent rule rename on the unrelated rule (no generation bump).
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r2") it.copy(name = "Renamed R2") else it }) to synced
                }
            }
            jobs.awaitAll()
            val state = f.store.load()
            assertEquals("Renamed R2", state.rules.single { it.id == "r2" }.name)
            assertTrue(state.syncedFiles.any { it.ruleId == "r1" && it.relativePath == "base.txt" })
            for (i in 0 until count step 2) {
                assertTrue(state.syncedFiles.any { it.relativePath == "ui-$i.txt" })
            }
            for (i in 1 until count step 2) {
                assertTrue(state.syncedFiles.any { it.ruleId == "r1" && it.relativePath == "journal-$i.txt" })
            }
            assertEquals(0L, f.store.currentJournalGeneration())
        }
    }

    @Test
    fun inMemoryFakeParityAndDefaultSyncStoreFailSafeMethods() = runBlocking {
        val p1 = profile()
        val r1 = rule("r1")
        val r2 = rule("r2", remotePath = "sync2")
        val initial = listOf(
            record("r1", "a.txt"),
            record("r1", "b.txt"),
            record("r2", "a.txt"),
        )
        val b1 = binding(r1, p1)
        val batch = listOf(
            completion("r1", "new.txt", localUri = "content://doc/r1/new"),
            completion("r1", "a.txt", localUri = null, localSize = 42L),
            completion("r1", "b.txt", tombstone = true, localUri = null),
            completion("r1", "r2only.txt", removed = true, localUri = null),
        )

        StoreFixture().use { f ->
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSyncedFiles(initial)
            val real = f.store.applyJournalCompletions("r1", b1, 0L, batch)
            val realRecords = f.store.load().syncedFiles

            val fake = InMemorySyncStore(
                AppState(
                    profiles = listOf(p1),
                    rules = listOf(r1, r2),
                    syncedFiles = initial,
                ),
            )
            fake.journalGeneration = 0L
            val fakeResult = fake.applyJournalCompletions("r1", b1, 0L, batch)
            assertEquals(real.status, fakeResult.status)
            assertEquals(real.generation, fakeResult.generation)
            assertEquals(real.applied, fakeResult.applied)
            assertEquals(real.changed, fakeResult.changed)
            assertEquals(real.inserted, fakeResult.inserted)
            assertEquals(real.updated, fakeResult.updated)
            assertEquals(real.removed, fakeResult.removed)
            assertEquals(real.rejected, fakeResult.rejected)
            assertEquals(realRecords, fake.state.syncedFiles)
            assertEquals(0L, fake.currentJournalGeneration())

            // Parity for rejection statuses too.
            assertEquals(
                JournalMergeStatus.STALE_GENERATION,
                fake.applyJournalCompletions("r1", b1, 1L, batch).status,
            )
            assertEquals(
                JournalMergeStatus.RULE_MISSING,
                fake.applyJournalCompletions(
                    "missing", binding(rule("missing"), p1), 0L, batch,
                ).status,
            )
            assertEquals(
                JournalMergeStatus.INVALID_REQUEST,
                fake.applyJournalCompletions("r1", null, 0L, batch).status,
            )
            assertEquals(
                JournalMergeStatus.INVALID_REQUEST,
                fake.applyJournalCompletions("r1", b1, null, batch).status,
            )
            assertEquals(
                JournalMergeStatus.STALE_GENERATION,
                fake.applyJournalCompletions(
                    "r1", b1, TransferJournal.CONFIG_GENERATION_UNAVAILABLE, batch,
                ).status,
            )
            assertEquals(
                JournalMergeStatus.IDENTITY_MISMATCH,
                fake.applyJournalCompletions(
                    "r1", b1.copy(bindingHash = "f".repeat(32)), 0L, batch,
                ).status,
            )
            assertEquals(
                JournalMergeStatus.INVALID_COMPLETIONS,
                fake.applyJournalCompletions(
                    "r1", b1, 0L,
                    listOf(JournalCompletion("r1", "bad.txt", now, localSize = -1L)),
                ).status,
            )
            // Fake disabled rule status.
            fake.state = fake.state.copy(
                rules = fake.state.rules.map { if (it.id == "r1") it.copy(enabled = false) else it },
            )
            assertEquals(
                JournalMergeStatus.RULE_DISABLED,
                fake.applyJournalCompletions("r1", b1, 0L, batch).status,
            )
        }

        // Minimal SyncStore implementation using interface defaults compiles and fails safe.
        val minimal = object : SyncStore {
            override suspend fun load(): AppState = AppState(profiles = listOf(p1), rules = listOf(r1))
            override suspend fun updateSynced(
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): List<SyncedFileRecord> = transform(emptyList())
            override suspend fun updateSyncedIfRule(
                ruleId: String,
                ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): Boolean = false
            override suspend fun appendLog(entry: SyncLogEntry) {}
        }
        assertEquals(0L, minimal.currentJournalGeneration())
        val result = minimal.applyJournalCompletions(
            "r1", b1, 0L, listOf(completion("r1", "x.txt")),
        )
        assertEquals(JournalMergeStatus.UNSUPPORTED, result.status)
        assertFalse(result.isApplied)
        assertEquals(0, result.inserted)
    }

    @Test
    fun staleOlderEqualAndNewerUpsertsPreserveOrClearProtectionSafely() {
        val markerBaseline = record(
            "r1", "marker.txt",
            localUri = "content://doc/r1/marker-old",
            localSize = 10L,
            remoteSize = 20L,
            remoteEtag = "\"old-marker\"",
            localHash = hashB,
            integrityMismatch = true,
            syncedAtEpochMs = now,
        )
        val older = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now - 1L,
            localUri = "content://doc/r1/stale",
            localSize = 99L,
            remoteSize = 101L,
            remoteEtag = "\"stale\"",
            localHash = hashA,
        )
        val equal = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now,
            localUri = "content://doc/r1/tie",
            localSize = 98L,
            remoteSize = 100L,
            remoteEtag = "\"tie\"",
            localHash = hashA,
        )
        val newer = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now + 1L,
            localUri = "content://doc/r1/newer",
            localSize = 30L,
            localModified = 700L,
            remoteSize = 40L,
            remoteModified = 800L,
            remoteEtag = "\"newer\"",
            localHash = hashA,
        )

        // Older completion over integrity marker: no mutation at all.
        val staleMarker = JournalMerge.apply(listOf(markerBaseline), "r1", listOf(older))
        assertEquals(1, staleMarker.applied)
        assertEquals(0, staleMarker.changed)
        assertEquals(0, staleMarker.updated)
        assertEquals(0, staleMarker.rejected)
        assertEquals(markerBaseline, staleMarker.records.single())

        // Equal timestamp tie fail-safe preserves protection AND baseline.
        val tieMarker = JournalMerge.apply(listOf(markerBaseline), "r1", listOf(equal))
        assertEquals(1, tieMarker.applied)
        assertEquals(0, tieMarker.changed)
        assertEquals(markerBaseline, tieMarker.records.single())

        // Planner safety implication: protected marker still forces conflict,
        // never a silent baseline/upload/download.
        val protectedRecord = staleMarker.records.single()
        val plan = Planner.plan(
            mode = SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("marker.txt", 10L, 500L)),
            remotes = listOf(RemoteEntry("marker.txt", 20L, 600L, etag = "\"old-marker\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("marker.txt" to protectedRecord),
            propagateEdits = true,
            propagateDeletions = true,
        )
        assertTrue("marker path must remain a conflict", "marker.txt" in plan.conflicts)
        assertTrue(plan.uploads.isEmpty() && plan.downloads.isEmpty() && plan.deleteLocals.isEmpty())

        // Strictly newer clean transfer completion replaces and clears marker.
        val refreshed = JournalMerge.apply(listOf(markerBaseline), "r1", listOf(newer))
        assertEquals(1, refreshed.changed)
        assertEquals(1, refreshed.updated)
        val clean = refreshed.records.single()
        assertFalse(clean.integrityMismatch)
        assertFalse(clean.tombstone)
        assertEquals("content://doc/r1/newer", clean.localUri)
        assertEquals(now + 1L, clean.syncedAtEpochMs)
        assertEquals(30L, clean.localSize)
        assertEquals(700L, clean.localModified)
        assertEquals(40L, clean.remoteSize)
        assertEquals(800L, clean.remoteModified)
        assertEquals("\"newer\"", clean.remoteEtag)
        assertEquals(hashA, clean.localHash)
        // Idempotent re-apply of the same newer completion is a no-op.
        val reapply = JournalMerge.apply(refreshed.records, "r1", listOf(newer))
        assertEquals(0, reapply.changed)
        assertEquals(refreshed.records, reapply.records)

        // Tombstone protection: older/equal upserts preserve tombstone;
        // tombstone timestamp advances so a timestamp between old baseline and
        // tombstone event cannot clear it either.
        val tombOld = record(
            "r1", "tomb.txt",
            localUri = "content://doc/r1/tomb",
            integrityMismatch = false,
            tombstone = false,
            syncedAtEpochMs = now,
        )
        val tombEvent = completion(
            "r1", "tomb.txt",
            syncedAtEpochMs = now + 100L,
            localUri = null,
            tombstone = true,
        )
        val tombstoned = JournalMerge.apply(listOf(tombOld), "r1", listOf(tombEvent))
        assertTrue(tombstoned.records.single().tombstone)
        assertEquals(now + 100L, tombstoned.records.single().syncedAtEpochMs)
        val between = completion(
            "r1", "tomb.txt",
            syncedAtEpochMs = now + 50L,
            localUri = "content://doc/r1/tomb-between",
            localSize = 1L,
        )
        val afterBetween = JournalMerge.apply(tombstoned.records, "r1", listOf(between))
        assertEquals(0, afterBetween.changed)
        assertTrue(afterBetween.records.single().tombstone)
        assertEquals(tombstoned.records.single(), afterBetween.records.single())
        val tieTomb = completion(
            "r1", "tomb.txt",
            syncedAtEpochMs = now + 100L,
            localUri = "content://doc/r1/tomb-tie",
            localSize = 2L,
        )
        val afterTie = JournalMerge.apply(tombstoned.records, "r1", listOf(tieTomb))
        assertEquals(0, afterTie.changed)
        assertTrue(afterTie.records.single().tombstone)
        val clearTomb = completion(
            "r1", "tomb.txt",
            syncedAtEpochMs = now + 300L,
            localUri = "content://doc/r1/tomb-new",
            localSize = 3L,
            remoteSize = 4L,
        )
        val cleared = JournalMerge.apply(tombstoned.records, "r1", listOf(clearTomb))
        assertFalse(cleared.records.single().tombstone)
        assertEquals("content://doc/r1/tomb-new", cleared.records.single().localUri)

        // Newer baseline record: older/equal upserts never overwrite metadata.
        val newerRecord = record(
            "r1", "newer.txt",
            localUri = "content://doc/r1/newer-rec",
            localSize = 42L,
            remoteSize = 43L,
            remoteEtag = "\"newer-rec\"",
            localHash = hashB,
            syncedAtEpochMs = now + 100L,
        )
        val olderUpsert = completion(
            "r1", "newer.txt",
            syncedAtEpochMs = now + 50L,
            localUri = "content://doc/r1/old",
            localSize = 1L,
            remoteSize = 2L,
            remoteEtag = "\"old\"",
            localHash = hashA,
        )
        val equalUpsert = completion(
            "r1", "newer.txt",
            syncedAtEpochMs = now + 100L,
            localUri = "content://doc/r1/equal",
            localSize = 7L,
            remoteSize = 8L,
            remoteEtag = "\"equal\"",
            localHash = hashA,
        )
        val olderResult = JournalMerge.apply(listOf(newerRecord), "r1", listOf(olderUpsert))
        assertEquals(0, olderResult.changed)
        assertEquals(newerRecord, olderResult.records.single())
        val equalResult = JournalMerge.apply(listOf(newerRecord), "r1", listOf(equalUpsert))
        assertEquals(0, equalResult.changed)
        assertEquals(newerRecord, equalResult.records.single())

        // Removal guard: older/equal removal never clears marker/tombstone.
        val removalOlder = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now - 1L,
            localUri = null,
            removed = true,
        )
        val removalTie = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now,
            localUri = null,
            removed = true,
        )
        assertEquals(markerBaseline, JournalMerge.apply(listOf(markerBaseline), "r1", listOf(removalOlder)).records.single())
        assertEquals(markerBaseline, JournalMerge.apply(listOf(markerBaseline), "r1", listOf(removalTie)).records.single())
        val removalTieTomb = completion(
            "r1", "tomb.txt",
            syncedAtEpochMs = now + 100L,
            localUri = null,
            removed = true,
        )
        assertEquals(
            tombstoned.records.single(),
            JournalMerge.apply(tombstoned.records, "r1", listOf(removalTieTomb)).records.single(),
        )
        val removalNewer = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now + 1L,
            localUri = null,
            removed = true,
        )
        val removed = JournalMerge.apply(listOf(markerBaseline), "r1", listOf(removalNewer))
        assertEquals(1, removed.removed)
        assertEquals(1, removed.changed)
        assertTrue(removed.records.isEmpty())
    }

    @Test
    fun integrityMarkerMatchesEngineFieldSemanticsAndZeroSize() {
        val existing = SyncedFileRecord(
            localUri = "content://doc/r1/old",
            ruleId = "r1",
            relativePath = "marker.txt",
            syncedAtEpochMs = now,
            direction = "DOWNLOAD",
            localSize = 10L,
            localModified = 500L,
            remoteSize = 20L,
            tombstone = false,
            remoteModified = 600L,
            remoteEtag = "\"old\"",
            localHash = hashB,
            integrityMismatch = false,
        )
        // Null/unknown local metadata and all remote baseline fields preserved;
        // remote fields supplied by marker are ignored like engine marker.
        val markerUnknown = JournalCompletion(
            ruleId = "r1",
            relativePath = "marker.txt",
            syncedAtEpochMs = now + 1L,
            direction = "UPLOAD",
            localUri = "content://doc/r1/fresh",
            localSize = null,
            localModified = null,
            remoteSize = null,
            remoteModified = 999L,
            remoteEtag = "\"ignored\"",
            localHash = hashA,
            integrityMismatch = true,
        )
        val updatedUnknown = JournalMerge.apply(listOf(existing), "r1", listOf(markerUnknown))
        val marker = updatedUnknown.records.single()
        assertTrue(marker.integrityMismatch)
        assertFalse(marker.tombstone)
        assertEquals("DOWNLOAD", marker.direction)
        assertEquals("content://doc/r1/fresh", marker.localUri)
        assertEquals(10L, marker.localSize)
        assertEquals(500L, marker.localModified)
        assertEquals(20L, marker.remoteSize)
        assertEquals(600L, marker.remoteModified)
        assertEquals("\"old\"", marker.remoteEtag)
        assertEquals(hashB, marker.localHash)
        assertEquals(now + 1L, marker.syncedAtEpochMs)

        // Zero-byte local and remote sizes are legitimate; modified timestamp
        // 0 is the existing "unknown" convention and preserves the old value.
        val markerZero = markerUnknown.copy(
            syncedAtEpochMs = now + 2L,
            localSize = 0L,
            localModified = 0L,
            remoteSize = 0L,
        )
        val zero = JournalMerge.apply(listOf(existing), "r1", listOf(markerZero)).records.single()
        assertEquals(0L, zero.localSize)
        assertEquals(500L, zero.localModified)
        assertEquals(0L, zero.remoteSize)
        assertEquals(600L, zero.remoteModified)
        assertEquals("\"old\"", zero.remoteEtag)
        assertEquals(hashB, zero.localHash)
        assertTrue(zero.integrityMismatch)

        // New marker insertion mirrors engine: UPLOAD, 0/null remote baseline,
        // explicit zero remote size stays 0, null remote falls back to local.
        val insertZeroRemote = JournalCompletion(
            ruleId = "r1",
            relativePath = "zero-remote.txt",
            syncedAtEpochMs = now,
            direction = "DOWNLOAD",
            localUri = "content://doc/r1/zero-remote",
            localSize = 7L,
            localModified = 321L,
            remoteSize = 0L,
            remoteModified = 999L,
            remoteEtag = "\"ignored\"",
            localHash = hashA,
            integrityMismatch = true,
        )
        val inserted = JournalMerge.apply(emptyList(), "r1", listOf(insertZeroRemote)).records.single()
        assertEquals("UPLOAD", inserted.direction)
        assertEquals(7L, inserted.localSize)
        assertEquals(321L, inserted.localModified)
        assertEquals(0L, inserted.remoteSize)
        assertEquals(0L, inserted.remoteModified)
        assertEquals(null, inserted.remoteEtag)
        assertEquals(null, inserted.localHash)
        assertTrue(inserted.integrityMismatch)
        assertFalse(inserted.tombstone)

        val insertZeroLocal = insertZeroRemote.copy(
            relativePath = "zero-local.txt",
            localSize = 0L,
            remoteSize = null,
        )
        val zeroLocal = JournalMerge.apply(emptyList(), "r1", listOf(insertZeroLocal)).records.single()
        assertEquals(0L, zeroLocal.localSize)
        assertEquals(0L, zeroLocal.remoteSize)
        assertEquals("UPLOAD", zeroLocal.direction)
        assertEquals(0L, zeroLocal.remoteModified)
        assertEquals(null, zeroLocal.remoteEtag)
        assertEquals(null, zeroLocal.localHash)

        val insertFallback = insertZeroRemote.copy(
            relativePath = "fallback.txt",
            localSize = 9L,
            remoteSize = null,
        )
        val fallback = JournalMerge.apply(emptyList(), "r1", listOf(insertFallback)).records.single()
        assertEquals(9L, fallback.remoteSize)

        // Markers are protection-increasing: equal AND newer markers preserve
        // an existing tombstone while setting integrityMismatch (no protection
        // flag is ever cleared by a marker/tombstone completion).
        val tombRecord = existing.copy(tombstone = true, syncedAtEpochMs = now)
        val newerMarker = markerZero.copy(syncedAtEpochMs = now + 5L)
        val replaced = JournalMerge.apply(listOf(tombRecord), "r1", listOf(newerMarker)).records.single()
        assertTrue(replaced.tombstone)
        assertTrue(replaced.integrityMismatch)
        assertEquals(now + 5L, replaced.syncedAtEpochMs)
        val tieMarkerCompletion = markerZero.copy(syncedAtEpochMs = now)
        val tie = JournalMerge.apply(listOf(tombRecord), "r1", listOf(tieMarkerCompletion)).records.single()
        assertTrue(tie.tombstone)
        assertTrue(tie.integrityMismatch)
        assertEquals(now, tie.syncedAtEpochMs)
        // Repeated/older markers preserve tombstone and are idempotent.
        val olderMarker = markerZero.copy(syncedAtEpochMs = now - 1L)
        val older = JournalMerge.apply(listOf(tombRecord), "r1", listOf(olderMarker)).records.single()
        assertEquals(tombRecord, older)
        val reapply = JournalMerge.apply(listOf(replaced), "r1", listOf(newerMarker)).records.single()
        assertEquals(replaced, reapply)
        // A strictly newer clean transfer completion can still clear both.
        val newerClean = completion(
            "r1", "marker.txt",
            syncedAtEpochMs = now + 10L,
            localUri = "content://doc/r1/clean-after-tomb-marker",
            localSize = 8L,
            remoteSize = 9L,
        )
        val cleaned = JournalMerge.apply(listOf(replaced), "r1", listOf(newerClean)).records.single()
        assertFalse(cleaned.tombstone)
        assertFalse(cleaned.integrityMismatch)
    }

    @Test
    fun completionValidationBoundariesAndApplyBatchCap() = runBlocking {
        val base = completion("r1", "ok.txt", syncedAtEpochMs = 100L)
        assertTrue(JournalMerge.isValidCompletion(base))
        assertTrue(
            JournalMerge.isValidCompletion(
                base.copy(
                    ruleId = "r".repeat(128),
                    relativePath = "a".repeat(512),
                    localUri = "content://doc/boundary",
                    remoteEtag = null,
                ),
            ),
        )
        assertTrue(JournalMerge.isValidCompletion(base.copy(direction = "DOWNLOAD")))
        assertTrue(JournalMerge.isValidCompletion(base.copy(direction = "BASELINE")))
        assertTrue(JournalMerge.isValidCompletion(base.copy(localUri = "u".repeat(4096))))
        assertTrue(JournalMerge.isValidCompletion(base.copy(remoteEtag = "e".repeat(512))))
        assertTrue(JournalMerge.isValidCompletion(base.copy(localHash = hashB)))
        assertTrue(JournalMerge.isValidCompletion(base.copy(localSize = 0L, remoteSize = 0L)))
        assertTrue(JournalMerge.isValidCompletion(base.copy(localSize = null, remoteSize = null)))
        assertTrue(JournalMerge.isValidCompletion(base.copy(removed = true, localUri = null)))

        val invalid = listOf(
            base.copy(ruleId = ""),
            base.copy(ruleId = "bad id"),
            base.copy(ruleId = "r".repeat(129)),
            base.copy(ruleId = "bad\u0001id"),
            base.copy(relativePath = ""),
            base.copy(relativePath = "/absolute.txt"),
            base.copy(relativePath = "../escape.txt"),
            base.copy(relativePath = "a//b.txt"),
            base.copy(relativePath = "bad\u0001path"),
            base.copy(relativePath = "a".repeat(513)),
            base.copy(direction = "DELETE"),
            base.copy(syncedAtEpochMs = -1L),
            base.copy(localSize = -1L),
            base.copy(localModified = -1L),
            base.copy(remoteSize = -1L),
            base.copy(remoteModified = -1L),
            base.copy(removed = true, tombstone = true),
            base.copy(tombstone = true, integrityMismatch = true),
            base.copy(removed = true, tombstone = true, integrityMismatch = true),
            base.copy(localUri = " "),
            base.copy(localUri = "bad\u0001uri"),
            base.copy(localUri = "u".repeat(4097)),
            base.copy(localUri = "bad\uD800uri"),
            base.copy(remoteEtag = " "),
            base.copy(remoteEtag = "bad\u0001etag"),
            base.copy(remoteEtag = "e".repeat(513)),
            base.copy(remoteEtag = "https://evil.example/file"),
            base.copy(localHash = "A".repeat(64)),
            base.copy(localHash = "a".repeat(63)),
            base.copy(localHash = "a".repeat(65)),
            base.copy(localHash = "g".repeat(64)),
        )
        invalid.forEachIndexed { index, value ->
            assertFalse("invalid case $index must be rejected: $value", JournalMerge.isValidCompletion(value))
        }

        val maxValid = (0 until JournalMerge.MAX_COMPLETIONS).map { i ->
            completion("r1", "cap-$i.txt", syncedAtEpochMs = 1_000L + i)
        }
        assertEquals(256, JournalMerge.MAX_COMPLETIONS)
        assertTrue(JournalMerge.areValidForRule("r1", maxValid))
        val accepted = JournalMerge.apply(emptyList(), "r1", maxValid)
        assertEquals(256, accepted.applied)
        assertEquals(256, accepted.inserted)
        assertEquals(256, accepted.changed)
        assertEquals(0, accepted.rejected)
        assertEquals(256, accepted.records.size)

        val tooMany = maxValid + completion("r1", "cap-extra.txt", syncedAtEpochMs = 2_000L)
        assertEquals(257, tooMany.size)
        assertFalse(JournalMerge.areValidForRule("r1", tooMany))
        val recordsBefore = listOf(record("r1", "keep.txt"))
        val rejected = JournalMerge.apply(recordsBefore, "r1", tooMany)
        assertEquals(0, rejected.applied)
        assertEquals(0, rejected.changed)
        assertEquals(0, rejected.inserted)
        assertEquals(257, rejected.rejected)
        assertEquals(recordsBefore, rejected.records)

        // Store-level oversized batch rejects the whole call without writes.
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
            val result = f.store.applyJournalCompletions(
                "r1", binding(r1, p1), 0L, tooMany,
            )
            assertEquals(JournalMergeStatus.INVALID_COMPLETIONS, result.status)
            assertEquals(257, result.rejected)
            assertEquals(listOf(record("r1", "keep.txt")), f.store.load().syncedFiles)
        }
    }

    @Test
    fun bindingFromRunConflictCopyMappingAndEntryCoverage() {
        val p1 = profile()
        val r1 = rule("r1")
        val expected = binding(r1, p1)
        val run = mkRun(bindingHash = expected.bindingHash)
            .copy(ruleIdentityScope = expected.identityScope)
        val fromRun = JournalRuleBinding.fromRun(run)
        assertEquals(expected, fromRun)
        assertTrue(fromRun.matches(r1, p1))
        assertFalse(fromRun.matches(r1, p1.copy(auth = WebDavAuth.DIGEST)))
        assertFalse(fromRun.matches(r1.copy(remotePath = "changed"), p1))

        val conflictEntry = mkEntry(
            relativePath = "docs/canonical.txt",
            action = JournalAction.CONFLICT_RESTORE,
            stage = JournalStage.VERIFIED_DONE,
            conflictStage = JournalConflictStage.DONE,
            conflictCopyRel = "docs/copy.txt",
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.DOWNLOAD,
                localSize = 11L,
                remoteSize = 22L,
            ),
            conflictCopyOutcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                localSize = 33L,
                remoteSize = 44L,
            ),
        )
        // Missing local URIs still map both paths but never insert new records.
        val noUris = JournalMerge.completionsFromEntry(
            conflictEntry,
            localUri = null,
            conflictCopyLocalUri = null,
        )
        assertEquals(listOf("docs/copy.txt", "docs/canonical.txt"), noUris.map { it.relativePath })
        assertTrue(noUris.all { it.localUri == null })
        val noUriInsert = JournalMerge.apply(emptyList(), "r1", noUris)
        assertEquals(0, noUriInsert.changed)
        assertTrue(noUriInsert.records.isEmpty())
        // Existing records can still be updated without changing local URIs.
        val existingCanonical = record("r1", "docs/canonical.txt", localUri = "content://doc/canonical")
        val existingCopy = record("r1", "docs/copy.txt", localUri = "content://doc/copy")
        val noUriUpdate = JournalMerge.apply(
            listOf(existingCanonical, existingCopy), "r1", noUris,
        )
        assertEquals(2, noUriUpdate.updated)
        assertEquals(
            "content://doc/canonical",
            noUriUpdate.records.single { it.relativePath == "docs/canonical.txt" }.localUri,
        )
        assertEquals(
            "content://doc/copy",
            noUriUpdate.records.single { it.relativePath == "docs/copy.txt" }.localUri,
        )

        // Missing conflict-copy outcome maps only the canonical completion.
        val missingCopyOutcome = conflictEntry.copy(conflictCopyOutcome = null)
        assertEquals(
            listOf("docs/canonical.txt"),
            JournalMerge.completionsFromEntry(missingCopyOutcome, localUri = "content://doc/c")
                .map { it.relativePath },
        )

        // VERIFIED_DONE download mapping and missing localUri update-only.
        val downloadEntry = mkEntry(
            relativePath = "down.txt",
            action = JournalAction.DOWNLOAD,
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.DOWNLOAD,
                localSize = 5L,
                localModified = 50L,
                remoteSize = 6L,
                remoteModified = 60L,
                remoteEtag = "\"d\"",
                localHash = hashA,
                checksumVerified = true,
            ),
        )
        val download = JournalMerge.completionsFromEntry(downloadEntry, localUri = null).single()
        assertEquals("DOWNLOAD", download.direction)
        assertEquals(null, download.localUri)
        assertEquals(5L, download.localSize)
        assertEquals(6L, download.remoteSize)
        assertEquals("\"d\"", download.remoteEtag)
        assertEquals(hashA, download.localHash)
        assertTrue(download.checksumVerified)
        assertTrue(JournalMerge.apply(emptyList(), "r1", listOf(download)).records.isEmpty())
        val existingDownload = record("r1", "down.txt", localUri = "content://doc/existing-download")
        val updatedDownload = JournalMerge.apply(
            listOf(existingDownload), "r1",
            JournalMerge.completionsFromEntry(downloadEntry, localUri = null),
        ).records.single()
        assertEquals("content://doc/existing-download", updatedDownload.localUri)
        assertEquals(5L, updatedDownload.localSize)

        // Delete-remote maps removedRelativePath; integrity marker overrides
        // tombstone/removal flags and exposes integrity marker completion.
        val deleteEntry = mkEntry(
            relativePath = "orig.txt",
            action = JournalAction.DELETE_REMOTE,
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                removedRelativePath = "deleted.txt",
            ),
        )
        val removed = JournalMerge.completionsFromEntry(deleteEntry).single()
        assertTrue(removed.removed)
        assertEquals("deleted.txt", removed.relativePath)

        val integrityEntry = mkEntry(
            relativePath = "mark.txt",
            stage = JournalStage.INTEGRITY_MARKER,
            outcome = JournalOutcome(
                direction = JournalOutcomeDirection.UPLOAD,
                tombstone = true,
                removedRelativePath = "other.txt",
                integrityMismatch = true,
            ),
            integrity = true,
            errorClass = JournalErrorClass.INTEGRITY_MISMATCH,
        )
        val marker = JournalMerge.completionsFromEntry(
            integrityEntry, localUri = "content://doc/mark",
        ).single()
        assertTrue(marker.integrityMismatch)
        assertFalse(marker.tombstone)
        assertFalse(marker.removed)
        assertEquals("mark.txt", marker.relativePath)

        // Non-terminal/no-outcome/invalid mappings produce nothing.
        assertTrue(JournalMerge.completionsFromEntry(mkEntry(outcome = null)).isEmpty())
        assertTrue(
            JournalMerge.completionsFromEntry(
                mkEntry(stage = JournalStage.FAILED, errorClass = JournalErrorClass.IO),
            ).isEmpty(),
        )
        val invalidPathEntry = mkEntry(
            relativePath = "ok.txt",
            stage = JournalStage.VERIFIED_DONE,
            outcome = JournalOutcome(direction = JournalOutcomeDirection.UPLOAD),
        ).copy(relativePath = "/absolute.txt")
        assertTrue(JournalMerge.completionsFromEntry(invalidPathEntry).isEmpty())
    }

    @Test
    fun corruptConfigAndSyncedApplyBackupsAreFillOnlyAndRawPreserved() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
            val recordsBefore = f.store.load().syncedFiles
            val b1 = binding(r1, p1)
            f.dataStore.edit { prefs ->
                prefs[f.rulesKey] = "{corrupt-rules"
                prefs[f.profilesKey] = "{corrupt-profiles"
                prefs[f.profilesBackupKey] = "pre-existing-profile-backup"
            }
            val result = f.store.applyJournalCompletions(
                "r1", b1, 0L, listOf(completion("r1", "never.txt")),
            )
            assertEquals(JournalMergeStatus.CORRUPT_CONFIG, result.status)
            assertEquals(1, result.rejected)
            val prefs = f.dataStore.data.first()
            // Raw corrupt values untouched, first corrupt backup filled only
            // when absent and pre-existing backup never overwritten.
            assertEquals("{corrupt-rules", prefs[f.rulesKey])
            assertEquals("{corrupt-profiles", prefs[f.profilesKey])
            assertEquals("{corrupt-rules", prefs[f.rulesBackupKey])
            assertEquals("pre-existing-profile-backup", prefs[f.profilesBackupKey])
            assertEquals("{corrupt-rules", f.store.corruptBackup("folder rules"))
            assertEquals("pre-existing-profile-backup", f.store.corruptBackup("servers"))
            assertEquals(recordsBefore, f.store.load().syncedFiles)
            assertEquals(0L, f.store.currentJournalGeneration())
        }

        // CORRUPT_SYNCED preserves a pre-existing backup and raw blob.
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
            val b1 = binding(r1, p1)
            f.dataStore.edit { prefs ->
                prefs[f.syncedKey] = "{corrupt-synced"
                prefs[f.syncedBackupKey] = "pre-existing-synced-backup"
            }
            val result = f.store.applyJournalCompletions(
                "r1", b1, 0L, listOf(completion("r1", "never.txt")),
            )
            assertEquals(JournalMergeStatus.CORRUPT_SYNCED, result.status)
            assertEquals(1, result.rejected)
            val prefs = f.dataStore.data.first()
            assertEquals("{corrupt-synced", prefs[f.syncedKey])
            assertEquals("pre-existing-synced-backup", prefs[f.syncedBackupKey])
            assertEquals("pre-existing-synced-backup", f.store.corruptBackup("sync records"))
            assertTrue("sync records" in f.store.load().corruptKeys)
            assertEquals(0L, f.store.currentJournalGeneration())
        }

        // CORRUPT_SYNCED fills backup when absent (like preserveCorruptBackups).
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val b1 = binding(r1, p1)
            f.dataStore.edit { prefs -> prefs[f.syncedKey] = "{corrupt-synced-new" }
            val result = f.store.applyJournalCompletions(
                "r1", b1, 0L, listOf(completion("r1", "never.txt")),
            )
            assertEquals(JournalMergeStatus.CORRUPT_SYNCED, result.status)
            val prefs = f.dataStore.data.first()
            assertEquals("{corrupt-synced-new", prefs[f.syncedKey])
            assertEquals("{corrupt-synced-new", prefs[f.syncedBackupKey])
            assertEquals("{corrupt-synced-new", f.store.corruptBackup("sync records"))
        }
    }

    @Test
    fun profileAuthChangesAndOrphanProfileAdditionsBumpGeneration() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val p2 = profile("p2", baseUrl = "https://two.example.com/dav", username = "me2")
            val p3 = profile("p3", baseUrl = "https://three.example.com/dav", username = "me3")
            val p4 = profile("p4", baseUrl = "https://four.example.com/dav", username = "me4")
            val p5 = profile("p5", baseUrl = "https://five.example.com/dav", username = "me5")
            val r1 = rule("r1", "p1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            val r3 = rule("r3", "p3", tree = "content://tree/primary%3AThree", remotePath = "sync3")
            val r4 = rule("r4", "p4", tree = "content://tree/primary%3AFour", remotePath = "sync4")
            f.store.saveProfiles(listOf(p1))
            // Rules reference missing/orphan profiles p2, p3, p4 while clean.
            f.store.saveRules(listOf(r1, r2, r3, r4))
            assertEquals(0L, f.store.currentJournalGeneration())

            suspend fun expectBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should bump exactly once", before + 1, f.store.currentJournalGeneration())
            }
            suspend fun expectNoBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should not bump", before, f.store.currentJournalGeneration())
            }

            // Adding a profile matching an existing orphan rule changes its
            // binding/scope and bumps through every profile-save API.
            expectBump("saveProfiles orphan p2") {
                f.store.saveProfiles(listOf(p1, p2))
            }
            expectBump("updateProfiles orphan p3") {
                f.store.updateProfiles { it + p3 }
            }
            expectBump("saveProfile orphan p4") {
                f.store.saveProfile(p4, clearRecordsForProfile = false)
            }
            expectNoBump("saveProfile unrelated p5") {
                f.store.saveProfile(p5, clearRecordsForProfile = false)
            }

            // Basic <-> Digest auth switches bump (binding includes auth).
            var currentP1 = p1
            expectNoBump("saveProfile name-only keeps auth") {
                val renamed = currentP1.copy(name = "P1 renamed")
                f.store.saveProfile(renamed, clearRecordsForProfile = false)
                currentP1 = renamed
            }
            expectBump("saveProfile auth BASIC->DIGEST") {
                currentP1 = currentP1.copy(auth = WebDavAuth.DIGEST)
                f.store.saveProfile(currentP1, clearRecordsForProfile = false)
            }
            expectBump("saveProfile auth DIGEST->BASIC") {
                currentP1 = currentP1.copy(auth = WebDavAuth.BASIC)
                f.store.saveProfile(currentP1, clearRecordsForProfile = false)
            }
            expectNoBump("saveProfile unchanged after auth restore") {
                f.store.saveProfile(currentP1, clearRecordsForProfile = false)
            }
            expectBump("saveProfiles auth change") {
                f.store.saveProfiles(
                    listOf(currentP1, p2, p3, p4, p5.copy(auth = WebDavAuth.DIGEST)),
                )
            }
            expectBump("updateProfiles auth change") {
                f.store.updateProfiles { profiles ->
                    profiles.map {
                        if (it.id == "p5") it.copy(auth = WebDavAuth.BASIC) else it
                    }
                }
            }
            // Valid URL path case is significant for journal binding/scope.
            expectBump("saveProfile path-case URL /Dav change") {
                currentP1 = currentP1.copy(baseUrl = "https://dav.example.com/Dav")
                f.store.saveProfile(currentP1, clearRecordsForProfile = false)
            }
            expectBump("saveProfile path-case URL /dav restore") {
                currentP1 = currentP1.copy(baseUrl = "https://dav.example.com/dav")
                f.store.saveProfile(currentP1, clearRecordsForProfile = false)
            }
        }
    }

    @Test
    fun corruptBackupWriteFailureRollsBackFailClosed() = runBlocking {
        val dir = Files.createTempDirectory("wds-store-journal-backup-fail").toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val delegate = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(dir, "webdav_sync_backup_fail.preferences_pb") },
            )
            val flaky = FailingReadDataStore(delegate)
            val store = Store(flaky, true)
            val p1 = profile()
            val r1 = rule("r1")
            store.saveProfiles(listOf(p1))
            store.saveRules(listOf(r1))
            store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
            val syncedKey = stringPreferencesKey("synced_json")
            val syncedBackupKey = stringPreferencesKey("synced_json_corrupt_backup")
            delegate.edit { prefs -> prefs[syncedKey] = "{corrupt-synced-fail" }
            flaky.failBackupKey = syncedBackupKey
            var failed: Throwable? = null
            try {
                store.applyJournalCompletions(
                    "r1", binding(r1, p1), 0L,
                    listOf(completion("r1", "never.txt")),
                )
            } catch (e: IOException) {
                failed = e
            }
            assertTrue("backup write failure must fail closed", failed is IOException)
            val prefs = delegate.data.first()
            assertEquals("{corrupt-synced-fail", prefs[syncedKey])
            assertEquals(null, prefs[syncedBackupKey])
            assertEquals(0L, store.currentJournalGeneration())
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun unchangedInvalidOrBlankUrlProfilesDoNotBumpAndCorruptOldStateBumps() = runBlocking {
        StoreFixture().use { f ->
            val blank = profile("p1").copy(baseUrl = "")
            val invalid = profile("p2", baseUrl = "not a valid url", username = "me2")
            val r1 = rule("r1", "p1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            f.store.saveProfiles(listOf(blank, invalid))
            f.store.saveRules(listOf(r1, r2))
            assertEquals(0L, f.store.currentJournalGeneration())

            suspend fun expectNoBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should not bump", before, f.store.currentJournalGeneration())
            }
            suspend fun expectBump(label: String, action: suspend () -> Unit) {
                val before = f.store.currentJournalGeneration()
                action()
                assertEquals("$label should bump exactly once", before + 1, f.store.currentJournalGeneration())
            }

            expectNoBump("saveProfile renamed blank URL") {
                f.store.saveProfile(blank.copy(name = "Blank renamed"), clearRecordsForProfile = false)
            }
            expectNoBump("saveProfiles renamed invalid URL") {
                f.store.saveProfiles(listOf(blank, invalid.copy(name = "Invalid renamed")))
            }
            expectNoBump("updateProfiles renamed invalid URL") {
                f.store.updateProfiles { profiles ->
                    profiles.map { if (it.id == "p1") it.copy(name = "Blank renamed 2") else it }
                }
            }
            expectBump("saveProfile invalid URL changes to valid") {
                f.store.saveProfile(
                    blank.copy(baseUrl = "https://valid.example.com/dav"),
                    clearRecordsForProfile = false,
                )
            }

            // Corrupt old raw collections bump and back up raw values on save.
            f.dataStore.edit { prefs ->
                prefs[f.profilesKey] = "{corrupt-profiles-old"
            }
            expectBump("saveProfiles corrupt old profiles") {
                f.store.saveProfiles(listOf(blank, invalid))
            }
            assertEquals("{corrupt-profiles-old", f.store.corruptBackup("servers"))

            f.dataStore.edit { prefs ->
                prefs[f.rulesKey] = "{corrupt-rules-old"
            }
            expectBump("saveRules corrupt old rules") {
                f.store.saveRules(listOf(r1, r2))
            }
            assertEquals("{corrupt-rules-old", f.store.corruptBackup("folder rules"))

            f.dataStore.edit { prefs ->
                prefs[f.syncedKey] = "{corrupt-synced-old"
            }
            expectBump("saveSyncedFiles corrupt old synced") {
                f.store.saveSyncedFiles(listOf(record("r1", "a.txt")))
            }
            assertEquals("{corrupt-synced-old", f.store.corruptBackup("sync records"))

            f.dataStore.edit { prefs ->
                prefs[f.profilesKey] = "{corrupt-profiles-update"
            }
            expectBump("updateProfiles corrupt old profiles") {
                f.store.updateProfiles { it }
            }
            assertEquals("{corrupt-profiles-update", f.store.corruptBackup("servers"))

            f.dataStore.edit { prefs ->
                prefs[f.rulesKey] = "{corrupt-rules-update"
            }
            expectBump("updateRulesAndSynced corrupt old rules") {
                f.store.updateRulesAndSynced { rules, synced, _ -> rules to synced }
            }
            assertEquals("{corrupt-rules-update", f.store.corruptBackup("folder rules"))
        }
    }

    @Test
    fun updateSyncedRemovalsDoNotBumpDocumentedDecisionAndSeparateJournalUntouched() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            val r1 = rule("r1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(
                listOf(record("r1", "a.txt"), record("r1", "b.txt"), record("r1", "c.txt")),
            )
            assertEquals(0L, f.store.currentJournalGeneration())
            // Documented decision: engine-path updateSynced/updateSyncedIfRule
            // removals under the same generation do not bump.
            f.store.updateSynced { records ->
                records.filterNot { it.relativePath == "a.txt" }
            }
            assertEquals(0L, f.store.currentJournalGeneration())
            val applied = f.store.updateSyncedIfRule(
                ruleId = "r1",
                ruleMatches = { fresh, _ -> fresh?.id == "r1" },
                transform = { records -> records.filterNot { it.relativePath == "b.txt" } },
            )
            assertTrue(applied)
            assertEquals(0L, f.store.currentJournalGeneration())
            // Explicit configuration/record reset through saveSyncedFiles bumps.
            f.store.saveSyncedFiles(emptyList())
            assertEquals(1L, f.store.currentJournalGeneration())
        }

        // applyJournalCompletions leaves a separate journal DataStore untouched.
        StoreFixture().use { f ->
            JournalFixture().use { jf ->
                val p1 = profile()
                val r1 = rule("r1")
                f.store.saveProfiles(listOf(p1))
                f.store.saveRules(listOf(r1))
                f.store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
                val b1 = binding(r1, p1)
                val seeded = journalStateWithEntry(configGeneration = 0L)
                assertTrue(jf.store.tryUpdate { seeded } is JournalUpdateResult.Committed)
                val journalBefore = jf.store.load()
                val backupBefore = jf.backupFile.exists()
                val result = f.store.applyJournalCompletions(
                    "r1", b1, 0L,
                    listOf(completion("r1", "new.txt", localUri = "content://doc/r1/new")),
                )
                assertEquals(JournalMergeStatus.APPLIED, result.status)
                assertEquals(1, result.inserted)
                assertEquals(1, f.store.load().syncedFiles.count { it.relativePath == "new.txt" })
                assertEquals(journalBefore, jf.store.load())
                assertEquals(backupBefore, jf.backupFile.exists())
                // Even a corrupt-synced rejection leaves journal storage alone.
                f.dataStore.edit { prefs -> prefs[f.syncedKey] = "{corrupt-synced" }
                val failed = f.store.applyJournalCompletions(
                    "r1", b1, 0L, listOf(completion("r1", "never.txt")),
                )
                assertEquals(JournalMergeStatus.CORRUPT_SYNCED, failed.status)
                assertEquals(journalBefore, jf.store.load())
                assertEquals(backupBefore, jf.backupFile.exists())
            }
        }
    }

    @Test
    fun currentJournalGenerationReadFailureSentinelAndInMemoryNormalization() = runBlocking {
        val dir = Files.createTempDirectory("wds-store-journal-flaky").toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val delegate = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(dir, "webdav_sync_flaky.preferences_pb") },
            )
            val flaky = FailingReadDataStore(delegate)
            val store = Store(flaky, true)
            val p1 = profile()
            val r1 = rule("r1")
            store.saveProfiles(listOf(p1))
            store.saveRules(listOf(r1))
            store.saveSyncedFiles(listOf(record("r1", "keep.txt")))
            assertEquals(0L, store.currentJournalGeneration())
            flaky.failReads = true
            val unavailable = store.currentJournalGeneration()
            assertEquals(TransferJournal.CONFIG_GENERATION_UNAVAILABLE, unavailable)
            assertTrue(unavailable < 0L)
            val rejected = store.applyJournalCompletions(
                "r1", binding(r1, p1), unavailable,
                listOf(completion("r1", "never.txt")),
            )
            assertEquals(JournalMergeStatus.STALE_GENERATION, rejected.status)
            flaky.failReads = false
            assertEquals(listOf(record("r1", "keep.txt")), store.load().syncedFiles)
            assertEquals(0L, store.currentJournalGeneration())
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }

        val fake = InMemorySyncStore(AppState(profiles = listOf(profile()), rules = listOf(rule("r1"))))
        fake.journalGeneration = -5L
        assertEquals(
            "InMemory normalizes persisted negative/corrupt generation like Store",
            0L,
            fake.currentJournalGeneration(),
        )
        fake.journalGenerationReadFailure = true
        assertEquals(
            TransferJournal.CONFIG_GENERATION_UNAVAILABLE,
            fake.currentJournalGeneration(),
        )
        fake.journalGenerationReadFailure = false
        fake.journalGeneration = 0L
        assertEquals(0L, fake.currentJournalGeneration())
        // InMemory apply follows the same negative-sentinel fail-closed rule.
        fake.state = fake.state.copy(syncedFiles = listOf(record("r1", "keep.txt")))
        val result = fake.applyJournalCompletions(
            "r1", binding(rule("r1"), profile()), TransferJournal.CONFIG_GENERATION_UNAVAILABLE,
            listOf(completion("r1", "never.txt")),
        )
        assertEquals(JournalMergeStatus.STALE_GENERATION, result.status)
        assertEquals(listOf(record("r1", "keep.txt")), fake.state.syncedFiles)
    }

    @Test
    fun generationToStringRedactionAndNegativeHelperFailClosed() {
        val state = JournalState(
            configGeneration = 987654321L,
            updatedAtEpochMs = 42L,
        )
        val stateText = state.toString()
        assertTrue(stateText.contains("<redacted>"))
        assertFalse(stateText.contains("987654321"))
        assertTrue(stateText.contains("updatedAtEpochMs=42"))
        val result = JournalCompletionResult(
            status = JournalMergeStatus.APPLIED,
            generation = 987654321L,
            applied = 1,
            changed = 2,
            inserted = 3,
            updated = 4,
            removed = 5,
            rejected = 6,
        )
        val resultText = result.toString()
        assertTrue(resultText.contains("<redacted>"))
        assertFalse(resultText.contains("987654321"))
        assertTrue(resultText.contains("applied=1"))
        assertNotEquals("", JournalState(configGeneration = 7L).toString())
        assertFalse(JournalState(configGeneration = 0L).toString().isBlank())

        assertFalse(
            TransferJournal.isCurrentGeneration(
                state,
                TransferJournal.CONFIG_GENERATION_UNAVAILABLE,
            ),
        )
        assertFalse(TransferJournal.isCurrentGeneration(JournalState(configGeneration = 0L), -1L))
        assertFalse(TransferJournal.isCurrentGeneration(state, -2L))
    }
}

private class FailingReadDataStore(
    private val delegate: DataStore<Preferences>,
) : DataStore<Preferences> {
    @Volatile
    var failReads: Boolean = false

    /** When set, writing this preference key throws to simulate backup-write failure. */
    @Volatile
    var failBackupKey: Preferences.Key<String>? = null

    override val data: Flow<Preferences> = flow {
        if (failReads) throw IOException("simulated journal generation read failure")
        emitAll(delegate.data)
    }

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences,
    ): Preferences = delegate.updateData { prefs ->
        val next = transform(prefs)
        val failKey = failBackupKey
        if (failKey != null && next[failKey] != prefs[failKey]) {
            throw IOException("simulated corrupt backup write failure")
        }
        next
    }
}
