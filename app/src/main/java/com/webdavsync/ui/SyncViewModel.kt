package com.webdavsync.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppState
import com.webdavsync.data.Store
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.toConfigState
import com.webdavsync.sync.ActiveTransfer
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferState
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.SyncWorker
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns manual "Sync now" runs. The sync itself runs as a unique foreground
 * WorkManager job (with the user's tap acting as the start while the app is
 * visible), so rotation, backgrounding or process death no longer cancel the
 * run or lose its bookkeeping; the ViewModel only observes WorkManager state
 * and emits a one-line result message when the job finishes.
 */
class SyncViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val store = Store(appContext)
    private val workManager = WorkManager.getInstance(appContext)

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /**
     * One-shot completion message retained until the UI acknowledges it, so a
     * result that arrives during a rotation gap is not lost. StateFlow (not
     * SharedFlow replay) avoids re-showing an already-consumed message.
     */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var sawRunning = false
    private var runStartedAt = 0L

    init {
        viewModelScope.launch {
            combine(
                workManager.getWorkInfosForUniqueWorkFlow(MANUAL_WORK_NAME),
                workManager.getWorkInfosForUniqueWorkFlow(SyncScheduler.PERIODIC_WORK_NAME),
            ) { manual, periodic -> manual to periodic }.collect { (manualInfos, periodicInfos) ->
                val info = manualInfos.firstOrNull()
                val manualRunning = info != null && !info.state.isFinished
                // Scheduled/background runs are visible too (only while actually
                // RUNNING, not while merely enqueued waiting for constraints).
                val backgroundRunning = periodicInfos.any { it.state == WorkInfo.State.RUNNING }
                _busy.value = manualRunning || backgroundRunning
                if (manualRunning) {
                    if (!sawRunning) {
                        sawRunning = true
                        runStartedAt = System.currentTimeMillis()
                    }
                } else if (sawRunning) {
                    sawRunning = false
                    _message.value = resultMessage()
                }
            }
        }
    }

    /** Enqueues a manual run; ignored while a manual run is already queued/running. */
    fun syncNow() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(SyncWorker.KEY_MANUAL to true))
            .addTag(MANUAL_TAG)
            .build()
        workManager.enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /** Called by the UI after showing [message] so it is not shown twice. */
    fun clearMessage() {
        _message.value = null
    }

    /** Requests cooperative pause of the active run, if one is still owned. */
    fun pauseActiveTransfer(): Boolean {
        val run = ActiveTransferControl.currentRun() ?: return false
        if (run.control.isCancelled || run.control.isPaused) return false
        if (run.control.state != TransferState.IDLE && run.control.state != TransferState.RUNNING) {
            return false
        }
        run.control.requestPause()
        return true
    }

    /** Resumes an active paused run; returns false when paused state is past run. */
    fun resumeActiveTransfer(): Boolean {
        val run = ActiveTransferControl.currentRun() ?: return false
        if (run.control.state != TransferState.PAUSED) return false
        run.control.requestResume()
        return true
    }

    /** Requests cooperative cancel of the active run, if one is registered. */
    fun cancelActiveTransfer(): Boolean {
        val run = ActiveTransferControl.currentRun() ?: return false
        if (run.control.isCancelled) return false
        run.control.requestCancel()
        return true
    }

    /** Dismisses a retained paused card when no worker control is active. */
    fun clearPausedTransfer() {
        if (ActiveTransferControl.currentRun() == null) {
            ActiveTransfer.clear()
        }
    }

    private suspend fun resultMessage(): String {
        val loaded = runCatching { store.load() }.getOrNull()
        val latest = loaded?.logs?.lastOrNull()
        return if (latest != null && latest.timestampEpochMs >= runStartedAt) {
            val shown = loaded?.let { SecurityUi.redactLogForDisplay(latest, it) } ?: latest
            val firstLine = SyncPresentation.firstNonBlankLine(shown.message).orEmpty()
            "${shown.title}: $firstLine"
        } else {
            // No new log entry: either another sync was already running and
            // handled the work, or all rules were disabled.
            "Sync finished — no new log entries (another sync may already have been running)."
        }
    }

    companion object {
        const val MANUAL_WORK_NAME = "webdav-sync-manual"
        private const val MANUAL_TAG = "manual-sync"
    }
}


/**
 * Activity-scoped holder for a prepared SEC-04/UX-05 debug bundle export.
 * Survives configuration changes and lock-gate disposal (rotation, locking
 * and unlocking, or returning from the document picker behind the lock gate):
 * the bounded JSON bytes stay in memory instead of being lost with a
 * composable's state or risking a TransactionTooLargeException in saved state.
 * The pending payload is cleared after a successful write, picker cancel, or
 * write error; the result message is retained until the UI replaces it.
 */
class DebugBundleExportViewModel(application: Application) : AndroidViewModel(application) {

    private val stateLock = Any()
    private val _pending = MutableStateFlow<SecurityUi.PendingDebugBundle?>(null)
    val pending: StateFlow<SecurityUi.PendingDebugBundle?> = _pending.asStateFlow()

    private val _exporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = _exporting.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private fun currentState(): SecurityUi.DebugBundleExportState =
        SecurityUi.DebugBundleExportState(
            pending = _pending.value,
            exporting = _exporting.value,
            message = _message.value,
        )

    private fun publish(state: SecurityUi.DebugBundleExportState) {
        _pending.value = state.pending
        _exporting.value = state.exporting
        _message.value = state.message
    }

    /**
     * Stores a validated, bounded payload and marks export in progress.
     * Rejects invalid payloads and concurrent calls while a write is already in
     * progress; a new valid payload overwrites an idle pending one and clears
     * any stale message.
     */
    fun preparePending(
        level: com.webdavsync.sync.LogRedactionLevel,
        bytes: ByteArray,
        nowMs: Long,
    ): Boolean = synchronized(stateLock) {
        val (next, ok) = SecurityUi.prepareDebugBundleExport(
            currentState(),
            level,
            bytes,
            nowMs,
        )
        if (ok) publish(next)
        ok
    }

    fun cancelPending(message: String = SecurityUi.DEBUG_BUNDLE_EXPORT_CANCELLED_MESSAGE) {
        synchronized(stateLock) {
            publish(SecurityUi.cancelDebugBundleExport(currentState(), message))
        }
    }

    /**
     * Handles the SAF create-document result. Writes on the ViewModel's scope
     * so rotation/config changes during the write do not cancel it; the
     * caller passes an application context.
     */
    fun onPickerResult(context: Context, uri: Uri?) {
        val prepared = synchronized(stateLock) { _pending.value }
        if (uri == null || prepared == null) {
            cancelPending()
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("Could not open the selected file.")
                    output.use { it.write(prepared.bytes) }
                }
                synchronized(stateLock) {
                    publish(
                        SecurityUi.debugBundleExportWriteSucceeded(
                            currentState(),
                            prepared,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    publish(
                        SecurityUi.debugBundleExportWriteCancelled(
                            currentState(),
                            prepared,
                        ),
                    )
                }
                throw e
            } catch (_: Exception) {
                synchronized(stateLock) {
                    publish(
                        SecurityUi.debugBundleExportWriteFailed(
                            currentState(),
                            prepared,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Called by the UI after consuming [message] so a one-shot result is not
     * replayed after recomposition/tab changes. Returns the consumed message.
     */
    fun consumeMessage(): String? = synchronized(stateLock) {
        val consumed = _message.value
        publish(SecurityUi.clearDebugBundleExportMessage(currentState()))
        consumed
    }

    fun clearMessage() {
        synchronized(stateLock) {
            publish(SecurityUi.clearDebugBundleExportMessage(currentState()))
        }
    }
}


/**
 * Activity-scoped SEC-02 encrypted configuration export/import operations.
 * Survives rotation and lock-gate disposal: prepared archive bytes and picked
 * import bytes stay in memory (never in saved state), slow PBKDF2 encryption
 * and decryption run off the main thread, and SAF results are routed back by
 * the root Activity launchers. Passphrases are never stored in state fields,
 * logs or messages; the UI clears its visible passphrase fields on completion
 * or cancel.
 */
class ConfigArchiveViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val store = Store(appContext)
    private val stateLock = Any()

    private val _export = MutableStateFlow(ConfigArchiveUi.ConfigExportState())
    val export: StateFlow<ConfigArchiveUi.ConfigExportState> = _export.asStateFlow()

    private val _import = MutableStateFlow(ConfigArchiveUi.ConfigImportState())
    val import: StateFlow<ConfigArchiveUi.ConfigImportState> = _import.asStateFlow()

    @Volatile
    private var exportJob: Job? = null

    @Volatile
    private var importJob: Job? = null

    /**
     * Starts encrypting [appState]'s configuration off the main thread. The
     * passphrase is captured only by this coroutine (never stored in state or
     * logged). On success the pending archive awaits the SAF create-document
     * picker; warnings/errors are secret-free.
     */
    fun startExport(
        appState: AppState,
        passphrase: String,
        includeSecrets: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val configState = appState.toConfigState()
        val started = synchronized(stateLock) {
            val (next, ok) = ConfigArchiveUi.startConfigExport(_export.value)
            if (ok) _export.value = next
            ok
        }
        if (!started) return
        val appVersion = com.webdavsync.BuildConfig.VERSION_NAME
        exportJob = viewModelScope.launch {
            try {
                val (archiveBytes, summary) = withContext(Dispatchers.IO) {
                    val collection = if (includeSecrets) {
                        ConfigArchiveUi.collectSecretsForExport(configState) { encoded, context ->
                            KeystoreCrypto.decrypt(encoded, context)
                        }
                    } else {
                        null
                    }
                    val archive = ConfigArchive.export(
                        state = configState,
                        passphrase = passphrase,
                        includeSecrets = includeSecrets,
                        secrets = collection?.secrets,
                        createdAtEpochMs = nowMs,
                        appVersion = appVersion,
                    )
                    archive.toByteArray(Charsets.UTF_8) to
                        ConfigArchiveUi.summarizeExport(configState, includeSecrets, collection)
                }
                ensureActive()
                synchronized(stateLock) {
                    _export.value = ConfigArchiveUi.finishConfigExportEncryption(
                        _export.value,
                        archiveBytes,
                        nowMs,
                        summary,
                    )
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (_export.value.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING) {
                        _export.value = ConfigArchiveUi.cancelConfigExport(_export.value)
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (_export.value.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING) {
                        _export.value = ConfigArchiveUi.failConfigExport(
                            _export.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                        )
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (_export.value.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING) {
                        _export.value = ConfigArchiveUi.failConfigExport(
                            _export.value,
                            ConfigArchiveUi.EXPORT_FAILED_MESSAGE,
                        )
                    }
                }
            }
        }
    }

    /** Cancels an in-progress encryption and clears the pending archive. */
    fun cancelExport() {
        exportJob?.cancel()
        synchronized(stateLock) {
            val current = _export.value
            if (current.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING ||
                current.phase == ConfigArchiveUi.ExportPhase.AWAITING_LOCATION
            ) {
                _export.value = ConfigArchiveUi.cancelConfigExport(current)
            }
        }
    }

    /**
     * Claims the pending archive for picker launch (transitioning out of
     * AWAITING_LOCATION so rotation cannot reopen the picker twice). Returns
     * the suggested filename, or null when nothing is awaiting a location.
     */
    fun beginExportPickerLaunch(): String? = synchronized(stateLock) {
        val (fileName, next) = ConfigArchiveUi.beginConfigExportPickerLaunch(_export.value)
        if (fileName != null) _export.value = next
        fileName
    }

    fun onExportPickerLaunchFailed() {
        synchronized(stateLock) {
            val current = _export.value
            if (current.phase == ConfigArchiveUi.ExportPhase.AWAITING_LOCATION ||
                current.phase == ConfigArchiveUi.ExportPhase.PICKER_OPEN
            ) {
                _export.value = ConfigArchiveUi.failConfigExport(
                    current,
                    ConfigArchiveUi.PICKER_ERROR_MESSAGE,
                )
            }
        }
    }

    /** Handles the SAF CreateDocument result; writes archive bytes on IO. */
    fun onExportPickerResult(context: Context, uri: Uri?) {
        val targetUri = uri
        if (targetUri == null) {
            synchronized(stateLock) {
                val current = _export.value
                if (current.phase == ConfigArchiveUi.ExportPhase.PICKER_OPEN) {
                    _export.value = ConfigArchiveUi.cancelConfigExport(current)
                }
            }
            return
        }
        var written: ConfigArchiveUi.PendingConfigExport? = null
        synchronized(stateLock) {
            val current = _export.value
            if (current.phase != ConfigArchiveUi.ExportPhase.PICKER_OPEN) return
            val (pending, next) = ConfigArchiveUi.beginConfigExportWrite(current)
            _export.value = next
            written = pending
        }
        val pending = written ?: return
        exportJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = context.applicationContext.contentResolver
                        .openOutputStream(targetUri, "wt")
                        ?: throw IOException("Could not open the selected file.")
                    output.use { it.write(pending.bytes) }
                }
                synchronized(stateLock) {
                    _export.value = ConfigArchiveUi.configExportWriteSucceeded(_export.value, pending)
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    _export.value = ConfigArchiveUi.configExportWriteCancelled(_export.value, pending)
                }
                throw e
            } catch (_: Exception) {
                synchronized(stateLock) {
                    _export.value = ConfigArchiveUi.configExportWriteFailed(_export.value, pending)
                }
            }
        }
    }

    /** Consumes the one-shot export message so rotation does not replay it. */
    fun consumeExportMessage(): String? = synchronized(stateLock) {
        val consumed = _export.value.message
        _export.value = ConfigArchiveUi.clearExportMessage(_export.value)
        consumed
    }

    fun dismissExportSummary() {
        synchronized(stateLock) {
            _export.value = ConfigArchiveUi.dismissExportSummary(_export.value)
        }
    }

    /**
     * Handles the SAF OpenDocument result: reads at most 16 MiB off the main
     * thread into a pending import, then the UI prompts for passphrase/mode.
     */
    fun onImportPickerResult(context: Context, uri: Uri?) {
        val targetUri = uri
        if (targetUri == null) {
            synchronized(stateLock) {
                if (_import.value.phase == ConfigArchiveUi.ImportPhase.IDLE) {
                    _import.value = ConfigArchiveUi.cancelConfigImport(_import.value)
                }
            }
            return
        }
        val started = synchronized(stateLock) {
            val (next, ok) = ConfigArchiveUi.startConfigImportRead(_import.value)
            if (ok) _import.value = next
            ok
        }
        if (!started) return
        importJob = viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val input = context.applicationContext.contentResolver.openInputStream(targetUri)
                        ?: throw IOException("Could not open the selected file.")
                    input.use { ConfigArchiveUi.readArchiveBounded(it) }
                }
                val displayName = ConfigArchiveUi.defaultDisplayName(targetUri.toString())
                synchronized(stateLock) {
                    _import.value = ConfigArchiveUi.finishConfigImportRead(
                        _import.value,
                        bytes,
                        displayName,
                    )
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.READING) {
                        _import.value = ConfigArchiveUi.cancelConfigImport(_import.value)
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.READING) {
                        _import.value = ConfigArchiveUi.failConfigImportRead(
                            _import.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                        )
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.READING) {
                        _import.value = ConfigArchiveUi.failConfigImportRead(
                            _import.value,
                            ConfigArchiveUi.IMPORT_READ_ERROR_MESSAGE,
                        )
                    }
                }
            }
        }
    }

    /**
     * Validates the passphrase and starts decrypting/importing the pending
     * archive off the main thread. Persistence and reschedule run after the
     * cancellable decrypt phase completes; secret re-encryption failures are
     * applied without plaintext plus warnings, never silently.
     */
    fun startImport(
        passphrase: String,
        mode: ImportMode,
        conflictPolicy: MergeConflictPolicy,
    ): Boolean {
        val validation = ConfigArchiveUi.validateImportPassphrase(passphrase)
        if (validation != null) {
            synchronized(stateLock) {
                val current = _import.value
                if (current.dialogVisible) _import.value = current.copy(message = validation)
            }
            return false
        }
        var pendingBytes: ByteArray? = null
        synchronized(stateLock) {
            val current = _import.value
            pendingBytes = current.pending?.bytes
            val (next, ok) = ConfigArchiveUi.startConfigImportApply(current)
            if (!ok) return false
            _import.value = next
        }
        val archiveBytes = pendingBytes ?: return false
        val options = ConfigArchiveUi.optionsFor(mode, conflictPolicy)
        importJob = viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val current = store.load()
                    val result = ConfigArchive.importArchive(
                        archive = archiveBytes,
                        passphrase = passphrase,
                        existing = current.toConfigState(),
                        options = options,
                    )
                    ensureActive()
                    val reencrypted = ConfigArchiveUi.reencryptImportedSecrets(
                        state = result.state,
                        secrets = result.secrets,
                    ) { plain, context ->
                        KeystoreCrypto.encrypt(plain, context)
                    }
                    Triple(result, reencrypted, current)
                }
                ensureActive()
                val (result, reencrypted, current) = prepared
                val summary = withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        val imported = ConfigArchiveUi.applyImportedConfig(current, reencrypted.state)
                        store.saveSettings(imported.settings)
                        store.saveProfiles(imported.profiles)
                        // Rules and sync records are saved in one atomic DataStore edit.
                        store.updateRulesAndSynced { _, _, _ ->
                            imported.rules to imported.syncedFiles
                        }
                        SyncScheduler.schedule(appContext, imported.settings, imported.rules)
                    }
                    val summary = ConfigArchiveUi.summarizeImport(result, reencrypted, conflictPolicy)
                    synchronized(stateLock) {
                        _import.value = ConfigArchiveUi.finishConfigImportApply(_import.value, summary)
                    }
                    summary
                }
                summary
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.IMPORTING) {
                        _import.value = ConfigArchiveUi.cancelConfigImport(_import.value)
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.IMPORTING) {
                        _import.value = ConfigArchiveUi.failConfigImportApply(
                            _import.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                        )
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (_import.value.phase == ConfigArchiveUi.ImportPhase.IMPORTING) {
                        _import.value = ConfigArchiveUi.failConfigImportApply(
                            _import.value,
                            ConfigArchiveUi.IMPORT_FAILED_MESSAGE,
                        )
                    }
                }
            }
        }
        return true
    }

    /** Cancels a read/import or closes the passphrase dialog (clears pending). */
    fun cancelImport() {
        val phase = synchronized(stateLock) { _import.value.phase }
        if (phase == ConfigArchiveUi.ImportPhase.READING ||
            phase == ConfigArchiveUi.ImportPhase.IMPORTING
        ) {
            importJob?.cancel()
        }
        synchronized(stateLock) {
            val current = _import.value
            if (current.phase == ConfigArchiveUi.ImportPhase.READY ||
                current.phase == ConfigArchiveUi.ImportPhase.READING ||
                current.phase == ConfigArchiveUi.ImportPhase.IMPORTING
            ) {
                _import.value = ConfigArchiveUi.cancelConfigImport(current)
            }
        }
    }

    fun consumeImportMessage(): String? = synchronized(stateLock) {
        val consumed = _import.value.message
        _import.value = ConfigArchiveUi.clearImportMessage(_import.value)
        consumed
    }

    fun dismissImportSummary() {
        synchronized(stateLock) {
            _import.value = ConfigArchiveUi.dismissImportSummary(_import.value)
        }
    }
}
