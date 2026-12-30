package com.webdavsync.sync

import com.webdavsync.data.SyncLogEntry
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

    private val PEM_BLOCK = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----""",
        RegexOption.IGNORE_CASE,
    )

    private val PEM_UNTERMINATED = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----[\s\S]*""",
        RegexOption.IGNORE_CASE,
    )

    /** Placeholder tokens (12 hex = 48-bit unkeyed pseudonym hash). */
    private const val PLACEHOLDER_PATTERN =
        """<(?:redacted|path:[0-9a-f]{12}|name:[0-9a-f]{12}|url:[0-9a-f]{12}|host:[0-9a-f]{12}|user:[0-9a-f]{12}|id:[0-9a-f]{12})>"""

    /** A placeholder is protected only as a complete standalone token. */
    private const val PROTECTED_PLACEHOLDER_PATTERN =
        """(?<![A-Za-z0-9_.-])$PLACEHOLDER_PATTERN(?![A-Za-z0-9_.-])"""

    /**
     * Sensitive key names. Prefixes/suffixes must be separated with `-`, `_`
     * or `.` so `my_password`, `secret_key`, `X_API_KEY` and `Set_Cookie`
     * match while ordinary words such as `monkey` or `secretary` do not.
     */
    private const val SENSITIVE_KEY_ALTERNATIVES =
        "authorization|credentials?|credential|password|passwd|passphrase|token|secret|" +
            "api[-_]?key|private[-_]?key|access[-_]?key|signing[-_]?key|encryption[-_]?key|" +
            "session(?:[-_]?id)?|sid|jwt|bearer|cookie|etag|signature|sig|auth|pass|code|key"

    private const val SENSITIVE_KEY_NAMES =
        """(?<![A-Za-z0-9_.-])(?:(?:[A-Za-z0-9_.-]*[-_.])?(?:$SENSITIVE_KEY_ALTERNATIVES)(?:[-_.][A-Za-z0-9_.-]*)?)(?![A-Za-z0-9_.-])"""

    private const val XML_SENSITIVE_KEY_NAMES =
        """(?<![A-Za-z0-9_.:-])(?:(?:[A-Za-z0-9_.:-]*[-_.:])?(?:$SENSITIVE_KEY_ALTERNATIVES)(?:[-_.:][A-Za-z0-9_.:-]*)?)(?![A-Za-z0-9_.:-])"""

    private val URL_IN_TEXT = Regex(
        """(?<![A-Za-z0-9_/])(?:[A-Za-z][A-Za-z0-9+.-]*:)?//(?:$PLACEHOLDER_PATTERN|[^\s"'<>])+""",
    )

    private val URL_PLACEHOLDER = Regex("""^<url:[0-9a-f]{12}>$""")
    private val PATH_PLACEHOLDER = Regex("""^/<path:[0-9a-f]{12}>$""")
    private val FULL_PLACEHOLDER = Regex("""^$PLACEHOLDER_PATTERN$""")

    /**
     * JSON-style sensitive key/value pairs, e.g. `"password":"hunter2"` or
     * `'token': 'x y'`. Both quoted and unquoted values are fully redacted;
     * an unterminated quoted value is redacted to end of line as a fail-closed
     * fallback.
     */
    private val JSON_SECRET = Regex(
        """(?i)(["']$SENSITIVE_KEY_NAMES["']\s*:\s*)("(?:\\.|[^"\\\r\n])*"|"(?:\\.|[^"\\\r\n])+|'(?:\\.|[^'\\\r\n])*'|'(?:\\.|[^'\\\r\n])+|[^\s,}\]"']+)""",
    )

    /**
     * XML-style sensitive elements, e.g. `<password>hunter2</password>` and
     * `<token>...</token>`. Tag names may be namespaced/prefixed.
     */
    private val XML_SECRET = Regex(
        """(?is)(<$XML_SENSITIVE_KEY_NAMES(?:\s[^>]*)?>)([^<]+)(</[A-Za-z0-9_.:-]+\s*>)""",
    )

    /** Fail-closed handling for an unterminated sensitive XML element. */
    private val XML_UNTERMINATED = Regex(
        """(?is)(<$XML_SENSITIVE_KEY_NAMES(?:\s[^>]*)?>)([^<]+)$""",
    )

    /**
     * Sensitive header lines (Authorization, Proxy-Authorization, Cookie,
     * Set-Cookie, Set_Cookie, X-Api-Key, X_Auth_Token, Token, Password, ...).
     * Header names allow `_`, `.` and `-`. Folded continuation lines (LF/CRLF
     * followed by leading whitespace) are consumed and redacted with the
     * header value until the next non-continuation line.
     */
    private val SENSITIVE_HEADER = Regex(
        """(?im)($SENSITIVE_KEY_NAMES[ \t]*:[ \t]*)([^\s\r\n][^\r\n]*)((?:(?:\r\n|\n|\r)[ \t]+[^\r\n]*)*)""",
    )

    /**
     * Explicit `password=`, `my_password=`, `token=`, `api_key=`,
     * `password=<hunter2>`, quoted values with spaces and `code=` style
     * values. Matching quoted values preserve full redaction including spaces;
     * unterminated quotes redact to end of line.
     */
    private val SENSITIVE_ASSIGNMENT = Regex(
        """(?i)($SENSITIVE_KEY_NAMES[ \t]*[:=][ \t]*)("(?:\\.|[^"\\\r\n])*"|"(?:\\.|[^"\\\r\n])+|'(?:\\.|[^'\\\r\n])*'|'(?:\\.|[^'\\\r\n])+|[^\s&;,)\]}"'\r\n]+)""",
    )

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
     * (`//user:pass@host/path`) are handled like absolute URLs; malformed
     * `?`/`#` characters inside userinfo are stripped as userinfo up to the
     * first `/` after the scheme. Malformed/non-URL input is secret-redacted
     * at [NONE] and hashed as a URL at [PATHS]/[STRICT]. Output is bounded by
     * [MAX_OUTPUT_CHARS].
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
        val out = secrets?.apply(core) ?: core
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

    private fun redactEntryWithContext(
        entry: SyncLogEntry,
        level: LogRedactionLevel,
        context: RedactionContext,
    ): SyncLogEntry {
        val ruleId = when {
            entry.ruleId == null -> null
            level == LogRedactionLevel.STRICT && entry.ruleId.isNotBlank() ->
                "<id:${shortHash(entry.ruleId)}>"
            else -> entry.ruleId
        }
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

    private fun redactTextWithContext(text: String, context: RedactionContext): String {
        if (text.isEmpty()) return text
        val (prepared, inputCapped) = capInput(text, context.secretMatcher)
        if (prepared.isEmpty()) {
            return if (inputCapped) truncate(TRUNCATION_MARKER, MAX_OUTPUT_CHARS) else ""
        }
        var out = prepared

        // 1. PEM private key blocks (terminated, then unterminated tail).
        out = PEM_BLOCK.replace(out) { SECRET_PLACEHOLDER }
        out = PEM_UNTERMINATED.replace(out) { SECRET_PLACEHOLDER }

        // 2. URLs embedded in free text (scheme-absolute and scheme-relative:
        //    credentials, query secrets, paths, or the whole URL at STRICT).
        if (out.contains("//")) {
            out = URL_IN_TEXT.replace(out) { match ->
                val raw = match.value
                var core = raw
                var suffix = ""
                while (core.isNotEmpty() && core.last() in ".,;:!?)]}") {
                    suffix = core.last() + suffix
                    core = core.dropLast(1)
                }
                redactUrlCore(core, context.level) + suffix
            }
        }

        // 3. Structured secrets, header lines, explicit assignments,
        //    bearer/basic tokens and conservative high-entropy base64-like
        //    tokens. Placeholders are only skipped when standalone.
        out = mapOutsidePlaceholders(out) { chunk ->
            redactStructuredSecrets(chunk, includeHighEntropy = true)
        }

        // 4. Paths/names at the configured level, using dictionaries built
        //    once per call/batch.
        val literalMatcher = context.literalMatcher
        if (literalMatcher != null) {
            out = mapOutsidePlaceholders(out) { chunk -> literalMatcher.apply(chunk) }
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
        var s = JSON_SECRET.replace(chunk) { match ->
            val raw = match.groupValues[2]
            val value = when {
                raw.startsWith("\"") -> "\"$SECRET_PLACEHOLDER\""
                raw.startsWith("'") -> "'$SECRET_PLACEHOLDER'"
                else -> SECRET_PLACEHOLDER
            }
            match.groupValues[1] + value
        }
        s = XML_SECRET.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER + match.groupValues[3]
        }
        s = XML_UNTERMINATED.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER
        }
        s = SENSITIVE_HEADER.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER
        }
        s = SENSITIVE_ASSIGNMENT.replace(s) { match ->
            match.groupValues[1] + SECRET_PLACEHOLDER
        }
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

    // -- Contexts ----------------------------------------------------------

    private class RedactionContext(
        val level: LogRedactionLevel,
        val secretMatcher: SecretMatcher?,
        val literalMatcher: LiteralMatcher?,
    )

    private fun buildContext(
        level: LogRedactionLevel,
        knownSecrets: Collection<String>,
        ruleNames: Collection<String>,
        profileNames: Collection<String>,
        filePaths: Collection<String>,
        sensitiveValues: Collection<String>,
    ): RedactionContext {
        val secretMatcher = buildSecretMatcher(knownSecrets)
        val literalMatcher = if (level == LogRedactionLevel.NONE) {
            null
        } else {
            buildLiteralMatcher(level, filePaths, ruleNames, profileNames, sensitiveValues)
        }
        return RedactionContext(level, secretMatcher, literalMatcher)
    }

    private fun buildSecretMatcher(knownSecrets: Collection<String>): SecretMatcher? {
        val variants = secretVariants(knownSecrets)
        return if (variants.isEmpty()) null else SecretMatcher(variants)
    }

    // -- URL handling ------------------------------------------------------

    private fun redactUrlCore(raw: String, level: LogRedactionLevel): String {
        if (level == LogRedactionLevel.STRICT) {
            if (URL_PLACEHOLDER.matches(raw)) return raw
            return "<url:${shortHash(raw)}>"
        }

        val schemeIdx = raw.indexOf("://")
        val outputPrefix: String
        val afterScheme: String
        if (schemeIdx > 0 && schemeIdx <= 32) {
            val scheme = raw.substring(0, schemeIdx)
            if (!scheme.matches(Regex("[A-Za-z][A-Za-z0-9+.-]*"))) {
                return if (level == LogRedactionLevel.NONE) {
                    redactStructuredSecrets(raw, includeHighEntropy = true)
                } else {
                    if (URL_PLACEHOLDER.matches(raw)) raw else "<url:${shortHash(raw)}>"
                }
            }
            outputPrefix = "$scheme://"
            afterScheme = raw.substring(schemeIdx + 3)
        } else if (raw.startsWith("//")) {
            outputPrefix = "//"
            afterScheme = raw.substring(2)
        } else {
            // No usable scheme: cannot split authority/path safely.
            if (level == LogRedactionLevel.NONE) {
                return redactStructuredSecrets(raw, includeHighEntropy = true)
            }
            if (URL_PLACEHOLDER.matches(raw)) return raw
            return "<url:${shortHash(raw)}>"
        }

        // Userinfo is stripped up to the first `/` after the scheme, even when
        // malformed raw `?`/`#` characters appear inside userinfo. This keeps
        // `https://user:p?ss@host/path` from leaking `user:p` as authority.
        val firstSlash = afterScheme.indexOf('/')
        val authoritySearchEnd = if (firstSlash >= 0) firstSlash else afterScheme.length
        var remainder = afterScheme
        var hadUserinfo = false
        if (authoritySearchEnd > 0) {
            val atIdx = afterScheme.lastIndexOf('@', authoritySearchEnd - 1)
            if (atIdx >= 0) {
                hadUserinfo = true
                remainder = afterScheme.substring(atIdx + 1)
            }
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
        if (hashIdx >= 0) {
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
            else -> redactQuerySecrets(query)
        }

        val out = StringBuilder()
        out.append(outputPrefix).append(redactedAuthority).append(redactedPath)
        if (redactedQuery != null && redactedQuery.isNotEmpty()) {
            out.append('?').append(redactedQuery)
        }
        if (fragment != null) {
            out.append('#').append(SECRET_PLACEHOLDER)
        }
        return out.toString()
    }

    private fun redactQuerySecrets(query: String): String {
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
                val rawKey = if (eq >= 0) part.substring(0, eq) else part
                val key = urlDecode(rawKey)
                if (isSecretQueryKey(key)) {
                    out.append(rawKey).append('=').append(SECRET_PLACEHOLDER)
                } else {
                    out.append(part)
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

    private fun isSecretQueryKey(key: String): Boolean {
        val lower = key.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (lower in SECRET_QUERY_KEY_EXACT) return true
        val segments = lower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        return segments.any {
            it in SECRET_QUERY_SEGMENTS || it in SECRET_QUERY_KEY_EXACT
        }
    }

    private fun urlDecode(value: String): String = try {
        java.net.URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        value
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

    private class SecretMatcher(val variants: List<String>) {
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
            var out = text
            val directPlaceholder = placeholderRegex
            if (directPlaceholder != null) {
                out = directPlaceholder.replace(out) { SECRET_PLACEHOLDER }
            }
            if (out.isEmpty()) return out
            return mapOutsidePlaceholders(out) { chunk ->
                regex.replace(chunk) { SECRET_PLACEHOLDER }
            }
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

    private class LiteralMatcher(private val byLower: Map<String, String>) {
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

    // -- Input/output bounds -----------------------------------------------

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

        if (secretMatcher != null) {
            end = secretMatcher.adjustCutBeforeSecrets(text, end)
        }

        // Never keep a partial URL token at the cut; drop the whole prefix of
        // the token so userinfo cannot leak as an unparsed authority fragment.
        if (end > 0 && end < text.length) {
            var tokenStart = end
            while (tokenStart > 0) {
                val c = text[tokenStart - 1]
                if (c.isWhitespace() || c in "\"'()[]{}<>") break
                tokenStart--
            }
            val partialToken = text[end].let { c ->
                !c.isWhitespace() && c !in "\"'()[]{}<>"
            }
            if (tokenStart < end && partialToken) {
                val tokenPrefix = text.substring(tokenStart, minOf(end, tokenStart + 32))
                val looksUrl = tokenPrefix.startsWith("//") || tokenPrefix.contains("://")
                if (looksUrl) {
                    end = tokenStart
                    if (secretMatcher != null) {
                        end = secretMatcher.adjustCutBeforeSecrets(text, end)
                    }
                }
            }
        }

        val safeEnd = end.coerceIn(0, text.length)
        val prefix = if (safeEnd == 0) "" else text.substring(0, safeEnd)
        return prefix to true
    }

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
