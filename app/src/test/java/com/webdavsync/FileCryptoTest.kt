package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.crypto.PassphrasePolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class FileCryptoTest {

    private val pass = "correct horse battery staple"

    private fun encrypt(plain: ByteArray, passphrase: String = pass, legacyV2: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        if (legacyV2) FileCrypto.encryptLegacyV2(ByteArrayInputStream(plain), out, passphrase)
        else FileCrypto.encrypt(ByteArrayInputStream(plain), out, passphrase)
        return out.toByteArray()
    }

    private fun decrypt(cipherText: ByteArray, passphrase: String = pass): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(cipherText), out, passphrase)
        return out.toByteArray()
    }

    private fun assertDecryptFails(
        cipherText: ByteArray,
        messagePart: String,
        passphrase: String = pass,
    ): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        val e = assertThrows(IOException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(cipherText), out, passphrase)
        }
        assertTrue("message was: ${e.message}", e.message!!.contains(messagePart))
        return out
    }

    @Test
    fun roundTripsBytesInCurrentWds3Format() {
        val plain = "hello webdav — ünïcode ✓".toByteArray(Charsets.UTF_8)
        assertArrayEquals(plain, decrypt(encrypt(plain)))
    }

    @Test
    fun roundTripsEmptyAndLargeInputs() {
        assertArrayEquals(ByteArray(0), decrypt(encrypt(ByteArray(0))))
        val large = ByteArray(200_000) { (it % 251).toByte() }
        assertArrayEquals(large, decrypt(encrypt(large)))
    }

    @Test
    fun legacyWds2FilesStillDecrypt() {
        val plain = "file uploaded by an older app version".toByteArray()
        val legacy = encrypt(plain, legacyV2 = true)
        assertEquals("WDS2", String(legacy, 0, 4, Charsets.US_ASCII))
        assertArrayEquals(plain, decrypt(legacy))

        val current = encrypt(plain)
        assertEquals("WDS3", String(current, 0, 4, Charsets.US_ASCII))
        // 4-byte-extra header (iterations field) is the only size difference.
        assertEquals(FileCrypto.encryptedSize(plain.size.toLong()), current.size.toLong())
        assertEquals(current.size.toLong() - 4L, legacy.size.toLong())
        assertEquals(
            listOf(current.size.toLong(), legacy.size.toLong()),
            FileCrypto.encryptedSizes(plain.size.toLong()),
        )
    }

    @Test
    fun headerCarriesMagicIterationsAndRandomSaltNonce() {
        val a = encrypt("secret-data".toByteArray())
        val b = encrypt("secret-data".toByteArray())
        assertEquals("WDS3", String(a, 0, 4, Charsets.US_ASCII))
        assertEquals(FileCrypto.ITERATIONS, ByteBuffer.wrap(a, 4, 4).int)
        assertEquals(600_000, FileCrypto.ITERATIONS)
        // Fresh random salt + base nonce per file: same input never repeats.
        assertFalse(a.contentEquals(b))
        assertFalse(a.copyOfRange(8, 24).contentEquals(b.copyOfRange(8, 24))) // salt
        assertFalse(a.copyOfRange(24, 32).contentEquals(b.copyOfRange(24, 32))) // nonce
    }

    @Test
    fun ciphertextDoesNotContainPlaintext() {
        val plain = "secret-data-secret-data-0123456789-ABCDEFGHIJKLMNOP".repeat(20).toByteArray()
        val cipherText = encrypt(plain)
        val hay = String(cipherText, Charsets.ISO_8859_1)
        val needle = String(plain, Charsets.ISO_8859_1)
        assertFalse("plaintext leaked into ciphertext", hay.contains(needle))
        // Even a single 24-byte slice of the plaintext must not appear.
        assertFalse(hay.contains(needle.substring(0, 24)))
    }

    @Test
    fun wrongPassphraseFailsWithGenericMessage() {
        val cipherText = encrypt("data".toByteArray())
        assertDecryptFails(cipherText, "Decryption failed (wrong passphrase or corrupted file)", "wrong")
    }

    @Test
    fun tamperedFirstChunkFailsAndWritesNoPlaintext() {
        val plain = ByteArray(150_000) { (it % 251).toByte() }
        val cipherText = encrypt(plain)
        // Header is 32 bytes, first chunk length 4 bytes, ciphertext starts at 36.
        cipherText[36] = (cipherText[36].toInt() xor 0xFF).toByte()
        val out = assertDecryptFails(cipherText, "Decryption failed")
        assertEquals("no plaintext may be written before the first tag verifies", 0, out.size())
    }

    @Test
    fun tamperedLaterChunkFailsAfterEarlierChunksOnly() {
        val plain = ByteArray(150_000) { (it % 251).toByte() }
        val cipherText = encrypt(plain)
        cipherText[cipherText.size / 2] = (cipherText[cipherText.size / 2].toInt() xor 1).toByte()
        val out = assertDecryptFails(cipherText, "Decryption failed")
        assertTrue("at most the verified first chunks may be written", out.size() <= FileCrypto.CHUNK_SIZE)
        assertTrue(out.size() < plain.size)
    }

    @Test
    fun truncatedHeaderAndChunkFail() {
        val cipherText = encrypt("some data here".toByteArray())
        assertDecryptFails(cipherText.copyOf(10), "Truncated encrypted file header")
        assertDecryptFails(cipherText.copyOf(40), "Truncated encrypted chunk")
        // Missing terminal chunk.
        assertDecryptFails(cipherText.copyOf(cipherText.size - 20), "Truncated encrypted file (no terminal chunk)")
    }

    @Test
    fun trailingBytesAreRejected() {
        val cipherText = encrypt("data".toByteArray())
        assertDecryptFails(cipherText + byteArrayOf(0x7F), "Trailing bytes after encrypted file")
    }

    @Test
    fun invalidMagicAndInvalidChunkLengthAreRejected() {
        assertDecryptFails("not encrypted at all, just plaintext".toByteArray(), "Not an encrypted WebDAV Sync file")
        val cipherText = encrypt("data".toByteArray())
        // Corrupt first chunk length to an oversized value.
        val badLen = cipherText.copyOf()
        ByteBuffer.wrap(badLen, 32, 4).putInt(Int.MAX_VALUE)
        assertDecryptFails(badLen, "Invalid encrypted chunk length")
        // Corrupt chunk length to a value below the GCM tag size.
        val tooSmall = cipherText.copyOf()
        ByteBuffer.wrap(tooSmall, 32, 4).putInt(4)
        assertDecryptFails(tooSmall, "Invalid encrypted chunk length")
    }

    @Test
    fun invalidIterationsInHeaderAreRejected() {
        val cipherText = encrypt("data".toByteArray())
        val bad = cipherText.copyOf()
        ByteBuffer.wrap(bad, 4, 4).putInt(1_000_000_000)
        assertDecryptFails(bad, "Invalid encrypted file header")
    }

    @Test
    fun wds2HeaderReadDoesNotAcceptWds3IterationTamper() {
        // Changing iterations derives a different key -> GCM failure, never silent success.
        val cipherText = encrypt("1234567890abcdef".toByteArray())
        val tampered = cipherText.copyOf()
        ByteBuffer.wrap(tampered, 4, 4).putInt(599_999)
        assertDecryptFails(tampered, "Decryption failed")
    }

    @Test
    fun blankPassphraseRejectedForEncryptAndDecrypt() {
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.encrypt(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), "  ")
        }
        val cipherText = encrypt("data".toByteArray())
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(cipherText), ByteArrayOutputStream(), "")
        }
    }

    @Test
    fun encryptedSizeMatchesActualOutputAtChunkBoundaries() {
        for (size in listOf(0, 1, FileCrypto.CHUNK_SIZE - 1, FileCrypto.CHUNK_SIZE, FileCrypto.CHUNK_SIZE + 1, 200_000)) {
            val plain = ByteArray(size) { (it % 251).toByte() }
            val encrypted = encrypt(plain)
            assertEquals("size=$size", FileCrypto.encryptedSize(size.toLong()), encrypted.size.toLong())
            assertArrayEquals("size=$size content", plain, decrypt(encrypted))
            assertEquals(
                "size=$size accepted sizes",
                listOf(FileCrypto.encryptedSize(size.toLong()), FileCrypto.encryptedSize(size.toLong()) - 4),
                FileCrypto.encryptedSizes(size.toLong()),
            )
        }
    }

    @Test
    fun passphrasePolicyRequiresLengthAndVariety() {
        assertNull(PassphrasePolicy.validate("correct horse battery staple"))
        assertNull(PassphrasePolicy.validate("abcDEF123456"))
        val short = PassphrasePolicy.validate("pw")
        assertNotNull(short)
        assertTrue(short!!.contains("12"))
        assertNotNull(PassphrasePolicy.validate(""))
        val repetitive = PassphrasePolicy.validate("aaaaaaaaaaaaaa")
        assertNotNull(repetitive)
        assertTrue(repetitive!!.contains("repetitive"))
    }
}
