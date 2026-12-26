package com.webdavsync.ui

import com.webdavsync.sync.PropfindEntry
import com.webdavsync.sync.WebDavPaths

/**
 * Pure presentation/validation helpers for the remote-folder picker
 * (unit-testable on the JVM). Paths are relative to the WebDAV Base URL;
 * "" means the account root.
 */
object RemoteFolderUi {

    /** Breadcrumb entries (label -> relative path), starting at the account root. */
    fun breadcrumbs(path: String, rootLabel: String = "Root"): List<Pair<String, String>> {
        val normalized = WebDavPaths.normalizeRelativePath(path)
        val out = mutableListOf(rootLabel to "")
        var cumulative = ""
        normalized.split('/').filter { it.isNotEmpty() }.forEach { segment ->
            cumulative = if (cumulative.isEmpty()) segment else "$cumulative/$segment"
            out += segment to cumulative
        }
        return out
    }

    /** Parent of [path], or null when [path] is already the root. */
    fun parent(path: String): String? {
        val normalized = WebDavPaths.normalizeRelativePath(path)
        if (normalized.isEmpty()) return null
        return normalized.substringBeforeLast('/', "")
    }

    /**
     * Path of a new subfolder named [name] under [parent]. Rejects blank or
     * surrounding-whitespace names, path separators, control characters and
     * "." / ".." (the server path is created with MKCOL).
     */
    fun newFolderPath(parent: String, name: String): String? {
        if (name.isEmpty() || name != name.trim()) return null
        if (name == "." || name == "..") return null
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        val parentPath = WebDavPaths.normalizeRelativePath(parent)
        return if (parentPath.isEmpty()) name else "$parentPath/$name"
    }

    /**
     * Direct subfolders from a Depth-1 PROPFIND result: collections only, the
     * folder itself excluded, optional case-insensitive search, de-duplicated
     * and sorted. Server-provided names keep their exact whitespace.
     */
    fun subdirectories(
        entries: List<PropfindEntry>,
        currentServerPath: String,
        query: String = "",
    ): List<PropfindEntry> {
        val self = currentServerPath.trimEnd('/')
        val q = query.trim()
        return entries.asSequence()
            .filter { it.isCollection }
            .filter { it.decodedPath.trimEnd('/') != self }
            .filter { q.isEmpty() || it.fileName.contains(q, ignoreCase = true) }
            .distinctBy { it.fileName }
            .sortedBy { it.fileName.lowercase() }
            .toList()
    }
}
