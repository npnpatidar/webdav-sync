package com.webdavsync

import com.webdavsync.crypto.KeystoreCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JVM tests for the KeystoreCrypto framing/decryption logic using a plain
 * AES key (the AndroidKeyStore provider itself needs a device/emulator).
 */
class KeystoreCryptoTest {

    private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 1).toByte() }, "AES")

    @Test
    fun versionedRoundTripBindsContextViaAad() {
        val enc = KeystoreCrypto.encryptWithKey("s3cret-pass", "profile:p1:password", key)
        val raw = Base64.getDecoder().decode(enc)
        assertEquals(1, raw[0].toInt())
        assertEquals("s3cret-pass", KeystoreCrypto.decryptWithKey(enc, "profile:p1:password", key))
        // Same blob under a different context must fail authentication.
        assertTrue(
            runCatching { KeystoreCrypto.decryptWithKey(enc, "profile:p2:password", key) }.isFailure,
        )
        assertTrue(runCatching { KeystoreCrypto.decryptWithKey(enc, "", key) }.isFailure)
        // Empty input round-trips as "not set".
        assertEquals("", KeystoreCrypto.encryptWithKey("", "ctx", key))
        assertEquals("", KeystoreCrypto.decryptWithKey("", "ctx", key))
    }

    @Test
    fun legacyUnversionedBlobStillDecryptsWithoutContext() {
        val legacy = KeystoreCrypto.encryptLegacyWithKey("old-password", key)
        assertEquals("old-password", KeystoreCrypto.decryptWithKey(legacy, "profile:p1:password", key))
        assertEquals("old-password", KeystoreCrypto.decryptWithKey(legacy, "", key))
    }

    @Test
    fun legacyBlobWhoseRandomIvStartsWithVersionByteStillDecrypts() {
        // Construct a legacy iv || ciphertext blob whose IV begins with 0x01:
        // this is indistinguishable from the versioned header by its first
        // byte alone. The versioned attempt fails auth, then legacy succeeds.
        val iv = ByteArray(12) { 0x01 }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val legacy = Base64.getEncoder().encodeToString(iv + cipher.doFinal("legacy-secret".toByteArray()))
        assertEquals(0x01, Base64.getDecoder().decode(legacy)[0].toInt())
        assertEquals("legacy-secret", KeystoreCrypto.decryptWithKey(legacy, "rule:r1:passphrase", key))
    }

    @Test
    fun tamperedVersionedBlobFailsAndNeverReturnsPlaintext() {
        val enc = KeystoreCrypto.encryptWithKey("correct horse battery", "rule:r1:passphrase", key)
        val raw = Base64.getDecoder().decode(enc)
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        val tampered = Base64.getEncoder().encodeToString(raw)
        val result = runCatching { KeystoreCrypto.decryptWithKey(tampered, "rule:r1:passphrase", key) }
        assertTrue(result.isFailure)
        assertNotEquals("correct horse battery", result.getOrNull())
    }
}
