package com.webdavsync.sync

import android.content.Context
import com.webdavsync.crypto.FileCrypto
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.Store
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncStore
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.data.TransferJournalStore
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

data class RunSummary(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val conflicts: Int = 0,
    val deletedExpired: Int = 0,
    val errors: Int = 0,
    /** True when a manual run overlapped a running one and was skipped. */
    val skippedBusy: Boolean = false,
    /** True when pause was requested and the run stopped at a safe file boundary. */
    val paused: Boolean = false,
    /** True when cancel was requested and the run stopped at a safe file boundary. */
    val cancelled: Boolean = false,
    val messages: List<String> = emptyList(),
    /** SYNC-11: true when a rule run was blocked before any destructive mutation. */
    val safetyBlocked: Boolean = false,
    /** Number of rule runs blocked by the safety brake (aggregate; first blocked details kept). */
    val safetyBlockedCount: Int = 0,
    /** [SafetyReason] name for the blocked rule (null when allowed). */
    val safetyReason: String? = null,
    /** Planned destructive operations (deletes/trash moves/replacements/expiry) counted. */
    val safetyDeleteCount: Int = 0,
    /** Safety percentage denominator: max(local, remote, tracked, 1). */
    val safetyTotalCount: Int = 0,
    val safetyPercent: Double = 0.0,
    val safetyFingerprint: String? = null,
    val safetyMessage: String? = null,
    val safetyRuleId: String? = null,
    val safetyRuleName: String? = null,
    /** DAV-08: number of planned uploads/replace uploads blocked by quota preflight. */
    val quotaBlockedUploads: Int = 0,
)

/**
 * Thread-safe mutable list optimized for repeated sequential appends: unlike
 * CopyOnWriteArrayList each add is O(1) under a short synchronized lock, while
 * iteration returns an immutable snapshot so callers never observe concurrent
 * modification or hold the lock across downstream work.
 */
private class ConflictPathList : AbstractMutableList<String>() {
    private val lock = Any()
    private val items = ArrayList<String>()

    override val size: Int get() = synchronized(lock) { items.size }

    override fun get(index: Int): String = synchronized(lock) { items[index] }

    override fun add(index: Int, element: String) {
        synchronized(lock) { items.add(index, element) }
    }

    override fun add(element: String): Boolean = synchronized(lock) {
        items.add(element)
        true
    }

    override fun addAll(elements: Collection<String>): Boolean = synchronized(lock) {
        if (elements.isEmpty()) false else items.addAll(elements)
    }

    override fun removeAt(index: Int): String = synchronized(lock) { items.removeAt(index) }

    override fun set(index: Int, element: String): String =
        synchronized(lock) { items.set(index, element) }

    override fun clear() {
        synchronized(lock) { items.clear() }
    }

    override fun contains(element: String): Boolean = synchronized(lock) { items.contains(element) }

    override fun containsAll(elements: Collection<String>): Boolean =
        synchronized(lock) { items.containsAll(elements) }

    override fun iterator(): MutableIterator<String> {
        val snapshot = synchronized(lock) { items.toList() }
        val iterator = snapshot.iterator()
        return object : MutableIterator<String> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): String = iterator.next()
            override fun remove() = throw UnsupportedOperationException("snapshot iterator")
        }
    }

    override fun toString(): String = synchronized(lock) { items.toString() }

    override fun hashCode(): Int = synchronized(lock) { items.hashCode() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*>) return false
        val snapshot = synchronized(lock) { items.toList() }
        return snapshot == other
    }
}

/**
 * Thread-safe mutable per-rule-run counters so partial work survives
 * cancellation/exceptions and future parallel stages can update counters
 * without lost increments. Conflict paths keep insertion order/duplicates in a
 * thread-safe list for sequential compatibility.
 */
private class RuleRunStats {
    private val uploadedCount = AtomicInteger()
    private val downloadedCount = AtomicInteger()
    private val errorCount = AtomicInteger()
    private val deletedExpiredCount = AtomicInteger()
    private val quotaBlockedUploadCountValue = AtomicInteger()
    private val quotaBlockedConflictCopyCountValue = AtomicInteger()
    val unresolvedConflicts: MutableList<String> = ConflictPathList()

    val uploaded: Int get() = uploadedCount.get()
    val downloaded: Int get() = downloadedCount.get()
    val errors: Int get() = errorCount.get()
    val deletedExpired: Int get() = deletedExpiredCount.get()
    val quotaBlockedUploadCount: Int get() = quotaBlockedUploadCountValue.get()
    val quotaBlockedConflictCopyCount: Int get() = quotaBlockedConflictCopyCountValue.get()

    fun incUploaded() {
        uploadedCount.incrementAndGet()
    }

    fun incDownloaded() {
        downloadedCount.incrementAndGet()
    }

    fun incErrors() {
        errorCount.incrementAndGet()
    }

    fun addErrors(delta: Int) {
        if (delta != 0) errorCount.addAndGet(delta)
    }

    fun setDeletedExpired(value: Int) {
        deletedExpiredCount.set(value)
    }

    fun incQuotaBlockedUploadCount() {
        quotaBlockedUploadCountValue.incrementAndGet()
    }

    fun incQuotaBlockedConflictCopyCount() {
        quotaBlockedConflictCopyCountValue.incrementAndGet()
    }

    fun toSummary(
        paused: Boolean = false,
        cancelled: Boolean = false,
        extraErrors: Int = 0,
        messages: List<String> = emptyList(),
    ): RunSummary = RunSummary(
        uploaded = uploaded,
        downloaded = downloaded,
        conflicts = unresolvedConflicts.size,
        deletedExpired = deletedExpired,
        errors = errors + extraErrors,
        quotaBlockedUploads = quotaBlockedUploadCount + quotaBlockedConflictCopyCount,
        paused = paused,
        cancelled = cancelled,
        messages = messages,
    )
}

private class RuleRunFailure(
    val partial: RunSummary,
    cause: Exception,
) : Exception(cause.message, cause)

/** Decrypts stored secrets; tests inject a plaintext fake. */
fun interface SecretCrypto {
    fun decrypt(encoded: String, context: String): String
}

/** Creates a WebDAV client for a profile; tests inject fakes. */
fun interface RemoteFactory {
    fun create(profile: ServerProfile, password: String): RemoteApi

    /**
     * XFER-04 per-rule-run effective bandwidth limits. The default delegates
     * to [create] so existing fakes/tests keep working; the production factory
     * builds a client whose shared limiters enforce these rates on PUT/GET
     * body streams only.
     */
    fun create(
        profile: ServerProfile,
        password: String,
        limits: Bandwidth.EffectiveLimits,
    ): RemoteApi = create(profile, password)

    /**
     * XFER-04 run-control overload: [runtime] carries cooperative pause/cancel
     * release + hard-cancellation predicates and optional deterministic clock/
     * sleep. Default delegates to the limits overload so existing fakes keep
     * working; the production factory wires it into WebDavClientConfig.
     */
    fun create(
        profile: ServerProfile,
        password: String,
        limits: Bandwidth.EffectiveLimits,
        runtime: BandwidthRuntime,
    ): RemoteApi = create(profile, password, limits)
}

fun interface EngineClock {
    fun now(): Long
}

data class EngineDeps(
    val store: SyncStore,
    val fs: LocalFs,
    val remotes: RemoteFactory,
    val secrets: SecretCrypto,
    val clock: EngineClock,
    /**
     * XFER-09 injectable monotonic clock in milliseconds for per-transfer
     * timing (default process monotonic time; tests advance it deterministically).
     */
    val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * SYNC-03 device-local HMAC key provider for resume sidecars. Defaults to
     * fail-closed (no key -> no new cross-run sidecar, legacy/forged sidecars
     * rejected and discarded, full redownload); production injects the
     * Android Keystore-backed provider and tests inject a deterministic key.
     */
    val resumeKeyProvider: ResumeKeyProvider = ResumeAuth.FAIL_CLOSED,
    /**
     * XFER-07 S3a optional engine write-ahead journal store. Default null
     * (disabled) preserves exact existing behavior with zero journal calls.
     * Production wiring intentionally remains null/disabled until the storage
     * and owner-decision slice (S5/S6); tests/future production inject a
     * [TransferJournalStore] to enable per-rule-run recording.
     */
    val journalStore: TransferJournalStore? = null,
    /** Test-only journal ordering/crash hooks (never configured by UI/settings). */
    val journalHooks: TransferJournalHooks = TransferJournalHooks.NONE,
)

/**
 * Executes folder rules against WebDAV. Transfers stream (never whole files
 * in memory); encrypted and unknown-length uploads spool to a cache temp
 * file. Downloads land in a unique hidden temp SAF file, are size/tag-
 * verified, then moved into place (provider auto-renames and races abort
 * safely). Records are written only after a verified transfer. Destructive
 * operations (conflict resolution, deletion propagation, no-ETag replace,
 * replacing an existing download) move the old file into a hidden trash
 * first (remote `<ruleRoot>/.wds-trash/`, local `.wds-trash-<UTC>-<name>`
 * sibling) and fail safely if the move fails; only opt-in retention cleanup
 * deletes trash entries older than the rule's `trashRetentionDays`.
 *
 * Concurrency: one run at a time (process-wide [runMutex]). Rule definitions
 * are re-loaded fresh before each rule; synced-file records are merged
 * atomically into the freshest store inside [SyncStore.updateSynced], so UI
 * edits during a run (delete/edit/disable a rule) are never clobbered with a
 * stale snapshot. If a rule was deleted or its identity changed mid-run, its
 * records are not written back; expiry re-checks the fresh rule before every
 * deletion.
 *
 * ARCH-03 Slice B2 engine execution: each action phase (uploads, downloads,
 * replace uploads/downloads, remote/local delete propagation, conflict copies,
 * expiry) runs through the sequential [RuleJobExecutor] (1 upload / 1 download,
 * serial lane) using the canonical [JobStages] plans, while per-action
 * behavior/diagnostics/records remain in the engine stage handlers. Per-run
 * mutable state uses the guarded [RuleRunState] collections, and the per-rule
 * [RuleRecordCommitter] serializes record/hash-cache commits (records via
 * commitBatch, hash cache via its coalescing queue/flush only) with sequential
 * persistence timing preserved. Phase-local per-group action-state maps are
 * [ConcurrentHashMap]s (guarded for future workers), but compound
 * check-then-act sequences over [RuleRunMap]/local directory caches
 * (`ensureLocalDir`, `ensureRemoteDir`, `getOrPut`-style lookups) plus
 * conflict-copy extra path keys (copy names generated during PREFLIGHT) are
 * intentionally B2 sequential-only: parallel workers in Slice C/D must make
 * those compound spans atomic and bind/lock generated conflict-copy paths.
 * Workers remain sequential (1 upload/1 download, no settings) and action
 * phases run in the fixed order above.
 *
 * Delete-after-sync is conservative; the local file is deleted only when:
 * - the rule (freshly loaded) still exists, is enabled, has the same
 *   identity and deleteAfterDays as when the rule started, and > 0,
 * - the document is still a regular file with the expected name,
 * - this run did not fail, conflict or skip (protected path) on the file,
 * - the remote listing still contains the file with exactly the remote
 *   size recorded at sync time,
 * - no other enabled rule still needs the same physical document,
 * - local size AND mtime still match the values recorded at sync time
 *   (strict: unknown mtime never auto-deletes).
 * On success the record is kept as a tombstone so download modes do not
 * pull the just-deleted file back while the remote is unchanged.
 *
 * SYNC-11/SYNC-15 scope: the safety brake counts every planned destructive
 * operation of the rule run (local/remote delete propagation, trash-backed
 * replacements, conflict copies and expiry deletions) before any mutation.
 * Excluded by design: opt-in trash-retention sweeps (bounded/configured
 * retention, cleanup only) and explicit per-path conflict resolution
 * ([resolveConflicts], which requires separate user confirmation and guards
 * each path/root target individually). SYNC-02 remote content verification
 * likewise does not guard those two explicitly user-directed/retention paths,
 * nor keep-both conflict-copy uploads beyond normal ambiguous-PUT recovery
 * (a conflict copy is a new file with no prior remote baseline). A
 * safety-blocked rule stops later rules in the same run; earlier rules may
 * already have completed.
 */
private fun productionDeps(context: Context, store: Store): EngineDeps {
    val secretCrypto = SecretCrypto { encoded, context ->
        KeystoreCrypto.decrypt(encoded, context)
    }
    return EngineDeps(
        store = store,
        fs = AndroidLocalFs(context.applicationContext),
        remotes = productionRemoteFactory(secretCrypto),
        secrets = secretCrypto,
        clock = { System.currentTimeMillis() },
        resumeKeyProvider = AndroidResumeKeyProvider(context.applicationContext),
        // XFER-07 S3a: production journal recording stays disabled by default
        // (journalStore = null) until S5/S6 owner storage/wiring decisions.
    )
}

/**
 * Production XFER-04 remote factory (pure JVM-testable): maps profile
 * credentials/secrets/transport fields through [WebDavClientConfig] into a
 * [WebDavClient] carrying the run's effective bandwidth limits and
 * [BandwidthRuntime] pause/cancel/system-stop wiring. [secretCrypto] decrypts
 * optional profile secrets exactly as the engine does.
 */
internal fun productionRemoteFactory(secretCrypto: SecretCrypto): RemoteFactory =
    object : RemoteFactory {
        override fun create(profile: ServerProfile, password: String): RemoteApi =
            create(profile, password, Bandwidth.EffectiveLimits(), BandwidthRuntime.NONE)

        override fun create(
            profile: ServerProfile,
            password: String,
            limits: Bandwidth.EffectiveLimits,
        ): RemoteApi = create(profile, password, limits, BandwidthRuntime.NONE)

        override fun create(
            profile: ServerProfile,
            password: String,
            limits: Bandwidth.EffectiveLimits,
            runtime: BandwidthRuntime,
        ): RemoteApi {
            val extra = ServerSecretResolver.resolve(profile) { encoded, context ->
                secretCrypto.decrypt(encoded, context)
            }
            return WebDavClientConfig.fromProfile(profile, password, extra).copy(
                uploadLimitBytesPerSec = limits.uploadBytesPerSec,
                downloadLimitBytesPerSec = limits.downloadBytesPerSec,
                bandwidthRuntime = runtime,
            ).create()
        }
    }

class SyncEngine(
    private val deps: EngineDeps,
    private val progress: TransferProgressTracker? = null,
    private val control: TransferControl? = null,
) {

    constructor(
        context: Context,
        store: Store,
        progress: TransferProgressTracker? = null,
        control: TransferControl? = null,
    ) : this(productionDeps(context, store), progress, control)

    /** Convenience overload with a plain progress listener (XFER-03 foundation). */
    constructor(
        deps: EngineDeps,
        progressListener: (SyncProgressSnapshot) -> Unit,
        control: TransferControl? = null,
    ) : this(deps, TransferProgressTracker(listener = progressListener), control)

    constructor(
        context: Context,
        store: Store,
        progressListener: (SyncProgressSnapshot) -> Unit,
        control: TransferControl? = null,
    ) : this(productionDeps(context, store), progressListener, control)

    private val random = SecureRandom()
    /**
     * ARCH-03 B1: per-parent local trash serialization so concurrent future
     * deletes in the same directory cannot race unique name selection/rename.
     * Sequential runs are unaffected. Cleared after each run/resolution (all
     * holders run under [runMutex]) so the map stays bounded to the active
     * operation instead of growing for every parent directory ever touched.
     */
    private val localTrashMutexes = ConcurrentHashMap<String, Mutex>()
    /**
     * ARCH-03 B2: per-remote-trash-directory serialization for remote trash
     * name selection + MOVE (mirrors local trash serialization), so future
     * concurrent delete/replace jobs targeting the same rule trash folder
     * cannot race name attempts. Cleared with [localTrashMutexes].
     */
    private val remoteTrashMutexes = ConcurrentHashMap<String, Mutex>()
    /**
     * In-memory reservations for trash names precomputed before a durable
     * journal intent so concurrent actions in one process cannot choose the
     * same destination/name. Cleared with the mutex maps after each run or
     * explicit conflict resolution; never persisted.
     */
    private val localTrashReservations = ConcurrentHashMap<String, MutableSet<String>>()
    private val remoteTrashReservations = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * B2 test seam: optional scheduler hooks used by stage-boundary injection
     * tests (default null; production runs have no hooks). Internal for unit
     * tests only; never configured by settings/UI.
     */
    @Volatile
    internal var testSchedulerHooks: SchedulerHooks? = null
    /**
     * Session for the currently running rule (guarded by [runMutex] and
     * [activeHashCacheLock]); flushed in [runRule]'s finally so early returns,
     * errors and cancellation all persist staged cache entries/removals without
     * widening runRuleInternal.
     */
    private val activeHashCacheLock = Any()
    private var activeHashCache: HashCacheSession? = null

    /**
     * XFER-07 S3a active per-rule-run journal recorder (null when disabled,
     * i.e. `deps.journalStore == null`). Guarded by [runMutex] serialization.
     */
    @Volatile
    private var activeJournalRecorder: TransferJournalRecorder? = null

    private fun setActiveHashCache(session: HashCacheSession?) {
        synchronized(activeHashCacheLock) { activeHashCache = session }
    }

    private fun takeActiveHashCache(): HashCacheSession? = synchronized(activeHashCacheLock) {
        val session = activeHashCache
        activeHashCache = null
        session
    }

    private enum class StopReason { PAUSED, CANCELLED }

    private fun stopRequested(): StopReason? {
        val c = control ?: return null
        return when {
            c.isCancelled -> StopReason.CANCELLED
            c.isPaused -> StopReason.PAUSED
            else -> null
        }
    }

    /**
     * XFER-04 runtime controls for one rule run:
     * - cooperative [TransferControl] pause/cancel -> `released`: bypass
     *   remaining waits, finish the current file at full link speed, stop at
     *   the next safe file boundary;
     * - system/worker coroutine cancellation -> `cancelled`: WebDavClient
     *   treats this as release for uploads (never abort a PUT mid-body) and
     *   as a hard wait abort for downloads (temp/resume cleanup keeps the
     *   partial body coherent and the cancelled coroutine stops promptly).
     */
    private fun bandwidthRuntime(job: Job?): BandwidthRuntime = BandwidthRuntime(
        released = { control?.let { it.isPaused || it.isCancelled } == true },
        cancelled = { job?.isCancelled == true },
    )

    private fun markProgressStopped(reason: StopReason) {
        when (reason) {
            StopReason.PAUSED -> if (progress?.latest()?.phase != SyncPhase.PAUSED) progress?.markPaused()
            StopReason.CANCELLED -> if (progress?.latest()?.phase != SyncPhase.CANCELLED) progress?.markCancelled()
        }
    }

    suspend fun runAll(
        safetyApproval: SafetyApproval? = null,
        meteredNetwork: Boolean = false,
    ): RunSummary = runRules(null, safetyApproval = safetyApproval, meteredNetwork = meteredNetwork)

    /**
     * Runs enabled rules, optionally restricted to [onlyRuleIds] (used by
     * scheduled runs after per-folder condition filtering). [orderedRuleIds]
     * lets the worker pass [com.webdavsync.worker.WorkerGate.Decision.orderedEligibleRuleIds]
     * so the scheduled execution order exactly matches the gate's decision.
     * Otherwise rules run by clamped effective priority descending, ties
     * preserving stored rule order (corrupt out-of-range priorities never
     * destabilise ordering).
     *
     * Progress/pause/cancel (XFER-02/03 foundation): optional [progress]
     * receives throttled snapshots and [control] is checked at safe file
     * boundaries before each upload/download/delete/conflict. Pause/cancel
     * never aborts an in-flight transfer mid-file; the run returns after the
     * current file with completed records persisted, clear paused/cancelled
     * log entries, and `RunSummary.paused` / `RunSummary.cancelled` set.
     * Rules run sequentially (parallel transfers remain future XFER-01 work).
     */
    suspend fun runRules(
        onlyRuleIds: Set<String>?,
        orderedRuleIds: List<String>? = null,
        safetyApproval: SafetyApproval? = null,
        /**
         * XFER-04: true selects the metered/mobile bandwidth profile for each
         * rule (false = unmetered/Wi-Fi profile). Sampled ONCE per rule run by
         * the caller (worker live snapshot/hint or UI conflict-resolution
         * helper): a mid-run Wi-Fi/mobile handoff keeps these effective limits
         * until the next run. Default false preserves existing behavior/tests.
         */
        meteredNetwork: Boolean = false,
    ): RunSummary = withContext(Dispatchers.IO) {
        if (!runMutex.tryLock()) {
            return@withContext RunSummary(
                skippedBusy = true,
                messages = listOf("A sync is already running — this run was skipped."),
            )
        }
        try {
            // Only rule ids are taken from the initial snapshot; each rule's
            // definition and the record list are re-loaded fresh when it runs.
            val initial = deps.store.load()
            val candidates = initial.rules.withIndex()
                .filter { it.value.enabled && (onlyRuleIds == null || it.value.id in onlyRuleIds) }
            val enabledIds = if (orderedRuleIds != null) {
                val rank = orderedRuleIds.withIndex().associate { it.value to it.index }
                candidates
                    .sortedWith(
                        compareBy<IndexedValue<FolderRule>> { rank[it.value.id] ?: Int.MAX_VALUE }
                            .thenBy { it.index },
                    )
                    .map { it.value.id }
            } else {
                candidates
                    .sortedWith(
                        compareByDescending<IndexedValue<FolderRule>> {
                            ScheduleEvaluator.effectivePriority(it.value.priority)
                        }.thenBy { it.index },
                    )
                    .map { it.value.id }
            }
            val namesById = initial.rules.associate { it.id to it.name }
            control?.beginRun()
            progress?.startRun(enabledIds.size)
            var total = RunSummary()
            for ((index, ruleId) in enabledIds.withIndex()) {
                val preStop = stopRequested()
                if (preStop != null) {
                    val nextName = namesById[ruleId] ?: ruleId
                    val paused = preStop == StopReason.PAUSED
                    // Replace the previous rule's snapshot with the next rule's
                    // identity/zeroed progress so paused notifications never
                    // show stale previous-rule name/progress.
                    progress?.markStoppedBetweenRules(
                        ruleId = ruleId,
                        ruleName = nextName,
                        currentRuleIndex = index + 1,
                        rulesTotal = enabledIds.size,
                        queuedRules = enabledIds.size - index - 1,
                        cancelled = !paused,
                    )
                    val title = if (paused) "Sync paused" else "Sync cancelled"
                    val msg = if (paused) {
                        "Paused before starting $nextName. Completed files are saved; resume to continue."
                    } else {
                        "Cancelled before starting $nextName. Completed files are saved."
                    }
                    try {
                        deps.store.appendLog(
                            newLog(title, msg, success = true, outcome = LogOutcome.SUCCESS),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Logging failure must not turn a stop into a crash.
                    }
                    total = total.plus(
                        if (paused) RunSummary(paused = true, messages = listOf(msg))
                        else RunSummary(cancelled = true, messages = listOf(msg)),
                    )
                    withContext(kotlinx.coroutines.NonCancellable) {
                        try {
                            deps.store.recordSyncObservability(
                                emptyList(),
                                listOf(SyncMetrics.stopMetric(deps.clock.now(), paused)),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Observability persistence must never break stop handling.
                        }
                    }
                    break
                }
                val fresh = deps.store.load()
                val rule = fresh.rules.firstOrNull { it.id == ruleId } ?: continue
                if (!rule.enabled) continue
                progress?.startRule(
                    ruleId = rule.id,
                    ruleName = rule.name,
                    currentRuleIndex = index + 1,
                    rulesTotal = enabledIds.size,
                    queuedRules = enabledIds.size - index - 1,
                )
                val result = try {
                    runRule(rule, fresh, safetyApproval, meteredNetwork)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failure = (e as? RuleRunFailure)?.cause as? Exception ?: e
                    val msg = failure.message ?: failure.toString()
                    logError("Sync failed: ${rule.name}", msg, rule.id)
                    val partial = (e as? RuleRunFailure)?.partial ?: RunSummary(errors = 1)
                    partial.copy(messages = listOf("${rule.name}: $msg"))
                }
                total = total.plus(result)
                if (result.paused || result.cancelled) break
                // Stop the run at a safety-blocked rule: later rules must not
                // make partial/unexpected changes while the run awaits review.
                if (result.safetyBlocked) break
            }
            when {
                total.paused -> markProgressStopped(StopReason.PAUSED)
                total.cancelled -> markProgressStopped(StopReason.CANCELLED)
                else -> progress?.markDone(
                    uploaded = total.uploaded,
                    downloaded = total.downloaded,
                    conflicts = total.conflicts,
                    deletedExpired = total.deletedExpired,
                    errors = total.errors,
                )
            }
            total
        } finally {
            localTrashMutexes.clear()
            remoteTrashMutexes.clear()
            localTrashReservations.clear()
            remoteTrashReservations.clear()
            runMutex.unlock()
        }
    }

    private fun RunSummary.plus(other: RunSummary) = RunSummary(
        uploaded = uploaded + other.uploaded,
        downloaded = downloaded + other.downloaded,
        conflicts = conflicts + other.conflicts,
        deletedExpired = deletedExpired + other.deletedExpired,
        errors = errors + other.errors,
        skippedBusy = skippedBusy || other.skippedBusy,
        paused = paused || other.paused,
        cancelled = cancelled || other.cancelled,
        messages = messages + other.messages,
        safetyBlocked = safetyBlocked || other.safetyBlocked,
        safetyBlockedCount = safetyBlockedCount + other.safetyBlockedCount,
        safetyReason = safetyReason ?: other.safetyReason,
        safetyDeleteCount = if (safetyBlocked) safetyDeleteCount else other.safetyDeleteCount,
        safetyTotalCount = if (safetyBlocked) safetyTotalCount else other.safetyTotalCount,
        safetyPercent = if (safetyBlocked) safetyPercent else other.safetyPercent,
        safetyFingerprint = safetyFingerprint ?: other.safetyFingerprint,
        safetyMessage = safetyMessage ?: other.safetyMessage,
        safetyRuleId = safetyRuleId ?: other.safetyRuleId,
        safetyRuleName = safetyRuleName ?: other.safetyRuleName,
        quotaBlockedUploads = quotaBlockedUploads + other.quotaBlockedUploads,
    )

    private data class LocalFile(
        val relativePath: String,
        val node: FsNode,
        val size: Long,
        val lastModified: Long,
        val parent: FsNode? = null,
    )

    enum class ConflictChoice { KEEP_LOCAL, KEEP_REMOTE }

    /**
     * Explicit user conflict resolution: KEEP_REMOTE moves the local copies
     * to local trash (next sync downloads the remote ones); KEEP_LOCAL moves
     * the remote copies to remote trash (next sync uploads the local ones).
     * Only the listed paths are touched; the caller asks for confirmation
     * first. Records are removed only for paths whose trash move succeeded.
     * The rule's current filter is validated first; invalid filters fail
     * without mutation, and paths excluded by the current path/metadata
     * filters are left untouched and reported as failures (never trash a
     * filtered-out file from a stale conflict log). [meteredNetwork] selects
     * the rule's effective bandwidth profile (sampled once by the caller; the
     * UI passes the current network state).
     *
     * Explicit user-directed resolution intentionally bypasses opt-in remote
     * content verification ([AppSettings.verifyRemoteContent]) even when it
     * is enabled: the user explicitly chooses which side to preserve, so no
     * verification GET or baseline proof runs before the trash move.
     */
    suspend fun resolveConflicts(
        ruleId: String,
        relativePaths: Set<String>,
        choice: ConflictChoice,
        meteredNetwork: Boolean = false,
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (relativePaths.isEmpty()) return@withContext Result.success(0)
        if (!runMutex.tryLock()) {
            return@withContext Result.failure(
                IOException("A sync or conflict resolution is already running — try again in a moment."),
            )
        }
        try {
            try {
                val state = deps.store.load()
                val rule = state.rules.firstOrNull { it.id == ruleId }
                    ?: return@withContext Result.failure(IOException("Folder rule no longer exists"))
                val filter = FileFilter.fromRule(rule)
                val filterErrors = filter.validate()
                if (filterErrors.isNotEmpty()) {
                    val msg = "${rule.name}: invalid filters — ${filterErrors.joinToString("; ")}"
                    logError("Conflict resolution failed: ${rule.name}", msg, rule.id)
                    return@withContext Result.failure(IOException(msg))
                }
                val currentRecords = state.syncedFiles
                    .filter { it.ruleId == rule.id && !it.tombstone }
                    .associateBy { it.relativePath }
                fun excludedByCurrentFilters(
                    path: String,
                    local: LocalFile?,
                    remote: RemoteEntry?,
                ): Boolean {
                    if (!filter.matchesPath(path)) return true
                    if (!filter.hasMetadataFilter) return false
                    val record = currentRecords[path]
                    val hasLocal = local != null || record != null
                    val localSize = local?.size ?: record?.localSize ?: -1L
                    val localModified = local?.lastModified ?: record?.localModified ?: 0L
                    val hasRemote = remote != null || record != null
                    val remoteSize = remote?.size ?: record?.remoteSize ?: -1L
                    val remoteModified = remote?.lastModifiedMs ?: record?.remoteModified ?: 0L
                    return !filter.matchesMetadataForSides(
                        encrypted = rule.encryptionEnabled,
                        hasLocal = hasLocal,
                        localSizeBytes = localSize,
                        localModifiedMs = localModified,
                        hasRemote = hasRemote,
                        remoteSizeBytes = remoteSize,
                        remoteModifiedMs = remoteModified,
                    )
                }
                val now = deps.clock.now()
                var count = 0
                val resolvedPaths = mutableSetOf<String>()
                val failures = mutableListOf<String>()
                val compatNotes = mutableListOf<String>()
                val listingNotes = mutableListOf<String>()
                var profileForRuleCheck: ServerProfile? = null
                if (choice == ConflictChoice.KEEP_REMOTE) {
                    val root = deps.fs.tree(rule.localTreeUri)
                        ?: return@withContext Result.failure(IOException("Local folder is unavailable"))
                    val locals = collectLocalFiles(root, rule.recursive, rule.includeHidden, mutableListOf())
                    val byPath = locals.associateBy { it.relativePath }
                    for (path in relativePaths) {
                        if (SafetyPaths.validateRelativePath(path) != null) {
                            failures += "unsafe deletion target blocked"
                            continue
                        }
                        val local = byPath[path]
                        if (excludedByCurrentFilters(path, local, null)) {
                            failures += "$path: excluded by current rule filters — left untouched"
                            continue
                        }
                        if (local == null) {
                            // Already gone: no file to move, drop the stale record.
                            resolvedPaths += path
                            continue
                        }
                        try {
                            val parent = local.parent ?: findLocalParent(root, path)
                                ?: throw IOException("local folder is missing")
                            moveLocalToTrash(
                                parent, local.node, path.substringAfterLast('/'), now,
                                root = root,
                            )
                            resolvedPaths += path
                            count++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failures += "$path: ${e.message ?: "could not move to trash"}"
                        }
                    }
                } else {
                    val profile = state.profiles.firstOrNull { it.id == rule.profileId }
                        ?: return@withContext Result.failure(IOException("Server profile is missing"))
                    val password = try {
                        deps.secrets.decrypt(profile.encryptedPassword, "profile:${profile.id}:password")
                    } catch (e: Exception) {
                        return@withContext Result.failure(
                            IOException(
                                "${rule.name}: stored server password for '${profile.name}' cannot be read on this device " +
                                    "(Android Keystore key lost or data restored from another device) — edit the server and re-enter the password",
                                e,
                            ),
                        )
                    }
                    val passphrase = if (rule.encryptionEnabled) {
                        try {
                            deps.secrets.decrypt(rule.encryptedPassphrase, "rule:${rule.id}:passphrase")
                        } catch (e: Exception) {
                            return@withContext Result.failure(
                                IOException(
                                    "${rule.name}: stored encryption passphrase cannot be read on this device — " +
                                        "edit the rule and re-enter the passphrase",
                                    e,
                                ),
                            )
                        }
                    } else ""
                    if (rule.encryptionEnabled && passphrase.isBlank()) {
                        return@withContext Result.failure(
                            IOException("${rule.name}: encryption passphrase is missing — edit the rule and re-enter it"),
                        )
                    }
                    val client = deps.remotes.create(
                        profile,
                        password,
                        Bandwidth.resolve(rule, state.settings, meteredNetwork),
                        bandwidthRuntime(currentCoroutineContext()[Job]),
                    )
                    profileForRuleCheck = profile
                    val key: SecretKey? = if (rule.encryptionEnabled && rule.encryptFilenames) {
                        EncryptedNames.deriveKey(passphrase)
                    } else null
                    val folderKey: SecretKey? = if (rule.encryptionEnabled && rule.encryptFolderNames) {
                        EncryptedNames.deriveFolderKey(passphrase)
                    } else null
                    val listing = listRemoteFiles(client, rule, key, folderKey, profile)
                    listingNotes += listing.notes
                    val recordEtags = state.syncedFiles
                        .filter { it.ruleId == rule.id && !it.tombstone }
                        .associate { it.relativePath to it.remoteEtag }
                    val entriesByPath = listing.files.associateBy { it.relativePath }
                    val etags = listing.files.associate { it.relativePath to it.etag }
                    val ensuredDirs = mutableSetOf<String>()
                    val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
                    // Metadata bounds must be evaluated against the file that
                    // currently exists on disk, not only the stale synced
                    // record (the file may have been edited out of bounds, or
                    // there may be no record at all).
                    val localByPath: Map<String, LocalFile> = if (filter.hasMetadataFilter) {
                        val localRoot = runCatching { deps.fs.tree(rule.localTreeUri) }.getOrNull()
                        if (localRoot == null) {
                            emptyMap()
                        } else {
                            runCatching {
                                collectLocalFiles(
                                    localRoot, rule.recursive, rule.includeHidden, mutableListOf(),
                                ).associateBy { it.relativePath }
                            }.getOrDefault(emptyMap())
                        }
                    } else {
                        emptyMap()
                    }
                    fun freshLocalFor(path: String): LocalFile? {
                        localByPath[path]?.let { return it }
                        val record = currentRecords[path] ?: return null
                        val node = runCatching { deps.fs.single(record.localUri) }.getOrNull() ?: return null
                        if (!runCatching { node.exists() }.getOrDefault(false) || !node.isFile) return null
                        return LocalFile(path, node, node.size, node.lastModified)
                    }
                    for (path in relativePaths) {
                        if (SafetyPaths.validateRelativePath(path) != null) {
                            failures += "unsafe deletion target blocked"
                            continue
                        }
                        val entry = entriesByPath[path]
                        val local = if (filter.hasMetadataFilter) freshLocalFor(path) else null
                        if (filter.hasMetadataFilter && local == null) {
                            // KEEP_LOCAL moves the remote copy to trash; without
                            // the current local file we cannot confirm it still
                            // passes active metadata bounds, so leave both sides.
                            failures += "$path: local file is unavailable for filter check — left untouched"
                            continue
                        }
                        if (excludedByCurrentFilters(path, local, entry)) {
                            failures += "$path: excluded by current rule filters — left untouched"
                            continue
                        }
                        val rel = listing.remotePaths[path]
                        if (rel == null) {
                            // Already gone on the server: drop the stale record.
                            resolvedPaths += path
                            continue
                        }
                        val full = WebDavPaths.joinRelativePath(rootRemote, rel)
                        SafetyPaths.validateRemoteTarget(rootRemote, full)?.let {
                            failures += "unsafe deletion target blocked (${it.name})"
                            continue
                        }
                        try {
                            val etagCandidate = etags[path] ?: recordEtags[path]
                            val strongEtag = strongEtagOrNull(etagCandidate)
                            if (strongEtag == null) {
                                val check = verifyRemoteUnchangedBeforeMutation(
                                    client, full,
                                    expectedSize = entry?.size,
                                    expectedModifiedMs = entry?.lastModifiedMs ?: 0L,
                                    expectedEtag = etags[path],
                                    action = "conflict resolution",
                                    disableDepth0Stat = profile.disableDepth0Stat,
                                )
                                enforceRemoteUnchangedBeforeMutation(
                                    check, rule, full, "conflict resolution", compatNotes, profile,
                                )
                            }
                            moveRemoteToTrash(
                                client, rule, full, path.substringAfterLast('/'), key,
                                strongEtag, ensuredDirs, now,
                            )
                            resolvedPaths += path
                            count++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failures += "$path: ${e.message ?: "could not move to trash"}"
                        }
                    }
                }
                if (resolvedPaths.isNotEmpty()) {
                    if (choice == ConflictChoice.KEEP_REMOTE) {
                        // SYNC-01/ARCH-04: local copies were moved to trash;
                        // drop their cached hashes atomically (never fail the
                        // resolution if cache storage is unavailable).
                        try {
                            deps.store.removeLocalHashCachePaths(rule.id, resolvedPaths)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Derived cache cleanup is best-effort.
                        }
                    }
                    val profileSnapshot = profileForRuleCheck
                    deps.store.updateSyncedIfRule(
                        ruleId = rule.id,
                        ruleMatches = { fresh, profiles ->
                            fresh != null && fresh.id == rule.id &&
                                RuleIdentity.sameIdentity(fresh, rule) &&
                                (profileSnapshot == null ||
                                    profiles.firstOrNull { it.id == profileSnapshot.id }
                                        ?.let { RuleOverlap.sameProfileAccount(it, profileSnapshot) } == true)
                        },
                    ) { current ->
                        current.filterNot { it.ruleId == rule.id && it.relativePath in resolvedPaths }
                    }
                }
                val resolutionNotes = (compatNotes + listingNotes).distinct()
                if (failures.isNotEmpty()) {
                    val detail = failures.joinToString("; ")
                    val noteText = if (resolutionNotes.isEmpty()) "" else "\n" + resolutionNotes.joinToString("\n")
                    logError(
                        "Conflict resolution failed: ${rule.name}",
                        "Could not move to trash — $detail$noteText",
                        rule.id,
                    )
                    return@withContext Result.failure(
                        IOException("Could not move to trash — $detail$noteText"),
                    )
                }
                if (resolutionNotes.isNotEmpty()) {
                    deps.store.appendLog(
                        newLog(
                            title = "Conflict resolution: ${rule.name}",
                            message = resolutionNotes.joinToString("\n"),
                            success = true,
                            outcome = LogOutcome.SUCCESS,
                            ruleId = rule.id,
                        ),
                    )
                }
                Result.success(count)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        } finally {
            localTrashMutexes.clear()
            remoteTrashMutexes.clear()
            localTrashReservations.clear()
            remoteTrashReservations.clear()
            runMutex.unlock()
        }
    }

    private suspend fun logError(title: String, message: String, ruleId: String? = null) {
        deps.store.appendLog(newLog(title, message, success = false, outcome = LogOutcome.ERROR, ruleId = ruleId))
    }

    /** Clean stop requested during scanning/listing before any transfer action. */
    private suspend fun earlyStoppedRuleSummary(
        rule: FolderRule,
        reason: StopReason,
        messages: List<String>,
    ): RunSummary {
        val paused = reason == StopReason.PAUSED
        val stopText = if (paused) {
            "Paused at a safe file boundary; completed files were saved. "
        } else {
            "Cancelled at a safe file boundary; completed files were saved. "
        }
        val allMessages = messages + buildString {
            append(stopText)
            append("Uploaded 0, downloaded 0, conflicts 0, expired-deleted 0, errors 0")
            val shown = messages.take(LOG_MESSAGE_LIMIT)
            shown.forEach { append("\n• $it") }
            if (messages.size > shown.size) append("\n• …and ${messages.size - shown.size} more")
        }
        val title = if (paused) "Sync paused: ${rule.name}" else "Sync cancelled: ${rule.name}"
        deps.store.appendLog(
            newLog(
                title = title,
                message = allMessages.last(),
                success = true,
                outcome = LogOutcome.SUCCESS,
                ruleId = rule.id,
            ),
        )
        return RunSummary(
            paused = paused,
            cancelled = !paused,
            messages = allMessages,
        )
    }

    private fun newLog(
        title: String,
        message: String,
        success: Boolean,
        outcome: String,
        ruleId: String? = null,
        conflicts: List<ConflictInfo> = emptyList(),
    ) = SyncLogEntry(
        id = UUID.randomUUID().toString(),
        timestampEpochMs = deps.clock.now(),
        title = title,
        message = message,
        success = success,
        outcome = outcome,
        ruleId = ruleId,
        conflicts = conflicts,
    )

    private suspend fun blockedSafetySummary(rule: FolderRule, decision: SafetyDecision): RunSummary {
        val nonConfirmable = decision.reason == SafetyReason.ROOT_PROTECTED ||
            decision.reason == SafetyReason.UNSAFE_PATH
        val logMessage = buildString {
            append(decision.message)
            decision.anomaly?.let { append("\nAnomaly: $it") }
            append(
                "\nNo synced or user files were deleted, moved or replaced by this rule and " +
                    "its sync records/baselines were left untouched. " +
                    "Engine temp/partial-download cleanup is deferred.",
            )
            if (nonConfirmable) {
                append(
                    "\nPath/root safety cannot be confirmed, opted out or bypassed; " +
                        "rename/remove the unsafe entry or fix the rule path/filters.",
                )
            } else {
                append(
                    "\nTo proceed, run Sync now and confirm the one-shot approval, " +
                        "or enable 'Allow mass deletes' in Edit rule for this explicit opt-out.",
                )
            }
        }
        deps.store.appendLog(
            newLog(
                title = "Sync blocked by safety brake: ${rule.name}",
                message = logMessage,
                success = false,
                outcome = LogOutcome.ERROR,
                ruleId = rule.id,
            ),
        )
        return RunSummary(
            safetyBlocked = true,
            safetyBlockedCount = 1,
            safetyReason = decision.reason.name,
            safetyDeleteCount = decision.deleteCount,
            safetyTotalCount = decision.totalCount,
            safetyPercent = decision.percent,
            safetyFingerprint = decision.fingerprint,
            safetyMessage = decision.message,
            safetyRuleId = rule.id,
            safetyRuleName = rule.name,
            messages = listOf(decision.message),
        )
    }

    private suspend fun safetyPathBlocked(
        rule: FolderRule,
        settings: AppSettings,
        reason: SafetyReason,
        detail: String,
    ): RunSummary {
        val effectiveReason = if (reason == SafetyReason.ROOT_PROTECTED) {
            SafetyReason.ROOT_PROTECTED
        } else {
            SafetyReason.UNSAFE_PATH
        }
        val fp = SafetyBrake.fingerprint(emptyList())
        val message = "Sync blocked by safety brake: $detail"
        val anomaly = "${effectiveReason.name}: deleteCount=0 totalCount=1 percent=0% " +
            "maxPercent=${SafetyLimits.effectiveMaxPercent(rule, settings)} " +
            "maxCount=${SafetyLimits.effectiveMaxCount(rule, settings)} " +
            "minCountForPercent=${SafetyLimits.effectiveMinCount(settings)} " +
            "local=0 remote=0 tracked=0 fingerprint=${fp.take(16)}"
        val decision = SafetyDecision(
            allowed = false,
            reason = effectiveReason,
            deleteCount = 0,
            totalCount = 1,
            percent = 0.0,
            maxPercent = SafetyLimits.effectiveMaxPercent(rule, settings),
            maxCount = SafetyLimits.effectiveMaxCount(rule, settings),
            minCountForPercent = SafetyLimits.effectiveMinCount(settings),
            fingerprint = fp,
            message = message,
            anomaly = anomaly,
        )
        // Preserve the path/root-specific wording rather than generic count detail.
        val summary = blockedSafetySummary(rule, decision)
        return summary
    }

    private fun journalSnapshot(
        local: LocalFile?,
        record: SyncedFileRecord? = null,
        remoteSize: Long? = null,
        remoteEtag: String? = null,
        remoteModified: Long? = null,
        backupRef: String? = null,
        localHash: String? = null,
        useRecordLocalHash: Boolean = true,
    ): JournalSnapshot {
        val localSize = local?.size?.takeIf { it >= 0L }
            ?: record?.localSize?.takeIf { it >= 0L }
            ?: 0L
        val localModified = local?.lastModified?.takeIf { it > 0L }
            ?: record?.localModified?.takeIf { it > 0L }
            ?: 0L
        val resolvedRemoteSize = remoteSize
            ?: record?.remoteSize?.takeIf { it >= 0L }
        val resolvedRemoteModified = remoteModified
            ?: record?.remoteModified?.takeIf { it > 0L }
        val resolvedLocalHash = if (useRecordLocalHash) {
            localHash ?: record?.localHash
        } else {
            // Replace intents must snapshot the current local content (or
            // null), never the stale pre-edit baseline hash from the record.
            localHash
        }
        return JournalSnapshot(
            localSize = localSize,
            localModified = localModified,
            localHash = resolvedLocalHash,
            remoteSize = resolvedRemoteSize?.takeIf { it >= 0L },
            remoteEtag = remoteEtag ?: record?.remoteEtag,
            remoteModified = resolvedRemoteModified?.takeIf { it >= 0L },
            backupRef = backupRef,
        )
    }

    private fun uploadJournalOutcome(outcome: UploadOutcome): JournalOutcome = JournalOutcome(
        direction = JournalOutcomeDirection.UPLOAD,
        localSize = outcome.localSize.coerceAtLeast(0L),
        localModified = outcome.localModified.coerceAtLeast(0L),
        remoteSize = outcome.remoteSize.coerceAtLeast(0L),
        remoteModified = (outcome.remoteModified ?: 0L).coerceAtLeast(0L),
        remoteEtag = outcome.remoteEtag,
        localHash = outcome.localHash,
        integrityMismatch = false,
        tombstone = false,
        removedRelativePath = null,
        checksumVerified = outcome.checksumVerified,
        ambiguousRecovery = outcome.ambiguousRecovery,
    )

    private fun deleteJournalOutcome(
        relativePath: String,
        record: SyncedFileRecord?,
        remoteSize: Long? = record?.remoteSize,
        remoteModified: Long? = record?.remoteModified,
        remoteEtag: String? = record?.remoteEtag,
        localSize: Long? = record?.localSize,
        localModified: Long? = record?.localModified,
        localHash: String? = record?.localHash,
        tombstone: Boolean = false,
    ): JournalOutcome = JournalOutcome(
        direction = JournalOutcomeDirection.UPLOAD,
        localSize = (localSize ?: 0L).coerceAtLeast(0L),
        localModified = (localModified ?: 0L).coerceAtLeast(0L),
        remoteSize = (remoteSize ?: 0L).coerceAtLeast(0L),
        remoteModified = (remoteModified ?: 0L).coerceAtLeast(0L),
        remoteEtag = remoteEtag,
        localHash = localHash,
        integrityMismatch = false,
        tombstone = tombstone,
        removedRelativePath = if (tombstone) null else relativePath,
        checksumVerified = false,
        ambiguousRecovery = false,
    )

    private suspend fun recordJournalFailure(
        recorder: TransferJournalRecorder,
        action: JournalAction,
        relativePath: String,
        local: LocalFile?,
        record: SyncedFileRecord?,
        error: Exception,
        backupRef: String? = null,
        ambiguous: Boolean = false,
        clearBackupRef: Boolean = false,
    ) {
        if (!recorder.isStarted) return
        try {
            if (error is UploadIntegrityException &&
                (action == JournalAction.UPLOAD || action == JournalAction.REPLACE_UPLOAD)
            ) {
                recorder.recordIntegrityMarker(
                    action = action,
                    relativePath = relativePath,
                    snapshot = journalSnapshot(local = local, record = record),
                    remoteSize = error.remoteSize,
                )
            } else if (ambiguous &&
                (action == JournalAction.UPLOAD || action == JournalAction.REPLACE_UPLOAD ||
                    action == JournalAction.DELETE_LOCAL)
            ) {
                recorder.recordFailure(
                    action = action,
                    relativePath = relativePath,
                    errorClass = null,
                    stage = JournalStage.AMBIGUOUS,
                    backupRef = backupRef,
                    clearBackupRef = clearBackupRef,
                )
            } else {
                recorder.recordFailure(
                    action = action,
                    relativePath = relativePath,
                    errorClass = TransferJournalRecorder.errorClassFor(error),
                    stage = JournalStage.FAILED,
                    backupRef = backupRef,
                    clearBackupRef = clearBackupRef,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Journal failure recording is auxiliary and never crashes sync;
            // the durable intent remains for S3b reconciliation.
        }
    }

    private suspend fun journalSetPhase(phase: JournalRunPhase) {
        val recorder = activeJournalRecorder ?: return
        if (!recorder.isStarted) return
        try {
            recorder.setPhase(phase)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Run phase metadata is best-effort.
        }
    }

    private suspend fun runRule(
        rule: FolderRule,
        state: AppState,
        safetyApproval: SafetyApproval? = null,
        meteredNetwork: Boolean = false,
    ): RunSummary {
        val collector = TransferDiagnosticsCollector()
        val startedMs = deps.monotonicClockMs()
        val stats = RuleRunStats()
        setActiveHashCache(null)
        val journalRecorder = if (deps.journalStore != null) {
            val profile = state.profiles.firstOrNull { it.id == rule.profileId }
            profile?.let { journalProfile ->
                TransferJournalRecorder(
                    journalStore = deps.journalStore,
                    syncStore = deps.store,
                    rule = rule,
                    profile = journalProfile,
                    clock = { deps.clock.now() },
                    hooks = deps.journalHooks,
                ).also { recorder ->
                    recorder.start(state)
                    activeJournalRecorder = recorder
                }
            }
        } else {
            null
        }
        var summaryForJournal: RunSummary? = null
        val summary = try {
            val result = try {
                runRuleInternal(rule, state, safetyApproval, meteredNetwork, collector, stats)
            } catch (e: CancellationException) {
                val partial = stats.toSummary(cancelled = true)
                withContext(kotlinx.coroutines.NonCancellable) {
                    recordRuleObservability(
                        rule = rule,
                        summary = partial,
                        collector = collector,
                        startedMs = startedMs,
                    )
                }
                throw e
            } catch (e: Exception) {
                val partial = stats.toSummary(extraErrors = 1)
                withContext(kotlinx.coroutines.NonCancellable) {
                    recordRuleObservability(
                        rule = rule,
                        summary = partial,
                        collector = collector,
                        startedMs = startedMs,
                    )
                }
                throw RuleRunFailure(partial, e)
            }
            summaryForJournal = result
            result
        } finally {
            try {
                // SYNC-01: persist staged hash cache entries/removals on every exit
                // path (success, early stop, error, cancellation) so interrupted
                // baselines resume without rehashing completed files.
                val session = takeActiveHashCache()
                if (session != null) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        try {
                            session.flush()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Preserve base SYNC-01 behavior in both disabled and
                            // journal-enabled modes: cache persistence is
                            // best-effort and never fails sync.
                        }
                    }
                }
            } finally {
                val recorder = activeJournalRecorder
                activeJournalRecorder = null
                if (recorder != null) {
                    try {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            if (recorder.isStarted) {
                                val s = summaryForJournal
                                val status = when {
                                    s == null -> JournalRunStatus.INTERRUPTED
                                    s.paused -> JournalRunStatus.PAUSED
                                    s.cancelled -> JournalRunStatus.INTERRUPTED
                                    s.safetyBlocked -> JournalRunStatus.INTERRUPTED
                                    s.errors > 0 -> JournalRunStatus.INTERRUPTED
                                    // A failed record/listing merge (even with
                                    // zero transfer errors) must retain entries
                                    // and never look like a clean FINISHED run.
                                    !recorder.recordMergeSucceeded -> JournalRunStatus.INTERRUPTED
                                    else -> JournalRunStatus.FINISHED
                                }
                                val cleanSuccess = s != null &&
                                    status == JournalRunStatus.FINISHED &&
                                    s.errors == 0 &&
                                    !s.paused &&
                                    !s.cancelled &&
                                    !s.safetyBlocked &&
                                    recorder.recordMergeSucceeded
                                recorder.finish(status, cleanSuccess)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Journal store failures are fail-safe and never fail sync.
                    }
                }
            }
        }
        withContext(kotlinx.coroutines.NonCancellable) {
            recordRuleObservability(rule, summary, collector, startedMs)
        }
        return summary
    }

    /**
     * Persists one rule run's bounded diagnostics + history metric atomically
     * (best-effort: observability failures never turn a sync outcome into an
     * error). Called inside NonCancellable so completed work is recorded even
     * on cancellation.
     */
    private suspend fun recordRuleObservability(
        rule: FolderRule,
        summary: RunSummary,
        collector: TransferDiagnosticsCollector,
        startedMs: Long,
    ) {
        val durationMs = (deps.monotonicClockMs() - startedMs).coerceAtLeast(0L)
        val metric = SyncMetrics.buildRunMetric(
            ruleId = rule.id,
            timestampEpochMs = deps.clock.now(),
            durationMs = durationMs,
            summary = summary,
            totals = collector.totals(),
            diagnosticsOmitted = collector.omittedCount(),
        )
        try {
            deps.store.recordSyncObservability(collector.snapshot(), listOf(metric))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Observability is local/best-effort and must not fail the sync run.
        }
    }

    private fun transferRetriesSince(client: RemoteApi, before: Long): Int {
        val delta = client.requestRetryCount() - before
        if (delta <= 0L) return 0
        return delta.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun elapsedSince(startedMs: Long): Long =
        (deps.monotonicClockMs() - startedMs).coerceAtLeast(0L)

    private fun failureDiagnostic(
        rule: FolderRule,
        relativePath: String,
        direction: String,
        localBytes: Long,
        wireBytes: Long,
        startedMs: Long,
        retries: Int,
        error: Exception,
        quotaBlocked: Boolean = false,
    ): TransferDiagnosticEntry {
        val info = TransferDiagnostics.classify(error)
        val checksumMismatch = error is UploadIntegrityException
        val quota = quotaBlocked ||
            (error is HttpStatusException && error.code == 507) ||
            (!checksumMismatch && info.statusCode == 507)
        val retryCount = retries.coerceAtLeast(0)
        return TransferDiagnosticEntry(
            timestampEpochMs = deps.clock.now(),
            ruleId = rule.id,
            relativePath = relativePath,
            direction = direction,
            localBytes = if (localBytes < 0L) -1L else localBytes,
            wireBytes = if (wireBytes < 0L) -1L else wireBytes,
            durationMs = elapsedSince(startedMs),
            attempts = 1 + retryCount,
            retries = retryCount,
            outcome = TransferOutcome.FAILURE,
            errorClass = if (checksumMismatch) {
                TransferErrorClass.CHECKSUM_MISMATCH
            } else {
                info.errorClass
            },
            statusCode = if (checksumMismatch) null else info.statusCode,
            quotaBlocked = quota,
            ambiguousUpload = direction == TransferDirection.UPLOAD && !checksumMismatch &&
                isAmbiguousUploadFailure(error),
            ambiguousRecovery = false,
            encrypted = rule.encryptionEnabled,
        )
    }

    private fun successDiagnostic(
        rule: FolderRule,
        relativePath: String,
        direction: String,
        localBytes: Long,
        wireBytes: Long,
        startedMs: Long,
        retries: Int,
        checksumVerified: Boolean = false,
        resumeUsed: Boolean = false,
        ambiguousRecovery: Boolean = false,
    ): TransferDiagnosticEntry {
        val retryCount = retries.coerceAtLeast(0)
        return TransferDiagnosticEntry(
            timestampEpochMs = deps.clock.now(),
            ruleId = rule.id,
            relativePath = relativePath,
            direction = direction,
            localBytes = if (localBytes < 0L) -1L else localBytes,
            wireBytes = if (wireBytes < 0L) -1L else wireBytes,
            durationMs = elapsedSince(startedMs),
            attempts = 1 + retryCount,
            retries = retryCount,
            outcome = TransferOutcome.SUCCESS,
            checksumVerified = checksumVerified,
            resumeUsed = resumeUsed,
            ambiguousRecovery = ambiguousRecovery,
            encrypted = rule.encryptionEnabled,
        )
    }

    private suspend fun runRuleInternal(
        rule: FolderRule,
        state: AppState,
        safetyApproval: SafetyApproval? = null,
        meteredNetwork: Boolean = false,
        collector: TransferDiagnosticsCollector = TransferDiagnosticsCollector(),
        stats: RuleRunStats = RuleRunStats(),
    ): RunSummary {
        val sourceError = MediaStoreRuleConfig.validate(rule)
        if (sourceError != null) {
            val msg = "${rule.name}: $sourceError — edit the rule"
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        val profile = state.profiles.firstOrNull { it.id == rule.profileId }
        if (profile == null) {
            val msg = "${rule.name}: server profile is missing — recreate the server or fix the rule"
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        val filterErrors = FileFilter.fromRule(rule).validate()
        if (filterErrors.isNotEmpty()) {
            val msg = "${rule.name}: invalid filters — ${filterErrors.joinToString("; ")}"
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        val filter = FileFilter.fromRule(rule)
        val password = try {
            deps.secrets.decrypt(profile.encryptedPassword, "profile:${profile.id}:password")
        } catch (e: Exception) {
            val msg = "${rule.name}: stored server password for '${profile.name}' cannot be read on this device " +
                "(Android Keystore key lost or data restored from another device) — edit the server and re-enter the password"
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        val passphrase = if (rule.encryptionEnabled) {
            try {
                deps.secrets.decrypt(rule.encryptedPassphrase, "rule:${rule.id}:passphrase")
            } catch (e: Exception) {
                val msg = "${rule.name}: stored encryption passphrase cannot be read on this device — " +
                    "edit the rule and re-enter the passphrase"
                logError("Sync failed: ${rule.name}", msg, rule.id)
                return RunSummary(errors = 1, messages = listOf(msg))
            }
        } else ""
        if (rule.encryptionEnabled && passphrase.isBlank()) {
            val msg = "${rule.name}: encryption passphrase is missing — edit the rule and re-enter it"
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        // Deterministic filename- and folder-encryption keys (only when
        // enabled). Derived once per rule run, not once per file.
        val fileNameKey: SecretKey? = if (rule.encryptionEnabled && rule.encryptFilenames) {
            EncryptedNames.deriveKey(passphrase)
        } else {
            null
        }
        val folderNameKey: SecretKey? = if (rule.encryptionEnabled && rule.encryptFolderNames) {
            EncryptedNames.deriveFolderKey(passphrase)
        } else {
            null
        }

        // Stale records that no longer belong to this rule are filtered out in
        // memory for planning and pruned only after the safety brake allows
        // the run (a blocked run leaves every record/baseline untouched).
        val root = deps.fs.tree(rule.localTreeUri)
        if (root == null || !root.exists()) {
            val msg = if (rule.mediaStoreSource != null) {
                "${rule.name}: MediaStore media library is unavailable — edit the rule"
            } else {
                "${rule.name}: local folder is unavailable — re-pick it in the rule"
            }
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }
        if (!deps.fs.canRead(root)) {
            val msg = if (rule.mediaStoreSource != null) {
                "${rule.name}: ${deps.fs.accessHint(rule.localTreeUri) ?: "MediaStore permission required for photos/videos — grant full photo/video library access in the rule"}"
            } else {
                "${rule.name}: local folder is not readable (permission revoked?) — re-pick it"
            }
            logError("Sync failed: ${rule.name}", msg, rule.id)
            return RunSummary(errors = 1, messages = listOf(msg))
        }

        // ARCH-03 B2: guarded per-rule-run mutable state used by all phases.
        val runState = RuleRunState()
        val messages = runState.messages
        var stopReason: StopReason? = null
        fun shouldStopAtBoundary(): Boolean {
            if (stopReason != null) return true
            val reason = stopRequested() ?: return false
            stopReason = reason
            markProgressStopped(reason)
            return true
        }
        val jobControl = SchedulerControl {
            if (shouldStopAtBoundary()) {
                when (stopReason) {
                    StopReason.CANCELLED -> SchedulerControlState.CANCELLED
                    StopReason.PAUSED -> SchedulerControlState.PAUSED
                    null -> SchedulerControlState.CANCELLED
                }
            } else {
                SchedulerControlState.RUNNING
            }
        }
        val jobExecutor = RuleJobExecutor(RuleJobExecutor.scopeFor(profile, rule))
        val jobStageHooks: () -> SchedulerHooks? = { testSchedulerHooks }
        // Honor pause/cancel requested during scanning/listing before any
        // planning or destructive work starts.
        if (shouldStopAtBoundary()) return earlyStoppedRuleSummary(rule, stopReason!!, messages)
        val deferredLocalCleanup = mutableListOf<FsNode>()
        val collectedLocals = try {
            collectLocalFiles(
                root, rule.recursive, rule.includeHidden, messages,
                deferredCleanup = deferredLocalCleanup,
            )
        } catch (e: SafetyPathException) {
            return safetyPathBlocked(rule, state.settings, e.reason, e.detail)
        }
        if (shouldStopAtBoundary()) return earlyStoppedRuleSummary(rule, stopReason!!, messages)

        val effectiveBandwidth = Bandwidth.resolve(rule, state.settings, meteredNetwork)
        val verifyRemoteContent = state.settings.verifyRemoteContent
        val client = deps.remotes.create(
            profile,
            password,
            effectiveBandwidth,
            bandwidthRuntime(currentCoroutineContext()[Job]),
        )
        val ensuredDirs = runState.ensuredDirs
        // Remote directory creation is deferred until AFTER the safety brake
        // allows the run so a blocked run has no remote side effects. Listing
        // a missing writable rule root (404) is treated as an empty folder
        // and created below once safety passes.
        val listingResolution = try {
            resolveRemoteListing(client, rule, profile, fileNameKey, folderNameKey)
        } catch (e: SafetyPathException) {
            return safetyPathBlocked(rule, state.settings, e.reason, e.detail)
        }
        val listing = listingResolution.listing
        val listingStateCommit = listingResolution.stateCommit
        val listingExpectedIdentity = listingResolution.expectedIdentity
        if (shouldStopAtBoundary()) return earlyStoppedRuleSummary(rule, stopReason!!, messages)
        messages += listing.notes
        val remotes = listing.files
        val remoteByPath = remotes.associate { it.relativePath to it.size }
        val remoteDirCache = runState.remoteDirCache
        // Paths hidden by this rule's filters (path or metadata). Unencrypted
        // rules evaluate size/date symmetrically on every present side;
        // encrypted rules use local plaintext metadata only when local exists
        // (remote-only paths skip metadata bounds until downloaded). Used to
        // keep their existing records inert (no baseline refresh, hash
        // migration, hashing/reads, or expiry deletion): filtering a path out
        // never deletes local/remote files, it only makes the path invisible.
        val filteredOutPaths: Set<String> = buildSet {
            val localByPath = collectedLocals.associateBy { it.relativePath }
            val remoteByPath = remotes.associateBy { it.relativePath }
            for (path in localByPath.keys + remoteByPath.keys) {
                val local = localByPath[path]
                val remote = remoteByPath[path]
                val visible = filter.matchesPath(path) &&
                    filter.matchesMetadataForSides(
                        encrypted = rule.encryptionEnabled,
                        hasLocal = local != null,
                        localSizeBytes = local?.size ?: -1L,
                        localModifiedMs = local?.lastModified ?: 0L,
                        hasRemote = remote != null,
                        remoteSizeBytes = remote?.size ?: -1L,
                        remoteModifiedMs = remote?.lastModifiedMs ?: 0L,
                    )
                if (!visible) add(path)
            }
        }

        // One consistent safety/expiry snapshot: planning/brake and applyExpiry
        // both use these rules/records and the same cutoff time (safetyNowMs).
        val safetySnapshot = deps.store.load()
        val recordSynced = safetySnapshot.syncedFiles.filter {
            it.ruleId == rule.id && EngineRules.recordBelongsToRule(it, rule, filter)
        }
        val recordByPath = recordSynced.filter { !it.tombstone }.associateBy { it.relativePath }
        val recordEtagByPath = recordSynced
            .filter { !it.tombstone }
            .associate { it.relativePath to it.remoteEtag }
        val tombstones = recordSynced.filter { it.tombstone }.associate { it.relativePath to it.remoteSize }
        val remoteModifiedByPath = remotes.associate { it.relativePath to it.lastModifiedMs }
        val remoteEtagByPath = remotes.associate { it.relativePath to it.etag }
        // SYNC-01/ARCH-04 opt-in local hash cache session. Disabled by default
        // (active=false -> every helper calls the existing fresh hashNode
        // path with no extra reads/store writes). Enabled sessions reuse
        // metadata-matching cached hashes, checkpoint progressively, and
        // persist new hashes for resumed/interrupted baseline runs.
        val hashScope = LocalHashCache.scopeFor(rule, profile)
        // ARCH-03 B2 per-rule committed record/hash batching path. Batching is
        // configured not to auto-flush between explicit rule commit points so
        // sequential persistence timing/write counts stay identical to B1;
        // record merges run through commitBatch with the current rule merge
        // transform (including the S5 atomic listing+records Store callback),
        // and hash-cache checkpoints/flushes share the same committer mutex via
        // its coalescing hash queue (flushHashOnly keeps the two queues
        // independent so a failed record commit is never retried by a hash
        // flush).
        val recordCommitter = RuleRecordCommitter(
            ruleId = rule.id,
            maxPendingRecords = Int.MAX_VALUE,
            maxPendingHashEntries = Int.MAX_VALUE,
            flushIntervalMs = 0L,
            commitRecords = { _ ->
                throw IllegalStateException("record commit requires commitBatch context")
            },
            commitHashCache = { upserts, removals ->
                deps.store.updateLocalHashCache(rule.id, hashScope, upserts, removals)
            },
        )
        val hashCache = HashCacheSession(
            ruleId = rule.id,
            scope = hashScope,
            enabled = state.settings.localHashCacheEnabled,
            initialEntries = state.localHashCache,
            nowMs = { deps.clock.now() },
            monotonicNowMs = { deps.monotonicClockMs() },
            persist = { upserts, removals ->
                var rejected = false
                for (entry in upserts) {
                    if (!recordCommitter.recordHashUpsert(entry)) rejected = true
                }
                for (path in removals) {
                    if (!recordCommitter.recordHashRemoval(path)) rejected = true
                }
                if (rejected) false else recordCommitter.flushHashOnly()
            },
        )
        setActiveHashCache(hashCache)
        // Keep the per-rule index consistent with the current local listing:
        // remove entries for paths that were deleted/renamed out of the tree
        // (filtered/hidden-from-plan local files are still in collectedLocals,
        // so only genuinely absent paths are pruned).
        hashCache.retainLocalPaths(collectedLocals.mapTo(HashSet()) { it.relativePath })
        // Opt-in full content verification (plus MediaStore dedupe hashing):
        // stream SHA-256 hashes for extension-visible local files once here
        // (with cache reuse/progress when SYNC-01 hash cache is enabled) so
        // the planner can spot same-size/same-mtime edits. The planner only
        // compares hashes in the propagateEdits branch, so the verify pass is
        // skipped entirely unless both options are on (no dead-flag hashing).
        val prehash = prehashLocalFiles(
            rule = rule,
            collectedLocals = collectedLocals,
            filteredOutPaths = filteredOutPaths,
            recordByPath = recordByPath,
            hashCache = hashCache,
            progress = progress,
            messages = messages,
            checkStop = { shouldStopAtBoundary() },
        )
        if (prehash.stopped) return earlyStoppedRuleSummary(rule, stopReason!!, messages)
        val verifyHashes = prehash.verifyHashes
        val mediaDedupeHashes = prehash.mediaDedupeHashes
        val mediaDuplicateToKept = prehash.mediaDuplicateToKept
        val dedupeSkippedPaths: Set<String> = mediaDuplicateToKept.keys
        val localContentHashes: Map<String, String?> =
            if (mediaDedupeHashes.isEmpty()) verifyHashes else verifyHashes + mediaDedupeHashes
        if (shouldStopAtBoundary()) return earlyStoppedRuleSummary(rule, stopReason!!, messages)
        // Dedupe-skipped locals stay in the local presence maps (so the remote
        // side/records are never mistaken for one-sided misses) but ALL planned
        // actions for those paths are suppressed below: no upload, download,
        // replace, delete propagation, conflict copy or expiry. Both sides and
        // existing records for skipped duplicates stay untouched.
        val locals = collectedLocals
        val rawPlan = Planner.plan(
            mode = rule.mode,
            locals = locals.map {
                LocalEntry(it.relativePath, it.size, it.lastModified, localContentHashes[it.relativePath])
            },
            remotes = remotes,
            includeExtensions = rule.includeExtensions,
            excludeExtensions = rule.excludeExtensions,
            encrypted = rule.encryptionEnabled,
            tombstones = tombstones,
            expectedRemoteSizes = if (rule.encryptionEnabled) {
                buildMap {
                    for (local in locals) {
                        if (local.size < 0) continue
                        val expected = Planner.expectedEncryptedSizes(local.size, rule.padEncryptedSizes) ?: continue
                        put(local.relativePath, expected)
                    }
                }
            } else {
                emptyMap()
            },
            syncedRecords = recordSynced.filter { !it.tombstone }.associateBy { it.relativePath },
            propagateEdits = rule.propagateEdits,
            propagateDeletions = rule.propagateDeletions,
            verifyContents = rule.verifyContents,
            fileFilter = filter,
        )
        val plan = if (dedupeSkippedPaths.isEmpty()) {
            rawPlan
        } else {
            rawPlan.copy(
                uploads = rawPlan.uploads.filter { it !in dedupeSkippedPaths },
                downloads = rawPlan.downloads.filter { it !in dedupeSkippedPaths },
                conflicts = rawPlan.conflicts.filter { it !in dedupeSkippedPaths },
                replaceUploads = rawPlan.replaceUploads.filter { it !in dedupeSkippedPaths },
                replaceDownloads = rawPlan.replaceDownloads.filter { it !in dedupeSkippedPaths },
                deleteLocals = rawPlan.deleteLocals.filter { it !in dedupeSkippedPaths },
                deleteRemotes = rawPlan.deleteRemotes.filter { it !in dedupeSkippedPaths },
            )
        }
        // Filtered-out and dedupe-skipped paths are inert: no expiry, baseline
        // refresh, hash migration, recording or tombstoning.
        val inactivePaths: Set<String> = filteredOutPaths + dedupeSkippedPaths

        val localByPath = locals.associateBy { it.relativePath }
        // SYNC-11/SYNC-15 safety brake: evaluate BEFORE any transfer, trash
        // move, replace or expiry deletion. A blocked rule leaves local/remote
        // files, records and baselines completely untouched.
        val safetyNowMs = deps.clock.now()
        fun safetyVisible(paths: Iterable<String>): Int =
            paths.count { path ->
                path !in filteredOutPaths &&
                    ExtensionFilter.matches(path, rule.includeExtensions, rule.excludeExtensions)
            }
        val localVisibleCount = safetyVisible(locals.map { it.relativePath })
        val remoteVisibleCount = safetyVisible(remotes.map { it.relativePath })
        val trackedVisibleCount = safetyVisible(recordByPath.keys)
        val localSizesByPath = locals.associate { it.relativePath to (it.size to it.lastModified) }
        val mediaStoreExpiryBlockedByOtherEnabledRule = rule.mediaStoreSource != null &&
            safetySnapshot.rules.any { it.enabled && it.id != rule.id }
        if (mediaStoreExpiryBlockedByOtherEnabledRule && rule.deleteAfterDays > 0) {
            messages += "${rule.name}: delete-after-sync for MediaStore is skipped while other enabled rules exist " +
                "(cross-rule SAF/MediaStore overlap cannot be verified safely)"
        }
        val plannedExpiryTargets = SafetyBrake.plannedExpiryTargets(
            rule = rule,
            records = recordSynced,
            localSizesByPath = localSizesByPath,
            remoteSizesByPath = remoteByPath,
            filteredOutPaths = inactivePaths,
            protectedPaths = plan.conflicts.toSet(),
            otherRuleBlocked = { rec ->
                mediaStoreExpiryBlockedByOtherEnabledRule ||
                    EngineRules.otherRuleNeedsDocument(
                        record = rec,
                        ruleId = rule.id,
                        synced = safetySnapshot.syncedFiles,
                        allRules = safetySnapshot.rules,
                        nowMs = safetyNowMs,
                    )
            },
            nowMs = safetyNowMs,
        )
        val safetyTargets = buildList {
            plan.deleteLocals.forEach { add(SafetyTarget(it, SafetyDirection.LOCAL_DELETE)) }
            plan.deleteRemotes.forEach { add(SafetyTarget(it, SafetyDirection.REMOTE_DELETE)) }
            plan.replaceUploads.forEach { add(SafetyTarget(it, SafetyDirection.REPLACE_REMOTE)) }
            plan.replaceDownloads.forEach { add(SafetyTarget(it, SafetyDirection.REPLACE_LOCAL)) }
            if (rule.keepBothConflictCopies && rule.mode == SyncMode.TWO_WAY) {
                plan.conflicts
                    .filter { recordByPath[it]?.integrityMismatch != true }
                    .forEach { add(SafetyTarget(it, SafetyDirection.REPLACE_LOCAL)) }
            }
            addAll(plannedExpiryTargets)
        }
        val approvalAlreadyConsumed = safetyApproval != null &&
            SafetyApprovalRegistry.isConsumed(safetyApproval, safetyNowMs)
        val safetyDecision = SafetyBrake.evaluate(
            rule = rule,
            settings = safetySnapshot.settings,
            localVisibleCount = localVisibleCount,
            remoteVisibleCount = remoteVisibleCount,
            trackedCount = trackedVisibleCount,
            targets = safetyTargets,
            approval = safetyApproval,
            nowMs = safetyNowMs,
            approvalAlreadyConsumed = approvalAlreadyConsumed,
        )
        if (!safetyDecision.allowed) {
            return blockedSafetySummary(rule, safetyDecision)
        }
        if (safetyDecision.approvedByOneShot) {
            if (safetyApproval == null ||
                !SafetyApprovalRegistry.consume(safetyApproval, safetyNowMs)
            ) {
                // Lost a race with another consumer: fail closed as replay.
                val replay = SafetyBrake.evaluate(
                    rule = rule,
                    settings = safetySnapshot.settings,
                    localVisibleCount = localVisibleCount,
                    remoteVisibleCount = remoteVisibleCount,
                    trackedCount = trackedVisibleCount,
                    targets = safetyTargets,
                    approval = safetyApproval,
                    nowMs = safetyNowMs,
                    approvalAlreadyConsumed = true,
                )
                return blockedSafetySummary(rule, replay)
            }
        }
        // DAV-08 upload quota preflight: fetch fresh quota once per rule run
        // before any remote folder creation or upload. Only when uploads are
        // planned and the last report did not explicitly say quota is
        // unsupported. Planned sizes use the exact upload wire size (WDS3 or
        // opt-in padded WDS4 ciphertext for encrypted rules, plaintext
        // otherwise). Insufficient quota blocks all planned uploads/replace
        // uploads and conflict-copy uploads without partial transfer; downloads
        // and non-upload actions continue. Remaining quota is budgeted down by
        // actual transferred wire bytes and checked again before late conflict
        // copies discovered during replace downloads. Unsupported/malformed/
        // failed quota probes fail open with a note.
        val quotaUploadPaths = plan.uploads + plan.replaceUploads
        val quotaConflictCopiesPlanned = rule.keepBothConflictCopies &&
            rule.mode == SyncMode.TWO_WAY && plan.conflicts.isNotEmpty()
        val quotaBlockedPaths = mutableSetOf<String>()
        var quotaBlockedConflictCopies = false
        var quotaBlockedMessage: String? = null
        var quotaFetchAttempted = false
        // ARCH-03 B1: thread-safe budget replacing the plain remaining var.
        // Still spends actual remoteSize after confirmed success and fails open
        // when unknown/unsupported; Slice C/D parallel uploads can reserve.
        val quotaBudget = QuotaBudget()
        val quotaFetchAllowed = profile.lastCapabilities?.quotaSupported != false

        fun fetchQuotaForRun(): QuotaResult? {
            quotaFetchAttempted = true
            val result = try {
                client.fetchQuota()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                QuotaResult(error = e.message ?: e::class.java.simpleName)
            }
            if (result != null && result.supported) {
                quotaBudget.updateRemainingBytes(Quota.normalizeBytes(result.availableBytes))
            }
            return result
        }
        if (Quota.shouldFetchForPreflight(
                profile.lastCapabilities,
                quotaUploadPaths.isNotEmpty() || quotaConflictCopiesPlanned,
            )
        ) {
            var plannedUploadBytes = 0L
            var allUploadSizesKnown = true
            var sizeOverflow = false
            fun addPlannedUploadSize(size: Long?) {
                if (size == null || size < 0L) {
                    allUploadSizesKnown = false
                } else if (size > Long.MAX_VALUE - plannedUploadBytes) {
                    plannedUploadBytes = Long.MAX_VALUE
                    sizeOverflow = true
                } else {
                    plannedUploadBytes += size
                }
            }
            fun addPlannedUploadPath(path: String) {
                val local = localByPath[path]
                addPlannedUploadSize(
                    local?.let {
                        Quota.uploadWireBytes(it.size, rule.encryptionEnabled, rule.padEncryptedSizes)
                    },
                )
            }
            for (path in quotaUploadPaths) addPlannedUploadPath(path)
            if (quotaConflictCopiesPlanned) {
                for (path in plan.conflicts) addPlannedUploadPath(path)
            }
            val quota: QuotaResult? = fetchQuotaForRun()
            if (quota != null) {
                when (val preflight = Quota.evaluateUploadPreflight(
                    quota,
                    plannedUploadBytes,
                    allSizesKnown = allUploadSizesKnown && !sizeOverflow,
                    plannedBytesOverflow = sizeOverflow,
                )) {
                    is QuotaPreflight.Insufficient -> {
                        quotaBlockedPaths += quotaUploadPaths
                        quotaBlockedConflictCopies = quotaConflictCopiesPlanned
                        quotaBlockedMessage = preflight.message
                    }
                    is QuotaPreflight.Unknown -> {
                        messages += "${rule.name}: upload quota preflight skipped: " +
                            (preflight.reason ?: "quota unknown")
                    }
                    is QuotaPreflight.Allowed -> Unit
                }
            }
        }
        val quotaBlocksAllUploads = quotaBlockedPaths.isNotEmpty() || quotaBlockedConflictCopies
        // Safety allowed: now it is safe to perform deferred engine housekeeping
        // (stale temp/resume cleanup) and create the remote root directory.
        for (node in deferredLocalCleanup) {
            runCatching { if (node.exists()) deps.fs.delete(node) }
        }
        if (rule.mode != SyncMode.DOWNLOAD_ONLY && !quotaBlocksAllUploads) {
            ensureRemoteDir(client, WebDavPaths.normalizeRemotePath(rule.remotePath), ensuredDirs)
        }
        if (safetyDecision.approvedByOptOut) {
            messages += "${rule.name}: safety brake bypassed by per-rule 'Allow mass deletes' opt-in " +
                "(${safetyDecision.deleteCount} destructive operation${if (safetyDecision.deleteCount == 1) "" else "s"})"
        }
        if (safetyDecision.approvedByOneShot) {
            messages += "${rule.name}: safety brake bypassed by one-shot approval for this exact deletion plan"
        }
        // Drop records that no longer belong to this rule (filters/recursion/tree).
        deps.store.updateSynced { current ->
            current.filter { it.ruleId != rule.id || EngineRules.recordBelongsToRule(it, rule, filter) }
        }
        // Only validate/encode directories actually needed by visible planned
        // uploads/replacements (and two-way conflict copies), after listing so
        // existing legacy plaintext folders are reused rather than re-encoded.
        if (folderNameKey != null) {
            try {
                validatePlannedFolderNames(
                    rule, plan, localByPath, listing, folderNameKey, remoteDirCache,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "${rule.name}: ${e.message ?: "folder name cannot be encrypted"}"
                logError("Sync failed: ${rule.name}", msg, rule.id)
                return RunSummary(errors = 1, messages = listOf(msg))
            }
        }
        val migration = computeMigratedLocalHashes(
            recordSynced = recordSynced,
            inactivePaths = inactivePaths,
            localByPath = localByPath,
            localContentHashes = localContentHashes,
            hashCache = hashCache,
            progress = progress,
            checkStop = { shouldStopAtBoundary() },
        )
        if (migration.stopped) return earlyStoppedRuleSummary(rule, stopReason!!, messages)
        val migratedLocalHashes = migration.hashes
        val protectedPaths = runState.protectedPaths
        protectedPaths += plan.conflicts
        // Dedupe-skipped paths stay untouched even if they have existing records.
        protectedPaths += dedupeSkippedPaths
        val lateConflicts = runState.lateConflicts
        val removedRelativePaths = runState.removedRelativePaths
        val newRecords = runState.newRecords
        val dirCache = runState.dirCache
        val quotaBlockedMsg = quotaBlockedMessage
        if (quotaBlockedMsg != null) {
            for (path in quotaBlockedPaths) {
                stats.incErrors()
                stats.incQuotaBlockedUploadCount()
                protectedPaths += path
                messages += "${rule.name}: upload $path failed: $quotaBlockedMsg"
                val queuedLocal = localByPath[path]
                val queuedWire = queuedLocal?.let {
                    Quota.uploadWireBytes(it.size, rule.encryptionEnabled, rule.padEncryptedSizes)
                } ?: -1L
                collector.record(
                    TransferDiagnosticEntry(
                        timestampEpochMs = deps.clock.now(),
                        ruleId = rule.id,
                        relativePath = path,
                        direction = TransferDirection.UPLOAD,
                        localBytes = queuedLocal?.size ?: -1L,
                        wireBytes = queuedWire,
                        durationMs = 0L,
                        attempts = 1,
                        retries = 0,
                        outcome = TransferOutcome.FAILURE,
                        errorClass = TransferErrorClass.QUOTA_BLOCKED,
                        quotaBlocked = true,
                        encrypted = rule.encryptionEnabled,
                    ),
                )
            }
        }
        // Budget remaining quota down by actual transferred wire bytes.
        fun spendQuota(wireBytes: Long?) {
            quotaBudget.spend(wireBytes)
        }
        val now = deps.clock.now()
        // Establish a baseline for already-matching, previously unrecorded
        // pairs (first-seen files, create-both same-size, or files left
        // unrecorded after a fail-closed upload recovery). Without this they
        // would stay unrecorded forever and same-size edits would be invisible.
        val remoteByPathEntry = remotes.associateBy { it.relativePath }
        val normalizedRuleRootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val remoteFullPathByPath = remotes.associate { entry ->
            entry.relativePath to WebDavPaths.joinRelativePath(
                normalizedRuleRootRemote,
                listing.remotePaths[entry.relativePath] ?: entry.relativePath,
            )
        }
        val plannedPaths = buildSet {
            addAll(plan.uploads)
            addAll(plan.downloads)
            addAll(plan.conflicts)
            addAll(plan.replaceUploads)
            addAll(plan.replaceDownloads)
            addAll(plan.deleteLocals)
            addAll(plan.deleteRemotes)
        }
        val baseline = buildBaselineRecords(
            rule = rule,
            locals = locals,
            inactivePaths = inactivePaths,
            remoteByPathEntry = remoteByPathEntry,
            remoteFullPathByPath = remoteFullPathByPath,
            recordByPath = recordByPath,
            plannedPaths = plannedPaths,
            protectedPaths = protectedPaths,
            localContentHashes = localContentHashes,
            hashCache = hashCache,
            progress = progress,
            now = now,
            checkStop = { shouldStopAtBoundary() },
            client = client,
            passphrase = passphrase,
            verifyRemoteContent = verifyRemoteContent,
        )
        if (baseline.stopped) {
            // Preserve every verification result already collected before the
            // stop boundary (mismatches/errors/notices) in the stopped summary
            // and log without creating baseline records or running later
            // transfers, conflict copies, expiry or trash sweeps.
            protectedPaths += baseline.failedPaths
            protectedPaths += baseline.conflicts
            protectedPaths += plannedPaths
            stats.addErrors(baseline.errors)
            messages += baseline.notices
            stats.unresolvedConflicts += baseline.conflicts
            val stoppedConflicts = stats.unresolvedConflicts
            for (relativePath in stoppedConflicts) {
                messages += "${rule.name}: conflict (kept both sides) $relativePath"
            }
            return finishRuleRunSummary(
                rule = rule,
                stats = stats,
                stopReason = stopReason,
                unresolvedConflicts = stoppedConflicts,
                localByPath = localByPath,
                remoteByPath = remoteByPath,
                messages = messages,
            )
        }
        newRecords += baseline.records
        protectedPaths += baseline.failedPaths
        protectedPaths += baseline.conflicts
        stats.addErrors(baseline.errors)
        messages += baseline.notices
        stats.unresolvedConflicts += baseline.conflicts
        val unresolvedConflicts = stats.unresolvedConflicts
        val quotaBlockedConflictPaths = runState.quotaBlockedConflictPaths
        // Progress plan totals (XFER-03): uploads/replace uploads use known local
        // sizes, downloads/replace downloads use known remote listing sizes,
        // deletes count as zero-byte actions; conflict paths count too. If any
        // planned size is unknown the overall bytes total stays null so UI/ETA
        // never show a misleading percentage.
        var plannedFiles = 0
        var plannedBytes = 0L
        var allPlannedSizesKnown = true
        fun addPlanned(size: Long?) {
            plannedFiles++
            if (size == null || size < 0L) {
                allPlannedSizesKnown = false
            } else {
                plannedBytes = if (size > Long.MAX_VALUE - plannedBytes) {
                    Long.MAX_VALUE
                } else {
                    plannedBytes + size
                }
            }
        }
        for (path in plan.uploads) addPlanned(localByPath[path]?.size)
        for (path in plan.replaceUploads) addPlanned(localByPath[path]?.size)
        for (path in plan.downloads) addPlanned(remoteByPath[path])
        for (path in plan.replaceDownloads) addPlanned(remoteByPath[path])
        for (path in plan.deleteRemotes) addPlanned(0L)
        for (path in plan.deleteLocals) addPlanned(0L)
        if (rule.keepBothConflictCopies && rule.mode == SyncMode.TWO_WAY) {
            for (path in plan.conflicts) {
                addPlanned(localByPath[path]?.size)
                addPlanned(remoteByPath[path])
            }
        } else {
            for (path in plan.conflicts) addPlanned(0L)
        }
        progress?.plan(plannedFiles, if (allPlannedSizesKnown) plannedBytes else null)
        val handledConflictPaths = runState.handledConflictPaths
        // Honor a pause/cancel requested during scanning/planning before any
        // transfer starts; loops also re-check before every file action.
        shouldStopAtBoundary()
        journalSetPhase(JournalRunPhase.TRANSFERRING)

        try {
        processPlannedUploads(
            paths = plan.uploads,
            rule = rule,
            profile = profile,
            client = client,
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
            state = runState,
            localByPath = localByPath,
            recordByPath = recordByPath,
            quotaBlockedPaths = quotaBlockedPaths,
            listing = listing,
            passphrase = passphrase,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            hashCache = hashCache,
            stats = stats,
            collector = collector,
            verifyRemoteContent = verifyRemoteContent,
            now = now,
            quotaBudget = quotaBudget,
        )
        shouldStopAtBoundary()

        processPlannedDownloads(
            client = client,
            rule = rule,
            profile = profile,
            root = root,
            paths = plan.downloads,
            verifyRemoteContent = verifyRemoteContent,
            remoteByPath = remoteByPath,
            remoteModifiedByPath = remoteModifiedByPath,
            remoteEtagByPath = remoteEtagByPath,
            progress = progress,
            passphrase = passphrase,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            listing = listing,
            dirCache = dirCache,
            remoteDirCache = remoteDirCache,
            newRecords = newRecords,
            stats = stats,
            protectedPaths = protectedPaths,
            collector = collector,
            messages = messages,
            hashCache = hashCache,
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
        )
        shouldStopAtBoundary()

        processReplaceUploads(
            client = client,
            rule = rule,
            profile = profile,
            listing = listing,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            remoteDirCache = remoteDirCache,
            ensuredDirs = ensuredDirs,
            replaceUploads = plan.replaceUploads,
            quotaBlockedPaths = quotaBlockedPaths,
            localByPath = localByPath,
            remoteByPath = remoteByPath,
            remoteModifiedByPath = remoteModifiedByPath,
            remoteEtagByPath = remoteEtagByPath,
            recordEtagByPath = recordEtagByPath,
            remotePathEntry = remoteByPathEntry,
            recordByPath = recordByPath,
            passphrase = passphrase,
            now = now,
            progress = progress,
            stats = stats,
            protectedPaths = protectedPaths,
            newRecords = newRecords,
            hashCache = hashCache,
            collector = collector,
            messages = messages,
            spendQuota = { spendQuota(it) },
            verifyRemoteContent = verifyRemoteContent,
            shouldStopAtBoundary = { shouldStopAtBoundary() },
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
        )
        shouldStopAtBoundary()
        processReplaceDownloads(
            paths = plan.replaceDownloads,
            rule = rule,
            profile = profile,
            client = client,
            root = root,
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
            listing = listing,
            passphrase = passphrase,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            remoteByPath = remoteByPath,
            remoteModifiedByPath = remoteModifiedByPath,
            remoteEtagByPath = remoteEtagByPath,
            recordByPath = recordByPath,
            localByPath = localByPath,
            migratedLocalHashes = migratedLocalHashes,
            hashCache = hashCache,
            state = runState,
            stats = stats,
            collector = collector,
            verifyRemoteContent = verifyRemoteContent,
        )
        shouldStopAtBoundary()
        journalSetPhase(JournalRunPhase.DELETING)
        processDeletePropagation(
            client = client,
            rule = rule,
            profile = profile,
            root = root,
            passphrase = passphrase,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            listing = listing,
            remoteDirCache = remoteDirCache,
            ensuredDirs = ensuredDirs,
            deleteRemotes = plan.deleteRemotes,
            deleteLocals = plan.deleteLocals,
            remoteByPath = remoteByPath,
            remoteModifiedByPath = remoteModifiedByPath,
            remoteEtagByPath = remoteEtagByPath,
            recordEtagByPath = recordEtagByPath,
            remotePathEntry = remoteByPathEntry,
            recordByPath = recordByPath,
            localByPath = localByPath,
            migratedLocalHashes = migratedLocalHashes,
            hashCache = hashCache,
            progress = progress,
            stats = stats,
            protectedPaths = protectedPaths,
            removedRelativePaths = removedRelativePaths,
            collector = collector,
            messages = messages,
            now = now,
            verifyRemoteContent = verifyRemoteContent,
            shouldStopAtBoundary = { shouldStopAtBoundary() },
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
        )

        val conflictPaths = (plan.conflicts + lateConflicts).distinct().sorted()
        // Never overwrite a PAUSED/CANCELLED progress phase with CONFLICT once
        // an earlier phase observed a stop boundary.
        if (conflictPaths.isNotEmpty() && stopReason == null) {
            progress?.enterPhase(SyncPhase.CONFLICT)
            journalSetPhase(JournalRunPhase.CONFLICT)
        }
        processConflictCopies(
            client = client,
            rule = rule,
            profile = profile,
            root = root,
            passphrase = passphrase,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            listing = listing,
            dirCache = dirCache,
            remoteDirCache = remoteDirCache,
            ensuredDirs = ensuredDirs,
            planConflicts = plan.conflicts,
            conflictPaths = conflictPaths,
            handledConflictPaths = handledConflictPaths,
            unresolvedConflicts = unresolvedConflicts,
            recordByPath = recordByPath,
            localByPath = localByPath,
            remoteByPath = remoteByPath,
            remoteModifiedByPath = remoteModifiedByPath,
            remoteEtagByPath = remoteEtagByPath,
            filter = filter,
            now = now,
            hashCache = hashCache,
            stats = stats,
            protectedPaths = protectedPaths,
            newRecords = newRecords,
            collector = collector,
            messages = messages,
            quotaBlockedConflictCopies = quotaBlockedConflictCopies,
            quotaBlockedMsg = quotaBlockedMsg,
            quotaFetchAllowed = quotaFetchAllowed,
            quotaFetchAttemptedInitial = quotaFetchAttempted,
            fetchLateQuota = { fetchQuotaForRun() },
            remainingQuota = { quotaBudget.remainingBytes() },
            quotaBlockedConflictPaths = quotaBlockedConflictPaths,
            spendQuota = { spendQuota(it) },
            verifyRemoteContent = verifyRemoteContent,
            shouldStopAtBoundary = { shouldStopAtBoundary() },
            executor = jobExecutor,
            control = jobControl,
            hooks = jobStageHooks,
        )
        shouldStopAtBoundary()
        } catch (e: CancellationException) {
            // Persist completed transfers/removals once on cancellation so
            // bookkeeping is not lost and delete-after-sync timers stay accurate.
            withContext(kotlinx.coroutines.NonCancellable) {
                mergeRuleRecords(
                    rule, profile, newRecords, emptySet(), emptySet(), emptySet(),
                    removedRelativePaths = removedRelativePaths,
                    protectedPaths = protectedPaths,
                    migratedLocalHashes = migratedLocalHashes,
                    filteredOutPaths = inactivePaths,
                    recordCommitter = recordCommitter,
                )
            }
            throw e
        } catch (e: Exception) {
            // A stage/hook failure that escapes a phase aborts the rule after
            // FAIL_FAST. Persist every already-completed record/removal first
            // (NonCancellable, no S5 listing token advance) so a single later
            // failure never drops earlier completed work.
            withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    mergeRuleRecords(
                        rule, profile, newRecords, emptySet(), emptySet(), emptySet(),
                        removedRelativePaths = removedRelativePaths,
                        protectedPaths = protectedPaths,
                        migratedLocalHashes = migratedLocalHashes,
                        filteredOutPaths = inactivePaths,
                        recordCommitter = recordCommitter,
                    )
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (persist: Exception) {
                    e.addSuppressed(persist)
                }
            }
            throw e
        }
        var stopped = stopReason != null
        if (stopped) {
            // Any conflict path not reached before the pause/cancel boundary
            // remains protected/unresolved and is counted in the log summary.
            for (path in (plan.conflicts + lateConflicts).distinct().sorted()) {
                if (path !in handledConflictPaths && path !in unresolvedConflicts) {
                    unresolvedConflicts += path
                    protectedPaths += path
                }
            }
        }
        for (relativePath in unresolvedConflicts) {
            messages += "${rule.name}: conflict (kept both sides) $relativePath"
        }
        for (relativePath in unresolvedConflicts.distinct()) {
            if (relativePath in quotaBlockedConflictPaths) continue
            val integrity = recordByPath[relativePath]?.integrityMismatch == true
            collector.record(
                TransferDiagnosticEntry(
                    timestampEpochMs = deps.clock.now(),
                    ruleId = rule.id,
                    relativePath = relativePath,
                    direction = TransferDirection.CONFLICT,
                    localBytes = localByPath[relativePath]?.size ?: -1L,
                    wireBytes = remoteByPath[relativePath] ?: -1L,
                    durationMs = 0L,
                    attempts = 1,
                    retries = 0,
                    outcome = TransferOutcome.CONFLICT,
                    errorClass = if (integrity) TransferErrorClass.CHECKSUM_MISMATCH else null,
                    encrypted = rule.encryptionEnabled,
                ),
            )
        }

        // Tombstones whose remote file is gone in this full listing no longer
        // suppress anything and can be pruned. Dedupe-skipped paths are left
        // untouched (records preserved).
        val pruneKeys = recordSynced
            .filter {
                it.tombstone &&
                    it.relativePath !in remoteByPath.keys &&
                    it.relativePath !in dedupeSkippedPaths
            }
            .map { recordKey(it) }
            .toSet()

        // Pause/cancel returns at a safe file boundary: completed records are
        // persisted below, but destructive expiry/sweep work waits for a later
        // complete run. Protect every planned path from baseline refresh so a
        // skipped replace/delete cannot look already-reconciled next run.
        if (stopped) protectedPaths += plannedPaths
        val expiry = if (stopped) {
            ExpiryOutcome(0, emptySet(), emptySet(), 0)
        } else {
            journalSetPhase(JournalRunPhase.DELETING)
            applyExpiry(
                rule, profile, remoteByPath, protectedPaths, messages, newRecords, pruneKeys,
                removedRelativePaths, remoteModifiedByPath, remoteEtagByPath, migratedLocalHashes,
                inactivePaths,
                shouldStop = { shouldStopAtBoundary() },
                root = root,
                localByPath = localByPath,
                expiryNowMs = safetyNowMs,
                expiryState = safetySnapshot,
                plannedExpiryPaths = plannedExpiryTargets.mapTo(mutableSetOf()) { it.relativePath },
                hashCache = hashCache,
                verifyRemoteContent = verifyRemoteContent,
                executor = jobExecutor,
                control = jobControl,
                hooks = jobStageHooks,
                recordCommitter = recordCommitter,
            )
        }
        stats.addErrors(expiry.failed)
        stats.setDeletedExpired(expiry.deleted)
        if (stopReason != null) {
            stopped = true
            protectedPaths += plannedPaths
        }

        // DAV-02 S5: advance the listing state/token only on a clean,
        // non-paused/cancelled/error run and commit it atomically with the
        // synced-record merge below. This applies equally to incremental
        // REPORT updates and freshly reconciled full-listing baselines
        // (initial/staleness/fallback/confirmed-removal runs). Safety-blocked/
        // early-returned/error/paused/cancelled runs keep the old state/token
        // so changes replay next run.
        val allowListingCommit = listingStateCommit != null &&
            stopReason == null &&
            stats.errors == 0 &&
            currentCoroutineContext()[Job]?.isActive != false
        val listingCommitToPersist = if (allowListingCommit) listingStateCommit else null

        // Persist BEFORE sweep: completed records must survive cancellation
        // that happens during retention cleanup.
        withContext(kotlinx.coroutines.NonCancellable) {
            mergeRuleRecords(
                rule, profile, newRecords, pruneKeys,
                expiry.removedKeys, expiry.tombstoneKeys,
                remoteModifiedByPath, removedRelativePaths, remoteEtagByPath,
                protectedPaths, migratedLocalHashes,
                filteredOutPaths = inactivePaths,
                listingStateCommit = listingCommitToPersist,
                listingExpectedIdentity = listingExpectedIdentity,
                recordCommitter = recordCommitter,
            )
        }

        // Opt-in trash retention cleanup after persistence: never let a sweep
        // failure fail the sync, and propagate cancellation only after merge.
        if (!stopped) {
            try {
                sweepTrash(
                    rule, profile, client, root, now,
                    shouldStop = { shouldStopAtBoundary() },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Ignore sweep failures.
            }
        }
        currentCoroutineContext().ensureActive()
        return finishRuleRunSummary(
            rule = rule,
            stats = stats,
            stopReason = stopReason,
            unresolvedConflicts = unresolvedConflicts,
            localByPath = localByPath,
            remoteByPath = remoteByPath,
            messages = messages,
        )
    }

    /** Builds the final run summary and appends its user-visible log entry. */
    private suspend fun finishRuleRunSummary(
        rule: FolderRule,
        stats: RuleRunStats,
        stopReason: StopReason?,
        unresolvedConflicts: Collection<String>,
        localByPath: Map<String, LocalFile>,
        remoteByPath: Map<String, Long>,
        messages: List<String>,
    ): RunSummary {
        val summary = RunSummary(
            uploaded = stats.uploaded,
            downloaded = stats.downloaded,
            conflicts = unresolvedConflicts.size,
            deletedExpired = stats.deletedExpired,
            errors = stats.errors,
            quotaBlockedUploads = stats.quotaBlockedUploadCount + stats.quotaBlockedConflictCopyCount,
            paused = stopReason == StopReason.PAUSED,
            cancelled = stopReason == StopReason.CANCELLED,
            messages = messages,
        )
        val outcome = when {
            stats.errors > 0 -> LogOutcome.ERROR
            unresolvedConflicts.isNotEmpty() -> LogOutcome.CONFLICTS
            else -> LogOutcome.SUCCESS
        }
        val conflictDetails = unresolvedConflicts.map { path ->
            ConflictInfo(
                relativePath = path,
                localSize = localByPath[path]?.size ?: -1L,
                remoteSize = remoteByPath[path] ?: -1L,
            )
        }
        val message = buildString {
            when (stopReason) {
                StopReason.PAUSED -> append("Paused at a safe file boundary; completed files were saved. ")
                StopReason.CANCELLED -> append("Cancelled at a safe file boundary; completed files were saved. ")
                null -> Unit
            }
            append("Uploaded ${stats.uploaded}, downloaded ${stats.downloaded}, ")
            append("conflicts ${unresolvedConflicts.size}, expired-deleted ${stats.deletedExpired}, errors ${stats.errors}")
            val shown = messages.take(LOG_MESSAGE_LIMIT)
            shown.forEach { append("\n• $it") }
            if (messages.size > shown.size) append("\n• …and ${messages.size - shown.size} more")
        }
        val title = when (stopReason) {
            StopReason.PAUSED -> "Sync paused: ${rule.name}"
            StopReason.CANCELLED -> "Sync cancelled: ${rule.name}"
            null -> if (outcome == LogOutcome.CONFLICTS) "Needs attention: ${rule.name}" else "Sync: ${rule.name}"
        }
        deps.store.appendLog(
            newLog(
                title = title,
                message = message,
                success = outcome == LogOutcome.SUCCESS,
                outcome = outcome,
                ruleId = rule.id,
                conflicts = conflictDetails,
            ),
        )
        return summary
    }

    private class ExpiryActionState {
        var done = false
        var readyToDelete = false
        var doc: FsNode? = null
        var freshState: AppState? = null
    }

    private class UploadActionState {
        var skip = false
        var done = false
        var local: LocalFile? = null
        var transferStartedMs = 0L
        var retriesBefore = 0L
        var outcome: UploadOutcome? = null
        var uploadRetries = 0
        var journalBegan = false
    }

    private class ReplaceDownloadActionState {
        var skip = false
        var done = false
        var replaceExpectedSize: Long? = null
        var transferStartedMs = 0L
        var retriesBefore = 0L
        var replaceDownloadRetries = 0
        var local: LocalFile? = null
        var currentHash: String? = null
        var strongEtag: String? = null
        var result: DownloadedFile? = null
    }

    private class PlannedDownloadActionState {
        var expectedSize: Long? = null
        var transferStartedMs = 0L
        var retriesBefore = 0L
        var downloadRetries = 0
        var result: DownloadedFile? = null
        var done = false
    }

    private class ReplaceUploadActionState {
        var skip = false
        var aborted = false
        var stopped = false
        var done = false
        var local: LocalFile? = null
        var full = ""
        var etag: String? = null
        var verificationDone = false
        var transferStartedMs = 0L
        var retriesBefore = 0L
        var outcome: UploadOutcome? = null
        var journalBegan = false
        var journalBackupRef: String? = null
    }

    private class DeleteRemoteActionState {
        var aborted = false
        var stopped = false
        var done = false
        var full = ""
        var strongEtag: String? = null
        var verificationDone = false
        var transferStartedMs = 0L
        var retriesBefore = 0L
        var journalBegan = false
        var journalBackupRef: String? = null
    }

    private class DeleteLocalActionState {
        var aborted = false
        var skip = false
        var done = false
        var local: LocalFile? = null
        var parent: FsNode? = null
        var transferStartedMs = 0L
        var journalBegan = false
        var journalBackupRef: String? = null
    }

    private class ConflictActionState {
        var skip = false
        var aborted = false
        var deferred = false
        var copyCommitted = false
        var restoreCommitted = false
        var plannedConflict = false
        var local: LocalFile? = null
        var conflictLocalHash: String? = null
        var copyRel = ""
        var dirPart = ""
        var copyNode: FsNode? = null
        var parent: FsNode? = null
        var copyStartedMs = 0L
        var copyRetriesBefore = 0L
        var copyLocal: LocalFile? = null
        var outcome: UploadOutcome? = null
        var copyUploadRetries = 0
        var restoreStartedMs = 0L
        var restoreRetriesBefore = 0L
        var restoreDownloadRetries = 0
        var restoreResult: DownloadedFile? = null
    }

    /**
     * ARCH-03 B2 sequential job-stage upload phase (canonical
     * [JobKind.UPLOAD] stages: PREFLIGHT -> UPLOAD -> VERIFY_UPLOAD -> COMMIT).
     * Mirrors the previous inline loop exactly: PREFLIGHT validates quota/local
     * presence; UPLOAD starts progress and runs uploadFile (which verifies
     * remote size/checksum/DAV-09 content before returning); VERIFY_UPLOAD is
     * a canonical no-op stub (verification already completed inside
     * uploadFile's non-stoppable atomic span); COMMIT appends the verified
     * record/hash-cache/quota/stats/progress updates. Per-file failures are
     * recorded in the same place/order as before and continue; cancellation
     * propagates at the scheduler boundary without persisting a record.
     */
    private suspend fun processPlannedUploads(
        paths: List<String>,
        rule: FolderRule,
        profile: ServerProfile,
        client: RemoteApi,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
        state: RuleRunState,
        localByPath: Map<String, LocalFile>,
        recordByPath: Map<String, SyncedFileRecord>,
        quotaBlockedPaths: Set<String>,
        listing: RemoteListing,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        hashCache: HashCacheSession,
        stats: RuleRunStats,
        collector: TransferDiagnosticsCollector,
        verifyRemoteContent: Boolean,
        now: Long,
        quotaBudget: QuotaBudget,
    ) {
        val phase = UploadPhase(
            rule, profile, client, executor, control, hooks, state,
            localByPath, recordByPath, quotaBlockedPaths, listing, passphrase,
            fileNameKey, folderNameKey, hashCache, stats, collector,
            verifyRemoteContent, now, quotaBudget,
        )
        phase.run(paths)
    }

    private inner class UploadPhase(
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val client: RemoteApi,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
        private val state: RuleRunState,
        private val localByPath: Map<String, LocalFile>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val quotaBlockedPaths: Set<String>,
        private val listing: RemoteListing,
        private val passphrase: String,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val hashCache: HashCacheSession,
        private val stats: RuleRunStats,
        private val collector: TransferDiagnosticsCollector,
        private val verifyRemoteContent: Boolean,
        private val now: Long,
        private val quotaBudget: QuotaBudget,
    ) {
        private val states = ConcurrentHashMap<Int, UploadActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.UPLOAD,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { UploadActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.UPLOAD -> upload(path, s)
                StageKind.VERIFY_UPLOAD -> Unit
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: UploadActionState) {
            currentCoroutineContext().ensureActive()
            if (path in quotaBlockedPaths) {
                s.skip = true
                return
            }
            val local = localByPath[path]
            if (local == null) {
                s.skip = true
                return
            }
            s.local = local
        }

        private suspend fun upload(path: String, s: UploadActionState) {
            if (s.skip || s.done) return
            val local = s.local ?: return
            progress?.startFile(SyncPhase.UPLOADING, local.relativePath, local.size.takeIf { it >= 0L })
            s.transferStartedMs = deps.monotonicClockMs()
            s.retriesBefore = client.requestRetryCount()
            val journal = activeJournalRecorder
            try {
                if (journal != null && !s.journalBegan) {
                    if (!journal.beginIntent(
                            action = JournalAction.UPLOAD,
                            relativePath = path,
                            snapshot = journalSnapshot(local = local, record = recordByPath[path]),
                            stage = JournalStage.IN_FLIGHT,
                        )
                    ) {
                        handleFailure(path, s, IOException(JOURNAL_UNAVAILABLE_ERROR))
                        return
                    }
                    s.journalBegan = true
                }
                val outcome = uploadFile(
                    client, rule, local, passphrase, fileNameKey, folderNameKey,
                    listing, state.remoteDirCache, state.ensuredDirs,
                    disableDepth0Stat = profile.disableDepth0Stat,
                    onProgress = { progress?.updateCurrentFileBytes(it) },
                    verifyRemoteContent = verifyRemoteContent,
                )
                s.uploadRetries = transferRetriesSince(client, s.retriesBefore)
                if (journal != null && s.journalBegan) {
                    journal.afterSideEffect(JournalAction.UPLOAD, path)
                    if (!journal.recordOutcome(
                            action = JournalAction.UPLOAD,
                            relativePath = path,
                            outcome = uploadJournalOutcome(outcome),
                            stage = JournalStage.VERIFIED_DONE,
                        )
                    ) {
                        // The PUT side effect was verified even though the
                        // outcome write failed: account quota and verified
                        // local hash cache, but keep record/baseline protected
                        // and leave the durable intent untouched.
                        quotaBudget.spend(outcome.remoteSize)
                        hashCache.recordKnown(
                            path, outcome.localSize, outcome.localModified, outcome.localHash,
                        )
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
                s.outcome = outcome
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun commit(path: String, s: UploadActionState) {
            if (s.skip || s.done) return
            val outcome = s.outcome ?: return
            val local = s.local ?: return
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.UPLOAD,
                        localBytes = local.size,
                        wireBytes = outcome.remoteSize,
                        startedMs = s.transferStartedMs,
                        retries = s.uploadRetries,
                        checksumVerified = outcome.checksumVerified,
                        ambiguousRecovery = outcome.ambiguousRecovery,
                    ),
                )
                state.newRecords += SyncedFileRecord(
                    localUri = local.node.uri,
                    ruleId = rule.id,
                    relativePath = path,
                    syncedAtEpochMs = now,
                    direction = "UPLOAD",
                    localSize = outcome.localSize,
                    localModified = outcome.localModified,
                    remoteSize = outcome.remoteSize,
                    tombstone = false,
                    remoteModified = outcome.remoteModified ?: 0L,
                    remoteEtag = outcome.remoteEtag,
                    localHash = outcome.localHash,
                )
                if (outcome.paddingSkipped) {
                    state.messages += "${rule.name}: size padding skipped for $path " +
                        "(unknown or too large size); uploaded unpadded"
                }
                hashCache.recordKnown(path, outcome.localSize, outcome.localModified, outcome.localHash)
                quotaBudget.spend(outcome.remoteSize)
                stats.incUploaded()
                progress?.completeFile(local.size.takeIf { it >= 0L } ?: outcome.localSize)
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: UploadActionState, e: Exception) {
            progress?.failFile()
            stats.incErrors()
            state.protectedPaths += path
            activeJournalRecorder?.let { recorder ->
                if (s.journalBegan) {
                    recordJournalFailure(
                        recorder = recorder,
                        action = JournalAction.UPLOAD,
                        relativePath = path,
                        local = s.local,
                        record = recordByPath[path],
                        error = e,
                        ambiguous = e !is UploadIntegrityException && isAmbiguousUploadFailure(e),
                    )
                }
            }
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.UPLOAD,
                    localBytes = s.local?.size ?: -1L,
                    wireBytes = if (e is UploadIntegrityException) e.remoteSize ?: -1L else -1L,
                    startedMs = s.transferStartedMs,
                    retries = transferRetriesSince(client, s.retriesBefore),
                    error = e,
                ),
            )
            if (e is UploadIntegrityException) {
                quotaBudget.spend(e.remoteSize)
                integrityMarkerRecord(
                    rule, path, s.local, recordByPath[path], e.remoteSize, now,
                )?.let { state.newRecords += it }
                state.messages += "${rule.name}: upload integrity marker saved for $path; " +
                    "resolve the conflict before it can be treated as synced"
            }
            state.messages += "${rule.name}: upload $path failed: ${e.message}"
            s.done = true
        }
    }

    /**
     * Executes deletion propagation loops (remote then local). Extracted from
     * [runRuleInternal] to keep that method's bytecode bounded; behavior is
     * identical to the previous inline loops, with the SYNC-02 pre-deletion
     * remote/local baseline verification when enabled.
     */
    private suspend fun processDeletePropagation(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        root: FsNode,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        listing: RemoteListing,
        remoteDirCache: MutableMap<String, String>,
        ensuredDirs: MutableSet<String>,
        deleteRemotes: List<String>,
        deleteLocals: List<String>,
        remoteByPath: Map<String, Long>,
        remoteModifiedByPath: Map<String, Long>,
        remoteEtagByPath: Map<String, String?>,
        recordEtagByPath: Map<String, String?>,
        remotePathEntry: Map<String, RemoteEntry>,
        recordByPath: Map<String, SyncedFileRecord>,
        localByPath: Map<String, LocalFile>,
        migratedLocalHashes: Map<String, String>,
        hashCache: HashCacheSession,
        progress: TransferProgressTracker?,
        stats: RuleRunStats,
        protectedPaths: MutableSet<String>,
        removedRelativePaths: MutableSet<String>,
        collector: TransferDiagnosticsCollector,
        messages: MutableList<String>,
        now: Long,
        verifyRemoteContent: Boolean,
        shouldStopAtBoundary: () -> Boolean,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
    ) {
        DeleteRemotePhase(
            client, rule, profile, passphrase, fileNameKey, folderNameKey,
            listing, remoteDirCache, ensuredDirs, remoteByPath,
            remoteModifiedByPath, remoteEtagByPath, recordEtagByPath,
            remotePathEntry, recordByPath, stats, protectedPaths,
            removedRelativePaths, collector, messages, now,
            verifyRemoteContent, shouldStopAtBoundary, executor, control, hooks,
        ).run(deleteRemotes)
        shouldStopAtBoundary()
        DeleteLocalPhase(
            root, rule, localByPath, recordByPath, migratedLocalHashes,
            hashCache, stats, protectedPaths, removedRelativePaths, collector,
            messages, now, verifyRemoteContent, executor, control, hooks,
        ).run(deleteLocals)
        shouldStopAtBoundary()
    }

    /**
     * ARCH-03 B2 sequential job-stage remote-delete propagation (canonical
     * [JobKind.DELETE_REMOTE] stages: PREFLIGHT -> VERIFY_BASELINE ->
     * TRASH_REMOTE -> COMMIT). Baseline/root safety and optional SYNC-02
     * content verification remain in PREFLIGHT; no-strong-ETag unchanged
     * verification is VERIFY_BASELINE; remote trash MOVE is TRASH_REMOTE;
     * COMMIT records only after the verified trash move succeeded.
     */
    private inner class DeleteRemotePhase(
        private val client: RemoteApi,
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val passphrase: String,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val listing: RemoteListing,
        private val remoteDirCache: MutableMap<String, String>,
        private val ensuredDirs: MutableSet<String>,
        private val remoteByPath: Map<String, Long>,
        private val remoteModifiedByPath: Map<String, Long>,
        private val remoteEtagByPath: Map<String, String?>,
        private val recordEtagByPath: Map<String, String?>,
        private val remotePathEntry: Map<String, RemoteEntry>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val stats: RuleRunStats,
        private val protectedPaths: MutableSet<String>,
        private val removedRelativePaths: MutableSet<String>,
        private val collector: TransferDiagnosticsCollector,
        private val messages: MutableList<String>,
        private val now: Long,
        private val verifyRemoteContent: Boolean,
        private val shouldStopAtBoundary: () -> Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
    ) {
        private val states = ConcurrentHashMap<Int, DeleteRemoteActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.DELETE_REMOTE,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { DeleteRemoteActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.VERIFY_BASELINE -> verifyBaseline(path, s)
                StageKind.TRASH_REMOTE -> trash(path, s)
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: DeleteRemoteActionState) {
            currentCoroutineContext().ensureActive()
            progress?.startFile(SyncPhase.DELETING, path, 0L)
            s.transferStartedMs = deps.monotonicClockMs()
            s.retriesBefore = client.requestRetryCount()
            s.verificationDone = !verifyRemoteContent
            try {
                if (recordByPath[path] == null) {
                    throw IOException("refusing to delete remote path with no baseline record (untracked)")
                }
                SafetyPaths.validateRelativePath(path)
                    ?.let { throw IOException("unsafe remote deletion target blocked (${it.name})") }
                val rel = remotePathFor(
                    rule, listing, path, fileNameKey, folderNameKey, remoteDirCache,
                )
                val full = WebDavPaths.joinRelativePath(
                    WebDavPaths.normalizeRemotePath(rule.remotePath), rel,
                )
                SafetyPaths.validateRemoteTarget(WebDavPaths.normalizeRemotePath(rule.remotePath), full)
                    ?.let { throw IOException("unsafe remote deletion target blocked (${it.name})") }
                s.full = full
                if (verifyRemoteContent) {
                    verifyRemoteBeforeRemoteMutation(
                        client, rule, passphrase, path, full,
                        remotePathEntry[path], recordByPath[path],
                        "delete remote",
                    )
                    s.verificationDone = true
                    s.retriesBefore = client.requestRetryCount()
                    if (shouldStopAtBoundary()) {
                        progress?.abandonFile()
                        s.stopped = true
                        return
                    }
                }
                val etagCandidate = remoteEtagByPath[path] ?: recordEtagByPath[path]
                s.strongEtag = strongEtagOrNull(etagCandidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun verifyBaseline(path: String, s: DeleteRemoteActionState) {
            if (s.aborted || s.stopped || s.done) return
            if (s.strongEtag != null) return
            try {
                val check = verifyRemoteUnchangedBeforeMutation(
                    client, s.full,
                    expectedSize = remoteByPath[path],
                    expectedModifiedMs = remoteModifiedByPath[path] ?: 0L,
                    expectedEtag = remoteEtagByPath[path],
                    action = "delete remote",
                    disableDepth0Stat = profile.disableDepth0Stat,
                )
                enforceRemoteUnchangedBeforeMutation(
                    check, rule, s.full, "delete remote", messages, profile,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun trash(path: String, s: DeleteRemoteActionState) {
            if (s.aborted || s.stopped || s.done) return
            val journal = activeJournalRecorder
            val record = recordByPath[path]
            var prepared: RemoteTrashTarget? = null
            try {
                if (journal != null && !s.journalBegan) {
                    // Precompute the exact trash destination so the durable
                    // intent carries backupRef before the MOVE side effect.
                    val target = prepareRemoteTrashTarget(
                        client, rule, s.full, path.substringAfterLast('/'),
                        fileNameKey, now,
                    )
                    prepared = target
                    if (!journal.beginIntent(
                            action = JournalAction.DELETE_REMOTE,
                            relativePath = path,
                            snapshot = journalSnapshot(
                                local = null,
                                record = record,
                                remoteSize = remoteByPath[path],
                                remoteEtag = remoteEtagByPath[path] ?: recordEtagByPath[path],
                                remoteModified = remoteModifiedByPath[path],
                                backupRef = target.destination,
                            ),
                            stage = JournalStage.IN_FLIGHT,
                        )
                    ) {
                        releaseRemoteTrashTarget(target)
                        prepared = null
                        handleFailure(path, s, IOException(JOURNAL_UNAVAILABLE_ERROR))
                        return
                    }
                    s.journalBegan = true
                    s.journalBackupRef = target.destination
                }
                val backup = moveRemoteToTrash(
                    client, rule, s.full, path.substringAfterLast('/'),
                    fileNameKey, s.strongEtag, ensuredDirs, now,
                    preparedTarget = prepared,
                )
                if (journal != null && s.journalBegan) {
                    if (s.journalBackupRef == null) s.journalBackupRef = backup
                    journal.afterSideEffect(JournalAction.DELETE_REMOTE, path)
                    if (!journal.recordOutcome(
                            action = JournalAction.DELETE_REMOTE,
                            relativePath = path,
                            outcome = deleteJournalOutcome(
                                relativePath = path,
                                record = record,
                                remoteSize = remoteByPath[path],
                                remoteModified = remoteModifiedByPath[path],
                                remoteEtag = remoteEtagByPath[path] ?: recordEtagByPath[path],
                            ),
                            stage = JournalStage.VERIFIED_DONE,
                            backupRef = s.journalBackupRef,
                        )
                    ) {
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            } finally {
                prepared?.let { releaseRemoteTrashTarget(it) }
            }
        }

        private suspend fun commit(path: String, s: DeleteRemoteActionState) {
            if (s.aborted || s.stopped || s.done) return
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.DELETE,
                        localBytes = 0L,
                        wireBytes = 0L,
                        startedMs = s.transferStartedMs,
                        retries = transferRetriesSince(client, s.retriesBefore),
                    ),
                )
                removedRelativePaths += path
                messages += "${rule.name}: local deletion propagated to server $path"
                progress?.completeFile(0L)
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: DeleteRemoteActionState, e: Exception) {
            progress?.failFile()
            stats.incErrors()
            protectedPaths += path
            activeJournalRecorder?.let { recorder ->
                if (s.journalBegan) {
                    val notMoved = e is RemoteTrashMoveFailure && !e.moved
                    recordJournalFailure(
                        recorder = recorder,
                        action = JournalAction.DELETE_REMOTE,
                        relativePath = path,
                        local = null,
                        record = recordByPath[path],
                        error = e,
                        backupRef = if (notMoved) null else s.journalBackupRef,
                        clearBackupRef = notMoved,
                    )
                }
            }
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.DELETE,
                    localBytes = 0L,
                    wireBytes = 0L,
                    startedMs = s.transferStartedMs,
                    retries = if (s.verificationDone) {
                        transferRetriesSince(client, s.retriesBefore)
                    } else {
                        0
                    },
                    error = e,
                ),
            )
            messages += "${rule.name}: delete remote $path failed: ${e.message}"
            s.aborted = true
        }
    }

    /**
     * ARCH-03 B2 sequential job-stage local-delete propagation (canonical
     * [JobKind.DELETE_LOCAL] stages: PREFLIGHT -> VERIFY_BASELINE ->
     * TRASH_LOCAL -> COMMIT). PREFLIGHT performs baseline/hash/safety checks
     * and starts progress; VERIFY_BASELINE is a canonical no-op stub (all
     * baseline checks ran in PREFLIGHT); TRASH_LOCAL runs the local trash MOVE
     * (rename-first with verified copy fallback); COMMIT records success only
     * after the verified move.
     */
    private inner class DeleteLocalPhase(
        private val root: FsNode,
        private val rule: FolderRule,
        private val localByPath: Map<String, LocalFile>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val migratedLocalHashes: Map<String, String>,
        private val hashCache: HashCacheSession,
        private val stats: RuleRunStats,
        private val protectedPaths: MutableSet<String>,
        private val removedRelativePaths: MutableSet<String>,
        private val collector: TransferDiagnosticsCollector,
        private val messages: MutableList<String>,
        private val now: Long,
        private val verifyRemoteContent: Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
    ) {
        private val states = ConcurrentHashMap<Int, DeleteLocalActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.DELETE_LOCAL,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { DeleteLocalActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.TRASH_LOCAL -> trash(path, s)
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: DeleteLocalActionState) {
            currentCoroutineContext().ensureActive()
            progress?.startFile(SyncPhase.DELETING, path, 0L)
            s.transferStartedMs = deps.monotonicClockMs()
            try {
                val local = localByPath[path]
                if (local == null) {
                    progress?.completeFile(0L)
                    s.skip = true
                    return
                }
                hashCache.invalidate(path)
                val record = recordByPath[path]
                    ?: throw IOException("refusing to delete local path with no baseline record (untracked)")
                val effectiveBaselineHash = record.localHash ?: migratedLocalHashes[path]
                if (verifyRemoteContent) {
                    when (checkLocalBaselineHash(local.node, record.localHash)) {
                        LocalBaselineCheck.Match -> Unit
                        else -> throw IOException(
                            "remote content verification failed for $path " +
                                "(delete local): local baseline hash missing, unreadable or mismatched; " +
                                "kept local and record unchanged",
                        )
                    }
                } else if (effectiveBaselineHash != null) {
                    val currentHash = hashNode(local.node)
                    if (currentHash == null || currentHash != effectiveBaselineHash) {
                        progress?.completeFile(0L)
                        removedRelativePaths += path
                        protectedPaths += path
                        messages += "${rule.name}: local file content changed since sync; " +
                            "kept local and skipped deletion propagation: $path"
                        s.skip = true
                        return
                    }
                }
                val parent = local.parent ?: findLocalParent(root, path)
                    ?: throw IOException("local folder is missing")
                s.local = local
                s.parent = parent
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun trash(path: String, s: DeleteLocalActionState) {
            if (s.aborted || s.skip || s.done) return
            val local = s.local ?: return
            val parent = s.parent ?: return
            val journal = activeJournalRecorder
            val record = recordByPath[path]
            var preparedName: String? = null
            try {
                if (journal != null && !s.journalBegan) {
                    // Precompute the exact local trash sibling name so the
                    // durable intent carries backupRef before the rename/copy.
                    val name = prepareLocalTrashName(parent, path.substringAfterLast('/'), now)
                    preparedName = name
                    if (!journal.beginIntent(
                            action = JournalAction.DELETE_LOCAL,
                            relativePath = path,
                            snapshot = journalSnapshot(
                                local = local,
                                record = record,
                                backupRef = name,
                            ),
                            stage = JournalStage.IN_FLIGHT,
                        )
                    ) {
                        releaseLocalTrashReservation(parent.uri, name)
                        preparedName = null
                        handleFailure(path, s, IOException(JOURNAL_UNAVAILABLE_ERROR))
                        return
                    }
                    s.journalBegan = true
                    s.journalBackupRef = name
                }
                val trashNode = moveLocalToTrash(
                    parent, local.node, path.substringAfterLast('/'), now,
                    root = root,
                    preparedName = preparedName,
                )
                if (journal != null && s.journalBegan) {
                    if (s.journalBackupRef == null) s.journalBackupRef = trashNode.name
                    journal.afterSideEffect(JournalAction.DELETE_LOCAL, path)
                    if (!journal.recordOutcome(
                            action = JournalAction.DELETE_LOCAL,
                            relativePath = path,
                            outcome = deleteJournalOutcome(
                                relativePath = path,
                                record = record,
                                localSize = local.size,
                                localModified = local.lastModified,
                                localHash = record?.localHash,
                            ),
                            stage = JournalStage.VERIFIED_DONE,
                            backupRef = s.journalBackupRef,
                        )
                    ) {
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            } finally {
                preparedName?.let { releaseLocalTrashReservation(parent.uri, it) }
            }
        }

        private suspend fun commit(path: String, s: DeleteLocalActionState) {
            if (s.aborted || s.skip || s.done) return
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.DELETE,
                        localBytes = 0L,
                        wireBytes = 0L,
                        startedMs = s.transferStartedMs,
                        retries = 0,
                    ),
                )
                removedRelativePaths += path
                messages += "${rule.name}: remote deletion propagated to phone $path"
                progress?.completeFile(0L)
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: DeleteLocalActionState, e: Exception) {
            progress?.failFile()
            stats.incErrors()
            protectedPaths += path
            activeJournalRecorder?.let { recorder ->
                if (s.journalBegan) {
                    val trashFailure = e as? LocalTrashMoveFailure
                    val actualRef = trashFailure?.actualTrashRef
                    recordJournalFailure(
                        recorder = recorder,
                        action = JournalAction.DELETE_LOCAL,
                        relativePath = path,
                        local = s.local,
                        record = recordByPath[path],
                        error = e,
                        backupRef = actualRef ?: s.journalBackupRef,
                        ambiguous = actualRef != null,
                        clearBackupRef = trashFailure != null && actualRef == null,
                    )
                }
            }
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.DELETE,
                    localBytes = 0L,
                    wireBytes = 0L,
                    startedMs = s.transferStartedMs,
                    retries = 0,
                    error = e,
                ),
            )
            messages += "${rule.name}: delete local $path failed: ${e.message}"
            s.aborted = true
        }
    }

    /**
     * ARCH-03 B2 sequential job-stage replace-download phase (canonical
     * [JobKind.REPLACE_DOWNLOAD] stages: PREFLIGHT -> DOWNLOAD ->
     * VERIFY_DOWNLOAD -> BACKUP_LOCAL -> PROMOTE_LOCAL -> COMMIT). PREFLIGHT
     * starts progress and runs the pre-GET local baseline/hash guard (including
     * the late conflict downgrade which completes as a zero-byte progress item
     * and protects the path). DOWNLOAD, VERIFY_DOWNLOAD and BACKUP_LOCAL are
     * canonical no-op stubs: the existing atomic downloadFile (temp download +
     * verify + local trash backup + promote) executes inside the non-stoppable
     * PROMOTE_LOCAL stage so a pause/cancel can never stop between mutation and
     * record commit; COMMIT appends the verified record after success.
     */
    private suspend fun processReplaceDownloads(
        paths: List<String>,
        rule: FolderRule,
        profile: ServerProfile,
        client: RemoteApi,
        root: FsNode,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
        listing: RemoteListing,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        remoteByPath: Map<String, Long>,
        remoteModifiedByPath: Map<String, Long>,
        remoteEtagByPath: Map<String, String?>,
        recordByPath: Map<String, SyncedFileRecord>,
        localByPath: Map<String, LocalFile>,
        migratedLocalHashes: Map<String, String>,
        hashCache: HashCacheSession,
        state: RuleRunState,
        stats: RuleRunStats,
        collector: TransferDiagnosticsCollector,
        verifyRemoteContent: Boolean,
    ) {
        ReplaceDownloadPhase(
            rule, profile, client, root, executor, control, hooks, listing,
            passphrase, fileNameKey, folderNameKey, remoteByPath,
            remoteModifiedByPath, remoteEtagByPath, recordByPath, localByPath,
            migratedLocalHashes, hashCache, state, stats, collector,
            verifyRemoteContent,
        ).run(paths)
    }

    private inner class ReplaceDownloadPhase(
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val client: RemoteApi,
        private val root: FsNode,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
        private val listing: RemoteListing,
        private val passphrase: String,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val remoteByPath: Map<String, Long>,
        private val remoteModifiedByPath: Map<String, Long>,
        private val remoteEtagByPath: Map<String, String?>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val localByPath: Map<String, LocalFile>,
        private val migratedLocalHashes: Map<String, String>,
        private val hashCache: HashCacheSession,
        private val state: RuleRunState,
        private val stats: RuleRunStats,
        private val collector: TransferDiagnosticsCollector,
        private val verifyRemoteContent: Boolean,
    ) {
        private val states = ConcurrentHashMap<Int, ReplaceDownloadActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.REPLACE_DOWNLOAD,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { ReplaceDownloadActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.PROMOTE_LOCAL -> download(path, s)
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: ReplaceDownloadActionState) {
            currentCoroutineContext().ensureActive()
            s.replaceExpectedSize = remoteByPath[path]
            progress?.startFile(
                SyncPhase.DOWNLOADING, path, s.replaceExpectedSize?.takeIf { it >= 0L },
            )
            s.transferStartedMs = deps.monotonicClockMs()
            s.retriesBefore = client.requestRetryCount()
            try {
                val local = localByPath[path] ?: throw IOException("local file disappeared")
                hashCache.invalidate(path)
                val existingRecord = recordByPath[path]
                val currentHash = hashNode(local.node)
                if (verifyRemoteContent) {
                    val baselineHash = normalizedSha256(existingRecord?.localHash)
                    val baselineMatches = baselineHash != null && currentHash != null &&
                        constantTimeHexEquals(baselineHash, currentHash)
                    if (!baselineMatches) {
                        progress?.completeFile(0L)
                        state.protectedPaths += path
                        state.lateConflicts += path
                        state.messages += "${rule.name}: remote content verification failed for $path " +
                            "(replace download): local baseline hash missing, unreadable or mismatched — kept both sides"
                        s.skip = true
                        return
                    }
                } else {
                    val effectiveBaselineHash = existingRecord?.localHash ?: migratedLocalHashes[path]
                    if (effectiveBaselineHash != null &&
                        (currentHash == null || currentHash != effectiveBaselineHash)
                    ) {
                        progress?.completeFile(0L)
                        state.protectedPaths += path
                        state.lateConflicts += path
                        state.messages += "${rule.name}: local file $path changed since sync"
                        s.skip = true
                        return
                    }
                }
                s.local = local
                s.currentHash = currentHash
                s.strongEtag = strongEtagOrNull(remoteEtagByPath[path])
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun download(path: String, s: ReplaceDownloadActionState) {
            if (s.skip || s.done) return
            val local = s.local ?: return
            try {
                s.result = downloadFile(
                    client, rule, profile, root, path, passphrase,
                    fileNameKey = fileNameKey,
                    folderNameKey = folderNameKey,
                    listing = listing,
                    expectedRemoteSize = remoteByPath[path],
                    dirCache = state.dirCache,
                    remoteDirCache = state.remoteDirCache,
                    replaceExisting = true,
                    ifMatchEtag = s.strongEtag,
                    resumeEtag = s.strongEtag,
                    expectedLocalSize = local.size,
                    expectedLocalModified = local.lastModified,
                    expectedLocalHash = s.currentHash,
                    messages = state.messages,
                    allowWeakServerEtags = rule.allowWeakServerEtags || profile.allowWeakServerEtags,
                    onProgress = { progress?.updateCurrentFileBytes(it) },
                    verifyRemoteContent = verifyRemoteContent,
                    onRetry = { s.replaceDownloadRetries++ },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun commit(path: String, s: ReplaceDownloadActionState) {
            if (s.skip || s.done) return
            val result = s.result ?: return
            val replaceExpectedSize = s.replaceExpectedSize
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.DOWNLOAD,
                        localBytes = result.localSize,
                        wireBytes = result.wireBytes,
                        startedMs = s.transferStartedMs,
                        retries = transferRetriesSince(client, s.retriesBefore) +
                            s.replaceDownloadRetries,
                        checksumVerified = result.checksumVerified,
                        resumeUsed = result.resumeUsed,
                    ),
                )
                state.newRecords += SyncedFileRecord(
                    localUri = result.uri,
                    ruleId = rule.id,
                    relativePath = path,
                    syncedAtEpochMs = deps.clock.now(),
                    direction = "DOWNLOAD",
                    localSize = result.localSize,
                    localModified = result.localModified,
                    remoteSize = remoteByPath[path]?.takeIf { it >= 0L } ?: result.remoteSize,
                    tombstone = false,
                    remoteModified = remoteModifiedByPath[path] ?: 0L,
                    remoteEtag = remoteEtagByPath[path],
                    localHash = result.localHash,
                )
                hashCache.recordKnown(path, result.localSize, result.localModified, result.localHash)
                stats.incDownloaded()
                progress?.completeFile(replaceExpectedSize?.takeIf { it >= 0L } ?: result.remoteSize)
                state.messages += "${rule.name}: remote edit propagated to phone $path"
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: ReplaceDownloadActionState, e: Exception) {
            progress?.failFile()
            stats.incErrors()
            state.protectedPaths += path
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.DOWNLOAD,
                    localBytes = localByPath[path]?.size ?: -1L,
                    wireBytes = s.replaceExpectedSize?.takeIf { it >= 0L } ?: -1L,
                    startedMs = s.transferStartedMs,
                    retries = transferRetriesSince(client, s.retriesBefore) +
                        s.replaceDownloadRetries,
                    error = e,
                ),
            )
            state.messages += "${rule.name}: propagate download $path failed: ${e.message}"
            s.done = true
        }
    }

    /**
     * Executes replace-upload propagation. Extracted from [runRuleInternal]
     * to keep that method's bytecode bounded; behavior is unchanged apart from
     * the SYNC-02 remote-baseline verification when enabled.
     */
    private suspend fun processReplaceUploads(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        listing: RemoteListing,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        remoteDirCache: MutableMap<String, String>,
        ensuredDirs: MutableSet<String>,
        replaceUploads: List<String>,
        quotaBlockedPaths: Set<String>,
        localByPath: Map<String, LocalFile>,
        remoteByPath: Map<String, Long>,
        remoteModifiedByPath: Map<String, Long>,
        remoteEtagByPath: Map<String, String?>,
        recordEtagByPath: Map<String, String?>,
        remotePathEntry: Map<String, RemoteEntry>,
        recordByPath: Map<String, SyncedFileRecord>,
        passphrase: String,
        now: Long,
        progress: TransferProgressTracker?,
        stats: RuleRunStats,
        protectedPaths: MutableSet<String>,
        newRecords: MutableList<SyncedFileRecord>,
        hashCache: HashCacheSession,
        collector: TransferDiagnosticsCollector,
        messages: MutableList<String>,
        spendQuota: (Long?) -> Unit,
        verifyRemoteContent: Boolean,
        shouldStopAtBoundary: () -> Boolean,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
    ) {
        ReplaceUploadPhase(
            client, rule, profile, listing, fileNameKey, folderNameKey,
            remoteDirCache, ensuredDirs, quotaBlockedPaths, localByPath,
            remoteByPath, remoteModifiedByPath, remoteEtagByPath,
            recordEtagByPath, remotePathEntry, recordByPath, passphrase, now,
            stats, protectedPaths, newRecords, hashCache, collector, messages,
            spendQuota, verifyRemoteContent, shouldStopAtBoundary, executor,
            control, hooks,
        ).run(replaceUploads)
    }

    /**
     * ARCH-03 B2 sequential job-stage replace-upload phase (canonical
     * [JobKind.REPLACE_UPLOAD] stages: PREFLIGHT -> TRASH_REMOTE -> UPLOAD ->
     * VERIFY_UPLOAD -> COMMIT). Pre-mutation verification/stop handling stays
     * in PREFLIGHT and starts progress; the no-strong-ETag safe fallback
     * (remote unchanged check + trash MOVE) is TRASH_REMOTE; uploadFile runs
     * in the non-stoppable UPLOAD stage directly after TRASH_REMOTE so
     * pause/cancel can never split the safety-critical trash+PUT span;
     * VERIFY_UPLOAD is a canonical no-op stub (uploadFile verifies before
     * returning); COMMIT records only after verified upload success. Failures
     * use the exact previous diagnostics/retry/quota/integrity-marker
     * bookkeeping and continue.
     */
    private inner class ReplaceUploadPhase(
        private val client: RemoteApi,
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val listing: RemoteListing,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val remoteDirCache: MutableMap<String, String>,
        private val ensuredDirs: MutableSet<String>,
        private val quotaBlockedPaths: Set<String>,
        private val localByPath: Map<String, LocalFile>,
        private val remoteByPath: Map<String, Long>,
        private val remoteModifiedByPath: Map<String, Long>,
        private val remoteEtagByPath: Map<String, String?>,
        private val recordEtagByPath: Map<String, String?>,
        private val remotePathEntry: Map<String, RemoteEntry>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val passphrase: String,
        private val now: Long,
        private val stats: RuleRunStats,
        private val protectedPaths: MutableSet<String>,
        private val newRecords: MutableList<SyncedFileRecord>,
        private val hashCache: HashCacheSession,
        private val collector: TransferDiagnosticsCollector,
        private val messages: MutableList<String>,
        private val spendQuota: (Long?) -> Unit,
        private val verifyRemoteContent: Boolean,
        private val shouldStopAtBoundary: () -> Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
    ) {
        private val states = ConcurrentHashMap<Int, ReplaceUploadActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.REPLACE_UPLOAD,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { ReplaceUploadActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.TRASH_REMOTE -> trash(path, s)
                StageKind.UPLOAD -> upload(path, s)
                StageKind.VERIFY_UPLOAD -> Unit
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: ReplaceUploadActionState) {
            currentCoroutineContext().ensureActive()
            if (path in quotaBlockedPaths) {
                s.skip = true
                return
            }
            val replaceLocal = localByPath[path]
            progress?.startFile(
                SyncPhase.UPLOADING, path, replaceLocal?.size?.takeIf { it >= 0L },
            )
            s.transferStartedMs = deps.monotonicClockMs()
            s.retriesBefore = client.requestRetryCount()
            s.verificationDone = !verifyRemoteContent
            try {
                val local = replaceLocal ?: throw IOException("local file disappeared")
                val rel = remotePathFor(
                    rule, listing, path, fileNameKey, folderNameKey, remoteDirCache,
                )
                val full = WebDavPaths.joinRelativePath(
                    WebDavPaths.normalizeRemotePath(rule.remotePath), rel,
                )
                SafetyPaths.validateRemoteTarget(WebDavPaths.normalizeRemotePath(rule.remotePath), full)
                    ?.let { throw IOException("unsafe remote replacement target blocked (${it.name})") }
                s.local = local
                s.full = full
                if (verifyRemoteContent) {
                    verifyRemoteBeforeRemoteMutation(
                        client, rule, passphrase, path, full,
                        remotePathEntry[path], recordByPath[path],
                        "replace upload",
                    )
                    s.verificationDone = true
                    s.retriesBefore = client.requestRetryCount()
                    if (shouldStopAtBoundary()) {
                        progress?.abandonFile()
                        s.stopped = true
                        return
                    }
                }
                s.etag = strongEtagOrNull(remoteEtagByPath[path] ?: recordEtagByPath[path])
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun trash(path: String, s: ReplaceUploadActionState) {
            if (s.skip || s.stopped || s.aborted || s.done) return
            if (s.etag != null) return
            val full = s.full
            val journal = activeJournalRecorder
            val local = s.local ?: localByPath[path]
            var prepared: RemoteTrashTarget? = null
            try {
                if (journal != null && !s.journalBegan) {
                    val target = prepareRemoteTrashTarget(
                        client, rule, full, path.substringAfterLast('/'),
                        fileNameKey, now,
                    )
                    prepared = target
                    val currentLocalHash = if (local != null) {
                        hashCache.cachedOrHash(local)
                    } else {
                        null
                    }
                    if (!journal.beginIntent(
                            action = JournalAction.REPLACE_UPLOAD,
                            relativePath = path,
                            snapshot = journalSnapshot(
                                local = local,
                                record = recordByPath[path],
                                remoteSize = remoteByPath[path],
                                remoteEtag = remoteEtagByPath[path] ?: recordEtagByPath[path],
                                remoteModified = remoteModifiedByPath[path],
                                backupRef = target.destination,
                                localHash = currentLocalHash,
                                useRecordLocalHash = false,
                            ),
                            stage = JournalStage.REMOTE_TRASH_INTENT,
                        )
                    ) {
                        releaseRemoteTrashTarget(target)
                        prepared = null
                        handleFailure(path, s, IOException(JOURNAL_UNAVAILABLE_ERROR))
                        return
                    }
                    s.journalBegan = true
                    s.journalBackupRef = target.destination
                }
                val check = verifyRemoteUnchangedBeforeMutation(
                    client, full,
                    expectedSize = remoteByPath[path],
                    expectedModifiedMs = remoteModifiedByPath[path] ?: 0L,
                    expectedEtag = remoteEtagByPath[path],
                    action = "replace upload",
                    disableDepth0Stat = profile.disableDepth0Stat,
                )
                enforceRemoteUnchangedBeforeMutation(
                    check, rule, full, "replace upload", messages, profile,
                )
                val backup = moveRemoteToTrash(
                    client, rule, full, path.substringAfterLast('/'),
                    fileNameKey, ifMatchEtag = null, ensuredDirs = ensuredDirs, nowMs = now,
                    preparedTarget = prepared,
                )
                if (journal != null && s.journalBegan) {
                    if (s.journalBackupRef == null) s.journalBackupRef = backup
                    journal.afterSideEffect(JournalAction.REPLACE_UPLOAD, path)
                    if (!journal.updateStage(
                            action = JournalAction.REPLACE_UPLOAD,
                            relativePath = path,
                            stage = JournalStage.REMOTE_TRASHED,
                            backupRef = s.journalBackupRef,
                        )
                    ) {
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            } finally {
                prepared?.let { releaseRemoteTrashTarget(it) }
            }
        }

        private suspend fun upload(path: String, s: ReplaceUploadActionState) {
            if (s.skip || s.stopped || s.aborted || s.done) return
            val local = s.local ?: return
            val journal = activeJournalRecorder
            try {
                if (journal != null) {
                    if (!s.journalBegan) {
                        val currentLocalHash = hashCache.cachedOrHash(local)
                        if (!journal.beginIntent(
                                action = JournalAction.REPLACE_UPLOAD,
                                relativePath = path,
                                snapshot = journalSnapshot(
                                    local = local,
                                    record = recordByPath[path],
                                    remoteSize = remoteByPath[path],
                                    remoteEtag = remoteEtagByPath[path] ?: recordEtagByPath[path],
                                    remoteModified = remoteModifiedByPath[path],
                                    localHash = currentLocalHash,
                                    useRecordLocalHash = false,
                                ),
                                stage = JournalStage.IN_FLIGHT,
                            )
                        ) {
                            handleFailure(path, s, IOException(JOURNAL_UNAVAILABLE_ERROR))
                            return
                        }
                        s.journalBegan = true
                    } else if (!journal.updateStage(
                            action = JournalAction.REPLACE_UPLOAD,
                            relativePath = path,
                            stage = JournalStage.IN_FLIGHT,
                            backupRef = s.journalBackupRef,
                        )
                    ) {
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
                val outcome = uploadFile(
                    client, rule, local, passphrase, fileNameKey, folderNameKey,
                    listing, remoteDirCache, ensuredDirs,
                    replaceEtag = s.etag,
                    disableDepth0Stat = profile.disableDepth0Stat,
                    onProgress = { progress?.updateCurrentFileBytes(it) },
                    verifyRemoteContent = verifyRemoteContent,
                )
                if (journal != null && s.journalBegan) {
                    journal.afterSideEffect(JournalAction.REPLACE_UPLOAD, path)
                    if (!journal.recordOutcome(
                            action = JournalAction.REPLACE_UPLOAD,
                            relativePath = path,
                            outcome = uploadJournalOutcome(outcome),
                            stage = JournalStage.VERIFIED_DONE,
                            backupRef = s.journalBackupRef,
                        )
                    ) {
                        // Verified PUT side effect: account quota/verified
                        // local hash cache while keeping record/baseline
                        // protected and the durable intent unchanged.
                        spendQuota(outcome.remoteSize)
                        hashCache.recordKnown(
                            path, outcome.localSize, outcome.localModified, outcome.localHash,
                        )
                        handleFailure(path, s, IOException(JOURNAL_WRITE_FAILED_ERROR))
                        return
                    }
                }
                s.outcome = outcome
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun commit(path: String, s: ReplaceUploadActionState) {
            if (s.skip || s.stopped || s.aborted || s.done) return
            val outcome = s.outcome ?: return
            val local = s.local ?: return
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.UPLOAD,
                        localBytes = local.size,
                        wireBytes = outcome.remoteSize,
                        startedMs = s.transferStartedMs,
                        retries = transferRetriesSince(client, s.retriesBefore),
                        checksumVerified = outcome.checksumVerified,
                        ambiguousRecovery = outcome.ambiguousRecovery,
                    ),
                )
                newRecords += SyncedFileRecord(
                    localUri = local.node.uri, ruleId = rule.id, relativePath = path,
                    syncedAtEpochMs = deps.clock.now(), direction = "UPLOAD",
                    localSize = outcome.localSize, localModified = outcome.localModified,
                    remoteSize = outcome.remoteSize, tombstone = false,
                    remoteModified = outcome.remoteModified ?: 0L,
                    remoteEtag = outcome.remoteEtag,
                    localHash = outcome.localHash,
                )
                if (outcome.paddingSkipped) {
                    messages += "${rule.name}: size padding skipped for $path " +
                        "(unknown or too large size); uploaded unpadded"
                }
                hashCache.recordKnown(path, outcome.localSize, outcome.localModified, outcome.localHash)
                spendQuota(outcome.remoteSize)
                stats.incUploaded()
                progress?.completeFile(local.size.takeIf { it >= 0L } ?: outcome.localSize)
                messages += "${rule.name}: edit propagated to server $path"
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: ReplaceUploadActionState, e: Exception) {
            val replaceLocal = localByPath[path]
            progress?.failFile()
            stats.incErrors()
            protectedPaths += path
            activeJournalRecorder?.let { recorder ->
                if (s.journalBegan) {
                    val notMoved = e is RemoteTrashMoveFailure && !e.moved
                    recordJournalFailure(
                        recorder = recorder,
                        action = JournalAction.REPLACE_UPLOAD,
                        relativePath = path,
                        local = s.local ?: replaceLocal,
                        record = recordByPath[path],
                        error = e,
                        backupRef = if (notMoved) null else s.journalBackupRef,
                        ambiguous = e !is UploadIntegrityException && isAmbiguousUploadFailure(e),
                        clearBackupRef = notMoved,
                    )
                }
            }
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.UPLOAD,
                    localBytes = replaceLocal?.size ?: -1L,
                    wireBytes = if (e is UploadIntegrityException) e.remoteSize ?: -1L else -1L,
                    startedMs = s.transferStartedMs,
                    retries = if (s.verificationDone) {
                        transferRetriesSince(client, s.retriesBefore)
                    } else {
                        0
                    },
                    error = e,
                ),
            )
            if (e is UploadIntegrityException) {
                spendQuota(e.remoteSize)
                integrityMarkerRecord(
                    rule, path, replaceLocal, recordByPath[path], e.remoteSize, now,
                )?.let { newRecords += it }
                messages += "${rule.name}: upload integrity marker saved for $path; " +
                    "resolve the conflict before it can be treated as synced"
            }
            messages += "${rule.name}: propagate upload $path failed: ${e.message}"
            s.aborted = true
        }
    }

    /**
     * Executes conflict-copy handling (keep-both / integrity-marker conflicts).
     * Extracted from [runRuleInternal] to keep that method's bytecode bounded;
     * behavior is identical apart from SYNC-02 verification hooks.
     */
    private suspend fun processConflictCopies(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        root: FsNode,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        listing: RemoteListing,
        dirCache: MutableMap<String, FsNode>,
        remoteDirCache: MutableMap<String, String>,
        ensuredDirs: MutableSet<String>,
        planConflicts: List<String>,
        conflictPaths: List<String>,
        handledConflictPaths: MutableSet<String>,
        unresolvedConflicts: MutableList<String>,
        recordByPath: Map<String, SyncedFileRecord>,
        localByPath: Map<String, LocalFile>,
        remoteByPath: Map<String, Long>,
        remoteModifiedByPath: Map<String, Long>,
        remoteEtagByPath: Map<String, String?>,
        filter: FileFilter,
        now: Long,
        hashCache: HashCacheSession,
        stats: RuleRunStats,
        protectedPaths: MutableSet<String>,
        newRecords: MutableList<SyncedFileRecord>,
        collector: TransferDiagnosticsCollector,
        messages: MutableList<String>,
        quotaBlockedConflictCopies: Boolean,
        quotaBlockedMsg: String?,
        quotaFetchAllowed: Boolean,
        quotaFetchAttemptedInitial: Boolean,
        fetchLateQuota: () -> QuotaResult?,
        remainingQuota: () -> Long?,
        quotaBlockedConflictPaths: MutableSet<String>,
        spendQuota: (Long?) -> Unit,
        verifyRemoteContent: Boolean,
        shouldStopAtBoundary: () -> Boolean,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
    ) {
        ConflictPhase(
            client, rule, profile, root, passphrase, fileNameKey, folderNameKey,
            listing, dirCache, remoteDirCache, ensuredDirs, planConflicts,
            handledConflictPaths, unresolvedConflicts, recordByPath,
            localByPath, remoteByPath, remoteModifiedByPath, remoteEtagByPath,
            filter, now, hashCache, stats, protectedPaths, newRecords,
            collector, messages, quotaBlockedConflictCopies, quotaBlockedMsg,
            quotaFetchAllowed, quotaFetchAttemptedInitial, fetchLateQuota,
            remainingQuota, quotaBlockedConflictPaths, spendQuota,
            verifyRemoteContent, shouldStopAtBoundary, executor, control, hooks,
        ).run(conflictPaths)
    }

    /**
     * ARCH-03 B2 sequential job-stage conflict phase (canonical
     * [JobKind.CONFLICT_COPY] stages: PREFLIGHT -> COPY_LOCAL -> UPLOAD ->
     * VERIFY_UPLOAD -> COMMIT_COPY -> DOWNLOAD -> VERIFY_DOWNLOAD ->
     * BACKUP_LOCAL -> PROMOTE_LOCAL -> COMMIT). PREFLIGHT plans
     * integrity/non-keep-both/quota/filter outcomes and validates local input;
     * COPY_LOCAL creates/copies the local conflict copy and starts upload
     * progress; UPLOAD uploads the copy; VERIFY_UPLOAD is a canonical no-op
     * stub (uploadFile verifies before returning); COMMIT_COPY commits the
     * copy record/diagnostics/stats/hash/quota and then checks the existing
     * safe stop boundary (deferring canonical restore with the same
     * unresolved/message semantics); DOWNLOAD, VERIFY_DOWNLOAD and BACKUP_LOCAL
     * are canonical no-op stubs because the existing atomic downloadFile
     * restore (temp download + verify + local backup + promote) runs inside the
     * non-stoppable PROMOTE_LOCAL stage; COMMIT records the restored canonical
     * download. Conflict-copy extra path keys are generated during execution
     * and are NOT passed via extraPathsByIndex: the CONFLICT_COPY lane is
     * serial/sequential-only in B2 (Slice C/D must bind/lock the copy path for
     * parallel workers). Failures preserve exact diagnostics/retries/quota/
     * integrity-marker/copy cleanup behavior.
     */
    private inner class ConflictPhase(
        private val client: RemoteApi,
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val root: FsNode,
        private val passphrase: String,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val listing: RemoteListing,
        private val dirCache: MutableMap<String, FsNode>,
        private val remoteDirCache: MutableMap<String, String>,
        private val ensuredDirs: MutableSet<String>,
        private val planConflicts: List<String>,
        private val handledConflictPaths: MutableSet<String>,
        private val unresolvedConflicts: MutableList<String>,
        private val recordByPath: Map<String, SyncedFileRecord>,
        private val localByPath: Map<String, LocalFile>,
        private val remoteByPath: Map<String, Long>,
        private val remoteModifiedByPath: Map<String, Long>,
        private val remoteEtagByPath: Map<String, String?>,
        private val filter: FileFilter,
        private val now: Long,
        private val hashCache: HashCacheSession,
        private val stats: RuleRunStats,
        private val protectedPaths: MutableSet<String>,
        private val newRecords: MutableList<SyncedFileRecord>,
        private val collector: TransferDiagnosticsCollector,
        private val messages: MutableList<String>,
        private val quotaBlockedConflictCopies: Boolean,
        private val quotaBlockedMsg: String?,
        private val quotaFetchAllowed: Boolean,
        quotaFetchAttemptedInitial: Boolean,
        private val fetchLateQuota: () -> QuotaResult?,
        private val remainingQuota: () -> Long?,
        private val quotaBlockedConflictPaths: MutableSet<String>,
        private val spendQuota: (Long?) -> Unit,
        private val verifyRemoteContent: Boolean,
        private val shouldStopAtBoundary: () -> Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
    ) {
        private val quotaFetchAttempted =
            java.util.concurrent.atomic.AtomicBoolean(quotaFetchAttemptedInitial)

        private val states = ConcurrentHashMap<Int, ConflictActionState>()

        suspend fun run(paths: List<String>) {
            val result = executor.runPhase(
                kind = JobKind.CONFLICT_COPY,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
            for ((index, path) in paths.withIndex()) {
                val s = states[index] ?: continue
                val groupStatus = result.results.getOrNull(index)?.status ?: continue
                if (s.copyCommitted && !s.deferred && !s.aborted && !s.skip &&
                    !s.restoreCommitted && groupStatus != GroupStatus.SUCCEEDED
                ) {
                    unresolvedConflicts += path
                    messages += "${rule.name}: conflict copy saved; restoring server version deferred for $path"
                    s.deferred = true
                } else if (!s.copyCommitted && !s.restoreCommitted && !s.deferred &&
                    !s.aborted && !s.skip && path !in handledConflictPaths
                ) {
                    // A stop/failure between PREFLIGHT and the copy commit must
                    // never drop the conflict from unresolved/summary/log or
                    // leave it unprotected. Mark it handled and report it.
                    handledConflictPaths += path
                    protectedPaths += path
                    if (path !in unresolvedConflicts) unresolvedConflicts += path
                }
            }
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { ConflictActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.COPY_LOCAL -> copyLocal(path, s)
                StageKind.UPLOAD -> uploadCopy(path, s)
                StageKind.COMMIT_COPY -> commitCopy(path, s)
                StageKind.PROMOTE_LOCAL -> restoreDownload(path, s)
                StageKind.COMMIT -> commitRestore(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: ConflictActionState) {
            val plannedConflict = path in planConflicts
            s.plannedConflict = plannedConflict
            val integrityMarker = recordByPath[path]?.integrityMismatch == true
            if (integrityMarker) {
                handledConflictPaths += path
                if (plannedConflict) {
                    progress?.startFile(SyncPhase.CONFLICT, path, 0L)
                    progress?.completeFile(0L)
                }
                unresolvedConflicts += path
                messages += "${rule.name}: upload integrity mismatch for $path is unresolved — " +
                    "kept both sides; resolve the conflict (keep phone copy trashes the remote and " +
                    "re-uploads; keep server copy trashes the local file and re-downloads)"
                s.skip = true
                return
            }
            if (!rule.keepBothConflictCopies || rule.mode != SyncMode.TWO_WAY) {
                handledConflictPaths += path
                if (plannedConflict) {
                    progress?.startFile(SyncPhase.CONFLICT, path, 0L)
                    progress?.completeFile(0L)
                }
                unresolvedConflicts += path
                s.skip = true
                return
            }
            currentCoroutineContext().ensureActive()
            try {
                val local = localByPath[path]
                if (local == null) {
                    handledConflictPaths += path
                    unresolvedConflicts += path
                    s.skip = true
                    return
                }
                s.local = local
                val conflictLocalHash = if (verifyRemoteContent) {
                    freshLocalSha256Required(local.node, path, "conflict restore")
                } else {
                    hashCache.cachedOrHash(local)
                }
                s.conflictLocalHash = conflictLocalHash
                val dirPart = path.substringBeforeLast('/', "")
                val baseName = path.substringAfterLast('/')
                val dot = baseName.lastIndexOf('.')
                val stem = if (dot > 0) baseName.substring(0, dot) else baseName
                val ext = if (dot > 0) baseName.substring(dot) else ""
                val stamp = java.time.Instant.ofEpochMilli(now)
                    .atZone(java.time.ZoneOffset.UTC)
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                var copyRel = WebDavPaths.joinRelativePath(dirPart, "$stem.conflict-phone-$stamp$ext")
                if (localByPath.containsKey(copyRel)) copyRel = "$copyRel-" + randomHex(3)
                val copyPathAllowed = filter.matchesPath(copyRel)
                val copyMetadataAllowed = !filter.hasMetadataFilter ||
                    filter.matchesMetadata(local.size, now)
                if (!copyPathAllowed || !copyMetadataAllowed) {
                    messages += "${rule.name}: conflict copy for $path skipped by current filters"
                    handledConflictPaths += path
                    unresolvedConflicts += path
                    s.skip = true
                    return
                }
                var conflictCopyQuotaBlocked = quotaBlockedConflictCopies
                var conflictCopyQuotaMessage = quotaBlockedMsg
                if (!conflictCopyQuotaBlocked) {
                    if (!quotaFetchAttempted.get() && quotaFetchAllowed) {
                        if (quotaFetchAttempted.compareAndSet(false, true)) {
                            val lateQuota = fetchLateQuota()
                            if (lateQuota != null && !lateQuota.supported && path !in planConflicts) {
                                messages += "${rule.name}: conflict copy $path quota preflight skipped: " +
                                    (lateQuota.error ?: "server does not report quota")
                            }
                        }
                    }
                    val copyWireSize = Quota.uploadWireBytes(
                        local.size, rule.encryptionEnabled, rule.padEncryptedSizes,
                    )
                    val remaining = remainingQuota()
                    if (remaining != null && copyWireSize != null && copyWireSize > remaining) {
                        conflictCopyQuotaBlocked = true
                        conflictCopyQuotaMessage = Quota.blockedMessage(remaining, copyWireSize)
                    } else if (path !in planConflicts &&
                        (remaining == null || copyWireSize == null)
                    ) {
                        messages += "${rule.name}: conflict copy $path quota preflight skipped: " +
                            (if (copyWireSize == null) "local upload size unknown" else "quota remaining unknown")
                    }
                }
                if (conflictCopyQuotaBlocked) {
                    if (plannedConflict) {
                        progress?.startFile(SyncPhase.UPLOADING, path, local.size.takeIf { it >= 0L })
                        progress?.failFile()
                    }
                    stats.incErrors()
                    stats.incQuotaBlockedConflictCopyCount()
                    protectedPaths += path
                    handledConflictPaths += path
                    unresolvedConflicts += path
                    quotaBlockedConflictPaths += path
                    collector.record(
                        TransferDiagnosticEntry(
                            timestampEpochMs = deps.clock.now(),
                            ruleId = rule.id,
                            relativePath = path,
                            direction = TransferDirection.CONFLICT,
                            localBytes = local.size,
                            wireBytes = if (remoteByPath[path] != null) {
                                remoteByPath[path]!!
                            } else {
                                -1L
                            },
                            durationMs = 0L,
                            attempts = 1,
                            retries = 0,
                            outcome = TransferOutcome.FAILURE,
                            errorClass = TransferErrorClass.QUOTA_BLOCKED,
                            quotaBlocked = true,
                            encrypted = rule.encryptionEnabled,
                        ),
                    )
                    messages += "${rule.name}: conflict copy $path failed: " +
                        (conflictCopyQuotaMessage ?: "Upload blocked: server quota insufficient")
                    s.skip = true
                    return
                }
                s.dirPart = dirPart
                s.copyRel = copyRel
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleOuterFailure(path, s, e)
            }
        }

        private suspend fun copyLocal(path: String, s: ConflictActionState) {
            if (s.skip || s.aborted || s.deferred) return
            val local = s.local ?: return
            val copyRel = s.copyRel
            try {
                val copyName = copyRel.substringAfterLast('/')
                val parent = ensureLocalDir(root, s.dirPart, dirCache)
                s.parent = parent
                val copyNode = deps.fs.createFile(parent, MimeTypes.of(copyName), copyName)
                    ?: throw IOException("Cannot create conflict copy $copyRel")
                if (copyNode.name != null && copyNode.name != copyName) {
                    runCatching { deps.fs.delete(copyNode) }
                    throw IOException("Provider renamed conflict copy $copyRel")
                }
                s.copyNode = copyNode
                s.copyStartedMs = deps.monotonicClockMs()
                s.copyRetriesBefore = client.requestRetryCount()
                try {
                    val input = deps.fs.openInput(local.node)
                        ?: throw IOException("Cannot read $path")
                    input.use { inp ->
                        val output = deps.fs.openOutput(copyNode, "wt")
                            ?: throw IOException("Cannot write $copyRel")
                        output.use { out -> inp.copyTo(out) }
                    }
                    val copyLocal = LocalFile(
                        copyRel, copyNode, copyNode.size, copyNode.lastModified, parent,
                    )
                    s.copyLocal = copyLocal
                    if (s.plannedConflict) {
                        progress?.startFile(
                            SyncPhase.UPLOADING, copyRel, copyLocal.size.takeIf { it >= 0L },
                        )
                    }
                } catch (e: CancellationException) {
                    hashCache.invalidate(copyRel)
                    runCatching { if (copyNode.exists()) deps.fs.delete(copyNode) }
                    throw e
                } catch (e: Exception) {
                    handleInnerCopyFailure(path, s, e, copyNode)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleOuterFailure(path, s, e)
            }
        }

        private suspend fun uploadCopy(path: String, s: ConflictActionState) {
            if (s.skip || s.aborted || s.deferred) return
            val copyLocal = s.copyLocal ?: return
            val copyNode = s.copyNode ?: return
            val copyRel = s.copyRel
            try {
                s.outcome = uploadFile(
                    client, rule, copyLocal, passphrase, fileNameKey, folderNameKey,
                    listing, remoteDirCache, ensuredDirs,
                    disableDepth0Stat = profile.disableDepth0Stat,
                    onProgress = if (s.plannedConflict) {
                        { progress?.updateCurrentFileBytes(it) }
                    } else null,
                    verifyRemoteContent = verifyRemoteContent,
                )
                s.copyUploadRetries = transferRetriesSince(client, s.copyRetriesBefore)
            } catch (e: CancellationException) {
                hashCache.invalidate(copyRel)
                runCatching { if (copyNode.exists()) deps.fs.delete(copyNode) }
                throw e
            } catch (e: Exception) {
                handleInnerCopyFailure(path, s, e, copyNode)
            }
        }

        private suspend fun commitCopy(path: String, s: ConflictActionState) {
            if (s.skip || s.aborted || s.deferred) return
            val outcome = s.outcome ?: return
            val copyLocal = s.copyLocal ?: return
            val copyNode = s.copyNode ?: return
            val copyRel = s.copyRel
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = copyRel,
                        direction = TransferDirection.UPLOAD,
                        localBytes = copyLocal.size,
                        wireBytes = outcome.remoteSize,
                        startedMs = s.copyStartedMs,
                        retries = s.copyUploadRetries,
                        checksumVerified = outcome.checksumVerified,
                        ambiguousRecovery = outcome.ambiguousRecovery,
                    ),
                )
                newRecords += SyncedFileRecord(
                    localUri = copyNode.uri, ruleId = rule.id, relativePath = copyRel,
                    syncedAtEpochMs = deps.clock.now(), direction = "UPLOAD",
                    localSize = outcome.localSize, localModified = outcome.localModified,
                    remoteSize = outcome.remoteSize, tombstone = false,
                    remoteModified = outcome.remoteModified ?: 0L,
                    remoteEtag = outcome.remoteEtag,
                    localHash = outcome.localHash,
                )
                if (outcome.paddingSkipped) {
                    messages += "${rule.name}: size padding skipped for $copyRel " +
                        "(unknown or too large size); uploaded unpadded"
                }
                hashCache.recordKnown(copyRel, outcome.localSize, outcome.localModified, outcome.localHash)
                spendQuota(outcome.remoteSize)
                stats.incUploaded()
                if (s.plannedConflict) {
                    progress?.completeFile(copyLocal.size.takeIf { it >= 0L } ?: outcome.localSize)
                }
                s.copyCommitted = true
                handledConflictPaths += path
            } catch (e: CancellationException) {
                hashCache.invalidate(copyRel)
                runCatching { if (copyNode.exists()) deps.fs.delete(copyNode) }
                throw e
            } catch (e: Exception) {
                handleInnerCopyFailure(path, s, e, copyNode)
                return
            }
            if (shouldStopAtBoundary()) {
                unresolvedConflicts += path
                messages += "${rule.name}: conflict copy saved; restoring server version deferred for $path"
                s.deferred = true
            }
        }

        private suspend fun restoreDownload(path: String, s: ConflictActionState) {
            if (s.skip || s.aborted || s.deferred) return
            val local = s.local ?: return
            try {
                val strongEtag = strongEtagOrNull(remoteEtagByPath[path])
                if (s.plannedConflict) {
                    progress?.startFile(
                        SyncPhase.DOWNLOADING, path, remoteByPath[path]?.takeIf { it >= 0L },
                    )
                }
                s.restoreStartedMs = deps.monotonicClockMs()
                s.restoreRetriesBefore = client.requestRetryCount()
                hashCache.invalidate(path)
                val result = try {
                    downloadFile(
                        client, rule, profile, root, path, passphrase,
                        fileNameKey = fileNameKey,
                        folderNameKey = folderNameKey,
                        listing = listing,
                        expectedRemoteSize = remoteByPath[path],
                        dirCache = dirCache,
                        remoteDirCache = remoteDirCache,
                        replaceExisting = true,
                        ifMatchEtag = strongEtag,
                        resumeEtag = strongEtag,
                        expectedLocalSize = local.size,
                        expectedLocalModified = local.lastModified,
                        expectedLocalHash = s.conflictLocalHash,
                        messages = messages,
                        allowWeakServerEtags = rule.allowWeakServerEtags || profile.allowWeakServerEtags,
                        onProgress = if (s.plannedConflict) {
                            { progress?.updateCurrentFileBytes(it) }
                        } else null,
                        verifyRemoteContent = verifyRemoteContent,
                        onRetry = { s.restoreDownloadRetries++ },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    collector.record(
                        failureDiagnostic(
                            rule = rule,
                            relativePath = path,
                            direction = TransferDirection.DOWNLOAD,
                            localBytes = local.size,
                            wireBytes = remoteByPath[path]?.takeIf { it >= 0L } ?: -1L,
                            startedMs = s.restoreStartedMs,
                            retries = transferRetriesSince(client, s.restoreRetriesBefore) +
                                s.restoreDownloadRetries,
                            error = e,
                        ),
                    )
                    throw e
                }
                s.restoreResult = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleOuterFailure(path, s, e)
            }
        }

        private suspend fun commitRestore(path: String, s: ConflictActionState) {
            if (s.skip || s.aborted || s.deferred) return
            val result = s.restoreResult ?: return
            val copyRel = s.copyRel
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.DOWNLOAD,
                        localBytes = result.localSize,
                        wireBytes = result.wireBytes,
                        startedMs = s.restoreStartedMs,
                        retries = transferRetriesSince(client, s.restoreRetriesBefore) +
                            s.restoreDownloadRetries,
                        checksumVerified = result.checksumVerified,
                        resumeUsed = result.resumeUsed,
                    ),
                )
                newRecords += SyncedFileRecord(
                    localUri = result.uri, ruleId = rule.id, relativePath = path,
                    syncedAtEpochMs = deps.clock.now(), direction = "DOWNLOAD",
                    localSize = result.localSize, localModified = result.localModified,
                    remoteSize = remoteByPath[path]?.takeIf { it >= 0L } ?: result.remoteSize,
                    tombstone = false, remoteModified = remoteModifiedByPath[path] ?: 0L,
                    remoteEtag = remoteEtagByPath[path],
                    localHash = result.localHash,
                )
                hashCache.recordKnown(path, result.localSize, result.localModified, result.localHash)
                stats.incDownloaded()
                if (s.plannedConflict) {
                    progress?.completeFile(
                        remoteByPath[path]?.takeIf { it >= 0L } ?: result.remoteSize,
                    )
                }
                messages += "${rule.name}: conflict kept both — phone copy saved as $copyRel"
                s.restoreCommitted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleOuterFailure(path, s, e)
            }
        }

        private suspend fun handleInnerCopyFailure(
            path: String,
            s: ConflictActionState,
            e: Exception,
            copyNode: FsNode,
        ) {
            val copyRel = s.copyRel
            hashCache.invalidate(copyRel)
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = copyRel,
                    direction = TransferDirection.UPLOAD,
                    localBytes = copyNode.size,
                    wireBytes = if (e is UploadIntegrityException) e.remoteSize ?: -1L else -1L,
                    startedMs = s.copyStartedMs,
                    retries = transferRetriesSince(client, s.copyRetriesBefore),
                    error = e,
                ),
            )
            if (e is UploadIntegrityException) {
                spendQuota(e.remoteSize)
                val copyLocal = LocalFile(
                    copyRel, copyNode, copyNode.size, copyNode.lastModified, s.parent,
                )
                integrityMarkerRecord(
                    rule, copyRel, copyLocal, recordByPath[copyRel], e.remoteSize, now,
                )?.let { newRecords += it }
                messages += "${rule.name}: conflict copy integrity marker saved for $copyRel"
            }
            runCatching { if (copyNode.exists()) deps.fs.delete(copyNode) }
            handleOuterFailure(path, s, e)
        }

        private suspend fun handleOuterFailure(path: String, s: ConflictActionState, e: Exception) {
            if (s.plannedConflict) progress?.failFile()
            stats.incErrors()
            messages += "${rule.name}: conflict copy $path failed: ${e.message}"
            handledConflictPaths += path
            if (path !in unresolvedConflicts) unresolvedConflicts += path
            s.aborted = true
        }
    }

    private suspend fun processPlannedDownloads(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        root: FsNode,
        paths: List<String>,
        remoteByPath: Map<String, Long>,
        remoteModifiedByPath: Map<String, Long>,
        remoteEtagByPath: Map<String, String?>,
        progress: TransferProgressTracker?,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        listing: RemoteListing,
        dirCache: MutableMap<String, FsNode>,
        remoteDirCache: MutableMap<String, String>,
        newRecords: MutableList<SyncedFileRecord>,
        stats: RuleRunStats,
        protectedPaths: MutableSet<String>,
        collector: TransferDiagnosticsCollector,
        messages: MutableList<String>,
        hashCache: HashCacheSession,
        verifyRemoteContent: Boolean = false,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
    ) {
        PlannedDownloadPhase(
            client, rule, profile, root, remoteByPath, remoteModifiedByPath,
            remoteEtagByPath, passphrase, fileNameKey, folderNameKey, listing,
            dirCache, remoteDirCache, newRecords, stats, protectedPaths,
            collector, messages, hashCache, verifyRemoteContent, executor,
            control, hooks,
        ).run(paths)
    }

    /**
     * ARCH-03 B2 sequential job-stage planned-download phase (canonical
     * [JobKind.DOWNLOAD] stages: PREFLIGHT -> DOWNLOAD -> VERIFY_DOWNLOAD ->
     * COMMIT). PREFLIGHT records the expected listing size; DOWNLOAD starts
     * progress and runs downloadFile's internal temp download + verify +
     * promote atomically; VERIFY_DOWNLOAD is a canonical no-op stub
     * (verification already completed inside downloadFile); COMMIT records
     * after success and failures are recorded per file exactly as before
     * (continue).
     */
    private inner class PlannedDownloadPhase(
        private val client: RemoteApi,
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val root: FsNode,
        private val remoteByPath: Map<String, Long>,
        private val remoteModifiedByPath: Map<String, Long>,
        private val remoteEtagByPath: Map<String, String?>,
        private val passphrase: String,
        private val fileNameKey: SecretKey?,
        private val folderNameKey: SecretKey?,
        private val listing: RemoteListing,
        private val dirCache: MutableMap<String, FsNode>,
        private val remoteDirCache: MutableMap<String, String>,
        private val newRecords: MutableList<SyncedFileRecord>,
        private val stats: RuleRunStats,
        private val protectedPaths: MutableSet<String>,
        private val collector: TransferDiagnosticsCollector,
        private val messages: MutableList<String>,
        private val hashCache: HashCacheSession,
        private val verifyRemoteContent: Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
    ) {
        private val states = ConcurrentHashMap<Int, PlannedDownloadActionState>()

        suspend fun run(paths: List<String>) {
            executor.runPhase(
                kind = JobKind.DOWNLOAD,
                paths = paths,
                control = control,
                hooks = hooks(),
                stage = { context, path -> onStage(context, path) },
            )
        }

        private suspend fun onStage(context: StageContext, path: String) {
            val s = states.getOrPut(context.groupIndex) { PlannedDownloadActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(path, s)
                StageKind.DOWNLOAD -> download(path, s)
                StageKind.VERIFY_DOWNLOAD -> Unit
                StageKind.COMMIT -> commit(path, s)
                else -> Unit
            }
        }

        private suspend fun preflight(path: String, s: PlannedDownloadActionState) {
            currentCoroutineContext().ensureActive()
            s.expectedSize = remoteByPath[path]
        }

        private suspend fun download(path: String, s: PlannedDownloadActionState) {
            if (s.done) return
            val expectedSize = s.expectedSize
            progress?.startFile(SyncPhase.DOWNLOADING, path, expectedSize?.takeIf { it >= 0L })
            s.transferStartedMs = deps.monotonicClockMs()
            s.retriesBefore = client.requestRetryCount()
            try {
                hashCache.invalidate(path)
                s.result = downloadFile(
                    client, rule, profile, root, path, passphrase,
                    fileNameKey = fileNameKey,
                    folderNameKey = folderNameKey,
                    listing = listing,
                    expectedRemoteSize = expectedSize,
                    dirCache = dirCache,
                    remoteDirCache = remoteDirCache,
                    resumeEtag = strongEtagOrNull(remoteEtagByPath[path]),
                    allowWeakServerEtags = rule.allowWeakServerEtags || profile.allowWeakServerEtags,
                    onProgress = { progress?.updateCurrentFileBytes(it) },
                    verifyRemoteContent = verifyRemoteContent,
                    onRetry = { s.downloadRetries++ },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun commit(path: String, s: PlannedDownloadActionState) {
            if (s.done) return
            val result = s.result ?: return
            val expectedSize = s.expectedSize
            try {
                collector.record(
                    successDiagnostic(
                        rule = rule,
                        relativePath = path,
                        direction = TransferDirection.DOWNLOAD,
                        localBytes = result.localSize,
                        wireBytes = result.wireBytes,
                        startedMs = s.transferStartedMs,
                        retries = transferRetriesSince(client, s.retriesBefore) + s.downloadRetries,
                        checksumVerified = result.checksumVerified,
                        resumeUsed = result.resumeUsed,
                    ),
                )
                newRecords += SyncedFileRecord(
                    localUri = result.uri,
                    ruleId = rule.id,
                    relativePath = path,
                    syncedAtEpochMs = deps.clock.now(),
                    direction = "DOWNLOAD",
                    localSize = result.localSize,
                    localModified = result.localModified,
                    remoteSize = remoteByPath[path]?.takeIf { it >= 0L } ?: result.remoteSize,
                    tombstone = false,
                    remoteModified = remoteModifiedByPath[path] ?: 0L,
                    remoteEtag = remoteEtagByPath[path],
                    localHash = result.localHash,
                )
                hashCache.recordKnown(path, result.localSize, result.localModified, result.localHash)
                stats.incDownloaded()
                progress?.completeFile(expectedSize?.takeIf { it >= 0L } ?: result.remoteSize)
                s.done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFailure(path, s, e)
            }
        }

        private suspend fun handleFailure(path: String, s: PlannedDownloadActionState, e: Exception) {
            progress?.failFile()
            stats.incErrors()
            protectedPaths += path
            collector.record(
                failureDiagnostic(
                    rule = rule,
                    relativePath = path,
                    direction = TransferDirection.DOWNLOAD,
                    localBytes = -1L,
                    wireBytes = s.expectedSize?.takeIf { it >= 0L } ?: -1L,
                    startedMs = s.transferStartedMs,
                    retries = transferRetriesSince(client, s.retriesBefore) + s.downloadRetries,
                    error = e,
                ),
            )
            messages += "${rule.name}: download $path failed: ${e.message}"
            s.done = true
        }
    }

    // -- local -------------------------------------------------------------

    private fun recordKey(r: SyncedFileRecord): String = "${r.ruleId}|${r.localUri}"

    private fun collectLocalFiles(
        root: FsNode,
        recursive: Boolean,
        includeHidden: Boolean,
        messages: MutableList<String>,
        deferredCleanup: MutableList<FsNode>? = null,
    ): List<LocalFile> {
        val out = mutableListOf<LocalFile>()
        val now = deps.clock.now()
        fun cleanupNode(node: FsNode) {
            if (deferredCleanup != null) {
                deferredCleanup += node
            } else {
                runCatching { deps.fs.delete(node) }
            }
        }
        fun walk(dir: FsNode, prefix: String) {
            val children = try {
                deps.fs.children(dir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val label = if (prefix.isEmpty()) "/" else prefix.trimEnd('/')
                throw IOException(
                    "Cannot list local folder '$label': ${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            }
            val byName = children.groupBy { it.name }
            val handledKeys = mutableSetOf<String>()
            for (child in children) {
                val name = child.name ?: continue
                if (!SafetyPaths.isSafeRelativePath(name)) {
                    val reason = unsafePathReason(name)
                    throw SafetyPathException(
                        reason,
                        "unsafe local file/folder name rejected (${reason.name}); " +
                            "rename or remove it (path/root safety cannot be confirmed or bypassed)",
                    )
                }
                if (name == REMOTE_TRASH_DIR ||
                    name.startsWith(LOCAL_TRASH_PREFIX) ||
                    name.startsWith(".wds-old-")
                ) {
                    // Our own trash/backup entries are never synced, even when
                    // hidden files are included.
                    continue
                }
                if (name.startsWith(TEMP_PREFIX) || name.startsWith(RESUME_PREFIX)) {
                    // Our own download temp / cross-run resume sidecar: never
                    // sync them (even with includeHidden). Sweep stale/orphan
                    // pairs conservatively.
                    val isTemp = name.startsWith(TEMP_PREFIX)
                    val key = name.removePrefix(if (isTemp) TEMP_PREFIX else RESUME_PREFIX)
                    val tempChild = byName[TEMP_PREFIX + key]?.firstOrNull { it.isFile }
                    val sidecar = byName[RESUME_PREFIX + key]?.firstOrNull { it.isFile }
                    if (tempChild != null && sidecar != null) {
                        if (handledKeys.add(key)) {
                            val tempModified = tempChild.lastModified
                            val sidecarModified = sidecar.lastModified
                            val age = now - maxOf(tempModified, sidecarModified)
                            if (tempModified <= 0L || sidecarModified <= 0L || age > MAX_RESUME_AGE_MS) {
                                cleanupNode(tempChild)
                                cleanupNode(sidecar)
                            }
                        }
                    } else if (child.isFile && now - child.lastModified > TEMP_MAX_AGE_MS) {
                        // Orphan temp or orphan sidecar without its pair.
                        cleanupNode(child)
                    }
                    continue
                }
                if (name.startsWith(".") && !includeHidden) continue
                val relative = prefix + name
                when {
                    child.isDirectory -> if (recursive) walk(child, "$relative/")
                    child.isFile -> out += LocalFile(relative, child, child.size, child.lastModified, dir)
                }
            }
        }
        walk(root, "")
        if (out.any { it.size < 0 }) {
            messages += "Some local files report an unknown size — they are uploaded via a temp copy and never auto-deleted"
        }
        return out
    }

    /**
     * Ensures [relativeDir] exists under the local rule [root], caching
     * resolved/created directory nodes in [cache].
     *
     * Concurrency note (ARCH-03 B2/C-D): the cache lookup -> provider
     * `children`/`createDirectory` -> cache put sequence is check-then-act
     * across separate [RuleRunMap] operations and is NOT atomic. B2 executes
     * all phases sequentially (workers 1/1) so this is safe; Slice C/D
     * parallel workers touching the same directory must serialize this helper
     * or pre-create/partition the directory cache.
     */
    private fun ensureLocalDir(root: FsNode, relativeDir: String, cache: MutableMap<String, FsNode>): FsNode {
        val normalized = WebDavPaths.normalizeRelativePath(relativeDir)
        if (normalized.isEmpty()) return root
        cache[normalized]?.let { return it }
        var current = root
        var cumulative = ""
        for (segment in normalized.split('/')) {
            cumulative = if (cumulative.isEmpty()) segment else "$cumulative/$segment"
            val cached = cache[cumulative]
            if (cached != null) {
                current = cached
                continue
            }
            val children = deps.fs.children(current)
            val existing = children.firstOrNull { it.isDirectory && it.name == segment }
            if (existing != null) {
                current = existing
                cache[cumulative] = current
                continue
            }
            val created = deps.fs.createDirectory(current, segment)
                ?: throw IOException("Cannot create local folder '$segment'")
            if (created.name != null && created.name != segment) {
                // Provider auto-renamed to avoid a clash: using it would put
                // files in the wrong folder and re-download them every run.
                runCatching { deps.fs.delete(created) }
                throw IOException("Cannot create local folder '$segment' (name already used or renamed by provider)")
            }
            current = created
            cache[cumulative] = current
        }
        return current
    }

    // -- remote listing ------------------------------------------------------

    private data class RemoteListing(
        val files: List<RemoteEntry>,
        val notes: List<String>,
        /** logical relative path -> actual remote path relative to the rule root */
        val remotePaths: Map<String, String>,
        /**
         * Logical directory path relative to the rule root ("" = root) ->
         * actual remote directory path relative to the rule root. Lets uploads
         * reuse existing legacy plaintext folders and existing token folders.
         */
        val remoteDirs: Map<String, String> = emptyMap(),
    )

    private fun unsafePathReason(name: String): SafetyReason =
        if (SafetyPaths.validateRelativePath(name) == SafetyReason.ROOT_PROTECTED) {
            SafetyReason.ROOT_PROTECTED
        } else {
            SafetyReason.UNSAFE_PATH
        }

    private fun isReservedRemoteName(name: String): Boolean =
        name == REMOTE_TRASH_DIR ||
            name.startsWith(LOCAL_TRASH_PREFIX) ||
            name.startsWith(".wds-old-") ||
            name.startsWith(TEMP_PREFIX) ||
            name.startsWith(RESUME_PREFIX)

    private fun validatePlannedFolderNames(
        rule: FolderRule,
        plan: SyncPlan,
        localByPath: Map<String, LocalFile>,
        listing: RemoteListing,
        folderNameKey: SecretKey,
        remoteDirCache: MutableMap<String, String>,
    ) {
        val dirs = mutableSetOf<String>()
        fun checkPath(logicalPath: String?) {
            if (logicalPath == null) return
            val dirPart = WebDavPaths.normalizeRelativePath(logicalPath.substringBeforeLast('/', ""))
            if (dirPart.isEmpty() || !dirs.add(dirPart)) return
            // Reuses mapped legacy/token directories from listing.remoteDirs
            // and encodes only genuinely new segments.
            actualRemoteDir(rule, dirPart, listing.remoteDirs, folderNameKey, remoteDirCache)
        }
        for (path in plan.uploads) checkPath(localByPath[path]?.relativePath ?: path)
        for (path in plan.replaceUploads) checkPath(localByPath[path]?.relativePath ?: path)
        if (rule.keepBothConflictCopies && rule.mode == SyncMode.TWO_WAY) {
            for (path in plan.conflicts) checkPath(path)
        }
    }

    private fun encryptFolderSegment(segment: String, folderNameKey: SecretKey): String =
        try {
            EncryptedNames.encryptFolderName(segment, folderNameKey)
        } catch (e: IOException) {
            // Do not include the plaintext folder name in the error/log.
            throw IOException(
                "Folder name is too long to encrypt (${segment.length} characters); " +
                    "shorten it or disable encrypted folder names",
                e,
            )
        }

    /**
     * Encodes every segment of [logicalDir] as a folder token when folder-name
     * encryption is enabled. Throws a clear error when a new segment token
     * would exceed the 240-character limit.
     */
    private fun encodedRemoteDir(rule: FolderRule, logicalDir: String, folderNameKey: SecretKey?): String {
        val normalized = WebDavPaths.normalizeRelativePath(logicalDir)
        if (normalized.isEmpty()) return ""
        if (!rule.encryptionEnabled || !rule.encryptFolderNames || folderNameKey == null) return normalized
        return normalized.split('/').joinToString("/") { segment ->
            encryptFolderSegment(segment, folderNameKey)
        }
    }

    /**
     * Actual remote directory (relative to the rule root) for [logicalDir].
     * Existing directories discovered in the current listing (legacy plaintext
     * or previously encoded tokens) are reused; new segments are encoded with
     * [folderNameKey] and cached in [cache] so MKCOL and PUT use the same token.
     */
    private fun actualRemoteDir(
        rule: FolderRule,
        logicalDir: String,
        remoteDirs: Map<String, String>,
        folderNameKey: SecretKey?,
        cache: MutableMap<String, String>,
    ): String {
        val normalized = WebDavPaths.normalizeRelativePath(logicalDir)
        if (normalized.isEmpty()) return ""
        remoteDirs[normalized]?.let { return it }
        if (!rule.encryptionEnabled || !rule.encryptFolderNames || folderNameKey == null) return normalized
        cache[normalized]?.let { return it }
        val slash = normalized.lastIndexOf('/')
        val parentLogical = if (slash < 0) "" else normalized.substring(0, slash)
        val segment = if (slash < 0) normalized else normalized.substring(slash + 1)
        val parentActual = actualRemoteDir(rule, parentLogical, remoteDirs, folderNameKey, cache)
        val token = encryptFolderSegment(segment, folderNameKey)
        val actual = if (parentActual.isEmpty()) token else "$parentActual/$token"
        cache[normalized] = actual
        return actual
    }

    /**
     * Actual remote path relative to the rule root for an upload/delete of
     * [logicalRelativePath]: prefers the path discovered in [listing] (so
     * existing legacy/token names are reused) and otherwise resolves the
     * encoded directory plus the remote file name.
     */
    private fun remotePathFor(
        rule: FolderRule,
        listing: RemoteListing,
        logicalRelativePath: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        dirCache: MutableMap<String, String>,
    ): String {
        listing.remotePaths[logicalRelativePath]?.let { return it }
        val dirPart = logicalRelativePath.substringBeforeLast('/', "")
        val baseName = logicalRelativePath.substringAfterLast('/')
        val actualDir = actualRemoteDir(rule, dirPart, listing.remoteDirs, folderNameKey, dirCache)
        return WebDavPaths.joinRelativePath(actualDir, remoteNameFor(baseName, rule, fileNameKey))
    }

    private fun displayRemoteDir(relativeDir: String): String =
        if (relativeDir.isEmpty()) "/" else relativeDir

    private fun listRemoteFiles(
        client: RemoteApi,
        rule: FolderRule,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        profile: ServerProfile? = null,
        rawEntriesOut: MutableMap<String, SyncListingEntry>? = null,
    ): RemoteListing {
        val files = mutableListOf<RemoteEntry>()
        val notes = mutableListOf<String>()
        val remotePaths = mutableMapOf<String, String>()
        val remoteDirs = mutableMapOf<String, String>()
        remoteDirs[""] = ""
        val seenDirs = mutableSetOf("")
        val seenFiles = mutableSetOf<String>()
        var malformedChecksumFiles = 0
        val weakCompatAllowed = rule.allowWeakServerEtags || profile?.allowWeakServerEtags == true
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add("" to "")
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        var ignoredPlaintext = 0
        while (queue.isNotEmpty()) {
            val (relativeDir, actualDir) = queue.removeFirst()
            if (relativeDir.count { it == '/' } >= MAX_REMOTE_DEPTH) {
                throw IOException("Remote folder is nested too deeply (more than $MAX_REMOTE_DEPTH levels)")
            }
            val requestedRemote = WebDavPaths.joinRelativePath(rootRemote, actualDir)
            val selfPath = client.decodedServerPath(requestedRemote).trimEnd('/')
            val missingWritableRoot = relativeDir.isEmpty() && actualDir.isEmpty() &&
                rule.mode != SyncMode.DOWNLOAD_ONLY
            val entries = try {
                client.list(requestedRemote)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (missingWritableRoot && e is HttpStatusException && e.code == 404) {
                    notes += "${rule.name}: remote folder did not exist yet and will be created after safety checks"
                    continue
                }
                throw e
            }
            // Fail closed on an empty/partial proxy or server listing that
            // omits the collection itself: never treat that as "no files".
            if (entries.none { it.decodedPath.trimEnd('/') == selfPath && it.isCollection }) {
                throw IOException(
                    "Remote listing for '${displayRemoteDir(relativeDir)}' is missing the folder entry " +
                        "(empty or partial PROPFIND response); sync stopped safely",
                )
            }
            for (entry in entries) {
                val entryPath = entry.decodedPath.trimEnd('/')
                // Exact comparison only: a child literally named like the
                // collection ("/photos/photos") must not be mistaken for it.
                if (entryPath == selfPath) continue
                val rawName = entry.fileName
                if (rawName.isEmpty()) continue
                if (!SafetyPaths.isSafeRelativePath(rawName)) {
                    val reason = unsafePathReason(rawName)
                    throw SafetyPathException(
                        reason,
                        "unsafe remote file/folder name rejected (${reason.name}); " +
                            "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                    )
                }
                // DAV-02 S5 token-first baseline snapshot: capture EVERY raw
                // server-relative entry the full PROPFIND reports, including
                // reserved engine names (trash/temp/backup) and hidden or
                // encrypted names, BEFORE local hidden/filter/decryption
                // projection. S2 merges REPORT entries by raw server path, so
                // reserved-name deltas/removals must find the same parent
                // hierarchy here instead of causing HIERARCHY_CONFLICT or
                // churn. The engine projection still filters reserved names
                // (isReservedRemoteName) before planning exactly as below.
                if (rawEntriesOut != null) {
                    val rawRelative = WebDavPaths.joinRelativePath(actualDir, rawName)
                    if (rawRelative.isNotEmpty()) {
                        rawEntriesOut[rawRelative] = SyncListingEntry(
                            relativePath = rawRelative,
                            isCollection = entry.isCollection,
                            size = entry.size,
                            etag = entry.etag,
                            lastModifiedEpochMs = entry.lastModifiedEpochMs,
                            lastModifiedRaw = null,
                            checksum = entry.checksum?.let { SyncListingChecksum.fromServerChecksum(it) },
                            checksumMalformed = entry.checksumMalformed,
                        )
                    }
                }
                // Reserved engine names (trash + temp/backup prefixes) are
                // never synced, even with includeHidden, and are filtered
                // before any name decryption or directory traversal.
                if (isReservedRemoteName(rawName)) continue
                if (rawName.startsWith(".") && !rule.includeHidden) continue
                if (entry.isCollection) {
                    val logicalName = when {
                        folderNameKey != null && EncryptedNames.isEncryptedFolderName(rawName) -> {
                            EncryptedNames.decryptFolderName(rawName, folderNameKey)
                                ?: throw IOException(
                                    "Remote listing failed: cannot decrypt encrypted folder name '$rawName' " +
                                        "in '${displayRemoteDir(relativeDir)}' — check the passphrase " +
                                        "or resolve the folder on the server",
                                )
                        }
                        else -> rawName
                    }
                    if (!SafetyPaths.isSafeSegment(logicalName)) {
                        val reason = unsafePathReason(logicalName)
                        throw SafetyPathException(
                            reason,
                            "unsafe remote folder name rejected (${reason.name}); " +
                                "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                        )
                    }
                    if (logicalName.startsWith(".") && !rule.includeHidden) continue
                    if (isReservedRemoteName(logicalName)) continue
                    val logicalPath = WebDavPaths.joinRelativePath(relativeDir, logicalName)
                    if (logicalPath in seenFiles) {
                        throw IOException(
                            "Remote folder contains a file and a folder with the same logical name " +
                                "'$logicalPath' — resolve it on the server first",
                        )
                    }
                    if (!seenDirs.add(logicalPath)) {
                        throw IOException(
                            "Remote folder contains two folders for the same logical name '$logicalPath' " +
                                "(e.g. plaintext and encrypted folder names) — resolve it on the server first",
                        )
                    }
                    val actualPath = WebDavPaths.joinRelativePath(actualDir, rawName)
                    remoteDirs[logicalPath] = actualPath
                    if (rule.recursive) queue.add(logicalPath to actualPath)
                } else {
                    if (rule.encryptionEnabled && !rawName.endsWith(".enc")) {
                        ignoredPlaintext++
                        continue
                    }
                    val logicalName = when {
                        rule.encryptionEnabled && fileNameKey != null -> {
                            val stem = rawName.dropLast(4)
                            EncryptedNames.decryptFileName(stem, fileNameKey)
                                ?: WebDavPaths.logicalFileName(rawName, true)
                        }
                        else -> WebDavPaths.logicalFileName(rawName, rule.encryptionEnabled)
                    }
                    if (!SafetyPaths.isSafeSegment(logicalName)) {
                        val reason = unsafePathReason(logicalName)
                        throw SafetyPathException(
                            reason,
                            "unsafe remote file name rejected (${reason.name}); " +
                                "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                        )
                    }
                    if (logicalName.startsWith(".") && !rule.includeHidden) continue
                    if (isReservedRemoteName(logicalName)) continue
                    val relativePath = WebDavPaths.joinRelativePath(relativeDir, logicalName)
                    if (relativePath in seenDirs) {
                        throw IOException(
                            "Remote folder contains a file and a folder with the same logical name " +
                                "'$relativePath' — resolve it on the server first",
                        )
                    }
                    if (!seenFiles.add(relativePath)) {
                        throw IOException(
                            "Remote folder contains two files for the same name '$relativePath' " +
                                "(e.g. plaintext and .enc, or legacy and encrypted names) — resolve it on the server first",
                        )
                    }
                    if (files.size >= MAX_REMOTE_FILES) {
                        throw IOException("Remote folder has too many files (limit $MAX_REMOTE_FILES)")
                    }
                    if (entry.checksumMalformed) malformedChecksumFiles++
                    files += RemoteEntry(
                        relativePath,
                        entry.size,
                        entry.lastModifiedEpochMs ?: 0L,
                        entry.etag,
                        entry.checksum,
                    )
                    remotePaths[relativePath] = WebDavPaths.joinRelativePath(actualDir, rawName)
                }
            }
            if (files.size > MAX_REMOTE_FILES) {
                throw IOException("Remote folder has too many files (limit $MAX_REMOTE_FILES)")
            }
        }
        if (ignoredPlaintext > 0) {
            notes += "${rule.name}: ignored $ignoredPlaintext remote file(s) without .enc (encryption is on for this rule)"
        }
        if (malformedChecksumFiles > 0) {
            notes += "${rule.name}: ignored malformed server checksum metadata for $malformedChecksumFiles file(s)"
        }
        // One per listing/run: warn before propagation stops safely on a
        // server that returns weak/missing/unusable file ETags.
        if (files.isNotEmpty() && !weakCompatAllowed &&
            (rule.propagateEdits || rule.propagateDeletions) &&
            files.any { file ->
                val tag = file.etag?.trim()
                tag.isNullOrEmpty() || !isStrongEtag(tag)
            }
        ) {
            notes += "${rule.name}: server returns weak/missing/unusable ETags; replace/delete propagation on this server " +
                "may stop safely until 'Allow weak/missing ETag servers' is enabled"
        }
        return RemoteListing(files, notes, remotePaths, remoteDirs)
    }

    // -- DAV-02 S5 opt-in RFC 6578 incremental listing flow -----------------

    private sealed interface ListingStateCommit {
        data class Replace(
            val state: SyncListingState,
            val encoded: String,
        ) : ListingStateCommit
    }

    private data class ListingResolution(
        val listing: RemoteListing,
        val stateCommit: ListingStateCommit? = null,
        val expectedIdentity: SyncListingIdentity? = null,
    )

    private sealed interface IncrementalAttemptOutcome {
        data class Success(
            val state: SyncListingState,
            val listing: RemoteListing,
        ) : IncrementalAttemptOutcome

        data class Fallback(val reason: String) : IncrementalAttemptOutcome

        data object ConfirmRemovals : IncrementalAttemptOutcome
    }

    /**
     * DAV-02 S5 listing boundary: exactly the existing full recursive
     * PROPFIND listing when the per-rule opt-in is off (default; no REPORT or
     * sync-token request/state changes). When enabled, applies the S2/S3
     * policy:
     * - no/invalid/stale/clock-rollback/level-mismatched listing state:
     *   token-first full PROPFIND baseline (token fetched BEFORE listing);
     * - current valid state: bounded incremental REPORT via the S2 pager,
     *   projected to the identical engine [RemoteListing] shape;
     * - any REPORT fallback (token-expired/limit/protocol/malformed/
     *   truncated/unsupported traversal), projection failure or removal
     *   confirmation: authoritative full PROPFIND for this run. On a clean,
     *   successful run a fresh token is captured token-first and the
     *   reconciled listing is built through the S2 helpers
     *   ([finishFullReconcile]/[confirmRemovalsWithFullListing] with the
     *   previous state, or [baselineFromFullListing] when no valid previous
     *   state exists) and committed atomically with the synced records at the
     *   normal commit point so the next run resumes incrementally. The old
     *   snapshot/token is retained when the run is aborted/paused/cancelled/
     *   error/safety-blocked, when the token fetch is unavailable/fails
     *   transiently, or when the fresh rule/identity/profile commit check
     *   rejects (changes replay next run);
     * - hard HTTP/network/auth errors propagate as normal rule errors, except
     *   that on a reconcile with an existing valid state a transient
     *   token-only failure lets the authoritative full listing proceed with
     *   the old state retained (auth failures 401/403 and cancellation
     *   still propagate; see [fullListingResolution]).
     * Notes are static/sanitized (never tokens or server paths).
     * A server profile that explicitly advertised `sync-collection` as
     * unsupported keeps the existing full listing path and old state/token
     * (no token/REPORT request is made).
     */
    private suspend fun resolveRemoteListing(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
    ): ListingResolution {
        if (!rule.useSyncCollection) {
            return ListingResolution(
                listing = listRemoteFiles(client, rule, fileNameKey, folderNameKey, profile),
            )
        }
        val expectedIdentity = SyncListingBinding.identityFor(rule, profile)
        val capability = profile.lastCapabilities?.syncCollectionSupported
        if (capability == false) {
            val listing = listRemoteFiles(client, rule, fileNameKey, folderNameKey, profile)
            val note = "${rule.name}: sync-collection is not advertised by the server; used full listing"
            return ListingResolution(
                listing = listing.copy(notes = listing.notes + note),
                expectedIdentity = expectedIdentity,
            )
        }
        val state = if (expectedIdentity != null) {
            deps.store.loadSyncListingState(rule.id)
        } else {
            null
        }
        val nowMs = deps.clock.now()
        val decision = if (expectedIdentity != null) {
            SyncListingPolicy.evaluateIncremental(
                state = state,
                nowMs = nowMs,
                recursive = rule.recursive,
                expectedIdentity = expectedIdentity,
            )
        } else {
            SyncListingIncrementalDecision(
                useIncremental = false,
                fallbackReason = SyncListingFallbackReason.NO_STATE,
                requiresFullReconcile = true,
            )
        }
        if (decision.useIncremental && state != null && expectedIdentity != null) {
            when (val outcome = attemptIncrementalListing(
                client = client,
                rule = rule,
                profile = profile,
                baseState = state,
                expectedIdentity = expectedIdentity,
                nowMs = nowMs,
                fileNameKey = fileNameKey,
                folderNameKey = folderNameKey,
            )) {
                is IncrementalAttemptOutcome.Success -> {
                    val encoded = SyncListingCodec.encode(outcome.state)
                    if (encoded != null) {
                        return ListingResolution(
                            listing = outcome.listing,
                            stateCommit = ListingStateCommit.Replace(outcome.state, encoded),
                            expectedIdentity = expectedIdentity,
                        )
                    }
                    val note = "${rule.name}: sync-collection incremental state too large; used full listing"
                    return fullListingResolution(
                        client = client,
                        rule = rule,
                        profile = profile,
                        fileNameKey = fileNameKey,
                        folderNameKey = folderNameKey,
                        expectedIdentity = expectedIdentity,
                        previousState = state,
                        confirmRemovals = false,
                        extraNote = note,
                    )
                }
                is IncrementalAttemptOutcome.Fallback -> {
                    val note = "${rule.name}: sync-collection incremental listing unavailable " +
                        "(${outcome.reason}); used full listing"
                    return fullListingResolution(
                        client = client,
                        rule = rule,
                        profile = profile,
                        fileNameKey = fileNameKey,
                        folderNameKey = folderNameKey,
                        expectedIdentity = expectedIdentity,
                        previousState = state,
                        confirmRemovals = false,
                        extraNote = note,
                    )
                }
                IncrementalAttemptOutcome.ConfirmRemovals -> {
                    val note = "${rule.name}: sync-collection removed members require full listing confirmation"
                    return fullListingResolution(
                        client = client,
                        rule = rule,
                        profile = profile,
                        fileNameKey = fileNameKey,
                        folderNameKey = folderNameKey,
                        expectedIdentity = expectedIdentity,
                        previousState = state,
                        confirmRemovals = true,
                        extraNote = note,
                    )
                }
            }
        }
        val reason = decision.fallbackReason
        val note = if (state != null && reason != null && reason != SyncListingFallbackReason.NO_STATE) {
            "${rule.name}: sync-collection full reconcile (${reason.name})"
        } else {
            null
        }
        return fullListingResolution(
            client = client,
            rule = rule,
            profile = profile,
            fileNameKey = fileNameKey,
            folderNameKey = folderNameKey,
            expectedIdentity = expectedIdentity,
            previousState = state,
            confirmRemovals = false,
            extraNote = note,
        )
    }

    /**
     * Attempts the opt-in incremental REPORT flow for a current valid
     * listing state: bounded paging (S2 pager), strict response validation,
     * removal confirmation signal, and snapshot-to-engine projection parity.
     * Never mutates persisted state; exceptions from hard HTTP/network/auth
     * errors propagate unchanged.
     */
    private suspend fun attemptIncrementalListing(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        baseState: SyncListingState,
        expectedIdentity: SyncListingIdentity,
        nowMs: Long,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
    ): IncrementalAttemptOutcome {
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val syncLevel = SyncLevel.forRecursive(rule.recursive)
        val limits = SyncListingLimits()
        val context = SyncListingMergeContext(
            nowMs = nowMs,
            requestPath = client.decodedServerPath(rootRemote),
            origin = SyncListingBinding.accountOriginFor(profile),
            initialSync = false,
            syncLevel = syncLevel,
            expectedRequestToken = baseState.syncToken,
            expectedIdentity = expectedIdentity,
            limits = limits,
        )
        var pager = when (val start = beginIncrementalPaging(baseState, context)) {
            is SyncListingPagingStart.Rejected ->
                return IncrementalAttemptOutcome.Fallback(start.result.error?.code?.name ?: "INVALID_STATE")
            is SyncListingPagingStart.Ready -> start.pager
        }
        var pageToken = baseState.syncToken
        while (true) {
            currentCoroutineContext().ensureActive()
            val report = try {
                client.reportSyncCollection(
                    remoteRelativePath = rootRemote,
                    syncToken = pageToken,
                    syncLevel = syncLevel,
                    limit = null,
                    initialSync = false,
                    limits = SyncCollectionLimits(),
                    origin = null,
                )
            } catch (e: HttpStatusException) {
                // S4 reports HTTP 404 as a hard error so S5 can run the
                // existing missing-root flow through the full listing path
                // (writable roots are created after safety checks; read-only
                // missing roots still fail there consistently).
                if (e.code == 404) {
                    return IncrementalAttemptOutcome.Fallback("MISSING_ROOT")
                }
                throw e
            }
            when (report) {
                is SyncCollectionReportResult.Fallback ->
                    return IncrementalAttemptOutcome.Fallback(report.reason.name)
                is SyncCollectionReportResult.Multistatus -> {
                    val response = report.response
                    if (response.requiresFallback || !response.ok) {
                        val reason = response.error?.code?.name ?: "UNSUPPORTED_TRAVERSAL"
                        return IncrementalAttemptOutcome.Fallback(reason)
                    }
                    when (val step = pager.addPage(response)) {
                        is SyncListingPagingStep.NeedMore -> {
                            pager = step.pager
                            pageToken = step.nextSyncToken
                        }
                        is SyncListingPagingStep.Completed -> {
                            val result = step.result
                            if (result.requiresRemovalConfirmation ||
                                result.outcome == SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED
                            ) {
                                return IncrementalAttemptOutcome.ConfirmRemovals
                            }
                            val newState = result.state
                            if (!result.complete || newState == null) {
                                return IncrementalAttemptOutcome.Fallback(
                                    result.error?.code?.name ?: "MERGE_FAILED",
                                )
                            }
                            val listing = try {
                                projectSyncListingState(
                                    state = newState,
                                    rule = rule,
                                    fileNameKey = fileNameKey,
                                    folderNameKey = folderNameKey,
                                    profile = profile,
                                )
                            } catch (_: SafetyPathException) {
                                return IncrementalAttemptOutcome.Fallback("PROJECTION_REJECTED")
                            } catch (_: IOException) {
                                return IncrementalAttemptOutcome.Fallback("PROJECTION_FAILED")
                            }
                            return IncrementalAttemptOutcome.Success(newState, listing)
                        }
                    }
                }
            }
        }
    }

    /**
     * Token-first authoritative full PROPFIND path used for initial
     * baselines, periodic/staleness/rollback/level/identity reconciliation and
     * REPORT fallbacks/removal confirmations. The sync token is fetched BEFORE
     * the recursive listing so concurrent changes after token capture replay
     * on the next incremental report.
     *
     * Persistence contract:
     * - A token is fetched only when a new baseline can be persisted
     *   ([expectedIdentity] non-null). A fresh token is required to persist;
     *   if the fetch returns [SyncTokenFetchResult.Unavailable] (404/
     *   400/403/405/... property/Depth rejected, malformed/oversize 207,
     *   missing/invalid token) the full listing still runs, no new state is
     *   persisted and a sanitized note is logged (an existing state/token is
     *   retained so changes replay next run).
     * - Hard token-fetch errors: on an initial baseline (no [previousState])
     *   all HTTP/network/IO errors propagate (token-first). With an existing
     *   valid [previousState] (fallback/confirmation/staleness reconcile), an
     *   auth failure (401/403) or cancellation still propagates; any
     *   other HTTP status (429/5xx/redirect/etc.) or IOException is treated as
     *   a transient token-only failure so the authoritative full listing
     *   proceeds with the old state retained and a sanitized note (if the
     *   listing itself fails, that normal error surfaces).
     * - On a fresh token + complete authoritative listing the new baseline is
     *   built via [baselineFromFullListing] (no previous state) or
     *   [finishFullReconcile]/[confirmRemovalsWithFullListing] (existing
     *   state; resets counters, validates identity/level/token and fails
     *   closed on clock rollback). It is only returned as an atomic
     *   [ListingStateCommit.Replace] and the caller commits it together with
     *   synced records at the normal commit point. Encoding/validation
     *   failure or clock rollback leaves the old state/token intact and logs
     *   a static note.
     */
    private suspend fun fullListingResolution(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        expectedIdentity: SyncListingIdentity?,
        previousState: SyncListingState?,
        confirmRemovals: Boolean,
        extraNote: String?,
    ): ListingResolution {
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val notes = ArrayList<String>()
        if (extraNote != null) notes += extraNote
        val token = if (expectedIdentity != null) {
            fetchTokenForFullListing(
                client = client,
                rootRemote = rootRemote,
                ruleName = rule.name,
                hasPreviousState = previousState != null,
                notes = notes,
            )
        } else {
            null
        }
        val rawEntries = LinkedHashMap<String, SyncListingEntry>()
        val listing = listRemoteFiles(
            client, rule, fileNameKey, folderNameKey, profile, rawEntriesOut = rawEntries,
        )
        var commit: ListingStateCommit? = null
        if (token != null && expectedIdentity != null) {
            val fullListing = rawEntries.values.toList()
            val nowMs = deps.clock.now()
            val result = when {
                previousState != null && confirmRemovals -> confirmRemovalsWithFullListing(
                    previous = previousState,
                    fullListing = fullListing,
                    syncToken = token,
                    nowMs = nowMs,
                    expectedIdentity = expectedIdentity,
                )
                previousState != null -> finishFullReconcile(
                    previous = previousState,
                    fullListing = fullListing,
                    syncToken = token,
                    nowMs = nowMs,
                    expectedIdentity = expectedIdentity,
                    syncLevel = SyncLevel.forRecursive(rule.recursive),
                )
                else -> baselineFromFullListing(
                    identity = expectedIdentity,
                    fullListing = fullListing,
                    syncToken = token,
                    nowMs = nowMs,
                    syncLevel = SyncLevel.forRecursive(rule.recursive),
                )
            }
            val state = result.state
            if (result.commitAllowed && state != null) {
                val encoded = SyncListingCodec.encode(state)
                if (encoded != null) {
                    commit = ListingStateCommit.Replace(state, encoded)
                } else {
                    notes += "${rule.name}: sync-collection baseline state not saved (SNAPSHOT_TOO_LARGE)"
                }
            } else {
                val code = result.error?.code?.name ?: "INVALID_STATE"
                notes += "${rule.name}: sync-collection baseline state not saved ($code)"
            }
        }
        return ListingResolution(
            listing = if (notes.isEmpty()) listing else listing.copy(notes = listing.notes + notes),
            stateCommit = commit,
            expectedIdentity = expectedIdentity,
        )
    }

    /**
     * Fetches the token-first baseline token for [fullListingResolution].
     * Unavailable results and (only when an existing valid state can be
     * retained) transient token-only IOException/HTTP failures are recorded
     * as static sanitized notes and return null; auth failures (401/403),
     * cancellation and initial-baseline hard failures propagate.
     */
    private suspend fun fetchTokenForFullListing(
        client: RemoteApi,
        rootRemote: String,
        ruleName: String,
        hasPreviousState: Boolean,
        notes: MutableList<String>,
    ): String? {
        val result = try {
            client.fetchSyncToken(rootRemote)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            if (hasPreviousState && e.code !in TOKEN_FETCH_AUTH_HTTP_CODES) {
                notes += "${ruleName}: sync-collection sync token fetch failed (HTTP ${e.code}); " +
                    "previous listing state retained and full listing used"
                return null
            }
            throw e
        } catch (e: IOException) {
            if (hasPreviousState) {
                notes += "${ruleName}: sync-collection sync token fetch failed; " +
                    "previous listing state retained and full listing used"
                return null
            }
            throw e
        }
        return when (result) {
            is SyncTokenFetchResult.Available -> result.token
            is SyncTokenFetchResult.Unavailable -> {
                notes += if (hasPreviousState) {
                    "${ruleName}: sync-collection sync token unavailable (${result.reason.name}); " +
                        "previous listing state retained and full listing used"
                } else {
                    "${ruleName}: sync-collection sync token unavailable; full listing used"
                }
                null
            }
        }
    }

    /**
     * Projects a raw persisted sync-listing snapshot to the engine's logical
     * [RemoteListing] using the exact same reserved-name, hidden, encrypted
     * file/folder name, collision, directory traversal, malformed-checksum
     * and weak-ETag note transforms as [listRemoteFiles]. Any projection
     * anomaly throws the same safe/hard error; callers fall back to full
     * PROPFIND rather than risk omissions.
     */
    private fun projectSyncListingState(
        state: SyncListingState,
        rule: FolderRule,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        profile: ServerProfile?,
    ): RemoteListing {
        val files = mutableListOf<RemoteEntry>()
        val notes = mutableListOf<String>()
        val remotePaths = mutableMapOf<String, String>()
        val remoteDirs = mutableMapOf<String, String>()
        remoteDirs[""] = ""
        val seenDirs = mutableSetOf("")
        val seenFiles = mutableSetOf<String>()
        var malformedChecksumFiles = 0
        var ignoredPlaintext = 0
        val weakCompatAllowed = rule.allowWeakServerEtags || profile?.allowWeakServerEtags == true
        val childrenByParent = HashMap<String, MutableList<SyncListingEntry>>()
        for (entry in state.entries) {
            val parent = entry.relativePath.substringBeforeLast('/', "")
            childrenByParent.getOrPut(parent) { ArrayList() } += entry
        }
        for (children in childrenByParent.values) children.sortBy { it.relativePath }
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add("" to "")
        while (queue.isNotEmpty()) {
            val (relativeDir, actualDir) = queue.removeFirst()
            if (relativeDir.count { it == '/' } >= MAX_REMOTE_DEPTH) {
                throw IOException("Remote folder is nested too deeply (more than $MAX_REMOTE_DEPTH levels)")
            }
            val entries = childrenByParent[actualDir] ?: continue
            for (entry in entries) {
                val rawName = entry.fileName
                if (rawName.isEmpty()) continue
                if (!SafetyPaths.isSafeRelativePath(rawName)) {
                    val reason = unsafePathReason(rawName)
                    throw SafetyPathException(
                        reason,
                        "unsafe remote file/folder name rejected (${reason.name}); " +
                            "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                    )
                }
                if (isReservedRemoteName(rawName)) continue
                if (rawName.startsWith(".") && !rule.includeHidden) continue
                if (entry.isCollection) {
                    val logicalName = when {
                        folderNameKey != null && EncryptedNames.isEncryptedFolderName(rawName) -> {
                            EncryptedNames.decryptFolderName(rawName, folderNameKey)
                                ?: throw IOException(
                                    "Remote listing failed: cannot decrypt encrypted folder name '$rawName' " +
                                        "in '${displayRemoteDir(relativeDir)}' — check the passphrase " +
                                        "or resolve the folder on the server",
                                )
                        }
                        else -> rawName
                    }
                    if (!SafetyPaths.isSafeSegment(logicalName)) {
                        val reason = unsafePathReason(logicalName)
                        throw SafetyPathException(
                            reason,
                            "unsafe remote folder name rejected (${reason.name}); " +
                                "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                        )
                    }
                    if (logicalName.startsWith(".") && !rule.includeHidden) continue
                    if (isReservedRemoteName(logicalName)) continue
                    val logicalPath = WebDavPaths.joinRelativePath(relativeDir, logicalName)
                    if (logicalPath in seenFiles) {
                        throw IOException(
                            "Remote folder contains a file and a folder with the same logical name " +
                                "'$logicalPath' — resolve it on the server first",
                        )
                    }
                    if (!seenDirs.add(logicalPath)) {
                        throw IOException(
                            "Remote folder contains two folders for the same logical name '$logicalPath' " +
                                "(e.g. plaintext and encrypted folder names) — resolve it on the server first",
                        )
                    }
                    val actualPath = WebDavPaths.joinRelativePath(actualDir, rawName)
                    remoteDirs[logicalPath] = actualPath
                    if (rule.recursive) queue.add(logicalPath to actualPath)
                } else {
                    if (rule.encryptionEnabled && !rawName.endsWith(".enc")) {
                        ignoredPlaintext++
                        continue
                    }
                    val logicalName = when {
                        rule.encryptionEnabled && fileNameKey != null -> {
                            val stem = rawName.dropLast(4)
                            EncryptedNames.decryptFileName(stem, fileNameKey)
                                ?: WebDavPaths.logicalFileName(rawName, true)
                        }
                        else -> WebDavPaths.logicalFileName(rawName, rule.encryptionEnabled)
                    }
                    if (!SafetyPaths.isSafeSegment(logicalName)) {
                        val reason = unsafePathReason(logicalName)
                        throw SafetyPathException(
                            reason,
                            "unsafe remote file name rejected (${reason.name}); " +
                                "rename or remove it on the server (path/root safety cannot be confirmed or bypassed)",
                        )
                    }
                    if (logicalName.startsWith(".") && !rule.includeHidden) continue
                    if (isReservedRemoteName(logicalName)) continue
                    val relativePath = WebDavPaths.joinRelativePath(relativeDir, logicalName)
                    if (relativePath in seenDirs) {
                        throw IOException(
                            "Remote folder contains a file and a folder with the same logical name " +
                                "'$relativePath' — resolve it on the server first",
                        )
                    }
                    if (!seenFiles.add(relativePath)) {
                        throw IOException(
                            "Remote folder contains two files for the same name '$relativePath' " +
                                "(e.g. plaintext and .enc, or legacy and encrypted names) — resolve it on the server first",
                        )
                    }
                    if (files.size >= MAX_REMOTE_FILES) {
                        throw IOException("Remote folder has too many files (limit $MAX_REMOTE_FILES)")
                    }
                    if (entry.checksumMalformed) malformedChecksumFiles++
                    files += RemoteEntry(
                        relativePath,
                        entry.size,
                        entry.lastModifiedEpochMs ?: 0L,
                        entry.etag,
                        entry.checksum?.toServerChecksum(),
                    )
                    remotePaths[relativePath] = WebDavPaths.joinRelativePath(actualDir, rawName)
                }
            }
            if (files.size > MAX_REMOTE_FILES) {
                throw IOException("Remote folder has too many files (limit $MAX_REMOTE_FILES)")
            }
        }
        if (ignoredPlaintext > 0) {
            notes += "${rule.name}: ignored $ignoredPlaintext remote file(s) without .enc (encryption is on for this rule)"
        }
        if (malformedChecksumFiles > 0) {
            notes += "${rule.name}: ignored malformed server checksum metadata for $malformedChecksumFiles file(s)"
        }
        if (files.isNotEmpty() && !weakCompatAllowed &&
            (rule.propagateEdits || rule.propagateDeletions) &&
            files.any { file ->
                val tag = file.etag?.trim()
                tag.isNullOrEmpty() || !isStrongEtag(tag)
            }
        ) {
            notes += "${rule.name}: server returns weak/missing/unusable ETags; replace/delete propagation on this server " +
                "may stop safely until 'Allow weak/missing ETag servers' is enabled"
        }
        return RemoteListing(files, notes, remotePaths, remoteDirs)
    }

    // -- transfers -----------------------------------------------------------

    private data class UploadOutcome(
        val remoteSize: Long,
        val localSize: Long,
        val localModified: Long,
        val remoteEtag: String? = null,
        val remoteModified: Long? = null,
        val paddingSkipped: Boolean = false,
        val localHash: String? = null,
        val checksumVerified: Boolean = false,
        val ambiguousRecovery: Boolean = false,
    )

    /**
     * A post-PUT server checksum mismatch occurred after the server may have
     * stored a corrupt/mismatched object. Carries the expected wire size so
     * the engine can persist a protection marker for the next run instead of
     * silently baselining it.
     */
    private class UploadIntegrityException(
        message: String,
        val remoteSize: Long? = null,
    ) : IOException(message)

    /**
     * Builds the persistent integrity-failure record for [relativePath]. The
     * marker keeps the old baseline fields when present (local hash etc.) but
     * is flagged [SyncedFileRecord.integrityMismatch] so Planner never treats
     * the path as synced or baselines it; the corrupt remote is NOT deleted
     * here (it may be another device's object or need user resolution).
     */
    private fun integrityMarkerRecord(
        rule: FolderRule,
        relativePath: String,
        local: LocalFile?,
        existing: SyncedFileRecord?,
        remoteSize: Long?,
        now: Long,
    ): SyncedFileRecord? {
        val safeRemoteSize = remoteSize?.takeIf { it >= 0L }
        if (existing != null) {
            return existing.copy(
                ruleId = rule.id,
                relativePath = relativePath,
                syncedAtEpochMs = now,
                direction = existing.direction,
                localUri = local?.node?.uri ?: existing.localUri,
                localSize = local?.size ?: existing.localSize,
                localModified = local?.lastModified ?: existing.localModified,
                remoteSize = safeRemoteSize ?: existing.remoteSize,
                tombstone = false,
                integrityMismatch = true,
            )
        }
        if (local == null) return null
        return SyncedFileRecord(
            localUri = local.node.uri,
            ruleId = rule.id,
            relativePath = relativePath,
            syncedAtEpochMs = now,
            direction = "UPLOAD",
            localSize = local.size,
            localModified = local.lastModified,
            remoteSize = safeRemoteSize ?: local.size,
            tombstone = false,
            remoteModified = 0L,
            remoteEtag = null,
            localHash = null,
            integrityMismatch = true,
        )
    }

    /**
     * Ensures [remoteDir] exists remotely once per rule run, tracked in
     * [ensured].
     *
     * Concurrency note (ARCH-03 B2/C-D): the `normalized in ensured` check,
     * remote MKCOL and `ensured += normalized` span separate guarded
     * [RuleRunSet] operations and are NOT atomic across calls. B2 is
     * sequential (and checks are idempotent); Slice C/D parallel uploads/
     * deletes must coordinate remote directory creation per rule/directory
     * (external lock or single-flight helper).
     */
    private fun ensureRemoteDir(client: RemoteApi, remoteDir: String, ensured: MutableSet<String>) {
        // Preserve segment whitespace: this path is derived from real folder
        // names (only the user-entered rule root is trimmed by callers).
        val normalized = WebDavPaths.normalizeRelativePath(remoteDir)
        if (normalized.isEmpty() || normalized in ensured) return
        client.ensureCollection(normalized)
        ensured += normalized
    }

    /** Remote base name for an upload; encrypted when the rule asks for hidden names. */
    private fun remoteNameFor(baseName: String, rule: FolderRule, fileNameKey: SecretKey?): String {
        if (!rule.encryptionEnabled) return baseName
        val stem = if (rule.encryptFilenames && fileNameKey != null) {
            EncryptedNames.encryptFileName(baseName, fileNameKey)
        } else {
            baseName
        }
        return "$stem.enc"
    }

    /**
     * PUT with one safe recovery attempt: if the request failed ambiguously
     * (timeout/connection reset/5xx) a HEAD probe checks whether the object
     * arrived anyway and has exactly the expected size. Explicit HTTP
     * failures such as 412 (another device's file) are never recovered.
     */
    private data class PutAttemptOutcome(
        val checksum: ServerChecksum?,
        val checksumVerified: Boolean = false,
        val ambiguousRecovery: Boolean = false,
    )

    private suspend fun putWithRecovery(
        client: RemoteApi,
        remotePath: String,
        body: RequestBody,
        expectedRemoteSize: Long,
        baseName: String,
        uploadedHash: () -> String?,
        onProgress: ((Long) -> Unit)? = null,
        wireChecksumLookup: (ChecksumAlgorithm) -> String? = { null },
        verifyRemoteContent: Boolean = false,
    ): PutAttemptOutcome {
        try {
            val checksum = if (onProgress != null) {
                client.putWithProgressAndChecksum(remotePath, body, onProgress)
            } else {
                client.putWithChecksum(remotePath, body)
            }
            return PutAttemptOutcome(checksum)
        } catch (e: Exception) {
            if (!isAmbiguousUploadFailure(e)) throw e
            val head = runCatching { client.head(remotePath) }.getOrNull()
            if (head is HeadResult.Size && head.bytes == expectedRemoteSize) {
                // A size match proves only length, not bytes. Prefer a HEAD
                // Digest checksum when the server provides one; otherwise
                // require the digest of the bytes actually offered to the PUT
                // (fail closed instead of trusting a post-upload re-read).
                val headChecksum = head.checksum
                if (headChecksum != null) {
                    verifyUploadWireChecksum(
                        headChecksum, baseName, wireChecksumLookup, expectedRemoteSize,
                    )
                    return PutAttemptOutcome(null, checksumVerified = true, ambiguousRecovery = true)
                }
                if (uploadedHash() == null) {
                    throw IOException("cannot confirm uploaded content hash after recovery: $baseName")
                }
                if (verifyRemoteContent) {
                    currentCoroutineContext().ensureActive()
                    verifyRemoteContentMatchesWireHash(
                        client = client,
                        remotePath = remotePath,
                        label = baseName,
                        expectedWireSha256Raw = wireChecksumLookup(ChecksumAlgorithm.SHA256),
                        expectedRemoteSize = expectedRemoteSize,
                        expectedEtag = null,
                        checksums = emptyList(),
                        action = "ambiguous PUT recovery",
                    )
                }
                return PutAttemptOutcome(null, checksumVerified = false, ambiguousRecovery = true)
            }
            throw e
        }
    }

    /**
     * Verifies a PUT/HEAD response checksum against the uploaded wire bytes.
     * Returns true only when a checksum was present and matched; null means no
     * server checksum was offered (reported as checksumVerified=false).
     */
    private fun verifyUploadWireChecksum(
        checksum: ServerChecksum?,
        baseName: String,
        lookup: (ChecksumAlgorithm) -> String?,
        remoteSize: Long? = null,
    ): Boolean {
        if (checksum == null) return false
        val normalized = Checksum.normalize(checksum)
            ?: throw IOException("upload checksum verification failed for $baseName (malformed server checksum)")
        val actual = lookup(normalized.algorithm)
            ?: throw IOException("upload checksum could not be verified for $baseName (${normalized.algorithm.id})")
        val expectedBytes = normalized.hexDigest.toByteArray(Charsets.US_ASCII)
        val actualBytes = actual.lowercase(Locale.US).toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
            throw UploadIntegrityException(
                "upload checksum mismatch for $baseName (${normalized.algorithm.id})",
                remoteSize,
            )
        }
        return true
    }

    private fun isAmbiguousUploadFailure(e: Exception): Boolean {
        if (e is HttpStatusException) {
            // 207 (per-resource multistatus failure) and 507 (insufficient
            // storage quota) are explicit rejections. Every non-retryable 4xx
            // except 408 Request Timeout is also explicit; 408/other 5xx stay
            // ambiguous.
            if (e.code == 207 || e.code == 507) return false
            if (e.code in 400..499 && e.code != 408) return false
            return true
        }
        val message = e.message ?: return true
        // Legacy fallback for non-HttpStatusException wrappers/fakes: all 4xx
        // except 408 plus 207 count as explicit failures, matched as
        // " 417", "(417)" or "HTTP 417".
        val explicitCodes = (400..499).filter { it != 408 } + 207
        return explicitCodes.none { code ->
            message.contains(" $code") || message.contains("($code)") || message.contains("HTTP $code")
        }
    }

    private suspend fun uploadFile(
        client: RemoteApi,
        rule: FolderRule,
        local: LocalFile,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        listing: RemoteListing,
        remoteDirCache: MutableMap<String, String>,
        ensuredDirs: MutableSet<String>,
        replaceEtag: String? = null,
        disableDepth0Stat: Boolean = false,
        onProgress: ((Long) -> Unit)? = null,
        verifyRemoteContent: Boolean = false,
    ): UploadOutcome {
        val dirPart = local.relativePath.substringBeforeLast('/', "")
        val baseName = local.relativePath.substringAfterLast('/')
        val relativeRemote = remotePathFor(
            rule, listing, local.relativePath, fileNameKey, folderNameKey, remoteDirCache,
        )
        val actualDir = actualRemoteDir(
            rule, dirPart, listing.remoteDirs, folderNameKey, remoteDirCache,
        )
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val remoteDir = WebDavPaths.joinRelativePath(rootRemote, actualDir)
        ensureRemoteDir(client, remoteDir, ensuredDirs)
        val remotePath = WebDavPaths.joinRelativePath(rootRemote, relativeRemote)

        // Encrypted uploads always spool (known ciphertext length + snapshot);
        // plain uploads spool only when the provider does not report a size.
        val expectedRemoteSize: Long
        val paddingSkipped = rule.encryptionEnabled && rule.padEncryptedSizes &&
            local.size !in 0L..FileCrypto.MAX_PLAIN_SIZE
        val strongReplaceEtag = strongEtagOrNull(replaceEtag)
        var uploadedHash: String? = null
        var checksumVerified = false
        var ambiguousRecovery = false
        if (rule.encryptionEnabled || local.size < 0) {
            val tmp: File = deps.fs.spoolFile("wds-upload-", if (rule.encryptionEnabled) ".enc" else ".bin")
            try {
                val input = deps.fs.openInput(local.node)
                    ?: throw IOException("Cannot open ${local.relativePath}")
                val digest = MessageDigest.getInstance("SHA-256")
                val digestInput = DigestInputStream(input, digest)
                if (rule.encryptionEnabled) {
                    val padSizes = rule.padEncryptedSizes && local.size in 0L..FileCrypto.MAX_PLAIN_SIZE
                    digestInput.use { inp ->
                        tmp.outputStream().use { out ->
                            if (padSizes) {
                                FileCrypto.encryptPadded(inp, out, passphrase, local.size)
                            } else {
                                FileCrypto.encrypt(inp, out, passphrase)
                            }
                        }
                    }
                } else {
                    digestInput.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out) } }
                }
                uploadedHash = ContentHash.hex(digest.digest())
                expectedRemoteSize = tmp.length()
                val tmpBody = tmp.asRequestBody("application/octet-stream".toMediaTypeOrNull())
                // Progress totals use plaintext sizes. Encrypted uploads send a
                // larger ciphertext stream; map wire bytes proportionally onto
                // the plaintext total so progress never over-reports or reaches
                // 100% prematurely.
                val progressSink: ((Long) -> Unit)? = onProgress?.let { callback ->
                    val plainTotal = if (rule.encryptionEnabled) local.size.takeIf { it >= 0L } else null
                    if (plainTotal != null && expectedRemoteSize > 0L) {
                        { wireBytes ->
                            val clampedWire = wireBytes.coerceIn(0L, expectedRemoteSize)
                            val mapped = ((clampedWire.toDouble() / expectedRemoteSize.toDouble()) *
                                plainTotal.toDouble()).toLong().coerceIn(0L, plainTotal)
                            callback(mapped)
                        }
                    } else {
                        callback
                    }
                }
                val wireChecksumLookup: (ChecksumAlgorithm) -> String? = { algorithm ->
                    runCatching {
                        tmp.inputStream().use { inputStream ->
                            Checksum.digestHex(algorithm, inputStream)
                        }
                    }.getOrNull()
                }
                var responseChecksum: ServerChecksum? = null
                if (strongReplaceEtag != null) {
                    val result = if (progressSink != null) {
                        client.putReplaceWithProgressAndChecksum(
                            remotePath, tmpBody, strongReplaceEtag, progressSink,
                        )
                    } else {
                        client.putReplaceWithChecksum(remotePath, tmpBody, strongReplaceEtag)
                    }
                    if (!result.success) {
                        throw IOException("remote file changed since listing (412) — upload not replaced")
                    }
                    responseChecksum = result.checksum
                    checksumVerified = verifyUploadWireChecksum(
                        responseChecksum, baseName, wireChecksumLookup, expectedRemoteSize,
                    )
                } else {
                    val putOutcome = putWithRecovery(
                        client, remotePath, tmpBody, expectedRemoteSize, baseName,
                        uploadedHash = { uploadedHash },
                        onProgress = progressSink,
                        wireChecksumLookup = wireChecksumLookup,
                        verifyRemoteContent = verifyRemoteContent,
                    )
                    responseChecksum = putOutcome.checksum
                    ambiguousRecovery = putOutcome.ambiguousRecovery
                    checksumVerified = putOutcome.checksumVerified ||
                        verifyUploadWireChecksum(
                            responseChecksum, baseName, wireChecksumLookup, expectedRemoteSize,
                        )
                }
            } finally {
                tmp.delete()
            }
        } else {
            expectedRemoteSize = local.size
            val wireDigests = Checksum.DigestSet()
            var bodyHash: String? = null
            val body = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
                override fun contentLength(): Long = local.size
                override fun writeTo(sink: BufferedSink) {
                    val input = deps.fs.openInput(local.node)
                        ?: throw IOException("Cannot open ${local.relativePath}")
                    wireDigests.reset()
                    bodyHash = null
                    val out = sink.outputStream()
                    val buffer = ByteArray(64 * 1024)
                    input.use { inp ->
                        while (true) {
                            val n = inp.read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                wireDigests.update(buffer, 0, n)
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                    // Only publish digests after the full copy completes; a
                    // partial failed write must never be mistaken for a hash.
                    wireDigests.complete()
                    bodyHash = wireDigests.hex(ChecksumAlgorithm.SHA256)
                }
            }
            val wireChecksumLookup: (ChecksumAlgorithm) -> String? = { algorithm ->
                if (bodyHash != null) wireDigests.hex(algorithm) else null
            }
            var responseChecksum: ServerChecksum? = null
            if (strongReplaceEtag != null) {
                val result = if (onProgress != null) {
                    client.putReplaceWithProgressAndChecksum(
                        remotePath, body, strongReplaceEtag, onProgress,
                    )
                } else {
                    client.putReplaceWithChecksum(remotePath, body, strongReplaceEtag)
                }
                if (!result.success) {
                    throw IOException("remote file changed since listing (412) — upload not replaced")
                }
                responseChecksum = result.checksum
                checksumVerified = verifyUploadWireChecksum(
                    responseChecksum, baseName, wireChecksumLookup, expectedRemoteSize,
                )
            } else {
                val putOutcome = putWithRecovery(
                    client, remotePath, body, expectedRemoteSize, baseName,
                    uploadedHash = { bodyHash },
                    onProgress = onProgress,
                    wireChecksumLookup = wireChecksumLookup,
                    verifyRemoteContent = verifyRemoteContent,
                )
                responseChecksum = putOutcome.checksum
                ambiguousRecovery = putOutcome.ambiguousRecovery
                checksumVerified = putOutcome.checksumVerified ||
                    verifyUploadWireChecksum(
                        responseChecksum, baseName, wireChecksumLookup, expectedRemoteSize,
                    )
            }
            uploadedHash = bodyHash
        }

        // Verify after PUT. A mismatch must not be recorded as synced; the
        // remote object is deliberately NOT deleted (it may be another
        // device's complete copy).
        when (val head = client.head(remotePath)) {
            is HeadResult.Size -> if (head.bytes != expectedRemoteSize) {
                // Size mismatch already makes the next planner run detect a
                // conflict (different known sizes); unlike a checksum
                // mismatch it cannot look like a same-size in-sync baseline,
                // so keep the legacy no-record failure behavior.
                throw IOException(
                    "upload verification failed (remote ${head.bytes}, expected $expectedRemoteSize)",
                )
            }
            is HeadResult.Encoded -> Unit // size untrusted but object is there
            is HeadResult.Unsupported -> Unit // HEAD not supported / no Content-Length
            is HeadResult.Failed -> throw IOException("upload verification failed (${head.reason})")
        }

        // Capture the post-upload remote baseline (best effort): without it a
        // same-size remote edit could be mistaken for unchanged next run.
        // DAV-13 preset may skip Depth-0 stat; the next listing provides the
        // baseline instead.
        val stat = if (disableDepth0Stat) {
            null
        } else {
            try {
                client.stat(remotePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                null
            }
        }
        val baseline = stat?.takeIf { it.size == null || it.size == expectedRemoteSize }

        // Stat the local file again: a changed-during-upload file must never
        // be recorded against remote content that came from the older bytes
        // (applies to encrypted/spooled uploads too). Record the pre-upload
        // snapshot fingerprint so delete-after-sync stays safe.
        val after = deps.fs.single(local.node.uri)
        if (after == null || !after.exists()) {
            throw IOException("file disappeared during upload: ${local.relativePath}")
        }
        val sizeSame = local.size < 0 || after.size == local.size
        val mtimeSame = local.lastModified <= 0 || after.lastModified <= 0 ||
            local.lastModified == after.lastModified
        if (!sizeSame || !mtimeSame) {
            throw IOException("file changed during upload: ${local.relativePath}")
        }
        return UploadOutcome(
            remoteSize = expectedRemoteSize,
            localSize = local.size,
            localModified = if (local.lastModified > 0) local.lastModified else after.lastModified,
            remoteEtag = baseline?.etag,
            remoteModified = baseline?.lastModifiedEpochMs,
            paddingSkipped = paddingSkipped,
            localHash = uploadedHash,
            checksumVerified = checksumVerified,
            ambiguousRecovery = ambiguousRecovery,
        )
    }

    private data class DownloadedFile(
        val uri: String,
        val localSize: Long,
        val localModified: Long,
        /**
         * Synced-record remote size baseline: known listing/wire size, or the
         * local size fallback when the server omitted the size. Always
         * non-negative to preserve the [SyncedFileRecord] invariant
         * (ConfigArchive validation, Planner/expiry/resume semantics).
         */
        val remoteSize: Long,
        /** Diagnostics/metrics wire bytes; -1 only when genuinely unknown. */
        val wireBytes: Long = -1L,
        val localHash: String? = null,
        val checksumVerified: Boolean = false,
        val resumeUsed: Boolean = false,
    )

    /**
     * Record baseline size for a downloaded file. Treats missing/negative
     * listing sizes as unknown and keeps the historical local-size fallback so
     * records remain non-negative and archive/Planner behavior stays
     * backwards-compatible.
     */
    private fun effectiveRecordRemoteSize(
        expectedRemoteSize: Long?,
        localSize: Long,
    ): Long {
        val expected = expectedRemoteSize?.takeIf { it >= 0L }
        return expected ?: localSize
    }

    /**
     * Known remote wire size for diagnostics/metrics on a completed download.
     * Plain unencrypted files may use the known local plaintext size; encrypted
     * downloads never report plaintext bytes as wire bytes (unknown stays -1).
     */
    private fun effectiveDownloadWireBytes(
        rule: FolderRule,
        expectedRemoteSize: Long?,
        localSize: Long,
    ): Long {
        val expected = expectedRemoteSize?.takeIf { it >= 0L }
        if (expected != null) return expected
        return if (rule.encryptionEnabled) -1L else localSize
    }

    private data class WriteAttempt(val written: Long, val sourceError: IOException? = null)

    private data class TempRef(val node: FsNode, val uri: String)

    /** Strong entity-tag: a non-empty quoted `"..."` value (not weak/bare/`*`). */
    private fun isStrongEtag(etag: String?): Boolean {
        val value = etag?.trim() ?: return false
        return value.length >= 3 &&
            value.startsWith("\"") &&
            value.endsWith("\"") &&
            value.indexOf('"', 1) == value.length - 1
    }

    /** Only strong quoted ETags may be sent in If-Match/If-Range preconditions. */
    private fun strongEtagOrNull(etag: String?): String? =
        etag?.trim()?.takeIf { isStrongEtag(it) }

    private data class VerifiedResumePair(
        val metadata: ResumeSidecar.Metadata,
        val digest: ResumeSidecar.DigestAccumulator,
    )

    private fun resolveResumeAuthKey(): ByteArray? {
        val raw = try {
            deps.resumeKeyProvider.key()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return ResumeAuth.sanitizeKey(raw)
    }

    private fun readResumeSidecarBytes(node: FsNode): ByteArray? {
        val reported = runCatching { node.size }.getOrDefault(-1L)
        if (reported > ResumeSidecar.MAX_BYTES) return null
        val input = try {
            deps.fs.openInput(node)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            input.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(256)
                while (true) {
                    val n = inp.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        if (out.size() + n > ResumeSidecar.MAX_BYTES) return null
                        out.write(buffer, 0, n)
                    }
                }
                out.toByteArray()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * SYNC-03: verifies a cross-run temp/sidecar pair before any splice or
     * append. The sidecar must decode as authentic v2 metadata (valid HMAC,
     * matching strong ETag/size/encrypted flag/file binding), the temp's
     * reported/streamed byte count must equal the sidecar's exact received
     * count, and the streaming SHA-256 over those wire bytes must match
     * constant-time. Any mismatch, legacy v1/invalid sidecar, missing/wrong
     * key or I/O failure returns null so the caller discards both files and
     * restarts a full download.
     */
    private suspend fun verifyResumePair(
        temp: FsNode,
        sidecar: FsNode,
        expectedTempName: String,
        expectedSidecarName: String,
        expectedSize: Long,
        expectedEtag: String,
        encrypted: Boolean,
        expectedBinding: String,
        key: ByteArray?,
        nowMs: Long,
    ): VerifiedResumePair? {
        if (key == null) return null
        if (!temp.exists() || !temp.isFile || temp.name != expectedTempName) return null
        if (!sidecar.exists() || !sidecar.isFile || sidecar.name != expectedSidecarName) return null
        val bytes = readResumeSidecarBytes(sidecar) ?: return null
        val metadata = when (val decoded = ResumeSidecar.decode(bytes, key)) {
            is ResumeSidecar.DecodeResult.Valid -> decoded.metadata
            is ResumeSidecar.DecodeResult.Invalid -> return null
        }
        if (metadata.expectedSize != expectedSize || metadata.etag != expectedEtag ||
            metadata.encrypted != encrypted || metadata.bindingId != expectedBinding
        ) {
            return null
        }
        if (metadata.receivedBytes <= 0L || metadata.receivedBytes > expectedSize) return null
        val reportedTempSize = runCatching { temp.size }.getOrDefault(-1L)
        if (reportedTempSize >= 0L && reportedTempSize != metadata.receivedBytes) return null
        val tempModified = temp.lastModified
        val sidecarModified = sidecar.lastModified
        if (tempModified <= 0L || sidecarModified <= 0L) return null
        val age = nowMs - maxOf(tempModified, sidecarModified)
        if (age > MAX_RESUME_AGE_MS) return null
        val context = currentCoroutineContext()
        val input = try {
            deps.fs.openInput(temp)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        val digest = try {
            input.use {
                ResumeSidecar.DigestAccumulator.read(
                    input = it,
                    maxBytes = metadata.receivedBytes,
                    onRead = { context.ensureActive() },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (digest.bytesRead != metadata.receivedBytes) return null
        val actualHex = digest.snapshotHex() ?: return null
        if (!ResumeSidecar.sha256Matches(metadata.sha256, actualHex)) return null
        return VerifiedResumePair(metadata, digest)
    }

    /** SHA-256 hex of a local node's current stream, or null when unreadable. */
    private suspend fun hashNode(node: FsNode): String? = try {
        val context = currentCoroutineContext()
        val input = deps.fs.openInput(node) ?: return null
        input.use { ContentHash.sha256(it) { context.ensureActive() } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        null
    } catch (_: Exception) {
        null
    }

    /**
     * SYNC-01/ARCH-04 engine adapter for the thread-safe [HashCacheSession]
     * (defined in LocalHashCache.kt). Only non-destructive hashing call sites
     * use this session; fresh reads remain for post-download verification,
     * restore verification and all destructive pre-mutation guards.
     */
    private suspend fun HashCacheSession.cachedOrHash(local: LocalFile): String? =
        cachedOrHash(local.relativePath, local.size, local.lastModified) {
            hashNode(local.node)
        }

    private class PrehashResult(
        val verifyHashes: Map<String, String?>,
        val mediaDedupeHashes: Map<String, String?>,
        val mediaDuplicateToKept: Map<String, String>,
        val stopped: Boolean,
    )

    private class BaselineResult(
        val records: List<SyncedFileRecord>,
        val stopped: Boolean,
        val conflicts: List<String> = emptyList(),
        val failedPaths: Set<String> = emptySet(),
        val errors: Int = 0,
        val notices: List<String> = emptyList(),
    )

    /**
     * Pre-plan local hashing: optional verifyContents pre-hash and MediaStore
     * content-hash dedupe. Extracted from [runRuleInternal] to keep that
     * method's bytecode bounded; behavior is identical when the cache is off.
     */
    private suspend fun prehashLocalFiles(
        rule: FolderRule,
        collectedLocals: List<LocalFile>,
        filteredOutPaths: Set<String>,
        recordByPath: Map<String, SyncedFileRecord>,
        hashCache: HashCacheSession,
        progress: TransferProgressTracker?,
        messages: MutableList<String>,
        checkStop: () -> Boolean,
    ): PrehashResult {
        val verifyHashes = mutableMapOf<String, String?>()
        if (rule.verifyContents && rule.propagateEdits) {
            val visibleLocalCount = collectedLocals.count { it.relativePath !in filteredOutPaths }
            if (hashCache.enabled) progress?.startHashing(visibleLocalCount)
            try {
                var verifyHashDone = 0
                for (local in collectedLocals) {
                    if (local.relativePath in filteredOutPaths) continue
                    currentCoroutineContext().ensureActive()
                    if (checkStop()) {
                        return PrehashResult(verifyHashes, emptyMap(), emptyMap(), stopped = true)
                    }
                    verifyHashes[local.relativePath] = hashCache.cachedOrHash(local)
                    verifyHashDone++
                    if (hashCache.enabled) {
                        progress?.updateHashing(verifyHashDone, visibleLocalCount, local.relativePath)
                    }
                }
            } finally {
                if (hashCache.enabled) progress?.finishHashing()
            }
        }

        // AUTO-09 MediaStore content-hash dedupe: stream each visible selected
        // local media item once and skip duplicate content deterministically
        // (keep lexicographically smallest relative path). Only MediaStore
        // rules with mediaStoreDedupeByHash enabled pay this read cost; listing
        // is capped per collection (fails loudly above the cap) and hashing
        // streams (no whole-file buffering).
        //
        // Hash reuse: when an existing synced record for the same path still
        // matches the node's size and mtime, its persisted localHash is reused
        // instead of re-reading the file. Semantics match localHash baseline
        // semantics (only metadata-identical files reuse; changed/unknown
        // metadata or missing hash is re-read). First run / changed files pay
        // the full read; subsequent unchanged runs avoid rehashing known media.
        // Cross-run remote dedupe is not attempted.
        val mediaDedupeHashes = mutableMapOf<String, String?>()
        var mediaDuplicateToKept: Map<String, String> = emptyMap()
        if (rule.mediaStoreSource != null && rule.mediaStoreDedupeByHash) {
            val hashed = mutableListOf<MediaDedupe.HashedFile>()
            val mediaVisibleCount = collectedLocals.count { it.relativePath !in filteredOutPaths }
            val mediaHashingProgress = hashCache.enabled && verifyHashes.isEmpty()
            var mediaHashDone = 0
            if (mediaHashingProgress) progress?.startHashing(mediaVisibleCount)
            try {
                for (local in collectedLocals) {
                    if (local.relativePath in filteredOutPaths) continue
                    currentCoroutineContext().ensureActive()
                    if (checkStop()) {
                        return PrehashResult(verifyHashes, mediaDedupeHashes, mediaDuplicateToKept, stopped = true)
                    }
                    val existing = recordByPath[local.relativePath]
                    val reusableRecordHash = existing?.localHash?.takeIf { hash ->
                        hash.isNotBlank() && SyncConstraints.isUnchanged(
                            existing.localSize, local.size, existing.localModified, local.lastModified,
                        )
                    }
                    val hash = when {
                        verifyHashes.containsKey(local.relativePath) -> verifyHashes[local.relativePath]
                        reusableRecordHash != null -> reusableRecordHash
                        else -> hashCache.cachedOrHash(local)
                    }
                    if (mediaHashingProgress) {
                        mediaHashDone++
                        progress?.updateHashing(mediaHashDone, mediaVisibleCount, local.relativePath)
                    }
                    // Record unreadable files with a null sentinel too: migration,
                    // pre-hash and baseline passes check containsKey and must not
                    // re-open/re-read a file whose dedupe hash read already failed.
                    mediaDedupeHashes[local.relativePath] = hash
                    if (hash == null) continue
                    hashed += MediaDedupe.HashedFile(local.relativePath, hash)
                }
            } finally {
                if (mediaHashingProgress) progress?.finishHashing()
            }
            val selection = MediaDedupe.selectUnique(hashed)
            mediaDuplicateToKept = selection.duplicateToKept
            if (mediaDuplicateToKept.isNotEmpty()) {
                val example = mediaDuplicateToKept.entries.sortedBy { it.key }.first()
                messages += "${rule.name}: skipped ${mediaDuplicateToKept.size} duplicate media " +
                    "file${if (mediaDuplicateToKept.size == 1) "" else "s"} by content hash " +
                    "(kept ${example.value}; skipped ${example.key})"
            }
        }
        return PrehashResult(verifyHashes, mediaDedupeHashes, mediaDuplicateToKept, stopped = false)
    }

    /**
     * One-time hash migration for legacy synced records without localHash
     * whose local metadata still matches. Reuses the pre-hash map even when
     * its value is null (unreadable) so a failed read is never retried.
     */
    private class MigrationResult(
        val hashes: Map<String, String>,
        val stopped: Boolean,
    )

    private suspend fun computeMigratedLocalHashes(
        recordSynced: List<SyncedFileRecord>,
        inactivePaths: Set<String>,
        localByPath: Map<String, LocalFile>,
        localContentHashes: Map<String, String?>,
        hashCache: HashCacheSession,
        progress: TransferProgressTracker?,
        checkStop: () -> Boolean,
    ): MigrationResult {
        val migratedLocalHashes = mutableMapOf<String, String>()
        val targets = buildList {
            for (record in recordSynced) {
                if (record.tombstone || record.localHash != null) continue
                if (record.relativePath in inactivePaths) continue
                val local = localByPath[record.relativePath] ?: continue
                if (!SyncConstraints.isUnchanged(
                        record.localSize, local.size, record.localModified, local.lastModified,
                    )
                ) {
                    continue
                }
                add(record to local)
            }
        }
        val hashingProgress = hashCache.enabled && targets.isNotEmpty()
        if (hashingProgress) progress?.startHashing(targets.size)
        try {
            var done = 0
            for ((record, local) in targets) {
                currentCoroutineContext().ensureActive()
                if (checkStop()) {
                    return MigrationResult(migratedLocalHashes, stopped = true)
                }
                val hash = if (localContentHashes.containsKey(record.relativePath)) {
                    localContentHashes[record.relativePath]
                } else {
                    hashCache.cachedOrHash(local)
                }
                if (hash != null) migratedLocalHashes[record.relativePath] = hash
                if (hashCache.enabled) {
                    done++
                    progress?.updateHashing(done, targets.size, record.relativePath)
                }
            }
        } finally {
            if (hashingProgress) progress?.finishHashing()
        }
        return MigrationResult(migratedLocalHashes, stopped = false)
    }

    /**
     * SYNC-01 BASELINE record creation for already-matching unrecorded pairs.
     * Progress/cache-enabled runs check pause/cancel between files and use the
     * opt-in cache; cache-off behavior matches the historical single pass.
     *
     * With remote content verification enabled, a mismatch is reported as an
     * unresolved protected conflict (and a verification failure as an error);
     * neither creates a baseline record or mutates either side. Baseline
     * mismatches are resolved explicitly via [resolveConflicts] and do not
     * create keep-both conflict copies or enter the CONFLICT transfer phase.
     * On pause/cancel, results collected before the stop boundary are returned
     * so the caller can surface them in the stopped summary/log.
     */
    private suspend fun buildBaselineRecords(
        rule: FolderRule,
        locals: List<LocalFile>,
        inactivePaths: Set<String>,
        remoteByPathEntry: Map<String, RemoteEntry>,
        remoteFullPathByPath: Map<String, String>,
        recordByPath: Map<String, SyncedFileRecord>,
        plannedPaths: Set<String>,
        protectedPaths: Set<String>,
        localContentHashes: Map<String, String?>,
        hashCache: HashCacheSession,
        progress: TransferProgressTracker?,
        now: Long,
        checkStop: () -> Boolean,
        client: RemoteApi,
        passphrase: String,
        verifyRemoteContent: Boolean,
    ): BaselineResult {
        val records = mutableListOf<SyncedFileRecord>()
        val verificationConflicts = mutableListOf<String>()
        val verificationFailedPaths = mutableSetOf<String>()
        val verificationNotices = mutableListOf<String>()
        var verificationErrors = 0
        val candidates = if (hashCache.enabled) {
            locals.count { local ->
                val path = local.relativePath
                path !in inactivePaths &&
                    remoteByPathEntry[path] != null &&
                    path !in recordByPath &&
                    path !in plannedPaths &&
                    path !in protectedPaths &&
                    !localContentHashes.containsKey(path)
            }
        } else {
            0
        }
        if (candidates > 0) progress?.startHashing(candidates)
        try {
            var done = 0
            for (local in locals) {
                val path = local.relativePath
                if (path in inactivePaths) continue
                if (hashCache.enabled) {
                    currentCoroutineContext().ensureActive()
                    if (checkStop()) {
                        return BaselineResult(
                            records, stopped = true, conflicts = verificationConflicts,
                            failedPaths = verificationFailedPaths, errors = verificationErrors,
                            notices = verificationNotices,
                        )
                    }
                }
                val remote = remoteByPathEntry[path] ?: continue
                if (path in recordByPath || path in plannedPaths || path in protectedPaths) continue
                val prehashed = localContentHashes.containsKey(path)
                var localHash: String?
                if (verifyRemoteContent) {
                    if (hashCache.enabled && !prehashed) {
                        done++
                        progress?.updateHashing(done, candidates, path)
                    }
                    currentCoroutineContext().ensureActive()
                    if (checkStop()) {
                        return BaselineResult(
                            records, stopped = true, conflicts = verificationConflicts,
                            failedPaths = verificationFailedPaths, errors = verificationErrors,
                            notices = verificationNotices,
                        )
                    }
                    val proofHash = try {
                        hashNode(local.node)
                            ?: throw IOException("cannot read local file")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        verificationFailedPaths += path
                        verificationErrors++
                        verificationNotices += "${rule.name}: remote content verification failed for $path " +
                            "(baseline): ${e.message ?: "cannot read local file"} — kept both sides and " +
                            "did not create a baseline record"
                        continue
                    }
                    if (checkStop()) {
                        return BaselineResult(
                            records, stopped = true, conflicts = verificationConflicts,
                            failedPaths = verificationFailedPaths, errors = verificationErrors,
                            notices = verificationNotices,
                        )
                    }
                    val fullRemotePath = remoteFullPathByPath[path]
                    if (fullRemotePath == null) {
                        verificationFailedPaths += path
                        verificationErrors++
                        verificationNotices += "${rule.name}: remote content verification failed for $path " +
                            "(baseline): remote path unavailable — kept both sides and did not create a baseline record"
                        continue
                    }
                    try {
                        verifyRemoteContentMatchesPlaintext(
                            client = client,
                            rule = rule,
                            passphrase = passphrase,
                            remotePath = fullRemotePath,
                            label = path,
                            remoteEntry = remote,
                            expectedPlainSha256Raw = proofHash,
                            expectedRemoteSize = remote.size.takeIf { it >= 0L }
                                ?: if (!rule.encryptionEnabled) local.size.takeIf { it >= 0L } else null,
                            expectedEtag = remote.etag,
                            localNodeForDigest = local.node,
                            action = "baseline",
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (checkStop()) {
                            return BaselineResult(
                                records, stopped = true, conflicts = verificationConflicts,
                                failedPaths = verificationFailedPaths, errors = verificationErrors,
                                notices = verificationNotices,
                            )
                        }
                        verificationFailedPaths += path
                        if (e is RemoteContentMismatchException) {
                            verificationConflicts += path
                            val detail = e.message
                                ?.substringAfter("): ", missingDelimiterValue = e.message ?: "")
                                ?.takeIf { it.isNotBlank() }
                            verificationNotices += "${rule.name}: remote content verification mismatch for $path — " +
                                "kept both sides and did not create a baseline record" +
                                (detail?.let { " ($it)" } ?: "")
                        } else {
                            verificationErrors++
                            verificationNotices += "${rule.name}: remote content verification failed for $path — " +
                                "kept both sides and did not create a baseline record " +
                                "(${e.message ?: "verification unavailable"})"
                        }
                        continue
                    }
                    if (checkStop()) {
                        return BaselineResult(
                            records, stopped = true, conflicts = verificationConflicts,
                            failedPaths = verificationFailedPaths, errors = verificationErrors,
                            notices = verificationNotices,
                        )
                    }
                    localHash = proofHash
                    hashCache.recordKnown(path, local.size, local.lastModified, proofHash)
                } else {
                    localHash = if (prehashed) {
                        localContentHashes[path]
                    } else {
                        hashCache.cachedOrHash(local)
                    }
                    if (hashCache.enabled && !prehashed) {
                        done++
                        progress?.updateHashing(done, candidates, path)
                    }
                }
                if (localHash == null) continue
                records += SyncedFileRecord(
                    localUri = local.node.uri,
                    ruleId = rule.id,
                    relativePath = path,
                    syncedAtEpochMs = now,
                    direction = "BASELINE",
                    localSize = local.size,
                    localModified = local.lastModified,
                    remoteSize = remote.size,
                    tombstone = false,
                    remoteModified = remote.lastModifiedMs,
                    remoteEtag = remote.etag,
                    localHash = localHash,
                )
            }
        } finally {
            if (candidates > 0) progress?.finishHashing()
        }
        return BaselineResult(
            records = records,
            stopped = false,
            conflicts = verificationConflicts,
            failedPaths = verificationFailedPaths,
            errors = verificationErrors,
            notices = verificationNotices,
        )
    }

    // -- SYNC-02 remote content verification ------------------------------

    /** Remote bytes/checksum did not match the expected local/baseline content. */
    private class RemoteContentMismatchException(message: String) : IOException(message)

    private data class StreamedRemoteContent(
        val wireSize: Long,
        val wireSha256: String,
        val wireHex: Map<ChecksumAlgorithm, String>,
        val plainSha256: String?,
    )

    /** Streams response bytes through all [digests] with a hard byte cap and cancellation checks. */
    private class WireDigestingInputStream(
        private val inner: InputStream,
        private val digests: Map<ChecksumAlgorithm, MessageDigest>,
        private val maxBytes: Long,
        private val context: CoroutineContext,
        private val overflow: () -> IOException,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        private fun account(n: Int) {
            if (n <= 0) return
            bytesRead += n
            if (bytesRead > maxBytes) throw overflow()
        }

        override fun read(): Int {
            context.ensureActive()
            val b = inner.read()
            if (b >= 0) {
                val one = byteArrayOf(b.toByte())
                for (md in digests.values) md.update(one, 0, 1)
                account(1)
            }
            context.ensureActive()
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            context.ensureActive()
            val n = inner.read(b, off, len)
            if (n > 0) {
                for (md in digests.values) md.update(b, off, n)
                account(n)
            }
            context.ensureActive()
            return n
        }

        override fun close() = inner.close()
    }

    /** Discards plaintext while hashing it (bounded memory, no temp file). */
    private class PlainHashingOutputStream(private val digest: MessageDigest) : OutputStream() {
        override fun write(b: Int) {
            digest.update(b.toByte())
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) digest.update(b, off, len)
        }

        override fun flush() = Unit
        override fun close() = Unit
    }

    private fun normalizedSha256(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (value.length != 64) return null
        return value.takeIf { hex -> hex.all { it in '0'..'9' || it in 'a'..'f' } }
    }

    private fun constantTimeHexEquals(expected: String, actual: String): Boolean =
        MessageDigest.isEqual(
            expected.lowercase(Locale.US).toByteArray(Charsets.US_ASCII),
            actual.lowercase(Locale.US).toByteArray(Charsets.US_ASCII),
        )

    /**
     * Fresh streaming local digest in [algorithm] (never uses the local hash
     * cache). Returns null on any open/read failure (including a provider
     * exception from openInput) so callers fail closed with their standard
     * verification-failure message instead of leaking a raw provider error.
     */
    private suspend fun hashLocalNodeFresh(node: FsNode, algorithm: ChecksumAlgorithm): String? {
        val context = currentCoroutineContext()
        return try {
            val input = deps.fs.openInput(node) ?: return null
            input.use { inp ->
                val md = MessageDigest.getInstance(algorithm.jcaName)
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    context.ensureActive()
                    val n = inp.read(buffer)
                    if (n < 0) break
                    if (n > 0) md.update(buffer, 0, n)
                }
                ContentHash.hex(md.digest())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Bounded streaming GET verification helper. Reads the remote wire bytes
     * once into fixed-size hashers (and, for encrypted rules, streaming-decrypts
     * straight into a plaintext SHA-256 hasher with no temp file), verifies
     * response/listing checksums over the wire bytes, enforces the configured
     * size cap and optional expected size/ETag, and propagates cancellation.
     *
     * Contradictory duplicate checksums for the same algorithm (for example a
     * listing checksum and a response `Digest` that disagree) fail closed as
     * a mismatch instead of silently dropping one value.
     *
     * Verification GETs use the shared client's normal GET transport only:
     * there is no separate engine retry/backoff loop around verification.
     * Pause/cancel is observed at file boundaries, so an in-progress
     * verification GET/hash/decrypt completes before stopping; coroutine
     * cancellation is still checked cooperatively per read in
     * [WireDigestingInputStream].
     */
    private suspend fun streamRemoteContentForVerification(
        client: RemoteApi,
        passphrase: String,
        remotePath: String,
        label: String,
        expectedRemoteSize: Long?,
        expectedEtag: String?,
        checksums: List<ServerChecksum>,
        decryptPlaintext: Boolean,
        action: String,
    ): StreamedRemoteContent {
        val expectedTag = expectedEtag?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedTag != null && !isWellFormedEtag(expectedTag)) {
            throw IOException(
                "remote content verification failed for $label ($action): malformed remote ETag",
            )
        }
        val expectedSize = expectedRemoteSize?.takeIf { it >= 0L }
        if (expectedSize != null && expectedSize > MAX_REMOTE_DOWNLOAD_BYTES) {
            throw IOException(
                "remote content verification failed for $label ($action): remote file exceeds verification limit",
            )
        }
        val cap = expectedSize ?: MAX_UNKNOWN_REMOTE_BYTES
        val result = try {
            client.openGetRange(remotePath, 0L, null, null, expectedTag)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteContentMismatchException) {
            throw e
        } catch (e: InvalidResponseException) {
            throw RemoteContentMismatchException(
                "remote content verification mismatch for $label ($action): " +
                    (e.message ?: "remote changed during verification"),
            )
        } catch (e: IOException) {
            throw IOException(
                "remote content verification failed for $label ($action): ${e.message ?: "network error"}",
                e,
            )
        }
        val body = when (result) {
            is RangeGetResult.Full -> result.body
            is RangeGetResult.PreconditionFailed -> throw RemoteContentMismatchException(
                "remote content verification mismatch for $label ($action): remote file changed since listing",
            )
            is RangeGetResult.Unsatisfiable -> throw IOException(
                "remote content verification failed for $label ($action): remote response was unsatisfiable",
            )
            is RangeGetResult.Partial -> {
                runCatching { result.body.close() }
                throw IOException(
                    "remote content verification failed for $label ($action): unexpected partial response",
                )
            }
        }
        try {
            val normalizedChecksums = (checksums + listOfNotNull(result.checksum))
                .mapNotNull { Checksum.normalize(it) }
            val checksumByAlgorithm = LinkedHashMap<ChecksumAlgorithm, ServerChecksum>()
            for (checksum in normalizedChecksums) {
                val existing = checksumByAlgorithm[checksum.algorithm]
                if (existing != null &&
                    !constantTimeHexEquals(existing.hexDigest, checksum.hexDigest)
                ) {
                    throw RemoteContentMismatchException(
                        "remote content verification mismatch for $label ($action): " +
                            "contradictory server checksum metadata (${checksum.algorithm.id})",
                    )
                }
                if (existing == null) checksumByAlgorithm[checksum.algorithm] = checksum
            }
            val validChecksums = checksumByAlgorithm.values.toList()
            val algorithms = LinkedHashSet<ChecksumAlgorithm>()
            algorithms += ChecksumAlgorithm.SHA256
            for (checksum in validChecksums) algorithms += checksum.algorithm
            val digests = algorithms.associateWith { MessageDigest.getInstance(it.jcaName) }
            val contentLength = body.contentLength()
            if (contentLength >= 0L) {
                if (expectedSize != null && contentLength != expectedSize) {
                    throw RemoteContentMismatchException(
                        "remote content verification mismatch for $label ($action): " +
                            "size mismatch (server $contentLength, expected $expectedSize)",
                    )
                }
                if (contentLength > cap) {
                    throw IOException(
                        "remote content verification failed for $label ($action): remote file exceeds verification limit",
                    )
                }
            }
            val context = currentCoroutineContext()
            val wireInput = WireDigestingInputStream(
                inner = body.byteStream(),
                digests = digests,
                maxBytes = cap,
                context = context,
                overflow = {
                    if (expectedSize != null) {
                        RemoteContentMismatchException(
                            "remote content verification mismatch for $label ($action): " +
                                "remote file exceeds expected size $expectedSize bytes",
                        )
                    } else {
                        IOException(
                            "remote content verification failed for $label ($action): " +
                                "remote file exceeds verification limit $cap bytes",
                        )
                    }
                },
            )
            var plainSha256: String? = null
            try {
                if (decryptPlaintext) {
                    val plainDigest = MessageDigest.getInstance("SHA-256")
                    val plainOut = PlainHashingOutputStream(plainDigest)
                    try {
                        FileCrypto.decrypt(wireInput, plainOut, passphrase)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        if (e.message?.startsWith("remote content verification") == true) throw e
                        throw IOException(
                            "remote content verification failed for $label ($action): cannot decrypt remote content",
                            e,
                        )
                    }
                    plainSha256 = ContentHash.hex(plainDigest.digest())
                } else {
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    try {
                        while (true) {
                            val n = wireInput.read(buffer)
                            if (n < 0) break
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        if (e.message?.startsWith("remote content verification") == true) throw e
                        throw IOException(
                            "remote content verification failed for $label ($action): ${e.message ?: "read error"}",
                            e,
                        )
                    }
                }
            } finally {
                runCatching { wireInput.close() }
            }
            val wireSize = wireInput.bytesRead
            if (expectedSize != null && wireSize != expectedSize) {
                throw RemoteContentMismatchException(
                    "remote content verification mismatch for $label ($action): " +
                        "size mismatch (got $wireSize, expected $expectedSize)",
                )
            }
            val wireHex = digests.mapValues { ContentHash.hex(it.value.digest()) }
            for (checksum in validChecksums) {
                val actual = wireHex.getValue(checksum.algorithm)
                if (!constantTimeHexEquals(checksum.hexDigest, actual)) {
                    throw RemoteContentMismatchException(
                        "remote content verification mismatch for $label ($action): " +
                            "server checksum mismatch (${checksum.algorithm.id})",
                    )
                }
            }
            return StreamedRemoteContent(
                wireSize = wireSize,
                wireSha256 = wireHex.getValue(ChecksumAlgorithm.SHA256),
                wireHex = wireHex,
                plainSha256 = plainSha256,
            )
        } finally {
            runCatching { body.close() }
        }
    }

    /**
     * Verifies remote content against [expectedPlainSha256] (local plaintext
     * SHA-256, freshly computed for baselines or recorded baseline hash for
     * destructive operations). Plain rules prefer a comparable server checksum
     * (SHA-256 directly, or MD5/SHA-512 hashed freshly from [localNodeForDigest])
     * and otherwise stream/hash the remote wire bytes. Encrypted rules always
     * stream and streaming-decrypt to plaintext while verifying any wire
     * checksum (listing/Digest) over the ciphertext. Throws
     * [RemoteContentMismatchException] on content mismatch and IOException on
     * unreadable/malformed/unavailable verification (both fail safe).
     */
    private suspend fun verifyRemoteContentMatchesPlaintext(
        client: RemoteApi,
        rule: FolderRule,
        passphrase: String,
        remotePath: String,
        label: String,
        remoteEntry: RemoteEntry?,
        expectedPlainSha256Raw: String?,
        expectedRemoteSize: Long?,
        expectedEtag: String?,
        localNodeForDigest: FsNode?,
        action: String,
    ) {
        val expected = normalizedSha256(expectedPlainSha256Raw)
            ?: throw IOException(
                "remote content verification failed for $label ($action): baseline content hash unavailable",
            )
        val listed = Checksum.normalize(remoteEntry?.checksum)
        val checksums = listOfNotNull(listed)
        if (!rule.encryptionEnabled) {
            if (listed != null) {
                val expectedForAlgorithm = if (listed.algorithm == ChecksumAlgorithm.SHA256) {
                    expected
                } else if (localNodeForDigest != null) {
                    hashLocalNodeFresh(localNodeForDigest, listed.algorithm)
                        ?: throw IOException(
                            "remote content verification failed for $label ($action): cannot read local file",
                        )
                } else {
                    null
                }
                if (expectedForAlgorithm != null) {
                    if (!constantTimeHexEquals(listed.hexDigest, expectedForAlgorithm)) {
                        throw RemoteContentMismatchException(
                            "remote content verification mismatch for $label ($action): " +
                                "server checksum does not match local content (${listed.algorithm.id})",
                        )
                    }
                    return
                }
            }
            val streamed = streamRemoteContentForVerification(
                client = client,
                passphrase = "",
                remotePath = remotePath,
                label = label,
                expectedRemoteSize = expectedRemoteSize,
                expectedEtag = expectedEtag,
                checksums = checksums,
                decryptPlaintext = false,
                action = action,
            )
            if (!constantTimeHexEquals(expected, streamed.wireSha256)) {
                throw RemoteContentMismatchException(
                    "remote content verification mismatch for $label ($action): " +
                        "remote bytes differ from local content",
                )
            }
        } else {
            val streamed = streamRemoteContentForVerification(
                client = client,
                passphrase = passphrase,
                remotePath = remotePath,
                label = label,
                expectedRemoteSize = expectedRemoteSize,
                expectedEtag = expectedEtag,
                checksums = checksums,
                decryptPlaintext = true,
                action = action,
            )
            val plain = streamed.plainSha256
                ?: throw IOException(
                    "remote content verification failed for $label ($action): decrypted content unavailable",
                )
            if (!constantTimeHexEquals(expected, plain)) {
                throw RemoteContentMismatchException(
                    "remote content verification mismatch for $label ($action): " +
                        "decrypted remote content differs from local content",
                )
            }
        }
    }

    /**
     * Destructive remote pre-mutation guard: proves the remote object still
     * matches the recorded plaintext baseline hash before a remote trash-move/
     * replace. Requires a recorded baseline hash (legacy records without one
     * fail closed).
     */
    private suspend fun verifyRemoteBeforeRemoteMutation(
        client: RemoteApi,
        rule: FolderRule,
        passphrase: String,
        relativePath: String,
        fullRemotePath: String,
        entry: RemoteEntry?,
        record: SyncedFileRecord?,
        action: String,
    ) {
        val baselineHash = normalizedSha256(record?.localHash)
            ?: throw IOException(
                "remote content verification failed for $relativePath ($action): " +
                    "baseline content hash unavailable; remote and record kept",
            )
        verifyRemoteContentMatchesPlaintext(
            client = client,
            rule = rule,
            passphrase = passphrase,
            remotePath = fullRemotePath,
            label = relativePath,
            remoteEntry = entry,
            expectedPlainSha256Raw = baselineHash,
            expectedRemoteSize = entry?.size?.takeIf { it >= 0L }
                ?: record?.remoteSize?.takeIf { it >= 0L },
            expectedEtag = entry?.etag ?: record?.remoteEtag,
            localNodeForDigest = null,
            action = action,
        )
    }

    private sealed interface LocalBaselineCheck {
        data object Match : LocalBaselineCheck
        data object Missing : LocalBaselineCheck
        data object Mismatch : LocalBaselineCheck
        data object Unreadable : LocalBaselineCheck
    }

    /** Fresh local hash check against a recorded baseline hash (no cache). */
    private suspend fun checkLocalBaselineHash(node: FsNode, baselineRaw: String?): LocalBaselineCheck {
        val baseline = normalizedSha256(baselineRaw) ?: return LocalBaselineCheck.Missing
        val current = hashNode(node) ?: return LocalBaselineCheck.Unreadable
        return if (constantTimeHexEquals(baseline, current)) {
            LocalBaselineCheck.Match
        } else {
            LocalBaselineCheck.Mismatch
        }
    }

    private suspend fun freshLocalSha256Required(node: FsNode, label: String, action: String): String =
        hashNode(node) ?: throw IOException(
            "remote content verification failed for $label ($action): cannot read local content hash",
        )

    /** Verifies remote wire bytes match an expected uploaded-wire SHA-256 (ambiguous PUT recovery). */
    private suspend fun verifyRemoteContentMatchesWireHash(
        client: RemoteApi,
        remotePath: String,
        label: String,
        expectedWireSha256Raw: String?,
        expectedRemoteSize: Long?,
        expectedEtag: String?,
        checksums: List<ServerChecksum>,
        action: String,
    ) {
        val expected = normalizedSha256(expectedWireSha256Raw)
            ?: throw IOException(
                "remote content verification failed for $label ($action): uploaded content hash unavailable",
            )
        val streamed = streamRemoteContentForVerification(
            client = client,
            passphrase = "",
            remotePath = remotePath,
            label = label,
            expectedRemoteSize = expectedRemoteSize,
            expectedEtag = expectedEtag,
            checksums = checksums,
            decryptPlaintext = false,
            action = action,
        )
        if (!constantTimeHexEquals(expected, streamed.wireSha256)) {
            throw RemoteContentMismatchException(
                "remote content verification mismatch for $label ($action): " +
                    "remote bytes differ from uploaded content",
            )
        }
    }

    /** Post-resume verification: streaming remote wire bytes must match the assembled temp wire bytes. */
    private suspend fun verifyRemoteWireMatchesTemp(
        client: RemoteApi,
        remotePath: String,
        label: String,
        temp: FsNode,
        expectedWireSize: Long?,
        expectedEtag: String?,
        action: String,
    ) {
        val tempHash = hashLocalNodeFresh(temp, ChecksumAlgorithm.SHA256)
            ?: throw IOException(
                "remote content verification failed for $label ($action): cannot read assembled temp file",
            )
        val streamed = streamRemoteContentForVerification(
            client = client,
            passphrase = "",
            remotePath = remotePath,
            label = label,
            expectedRemoteSize = expectedWireSize,
            expectedEtag = expectedEtag,
            checksums = emptyList(),
            decryptPlaintext = false,
            action = action,
        )
        if (!constantTimeHexEquals(tempHash, streamed.wireSha256)) {
            throw RemoteContentMismatchException(
                "remote content verification mismatch for $label ($action): " +
                    "remote bytes differ from assembled download content",
            )
        }
    }

    /** Opaque quoted tag for RFC 9110 weak comparison (strips optional W/), or null. */
    private fun weakOpaqueEtag(etag: String?): String? {
        val value = etag?.trim().orEmpty()
        if (value.isEmpty()) return null
        val body = if (value.startsWith("W/")) value.substring(2).trim() else value
        return body.takeIf { isStrongEtag(it) }
    }

    /** Strong expected tag requires strong equality; weak expected uses weak comparison. */
    private fun etagsCompatible(expected: String, actual: String): Boolean {
        if (isStrongEtag(expected)) {
            return isStrongEtag(actual) && expected.trim() == actual.trim()
        }
        val expectedOpaque = weakOpaqueEtag(expected) ?: return false
        val actualOpaque = weakOpaqueEtag(actual) ?: return false
        return expectedOpaque == actualOpaque
    }

    /** Result of the weak/no-ETag pre-mutation stat re-probe. */
    private sealed interface RemoteUnchangedCheck {
        /** Server metadata confirms the remote file is unchanged. */
        data object Confirmed : RemoteUnchangedCheck
        /** Server metadata proves the remote file changed since listing. */
        data class Changed(val reason: String) : RemoteUnchangedCheck
        /**
         * Server metadata is missing/unusable (no stat, no ETag, unknown
         * size, missing mtime, malformed expected tag, ...). Fail-closed by
         * default; only [FolderRule.allowWeakServerEtags] may proceed.
         */
        data class Unconfirmable(val reason: String) : RemoteUnchangedCheck
    }

    /**
     * Pre-mutation stat re-probe for weak/no-ETag remote mutations where the
     * server cannot enforce If-Match. An ETag match (strong or weak per RFC
     * 9110) confirms identity; otherwise a known listing size must match and a
     * known expected mtime must not differ. Missing/incompatible metadata is
     * reported as [RemoteUnchangedCheck.Unconfirmable] (or
     * [RemoteUnchangedCheck.Changed] for a definite mismatch) so callers can
     * apply the per-rule weak-server compatibility option.
     */
    private fun verifyRemoteUnchangedBeforeMutation(
        client: RemoteApi,
        fullRemotePath: String,
        expectedSize: Long?,
        expectedModifiedMs: Long,
        expectedEtag: String?,
        action: String,
        disableDepth0Stat: Boolean = false,
    ): RemoteUnchangedCheck {
        if (disableDepth0Stat) {
            return RemoteUnchangedCheck.Unconfirmable("Depth-0 stat disabled by server preset")
        }
        val stat = try {
            client.stat(fullRemotePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RemoteUnchangedCheck.Unconfirmable(
                "stat failed: ${e.message ?: e.javaClass.simpleName}",
            )
        }
        if (stat == null) {
            return RemoteUnchangedCheck.Unconfirmable("no Depth-0 stat response")
        }
        val expectedSizeKnown = expectedSize != null && expectedSize >= 0L
        val statSize = stat.size?.takeIf { it >= 0L }
        // Definite metadata mismatches always win, even when the ETag is
        // malformed/missing or matches, so weak mode can never bypass them.
        if (expectedSizeKnown && statSize != null && statSize != expectedSize) {
            return RemoteUnchangedCheck.Changed("size mismatch")
        }
        if (expectedModifiedMs > 0L) {
            val statModified = stat.lastModifiedEpochMs
            if (statModified != null && statModified > 0L && statModified != expectedModifiedMs) {
                return RemoteUnchangedCheck.Changed("modification time mismatch")
            }
        }
        val expectedTag = expectedEtag?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedTag != null) {
            if (!isWellFormedEtag(expectedTag)) {
                return RemoteUnchangedCheck.Unconfirmable("malformed expected ETag")
            }
            val statTag = stat.etag?.trim()?.takeIf { it.isNotEmpty() }
                ?: return RemoteUnchangedCheck.Unconfirmable("stat response has no ETag")
            if (!isWellFormedEtag(statTag)) {
                return RemoteUnchangedCheck.Unconfirmable("stat response has malformed ETag")
            }
            if (!etagsCompatible(expectedTag, statTag)) {
                return RemoteUnchangedCheck.Changed("ETag mismatch")
            }
            return RemoteUnchangedCheck.Confirmed
        }
        if (!expectedSizeKnown) {
            return RemoteUnchangedCheck.Unconfirmable("listing has no usable size")
        }
        if (statSize == null) {
            return RemoteUnchangedCheck.Unconfirmable("stat response has no usable size")
        }
        if (expectedModifiedMs > 0L) {
            val statModified = stat.lastModifiedEpochMs
            if (statModified == null || statModified <= 0L) {
                return RemoteUnchangedCheck.Unconfirmable("stat response has no modification time")
            }
        }
        return RemoteUnchangedCheck.Confirmed
    }

    /**
     * Applies a [RemoteUnchangedCheck] at a mutation call site. A definite
     * change always aborts. An unconfirmable server fails closed unless the
     * rule opted into weak-server compatibility, in which case the existing
     * trash-backed path proceeds and a note is added to [messages].
     */
    private fun enforceRemoteUnchangedBeforeMutation(
        check: RemoteUnchangedCheck,
        rule: FolderRule,
        fullRemotePath: String,
        action: String,
        messages: MutableList<String>? = null,
        profile: ServerProfile? = null,
    ) {
        val weakCompatAllowed = rule.allowWeakServerEtags || profile?.allowWeakServerEtags == true
        when (check) {
            RemoteUnchangedCheck.Confirmed -> Unit
            is RemoteUnchangedCheck.Changed -> throw IOException(
                "remote file changed since listing ($action): $fullRemotePath (${check.reason})",
            )
            is RemoteUnchangedCheck.Unconfirmable -> {
                if (!weakCompatAllowed) {
                    throw IOException(
                        "cannot confirm remote file unchanged before $action on $fullRemotePath " +
                            "(${check.reason}): server has no usable ETag/Depth-0 stat; " +
                            "enable 'Allow weak/missing ETag servers' for this rule or use a server " +
                            "with strong ETags (remote untouched)",
                    )
                }
                messages?.add(
                    "${rule.name}: weak-server compatibility used for $action on $fullRemotePath " +
                        "(remote unchanged could not be confirmed: ${check.reason})",
                )
            }
        }
    }

    private fun isWellFormedEtag(etag: String): Boolean =
        isStrongEtag(etag) || weakOpaqueEtag(etag) != null

    /**
     * Downloads one file with within-run Range resume. Raw bytes always land
     * in a single hidden `.wds-part-*` temp (created once per invocation and
     * kept across retries); encrypted downloads keep ciphertext in one temp,
     * then decrypt into a second plain temp, always deleting the cipher temp
     * before promoting the plain temp (peak disk = ciphertext + plaintext).
     * The final promote/replace flow preserves local trash backup semantics.
     */
    private suspend fun downloadFile(
        client: RemoteApi,
        rule: FolderRule,
        profile: ServerProfile,
        root: FsNode,
        relativePath: String,
        passphrase: String,
        fileNameKey: SecretKey?,
        folderNameKey: SecretKey?,
        listing: RemoteListing,
        expectedRemoteSize: Long?,
        dirCache: MutableMap<String, FsNode>,
        remoteDirCache: MutableMap<String, String>,
        replaceExisting: Boolean = false,
        ifMatchEtag: String? = null,
        resumeEtag: String? = null,
        expectedLocalSize: Long? = null,
        expectedLocalModified: Long? = null,
        expectedLocalHash: String? = null,
        messages: MutableList<String>? = null,
        allowWeakServerEtags: Boolean = rule.allowWeakServerEtags,
        onProgress: ((Long) -> Unit)? = null,
        verifyRemoteContent: Boolean = false,
        onRetry: (() -> Unit)? = null,
    ): DownloadedFile {
        val dirPart = relativePath.substringBeforeLast('/', "")
        val baseName = relativePath.substringAfterLast('/')
        val remotePath = WebDavPaths.joinRelativePath(
            WebDavPaths.normalizeRemotePath(rule.remotePath),
            remotePathFor(
                rule, listing, relativePath, fileNameKey, folderNameKey, remoteDirCache,
            ),
        )
        // Only replace paths require the GET response to match the listed ETag;
        // plain new downloads keep compatibility with servers omitting it.
        // In weak-server compatibility mode a weak/missing/malformed listing
        // ETag is not passed as expectedEtag; the local snapshot/hash guard,
        // verified temp and local trash backup still protect the replace.
        // Cross-run resume remains limited to strong ETags even in that mode.
        val listedEtag = if (replaceExisting) {
            listing.files.firstOrNull { it.relativePath == relativePath }
                ?.etag?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val listedChecksum = listing.files.firstOrNull { it.relativePath == relativePath }?.checksum
        val expectedResponseEtag: String? = when {
            !replaceExisting -> null
            listedEtag != null && !isWellFormedEtag(listedEtag) -> {
                if (!allowWeakServerEtags) {
                    throw IOException(
                        "invalid remote ETag for replace download: $relativePath " +
                            "(enable 'Allow weak/missing ETag servers' for this rule to ignore unusable listing ETags)",
                    )
                }
                messages?.add("${rule.name}: weak-server compatibility used for replace download on $relativePath")
                null
            }
            isStrongEtag(listedEtag) -> listedEtag
            allowWeakServerEtags -> {
                messages?.add("${rule.name}: weak-server compatibility used for replace download on $relativePath")
                null
            }
            else -> listedEtag
        }
        if (expectedRemoteSize != null && expectedRemoteSize > MAX_REMOTE_DOWNLOAD_BYTES) {
            throw IOException(
                "remote file $baseName is larger than the ${MAX_REMOTE_DOWNLOAD_BYTES / (1024 * 1024 * 1024)} GiB download limit",
            )
        }
        // MediaStore downloads resolve the exact final MIME type from the target
        // extension (PNG stays image/png, MP4 stays video/mp4; unknown types are
        // rejected, never coerced). Temp/sidecar names carry the same extension
        // and MIME hint so they are inserted into the matching images/videos
        // collection and promotion never crosses collections.
        val mediaStoreRule = rule.mediaStoreSource != null
        val mime = if (mediaStoreRule) {
            MediaStoreWritePolicy.resolveForWrite(
                rule.mediaStoreSource!!, baseName, MimeTypes.of(baseName),
            ).mime
        } else {
            MimeTypes.of(baseName)
        }
        val mediaExtensionSuffix = if (mediaStoreRule) {
            val dot = baseName.lastIndexOf('.')
            if (dot > 0 && dot < baseName.length - 1) baseName.substring(dot) else ""
        } else {
            ""
        }
        fun mimeForTemp(name: String): String = if (mediaStoreRule) mime else MimeTypes.of(name)
        val parent = ensureLocalDir(root, dirPart, dirCache)

        val knownExpected = expectedRemoteSize != null && expectedRemoteSize >= 0
        val capTotal = if (knownExpected) {
            minOf(expectedRemoteSize!!, MAX_REMOTE_DOWNLOAD_BYTES)
        } else {
            MAX_UNKNOWN_REMOTE_BYTES
        }
        val strongResumeEtag = strongEtagOrNull(resumeEtag)
        val useIfRange = strongResumeEtag != null
        // Never splice partial bytes without a strong resume validator, and
        // never send weak/non-strong ETags as If-Match (weak validation is
        // rejected by servers and would 412 forever). Missing/weak validators
        // restart from 0 in a fresh temp; the verified replace still backs up
        // the existing local file into trash before promotion.
        val strongIfMatch = strongEtagOrNull(ifMatchEtag)
        val canRangeResume = strongResumeEtag != null

        // Cross-run resume is limited to strong quoted ETags plus a known
        // listing size. Stable temp/sidecar names use the rule/path identity;
        // the sidecar HMAC-covered binding additionally includes canonical
        // profile/account identity and local tree so a re-pointed profile/rule
        // rejects (discards) an old-account pair and redownloads in full.
        val crossRunEligible = strongResumeEtag != null && knownExpected
        val resumeKey = if (crossRunEligible) {
            resumeKeyFor(rule.id, relativePath, remotePath)
        } else {
            null
        }
        val resumeBinding = if (crossRunEligible) {
            resumeBindingFor(rule, profile, relativePath, remotePath)
        } else {
            null
        }
        val resumeTempName = resumeKey?.let { TEMP_PREFIX + it + mediaExtensionSuffix }
        val resumeSidecarName = resumeKey?.let { RESUME_PREFIX + it + mediaExtensionSuffix }
        val resumeEncrypted = rule.encryptionEnabled
        // Missing/wrong-sized device key fails closed: existing pairs are
        // discarded and no new sidecar is created (full download, no splice).
        val resumeAuthKey = if (crossRunEligible) resolveResumeAuthKey() else null

        var promotedNode: FsNode? = null
        val temps = mutableListOf<TempRef>()
        val tempNames = mutableSetOf<String>()
        var crossRunActive = false
        var resumableWireTemp: FsNode? = null
        var sidecarNode: FsNode? = null
        var resumeDigest: ResumeSidecar.DigestAccumulator? = null
        var lastCheckpointReceived = -1L
        var retryableExhausted = false
        var resumeUsed = false
        var checksumVerified = false

        fun deleteNamed(name: String?) {
            if (name == null) return
            val children = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
            for (child in children) {
                if (child.name == name) {
                    runCatching { if (child.exists()) deps.fs.delete(child) }
                }
            }
        }
        fun deleteSidecar() {
            sidecarNode?.let { node ->
                runCatching { if (node.exists()) deps.fs.delete(node) }
            }
            deleteNamed(resumeSidecarName)
            sidecarNode = null
            lastCheckpointReceived = -1L
        }
        fun disableResumeDurability() {
            deleteSidecar()
            crossRunActive = false
            resumableWireTemp = null
            lastCheckpointReceived = -1L
        }
        fun sidecarMetadata(received: Long, digestHex: String): ResumeSidecar.Metadata? {
            val size = expectedRemoteSize ?: return null
            val etag = strongResumeEtag ?: return null
            val binding = resumeBinding ?: return null
            return ResumeSidecar.Metadata(
                expectedSize = size,
                receivedBytes = received,
                etag = etag,
                encrypted = resumeEncrypted,
                sha256 = digestHex,
                bindingId = binding,
            )
        }
        fun createSidecarNode(received: Long, digestHex: String): FsNode? {
            val name = resumeSidecarName ?: return null
            val key = resumeAuthKey ?: return null
            val meta = sidecarMetadata(received, digestHex) ?: return null
            val bytes = ResumeSidecar.encode(meta, key) ?: return null
            deleteNamed(name)
            var created: FsNode? = null
            return try {
                val node = deps.fs.createFile(parent, mimeForTemp(name), name)
                    ?: return null
                created = node
                if (node.name != name) {
                    runCatching { if (node.exists()) deps.fs.delete(node) }
                    return null
                }
                val output = deps.fs.openOutput(node, "wt")
                    ?: throw IOException("Cannot write resume sidecar")
                output.use { it.write(bytes) }
                val current = deps.fs.children(parent)
                    .firstOrNull { it.isFile && it.name == name && (it === node || it.uri == node.uri) }
                    ?: throw IOException("Resume sidecar missing after write")
                current
            } catch (e: CancellationException) {
                created?.let { node -> runCatching { if (node.exists()) deps.fs.delete(node) } }
                throw e
            } catch (_: Exception) {
                created?.let { node -> runCatching { if (node.exists()) deps.fs.delete(node) } }
                null
            }
        }
        fun updateSidecarNode(node: FsNode?, received: Long, digestHex: String): FsNode? {
            val name = resumeSidecarName ?: return null
            val key = resumeAuthKey ?: return null
            val meta = sidecarMetadata(received, digestHex) ?: return null
            val bytes = ResumeSidecar.encode(meta, key) ?: return null
            val target = node?.takeIf { it.exists() && it.isFile && it.name == name } ?: return null
            return try {
                val output = deps.fs.openOutput(target, "wt")
                    ?: throw IOException("Cannot write resume sidecar")
                output.use { it.write(bytes) }
                deps.fs.children(parent)
                    .firstOrNull { it.isFile && it.name == name && (it === target || it.uri == target.uri) }
                    ?: throw IOException("Resume sidecar missing after write")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        fun checkpointResumeSidecar(received: Long): Boolean {
            if (!crossRunActive) return true
            val digest = resumeDigest ?: run {
                disableResumeDurability()
                return false
            }
            if (digest.bytesRead != received || received < 0L) {
                disableResumeDurability()
                return false
            }
            val side = sidecarNode ?: run {
                disableResumeDurability()
                return false
            }
            if (!runCatching { side.exists() && side.isFile }.getOrDefault(false)) {
                disableResumeDurability()
                return false
            }
            // Zero-progress retries must not rewrite/touch the sidecar mtime:
            // that would extend the 7-day retention window indefinitely.
            if (received == lastCheckpointReceived) return true
            if (received < lastCheckpointReceived) {
                disableResumeDurability()
                return false
            }
            val hex = digest.snapshotHex() ?: run {
                disableResumeDurability()
                return false
            }
            val updated = updateSidecarNode(side, received, hex)
            if (updated == null) {
                disableResumeDurability()
                return false
            }
            sidecarNode = updated
            lastCheckpointReceived = received
            return true
        }
        fun refreshResumeSidecarOnAbort(): Boolean {
            if (!crossRunActive) return false
            val wire = resumableWireTemp ?: return false
            val side = sidecarNode ?: return false
            val digest = resumeDigest ?: return false
            val expected = expectedRemoteSize ?: return false
            if (!runCatching {
                    wire.exists() && wire.isFile && side.exists() && side.isFile
                }.getOrDefault(false)
            ) {
                return false
            }
            val received = digest.bytesRead
            if (received <= 0L || received > expected) return false
            val reported = runCatching { wire.size }.getOrDefault(-1L)
            if (reported >= 0L && reported != received) {
                disableResumeDurability()
                return false
            }
            // If no bytes were appended since the last persisted checkpoint,
            // keep the existing valid partial/sidecar untouched (including its
            // mtime) so repeated failed retries cannot extend 7-day retention.
            if (received == lastCheckpointReceived) return true
            if (received < lastCheckpointReceived) {
                disableResumeDurability()
                return false
            }
            val hex = digest.snapshotHex() ?: run {
                disableResumeDurability()
                return false
            }
            val updated = updateSidecarNode(side, received, hex)
            if (updated == null) {
                disableResumeDurability()
                return false
            }
            sidecarNode = updated
            lastCheckpointReceived = received
            return true
        }
        fun registerTemp(node: FsNode, name: String) {
            val uri = runCatching { node.uri }.getOrDefault(name)
            temps += TempRef(node, uri)
            tempNames += name
        }
        fun newTemp(): FsNode {
            val name = TEMP_PREFIX + randomHex(8) + mediaExtensionSuffix
            val node = deps.fs.createFile(parent, mimeForTemp(name), name)
                ?: throw IOException("Cannot create temp file for $baseName")
            registerTemp(node, name)
            return node
        }
        fun createStableTemp(): FsNode? {
            val name = resumeTempName ?: return null
            val node = try {
                deps.fs.createFile(parent, mimeForTemp(name), name)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
            if (node.name != name) {
                runCatching { if (node.exists()) deps.fs.delete(node) }
                return null
            }
            registerTemp(node, name)
            return node
        }
        fun deleteTempNode(node: FsNode?) {
            if (node == null) return
            if (node === promotedNode) return
            runCatching { deps.fs.delete(node) }
            runCatching {
                deps.fs.single(node.uri)?.let { if (it.exists() && it !== promotedNode) deps.fs.delete(it) }
            }
        }
        fun canKeepResumablePartial(): Boolean {
            val wire = resumableWireTemp ?: return false
            val side = sidecarNode ?: return false
            if (!crossRunActive) return false
            return runCatching {
                wire.exists() && wire.isFile && wire.size > 0L &&
                    side.exists() && side.isFile
            }.getOrDefault(false)
        }
        fun cleanupTemps(keepResumable: Boolean = false) {
            // Delete every temp node we created regardless of its current
            // name (providers may auto-rename at creation); skip only a node
            // that was verified as promoted to the real target. When keeping a
            // valid cross-run partial, preserve only its temp + sidecar. Every
            // provider call is isolated so cleanup cannot mask the failure.
            val keepNode = if (keepResumable && canKeepResumablePartial()) resumableWireTemp else null
            val keepNames = mutableSetOf<String>()
            keepNode?.name?.let { keepNames += it }
            for (ref in temps) {
                val node = ref.node
                if (node === promotedNode) continue
                if (keepNode != null && (node === keepNode || node.name == keepNode.name)) continue
                runCatching { if (node.exists()) deps.fs.delete(node) }
                runCatching {
                    val byUri = deps.fs.single(ref.uri)
                    if (byUri != null && byUri !== promotedNode && byUri !== keepNode && byUri.exists()) {
                        deps.fs.delete(byUri)
                    }
                }
            }
            for (name in tempNames) {
                if (name in keepNames) continue
                val children = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
                for (child in children) {
                    runCatching {
                        if (child !== promotedNode && child !== keepNode && child.isFile && child.name == name) {
                            deps.fs.delete(child)
                        }
                    }
                }
            }
            if (keepNode == null) deleteSidecar()
        }

        suspend fun adoptExistingOrCreateTemp(): Pair<FsNode, Long> {
            if (resumeTempName != null && resumeSidecarName != null &&
                strongResumeEtag != null && expectedRemoteSize != null
            ) {
                val binding = resumeBinding ?: run {
                    // Every download temp (cross-run or not) gets a streaming
                    // wire digest so resumed ranged retries are always
                    // re-verified before promotion.
                    resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                    return newTemp() to 0L
                }
                val children = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
                val existingTemp = children.firstOrNull {
                    it.isFile && it.name == resumeTempName && it.exists()
                }
                val existingSidecar = children.firstOrNull {
                    it.isFile && it.name == resumeSidecarName && it.exists()
                }
                if (existingTemp != null && existingSidecar != null) {
                    // Register the candidate temp before suspending for the
                    // streaming digest verification: cancellation during
                    // verification must clean it (and the sidecar) instead of
                    // leaving an orphan large temp behind.
                    registerTemp(existingTemp, resumeTempName)
                    val verified = if (resumeAuthKey != null) {
                        verifyResumePair(
                            temp = existingTemp,
                            sidecar = existingSidecar,
                            expectedTempName = resumeTempName,
                            expectedSidecarName = resumeSidecarName,
                            expectedSize = expectedRemoteSize,
                            expectedEtag = strongResumeEtag,
                            encrypted = resumeEncrypted,
                            expectedBinding = binding,
                            key = resumeAuthKey,
                            nowMs = deps.clock.now(),
                        )
                    } else {
                        null
                    }
                    if (verified != null) {
                        sidecarNode = existingSidecar
                        crossRunActive = true
                        resumableWireTemp = existingTemp
                        resumeDigest = verified.digest
                        lastCheckpointReceived = verified.metadata.receivedBytes
                        resumeUsed = true
                        return existingTemp to verified.metadata.receivedBytes
                    }
                }
                // Invalid/tampered/legacy/orphan stable pair (or unavailable
                // key): clear both safely and restart a full download.
                deleteNamed(resumeTempName)
                deleteNamed(resumeSidecarName)
                sidecarNode = null
                lastCheckpointReceived = -1L
                if (resumeAuthKey != null) {
                    val stable = createStableTemp()
                    if (stable != null) {
                        resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                        val side = createSidecarNode(0L, ResumeSidecar.SHA256_EMPTY)
                        if (side != null) {
                            sidecarNode = side
                            crossRunActive = true
                            resumableWireTemp = stable
                            lastCheckpointReceived = 0L
                            return stable to 0L
                        } else {
                            sidecarNode = null
                            lastCheckpointReceived = -1L
                        }
                        runCatching { if (stable.exists()) deps.fs.delete(stable) }
                        temps.removeAll { it.node === stable }
                        tempNames.remove(resumeTempName)
                        resumeDigest = null
                    }
                }
            }
            // Non-cross-run / key-unavailable fallback temp also tracks its
            // wire digest for resumed-ranged-retry final re-verification.
            resumeDigest = ResumeSidecar.DigestAccumulator.empty()
            return newTemp() to 0L
        }

        fun deleteCreatedTargetIfStillOurs(target: FsNode, expectedName: String) {
            val children = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
            val current = children.firstOrNull {
                it.isFile && it.name == expectedName && (it === target || it.uri == target.uri)
            } ?: return
            runCatching { if (current.exists()) deps.fs.delete(current) }
        }

        suspend fun copyVerifiedTarget(
            source: FsNode,
            targetName: String,
            expectedSize: Long,
            expectedHash: String,
        ): FsNode {
            val target = deps.fs.createFile(parent, mime, targetName)
                ?: throw IOException("Cannot create local file $targetName")
            if (target.name != targetName) {
                runCatching { if (target.exists()) deps.fs.delete(target) }
                throw IOException("target appeared during download, kept existing: $targetName")
            }
            try {
                var copied = 0L
                val input = deps.fs.openInput(source)
                    ?: throw IOException("Cannot read temp file for $baseName")
                input.use { inp ->
                    val out = deps.fs.openOutput(target, "wt")
                        ?: throw IOException("Cannot write local file $targetName")
                    out.use { o ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                o.write(buffer, 0, n)
                                copied += n
                            }
                        }
                    }
                }
                if (expectedSize >= 0L && copied != expectedSize) {
                    throw IOException("local copy of $targetName is incomplete ($copied of $expectedSize bytes)")
                }
                val current = deps.fs.children(parent)
                    .firstOrNull {
                        it.isFile && it.name == targetName && (it === target || it.uri == target.uri)
                    }
                    ?: throw IOException("download of $targetName could not be verified after copy")
                val actualSize = if (current.size >= 0L) current.size else copied
                if (expectedSize >= 0L && actualSize != expectedSize) {
                    throw IOException(
                        "download of $targetName size mismatch after copy ($actualSize, expected $expectedSize)",
                    )
                }
                val actualHash = hashNode(current)
                if (actualHash == null || actualHash != expectedHash) {
                    throw IOException("download of $targetName hash verification failed after copy")
                }
                return current
            } catch (e: Exception) {
                deleteCreatedTargetIfStillOurs(target, targetName)
                throw e
            }
        }

        suspend fun restoreBackupFromTrash(backup: FsNode): Boolean {
            val renamed = runCatching { deps.fs.rename(backup, baseName) }.getOrDefault(false) &&
                deps.fs.children(parent).any { it.isFile && it.name == baseName }
            if (renamed) return true
            // Verified copy-back fallback when the provider cannot rename.
            // Refuse to overwrite anything that appeared under baseName.
            val children = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
            if (children.any { it.isFile && it.name == baseName }) return false
            if (!backup.exists() || !backup.isFile) return false
            val expectedSize = backup.size
            if (expectedSize < 0L) return false
            val sourceHash = hashNode(backup) ?: return false
            val target = try {
                deps.fs.createFile(parent, mime, baseName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return false
            if (target.name != baseName) {
                runCatching { if (target.exists()) deps.fs.delete(target) }
                return false
            }
            return try {
                var copied = 0L
                val input = deps.fs.openInput(backup)
                    ?: throw IOException("Cannot read backup for $baseName")
                input.use { inp ->
                    val out = deps.fs.openOutput(target, "wt")
                        ?: throw IOException("Cannot write restored file $baseName")
                    out.use { o ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                o.write(buffer, 0, n)
                                copied += n
                            }
                        }
                    }
                }
                if (copied != expectedSize) throw IOException("restored copy of $baseName is incomplete")
                val current = deps.fs.children(parent)
                    .firstOrNull {
                        it.isFile && it.name == baseName && (it === target || it.uri == target.uri)
                    }
                    ?: throw IOException("restored target $baseName is missing")
                val actualSize = if (current.size >= 0L) current.size else copied
                if (actualSize != expectedSize) throw IOException("restored target $baseName has the wrong size")
                val actualHash = hashNode(current)
                if (actualHash == null || actualHash != sourceHash) {
                    throw IOException("restored target $baseName failed verification")
                }
                runCatching { if (backup.exists()) deps.fs.delete(backup) }
                true
            } catch (e: Exception) {
                deleteCreatedTargetIfStillOurs(target, baseName)
                if (e is CancellationException) throw e
                false
            }
        }

        try {
            val initialTemp = adoptExistingOrCreateTemp()
            var temp: FsNode = initialTemp.first
            var offset = initialTemp.second
            var observedTotal: Long? = null
            var verifiedResponseChecksum: ServerChecksum? = null
            var appendRestarts = 0
            var unsatisfiableRestarts = 0
            var attempt = 0
            var lastError: IOException? = null
            var completed = false

            fun resetToZero() {
                val oldTemp = temp
                val wasCrossRun = crossRunActive && resumableWireTemp === oldTemp
                deleteTempNode(oldTemp)
                if (wasCrossRun) {
                    deleteSidecar()
                    val stable = createStableTemp()
                    if (stable != null) {
                        resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                        val side = createSidecarNode(0L, ResumeSidecar.SHA256_EMPTY)
                        if (side != null) {
                            sidecarNode = side
                            crossRunActive = true
                            temp = stable
                            resumableWireTemp = stable
                            lastCheckpointReceived = 0L
                        } else {
                            runCatching { if (stable.exists()) deps.fs.delete(stable) }
                            temps.removeAll { it.node === stable }
                            tempNames.remove(resumeTempName)
                            resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                            crossRunActive = false
                            resumableWireTemp = null
                            lastCheckpointReceived = -1L
                            deleteSidecar()
                            temp = newTemp()
                        }
                    } else {
                        resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                        crossRunActive = false
                        resumableWireTemp = null
                        lastCheckpointReceived = -1L
                        deleteSidecar()
                        temp = newTemp()
                    }
                } else {
                    if (crossRunActive) disableResumeDurability()
                    // Every new temp starts with a fresh wire digest (including
                    // non-cross-run/key-unavailable ranged retries).
                    resumeDigest = ResumeSidecar.DigestAccumulator.empty()
                    lastCheckpointReceived = -1L
                    temp = newTemp()
                }
                offset = 0L
                // A reset discards all resumed bytes and performs a full GET.
                resumeUsed = false
                observedTotal = null
            }

            fun validateResumeTotal(total: Long?) {
                if (total == null) return
                if (knownExpected && total != expectedRemoteSize) {
                    throw IOException(
                        "download size mismatch for $baseName (server total $total, expected $expectedRemoteSize)",
                    )
                }
                if (total > capTotal) {
                    throw IOException(
                        "remote file $baseName is larger than the download limit ($total bytes)",
                    )
                }
                val previous = observedTotal
                if (previous != null && previous != total) {
                    throw IOException(
                        "remote file size changed during resumed download for $baseName ($previous -> $total)",
                    )
                }
                observedTotal = total
            }

            fun verifyTempSize(expected: Long, startOffset: Long): Boolean {
                val actual = temp.size
                // Providers may report an unknown (-1) size for newly created
                // temps; trust bytes counted by this invocation (bounded by
                // the remaining cap) in that case.
                if (actual < 0L) return true
                if (actual == expected) return true
                if (startOffset > 0) {
                    if (appendRestarts < 1) {
                        appendRestarts++
                        resetToZero()
                        return false
                    }
                    throw IOException(
                        "download temp file $baseName was not appended correctly ($actual bytes, expected $expected)",
                    )
                }
                throw LocalWriteException(
                    "Cannot write temp file for $baseName (got $actual bytes, expected $expected)",
                )
            }

            suspend fun writeRaw(
                input: InputStream,
                startOffset: Long,
                maxResponseBytes: Long,
            ): WriteAttempt {
                val mode = if (startOffset > 0) "wa" else "wt"
                val activeDigest = resumeDigest
                    ?: throw LocalWriteException("Cannot verify download temp digest for $baseName")
                var output: OutputStream? = null
                fun openOutputOrThrow(): OutputStream {
                    output?.let { return it }
                    val opened = try {
                        deps.fs.openOutput(temp, mode)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw LocalWriteException(
                            "Cannot write temp file for $baseName: ${e.message}",
                            e,
                        )
                    } ?: throw LocalWriteException("Cannot write temp file for $baseName")
                    output = opened
                    return opened
                }
                var written = 0L
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                return try {
                    try {
                        // Fresh overwrite opens eagerly so an empty response
                        // still truncates the temp. Resumed appends open
                        // lazily only on the first new byte, avoiding zero-byte
                        // `wa` opens that can bump temp mtime/retention.
                        if (startOffset == 0L) openOutputOrThrow()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = try {
                                input.read(buffer)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: DownloadSizeLimitException) {
                                throw e
                            } catch (e: IOException) {
                                throw SourceReadException(e)
                            }
                            if (n < 0) break
                            if (n > 0) {
                                if (written + n > maxResponseBytes) {
                                    throw InvalidResponseException(
                                        "download range length mismatch for $baseName (more than $maxResponseBytes bytes)",
                                    )
                                }
                                val out = openOutputOrThrow()
                                try {
                                    out.write(buffer, 0, n)
                                } catch (e: IOException) {
                                    throw LocalWriteException(
                                        "Cannot write temp file for $baseName: ${e.message}",
                                        e,
                                    )
                                }
                                activeDigest.update(buffer, 0, n)
                                written += n
                            }
                        }
                    } catch (e: Throwable) {
                        val out = output
                        output = null
                        try {
                            out?.close()
                        } catch (_: Throwable) {
                            // Preserve the primary failure while closing.
                        }
                        throw e
                    }
                    val out = output
                    output = null
                    if (out != null) {
                        try {
                            out.close()
                        } catch (e: IOException) {
                            throw LocalWriteException(
                                "Cannot write temp file for $baseName: ${e.message}",
                                e,
                            )
                        }
                    }
                    WriteAttempt(written)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SourceReadException) {
                    WriteAttempt(written, e.error)
                } catch (e: DownloadSizeLimitException) {
                    throw e
                } catch (e: InvalidResponseException) {
                    throw e
                } catch (e: LocalWriteException) {
                    throw e
                } catch (e: IOException) {
                    throw LocalWriteException("Cannot write temp file for $baseName: ${e.message}", e)
                }
            }

            suspend fun attemptOnce(): Boolean {
                if (offset > 0 && !canRangeResume) resetToZero()
                val requestOffset = offset
                if (requestOffset > 0) resumeUsed = true
                var responseBase = requestOffset
                val progressCallback: ((Long) -> Unit)? = onProgress?.let { callback ->
                    { bytesRead -> callback(responseBase + bytesRead) }
                }
                val result: RangeGetResult = try {
                    if (progressCallback != null) {
                        client.openGetRangeWithProgress(
                            remotePath,
                            requestOffset,
                            strongIfMatch,
                            if (requestOffset > 0 && useIfRange) strongResumeEtag else null,
                            expectedResponseEtag,
                            progressCallback,
                        )
                    } else {
                        client.openGetRange(
                            remotePath,
                            requestOffset,
                            strongIfMatch,
                            if (requestOffset > 0 && useIfRange) strongResumeEtag else null,
                            expectedResponseEtag,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InvalidResponseException) {
                    throw e
                } catch (e: HttpStatusException) {
                    if (e.code in RETRYABLE_DOWNLOAD_HTTP_CODES) {
                        throw RetryableDownloadException(
                            "download $baseName failed (HTTP ${e.code})",
                            e,
                            e.retryAfterSeconds,
                        )
                    }
                    throw e
                } catch (e: IOException) {
                    throw RetryableDownloadException(
                        "download $baseName failed: ${e.message ?: "network error"}",
                        e,
                    )
                }
                return when (result) {
                    is RangeGetResult.PreconditionFailed -> throw IOException(result.message)
                    is RangeGetResult.Unsatisfiable -> {
                        validateResumeTotal(result.total)
                        val failure = IOException(result.message)
                        if (offset > 0 && unsatisfiableRestarts < 1) {
                            unsatisfiableRestarts++
                            lastError = failure
                            resetToZero()
                            false
                        } else {
                            throw failure
                        }
                    }
                    is RangeGetResult.Full -> {
                        val body = result.body
                        try {
                            val currentSize = temp.size
                            if (offset > 0 || currentSize > 0L) resetToZero()
                            responseBase = 0L
                            val limited = SizeLimitedInputStream(body.byteStream(), capTotal, baseName)
                            val w = writeRaw(limited, 0L, capTotal)
                            if (!verifyTempSize(w.written, 0L)) return false
                            offset = w.written
                            checkpointResumeSidecar(offset)
                            if (w.sourceError != null) {
                                throw RetryableDownloadException(
                                    "download $baseName interrupted: ${w.sourceError.message ?: "read error"}",
                                    w.sourceError,
                                )
                            }
                            if (knownExpected && offset != expectedRemoteSize) {
                                if (offset > expectedRemoteSize) {
                                    throw IOException(
                                        "download size mismatch for $baseName (got $offset, expected $expectedRemoteSize)",
                                    )
                                }
                                throw RetryableDownloadException(
                                    "download $baseName incomplete (got $offset of $expectedRemoteSize bytes)",
                                )
                            }
                            verifiedResponseChecksum = result.checksum
                            true
                        } finally {
                            runCatching { body.close() }
                        }
                    }
                    is RangeGetResult.Partial -> {
                        // DAV-09 limitation: a Digest header on a 206 response
                        // covers only that returned byte range, not the whole
                        // assembled file, so it is intentionally ignored as a
                        // full-file checksum. The listing checksum (when
                        // present) is still verified over the assembled raw
                        // wire temp before decryption/promotion below.
                        val body = result.body
                        try {
                            val start = result.start
                            val end = result.endInclusive
                            if (start != offset) {
                                throw InvalidResponseException(
                                    "malformed range response for $baseName (starts at $start, expected $offset)",
                                )
                            }
                            if (end < start) {
                                throw InvalidResponseException(
                                    "malformed range response for $baseName (end $end before start $start)",
                                )
                            }
                            validateResumeTotal(result.total)
                            if (result.total != null && result.total <= end) {
                                throw InvalidResponseException(
                                    "malformed range response for $baseName (total ${result.total} <= end $end)",
                                )
                            }
                            // A wildcard complete-length cannot verify that a
                            // 206 covers the whole file. Only accept it when the
                            // listing gave a known size we can verify against.
                            if (result.total == null && !knownExpected) {
                                throw IOException(
                                    "server did not report the total size for a ranged response for $baseName",
                                )
                            }
                            if (end >= capTotal) {
                                throw IOException(
                                    "download size mismatch for $baseName (range end $end exceeds limit $capTotal)",
                                )
                            }
                            val rangeLen = end - start + 1
                            val remaining = capTotal - offset
                            if (rangeLen > remaining) {
                                throw IOException(
                                    "download size mismatch for $baseName (range $rangeLen bytes exceeds remaining $remaining)",
                                )
                            }
                            // Bound each response so resumed attempts can never
                            // exceed the total cap, and reject bytes beyond the
                            // advertised Content-Range length.
                            val limited = SizeLimitedInputStream(body.byteStream(), remaining, baseName)
                            val startOffset = offset
                            responseBase = startOffset
                            val w = writeRaw(limited, startOffset, rangeLen)
                            val newOffset = startOffset + w.written
                            if (!verifyTempSize(newOffset, startOffset)) {
                                if (w.sourceError != null) {
                                    throw RetryableDownloadException(
                                        "download $baseName interrupted: ${w.sourceError.message ?: "read error"}",
                                        w.sourceError,
                                    )
                                }
                                return false
                            }
                            offset = newOffset
                            checkpointResumeSidecar(offset)
                            if (w.sourceError != null) {
                                throw RetryableDownloadException(
                                    "download $baseName interrupted: ${w.sourceError.message ?: "read error"}",
                                    w.sourceError,
                                )
                            }
                            if (w.written < rangeLen) {
                                throw RetryableDownloadException(
                                    "download $baseName incomplete (range ${w.written} of $rangeLen bytes)",
                                )
                            }
                            val targetTotal = if (knownExpected) expectedRemoteSize else observedTotal
                            if (targetTotal != null) {
                                if (offset > targetTotal) {
                                    throw IOException(
                                        "download size mismatch for $baseName (got $offset, expected $targetTotal)",
                                    )
                                }
                                if (offset < targetTotal) return false
                            }
                            true
                        } finally {
                            runCatching { body.close() }
                        }
                    }
                }
            }

            if (knownExpected && offset > 0L && offset == expectedRemoteSize) {
                // A complete adopted cross-run temp (e.g. cancelled during
                // promote) needs no GET; verify and promote it directly.
                completed = true
            } else {
                while (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                    currentCoroutineContext().ensureActive()
                    attempt++
                    try {
                        if (attemptOnce()) {
                            completed = true
                            break
                        }
                        if (attempt < MAX_DOWNLOAD_ATTEMPTS) onRetry?.invoke()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RetryableDownloadException) {
                        lastError = (e.cause as? IOException) ?: IOException(e.message)
                        if (attempt >= MAX_DOWNLOAD_ATTEMPTS) {
                            retryableExhausted = true
                            throw lastError!!
                        }
                        onRetry?.invoke()
                        val backoff = retryAfterDelayMs(e.retryAfterSeconds)
                            ?: (DOWNLOAD_RETRY_BACKOFF_MS * attempt)
                        delay(backoff)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!completed) {
                retryableExhausted = true
                throw lastError ?: IOException(
                    "download $baseName did not complete within $MAX_DOWNLOAD_ATTEMPTS attempts",
                )
            }

            // Final size verification: known listing size must match the raw
            // wire bytes exactly (ciphertext size for encrypted downloads).
            // When the provider reports temp size -1, use counted bytes.
            val wireSize = if (temp.size >= 0L) temp.size else offset
            if (knownExpected && wireSize != expectedRemoteSize) {
                throw IOException(
                    "download size mismatch for $baseName (got $wireSize, expected $expectedRemoteSize)",
                )
            }

            // Close the concurrent local-tamper window: re-verify the final
            // raw wire temp (ciphertext for encrypted rules, wire bytes for
            // plain) against the streaming accumulator/sidecar digest before
            // checksum/decrypt/promote. Every temp maintains a wire digest
            // (cross-run stable pair, non-cross-run, or key-unavailable), so
            // any ranged retry/resume (resumeUsed) is always re-verified; a
            // missing digest fails closed instead of skipping. A full 200
            // reset clears resumeUsed and allocates a fresh accumulator. One
            // bounded-memory streaming pass with cooperative cancellation;
            // mismatch fails safe (temp+sidecar discarded by outer cleanup,
            // old local file/record untouched).
            val expectedDigest = resumeDigest
            if (resumeUsed) {
                if (expectedDigest == null) {
                    throw IOException("download temp digest mismatch for $baseName (digest unavailable)")
                }
                val expectedBytes = expectedDigest.bytesRead
                if (expectedBytes != wireSize) {
                    throw IOException(
                        "download temp digest mismatch for $baseName (got $wireSize bytes, expected $expectedBytes)",
                    )
                }
                val expectedHex = expectedDigest.snapshotHex()
                    ?: throw IOException("download temp digest mismatch for $baseName (digest unavailable)")
                val digestContext = currentCoroutineContext()
                digestContext.ensureActive()
                val digestInput = try {
                    deps.fs.openInput(temp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException(
                        "download temp digest mismatch for $baseName (cannot open temp: ${e.message ?: "I/O error"})",
                        e,
                    )
                } ?: throw IOException("download temp digest mismatch for $baseName (temp unavailable)")
                val actualDigest = try {
                    digestInput.use { input ->
                        ResumeSidecar.DigestAccumulator.read(
                            input = input,
                            maxBytes = expectedBytes,
                            onRead = { digestContext.ensureActive() },
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException(
                        "download temp digest mismatch for $baseName (read failed: ${e.message ?: "I/O error"})",
                        e,
                    )
                }
                val actualHex = if (actualDigest.bytesRead == expectedBytes) {
                    actualDigest.snapshotHex()
                } else {
                    null
                }
                if (actualHex == null || !ResumeSidecar.sha256Matches(expectedHex, actualHex)) {
                    throw IOException("download temp digest mismatch for $baseName")
                }
            }

            // DAV-09: verify server checksum metadata over raw wire bytes
            // BEFORE decryption/promotion (encrypted rules checksum ciphertext;
            // unencrypted rules match plaintext). Mismatch discards the temp
            // file in the outer cleanup and never touches an existing target.
            val checksumsToVerify = listOfNotNull(listedChecksum, verifiedResponseChecksum)
            for (checksum in checksumsToVerify) {
                currentCoroutineContext().ensureActive()
                val input = deps.fs.openInput(temp)
                    ?: throw IOException("Cannot read temp file for $baseName to verify checksum")
                val ok = input.use { Checksum.verify(it, checksum) }
                if (!ok) {
                    throw IOException("download checksum mismatch for $baseName (${checksum.algorithm.id})")
                }
            }
            checksumVerified = checksumsToVerify.isNotEmpty()

            // SYNC-02 post-resume verification: after a resumed assembly the
            // raw temp must be proven against the current remote content before
            // any decryption/promotion. Server checksum verification above is
            // preferred (no extra body download); otherwise stream the remote
            // bytes once in bounded memory and compare the wire SHA-256 with
            // the assembled temp. Failure discards temp/sidecar and promotes
            // nothing (outer cleanup leaves old local file/record untouched).
            if (verifyRemoteContent && resumeUsed && !checksumVerified) {
                currentCoroutineContext().ensureActive()
                verifyRemoteWireMatchesTemp(
                    client = client,
                    remotePath = remotePath,
                    label = baseName,
                    temp = temp,
                    expectedWireSize = wireSize,
                    expectedEtag = expectedResponseEtag ?: strongResumeEtag,
                    action = "resumed download",
                )
            }

            var plaintextSize: Long? = null
            if (rule.encryptionEnabled) {
                // Decrypt the complete ciphertext temp into a separate plain
                // temp; always remove the ciphertext temp afterwards. The
                // cipher input stream stays open for exactly as long as the
                // decrypt attempt (closing it even if the output cannot open).
                val cipherTemp = temp
                // Once decryption starts the wire partial is no longer kept
                // for cross-run resume; the cipher temp is removed in finally.
                resumableWireTemp = null
                resumeDigest = null
                currentCoroutineContext().ensureActive()
                val plainTemp = newTemp()
                try {
                    currentCoroutineContext().ensureActive()
                    val input = deps.fs.openInput(cipherTemp)
                        ?: throw IOException("Cannot read temp file for $baseName")
                    var decryptedBytes = 0L
                    input.use { inp ->
                        val output = deps.fs.openOutput(plainTemp, "wt")
                            ?: throw IOException("Cannot write temp file for $baseName")
                        output.use { out ->
                            val counting = object : OutputStream() {
                                override fun write(b: Int) {
                                    out.write(b)
                                    decryptedBytes++
                                }

                                override fun write(b: ByteArray, off: Int, len: Int) {
                                    out.write(b, off, len)
                                    decryptedBytes += len
                                }

                                override fun flush() = out.flush()
                                override fun close() = out.close()
                            }
                            FileCrypto.decrypt(inp, counting, passphrase)
                        }
                    }
                    plaintextSize = decryptedBytes
                    currentCoroutineContext().ensureActive()
                } finally {
                    deleteTempNode(cipherTemp)
                }
                temp = plainTemp
            }

            currentCoroutineContext().ensureActive()
            val finalTemp = temp
            val localSize = if (finalTemp.size >= 0L) finalTemp.size else (plaintextSize ?: wireSize)
            val localModified = finalTemp.lastModified
            val localHash = hashNode(finalTemp)
                ?: throw IOException("cannot verify content hash of downloaded $baseName")

            // Race guard: the planner only downloads absent files (unless an
            // explicit, conditional replace was requested). Never overwrite an
            // unexpected existing file; for replace, back it up first and restore
            // it if promoting the verified temp file fails.
            currentCoroutineContext().ensureActive()
            val snapshotGuard = replaceExisting &&
                (expectedLocalHash != null || expectedLocalSize != null || expectedLocalModified != null)
            val existing = deps.fs.children(parent).firstOrNull { it.isFile && it.name == baseName }
            if (existing == null) {
                if (snapshotGuard) {
                    throw IOException("local file changed during download, kept existing: $baseName")
                }
            }
            if (existing != null) {
                if (!replaceExisting) {
                    throw IOException("target appeared during download, kept existing: $baseName")
                }
                // Guard against a local edit racing the conditional GET: only
                // replace the exact local snapshot the planner saw as unchanged.
                // Unknown snapshot metadata is unconfirmable -> fail safely.
                if (snapshotGuard) {
                    if (expectedLocalHash != null) {
                        val currentHash = hashNode(existing)
                        if (currentHash == null || currentHash != expectedLocalHash) {
                            throw IOException("local file changed during download, kept existing: $baseName")
                        }
                    } else {
                        if (expectedLocalSize == null || expectedLocalSize < 0L ||
                            expectedLocalModified == null || expectedLocalModified <= 0L
                        ) {
                            throw IOException(
                                "cannot confirm local file unchanged during download, kept existing: $baseName",
                            )
                        }
                        val currentSize = existing.size
                        if (currentSize < 0L || currentSize != expectedLocalSize) {
                            throw IOException("local file changed during download, kept existing: $baseName")
                        }
                        val currentModified = existing.lastModified
                        if (currentModified <= 0L || currentModified != expectedLocalModified) {
                            throw IOException("local file changed during download, kept existing: $baseName")
                        }
                    }
                }
                // Move the old file straight into local trash naming; restore
                // it if promoting the verified temp file fails, and otherwise
                // keep it there instead of deleting outright.
                val backup = try {
                    moveLocalToTrash(
                        parent, existing, baseName, deps.clock.now(),
                        root = root,
                        allowCopyFallback = true,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException(
                        "could not back up existing $baseName before replacing; kept previous file: ${e.message}",
                        e,
                    )
                }
                val backupName = backup.name
                val renamed = deps.fs.rename(finalTemp, baseName) &&
                    deps.fs.children(parent).any { it.isFile && it.name == baseName }
                if (renamed) {
                    val replaced = deps.fs.children(parent).firstOrNull { it.isFile && it.name == baseName }
                        ?: throw IOException("download of $baseName could not be verified after replace")
                    promotedNode = finalTemp
                    deleteSidecar()
                    return DownloadedFile(
                        uri = replaced.uri,
                        localSize = localSize,
                        localModified = replaced.lastModified,
                        remoteSize = effectiveRecordRemoteSize(expectedRemoteSize, localSize),
                        wireBytes = effectiveDownloadWireBytes(rule, expectedRemoteSize, localSize),
                        localHash = localHash,
                        checksumVerified = checksumVerified,
                        resumeUsed = resumeUsed,
                    )
                }
                // Provider cannot rename temp -> target (or reported false):
                // copy the verified temp into a fresh target. Failure removes
                // only the target we created and restores the trash backup.
                val copied: FsNode
                try {
                    copied = copyVerifiedTarget(finalTemp, baseName, localSize, localHash)
                } catch (e: CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { restoreBackupFromTrash(backup) }
                    }
                    throw e
                } catch (e: Exception) {
                    val restored = try {
                        withContext(kotlinx.coroutines.NonCancellable) { restoreBackupFromTrash(backup) }
                    } catch (_: CancellationException) {
                        false
                    } catch (_: Exception) {
                        false
                    }
                    val detail = e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                    if (restored) {
                        throw IOException(
                            "could not replace existing $baseName; previous file restored$detail",
                            e,
                        )
                    }
                    throw IOException(
                        "could not replace existing $baseName; previous file was not restored and remains safely in trash" +
                            (backupName?.let { " as $it" } ?: "") + detail,
                        e,
                    )
                }
                deleteTempNode(finalTemp)
                deleteSidecar()
                return DownloadedFile(
                    uri = copied.uri,
                    localSize = localSize,
                    localModified = copied.lastModified,
                    remoteSize = effectiveRecordRemoteSize(expectedRemoteSize, localSize),
                    wireBytes = effectiveDownloadWireBytes(rule, expectedRemoteSize, localSize),
                    localHash = localHash,
                    checksumVerified = checksumVerified,
                    resumeUsed = resumeUsed,
                )
            }
            val renamed = deps.fs.rename(finalTemp, baseName)
            if (renamed) {
                val moved = deps.fs.children(parent).firstOrNull { it.isFile && it.name == baseName }
                if (moved != null) {
                    promotedNode = finalTemp
                    deleteSidecar()
                    return DownloadedFile(
                        uri = moved.uri,
                        localSize = localSize,
                        localModified = moved.lastModified,
                        remoteSize = effectiveRecordRemoteSize(expectedRemoteSize, localSize),
                        wireBytes = effectiveDownloadWireBytes(rule, expectedRemoteSize, localSize),
                        localHash = localHash,
                        checksumVerified = checksumVerified,
                        resumeUsed = resumeUsed,
                    )
                }
                // The provider reported success but the file is not listed
                // under the real name yet. Accept only a derived sibling URI
                // that exists and matches the verified size exactly.
                val derived = deps.fs.siblingUri(rule.localTreeUri, finalTemp, baseName)
                val node = derived?.let { deps.fs.single(it) }
                if (node != null && node.exists() && node.isFile &&
                    (localSize < 0 || node.size == localSize)
                ) {
                    promotedNode = finalTemp
                    deleteSidecar()
                    return DownloadedFile(
                        uri = node.uri,
                        localSize = localSize,
                        localModified = node.lastModified,
                        remoteSize = effectiveRecordRemoteSize(expectedRemoteSize, localSize),
                        wireBytes = effectiveDownloadWireBytes(rule, expectedRemoteSize, localSize),
                        localHash = localHash,
                        checksumVerified = checksumVerified,
                        resumeUsed = resumeUsed,
                    )
                }
                throw IOException("download of $baseName could not be verified after rename — it will be retried")
            }

            // Provider refused rename: copy temp -> target (non-atomic; a
            // process kill mid-copy is cleaned up on the next successful run
            // as a size conflict, never silently treated as complete).
            val target = deps.fs.createFile(parent, mime, baseName)
                ?: throw IOException("Cannot create local file $baseName")
            val targetName = target.name
            if (targetName != null && targetName != baseName) {
                runCatching { deps.fs.delete(target) }
                throw IOException("target appeared during download, kept existing: $baseName")
            }
            try {
                val input = deps.fs.openInput(finalTemp)
                    ?: throw IOException("Cannot read temp file for $baseName")
                input.use { inp ->
                    val out = deps.fs.openOutput(target, "wt")
                        ?: throw IOException("Cannot write local file $baseName")
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    out.use { o ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buffer)
                            if (n < 0) break
                            if (n > 0) o.write(buffer, 0, n)
                        }
                    }
                }
            } catch (e: Exception) {
                // Never leave a partial file under the real name on failure.
                runCatching { deps.fs.delete(target) }
                throw e
            }
            deleteTempNode(finalTemp)
            deleteSidecar()
            return DownloadedFile(
                uri = target.uri,
                localSize = localSize,
                localModified = target.lastModified,
                remoteSize = effectiveRecordRemoteSize(expectedRemoteSize, localSize),
                wireBytes = effectiveDownloadWireBytes(rule, expectedRemoteSize, localSize),
                localHash = localHash,
                checksumVerified = checksumVerified,
                resumeUsed = resumeUsed,
            )
        } catch (e: CancellationException) {
            val refreshed = runCatching { refreshResumeSidecarOnAbort() }.getOrDefault(false)
            val keep = refreshed && canKeepResumablePartial()
            cleanupTemps(keepResumable = keep)
            throw e
        } catch (e: Exception) {
            val refreshed = if (retryableExhausted && canKeepResumablePartial()) {
                runCatching { refreshResumeSidecarOnAbort() }.getOrDefault(false)
            } else {
                false
            }
            val keep = retryableExhausted && refreshed && canKeepResumablePartial()
            cleanupTemps(keepResumable = keep)
            throw e
        }
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes).also { random.nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    // -- trash ---------------------------------------------------------------

    private fun findLocalParent(root: FsNode, relativePath: String): FsNode? {
        val dirPart = relativePath.substringBeforeLast('/', "")
        if (dirPart.isEmpty()) return root
        var current = root
        for (segment in dirPart.split('/')) {
            current = deps.fs.children(current)
                .firstOrNull { it.isDirectory && it.name == segment }
                ?: return null
        }
        return current
    }

    /** Unique hidden sibling name: `.wds-trash-<UTC timestamp>-<originalName>`. */
    private fun uniqueLocalTrashName(
        parent: FsNode,
        baseName: String,
        nowMs: Long,
        reserved: Set<String> = emptySet(),
    ): String {
        val stamp = formatTrashStamp(nowMs)
        val existing = runCatching { deps.fs.children(parent).mapNotNull { it.name }.toSet() }
            .getOrDefault(emptySet()) + reserved
        val first = "$LOCAL_TRASH_PREFIX$stamp-$baseName"
        if (first !in existing) return first
        var index = 2
        while (index < MAX_LOCAL_TRASH_NAME_ATTEMPTS + 2) {
            val candidate = "$first-$index"
            if (candidate !in existing) return candidate
            index++
        }
        throw IOException("could not find a unique local trash name for $baseName")
    }

    /**
     * Reserves a unique local trash sibling name before a durable journaled
     * intent (per-parent mutex + in-memory reservation set), so the persisted
     * backupRef names the exact file the later move will create. Listing
     * failures fail closed instead of guessing from an empty directory.
     * Callers must pass the name to [moveLocalToTrash] or release the
     * reservation when the intent is rejected before any move.
     */
    private suspend fun prepareLocalTrashName(
        parent: FsNode,
        baseName: String,
        nowMs: Long,
    ): String = localTrashMutexes.computeIfAbsent(parent.uri) { Mutex() }.withLock {
        val reserved = localTrashReservations.computeIfAbsent(parent.uri) {
            ConcurrentHashMap.newKeySet()
        }
        val existing = try {
            deps.fs.children(parent).mapNotNull { it.name }.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(
                "could not list local folder to select a trash name for $baseName: " +
                    (e.message ?: e.javaClass.simpleName),
                e,
            )
        } + reserved
        val stamp = formatTrashStamp(nowMs)
        val first = "$LOCAL_TRASH_PREFIX$stamp-$baseName"
        val name = if (first !in existing) {
            first
        } else {
            var candidate: String? = null
            var index = 2
            while (index < MAX_LOCAL_TRASH_NAME_ATTEMPTS + 2) {
                val next = "$first-$index"
                if (next !in existing) {
                    candidate = next
                    break
                }
                index++
            }
            candidate ?: throw IOException("could not find a unique local trash name for $baseName")
        }
        reserved += name
        name
    }

    private fun releaseLocalTrashReservation(parentUri: String, name: String) {
        localTrashReservations[parentUri]?.remove(name)
    }

    /**
     * Moves [node] into a hidden trash sibling in [parent]. Tries the
     * provider's rename first and falls back to copy-then-delete only when
     * rename is unsupported AND the complete copy was verified; the original
     * is never deleted without a confirmed trash copy. Returns the moved
     * trash node. Failure leaves the original untouched (throws IOException).
     * A journal-prepared move ([preparedName]) revalidates uniqueness under
     * the move lock, moves to the exact target and verifies the actual trash
     * node matches it; provider suffix/rename mismatches fail closed and
     * restore the original path when possible.
     */
    private suspend fun moveLocalToTrash(
        parent: FsNode,
        node: FsNode,
        baseName: String,
        nowMs: Long,
        root: FsNode? = null,
        allowCopyFallback: Boolean = true,
        preparedName: String? = null,
    ): FsNode {
        return try {
            moveLocalToTrashInternal(
                parent, node, baseName, nowMs, root, allowCopyFallback, preparedName,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalTrashMoveFailure) {
            throw e
        } catch (e: Exception) {
            if (preparedName != null) {
                throw LocalTrashMoveFailure(
                    null,
                    e.message ?: "could not move $baseName to trash",
                    e,
                )
            }
            throw e
        }
    }

    /**
     * Verifies a provider rename performed for a prepared journaled move.
     * Exact target match succeeds; a suffixed/renamed node is restored to the
     * original [baseName] when possible and otherwise reported as failure
     * with the actual safe trash reference (never a mismatched backupRef).
     */
    private suspend fun verifyPreparedLocalRename(
        parent: FsNode,
        node: FsNode,
        baseName: String,
        targetName: String,
        beforeNames: Set<String>,
    ): FsNode {
        val afterChildren = try {
            deps.fs.children(parent)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (afterChildren != null) {
            afterChildren.firstOrNull { it.isFile && it.exists() && it.name == targetName }
                ?.let { return it }
        } else if (node.exists() && node.isFile && node.name == targetName) {
            // Post-move listing unavailable: accept only an exact node-name match.
            return node
        }
        val after = afterChildren.orEmpty()
        val actualNode = after.firstOrNull { child ->
            val name = child.name ?: return@firstOrNull false
            child.isFile && child.exists() && name != targetName &&
                name != baseName && name !in beforeNames && name.startsWith(targetName)
        } ?: after.firstOrNull { child ->
            val name = child.name ?: return@firstOrNull false
            child.isFile && child.exists() && name != targetName &&
                name != baseName && name !in beforeNames
        } ?: node.takeIf {
            it.exists() && it.isFile && it.name != baseName && it.name != targetName
        }
        val actualName = actualNode?.name
        val originalAbsent = afterChildren == null ||
            after.none { it.isFile && it.exists() && it.name == baseName }
        var restoreAttempted = false
        if (actualNode != null && originalAbsent) {
            restoreAttempted = runCatching { deps.fs.rename(actualNode, baseName) }.getOrDefault(false)
        }
        if (restoreAttempted) {
            val afterRestore = try {
                deps.fs.children(parent)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (afterRestore != null) {
                val original = afterRestore.firstOrNull {
                    it.isFile && it.exists() && it.name == baseName
                }
                val leftover = afterRestore.firstOrNull { child ->
                    val name = child.name ?: return@firstOrNull false
                    child.isFile && child.exists() && name != baseName && name !in beforeNames
                }
                if (original != null && leftover == null) {
                    throw LocalTrashMoveFailure(
                        null,
                        "provider renamed local trash target '$targetName' " +
                            "(got '${actualName.orEmpty()}'); original $baseName restored safely",
                    )
                }
            } else if (actualNode?.name == baseName && actualNode.exists()) {
                throw LocalTrashMoveFailure(
                    null,
                    "provider renamed local trash target '$targetName'; original $baseName restored safely",
                )
            }
        }
        val remainingName = actualNode?.takeIf { it.exists() && it.isFile }?.name ?: actualName
        val safeRef = remainingName?.takeIf {
            it.isNotBlank() && it != baseName && SafetyPaths.isSafeSegment(it) &&
                TransferJournal.isValidRelativePath(it)
        }
        throw LocalTrashMoveFailure(
            safeRef,
            "provider renamed local trash target '$targetName' to " +
                "'${remainingName.orEmpty()}'; failed closed" +
                if (safeRef != null) " with actual trash reference" else " without trash reference",
        )
    }

    private suspend fun moveLocalToTrashInternal(
        parent: FsNode,
        node: FsNode,
        baseName: String,
        nowMs: Long,
        root: FsNode? = null,
        allowCopyFallback: Boolean = true,
        preparedName: String? = null,
    ): FsNode {
        // SYNC-15: only a resolved regular child file under the rule root may
        // be moved/deleted; blank/root/traversal targets and directories fail
        // closed before any provider rename/delete call.
        if (!SafetyPaths.isSafeSegment(baseName)) {
            throw IOException("unsafe local trash target blocked (UNSAFE_PATH)")
        }
        if (node.isDirectory || !node.isFile) {
            throw IOException("local trash target is not a regular file")
        }
        if (SafetyPaths.isRootOrTreeUri(node.uri) || !SafetyPaths.isSafeLocalDeleteUri(node.uri, node.name)) {
            throw IOException("local trash target blocked (ROOT_PROTECTED)")
        }
        if (root != null && !SafetyPaths.isDescendantDocument(root.uri, node.uri)) {
            throw IOException("local trash target is outside the rule root (blocked)")
        }
        val effectiveName = node.name ?: SafetyPaths.documentBaseName(node.uri)
        if (effectiveName == null || effectiveName != baseName) {
            throw IOException("local trash target name mismatch or unknown (blocked)")
        }
        return localTrashMutexes.computeIfAbsent(parent.uri) { Mutex() }.withLock {
            val reserved = localTrashReservations[parent.uri]
            val targetName = preparedName ?: uniqueLocalTrashName(
                parent, baseName, nowMs, reserved ?: emptySet(),
            )
            if (preparedName != null &&
                (!SafetyPaths.isSafeSegment(preparedName) ||
                    !preparedName.startsWith(LOCAL_TRASH_PREFIX))
            ) {
                releaseLocalTrashReservation(parent.uri, preparedName)
                throw LocalTrashMoveFailure(
                    null, "unsafe local trash target blocked (UNSAFE_PATH)",
                )
            }
            try {
                val before: Set<String>
                if (preparedName != null) {
                    // Revalidate under the move lock: listing failures and any
                    // collision at the precomputed target fail closed before
                    // any provider mutation.
                    val children = try {
                        deps.fs.children(parent)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw LocalTrashMoveFailure(
                            null,
                            "could not list local folder before trash move: " +
                                (e.message ?: e.javaClass.simpleName),
                            e,
                        )
                    }
                    before = children.mapNotNull { it.name }.toSet()
                    if (targetName in before) {
                        throw LocalTrashMoveFailure(
                            null, "local trash target already exists: $targetName",
                        )
                    }
                    if (!node.exists() || !node.isFile ||
                        (node.name ?: SafetyPaths.documentBaseName(node.uri)) != baseName
                    ) {
                        throw LocalTrashMoveFailure(
                            null, "local trash source missing or changed: $baseName",
                        )
                    }
                } else {
                    before = runCatching {
                        deps.fs.children(parent).mapNotNull { it.name }.toSet()
                    }.getOrDefault(emptySet())
                }
                val renamed = runCatching { deps.fs.rename(node, targetName) }.getOrDefault(false)
                if (renamed) {
                    if (preparedName != null) {
                        return@withLock verifyPreparedLocalRename(
                            parent, node, baseName, targetName, before,
                        )
                    }
                    val after = runCatching { deps.fs.children(parent) }.getOrDefault(emptyList())
                        .filter { it.isFile && it.exists() }
                    after.firstOrNull { it.name == targetName }?.let { return@withLock it }
                    after.firstOrNull { child ->
                        val n = child.name ?: return@firstOrNull false
                        n !in before && n.startsWith(targetName)
                    }?.let { return@withLock it }
                }
                val sourceStillNamed = if (preparedName != null) {
                    val children = try {
                        deps.fs.children(parent)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw LocalTrashMoveFailure(
                            null,
                            "could not list local folder after trash move: " +
                                (e.message ?: e.javaClass.simpleName),
                            e,
                        )
                    }
                    children.any { it.isFile && it.name == baseName && it.exists() }
                } else {
                    runCatching {
                        deps.fs.children(parent).any {
                            it.isFile && it.name == baseName && it.exists()
                        }
                    }.getOrDefault(false)
                }
                if (!allowCopyFallback) {
                    throw IOException(
                        "could not move $baseName to trash (provider cannot rename; " +
                            "safe replacement requires provider rename support)",
                    )
                }
                if (!sourceStillNamed) {
                    throw IOException("could not move $baseName to trash (source not found after rename)")
                }
                // Fail closed when the provider does not report a size: a short read
                // could otherwise leave a truncated trash copy and delete the original.
                val expected = node.size
                if (expected < 0) {
                    throw IOException("could not move $baseName to trash safely (source size is unknown; refusing copy-then-delete)")
                }
                val copy = deps.fs.createFile(parent, MimeTypes.of(baseName), targetName)
                    ?: throw IOException("could not move $baseName to trash (rename unsupported and copy failed)")
                if (copy.name != targetName) {
                    runCatching { deps.fs.delete(copy) }
                    if (preparedName != null) {
                        throw LocalTrashMoveFailure(
                            null,
                            "could not move $baseName to trash (provider renamed the trash copy)",
                        )
                    }
                    if (copy.name != null) {
                        throw IOException("could not move $baseName to trash (provider renamed the trash copy)")
                    }
                }
                try {
                    var copied = 0L
                    val sourceDigest = MessageDigest.getInstance("SHA-256")
                    val input = deps.fs.openInput(node) ?: throw IOException("Cannot read $baseName")
                    input.use { inp ->
                        val output = deps.fs.openOutput(copy, "wt")
                            ?: throw IOException("Cannot write trash copy of $baseName")
                        output.use { out ->
                            val buffer = ByteArray(COPY_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = inp.read(buffer)
                                if (n < 0) break
                                if (n > 0) {
                                    out.write(buffer, 0, n)
                                    copied += n
                                    sourceDigest.update(buffer, 0, n)
                                    if (copied > expected) {
                                        throw IOException(
                                            "trash copy of $baseName is larger than source ($copied > $expected bytes)",
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (copied != expected) {
                        throw IOException("trash copy of $baseName is incomplete ($copied of $expected bytes)")
                    }
                    if (!copy.exists() || !copy.isFile) {
                        throw IOException("trash copy of $baseName is missing")
                    }
                    if (copy.size != expected) {
                        throw IOException("trash copy of $baseName has the wrong size")
                    }
                    val copyHash = deps.fs.openInput(copy)?.use { ContentHash.sha256(it) }
                        ?: throw IOException("Cannot verify trash copy of $baseName")
                    val copiedSourceHash = ContentHash.hex(sourceDigest.digest())
                    val sourceHashAfterCopy = deps.fs.openInput(node)?.use { ContentHash.sha256(it) }
                        ?: throw IOException("Cannot verify original $baseName after trash copy")
                    if (copyHash != copiedSourceHash || sourceHashAfterCopy != copyHash) {
                        throw IOException("trash copy of $baseName content does not match original")
                    }
                    currentCoroutineContext().ensureActive()
                    if (!deps.fs.delete(node)) {
                        throw IOException("could not remove original $baseName after trash copy")
                    }
                    return@withLock copy
                } catch (e: CancellationException) {
                    runCatching { if (copy.exists()) deps.fs.delete(copy) }
                    throw e
                } catch (e: Exception) {
                    runCatching { if (copy.exists()) deps.fs.delete(copy) }
                    throw if (e is IOException) e else IOException("could not move $baseName to trash: ${e.message}", e)
                }
            } finally {
                if (preparedName != null) {
                    releaseLocalTrashReservation(parent.uri, preparedName)
                }
            }
        }
    }

    private data class RemoteTrashTarget(
        val trashDir: String,
        val entryName: String,
        val destination: String,
    )

    private fun validateRemoteTrashSource(
        rule: FolderRule,
        sourceRelative: String,
        baseName: String,
    ): String {
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        SafetyPaths.validateRelativePath(sourceRelative)?.let {
            throw IOException("unsafe remote trash target blocked (${it.name})")
        }
        SafetyPaths.validateRemoteTarget(rootRemote, sourceRelative)?.let {
            throw IOException("unsafe remote trash target outside rule root (${it.name})")
        }
        if (!SafetyPaths.isSafeSegment(baseName)) {
            throw IOException("unsafe remote trash target blocked (UNSAFE_PATH)")
        }
        val trashDir = WebDavPaths.joinRelativePath(rootRemote, REMOTE_TRASH_DIR)
        SafetyPaths.validateRelativePath(trashDir)?.let {
            throw IOException("unsafe remote trash directory blocked (${it.name})")
        }
        if (sourceRelative == trashDir || sourceRelative.startsWith("$trashDir/")) {
            throw IOException("refusing to trash an entry inside the trash directory (blocked)")
        }
        return trashDir
    }

    /**
     * Precomputes and reserves a unique safe remote trash destination before
     * a durable journal intent so the persisted backupRef exactly names the
     * file the later MOVE will create (per-trash-dir serialization, unique
     * suffixing and encryption naming are all resolved here).
     */
    private suspend fun prepareRemoteTrashTarget(
        client: RemoteApi,
        rule: FolderRule,
        sourceRelative: String,
        baseName: String,
        fileNameKey: SecretKey?,
        nowMs: Long,
    ): RemoteTrashTarget {
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val trashDir = validateRemoteTrashSource(rule, sourceRelative, baseName)
        return remoteTrashMutexes.computeIfAbsent(trashDir) { Mutex() }.withLock {
            val reserved = remoteTrashReservations.computeIfAbsent(trashDir) {
                ConcurrentHashMap.newKeySet()
            }
            val existingNames = runCatching { client.list(trashDir) }.getOrNull()
                ?.mapNotNull { it.fileName.takeIf { name -> name.isNotEmpty() } }
                ?.toSet()
                .orEmpty()
            val stamp = formatTrashStamp(nowMs)
            var attempt = 0
            while (attempt < MAX_LOCAL_TRASH_NAME_ATTEMPTS + 2) {
                val suffix = if (attempt == 0) "" else "-" + (attempt + 1)
                val entryName = remoteTrashEntryName(baseName, rule, fileNameKey, stamp) + suffix
                val destination = WebDavPaths.joinRelativePath(trashDir, entryName)
                SafetyPaths.validateRelativePath(entryName)?.let {
                    throw IOException("unsafe remote trash destination blocked (${it.name})")
                }
                SafetyPaths.validateRemoteTarget(rootRemote, destination)?.let {
                    throw IOException("unsafe remote trash destination outside rule root (${it.name})")
                }
                if (!destination.startsWith("$trashDir/")) {
                    throw IOException("unsafe remote trash destination blocked (UNSAFE_PATH)")
                }
                if (entryName !in existingNames && entryName !in reserved) {
                    reserved += entryName
                    return@withLock RemoteTrashTarget(trashDir, entryName, destination)
                }
                attempt++
            }
            throw IOException("could not find a unique remote trash name for $baseName")
        }
    }

    private fun releaseRemoteTrashTarget(target: RemoteTrashTarget) {
        remoteTrashReservations[target.trashDir]?.remove(target.entryName)
    }

    /**
     * Moves a remote file into `<ruleRoot>/.wds-trash/` using WebDAV MOVE
     * (Overwrite: F, optional If-Match from the listing/record ETag).
     * Unprepared callers retry up to [MAX_REMOTE_TRASH_NAME_ATTEMPTS] unique
     * suffixes when the server reports a conflict (409 is indistinguishable
     * from 412 through the boolean API; a changed source simply fails safely).
     * When [preparedTarget] is supplied (journaled mutation), the exact
     * precomputed destination is used without retry so the durable backupRef
     * matches; pre-MOVE/conflict failures are reported as not-moved (callers
     * omit the never-created backupRef), while transport exceptions are
     * marked possibly-moved so recovery keeps the ref. Throws IOException
     * when the move did not happen.
     */
    private suspend fun moveRemoteToTrash(
        client: RemoteApi,
        rule: FolderRule,
        sourceRelative: String,
        baseName: String,
        fileNameKey: SecretKey?,
        ifMatchEtag: String?,
        ensuredDirs: MutableSet<String>,
        nowMs: Long,
        preparedTarget: RemoteTrashTarget? = null,
    ): String {
        val rootRemote = WebDavPaths.normalizeRemotePath(rule.remotePath)
        fun fail(message: String, cause: Throwable? = null): IOException =
            if (preparedTarget != null) {
                RemoteTrashMoveFailure(false, message, cause)
            } else {
                IOException(message, cause)
            }
        val trashDir = try {
            validateRemoteTrashSource(rule, sourceRelative, baseName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw fail(e.message ?: "unsafe remote trash target", e)
        }
        if (preparedTarget != null && preparedTarget.trashDir != trashDir) {
            throw fail("unsafe remote trash destination blocked (UNSAFE_PATH)")
        }
        try {
            ensureRemoteDir(client, trashDir, ensuredDirs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw fail(
                "could not prepare remote trash folder: ${e.message ?: e.javaClass.simpleName}", e,
            )
        }
        return remoteTrashMutexes.computeIfAbsent(trashDir) { Mutex() }.withLock {
            val strongIfMatch = strongEtagOrNull(ifMatchEtag)
            try {
                if (preparedTarget != null) {
                    val entryName = preparedTarget.entryName
                    val destination = preparedTarget.destination
                    SafetyPaths.validateRelativePath(entryName)?.let {
                        throw fail("unsafe remote trash destination blocked (${it.name})")
                    }
                    SafetyPaths.validateRemoteTarget(rootRemote, destination)?.let {
                        throw fail("unsafe remote trash destination outside rule root (${it.name})")
                    }
                    if (!destination.startsWith("$trashDir/")) {
                        throw fail("unsafe remote trash destination blocked (UNSAFE_PATH)")
                    }
                    val moved = try {
                        client.moveRemote(sourceRelative, destination, strongIfMatch)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Ambiguous transport/HTTP failure: MOVE might have applied;
                        // keep backupRef for recovery instead of clearing it.
                        throw RemoteTrashMoveFailure(
                            true,
                            "could not move $baseName to trash: ${e.message ?: e::class.java.simpleName}",
                            e,
                        )
                    }
                    if (moved) return@withLock destination
                    throw fail(
                        "could not move $baseName to trash (remote file changed since listing or trash name conflict)",
                    )
                }
                val reserved = remoteTrashReservations[trashDir]
                val stamp = formatTrashStamp(nowMs)
                var attempt = 0
                while (attempt < MAX_REMOTE_TRASH_NAME_ATTEMPTS) {
                    val suffix = if (attempt == 0) "" else "-" + (attempt + 1)
                    val entryName = remoteTrashEntryName(baseName, rule, fileNameKey, stamp) + suffix
                    if (reserved != null && entryName in reserved) {
                        attempt++
                        continue
                    }
                    val destination = WebDavPaths.joinRelativePath(trashDir, entryName)
                    SafetyPaths.validateRelativePath(entryName)?.let {
                        throw IOException("unsafe remote trash destination blocked (${it.name})")
                    }
                    SafetyPaths.validateRemoteTarget(rootRemote, destination)?.let {
                        throw IOException("unsafe remote trash destination outside rule root (${it.name})")
                    }
                    if (!destination.startsWith("$trashDir/")) {
                        throw IOException("unsafe remote trash destination blocked (UNSAFE_PATH)")
                    }
                    val moved = try {
                        client.moveRemote(sourceRelative, destination, strongIfMatch)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw IOException("could not move $baseName to trash: ${e.message ?: e::class.java.simpleName}", e)
                    }
                    if (moved) return@withLock destination
                    attempt++
                }
                throw IOException(
                    "could not move $baseName to trash (remote file changed since listing or trash name conflict)",
                )
            } finally {
                if (preparedTarget != null) releaseRemoteTrashTarget(preparedTarget)
            }
        }
    }

    private fun remoteTrashEntryName(
        baseName: String,
        rule: FolderRule,
        fileNameKey: SecretKey?,
        stamp: String,
    ): String {
        if (fileNameKey == null) {
            // Even when file names stay visible in the encrypted remote folder,
            // the shared `.wds-trash` root must never leak plaintext basenames.
            return if (rule.encryptionEnabled) "$stamp-${randomHex(8)}" else "$stamp-$baseName"
        }
        // Encrypted names must not leak the plaintext basename in the trash.
        val token = runCatching { EncryptedNames.encryptFileName(baseName, fileNameKey) }.getOrNull()
        return if (token != null && "$stamp-$token".length <= 200) {
            "$stamp-$token"
        } else {
            "$stamp-${randomHex(12)}"
        }
    }

    private fun formatTrashStamp(nowMs: Long): String =
        TRASH_STAMP_FORMAT.format(Instant.ofEpochMilli(nowMs))

    private fun parseTrashStamp(value: String): Long? {
        val stamp = value.substringBefore('-')
        if (stamp.length != 16) return null
        return runCatching { TRASH_STAMP_FORMAT.parse(stamp, Instant::from).toEpochMilli() }.getOrNull()
    }

    private fun parseLocalTrashStamp(name: String): Long? =
        parseTrashStamp(name.removePrefix(LOCAL_TRASH_PREFIX))

    /**
     * Effective retention for a shared trash location: the maximum over all
     * enabled rules using the location, or null (skip sweeping) if ANY rule
     * keeps its trash forever (0). Disabled rules do not apply.
     */
    private fun sharedRetentionDays(days: List<Int>): Int? {
        if (days.isEmpty()) return null
        if (days.any { it <= 0 }) return null
        return days.max()
    }

    /**
     * Retention sweep for both trashes. Re-checks the fresh rule (enabled,
     * same identity, same profile account) before touching anything; shares the
     * retention limit with sibling rules on the same local tree/remote root;
     * never sweeps remote trash for download-only rules. Trash-retention
     * sweeps intentionally bypass opt-in remote content verification.
     */
    private suspend fun sweepTrash(
        rule: FolderRule,
        profile: ServerProfile,
        client: RemoteApi,
        root: FsNode,
        nowMs: Long,
        shouldStop: () -> Boolean,
    ) {
        if (shouldStop()) return
        val freshState = try {
            deps.store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (shouldStop()) return
        val fresh = freshState.rules.firstOrNull { it.id == rule.id } ?: return
        if (!fresh.enabled || !RuleIdentity.sameIdentity(fresh, rule)) return
        val freshProfile = freshState.profiles.firstOrNull { it.id == profile.id } ?: return
        if (!RuleOverlap.sameProfileAccount(freshProfile, profile)) return
        if (fresh.trashRetentionDays <= 0) return
        val localDays = sharedRetentionDays(
            freshState.rules
                .filter { it.enabled && it.localTreeUri == fresh.localTreeUri }
                .map { it.trashRetentionDays },
        )
        if (localDays != null) {
            try {
                sweepLocalTrash(root, localDays, nowMs, shouldStop)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never fail the sync because a trash sweep failed.
            }
        }
        if (shouldStop()) return
        if (fresh.mode == SyncMode.DOWNLOAD_ONLY) return
        val freshRemote = WebDavPaths.normalizeRemotePath(fresh.remotePath)
        val remoteDays = sharedRetentionDays(
            freshState.rules
                .filter {
                    it.enabled &&
                        WebDavPaths.normalizeRemotePath(it.remotePath) == freshRemote &&
                        RuleOverlap.sameAccount(fresh, it, freshState.profiles)
                }
                .map { it.trashRetentionDays },
        )
        if (remoteDays != null) {
            try {
                sweepRemoteTrash(fresh, client, remoteDays, nowMs, shouldStop)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never fail the sync because a trash sweep failed.
            }
        }
    }

    private fun sweepLocalTrash(
        root: FsNode,
        retentionDays: Int,
        nowMs: Long,
        shouldStop: () -> Boolean,
    ) {
        val queue = ArrayDeque<Pair<FsNode, Int>>()
        queue.add(root to 0)
        var visited = 0
        var deletedCandidates = 0
        while (queue.isNotEmpty()) {
            if (shouldStop()) return
            val (dir, depth) = queue.removeFirst()
            val children = runCatching { deps.fs.children(dir) }.getOrDefault(emptyList())
            for (child in children) {
                if (shouldStop()) return
                if (visited >= MAX_TRASH_SWEEP_LOCAL_VISITS) return
                visited++
                val name = child.name ?: continue
                if (name.startsWith(LOCAL_TRASH_PREFIX)) {
                    if (!child.isFile) continue
                    // Only engine-created trash names carry a valid stamp; user
                    // files like `.wds-trash-notes` are left untouched.
                    val stamp = parseLocalTrashStamp(name)?.takeIf { it > 0L } ?: continue
                    if (!SyncConstraints.isExpired(stamp, retentionDays, nowMs)) continue
                    if (deletedCandidates >= MAX_TRASH_SWEEP_LOCAL_ENTRIES) return
                    if (shouldStop()) return
                    deletedCandidates++
                    runCatching { deps.fs.delete(child) }
                    continue
                }
                if (child.isDirectory && depth < MAX_TRASH_SWEEP_LOCAL_DEPTH) {
                    queue.add(child to (depth + 1))
                }
            }
        }
    }

    private fun sweepRemoteTrash(
        rule: FolderRule,
        client: RemoteApi,
        retentionDays: Int,
        nowMs: Long,
        shouldStop: () -> Boolean,
    ) {
        if (shouldStop()) return
        val trashDir = WebDavPaths.joinRelativePath(
            WebDavPaths.normalizeRemotePath(rule.remotePath), REMOTE_TRASH_DIR,
        )
        val entries = try {
            client.list(trashDir)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return // missing trash folder / listing failure: nothing to sweep
        }
        val selfPath = runCatching { client.decodedServerPath(trashDir).trimEnd('/') }.getOrNull()
        var deletedCandidates = 0
        for (entry in entries) {
            if (shouldStop()) return
            if (entry.isCollection) continue
            val entryPath = entry.decodedPath.trimEnd('/')
            if (selfPath != null && entryPath == selfPath) continue
            val rawName = entry.fileName
            if (!SafetyPaths.isSafeSegment(rawName) || rawName == REMOTE_TRASH_DIR) {
                continue
            }
            // Only entries carrying a valid engine trash stamp are swept;
            // arbitrary files dropped into `.wds-trash` are never deleted, and
            // servers may preserve mtime across MOVE (RFC 4918 §15.7).
            val stamp = parseTrashStamp(rawName)?.takeIf { it > 0L } ?: continue
            if (!SyncConstraints.isExpired(stamp, retentionDays, nowMs)) continue
            if (deletedCandidates >= MAX_TRASH_SWEEP_REMOTE) break
            if (shouldStop()) return
            deletedCandidates++
            val target = WebDavPaths.joinRelativePath(trashDir, rawName)
            if (!target.startsWith("$trashDir/")) continue
            if (!SafetyPaths.isSafeRelativePath(target) || !SafetyPaths.isSafeRelativePath(trashDir)) continue
            if (SafetyPaths.validateRemoteTarget(rule.remotePath, target) != null) continue
            runCatching { client.deleteRemote(target) }
        }
    }

    // -- expiry ----------------------------------------------------------------

    private data class ExpiryOutcome(
        val deleted: Int,
        val removedKeys: Set<String>,
        val tombstoneKeys: Set<String>,
        /** Per-item expiry delete failures (logged, record kept untouched, run continues). */
        val failed: Int = 0,
    )

    /**
     * Atomically merges this rule's completed records/prunes/tombstones,
     * writing nothing when the rule was deleted or its identity (including
     * encryption passphrase) or server account changed mid-run.
     */
    private suspend fun mergeRuleRecords(
        rule: FolderRule,
        profile: ServerProfile,
        newRecords: List<SyncedFileRecord>,
        pruneKeys: Set<String>,
        removedKeys: Set<String>,
        tombstoneKeys: Set<String>,
        remoteBaselines: Map<String, Long> = emptyMap(),
        removedRelativePaths: Set<String> = emptySet(),
        remoteEtags: Map<String, String?> = emptyMap(),
        protectedPaths: Set<String> = emptySet(),
        migratedLocalHashes: Map<String, String> = emptyMap(),
        filteredOutPaths: Set<String> = emptySet(),
        listingStateCommit: ListingStateCommit? = null,
        listingExpectedIdentity: SyncListingIdentity? = null,
        recordCommitter: RuleRecordCommitter? = null,
    ): Boolean {
        val filter = FileFilter.fromRule(rule)
        fun buildTransform(
            recordsToAppend: List<SyncedFileRecord>,
        ): (List<SyncedFileRecord>) -> List<SyncedFileRecord> = { current ->
            val merged = current
                .filter { it.ruleId != rule.id || EngineRules.recordBelongsToRule(it, rule, filter) }
                .filter { recordKey(it) !in pruneKeys && recordKey(it) !in removedKeys }
                .filterNot { it.ruleId == rule.id && it.relativePath in removedRelativePaths }
                .map { rec ->
                    var copy = rec
                    if (recordKey(copy) in tombstoneKeys) copy = copy.copy(tombstone = true)
                    if (copy.ruleId == rule.id && !copy.tombstone && copy.localHash == null) {
                        migratedLocalHashes[copy.relativePath]?.let { hash ->
                            copy = copy.copy(localHash = hash)
                        }
                    }
                    // Failed/conflicted paths must keep their previous remote
                    // baseline so the next run still detects the unresolved remote
                    // change (retry replace, keep conflict, or download instead of
                    // deleting a changed remote). Fresh successful records are
                    // appended below and carry their own baselines. Filtered-out
                    // paths are also inert: their baseline (etag/mtime) must not
                    // advance while hidden, otherwise a later visible run would
                    // miss the remote change that happened while filtered out.
                    val refreshBaseline = copy.ruleId == rule.id &&
                        !copy.tombstone &&
                        copy.relativePath !in protectedPaths &&
                        copy.relativePath !in filteredOutPaths
                    if (refreshBaseline) {
                        val baseline = remoteBaselines[copy.relativePath]
                        if (baseline != null && baseline > 0L) {
                            copy = copy.copy(remoteModified = baseline)
                        }
                        if (remoteEtags.containsKey(copy.relativePath)) {
                            copy = copy.copy(remoteEtag = remoteEtags[copy.relativePath])
                        }
                    }
                    copy
                }
                .toMutableList()
            for (rec in recordsToAppend) {
                merged.removeAll {
                    it.ruleId == rec.ruleId &&
                        (it.localUri == rec.localUri || it.relativePath == rec.relativePath)
                }
                merged += rec
            }
            merged
        }
        val executeCommit: suspend (List<SyncedFileRecord>) -> Boolean = { batch ->
            val transform = buildTransform(batch)
            val replaceCommit = listingStateCommit as? ListingStateCommit.Replace
            if (replaceCommit != null && listingExpectedIdentity != null) {
                // DAV-02 S5 atomic commit: fresh rule/identity/opt-in match is
                // rechecked inside the same Store transaction as the record merge;
                // rejected/disabled/edited/deleted rules leave old records AND old
                // listing state/token untouched. Routing the whole atomic
                // transaction through one committer callback never splits the
                // listing state from the record merge.
                deps.store.commitSyncListingAndSyncedIfRule(
                    ruleId = rule.id,
                    expectedIdentity = listingExpectedIdentity,
                    encodedListingState = replaceCommit.encoded,
                    recordsTransform = { current -> transform(current) },
                    ruleMatches = { fresh, profiles ->
                        fresh != null &&
                            fresh.useSyncCollection &&
                            RuleIdentity.sameIdentity(fresh, rule) &&
                            fresh.profileId == profile.id &&
                            profiles.firstOrNull { it.id == profile.id }
                                ?.let { RuleOverlap.sameProfileAccount(it, profile) } == true
                    },
                )
            } else {
                deps.store.updateSyncedIfRule(
                    ruleId = rule.id,
                    ruleMatches = { fresh, profiles ->
                        fresh != null &&
                            RuleIdentity.sameIdentity(fresh, rule) &&
                            fresh.profileId == profile.id &&
                            profiles.firstOrNull { it.id == profile.id }
                                ?.let { RuleOverlap.sameProfileAccount(it, profile) } == true
                    },
                    transform = transform,
                )
            }
        }
        // ARCH-03 B2: non-S5 and S5 rule record merges share the per-rule
        // RuleRecordCommitter/commitBatch lock and batching queue; every
        // commit point passes its full current merge context so the final
        // persisted state is identical to the previous direct Store write.
        val merged = if (recordCommitter != null) {
            recordCommitter.commitBatch(newRecords, executeCommit)
        } else {
            executeCommit(newRecords)
        }
        // XFER-07 S3a auxiliary hook: records are not trimmed until a clean
        // normal run finalizes after this merge actually persisted.
        activeJournalRecorder?.onRecordMerge(rule.id, merged)
        return merged
    }

    /**
     * Applies delete-after-sync for [rule] using the SAME expiry cutoff time
     * ([expiryNowMs]) and SAME state/rules snapshot ([expiryState]) that the
     * safety brake planned against. Each deletion must also be in
     * [plannedExpiryPaths] (the exact approved expiry target set), so records
     * that cross the delete-after age boundary during transfers or become
     * unprotected mid-run can never be deleted without the brake/approval.
     *
     * The fresh persisted state is still re-checked before each deletion to
     * fail closed: disabling/deleting/editing the rule or changing the profile
     * stops expiry, and if another rule NEWLY protects a document in fresh
     * state the union of snapshot+fresh other-rule checks keeps it.
     */
    private suspend fun applyExpiry(
        rule: FolderRule,
        profile: ServerProfile,
        remoteByPath: Map<String, Long>,
        protectedPaths: MutableSet<String>,
        messages: MutableList<String>,
        completedRecords: List<SyncedFileRecord>,
        pruneKeys: Set<String>,
        removedRelativePaths: Set<String> = emptySet(),
        remoteBaselines: Map<String, Long> = emptyMap(),
        remoteEtags: Map<String, String?> = emptyMap(),
        migratedLocalHashes: Map<String, String> = emptyMap(),
        filteredOutPaths: Set<String> = emptySet(),
        shouldStop: () -> Boolean = { false },
        root: FsNode? = null,
        localByPath: Map<String, LocalFile> = emptyMap(),
        expiryNowMs: Long,
        expiryState: AppState,
        plannedExpiryPaths: Set<String>,
        hashCache: HashCacheSession? = null,
        verifyRemoteContent: Boolean = false,
        executor: RuleJobExecutor,
        control: SchedulerControl,
        hooks: () -> SchedulerHooks?,
        recordCommitter: RuleRecordCommitter?,
    ): ExpiryOutcome {
        if (rule.deleteAfterDays <= 0) return ExpiryOutcome(0, emptySet(), emptySet(), 0)
        return ExpiryPhase(
            rule, profile, remoteByPath, protectedPaths, messages,
            completedRecords, pruneKeys, removedRelativePaths, remoteBaselines,
            remoteEtags, migratedLocalHashes, filteredOutPaths, shouldStop,
            root, localByPath, expiryNowMs, expiryState, plannedExpiryPaths,
            hashCache, verifyRemoteContent, executor, control, hooks,
            recordCommitter,
        ).run()
    }

    /**
     * ARCH-03 B2 sequential job-stage delete-after-sync expiry phase (canonical
     * [JobKind.EXPIRE_LOCAL] stages: PREFLIGHT -> VERIFY_BASELINE ->
     * DELETE_LOCAL -> COMMIT). PREFLIGHT keeps the existing per-record
     * filtering/fresh-rule recheck/provider lookup/name/root safety checks;
     * VERIFY_BASELINE keeps the protected/other-rule decision, stop check and
     * content-hash confirmation (including KEEP_EDITED/removedKeys/tombstones
     * for already-gone files); DELETE_LOCAL performs the existing single local
     * delete and immediately tombstones/invalidates on success; COMMIT is a
     * canonical no-op structural boundary (the deletion is already counted for
     * the rule-level atomic merge). A fresh-rule halt stops scheduling the
     * remaining record groups with hooks suppressed (no no-op groups/hooks),
     * matching the original `break`. Cancellation or an escaping
     * stage/hook failure mid-expiry still persists already completed records/
     * deletes/tombstones under NonCancellable before rethrowing.
     */
    private inner class ExpiryPhase(
        private val rule: FolderRule,
        private val profile: ServerProfile,
        private val remoteByPath: Map<String, Long>,
        private val protectedPaths: MutableSet<String>,
        private val messages: MutableList<String>,
        private val completedRecords: List<SyncedFileRecord>,
        private val pruneKeys: Set<String>,
        private val removedRelativePaths: Set<String>,
        private val remoteBaselines: Map<String, Long>,
        private val remoteEtags: Map<String, String?>,
        private val migratedLocalHashes: Map<String, String>,
        private val filteredOutPaths: Set<String>,
        private val shouldStop: () -> Boolean,
        private val root: FsNode?,
        private val localByPath: Map<String, LocalFile>,
        private val expiryNowMs: Long,
        private val expiryState: AppState,
        private val plannedExpiryPaths: Set<String>,
        private val hashCache: HashCacheSession?,
        private val verifyRemoteContent: Boolean,
        private val executor: RuleJobExecutor,
        private val control: SchedulerControl,
        private val hooks: () -> SchedulerHooks?,
        private val recordCommitter: RuleRecordCommitter?,
    ) {
        private var deleted = 0
        private var failed = 0
        private var halted = false
        private val removedKeys = LinkedHashSet<String>()
        private val tombstoneKeys = LinkedHashSet<String>()
        private val states = ConcurrentHashMap<Int, ExpiryActionState>()

        private suspend fun freshStateIfRuleStillValid(): AppState? {
            val state = deps.store.load()
            val fresh = state.rules.firstOrNull { it.id == rule.id } ?: return null
            val freshProfile = state.profiles.firstOrNull { it.id == profile.id } ?: return null
            val valid = fresh.enabled && fresh.deleteAfterDays == rule.deleteAfterDays &&
                fresh.deleteAfterDays > 0 &&
                RuleIdentity.sameIdentity(fresh, rule) &&
                RuleOverlap.sameProfileAccount(freshProfile, profile)
            return if (valid) state else null
        }

        suspend fun run(): ExpiryOutcome {
            val snapshotState = expiryState
            val snapshotFilter = FileFilter.fromRule(rule)
            val records = snapshotState.syncedFiles.filter {
                it.ruleId == rule.id && !it.tombstone &&
                    EngineRules.recordBelongsToRule(it, rule, snapshotFilter)
            }
            suspend fun persistCompleted() {
                mergeRuleRecords(
                    rule, profile, completedRecords, pruneKeys, removedKeys,
                    tombstoneKeys, remoteBaselines, removedRelativePaths,
                    remoteEtags, protectedPaths, migratedLocalHashes,
                    filteredOutPaths, recordCommitter = recordCommitter,
                )
            }
            // Once expiry halts (fresh rule disabled/changed/deleted), stop
            // scheduling the remaining records immediately and suppress all
            // scheduler hooks from that point on: the original loop simply
            // `break`ed without processing or mutating later records.
            val baseHooks = hooks()
            val phaseHooks = baseHooks?.let { h ->
                SchedulerHooks(
                    beforeStage = h.beforeStage?.let { callback ->
                        { ctx -> if (!halted) callback(ctx) }
                    },
                    afterStage = h.afterStage?.let { callback ->
                        { result -> if (!halted) callback(result) }
                    },
                    afterGroup = h.afterGroup?.let { callback ->
                        { result -> if (!halted) callback(result) }
                    },
                )
            }
            val expiryControl = SchedulerControl {
                if (halted) SchedulerControlState.CANCELLED else control.state()
            }
            try {
                executor.runPhase(
                    kind = JobKind.EXPIRE_LOCAL,
                    paths = records.map { it.relativePath },
                    control = expiryControl,
                    hooks = phaseHooks,
                    stage = { context, path -> onStage(context, path, records[context.groupIndex]) },
                )
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    // Persist completed transfer/delete records AND expiry tombstones
                    // so cancelling mid-expiry never loses earlier work.
                    persistCompleted()
                }
                throw e
            } catch (e: Exception) {
                // Escaping stage/hook failure: persist completed records and
                // expiry tombstones before failing the rule (no S5 advance).
                withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        persistCompleted()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (persist: Exception) {
                        e.addSuppressed(persist)
                    }
                }
                throw e
            }
            return ExpiryOutcome(deleted, removedKeys, tombstoneKeys, failed)
        }

        private suspend fun onStage(
            context: StageContext,
            path: String,
            record: SyncedFileRecord,
        ) {
            val s = states.getOrPut(context.groupIndex) { ExpiryActionState() }
            when (context.stage.kind) {
                StageKind.PREFLIGHT -> preflight(s, record, path)
                StageKind.VERIFY_BASELINE -> verifyBaseline(s, record, path)
                StageKind.DELETE_LOCAL -> deleteLocal(s, record, path)
                else -> Unit
            }
        }

        private suspend fun preflight(s: ExpiryActionState, record: SyncedFileRecord, path: String) {
            if (halted || s.done) {
                s.done = true
                return
            }
            if (path in filteredOutPaths) {
                s.done = true
                return
            }
            if (!SyncConstraints.isExpired(record.syncedAtEpochMs, rule.deleteAfterDays, expiryNowMs)) {
                s.done = true
                return
            }
            val freshState = freshStateIfRuleStillValid()
            if (freshState == null) {
                messages += "${rule.name}: expiry stopped (rule was changed, disabled or deleted during the sync)"
                halted = true
                s.done = true
                return
            }
            s.freshState = freshState
            val doc: FsNode? = try {
                deps.fs.single(record.localUri)?.takeIf { it.exists() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                protectedPaths += record.relativePath
                messages += "${rule.name}: check expired $path failed: " +
                    (e.message ?: e.javaClass.simpleName)
                s.done = true
                return
            }
            if (doc == null) {
                tombstoneKeys += recordKey(record)
                hashCache?.invalidate(path)
                s.done = true
                return
            }
            s.doc = doc
            val baseName = path.substringAfterLast('/')
            val effectiveName = doc.name ?: SafetyPaths.documentBaseName(doc.uri)
            if (!doc.isFile || effectiveName == null || effectiveName != baseName) {
                messages += "${rule.name}: kept $path (not the expected file any more)"
                s.done = true
                return
            }
            val pathIssue = SafetyPaths.validateRelativePath(path)
            if (pathIssue != null) {
                messages += "${rule.name}: blocked unsafe expiration target (${pathIssue.name})"
                s.done = true
                return
            }
            val resolvedLocal = localByPath[path]
            val withinRoot = root != null && SafetyPaths.isDescendantDocument(root.uri, doc.uri)
            val safeUri = SafetyPaths.isSafeLocalDeleteUri(doc.uri, doc.name)
            if (resolvedLocal == null || resolvedLocal.node.uri != doc.uri || !withinRoot || !safeUri) {
                messages += "${rule.name}: blocked unsafe expiration target (not a resolved child under the rule root)"
                s.done = true
                return
            }
        }

        private suspend fun verifyBaseline(s: ExpiryActionState, record: SyncedFileRecord, path: String) {
            if (halted || s.done) return
            val doc = s.doc ?: return
            val freshState = s.freshState ?: return
            val snapshotState = expiryState
            val now = expiryNowMs
            val protectedThisRun = path in protectedPaths
            val blockedByOtherRule = (
                (rule.mediaStoreSource != null &&
                    freshState.rules.any { it.enabled && it.id != rule.id }) ||
                    EngineRules.otherRuleNeedsDocument(
                        record = record,
                        ruleId = rule.id,
                        synced = snapshotState.syncedFiles,
                        allRules = snapshotState.rules,
                        nowMs = now,
                    ) || EngineRules.otherRuleNeedsDocument(
                        record = record,
                        ruleId = rule.id,
                        synced = freshState.syncedFiles,
                        allRules = freshState.rules,
                        nowMs = now,
                    )
                )
            val decision = SyncConstraints.expiryDecision(
                remoteListingSize = remoteByPath[path],
                recordedRemoteSize = record.remoteSize,
                protectedThisRun = protectedThisRun,
                blockedByOtherRule = blockedByOtherRule,
                localUnchanged = SyncConstraints.isUnchanged(
                    record.localSize, doc.size, record.localModified, doc.lastModified,
                ),
            )
            when (decision) {
                ExpiryDecision.KEEP_PROTECTED -> {
                    messages += "${rule.name}: kept $path (not cleanly synced this run)"
                    s.done = true
                }
                ExpiryDecision.KEEP_REMOTE_UNCONFIRMED -> {
                    messages += "${rule.name}: kept $path (remote copy not confirmed unchanged)"
                    s.done = true
                }
                ExpiryDecision.KEEP_OTHER_RULE -> s.done = true
                ExpiryDecision.KEEP_EDITED -> {
                    messages += "${rule.name}: kept edited file $path (delete-after-sync skipped)"
                    removedKeys += recordKey(record)
                    hashCache?.invalidate(path)
                    s.done = true
                }
                ExpiryDecision.DELETE -> {
                    if (shouldStop()) {
                        s.done = true
                        return
                    }
                    if (path !in plannedExpiryPaths) {
                        messages += "${rule.name}: kept $path (not in approved expiry plan)"
                        s.done = true
                        return
                    }
                    val effectiveBaselineHash =
                        record.localHash ?: migratedLocalHashes[path]
                    val hashConfirmed = if (verifyRemoteContent) {
                        val expected = normalizedSha256(record.localHash)
                        if (expected == null) {
                            false
                        } else {
                            val actual = hashNode(doc)
                            actual != null && constantTimeHexEquals(expected, actual)
                        }
                    } else {
                        effectiveBaselineHash?.let { expected ->
                            val actual = hashNode(doc)
                            actual != null && actual == expected
                        } ?: true
                    }
                    if (!hashConfirmed) {
                        if (verifyRemoteContent) {
                            failed++
                            protectedPaths += path
                        }
                        messages += if (verifyRemoteContent && normalizedSha256(record.localHash) == null) {
                            "${rule.name}: kept $path " +
                                "(baseline content hash unavailable for verification)"
                        } else {
                            "${rule.name}: kept $path (content changed since sync)"
                        }
                        hashCache?.invalidate(path)
                        s.done = true
                    } else if (shouldStop()) {
                        s.done = true
                    } else {
                        s.readyToDelete = true
                    }
                }
            }
        }

        private suspend fun deleteLocal(s: ExpiryActionState, record: SyncedFileRecord, path: String) {
            if (halted || s.done || !s.readyToDelete) return
            // Final stop check immediately before the destructive delete: a
            // pause/cancel requested after VERIFY_BASELINE (including in a
            // beforeStage(DELETE_LOCAL) test hook) must stop without mutation.
            if (shouldStop()) {
                s.done = true
                return
            }
            val doc = s.doc ?: return
            val journal = activeJournalRecorder
            var journalBegan = false
            if (journal != null) {
                // Expiry is a destructive local delete with no trash copy, so
                // backupRef is intentionally N/A/null; the durable intent is
                // still persisted before fs.delete.
                if (!journal.beginIntent(
                        action = JournalAction.EXPIRY_DELETE,
                        relativePath = path,
                        snapshot = journalSnapshot(
                            local = localByPath[path],
                            record = record,
                            remoteSize = remoteByPath[path],
                            remoteEtag = record.remoteEtag,
                            remoteModified = record.remoteModified,
                        ),
                        stage = JournalStage.IN_FLIGHT,
                    )
                ) {
                    failed++
                    protectedPaths += path
                    messages += "${rule.name}: delete expired $path failed: $JOURNAL_UNAVAILABLE_ERROR"
                    s.done = true
                    return
                }
                journalBegan = true
            }
            val deleteResult: Boolean? = try {
                deps.fs.delete(doc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                protectedPaths += path
                messages += "${rule.name}: delete expired $path failed: " +
                    (e.message ?: e.javaClass.simpleName)
                if (journal != null && journalBegan) {
                    recordJournalFailure(
                        recorder = journal,
                        action = JournalAction.EXPIRY_DELETE,
                        relativePath = path,
                        local = localByPath[path],
                        record = record,
                        error = e,
                    )
                }
                null
            }
            if (deleteResult == true) {
                var outcomeRecorded = true
                if (journal != null && journalBegan) {
                    journal.afterSideEffect(JournalAction.EXPIRY_DELETE, path)
                    outcomeRecorded = journal.recordOutcome(
                        action = JournalAction.EXPIRY_DELETE,
                        relativePath = path,
                        outcome = deleteJournalOutcome(
                            relativePath = path,
                            record = record,
                            remoteSize = remoteByPath[path],
                            remoteModified = record.remoteModified,
                            remoteEtag = record.remoteEtag,
                            tombstone = true,
                        ),
                        stage = JournalStage.VERIFIED_DONE,
                    )
                    if (!outcomeRecorded) {
                        failed++
                        protectedPaths += path
                        messages += "${rule.name}: delete expired $path failed: $JOURNAL_WRITE_FAILED_ERROR"
                    }
                }
                if (outcomeRecorded) {
                    deleted++
                    tombstoneKeys += recordKey(record)
                }
                // The local file is verified deleted even when the journal
                // outcome write failed; never keep a stale cached hash for it.
                hashCache?.invalidate(path)
            } else if (deleteResult == false) {
                failed++
                protectedPaths += path
                messages += "${rule.name}: delete expired $path failed " +
                    "(provider refused delete)"
                if (journal != null && journalBegan) {
                    recordJournalFailure(
                        recorder = journal,
                        action = JournalAction.EXPIRY_DELETE,
                        relativePath = path,
                        local = localByPath[path],
                        record = record,
                        error = IOException("provider refused expired delete"),
                    )
                }
            }
            s.done = true
        }
    }

    companion object {
        /**
         * Upper bound for a download whose remote size is unknown (-1, server
         * omitted getcontentlength). Known-size downloads are capped at the
         * listing size (including encrypted ciphertext size).
         */
        internal const val MAX_UNKNOWN_REMOTE_BYTES = 512L * 1024 * 1024

        /**
         * Absolute hard cap for a single download, even when the server claims
         * a larger listing size (protects against hostile Long.MAX_VALUE sizes
         * streaming forever and filling storage).
         */
        internal const val MAX_REMOTE_DOWNLOAD_BYTES = 8L * 1024 * 1024 * 1024

        /** Total attempts per download invocation (Range resume / retries). */
        internal const val MAX_DOWNLOAD_ATTEMPTS = 4

        internal fun retryAfterDelayMs(seconds: Long?): Long? =
            seconds?.let { minOf(maxOf(it, 0L), 2L) * 1_000L }

        /** Stable opaque temp/sidecar filename identity: 128-bit hash of rule/path. */
        internal fun resumeKeyFor(ruleId: String, relativePath: String, remotePath: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$ruleId\n$relativePath\n$remotePath".toByteArray(Charsets.UTF_8))
            return ContentHash.hex(digest).take(32)
        }

        /**
         * HMAC-covered sidecar binding identity: first 32 hex chars (128-bit)
         * of SHA-256 over the rule id, profile id, canonical profile base URL,
         * username, auth scheme, local tree URI, relative path and remote path.
         * Hashed only (no plaintext identity/names in the sidecar). Stable
         * across restarts/runs and rule/server renames, changes when the
         * profile account/URL or local tree changes, fails closed to a full
         * redownload on mismatch.
         */
        internal fun resumeBindingFor(
            ruleId: String,
            profileId: String,
            profileBaseUrl: String,
            profileUsername: String,
            profileAuth: String,
            localTreeUri: String,
            relativePath: String,
            remotePath: String,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("wds-resume-binding-v3\n".toByteArray(Charsets.US_ASCII))
            fun update(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update("${bytes.size}:".toByteArray(Charsets.US_ASCII))
                digest.update(bytes)
                digest.update('\n'.code.toByte())
            }
            update(ruleId)
            update(profileId)
            val canonicalBase = WebDavUrl.validateAndNormalize(profileBaseUrl).normalized
                ?: profileBaseUrl.trim().trimEnd('/')
            update(canonicalBase.lowercase(Locale.ROOT))
            update(profileUsername.trim())
            update(profileAuth.trim().uppercase(Locale.ROOT))
            update(localTreeUri.trim())
            update(relativePath)
            update(remotePath)
            return ContentHash.hex(digest.digest()).take(32)
        }

        internal fun resumeBindingFor(
            rule: FolderRule,
            profile: ServerProfile,
            relativePath: String,
            remotePath: String,
        ): String = resumeBindingFor(
            ruleId = rule.id,
            profileId = profile.id,
            profileBaseUrl = profile.baseUrl,
            profileUsername = profile.username,
            profileAuth = profile.auth.name,
            localTreeUri = rule.localTreeUri,
            relativePath = relativePath,
            remotePath = remotePath,
        )

        private val runMutex = Mutex()
        private const val TEMP_MAX_AGE_MS = 60L * 60L * 1000L
        internal const val MAX_RESUME_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        private const val TEMP_PREFIX = ".wds-part-"
        private const val RESUME_PREFIX = ".wds-resume-"
        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val DOWNLOAD_RETRY_BACKOFF_MS = 100L
        private val RETRYABLE_DOWNLOAD_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)
        /** Token-fetch failures that must surface immediately instead of allowing a fallback full listing. */
        private val TOKEN_FETCH_AUTH_HTTP_CODES = setOf(401, 403)
        private const val LOG_MESSAGE_LIMIT = 8
        private const val MAX_REMOTE_FILES = 100_000
        private const val MAX_REMOTE_DEPTH = 32
        private const val REMOTE_TRASH_DIR = ".wds-trash"
        private const val LOCAL_TRASH_PREFIX = ".wds-trash-"
        private const val MAX_TRASH_SWEEP_REMOTE = 200
        private const val MAX_TRASH_SWEEP_LOCAL_ENTRIES = 10_000
        private const val MAX_TRASH_SWEEP_LOCAL_VISITS = 200_000
        private const val MAX_TRASH_SWEEP_LOCAL_DEPTH = 32
        private const val MAX_LOCAL_TRASH_NAME_ATTEMPTS = 64
        private const val MAX_REMOTE_TRASH_NAME_ATTEMPTS = 4
        private val TRASH_STAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)
    }

    private class LocalWriteException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * Prepared local trash move failed or provider renamed the target to a
     * different name. [actualTrashRef] is null when the original was safely
     * restored/no trash file remains; non-null names the actual trash file to
     * preserve for recovery (AMBIGUOUS entry).
     */
    private class LocalTrashMoveFailure(
        val actualTrashRef: String?,
        message: String,
        cause: Throwable? = null,
    ) : IOException(message, cause)

    /** Prepared remote trash MOVE failure; [moved] is false only when no MOVE
     * could have been applied (validation/conflict), so backupRef is omitted. */
    private class RemoteTrashMoveFailure(
        val moved: Boolean,
        message: String,
        cause: Throwable? = null,
    ) : IOException(message, cause)

    private class DownloadSizeLimitException(message: String) : IOException(message)

    private class RetryableDownloadException(
        message: String,
        cause: Throwable? = null,
        val retryAfterSeconds: Long? = null,
    ) : Exception(message, cause)

    private class SourceReadException(val error: IOException) : Exception(error.message, error)

    /** Throws as soon as more than [maxBytes] are read from [inner]. */
    private class SizeLimitedInputStream(
        private val inner: InputStream,
        private val maxBytes: Long,
        private val label: String,
    ) : InputStream() {
        private var total = 0L

        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) {
                total++
                if (total > maxBytes) throw DownloadSizeLimitException("download size mismatch for $label (more than $maxBytes bytes)")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) {
                total += n
                if (total > maxBytes) throw DownloadSizeLimitException("download size mismatch for $label (more than $maxBytes bytes)")
            }
            return n
        }

        override fun close() = inner.close()
    }
}
