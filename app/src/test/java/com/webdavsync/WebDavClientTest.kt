package com.webdavsync

import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.InvalidResponseException
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RemoteStat
import com.webdavsync.sync.WebDavClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.Base64

/**
 * Integration tests for the OkHttp WebDAV client against a fake server.
 * WebDavClient has no Android dependencies, so these run on the JVM.
 * Every test asserts the exact number of HTTP requests so a leftover queued
 * MockWebServer response can never hide a wrong code path.
 */
class WebDavClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: WebDavClient
    private var expectedRequests: Int? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret")
    }

    @After
    fun tearDown() {
        expectedRequests?.let { expected ->
            assertEquals("unexpected/missing HTTP requests", expected, server.requestCount)
        }
        server.shutdown()
    }

    private fun expectRequests(count: Int) {
        expectedRequests = count
    }

    private fun xml(body: String) = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(body)

    private fun collectionEntry(href: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
            "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun fileEntry(href: String, size: Long) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
            "<d:resourcetype/><d:getcontentlength>$size</d:getcontentlength></d:prop>" +
            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun statEntry(href: String, props: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop>" +
            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun multistatus(vararg entries: String) =
        xml("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">${entries.joinToString("")}</d:multistatus>""")

    private fun selfOnly(href: String) = multistatus(collectionEntry(href))

    private fun fileOnly(href: String) = multistatus(fileEntry(href, 5))

    private fun assertThrowsIo(block: () -> Unit): IOException {
        val e = assertThrows(IOException::class.java) { block() }
        return e
    }

    // ---- v0.7 Phase 4a byte progress callbacks -----------------------------

    @Test
    fun putWithProgressReportsCumulativeWrittenBytes() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = ByteArray(20_000) { (it % 251).toByte() }
        val progress = mutableListOf<Long>()
        client.putWithProgress(
            "upload.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        ) { progress += it }
        assertTrue("progress callback expected", progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.all { it in 0L..payload.size.toLong() })
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertTrue(request.path!!.endsWith("/dav/upload.bin"))
        assertEquals(payload.size.toLong(), request.bodySize)
    }

    @Test
    fun openGetRangeWithProgressReportsCumulativeReadBytes() {
        expectRequests(1)
        val payload = ByteArray(30_000) { (it % 241).toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(payload)),
        )
        val progress = mutableListOf<Long>()
        val result = client.openGetRangeWithProgress(
            "download.bin", 0L, null, null, null,
        ) { progress += it }
        assertTrue(result is RangeGetResult.Full)
        val read = (result as RangeGetResult.Full).body.byteStream().use { it.readBytes() }
        assertTrue(payload.contentEquals(read))
        assertTrue("download progress callback expected", progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.all { it in 0L..payload.size.toLong() })
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertTrue(request.path!!.endsWith("/dav/download.bin"))
    }

    @Test
    fun partialRangeGetProgressCountsBodyBytesForResumedStreams() {
        expectRequests(1)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 2-4/5")
                .setBody("cde"),
        )
        val progress = mutableListOf<Long>()
        val result = client.openGetRangeWithProgress(
            "download.bin", 2L, null, null, null,
        ) { progress += it }
        assertTrue(result is RangeGetResult.Partial)
        val partial = result as RangeGetResult.Partial
        assertEquals(2L, partial.start)
        assertEquals(4L, partial.endInclusive)
        assertEquals(5L, partial.total)
        val read = partial.body.byteStream().use { it.readBytes() }
        assertTrue("cde".toByteArray().contentEquals(read))
        assertEquals(3L, progress.last())
    }

    @Test
    fun putReplaceWithProgressReportsCumulativeBytesAndSendsIfMatch() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(204))
        val payload = ByteArray(24_000) { (it % 239).toByte() }
        val progress = mutableListOf<Long>()
        val ok = client.putReplaceWithProgress(
            "replace.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
            "\"etag-1\"",
        ) { progress += it }
        assertTrue(ok)
        assertTrue("progress callback expected", progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("\"etag-1\"", request.getHeader("If-Match"))
        assertEquals(payload.size.toLong(), request.bodySize)
    }

    @Test
    fun putWithProgressStaysMonotonicWhenDigestAuthReplaysBody() {
        val digestClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret", auth = WebDavAuth.DIGEST,
        )
        expectRequests(2)
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader(
                    "WWW-Authenticate",
                    "Digest realm=\"dav\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5, opaque=\"op\"",
                ),
        )
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = ByteArray(20_000) { (it % 251).toByte() }
        val progress = mutableListOf<Long>()
        digestClient.putWithProgress(
            "replay.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        ) { progress += it }
        assertTrue("progress callback expected", progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue("replayed progress must not go backwards: $progress", progress.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(progress.all { it in 0L..payload.size.toLong() })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun throwingProgressCallbackNeverAbortsTransfer() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = ByteArray(16_000) { it.toByte() }
        client.putWithProgress(
            "safe.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        ) { throw IllegalStateException("callback boom") }
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals(payload.size.toLong(), request.bodySize)
    }

    @Test
    fun progressCallbacksStreamMultipleChunksWithoutBufferingWholeBody() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(ByteArray(192 * 1024) { (it % 197).toByte() })),
        )
        val upload = ByteArray(192 * 1024) { (it % 193).toByte() }
        val uploadProgress = mutableListOf<Long>()
        val chunkedBody = object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = upload.size.toLong()
            override fun writeTo(sink: okio.BufferedSink) {
                var offset = 0
                while (offset < upload.size) {
                    val n = minOf(4 * 1024, upload.size - offset)
                    sink.write(upload, offset, n)
                    sink.flush()
                    offset += n
                }
            }
        }
        client.putWithProgress("chunked.bin", chunkedBody) { uploadProgress += it }
        assertTrue("upload should report multiple chunks", uploadProgress.size > 1)
        assertEquals(upload.size.toLong(), uploadProgress.last())
        assertTrue(uploadProgress.zipWithNext().all { (a, b) -> b >= a })

        val downloadProgress = mutableListOf<Long>()
        val result = client.openGetRangeWithProgress(
            "chunked.bin", 0L, null, null, null,
        ) { downloadProgress += it }
        assertTrue(result is RangeGetResult.Full)
        val body = (result as RangeGetResult.Full).body
        val input = body.byteStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
        }
        input.close()
        assertEquals(192 * 1024, total)
        assertTrue("download should report multiple chunks", downloadProgress.size > 1)
        assertEquals(total.toLong(), downloadProgress.last())
        assertTrue(downloadProgress.zipWithNext().all { (a, b) -> b >= a })
    }

    // ---- connection test & auth -------------------------------------------

    @Test
    fun testConnectionTrueOn207WithUtf8BasicAuthAndDepth0() {
        expectRequests(1)
        server.enqueue(selfOnly("/dav/"))
        assertTrue(client.testConnection())
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("0", req.getHeader("Depth"))
        assertTrue(req.path!!.endsWith("/dav/"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        val expected = "Basic " + Base64.getEncoder().encodeToString("alice:s3cret".toByteArray(Charsets.UTF_8))
        assertEquals(expected, req.getHeader("Authorization"))
    }

    @Test
    fun nonAsciiCredentialsAreSentAsUtf8() {
        expectRequests(1)
        val utf8Client = WebDavClient(server.url("/dav/").toString(), "üser", "pässwörd✓")
        server.enqueue(selfOnly("/dav/"))
        assertTrue(utf8Client.testConnection())
        val header = server.takeRequest().getHeader("Authorization")!!
        val decoded = String(Base64.getDecoder().decode(header.removePrefix("Basic ")), Charsets.UTF_8)
        assertEquals("üser:pässwörd✓", decoded)
    }

    @Test
    fun testConnectionFalseOn401() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(401))
        assertFalse(client.testConnection())
    }

    @Test
    fun testConnectionRequires207Multistatus() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>login</html>"))
        assertFalse(client.testConnection())
        server.enqueue(xml("<d:multistatus xmlns:d=\"DAV:\"/>"))
        assertTrue(client.testConnection())
    }

    @Test
    fun connectionDiagnosticsExplainCommonFailures() {
        expectRequests(7)
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(client.testConnectionDetailed()!!.contains("authentication failed (401)"))
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(client.testConnectionDetailed()!!.contains("remote.php/dav/files/<username>"))
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(client.testConnectionDetailed()!!.contains("not found (404)"))
        server.enqueue(MockResponse().setResponseCode(502))
        assertTrue(client.testConnectionDetailed()!!.contains("HTTP 502"))
        server.enqueue(MockResponse().setResponseCode(207).setBody("<html>not xml</html>"))
        assertTrue(client.testConnectionDetailed()!!.contains("not a WebDAV multistatus"))
        server.enqueue(xml("<d:multistatus xmlns:d=\"DAV:\"/>"))
        assertNull(client.testConnectionDetailed())
        server.enqueue(MockResponse().setResponseCode(405))
        assertTrue(client.testConnectionDetailed()!!.contains("405"))
    }

    @Test
    fun redirectDiagnosticsSuggestTheHttpsUrlWithoutFollowing() {
        expectRequests(1)
        server.enqueue(
            MockResponse().setResponseCode(301).setHeader("Location", "https://dav.example.com/dav/"),
        )
        val detail = client.testConnectionDetailed()!!
        assertTrue(detail.contains("use this Base URL"))
        assertTrue(detail.contains("https://dav.example.com/dav/"))
    }

    @Test
    fun malformedBaseUrlReturnsDiagnosticInsteadOfThrowing() {
        assertNotNull(WebDavClient("https://", "u", "p").testConnectionDetailed())
        assertNotNull(WebDavClient("https://host:99999/", "u", "p").testConnectionDetailed())
        assertNotNull(WebDavClient("not a url", "u", "p").testConnectionDetailed())
    }

    // ---- listing ------------------------------------------------------------

    @Test
    fun listParsesEntriesAndUsesDepth1TrailingSlash() {
        expectRequests(1)
        server.enqueue(
            multistatus(
                collectionEntry("/dav/photos/"),
                fileEntry("/dav/photos/a%20b.jpg", 777),
            ),
        )
        val entries = client.list("photos")
        assertEquals(2, entries.size)
        assertEquals("a b.jpg", entries[1].fileName)
        assertEquals(777L, entries[1].size)
        val req = server.takeRequest()
        assertEquals("1", req.getHeader("Depth"))
        assertTrue("path=${req.path}", req.path!!.endsWith("/dav/photos/"))
        val sentBody = req.body.readUtf8()
        assertTrue(sentBody.contains("propfind"))
        assertTrue(sentBody.contains("getcontentlength"))
    }

    @Test
    fun listThrowsOn404InsteadOfReturningEmpty() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrowsIo { client.list("missing") }
        assertTrue(e.message!!.contains("not found (404)"))
        assertTrue(e.message!!.contains("PROPFIND"))
        assertEquals("PROPFIND", server.takeRequest().method)
    }

    @Test
    fun listThrowsOn401AndDoesNotMistakeItForEmpty() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(401))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("authentication failed (401)"))
    }

    @Test
    fun listRejects200HtmlLoginPage() {
        expectRequests(1)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>Please log in</body></html>"),
        )
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("HTTP 200"))
    }

    @Test
    fun listRejects200NonMultistatus() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(200).setBody("<foo/>"))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("HTTP 200"))
    }

    @Test
    fun listRejects207WithoutSelfEntry() {
        expectRequests(1)
        server.enqueue(multistatus(fileEntry("/dav/photos/a.txt", 3)))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("missing the folder entry"))
    }

    @Test
    fun listRejectsTruncated207() {
        expectRequests(1)
        server.enqueue(xml("<d:multistatus xmlns:d=\"DAV:\"><d:response>" + collectionEntry("/dav/photos/")))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("not a WebDAV multistatus"))
    }

    @Test
    fun listRejectsOversizedResponseBody() {
        expectRequests(1)
        val huge = "x".repeat(WebDavClient.MAX_BODY_BYTES + 1024)
        server.enqueue(xml("<d:multistatus xmlns:d=\"DAV:\">$huge</d:multistatus>"))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("too large"))
    }

    @Test
    fun redirectsAreNotFollowed() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/elsewhere/"))
        val e = assertThrowsIo { client.list("photos") }
        assertTrue(e.message!!.contains("HTTP 301"))
        assertEquals("PROPFIND", server.takeRequest().method)
    }

    // ---- MKCOL --------------------------------------------------------------

    @Test
    fun ensureCollectionCreatesParentsAndConfirmsExistingViaProbe() {
        expectRequests(4)
        server.enqueue(MockResponse().setResponseCode(201)) // /dav/a/
        server.enqueue(MockResponse().setResponseCode(405)) // /dav/a/b/ exists
        server.enqueue(selfOnly("/dav/a/b/")) // probe proves it is a collection
        server.enqueue(MockResponse().setResponseCode(201)) // /dav/a/b/c/
        client.ensureCollection("a/b/c")
        val requests = (1..4).map { server.takeRequest() }
        assertEquals(
            listOf("/dav/a/", "/dav/a/b/", "/dav/a/b/", "/dav/a/b/c/"),
            requests.map { it.path },
        )
        assertEquals(listOf("MKCOL", "MKCOL", "PROPFIND", "MKCOL"), requests.map { it.method })
        assertEquals("0", requests[2].getHeader("Depth"))
    }

    @Test
    fun ensureCollection405WhenAFileOccupiesThePathThrows() {
        expectRequests(6)
        // MKCOL with slash -> 405; Depth 0 and Depth 1 probes show a FILE, not
        // a collection; retry without slash -> 405; probes again show the file.
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(fileOnly("/dav/photos"))
        server.enqueue(fileOnly("/dav/photos"))
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(fileOnly("/dav/photos"))
        server.enqueue(fileOnly("/dav/photos"))
        val e = assertThrowsIo { client.ensureCollection("photos") }
        assertTrue(e.message!!.contains("MKCOL 405 for photos"))
    }

    @Test
    fun ensureCollectionTolerates403ForExistingCollection() {
        expectRequests(2)
        // Seen live: MKCOL on an existing collection answered 403, not 405.
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(selfOnly("/dav/existing/"))
        client.ensureCollection("existing")
        assertEquals("MKCOL", server.takeRequest().method)
        val probe = server.takeRequest()
        assertEquals("PROPFIND", probe.method)
        assertEquals("0", probe.getHeader("Depth"))
        assertEquals("/dav/existing/", probe.path)
    }

    @Test
    fun ensureCollectionRetriesWithoutTrailingSlashAfter403() {
        expectRequests(4)
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(404)) // Depth 0 probe
        server.enqueue(MockResponse().setResponseCode(404)) // Depth 1 probe
        server.enqueue(MockResponse().setResponseCode(201))
        client.ensureCollection("newdir")
        val first = server.takeRequest()
        assertEquals("MKCOL", first.method)
        assertEquals("/dav/newdir/", first.path)
        assertEquals("PROPFIND", server.takeRequest().method) // existence probe
        assertEquals("PROPFIND", server.takeRequest().method) // depth-1 fallback probe
        val retry = server.takeRequest()
        assertEquals("MKCOL", retry.method)
        assertEquals("/dav/newdir", retry.path)
    }

    @Test
    fun ensureCollection403ForTrulyMissingDirectoryThrowsWithNextcloudHint() {
        expectRequests(6)
        server.enqueue(MockResponse().setResponseCode(403)) // with slash
        server.enqueue(MockResponse().setResponseCode(404)) // does not exist (depth 0)
        server.enqueue(MockResponse().setResponseCode(404)) // does not exist (depth 1)
        server.enqueue(MockResponse().setResponseCode(403)) // retry without slash
        server.enqueue(MockResponse().setResponseCode(404)) // still does not exist
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrowsIo { client.ensureCollection("forbidden") }
        assertTrue(e.message!!.contains("MKCOL 403 for forbidden"))
        assertTrue(e.message!!.contains("remote.php/dav/files/<username>"))
    }

    @Test
    fun ensureCollectionFallsBackToDepth1Probe() {
        expectRequests(3)
        // Server rejects Depth 0 but answers Depth 1 multistatus.
        server.enqueue(MockResponse().setResponseCode(403)) // MKCOL: exists
        server.enqueue(MockResponse().setResponseCode(403)) // PROPFIND Depth 0 rejected
        server.enqueue(selfOnly("/dav/dav-only-depth1/")) // Depth 1 OK
        client.ensureCollection("dav-only-depth1")
        assertEquals("MKCOL", server.takeRequest().method)
        val depth0 = server.takeRequest()
        assertEquals("PROPFIND", depth0.method)
        assertEquals("0", depth0.getHeader("Depth"))
        val depth1 = server.takeRequest()
        assertEquals("PROPFIND", depth1.method)
        assertEquals("1", depth1.getHeader("Depth"))
    }

    @Test
    fun ensureCollectionEmptyPathIsNoOp() {
        expectRequests(0)
        client.ensureCollection("")
        client.ensureCollection("///")
    }

    @Test
    fun ensureCollectionPreservesSegmentWhitespaceAndEncodesPaths() {
        expectRequests(6)
        repeat(6) { server.enqueue(MockResponse().setResponseCode(201)) }
        client.ensureCollection("sync/Docs ")
        client.ensureCollection("sync/ Leading ")
        client.ensureCollection("plain/child")

        val requests = (1..6).map { server.takeRequest() }
        assertEquals(
            listOf(
                "/dav/sync/", "/dav/sync/Docs%20/",
                "/dav/sync/", "/dav/sync/%20Leading%20/",
                "/dav/plain/", "/dav/plain/child/",
            ),
            requests.map { it.path },
        )
        assertTrue(requests.all { it.method == "MKCOL" })
        assertTrue(requests.all { it.getHeader("Accept-Encoding") == "identity" })
    }

    @Test
    fun ensureCollectionThrowsOn500() {
        expectRequests(3)
        server.enqueue(MockResponse().setResponseCode(500))
        // Not tolerated: existence probes (Depth 0, then Depth 1) both fail.
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrowsIo { client.ensureCollection("x") }
        assertTrue(e.message!!.contains("MKCOL 500 for x"))
    }

    // ---- PUT / GET / HEAD / DELETE ---------------------------------------------

    @Test
    fun putSendsBodyWithCreateOnlyGuard() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(201))
        client.put("photos/my file.jpg", "hello".toRequestBody("application/octet-stream".toMediaType()))
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/dav/photos/my%20file.jpg", req.path)
        assertEquals("*", req.getHeader("If-None-Match"))
        assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
        assertEquals("hello", req.body.readUtf8())
    }

    @Test
    fun putThrowsOn412AndMapsLockedQuotaRateLimit() {
        expectRequests(6)
        server.enqueue(MockResponse().setResponseCode(412))
        var e = assertThrowsIo { client.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("PUT"))
        assertTrue(e.message!!.contains("412"))

        server.enqueue(MockResponse().setResponseCode(423))
        e = assertThrowsIo { client.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("locked"))

        server.enqueue(MockResponse().setResponseCode(507))
        e = assertThrowsIo { client.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("quota"))

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        e = assertThrowsIo { client.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("rate limited"))
        assertTrue(e.message!!.contains("30s"))

        // A 429 records a global cooldown on this client for subsequent
        // requests; use a fresh client to keep testing status mapping only.
        val fresh = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret")
        server.enqueue(MockResponse().setResponseCode(503))
        e = assertThrowsIo { fresh.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("maintenance"))

        server.enqueue(MockResponse().setResponseCode(409))
        e = assertThrowsIo { fresh.put("a.txt", "x".toRequestBody(null)) }
        assertTrue(e.message!!.contains("conflict"))
    }

    @Test
    fun putRedirectIsNotFollowedAndBodyIsNeverResentAsGet() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/other/a.txt"))
        val e = assertThrowsIo { client.put("a.txt", "data".toRequestBody(null)) }
        assertTrue(e.message!!.contains("307"))
        assertEquals("PUT", server.takeRequest().method)
    }

    @Test
    fun getReturnsBodyAndThrowsOn404WithMappedMessage() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(200).setBody("file-content"))
        assertEquals("file-content", client.openGet("a/b.txt").string())
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/dav/a/b.txt", get.path)

        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrowsIo { client.openGet("missing.txt") }
        assertTrue(e.message!!.contains("GET"))
        assertTrue(e.message!!.contains("not found (404)"))
    }

    @Test
    fun getRejectsForcedContentEncoding() {
        expectRequests(1)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Encoding", "gzip")
                .setBody("compressed-bytes"),
        )
        val e = assertThrowsIo { client.openGet("a.txt") }
        assertTrue(e.message!!.contains("Content-Encoding"))
    }

    @Test
    fun getRedirectIsNotFollowed() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/login"))
        val e = assertThrowsIo { client.openGet("a.txt") }
        assertTrue(e.message!!.contains("302"))
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun headReportsExplicitOutcomes() {
        expectRequests(8)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "12"))
        assertEquals(HeadResult.Size(12), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(405))
        assertEquals(HeadResult.Unsupported(405), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(501))
        assertEquals(HeadResult.Unsupported(501), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(HeadResult.Failed(404, "HTTP 404"), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(403))
        val forbidden = client.head("a.bin") as HeadResult.Failed
        assertEquals(403, forbidden.code)
        assertTrue(forbidden.reason.contains("forbidden (403)"))

        // 200 without Content-Length: object exists, length unverifiable.
        // (An interceptor strips the header MockWebServer would add.)
        server.enqueue(MockResponse().setResponseCode(200))
        val noLengthClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request()).newBuilder().removeHeader("Content-Length").build()
            }.build(),
        )
        assertEquals(HeadResult.Unsupported(200), noLengthClient.head("a.bin"))

        // Content-Encoding gzip: length is the compressed size, untrusted.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", "20")
                .setHeader("Content-Encoding", "gzip"),
        )
        assertEquals(HeadResult.Encoded, client.head("a.bin"))

        // Content-Encoding: identity is NOT an encoded response.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", "7")
                .setHeader("Content-Encoding", "identity"),
        )
        assertEquals(HeadResult.Size(7), client.head("a.bin"))

        repeat(8) {
            val r = server.takeRequest()
            assertEquals("HEAD", r.method)
            assertEquals("identity", r.getHeader("Accept-Encoding"))
        }
    }

    @Test
    fun headSizeReturnsSizeOrNull() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "4242"))
        assertEquals(4242L, client.headSize("a.bin"))
        server.enqueue(MockResponse().setResponseCode(405))
        assertNull(client.headSize("a.bin"))
        assertEquals("HEAD", server.takeRequest().method)
        assertEquals("HEAD", server.takeRequest().method)
    }

    @Test
    fun deleteSucceedsOn204Tolerates404AndThrowsOn500() {
        expectRequests(3)
        server.enqueue(MockResponse().setResponseCode(204))
        client.delete("partial.bin")
        server.enqueue(MockResponse().setResponseCode(404))
        client.delete("already-gone.bin") // 404 is tolerated (idempotent cleanup)
        server.enqueue(MockResponse().setResponseCode(500))
        val e = assertThrowsIo { client.delete("x.bin") }
        assertTrue(e.message!!.contains("DELETE"))
        assertTrue(e.message!!.contains("HTTP 500"))
        assertEquals("DELETE", server.takeRequest().method)
        assertEquals("DELETE", server.takeRequest().method)
        assertEquals("DELETE", server.takeRequest().method)
    }

    // ---- URL building -------------------------------------------------------

    @Test
    fun decodedServerPathJoinsBasePathAndRelative() {
        assertEquals("/dav/a b/c.txt", client.decodedServerPath("a b/c.txt"))
        assertEquals("/dav", client.decodedServerPath(""))
        assertEquals("/dav/x", client.decodedServerPath("/x/"))
    }

    @Test
    fun rootBaseUrlDecodedPath() {
        expectRequests(0)
        val rootClient = WebDavClient(server.url("/").toString(), "u", "p")
        assertEquals("/photos", rootClient.decodedServerPath("photos"))
        assertEquals("/", rootClient.decodedServerPath(""))
    }

    @Test
    fun rawSpaceAndPercentEncodedBaseUrlAreHandled() {
        expectRequests(1)
        val rawSpace = WebDavClient(server.url("/remote.php/dav/files/John Doe").toString(), "u", "p")
        assertEquals("/remote.php/dav/files/John Doe/Photos", rawSpace.decodedServerPath("Photos"))
        server.enqueue(
            multistatus(
                collectionEntry("/remote.php/dav/files/John%20Doe/Photos/"),
                fileEntry("/remote.php/dav/files/John%20Doe/Photos/a%20b.txt", 4),
            ),
        )
        val entries = rawSpace.list("Photos")
        assertEquals("Photos", entries[0].fileName)
        assertTrue(entries[0].isCollection)
        assertTrue(entries[1].fileName == "a b.txt")
        val encoded = WebDavClient(server.url("/remote.php/dav/files/John%20Doe").toString(), "u", "p")
        assertEquals("/remote.php/dav/files/John Doe/Photos", encoded.decodedServerPath("Photos"))
    }

    @Test
    fun constructorRejectsEmbeddedCredentialsInBaseUrl() {
        assertThrows(IllegalArgumentException::class.java) {
            WebDavClient("https://user:pass@dav.example.com/dav", "user", "pass")
        }
    }

    @Test
    fun digestAuthNegotiatesChallengeAndComputesResponse() {
        expectRequests(2)
        val digestClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret", auth = WebDavAuth.DIGEST,
        )
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader("WWW-Authenticate", "Digest realm=\"dav\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5, opaque=\"op\""),
        )
        server.enqueue(selfOnly("/dav/"))
        assertNull(digestClient.testConnectionDetailed())
        val first = server.takeRequest()
        assertNull("digest must wait for the 401 challenge", first.getHeader("Authorization"))
        val second = server.takeRequest()
        val auth = second.getHeader("Authorization")!!
        assertTrue(auth.startsWith("Digest "))
        assertTrue(auth.contains("username=\"alice\""))
        assertTrue(auth.contains("realm=\"dav\""))
        assertTrue(auth.contains("nonce=\"abc123\""))
        assertTrue(auth.contains("uri=\"/dav/\""))
        assertTrue(auth.contains("qop=auth"))
        assertTrue(auth.contains("nc=00000001"))
        assertTrue(auth.contains("opaque=\"op\""))
        val cnonce = Regex("cnonce=\"([^\"]+)\"").find(auth)!!.groupValues[1]
        fun md5(v: String) = java.security.MessageDigest.getInstance("MD5")
            .digest(v.toByteArray()).joinToString("") { "%02x".format(it) }
        val ha1 = md5("alice:dav:s3cret")
        val ha2 = md5("PROPFIND:/dav/")
        val expected = md5("$ha1:abc123:00000001:$cnonce:auth:$ha2")
        assertTrue("response digest should match RFC 2617: $auth", auth.contains("response=\"$expected\""))
    }

    @Test
    fun retryPolicyRetriesTransientHeadFailures() {
        expectRequests(2)
        val retryClient = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret", retries = 2)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "7"))
        assertEquals(HeadResult.Size(7), retryClient.head("a.bin"))
        assertEquals("HEAD", server.takeRequest().method)
        assertEquals("HEAD", server.takeRequest().method)
    }

    @Test
    fun conditionalReplaceAndDeleteSendIfMatchAndHonour412() {
        expectRequests(4)
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(412))
        assertTrue(client.putReplace("a.txt", "new".toRequestBody(null), "\"e1\""))
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("\"e1\"", put.getHeader("If-Match"))
        assertNull(put.getHeader("If-None-Match"))
        assertFalse(client.putReplace("a.txt", "new".toRequestBody(null), "\"e2\""))
        val put412 = server.takeRequest()
        assertEquals("\"e2\"", put412.getHeader("If-Match"))
        assertTrue(client.deleteRemoteConditional("a.txt", "\"e1\""))
        val del = server.takeRequest()
        assertEquals("DELETE", del.method)
        assertEquals("\"e1\"", del.getHeader("If-Match"))
        assertFalse(client.deleteRemoteConditional("a.txt", "\"e2\""))
        assertEquals("\"e2\"", server.takeRequest().getHeader("If-Match"))
    }

    @Test
    fun conditionalGetSendsIfMatchAndFailsOn412() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(200).setBody("fresh"))
        client.openGetChecked("a.txt", "\"e1\"").use { assertEquals("fresh", it.string()) }
        assertEquals("\"e1\"", server.takeRequest().getHeader("If-Match"))
        server.enqueue(MockResponse().setResponseCode(412))
        val e = assertThrowsIo { client.openGetChecked("a.txt", "\"old\"") }
        assertTrue(e.message!!.contains("412"))
        assertEquals("\"old\"", server.takeRequest().getHeader("If-Match"))
    }

    @Test
    fun moveRemoteSendsDestinationOverwriteFAndOptionalIfMatch() {
        expectRequests(2)
        val base = server.url("/dav/").toString().trimEnd('/')
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(
            client.moveRemote(
                "sync/a b.txt",
                "sync/.wds-trash/20260101T000000Z-a b.txt",
                "\"e1\"",
            ),
        )
        val first = server.takeRequest()
        assertEquals("MOVE", first.method)
        assertEquals("/dav/sync/a%20b.txt", first.path)
        assertEquals("$base/sync/.wds-trash/20260101T000000Z-a%20b.txt", first.getHeader("Destination"))
        assertEquals("F", first.getHeader("Overwrite"))
        assertEquals("\"e1\"", first.getHeader("If-Match"))
        assertEquals("identity", first.getHeader("Accept-Encoding"))
        assertTrue(first.getHeader("Authorization")!!.startsWith("Basic "))

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.moveRemote("sync/b.txt", "sync/.wds-trash/20260101T000001Z-b.txt"))
        val second = server.takeRequest()
        assertEquals("MOVE", second.method)
        assertEquals("/dav/sync/b.txt", second.path)
        assertEquals("$base/sync/.wds-trash/20260101T000001Z-b.txt", second.getHeader("Destination"))
        assertEquals("F", second.getHeader("Overwrite"))
        assertNull(second.getHeader("If-Match"))
    }

    @Test
    fun moveRemoteReturnsFalseOn412And409AndThrowsMappedErrors() {
        expectRequests(8)
        server.enqueue(MockResponse().setResponseCode(412))
        assertFalse(client.moveRemote("sync/a.txt", "sync/.wds-trash/x-a.txt", "\"old\""))
        assertEquals("\"old\"", server.takeRequest().getHeader("If-Match"))
        server.enqueue(MockResponse().setResponseCode(409))
        assertFalse(client.moveRemote("sync/a.txt", "sync/.wds-trash/x-a.txt"))
        server.enqueue(MockResponse().setResponseCode(404))
        val notFound = assertThrowsIo { client.moveRemote("sync/missing.txt", "sync/.wds-trash/x.txt") }
        assertTrue(notFound.message!!.contains("MOVE"))
        assertTrue(notFound.message!!.contains("not found (404)"))
        server.enqueue(MockResponse().setResponseCode(500))
        val serverError = assertThrowsIo { client.moveRemote("sync/a.txt", "sync/.wds-trash/x.txt") }
        assertTrue(serverError.message!!.contains("MOVE"))
        assertTrue(serverError.message!!.contains("HTTP 500"))
        server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/other"))
        val redirect = assertThrowsIo { client.moveRemote("sync/a.txt", "sync/.wds-trash/x.txt") }
        assertTrue(redirect.message!!.contains("301"))
        server.enqueue(MockResponse().setResponseCode(403))
        val forbidden = assertThrowsIo { client.moveRemote("sync/a.txt", "sync/.wds-trash/x.txt") }
        assertTrue(forbidden.message!!.contains("forbidden (403)"))
        server.enqueue(MockResponse().setResponseCode(207))
        val multistatus = assertThrowsIo { client.moveRemote("sync/a.txt", "sync/.wds-trash/x.txt") }
        assertTrue(multistatus.message!!.contains("MOVE"))
        assertTrue(multistatus.message!!.contains("HTTP 207"))
        server.enqueue(MockResponse().setResponseCode(200))
        val okButNotMove = assertThrowsIo { client.moveRemote("sync/a.txt", "sync/.wds-trash/x.txt") }
        assertTrue(okButNotMove.message!!.contains("MOVE"))
        assertTrue(okButNotMove.message!!.contains("HTTP 200"))
        repeat(7) { assertEquals("MOVE", server.takeRequest().method) }
    }

    @Test
    fun moveRemoteIsNotRetriedEvenWhenRetriesConfigured() {
        expectRequests(1)
        val retryClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret", retries = 2,
        )
        server.enqueue(MockResponse().setResponseCode(503))
        val e = assertThrowsIo { retryClient.moveRemote("sync/a.txt", "sync/.wds-trash/x-a.txt") }
        assertTrue(e.message!!.contains("503"))
    }

    // ---- PROPFIND stat ------------------------------------------------------

    @Test
    fun statParsesDepth0PropertiesAndEncodesPath() {
        expectRequests(2)
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/sync/a%20b.txt",
                    "<d:resourcetype/><d:getcontentlength>42</d:getcontentlength>" +
                        "<d:getlastmodified>Sat, 26 Dec 2026 12:34:56 GMT</d:getlastmodified>" +
                        "<d:getetag>\"e1\"</d:getetag>",
                ),
            ),
        )
        val stat = client.stat("sync/a b.txt")
        assertNotNull(stat)
        assertEquals(42L, stat!!.size)
        assertEquals(Instant.parse("2026-12-26T12:34:56Z").toEpochMilli(), stat.lastModifiedEpochMs)
        assertEquals("\"e1\"", stat.etag)
        val first = server.takeRequest()
        assertEquals("PROPFIND", first.method)
        assertEquals("0", first.getHeader("Depth"))
        assertEquals("/dav/sync/a%20b.txt", first.path)
        assertEquals("identity", first.getHeader("Accept-Encoding"))
        assertTrue(first.getHeader("Authorization")!!.startsWith("Basic "))
        val body = first.body.readUtf8()
        assertTrue(body.contains("getetag"))
        assertTrue(body.contains("getcontentlength"))
        assertTrue(body.contains("getlastmodified"))
        assertTrue(body.contains("resourcetype"))

        // Encrypted token / space path is percent-encoded without trimming.
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/sync/wds1-a%20b.enc",
                    "<d:resourcetype/><d:getcontentlength>7</d:getcontentlength>" +
                        "<d:getetag>\"tok\"</d:getetag>",
                ),
            ),
        )
        val tokenStat = client.stat("sync/wds1-a b.enc")
        assertNotNull(tokenStat)
        assertEquals(7L, tokenStat!!.size)
        assertNull(tokenStat.lastModifiedEpochMs)
        assertEquals("\"tok\"", tokenStat.etag)
        assertEquals("/dav/sync/wds1-a%20b.enc", server.takeRequest().path)
    }

    @Test
    fun statReturnsNullForMissingPropsBadResponsesCollectionsAndRedirects() {
        expectRequests(7)
        // Missing optional props -> null fields (but entry exists).
        server.enqueue(multistatus(statEntry("/dav/sync/empty.txt", "<d:resourcetype/>")))
        val missingProps = client.stat("sync/empty.txt")
        assertNotNull(missingProps)
        assertNull(missingProps!!.size)
        assertNull(missingProps.lastModifiedEpochMs)
        assertNull(missingProps.etag)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.stat("sync/missing.txt"))
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(405))
        assertNull(client.stat("sync/a.txt"))
        server.takeRequest()

        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", "application/xml")
                .setBody("<html>not xml</html>"),
        )
        assertNull(client.stat("sync/a.txt"))
        server.takeRequest()

        // Collection entry is rejected even if a size/etag were present.
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/sync/dir/",
                    "<d:resourcetype><d:collection/></d:resourcetype>" +
                        "<d:getcontentlength>9</d:getcontentlength><d:getetag>\"d\"</d:getetag>",
                ),
            ),
        )
        assertNull(client.stat("sync/dir"))
        server.takeRequest()

        // Multistatus without the requested self entry -> null.
        server.enqueue(multistatus(fileEntry("/dav/sync/other.txt", 5)))
        assertNull(client.stat("sync/a.txt"))
        server.takeRequest()

        // Redirects are not followed; non-207 -> null.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
        assertNull(client.stat("sync/a.txt"))
        val redirectReq = server.takeRequest()
        assertEquals("PROPFIND", redirectReq.method)
        assertEquals("/dav/sync/a.txt", redirectReq.path)
    }

    // ---- If-Match sanity ----------------------------------------------------

    @Test
    fun wildcardAndMalformedIfMatchAreRejectedWithoutSendingRequest() {
        expectRequests(0)
        val badValues = listOf(
            "*",
            "\"e1\" ",
            " \"e1\"",
            "\"e 1\"",
            "\"e1\"\n",
            "\"e1\"\r",
            "\t\"e1\"",
            "e1",
            "W/*",
            "\"bad\"tag\"",
        )
        for (bad in badValues) {
            val put = assertThrowsIo {
                client.putReplace("a.txt", "new".toRequestBody(null), bad)
            }
            assertTrue("putReplace($bad): ${put.message}", put.message!!.contains("If-Match"))
            val del = assertThrowsIo { client.deleteRemoteConditional("a.txt", bad) }
            assertTrue("delete($bad): ${del.message}", del.message!!.contains("If-Match"))
            val move = assertThrowsIo { client.moveRemote("a.txt", "b.txt", bad) }
            assertTrue("move($bad): ${move.message}", move.message!!.contains("If-Match"))
            val get = assertThrowsIo { client.openGetRange("a.txt", 0, bad, null) }
            assertTrue("get($bad): ${get.message}", get.message!!.contains("If-Match"))
            val checked = assertThrowsIo { client.openGetChecked("a.txt", bad) }
            assertTrue("checked($bad): ${checked.message}", checked.message!!.contains("If-Match"))
        }
        val wildcard = assertThrowsIo {
            client.putReplace("a.txt", "new".toRequestBody(null), "*")
        }
        assertTrue(wildcard.message!!.contains("wildcard"))
    }

    @Test
    fun weakIfMatchIsSentAsHeaderSoServerCanRejectAndBlankIsOmitted() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(412))
        assertFalse(client.putReplace("a.txt", "new".toRequestBody(null), "W/\"e1\""))
        assertEquals("W/\"e1\"", server.takeRequest().getHeader("If-Match"))

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.putReplace("a.txt", "new".toRequestBody(null), null))
        assertNull(server.takeRequest().getHeader("If-Match"))
    }

    // ---- range-resume GET ---------------------------------------------------

    @Test
    fun rangeGetSendsRangeIfRangeIdentityAndIfMatch() {
        expectRequests(1)
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 100-103/200")
                .setHeader("ETag", "\"e1\"")
                .setBody("abcd"),
        )
        val result = client.openGetRange("a.bin", 100, "\"e1\"", "\"e1\"")
        val partial = result as RangeGetResult.Partial
        assertEquals(100L, partial.start)
        assertEquals(103L, partial.endInclusive)
        assertEquals(200L, partial.total)
        assertEquals("abcd", partial.body.use { it.string() })
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/dav/a.bin", req.path)
        assertEquals("bytes=100-", req.getHeader("Range"))
        assertEquals("\"e1\"", req.getHeader("If-Range"))
        assertEquals("\"e1\"", req.getHeader("If-Match"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
    }

    @Test
    fun rangeGetValidatesWildcardTotalAndAcceptsBytesRange() {
        expectRequests(1)
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-9/*")
                .setBody("fghij"),
        )
        val partial = client.openGetRange("a.bin", 5, null, null) as RangeGetResult.Partial
        assertEquals(5L, partial.start)
        assertEquals(9L, partial.endInclusive)
        assertNull(partial.total)
        assertEquals("fghij", partial.body.use { it.string() })
    }

    @Test
    fun rangeGetAtOffsetZeroIsPlainGetAndStillSendsIfMatch() {
        expectRequests(2)
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val full = client.openGetRange("a.txt", 0, null, "\"ignored-if-range\"") as RangeGetResult.Full
        assertEquals("hello", full.body.use { it.string() })
        val first = server.takeRequest()
        assertNull(first.getHeader("Range"))
        assertNull(first.getHeader("If-Range"))
        assertNull(first.getHeader("If-Match"))
        assertEquals("identity", first.getHeader("Accept-Encoding"))

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("ETag", "\"m1\"")
                .setBody("fresh"),
        )
        val checked = client.openGetRange("a.txt", 0, "\"m1\"", null) as RangeGetResult.Full
        assertEquals("fresh", checked.body.use { it.string() })
        val second = server.takeRequest()
        assertNull(second.getHeader("Range"))
        assertNull(second.getHeader("If-Range"))
        assertEquals("\"m1\"", second.getHeader("If-Match"))
    }

    @Test
    fun rangeGet200ReturnsFullWhenServerIgnoresRange() {
        expectRequests(1)
        server.enqueue(MockResponse().setResponseCode(200).setBody("whole-file"))
        val result = client.openGetRange("a.bin", 42, null, "\"r1\"")
        val full = result as RangeGetResult.Full
        assertEquals("whole-file", full.body.use { it.string() })
        val req = server.takeRequest()
        assertEquals("bytes=42-", req.getHeader("Range"))
        assertEquals("\"r1\"", req.getHeader("If-Range"))
    }

    @Test
    fun rangeGet200WithIfMatchRequiresPresentMatchingResponseEtag() {
        expectRequests(4)
        // Missing ETag on a conditional 200 is untrusted.
        server.enqueue(MockResponse().setResponseCode(200).setBody("untrusted"))
        var e = assertThrowsIo { client.openGetRange("a.txt", 0, "\"m1\"", null) }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        assertEquals("\"m1\"", server.takeRequest().getHeader("If-Match"))

        // Different ETag on a conditional 200 is rejected.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"m2\"").setBody("stale"),
        )
        e = assertThrowsIo { client.openGetRange("a.txt", 0, "\"m1\"", null) }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        server.takeRequest()

        // Matching ETag is accepted.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"m1\"").setBody("fresh"),
        )
        val full = client.openGetRange("a.txt", 0, "\"m1\"", null) as RangeGetResult.Full
        assertEquals("fresh", full.body.use { it.string() })
        server.takeRequest()

        // If-Range only (no If-Match) on 200 ignored-Range response has no ETag requirement.
        server.enqueue(MockResponse().setResponseCode(200).setBody("whole-new"))
        val ignoredRange = client.openGetRange("a.bin", 10, null, "\"r1\"") as RangeGetResult.Full
        assertEquals("whole-new", ignoredRange.body.use { it.string() })
        server.takeRequest()
    }

    @Test
    fun rangeGetOmitsWeakOrMalformedIfRangeAndAcceptsOnlyValidStrong() {
        expectRequests(3)
        // Weak If-Range is omitted; response 206 has no validator to match.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-6/10")
                .setBody("ab"),
        )
        val weak = client.openGetRange("a.bin", 5, null, "W/\"e1\"") as RangeGetResult.Partial
        assertEquals("ab", weak.body.use { it.string() })
        val weakReq = server.takeRequest()
        assertEquals("bytes=5-", weakReq.getHeader("Range"))
        assertNull(weakReq.getHeader("If-Range"))

        // Malformed If-Range is omitted too.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-6/10")
                .setBody("cd"),
        )
        val malformed = client.openGetRange("a.bin", 5, null, "e1") as RangeGetResult.Partial
        assertEquals("cd", malformed.body.use { it.string() })
        val malformedReq = server.takeRequest()
        assertEquals("bytes=5-", malformedReq.getHeader("Range"))
        assertNull(malformedReq.getHeader("If-Range"))

        // Valid strong If-Range is sent and requires matching response ETag.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-6/10")
                .setHeader("ETag", "\"e1\"")
                .setBody("ef"),
        )
        val valid = client.openGetRange("a.bin", 5, null, "\"e1\"") as RangeGetResult.Partial
        assertEquals("ef", valid.body.use { it.string() })
        assertEquals("\"e1\"", server.takeRequest().getHeader("If-Range"))
    }

    @Test
    fun rangeGet412ReturnsPreconditionFailedAnd416ParsesTotal() {
        expectRequests(4)
        server.enqueue(MockResponse().setResponseCode(412).setBody("changed"))
        val precondition = client.openGetRange("a.bin", 10, "\"old\"", null)
            as RangeGetResult.PreconditionFailed
        assertTrue(precondition.message.contains("412"))
        server.takeRequest()

        server.enqueue(
            MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */1234"),
        )
        val numeric = client.openGetRange("a.bin", 10, null, "\"r1\"") as RangeGetResult.Unsatisfiable
        assertEquals(1234L, numeric.total)
        assertTrue(numeric.message.contains("416"))
        server.takeRequest()

        server.enqueue(
            MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */*"),
        )
        val wildcard = client.openGetRange("a.bin", 10, null, "\"r1\"") as RangeGetResult.Unsatisfiable
        assertNull(wildcard.total)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(416))
        val missing = client.openGetRange("a.bin", 10, null, "\"r1\"") as RangeGetResult.Unsatisfiable
        assertNull(missing.total)
        server.takeRequest()
    }

    @Test
    fun rangeGetRejectsMalformedOrMismatchedContentRange() {
        val cases = listOf(
            null to "missing",
            "bytes 10-19/100" to "wrong start",
            "bytes 5-4/100" to "end before start",
            "bytes 5-19/19" to "total not greater than end",
            "items 5-9/20" to "bad unit",
            "bytes 5-9" to "no total",
        )
        expectRequests(cases.size)
        for ((header, label) in cases) {
            val response = MockResponse().setResponseCode(206).setBody("0123")
            if (header != null) response.setHeader("Content-Range", header)
            server.enqueue(response)
            val e = assertThrowsIo { client.openGetRange("a.bin", 5, null, "\"r1\"") }
            assertTrue("$label: ${e.message}", e is InvalidResponseException)
            assertTrue("$label: ${e.message}", e.message!!.contains("Content-Range"))
            server.takeRequest()
        }
    }

    @Test
    fun rangeGetRejectsForcedContentEncodingOn200And206() {
        expectRequests(2)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Encoding", "gzip")
                .setBody("compressed"),
        )
        var e = assertThrowsIo { client.openGetRange("a.bin", 0, null, null) }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("Content-Encoding"))
        server.takeRequest()

        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-3/4")
                .setHeader("Content-Encoding", "gzip")
                .setBody("comp"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 0, null, null) }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("Content-Encoding"))
        server.takeRequest()
    }

    @Test
    fun rangeGetErrorMappingPreservesHttpStatusAndNeverFollowsRedirects() {
        expectRequests(4)
        server.enqueue(MockResponse().setResponseCode(404))
        var e = assertThrowsIo { client.openGetRange("missing.bin", 3, null, "\"r1\"") }
        val notFound = e as HttpStatusException
        assertEquals(404, notFound.code)
        assertNull(notFound.retryAfterSeconds)
        assertTrue(e.message!!.contains("GET"))
        assertTrue(e.message!!.contains("not found (404)"))
        server.takeRequest()

        server.enqueue(
            MockResponse().setResponseCode(429).setHeader("Retry-After", "17"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 3, null, "\"r1\"") }
        val limited = e as HttpStatusException
        assertEquals(429, limited.code)
        assertEquals(17L, limited.retryAfterSeconds)
        assertTrue(e.message!!.contains("rate limited (429)"))
        assertTrue(e.message!!.contains("17s"))
        server.takeRequest()

        // A 429 records a global cooldown; use a fresh client for the
        // remaining non-rate-limit status mapping assertions.
        val fresh = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret")
        server.enqueue(MockResponse().setResponseCode(500))
        e = assertThrowsIo { fresh.openGetRange("a.bin", 3, null, "\"r1\"") }
        assertEquals(500, (e as HttpStatusException).code)
        assertEquals("GET", server.takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
        e = assertThrowsIo { fresh.openGetRange("a.bin", 3, null, "\"r1\"") }
        val redirect = e as HttpStatusException
        assertEquals(302, redirect.code)
        assertTrue(e.message!!.contains("302"))
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun rangeGetRejectsNegativeOffsetWithoutSendingRequest() {
        expectRequests(0)
        assertThrows(IllegalArgumentException::class.java) {
            client.openGetRange("a.bin", -1, null, null)
        }
    }

    @Test
    fun retryInterceptorReplaysRangeAndIfRangeOn503Then206() {
        expectRequests(2)
        val retryClient = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret", retries = 2,
        )
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 4-6/7")
                .setHeader("ETag", "\"e1\"")
                .setBody("def"),
        )
        val partial = retryClient.openGetRange("a.bin", 4, null, "\"e1\"") as RangeGetResult.Partial
        assertEquals(4L, partial.start)
        assertEquals(6L, partial.endInclusive)
        assertEquals(7L, partial.total)
        assertEquals("def", partial.body.use { it.string() })
        repeat(2) {
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("bytes=4-", req.getHeader("Range"))
            assertEquals("\"e1\"", req.getHeader("If-Range"))
            assertEquals("identity", req.getHeader("Accept-Encoding"))
        }
    }

    @Test
    fun rangeGet206RequiresMatchingResponseEtagWhenAValidatorWasSent() {
        expectRequests(7)
        // If-Range validator mismatch.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-12/20")
                .setHeader("ETag", "\"r2\"")
                .setBody("abc"),
        )
        var e = assertThrowsIo { client.openGetRange("a.bin", 10, null, "\"r1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        assertEquals("\"r1\"", server.takeRequest().getHeader("If-Range"))

        // If-Match validator mismatch (offset 0 still checks the sent validator).
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-2/20")
                .setHeader("ETag", "\"m2\"")
                .setBody("abc"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 0, "\"m1\"", null) }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        assertEquals("\"m1\"", server.takeRequest().getHeader("If-Match"))

        // Weak response ETag never strong-matches a strong validator.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-12/20")
                .setHeader("ETag", "W/\"r1\"")
                .setBody("abc"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 10, null, "\"r1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        server.takeRequest()

        // Missing ETag header is rejected when a validator was sent.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-12/20")
                .setBody("xyz"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 10, null, "\"r1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("cannot be verified"))
        server.takeRequest()

        // Matching response ETag is accepted.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-12/20")
                .setHeader("ETag", " \"r1\" ")
                .setBody("abc"),
        )
        val matched = client.openGetRange("a.bin", 10, null, "\"r1\"") as RangeGetResult.Partial
        assertEquals("abc", matched.body.use { it.string() })
        server.takeRequest()

        // No validator sent: missing ETag is accepted.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-12/20")
                .setBody("xyz"),
        )
        val missingWithoutValidator = client.openGetRange("a.bin", 10, null, null)
            as RangeGetResult.Partial
        assertEquals("xyz", missingWithoutValidator.body.use { it.string() })
        server.takeRequest()

        // No validator sent: any ETag is accepted.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-2/20")
                .setHeader("ETag", "W/\"anything\"")
                .setBody("qrs"),
        )
        val unchecked = client.openGetRange("a.bin", 0, null, null) as RangeGetResult.Partial
        assertEquals("qrs", unchecked.body.use { it.string() })
        server.takeRequest()
    }

    @Test
    fun rangeGet206ExposesPartialRangeDigestOnlyForThatResponse() {
        expectRequests(1)
        val partialBytes = "bcde".toByteArray()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(partialBytes)
        val digestHex = digest.joinToString("") { "%02x".format(it) }
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 1-4/5")
                .setHeader("ETag", "\"e1\"")
                .setHeader("Digest", "sha-256=${Base64.getEncoder().encodeToString(digest)}")
                .setBody(okio.Buffer().write(partialBytes)),
        )
        val result = client.openGetRange("a.bin", 1, null, null, null) as RangeGetResult.Partial
        assertEquals("bcde", result.body.use { it.string() })
        assertEquals(1L, result.start)
        assertEquals(4L, result.endInclusive)
        assertEquals(5L, result.total)
        assertEquals(ChecksumAlgorithm.SHA256, result.checksum!!.algorithm)
        assertEquals(digestHex, result.checksum!!.hexDigest)
        val req = server.takeRequest()
        assertEquals("bytes=1-", req.getHeader("Range"))
    }

    @Test
    fun putWithChecksumReplaysBodyAfterExpect417AndVerifiesReplayedDigest() {
        val payload = "replayed checksum body".toByteArray()
        val expectedHex = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload).joinToString("") { "%02x".format(it) }
        val serverSocket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val secondBody = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val firstHadExpect = java.util.concurrent.atomic.AtomicBoolean(false)
        val secondHadExpect = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread {
            var requestIndex = 0
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: java.net.SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                try {
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().buffered()
                    fun readLine(): String? {
                        val sb = StringBuilder()
                        while (true) {
                            val b = input.read()
                            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                            if (b == '\n'.code) return sb.toString().trimEnd('\r')
                            sb.append(b.toChar())
                        }
                    }
                    val requestLine = readLine() ?: continue
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] =
                                line.substring(colon + 1).trim()
                        }
                    }
                    val isFirst = requestIndex++ == 0
                    if (isFirst) {
                        firstHadExpect.set(headers["expect"] != null)
                        socket.getOutputStream().write(
                            ("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                        )
                        socket.getOutputStream().flush()
                    } else {
                        secondHadExpect.set(headers["expect"] != null)
                        val length = headers["content-length"]?.toIntOrNull() ?: 0
                        val body = ByteArray(length)
                        var read = 0
                        while (read < length) {
                            val n = input.read(body, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        secondBody.set(body.copyOf(read))
                        val digestB64 = Base64.getEncoder().encodeToString(
                            java.security.MessageDigest.getInstance("SHA-256").digest(body),
                        )
                        socket.getOutputStream().write(
                            ("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n" +
                                "Digest: sha-256=$digestB64\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        socket.getOutputStream().flush()
                    }
                    assertTrue(requestLine.startsWith("PUT "))
                } catch (_: Exception) {
                    // Keep accepting until the test closes the socket.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
        thread.start()
        try {
            val expectClient = WebDavClient(
                "http://127.0.0.1:${serverSocket.localPort}/dav/", "u", "p",
                expectContinue = true, readTimeoutSeconds = 5, writeTimeoutSeconds = 5,
            )
            val result = expectClient.putWithChecksum(
                "e.bin", payload.toRequestBody("application/octet-stream".toMediaType()),
            )
            assertEquals(expectedHex, result!!.hexDigest)
            assertTrue(firstHadExpect.get())
            assertFalse(secondHadExpect.get())
            assertTrue(payload.contentEquals(secondBody.get()!!))
        } finally {
            runCatching { serverSocket.close() }
            thread.join(5_000)
        }
    }

    // ---- expected listing ETag validation -----------------------------------

    @Test
    fun rangeGet200ExpectedWeakEtagUsesWeakComparison() {
        expectRequests(9)
        // Weak expected matches weak response with same opaque tag.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "W/\"e1\"").setBody("ok"),
        )
        val weakMatch = client.openGetRange("a.txt", 0, null, null, "W/\"e1\"")
            as RangeGetResult.Full
        assertEquals("ok", weakMatch.body.use { it.string() })
        val req1 = server.takeRequest()
        assertNull(req1.getHeader("Range"))
        assertNull(req1.getHeader("If-Match"))
        assertNull(req1.getHeader("If-Range"))

        // Weak expected matches a strong response with the same opaque tag
        // (RFC 9110 §8.8.3.2 weak comparison).
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody("strong"),
        )
        val strongResponse = client.openGetRange("a.txt", 0, null, null, "W/\"e1\"")
            as RangeGetResult.Full
        assertEquals("strong", strongResponse.body.use { it.string() })
        server.takeRequest()

        // Weak expected mismatch is rejected.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "W/\"e2\"").setBody("wrong"),
        )
        var e = assertThrowsIo {
            client.openGetRange("a.txt", 0, null, null, "W/\"e1\"")
        }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()

        // Non-blank expected with missing response ETag is rejected.
        server.enqueue(MockResponse().setResponseCode(200).setBody("missing"))
        e = assertThrowsIo { client.openGetRange("a.txt", 0, null, null, "W/\"e1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()

        // Strong expected does not match a weak response (strong comparison).
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "W/\"e1\"").setBody("weak"),
        )
        e = assertThrowsIo { client.openGetRange("a.txt", 0, null, null, "\"e1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()

        // Strong expected matches strong response exactly.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody("exact"),
        )
        val strongMatch = client.openGetRange("a.txt", 0, null, null, "\"e1\"")
            as RangeGetResult.Full
        assertEquals("exact", strongMatch.body.use { it.string() })
        server.takeRequest()

        // expectedEtag == null keeps existing behavior (no ETag requirement).
        server.enqueue(MockResponse().setResponseCode(200).setBody("legacy"))
        val legacy = client.openGetRange("a.txt", 0, null, null) as RangeGetResult.Full
        assertEquals("legacy", legacy.body.use { it.string() })
        server.takeRequest()

        // 200 with If-Match + expectedEtag both pass.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"m1\"").setBody("checked"),
        )
        val both = client.openGetRange("a.txt", 0, "\"m1\"", null, "W/\"m1\"")
            as RangeGetResult.Full
        assertEquals("checked", both.body.use { it.string() })
        assertEquals("\"m1\"", server.takeRequest().getHeader("If-Match"))

        // If-Match passes but expectedEtag fails -> rejected.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "\"m1\"").setBody("other"),
        )
        e = assertThrowsIo {
            client.openGetRange("a.txt", 0, "\"m1\"", null, "W/\"m2\"")
        }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()
    }

    @Test
    fun rangeGet206ExpectedWeakEtagUsesWeakComparison() {
        expectRequests(7)
        // 206 with no strong validator still validates expectedEtag.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "W/\"e1\"")
                .setBody("abc"),
        )
        val weakMatch = client.openGetRange("a.bin", 5, null, null, "W/\"e1\"")
            as RangeGetResult.Partial
        assertEquals("abc", weakMatch.body.use { it.string() })
        val req1 = server.takeRequest()
        assertEquals("bytes=5-", req1.getHeader("Range"))
        assertNull(req1.getHeader("If-Range"))
        assertNull(req1.getHeader("If-Match"))

        // Weak expected matches strong response opaque tag.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "\"e1\"")
                .setBody("def"),
        )
        val strongResponse = client.openGetRange("a.bin", 5, null, null, "W/\"e1\"")
            as RangeGetResult.Partial
        assertEquals("def", strongResponse.body.use { it.string() })
        server.takeRequest()

        // Weak expected mismatch rejected.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "W/\"e2\"")
                .setBody("bad"),
        )
        var e = assertThrowsIo {
            client.openGetRange("a.bin", 5, null, null, "W/\"e1\"")
        }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()

        // Missing ETag rejected even with no strong validator.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setBody("missing"),
        )
        e = assertThrowsIo { client.openGetRange("a.bin", 5, null, null, "W/\"e1\"") }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()

        // 206 with If-Range + expectedEtag both pass.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "\"r1\"")
                .setBody("ghi"),
        )
        val rangeChecked = client.openGetRange("a.bin", 5, null, "\"r1\"", "W/\"r1\"")
            as RangeGetResult.Partial
        assertEquals("ghi", rangeChecked.body.use { it.string() })
        assertEquals("\"r1\"", server.takeRequest().getHeader("If-Range"))

        // 206 with If-Match + expectedEtag both pass.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "\"m1\"")
                .setBody("jkl"),
        )
        val matchChecked = client.openGetRange("a.bin", 5, "\"m1\"", null, "W/\"m1\"")
            as RangeGetResult.Partial
        assertEquals("jkl", matchChecked.body.use { it.string() })
        assertEquals("\"m1\"", server.takeRequest().getHeader("If-Match"))

        // Strong validator passes but expectedEtag fails -> rejected.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-7/10")
                .setHeader("ETag", "\"r1\"")
                .setBody("mno"),
        )
        e = assertThrowsIo {
            client.openGetRange("a.bin", 5, null, "\"r1\"", "W/\"r2\"")
        }
        assertTrue(e is InvalidResponseException)
        assertTrue(e.message!!.contains("expected ETag"))
        server.takeRequest()
    }

    @Test
    fun rangeGetRejectsMalformedNonBlankExpectedEtagOn200And206() {
        val malformed = listOf("\"e1", "e1", "W/\"\"", "W/e1", "w/\"e1\"", "*")
        expectRequests(malformed.size + 1)
        for (bad in malformed) {
            server.enqueue(
                MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody("x"),
            )
            val e = assertThrowsIo { client.openGetRange("a.txt", 0, null, null, bad) }
            assertTrue("bad=$bad: ${e.message}", e is InvalidResponseException)
            assertTrue("bad=$bad: ${e.message}", e.message!!.contains("invalid expected ETag"))
            server.takeRequest()
        }
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-1/2")
                .setHeader("ETag", "\"e1\"")
                .setBody("ab"),
        )
        val e206 = assertThrowsIo { client.openGetRange("a.bin", 0, null, null, "not-a-tag") }
        assertTrue(e206 is InvalidResponseException)
        assertTrue(e206.message!!.contains("invalid expected ETag"))
        server.takeRequest()
    }

    // ---- XFER-04 bandwidth limits -------------------------------------------

    private class FakeBandwidthTime {
        var nowNanos = 0L
        val sleeps = mutableListOf<Long>()
        val clock: () -> Long = { nowNanos }
        val sleep: (Long) -> Unit = { nanos ->
            sleeps += nanos
            nowNanos += nanos
        }
    }

    @Test
    fun uploadIsThrottledAndProgressStillReportsAllBytes() {
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        val progress = mutableListOf<Long>()
        limited.putWithProgress(
            "upload.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        ) { progress += it }
        // 64 KiB at 32 KiB/s with 32 KiB burst = 1 second.
        assertEquals(1_000_000_000L, time.nowNanos)
        assertTrue(time.sleeps.isNotEmpty())
        assertTrue(time.sleeps.all { it <= 50_000_000L })
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertArrayEquals(payload, request.body.readByteArray())
    }

    @Test
    fun downloadBodyIsThrottledAndProgressBytesMatchResponse() {
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            downloadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        val payload = ByteArray(64 * 1024) { (it % 241).toByte() }
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)),
        )
        val progress = mutableListOf<Long>()
        val result = limited.openGetRangeWithProgress(
            "download.bin", 0L, null, null, null,
        ) { progress += it }
        assertTrue(result is RangeGetResult.Full)
        val read = (result as RangeGetResult.Full).body.byteStream().use { it.readBytes() }
        assertArrayEquals(payload, read)
        assertEquals(1_000_000_000L, time.nowNanos)
        assertTrue(time.sleeps.all { it <= 50_000_000L })
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertEquals("GET", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun sharedClientLimiterAggregatesBytesAcrossMultipleUploads() {
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        val payload = ByteArray(32 * 1024) { 3 }
        val body = { payload.toRequestBody("application/octet-stream".toMediaType()) }
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        limited.put("one.bin", body())
        assertTrue(time.sleeps.isEmpty())
        limited.put("two.bin", body())
        // Second 32 KiB shares the first transfer's consumed burst bucket.
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals("PUT", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
        assertEquals("PUT", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun putReplaceWithProgressIsThrottled() {
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        server.enqueue(MockResponse().setResponseCode(204))
        val payload = ByteArray(64 * 1024) { 5 }
        val progress = mutableListOf<Long>()
        assertTrue(
            limited.putReplaceWithProgress(
                "replace.bin",
                payload.toRequestBody("application/octet-stream".toMediaType()),
                "\"etag-1\"",
            ) { progress += it },
        )
        assertEquals(1_000_000_000L, time.nowNanos)
        assertEquals(payload.size.toLong(), progress.last())
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("\"etag-1\"", request.getHeader("If-Match"))
        assertArrayEquals(payload, request.body.readByteArray())
    }

    @Test
    fun controlRequestsAreNeverThrottledOrDownloadLimited() {
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 1024L,
            downloadLimitBytesPerSec = 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        expectRequests(10)
        server.enqueue(selfOnly("/dav/photos/"))
        limited.list("photos")
        server.enqueue(MockResponse().setResponseCode(201))
        limited.ensureCollection("photos")
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "123"))
        assertEquals(HeadResult.Size(123L), limited.head("photos/a.bin"))
        server.enqueue(MockResponse().setResponseCode(204))
        limited.delete("photos/a.bin")
        // stat (PROPFIND Depth 0)
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/photos/a.bin",
                    "<d:resourcetype/><d:getcontentlength>123</d:getcontentlength>" +
                        "<d:getetag>\"e1\"</d:getetag>",
                ),
            ),
        )
        val stat = limited.stat("photos/a.bin")
        assertNotNull(stat)
        assertEquals(123L, stat!!.size)
        assertEquals("\"e1\"", stat.etag)
        // fetchQuota (PROPFIND)
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/",
                    "<d:resourcetype><d:collection/></d:resourcetype>" +
                        "<d:quota-available-bytes>1000</d:quota-available-bytes>" +
                        "<d:quota-used-bytes>10</d:quota-used-bytes>",
                ),
            ),
        )
        val quota = limited.fetchQuota()
        assertTrue(quota.supported)
        assertEquals(1000L, quota.availableBytes)
        // probeCapabilities (OPTIONS + Depth-0 PROPFIND)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("DAV", "1, 2")
                .setHeader("Allow", "OPTIONS, PROPFIND, GET, PUT"),
        )
        server.enqueue(
            multistatus(
                statEntry(
                    "/dav/",
                    "<d:resourcetype><d:collection/></d:resourcetype>",
                ),
            ),
        )
        val caps = limited.probeCapabilities()
        assertTrue(caps.propfindRootOk)
        assertTrue(2 in caps.davClasses)
        // MOVE and COPY are control requests too.
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(limited.moveRemote("photos/a.bin", "photos/b.bin"))
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(limited.copyRemote("photos/b.bin", "photos/c.bin"))
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
        val methods = List(10) {
            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method
        }
        assertEquals(
            listOf(
                "PROPFIND", "MKCOL", "HEAD", "DELETE", "PROPFIND", "PROPFIND",
                "OPTIONS", "PROPFIND", "MOVE", "COPY",
            ),
            methods,
        )
    }

    @Test
    fun unlimitedClientAddsNoBandwidthSleepsForUploadsAndDownloads() {
        val time = FakeBandwidthTime()
        val unlimited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setResponseCode(201))
        unlimited.put("big.bin", payload.toRequestBody("application/octet-stream".toMediaType()))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
        val read = unlimited.openGet("big.bin").use { it.bytes() }
        assertArrayEquals(payload, read)
        assertTrue(time.sleeps.isEmpty())
        assertEquals(0L, time.nowNanos)
    }

    @Test
    fun throttledDownloadExceptionPropagatesToConsumer() {
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            downloadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = { 0L },
            bandwidthSleepNanos = { throw java.io.InterruptedIOException("cancelled") },
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(ByteArray(64 * 1024))),
        )
        val body = limited.openGet("cancel.bin")
        val error = assertThrows(IOException::class.java) {
            body.use { it.byteStream().readBytes() }
        }
        assertTrue(error is java.io.InterruptedIOException)
        assertEquals("GET", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun injectedCancelledPredicateAbortsThrottledDownloadPromptly() {
        expectRequests(1)
        var now = 0L
        val sleeps = mutableListOf<Long>()
        var cancelled = false
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            downloadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = { now },
            bandwidthSleepNanos = { nanos ->
                sleeps += nanos
                now += nanos
                cancelled = true
            },
            bandwidthCancelled = { cancelled },
        )
        val payload = ByteArray(64 * 1024) { (it % 241).toByte() }
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
        val body = limited.openGet("cancel-predicate.bin")
        val error = assertThrows(IOException::class.java) {
            body.use { it.byteStream().readBytes() }
        }
        assertTrue(error is java.io.InterruptedIOException)
        assertEquals(1, sleeps.size)
        assertEquals(50_000_000L, now)
        assertEquals("GET", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun injectedCancelledPredicateOnUploadReleasesPacingAndCompletesWholeBody() {
        expectRequests(1)
        var now = 0L
        val sleeps = mutableListOf<Long>()
        var cancelled = false
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = { now },
            bandwidthSleepNanos = { nanos ->
                sleeps += nanos
                now += nanos
                cancelled = true
            },
            bandwidthCancelled = { cancelled },
        )
        server.enqueue(MockResponse().setResponseCode(201))
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        limited.put("safe-cancel.bin", payload.toRequestBody("application/octet-stream".toMediaType()))
        // Upload cancellation releases throttling instead of aborting the PUT
        // mid-body, so the remote object is complete (no partial overwrite).
        assertEquals(1, sleeps.size)
        assertEquals(50_000_000L, now)
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertArrayEquals(payload, request.body.readByteArray())
    }

    @Test
    fun downloadReleasePredicateStopsPacingAndCompletesBody() {
        expectRequests(1)
        var now = 0L
        val sleeps = mutableListOf<Long>()
        var released = false
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            downloadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = { now },
            bandwidthSleepNanos = { nanos ->
                sleeps += nanos
                now += nanos
                released = true
            },
            bandwidthReleased = { released },
        )
        val payload = ByteArray(64 * 1024) { (it % 239).toByte() }
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
        val read = limited.openGet("released.bin").use { it.byteStream().readBytes() }
        assertArrayEquals(payload, read)
        assertEquals(1, sleeps.size)
        assertEquals(50_000_000L, now)
        assertEquals("GET", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun getRange206BodyIsThrottledAndSharesDownloadLimiter() {
        expectRequests(2)
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            downloadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        val partialPayload = ByteArray(64 * 1024) { (it % 241).toByte() }
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-65535/131072")
                .setBody(okio.Buffer().write(partialPayload)),
        )
        val result = limited.openGetRange("resume.bin", 0L, null, null, null)
        assertTrue(result is RangeGetResult.Partial)
        val partial = result as RangeGetResult.Partial
        assertEquals(0L, partial.start)
        assertEquals(65535L, partial.endInclusive)
        assertEquals(131072L, partial.total)
        val readPartial = partial.body.use { it.byteStream().readBytes() }
        assertArrayEquals(partialPayload, readPartial)
        // 64 KiB at 32 KiB/s with 32 KiB burst = 1 s.
        assertEquals(1_000_000_000L, time.nowNanos)
        assertTrue(time.sleeps.all { it in 1L..50_000_000L })

        val tailPayload = ByteArray(32 * 1024) { 9 }
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tailPayload)))
        val readTail = limited.openGet("resume.bin").use { it.byteStream().readBytes() }
        assertArrayEquals(tailPayload, readTail)
        // Shared limiter continues from the 206 debt: +32 KiB = +1 s total.
        assertEquals(2_000_000_000L, time.nowNanos)
        val requests = List(2) {
            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        }
        assertEquals(listOf("GET", "GET"), requests.map { it.method })
    }

    @Test
    fun throttledPutPreservesProgressAndResponseChecksumComposition() {
        expectRequests(1)
        val time = FakeBandwidthTime()
        val limited = WebDavClient(
            server.url("/dav/").toString(), "alice", "s3cret",
            uploadLimitBytesPerSec = 32L * 1024L,
            bandwidthClockNanos = time.clock,
            bandwidthSleepNanos = time.sleep,
        )
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
        val digestHex = digest.joinToString("") { "%02x".format(it) }
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setHeader("Digest", "sha-256=" + Base64.getEncoder().encodeToString(digest)),
        )
        val progress = mutableListOf<Long>()
        val checksum = limited.putWithProgressAndChecksum(
            "composed.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        ) { progress += it }
        assertNotNull(checksum)
        assertEquals(digestHex, checksum!!.hexDigest)
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(1_000_000_000L, time.nowNanos)
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertArrayEquals(payload, request.body.readByteArray())
    }
}
