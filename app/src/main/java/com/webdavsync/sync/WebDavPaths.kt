package com.webdavsync.sync

/** Pure URL/path helpers for WebDAV (unit-testable on the JVM). */
object WebDavPaths {

    /**
     * Normalises a user-entered remote directory: trims surrounding
     * whitespace/slashes, drops empty, "." and ".." segments.
     */
    fun normalizeRemotePath(path: String): String = normalizeRelativePath(path.trim())

    /**
     * Normalises a path made of real file/folder names (derived locally or
     * from a server listing). Segment contents are NEVER trimmed — names
     * with leading/trailing spaces are valid on Nextcloud and some Android
     * storage providers. Only empty, "." and ".." segments are dropped.
     */
    fun normalizeRelativePath(path: String): String =
        path.split('/')
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")

    /** Joins path parts preserving segment whitespace (dedups/cleans separators). */
    fun joinRelativePath(vararg parts: String): String =
        normalizeRelativePath(parts.joinToString("/"))

    private val HEX = "0123456789ABCDEF".toCharArray()

    /** Percent-encode one path segment (UTF-8); unreserved chars pass through. */
    fun encodeSegment(segment: String): String {
        val out = StringBuilder()
        for (byte in segment.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~'
            ) {
                out.append(ch)
            } else {
                out.append('%').append(HEX[c ushr 4]).append(HEX[c and 0x0F])
            }
        }
        return out.toString()
    }

    /** Encodes a relative path without touching segment whitespace. */
    fun encodePath(path: String): String =
        normalizeRelativePath(path).split('/').filter { it.isNotEmpty() }
            .joinToString("/") { encodeSegment(it) }

    fun joinUrl(baseUrl: String, remotePath: String): String {
        val base = baseUrl.trim().trimEnd('/')
        val encoded = encodePath(remotePath)
        return if (encoded.isEmpty()) base else "$base/$encoded"
    }

    /** On the wire, encrypted files gain a `.enc` suffix (files only — never folders). */
    fun remoteFileName(logicalName: String, encrypted: Boolean): String =
        if (encrypted) "$logicalName.enc" else logicalName

    /** Inverse of [remoteFileName]: strip `.enc` when encryption is on. */
    fun logicalFileName(remoteName: String, encrypted: Boolean): String =
        if (encrypted && remoteName.endsWith(".enc")) remoteName.dropLast(4) else remoteName
}
