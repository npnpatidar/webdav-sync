package com.webdavsync

import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.WebDavClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Integration tests for the OkHttp WebDAV client against a fake server.
 * WebDavClient has no Android dependencies, so these run on the JVM.
 */
class WebDavClientTest {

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

    private fun multistatus(body: String) = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(body)

    @Test
    fun testConnectionTrueOn207WithBasicAuthAndDepth0() {
        server.enqueue(multistatus("<d:multistatus xmlns:d=\"DAV:\"/>"))
        assertTrue(client.testConnection())
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("0", req.getHeader("Depth"))
        assertTrue(req.path!!.endsWith("/dav/"))
        assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
    }

    @Test
    fun testConnectionFalseOn401() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertFalse(client.testConnection())
    }

    @Test
    fun listParsesEntriesAndUsesDepth1TrailingSlash() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/photos/</d:href><d:propstat><d:prop>
                <d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/photos/a%20b.jpg</d:href><d:propstat><d:prop>
                <d:getcontentlength>777</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
        server.enqueue(multistatus(xml))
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
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(Exception::class.java) { client.list("missing") }
    }

    @Test
    fun ensureCollectionCreatesParentsAndToleratesExisting() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(405)) // already exists
        server.enqueue(MockResponse().setResponseCode(201))
        client.ensureCollection("a/b/c")
        val paths = listOf(
            server.takeRequest().path,
            server.takeRequest().path,
            server.takeRequest().path,
        )
        assertEquals(listOf("/dav/a/", "/dav/a/b/", "/dav/a/b/c/"), paths.map { it.toString() })
    }

    @Test
    fun ensureCollectionEmptyPathIsNoOp() {
        client.ensureCollection("")
        client.ensureCollection("///")
        assertEquals(0, server.requestCount)
    }

    @Test
    fun ensureCollectionThrowsOn500() {
        server.enqueue(MockResponse().setResponseCode(500))
        // Not tolerated: existence probes (Depth 0, then Depth 1) both fail.
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(Exception::class.java) { client.ensureCollection("x") }
    }

    @Test
    fun ensureCollectionTolerates403ForExistingCollection() {
        // Seen live: MKCOL on an existing collection answered 403, not 405.
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(multistatus("<d:multistatus xmlns:d=\"DAV:\"/>"))
        client.ensureCollection("existing")
        assertEquals("MKCOL", server.takeRequest().method)
        val probe = server.takeRequest()
        assertEquals("PROPFIND", probe.method)
        assertEquals("0", probe.getHeader("Depth"))
        assertEquals("/dav/existing/", probe.path)
    }

    @Test
    fun ensureCollectionRetriesWithoutTrailingSlashAfter403() {
        // Some servers reject "dir/" on MKCOL; missing dir -> PROPFIND 404,
        // then MKCOL without slash creates it.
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
    fun ensureCollection403ForTrulyMissingDirectoryThrows() {
        server.enqueue(MockResponse().setResponseCode(403)) // with slash
        server.enqueue(MockResponse().setResponseCode(404)) // does not exist (depth 0)
        server.enqueue(MockResponse().setResponseCode(404)) // does not exist (depth 1)
        server.enqueue(MockResponse().setResponseCode(403)) // retry without slash
        server.enqueue(MockResponse().setResponseCode(404)) // still does not exist
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrows(Exception::class.java) { client.ensureCollection("forbidden") }
        assertTrue(e.message!!.contains("MKCOL 403 for forbidden"))
    }

    @Test
    fun ensureCollectionFallsBackToDepth1Probe() {
        // Server rejects Depth 0 but answers Depth 1 multistatus.
        server.enqueue(MockResponse().setResponseCode(403)) // MKCOL: exists
        server.enqueue(MockResponse().setResponseCode(403)) // PROPFIND Depth 0 rejected
        server.enqueue(multistatus("<d:multistatus xmlns:d=\"DAV:\"/>")) // Depth 1 OK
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
    fun putSendsBodyWithCreateOnlyGuard() {
        server.enqueue(MockResponse().setResponseCode(201))
        client.put("photos/my file.jpg", "hello".toRequestBody("application/octet-stream".toMediaType()))
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/dav/photos/my%20file.jpg", req.path)
        assertEquals("*", req.getHeader("If-None-Match"))
        assertEquals("hello", req.body.readUtf8())
    }

    @Test
    fun putThrowsOn412() {
        server.enqueue(MockResponse().setResponseCode(412))
        assertThrows(Exception::class.java) {
            client.put("a.txt", "x".toRequestBody(null))
        }
    }

    @Test
    fun getReturnsBodyAndThrowsOn404() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("file-content"))
        assertEquals("file-content", client.openGet("a/b.txt").string())

        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(Exception::class.java) { client.openGet("missing.txt") }
    }

    @Test
    fun requestsUseIdentityEncodingAndEncodedHeadIsUntrusted() {
        // Gzipped HEAD Content-Length is the compressed size, not file size.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", "20")
                .setHeader("Content-Encoding", "gzip"),
        )
        assertNull(client.headSize("a.txt"))
        assertEquals("identity", server.takeRequest().getHeader("Accept-Encoding"))
    }

    @Test
    fun listRejects200HtmlLoginPage() {
        // Captive portal / proxy login page: must be a hard error, never an
        // empty listing (that would make the engine re-upload everything).
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>Please log in</body></html>"),
        )
        assertThrows(Exception::class.java) { client.list("photos") }
    }

    @Test
    fun listRejects200WithoutMultistatusRoot() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<foo/>"))
        assertThrows(Exception::class.java) { client.list("photos") }
    }

    @Test
    fun testConnectionRequires207Multistatus() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>login</html>"))
        assertFalse(client.testConnection())
        server.enqueue(
            MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"/>"),
        )
        assertTrue(client.testConnection())
    }

    @Test
    fun connectionDiagnosticsExplainCommonFailures() {
        // 401 -> credentials / Nextcloud app password.
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(client.testConnectionDetailed()!!.contains("Authentication failed (401)"))
        // 403 -> Nextcloud's wrong-Base-URL signature, with the fix in the message.
        server.enqueue(MockResponse().setResponseCode(403))
        val forbidden = client.testConnectionDetailed()!!
        assertTrue(forbidden.contains("remote.php/dav/files/<username>"))
        // 404 -> wrong path.
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(client.testConnectionDetailed()!!.contains("Not found (404)"))
        // Non-WebDAV gateway error.
        server.enqueue(MockResponse().setResponseCode(502))
        assertTrue(client.testConnectionDetailed()!!.contains("HTTP 502"))
        // 207 + multistatus -> null (success).
        server.enqueue(
            MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"/>"),
        )
        assertNull(client.testConnectionDetailed())
    }

    @Test
    fun headReportsExplicitOutcomes() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "12"))
        assertEquals(HeadResult.Size(12), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(405))
        assertEquals(HeadResult.Unsupported(405), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(501))
        assertEquals(HeadResult.Unsupported(501), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(HeadResult.Failed(404, "HTTP 404"), client.head("a.bin"))

        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "9"))
        assertEquals(HeadResult.Size(9), client.head("a.bin"))
        // 405 -> headSize null (unknown), never a wrong size.
        server.enqueue(MockResponse().setResponseCode(405))
        assertNull(client.headSize("a.bin"))
    }

    @Test
    fun headSizeParsesLengthAndToleratesMissing() {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Length", "4242"),
        )
        assertEquals(4242L, client.headSize("a.bin"))
        assertEquals("HEAD", server.takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.headSize("a.bin"))
    }

    @Test
    fun deleteSucceedsOn204And404ThrowsOn500() {
        server.enqueue(MockResponse().setResponseCode(204))
        client.delete("partial.bin")
        assertEquals("DELETE", server.takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(404))
        client.delete("already-gone.bin") // 404 is tolerated (idempotent cleanup)

        server.enqueue(MockResponse().setResponseCode(500))
        assertThrows(Exception::class.java) { client.delete("x.bin") }
    }

    @Test
    fun listThrowsOn401AndDoesNotMistakeItForEmpty() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(Exception::class.java) { client.list("photos") }
    }

    @Test
    fun redirectsAreNotFollowed() {
        // A 301 must surface as an error, never be silently re-issued as GET
        // (which would yield an empty listing and wrong sync decisions).
        server.enqueue(
            MockResponse().setResponseCode(301).setHeader("Location", "/elsewhere/"),
        )
        assertThrows(Exception::class.java) { client.list("photos") }
        assertEquals(1, server.requestCount)
        assertEquals("PROPFIND", server.takeRequest().method)
    }

    @Test
    fun decodedServerPathJoinsBasePathAndRelative() {
        assertEquals("/dav/a b/c.txt", client.decodedServerPath("a b/c.txt"))
        assertEquals("/dav", client.decodedServerPath(""))
        assertEquals("/dav/x", client.decodedServerPath("/x/"))
    }

    @Test
    fun rootBaseUrlDecodedPath() {
        val rootClient = WebDavClient(server.url("/").toString(), "u", "p")
        assertEquals("/photos", rootClient.decodedServerPath("photos"))
        assertEquals("/", rootClient.decodedServerPath(""))
    }
}
