package com.webdavsync.data

import kotlinx.serialization.Serializable

enum class SyncMode { UPLOAD_ONLY, DOWNLOAD_ONLY, TWO_WAY }

enum class NetworkMode { WIFI_ONLY, ANY_NETWORK }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class WebDavAuth { BASIC, DIGEST }

/**
 * Device media collection used as a rule's local source through MediaStore
 * (AUTO-09). Rules normally use a SAF tree URI; a MediaStore rule stores the
 * matching sentinel [treeUri] in [FolderRule.localTreeUri] and the source here.
 */
@Serializable
enum class MediaStoreSource {
    IMAGES,
    VIDEOS,
    IMAGES_AND_VIDEOS;

    /** Stable sentinel tree URI stored in FolderRule.localTreeUri. */
    val treeUri: String
        get() = when (this) {
            IMAGES -> "mediastore://images"
            VIDEOS -> "mediastore://videos"
            IMAGES_AND_VIDEOS -> "mediastore://images-videos"
        }

    /** User-facing source summary used instead of a SAF folder name. */
    val displayLabel: String
        get() = when (this) {
            IMAGES -> "Camera roll (photos)"
            VIDEOS -> "Camera roll (videos)"
            IMAGES_AND_VIDEOS -> "Camera roll (photos & videos)"
        }

    /** True when this source includes image items. */
    val includesImages: Boolean get() = this != VIDEOS

    /** True when this source includes video items. */
    val includesVideos: Boolean get() = this != IMAGES

    companion object {
        /** Parses a MediaStore sentinel tree URI in either canonical or legacy case/spacing. */
        fun fromTreeUri(uri: String): MediaStoreSource? {
            val normalized = uri.trim().trimEnd('/').lowercase(java.util.Locale.ROOT)
            if (!normalized.startsWith("mediastore://")) return null
            return entries.firstOrNull { it.treeUri == normalized }
        }
    }
}

/**
 * One same-day local-time-of-day window. Minutes are counted from local
 * midnight in the runtime timezone; the range is half-open [start, end):
 * start is inclusive and end is exclusive (1440 = midnight at the end of
 * the day). Overnight ranges must be split into two windows.
 */
@Serializable
data class TimeWindow(
    /** Inclusive start minute-of-day, 0..1439. */
    val startMinute: Int = 0,
    /** Exclusive end minute-of-day, 1..1440. */
    val endMinute: Int = 1440,
)

/**
 * Flexible schedule (AUTO-02). Every absent component is unconstrained:
 * empty [weekdays] means every day, empty [windows] means all day, and no
 * [cron]/[intervalMinutes] means "any time the calendar/windows allow".
 * A non-null ScheduleSpec governs its scope instead of legacy scheduleHours
 * (per-folder rule when perFolderConditions is true, otherwise global
 * settings). All wall-clock fields are interpreted in the device's current
 * local timezone; DST gaps are skipped and ambiguous fall-back times fire
 * once at the earlier offset (see ScheduleEvaluator).
 */
@Serializable
data class ScheduleSpec(
    /** Minimum minutes between actual runs, 15..10080; null = no minimum. */
    val intervalMinutes: Int? = null,
    /** ISO day-of-week, 1=Mon..7=Sun; empty = every day. */
    val weekdays: Set<Int> = emptySet(),
    /** Local time-of-day windows; empty = all day. A time must fall in at least one. */
    val windows: List<TimeWindow> = emptyList(),
    /**
     * Optional 5-field cron expression: `minute hour day-of-month month day-of-week`
     * (`*`, lists, ranges, steps; numeric only; DOW 0/7 = Sunday, 1 = Monday).
     * Day-of-month/day-of-week follow Vixie cron star-flag semantics: a field
     * has the star flag when its raw text starts with `*` (so both `*` and
     * `star/2`). If neither field has the star flag (both explicit) a date matches
     * when either matches (OR); if either has the star flag both must match
     * (AND, e.g. `0 9 star/2 * 1` = odd day-of-month AND Monday). The cron fields
     * are additional local-time constraints combined with [weekdays] and
     * [windows]; cron matching is at minute precision.
     */
    val cron: String? = null,
    /** Skip a scheduled run when the last actual run was within N minutes, 1..10080; null = off. */
    val skipIfRecentMinutes: Int? = null,
)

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
    /**
     * DAV-13 explicit profile preset field: allow rules using this profile to
     * proceed with weak/missing/unusable server ETags (trash-backed fallbacks,
     * fail-closed otherwise). Default false preserves per-rule behavior; this
     * is never enabled automatically. Rules with their own
     * [FolderRule.allowWeakServerEtags] enabled remain enabled.
     */
    val allowWeakServerEtags: Boolean = false,
    /**
     * DAV-13 explicit profile preset field: skip Depth-0 per-file stat probes.
     * Post-upload records have no ETag/mtime baseline until the next listing
     * refreshes them, so a same-size remote edit made between an upload and
     * that next listing may go undetected; replace/delete pre-mutation checks
     * fail closed unless weak ETag compatibility is also enabled. Default
     * false preserves standard behavior.
     */
    val disableDepth0Stat: Boolean = false,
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
    /**
     * Flexible per-folder schedule (AUTO-02). Used only when [perFolderConditions]
     * is true; when non-null it governs this rule's schedule instead of
     * [scheduleHours]. Null preserves the legacy [scheduleHours] semantics.
     * When [perFolderConditions] is false the global settings schedule
     * (`settings.scheduleSpec` if set, else `settings.scheduleHours`) applies.
     */
    val scheduleSpec: ScheduleSpec? = null,
    /**
     * Scheduling priority, -10..10 (default 0; validated by
     * ScheduleEvaluator.validatePriority; engine/worker ordering clamps corrupt
     * out-of-range values deterministically). Eligible rules run in descending
     * priority, ties preserving the stored rule order. Scheduling-only field:
     * it does not affect rule identity or synced records.
     */
    val priority: Int = 0,
    /** Allow Ethernet under WIFI_ONLY (treated like unmetered); used when perFolderConditions. */
    val allowEthernet: Boolean = true,
    /** Allow USB transport under WIFI_ONLY (API 31+); used when perFolderConditions. */
    val allowUsb: Boolean = true,
    /** Allow scheduled runs while a VPN transport is active (false = defer). */
    val allowVpn: Boolean = true,
    /** Defer scheduled runs while the system battery saver is enabled. */
    val pauseInPowerSave: Boolean = false,
    /** Defer scheduled runs while thermal status >= RuleConditions.THERMAL_MODERATE. */
    val pauseOnThermalStress: Boolean = false,
    /** Minimum downstream link speed in kbps (0 = off; unknown speed does not defer). */
    val minNetworkSpeedKbps: Int = 0,
    /**
     * SYNC-11 opt-out: allow this rule's mass deletions/deletions on an empty
     * side to run without the safety brake (an explicit log note is written).
     * Never bypasses path/root safety. Not part of RuleIdentity, so toggling
     * it keeps synced records.
     */
    val allowMassDeletes: Boolean = false,
    /** Per-rule override for [AppSettings.massDeleteMaxPercent] (1..100); null = global. */
    val massDeleteMaxPercent: Int? = null,
    /** Per-rule override for [AppSettings.massDeleteMaxCount] (1..10000); null = global. */
    val massDeleteMaxCount: Int? = null,
    /**
     * AUTO-09 optional MediaStore local source. Null means a normal SAF folder
     * rule (the default and legacy behavior). When set, [localTreeUri] must be
     * the matching [MediaStoreSource.treeUri] sentinel. Changing this source
     * changes the local tree identity and clears synced records on save.
     */
    val mediaStoreSource: MediaStoreSource? = null,
    /**
     * AUTO-09 content-hash dedupe for MediaStore rules. When true (default)
     * each selected local media item is hashed before planning (reusing an
     * existing record's localHash when path+size+mtime still match) and
     * identical content is uploaded once, keeping the lexicographically
     * smallest path. Dedupe-skipped duplicates remain in local presence maps
     * but all planned actions for them are suppressed (both sides and records
     * stay untouched; not recorded/tombstoned/expired). First run/read-cost is
     * one stream per changed/unknown media item; unchanged recorded items are
     * not re-read. Has no effect for SAF rules; not part of
     * [com.webdavsync.sync.RuleIdentity].
     */
    val mediaStoreDedupeByHash: Boolean = true,
    /**
     * XFER-04 optional per-rule bandwidth overrides in KiB/s (1024 bytes/s).
     * Null inherits the matching app-wide profile field; an explicit 0 means
     * unlimited for this rule. Valid values are 0..[com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS].
     * Non-matching profile fields are ignored for a given network:
     * unmetered/Wi-Fi uses [uploadLimitKiBps]/[downloadLimitKiBps], metered/
     * mobile uses [meteredUploadLimitKiBps]/[meteredDownloadLimitKiBps].
     * Bandwidth limits are not part of RuleIdentity, so changing them never
     * clears synced records.
     */
    val uploadLimitKiBps: Int? = null,
    val downloadLimitKiBps: Int? = null,
    val meteredUploadLimitKiBps: Int? = null,
    val meteredDownloadLimitKiBps: Int? = null,
    /**
     * DAV-02 S5 opt-in per-rule RFC 6578 `REPORT sync-collection` incremental
     * listings. Default false preserves the existing full recursive PROPFIND
     * listing path (no REPORT or sync-token requests). When true and the
     * server profile last advertised `sync-collection` (or is unknown), the
     * engine seeds a token-first full-listing baseline and then uses bounded
     * incremental REPORT + snapshot merges for later runs, falling back to
     * full PROPFIND for any protocol/state/removal anomaly. Only the remote
     * listing transport changes: planning, safety brakes, deletion
     * propagation, tombstones, records and all other behavior are identical
     * (REPORT removal markers never synthesize remote deletes).
     *
     * Toggling this opt-in is not part of [com.webdavsync.sync.RuleIdentity],
     * so synced records/baselines are kept; the device-local listing state is
     * cleared on any toggle (Store save hooks) so re-enabling starts with a
     * fresh token-first baseline. The persisted listing state/tokens are
     * device-local and never exported in configuration archives. DAV-02 S6
     * exposes a per-rule experimental toggle (default off) in the rule form;
     * toggling it clears the listing state via Store save hooks while keeping
     * synced records/baselines.
     */
    val useSyncCollection: Boolean = false,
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
    /** Global flexible schedule; when non-null it governs global-scope rules instead of scheduleHours. */
    val scheduleSpec: ScheduleSpec? = null,
    /** Global condition fields (used for rules with perFolderConditions = false). */
    val allowEthernet: Boolean = true,
    val allowUsb: Boolean = true,
    val allowVpn: Boolean = true,
    val pauseInPowerSave: Boolean = false,
    val pauseOnThermalStress: Boolean = false,
    val minNetworkSpeedKbps: Int = 0,
    /**
     * SEC-01 app lock. The device screen credential (PIN, pattern, password or
     * biometric) is used via Android's system confirmation prompt; this app
     * never stores an in-app PIN. Invalid persisted combinations (for example
     * an enabled lock with a timeout outside [com.webdavsync.sync.AppLockPolicy.ALLOWED_TIMEOUT_SECONDS])
     * fail closed locked in the pure policy.
     */
    val appLockEnabled: Boolean = false,
    val appLockTimeoutSeconds: Int = 60,
    val appLockOnScreenOff: Boolean = false,
    /**
     * SEC-04 displayed-log redaction level. Stored as a String rather than a
     * serialized enum so an unknown/corrupt persisted value can never prevent
     * AppSettings decoding; [com.webdavsync.ui.SecurityUi.parseRedactionLevel]
     * maps it safely (blank/missing = NONE for legacy settings, unknown =
     * PATHS as a privacy fail-closed fallback). StateCodec normalizes unknown
     * values to PATHS on decode.
     */
    val logRedactionLevel: String = "NONE",
    /**
     * SEC-04 notification privacy. When true, ongoing and result notifications
     * omit rule names, relative paths and any error text; only generic status
     * and counts are shown. Stored as a boolean; corrupt persisted values fail
     * closed to true on decode (see StateCodec).
     */
    val hideNotificationContent: Boolean = false,
    /**
     * AUTO-04 automation plugin opt-in (Locale/Tasker/MacroDroid FIRE_SETTING).
     * Disabled by default; corrupt persisted values fail closed to false on
     * decode. When enabled, configured plugin actions may be fired by installed
     * apps (no caller authentication protocol) and are audited.
     */
    val automationPluginsEnabled: Boolean = false,
    /**
     * SYNC-11 mass-delete/mass-change safety brake: maximum percentage of
     * known items a single rule run may delete/trash/replace (1..100,
     * default 25). Only evaluated once the planned destructive count reaches
     * [massDeleteMinCountForPercent] so tiny libraries are not blocked by the
     * percentage floor; the absolute [massDeleteMaxCount] still applies.
     * Opt-in trash-retention sweeps (bounded configured retention) and explicit
     * per-path conflict resolution are not counted toward this brake.
     */
    val massDeleteMaxPercent: Int = 25,
    /** Maximum destructive operations (deletes/trash moves/replacements/expiry) per rule run (1..10000, default 50). */
    val massDeleteMaxCount: Int = 50,
    /** Minimum destructive operations before the percentage brake applies (1..10000, default 5). */
    val massDeleteMinCountForPercent: Int = 5,
    /**
     * XFER-04 app-wide bandwidth limits in KiB/s (1024 bytes/s), applied to file
     * body transfers (PUT uploads / GET downloads) only — never to control
     * requests (PROPFIND/HEAD/MKCOL/DELETE/COPY/MOVE/OPTIONS). 0 = unlimited.
     * Unmetered/Wi-Fi profiles use [uploadLimitKiBps]/[downloadLimitKiBps];
     * metered/mobile profiles use [meteredUploadLimitKiBps]/
     * [meteredDownloadLimitKiBps]. Valid values are 0..[com.webdavsync.sync.Bandwidth.MAX_LIMIT_KIBPS].
     * Quota/checksum/progress streams are unaffected apart from pacing, and
     * existing rule schedules naturally decide when sync runs (there is no
     * separate bandwidth schedule/window).
     */
    val uploadLimitKiBps: Int = 0,
    val downloadLimitKiBps: Int = 0,
    val meteredUploadLimitKiBps: Int = 0,
    val meteredDownloadLimitKiBps: Int = 0,
    /**
     * SYNC-01/ARCH-04 opt-in local hash cache. When true the engine reuses
     * SHA-256 local plaintext hashes cached by device-local rule scope +
     * relative path when the local file's size and mtime still match exactly
     * (see [com.webdavsync.sync.LocalHashCache]). Default false preserves the
     * existing fresh-read hashing behavior. The cache is derived, bounded,
     * device-local state: it is never exported in configuration archives and
     * is cleared by configuration import and affected rule/profile changes.
     * It is a metadata heuristic: a file replaced with identical size and mtime
     * can reuse a stale hash (same trust model as existing size/mtime
     * baselines); post-download verification and destructive pre-mutation
     * guards still read the file freshly.
     *
     * Archive note: this setting is emitted with the existing config archive
     * schema version (1), like other settings; older strict readers that
     * reject unknown fields cannot read archives exported by newer versions
     * (old archives without the field remain readable with default false).
     */
    val localHashCacheEnabled: Boolean = false,
    /**
     * SYNC-02 opt-in remote content verification. Default false preserves all
     * existing behavior and never adds network reads. When true the engine
     * proves remote bytes match local/recorded content before:
     * - creating a BASELINE record for an unrecorded both-sides pair;
     * - promoting a resumed download (post-resume verification);
     * - accepting an ambiguous PUT recovery;
     * - destructive operations (remote delete/replace propagation, local
     *   delete propagation, replace-download local overwrite and expiry local
     *   deletion).
     * Server checksums may avoid a body download only for plain content with
     * a listing checksum (DAV-09 property) and a comparable local digest
     * (SHA-256 directly, or MD5/SHA-512 hashed freshly from the local file); a
     * response `Digest` header arrives only with a GET and is verified over
     * the streamed bytes instead of avoiding the download. Otherwise bounded
     * streaming GET hashing is used without temp files. Encrypted
     * rules always stream and decrypt (also verifying offered wire checksums
     * over ciphertext when present), and plain destructive guards with only
     * MD5/SHA-512 server checksums may stream because no fresh local digest is
     * available for the recorded baseline. A mismatch or failed/unavailable
     * verification never silently baselines, promotes, deletes or overwrites:
     * the affected path is protected and surfaced as a conflict/error.
     * Baseline verification mismatches are unresolved protected conflicts
     * resolved via explicit conflict resolution; they do not create keep-both
     * conflict copies or enter the CONFLICT transfer phase. Explicit
     * user-directed conflict resolution and trash-retention sweeps
     * intentionally bypass remote content verification; keep-both conflict
     * copies are new files and only use verification for ambiguous PUT
     * recovery. Local hashes used as proof are always read freshly (the local
     * hash cache is not trusted for verification).
     *
     * Stored baseline hashes are canonical lowercase SHA-256. With verification
     * enabled, comparisons use constant-time case-insensitive hex comparison
     * (tolerating legacy uppercase records); with verification disabled,
     * expiry preserves the historical exact-string comparison. Verification
     * GETs use the configured bandwidth limiter, do not advance file progress
     * or transfer diagnostics/metrics, and have no separate engine
     * retry/backoff loop beyond the shared client's normal GET transport.
     * Pause/cancel is observed at file boundaries: an in-progress verification
     * GET/hash/decrypt completes before stopping (hard cancellation remains
     * cooperative per read). Global app setting only (no per-rule override).
     * Not part of RuleIdentity, so toggling keeps synced records.
     *
     * Archive note: emitted with the existing config archive schema version
     * (1) like other settings; old archives without this field decode with
     * default false, and corrupt persisted values in StateCodec fail closed to
     * false while preserving other settings.
     */
    val verifyRemoteContent: Boolean = false,
)

/**
 * SYNC-01/ARCH-04 device-local cached local-file SHA-256 entry. Keyed by
 * ([ruleId], [relativePath]); [scope] binds the entry to the rule identity,
 * profile account, local tree and encryption/identity settings so edits,
 * account/tree changes and cross-rule reuse never match. [fileSize] must be
 * non-negative and [lastModifiedMs] strictly positive (unknown metadata is
 * never cached/reused). [updatedAtEpochMs] is used only for deterministic
 * bounded eviction. Never contains plaintext secrets or remote data.
 */
@Serializable
data class LocalHashCacheEntry(
    val ruleId: String,
    val relativePath: String,
    val scope: String,
    val fileSize: Long,
    val lastModifiedMs: Long,
    /** Lowercase 64-character SHA-256 hex digest of local plaintext bytes. */
    val hash: String,
    /** Hash algorithm/version identifier ("sha256-v1"). */
    val algorithm: String = "sha256-v1",
    val updatedAtEpochMs: Long = 0L,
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
    /**
     * DAV-09 persistent integrity-failure marker. True when an upload/checksum
     * verification failed after the server may have stored a mismatched
     * remote object for this path. Such a path is never baselined or treated as
     * synced on later runs: both-sides presence is reported as a conflict so
     * the user can resolve it explicitly (KEEP_LOCAL trashes the corrupt
     * remote and re-uploads on the next run; KEEP_REMOTE trashes the local
     * copy and re-downloads with checksum verification). A successful
     * verified upload/download creates a fresh record with this false. Legacy
     * records without the field default false.
     */
    val integrityMismatch: Boolean = false,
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

/**
 * XFER-09 local-only per-transfer diagnostic record (structured, bounded,
 * never leaves the device except through the sanitized debug bundle).
 *
 * Only logical/relative paths and stable enum-like names are stored; raw
 * server response bodies, URLs, credentials and exception prose are never
 * persisted. Normalization at the persistence/state boundary caps
 * [relativePath] to 512 chars, [ruleId] to 128 chars, strips ASCII control
 * characters, truncates safely with an `…[truncated]` marker and maps unknown
 * [direction]/[outcome]/[errorClass] values onto `UNKNOWN` constants.
 * Display/export redaction is applied at read time with the user's
 * [AppSettings.logRedactionLevel] (paths hidden at PATHS/STRICT, rule ids
 * hidden at STRICT). [localBytes]/[wireBytes] are -1 when honestly unknown
 * (encrypted downloads never report plaintext size as wire bytes).
 * [direction] is UPLOAD/DOWNLOAD/DELETE/CONFLICT/UNKNOWN; [outcome] is
 * SUCCESS/FAILURE/CONFLICT/UNKNOWN; [errorClass] is a stable
 * [com.webdavsync.sync.TransferErrorClass] name or UNKNOWN (null on
 * success/conflict without error).
 */
@Serializable
data class TransferDiagnosticEntry(
    val timestampEpochMs: Long,
    val ruleId: String? = null,
    /** Logical path relative to the rule root (never a local URI or server URL). */
    val relativePath: String = "",
    val direction: String = "UPLOAD",
    /** Known local/plaintext bytes, or -1 when unknown. */
    val localBytes: Long = -1L,
    /** Known on-wire bytes (ciphertext for encrypted rules), or -1 when unknown. */
    val wireBytes: Long = -1L,
    val durationMs: Long = 0L,
    val attempts: Int = 1,
    val retries: Int = 0,
    val outcome: String = "SUCCESS",
    val errorClass: String? = null,
    val statusCode: Int? = null,
    val checksumVerified: Boolean = false,
    val quotaBlocked: Boolean = false,
    val resumeUsed: Boolean = false,
    val ambiguousUpload: Boolean = false,
    val ambiguousRecovery: Boolean = false,
    val encrypted: Boolean = false,
)

/**
 * ARCH-08 local-only bounded sync run/history metric entry (one per rule run
 * or app-level paused/cancelled/deferred stop). Stored locally; excluded from
 * configuration archives like logs; included (sanitized/redacted) in the debug
 * bundle. Counts/bytes are non-negative and saturating when aggregated;
 * unknown/corrupt [outcome]/[deferredReason] values normalize to `UNKNOWN`.
 * [diagnosticsOmitted] counts both per-run evictions and global-cap evictions
 * attributed to the newest run metric in the recording batch; a batch with
 * diagnostics but no history metric has no row to carry global evictions, so
 * those eviction counts are not persisted. Repeated identical per-rule
 * `DEFERRED` entries (same ruleId/reason) are coalesced into one row moved to
 * the newest/end position so worker gate retries stay monotonic and do not
 * crowd the 50-run history.
 */
@Serializable
data class SyncRunMetric(
    val timestampEpochMs: Long,
    val ruleId: String? = null,
    /** SUCCESS/CONFLICTS/ERROR/PAUSED/CANCELLED/DEFERRED/SAFETY_BLOCKED. */
    val outcome: String = "SUCCESS",
    val durationMs: Long = 0L,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val deletedExpired: Int = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val retries: Int = 0,
    val quotaBlocked: Int = 0,
    val safetyBlocked: Boolean = false,
    val paused: Boolean = false,
    val cancelled: Boolean = false,
    /** RuleConditions.Status name for deferred entries (no SSID/name prose). */
    val deferredReason: String? = null,
    /** Known local/plaintext bytes for successful uploads/downloads. */
    val bytesUploaded: Long = 0L,
    val bytesDownloaded: Long = 0L,
    /** Known on-wire bytes for successful uploads/downloads (ciphertext for encrypted). */
    val wireBytesUploaded: Long = 0L,
    val wireBytesDownloaded: Long = 0L,
    /** Per-transfer diagnostics dropped by the per-run cap (summary still counts them). */
    val diagnosticsOmitted: Int = 0,
)
