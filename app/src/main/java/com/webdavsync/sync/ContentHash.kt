package com.webdavsync.sync

import java.io.InputStream
import java.security.MessageDigest

/** Streaming SHA-256 hex digest helpers (pure JVM, unit-testable). */
object ContentHash {

    private const val BUFFER_SIZE = 64 * 1024

    /** Lowercase SHA-256 hex digest of all bytes from [input] (does not close it). */
    fun sha256(input: InputStream, onRead: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            onRead()
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) digest.update(buffer, 0, n)
        }
        return hex(digest.digest())
    }

    internal fun hex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}
