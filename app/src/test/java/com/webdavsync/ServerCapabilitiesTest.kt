package com.webdavsync

import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.WebDavClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class ServerCapabilitiesTest {

    private lateinit var server: MockWebServer
    private lateinit var client: WebDavClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(2, TimeUnit.SECONDS) ?: error("timed out waiting for request")

    private fun xml(body: String) = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(body)

    private fun rootMultistatus(props: String, href: String = "/dav/"): MockResponse =
        xml(
            """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response>""" +
                "<d:href>$href</d:href><d:propstat><d:prop>$props</d:prop>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
        )

    private fun optionsOk() = MockResponse().setResponseCode(200)

    @Test
    fun normalWebDavServerReportsFullCapabilities() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("DAV", "1, 2")
                .addHeader("Allow", "OPTIONS, PROPFIND, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, LOCK, UNLOCK")
                .addHeader("Server", "SabreDAV/4.7.0")
                .addHeader("MS-Author-Via", "DAV"),
        )
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:getetag>\"root-etag\"</d:getetag>" +
                    "<d:supported-report-set><d:supported-report><d:report><d:sync-collection/></d:report>" +
                    "</d:supported-report></d:supported-report-set>" +
                    "<d:quota-available-bytes>1000000</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>250</d:quota-used-bytes>",
            ),
        )

        val caps = client.probeCapabilities()

        assertEquals(setOf(1, 2), caps.davClasses)
        assertTrue(caps.allowedMethods.containsAll(listOf("OPTIONS", "PROPFIND", "PUT", "DELETE", "MKCOL", "MOVE", "COPY", "LOCK")))
        assertEquals("SabreDAV/4.7.0", caps.serverHeader)
        assertEquals("DAV", caps.msAuthorVia)
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertEquals(true, caps.etagSupported)
        assertEquals(EtagStrength.STRONG, caps.etagStrength)
        assertTrue(caps.syncCollectionSupported)
        assertTrue(caps.lockSupported)
        assertTrue(caps.copySupported)
        assertTrue(caps.moveSupported)
        assertTrue(caps.mkcolSupported)
        assertTrue(caps.deleteSupported)
        assertTrue(caps.putSupported)
        assertTrue(caps.quotaSupported)
        assertEquals(1000000L, caps.quotaAvailableBytes)
        assertEquals(250L, caps.quotaUsedBytes)
        assertEquals(setOf("sync-collection"), caps.supportedReports)
        assertNull(caps.checksumSupported)
        assertTrue(caps.errors.isEmpty())

        assertEquals(2, server.requestCount)
        val options = takeRequest()
        assertEquals("OPTIONS", options.method)
        assertEquals("/dav/", options.path)
        assertEquals("identity", options.getHeader("Accept-Encoding"))
        assertTrue(options.getHeader("Authorization")!!.startsWith("Basic "))
        val propfind = takeRequest()
        assertEquals("PROPFIND", propfind.method)
        assertEquals("/dav/", propfind.path)
        assertEquals("0", propfind.getHeader("Depth"))
        val body = propfind.body.readUtf8()
        assertTrue(body.contains("supported-report-set"))
        assertTrue(body.contains("quota-available-bytes"))
        assertTrue(body.contains("getetag"))
    }

    @Test
    fun minimalServerWithoutOptionsHeadersUsesConservativeDefaults() {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>"))

        val caps = client.probeCapabilities()

        assertTrue(caps.davClasses.isEmpty())
        assertTrue(caps.allowedMethods.isEmpty())
        assertNull(caps.serverHeader)
        assertNull(caps.msAuthorVia)
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertEquals(false, caps.etagSupported)
        assertNull(caps.etagStrength)
        assertFalse(caps.syncCollectionSupported)
        assertFalse(caps.lockSupported)
        assertFalse(caps.copySupported)
        assertFalse(caps.moveSupported)
        assertFalse(caps.mkcolSupported)
        assertFalse(caps.deleteSupported)
        assertFalse(caps.putSupported)
        assertFalse(caps.quotaSupported)
        assertNull(caps.quotaAvailableBytes)
        assertTrue(caps.errors.isEmpty())
        assertTrue(caps.notes.any { it.contains("DAV compliance classes") })
        assertTrue(caps.notes.any { it.contains("Allow header") })
        assertEquals(2, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        assertEquals("PROPFIND", takeRequest().method)
    }

    @Test
    fun weakRootEtagIsReportedAsWeak() {
        server.enqueue(optionsOk())
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype><d:getetag>W/\"weak\"</d:getetag>",
            ),
        )
        val caps = client.probeCapabilities()
        assertEquals(true, caps.etagSupported)
        assertEquals(EtagStrength.WEAK, caps.etagStrength)
        assertTrue(caps.errors.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun authFailureIsReportedWithoutThrowing() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>"))

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("authentication failed (401)") })
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.depth0Supported)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun forbiddenAndDepthZeroRejectionWithDepthOneFallback() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype><d:getetag>\"e\"</d:getetag>"))

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("forbidden (403)") })
        assertFalse(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertTrue(caps.propfindRootOk)
        assertEquals(true, caps.etagSupported)
        assertTrue(caps.notes.any { it.contains("Depth 0 PROPFIND unsupported") })
        assertTrue(caps.notes.any { it.contains("Depth 1 works") })
        assertEquals(3, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        val depth0 = takeRequest()
        assertEquals("PROPFIND", depth0.method)
        assertEquals("0", depth0.getHeader("Depth"))
        val depth1 = takeRequest()
        assertEquals("PROPFIND", depth1.method)
        assertEquals("1", depth1.getHeader("Depth"))
    }

    @Test
    fun methodNotAllowedForOptionsAndAllPropfindDepthsIsReported() {
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(405))

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("OPTIONS /: method not allowed (405)") })
        assertTrue(caps.errors.any { it.contains("PROPFIND /: method not allowed (405)") })
        assertFalse(caps.propfindRootOk)
        assertFalse(caps.depth0Supported)
        assertFalse(caps.depth1Supported)
        assertTrue(caps.notes.any { it.contains("Depth 0 PROPFIND unsupported") })
        assertEquals(3, server.requestCount)
    }

    @Test
    fun redirectsAreReportedAndNeverFollowed() {
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "https://secure.example.com/dav/"),
        )
        server.enqueue(
            MockResponse().setResponseCode(301).setHeader("Location", "https://secure.example.com/dav/"),
        )

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("OPTIONS /: server redirects (HTTP 302)") })
        assertTrue(caps.errors.any { it.contains("PROPFIND /: server redirects (HTTP 301)") })
        assertTrue(caps.errors.all { it.contains("https://secure.example.com/dav/") })
        assertTrue(caps.notes.any { it.contains("Redirects are not followed") })
        assertFalse(caps.propfindRootOk)
        assertEquals(2, server.requestCount)
        assertEquals("/dav/", takeRequest().path)
        assertEquals("/dav/", takeRequest().path)
    }

    @Test
    fun htmlAndMalformedMultistatusAreReportedWithoutCrashing() {
        server.enqueue(optionsOk())
        server.enqueue(MockResponse().setResponseCode(207).setBody("<html>login page</html>"))

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("HTTP 207 response is not a WebDAV multistatus") })
        assertFalse(caps.propfindRootOk)
        assertFalse(caps.depth0Supported)
        assertFalse(caps.depth1Supported)
        assertEquals(2, server.requestCount)
        takeRequest()
        takeRequest()

        server.enqueue(optionsOk())
        server.enqueue(
            MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"><d:response>"),
        )
        val truncated = client.probeCapabilities()
        assertTrue(truncated.errors.any { it.contains("not a WebDAV multistatus") })
        assertFalse(truncated.propfindRootOk)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun emptyMultistatusIsValidButHasNoRootProps() {
        server.enqueue(optionsOk())
        server.enqueue(xml("<d:multistatus xmlns:d=\"DAV:\"/>"))

        val caps = client.probeCapabilities()

        assertFalse(caps.propfindRootOk)
        assertFalse(caps.depth0Supported)
        assertFalse(caps.depth1Supported)
        assertNull(caps.etagSupported)
        assertNull(caps.etagStrength)
        assertTrue(caps.errors.isEmpty())
        assertTrue(caps.notes.any { it.contains("no matching root entry") })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun connectionFailureIsCapturedInErrors() {
        val failingServer = MockWebServer()
        failingServer.start()
        val url = failingServer.url("/dav/").toString()
        failingServer.shutdown()
        val failingClient = WebDavClient(url, "alice", "s3cret", connectTimeoutSeconds = 1)
        val caps = failingClient.probeCapabilities()
        assertFalse(caps.propfindRootOk)
        assertNotNull(caps.errors)
        assertTrue(caps.errors.isNotEmpty())
        assertTrue(caps.errors.any { it.contains("OPTIONS /:") })
    }
}
