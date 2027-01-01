package com.webdavsync

import com.webdavsync.sync.DavConditional.Condition
import com.webdavsync.sync.IfHeader
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionHttpErrorKind
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.WebDavClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * QA-03 protocol conformance for RFC 6578 sync-collection primitives (DAV-02
 * S1), kept alongside the later S4 transport; S6 UI copy is covered in
 * SyncCollectionUiTest/ServerSettingsUiHelpersTest.
 *
 * Most tests below pair the exact body produced by
 * [SyncCollection.buildReportBody] with a raw OkHttp REPORT to MockWebServer
 * so RFC 6578 wire shapes are verified independently of the client helper;
 * [webDavClientReportTransportConformsAndNeverSynthesisesRemoteDelete] also
 * checks [WebDavClient.reportSyncCollection] end to end for the same
 * RFC 6578 §3.8/§3.9 wire shapes. The full MockWebServer/retry/pagination/
 * fallback transport matrix lives in SyncCollectionClientTest, and the S5
 * engine opt-in/removal-confirmation/fallback/atomic-commit matrix lives in
 * SyncCollectionEngineTest. The spec examples below are quoted from RFC 6578
 * (March 2012), sections 3.8-3.13, with `DAV:resourcetype` added to 2xx
 * propstats where this client's own request always asks for it (RFC 4918
 * §9.1); a literal §3.8 example is also tested separately to document the
 * fail-closed `MISSING_RESOURCETYPE` behaviour. Removal reporting here is
 * parser/transport-level only: REPORT never synthesises a remote DELETE (S5
 * confirms removals with a full listing before any local propagation).
 */
class SyncCollectionConformanceTest {

    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        http = OkHttpClient.Builder().followRedirects(false).build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun takeRequest() =
        server.takeRequest(2, TimeUnit.SECONDS) ?: error("timed out waiting for REPORT request")

    private fun childElements(parent: Element): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element) out += node
        }
        return out
    }

    private fun localName(element: Element): String =
        element.localName ?: element.tagName.substringAfter(':')

    private fun parseXml(xml: String): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        return document.documentElement
    }

    /**
     * Sends a REPORT with the conformance headers RFC 6578 §3.2 requires for
     * `sync-collection` and returns `(httpStatus, responseBody)`. Asserts the
     * exact recorded method, path, headers and request body.
     */
    private fun reportRoundTrip(
        path: String,
        body: String,
        depth: String = SyncCollection.REPORT_DEPTH,
    ): Pair<Int, String> {
        val request = Request.Builder()
            .url(server.url(path))
            .header("Depth", depth)
            .header("Content-Type", SyncCollection.CONTENT_TYPE)
            .header("Accept-Encoding", "identity")
            .method(
                SyncCollection.REPORT_METHOD,
                body.toRequestBody("application/xml; charset=utf-8".toMediaType()),
            )
            .build()
        http.newCall(request).execute().use { response ->
            val recorded = takeRequest()
            assertEquals("REPORT", recorded.method)
            assertEquals(path, recorded.path)
            assertEquals(depth, recorded.getHeader("Depth"))
            assertEquals(SyncCollection.CONTENT_TYPE, recorded.getHeader("Content-Type"))
            assertEquals("identity", recorded.getHeader("Accept-Encoding"))
            assertNull(recorded.getHeader("Want-Digest"))
            assertEquals(body, recorded.body.readUtf8())
            return response.code to response.body?.string().orEmpty()
        }
    }

    // ------------------------------------------------------------------
    // Request builder conformance (RFC 6578 §3.1-3.3, §3.7, §6.1-6.3)
    // ------------------------------------------------------------------

    @Test
    fun reportBodiesAreWellFormedAndOrderedPerRfc6578Schema() {
        assertEquals("REPORT", SyncCollection.REPORT_METHOD)
        assertEquals("0", SyncCollection.REPORT_DEPTH)
        assertEquals("application/xml; charset=utf-8", SyncCollection.CONTENT_TYPE)
        assertEquals("DAV:", SyncCollection.NAMESPACE)

        val token = "http://example.com/ns/sync/1234"
        val cases = listOf(
            Triple<String?, SyncLevel, Int?>(null, SyncLevel.ONE, null),
            Triple("", SyncLevel.ONE, null),
            Triple(token, SyncLevel.ONE, null),
            Triple(token, SyncLevel.INFINITE, null),
            Triple(token, SyncLevel.ONE, 1),
            Triple(token, SyncLevel.INFINITE, SyncCollection.MAX_LIMIT_RESULTS),
        )
        for ((syncToken, level, limit) in cases) {
            val body = SyncCollection.buildReportBody(syncToken, level, limit)
            val root = parseXml(body)
            assertEquals("DAV:", root.namespaceURI)
            assertEquals("sync-collection", localName(root))
            assertEquals("DAV:", root.lookupNamespaceURI("D"))

            val children = childElements(root).map { localName(it) }
            val expectedChildren = if (limit == null) {
                listOf("sync-token", "sync-level", "prop")
            } else {
                listOf("sync-token", "sync-level", "limit", "prop")
            }
            assertEquals(expectedChildren, children)

            val tokenEl = childElements(root)[0]
            assertEquals(syncToken ?: "", tokenEl.textContent)
            val levelEl = childElements(root)[1]
            assertEquals(level.value, levelEl.textContent)
            if (limit != null) {
                val limitEl = childElements(root)[2]
                assertEquals(listOf("nresults"), childElements(limitEl).map { localName(it) })
                assertEquals(limit.toString(), childElements(limitEl).single().textContent)
            }
            val propEl = childElements(root).last()
            assertEquals("DAV:", propEl.namespaceURI)
            assertEquals(
                listOf(
                    "resourcetype",
                    "getcontentlength",
                    "getlastmodified",
                    "getetag",
                    "getcontentmd5",
                    "checksum",
                ),
                childElements(propEl).map { localName(it) },
            )
            // DTD/DOCTYPE is never emitted.
            assertFalse(body.contains("<!DOCTYPE", ignoreCase = true))
        }

        // Limits outside this implementation's 1..MAX_LIMIT_RESULTS bound
        // (RFC 5323 §5.17 only defines an unsigned integer; 100000 is the
        // internal SyncCollection.MAX_LIMIT_RESULTS cap) and invalid tokens
        // fail before any request is built.
        for (badLimit in listOf(0, -1, SyncCollection.MAX_LIMIT_RESULTS + 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                SyncCollection.buildReportBody(null, SyncLevel.ONE, badLimit)
            }
        }
        for (badToken in listOf(
            "token with space",
            "http://example.com/ns/sync/1234#frag",
            "relative/token",
            "http://example.com/ns/sync/%ZZ",
            "http://example.com/ns/sync/1\r\nX-Evil: 1",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                SyncCollection.buildReportBody(badToken, SyncLevel.ONE)
            }
        }

        // RFC 6578 §3.3: recursive rules use infinite, non-recursive level 1.
        assertEquals(SyncLevel.INFINITE, SyncCollection.syncLevelFor(recursive = true))
        assertEquals(SyncLevel.ONE, SyncCollection.syncLevelFor(recursive = false))
    }

    @Test
    fun syncTokenCanBeSubmittedAsIfPreconditionStateToken() {
        // RFC 6578 §5.1: a sync-token is an opaque URI usable as a state token
        // in an If header; the resource tag names the collection, not the target.
        val token = "http://example.com/ns/sync/12345"
        assertEquals(token, SyncCollection.validateSyncToken(token))
        val ifHeader = IfHeader.build(
            "/home/cyrusdaboo/collection/",
            listOf(Condition.lockToken(token)),
        )
        assertEquals("</home/cyrusdaboo/collection/> (<$token>)", ifHeader)
        assertEquals(ifHeader, IfHeader.validate(ifHeader))
        assertTrue(SyncCollection.syncTokensEqual(token, token))
        assertFalse(SyncCollection.syncTokensEqual(token, "http://example.com/ns/sync/12346"))
        assertFalse(SyncCollection.isValidSyncToken("$token#frag"))
    }

    // ------------------------------------------------------------------
    // RFC 6578 example responses over MockWebServer
    // ------------------------------------------------------------------

    @Test
    fun rfc6578Section38InitialReportParsesThroughMockWebServer() {
        // RFC 6578 §3.8 Example: Initial DAV:sync-collection Report
        // (DAV:resourcetype added to 2xx propstats; this client requests it).
        val responseXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00001-abcd1"</D:getetag>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema">
                      <R:BoxType>Box type A</R:BoxType>
                    </R:bigbox>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/vcard.vcf</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00002-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema"/>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/calendar.ics</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00003-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema"/>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1234</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(responseXml),
        )

        val body = SyncCollection.buildReportBody(null, SyncLevel.ONE)
        val (code, wireBody) = reportRoundTrip("/home/cyrusdaboo/", body)
        assertEquals(207, code)
        assertEquals(responseXml, wireBody)

        val parsed = SyncCollection.parse(
            wireBody,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
            initialSync = true,
        )
        assertNull(parsed.error)
        assertTrue(parsed.ok)
        assertTrue(parsed.complete)
        assertTrue(parsed.syncTokenPresent)
        assertEquals("http://example.com/ns/sync/1234", parsed.nextSyncToken)
        assertEquals(
            listOf("test.doc", "vcard.vcf", "calendar.ics"),
            parsed.changed.map { it.relativePath },
        )
        assertEquals("\"00001-abcd1\"", parsed.changed[0].etag)
        assertEquals("\"00002-abcd1\"", parsed.changed[1].etag)
        assertEquals("\"00003-abcd1\"", parsed.changed[2].etag)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rfc6578Section39IncrementalChangedAndRemovedParsesWithoutDeleteSynthesis() {
        // RFC 6578 §3.9 Example: DAV:sync-collection Report with Token
        // (DAV:resourcetype added to 2xx propstats; removed test.doc has a
        // bare 404 response status with no propstat, per §3.2).
        val responseXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/file.xml</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00004-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema"/>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/vcard.vcf</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00002-abcd2"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema"/>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/test.doc</D:href>
                <D:status>HTTP/1.1 404 Not Found</D:status>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1238</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(responseXml),
        )

        val token = "http://example.com/ns/sync/1234"
        val body = SyncCollection.buildReportBody(token, SyncLevel.ONE)
        val (code, wireBody) = reportRoundTrip("/home/cyrusdaboo/", body)
        assertEquals(207, code)

        val parsed = SyncCollection.parse(
            wireBody,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
        )
        assertTrue(parsed.ok)
        assertTrue(parsed.complete)
        assertEquals("http://example.com/ns/sync/1238", parsed.nextSyncToken)
        assertEquals(listOf("file.xml", "vcard.vcf"), parsed.changed.map { it.relativePath })
        assertEquals("\"00004-abcd1\"", parsed.changed[0].etag)
        assertEquals("\"00002-abcd2\"", parsed.changed[1].etag)
        assertEquals(listOf("test.doc"), parsed.removed.map { it.relativePath })

        // At protocol/transport level, removed member URLs are reported only;
        // the parser/transport never synthesises a remote DELETE. S5 engine
        // removal confirmation is covered in SyncCollectionEngineTest; this
        // raw roundtrip issued only the single REPORT and no extra request.
        assertEquals(1, server.requestCount)

        // RFC 6578 §3.4: an initial (empty-token) synchronization must never
        // report removed members.
        val initialAttempt = SyncCollection.parse(
            wireBody,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
            initialSync = true,
        )
        assertFalse(initialAttempt.ok)
        assertEquals(SyncCollectionErrorCode.INITIAL_SYNC_REMOVED_ENTRY, initialAttempt.error?.code)
        assertTrue(initialAttempt.changed.isEmpty())
        assertTrue(initialAttempt.removed.isEmpty())
    }

    @Test
    fun rfc6578Sections310And311TruncationRequirePartialTokenPaging() {
        // RFC 6578 §3.10 Example: Initial Report with Truncation.
        // §3.11 Example: Initial Report with Limit.
        // Both return 507 on the request-URI as the truncation marker and a
        // token that represents the partial result set only (RFC 6578 §3.6).
        val truncationXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00001-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/vcard.vcf</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00002-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/</D:href>
                <D:status>HTTP/1.1 507 Insufficient Storage</D:status>
                <D:error><D:number-of-matches-within-limits/></D:error>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1233</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(truncationXml),
        )
        val (code1, body1) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody(null, SyncLevel.ONE),
        )
        assertEquals(207, code1)
        val page1 = SyncCollection.parse(
            body1,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
            initialSync = true,
        )
        assertTrue(page1.ok)
        assertFalse(page1.complete)
        assertTrue(page1.truncated)
        assertEquals("http://example.com/ns/sync/1233", page1.nextSyncToken)
        assertEquals(listOf("test.doc", "vcard.vcf"), page1.changed.map { it.relativePath })
        assertTrue(page1.removed.isEmpty())

        val limitResponseXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00001-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/</D:href>
                <D:status>HTTP/1.1 507 Insufficient Storage</D:status>
                <D:error><D:number-of-matches-within-limits/></D:error>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1232</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(limitResponseXml),
        )
        val (code2, body2) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody(null, SyncLevel.ONE, limit = 1),
        )
        assertEquals(207, code2)
        val page2 = SyncCollection.parse(
            body2,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
            initialSync = true,
        )
        assertTrue(page2.ok)
        assertFalse(page2.complete)
        assertTrue(page2.truncated)
        assertEquals("http://example.com/ns/sync/1232", page2.nextSyncToken)
        assertEquals(listOf("test.doc"), page2.changed.map { it.relativePath })

        // Next page uses the partial token returned by the truncated response.
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(
                    """<?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                      <D:sync-token>http://example.com/ns/sync/1234</D:sync-token>
                    </D:multistatus>""".trimIndent(),
                ),
        )
        val (code3, body3) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody(page1.nextSyncToken, SyncLevel.ONE),
        )
        assertEquals(207, code3)
        val page3 = SyncCollection.parse(
            body3,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
        )
        assertTrue(page3.complete)
        assertEquals("http://example.com/ns/sync/1234", page3.nextSyncToken)
        assertTrue(page3.changed.isEmpty())
        assertTrue(page3.removed.isEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun rfc6578Section313InfiniteChild403RequiresFallbackAndClearsDelta() {
        // RFC 6578 §3.13 Example: DAV:sync-level Set to Infinite, Initial
        // Report. collection1/ and collection1/test.doc are 200 propstats
        // (resourcetype added); collection2/ has only 404 propstats;
        // shared/ is 403 with DAV:sync-traversal-supported (RFC 6578 §3.3).
        val responseXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/home/cyrusdaboo/collection1/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype><D:collection/></D:resourcetype>
                    <D:getetag>"00001-abcd1"</D:getetag>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema">
                      <R:BoxType>Box type A</R:BoxType>
                    </R:bigbox>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/home/cyrusdaboo/collection1/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00001-abcd1"</D:getetag>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema">
                      <R:BoxType>Box type A</R:BoxType>
                    </R:bigbox>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/home/cyrusdaboo/collection2/</D:href>
                <D:propstat>
                  <D:prop><D:getetag/></D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop><R:bigbox xmlns:R="urn:ns.example.com:boxschema"/></D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/home/cyrusdaboo/calendar.ics</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00003-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop><R:bigbox xmlns:R="urn:ns.example.com:boxschema"/></D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/home/cyrusdaboo/shared/</D:href>
                <D:status>HTTP/1.1 403 Forbidden</D:status>
                <D:error><D:sync-traversal-supported/></D:error>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1234</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(responseXml),
        )

        val body = SyncCollection.buildReportBody(null, SyncLevel.INFINITE)
        val (code, wireBody) = reportRoundTrip("/home/cyrusdaboo/", body)
        assertEquals(207, code)

        val parsed = SyncCollection.parse(
            wireBody,
            requestPath = "/home/cyrusdaboo",
            initialSync = true,
        )
        assertNull(parsed.error)
        assertFalse(parsed.ok)
        assertTrue(parsed.requiresFallback)
        assertEquals(1, parsed.unsupportedTraversal.size)
        val traversal = parsed.unsupportedTraversal.single()
        assertEquals("shared", traversal.relativePath)
        assertEquals(403, traversal.status)
        assertEquals(setOf("sync-traversal-supported"), traversal.errorElements)
        // Fallback responses must not expose partial entries/tokens.
        assertTrue(parsed.changed.isEmpty())
        assertTrue(parsed.removed.isEmpty())
        assertFalse(parsed.syncTokenPresent)
        assertNull(parsed.nextSyncToken)
        assertFalse(parsed.truncated)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rfc6578Section312UnsupportedLimitAndTokenExpiryErrorBodiesOverMockWebServer() {
        // RFC 6578 §3.12 Example: DAV:sync-collection Report with Unsupported
        // Limit -> HTTP 507 with DAV:number-of-matches-within-limits.
        val limitErrorXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:error xmlns:D="DAV:">
              <D:number-of-matches-within-limits/>
            </D:error>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(507)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(limitErrorXml),
        )
        val (code507, body507) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody("http://example.com/ns/sync/1232", SyncLevel.ONE, limit = 100),
        )
        assertEquals(507, code507)
        val parsed507 = SyncCollection.parseErrorBody(code507, body507)
        assertFalse(parsed507.malformed)
        assertTrue(parsed507.numberOfMatchesWithinLimits)
        assertFalse(parsed507.validSyncToken)
        assertEquals(SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS, parsed507.kind)
        assertTrue(SyncCollection.isLimitExceededResponse(507, body507))
        assertFalse(SyncCollection.isTokenExpiredResponse(507, body507))

        // RFC 6578 §3.2 precondition: invalid/expired token -> HTTP 403 with
        // DAV:valid-sync-token (full sync fallback, not a permission error).
        val tokenErrorXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:error xmlns:D="DAV:">
              <D:valid-sync-token/>
            </D:error>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(tokenErrorXml),
        )
        val (code403, body403) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody("http://example.com/ns/sync/old", SyncLevel.ONE),
        )
        assertEquals(403, code403)
        val parsed403 = SyncCollection.parseErrorBody(code403, body403)
        assertFalse(parsed403.malformed)
        assertTrue(parsed403.validSyncToken)
        assertFalse(parsed403.numberOfMatchesWithinLimits)
        assertEquals(SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN, parsed403.kind)
        assertTrue(SyncCollection.isTokenExpiredResponse(403, body403))
        assertTrue(SyncCollection.classifyHttpError(403, body403) == SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN)
        assertFalse(SyncCollection.isLimitExceededResponse(403, body403))

        // Generic 403 without DAV precondition is not misclassified.
        server.enqueue(MockResponse().setResponseCode(403).setBody("<html>Forbidden</html>"))
        val (codeHtml, bodyHtml) = reportRoundTrip(
            "/home/cyrusdaboo/",
            SyncCollection.buildReportBody(null, SyncLevel.ONE),
        )
        assertEquals(403, codeHtml)
        assertFalse(SyncCollection.isTokenExpiredResponse(403, bodyHtml))
        assertEquals(SyncCollectionHttpErrorKind.OTHER, SyncCollection.classifyHttpError(403, bodyHtml))
        assertTrue(SyncCollection.parseErrorBody(403, bodyHtml).malformed)

        assertEquals(3, server.requestCount)
    }

    @Test
    fun webDavClientReportTransportConformsAndNeverSynthesisesRemoteDelete() {
        // S4 transport check: the real client sends the RFC 6578 body/headers
        // for the §3.8 initial shape and the §3.9 removed-member shape, reports
        // removals only and never issues DELETE (S5 confirms removals with a
        // full listing before any local propagation).
        val client = WebDavClient(server.url("/dav/root/").toString(), "alice", "s3cret")
        val initialXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/root/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype/>
                    <D:getetag>"00001-abcd1"</D:getetag>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1234</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(initialXml),
        )
        val initialBody = SyncCollection.buildReportBody(null, SyncLevel.ONE)
        val initialResult = client.reportSyncCollection(
            remoteRelativePath = "",
            syncToken = null,
            syncLevel = SyncLevel.ONE,
            limit = null,
            initialSync = true,
            limits = SyncCollectionLimits(),
            origin = null,
        )
        assertTrue(initialResult is SyncCollectionReportResult.Multistatus)
        val initial = (initialResult as SyncCollectionReportResult.Multistatus).response
        assertTrue(initial.ok)
        assertTrue(initial.complete)
        assertEquals("http://example.com/ns/sync/1234", initial.nextSyncToken)
        assertEquals(listOf("test.doc"), initial.changed.map { it.relativePath })
        val initialRequest = takeRequest()
        assertEquals("REPORT", initialRequest.method)
        assertEquals("/dav/root/", initialRequest.path)
        assertEquals("0", initialRequest.getHeader("Depth"))
        assertEquals(SyncCollection.CONTENT_TYPE, initialRequest.getHeader("Content-Type"))
        assertEquals(initialBody, initialRequest.body.readUtf8())

        val incrementalXml = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/dav/root/test.doc</D:href>
                <D:status>HTTP/1.1 404 Not Found</D:status></D:response>
              <D:sync-token>http://example.com/ns/sync/1238</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(207)
                .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                .setBody(incrementalXml),
        )
        val incremental = client.reportSyncCollection(
            remoteRelativePath = "",
            syncToken = "http://example.com/ns/sync/1234",
            syncLevel = SyncLevel.ONE,
            limit = null,
            initialSync = false,
            limits = SyncCollectionLimits(),
            origin = null,
        ) as SyncCollectionReportResult.Multistatus
        assertTrue(incremental.response.ok)
        assertEquals("http://example.com/ns/sync/1238", incremental.response.nextSyncToken)
        assertEquals(listOf("test.doc"), incremental.response.removed.map { it.relativePath })
        assertTrue(incremental.response.changed.isEmpty())
        val incrementalRequest = takeRequest()
        assertEquals("REPORT", incrementalRequest.method)
        assertEquals("/dav/root/", incrementalRequest.path)
        assertEquals(
            SyncCollection.buildReportBody("http://example.com/ns/sync/1234", SyncLevel.ONE),
            incrementalRequest.body.readUtf8(),
        )
        // Exactly two requests (two REPORTs); no DELETE or other call.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun hostileReportResponsesFailClosedWithoutHangingOrExtraRequests() {
        // DTD/XXE declaration is never expanded and fails the whole report.
        val doctype = """
            <?xml version="1.0"?>
            <!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>
            <D:multistatus xmlns:D="DAV:">
              <D:sync-token>http://example.com/ns/sync/1</D:sync-token>
              <D:response><D:href>/dav/root/a&amp;e;</D:href></D:response>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(207).setBody(doctype))
        val (_, doctypeBody) = reportRoundTrip("/dav/root/", SyncCollection.buildReportBody(null, SyncLevel.ONE))
        val doctypeResult = SyncCollection.parse(doctypeBody, requestPath = "/dav/root")
        assertFalse(doctypeResult.ok)
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_DECLARATION, doctypeResult.error?.code)
        assertTrue(doctypeResult.changed.isEmpty())
        assertTrue(doctypeResult.removed.isEmpty())

        // Path traversal href fails closed; never becomes a member.
        val traversal = """
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/dav/root/../secret.txt</D:href>
                <D:propstat><D:prop><D:resourcetype/></D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
              <D:sync-token>http://example.com/ns/sync/2</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(207).setBody(traversal))
        val (_, traversalBody) = reportRoundTrip("/dav/root/", SyncCollection.buildReportBody(null, SyncLevel.ONE))
        val traversalResult = SyncCollection.parse(traversalBody, requestPath = "/dav/root")
        assertFalse(traversalResult.ok)
        assertEquals(SyncCollectionErrorCode.INVALID_HREF, traversalResult.error?.code)

        // Duplicate sync-token fails closed over the wire roundtrip.
        val duplicate = """
            <D:multistatus xmlns:D="DAV:">
              <D:sync-token>http://example.com/ns/sync/3</D:sync-token>
              <D:sync-token>http://example.com/ns/sync/4</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(207).setBody(duplicate))
        val (_, duplicateBody) = reportRoundTrip("/dav/root/", SyncCollection.buildReportBody(null, SyncLevel.ONE))
        val duplicateResult = SyncCollection.parse(duplicateBody, requestPath = "/dav/root")
        assertFalse(duplicateResult.ok)
        assertEquals(SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN, duplicateResult.error?.code)

        // Duplicate member URLs also fail closed.
        val duplicateHref = """
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/dav/root/a.txt</D:href><D:propstat>
                <D:prop><D:resourcetype/></D:prop>
                <D:status>HTTP/1.1 200 OK</D:status>
              </D:propstat></D:response>
              <D:response><D:href>/dav/root/a.txt</D:href><D:propstat>
                <D:prop><D:resourcetype/></D:prop>
                <D:status>HTTP/1.1 200 OK</D:status>
              </D:propstat></D:response>
              <D:sync-token>http://example.com/ns/sync/5</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        val duplicateHrefResult = SyncCollection.parse(duplicateHref, requestPath = "/dav/root")
        assertFalse(duplicateHrefResult.ok)
        assertEquals(SyncCollectionErrorCode.DUPLICATE_HREF, duplicateHrefResult.error?.code)

        // Hostile/malformed XML never throws.
        for (malformed in listOf(
            "",
            "<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\"><D:response>",
            "<html>not dav</html>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/dav/root/a</D:href>" +
                "<D:status>HTTP/1.1 200 OK</D:status><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status>" +
                "</D:propstat></D:response><D:sync-token>http://example.com/ns/sync/5</D:sync-token></D:multistatus>",
        )) {
            val result = SyncCollection.parse(malformed, requestPath = "/dav/root")
            assertFalse(result.ok)
            assertNotNull(result.error)
            assertTrue(result.changed.isEmpty())
            assertTrue(result.removed.isEmpty())
            assertNull(result.nextSyncToken)
        }

        assertEquals(3, server.requestCount)
    }

    @Test
    fun literalRfc6578Section38ExampleOmittingRequestedResourcetypeFailsClosed() {
        // Literal RFC 6578 §3.8 example response body (its 2xx propstats carry
        // only the properties requested in that example: getetag + proprietary
        // bigbox). This client's REPORT always requests DAV:resourcetype, so a
        // literal body lacking both a 2xx resourcetype and a 404 propstat for
        // it is rejected fail-closed (MISSING_RESOURCETYPE) rather than
        // guessing file vs collection. Strict note: the same fail-closed rule
        // applies to RFC examples omitting requested properties; see the
        // adapted §3.8/§3.9 tests above for compliant responses to our request.
        val literalSnippet = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://webdav.example.com/home/cyrusdaboo/test.doc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:getetag>"00001-abcd1"</D:getetag>
                    <R:bigbox xmlns:R="urn:ns.example.com:boxschema">
                      <R:BoxType>Box type A</R:BoxType>
                    </R:bigbox>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:sync-token>http://example.com/ns/sync/1234</D:sync-token>
            </D:multistatus>
        """.trimIndent()
        val result = SyncCollection.parse(
            literalSnippet,
            requestPath = "/home/cyrusdaboo",
            expectedOrigin = "http://webdav.example.com",
            initialSync = true,
        )
        assertFalse(result.ok)
        assertEquals(SyncCollectionErrorCode.MISSING_RESOURCETYPE, result.error?.code)
        assertTrue(result.changed.isEmpty())
    }
}
