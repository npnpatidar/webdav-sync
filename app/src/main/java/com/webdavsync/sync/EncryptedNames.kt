package com.webdavsync.sync

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Reversible encryption of remote file names (base names only; folder names
 * stay visible). A deterministic key is derived from the rule passphrase, so
 * every device using the same passphrase can decrypt names from listings.
 *
 * Format of the on-wire base name (before the `.enc` suffix):
 * `wds1-` + Base64url( iv(12) || AES-256-GCM(baseName) ).
 * Existing plaintext `<name>.enc` files remain readable as legacy names.
 */
object EncryptedNames {

    const val PREFIX = "wds1-"
    private const val SALT = "webdav-sync-filename-v1"
    private const val ITERATIONS = 120_000
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val MAX_ENCRYPTED_NAME_LENGTH = 240
    private val random = SecureRandom()

    fun deriveKey(passphrase: String): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), SALT.toByteArray(Charsets.UTF_8), ITERATIONS, 256)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** Encrypts a remote base file name (no '/'); throws if the token would be too long. */
    fun encryptFileName(baseName: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_LEN) { "Unexpected GCM IV length" }
        val encrypted = cipher.doFinal(baseName.toByteArray(Charsets.UTF_8))
        val token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(iv + encrypted)
        if (token.length > MAX_ENCRYPTED_NAME_LENGTH) {
            throw IOException("File name is too long to encrypt ($baseName); shorten it or disable encrypted names")
        }
        return token
    }

    /**
     * Decrypts a token produced by [encryptFileName]; returns null when the
     * name is not an encrypted token, cannot be decrypted with [key], or
     * decodes to an unsafe file name.
     */
    fun decryptFileName(token: String, key: SecretKey): String? {
        if (!token.startsWith(PREFIX)) return null
        val raw = runCatching {
            Base64.getUrlDecoder().decode(token.removePrefix(PREFIX))
        }.getOrNull() ?: return null
        if (raw.size <= IV_LEN) return null
        val plain = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_LEN)))
            cipher.doFinal(raw.copyOfRange(IV_LEN, raw.size))
        }.getOrNull() ?: return null
        val name = runCatching { String(plain, Charsets.UTF_8) }.getOrNull() ?: return null
        if (name.isEmpty() || name == "." || name == "..") return null
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        return name
    }

    fun isEncryptedName(token: String): Boolean = token.startsWith(PREFIX)
}
