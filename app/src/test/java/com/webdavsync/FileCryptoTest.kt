package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.crypto.PassphrasePolicy
import com.webdavsync.sync.SyncEngine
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
import java.io.InputStream
import java.io.OutputStream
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

    /** 10_000-iteration deterministic WDS4 writer for fast tamper/format tests. */
    private fun encryptPaddedFast(
        plain: ByteArray,
        plainSize: Long = plain.size.toLong(),
        passphrase: String = pass,
        salt: ByteArray = ByteArray(16) { 7 },
        baseNonce: ByteArray = ByteArray(8) { 9 },
        paddingByte: Byte = 0,
        declaredLength: Long = plainSize,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encryptPaddedWithParams(
            ByteArrayInputStream(plain),
            out,
            passphrase,
            10_000,
            salt,
            baseNonce,
            plainSize,
            paddingByte,
            declaredLength,
        )
        return out.toByteArray()
    }

    private fun encryptPadded(
        plain: ByteArray,
        plainSize: Long = plain.size.toLong(),
        passphrase: String = pass,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encryptPadded(ByteArrayInputStream(plain), out, passphrase, plainSize)
        return out.toByteArray()
    }

    private class TrackingInputStream(private val delegate: InputStream) : InputStream() {
        var maxRequest = 0
            private set

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len > maxRequest) maxRequest = len
            return delegate.read(b, off, len)
        }
    }

    private class TrackingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var maxWrite = 0
            private set

        override fun write(b: Int) = delegate.write(b)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > maxWrite) maxWrite = len
            delegate.write(b, off, len)
        }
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

    @Test
    fun paddedRoundTripsAtBucketBoundariesWithExactSizes() {
        val cases = listOf(
            0 to 0L,
            1 to 4096L,
            4095 to 4096L,
            4096 to 4096L,
            4097 to 8192L,
            65536 to 65536L,
            200_000 to 200_704L,
        )
        for ((size, expectedPadded) in cases) {
            val plain = ByteArray(size) { (it % 251).toByte() }
            val encrypted = encryptPadded(plain)
            assertEquals("padded size=$size", expectedPadded, FileCrypto.paddedPlainSize(size.toLong()))
            assertEquals("size=$size", FileCrypto.encryptedSizePadded(size.toLong()), encrypted.size.toLong())
            assertEquals("magic size=$size", "WDS4", String(encrypted, 0, 4, Charsets.US_ASCII))
            assertEquals("iterations size=$size", FileCrypto.ITERATIONS, ByteBuffer.wrap(encrypted, 4, 4).int)
            val decrypted = decrypt(encrypted)
            assertArrayEquals("content size=$size", plain, decrypted)
            assertEquals("output length size=$size", size, decrypted.size)
        }
    }

    @Test
    fun paddedAcceptedSizesIncludeWds4Wds3AndWds2() {
        for (size in listOf(0L, 1L, 4095L, 4096L, 4097L, 65536L, 200_000L)) {
            val v3 = FileCrypto.encryptedSize(size)
            val v4 = FileCrypto.encryptedSizePadded(size)
            val v2 = v3 - 4
            assertEquals("size=$size", listOf(v3, v2), FileCrypto.encryptedSizes(size))
            assertEquals("size=$size", listOf(v4, v3, v2), FileCrypto.encryptedSizes(size, padded = true))
            assertEquals("size=$size", 3, FileCrypto.encryptedSizes(size, padded = true).distinct().size)
        }
        // 32-byte header + one 8-byte prefix chunk (4 + 8 + 16) + terminal (4 + 16).
        assertEquals(80L, FileCrypto.encryptedSizePadded(0))
        // 32 + (4 + (8 + 4096) + 16) + 20.
        assertEquals(4176L, FileCrypto.encryptedSizePadded(1))
        assertEquals(4176L, FileCrypto.encryptedSizePadded(4096))
        assertEquals(8272L, FileCrypto.encryptedSizePadded(4097))
        // 8-byte prefix pushes a 64 KiB body into a second chunk (65536 + 8 bytes).
        assertEquals(65636L, FileCrypto.encryptedSizePadded(65536))
        // Payload 8 + 200_704 = 200_712 -> four 64 KiB chunks.
        assertEquals(200844L, FileCrypto.encryptedSizePadded(200_000))
    }

    @Test
    fun cleartextWds4HeaderCarriesNoLengthOrPlaintext() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val baseNonce = ByteArray(8) { (it + 33).toByte() }
        val shortPlain = ByteArray(100) { 0x41 }
        val longPlain = ByteArray(4000) { 0x42 }
        val encShort = encryptPaddedFast(shortPlain, salt = salt, baseNonce = baseNonce)
        val encLong = encryptPaddedFast(longPlain, salt = salt, baseNonce = baseNonce)
        // Clear-text header is exactly magic || iterations || salt || baseNonce; no length field.
        val expectedHeader = ByteBuffer.allocate(32)
            .put("WDS4".toByteArray(Charsets.US_ASCII))
            .putInt(10_000)
            .put(salt)
            .put(baseNonce)
            .array()
        assertArrayEquals(expectedHeader, encShort.copyOfRange(0, 32))
        assertArrayEquals(expectedHeader, encLong.copyOfRange(0, 32))
        // Same 4 KiB bucket, different exact lengths: identical header and ciphertext size.
        assertEquals(encShort.size, encLong.size)
        assertEquals(FileCrypto.encryptedSizePadded(100), encShort.size.toLong())
        assertEquals(FileCrypto.encryptedSizePadded(4000), encLong.size.toLong())
        assertFalse(String(encShort, 0, 32, Charsets.ISO_8859_1).contains("AAAA"))
        assertFalse(String(encLong, 0, 32, Charsets.ISO_8859_1).contains("BBBB"))
        // The exact lengths still round-trip from the encrypted payload.
        assertArrayEquals(shortPlain, decrypt(encShort))
        assertArrayEquals(longPlain, decrypt(encLong))
    }

    @Test
    fun tamperedWds4LengthPrefixFailsAuthentication() {
        val encrypted = encryptPaddedFast(ByteArray(100) { 0x5A })
        assertEquals(FileCrypto.encryptedSizePadded(100), encrypted.size.toLong())
        // Header 32 + chunk length 4 = 36; the encrypted length prefix is ciphertext bytes 36..43.
        for (offset in listOf(32 + 4, 32 + 4 + 7)) {
            val tampered = encrypted.copyOf()
            tampered[offset] = (tampered[offset].toInt() xor 0x01).toByte()
            val out = assertDecryptFails(tampered, "Decryption failed")
            assertEquals("offset=$offset", 0, out.size())
        }
    }

    @Test
    fun tamperedPaddingRegionByteFailsAuthentication() {
        val encrypted = encryptPaddedFast(ByteArray(100) { 0x5A })
        // Header 32 + length 4 = 36; encrypted prefix is 8 bytes (36..43), real plaintext is
        // 100 bytes (44..143), padding is 144..4139, tag is 4140..4155.
        for (offset in listOf(36 + 8 + 100, 36 + 8 + 4095, 36 + 8 + 4096 + 15)) {
            val tampered = encrypted.copyOf()
            tampered[offset] = (tampered[offset].toInt() xor 0x01).toByte()
            val out = assertDecryptFails(tampered, "Decryption failed")
            assertEquals("offset=$offset", 0, out.size())
        }
    }

    @Test
    fun nonZeroPaddingIsRejectedEvenWhenAuthenticationSucceeds() {
        val plain = ByteArray(100) { 0x2A }
        val bad = encryptPaddedFast(plain, paddingByte = 1)
        val out = ByteArrayOutputStream()
        val e = assertThrows(IOException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(bad), out, pass)
        }
        assertTrue("message was: ${e.message}", e.message!!.contains("non-zero padding"))
        assertEquals("real bytes in a chunk with bad padding must not be released", 0, out.size())

        // Padding in a later chunk is caught after earlier verified chunks; the
        // second chunk's real bytes are withheld too. Chunk 0 holds 8 prefix +
        // 65_528 real bytes; chunk 1 holds 4_472 real bytes + 3_728 padding bytes.
        val multi = ByteArray(70_000) { (it % 97).toByte() }
        val badMulti = encryptPaddedFast(multi, paddingByte = 1)
        val outMulti = ByteArrayOutputStream()
        val e2 = assertThrows(IOException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(badMulti), outMulti, pass)
        }
        assertTrue("message was: ${e2.message}", e2.message!!.contains("non-zero padding"))
        assertEquals((FileCrypto.CHUNK_SIZE - 8).toLong(), outMulti.size().toLong())
    }

    @Test
    fun forgedWds4LengthPrefixIsValidated() {
        val plain = ByteArray(100) { 0x2A }
        // Declared length outside 0..MAX_PLAIN_SIZE is rejected as soon as the prefix decrypts.
        for (bad in listOf(-1L, FileCrypto.MAX_PLAIN_SIZE + 1, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val forged = encryptPaddedFast(plain, declaredLength = bad)
            val out = assertDecryptFails(forged, "Invalid encrypted file (plain length)")
            assertEquals("declared=$bad", 0, out.size())
        }
        // Huge in-range declared length on a tiny body: fails at the terminal chunk
        // without allocating or emitting based on the declared size.
        val huge = encryptPaddedFast(plain, declaredLength = FileCrypto.MAX_PLAIN_SIZE)
        val hugeOut = ByteArrayOutputStream()
        val e = assertThrows(IOException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(huge), hugeOut, pass)
        }
        assertTrue("message was: ${e.message}", e.message!!.contains("length mismatch"))
        assertTrue(
            "output must be bounded by the actual payload, was ${hugeOut.size()}",
            hugeOut.size() <= 8 + FileCrypto.paddedPlainSize(100),
        )
        // A declared length in a different bucket expects more payload than the body has.
        val wrongBucket = encryptPaddedFast(plain, declaredLength = 5000)
        val wrongOut = assertDecryptFails(wrongBucket, "Invalid encrypted file (length mismatch)")
        assertTrue(wrongOut.size() <= 8 + FileCrypto.paddedPlainSize(100))
        // A smaller same-bucket declared length treats old real bytes as padding -> rejected.
        val shrink = encryptPaddedFast(plain, declaredLength = 50)
        val shrinkOut = assertDecryptFails(shrink, "Invalid encrypted file (non-zero padding)")
        assertEquals(0, shrinkOut.size())
    }

    @Test
    fun paddedTruncationTrailingWrongPassphraseAndBadParamsAreRejected() {
        val plain = ByteArray(5000) { (it % 251).toByte() }
        val encrypted = encryptPaddedFast(plain)
        // 32-byte header, one 8216-byte ciphertext at 36..8251 (len 4 at 32..35),
        // 20-byte terminal at 8252..8271.
        assertEquals(FileCrypto.encryptedSizePadded(5000), encrypted.size.toLong())
        assertDecryptFails(encrypted.copyOf(10), "Truncated encrypted file header")
        assertDecryptFails(encrypted.copyOf(31), "Truncated encrypted file header")
        assertDecryptFails(encrypted.copyOf(36), "Truncated encrypted chunk")
        assertDecryptFails(encrypted.copyOf(36 + 100), "Truncated encrypted chunk")
        assertDecryptFails(encrypted.copyOf(8252), "Truncated encrypted file (no terminal chunk)")
        assertDecryptFails(encrypted.copyOf(encrypted.size - 1), "Truncated encrypted chunk")
        assertDecryptFails(encrypted + byteArrayOf(0x7F), "Trailing bytes after encrypted file")
        assertDecryptFails(
            encrypted,
            "Decryption failed (wrong passphrase or corrupted file)",
            "wrong",
        )
        val badIterations = encrypted.copyOf().also { ByteBuffer.wrap(it, 4, 4).putInt(1_000_000_000) }
        assertDecryptFails(badIterations, "Invalid encrypted file header (KDF parameters)")
        val tamperedIterations = encrypted.copyOf().also { ByteBuffer.wrap(it, 4, 4).putInt(599_999) }
        assertDecryptFails(tamperedIterations, "Decryption failed")
        val badLen = encrypted.copyOf().also { ByteBuffer.wrap(it, 32, 4).putInt(Int.MAX_VALUE) }
        assertDecryptFails(badLen, "Invalid encrypted chunk length")
        val tooSmall = encrypted.copyOf().also { ByteBuffer.wrap(it, 32, 4).putInt(4) }
        assertDecryptFails(tooSmall, "Invalid encrypted chunk length")

        // Dropping the final data chunk and keeping the terminal: nonce/AAD index mismatch.
        val multi = encryptPaddedFast(ByteArray(70_000) { (it % 251).toByte() })
        val firstChunkLen = 4 + FileCrypto.CHUNK_SIZE + 16
        val terminal = multi.copyOfRange(multi.size - 20, multi.size)
        val withoutSecondChunk = multi.copyOfRange(0, 32 + firstChunkLen) + terminal
        val out = assertDecryptFails(withoutSecondChunk, "Decryption failed")
        assertTrue(out.size() <= FileCrypto.CHUNK_SIZE)
    }

    @Test
    fun encryptPaddedRequiresExactInputSizeAndBoundedPlainSize() {
        val short = assertThrows(IOException::class.java) {
            FileCrypto.encryptPadded(ByteArrayInputStream(ByteArray(10)), ByteArrayOutputStream(), pass, 11)
        }
        assertTrue("message was: ${short.message}", short.message!!.contains("Unexpected end of input"))
        val long = assertThrows(IOException::class.java) {
            FileCrypto.encryptPadded(ByteArrayInputStream(ByteArray(12)), ByteArrayOutputStream(), pass, 10)
        }
        assertTrue("message was: ${long.message}", long.message!!.contains("Input has more than 10 bytes"))
        val zeroExtra = assertThrows(IOException::class.java) {
            FileCrypto.encryptPadded(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), pass, 0)
        }
        assertTrue("message was: ${zeroExtra.message}", zeroExtra.message!!.contains("Input has more than 0 bytes"))

        // Empty zero-size input is valid and round-trips.
        val emptyOut = ByteArrayOutputStream()
        FileCrypto.encryptPadded(ByteArrayInputStream(ByteArray(0)), emptyOut, pass, 0)
        assertEquals(emptyOut.size().toLong(), FileCrypto.encryptedSizePadded(0))
        assertEquals(0, decrypt(emptyOut.toByteArray()).size)

        // Negative / over-large sizes are rejected before any KDF work.
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.encryptPadded(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), pass, -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.encryptPadded(
                ByteArrayInputStream(ByteArray(0)),
                ByteArrayOutputStream(),
                pass,
                FileCrypto.MAX_PLAIN_SIZE + 1,
            )
        }
        assertThrows(IllegalArgumentException::class.java) { FileCrypto.paddedPlainSize(-1) }
        assertThrows(IllegalArgumentException::class.java) { FileCrypto.paddedPlainSize(FileCrypto.MAX_PLAIN_SIZE + 1) }
        assertThrows(IllegalArgumentException::class.java) { FileCrypto.encryptedSizePadded(-1) }
        assertThrows(IllegalArgumentException::class.java) { FileCrypto.encryptedSizes(-1, padded = true) }
        assertEquals(FileCrypto.MAX_PLAIN_SIZE, FileCrypto.paddedPlainSize(FileCrypto.MAX_PLAIN_SIZE))
    }

    @Test
    fun paddedPlainSizeCapKeepsCiphertextUnderDownloadLimit() {
        assertEquals(8L * 1024 * 1024 * 1024 - 8L * 1024 * 1024, FileCrypto.MAX_PLAIN_SIZE)
        val maxCipher = FileCrypto.encryptedSizePadded(FileCrypto.MAX_PLAIN_SIZE)
        assertTrue("max padded ciphertext $maxCipher must fit 8 GiB", maxCipher <= 8L * 1024 * 1024 * 1024)
        assertTrue(
            "max padded ciphertext $maxCipher must fit the engine download cap",
            maxCipher <= SyncEngine.MAX_REMOTE_DOWNLOAD_BYTES,
        )
        // The largest bucket-rounded value below the cap must also fit.
        assertEquals(maxCipher, FileCrypto.encryptedSizePadded(FileCrypto.MAX_PLAIN_SIZE - 1))
        assertThrows(IllegalArgumentException::class.java) {
            FileCrypto.encryptedSizePadded(FileCrypto.MAX_PLAIN_SIZE + 1)
        }
    }

    @Test
    fun paddedCiphertextHidesPlaintextPatternsAndUsesRandomSaltNonce() {
        val plain = "secret-data-secret-data-0123456789-ABCDEFGHIJKLMNOP".repeat(300).toByteArray()
        val a = encryptPadded(plain)
        val b = encryptPadded(plain)
        assertEquals("WDS4", String(a, 0, 4, Charsets.US_ASCII))
        assertFalse(a.contentEquals(b))
        assertFalse(a.copyOfRange(8, 24).contentEquals(b.copyOfRange(8, 24))) // salt
        assertFalse(a.copyOfRange(24, 32).contentEquals(b.copyOfRange(24, 32))) // baseNonce
        val hay = String(a, Charsets.ISO_8859_1)
        val needle = String(plain, Charsets.ISO_8859_1)
        assertFalse("plaintext leaked into ciphertext", hay.contains(needle))
        assertFalse(hay.contains(needle.substring(0, 24)))
        // Fixed parameters produce byte-identical output (internal test hook).
        val fixed1 = encryptPaddedFast(plain)
        val fixed2 = encryptPaddedFast(plain)
        assertArrayEquals(fixed1, fixed2)
        assertArrayEquals(plain, decrypt(fixed1))
    }

    @Test
    fun paddedEncryptAndDecryptStreamWithBoundedBuffers() {
        val plain = ByteArray(200_000) { (it % 251).toByte() }
        val cipherOut = ByteArrayOutputStream()
        val trackingOut = TrackingOutputStream(cipherOut)
        val trackingIn = TrackingInputStream(ByteArrayInputStream(plain))
        FileCrypto.encryptPadded(trackingIn, trackingOut, pass, plain.size.toLong())
        assertTrue("encrypt read request ${trackingIn.maxRequest}", trackingIn.maxRequest <= FileCrypto.CHUNK_SIZE)
        assertTrue("encrypt write ${trackingOut.maxWrite}", trackingOut.maxWrite <= FileCrypto.CHUNK_SIZE + 20)

        val cipher = cipherOut.toByteArray()
        val decryptOut = ByteArrayOutputStream()
        val decryptTrackingOut = TrackingOutputStream(decryptOut)
        val decryptIn = TrackingInputStream(ByteArrayInputStream(cipher))
        FileCrypto.decrypt(decryptIn, decryptTrackingOut, pass)
        assertTrue("decrypt read request ${decryptIn.maxRequest}", decryptIn.maxRequest <= FileCrypto.CHUNK_SIZE + 20)
        assertTrue("decrypt write ${decryptTrackingOut.maxWrite}", decryptTrackingOut.maxWrite <= FileCrypto.CHUNK_SIZE)
        assertTrue("no whole-file buffering", trackingIn.maxRequest < plain.size)
        assertArrayEquals(plain, decryptOut.toByteArray())
    }

    @Test
    fun wds3Wds2AndWds4AreAllAutoDetectedWithUnchangedLegacySizes() {
        val plain = "legacy compatibility".toByteArray()
        val v3 = encrypt(plain)
        val v2 = encrypt(plain, legacyV2 = true)
        val v4 = encryptPaddedFast(plain)
        assertEquals("WDS3", String(v3, 0, 4, Charsets.US_ASCII))
        assertEquals("WDS2", String(v2, 0, 4, Charsets.US_ASCII))
        assertEquals("WDS4", String(v4, 0, 4, Charsets.US_ASCII))
        assertArrayEquals(plain, decrypt(v3))
        assertArrayEquals(plain, decrypt(v2))
        assertArrayEquals(plain, decrypt(v4))
        val size = plain.size.toLong()
        assertEquals(
            listOf(FileCrypto.encryptedSize(size), FileCrypto.encryptedSize(size) - 4),
            FileCrypto.encryptedSizes(size),
        )
        assertTrue(FileCrypto.encryptedSizes(size, padded = true).contains(v4.size.toLong()))
    }

    @Test
    fun legacyWds2CiphertextTamperAndTruncationAreRejected() {
        val plain = ByteArray(150_000) { (it % 251).toByte() }
        val legacy = encrypt(plain, legacyV2 = true)
        assertEquals("WDS2", String(legacy, 0, 4, Charsets.US_ASCII))
        // WDS2 header is 28 bytes; first chunk length is at 28..31, ciphertext starts at 32.
        val tampered = legacy.copyOf()
        tampered[32] = (tampered[32].toInt() xor 0xFF).toByte()
        val out = assertDecryptFails(tampered, "Decryption failed")
        assertEquals("no plaintext before first tag verifies", 0, out.size())
        assertDecryptFails(legacy.copyOf(10), "Truncated encrypted file header")
        assertDecryptFails(legacy.copyOf(28), "Truncated encrypted file (no terminal chunk)")
        assertDecryptFails(legacy.copyOf(32 + 100), "Truncated encrypted chunk")
        assertDecryptFails(legacy.copyOf(legacy.size - 20), "Truncated encrypted file (no terminal chunk)")
        assertDecryptFails(legacy.copyOf(legacy.size - 1), "Truncated encrypted chunk")
        assertDecryptFails(legacy + byteArrayOf(1), "Trailing bytes after encrypted file")
        assertDecryptFails(legacy, "Decryption failed", "wrong")
        val badLen = legacy.copyOf().also { ByteBuffer.wrap(it, 28, 4).putInt(Int.MAX_VALUE) }
        assertDecryptFails(badLen, "Invalid encrypted chunk length")
        // Tampering a later chunk fails after at most the verified earlier chunks.
        val later = legacy.copyOf()
        later[legacy.size / 2] = (later[legacy.size / 2].toInt() xor 1).toByte()
        val outLater = assertDecryptFails(later, "Decryption failed")
        assertTrue(outLater.size() <= FileCrypto.CHUNK_SIZE)
        // WDS2 still decrypts untampered.
        assertArrayEquals(plain, decrypt(legacy))
    }
}
