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
import com.webdavsync.data.Store
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.SyncWorker
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
