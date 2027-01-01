package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import java.util.TreeMap

/**
 * DAV-02 Slice 3 — pure device-local persistence helpers for
 * [SyncListingState].
 *
 * The persisted representation is an outer JSON object mapping the rule id to
 * the exact canonical per-rule JSON string produced by [SyncListingCodec]
 * (validated through that codec on every read and write; inner state is never
 * trusted without its strict duplicate-key/depth/invariant validation).
 *
 * Limits (all enforced deterministically):
 * - per rule: [SyncListingLimits.MAX_ENCODED_BYTES] (8 MiB) via the S2 codec;
 * - at most [MAX_STATES] (1,000) rules;
 * - at most [MAX_TOTAL_BYTES] (16 MiB) UTF-8 bytes for the outer blob.
 *
 * Encoding drops invalid/oversize entries and, if the global cap is reached,
 * deterministically keeps the newest states (`tokenUpdatedAtMs` descending,
 * ties by rule id) while optionally protecting one rule id (the state being
 * saved/committed). Dropped rules simply fall back to a full PROPFIND on the
 * next sync; no valid rule state can evict a newer one.
 *
 * Decoding fails closed (empty, `ok=false`) for malformed/oversize/duplicate
 * key/too-many-state outer blobs. A single corrupt/unknown-version/oversize
 * per-rule entry is dropped while other valid rules are preserved and
 * `ok=false` is reported so the Store keeps a backup of the raw blob before
 * replacement. No tokens/paths/secrets are ever logged or exposed here.
 */
data class SyncListingStoreLimits(
    val stateLimits: SyncListingLimits = SyncListingLimits(),
    val maxStates: Int = MAX_STATES,
    val maxTotalBytes: Int = MAX_TOTAL_BYTES,
) {
    internal fun clamped(): SyncListingStoreLimits {
        val effectiveState = stateLimits.copy(
            maxEncodedBytes = stateLimits.maxEncodedBytes.coerceIn(1, SyncListingLimits.MAX_ENCODED_BYTES),
        )
        return SyncListingStoreLimits(
            stateLimits = effectiveState,
            maxStates = maxStates.coerceIn(1, MAX_STATES),
            maxTotalBytes = maxTotalBytes.coerceIn(1, MAX_TOTAL_BYTES),
        )
    }

    companion object {
        const val MAX_PER_STATE_BYTES: Int = SyncListingLimits.MAX_ENCODED_BYTES
        const val MAX_STATES: Int = 1_000
        const val MAX_TOTAL_BYTES: Int = 16 * 1024 * 1024
    }
}

/** Result of normalizing/encoding the device-local listing-state map. */
data class SyncListingStatesEncodeResult(
    /** Deterministic outer JSON object (sorted rule ids, canonical S2 state strings). */
    val raw: String,
    /** Canonical encoded state strings retained under the caps. */
    val states: Map<String, String>,
    /** Rule ids dropped because they were invalid/oversize or exceeded caps. */
    val droppedRuleIds: Set<String>,
)

/** Result of strict listing-state decode (valid entries retained). */
data class SyncListingStatesDecoded(
    /** Canonical encoded state strings keyed by rule id (sorted by rule id). */
    val states: Map<String, String>,
    /** False when the outer blob was corrupt or any per-rule entry was dropped. */
    val ok: Boolean,
    /** Corrupt/dropped per-rule ids (never includes raw values). */
    val droppedRuleIds: Set<String> = emptySet(),
)

/** Bounded deterministic outer-map codec for per-rule [SyncListingState]. */
object SyncListingStoreCodec {
    private val json = Json {
        isLenient = false
        allowStructuredMapKeys = false
    }

    private data class Candidate(
        val ruleId: String,
        val tokenUpdatedAtMs: Long,
        val canonical: String,
    )

    /**
     * Deterministically normalizes [states] (canonicalizes every S2 state,
     * validates that identity.ruleId matches the map key, drops invalid
     * entries, applies per-rule/count/total-byte caps). When [protectedRuleId]
     * is non-null it receives selection priority so the state being written is
     * not evicted by other rules.
     */
    fun normalize(
        states: Map<String, String>,
        limits: SyncListingStoreLimits = SyncListingStoreLimits(),
        protectedRuleId: String? = null,
    ): SyncListingStatesNormalized {
        val eff = limits.clamped()
        if (states.isEmpty()) return SyncListingStatesNormalized(emptyMap(), emptySet())
        val candidates = ArrayList<Candidate>(states.size)
        val dropped = LinkedHashSet<String>()
        for ((ruleId, encoded) in states) {
            val decoded = SyncListingCodec.decode(encoded, eff.stateLimits)
            val state = (decoded as? SyncListingDecodeResult.Ok)?.state
            if (state == null || state.identity.ruleId != ruleId) {
                dropped += ruleId
                continue
            }
            val canonical = SyncListingCodec.encode(state, eff.stateLimits)
            if (canonical == null) {
                dropped += ruleId
                continue
            }
            candidates += Candidate(ruleId, state.tokenUpdatedAtMs, canonical)
        }
        if (candidates.isEmpty()) return SyncListingStatesNormalized(emptyMap(), dropped)
        val ordered = candidates.sortedWith(
            compareByDescending<Candidate> { it.ruleId == protectedRuleId }
                .thenByDescending { it.tokenUpdatedAtMs }
                .thenBy { it.ruleId },
        )
        val selected = LinkedHashMap<String, String>()
        var usedBytes = 2L // "{}"
        for (candidate in ordered) {
            if (selected.size >= eff.maxStates) {
                dropped += candidate.ruleId
                continue
            }
            val fragmentBytes = ConfigArchive.utf8ByteLength(
                quote(candidate.ruleId) + ":" + quote(candidate.canonical),
            )
            val separatorBytes = if (selected.isEmpty()) 0 else 1
            if (usedBytes + separatorBytes + fragmentBytes > eff.maxTotalBytes) {
                dropped += candidate.ruleId
                continue
            }
            selected[candidate.ruleId] = candidate.canonical
            usedBytes += separatorBytes + fragmentBytes
        }
        val sorted = TreeMap<String, String>()
        sorted.putAll(selected)
        return SyncListingStatesNormalized(sorted, dropped)
    }

    fun encode(
        states: Map<String, String>,
        limits: SyncListingStoreLimits = SyncListingStoreLimits(),
        protectedRuleId: String? = null,
    ): SyncListingStatesEncodeResult {
        val normalized = normalize(states, limits, protectedRuleId)
        return SyncListingStatesEncodeResult(
            raw = buildRaw(normalized.states),
            states = normalized.states,
            droppedRuleIds = normalized.droppedRuleIds,
        )
    }

    /**
     * Strict bounded decode. `null` is a legacy/missing value (empty,
     * `ok=true`). Malformed/duplicate-key/oversize/wrong-root/too-many-state
     * outer blobs fail closed to empty with `ok=false`. Per-rule corrupt,
     * key-mismatched, unknown-version or oversize entries are dropped while
     * valid other rules are preserved with `ok=false`.
     */
    fun decode(
        raw: String?,
        limits: SyncListingStoreLimits = SyncListingStoreLimits(),
    ): SyncListingStatesDecoded {
        val eff = limits.clamped()
        if (raw == null) return SyncListingStatesDecoded(emptyMap(), ok = true)
        if (raw.length > eff.maxTotalBytes ||
            ConfigArchive.utf8ByteLengthExceeds(raw, eff.maxTotalBytes)
        ) {
            return corruptOuter()
        }
        if (raw.isEmpty() || raw.isBlank()) return corruptOuter()
        if (!ConfigArchive.hasUniqueJsonKeys(raw)) return corruptOuter()
        val element = try {
            json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return corruptOuter()
        }
        if (element !is JsonObject) return corruptOuter()
        if (element.size > eff.maxStates) return corruptOuter()
        val retained = TreeMap<String, String>()
        val dropped = LinkedHashSet<String>()
        for ((ruleId, valueElement) in element) {
            val primitive = valueElement as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                dropped += ruleId
                continue
            }
            val decoded = SyncListingCodec.decode(primitive.content, eff.stateLimits)
            val state = (decoded as? SyncListingDecodeResult.Ok)?.state
            if (state == null || state.identity.ruleId != ruleId) {
                dropped += ruleId
                continue
            }
            val canonical = SyncListingCodec.encode(state, eff.stateLimits)
            if (canonical == null) {
                dropped += ruleId
                continue
            }
            retained[ruleId] = canonical
        }
        val ok = dropped.isEmpty()
        return SyncListingStatesDecoded(retained, ok = ok, droppedRuleIds = dropped)
    }

    /**
     * Validates one per-rule encoded state for storage under [ruleId], bound
     * to [expectedIdentity], and returns its canonical S2 JSON or null.
     */
    fun canonicalForRule(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encoded: String,
        limits: SyncListingStoreLimits = SyncListingStoreLimits(),
    ): String? {
        val eff = limits.clamped()
        val decoded = SyncListingCodec.decode(encoded, eff.stateLimits) as? SyncListingDecodeResult.Ok
            ?: return null
        val state = decoded.state
        if (state.identity.ruleId != ruleId || state.identity != expectedIdentity) return null
        return SyncListingCodec.encode(state, eff.stateLimits)
    }

    private fun buildRaw(states: Map<String, String>): String {
        if (states.isEmpty()) return "{}"
        return buildString {
            append('{')
            var first = true
            for (ruleId in states.keys.sorted()) {
                if (!first) append(',')
                first = false
                append(quote(ruleId))
                append(':')
                append(quote(states.getValue(ruleId)))
            }
            append('}')
        }
    }

    private fun quote(value: String): String = JsonPrimitive(value).toString()

    private fun corruptOuter(): SyncListingStatesDecoded =
        SyncListingStatesDecoded(emptyMap(), ok = false)
}

/** Normalized state map plus dropped rule ids. */
data class SyncListingStatesNormalized(
    val states: Map<String, String>,
    val droppedRuleIds: Set<String>,
)

/**
 * Production binding from a persisted [FolderRule]/[ServerProfile] to the
 * opaque hashed [SyncListingIdentity] used by S2/S3/S5. Account origin,
 * canonical base URL/username account key, local tree and every
 * RuleIdentity/scope field are hashed; raw URLs, usernames, tree URIs,
 * passphrases and ciphertexts are never stored in the listing state.
 */
object SyncListingBinding {
    /**
     * Canonical account origin (`scheme://host[:port]`) of a profile, or null
     * when the profile URL is invalid/contains userinfo.
     */
    fun accountOriginFor(profile: ServerProfile): String? {
        val normalized = WebDavUrl.validateAndNormalize(profile.baseUrl).normalized ?: return null
        val url = normalized.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val origin = url.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
        return SyncListingValidation.normalizeOrigin(origin)
    }

    private fun accountKeyFor(profile: ServerProfile): String? {
        val normalized = WebDavUrl.validateAndNormalize(profile.baseUrl).normalized ?: return null
        val username = profile.username.trim()
        return SyncListingIdentity.hashBinding(
            "listing-account-key",
            listOf(normalized.lowercase(Locale.ROOT), username),
        )
    }

    private fun localTreeFor(rule: FolderRule): String = SyncListingIdentity.hashBinding(
        "listing-local-tree",
        listOf(rule.localTreeUri.trim(), rule.mediaStoreSource?.name.orEmpty()),
    )

    private fun field(label: String, value: String): String =
        "$label:${SyncListingIdentity.hashBinding("listing-identity-field", listOf(label, value))}"

    /**
     * Normalized rule identity/scope fields (RuleIdentity.sameIdentity fields
     * plus mode) hashed with domain separation and bounded to a fixed length.
     */
    fun identityFieldsFor(rule: FolderRule): List<String> {
        fun patternSet(values: List<String>): List<String> =
            values.map { FileFilter.normalizePattern(it) ?: it }.toSortedSet().toList()
        fun extensionSet(values: List<String>): List<String> =
            values.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSortedSet().toList()
        fun listValue(values: List<String>): String =
            values.joinToString("\u001f") { "${it.length}:$it" }
        return listOf(
            field("profile", rule.profileId),
            field("mode", rule.mode.name),
            field("mediaStoreSource", rule.mediaStoreSource?.name.orEmpty()),
            field("includeExtensions", listValue(extensionSet(rule.includeExtensions))),
            field("excludeExtensions", listValue(extensionSet(rule.excludeExtensions))),
            field("includePatterns", listValue(patternSet(rule.includePatterns))),
            field("excludePatterns", listValue(patternSet(rule.excludePatterns))),
            field("includeRegex", rule.includeRegex.orEmpty()),
            field("excludeRegex", rule.excludeRegex.orEmpty()),
            field("minFileSizeBytes", rule.minFileSizeBytes?.toString().orEmpty()),
            field("maxFileSizeBytes", rule.maxFileSizeBytes?.toString().orEmpty()),
            field("modifiedAfterEpochMs", rule.modifiedAfterEpochMs?.toString().orEmpty()),
            field("modifiedBeforeEpochMs", rule.modifiedBeforeEpochMs?.toString().orEmpty()),
            field("recursive", rule.recursive.toString()),
            field("includeHidden", rule.includeHidden.toString()),
            field("encryptionEnabled", rule.encryptionEnabled.toString()),
            field("encryptFilenames", rule.encryptFilenames.toString()),
            field("padEncryptedSizes", rule.padEncryptedSizes.toString()),
            field("encryptFolderNames", rule.encryptFolderNames.toString()),
            field("encryptedPassphrase", rule.encryptedPassphrase),
        )
    }

    /**
     * Builds the current bound identity for [rule] on [profile]; returns null
     * when the profile is missing/mismatched, the URL/rule binding is invalid,
     * or identity construction rejects invalid inputs.
     */
    fun identityFor(rule: FolderRule, profile: ServerProfile?): SyncListingIdentity? {
        if (profile == null || profile.id != rule.profileId) return null
        val origin = accountOriginFor(profile) ?: return null
        val accountKey = accountKeyFor(profile) ?: return null
        val remoteRoot = WebDavPaths.normalizeRemotePath(rule.remotePath)
        return try {
            SyncListingIdentity.create(
                ruleId = rule.id,
                profileId = rule.profileId,
                accountOrigin = origin,
                localTree = localTreeFor(rule),
                remoteRoot = remoteRoot,
                identityFields = identityFieldsFor(rule),
                accountBinding = accountKey,
            )
        } catch (_: Exception) {
            null
        }
    }
}
