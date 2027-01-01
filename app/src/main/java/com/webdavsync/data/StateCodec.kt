package com.webdavsync.data

import kotlinx.serialization.KSerializer
import com.webdavsync.sync.Bandwidth
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.LocalHashCache
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** Result of decoding one persisted JSON collection. */
data class Decoded<T>(val value: T, val ok: Boolean)

/**
 * Pure JSON codec for the collections stored in DataStore (no Android
 * imports — unit-testable on the JVM). A corrupt value decodes to the
 * fallback with ok=false so callers can warn the user and keep a backup of
 * the raw blob instead of silently overwriting it.
 */
object StateCodec {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun <T> decode(raw: String?, serializer: KSerializer<T>, fallback: T): Decoded<T> {
        if (raw == null) return Decoded(fallback, ok = true)
        return try {
            Decoded(json.decodeFromString(serializer, raw), ok = true)
        } catch (_: Exception) {
            Decoded(fallback, ok = false)
        }
    }

    fun <T> encode(value: T, serializer: KSerializer<T>): String =
        json.encodeToString(serializer, value)

    fun decodeLogs(raw: String?): Decoded<List<SyncLogEntry>> =
        decode(raw, kotlinx.serialization.builtins.ListSerializer(SyncLogEntry.serializer()), emptyList())

    /**
     * XFER-09 local transfer diagnostics. Missing/legacy value decodes to an
     * empty list (ok=true); corrupt JSON decodes to empty with ok=false so
     * Store keeps a backup before replacement; decoded entries are normalized
     * and capped to the newest [com.webdavsync.sync.SyncMetrics.MAX_DIAGNOSTIC_ENTRIES].
     */
    fun decodeTransferDiagnostics(raw: String?): Decoded<List<TransferDiagnosticEntry>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        return try {
            val value = json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(TransferDiagnosticEntry.serializer()),
                raw,
            )
            Decoded(com.webdavsync.sync.SyncMetrics.normalizeDiagnostics(value), ok = true)
        } catch (_: Exception) {
            Decoded(emptyList(), ok = false)
        }
    }

    /**
     * ARCH-08 local sync history metrics. Missing/legacy value decodes to an
     * empty list (ok=true); corrupt JSON decodes to empty with ok=false;
     * decoded entries are normalized and capped to the newest
     * [com.webdavsync.sync.SyncMetrics.MAX_HISTORY_ENTRIES].
     */
    fun decodeRunMetrics(raw: String?): Decoded<List<SyncRunMetric>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        return try {
            val value = json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(SyncRunMetric.serializer()),
                raw,
            )
            Decoded(com.webdavsync.sync.SyncMetrics.normalizeHistory(value), ok = true)
        } catch (_: Exception) {
            Decoded(emptyList(), ok = false)
        }
    }

    /**
     * SYNC-01/ARCH-04 device-local local hash cache. Missing/legacy value
     * decodes to an empty list (ok=true); corrupt JSON, oversized raw blobs
     * (UTF-8 byte cap), duplicate object keys, excessive nesting (>256) or any
     * semantically invalid entry (bad hash/scope/path/algorithm, negative
     * size/updated timestamp, unknown mtime) fail closed to empty with
     * ok=false so Store backs up the raw blob before replacement. The
     * duplicate-key/depth scan matches the strict archive JSON parser. Valid
     * entries are normalized/deduplicated and capped deterministically by
     * [LocalHashCache.normalize].
     */
    fun decodeLocalHashCache(raw: String?): Decoded<List<LocalHashCacheEntry>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        if (raw.length > LocalHashCache.MAX_SERIALIZED_BYTES ||
            ConfigArchive.utf8ByteLengthExceeds(raw, LocalHashCache.MAX_SERIALIZED_BYTES)
        ) {
            return Decoded(emptyList(), ok = false)
        }
        // Fail closed before kotlinx's last-wins decoder can hide duplicate
        // keys or recurse on excessive nesting.
        if (!ConfigArchive.hasUniqueJsonKeys(raw)) {
            return Decoded(emptyList(), ok = false)
        }
        return try {
            val value = json.decodeFromString(
                ListSerializer(LocalHashCacheEntry.serializer()),
                raw,
            )
            if (value.any { !LocalHashCache.isValidEntry(it) }) {
                return Decoded(emptyList(), ok = false)
            }
            Decoded(LocalHashCache.normalize(value), ok = true)
        } catch (_: Exception) {
            Decoded(emptyList(), ok = false)
        }
    }

    /**
     * Encodes the bounded local hash cache. Entries are normalized (invalid
     * dropped, duplicate keys resolved, per-rule/total caps) and, if the JSON
     * still exceeds [LocalHashCache.MAX_SERIALIZED_BYTES] UTF-8 bytes, the
     * oldest entries are dropped deterministically in one newest-first pass
     * (no repeated full-list encodes) so persisted storage stays bounded.
     */
    fun encodeLocalHashCache(value: List<LocalHashCacheEntry>): String =
        encodeLocalHashCacheNormalized(LocalHashCache.normalize(value))

    /** Encoded persisted blob plus the exact entries that survived byte trimming. */
    internal data class EncodedLocalHashCache(
        val raw: String,
        val entries: List<LocalHashCacheEntry>,
    )

    /**
     * Single-pass encoder for an already normalized (unique, valid, sorted
     * oldest-first, capped) list. Measures each entry's exact UTF-8 byte size
     * and keeps the longest newest suffix that fits the byte budget. Returns
     * both the JSON blob and the exact kept entries so callers can seed an
     * in-memory decoded cache that matches persisted bytes (no pre-trim leak).
     */
    internal fun encodeLocalHashCacheNormalizedWithEntries(
        normalized: List<LocalHashCacheEntry>,
    ): EncodedLocalHashCache {
        if (normalized.isEmpty()) return EncodedLocalHashCache("[]", emptyList())
        val entrySerializer = LocalHashCacheEntry.serializer()
        val kept = ArrayDeque<String>()
        var totalBytes = 2 // "[]"
        var firstKeptIndex = normalized.size
        for (index in normalized.indices.reversed()) {
            val encodedEntry = json.encodeToString(entrySerializer, normalized[index])
            val entryBytes = ConfigArchive.utf8ByteLength(encodedEntry)
            val separator = if (kept.isEmpty()) 0 else 1
            if (totalBytes + separator + entryBytes > LocalHashCache.MAX_SERIALIZED_BYTES) {
                break
            }
            kept.addFirst(encodedEntry)
            totalBytes += separator + entryBytes
            firstKeptIndex = index
        }
        if (kept.isEmpty()) return EncodedLocalHashCache("[]", emptyList())
        val raw = buildString(totalBytes) {
            append('[')
            var first = true
            for (entry in kept) {
                if (!first) append(',')
                first = false
                append(entry)
            }
            append(']')
        }
        val entries = normalized.subList(firstKeptIndex, normalized.size).toList()
        return EncodedLocalHashCache(raw, entries)
    }

    internal fun encodeLocalHashCacheNormalized(
        normalized: List<LocalHashCacheEntry>,
    ): String = encodeLocalHashCacheNormalizedWithEntries(normalized).raw

    /**
     * DAV-02 S3 device-local per-rule sync-listing state map (rule id ->
     * canonical JSON produced by [com.webdavsync.sync.SyncListingCodec]).
     * Missing/legacy value decodes to an empty map (`ok=true`); a corrupt or
     * oversize outer blob fails closed to empty with `ok=false`; a corrupt
     * individual rule entry is dropped while other valid rules are preserved
     * with `ok=false` so the Store backs up the raw blob before replacement.
     * The total-byte cap is enforced after canonicalization using the same
     * newest-first deterministic selection as encoding (dropping rules with
     * `ok=false`). Never contains raw URLs/credentials/passphrases (S2
     * identity fields are hashes); excluded from configuration archives and
     * exports.
     */
    fun decodeSyncListingStates(
        raw: String?,
        limits: com.webdavsync.sync.SyncListingStoreLimits =
            com.webdavsync.sync.SyncListingStoreLimits(),
    ): Decoded<Map<String, String>> {
        val decoded = com.webdavsync.sync.SyncListingStoreCodec.decode(raw, limits)
        return Decoded(decoded.states, ok = decoded.ok)
    }

    /**
     * Deterministic bounded encoder for the device-local sync-listing state
     * map: canonicalizes each per-rule state through
     * [com.webdavsync.sync.SyncListingCodec], validates identity/key binding,
     * drops invalid/oversize entries and applies deterministic count/global
     * byte caps (newest token timestamps kept first; ties by rule id). The
     * output is an outer JSON object with sorted rule ids.
     */
    fun encodeSyncListingStates(
        value: Map<String, String>,
        limits: com.webdavsync.sync.SyncListingStoreLimits =
            com.webdavsync.sync.SyncListingStoreLimits(),
    ): String = com.webdavsync.sync.SyncListingStoreCodec.encode(value, limits).raw

    internal fun encodeSyncListingStatesWithResult(
        value: Map<String, String>,
        limits: com.webdavsync.sync.SyncListingStoreLimits =
            com.webdavsync.sync.SyncListingStoreLimits(),
        protectedRuleId: String? = null,
    ): com.webdavsync.sync.SyncListingStatesEncodeResult =
        com.webdavsync.sync.SyncListingStoreCodec.encode(value, limits, protectedRuleId)

    /**
     * Fast path for the Store hot write path: [value] entries were already
     * validated/canonicalized (cached [decodeSyncListingStates] output or
     * [com.webdavsync.sync.SyncListingStoreCodec.canonicalForRule]) and
     * [tokenUpdatedAtMs] supplies their eviction timestamps. Missing metadata
     * falls back to per-entry validation in the codec.
     */
    internal fun encodeSyncListingStatesValidated(
        value: Map<String, String>,
        tokenUpdatedAtMs: Map<String, Long>,
        limits: com.webdavsync.sync.SyncListingStoreLimits =
            com.webdavsync.sync.SyncListingStoreLimits(),
        protectedRuleId: String? = null,
    ): com.webdavsync.sync.SyncListingStatesEncodeResult =
        com.webdavsync.sync.SyncListingStoreCodec.encodeValidated(
            value,
            tokenUpdatedAtMs,
            limits,
            protectedRuleId,
        )

    fun decodeSynced(raw: String?): Decoded<List<SyncedFileRecord>> =
        decode(raw, kotlinx.serialization.builtins.ListSerializer(SyncedFileRecord.serializer()), emptyList())

    /**
     * Decodes server profiles, normalizing the unreleased Phase-1a legacy
     * JSON field `retryCount` (0..10; treated as maximum total attempts) into
     * `maxRequestAttempts` (1..10; 0/1 -> 1, 5 -> 5). Encoding always emits
     * only the current field. v0.6.0 profiles have neither and default to 2.
     * Corrupt non-boolean DAV-13 preset flags (`allowWeakServerEtags`,
     * `disableDepth0Stat`) reject the blob (empty list, ok=false).
     */
    fun decodeProfiles(raw: String?): Decoded<List<ServerProfile>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        return try {
            val element = json.parseToJsonElement(raw)
            // Corrupt non-boolean DAV-13 preset flags must fail the profile
            // decode (fail closed) instead of being coerced/unread.
            if (element is JsonArray && element.any { !hasValidPresetBooleanFields(it) }) {
                return Decoded(emptyList(), ok = false)
            }
            val migrated = when (element) {
                is JsonArray -> JsonArray(element.map(::migrateLegacyProfileElement))
                else -> element
            }
            val value = json.decodeFromJsonElement(ListSerializer(ServerProfile.serializer()), migrated)
            Decoded(value, ok = true)
        } catch (_: Exception) {
            Decoded(emptyList(), ok = false)
        }
    }

    private fun hasValidPresetBooleanFields(element: JsonElement): Boolean {
        if (element !is JsonObject) return true
        for (key in listOf("allowWeakServerEtags", "disableDepth0Stat")) {
            val raw = element[key] ?: continue
            val primitive = raw as? JsonPrimitive ?: return false
            val isBoolean = !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) return false
        }
        return true
    }

    private fun migrateLegacyProfileElement(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val legacy = element["retryCount"] ?: return element
        val copy = element.toMutableMap()
        copy.remove("retryCount")
        if ("maxRequestAttempts" !in copy) {
            val legacyAttempts = (legacy as? JsonPrimitive)?.content?.toIntOrNull()
            if (legacyAttempts != null) {
                copy["maxRequestAttempts"] = JsonPrimitive(legacyAttempts.coerceIn(1, 10))
            }
        }
        return JsonObject(copy)
    }

    /**
     * Decodes folder rules, tolerating/normalizing corrupt or inconsistent
     * AUTO-09 MediaStore source fields without failing the whole rule list:
     * - unknown/non-string `mediaStoreSource` values are dropped (safe SAF
     *   fallback, preserving the rest of the rule);
     * - non-boolean `mediaStoreDedupeByHash` values become the safe default
     *   true (so a corrupt value cannot silently disable dedupe);
     * - a valid MediaStore source with a missing/other MediaStore sentinel is
     *   made consistent using the source sentinel; a source paired with a real
     *   SAF tree URI drops the stray source so the SAF folder wins;
     * - a legacy `mediastore://...` tree URI without a source infers the
     *   matching source;
     * - any remaining invalid/unknown MediaStore sentinel or malformed combo is
     *   rejected fail-closed (`ok=false`, empty list) via
     *   [com.webdavsync.sync.MediaStoreRuleConfig.validate];
     * - a non-boolean `useSyncCollection` (DAV-02 S5 opt-in) fails closed to
     *   the off default false (preserving every other field); missing/legacy
     *   values decode to false unchanged.
     */
    fun decodeRules(raw: String?): Decoded<List<FolderRule>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        return try {
            val element = json.parseToJsonElement(raw)
            val normalized = when (element) {
                is JsonArray -> JsonArray(element.map(::normalizeRuleElement))
                else -> element
            }
            val value = json.decodeFromJsonElement(
                ListSerializer(FolderRule.serializer()),
                normalized,
            )
            // Final fail-closed validation: unknown/malformed MediaStore
            // sentinels (including `mediastore://bogus` with no source) are
            // rejected instead of being loaded as nonsense local trees.
            if (value.any { com.webdavsync.sync.MediaStoreRuleConfig.validate(it) != null }) {
                return Decoded(emptyList(), ok = false)
            }
            Decoded(value, ok = true)
        } catch (_: Exception) {
            Decoded(emptyList(), ok = false)
        }
    }

    private fun normalizeRuleElement(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val copy = element.toMutableMap()
        var changed = false
        fun set(key: String, value: JsonElement) {
            copy[key] = value
            changed = true
        }
        fun remove(key: String) {
            if (copy.remove(key) != null) changed = true
        }

        val rawSource = copy["mediaStoreSource"]
        var source: MediaStoreSource? = null
        if (rawSource != null) {
            val name = (rawSource as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.trim()
                ?.uppercase(java.util.Locale.ROOT)
            source = MediaStoreSource.entries.firstOrNull { it.name == name }
            if (source == null) {
                remove("mediaStoreSource")
            } else if ((rawSource as? JsonPrimitive)?.content != source.name) {
                set("mediaStoreSource", JsonPrimitive(source.name))
            }
        }

        val rawTree = copy["localTreeUri"]
        val treeUri = (rawTree as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (source != null) {
            if (treeUri != source.treeUri) {
                val treeIsMediaSentinel = treeUri != null && MediaStoreSource.fromTreeUri(treeUri) != null
                if (treeUri.isNullOrBlank() || treeIsMediaSentinel) {
                    set("localTreeUri", JsonPrimitive(source.treeUri))
                } else {
                    // A real SAF folder URI conflicts with a stray source: SAF wins.
                    remove("mediaStoreSource")
                    source = null
                }
            }
        } else if (treeUri != null) {
            MediaStoreSource.fromTreeUri(treeUri)?.let { inferred ->
                set("mediaStoreSource", JsonPrimitive(inferred.name))
                if (treeUri != inferred.treeUri) set("localTreeUri", JsonPrimitive(inferred.treeUri))
                source = inferred
            }
        }

        val dedupe = copy["mediaStoreDedupeByHash"]
        if (dedupe != null) {
            val primitive = dedupe as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) set("mediaStoreDedupeByHash", JsonPrimitive(true))
        }

        // DAV-02 S5 RFC 6578 opt-in: corrupt/non-boolean persisted values fail
        // closed to false (default off) while preserving every other rule field.
        val syncCollection = copy["useSyncCollection"]
        if (syncCollection != null) {
            val primitive = syncCollection as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) set("useSyncCollection", JsonPrimitive(false))
        }

        // XFER-04 per-rule bandwidth overrides: blank/null inherits (null);
        // explicit 0 is a valid unlimited override. Corrupt/non-numeric or
        // out-of-range values drop to null (inherit the global profile).
        for (key in listOf(
            "uploadLimitKiBps",
            "downloadLimitKiBps",
            "meteredUploadLimitKiBps",
            "meteredDownloadLimitKiBps",
        )) {
            if (!copy.containsKey(key)) continue
            val raw = copy[key]
            if (raw is kotlinx.serialization.json.JsonNull) continue
            val primitive = raw as? JsonPrimitive
            val parsed = primitive?.takeIf { !it.isString }?.content?.toIntOrNull()
            if (parsed == null || !Bandwidth.isValidKiBps(parsed)) remove(key)
        }

        return if (changed) JsonObject(copy) else element
    }

    /**
     * Decodes settings, tolerating and normalizing the SEC-04 String
     * redaction level and SEC-01 app-lock flags. Unknown/non-string
     * logRedactionLevel values become PATHS (privacy fail-closed, preserving
     * every other setting) instead of failing the whole settings blob.
     * Missing fields keep the legacy defaults (app lock off, redaction NONE,
     * notification content visible).
     *
     * Persisted app-lock timeout values that are non-numeric/overflow or not in
     * [com.webdavsync.sync.AppLockPolicy.ALLOWED_TIMEOUT_SECONDS] are normalized
     * to the safe default 60 on decode so a corrupt/legacy value cannot lock
     * the user out permanently; programmatic invalid values still fail closed
     * in the pure policy until validated/re-saved.
     *
     * If the whole settings JSON is corrupt/unparseable, the fallback keeps
     * notification content hidden (privacy fail-closed) while reporting
     * ok=false so callers can warn and preserve the raw blob.
     */
    fun decodeSettings(raw: String?): Decoded<AppSettings> {
        if (raw == null) return Decoded(AppSettings(), ok = true)
        return try {
            val element = json.parseToJsonElement(raw)
            val migrated = if (element is JsonObject) normalizeSettingsElement(element) else element
            Decoded(json.decodeFromJsonElement(AppSettings.serializer(), migrated), ok = true)
        } catch (_: Exception) {
            Decoded(AppSettings(hideNotificationContent = true), ok = false)
        }
    }

    private fun normalizeSettingsElement(element: JsonObject): JsonObject {
        val copy = element.toMutableMap()
        var changed = false

        val redaction = copy["logRedactionLevel"]
        if (redaction != null) {
            val rawValue = (redaction as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
            val normalized = rawValue?.trim()?.uppercase(java.util.Locale.ROOT)
            val valid = com.webdavsync.sync.LogRedactionLevel.entries.any { it.name == normalized }
            val replacement = if (valid) normalized!! else com.webdavsync.sync.LogRedactionLevel.PATHS.name
            if (rawValue != replacement) {
                copy["logRedactionLevel"] = JsonPrimitive(replacement)
                changed = true
            }
        }

        // Corrupt non-boolean app-lock flags fail closed: enabled=true rather
        // than silently disabling the lock. The lock screen always offers a
        // system security-settings shortcut to establish a device credential;
        // the timeout is normalized below to a valid default so persisted
        // corrupt/out-of-range values cannot cause an unrecoverable fail-closed
        // lockout (the pure policy still fails closed for invalid programmatic
        // values). screen-off flag falls back to false.
        val enabledKey = "appLockEnabled"
        val enabledRaw = copy[enabledKey]
        if (enabledRaw != null) {
            val primitive = enabledRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[enabledKey] = JsonPrimitive(true)
                changed = true
            }
        }
        val timeoutKey = "appLockTimeoutSeconds"
        val timeoutRaw = copy[timeoutKey]
        if (timeoutRaw != null) {
            val primitive = timeoutRaw as? JsonPrimitive
            val parsed = primitive?.takeIf { !it.isString }?.content?.toIntOrNull()
            val allowed = parsed != null &&
                parsed in com.webdavsync.sync.AppLockPolicy.ALLOWED_TIMEOUT_SECONDS
            if (!allowed) {
                copy[timeoutKey] = JsonPrimitive(60)
                changed = true
            }
        }
        val screenOffKey = "appLockOnScreenOff"
        val screenOffRaw = copy[screenOffKey]
        if (screenOffRaw != null) {
            val primitive = screenOffRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[screenOffKey] = JsonPrimitive(false)
                changed = true
            }
        }

        // Notification content privacy fails closed on corrupt non-boolean
        // persisted values so a damaged settings blob cannot silently start
        // leaking rule names/paths into notifications again.
        val hideKey = "hideNotificationContent"
        val hideRaw = copy[hideKey]
        if (hideRaw != null) {
            val primitive = hideRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[hideKey] = JsonPrimitive(true)
                changed = true
            }
        }

        // AUTO-04 plugin opt-in: corrupt/non-boolean persisted values fail
        // closed to false (disabled) so damaged settings never enable the
        // unauthenticated plugin fire surface.
        val pluginKey = "automationPluginsEnabled"
        val pluginRaw = copy[pluginKey]
        if (pluginRaw != null) {
            val primitive = pluginRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[pluginKey] = JsonPrimitive(false)
                changed = true
            }
        }

        // SYNC-01/ARCH-04 local hash cache opt-in: corrupt/non-boolean values
        // fail closed to false (disabled) preserving every other setting.
        val hashCacheKey = "localHashCacheEnabled"
        val hashCacheRaw = copy[hashCacheKey]
        if (hashCacheRaw != null) {
            val primitive = hashCacheRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[hashCacheKey] = JsonPrimitive(false)
                changed = true
            }
        }

        // SYNC-02 remote content verification opt-in: corrupt/non-boolean
        // values fail closed to false (disabled) preserving every other setting.
        val verifyRemoteKey = "verifyRemoteContent"
        val verifyRemoteRaw = copy[verifyRemoteKey]
        if (verifyRemoteRaw != null) {
            val primitive = verifyRemoteRaw as? JsonPrimitive
            val isBoolean = primitive != null && !primitive.isString &&
                (primitive.content == "true" || primitive.content == "false")
            if (!isBoolean) {
                copy[verifyRemoteKey] = JsonPrimitive(false)
                changed = true
            }
        }

        // SYNC-11 safety thresholds: corrupt/missing/out-of-range persisted
        // values normalize to safe defaults instead of failing the whole blob.
        fun normalizeSafetyInt(key: String, default: Int, valid: (Int?) -> Boolean) {
            val raw = copy[key] ?: return
            val primitive = raw as? JsonPrimitive
            val parsed = primitive?.takeIf { !it.isString }?.content?.toIntOrNull()
            if (!valid(parsed)) {
                copy[key] = JsonPrimitive(default)
                changed = true
            }
        }
        normalizeSafetyInt(
            "massDeleteMaxPercent",
            com.webdavsync.sync.SafetyLimits.DEFAULT_MAX_PERCENT,
            com.webdavsync.sync.SafetyLimits::isValidPercent,
        )
        normalizeSafetyInt(
            "massDeleteMaxCount",
            com.webdavsync.sync.SafetyLimits.DEFAULT_MAX_COUNT,
            com.webdavsync.sync.SafetyLimits::isValidCount,
        )
        normalizeSafetyInt(
            "massDeleteMinCountForPercent",
            com.webdavsync.sync.SafetyLimits.DEFAULT_MIN_COUNT_FOR_PERCENT,
            com.webdavsync.sync.SafetyLimits::isValidMinCount,
        )
        // XFER-04 bandwidth limits (KiB/s): corrupt/non-numeric values become
        // 0 (unlimited), negative clamps to 0 and above-max clamps to MAX, so a
        // damaged settings blob never fails to load and never exceeds the
        // supported cap. (Rule overrides normalize invalid values to null.)
        for (key in listOf(
            "uploadLimitKiBps",
            "downloadLimitKiBps",
            "meteredUploadLimitKiBps",
            "meteredDownloadLimitKiBps",
        )) {
            val raw = copy[key] ?: continue
            val primitive = raw as? JsonPrimitive
            val parsed = primitive?.takeIf { !it.isString }?.content?.toIntOrNull()
            val normalized = if (parsed == null) 0 else Bandwidth.normalizeKiBps(parsed)
            if (parsed != normalized) {
                copy[key] = JsonPrimitive(normalized)
                changed = true
            }
        }

        return if (changed) JsonObject(copy) else element
    }

    fun encodeLogs(value: List<SyncLogEntry>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(SyncLogEntry.serializer()))

    fun encodeTransferDiagnostics(value: List<TransferDiagnosticEntry>) =
        encode(
            com.webdavsync.sync.SyncMetrics.normalizeDiagnostics(value),
            kotlinx.serialization.builtins.ListSerializer(TransferDiagnosticEntry.serializer()),
        )

    fun encodeRunMetrics(value: List<SyncRunMetric>) =
        encode(
            com.webdavsync.sync.SyncMetrics.normalizeHistory(value),
            kotlinx.serialization.builtins.ListSerializer(SyncRunMetric.serializer()),
        )

    fun encodeSynced(value: List<SyncedFileRecord>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(SyncedFileRecord.serializer()))

    fun encodeProfiles(value: List<ServerProfile>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(ServerProfile.serializer()))

    fun encodeRules(value: List<FolderRule>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(FolderRule.serializer()))

    fun encodeSettings(value: AppSettings) = encode(value, AppSettings.serializer())
}
