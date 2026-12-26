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
) {
    val isDirectory: Boolean get() = isCollection
    val fileName: String get() = decodedPath.trimEnd('/').substringAfterLast('/')
}

/**
 * Minimal PROPFIND multistatus parser. Deliberately regex-based and free of
 * Android APIs so it is unit-testable on the JVM; servers use the standard
 * `D:`-prefixed multistatus (RFC 4918), and any prefix is accepted here.
 *
 * Callers must reject non-multistatus bodies: [isMultistatus] exists for
 * that. Returning an empty list for garbage would make the sync engine
 * believe the remote folder is empty and re-upload/overwrite files.
 */
object PropfindParser {

    private fun blocks(xml: String, local: String): List<String> {
        val regex = Regex(
            "<(?:[^\\s>/]+:)?$local\\b[^>]*>(.*?)</(?:[^\\s>/]+:)?$local\\s*>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        return regex.findAll(xml).map { it.groupValues[1] }.toList()
    }

    private fun firstText(block: String, local: String): String? =
        blocks(block, local).firstOrNull()?.trim()

    /** True when [xml] contains a multistatus root element (any namespace prefix). */
    fun isMultistatus(xml: String): Boolean =
        Regex("<(?:[^\\s>/]+:)?multistatus\\b", RegexOption.IGNORE_CASE).containsMatchIn(xml)

    fun parse(xml: String): List<PropfindEntry> {
        val entries = mutableListOf<PropfindEntry>()
        for (response in blocks(xml, "response")) {
            val href = firstText(response, "href") ?: continue
            // Empty <getcontentlength></getcontentlength> is unknown, not 0.
            val size = firstText(response, "getcontentlength")?.toLongOrNull() ?: -1L
            val modifiedRaw = firstText(response, "getlastmodified")
            val resourceType = firstText(response, "resourcetype") ?: ""
            val isCollection = resourceType.contains("collection", ignoreCase = true)
            entries += PropfindEntry(
                decodedPath = normalizeHref(href.trim()),
                size = size,
                lastModifiedEpochMs = modifiedRaw?.let { parseHttpDate(it) },
                isCollection = isCollection,
            )
        }
        return entries
    }

    /**
     * Hrefs are percent-encoded; some servers send absolute URLs
     * ("https://host/dav/x"). Normalise both to a decoded path so the
     * engine can compare against its own decoded collection path.
     */
    fun normalizeHref(href: String): String {
        val cleaned = unescapeXml(href.trim())
        // Parse the raw (still percent-encoded) absolute URL first — a URI
        // containing decoded spaces would be rejected as malformed.
        val pathPart = if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            val rawPath = runCatching { URI(cleaned).rawPath }.getOrNull()
            if (rawPath.isNullOrEmpty()) "/" else rawPath
        } else {
            cleaned
        }
        return percentDecode(pathPart)
    }

    fun parseHttpDate(raw: String): Long? {
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in formats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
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

    fun unescapeXml(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}
