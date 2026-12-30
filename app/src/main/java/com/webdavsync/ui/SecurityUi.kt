package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.AppLockPolicy
import com.webdavsync.sync.AppLockSettings
import com.webdavsync.sync.AppLockState
import com.webdavsync.sync.DebugBundleInput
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
            "Also hides file and folder paths and file names with stable placeholders. URLs keep " +
                "their host but lose the path and query; rule/profile names, hosts and usernames " +
                "stay visible."
        LogRedactionLevel.STRICT ->
            "Also hides URLs and hosts, rule and profile names, usernames, Wi-Fi names, e-mail " +
                "addresses and bare IP/domain addresses with placeholders."
    }

    const val REDACTION_LIMITS_NOTE: String =
        "Redaction applies to logs shown in the app and to exported debug bundles. Secrets are " +
            "always removed even at None. Placeholders are unkeyed hashes, not encryption, and " +
            "only protect text that was actually logged in a recognised form; very large logs or " +
            "bundles are truncated. Log search matches the redacted text shown on screen. Debug " +
            "bundle export always uses at least Paths redaction."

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

    /** Immutable context reused for lists/details/export so dictionaries are built once per state. */
    data class RedactionUiContext(
        val level: LogRedactionLevel,
        val knownSecrets: List<String>,
        val ruleNames: List<String>,
        val profileNames: List<String>,
        val filePaths: List<String>,
        val sensitiveValues: List<String>,
    )

    /**
     * Builds the redaction dictionaries from persisted app state without
     * decrypting any stored Keystore ciphertext. Encrypted password /
     * passphrase / client-certificate blobs are treated as known secrets;
     * usernames, server/proxy hosts and allowed Wi-Fi SSIDs are sensitive
     * values; record paths/folder labels and rule/profile names are included
     * for path/name placeholders. Structural redaction protects plaintext
     * passwords/headers in log text even if not decrypted here.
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
        }
        for (rule in state.rules) {
            add(ruleNames, rule.name)
            add(secrets, rule.encryptedPassphrase)
            for (wifi in rule.allowedWifiNames) add(sensitiveValues, wifi)
        }
        for (record in state.syncedFiles) {
            add(filePaths, record.relativePath)
            add(filePaths, record.localUri)
            if (record.localUri.startsWith("file://", ignoreCase = true)) {
                add(filePaths, record.localUri.substring("file://".length))
            }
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
    ): List<SyncLogEntry> = LogRedaction.redactEntries(
        entries = logs,
        level = context.level,
        knownSecrets = context.knownSecrets,
        ruleNames = context.ruleNames,
        profileNames = context.profileNames,
        filePaths = context.filePaths,
        sensitiveValues = context.sensitiveValues,
    )

    fun redactLogForDisplay(
        log: SyncLogEntry,
        context: RedactionUiContext,
    ): SyncLogEntry = LogRedaction.redactEntry(
        entry = log,
        level = context.level,
        knownSecrets = context.knownSecrets,
        ruleNames = context.ruleNames,
        profileNames = context.profileNames,
        filePaths = context.filePaths,
        sensitiveValues = context.sensitiveValues,
    )

    fun redactTextForDisplay(text: String, context: RedactionUiContext): String =
        LogRedaction.redactText(
            text = text,
            level = context.level,
            knownSecrets = context.knownSecrets,
            ruleNames = context.ruleNames,
            profileNames = context.profileNames,
            filePaths = context.filePaths,
            sensitiveValues = context.sensitiveValues,
        )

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
