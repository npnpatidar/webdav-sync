package com.webdavsync.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.sync.JournalCodecError
import com.webdavsync.sync.JournalDecodeResult
import com.webdavsync.sync.JournalEncodeResult
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/** Result of an atomic journal store update (fail-closed contract). */
sealed interface JournalUpdateResult {
    val state: JournalState

    /** The transform was validated/encoded and durably written; [state] is the canonical new state. */
    data class Committed(override val state: JournalState) : JournalUpdateResult

    /**
     * The transform produced an invalid/oversized state; journal JSON is not
     * overwritten and [state] is the prior state. If the previously stored raw
     * value was corrupt/undecodable, the edit may still persist its corrupt
     * backup while leaving the corrupt raw journal value untouched.
     */
    data class Rejected(
        val reason: JournalCodecError,
        override val state: JournalState,
    ) : JournalUpdateResult

    /**
     * Storage I/O/full failure (or transform exception), including a write
     * failure after the transform ran; journal JSON is not durably committed
     * and [state] is best-effort prior state (empty if prior state cannot be
     * read). A corrupt raw value may still be backed up/preserved when the
     * stored value was undecodable; callers must not treat this as success.
     */
    data class Failed(override val state: JournalState) : JournalUpdateResult
}

/**
 * XFER-07 S1 separate bounded transfer journal storage (device-local, never
 * part of ConfigArchive, backups or the debug bundle).
 *
 * Contract:
 * - [load] returns an empty [JournalState] for absent/corrupt/oversized
 *   stored JSON or storage read failure; corrupt raw values are preserved in
 *   the store's in-preference backup (`corruptBackup`) before returning empty
 *   (best-effort: if the backup write itself fails, the corrupt raw journal
 *   value is left untouched rather than discarded). It never replays
 *   corrupt/unknown-version data.
 * - [tryUpdate] runs the transform inside one atomic DataStore edit over the
 *   freshest state and reports [JournalUpdateResult.Committed] only after
 *   `edit` returns normally (durable write completed). Invalid/oversized
 *   transform results are [JournalUpdateResult.Rejected] without overwriting
 *   the prior value. Transform exceptions and any storage/write failure
 *   (including one after the transform ran) are reported fail-closed as
 *   [JournalUpdateResult.Failed], never `Committed`. Implementations must
 *   override [tryUpdate] fail-closed; no success-assuming default exists.
 * - [update] returns the resulting persisted state (identical to the prior
 *   state on rejection/failure when it can be read; an empty state if a read
 *   failure prevents recovering the prior state; callers that gate a side
 *   effect must use [tryUpdate] and require [JournalUpdateResult.Committed]).
 * - [clearAll] removes only the journal preference keys (journal JSON, its
 *   corrupt JSON backup and file-reset sentinel) plus the private file-level
 *   corrupt backup file, best-effort; unrelated preferences in the same
 *   DataStore are preserved. [clearRule] removes only matching rule
 *   entries/runs and preserves other rules/unrelated keys; on corrupt raw it
 *   backs up the raw value and leaves it untouched fail-closed. On valid raw
 *   it never treats a re-encode failure as corruption (valid raw is left
 *   untouched and never copied into `corruptBackup`).
 */
interface TransferJournalStore {
    suspend fun load(): JournalState
    suspend fun update(transform: (JournalState) -> JournalState): JournalState
    suspend fun tryUpdate(transform: (JournalState) -> JournalState): JournalUpdateResult
    suspend fun clearAll()
    suspend fun clearRule(ruleId: String)
    suspend fun corruptBackup(): String? = null
}

/**
 * Separate Preferences DataStore implementation using
 * `noBackupFilesDir/transfer_journal.preferences_pb` in production (never the
 * main `webdav_sync` DataStore, so hash-cache/synced writes never rewrite the
 * journal and vice versa). `noBackupFilesDir` is always excluded from Android
 * Auto Backup/D2D in addition to the app's existing `allowBackup=false` and
 * data-extraction exclusions.
 *
 * File-level DataStore corruption is handled by a
 * `ReplaceFileCorruptionHandler` that copies the raw preferences file to
 * `noBackupFilesDir/transfer_journal_corrupt_backup.preferences_pb` and returns
 * an empty/sentinel preferences set (fail-closed empty journal). Collection
 * (JSON schema/content) corruption is backed up inside the store under
 * `journal_corrupt_backup_json` before replacement and exposed via
 * [corruptBackup].
 *
 * Single-instance rule: production uses one process-wide DataStore per file
 * (DataStore forbids multiple instances for the same file in one process).
 * JVM tests create an isolated temp-file DataStore through [createDataStore]
 * and the internal test-only constructor.
 */
class DataStoreTransferJournalStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    @Suppress("UNUSED_PARAMETER") testOnly: Boolean,
    private val corruptBackupFile: File? = null,
) : TransferJournalStore {

    constructor(context: Context) : this(
        JournalDataStore.get(context.applicationContext),
        testOnly = false,
        corruptBackupFile = File(
            context.applicationContext.noBackupFilesDir,
            CORRUPT_BACKUP_FILE_NAME,
        ),
    )

    private val mutex = Mutex()

    override suspend fun load(): JournalState {
        return try {
            val prefs = dataStore.data.first()
            val raw = prefs[JOURNAL_KEY]
            if (raw == null) {
                emptyState()
            } else {
                when (val decoded = TransferJournalCodec.decode(raw)) {
                    is JournalDecodeResult.Valid -> decoded.state
                    is JournalDecodeResult.Invalid -> {
                        preserveCorruptJson(raw)
                        emptyState()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyState()
        }
    }

    override suspend fun update(transform: (JournalState) -> JournalState): JournalState =
        tryUpdate(transform).state

    override suspend fun tryUpdate(
        transform: (JournalState) -> JournalState,
    ): JournalUpdateResult = mutex.withLock {
        var pendingCommit: JournalState? = null
        var pendingReject: JournalCodecError? = null
        var transformFailed = false
        var editFailed = false
        var lastState = emptyState()
        try {
            dataStore.edit { prefs ->
                val raw = prefs[JOURNAL_KEY]
                val current = if (raw == null) {
                    emptyState()
                } else {
                    when (val decoded = TransferJournalCodec.decode(raw)) {
                        is JournalDecodeResult.Valid -> decoded.state
                        is JournalDecodeResult.Invalid -> {
                            prefs[BACKUP_KEY] = raw
                            emptyState()
                        }
                    }
                }
                lastState = current
                val next = try {
                    transform(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    transformFailed = true
                    return@edit
                }
                val canonical = TransferJournal.normalizeState(next)
                when (val encoded = TransferJournalCodec.encode(canonical)) {
                    is JournalEncodeResult.Valid -> {
                        prefs[JOURNAL_KEY] = encoded.json
                        pendingCommit = canonical
                    }
                    is JournalEncodeResult.Invalid -> {
                        pendingReject = encoded.reason
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            editFailed = true
        }
        when {
            editFailed -> JournalUpdateResult.Failed(load())
            transformFailed -> JournalUpdateResult.Failed(load())
            pendingCommit != null -> JournalUpdateResult.Committed(pendingCommit!!)
            pendingReject != null -> JournalUpdateResult.Rejected(pendingReject!!, lastState)
            else -> JournalUpdateResult.Failed(load())
        }
    }

    override suspend fun clearAll() {
        mutex.withLock {
            try {
                dataStore.edit { prefs ->
                    prefs.remove(JOURNAL_KEY)
                    prefs.remove(BACKUP_KEY)
                    prefs.remove(FILE_RESET_KEY)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fail closed: clear is best-effort and must never crash.
            }
            val backup = corruptBackupFile
            if (backup != null) {
                try {
                    if (backup.exists() && !backup.delete()) {
                        // Best-effort removal; DataStore preferences are still cleared.
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort file cleanup; never crash clear.
                }
            }
        }
    }

    override suspend fun clearRule(ruleId: String) {
        if (!TransferJournal.isValidRuleId(ruleId)) return
        mutex.withLock {
            try {
                dataStore.edit { prefs ->
                    val raw = prefs[JOURNAL_KEY] ?: return@edit
                    when (val decoded = TransferJournalCodec.decode(raw)) {
                        is JournalDecodeResult.Valid -> {
                            val next = TransferJournal.normalizeState(
                                TransferJournal.removeRule(decoded.state, ruleId),
                            )
                            when (val encoded = TransferJournalCodec.encode(next)) {
                                is JournalEncodeResult.Valid -> prefs[JOURNAL_KEY] = encoded.json
                                is JournalEncodeResult.Invalid -> {
                                    // Valid raw that could not be re-encoded is not
                                    // corrupt: preserve it untouched and never copy it
                                    // into the corrupt backup.
                                }
                            }
                        }
                        is JournalDecodeResult.Invalid -> {
                            // Fail closed: preserve raw corrupt value and its backup.
                            prefs[BACKUP_KEY] = raw
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort clear must never crash.
            }
        }
    }

    override suspend fun corruptBackup(): String? = try {
        dataStore.data.first()[BACKUP_KEY]
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun preserveCorruptJson(raw: String) {
        try {
            dataStore.edit { prefs ->
                if (prefs[JOURNAL_KEY] == raw && prefs[BACKUP_KEY] != raw) {
                    prefs[BACKUP_KEY] = raw
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort backup; load still returns empty fail-closed.
        }
    }

    private fun emptyState(): JournalState = JournalState()

    private object JournalDataStore {
        @Volatile
        private var instance: DataStore<Preferences>? = null

        fun get(context: Context): DataStore<Preferences> =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(appContext: Context): DataStore<Preferences> =
            createDataStore(
                produceFile = { File(appContext.noBackupFilesDir, FILE_NAME) },
                corruptBackupFile = File(appContext.noBackupFilesDir, CORRUPT_BACKUP_FILE_NAME),
            )
    }

    companion object {
        const val DATASTORE_NAME = "transfer_journal"
        const val FILE_NAME = "transfer_journal.preferences_pb"
        const val CORRUPT_BACKUP_FILE_NAME = "transfer_journal_corrupt_backup.preferences_pb"

        internal const val PREF_JOURNAL_KEY = "journal_json"
        internal const val PREF_CORRUPT_BACKUP_KEY = "journal_corrupt_backup_json"
        internal const val PREF_FILE_RESET_KEY = "journal_file_reset"

        private val JOURNAL_KEY = stringPreferencesKey(PREF_JOURNAL_KEY)
        private val BACKUP_KEY = stringPreferencesKey(PREF_CORRUPT_BACKUP_KEY)
        private val FILE_RESET_KEY = stringPreferencesKey(PREF_FILE_RESET_KEY)

        /**
         * Creates a bounded Preferences DataStore with the journal corruption
         * handler. Production calls this with `noBackupFilesDir` paths; tests
         * pass an isolated temporary file/directory and optional scope.
         */
        internal fun createDataStore(
            produceFile: () -> File,
            corruptBackupFile: File? = null,
            scope: CoroutineScope? = null,
        ): DataStore<Preferences> {
            val corruptionHandler = ReplaceFileCorruptionHandler {
                val backup = corruptBackupFile
                if (backup != null) {
                    val source = produceFile()
                    if (source.isFile) {
                        try {
                            val parent = backup.parentFile
                            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                                throw IOException(
                                    "Unable to create corrupt journal backup directory",
                                )
                            }
                            source.copyTo(backup, overwrite = true)
                        } catch (e: IOException) {
                            // Fail closed: do not reset the corrupt file if its
                            // raw bytes could not be preserved first.
                            throw e
                        } catch (e: Exception) {
                            throw IOException(
                                "Unable to preserve corrupt journal file",
                                e,
                            )
                        }
                    }
                }
                preferencesOf(FILE_RESET_KEY to "1")
            }
            return if (scope == null) {
                PreferenceDataStoreFactory.create(
                    corruptionHandler = corruptionHandler,
                    produceFile = produceFile,
                )
            } else {
                PreferenceDataStoreFactory.create(
                    scope = scope,
                    corruptionHandler = corruptionHandler,
                    produceFile = produceFile,
                )
            }
        }
    }
}
