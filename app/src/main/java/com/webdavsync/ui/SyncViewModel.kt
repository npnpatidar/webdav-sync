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

    private val _pending = MutableStateFlow<SecurityUi.PendingDebugBundle?>(null)
    val pending: StateFlow<SecurityUi.PendingDebugBundle?> = _pending.asStateFlow()

    private val _exporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = _exporting.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** Stores a validated, bounded payload and marks export in progress. */
    fun preparePending(
        level: com.webdavsync.sync.LogRedactionLevel,
        bytes: ByteArray,
        nowMs: Long,
    ): Boolean {
        val pending = SecurityUi.preparePendingDebugBundle(level, bytes, nowMs) ?: return false
        _pending.value = pending
        _message.value = null
        _exporting.value = true
        return true
    }

    fun cancelPending(message: String = "Debug bundle export cancelled.") {
        _pending.value = null
        _exporting.value = false
        _message.value = message
    }

    /**
     * Handles the SAF create-document result. Writes on the ViewModel's scope
     * so rotation/config changes during the write do not cancel it; the
     * caller passes an application context.
     */
    fun onPickerResult(context: Context, uri: Uri?) {
        val prepared = _pending.value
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
                _pending.value = null
                _message.value = "Debug bundle exported with ${prepared.level.name} redaction."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _pending.value = null
                _message.value =
                    "Could not save the debug bundle. Check the chosen location and try again."
            } finally {
                _exporting.value = false
            }
        }
    }

    fun clearMessage() {
        _message.value = null
    }
}
