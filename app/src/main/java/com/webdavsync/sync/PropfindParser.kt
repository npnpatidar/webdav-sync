package com.webdavsync.sync

import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale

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

    private class Node(val localName: String, val parent: Node?) {
        val children = ArrayList<Node>(4)
        val text = StringBuilder()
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
                    val node = Node(local, parent)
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

            // Only 200-status propstat blocks carry trustworthy values. Some
            // minimal/non-standard servers omit <status>; treat a missing
            // status as OK, but never a present non-200 status (e.g. 404).
            val okPropBlocks = response.childrenNamed("propstat").mapNotNull { propstat ->
                val statusNode = propstat.child("status")
                val status = statusNode?.textValue()
                if (statusNode == null || status == null || status.contains(" 200 ")) {
                    propstat.child("prop")
                } else {
                    null
                }
            }.ifEmpty {
                // Tolerant fallback for servers that omit propstat (non-standard).
                if (response.childrenNamed("propstat").isEmpty()) {
                    listOfNotNull(response.child("prop"))
                } else {
                    emptyList()
                }
            }

            var size: Long? = null
            var isCollection = false
            var modifiedRaw: String? = null
            var etagRaw: String? = null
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
            }
            entries += PropfindEntry(
                decodedPath = normalizeDecodedHref(href),
                size = size ?: -1L,
                lastModifiedEpochMs = modifiedRaw?.let { parseHttpDate(it) },
                isCollection = isCollection,
                etag = etagRaw,
            )
        }
        return entries
    }

    /**
     * Hrefs are percent-encoded; some servers send absolute URLs
     * ("https://host/dav/x") and some path-absolute hrefs carry a query.
     * Normalise all of them to a decoded path without query/fragment.
     */
    fun normalizeHref(href: String): String = normalizeDecodedHref(unescapeXml(href.trim()))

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

    fun parseHttpDate(raw: String): Long? {
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
        )
        for (pattern in formats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.isLenient = false
                fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
                return fmt.parse(raw.trim())?.time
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
