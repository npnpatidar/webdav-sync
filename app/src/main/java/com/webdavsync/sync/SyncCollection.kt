package com.webdavsync.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale

/**
 * RFC 6578 §3.3 / §6.3 `DAV:sync-level` value: `1` reports immediate internal
 * members only; `infinite` reports all descendant member URLs when child
 * collections support the report.
 */
enum class SyncLevel(val value: String) {
    ONE("1"),
    INFINITE("infinite");

    companion object {
        /** Recursive rules need `infinite`; non-recursive rules use `1` (RFC 6578 §3.3 / §3.5.1). */
        fun forRecursive(recursive: Boolean): SyncLevel = if (recursive) INFINITE else ONE

        fun fromValue(raw: String): SyncLevel? = entries.firstOrNull { it.value == raw }
    }
}

/**
 * Parser safety bounds. Custom values can only tighten [SyncCollection]'s
 * hard limits; the public defaults match `PropfindParser` (`MAX_DEPTH=64`,
 * `MAX_NODES=250_000`) and the existing 8 MiB WebDAV response-body cap.
 */
data class SyncCollectionLimits(
    val maxXmlBytes: Int = SyncCollection.MAX_XML_BYTES,
    val maxDepth: Int = SyncCollection.MAX_DEPTH,
    val maxNodes: Int = SyncCollection.MAX_NODES,
    val maxResponses: Int = SyncCollection.MAX_RESPONSES,
    val maxHrefChars: Int = SyncCollection.MAX_HREF_CHARS,
    val maxPropertyTextChars: Int = SyncCollection.MAX_PROPERTY_TEXT_CHARS,
) {
    internal fun clamped(): SyncCollectionLimits = SyncCollectionLimits(
        maxXmlBytes = maxXmlBytes.coerceIn(1, SyncCollection.MAX_XML_BYTES),
        maxDepth = maxDepth.coerceIn(1, SyncCollection.MAX_DEPTH),
        maxNodes = maxNodes.coerceIn(1, SyncCollection.MAX_NODES),
        maxResponses = maxResponses.coerceIn(1, SyncCollection.MAX_RESPONSES),
        maxHrefChars = maxHrefChars.coerceIn(1, SyncCollection.MAX_HREF_CHARS),
        maxPropertyTextChars = maxPropertyTextChars.coerceIn(1, SyncCollection.MAX_PROPERTY_TEXT_CHARS),
    )
}

/**
 * One changed (added, remapped or modified) member from a `REPORT
 * sync-collection` 207 multistatus response (RFC 6578 §3.2 / §3.5.1).
 *
 * [href] is the decoded server path exactly as returned by the server (with
 * its trailing slash, if any); [relativePath] is the safe, decoded path
 * relative to the synchronised collection root, without a leading/trailing
 * slash. Both are bounded and validated to be strict descendants of that
 * root before this entry is produced. The engine MUST still apply
 * `SafetyPaths` / rule-root descendant checks before touching remote or local
 * files. [size] is `-1` when the server omitted, returned a non-numeric or
 * negative `<getcontentlength>` (unknown, never negative), matching
 * [PropfindEntry].
 *
 * [propsUnavailable] is true when a changed member response contained only
 * non-2xx (for example 404) propstats (RFC 6578 §3.13 / RFC 4918 §9.1.2).
 * The entry is still reported as changed with unknown properties (`size=-1`,
 * no etag/date/checksum, `isCollection=false`) rather than failing the whole
 * delta; callers that need exact listing properties should treat this entry
 * conservatively (re-stat/fallback) before using it as a baseline.
 */
data class SyncCollectionEntry(
    /** Decoded absolute server path as returned (e.g. `/dav/root/a b.txt`). */
    val href: String,
    /** Safe decoded path relative to the collection root (e.g. `a b.txt` or `sub/c`). */
    val relativePath: String,
    val size: Long,
    val lastModifiedEpochMs: Long? = null,
    val lastModifiedRaw: String? = null,
    val isCollection: Boolean = false,
    val etag: String? = null,
    val checksum: ServerChecksum? = null,
    val checksumMalformed: Boolean = false,
    /** True when all propstats were non-2xx and listing properties are unknown. */
    val propsUnavailable: Boolean = false,
) {
    val isDirectory: Boolean get() = isCollection
    val fileName: String get() = relativePath.trimEnd('/').substringAfterLast('/')
}

/**
 * One removed member reported as `<response><href>…</href><status>404 Not
 * Found</status></response>` with no `propstat` (RFC 6578 §3.2 / §3.5.2).
 * This is only a deletion marker for the engine's snapshot/listing merge; the
 * parser never synthesises remote deletes or expands collection removals.
 */
data class SyncCollectionRemoved(
    val href: String,
    val relativePath: String,
)

/**
 * A child collection reported with 403 plus `DAV:error` containing
 * `DAV:supported-report` or `DAV:sync-traversal-supported` during an
 * `infinite` report (RFC 6578 §3.3). Callers must fall back to a full
 * listing for the run rather than treating the child as removed.
 */
data class SyncCollectionTraversalFailure(
    val href: String,
    val relativePath: String,
    val status: Int = 403,
    val errorElements: Set<String>,
)

enum class SyncCollectionErrorCode {
    INVALID_REQUEST_PATH,
    INVALID_EXPECTED_ORIGIN,
    EMPTY_INPUT,
    INPUT_TOO_LARGE,
    INPUT_READ_ERROR,
    INVALID_ENCODING,
    MALFORMED_XML,
    UNSUPPORTED_DECLARATION,
    UNSUPPORTED_ENTITY,
    DEPTH_EXCEEDED,
    NODE_LIMIT_EXCEEDED,
    TEXT_TOO_LARGE,
    WRONG_ROOT,
    TOO_MANY_RESPONSES,
    MISSING_SYNC_TOKEN,
    DUPLICATE_SYNC_TOKEN,
    INVALID_SYNC_TOKEN,
    MISSING_HREF,
    MULTIPLE_HREFS,
    INVALID_HREF,
    OUT_OF_ROOT_HREF,
    DUPLICATE_HREF,
    INVALID_SELF_ENTRY,
    MALFORMED_STATUS,
    MALFORMED_PROPSTAT,
    UNSUPPORTED_PROPSTAT_STATUS,
    NO_SUCCESSFUL_PROPSTAT,
    MALFORMED_PROPERTY,
    MISSING_RESOURCETYPE,
    AMBIGUOUS_RESPONSE,
    UNSUPPORTED_RESPONSE_STATUS,
    WRONG_NAMESPACE,
    CONTRADICTORY_HREF,
    INITIAL_SYNC_REMOVED_ENTRY,
    MISSING_RESPONSE,
    UNEXPECTED_RESPONSE_COUNT,
    MISSING_SYNC_TOKEN_PROPERTY,
}

/**
 * Structured protocol error; messages are bounded static text and never echo
 * raw tokens or raw hrefs. [href] is retained for API compatibility but is
 * currently always null on parser errors (callers/logs must not assume server
 * path text is safe); [status] is a validated numeric HTTP status when known.
 */
data class SyncCollectionError(
    val code: SyncCollectionErrorCode,
    val message: String,
    val href: String? = null,
    val status: Int? = null,
)

/**
 * Parsed outcome of a 207 `DAV:multistatus` response to a
 * `REPORT sync-collection` request (RFC 6578 §3.2 / §3.6 / §6.4).
 *
 * Result contract:
 * - On `ok == true`, [syncToken] (and [nextSyncToken]) is a validated token
 *   and [changed]/[removed] are the complete parsed page. For a truncated
 *   page ([truncated] true, [complete] false) [nextSyncToken] is the
 *   partial-set token to request the next page (RFC 6578 §3.6 / §3.10); it
 *   MUST NOT be committed as a final rule token until a page with
 *   `ok && complete` is obtained. On a complete page ([complete] true)
 *   [nextSyncToken] is safe to commit after records/snapshot are persisted.
 * - On `requiresFallback` (`!ok`, whether due to [error] or
 *   [unsupportedTraversal]) all delta fields are cleared: [changed] and
 *   [removed] are empty, [syncToken] and [nextSyncToken] are null,
 *   [syncTokenPresent] is false and [truncated] is false. Callers MUST
 *   discard any in-memory incremental merge and perform a full PROPFIND.
 * - A token-only 207 (no `<response>` children) is valid both for an empty
 *   collection on an initial report and for a no-change incremental report;
 *   it does not by itself prove that an initial baseline captured all members
 *   if the server is buggy, so periodic full reconciliation is mandatory.
 *
 * Callers (S2/S5) MUST gate all state changes on `ok`, `complete` and
 * `nextSyncToken`; never replace the snapshot with `changed` alone; never
 * treat an ambiguous/initial REPORT as an authoritative full baseline without
 * a full listing reconciliation.
 */
data class SyncCollectionResponse(
    /** Validated multistatus-level token; null when absent/invalid or a hard error/fallback occurred. */
    val syncToken: String? = null,
    /** True only when exactly one valid multistatus-level `<sync-token>` was accepted in an ok response. */
    val syncTokenPresent: Boolean = false,
    /** Changed/added/moved-in members. Empty unless [ok] is true. */
    val changed: List<SyncCollectionEntry> = emptyList(),
    /** Removed member paths only; never synthesised or expanded here. Empty unless [ok] is true. */
    val removed: List<SyncCollectionRemoved> = emptyList(),
    /** Child collections that cannot be traversed under `sync-level: infinite` (RFC 6578 §3.3). */
    val unsupportedTraversal: List<SyncCollectionTraversalFailure> = emptyList(),
    /** A 207 contains a 507 response for the request-URI (RFC 6578 §3.6 / §3.10). True only when [ok]. */
    val truncated: Boolean = false,
    /** Non-null only for a hard protocol/security failure (fail closed). */
    val error: SyncCollectionError? = null,
) {
    /** No hard error and no unsupported-traversal fallback condition. */
    val ok: Boolean get() = error == null && unsupportedTraversal.isEmpty()

    /** Caller must fall back to full PROPFIND/listing for the run. */
    val requiresFallback: Boolean get() = error != null || unsupportedTraversal.isNotEmpty()

    /** Complete delta with no error, no unsupported traversal and no truncation. */
    val complete: Boolean get() = ok && !truncated

    /**
     * Token to commit (only when `ok && complete`) or to use for the next
     * truncation page (when `ok && truncated`). Null on any error or
     * unsupported-traversal fallback. A truncated page token is a valid
     * partial-set token for paging, never a final commit token by itself.
     */
    val nextSyncToken: String? get() = if (ok) syncToken else null
}

enum class SyncCollectionHttpErrorKind {
    /** 403 with `DAV:error/DAV:valid-sync-token` (RFC 6578 §3.2). */
    VALID_SYNC_TOKEN,

    /** 507 with `DAV:error/DAV:number-of-matches-within-limits` (RFC 6578 §3.7 / §3.12). */
    NUMBER_OF_MATCHES_WITHIN_LIMITS,

    /** Generic or non-DAV error body; must not be masked as a DAV fallback. */
    OTHER,
}

/** Structured result of parsing an HTTP 403/507 `DAV:error` response body. */
data class SyncCollectionErrorBody(
    val httpStatus: Int,
    val kind: SyncCollectionHttpErrorKind = SyncCollectionHttpErrorKind.OTHER,
    val validSyncToken: Boolean = false,
    val numberOfMatchesWithinLimits: Boolean = false,
    /** Recognized DAV precondition/error element local names (bounded). */
    val elements: Set<String> = emptySet(),
    /** True when the body is empty, malformed XML or not a DAV `<error>` document. */
    val malformed: Boolean = false,
    val error: SyncCollectionError? = null,
)

/**
 * Result of strictly parsing a Depth-0 PROPFIND response for the
 * `DAV:sync-token` property (DAV-02 S5 token-first baseline seeding).
 * Exactly one of [token]/[error] is set; [ok] is true only for a validated
 * bounded absolute-URI token. Errors are bounded static metadata and never
 * echo raw tokens/paths.
 */
data class SyncTokenPropfindResult(
    val token: String? = null,
    val error: SyncCollectionError? = null,
) {
    val ok: Boolean get() = token != null && error == null

    /** Redacted: never includes the raw token or server paths. */
    override fun toString(): String =
        "SyncTokenPropfindResult(ok=$ok, tokenPresent=${token != null}, " +
            "errorCode=${error?.code?.name ?: "null"})"
}

/**
 * Pure RFC 6578 `REPORT sync-collection` / `DAV:sync-token` protocol layer
 * (DAV-02 Slice 1): request XML builder, strict bounded 207 multistatus
 * parser, opaque URI token validation and HTTP 403/507 error-body helpers.
 *
 * No networking, Android APIs, persistence or engine wiring live here.
 *
 * Security/safety invariants:
 * - Request bodies contain exactly one `DAV:sync-token`, one `DAV:sync-level`
 *   and one `DAV:prop` in RFC 6578 §6.1 order, with an optional bounded
 *   `DAV:limit/DAV:nresults` before `DAV:prop` (RFC 6578 §3.7 / §3.11).
 * - The response parser is linear-time, rejects DTDs/entity declarations and
 *   unknown entities, resolves namespaces strictly to `DAV:`, and enforces
 *   byte/depth/node/response/text/href caps before trusting any input.
 * - Every member href must be a strict safe descendant of the decoded
 *   collection path after strict percent-decoding (single decode only);
 *   absolute hrefs must match the supplied request origin. Traversal/dot
 *   segments, encoded separators/query/fragment delimiters, controls, NUL,
 *   reverse solidus, query/fragment components and oversize hrefs are
 *   rejected. Raw query/fragment components are rejected fail-closed even
 *   though RFC 4918 §8.3 Simple-ref permits a query, because a delta member
 *   is identified by its DAV path; callers must fall back on any ambiguity.
 *   Callers must nevertheless apply `SafetyPaths` and rule-root descendant
 *   checks to the resulting relative paths.
 * - Responses are fail-closed on namespace/structure ambiguity: non-DAV
 *   `<response>`/`<sync-token>`/`<responsedescription>` elements are rejected,
 *   multiple `<D:href>` per `<response>` is rejected despite RFC 4918 §14.24
 *   permitting a multi-href response grammar (a sync delta member must map to
 *   one URL), malformed comments/PIs/misplaced XML declarations/`]]>` in
 *   text/duplicate attributes are rejected (only one leading XML declaration
 *   is allowed and all other processing instructions are rejected), and
 *   padded token/href text is rejected rather than silently trimmed.
 * - Delta hierarchy validation rejects exact duplicates and contradictory
 *   ancestor/descendant trees: any pair involving a removed entry (e.g. a
 *   removed collection plus changed/removed descendants, or a removed child
 *   plus changed parent) is rejected; a changed non-collection (file) with
 *   any descendant entry is rejected; changed collections with changed
 *   descendants are allowed (a collection ETag may change with descendants
 *   per RFC 6578 §3.5.1). Removed directories are never expanded here (S2).
 * - Sync tokens are opaque, validated as bounded absolute URIs without
 *   fragments (stricter than RFC 6578 §4 "any valid URI": fragment/`#` is
 *   rejected fail-closed for consistency with RFC 4918 absolute-URI/If
 *   state-token use), never normalised/logged/echoed in errors, and compared
 *   exactly via [syncTokensEqual], which validates both inputs first.
 * - A removed-member 404 response is reported only; no remote DELETE is ever
 *   synthesised. Collection removals are not expanded here.
 * - `parse(..., initialSync = true)` models RFC 6578 §3.4 empty-token initial
 *   REPORT: removed (404) entries are rejected. Incremental reports
 *   (`initialSync = false`, default) allow 404 removals. The parser cannot
 *   prove completeness against server bugs; S2/S5 must reconstruct the full
 *   snapshot, gate commits on `ok && complete && nextSyncToken`, never
 *   replace the snapshot with `changed` alone, never treat an ambiguous
 *   initial REPORT as an authoritative baseline, and run periodic full
 *   PROPFIND reconciliation.
 */
object SyncCollection {
    const val NAMESPACE = "DAV:"
    const val REPORT_METHOD = "REPORT"

    const val SYNC_TOKEN_PROPFIND_BODY: String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:sync-token/></D:prop></D:propfind>"

    /** RFC 6578 §3.2: only Depth 0 is defined; send it explicitly. */
    const val REPORT_DEPTH = "0"
    const val CONTENT_TYPE = "application/xml; charset=utf-8"

    /** Matches WebDavClient.MAX_BODY_BYTES. */
    const val MAX_XML_BYTES = 8 * 1024 * 1024

    /** Matches PropfindParser limits. */
    const val MAX_DEPTH = 64
    const val MAX_NODES = 250_000

    /** Matches SyncEngine.MAX_REMOTE_FILES; cap response entries safely. */
    const val MAX_RESPONSES = 100_000
    const val MAX_HREF_CHARS = 4096
    const val MAX_SYNC_TOKEN_CHARS = 2048
    const val MAX_PROPERTY_TEXT_CHARS = 8192
    const val MAX_STATUS_CHARS = 512
    const val MAX_LIMIT_RESULTS = 100_000

    private const val MAX_ATTRIBUTE_VALUE_CHARS = 4096
    private const val MAX_QNAME_CHARS = 128

    private const val DAV_NS = NAMESPACE
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"

    /** Same absolute-URI shape as DavConditional.ABSOLUTE_URI; fragments are rejected. */
    private val SYNC_TOKEN_URI = Regex(
        "^[A-Za-z][A-Za-z0-9+.-]*:[A-Za-z0-9._~:/?\\[\\]@!\$&'()*+,;=%-]+$",
    )

    private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val STATUS_LINE = Regex(
        """^HTTP/\d(?:\.\d)?[ \t]+(\d{3})(?:[ \t]+([^\r\n]*))?$""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAVERSAL_ERRORS = setOf("supported-report", "sync-traversal-supported")
    private val KNOWN_ERROR_ELEMENTS = setOf(
        "valid-sync-token",
        "number-of-matches-within-limits",
        "supported-report",
        "sync-traversal-supported",
    )

    /** Recursive rules use `infinite`, non-recursive rules use `1` (RFC 6578 §3.3 / §3.5.1). */
    fun syncLevelFor(recursive: Boolean): SyncLevel = SyncLevel.forRecursive(recursive)

    // ---------------------------------------------------------------------
    // Request builder
    // ---------------------------------------------------------------------

    /**
     * Builds the `REPORT` body for `DAV:sync-collection` (RFC 6578 §3.1-3.3,
     * §3.7, §6.1-6.3). [syncToken] null or empty produces the initial empty
     * `<D:sync-token/>`; a non-empty token must pass [validateSyncToken] and is
     * XML-escaped. [syncLevel] is always emitted explicitly. [limit], when
     * non-null, must be in `1..MAX_LIMIT_RESULTS` and emits
     * `<D:limit><D:nresults>…</D:nresults></D:limit>`; default omits `DAV:limit`.
     *
     * The property set matches the existing PROPFIND listing property names
     * (`resourcetype`, `getcontentlength`, `getlastmodified`, `getetag`,
     * `getcontentmd5`, `checksum`). Do not add `sync-token` as a child
     * property here: it is the `DAV:sync-collection` child element and the
     * `DAV:multistatus` element (RFC 6578 §4 / §6.2 / §6.4).
     */
    fun buildReportBody(
        syncToken: String?,
        syncLevel: SyncLevel,
        limit: Int? = null,
    ): String {
        if (limit != null) {
            require(limit in 1..MAX_LIMIT_RESULTS) {
                "limit must be in 1..$MAX_LIMIT_RESULTS"
            }
        }
        val tokenElement = when {
            syncToken == null || syncToken.isEmpty() -> "<D:sync-token/>"
            else -> {
                validateSyncToken(syncToken)
                "<D:sync-token>${escapeXml(syncToken)}</D:sync-token>"
            }
        }
        val limitElement = if (limit == null) {
            ""
        } else {
            "<D:limit><D:nresults>$limit</D:nresults></D:limit>"
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:sync-collection xmlns:D=\"DAV:\">" +
            tokenElement +
            "<D:sync-level>${syncLevel.value}</D:sync-level>" +
            limitElement +
            "<D:prop>" +
            "<D:resourcetype/>" +
            "<D:getcontentlength/>" +
            "<D:getlastmodified/>" +
            "<D:getetag/>" +
            "<D:getcontentmd5/>" +
            "<D:checksum/>" +
            "</D:prop>" +
            "</D:sync-collection>"
    }

    // ---------------------------------------------------------------------
    // Sync-token validation/compare (RFC 6578 §3.2 / §4)
    // ---------------------------------------------------------------------

    /**
     * Validates an opaque sync token as a bounded absolute URI (RFC 6578
     * §3.2: token MUST be valid URI; §4: any valid URI). Rejects empty,
     * over [MAX_SYNC_TOKEN_CHARS], control/NUL/whitespace, fragments (`#`),
     * angle brackets, non-absolute/invalid URI syntax and malformed percent
     * escapes. Rejecting fragments/`#` is intentionally stricter than RFC
     * 6578 §4 ("any valid URI") because RFC 4918 Coded-URL/absolute-URI use in
     * `If` disallows fragments; callers fall back fail-closed on rejection.
     * The value is returned unchanged and never normalised.
     */
    fun validateSyncToken(token: String): String {
        require(token.isNotEmpty()) { "Sync token cannot be empty" }
        require(token.length <= MAX_SYNC_TOKEN_CHARS) {
            "Sync token is too long (max $MAX_SYNC_TOKEN_CHARS chars)"
        }
        require(token.none { it == '\u0000' || it.isISOControl() || it.isWhitespace() }) {
            "Sync token contains control characters or whitespace"
        }
        require('<' !in token && '>' !in token) { "Sync token contains angle brackets" }
        require('#' !in token) { "Sync token must not contain a fragment (#)" }
        require(SYNC_TOKEN_URI.matches(token)) { "Sync token must be an absolute URI" }
        require(hasValidPercentEscapes(token)) { "Sync token contains malformed percent-encoding" }
        return token
    }

    fun isValidSyncToken(token: String): Boolean = runCatching { validateSyncToken(token) }.isSuccess

    /**
     * Exact, opaque token equality with constant-time byte comparison
     * (MessageDigest.isEqual). Both non-null inputs are validated first; any
     * invalid token (including equal invalid strings or unpaired-surrogate
     * inputs that UTF-8 replacement could otherwise collide) returns false.
     * Valid tokens are ASCII, so no UTF-8 replacement can occur. No trimming/
     * normalisation is performed. Constant-time is approximate: Java's
     * `MessageDigest.isEqual` may expose token length/validity timing and this
     * is not intended as a general-purpose secret comparison primitive.
     */
    fun syncTokensEqual(a: String?, b: String?): Boolean {
        if (a == null || b == null) return a == b
        if (!isValidSyncToken(a) || !isValidSyncToken(b)) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    private fun hasValidPercentEscapes(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            if (value[i] == '%') {
                if (i + 2 >= value.length) return false
                if (hexDigit(value[i + 1]) < 0 || hexDigit(value[i + 2]) < 0) return false
                i += 3
            } else {
                i++
            }
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Response parser (RFC 6578 §3.2-3.6, §3.10, §3.13, §6.4)
    // ---------------------------------------------------------------------

    private class ParseContext(
        val limits: SyncCollectionLimits,
        val requestPath: String,
        val origin: ExpectedOrigin?,
        val initialSync: Boolean,
    )

    private data class ExpectedOrigin(val scheme: String, val host: String, val port: Int)

    private data class ResolvedHref(
        val decodedPath: String,
        val canonicalPath: String,
        /** Null only for the request collection itself. */
        val relativePath: String?,
    )

    private data class ParsedProps(
        val size: Long,
        val lastModifiedEpochMs: Long?,
        val lastModifiedRaw: String?,
        val isCollection: Boolean,
        val etag: String?,
        val checksum: ServerChecksum?,
        val checksumMalformed: Boolean,
        val propsUnavailable: Boolean = false,
    )

    /**
     * Strictly parses a 207 `DAV:multistatus` body from a `REPORT
     * sync-collection` response.
     *
     * [requestPath] is the decoded absolute server path of the synchronised
     * collection (as produced by `WebDavClient.decodedServerPath`, e.g.
     * `/remote.php/dav/files/me/root`). [expectedOrigin] (e.g.
     * `https://cloud.example.com`) is required to accept same-origin absolute
     * hrefs such as the RFC 6578 §3.8 examples; if null, absolute hrefs are
     * rejected fail-closed. Hrefs outside the collection root, traversal or
     * encoded separators, duplicate or contradictory ancestor/descendant
     * member URLs, malformed propstats/statuses, missing/duplicate/invalid
     * sync-tokens, non-DAV structural elements and XML safety/limit
     * violations all return a fail-closed [SyncCollectionResponse.error]. No
     * exception is thrown for hostile/malformed input.
     *
     * [initialSync] selects RFC 6578 §3.4 semantics: when true (empty token
     * initial REPORT) any removed (404) member is rejected with
     * [SyncCollectionErrorCode.INITIAL_SYNC_REMOVED_ENTRY]; when false
     * (incremental REPORT, default for backward compatibility) 404 removals
     * are accepted. A token-only 207 (no member responses) is accepted in
     * both contexts: it is valid for an empty collection initially and for a
     * no-change incremental report. Because the parser cannot verify that a
     * server actually returned all members on an initial report, callers must
     * not treat it as a complete baseline without S2/S5 contract checks and
     * periodic full PROPFIND reconciliation.
     */
    fun parse(
        xml: String,
        requestPath: String,
        expectedOrigin: String? = null,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
        initialSync: Boolean = false,
    ): SyncCollectionResponse {
        val eff = limits.clamped()
        return try {
            val ctx = buildContext(requestPath, expectedOrigin, eff, initialSync)
            if (xml.isEmpty()) {
                fail(SyncCollectionErrorCode.EMPTY_INPUT, "empty multistatus body")
            }
            if (utf8LengthExceeds(xml, eff.maxXmlBytes)) {
                fail(SyncCollectionErrorCode.INPUT_TOO_LARGE, "response body exceeds size limit")
            }
            val cleaned = if (xml.startsWith("\uFEFF")) xml.substring(1) else xml
            if (cleaned.isBlank()) {
                fail(SyncCollectionErrorCode.EMPTY_INPUT, "empty multistatus body")
            }
            val root = parseXmlDocument(cleaned, eff)
            parseMultiStatus(root, ctx)
        } catch (e: XmlParseException) {
            SyncCollectionResponse(error = e.error)
        } catch (_: RuntimeException) {
            SyncCollectionResponse(
                error = SyncCollectionError(
                    SyncCollectionErrorCode.MALFORMED_XML,
                    "malformed or unsupported XML",
                ),
            )
        }
    }

    /**
     * Byte-stream overload of [parse]; reads at most `maxXmlBytes + 1` bytes
     * from [input] under a strict UTF-8 decoder (does not close [input]).
     * A stream returning zero bytes for a non-empty read fails closed as
     * [SyncCollectionErrorCode.INPUT_READ_ERROR] rather than spinning.
     */
    fun parse(
        input: InputStream,
        requestPath: String,
        expectedOrigin: String? = null,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
        initialSync: Boolean = false,
    ): SyncCollectionResponse {
        val eff = limits.clamped()
        try {
            buildContext(requestPath, expectedOrigin, eff, initialSync)
        } catch (e: XmlParseException) {
            return SyncCollectionResponse(error = e.error)
        }
        val bytes = try {
            readBounded(input, eff.maxXmlBytes)
        } catch (_: IOException) {
            return SyncCollectionResponse(
                error = SyncCollectionError(
                    SyncCollectionErrorCode.INPUT_READ_ERROR,
                    "failed to read response body",
                ),
            )
        } ?: return SyncCollectionResponse(
            error = SyncCollectionError(
                SyncCollectionErrorCode.INPUT_TOO_LARGE,
                "response body exceeds size limit",
            ),
        )
        val text = decodeUtf8Strict(bytes) ?: return SyncCollectionResponse(
            error = SyncCollectionError(
                SyncCollectionErrorCode.INVALID_ENCODING,
                "response body is not valid UTF-8",
            ),
        )
        return parse(text, requestPath, expectedOrigin, eff, initialSync)
    }

    /**
     * Strictly parses a 207 Depth-0 PROPFIND `DAV:multistatus` response for
     * the `DAV:sync-token` property on the target collection (RFC 6578 §3.1
     * / §4). Fails closed for malformed/hostile/oversize XML, wrong root,
     * non-DAV structural elements, a missing/malformed/duplicate href, a
     * response for a different resource, ambiguity or a missing/invalid/
     * duplicate token property. A 404 propstat for `sync-token` (server has
     * no token) yields [SyncCollectionErrorCode.MISSING_SYNC_TOKEN_PROPERTY].
     * Never throws for untrusted input; token validation reuses
     * [isValidSyncToken].
     */
    fun parseSyncTokenPropfind(
        xml: String,
        requestPath: String,
        expectedOrigin: String? = null,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncTokenPropfindResult {
        val eff = limits.clamped()
        return try {
            val ctx = buildContext(requestPath, expectedOrigin, eff, initialSync = false)
            if (xml.isEmpty()) fail(SyncCollectionErrorCode.EMPTY_INPUT, "empty sync-token response")
            if (utf8LengthExceeds(xml, eff.maxXmlBytes)) {
                fail(SyncCollectionErrorCode.INPUT_TOO_LARGE, "response body exceeds size limit")
            }
            val cleaned = if (xml.startsWith("\uFEFF")) xml.substring(1) else xml
            if (cleaned.isBlank()) {
                fail(SyncCollectionErrorCode.EMPTY_INPUT, "empty sync-token response")
            }
            val root = parseXmlDocument(cleaned, eff)
            if (root.namespace != DAV_NS || root.localName != "multistatus") {
                fail(SyncCollectionErrorCode.WRONG_ROOT, "response root is not DAV:multistatus")
            }
            for (child in root.children) {
                if (child.namespace != DAV_NS &&
                    child.localName in setOf("response", "responsedescription", "sync-token")
                ) {
                    fail(
                        SyncCollectionErrorCode.WRONG_NAMESPACE,
                        "multistatus contains a non-DAV response-like element",
                    )
                }
            }
            val responseNodes = root.childrenDav("response")
            if (responseNodes.isEmpty()) {
                fail(SyncCollectionErrorCode.MISSING_RESPONSE, "multistatus has no DAV:response")
            }
            if (responseNodes.size > eff.maxResponses) {
                fail(SyncCollectionErrorCode.TOO_MANY_RESPONSES, "multistatus has too many responses")
            }
            if (responseNodes.size != 1) {
                fail(
                    SyncCollectionErrorCode.UNEXPECTED_RESPONSE_COUNT,
                    "Depth-0 PROPFIND multistatus must contain exactly one DAV:response",
                )
            }
            val response = responseNodes.single()
            val hrefNodes = response.childrenDav("href")
            if (hrefNodes.isEmpty()) {
                fail(SyncCollectionErrorCode.MISSING_HREF, "response is missing DAV:href")
            }
            if (hrefNodes.size > 1) {
                fail(SyncCollectionErrorCode.MULTIPLE_HREFS, "response has multiple DAV:href elements")
            }
            val hrefNode = hrefNodes.single()
            if (hrefNode.children.isNotEmpty()) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href must contain only text")
            }
            val resolved = resolveHref(hrefNode.rawTextValue(), ctx)
            if (resolved.relativePath != null) {
                fail(
                    SyncCollectionErrorCode.INVALID_SELF_ENTRY,
                    "sync-token response href does not identify the request collection",
                )
            }
            if (response.childrenDav("status").isNotEmpty()) {
                fail(
                    SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
                    "sync-token response must carry DAV:propstat properties",
                )
            }
            val propstatNodes = response.childrenDav("propstat")
            if (propstatNodes.isEmpty()) {
                fail(
                    SyncCollectionErrorCode.MALFORMED_PROPSTAT,
                    "sync-token response has no DAV:propstat",
                )
            }
            var foundToken: String? = null
            for (propstat in propstatNodes) {
                val statusNodes = propstat.childrenDav("status")
                val propNodes = propstat.childrenDav("prop")
                if (statusNodes.size != 1 || propNodes.size != 1) {
                    fail(
                        SyncCollectionErrorCode.MALFORMED_PROPSTAT,
                        "DAV:propstat requires exactly one DAV:status and one DAV:prop",
                    )
                }
                val status = parseStatusNode(statusNodes.single(), resolved, ctx)
                when {
                    status.code in 200..299 -> {
                        for (prop in propNodes.single().children) {
                            if (prop.localName != "sync-token") continue
                            if (prop.namespace != DAV_NS) {
                                fail(
                                    SyncCollectionErrorCode.WRONG_NAMESPACE,
                                    "DAV:sync-token property is not in the DAV namespace",
                                )
                            }
                            if (foundToken != null) {
                                fail(
                                    SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN,
                                    "response has multiple DAV:sync-token properties",
                                )
                            }
                            if (prop.children.isNotEmpty()) {
                                fail(
                                    SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
                                    "DAV:sync-token must contain only text",
                                )
                            }
                            val rawToken = prop.rawTextValue()
                            if (rawToken.length > eff.maxPropertyTextChars) {
                                fail(
                                    SyncCollectionErrorCode.TEXT_TOO_LARGE,
                                    "DAV:sync-token property exceeds text limit",
                                )
                            }
                            if (rawToken != rawToken.trim() || !isValidSyncToken(rawToken)) {
                                fail(
                                    SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
                                    "DAV:sync-token property is not a valid bounded URI token",
                                )
                            }
                            foundToken = rawToken
                        }
                    }
                    status.code == 404 -> Unit
                    else -> fail(
                        SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
                        "unsupported DAV:propstat status in sync-token response",
                        status = status.code,
                    )
                }
            }
            if (foundToken == null) {
                fail(
                    SyncCollectionErrorCode.MISSING_SYNC_TOKEN_PROPERTY,
                    "DAV:sync-token property is unavailable",
                )
            }
            SyncTokenPropfindResult(token = foundToken)
        } catch (e: XmlParseException) {
            SyncTokenPropfindResult(error = e.error)
        } catch (_: RuntimeException) {
            SyncTokenPropfindResult(
                error = SyncCollectionError(
                    SyncCollectionErrorCode.MALFORMED_XML,
                    "malformed or unsupported XML",
                ),
            )
        }
    }

    private fun buildContext(
        requestPath: String,
        expectedOrigin: String?,
        limits: SyncCollectionLimits,
        initialSync: Boolean,
    ): ParseContext {
        val canonical = normalizeRequestPath(requestPath, limits)
            ?: fail(SyncCollectionErrorCode.INVALID_REQUEST_PATH, "invalid collection request path")
        val origin = parseExpectedOrigin(expectedOrigin, limits)
        return ParseContext(limits, canonical, origin, initialSync)
    }

    private fun normalizeRequestPath(raw: String, limits: SyncCollectionLimits): String? {
        if (raw.isEmpty() || raw.length > limits.maxHrefChars) return null
        if (raw.any { it == '\u0000' || it.isISOControl() || it == '\\' }) return null
        if (!raw.startsWith("/") || raw.contains("//")) return null
        val canonical = if (raw == "/") "/" else raw.trimEnd('/')
        if (canonical.isEmpty()) return null
        if (canonical != "/") {
            val segments = canonical.substring(1).split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        }
        return canonical
    }

    private fun parseExpectedOrigin(raw: String?, limits: SyncCollectionLimits): ExpectedOrigin? {
        if (raw == null) return null
        if (raw.isEmpty() || raw.length > limits.maxHrefChars) {
            fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "invalid expected origin")
        }
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "invalid expected origin")
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
            ?: fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin has no scheme")
        if (scheme != "http" && scheme != "https") {
            fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin must be http(s)")
        }
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin must not have credentials/query/fragment")
        }
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin must not contain a path")
        }
        val host = uri.host?.lowercase(Locale.US)
            ?: fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin has no host")
        val port = effectivePort(scheme, uri.port)
            ?: fail(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, "expected origin has an invalid port")
        return ExpectedOrigin(scheme, host, port)
    }

    private fun effectivePort(scheme: String, port: Int): Int? {
        val effective = when {
            port == -1 -> if (scheme == "https") 443 else 80
            else -> port
        }
        return effective.takeIf { it in 1..65535 }
    }

    private data class MemberInfo(
        val relativePath: String,
        val isRemoved: Boolean,
        val isCollection: Boolean,
    )

    private fun parseMultiStatus(root: XmlNode, ctx: ParseContext): SyncCollectionResponse {
        if (root.namespace != DAV_NS || root.localName != "multistatus") {
            fail(SyncCollectionErrorCode.WRONG_ROOT, "response root is not DAV:multistatus")
        }
        // Fail closed if a response-like structural element (or sync-token)
        // is in another namespace instead of silently ignoring it as an
        // extension and reporting a successful empty delta.
        for (child in root.children) {
            if (child.namespace != DAV_NS &&
                child.localName in setOf("response", "responsedescription", "sync-token")
            ) {
                fail(
                    SyncCollectionErrorCode.WRONG_NAMESPACE,
                    "multistatus contains a non-DAV response-like element",
                )
            }
        }
        val tokenNodes = root.childrenDav("sync-token")
        val responseNodes = root.childrenDav("response")
        if (responseNodes.size > ctx.limits.maxResponses) {
            fail(SyncCollectionErrorCode.TOO_MANY_RESPONSES, "multistatus has too many responses")
        }
        if (tokenNodes.isEmpty()) {
            fail(SyncCollectionErrorCode.MISSING_SYNC_TOKEN, "multistatus is missing DAV:sync-token")
        }
        if (tokenNodes.size > 1) {
            fail(SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN, "multistatus has multiple DAV:sync-token elements")
        }
        val tokenNode = tokenNodes.single()
        if (tokenNode.children.isNotEmpty()) {
            fail(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, "DAV:sync-token must contain only text")
        }
        val rawToken = tokenNode.rawTextValue()
        if (rawToken != rawToken.trim()) {
            fail(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, "DAV:sync-token must not have surrounding whitespace")
        }
        val token = rawToken
        if (!isValidSyncToken(token)) {
            fail(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, "DAV:sync-token is not a valid bounded URI token")
        }

        val changed = ArrayList<SyncCollectionEntry>()
        val removed = ArrayList<SyncCollectionRemoved>()
        val traversal = ArrayList<SyncCollectionTraversalFailure>()
        val seen = HashSet<String>()
        var truncated = false

        for (response in responseNodes) {
            parseResponse(response, ctx, seen, changed, removed, traversal)?.let { isTruncation ->
                if (isTruncation) truncated = true
            }
        }
        validateDeltaHierarchy(changed, removed)

        // A fallback/unsupported-traversal response is not a usable delta:
        // expose no partial entries or tokens so callers cannot accidentally
        // apply or commit them.
        if (traversal.isNotEmpty()) {
            return SyncCollectionResponse(
                syncToken = null,
                syncTokenPresent = false,
                changed = emptyList(),
                removed = emptyList(),
                unsupportedTraversal = traversal,
                truncated = false,
                error = null,
            )
        }

        return SyncCollectionResponse(
            syncToken = token,
            syncTokenPresent = true,
            changed = changed,
            removed = removed,
            unsupportedTraversal = emptyList(),
            truncated = truncated,
            error = null,
        )
    }

    /**
     * Rejects contradictory delta trees in linear-ish time (ancestor prefix
     * lookup per member):
     * - any ancestor/descendant pair involving a removed entry is rejected;
     * - a changed non-collection (file) may not have any descendant entry;
     * - changed collections with changed descendants are allowed (RFC 6578
     *   §3.5.1 permits a collection ETag change alongside descendant changes).
     * Exact duplicates are rejected earlier during href resolution.
     */
    private fun validateDeltaHierarchy(
        changed: List<SyncCollectionEntry>,
        removed: List<SyncCollectionRemoved>,
    ) {
        val byPath = HashMap<String, MemberInfo>(changed.size + removed.size)
        for (entry in changed) {
            byPath[entry.relativePath] = MemberInfo(entry.relativePath, false, entry.isCollection)
        }
        for (entry in removed) {
            byPath[entry.relativePath] = MemberInfo(entry.relativePath, true, false)
        }
        for (info in byPath.values) {
            var slash = info.relativePath.indexOf('/')
            while (slash > 0) {
                val ancestor = byPath[info.relativePath.substring(0, slash)]
                if (ancestor != null) {
                    if (info.isRemoved || ancestor.isRemoved) {
                        fail(
                            SyncCollectionErrorCode.CONTRADICTORY_HREF,
                            "removed member conflicts with an ancestor or descendant entry",
                        )
                    }
                    if (!ancestor.isCollection) {
                        fail(
                            SyncCollectionErrorCode.CONTRADICTORY_HREF,
                            "non-collection member has a descendant entry",
                        )
                    }
                }
                slash = info.relativePath.indexOf('/', slash + 1)
            }
        }
    }

    /**
     * Parses one `<response>` and mutates output lists, returning true when it
     * is the request-URI 507 truncation marker (RFC 6578 §3.6).
     */
    private fun parseResponse(
        response: XmlNode,
        ctx: ParseContext,
        seen: MutableSet<String>,
        changed: MutableList<SyncCollectionEntry>,
        removed: MutableList<SyncCollectionRemoved>,
        traversal: MutableList<SyncCollectionTraversalFailure>,
    ): Boolean? {
        val hrefNodes = response.childrenDav("href")
        if (hrefNodes.isEmpty()) {
            fail(SyncCollectionErrorCode.MISSING_HREF, "response is missing DAV:href")
        }
        if (hrefNodes.size > 1) {
            // Fail closed: RFC 4918 §14.24 allows an href* grammar for a generic
            // multistatus response, but a sync-collection delta member must
            // identify exactly one URL; reject ambiguity and fall back.
            fail(SyncCollectionErrorCode.MULTIPLE_HREFS, "response has multiple DAV:href elements")
        }
        val hrefNode = hrefNodes.single()
        if (hrefNode.children.isNotEmpty()) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href must contain only text")
        }
        val resolved = resolveHref(hrefNode.rawTextValue(), ctx)
        if (!seen.add(resolved.canonicalPath)) {
            fail(
                SyncCollectionErrorCode.DUPLICATE_HREF,
                "duplicate member URL in sync-collection response",
            )
        }

        val statusNodes = response.childrenDav("status")
        val propstatNodes = response.childrenDav("propstat")
        val errorNodes = response.childrenDav("error")
        if (statusNodes.size > 1) {
            fail(SyncCollectionErrorCode.MALFORMED_STATUS, "response has multiple DAV:status elements")
        }

        if (statusNodes.isNotEmpty()) {
            if (propstatNodes.isNotEmpty()) {
                fail(
                    SyncCollectionErrorCode.AMBIGUOUS_RESPONSE,
                    "response must not contain both DAV:status and DAV:propstat",
                )
            }
            val status = parseStatusNode(statusNodes.single(), resolved, ctx)
            return when (status.code) {
                404 -> {
                    val rel = resolved.relativePath
                        ?: fail(
                            SyncCollectionErrorCode.INVALID_SELF_ENTRY,
                            "collection request-URI cannot be reported as removed",
                            status = 404,
                        )
                    if (ctx.initialSync) {
                        fail(
                            SyncCollectionErrorCode.INITIAL_SYNC_REMOVED_ENTRY,
                            "initial sync response must not contain removed members",
                            status = 404,
                        )
                    }
                    removed += SyncCollectionRemoved(href = resolved.decodedPath, relativePath = rel)
                    false
                }
                403 -> {
                    val rel = resolved.relativePath
                        ?: fail(
                            SyncCollectionErrorCode.INVALID_SELF_ENTRY,
                            "collection request-URI cannot be reported as an unsupported child",
                            status = 403,
                        )
                    val markers = collectErrorElements(errorNodes, allowEmptyNamespace = false)
                        .filterTo(LinkedHashSet()) { it in TRAVERSAL_ERRORS }
                    if (markers.isEmpty()) {
                        fail(
                            SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
                            "unsupported per-resource 403 response without traversal error",
                            status = 403,
                        )
                    }
                    traversal += SyncCollectionTraversalFailure(
                        href = resolved.decodedPath,
                        relativePath = rel,
                        status = 403,
                        errorElements = markers,
                    )
                    false
                }
                507 -> {
                    if (resolved.relativePath != null) {
                        fail(
                            SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
                            "507 truncation marker is only valid for the request-URI",
                            status = 507,
                        )
                    }
                    true
                }
                else -> fail(
                    SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
                    "unsupported per-resource status in sync-collection response",
                    status = status.code,
                )
            }
        }

        if (propstatNodes.isEmpty()) {
            fail(
                SyncCollectionErrorCode.MALFORMED_PROPSTAT,
                "response has neither DAV:status nor DAV:propstat",
            )
        }
        val props = parseChangedProps(propstatNodes, resolved, ctx)
        val rel = resolved.relativePath
        if (rel == null) {
            // Some servers include the target collection itself; ignore it
            // only when it is clearly a collection property response, never
            // as a file member.
            if (!props.isCollection) {
                fail(
                    SyncCollectionErrorCode.INVALID_SELF_ENTRY,
                    "collection request-URI entry is not a collection",
                )
            }
            return false
        }
        changed += SyncCollectionEntry(
            href = resolved.decodedPath,
            relativePath = rel,
            size = props.size,
            lastModifiedEpochMs = props.lastModifiedEpochMs,
            lastModifiedRaw = props.lastModifiedRaw,
            isCollection = props.isCollection,
            etag = props.etag,
            checksum = props.checksum,
            checksumMalformed = props.checksumMalformed,
            propsUnavailable = props.propsUnavailable,
        )
        return false
    }

    private data class RawStatus(val code: Int, val reason: String)

    private fun parseStatusNode(node: XmlNode, resolved: ResolvedHref, ctx: ParseContext): RawStatus {
        if (node.children.isNotEmpty()) {
            fail(
                SyncCollectionErrorCode.MALFORMED_STATUS,
                "DAV:status must contain only text",
                href = resolved.canonicalPath,
            )
        }
        val raw = node.textValue()
        if (raw.isEmpty() || raw.length > MAX_STATUS_CHARS) {
            fail(
                SyncCollectionErrorCode.MALFORMED_STATUS,
                "malformed DAV:status value",
                href = resolved.canonicalPath,
            )
        }
        if (raw.any { it == '\u0000' || it == '\r' || it == '\n' || (it.isISOControl() && it != '\t') }) {
            fail(
                SyncCollectionErrorCode.MALFORMED_STATUS,
                "DAV:status contains control characters",
                href = resolved.canonicalPath,
            )
        }
        val match = STATUS_LINE.matchEntire(raw)
            ?: fail(
                SyncCollectionErrorCode.MALFORMED_STATUS,
                "malformed HTTP status line",
                href = resolved.canonicalPath,
            )
        val code = match.groupValues[1].toIntOrNull()
            ?: fail(
                SyncCollectionErrorCode.MALFORMED_STATUS,
                "malformed HTTP status code",
                href = resolved.canonicalPath,
            )
        return RawStatus(code, match.groupValues[2].trim())
    }

    private fun parseChangedProps(
        propstatNodes: List<XmlNode>,
        resolved: ResolvedHref,
        ctx: ParseContext,
    ): ParsedProps {
        val okProps = ArrayList<XmlNode>()
        for (propstat in propstatNodes) {
            val statusNodes = propstat.childrenDav("status")
            val propNodes = propstat.childrenDav("prop")
            if (statusNodes.size != 1 || propNodes.size != 1) {
                fail(
                    SyncCollectionErrorCode.MALFORMED_PROPSTAT,
                    "DAV:propstat requires exactly one DAV:status and one DAV:prop",
                    href = resolved.canonicalPath,
                )
            }
            val status = parseStatusNode(statusNodes.single(), resolved, ctx)
            when {
                status.code in 200..299 -> okProps += propNodes.single()
                status.code == 404 -> Unit // optional property not available; ignore its values
                else -> fail(
                    SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
                    "unsupported DAV:propstat status in sync-collection response",
                    href = resolved.canonicalPath,
                    status = status.code,
                )
            }
        }
        if (okProps.isEmpty()) {
            // RFC 6578 §3.13 / RFC 4918 §9.1.2 tolerance: a changed response
            // carrying only non-2xx (e.g. 404) propstats still identifies a
            // changed member, but none of the listing properties are usable.
            // Report it with unknown props and an explicit flag instead of
            // failing the whole delta; callers can re-stat/fallback safely.
            return ParsedProps(
                size = -1L,
                lastModifiedEpochMs = null,
                lastModifiedRaw = null,
                isCollection = false,
                etag = null,
                checksum = null,
                checksumMalformed = false,
                propsUnavailable = true,
            )
        }

        var size: Long? = null
        var isCollection = false
        var resourcetypeSeen = false
        var modifiedRaw: String? = null
        var etagRaw: String? = null
        val checksumCandidates = ArrayList<ServerChecksum>(4)
        var checksumMalformed = false

        for (prop in okProps) {
            for (rt in prop.childrenDav("resourcetype")) {
                resourcetypeSeen = true
                if (rt.childrenDav("collection").isNotEmpty()) isCollection = true
            }
            prop.childrenDav("getcontentlength").firstOrNull()?.let { node ->
                val text = textProperty(node, "getcontentlength", resolved, ctx)
                val parsed = text.toLongOrNull()
                if (parsed != null && parsed >= 0 && size == null) size = parsed
            }
            prop.childrenDav("getlastmodified").firstOrNull()?.let { node ->
                val text = textProperty(node, "getlastmodified", resolved, ctx)
                if (text.isNotEmpty() && modifiedRaw == null) modifiedRaw = text
            }
            prop.childrenDav("getetag").firstOrNull()?.let { node ->
                val text = textProperty(node, "getetag", resolved, ctx).trim()
                if (text.isNotEmpty() && etagRaw == null) etagRaw = text
            }
            prop.childrenDav("getcontentmd5").firstOrNull()?.let { node ->
                val text = textProperty(node, "getcontentmd5", resolved, ctx)
                if (text.isNotEmpty()) {
                    val parsed = Checksum.parseContentMd5(text)
                    if (parsed != null) checksumCandidates += parsed else checksumMalformed = true
                }
            }
            for (tag in listOf("checksum", "digest")) {
                prop.childrenDav(tag).firstOrNull()?.let { node ->
                    val text = textProperty(node, tag, resolved, ctx)
                    if (text.isNotEmpty()) {
                        val parsed = Checksum.parseChecksumProperty(text)
                        if (parsed.isNotEmpty()) checksumCandidates += parsed else checksumMalformed = true
                    }
                }
            }
        }
        if (!resourcetypeSeen) {
            fail(
                SyncCollectionErrorCode.MISSING_RESOURCETYPE,
                "changed member 2xx propstat is missing DAV:resourcetype",
                href = resolved.canonicalPath,
            )
        }
        return ParsedProps(
            size = size ?: -1L,
            lastModifiedEpochMs = modifiedRaw?.let { PropfindParser.parseHttpDate(it) },
            lastModifiedRaw = modifiedRaw,
            isCollection = isCollection,
            etag = etagRaw,
            checksum = Checksum.preferred(checksumCandidates),
            checksumMalformed = checksumMalformed,
        )
    }

    private fun textProperty(
        node: XmlNode,
        label: String,
        resolved: ResolvedHref,
        ctx: ParseContext,
    ): String {
        if (node.children.isNotEmpty()) {
            fail(
                SyncCollectionErrorCode.MALFORMED_PROPERTY,
                "DAV:$label must contain only text",
                href = resolved.canonicalPath,
            )
        }
        val value = node.textValue()
        if (value.length > ctx.limits.maxPropertyTextChars) {
            fail(
                SyncCollectionErrorCode.TEXT_TOO_LARGE,
                "DAV: property value exceeds text limit",
                href = resolved.canonicalPath,
            )
        }
        return value
    }

    private fun collectErrorElements(
        errorNodes: List<XmlNode>,
        allowEmptyNamespace: Boolean,
    ): Set<String> {
        val out = LinkedHashSet<String>()
        fun isUsable(node: XmlNode): Boolean =
            node.namespace == DAV_NS || (allowEmptyNamespace && node.namespace.isEmpty())
        fun walk(node: XmlNode) {
            for (child in node.children) {
                if (!isUsable(child)) continue
                if (child.localName in KNOWN_ERROR_ELEMENTS) {
                    out += child.localName
                }
                walk(child)
            }
        }
        for (error in errorNodes) {
            if (isUsable(error)) walk(error)
        }
        return out
    }

    // ---------------------------------------------------------------------
    // Href decoding/validation (RFC 4918 href; fail closed)
    // ---------------------------------------------------------------------

    private fun resolveHref(rawText: String, ctx: ParseContext): ResolvedHref {
        if (rawText.isEmpty() || rawText.all { isXmlSpace(it) }) {
            fail(SyncCollectionErrorCode.MISSING_HREF, "empty DAV:href")
        }
        val raw = rawText
        if (raw.length > ctx.limits.maxHrefChars) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href exceeds length limit")
        }
        if (raw.any { it == '\u0000' || it.isISOControl() || it.isWhitespace() }) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href contains whitespace or control characters")
        }
        if ('?' in raw || '#' in raw) {
            // RFC 4918 §8.3 Simple-ref permits a query component, but a DAV
            // sync member is identified by its path; reject query/fragment
            // (raw or percent-encoded) fail-closed and fall back.
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href must not contain query or fragment")
        }

        val rawPath: String
        if (SCHEME_PREFIX.containsMatchIn(raw)) {
            val uri = try {
                URI(raw)
            } catch (_: Exception) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "malformed absolute DAV:href")
            }
            if (!uri.isAbsolute) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "malformed absolute DAV:href")
            }
            val scheme = uri.scheme?.lowercase(Locale.US)
                ?: fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href has no scheme")
            if (scheme != "http" && scheme != "https") {
                fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href must use http(s)")
            }
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href must not contain credentials/query/fragment")
            }
            val expected = ctx.origin
                ?: fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href requires expected origin")
            val host = uri.host?.lowercase(Locale.US)
                ?: fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href has no host")
            val port = effectivePort(scheme, uri.port)
                ?: fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href has an invalid port")
            if (scheme != expected.scheme || host != expected.host || port != expected.port) {
                fail(
                    SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
                    "absolute DAV:href origin does not match request origin",
                )
            }
            rawPath = uri.rawPath.orEmpty()
            if (rawPath.isEmpty()) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "absolute DAV:href has an empty path")
            }
        } else {
            if (raw.startsWith("//")) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "network-path DAV:href is not allowed")
            }
            if (!raw.startsWith("/")) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href must be path-absolute or same-origin absolute")
            }
            rawPath = raw
        }

        val decoded = decodeHrefPath(rawPath, ctx.limits.maxHrefChars)
        if (decoded.any { it == '\u0000' || it.isISOControl() || it == '\\' }) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "decoded DAV:href contains forbidden characters")
        }
        if (decoded.any { it == '?' || it == '#' }) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "decoded DAV:href contains encoded query or fragment delimiter")
        }
        if (!decoded.startsWith("/") || decoded.startsWith("//") || decoded.contains("//")) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "decoded DAV:href is not a canonical absolute path")
        }
        val canonical = if (decoded == "/") "/" else decoded.trimEnd('/')
        if (canonical != "/") {
            val segments = canonical.substring(1).split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href contains an unsafe path segment")
            }
        }

        val root = ctx.requestPath
        if (canonical == root) {
            return ResolvedHref(decoded, canonical, null)
        }
        val relative = when {
            root == "/" -> canonical.removePrefix("/")
            canonical.startsWith("$root/") -> canonical.substring(root.length + 1)
            else -> fail(
                SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
                "DAV:href is outside the synchronised collection root",
                href = canonical.take(MAX_HREF_CHARS),
            )
        }
        if (relative.isEmpty() || relative.any { it == '\u0000' || it.isISOControl() || it == '\\' }) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href has an unsafe relative path")
        }
        val relSegments = relative.split('/')
        if (relSegments.any { it.isEmpty() || it == "." || it == ".." }) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "DAV:href contains an unsafe relative segment")
        }
        return ResolvedHref(decoded, canonical, relative)
    }

    private fun decodeHrefPath(rawPath: String, maxChars: Int): String {
        val bytes = ByteArray(rawPath.length)
        var outLen = 0
        var i = 0
        while (i < rawPath.length) {
            val ch = rawPath[i]
            if (ch == '%') {
                if (i + 2 >= rawPath.length) {
                    fail(SyncCollectionErrorCode.INVALID_HREF, "malformed percent-encoding in DAV:href")
                }
                val hi = hexDigit(rawPath[i + 1])
                val lo = hexDigit(rawPath[i + 2])
                if (hi < 0 || lo < 0) {
                    fail(SyncCollectionErrorCode.INVALID_HREF, "malformed percent-encoding in DAV:href")
                }
                val value = (hi shl 4) or lo
                if (value == 0x2F || value == 0x5C || value == 0x00) {
                    fail(SyncCollectionErrorCode.INVALID_HREF, "encoded separator or NUL in DAV:href")
                }
                bytes[outLen++] = value.toByte()
                i += 3
            } else {
                val code = ch.code
                if (code > 0x7F) {
                    fail(SyncCollectionErrorCode.INVALID_HREF, "non-ASCII raw DAV:href must be percent-encoded")
                }
                if (!isRawPathChar(ch)) {
                    fail(SyncCollectionErrorCode.INVALID_HREF, "invalid character in DAV:href")
                }
                bytes[outLen++] = code.toByte()
                i++
            }
        }
        val decoded = decodeUtf8Strict(bytes.copyOf(outLen))
            ?: fail(SyncCollectionErrorCode.INVALID_HREF, "invalid UTF-8 percent-encoding in DAV:href")
        if (decoded.length > maxChars) {
            fail(SyncCollectionErrorCode.INVALID_HREF, "decoded DAV:href exceeds length limit")
        }
        return decoded
    }

    private fun isRawPathChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
            ch in "-._~!$&'()*+,;=:@/"

    // ---------------------------------------------------------------------
    // HTTP 403/507 DAV:error body helpers (RFC 6578 §3.2, §3.7, §3.12)
    // ---------------------------------------------------------------------

    /**
     * Parses an HTTP 403/507 body carrying `DAV:error` (bounded, no DTD/entity
     * expansion). Detects `<D:valid-sync-token/>` (RFC 6578 §3.2; expire/
     * invalid token -> full sync fallback) and `<D:number-of-matches-within-
     * limits/>` (RFC 6578 §3.7 / §3.12; unsupported limit/top-level 507).
     *
     * Namespace handling accepts the DAV namespace (prefixed or default) and,
     * for compatibility with servers that omit the DAV namespace on the
     * `<error>` element, an unnamespaced `<error>/<precondition>` pair; any
     * explicit other namespace is ignored/malformed. HTML/empty/malformed
     * bodies report `malformed = true` and no flags, so a generic 403 remains
     * a permission error and is never masked as token expiry.
     *
     * [SyncCollectionErrorBody.validSyncToken] and
     * [SyncCollectionErrorBody.numberOfMatchesWithinLimits] are status-gated:
     * the former is true only when [httpStatus] == 403 and the DAV element is
     * present; the latter only when [httpStatus] == 507 and its DAV element is
     * present. [SyncCollectionErrorBody.elements] still lists recognized
     * element names regardless of status, so callers must use [kind] / the
     * status-gated flags rather than raw element presence.
     */
    fun parseErrorBody(
        httpStatus: Int,
        body: String?,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncCollectionErrorBody {
        val eff = limits.clamped()
        if (body.isNullOrBlank()) {
            return SyncCollectionErrorBody(
                httpStatus = httpStatus,
                malformed = true,
                error = SyncCollectionError(SyncCollectionErrorCode.EMPTY_INPUT, "empty DAV:error body"),
            )
        }
        if (utf8LengthExceeds(body, eff.maxXmlBytes)) {
            return SyncCollectionErrorBody(
                httpStatus = httpStatus,
                malformed = true,
                error = SyncCollectionError(SyncCollectionErrorCode.INPUT_TOO_LARGE, "error body exceeds size limit"),
            )
        }
        val cleaned = if (body.startsWith("\uFEFF")) body.substring(1) else body
        val root = try {
            parseXmlDocument(cleaned, eff)
        } catch (e: XmlParseException) {
            return SyncCollectionErrorBody(httpStatus = httpStatus, malformed = true, error = e.error)
        } catch (_: RuntimeException) {
            return SyncCollectionErrorBody(
                httpStatus = httpStatus,
                malformed = true,
                error = SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "malformed DAV:error body"),
            )
        }
        if (root.localName != "error" || !(root.namespace == DAV_NS || root.namespace.isEmpty())) {
            return SyncCollectionErrorBody(
                httpStatus = httpStatus,
                malformed = true,
                error = SyncCollectionError(SyncCollectionErrorCode.WRONG_ROOT, "body root is not DAV:error"),
            )
        }
        val elements = collectErrorElements(listOf(root), allowEmptyNamespace = true)
        val validToken = httpStatus == 403 && "valid-sync-token" in elements
        val numberMatches = httpStatus == 507 && "number-of-matches-within-limits" in elements
        val kind = when {
            httpStatus == 403 && validToken -> SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN
            httpStatus == 507 && numberMatches -> SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS
            else -> SyncCollectionHttpErrorKind.OTHER
        }
        return SyncCollectionErrorBody(
            httpStatus = httpStatus,
            kind = kind,
            validSyncToken = validToken,
            numberOfMatchesWithinLimits = numberMatches,
            elements = elements,
            malformed = false,
            error = null,
        )
    }

    /** True only for HTTP 403 carrying DAV `valid-sync-token` (RFC 6578 §3.2). */
    fun isTokenExpiredResponse(
        httpStatus: Int,
        body: String?,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): Boolean = httpStatus == 403 && parseErrorBody(httpStatus, body, limits).validSyncToken

    /** True only for HTTP 507 carrying DAV `number-of-matches-within-limits` (RFC 6578 §3.7 / §3.12). */
    fun isLimitExceededResponse(
        httpStatus: Int,
        body: String?,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): Boolean = httpStatus == 507 && parseErrorBody(httpStatus, body, limits).numberOfMatchesWithinLimits

    fun classifyHttpError(
        httpStatus: Int,
        body: String?,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncCollectionHttpErrorKind = parseErrorBody(httpStatus, body, limits).kind

    // ---------------------------------------------------------------------
    // XML tokenizer/tree parser (namespaces resolved; strict; linear)
    // ---------------------------------------------------------------------

    private class XmlParseException(val error: SyncCollectionError) : RuntimeException(error.message)

    @Suppress("UNUSED_PARAMETER")
    private fun fail(
        code: SyncCollectionErrorCode,
        message: String,
        href: String? = null,
        status: Int? = null,
    ): Nothing = throw XmlParseException(SyncCollectionError(code, message, href = null, status))

    private class XmlNode(
        val rawName: String,
        val namespace: String,
        val localName: String,
        val parent: XmlNode?,
        val nsDecls: Map<String, String>?,
    ) {
        val children = ArrayList<XmlNode>(4)
        val text = StringBuilder()
        var textHasNonWhitespace = false

        fun childrenDav(local: String): List<XmlNode> =
            children.filter { it.namespace == DAV_NS && it.localName == local }

        fun rawTextValue(): String = text.toString()

        fun textValue(): String = rawTextValue().trim()
    }

    private fun lookupNamespace(
        prefix: String?,
        parent: XmlNode?,
        localDecls: Map<String, String>?,
    ): String? {
        if (localDecls != null) localDecls[prefix ?: ""]?.let { return it }
        var current = parent
        while (current != null) {
            current.nsDecls?.get(prefix ?: "")?.let { return it }
            current = current.parent
        }
        return when (prefix) {
            null -> ""
            "xml" -> XML_NS
            else -> null
        }
    }

    private fun isXmlSpace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r'

    private fun isXmlChar(cp: Int): Boolean =
        cp == 0x9 || cp == 0xA || cp == 0xD ||
            cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF

    private fun parseXmlDocument(xml: String, limits: SyncCollectionLimits): XmlNode {
        val n = xml.length
        var i = 0
        var root: XmlNode? = null
        val stack = ArrayDeque<XmlNode>()
        var nodes = 0

        fun appendText(raw: String, cdata: Boolean) {
            val node = stack.lastOrNull()
            if (node == null) {
                if (raw.any { !isXmlSpace(it) }) {
                    fail(SyncCollectionErrorCode.MALFORMED_XML, "text outside the root element")
                }
                return
            }
            val decoded = if (cdata) {
                validateXmlCharacters(raw)
                raw
            } else {
                if (raw.contains("]]>")) {
                    fail(SyncCollectionErrorCode.MALFORMED_XML, "']]>' is not allowed in XML character data")
                }
                decodeXmlEntities(raw)
            }
            if (decoded.isEmpty()) return
            // Preserve whitespace chunks inside leaf/mixed text; inter-element
            // whitespace is harmless on structural nodes (their text is not
            // read) and total input size is already capped by maxXmlBytes.
            // Only apply the per-property text cap once meaningful text is
            // present, so large pretty-printed structural documents still parse.
            if (decoded.any { !isXmlSpace(it) }) node.textHasNonWhitespace = true
            if ((node.textHasNonWhitespace || decoded.any { !isXmlSpace(it) }) &&
                node.text.length + decoded.length > limits.maxPropertyTextChars
            ) {
                fail(SyncCollectionErrorCode.TEXT_TOO_LARGE, "XML text node exceeds size limit")
            }
            node.text.append(decoded)
        }

        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                appendText(xml.substring(i), cdata = false)
                break
            }
            if (lt > i) {
                appendText(xml.substring(i, lt), cdata = false)
            }
            i = lt
            when {
                xml.startsWith("<!--", i) -> {
                    val end = xml.indexOf("-->", i + 4)
                    if (end < 0) fail(SyncCollectionErrorCode.MALFORMED_XML, "unterminated XML comment")
                    val content = xml.substring(i + 4, end)
                    if (content.contains("--") || content.endsWith("-")) {
                        fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid XML comment")
                    }
                    i = end + 3
                }
                xml.startsWith("<![CDATA[", i) -> {
                    val end = xml.indexOf("]]>", i + 9)
                    if (end < 0) fail(SyncCollectionErrorCode.MALFORMED_XML, "unterminated CDATA section")
                    if (stack.isEmpty()) {
                        fail(SyncCollectionErrorCode.MALFORMED_XML, "CDATA outside the root element")
                    }
                    appendText(xml.substring(i + 9, end), cdata = true)
                    i = end + 3
                }
                xml.startsWith("<?", i) -> {
                    val end = xml.indexOf("?>", i + 2)
                    if (end < 0) fail(SyncCollectionErrorCode.MALFORMED_XML, "unterminated processing instruction")
                    val isLeadingXmlDeclaration = i == 0 &&
                        xml.startsWith("<?xml", 0) &&
                        xml.length > 5 &&
                        isXmlSpace(xml[5])
                    if (!isLeadingXmlDeclaration) {
                        fail(
                            SyncCollectionErrorCode.MALFORMED_XML,
                            "processing instructions and misplaced/duplicate XML declarations are not allowed",
                        )
                    }
                    i = end + 2
                }
                xml.startsWith("<!", i) -> {
                    // DOCTYPE/ENTITY/ATTLIST/ELEMENT/NOTATION declarations are
                    // never processed or expanded; fail closed (no XXE/DTD).
                    fail(
                        SyncCollectionErrorCode.UNSUPPORTED_DECLARATION,
                        "XML DTD/entity declarations are not allowed",
                    )
                }
                xml.startsWith("</", i) -> {
                    val parsedName = parseQName(xml, i + 2, n)
                    var p = parsedName.first
                    while (p < n && isXmlSpace(xml[p])) p++
                    if (p >= n || xml[p] != '>') {
                        fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed XML closing tag")
                    }
                    p++
                    val top = stack.removeLastOrNull()
                        ?: fail(SyncCollectionErrorCode.MALFORMED_XML, "unexpected XML closing tag")
                    if (top.rawName != parsedName.second) {
                        fail(SyncCollectionErrorCode.MALFORMED_XML, "mismatched XML closing tag")
                    }
                    i = p
                }
                else -> {
                    if (stack.size >= limits.maxDepth) {
                        fail(SyncCollectionErrorCode.DEPTH_EXCEEDED, "XML depth exceeds limit")
                    }
                    var p = i + 1
                    val nameResult = parseQName(xml, p, n)
                    p = nameResult.first
                    val qName = nameResult.second
                    val colon = qName.indexOf(':')
                    val prefix = if (colon >= 0) qName.substring(0, colon) else null
                    val local = if (colon >= 0) qName.substring(colon + 1) else qName

                    val decls = LinkedHashMap<String, String>()
                    var seenAttrs: HashSet<String>? = null
                    var selfClosing = false
                    while (true) {
                        val wsStart = p
                        while (p < n && isXmlSpace(xml[p])) p++
                        if (p >= n) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "unterminated XML start tag")
                        }
                        val ch = xml[p]
                        if (ch == '>') {
                            p++
                            break
                        }
                        if (ch == '/') {
                            if (p + 1 < n && xml[p + 1] == '>') {
                                selfClosing = true
                                p += 2
                                break
                            }
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed self-closing XML tag")
                        }
                        if (p == wsStart) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "XML attributes require separating whitespace")
                        }
                        val attrNameResult = parseQName(xml, p, n)
                        p = attrNameResult.first
                        val attrName = attrNameResult.second
                        if (seenAttrs == null) seenAttrs = HashSet()
                        if (!seenAttrs.add(attrName)) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "duplicate XML attribute")
                        }
                        while (p < n && isXmlSpace(xml[p])) p++
                        if (p >= n || xml[p] != '=') {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed XML attribute")
                        }
                        p++
                        while (p < n && isXmlSpace(xml[p])) p++
                        if (p >= n || (xml[p] != '"' && xml[p] != '\'')) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "XML attribute value must be quoted")
                        }
                        val quote = xml[p]
                        p++
                        val valueStart = p
                        while (p < n && xml[p] != quote) {
                            if (xml[p] == '<' || xml[p] == '\u0000') {
                                fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid character in XML attribute value")
                            }
                            p++
                        }
                        if (p >= n) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "unterminated XML attribute value")
                        }
                        val rawValue = xml.substring(valueStart, p)
                        p++
                        if (rawValue.length > MAX_ATTRIBUTE_VALUE_CHARS) {
                            fail(SyncCollectionErrorCode.TEXT_TOO_LARGE, "XML attribute value exceeds size limit")
                        }
                        val decodedValue = decodeXmlEntities(rawValue)
                        when {
                            attrName == "xmlns" -> decls[""] = decodedValue
                            attrName.startsWith("xmlns:") -> {
                                val declPrefix = attrName.substring(6)
                                if (declPrefix.isEmpty() || decodedValue.isEmpty()) {
                                    fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed XML namespace declaration")
                                }
                                decls[declPrefix] = decodedValue
                            }
                        }
                    }

                    val parent = stack.lastOrNull()
                    val namespace = lookupNamespace(prefix, parent, decls)
                        ?: fail(SyncCollectionErrorCode.MALFORMED_XML, "unbound XML namespace prefix")
                    nodes++
                    if (nodes > limits.maxNodes) {
                        fail(SyncCollectionErrorCode.NODE_LIMIT_EXCEEDED, "XML node count exceeds limit")
                    }
                    val node = XmlNode(
                        rawName = qName,
                        namespace = namespace,
                        localName = local,
                        parent = parent,
                        nsDecls = if (decls.isEmpty()) null else decls,
                    )
                    if (parent != null) {
                        parent.children += node
                    } else {
                        if (root != null) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "multiple XML root elements")
                        }
                        root = node
                    }
                    if (!selfClosing) stack.addLast(node)
                    i = p
                }
            }
        }
        if (stack.isNotEmpty()) {
            fail(SyncCollectionErrorCode.MALFORMED_XML, "truncated XML document")
        }
        return root ?: fail(SyncCollectionErrorCode.MALFORMED_XML, "missing XML root element")
    }

    private fun parseQName(xml: String, start: Int, endLimit: Int): Pair<Int, String> {
        fun isStart(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_'
        fun isName(ch: Char): Boolean = isStart(ch) || ch in '0'..'9' || ch == '-' || ch == '.'
        if (start >= endLimit || !isStart(xml[start])) {
            fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed XML name")
        }
        val out = StringBuilder()
        var p = start
        while (p < endLimit) {
            val ch = xml[p]
            if (!isName(ch) && ch != ':') break
            out.append(ch)
            p++
            if (out.length > MAX_QNAME_CHARS) {
                fail(SyncCollectionErrorCode.MALFORMED_XML, "XML name exceeds length limit")
            }
        }
        val qName = out.toString()
        val colon = qName.indexOf(':')
        if (colon >= 0) {
            if (colon == 0 || colon == qName.length - 1 || qName.indexOf(':', colon + 1) >= 0) {
                fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid XML qualified name")
            }
        }
        return p to qName
    }

    private fun decodeXmlEntities(raw: String): String {
        if ('&' !in raw) {
            validateXmlCharacters(raw)
            return raw
        }
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '&') {
                val semi = raw.indexOf(';', i + 1)
                if (semi < 0 || semi - i > 16) {
                    fail(SyncCollectionErrorCode.MALFORMED_XML, "malformed XML entity reference")
                }
                val name = raw.substring(i + 1, semi)
                when (name) {
                    "amp" -> out.append('&')
                    "lt" -> out.append('<')
                    "gt" -> out.append('>')
                    "quot" -> out.append('"')
                    "apos" -> out.append('\'')
                    else -> {
                        if (!name.startsWith("#")) {
                            fail(SyncCollectionErrorCode.UNSUPPORTED_ENTITY, "unsupported XML entity reference")
                        }
                        val hex = name.startsWith("#x") || name.startsWith("#X")
                        val digits = if (hex) name.substring(2) else name.substring(1)
                        if (digits.isEmpty()) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "empty numeric XML character reference")
                        }
                        val radix = if (hex) 16 else 10
                        if (digits.any { Character.digit(it, radix) < 0 }) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid numeric XML character reference")
                        }
                        val cp = digits.toIntOrNull(radix)
                            ?: fail(SyncCollectionErrorCode.MALFORMED_XML, "numeric XML character reference overflow")
                        if (!isXmlChar(cp)) {
                            fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid XML character reference")
                        }
                        out.appendCodePoint(cp)
                    }
                }
                i = semi + 1
            } else {
                val cp = raw.codePointAt(i)
                if (!isXmlChar(cp)) {
                    fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid XML character")
                }
                val width = Character.charCount(cp)
                out.append(raw, i, i + width)
                i += width
            }
        }
        return out.toString()
    }

    private fun validateXmlCharacters(raw: String) {
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            if (!isXmlChar(cp)) {
                fail(SyncCollectionErrorCode.MALFORMED_XML, "invalid XML character")
            }
            i += Character.charCount(cp)
        }
    }

    private fun escapeXml(value: String): String = buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun utf8LengthExceeds(value: String, maxBytes: Int): Boolean {
        var total = 0L
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            total += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (total > maxBytes) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val want = minOf(buffer.size, maxBytes - out.size() + 1)
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            if (read == 0) throw IOException("input stream returned zero bytes for a non-empty read")
            if (out.size() + read > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
