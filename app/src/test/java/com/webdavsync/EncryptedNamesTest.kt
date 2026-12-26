package com.webdavsync

import com.webdavsync.sync.EncryptedNames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class EncryptedNamesTest {

    private val pass = "correct horse battery staple"
    private val fileKey = EncryptedNames.deriveKey(pass)
    private val dirKey = EncryptedNames.deriveFolderKey(pass)

    @Test
    fun folderKeyIsDeterministicAndDomainSeparatedFromFileKey() {
        assertEquals("wds1-", EncryptedNames.PREFIX)
        assertEquals("wdsd1-", EncryptedNames.DIR_PREFIX)
        assertArrayEquals(fileKey.encoded, EncryptedNames.deriveKey(pass).encoded)
        assertArrayEquals(dirKey.encoded, EncryptedNames.deriveFolderKey(pass).encoded)
        assertFalse(
            "file and folder keys must differ even for the same passphrase",
            fileKey.encoded.contentEquals(dirKey.encoded),
        )
        assertFalse(dirKey.encoded.contentEquals(EncryptedNames.deriveFolderKey("another passphrase").encoded))
    }

    @Test
    fun folderTokensRoundTripAsciiUnicodeEmojiAndSpaces() {
        val names = listOf(
            "Documents",
            "Фото и видео",
            "📁 emoji folder",
            "with spaces and (parens)",
            "leading-dot.hidden",
            "a_b-c.d",
            "日本語フォルダ",
        )
        for (name in names) {
            val token = EncryptedNames.encryptFolderName(name, dirKey)
            assertTrue("prefix: $token", token.startsWith(EncryptedNames.DIR_PREFIX))
            assertTrue(EncryptedNames.isEncryptedFolderName(token))
            assertFalse(EncryptedNames.isEncryptedName(token))
            assertTrue("max length: ${token.length}", token.length <= 240)
            assertFalse("plaintext leaked: $token", token.contains(name))
            assertTrue(
                "base64url body",
                token.removePrefix(EncryptedNames.DIR_PREFIX).all { it.isLetterOrDigit() || it == '_' || it == '-' },
            )
            assertEquals(name, EncryptedNames.decryptFolderName(token, dirKey))
            // Random IV: repeated encryptions differ but both decrypt.
            val second = EncryptedNames.encryptFolderName(name, dirKey)
            assertNotEquals(token, second)
            assertEquals(name, EncryptedNames.decryptFolderName(second, dirKey))
        }
    }

    @Test
    fun longFolderNamesThrowIOExceptionAtTokenLimit() {
        // Prefix is 6 chars; 147-byte name -> 234-char body -> 240-char token.
        // 148-byte name -> 241 chars, over the 240-char limit.
        val maxName = "a".repeat(147)
        val token = EncryptedNames.encryptFolderName(maxName, dirKey)
        assertTrue(token.length <= 240)
        assertEquals(maxName, EncryptedNames.decryptFolderName(token, dirKey))

        val tooLong = assertThrows(IOException::class.java) {
            EncryptedNames.encryptFolderName("a".repeat(148), dirKey)
        }
        assertTrue("message was: ${tooLong.message}", tooLong.message!!.contains("Folder name is too long"))
        val muchTooLong = assertThrows(IOException::class.java) {
            EncryptedNames.encryptFolderName("folder-".repeat(60), dirKey)
        }
        assertTrue("message was: ${muchTooLong.message}", muchTooLong.message!!.contains("too long"))
    }

    @Test
    fun wrongKeyAndPlaintextInputsReturnNull() {
        val token = EncryptedNames.encryptFolderName("Photos", dirKey)
        assertNull("wrong domain (file) key", EncryptedNames.decryptFolderName(token, fileKey))
        assertNull("wrong passphrase key", EncryptedNames.decryptFolderName(token, EncryptedNames.deriveFolderKey("wrong")))
        // Legacy plaintext folder names are not tokens; callers fall back to the raw name.
        assertNull(EncryptedNames.decryptFolderName("Photos", dirKey))
        assertNull(EncryptedNames.decryptFolderName("", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wdsd1-", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wdsd1-!!!!", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wdsd1-AAAA", dirKey))
        // Legacy plaintext folder names that merely start with the token prefix.
        assertNull(EncryptedNames.decryptFolderName("wdsd1-legacy-folder", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wdsd1-My Documents", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wdsd1-AAAAAAAAAAAAAAAAAAAA", dirKey))
        assertNull(EncryptedNames.decryptFolderName("wds1-not-a-folder-token", dirKey))
    }

    @Test
    fun folderKeyUsesDomainSeparatedSaltAndStrongerIterations() {
        val expectedFolder = pbkdf2(pass, "webdav-sync-dirname-v1", 600_000)
        assertArrayEquals(expectedFolder, dirKey.encoded)
        val expectedFile = pbkdf2(pass, "webdav-sync-filename-v1", 120_000)
        assertArrayEquals(expectedFile, fileKey.encoded)
        assertFalse(expectedFolder.contentEquals(expectedFile))
    }

    private fun pbkdf2(passphrase: String, salt: String, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt.toByteArray(Charsets.UTF_8), iterations, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    @Test
    fun tamperedTokensReturnNull() {
        val token = EncryptedNames.encryptFolderName("Reports 2026", dirKey)
        // Flip non-final base64url chars (their bits are all significant) so decoding changes.
        assertNull(EncryptedNames.decryptFolderName(flipChar(token, EncryptedNames.DIR_PREFIX.length + 3), dirKey))
        assertNull(EncryptedNames.decryptFolderName(flipChar(token, token.length / 2), dirKey))
        assertNull(EncryptedNames.decryptFolderName(token.dropLast(1), dirKey))
        assertNull(EncryptedNames.decryptFolderName(token + "AAAA", dirKey))
        assertNull(EncryptedNames.decryptFolderName(token.removePrefix(EncryptedNames.DIR_PREFIX), dirKey))
    }

    private fun flipChar(text: String, index: Int): String {
        val replacement = if (text[index] == 'A') 'B' else 'A'
        return text.substring(0, index) + replacement + text.substring(index + 1)
    }

    @Test
    fun unsafeDecryptedFolderNamesAreRejected() {
        // Encrypting is not gated on safety, so these tokens exist but must
        // never be returned as a logical folder name.
        val unsafe = listOf(
            "",
            ".",
            "..",
            "a/b",
            "a\\b",
            "nul\u0000byte",
            "line\nbreak",
            "tab\tchar",
            "del\u007Fchar",
        )
        for (name in unsafe) {
            val token = EncryptedNames.encryptFolderName(name, dirKey)
            assertTrue(token.startsWith(EncryptedNames.DIR_PREFIX))
            assertNull(
                "expected rejection of ${name.map { it.code }}",
                EncryptedNames.decryptFolderName(token, dirKey),
            )
        }
    }

    @Test
    fun fileAndFolderTokensAreNotInterchangeable() {
        val fileToken = EncryptedNames.encryptFileName("photo.jpg", fileKey)
        val folderToken = EncryptedNames.encryptFolderName("Photos", dirKey)
        assertNull(EncryptedNames.decryptFolderName(fileToken, dirKey))
        assertNull(EncryptedNames.decryptFolderName(fileToken, fileKey))
        assertNull(EncryptedNames.decryptFileName(folderToken, fileKey))
        assertNull(EncryptedNames.decryptFileName(folderToken, dirKey))
        assertTrue(EncryptedNames.isEncryptedName(fileToken))
        assertFalse(EncryptedNames.isEncryptedFolderName(fileToken))
        assertTrue(EncryptedNames.isEncryptedFolderName(folderToken))
        assertFalse(EncryptedNames.isEncryptedName(folderToken))
    }

    @Test
    fun existingFileNameBehaviorIsUnchanged() {
        val token = EncryptedNames.encryptFileName("photo.jpg", fileKey)
        assertTrue(token.startsWith(EncryptedNames.PREFIX))
        assertTrue(EncryptedNames.isEncryptedName(token))
        assertEquals("photo.jpg", EncryptedNames.decryptFileName(token, fileKey))
        assertFalse(token.contains("photo.jpg"))
        assertNull(EncryptedNames.decryptFileName("photo.jpg", fileKey))
        assertNull(EncryptedNames.decryptFileName(token, EncryptedNames.deriveKey("wrong passphrase")))
        assertNull(EncryptedNames.decryptFileName(flipChar(token, EncryptedNames.PREFIX.length + 3), fileKey))
        // Prefix is 5 chars; 148-byte name -> 235-char body -> 240-char token.
        val maxFileName = "a".repeat(148)
        assertEquals(
            maxFileName,
            EncryptedNames.decryptFileName(EncryptedNames.encryptFileName(maxFileName, fileKey), fileKey),
        )
        val tooLong = assertThrows(IOException::class.java) {
            EncryptedNames.encryptFileName("x".repeat(149), fileKey)
        }
        assertTrue("message was: ${tooLong.message}", tooLong.message!!.contains("File name is too long"))
    }
}
