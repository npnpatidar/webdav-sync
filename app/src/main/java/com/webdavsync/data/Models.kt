package com.webdavsync.data

import kotlinx.serialization.Serializable

enum class SyncMode { UPLOAD_ONLY, DOWNLOAD_ONLY, TWO_WAY }

enum class NetworkMode { WIFI_ONLY, ANY_NETWORK }

@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    /** Base URL incl. scheme, e.g. https://dav.example.com/remote.php/dav/files/me */
    val baseUrl: String,
    val username: String,
    /** Android-Keystore AES-GCM ciphertext (Base64, iv-prefixed). Never plain text. */
    val encryptedPassword: String = "",
)

@Serializable
data class FolderRule(
    val id: String,
    val profileId: String,
    val name: String,
    /** SAF tree URI string (persisted permission taken when picked). */
    val localTreeUri: String,
    /** Human readable label for the picked folder (its display name). */
    val localLabel: String,
    /** Remote directory below the profile base URL, e.g. "photos/2026". */
    val remotePath: String,
    val mode: SyncMode = SyncMode.TWO_WAY,
    /** Lowercase extensions without dot; empty = all types. Excludes win. */
    val includeExtensions: List<String> = emptyList(),
    val excludeExtensions: List<String> = emptyList(),
    val recursive: Boolean = true,
    /** 0 = never delete locally; N = delete local copy N days after a successful sync. */
    val deleteAfterDays: Int = 0,
    val encryptionEnabled: Boolean = false,
    /** Android-Keystore AES-GCM ciphertext of the rule passphrase; empty if disabled. */
    val encryptedPassphrase: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class AppSettings(
    /** 0 = manual only (insta-sync), else periodic interval in hours: 1, 4, 6, 12, 24. */
    val scheduleHours: Int = 0,
    val networkMode: NetworkMode = NetworkMode.WIFI_ONLY,
    val chargingOnly: Boolean = false,
    /** 0 = off; otherwise 1..100, deferred while below this unless charging. */
    val minBatteryPercent: Int = 0,
)

@Serializable
data class SyncedFileRecord(
    /** SAF document URI of the local file (for the expiry cleanup delete). */
    val localUri: String,
    val ruleId: String,
    /** Path relative to the rule's local folder, '/'-separated (logical name). */
    val relativePath: String,
    val syncedAtEpochMs: Long,
    /** "UPLOAD" or "DOWNLOAD". */
    val direction: String,
    /** Local file size at sync time; expiry deletes only if unchanged (edited files are kept). */
    val localSize: Long = 0L,
    /** Local last-modified at sync time; second fingerprint for expiry (0 = unknown). */
    val localModified: Long = 0L,
    /** Remote size at sync time; tombstones compare against this. */
    val remoteSize: Long = 0L,
    /**
     * True after the local copy was expired-deleted. The record is kept as a
     * tombstone so download modes do not immediately re-download the file
     * (which would reset the delete-after clock forever), unless the remote
     * size has since changed.
     */
    val tombstone: Boolean = false,
)

/** Log outcome values (kept as strings for forward-compatible serialization). */
object LogOutcome {
    const val SUCCESS = "SUCCESS"
    /** Run finished but kept conflicting files that need the user's attention. */
    const val CONFLICTS = "CONFLICTS"
    const val ERROR = "ERROR"
    /** Scheduled run postponed by the battery/charging gate. */
    const val DEFERRED = "DEFERRED"
}

@Serializable
data class SyncLogEntry(
    val id: String,
    val timestampEpochMs: Long,
    val title: String,
    val message: String,
    /** True only for a fully clean run (no errors and no conflicts). */
    val success: Boolean,
    /** One of [LogOutcome]; defaults from [success] for records saved by older versions. */
    val outcome: String = if (success) LogOutcome.SUCCESS else LogOutcome.ERROR,
    /** Rule this entry belongs to (null for app-level/background entries; absent in legacy logs). */
    val ruleId: String? = null,
)
