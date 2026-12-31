package com.webdavsync.sync

import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.TransferDiagnosticEntry
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Privacy levels for log/diagnostic redaction (SEC-04).
 *
 * Every level is conservative about secrets: credentials, tokens, URL userinfo,
 * secret query parameters, PEM private keys, sensitive headers and
 * [knownSecrets][redactText] are always removed.
 *
 * - [NONE]: removes secrets only; keeps paths, names, URLs (without credentials)
 *   and normal log prose intact. URLs keep their non-secret query parameters,
 *   but fragments are always redacted. Structural secret formats (headers,
 *   JSON/XML assignments, `key=value`, folded header continuations) are also
 *   redacted.
 * - [PATHS]: as [NONE] plus file/folder paths, basenames and path segments
 *   (including URL paths) are replaced with stable `<path:xxxxxxxxxxxx>`
 *   placeholders, and URL queries are replaced with `<redacted>`. URL hosts are
 *   kept; short path segments are matched with boundaries so they do not rewrite
 *   words or URL hosts (e.g. a `dav` segment does not alter `dav.example.com`).
 *   In addition to dictionaries supplied from app state, a bounded linear
 *   heuristic redacts path-like tokens not present in the dictionary:
 *   absolute Unix paths (`/sdcard/...`), Windows drive/UNC paths, relative
 *   paths with at least three components or a filename extension (e.g.
 *   `photos/2026/new.jpg`, `a/b/c`), content/file URIs whose paths were not
 *   already handled by URL redaction, and standalone filenames with common
 *   extensions (`report.pdf`, `IMG_1234.JPG`). Short spaced/parenthesized
 *   path spans are combined into one placeholder: anchored/relative/Windows/
 *   UNC paths and URL/file-URI path tails can join up to 4 space-separated
 *   continuation tokens (`photos/2026/My Report final.pdf`,
 *   `C:\Users\A\My Report final.pdf`, `\\server\share\My Report final.pdf`,
 *   `report (1).pdf`, `docs/report (1).pdf`, `docs/My Report final.pdf`),
 *   including separator tokens anywhere in the span and a short backward
 *   expansion over preceding capitalized words (`My Folder/report.pdf`).
 *   Standalone filenames use a stricter cap of 2 continuations (3 words) plus
 *   case/uniform-word prose guards, and longer standalone names may be only
 *   partially redacted by design. Wrapped paths keep outer matching quotes or
 *   brackets (`"docs/My Report final.pdf"`), angle-wrapped paths are replaced
 *   as a clean `<path:...>`, and inner apostrophes/quotes in a path span
 *   (`docs/Bob's Report.pdf`, `docs/My "Report final".pdf`) are included in
 *   the redacted span. URL/file-URI path tails with spaces or parentheses are
 *   included in URL redaction (host preserved at PATHS; `file://`/`content://`
 *   local URIs become whole-path placeholders) while query/fragment handling
 *   is unchanged. `@` and `=` are allowed inside path/filename tokens (e.g.
 *   `photo@2x.png`, `C:\Users\A\report=final.txt`, `backup=2026.zip`) once
 *   they have a separator or known extension, while standalone
 *   `user@host`/ordinary `key=value` text without path shape and URL syntax
 *   are left to their dedicated handling. Spans are bounded
 *   ([MAX_GENERIC_PATH_CHARS] = 512 chars for generic paths, 2048 chars for
 *   extended URL tails) and scanning stays linear. This is intentionally
 *   conservative and may over-redact prose tokens that look like paths or
 *   filenames (for example numeric date-like `a/b/c` tokens, dotted names
 *   ending in a known file extension, or a short capitalized phrase before a
 *   filename); ordinary two-component words such as `and/or` and unknown
 *   dotted names such as domain hosts are kept. At [NONE] this heuristic is
 *   disabled so normal text is never over-redacted beyond secret removal. At
 *   [PATHS], rule/profile names are not dictionary-redacted as names, but they
 *   can still be hidden when they overlap a path segment or look
 *   path-like/filename-like (the same conservative behavior as other prose);
 *   [STRICT] always hides them as `<name:...>`.
 * - [STRICT]: as [PATHS] plus URLs become `<url:xxxxxxxxxxxx>`, rule/profile
 *   names and [sensitiveValues][redactText] (usernames, SSIDs, server
 *   addresses) become `<name:xxxxxxxxxxxx>`, bare e-mail addresses become
 *   `<user:xxxxxxxxxxxx>`, bare IPv4/domain addresses become
 *   `<host:xxxxxxxxxxxx>`, and rule ids in [redactEntries] become
 *   `<id:xxxxxxxxxxxx>`.
 *
 * Placeholder hashes are the first 12 lowercase hex characters (48 bits) of
 * SHA-256 of the original value, so repeating the same value produces the same
 * token while hiding the value itself. These placeholders are unkeyed pseudonyms
 * and are not resistant to offline dictionary attacks against low-entropy
 * values; they are intended to avoid disclosing names/paths in casual logs, not
 * as a cryptographic anonymisation scheme. Replacement placeholders
 * (`<redacted>`, `<path:...>`, ...) are treated as protected only when they are
 * complete standalone tokens, and are never re-redacted, which makes redaction
 * idempotent. A placeholder adjacent to word characters is not trusted, so
 * injected strings such as `password=<redacted>hunter2` are still redacted.
 *
 * Known secrets are matched literally, case-insensitively, longest first, in a
 * single pass outside existing standalone placeholders. Non-blank secrets of
 * any length are replaced; URL-encoded forms (both `+` and `%20` space
 * encodings) are included. Blank secrets are ignored. A known secret that looks
 * like a placeholder token is still redacted. Base64/hex strings that are not
 * credential headers or known secrets are not decoded; the conservative
 * high-entropy heuristic only catches mixed-class base64-like tokens of 32+
 * characters and intentionally excludes `/` so path-like strings are not
 * mistaken for Base64 blobs, which means Base64 values containing `/` may not be
 * auto-detected unless they appear in a credential header or knownSecrets.
 * IPv6 addresses are not auto-detected at [STRICT]. One-character path segments
 * are not added to the literal path dictionary (documented limitation).
 *
 * Very large input is bounded before regex preprocessing at [MAX_INPUT_CHARS]
 * (safe boundary truncation that never cuts through a known secret or URL
 * token), and the final result is capped to [MAX_OUTPUT_CHARS] after all
 * redaction/known-secret passes so output truncation never emits a partial
 * secret.
 */
enum class LogRedactionLevel { NONE, PATHS, STRICT }

object LogRedaction {

    /** Maximum returned character count for [redactText] and [redactUrl] output. */
    const val MAX_OUTPUT_CHARS: Int = 64 * 1024

    /**
     * Maximum input character count processed by [redactText] before
     * redaction. Longer input is truncated at a safe boundary (preferring a
     * line/whitespace boundary and never splitting a known secret or partial
     * URL token); the output is still capped to [MAX_OUTPUT_CHARS] afterwards.
     */
    const val MAX_INPUT_CHARS: Int = 256 * 1024

    const val SECRET_PLACEHOLDER: String = "<redacted>"
    private const val TRUNCATION_MARKER = "\n…[truncated]"

    /** Placeholder tokens (12 hex = 48-bit unkeyed pseudonym hash). */
    private const val PLACEHOLDER_PATTERN =
        """<(?:redacted|path:[0-9a-f]{12}|name:[0-9a-f]{12}|url:[0-9a-f]{12}|host:[0-9a-f]{12}|user:[0-9a-f]{12}|id:[0-9a-f]{12})>"""

    /** A placeholder is protected only as a complete standalone token. */
    private const val PROTECTED_PLACEHOLDER_PATTERN =
        """(?<![A-Za-z0-9_.-])$PLACEHOLDER_PATTERN(?![A-Za-z0-9_.-])"""

    /**
     * Sensitive key name components. Separators (`-`, `_`, `.`, and `:` for
     * XML tag names) split a key into components; a key is sensitive when any
     * component or adjacent pair matches one of these names. This mirrors the
     * previous regex semantics (`my_password`, `secret_key`, `X_API_KEY`,
     * `Set_Cookie`, `api_key`, `auth:session`) without regex backtracking.
     */
    private val SENSITIVE_KEY_COMPONENTS = setOf(
        "authorization",
        "credential",
        "credentials",
        "password",
        "passwd",
        "passphrase",
        "token",
        "secret",
        "session",
        "sessionid",
        "sid",
        "jwt",
        "bearer",
        "cookie",
        "etag",
        "signature",
        "sig",
        "auth",
        "pass",
        "code",
        "key",
    )

    private val SENSITIVE_COMPOUND_COMPONENTS = setOf(
        "apikey",
        "privatekey",
        "accesskey",
        "signingkey",
        "encryptionkey",
    )

    private val SENSITIVE_COMPOUND_PAIRS = setOf(
        "apikey",
        "privatekey",
        "accesskey",
        "signingkey",
        "encryptionkey",
    )

    private val URL_PLACEHOLDER = Regex("""^<url:[0-9a-f]{12}>$""")
    private val PATH_PLACEHOLDER = Regex("""^/<path:[0-9a-f]{12}>$""")
    private val FULL_PLACEHOLDER = Regex("""^$PLACEHOLDER_PATTERN$""")

    /**
     * JSON-style sensitive key/value pairs, e.g. `"password":"hunter2"` or
     * `'token': 'x y'`. Both quoted and unquoted values are fully redacted;
     * an unterminated quoted value is redacted to end of line as a fail-closed
     * fallback. Implemented as a linear scanner (no unbounded regex
     * repetition) so very long values cannot overflow the regex stack.
     */
    // (JSON handled by redactJsonSecrets)

    /**
     * XML-style sensitive elements, e.g. `<password>hunter2</password>` and
     * `<token>...</token>`. Tag names may be namespaced/prefixed. Implemented
     * as a linear fail-closed scanner in [redactXmlSecrets].
     */
    // (XML handled by redactXmlSecrets)

    /**
     * Sensitive header lines (Authorization, Proxy-Authorization, Cookie,
     * Set-Cookie, Set_Cookie, X-Api-Key, X_Auth_Token, Token, Password, ...).
     * Header names allow `_`, `.` and `-`. Folded continuation lines (LF/CRLF
     * followed by leading whitespace) are consumed and redacted with the
     * header value until the next non-continuation line, including when the
     * first-line value is empty. Implemented in [redactSensitiveHeaders].
     */
    // (headers handled by redactSensitiveHeaders)

    /**
     * Explicit `password=`, `my_password=`, `token=`, `api_key=`,
     * `password=<hunter2>`, quoted values with spaces and `code=` style
     * values. Angle-bracket values (`password=<my secret>`) are redacted
     * including internal spaces; unterminated `<` values fail closed to a
     * strong delimiter/end of line. Implemented in
     * [redactSensitiveAssignments].
     */
    // (assignments handled by redactSensitiveAssignments)

    private val BEARER_TOKEN = Regex(
        """(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{8,})""",
    )

    /** Conservative Base64 Basic credentials; avoids normal prose like "Basic settings". */
    private val BASIC_TOKEN = Regex(
        """(?i)(\bbasic\s+)(?=[A-Za-z0-9+/=]*[0-9+/=])[A-Za-z0-9+/=]{12,}""",
    )

    // Slash is intentionally excluded so path-like strings are not mistaken
    // for Base64 blobs; path privacy is handled by the level-specific rules.
    private val HIGH_ENTROPY_TOKEN = Regex(
        """(?<![A-Za-z0-9+=_-])([A-Za-z0-9+=_-]{32,})(?![A-Za-z0-9+=_-])""",
    )

    private val SECRET_QUERY_SEGMENTS = setOf(
        "token",
        "password",
        "passwd",
        "pwd",
        "pass",
        "passphrase",
        "secret",
        "apikey",
        "signature",
        "sig",
        "authorization",
        "auth",
        "credential",
        "credentials",
        "session",
        "sessionid",
        "sid",
        "jwt",
        "bearer",
        "cookie",
        "etag",
        "code",
        "key",
    )

    private val SECRET_QUERY_KEY_EXACT = SECRET_QUERY_SEGMENTS + setOf(
        "accesstoken",
        "refreshtoken",
        "idtoken",
        "clientsecret",
        "accesskey",
        "secretkey",
        "privatekey",
    )

    private val PLACEHOLDER_TOKEN = Regex(PROTECTED_PLACEHOLDER_PATTERN)

    private val STRICT_EMAIL = Regex(
        """\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,63}\b""",
    )

    private val STRICT_IPV4 = Regex(
        """(?<![0-9.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![0-9.])""",
    )

    private val STRICT_HOSTNAME = Regex(
        """(?i)(?<![A-Za-z0-9._-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}(?![A-Za-z0-9._-])""",
    )

    /** Short literal path segments use boundary/authority-aware matching. */
    private const val SHORT_LITERAL_MAX_CHARS = 4

    /**
     * Redacts [text] for the given privacy [level].
     *
     * @param knownSecrets exact secret values known by the app (passwords,
     *   tokens, client-cert passphrases, proxy passwords, ...). All non-blank
     *   values and their URL-encoded forms are replaced atomically, longest
     *   first, case-insensitively.
     * @param ruleNames folder-rule names; redacted as `<name:hash>` at [STRICT].
     * @param profileNames server-profile names; redacted as `<name:hash>` at [STRICT].
     * @param filePaths file/folder paths (relative or absolute), their
     *   basenames and path segments; redacted as `<path:hash>` at [PATHS] and
     *   [STRICT]. One-character segments are intentionally skipped.
     * @param sensitiveValues extra values that must never appear at [STRICT]
     *   (usernames, SSIDs, server hostnames/addresses). Values shorter than 2
     *   characters are ignored to avoid destroying normal text.
     */
    fun redactText(
        text: String,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): String {
        if (text.isEmpty()) return text
        val context = buildContext(
            level,
            knownSecrets,
            ruleNames,
            profileNames,
            filePaths,
            sensitiveValues,
        )
        return redactTextWithContext(text, context)
    }

    /**
     * Redacts a single URL. Always removes userinfo, secret query values and
     * fragments. At [PATHS] the path is hashed and the query is hidden; at
     * [STRICT] the whole URL becomes `<url:hash>`. Scheme-relative URLs
     * (`//user:pass@host/path`) are handled like absolute URLs. For a
     * malformed `?`/`#` inside userinfo, the malformed-userinfo region ends at
     * the next `/`, `?`, `#` or whitespace/quote/angle. If the authority before
     * the delimiter has a colon:
     * - Bracketed IPv6 literals (`[::1]`, `[::1]:8080`) and valid
     *   hostname/IPv4 + numeric-port authorities keep the host and parse
     *   `?`/`#` as query/fragment when the first `@` in the region has no
     *   further `/`, `?` or `#` after it (`host:8080?foo@bar`,
     *   `[::1]:8080#foo@bar`, `127.0.0.1:8080?foo@bar`). If a further
     *   delimiter exists after that `@` (`user:12345?ss@host?x=a@b`,
     *   `user:12345#ss@host/path`) the ambiguous authority is treated as
     *   malformed userinfo.
     * - Colon-bearing malformed userinfo forms (`user:p?ss@host/path`,
     *   `user:12345?ss@host/path`, `user:12345#ss@host?x=a@b`) are stripped
     *   through the LAST `@` in the region (chains like
     *   `user:p?secret@part@host/path` strip through `@host`), preserving any
     *   following `?query`/`#fragment` for normal redaction.
     * - With `=` before the first `@`, valid host[:port] authorities and
     *   declared host-ish secret-key queries (`host:abc?token=abc@def/ghi`)
     *   are parsed as query/fragment with the host kept; credential-looking
     *   colon authorities (`user:pass?x=1@host/path`,
     *   `user:pass#x=1@host/path`) fail closed through the last `@`.
     * Fragments are always redacted; trailing punctuation/quotes after the
     * secret stay outside the `<redacted>` placeholder for stable
     * idempotency (e.g. `#Secret)` -> `#<redacted>)`). Truly ambiguous
     * `name:digits` without `=` or a further delimiter is treated as a valid
     * host:port query/fragment (documented limitation). Malformed/non-URL
     * input is secret-redacted at [NONE] and hashed as a URL at
     * [PATHS]/[STRICT]. Output is bounded by [MAX_OUTPUT_CHARS].
     */
    fun redactUrl(
        url: String,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
    ): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val secrets = buildSecretMatcher(knownSecrets)
        val core = redactUrlCore(raw, level)
        // Final pass after reassembly catches structured secrets that may have
        // been exposed inside an otherwise non-secret URL component.
        val structured = mapOutsidePlaceholders(core) { chunk ->
            redactStructuredSecrets(chunk, includeHighEntropy = false)
        }
        val out = secrets?.apply(structured) ?: structured
        return truncate(out, MAX_OUTPUT_CHARS)
    }

    /**
     * Returns a copy of [entries] with titles, messages, conflict paths and
     * (at [STRICT]) rule ids redacted. Conflict relative paths are also added
     * to the file-path dictionary automatically so their occurrences in
     * messages are hidden at [PATHS]/[STRICT]. Literal dictionaries and known
     * secret matchers are built once for the whole batch.
     */
    fun redactEntries(
        entries: List<SyncLogEntry>,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): List<SyncLogEntry> {
        if (entries.isEmpty()) return entries
        val allPaths = LinkedHashSet<String>()
        allPaths.addAll(filePaths)
        for (entry in entries) {
            for (conflict in entry.conflicts) {
                if (conflict.relativePath.isNotBlank()) allPaths.add(conflict.relativePath)
            }
        }
        val context = buildContext(
            level,
            knownSecrets,
            ruleNames,
            profileNames,
            allPaths,
            sensitiveValues,
        )
        return entries.map { entry -> redactEntryWithContext(entry, level, context) }
    }

    /**
     * Single-entry convenience variant of [redactEntries]. Automatically
     * collects this entry's conflict relative paths into its own path
     * dictionary (parity with [redactEntries]).
     */
    fun redactEntry(
        entry: SyncLogEntry,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): SyncLogEntry {
        val allPaths = LinkedHashSet<String>()
        allPaths.addAll(filePaths)
        for (conflict in entry.conflicts) {
            if (conflict.relativePath.isNotBlank()) allPaths.add(conflict.relativePath)
        }
        val context = buildContext(
            level,
            knownSecrets,
            ruleNames,
            profileNames,
            allPaths,
            sensitiveValues,
        )
        return redactEntryWithContext(entry, level, context)
    }

    /**
     * Redacts XFER-09 transfer diagnostics: relative paths (and any diagnostic
     * path occurrences in text) are hidden at PATHS/STRICT, rule ids become
     * `<id:hash>` at STRICT, and all stored string fields pass through the
     * normal secret/structural redaction at every level. Batch collects all
     * non-blank diagnostic relative paths into the path dictionary.
     */
    fun redactDiagnostics(
        entries: List<TransferDiagnosticEntry>,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): List<TransferDiagnosticEntry> {
        if (entries.isEmpty()) return entries
        val context = buildContext(
            level,
            knownSecrets,
            ruleNames,
            profileNames,
            filePaths,
            sensitiveValues,
        )
        return redactDiagnosticsChunked(entries, level, context)
    }

    /** Single-entry convenience variant of [redactDiagnostics]. */
    fun redactDiagnostic(
        entry: TransferDiagnosticEntry,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): TransferDiagnosticEntry {
        val normalized = SyncMetrics.normalizeDiagnostic(entry)
        val allPaths = LinkedHashSet<String>()
        allPaths.addAll(filePaths)
        if (normalized.relativePath.isNotBlank()) allPaths.add(normalized.relativePath)
        val context = buildContext(
            level,
            knownSecrets,
            ruleNames,
            profileNames,
            allPaths,
            sensitiveValues,
        )
        return redactDiagnosticWithContext(normalized, level, context)
    }

    /** Redacts a persisted rule id at STRICT as `<id:hash>`; other levels keep it. */
    fun redactRuleId(ruleId: String?, level: LogRedactionLevel): String? =
        redactedRuleId(ruleId, level)

    /**
     * A state-derived redaction session with secret and literal matchers built
     * once and reused for many texts/entries. UI code should remember one of
     * these per relevant persisted state (or construct it off the main thread)
     * instead of rebuilding matchers for every recomposition/entry.
     */
    class PreparedRedactor internal constructor(
        private val context: RedactionContext,
    ) {
        fun redactText(text: String): String = redactTextWithContext(text, context)

        /**
         * Redacts one entry, collecting its non-blank conflict relative paths
         * into a bounded per-entry supplemental dictionary for parity with
         * [redactEntry]. Entries with more conflicts than the supplemental
         * bound are redacted through bounded chunks so every conflict path is
         * still covered.
         */
        fun redactEntry(entry: SyncLogEntry): SyncLogEntry =
            redactPreparedEntry(entry)

        /** Redacts one transfer diagnostic using the prepared matchers and its own path. */
        fun redactDiagnostic(entry: TransferDiagnosticEntry): TransferDiagnosticEntry {
            val normalized = SyncMetrics.normalizeDiagnostic(entry)
            val paths = if (normalized.relativePath.isNotBlank()) {
                listOf(normalized.relativePath)
            } else {
                emptyList()
            }
            val effective = contextWithAdditionalFilePaths(context, paths)
            return redactDiagnosticWithContext(normalized, effective.level, effective)
        }

        /** Batch-redacts transfer diagnostics using bounded path dictionary chunks. */
        fun redactDiagnostics(entries: List<TransferDiagnosticEntry>): List<TransferDiagnosticEntry> {
            if (entries.isEmpty()) return entries
            return redactDiagnosticsChunked(entries, context.level, context)
        }

        /** Redacts a rule id at STRICT as `<id:hash>` using the prepared level. */
        fun redactRuleId(ruleId: String?): String? = redactedRuleId(ruleId, context.level)

        /**
         * Batch-redacts entries with the already-built matchers. Conflict
         * relative paths are collected into a bounded supplemental dictionary
         * (parity with [redactEntries]) so conflict paths not present in the
         * original prepared file paths are still hidden in titles/messages.
         * When the batch exceeds one supplemental chunk, the conflict paths
         * are split into bounded chunks and each chunk context is applied
         * sequentially across all entries, so cross-entry references are
         * still covered; cost scales with chunks x entries, while each
         * dictionary remains bounded by [MAX_PREPARED_EXTRA_PATHS] paths /
         * [MAX_PREPARED_EXTRA_PATH_CHARS] chars. The state-derived UI context
         * already includes all saved log conflict paths, so normal UI batches
         * take the single-pass path. Direct [redactEntries] callers should
         * pre-supply very large conflict dictionaries if they need one-pass
         * performance.
         */
        fun redactEntries(entries: List<SyncLogEntry>): List<SyncLogEntry> {
            if (entries.isEmpty()) return entries
            val extras = collectPreparedConflictPaths(
                entries,
                MAX_PREPARED_EXTRA_PATHS,
                MAX_PREPARED_EXTRA_PATH_CHARS,
            )
            if (extras != null) {
                val effective = contextWithAdditionalFilePaths(context, extras)
                return entries.map { entry ->
                    redactEntryWithContext(entry, effective.level, effective)
                }
            }
            val allPaths = collectAllPreparedConflictPaths(entries)
            val chunks = chunkPreparedConflictPaths(
                allPaths,
                MAX_PREPARED_EXTRA_PATHS,
                MAX_PREPARED_EXTRA_PATH_CHARS,
            )
            if (chunks.isEmpty()) {
                return entries.map { entry ->
                    redactEntryWithContext(entry, context.level, context)
                }
            }
            return redactEntriesWithChunks(entries, chunks)
        }

        private fun redactPreparedEntry(entry: SyncLogEntry): SyncLogEntry {
            val extras = collectPreparedConflictPaths(
                listOf(entry),
                MAX_PREPARED_EXTRA_PATHS,
                MAX_PREPARED_EXTRA_PATH_CHARS,
            )
            if (extras != null) {
                val effective = contextWithAdditionalFilePaths(context, extras)
                return redactEntryWithContext(entry, effective.level, effective)
            }
            // A single entry with more conflict paths than one bounded chunk:
            // apply each bounded chunk sequentially. Text redaction is
            // idempotent, so earlier placeholders stay stable while later
            // chunks cover the remaining conflict paths.
            val chunks = chunkPreparedConflictPaths(
                collectAllPreparedConflictPaths(listOf(entry)),
                MAX_PREPARED_EXTRA_PATHS,
                MAX_PREPARED_EXTRA_PATH_CHARS,
            )
            if (chunks.isEmpty()) {
                return redactEntryWithContext(entry, context.level, context)
            }
            return redactEntriesWithChunks(listOf(entry), chunks).single()
        }

        private fun redactEntriesWithChunks(
            entries: List<SyncLogEntry>,
            chunks: List<List<String>>,
        ): List<SyncLogEntry> {
            var current = entries
            for (chunk in chunks) {
                val effective = contextWithAdditionalFilePaths(context, chunk)
                current = current.map { entry ->
                    redactEntryFieldsWithContext(entry, effective)
                }
            }
            return current.mapIndexed { index, entry ->
                entry.copy(ruleId = redactedRuleId(entries[index].ruleId, context.level))
            }
        }
    }

    /**
     * Builds a reusable [PreparedRedactor] from the same arguments as
     * [redactText]. Matcher compilation happens here, once, rather than on
     * every text/entry/list call.
     */
    fun prepare(
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): PreparedRedactor {
        // Deduplicate before context merge-size comparisons so duplicate base
        // filePaths cannot make a supplemental conflict dictionary look like
        // no-op and get dropped.
        val uniqueFilePaths = LinkedHashSet(filePaths)
        return PreparedRedactor(
            buildContext(
                level,
                knownSecrets,
                ruleNames,
                profileNames,
                uniqueFilePaths,
                sensitiveValues,
            ),
        )
    }

    private fun redactEntryWithContext(
        entry: SyncLogEntry,
        level: LogRedactionLevel,
        context: RedactionContext,
    ): SyncLogEntry {
        val ruleId = redactedRuleId(entry.ruleId, level)
        return entry.copy(
            title = redactTextWithContext(entry.title, context),
            message = redactTextWithContext(entry.message, context),
            ruleId = ruleId,
            conflicts = entry.conflicts.map { conflict ->
                conflict.copy(
                    relativePath = redactTextWithContext(conflict.relativePath, context),
                )
            },
        )
    }

    /**
     * Redacts entry text fields only (not the rule id) so bounded conflict
     * chunks can be applied sequentially without re-hashing an already
     * redacted `<id:...>` placeholder.
     */
    private fun redactEntryFieldsWithContext(
        entry: SyncLogEntry,
        context: RedactionContext,
    ): SyncLogEntry = entry.copy(
        title = redactTextWithContext(entry.title, context),
        message = redactTextWithContext(entry.message, context),
        conflicts = entry.conflicts.map { conflict ->
            conflict.copy(
                relativePath = redactTextWithContext(conflict.relativePath, context),
            )
        },
    )

    private fun redactDiagnosticWithContext(
        entry: TransferDiagnosticEntry,
        level: LogRedactionLevel,
        context: RedactionContext,
    ): TransferDiagnosticEntry = redactDiagnosticFieldsWithContext(entry, context).copy(
        ruleId = redactedRuleId(entry.ruleId, level),
    )

    private fun redactDiagnosticFieldsWithContext(
        entry: TransferDiagnosticEntry,
        context: RedactionContext,
    ): TransferDiagnosticEntry = entry.copy(
        relativePath = redactTextWithContext(entry.relativePath, context),
        direction = redactTextWithContext(entry.direction, context),
        outcome = redactTextWithContext(entry.outcome, context),
        errorClass = entry.errorClass?.let { redactTextWithContext(it, context) },
    )

    /**
     * Normalizes/bounds diagnostic fields, then applies bounded supplemental
     * path dictionaries in chunks (same 128 paths / 16 KiB chunk limits as
     * conflict-path redaction) so oversized or numerous paths are all covered
     * without unbounded matcher compilation or input-cap bypasses.
     */
    private fun redactDiagnosticsChunked(
        entries: List<TransferDiagnosticEntry>,
        level: LogRedactionLevel,
        context: RedactionContext,
    ): List<TransferDiagnosticEntry> {
        val normalized = entries.map(SyncMetrics::normalizeDiagnostic)
        val paths = LinkedHashSet<String>()
        for (entry in normalized) {
            if (entry.relativePath.isNotBlank()) paths.add(entry.relativePath)
        }
        val chunks = chunkPreparedConflictPaths(
            paths.toList(),
            MAX_PREPARED_EXTRA_PATHS,
            MAX_PREPARED_EXTRA_PATH_CHARS,
        )
        if (chunks.isEmpty()) {
            return normalized.map { entry -> redactDiagnosticWithContext(entry, level, context) }
        }
        if (chunks.size == 1) {
            val effective = contextWithAdditionalFilePaths(context, chunks.single())
            return normalized.map { entry -> redactDiagnosticWithContext(entry, level, effective) }
        }
        var current = normalized
        for (chunk in chunks) {
            val effective = contextWithAdditionalFilePaths(context, chunk)
            current = current.map { entry -> redactDiagnosticFieldsWithContext(entry, effective) }
        }
        return current.mapIndexed { index, entry ->
            entry.copy(ruleId = redactedRuleId(normalized[index].ruleId, level))
        }
    }

    private val RULE_ID_PLACEHOLDER = Regex("""^<id:[0-9a-f]{12}>$""")

    private fun redactedRuleId(ruleId: String?, level: LogRedactionLevel): String? = when {
        ruleId == null -> null
        level == LogRedactionLevel.STRICT && ruleId.isNotBlank() &&
            !RULE_ID_PLACEHOLDER.matches(ruleId) ->
            "<id:${shortHash(ruleId)}>"
        else -> ruleId
    }

    private fun redactTextWithContext(text: String, context: RedactionContext): String {
        if (text.isEmpty()) return text
        val (prepared, inputCapped) = capInput(text, context.secretMatcher)
        if (prepared.isEmpty()) {
            return if (inputCapped) truncate(TRUNCATION_MARKER, MAX_OUTPUT_CHARS) else ""
        }
        var out = prepared

        // 1. PEM private key blocks (terminated, then unterminated tail).
        out = redactPemBlocks(out)

        // 2. URLs embedded in free text (scheme-absolute and scheme-relative:
        //    credentials, query secrets, paths, or the whole URL at STRICT).
        if (out.contains("//")) {
            out = redactUrlsInText(out, context.level)
        }

        // 3. Structured secrets, header lines, explicit assignments,
        //    bearer/basic tokens and conservative high-entropy base64-like
        //    tokens. Scanners are linear and idempotent on already-redacted
        //    placeholders, so they run on the full text (allowing a known
        //    secret to span a placeholder token before the final pass).
        out = redactStructuredSecrets(out, includeHighEntropy = true)

        // 4. Paths/names at the configured level, using dictionaries built
        //    once per call/batch.
        val literalMatcher = context.literalMatcher
        if (literalMatcher != null) {
            out = mapOutsidePlaceholders(out) { chunk -> literalMatcher.apply(chunk) }
        }

        // 4b. Generic path/name heuristic at PATHS/STRICT for path-like tokens
        //     that were not in the state-derived dictionaries (for example an
        //     unsynced file from a failed run). This is linear and bounded.
        if (context.level != LogRedactionLevel.NONE) {
            out = redactGenericPaths(out)
        }

        // 5. STRICT: addresses/identities that were not supplied explicitly.
        if (context.level == LogRedactionLevel.STRICT) {
            out = mapOutsidePlaceholders(out) { chunk ->
                var s = STRICT_EMAIL.replace(chunk) { "<user:${shortHash(it.value)}>" }
                s = STRICT_IPV4.replace(s) { "<host:${shortHash(it.value)}>" }
                s = STRICT_HOSTNAME.replace(s) { "<host:${shortHash(it.value)}>" }
                s
            }
        }

        // 6. Known secrets last so they also clean up any residual occurrence
        //    in text that survived structural redaction.
        val secretMatcher = context.secretMatcher
        if (secretMatcher != null) {
            out = secretMatcher.apply(out)
        }

        if (inputCapped && !out.endsWith(TRUNCATION_MARKER)) {
            out += TRUNCATION_MARKER
        }

        // 7. Bounded output (after all redaction, surrogate-safe).
        return truncate(out, MAX_OUTPUT_CHARS)
    }

    private fun redactStructuredSecrets(chunk: String, includeHighEntropy: Boolean): String {
        var s = redactJsonSecrets(chunk)
        s = redactXmlSecrets(s)
        s = redactSensitiveHeaders(s)
        s = redactSensitiveAssignments(s)
        s = BEARER_TOKEN.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER
        }
        s = BASIC_TOKEN.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER
        }
        if (includeHighEntropy) {
            s = HIGH_ENTROPY_TOKEN.replace(s) { match ->
                val token = match.value
                if (looksHighEntropy(token)) SECRET_PLACEHOLDER else token
            }
        }
        return s
    }

    // -- Linear structural scanners ---------------------------------------

    private fun isRegexWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    private fun isSensitiveKeyName(raw: String, allowColon: Boolean): Boolean {
        if (raw.isEmpty()) return false
        val lower = raw.lowercase(Locale.ROOT)
        val components = ArrayList<String>(4)
        var start = 0
        for (i in lower.indices) {
            val c = lower[i]
            if (c == '-' || c == '_' || c == '.' || (allowColon && c == ':')) {
                if (i > start) components.add(lower.substring(start, i))
                start = i + 1
            }
        }
        if (start < lower.length) components.add(lower.substring(start))
        if (components.isEmpty()) return false
        for (component in components) {
            if (component in SENSITIVE_KEY_COMPONENTS ||
                component in SENSITIVE_COMPOUND_COMPONENTS
            ) {
                return true
            }
        }
        for (i in 0 until components.size - 1) {
            val pair = components[i] + components[i + 1]
            if (pair in SENSITIVE_COMPOUND_PAIRS) return true
        }
        return false
    }

    private fun isHeaderNameChar(c: Char): Boolean =
        c.isAsciiLetter() || c in '0'..'9' || c == '_' || c == '.' || c == '-'

    private fun isXmlNameChar(c: Char): Boolean =
        isHeaderNameChar(c) || c == ':'

    /**
     * True when [i] starts an XML tag name (opening or closing) whose tag
     * delimiters arrive before any assignment operator. Plain `foo:Password:`
     * and `user:password=` are deliberately *not* tag names: those are headers
     * and assignments that must still be redacted. `<password=secret>` is an
     * angle assignment rather than an XML tag, so it is not skipped either.
     */
    private fun isXmlTagNameStartAt(text: String, i: Int): Boolean {
        val startsOpening = i > 0 && text[i - 1] == '<'
        val startsClosing = i >= 2 && text[i - 2] == '<' && text[i - 1] == '/'
        if (!startsOpening && !startsClosing) return false
        var q = i
        while (q < text.length && isXmlNameChar(text[q])) q++
        if (q == i) return false
        if (q >= text.length) return true
        val c = text[q]
        if (c == '=') return false
        if (c == '>' || c == '/' || isRegexWhitespace(c)) {
            if (isRegexWhitespace(c)) {
                var r = q
                while (r < text.length && isRegexWhitespace(text[r])) r++
                if (r < text.length && text[r] == '=') return false
            }
            return true
        }
        return false
    }

    // -- PEM ---------------------------------------------------------------

    private fun redactPemBlocks(text: String): String {
        if (!text.contains("-----")) return text
        val out = StringBuilder(text.length)
        var cursor = 0
        var search = 0
        while (search < text.length) {
            val begin = indexOfIgnoreCase(text, "-----BEGIN ", search)
            if (begin < 0) break
            val labelEnd = text.indexOf("-----", begin + 11)
            if (labelEnd < 0) {
                search = begin + 1
                continue
            }
            var newline = false
            for (k in begin + 11 until labelEnd) {
                if (text[k] == '\r' || text[k] == '\n') {
                    newline = true
                    break
                }
            }
            if (newline || !isPemLabel(text.substring(begin + 11, labelEnd))) {
                search = begin + 1
                continue
            }
            val endMarker = findPemEnd(text, labelEnd + 5)
            out.append(text, cursor, begin)
            out.append(SECRET_PLACEHOLDER)
            if (endMarker < 0) {
                cursor = text.length
                search = text.length
            } else {
                cursor = endMarker
                search = endMarker
            }
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    private fun isPemLabel(label: String): Boolean {
        if (label.isEmpty()) return false
        val upper = label.uppercase(Locale.ROOT)
        for (c in upper) {
            if (!(c in 'A'..'Z' || c in '0'..'9' || c == ' ')) return false
        }
        var core = upper
        if (core.endsWith(" BLOCK")) core = core.substring(0, core.length - 6)
        return core.endsWith("PRIVATE KEY")
    }

    private fun findPemEnd(text: String, from: Int): Int {
        var idx = indexOfIgnoreCase(text, "-----END ", from)
        while (idx >= 0) {
            val labelEnd = text.indexOf("-----", idx + 9)
            if (labelEnd < 0) return -1
            var newline = false
            for (k in idx + 9 until labelEnd) {
                if (text[k] == '\r' || text[k] == '\n') {
                    newline = true
                    break
                }
            }
            if (!newline && isPemLabel(text.substring(idx + 9, labelEnd))) {
                return labelEnd + 5
            }
            idx = indexOfIgnoreCase(text, "-----END ", idx + 1)
        }
        return -1
    }

    private fun indexOfIgnoreCase(text: String, needle: String, from: Int): Int {
        val last = text.length - needle.length
        var i = from.coerceAtLeast(0)
        while (i <= last) {
            if (text.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }

    // -- URLs in free text ------------------------------------------------

    private fun isUrlPrecedingChar(c: Char): Boolean =
        c.isAsciiLetter() || c in '0'..'9' || c == '_' || c == '/'

    private fun isSchemeChar(c: Char): Boolean =
        c.isAsciiLetter() || c in '0'..'9' || c == '+' || c == '-' || c == '.'

    /**
     * Returns the length of a complete placeholder token starting at [pos], or
     * 0. Checks the fixed token shapes directly (anchored, O(1)); never scans
     * forward for a closing `>` so repeated `<` characters stay linear.
     */
    private fun placeholderLengthAt(text: String, pos: Int): Int {
        if (pos < 0 || pos + 2 > text.length || text[pos] != '<') return 0
        if (pos + 10 <= text.length && text.regionMatches(pos, "<redacted>", 0, 10)) {
            return 10
        }
        var nameEnd = pos + 1
        val maxNameEnd = minOf(text.length, pos + 6)
        while (nameEnd < maxNameEnd && text[nameEnd] != ':') nameEnd++
        if (nameEnd >= text.length || text[nameEnd] != ':') return 0
        val prefixLen = nameEnd - (pos + 1)
        val expectedLength = when {
            prefixLen == 4 && text.regionMatches(pos + 1, "path", 0, 4) -> 19
            prefixLen == 4 && text.regionMatches(pos + 1, "name", 0, 4) -> 19
            prefixLen == 4 && text.regionMatches(pos + 1, "host", 0, 4) -> 19
            prefixLen == 4 && text.regionMatches(pos + 1, "user", 0, 4) -> 19
            prefixLen == 3 && text.regionMatches(pos + 1, "url", 0, 3) -> 18
            prefixLen == 2 && text.regionMatches(pos + 1, "id", 0, 2) -> 17
            else -> return 0
        }
        if (pos + expectedLength > text.length) return 0
        val hexStart = nameEnd + 1
        for (i in hexStart until hexStart + 12) {
            val c = text[i]
            if (!(c in '0'..'9' || c in 'a'..'f')) return 0
        }
        if (text[hexStart + 12] != '>') return 0
        return expectedLength
    }

    private const val MAX_EXTENDED_URL_PATH_CHARS = 2048

    private fun urlPathPortion(raw: String): String? {
        val schemeIdx = raw.indexOf("://")
        val afterScheme = when {
            schemeIdx >= 0 -> raw.substring(schemeIdx + 3)
            raw.startsWith("//") -> raw.substring(2)
            else -> return null
        }
        val slash = afterScheme.indexOf('/')
        if (slash < 0) return null
        var end = afterScheme.length
        for (i in slash until afterScheme.length) {
            val c = afterScheme[i]
            if (c == '?' || c == '#') {
                end = i
                break
            }
        }
        return afterScheme.substring(slash, end)
    }

    /**
     * Extends a URL/file-URI token across short spaced/parenthesized path
     * continuations when the resulting path ends in a known file extension
     * (e.g. `https://host/report (1).pdf`,
     * `file:///.../My Report final.pdf`). Bounded by
     * [MAX_SPACE_JOIN_TOKENS] and [MAX_EXTENDED_URL_PATH_CHARS]; returns
     * [initialEnd] when the tail does not complete a filename, preserving
     * host/query/prose behavior for ordinary URLs.
     */
    private fun extendUrlSpacedPathTail(
        text: String,
        urlStart: Int,
        bodyStart: Int,
        initialEnd: Int,
    ): Int {
        if (initialEnd >= text.length || text[initialEnd] != ' ') return initialEnd
        val base = text.substring(urlStart, initialEnd)
        if (base.contains('?') || base.contains('#')) return initialEnd
        val basePath = urlPathPortion(base) ?: return initialEnd
        if (basePath.length <= 1 || hasKnownFileExtensionAtEnd(basePath)) return initialEnd

        var scanPos = initialEnd
        var joinedCount = 0
        var extendedCoreEnd = initialEnd
        while (joinedCount < MAX_SPACE_JOIN_TOKENS) {
            if (scanPos >= text.length || text[scanPos] != ' ') break
            var p = scanPos
            while (p < text.length && text[p] == ' ') p++
            if (p >= text.length) break
            if (isSpaceJoinHardDelimiter(text[p])) break
            var nextEnd = p
            while (nextEnd < text.length && !isSpaceJoinHardDelimiter(text[nextEnd])) nextEnd++
            val nextCoreEnd = trimGenericTokenEnd(text, p, nextEnd)
            if (nextCoreEnd <= p) break
            if (nextCoreEnd - urlStart > MAX_EXTENDED_URL_PATH_CHARS) break
            val nextCore = text.substring(p, nextCoreEnd)
            if (isUrlLikeGenericToken(nextCore)) break
            val nextHasQueryOrFragment = nextCore.indexOf('?') >= 0 || nextCore.indexOf('#') >= 0
            extendedCoreEnd = nextCoreEnd
            val candidate = text.substring(urlStart, extendedCoreEnd)
            val candidatePath = urlPathPortion(candidate) ?: break
            if (hasKnownFileExtensionAtEnd(candidatePath)) {
                return nextEnd
            }
            if (nextHasQueryOrFragment) break
            scanPos = nextEnd
            joinedCount++
        }
        return initialEnd
    }

    private fun redactUrlsInText(
        text: String,
        level: LogRedactionLevel,
        depth: Int = 0,
    ): String {
        if (!text.contains("//")) return text
        val out = StringBuilder(text.length)
        var cursor = 0
        var matched = false
        var searchFrom = 0
        while (searchFrom < text.length) {
            val slashPair = text.indexOf("//", searchFrom)
            if (slashPair < 0) break
            var urlStart = slashPair
            var valid = false
            if (slashPair > 0 && text[slashPair - 1] == ':') {
                var s = slashPair - 2
                while (s >= 0 && isSchemeChar(text[s])) s--
                s++
                if (s <= slashPair - 2 && s < text.length && text[s].isAsciiLetter()) {
                    if (s == 0 || !isUrlPrecedingChar(text[s - 1])) {
                        urlStart = s
                        valid = true
                    }
                }
            }
            if (!valid) {
                if (slashPair == 0 || !isUrlPrecedingChar(text[slashPair - 1])) {
                    urlStart = slashPair
                    valid = true
                }
            }
            if (!valid) {
                searchFrom = slashPair + 2
                continue
            }
            if (urlStart < cursor) {
                searchFrom = slashPair + 2
                continue
            }
            val bodyStart = slashPair + 2
            var bodyEnd = bodyStart
            while (bodyEnd < text.length) {
                val c = text[bodyEnd]
                if (c.isWhitespace() || c == '<' || c == '>') {
                    if (c == '<') {
                        val phLen = placeholderLengthAt(text, bodyEnd)
                        if (phLen > 0) {
                            bodyEnd += phLen
                            continue
                        }
                    }
                    break
                }
                if (isGenericQuoteChar(c)) {
                    if (isInnerGenericQuote(text, bodyEnd, bodyStart - 1)) {
                        bodyEnd++
                        continue
                    }
                    break
                }
                bodyEnd++
            }
            if (bodyEnd == bodyStart) {
                searchFrom = slashPair + 2
                continue
            }
            bodyEnd = extendUrlSpacedPathTail(text, urlStart, bodyStart, bodyEnd)
            var coreEnd = bodyEnd
            while (coreEnd > bodyStart &&
                (text[coreEnd - 1] in ".,;:!?)]}" || isGenericQuoteChar(text[coreEnd - 1]))
            ) {
                coreEnd--
            }
            val core = text.substring(urlStart, coreEnd)
            val suffix = text.substring(coreEnd, bodyEnd)
            out.append(text, cursor, urlStart)
            out.append(redactUrlCore(core, level, depth))
            out.append(suffix)
            matched = true
            cursor = bodyEnd
            searchFrom = bodyEnd
        }
        if (!matched) return text
        out.append(text, cursor, text.length)
        return out.toString()
    }

    // -- JSON --------------------------------------------------------------

    private fun redactJsonSecrets(text: String): String {
        if (!text.contains(':')) return text
        val out = StringBuilder(text.length)
        var last = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '"' && c != '\'') {
                i++
                continue
            }
            val keyEnd = findJsonStringEnd(text, i, c)
            if (keyEnd < 0) {
                var nl = i
                while (nl < text.length && text[nl] != '\r' && text[nl] != '\n') nl++
                i = nl
                continue
            }
            val key = text.substring(i + 1, keyEnd)
            if (isSensitiveKeyName(key, allowColon = false)) {
                var p = keyEnd + 1
                while (p < text.length && isRegexWhitespace(text[p])) p++
                if (p < text.length && text[p] == ':') {
                    p++
                    while (p < text.length && isRegexWhitespace(text[p])) p++
                    if (p < text.length) {
                        val valueEnd = findJsonValueEnd(text, p)
                        if (valueEnd > p) {
                            out.append(text, last, p)
                            val quote = text[p]
                            if (quote == '"' || quote == '\'') {
                                out.append(quote).append(SECRET_PLACEHOLDER).append(quote)
                            } else {
                                out.append(SECRET_PLACEHOLDER)
                            }
                            last = valueEnd
                            i = valueEnd
                            continue
                        }
                    }
                }
            }
            i = keyEnd + 1
        }
        if (last == 0 && i == 0) return text
        out.append(text, last, text.length)
        return out.toString()
    }

    /** Returns the index of the closing quote, or -1 if none before EOL/EOF. */
    private fun findJsonStringEnd(text: String, open: Int, quote: Char): Int {
        var j = open + 1
        while (j < text.length) {
            val c = text[j]
            if (c == '\\') {
                if (j + 1 < text.length && text[j + 1] != '\r' && text[j + 1] != '\n') {
                    j += 2
                    continue
                }
                j++
                continue
            }
            if (c == quote) return j
            if (c == '\r' || c == '\n') return -1
            j++
        }
        return -1
    }

    private fun findJsonValueEnd(text: String, start: Int): Int {
        val c = text[start]
        if (c == '"' || c == '\'') {
            val close = findJsonStringEnd(text, start, c)
            if (close >= 0) return close + 1
            // Fail closed to end of line.
            var j = start + 1
            while (j < text.length && text[j] != '\r' && text[j] != '\n') j++
            return j
        }
        if (c == '{' || c == '[') {
            val compositeEnd = findJsonCompositeEnd(text, start)
            if (compositeEnd >= 0) return compositeEnd
            // Unclosed/mismatched object or array fails closed to end of line.
            var j = start
            while (j < text.length && text[j] != '\r' && text[j] != '\n') j++
            return j
        }
        var j = start
        while (j < text.length) {
            val ch = text[j]
            if (isRegexWhitespace(ch) || ch == ',' || ch == '}' || ch == ']' ||
                ch == '"' || ch == '\''
            ) {
                break
            }
            j++
        }
        return j
    }

    /**
     * Returns the exclusive end of a balanced JSON object/array value, or -1
     * when the value is unclosed/mismatched or contains an unterminated string
     * at a line break. Linear in the value length with an explicit bracket
     * stack (no recursion), respecting nested quoted strings and escapes.
     */
    private fun findJsonCompositeEnd(text: String, start: Int): Int {
        val stack = StringBuilder()
        var quote: Char? = null
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == '\\') {
                    if (i + 1 < text.length && text[i + 1] != '\r' && text[i + 1] != '\n') {
                        i += 2
                        continue
                    }
                    i++
                    continue
                }
                if (c == quote) {
                    quote = null
                    i++
                    continue
                }
                if (c == '\r' || c == '\n') return -1
                i++
                continue
            }
            when (c) {
                '"', '\'' -> {
                    quote = c
                    i++
                }
                '{' -> {
                    stack.append('}')
                    i++
                }
                '[' -> {
                    stack.append(']')
                    i++
                }
                '}', ']' -> {
                    if (stack.isEmpty() || stack[stack.length - 1] != c) return -1
                    stack.setLength(stack.length - 1)
                    i++
                    if (stack.isEmpty()) return i
                }
                else -> i++
            }
        }
        return -1
    }

    // -- XML ---------------------------------------------------------------

    private class XmlTagScan(
        val end: Int,
        val selfClosing: Boolean,
        val nestedAt: Int,
    )

    /**
     * Scans the remainder of an opening tag after its name. Quotes are
     * respected (`>` inside an attribute value does not close the tag), an
     * existing replacement placeholder inside an attribute area is treated as
     * atomic (keeps redaction idempotent), and an unquoted `<` stops the scan
     * so a nested/malformed sensitive tag is still inspected (e.g.
     * `<a <password>x</password>`).
     */
    private fun scanXmlTagEnd(text: String, from: Int): XmlTagScan {
        var q = from
        var quote: Char? = null
        while (q < text.length) {
            val ch = text[q]
            if (quote != null) {
                if (ch == quote) quote = null
                q++
                continue
            }
            when {
                ch == '"' || ch == '\'' -> {
                    quote = ch
                    q++
                }
                ch == '>' -> {
                    var r = q - 1
                    while (r >= from && isRegexWhitespace(text[r])) r--
                    val selfClosing = r >= from && text[r] == '/'
                    return XmlTagScan(q, selfClosing, -1)
                }
                ch == '<' -> {
                    val phLen = placeholderLengthAt(text, q)
                    if (phLen > 0) {
                        q += phLen
                        continue
                    }
                    return XmlTagScan(-1, false, q)
                }
                else -> q++
            }
        }
        return XmlTagScan(-1, false, -1)
    }

    private fun redactXmlSecrets(text: String): String {
        if (!text.contains('<')) return text
        val out = StringBuilder(text.length)
        var last = 0
        var i = 0
        while (i < text.length) {
            val lt = text.indexOf('<', i)
            if (lt < 0 || lt + 1 >= text.length) break
            val next = text[lt + 1]
            if (next == '/' || next == '!' || next == '?') {
                i = lt + 1
                continue
            }
            val nameStart = lt + 1
            var p = nameStart
            while (p < text.length && isXmlNameChar(text[p])) p++
            if (p == nameStart) {
                i = lt + 1
                continue
            }
            val name = text.substring(nameStart, p)
            val sensitive = isSensitiveKeyName(name, allowColon = true)
            if (p >= text.length) {
                if (sensitive) {
                    out.append(text, last, lt)
                    out.append(SECRET_PLACEHOLDER)
                    last = text.length
                    i = text.length
                }
                break
            }
            val afterName = text[p]
            if (afterName != '>' && afterName != '/' && !isRegexWhitespace(afterName)) {
                i = lt + 1
                continue
            }
            if (!sensitive) {
                // Non-sensitive tags need no tag-end scan: continue from just
                // after the name and inspect every nested `<` linearly, so a
                // sensitive tag inside a quoted attribute value
                // (`<div title="<password>secret</password>">`) is still
                // redacted without rescanning the tag tail.
                i = p
                continue
            }
            val scan = scanXmlTagEnd(text, p)
            if (scan.nestedAt >= 0) {
                out.append(text, last, lt)
                out.append(SECRET_PLACEHOLDER)
                last = text.length
                i = text.length
                continue
            }
            if (scan.end < 0) {
                out.append(text, last, lt)
                out.append(SECRET_PLACEHOLDER)
                last = text.length
                i = text.length
                continue
            }
            var attrEnd = scan.end
            if (scan.selfClosing) {
                var r = scan.end - 1
                while (r >= p && isRegexWhitespace(text[r])) r--
                if (r >= p && text[r] == '/') attrEnd = r
            }
            val attrRaw = text.substring(p, attrEnd)
            val hasAttrs = attrRaw.any { !it.isWhitespace() }
            out.append(text, last, lt)
            out.append(text, lt, p)
            if (hasAttrs) out.append(' ').append(SECRET_PLACEHOLDER)
            if (scan.selfClosing) {
                out.append("/>")
                last = scan.end + 1
                i = last
                continue
            }
            out.append('>')
            out.append(SECRET_PLACEHOLDER)
            val close = findXmlClosing(text, name, scan.end + 1)
            if (close != null) {
                out.append(text, close.first, close.second)
                last = close.second
                i = close.second
            } else {
                last = text.length
                i = text.length
            }
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    /**
     * Finds the matching closing tag for [name], tracking nested same-name
     * elements and ignoring tag-like text inside CDATA sections and comments.
     * Returns the closing tag's `[start, endExclusive)` range or null when no
     * valid closing tag exists (callers fail closed).
     */
    private fun findXmlClosing(text: String, name: String, from: Int): Pair<Int, Int>? {
        var depth = 1
        var i = from
        while (i < text.length) {
            val lt = text.indexOf('<', i)
            if (lt < 0 || lt + 1 >= text.length) return null
            if (text.regionMatches(lt, "<![CDATA[", 0, 9, ignoreCase = true)) {
                val end = text.indexOf("]]>", lt + 9)
                if (end < 0) return null
                i = end + 3
                continue
            }
            if (text.startsWith("<!--", lt)) {
                val end = text.indexOf("-->", lt + 4)
                if (end < 0) return null
                i = end + 3
                continue
            }
            val next = text[lt + 1]
            if (next == '!' || next == '?') {
                val gt = text.indexOf('>', lt + 2)
                if (gt < 0) return null
                i = gt + 1
                continue
            }
            if (next == '/') {
                var p = lt + 2
                val nameStart = p
                while (p < text.length && isXmlNameChar(text[p])) p++
                if (p > nameStart &&
                    p - nameStart == name.length &&
                    text.regionMatches(nameStart, name, 0, name.length, ignoreCase = true)
                ) {
                    var q = p
                    while (q < text.length && isRegexWhitespace(text[q])) q++
                    if (q < text.length && text[q] == '>') {
                        depth--
                        if (depth == 0) return lt to (q + 1)
                        i = q + 1
                        continue
                    }
                }
                i = lt + 1
                continue
            }
            var p = lt + 1
            val nameStart = p
            while (p < text.length && isXmlNameChar(text[p])) p++
            if (p == nameStart) {
                i = lt + 1
                continue
            }
            if (p >= text.length) return null
            val afterName = text[p]
            if (afterName != '>' && afterName != '/' && !isRegexWhitespace(afterName)) {
                i = lt + 1
                continue
            }
            val scan = scanXmlTagEnd(text, p)
            if (scan.nestedAt >= 0) {
                i = scan.nestedAt
                continue
            }
            if (scan.end < 0) return null
            val sameName = p - nameStart == name.length &&
                text.regionMatches(nameStart, name, 0, name.length, ignoreCase = true)
            if (sameName && !scan.selfClosing) depth++
            i = scan.end + 1
        }
        return null
    }

    // -- Headers -----------------------------------------------------------

    private fun redactSensitiveHeaders(text: String): String {
        if (!text.contains(':')) return text
        val out = StringBuilder(text.length)
        var last = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (!isHeaderNameChar(c)) {
                i++
                continue
            }
            if (i > 0 && isHeaderNameChar(text[i - 1])) {
                i++
                continue
            }
            if (isXmlTagNameStartAt(text, i)) {
                i++
                continue
            }
            val nameStart = i
            var p = i
            while (p < text.length && isHeaderNameChar(text[p])) p++
            val name = text.substring(nameStart, p)
            var q = p
            while (q < text.length && (text[q] == ' ' || text[q] == '\t')) q++
            if (q < text.length && text[q] == ':' && isSensitiveKeyName(name, false)) {
                var valueStart = q + 1
                while (valueStart < text.length &&
                    (text[valueStart] == ' ' || text[valueStart] == '\t')
                ) {
                    valueStart++
                }
                var lineEnd = valueStart
                while (lineEnd < text.length && text[lineEnd] != '\r' && text[lineEnd] != '\n') {
                    lineEnd++
                }
                var lastLineEnd = lineEnd
                var scan = lineEnd
                while (scan < text.length) {
                    val nlEnd = when {
                        text[scan] == '\r' && scan + 1 < text.length && text[scan + 1] == '\n' -> scan + 2
                        text[scan] == '\r' -> scan + 1
                        text[scan] == '\n' -> scan + 1
                        else -> break
                    }
                    if (nlEnd < text.length && (text[nlEnd] == ' ' || text[nlEnd] == '\t')) {
                        var ce = nlEnd
                        while (ce < text.length && text[ce] != '\r' && text[ce] != '\n') ce++
                        lastLineEnd = ce
                        scan = ce
                    } else {
                        break
                    }
                }
                out.append(text, last, valueStart)
                out.append(SECRET_PLACEHOLDER)
                last = lastLineEnd
                i = lastLineEnd
                continue
            }
            i = p
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    // -- Assignments -------------------------------------------------------

    private fun isUnquotedValueTerminator(c: Char): Boolean =
        isRegexWhitespace(c) || c == '&' || c == ';' || c == ',' || c == ')' ||
            c == ']' || c == '}' || c == '"' || c == '\''

    private fun isAngleFailClosedTerminator(c: Char): Boolean =
        c == '\r' || c == '\n' || c == '&' || c == ';' || c == ',' || c == ')' ||
            c == ']' || c == '}' || c == '"' || c == '\''

    private fun redactSensitiveAssignments(text: String): String {
        if (!text.contains('=') && !text.contains(':')) return text
        val out = StringBuilder(text.length)
        var last = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (!isHeaderNameChar(c)) {
                i++
                continue
            }
            if (i > 0 && isHeaderNameChar(text[i - 1])) {
                i++
                continue
            }
            if (isXmlTagNameStartAt(text, i)) {
                i++
                continue
            }
            val nameStart = i
            var p = i
            while (p < text.length && isHeaderNameChar(text[p])) p++
            val name = text.substring(nameStart, p)
            if (!isSensitiveKeyName(name, false)) {
                i = p
                continue
            }
            var q = p
            while (q < text.length && (text[q] == ' ' || text[q] == '\t')) q++
            if (q >= text.length || (text[q] != ':' && text[q] != '=')) {
                i = p
                continue
            }
            var valueStart = q + 1
            while (valueStart < text.length &&
                (text[valueStart] == ' ' || text[valueStart] == '\t')
            ) {
                valueStart++
            }
            if (valueStart >= text.length) {
                i = p
                continue
            }
            val first = text[valueStart]
            val quoted = first == '"' || first == '\''
            val angle = first == '<'
            if (!quoted && !angle && (isRegexWhitespace(first) || first == '&' ||
                    first == ';' || first == ',' || first == ')' || first == ']' ||
                    first == '}')
            ) {
                i = p
                continue
            }
            var valueEnd: Int
            if (quoted) {
                var j = valueStart + 1
                var closed = -1
                while (j < text.length) {
                    val ch = text[j]
                    if (ch == '\\') {
                        if (j + 1 < text.length && text[j + 1] != '\r' && text[j + 1] != '\n') {
                            j += 2
                            continue
                        }
                        j++
                        continue
                    }
                    if (ch == first) {
                        closed = j
                        break
                    }
                    if (ch == '\r' || ch == '\n') break
                    j++
                }
                if (closed >= 0) {
                    valueEnd = closed + 1
                } else {
                    var j2 = valueStart + 1
                    while (j2 < text.length && text[j2] != '\r' && text[j2] != '\n') j2++
                    valueEnd = j2
                }
            } else if (angle) {
                var j = valueStart + 1
                var found = -1
                while (j < text.length && text[j] != '\r' && text[j] != '\n') {
                    if (text[j] == '>') {
                        found = j
                        break
                    }
                    j++
                }
                if (found >= 0) {
                    valueEnd = found + 1
                    while (valueEnd < text.length && !isUnquotedValueTerminator(text[valueEnd])) {
                        valueEnd++
                    }
                } else {
                    var k = valueStart + 1
                    while (k < text.length && !isAngleFailClosedTerminator(text[k])) k++
                    valueEnd = k
                }
            } else {
                var j = valueStart
                while (j < text.length && !isUnquotedValueTerminator(text[j])) j++
                valueEnd = j
            }
            if (valueEnd > valueStart) {
                out.append(text, last, valueStart)
                out.append(SECRET_PLACEHOLDER)
                last = valueEnd
                i = valueEnd
                continue
            }
            i = p
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    // -- Contexts ----------------------------------------------------------

    internal class RedactionContext(
        val level: LogRedactionLevel,
        val secretMatcher: SecretMatcher?,
        val literalMatcher: LiteralMatcher?,
        val ruleNames: List<String> = emptyList(),
        val profileNames: List<String> = emptyList(),
        val filePaths: List<String> = emptyList(),
        val sensitiveValues: List<String> = emptyList(),
    )

    private const val MAX_PREPARED_EXTRA_PATHS = 128
    private const val MAX_PREPARED_EXTRA_PATH_CHARS = 16 * 1024

    private fun buildContext(
        level: LogRedactionLevel,
        knownSecrets: Collection<String>,
        ruleNames: Collection<String>,
        profileNames: Collection<String>,
        filePaths: Collection<String>,
        sensitiveValues: Collection<String>,
    ): RedactionContext {
        val secretMatcher = buildSecretMatcher(knownSecrets)
        val copiedRules = LinkedHashSet(ruleNames).toList()
        val copiedProfiles = LinkedHashSet(profileNames).toList()
        val copiedPaths = LinkedHashSet(filePaths).toList()
        val copiedSensitive = LinkedHashSet(sensitiveValues).toList()
        val literalMatcher = if (level == LogRedactionLevel.NONE) {
            null
        } else {
            buildLiteralMatcher(level, copiedPaths, copiedRules, copiedProfiles, copiedSensitive)
        }
        return RedactionContext(
            level = level,
            secretMatcher = secretMatcher,
            literalMatcher = literalMatcher,
            ruleNames = copiedRules,
            profileNames = copiedProfiles,
            filePaths = copiedPaths,
            sensitiveValues = copiedSensitive,
        )
    }

    /**
     * Returns a context with [extraPaths] added to the literal path dictionary.
     * Returns the original context when every extra path is already present
     * (including blank/whitespace duplicates) or at [NONE].
     */
    private fun contextWithAdditionalFilePaths(
        context: RedactionContext,
        extraPaths: Collection<String>,
    ): RedactionContext {
        if (extraPaths.isEmpty() || context.level == LogRedactionLevel.NONE) return context
        val merged = LinkedHashSet<String>()
        merged.addAll(context.filePaths)
        val baseSize = merged.size
        merged.addAll(extraPaths)
        if (merged.size == baseSize) return context
        val paths = merged.toList()
        val literalMatcher = buildLiteralMatcher(
            context.level,
            paths,
            context.ruleNames,
            context.profileNames,
            context.sensitiveValues,
        )
        return RedactionContext(
            level = context.level,
            secretMatcher = context.secretMatcher,
            literalMatcher = literalMatcher,
            ruleNames = context.ruleNames,
            profileNames = context.profileNames,
            filePaths = paths,
            sensitiveValues = context.sensitiveValues,
        )
    }

    private fun collectPreparedConflictPaths(
        entries: List<SyncLogEntry>,
        maxPaths: Int,
        maxChars: Int,
    ): List<String>? {
        val collected = LinkedHashSet<String>()
        var chars = 0
        for (entry in entries) {
            for (conflict in entry.conflicts) {
                val raw = conflict.relativePath
                if (raw.isBlank()) continue
                if (collected.add(raw)) {
                    chars += raw.length
                    if (collected.size > maxPaths || chars > maxChars) return null
                }
            }
        }
        return collected.toList()
    }

    private fun collectAllPreparedConflictPaths(entries: List<SyncLogEntry>): List<String> {
        val collected = LinkedHashSet<String>()
        for (entry in entries) {
            for (conflict in entry.conflicts) {
                val raw = conflict.relativePath
                if (raw.isNotBlank()) collected.add(raw)
            }
        }
        return collected.toList()
    }

    private fun chunkPreparedConflictPaths(
        rawPaths: List<String>,
        maxPaths: Int,
        maxChars: Int,
    ): List<List<String>> {
        val chunks = ArrayList<List<String>>()
        val current = LinkedHashSet<String>()
        var chars = 0
        for (raw in rawPaths) {
            if (raw.isBlank() || raw in current) continue
            if (current.isNotEmpty() &&
                (current.size >= maxPaths || chars + raw.length > maxChars)
            ) {
                chunks.add(current.toList())
                current.clear()
                chars = 0
            }
            current.add(raw)
            chars += raw.length
        }
        if (current.isNotEmpty()) chunks.add(current.toList())
        return chunks
    }

    private fun buildSecretMatcher(knownSecrets: Collection<String>): SecretMatcher? {
        val variants = secretVariants(knownSecrets)
        return if (variants.isEmpty()) null else SecretMatcher(variants)
    }

    // -- URL handling ------------------------------------------------------

    private const val MAX_NESTED_URL_DEPTH = 3

    private fun redactUrlCore(
        raw: String,
        level: LogRedactionLevel,
        depth: Int = 0,
    ): String {
        // Complete placeholders are protected at every level (idempotent
        // re-redaction of already-sanitized URLs/paths).
        if (FULL_PLACEHOLDER.matches(raw)) return raw
        if (level == LogRedactionLevel.STRICT) {
            if (URL_PLACEHOLDER.matches(raw)) return raw
            return "<url:${shortHash(raw)}>"
        }

        // Local content/file URIs are paths rather than network URLs: hide the
        // whole URI (including provider authority/root names) as a path
        // placeholder at PATHS.
        val localSchemeIdx = raw.indexOf("://")
        if (level == LogRedactionLevel.PATHS && localSchemeIdx > 0) {
            val localScheme = raw.substring(0, localSchemeIdx)
            if (localScheme.equals("content", ignoreCase = true) ||
                localScheme.equals("file", ignoreCase = true)
            ) {
                return "<path:${shortHash(raw)}>"
            }
        }

        val schemeIdx = raw.indexOf("://")
        val outputPrefix: String
        val afterScheme: String
        if (schemeIdx > 0) {
            val scheme = raw.substring(0, schemeIdx)
            if (isValidScheme(scheme)) {
                outputPrefix = "$scheme://"
                afterScheme = raw.substring(schemeIdx + 3)
            } else if (level == LogRedactionLevel.NONE) {
                val slashPair = raw.indexOf("//")
                if (slashPair < 0) {
                    return redactStructuredSecrets(raw, includeHighEntropy = true)
                }
                outputPrefix = raw.substring(0, slashPair + 2)
                afterScheme = raw.substring(slashPair + 2)
            } else {
                if (URL_PLACEHOLDER.matches(raw)) return raw
                return "<url:${shortHash(raw)}>"
            }
        } else if (raw.startsWith("//")) {
            outputPrefix = "//"
            afterScheme = raw.substring(2)
        } else {
            // No usable scheme: malformed URLs containing `//` still get the
            // authority/userinfo stripped at NONE; plain non-URLs go through
            // structured secret redaction.
            val slashPair = raw.indexOf("//")
            if (level == LogRedactionLevel.NONE) {
                if (slashPair < 0) {
                    return redactStructuredSecrets(raw, includeHighEntropy = true)
                }
                outputPrefix = raw.substring(0, slashPair + 2)
                afterScheme = raw.substring(slashPair + 2)
            } else {
                if (URL_PLACEHOLDER.matches(raw)) return raw
                return "<url:${shortHash(raw)}>"
            }
        }

        // Normal userinfo is an `@` before the first `/`, `?` or `#`. A
        // malformed `?`/`#` inside userinfo is decided from the region's first
        // `@` and stripped through the LAST `@` before the next region
        // delimiter (`/`, `?`, `#`, whitespace): chains like
        // `user:p?secret@part@host/path` become `<redacted>@host/path`.
        // Query/fragment assignments (`host?token=abc@def/ghi`,
        // `host:abc?token=abc@def/ghi`, `host?x=a@b/c`), valid
        // host[:port]/bracketed-IPv6 authorities without a further delimiter
        // (`host:8080?foo@bar`, `[::1]:8080#foo@bar`) keep the host, while
        // ambiguous numeric-port forms followed by another `/`/`?`/`#`
        // (`user:12345?ss@host?x=a@b`) fail closed as malformed userinfo.
        val firstDelim = indexOfFirstDelimiter(afterScheme)
        var userinfoAt = -1
        if (firstDelim > 0) {
            val atBefore = afterScheme.lastIndexOf('@', firstDelim - 1)
            if (atBefore >= 0) userinfoAt = atBefore
        }
        if (userinfoAt < 0 && firstDelim < afterScheme.length &&
            (afterScheme[firstDelim] == '?' || afterScheme[firstDelim] == '#')
        ) {
            val atAfterDelim = findMalformedUserinfoAt(
                afterScheme,
                authorityStart = 0,
                delimiter = firstDelim,
            )
            if (atAfterDelim > firstDelim) userinfoAt = atAfterDelim
        }
        var remainder = afterScheme
        val hadUserinfo = userinfoAt >= 0
        if (hadUserinfo) {
            remainder = afterScheme.substring(userinfoAt + 1)
        }

        // Authority ends at the first `/`, `?` or `#` of the remainder.
        var authorityEnd = remainder.length
        for (i in remainder.indices) {
            val c = remainder[i]
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i
                break
            }
        }
        val authority = remainder.substring(0, authorityEnd)
        var tail = remainder.substring(authorityEnd)

        var fragment: String? = null
        val hashIdx = tail.indexOf('#')
        if (hashIdx >= 0 && !isMalformedUserinfoHashInsideQuery(tail, hashIdx)) {
            fragment = tail.substring(hashIdx + 1)
            tail = tail.substring(0, hashIdx)
        }

        var query: String? = null
        val queryIdx = tail.indexOf('?')
        if (queryIdx >= 0) {
            query = tail.substring(queryIdx + 1)
            tail = tail.substring(0, queryIdx)
        }
        val path = tail

        val redactedAuthority = if (hadUserinfo) "$SECRET_PLACEHOLDER@$authority" else authority

        val redactedPath = when (level) {
            LogRedactionLevel.NONE -> path
            LogRedactionLevel.PATHS, LogRedactionLevel.STRICT -> {
                if (path.isEmpty() || path == "/" || PATH_PLACEHOLDER.matches(path)) {
                    path
                } else {
                    "/<path:${shortHash(path)}>"
                }
            }
        }

        val redactedQuery: String? = when {
            query == null -> null
            level == LogRedactionLevel.PATHS || level == LogRedactionLevel.STRICT -> {
                if (query.isEmpty()) "" else SECRET_PLACEHOLDER
            }
            else -> redactQuerySecrets(query, level, depth)
        }

        val out = StringBuilder()
        out.append(outputPrefix).append(redactedAuthority).append(redactedPath)
        if (redactedQuery != null && redactedQuery.isNotEmpty()) {
            out.append('?').append(redactedQuery)
        }
        if (fragment != null) {
            out.append('#').append(redactFragmentToken(fragment))
        }
        return out.toString()
    }

    private fun isValidScheme(scheme: String): Boolean {
        if (scheme.isEmpty() || !scheme[0].isAsciiLetter()) return false
        for (i in 1 until scheme.length) {
            val c = scheme[i]
            if (!(c.isAsciiLetter() || c in '0'..'9' || c == '+' || c == '-' || c == '.')) {
                return false
            }
        }
        return true
    }

    private fun Char.isAsciiLetter(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z'

    private fun indexOfFirstDelimiter(text: String): Int {
        for (i in text.indices) {
            val c = text[i]
            if (c == '/' || c == '?' || c == '#') return i
        }
        return text.length
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        var labelStart = 0
        for (i in 0..host.length) {
            val atBoundary = i == host.length || host[i] == '.'
            if (atBoundary) {
                val len = i - labelStart
                if (len == 0 || len > 63) return false
                if (host[labelStart] == '-' || host[i - 1] == '-') return false
                labelStart = i + 1
            } else {
                val c = host[i]
                if (!(c.isAsciiLetter() || c in '0'..'9' || c == '-' || c == '_')) return false
            }
        }
        return true
    }

    /**
     * Valid bracketed IPv6 host with an optional `:numericPort` suffix. The
     * colons inside `[...]` belong to the address; only a colon after `]` can
     * introduce a port.
     */
    private fun isValidBracketedIpv6HostPort(segment: String): Boolean {
        if (!segment.startsWith("[")) return false
        val close = segment.indexOf(']')
        if (close <= 1) return false
        var hasColon = false
        for (i in 1 until close) {
            val c = segment[i]
            when {
                c == ':' -> hasColon = true
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == '.' -> Unit
                else -> return false
            }
        }
        if (!hasColon) return false
        if (close == segment.length - 1) return true
        if (segment[close + 1] != ':') return false
        if (close + 2 >= segment.length) return false
        for (i in close + 2 until segment.length) {
            if (segment[i] !in '0'..'9') return false
        }
        return true
    }

    /** Valid hostname/IPv4 or bracketed IPv6 with optional numeric port. */
    private fun isValidHostPortAuthority(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (segment.startsWith("[")) return isValidBracketedIpv6HostPort(segment)
        val colon = segment.indexOf(':')
        if (colon < 0) return isValidHostname(segment)
        if (segment.indexOf(':', colon + 1) >= 0) return false
        val port = segment.substring(colon + 1)
        if (port.isEmpty()) return false
        for (c in port) {
            if (c !in '0'..'9') return false
        }
        return isValidHostname(segment.substring(0, colon))
    }

    private fun isMalformedUserinfoRegionBoundary(c: Char): Boolean =
        c == '/' || c == '?' || c == '#' || c.isWhitespace() ||
            c == '"' || c == '\'' || c == '<' || c == '>'

    private fun lastAtBefore(text: String, from: Int, endExclusive: Int): Int {
        var i = endExclusive - 1
        while (i >= from) {
            if (text[i] == '@') return i
            i--
        }
        return -1
    }

    /**
     * Recognises a malformed `?`/`#` inside userinfo and returns the LAST `@`
     * of the malformed userinfo chain before the next region boundary
     * (`/`, `?`, `#`, whitespace/quote/angle), or -1 when query/fragment
     * parsing should apply instead.
     *
     * Rules:
     * - No colon in the authority before the delimiter: query/fragment.
     * - Bracketed IPv6 hosts (`[::1]`, `[::1]:8080`) are always hosts.
     * - The first `@` in the region after the delimiter is the credential
     *   signal; a chain like `user:p?secret@part@host` strips through the
     *   last `@` before the region boundary (`host` is preserved).
     * - If `=` appears between the delimiter and the first `@`:
     *   valid host[:port] authorities are preserved; invalid colon
     *   authorities fail closed through the last `@` unless the query key
     *   before `=` is a recognised secret key and the authority does not look
     *   like credential components (`host:abc?token=abc@def/ghi` keeps
     *   `host:abc` and redacts `token`; `user:pass?x=1@host/path` and
     *   `user:pass#x=1@host/path` strip the credential authority).
     * - Without `=`: invalid/non-port colon authorities fail closed; valid
     *   hostname/IPv4/numeric-port authorities keep host and query/fragment
     *   only when the first `@` is the last content in its region. If a
     *   further `/`, `?` or `#` delimiter exists after that `@`
     *   (`user:12345?ss@host?x=a@b`, `user:12345#ss@host/path`) the ambiguous
     *   authority is treated as malformed userinfo and stripped through the
     *   last `@` in the region.
     */
    private fun findMalformedUserinfoAt(
        text: String,
        authorityStart: Int,
        delimiter: Int,
    ): Int {
        if (delimiter <= authorityStart || delimiter >= text.length) return -1
        val delimChar = text[delimiter]
        if (delimChar != '?' && delimChar != '#') return -1
        val regionStart = delimiter + 1
        if (regionStart >= text.length) return -1
        var regionEnd = regionStart
        while (regionEnd < text.length && !isMalformedUserinfoRegionBoundary(text[regionEnd])) {
            regionEnd++
        }
        if (regionEnd <= regionStart) return -1
        val firstAt = text.indexOf('@', regionStart)
        if (firstAt < 0 || firstAt >= regionEnd) return -1
        val authority = text.substring(authorityStart, delimiter)
        if (authority.indexOf(':') < 0) return -1
        val bracketed = authority.startsWith("[")
        if (bracketed && isValidBracketedIpv6HostPort(authority)) return -1
        val validHostPort = isValidHostPortAuthority(authority)
        val firstEq = text.indexOf('=', regionStart)
        if (firstEq >= 0 && firstEq < firstAt) {
            if (validHostPort) return -1
            if (isSensitiveKeyName(authority, allowColon = true)) {
                return lastAtBefore(text, firstAt, regionEnd)
            }
            val rawKey = text.substring(regionStart, firstEq)
            if (isSecretQueryKey(decodeQueryKeyForDetection(rawKey))) return -1
            return lastAtBefore(text, firstAt, regionEnd)
        }
        if (validHostPort) {
            val hasFurtherDelimiter = regionEnd > firstAt && regionEnd < text.length &&
                (text[regionEnd] == '/' || text[regionEnd] == '?' || text[regionEnd] == '#')
            if (!hasFurtherDelimiter) return -1
        }
        return lastAtBefore(text, firstAt, regionEnd)
    }

    /**
     * True when a `#` inside a query value is actually the malformed userinfo
     * delimiter of an unencoded nested URL (`?redirect=https://user:p#ss@x/y`).
     * In that case the fragment must stay in the query so the nested URL
     * heuristic can strip the userinfo instead of leaving `user:p` visible.
     */
    private fun isMalformedUserinfoHashInsideQuery(tail: String, hashIdx: Int): Boolean {
        val queryIdx = tail.lastIndexOf('?', hashIdx - 1)
        if (queryIdx < 0) return false
        val slashPair = tail.lastIndexOf("//", hashIdx - 2)
        if (slashPair < queryIdx) return false
        val authorityStart = slashPair + 2
        if (authorityStart >= hashIdx) return false
        for (i in authorityStart until hashIdx) {
            val c = tail[i]
            if (c == '/' || c == '?' || c == '#' || isRegexWhitespace(c)) return false
        }
        return findMalformedUserinfoAt(tail, authorityStart, hashIdx) >= 0
    }

    /**
     * Redacts a fragment while preserving any trailing punctuation/quote run
     * outside the placeholder (`TopSecret)` -> `<redacted>)`), and preserves
     * an exactly `<redacted>` fragment with its suffix so repeated passes are
     * stable.
     */
    private fun redactFragmentToken(fragment: String): String {
        var end = fragment.length
        while (end > 0 && isFragmentTrailingDelimiter(fragment[end - 1])) end--
        val suffix = fragment.substring(end)
        val content = fragment.substring(0, end)
        return if (content == SECRET_PLACEHOLDER) {
            content + suffix
        } else {
            SECRET_PLACEHOLDER + suffix
        }
    }

    private fun isFragmentTrailingDelimiter(c: Char): Boolean =
        c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?' ||
            c == ')' || c == ']' || c == '}' || c == '"' || c == '\''

    private fun redactQuerySecrets(
        query: String,
        level: LogRedactionLevel,
        depth: Int,
    ): String {
        if (query.isEmpty()) return query
        val out = StringBuilder(query.length)
        var start = 0
        while (start <= query.length) {
            var end = start
            while (end < query.length && query[end] != '&' && query[end] != ';') {
                end++
            }
            if (end > start) {
                val part = query.substring(start, end)
                val eq = part.indexOf('=')
                if (eq >= 0) {
                    val rawKey = part.substring(0, eq)
                    val rawValue = part.substring(eq + 1)
                    val secretKey = isSecretQueryKey(decodeQueryKeyForDetection(rawKey)) ||
                        containsMalformedEncodedSecret(part)
                    if (secretKey) {
                        out.append(rawKey).append('=').append(SECRET_PLACEHOLDER)
                    } else {
                        val value = redactQueryValue(rawValue, level, depth)
                        out.append(rawKey).append('=').append(value)
                    }
                } else {
                    val secretKey = isSecretQueryKey(decodeQueryKeyForDetection(part))
                    if (secretKey) {
                        out.append(part).append('=').append(SECRET_PLACEHOLDER)
                    } else {
                        out.append(redactQueryValue(part, level, depth))
                    }
                }
            }
            if (end < query.length) {
                out.append(query[end])
                start = end + 1
            } else {
                break
            }
        }
        return out.toString()
    }

    /**
     * Redacts non-secret query values: structured secrets plus nested URLs
     * (e.g. `redirect=https://user:pass@evil/x`) with bounded recursion.
     * Once the nesting bound is reached a linear, non-recursive fail-closed
     * userinfo stripper runs (including the malformed `?`/`#`-in-userinfo
     * heuristic) instead of recursing further.
     */
    private fun redactQueryValue(
        value: String,
        level: LogRedactionLevel,
        depth: Int,
    ): String {
        if (value.isEmpty()) return value
        var s = value
        s = redactEncodedQueryAssignments(s)
        if (s.contains("//")) {
            s = if (depth < MAX_NESTED_URL_DEPTH) {
                redactUrlsInText(s, level, depth + 1)
            } else {
                stripUrlUserinfoFailClosed(s)
            }
            s = redactEncodedQueryAssignments(s)
        }
        return redactStructuredSecrets(s, includeHighEntropy = false)
    }

    /**
     * Redacts `percent%XXencodedSecretKey=value` assignments embedded in a
     * query value (e.g. `x=%2574oken=secret` or `x=%ZZtoken=secret`), keeping
     * the original encoded key prefix and failing closed to the end of the
     * value. Bounded iterative decoding; only percent-containing key segments
     * are considered so ordinary values/URLs are not over-redacted.
     */
    private fun redactEncodedQueryAssignments(value: String): String {
        if (!value.contains('%') || !value.contains('=')) return value
        var segmentStart = 0
        for (i in value.indices) {
            if (value[i] != '=') continue
            val key = value.substring(segmentStart, i)
            if (key.contains('%') && isSecretQueryKey(decodeQueryKeyForDetection(key))) {
                return value.substring(0, i + 1) + SECRET_PLACEHOLDER
            }
            segmentStart = i + 1
        }
        return value
    }

    private fun stripUrlUserinfoFailClosed(text: String): String {
        if (!text.contains("//")) return redactHashFragmentsFailClosed(text)
        val out = StringBuilder(text.length)
        var cursor = 0
        var search = 0
        while (search < text.length) {
            val slashPair = text.indexOf("//", search)
            if (slashPair < 0) break
            val authorityStart = slashPair + 2
            var delim = authorityStart
            while (delim < text.length) {
                val c = text[delim]
                if (c.isWhitespace() || c == '"' || c == '\'' || c == '<' || c == '>' ||
                    c == '/' || c == '?' || c == '#'
                ) {
                    break
                }
                delim++
            }
            var at = -1
            if (delim < text.length && (text[delim] == '?' || text[delim] == '#')) {
                at = findMalformedUserinfoAt(text, authorityStart, delim)
                if (at < 0) {
                    val authorityAt = text.lastIndexOf('@', delim - 1)
                    if (authorityAt >= authorityStart) at = authorityAt
                }
            } else {
                val authorityAt = text.lastIndexOf('@', delim - 1)
                if (authorityAt >= authorityStart) at = authorityAt
            }
            if (at >= authorityStart) {
                out.append(text, cursor, authorityStart)
                out.append(SECRET_PLACEHOLDER)
                cursor = at
                search = at + 1
            } else {
                search = if (delim > slashPair) delim else slashPair + 2
            }
        }
        out.append(text, cursor, text.length)
        return redactHashFragmentsFailClosed(out.toString())
    }

    /**
     * Redacts every remaining `#fragment` token linearly. Used by the
     * non-recursive URL fallback so deep nesting cannot leave a trailing
     * fragment visible. Preserves an existing standalone `#<redacted>` token
     * (idempotent) and stops at URL token delimiters.
     */
    private fun redactHashFragmentsFailClosed(text: String): String {
        if (!text.contains('#')) return text
        val out = StringBuilder(text.length)
        var last = 0
        var i = 0
        while (i < text.length) {
            val hash = text.indexOf('#', i)
            if (hash < 0) break
            var end = hash + 1
            while (end < text.length) {
                val c = text[end]
                if (c.isWhitespace() || c == '"' || c == '\'' || c == '>') break
                if (c == '<') {
                    val phLen = placeholderLengthAt(text, end)
                    if (phLen > 0) {
                        end += phLen
                        continue
                    }
                    break
                }
                end++
            }
            val content = text.substring(hash + 1, end)
            out.append(text, last, hash)
            out.append('#').append(redactFragmentToken(content))
            last = end
            i = if (end > hash + 1) end else hash + 1
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    /** Iterative bounded percent-decoding for query key detection only. */
    private fun decodeQueryKeyForDetection(rawKey: String): String {
        var current = rawKey
        var pass = 0
        while (pass < 3) {
            val next = urlDecodeTolerant(current)
            if (next == current) break
            current = next
            pass++
        }
        return current
    }

    private fun containsMalformedEncodedSecret(part: String): Boolean {
        if (!part.contains('%')) return false
        val segments = part.split('=')
        if (segments.size < 2) return false
        for (i in 0 until segments.size - 1) {
            val segment = segments[i]
            if (!hasMalformedPercent(segment)) continue
            if (isSecretQueryKey(decodeQueryKeyForDetection(segment))) return true
        }
        return false
    }

    private fun hasMalformedPercent(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            if (value[i] == '%') {
                if (i + 2 >= value.length || !isHexDigit(value[i + 1]) || !isHexDigit(value[i + 2])) {
                    return true
                }
                i += 3
            } else {
                i++
            }
        }
        return false
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isSecretQueryKey(key: String): Boolean {
        val lower = key.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (lower in SECRET_QUERY_KEY_EXACT) return true
        // Split into alphanumeric segments without regex.
        var i = 0
        while (i < lower.length) {
            while (i < lower.length && !lower[i].isAsciiLowerAlnum()) i++
            val start = i
            while (i < lower.length && lower[i].isAsciiLowerAlnum()) i++
            if (i > start) {
                val segment = lower.substring(start, i)
                if (segment in SECRET_QUERY_SEGMENTS || segment in SECRET_QUERY_KEY_EXACT) {
                    return true
                }
            }
        }
        // A malformed percent escape is retained literally; conservatively
        // detect sensitive names that follow/precede it once the `%` itself
        // has separated the valid encoded prefix.
        if (lower.contains('%')) {
            for (name in SECRET_QUERY_KEY_EXACT) {
                if (lower.contains(name)) return true
            }
        }
        return false
    }

    private fun Char.isAsciiLowerAlnum(): Boolean =
        this in 'a'..'z' || this in '0'..'9'

    /** URL-decodes valid `%XX` escapes and `+`, keeping invalid `%` literally. */
    private fun urlDecodeTolerant(value: String): String {
        if (!value.contains('%') && !value.contains('+')) return value
        val out = StringBuilder(value.length)
        val bytes = java.io.ByteArrayOutputStream()
        fun flushBytes() {
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), StandardCharsets.UTF_8))
                bytes.reset()
            }
        }
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '+') {
                flushBytes()
                out.append(' ')
                i++
            } else if (c == '%' && i + 2 < value.length &&
                isHexDigit(value[i + 1]) && isHexDigit(value[i + 2])
            ) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                flushBytes()
                out.append(c)
                i++
            }
        }
        flushBytes()
        return out.toString()
    }

    // -- Known secrets -----------------------------------------------------

    private fun secretVariants(knownSecrets: Collection<String>): List<String> {
        if (knownSecrets.isEmpty()) return emptyList()
        val variants = LinkedHashSet<String>()
        for (secret in knownSecrets) {
            if (secret.isBlank()) continue
            variants.add(secret)
            val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8.name())
            variants.add(encoded)
            if (encoded.contains('+')) variants.add(encoded.replace("+", "%20"))
        }
        return variants.sortedWith(
            compareByDescending<String> { it.length }.thenBy { it.lowercase(Locale.ROOT) },
        )
    }

    internal class SecretMatcher(val variants: List<String>) {
        private val regex: Regex = Regex(
            variants.joinToString("|") { Regex.escape(it) },
            RegexOption.IGNORE_CASE,
        )
        private val placeholderLikeVariants = variants.filter { FULL_PLACEHOLDER.matches(it) }
        private val placeholderRegex: Regex? = if (placeholderLikeVariants.isEmpty()) {
            null
        } else {
            Regex(
                placeholderLikeVariants.joinToString("|") { Regex.escape(it) },
                RegexOption.IGNORE_CASE,
            )
        }
        private val maxVariantLength: Int = variants.maxOfOrNull { it.length } ?: 0

        fun apply(text: String): String {
            if (text.isEmpty()) return text
            // Find all known-secret occurrences (including overlaps) and redact
            // their union. A match is skipped only when it lies entirely inside
            // a standalone placeholder, so a known secret containing a
            // placeholder token still matches across it.
            val placeholderRanges = if (text.contains('<')) {
                PLACEHOLDER_TOKEN.findAll(text).map { it.range.first to (it.range.last + 1) }.toList()
            } else {
                emptyList()
            }
            val intervals = ArrayList<IntArray>()
            var searchFrom = 0
            while (searchFrom < text.length) {
                val match = regex.find(text, searchFrom) ?: break
                val start = match.range.first
                val end = match.range.last + 1
                if (!isEntirelyInsidePlaceholder(placeholderRanges, start, end)) {
                    if (intervals.isNotEmpty() && start < intervals.last()[1]) {
                        // Merge true overlaps into one redacted span.
                        if (end > intervals.last()[1]) intervals.last()[1] = end
                    } else {
                        // Keep adjacent matches separate (stable idempotency).
                        intervals.add(intArrayOf(start, end))
                    }
                }
                searchFrom = start + 1
            }
            var out = text
            if (intervals.isNotEmpty()) {
                val sb = StringBuilder(text.length)
                var cursor = 0
                for (interval in intervals) {
                    val s = interval[0]
                    val e = interval[1]
                    if (s > cursor) sb.append(text, cursor, s)
                    sb.append(SECRET_PLACEHOLDER)
                    cursor = e
                }
                if (cursor < text.length) sb.append(text, cursor, text.length)
                out = sb.toString()
            }
            if (out.isEmpty()) return out
            val directPlaceholder = placeholderRegex
            if (directPlaceholder != null) {
                out = directPlaceholder.replace(out) { SECRET_PLACEHOLDER }
            }
            return out
        }

        private fun isEntirelyInsidePlaceholder(
            ranges: List<Pair<Int, Int>>,
            start: Int,
            endExclusive: Int,
        ): Boolean {
            if (ranges.isEmpty()) return false
            for ((rs, re) in ranges) {
                if (rs > start) return false
                if (rs <= start && endExclusive <= re) return true
            }
            return false
        }

        /**
         * Moves [cut] backwards so it never falls inside a known secret (or
         * URL-encoded variant) spanning the truncation boundary.
         */
        fun adjustCutBeforeSecrets(text: String, cut: Int): Int {
            if (cut <= 0 || cut >= text.length) return cut
            var adjusted = cut
            var iterations = 0
            while (adjusted > 0 && iterations < 8) {
                iterations++
                val windowStart = maxOf(0, adjusted - maxVariantLength)
                val windowEnd = minOf(text.length, adjusted + maxVariantLength)
                if (windowEnd <= windowStart) break
                val window = text.substring(windowStart, windowEnd)
                var nextCut = adjusted
                for (match in regex.findAll(window)) {
                    val absStart = windowStart + match.range.first
                    val absEnd = windowStart + match.range.last + 1
                    if (absStart < adjusted && absEnd > adjusted && absStart < nextCut) {
                        nextCut = absStart
                    }
                }
                if (nextCut == adjusted) break
                adjusted = nextCut
            }
            return adjusted
        }
    }

    private fun mapOutsidePlaceholders(text: String, transform: (String) -> String): String {
        if (text.isEmpty()) return text
        val matches = PLACEHOLDER_TOKEN.findAll(text)
        var last = 0
        val out = StringBuilder(text.length)
        for (match in matches) {
            val start = match.range.first
            if (start > last) out.append(transform(text.substring(last, start)))
            out.append(match.value)
            last = match.range.last + 1
        }
        if (last < text.length) out.append(transform(text.substring(last)))
        return out.toString()
    }

    // -- Literal paths/names -----------------------------------------------

    private fun buildLiteralMatcher(
        level: LogRedactionLevel,
        filePaths: Collection<String>,
        ruleNames: Collection<String>,
        profileNames: Collection<String>,
        sensitiveValues: Collection<String>,
    ): LiteralMatcher? {
        // key = lower-cased literal variant, value = placeholder
        val byLower = LinkedHashMap<String, String>()
        fun add(raw: String, placeholder: String, minLength: Int = 2) {
            val value = raw.trim()
            if (value.length < minLength) return
            val key = value.lowercase(Locale.ROOT)
            if (!byLower.containsKey(key)) byLower[key] = placeholder
        }

        // Paths/URLs sometimes embed a username/host/SSID that the user chose
        // to keep visible at PATHS; do not let a derived path segment turn one
        // of those sensitive-but-PATHS-visible values into a hidden token.
        val sensitiveLower = sensitiveValues
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }
            .toSet()

        if (level == LogRedactionLevel.PATHS || level == LogRedactionLevel.STRICT) {
            for (rawPath in filePaths) {
                val path = rawPath.trim()
                if (path.length < 2) continue
                add(path, "<path:${shortHash(path)}>")
                val normalized = path.replace('\\', '/')
                if (normalized != path) add(normalized, "<path:${shortHash(path)}>")
                val segments = normalized.split('/')
                for (segment in segments) {
                    val trimmed = segment.trim()
                    if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") continue
                    if (trimmed.lowercase(Locale.ROOT) in sensitiveLower) continue
                    add(trimmed, "<path:${shortHash(trimmed)}>")
                }
            }
        }
        if (level == LogRedactionLevel.STRICT) {
            for (rawName in ruleNames) {
                val name = rawName.trim()
                add(name, "<name:${shortHash(name)}>")
            }
            for (rawName in profileNames) {
                val name = rawName.trim()
                add(name, "<name:${shortHash(name)}>")
            }
            for (rawValue in sensitiveValues) {
                val value = rawValue.trim()
                add(value, "<name:${shortHash(value)}>")
            }
        }
        if (byLower.isEmpty()) return null
        return LiteralMatcher(byLower)
    }

    internal class LiteralMatcher(private val byLower: Map<String, String>) {
        private val shortKeys: Set<String> =
            byLower.keys.filter { it.length <= SHORT_LITERAL_MAX_CHARS }.toSet()

        private val regex: Regex? = run {
            if (byLower.isEmpty()) return@run null
            val variants = byLower.keys.sortedWith(
                compareByDescending<String> { it.length }.thenBy { it },
            )
            val parts = variants.map { variant ->
                val escaped = Regex.escape(variant)
                if (variant.length <= SHORT_LITERAL_MAX_CHARS) {
                    "(?<![A-Za-z0-9_.-])$escaped(?![A-Za-z0-9_.-])"
                } else {
                    "(?<![A-Za-z0-9_])$escaped(?![A-Za-z0-9_])"
                }
            }
            Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)
        }

        fun apply(text: String): String {
            val matcher = regex ?: return text
            if (text.isEmpty()) return text
            return matcher.replace(text) { match ->
                val key = match.value.lowercase(Locale.ROOT)
                val placeholder = byLower[key] ?: return@replace match.value
                if (isInsideUrlAuthority(text, match.range.first)) {
                    match.value
                } else {
                    placeholder
                }
            }
        }

        private fun isInsideUrlAuthority(text: String, index: Int): Boolean {
            var tokenStart = index
            while (tokenStart > 0) {
                val c = text[tokenStart - 1]
                if (c.isWhitespace() || c in "\"'()[]{}<>") break
                tokenStart--
            }
            val prefix = text.substring(tokenStart, index)
            val schemeIdx = prefix.indexOf("://")
            val authorityStart = when {
                schemeIdx >= 0 -> schemeIdx + 3
                prefix.startsWith("//") -> 2
                else -> return false
            }
            return prefix.indexOf('/', authorityStart) < 0
        }
    }

    // -- Generic path/name heuristic (PATHS/STRICT) -------------------------

    /**
     * Common file extensions for standalone filename detection. Deliberately
     * excludes TLD-like suffixes (`com`, `net`, `org`, `local`, ...) so bare
     * domains/hosts remain visible at PATHS and are handled at STRICT.
     */
    private val GENERIC_FILE_EXTENSIONS: Set<String> = setOf(
        "7z", "aac", "ai", "apk", "asc", "avi", "azw3", "bak", "bat", "bin",
        "bmp", "bz2", "c", "cer", "cfg", "conf", "cp", "cpp", "crdownload",
        "crt", "cs", "css", "csv", "db", "der", "dll", "doc", "docx", "dump",
        "eml", "eps", "epub", "exe", "flac", "flv", "gif", "gpg", "gz", "hash",
        "heic", "heif", "htm", "html", "ico", "ics", "img", "ini", "ipa", "iso",
        "java", "jpeg", "jpg", "js", "json", "jsonl", "jks", "key", "keystore",
        "kt", "lock", "log", "m4a", "m4v", "md", "mkv", "mobi", "mov", "mp3",
        "mp4", "msg", "odp", "ods", "odt", "ogg", "opus", "p12", "part", "pdf",
        "pem", "pfx", "png", "ppt", "pptx", "properties", "psd", "py", "rar",
        "raw", "rtf", "sha256", "sh", "sig", "so", "sql", "sqlite", "sqlite3",
        "svg", "tar", "tgz", "tif", "tiff", "tmp", "toml", "ts", "tsv", "txt",
        "vcf", "wav", "webm", "webp", "wma", "wmv", "xls", "xlsx", "xml", "xz",
        "yaml", "yml", "zip", "zst",
    )

    private const val MAX_SPACE_JOIN_TOKENS = 4
    private const val MAX_STANDALONE_SPACE_JOIN_TOKENS = 2
    private const val MAX_GENERIC_PATH_CHARS = 512

    private fun redactGenericPaths(text: String): String {
        if (text.isEmpty()) return text
        return mapOutsidePlaceholders(text) { chunk -> redactGenericPathsChunk(chunk) }
    }

    private fun isGenericTokenDelimiter(c: Char): Boolean =
        c.isWhitespace() || c == '"' || c == '\'' || c == '`' || c == '<' || c == '>' ||
            c == '(' || c == ')' || c == '[' || c == ']' || c == '{' || c == '}'

    private fun isGenericTrailingPunctuation(c: Char): Boolean =
        c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?' || c == ']' ||
            c == '}' || c == '>' || c == ')' || isGenericQuoteChar(c)

    private fun isGenericQuoteChar(c: Char): Boolean =
        c == '"' || c == '\'' || c == '`'

    /**
     * True for a quote character used inside a path token (e.g. `Bob's`,
     * `final".pdf`) rather than an outer wrapper delimiter. Requires
     * non-delimiter characters on both sides and a non-whitespace follower.
     */
    private fun isInnerGenericQuote(text: String, index: Int, tokenStart: Int): Boolean {
        if (index <= tokenStart || index + 1 >= text.length) return false
        if (!isGenericQuoteChar(text[index])) return false
        val prev = text[index - 1]
        val next = text[index + 1]
        return !isGenericTokenDelimiter(prev) &&
            !isGenericTokenDelimiter(next) &&
            !next.isWhitespace()
    }

    private fun trimGenericTokenEnd(text: String, start: Int, end: Int): Int {
        var e = end
        while (e > start && isGenericTrailingPunctuation(text[e - 1])) e--
        return e
    }

    /**
     * Redacts generic path-like / filename tokens in [chunk] linearly. Tokens
     * are delimiter-separated spans; bounded lookahead joins short spaced
     * filenames/paths such as `docs/My Report final.pdf` and parenthesized
     * suffixes such as `report (1).pdf` ending in a known file extension. The
     * lookahead is capped by [MAX_SPACE_JOIN_TOKENS] and
     * [MAX_GENERIC_PATH_CHARS], and does not absorb separators from prose into
     * a non-path start, keeping scanning linear. Anchored path spans may join
     * up to [MAX_SPACE_JOIN_TOKENS] continuations and expand backward over up
     * to that many capitalized words; standalone filename spans are stricter
     * ([MAX_STANDALONE_SPACE_JOIN_TOKENS] continuations = at most 3 words),
     * require both words capitalized for two-word joins or uniform word case
     * for longer runs (or the first two capitalized), so ordinary mixed-case
     * prose before a bare filename (for example `Standalone report.pdf`) is
     * kept. This is a conservative heuristic and may still over-redact short
     * capitalized prose before a filename; longer standalone names can be
     * only partially redacted by design.
     */
    private fun redactGenericPathsChunk(chunk: String): String {
        val length = chunk.length
        val out = StringBuilder(length)
        var last = 0
        var i = 0
        while (i < length) {
            if (isGenericTokenDelimiter(chunk[i])) {
                i++
                continue
            }
            val primaryStart = i
            while (i < length) {
                val c = chunk[i]
                if (!isGenericTokenDelimiter(c)) {
                    i++
                    continue
                }
                if (isInnerGenericQuote(chunk, i, primaryStart)) {
                    i++
                    continue
                }
                break
            }
            val tokenEnd = i
            // Skip only closing XML/HTML tag markers (`</password>`); normal
            // `<report.pdf>` / `<docs/My Report final.pdf>` wrappers delimit
            // and are absorbed/replaced with a clean `<path:...>` placeholder.
            if (primaryStart > 0 && chunk[primaryStart - 1] == '<' &&
                chunk[primaryStart] == '/'
            ) {
                continue
            }
            var coreEnd = trimGenericTokenEnd(chunk, primaryStart, tokenEnd)
            if (coreEnd <= primaryStart) continue
            var outputEnd = tokenEnd
            val tokenStart = expandBackwardGenericPathStart(
                chunk,
                primaryStart,
                last,
                tokenEnd,
            )

            val baseCore = chunk.substring(tokenStart, coreEnd)
            val anchoredStart = isAnchoredGenericPathStart(baseCore)
            val baseAlreadyComplete = isStandaloneGenericFilename(baseCore) ||
                (anchoredStart && hasKnownFileExtensionAtEnd(baseCore))
            if (baseCore.length <= MAX_GENERIC_PATH_CHARS &&
                !baseAlreadyComplete &&
                !isUrlLikeGenericToken(baseCore)
            ) {
                val baseWasPathLike = anchoredStart && looksLikeGenericPath(baseCore)
                val maxJoins = if (anchoredStart) {
                    MAX_SPACE_JOIN_TOKENS
                } else {
                    minOf(MAX_SPACE_JOIN_TOKENS, MAX_STANDALONE_SPACE_JOIN_TOKENS)
                }
                var scanPos = tokenEnd
                var joinedCoreEnd = coreEnd
                var joinedOutputEnd = tokenEnd
                var joinedCount = 0
                var firstContinuationStartsParen = false
                var anyContinuationStartsParen = false
                var firstContinuationCore: String? = null
                var joinedHadPathContinuation = false
                val baseCapitalized = isCapitalizedGenericWord(baseCore)
                var allWordsLowercase = baseCore.firstOrNull()?.isLowerCase() == true
                var allWordsCapitalized = baseCapitalized
                while (joinedCount < maxJoins) {
                    if (scanPos >= length) break
                    val nextStart: Int
                    if (chunk[scanPos] == '(') {
                        // Parenthesized suffix such as `report (1).pdf` or
                        // `report(1).pdf` (no separating space required).
                        nextStart = scanPos
                    } else if (chunk[scanPos] == ' ') {
                        var p = scanPos
                        while (p < length && chunk[p] == ' ') p++
                        if (p >= length) break
                        nextStart = p
                    } else {
                        break
                    }
                    if (isSpaceJoinHardDelimiter(chunk[nextStart])) break
                    var nextEnd = nextStart
                    while (nextEnd < length && !isSpaceJoinHardDelimiter(chunk[nextEnd])) nextEnd++
                    val nextCoreEnd = trimGenericTokenEnd(chunk, nextStart, nextEnd)
                    if (nextCoreEnd <= nextStart) break
                    if (nextCoreEnd - tokenStart > MAX_GENERIC_PATH_CHARS) break
                    val nextCore = chunk.substring(nextStart, nextCoreEnd)
                    if (isUrlLikeGenericToken(nextCore)) break
                    if (anchoredStart && (nextCore.startsWith("/") || nextCore.startsWith("\\\\"))) {
                        // Do not absorb a following absolute path/URL as part of
                        // this spaced candidate.
                        break
                    }
                    val nextHasSeparator = tokenHasPathSeparator(nextCore)
                    if (!anchoredStart &&
                        (nextHasSeparator || isWindowsDrivePrefix(nextCore))
                    ) {
                        // Path fragments start their own anchored candidate; do
                        // not absorb preceding prose into a path.
                        break
                    }
                    val nextIsFilename = isStandaloneGenericFilename(nextCore) ||
                        hasKnownFileExtensionAtEnd(nextCore)
                    val nextIsPathLike = nextHasSeparator ||
                        nextIsFilename ||
                        chunk[nextStart] == '('
                    if (nextIsPathLike) joinedHadPathContinuation = true
                    val currentCore = chunk.substring(tokenStart, joinedCoreEnd)
                    if (hasKnownFileExtensionAtEnd(currentCore)) break
                    if (chunk[nextStart] == '(') anyContinuationStartsParen = true
                    val nextCapitalized = isCapitalizedGenericWord(nextCore)
                    if (!nextCapitalized) allWordsCapitalized = false
                    if (nextCore.firstOrNull()?.isLowerCase() != true) allWordsLowercase = false
                    if (joinedCount == 0) {
                        firstContinuationStartsParen = chunk[nextStart] == '('
                        firstContinuationCore = nextCore
                    }
                    joinedCoreEnd = nextCoreEnd
                    joinedOutputEnd = nextEnd
                    scanPos = nextEnd
                    joinedCount++
                    val joined = chunk.substring(tokenStart, joinedCoreEnd)
                    if (hasKnownFileExtensionAtEnd(joined)) break
                }
                if (joinedCount > 0) {
                    val joined = chunk.substring(tokenStart, joinedCoreEnd)
                    val qualified = looksLikeGenericPath(joined) ||
                        isStandaloneGenericFilename(joined)
                    val accept = qualified && when {
                        anchoredStart -> !baseWasPathLike ||
                            hasKnownFileExtensionAtEnd(joined) ||
                            joinedHadPathContinuation
                        joinedCount == 1 && firstContinuationStartsParen -> true
                        baseCapitalized && firstContinuationCore?.let {
                            isCapitalizedGenericWord(it)
                        } == true -> true
                        joinedCount >= 2 && !anyContinuationStartsParen &&
                            (allWordsLowercase || allWordsCapitalized) -> true
                        else -> false
                    }
                    if (accept) {
                        coreEnd = joinedCoreEnd
                        outputEnd = joinedOutputEnd
                    }
                }
            }

            val candidate = chunk.substring(tokenStart, coreEnd)
            val replacement = redactGenericPathCandidate(candidate)
            if (replacement != null) {
                // An immediately angle-wrapped path/tag-like token
                // (`<report.pdf>`, `<docs/My Report final.pdf>`) is replaced
                // as a whole so the outer angle delimiters do not produce a
                // double-bracket `<<path:...>>`; other `<`/`>` delimiters
                // remain preserved around the placeholder.
                var replaceStart = tokenStart
                var replaceEnd = outputEnd
                if (coreEnd == outputEnd &&
                    tokenStart > 0 && chunk[tokenStart - 1] == '<' &&
                    outputEnd < length && chunk[outputEnd] == '>'
                ) {
                    replaceStart = tokenStart - 1
                    replaceEnd = outputEnd + 1
                }
                out.append(chunk, last, replaceStart)
                out.append(replacement)
                if (replaceEnd == outputEnd) {
                    out.append(chunk, coreEnd, outputEnd)
                }
                last = replaceEnd
                i = replaceEnd
            } else {
                // If a joined candidate failed, continue with the original
                // token span only so following tokens are still inspected.
                i = tokenEnd
            }
        }
        if (last == 0 && i <= length && out.isEmpty()) {
            // Fast path: no replacement and no appended prefix.
            return chunk
        }
        out.append(chunk, last, length)
        return out.toString()
    }

    /**
     * Expands a path token backwards over preceding capitalized plain words
     * separated only by spaces (e.g. `My Folder/report.pdf`). Conservative
     * guard: only a relative anchored token whose first path segment starts
     * uppercase, and only preceding non-delimiter capitalized words, so prose
     * such as `Failed upload photos/...` is not absorbed. Bounded by
     * [MAX_SPACE_JOIN_TOKENS] words and [MAX_GENERIC_PATH_CHARS].
     */
    private fun expandBackwardGenericPathStart(
        chunk: String,
        tokenStart: Int,
        minStart: Int,
        tokenEnd: Int,
    ): Int {
        if (tokenStart <= minStart || tokenStart >= chunk.length) return tokenStart
        val token = chunk.substring(tokenStart, tokenEnd)
        if (!isAnchoredGenericPathStart(token) || isUrlLikeGenericToken(token)) return tokenStart
        if (token.startsWith("/") || token.startsWith("\\") || isWindowsDrivePrefix(token)) {
            return tokenStart
        }
        val firstSegment = token.substringBefore('/').substringBefore('\\')
        if (!isCapitalizedGenericWord(firstSegment)) return tokenStart

        var candidateStart = tokenStart
        var added = 0
        while (added < MAX_SPACE_JOIN_TOKENS) {
            var spacesStart = candidateStart
            while (spacesStart > minStart && chunk[spacesStart - 1] == ' ') spacesStart--
            if (spacesStart == candidateStart || spacesStart <= minStart) break
            var prevStart = spacesStart
            while (prevStart > minStart && !isGenericTokenDelimiter(chunk[prevStart - 1])) {
                prevStart--
            }
            if (prevStart >= spacesStart) break
            val prevToken = chunk.substring(prevStart, spacesStart)
            if (prevToken.isEmpty() ||
                isUrlLikeGenericToken(prevToken) ||
                !isCapitalizedGenericWord(prevToken) ||
                tokenHasPathSeparator(prevToken) ||
                isWindowsDrivePrefix(prevToken)
            ) {
                break
            }
            if (tokenEnd - prevStart > MAX_GENERIC_PATH_CHARS) break
            candidateStart = prevStart
            added++
        }
        return candidateStart
    }

    private fun isAnchoredGenericPathStart(token: String): Boolean {
        if (token.length < 2 || isUrlLikeGenericToken(token)) return false
        return tokenHasPathSeparator(token) || isWindowsDrivePrefix(token)
    }

    private fun isUrlLikeGenericToken(token: String): Boolean =
        token.contains("://") || token.startsWith("//")

    private fun tokenHasPathSeparator(token: String): Boolean =
        token.any { it == '/' || it == '\\' }

    private fun isSpaceJoinHardDelimiter(c: Char): Boolean =
        c.isWhitespace() || c == '<' || c == '>' ||
            c == '[' || c == ']' || c == '{' || c == '}'

    private fun isCapitalizedGenericWord(token: String): Boolean {
        val first = token.firstOrNull() ?: return false
        return first.isUpperCase()
    }

    private fun isWindowsDrivePrefix(token: String): Boolean =
        token.length >= 3 && token[0].isAsciiLetter() && token[1] == ':' &&
            (token[2] == '\\' || token[2] == '/')

    /**
     * True when [token] ends with a standalone filename carrying a known
     * extension (checking only the final path component, so spaced path
     * segments such as `docs/My Report final.pdf` are recognized).
     */
    private fun hasKnownFileExtensionAtEnd(token: String): Boolean {
        var segmentStart = 0
        for (index in token.indices) {
            if (token[index] == '/' || token[index] == '\\') segmentStart = index + 1
        }
        if (segmentStart >= token.length) return false
        return isStandaloneGenericFilename(token.substring(segmentStart))
    }

    private fun looksLikeGenericPath(token: String): Boolean {
        if (token.length < 2) return false
        if (token.contains("://") || token.startsWith("//")) return false
        // After URL redaction, mapOutsidePlaceholders can expose the
        // `@host/` tail of `scheme://<redacted>@host/<path:...>` as a chunk.
        // Do not mistake that authority fragment for an absolute path.
        if (token.startsWith("@") && token.endsWith("/") &&
            token.indexOf('/') == token.length - 1
        ) {
            return false
        }
        if (isWindowsDrivePrefix(token)) return true
        if (token.startsWith("\\\\")) {
            return token.indexOf('\\', 2) > 2
        }
        if (token.startsWith("/")) {
            return token.any { it != '/' && it != '\\' && it != '.' }
        }
        if (token.any { it == '/' || it == '\\' }) {
            val separator = if (token.contains('\\')) '\\' else '/'
            val altSeparator = if (separator == '\\') '/' else '\\'
            val parts = token.split(separator, altSeparator).filter { it.isNotEmpty() }
            val meaningful = parts.filter { it != "." && it != ".." && it != "~" }
            if (meaningful.isEmpty()) return false
            if (token.startsWith("./") || token.startsWith("../") || token.startsWith("~/")) {
                return true
            }
            if (meaningful.size >= 3) return true
            if (meaningful.size == 2) {
                val lastPart = meaningful.last()
                if (isStandaloneGenericFilename(lastPart)) return true
                if (meaningful.any { part -> part.length in 2..4 && part.all { it in '0'..'9' } }) {
                    return true
                }
                if (token.endsWith("/") || token.endsWith("\\")) return true
            }
            if (meaningful.size == 1 &&
                (token.endsWith("/") || token.endsWith("\\")) &&
                meaningful[0].length >= 2
            ) {
                return true
            }
        }
        return false
    }

    private fun isStandaloneGenericFilename(token: String): Boolean {
        if (token.length < 3 || token.length > 255) return false
        if (token.indexOf(':') >= 0) return false
        if (token.any { it == '/' || it == '\\' || it == '?' || it == '&' }) return false
        val dot = token.lastIndexOf('.')
        if (dot <= 0 || dot >= token.length - 1) return false
        val extension = token.substring(dot + 1).lowercase(Locale.ROOT)
        if (extension !in GENERIC_FILE_EXTENSIONS) return false
        val base = token.substring(0, dot)
        if (base.isEmpty() || base.none { it.isLetterOrDigit() }) return false
        return true
    }

    /**
     * Returns a replacement for [token] when it is a generic path/filename, or
     * null to leave it untouched. Supports `key=/path` (path-shaped) prefixes by
     * preserving the key; a standalone filename containing `=` such as
     * `backup=2026.zip` is hashed as one placeholder. `@`/`=` inside tokens with
     * a separator or known extension are allowed as filename/path characters,
     * while standalone `user@host` and ordinary `key=value` text (no extension
     * or path separator) are not paths. Stable hash: identical token text
     * yields the same `<path:hash>` placeholder (idempotent because
     * placeholders are protected).
     */
    private fun redactGenericPathCandidate(token: String): String? {
        if (token.length < 2 || token.contains('<') || token.contains('>')) return null
        if (token.contains("://") || token.startsWith("//")) return null

        val eq = token.indexOf('=')
        if (eq > 0 && eq < token.length - 1 && isGenericKeyPrefix(token.substring(0, eq))) {
            val rest = token.substring(eq + 1)
            if (!rest.contains('=') && looksLikeGenericPath(rest)) {
                val redactedRest = redactGenericPathCandidate(rest)
                if (redactedRest != null) return token.substring(0, eq + 1) + redactedRest
            }
        }
        // `key:/path` (but not Windows `C:\...` or scheme `x://...`).
        val colon = token.indexOf(':')
        if (colon > 0 && colon < token.length - 1 && !isWindowsDrivePrefix(token) &&
            isGenericKeyPrefix(token.substring(0, colon)) &&
            token.getOrNull(colon + 1)?.let { it == '/' || it == '\\' } == true
        ) {
            val rest = token.substring(colon + 1)
            val redactedRest = redactGenericPathCandidate(rest)
            if (redactedRest != null) return token.substring(0, colon + 1) + redactedRest
        }

        return if (looksLikeGenericPath(token) || isStandaloneGenericFilename(token)) {
            "<path:${shortHash(token)}>"
        } else {
            null
        }
    }

    private fun isGenericKeyPrefix(prefix: String): Boolean {
        if (prefix.isEmpty() || prefix.length > 32) return false
        for (c in prefix) {
            if (!(c.isAsciiLetter() || c in '0'..'9' || c == '_' || c == '-' || c == '.')) {
                return false
            }
        }
        return true
    }

    // -- Input/output bounds -----------------------------------------------

    private fun isTokenBoundaryChar(c: Char): Boolean =
        c.isWhitespace() || c == '"' || c == '\'' || c == '(' || c == ')' ||
            c == '[' || c == ']' || c == '{' || c == '}' || c == '<' || c == '>'

    private fun capInput(text: String, secretMatcher: SecretMatcher?): Pair<String, Boolean> {
        if (text.length <= MAX_INPUT_CHARS) return text to false
        var end = MAX_INPUT_CHARS
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1

        // Prefer a clean line boundary in a small window, then whitespace.
        val newlineIdx = text.lastIndexOf('\n', end - 1)
        if (newlineIdx >= 0 && newlineIdx >= end - 4096) {
            end = newlineIdx
        } else {
            val windowStart = maxOf(0, end - 512)
            var ws = end - 1
            while (ws >= windowStart && !text[ws].isWhitespace()) ws--
            if (ws >= windowStart && ws > 0) end = ws
        }

        fun dropPartialTokenAtCut(candidate: Int): Int {
            if (candidate <= 0 || candidate >= text.length) return candidate
            val prevIsToken = !isTokenBoundaryChar(text[candidate - 1])
            val nextIsToken = !isTokenBoundaryChar(text[candidate])
            if (!prevIsToken || !nextIsToken) return candidate
            // The cut falls inside a whitespace-delimited token. Drop the whole
            // partial prefix of that token: it could be a URL userinfo
            // fragment, malformed percent escape, quote, or known-secret
            // fragment that would otherwise leak after later redaction.
            var tokenStart = candidate - 1
            while (tokenStart > 0 && !isTokenBoundaryChar(text[tokenStart - 1])) tokenStart--
            return tokenStart
        }

        // Adjust for known secrets and partial tokens until stable.
        var iterations = 0
        while (iterations++ < 4) {
            var next = end
            if (secretMatcher != null) {
                next = secretMatcher.adjustCutBeforeSecrets(text, next)
            }
            next = dropPartialTokenAtCut(next)
            if (next == end) break
            end = next
        }

        // Also drop a final whitespace-delimited token that looks like a URL /
        // userinfo fragment even when the cut was nominally on a boundary.
        if (end > 0 && !isTokenBoundaryChar(text[end - 1])) {
            var tokenStart = end - 1
            while (tokenStart > 0 && !isTokenBoundaryChar(text[tokenStart - 1])) tokenStart--
            val token = text.substring(tokenStart, end)
            if (token.contains("://") || token.contains("//") || token.contains('@')) {
                end = tokenStart
                var next = end
                if (secretMatcher != null) {
                    next = secretMatcher.adjustCutBeforeSecrets(text, next)
                }
                next = dropPartialTokenAtCut(next)
                end = next
            }
        }

        val safeEnd = end.coerceIn(0, text.length)
        val prefix = if (safeEnd == 0) "" else text.substring(0, safeEnd)
        return prefix to true
    }

    internal fun capInputForTest(
        text: String,
        knownSecrets: Collection<String> = emptyList(),
    ): Pair<String, Boolean> = capInput(text, buildSecretMatcher(knownSecrets))

    private fun looksHighEntropy(token: String): Boolean {
        if (token.length < 32) return false
        var upper = false
        var lower = false
        var digit = false
        for (c in token) {
            when {
                c in 'A'..'Z' -> upper = true
                c in 'a'..'z' -> lower = true
                c in '0'..'9' -> digit = true
            }
            if (upper && lower && digit) return true
        }
        return false
    }

    private fun truncate(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= TRUNCATION_MARKER.length) return TRUNCATION_MARKER.take(maxChars)
        var end = maxChars - TRUNCATION_MARKER.length
        if (end > 0 && end < text.length && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end) + TRUNCATION_MARKER
    }

    internal fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        val hex = "0123456789abcdef"
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val b = digest[i].toInt() and 0xff
            sb.append(hex[b ushr 4])
            sb.append(hex[b and 0x0f])
        }
        return sb.toString()
    }
}

// Top-level aliases for callers that prefer plain functions.
fun redactText(
    text: String,
    level: LogRedactionLevel,
    knownSecrets: Collection<String> = emptyList(),
    ruleNames: Collection<String> = emptyList(),
    profileNames: Collection<String> = emptyList(),
    filePaths: Collection<String> = emptyList(),
    sensitiveValues: Collection<String> = emptyList(),
): String = LogRedaction.redactText(
    text,
    level,
    knownSecrets,
    ruleNames,
    profileNames,
    filePaths,
    sensitiveValues,
)

fun redactUrl(
    url: String,
    level: LogRedactionLevel,
    knownSecrets: Collection<String> = emptyList(),
): String = LogRedaction.redactUrl(url, level, knownSecrets)

fun redactEntries(
    entries: List<SyncLogEntry>,
    level: LogRedactionLevel,
    knownSecrets: Collection<String> = emptyList(),
    ruleNames: Collection<String> = emptyList(),
    profileNames: Collection<String> = emptyList(),
    filePaths: Collection<String> = emptyList(),
    sensitiveValues: Collection<String> = emptyList(),
): List<SyncLogEntry> = LogRedaction.redactEntries(
    entries,
    level,
    knownSecrets,
    ruleNames,
    profileNames,
    filePaths,
    sensitiveValues,
)
