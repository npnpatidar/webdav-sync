package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.Store
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.SyncMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StoreObservabilityTest {

    private class Fixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-store-obs").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(dir, "webdav_sync_test.preferences_pb") },
        )
        val store = Store(dataStore, true)

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun diag(i: Int) = TransferDiagnosticEntry(
        timestampEpochMs = i.toLong(),
        ruleId = "r1",
        relativePath = "dir/file-$i.txt",
        direction = "UPLOAD",
        outcome = "SUCCESS",
        localBytes = i.toLong(),
        wireBytes = i.toLong(),
    )

    private fun metric(i: Int, omitted: Int = 0) = SyncRunMetric(
        timestampEpochMs = i.toLong(),
        ruleId = "r1",
        outcome = "SUCCESS",
        uploaded = 1,
        diagnosticsOmitted = omitted,
    )

    private val diagKey = stringPreferencesKey("transfer_diagnostics_json")
    private val historyKey = stringPreferencesKey("run_metrics_json")
    private val logsKey = stringPreferencesKey("logs_json")

    @Test
    fun recordSyncObservabilityAtomicallyMergesConcurrentEdits() = runBlocking {
        Fixture().use { f ->
            val batches = 10
            (0 until batches).map { batch ->
                async(Dispatchers.IO) {
                    f.store.recordSyncObservability(
                        diagnostics = (0 until 5).map { i -> diag(batch * 5 + i) },
                        history = listOf(metric(batch + 1)),
                    )
                }
            }.awaitAll()
            val state = f.store.load()
            assertEquals(50, state.transferDiagnostics.size)
            assertEquals(50, state.transferDiagnostics.map { it.relativePath }.distinct().size)
            assertEquals(batches, state.runMetrics.size)
            assertTrue(state.corruptKeys.isEmpty())
            assertTrue(state.logs.isEmpty())
            assertTrue(state.rules.isEmpty())
            assertTrue(state.profiles.isEmpty())
        }
    }

    @Test
    fun recordSyncObservabilityBacksUpCorruptNewCollectionsAndLeavesLogsAlone() = runBlocking {
        Fixture().use { f ->
            val validLog = """[{"id":"log-1","timestampEpochMs":1,"title":"t","message":"m","success":true}]"""
            f.dataStore.edit { prefs ->
                prefs[diagKey] = "{corrupt-diag"
                prefs[historyKey] = "[corrupt-history"
                prefs[logsKey] = validLog
            }
            f.store.recordSyncObservability(
                diagnostics = listOf(diag(1)),
                history = listOf(metric(1)),
            )
            val state = f.store.load()
            assertEquals(1, state.transferDiagnostics.size)
            assertEquals("dir/file-1.txt", state.transferDiagnostics.single().relativePath)
            assertEquals(1, state.runMetrics.size)
            assertEquals(1, state.logs.size)
            assertEquals("log-1", state.logs.single().id)
            assertTrue(state.corruptKeys.isEmpty())
            assertEquals("{corrupt-diag", f.store.corruptBackup("transfer diagnostics"))
            assertEquals("[corrupt-history", f.store.corruptBackup("sync history"))
            assertNull(f.store.corruptBackup("unknown"))

            // preserveCorruptBackups also covers the two new keys.
            f.dataStore.edit { prefs ->
                prefs[diagKey] = "{bad-again"
                prefs[historyKey] = "[bad-history-again"
            }
            f.store.preserveCorruptBackups()
            val corruptState = f.store.load()
            assertTrue("transfer diagnostics" in corruptState.corruptKeys)
            assertTrue("sync history" in corruptState.corruptKeys)
            assertEquals("{corrupt-diag", f.store.corruptBackup("transfer diagnostics"))
            assertEquals("[corrupt-history", f.store.corruptBackup("sync history"))
        }
    }

    @Test
    fun globalDiagnosticEvictionIsAggregatedIntoNewestRunMetricAtStoreBoundary() = runBlocking {
        Fixture().use { f ->
            f.store.recordSyncObservability(
                diagnostics = (0 until 90).map(::diag),
                history = listOf(metric(1)),
            )
            f.store.recordSyncObservability(
                diagnostics = (90 until 120).map(::diag),
                history = listOf(metric(2, omitted = 3)),
            )
            val state = f.store.load()
            assertEquals(SyncMetrics.MAX_DIAGNOSTIC_ENTRIES, state.transferDiagnostics.size)
            assertEquals("dir/file-119.txt", state.transferDiagnostics.last().relativePath)
            assertEquals(0, state.runMetrics.first().diagnosticsOmitted)
            assertEquals(3 + 20, state.runMetrics.last().diagnosticsOmitted)
        }
    }
}
