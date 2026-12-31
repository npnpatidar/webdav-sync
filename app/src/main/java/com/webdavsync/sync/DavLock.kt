package com.webdavsync.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Pure RFC 4918 WebDAV `LOCK` / `UNLOCK` / lock discovery protocol primitives
 * for DAV-07 Slice L1. This file intentionally has no Android, OkHttp,
 * network, DataStore, engine or UI dependencies and no global mutable state:
 * every builder returns a deterministic [DavLockRequest] and every parser is
 * fail-safe and bounded (returning `null` / an empty result instead of
 * throwing for malformed or hostile input).
 *
 * The builders/parsers are not wired into [WebDavClient], [SyncEngine] or any
 * capability/state model in this slice, so default behaviour is unchanged.
 *
 * Normative references:
 * - RFC 4918 §6.5 lock tokens are URIs; §10.1 defines `Coded-URL` as
 *   `"<" absolute-URI ">"`; §10.5 defines the `Lock-Token` header.
 * - RFC 4918 §9.10.1 `LOCK` creation (`lockinfo` body, `Depth`, optional
 *   `Timeout`), §9.10.2 refresh (body-less `LOCK` with a single lock token in
 *   `If`, optional `Timeout`), §9.10.3 `Depth` default/valid values, §9.11
 *   `UNLOCK` (`Lock-Token` header).
 * - RFC 4918 §10.7 `Timeout` grammar (`1#TimeType`, `Second-<1..2^32-1>` or
 *   `Infinite`), §14.1 `activelock`, §14.3 `collection`, §14.4 `depth`,
 *   §14.5 `error`, §14.10 `lockentry`, §14.11 `lockinfo`, §14.12 `lockroot`,
 *   §14.13 `lockscope`, §14.14 `locktoken`, §14.15 `locktype`, §14.17
 *   `owner`, §14.18 `prop`, §14.29 `timeout`.
 * - RFC 4918 §15.8 `lockdiscovery`, §15.10 `supportedlock`, §16
 *   precondition/postcondition error elements.
 *
 * Compatibility note: this module deliberately does NOT relax the strict
 * `Coded-URL` token validation of [DavConditional]. Non-compliant servers that
 * return bare numeric tokens (for example rclone's `<1798727694>`) are
 * rejected here too; see [validateLockToken] / [parseLockTokenHeader].
 */
object DavLock {

    const val METHOD_LOCK = "LOCK"
    const val METHOD_UNLOCK = "UNLOCK"
    const val DEPTH_HEADER = "Depth"
    const val TIMEOUT_HEADER = "Timeout"
    const val IF_HEADER = "If"
    const val LOCK_TOKEN_HEADER = "Lock-Token"
    const val CONTENT_TYPE_HEADER = "Content-Type"
    const val XML_CONTENT_TYPE = "application/xml; charset=utf-8"
    const val DAV_NAMESPACE = "DAV:"

    /** Same bound as [DavConditional.MAX_LOCK_TOKEN_CHARS] (RFC 4918 §6.5). */
    const val MAX_LOCK_TOKEN_CHARS = 1024

    /** Maximum generated/parsed plain-text `owner` value length. */
    const val MAX_OWNER_CHARS = 1024

    /** Maximum generated/parsed `href` value length (`lockroot`, errors). */
    const val MAX_HREF_CHARS = 4096

    /** Maximum accepted `Timeout` header / list value length. */
    const val MAX_TIMEOUT_HEADER_CHARS = 512

    /** Maximum `TimeType` items in a `Timeout` header (`1#TimeType`). */
    const val MAX_TIMEOUT_TYPES = 8

    /** RFC 4918 §10.7: `Second-0` is invalid; maximum is 2^32 - 1. */
    const val MIN_TIMEOUT_SECONDS = 1L
    const val MAX_TIMEOUT_SECONDS = 4_294_967_295L

    /** XML input caps (String chars and UTF-8 stream bytes). */
    const val MAX_XML_CHARS = 256 * 1024
    const val MAX_XML_BYTES = 256 * 1024

    /** XML linear-tokenizer structural caps. */
    const val MAX_XML_DEPTH = 64
    const val MAX_XML_NODES = 10_000
    const val MAX_XML_ATTRIBUTES = 32

    /** Per-property cardinality caps. */
    const val MAX_ACTIVE_LOCKS = 64
    const val MAX_LOCK_ENTRIES = 64
    const val MAX_ERROR_HREFS = 64

    private const val MAX_TIMEOUT_VALUE_CHARS = 32

    private val CONTROL = Regex("[\\u0000-\\u001F\\u007F]")

    /**
     * Matches [DavConditional]'s private `ABSOLUTE_URI` exactly: any scheme,
     * no fragment, no whitespace/control/delimiters. Kept self-contained so
     * this pure module has no dependency on private helpers while retaining
     * identical strictness (verified by tests).
     */
    private val ABSOLUTE_URI = Regex(
        "^[A-Za-z][A-Za-z0-9+.-]*:[A-Za-z0-9._~:/?\\[\\]@!\$&'()*+,;=%-]+$",
    )

    /** Lock scope per RFC 4918 §6.2 and §14.13 (`lockscope`). */
    enum class LockScope(val wireName: String) {
        EXCLUSIVE("exclusive"),
        SHARED("shared"),
    }

    /** Lock depth per RFC 4918 §9.10.3 / §14.4 (`0` or `infinity`). */
    enum class LockDepth(val wireName: String) {
        ZERO("0"),
        INFINITY("infinity"),
    }

    /** RFC 4918 §14.15 defines only the write lock type. */
    enum class LockType(val wireName: String) {
        WRITE("write"),
    }

    /** Normalized RFC 4918 §10.7 `TimeType`. */
    sealed class LockTimeout {
        /** `Second-N`, 1 <= N <= 2^32 - 1. */
        data class Seconds(val seconds: Long) : LockTimeout() {
            init {
                require(seconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
                    "Timeout seconds must be between $MIN_TIMEOUT_SECONDS and $MAX_TIMEOUT_SECONDS"
                }
            }
        }

        /** `Infinite`: parsed for completeness but never used to compute expiry. */
        object Infinite : LockTimeout()

        val wireValue: String
            get() = when (this) {
                is Seconds -> "Second-$seconds"
                Infinite -> "Infinite"
            }

        val isInfinite: Boolean get() = this === Infinite

        val secondsOrNull: Long? get() = (this as? Seconds)?.seconds

        companion object {
            fun of(seconds: Long): Seconds = Seconds(seconds)
        }
    }

    /**
     * One `DAV:activelock` entry (RFC 4918 §14.1 / §15.8). [token] is the
     * bare absolute-URI lock token without angle brackets; [owner] is plain
     * extracted text (never raw XML); [lockRootHref] is validated for bounds
     * and control characters but is never fetched or used as a local path.
     */
    data class ActiveLock(
        val scope: LockScope,
        val type: LockType = LockType.WRITE,
        val depth: LockDepth,
        val owner: String? = null,
        val timeout: LockTimeout? = null,
        val token: String,
        val lockRootHref: String? = null,
    )

    /** Parsed `DAV:lockdiscovery` property (zero or more active locks per §15.8). */
    data class LockDiscovery(
        val locks: List<ActiveLock>,
    ) {
        val isEmpty: Boolean get() = locks.isEmpty()
        fun singleOrNull(): ActiveLock? = locks.singleOrNull()
    }

    /** One `DAV:lockentry` (`lockscope` + `locktype` per RFC 4918 §14.10). */
    data class LockEntry(
        val scope: LockScope,
        val type: LockType = LockType.WRITE,
    )

    /** Parsed `DAV:supportedlock` property (RFC 4918 §15.10). */
    data class SupportedLockInfo(
        val entries: List<LockEntry>,
    ) {
        val scopes: Set<LockScope> get() = entries.map { it.scope }.toSet()
        val writeScopes: Set<LockScope> get() = scopes
        val supportsExclusiveWrite: Boolean
            get() = entries.any { it.type == LockType.WRITE && it.scope == LockScope.EXCLUSIVE }
        val supportsSharedWrite: Boolean
            get() = entries.any { it.type == LockType.WRITE && it.scope == LockScope.SHARED }
        val isEmpty: Boolean get() = entries.isEmpty()
    }

    /**
     * Recognized RFC 4918 §16 lock-related precondition/postcondition codes.
     * [NO_SUCH_LOCK] is not defined by RFC 4918 (the RFC uses
     * `lock-token-matches-request-uri` for gone/out-of-scope tokens) but is
     * recognized as a compatibility condition for callers that need it.
     */
    enum class LockErrorCondition(val wireName: String) {
        NO_CONFLICTING_LOCK("no-conflicting-lock"),
        LOCK_TOKEN_SUBMITTED("lock-token-submitted"),
        NO_SUCH_LOCK("no-such-lock"),
        LOCK_TOKEN_MATCHES_REQUEST_URI("lock-token-matches-request-uri"),
        ;

        companion object {
            fun fromWireName(name: String): LockErrorCondition? =
                entries.firstOrNull { it.wireName == name }
        }
    }

    /**
     * Fail-safe result of parsing a `DAV:error` body (RFC 4918 §14.5 / §16).
     * [isDavError] is false for malformed, oversized, wrong-namespace or
     * non-error bodies; unknown condition elements are ignored.
     */
    data class LockErrorResult(
        val isDavError: Boolean,
        val conditions: Set<LockErrorCondition>,
        val hrefs: List<String>,
    ) {
        fun has(condition: LockErrorCondition): Boolean = condition in conditions

        companion object {
            val NONE = LockErrorResult(false, emptySet(), emptyList())
        }
    }

    /**
     * Deterministic request description: HTTP method, ordered headers and an
     * optional UTF-8 XML body (`null` for body-less refresh/UNLOCK requests).
     */
    data class DavLockRequest(
        val method: String,
        val headers: List<Pair<String, String>>,
        val body: String? = null,
    ) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

        val hasBody: Boolean get() = body != null

        fun bodyBytes(): ByteArray? = body?.toByteArray(Charsets.UTF_8)
    }

    // ---------------------------------------------------------------------
    // Token / Depth / Timeout validation and formatting
    // ---------------------------------------------------------------------

    private fun unwrapAngleToken(token: String, label: String): String {
        if (token.startsWith("<") || token.endsWith(">")) {
            require(token.length >= 2 && token.startsWith("<") && token.endsWith(">")) {
                "$label has mismatched angle brackets"
            }
            return token.substring(1, token.length - 1)
        }
        return token
    }

    private fun validateLockTokenInnerOrNull(inner: String): String? {
        if (inner.isEmpty() || inner.length > MAX_LOCK_TOKEN_CHARS) return null
        if (CONTROL.containsMatchIn(inner)) return null
        if (inner.any { it.isWhitespace() }) return null
        if ('<' in inner || '>' in inner || '#' in inner) return null
        if (!ABSOLUTE_URI.matches(inner)) return null
        return inner
    }

    /**
     * Validates a lock token (bare or wrapped in `<...>`) as a Coded-URL inner
     * value per RFC 4918 §6.5 / §10.1: non-empty absolute URI, no fragment,
     * no control/whitespace/delimiters, at most [MAX_LOCK_TOKEN_CHARS] chars.
     * Throws [IllegalArgumentException] on failure; matches
     * [DavConditional.validateLockToken] and returns the bare token.
     */
    fun validateLockToken(token: String): String {
        val inner = unwrapAngleToken(token, "Lock token")
        return validateLockTokenInnerOrNull(inner)
            ?: throw IllegalArgumentException("Lock token must be a valid absolute-URI Coded-URL")
    }

    /** Non-throwing form of [validateLockToken]. */
    fun isValidLockToken(token: String): Boolean =
        try {
            validateLockToken(token)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

    /**
     * Formats a lock token as the RFC 4918 §10.5 `Lock-Token` header value
     * (`Coded-URL`: `"<" absolute-URI ">"`). Accepts a bare or bracketed valid
     * token and throws [IllegalArgumentException] for bare/invalid tokens.
     */
    fun formatLockTokenHeader(token: String): String = "<${validateLockToken(token)}>"

    /**
     * Parses one `Lock-Token` header/XML Coded-URL value strictly: trims HTTP
     * OWS (SP/HTAB), requires enclosing `<...>` and returns the bare token, or
     * `null` for bare tokens, non-URIs (e.g. rclone `<1798727694>`), control
     * characters, fragments, delimiter injection or overlong values.
     */
    fun parseLockTokenHeader(value: String?): String? {
        if (value == null) return null
        if (value.length > MAX_LOCK_TOKEN_CHARS + 64) return null
        val trimmed = value.trim { it == ' ' || it == '\t' }
        if (trimmed.length < 3 || !trimmed.startsWith("<") || !trimmed.endsWith(">")) return null
        val inner = trimmed.substring(1, trimmed.length - 1)
        if ('<' in inner || '>' in inner) return null
        return validateLockTokenInnerOrNull(inner)
    }

    /** Requires exactly one non-empty `Lock-Token` header value. */
    fun parseLockTokenHeaders(values: List<String>?): String? {
        if (values == null || values.size != 1) return null
        return parseLockTokenHeader(values[0])
    }

    /** Parses a `Depth` header value (`0` or `infinity`); null otherwise. */
    fun parseDepthHeader(raw: String?): LockDepth? {
        if (raw == null) return null
        if (raw.length > 32 || CONTROL.containsMatchIn(raw)) return null
        val trimmed = raw.trim { it == ' ' || it == '\t' }
        return when (trimmed) {
            LockDepth.ZERO.wireName -> LockDepth.ZERO
            LockDepth.INFINITY.wireName -> LockDepth.INFINITY
            else -> null
        }
    }

    /**
     * Validates a `Depth` header value per RFC 4918 §9.10.3 / §10.2: only
     * `0` or `infinity` are legal for `LOCK` (never `1`, blank, control or
     * implicit default infinity). Throws [IllegalArgumentException] on failure.
     */
    fun validateDepthHeader(raw: String): LockDepth =
        parseDepthHeader(raw)
            ?: throw IllegalArgumentException("Depth must be 0 or infinity for LOCK")

    private fun parseSingleTimeout(token: String): LockTimeout? {
        if (token.isEmpty() || token.length > MAX_TIMEOUT_VALUE_CHARS) return null
        if (CONTROL.containsMatchIn(token)) return null
        if (token != token.trim()) return null
        if (token.any { it.isWhitespace() }) return null
        if (token == "Infinite") return LockTimeout.Infinite
        if (!token.startsWith("Second-")) return null
        val digits = token.substring("Second-".length)
        if (digits.isEmpty() || digits.length > 10 || digits.any { it !in '0'..'9' }) return null
        val seconds = digits.toLongOrNull() ?: return null
        if (seconds !in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) return null
        return LockTimeout.Seconds(seconds)
    }

    /**
     * Parses one RFC 4918 §10.7 `TimeType` value (`Second-N` with
     * 1 <= N <= 2^32-1, or `Infinite`). Returns `null` for malformed,
     * zero/negative, overflow, control or overlong values. Leading/trailing
     * whitespace is trimmed (as XML `#PCDATA` text may be indented).
     */
    fun parseTimeout(raw: String?): LockTimeout? {
        if (raw == null || raw.length > MAX_TIMEOUT_VALUE_CHARS + 16) return null
        val trimmed = raw.trim()
        return parseSingleTimeout(trimmed)
    }

    /**
     * Parses a `Timeout` header value `1#TimeType` per RFC 4918 §10.7 (e.g.
     * `Infinite, Second-4100000000`). Each element must be a valid `Second-N`
     * or `Infinite`; CR/LF/NUL/other control characters, empty list elements,
     * more than [MAX_TIMEOUT_TYPES] entries and overlong values return `null`.
     */
    fun parseTimeoutHeader(raw: String?): List<LockTimeout>? {
        if (raw == null) return null
        if (raw.isEmpty() || raw.length > MAX_TIMEOUT_HEADER_CHARS) return null
        if (raw.any { it.isISOControl() && it != '\t' }) return null
        val parts = raw.split(',')
        if (parts.isEmpty() || parts.size > MAX_TIMEOUT_TYPES) return null
        val out = ArrayList<LockTimeout>(parts.size)
        for (part in parts) {
            val token = part.trim { it == ' ' || it == '\t' }
            if (token.isEmpty()) return null
            out += parseSingleTimeout(token) ?: return null
        }
        return out
    }

    /** Formats a single [LockTimeout] back to its canonical wire value. */
    fun formatTimeout(timeout: LockTimeout): String = timeout.wireValue

    /** Formats/validates a request timeout as `Second-N` (RFC 4918 §10.7). */
    fun formatTimeoutSeconds(seconds: Long): String =
        LockTimeout.Seconds(seconds).wireValue

    /** Formats a non-empty bounded `Timeout` header value list. */
    fun formatTimeoutHeader(timeouts: List<LockTimeout>): String {
        require(timeouts.isNotEmpty()) { "Timeout header requires at least one TimeType" }
        require(timeouts.size <= MAX_TIMEOUT_TYPES) { "Timeout header has too many TimeTypes" }
        val value = timeouts.joinToString(", ") { it.wireValue }
        require(value.length <= MAX_TIMEOUT_HEADER_CHARS) { "Timeout header is too long" }
        return value
    }

    /**
     * Validates/normalizes a `Timeout` header value per RFC 4918 §10.7.
     * Throws [IllegalArgumentException] for malformed/unsafe values.
     */
    fun validateTimeoutHeader(raw: String): String =
        formatTimeoutHeader(
            parseTimeoutHeader(raw.trim { it == ' ' || it == '\t' })
                ?: throw IllegalArgumentException("Invalid Timeout header"),
        )

    // ---------------------------------------------------------------------
    // Request builders (RFC 4918 §9.10 / §9.11 / §10.5 / §10.7)
    // ---------------------------------------------------------------------

    private fun appendXmlEscapedText(value: String, label: String): String {
        require(value.isNotEmpty()) { "$label cannot be empty" }
        require(value.isNotBlank()) { "$label cannot be blank" }
        require(value.length <= MAX_OWNER_CHARS) { "$label is too long" }
        require(!value.any { it.isISOControl() }) { "$label contains control characters" }
        val escaped = StringBuilder(value.length + 8)
        var i = 0
        while (i < value.length) {
            val cp = Character.codePointAt(value, i)
            require(isValidXmlCodePoint(cp)) { "$label contains characters invalid in XML" }
            when (cp) {
                '&'.code -> escaped.append("&amp;")
                '<'.code -> escaped.append("&lt;")
                '>'.code -> escaped.append("&gt;")
                '"'.code -> escaped.append("&quot;")
                '\''.code -> escaped.append("&apos;")
                else -> escaped.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return escaped.toString()
    }

    private fun validateRequestTimeout(seconds: Long?): String? {
        if (seconds == null) return null
        require(seconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
            "Timeout seconds must be between $MIN_TIMEOUT_SECONDS and $MAX_TIMEOUT_SECONDS"
        }
        return formatTimeoutSeconds(seconds)
    }

    /**
     * Builds a new-lock `LOCK` request (RFC 4918 §9.10.1 / §14.11).
     *
     * Scope/type are deliberately restricted to an exclusive write lock:
     * shared locks are coordination, not exclusion, and no shared option is
     * exposed by this builder. [depth] is mandatory (no implicit infinity
     * default per §9.10.3); `Depth: 0` is recommended for file locks.
     * [owner] is optional plain text only (strictly XML-escaped, bounded,
     * controls rejected; callers cannot inject raw XML). [timeoutSeconds]
     * is validated per §10.7 and emitted as `Timeout: Second-N`.
     */
    fun buildLockCreateRequest(
        depth: LockDepth,
        timeoutSeconds: Long? = null,
        owner: String? = null,
    ): DavLockRequest {
        val timeoutHeader = validateRequestTimeout(timeoutSeconds)
        val ownerXml = owner?.let { "<D:owner>${appendXmlEscapedText(it, "Lock owner")}</D:owner>" }.orEmpty()
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:lockinfo xmlns:D=\"$DAV_NAMESPACE\">" +
            "<D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:locktype><D:write/></D:locktype>" +
            ownerXml +
            "</D:lockinfo>"
        val headers = buildList {
            add(DEPTH_HEADER to depth.wireName)
            if (timeoutHeader != null) add(TIMEOUT_HEADER to timeoutHeader)
            add(CONTENT_TYPE_HEADER to XML_CONTENT_TYPE)
        }
        return DavLockRequest(METHOD_LOCK, headers, body)
    }

    /**
     * Builds a body-less `LOCK` refresh request (RFC 4918 §9.10.2 / §7.7):
     * `If: (<lock-token>)` with exactly one Coded-URL token and optional
     * `Timeout: Second-N`. No body and no `Lock-Token` header are sent on
     * refresh; the server MUST ignore `Depth` on refresh, so it is omitted.
     * Throws [IllegalArgumentException] for an invalid token/timeout.
     */
    fun buildLockRefreshRequest(
        token: String,
        timeoutSeconds: Long? = null,
    ): DavLockRequest {
        val bareToken = validateLockToken(token)
        val timeoutHeader = validateRequestTimeout(timeoutSeconds)
        val ifHeader = DavConditional.buildIfHeader(
            resourceTag = null,
            conditions = listOf(DavConditional.Condition.lockToken(bareToken)),
        )
        val headers = buildList {
            add(IF_HEADER to ifHeader)
            if (timeoutHeader != null) add(TIMEOUT_HEADER to timeoutHeader)
        }
        return DavLockRequest(METHOD_LOCK, headers, body = null)
    }

    /**
     * Builds an `UNLOCK` request (RFC 4918 §9.11 / §10.5) with a validated
     * `Lock-Token: <absolute-URI>` Coded-URL request header and no body.
     * Throws [IllegalArgumentException] for bare/non-URI/control/overlong
     * tokens (including rclone-style numeric tokens).
     */
    fun buildUnlockRequest(token: String): DavLockRequest {
        val header = formatLockTokenHeader(token)
        return DavLockRequest(
            METHOD_UNLOCK,
            headers = listOf(LOCK_TOKEN_HEADER to header),
            body = null,
        )
    }

    // ---------------------------------------------------------------------
    // Timeout / lease helpers (pure; optional for later engine slices)
    // ---------------------------------------------------------------------

    /**
     * Computes an absolute expiry epoch from [nowEpochMs] and a finite
     * [LockTimeout]. Returns `null` for `Infinite` or arithmetic overflow
     * (never assume an `Infinite` lock has a usable local expiry; RFC 4918
     * §6.6 also notes locks may disappear early or outlive their timeout).
     */
    fun timeoutExpiresAtEpochMs(nowEpochMs: Long, timeout: LockTimeout): Long? {
        if (nowEpochMs < 0L) return null
        val seconds = timeout.secondsOrNull ?: return null
        val deltaMs = seconds * 1000L
        if (nowEpochMs > Long.MAX_VALUE - deltaMs) return null
        return nowEpochMs + deltaMs
    }

    /**
     * Computes the epoch at which a lease should be refreshed using the
     * conservative margin from the DAV-07 design: `max(30s, 20% of lease)`,
     * clamped so the deadline never precedes acquisition and arithmetic
     * overflow/`Infinite` returns `null`.
     */
    fun refreshDueAtEpochMs(acquiredAtEpochMs: Long, timeout: LockTimeout): Long? {
        if (acquiredAtEpochMs < 0L) return null
        val seconds = timeout.secondsOrNull ?: return null
        val durationMs = seconds * 1000L
        if (acquiredAtEpochMs > Long.MAX_VALUE - durationMs) return null
        val expiresAt = acquiredAtEpochMs + durationMs
        val marginMs = maxOf(30_000L, durationMs / 5L).coerceAtMost(durationMs)
        return expiresAt - marginMs
    }

    // ---------------------------------------------------------------------
    // `Lock-Token` / timeout / supportedlock / error parsers
    // ---------------------------------------------------------------------

    /**
     * Parses an RFC 4918 §15.10 `DAV:supportedlock` property, accepting either
     * a `DAV:supportedlock` root or a `DAV:prop` wrapper containing exactly one
     * such property. Only `write` lockentries with `exclusive`/`shared` scopes
     * are returned. Returns `null` on malformed/oversized/ambiguous XML or
     * wrong root (fail-closed); an empty valid property returns an empty
     * [SupportedLockInfo] (capability helper returns false).
     */
    fun parseSupportedLock(xml: String): SupportedLockInfo? =
        try {
            parseSupportedLockDocument(xml)
        } catch (_: Exception) {
            null
        }

    /** InputStream overload of [parseSupportedLock]; reads at most [MAX_XML_BYTES]. */
    fun parseSupportedLock(input: InputStream): SupportedLockInfo? =
        try {
            val xml = readBoundedUtf8(input) ?: return null
            parseSupportedLockDocument(xml)
        } catch (_: Exception) {
            null
        }

    private fun parseSupportedLockDocument(xml: String): SupportedLockInfo? {
        val root = parseXmlTree(xml) ?: return null
        val property = when {
            root.isDav("supportedlock") -> root
            root.isDav("prop") -> {
                if (hasNonWhitespaceDirectText(root)) return null
                val nodes = root.davChildren("supportedlock")
                if (nodes.size != 1) return null
                nodes[0]
            }
            else -> return null
        }
        if (hasNonWhitespaceDirectText(property)) return null
        val entries = ArrayList<LockEntry>()
        for (child in property.children) {
            if (child.namespace != DAV_NAMESPACE) continue
            if (child.localName != "lockentry") continue
            if (entries.size >= MAX_LOCK_ENTRIES) return null
            val parsed = parseLockEntry(child)
            if (!parsed.valid) return null
            parsed.entry?.let { entries += it }
        }
        return SupportedLockInfo(entries)
    }

    private data class ParsedLockEntry(val valid: Boolean, val entry: LockEntry?)

    private fun parseLockEntry(node: XmlNode): ParsedLockEntry {
        if (hasNonWhitespaceDirectText(node)) return ParsedLockEntry(false, null)
        val groups = node.children.filter { it.namespace == DAV_NAMESPACE }.groupBy { it.localName }
        val scopeNodes = groups["lockscope"] ?: return ParsedLockEntry(false, null)
        if (scopeNodes.size != 1) return ParsedLockEntry(false, null)
        val typeNodes = groups["locktype"] ?: return ParsedLockEntry(false, null)
        if (typeNodes.size != 1) return ParsedLockEntry(false, null)
        val scope = parseLockScopeField(scopeNodes[0]) ?: return ParsedLockEntry(false, null)
        if (hasNonWhitespaceDirectText(typeNodes[0])) return ParsedLockEntry(false, null)
        val typeChildren = typeNodes[0].children.filter { it.namespace == DAV_NAMESPACE }
        if (typeChildren.size != 1) return ParsedLockEntry(false, null)
        val typeChild = typeChildren[0]
        if (typeChild.localName != "write") {
            // Unsupported/extension lock type: ignore for write-scope capability.
            return ParsedLockEntry(true, null)
        }
        if (!isEmptyElement(typeChild)) return ParsedLockEntry(false, null)
        return ParsedLockEntry(true, LockEntry(scope, LockType.WRITE))
    }

    /**
     * Parses an RFC 4918 §15.8 `DAV:lockdiscovery` property (or a `DAV:prop`
     * wrapper containing exactly one `lockdiscovery`) from a bounded,
     * namespace-aware, DTD/entity-free XML tokenizer.
     *
     * Supports multiple `activelock` entries, exclusive/shared scope,
     * depth `0`/`infinity`, bounded plain-text `owner` extraction (nested
     * XML is reduced to text, never returned as markup), `Second-N`/`Infinite`
     * timeout, strict Coded-URL `locktoken` href (bare/non-URI tokens rejected)
     * and optional bounded `lockroot` href. Returns `null` for malformed,
     * truncated, oversize, over-depth, DTD/entity, duplicate/ambiguous or
     * wrong-namespace XML. Zero `activelock` elements is valid per §15.8 and
     * returns an empty [LockDiscovery].
     */
    fun parseLockDiscovery(xml: String): LockDiscovery? =
        try {
            parseLockDiscoveryDocument(xml)
        } catch (_: Exception) {
            null
        }

    /** InputStream overload of [parseLockDiscovery]; reads at most [MAX_XML_BYTES]. */
    fun parseLockDiscovery(input: InputStream): LockDiscovery? =
        try {
            val xml = readBoundedUtf8(input) ?: return null
            parseLockDiscoveryDocument(xml)
        } catch (_: Exception) {
            null
        }

    private fun parseLockDiscoveryDocument(xml: String): LockDiscovery? {
        val root = parseXmlTree(xml) ?: return null
        val property = when {
            root.isDav("lockdiscovery") -> root
            root.isDav("prop") -> {
                if (hasNonWhitespaceDirectText(root)) return null
                val nodes = root.davChildren("lockdiscovery")
                if (nodes.size != 1) return null
                nodes[0]
            }
            else -> return null
        }
        if (hasNonWhitespaceDirectText(property)) return null
        val locks = ArrayList<ActiveLock>()
        for (child in property.children) {
            if (child.namespace != DAV_NAMESPACE) continue
            if (child.localName != "activelock") continue
            if (locks.size >= MAX_ACTIVE_LOCKS) return null
            locks += parseActiveLock(child) ?: return null
        }
        return LockDiscovery(locks)
    }

    private fun parseActiveLock(node: XmlNode): ActiveLock? {
        if (hasNonWhitespaceDirectText(node)) return null
        val groups = node.children.filter { it.namespace == DAV_NAMESPACE }.groupBy { it.localName }
        for (known in ACTIVE_LOCK_FIELDS) {
            val list = groups[known] ?: continue
            if (list.size > 1) return null
        }
        val scopeNode = groups["lockscope"]?.singleOrNull() ?: return null
        val typeNode = groups["locktype"]?.singleOrNull() ?: return null
        val depthNode = groups["depth"]?.singleOrNull() ?: return null
        val scope = parseLockScopeField(scopeNode) ?: return null
        if (!parseLockTypeField(typeNode)) return null
        if (depthNode.children.isNotEmpty()) return null
        val depth = parseDepthHeader(depthNode.textValue()) ?: return null
        val owner = groups["owner"]?.singleOrNull()?.let { extractOwner(it) ?: return null }
        val timeout = groups["timeout"]?.singleOrNull()?.let { timeoutNode ->
            if (timeoutNode.children.isNotEmpty()) return null
            parseTimeout(timeoutNode.textValue()) ?: return null
        }
        val tokenNode = groups["locktoken"]?.singleOrNull() ?: return null
        if (hasNonWhitespaceDirectText(tokenNode)) return null
        val tokenDavChildren = tokenNode.children.filter { it.namespace == DAV_NAMESPACE }
        if (tokenDavChildren.size != 1 || tokenDavChildren[0].localName != "href") return null
        val tokenHref = tokenDavChildren[0]
        if (tokenHref.children.isNotEmpty()) return null
        val rawToken = tokenHref.textValue()
        val token = try {
            validateLockToken(rawToken)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val lockRoot = groups["lockroot"]?.singleOrNull()?.let { rootNode ->
            if (hasNonWhitespaceDirectText(rootNode)) return null
            val rootDavChildren = rootNode.children.filter { it.namespace == DAV_NAMESPACE }
            if (rootDavChildren.size != 1 || rootDavChildren[0].localName != "href") return null
            val href = rootDavChildren[0]
            if (href.children.isNotEmpty()) return null
            validateHref(href.textValue()) ?: return null
        }
        return ActiveLock(
            scope = scope,
            type = LockType.WRITE,
            depth = depth,
            owner = owner,
            timeout = timeout,
            token = token,
            lockRootHref = lockRoot,
        )
    }

    private fun parseLockScopeField(node: XmlNode): LockScope? {
        if (hasNonWhitespaceDirectText(node)) return null
        val children = node.children.filter { it.namespace == DAV_NAMESPACE }
        if (children.size != 1) return null
        val child = children[0]
        if (!isEmptyElement(child)) return null
        return when (child.localName) {
            "exclusive" -> LockScope.EXCLUSIVE
            "shared" -> LockScope.SHARED
            else -> null
        }
    }

    private fun parseLockTypeField(node: XmlNode): Boolean {
        if (hasNonWhitespaceDirectText(node)) return false
        val children = node.children.filter { it.namespace == DAV_NAMESPACE }
        if (children.size != 1) return false
        val child = children[0]
        return child.localName == "write" && isEmptyElement(child)
    }

    private fun extractOwner(node: XmlNode): String? {
        val raw = StringBuilder()
        val rawLimit = MAX_OWNER_CHARS * 8 + 64
        if (!collectContentText(node, raw, rawLimit)) return null
        val normalized = StringBuilder(minOf(raw.length, MAX_OWNER_CHARS + 1))
        var pendingSpace = false
        for (ch in raw) {
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                if (normalized.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    normalized.append(' ')
                    pendingSpace = false
                }
                normalized.append(ch)
            }
        }
        val text = normalized.toString().trim()
        if (text.length > MAX_OWNER_CHARS) return null
        if (text.any { it.isISOControl() }) return null
        return text
    }

    private fun collectContentText(node: XmlNode, out: StringBuilder, rawLimit: Int): Boolean {
        for (part in node.content) {
            when (part) {
                is String -> {
                    out.append(part)
                    if (out.length > rawLimit) return false
                }
                is XmlNode -> if (!collectContentText(part, out, rawLimit)) return false
            }
        }
        return true
    }

    private fun validateHref(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.length > MAX_HREF_CHARS) return null
        if (CONTROL.containsMatchIn(value)) return null
        if (value.any { it.isWhitespace() }) return null
        if ('<' in value || '>' in value) return null
        return value
    }

    /**
     * Parses an RFC 4918 §14.5 / §16 top-level `DAV:error` body and collects
     * recognized lock precondition/postcondition elements and their bounded
     * `DAV:href` children. Unknown elements, wrong namespaces and malformed,
     * truncated or oversized bodies are ignored/fail-safe (`isDavError=false`,
     * empty sets); this method never throws.
     */
    fun parseLockError(xml: String): LockErrorResult =
        try {
            parseLockErrorDocument(xml)
        } catch (_: Exception) {
            LockErrorResult.NONE
        }

    /** InputStream overload of [parseLockError]; reads at most [MAX_XML_BYTES]. */
    fun parseLockError(input: InputStream): LockErrorResult =
        try {
            val xml = readBoundedUtf8(input) ?: return LockErrorResult.NONE
            parseLockErrorDocument(xml)
        } catch (_: Exception) {
            LockErrorResult.NONE
        }

    private fun parseLockErrorDocument(xml: String): LockErrorResult {
        val root = parseXmlTree(xml) ?: return LockErrorResult.NONE
        if (!root.isDav("error")) return LockErrorResult.NONE
        if (hasNonWhitespaceDirectText(root)) return LockErrorResult.NONE
        val conditions = LinkedHashSet<LockErrorCondition>()
        val hrefs = ArrayList<String>()
        for (child in root.children) {
            if (child.namespace != DAV_NAMESPACE) continue
            val condition = LockErrorCondition.fromWireName(child.localName) ?: continue
            conditions += condition
            for (grandchild in child.children) {
                if (grandchild.namespace != DAV_NAMESPACE || grandchild.localName != "href") continue
                if (hrefs.size >= MAX_ERROR_HREFS) break
                if (grandchild.children.isNotEmpty()) continue
                val href = validateHref(grandchild.textValue()) ?: continue
                hrefs += href
            }
        }
        return LockErrorResult(true, conditions, hrefs)
    }

    /**
     * Pure capability helper: true only when `supportedlock` advertises an
     * exclusive write lock (RFC 4918 §15.10). Null/empty/malformed is
     * fail-closed false.
     */
    fun supportsExclusiveWriteLock(supportedLock: SupportedLockInfo?): Boolean =
        supportedLock?.supportsExclusiveWrite == true

    /**
     * Pure capability helper matching the DAV-07 design gate: requires
     * `UNLOCK` support, `lockdiscovery` confirmed supported (`true`) and an
     * exclusive write entry in `supportedlock`. `null`/unknown
     * [lockDiscoverySupported] and missing [supportedLock] fail closed to
     * false. Not wired to `ServerCapabilities` in this slice.
     */
    fun supportsLockCoordination(
        supportedLock: SupportedLockInfo?,
        unlockSupported: Boolean,
        lockDiscoverySupported: Boolean?,
    ): Boolean =
        unlockSupported &&
            lockDiscoverySupported == true &&
            supportsExclusiveWriteLock(supportedLock)

    private val ACTIVE_LOCK_FIELDS = setOf(
        "lockscope", "locktype", "depth", "owner", "timeout", "locktoken", "lockroot",
    )

    // ---------------------------------------------------------------------
    // Strict bounded namespace-aware XML tokenizer
    // ---------------------------------------------------------------------

    private class XmlNode(
        val namespace: String,
        val localName: String,
        val qName: String,
        val namespaceScope: Map<String, String>,
    ) {
        val children = ArrayList<XmlNode>(4)
        val content = ArrayList<Any>(4)

        fun isDav(local: String): Boolean =
            namespace == DAV_NAMESPACE && localName == local

        fun davChildren(local: String): List<XmlNode> =
            children.filter { it.isDav(local) }

        fun textValue(): String {
            val sb = StringBuilder()
            for (part in content) if (part is String) sb.append(part)
            return sb.toString().trim { isXmlWhitespace(it) }
        }

        fun appendText(text: String) {
            if (text.isEmpty()) return
            val last = content.lastOrNull()
            if (last is String) {
                content[content.size - 1] = last + text
            } else {
                content.add(text)
            }
        }

        fun addChild(child: XmlNode) {
            children += child
            content += child
        }
    }

    private fun hasNonWhitespaceDirectText(node: XmlNode): Boolean {
        for (part in node.content) {
            if (part is String && part.any { !isXmlWhitespace(it) }) return true
        }
        return false
    }

    private fun isEmptyElement(node: XmlNode): Boolean =
        node.children.isEmpty() && !hasNonWhitespaceDirectText(node)

    private fun isXmlWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

    private fun isValidXmlCodePoint(cp: Int): Boolean =
        cp == 0x9 || cp == 0xA || cp == 0xD ||
            (cp in 0x20..0xD7FF) ||
            (cp in 0xE000..0xFFFD) ||
            (cp in 0x10000..0x10FFFF)

    private fun isValidXmlChars(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val cp = Character.codePointAt(value, i)
            if (!isValidXmlCodePoint(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun isNcNameStart(ch: Char): Boolean = ch == '_' || ch.isLetter()

    private fun isNcNameChar(ch: Char): Boolean =
        ch == '_' || ch == '-' || ch == '.' || ch.isLetterOrDigit()

    private fun isNcName(value: String): Boolean {
        if (value.isEmpty()) return false
        if (!isNcNameStart(value[0])) return false
        for (i in 1 until value.length) {
            if (!isNcNameChar(value[i])) return false
        }
        return true
    }

    /** Splits a QName into (prefix?, local) or returns null when malformed. */
    private fun splitQName(qName: String): Pair<String?, String>? {
        val colon = qName.indexOf(':')
        if (colon < 0) {
            return if (isNcName(qName)) null to qName else null
        }
        if (qName.indexOf(':', colon + 1) >= 0) return null
        val prefix = qName.substring(0, colon)
        val local = qName.substring(colon + 1)
        if (!isNcName(prefix) || !isNcName(local)) return null
        return prefix to local
    }

    private fun unescapeXmlStrict(input: String): String? {
        if (input.isEmpty()) return input
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '&') {
                val semi = input.indexOf(';', i + 1)
                if (semi < 0 || semi - i > 16) return null
                val ref = input.substring(i + 1, semi)
                when (ref) {
                    "amp" -> out.append('&')
                    "lt" -> out.append('<')
                    "gt" -> out.append('>')
                    "quot" -> out.append('"')
                    "apos" -> out.append('\'')
                    else -> {
                        val codePoint: Int
                        if (ref.startsWith("#x") || ref.startsWith("#X")) {
                            val hex = ref.substring(2)
                            if (hex.isEmpty() || hex.length > 8 || !hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                                return null
                            }
                            codePoint = hex.toIntOrNull(16) ?: return null
                        } else if (ref.startsWith("#")) {
                            val dec = ref.substring(1)
                            if (dec.isEmpty() || dec.length > 8 || !dec.all { it in '0'..'9' }) return null
                            codePoint = dec.toIntOrNull() ?: return null
                        } else {
                            return null // no DTD/custom/external entities
                        }
                        if (!isValidXmlCodePoint(codePoint)) return null
                        out.appendCodePoint(codePoint)
                    }
                }
                i = semi + 1
            } else {
                val cp = Character.codePointAt(input, i)
                if (!isValidXmlCodePoint(cp)) return null
                out.appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
        return out.toString()
    }

    private class ParsedTag(
        val qName: String,
        val attributes: List<Pair<String, String>>,
        val selfClosing: Boolean,
    )

    private fun parseStartTag(tagContent: String): ParsedTag? {
        if (tagContent.isEmpty()) return null
        var content = tagContent
        var selfClosing = false
        if (content.endsWith("/")) {
            selfClosing = true
            content = content.substring(0, content.length - 1)
        }
        if (content.isEmpty() || content.endsWith("/")) return null
        var k = 0
        val n = content.length
        while (k < n && !isXmlWhitespace(content[k]) && content[k] != '=' && content[k] != '/') k++
        if (k == 0) return null
        val qName = content.substring(0, k)
        if (splitQName(qName) == null) return null
        val attributes = ArrayList<Pair<String, String>>(4)
        val rawNames = HashSet<String>(4)
        while (true) {
            val wsStart = k
            while (k < n && isXmlWhitespace(content[k])) k++
            if (k >= n) break
            if (k == wsStart) return null // attributes must be whitespace-separated
            val nameStart = k
            while (k < n && !isXmlWhitespace(content[k]) && content[k] != '=' && content[k] != '/') k++
            if (k == nameStart) return null
            val attrName = content.substring(nameStart, k)
            if (splitQName(attrName) == null) return null
            if (!rawNames.add(attrName)) return null
            while (k < n && isXmlWhitespace(content[k])) k++
            if (k >= n || content[k] != '=') return null
            k++
            while (k < n && isXmlWhitespace(content[k])) k++
            if (k >= n || (content[k] != '"' && content[k] != '\'')) return null
            val quote = content[k]
            val valueStart = k + 1
            val valueEnd = content.indexOf(quote, valueStart)
            if (valueEnd < 0) return null
            val rawValue = content.substring(valueStart, valueEnd)
            if ('<' in rawValue) return null
            val value = unescapeXmlStrict(rawValue) ?: return null
            attributes += attrName to value
            if (attributes.size > MAX_XML_ATTRIBUTES) return null
            k = valueEnd + 1
            if (k < n && !isXmlWhitespace(content[k]) && content[k] != '/') return null
        }
        return ParsedTag(qName, attributes, selfClosing)
    }

    private fun parseXmlTree(xml: String): XmlNode? {
        if (xml.length > MAX_XML_CHARS) return null
        val withoutBom = if (xml.startsWith("\uFEFF")) xml.substring(1) else xml
        if (withoutBom.isEmpty()) return null
        if (withoutBom.toByteArray(Charsets.UTF_8).size > MAX_XML_BYTES) return null
        var i = 0
        val n = withoutBom.length
        val stack = ArrayDeque<XmlNode>()
        var root: XmlNode? = null
        var nodeCount = 0
        val baseScope = mapOf("xml" to "http://www.w3.org/XML/1998/namespace")

        fun appendTextToCurrent(text: String) {
            if (text.isEmpty()) return
            stack.lastOrNull()?.appendText(text)
        }

        while (i < n) {
            val lt = withoutBom.indexOf('<', i)
            if (lt < 0) {
                val tail = withoutBom.substring(i)
                if (!isValidXmlChars(tail)) return null
                if (stack.isEmpty()) {
                    if (tail.any { !isXmlWhitespace(it) }) return null
                } else {
                    val unescaped = unescapeXmlStrict(tail) ?: return null
                    appendTextToCurrent(unescaped)
                }
                break
            }
            if (lt > i) {
                val text = withoutBom.substring(i, lt)
                if (!isValidXmlChars(text)) return null
                if ("]]>" in text) return null
                if (stack.isEmpty()) {
                    if (text.any { !isXmlWhitespace(it) }) return null
                } else {
                    val unescaped = unescapeXmlStrict(text) ?: return null
                    appendTextToCurrent(unescaped)
                }
            }
            i = lt
            when {
                withoutBom.startsWith("<!--", i) -> {
                    val end = withoutBom.indexOf("-->", i + 4)
                    if (end < 0) return null
                    val body = withoutBom.substring(i + 4, end)
                    if ("--" in body || !isValidXmlChars(body)) return null
                    i = end + 3
                }
                withoutBom.startsWith("<![CDATA[", i) -> {
                    if (stack.isEmpty()) return null
                    val end = withoutBom.indexOf("]]>", i + 9)
                    if (end < 0) return null
                    val body = withoutBom.substring(i + 9, end)
                    if (!isValidXmlChars(body)) return null
                    appendTextToCurrent(body)
                    i = end + 3
                }
                withoutBom.startsWith("<?", i) -> {
                    val end = withoutBom.indexOf("?>", i + 2)
                    if (end < 0) return null
                    val body = withoutBom.substring(i + 2, end)
                    if (!isValidXmlChars(body)) return null
                    i = end + 2
                }
                withoutBom.startsWith("<!", i) -> {
                    // Reject DOCTYPE/ENTITY/ELEMENT/ATTLIST and any other
                    // declaration: no DTD processing, no entity expansion.
                    return null
                }
                withoutBom.startsWith("</", i) -> {
                    val end = withoutBom.indexOf('>', i + 2)
                    if (end < 0) return null
                    val rawName = withoutBom.substring(i + 2, end)
                    val name = rawName.trim { isXmlWhitespace(it) }
                    if (name.isEmpty() || splitQName(name) == null) return null
                    if ('<' in rawName) return null
                    val top = stack.removeLastOrNull() ?: return null
                    if (top.qName != name) return null
                    i = end + 1
                }
                else -> {
                    // Opening tag: find '>' respecting quoted attribute values;
                    // reject raw '<' inside the tag/attributes.
                    var j = i + 1
                    var quote = 0.toChar()
                    while (j < n) {
                        val ch = withoutBom[j]
                        if (quote != 0.toChar()) {
                            if (ch == '<') return null
                            if (ch == quote) quote = 0.toChar()
                        } else if (ch == '"' || ch == '\'') {
                            quote = ch
                        } else if (ch == '<') {
                            return null
                        } else if (ch == '>') {
                            break
                        }
                        j++
                    }
                    if (j >= n) return null
                    val tagContent = withoutBom.substring(i + 1, j)
                    val parsed = parseStartTag(tagContent) ?: return null
                    val nameParts = splitQName(parsed.qName) ?: return null
                    val elementPrefix = nameParts.first
                    val elementLocal = nameParts.second
                    if (elementPrefix == "xmlns") return null

                    val scope = HashMap<String, String>(stack.lastOrNull()?.namespaceScope ?: baseScope)
                    val expandedAttrs = HashSet<String>(4)
                    for ((attrName, attrValue) in parsed.attributes) {
                        if (attrName == "xmlns") {
                            if (attrValue.contains(' ') || attrValue.any { it.isISOControl() }) return null
                            if (attrValue == "http://www.w3.org/XML/1998/namespace" ||
                                attrValue == "http://www.w3.org/2000/xmlns/"
                            ) {
                                return null
                            }
                            if (attrValue.isEmpty()) scope.remove("") else scope[""] = attrValue
                            continue
                        }
                        if (attrName.startsWith("xmlns:")) {
                            val prefix = attrName.substring("xmlns:".length)
                            if (!isNcName(prefix) || prefix == "xmlns") return null
                            if (attrValue.isEmpty() || attrValue.contains(' ') || attrValue.any { it.isISOControl() }) {
                                return null
                            }
                            if (prefix == "xml") {
                                if (attrValue != "http://www.w3.org/XML/1998/namespace") return null
                            } else if (attrValue == "http://www.w3.org/XML/1998/namespace" ||
                                attrValue == "http://www.w3.org/2000/xmlns/"
                            ) {
                                return null
                            }
                            scope[prefix] = attrValue
                            continue
                        }
                        val parts = splitQName(attrName) ?: return null
                        val attrPrefix = parts.first
                        val attrLocal = parts.second
                        val attrNs = when {
                            attrPrefix == null -> ""
                            attrPrefix == "xml" -> "http://www.w3.org/XML/1998/namespace"
                            attrPrefix == "xmlns" -> return null
                            else -> scope[attrPrefix] ?: return null
                        }
                        if (!expandedAttrs.add("$attrNs\u0000$attrLocal")) return null
                    }

                    val namespace = when {
                        elementPrefix == null -> scope[""] ?: ""
                        elementPrefix == "xml" -> "http://www.w3.org/XML/1998/namespace"
                        else -> scope[elementPrefix] ?: return null
                    }
                    if (stack.size >= MAX_XML_DEPTH) return null
                    nodeCount++
                    if (nodeCount > MAX_XML_NODES) return null
                    val parent = stack.lastOrNull()
                    val node = XmlNode(namespace, elementLocal, parsed.qName, scope)
                    if (parent != null) {
                        parent.addChild(node)
                    } else {
                        if (root != null) return null
                        root = node
                    }
                    if (!parsed.selfClosing) stack.addLast(node)
                    i = j + 1
                }
            }
        }
        if (stack.isNotEmpty()) return null
        return root
    }

    private fun readBoundedUtf8(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) {
                    val b = input.read()
                    if (b < 0) break
                    total++
                    if (total > MAX_XML_BYTES) return null
                    out.write(b)
                    continue
                }
                total += read
                if (total > MAX_XML_BYTES) return null
                out.write(buffer, 0, read)
            }
        } catch (_: Exception) {
            return null
        }
        val bytes = out.toByteArray()
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
