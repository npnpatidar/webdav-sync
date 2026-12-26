package com.webdavsync.sync

/**
 * Pure extension include/exclude logic (unit-testable on the JVM).
 *
 * Rules: extensions are case-insensitive and the leading dot is optional.
 * An empty include list means "all file types". Excludes always win, which
 * is what lets one local folder feed several rules: e.g. rule A includes
 * [jpg, png] -> remote /photos while rule B includes [pdf] -> /docs.
 */
object ExtensionFilter {

    fun normalizeExtension(raw: String): String? {
        val cleaned = raw.trim().lowercase().removePrefix(".")
        if (cleaned.isEmpty()) return null
        // Reject anything that cannot be a plain extension (paths, globs).
        if (cleaned.any { it == '/' || it == '*' || it == ' ' || it == '\\' }) return null
        return cleaned
    }

    fun parseExtensionList(csv: String): List<String> =
        csv.split(',', ';', ' ', '\n')
            .mapNotNull { normalizeExtension(it) }
            .distinct()

    fun extensionOf(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        // Dotfiles (".gitignore") and trailing dots have no extension.
        if (dot <= 0 || dot == base.length - 1) return ""
        return base.substring(dot + 1).lowercase()
    }

    fun matches(fileName: String, include: List<String>, exclude: List<String>): Boolean {
        val ext = extensionOf(fileName)
        if (ext.isNotEmpty() && exclude.any { normalizeExtension(it) == ext }) return false
        if (ext.isEmpty()) return include.isEmpty() || include.any { normalizeExtension(it).isNullOrEmpty() }
        return include.isEmpty() || include.any { normalizeExtension(it) == ext }
    }
}
