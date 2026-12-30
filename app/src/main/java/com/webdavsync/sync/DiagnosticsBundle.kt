package com.webdavsync.sync

import com.webdavsync.data.SyncLogEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Inject-only input for [DiagnosticsBundle] / [buildDiagnosticsBundle].
 *
 * Everything is passed as plain JVM data (no Android dependencies, no
 * [com.webdavsync.data.AppSettings]) so the builder is pure, deterministic and
 * trivially testable. Secret fields never belong in [settingsSummary]; the
 * builder still rejects secret-looking keys and redacts every value.
 */
data class DebugBundleInput(
    val appVersion: String,
    val androidVersion: String,
    val deviceModel: String,
    val locale: String,
    val timezone: String,
    val profileCount: Int,
    val ruleCount: Int,
    val settingsSummary: Map<String, String> = emptyMap(),
    val logs: List<SyncLogEntry> = emptyList(),
    val redactionLevel: LogRedactionLevel = LogRedactionLevel.PATHS,
    val knownSecrets: Collection<String> = emptyList(),
    val ruleNames: Collection<String> = emptyList(),
    val profileNames: Collection<String> = emptyList(),
    val filePaths: Collection<String> = emptyList(),
    val sensitiveValues: Collection<String> = emptyList(),
    val extraNotes: List<String> = emptyList(),
    /**
     * Generation timestamp in epoch milliseconds. Defaults to `0` and negative
     * values (e.g. clock skew) are coerced to `0` in both the JSON bundle and
     * [DiagnosticsBundle.fileName].
     */
    val generatedAtEpochMs: Long = 0L,
)

/**
 * Pure builder for the SEC-04 / UX-05 one-tap sanitized debug bundle.
 *
 * Output is a stable, pretty-printed JSON document (key order is explicit and
 * deterministic for identical inputs) with sections: header, app/device,
 * counts, redaction level, safe settings summary, notes, redacted logs and a
 * truncation indicator.
 *
 * Security guarantees:
 * - Every string (metadata, settings keys/values, notes, log fields, conflict
 *   paths) goes through [LogRedaction] with at least base secret redaction;
 *   known secrets, URL credentials/query tokens, headers, PEM keys and
 *   high-entropy tokens are never emitted.
 * - Secret-looking setting keys are dropped before serialization. The key
 *   filter is intentionally conservative and substring-based, so ordinary
 *   keys containing a secret keyword are also dropped as a fail-closed
 *   trade-off: `keyboard*` and `monkey*` (contain `key`), `hashtag*`
 *   (contains `hash`), and `author*` (contains `auth`). Ordinary keys such as
 *   `wifiOnly`, `scheduleHours`, `networkMode` and `themeMode` remain allowed.
 * - Log count is capped to the newest [MAX_LOG_ENTRIES] entries; conflicts are
 *   capped to [MAX_CONFLICTS_PER_LOG] per log entry and
 *   [MAX_CONFLICTS_TOTAL] across the bundle before any redaction/JSON
 *   allocation; per-field lengths are bounded; the final JSON is capped to
 *   [MAX_BUNDLE_BYTES] UTF-8 bytes with `truncation.truncated` /
 *   `sizeLimited` / `logsOmitted` / `fieldsTruncated` indicators while always
 *   remaining valid JSON.
 * - JSON encoding escapes newlines/control characters safely.
 * - Negative [DebugBundleInput.generatedAtEpochMs] values are coerced to `0`
 *   consistently in JSON and exported filenames.
 * - Duplicate settings keys after trimming are resolved deterministically
 *   (the lexicographically smallest value wins), independent of map iteration
 *   order.
 */
object DiagnosticsBundle {

    const val FORMAT: String = "webdav-sync-diagnostics"
    const val FORMAT_VERSION: Int = 1

    const val MAX_LOG_ENTRIES: Int = 200
    const val MAX_CONFLICTS_PER_LOG: Int = 20
    const val MAX_CONFLICTS_TOTAL: Int = 200

    /** Maximum encoded bundle size in UTF-8 bytes. */
    const val MAX_BUNDLE_BYTES: Int = 128 * 1024

    /** Legacy alias for [MAX_BUNDLE_BYTES]; the limit is bytes, not chars. */
    @Deprecated("Use MAX_BUNDLE_BYTES; the limit is measured in UTF-8 bytes.")
    const val MAX_BUNDLE_CHARS: Int = MAX_BUNDLE_BYTES
    const val MAX_LOG_TITLE_CHARS: Int = 256
    const val MAX_LOG_MESSAGE_CHARS: Int = 4096
    const val MAX_ID_CHARS: Int = 128
    const val MAX_CONFLICT_PATH_CHARS: Int = 512
    const val MAX_METADATA_CHARS: Int = 256
    const val MAX_SETTING_ENTRIES: Int = 64
    const val MAX_SETTING_KEY_CHARS: Int = 64
    const val MAX_SETTING_VALUE_CHARS: Int = 512
    const val MAX_NOTES: Int = 20
    const val MAX_NOTE_CHARS: Int = 1024

    private const val TRUNCATION_MARKER = "…[truncated]"

    private val JSON = Json { prettyPrint = true }

    private val SAFE_SETTING_KEY = Regex("""[A-Za-z][A-Za-z0-9_-]{0,63}""")

    /**
     * Keys matching any of these (case-insensitive) are never exported.
     * Includes credential/session/JWT/bearer/Salt/hash/login/password and WiFi
     * network-name/SSID terms because those values can identify a person or
     * network even when not strictly a password. `wifiName` is intentionally
     * filtered (matching `wifi` + optional separator + `name`); ordinary
     * non-secret keys such as `wifiOnly` remain allowed.
     *
     * False positives are an accepted fail-closed trade-off because matching
     * is substring-based: `keyboard*`, `monkey*` (contain `key`), `hashtag*`
     * (contains `hash`) and `author*` (contains `auth`) are also dropped.
     */
    private val SECRET_SETTING_KEY = Regex(
        """(?i)(pass|pwd|pw|secret|token|key|cert|p12|keystore|credential|auth|cookie|private|pin|signature|sig|otp|seed|recovery|user|email|ssid|wifi[-_]?name|host|url|uri|server|address|domain|path|folder|session|jwt|bearer|salt|hash|login)""",
    )

    /**
     * Builds the sanitized JSON debug bundle. Same input always yields the
     * same string. Default redaction level is [LogRedactionLevel.PATHS]; base
     * secret redaction always applies even at [LogRedactionLevel.NONE].
     */
    fun build(input: DebugBundleInput): String {
        val level = input.redactionLevel
        val generatedAt = input.generatedAtEpochMs.coerceAtLeast(0L)
        val secrets = input.knownSecrets
        val ruleNames = input.ruleNames
        val profileNames = input.profileNames
        val filePaths = input.filePaths
        val sensitive = input.sensitiveValues

        var fieldsTruncated = false

        fun redactCap(raw: String, maxChars: Int): String {
            val redacted = LogRedaction.redactText(
                raw,
                level,
                secrets,
                ruleNames,
                profileNames,
                filePaths,
                sensitive,
            )
            val capped = truncate(redacted, maxChars)
            if (capped.length < redacted.length) fieldsTruncated = true
            return capped
        }

        fun capOnly(raw: String, maxChars: Int): String {
            val capped = truncate(raw, maxChars)
            if (capped.length < raw.length) fieldsTruncated = true
            return capped
        }

        val appVersion = redactCap(input.appVersion, MAX_METADATA_CHARS)
        val androidVersion = redactCap(input.androidVersion, MAX_METADATA_CHARS)
        val deviceModel = redactCap(input.deviceModel, MAX_METADATA_CHARS)
        val locale = redactCap(input.locale, MAX_METADATA_CHARS)
        val timezone = redactCap(input.timezone, MAX_METADATA_CHARS)

        // Settings: only syntactically safe, non-secret-looking keys; sorted
        // for deterministic output; values redacted + bounded. Duplicate keys
        // after trimming are resolved by sorting values so HashMap iteration
        // order can never affect the output.
        val settingsEntries = input.settingsSummary.entries
            .map { it.key.trim() to it.value }
            .filter { isSafeSettingKey(it.first) }
            .filter { (key, _) ->
                // A key itself must not reveal a known secret, name, path, etc.
                val sanitized = LogRedaction.redactText(
                    key,
                    level,
                    secrets,
                    ruleNames,
                    profileNames,
                    filePaths,
                    sensitive,
                )
                sanitized == key
            }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
            .map { (key, values) -> key to values.sorted().first() }
        val selectedSettings = settingsEntries.take(MAX_SETTING_ENTRIES)
        if (selectedSettings.size < settingsEntries.size) fieldsTruncated = true
        val settingsJson: List<Pair<String, String>> = selectedSettings.map { (key, value) ->
            val safeKey = truncate(key, MAX_SETTING_KEY_CHARS).also {
                if (it.length < key.length) fieldsTruncated = true
            }
            safeKey to redactCap(value, MAX_SETTING_VALUE_CHARS)
        }

        // Notes: redacted + bounded.
        val notesAll = input.extraNotes.map { redactCap(it, MAX_NOTE_CHARS) }
        val selectedNotes = notesAll.take(MAX_NOTES)
        if (selectedNotes.size < notesAll.size) fieldsTruncated = true

        // Logs: newest MAX_LOG_ENTRIES entries, redacted via LogRedaction.
        val logsAfterLimit = if (input.logs.size > MAX_LOG_ENTRIES) {
            input.logs.takeLast(MAX_LOG_ENTRIES)
        } else {
            input.logs
        }
        // Cap conflicts before redaction and JSON building so a hostile log
        // entry with a huge conflict list cannot cause huge allocations.
        var remainingConflicts = MAX_CONFLICTS_TOTAL
        val limitedLogs = logsAfterLimit.map { entry ->
            val allowed = minOf(entry.conflicts.size, MAX_CONFLICTS_PER_LOG, remainingConflicts)
            remainingConflicts -= allowed
            if (allowed < entry.conflicts.size) {
                fieldsTruncated = true
                entry.copy(conflicts = entry.conflicts.take(allowed))
            } else {
                entry
            }
        }
        val redactedLogs = LogRedaction.redactEntries(
            limitedLogs,
            level,
            secrets,
            ruleNames,
            profileNames,
            filePaths,
            sensitive,
        )
        val preparedLogs: List<JsonObject> = redactedLogs.map { entry ->
            buildLogJson(entry, ::redactCap, ::capOnly)
        }

        val totalLogs = input.logs.size
        val totalProfileCount = input.profileCount.coerceAtLeast(0)
        val totalRuleCount = input.ruleCount.coerceAtLeast(0)

        fun encode(
            selectedLogs: List<JsonObject>,
            includeSettings: Boolean,
            includeNotes: Boolean,
            sizeLimited: Boolean,
            truncationFields: Boolean,
        ): String {
            val omittedLogs = (totalLogs - selectedLogs.size).coerceAtLeast(0)
            val effectiveFieldsTruncated = truncationFields || !includeSettings || !includeNotes
            val root = buildJsonObject {
                put("format", FORMAT)
                put("formatVersion", FORMAT_VERSION)
                put("generatedAtEpochMs", generatedAt)
                putJsonObject("app") {
                    put("version", appVersion)
                    put("androidVersion", androidVersion)
                    put("deviceModel", deviceModel)
                    put("locale", locale)
                    put("timezone", timezone)
                }
                putJsonObject("counts") {
                    put("profiles", totalProfileCount)
                    put("rules", totalRuleCount)
                    put("logsTotal", totalLogs)
                    put("logsIncluded", selectedLogs.size)
                    put("logsOmitted", omittedLogs)
                }
                put("redactionLevel", level.name)
                putJsonObject("settings") {
                    if (includeSettings) {
                        for ((key, value) in settingsJson) put(key, value)
                    }
                }
                putJsonArray("notes") {
                    if (includeNotes) {
                        for (note in selectedNotes) add(JsonPrimitive(note))
                    }
                }
                putJsonArray("logs") {
                    for (log in selectedLogs) add(log)
                }
                putJsonObject("truncation") {
                    put("truncated", omittedLogs > 0 || effectiveFieldsTruncated || sizeLimited)
                    put("sizeLimited", sizeLimited)
                    put("fieldsTruncated", effectiveFieldsTruncated)
                    put("logsOmitted", omittedLogs)
                    put("maxLogEntries", MAX_LOG_ENTRIES)
                    put("maxBundleBytes", MAX_BUNDLE_BYTES)
                }
            }
            return JSON.encodeToString(JsonElement.serializer(), root)
        }

        val full = encode(
            selectedLogs = preparedLogs,
            includeSettings = true,
            includeNotes = true,
            sizeLimited = false,
            truncationFields = fieldsTruncated,
        )
        if (utf8Size(full) <= MAX_BUNDLE_BYTES) return full

        // Size-limited: keep the newest prefix of prepared logs that fits.
        var low = 0
        var high = preparedLogs.size
        var best = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = encode(
                selectedLogs = preparedLogs.takeLast(mid),
                includeSettings = true,
                includeNotes = true,
                sizeLimited = true,
                truncationFields = fieldsTruncated,
            )
            if (utf8Size(candidate) <= MAX_BUNDLE_BYTES) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (best >= 0) {
            return encode(
                selectedLogs = preparedLogs.takeLast(best),
                includeSettings = true,
                includeNotes = true,
                sizeLimited = true,
                truncationFields = fieldsTruncated,
            )
        }

        // Extremely defensive: even without logs the fixed caps should fit,
        // but drop notes/settings progressively and finally fall back to a
        // minimal, still-valid JSON document.
        val noLogs = encode(
            selectedLogs = emptyList(),
            includeSettings = true,
            includeNotes = false,
            sizeLimited = true,
            truncationFields = true,
        )
        if (utf8Size(noLogs) <= MAX_BUNDLE_BYTES) return noLogs
        val noNotesNoSettings = encode(
            selectedLogs = emptyList(),
            includeSettings = false,
            includeNotes = false,
            sizeLimited = true,
            truncationFields = true,
        )
        if (utf8Size(noNotesNoSettings) <= MAX_BUNDLE_BYTES) return noNotesNoSettings
        return minimalFallback(input, totalProfileCount, totalRuleCount, totalLogs)
    }

    /**
     * Deterministic safe export filename (no user-controlled characters).
     * Negative timestamps (clock skew) are coerced to `0`.
     */
    fun fileName(timestampEpochMs: Long = 0L): String =
        "webdav-sync-debug-${timestampEpochMs.coerceAtLeast(0L)}.json"

    private fun buildLogJson(
        entry: SyncLogEntry,
        redactCap: (String, Int) -> String,
        capOnly: (String, Int) -> String,
    ): JsonObject {
        val id = redactCap(entry.id, MAX_ID_CHARS)
        val title = capOnly(entry.title, MAX_LOG_TITLE_CHARS)
        val message = capOnly(entry.message, MAX_LOG_MESSAGE_CHARS)
        val ruleId = entry.ruleId?.let { redactCap(it, MAX_ID_CHARS) }
        val conflicts = entry.conflicts.map { conflict ->
            buildJsonObject {
                put("relativePath", capOnly(conflict.relativePath, MAX_CONFLICT_PATH_CHARS))
                put("localSize", conflict.localSize)
                put("remoteSize", conflict.remoteSize)
            }
        }
        return buildJsonObject {
            put("id", id)
            put("timestampEpochMs", entry.timestampEpochMs)
            put("title", title)
            put("message", message)
            put("success", entry.success)
            put("outcome", redactCap(entry.outcome, MAX_METADATA_CHARS))
            if (ruleId == null) put("ruleId", JsonNull) else put("ruleId", ruleId)
            putJsonArray("conflicts") {
                for (conflict in conflicts) add(conflict)
            }
        }
    }

    internal fun minimalFallback(
        input: DebugBundleInput,
        profileCount: Int,
        ruleCount: Int,
        totalLogs: Int,
    ): String {
        val level = input.redactionLevel
        val generatedAt = input.generatedAtEpochMs.coerceAtLeast(0L)
        fun safe(raw: String): String =
            truncate(
                LogRedaction.redactText(
                    raw,
                    level,
                    input.knownSecrets,
                    input.ruleNames,
                    input.profileNames,
                    input.filePaths,
                    input.sensitiveValues,
                ),
                64,
            )
        val root = buildJsonObject {
            put("format", FORMAT)
            put("formatVersion", FORMAT_VERSION)
            put("generatedAtEpochMs", generatedAt)
            putJsonObject("app") {
                put("version", safe(input.appVersion))
                put("androidVersion", safe(input.androidVersion))
                put("deviceModel", safe(input.deviceModel))
                put("locale", safe(input.locale))
                put("timezone", safe(input.timezone))
            }
            putJsonObject("counts") {
                put("profiles", profileCount)
                put("rules", ruleCount)
                put("logsTotal", totalLogs)
                put("logsIncluded", 0)
                put("logsOmitted", totalLogs)
            }
            put("redactionLevel", level.name)
            putJsonObject("settings") {}
            putJsonArray("notes") {}
            putJsonArray("logs") {}
            putJsonObject("truncation") {
                put("truncated", true)
                put("sizeLimited", true)
                put("fieldsTruncated", true)
                put("logsOmitted", totalLogs)
                put("maxLogEntries", MAX_LOG_ENTRIES)
                put("maxBundleBytes", MAX_BUNDLE_BYTES)
            }
        }
        return JSON.encodeToString(JsonElement.serializer(), root)
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** True when [key] is syntactically safe and does not look secret-bearing. */
    fun isSafeSettingKey(key: String): Boolean {
        val trimmed = key.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_SETTING_KEY_CHARS) return false
        if (!SAFE_SETTING_KEY.matches(trimmed)) return false
        return !SECRET_SETTING_KEY.containsMatchIn(trimmed)
    }

    private fun truncate(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= TRUNCATION_MARKER.length) return TRUNCATION_MARKER.take(maxChars)
        var end = maxChars - TRUNCATION_MARKER.length
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end) + TRUNCATION_MARKER
    }
}

fun buildDiagnosticsBundle(input: DebugBundleInput): String = DiagnosticsBundle.build(input)

fun diagnosticsBundleFileName(timestampEpochMs: Long = 0L): String =
    DiagnosticsBundle.fileName(timestampEpochMs)
