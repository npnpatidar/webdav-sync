package com.webdavsync.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts small secrets (server passwords, rule passphrases) at rest with
 * an AES-256-GCM key held by the Android Keystore.
 *
 * New blobs are versioned and bound to a context string as GCM AAD
 * (`"profile:<id>:password"`, `"rule:<id>:passphrase"`), so a ciphertext
 * copied to a different field/profile fails authentication instead of being
 * silently accepted. Format: Base64(0x01 || iv(12) || ciphertext+tag).
 * Legacy unversioned blobs (iv || ciphertext, no AAD) are still decrypted;
 * because a legacy random IV can itself begin with 0x01 (~1/256 of secrets),
 * a failed versioned decryption falls back to the legacy layout.
 * Empty input maps to empty output so "not set" round-trips cleanly.
 *
 * Keystore keys are device-bound: after a factory reset / data transfer
 * decryption fails. Callers should use [tryDecrypt] and ask the user to
 * re-enter the password/passphrase instead of keeping undecryptable bytes.
 */
object KeystoreCrypto {

    private const val ALIAS = "webdav_sync_master_key"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val VERSION: Byte = 1
    private const val AAD_PREFIX = "v1|"

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Background worker must decrypt after reboot without unlock.
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String, context: String = ""): String {
        if (plain.isEmpty()) return ""
        return encryptWithKey(plain, context, key())
    }

    fun decrypt(encoded: String, context: String = ""): String {
        if (encoded.isEmpty()) return ""
        return decryptWithKey(encoded, context, key())
    }

    /** Non-throwing decrypt for UI/engine flows that must offer "re-enter secret". */
    fun tryDecrypt(encoded: String, context: String = ""): Result<String> =
        runCatching { decrypt(encoded, context) }

    // -- pure framing/decryption, internal for JVM regression tests ----------

    internal fun encryptWithKey(plain: String, context: String, secretKey: SecretKey): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        if (context.isNotEmpty()) cipher.updateAAD((AAD_PREFIX + context).toByteArray(Charsets.UTF_8))
        val payload = byteArrayOf(VERSION) + cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(payload)
    }

    internal fun decryptWithKey(encoded: String, context: String, secretKey: SecretKey): String {
        if (encoded.isEmpty()) return ""
        val payload = Base64.getDecoder().decode(encoded)
        if (payload.isNotEmpty() && payload[0] == VERSION) {
            // Versioned blob with AAD-bound ciphertext. A legacy blob whose
            // random IV starts with 0x01 lands here too, so on failure retry
            // the legacy iv(12) || ciphertext layout before giving up.
            if (payload.size > 1 + IV_LEN) {
                val versioned = runCatching {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        secretKey,
                        GCMParameterSpec(TAG_BITS, payload.copyOfRange(1, 1 + IV_LEN)),
                    )
                    if (context.isNotEmpty()) {
                        cipher.updateAAD((AAD_PREFIX + context).toByteArray(Charsets.UTF_8))
                    }
                    cipher.doFinal(payload.copyOfRange(1 + IV_LEN, payload.size))
                        .toString(Charsets.UTF_8)
                }
                if (versioned.isSuccess) return versioned.getOrThrow()
            }
        }
        // Legacy unversioned blob (iv || ciphertext, no AAD).
        require(payload.size > IV_LEN) { "Stored secret is corrupted" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey,
            GCMParameterSpec(TAG_BITS, payload.copyOfRange(0, IV_LEN)),
        )
        return cipher.doFinal(payload.copyOfRange(IV_LEN, payload.size)).toString(Charsets.UTF_8)
    }

    /** Test-only helper: legacy unversioned blob (iv || ciphertext, no AAD). */
    internal fun encryptLegacyWithKey(plain: String, secretKey: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(payload)
    }
}
