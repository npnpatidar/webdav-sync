package com.webdavsync.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.webdavsync.automation.AutomationPluginApprovalStore
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppState
import com.webdavsync.data.Store
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.OpenedConfigArchive
import com.webdavsync.sync.toConfigState
import com.webdavsync.sync.ActiveTransfer
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.TransferState
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.SyncWorker
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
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

    /** One-shot safety-blocked manual run awaiting explicit user confirmation. */
    private val _pendingSafetyBlock = MutableStateFlow<SafetyUi.BlockedDialogModel?>(null)
    val pendingSafetyBlock: StateFlow<SafetyUi.BlockedDialogModel?> = _pendingSafetyBlock.asStateFlow()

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
                        _pendingSafetyBlock.value = null
                        runStartedAt = System.currentTimeMillis()
                    }
                } else if (sawRunning) {
                    sawRunning = false
                    safetyBlockModel(info)?.let { _pendingSafetyBlock.value = it }
                    _message.value = resultMessage()
                }
            }
        }
    }

    /** Enqueues a manual run; ignored while a manual run is already queued/running. */
    fun syncNow(safetyApproval: SafetyApproval? = null) {
        val meteredNetwork = currentNetworkMetered()
        val input = if (safetyApproval == null) {
            workDataOf(
                SyncWorker.KEY_MANUAL to true,
                SyncWorker.KEY_METERED_NETWORK to meteredNetwork,
            )
        } else {
            workDataOf(
                SyncWorker.KEY_MANUAL to true,
                SyncWorker.KEY_SAFETY_RULE_ID to safetyApproval.ruleId,
                SyncWorker.KEY_SAFETY_FINGERPRINT to safetyApproval.fingerprint,
                SyncWorker.KEY_SAFETY_EXPIRES_AT to safetyApproval.expiresAtEpochMs,
                SyncWorker.KEY_SAFETY_NONCE to safetyApproval.nonce,
                SyncWorker.KEY_METERED_NETWORK to meteredNetwork,
            )
        }
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(input)
            .addTag(MANUAL_TAG)
            .build()
        workManager.enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * XFER-04 manual-sync metered-network hint from the active Android
     * network. Missing capability/service/network (unknown) is treated as
     * metered conservatively so mobile bandwidth limits still apply; the
     * worker re-reads live capabilities at execution time and prefers them.
     * Conflict resolution in the UI also uses this hint for its effective
     * bandwidth profile.
     */
    fun currentNetworkMetered(): Boolean = currentNetworkMetered(appContext)

    /**
     * User confirmed "Delete and sync once" for [model]: builds a short-lived
     * one-shot approval for that exact rule + plan fingerprint and enqueues a
     * fresh manual run. Never persisted in app settings/state. Returns false
     * when the model cannot be confirmed or a run is already active.
     */
    fun approveBlockedAndSync(
        model: SafetyUi.BlockedDialogModel,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (_busy.value) return false
        val approval = SafetyUi.confirmationApproval(model, nowMs) ?: return false
        _pendingSafetyBlock.value = null
        syncNow(approval)
        return true
    }

    fun cancelPendingSafetyBlock() {
        _pendingSafetyBlock.value = null
    }

    private fun safetyBlockModel(info: WorkInfo?): SafetyUi.BlockedDialogModel? {
        if (info == null || info.state != WorkInfo.State.SUCCEEDED) return null
        val data = info.outputData
        if (!data.getBoolean(SyncWorker.OUTPUT_SAFETY_BLOCKED, false)) return null
        return SafetyUi.blockedDialogModel(
            ruleId = data.getString(SyncWorker.OUTPUT_SAFETY_RULE_ID).orEmpty(),
            ruleName = data.getString(SyncWorker.OUTPUT_SAFETY_RULE_NAME).orEmpty(),
            reason = data.getString(SyncWorker.OUTPUT_SAFETY_REASON),
            deleteCount = data.getInt(SyncWorker.OUTPUT_SAFETY_DELETE_COUNT, 0),
            totalCount = data.getInt(SyncWorker.OUTPUT_SAFETY_TOTAL_COUNT, 0),
            percent = data.getDouble(SyncWorker.OUTPUT_SAFETY_PERCENT, 0.0),
            fingerprint = data.getString(SyncWorker.OUTPUT_SAFETY_FINGERPRINT).orEmpty(),
            message = data.getString(SyncWorker.OUTPUT_SAFETY_MESSAGE),
        )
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

    /**
     * Dismisses a retained paused card when no worker control is active.
     * Returns true when a retained snapshot was actually cleared so the caller
     * can also dismiss its paused notification and cancel pending retry work.
     */
    fun clearPausedTransfer(): Boolean {
        if (ActiveTransferControl.currentRun() != null) return false
        val hadSnapshot = ActiveTransfer.current() != null
        ActiveTransfer.clear()
        return hadSnapshot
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

        /**
         * Pure conservative metered decision used by [currentNetworkMetered]:
         * missing active network/capabilities (unknown) is metered; otherwise
         * map NET_CAPABILITY_NOT_METERED through [Bandwidth.meteredFromCapabilities].
         */
        internal fun networkMeteredFromState(
            activeNetworkPresent: Boolean,
            capabilitiesPresent: Boolean,
            notMeteredCapabilityPresent: Boolean?,
        ): Boolean = if (!activeNetworkPresent || !capabilitiesPresent) {
            true
        } else {
            Bandwidth.meteredFromCapabilities(
                notMeteredCapabilityPresent = notMeteredCapabilityPresent,
                connected = true,
            )
        }

        /**
         * XFER-04 network-state helper usable from composables (manual sync
         * enqueue + conflict-resolution engine creation). Conservative on any
         * missing/exception path: unknown is treated as metered.
         */
        @SuppressLint("MissingPermission")
        fun currentNetworkMetered(context: Context): Boolean = runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val network = cm?.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            networkMeteredFromState(
                activeNetworkPresent = network != null,
                capabilitiesPresent = caps != null,
                notMeteredCapabilityPresent = caps?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                ),
            )
        }.getOrDefault(true)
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
 *
 * Every async operation owns a generation token. Starting increments the
 * state generation, cancel invalidates the token and increments generation,
 * and stale coroutine completions/errors are ignored unless their token is
 * still current. Import has a non-cancellable APPLYING phase in which the
 * fresh-state merge and single atomic config write happen; Stop/Cancel is
 * disabled and ignored in that phase.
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

    /** Current coroutine-owning token, or null when no job may mutate state. */
    private var exportToken: Long? = null
    private var importToken: Long? = null

    private fun currentExportTokenLocked(token: Long): Boolean =
        exportToken == token && _export.value.generation == token

    private fun currentImportTokenLocked(token: Long): Boolean =
        importToken == token && _import.value.generation == token

    private fun isSyncActive(): Boolean {
        if (ActiveTransferControl.currentRun() != null) return true
        val snapshot = ActiveTransfer.current() ?: return false
        return snapshot.control != null && snapshot.isActive && !snapshot.cancelled
    }

    private data class PreparedImport(
        val opened: OpenedConfigArchive,
        val preEncrypted: ConfigArchiveUi.PreEncryptedSecrets,
    )

    private class ImportSyncActiveException : Exception()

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
        if (isSyncActive()) {
            synchronized(stateLock) {
                if (_export.value.phase == ConfigArchiveUi.ExportPhase.IDLE) {
                    _export.value = _export.value.copy(
                        message = ConfigArchiveUi.EXPORT_SYNC_ACTIVE_MESSAGE,
                    )
                }
            }
            return
        }
        var token = 0L
        val started = synchronized(stateLock) {
            val (next, ok) = ConfigArchiveUi.startConfigExport(_export.value)
            if (!ok) return@synchronized false
            _export.value = next
            token = next.generation
            exportToken = token
            true
        }
        if (!started) return
        val appVersion = com.webdavsync.BuildConfig.VERSION_NAME
        var passphraseRef: String? = passphrase
        exportJob = viewModelScope.launch {
            try {
                val (archiveBytes, summary) = withContext(Dispatchers.IO) {
                    val coroutineCtx = currentCoroutineContext()
                    coroutineCtx.ensureActive()
                    val collection = if (includeSecrets) {
                        ConfigArchiveUi.collectSecretsForExport(
                            state = configState,
                            decrypt = { encoded, context ->
                                KeystoreCrypto.decrypt(encoded, context)
                            },
                            checkCancelled = { coroutineCtx.ensureActive() },
                        )
                    } else {
                        null
                    }
                    coroutineCtx.ensureActive()
                    val archive = ConfigArchive.export(
                        state = configState,
                        passphrase = passphraseRef ?: throw IllegalStateException("Missing passphrase."),
                        includeSecrets = includeSecrets,
                        secrets = collection?.secrets,
                        createdAtEpochMs = nowMs,
                        appVersion = appVersion,
                    )
                    passphraseRef = null
                    coroutineCtx.ensureActive()
                    archive.toByteArray(Charsets.UTF_8) to
                        ConfigArchiveUi.summarizeExport(configState, includeSecrets, collection)
                }
                passphraseRef = null
                ensureActive()
                synchronized(stateLock) {
                    if (currentExportTokenLocked(token)) {
                        _export.value = ConfigArchiveUi.finishConfigExportEncryption(
                            _export.value,
                            archiveBytes,
                            nowMs,
                            summary,
                            expectedGeneration = token,
                        )
                        exportToken = null
                    }
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (currentExportTokenLocked(token)) {
                        _export.value = ConfigArchiveUi.cancelConfigExport(
                            _export.value,
                            expectedGeneration = token,
                        )
                        exportToken = null
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (currentExportTokenLocked(token)) {
                        _export.value = ConfigArchiveUi.failConfigExport(
                            _export.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                            expectedGeneration = token,
                        )
                        exportToken = null
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (currentExportTokenLocked(token)) {
                        _export.value = ConfigArchiveUi.failConfigExport(
                            _export.value,
                            ConfigArchiveUi.EXPORT_FAILED_MESSAGE,
                            expectedGeneration = token,
                        )
                        exportToken = null
                    }
                }
            } finally {
                passphraseRef = null
            }
        }
    }

    /** Cancels an in-progress encryption and clears the pending archive. */
    fun cancelExport() {
        var job: Job? = null
        synchronized(stateLock) {
            val current = _export.value
            if (current.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING ||
                current.phase == ConfigArchiveUi.ExportPhase.AWAITING_LOCATION
            ) {
                exportToken = null
                _export.value = ConfigArchiveUi.cancelConfigExport(current)
                job = exportJob
            }
        }
        job?.cancel()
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
                    expectedGeneration = current.generation,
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
                    _export.value = ConfigArchiveUi.cancelConfigExport(
                        current,
                        expectedGeneration = current.generation,
                    )
                }
            }
            return
        }
        var written: ConfigArchiveUi.PendingConfigExport? = null
        var token = 0L
        synchronized(stateLock) {
            val current = _export.value
            if (current.phase != ConfigArchiveUi.ExportPhase.PICKER_OPEN) return
            val (pending, next) = ConfigArchiveUi.beginConfigExportWrite(current)
            _export.value = next
            written = pending
            token = next.generation
            exportToken = token
        }
        val pending = written ?: return
        val writeToken = token
        exportJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = context.applicationContext.contentResolver
                        .openOutputStream(targetUri, "wt")
                        ?: throw IOException("Could not open the selected file.")
                    output.use { it.write(pending.bytes) }
                }
                synchronized(stateLock) {
                    if (currentExportTokenLocked(writeToken)) {
                        _export.value = ConfigArchiveUi.configExportWriteSucceeded(
                            _export.value,
                            pending,
                            expectedGeneration = writeToken,
                        )
                        exportToken = null
                    }
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (currentExportTokenLocked(writeToken)) {
                        _export.value = ConfigArchiveUi.configExportWriteCancelled(
                            _export.value,
                            pending,
                            expectedGeneration = writeToken,
                        )
                        exportToken = null
                    }
                }
                throw e
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (currentExportTokenLocked(writeToken)) {
                        _export.value = ConfigArchiveUi.configExportWriteFailed(
                            _export.value,
                            pending,
                            expectedGeneration = writeToken,
                        )
                        exportToken = null
                    }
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
        if (isSyncActive()) {
            synchronized(stateLock) {
                if (_import.value.phase == ConfigArchiveUi.ImportPhase.IDLE) {
                    _import.value = _import.value.copy(
                        message = ConfigArchiveUi.IMPORT_SYNC_ACTIVE_MESSAGE,
                    )
                }
            }
            return
        }
        var token = 0L
        val started = synchronized(stateLock) {
            val (next, ok) = ConfigArchiveUi.startConfigImportRead(_import.value)
            if (!ok) return@synchronized false
            _import.value = next
            token = next.generation
            importToken = token
            true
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
                ensureActive()
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.finishConfigImportRead(
                            _import.value,
                            bytes,
                            displayName,
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.cancelConfigImport(
                            _import.value,
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.failConfigImportRead(
                            _import.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.failConfigImportRead(
                            _import.value,
                            ConfigArchiveUi.IMPORT_READ_ERROR_MESSAGE,
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
            }
        }
    }

    /**
     * Validates the passphrase and starts decrypting/importing the pending
     * archive off the main thread. The cancellable phase only decrypts and
     * pre-encrypts archive secrets; the non-cancellable APPLYING phase merges
     * against fresh persisted state inside ONE atomic DataStore transaction
     * (rechecking that no sync is active) and reschedules after success.
     * Secret re-encryption failures are applied without plaintext plus
     * warnings, never silently.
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
        if (isSyncActive()) {
            synchronized(stateLock) {
                val current = _import.value
                if (current.dialogVisible) {
                    _import.value = current.copy(message = ConfigArchiveUi.IMPORT_SYNC_ACTIVE_MESSAGE)
                }
            }
            return false
        }
        var pendingBytes: ByteArray? = null
        var token = 0L
        synchronized(stateLock) {
            val current = _import.value
            pendingBytes = current.pending?.bytes
            val (next, ok) = ConfigArchiveUi.startConfigImportApply(current)
            if (!ok) return false
            _import.value = next
            token = next.generation
            importToken = token
        }
        val archiveBytes = pendingBytes
        if (archiveBytes == null) {
            synchronized(stateLock) {
                if (currentImportTokenLocked(token)) {
                    importToken = null
                    _import.value = ConfigArchiveUi.cancelConfigImport(
                        _import.value,
                        expectedGeneration = token,
                    )
                }
            }
            return false
        }
        val options = ConfigArchiveUi.optionsFor(mode, conflictPolicy)
        var passphraseRef: String? = passphrase
        importJob = viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val coroutineCtx = currentCoroutineContext()
                    coroutineCtx.ensureActive()
                    val opened = ConfigArchive.openArchive(
                        archive = archiveBytes,
                        passphrase = passphraseRef ?: throw IllegalStateException("Missing passphrase."),
                    )
                    passphraseRef = null
                    coroutineCtx.ensureActive()
                    val preEncrypted = ConfigArchiveUi.preEncryptImportedSecrets(
                        secrets = opened.secrets,
                        encrypt = { plain, context -> KeystoreCrypto.encrypt(plain, context) },
                        checkCancelled = { coroutineCtx.ensureActive() },
                    )
                    coroutineCtx.ensureActive()
                    PreparedImport(opened, preEncrypted)
                }
                passphraseRef = null
                ensureActive()

                var proceed = false
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token) &&
                        _import.value.phase == ConfigArchiveUi.ImportPhase.IMPORTING
                    ) {
                        if (isSyncActive()) {
                            _import.value = ConfigArchiveUi.failConfigImportApply(
                                _import.value,
                                ConfigArchiveUi.IMPORT_SYNC_ACTIVE_MESSAGE,
                                expectedGeneration = token,
                            )
                            importToken = null
                        } else {
                            val (applying, applyingStarted) = ConfigArchiveUi.beginConfigImportApplying(
                                _import.value,
                                expectedGeneration = token,
                            )
                            if (applyingStarted) {
                                _import.value = applying
                                proceed = true
                            } else {
                                importToken = null
                            }
                        }
                    }
                }
                if (!proceed) return@launch

                withContext(NonCancellable) applyBlock@{
                    val applied: ConfigArchiveUi.ImportApplyResult = try {
                        withContext(Dispatchers.IO) {
                            if (isSyncActive()) throw ImportSyncActiveException()
                            store.applyConfigImport { fresh ->
                                if (isSyncActive()) throw ImportSyncActiveException()
                                val merged = ConfigArchiveUi.mergeAndApplyImportedConfig(
                                    freshExisting = fresh,
                                    opened = prepared.opened,
                                    options = options,
                                    preEncrypted = prepared.preEncrypted,
                                )
                                merged.reencrypted.state to merged
                            }
                        }
                    } catch (_: ImportSyncActiveException) {
                        synchronized(stateLock) {
                            if (currentImportTokenLocked(token)) {
                                _import.value = ConfigArchiveUi.failConfigImportApply(
                                    _import.value,
                                    ConfigArchiveUi.IMPORT_SYNC_ACTIVE_MESSAGE,
                                    expectedGeneration = token,
                                )
                                importToken = null
                            }
                        }
                        return@applyBlock
                    } catch (e: ConfigArchiveException) {
                        synchronized(stateLock) {
                            if (currentImportTokenLocked(token)) {
                                _import.value = ConfigArchiveUi.failConfigImportApply(
                                    _import.value,
                                    ConfigArchiveUi.archiveErrorMessage(e),
                                    expectedGeneration = token,
                                )
                                importToken = null
                            }
                        }
                        return@applyBlock
                    } catch (_: Exception) {
                        synchronized(stateLock) {
                            if (currentImportTokenLocked(token)) {
                                _import.value = ConfigArchiveUi.failConfigImportApply(
                                    _import.value,
                                    ConfigArchiveUi.IMPORT_FAILED_MESSAGE,
                                    expectedGeneration = token,
                                )
                                importToken = null
                            }
                        }
                        return@applyBlock
                    }
                    // Import success always clears stored plugin approvals in
                    // addition to forcing automationPluginsEnabled=false, so
                    // old bundles cannot be replayed after re-enabling.
                    runCatching {
                        withContext(Dispatchers.IO) {
                            AutomationPluginApprovalStore(appContext).clear()
                        }
                    }
                    runCatching {
                        SyncScheduler.schedule(
                            appContext,
                            applied.reencrypted.state.settings,
                            applied.reencrypted.state.rules,
                        )
                    }
                    val summary = ConfigArchiveUi.summarizeImport(
                        applied.result,
                        applied.reencrypted,
                        conflictPolicy,
                    )
                    synchronized(stateLock) {
                        if (currentImportTokenLocked(token)) {
                            _import.value = ConfigArchiveUi.finishConfigImportApply(
                                _import.value,
                                summary,
                                expectedGeneration = token,
                            )
                            importToken = null
                        }
                    }
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token) &&
                        _import.value.phase != ConfigArchiveUi.ImportPhase.APPLYING
                    ) {
                        _import.value = ConfigArchiveUi.cancelConfigImport(
                            _import.value,
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
                throw e
            } catch (e: ConfigArchiveException) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.failConfigImportApply(
                            _import.value,
                            ConfigArchiveUi.archiveErrorMessage(e),
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
            } catch (_: Exception) {
                synchronized(stateLock) {
                    if (currentImportTokenLocked(token)) {
                        _import.value = ConfigArchiveUi.failConfigImportApply(
                            _import.value,
                            ConfigArchiveUi.IMPORT_FAILED_MESSAGE,
                            expectedGeneration = token,
                        )
                        importToken = null
                    }
                }
            } finally {
                passphraseRef = null
            }
        }
        return true
    }

    /**
     * Cancels a read/decrypt import or closes the passphrase dialog (clears
     * pending). Ignored during the non-cancellable APPLYING phase.
     */
    fun cancelImport() {
        var job: Job? = null
        synchronized(stateLock) {
            val current = _import.value
            if (current.phase == ConfigArchiveUi.ImportPhase.APPLYING) return
            if (current.phase == ConfigArchiveUi.ImportPhase.READING ||
                current.phase == ConfigArchiveUi.ImportPhase.IMPORTING
            ) {
                importToken = null
                job = importJob
            }
            if (current.phase == ConfigArchiveUi.ImportPhase.READY ||
                current.phase == ConfigArchiveUi.ImportPhase.READING ||
                current.phase == ConfigArchiveUi.ImportPhase.IMPORTING
            ) {
                _import.value = ConfigArchiveUi.cancelConfigImport(current)
            }
        }
        job?.cancel()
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
