package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.Locale

/**
 * XFER-07 S1: pure transfer journal model and lifecycle helpers (no Android
 * imports; unit-testable on the JVM).
 *
 * ## What is persisted (allowlist)
 * A [JournalState] is a small, bounded write-ahead journal of *engaged*
 * actions only. Persisted fields are limited to:
 * - opaque IDs/bindings: rule id, profile id, opaque run id, stable entry key
 *   hash, 128-bit binding hash and 256-bit rule identity scope (hashes only);
 * - logical relative paths ([JournalEntry.relativePath], conflict copy path,
 *   optional logical backup reference) and bounded printable ETags;
 * - bounded numeric snapshots/timestamps/sizes, stage/action/outcome/error
 *   enums, attempt count, integrity flag, and optional opaque resume/spool/
 *   chunk references (hex/opaque basenames).
 *
 * Deliberately never persisted: server base URLs, usernames, passwords,
 * passphrases, auth headers, proxy/TLS material, raw request/response bodies
 * or XML errors, exception prose, absolute paths/SAF tree or document URIs,
 * file contents, local hash cache/listing snapshots or one-shot safety
 * approvals/nonces. Validation is structural and field-specific: IDs and
 * opaque refs use bounded allowlists, paths use [SafetyPaths] logical relative
 * paths, hashes/resume keys are fixed lower-hex, and ETags are bounded
 * printable content. Every persisted string rejects control characters,
 * unpaired surrogates, URL/URI schemes (`://` plus `file:`/`content:`/`data:`/
 * `http:`/`https:` forms), absolute/SAF/Windows-path forms (leading `/`,
 * root/delimited `primary:`/`storage/primary:`, `data/user/`, drive paths),
 * credential/header/body markers, bounded decoded Base64 Basic credentials,
 * and approval/nonce assignments. Legitimate logical names/ETags containing
 * ordinary words such
 * as `basic`, `password:` or `secret=` followed by a filename-like value are
 * intentionally allowed. This remains defense-in-depth, not a general DLP
 * scanner: a caller that puts an unguessable secret into an otherwise legal
 * logical filename could still persist it.
 *
 * ## Canonicalization and caps
 * [TransferJournalCodec.encode] emits compact canonical JSON (schema v1,
 * fields in declaration order, defaults and explicit nulls included) after
 * validating and deterministically sorting runs by run id and entries by
 * entry key. [TransferJournalCodec.decode] rejects empty/invalid-UTF-8/oversized
 * input, duplicate object keys (including nested/escaped-equivalent keys),
 * excessive nesting, unsupported schema versions, unknown fields, invalid
 * enums/paths/fields and cap violations. Unknown fields in v1 are rejected
 * fail-closed; future schema changes must bump `schemaVersion` instead of
 * adding unchecked fields. Encode/validate accept optional custom cap bounds
 * (defaulting to the global limits) so a caller that prunes with custom caps
 * can fail closed on an over-cap protected state.
 *
 * Retention semantics:
 * - Entry expiry: evictable stages (`PLANNED`, `FAILED`, `VERIFIED_DONE`)
 *   expire at `expiresAtEpochMs <= nowMs`; protected recovery stages
 *   (in-flight/trash/backed-up/promoted/integrity/ambiguous/needs-attention)
 *   never expire by TTL. Explicit expiry timestamps must be non-zero and not
 *   before the entry update (`expiresAtEpochMs > 0` and
 *   `>= updatedAtEpochMs`); equality with `updatedAtEpochMs` is valid and is
 *   immediately TTL-eligible when `nowMs >= expiresAtEpochMs`.
 * - Run retention: unreferenced `FINISHED` runs are dropped immediately;
 *   other unreferenced non-active/non-paused runs (`INTERRUPTED`) are pruned
 *   after [DEFAULT_RUN_TTL_MS]; `ACTIVE`/`PAUSED` and referenced runs are
 *   retained (subject to [MAX_RUNS], protecting runs with protected entries).
 * [TransferJournal.prune] is deterministic, drops expired evictable entries
 * first, then evicts only non-protected stages oldest/tier-first to meet
 * entry, per-rule and serialized-byte caps. Protected stages are never
 * evicted; if they alone exceed a cap the state is returned over cap and the
 * caller must fail closed by encoding/validating with the same caps (the
 * default codec enforces the global caps).
 */
object TransferJournal {
    const val SCHEMA_VERSION = 1
    const val MAX_ENTRIES = 256
    const val MAX_ENTRIES_PER_RULE = 128
    const val MAX_RUNS = 8
    const val MAX_SERIALIZED_BYTES = 256 * 1024
    const val MAX_JSON_DEPTH = 16
    const val MAX_ID_CHARS = 128
    const val MAX_RELATIVE_PATH_CHARS = 512
    const val MAX_ETAG_CHARS = 512
    const val MAX_REF_CHARS = 512
    const val MAX_LOCAL_HASH_CHARS = 64
    const val MAX_ENTRY_KEY_CHARS = 64
    const val MAX_BINDING_HASH_CHARS = 32
    const val MAX_SCOPE_CHARS = 64
    const val MAX_RESUME_KEY_CHARS = 32
    const val MAX_ATTEMPT_COUNT = 1_000
    const val MAX_COMPLETED_COUNT = 1_000_000
    const val DEFAULT_ENTRY_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_RUN_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_RUN_STALE_MS = 15L * 60L * 1000L

    /**
     * Fail-closed sentinel returned by `SyncStore.currentJournalGeneration()`
     * when the generation cannot be read. Never a valid persisted generation
     * (valid counters are >= 0); callers must treat < 0 as stale/read error and
     * must not use it to authorize journal completion merges.
     */
    const val CONFIG_GENERATION_UNAVAILABLE = -1L

    /** Domain-separated SHA-256 helpers (length-prefixed fields like ResumeSidecar). */
    private const val ENTRY_KEY_DOMAIN = "wds-transfer-journal-entry-key-v1"
    private const val BINDING_HASH_DOMAIN = "wds-transfer-journal-binding-v1"
    private const val CONFIG_KEY_DOMAIN = "wds-transfer-journal-config-key-v1"

    /** Structural body/PEM markers rejected in every persisted string field. */
    private val PROHIBITED_BODY_MARKERS = listOf(
        "-----begin",
        "<?xml",
        "<d:error",
        "<html",
        "http/1.",
    )

    /** Known non-`//` URI scheme forms rejected in persisted fields. */
    private val URI_SCHEME_PREFIXES = listOf(
        "http:",
        "https:",
        "file:",
        "content:",
        "data:",
    )

    private val CREDENTIAL_KEYS = listOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "password",
        "passwd",
        "passphrase",
        "secret",
        "token",
        "approval",
        "nonce",
    )

    /** Keys whose assignments are always credential/one-shot material. */
    private val ALWAYS_PROHIBITED_ASSIGNMENT_KEYS = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "approval",
        "nonce",
    )

    /**
     * Credential/approval/nonce assignment markers. A value that looks like a
     * plain filename (e.g. `secret=Q4.txt` or `password:notes.txt`) is allowed
     * so legitimate logical names/ETags are not over-blocked; values such as
     * `password=hunter2` or `token=abc123` are rejected.
     */
    private val CREDENTIAL_ASSIGNMENT_REGEX = Regex(
        "(?i)(?:^|[^a-z0-9])(" + CREDENTIAL_KEYS.joinToString("|") +
            ")\\s*[:=]\\s*([^\\s\"',;\\]\\)}]*)",
    )

    private val FILENAME_LIKE_REGEX = Regex("^[A-Za-z0-9_.~+-]+\\.[A-Za-z0-9]{1,8}$")

    private const val MAX_BASIC_CREDENTIAL_TOKEN_CHARS = 4_096

    /**
     * Base64-looking Basic credential token at start or after a delimiter
     * (`"`, `'`, `=`, `:`, `,`, `;`, brackets/parens, whitespace). Decoded
     * content is checked below and token length is bounded before decoding.
     */
    private val BASIC_CREDENTIAL_REGEX = Regex(
        "(?i)(?:^|[\\s\"'=:,;(\\[{<>])basic\\s+" +
            "([A-Za-z0-9+/]{2,${MAX_BASIC_CREDENTIAL_TOKEN_CHARS}}={0,2})" +
            "(?=\\s|$|[\"',;)\\]}>])",
    )

    private val WINDOWS_DRIVE_PATH_REGEX = Regex(
        "(?i)(^|[\\s\"'=:/])[a-z]:[\\\\/]",
    )

    /**
     * SAF volume root at value start/after a delimiter or absolute root
     * (`primary:`, `/primary:`, `storage/primary:`), deliberately not after
     * an internal relative-path slash so `docs/primary:notes.txt` remains a
     * legitimate relative filename.
     */
    private val SAF_PRIMARY_PREFIX_REGEX = Regex(
        "(?i)(^|[\\s\"'=:;,(\\[{])/?(?:primary:|storage/primary:)",
    )

    private val DATA_USER_PATH_REGEX = Regex(
        "(?i)(^|[\\s\"'=:/])data/user(/|$)",
    )

    private val ID_PATTERN = Regex("^[A-Za-z0-9._~:-]+$")

    fun expiresAt(nowMs: Long): Long {
        val base = if (nowMs < 0L) 0L else nowMs
        return if (base > Long.MAX_VALUE - DEFAULT_ENTRY_TTL_MS) Long.MAX_VALUE
        else base + DEFAULT_ENTRY_TTL_MS
    }

    fun sha256Hex(bytes: ByteArray): String =
        toHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * Deterministic SHA-256 hex over a domain and length-prefixed UTF-8 fields.
     * Length prefixes make concatenation unambiguous (field boundaries and
     * domain separation are covered by the digest).
     */
    fun domainHashHex(domain: String, vararg fields: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(StandardCharsets.US_ASCII))
            digest.update(bytes)
            digest.update('\n'.code.toByte())
        }
        update(domain)
        fields.forEach(::update)
        return toHexLower(digest.digest())
    }

    /**
     * Stable 256-bit entry key from `(ruleId, relativePath, action,
     * conflictCopyRel?)`. Runs are intentionally not part of the key so a
     * restarted rule cannot create a second intent for the same engaged action;
     * conflict transactions include their deterministic copy path.
     */
    fun entryKeyFor(
        ruleId: String,
        relativePath: String,
        action: JournalAction,
        conflictCopyRel: String? = null,
    ): String = domainHashHex(
        ENTRY_KEY_DOMAIN,
        ruleId,
        relativePath,
        action.name,
        if (conflictCopyRel == null) "0" else "1",
        conflictCopyRel.orEmpty(),
    )

    /**
     * 128-bit opaque rule/profile binding hash: SHA-256 of the rule identity
     * scope (which already covers rule id, profile id, canonical account URL,
     * username, local tree/source, remote path, mode, filters and encryption
     * settings) plus the profile auth scheme. Only the truncated digest is
     * persisted; no URL, username, tree URI or passphrase is stored.
     */
    fun bindingHashFor(rule: FolderRule, profile: ServerProfile?): String =
        domainHashHex(
            BINDING_HASH_DOMAIN,
            rule.id,
            rule.profileId,
            LocalHashCache.scopeFor(rule, profile),
            profile?.auth?.name.orEmpty().trim().uppercase(Locale.ROOT),
        ).take(MAX_BINDING_HASH_CHARS)

    fun ruleIdentityScopeFor(rule: FolderRule, profile: ServerProfile?): String =
        LocalHashCache.scopeFor(rule, profile)

    /** Domain-separated invalidation key bound to a config generation and rule. */
    fun configKeyFor(configGeneration: Long, ruleId: String): String =
        domainHashHex(CONFIG_KEY_DOMAIN, configGeneration.toString(), ruleId)

    fun isLowerHex(value: String, length: Int): Boolean {
        if (value.length != length) return false
        for (c in value) {
            if (c !in '0'..'9' && c !in 'a'..'f') return false
        }
        return true
    }

    fun isValidRuleId(ruleId: String): Boolean =
        checkField(ruleId, MAX_ID_CHARS, FieldKind.ID) == null

    fun isValidRelativePath(path: String): Boolean =
        checkField(path, MAX_RELATIVE_PATH_CHARS, FieldKind.PATH) == null

    fun containsProhibitedContent(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        if (containsUriScheme(value)) return true
        if (PROHIBITED_BODY_MARKERS.any { lower.contains(it) }) return true
        if (lower.contains("bearer ")) return true
        if (CREDENTIAL_ASSIGNMENT_REGEX.findAll(value).any { match ->
                val key = match.groupValues[1].lowercase(Locale.ROOT)
                val rhs = match.groupValues[2].trim()
                key in ALWAYS_PROHIBITED_ASSIGNMENT_KEYS ||
                    rhs.isEmpty() ||
                    !FILENAME_LIKE_REGEX.matches(rhs)
            }
        ) {
            return true
        }
        if (BASIC_CREDENTIAL_REGEX.findAll(value).any { match ->
                isBase64BasicCredential(match.groupValues[1])
            }
        ) {
            return true
        }
        return false
    }

    /**
     * Detects actual Basic credentials (base64 of `user:pass`) for padded or
     * unpadded Base64 tokens up to [MAX_BASIC_CREDENTIAL_TOKEN_CHARS],
     * avoiding false positives on ordinary ETags/filenames that merely
     * follow the word "Basic". Oversized tokens are rejected before decoding.
     */
    private fun isBase64BasicCredential(token: String): Boolean {
        if (token.length < 4 || token.length > MAX_BASIC_CREDENTIAL_TOKEN_CHARS) {
            return false
        }
        val firstPad = token.indexOf('=')
        if (firstPad >= 0) {
            if (token.length % 4 != 0) return false
            if (token.length - firstPad > 2) return false
            if (token.substring(firstPad).any { it != '=' }) return false
        } else if (token.length % 4 == 1) {
            return false
        }
        val padded = if (firstPad >= 0) {
            token
        } else {
            token + "=".repeat((4 - token.length % 4) % 4)
        }
        val decodedBytes = try {
            Base64.getDecoder().decode(padded)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (decodedBytes.isEmpty()) return false
        val decoded = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(decodedBytes))
                .toString()
        } catch (_: Exception) {
            return false
        }
        if (!decoded.contains(':')) return false
        if (decoded.any { it.isISOControl() }) return false
        return true
    }

    private fun containsUriScheme(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        if (lower.contains("://")) return true
        for (prefix in URI_SCHEME_PREFIXES) {
            var idx = lower.indexOf(prefix)
            while (idx >= 0) {
                val before = if (idx == 0) null else lower[idx - 1]
                val isDelimited = before == null ||
                    !(before.isLetterOrDigit() || before == '+' || before == '.' ||
                        before == '_' || before == '-')
                if (isDelimited) return true
                idx = lower.indexOf(prefix, idx + prefix.length)
            }
        }
        return false
    }

    private fun containsAbsoluteOrSafMarker(
        value: String,
        kind: FieldKind,
    ): Boolean {
        if (value.startsWith("/") || value.startsWith("\\")) return true
        if (WINDOWS_DRIVE_PATH_REGEX.containsMatchIn(value)) return true
        if (SAF_PRIMARY_PREFIX_REGEX.containsMatchIn(value)) return true
        if (DATA_USER_PATH_REGEX.containsMatchIn(value)) return true
        val lower = value.lowercase(Locale.ROOT)
        if (lower.contains("/tree/") || lower.contains("/document/")) return true
        if (kind == FieldKind.PATH) return false
        return ABSOLUTE_ROOT_NAMES.any { lower.contains("/$it/") }
    }

    private val ABSOLUTE_ROOT_NAMES = listOf(
        "data",
        "storage",
        "sdcard",
        "sdcard0",
        "mnt",
        "system",
        "proc",
        "external",
    )

    private enum class FieldKind { ID, PATH, OPAQUE_REF, ETAG }

    fun isValidOutcome(outcome: JournalOutcome): Boolean = validateOutcome(outcome) == null

    fun isValidRun(run: JournalRun): Boolean = validateRun(run) == null

    fun isValidEntry(entry: JournalEntry): Boolean = validateEntry(entry) == null

    fun isValidState(state: JournalState): Boolean = validateState(state) == null

    /**
     * Canonical ordering only: runs sorted by run id, entries sorted by entry
     * key. Does not drop or repair anything; invalid/duplicate states remain
     * invalid and are rejected by the codec/validator.
     */
    fun normalizeState(state: JournalState): JournalState = state.copy(
        runs = state.runs.sortedBy { it.runId },
        entries = state.entries.sortedBy { it.entryKey },
    )

    fun findEntry(state: JournalState, entryKey: String): JournalEntry? =
        state.entries.firstOrNull { it.entryKey == entryKey }

    fun findEntry(
        state: JournalState,
        ruleId: String,
        relativePath: String,
        action: JournalAction,
        conflictCopyRel: String? = null,
    ): JournalEntry? = findEntry(
        state,
        entryKeyFor(ruleId, relativePath, action, conflictCopyRel),
    )

    fun entriesForRule(state: JournalState, ruleId: String): List<JournalEntry> =
        state.entries.filter { it.ruleId == ruleId }.sortedBy { it.entryKey }

    fun runsForRule(state: JournalState, ruleId: String): List<JournalRun> =
        state.runs.filter { it.ruleId == ruleId }.sortedBy { it.runId }

    /** Deterministic rule grouping (sorted rule ids, sorted entries per rule). */
    fun entriesGroupedByRule(state: JournalState): Map<String, List<JournalEntry>> =
        state.entries.sortedWith(compareBy({ it.ruleId }, { it.entryKey }))
            .groupBy { it.ruleId }

    fun addOrReplaceRun(state: JournalState, run: JournalRun): JournalState {
        if (!isValidRun(run)) return state
        val replaced = state.runs.filterNot { it.runId == run.runId } + run
        return state.copy(
            updatedAtEpochMs = maxOf(state.updatedAtEpochMs, run.updatedAtEpochMs),
            runs = replaced.sortedBy { it.runId },
        )
    }

    /**
     * Inserts/replaces [entry] by its stable entry key. Invalid entries are
     * ignored fail-closed (the stored state is returned unchanged). Callers
     * remain responsible for [prune]/cap enforcement on new intents.
     */
    fun upsertEntry(state: JournalState, entry: JournalEntry): JournalState {
        if (!isValidEntry(entry)) return state
        val replaced = state.entries.filterNot { it.entryKey == entry.entryKey } + entry
        return state.copy(
            updatedAtEpochMs = maxOf(state.updatedAtEpochMs, entry.updatedAtEpochMs),
            entries = replaced.sortedBy { it.entryKey },
        )
    }

    fun removeEntries(state: JournalState, entryKeys: Set<String>): JournalState {
        if (entryKeys.isEmpty()) return state
        return state.copy(entries = state.entries.filterNot { it.entryKey in entryKeys })
    }

    /**
     * Removes all entries and run headers owned by [ruleId]. Other rules and
     * the corrupt backup/state metadata are untouched.
     */
    fun removeRule(state: JournalState, ruleId: String): JournalState {
        if (ruleId.isBlank()) return state
        return state.copy(
            entries = state.entries.filterNot { it.ruleId == ruleId },
            runs = state.runs.filterNot { it.ruleId == ruleId },
        )
    }

    /**
     * Normalizes an optional persisted generation: missing/negative values
     * fail closed to 0. Values are always non-negative and monotonic.
     */
    fun normalizeConfigGeneration(value: Long?): Long =
        if (value == null || value < 0L) 0L else value

    /** Parses a persisted generation string; invalid/negative values default to 0. */
    fun parseConfigGeneration(raw: String?): Long =
        normalizeConfigGeneration(raw?.trim()?.toLongOrNull())

    fun formatConfigGeneration(value: Long): String =
        normalizeConfigGeneration(value).toString()

    /**
     * Overflow-safe monotonic increment: negative/corrupt inputs normalize to
     * 0 then increment to 1; values at [Long.MAX_VALUE] saturate instead of
     * wrapping negative/zero.
     */
    fun nextConfigGeneration(current: Long): Long {
        val safe = normalizeConfigGeneration(current)
        return if (safe >= Long.MAX_VALUE - 1L) Long.MAX_VALUE else safe + 1L
    }

    /**
     * True only when [expectedGeneration] is a valid non-negative generation
     * equal to the state's generation. Negative sentinels (e.g.
     * [CONFIG_GENERATION_UNAVAILABLE]) never match any valid state.
     */
    fun isCurrentGeneration(state: JournalState, expectedGeneration: Long): Boolean {
        if (expectedGeneration < 0L) return false
        return state.configGeneration == normalizeConfigGeneration(expectedGeneration)
    }

    /**
     * Explicit generation-invalidation helper used by recovery: a matching
     * generation returns [state] unchanged; any mismatch discards all
     * entries/runs fail-closed and records [expectedGeneration].
     */
    fun invalidateForGeneration(state: JournalState, expectedGeneration: Long): JournalState {
        val expected = normalizeConfigGeneration(expectedGeneration)
        if (state.configGeneration == expected) return state
        return reconcileConfigGeneration(state, expected)
    }

    /**
     * Config generation mismatch invalidates the whole journal fail-closed:
     * entries/runs are discarded and the expected generation is recorded; a
     * matching generation returns the state unchanged.
     */
    fun reconcileConfigGeneration(state: JournalState, expectedGeneration: Long): JournalState {
        if (state.configGeneration == expectedGeneration) return state
        return JournalState(
            schemaVersion = SCHEMA_VERSION,
            configGeneration = expectedGeneration,
            updatedAtEpochMs = state.updatedAtEpochMs,
            entries = emptyList(),
            runs = emptyList(),
        )
    }

    /** Marks previous-process ACTIVE runs as INTERRUPTED deterministically. */
    fun markInterruptedRuns(state: JournalState, nowMs: Long): JournalState {
        val ts = if (nowMs < 0L) 0L else nowMs
        var changed = false
        val next = state.runs.map { run ->
            if (run.status == JournalRunStatus.ACTIVE) {
                changed = true
                run.copy(
                    status = JournalRunStatus.INTERRUPTED,
                    updatedAtEpochMs = maxOf(run.updatedAtEpochMs, ts),
                )
            } else {
                run
            }
        }.sortedBy { it.runId }
        if (!changed) return state
        return state.copy(runs = next, updatedAtEpochMs = maxOf(state.updatedAtEpochMs, ts))
    }

    fun staleActiveRuns(
        state: JournalState,
        nowMs: Long,
        staleAfterMs: Long = DEFAULT_RUN_STALE_MS,
    ): List<JournalRun> {
        val window = if (staleAfterMs < 0L) 0L else staleAfterMs
        return state.runs.filter { run ->
            run.status == JournalRunStatus.ACTIVE &&
                nowMs >= run.lastHeartbeatEpochMs &&
                nowMs - run.lastHeartbeatEpochMs >= window
        }.sortedBy { it.runId }
    }

    fun entriesAwaitingMerge(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            it.stage == JournalStage.VERIFIED_DONE ||
                it.stage == JournalStage.INTEGRITY_MARKER
        }

    fun entriesInFlight(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.IN_FLIGHT,
                JournalStage.REMOTE_TRASH_INTENT,
                JournalStage.REMOTE_TRASHED,
                JournalStage.LOCAL_BACKED_UP,
                JournalStage.PROMOTED,
                -> true
                else -> false
            }
        }

    fun entriesNeedingReconciliation(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.IN_FLIGHT,
                JournalStage.REMOTE_TRASH_INTENT,
                JournalStage.REMOTE_TRASHED,
                JournalStage.LOCAL_BACKED_UP,
                JournalStage.PROMOTED,
                JournalStage.VERIFIED_DONE,
                JournalStage.INTEGRITY_MARKER,
                JournalStage.AMBIGUOUS,
                -> true
                else -> false
            }
        }

    fun entriesAmbiguous(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.AMBIGUOUS }

    fun entriesFailed(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.FAILED }

    fun entriesNeedingAttention(state: JournalState): List<JournalEntry> =
        sortedEntries(state) {
            when (it.stage) {
                JournalStage.FAILED,
                JournalStage.NEEDS_ATTENTION,
                JournalStage.AMBIGUOUS,
                -> true
                else -> false
            }
        }

    fun entriesWithTrashIntent(state: JournalState): List<JournalEntry> =
        sortedEntries(state) { it.stage == JournalStage.REMOTE_TRASH_INTENT }

    fun orphanEntries(state: JournalState): List<JournalEntry> {
        val runIds = state.runs.mapTo(HashSet()) { it.runId }
        return sortedEntries(state) { it.runId !in runIds }
    }

    fun orphanRuns(state: JournalState): List<JournalRun> {
        val referenced = state.entries.mapTo(HashSet()) { it.runId }
        return state.runs.filter { it.runId !in referenced }.sortedBy { it.runId }
    }

    fun activeRuns(state: JournalState): List<JournalRun> =
        state.runs.filter {
            it.status == JournalRunStatus.ACTIVE || it.status == JournalRunStatus.PAUSED
        }.sortedBy { it.runId }

    fun terminalRuns(state: JournalState): List<JournalRun> =
        state.runs.filter { it.status == JournalRunStatus.FINISHED }.sortedBy { it.runId }

    fun runsWithPendingCleanup(state: JournalState): List<JournalRun> =
        state.runs.filter { it.pendingCleanup }.sortedBy { it.runId }

    private fun sortedEntries(
        state: JournalState,
        predicate: (JournalEntry) -> Boolean,
    ): List<JournalEntry> = state.entries.filter(predicate).sortedBy { it.entryKey }

    /**
     * Deterministic bounded pruning (no clock extension on rollback: negative
     * ages are clamped by only expiring when `now >= expiresAt`).
     *
     * 1. Deduplicate runs/entries deterministically (full field tie-break),
     *    drop orphan/mismatched entries, expired evictable entries
     *    (`expiresAtEpochMs > 0 && expiresAtEpochMs <= nowMs`; protected stages
     *    never expire by TTL) and stale unreferenced runs. Unreferenced
     *    `FINISHED` runs are dropped immediately; unreferenced `INTERRUPTED`
     *    runs are dropped after [DEFAULT_RUN_TTL_MS]; `ACTIVE`/`PAUSED` and
     *    referenced runs are retained.
     * 2. Enforce [maxRuns]: runs with protected entries are retained; other
     *    runs are kept newest-first then by run id deterministically, and
     *    non-protected entries of dropped runs are discarded.
     * 3. Enforce [maxEntriesPerRule], then [maxEntries], by evicting only
     *    evictable stages in deterministic `(tier, updatedAt, entryKey)`
     *    order; protected entries are never evicted.
     * 4. Enforce [maxBytes] by evicting remaining evictable entries in the
     *    same order. If protected entries/runs alone exceed a cap (including a
     *    custom lower cap), the state is returned over cap so the caller can
     *    fail closed with [TransferJournalCodec.encode] using the same caps
     *    instead of losing recovery-critical intents.
     */
    fun prune(
        state: JournalState,
        nowMs: Long,
        maxEntries: Int = MAX_ENTRIES,
        maxEntriesPerRule: Int = MAX_ENTRIES_PER_RULE,
        maxRuns: Int = MAX_RUNS,
        maxBytes: Int = MAX_SERIALIZED_BYTES,
    ): JournalState {
        val now = if (nowMs < 0L) 0L else nowMs
        val safeMaxEntries = maxEntries.coerceAtLeast(0)
        val safePerRule = maxEntriesPerRule.coerceAtLeast(0)
        val safeMaxRuns = maxRuns.coerceAtLeast(0)
        val safeMaxBytes = maxBytes.coerceAtLeast(0)

        // Deterministic duplicate resolution: protected recovery stages are
        // preferred over evictable duplicates first, then newest updatedAt,
        // then a full-field tie-break independent of input order.
        val dedupRuns = state.runs
            .sortedWith(dedupRunOrder())
            .distinctBy { it.runId }
            .sortedBy { it.runId }
        val runsById = dedupRuns.associateBy { it.runId }
        var entries = state.entries
            .sortedWith(dedupEntryOrder())
            .distinctBy { it.entryKey }
            .filter { entry ->
                val run = runsById[entry.runId] ?: return@filter false
                val expired = entry.expiresAtEpochMs > 0L &&
                    entry.expiresAtEpochMs <= now &&
                    isEvictable(entry)
                entry.ruleId == run.ruleId &&
                    entry.profileId == run.profileId &&
                    entry.bindingHash == run.bindingHash &&
                    !expired
            }
            .sortedBy { it.entryKey }

        var runs = pruneRunsAgainstEntries(dedupRuns, entries, now, safeMaxRuns)
        val keptRunIds = runs.mapTo(HashSet()) { it.runId }
        entries = entries.filter { it.runId in keptRunIds }

        // Per-rule cap: evict only evictable stages in deterministic order.
        val toDrop = HashSet<String>()
        for ((_, group) in entries.groupBy { it.ruleId }) {
            if (group.size <= safePerRule) continue
            var remaining = group.size
            for (candidate in group.filter(::isEvictable).sortedWith(evictionOrder())) {
                if (remaining <= safePerRule) break
                toDrop.add(candidate.entryKey)
                remaining--
            }
        }
        if (toDrop.isNotEmpty()) entries = entries.filterNot { it.entryKey in toDrop }

        // Global entry cap.
        if (entries.size > safeMaxEntries) {
            val current = entries.toMutableList()
            for (candidate in entries.filter(::isEvictable).sortedWith(evictionOrder())) {
                if (current.size <= safeMaxEntries) break
                current.removeAll { it.entryKey == candidate.entryKey }
            }
            entries = current
        }

        // Recompute run headers after entry eviction and enforce the run cap
        // again; protected entries always keep their run header.
        runs = pruneRunsAgainstEntries(runs, entries, now, safeMaxRuns)
        val finalRunIds = runs.mapTo(HashSet()) { it.runId }
        entries = entries.filter { it.runId in finalRunIds }

        var result = state.copy(
            schemaVersion = SCHEMA_VERSION,
            runs = runs.sortedBy { it.runId },
            entries = entries.sortedBy { it.entryKey },
        )

        // Byte cap: only evictable entries can be removed; compute exact
        // encoded byte sizes once (bounded after the count caps).
        if (TransferJournalCodec.encodedStateBytes(result) > safeMaxBytes) {
            result = evictForBytes(result, safeMaxBytes)
        }
        return normalizeState(result)
    }

    private fun pruneRunsAgainstEntries(
        runs: List<JournalRun>,
        entries: List<JournalEntry>,
        now: Long,
        maxRuns: Int,
    ): List<JournalRun> {
        val referenced = entries.mapTo(HashSet()) { it.runId }
        val hasProtected = entries.filter { isProtectedFromEviction(it) }
            .mapTo(HashSet()) { it.runId }
        val retained = runs.filter { run ->
            run.runId in referenced ||
                run.status == JournalRunStatus.ACTIVE ||
                run.status == JournalRunStatus.PAUSED ||
                !(run.status == JournalRunStatus.FINISHED ||
                    (now >= run.updatedAtEpochMs &&
                        now - run.updatedAtEpochMs >= DEFAULT_RUN_TTL_MS))
        }
        if (retained.size <= maxRuns) return retained.sortedBy { it.runId }
        val ordered = retained.sortedWith(
            compareByDescending<JournalRun> { it.runId in hasProtected }
                .thenByDescending { it.runId in referenced }
                .thenByDescending {
                    it.status == JournalRunStatus.ACTIVE || it.status == JournalRunStatus.PAUSED
                }
                .thenByDescending { it.updatedAtEpochMs }
                .thenBy { it.runId },
        )
        val kept = ordered.take(maxRuns).mapTo(HashSet()) { it.runId }
        // Protected entries' runs must never be silently orphaned; keep them
        // so the caller can fail closed rather than lose recovery state.
        val forced = hasProtected - kept
        val result = retained.filter { it.runId in kept || it.runId in forced }
        return result.sortedBy { it.runId }
    }

    private fun evictForBytes(state: JournalState, maxBytes: Int): JournalState {
        val entries = state.entries.toMutableList()
        val candidates = entries.filter(::isEvictable).sortedWith(evictionOrder())
        if (candidates.isEmpty()) return state
        // Compute exact byte contribution per entry once; state overhead is
        // the same JSON with an empty entries array.
        val overhead = TransferJournalCodec.encodedStateBytes(state.copy(entries = emptyList()))
        val sizes = HashMap<String, Int>()
        for (entry in entries) {
            sizes[entry.entryKey] = TransferJournalCodec.encodedEntryBytes(entry)
        }
        var total = overhead + sizes.values.sum() + maxOf(0, entries.size - 1)
        for (candidate in candidates) {
            if (total <= maxBytes) break
            val removedSize = sizes[candidate.entryKey] ?: 0
            entries.removeAll { it.entryKey == candidate.entryKey }
            total -= removedSize + if (entries.isNotEmpty()) 1 else 0
            if (total < 0) total = 0
        }
        return state.copy(entries = entries.sortedBy { it.entryKey })
    }

    /** Evictable stages only; protected recovery stages are never evicted. */
    fun isProtectedFromEviction(entry: JournalEntry): Boolean = !isEvictable(entry)

    fun isEvictable(entry: JournalEntry): Boolean = when (entry.stage) {
        JournalStage.PLANNED,
        JournalStage.FAILED,
        JournalStage.VERIFIED_DONE,
        -> true
        else -> false
    }

    private fun evictionTier(stage: JournalStage): Int = when (stage) {
        JournalStage.PLANNED -> 0
        JournalStage.FAILED -> 1
        JournalStage.VERIFIED_DONE -> 2
        else -> Int.MAX_VALUE
    }

    private fun evictionOrder(): Comparator<JournalEntry> =
        compareBy<JournalEntry> { evictionTier(it.stage) }
            .thenBy { it.updatedAtEpochMs }
            .thenBy { it.entryKey }

    private fun dedupRunOrder(): Comparator<JournalRun> =
        compareByDescending<JournalRun> { it.updatedAtEpochMs }
            .thenBy { it.runId }
            .thenBy { it.ruleId }
            .thenBy { it.profileId }
            .thenBy { it.bindingHash }
            .thenBy { it.ruleIdentityScope }
            .thenBy { it.startedAtEpochMs }
            .thenBy { it.status.ordinal }
            .thenBy { it.phase.ordinal }
            .thenBy { it.source.ordinal }
            .thenBy { it.completedCount }
            .thenBy { it.lastHeartbeatEpochMs }
            .thenBy { it.pendingCleanup }

    private fun dedupEntryOrder(): Comparator<JournalEntry> =
        compareBy<JournalEntry> { if (isProtectedFromEviction(it)) 0 else 1 }
            .thenByDescending { it.updatedAtEpochMs }
            .thenBy { it.entryKey }
            .thenBy { it.runId }
            .thenBy { it.ruleId }
            .thenBy { it.profileId }
            .thenBy { it.bindingHash }
            .thenBy { it.relativePath }
            .thenBy { it.action.ordinal }
            .thenBy { it.stage.ordinal }
            .thenBy { it.conflictStage?.ordinal ?: -1 }
            .thenBy { it.localSize }
            .thenBy { it.localModified }
            .thenBy { it.localHash }
            .thenBy { it.remoteSize }
            .thenBy { it.remoteEtag }
            .thenBy { it.remoteModified }
            .thenBy { it.resumeKey }
            .thenBy { it.tempNameKind.ordinal }
            .thenBy { it.sidecarPresent }
            .thenBy { it.spoolRef }
            .thenBy { it.conflictCopyRel }
            .thenBy { it.backupRef }
            .thenBy { it.chunkRef }
            .thenBy { it.attemptCount }
            .thenBy { it.firstAttemptAtEpochMs }
            .thenBy { it.expiresAtEpochMs }
            .thenComparator { a, b ->
                compareOutcomesForTieBreak(a.outcome, b.outcome)
            }
            .thenComparator { a, b ->
                compareOutcomesForTieBreak(a.conflictCopyOutcome, b.conflictCopyOutcome)
            }
            .thenBy { it.errorClass?.ordinal ?: -1 }
            .thenBy { it.integrity }

    private fun compareOutcomesForTieBreak(
        a: JournalOutcome?,
        b: JournalOutcome?,
    ): Int {
        if (a === b) return 0
        if (a == null) return -1
        if (b == null) return 1
        var result = a.direction.ordinal.compareTo(b.direction.ordinal)
        if (result != 0) return result
        result = a.localSize.compareTo(b.localSize)
        if (result != 0) return result
        result = a.localModified.compareTo(b.localModified)
        if (result != 0) return result
        result = a.remoteSize.compareTo(b.remoteSize)
        if (result != 0) return result
        result = a.remoteModified.compareTo(b.remoteModified)
        if (result != 0) return result
        result = compareNullableForTieBreak(a.remoteEtag, b.remoteEtag)
        if (result != 0) return result
        result = compareNullableForTieBreak(a.localHash, b.localHash)
        if (result != 0) return result
        result = a.integrityMismatch.compareTo(b.integrityMismatch)
        if (result != 0) return result
        result = a.tombstone.compareTo(b.tombstone)
        if (result != 0) return result
        result = compareNullableForTieBreak(a.removedRelativePath, b.removedRelativePath)
        if (result != 0) return result
        result = a.checksumVerified.compareTo(b.checksumVerified)
        if (result != 0) return result
        return a.ambiguousRecovery.compareTo(b.ambiguousRecovery)
    }

    private fun compareNullableForTieBreak(a: String?, b: String?): Int = when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> a.compareTo(b)
    }

    /** Stage classification helpers for recovery/UI callers. */
    fun isTerminalStage(stage: JournalStage): Boolean = when (stage) {
        JournalStage.VERIFIED_DONE,
        JournalStage.INTEGRITY_MARKER,
        JournalStage.FAILED,
        JournalStage.NEEDS_ATTENTION,
        -> true
        else -> false
    }

    fun isActiveStage(stage: JournalStage): Boolean = when (stage) {
        JournalStage.PLANNED,
        JournalStage.IN_FLIGHT,
        JournalStage.REMOTE_TRASH_INTENT,
        JournalStage.REMOTE_TRASHED,
        JournalStage.LOCAL_BACKED_UP,
        JournalStage.PROMOTED,
        JournalStage.AMBIGUOUS,
        -> true
        else -> false
    }

    fun isActiveRun(run: JournalRun): Boolean =
        run.status == JournalRunStatus.ACTIVE || run.status == JournalRunStatus.PAUSED

    fun isTerminalRun(run: JournalRun): Boolean = run.status == JournalRunStatus.FINISHED

    private fun expectedOutcomeDirection(action: JournalAction): JournalOutcomeDirection =
        when (action) {
            JournalAction.DOWNLOAD,
            JournalAction.REPLACE_DOWNLOAD,
            JournalAction.CONFLICT_COPY,
            JournalAction.CONFLICT_RESTORE,
            -> JournalOutcomeDirection.DOWNLOAD
            JournalAction.UPLOAD,
            JournalAction.REPLACE_UPLOAD,
            JournalAction.DELETE_REMOTE,
            JournalAction.DELETE_LOCAL,
            JournalAction.EXPIRY_DELETE,
            -> JournalOutcomeDirection.UPLOAD
        }

    fun validateOutcome(outcome: JournalOutcome): JournalCodecError? {
        if (outcome.localSize < 0L || outcome.localModified < 0L ||
            outcome.remoteSize < 0L || outcome.remoteModified < 0L
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        outcome.remoteEtag?.let {
            checkField(it, MAX_ETAG_CHARS, FieldKind.ETAG)?.let { e -> return e }
        }
        outcome.localHash?.let {
            if (!isLowerHex(it, MAX_LOCAL_HASH_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        outcome.removedRelativePath?.let {
            checkField(it, MAX_RELATIVE_PATH_CHARS, FieldKind.PATH)?.let { e -> return e }
        }
        if (outcome.tombstone && outcome.removedRelativePath != null) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateRun(run: JournalRun): JournalCodecError? {
        checkField(run.runId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        checkField(run.ruleId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        checkField(run.profileId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        if (!isLowerHex(run.bindingHash, MAX_BINDING_HASH_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        if (!isLowerHex(run.ruleIdentityScope, MAX_SCOPE_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        if (run.startedAtEpochMs < 0L || run.updatedAtEpochMs < run.startedAtEpochMs ||
            run.lastHeartbeatEpochMs < run.startedAtEpochMs ||
            run.lastHeartbeatEpochMs > run.updatedAtEpochMs
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        if (run.completedCount !in 0..MAX_COMPLETED_COUNT) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateEntry(entry: JournalEntry): JournalCodecError? {
        checkText(entry.entryKey, MAX_ENTRY_KEY_CHARS)?.let { return it }
        if (!isLowerHex(entry.entryKey, MAX_ENTRY_KEY_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        checkField(entry.runId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        checkField(entry.ruleId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        checkField(entry.profileId, MAX_ID_CHARS, FieldKind.ID)?.let { return it }
        if (!isLowerHex(entry.bindingHash, MAX_BINDING_HASH_CHARS)) {
            return JournalCodecError.INVALID_FIELD
        }
        checkField(entry.relativePath, MAX_RELATIVE_PATH_CHARS, FieldKind.PATH)?.let { return it }
        if (entry.localSize < 0L || entry.localModified < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.remoteSize != null && entry.remoteSize < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.remoteModified != null && entry.remoteModified < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        entry.localHash?.let {
            if (!isLowerHex(it, MAX_LOCAL_HASH_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        entry.remoteEtag?.let {
            checkField(it, MAX_ETAG_CHARS, FieldKind.ETAG)?.let { e -> return e }
        }
        entry.resumeKey?.let {
            if (!isLowerHex(it, MAX_RESUME_KEY_CHARS)) return JournalCodecError.INVALID_FIELD
        }
        if ((entry.sidecarPresent || entry.tempNameKind != JournalTempNameKind.NONE) &&
            entry.resumeKey == null
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        entry.spoolRef?.let {
            checkField(it, MAX_REF_CHARS, FieldKind.OPAQUE_REF)?.let { e -> return e }
        }
        entry.backupRef?.let {
            checkField(it, MAX_REF_CHARS, FieldKind.PATH)?.let { e -> return e }
        }
        entry.chunkRef?.let {
            checkField(it, MAX_REF_CHARS, FieldKind.OPAQUE_REF)?.let { e -> return e }
        }
        entry.conflictCopyRel?.let {
            checkField(it, MAX_RELATIVE_PATH_CHARS, FieldKind.PATH)?.let { e -> return e }
        }
        entry.conflictCopyOutcome?.let {
            validateOutcome(it)?.let { e -> return e }
            if (it.direction != JournalOutcomeDirection.UPLOAD) {
                return JournalCodecError.INVALID_FIELD
            }
            if (it.tombstone || it.removedRelativePath != null) {
                return JournalCodecError.INVALID_FIELD
            }
        }
        entry.outcome?.let {
            validateOutcome(it)?.let { e -> return e }
            if (it.direction != expectedOutcomeDirection(entry.action)) {
                return JournalCodecError.INVALID_FIELD
            }
        }

        if (entry.attemptCount !in 0..MAX_ATTEMPT_COUNT) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.firstAttemptAtEpochMs < 0L || entry.updatedAtEpochMs < 0L ||
            entry.expiresAtEpochMs <= 0L
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        if (entry.firstAttemptAtEpochMs > entry.updatedAtEpochMs ||
            entry.expiresAtEpochMs < entry.updatedAtEpochMs
        ) {
            return JournalCodecError.INVALID_FIELD
        }

        val conflictAction = entry.action == JournalAction.CONFLICT_COPY ||
            entry.action == JournalAction.CONFLICT_RESTORE
        if (conflictAction) {
            if (entry.conflictCopyRel == null || entry.conflictStage == null) {
                return JournalCodecError.INVALID_FIELD
            }
            if (entry.conflictCopyRel == entry.relativePath) {
                return JournalCodecError.INVALID_FIELD
            }
            if (entry.stage == JournalStage.PLANNED &&
                entry.conflictStage != JournalConflictStage.INTENT
            ) {
                return JournalCodecError.INVALID_FIELD
            }
        } else {
            if (entry.conflictCopyRel != null || entry.conflictStage != null ||
                entry.conflictCopyOutcome != null
            ) {
                return JournalCodecError.INVALID_FIELD
            }
        }
        val copyOutcomeAllowed = conflictAction &&
            entry.conflictStage!!.ordinal >= JournalConflictStage.COPY_UPLOADED.ordinal
        val copyOutcomeRequired = copyOutcomeAllowed &&
            entry.stage != JournalStage.INTEGRITY_MARKER &&
            entry.stage != JournalStage.PLANNED
        if (entry.conflictCopyOutcome != null && !copyOutcomeAllowed) {
            return JournalCodecError.INVALID_FIELD
        }
        if (copyOutcomeRequired && entry.conflictCopyOutcome == null) {
            return JournalCodecError.INVALID_FIELD
        }

        val errorClassAllowed = entry.stage == JournalStage.FAILED ||
            entry.stage == JournalStage.NEEDS_ATTENTION ||
            entry.stage == JournalStage.INTEGRITY_MARKER
        if (!errorClassAllowed && entry.errorClass != null) {
            return JournalCodecError.INVALID_FIELD
        }

        when (entry.stage) {
            JournalStage.PLANNED -> {
                if (entry.outcome != null || entry.conflictCopyOutcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.errorClass != null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount != 0) return JournalCodecError.INVALID_FIELD
                if (entry.firstAttemptAtEpochMs != 0L) {
                    return JournalCodecError.INVALID_FIELD
                }
            }
            JournalStage.VERIFIED_DONE -> {
                val outcome = entry.outcome ?: return JournalCodecError.INVALID_FIELD
                if (outcome.integrityMismatch || entry.integrity) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.errorClass != null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
                when (entry.action) {
                    JournalAction.EXPIRY_DELETE -> {
                        if (!outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    JournalAction.DELETE_REMOTE,
                    JournalAction.DELETE_LOCAL,
                    -> {
                        if (outcome.tombstone ||
                            outcome.removedRelativePath != entry.relativePath
                        ) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    JournalAction.CONFLICT_COPY,
                    JournalAction.CONFLICT_RESTORE,
                    -> {
                        if (entry.conflictStage != JournalConflictStage.DONE) {
                            return JournalCodecError.INVALID_FIELD
                        }
                        if (entry.conflictCopyOutcome == null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                        if (outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                    else -> {
                        if (outcome.tombstone || outcome.removedRelativePath != null) {
                            return JournalCodecError.INVALID_FIELD
                        }
                    }
                }
            }
            JournalStage.INTEGRITY_MARKER -> {
                val outcome = entry.outcome ?: return JournalCodecError.INVALID_FIELD
                if (!entry.integrity || !outcome.integrityMismatch) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.errorClass != JournalErrorClass.INTEGRITY_MISMATCH) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
                if (conflictAction && entry.conflictCopyOutcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
            }
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
            -> {
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.errorClass == null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
            JournalStage.AMBIGUOUS -> {
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.errorClass != null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
            else -> {
                // IN_FLIGHT, REMOTE_TRASH_INTENT, REMOTE_TRASHED,
                // LOCAL_BACKED_UP, PROMOTED.
                if (entry.outcome != null) {
                    return JournalCodecError.INVALID_FIELD
                }
                if (entry.integrity) return JournalCodecError.INVALID_FIELD
                if (entry.errorClass != null) return JournalCodecError.INVALID_FIELD
                if (entry.attemptCount < 1) return JournalCodecError.INVALID_FIELD
            }
        }

        if (conflictAction) {
            val conflictStage = entry.conflictStage!!
            if (conflictStage == JournalConflictStage.DONE &&
                entry.stage != JournalStage.VERIFIED_DONE
            ) {
                return JournalCodecError.INVALID_FIELD
            }
        }

        if (entry.entryKey != entryKeyFor(
                entry.ruleId,
                entry.relativePath,
                entry.action,
                entry.conflictCopyRel,
            )
        ) {
            return JournalCodecError.INVALID_FIELD
        }
        return null
    }

    fun validateState(
        state: JournalState,
        maxEntries: Int = MAX_ENTRIES,
        maxEntriesPerRule: Int = MAX_ENTRIES_PER_RULE,
        maxRuns: Int = MAX_RUNS,
    ): JournalCodecError? {
        if (state.schemaVersion != SCHEMA_VERSION) return JournalCodecError.UNSUPPORTED_VERSION
        if (state.configGeneration < 0L || state.updatedAtEpochMs < 0L) {
            return JournalCodecError.INVALID_FIELD
        }
        val safeMaxEntries = maxEntries.coerceAtLeast(0)
        val safePerRule = maxEntriesPerRule.coerceAtLeast(0)
        val safeMaxRuns = maxRuns.coerceAtLeast(0)
        if (state.runs.size > safeMaxRuns) return JournalCodecError.CAP_EXCEEDED
        if (state.entries.size > safeMaxEntries) return JournalCodecError.CAP_EXCEEDED
        val runIds = HashSet<String>()
        for (run in state.runs) {
            validateRun(run)?.let { return it }
            if (!runIds.add(run.runId)) return JournalCodecError.DUPLICATE_RUN
        }
        val runsById = state.runs.associateBy { it.runId }
        val entryKeys = HashSet<String>()
        val perRule = HashMap<String, Int>()
        for (entry in state.entries) {
            validateEntry(entry)?.let { return it }
            if (!entryKeys.add(entry.entryKey)) return JournalCodecError.DUPLICATE_ENTRY
            val run = runsById[entry.runId] ?: return JournalCodecError.ORPHAN_ENTRY
            if (entry.ruleId != run.ruleId || entry.profileId != run.profileId ||
                entry.bindingHash != run.bindingHash
            ) {
                return JournalCodecError.INVALID_STATE
            }
            val count = (perRule[entry.ruleId] ?: 0) + 1
            if (count > safePerRule) return JournalCodecError.CAP_EXCEEDED
            perRule[entry.ruleId] = count
        }
        return null
    }

    /**
     * Validates an entry stage transition. Same-stage updates are allowed;
     * otherwise transitions follow a conservative forward DAG and conflict
     * transactions must never move their [JournalConflictStage] backward.
     * Immutable identity/binding fields and attempt counts must not regress.
     */
    fun validateTransition(from: JournalEntry, to: JournalEntry): JournalTransitionError? {
        if (!isValidEntry(to)) return JournalTransitionError.INVALID_TARGET
        if (from.entryKey != to.entryKey ||
            from.runId != to.runId ||
            from.ruleId != to.ruleId ||
            from.profileId != to.profileId ||
            from.bindingHash != to.bindingHash ||
            from.relativePath != to.relativePath ||
            from.action != to.action ||
            from.conflictCopyRel != to.conflictCopyRel
        ) {
            return JournalTransitionError.INVALID_TRANSITION
        }
        if (to.attemptCount < from.attemptCount) return JournalTransitionError.INVALID_TRANSITION
        if (to.stage != from.stage && to.stage !in allowedNextStages(from.stage)) {
            return JournalTransitionError.INVALID_TRANSITION
        }
        val fromConflict = from.conflictStage
        val toConflict = to.conflictStage
        if (fromConflict != null && toConflict != null &&
            toConflict.ordinal < fromConflict.ordinal
        ) {
            return JournalTransitionError.INVALID_CONFLICT_TRANSITION
        }
        return null
    }

    fun canTransition(from: JournalEntry, to: JournalEntry): Boolean =
        validateTransition(from, to) == null

    private fun allowedNextStages(stage: JournalStage): Set<JournalStage> = when (stage) {
        JournalStage.PLANNED -> setOf(
            JournalStage.IN_FLIGHT,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.IN_FLIGHT -> setOf(
            JournalStage.REMOTE_TRASH_INTENT,
            JournalStage.REMOTE_TRASHED,
            JournalStage.LOCAL_BACKED_UP,
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.REMOTE_TRASH_INTENT -> setOf(
            JournalStage.REMOTE_TRASHED,
            JournalStage.IN_FLIGHT,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.REMOTE_TRASHED -> setOf(
            JournalStage.LOCAL_BACKED_UP,
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
            JournalStage.IN_FLIGHT,
        )
        JournalStage.LOCAL_BACKED_UP -> setOf(
            JournalStage.PROMOTED,
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.PROMOTED -> setOf(
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.AMBIGUOUS -> setOf(
            JournalStage.VERIFIED_DONE,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
        )
        JournalStage.VERIFIED_DONE,
        JournalStage.INTEGRITY_MARKER,
        JournalStage.FAILED,
        JournalStage.NEEDS_ATTENTION,
        -> emptySet()
    }

    private fun checkField(
        value: String,
        maxChars: Int,
        kind: FieldKind,
    ): JournalCodecError? {
        checkText(value, maxChars)?.let { return it }
        if (kind == FieldKind.PATH) {
            if (value.isBlank() || !SafetyPaths.isSafeRelativePath(value)) {
                return JournalCodecError.INVALID_FIELD
            }
            if (containsAbsoluteOrSafMarker(value, kind)) {
                return JournalCodecError.PROHIBITED_CONTENT
            }
            return null
        }
        if (containsAbsoluteOrSafMarker(value, kind)) {
            return JournalCodecError.PROHIBITED_CONTENT
        }
        return when (kind) {
            FieldKind.ID -> if (value.isBlank() || !ID_PATTERN.matches(value)) {
                JournalCodecError.INVALID_FIELD
            } else {
                null
            }
            FieldKind.PATH -> null
            FieldKind.OPAQUE_REF -> if (value.isBlank() || !SafetyPaths.isSafeSegment(value)) {
                JournalCodecError.INVALID_FIELD
            } else {
                null
            }
            FieldKind.ETAG -> if (value.isBlank()) JournalCodecError.INVALID_FIELD else null
        }
    }

    private fun checkRelativePath(value: String, maxChars: Int): JournalCodecError? =
        checkField(value, maxChars, FieldKind.PATH)

    private fun checkOpaqueRef(value: String, maxChars: Int): JournalCodecError? =
        checkField(value, maxChars, FieldKind.OPAQUE_REF)

    private fun checkText(value: String, maxChars: Int): JournalCodecError? {
        if (!isWellFormedUtf16(value)) return JournalCodecError.INVALID_UTF8
        if (value.length > maxChars) return JournalCodecError.CAP_EXCEEDED
        if (value.any { it.isISOControl() }) return JournalCodecError.INVALID_FIELD
        if (containsProhibitedContent(value)) return JournalCodecError.PROHIBITED_CONTENT
        return null
    }

    internal fun isWellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) {
                    return false
                }
                i += 2
            } else if (Character.isLowSurrogate(c)) {
                return false
            } else {
                i++
            }
        }
        return true
    }

    internal fun toHexLower(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}

@Serializable
enum class JournalAction {
    UPLOAD,
    REPLACE_UPLOAD,
    DOWNLOAD,
    REPLACE_DOWNLOAD,
    DELETE_REMOTE,
    DELETE_LOCAL,
    EXPIRY_DELETE,
    CONFLICT_COPY,
    CONFLICT_RESTORE,
}

@Serializable
enum class JournalStage {
    PLANNED,
    IN_FLIGHT,
    REMOTE_TRASH_INTENT,
    REMOTE_TRASHED,
    LOCAL_BACKED_UP,
    PROMOTED,
    VERIFIED_DONE,
    INTEGRITY_MARKER,
    AMBIGUOUS,
    FAILED,
    NEEDS_ATTENTION,
}

@Serializable
enum class JournalConflictStage {
    INTENT,
    COPY_LOCAL,
    COPY_UPLOADED,
    CANONICAL_RESTORE_STARTED,
    CANONICAL_RESTORED,
    DONE,
}

@Serializable
enum class JournalRunStatus { ACTIVE, INTERRUPTED, PAUSED, FINISHED }

@Serializable
enum class JournalRunPhase { SCANNING, TRANSFERRING, CONFLICT, DELETING, CLEANUP }

@Serializable
enum class JournalRunSource { PERIODIC, MANUAL, RETRY, AUTOMATION }

@Serializable
enum class JournalOutcomeDirection { UPLOAD, DOWNLOAD, BASELINE }

@Serializable
enum class JournalErrorClass {
    NETWORK,
    TIMEOUT,
    CONFLICT,
    PRECONDITION_FAILED,
    INTEGRITY_MISMATCH,
    PERMISSION_DENIED,
    QUOTA,
    IO,
    STORAGE_FULL,
    JOURNAL_FULL,
    UNSUPPORTED,
    INTERRUPTED,
    CANCELLED,
    UNKNOWN,
}

@Serializable
enum class JournalTempNameKind { NONE, STABLE, RANDOM }

@Serializable
enum class JournalTransitionError {
    INVALID_TARGET,
    INVALID_TRANSITION,
    INVALID_CONFLICT_TRANSITION,
}

@Serializable
data class JournalOutcome(
    val direction: JournalOutcomeDirection,
    val localSize: Long = 0L,
    val localModified: Long = 0L,
    val remoteSize: Long = 0L,
    val remoteModified: Long = 0L,
    val remoteEtag: String? = null,
    val localHash: String? = null,
    val integrityMismatch: Boolean = false,
    val tombstone: Boolean = false,
    val removedRelativePath: String? = null,
    val checksumVerified: Boolean = false,
    val ambiguousRecovery: Boolean = false,
) {
    /** Redacted: never prints paths, ETags or hashes. */
    override fun toString(): String =
        "JournalOutcome(direction=$direction, localSize=$localSize, " +
            "remoteSize=$remoteSize, integrityMismatch=$integrityMismatch, " +
            "tombstone=$tombstone, removed=${removedRelativePath != null}, " +
            "checksumVerified=$checksumVerified, ambiguousRecovery=$ambiguousRecovery)"
}

@Serializable
data class JournalEntry(
    val entryKey: String,
    val runId: String,
    val ruleId: String,
    val profileId: String,
    val bindingHash: String,
    val relativePath: String,
    val action: JournalAction,
    val stage: JournalStage,
    val conflictStage: JournalConflictStage? = null,
    val localSize: Long = 0L,
    val localModified: Long = 0L,
    val localHash: String? = null,
    val remoteSize: Long? = null,
    val remoteEtag: String? = null,
    val remoteModified: Long? = null,
    val resumeKey: String? = null,
    val tempNameKind: JournalTempNameKind = JournalTempNameKind.NONE,
    val sidecarPresent: Boolean = false,
    val spoolRef: String? = null,
    val conflictCopyRel: String? = null,
    val backupRef: String? = null,
    val chunkRef: String? = null,
    val attemptCount: Int = 0,
    val firstAttemptAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long = 0L,
    val outcome: JournalOutcome? = null,
    val conflictCopyOutcome: JournalOutcome? = null,
    val errorClass: JournalErrorClass? = null,
    val integrity: Boolean = false,
) {
    /** Redacted: never prints paths, refs, IDs, ETags, hashes or secrets. */
    override fun toString(): String =
        "JournalEntry(action=$action, stage=$stage, " +
            "conflictStage=$conflictStage, attemptCount=$attemptCount, " +
            "updatedAtEpochMs=$updatedAtEpochMs, expiresAtEpochMs=$expiresAtEpochMs, " +
            "integrity=$integrity, hasOutcome=${outcome != null}, " +
            "hasConflictCopyOutcome=${conflictCopyOutcome != null}, " +
            "hasLocalHash=${localHash != null}, hasRemoteEtag=${remoteEtag != null}, " +
            "hasRefs=${spoolRef != null || backupRef != null || chunkRef != null})"
}

@Serializable
data class JournalRun(
    val runId: String,
    val ruleId: String,
    val profileId: String,
    val bindingHash: String,
    val ruleIdentityScope: String,
    val startedAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val status: JournalRunStatus = JournalRunStatus.ACTIVE,
    val phase: JournalRunPhase = JournalRunPhase.SCANNING,
    val source: JournalRunSource = JournalRunSource.PERIODIC,
    val completedCount: Int = 0,
    val lastHeartbeatEpochMs: Long = startedAtEpochMs,
    val pendingCleanup: Boolean = false,
) {
    /** Redacted: counts/enums only; never IDs, hashes or scopes. */
    override fun toString(): String =
        "JournalRun(status=$status, phase=$phase, source=$source, " +
            "completedCount=$completedCount, pendingCleanup=$pendingCleanup, " +
            "updatedAtEpochMs=$updatedAtEpochMs)"
}

@Serializable(with = JournalStateSerializer::class)
class JournalState(
    val schemaVersion: Int = TransferJournalCodec.SCHEMA_VERSION,
    val configGeneration: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    entries: List<JournalEntry> = emptyList(),
    runs: List<JournalRun> = emptyList(),
) {
    /** Defensive immutable snapshot; caller list mutation cannot alter the state. */
    val entries: List<JournalEntry> =
        Collections.unmodifiableList(ArrayList(entries))

    /** Defensive immutable snapshot; caller list mutation cannot alter the state. */
    val runs: List<JournalRun> =
        Collections.unmodifiableList(ArrayList(runs))

    fun copy(
        schemaVersion: Int = this.schemaVersion,
        configGeneration: Long = this.configGeneration,
        updatedAtEpochMs: Long = this.updatedAtEpochMs,
        entries: List<JournalEntry> = this.entries,
        runs: List<JournalRun> = this.runs,
    ): JournalState = JournalState(
        schemaVersion = schemaVersion,
        configGeneration = configGeneration,
        updatedAtEpochMs = updatedAtEpochMs,
        entries = entries,
        runs = runs,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is JournalState) return false
        return schemaVersion == other.schemaVersion &&
            configGeneration == other.configGeneration &&
            updatedAtEpochMs == other.updatedAtEpochMs &&
            entries == other.entries &&
            runs == other.runs
    }

    override fun hashCode(): Int {
        var result = schemaVersion
        result = 31 * result + configGeneration.hashCode()
        result = 31 * result + updatedAtEpochMs.hashCode()
        result = 31 * result + entries.hashCode()
        result = 31 * result + runs.hashCode()
        return result
    }

    /** Redacted: counts only; never paths/refs/secrets or raw generation counter. */
    override fun toString(): String =
        "JournalState(schemaVersion=$schemaVersion, " +
            "configGeneration=<redacted>, updatedAtEpochMs=$updatedAtEpochMs, " +
            "entries=${entries.size}, runs=${runs.size})"

}

@Serializable
private data class JournalStateSurrogate(
    val schemaVersion: Int,
    val configGeneration: Long,
    val updatedAtEpochMs: Long,
    val entries: List<JournalEntry>,
    val runs: List<JournalRun>,
)

object JournalStateSerializer : KSerializer<JournalState> {
    override val descriptor: SerialDescriptor =
        JournalStateSurrogate.serializer().descriptor

    override fun serialize(encoder: Encoder, value: JournalState) {
        encoder.encodeSerializableValue(
            JournalStateSurrogate.serializer(),
            JournalStateSurrogate(
                schemaVersion = value.schemaVersion,
                configGeneration = value.configGeneration,
                updatedAtEpochMs = value.updatedAtEpochMs,
                entries = value.entries,
                runs = value.runs,
            ),
        )
    }

    override fun deserialize(decoder: Decoder): JournalState {
        val surrogate = decoder.decodeSerializableValue(JournalStateSurrogate.serializer())
        return JournalState(
            schemaVersion = surrogate.schemaVersion,
            configGeneration = surrogate.configGeneration,
            updatedAtEpochMs = surrogate.updatedAtEpochMs,
            entries = surrogate.entries,
            runs = surrogate.runs,
        )
    }
}

sealed interface JournalDecodeResult {
    data class Valid(val state: JournalState) : JournalDecodeResult
    data class Invalid(val reason: JournalCodecError) : JournalDecodeResult
}

sealed interface JournalEncodeResult {
    data class Valid(val json: String) : JournalEncodeResult {
        /** Redacted: prints only the JSON length in UTF-16 chars, never content. */
        override fun toString(): String =
            "JournalEncodeResult.Valid(chars=${json.length})"
    }
    data class Invalid(val reason: JournalCodecError) : JournalEncodeResult
}

enum class JournalCodecError {
    EMPTY,
    INVALID_UTF8,
    OVERSIZED,
    MALFORMED_JSON,
    DUPLICATE_KEY,
    DEPTH_EXCEEDED,
    UNSUPPORTED_VERSION,
    INVALID_SCHEMA,
    INVALID_FIELD,
    PROHIBITED_CONTENT,
    CAP_EXCEEDED,
    DUPLICATE_ENTRY,
    DUPLICATE_RUN,
    ORPHAN_ENTRY,
    INVALID_STATE,
}

/**
 * Strict deterministic codec for the schema-v1 transfer journal.
 *
 * Decode accepts only schemaVersion=1 JSON with no unknown fields, no duplicate
 * object keys, bounded nesting/size/fields and fully valid entries/runs. Any
 * failure returns [JournalDecodeResult.Invalid] with a stable reason and never
 * throws for untrusted input. Encode validates/canonicalizes and rejects
 * prohibited content, invalid states, cap violations or oversized output.
 */
object TransferJournalCodec {
    const val SCHEMA_VERSION = TransferJournal.SCHEMA_VERSION

    private val journalJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        allowStructuredMapKeys = false
    }

    fun encode(
        state: JournalState,
        maxEntries: Int = TransferJournal.MAX_ENTRIES,
        maxEntriesPerRule: Int = TransferJournal.MAX_ENTRIES_PER_RULE,
        maxRuns: Int = TransferJournal.MAX_RUNS,
        maxBytes: Int = TransferJournal.MAX_SERIALIZED_BYTES,
    ): JournalEncodeResult {
        TransferJournal.validateState(
            state,
            maxEntries = maxEntries,
            maxEntriesPerRule = maxEntriesPerRule,
            maxRuns = maxRuns,
        )?.let { return JournalEncodeResult.Invalid(it) }
        val canonical = TransferJournal.normalizeState(state)
        val json = try {
            journalJson.encodeToString(JournalState.serializer(), canonical)
        } catch (_: Exception) {
            return JournalEncodeResult.Invalid(JournalCodecError.INVALID_STATE)
        }
        if (utf8ByteLengthExceeds(json, maxBytes.coerceAtLeast(0))) {
            return JournalEncodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        return JournalEncodeResult.Valid(json)
    }

    fun encodeOrNull(state: JournalState): String? =
        (encode(state) as? JournalEncodeResult.Valid)?.json

    fun decode(raw: String?): JournalDecodeResult {
        if (raw == null || raw.isEmpty()) return JournalDecodeResult.Invalid(JournalCodecError.EMPTY)
        if (raw.length > TransferJournal.MAX_SERIALIZED_BYTES ||
            utf8ByteLengthExceeds(raw, TransferJournal.MAX_SERIALIZED_BYTES)
        ) {
            return JournalDecodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        if (!TransferJournal.isWellFormedUtf16(raw)) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_UTF8)
        }
        scanJson(raw)?.let { return JournalDecodeResult.Invalid(it) }
        val element = try {
            journalJson.parseToJsonElement(raw)
        } catch (_: Exception) {
            return JournalDecodeResult.Invalid(JournalCodecError.MALFORMED_JSON)
        }
        if (element !is JsonObject) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        }
        val versionElement = element["schemaVersion"]
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        val versionPrimitive = versionElement as? JsonPrimitive
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        if (versionPrimitive.isString) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        }
        val version = versionPrimitive.content.toIntOrNull()
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_FIELD)
        if (version != SCHEMA_VERSION) {
            return JournalDecodeResult.Invalid(JournalCodecError.UNSUPPORTED_VERSION)
        }
        validateRawShape(element)?.let { return JournalDecodeResult.Invalid(it) }
        val state = try {
            journalJson.decodeFromJsonElement(JournalState.serializer(), element)
        } catch (_: Exception) {
            return JournalDecodeResult.Invalid(JournalCodecError.INVALID_SCHEMA)
        }
        TransferJournal.validateState(state)?.let {
            return JournalDecodeResult.Invalid(it)
        }
        return JournalDecodeResult.Valid(TransferJournal.normalizeState(state))
    }

    fun decode(bytes: ByteArray?): JournalDecodeResult {
        if (bytes == null || bytes.isEmpty()) {
            return JournalDecodeResult.Invalid(JournalCodecError.EMPTY)
        }
        if (bytes.size > TransferJournal.MAX_SERIALIZED_BYTES) {
            return JournalDecodeResult.Invalid(JournalCodecError.OVERSIZED)
        }
        val text = decodeUtf8Strict(bytes)
            ?: return JournalDecodeResult.Invalid(JournalCodecError.INVALID_UTF8)
        return decode(text)
    }

    // Schema v1 requires the exact canonical field set at every object level;
    // missing fields (which kotlinx would otherwise default) and unknown
    // fields both fail closed.
    private val STATE_KEYS = setOf(
        "schemaVersion", "configGeneration", "updatedAtEpochMs", "entries", "runs",
    )
    private val RUN_KEYS = setOf(
        "runId", "ruleId", "profileId", "bindingHash", "ruleIdentityScope",
        "startedAtEpochMs", "updatedAtEpochMs", "status", "phase", "source",
        "completedCount", "lastHeartbeatEpochMs", "pendingCleanup",
    )
    private val ENTRY_KEYS = setOf(
        "entryKey", "runId", "ruleId", "profileId", "bindingHash", "relativePath",
        "action", "stage", "conflictStage", "localSize", "localModified",
        "localHash", "remoteSize", "remoteEtag", "remoteModified", "resumeKey",
        "tempNameKind", "sidecarPresent", "spoolRef", "conflictCopyRel",
        "backupRef", "chunkRef", "attemptCount", "firstAttemptAtEpochMs",
        "updatedAtEpochMs", "expiresAtEpochMs", "outcome", "conflictCopyOutcome",
        "errorClass", "integrity",
    )
    private val OUTCOME_KEYS = setOf(
        "direction", "localSize", "localModified", "remoteSize", "remoteModified",
        "remoteEtag", "localHash", "integrityMismatch", "tombstone",
        "removedRelativePath", "checksumVerified", "ambiguousRecovery",
    )

    private fun hasExactKeys(obj: JsonObject, expected: Set<String>): Boolean =
        obj.size == expected.size && obj.keys.containsAll(expected)

    private fun validateRawShape(root: JsonObject): JournalCodecError? {
        if (!hasExactKeys(root, STATE_KEYS)) return JournalCodecError.INVALID_SCHEMA
        val entries = root["entries"] as? JsonArray ?: return JournalCodecError.INVALID_SCHEMA
        for (item in entries) {
            val entry = item as? JsonObject ?: return JournalCodecError.INVALID_SCHEMA
            if (!hasExactKeys(entry, ENTRY_KEYS)) return JournalCodecError.INVALID_SCHEMA
            if (!hasValidOutcomeShape(entry["outcome"])) return JournalCodecError.INVALID_SCHEMA
            if (!hasValidOutcomeShape(entry["conflictCopyOutcome"])) {
                return JournalCodecError.INVALID_SCHEMA
            }
        }
        val runs = root["runs"] as? JsonArray ?: return JournalCodecError.INVALID_SCHEMA
        for (item in runs) {
            val run = item as? JsonObject ?: return JournalCodecError.INVALID_SCHEMA
            if (!hasExactKeys(run, RUN_KEYS)) return JournalCodecError.INVALID_SCHEMA
        }
        return null
    }

    private fun hasValidOutcomeShape(element: Any?): Boolean =
        when (element) {
            JsonNull -> true
            is JsonObject -> hasExactKeys(element, OUTCOME_KEYS)
            else -> false
        }

    internal fun encodedEntryBytes(entry: JournalEntry): Int =
        utf8ByteLength(journalJson.encodeToString(JournalEntry.serializer(), entry))

    internal fun encodedStateBytes(state: JournalState): Int =
        utf8ByteLength(journalJson.encodeToString(JournalState.serializer(), state))

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    private fun utf8ByteLength(text: String): Int {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes >= Int.MAX_VALUE) return Int.MAX_VALUE
            i += step
        }
        return bytes.toInt()
    }

    private fun utf8ByteLengthExceeds(text: String, limit: Int): Boolean {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val add: Int
            val step: Int
            when {
                c.code <= 0x7F -> {
                    add = 1
                    step = 1
                }
                c.code <= 0x7FF -> {
                    add = 2
                    step = 1
                }
                Character.isHighSurrogate(c) &&
                    i + 1 < text.length &&
                    Character.isLowSurrogate(text[i + 1]) -> {
                    add = 4
                    step = 2
                }
                Character.isSurrogate(c) -> {
                    add = 1
                    step = 1
                }
                else -> {
                    add = 3
                    step = 1
                }
            }
            bytes += add
            if (bytes > limit) return true
            i += step
        }
        return false
    }

    private class JsonObjectFrame {
        val keys = HashSet<String>()
        var expectKey = true
    }

    private val JSON_ARRAY_FRAME = Any()

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Bounded linear lexical scan rejecting duplicate object keys (including
     * nested objects and escaped-equivalent keys), excessive nesting and
     * unescaped control characters before kotlinx's last-wins decoder can
     * hide them. Returns null for a lexically plausible document; malformed
     * syntax is then rejected by the JSON parser.
     */
    private fun scanJson(json: String): JournalCodecError? {
        val stack = ArrayList<Any>(8)
        var i = 0
        val n = json.length
        var started = false
        while (i < n) {
            val c = json[i]
            when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> i++
                c == '"' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    val isKey = frame != null && frame.expectKey
                    val key = if (isKey) StringBuilder() else null
                    i++
                    var closed = false
                    while (i < n) {
                        val ch = json[i]
                        when {
                            ch == '"' -> {
                                i++
                                closed = true
                            }
                            ch == '\\' -> {
                                i++
                                if (i >= n) return JournalCodecError.MALFORMED_JSON
                                val esc = json[i]
                                when (esc) {
                                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                                        key?.append(
                                            when (esc) {
                                                'b' -> '\b'
                                                'f' -> '\u000C'
                                                'n' -> '\n'
                                                'r' -> '\r'
                                                't' -> '\t'
                                                else -> esc
                                            },
                                        )
                                        i++
                                    }
                                    'u' -> {
                                        if (i + 4 >= n) return JournalCodecError.MALFORMED_JSON
                                        var code = 0
                                        for (k in 1..4) {
                                            val digit = hexDigit(json[i + k])
                                            if (digit < 0) {
                                                return JournalCodecError.MALFORMED_JSON
                                            }
                                            code = (code shl 4) or digit
                                        }
                                        key?.append(code.toChar())
                                        i += 5
                                    }
                                    else -> return JournalCodecError.MALFORMED_JSON
                                }
                            }
                            ch.code < 0x20 -> return JournalCodecError.MALFORMED_JSON
                            else -> {
                                key?.append(ch)
                                i++
                            }
                        }
                        if (closed) break
                    }
                    if (!closed) return JournalCodecError.MALFORMED_JSON
                    if (isKey) {
                        if (!frame!!.keys.add(key.toString())) {
                            return JournalCodecError.DUPLICATE_KEY
                        }
                        frame.expectKey = false
                    }
                }
                c == '{' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.size >= TransferJournal.MAX_JSON_DEPTH) {
                        return JournalCodecError.DEPTH_EXCEEDED
                    }
                    stack.add(JsonObjectFrame())
                    i++
                }
                c == '}' -> {
                    if (stack.isEmpty() || stack.last() !is JsonObjectFrame) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == '[' -> {
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    val parent = stack.lastOrNull() as? JsonObjectFrame
                    if (parent != null && parent.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.size >= TransferJournal.MAX_JSON_DEPTH) {
                        return JournalCodecError.DEPTH_EXCEEDED
                    }
                    stack.add(JSON_ARRAY_FRAME)
                    i++
                }
                c == ']' -> {
                    if (stack.isEmpty() || stack.last() !== JSON_ARRAY_FRAME) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    stack.removeAt(stack.size - 1)
                    i++
                }
                c == ',' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = true
                    i++
                }
                c == ':' -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    frame?.expectKey = false
                    i++
                }
                else -> {
                    val frame = stack.lastOrNull() as? JsonObjectFrame
                    if (frame != null && frame.expectKey) {
                        return JournalCodecError.MALFORMED_JSON
                    }
                    if (stack.isEmpty()) {
                        if (started) return JournalCodecError.MALFORMED_JSON
                        started = true
                    }
                    var j = i + 1
                    while (j < n) {
                        val cj = json[j]
                        if (cj == ' ' || cj == '\t' || cj == '\n' || cj == '\r' ||
                            cj == '{' || cj == '}' || cj == '[' || cj == ']' ||
                            cj == ',' || cj == ':' || cj == '"'
                        ) {
                            break
                        }
                        j++
                    }
                    i = j
                }
            }
        }
        if (stack.isNotEmpty()) return JournalCodecError.MALFORMED_JSON
        return null
    }
}
