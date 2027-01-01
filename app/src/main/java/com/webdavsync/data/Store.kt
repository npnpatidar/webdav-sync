package com.webdavsync.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.webdavsync.automation.AuditRecord
import com.webdavsync.automation.AutomationSecurity
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.JournalCompletion
import com.webdavsync.sync.JournalCompletionResult
import com.webdavsync.sync.JournalMerge
import com.webdavsync.sync.JournalMergeStatus
import com.webdavsync.sync.JournalRuleBinding
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.SyncListingBinding
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingDecodeResult
import com.webdavsync.sync.SyncListingIdentity
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.SyncListingStoreCodec
import com.webdavsync.sync.SyncListingStoreLimits
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.WebDavUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class AppState(
    val profiles: List<ServerProfile> = emptyList(),
    val rules: List<FolderRule> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val syncedFiles: List<SyncedFileRecord> = emptyList(),
    val logs: List<SyncLogEntry> = emptyList(),
    /** XFER-09 bounded local-only per-transfer diagnostics (newest last). */
    val transferDiagnostics: List<TransferDiagnosticEntry> = emptyList(),
    /** ARCH-08 bounded local-only sync run/history metrics (newest last). */
    val runMetrics: List<SyncRunMetric> = emptyList(),
    /** SYNC-01/ARCH-04 device-local bounded local hash cache (derived; never exported). */
    val localHashCache: List<LocalHashCacheEntry> = emptyList(),
    /**
     * DAV-02 S3 device-local per-rule sync-listing snapshots/tokens (rule id
     * -> canonical S2 JSON). Bounded by the codec and never exported in
     * configuration archives, debug bundles or shares; cleared on rule/
     * profile/config-import invalidation. Default empty preserves existing
     * behavior (no engine wiring in S3).
     */
    val syncListingStates: Map<String, String> = emptyMap(),
    /** Id of the newest log entry the user has already opened in Logs. */
    val lastSeenLogId: String? = null,
    /** Collections whose stored JSON could not be read (raw value kept as backup). */
    val corruptKeys: List<String> = emptyList(),
    /** Set when DataStore itself had to be reset after file-level corruption. */
    val storeReset: Boolean = false,
)

/** Storage surface used by SyncEngine (implemented by [Store], faked in tests). */
interface SyncStore {
    suspend fun load(): AppState

    /**
     * Atomically read-modify-writes synced records (used by the engine).
     * XFER-07 S2 generation decision: removals performed here intentionally do
     * NOT bump the journal/config generation because the engine mutates
     * records (prunes/tombstones/removes) on every normal sync run under the
     * same journal generation (journal completions commit through the merge
     * path). Explicit configuration/record resets through [Store]'s
     * `saveSyncedFiles`/`updateRulesAndSynced`/profile-clear/import paths do
     * bump.
     */
    suspend fun updateSynced(transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>): List<SyncedFileRecord>

    /**
     * Atomically checks the freshest persisted rule before mutating synced
     * records. Returns false (and writes nothing) when the rule no longer
     * exists or [ruleMatches] is false. Like [updateSynced], ordinary engine
     * record removals here intentionally do not bump the journal generation;
     * explicit record/rule resets through Store's configuration paths do.
     */
    suspend fun updateSyncedIfRule(
        ruleId: String,
        ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
        transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
    ): Boolean

    suspend fun appendLog(entry: SyncLogEntry)

    /**
     * Persists one atomic batch of local-only observability data (XFER-09
     * transfer diagnostics + ARCH-08 run history metrics), each bounded by its
     * rolling cap. Default no-op keeps existing test fakes/source compatibility;
     * [SyncEngine] and [com.webdavsync.worker.SyncWorker] call this after each
     * rule run/deferral. Must not affect sync records/rules/logs.
     */
    suspend fun recordSyncObservability(
        diagnostics: List<TransferDiagnosticEntry>,
        history: List<SyncRunMetric>,
    ) {
    }

    /**
     * SYNC-01/ARCH-04 atomically merges local hash cache entries/removals for
     * [ruleId] after verifying the fresh persisted rule/profile still exists,
     * is enabled and hashes to [scope], and that [com.webdavsync.data.AppSettings.localHashCacheEnabled]
     * is still enabled. Entries for another rule or [scope] are ignored so
     * mismatched/malicious writes cannot overwrite valid entries. Returns
     * false (writing nothing) when the rule was deleted/disabled/changed, the
     * account/tree scope moved, or the cache was disabled mid-run. Default
     * no-op success keeps existing test fakes compatible; failures must never
     * fail a sync run.
     */
    suspend fun updateLocalHashCache(
        ruleId: String,
        scope: String,
        entries: List<LocalHashCacheEntry>,
        removals: Set<String>,
    ): Boolean = true

    /** Removes cache entries for [relativePaths] of [ruleId] (e.g. local trash). */
    suspend fun removeLocalHashCachePaths(ruleId: String, relativePaths: Set<String>) {
    }

    /**
     * DAV-02 S3: loads one device-local listing state from the freshest
     * persisted data and returns it only when valid, structurally bound to
     * [ruleId], and matching the current persisted rule/profile identity.
     * Missing/corrupt/stale state returns null (fail closed to full listing).
     * Default decodes a single [load] snapshot; Store overrides with a direct
     * fresh read.
     */
    suspend fun loadSyncListingState(ruleId: String): SyncListingState? {
        val app = load()
        val raw = app.syncListingStates[ruleId] ?: return null
        val state = (SyncListingCodec.decode(raw) as? SyncListingDecodeResult.Ok)?.state
            ?: return null
        if (state.identity.ruleId != ruleId) return null
        val rule = app.rules.firstOrNull { it.id == ruleId } ?: return null
        val profile = app.profiles.firstOrNull { it.id == rule.profileId } ?: return null
        val expected = SyncListingBinding.identityFor(rule, profile) ?: return null
        return state.takeIf { it.identity == expected }
    }

    /**
     * DAV-02 S3: all valid decoded listing states keyed by rule id that still
     * match a current persisted rule/profile identity. Orphan/stale states
     * may exist in raw storage only if injected/corrupt; they are omitted here
     * and pruned on the next rule/state mutation. The default routes each key
     * through [loadSyncListingState] so minimal implementations cannot return
     * stale/orphan states; Store and the test fake override with a single
     * snapshot read.
     */
    suspend fun loadSyncListingStates(): Map<String, SyncListingState> {
        val ruleIds = load().syncListingStates.keys
        if (ruleIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, SyncListingState>()
        for (ruleId in ruleIds) {
            val state = loadSyncListingState(ruleId) ?: continue
            result[ruleId] = state
        }
        return result
    }

    /**
     * DAV-02 S3: saves one canonical listing state after verifying fresh rule/
     * profile identity (derived from the encoded state's identity) inside the
     * atomic edit. Rejects deleted/disabled/changed-identity rules and
     * corrupt/oversize state. Default false (unsupported fake) is fail-safe;
     * Store and the test fake implement parity.
     */
    suspend fun saveSyncListingState(ruleId: String, encodedListingState: String): Boolean {
        val state = (SyncListingCodec.decode(encodedListingState) as? SyncListingDecodeResult.Ok)?.state
            ?: return false
        if (state.identity.ruleId != ruleId) return false
        return saveSyncListingState(ruleId, state.identity, encodedListingState)
    }

    /** Saves [encodedListingState] only when the fresh rule/profile binds to [expectedIdentity]. */
    suspend fun saveSyncListingState(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String,
    ): Boolean = false

    /**
     * DAV-02 S3 atomic commit: in ONE DataStore edit re-checks the freshest
     * rule (exists, enabled, matching [expectedIdentity]/fresh profile binding,
     * optional [ruleMatches]), applies [recordsTransform] (returning null or
     * throwing rejects the whole commit, leaving old records + old token/state
     * untouched) and writes the validated listing state (or removes it when
     * [encodedListingState] is null) together with the new synced records.
     * Token/state never advance unless the record transform succeeds.
     * Default false/fail-safe; Store and the test fake implement parity.
     */
    suspend fun commitSyncListingAndSyncedIfRule(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String?,
        recordsTransform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>?,
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)? = null,
    ): Boolean = false

    /** DAV-02 S3: clears one rule's device-local listing state (backup-safe). */
    suspend fun clearSyncListingState(ruleId: String) {
    }

    /** DAV-02 S3: clears every rule's device-local listing state (backup-safe). */
    suspend fun clearAllSyncListingStates() {
    }

    /**
     * XFER-07 S2: current main-Store journal/config generation counter
     * (persisted outside [AppState]/ConfigArchive; default 0 for minimal
     * fakes). Incremented atomically by config-affecting Store edits.
     *
     * Implementations that can fail to read storage must return a negative
     * sentinel ([TransferJournal.CONFIG_GENERATION_UNAVAILABLE], -1) rather
     * than 0 (which is a valid generation). Callers must treat any value < 0
     * as stale/read error and must not call [applyJournalCompletions] with it;
     * apply rejects negative expected generations fail-closed.
     */
    suspend fun currentJournalGeneration(): Long = 0L

    /**
     * XFER-07 S2: atomically merges verified journal [completions] for
     * [ruleId] into synced records in ONE Store edit after validating fresh
     * rule enabled/identity and the required [expectedBinding]/[expectedGeneration]
     * (stale generation/rule mismatch rejects with no record writes). The
     * production-safe contract requires BOTH a non-null fresh
     * [expectedBinding] and a non-null non-negative [expectedGeneration];
     * callers without them are rejected fail-closed as
     * [JournalMergeStatus.INVALID_REQUEST] (negative generation as
     * [JournalMergeStatus.STALE_GENERATION]). S3/S4 engine wiring must pass
     * the fresh rule binding and main-Store generation to every call.
     * Validation/merge is rechecked inside the DataStore transaction against
     * the freshest persisted rules/profiles/generation/records. Corrupt raw
     * config/records are backed up fill-only-if-absent and left untouched
     * (CORRUPT_CONFIG/CORRUPT_SYNCED); a failed backup/edit write aborts
     * fail-closed without overwriting raw state. The default fails safe as
     * [JournalMergeStatus.UNSUPPORTED] so existing fakes compile unchanged;
     * [Store] and the engine test fake implement parity. Never writes the
     * separate journal store.
     */
    suspend fun applyJournalCompletions(
        ruleId: String,
        expectedBinding: JournalRuleBinding? = null,
        expectedGeneration: Long? = null,
        completions: List<JournalCompletion> = emptyList(),
        protectedPaths: Set<String> = emptySet(),
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)? = null,
    ): JournalCompletionResult = JournalCompletionResult.unsupported()
}

private const val DATASTORE_NAME = "webdav_sync"
private val STORE_RESET_KEY = stringPreferencesKey("store_reset")

/**
 * One DataStore instance per process (multiple instances on the same file are
 * forbidden by DataStore). The corruption handler records a reset sentinel so
 * the UI can warn the user, and copies the raw corrupt preferences file to
 * `datastore/webdav_sync_corrupt_backup.preferences_pb` before DataStore
 * replaces it.
 */
private object StoreDataStore {
    @Volatile
    private var instance: DataStore<Preferences>? = null

    fun get(context: Context): DataStore<Preferences> =
        instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

    private fun create(appContext: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler {
                runCatching {
                    val source = appContext.preferencesDataStoreFile(DATASTORE_NAME)
                    if (source.isFile) {
                        val backup = File(appContext.filesDir, "datastore/${DATASTORE_NAME}_corrupt_backup.preferences_pb")
                        backup.parentFile?.mkdirs()
                        source.copyTo(backup, overwrite = true)
                    }
                }
                preferencesOf(STORE_RESET_KEY to "1")
            },
            produceFile = { appContext.preferencesDataStoreFile(DATASTORE_NAME) },
        )
}

/**
 * Single-DataStore persistence. Reads are exposed as [stateFlow] so the UI
 * reflects worker runs immediately; mutations are atomic read-modify-write
 * blocks inside DataStore.edit, so the engine and UI can update rules /
 * synced records / logs without clobbering each other's changes.
 */
class Store private constructor(private val dataStore: DataStore<Preferences>) : SyncStore {

    constructor(context: Context) : this(StoreDataStore.get(context.applicationContext))

    /** Test-only constructor allowing an isolated temp-file DataStore. */
    internal constructor(
        dataStore: DataStore<Preferences>,
        @Suppress("UNUSED_PARAMETER") testOnly: Boolean,
    ) : this(dataStore)

    // Single-entry parse cache for the potentially large local hash cache
    // blob: DataStore emits unchanged preference value references on unrelated
    // edits (logs, synced records, settings...), so stateFlow/load() and cache
    // writes do not re-parse/re-normalize an up-to-8 MiB cache each time.
    private val hashCacheCacheLock = Any()
    private var cachedHashCacheRaw: String? = null
    private var cachedHashCacheDecoded: Decoded<List<LocalHashCacheEntry>>? = null

    private fun decodeHashCache(raw: String?): Decoded<List<LocalHashCacheEntry>> {
        synchronized(hashCacheCacheLock) {
            val decoded = cachedHashCacheDecoded
            if (decoded != null &&
                (raw === cachedHashCacheRaw ||
                    (raw != null && cachedHashCacheRaw != null && raw == cachedHashCacheRaw))
            ) {
                return decoded
            }
        }
        val decoded = StateCodec.decodeLocalHashCache(raw)
        synchronized(hashCacheCacheLock) {
            cachedHashCacheRaw = raw
            cachedHashCacheDecoded = decoded
        }
        return decoded
    }

    private fun seedDecodedHashCache(raw: String, decoded: Decoded<List<LocalHashCacheEntry>>) {
        synchronized(hashCacheCacheLock) {
            cachedHashCacheRaw = raw
            cachedHashCacheDecoded = decoded
        }
    }

    // Single-entry parse cache for the bounded per-rule sync listing state
    // map (DAV-02 S3). Like the hash cache, unchanged preference value
    // references avoid re-validating up to 16 MiB on unrelated edits. The
    // cache also carries eviction metadata so hot writes of one rule do not
    // re-decode/re-encode every untouched canonical state.
    private data class CachedListingStates(
        val decoded: Decoded<Map<String, String>>,
        val tokenUpdatedAtMs: Map<String, Long>,
    )

    private val listingStatesCacheLock = Any()
    private var cachedListingStatesRaw: String? = null
    private var cachedListingStates: CachedListingStates? = null

    private fun decodeListingStatesEntry(raw: String?): CachedListingStates {
        synchronized(listingStatesCacheLock) {
            val cached = cachedListingStates
            if (cached != null &&
                (raw === cachedListingStatesRaw ||
                    (raw != null && cachedListingStatesRaw != null && raw == cachedListingStatesRaw))
            ) {
                return cached
            }
        }
        val decoded = SyncListingStoreCodec.decode(raw)
        val entry = CachedListingStates(
            decoded = Decoded(decoded.states, ok = decoded.ok),
            tokenUpdatedAtMs = decoded.tokenUpdatedAtMsByRule,
        )
        synchronized(listingStatesCacheLock) {
            cachedListingStatesRaw = raw
            cachedListingStates = entry
        }
        return entry
    }

    private fun decodeListingStates(raw: String?): Decoded<Map<String, String>> =
        decodeListingStatesEntry(raw).decoded

    private fun seedDecodedListingStates(
        raw: String?,
        decoded: Decoded<Map<String, String>>,
        tokenUpdatedAtMs: Map<String, Long> = emptyMap(),
    ) {
        synchronized(listingStatesCacheLock) {
            cachedListingStatesRaw = raw
            cachedListingStates = CachedListingStates(decoded, tokenUpdatedAtMs)
        }
    }

    private object Keys {
        val profiles = stringPreferencesKey("profiles_json")
        val rules = stringPreferencesKey("rules_json")
        val settings = stringPreferencesKey("settings_json")
        val synced = stringPreferencesKey("synced_json")
        val logs = stringPreferencesKey("logs_json")
        val transferDiagnostics = stringPreferencesKey("transfer_diagnostics_json")
        val runMetrics = stringPreferencesKey("run_metrics_json")
        val localHashCache = stringPreferencesKey("local_hash_cache_json")
        val syncListingStates = stringPreferencesKey("sync_listing_states_json")
        val journalGeneration = stringPreferencesKey("journal_generation")
        val lastSeenLog = stringPreferencesKey("last_seen_log_id")
        val backup = stringPreferencesKey("corrupt_backup_json")
        val storeReset = STORE_RESET_KEY

        fun backupKeyOf(key: Preferences.Key<String>) = stringPreferencesKey("${key.name}_corrupt_backup")
    }

    /**
     * Live state; decodes off the main thread. A read/storage failure is
     * surfaced as the reset warning instead of silently showing empty data.
     */
    val stateFlow: Flow<AppState> = dataStore.data
        .catch { e ->
            if (e is CancellationException) throw e
            emit(preferencesOf(STORE_RESET_KEY to "1"))
        }
        .map { decode(it) }
        .flowOn(Dispatchers.Default)

    override suspend fun load(): AppState = withContext(Dispatchers.Default) {
        val prefs = dataStore.data.first()
        val rawProfiles = StateCodec.decodeProfiles(prefs[Keys.profiles]).value
        if (rawProfiles.none { WebDavUrl.legacyUserInfo(it.baseUrl) != null }) {
            return@withContext decode(prefs)
        }
        // Migrate legacy profiles whose Base URL embedded credentials in
        // plaintext, inside a single edit over the FRESHEST persisted profiles
        // so a concurrent profile save cannot be overwritten.
        dataStore.edit { fresh ->
            val current = StateCodec.decodeProfiles(fresh[Keys.profiles])
            if (!current.ok) fresh[Keys.backupKeyOf(Keys.profiles)] = fresh[Keys.profiles] ?: ""
            val sanitized = sanitizeLegacyProfiles(current.value)
            if (sanitized !== current.value) {
                fresh[Keys.profiles] = StateCodec.encodeProfiles(sanitized)
            }
        }
        decode(dataStore.data.first())
    }

    /**
     * Moves URL-embedded credentials into the proper fields (username and a
     * Keystore-encrypted password). If encryption of an embedded password
     * fails, that profile is left untouched so the password is never dropped
     * silently. Returns the same list instance when nothing changed.
     */
    private fun sanitizeLegacyProfiles(profiles: List<ServerProfile>): List<ServerProfile> {
        var changed = false
        val result = profiles.map { profile ->
            val info = WebDavUrl.legacyUserInfo(profile.baseUrl) ?: return@map profile
            val cleanUrl = WebDavUrl.stripCredentials(profile.baseUrl) ?: return@map profile
            val username = profile.username.ifBlank { info.username }
            var encryptedPassword = profile.encryptedPassword
            if (encryptedPassword.isEmpty() && info.password.isNotEmpty()) {
                val encrypted = runCatching {
                    KeystoreCrypto.encrypt(info.password, "profile:${profile.id}:password")
                }.getOrNull()
                if (encrypted.isNullOrEmpty()) return@map profile // keep original; retry next load
                encryptedPassword = encrypted
            }
            changed = true
            profile.copy(baseUrl = cleanUrl, username = username, encryptedPassword = encryptedPassword)
        }
        return if (changed) result else profiles
    }

    private fun decode(prefs: Preferences): AppState {
        val rawProfiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
        val profiles = rawProfiles.copy(value = sanitizeLegacyProfiles(rawProfiles.value))
        val rules = StateCodec.decodeRules(prefs[Keys.rules])
        val settings = StateCodec.decodeSettings(prefs[Keys.settings])
        val synced = StateCodec.decodeSynced(prefs[Keys.synced])
        val logs = StateCodec.decodeLogs(prefs[Keys.logs])
        val diagnostics = StateCodec.decodeTransferDiagnostics(prefs[Keys.transferDiagnostics])
        val runMetrics = StateCodec.decodeRunMetrics(prefs[Keys.runMetrics])
        val hashCache = decodeHashCache(prefs[Keys.localHashCache])
        val listingStates = decodeListingStates(prefs[Keys.syncListingStates])
        val corrupt = buildList {
            if (!profiles.ok) add("servers")
            if (!rules.ok) add("folder rules")
            if (!settings.ok) add("settings")
            if (!synced.ok) add("sync records")
            if (!logs.ok) add("logs")
            if (!diagnostics.ok) add("transfer diagnostics")
            if (!runMetrics.ok) add("sync history")
            if (!hashCache.ok) add("local hash cache")
            if (!listingStates.ok) add("sync listing states")
        }
        return AppState(
            profiles = profiles.value,
            rules = rules.value,
            settings = settings.value,
            syncedFiles = synced.value,
            logs = logs.value,
            transferDiagnostics = diagnostics.value,
            runMetrics = runMetrics.value,
            localHashCache = hashCache.value,
            syncListingStates = listingStates.value,
            lastSeenLogId = prefs[Keys.lastSeenLog],
            corruptKeys = corrupt,
            storeReset = prefs[Keys.storeReset] == "1",
        )
    }

    // -- collection saves (with corruption backup) ---------------------------

    suspend fun saveProfiles(profiles: List<ServerProfile>) {
        dataStore.edit { prefs ->
            val current = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.profiles)] = prefs[Keys.profiles] ?: ""
            prefs[Keys.profiles] = StateCodec.encodeProfiles(profiles)
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            if (!current.ok || !rules.ok) {
                // Without a trustworthy old account binding, cached listing
                // states cannot be proven valid -> fail closed (full listing).
                clearAllListingStates(prefs)
            } else {
                val oldById = current.value.associateBy { it.id }
                val newById = profiles.associateBy { it.id }
                val affected = rules.value.filter { rule ->
                    val old = oldById[rule.profileId] ?: return@filter false
                    val new = newById[rule.profileId]
                    new == null || !SyncListingBinding.sameListingAccount(old, new)
                }.mapTo(HashSet()) { it.id }
                removeListingStatesForRules(prefs, affected)
            }
            if (!current.ok || !rules.ok ||
                profilesJournalAffected(current.value, profiles, rules.value)
            ) {
                bumpJournalGeneration(prefs)
            }
        }
    }

    suspend fun saveRules(rules: List<FolderRule>) {
        dataStore.edit { prefs ->
            val oldRules = StateCodec.decodeRules(prefs[Keys.rules])
            if (!oldRules.ok) prefs[Keys.backupKeyOf(Keys.rules)] = prefs[Keys.rules] ?: ""
            prefs[Keys.rules] = StateCodec.encodeRules(rules)
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!oldRules.ok || !profiles.ok) {
                clearAllListingStates(prefs)
            } else {
                val profileMap = profiles.value.associateBy { it.id }
                val oldById = oldRules.value.associateBy { it.id }
                val newById = rules.associateBy { it.id }
                val affected = oldRules.value.filter { old ->
                    val new = newById[old.id]
                    if (new == null) {
                        true
                    } else {
                        val oldIdentity = SyncListingBinding.identityFor(old, profileMap[old.profileId])
                        val newIdentity = SyncListingBinding.identityFor(new, profileMap[new.profileId])
                        old.profileId != new.profileId ||
                            old.useSyncCollection != new.useSyncCollection ||
                            oldIdentity == null || newIdentity == null || oldIdentity != newIdentity
                    }
                }.mapTo(HashSet()) { it.id }
                val keep = oldRules.value.filter { old ->
                    old.id in newById && old.id !in affected
                }.mapTo(HashSet()) { it.id }
                retainListingStatesForRules(prefs, keep)
            }
            if (!oldRules.ok || !profiles.ok ||
                rulesJournalAffected(oldRules.value, rules, profiles.value)
            ) {
                bumpJournalGeneration(prefs)
            }
        }
    }

    suspend fun saveSettings(settings: AppSettings) =
        editCollection(Keys.settings, { StateCodec.decodeSettings(it).ok }, StateCodec.encodeSettings(settings))

    suspend fun saveLogs(logs: List<SyncLogEntry>) =
        editCollection(
            Keys.logs, { StateCodec.decodeLogs(it).ok },
            StateCodec.encodeLogs(logs.takeLast(MAX_LOGS)),
        )

    suspend fun saveSyncedFiles(records: List<SyncedFileRecord>) {
        dataStore.edit { prefs ->
            val oldRaw = prefs[Keys.synced]
            val old = StateCodec.decodeSynced(oldRaw)
            if (oldRaw != null && !old.ok) {
                prefs[Keys.backupKeyOf(Keys.synced)] = oldRaw
            }
            prefs[Keys.synced] = StateCodec.encodeSynced(records)
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            // XFER-07 S2: explicit record reset/clear (any previous record
            // removed, including a rule that now has none) or untrusted
            // previous state invalidates the journal generation in the same
            // edit. Adding/updating records without removing any does not bump.
            val oldRecordRuleIds = old.value.mapTo(HashSet()) { it.ruleId }
            val newRecordRuleIds = records.mapTo(HashSet()) { it.ruleId }
            val newRecordKeys = records.mapTo(HashSet()) { it.ruleId to it.relativePath }
            val journalInvalidated = (oldRaw != null && !old.ok) ||
                !rules.ok ||
                old.value.any { (it.ruleId to it.relativePath) !in newRecordKeys } ||
                oldRecordRuleIds.any { it !in newRecordRuleIds }
            if (journalInvalidated) bumpJournalGeneration(prefs)
            // Explicit record reset/clear (old records -> none for a rule)
            // and rule removal invalidate the rule's listing token/snapshot.
            // A rule with zero records in both old and new keeps its valid
            // state (unchanged record map is not a reset).
            val rawStates = prefs[Keys.syncListingStates] ?: return@edit
            if (!old.ok || !rules.ok) {
                clearAllListingStates(prefs)
                return@edit
            }
            val current = decodeListingStatesEntry(rawStates)
            if (!current.decoded.ok) prefs[Keys.backupKeyOf(Keys.syncListingStates)] = rawStates
            val existingRuleIds = rules.value.mapTo(HashSet()) { it.id }
            val next = current.decoded.value.filterKeys { ruleId ->
                ruleId in existingRuleIds &&
                    !(ruleId in oldRecordRuleIds && ruleId !in newRecordRuleIds)
            }
            applyListingStatesMap(prefs, next, current.tokenUpdatedAtMs)
        }
    }

    suspend fun saveTransferDiagnostics(diagnostics: List<TransferDiagnosticEntry>) =
        editCollection(
            Keys.transferDiagnostics,
            { StateCodec.decodeTransferDiagnostics(it).ok },
            StateCodec.encodeTransferDiagnostics(diagnostics),
        )

    suspend fun saveRunMetrics(history: List<SyncRunMetric>) =
        editCollection(
            Keys.runMetrics,
            { StateCodec.decodeRunMetrics(it).ok },
            StateCodec.encodeRunMetrics(history),
        )

    /** Replaces the bounded device-local hash cache (tests/clear/maintenance). */
    suspend fun saveLocalHashCache(entries: List<LocalHashCacheEntry>) =
        editCollection(
            Keys.localHashCache,
            { StateCodec.decodeLocalHashCache(it).ok },
            StateCodec.encodeLocalHashCache(entries),
        )

    /** Clears only the derived local hash cache (never records/settings/logs). */
    suspend fun clearLocalHashCache() = saveLocalHashCache(emptyList())

    /**
     * Atomically appends bounded local observability data (diagnostics and run
     * history) in one edit, backing up corrupt raw blobs like other collections.
     * Logs/rules/profiles/synced records are never touched.
     */
    override suspend fun recordSyncObservability(
        diagnostics: List<TransferDiagnosticEntry>,
        history: List<SyncRunMetric>,
    ) {
        if (diagnostics.isEmpty() && history.isEmpty()) return
        dataStore.edit { prefs ->
            var historyToMerge = history
            if (diagnostics.isNotEmpty()) {
                val current = StateCodec.decodeTransferDiagnostics(prefs[Keys.transferDiagnostics])
                if (!current.ok) {
                    prefs[Keys.backupKeyOf(Keys.transferDiagnostics)] =
                        prefs[Keys.transferDiagnostics] ?: ""
                }
                val evicted = SyncMetrics.evictedDiagnosticsCount(current.value, diagnostics)
                historyToMerge = SyncMetrics.addDiagnosticsOmitted(historyToMerge, evicted)
                prefs[Keys.transferDiagnostics] = StateCodec.encodeTransferDiagnostics(
                    SyncMetrics.mergeDiagnostics(current.value, diagnostics),
                )
            }
            if (historyToMerge.isNotEmpty()) {
                val current = StateCodec.decodeRunMetrics(prefs[Keys.runMetrics])
                if (!current.ok) {
                    prefs[Keys.backupKeyOf(Keys.runMetrics)] = prefs[Keys.runMetrics] ?: ""
                }
                prefs[Keys.runMetrics] = StateCodec.encodeRunMetrics(
                    SyncMetrics.mergeHistory(current.value, historyToMerge),
                )
            }
        }
    }

    override suspend fun updateLocalHashCache(
        ruleId: String,
        scope: String,
        entries: List<LocalHashCacheEntry>,
        removals: Set<String>,
    ): Boolean {
        if (entries.isEmpty() && removals.isEmpty()) return true
        val validEntries = entries.filter {
            it.ruleId == ruleId && it.scope == scope && LocalHashCache.isValidEntry(it)
        }
        if (validEntries.isEmpty() && removals.isEmpty()) return false
        var applied = false
        dataStore.edit { prefs ->
            // Mid-run opt-out: reject late writes once cache is disabled so
            // violating a fresh user setting never resurrects cache entries.
            val settings = StateCodec.decodeSettings(prefs[Keys.settings])
            if (!settings.ok || !settings.value.localHashCacheEnabled) return@edit
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            val rule = rules.value.firstOrNull { it.id == ruleId } ?: return@edit
            if (!rule.enabled) return@edit
            val profile = profiles.value.firstOrNull { it.id == rule.profileId } ?: return@edit
            if (LocalHashCache.scopeFor(rule, profile) != scope) return@edit
            val current = decodeHashCache(prefs[Keys.localHashCache])
            if (!current.ok) {
                prefs[Keys.backupKeyOf(Keys.localHashCache)] =
                    prefs[Keys.localHashCache] ?: ""
            }
            val next = LocalHashCache.applyUpdate(current.value, ruleId, validEntries, removals, scope)
            val encoded = StateCodec.encodeLocalHashCacheNormalizedWithEntries(next)
            prefs[Keys.localHashCache] = encoded.raw
            seedDecodedHashCache(encoded.raw, Decoded(encoded.entries, ok = true))
            applied = true
        }
        return applied
    }

    override suspend fun removeLocalHashCachePaths(ruleId: String, relativePaths: Set<String>) {
        if (relativePaths.isEmpty()) return
        dataStore.edit { prefs ->
            val raw = prefs[Keys.localHashCache] ?: return@edit
            val current = decodeHashCache(raw)
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.localHashCache)] = raw
            val next = LocalHashCache.remove(current.value, ruleId, relativePaths)
            val encoded = StateCodec.encodeLocalHashCacheNormalizedWithEntries(next)
            prefs[Keys.localHashCache] = encoded.raw
            seedDecodedHashCache(encoded.raw, Decoded(encoded.entries, ok = true))
        }
    }

    private fun clearHashCacheForRules(prefs: MutablePreferences, ruleIds: Set<String>) {
        if (ruleIds.isEmpty()) return
        val raw = prefs[Keys.localHashCache] ?: return
        val current = decodeHashCache(raw)
        if (!current.ok) prefs[Keys.backupKeyOf(Keys.localHashCache)] = raw
        val next = LocalHashCache.removeRules(current.value, ruleIds)
        val encoded = StateCodec.encodeLocalHashCacheNormalizedWithEntries(next)
        prefs[Keys.localHashCache] = encoded.raw
        seedDecodedHashCache(encoded.raw, Decoded(encoded.entries, ok = true))
    }

    private fun clearAllHashCache(prefs: MutablePreferences) {
        val raw = prefs[Keys.localHashCache] ?: return
        val current = decodeHashCache(raw)
        if (!current.ok) prefs[Keys.backupKeyOf(Keys.localHashCache)] = raw
        val encoded = StateCodec.encodeLocalHashCacheNormalized(emptyList())
        prefs[Keys.localHashCache] = encoded
        seedDecodedHashCache(encoded, Decoded(emptyList(), ok = true))
    }

    // -- DAV-02 S3 listing-state helpers (backup-safe, bounded) --------------

    /**
     * Encodes/writes pre-validated canonical [states] under the listing-state
     * key; returns false when [protectedRuleId] is non-null and could not be
     * retained (e.g. oversize). [tokenUpdatedAtMs] carries cached eviction
     * metadata to avoid re-decoding/re-encoding untouched states. An empty map
     * removes the preference key (missing == empty legacy).
     */
    private fun applyListingStatesMap(
        prefs: MutablePreferences,
        states: Map<String, String>,
        tokenUpdatedAtMs: Map<String, Long>,
        protectedRuleId: String? = null,
    ): Boolean {
        val encoded = StateCodec.encodeSyncListingStatesValidated(
            states,
            tokenUpdatedAtMs,
            SyncListingStoreLimits(),
            protectedRuleId,
        )
        if (protectedRuleId != null && protectedRuleId !in encoded.states) return false
        val retainedTimes = LinkedHashMap<String, Long>()
        for (ruleId in encoded.states.keys) {
            tokenUpdatedAtMs[ruleId]?.let { retainedTimes[ruleId] = it }
        }
        if (encoded.states.isEmpty()) {
            prefs.remove(Keys.syncListingStates)
            seedDecodedListingStates(null, Decoded(emptyMap(), ok = true), emptyMap())
        } else {
            prefs[Keys.syncListingStates] = encoded.raw
            seedDecodedListingStates(encoded.raw, Decoded(encoded.states, ok = true), retainedTimes)
        }
        return true
    }

    private fun filterListingStates(
        prefs: MutablePreferences,
        keep: (String) -> Boolean,
    ): Boolean {
        val raw = prefs[Keys.syncListingStates] ?: return false
        val current = decodeListingStatesEntry(raw)
        if (!current.decoded.ok) prefs[Keys.backupKeyOf(Keys.syncListingStates)] = raw
        val next = LinkedHashMap<String, String>()
        for ((ruleId, encoded) in current.decoded.value) {
            if (keep(ruleId)) next[ruleId] = encoded
        }
        applyListingStatesMap(prefs, next, current.tokenUpdatedAtMs)
        return true
    }

    private fun removeListingStatesForRules(prefs: MutablePreferences, ruleIds: Set<String>) {
        if (ruleIds.isEmpty()) return
        filterListingStates(prefs) { it !in ruleIds }
    }

    private fun retainListingStatesForRules(prefs: MutablePreferences, ruleIds: Set<String>) {
        filterListingStates(prefs) { it in ruleIds }
    }

    private fun clearAllListingStates(prefs: MutablePreferences) {
        val raw = prefs[Keys.syncListingStates] ?: return
        val current = decodeListingStates(raw)
        if (!current.ok) prefs[Keys.backupKeyOf(Keys.syncListingStates)] = raw
        prefs.remove(Keys.syncListingStates)
        seedDecodedListingStates(null, Decoded(emptyMap(), ok = true), emptyMap())
    }

    private fun sameProfileAccount(a: ServerProfile, b: ServerProfile): Boolean =
        a.baseUrl.trim().trimEnd('/').lowercase(java.util.Locale.ROOT) ==
            b.baseUrl.trim().trimEnd('/').lowercase(java.util.Locale.ROOT) &&
            a.username.trim() == b.username.trim()

    // -- XFER-07 S2 journal generation helpers (same-edit, atomic) -----------

    private fun journalGeneration(prefs: Preferences): Long =
        TransferJournal.parseConfigGeneration(prefs[Keys.journalGeneration])

    private fun bumpJournalGeneration(prefs: MutablePreferences) {
        val current = journalGeneration(prefs)
        prefs[Keys.journalGeneration] =
            TransferJournal.formatConfigGeneration(TransferJournal.nextConfigGeneration(current))
    }

    /**
     * Journal profile account key. Uses the canonical WebDAV URL (path-case
     * sensitive) when valid, otherwise falls back to a normalized raw string so
     * an unchanged profile with an invalid/blank URL never causes spurious
     * generation bumps. Includes the auth scheme because journal rule bindings
     * hash it (Basic <-> Digest switches change what a journal entry means).
     */
    private fun journalProfileUrl(profile: ServerProfile): String =
        WebDavUrl.validateAndNormalize(profile.baseUrl).normalized
            ?: profile.baseUrl.trim().trimEnd('/').lowercase(java.util.Locale.ROOT)

    private fun journalProfileAuth(profile: ServerProfile): String =
        profile.auth.name.trim().uppercase(java.util.Locale.ROOT)

    private fun profileAccountChangedForJournal(a: ServerProfile, b: ServerProfile): Boolean =
        journalProfileUrl(a) != journalProfileUrl(b) ||
            a.username.trim() != b.username.trim() ||
            journalProfileAuth(a) != journalProfileAuth(b)

    /**
     * Existing-profile delete/account/auth change invalidates journal entries.
     * Adding a profile that fills a previously orphan rule's `profileId` also
     * changes that rule's binding/scope (missing profile -> concrete profile)
     * and bumps when the prior state was clean.
     */
    private fun profilesJournalAffected(
        oldProfiles: List<ServerProfile>,
        newProfiles: List<ServerProfile>,
        rules: List<FolderRule>,
    ): Boolean {
        val oldById = oldProfiles.associateBy { it.id }
        val newById = newProfiles.associateBy { it.id }
        if (oldProfiles.any { old ->
                val new = newById[old.id] ?: return@any true
                profileAccountChangedForJournal(old, new)
            }
        ) {
            return true
        }
        val addedIds = newProfiles.filter { it.id !in oldById }.mapTo(HashSet()) { it.id }
        return addedIds.isNotEmpty() && rules.any { it.profileId in addedIds }
    }

    /**
     * Rule deletion, enabled toggle, profile/identity/scope change invalidates
     * journal entries. Rename-only edits and pure rule additions keep the
     * generation (no existing journal entry changes meaning).
     */
    private fun rulesJournalAffected(
        oldRules: List<FolderRule>,
        newRules: List<FolderRule>,
        profiles: List<ServerProfile>,
    ): Boolean {
        val newById = newRules.associateBy { it.id }
        val profilesById = profiles.associateBy { it.id }
        return oldRules.any { old ->
            val new = newById[old.id] ?: return@any true
            if (old.enabled != new.enabled) return@any true
            if (old.profileId != new.profileId) return@any true
            if (!RuleIdentity.sameIdentity(old, new)) return@any true
            LocalHashCache.scopeFor(old, profilesById[old.profileId]) !=
                LocalHashCache.scopeFor(new, profilesById[new.profileId])
        }
    }

    /** Writes [encoded] under [key], first keeping a backup if the old raw JSON was corrupt. */
    private suspend fun editCollection(
        key: Preferences.Key<String>,
        isValid: (String) -> Boolean,
        encoded: String,
    ) {
        dataStore.edit { prefs ->
            val old = prefs[key]
            if (old != null && !isValid(old)) {
                prefs[Keys.backupKeyOf(key)] = old
            }
            prefs[key] = encoded
        }
    }

    // -- DAV-02 S3 device-local listing state APIs ---------------------------

    override suspend fun loadSyncListingState(ruleId: String): SyncListingState? =
        withContext(Dispatchers.Default) {
            val prefs = dataStore.data.first()
            val decoded = decodeListingStates(prefs[Keys.syncListingStates])
            val encoded = decoded.value[ruleId] ?: return@withContext null
            val state = (SyncListingCodec.decode(encoded) as? SyncListingDecodeResult.Ok)?.state
                ?: return@withContext null
            if (state.identity.ruleId != ruleId) return@withContext null
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok || !profiles.ok) return@withContext null
            val rule = rules.value.firstOrNull { it.id == ruleId } ?: return@withContext null
            val profile = profiles.value.firstOrNull { it.id == rule.profileId }
                ?: return@withContext null
            val expected = SyncListingBinding.identityFor(rule, profile) ?: return@withContext null
            state.takeIf { it.identity == expected }
        }

    override suspend fun loadSyncListingStates(): Map<String, SyncListingState> =
        withContext(Dispatchers.Default) {
            val prefs = dataStore.data.first()
            val decoded = decodeListingStates(prefs[Keys.syncListingStates])
            if (decoded.value.isEmpty()) return@withContext emptyMap()
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok || !profiles.ok) return@withContext emptyMap()
            val rulesById = rules.value.associateBy { it.id }
            val profilesById = profiles.value.associateBy { it.id }
            val result = LinkedHashMap<String, SyncListingState>()
            for ((ruleId, encoded) in decoded.value) {
                val state = (SyncListingCodec.decode(encoded) as? SyncListingDecodeResult.Ok)?.state
                    ?: continue
                if (state.identity.ruleId != ruleId) continue
                val rule = rulesById[ruleId] ?: continue
                val profile = profilesById[rule.profileId] ?: continue
                val expected = SyncListingBinding.identityFor(rule, profile) ?: continue
                if (state.identity == expected) result[ruleId] = state
            }
            result
        }

    override suspend fun saveSyncListingState(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String,
    ): Boolean {
        val validated = SyncListingStoreCodec.validatedForRule(
            ruleId,
            expectedIdentity,
            encodedListingState,
            SyncListingStoreLimits(),
        ) ?: return false
        val canonical = validated.canonical
        var applied = false
        dataStore.edit { prefs ->
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok || !profiles.ok) return@edit
            val freshRule = rules.value.firstOrNull { it.id == ruleId } ?: return@edit
            if (!freshRule.enabled) return@edit
            val freshProfile = profiles.value.firstOrNull { it.id == freshRule.profileId }
                ?: return@edit
            if (SyncListingBinding.identityFor(freshRule, freshProfile) != expectedIdentity) {
                return@edit
            }
            val rawStates = prefs[Keys.syncListingStates]
            val current = decodeListingStatesEntry(rawStates)
            val freshRuleIds = rules.value.mapTo(HashSet()) { it.id }
            val next = LinkedHashMap<String, String>()
            for ((id, encoded) in current.decoded.value) {
                if (id in freshRuleIds) next[id] = encoded
            }
            next[ruleId] = canonical
            val nextTimes = HashMap(current.tokenUpdatedAtMs)
            nextTimes[ruleId] = validated.tokenUpdatedAtMs
            val encoded = applyListingStatesMap(prefs, next, nextTimes, protectedRuleId = ruleId)
            if (!encoded) return@edit
            if (!current.decoded.ok) {
                prefs[Keys.backupKeyOf(Keys.syncListingStates)] = rawStates ?: ""
            }
            applied = true
        }
        return applied
    }

    override suspend fun commitSyncListingAndSyncedIfRule(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String?,
        recordsTransform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>?,
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)?,
    ): Boolean {
        val validated =
            if (encodedListingState != null) {
                SyncListingStoreCodec.validatedForRule(
                    ruleId,
                    expectedIdentity,
                    encodedListingState,
                    SyncListingStoreLimits(),
                ) ?: return false
            } else {
                null
            }
        val canonical: String? = validated?.canonical
        var applied = false
        dataStore.edit { prefs ->
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok || !profiles.ok) return@edit
            val freshRule = rules.value.firstOrNull { it.id == ruleId } ?: return@edit
            if (!freshRule.enabled) return@edit
            val freshProfile = profiles.value.firstOrNull { it.id == freshRule.profileId }
                ?: return@edit
            if (SyncListingBinding.identityFor(freshRule, freshProfile) != expectedIdentity) {
                return@edit
            }
            if (ruleMatches != null && !ruleMatches(freshRule, profiles.value)) return@edit
            val synced = StateCodec.decodeSynced(prefs[Keys.synced])
            val nextSynced = recordsTransform(synced.value) ?: return@edit
            val rawStates = prefs[Keys.syncListingStates]
            val current = decodeListingStatesEntry(rawStates)
            val freshRuleIds = rules.value.mapTo(HashSet()) { it.id }
            val nextStates = LinkedHashMap<String, String>()
            for ((id, encoded) in current.decoded.value) {
                if (id in freshRuleIds) nextStates[id] = encoded
            }
            if (canonical != null) nextStates[ruleId] = canonical else nextStates.remove(ruleId)
            val nextTimes = HashMap(current.tokenUpdatedAtMs)
            if (validated != null) {
                nextTimes[ruleId] = validated.tokenUpdatedAtMs
            } else {
                nextTimes.remove(ruleId)
            }
            val encoded = StateCodec.encodeSyncListingStatesValidated(
                nextStates,
                nextTimes,
                SyncListingStoreLimits(),
                protectedRuleId = if (canonical != null) ruleId else null,
            )
            if (canonical != null && ruleId !in encoded.states) return@edit
            val retainedTimes = LinkedHashMap<String, Long>()
            for (id in encoded.states.keys) {
                nextTimes[id]?.let { retainedTimes[id] = it }
            }
            // All validation/transforms succeeded: write records and listing
            // state together (or neither if anything above aborted/throws).
            if (!synced.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
            if (!current.decoded.ok) {
                prefs[Keys.backupKeyOf(Keys.syncListingStates)] = rawStates ?: ""
            }
            prefs[Keys.synced] = StateCodec.encodeSynced(nextSynced)
            if (encoded.states.isEmpty()) {
                prefs.remove(Keys.syncListingStates)
                seedDecodedListingStates(null, Decoded(emptyMap(), ok = true), emptyMap())
            } else {
                prefs[Keys.syncListingStates] = encoded.raw
                seedDecodedListingStates(encoded.raw, Decoded(encoded.states, ok = true), retainedTimes)
            }
            applied = true
        }
        return applied
    }

    override suspend fun clearSyncListingState(ruleId: String) {
        dataStore.edit { prefs -> removeListingStatesForRules(prefs, setOf(ruleId)) }
    }

    override suspend fun clearAllSyncListingStates() {
        dataStore.edit { prefs -> clearAllListingStates(prefs) }
    }

    /**
     * Copies [key]'s corrupt raw value into its `_corrupt_backup` slot only
     * when no backup is already present, preserving the first/oldest corrupt
     * evidence like [preserveCorruptBackups]. Called inside the same atomic
     * edit that reports CORRUPT_CONFIG/CORRUPT_SYNCED without touching the raw
     * key; if the edit/backup write fails the transaction aborts fail-closed
     * and the raw value stays untouched.
     */
    private fun backupCorruptRawIfAbsent(
        prefs: MutablePreferences,
        key: Preferences.Key<String>,
    ) {
        val raw = prefs[key] ?: return
        val backupKey = Keys.backupKeyOf(key)
        if (prefs[backupKey] == null) prefs[backupKey] = raw
    }

    // -- XFER-07 S2 journal generation/merge APIs ----------------------------

    override suspend fun currentJournalGeneration(): Long = try {
        withContext(Dispatchers.Default) {
            journalGeneration(dataStore.data.first())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Fail closed: -1 never matches a valid persisted generation (>= 0) so
        // callers cannot mistake a read failure for generation 0.
        TransferJournal.CONFIG_GENERATION_UNAVAILABLE
    }

    override suspend fun applyJournalCompletions(
        ruleId: String,
        expectedBinding: JournalRuleBinding?,
        expectedGeneration: Long?,
        completions: List<JournalCompletion>,
        protectedPaths: Set<String>,
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)?,
    ): JournalCompletionResult {
        var result = JournalCompletionResult(JournalMergeStatus.UNSUPPORTED)
        dataStore.edit { prefs ->
            val generation = journalGeneration(prefs)
            // Production-safe contract: never merge without both a fresh
            // expected binding and a valid non-negative expected generation
            // (S3/S4 must always pass both). Validation rechecks inside this
            // transaction against the freshest persisted state.
            if (expectedBinding == null || expectedGeneration == null) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.INVALID_REQUEST,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            if (expectedGeneration < 0L || generation != expectedGeneration) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.STALE_GENERATION,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok || !profiles.ok) {
                // Corrupt raw config blobs are backed up fill-only-if-absent
                // and left untouched; backup happens in this same edit so a
                // backup write failure aborts fail-closed.
                if (!rules.ok) backupCorruptRawIfAbsent(prefs, Keys.rules)
                if (!profiles.ok) backupCorruptRawIfAbsent(prefs, Keys.profiles)
                result = JournalCompletionResult(
                    status = JournalMergeStatus.CORRUPT_CONFIG,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            val freshRule = rules.value.firstOrNull { it.id == ruleId }
            if (freshRule == null) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.RULE_MISSING,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            if (!freshRule.enabled) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.RULE_DISABLED,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            val freshProfile = profiles.value.firstOrNull { it.id == freshRule.profileId }
            if (freshProfile == null ||
                expectedBinding.ruleId != ruleId ||
                !expectedBinding.matches(freshRule, freshProfile)
            ) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.IDENTITY_MISMATCH,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            if (ruleMatches != null && !ruleMatches(freshRule, profiles.value)) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.IDENTITY_MISMATCH,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            if (!JournalMerge.areValidForRule(ruleId, completions)) {
                result = JournalCompletionResult(
                    status = JournalMergeStatus.INVALID_COMPLETIONS,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            val synced = StateCodec.decodeSynced(prefs[Keys.synced])
            if (!synced.ok) {
                // Preserve any pre-existing corrupt backup (fill only when
                // absent like preserveCorruptBackups) and never overwrite the
                // corrupt raw synced blob; same-edit failure aborts fail-closed.
                backupCorruptRawIfAbsent(prefs, Keys.synced)
                result = JournalCompletionResult(
                    status = JournalMergeStatus.CORRUPT_SYNCED,
                    generation = generation,
                    rejected = completions.size,
                )
                return@edit
            }
            val outcome = JournalMerge.apply(
                records = synced.value,
                ruleId = ruleId,
                completions = completions,
                protectedPaths = protectedPaths,
            )
            if (outcome.changed > 0) {
                prefs[Keys.synced] = StateCodec.encodeSynced(outcome.records)
            }
            result = JournalCompletionResult(
                status = JournalMergeStatus.APPLIED,
                generation = generation,
                applied = outcome.applied,
                changed = outcome.changed,
                inserted = outcome.inserted,
                updated = outcome.updated,
                removed = outcome.removed,
                rejected = outcome.rejected,
            )
        }
        return result
    }

    // -- atomic cross-collection operations ---------------------------------

    /**
     * Atomically read-modify-writes the synced-file records (used by the
     * engine). Returns the resulting list. XFER-07 S2 decision: ordinary
     * engine-driven removals here intentionally do not bump the journal
     * generation (the engine runs under one generation; explicit resets use
     * saveSyncedFiles/updateRulesAndSynced/profile-clear/import paths).
     */
    override suspend fun updateSynced(
        transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
    ): List<SyncedFileRecord> {
        var result: List<SyncedFileRecord> = emptyList()
        dataStore.edit { prefs ->
            val current = StateCodec.decodeSynced(prefs[Keys.synced])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
            val next = transform(current.value)
            result = next
            prefs[Keys.synced] = StateCodec.encodeSynced(next)
        }
        return result
    }

    /**
     * Atomically applies a complete configuration snapshot (settings,
     * profiles, rules AND synced records) in ONE DataStore edit/transaction.
     * The transform receives the FRESHEST persisted configuration read inside
     * the transaction, so a merge performed there cannot overwrite concurrent
     * worker record updates. Logs, lastSeenLogId, corrupt backups and
     * storeReset are never touched; corrupt raw collections are backed up
     * before replacement like every other collection save; the device-local
     * derived local hash cache is cleared atomically (SYNC-01/ARCH-04). If
     * [transform] throws, the edit is aborted and nothing is written.
     */
    suspend fun <T : Any> applyConfigImport(
        transform: (ConfigState) -> Pair<ConfigState, T>,
    ): T {
        var outcome: T? = null
        dataStore.edit { prefs ->
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val settings = StateCodec.decodeSettings(prefs[Keys.settings])
            val synced = StateCodec.decodeSynced(prefs[Keys.synced])
            if (!profiles.ok) prefs[Keys.backupKeyOf(Keys.profiles)] = prefs[Keys.profiles] ?: ""
            if (!rules.ok) prefs[Keys.backupKeyOf(Keys.rules)] = prefs[Keys.rules] ?: ""
            if (!settings.ok) prefs[Keys.backupKeyOf(Keys.settings)] = prefs[Keys.settings] ?: ""
            if (!synced.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
            val fresh = ConfigState(
                profiles = profiles.value,
                rules = rules.value,
                settings = settings.value,
                syncedFiles = synced.value,
            )
            val (next, result) = transform(fresh)
            prefs[Keys.profiles] = StateCodec.encodeProfiles(next.profiles)
            prefs[Keys.rules] = StateCodec.encodeRules(next.rules)
            prefs[Keys.settings] = StateCodec.encodeSettings(next.settings)
            prefs[Keys.synced] = StateCodec.encodeSynced(next.syncedFiles)
            // SYNC-01/ARCH-04: imported configuration can change rules,
            // accounts, trees, filters and synced baselines; derived local
            // hash entries are never carried by the archive and are cleared
            // atomically so no stale pre-import hash can be reused.
            clearAllHashCache(prefs)
            // DAV-02 S3: device-local sync listing snapshots/tokens are never
            // exported; clear them in the same transaction so imported config
            // always starts from a full listing (failed import aborts intact).
            clearAllListingStates(prefs)
            // XFER-07 S2: successful config import atomically invalidates any
            // separate transfer journal via the generation counter (failed/
            // throwing transforms abort the edit before this point).
            bumpJournalGeneration(prefs)
            outcome = result
        }
        @Suppress("UNCHECKED_CAST")
        return outcome as T
    }

    /**
     * Atomically updates rules and synced-file records together, e.g. when a
     * rule is edited/disabled/deleted or its records must be cleared. The
     * transform receives the freshest persisted rules, synced records AND
     * server profiles, so overlap checks cannot use stale account data.
     */
    suspend fun updateRulesAndSynced(
        transform: (
            List<FolderRule>,
            List<SyncedFileRecord>,
            List<ServerProfile>,
        ) -> Pair<List<FolderRule>, List<SyncedFileRecord>>,
    ) {
        dataStore.edit { prefs ->
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val synced = StateCodec.decodeSynced(prefs[Keys.synced])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!rules.ok) prefs[Keys.backupKeyOf(Keys.rules)] = prefs[Keys.rules] ?: ""
            if (!synced.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
            if (!profiles.ok) prefs[Keys.backupKeyOf(Keys.profiles)] = prefs[Keys.profiles] ?: ""
            val (newRules, newSynced) = transform(rules.value, synced.value, profiles.value)
            prefs[Keys.rules] = StateCodec.encodeRules(newRules)
            prefs[Keys.synced] = StateCodec.encodeSynced(newSynced)
            // SYNC-01/ARCH-04: drop cache entries for removed/disabled rules
            // and rules whose identity or scope (account/tree/encryption/
            // filters) changed; unchanged rules keep their cached hashes.
            val oldRules = rules.value
            val oldProfiles = profiles.value.associateBy { it.id }
            val newRulesById = newRules.associateBy { it.id }
            val affectedCacheRules = oldRules.filter { old ->
                val new = newRulesById[old.id]
                if (new == null || !old.enabled || !new.enabled) {
                    true
                } else if (!RuleIdentity.sameIdentity(old, new) || old.profileId != new.profileId) {
                    true
                } else {
                    LocalHashCache.scopeFor(old, oldProfiles[old.profileId]) !=
                        LocalHashCache.scopeFor(new, oldProfiles[new.profileId])
                }
            }.mapTo(mutableSetOf()) { it.id }
            clearHashCacheForRules(prefs, affectedCacheRules)
            // DAV-02 S3: clear sync listing state for removed rules, identity/
            // scope changes and record resets; a disabled-only change keeps
            // the state (staleness policy forces a fresh baseline after a long
            // gap; late writes are rejected while disabled).
            if (!rules.ok || !profiles.ok || !synced.ok) {
                clearAllListingStates(prefs)
            } else {
                val oldRecordRuleIds = synced.value.mapTo(HashSet()) { it.ruleId }
                val newRecordRuleIds = newSynced.mapTo(HashSet()) { it.ruleId }
                val affectedListingRules = oldRules.filter { old ->
                    val new = newRulesById[old.id]
                    if (new == null) {
                        true
                    } else {
                        val oldIdentity = SyncListingBinding.identityFor(old, oldProfiles[old.profileId])
                        val newProfile = profiles.value.firstOrNull { it.id == new.profileId }
                            ?: oldProfiles[new.profileId]
                        val newIdentity = SyncListingBinding.identityFor(new, newProfile)
                        old.profileId != new.profileId ||
                            old.useSyncCollection != new.useSyncCollection ||
                            oldIdentity == null || newIdentity == null || oldIdentity != newIdentity ||
                            (old.id in oldRecordRuleIds && old.id !in newRecordRuleIds)
                    }
                }.mapTo(mutableSetOf()) { it.id }
                val keepListingRules = oldRules.filter { old ->
                    old.id in newRulesById && old.id !in affectedListingRules
                }.mapTo(HashSet()) { it.id }
                retainListingStatesForRules(prefs, keepListingRules)
            }
            // XFER-07 S2: rule delete/toggle/identity-scope-account or record
            // reset invalidates journal entries in the same atomic edit.
            val oldRecordRuleIdsJournal = synced.value.mapTo(HashSet()) { it.ruleId }
            val newRecordRuleIdsJournal = newSynced.mapTo(HashSet()) { it.ruleId }
            val newRecordKeysJournal = newSynced.mapTo(HashSet()) { it.ruleId to it.relativePath }
            val journalAffected = !rules.ok || !synced.ok || !profiles.ok ||
                rulesJournalAffected(oldRules, newRules, profiles.value) ||
                oldRules.any { old ->
                    old.id in oldRecordRuleIdsJournal && old.id !in newRecordRuleIdsJournal
                } ||
                synced.value.any { (it.ruleId to it.relativePath) !in newRecordKeysJournal }
            if (journalAffected) bumpJournalGeneration(prefs)
        }
    }

    /**
     * Engine-path conditional record update; maintains the same documented
     * decision as [updateSynced]: ordinary record removals under the current
     * generation do not bump (explicit configuration/record resets do).
     */
    override suspend fun updateSyncedIfRule(
        ruleId: String,
        ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
        transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
    ): Boolean {
        var applied = false
        dataStore.edit { prefs ->
            val rules = StateCodec.decodeRules(prefs[Keys.rules])
            val profiles = StateCodec.decodeProfiles(prefs[Keys.profiles])
            val fresh = rules.value.firstOrNull { it.id == ruleId }
            if (!ruleMatches(fresh, profiles.value)) return@edit
            val current = StateCodec.decodeSynced(prefs[Keys.synced])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
            prefs[Keys.synced] = StateCodec.encodeSynced(transform(current.value))
            applied = true
        }
        return applied
    }

    /**
     * Saves a server profile and, when its account identity (URL/username)
     * changed, clears synced records/tombstones of rules using it — all in
     * one atomic edit.
     */
    suspend fun saveProfile(profile: ServerProfile, clearRecordsForProfile: Boolean) {
        dataStore.edit { prefs ->
            val current = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.profiles)] = prefs[Keys.profiles] ?: ""
            val oldProfile = current.value.firstOrNull { it.id == profile.id }
            val accountChanged = oldProfile != null && !sameProfileAccount(oldProfile, profile)
            val listingAccountChanged = oldProfile != null &&
                !SyncListingBinding.sameListingAccount(oldProfile, profile)
            val updated = if (current.value.any { it.id == profile.id }) {
                current.value.map { if (it.id == profile.id) profile else it }
            } else {
                current.value + profile
            }
            prefs[Keys.profiles] = StateCodec.encodeProfiles(updated)
            val rulesResult = StateCodec.decodeRules(prefs[Keys.rules])
            val rules = rulesResult.value
            val affected = rules.filter { it.profileId == profile.id }.map { it.id }.toSet()
            if (clearRecordsForProfile) {
                val synced = StateCodec.decodeSynced(prefs[Keys.synced])
                if (!synced.ok) prefs[Keys.backupKeyOf(Keys.synced)] = prefs[Keys.synced] ?: ""
                prefs[Keys.synced] = StateCodec.encodeSynced(
                    synced.value.filter { it.ruleId !in affected },
                )
            }
            if (clearRecordsForProfile || accountChanged) {
                // Profile account changes invalidate account-bound local hash
                // reuse even when records are cleared separately/not at all.
                clearHashCacheForRules(prefs, affected)
            }
            // DAV-02 S3: account changes, profile-driven record clears and
            // untrustworthy reads clear account-bound listing state atomically.
            // Listing comparison is path-case sensitive (unlike the legacy
            // overlap/hash-cache account comparison above).
            if (!current.ok || !rulesResult.ok) {
                clearAllListingStates(prefs)
            } else if (clearRecordsForProfile || listingAccountChanged) {
                removeListingStatesForRules(prefs, affected)
            }
            // XFER-07 S2: profile account/auth change, profile-driven record
            // clear, adding a profile that fills an orphan rule's profileId
            // (changes its binding/scope) or untrusted prior state invalidates
            // journal entries atomically.
            val fillsOrphanRuleProfile = oldProfile == null &&
                rules.any { it.profileId == profile.id }
            if (!current.ok || !rulesResult.ok || clearRecordsForProfile ||
                fillsOrphanRuleProfile ||
                (oldProfile != null && profileAccountChangedForJournal(oldProfile, profile))
            ) {
                bumpJournalGeneration(prefs)
            }
        }
    }

    /** One-shot acknowledgement of the DataStore reset warning. */
    suspend fun acknowledgeStoreReset() {
        dataStore.edit { prefs -> prefs.remove(STORE_RESET_KEY) }
    }

    /** Atomically updates servers, removing the ones in [idsToRemove]. */
    suspend fun updateProfiles(transform: (List<ServerProfile>) -> List<ServerProfile>) {
        dataStore.edit { prefs ->
            val current = StateCodec.decodeProfiles(prefs[Keys.profiles])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.profiles)] = prefs[Keys.profiles] ?: ""
            val oldProfiles = current.value
            val updatedProfiles = transform(oldProfiles)
            prefs[Keys.profiles] = StateCodec.encodeProfiles(updatedProfiles)
            val oldById = oldProfiles.associateBy { it.id }
            val newById = updatedProfiles.associateBy { it.id }
            val rulesResult = StateCodec.decodeRules(prefs[Keys.rules])
            val rules = rulesResult.value
            val affected = rules.filter { rule ->
                val old = oldById[rule.profileId]
                val new = newById[rule.profileId]
                old != null && (new == null || !sameProfileAccount(old, new))
            }.mapTo(mutableSetOf()) { it.id }
            val affectedListing = rules.filter { rule ->
                val old = oldById[rule.profileId]
                val new = newById[rule.profileId]
                old != null && (new == null || !SyncListingBinding.sameListingAccount(old, new))
            }.mapTo(mutableSetOf()) { it.id }
            clearHashCacheForRules(prefs, affected)
            // DAV-02 S3: profile deletion/account changes clear account-bound
            // listing state for affected rules atomically (path-case sensitive).
            if (!current.ok || !rulesResult.ok) {
                clearAllListingStates(prefs)
            } else {
                removeListingStatesForRules(prefs, affectedListing)
            }
            // XFER-07 S2: profile deletion/account/auth changes and adding a
            // profile that fills an existing orphan rule's profileId invalidate
            // journal entries atomically; unrelated additions/renames do not.
            if (!current.ok || !rulesResult.ok ||
                profilesJournalAffected(oldProfiles, updatedProfiles, rules)
            ) {
                bumpJournalGeneration(prefs)
            }
        }
    }

    // -- logs ----------------------------------------------------------------

    override suspend fun appendLog(entry: SyncLogEntry) {
        dataStore.edit { prefs ->
            val current = StateCodec.decodeLogs(prefs[Keys.logs])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.logs)] = prefs[Keys.logs] ?: ""
            val next = (current.value + entry).takeLast(MAX_LOGS)
            prefs[Keys.logs] = StateCodec.encodeLogs(next)
        }
    }

    suspend fun addLog(entry: SyncLogEntry) = appendLog(entry)

    /**
     * Appends a sanitized automation audit entry (AUTO-04/SEC-08) to the
     * ordinary bounded log list. Audit entries always have ruleId=null (so
     * RuleConditions/SyncPresentation ignore them) and share MAX_LOGS with
     * existing logs, preserving prior entries. Returns false instead of
     * throwing when storage is unavailable or corrupt; a corrupt raw logs
     * blob is backed up before replacement like every other log write.
     */
    suspend fun appendAutomationAudit(record: AuditRecord): Boolean = try {
        dataStore.edit { prefs ->
            val current = StateCodec.decodeLogs(prefs[Keys.logs])
            if (!current.ok) prefs[Keys.backupKeyOf(Keys.logs)] = prefs[Keys.logs] ?: ""
            val entry = AutomationSecurity.auditLogEntry(record)
            val next = (current.value + entry).takeLast(MAX_LOGS)
            prefs[Keys.logs] = StateCodec.encodeLogs(next)
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    suspend fun clearLogs() {
        saveLogs(emptyList())
    }

    suspend fun markLogSeen(logId: String) {
        dataStore.edit { it[Keys.lastSeenLog] = logId }
    }

    /** Stores copies of any corrupt raw JSON blobs so later saves cannot lose them. */
    suspend fun preserveCorruptBackups() {
        dataStore.edit { prefs ->
            listOf(
                Keys.profiles,
                Keys.rules,
                Keys.settings,
                Keys.synced,
                Keys.logs,
                Keys.transferDiagnostics,
                Keys.runMetrics,
                Keys.localHashCache,
                Keys.syncListingStates,
            ).forEach { key ->
                val old = prefs[key] ?: return@forEach
                val ok = when (key) {
                    Keys.profiles -> StateCodec.decodeProfiles(old).ok
                    Keys.rules -> StateCodec.decodeRules(old).ok
                    Keys.settings -> StateCodec.decodeSettings(old).ok
                    Keys.synced -> StateCodec.decodeSynced(old).ok
                    Keys.logs -> StateCodec.decodeLogs(old).ok
                    Keys.transferDiagnostics -> StateCodec.decodeTransferDiagnostics(old).ok
                    Keys.runMetrics -> StateCodec.decodeRunMetrics(old).ok
                    Keys.localHashCache -> StateCodec.decodeLocalHashCache(old).ok
                    Keys.syncListingStates -> StateCodec.decodeSyncListingStates(old).ok
                    else -> true
                }
                if (!ok && prefs[Keys.backupKeyOf(key)] == null) {
                    prefs[Keys.backupKeyOf(key)] = old
                }
            }
        }
    }

    /** Raw backup of a collection, if one was preserved. */
    suspend fun corruptBackup(name: String): String? {
        val key = when (name) {
            "servers" -> Keys.profiles
            "folder rules" -> Keys.rules
            "settings" -> Keys.settings
            "sync records" -> Keys.synced
            "logs" -> Keys.logs
            "transfer diagnostics" -> Keys.transferDiagnostics
            "sync history" -> Keys.runMetrics
            "local hash cache" -> Keys.localHashCache
            "sync listing states" -> Keys.syncListingStates
            else -> null
        } ?: return null
        return dataStore.data.first()[Keys.backupKeyOf(key)]
    }

    fun newLog(
        title: String,
        message: String,
        success: Boolean,
        outcome: String = if (success) LogOutcome.SUCCESS else LogOutcome.ERROR,
        ruleId: String? = null,
        conflicts: List<ConflictInfo> = emptyList(),
    ) = SyncLogEntry(
        id = UUID.randomUUID().toString(),
        timestampEpochMs = System.currentTimeMillis(),
        title = title,
        message = message,
        success = success,
        outcome = outcome,
        ruleId = ruleId,
        conflicts = conflicts,
    )

    companion object {
        const val MAX_LOGS = 200
    }
}
