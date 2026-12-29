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
 *   but fragments are always redacted.
 * - [PATHS]: as [NONE] plus file/folder paths, basenames and path segments
 *   (including URL paths) are replaced with stable `<path:xxxxxxxx>`
 *   placeholders, and URL queries are replaced with `<redacted>`. URL hosts are
 *   kept.
 * - [STRICT]: as [PATHS] plus URLs become `<url:xxxxxxxx>`, rule/profile names
 *   and [sensitiveValues][redactText] (usernames, SSIDs, server addresses)
 *   become `<name:xxxxxxxx>`, bare e-mail addresses become
 *   `<user:xxxxxxxx>`, bare IPv4/domain addresses become `<host:xxxxxxxx>`, and
 *   rule ids in [redactEntries] become `<id:xxxxxxxx>`.
 *
 * Placeholder hashes are the first 8 lowercase hex characters of SHA-256 of
 * the original value, so repeating the same value produces the same token
 * while hiding the value itself. Replacement placeholders (`<redacted>`,
 * `<path:...>`, ...) are never re-redacted, which makes redaction idempotent.
 *
 * Known secrets are matched literally, case-insensitively, longest first, in a
 * single pass outside existing placeholders. Non-blank secrets of any length
 * are replaced; URL-encoded forms (both `+` and `%20` space encodings) are
 * included. Blank secrets are ignored. Base64/hex strings that are not
 * credential headers or known secrets are not decoded; the conservative
 * high-entropy heuristic only catches mixed-class base64-like tokens of 32+
 * characters.
 */
enum class LogRedactionLevel { NONE, PATHS, STRICT }

object LogRedaction {

    /** Maximum returned character count for [redactText] output. */
    const val MAX_OUTPUT_CHARS: Int = 64 * 1024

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

    /** Placeholder tokens protected from subsequent redaction passes. */
    private const val PLACEHOLDER_PATTERN =
        """<(?:redacted|path:[0-9a-f]{8}|name:[0-9a-f]{8}|url:[0-9a-f]{8}|host:[0-9a-f]{8}|user:[0-9a-f]{8}|id:[0-9a-f]{8})>"""

    private val URL_IN_TEXT = Regex(
        """[A-Za-z][A-Za-z0-9+.-]*://(?:$PLACEHOLDER_PATTERN|[^\s"'<>])+""",
    )

    private val URL_PLACEHOLDER = Regex("""^<url:[0-9a-f]{8}>$""")
    private val PATH_PLACEHOLDER = Regex("""^/<path:[0-9a-f]{8}>$""")

    /**
     * Sensitive header lines (Authorization, Proxy-Authorization, Cookie,
     * Set-Cookie, X-Api-Key, X-Auth-Token, Token, Password, ...). The value on
     * the line is replaced while the header name is kept for diagnostics.
     */
    private val SENSITIVE_HEADER = Regex(
        """(?im)(\b[a-z0-9-]*(?:authorization|auth|credential|password|passwd|passphrase|token|secret|api[-_]?key|key|cookie|etag)[a-z0-9-]*[ \t]*:[ \t]*)([^\s\r\n][^\r\n]*)""",
    )

    /** Explicit `password=`, `token=`, `api_key=`, `code=` style values. */
    private val SENSITIVE_ASSIGNMENT = Regex(
        """(?i)(?<![A-Za-z0-9_])((?:client[_-]?secret|access[_-]?token|refresh[_-]?token|id[_-]?token|api[_-]?key|apikey|passphrase|password|passwd|pwd|pass|secret|token|key|signature|sig|authorization|auth|credentials?|session[_-]?id|code|etag)[ \t]*[:=][ \t]*)("[^"]*"|'[^']*'|[^\s&;,)\]<>}]+)""",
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

    private val SECRET_QUERY_KEY = Regex(
        """(?i)^(?:.*[_-])?(?:token|password|passwd|pwd|passphrase|secret|api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret|signature|sig|authorization|auth|credentials?|key|code|pass|session(?:id)?)$""",
    )

    private val PLACEHOLDER_TOKEN = Regex(PLACEHOLDER_PATTERN)

    private val STRICT_EMAIL = Regex(
        """\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,63}\b""",
    )

    private val STRICT_IPV4 = Regex(
        """(?<![0-9.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![0-9.])""",
    )

    private val STRICT_HOSTNAME = Regex(
        """(?i)(?<![A-Za-z0-9._-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}(?![A-Za-z0-9._-])""",
    )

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
     *   [STRICT].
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
        var out = text

        // 1. PEM private key blocks (terminated, then unterminated tail).
        out = PEM_BLOCK.replace(out, SECRET_PLACEHOLDER)
        out = PEM_UNTERMINATED.replace(out, SECRET_PLACEHOLDER)

        // 2. URLs embedded in free text (credentials, query secrets, paths,
        //    or the whole URL at STRICT).
        if (out.contains("://")) {
            out = URL_IN_TEXT.replace(out) { match ->
                val raw = match.value
                var core = raw
                var suffix = ""
                while (core.isNotEmpty() && core.last() in ".,;:!?)]}") {
                    suffix = core.last() + suffix
                    core = core.dropLast(1)
                }
                redactUrlCore(core, level) + suffix
            }
        }

        // 3. Header lines, explicit assignments, bearer/basic tokens and
        //    conservative high-entropy base64-like tokens.
        out = mapOutsidePlaceholders(out) { chunk ->
            var s = SENSITIVE_HEADER.replace(chunk) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
            s = SENSITIVE_ASSIGNMENT.replace(s) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
            s = BEARER_TOKEN.replace(s) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
            s = BASIC_TOKEN.replace(s) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
            HIGH_ENTROPY_TOKEN.replace(s) { match ->
                val token = match.value
                if (looksHighEntropy(token)) SECRET_PLACEHOLDER else token
            }
        }

        // 4. Paths/names at the configured level.
        if (level == LogRedactionLevel.PATHS || level == LogRedactionLevel.STRICT) {
            val replacements = buildLiteralReplacements(
                level = level,
                filePaths = filePaths,
                ruleNames = ruleNames,
                profileNames = profileNames,
                sensitiveValues = sensitiveValues,
            )
            out = applyLiteralReplacements(out, replacements)
        }

        // 5. STRICT: addresses/identities that were not supplied explicitly.
        if (level == LogRedactionLevel.STRICT) {
            out = mapOutsidePlaceholders(out) { chunk ->
                var s = STRICT_EMAIL.replace(chunk) { "<user:${shortHash(it.value)}>" }
                s = STRICT_IPV4.replace(s) { "<host:${shortHash(it.value)}>" }
                s = STRICT_HOSTNAME.replace(s) { "<host:${shortHash(it.value)}>" }
                s
            }
        }

        // 6. Known secrets last so they also clean up any residual occurrence
        //    in text that survived structural redaction.
        out = applyKnownSecrets(out, knownSecrets)

        // 7. Bounded output.
        return truncate(out, MAX_OUTPUT_CHARS)
    }

    /**
     * Redacts a single URL. Always removes userinfo, secret query values and
     * fragments. At [PATHS] the path is hashed and the query is hidden; at
     * [STRICT] the whole URL becomes `<url:hash>`. Malformed/non-URL input is
     * secret-redacted at [NONE] and hashed as a URL at [PATHS]/[STRICT].
     */
    fun redactUrl(
        url: String,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
    ): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val core = redactUrlCore(raw, level)
        return applyKnownSecrets(core, knownSecrets)
    }

    /**
     * Returns a copy of [entries] with titles, messages, conflict paths and
     * (at [STRICT]) rule ids redacted. Conflict relative paths are also added
     * to the file-path dictionary automatically so their occurrences in
     * messages are hidden at [PATHS]/[STRICT].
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
        return entries.map { entry ->
            redactEntry(
                entry = entry,
                level = level,
                knownSecrets = knownSecrets,
                ruleNames = ruleNames,
                profileNames = profileNames,
                filePaths = allPaths,
                sensitiveValues = sensitiveValues,
            )
        }
    }

    /** Single-entry convenience variant of [redactEntries]. */
    fun redactEntry(
        entry: SyncLogEntry,
        level: LogRedactionLevel,
        knownSecrets: Collection<String> = emptyList(),
        ruleNames: Collection<String> = emptyList(),
        profileNames: Collection<String> = emptyList(),
        filePaths: Collection<String> = emptyList(),
        sensitiveValues: Collection<String> = emptyList(),
    ): SyncLogEntry {
        val ruleId = when {
            entry.ruleId == null -> null
            level == LogRedactionLevel.STRICT && entry.ruleId.isNotBlank() ->
                "<id:${shortHash(entry.ruleId)}>"
            else -> entry.ruleId
        }
        return entry.copy(
            title = redactText(
                entry.title,
                level,
                knownSecrets,
                ruleNames,
                profileNames,
                filePaths,
                sensitiveValues,
            ),
            message = redactText(
                entry.message,
                level,
                knownSecrets,
                ruleNames,
                profileNames,
                filePaths,
                sensitiveValues,
            ),
            ruleId = ruleId,
            conflicts = entry.conflicts.map { conflict ->
                conflict.copy(
                    relativePath = redactText(
                        conflict.relativePath,
                        level,
                        knownSecrets,
                        ruleNames,
                        profileNames,
                        filePaths,
                        sensitiveValues,
                    ),
                )
            },
        )
    }

    // -- URL handling ------------------------------------------------------

    private fun redactUrlCore(raw: String, level: LogRedactionLevel): String {
        if (level == LogRedactionLevel.STRICT) {
            if (URL_PLACEHOLDER.matches(raw)) return raw
            return "<url:${shortHash(raw)}>"
        }
        val schemeIdx = raw.indexOf("://")
        if (schemeIdx <= 0 || schemeIdx > 32) {
            // No usable scheme: cannot split authority/path safely.
            if (level == LogRedactionLevel.NONE) {
                return redactBaseSecretsOnly(raw)
            }
            if (URL_PLACEHOLDER.matches(raw)) return raw
            return "<url:${shortHash(raw)}>"
        }
        val scheme = raw.substring(0, schemeIdx)
        if (!scheme.matches(Regex("[A-Za-z][A-Za-z0-9+.-]*"))) {
            return if (level == LogRedactionLevel.NONE) redactBaseSecretsOnly(raw) else "<url:${shortHash(raw)}>"
        }
        var rest = raw.substring(schemeIdx + 3)

        var fragment: String? = null
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = rest.substring(hashIdx + 1)
            rest = rest.substring(0, hashIdx)
        }

        var query: String? = null
        val queryIdx = rest.indexOf('?')
        if (queryIdx >= 0) {
            query = rest.substring(queryIdx + 1)
            rest = rest.substring(0, queryIdx)
        }

        val slashIdx = rest.indexOf('/')
        var authority = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
        var path = if (slashIdx >= 0) rest.substring(slashIdx) else ""

        // Userinfo (username:password or username) is always hidden.
        val atIdx = authority.lastIndexOf('@')
        if (atIdx >= 0) {
            authority = "$SECRET_PLACEHOLDER@${authority.substring(atIdx + 1)}"
        }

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
                when {
                    query.isEmpty() -> ""
                    query == SECRET_PLACEHOLDER -> SECRET_PLACEHOLDER
                    else -> SECRET_PLACEHOLDER
                }
            }
            else -> redactQuerySecrets(query)
        }

        val out = StringBuilder()
        out.append(scheme).append("://").append(authority).append(redactedPath)
        if (redactedQuery != null && redactedQuery.isNotEmpty()) {
            out.append('?').append(redactedQuery)
        }
        if (fragment != null) {
            out.append('#').append(SECRET_PLACEHOLDER)
        }
        return out.toString()
    }

    private fun redactBaseSecretsOnly(raw: String): String {
        var out = SENSITIVE_HEADER.replace(raw) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
        out = SENSITIVE_ASSIGNMENT.replace(out) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
        out = BEARER_TOKEN.replace(out) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
        out = BASIC_TOKEN.replace(out) { "${it.groupValues[1]}$SECRET_PLACEHOLDER" }
        return out
    }

    private fun redactQuerySecrets(query: String): String {
        if (query.isEmpty()) return query
        return query.split('&').joinToString("&") { part ->
            if (part.isEmpty()) return@joinToString part
            val eq = part.indexOf('=')
            val rawKey = if (eq >= 0) part.substring(0, eq) else part
            val key = urlDecode(rawKey)
            if (isSecretQueryKey(key)) {
                "$rawKey=$SECRET_PLACEHOLDER"
            } else {
                part
            }
        }
    }

    private fun isSecretQueryKey(key: String): Boolean =
        SECRET_QUERY_KEY.matches(key.trim())

    private fun urlDecode(value: String): String = try {
        java.net.URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        value
    }

    // -- Known secrets -----------------------------------------------------

    private fun applyKnownSecrets(text: String, knownSecrets: Collection<String>): String {
        val variants = secretVariants(knownSecrets)
        if (variants.isEmpty() || text.isEmpty()) return text
        val pattern = variants.joinToString("|") { Regex.escape(it) }
        val regex = Regex(pattern, RegexOption.IGNORE_CASE)
        return mapOutsidePlaceholders(text) { chunk ->
            regex.replace(chunk, SECRET_PLACEHOLDER)
        }
    }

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

    // -- Literal paths/names -----------------------------------------------

    private fun buildLiteralReplacements(
        level: LogRedactionLevel,
        filePaths: Collection<String>,
        ruleNames: Collection<String>,
        profileNames: Collection<String>,
        sensitiveValues: Collection<String>,
    ): Map<String, String> {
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
        return byLower
    }

    private fun applyLiteralReplacements(text: String, byLower: Map<String, String>): String {
        if (byLower.isEmpty() || text.isEmpty()) return text
        val variants = byLower.keys.sortedWith(
            compareByDescending<String> { it.length }.thenBy { it },
        )
        val regex = Regex(
            variants.joinToString("|") { Regex.escape(it) },
            RegexOption.IGNORE_CASE,
        )
        return mapOutsidePlaceholders(text) { chunk ->
            regex.replace(chunk) { match ->
                byLower[match.value.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    // -- Misc helpers ------------------------------------------------------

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
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end) + TRUNCATION_MARKER
    }

    internal fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        val hex = "0123456789abcdef"
        val sb = StringBuilder(8)
        for (i in 0 until 4) {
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
