package com.webdavsync.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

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

    fun decodeProfiles(raw: String?): Decoded<List<ServerProfile>> =
        decode(raw, kotlinx.serialization.builtins.ListSerializer(ServerProfile.serializer()), emptyList())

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
