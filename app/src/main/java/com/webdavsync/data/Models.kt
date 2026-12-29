package com.webdavsync.data

import kotlinx.serialization.Serializable

enum class SyncMode { UPLOAD_ONLY, DOWNLOAD_ONLY, TWO_WAY }

enum class NetworkMode { WIFI_ONLY, ANY_NETWORK }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class WebDavAuth { BASIC, DIGEST }

@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    /** Base URL incl. scheme, e.g. https://dav.example.com/remote.php/dav/files/me */
    val baseUrl: String,
    val username: String,
    /** Android-Keystore AES-GCM ciphertext (Base64, iv-prefixed). Never plain text. */
    val encryptedPassword: String = "",
    /** HTTP auth scheme: Basic (default) or Digest (RFC 7616/2617). */
    val auth: WebDavAuth = WebDavAuth.BASIC,
    /** Optional SHA-256 hex fingerprint of a pinned (e.g. self-signed) server certificate. */
    val pinnedCertSha256: String = "",
    /** TCP/TLS connect timeout in seconds (1..600; out-of-range values are clamped by the client). */
    val connectTimeoutSeconds: Int = 15,
    /** Response read timeout in seconds (1..600; clamped by the client). */
    val readTimeoutSeconds: Int = 120,
    /** Request body write timeout in seconds (1..600; clamped by the client). */
    val writeTimeoutSeconds: Int = 120,
    /**
     * Maximum total attempts for retried idempotent requests, including the
     * first attempt (1 = single attempt/no retry; 2..10; out-of-range values
     * are clamped by the client). Default 2 matches the old two-attempt
     * behavior.
     */
    val maxRequestAttempts: Int = 2,
    /**
     * Send `Expect: 100-continue` on PUT requests. A 417 Expectation Failed
     * is retried once without `Expect`; if a server silently ignores
     * `Expect`, OkHttp may wait up to the read timeout for `100 Continue`
     * (documented limitation; default is off).
     */
    val expectContinue: Boolean = false,
    /** Allow HTTP/2 negotiation (false forces HTTP/1.1). */
    val http2Enabled: Boolean = true,
    /** Reject plain http:// Base URLs; only https:// is allowed. */
    val requireHttps: Boolean = false,
    /**
     * Optional user-imported CA certificate chain in PEM format (public
     * material). Adds the custom CA(s) to the trust store for this profile.
     * When a leaf pin is also set, the pin takes precedence for trust.
     */
    val customCaPem: String? = null,
    /**
     * Android-Keystore AES-GCM ciphertext (Base64) of a PKCS#12/.pfx client
     * certificate file (the file bytes Base64-encoded). Context
     * `profile:<id>:client-p12`. Never plain text.
     */
    val encryptedClientP12: String? = null,
    /**
     * Android-Keystore AES-GCM ciphertext (Base64) of the PKCS#12 password.
     * Context `profile:<id>:client-cert-password`. Never plain text.
     */
    val encryptedClientCertPassword: String? = null,
    /** Proxy protocol: "HTTP" or "SOCKS"; null/blank = direct connection. */
    val proxyType: String? = null,
    /** Proxy host name or IP address (required when [proxyType] is set). */
    val proxyHost: String? = null,
    /** Proxy port (1..65535, required when [proxyType] is set). */
    val proxyPort: Int? = null,
    /** Optional HTTP proxy username (Basic proxy auth on 407). */
    val proxyUsername: String? = null,
    /** Android-Keystore AES-GCM ciphertext of the proxy password. Context `profile:<id>:proxy-password`. */
    val encryptedProxyPassword: String? = null,
    /** Last successful capability/health probe report for this profile. */
    val lastCapabilities: com.webdavsync.sync.ServerCapabilities? = null,
    /** Epoch millis when [lastCapabilities] was captured. */
    val lastCapabilitiesAtEpochMs: Long? = null,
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
    /** Days to keep trashed files before cleanup; 0 = keep trash forever. */
    val trashRetentionDays: Int = 30,
    val encryptionEnabled: Boolean = false,
    /** Encrypt base file names on the server (content encryption must be on too). */
    val encryptFilenames: Boolean = false,
    /**
     * Encrypt uploads in the length-padded WDS4 format when the local file size
     * is known (content encryption must be on too). Padded files of unknown
     * local size fall back to the unpadded WDS3 format.
     */
    val padEncryptedSizes: Boolean = false,
    /**
     * Encode remote subfolder names below the plaintext [remotePath] root as
     * `wdsd1-` tokens (content encryption must be on too). The rule's remote
     * root folder itself stays visible.
     */
    val encryptFolderNames: Boolean = false,
    /** Opt-in: propagate one-sided edits when the other side is unchanged since last sync. */
    val propagateEdits: Boolean = false,
    /**
     * Opt-in: hash local files each sync to detect same-size/same-mtime
     * local edits. Requires [propagateEdits] (planner comparison only runs
     * there; the engine skips hashing when propagateEdits is off) and only
     * hashes extension-visible local files. Detection-only: toggling does not
     * invalidate synced records.
     */
    val verifyContents: Boolean = false,
    /** Opt-in: propagate deletions/renames of unchanged files. */
    val propagateDeletions: Boolean = false,
    /**
     * Compatibility opt-in for weak/no-ETag servers (detection/compat only;
     * not part of [com.webdavsync.sync.RuleIdentity], so toggling it keeps
     * synced records). Default false fails closed when a remote mutation
     * cannot be confirmed before a trash-backed MOVE/PUT or replace download.
     * When true, unconfirmable pre-mutation checks proceed through the
     * existing trash-backed path with a log note, and replace downloads skip
     * the strict GET response ETag requirement when the listing ETag is
     * weak/missing/unusable. Strong ETags still use If-Match/If-Range and
     * cross-run resume still requires a strong ETag even in this mode.
     */
    val allowWeakServerEtags: Boolean = false,
    /** Opt-in: on a two-sided conflict keep both versions as conflict copies. */
    val keepBothConflictCopies: Boolean = false,
    /** Sync dot-prefixed files/folders instead of skipping them. */
    val includeHidden: Boolean = false,
    /** When true, use the per-folder schedule/connection/notification fields below. */
    val perFolderConditions: Boolean = false,
    /** 0 = manual only (for a per-folder schedule override), else 1/4/6/12/24 hours. */
    val scheduleHours: Int = 0,
    /** Per-folder network mode (used when [perFolderConditions] is true). */
    val networkMode: NetworkMode = NetworkMode.WIFI_ONLY,
    /** Optional allowed Wi-Fi SSIDs for this folder; empty = any. */
    val allowedWifiNames: List<String> = emptyList(),
    /** Allow this folder to sync while roaming on mobile data. */
    val syncOnRoaming: Boolean = false,
    /** Per-folder charging requirement. */
    val chargingOnly: Boolean = false,
    /** Per-folder minimum battery % (0 = off). */
    val minBatteryPercent: Int = 0,
    /** Per-folder notification preferences. */
    val notifySuccess: Boolean = true,
    val notifyChanges: Boolean = true,
    val notifyErrors: Boolean = true,
    /** Android-Keystore AES-GCM ciphertext of the rule passphrase; empty if disabled. */
    val encryptedPassphrase: String = "",
    val enabled: Boolean = true,
    /**
     * Advanced filter (RULE-01/RULE-04): glob patterns matched against the
     * logical path relative to the rule root (`/` separators, no leading
     * slash). Empty include list = all paths. Patterns without `/` match the
     * basename at any depth (`*.tmp` matches `a/b.tmp`); patterns with `/`
     * match the full relative path (`docs/` + `**`). `*` and `?` do not cross `/`,
     * `**` does (and `**` followed by `/` also matches zero directories). Include list is OR;
     * excludes always win. Combined with [includeExtensions]/[excludeExtensions]
     * as AND across categories.
     */
    val includePatterns: List<String> = emptyList(),
    /** Glob patterns excluded from sync (any match excludes; wins over includes). */
    val excludePatterns: List<String> = emptyList(),
    /**
     * Optional Java regular expression matched against the full logical
     * relative path (whole-path `matches()` semantics, case-sensitive).
     * Null/absent = no regex include. Invalid/blank or > 256 characters is
     * rejected by validation (engine fails the rule safely before syncing).
     */
    val includeRegex: String? = null,
    /** Optional Java regex whose full-path match excludes a path (wins over includes). */
    val excludeRegex: String? = null,
    /** Inclusive minimum file size in bytes; null = no minimum. Unknown sizes fail active bounds. */
    val minFileSizeBytes: Long? = null,
    /** Inclusive maximum file size in bytes; null = no maximum. Unknown sizes fail active bounds. */
    val maxFileSizeBytes: Long? = null,
    /**
     * Inclusive lower bound for last-modified time (epoch ms). Unknown (<= 0)
     * mtimes fail active date bounds. For encrypted rules metadata is checked
     * per side on each side's own metadata (remote size is on-wire ciphertext).
     */
    val modifiedAfterEpochMs: Long? = null,
    /** Inclusive upper bound for last-modified time (epoch ms); unknown mtimes fail active bounds. */
    val modifiedBeforeEpochMs: Long? = null,
)

@Serializable
data class AppSettings(
    /** 0 = manual only (insta-sync), else periodic interval in hours: 1, 4, 6, 12, 24. */
    val scheduleHours: Int = 0,
    val networkMode: NetworkMode = NetworkMode.WIFI_ONLY,
    val chargingOnly: Boolean = false,
    /** 0 = off; otherwise 1..100, deferred while below this unless charging. */
    val minBatteryPercent: Int = 0,
    /** App appearance preference. */
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
)

@Serializable
data class SyncedFileRecord(
    /** SAF document URI of the local file (for the expiry cleanup delete). */
    val localUri: String,
    val ruleId: String,
    /** Path relative to the rule's local folder, '/'-separated (logical name). */
    val relativePath: String,
    val syncedAtEpochMs: Long,
    /** "UPLOAD", "DOWNLOAD" or "BASELINE" (already matching remote/local pair). */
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
    /** Remote last-modified baseline captured at sync time (0 = unknown). */
    val remoteModified: Long = 0L,
    /** Strong/weak ETag returned by the server at sync time (null = unknown). */
    val remoteEtag: String? = null,
    /**
     * SHA-256 hex of the local plaintext content captured at sync time (null =
     * legacy record not yet hashed / hash unavailable). Used to detect
     * same-size/same-mtime local edits before destructive replacements.
     */
    val localHash: String? = null,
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
data class ConflictInfo(
    val relativePath: String,
    /** Local file size in bytes, -1 when the provider did not report one. */
    val localSize: Long = -1L,
    /** Remote on-wire size in bytes, -1 when unknown. */
    val remoteSize: Long = -1L,
)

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
    /** Details of files kept on both sides (empty for legacy logs / non-conflict runs). */
    val conflicts: List<ConflictInfo> = emptyList(),
)
