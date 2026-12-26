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
 * Optional per-rule client-side file encryption. Pure JVM (javax.crypto),
 * so the round-trip is unit-testable.
 *
 * Chunked format (WDS2) — deliberately NOT one whole-file GCM operation:
 * Android's Conscrypt AEAD may buffer input until doFinal(), and
 * CipherInputStream swallows tag failures as EOF. Instead each 64 KiB
 * chunk is encrypted/decrypted with its own GCM tag via doFinal(), and
 * plaintext is written only after that chunk's tag verifies.
 *
 * Layout: `WDS2` magic (4 B) || salt (16 B) || baseNonce (8 B) ||
 * chunks... || terminal chunk.
 * Chunk i: uint32BE(cipherLen) || ciphertext || tag(16 B), where
 * cipherLen = plainLen + 16, nonce = baseNonce || uint32BE(i),
 * AAD = magic || uint64BE(i) || plainLen uint64BE || isLast(0/1).
 * Data chunks are never empty; the terminal chunk has plainLen 0 and
 * isLast=1. EOF before the terminal chunk (truncation) or any trailing
 * bytes after it are errors. Key = PBKDF2-HMAC-SHA256(passphrase, salt,
 * 120_000 iterations, 256 bit), derived per file so any device with the
 * passphrase can decrypt. On-wire size for a known plaintext size:
 * header 28 + sum over chunks (4 + len + 16) + terminal (4 + 0 + 16).
 */
object FileCrypto {

    private val MAGIC = byteArrayOf('W'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte())
    private const val SALT_LEN = 16
    private const val BASE_NONCE_LEN = 8
    private const val HEADER_LEN = 4 + SALT_LEN + BASE_NONCE_LEN
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    const val CHUNK_SIZE = 64 * 1024

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        require(passphrase.isNotBlank()) { "Encryption passphrase must not be blank" }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }

    /** Exact on-wire size for [plainSize] (used for encrypted conflict checks). */
    fun encryptedSize(plainSize: Long): Long {
        val dataChunks = if (plainSize <= 0) 0 else (plainSize + CHUNK_SIZE - 1) / CHUNK_SIZE
        return HEADER_LEN + dataChunks * 20L + plainSize + 20L // 4 len + 16 tag per chunk; + terminal
    }

    private fun nonce(baseNonce: ByteArray, index: Long): ByteArray =
        baseNonce + ByteBuffer.allocate(4).putInt(index.toInt()).array()

    private fun aad(index: Long, plainLen: Int, isLast: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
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
        val key = deriveKey(passphrase, salt)
        output.write(MAGIC)
        output.write(salt)
        output.write(baseNonce)

        var index = 0L
        val buffer = ByteArray(CHUNK_SIZE)
        while (true) {
            val read = readChunk(input, buffer)
            if (read == 0) break
            val plain = buffer.copyOf(read)
            val c = cipher(Cipher.ENCRYPT_MODE, key, baseNonce, index)
            c.updateAAD(aad(index, read, isLast = false))
            val cipherText = c.doFinal(plain)
            output.write(ByteBuffer.allocate(4).putInt(cipherText.size).array())
            output.write(cipherText)
            index++
        }
        val terminal = cipher(Cipher.ENCRYPT_MODE, key, baseNonce, index).apply {
            updateAAD(aad(index, 0, isLast = true))
        }
        val terminalBytes = terminal.doFinal(ByteArray(0))
        output.write(ByteBuffer.allocate(4).putInt(terminalBytes.size).array())
        output.write(terminalBytes)
        output.flush()
    }

    fun decrypt(input: InputStream, output: OutputStream, passphrase: String) {
        val header = ByteArray(HEADER_LEN)
        if (readChunk(input, header) < HEADER_LEN || !header.copyOfRange(0, 4).contentEquals(MAGIC)) {
            throw IOException("Not an encrypted WebDAV Sync file")
        }
        val salt = header.copyOfRange(4, 4 + SALT_LEN)
        val baseNonce = header.copyOfRange(4 + SALT_LEN, HEADER_LEN)
        val key = deriveKey(passphrase, salt)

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
            c.updateAAD(aad(index, plainLen, isLast))
            // doFinal verifies the tag; plaintext is released only on success.
            val plain = try {
                c.doFinal(cipherText)
            } catch (e: Exception) {
                throw IOException("Decryption failed (wrong passphrase or corrupted file)", e)
            }
            if (plain.isNotEmpty()) output.write(plain)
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
