package com.webdavsync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.webdavsync.crypto.KeystoreCrypto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey

/**
 * Instrumented tests for the real AndroidKeyStore path of [KeystoreCrypto].
 * Requires a device/emulator with the AndroidKeyStore provider; this test
 * cannot run on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreCryptoInstrumentedTest {

    // Keep in sync with the private ALIAS in KeystoreCrypto.
    private val alias = "webdav_sync_master_key"

    // Snapshot before the test touches KeystoreCrypto: on a device with real
    // app data the production master key already exists, and deleting it would
    // permanently make stored passwords/passphrases undecryptable.
    private var aliasExistedBeforeTest = false

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun uniqueContext(kind: String, field: String) =
        "$kind:${UUID.randomUUID()}:$field"

    @Before
    fun snapshotMasterKeyExistence() {
        aliasExistedBeforeTest = keyStore().containsAlias(alias)
    }

    @Test
    fun roundTripBindsCiphertextToItsContext() {
        val ctxA = uniqueContext("profile", "password")
        val ctxB = uniqueContext("rule", "passphrase")
        val secretA = "password-${UUID.randomUUID()}"
        val secretB = "passphrase-${UUID.randomUUID()}"

        val encA = KeystoreCrypto.encrypt(secretA, ctxA)
        val encB = KeystoreCrypto.encrypt(secretB, ctxB)

        assertNotEquals(secretA, encA)
        assertNotEquals(secretB, encB)
        assertEquals(secretA, KeystoreCrypto.decrypt(encA, ctxA))
        assertEquals(secretB, KeystoreCrypto.decrypt(encB, ctxB))

        // Same key, different context -> AAD mismatch must reject.
        assertTrue(KeystoreCrypto.tryDecrypt(encA, ctxB).isFailure)
        assertTrue(KeystoreCrypto.tryDecrypt(encB, ctxA).isFailure)
        assertTrue(KeystoreCrypto.tryDecrypt(encA, "").isFailure)

        // Empty input maps to empty output (not set).
        assertEquals("", KeystoreCrypto.encrypt("", ctxA))
        assertEquals("", KeystoreCrypto.decrypt("", ctxA))
    }

    @Test
    fun tamperedCiphertextFailsAndNeverReturnsPlaintext() {
        val ctx = uniqueContext("profile", "password")
        val plain = "correct horse battery ${UUID.randomUUID()}"
        val encoded = KeystoreCrypto.encrypt(plain, ctx)

        val raw = Base64.getDecoder().decode(encoded)
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        val tampered = Base64.getEncoder().encodeToString(raw)

        val result = KeystoreCrypto.tryDecrypt(tampered, ctx)
        assertTrue(result.isFailure)
        assertNotEquals(plain, result.getOrNull())
    }

    @Test
    fun legacyUnversionedBlobStillDecrypts() {
        val ctx = uniqueContext("profile", "password")
        val plain = "legacy-${UUID.randomUUID()}"

        // Ensure the shared Keystore key exists through the public API.
        KeystoreCrypto.encrypt("warm-up", ctx)
        val key = (keyStore().getEntry(alias, null) as KeyStore.SecretKeyEntry).secretKey

        val legacy = encryptLegacyBlob(plain, key)
        assertEquals(plain, KeystoreCrypto.decrypt(legacy, ctx))
        assertEquals(plain, KeystoreCrypto.decrypt(legacy, ""))
    }

    private fun encryptLegacyBlob(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(payload)
    }

    @After
    fun deleteKeyOnlyIfCreatedByThisTest() {
        // If the production key pre-existed, never delete it. The tests never
        // overwrite an existing key (KeystoreCrypto reuses it) and only write
        // throwaway ciphertext in memory, so existing app secrets stay intact.
        if (aliasExistedBeforeTest) return
        runCatching {
            val keyStore = keyStore()
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }
}
