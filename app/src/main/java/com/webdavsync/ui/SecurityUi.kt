package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.AppLockPolicy
import com.webdavsync.sync.AppLockSettings
import com.webdavsync.sync.AppLockState
import com.webdavsync.sync.DebugBundleInput
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.LockMethod
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import java.net.URI
import java.util.Locale

/**
 * Pure security/privacy UI helpers (SEC-01 app lock, SEC-04 redaction and
 * sanitized debug bundle export) with no Android imports so they are fully
 * JVM-testable. Android wiring (KeyguardManager, lifecycle, SAF export)
 * lives in App.kt and only calls these helpers.
 */
object SecurityUi {

    /** Clear guidance shown when the device has no secure screen lock. */
    const val DEVICE_INSECURE_GUIDANCE: String =
        "Set up a screen PIN, pattern, password or biometric in system settings to use app lock"

    const val DEVICE_CREDENTIAL_METHOD_LABEL: String =
        "Device screen lock (PIN, pattern, password or biometric)"

    /** Android system intent action strings (kept here so helpers are JVM-testable). */
    const val SECURITY_SETTINGS_ACTION: String = "android.settings.SECURITY_SETTINGS"
    const val APP_SETTINGS_ACTION: String = "android.settings.SETTINGS"

    /** Button label for the system security-settings shortcut on the lock gate. */
    const val OPEN_SECURITY_SETTINGS_LABEL: String = "Open security settings"

    /** Clear guidance when the persisted/programmatic app-lock config is invalid. */
    const val INVALID_APP_LOCK_CONFIG_GUIDANCE: String =
        "App lock configuration is invalid, so the app stays locked for safety. " +
            "Set up a device screen lock in system settings, then re-open the app and save valid app lock settings."

    /**
     * Ordered Android system-settings actions to try: the security settings
     * page when resolvable, falling back to the main Settings screen.
     */
    fun securitySettingsActions(securitySettingsResolvable: Boolean): List<String> =
        if (securitySettingsResolvable) {
            listOf(SECURITY_SETTINGS_ACTION, APP_SETTINGS_ACTION)
        } else {
            listOf(APP_SETTINGS_ACTION)
        }

    data class AppLockGateState(
        val showUnlock: Boolean,
        val guidance: String?,
        val showSettingsShortcut: Boolean,
    )

    /**
     * Pure UI mode for the lock gate. Insecure devices and fail-closed invalid
     * configurations never show a bypass/unlock shortcut that could succeed;
     * they show clear guidance plus a shortcut to system security settings.
     */
    fun appLockGateState(deviceSecure: Boolean, configValid: Boolean): AppLockGateState = when {
        !configValid -> AppLockGateState(
            showUnlock = false,
            guidance = if (deviceSecure) {
                INVALID_APP_LOCK_CONFIG_GUIDANCE
            } else {
                "$INVALID_APP_LOCK_CONFIG_GUIDANCE $DEVICE_INSECURE_GUIDANCE."
            },
            showSettingsShortcut = true,
        )
        !deviceSecure -> AppLockGateState(
            showUnlock = false,
            guidance = "$DEVICE_INSECURE_GUIDANCE.",
            showSettingsShortcut = true,
        )
        else -> AppLockGateState(
            showUnlock = true,
            guidance = null,
            showSettingsShortcut = false,
        )
    }

    const val APP_LOCK_DESCRIPTION: String =
        "Uses your device screen lock (PIN, pattern, password or biometric) through Android's " +
            "system prompt. The app asks to unlock on launch and when it returns from the background " +
            "after the selected timeout. Turning app lock on locks the app immediately after saving."

    /** Allowed timeout values in display order. */
    val APP_LOCK_TIMEOUT_SECONDS: List<Int> = AppLockPolicy.ALLOWED_TIMEOUT_SECONDS

    fun appLockTimeoutOptions(): List<Pair<Int, String>> =
        APP_LOCK_TIMEOUT_SECONDS.map { it to appLockTimeoutLabel(it) }

    fun appLockTimeoutLabel(seconds: Int): String = when (seconds) {
        0 -> "Immediate"
        15 -> "15s"
        30 -> "30s"
        60 -> "1m"
        120 -> "2m"
        300 -> "5m"
        else -> "$seconds s (invalid)"
    }

    /** Maps persisted app settings to the pure SEC-01 policy configuration. */
    fun toAppLockSettings(settings: AppSettings): AppLockSettings =
        toAppLockSettings(
            enabled = settings.appLockEnabled,
            timeoutSeconds = settings.appLockTimeoutSeconds,
            lockOnScreenOff = settings.appLockOnScreenOff,
        )

    fun toAppLockSettings(
        enabled: Boolean,
        timeoutSeconds: Int,
        lockOnScreenOff: Boolean,
    ): AppLockSettings = AppLockSettings(
        enabled = enabled,
        method = if (enabled) LockMethod.BIOMETRIC_OR_PIN else LockMethod.NONE,
        timeoutSeconds = timeoutSeconds,
        lockOnScreenOff = lockOnScreenOff,
    )

    fun canEnableAppLock(deviceSecure: Boolean): Boolean = deviceSecure

    /**
     * Validation for the Settings form. Device screen-lock setup is required
     * to enable app lock; policy validation still checks the timeout set.
     */
    fun validateAppLock(
        enabled: Boolean,
        timeoutSeconds: Int,
        lockOnScreenOff: Boolean,
        deviceSecure: Boolean,
    ): List<String> {
        val errors = toAppLockSettings(enabled, timeoutSeconds, lockOnScreenOff)
            .validate()
            .errors
            .toMutableList()
        if (enabled && !deviceSecure) {
            errors.add("$DEVICE_INSECURE_GUIDANCE.")
        }
        return errors
    }

    fun appLockSummary(settings: AppSettings): String {
        if (!settings.appLockEnabled) return "Off"
        val timeout = appLockTimeoutLabel(settings.appLockTimeoutSeconds)
        val screenOff = if (settings.appLockOnScreenOff) " · lock on screen off" else ""
        return "On · $timeout$screenOff · device screen lock"
    }

    // ---- Privacy / redaction settings ------------------------------------

    val REDACTION_LEVELS: List<LogRedactionLevel> = listOf(
        LogRedactionLevel.NONE,
        LogRedactionLevel.PATHS,
        LogRedactionLevel.STRICT,
    )

    fun redactionLevelLabel(level: LogRedactionLevel): String = when (level) {
        LogRedactionLevel.NONE -> "None (secrets only)"
        LogRedactionLevel.PATHS -> "Paths"
        LogRedactionLevel.STRICT -> "Strict"
    }

    fun redactionLevelDescription(level: LogRedactionLevel): String = when (level) {
        LogRedactionLevel.NONE ->
            "Hides secrets only: passwords, passphrases, tokens, API keys, Authorization headers, " +
                "private key blocks and URL credentials. File paths, URLs, rule/profile names, " +
                "hosts and usernames stay visible in logs."
        LogRedactionLevel.PATHS ->
            "Also hides file and folder paths and file names with stable placeholders, including " +
                "a conservative heuristic for path-like tokens and filenames not in saved state. " +
                "URLs keep their host but lose the path and query; rule/profile names, hosts and " +
                "usernames stay visible."
        LogRedactionLevel.STRICT ->
            "Also hides URLs and hosts, rule and profile names, usernames, Wi-Fi names, e-mail " +
                "addresses and bare IP/domain addresses with placeholders."
    }

    const val REDACTION_LIMITS_NOTE: String =
        "Redaction applies to logs shown in the app and to exported debug bundles. Secrets are " +
            "always removed even at None. Paths also uses a conservative heuristic for path-like " +
            "tokens and common file extensions, so ordinary text that resembles a path or filename " +
            "may be over-redacted (a deliberate privacy trade-off); arbitrary folder/display names " +
            "without an extension are only hidden when known from saved rules/state. Placeholders " +
            "are unkeyed hashes, not encryption, and only protect text that was actually logged in " +
            "a recognised form; very large logs or bundles are truncated. Log search matches the " +
            "redacted text shown on screen. Debug bundle export always uses at least Paths redaction."

    /**
     * Parses the persisted String redaction level. Missing/blank (legacy)
     * settings default to NONE to preserve the existing log display; an
     * unknown/corrupt non-blank value falls back to PATHS (fail-closed
     * privacy). Case-insensitive; surrounding whitespace ignored.
     */
    fun parseRedactionLevel(raw: String?): LogRedactionLevel {
        val normalized = raw?.trim()?.uppercase(Locale.ROOT)
        if (normalized.isNullOrEmpty()) return LogRedactionLevel.NONE
        return LogRedactionLevel.entries.firstOrNull { it.name == normalized }
            ?: LogRedactionLevel.PATHS
    }

    fun redactionLevelName(settings: AppSettings): String =
        parseRedactionLevel(settings.logRedactionLevel).name

    /** Debug bundle export never uses redaction below PATHS. */
    fun effectiveBundleRedactionLevel(configured: LogRedactionLevel): LogRedactionLevel =
        if (configured.ordinal >= LogRedactionLevel.PATHS.ordinal) {
            configured
        } else {
            LogRedactionLevel.PATHS
        }

    // ---- State-derived redaction context ---------------------------------

    /**
     * Immutable, state-derived context reused for lists/details/export so
     * dictionaries and compiled matchers are built once per relevant state
     * (not per recomposition/entry). Call [warmUp] off the main thread to
     * compile matchers before the first redaction call on large state.
     * [level] controls only redaction; the dictionaries themselves are derived
     * from persisted profiles/rules/synced records/log conflicts.
     */
    data class RedactionUiContext(
        val level: LogRedactionLevel,
        val knownSecrets: List<String>,
        val ruleNames: List<String>,
        val profileNames: List<String>,
        val filePaths: List<String>,
        val sensitiveValues: List<String>,
    ) {
        private val preparedRedactor: LogRedaction.PreparedRedactor by lazy(LazyThreadSafetyMode.NONE) {
            LogRedaction.prepare(
                level = level,
                knownSecrets = knownSecrets,
                ruleNames = ruleNames,
                profileNames = profileNames,
                filePaths = filePaths,
                sensitiveValues = sensitiveValues,
            )
        }

        internal fun redactor(): LogRedaction.PreparedRedactor = preparedRedactor

        /** Compiles secret/literal matchers now (safe to call on Dispatchers.Default). */
        fun warmUp() {
            preparedRedactor
        }
    }

    /**
     * Builds the state-derived redaction dictionaries from persisted app state
     * without decrypting any stored Keystore ciphertext. Encrypted password /
     * passphrase / client-certificate blobs are treated as known secrets;
     * usernames, server/proxy hosts and allowed Wi-Fi SSIDs are sensitive
     * values (hidden at STRICT). Path dictionaries cover synced record paths
     * and URIs, rule folder labels/tree URIs/remote paths (raw, decoded and
     * path components), non-root profile base-URL paths, log conflict paths and
     * rule/profile names for path/name placeholders. Structural redaction and
     * the generic PATHS heuristic protect plaintext paths/secrets in log text
     * even if not present in persisted state. The context is purely derived
     * from [AppState]; it performs no I/O and decrypts nothing.
     */
    fun redactionContext(
        state: AppState,
        level: LogRedactionLevel = parseRedactionLevel(state.settings.logRedactionLevel),
    ): RedactionUiContext {
        val secrets = LinkedHashSet<String>()
        val ruleNames = LinkedHashSet<String>()
        val profileNames = LinkedHashSet<String>()
        val filePaths = LinkedHashSet<String>()
        val sensitiveValues = LinkedHashSet<String>()

        fun add(target: MutableSet<String>, value: String?) {
            val trimmed = value?.trim()
            if (!trimmed.isNullOrEmpty()) target.add(trimmed)
        }

        fun addPathVariants(raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.length < 2) return
            add(filePaths, trimmed)
            val decoded = decodePercentTolerant(trimmed)
            if (decoded != trimmed) add(filePaths, decoded)
            for (source in listOf(trimmed, decoded)) {
                val normalized = source.replace('\\', '/')
                if (normalized != source) add(filePaths, normalized)
                val schemePath = pathPortionOfUrl(normalized)
                if (schemePath != null && schemePath.length >= 2) add(filePaths, schemePath)
            }
            // Add decoded display names such as the folder name after a SAF
            // document-id colon (`primary:DCIM` -> `DCIM`) without adding
            // common/sensitive path segments (e.g. a username in a base URL
            // path) to the literal dictionary.
            val decodedNormalized = decoded.replace('\\', '/')
            for (part in decodedNormalized.split('/')) {
                val segment = part.trim()
                if (segment.length < 2 || segment == "." || segment == "..") continue
                if (segment.length >= 2 && segment[0].isLetter() && segment[1] == ':') {
                    val rest = segment.substring(2).trim()
                    if (rest.length >= 2) add(filePaths, rest)
                } else if (segment.contains(':')) {
                    val tail = segment.substringAfterLast(':').trim()
                    if (tail.length >= 2) add(filePaths, tail)
                }
            }
        }

        for (profile in state.profiles) {
            add(profileNames, profile.name)
            add(secrets, profile.encryptedPassword)
            add(secrets, profile.encryptedClientP12)
            add(secrets, profile.encryptedClientCertPassword)
            add(secrets, profile.encryptedProxyPassword)
            add(sensitiveValues, profile.username)
            add(sensitiveValues, profile.proxyUsername)
            add(sensitiveValues, hostOf(profile.baseUrl))
            add(sensitiveValues, profile.proxyHost)
            addPathVariants(baseUrlPath(profile.baseUrl))
        }
        for (rule in state.rules) {
            add(ruleNames, rule.name)
            add(secrets, rule.encryptedPassphrase)
            add(filePaths, rule.localLabel)
            addPathVariants(rule.localTreeUri)
            addPathVariants(rule.remotePath)
            for (wifi in rule.allowedWifiNames) add(sensitiveValues, wifi)
            // Rule profile names are already added for every profile above;
            // keep an explicit association so rules stay covered even if a
            // profile list is partially loaded.
            state.profiles.firstOrNull { it.id == rule.profileId }?.let {
                add(profileNames, it.name)
            }
        }
        for (record in state.syncedFiles) {
            addPathVariants(record.relativePath)
            addPathVariants(record.localUri)
            if (record.localUri.startsWith("file://", ignoreCase = true)) {
                add(filePaths, record.localUri.substring("file://".length))
            }
        }
        for (entry in state.logs) {
            for (conflict in entry.conflicts) addPathVariants(conflict.relativePath)
        }

        return RedactionUiContext(
            level = level,
            knownSecrets = secrets.toList(),
            ruleNames = ruleNames.toList(),
            profileNames = profileNames.toList(),
            filePaths = filePaths.toList(),
            sensitiveValues = sensitiveValues.toList(),
        )
    }

    fun redactionContext(state: AppState, levelName: String?): RedactionUiContext =
        redactionContext(state, parseRedactionLevel(levelName))

    fun redactLogsForDisplay(
        logs: List<SyncLogEntry>,
        context: RedactionUiContext,
    ): List<SyncLogEntry> = context.redactor().redactEntries(logs)

    fun redactLogForDisplay(
        log: SyncLogEntry,
        context: RedactionUiContext,
    ): SyncLogEntry = context.redactor().redactEntry(log)

    fun redactTextForDisplay(text: String, context: RedactionUiContext): String =
        context.redactor().redactText(text)

    fun redactLogsForDisplay(state: AppState, logs: List<SyncLogEntry> = state.logs): List<SyncLogEntry> =
        redactLogsForDisplay(logs, redactionContext(state))

    fun redactLogForDisplay(log: SyncLogEntry, state: AppState): SyncLogEntry =
        redactLogForDisplay(log, redactionContext(state))

    fun redactTextForDisplay(text: String, state: AppState): String =
        redactTextForDisplay(text, redactionContext(state))

    // ---- Debug bundle export ---------------------------------------------

    data class DeviceInfo(
        val androidVersion: String = "",
        val deviceModel: String = "",
        val locale: String = "",
        val timezone: String = "",
    )

    /**
     * Safe settings summary keys/values only. No secrets, certificate blobs,
     * URLs, paths, usernames or SSIDs are included. Every key is allowed by
     * [com.webdavsync.sync.DiagnosticsBundle.isSafeSettingKey].
     */
    fun safeSettingsSummary(settings: AppSettings): Map<String, String> = linkedMapOf(
        "scheduleHours" to settings.scheduleHours.toString(),
        "scheduleSpec" to if (settings.scheduleSpec != null) "custom" else "none",
        "networkMode" to settings.networkMode.name,
        "chargingOnly" to settings.chargingOnly.toString(),
        "minBatteryPercent" to settings.minBatteryPercent.toString(),
        "themeMode" to settings.themeMode.name,
        "allowEthernet" to settings.allowEthernet.toString(),
        "allowUsb" to settings.allowUsb.toString(),
        "allowVpn" to settings.allowVpn.toString(),
        "pauseInPowerSave" to settings.pauseInPowerSave.toString(),
        "pauseOnThermalStress" to settings.pauseOnThermalStress.toString(),
        "minNetworkSpeedKbps" to settings.minNetworkSpeedKbps.toString(),
        "appLockEnabled" to settings.appLockEnabled.toString(),
        "appLockTimeoutSeconds" to settings.appLockTimeoutSeconds.toString(),
        "appLockOnScreenOff" to settings.appLockOnScreenOff.toString(),
        "logRedactionLevel" to redactionLevelName(settings),
    )

    /**
     * Builds pure [DebugBundleInput] for [com.webdavsync.sync.DiagnosticsBundle.build].
     * The requested/configured level is raised to at least [LogRedactionLevel.PATHS]
     * for exported bundles; secrets, encrypted blobs, paths/names/usernames/hosts
     * are supplied as redaction dictionaries from persisted state.
     */
    fun buildDebugBundleInput(
        state: AppState,
        appVersion: String,
        deviceInfo: DeviceInfo,
        redactionLevel: LogRedactionLevel,
        nowMs: Long,
        extraNotes: List<String> = emptyList(),
    ): DebugBundleInput {
        val exportLevel = effectiveBundleRedactionLevel(redactionLevel)
        val context = redactionContext(state, exportLevel)
        val settingsSummary = LinkedHashMap<String, String>()
        settingsSummary.putAll(safeSettingsSummary(state.settings))
        settingsSummary["syncedRecords"] = state.syncedFiles.size.toString()
        settingsSummary["tombstoneRecords"] =
            state.syncedFiles.count { it.tombstone }.toString()
        return DebugBundleInput(
            appVersion = appVersion,
            androidVersion = deviceInfo.androidVersion,
            deviceModel = deviceInfo.deviceModel,
            locale = deviceInfo.locale,
            timezone = deviceInfo.timezone,
            profileCount = state.profiles.size,
            ruleCount = state.rules.size,
            settingsSummary = settingsSummary,
            logs = state.logs,
            redactionLevel = exportLevel,
            knownSecrets = context.knownSecrets,
            ruleNames = context.ruleNames,
            profileNames = context.profileNames,
            filePaths = context.filePaths,
            sensitiveValues = context.sensitiveValues,
            extraNotes = extraNotes,
            generatedAtEpochMs = nowMs,
        )
    }

    /** Decodes valid `%XX` escapes (no `+`-as-space) while keeping invalid escapes. */
    private fun decodePercentTolerant(value: String): String {
        if (!value.contains('%')) return value
        val out = StringBuilder(value.length)
        val bytes = java.io.ByteArrayOutputStream()
        fun flush() {
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8))
                bytes.reset()
            }
        }
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length &&
                isHexChar(value[i + 1]) && isHexChar(value[i + 2])
            ) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                flush()
                out.append(c)
                i++
            }
        }
        flush()
        return out.toString()
    }

    private fun isHexChar(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    /** Returns the `/...` path portion of an absolute scheme URL, or null. */
    private fun pathPortionOfUrl(text: String): String? {
        val schemeIdx = text.indexOf("://")
        if (schemeIdx <= 0) return null
        val afterScheme = text.substring(schemeIdx + 3)
        val slash = afterScheme.indexOf('/')
        if (slash < 0) return null
        val path = afterScheme.substring(slash)
        return path.takeIf { it.length >= 2 && it != "/" }
    }

    /** Non-root path portion of a profile base URL (raw/encoded), or null. */
    private fun baseUrlPath(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val uri = runCatching { URI(text) }.getOrNull()
        val rawPath = uri?.rawPath
        if (!rawPath.isNullOrBlank() && rawPath != "/") return rawPath
        val path = uri?.path
        if (!path.isNullOrBlank() && path != "/") return path
        val manual = pathPortionOfUrl(text)
        return manual?.takeIf { it != "/" }
    }

    /**
     * Validates/builds a bounded pending debug-bundle payload that can be held
     * across rotation/lock disposal in an Activity-scoped ViewModel without
     * exceeding the exporter's own bundle cap.
     */
    fun preparePendingDebugBundle(
        level: LogRedactionLevel,
        bytes: ByteArray,
        nowMs: Long,
    ): PendingDebugBundle? {
        if (bytes.isEmpty() || bytes.size > DiagnosticsBundle.MAX_BUNDLE_BYTES) return null
        val fileName = DiagnosticsBundle.fileName(nowMs)
        if (fileName.isBlank()) return null
        return PendingDebugBundle(
            levelName = level.name,
            bytes = bytes.copyOf(),
            fileName = fileName,
            createdAtEpochMs = nowMs,
        )
    }

    data class PendingDebugBundle(
        val levelName: String,
        val bytes: ByteArray,
        val fileName: String,
        val createdAtEpochMs: Long,
    ) {
        val sizeBytes: Int get() = bytes.size
        val level: LogRedactionLevel get() = parseRedactionLevel(levelName)
    }

    private fun hostOf(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val uriHost = runCatching { URI(text).host }.getOrNull()
        if (!uriHost.isNullOrBlank()) return uriHost
        var authority = text.substringAfter("://", text)
        authority = authority.substringBefore('/').substringBefore('?').substringBefore('#')
        authority = authority.substringAfterLast('@')
        if (authority.startsWith("[")) {
            return authority.substringBefore(']').removePrefix("[").takeIf { it.isNotBlank() }
        }
        return authority.substringBefore(':').takeIf { it.isNotBlank() }
    }
}

/**
 * Immutable pure SEC-01 app-lock controller used by the Compose root gate and
 * JVM tests. Time is injected (monotonic elapsed-realtime milliseconds in
 * Android) so timeout/clock-rollback behavior is deterministic.
 *
 * Safety decisions:
 * - The app starts locked when the lock is enabled ([fromAppSettings] uses
 *   [AppLockPolicy.initial]).
 * - Enabling the lock while the app is unlocked (e.g. saving Settings) locks
 *   immediately. Disabling it clears the lock, timer and failed attempts.
 * - Changing timeout/screen-off while already enabled keeps lock state and
 *   failed attempts; an invalid enabled configuration fails closed locked.
 * - If the device screen lock becomes unavailable, an enabled lock fails
 *   closed locked and never auto-unlocks when it becomes secure again.
 * - Auth callbacks are ignored (and clear lock state) while disabled; a
 *   failed/cancelled prompt keeps the app locked and increments attempts.
 */
data class AppLockController(
    val settings: AppLockSettings = AppLockSettings(),
    val state: AppLockState = AppLockPolicy.initial(settings),
    val deviceSecure: Boolean = true,
) {
    val enabled: Boolean get() = settings.enabled
    val failedAttempts: Int get() = state.failedAttempts

    /** True when the UI must show the opaque lock gate now. */
    fun requiresUnlock(nowMs: Long): Boolean = requiresUnlock(nowMs, deviceSecure)

    fun requiresUnlock(nowMs: Long, deviceSecure: Boolean): Boolean {
        if (!settings.enabled) return false
        if (!deviceSecure) return true
        return AppLockPolicy.requiresUnlock(state, nowMs, settings)
    }

    /** Launch / Activity ON_START foreground transition. */
    fun onStart(nowMs: Long): AppLockController =
        copy(state = AppLockPolicy.onAppForeground(state, nowMs, settings).state)

    /** Activity ON_STOP background transition. */
    fun onStop(nowMs: Long): AppLockController =
        copy(state = AppLockPolicy.onBackground(state, nowMs, settings))

    /** Screen turned off; locks immediately when configured and starts the timeout clock. */
    fun onScreenOff(nowMs: Long): AppLockController =
        copy(state = AppLockPolicy.onScreenOff(state, nowMs, settings))

    fun onAuthenticationSucceeded(nowMs: Long): AppLockController {
        if (!settings.enabled) return copy(state = clearedState())
        if (!deviceSecure) {
            // Never unlock while the device has no screen lock; keep locked
            // until the device is secure again and the user authenticates.
            return copy(state = state.copy(locked = true, backgroundedAtMs = null))
        }
        return copy(state = AppLockPolicy.onUnlocked(state, nowMs))
    }

    fun onAuthenticationFailed(): AppLockController {
        if (!settings.enabled) return copy(state = clearedState())
        return copy(state = AppLockPolicy.onAuthenticationFailed(state))
    }

    fun onAuthResult(success: Boolean, nowMs: Long): AppLockController =
        if (success) onAuthenticationSucceeded(nowMs) else onAuthenticationFailed()

    /**
     * Applies persisted/edited settings. Enabling locks immediately;
     * disabling clears everything; timeout/screen-off edits while enabled
     * keep current state (invalid configs fail closed).
     */
    fun onSettingsChanged(newSettings: AppLockSettings, nowMs: Long): AppLockController {
        if (newSettings == settings) return this
        val wasEnabled = settings.enabled
        if (!newSettings.enabled) {
            val cleared = AppLockPolicy.onBackground(state, nowMs, newSettings)
            return copy(settings = newSettings, state = clearedState(cleared))
        }
        if (!wasEnabled) {
            return copy(
                settings = newSettings,
                state = state.copy(locked = true, backgroundedAtMs = null, failedAttempts = 0),
            )
        }
        val nextState = if (newSettings.validate().valid) {
            state
        } else {
            state.copy(locked = true, backgroundedAtMs = null)
        }
        return copy(settings = newSettings, state = nextState)
    }

    /**
     * Refreshes device screen-lock availability. Becoming insecure with an
     * enabled lock fails closed immediately; becoming secure again never
     * auto-unlocks (the user must authenticate).
     */
    fun onDeviceSecureChanged(secure: Boolean): AppLockController {
        if (secure == deviceSecure) return this
        if (!secure && settings.enabled) {
            return copy(
                deviceSecure = false,
                state = state.copy(locked = true, backgroundedAtMs = null),
            )
        }
        val nextState = if (secure && settings.enabled) {
            // Becoming secure again must never auto-unlock; require a fresh
            // authentication even if an earlier state was left unlocked.
            state.copy(locked = true, backgroundedAtMs = null)
        } else {
            state
        }
        return copy(deviceSecure = secure, state = nextState)
    }

    private fun clearedState(from: AppLockState = state): AppLockState =
        from.copy(locked = false, backgroundedAtMs = null, failedAttempts = 0)

    companion object {
        /** Fresh controller for a cold start: locked when app lock is enabled. */
        fun fromAppSettings(
            settings: AppSettings,
            deviceSecure: Boolean = true,
        ): AppLockController {
            val lockSettings = SecurityUi.toAppLockSettings(settings)
            return AppLockController(
                settings = lockSettings,
                state = AppLockPolicy.initial(lockSettings),
                deviceSecure = deviceSecure,
            )
        }
    }
}
