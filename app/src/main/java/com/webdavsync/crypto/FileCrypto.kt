package com.webdavsync.crypto

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Policy for new encryption passphrases (pure, unit-testable). A per-file
 * PBKDF2 key is only as strong as the passphrase: a 1–2 character passphrase
 * is trivially brute-forced offline by whoever holds the ciphertext.
 * Existing stored passphrases are not re-validated; the rule applies when a
 * new passphrase is entered.
 */
object PassphrasePolicy {
    const val MIN_LENGTH = 12

    /** Null when acceptable, otherwise an error message for the user. */
    fun validate(passphrase: String): String? {
        if (passphrase.isBlank()) return "Enter an encryption passphrase."
        if (passphrase.length < MIN_LENGTH) {
            return "Use at least $MIN_LENGTH characters — longer is much safer."
        }
        if (passphrase.toSet().size < 3) {
            return "Passphrase is too repetitive — use a mix of characters or a long phrase."
        }
        return null
    }
}

/**
 * Optional per-rule client-side file encryption (WDS3, with legacy WDS2
 * decryption). Pure JVM (javax.crypto), so the round-trip is unit-testable.
 *
 * Chunked format — deliberately NOT one whole-file GCM operation: Android's
 * Conscrypt AEAD may buffer input until doFinal(), and CipherInputStream
 * swallows tag failures as EOF. Each 64 KiB chunk is encrypted/decrypted
 * with its own GCM tag via doFinal(), and plaintext is written only after
 * that chunk's tag verifies.
 *
 * WDS3 layout: `WDS3` (4) || iterations uint32BE (4) || salt (16) ||
 * baseNonce (8) || chunks... || terminal chunk. (32-byte header.)
 * Legacy WDS2 layout: `WDS2` (4) || salt (16) || baseNonce (8) || chunks...
 * (28-byte header, fixed 120_000 iterations). New files are always WDS3
 * with 600_000 iterations (OWASP current guidance for PBKDF2-HMAC-SHA256).
 * The iteration count is authenticated indirectly (it derives the key and
 * is fixed per file), and the magic + header sizes frame every chunk.
 * Chunk i: uint32BE(cipherLen) || ciphertext || tag(16 B), where
 * cipherLen = plainLen + 16, nonce = baseNonce || uint32BE(i),
 * AAD = magic (4) || uint64BE(i) || plainLen u64 || isLast(0/1).
 * Data chunks are never empty; the terminal chunk has plainLen 0 and
 * isLast=1. EOF before the terminal chunk or trailing bytes after it are
 * errors. Key = PBKDF2-HMAC-SHA256(passphrase, salt, iterations, 256 bit).
 */
object FileCrypto {

    private val MAGIC_V3 = byteArrayOf('W'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), '3'.code.toByte())
    internal val MAGIC_V2 = byteArrayOf('W'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte())
    const val ITERATIONS = 600_000
    internal const val LEGACY_V2_ITERATIONS = 120_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 5_000_000
    private const val SALT_LEN = 16
    private const val BASE_NONCE_LEN = 8
    private const val V2_HEADER_LEN = 4 + SALT_LEN + BASE_NONCE_LEN
    private const val V3_HEADER_LEN = 4 + 4 + SALT_LEN + BASE_NONCE_LEN
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    const val CHUNK_SIZE = 64 * 1024

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        require(passphrase.isNotBlank()) { "Encryption passphrase must not be blank" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid PBKDF2 iteration count" }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return SecretKeySpec(encoded, "AES").also { encoded.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    /** Exact on-wire size for a WDS3 (current format) ciphertext of [plainSize]. */
    fun encryptedSize(plainSize: Long): Long {
        val dataChunks = if (plainSize <= 0) 0 else (plainSize + CHUNK_SIZE - 1) / CHUNK_SIZE
        return V3_HEADER_LEN + dataChunks * 20L + plainSize + 20L // 4 len + 16 tag per chunk; + terminal
    }

    /**
     * All on-wire sizes accepted for a plaintext of [plainSize]: current
     * WDS3 and legacy WDS2 (files uploaded by older app versions). Used so
     * upgrading the format does not turn existing encrypted files into
     * permanent conflicts.
     */
    fun encryptedSizes(plainSize: Long): List<Long> {
        val dataChunks = if (plainSize <= 0) 0 else (plainSize + CHUNK_SIZE - 1) / CHUNK_SIZE
        val base = dataChunks * 20L + plainSize + 20L
        return listOf(V3_HEADER_LEN + base, V2_HEADER_LEN + base).distinct()
    }

    private fun nonce(baseNonce: ByteArray, index: Long): ByteArray =
        baseNonce + ByteBuffer.allocate(4).putInt(index.toInt()).array()

    private fun aad(magic: ByteArray, index: Long, plainLen: Int, isLast: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(magic)
        out.write(ByteBuffer.allocate(8).putLong(index).array())
        out.write(ByteBuffer.allocate(8).putLong(plainLen.toLong()).array())
        out.write(if (isLast) 1 else 0)
        return out.toByteArray()
    }

    private fun cipher(mode: Int, key: SecretKeySpec, baseNonce: ByteArray, index: Long): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce(baseNonce, index)))
        }

    fun encrypt(input: InputStream, output: OutputStream, passphrase: String) {
        val random = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val baseNonce = ByteArray(BASE_NONCE_LEN).also { random.nextBytes(it) }
        encryptWithParams(input, output, passphrase, ITERATIONS, salt, baseNonce, MAGIC_V3)
    }

    /** Legacy WDS2 writer — exists only so tests can verify old files still decrypt. */
    internal fun encryptLegacyV2(input: InputStream, output: OutputStream, passphrase: String) {
        val random = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val baseNonce = ByteArray(BASE_NONCE_LEN).also { random.nextBytes(it) }
        encryptWithParams(input, output, passphrase, LEGACY_V2_ITERATIONS, salt, baseNonce, MAGIC_V2)
    }

    internal fun encryptWithParams(
        input: InputStream,
        output: OutputStream,
        passphrase: String,
        iterations: Int,
        salt: ByteArray,
        baseNonce: ByteArray,
        magic: ByteArray,
    ) {
        require(salt.size == SALT_LEN) { "salt must be $SALT_LEN bytes" }
        require(baseNonce.size == BASE_NONCE_LEN) { "baseNonce must be $BASE_NONCE_LEN bytes" }
        require(magic.contentEquals(MAGIC_V3) || magic.contentEquals(MAGIC_V2)) { "unknown magic" }
        val key = deriveKey(passphrase, salt, iterations)
        output.write(magic)
        if (magic.contentEquals(MAGIC_V3)) {
            output.write(ByteBuffer.allocate(4).putInt(iterations).array())
        }
        output.write(salt)
        output.write(baseNonce)

        var index = 0L
        val buffer = ByteArray(CHUNK_SIZE)
        while (true) {
            val read = readChunk(input, buffer)
            if (read == 0) break
            val plain = buffer.copyOf(read)
            val c = cipher(Cipher.ENCRYPT_MODE, key, baseNonce, index)
            c.updateAAD(aad(magic, index, read, isLast = false))
            val cipherText = c.doFinal(plain)
            output.write(ByteBuffer.allocate(4).putInt(cipherText.size).array())
            output.write(cipherText)
            plain.fill(0)
            index++
        }
        val terminal = cipher(Cipher.ENCRYPT_MODE, key, baseNonce, index).apply {
            updateAAD(aad(magic, index, 0, isLast = true))
        }
        val terminalBytes = terminal.doFinal(ByteArray(0))
        output.write(ByteBuffer.allocate(4).putInt(terminalBytes.size).array())
        output.write(terminalBytes)
        output.flush()
    }

    fun decrypt(input: InputStream, output: OutputStream, passphrase: String) {
        val magic = ByteArray(4)
        if (readChunk(input, magic) < 4 || !(magic.contentEquals(MAGIC_V3) || magic.contentEquals(MAGIC_V2))) {
            throw IOException("Not an encrypted WebDAV Sync file")
        }
        val iterations: Int
        if (magic.contentEquals(MAGIC_V3)) {
            val iterBytes = ByteArray(4)
            if (readChunk(input, iterBytes) < 4) throw IOException("Truncated encrypted file header")
            iterations = ByteBuffer.wrap(iterBytes).int
            if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
                throw IOException("Invalid encrypted file header (KDF parameters)")
            }
        } else {
            iterations = LEGACY_V2_ITERATIONS
        }
        val salt = ByteArray(SALT_LEN)
        val baseNonce = ByteArray(BASE_NONCE_LEN)
        if (readChunk(input, salt) < SALT_LEN || readChunk(input, baseNonce) < BASE_NONCE_LEN) {
            throw IOException("Truncated encrypted file header")
        }
        val key = deriveKey(passphrase, salt, iterations)

        var index = 0L
        while (true) {
            val lenBytes = ByteArray(4)
            if (readChunk(input, lenBytes) < 4) {
                throw IOException("Truncated encrypted file (no terminal chunk)")
            }
            val cipherLen = ByteBuffer.wrap(lenBytes).int
            if (cipherLen < TAG_BYTES || cipherLen > CHUNK_SIZE + TAG_BYTES) {
                throw IOException("Invalid encrypted chunk length $cipherLen")
            }
            val cipherText = ByteArray(cipherLen)
            if (readChunk(input, cipherText) < cipherLen) throw IOException("Truncated encrypted chunk")
            val plainLen = cipherLen - TAG_BYTES
            val isLast = plainLen == 0
            val c = cipher(Cipher.DECRYPT_MODE, key, baseNonce, index)
            c.updateAAD(aad(magic, index, plainLen, isLast))
            // doFinal verifies the tag; plaintext is released only on success.
            val plain = try {
                c.doFinal(cipherText)
            } catch (e: Exception) {
                throw IOException("Decryption failed (wrong passphrase or corrupted file)", e)
            }
            if (plain.isNotEmpty()) output.write(plain)
            plain.fill(0)
            index++
            if (isLast) break
        }
        if (input.read() != -1) throw IOException("Trailing bytes after encrypted file")
        output.flush()
    }

    /** Reads until [buffer] is full or EOF; returns the byte count. */
    private fun readChunk(input: InputStream, buffer: ByteArray): Int {
        var read = 0
        while (read < buffer.size) {
            val r = input.read(buffer, read, buffer.size - read)
            if (r < 0) break
            read += r
        }
        return read
    }
}
