package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppState
import com.webdavsync.data.SyncMode
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.Checksum
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.Quota
import com.webdavsync.sync.QuotaPreflight
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.WebDavClient
import com.webdavsync.worker.NotificationContentBuilder
import com.webdavsync.worker.WorkerDecision
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

class QuotaAndChecksumTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    private fun client(path: String = "/dav/"): WebDavClient =
        WebDavClient(server.url(path).toString(), "alice", "s3cret")

    private fun takeRequest() =
        server.takeRequest(2, TimeUnit.SECONDS) ?: error("timed out waiting for request")

    private fun quotaXml(
        props: String,
        href: String = "/dav/",
    ): MockResponse = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(
            """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response>""" +
                "<d:href>$href</d:href><d:propstat><d:prop>$props</d:prop>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
        )

    // ---- DAV-08 pure quota helpers -----------------------------------------

    @Test
    fun quotaValidationFormattingAndPercent() {
        assertEquals("0 B", Quota.formatBytes(0))
        assertEquals("1.0 KiB", Quota.formatBytes(1024))
        assertEquals("1.0 MiB", Quota.formatBytes(1024L * 1024L))
        assertEquals("Unknown", Quota.formatBytes(-1))

        assertNull(Quota.normalizeBytes(-1))
        assertEquals(5L, Quota.normalizeBytes(5L))
        assertEquals(300L, Quota.totalBytes(100L, 200L))
        assertNull(Quota.totalBytes(-1L, 2L))
        assertNull(Quota.totalBytes(1L, Long.MAX_VALUE))
        assertNull(Quota.totalBytes(0L, 0L)?.let { Quota.usedPercent(0L, 0L) })
        assertEquals(75.0, Quota.usedPercent(25L, 75L)!!, 0.0001)
        assertEquals("75.0%", Quota.formatPercent(75.0))
        assertNull(Quota.usedPercent(null, 75L))
        assertNull(Quota.usedPercent(25L, null))

        val caps = ServerCapabilities(
            quotaSupported = true,
            quotaAvailableBytes = 1024L,
            quotaUsedBytes = 1024L,
        )
        val fromCaps = QuotaResult.fromCapabilities(caps)!!
        assertTrue(fromCaps.supported)
        assertEquals(1024L, fromCaps.availableBytes)
        assertEquals(50.0, fromCaps.usedPercent!!, 0.0001)
        assertNull(QuotaResult.fromCapabilities(ServerCapabilities()))
        // Unsafe negative persisted values are dropped (never treated as 0).
        val negative = QuotaResult.fromCapabilities(
            ServerCapabilities(quotaSupported = true, quotaAvailableBytes = -5, quotaUsedBytes = -1),
        )!!
        assertTrue(negative.supported)
        assertNull(negative.availableBytes)
        assertNull(negative.usedBytes)
        assertTrue(QuotaResult().hasValues.not())
    }

    @Test
    fun quotaPreflightDecisionMatrix() {
        val good = QuotaResult(supported = true, availableBytes = 100L, usedBytes = 10L)
        assertEquals(
            QuotaPreflight.Allowed(100L, 100L),
            Quota.evaluateUploadPreflight(good, 100L, allSizesKnown = true),
        )
        val blocked = Quota.evaluateUploadPreflight(good, 101L)
        assertTrue(blocked is QuotaPreflight.Insufficient)
        assertEquals(
            "Upload blocked: server quota remaining 100 bytes < planned 101 bytes",
            (blocked as QuotaPreflight.Insufficient).message,
        )
        // Unknown sizes still block when the known lower bound overflows quota.
        assertTrue(Quota.evaluateUploadPreflight(good, 101L, allSizesKnown = false) is QuotaPreflight.Insufficient)
        assertTrue(Quota.evaluateUploadPreflight(good, 5L, allSizesKnown = false) is QuotaPreflight.Unknown)
        assertTrue(
            Quota.evaluateUploadPreflight(
                QuotaResult(supported = true, availableBytes = Long.MAX_VALUE, usedBytes = 0L),
                Long.MAX_VALUE,
                allSizesKnown = true,
                plannedBytesOverflow = true,
            ) is QuotaPreflight.Insufficient,
        )
        // Unsupported/malformed/error/absent quota fail open (Unknown).
        assertTrue(Quota.evaluateUploadPreflight(null, 5L) is QuotaPreflight.Unknown)
        assertTrue(Quota.evaluateUploadPreflight(QuotaResult(supported = false), 5L) is QuotaPreflight.Unknown)
        assertTrue(Quota.evaluateUploadPreflight(QuotaResult(supported = true), 5L) is QuotaPreflight.Unknown)
        assertTrue(
            Quota.evaluateUploadPreflight(
                QuotaResult(supported = false, error = "network down"), 5L,
            ) is QuotaPreflight.Unknown,
        )
        // Fetch only when uploads are planned and the persisted report did not
        // explicitly say quota is unsupported.
        assertFalse(Quota.shouldFetchForPreflight(ServerCapabilities(quotaSupported = true), false))
        assertFalse(Quota.shouldFetchForPreflight(ServerCapabilities(quotaSupported = false), true))
        assertTrue(Quota.shouldFetchForPreflight(ServerCapabilities(quotaSupported = true), true))
        assertTrue(Quota.shouldFetchForPreflight(null, true))
    }

    // ---- DAV-08 client fetchQuota ------------------------------------------

    @Test
    fun fetchQuotaUsesRootDepthZeroPropfindAndParsesValues() {
        server.enqueue(
            quotaXml(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:quota-available-bytes>1048576</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>262144</d:quota-used-bytes>",
            ),
        )
        val result = client().fetchQuota()
        assertTrue(result.supported)
        assertEquals(1_048_576L, result.availableBytes)
        assertEquals(262_144L, result.usedBytes)
        assertNull(result.error)
        assertEquals(20.0, result.usedPercent!!, 0.0001)
        assertEquals(1, server.requestCount)
        val request = takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("/dav/", request.path)
        assertEquals("0", request.getHeader("Depth"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("quota-available-bytes"))
        assertTrue(body.contains("quota-used-bytes"))
        assertTrue(body.contains("resourcetype"))
    }

    @Test
    fun fetchQuotaMalformedUnsupportedAndHttpFailuresReturnStructuredResult() {
        // Malformed XML in a 207 is a protocol error, not a throw.
        server.enqueue(MockResponse().setResponseCode(207).setBody("<html>captive portal</html>"))
        val malformed = client().fetchQuota()
        assertFalse(malformed.supported)
        assertTrue(malformed.error!!.contains("not a WebDAV multistatus"))
        takeRequest()

        // Malformed/negative values are dropped to null.
        server.enqueue(
            quotaXml(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:quota-available-bytes>-5</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>oops</d:quota-used-bytes>",
            ),
        )
        val badValues = client().fetchQuota()
        assertTrue(badValues.supported)
        assertNull(badValues.availableBytes)
        assertNull(badValues.usedBytes)
        takeRequest()

        // Mixed valid/negative/overflow fields: invalid values drop to null.
        server.enqueue(
            quotaXml(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:quota-available-bytes>100</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>-7</d:quota-used-bytes>",
            ),
        )
        val mixedValues = client().fetchQuota()
        assertTrue(mixedValues.supported)
        assertEquals(100L, mixedValues.availableBytes)
        assertNull(mixedValues.usedBytes)
        assertNull(mixedValues.totalBytes)
        assertNull(mixedValues.usedPercent)
        takeRequest()

        server.enqueue(
            quotaXml(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:quota-available-bytes>999999999999999999999999999</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>not-a-number</d:quota-used-bytes>",
            ),
        )
        val overflowValues = client().fetchQuota()
        assertTrue(overflowValues.supported)
        assertNull(overflowValues.availableBytes)
        assertNull(overflowValues.usedBytes)
        assertNull(overflowValues.usedPercent)
        takeRequest()

        // Missing quota props -> unsupported with a clear error; no throw.
        server.enqueue(
            quotaXml("<d:resourcetype><d:collection/></d:resourcetype>"),
        )
        val unsupported = client().fetchQuota()
        assertFalse(unsupported.supported)
        assertTrue(unsupported.error!!.contains("did not report quota"))
        takeRequest()

        // HTTP errors map without throwing.
        server.enqueue(MockResponse().setResponseCode(403))
        val forbidden = client().fetchQuota()
        assertFalse(forbidden.supported)
        assertTrue(forbidden.error!!.contains("forbidden (403)"))
        takeRequest()
    }

    @Test
    fun fetchQuotaHandlesRedirectNetworkFailureAndCancellation() {
        // Redirects are diagnosed (not followed) and returned as structured errors.
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader("Location", "https://nas.example/dav/"),
        )
        val redirect = client().fetchQuota()
        assertFalse(redirect.supported)
        assertTrue(redirect.error!!.contains("redirects (HTTP 302)"))
        assertTrue(redirect.error!!.contains("https://nas.example/dav/"))
        takeRequest()

        // Network failure maps to structured error without throwing.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val network = client().fetchQuota()
        assertFalse(network.supported)
        assertNotNull(network.error)

        // Interrupted/cancelled calls propagate CancellationException, not QuotaResult.error.
        val cancelClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.call().cancel()
                chain.proceed(chain.request())
            }
            .build()
        val cancelled = try {
            WebDavClient(
                server.url("/dav/").toString(), "alice", "s3cret", http = cancelClient,
            ).fetchQuota()
            null
        } catch (e: Throwable) {
            e
        }
        assertTrue(cancelled is CancellationException)

        val interrupted = try {
            Thread.currentThread().interrupt()
            client().fetchQuota()
            null
        } catch (e: Throwable) {
            e
        } finally {
            Thread.interrupted()
        }
        assertTrue(interrupted is CancellationException)
    }

    @Test
    fun quotaUploadWireBytesMatchesEncryptionLayoutAndOverflowSafety() {
        assertEquals(10L, Quota.uploadWireBytes(10L, encrypted = false, padEncryptedSizes = false))
        assertNull(Quota.uploadWireBytes(-1L, encrypted = false, padEncryptedSizes = false))
        assertEquals(
            FileCrypto.encryptedSize(10L),
            Quota.uploadWireBytes(10L, encrypted = true, padEncryptedSizes = false),
        )
        assertEquals(
            FileCrypto.encryptedSizePadded(10L),
            Quota.uploadWireBytes(10L, encrypted = true, padEncryptedSizes = true),
        )
        assertEquals(
            FileCrypto.encryptedSizePadded(4096L),
            Quota.uploadWireBytes(4096L, encrypted = true, padEncryptedSizes = true),
        )
        assertEquals(
            FileCrypto.encryptedSizePadded(4097L),
            Quota.uploadWireBytes(4097L, encrypted = true, padEncryptedSizes = true),
        )
        val overPaddedLimit = FileCrypto.MAX_PLAIN_SIZE + 1L
        assertEquals(
            FileCrypto.encryptedSize(overPaddedLimit),
            Quota.uploadWireBytes(overPaddedLimit, encrypted = true, padEncryptedSizes = true),
        )
        assertNull(Quota.uploadWireBytes(Long.MAX_VALUE, encrypted = true, padEncryptedSizes = false))
        assertNull(
            Quota.uploadWireBytes(Long.MAX_VALUE - 20L, encrypted = true, padEncryptedSizes = true),
        )
    }

    @Test
    fun engineQuotaPreflightUsesExactPaddedAndUnpaddedCiphertextSizes() {
        val passphrase = "quota-pass"
        // Padded WDS4 upload: plaintext 1 byte fits a tiny quota, ciphertext
        // (~4 KiB) does not -> blocked before any upload/remote dir creation.
        val padded = EngineFixture()
        val paddedRoot = padded.tree()
        val paddedRule = padded.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true,
            padEncryptedSizes = true, passphrase = passphrase,
        )
        padded.setState(listOf(paddedRule))
        padded.fs.addFile(paddedRoot, "a.txt", "x".toByteArray(), modified = 500L)
        val paddedWire = FileCrypto.encryptedSizePadded(1L)
        assertTrue(paddedWire > 100L)
        padded.remote.quotaResult = QuotaResult(supported = true, availableBytes = 100L, usedBytes = 0L)
        val paddedSummary = sync(padded)
        assertEquals(1, paddedSummary.errors)
        assertEquals(0, paddedSummary.uploaded)
        assertEquals(1, paddedSummary.quotaBlockedUploads)
        assertEquals(1, padded.remote.quotaCalls)
        assertTrue(padded.remote.files.isEmpty())
        assertTrue(padded.remote.ensuredCalls.isEmpty())
        assertTrue(paddedSummary.messages.any {
            it.contains("Upload blocked: server quota remaining 100 bytes < planned $paddedWire bytes")
        })

        // Sufficient padded quota allows the upload with exact WDS4 wire size.
        val allowed = EngineFixture()
        val allowedRoot = allowed.tree()
        val allowedRule = allowed.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true,
            padEncryptedSizes = true, passphrase = passphrase,
        )
        allowed.setState(listOf(allowedRule))
        allowed.fs.addFile(allowedRoot, "a.txt", "x".toByteArray(), modified = 500L)
        allowed.remote.quotaResult = QuotaResult(
            supported = true, availableBytes = paddedWire, usedBytes = 0L,
        )
        val allowedSummary = sync(allowed)
        assertEquals(0, allowedSummary.errors)
        assertEquals(1, allowedSummary.uploaded)
        assertEquals(paddedWire, allowed.remote.files["vault/a.txt.enc"]!!.size.toLong())
        assertEquals(paddedWire, allowed.store.state.syncedFiles.single().remoteSize)

        // Unpadded encrypted upload: plaintext size fits quota but WDS3 ciphertext does not.
        val unpadded = EngineFixture()
        val unpaddedRoot = unpadded.tree()
        val unpaddedRule = unpadded.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true,
            padEncryptedSizes = false, passphrase = passphrase,
        )
        unpadded.setState(listOf(unpaddedRule))
        unpadded.fs.addFile(unpaddedRoot, "a.txt", ByteArray(10) { 3 }, modified = 500L)
        val unpaddedWire = FileCrypto.encryptedSize(10L)
        unpadded.remote.quotaResult = QuotaResult(supported = true, availableBytes = 10L, usedBytes = 0L)
        val unpaddedSummary = sync(unpadded)
        assertEquals(1, unpaddedSummary.errors)
        assertEquals(0, unpaddedSummary.uploaded)
        assertEquals(1, unpaddedSummary.quotaBlockedUploads)
        assertTrue(unpadded.remote.files.isEmpty())
        assertTrue(unpaddedSummary.messages.any {
            it.contains("Upload blocked: server quota remaining 10 bytes < planned $unpaddedWire bytes")
        })
    }

    @Test
    fun engineQuotaPreflightUsesCiphertextSizeForReplaceUploads() {
        val passphrase = "quota-pass"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", encryption = true,
            padEncryptedSizes = true, passphrase = passphrase, propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        val oldWire = FileCrypto.encryptedSizePadded(6L)
        f.remote.addFile("sync/a.txt.enc", ByteArray(oldWire.toInt()) { 7 }, modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = oldWire, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = null,
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 100L, usedBytes = 0L)

        val summary = sync(f)
        val expectedWire = FileCrypto.encryptedSizePadded(6L)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(1, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertEquals(oldWire, f.remote.files["sync/a.txt.enc"]!!.size.toLong())
        assertEquals(oldWire, f.store.state.syncedFiles.single().remoteSize)
        assertTrue(summary.messages.any {
            it.contains("Upload blocked: server quota remaining 100 bytes < planned $expectedWire bytes")
        })
    }

    @Test
    fun engineQuotaPreflightUsesCiphertextForConflictCopiesAndPreservesBothSides() {
        val passphrase = "quota-pass"
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", encryption = true,
            padEncryptedSizes = true, passphrase = passphrase, keepBothConflictCopies = true,
        )
        val local = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt.enc", ByteArray(100) { 9 }, modified = 600L)
        f.setState(listOf(rule))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 100L, usedBytes = 0L)

        val summary = sync(f)
        val expectedWire = FileCrypto.encryptedSizePadded(6L)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.conflicts)
        assertEquals(1, summary.quotaBlockedUploads)
        assertEquals(0, summary.uploaded)
        assertEquals(1, f.remote.quotaCalls)
        assertArrayEquals("ABCDEF".toByteArray(), local.content)
        assertEquals(100, f.remote.files["sync/a.txt.enc"]!!.size)
        assertTrue(f.fs.children(root).none { it.name?.contains(".conflict-") == true })
        assertTrue(summary.messages.any {
            it.contains("conflict copy a.txt failed") &&
                it.contains("Upload blocked: server quota remaining 100 bytes < planned $expectedWire bytes")
        })
    }

    @Test
    fun engineQuotaUnknownSizeFailsOpenButKnownOverflowBlocks() {
        // Unknown size alone fails open with a note.
        val unknown = EngineFixture()
        val unknownRoot = unknown.tree()
        val unknownRule = unknown.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        unknown.setState(listOf(unknownRule))
        val node = unknown.fs.addFile(unknownRoot, "u.bin", "hello".toByteArray(), modified = 500L)
        node.sizeUnknown = true
        unknown.remote.quotaResult = QuotaResult(supported = true, availableBytes = 1L, usedBytes = 0L)
        val unknownSummary = sync(unknown)
        assertEquals(0, unknownSummary.errors)
        assertEquals(1, unknownSummary.uploaded)
        assertEquals(0, unknownSummary.quotaBlockedUploads)
        assertArrayEquals("hello".toByteArray(), unknown.remote.files["up/u.bin"])
        assertTrue(unknownSummary.messages.any {
            it.contains("upload quota preflight skipped") && it.contains("unknown")
        })

        // A known lower bound over quota still blocks even with another unknown-size file.
        val overflow = EngineFixture()
        val overflowRoot = overflow.tree()
        val overflowRule = overflow.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        overflow.setState(listOf(overflowRule))
        overflow.fs.addFile(overflowRoot, "big.bin", ByteArray(100) { 1 }, modified = 500L)
        val unknownOther = overflow.fs.addFile(overflowRoot, "u.bin", "hi".toByteArray(), modified = 500L)
        unknownOther.sizeUnknown = true
        overflow.remote.quotaResult = QuotaResult(supported = true, availableBytes = 50L, usedBytes = 0L)
        val overflowSummary = sync(overflow)
        assertEquals(2, overflowSummary.errors)
        assertEquals(0, overflowSummary.uploaded)
        assertEquals(2, overflowSummary.quotaBlockedUploads)
        assertTrue(overflow.remote.files.isEmpty())
        assertTrue(overflowSummary.messages.any {
            it.contains("Upload blocked: server quota remaining 50 bytes < planned 100 bytes")
        })
    }

    @Test
    fun engineQuotaConflictCopyCountUsesActualBlockedCopiesAndFiltersSkipIsNotCounted() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", keepBothConflictCopies = true,
        ).copy(excludePatterns = listOf("**/*.conflict-*"))
        f.fs.addFile(root, "a.txt", "local".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "remote!".toByteArray(), modified = 600L)
        f.setState(listOf(rule))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 0L, usedBytes = 10L)

        val summary = sync(f)
        // Conflict copy is skipped by the filter before the quota branch, so it
        // must not be counted as a quota-blocked upload/error.
        assertEquals(0, summary.errors)
        assertEquals(1, summary.conflicts)
        assertEquals(0, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(f.fs.children(root).none { it.name?.contains(".conflict-") == true })
        assertTrue(f.remote.files.containsKey("sync/a.txt"))
    }

    @Test
    fun engineQuotaBlockedUploadsDoNotStopDownloadsOrDeletes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
        )
        f.fs.addFile(root, "new-upload.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/remote-new.txt", "FROM SERVER".toByteArray(), modified = 600L)
        val localForDelete = f.fs.addFile(root, "gone-local.txt", "GONE".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone-remote.txt", "REMOTE".toByteArray(), modified = 600L)
        val dummy = f.fs.addFile(root, "gone-remote.txt", "REMOTE".toByteArray(), modified = 600L)
        val recLocal = f.record(
            rule, localForDelete, relativePath = "gone-local.txt", syncedAt = f.now - 1000L,
            remoteSize = 4, localSize = 4, localModified = 500L, remoteModified = 0L,
            localHash = sha("GONE"),
        )
        val recRemote = f.record(
            rule, dummy, relativePath = "gone-remote.txt", syncedAt = f.now - 1000L,
            remoteSize = 6, localSize = 6, localModified = 600L, remoteModified = 0L,
            localHash = sha("REMOTE"),
        )
        assertTrue(f.fs.delete(dummy))
        f.setState(listOf(rule), listOf(recLocal, recRemote))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 0L, usedBytes = 1L)

        val summary = sync(f)
        assertEquals(1, summary.quotaBlockedUploads)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertFalse(f.remote.files.containsKey("sync/new-upload.txt"))
        val downloaded = f.fs.children(root).single { it.name == "remote-new.txt" }
        assertArrayEquals("FROM SERVER".toByteArray(), (downloaded as FakeLocalFs.Node).content)
        assertFalse(f.remote.files.containsKey("sync/gone-remote.txt"))
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertTrue(f.fs.children(root).none { it.name == "gone-local.txt" })
        assertTrue(f.fs.children(root).any { it.name?.startsWith(".wds-trash-") == true })
    }

    @Test
    fun engineLateConflictCopyFetchQuotaAndBlocksWhenRemainingInsufficient() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            keepBothConflictCopies = true,
        )
        val local = f.fs.addFile(root, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        val rec = f.record(
            rule, local, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = 5, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = sha("AAAAA"),
        )
        f.setState(listOf(rule), listOf(rec))
        // No upload preflight happens for a replace-download-only plan; the
        // late conflict copy fetches quota lazily and blocks because 5 > 2.
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 2L, usedBytes = 50L)

        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.conflicts)
        assertEquals(1, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertArrayEquals("BBBBB".toByteArray(), local.content)
        assertEquals("RRRRRR", String(f.remote.files["sync/a.txt"]!!))
        assertTrue(f.fs.children(root).none { it.name?.contains(".conflict-") == true })
        assertTrue(summary.messages.any {
            it.contains("conflict copy a.txt failed") &&
                it.contains("server quota remaining 2 bytes < planned 5 bytes")
        })
    }

    @Test
    fun engineLateConflictCopyUnknownQuotaFailsOpenWithNote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            keepBothConflictCopies = true,
        )
        val local = f.fs.addFile(root, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        val rec = f.record(
            rule, local, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = 5, localSize = 5, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = sha("AAAAA"),
        )
        f.setState(listOf(rule), listOf(rec))
        // No quota metadata at all: lazy fetch returns null and the late copy
        // proceeds fail-open with a clear note.
        f.remote.quotaResult = null

        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.conflicts)
        assertEquals(0, summary.quotaBlockedUploads)
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(summary.messages.any {
            it.contains("conflict copy a.txt quota preflight skipped") &&
                it.contains("quota remaining unknown")
        })
        val copyKey = f.remote.files.keys.single { it.startsWith("sync/a.conflict-phone-") }
        assertArrayEquals("BBBBB".toByteArray(), f.remote.files[copyKey])
        assertEquals("RRRRRR", String(f.remote.files["sync/a.txt"]!!))
    }

    @Test
    fun engineLateConflictCopyBudgetDecrementsForEarlierTransfersAndAllowsWhenQuotaFits() {
        // Earlier upload spends 4 of 8 bytes, leaving 4 < late copy 5 -> blocked.
        val blocked = EngineFixture()
        val blockedRoot = blocked.tree()
        val blockedRule = blocked.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            keepBothConflictCopies = true,
        )
        blocked.fs.addFile(blockedRoot, "u.txt", "UUUU".toByteArray(), modified = 500L)
        val localA = blocked.fs.addFile(blockedRoot, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        blocked.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        blocked.setState(
            listOf(blockedRule),
            listOf(
                blocked.record(
                    blockedRule, localA, relativePath = "a.txt", syncedAt = blocked.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("AAAAA"),
                ),
            ),
        )
        blocked.remote.quotaResult = QuotaResult(supported = true, availableBytes = 8L, usedBytes = 0L)
        val blockedSummary = sync(blocked)
        assertEquals(1, blockedSummary.uploaded)
        assertEquals(1, blockedSummary.errors)
        assertEquals(1, blockedSummary.conflicts)
        assertEquals(1, blockedSummary.quotaBlockedUploads)
        assertEquals(1, blocked.remote.quotaCalls)
        assertTrue(blocked.remote.files.containsKey("sync/u.txt"))
        assertEquals("RRRRRR", String(blocked.remote.files["sync/a.txt"]!!))
        assertArrayEquals("BBBBB".toByteArray(), localA.content)
        assertTrue(blockedSummary.messages.any {
            it.contains("server quota remaining 4 bytes < planned 5 bytes")
        })

        // Exactly enough remaining quota allows the late copy and restore.
        val allowed = EngineFixture()
        val allowedRoot = allowed.tree()
        val allowedRule = allowed.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            keepBothConflictCopies = true,
        )
        val allowedLocal = allowed.fs.addFile(allowedRoot, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        allowed.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        allowed.setState(
            listOf(allowedRule),
            listOf(
                allowed.record(
                    allowedRule, allowedLocal, relativePath = "a.txt", syncedAt = allowed.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("AAAAA"),
                ),
            ),
        )
        allowed.remote.quotaResult = QuotaResult(supported = true, availableBytes = 5L, usedBytes = 0L)
        val allowedSummary = sync(allowed)
        assertEquals(0, allowedSummary.errors)
        assertEquals(0, allowedSummary.conflicts)
        assertEquals(0, allowedSummary.quotaBlockedUploads)
        assertEquals(1, allowedSummary.uploaded)
        assertEquals(1, allowedSummary.downloaded)
        assertEquals(1, allowed.remote.quotaCalls)
        val copyKey = allowed.remote.files.keys.single { it.startsWith("sync/a.conflict-phone-") }
        assertArrayEquals("BBBBB".toByteArray(), allowed.remote.files[copyKey])
        assertEquals("RRRRRR", String(allowed.remote.files["sync/a.txt"]!!))
        val restoredLocal = allowed.fs.children(allowedRoot).single { it.name == "a.txt" }
        assertEquals("RRRRRR", String((restoredLocal as FakeLocalFs.Node).content))
    }

    @Test
    fun enginePartial206DigestIsIgnoredButListingChecksumStillApplies() {
        val payload = "partial-data".toByteArray()
        val badDigest = ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        // A 206 Digest is not a full-file checksum; with no listing checksum
        // the assembled file is accepted.
        val ignored = EngineFixture()
        val ignoredRoot = ignored.tree()
        val ignoredRule = ignored.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        ignored.setState(listOf(ignoredRule))
        ignored.remote.addFile("docs/a.txt", payload)
        ignored.remote.openGetRangeHandler = { call, bytes ->
            if (call.offset == 0L && bytes != null) {
                RangeGetResult.Partial(
                    body = bytes.toResponseBody("application/octet-stream".toMediaType()),
                    start = 0L,
                    endInclusive = bytes.size - 1L,
                    total = bytes.size.toLong(),
                    checksum = badDigest,
                )
            } else null
        }
        val ignoredSummary = sync(ignored)
        assertEquals(0, ignoredSummary.errors)
        assertEquals(1, ignoredSummary.downloaded)
        val downloaded = ignored.fs.children(ignoredRoot).single { it.name == "a.txt" }
        assertArrayEquals(payload, (downloaded as FakeLocalFs.Node).content)

        // Listing checksum still applies over the assembled raw wire bytes
        // even when the 206 response advertises a different Digest.
        val enforced = EngineFixture()
        val enforcedRoot = enforced.tree()
        val enforcedRule = enforced.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        enforced.setState(listOf(enforcedRule))
        enforced.remote.addFile("docs/a.txt", payload)
        enforced.remote.checksums["docs/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.MD5, "f".repeat(32),
        )
        val goodFull = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            ContentHash.sha256(ByteArrayInputStream(payload)),
        )
        enforced.remote.openGetRangeHandler = { call, bytes ->
            if (call.offset == 0L && bytes != null) {
                RangeGetResult.Partial(
                    body = bytes.toResponseBody("application/octet-stream".toMediaType()),
                    start = 0L,
                    endInclusive = bytes.size - 1L,
                    total = bytes.size.toLong(),
                    checksum = goodFull,
                )
            } else null
        }
        val enforcedSummary = sync(enforced)
        assertEquals(1, enforcedSummary.errors)
        assertTrue(enforcedSummary.messages.any { it.contains("download checksum mismatch") })
        assertTrue(enforced.fs.children(enforcedRoot).none { it.name == "a.txt" })
    }

    @Test
    fun engineUploadMismatchPersistsMarkerBlocksBaselineAndClearsAfterVerifiedResolution() {
        val payload = "upload bytes".toByteArray()
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        f.setState(listOf(rule))
        f.fs.addFile(root, "ok.bin", payload, modified = 500L)
        f.remote.putResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }

        val first = sync(f)
        assertEquals(1, first.errors)
        assertEquals(0, first.uploaded)
        val marker = f.store.state.syncedFiles.single()
        assertTrue(marker.integrityMismatch)
        assertEquals("UPLOAD", marker.direction)
        assertEquals("ok.bin", marker.relativePath)
        assertEquals(payload.size.toLong(), marker.remoteSize)
        assertTrue(f.remote.files.containsKey("up/ok.bin"))

        // Next run must not silently baseline the same-size corrupt remote object.
        f.remote.putResponseChecksum = null
        val putsBefore = f.remote.putWithChecksumCalls
        val second = sync(f)
        assertEquals(0, second.uploaded)
        assertEquals(1, second.conflicts)
        assertEquals(putsBefore, f.remote.putWithChecksumCalls)
        val secondMarker = f.store.state.syncedFiles.single()
        assertTrue(secondMarker.integrityMismatch)
        assertEquals("UPLOAD", secondMarker.direction)
        assertTrue(second.messages.any { it.contains("upload integrity mismatch") })
        assertArrayEquals(payload, f.remote.files["up/ok.bin"])

        // Explicit KEEP_LOCAL resolution trashes the corrupt remote and removes
        // the marker; the next verified upload clears it with a fresh record.
        val resolved = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("ok.bin"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(resolved.isSuccess)
        assertEquals(1, resolved.getOrNull())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.remote.files.keys.any { it.startsWith("up/.wds-trash/") })

        f.remote.putResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val third = sync(f)
        assertEquals(0, third.errors)
        assertEquals(1, third.uploaded)
        val fresh = f.store.state.syncedFiles.single()
        assertFalse(fresh.integrityMismatch)
        assertEquals("UPLOAD", fresh.direction)
        assertArrayEquals(payload, f.remote.files["up/ok.bin"])
    }

    @Test
    fun engineReplaceUploadMismatchPersistsMarkerAndDoesNotSilentlyReplaceNextRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "\"e-old\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = 6, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e-old\"", localHash = null,
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.putReplaceResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }

        val first = sync(f)
        assertEquals(1, first.errors)
        assertEquals(0, first.uploaded)
        val marker = f.store.state.syncedFiles.single()
        assertTrue(marker.integrityMismatch)
        assertEquals(6L, marker.remoteSize)
        assertEquals("ABCDEF", String(f.remote.files["sync/a.txt"]!!))

        f.remote.putReplaceResponseChecksum = null
        val replacesBefore = f.remote.putReplaceWithChecksumCalls
        val second = sync(f)
        assertEquals(1, second.conflicts)
        assertEquals(0, second.uploaded)
        assertEquals(replacesBefore, f.remote.putReplaceWithChecksumCalls)
        assertTrue(f.store.state.syncedFiles.single().integrityMismatch)
        assertEquals("ABCDEF", String(f.remote.files["sync/a.txt"]!!))
    }

    @Test
    fun engineEncryptedPaddedHeadChecksumRecoveryAndSpooledPlainUploadChecksum() {
        val passphrase = "enc-pass"
        val payload = "plain secret".toByteArray()
        val enc = EngineFixture()
        val encRoot = enc.tree()
        val encRule = enc.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true,
            padEncryptedSizes = true, passphrase = passphrase,
        )
        enc.setState(listOf(encRule))
        enc.fs.addFile(encRoot, "secret.txt", payload, modified = 500L)
        enc.remote.failPutAfterStore = { _, _ -> IOException("connection reset") }
        enc.remote.headResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val encSummary = sync(enc)
        assertEquals(0, encSummary.errors)
        assertEquals(1, encSummary.uploaded)
        val stored = enc.remote.files["vault/secret.txt.enc"]!!
        val expectedWire = FileCrypto.encryptedSizePadded(payload.size.toLong())
        assertEquals(expectedWire, stored.size.toLong())
        val decrypted = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(stored), decrypted, passphrase)
        assertArrayEquals(payload, decrypted.toByteArray())
        assertFalse(enc.store.state.syncedFiles.single().integrityMismatch)

        // Unknown-size plaintext uploads spool and verify the checksum over the
        // bytes actually offered/written.
        val spool = EngineFixture()
        val spoolRoot = spool.tree()
        val spoolRule = spool.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        spool.setState(listOf(spoolRule))
        val unknownNode = spool.fs.addFile(spoolRoot, "spool.bin", payload, modified = 500L)
        unknownNode.sizeUnknown = true
        spool.remote.putResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val spoolSummary = sync(spool)
        assertEquals(0, spoolSummary.errors)
        assertEquals(1, spoolSummary.uploaded)
        assertEquals(1, spool.remote.putWithChecksumCalls)
        assertArrayEquals(payload, spool.remote.files["up/spool.bin"])
        assertFalse(spool.store.state.syncedFiles.single().integrityMismatch)
    }

    @Test
    fun clientDigestAuthReplayAndChecksumResponse() {
        val payload = "digest replay body".toByteArray()
        val digestClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret", auth = WebDavAuth.DIGEST,
        )
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader(
                    "WWW-Authenticate",
                    "Digest realm=\"dav\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5, opaque=\"op\"",
                ),
        )
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setHeader("Digest", "sha-256=${Base64.getEncoder().encodeToString(MessageDigestHolder.sha256(payload))}"),
        )
        val result = digestClient.putWithChecksum(
            "auth.bin", payload.toRequestBody("application/octet-stream".toMediaType()),
        )
        assertEquals(sha("digest replay body"), result!!.hexDigest)
        assertEquals(2, server.requestCount)
        val first = takeRequest()
        val second = takeRequest()
        assertNull(first.getHeader("Authorization"))
        assertTrue(second.getHeader("Authorization")!!.startsWith("Digest "))
        assertArrayEquals(payload, second.body.readByteArray())
    }

    @Test
    fun workerQuotaBlockedSummaryUsesDedicatedWordingHintAndNoRetry() {
        val quota = RunSummary(errors = 2, quotaBlockedUploads = 2)
        assertEquals(
            "Server quota blocked 2 uploads. Free space on the server or exclude some files, then retry.",
            NotificationContentBuilder.quotaRemediationHint(quota),
        )
        assertNull(NotificationContentBuilder.quotaRemediationHint(RunSummary()))
        assertTrue(
            NotificationContentBuilder.quotaRemediationHint(RunSummary(quotaBlockedUploads = 1))!!
                .contains("blocked 1 upload."),
        )

        val content = NotificationContentBuilder.buildResult(
            quota, hideContent = false, ruleId = "rule-a", ruleName = "Private Rule",
        )
        assertTrue(content.title.contains("needs attention"))
        assertTrue(content.text.contains("quota-blocked uploads 2"))
        assertTrue(content.errorRemediationHint!!.contains("Server quota blocked 2 uploads"))
        assertTrue(content.errorRemediationHint!!.contains("Free space on the server"))
        assertTrue(content.bigText!!.contains(content.errorRemediationHint!!))
        val hidden = NotificationContentBuilder.buildResult(
            quota, hideContent = true, ruleId = "rule-a", ruleName = "Private Rule",
        )
        val hiddenText = listOfNotNull(hidden.title, hidden.text, hidden.bigText).joinToString("\n")
        assertFalse(hiddenText.contains("Private Rule"))
        assertTrue(hidden.errorRemediationHint!!.contains("Server quota blocked"))
        assertTrue(hidden.text.contains("quota-blocked uploads 2"))

        // Pure quota failures fail immediately (no retry churn), even for
        // automation requests; mixed errors and partial transfers keep normal logic.
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(quota, 0))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(quota, 1))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(quota, 0, automation = true))
        val mixed = RunSummary(errors = 3, quotaBlockedUploads = 2)
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(mixed, 0))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(mixed, 2))
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(quota.copy(uploaded = 1), 0),
        )
        val mixedHint = NotificationContentBuilder.buildResult(mixed, hideContent = true)
        assertTrue(mixedHint.errorRemediationHint!!.contains("Server quota blocked 2 uploads"))
        assertTrue(mixedHint.errorRemediationHint!!.contains("Check Logs for other errors"))
    }

    // ---- DAV-09 pure checksum parsers/verifiers ----------------------------

    private fun hex(bytes: ByteArray): String = ContentHash.hex(bytes)

    @Test
    fun contentMd5ParserAcceptsHexAndBase64AndRejectsMalformed() {
        val md5 = MessageDigestHolder.md5("hello")
        val hex = hex(md5)
        val b64 = Base64.getEncoder().encodeToString(md5)
        val fromHex = Checksum.parseContentMd5(hex.uppercase())!!
        assertEquals(ChecksumAlgorithm.MD5, fromHex.algorithm)
        assertEquals(hex, fromHex.hexDigest)
        val fromB64 = Checksum.parseContentMd5(b64)!!
        assertEquals(hex, fromB64.hexDigest)
        // Wrong length, invalid characters, wrong decoded size, overlong.
        assertNull(Checksum.parseContentMd5(""))
        assertNull(Checksum.parseContentMd5("abc"))
        assertNull(Checksum.parseContentMd5(hex.dropLast(1)))
        assertNull(Checksum.parseContentMd5("z".repeat(32)))
        assertNull(Checksum.parseContentMd5(Base64.getEncoder().encodeToString(ByteArray(15))))
        assertNull(Checksum.parseContentMd5("A".repeat(300)))
        assertNull(Checksum.parseContentMd5("$b64 extra"))
    }

    @Test
    fun digestHeaderParsesMultipleAlgorithmsHexAndBase64Strictly() {
        val sha256 = MessageDigestHolder.sha256("payload")
        val sha512 = MessageDigestHolder.sha512("payload")
        val md5 = MessageDigestHolder.md5("payload")
        val header = "md5=${Base64.getEncoder().encodeToString(md5)}, " +
            "sha-256=${hex(sha256).uppercase()}, sha-512=\"${Base64.getEncoder().encodeToString(sha512)}\", " +
            "sha-256=${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}" // duplicate ignored
        val parsed = Checksum.parseDigestHeader(header)
        assertEquals(3, parsed.size)
        assertEquals(md5Hex(md5), parsed.first { it.algorithm == ChecksumAlgorithm.MD5 }.hexDigest)
        assertEquals(hex(sha256), parsed.first { it.algorithm == ChecksumAlgorithm.SHA256 }.hexDigest)
        assertEquals(hex(sha512), parsed.first { it.algorithm == ChecksumAlgorithm.SHA512 }.hexDigest)
        assertEquals(ChecksumAlgorithm.SHA512, Checksum.preferred(parsed)!!.algorithm)
        assertEquals(
            ChecksumAlgorithm.SHA256,
            Checksum.preferredOf(Checksum.parseContentMd5(md5Hex(md5)), parsed.first { it.algorithm == ChecksumAlgorithm.SHA256 })!!.algorithm,
        )

        // Repeated headers and generic checksum property syntax share parser.
        val repeated = Checksum.parseDigestHeaders(
            listOf("md5=${md5Hex(md5)}", "sha-256=${Base64.getEncoder().encodeToString(sha256)}"),
        )
        assertEquals(setOf(ChecksumAlgorithm.MD5, ChecksumAlgorithm.SHA256), repeated.map { it.algorithm }.toSet())
        assertEquals(1, Checksum.parseChecksumProperty("sha-256=${hex(sha256)}").size)
        assertTrue(Checksum.parseDigestHeader(null).isEmpty())
        assertTrue(Checksum.parseDigestHeader("").isEmpty())

        // Malformed/unsupported tokens are ignored while valid tokens survive.
        val mixed = Checksum.parseDigestHeader(
            "sha-999=abc, md5=bad, sha-256=${hex(sha256)}, =x, novalue",
        )
        assertEquals(listOf(ChecksumAlgorithm.SHA256), mixed.map { it.algorithm })
        assertTrue(Checksum.parseDigestHeader("md5=bad").isEmpty())
        assertTrue(Checksum.parseDigestHeader("md5=${"A".repeat(21)}=").isEmpty())
        assertTrue(Checksum.parseDigestHeader("md5=" + "x".repeat(Checksum.MAX_HEADER_CHARS + 1)).isEmpty())
        assertTrue(Checksum.parseDigestHeader("md5=${"\u0000" + md5Hex(md5)}").isEmpty())
        // Over item cap silently bounds work.
        val many = (0 until 30).joinToString(",") { "md5=${md5Hex(md5)}" }
        assertEquals(1, Checksum.parseDigestHeader(many).size)
    }

    private fun md5Hex(bytes: ByteArray) = hex(bytes)

    @Test
    fun checksumVerificationAndDigestSetAreStrict() {
        val data = "verify me".toByteArray()
        val sha = ServerChecksum(ChecksumAlgorithm.SHA256, hex(MessageDigestHolder.sha256(data)))
        val md5 = ServerChecksum(ChecksumAlgorithm.MD5, hex(MessageDigestHolder.md5(data)))
        assertTrue(Checksum.verify(data, sha))
        assertTrue(Checksum.verify(ByteArrayInputStream(data), md5))
        assertFalse(Checksum.verify("verify me!".toByteArray(), sha))
        assertFalse(Checksum.verify(data, ServerChecksum(ChecksumAlgorithm.SHA256, "zz")))
        assertFalse(Checksum.verify(ByteArrayInputStream(data), ServerChecksum(ChecksumAlgorithm.SHA256, "ab")))
        assertNull(Checksum.normalize(ServerChecksum(ChecksumAlgorithm.MD5, "nothex")))
        assertEquals(sha, Checksum.normalize(ServerChecksum(ChecksumAlgorithm.SHA256, sha.hexDigest.uppercase())))

        val set = Checksum.DigestSet()
        set.update(data, 0, 3)
        assertNull(set.hex(ChecksumAlgorithm.SHA256))
        set.reset()
        set.update(data, 0, data.size)
        set.complete()
        assertEquals(sha.hexDigest, set.hex(ChecksumAlgorithm.SHA256))
        assertEquals(md5.hexDigest, set.hex(ChecksumAlgorithm.MD5))
        // Repeated reads after complete must remain stable (digest not reset).
        assertEquals(sha.hexDigest, set.hex(ChecksumAlgorithm.SHA256))
        // Replayed body resets accumulation cleanly.
        set.reset()
        set.update(data, 0, data.size)
        set.complete()
        assertEquals(sha.hexDigest, set.hex(ChecksumAlgorithm.SHA256))
        assertEquals(
            sha.hexDigest,
            Checksum.digestHex(ChecksumAlgorithm.SHA256, ByteArrayInputStream(data)),
        )
    }

    // ---- DAV-09 client headers/response parsing ----------------------------

    @Test
    fun clientSendsWantDigestAndParsesGetHeadAndPutResponses() {
        val content = "hello checksum".toByteArray()
        val sha = MessageDigestHolder.sha256(content)
        val shaChecksum = hex(sha)
        val shaB64 = Base64.getEncoder().encodeToString(sha)
        val md5B64 = Base64.getEncoder().encodeToString(MessageDigestHolder.md5(content))

        // GET Range Full response with Digest header.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setHeader("Digest", "sha-256=$shaB64, md5=$md5B64")
                .setBody(okio.Buffer().write(content)),
        )
        val getResult = client().openGetRange("a.bin", 0, null, null, null)
        assertTrue(getResult is RangeGetResult.Full)
        val full = getResult as RangeGetResult.Full
        assertEquals(shaChecksum, full.checksum!!.hexDigest)
        assertEquals(ChecksumAlgorithm.SHA512, Checksum.preferred(
            listOf(full.checksum!!, ServerChecksum(ChecksumAlgorithm.SHA512, "0".repeat(128))),
        )!!.algorithm)
        assertEquals(ChecksumAlgorithm.SHA256, full.checksum!!.algorithm)
        assertArrayEquals(content, full.body.bytes())
        val getReq = takeRequest()
        assertEquals("GET", getReq.method)
        assertEquals(Checksum.WANT_DIGEST, getReq.getHeader("Want-Digest"))

        // GET with malformed Digest header ignores it (no exception).
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Digest", "sha-256=bad")
                .setBody("plain"),
        )
        val malformedGet = client().openGetWithChecksum("a.bin")
        assertNull(malformedGet.checksum)
        assertEquals("plain", malformedGet.body.string())
        takeRequest()

        // HEAD parses Digest header alongside Content-Length.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", content.size.toString())
                .setHeader("Digest", "sha-256=$shaB64"),
        )
        val head = client().head("a.bin")
        assertTrue(head is HeadResult.Size)
        assertEquals(content.size.toLong(), (head as HeadResult.Size).bytes)
        assertEquals(shaChecksum, head.checksum!!.hexDigest)
        takeRequest()

        // PUT create-only returns response checksum.
        server.enqueue(
            MockResponse().setResponseCode(201).setHeader("Digest", "sha-256=$shaB64"),
        )
        val putChecksum = client().putWithChecksum(
            "new.bin", content.toRequestBody("application/octet-stream".toMediaType()),
        )
        assertEquals(shaChecksum, putChecksum!!.hexDigest)
        val putReq = takeRequest()
        assertEquals("PUT", putReq.method)
        assertEquals("PUT", putReq.method)
        assertEquals(Checksum.WANT_DIGEST, putReq.getHeader("Want-Digest"))

        // Conditional replace PUT returns checksum on 200 and false on 412.
        server.enqueue(
            MockResponse().setResponseCode(204).setHeader("Digest", "md5=${md5Hex(MessageDigestHolder.md5(content))}"),
        )
        val replaced = client().putReplaceWithChecksum(
            "new.bin", content.toRequestBody(null), "\"etag-1\"",
        )
        assertTrue(replaced.success)
        assertEquals(md5Hex(MessageDigestHolder.md5(content)), replaced.checksum!!.hexDigest)
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(412))
        val precondition = client().putReplaceWithChecksum(
            "new.bin", content.toRequestBody(null), "\"etag-old\"",
        )
        assertFalse(precondition.success)
        assertNull(precondition.checksum)
        takeRequest()
    }

    // ---- DAV-09 PropfindParser listing properties --------------------------

    @Test
    fun propfindParserReadsChecksumPropertiesAndIgnoresMalformed() {
        val md5 = MessageDigestHolder.md5("hello")
        val sha = MessageDigestHolder.sha256("hello")
        val xml = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
            <d:response><d:href>/dav/a.bin</d:href><d:propstat><d:prop>
              <d:getcontentlength>5</d:getcontentlength>
              <d:getcontentmd5>${Base64.getEncoder().encodeToString(md5)}</d:getcontentmd5>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            <d:response><d:href>/dav/b.bin</d:href><d:propstat><d:prop>
              <d:getcontentlength>5</d:getcontentlength>
              <d:getcontentmd5>${hex(md5).uppercase()}</d:getcontentmd5>
              <d:checksum>sha-256=${Base64.getEncoder().encodeToString(sha)}</d:checksum>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            <d:response><d:href>/dav/c.bin</d:href><d:propstat><d:prop>
              <d:getcontentlength>5</d:getcontentlength>
              <d:getcontentmd5>not-a-checksum</d:getcontentmd5>
              <d:checksum>md5=bogus</d:checksum>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            <d:response><d:href>/dav/d.bin</d:href><d:propstat><d:prop>
              <d:getcontentlength>5</d:getcontentlength>
              <d:checksum>sha-512=${hex(MessageDigestHolder.sha512("hello"))}</d:checksum>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        </d:multistatus>"""
        val entries = PropfindParser.parse(xml).associateBy { it.fileName }
        assertEquals(md5Hex(md5), entries.getValue("a.bin").checksum!!.hexDigest)
        // Strongest checksum wins when both getcontentmd5 and generic checksum exist.
        val b = entries.getValue("b.bin")
        assertEquals(ChecksumAlgorithm.SHA256, b.checksum!!.algorithm)
        assertEquals(hex(sha), b.checksum!!.hexDigest)
        assertFalse(b.checksumMalformed)
        val c = entries.getValue("c.bin")
        assertNull(c.checksum)
        assertTrue(c.checksumMalformed)
        val d = entries.getValue("d.bin")
        assertEquals(ChecksumAlgorithm.SHA512, d.checksum!!.algorithm)
        // Listing request body asks for checksum properties.
    }

    // ---- engine DAV-08 quota preflight -------------------------------------

    private fun sync(f: EngineFixture) = runBlocking { f.engine.runAll() }

    @Test
    fun engineBlocksUploadsBeforeTransferWhenQuotaInsufficient() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.bin", ByteArray(3) { 1 }, modified = 500L)
        f.fs.addFile(root, "b.bin", ByteArray(4) { 2 }, modified = 500L)
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 5, usedBytes = 10)

        val summary = sync(f)
        assertEquals(2, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(2, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.remote.ensuredCalls.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(summary.messages.any {
            it.contains("Upload blocked: server quota remaining 5 bytes < planned 7 bytes")
        })
        assertEquals(1, f.store.state.logs.size)
        assertTrue(f.store.state.logs.single().message.contains("Upload blocked:"))
    }

    @Test
    fun engineQuotaSufficientAllowsUploadsAndLastCapabilityFalseSkipsFetch() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.bin", ByteArray(4) { 1 }, modified = 500L)
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 10, usedBytes = 5)

        val ok = sync(f)
        assertEquals(0, ok.errors)
        assertEquals(1, ok.uploaded)
        assertEquals(1, f.remote.quotaCalls)
        assertEquals(1, f.remote.putWithChecksumCalls)
        assertTrue(f.remote.files.containsKey("photos/a.bin"))

        // Persisted report explicitly says quota unsupported -> no extra request.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        g.store.state = AppState(
            profiles = listOf(g.profile.copy(lastCapabilities = ServerCapabilities(quotaSupported = false))),
            rules = listOf(gRule),
        )
        g.fs.addFile(gRoot, "a.bin", ByteArray(4) { 1 }, modified = 500L)
        g.remote.quotaResult = QuotaResult(supported = true, availableBytes = 0, usedBytes = 1)
        val skipped = sync(g)
        assertEquals(0, skipped.errors)
        assertEquals(1, skipped.uploaded)
        assertEquals(0, g.remote.quotaCalls)
    }

    @Test
    fun engineQuotaUnknownOrFetchErrorFailsOpenWithNote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "photos")
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.bin", "hello".toByteArray(), modified = 500L)
        f.remote.quotaResult = QuotaResult(supported = false, error = "network down")

        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(1, f.remote.quotaCalls)
        assertTrue(summary.messages.any {
            it.contains("upload quota preflight skipped") && it.contains("network down")
        })
        assertArrayEquals("hello".toByteArray(), f.remote.files["photos/a.bin"])
    }

    @Test
    fun engineQuotaBlocksReplaceUploadWithoutTrashMoveAndNoUploadsSkipsFetch() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = 6, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = sha("ABCDEF"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 1, usedBytes = 50)

        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(1, summary.quotaBlockedUploads)
        assertTrue(summary.messages.any {
            it.contains("Upload blocked: server quota remaining 1 bytes < planned 6 bytes")
        })
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertArrayEquals("abcdef".toByteArray(), f.remote.files["sync/a.txt"])
        assertEquals(6, f.store.state.syncedFiles.single().remoteSize)

        // Download-only rule never fetches quota because no uploads are planned.
        val g = EngineFixture()
        val gRoot = g.tree()
        val gRule = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        g.setState(listOf(gRule))
        g.remote.addFile("docs/a.txt", "server".toByteArray())
        g.remote.quotaResult = QuotaResult(supported = true, availableBytes = 0, usedBytes = 0)
        val download = sync(g)
        assertEquals(0, download.errors)
        assertEquals(1, download.downloaded)
        assertEquals(0, g.remote.quotaCalls)
    }

    // ---- engine DAV-09 checksum verification -------------------------------

    private fun sha(text: String) = ContentHash.sha256(ByteArrayInputStream(text.toByteArray()))

    @Test
    fun engineVerifiesDownloadListingAndGetChecksumBeforePromotion() {
        // Matching listing checksum promotes normally.
        val ok = EngineFixture()
        val okRoot = ok.tree()
        val okRule = ok.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        ok.setState(listOf(okRule))
        ok.remote.addFile("docs/a.txt", "hello".toByteArray())
        ok.remote.checksums["docs/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream("hello".toByteArray())),
        )
        val okSummary = sync(ok)
        assertEquals(0, okSummary.errors)
        assertEquals(1, okSummary.downloaded)
        val downloaded = ok.fs.children(okRoot).single { it.name == "a.txt" }
        assertArrayEquals("hello".toByteArray(), (downloaded as FakeLocalFs.Node).content)

        // Listing checksum mismatch: no promote, no record, temp removed.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        bad.setState(listOf(badRule))
        bad.remote.addFile("docs/a.txt", "hello".toByteArray())
        bad.remote.checksums["docs/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream("wrong".toByteArray())),
        )
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertEquals(0, badSummary.downloaded)
        assertTrue(badSummary.messages.any { it.contains("download checksum mismatch") })
        assertTrue(bad.fs.children(badRoot).none { it.name == "a.txt" })
        assertTrue(bad.fs.children(badRoot).none { it.name?.startsWith(".wds-part-") == true })
        assertTrue(bad.store.state.syncedFiles.isEmpty())

        // GET response Digest mismatch also fails before promotion.
        val respBad = EngineFixture()
        val respRoot = respBad.tree()
        respBad.setState(listOf(respBad.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")))
        respBad.remote.addFile("docs/a.txt", "hello".toByteArray())
        respBad.remote.getResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.MD5, "0".repeat(32))
        }
        val respBadSummary = sync(respBad)
        assertEquals(1, respBadSummary.errors)
        assertTrue(respBadSummary.messages.any { it.contains("download checksum mismatch") })
        assertTrue(respBad.fs.children(respRoot).none { it.name == "a.txt" })

        // Replace download with bad checksum keeps old local content intact.
        val replace = EngineFixture()
        val replaceRoot = replace.tree()
        val replaceRule = replace.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs", propagateEdits = true,
        )
        val oldNode = replace.fs.addFile(replaceRoot, "a.txt", "old-local".toByteArray(), modified = 500L)
        replace.remote.addFile("docs/a.txt", "new-remote".toByteArray(), modified = 700L)
        replace.remote.etags["docs/a.txt"] = "\"e2\""
        replace.setState(
            listOf(replaceRule),
            listOf(
                replace.record(
                    replaceRule, oldNode, relativePath = "a.txt", syncedAt = replace.now - 1000L,
                    remoteSize = 6, localSize = 9, localModified = 500L,
                    remoteModified = 400L, remoteEtag = "\"e1\"", localHash = sha("old-local"),
                ),
            ),
        )
        replace.remote.checksums["docs/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream("mismatch!".toByteArray())),
        )
        val replaceSummary = sync(replace)
        assertEquals(1, replaceSummary.errors)
        assertTrue(replaceSummary.messages.any { it.contains("download checksum mismatch") })
        assertArrayEquals("old-local".toByteArray(), (oldNode as FakeLocalFs.Node).content)
        assertTrue(replace.remote.files.containsKey("docs/a.txt"))
    }

    @Test
    fun engineVerifiesEncryptedDownloadChecksumOnWireBytesBeforeDecrypt() {
        val passphrase = "correct horse battery staple"
        val plain = "secret payload".toByteArray()
        val cipherOut = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), cipherOut, passphrase)
        val cipher = cipherOut.toByteArray()

        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true,
            passphrase = "enc:$passphrase",
        )
        // Fixture secrets return encryptedPassphrase verbatim, so use the value as passphrase.
        val actualRule = rule.copy(encryptedPassphrase = passphrase)
        f.setState(listOf(actualRule))
        val cipherOut2 = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), cipherOut2, passphrase)
        val cipher2 = cipherOut2.toByteArray()
        f.remote.addFile("vault/a.txt.enc", cipher2)
        f.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            ContentHash.sha256(ByteArrayInputStream(cipher2)),
        )
        val ok = sync(f)
        assertEquals(0, ok.errors)
        assertEquals(1, ok.downloaded)
        val downloaded = f.fs.children(root).single { it.name == "a.txt" }
        assertArrayEquals(plain, (downloaded as FakeLocalFs.Node).content)

        // Mismatch on ciphertext fails before decryption/promotion.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault", encryption = true,
            passphrase = passphrase,
        )
        bad.setState(listOf(badRule))
        bad.remote.addFile("vault/a.txt.enc", cipher)
        bad.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            ContentHash.sha256(ByteArrayInputStream(plain)), // plaintext hash is wrong for wire bytes
        )
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertEquals(0, badSummary.downloaded)
        assertTrue(badSummary.messages.any { it.contains("download checksum mismatch") })
        assertTrue(bad.fs.children(badRoot).none { it.name == "a.txt" })
    }

    @Test
    fun engineVerifiesUploadResponseChecksumAndRecoveryHeadChecksum() {
        val payload = "upload bytes".toByteArray()
        val goodChecksum = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            ContentHash.sha256(ByteArrayInputStream(payload)),
        )
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        f.setState(listOf(rule))
        f.fs.addFile(root, "ok.bin", payload, modified = 500L)
        f.remote.putResponseChecksum = { _, _ -> goodChecksum }

        val ok = sync(f)
        assertEquals(0, ok.errors)
        assertEquals(1, ok.uploaded)
        assertEquals(1, f.store.state.syncedFiles.size)
        assertArrayEquals(payload, f.remote.files["up/ok.bin"])

        // PUT response checksum mismatch fails upload, no record/false success.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        bad.setState(listOf(badRule))
        bad.fs.addFile(badRoot, "bad.bin", payload, modified = 500L)
        bad.remote.putResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertEquals(0, badSummary.uploaded)
        assertTrue(badSummary.messages.any { it.contains("upload checksum mismatch for bad.bin") })
        val badMarker = bad.store.state.syncedFiles.single()
        assertTrue(badMarker.integrityMismatch)
        assertEquals("UPLOAD", badMarker.direction)
        assertEquals("bad.bin", badMarker.relativePath)

        // Encrypted/spooled upload response checksum is verified over ciphertext.
        val enc = EngineFixture()
        val encRoot = enc.tree()
        val passphrase = "enc-pass"
        val encRule = enc.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true,
            passphrase = passphrase,
        )
        enc.setState(listOf(encRule))
        enc.fs.addFile(encRoot, "secret.txt", "plain secret".toByteArray(), modified = 500L)
        enc.remote.putResponseChecksum = { _, wire ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(wire)))
        }
        val encSummary = sync(enc)
        assertEquals(0, encSummary.errors)
        assertEquals(1, encSummary.uploaded)

        // Ambiguous PUT recovery accepts a matching HEAD Digest checksum.
        val recover = EngineFixture()
        val recoverRoot = recover.tree()
        val recoverRule = recover.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        recover.setState(listOf(recoverRule))
        recover.fs.addFile(recoverRoot, "a.bin", payload, modified = 500L)
        recover.remote.failPutAfterStore = { _, _ -> IOException("connection reset") }
        recover.remote.headResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, ContentHash.sha256(ByteArrayInputStream(bytes)))
        }
        val recovered = sync(recover)
        assertEquals(0, recovered.errors)
        assertEquals(1, recovered.uploaded)
        assertArrayEquals(payload, recover.remote.files["up/a.bin"])

        // Ambiguous PUT recovery rejects a mismatching HEAD checksum.
        val recoverBad = EngineFixture()
        val recoverBadRoot = recoverBad.tree()
        val recoverBadRule = recoverBad.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        recoverBad.setState(listOf(recoverBadRule))
        recoverBad.fs.addFile(recoverBadRoot, "a.bin", payload, modified = 500L)
        recoverBad.remote.failPutAfterStore = { _, _ -> IOException("connection reset") }
        recoverBad.remote.headResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.MD5, "0".repeat(32))
        }
        val recoverBadSummary = sync(recoverBad)
        assertEquals(1, recoverBadSummary.errors)
        assertEquals(0, recoverBadSummary.uploaded)
        assertTrue(recoverBadSummary.messages.any { it.contains("upload checksum mismatch") })
        val recoverBadMarker = recoverBad.store.state.syncedFiles.single()
        assertTrue(recoverBadMarker.integrityMismatch)
        assertEquals("a.bin", recoverBadMarker.relativePath)
    }

    @Test
    fun engineFailedEarlierUploadDoesNotSpendBudgetForLateConflictCopy() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            keepBothConflictCopies = true,
        )
        f.fs.addFile(root, "u.txt", "UUUU".toByteArray(), modified = 500L)
        val localA = f.fs.addFile(root, "a.txt", "BBBBB".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "RRRRRR".toByteArray(), modified = 700L)
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, localA, relativePath = "a.txt", syncedAt = f.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("AAAAA"),
                ),
            ),
        )
        // Planned upload u.txt fits quota 5, but its PUT fails; no bytes are
        // spent so the late conflict copy (5 bytes) still fits the full budget.
        f.remote.quotaResult = QuotaResult(supported = true, availableBytes = 5L, usedBytes = 0L)
        f.remote.failPut = { path ->
            if (path.endsWith("/u.txt")) IOException("upload failed") else null
        }
        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.conflicts)
        assertEquals(0, summary.quotaBlockedUploads)
        assertEquals(1, f.remote.quotaCalls)
        assertFalse(f.remote.files.containsKey("sync/u.txt"))
        val copyKey = f.remote.files.keys.single { it.startsWith("sync/a.conflict-phone-") }
        assertArrayEquals("BBBBB".toByteArray(), f.remote.files[copyKey])
        assertEquals("RRRRRR", String(f.remote.files["sync/a.txt"]!!))
        val restoredLocal = f.fs.children(root).single { it.name == "a.txt" }
        assertEquals("RRRRRR", String((restoredLocal as FakeLocalFs.Node).content))
    }

    private object MessageDigestHolder {
        fun md5(value: String): ByteArray = md5(value.toByteArray())
        fun sha256(value: String): ByteArray = sha256(value.toByteArray())
        fun sha512(value: String): ByteArray = sha512(value.toByteArray())
        fun md5(value: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("MD5").digest(value)
        fun sha256(value: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-256").digest(value)
        fun sha512(value: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-512").digest(value)
    }
}
