package com.webdavsync.data

import kotlinx.serialization.KSerializer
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

    fun decodeSynced(raw: String?): Decoded<List<SyncedFileRecord>> =
        decode(raw, kotlinx.serialization.builtins.ListSerializer(SyncedFileRecord.serializer()), emptyList())

    /**
     * Decodes server profiles, normalizing the unreleased Phase-1a legacy
     * JSON field `retryCount` (0..10; treated as maximum total attempts) into
     * `maxRequestAttempts` (1..10; 0/1 -> 1, 5 -> 5). Encoding always emits
     * only the current field. v0.6.0 profiles have neither and default to 2.
     */
    fun decodeProfiles(raw: String?): Decoded<List<ServerProfile>> {
        if (raw == null) return Decoded(emptyList(), ok = true)
        return try {
            val element = json.parseToJsonElement(raw)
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

    fun decodeRules(raw: String?): Decoded<List<FolderRule>> =
        decode(raw, kotlinx.serialization.builtins.ListSerializer(FolderRule.serializer()), emptyList())

    fun decodeSettings(raw: String?): Decoded<AppSettings> =
        decode(raw, AppSettings.serializer(), AppSettings())

    fun encodeLogs(value: List<SyncLogEntry>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(SyncLogEntry.serializer()))

    fun encodeSynced(value: List<SyncedFileRecord>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(SyncedFileRecord.serializer()))

    fun encodeProfiles(value: List<ServerProfile>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(ServerProfile.serializer()))

    fun encodeRules(value: List<FolderRule>) =
        encode(value, kotlinx.serialization.builtins.ListSerializer(FolderRule.serializer()))

    fun encodeSettings(value: AppSettings) = encode(value, AppSettings.serializer())
}
