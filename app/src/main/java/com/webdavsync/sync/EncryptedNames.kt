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
 * Reversible encryption of remote names. A deterministic key is derived from
 * the rule passphrase, so every device using the same passphrase can decrypt
 * names from listings.
 *
 * File base names use a `wds1-` token ([encryptFileName]/[decryptFileName]):
 * `wds1-` + Base64url( iv(12) || AES-256-GCM(baseName) ), key =
 * PBKDF2-HMAC-SHA256(passphrase, "webdav-sync-filename-v1", 120_000, 256 bit).
 * Existing plaintext `<name>.enc` files remain readable as legacy names.
 *
 * Folder names stay visible unless the caller opts in to folder-name tokens
 * ([deriveFolderKey]/[encryptFolderName]/[decryptFolderName]). Those use a
 * separate domain-separated key and prefix: `wdsd1-` + Base64url(
 * iv(12) || AES-256-GCM(folderName) ), key = PBKDF2-HMAC-SHA256(passphrase,
 * "webdav-sync-dirname-v1", 600_000, 256 bit) — the current OWASP guidance
 * and matching file-content encryption. Folder tokens are new, so unlike
 * the legacy file-name KDF they can start at the stronger iteration count.
 * File and folder tokens are
 * not interchangeable: different prefixes and keys mean a file token cannot
 * be decrypted as a folder token (or vice versa), even with the same
 * passphrase. Legacy plaintext folder names are not tokens; callers fall
 * back to the raw name when [decryptFolderName] returns null.
 */
object EncryptedNames {

    const val PREFIX = "wds1-"
    const val DIR_PREFIX = "wdsd1-"
    private const val SALT = "webdav-sync-filename-v1"
    private const val DIR_SALT = "webdav-sync-dirname-v1"
    private const val FILE_ITERATIONS = 120_000
    private const val FOLDER_ITERATIONS = 600_000
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val MAX_ENCRYPTED_NAME_LENGTH = 240
    private val random = SecureRandom()

    fun deriveKey(passphrase: String): SecretKey = deriveKey(passphrase, SALT, FILE_ITERATIONS)

    /** Derives the domain-separated AES-256 key for folder-name tokens (600_000 iterations). */
    fun deriveFolderKey(passphrase: String): SecretKey = deriveKey(passphrase, DIR_SALT, FOLDER_ITERATIONS)

    private fun deriveKey(passphrase: String, salt: String, iterations: Int): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt.toByteArray(Charsets.UTF_8), iterations, 256)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val encoded = factory.generateSecret(spec).encoded
            try {
                // SecretKeySpec copies the bytes; wipe the temporary encoded key.
                return SecretKeySpec(encoded, "AES")
            } finally {
                encoded.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    /** Encrypts a remote base file name (no '/'); throws if the token would be too long. */
    fun encryptFileName(baseName: String, key: SecretKey): String =
        encryptToken(
            value = baseName,
            key = key,
            prefix = PREFIX,
            tooLongMessage = "File name is too long to encrypt ($baseName); shorten it or disable encrypted names",
        )

    /**
     * Decrypts a token produced by [encryptFileName]; returns null when the
     * name is not an encrypted token, cannot be decrypted with [key], or
     * decodes to an unsafe file name.
     */
    fun decryptFileName(token: String, key: SecretKey): String? = decryptToken(token, key, PREFIX)

    fun isEncryptedName(token: String): Boolean = token.startsWith(PREFIX)

    /**
     * Encrypts a single folder name (path segment, no separators) as a
     * domain-separated `wdsd1-` token using [dirKey] from [deriveFolderKey];
     * throws IOException if the token would exceed the 240-character limit.
     */
    fun encryptFolderName(folderName: String, dirKey: SecretKey): String =
        encryptToken(
            value = folderName,
            key = dirKey,
            prefix = DIR_PREFIX,
            tooLongMessage = "Folder name is too long to encrypt ($folderName); " +
                "shorten it or disable encrypted folder names",
        )

    /**
     * Decrypts a token produced by [encryptFolderName]; returns null when the
     * token is not a folder token (including file `wds1-` tokens and legacy
     * plaintext folder names), cannot be decrypted with [dirKey], or decodes
     * to an unsafe folder name (empty, `.`, `..`, containing `/`, `\`, NUL
     * or ISO control characters). Callers should fall back to the raw name
     * for legacy plaintext folders.
     */
    fun decryptFolderName(token: String, dirKey: SecretKey): String? = decryptToken(token, dirKey, DIR_PREFIX)

    fun isEncryptedFolderName(token: String): Boolean = token.startsWith(DIR_PREFIX)

    private fun encryptToken(value: String, key: SecretKey, prefix: String, tooLongMessage: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_LEN) { "Unexpected GCM IV length" }
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val token = prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(iv + encrypted)
        if (token.length > MAX_ENCRYPTED_NAME_LENGTH) throw IOException(tooLongMessage)
        return token
    }

    private fun decryptToken(token: String, key: SecretKey, prefix: String): String? {
        if (!token.startsWith(prefix)) return null
        val raw = runCatching {
            Base64.getUrlDecoder().decode(token.removePrefix(prefix))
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
}
