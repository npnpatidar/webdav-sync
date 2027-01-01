package com.webdavsync

import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.RemoteApi
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionClient
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionFallbackReason
import com.webdavsync.sync.SyncCollectionHttpErrorKind
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncCollectionResponse
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavPaths
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.Source
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * DAV-02 S4 transport tests: real [WebDavClient] / [RemoteApi]
 * `REPORT sync-collection` over MockWebServer (RFC 6578 §3.2-3.13).
 *
 * Covers exact wire requests (method/path/headers/body/auth), base-path and
 * Unicode encoding, origin/out-of-root rejection, 207 parsing outcomes
 * (changed/removed/truncated/child-403/malformed/DTD/oversize/limits),
 * top-level fallback vs hard HTTP error classification, retry/backoff counts,
 * cancellation and the fail-closed [RemoteApi] default.
 */
class SyncCollectionClientTest {

    private lateinit var server: MockWebServer

    private val token1 = "http://example.com/ns/sync/1"
    private val token2 = "http://example.com/ns/sync/2"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    private fun client(
        basePath: String = "/dav/",
        auth: WebDavAuth = WebDavAuth.BASIC,
        retries: Int = 0,
        expectContinue: Boolean = false,
        globalBackoffMaxSeconds: Long = 60L,
        backoffClockMs: (() -> Long)? = null,
        backoffWallClockMs: (() -> Long)? = null,
        backoffSleepMs: ((Long) -> Unit)? = null,
        bandwidthCancelled: (() -> Boolean)? = null,
    ): WebDavClient = WebDavClient(
        baseUrl = server.url(basePath).toString(),
        username = "alice",
        password = "s3cret",
        auth = auth,
        retries = retries,
        expectContinue = expectContinue,
        globalBackoffMaxSeconds = globalBackoffMaxSeconds,
        backoffClockMs = backoffClockMs ?: { System.nanoTime() / 1_000_000L },
        backoffWallClockMs = backoffWallClockMs ?: { System.currentTimeMillis() },
        backoffSleepMs = backoffSleepMs ?: { ms -> if (ms > 0L) Thread.sleep(ms) },
        bandwidthCancelled = bandwidthCancelled ?: { false },
    )

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(2, TimeUnit.SECONDS) ?: error("timed out waiting for REPORT request")

    private fun xml(body: String, code: Int = 207) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
        .setBody(body)

    private fun multistatus(body: String = "", token: String? = token1): String =
        """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">$body""" +
            (token?.let { "<D:sync-token>$it</D:sync-token>" } ?: "") +
            "</D:multistatus>"

    private fun changedResponse(
        href: String,
        size: Long? = 10L,
        etag: String = "&quot;e1&quot;",
        collection: Boolean = false,
        extraProps: String = "",
    ): String {
        val resourceType = if (collection) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>"
        val length = if (size != null) "<D:getcontentlength>$size</D:getcontentlength>" else ""
        return """<D:response><D:href>$href</D:href><D:propstat><D:prop>""" +
            resourceType + length +
            "<D:getlastmodified>Wed, 01 Jan 2025 10:00:00 GMT</D:getlastmodified>" +
            "<D:getetag>$etag</D:getetag>$extraProps" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun removedResponse(href: String): String =
        """<D:response><D:href>$href</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""

    private fun statusResponse(href: String, status: String, error: String = ""): String =
        """<D:response><D:href>$href</D:href><D:status>HTTP/1.1 $status</D:status>""" +
            (if (error.isEmpty()) "" else "<D:error>$error</D:error>") +
            "</D:response>"

    private fun multistatusResponse(result: SyncCollectionReportResult): SyncCollectionResponse {
        assertTrue("expected Multistatus, got $result", result is SyncCollectionReportResult.Multistatus)
        return (result as SyncCollectionReportResult.Multistatus).response
    }

    private fun fallback(result: SyncCollectionReportResult): SyncCollectionReportResult.Fallback {
        assertTrue("expected Fallback, got $result", result is SyncCollectionReportResult.Fallback)
        return result as SyncCollectionReportResult.Fallback
    }

    private fun assertFailedClosed(result: SyncCollectionResponse, code: SyncCollectionErrorCode) {
        assertFalse(result.ok)
        assertTrue(result.requiresFallback)
        assertNotNull(result.error)
        assertEquals(code, result.error?.code)
        assertNull(result.error?.href)
        assertNull(result.syncToken)
        assertNull(result.nextSyncToken)
        assertFalse(result.syncTokenPresent)
        assertTrue(result.changed.isEmpty())
        assertTrue(result.removed.isEmpty())
        assertFalse(result.truncated)
    }

    // ------------------------------------------------------------------
    // Exact request shape, headers, body and auth
    // ------------------------------------------------------------------

    @Test
    fun reportInitialRequestIsExactWithDepthContentTypeAndBody() {
        server.enqueue(xml(multistatus("", token = token1)))
        // expectContinue is enabled to prove REPORT never sends Expect.
        val c = client(expectContinue = true)

        val result = c.reportSyncCollection(
            remoteRelativePath = "root",
            syncToken = null,
            syncLevel = SyncLevel.ONE,
            initialSync = true,
        )
        val response = multistatusResponse(result)
        assertTrue(response.ok)
        assertTrue(response.complete)
        assertFalse(response.requiresFallback)
        assertFalse(response.truncated)
        assertTrue(response.syncTokenPresent)
        assertEquals(token1, response.syncToken)
        assertEquals(token1, response.nextSyncToken)
        assertTrue(response.changed.isEmpty())
        assertTrue(response.removed.isEmpty())

        val req = takeRequest()
        assertEquals("REPORT", req.method)
        assertEquals("/dav/root/", req.path)
        assertEquals("0", req.getHeader("Depth"))
        assertEquals(SyncCollection.CONTENT_TYPE, req.getHeader("Content-Type"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertEquals(Credentials.basic("alice", "s3cret", Charsets.UTF_8), req.getHeader("Authorization"))
        assertNull(req.getHeader("Want-Digest"))
        assertNull(req.getHeader("Expect"))
        assertNull(req.getHeader("If"))
        assertNull(req.getHeader("If-Match"))
        assertNull(req.getHeader("If-Unmodified-Since"))
        assertNull(req.getHeader("Accept"))
        val expectedBody = SyncCollection.buildReportBody(null, SyncLevel.ONE)
        assertEquals(expectedBody, req.body.readUtf8())
        assertEquals(expectedBody.toByteArray(Charsets.UTF_8).size.toString(), req.getHeader("Content-Length"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reportIncrementalRecursiveAndLimitBodiesMatchBuilderExactly() {
        val c = client()

        // Recursive=false -> sync-level: 1; explicit limit is included.
        server.enqueue(
            xml(
                multistatus(
                    changedResponse(
                        "/dav/root/a%20b.txt",
                        size = 777L,
                        etag = "&quot;strong&quot;",
                        extraProps = "<D:checksum>sha-256=${"ab".repeat(32)}</D:checksum>",
                    ) + removedResponse("/dav/root/old.txt"),
                    token = token2,
                ),
            ),
        )
        val incremental = multistatusResponse(
            c.reportSyncCollection("root", token1, recursive = false, limit = 25),
        )
        assertTrue(incremental.ok)
        assertTrue(incremental.complete)
        assertFalse(incremental.truncated)
        assertEquals(token2, incremental.nextSyncToken)
        assertEquals(1, incremental.changed.size)
        val entry = incremental.changed.single()
        assertEquals("a b.txt", entry.relativePath)
        assertEquals("/dav/root/a b.txt", entry.href)
        assertEquals(777L, entry.size)
        assertEquals("\"strong\"", entry.etag)
        assertNotNull(entry.checksum)
        assertEquals(1, incremental.removed.size)
        assertEquals("old.txt", incremental.removed.single().relativePath)
        assertEquals("/dav/root/old.txt", incremental.removed.single().href)
        val req1 = takeRequest()
        assertEquals("REPORT", req1.method)
        assertEquals("/dav/root/", req1.path)
        assertEquals(
            SyncCollection.buildReportBody(token1, SyncLevel.ONE, 25),
            req1.body.readUtf8(),
        )
        assertEquals(1, server.requestCount)

        // Recursive=true -> sync-level: infinite; no limit element by default.
        server.enqueue(xml(multistatus("", token = token2)))
        val infinite = multistatusResponse(
            c.reportSyncCollection("root", token1, recursive = true),
        )
        assertTrue(infinite.complete)
        val req2 = takeRequest()
        assertEquals("REPORT", req2.method)
        assertEquals(
            SyncCollection.buildReportBody(token1, SyncLevel.INFINITE),
            req2.body.readUtf8(),
        )
        assertEquals(2, server.requestCount)

        // Empty token string still emits the empty <D:sync-token/> initial form.
        server.enqueue(xml(multistatus("", token = token1)))
        val initial = multistatusResponse(
            c.reportSyncCollection("root", "", SyncLevel.INFINITE, initialSync = true),
        )
        assertTrue(initial.complete)
        val req3 = takeRequest()
        assertEquals(
            SyncCollection.buildReportBody("", SyncLevel.INFINITE),
            req3.body.readUtf8(),
        )
        assertEquals(3, server.requestCount)
    }

    @Test
    fun reportEncodesBasePathUnicodePercentSlashAndRootCollection() {
        val origin = server.url("/").toString().trimEnd('/')
        val encodedBase = WebDavPaths.joinUrl(origin, "dav/My Files/100% Café")
        val baseClient = WebDavClient("$encodedBase/", "alice", "s3cret")

        server.enqueue(
            xml(
                multistatus(
                    changedResponse(
                        "/dav/My%20Files/100%25%20Caf%C3%A9/r%C3%AFses/" +
                            "a%20b%2B%2520/f%C3%A9.txt",
                    ),
                    token = token1,
                ),
            ),
        )
        val result = multistatusResponse(
            baseClient.reportSyncCollection("rïses/a b+%20", null, SyncLevel.ONE, initialSync = true),
        )
        assertTrue(result.ok)
        assertEquals("fé.txt", result.changed.single().relativePath)
        assertEquals(
            "/dav/My Files/100% Café/rïses/a b+%20/fé.txt",
            result.changed.single().href,
        )
        val req = takeRequest()
        assertEquals("REPORT", req.method)
        assertEquals(
            "/dav/My%20Files/100%25%20Caf%C3%A9/r%C3%AFses/a%20b%2B%2520/",
            req.path,
        )
        assertEquals(SyncCollection.CONTENT_TYPE, req.getHeader("Content-Type"))

        // Duplicate/leading/trailing slashes normalize like other client methods.
        server.enqueue(xml(multistatus("", token = token1)))
        assertTrue(
            multistatusResponse(
                baseClient.reportSyncCollection("//dir///sub/", null, SyncLevel.ONE, initialSync = true),
            ).ok,
        )
        assertEquals(
            "/dav/My%20Files/100%25%20Caf%C3%A9/dir/sub/",
            takeRequest().path,
        )

        // Root Base URL "/" with empty relative path -> request path "/".
        val rootClient = WebDavClient(server.url("/").toString(), "alice", "s3cret")
        server.enqueue(
            xml(multistatus(changedResponse("/a.txt"), token = token1)),
        )
        val rootResult = multistatusResponse(
            rootClient.reportSyncCollection("", null, SyncLevel.ONE, initialSync = true),
        )
        assertTrue(rootResult.ok)
        assertEquals("a.txt", rootResult.changed.single().relativePath)
        val rootReq = takeRequest()
        assertEquals("REPORT", rootReq.method)
        assertEquals("/", rootReq.path)

        // "/" is the same root collection.
        server.enqueue(xml(multistatus("", token = token1)))
        assertTrue(
            multistatusResponse(
                rootClient.reportSyncCollection("/", null, SyncLevel.ONE, initialSync = true),
            ).ok,
        )
        assertEquals("/", takeRequest().path)
    }

    @Test
    fun reportSameOriginAbsoluteHrefsAcceptedWhileCrossOriginAndOutOfRootRejected() {
        val origin = server.url("/").toString().trimEnd('/')
        val c = client()

        server.enqueue(
            xml(
                multistatus(
                    changedResponse("$origin/dav/root/abs.txt"),
                    token = token1,
                ),
            ),
        )
        val ok = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertTrue(ok.ok)
        assertEquals("abs.txt", ok.changed.single().relativePath)
        assertEquals("/dav/root/abs.txt", ok.changed.single().href)
        takeRequest()

        server.enqueue(
            xml(
                multistatus(
                    changedResponse("http://attacker.example/dav/root/evil.txt"),
                    token = token1,
                ),
            ),
        )
        val crossOrigin = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(crossOrigin, SyncCollectionErrorCode.OUT_OF_ROOT_HREF)
        assertFalse(crossOrigin.error!!.message.contains("evil.txt"))
        takeRequest()

        server.enqueue(
            xml(
                multistatus(
                    changedResponse("/dav/other/escape.txt"),
                    token = token1,
                ),
            ),
        )
        val outOfRoot = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(outOfRoot, SyncCollectionErrorCode.OUT_OF_ROOT_HREF)
        assertFalse(outOfRoot.error!!.message.contains("escape.txt"))
        takeRequest()

        // Explicit origin override validates RFC-style absolute hrefs from a
        // canonical host while the Base URL remains the MockWebServer.
        server.enqueue(
            xml(
                multistatus(
                    changedResponse("http://dav.example.com/dav/root/rfc.txt"),
                    token = token1,
                ),
            ),
        )
        val overridden = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                origin = "http://dav.example.com",
            ),
        )
        assertTrue(overridden.ok)
        assertEquals("rfc.txt", overridden.changed.single().relativePath)
        takeRequest()

        // Traversal/traversal-encoded hrefs also fail closed at the parser.
        server.enqueue(
            xml(
                multistatus(
                    changedResponse("/dav/root/../secret.txt"),
                    token = token1,
                ),
            ),
        )
        val traversal = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(traversal, SyncCollectionErrorCode.INVALID_HREF)
        takeRequest()
        assertEquals(5, server.requestCount)
    }

    @Test
    fun reportRejectsUnsafePathsAndInvalidTokensBeforeAnyRequest() {
        val c = client()
        val secretToken = "secret token that must not leak"
        for (badPath in listOf(
            "../escape",
            "a/../b",
            "a/./b",
            "./",
            "..",
            "a\\b",
            "a\u0000b",
            "a\nb",
            "a\rb",
            "x".repeat(SyncCollection.MAX_HREF_CHARS + 1),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                c.reportSyncCollection(badPath, null, SyncLevel.ONE, initialSync = true)
            }
            assertFalse(error.message.orEmpty().contains("escape"))
            assertFalse(error.message.orEmpty().contains(secretToken))
            assertTrue(error.message.orEmpty().contains("REPORT sync-collection"))
        }
        for (badToken in listOf(
            "not a uri",
            "relative/token",
            "http://example.com/token#fragment",
            "<" + secretToken + ">",
            secretToken,
            "x".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS + 1),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                c.reportSyncCollection("root", badToken, SyncLevel.ONE)
            }
            assertFalse(error.message.orEmpty().contains(secretToken))
            assertFalse(error.message.orEmpty().contains(badToken))
            assertTrue(error.message.orEmpty().contains("REPORT sync-collection"))
        }
        val badLimit = assertThrows(IllegalArgumentException::class.java) {
            c.reportSyncCollection("root", null, SyncLevel.ONE, limit = 0)
        }
        assertTrue(badLimit.message.orEmpty().contains("REPORT sync-collection"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun reportDigestAuthReplaysExactBodyAndCountsRetry() {
        val c = client(auth = WebDavAuth.DIGEST)
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader(
                    "WWW-Authenticate",
                    "Digest realm=\"dav\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5",
                ),
        )
        server.enqueue(xml(multistatus("", token = token1)))

        val result = multistatusResponse(
            c.reportSyncCollection("root", token1, SyncLevel.INFINITE),
        )
        assertTrue(result.ok)
        assertEquals(token1, result.nextSyncToken)
        val expectedBody = SyncCollection.buildReportBody(token1, SyncLevel.INFINITE)
        val first = takeRequest()
        assertNull(first.getHeader("Authorization"))
        assertEquals("REPORT", first.method)
        assertEquals("/dav/root/", first.path)
        assertEquals(expectedBody, first.body.readUtf8())
        val second = takeRequest()
        val auth = second.getHeader("Authorization")
        assertNotNull(auth)
        assertTrue(auth!!.startsWith("Digest "))
        assertTrue(auth.contains("uri=\"/dav/root/\""))
        assertEquals("REPORT", second.method)
        assertEquals(expectedBody, second.body.readUtf8())
        assertEquals(1L, c.requestRetryCount())
        assertEquals(2, server.requestCount)
    }

    // ------------------------------------------------------------------
    // 207 parser outcomes through the real transport
    // ------------------------------------------------------------------

    @Test
    fun reportTruncationPagingUsesPartialTokenAndRemovedEntriesAreReportOnly() {
        val c = client()
        val partial = "http://example.com/ns/sync/partial"
        val truncation = multistatus(
            changedResponse("/dav/root/test.doc") +
                statusResponse(
                    "/dav/root/",
                    "507 Insufficient Storage",
                    "<D:number-of-matches-within-limits/>",
                ),
            token = partial,
        )
        server.enqueue(xml(truncation))
        val page1 = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertTrue(page1.ok)
        assertTrue(page1.truncated)
        assertFalse(page1.complete)
        assertEquals(partial, page1.nextSyncToken)
        assertEquals("test.doc", page1.changed.single().relativePath)
        assertEquals(
            SyncCollection.buildReportBody(null, SyncLevel.ONE),
            takeRequest().body.readUtf8(),
        )

        server.enqueue(
            xml(
                multistatus(
                    changedResponse("/dav/root/vcard.vcf") + removedResponse("/dav/root/old.txt"),
                    token = token2,
                ),
            ),
        )
        val page2 = multistatusResponse(
            c.reportSyncCollection("root", partial, SyncLevel.ONE, limit = 10),
        )
        assertTrue(page2.ok)
        assertTrue(page2.complete)
        assertFalse(page2.truncated)
        assertEquals(token2, page2.nextSyncToken)
        assertEquals(listOf("vcard.vcf"), page2.changed.map { it.relativePath })
        assertEquals(listOf("old.txt"), page2.removed.map { it.relativePath })
        val req2 = takeRequest()
        assertEquals("REPORT", req2.method)
        assertEquals(
            SyncCollection.buildReportBody(partial, SyncLevel.ONE, 10),
            req2.body.readUtf8(),
        )
        // Removed entries are report-only: no DELETE/other request is sent.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reportChild403TraversalRequiresFallbackWithoutPartialDeltaOrToken() {
        val c = client()
        val body = multistatus(
            changedResponse("/dav/root/collection1/", collection = true) +
                changedResponse("/dav/root/collection1/test.doc") +
                statusResponse(
                    "/dav/root/shared/",
                    "403 Forbidden",
                    "<D:sync-traversal-supported/>",
                ),
            token = token2,
        )
        server.enqueue(xml(body))
        val result = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.INFINITE, initialSync = true),
        )
        assertFalse(result.ok)
        assertTrue(result.requiresFallback)
        assertNull(result.error)
        assertEquals(1, result.unsupportedTraversal.size)
        val failure = result.unsupportedTraversal.single()
        assertEquals("shared", failure.relativePath)
        assertEquals("/dav/root/shared/", failure.href)
        assertEquals(403, failure.status)
        assertEquals(setOf("sync-traversal-supported"), failure.errorElements)
        assertTrue(result.changed.isEmpty())
        assertTrue(result.removed.isEmpty())
        assertFalse(result.syncTokenPresent)
        assertNull(result.syncToken)
        assertNull(result.nextSyncToken)
        assertFalse(result.truncated)
        assertEquals("REPORT", takeRequest().method)
        assertEquals(1, server.requestCount)

        // supported-report is the other RFC 6578 §3.3 traversal marker.
        server.enqueue(
            xml(
                multistatus(
                    statusResponse(
                        "/dav/root/child/",
                        "403 Forbidden",
                        "<D:supported-report/>",
                    ),
                    token = token2,
                ),
            ),
        )
        val supportedReport = multistatusResponse(
            c.reportSyncCollection("root", token1, SyncLevel.INFINITE),
        )
        assertFalse(supportedReport.ok)
        assertTrue(supportedReport.requiresFallback)
        assertNull(supportedReport.error)
        assertTrue(supportedReport.changed.isEmpty())
        assertTrue(supportedReport.removed.isEmpty())
        assertFalse(supportedReport.syncTokenPresent)
        assertNull(supportedReport.syncToken)
        assertNull(supportedReport.nextSyncToken)
        assertFalse(supportedReport.truncated)
        assertEquals(
            setOf("supported-report"),
            supportedReport.unsupportedTraversal.single().errorElements,
        )
        takeRequest()
    }

    @Test
    fun reportInitialSyncFlagRejectsRemovedMembersOnlyForInitialReports() {
        val c = client()
        val withRemoved = multistatus(
            removedResponse("/dav/root/old.txt"),
            token = token2,
        )
        server.enqueue(xml(withRemoved))
        val initial = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(initial, SyncCollectionErrorCode.INITIAL_SYNC_REMOVED_ENTRY)
        takeRequest()

        server.enqueue(xml(withRemoved))
        val incremental = multistatusResponse(
            c.reportSyncCollection("root", token1, SyncLevel.ONE, initialSync = false),
        )
        assertTrue(incremental.ok)
        assertEquals(listOf("old.txt"), incremental.removed.map { it.relativePath })
        takeRequest()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reportMalformedHostileAndOversize207ResponsesFailClosed() {
        val c = client()

        val changed = changedResponse("/dav/root/a.txt")
        val cases: List<Pair<String, SyncCollectionErrorCode>> = listOf(
            "" to SyncCollectionErrorCode.EMPTY_INPUT,
            "   " to SyncCollectionErrorCode.EMPTY_INPUT,
            "<D:multistatus xmlns:D=\"DAV:\"><D:response>" to SyncCollectionErrorCode.MALFORMED_XML,
            "<html>not dav</html>" to SyncCollectionErrorCode.WRONG_ROOT,
            multistatus("", token = null) to SyncCollectionErrorCode.MISSING_SYNC_TOKEN,
            multistatus("", token = token1).replace(
                "</D:multistatus>",
                "<D:sync-token>$token2</D:sync-token></D:multistatus>",
            ) to SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN,
            multistatus(changed + changed, token = token1) to SyncCollectionErrorCode.DUPLICATE_HREF,
            multistatus(
                changedResponse("/dav/root/file.txt") +
                    changedResponse("/dav/root/file.txt/child.txt"),
                token = token1,
            ) to SyncCollectionErrorCode.CONTRADICTORY_HREF,
            multistatus(
                changedResponse("/dav/other/a.txt"),
                token = token1,
            ) to SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
            """<?xml version="1.0"?><X:multistatus xmlns:X="urn:not-dav"><X:sync-token>$token1</X:sync-token></X:multistatus>""" to
                SyncCollectionErrorCode.WRONG_ROOT,
            """<D:multistatus xmlns:D="DAV:"><X:response xmlns:X="urn:x"/><D:sync-token>$token1</D:sync-token></D:multistatus>""" to
                SyncCollectionErrorCode.WRONG_NAMESPACE,
            "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>" +
                "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/dav/root/secret.txt</D:href>" +
                "<D:status>HTTP/1.1 304 Not Modified</D:status></D:response>" +
                "<D:sync-token>$token1</D:sync-token></D:multistatus>" to
                SyncCollectionErrorCode.UNSUPPORTED_DECLARATION,
        )
        for ((body, expectedCode) in cases) {
            server.enqueue(xml(body))
            val result = multistatusResponse(
                c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
            )
            assertFailedClosed(result, expectedCode)
            val error = result.error!!
            assertFalse(error.message.contains("secret.txt"))
            assertFalse(error.message.contains(token1))
            assertFalse(error.message.contains(token2))
            assertFalse(error.message.contains("<D:"))
            takeRequest()
        }
        assertEquals(cases.size, server.requestCount)

        // Response limits propagate into transport parsing.
        val twoResponses = multistatus(
            changedResponse("/dav/root/a.txt") + changedResponse("/dav/root/b.txt"),
            token = token1,
        )
        server.enqueue(xml(twoResponses))
        val limited = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxResponses = 1),
            ),
        )
        assertFailedClosed(limited, SyncCollectionErrorCode.TOO_MANY_RESPONSES)
        takeRequest()

        // Exact maxXmlBytes boundary: exact body accepted, one byte over rejected.
        val validBody = multistatus("", token = token1)
        val exactBytes = validBody.toByteArray(Charsets.UTF_8).size
        server.enqueue(MockResponse().setResponseCode(207).setBody(validBody))
        val exact = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes),
            ),
        )
        assertTrue(exact.ok)
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(207).setBody(validBody))
        val over = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes - 1),
            ),
        )
        assertFailedClosed(over, SyncCollectionErrorCode.INPUT_TOO_LARGE)
        takeRequest()

        // Default 8 MiB transport cap fails closed without unbounded buffering.
        val prefix = """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""" +
            "<D:sync-token>$token1</D:sync-token></D:multistatus>"
        val hugeBody = prefix + " ".repeat(SyncCollection.MAX_XML_BYTES - prefix.length + 1)
        server.enqueue(MockResponse().setResponseCode(207).setBody(hugeBody))
        val huge = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(huge, SyncCollectionErrorCode.INPUT_TOO_LARGE)
        takeRequest()
    }

    // ------------------------------------------------------------------
    // Top-level error classification
    // ------------------------------------------------------------------

    @Test
    fun reportTopLevelFallbacksMatchS2Policy() {
        val c = client(retries = 3)

        // 403 + DAV:valid-sync-token -> token-expired fallback.
        server.enqueue(
            xml(
                """<?xml version="1.0" encoding="utf-8"?><D:error xmlns:D="DAV:"><D:valid-sync-token/></D:error>""",
                code = 403,
            ),
        )
        val tokenExpired = fallback(
            c.reportSyncCollection("root", token1, SyncLevel.ONE),
        )
        assertEquals(SyncCollectionFallbackReason.TOKEN_EXPIRED, tokenExpired.reason)
        assertEquals(403, tokenExpired.httpStatus)
        assertEquals(SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN, tokenExpired.errorBody?.kind)
        assertTrue(tokenExpired.errorBody?.validSyncToken == true)
        assertFalse(tokenExpired.errorBody?.malformed == true)
        assertEquals("REPORT", takeRequest().method)

        // 507 + DAV:number-of-matches-within-limits -> limit fallback.
        server.enqueue(
            xml(
                """<?xml version="1.0" encoding="utf-8"?><D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>""",
                code = 507,
            ),
        )
        val limitExceeded = fallback(
            c.reportSyncCollection("root", token1, SyncLevel.ONE, limit = 100),
        )
        assertEquals(SyncCollectionFallbackReason.LIMIT_EXCEEDED, limitExceeded.reason)
        assertEquals(507, limitExceeded.httpStatus)
        assertEquals(
            SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS,
            limitExceeded.errorBody?.kind,
        )
        assertTrue(limitExceeded.errorBody?.numberOfMatchesWithinLimits == true)
        assertEquals("REPORT", takeRequest().method)

        // 400/405/409/415/422/501 -> unsupported-protocol fallback, no retry.
        val unsupported = listOf(400, 405, 409, 415, 422, 501)
        for (code in unsupported) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("<html>unsupported body</html>"))
            val result = fallback(c.reportSyncCollection("root", token1, SyncLevel.ONE))
            assertEquals(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL, result.reason)
            assertEquals(code, result.httpStatus)
            assertTrue(result.requiresFallback)
            assertNull(result.errorBody)
            val req = takeRequest()
            assertEquals("REPORT", req.method)
            assertEquals("/dav/root/", req.path)
        }
        assertEquals(2 + unsupported.size, server.requestCount)
        assertEquals(0L, c.requestRetryCount())
    }

    @Test
    fun reportHardHttpErrorsAndRedirectsStayTypedWithoutLeakingSecrets() {
        // Generic 403 (HTML body) is a permission error, never a token fallback.
        val forbiddenClient = client(retries = 3)
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<html>Forbidden secret-body /dav/root/secret.txt $token1</html>"),
        )
        val forbidden = assertThrows(HttpStatusException::class.java) {
            forbiddenClient.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(403, forbidden.code)
        assertTrue(forbidden.message!!.contains("forbidden (403)"))
        assertFalse(forbidden.message!!.contains("secret-body"))
        assertFalse(forbidden.message!!.contains("secret.txt"))
        assertFalse(forbidden.message!!.contains(token1))
        assertFalse(forbidden.message!!.contains("root"))
        takeRequest()

        // Generic 507 (no DAV limit element) stays a storage error, not fallback.
        server.enqueue(
            MockResponse().setResponseCode(507)
                .setBody("""<D:error xmlns:D="DAV:"><D:other/></D:error>"""),
        )
        val storage = assertThrows(HttpStatusException::class.java) {
            forbiddenClient.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(507, storage.code)
        assertTrue(storage.message!!.contains("insufficient storage (507)"))
        assertFalse(storage.message!!.contains(token1))
        takeRequest()

        // 401, 404, 500, 503 are hard errors; with retries configured only the
        // retryable 503 is attempted again. Use a zero-backoff client and
        // fresh responses so statuses remain deterministic.
        val statuses = listOf(401, 404, 500)
        for (code in statuses) {
            val c = client(retries = 3, globalBackoffMaxSeconds = 0L)
            server.enqueue(MockResponse().setResponseCode(code))
            val error = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE)
            }
            assertEquals(code, error.code)
            assertFalse(error.message.orEmpty().contains(token1))
            assertFalse(error.message.orEmpty().contains("root"))
            assertEquals("REPORT", takeRequest().method)
            assertEquals(0L, c.requestRetryCount())
        }

        val limitedClient = client(
            retries = 0,
            globalBackoffMaxSeconds = 0L,
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "17"))
        val rateLimited = assertThrows(HttpStatusException::class.java) {
            limitedClient.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(429, rateLimited.code)
        assertEquals(17L, rateLimited.retryAfterSeconds)
        assertTrue(rateLimited.message!!.contains("rate limited (429)"))
        assertTrue(rateLimited.message!!.contains("17s"))
        takeRequest()

        // 200 with HTML/login body is an unexpected status error, not empty delta.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>login secret-body</html>"),
        )
        val okButHtml = assertThrows(HttpStatusException::class.java) {
            limitedClient.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(200, okButHtml.code)
        assertTrue(okButHtml.message!!.contains("HTTP 200"))
        assertFalse(okButHtml.message!!.contains("secret-body"))
        takeRequest()

        // Redirects are never followed and never resent as GET; Location is not echoed.
        for (code in listOf(301, 302, 303, 307, 308)) {
            val c = client()
            server.enqueue(
                MockResponse().setResponseCode(code)
                    .setHeader("Location", "https://evil.example/secret-location"),
            )
            val redirect = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE)
            }
            assertEquals(code, redirect.code)
            assertTrue(redirect.message!!.contains("redirects"))
            assertTrue(redirect.message!!.contains("HTTP $code"))
            assertFalse(redirect.message!!.contains("secret-location"))
            assertFalse(redirect.message!!.contains("evil.example"))
            val req = takeRequest()
            assertEquals("REPORT", req.method)
            assertEquals("/dav/root/", req.path)
        }
    }

    @Test
    fun reportRetriesTransientFailuresOnlyAndHonorsRetryAfterAndGlobalBackoff() {
        // 429 Retry-After: 0 then 207 with retries=2 (2 total attempts) -> one retry.
        val retrying = client(retries = 2, globalBackoffMaxSeconds = 0L)
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(xml(multistatus("", token = token1)))
        val retried = multistatusResponse(
            retrying.reportSyncCollection("root", token1, SyncLevel.INFINITE),
        )
        assertTrue(retried.ok)
        val infiniteBody = SyncCollection.buildReportBody(token1, SyncLevel.INFINITE)
        repeat(2) {
            val req = takeRequest()
            assertEquals("REPORT", req.method)
            assertEquals("/dav/root/", req.path)
            assertEquals("0", req.getHeader("Depth"))
            assertEquals(infiniteBody, req.body.readUtf8())
        }
        assertEquals(2, server.requestCount)
        assertEquals(1L, retrying.requestRetryCount())

        // 503 is retried for idempotent REPORT with the same body.
        val retrying503 = client(retries = 2, globalBackoffMaxSeconds = 0L)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(xml(multistatus("", token = token2)))
        val recovered503 = multistatusResponse(
            retrying503.reportSyncCollection("root", token1, SyncLevel.ONE),
        )
        assertTrue(recovered503.ok)
        assertEquals(token2, recovered503.nextSyncToken)
        val oneBody = SyncCollection.buildReportBody(token1, SyncLevel.ONE)
        repeat(2) {
            val req = takeRequest()
            assertEquals("REPORT", req.method)
            assertEquals("/dav/root/", req.path)
            assertEquals(oneBody, req.body.readUtf8())
        }
        assertEquals(1L, retrying503.requestRetryCount())
        assertEquals(4, server.requestCount)

        // Network IOException is retried for idempotent REPORT with same body.
        val networkAttempts = AtomicInteger(0)
        val flakyHttp = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                if (networkAttempts.incrementAndGet() == 1) throw IOException("simulated transient I/O")
                chain.proceed(chain.request())
            }
            .build()
        val flaky = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "alice",
            password = "s3cret",
            http = flakyHttp,
            retries = 2,
        )
        server.enqueue(xml(multistatus("", token = token2)))
        val recovered = multistatusResponse(
            flaky.reportSyncCollection("root", token1, SyncLevel.ONE),
        )
        assertTrue(recovered.ok)
        assertEquals(token2, recovered.nextSyncToken)
        assertEquals(2, networkAttempts.get())
        assertEquals(1L, flaky.requestRetryCount())
        val flakyRequest = takeRequest()
        assertEquals("REPORT", flakyRequest.method)
        assertEquals("/dav/root/", flakyRequest.path)
        assertEquals(oneBody, flakyRequest.body.readUtf8())
        assertEquals(5, server.requestCount)

        // Persistent 503 exhausts configured attempts then throws typed 503.
        val persistent = client(retries = 2, globalBackoffMaxSeconds = 0L)
        repeat(2) {
            server.enqueue(MockResponse().setResponseCode(503))
        }
        val failed = assertThrows(HttpStatusException::class.java) {
            persistent.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(503, failed.code)
        assertEquals(1L, persistent.requestRetryCount())
        repeat(2) { assertEquals("REPORT", takeRequest().method) }
        assertEquals(7, server.requestCount)

        // Global 429 cooldown applies to the next REPORT on the same client.
        var now = 1_700_000_000_000L
        val sleeps = mutableListOf<Long>()
        val cooldown = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "u",
            password = "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { now },
            backoffWallClockMs = { now },
            backoffSleepMs = { ms -> sleeps += ms; now += ms },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "2"))
        val limited = assertThrows(HttpStatusException::class.java) {
            cooldown.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertEquals(429, limited.code)
        assertEquals(2L, limited.retryAfterSeconds)
        assertTrue(sleeps.isEmpty())
        server.enqueue(xml(multistatus("", token = token1)))
        val afterCooldown = multistatusResponse(
            cooldown.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertTrue(afterCooldown.ok)
        assertEquals(2_000L, sleeps.sum())
        repeat(2) { assertEquals("REPORT", takeRequest().method) }
        assertEquals(9, server.requestCount)
    }

    @Test
    fun reportCancellationInterruptionAndFailClosedDefaultArePreserved() {
        // Injected OkHttp call cancel maps to CancellationException.
        val cancelHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.call().cancel()
                chain.proceed(chain.request())
            }
            .build()
        val cancelledClient = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "alice",
            password = "s3cret",
            http = cancelHttp,
        )
        val cancelled = assertThrows(CancellationException::class.java) {
            cancelledClient.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertNotNull(cancelled)

        // Thread interrupt before the call propagates as CancellationException.
        val interrupted = try {
            Thread.currentThread().interrupt()
            client().reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
            null
        } catch (e: Throwable) {
            e
        } finally {
            Thread.interrupted()
        }
        assertTrue("expected CancellationException, got $interrupted", interrupted is CancellationException)

        // Hard cancel predicate stops REPORT before any network request.
        var stop = false
        val predicateClient = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "alice",
            password = "s3cret",
            bandwidthCancelled = { stop },
        )
        stop = true
        val predicateCancelled = assertThrows(CancellationException::class.java) {
            predicateClient.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertNotNull(predicateCancelled)
        assertEquals(0, server.requestCount)

        // RemoteApi default (e.g. existing engine fakes) is fail-closed fallback.
        val fake: RemoteApi = FakeRemote()
        val defaultLevel = fallback(fake.reportSyncCollection("root", token1, SyncLevel.ONE))
        assertEquals(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL, defaultLevel.reason)
        assertNull(defaultLevel.httpStatus)
        assertTrue(defaultLevel.requiresFallback)
        val defaultRecursive = fallback(fake.reportSyncCollection("root", token1, true))
        assertEquals(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL, defaultRecursive.reason)
        assertNull(defaultRecursive.errorBody)
    }

    @Test
    fun pureHttpFallbackClassifierMatchesS2PolicyAndRejectsNonDaviErrors() {
        val validTokenBody = """<D:error xmlns:D="DAV:"><D:valid-sync-token/></D:error>"""
        val limitBody = """<D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>"""

        assertEquals(
            SyncCollectionFallbackReason.TOKEN_EXPIRED,
            SyncCollectionClient.classifyHttpFallback(403, validTokenBody),
        )
        assertNull(SyncCollectionClient.classifyHttpFallback(403, "<html>Forbidden</html>"))
        assertNull(SyncCollectionClient.classifyHttpFallback(403, null))
        assertNull(SyncCollectionClient.classifyHttpFallback(403, limitBody))
        assertEquals(
            SyncCollectionFallbackReason.LIMIT_EXCEEDED,
            SyncCollectionClient.classifyHttpFallback(507, limitBody),
        )
        assertNull(SyncCollectionClient.classifyHttpFallback(507, validTokenBody))
        assertNull(SyncCollectionClient.classifyHttpFallback(507, ""))
        for (code in listOf(400, 405, 409, 415, 422, 501)) {
            assertEquals(
                SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
                SyncCollectionClient.classifyHttpFallback(code, null),
            )
        }
        for (code in listOf(200, 301, 302, 307, 308, 401, 404, 429, 500, 502, 503, 504)) {
            assertNull(SyncCollectionClient.classifyHttpFallback(code, null))
        }
    }

    @Test
    fun reportResultToStringRedactsTokensHrefsPathsAndBodies() {
        val c = client()
        val secretToken = "http://example.com/ns/sync/secret-token-xyz"
        server.enqueue(
            xml(
                multistatus(
                    changedResponse("/dav/root/secret-file.txt") +
                        removedResponse("/dav/root/secret-old.txt"),
                    token = secretToken,
                ),
            ),
        )
        val okResult = c.reportSyncCollection("root", token1, SyncLevel.ONE)
        val okResponse = multistatusResponse(okResult)
        assertTrue(okResponse.ok)
        assertEquals(secretToken, okResponse.nextSyncToken)
        val okText = okResult.toString()
        assertTrue(okText.contains("httpStatus=207"))
        assertTrue(okText.contains("ok=true"))
        assertTrue(okText.contains("complete=true"))
        assertTrue(okText.contains("requiresFallback=false"))
        assertTrue(okText.contains("syncTokenPresent=true"))
        assertTrue(okText.contains("truncated=false"))
        assertTrue(okText.contains("changed=1"))
        assertTrue(okText.contains("removed=1"))
        assertFalse(okText.contains(secretToken))
        assertFalse(okText.contains("example.com"))
        assertFalse(okText.contains("secret-file.txt"))
        assertFalse(okText.contains("secret-old.txt"))
        assertFalse(okText.contains("/dav/root/"))
        takeRequest()

        server.enqueue(
            xml(
                """<D:multistatus xmlns:D="DAV:"><D:response>""" +
                    """<D:href>/dav/root/secret-bad.txt</D:href></D:response></D:multistatus>""",
            ),
        )
        val failedResult = c.reportSyncCollection(
            "root",
            null,
            SyncLevel.ONE,
            initialSync = true,
        )
        val failedResponse = multistatusResponse(failedResult)
        assertFalse(failedResponse.ok)
        val failedText = failedResult.toString()
        assertTrue(failedText.contains("requiresFallback=true"))
        assertTrue(failedText.contains("ok=false"))
        assertTrue(failedText.contains("errorCode="))
        assertFalse(failedText.contains("secret-bad.txt"))
        assertFalse(failedText.contains("/dav/root/"))
        takeRequest()

        server.enqueue(
            xml(
                """<?xml version="1.0" encoding="utf-8"?><D:error xmlns:D="DAV:">""" +
                    """<D:valid-sync-token/></D:error>""",
                code = 403,
            ),
        )
        val fallbackResult = c.reportSyncCollection("root", token1, SyncLevel.ONE)
        assertEquals(
            SyncCollectionFallbackReason.TOKEN_EXPIRED,
            fallback(fallbackResult).reason,
        )
        val fallbackText = fallbackResult.toString()
        assertTrue(fallbackText.contains("httpStatus=403"))
        assertTrue(fallbackText.contains("reason=TOKEN_EXPIRED"))
        assertTrue(fallbackText.contains("requiresFallback=true"))
        assertTrue(fallbackText.contains("validSyncToken=true"))
        assertFalse(fallbackText.contains(token1))
        assertFalse(fallbackText.contains("example.com"))
        assertFalse(fallbackText.contains("root"))
        takeRequest()
    }

    @Test
    fun reportChunked207BodiesEnforceStreamingCapAndExactBoundary() {
        val c = client()
        val validBody = multistatus("", token = token1)
        val exactBytes = validBody.toByteArray(Charsets.UTF_8).size

        server.enqueue(
            MockResponse()
                .setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setChunkedBody(validBody, 16),
        )
        val exact = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes),
            ),
        )
        assertTrue(exact.ok)
        takeRequest()

        val overBody = validBody + " "
        server.enqueue(
            MockResponse()
                .setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setChunkedBody(overBody, 16),
        )
        val over = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes),
            ),
        )
        assertFailedClosed(over, SyncCollectionErrorCode.INPUT_TOO_LARGE)
        takeRequest()

        val chunkedHuge = validBody + " ".repeat(4096)
        server.enqueue(
            MockResponse()
                .setResponseCode(207)
                .setChunkedBody(chunkedHuge, 32),
        )
        val huge = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes),
            ),
        )
        assertFailedClosed(huge, SyncCollectionErrorCode.INPUT_TOO_LARGE)
        takeRequest()
        assertEquals(3, server.requestCount)
    }

    @Test
    fun reportCancellationDuring207BodyRead() {
        // Predicate flip during the streaming 207 body read: the first chunk is
        // read, then the next read observes cancellation and propagates.
        val stopBody = AtomicBoolean(false)
        val bodyHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                val delegate = resp.body
                if (delegate == null) {
                    resp
                } else {
                    val wrapped = object : ResponseBody() {
                        override fun contentType() = delegate.contentType()
                        override fun contentLength() = delegate.contentLength()
                        override fun source(): BufferedSource {
                            val raw = delegate.source()
                            val source = object : Source {
                                override fun read(sink: Buffer, byteCount: Long): Long {
                                    val n = raw.read(sink, byteCount)
                                    if (n > 0L) stopBody.set(true)
                                    return n
                                }

                                override fun timeout(): Timeout = raw.timeout()
                                override fun close() = raw.close()
                            }
                            return source.buffer()
                        }
                    }
                    resp.newBuilder().body(wrapped).build()
                }
            }
            .build()
        val bodyClient = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "alice",
            password = "s3cret",
            http = bodyHttp,
            bandwidthCancelled = { stopBody.get() },
        )
        server.enqueue(
            xml(multistatus(changedResponse("/dav/root/a.txt"), token = token1)),
        )
        val bodyCancelled = assertThrows(CancellationException::class.java) {
            bodyClient.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertNotNull(bodyCancelled)
        assertEquals(1, server.requestCount)
        takeRequest()
    }

    @Test
    fun reportCancellationDuringRetryBackoff() {
        // Predicate flip after a retryable 503 stops before the retry attempt
        // and does not increment the retry counter or resend the REPORT.
        val stopRetry = AtomicBoolean(false)
        val retryHttp = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                if (resp.code == 503) stopRetry.set(true)
                resp
            }
            .build()
        val retryClient = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "alice",
            password = "s3cret",
            http = retryHttp,
            retries = 2,
            bandwidthCancelled = { stopRetry.get() },
        )
        server.enqueue(MockResponse().setResponseCode(503))
        // Enqueued only so a buggy retry gets a fast response instead of
        // timing out; the assertion below requires that it is never consumed.
        server.enqueue(xml(multistatus("", token = token1)))
        val retryCancelled = assertThrows(CancellationException::class.java) {
            retryClient.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertNotNull(retryCancelled)
        assertEquals(1, server.requestCount)
        assertEquals(0L, retryClient.requestRetryCount())
        assertEquals("REPORT", takeRequest().method)
    }

    @Test
    fun reportCancellationDuringGlobalCooldown() {
        // Predicate flip during the global 429 cooldown wait stops promptly
        // without sending the next request.
        var now = 1_700_000_000_000L
        val sleeps = mutableListOf<Long>()
        var stopCooldown = false
        val cooldownClient = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "u",
            password = "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { now },
            backoffWallClockMs = { now },
            backoffSleepMs = { ms ->
                sleeps += ms
                now += ms
                stopCooldown = true
            },
            bandwidthCancelled = { stopCooldown },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "2"))
        val limited = assertThrows(HttpStatusException::class.java) {
            cooldownClient.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertEquals(429, limited.code)
        assertTrue(sleeps.isEmpty())
        assertEquals("REPORT", takeRequest().method)
        assertEquals(1, server.requestCount)

        server.enqueue(xml(multistatus("", token = token1)))
        val cooldownCancelled = assertThrows(CancellationException::class.java) {
            cooldownClient.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true)
        }
        assertNotNull(cooldownCancelled)
        assertEquals(1, sleeps.size)
        assertEquals(50L, sleeps.single())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reportRejectsMalformedOriginOverrideBeforeRequestAndAllowsDefaultPortEquivalence() {
        val c = client()
        val badOrigins = listOf(
            "ftp://dav.example.com",
            "http://user:pass@dav.example.com",
            "https://dav.example.com/path",
            "https://dav.example.com?x=1",
            "https://dav.example.com#frag",
            "not-an-origin",
            "https:///nohost",
            "https://dav.example.com:70000",
            "http://dav.example.com:0",
            "https://dav.example.com/\n",
        )
        for (badOrigin in badOrigins) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                c.reportSyncCollection(
                    "root",
                    null,
                    SyncLevel.ONE,
                    initialSync = true,
                    origin = badOrigin,
                )
            }
            assertTrue(error.message.orEmpty().contains("REPORT sync-collection"))
            assertFalse(error.message.orEmpty().contains("dav.example.com"))
            assertFalse(error.message.orEmpty().contains("pass"))
        }
        assertEquals(0, server.requestCount)

        // Default-port equivalence: :80 vs implicit port, plus case folding.
        server.enqueue(
            xml(
                multistatus(
                    changedResponse("http://dav.example.com/dav/root/a.txt"),
                    token = token1,
                ),
            ),
        )
        val upper = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                origin = "HTTP://DAV.EXAMPLE.COM:80",
            ),
        )
        assertTrue(upper.ok)
        assertEquals("a.txt", upper.changed.single().relativePath)
        takeRequest()

        server.enqueue(
            xml(
                multistatus(
                    changedResponse("http://dav.example.com:80/dav/root/b.txt"),
                    token = token1,
                ),
            ),
        )
        val explicitHrefPort = multistatusResponse(
            c.reportSyncCollection(
                "root",
                null,
                SyncLevel.ONE,
                initialSync = true,
                origin = "http://dav.example.com",
            ),
        )
        assertTrue(explicitHrefPort.ok)
        assertEquals("b.txt", explicitHrefPort.changed.single().relativePath)
        takeRequest()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reportRejectsEncodedTraversalHrefsAndEncodedOverlongWirePaths() {
        val c = client()
        server.enqueue(
            xml(
                multistatus(
                    changedResponse("/dav/root/%2e%2e/secret.txt"),
                    token = token1,
                ),
            ),
        )
        val encodedTraversal = multistatusResponse(
            c.reportSyncCollection("root", null, SyncLevel.ONE, initialSync = true),
        )
        assertFailedClosed(encodedTraversal, SyncCollectionErrorCode.INVALID_HREF)
        assertFalse(encodedTraversal.error!!.message.contains("secret.txt"))
        takeRequest()
        assertEquals(1, server.requestCount)

        // Raw/decoded path fits, but percent-encoding expands the wire path
        // past maxHrefChars: rejected before any request.
        val expansionError = assertThrows(IllegalArgumentException::class.java) {
            c.reportSyncCollection(
                "é".repeat(20),
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxHrefChars = 100),
            )
        }
        assertTrue(expansionError.message.orEmpty().contains("REPORT sync-collection"))
        assertFalse(expansionError.message.orEmpty().contains("é"))
        assertEquals(1, server.requestCount)

        val percentError = assertThrows(IllegalArgumentException::class.java) {
            c.reportSyncCollection(
                "%".repeat(50),
                null,
                SyncLevel.ONE,
                initialSync = true,
                limits = SyncCollectionLimits(maxHrefChars = 100),
            )
        }
        assertTrue(percentError.message.orEmpty().contains("REPORT sync-collection"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reportNon207SuccessStatuses204And206AreHardHttpErrors() {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(204))
        val noContent = assertThrows(HttpStatusException::class.java) {
            c.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(204, noContent.code)
        assertTrue(noContent.message!!.contains("HTTP 204"))
        assertFalse(noContent.message!!.contains(token1))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(206).setBody("partial"))
        val partial = assertThrows(HttpStatusException::class.java) {
            c.reportSyncCollection("root", token1, SyncLevel.ONE)
        }
        assertEquals(206, partial.code)
        assertTrue(partial.message!!.contains("HTTP 206"))
        assertFalse(partial.message!!.contains("partial"))
        takeRequest()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reportErrorBodiesRequireStrictUtf8BoundedParseAndFailClosed() {
        val c = client()
        val validTokenXml = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<D:error xmlns:D="DAV:"><D:valid-sync-token/></D:error>"""
        val validLimitXml = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>"""

        // Chunked valid DAV error bodies still classify, parsed once.
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setChunkedBody(validTokenXml, 8),
        )
        val chunkedToken = fallback(c.reportSyncCollection("root", token1, SyncLevel.ONE))
        assertEquals(SyncCollectionFallbackReason.TOKEN_EXPIRED, chunkedToken.reason)
        assertEquals(403, chunkedToken.httpStatus)
        assertNotNull(chunkedToken.errorBody)
        assertFalse(chunkedToken.errorBody!!.malformed)
        takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(507)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setChunkedBody(validLimitXml, 8),
        )
        val chunkedLimit = fallback(
            c.reportSyncCollection("root", token1, SyncLevel.ONE, limit = 10),
        )
        assertEquals(SyncCollectionFallbackReason.LIMIT_EXCEEDED, chunkedLimit.reason)
        assertEquals(507, chunkedLimit.httpStatus)
        assertTrue(chunkedLimit.errorBody?.numberOfMatchesWithinLimits == true)
        takeRequest()

        // Invalid UTF-8 inside an otherwise DAV-valid precondition body fails
        // closed as a hard status, never as a fallback.
        for (code in listOf(403, 507)) {
            val element = if (code == 403) {
                "<D:valid-sync-token/>"
            } else {
                "<D:number-of-matches-within-limits/>"
            }
            val prefix = ("""<?xml version="1.0" encoding="utf-8"?>""" +
                """<D:error xmlns:D="DAV:">$element<D:responsedescription>""")
                .toByteArray(Charsets.UTF_8)
            val suffix = "</D:responsedescription></D:error>".toByteArray(Charsets.UTF_8)
            val invalidUtf8 = prefix + byteArrayOf(0xFF.toByte()) + suffix
            server.enqueue(
                MockResponse()
                    .setResponseCode(code)
                    .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                    .setBody(Buffer().write(invalidUtf8)),
            )
            val error = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE)
            }
            assertEquals(code, error.code)
            assertFalse(error.message.orEmpty().contains(token1))
            takeRequest()
        }

        // Oversized error bodies (known Content-Length and chunked unknown
        // length) are bounded to the clamped maxXmlBytes and fail closed.
        val smallLimits = SyncCollectionLimits(maxXmlBytes = 32)
        for (code in listOf(403, 507)) {
            val body = (if (code == 403) validTokenXml else validLimitXml) + " ".repeat(64)
            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
            val knownLength = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE, limits = smallLimits)
            }
            assertEquals(code, knownLength.code)
            takeRequest()

            server.enqueue(MockResponse().setResponseCode(code).setChunkedBody(body, 8))
            val chunked = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE, limits = smallLimits)
            }
            assertEquals(code, chunked.code)
            takeRequest()
        }

        // Malformed/DTD/wrong-namespace/HTML bodies are never masked.
        val malformedBodies = listOf(
            403 to """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>""" +
                """<D:error xmlns:D="DAV:"><D:valid-sync-token/></D:error>""",
            403 to """<X:error xmlns:X="urn:not-dav"><X:valid-sync-token/></X:error>""",
            403 to "<html><body>Forbidden secret-body</body></html>",
            507 to """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>""" +
                """<D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>""",
            507 to """<X:error xmlns:X="urn:not-dav">""" +
                """<X:number-of-matches-within-limits/></X:error>""",
            507 to "<html><body>Error secret-body</body></html>",
        )
        for ((code, body) in malformedBodies) {
            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
            val error = assertThrows(HttpStatusException::class.java) {
                c.reportSyncCollection("root", token1, SyncLevel.ONE)
            }
            assertEquals(code, error.code)
            assertFalse(error.message.orEmpty().contains("secret-body"))
            assertFalse(error.message.orEmpty().contains(token1))
            takeRequest()
        }
    }
}
