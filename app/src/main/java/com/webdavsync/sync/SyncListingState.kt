package com.webdavsync.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.TreeMap

/**
 * DAV-02 Slice 2 — pure device-local sync-listing state, strict bounded
 * codec, delta reconciliation, removal-confirmation tracking, truncation
 * paging and token/staleness policy. No Android, network, filesystem or
 * persistence code lives here; every function is deterministic and takes an
 * injectable `nowMs` (no global wall clock).
 *
 * ## Scope / contract
 * - The snapshot is a **raw remote listing relative to the rule root**
 *   (descendant files and collections; the rule-root self collection is
 *   never stored). It carries the metadata the existing recursive PROPFIND
 *   listing needs: relative path, collection flag, size (`-1` = unknown,
 *   never treated as 0), parsed/raw last-modified, ETag, checksum and
 *   `checksumMalformed`. [toRemoteListingView] reconstructs an engine
 *   `RemoteListing`-equivalent view (`files`, `remotePaths`, `remoteDirs`)
 *   for the identity path mapping. S5 must apply the existing rule filters,
 *   reserved-name handling and encrypted-name decryption to the snapshot
 *   entries exactly as it does to PROPFIND entries before planning.
 * - Snapshot state is bound to a [SyncListingIdentity] (rule id, profile id,
 *   account-origin hash, local-tree hash, remote root and an identity
 *   fingerprint over the caller-supplied rule-identity fields). Nothing in
 *   the state stores raw origin/local-tree/passphrase strings.
 * - A persisted state is only valid with a validated opaque sync token
 *   ([SyncCollection.validateSyncToken]) and a complete snapshot. Tokens are
 *   never logged, interpreted or ordered; only exact equality is meaningful.
 * - Callers MUST persist the returned state/token only when
 *   [SyncListingResult.commitAllowed] is true and only atomically with the
 *   synced-record merge/after safety checks (S3/S5). This module never
 *   persists anything and never synthesises remote or local deletes.
 *
 * ## Merge rules
 * - Only a complete, valid incremental response (`ok && complete`, valid
 *   token, no fallback/unsupported traversal/truncation) can update state.
 * - Truncated pages must go through [beginIncrementalPaging] /
 *   [applyIncrementalPages]; the token/state is finalized only when a
 *   complete page is received. Any failed page discards the in-progress
 *   merge. Repeating the exact same token with entries already in the
 *   snapshot is an idempotent no-op; returning the same token with different
 *   changes, or no token, fails closed ([SyncListingErrorCode.TOKEN_NOT_ADVANCED]).
 * - Initial (`initialSync=true`) REPORT responses are never accepted as an
 *   authoritative baseline: seed a baseline from a token-first full PROPFIND
 *   listing with [baselineFromFullListing]. Initial responses containing
 *   removals are rejected explicitly.
 * - A changed entry with `propsUnavailable` cannot be merged safely (unknown
 *   size/type/ETag) and fails closed to a full reconciliation.
 * - Any 404 removal in a complete incremental report is NOT applied here.
 *   [applyIncremental] returns [SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED]
 *   with pending markers (without expanding a removed collection's
 *   descendants or touching the snapshot); the caller must run a full
 *   PROPFIND and commit the authoritative result via
 *   [confirmRemovalsWithFullListing] / [finishFullReconcile].
 * - Changed entries are merge-safe for file/dir transitions and hierarchy:
 *   duplicates, response ancestor/descendant contradictions, missing parent
 *   collections and dir->file transitions with existing descendants fail
 *   closed; all untrusted input yields structured results and never throws.
 *
 * ## Trust boundaries (S5 adapter responsibilities)
 * - **Parsed responses**: [SyncListingMergeContext] / [applyIncremental] trust
 *   that [SyncCollectionResponse] was produced by the S1 parser
 *   ([SyncCollection]). Entry `href` values are only checked for length and
 *   control characters; they are NOT cross-checked against `requestPath`,
 *   the expected origin or `relativePath` (the merge uses `relativePath`
 *   only). S5 MUST NOT pass hand-built responses that bypass S1 href/root
 *   validation.
 * - **Request path**: `requestPath` is syntax-validated only; it is not bound
 *   to the rule root or the identity's `remoteRoot`. S5 must pass the
 *   decoded, rule-root-bound path validated against the request target.
 * - **Optional guards**: `origin`, `expectedIdentity`, `syncLevel`,
 *   `expectedRequestToken` (and the `accountBinding` input used to build the
 *   identity) are opt-in context checks. Omitting one disables that check;
 *   the S5 adapter MUST pass all of them (including `expectedRequestToken`
 *   compared against the stored state token, not the token sent in the
 *   request, and `initialSync = true` for an empty-token initial REPORT).
 *   Explicit incorrect values fail closed as documented on
 *   [SyncListingMergeContext].
 * - **Token-first full listings**: [baselineFromFullListing],
 *   [finishFullReconcile] and [confirmRemovalsWithFullListing] trust the
 *   caller-supplied token and complete listing. S5 must fetch the sync token
 *   BEFORE the full PROPFIND and pass an authoritative, complete listing
 *   captured for that token; this module cannot prove token-first ordering,
 *   listing completeness or that the listing matches the token.
 *
 * ## Limits / follow-ups for S3/S5
 * - S3 stores the encoded state outside ConfigArchive (no tokens/snapshots
 *   in backups/imports) and clears it on rule deletion/profile account
 *   change/identity change/import, and commits token+snapshot atomically
 *   only after the record merge and safety checks (or discards/keeps the old
 *   state on failure so the old token replays). Disabling/re-enabling a rule
 *   retains the bounded state (staleness policy still forces a full listing
 *   after 24h / 50 reports / 7d) while late writes are rejected as long as
 *   the rule is disabled; DAV-02 S5/S6 implements explicit toggle-off
 *   clearing: the Store clears device-local listing state on any toggle
 *   while keeping synced records/baselines, and the S6 rule UI exposes the
 *   per-rule opt-in (default off).
 * - S5 consumes [SyncListingPolicy.evaluateIncremental] before issuing an
 *   incremental REPORT, [SyncListingPolicy.httpFallbackReason] for HTTP
 *   errors (non-token 403/401/429/5xx must stay normal errors), the pager for
 *   507-truncated 207 pages, and [SyncListingPolicy.needsRemovalConfirmation]
 *   / the removal-confirmation result to force a full-probe confirmation.
 * - This module intentionally cannot order two opaque tokens; an older token
 *   different from the current one cannot be detected locally. Periodic full
 *   reconciliation (24h / 50 reports / 7d token age) bounds that risk, and
 *   clock rollback fails closed to a full reconciliation.
 */
@Serializable
data class SyncListingChecksum(
    /** Canonical [ChecksumAlgorithm.id]: `md5`, `sha-256` or `sha-512`. */
    val algorithm: String,
    /** Lower-case hex digest of the exact expected length. */
    val hexDigest: String,
) {
    fun toServerChecksum(): ServerChecksum? {
        val alg = ChecksumAlgorithm.fromToken(algorithm) ?: return null
        if (algorithm != alg.id) return null
        if (hexDigest.length != alg.hexLength) return null
        if (hexDigest.any { it !in "0123456789abcdef" }) return null
        return ServerChecksum(alg, hexDigest)
    }

    companion object {
        fun fromServerChecksum(checksum: ServerChecksum): SyncListingChecksum? {
            val candidate = SyncListingChecksum(checksum.algorithm.id, checksum.hexDigest)
            return candidate.takeIf { it.toServerChecksum() != null }
        }
    }
}

/**
 * One snapshot entry relative to the rule root (never the root itself).
 * [size] is `-1` when unknown, matching [RemoteEntry]/[PropfindEntry];
 * negative values below `-1` are rejected.
 *
 * [lastModifiedEpochMs] may be negative for valid pre-1970 HTTP dates
 * (matching [PropfindParser.parseHttpDate]); [lastModifiedRaw] is validated
 * only for length/control characters and is not cross-checked against the
 * parsed epoch.
 */
@Serializable
data class SyncListingEntry(
    val relativePath: String,
    val isCollection: Boolean,
    val size: Long,
    val etag: String? = null,
    val lastModifiedEpochMs: Long? = null,
    val lastModifiedRaw: String? = null,
    val checksum: SyncListingChecksum? = null,
    val checksumMalformed: Boolean = false,
) {
    val isDirectory: Boolean get() = isCollection
    val fileName: String get() = relativePath.trimEnd('/').substringAfterLast('/')
}

/**
 * Rule/account/local-tree binding for one device-local listing snapshot.
 * Hashes are lower-case SHA-256 hex with domain-separated, length-prefixed
 * inputs; raw secrets/URIs are not stored.
 */
@Serializable
data class SyncListingIdentity(
    val ruleId: String,
    val profileId: String,
    /** Hash of profile/account identity (profile id, canonical origin and optional caller account binding). */
    val accountBindingHash: String,
    /** Hash of the normalized profile origin (`https://host:port`). */
    val accountOriginHash: String,
    /** Hash binding the rule's local tree/media source to the rule. */
    val localTreeHash: String,
    /** Normalized remote root relative to the account root (`""` = account root). */
    val remoteRoot: String,
    /** Hash of the caller-supplied normalized `RuleIdentity.sameIdentity` fields + remote root. */
    val identityFingerprint: String,
) {
    companion object {
        /**
         * Builds a bound identity. [accountOrigin] is normalized to
         * `scheme://host:port` (null = absent) and hashed; [accountBinding]
         * is an optional caller-supplied account identifier (for example a
         * profile username/account key) that is hashed into
         * `accountBindingHash` and never stored raw; [localTree] and
         * [identityFields] are hashed with domain separation. Trusted
         * construction validates programmer inputs with
         * `IllegalArgumentException`; decoded state is validated separately
         * and never throws.
         */
        fun create(
            ruleId: String,
            profileId: String,
            accountOrigin: String?,
            localTree: String,
            remoteRoot: String,
            identityFields: List<String>,
            accountBinding: String? = null,
        ): SyncListingIdentity {
            require(validateRuleIdPart(ruleId, SyncListingLimits.MAX_RULE_ID_CHARS) == null) {
                "invalid ruleId"
            }
            require(validateRuleIdPart(profileId, SyncListingLimits.MAX_RULE_ID_CHARS) == null) {
                "invalid profileId"
            }
            val canonicalOrigin = accountOrigin?.let { raw ->
                SyncListingValidation.normalizeOrigin(raw)
                    ?: throw IllegalArgumentException("invalid account origin")
            }
            require(identityFields.size <= SyncListingLimits.MAX_IDENTITY_FIELDS) {
                "too many identity fields"
            }
            require(identityFields.all {
                it.length <= SyncListingLimits.MAX_IDENTITY_FIELD_CHARS
            }) { "identity field is too long" }
            require(accountBinding == null || accountBinding.length <= SyncListingLimits.MAX_IDENTITY_FIELD_CHARS) {
                "account binding is too long"
            }
            require(validatePathOrRoot(remoteRoot, SyncListingLimits()) == null) {
                "invalid remote root"
            }
            return SyncListingIdentity(
                ruleId = ruleId,
                profileId = profileId,
                accountBindingHash = hashBinding(
                    "account-binding",
                    listOf(profileId, canonicalOrigin ?: "", accountBinding ?: ""),
                ),
                accountOriginHash = SyncListingValidation.originHash(canonicalOrigin),
                localTreeHash = hashBinding("local-tree", listOf(localTree)),
                remoteRoot = remoteRoot,
                identityFingerprint = hashBinding("rule-identity", listOf(remoteRoot) + identityFields),
            )
        }

        /** Deterministic domain-separated SHA-256 over length-prefixed UTF-8 parts. */
        fun hashBinding(label: String, parts: List<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val labelBytes = label.toByteArray(Charsets.UTF_8)
            digest.update(labelBytes)
            digest.update(0)
            for (part in parts) {
                val bytes = part.toByteArray(Charsets.UTF_8)
                val len = bytes.size
                digest.update((len ushr 24).toByte())
                digest.update((len ushr 16).toByte())
                digest.update((len ushr 8).toByte())
                digest.update(len.toByte())
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { byte ->
                val value = byte.toInt() and 0xFF
                val hex = "0123456789abcdef"
                "${hex[value ushr 4]}${hex[value and 0x0F]}"
            }
        }

        private fun validateRuleIdPart(value: String, maxChars: Int): SyncListingErrorCode? =
            SyncListingValidation.validateIdPart(value, maxChars)

        private fun validatePathOrRoot(path: String, limits: SyncListingLimits): SyncListingErrorCode? =
            SyncListingValidation.validateRemoteRoot(path, limits)
    }
}

/**
 * Complete device-local per-rule listing snapshot. [entries] is kept
 * canonical (sorted by [SyncListingEntry.relativePath]) on encode/decode and
 * after every merge. [stateVersion] is [CURRENT_VERSION]; unknown versions
 * are rejected on decode (full PROPFIND fallback), while unknown JSON fields
 * are ignored for forward compatibility.
 */
@Serializable
data class SyncListingState(
    val stateVersion: Int,
    val identity: SyncListingIdentity,
    val syncToken: String,
    /** `"1"` or `"infinite"` (matches [SyncLevel.value]). */
    val syncLevel: String,
    val entries: List<SyncListingEntry>,
    val lastFullReconcileAtMs: Long,
    val incrementalReportsSinceFull: Int,
    val tokenUpdatedAtMs: Long,
) {
    companion object {
        const val CURRENT_VERSION: Int = 1
    }
}

/**
 * Safety bounds for state, codec, entries, paging and merge. Public values
 * can only tighten the hard limits (see [clamped]).
 */
data class SyncListingLimits(
    val maxEntries: Int = MAX_ENTRIES,
    val maxFiles: Int = MAX_FILES,
    val maxPathChars: Int = MAX_PATH_CHARS,
    val maxHrefChars: Int = MAX_HREF_CHARS,
    val maxEtagChars: Int = MAX_ETAG_CHARS,
    val maxLastModifiedRawChars: Int = MAX_LAST_MODIFIED_RAW_CHARS,
    val maxTokenChars: Int = SyncCollection.MAX_SYNC_TOKEN_CHARS,
    val maxEncodedBytes: Int = MAX_ENCODED_BYTES,
    val maxDepth: Int = MAX_DEPTH,
    val maxPages: Int = MAX_PAGES,
    val maxJsonDepth: Int = MAX_JSON_DEPTH,
) {
    internal fun clamped(): SyncListingLimits = SyncListingLimits(
        maxEntries = maxEntries.coerceIn(1, MAX_ENTRIES),
        maxFiles = maxFiles.coerceIn(1, MAX_FILES),
        maxPathChars = maxPathChars.coerceIn(1, MAX_PATH_CHARS),
        maxHrefChars = maxHrefChars.coerceIn(1, MAX_HREF_CHARS),
        maxEtagChars = maxEtagChars.coerceIn(1, MAX_ETAG_CHARS),
        maxLastModifiedRawChars = maxLastModifiedRawChars.coerceIn(1, MAX_LAST_MODIFIED_RAW_CHARS),
        maxTokenChars = maxTokenChars.coerceIn(1, SyncCollection.MAX_SYNC_TOKEN_CHARS),
        maxEncodedBytes = maxEncodedBytes.coerceIn(1, MAX_ENCODED_BYTES),
        maxDepth = maxDepth.coerceIn(1, MAX_DEPTH),
        maxPages = maxPages.coerceIn(1, MAX_PAGES),
        maxJsonDepth = maxJsonDepth.coerceIn(1, MAX_JSON_DEPTH),
    )

    companion object {
        /** Matches the engine's remote file count limit. */
        const val MAX_ENTRIES: Int = 100_000
        const val MAX_FILES: Int = 100_000
        /** Matches [SyncCollection.MAX_HREF_CHARS]. */
        const val MAX_PATH_CHARS: Int = 4096
        const val MAX_HREF_CHARS: Int = 4096
        const val MAX_ETAG_CHARS: Int = 1024
        const val MAX_LAST_MODIFIED_RAW_CHARS: Int = 128
        /** Matches the WebDAV response-body cap. */
        const val MAX_ENCODED_BYTES: Int = 8 * 1024 * 1024
        /** Matches the engine's maximum remote folder depth. */
        const val MAX_DEPTH: Int = 32
        /** Bounded truncation paging (RFC 6578 §3.6 / §3.10). */
        const val MAX_PAGES: Int = 100
        const val MAX_JSON_DEPTH: Int = 32
        const val MAX_RULE_ID_CHARS: Int = 256
        const val MAX_IDENTITY_FIELDS: Int = 64
        const val MAX_IDENTITY_FIELD_CHARS: Int = 8192
    }
}

/** Static error allowlist; messages are bounded static text and never echo raw tokens/paths. */
enum class SyncListingErrorCode {
    INVALID_STATE,
    UNSUPPORTED_STATE_VERSION,
    INVALID_IDENTITY,
    IDENTITY_MISMATCH,
    ORIGIN_MISMATCH,
    INVALID_REQUEST_PATH,
    INVALID_ORIGIN,
    INVALID_TIMESTAMP,
    CLOCK_ROLLBACK,
    INVALID_SYNC_TOKEN,
    MISSING_SYNC_TOKEN,
    INVALID_SYNC_LEVEL,
    INVALID_ENTRY,
    INVALID_PATH,
    PROPS_UNAVAILABLE,
    DUPLICATE_PATH,
    CONTRADICTORY_HREF,
    HIERARCHY_CONFLICT,
    TOO_MANY_ENTRIES,
    SNAPSHOT_TOO_LARGE,
    RESPONSE_REQUIRES_FALLBACK,
    TRUNCATED_REQUIRES_PAGING,
    INCOMPLETE_PAGING,
    PAGING_NO_PROGRESS,
    INITIAL_SYNC_REMOVED,
    INITIAL_SYNC_REQUIRES_BASELINE,
    REMOVAL_CONFIRMATION_REQUIRED,
    TOKEN_NOT_ADVANCED,
    TOKEN_MISMATCH,
    SYNC_LEVEL_MISMATCH,
    LIMIT_EXCEEDED,
    MISSING_STATE,
    EMPTY_STATE,
    INVALID_JSON,
    DUPLICATE_JSON_KEY,
    JSON_DEPTH_EXCEEDED;

    val defaultMessage: String
        get() = when (this) {
            INVALID_STATE -> "sync listing state is invalid"
            UNSUPPORTED_STATE_VERSION -> "unsupported sync listing state version"
            INVALID_IDENTITY -> "sync listing identity binding is invalid"
            IDENTITY_MISMATCH -> "sync listing state belongs to a different rule/identity"
            ORIGIN_MISMATCH -> "sync listing state origin does not match the expected origin"
            INVALID_REQUEST_PATH -> "invalid sync collection request path"
            INVALID_ORIGIN -> "invalid expected origin"
            INVALID_TIMESTAMP -> "invalid timestamp"
            CLOCK_ROLLBACK -> "wall clock moved backwards relative to stored listing state"
            INVALID_SYNC_TOKEN -> "invalid sync token"
            MISSING_SYNC_TOKEN -> "missing sync token"
            INVALID_SYNC_LEVEL -> "invalid sync level"
            INVALID_ENTRY -> "invalid listing entry metadata"
            INVALID_PATH -> "unsafe or non-normalized listing path"
            PROPS_UNAVAILABLE -> "changed member properties unavailable; full listing required"
            DUPLICATE_PATH -> "duplicate listing path"
            CONTRADICTORY_HREF -> "contradictory changed/removed listing entries"
            HIERARCHY_CONFLICT -> "listing hierarchy conflict"
            TOO_MANY_ENTRIES -> "listing entry limit exceeded"
            SNAPSHOT_TOO_LARGE -> "encoded listing state exceeds size limit"
            RESPONSE_REQUIRES_FALLBACK -> "sync collection response requires a full listing fallback"
            TRUNCATED_REQUIRES_PAGING -> "truncated sync collection page requires paging"
            INCOMPLETE_PAGING -> "truncated sync collection pages did not complete"
            PAGING_NO_PROGRESS -> "truncated sync collection paging made no token progress"
            INITIAL_SYNC_REMOVED -> "initial sync report must not contain removals"
            INITIAL_SYNC_REQUIRES_BASELINE -> "initial sync report is not an authoritative baseline"
            REMOVAL_CONFIRMATION_REQUIRED -> "removed members require full listing confirmation"
            TOKEN_NOT_ADVANCED -> "sync token did not advance for changed entries"
            TOKEN_MISMATCH -> "request token does not match stored sync token"
            SYNC_LEVEL_MISMATCH -> "sync level does not match stored listing state"
            LIMIT_EXCEEDED -> "sync listing processing limit exceeded"
            MISSING_STATE -> "sync listing state is missing"
            EMPTY_STATE -> "sync listing state is empty"
            INVALID_JSON -> "sync listing state JSON is malformed"
            DUPLICATE_JSON_KEY -> "sync listing state JSON contains duplicate object keys"
            JSON_DEPTH_EXCEEDED -> "sync listing state JSON nesting is too deep"
        }
}

data class SyncListingError(
    val code: SyncListingErrorCode,
    val message: String = code.defaultMessage,
)

enum class SyncListingOutcome {
    /** Valid complete delta applied; [SyncListingResult.state] is the new state. */
    APPLIED,
    /** Idempotent replay anchored on the already-current token; state is unchanged. */
    NO_OP,
    /** A removal was reported; full PROPFIND confirmation is required before planning/committing. */
    REMOVAL_CONFIRMATION_REQUIRED,
    /** Fail closed and run a full PROPFIND reconciliation. */
    FALLBACK_REQUIRED,
    /** Invalid caller input/state; nothing applied. */
    REJECTED,
}

/** Marker for one reported removal awaiting authoritative full-listing confirmation. */
data class SyncListingPendingRemoval(
    val relativePath: String,
    val snapshotPresent: Boolean = false,
    val snapshotIsCollection: Boolean = false,
    val hasSnapshotDescendants: Boolean = false,
)

/**
 * Structured reconciliation result. [commitAllowed] is true only for
 * [SyncListingOutcome.APPLIED] and [SyncListingOutcome.NO_OP] (the latter
 * leaves the valid state unchanged). Failures carry a bounded static error.
 */
data class SyncListingResult(
    val outcome: SyncListingOutcome,
    val state: SyncListingState? = null,
    val error: SyncListingError? = null,
    val commitAllowed: Boolean = false,
    val requiresFullReconcile: Boolean = false,
    val requiresRemovalConfirmation: Boolean = false,
    val pendingRemovals: List<SyncListingPendingRemoval> = emptyList(),
    val appliedChangedCount: Int = 0,
    val idempotentNoOp: Boolean = false,
) {
    val ok: Boolean get() = outcome == SyncListingOutcome.APPLIED || outcome == SyncListingOutcome.NO_OP
    val complete: Boolean get() = ok && commitAllowed
}

/**
 * Injectable per-merge context (no global wall clock).
 *
 * Optional guard fields (`origin`, `expectedIdentity`, `syncLevel`,
 * `expectedRequestToken`) are fail-closed when supplied but are skipped when
 * null; the S5 adapter MUST pass all of them. [expectedRequestToken] is the
 * token the caller expected to be stored in [SyncListingState] (and actually
 * sent in the REPORT request), compared against the stored state token, not
 * against the response token. [initialSync] MUST be true for an empty-token
 * initial REPORT; the merge still never accepts it as an authoritative
 * baseline.
 *
 * [requestPath] is syntax-validated only (not bound to the rule root or
 * identity remote root); the caller MUST pass the decoded rule-root-bound
 * request path already validated against the rule target.
 */
data class SyncListingMergeContext(
    val nowMs: Long,
    /** Decoded absolute REPORT request path (syntax validated only; caller must root-bind it). */
    val requestPath: String,
    /** Expected normalized/raw origin; when present must match the identity's origin binding. */
    val origin: String? = null,
    /** True for an initial empty-token REPORT; never accepted as an authoritative baseline. */
    val initialSync: Boolean = false,
    /** Current rule sync level; when present must match the stored level. */
    val syncLevel: SyncLevel? = null,
    /** Caller's requested previous token (the token sent in the REPORT); when present must equal the stored state token. */
    val expectedRequestToken: String? = null,
    /** Current expected identity; when present must equal the stored identity and account binding. */
    val expectedIdentity: SyncListingIdentity? = null,
    val limits: SyncListingLimits = SyncListingLimits(),
)

/** Engine `RemoteListing`-equivalent projection (raw identity path mapping). */
data class SyncListingView(
    val files: List<RemoteEntry>,
    /** logical relative path -> actual remote path (raw identity for S5 to remap when encrypted). */
    val remotePaths: Map<String, String>,
    /** logical directory relative path ("" = root) -> actual remote directory path. */
    val remoteDirs: Map<String, String>,
    val malformedChecksumFiles: Int,
)

/** Encode/decode result for persisted listing state. */
sealed interface SyncListingDecodeResult {
    val ok: Boolean
    data class Ok(val state: SyncListingState) : SyncListingDecodeResult {
        override val ok: Boolean get() = true
    }
    data class Failure(val error: SyncListingError) : SyncListingDecodeResult {
        override val ok: Boolean get() = false
    }
}

/** Reconstruct the engine `RemoteListing`-equivalent raw view (no filters/decryption). */
fun SyncListingState.toRemoteListingView(): SyncListingView {
    val sorted = entries.sortedBy { it.relativePath }
    val files = ArrayList<RemoteEntry>()
    val remotePaths = LinkedHashMap<String, String>()
    val remoteDirs = LinkedHashMap<String, String>()
    remoteDirs[""] = ""
    var malformed = 0
    for (entry in sorted) {
        if (entry.isCollection) {
            remoteDirs[entry.relativePath] = entry.relativePath
        } else {
            files += RemoteEntry(
                relativePath = entry.relativePath,
                size = entry.size,
                lastModifiedMs = entry.lastModifiedEpochMs ?: 0L,
                etag = entry.etag,
                checksum = entry.checksum?.toServerChecksum(),
            )
            remotePaths[entry.relativePath] = entry.relativePath
        }
        // Engine parity: malformed checksum notices count non-collection files only.
        if (!entry.isCollection && entry.checksumMalformed) malformed++
    }
    return SyncListingView(files, remotePaths, remoteDirs, malformed)
}

/** Deterministic bounded JSON codec (strict validation, tolerant of unknown future fields). */
object SyncListingCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        allowStructuredMapKeys = false
        isLenient = false
    }

    /**
     * Canonical deterministic JSON (entries sorted by path, defaults/null
     * emitted, fixed field order). Returns null when [state] violates
     * invariants or exceeds [limits] (including encoded byte cap).
     */
    fun encode(state: SyncListingState, limits: SyncListingLimits = SyncListingLimits()): String? {
        val eff = limits.clamped()
        if (validateSyncListingState(state, eff) != null) return null
        val canonical = state.copy(entries = state.entries.sortedBy { it.relativePath })
        val encoded = try {
            json.encodeToString(SyncListingState.serializer(), canonical)
        } catch (_: Exception) {
            return null
        }
        if (encoded.length > eff.maxEncodedBytes) return null
        if (encoded.toByteArray(Charsets.UTF_8).size > eff.maxEncodedBytes) return null
        return encoded
    }

    /**
     * Strict bounded decode: size/UTF-8 cap, duplicate-key and nesting-depth
     * rejection, strict JSON grammar, required fields, current state version
     * and all state invariants (identity hashes, token, paths, hierarchy,
     * duplicates, caps). Never throws for untrusted input.
     */
    fun decode(raw: String?, limits: SyncListingLimits = SyncListingLimits()): SyncListingDecodeResult {
        val eff = limits.clamped()
        if (raw == null) return failure(SyncListingErrorCode.MISSING_STATE)
        if (raw.isEmpty() || raw.isBlank()) return failure(SyncListingErrorCode.EMPTY_STATE)
        if (raw.length > eff.maxEncodedBytes) return failure(SyncListingErrorCode.SNAPSHOT_TOO_LARGE)
        val bytes = try {
            raw.toByteArray(Charsets.UTF_8).size
        } catch (_: Exception) {
            return failure(SyncListingErrorCode.INVALID_JSON)
        }
        if (bytes > eff.maxEncodedBytes) return failure(SyncListingErrorCode.SNAPSHOT_TOO_LARGE)
        scanJson(raw, eff.maxJsonDepth)?.let { return failure(it) }
        val decoded = try {
            json.decodeFromString(SyncListingState.serializer(), raw)
        } catch (_: Exception) {
            return failure(SyncListingErrorCode.INVALID_JSON)
        }
        val canonical = decoded.copy(entries = decoded.entries.sortedBy { it.relativePath })
        validateSyncListingState(canonical, eff)?.let { return SyncListingDecodeResult.Failure(it) }
        return SyncListingDecodeResult.Ok(canonical)
    }

    fun decodeOrNull(raw: String?, limits: SyncListingLimits = SyncListingLimits()): SyncListingState? =
        (decode(raw, limits) as? SyncListingDecodeResult.Ok)?.state

    private fun failure(code: SyncListingErrorCode): SyncListingDecodeResult.Failure =
        SyncListingDecodeResult.Failure(SyncListingError(code))

    /**
     * Linear lexical JSON check: rejects duplicate object keys (including
     * escaped-equivalent spellings), invalid strings/escapes and excessive
     * nesting depth before kotlinx.serialization builds any tree. Full
     * grammar validation is then done by the strict JSON decoder.
     */
    private fun scanJson(raw: String, maxDepth: Int): SyncListingErrorCode? {
        val scanner = JsonDuplicateKeyScanner(raw, maxDepth)
        return try {
            scanner.parseDocument()
            null
        } catch (e: JsonScanException) {
            e.code
        } catch (_: RuntimeException) {
            SyncListingErrorCode.INVALID_JSON
        }
    }
}

private class JsonScanException(val code: SyncListingErrorCode) : RuntimeException()

private class JsonDuplicateKeyScanner(private val s: String, private val maxDepth: Int) {
    private var i = 0

    fun parseDocument() {
        skipWs()
        parseValue(0)
        skipWs()
        if (i != s.length) fail(SyncListingErrorCode.INVALID_JSON)
    }

    private fun fail(code: SyncListingErrorCode): Nothing = throw JsonScanException(code)

    private fun skipWs() {
        while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\r' || s[i] == '\n')) i++
    }

    private fun parseValue(depth: Int) {
        skipWs()
        if (i >= s.length) fail(SyncListingErrorCode.INVALID_JSON)
        when (val ch = s[i]) {
            '{' -> parseObject(depth + 1)
            '[' -> parseArray(depth + 1)
            '"' -> parseString()
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            else -> if (ch == '-' || ch in '0'..'9') parseNumber() else fail(SyncListingErrorCode.INVALID_JSON)
        }
    }

    private fun parseObject(depth: Int) {
        if (depth > maxDepth) fail(SyncListingErrorCode.JSON_DEPTH_EXCEEDED)
        i++ // '{'
        skipWs()
        if (i < s.length && s[i] == '}') {
            i++
            return
        }
        val keys = HashSet<String>()
        while (true) {
            skipWs()
            if (i >= s.length || s[i] != '"') fail(SyncListingErrorCode.INVALID_JSON)
            val key = parseString()
            if (!keys.add(key)) fail(SyncListingErrorCode.DUPLICATE_JSON_KEY)
            skipWs()
            if (i >= s.length || s[i] != ':') fail(SyncListingErrorCode.INVALID_JSON)
            i++
            parseValue(depth)
            skipWs()
            if (i >= s.length) fail(SyncListingErrorCode.INVALID_JSON)
            when (s[i]) {
                ',' -> i++
                '}' -> {
                    i++
                    return
                }
                else -> fail(SyncListingErrorCode.INVALID_JSON)
            }
        }
    }

    private fun parseArray(depth: Int) {
        if (depth > maxDepth) fail(SyncListingErrorCode.JSON_DEPTH_EXCEEDED)
        i++ // '['
        skipWs()
        if (i < s.length && s[i] == ']') {
            i++
            return
        }
        while (true) {
            parseValue(depth)
            skipWs()
            if (i >= s.length) fail(SyncListingErrorCode.INVALID_JSON)
            when (s[i]) {
                ',' -> i++
                ']' -> {
                    i++
                    return
                }
                else -> fail(SyncListingErrorCode.INVALID_JSON)
            }
        }
    }

    private fun parseString(): String {
        if (i >= s.length || s[i] != '"') fail(SyncListingErrorCode.INVALID_JSON)
        i++
        val out = StringBuilder()
        while (i < s.length) {
            val ch = s[i++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> {
                    if (i >= s.length) fail(SyncListingErrorCode.INVALID_JSON)
                    when (val esc = s[i++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) fail(SyncListingErrorCode.INVALID_JSON)
                            var value = 0
                            repeat(4) {
                                val digit = hexDigit(s[i++])
                                if (digit < 0) fail(SyncListingErrorCode.INVALID_JSON)
                                value = (value shl 4) or digit
                            }
                            if (value in 0xD800..0xDBFF) {
                                if (i + 6 > s.length || s[i] != '\\' || s[i + 1] != 'u') {
                                    fail(SyncListingErrorCode.INVALID_JSON)
                                }
                                var low = 0
                                i += 2
                                repeat(4) {
                                    val digit = hexDigit(s[i++])
                                    if (digit < 0) fail(SyncListingErrorCode.INVALID_JSON)
                                    low = (low shl 4) or digit
                                }
                                if (low !in 0xDC00..0xDFFF) fail(SyncListingErrorCode.INVALID_JSON)
                                out.append(value.toChar())
                                out.append(low.toChar())
                            } else if (value in 0xDC00..0xDFFF) {
                                fail(SyncListingErrorCode.INVALID_JSON)
                            } else {
                                out.append(value.toChar())
                            }
                        }
                        else -> fail(SyncListingErrorCode.INVALID_JSON)
                    }
                }
                ch.code < 0x20 -> fail(SyncListingErrorCode.INVALID_JSON)
                ch.isHighSurrogate() -> {
                    if (i >= s.length || !s[i].isLowSurrogate()) fail(SyncListingErrorCode.INVALID_JSON)
                    out.append(ch)
                    out.append(s[i++])
                }
                ch.isLowSurrogate() -> fail(SyncListingErrorCode.INVALID_JSON)
                else -> out.append(ch)
            }
        }
        fail(SyncListingErrorCode.INVALID_JSON)
    }

    private fun parseNumber() {
        if (s[i] == '-') {
            i++
            if (i >= s.length) fail(SyncListingErrorCode.INVALID_JSON)
        }
        if (i >= s.length || s[i] !in '0'..'9') fail(SyncListingErrorCode.INVALID_JSON)
        if (s[i] == '0') {
            i++
        } else {
            while (i < s.length && s[i] in '0'..'9') i++
        }
        if (i < s.length && s[i] == '.') {
            i++
            if (i >= s.length || s[i] !in '0'..'9') fail(SyncListingErrorCode.INVALID_JSON)
            while (i < s.length && s[i] in '0'..'9') i++
        }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
            i++
            if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
            if (i >= s.length || s[i] !in '0'..'9') fail(SyncListingErrorCode.INVALID_JSON)
            while (i < s.length && s[i] in '0'..'9') i++
        }
    }

    private fun expectLiteral(literal: String) {
        if (i + literal.length > s.length || s.regionMatches(i, literal, 0, literal.length).not()) {
            fail(SyncListingErrorCode.INVALID_JSON)
        }
        i += literal.length
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}

/** Validates a persisted state against all invariants/bounds; null = valid. Never throws. */
fun validateSyncListingState(
    state: SyncListingState,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingError? {
    val eff = limits.clamped()
    val code = SyncListingValidation.validateState(state, eff) ?: return null
    return SyncListingError(code)
}

/** Returns [existing] only when valid and bound to [expectedIdentity]; otherwise null (clear state). */
fun clearIfIdentityChanged(
    existing: SyncListingState?,
    expectedIdentity: SyncListingIdentity,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingState? {
    if (existing == null) return null
    if (SyncListingValidation.validateState(existing, limits.clamped()) != null) return null
    return existing.takeIf { it.identity == expectedIdentity }
}

/**
 * Builds a fresh authoritative baseline from a token-first full PROPFIND
 * listing plus a valid sync token. The rule-root self collection is omitted
 * from the snapshot (an empty-path collection entry is ignored; an
 * empty-path non-collection is rejected). Resets all staleness counters.
 *
 * Trust boundary: the caller-supplied token and listing are trusted to be a
 * complete, consistent pair captured token-first (S5 must fetch the token
 * before the full PROPFIND and pass the authoritative complete listing).
 * This function cannot prove ordering or completeness.
 */
fun baselineFromFullListing(
    identity: SyncListingIdentity,
    fullListing: List<SyncListingEntry>,
    syncToken: String?,
    nowMs: Long,
    syncLevel: SyncLevel = SyncLevel.INFINITE,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingResult {
    val eff = limits.clamped()
    SyncListingValidation.validateIdentity(identity, eff)?.let {
        return failure(it, fallback = false)
    }
    if (nowMs < 0) return failure(SyncListingErrorCode.INVALID_TIMESTAMP, fallback = false)
    validateTokenValue(syncToken, eff)?.let { return failure(it, fallback = true) }
    if (fullListing.size.toLong() > eff.maxEntries.toLong() + 1L) {
        return failure(SyncListingErrorCode.TOO_MANY_ENTRIES, fallback = true)
    }
    val filtered = ArrayList<SyncListingEntry>(fullListing.size)
    for (entry in fullListing) {
        if (entry.relativePath.isEmpty()) {
            if (entry.isCollection) continue
            return failure(SyncListingErrorCode.INVALID_PATH, fallback = true)
        }
        filtered += entry
    }
    SyncListingValidation.validateEntries(filtered, eff)?.let {
        return failure(it, fallback = true)
    }
    val canonical = filtered.sortedBy { it.relativePath }
    val state = SyncListingState(
        stateVersion = SyncListingState.CURRENT_VERSION,
        identity = identity,
        syncToken = syncToken!!,
        syncLevel = syncLevel.value,
        entries = canonical,
        lastFullReconcileAtMs = nowMs,
        incrementalReportsSinceFull = 0,
        tokenUpdatedAtMs = nowMs,
    )
    SyncListingValidation.validateState(state, eff)?.let {
        return failure(it, fallback = true)
    }
    return SyncListingResult(
        outcome = SyncListingOutcome.APPLIED,
        state = state,
        commitAllowed = true,
    )
}

/**
 * Alias for [baselineFromFullListing]: starts a fresh authoritative baseline
 * from a token-first full PROPFIND listing (also used when no previous state
 * exists or the identity changed and old state was cleared).
 */
fun beginFullReconcile(
    identity: SyncListingIdentity,
    fullListing: List<SyncListingEntry>,
    syncToken: String?,
    nowMs: Long,
    syncLevel: SyncLevel = SyncLevel.INFINITE,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingResult = baselineFromFullListing(
    identity = identity,
    fullListing = fullListing,
    syncToken = syncToken,
    nowMs = nowMs,
    syncLevel = syncLevel,
    limits = limits,
)

/**
 * Replaces the snapshot with a complete authoritative full-listing baseline
 * (periodic full reconcile or confirmed removals). Resets counters and
 * updates token/timestamps; requires valid previous state and token. Fails
 * closed on clock rollback (`nowMs` before either stored timestamp).
 *
 * Trust boundary: as with [baselineFromFullListing], the caller token and
 * complete listing are trusted (S5 must capture them token-first and pass
 * the authoritative complete listing); ordering/completeness is not
 * provable here.
 */
fun finishFullReconcile(
    previous: SyncListingState,
    fullListing: List<SyncListingEntry>,
    syncToken: String?,
    nowMs: Long,
    expectedIdentity: SyncListingIdentity? = null,
    syncLevel: SyncLevel? = null,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingResult {
    val eff = limits.clamped()
    SyncListingValidation.validateState(previous, eff)?.let {
        return failure(it, fallback = true)
    }
    if (expectedIdentity != null && previous.identity != expectedIdentity) {
        return failure(SyncListingErrorCode.IDENTITY_MISMATCH, fallback = true)
    }
    if (nowMs < 0) {
        return failure(SyncListingErrorCode.INVALID_TIMESTAMP, fallback = true)
    }
    if (nowMs < previous.lastFullReconcileAtMs || nowMs < previous.tokenUpdatedAtMs) {
        return failure(SyncListingErrorCode.CLOCK_ROLLBACK, fallback = true)
    }
    val level = syncLevel ?: SyncLevel.fromValue(previous.syncLevel) ?: SyncLevel.INFINITE
    return baselineFromFullListing(
        identity = previous.identity,
        fullListing = fullListing,
        syncToken = syncToken,
        nowMs = nowMs,
        syncLevel = level,
        limits = eff,
    )
}

/**
 * Authoritative removal confirmation: replaces the snapshot/token with a
 * complete full PROPFIND listing captured token-first. Entries absent from
 * [fullListing] (including descendants of a removed collection) are dropped
 * only here, never from an incremental 404 marker. Resets staleness counters
 * and fails closed on identity mismatch or clock rollback like
 * [finishFullReconcile].
 *
 * Trust boundary: the caller token and complete listing are trusted (S5
 * must fetch the token before the full PROPFIND and pass the authoritative
 * complete listing); this function cannot prove ordering/completeness.
 */
fun confirmRemovalsWithFullListing(
    previous: SyncListingState,
    fullListing: List<SyncListingEntry>,
    syncToken: String?,
    nowMs: Long,
    expectedIdentity: SyncListingIdentity? = null,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingResult = finishFullReconcile(
    previous = previous,
    fullListing = fullListing,
    syncToken = syncToken,
    nowMs = nowMs,
    expectedIdentity = expectedIdentity,
    syncLevel = null,
    limits = limits,
)

/**
 * Applies a complete incremental REPORT response to [state]. See the file
 * KDoc for the exact policy. Never mutates inputs and never throws for
 * untrusted state/response; returns a structured result.
 */
fun applyIncremental(
    state: SyncListingState,
    response: SyncCollectionResponse,
    requestPath: String,
    nowMs: Long,
    origin: String? = null,
    initialSync: Boolean = false,
    limits: SyncListingLimits = SyncListingLimits(),
    expectedIdentity: SyncListingIdentity? = null,
    syncLevel: SyncLevel? = null,
    expectedRequestToken: String? = null,
): SyncListingResult = applyIncremental(
    state,
    response,
    SyncListingMergeContext(
        nowMs = nowMs,
        requestPath = requestPath,
        origin = origin,
        initialSync = initialSync,
        syncLevel = syncLevel,
        expectedRequestToken = expectedRequestToken,
        expectedIdentity = expectedIdentity,
        limits = limits,
    ),
)

fun applyIncremental(
    state: SyncListingState,
    response: SyncCollectionResponse,
    context: SyncListingMergeContext,
): SyncListingResult {
    val limits = context.limits.clamped()
    validatePreamble(state, context, limits)?.let { return it }
    val prepared = when (val prep = prepareResponse(response, limits, allowTruncated = false)) {
        is ResponsePrep.Failure -> return failure(prep.code, fallback = true)
        is ResponsePrep.Ok -> prep.delta
    }
    if (context.initialSync) {
        if (prepared.removed.isNotEmpty()) {
            return failure(SyncListingErrorCode.INITIAL_SYNC_REMOVED, fallback = true)
        }
        return failure(SyncListingErrorCode.INITIAL_SYNC_REQUIRES_BASELINE, fallback = true)
    }
    return applyPreparedDelta(state, context, limits, prepared)
}

/** Immutable result of [applyIncrementalPages] / paging steps. */
sealed interface SyncListingPagingStart {
    data class Ready(val pager: SyncListingPager) : SyncListingPagingStart
    data class Rejected(val result: SyncListingResult) : SyncListingPagingStart
}

sealed interface SyncListingPagingStep {
    /** Partial page accepted into the in-memory pager; no state/token commit is allowed yet. */
    data class NeedMore(
        val pager: SyncListingPager,
        val nextSyncToken: String,
    ) : SyncListingPagingStep

    /** Final complete page produced a [SyncListingResult] (possibly failure/removal confirmation). */
    data class Completed(val result: SyncListingResult) : SyncListingPagingStep
}

/**
 * Immutable truncation paging accumulator (RFC 6578 §3.6 / §3.10). State is
 * only finalized by a complete page; failed/truncated-incomplete paging
 * discards the accumulator and returns a full-reconcile failure.
 *
 * Token paging semantics: [visitedTokens] starts with the base state token
 * and records every accepted page token (bounded by `maxPages`). Repeating
 * any token (including a non-consecutive cycle `t1 -> t2 -> t1`) fails fast
 * with [SyncListingErrorCode.PAGING_NO_PROGRESS] instead of exhausting
 * `maxPages`. A single complete page whose token equals the stored base
 * token is allowed to reach [applyPreparedDelta], which accepts an unchanged
 * empty/replayed delta as [SyncListingOutcome.NO_OP] and rejects differing
 * entries/removals as [SyncListingErrorCode.TOKEN_NOT_ADVANCED], matching
 * [applyIncremental]. Truncated pages that repeat any seen token (including
 * the base token on the first page) still fail [SyncListingErrorCode.PAGING_NO_PROGRESS].
 */
class SyncListingPager internal constructor(
    val baseState: SyncListingState,
    val context: SyncListingMergeContext,
    val limits: SyncListingLimits,
    val pageCount: Int,
    val lastPageToken: String,
    val accumulatedChanged: List<SyncListingEntry>,
    val accumulatedRemoved: List<String>,
    val visitedTokens: Set<String> = setOf(baseState.syncToken),
) {
    /** Applies one REPORT page; returns a new pager for truncated pages or a final result. */
    fun addPage(response: SyncCollectionResponse): SyncListingPagingStep {
        if (pageCount + 1 > limits.maxPages) {
            return SyncListingPagingStep.Completed(
                failure(SyncListingErrorCode.LIMIT_EXCEEDED, fallback = true),
            )
        }
        val prepared = when (val prep = prepareResponse(response, limits, allowTruncated = true)) {
            is ResponsePrep.Failure -> return SyncListingPagingStep.Completed(failure(prep.code, fallback = true))
            is ResponsePrep.Ok -> prep.delta
        }
        val pageToken = prepared.token
        val sameAsBase = SyncCollection.syncTokensEqual(pageToken, baseState.syncToken)
        val completeBaseTokenCandidate = pageCount == 0 && !response.truncated && sameAsBase
        if (!completeBaseTokenCandidate && pageToken in visitedTokens) {
            return SyncListingPagingStep.Completed(
                failure(SyncListingErrorCode.PAGING_NO_PROGRESS, fallback = true),
            )
        }
        val combinedCount = accumulatedChanged.size.toLong() + accumulatedRemoved.size.toLong() +
            prepared.changed.size.toLong() + prepared.removed.size.toLong()
        if (combinedCount > limits.maxEntries.toLong()) {
            return SyncListingPagingStep.Completed(
                failure(SyncListingErrorCode.TOO_MANY_ENTRIES, fallback = true),
            )
        }
        val combinedChanged = accumulatedChanged + prepared.changed
        val combinedRemoved = accumulatedRemoved + prepared.removed
        SyncListingValidation.validateDelta(combinedChanged, combinedRemoved, limits)?.let { code ->
            return SyncListingPagingStep.Completed(failure(code, fallback = true))
        }
        if (response.truncated) {
            val next = SyncListingPager(
                baseState = baseState,
                context = context,
                limits = limits,
                pageCount = pageCount + 1,
                lastPageToken = pageToken,
                accumulatedChanged = combinedChanged,
                accumulatedRemoved = combinedRemoved,
                visitedTokens = visitedTokens + pageToken,
            )
            return SyncListingPagingStep.NeedMore(next, pageToken)
        }
        val result = applyPreparedDelta(
            baseState,
            context,
            limits,
            PreparedDelta(pageToken, combinedChanged, combinedRemoved),
        )
        return SyncListingPagingStep.Completed(result)
    }
}

/** Starts a bounded/validated truncation pager; rejects bad state/context or initial-sync reports. */
fun beginIncrementalPaging(
    state: SyncListingState,
    context: SyncListingMergeContext,
): SyncListingPagingStart {
    val limits = context.limits.clamped()
    validatePreamble(state, context, limits)?.let { result ->
        return SyncListingPagingStart.Rejected(result)
    }
    if (context.initialSync) {
        return SyncListingPagingStart.Rejected(
            failure(SyncListingErrorCode.INITIAL_SYNC_REQUIRES_BASELINE, fallback = true),
        )
    }
    return SyncListingPagingStart.Ready(
        SyncListingPager(
            baseState = state,
            context = context,
            limits = limits,
            pageCount = 0,
            lastPageToken = state.syncToken,
            accumulatedChanged = emptyList(),
            accumulatedRemoved = emptyList(),
            visitedTokens = setOf(state.syncToken),
        ),
    )
}

fun beginIncrementalPaging(
    state: SyncListingState,
    requestPath: String,
    nowMs: Long,
    origin: String? = null,
    expectedIdentity: SyncListingIdentity? = null,
    syncLevel: SyncLevel? = null,
    expectedRequestToken: String? = null,
    limits: SyncListingLimits = SyncListingLimits(),
): SyncListingPagingStart = beginIncrementalPaging(
    state,
    SyncListingMergeContext(
        nowMs = nowMs,
        requestPath = requestPath,
        origin = origin,
        initialSync = false,
        syncLevel = syncLevel,
        expectedRequestToken = expectedRequestToken,
        expectedIdentity = expectedIdentity,
        limits = limits,
    ),
)

/**
 * Convenience page-list driver: feeds pages in order until a complete page
 * is seen. If the list ends while still truncated, fails closed with
 * [SyncListingErrorCode.INCOMPLETE_PAGING]; any failed page discards the
 * accumulated partial merge.
 */
fun applyIncrementalPages(
    state: SyncListingState,
    pages: List<SyncCollectionResponse>,
    context: SyncListingMergeContext,
): SyncListingResult {
    val start = beginIncrementalPaging(state, context)
    if (start is SyncListingPagingStart.Rejected) return start.result
    var pager = (start as SyncListingPagingStart.Ready).pager
    if (pages.isEmpty()) {
        return failure(SyncListingErrorCode.INCOMPLETE_PAGING, fallback = true)
    }
    for (page in pages) {
        when (val step = pager.addPage(page)) {
            is SyncListingPagingStep.NeedMore -> pager = step.pager
            is SyncListingPagingStep.Completed -> return step.result
        }
    }
    return failure(SyncListingErrorCode.INCOMPLETE_PAGING, fallback = true)
}

fun applyIncrementalPages(
    state: SyncListingState,
    pages: List<SyncCollectionResponse>,
    requestPath: String,
    nowMs: Long,
    origin: String? = null,
    limits: SyncListingLimits = SyncListingLimits(),
    expectedIdentity: SyncListingIdentity? = null,
    syncLevel: SyncLevel? = null,
    expectedRequestToken: String? = null,
): SyncListingResult = applyIncrementalPages(
    state,
    pages,
    SyncListingMergeContext(
        nowMs = nowMs,
        requestPath = requestPath,
        origin = origin,
        initialSync = false,
        syncLevel = syncLevel,
        expectedRequestToken = expectedRequestToken,
        expectedIdentity = expectedIdentity,
        limits = limits,
    ),
)

/** Pure staleness/fallback policy (no global clock). */
enum class SyncListingFallbackReason {
    NO_STATE,
    INVALID_STATE,
    IDENTITY_MISMATCH,
    ORIGIN_MISMATCH,
    SYNC_LEVEL_MISMATCH,
    MISSING_TOKEN,
    INVALID_TOKEN,
    TOKEN_EXPIRED,
    TOKEN_AGE_EXCEEDED,
    FULL_RECONCILE_DUE,
    MAX_INCREMENTAL_REPORTS_REACHED,
    CLOCK_ROLLBACK,
    RESPONSE_REQUIRES_FALLBACK,
    TRUNCATED,
    PROPS_UNAVAILABLE,
    REMOVAL_CONFIRMATION_REQUIRED,
    LIMIT_EXCEEDED,
    UNSUPPORTED_PROTOCOL,
    TOKEN_NOT_ADVANCED,
    INVALID_ENTRY,
    HIERARCHY_CONFLICT,
}

data class SyncListingIncrementalDecision(
    val useIncremental: Boolean,
    val fallbackReason: SyncListingFallbackReason? = null,
    val requiresFullReconcile: Boolean = !useIncremental,
)

object SyncListingPolicy {
    const val FULL_RECONCILE_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
    const val MAX_INCREMENTAL_REPORTS_SINCE_FULL: Int = 50
    const val MAX_TOKEN_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

    /**
     * Decides whether incremental REPORT may be used. Uses inclusive
     * thresholds (age >= 24h, count >= 50, token age >= 7d), fails closed on
     * any clock rollback (negative age / now before stored timestamps), and
     * requires matching identity/sync-level and valid state/token.
     */
    fun evaluateIncremental(
        state: SyncListingState?,
        nowMs: Long,
        recursive: Boolean,
        expectedIdentity: SyncListingIdentity? = null,
        limits: SyncListingLimits = SyncListingLimits(),
    ): SyncListingIncrementalDecision {
        if (state == null) return decision(false, SyncListingFallbackReason.NO_STATE)
        val eff = limits.clamped()
        val validation = SyncListingValidation.validateState(state, eff)
        if (validation != null) {
            val reason = when (validation) {
                SyncListingErrorCode.INVALID_SYNC_TOKEN,
                SyncListingErrorCode.MISSING_SYNC_TOKEN -> SyncListingFallbackReason.MISSING_TOKEN
                else -> SyncListingFallbackReason.INVALID_STATE
            }
            return decision(false, reason)
        }
        if (expectedIdentity != null && state.identity != expectedIdentity) {
            return decision(false, SyncListingFallbackReason.IDENTITY_MISMATCH)
        }
        if (state.syncLevel != SyncLevel.forRecursive(recursive).value) {
            return decision(false, SyncListingFallbackReason.SYNC_LEVEL_MISMATCH)
        }
        if (nowMs < 0 || nowMs < state.lastFullReconcileAtMs || nowMs < state.tokenUpdatedAtMs) {
            return decision(false, SyncListingFallbackReason.CLOCK_ROLLBACK)
        }
        if (nowMs - state.lastFullReconcileAtMs >= FULL_RECONCILE_INTERVAL_MS) {
            return decision(false, SyncListingFallbackReason.FULL_RECONCILE_DUE)
        }
        if (state.incrementalReportsSinceFull >= MAX_INCREMENTAL_REPORTS_SINCE_FULL) {
            return decision(false, SyncListingFallbackReason.MAX_INCREMENTAL_REPORTS_REACHED)
        }
        if (nowMs - state.tokenUpdatedAtMs >= MAX_TOKEN_AGE_MS) {
            return decision(false, SyncListingFallbackReason.TOKEN_AGE_EXCEEDED)
        }
        return SyncListingIncrementalDecision(
            useIncremental = true,
            fallbackReason = null,
            requiresFullReconcile = false,
        )
    }

    private fun decision(
        useIncremental: Boolean,
        reason: SyncListingFallbackReason?,
    ): SyncListingIncrementalDecision = SyncListingIncrementalDecision(
        useIncremental = useIncremental,
        fallbackReason = reason,
        requiresFullReconcile = !useIncremental,
    )

    fun shouldUseIncremental(
        state: SyncListingState?,
        nowMs: Long,
        recursive: Boolean,
        expectedIdentity: SyncListingIdentity? = null,
        limits: SyncListingLimits = SyncListingLimits(),
    ): Boolean = evaluateIncremental(state, nowMs, recursive, expectedIdentity, limits).useIncremental

    fun needsFullReconcile(
        state: SyncListingState?,
        nowMs: Long,
        recursive: Boolean,
        expectedIdentity: SyncListingIdentity? = null,
        limits: SyncListingLimits = SyncListingLimits(),
    ): Boolean = !shouldUseIncremental(state, nowMs, recursive, expectedIdentity, limits)

    /**
     * HTTP-level fallback classification (RFC 6578 §3.2 / §3.7 / §3.12):
     * only 403 `DAV:valid-sync-token` and 507
     * `DAV:number-of-matches-within-limits` plus method/media/protocol
     * rejections fall back. 401, non-token 403, 429, other 5xx and top-level
     * 507 without the DAV limit error stay normal errors (never masked).
     */
    fun httpFallbackReason(
        httpStatus: Int,
        body: String? = null,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncListingFallbackReason? {
        if (httpStatus == 403) {
            val kind = runCatching {
                SyncCollection.classifyHttpError(httpStatus, body, limits)
            }.getOrDefault(SyncCollectionHttpErrorKind.OTHER)
            return SyncListingFallbackReason.TOKEN_EXPIRED.takeIf {
                kind == SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN
            }
        }
        if (httpStatus == 507) {
            val kind = runCatching {
                SyncCollection.classifyHttpError(httpStatus, body, limits)
            }.getOrDefault(SyncCollectionHttpErrorKind.OTHER)
            return SyncListingFallbackReason.LIMIT_EXCEEDED.takeIf {
                kind == SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS
            }
        }
        return when (httpStatus) {
            405, 501, 415, 400, 409, 422 -> SyncListingFallbackReason.UNSUPPORTED_PROTOCOL
            else -> null
        }
    }

    /**
     * Response-level fallback decision helper mirroring [applyIncremental]
     * preconditions (malformed/fallback, truncation, missing/invalid sync
     * token, entry caps and `propsUnavailable` entries) so the S5 helper
     * cannot miss a merge-time fallback. Returns null only when the response
     * is a complete, token-valid, property-complete delta.
     */
    fun responseFallbackReason(
        response: SyncCollectionResponse,
        limits: SyncListingLimits = SyncListingLimits(),
    ): SyncListingFallbackReason? {
        if (response.requiresFallback || !response.ok) {
            return SyncListingFallbackReason.RESPONSE_REQUIRES_FALLBACK
        }
        if (response.truncated) return SyncListingFallbackReason.TRUNCATED
        if (!response.complete) return SyncListingFallbackReason.RESPONSE_REQUIRES_FALLBACK
        if (!response.syncTokenPresent) return SyncListingFallbackReason.MISSING_TOKEN
        val token = response.syncToken
        if (token == null || token.isEmpty()) return SyncListingFallbackReason.MISSING_TOKEN
        val eff = limits.clamped()
        if (token.isBlank() || token.length > eff.maxTokenChars || !SyncCollection.isValidSyncToken(token)) {
            return SyncListingFallbackReason.INVALID_TOKEN
        }
        if (response.changed.size.toLong() + response.removed.size.toLong() > eff.maxEntries.toLong()) {
            return SyncListingFallbackReason.LIMIT_EXCEEDED
        }
        if (response.changed.any { it.propsUnavailable }) {
            return SyncListingFallbackReason.PROPS_UNAVAILABLE
        }
        return null
    }

    /** True when the response reports any removed member requiring full-listing confirmation. */
    fun needsRemovalConfirmation(response: SyncCollectionResponse): Boolean =
        response.removed.isNotEmpty()
}

// ---------------------------------------------------------------------------
// Internal validation/merge implementation
// ---------------------------------------------------------------------------

private data class PreparedDelta(
    val token: String,
    val changed: List<SyncListingEntry>,
    val removed: List<String>,
)

private sealed interface ResponsePrep {
    data class Ok(val delta: PreparedDelta) : ResponsePrep
    data class Failure(val code: SyncListingErrorCode) : ResponsePrep
}

private data class ResponseMember(val isRemoved: Boolean, val isCollection: Boolean)

private fun validatePreamble(
    state: SyncListingState,
    context: SyncListingMergeContext,
    limits: SyncListingLimits,
): SyncListingResult? {
    SyncListingValidation.validateState(state, limits)?.let {
        return failure(it, fallback = true)
    }
    if (context.expectedIdentity != null && state.identity != context.expectedIdentity) {
        return failure(SyncListingErrorCode.IDENTITY_MISMATCH, fallback = true)
    }
    if (!SyncListingValidation.isValidRequestPath(context.requestPath, limits.maxHrefChars)) {
        return failure(SyncListingErrorCode.INVALID_REQUEST_PATH, fallback = false)
    }
    if (context.origin != null) {
        val canonical = SyncListingValidation.normalizeOrigin(context.origin)
            ?: return failure(SyncListingErrorCode.INVALID_ORIGIN, fallback = false)
        if (SyncListingValidation.originHash(canonical) != state.identity.accountOriginHash) {
            return failure(SyncListingErrorCode.ORIGIN_MISMATCH, fallback = true)
        }
    }
    if (context.syncLevel != null && context.syncLevel.value != state.syncLevel) {
        return failure(SyncListingErrorCode.SYNC_LEVEL_MISMATCH, fallback = true)
    }
    if (context.expectedRequestToken != null) {
        val expected = context.expectedRequestToken
        if (expected.length > limits.maxTokenChars || !SyncCollection.isValidSyncToken(expected)) {
            return failure(SyncListingErrorCode.INVALID_SYNC_TOKEN, fallback = true)
        }
        if (!SyncCollection.syncTokensEqual(expected, state.syncToken)) {
            return failure(SyncListingErrorCode.TOKEN_MISMATCH, fallback = true)
        }
    }
    if (context.nowMs < 0) {
        return failure(SyncListingErrorCode.INVALID_TIMESTAMP, fallback = true)
    }
    if (context.nowMs < state.lastFullReconcileAtMs || context.nowMs < state.tokenUpdatedAtMs) {
        return failure(SyncListingErrorCode.CLOCK_ROLLBACK, fallback = true)
    }
    return null
}

private fun validateTokenValue(
    token: String?,
    limits: SyncListingLimits,
): SyncListingErrorCode? {
    if (token == null || token.isEmpty() || token.isBlank()) return SyncListingErrorCode.MISSING_SYNC_TOKEN
    if (token.length > limits.maxTokenChars) return SyncListingErrorCode.INVALID_SYNC_TOKEN
    if (!SyncCollection.isValidSyncToken(token)) return SyncListingErrorCode.INVALID_SYNC_TOKEN
    return null
}

private fun prepareResponse(
    response: SyncCollectionResponse,
    limits: SyncListingLimits,
    allowTruncated: Boolean,
): ResponsePrep {
    if (!response.ok || response.requiresFallback) {
        return ResponsePrep.Failure(SyncListingErrorCode.RESPONSE_REQUIRES_FALLBACK)
    }
    if (response.truncated) {
        if (!allowTruncated) return ResponsePrep.Failure(SyncListingErrorCode.TRUNCATED_REQUIRES_PAGING)
    } else if (!response.complete) {
        return ResponsePrep.Failure(SyncListingErrorCode.RESPONSE_REQUIRES_FALLBACK)
    }
    if (!response.syncTokenPresent) {
        return ResponsePrep.Failure(SyncListingErrorCode.MISSING_SYNC_TOKEN)
    }
    val token = response.syncToken
    if (token == null || token.isEmpty()) {
        return ResponsePrep.Failure(SyncListingErrorCode.MISSING_SYNC_TOKEN)
    }
    if (token.length > limits.maxTokenChars || !SyncCollection.isValidSyncToken(token)) {
        return ResponsePrep.Failure(SyncListingErrorCode.INVALID_SYNC_TOKEN)
    }
    if (response.changed.size > limits.maxEntries ||
        response.removed.size > limits.maxEntries ||
        response.changed.size.toLong() + response.removed.size.toLong() > limits.maxEntries.toLong()
    ) {
        return ResponsePrep.Failure(SyncListingErrorCode.TOO_MANY_ENTRIES)
    }
    val changed = ArrayList<SyncListingEntry>(response.changed.size)
    for (entry in response.changed) {
        SyncListingValidation.validatePath(
            entry.relativePath,
            limits,
            SyncListingValidation.maxSegmentsFor(entry.isCollection, limits),
        )?.let {
            return ResponsePrep.Failure(it)
        }
        if (entry.href.length > limits.maxHrefChars ||
            entry.href.any { it == '\u0000' || it.isISOControl() }
        ) {
            return ResponsePrep.Failure(SyncListingErrorCode.INVALID_ENTRY)
        }
        if (entry.propsUnavailable) {
            return ResponsePrep.Failure(SyncListingErrorCode.PROPS_UNAVAILABLE)
        }
        val checksum = entry.checksum?.let { raw ->
            SyncListingChecksum.fromServerChecksum(raw)
                ?: return ResponsePrep.Failure(SyncListingErrorCode.INVALID_ENTRY)
        }
        val listingEntry = SyncListingEntry(
            relativePath = entry.relativePath,
            isCollection = entry.isCollection,
            size = entry.size,
            etag = entry.etag,
            lastModifiedEpochMs = entry.lastModifiedEpochMs,
            lastModifiedRaw = entry.lastModifiedRaw,
            checksum = checksum,
            checksumMalformed = entry.checksumMalformed,
        )
        SyncListingValidation.validateEntry(listingEntry, limits)?.let {
            return ResponsePrep.Failure(it)
        }
        changed += listingEntry
    }
    val removed = ArrayList<String>(response.removed.size)
    for (entry in response.removed) {
        // Removal markers carry no collection flag; allow one segment deeper
        // than a directory so a legal file at maxDepth+1 can be removed.
        SyncListingValidation.validatePath(
            entry.relativePath,
            limits,
            limits.maxDepth + 1,
        )?.let {
            return ResponsePrep.Failure(it)
        }
        if (entry.href.length > limits.maxHrefChars ||
            entry.href.any { it == '\u0000' || it.isISOControl() }
        ) {
            return ResponsePrep.Failure(SyncListingErrorCode.INVALID_ENTRY)
        }
        removed += entry.relativePath
    }
    SyncListingValidation.validateDelta(changed, removed, limits)?.let {
        return ResponsePrep.Failure(it)
    }
    return ResponsePrep.Ok(PreparedDelta(token, changed, removed))
}

private fun applyPreparedDelta(
    base: SyncListingState,
    context: SyncListingMergeContext,
    limits: SyncListingLimits,
    delta: PreparedDelta,
): SyncListingResult {
    val sameToken = SyncCollection.syncTokensEqual(delta.token, base.syncToken)
    if (sameToken) {
        if (delta.removed.isNotEmpty()) {
            return failure(SyncListingErrorCode.TOKEN_NOT_ADVANCED, fallback = true)
        }
        if (delta.changed.isNotEmpty()) {
            val current = HashMap<String, SyncListingEntry>(base.entries.size * 2)
            for (entry in base.entries) current[entry.relativePath] = entry
            if (!delta.changed.all { current[it.relativePath] == it }) {
                return failure(SyncListingErrorCode.TOKEN_NOT_ADVANCED, fallback = true)
            }
        }
        return SyncListingResult(
            outcome = SyncListingOutcome.NO_OP,
            state = base,
            commitAllowed = true,
            idempotentNoOp = true,
        )
    }
    if (delta.removed.isNotEmpty()) {
        val byPath = HashMap<String, SyncListingEntry>(base.entries.size * 2)
        for (entry in base.entries) byPath[entry.relativePath] = entry
        val sortedPaths = base.entries.map { it.relativePath }.sorted()
        val pending = delta.removed.map { path ->
            val existing = byPath[path]
            SyncListingPendingRemoval(
                relativePath = path,
                snapshotPresent = existing != null,
                snapshotIsCollection = existing?.isCollection == true,
                hasSnapshotDescendants = hasPathDescendant(sortedPaths, path),
            )
        }.sortedBy { it.relativePath }
        return SyncListingResult(
            outcome = SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED,
            error = SyncListingError(SyncListingErrorCode.REMOVAL_CONFIRMATION_REQUIRED),
            commitAllowed = false,
            requiresFullReconcile = true,
            requiresRemovalConfirmation = true,
            pendingRemovals = pending,
        )
    }
    if (base.incrementalReportsSinceFull == Int.MAX_VALUE) {
        return failure(SyncListingErrorCode.LIMIT_EXCEEDED, fallback = true)
    }
    val entries = TreeMap<String, SyncListingEntry>()
    for (entry in base.entries) entries[entry.relativePath] = entry
    val orderedChanges = delta.changed.sortedWith(
        compareBy<SyncListingEntry> { entry -> entry.relativePath.count { it == '/' } }
            .thenBy { it.relativePath },
    )
    for (newEntry in orderedChanges) {
        val path = newEntry.relativePath
        val slash = path.lastIndexOf('/')
        if (slash > 0) {
            val parentPath = path.substring(0, slash)
            val parent = entries[parentPath]
            if (parent == null || !parent.isCollection) {
                return failure(SyncListingErrorCode.HIERARCHY_CONFLICT, fallback = true)
            }
        }
        val prefix = "$path/"
        if (!newEntry.isCollection) {
            val ceiling = entries.ceilingKey(prefix)
            if (ceiling != null && ceiling.startsWith(prefix)) {
                return failure(SyncListingErrorCode.HIERARCHY_CONFLICT, fallback = true)
            }
        }
        entries[path] = newEntry
    }
    val newEntries = entries.values.toList()
    SyncListingValidation.validateEntries(newEntries, limits)?.let {
        return failure(it, fallback = true)
    }
    val count = base.incrementalReportsSinceFull + 1
    val newState = base.copy(
        syncToken = delta.token,
        entries = newEntries,
        incrementalReportsSinceFull = count,
        tokenUpdatedAtMs = context.nowMs,
    )
    SyncListingValidation.validateState(newState, limits)?.let {
        return failure(it, fallback = true)
    }
    return SyncListingResult(
        outcome = SyncListingOutcome.APPLIED,
        state = newState,
        commitAllowed = true,
        appliedChangedCount = delta.changed.size,
    )
}

private fun hasPathDescendant(sortedPaths: List<String>, path: String): Boolean {
    val prefix = "$path/"
    var low = 0
    var high = sortedPaths.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (sortedPaths[mid] < prefix) low = mid + 1 else high = mid
    }
    return low < sortedPaths.size && sortedPaths[low].startsWith(prefix)
}

private fun failure(code: SyncListingErrorCode, fallback: Boolean): SyncListingResult =
    SyncListingResult(
        outcome = if (fallback) SyncListingOutcome.FALLBACK_REQUIRED else SyncListingOutcome.REJECTED,
        error = SyncListingError(code),
        commitAllowed = false,
        requiresFullReconcile = fallback,
    )

internal object SyncListingValidation {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    private fun hasUnpairedSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) return true
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    fun validateRuleIdPart(value: String, maxChars: Int): SyncListingErrorCode? {
        if (value.isEmpty() || value.isBlank() || value.length > maxChars) return SyncListingErrorCode.INVALID_IDENTITY
        if (value.any { it == '\u0000' || it.isISOControl() }) return SyncListingErrorCode.INVALID_IDENTITY
        if (hasUnpairedSurrogate(value)) return SyncListingErrorCode.INVALID_IDENTITY
        return null
    }

    fun validateIdPart(value: String, maxChars: Int): SyncListingErrorCode? =
        validateRuleIdPart(value, maxChars)

    fun normalizeOrigin(raw: String): String? {
        if (raw.isEmpty() || raw.length > SyncListingLimits.MAX_HREF_CHARS) return null
        if (raw.any { it == '\u0000' || it.isISOControl() || it.isWhitespace() }) return null
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host.isEmpty()) return null
        val port = when {
            uri.port == -1 -> if (scheme == "https") 443 else 80
            uri.port in 1..65535 -> uri.port
            else -> return null
        }
        return "$scheme://$host:$port"
    }

    fun originHash(canonicalOrigin: String?): String =
        SyncListingIdentity.hashBinding("origin", listOf(canonicalOrigin ?: ""))

    /**
     * Engine parity depth boundary: directories may be at most `maxDepth`
     * segments; files may be one segment deeper (a file inside a directory at
     * `maxDepth` is legal in `SyncEngine.listRemoteFiles`, while a directory
     * at `maxDepth + 1` is rejected by the engine).
     */
    fun maxSegmentsFor(isCollection: Boolean, limits: SyncListingLimits): Int =
        if (isCollection) limits.maxDepth else limits.maxDepth + 1

    fun validatePath(
        path: String,
        limits: SyncListingLimits,
        maxSegments: Int = limits.maxDepth,
    ): SyncListingErrorCode? {
        if (path.isEmpty() || path.length > limits.maxPathChars) return SyncListingErrorCode.INVALID_PATH
        if (path.any { it == '\u0000' || it.isISOControl() } || hasUnpairedSurrogate(path)) {
            return SyncListingErrorCode.INVALID_PATH
        }
        if (path.startsWith("/") || path.endsWith("/") || path.contains("//") || path.contains('\\')) {
            return SyncListingErrorCode.INVALID_PATH
        }
        val segments = path.split('/')
        if (segments.size > maxSegments) return SyncListingErrorCode.INVALID_PATH
        if (segments.any { !SafetyPaths.isSafeSegment(it) }) return SyncListingErrorCode.INVALID_PATH
        if (SafetyPaths.validateRelativePath(path) != null) return SyncListingErrorCode.INVALID_PATH
        return null
    }

    fun validateRemoteRoot(path: String, limits: SyncListingLimits): SyncListingErrorCode? {
        if (path.isEmpty()) return null
        if (path.length > limits.maxPathChars) return SyncListingErrorCode.INVALID_PATH
        return validatePath(path, limits)
    }

    fun isValidRequestPath(raw: String, maxChars: Int): Boolean {
        if (raw.isEmpty() || raw.length > maxChars) return false
        if (raw.any { it == '\u0000' || it.isISOControl() || it == '\\' }) return false
        if (!raw.startsWith("/") || raw.contains("//")) return false
        val canonical = if (raw == "/") "/" else raw.trimEnd('/')
        if (canonical.isEmpty()) return false
        if (canonical != "/") {
            val segments = canonical.substring(1).split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        }
        return true
    }

    fun validateEntry(entry: SyncListingEntry, limits: SyncListingLimits): SyncListingErrorCode? {
        validatePath(entry.relativePath, limits, maxSegmentsFor(entry.isCollection, limits))?.let { return it }
        if (entry.size < -1L) return SyncListingErrorCode.INVALID_ENTRY
        if (entry.etag != null) {
            val etag = entry.etag
            if (etag.isEmpty() || etag.isBlank() || etag.length > limits.maxEtagChars ||
                etag.any { it == '\u0000' || it.isISOControl() } || hasUnpairedSurrogate(etag)
            ) {
                return SyncListingErrorCode.INVALID_ENTRY
            }
        }
        // Negative epochs are valid for pre-1970 HTTP dates (parseHttpDate).
        if (entry.lastModifiedRaw != null) {
            val raw = entry.lastModifiedRaw
            if (raw.isEmpty() || raw.isBlank() || raw.length > limits.maxLastModifiedRawChars ||
                raw.any { it == '\u0000' || it.isISOControl() } || hasUnpairedSurrogate(raw)
            ) {
                return SyncListingErrorCode.INVALID_ENTRY
            }
        }
        if (entry.checksum != null && entry.checksum.toServerChecksum() == null) {
            return SyncListingErrorCode.INVALID_ENTRY
        }
        return null
    }

    private fun isSha256Hex(value: String): Boolean =
        value.length == 64 && HEX64.matches(value)

    fun validateIdentity(identity: SyncListingIdentity, limits: SyncListingLimits): SyncListingErrorCode? {
        validateRuleIdPart(identity.ruleId, SyncListingLimits.MAX_RULE_ID_CHARS)?.let { return it }
        validateRuleIdPart(identity.profileId, SyncListingLimits.MAX_RULE_ID_CHARS)?.let { return it }
        if (!isSha256Hex(identity.accountBindingHash) ||
            !isSha256Hex(identity.accountOriginHash) ||
            !isSha256Hex(identity.localTreeHash) ||
            !isSha256Hex(identity.identityFingerprint)
        ) {
            return SyncListingErrorCode.INVALID_IDENTITY
        }
        validateRemoteRoot(identity.remoteRoot, limits)?.let { return it }
        return null
    }

    fun validateEntries(entries: List<SyncListingEntry>, limits: SyncListingLimits): SyncListingErrorCode? {
        if (entries.size > limits.maxEntries) return SyncListingErrorCode.TOO_MANY_ENTRIES
        val byPath = HashMap<String, SyncListingEntry>(entries.size * 2)
        var files = 0
        for (entry in entries) {
            validateEntry(entry, limits)?.let { return it }
            if (byPath.put(entry.relativePath, entry) != null) return SyncListingErrorCode.DUPLICATE_PATH
            if (!entry.isCollection) {
                files++
                if (files > limits.maxFiles) return SyncListingErrorCode.TOO_MANY_ENTRIES
            }
        }
        for (entry in entries) {
            var slash = entry.relativePath.indexOf('/')
            while (slash > 0) {
                val ancestor = byPath[entry.relativePath.substring(0, slash)]
                if (ancestor == null) return SyncListingErrorCode.HIERARCHY_CONFLICT
                if (!ancestor.isCollection) return SyncListingErrorCode.HIERARCHY_CONFLICT
                slash = entry.relativePath.indexOf('/', slash + 1)
            }
        }
        return null
    }

    fun validateDelta(
        changed: List<SyncListingEntry>,
        removed: List<String>,
        limits: SyncListingLimits,
    ): SyncListingErrorCode? {
        if (changed.size > limits.maxEntries ||
            removed.size > limits.maxEntries ||
            changed.size.toLong() + removed.size.toLong() > limits.maxEntries.toLong()
        ) {
            return SyncListingErrorCode.TOO_MANY_ENTRIES
        }
        val byPath = HashMap<String, ResponseMember>(changed.size + removed.size + 8)
        for (entry in changed) {
            validateEntry(entry, limits)?.let { return it }
            if (byPath.put(entry.relativePath, ResponseMember(false, entry.isCollection)) != null) {
                return SyncListingErrorCode.DUPLICATE_PATH
            }
        }
        for (path in removed) {
            // Removal markers carry no collection flag; allow maxDepth+1 for files.
            validatePath(path, limits, limits.maxDepth + 1)?.let { return it }
            if (byPath.put(path, ResponseMember(true, false)) != null) {
                return SyncListingErrorCode.DUPLICATE_PATH
            }
        }
        for ((path, member) in byPath) {
            var slash = path.indexOf('/')
            while (slash > 0) {
                val ancestor = byPath[path.substring(0, slash)]
                if (ancestor != null) {
                    if (member.isRemoved || ancestor.isRemoved) {
                        return SyncListingErrorCode.CONTRADICTORY_HREF
                    }
                    if (!ancestor.isCollection) {
                        return SyncListingErrorCode.CONTRADICTORY_HREF
                    }
                }
                slash = path.indexOf('/', slash + 1)
            }
        }
        return null
    }

    fun validateState(state: SyncListingState, limits: SyncListingLimits): SyncListingErrorCode? {
        if (state.stateVersion != SyncListingState.CURRENT_VERSION) {
            return SyncListingErrorCode.UNSUPPORTED_STATE_VERSION
        }
        validateIdentity(state.identity, limits)?.let { return it }
        if (state.syncToken.isEmpty() || state.syncToken.length > limits.maxTokenChars ||
            !SyncCollection.isValidSyncToken(state.syncToken)
        ) {
            return SyncListingErrorCode.INVALID_SYNC_TOKEN
        }
        if (state.syncLevel != SyncLevel.ONE.value && state.syncLevel != SyncLevel.INFINITE.value) {
            return SyncListingErrorCode.INVALID_SYNC_LEVEL
        }
        if (state.lastFullReconcileAtMs < 0 || state.tokenUpdatedAtMs < 0) {
            return SyncListingErrorCode.INVALID_TIMESTAMP
        }
        if (state.incrementalReportsSinceFull < 0) {
            return SyncListingErrorCode.INVALID_STATE
        }
        validateEntries(state.entries, limits)?.let { return it }
        return null
    }
}
