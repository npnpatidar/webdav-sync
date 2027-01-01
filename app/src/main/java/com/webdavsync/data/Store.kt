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
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.SyncMetrics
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
    suspend fun updateSynced(transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>): List<SyncedFileRecord>

    /**
     * Atomically checks the freshest persisted rule before mutating synced
     * records. Returns false (and writes nothing) when the rule no longer
     * exists or [ruleMatches] is false.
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

    private object Keys {
        val profiles = stringPreferencesKey("profiles_json")
        val rules = stringPreferencesKey("rules_json")
        val settings = stringPreferencesKey("settings_json")
        val synced = stringPreferencesKey("synced_json")
        val logs = stringPreferencesKey("logs_json")
        val transferDiagnostics = stringPreferencesKey("transfer_diagnostics_json")
        val runMetrics = stringPreferencesKey("run_metrics_json")
        val localHashCache = stringPreferencesKey("local_hash_cache_json")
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
        val corrupt = buildList {
            if (!profiles.ok) add("servers")
            if (!rules.ok) add("folder rules")
            if (!settings.ok) add("settings")
            if (!synced.ok) add("sync records")
            if (!logs.ok) add("logs")
            if (!diagnostics.ok) add("transfer diagnostics")
            if (!runMetrics.ok) add("sync history")
            if (!hashCache.ok) add("local hash cache")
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
            lastSeenLogId = prefs[Keys.lastSeenLog],
            corruptKeys = corrupt,
            storeReset = prefs[Keys.storeReset] == "1",
        )
    }

    // -- collection saves (with corruption backup) ---------------------------

    suspend fun saveProfiles(profiles: List<ServerProfile>) =
        editCollection(Keys.profiles, { StateCodec.decodeProfiles(it).ok }, StateCodec.encodeProfiles(profiles))

    suspend fun saveRules(rules: List<FolderRule>) =
        editCollection(Keys.rules, { StateCodec.decodeRules(it).ok }, StateCodec.encodeRules(rules))

    suspend fun saveSettings(settings: AppSettings) =
        editCollection(Keys.settings, { StateCodec.decodeSettings(it).ok }, StateCodec.encodeSettings(settings))

    suspend fun saveLogs(logs: List<SyncLogEntry>) =
        editCollection(
            Keys.logs, { StateCodec.decodeLogs(it).ok },
            StateCodec.encodeLogs(logs.takeLast(MAX_LOGS)),
        )

    suspend fun saveSyncedFiles(records: List<SyncedFileRecord>) =
        editCollection(Keys.synced, { StateCodec.decodeSynced(it).ok }, StateCodec.encodeSynced(records))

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

    private fun sameProfileAccount(a: ServerProfile, b: ServerProfile): Boolean =
        a.baseUrl.trim().trimEnd('/').lowercase(java.util.Locale.ROOT) ==
            b.baseUrl.trim().trimEnd('/').lowercase(java.util.Locale.ROOT) &&
            a.username.trim() == b.username.trim()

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

    // -- atomic cross-collection operations ---------------------------------

    /**
     * Atomically read-modify-writes the synced-file records (used by the
     * engine). Returns the resulting list.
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
        }
    }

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
            val updated = if (current.value.any { it.id == profile.id }) {
                current.value.map { if (it.id == profile.id) profile else it }
            } else {
                current.value + profile
            }
            prefs[Keys.profiles] = StateCodec.encodeProfiles(updated)
            val rules = StateCodec.decodeRules(prefs[Keys.rules]).value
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
            val rules = StateCodec.decodeRules(prefs[Keys.rules]).value
            val affected = rules.filter { rule ->
                val old = oldById[rule.profileId]
                val new = newById[rule.profileId]
                old != null && (new == null || !sameProfileAccount(old, new))
            }.mapTo(mutableSetOf()) { it.id }
            clearHashCacheForRules(prefs, affected)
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
