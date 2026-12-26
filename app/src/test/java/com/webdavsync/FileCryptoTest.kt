package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class FileCryptoTest {

    private fun roundTrip(plain: ByteArray, passphrase: String): ByteArray {
        val encrypted = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), encrypted, passphrase)
        val decrypted = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(encrypted.toByteArray()), decrypted, passphrase)
        return decrypted.toByteArray()
    }

    @Test
    fun roundTripsBytes() {
        val plain = "hello webdav — ünïcode ✓".toByteArray(Charsets.UTF_8)
        assertArrayEquals(plain, roundTrip(plain, "correct horse battery staple"))
    }

    @Test
    fun roundTripsEmptyAndLargeInputs() {
        assertArrayEquals(ByteArray(0), roundTrip(ByteArray(0), "pw"))
        val large = ByteArray(200_000) { (it % 251).toByte() }
        assertArrayEquals(large, roundTrip(large, "pw"))
    }

    @Test
    fun ciphertextDoesNotContainPlaintextAndIsRandomised() {
        val plain = "secret-data-secret-data".toByteArray()
        val a = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), a, "pw")
        val b = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), b, "pw")
        assertFalse(a.toByteArray().contentEquals(plain))
        // Fresh salt+IV per file: same input must not give same output.
        assertFalse(a.toByteArray().contentEquals(b.toByteArray()))
    }

    @Test
    fun wrongPassphraseFails() {
        val encrypted = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream("data".toByteArray()), encrypted, "right")
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(
                ByteArrayInputStream(encrypted.toByteArray()),
                ByteArrayOutputStream(),
                "wrong",
            )
        }
    }

    @Test
    fun tamperedCiphertextFails() {
        val encrypted = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream("data-data-data".toByteArray()), encrypted, "pw")
        val bytes = encrypted.toByteArray()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(bytes), ByteArrayOutputStream(), "pw")
        }
    }

    @Test
    fun truncatedFileWithoutTerminalChunkFails() {
        val encrypted = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream("data-data-data".toByteArray()), encrypted, "pw")
        val bytes = encrypted.toByteArray()
        // Drop the terminal chunk (4-byte len + 16-byte tag).
        val truncated = bytes.copyOf(bytes.size - 20)
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(truncated), ByteArrayOutputStream(), "pw")
        }
        // And trailing garbage after a complete file is rejected too.
        val trailing = bytes + byteArrayOf(0x7F)
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(trailing), ByteArrayOutputStream(), "pw")
        }
    }

    @Test
    fun encryptedSizeMatchesActualOutput() {
        for (size in listOf(0, 1, FileCrypto.CHUNK_SIZE, FileCrypto.CHUNK_SIZE + 1, 200_000)) {
            val plain = ByteArray(size) { (it % 251).toByte() }
            val encrypted = ByteArrayOutputStream()
            FileCrypto.encrypt(ByteArrayInputStream(plain), encrypted, "pw")
            assertEqualsSize(FileCrypto.encryptedSize(size.toLong()), encrypted.size().toLong())
        }
    }

    private fun assertEqualsSize(expected: Long, actual: Long) =
        org.junit.Assert.assertEquals(expected, actual)

    @Test
    fun blankPassphraseRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.encrypt(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), "  ")
        }
    }
}
