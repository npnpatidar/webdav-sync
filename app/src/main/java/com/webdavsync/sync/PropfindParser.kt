package com.webdavsync.sync

import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale

/** One failed resource inside a 207 Multi-Status response. */
data class MultiStatusFailure(
    val href: String,
    val status: Int,
    val reason: String = "",
)

/** Parsed outcome of a WebDAV 207 Multi-Status response (MOVE/DELETE/PUT/etc.). */
data class MultiStatusOutcome(
    val responseCount: Int,
    val successCount: Int,
    val failures: List<MultiStatusFailure>,
)

/**
 * Structured result of looking up the root `<response>` in a PROPFIND
 * multistatus. Distinguishes malformed/empty documents, a missing root entry,
 * a root entry whose properties all failed (e.g. 404 propstat), and a usable
 * root property set.
 */
data class RootCapabilityResult(
    val multistatusValid: Boolean,
    val rootEntryFound: Boolean,
    val props: RootCapabilityProps?,
    val diagnosis: String? = null,
)

/** Root collection properties requested by the capability probe. */
data class RootCapabilityProps(
    val href: String?,
    val isCollection: Boolean,
    val etag: String?,
    val supportedReports: Set<String>,
    val hasQuotaProps: Boolean,
    val quotaAvailableBytes: Long?,
    val quotaUsedBytes: Long?,
    /** A 200 propstat contained a `supportedlock` property (even if empty). */
    val hasSupportedLockProp: Boolean = false,
    /** Recognized write lock scopes from `supportedlock`: "exclusive"/"shared". */
    val supportedLockScopes: Set<String> = emptySet(),
    /** A 200 propstat contained a `lockdiscovery` property (even if empty). */
    val hasLockDiscoveryProp: Boolean = false,
    /**
     * Strict DAV-07 L2 capability value: true only when a strictly parsed 2xx
     * `supportedlock` contains an exclusive write lock entry. False when the
     * property is absent/404, empty or malformed (fail-safe). Null only for
     * manually constructed values; parser results always set true/false.
     */
    val exclusiveWriteLockSupported: Boolean? = null,
    /** Strict DAV-07 L2 shared write lock scope capability (see exclusive). */
    val sharedWriteLockSupported: Boolean? = null,
    /**
     * Strict DAV-07 L2 `lockdiscovery` PROPERTY support (RFC 4918 §6.8), not
     * active lock state. True when a valid 2xx `lockdiscovery` property was
     * returned (including zero active locks); false for 404/absent/malformed.
     */
    val lockDiscoverySupported: Boolean? = null,
    /** A 200 `supportedlock` property was present but failed strict parsing. */
    val supportedLockMalformed: Boolean = false,
    /** A 200 `lockdiscovery` property was present but failed strict parsing. */
    val lockDiscoveryMalformed: Boolean = false,
)

/**
 * One PROPFIND response entry. [size] is -1 when the server omitted or
 * returned an empty `<getcontentlength>` (unknown — never treat as 0).
 */
data class PropfindEntry(
    /** Decoded path as sent by the server, e.g. "/remote.php/dav/files/me/a b.txt". */
    val decodedPath: String,
    val size: Long,
    val lastModifiedEpochMs: Long? = null,
    val isCollection: Boolean = false,
    val etag: String? = null,
    /** Best validated server checksum property (DAV-09); malformed props are ignored. */
    val checksum: com.webdavsync.sync.ServerChecksum? = null,
    /** True when a checksum property was present but malformed/unsupported. */
    val checksumMalformed: Boolean = false,
) {
    val isDirectory: Boolean get() = isCollection
    val fileName: String get() = decodedPath.trimEnd('/').substringAfterLast('/')
}

/**
 * PROPFIND multistatus parser. Android-free (pure JVM, unit-testable).
 *
 * Uses a small linear-time XML tokenizer instead of regexes: the previous
 * regex approach was quadratic on hostile input ("<" * 80k ≈ 21 s) and could
 * match self-closing tags as opening tags. The tokenizer builds a lightweight
 * tree (namespaces ignored, local names matched), rejects malformed or
 * truncated XML, caps depth/node counts, and never expands entities.
 *
 * Property values are read ONLY from `<propstat>` blocks whose `<status>`
 * contains ` 200 ` — a 404 propstat with empty/self-closing properties must
 * not mask the real values.
 */
object PropfindParser {

    private const val MAX_DEPTH = 64
    private const val MAX_NODES = 250_000

    private class Node(
        val localName: String,
        val parent: Node?,
        val rawName: String,
        val rawStart: Int,
        val openEnd: Int,
    ) {
        val children = ArrayList<Node>(4)
        val text = StringBuilder()
        var rawEnd: Int = openEnd
        fun child(local: String): Node? = children.firstOrNull { it.localName == local }
        fun childrenNamed(local: String): List<Node> = children.filter { it.localName == local }
        fun textValue(): String = text.toString().trim()
    }

    private fun localName(qName: String): String {
        val cleaned = qName.trim()
        val colon = cleaned.lastIndexOf(':')
        return if (colon >= 0) cleaned.substring(colon + 1) else cleaned
    }

    /** Parses [xml] into a tree; null when malformed, truncated or over limits. */
    private fun parseTree(xml: String): Node? {
        val n = xml.length
        var i = 0
        var root: Node? = null
        val stack = ArrayDeque<Node>()
        var nodeCount = 0

        fun appendText(text: String) {
            stack.lastOrNull()?.text?.append(text)
        }

        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                if (stack.isEmpty()) {
                    if (root == null) return null // text outside root
                } else {
                    appendText(unescapeXml(xml.substring(i)))
                }
                break
            }
            if (lt > i) {
                if (stack.isEmpty()) {
                    if (root != null && xml.substring(i, lt).isNotBlank()) return null
                } else {
                    appendText(unescapeXml(xml.substring(i, lt)))
                }
            }
            i = lt
            when {
                xml.startsWith("<!--", i) -> {
                    val end = xml.indexOf("-->", i + 4)
                    if (end < 0) return null
                    i = end + 3
                }
                xml.startsWith("<![CDATA[", i) -> {
                    val end = xml.indexOf("]]>", i + 9)
                    if (end < 0) return null
                    appendText(xml.substring(i + 9, end))
                    i = end + 3
                }
                xml.startsWith("<?", i) -> {
                    val end = xml.indexOf("?>", i + 2)
                    if (end < 0) return null
                    i = end + 2
                }
                xml.startsWith("<!", i) -> {
                    // DOCTYPE / declarations: skip to matching '>' (respecting quotes);
                    // entities are never expanded.
                    var j = i + 2
                    var bracketDepth = 0
                    while (j < n) {
                        val ch = xml[j]
                        when {
                            ch == '"' || ch == '\'' -> {
                                val close = xml.indexOf(ch, j + 1)
                                if (close < 0) return null
                                j = close
                            }
                            ch == '[' -> bracketDepth++
                            ch == ']' -> if (bracketDepth > 0) bracketDepth--
                            ch == '>' && bracketDepth == 0 -> break
                        }
                        j++
                    }
                    if (j >= n) return null
                    i = j + 1
                }
                xml.startsWith("</", i) -> {
                    val end = xml.indexOf('>', i + 2)
                    if (end < 0) return null
                    val name = localName(xml.substring(i + 2, end))
                    val top = stack.removeLastOrNull() ?: return null
                    if (top.localName != name) return null
                    top.rawEnd = end + 1
                    i = end + 1
                }
                else -> {
                    // Opening tag: find '>' respecting quoted attribute values.
                    var j = i + 1
                    var quote = 0.toChar()
                    while (j < n) {
                        val ch = xml[j]
                        if (quote != 0.toChar()) {
                            if (ch == quote) quote = 0.toChar()
                        } else if (ch == '"' || ch == '\'') {
                            quote = ch
                        } else if (ch == '>') {
                            break
                        }
                        j++
                    }
                    if (j >= n) return null
                    var tagContent = xml.substring(i + 1, j)
                    if (tagContent.isEmpty()) return null
                    val selfClosing = tagContent.endsWith("/")
                    if (selfClosing) tagContent = tagContent.dropLast(1)
                    val nameToken = tagContent.trimStart().split(Regex("\\s+"), limit = 2).firstOrNull()
                        ?: return null
                    val local = localName(nameToken)
                    if (local.isEmpty()) return null
                    if (stack.size >= MAX_DEPTH) return null
                    nodeCount++
                    if (nodeCount > MAX_NODES) return null
                    val parent = stack.lastOrNull()
                    val node = Node(local, parent, nameToken, i, j + 1)
                    if (parent != null) {
                        parent.children += node
                    } else {
                        if (root != null) return null // multiple roots
                        root = node
                    }
                    if (!selfClosing) stack.addLast(node)
                    i = j + 1
                }
            }
        }
        return if (stack.isEmpty()) root else null
    }

    /** True when [xml] is a complete, well-formed multistatus document. */
    fun isMultistatus(xml: String): Boolean {
        val root = parseTree(xml) ?: return false
        return root.localName == "multistatus"
    }

    fun parse(xml: String): List<PropfindEntry> {
        val root = parseTree(xml) ?: return emptyList()
        if (root.localName != "multistatus") return emptyList()
        val entries = mutableListOf<PropfindEntry>()
        for (response in root.childrenNamed("response")) {
            val href = response.child("href")?.textValue() ?: continue
            if (href.isEmpty()) continue

            // Only propstat blocks whose <status> parses strictly as a 2xx
            // HTTP status line carry trustworthy values. Missing/malformed
            // statuses are ignored (never guessed as 200). A direct <prop>
            // without any propstat remains tolerated for minimal test fixtures.
            val propstatNodes = response.childrenNamed("propstat")
            val okPropBlocks = propstatNodes.mapNotNull { propstat ->
                val status = parseStatusLine(propstat.child("status")?.textValue()) ?: return@mapNotNull null
                if (status.first in 200..299) propstat.child("prop") else null
            }.ifEmpty {
                if (propstatNodes.isEmpty()) listOfNotNull(response.child("prop")) else emptyList()
            }

            var size: Long? = null
            var isCollection = false
            var modifiedRaw: String? = null
            var etagRaw: String? = null
            val checksumCandidates = mutableListOf<ServerChecksum>()
            var checksumMalformed = false
            for (prop in okPropBlocks) {
                prop.child("getcontentlength")?.textValue()?.toLongOrNull()?.let { if (size == null) size = it }
                val resType = prop.child("resourcetype")
                if (resType != null && resType.child("collection") != null) isCollection = true
                prop.child("getlastmodified")?.textValue()?.takeIf { it.isNotEmpty() }?.let {
                    if (modifiedRaw == null) modifiedRaw = it
                }
                prop.child("getetag")?.textValue()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    if (etagRaw == null) etagRaw = it
                }
                prop.child("getcontentmd5")?.textValue()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    val parsed = Checksum.parseContentMd5(raw)
                    if (parsed != null) checksumCandidates += parsed else checksumMalformed = true
                }
                for (tag in listOf("checksum", "digest")) {
                    prop.child(tag)?.textValue()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        val parsed = Checksum.parseChecksumProperty(raw)
                        if (parsed.isNotEmpty()) checksumCandidates += parsed else checksumMalformed = true
                    }
                }
            }
            entries += PropfindEntry(
                decodedPath = normalizeDecodedHref(href),
                size = size ?: -1L,
                lastModifiedEpochMs = modifiedRaw?.let { parseHttpDate(it) },
                isCollection = isCollection,
                etag = etagRaw,
                checksum = Checksum.preferred(checksumCandidates),
                checksumMalformed = checksumMalformed,
            )
        }
        return entries
    }

    /** Hrefs are percent-encoded; some servers send absolute URLs
     * ("https://host/dav/x") and some path-absolute hrefs carry a query.
     * Normalise all of them to a decoded path without query/fragment.
     */
    fun normalizeHref(href: String): String = normalizeDecodedHref(unescapeXml(href.trim()))

    private val STATUS_LINE_REGEX = Regex("""HTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE)

    /** Parses `HTTP/1.1 423 Locked` into (423, "Locked"); null when malformed. */
    private fun parseStatusLine(raw: String?): Pair<Int, String>? {
        val text = raw?.trim() ?: return null
        val match = STATUS_LINE_REGEX.find(text) ?: return null
        val code = match.groupValues[1].toIntOrNull() ?: return null
        val reason = text.substring(match.range.last + 1).trim()
        return code to reason
    }

    /**
     * Parses per-resource statuses from a 207 Multi-Status body used by
     * MOVE/DELETE/PUT (RFC 4918 §9.9 / §11).
     *
     * Strictness rules:
     * - A `<response>` without `<href>` or without any usable status is a
     *   failure (never counted as success).
     * - A present but malformed response-level or propstat `<status>` makes
     *   the whole document invalid (returns null) instead of falling through
     *   to a propstat.
     * - When propstat is used, every non-2xx status must be the tolerated 404
     *   (missing optional property); any 403/423/424/507/5xx fails the
     *   resource even if another propstat is 200, with combined reasons.
     */
    fun parseMultiStatusOutcome(xml: String): MultiStatusOutcome? {
        val root = parseTree(xml) ?: return null
        if (root.localName != "multistatus") return null
        var responseCount = 0
        var successCount = 0
        val failures = mutableListOf<MultiStatusFailure>()
        for (response in root.childrenNamed("response")) {
            responseCount++
            val href = response.child("href")?.textValue()?.takeIf { it.isNotEmpty() }
                ?.let { normalizeDecodedHref(it) }
            if (href == null) {
                failures += MultiStatusFailure("", 0, "missing href")
                continue
            }
            val responseStatusNode = response.child("status")
            if (responseStatusNode != null) {
                val responseStatus = parseStatusLine(responseStatusNode.textValue()) ?: return null
                val (code, reason) = responseStatus
                if (code in 200..299) {
                    successCount++
                } else {
                    failures += MultiStatusFailure(href, code, reason)
                }
                continue
            }
            val propstatNodes = response.childrenNamed("propstat")
            if (propstatNodes.isEmpty()) {
                failures += MultiStatusFailure(href, 0, "missing status")
                continue
            }
            val propstatStatuses = mutableListOf<Pair<Int, String>>()
            for (propstat in propstatNodes) {
                val statusNode = propstat.child("status")
                if (statusNode == null) {
                    propstatStatuses += 0 to "missing propstat status"
                    continue
                }
                val parsed = parseStatusLine(statusNode.textValue()) ?: return null
                propstatStatuses += parsed
            }
            val disallowed = propstatStatuses.filter { (code, _) ->
                code !in 200..299 && code != 404
            }
            when {
                disallowed.isNotEmpty() -> {
                    val code = disallowed.first().first
                    val combinedReason = if (disallowed.size == 1) {
                        disallowed.single().second
                    } else {
                        disallowed.joinToString("; ") { (c, reason) ->
                            if (c > 0) listOf(c.toString(), reason).filter { it.isNotBlank() }.joinToString(" ") else reason
                        }
                    }
                    failures += MultiStatusFailure(href, code, combinedReason)
                }
                propstatStatuses.any { it.first in 200..299 } -> successCount++
                else -> {
                    val (code, reason) = propstatStatuses.first()
                    failures += MultiStatusFailure(href, code, reason)
                }
            }
        }
        return MultiStatusOutcome(responseCount, successCount, failures)
    }

    private fun collectDescendants(node: Node, local: String, out: MutableList<Node>) {
        for (child in node.children) {
            if (child.localName == local) out += child
            collectDescendants(child, local, out)
        }
    }

    /**
     * Extracts capability-relevant properties from the root `<response>` of a
     * PROPFIND multistatus, preserving whether the root entry existed and why
     * properties were unusable. When [selfPath] is non-null the response
     * matching the decoded collection path (case-sensitive after `trimEnd('/')`)
     * is used.
     */
    fun parseRootCapabilityResult(xml: String, selfPath: String? = null): RootCapabilityResult {
        val root = parseTree(xml)
            ?: return RootCapabilityResult(
                false, false, null,
                "HTTP 207 response is not a WebDAV multistatus",
            )
        if (root.localName != "multistatus") {
            return RootCapabilityResult(
                false, false, null,
                "HTTP 207 response is not a WebDAV multistatus",
            )
        }
        val responses = root.childrenNamed("response")
        if (responses.isEmpty()) {
            return RootCapabilityResult(
                true, false, null,
                "multistatus has no root entry (no matching root entry)",
            )
        }
        val wanted = selfPath?.trimEnd('/')
        val response = if (wanted != null) {
            responses.firstOrNull { r ->
                val href = r.child("href")?.textValue() ?: return@firstOrNull false
                normalizeDecodedHref(href).trimEnd('/') == wanted
            }
        } else {
            responses.first()
        } ?: return RootCapabilityResult(
            true, false, null,
            "multistatus has no matching root entry (root entry missing)",
        )
        val href = response.child("href")?.textValue()?.takeIf { it.isNotEmpty() }
            ?.let { normalizeDecodedHref(it) }

        val responseStatusNode = response.child("status")
        if (responseStatusNode != null) {
            val status = parseStatusLine(responseStatusNode.textValue())
                ?: return RootCapabilityResult(
                    true, true, null,
                    "root entry has a malformed status line",
                )
            if (status.first !in 200..299) {
                val reason = status.second.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
                return RootCapabilityResult(
                    true, true, null,
                    "root entry found but all requested properties failed (HTTP ${status.first}$reason)",
                )
            }
        }

        val propstatNodes = response.childrenNamed("propstat")
        val okProps = mutableListOf<Node>()
        var firstFailure: Pair<Int, String>? = null
        var missingStatus = false
        if (propstatNodes.isEmpty()) {
            response.child("prop")?.let { okProps += it }
        } else {
            for (propstat in propstatNodes) {
                val statusNode = propstat.child("status")
                val statusText = statusNode?.textValue()
                if (statusNode == null || statusText == null) {
                    // Strict: a missing propstat status is not guessed as 200.
                    missingStatus = true
                    continue
                }
                val parsed = parseStatusLine(statusText) ?: return RootCapabilityResult(
                    true, true, null,
                    "root entry has a malformed propstat status line",
                )
                if (parsed.first in 200..299) {
                    propstat.child("prop")?.let { okProps += it }
                } else if (firstFailure == null) {
                    firstFailure = parsed
                }
            }
        }
        if (okProps.isEmpty()) {
            val diagnosis = when {
                firstFailure != null -> {
                    val reason = firstFailure.second.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
                    "root entry found but all requested properties failed (HTTP ${firstFailure.first}$reason)"
                }
                missingStatus -> "root entry found but a propstat is missing its status line"
                else -> "root entry found but no properties returned"
            }
            return RootCapabilityResult(true, true, null, diagnosis)
        }
        var isCollection = false
        var etag: String? = null
        val reports = LinkedHashSet<String>()
        var hasQuotaProps = false
        var quotaAvailable: Long? = null
        var quotaUsed: Long? = null
        var hasSupportedLockProp = false
        var hasLockDiscoveryProp = false
        val lockScopes = LinkedHashSet<String>()
        for (prop in okProps) {
            val resType = prop.child("resourcetype")
            if (resType != null && resType.child("collection") != null) isCollection = true
            prop.child("getetag")?.textValue()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (etag == null) etag = it
            }
            val reportSets = mutableListOf<Node>()
            prop.childrenNamed("supported-report-set").forEach { collectDescendants(it, "supported-report", reportSets) }
            for (supportedReport in reportSets) {
                val report = supportedReport.child("report") ?: continue
                for (reportType in report.children) {
                    if (reportType.localName.isNotEmpty()) reports += reportType.localName.lowercase(Locale.US)
                }
            }
            if (prop.child("quota-available-bytes") != null || prop.child("quota-used-bytes") != null) {
                hasQuotaProps = true
            }
            prop.child("quota-available-bytes")?.textValue()?.toLongOrNull()
                ?.takeIf { it >= 0L }?.let {
                    if (quotaAvailable == null) quotaAvailable = it
                }
            prop.child("quota-used-bytes")?.textValue()?.toLongOrNull()
                ?.takeIf { it >= 0L }?.let {
                    if (quotaUsed == null) quotaUsed = it
                }
            prop.child("supportedlock")?.let { supportedLock ->
                hasSupportedLockProp = true
                val entries = mutableListOf<Node>()
                collectDescendants(supportedLock, "lockentry", entries)
                for (entry in entries) {
                    val scopeNode = entry.child("lockscope")
                    val scope = scopeNode?.children?.firstOrNull {
                        it.localName == "exclusive" || it.localName == "shared"
                    }?.localName ?: continue
                    val lockTypeNode = entry.child("locktype")
                    val lockType = lockTypeNode?.children?.firstOrNull()?.localName ?: continue
                    if (lockType == "write") lockScopes += scope
                }
            }
            if (prop.child("lockdiscovery") != null) hasLockDiscoveryProp = true
        }
        // DAV-07 L2: strict fail-closed lock capability parsing using the
        // DavLock L1 bounded/namespace-aware parsers. Only the selected root
        // response is isolated (bounded slice preserving the root element's
        // namespace declarations) and handed to DavLock, so unrelated Depth-1
        // siblings, large listings or malformed sibling entries cannot degrade
        // the root result. Only booleans are surfaced; tokens/hrefs/active
        // locks are discarded.
        val rawHref = response.child("href")?.textValue()
        val isolatedRootResponse = isolateRootResponseDocument(xml, root, response)
        val strictSupportedLock = if (rawHref != null && isolatedRootResponse != null) {
            DavLock.parseSupportedLockFromMultistatus(isolatedRootResponse, rawHref)
        } else {
            null
        }
        val strictLockDiscovery = if (rawHref != null && isolatedRootResponse != null) {
            DavLock.parseLockDiscoveryFromMultistatus(isolatedRootResponse, rawHref)
        } else {
            null
        }
        val props = RootCapabilityProps(
            href = href,
            isCollection = isCollection,
            etag = etag,
            supportedReports = reports,
            hasQuotaProps = hasQuotaProps,
            quotaAvailableBytes = quotaAvailable,
            quotaUsedBytes = quotaUsed,
            hasSupportedLockProp = hasSupportedLockProp,
            supportedLockScopes = lockScopes,
            hasLockDiscoveryProp = hasLockDiscoveryProp,
            exclusiveWriteLockSupported = strictSupportedLock?.supportsExclusiveWrite == true,
            sharedWriteLockSupported = strictSupportedLock?.supportsSharedWrite == true,
            lockDiscoverySupported = strictLockDiscovery != null,
            supportedLockMalformed = hasSupportedLockProp && strictSupportedLock == null,
            lockDiscoveryMalformed = hasLockDiscoveryProp && strictLockDiscovery == null,
        )
        return RootCapabilityResult(true, true, props, null)
    }

    /**
     * Extracts capability-relevant properties from the root `<response>` of a
     * PROPFIND multistatus. Returns null when no matching root entry/props
     * exist or XML is malformed (use [parseRootCapabilityResult] to distinguish
     * missing root entries from failed root props).
     */
    fun parseRootCapabilityProps(xml: String, selfPath: String? = null): RootCapabilityProps? =
        parseRootCapabilityResult(xml, selfPath).props

    /**
     * Builds a small standalone multistatus document containing only [response]
     * (the selected root entry), reusing the parsed root element's exact
     * opening tag so namespace declarations and prefixes are preserved. The
     * construction is just bounded substring slicing of already-parsed nodes;
     * no additional scan of sibling entries is performed.
     */
    private fun isolateRootResponseDocument(xml: String, root: Node, response: Node): String? {
        if (root.rawEnd <= root.openEnd) return null
        if (response.rawEnd <= response.rawStart || response.openEnd > xml.length) return null
        if (root.rawStart < 0 || root.openEnd > xml.length || response.rawEnd > xml.length) return null
        val rootOpenTag = xml.substring(root.rawStart, root.openEnd)
        val responseXml = xml.substring(response.rawStart, response.rawEnd)
        return rootOpenTag + responseXml + "</" + root.rawName + ">"
    }

    /**
     * Text nodes are already XML-unescaped by the tree parser, so hrefs from
     * [parse] must not be unescaped a second time (a file literally named
     * `a&lt;b` would otherwise be decoded to `a<b`).
     */
    private fun normalizeDecodedHref(href: String): String {
        val cleaned = href.trim()
        val pathPart = if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            // Parse the raw (still percent-encoded) absolute URL — a URI
            // containing decoded spaces would be rejected as malformed.
            val rawPath = runCatching { URI(cleaned).rawPath }.getOrNull()
            if (rawPath.isNullOrEmpty()) "/" else rawPath
        } else {
            val cut = cleaned.indexOfFirst { it == '?' || it == '#' }
            if (cut >= 0) cleaned.substring(0, cut) else cleaned
        }
        return percentDecode(pathPart)
    }

    /**
     * Parses an HTTP-date (IMF-fixdate, obsolete RFC 850 or asctime per
     * RFC 9110 §5.6.7) with a literal `GMT`/`UTC` zone only; arbitrary zone
     * abbreviations are rejected. Also accepts the ISO-8601 UTC extension
     * `yyyy-MM-dd'T'HH:mm:ss'Z'` used by some WebDAV servers (documented
     * compatibility; no numeric offsets or other zones).
     */
    fun parseHttpDate(raw: String): Long? {
        val value = raw.trim().replace(Regex("\\s+"), " ")
        if (value.isEmpty()) return null
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEE, dd MMM yyyy HH:mm:ss 'UTC'",
            "EEEE, dd-MMM-yy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss 'UTC'",
            "EEE MMM d HH:mm:ss yyyy",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in formats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.isLenient = false
                fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
                val pos = java.text.ParsePosition(0)
                val millis = fmt.parse(value, pos)?.time
                if (millis != null && pos.index == value.length) return millis
            } catch (_: Exception) {
                // Try the next known format.
            }
        }
        return null
    }

    /** "%20" -> space etc. (hrefs are percent-encoded, never '+encoding'). */
    fun percentDecode(value: String): String = try {
        // URLDecoder would turn '+' into a space; in a path '+' is literal.
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        value
    }

    private val NUMERIC_ENTITY = Regex("&#(x?)([0-9a-fA-F]+);")

    fun unescapeXml(value: String): String {
        if ('&' !in value) return value
        var out = value
        if ("&#" in out) {
            out = NUMERIC_ENTITY.replace(out) { m ->
                val radix = if (m.groupValues[1].isEmpty()) 10 else 16
                val code = m.groupValues[2].toIntOrNull(radix)
                if (code != null && code in 1..0x10FFFF) {
                    String(Character.toChars(code))
                } else {
                    m.value
                }
            }
        }
        // &amp; last so "&amp;lt;" does not become "<".
        return out
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
