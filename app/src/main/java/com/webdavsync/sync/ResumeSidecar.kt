package com.webdavsync.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM codec and digest/HMAC helpers for cross-run download resume
 * sidecars (SYNC-03).
 *
 * A v2 sidecar never stores plaintext file/folder names or secrets. It binds
 * the strong ETag (base64url), encryption flag, expected total wire size, the
 * exact received wire-byte count, a SHA-256 digest of exactly those
 * [Metadata.receivedBytes] partial wire (ciphertext for encrypted rules) bytes,
 * and an opaque 128-bit file-identity hash (the resume key already present in
 * the temp/sidecar file names) under an HMAC-SHA256 tag keyed by a
 * device-local secret. Forged/mutated metadata, tags, digests or a moved
 * sidecar/temp pair from another file fail verification; legacy v1 sidecars
 * and unknown versions are rejected fail-safe.
 *
 * The on-disk format is deterministic ASCII with a bounded size:
 * ```
 * WDS-RESUME-SIDECAR
 * v=2
 * size=<expected wire size>
 * recv=<received prefix size>
 * etag=<base64url(strong ETag UTF-8)>
 * enc=<0|1>
 * sha=<64 lowercase hex SHA-256 of the received wire prefix>
 * bind=<32 lowercase hex resume key>
 * mac=<64 lowercase hex HMAC-SHA256>
 * ```
 */
object ResumeSidecar {
    const val MAGIC = "WDS-RESUME-SIDECAR"
    const val VERSION = 2
    /** Hard cap for the entire sidecar payload. */
    const val MAX_BYTES = 2048
    const val KEY_BYTES = 32
    const val MAX_ETAG_BYTES = 512
    const val MAX_EXPECTED_SIZE_BYTES = 8L * 1024 * 1024 * 1024
    const val SHA256_HEX_LENGTH = 64
    const val MAC_HEX_LENGTH = 64
    const val BINDING_HEX_LENGTH = 32
    const val SHA256_EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private const val DOMAIN = "wds-resume-sidecar-v2"
    private const val LINE_COUNT = 9
    private const val MAX_LONG_DIGITS = 19
    private const val DIGEST_BUFFER_SIZE = 64 * 1024

    /** Sidecar metadata covered by the HMAC tag. */
    data class Metadata(
        val expectedSize: Long,
        val receivedBytes: Long,
        val etag: String,
        val encrypted: Boolean,
        val sha256: String,
        val bindingId: String,
    )

    sealed interface DecodeResult {
        data class Valid(val metadata: Metadata) : DecodeResult
        data class Invalid(val reason: String) : DecodeResult
    }

    fun isValidKey(key: ByteArray?): Boolean = key != null && key.size == KEY_BYTES

    /**
     * Encodes [metadata] with an HMAC tag using [key]. Returns null when the
     * metadata or key is invalid or the encoded payload would exceed
     * [MAX_BYTES]. Never contains plaintext names/content; deterministic.
     */
    fun encode(metadata: Metadata, key: ByteArray): ByteArray? {
        if (!isValidKey(key) || !isValidMetadata(metadata)) return null
        return try {
            val encodedEtag = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(metadata.etag.toByteArray(StandardCharsets.UTF_8))
            val mac = hmacHex(canonicalBytes(metadata), key) ?: return null
            val text = buildString {
                append(MAGIC).append('\n')
                append("v=").append(VERSION).append('\n')
                append("size=").append(metadata.expectedSize).append('\n')
                append("recv=").append(metadata.receivedBytes).append('\n')
                append("etag=").append(encodedEtag).append('\n')
                append("enc=").append(if (metadata.encrypted) 1 else 0).append('\n')
                append("sha=").append(metadata.sha256).append('\n')
                append("bind=").append(metadata.bindingId).append('\n')
                append("mac=").append(mac).append('\n')
            }
            val bytes = text.toByteArray(StandardCharsets.US_ASCII)
            bytes.takeIf { it.size <= MAX_BYTES }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Strict bounded decoder. Rejects empty/oversized/truncated/control-byte
     * payloads, unknown/legacy versions, missing/duplicate/reordered/unknown
     * fields, invalid encodings, inconsistent receive/size bounds, missing or
     * wrong-length keys, and HMAC mismatches. Never throws for untrusted input.
     */
    fun decode(bytes: ByteArray, key: ByteArray?): DecodeResult {
        return try {
            if (bytes.isEmpty()) return DecodeResult.Invalid("empty")
            if (bytes.size > MAX_BYTES) return DecodeResult.Invalid("oversized")
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                if (v != '\n'.code && (v < 0x20 || v > 0x7E)) {
                    return DecodeResult.Invalid("control or non-ascii byte")
                }
            }
            if (bytes[bytes.size - 1] != '\n'.code.toByte()) {
                return DecodeResult.Invalid("truncated")
            }
            val text = String(bytes, StandardCharsets.US_ASCII)
            val lines = text.substring(0, text.length - 1).split('\n')
            if (lines.size != LINE_COUNT) return DecodeResult.Invalid("field count")
            if (lines[0] != MAGIC) return DecodeResult.Invalid("magic")
            if (!lines[1].startsWith("v=")) return DecodeResult.Invalid("version")
            if (lines[1] != "v=$VERSION") return DecodeResult.Invalid("unsupported version")

            val expectedSize = parseNonNegativeLong(prefixValue(lines[2], "size="))
                ?: return DecodeResult.Invalid("size")
            val receivedBytes = parseNonNegativeLong(prefixValue(lines[3], "recv="))
                ?: return DecodeResult.Invalid("recv")
            val encodedEtag = prefixValue(lines[4], "etag=")
                ?: return DecodeResult.Invalid("etag")
            val etag = decodeEtag(encodedEtag) ?: return DecodeResult.Invalid("etag")
            val encText = prefixValue(lines[5], "enc=")
            val encrypted = when (encText) {
                "0" -> false
                "1" -> true
                else -> return DecodeResult.Invalid("enc")
            }
            val sha = prefixValue(lines[6], "sha=")
                ?: return DecodeResult.Invalid("sha")
            if (!isLowerHex(sha, SHA256_HEX_LENGTH)) return DecodeResult.Invalid("sha")
            val binding = prefixValue(lines[7], "bind=")
                ?: return DecodeResult.Invalid("bind")
            if (!isLowerHex(binding, BINDING_HEX_LENGTH)) return DecodeResult.Invalid("bind")
            val mac = prefixValue(lines[8], "mac=")
                ?: return DecodeResult.Invalid("mac")
            if (!isLowerHex(mac, MAC_HEX_LENGTH)) return DecodeResult.Invalid("mac")

            val metadata = Metadata(
                expectedSize = expectedSize,
                receivedBytes = receivedBytes,
                etag = etag,
                encrypted = encrypted,
                sha256 = sha,
                bindingId = binding,
            )
            if (!isValidMetadata(metadata)) return DecodeResult.Invalid("metadata")
            if (key == null) return DecodeResult.Invalid("key unavailable")
            if (!isValidKey(key)) return DecodeResult.Invalid("invalid key")
            val expectedMac = hmacHex(canonicalBytes(metadata), key)
                ?: return DecodeResult.Invalid("mac")
            if (!constantTimeEqualsHex(mac, expectedMac)) return DecodeResult.Invalid("mac")
            DecodeResult.Valid(metadata)
        } catch (_: Exception) {
            DecodeResult.Invalid("malformed")
        }
    }

    /** Constant-time comparison for fixed-length lowercase hex strings. */
    fun constantTimeEqualsHex(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        val left = a.toByteArray(StandardCharsets.US_ASCII)
        val right = b.toByteArray(StandardCharsets.US_ASCII)
        return MessageDigest.isEqual(left, right)
    }

    /** Constant-time check that [expectedHex] equals the lower-case SHA-256 [actualHex]. */
    fun sha256Matches(expectedHex: String, actualHex: String): Boolean {
        if (!isLowerHex(expectedHex, SHA256_HEX_LENGTH)) return false
        if (!isLowerHex(actualHex, SHA256_HEX_LENGTH)) return false
        return constantTimeEqualsHex(expectedHex, actualHex)
    }

    fun sha256Hex(bytes: ByteArray): String =
        toHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * Incremental SHA-256 over a byte stream. Used to verify an existing
     * partial temp before any append/splice and to compute sidecar updates
     * while streaming. Memory use is bounded by the read buffer; [maxBytes]
     * fails closed when the stream is longer than the sidecar's received count.
     */
    class DigestAccumulator private constructor(
        private val digest: MessageDigest,
        var bytesRead: Long = 0L,
    ) {
        fun update(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset) {
            if (length <= 0) return
            digest.update(buffer, offset, length)
            bytesRead += length
        }

        /** Snapshot hex digest without consuming this accumulator; null if clone is unsupported. */
        fun snapshotHex(): String? = try {
            val copy = digest.clone() as? MessageDigest ?: return null
            toHexLower(copy.digest())
        } catch (_: Exception) {
            null
        }

        companion object {
            fun empty(): DigestAccumulator =
                DigestAccumulator(MessageDigest.getInstance("SHA-256"))

            @Throws(IOException::class)
            fun read(
                input: InputStream,
                maxBytes: Long = Long.MAX_VALUE,
                bufferSize: Int = DIGEST_BUFFER_SIZE,
                onRead: () -> Unit = {},
            ): DigestAccumulator {
                require(maxBytes >= 0L) { "maxBytes must be >= 0" }
                val accumulator = empty()
                val buffer = ByteArray(bufferSize.coerceIn(1, 256 * 1024))
                while (true) {
                    onRead()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    if (n > maxBytes - accumulator.bytesRead) {
                        throw IOException("stream exceeds resume digest bound ($maxBytes bytes)")
                    }
                    accumulator.update(buffer, 0, n)
                }
                return accumulator
            }
        }
    }

    private fun isValidMetadata(metadata: Metadata): Boolean {
        if (metadata.expectedSize < 0L || metadata.expectedSize > MAX_EXPECTED_SIZE_BYTES) return false
        if (metadata.receivedBytes < 0L || metadata.receivedBytes > metadata.expectedSize) return false
        val etagBytes = try {
            metadata.etag.toByteArray(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        if (etagBytes.isEmpty() || etagBytes.size > MAX_ETAG_BYTES) return false
        if (!isStrictUtf8(etagBytes, metadata.etag)) return false
        if (metadata.etag.any { it.code < 0x20 || it.code == 0x7F }) return false
        if (!isLowerHex(metadata.sha256, SHA256_HEX_LENGTH)) return false
        if (!isLowerHex(metadata.bindingId, BINDING_HEX_LENGTH)) return false
        return true
    }

    private fun canonicalBytes(metadata: Metadata): ByteArray {
        val out = ByteArrayOutputStream()
        fun ascii(value: String) {
            out.write(value.toByteArray(StandardCharsets.US_ASCII))
        }
        ascii("$DOMAIN\n")
        ascii("v=$VERSION\n")
        ascii("size=${metadata.expectedSize}\n")
        ascii("recv=${metadata.receivedBytes}\n")
        val etagBytes = metadata.etag.toByteArray(StandardCharsets.UTF_8)
        ascii("etag=${etagBytes.size}:")
        out.write(etagBytes)
        out.write('\n'.code)
        ascii("enc=${if (metadata.encrypted) 1 else 0}\n")
        ascii("sha=${metadata.sha256}\n")
        ascii("bind=${metadata.bindingId}\n")
        return out.toByteArray()
    }

    private fun hmacHex(message: ByteArray, key: ByteArray): String? = try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        toHexLower(mac.doFinal(message))
    } catch (_: Exception) {
        null
    }

    private fun prefixValue(line: String, prefix: String): String? =
        if (line.startsWith(prefix)) line.substring(prefix.length) else null

    private fun parseNonNegativeLong(text: String?): Long? {
        if (text.isNullOrEmpty()) return null
        if (text.length > MAX_LONG_DIGITS) return null
        if (text.length > 1 && text[0] == '0') return null
        if (!text.all { it in '0'..'9' }) return null
        return text.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun decodeEtag(encoded: String): String? {
        if (encoded.isEmpty() || encoded.length > ((MAX_ETAG_BYTES + 2) / 3) * 4) return null
        if (!encoded.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        val bytes = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > MAX_ETAG_BYTES) return null
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            return null
        }
        if (text.isEmpty() || text.any { it.code < 0x20 || it.code == 0x7F }) return null
        val canonical = try {
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(text.toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        return text.takeIf { canonical == encoded }
    }

    private fun isStrictUtf8(bytes: ByteArray, expected: String): Boolean = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString() == expected
    } catch (_: Exception) {
        false
    }

    private fun isLowerHex(text: String, length: Int): Boolean =
        text.length == length && text.all { it in '0'..'9' || it in 'a'..'f' }

    private fun toHexLower(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}
