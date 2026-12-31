package com.webdavsync.sync

import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Common hash algorithms supported for WebDAV checksum properties/headers. */
enum class ChecksumAlgorithm(
    /** Lowercase RFC token used in `Digest`/`Want-Digest`/generic properties. */
    val id: String,
    /** JDK MessageDigest algorithm name. */
    val jcaName: String,
    /** Raw digest length in bytes. */
    val digestBytes: Int,
) {
    MD5("md5", "MD5", 16),
    SHA256("sha-256", "SHA-256", 32),
    SHA512("sha-512", "SHA-512", 64);

    val hexLength: Int get() = digestBytes * 2

    companion object {
        /** Maps RFC/common algorithm tokens; unknown/vendor tokens return null. */
        fun fromToken(raw: String?): ChecksumAlgorithm? {
            val token = raw?.trim()?.lowercase(Locale.US) ?: return null
            return when (token) {
                "md5" -> MD5
                "sha-256", "sha256" -> SHA256
                "sha-512", "sha512" -> SHA512
                else -> null
            }
        }
    }
}

/** Normalized checksum: algorithm + lowercase hex digest of the wire bytes. */
data class ServerChecksum(
    val algorithm: ChecksumAlgorithm,
    val hexDigest: String,
) {
    val displayName: String get() = algorithm.id
}

/**
 * Result of a checksum-aware conditional PUT. [success] false means an HTTP
 * 412 precondition failed (matching the legacy boolean API); other failures
 * still throw mapped IOExceptions.
 */
data class PutResult(
    val success: Boolean,
    val checksum: ServerChecksum? = null,
)

/**
 * Pure parsers/verifiers for common server checksum metadata (DAV-09):
 *
 * - `getcontentmd5` (base64 16-byte MD5 or lowercase/uppercase 32-char hex);
 * - RFC 3230 `Digest` response headers / `Want-Digest` request advertisement
 *   (`md5`, `sha-256`, `sha-512`; base64 or hex; comma-separated algorithm
 *   lists; optional quoting of digest values);
 * - generic `DAV:checksum` property values using the same `alg=digest` syntax.
 *
 * Vendor-specific Nextcloud/ownCloud checksum properties are intentionally not
 * parsed. Malformed/overlong/unsupported tokens are ignored; they never throw
 * and never weaken verification. `Want-Digest` asks only for safe common
 * algorithms. For encrypted rules, server checksums cover the on-wire
 * (ciphertext) bytes, matching the server's stored object.
 */
object Checksum {
    const val WANT_DIGEST = "sha-256, md5"

    const val MAX_HEADER_CHARS = 4096
    const val MAX_DIGEST_ITEMS = 16
    const val MAX_TOKEN_CHARS = 512
    const val MAX_DIGEST_VALUE_CHARS = 256
    private const val MAX_ALGORITHM_CHARS = 32

    private val HEX = Regex("^[0-9a-fA-F]+$")
    private val BASE64 = Regex("^[A-Za-z0-9+/]+={0,2}$")

    /** Parses `getcontentmd5` strictly; returns null for malformed/empty input. */
    fun parseContentMd5(raw: String?): ServerChecksum? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value.length > MAX_DIGEST_VALUE_CHARS) return null
        if (value.length == ChecksumAlgorithm.MD5.hexLength && value.matches(HEX)) {
            return ServerChecksum(ChecksumAlgorithm.MD5, value.lowercase(Locale.US))
        }
        return decodeBase64(ChecksumAlgorithm.MD5, value)
            ?.let { ServerChecksum(ChecksumAlgorithm.MD5, it) }
    }

    /** Parses one `Digest` header value or generic `checksum` property text. */
    fun parseDigestHeader(raw: String?): List<ServerChecksum> =
        if (raw == null) emptyList() else parseDigestHeaders(listOf(raw))

    /** Parses all `Digest` header values (including repeated HTTP headers). */
    fun parseDigestHeaders(values: List<String>): List<ServerChecksum> {
        val out = LinkedHashMap<ChecksumAlgorithm, ServerChecksum>()
        var items = 0
        for (raw in values) {
            if (raw.isEmpty() || raw.length > MAX_HEADER_CHARS) continue
            for (rawPart in raw.split(',')) {
                items++
                if (items > MAX_DIGEST_ITEMS) break
                val token = rawPart.trim()
                if (token.isEmpty() || token.length > MAX_TOKEN_CHARS) continue
                if (token.any { it.isISOControl() }) continue
                val eq = token.indexOf('=')
                if (eq <= 0) continue
                val algorithmToken = token.substring(0, eq).trim()
                if (algorithmToken.isEmpty() || algorithmToken.length > MAX_ALGORITHM_CHARS) continue
                val algorithm = ChecksumAlgorithm.fromToken(algorithmToken) ?: continue
                var digestValue = token.substring(eq + 1).trim()
                if (digestValue.length >= 2 && digestValue.startsWith("\"") && digestValue.endsWith("\"")) {
                    digestValue = digestValue.substring(1, digestValue.length - 1).trim()
                }
                val checksum = parseDigestValue(algorithm, digestValue) ?: continue
                if (algorithm !in out) out[algorithm] = checksum
            }
            if (items > MAX_DIGEST_ITEMS) break
        }
        return out.values.toList()
    }

    /** Alias for generic `DAV:checksum` property values (`alg=digest` list). */
    fun parseChecksumProperty(raw: String?): List<ServerChecksum> = parseDigestHeader(raw)

    /** Alias for one response `Digest` header; see [parseDigestHeader]. */
    fun parseResponseDigest(raw: String?): List<ServerChecksum> = parseDigestHeader(raw)

    /** Chooses the strongest available algorithm (SHA-512 > SHA-256 > MD5). */
    fun preferred(checksums: List<ServerChecksum>): ServerChecksum? {
        if (checksums.isEmpty()) return null
        return checksums.firstOrNull { it.algorithm == ChecksumAlgorithm.SHA512 }
            ?: checksums.firstOrNull { it.algorithm == ChecksumAlgorithm.SHA256 }
            ?: checksums.firstOrNull { it.algorithm == ChecksumAlgorithm.MD5 }
    }

    /** Combines multiple checksum sources and returns the preferred valid one. */
    fun preferredOf(vararg checksums: ServerChecksum?): ServerChecksum? =
        preferred(checksums.filterNotNull())

    /** Normalizes/validates a checksum; null when the hex digest is malformed. */
    fun normalize(raw: ServerChecksum?): ServerChecksum? {
        if (raw == null) return null
        val hex = raw.hexDigest.trim()
        if (hex.length != raw.algorithm.hexLength || !hex.matches(HEX)) return null
        return ServerChecksum(raw.algorithm, hex.lowercase(Locale.US))
    }

    /** One-shot verification of [bytes] against [checksum] in constant time. */
    fun verify(bytes: ByteArray, checksum: ServerChecksum): Boolean {
        val normalized = normalize(checksum) ?: return false
        val digest = MessageDigest.getInstance(normalized.algorithm.jcaName).digest(bytes)
        return MessageDigest.isEqual(digest, hexToBytes(normalized.hexDigest))
    }

    /** Streaming verification of [input] (does not close it). */
    fun verify(
        input: InputStream,
        checksum: ServerChecksum,
        onRead: () -> Unit = {},
    ): Boolean {
        val normalized = normalize(checksum) ?: return false
        val digest = digestBytes(normalized.algorithm, input, onRead) ?: return false
        return MessageDigest.isEqual(digest, hexToBytes(normalized.hexDigest))
    }

    /** Streaming lowercase hex digest of [input] (does not close it). */
    fun digestHex(
        algorithm: ChecksumAlgorithm,
        input: InputStream,
        onRead: () -> Unit = {},
    ): String? {
        val digest = digestBytes(algorithm, input, onRead) ?: return null
        return ContentHash.hex(digest)
    }

    private fun digestBytes(
        algorithm: ChecksumAlgorithm,
        input: InputStream,
        onRead: () -> Unit,
    ): ByteArray? {
        return try {
            val md = MessageDigest.getInstance(algorithm.jcaName)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                onRead()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) md.update(buffer, 0, n)
            }
            md.digest()
        } catch (_: Exception) {
            null
        }
    }

    private fun parseDigestValue(algorithm: ChecksumAlgorithm, value: String): ServerChecksum? {
        if (value.isEmpty() || value.length > MAX_DIGEST_VALUE_CHARS) return null
        if (value.any { it.isISOControl() || it.isWhitespace() || it == '"' }) return null
        if (value.length == algorithm.hexLength && value.matches(HEX)) {
            return ServerChecksum(algorithm, value.lowercase(Locale.US))
        }
        val hex = decodeBase64(algorithm, value) ?: return null
        return ServerChecksum(algorithm, hex)
    }

    private fun decodeBase64(algorithm: ChecksumAlgorithm, value: String): String? {
        if (!value.matches(BASE64)) return null
        if ('=' in value && value.length % 4 != 0) return null
        if (value.length % 4 == 1) return null
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != algorithm.digestBytes) return null
        return ContentHash.hex(bytes)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
        }
        return out
    }

    /**
     * Incremental SHA-256/MD5/SHA-512 digests over bytes actually written to
     * the wire (plain upload streams). Avoids re-reading a local file after PUT.
     */
    class DigestSet {
        private val md5 = MessageDigest.getInstance("MD5")
        private val sha256 = MessageDigest.getInstance("SHA-256")
        private val sha512 = MessageDigest.getInstance("SHA-512")
        private var completed = false
        private var md5Hex: String? = null
        private var sha256Hex: String? = null
        private var sha512Hex: String? = null

        /** Clears accumulated digests for a replayed request body attempt. */
        fun reset() {
            md5.reset()
            sha256.reset()
            sha512.reset()
            completed = false
            md5Hex = null
            sha256Hex = null
            sha512Hex = null
        }

        fun update(buffer: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            md5.update(buffer, offset, length)
            sha256.update(buffer, offset, length)
            sha512.update(buffer, offset, length)
        }

        /** Marks the whole body as fully written and caches the final digests. */
        fun complete() {
            if (completed) return
            md5Hex = ContentHash.hex(md5.digest())
            sha256Hex = ContentHash.hex(sha256.digest())
            sha512Hex = ContentHash.hex(sha512.digest())
            completed = true
        }

        fun hex(algorithm: ChecksumAlgorithm): String? {
            if (!completed) return null
            return when (algorithm) {
                ChecksumAlgorithm.MD5 -> md5Hex
                ChecksumAlgorithm.SHA256 -> sha256Hex
                ChecksumAlgorithm.SHA512 -> sha512Hex
            }
        }

        fun checksum(algorithm: ChecksumAlgorithm): ServerChecksum? =
            hex(algorithm)?.let { ServerChecksum(algorithm, it) }
    }
}
