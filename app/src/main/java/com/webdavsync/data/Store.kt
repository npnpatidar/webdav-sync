package com.webdavsync.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

data class AppState(
    val profiles: List<ServerProfile> = emptyList(),
    val rules: List<FolderRule> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val syncedFiles: List<SyncedFileRecord> = emptyList(),
    val logs: List<SyncLogEntry> = emptyList(),
)

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "webdav_sync")

/**
 * Single-DataStore persistence: each collection is one JSON string.
 * Deliberately simple for v1 — collections are small (profiles, rules,
 * capped logs); synced-file records grow with file count, so the engine
 * rewrites them wholesale per run rather than per file.
 */
class Store(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val profiles = stringPreferencesKey("profiles_json")
        val rules = stringPreferencesKey("rules_json")
        val settings = stringPreferencesKey("settings_json")
        val synced = stringPreferencesKey("synced_json")
        val logs = stringPreferencesKey("logs_json")
    }

    suspend fun load(): AppState {
        val prefs = appContext.dataStore.data.first()
        fun <T> decode(key: Preferences.Key<String>, fallback: T, block: (String) -> T): T =
            prefs[key]?.let { runCatching { block(it) }.getOrDefault(fallback) } ?: fallback

        return AppState(
            profiles = decode(Keys.profiles, emptyList()) { json.decodeFromString<List<ServerProfile>>(it) },
            rules = decode(Keys.rules, emptyList()) { json.decodeFromString<List<FolderRule>>(it) },
            settings = decode(Keys.settings, AppSettings()) { json.decodeFromString<AppSettings>(it) },
            syncedFiles = decode(Keys.synced, emptyList()) { json.decodeFromString<List<SyncedFileRecord>>(it) },
            logs = decode(Keys.logs, emptyList()) { json.decodeFromString<List<SyncLogEntry>>(it) },
        )
    }

    suspend fun saveProfiles(profiles: List<ServerProfile>) = edit(Keys.profiles, json.encodeToString(profiles))
    suspend fun saveRules(rules: List<FolderRule>) = edit(Keys.rules, json.encodeToString(rules))
    suspend fun saveSettings(settings: AppSettings) = edit(Keys.settings, json.encodeToString(settings))
    suspend fun saveSyncedFiles(records: List<SyncedFileRecord>) = edit(Keys.synced, json.encodeToString(records))
    suspend fun saveLogs(logs: List<SyncLogEntry>) = edit(Keys.logs, json.encodeToString(logs.takeLast(MAX_LOGS)))

    suspend fun addLog(entry: SyncLogEntry) {
        val logs = load().logs + entry
        saveLogs(logs)
    }

    fun newLog(title: String, message: String, success: Boolean) = SyncLogEntry(
        id = UUID.randomUUID().toString(),
        timestampEpochMs = System.currentTimeMillis(),
        title = title,
        message = message,
        success = success,
    )

    private suspend fun edit(key: Preferences.Key<String>, value: String) {
        appContext.dataStore.edit { it[key] = value }
    }

    companion object {
        const val MAX_LOGS = 200
    }
}
