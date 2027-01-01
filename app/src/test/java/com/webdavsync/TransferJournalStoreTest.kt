package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.DataStoreTransferJournalStore
import com.webdavsync.data.JournalUpdateResult
import com.webdavsync.data.TransferJournalStore
import com.webdavsync.sync.JournalAction
import com.webdavsync.sync.JournalCodecError
import com.webdavsync.sync.JournalDecodeResult
import com.webdavsync.sync.JournalEncodeResult
import com.webdavsync.sync.JournalEntry
import com.webdavsync.sync.JournalRun
import com.webdavsync.sync.JournalRunPhase
import com.webdavsync.sync.JournalRunSource
import com.webdavsync.sync.JournalRunStatus
import com.webdavsync.sync.JournalStage
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** XFER-07 S1 bounded transfer journal store contract tests (real temp DataStore + fake). */
class TransferJournalStoreTest {
    private val now = 1_000_000L

    private fun mkRun(
        runId: String = "run-1",
        ruleId: String = "rule-1",
        profileId: String = "profile-1",
    ) = JournalRun(
        runId = runId,
        ruleId = ruleId,
        profileId = profileId,
        bindingHash = "a".repeat(32),
        ruleIdentityScope = "b".repeat(64),
        startedAtEpochMs = now - 1_000L,
        updatedAtEpochMs = now - 1_000L,
        status = JournalRunStatus.ACTIVE,
        phase = JournalRunPhase.TRANSFERRING,
        source = JournalRunSource.PERIODIC,
        completedCount = 0,
        lastHeartbeatEpochMs = now - 1_000L,
        pendingCleanup = false,
    )

    private fun mkEntry(
        run: JournalRun = mkRun(),
        relativePath: String = "docs/file.txt",
        stage: JournalStage = JournalStage.IN_FLIGHT,
        updatedAtEpochMs: Long = now,
    ) = JournalEntry(
        entryKey = TransferJournal.entryKeyFor(run.ruleId, relativePath, JournalAction.UPLOAD),
        runId = run.runId,
        ruleId = run.ruleId,
        profileId = run.profileId,
        bindingHash = run.bindingHash,
        relativePath = relativePath,
        action = JournalAction.UPLOAD,
        stage = stage,
        attemptCount = if (stage == JournalStage.PLANNED) 0 else 1,
        firstAttemptAtEpochMs = if (stage == JournalStage.PLANNED) 0L else updatedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        expiresAtEpochMs = TransferJournal.expiresAt(updatedAtEpochMs),
    )

    private fun encodeOrFail(state: JournalState): String {
        val result = TransferJournalCodec.encode(state)
        assertTrue("expected encodable state, got $result", result is JournalEncodeResult.Valid)
        return (result as JournalEncodeResult.Valid).json
    }

    private fun decodeValid(raw: String): JournalState {
        val result = TransferJournalCodec.decode(raw)
        assertTrue("expected decodable state, got $result", result is JournalDecodeResult.Valid)
        return (result as JournalDecodeResult.Valid).state
    }

    private class Fixture(corruptBytes: ByteArray? = null) : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-journal-store").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStoreFile = File(dir, DataStoreTransferJournalStore.FILE_NAME)
        val backupFile = File(dir, DataStoreTransferJournalStore.CORRUPT_BACKUP_FILE_NAME)

        init {
            if (corruptBytes != null) dataStoreFile.writeBytes(corruptBytes)
        }

        val dataStore: DataStore<Preferences> = DataStoreTransferJournalStore.createDataStore(
            produceFile = { dataStoreFile },
            corruptBackupFile = backupFile,
            scope = scope,
        )
        val store = DataStoreTransferJournalStore(dataStore, true)
        val journalKey = stringPreferencesKey("journal_json")
        val backupKey = stringPreferencesKey("journal_corrupt_backup_json")
        val resetKey = stringPreferencesKey("journal_file_reset")
        val unrelatedKey = stringPreferencesKey("unrelated_key")

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    /** In-memory test fake mirroring the fail-closed store contract. */
    private class InMemoryTransferJournalStore(
        initial: JournalState = JournalState(),
    ) : TransferJournalStore {
        private val mutex = Mutex()
        private var state = TransferJournal.normalizeState(initial)
        private var backup: String? = null

        override suspend fun load(): JournalState = mutex.withLock { state }

        override suspend fun update(transform: (JournalState) -> JournalState): JournalState =
            tryUpdate(transform).state

        override suspend fun tryUpdate(
            transform: (JournalState) -> JournalState,
        ): JournalUpdateResult = mutex.withLock {
            val prior = state
            val next = try {
                transform(prior)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock JournalUpdateResult.Failed(prior)
            }
            val canonical = TransferJournal.normalizeState(next)
            when (val encoded = TransferJournalCodec.encode(canonical)) {
                is JournalEncodeResult.Valid -> {
                    val decoded = TransferJournalCodec.decode(encoded.json)
                    check(decoded is JournalDecodeResult.Valid)
                    state = decoded.state
                    JournalUpdateResult.Committed(state)
                }
                is JournalEncodeResult.Invalid ->
                    JournalUpdateResult.Rejected(encoded.reason, prior)
            }
        }

        override suspend fun clearAll() {
            mutex.withLock { state = JournalState() }
        }

        override suspend fun clearRule(ruleId: String) {
            mutex.withLock { state = TransferJournal.removeRule(state, ruleId) }
        }

        override suspend fun corruptBackup(): String? = mutex.withLock { backup }
    }

    /** DataStore that reads normally but fails every write (simulated full/failing disk). */
    private class FailingDataStore(
        private val initial: Preferences,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(initial)
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw IOException("simulated disk full")
    }

    @Test
    fun dataStoreStorePersistsAtomicUpdatesAndClearSemanticsPreserveUnrelatedKeys() = runBlocking {
        Fixture().use { f ->
            f.dataStore.edit { prefs -> prefs[f.unrelatedKey] = "keep-me" }
            assertTrue(f.store.load().entries.isEmpty())

            val run1 = mkRun(runId = "run-1", ruleId = "rule-1")
            val run2 = mkRun(runId = "run-2", ruleId = "rule-2")
            val e1 = mkEntry(run1, "docs/a.txt")
            val e2 = mkEntry(run2, "docs/b.txt")
            val next = JournalState(
                configGeneration = 4L,
                updatedAtEpochMs = now,
                entries = listOf(e1, e2),
                runs = listOf(run1, run2),
            )
            val result = f.store.tryUpdate { next }
            assertTrue("expected commit, got $result", result is JournalUpdateResult.Committed)
            val canonical = TransferJournal.normalizeState(next)
            assertEquals(canonical, result.state)
            assertEquals(canonical, f.store.load())

            val raw = f.dataStore.data.first()[f.journalKey]
            assertEquals(encodeOrFail(canonical), raw)
            assertFalse(raw!!.contains("https://"))
            assertFalse(raw.contains("password="))

            f.store.clearRule("rule-1")
            val afterRule = f.store.load()
            assertEquals(listOf("rule-2"), afterRule.entries.map { it.ruleId }.distinct())
            assertEquals(listOf("run-2"), afterRule.runs.map { it.runId })
            assertEquals(4L, afterRule.configGeneration)
            assertEquals("keep-me", f.dataStore.data.first()[f.unrelatedKey])

            val beforeInvalid = f.store.load()
            f.store.clearRule(" ")
            f.store.clearRule("https://not-a-rule")
            assertEquals(beforeInvalid, f.store.load())

            f.store.clearAll()
            assertEquals(JournalState(), f.store.load())
            assertEquals("keep-me", f.dataStore.data.first()[f.unrelatedKey])
            assertNull(f.store.corruptBackup())
            assertNull(f.dataStore.data.first()[f.journalKey])
        }
    }

    @Test
    fun concurrentDataStoreUpdatesAreSerializedAndNoUpdatesAreLost() = runBlocking {
        Fixture().use { f ->
            val run = mkRun()
            val seed = JournalState(updatedAtEpochMs = now, runs = listOf(run))
            assertTrue(f.store.tryUpdate { seed } is JournalUpdateResult.Committed)
            val count = 25
            val results = (0 until count).map { i ->
                async(Dispatchers.IO) {
                    f.store.tryUpdate { current ->
                        TransferJournal.upsertEntry(current, mkEntry(run, "docs/file-$i.txt"))
                    }
                }
            }.awaitAll()
            assertTrue("all updates must commit", results.all { it is JournalUpdateResult.Committed })
            val state = f.store.load()
            assertEquals(count, state.entries.size)
            assertEquals(count, state.entries.map { it.entryKey }.distinct().size)
            assertEquals(count, state.entries.map { it.relativePath }.distinct().size)
            assertNull(TransferJournal.validateState(state))
        }
    }

    @Test
    fun corruptJsonIsBackedUpPreservedAndReplacedFailClosed() = runBlocking {
        Fixture().use { f ->
            f.dataStore.edit { prefs -> prefs[f.unrelatedKey] = "keep-me" }
            val run = mkRun()
            val validJson = encodeOrFail(
                JournalState(
                    configGeneration = 1L,
                    updatedAtEpochMs = now,
                    entries = listOf(mkEntry(run)),
                    runs = listOf(run),
                ),
            )
            val unknownFieldRaw = validJson.dropLast(1) + ",\"futureField\":true}"
            f.dataStore.edit { prefs -> prefs[f.journalKey] = unknownFieldRaw }

            assertEquals(JournalState(), f.store.load())
            assertEquals(unknownFieldRaw, f.store.corruptBackup())
            assertEquals(unknownFieldRaw, f.dataStore.data.first()[f.journalKey])
            assertEquals("keep-me", f.dataStore.data.first()[f.unrelatedKey])

            val replacement = JournalState(
                configGeneration = 2L,
                updatedAtEpochMs = now + 1,
                entries = listOf(mkEntry(run, "docs/new.txt", updatedAtEpochMs = now + 1)),
                runs = listOf(run),
            )
            val committed = f.store.tryUpdate { replacement }
            assertTrue(committed is JournalUpdateResult.Committed)
            assertEquals(unknownFieldRaw, f.store.corruptBackup())
            assertEquals(TransferJournal.normalizeState(replacement), f.store.load())
            val rawNow = f.dataStore.data.first()[f.journalKey]!!
            assertFalse(rawNow.contains("futureField"))
            assertEquals("keep-me", f.dataStore.data.first()[f.unrelatedKey])

            val malformedRaw = "{not-json"
            f.dataStore.edit { prefs -> prefs[f.journalKey] = malformedRaw }
            assertEquals(JournalState(), f.store.load())
            assertEquals(malformedRaw, f.store.corruptBackup())
            // clearRule on corrupt raw backs up raw and leaves it untouched (fail closed).
            f.store.clearRule("rule-1")
            assertEquals(malformedRaw, f.dataStore.data.first()[f.journalKey])
            assertEquals(malformedRaw, f.store.corruptBackup())
            assertEquals("keep-me", f.dataStore.data.first()[f.unrelatedKey])
        }
    }

    @Test
    fun invalidOversizedAndThrowingTransformsAreRejectedWithoutDataLoss() = runBlocking {
        Fixture().use { f ->
            val run = mkRun()
            val entry = mkEntry(run, "docs/a.txt")
            val seed = JournalState(updatedAtEpochMs = now, entries = listOf(entry), runs = listOf(run))
            assertTrue(f.store.tryUpdate { seed } is JournalUpdateResult.Committed)
            val rawBefore = f.dataStore.data.first()[f.journalKey]

            val prohibitedPath = "https://dav.example.com/secret"
            val badEntry = entry.copy(
                relativePath = prohibitedPath,
                entryKey = TransferJournal.entryKeyFor(entry.ruleId, prohibitedPath, entry.action),
            )
            val prohibited = f.store.tryUpdate { current ->
                current.copy(entries = current.entries + badEntry)
            }
            assertTrue(prohibited is JournalUpdateResult.Rejected)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                (prohibited as JournalUpdateResult.Rejected).reason,
            )
            assertEquals(seed, prohibited.state)
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])

            val tooMany = (0 until TransferJournal.MAX_ENTRIES_PER_RULE + 1).map { i ->
                mkEntry(run, "bulk/$i.txt")
            }
            val capped = f.store.tryUpdate {
                JournalState(updatedAtEpochMs = now, entries = tooMany, runs = listOf(run))
            }
            assertTrue(capped is JournalUpdateResult.Rejected)
            assertEquals(
                JournalCodecError.CAP_EXCEEDED,
                (capped as JournalUpdateResult.Rejected).reason,
            )
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])

            val invalidTarget = f.store.tryUpdate { current ->
                current.copy(entries = listOf(entry.copy(entryKey = "bad")))
            }
            assertTrue(invalidTarget is JournalUpdateResult.Rejected)
            assertEquals(
                JournalCodecError.INVALID_FIELD,
                (invalidTarget as JournalUpdateResult.Rejected).reason,
            )
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])

            val thrown = f.store.tryUpdate { throw IllegalStateException("transform failure") }
            assertTrue(thrown is JournalUpdateResult.Failed)
            assertEquals(seed, thrown.state)
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])
            assertEquals(seed, f.store.update { throw RuntimeException("still fails") })
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])

            // Rejected update returns prior state and writes nothing.
            val rejectedUpdateState = f.store.update { JournalState(entries = listOf(entry.copy(entryKey = "nope"))) }
            assertEquals(seed, rejectedUpdateState)
            assertEquals(rawBefore, f.dataStore.data.first()[f.journalKey])
        }
    }

    @Test
    fun storageWriteFailureFailsClosedWithoutCrashing() = runBlocking {
        val run = mkRun()
        val seed = JournalState(updatedAtEpochMs = now, entries = listOf(mkEntry(run)), runs = listOf(run))
        val raw = encodeOrFail(TransferJournal.normalizeState(seed))
        val dataStore = FailingDataStore(
            preferencesOf(stringPreferencesKey("journal_json") to raw),
        )
        val store = DataStoreTransferJournalStore(dataStore, true)
        assertEquals(TransferJournal.normalizeState(seed), store.load())
        val update = store.tryUpdate { it.copy(configGeneration = 9L) }
        assertTrue(update is JournalUpdateResult.Failed)
        assertEquals(TransferJournal.normalizeState(seed), update.state)
        assertEquals(TransferJournal.normalizeState(seed), store.update { it.copy(configGeneration = 9L) })
        // clear paths swallow storage failures (best-effort, fail closed).
        store.clearAll()
        store.clearRule("rule-1")
        assertNull(store.corruptBackup())
    }

    @Test
    fun fileCorruptionHandlerBacksUpRawFileAndStartsEmptyFailClosed() = runBlocking {
        val corruptBytes = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01, 0x02, 0x03,
        )
        Fixture(corruptBytes).use { f ->
            val state = f.store.load()
            assertTrue(state.entries.isEmpty())
            assertTrue(state.runs.isEmpty())
            assertTrue("corrupt raw data file must be backed up", f.backupFile.isFile)
            assertArrayEquals(corruptBytes, f.backupFile.readBytes())
            assertEquals("1", f.dataStore.data.first()[f.resetKey])

            val run = mkRun()
            val replacement = JournalState(
                updatedAtEpochMs = now,
                entries = listOf(mkEntry(run)),
                runs = listOf(run),
            )
            val result = f.store.tryUpdate { replacement }
            assertTrue("store must remain usable after file reset: $result", result is JournalUpdateResult.Committed)
            assertEquals(1, f.store.load().entries.size)
            assertArrayEquals("raw file backup must not be overwritten by normal writes", corruptBytes, f.backupFile.readBytes())
        }
    }

    @Test
    fun inMemoryFakeSerializesUpdatesRejectsInvalidAndClearsPerRule() = runBlocking {
        val run1 = mkRun(runId = "run-1", ruleId = "rule-1")
        val fake = InMemoryTransferJournalStore(
            JournalState(updatedAtEpochMs = now, runs = listOf(run1)),
        )
        val count = 40
        val results = (0 until count).map { i ->
            async(Dispatchers.IO) {
                fake.tryUpdate { current ->
                    TransferJournal.upsertEntry(current, mkEntry(run1, "fake/$i.txt"))
                }
            }
        }.awaitAll()
        assertTrue(results.all { it is JournalUpdateResult.Committed })
        assertEquals(count, fake.load().entries.size)
        assertEquals(count, fake.load().entries.map { it.entryKey }.distinct().size)

        val before = fake.load()
        val prohibited = fake.tryUpdate { current ->
            val badPath = "https://example.invalid/x"
            current.copy(
                entries = current.entries + mkEntry(run1, "bad.txt").copy(
                    relativePath = badPath,
                    entryKey = TransferJournal.entryKeyFor(run1.ruleId, badPath, JournalAction.UPLOAD),
                ),
            )
        }
        assertTrue(prohibited is JournalUpdateResult.Rejected)
        assertEquals(JournalCodecError.PROHIBITED_CONTENT, (prohibited as JournalUpdateResult.Rejected).reason)
        assertEquals(before, fake.load())
        assertTrue(fake.tryUpdate { throw IllegalStateException("boom") } is JournalUpdateResult.Failed)

        val run2 = mkRun(runId = "run-2", ruleId = "rule-2")
        val addSecond = fake.tryUpdate { current ->
            current.copy(
                runs = current.runs + run2,
                entries = current.entries + mkEntry(run2, "other.txt"),
            )
        }
        assertTrue(addSecond is JournalUpdateResult.Committed)
        fake.clearRule("rule-1")
        val remaining = fake.load()
        assertEquals(listOf("rule-2"), remaining.entries.map { it.ruleId }.distinct())
        assertEquals(listOf("run-2"), remaining.runs.map { it.runId })
        fake.clearAll()
        assertEquals(JournalState(), fake.load())
        assertNull(fake.corruptBackup())
    }
}
