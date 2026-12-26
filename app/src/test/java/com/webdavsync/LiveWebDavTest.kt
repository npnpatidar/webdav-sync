package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.sync.WebDavClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Live-server integration test (opt-in). Skipped unless env vars are set:
 *
 *   WEBDAV_TEST_URL=http://127.0.0.1:18080 \
 *   WEBDAV_TEST_USER=testuser WEBDAV_TEST_PASSWORD=testpass \
 *   ./gradlew :app:testDebugUnitTest --tests '*LiveWebDavTest*'
 *
 * Local throwaway server used for development:
 *   mkdir -p /tmp/opencode/webdav-test-root
 *   rclone serve webdav /tmp/opencode/webdav-test-root \
 *     --addr 127.0.0.1:18080 --user testuser --pass testpass
 *
 * Everything is written under a unique folder and deleted afterwards.
 */
class LiveWebDavTest {

    private lateinit var client: WebDavClient
    private lateinit var folder: String
    private val created = mutableListOf<String>()

    @Before
    fun setUp() {
        val url = System.getenv("WEBDAV_TEST_URL")
        val user = System.getenv("WEBDAV_TEST_USER")
        val password = System.getenv("WEBDAV_TEST_PASSWORD")
        assumeTrue(
            "live WebDAV test skipped: set WEBDAV_TEST_URL, WEBDAV_TEST_USER and WEBDAV_TEST_PASSWORD",
            !url.isNullOrBlank() && !user.isNullOrBlank() && !password.isNullOrBlank(),
        )
        client = WebDavClient(url!!.trimEnd('/'), user!!, password!!)
        folder = "wds-live-test-${System.currentTimeMillis()}"
    }

    @After
    fun cleanup() {
        // JUnit 4 still runs @After after an assumption failure in @Before,
        // when client/folder are not initialised; don't touch them then.
        if (!::client.isInitialized || !::folder.isInitialized) return
        // Best-effort cleanup, deepest paths first so parents become empty;
        // the top folder is removed last by its reverse-depth ordering below.
        val ordered = (created + folder).distinct()
            .sortedByDescending { it.count { c -> c == '/' } }
        ordered.forEach { runCatching { client.delete(it) } }
    }

    private fun putBytes(remotePath: String, bytes: ByteArray) {
        created += remotePath
        client.put(remotePath, bytes.toRequestBody("application/octet-stream".toMediaType()))
    }

    private fun getBytes(remotePath: String): ByteArray =
        client.openGet(remotePath).use { it.bytes() }

    private fun ensure(path: String) {
        created += path
        client.ensureCollection(path)
    }

    @Test
    fun plainRoundTripAndSecondClientSeesSameData() {
        assertTrue(client.testConnection())
        ensure("$folder/sub dir")

        val text = "hello webdav ünïcode ✓".toByteArray(Charsets.UTF_8)
        val photo = ByteArray(200_000) { ((it * 31) % 251).toByte() }
        putBytes("$folder/notes.txt", text)
        putBytes("$folder/phöto 2026.jpg", photo)
        putBytes("$folder/sub dir/nested.bin", photo)
        putBytes("$folder/empty.txt", ByteArray(0))

        // HEAD sizes are exact. (Regression: we request identity encoding —
        // a gzipping server otherwise reports the compressed HEAD length.)
        assertEquals(text.size.toLong(), client.headSize("$folder/notes.txt"))
        assertEquals(photo.size.toLong(), client.headSize("$folder/phöto 2026.jpg"))
        assertEquals(0L, client.headSize("$folder/empty.txt"))

        // Listing sees files + the sub-directory, with decoded names.
        val top = client.list(folder)
        val names = top.map { it.fileName }.toSet()
        assertTrue("top=$names", names.containsAll(setOf("notes.txt", "phöto 2026.jpg", "empty.txt", "sub dir")))
        val sub = client.list("$folder/sub dir")
        assertTrue(sub.any { it.fileName == "nested.bin" && it.size == photo.size.toLong() })

        // Byte-exact downloads, including unicode/space names and empty file.
        assertArrayEquals(text, getBytes("$folder/notes.txt"))
        assertArrayEquals(photo, getBytes("$folder/phöto 2026.jpg"))
        assertArrayEquals(photo, getBytes("$folder/sub dir/nested.bin"))
        assertArrayEquals(ByteArray(0), getBytes("$folder/empty.txt"))

        // A second client (another device) reads the same bytes.
        val url = System.getenv("WEBDAV_TEST_URL")!!.trimEnd('/')
        val user = System.getenv("WEBDAV_TEST_USER")!!
        val password = System.getenv("WEBDAV_TEST_PASSWORD")!!
        val otherDevice = WebDavClient(url, user, password)
        assertArrayEquals(
            photo,
            otherDevice.openGet("$folder/phöto 2026.jpg").use { it.bytes() },
        )
    }

    @Test
    fun encryptedRoundTripWrongPassphraseAndTamper() {
        ensure(folder)
        val plain = ByteArray(150_000) { (it % 251).toByte() }
        val encryptedOut = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), encryptedOut, "correct passphrase")
        val encrypted = encryptedOut.toByteArray()
        assertEquals(FileCrypto.encryptedSize(plain.size.toLong()), encrypted.size.toLong())

        putBytes("$folder/secret.txt.enc", encrypted)
        assertEquals(
            encrypted.size.toLong(),
            client.headSize("$folder/secret.txt.enc"),
        )

        val downloaded = getBytes("$folder/secret.txt.enc")
        val decrypted = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(downloaded), decrypted, "correct passphrase")
        assertArrayEquals(plain, decrypted.toByteArray())

        // Wrong passphrase must fail loudly, never yield plausible plaintext.
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(
                ByteArrayInputStream(downloaded), ByteArrayOutputStream(), "wrong passphrase",
            )
        }

        // Tamper one byte on the server (delete + re-put), download must fail.
        val tampered = downloaded.copyOf()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 1).toByte()
        client.delete("$folder/secret.txt.enc")
        putBytes("$folder/secret.txt.enc", tampered)
        val tamperedDownload = getBytes("$folder/secret.txt.enc")
        assertThrows(Exception::class.java) {
            FileCrypto.decrypt(
                ByteArrayInputStream(tamperedDownload), ByteArrayOutputStream(), "correct passphrase",
            )
        }
    }

    @Test
    fun missingFolderListThrowsAndBadCredentialsFail() {
        assertThrows(Exception::class.java) {
            client.list("$folder-does-not-exist")
        }
        val url = System.getenv("WEBDAV_TEST_URL")!!.trimEnd('/')
        val bad = WebDavClient(url, "testuser", "definitely-wrong-password")
        assertEquals(false, bad.testConnection())
    }

    @Test
    fun putRefusesToOverwriteAnExistingRemoteFileWhenServerEnforcesPreconditions() {
        ensure(folder)
        putBytes("$folder/race.txt", "first device".toByteArray())
        val err = runCatching {
            client.put(
                "$folder/race.txt",
                "second device".toRequestBody("application/octet-stream".toMediaType()),
            )
        }.exceptionOrNull()
        if (err == null) {
            // rclone serve webdav ignores If-None-Match; Nextcloud enforces it.
            // The header + 412 handling itself is covered by WebDavClientTest.
            assumeTrue("server does not enforce If-None-Match on PUT", false)
        }
        val message = err!!.message.orEmpty()
        assertTrue("unexpected message: $message", message.contains("412"))
        assertArrayEquals("first device".toByteArray(), getBytes("$folder/race.txt"))
    }

    @Test
    fun ensureCollectionIsIdempotentOnLiveServer() {
        ensure("$folder/a/b")
        ensure("$folder/a/b") // second time: already exists everywhere
        putBytes("$folder/a/b/deep.txt", "deep".toByteArray())
        assertArrayEquals("deep".toByteArray(), getBytes("$folder/a/b/deep.txt"))
    }
}
