package com.webdavsync.sync

/** Pure URL/path helpers for WebDAV (unit-testable on the JVM). */
object WebDavPaths {

    /**
     * " /a//b/ " -> "a/b"; "" and "/" -> "". Dot segments and any ".."
     * traversal segments are dropped (never sent to the server or used as
     * local directory names).
     */
    fun normalizeRemotePath(path: String): String =
        path.trim().split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")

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
                out.append('%').append(String.format("%02X", c))
            }
        }
        return out.toString()
    }

    fun encodePath(path: String): String =
        normalizeRemotePath(path).split('/').filter { it.isNotEmpty() }
            .joinToString("/") { encodeSegment(it) }

    fun joinUrl(baseUrl: String, remotePath: String): String {
        val base = baseUrl.trim().trimEnd('/')
        val encoded = encodePath(remotePath)
        return if (encoded.isEmpty()) base else "$base/$encoded"
    }

    /** On the wire, encrypted files gain a `.enc` suffix. */
    fun remoteFileName(logicalName: String, encrypted: Boolean): String =
        if (encrypted) "$logicalName.enc" else logicalName

    /** Inverse of [remoteFileName]: strip `.enc` when encryption is on. */
    fun logicalFileName(remoteName: String, encrypted: Boolean): String =
        if (encrypted && remoteName.endsWith(".enc")) remoteName.dropLast(4) else remoteName
}
