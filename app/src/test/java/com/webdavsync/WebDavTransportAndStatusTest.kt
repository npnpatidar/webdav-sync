package com.webdavsync

import com.webdavsync.sync.DavConditional.Condition
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.HttpDates
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.IfHeader
import com.webdavsync.sync.RetryAfter
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import com.webdavsync.sync.WebDavPaths
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WebDavTransportAndStatusTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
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

    private fun multistatus(vararg responses: String) = xml(
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">${responses.joinToString("")}</d:multistatus>""",
    )

    private fun statusResponse(href: String, status: String) =
        "<d:response><d:href>$href</d:href><d:status>HTTP/1.1 $status</d:status></d:response>"

    private fun httpDate(epochMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(epochMs))
    }

    private fun okHttpOf(client: WebDavClient): OkHttpClient {
        val field = WebDavClient::class.java.getDeclaredField("client")
        field.isAccessible = true
        return field.get(client) as OkHttpClient
    }

    // ---- DAV-06 transport controls -------------------------------------------

    @Test
    fun transportTimeoutsAndProtocolsAreAppliedAndClamped() {
        val url = server.url("/dav/").toString()
        val defaults = WebDavClient(url, "u", "p")
        val defaultHttp = okHttpOf(defaults)
        assertEquals(15_000, defaultHttp.connectTimeoutMillis)
        assertEquals(120_000, defaultHttp.readTimeoutMillis)
        assertEquals(120_000, defaultHttp.writeTimeoutMillis)
        assertTrue(defaultHttp.protocols.contains(Protocol.HTTP_2))
        assertTrue(defaultHttp.protocols.contains(Protocol.HTTP_1_1))

        val tuned = WebDavClient(
            url, "u", "p",
            connectTimeoutSeconds = 5,
            readTimeoutSeconds = 30,
            writeTimeoutSeconds = 45,
            http2Enabled = false,
        )
        val tunedHttp = okHttpOf(tuned)
        assertEquals(5_000, tunedHttp.connectTimeoutMillis)
        assertEquals(30_000, tunedHttp.readTimeoutMillis)
        assertEquals(45_000, tunedHttp.writeTimeoutMillis)
        assertEquals(listOf(Protocol.HTTP_1_1), tunedHttp.protocols)

        val clamped = WebDavClient(
            url, "u", "p",
            connectTimeoutSeconds = 0,
            readTimeoutSeconds = 9999,
            writeTimeoutSeconds = -5,
            retries = 99,
        )
        val clampedHttp = okHttpOf(clamped)
        assertEquals(1_000, clampedHttp.connectTimeoutMillis)
        assertEquals(600_000, clampedHttp.readTimeoutMillis)
        assertEquals(1_000, clampedHttp.writeTimeoutMillis)
    }

    @Test
    fun requireHttpsRejectsPlainHttpAndAcceptsHttps() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            WebDavClient("http://dav.example.com/dav", "u", "p", requireHttps = true)
        }
        assertTrue(e.message!!.contains("HTTPS", ignoreCase = true))
        assertNotNull(WebDavClient("https://dav.example.com/dav", "u", "p", requireHttps = true))
        assertNotNull(WebDavClient("http://dav.example.com/dav", "u", "p"))
    }

    @Test
    fun expectContinueIsSentOnlyOnPutWhenEnabled() {
        val url = server.url("/dav/").toString()
        val plain = WebDavClient(url, "u", "p")
        server.enqueue(MockResponse().setResponseCode(201))
        plain.put("a.txt", "hello".toRequestBody("text/plain".toMediaType()))
        val plainReq = takeRequest()
        assertEquals("PUT", plainReq.method)
        assertNull(plainReq.getHeader("Expect"))
        assertEquals("hello", plainReq.body.readUtf8())

        // OkHttp 4.12 waits for "100 Continue" before sending the body when
        // Expect is present, so use a raw listener that performs the interim
        // handshake and captures the transmitted request.
        for (bodyText in listOf("hello", "new")) {
            val captured = captureExpectContinuePut(bodyText)
            val continueClient = WebDavClient(
                captured.baseUrl, "u", "p", expectContinue = true, readTimeoutSeconds = 5,
            )
            if (bodyText == "hello") {
                continueClient.put("a.txt", bodyText.toRequestBody("text/plain".toMediaType()))
            } else {
                continueClient.putReplace("a.txt", bodyText.toRequestBody("text/plain".toMediaType()), null)
            }
            val request = captured.await()
            assertEquals("PUT", request.method)
            assertEquals("100-continue", request.expectHeader)
            assertEquals("text/plain", request.contentType)
            assertEquals(bodyText, request.body)
            assertEquals("/dav/a.txt", request.path)
        }
    }

    private data class CapturedPut(
        val method: String,
        val path: String,
        val expectHeader: String?,
        val contentType: String?,
        val body: String,
    )

    private class ExpectContinueCapture {
        val serverSocket = java.net.ServerSocket(0)
        val baseUrl = "http://127.0.0.1:${serverSocket.localPort}/dav/"
        private val result = java.util.concurrent.CompletableFuture<CapturedPut>()
        private val thread = Thread {
            try {
                serverSocket.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().buffered()
                    val headerBytes = java.io.ByteArrayOutputStream()
                    var state = 0
                    while (state < 4) {
                        val b = input.read()
                        if (b < 0) error("EOF before headers")
                        headerBytes.write(b)
                        state = when {
                            b == '\r'.code && (state == 0 || state == 2) -> state + 1
                            b == '\n'.code && (state == 1 || state == 3) -> state + 1
                            else -> 0
                        }
                    }
                    val headerText = headerBytes.toString("ISO-8859-1")
                    val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                    val requestLine = lines.first().split(" ")
                    val headers = lines.drop(1).mapNotNull { line ->
                        val colon = line.indexOf(':')
                        if (colon < 0) null else line.substring(0, colon).trim().lowercase(Locale.US) to line.substring(colon + 1).trim()
                    }.toMap()
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }
                    val body = input.readNBytes(length)
                    socket.getOutputStream().apply {
                        write(
                            "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        flush()
                    }
                    result.complete(
                        CapturedPut(
                            method = requestLine[0],
                            path = requestLine[1],
                            expectHeader = headers["expect"],
                            contentType = headers["content-type"]?.substringBefore(';')?.trim(),
                            body = body.toString(Charsets.UTF_8),
                        ),
                    )
                }
            } catch (e: Throwable) {
                result.completeExceptionally(e)
            } finally {
                runCatching { serverSocket.close() }
            }
        }.also { it.isDaemon = true; it.start() }
        fun await(): CapturedPut = result.get(10, TimeUnit.SECONDS)
    }

    private fun captureExpectContinuePut(body: String): ExpectContinueCapture = ExpectContinueCapture()

    @Test
    fun retriesDisabledDoesNotRetryAndRetriesClampAtTenAttempts() {
        var seen = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen++
                return MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
            }
        }
        val url = server.url("/dav/").toString()
        val noRetry = WebDavClient(url, "u", "p")
        val failed = noRetry.head("a.bin") as HeadResult.Failed
        assertEquals(429, failed.code)
        assertEquals(1, seen)

        val capped = WebDavClient(url, "u", "p", retries = 99)
        val retriesField = WebDavClient::class.java.getDeclaredField("effectiveRetries")
        retriesField.isAccessible = true
        assertEquals(10, retriesField.get(capped))
        val stillFailed = capped.head("a.bin") as HeadResult.Failed
        assertEquals(429, stillFailed.code)
        assertEquals(11, seen)
        assertEquals(11, server.requestCount)
    }

    @Test
    fun retryInterceptorHonorsDeltaAndHttpDateRetryAfterWithoutLongSleep() {
        val url = server.url("/dav/").toString()
        val client = WebDavClient(url, "u", "p", retries = 2)
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "3"))
        assertEquals(HeadResult.Size(3), client.head("a.bin"))
        repeat(2) { assertEquals("HEAD", takeRequest().method) }

        // Past HTTP-date means retry immediately (no 2s sleep).
        val started = System.currentTimeMillis()
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", httpDate(0L)))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "4"))
        assertEquals(HeadResult.Size(4), client.head("b.bin"))
        val elapsed = System.currentTimeMillis() - started
        assertTrue("past HTTP-date Retry-After slept ${elapsed}ms", elapsed < 1_000L)
        assertEquals(4, server.requestCount)
    }

    // ---- DAV-10 Retry-After, status mapping and 207 handling -----------------

    @Test
    fun retryAfterParserHandlesSecondsHttpDatesInvalidAndCap() {
        val now = 1_700_000_000_000L
        assertEquals(120L, RetryAfter.parseSeconds("120", now))
        assertEquals(0L, RetryAfter.parseSeconds("0", now))
        assertEquals(0L, RetryAfter.parseSeconds(" 0 ", now))
        assertEquals(RetryAfter.MAX_SECONDS, RetryAfter.parseSeconds("999999999999999999999", now))
        assertEquals(90L, RetryAfter.parseSeconds(httpDate(now + 90_000L), now))
        assertEquals(0L, RetryAfter.parseSeconds(httpDate(now - 10_000L), now))
        assertEquals(RetryAfter.MAX_SECONDS, RetryAfter.parseSeconds(httpDate(now + 10_000_000L), now))
        assertNull(RetryAfter.parseSeconds("-5", now))
        assertNull(RetryAfter.parseSeconds("not-a-date", now))
        assertNull(RetryAfter.parseSeconds("12x", now))
        assertNull(RetryAfter.parseSeconds("", now))
        assertNull(RetryAfter.parseSeconds(null, now))
    }

    @Test
    fun statusMappingExplains413423424507And429WithHttpDateRetryAfter() {
        // This test maps status messages only; disable the global 429 cooldown
        // so the later requests after a far-future Retry-After do not wait.
        val client = WebDavClient(
            server.url("/dav/").toString(), "u", "p", globalBackoffMaxSeconds = 0,
        )
        val body = "x".toRequestBody(null)
        val future = httpDate(System.currentTimeMillis() + 60_000L)

        server.enqueue(MockResponse().setResponseCode(413))
        var e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        var mapped = e as HttpStatusException
        assertEquals(413, mapped.code)
        assertTrue(mapped.message!!.contains("upload too large (413)"))
        assertNull(mapped.retryAfterSeconds)
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(423))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertEquals(423, mapped.code)
        assertTrue(mapped.message!!.contains("locked"))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(424))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertEquals(424, mapped.code)
        assertTrue(mapped.message!!.contains("failed dependency (424)"))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(507))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertEquals(507, mapped.code)
        assertTrue(mapped.message!!.contains("insufficient storage (507)"))
        assertTrue(mapped.message!!.contains("quota"))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", future))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertEquals(429, mapped.code)
        assertNotNull(mapped.retryAfterSeconds)
        assertTrue(mapped.retryAfterSeconds!! in 50L..60L)
        assertTrue(mapped.message!!.contains("rate limited (429)"))
        assertTrue(mapped.message!!.contains("retry after"))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", httpDate(0L)))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertEquals(0L, mapped.retryAfterSeconds)
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "garbage"))
        e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
        mapped = e as HttpStatusException
        assertNull(mapped.retryAfterSeconds)
        takeRequest()
        assertEquals(7, server.requestCount)
    }

    @Test
    fun statusMappingExplainsNewTimeoutPreconditionAndGatewayStatuses() {
        val client = WebDavClient(
            baseUrl = server.url("/dav/").toString(),
            username = "u",
            password = "p",
            http = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            globalBackoffMaxSeconds = 0,
        )
        val body = "x".toRequestBody(null)
        val expected = listOf(
            408 to "timed out (408)",
            412 to "precondition failed (412)",
            500 to "HTTP 500",
            502 to "HTTP 502",
            504 to "HTTP 504",
            503 to "server unavailable",
        )
        for ((code, fragment) in expected) {
            server.enqueue(MockResponse().setResponseCode(code))
            val e = assertThrows(IOException::class.java) { client.put("a.txt", body) }
            val mapped = e as HttpStatusException
            assertEquals(code, mapped.code)
            assertTrue("$code message: ${mapped.message}", mapped.message!!.contains(fragment))
            assertFalse("$code must not leak response body", mapped.message!!.contains("secret-body"))
            takeRequest()
        }
    }

    @Test
    fun requestRetryCountTracksClientRetriesPerOperation() {
        val client = WebDavClient(
            server.url("/dav/").toString(),
            "u",
            "p",
            retries = 2,
            globalBackoffMaxSeconds = 0L,
        )
        assertEquals(0L, client.requestRetryCount())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        val failed = assertThrows(IOException::class.java) { client.openGet("a.txt") }
        assertEquals(429, (failed as HttpStatusException).code)
        assertEquals(2, server.requestCount)
        assertEquals(1L, client.requestRetryCount())
        takeRequest()
        takeRequest()

        // Successful operation after a retry adds exactly one more (502 is
        // retried by our interceptor; 503 Retry-After:0 is retried by OkHttp
        // internally before the application interceptor sees it).
        server.enqueue(MockResponse().setResponseCode(502).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val body = client.openGet("b.txt")
        assertEquals("ok", body.string())
        assertEquals(4, server.requestCount)
        assertEquals(2L, client.requestRetryCount())
        takeRequest()
        takeRequest()
    }

    @Test
    fun digestAuthReplayIncrementsRequestRetryCount() {
        val client = WebDavClient(
            server.url("/dav/").toString(),
            "alice",
            "s3cret",
            auth = WebDavAuth.DIGEST,
        )
        assertEquals(0L, client.requestRetryCount())
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader(
                    "WWW-Authenticate",
                    "Digest realm=\"dav\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5, opaque=\"op\"",
                ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val body = client.openGet("a.txt")
        assertEquals("ok", body.string())
        assertEquals(2, server.requestCount)
        assertEquals(1L, client.requestRetryCount())
        val first = takeRequest()
        val second = takeRequest()
        assertNull(first.getHeader("Authorization"))
        assertTrue(second.getHeader("Authorization")?.startsWith("Digest ") == true)
    }

    @Test
    fun moveRemoteParses207AllSuccessAndReportsPerResourceFailures() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "204 No Content"),
                statusResponse("/dav/dest/a.txt", "201 Created"),
            ),
        )
        assertTrue(client.moveRemote("a.txt", "dest/a.txt"))
        assertEquals("MOVE", takeRequest().method)

        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "204 No Content"),
                statusResponse("/dav/dest/a.txt", "423 Locked"),
                statusResponse("/dav/dest/other.txt", "424 Failed Dependency"),
            ),
        )
        val e = assertThrows(IOException::class.java) { client.moveRemote("a.txt", "dest/a.txt") }
        val msg = e.message!!
        assertTrue(msg.contains("MOVE a.txt"))
        assertTrue(msg.contains("partial failure (207)"))
        assertTrue(msg.contains("/dav/dest/a.txt: HTTP 423 Locked"))
        assertTrue(msg.contains("/dav/dest/other.txt: HTTP 424 Failed Dependency"))
        takeRequest()

        // Propstat-only failure is also surfaced.
        server.enqueue(
            multistatus(
                "<d:response><d:href>/dav/c.txt</d:href>" +
                    "<d:propstat><d:prop/><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat></d:response>",
            ),
        )
        val propstat = assertThrows(IOException::class.java) { client.moveRemote("c.txt", "d.txt") }
        assertTrue(propstat.message!!.contains("/dav/c.txt: HTTP 403 Forbidden"))
        takeRequest()

        server.enqueue(xml("<html>broken</html>"))
        val malformed = assertThrows(IOException::class.java) { client.moveRemote("c.txt", "d.txt") }
        assertTrue(malformed.message!!.contains("MOVE c.txt"))
        assertTrue(malformed.message!!.contains("HTTP 207"))
        takeRequest()
        assertEquals(4, server.requestCount)
    }

    @Test
    fun deleteAndPutParse207AndSurfaceFailures() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")

        server.enqueue(multistatus(statusResponse("/dav/a.txt", "204 No Content")))
        client.delete("a.txt")
        takeRequest()

        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "204 No Content"),
                statusResponse("/dav/b.txt", "423 Locked"),
            ),
        )
        val deleteError = assertThrows(IOException::class.java) { client.delete("a.txt") }
        assertTrue(deleteError.message!!.contains("DELETE a.txt"))
        assertTrue(deleteError.message!!.contains("/dav/b.txt: HTTP 423 Locked"))
        takeRequest()

        server.enqueue(multistatus(statusResponse("/dav/a.txt", "201 Created")))
        client.put("a.txt", "ok".toRequestBody(null))
        takeRequest()

        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "507 Insufficient Storage"),
            ),
        )
        val putError = assertThrows(IOException::class.java) {
            client.put("a.txt", "too big".toRequestBody(null))
        }
        assertTrue(putError.message!!.contains("PUT a.txt"))
        assertTrue(putError.message!!.contains("/dav/a.txt: HTTP 507 Insufficient Storage"))
        takeRequest()

        server.enqueue(multistatus(statusResponse("/dav/a.txt", "204 No Content")))
        assertTrue(client.putReplace("a.txt", "new".toRequestBody(null), null))
        takeRequest()

        server.enqueue(
            multistatus(statusResponse("/dav/a.txt", "423 Locked")),
        )
        val replaceError = assertThrows(IOException::class.java) {
            client.putReplace("a.txt", "new".toRequestBody(null), null)
        }
        assertTrue(replaceError.message!!.contains("PUT a.txt"))
        assertTrue(replaceError.message!!.contains("HTTP 423"))
        takeRequest()
        assertEquals(6, server.requestCount)
    }

    // ---- DAV-12 URL/Unicode round trips through client -----------------------

    @Test
    fun riskyUnicodeNamesEncodeExactlyOnceAcrossClientMethods() {
        val encodedBase = WebDavPaths.joinUrl(server.url("/").toString(), "dav/José")
        val client = WebDavClient("$encodedBase/", "u", "p")
        val origin = server.url("/").toString().trimEnd('/')

        repeat(3) { server.enqueue(MockResponse().setResponseCode(201)) }
        client.ensureCollection("rïses/😀 + #%?&/trail ")
        assertEquals("/dav/Jos%C3%A9/r%C3%AFses/", takeRequest().path)
        assertEquals("/dav/Jos%C3%A9/r%C3%AFses/%F0%9F%98%80%20%2B%20%23%25%3F%26/", takeRequest().path)
        assertEquals("/dav/Jos%C3%A9/r%C3%AFses/%F0%9F%98%80%20%2B%20%23%25%3F%26/trail%20/", takeRequest().path)

        server.enqueue(MockResponse().setResponseCode(201))
        client.put("rïses/a b+%20#?.txt", "data".toRequestBody(null))
        val putReq = takeRequest()
        assertEquals(
            "/dav/Jos%C3%A9/r%C3%AFses/a%20b%2B%2520%23%3F.txt",
            putReq.path,
        )
        assertEquals("PUT", putReq.method)

        server.enqueue(MockResponse().setResponseCode(200).setBody("content"))
        client.openGet("rïses/a b+%20#?.txt").use { assertEquals("content", it.string()) }
        val getReq = takeRequest()
        assertEquals(
            "/dav/Jos%C3%A9/r%C3%AFses/a%20b%2B%2520%23%3F.txt",
            getReq.path,
        )
        assertEquals("GET", getReq.method)

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.moveRemote("/src//a+b.txt", "dst/trail .txt", "\"e1\""))
        val moveReq = takeRequest()
        assertEquals("MOVE", moveReq.method)
        assertEquals("/dav/Jos%C3%A9/src/a%2Bb.txt", moveReq.path)
        assertEquals(
            "$origin/dav/Jos%C3%A9/dst/trail%20.txt",
            moveReq.getHeader("Destination"),
        )

        server.enqueue(
            multistatus(
                "<d:response><d:href>/dav/Jos%C3%A9/caf%C3%A9.txt</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>1</d:getcontentlength>" +
                    "<d:getetag>\"nfc\"</d:getetag></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
            ),
        )
        assertEquals("\"nfc\"", client.stat("café.txt")?.etag)
        assertEquals("/dav/Jos%C3%A9/caf%C3%A9.txt", takeRequest().path)

        server.enqueue(
            multistatus(
                "<d:response><d:href>/dav/Jos%C3%A9/cafe%CC%81.txt</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>1</d:getcontentlength>" +
                    "<d:getetag>\"nfd\"</d:getetag></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
            ),
        )
        assertEquals("\"nfd\"", client.stat("cafe\u0301.txt")?.etag)
        assertEquals("/dav/Jos%C3%A9/cafe%CC%81.txt", takeRequest().path)

        assertEquals("/dav/José/Photos/😀.jpg", client.decodedServerPath("Photos/😀.jpg"))
        assertEquals(8, server.requestCount)
    }

    // ---- DAV-10 conditional mutation, COPY and global 429 backoff -----------

    @Test
    fun copyRemoteSendsDestinationOverwriteAndMapsStatuses() {
        val base = server.url("/dav/").toString().trimEnd('/')
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        val body = "x".toRequestBody(null)

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.copyRemote("a b.txt", "copy/c d.txt"))
        val first = takeRequest()
        assertEquals("COPY", first.method)
        assertEquals("/dav/a%20b.txt", first.path)
        assertEquals("$base/copy/c%20d.txt", first.getHeader("Destination"))
        assertEquals("F", first.getHeader("Overwrite"))
        assertNull(first.getHeader("If-Match"))
        assertNull(first.getHeader("If-Unmodified-Since"))
        assertNull(first.getHeader("If"))
        assertEquals("identity", first.getHeader("Accept-Encoding"))
        assertTrue(first.getHeader("Authorization")!!.startsWith("Basic "))

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.copy("x.txt", "y.txt", overwrite = true))
        val overwrite = takeRequest()
        assertEquals("T", overwrite.getHeader("Overwrite"))
        assertEquals("$base/y.txt", overwrite.getHeader("Destination"))

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.copyRemote("x.txt", "y.txt"))
        assertEquals("F", takeRequest().getHeader("Overwrite"))

        server.enqueue(MockResponse().setResponseCode(412))
        assertFalse(client.copyRemote("a.txt", "b.txt"))
        takeRequest()
        server.enqueue(MockResponse().setResponseCode(409))
        assertFalse(client.copyRemote("a.txt", "b.txt"))
        takeRequest()

        for ((code, snippet) in listOf(
            423 to "locked",
            424 to "failed dependency",
            507 to "insufficient storage",
        )) {
            server.enqueue(MockResponse().setResponseCode(code))
            val e = assertThrows(IOException::class.java) {
                client.copyRemote("a.txt", "b.txt")
            }
            assertTrue(e is HttpStatusException)
            assertEquals(code, (e as HttpStatusException).code)
            assertTrue("code $code message: ${e.message}", e.message!!.contains(snippet))
            takeRequest()
        }

        server.enqueue(MockResponse().setResponseCode(200))
        val notCopy = assertThrows(IOException::class.java) {
            client.copyRemote("a.txt", "b.txt")
        }
        assertTrue(notCopy.message!!.contains("COPY"))
        assertTrue(notCopy.message!!.contains("HTTP 200"))
        takeRequest()

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other"))
        val redirect = assertThrows(IOException::class.java) {
            client.copyRemote("a.txt", "b.txt")
        }
        assertTrue(redirect.message!!.contains("302"))
        assertEquals("COPY", takeRequest().method)
        assertEquals(10, server.requestCount)
    }

    @Test
    fun copyRemote207MultiStatusStrictOutcomeAndCappedDetail() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")

        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "204 No Content"),
                statusResponse("/dav/b.txt", "201 Created"),
            ),
        )
        assertTrue(client.copyRemote("a.txt", "b.txt"))
        assertEquals("COPY", takeRequest().method)

        server.enqueue(
            multistatus(
                statusResponse("/dav/a.txt", "204 No Content"),
                statusResponse("/dav/dest.txt", "423 Locked"),
                statusResponse("/dav/other.txt", "424 Failed Dependency"),
            ),
        )
        val mixed = assertThrows(IOException::class.java) { client.copyRemote("a.txt", "dest.txt") }
        assertTrue(mixed.message!!.contains("COPY a.txt"))
        assertTrue(mixed.message!!.contains("partial failure (207)"))
        assertTrue(mixed.message!!.contains("/dav/dest.txt: HTTP 423 Locked"))
        assertTrue(mixed.message!!.contains("/dav/other.txt: HTTP 424 Failed Dependency"))
        takeRequest()

        server.enqueue(xml("<html>broken</html>"))
        val malformed = assertThrows(IOException::class.java) { client.copyRemote("a.txt", "b.txt") }
        assertTrue(malformed.message!!.contains("COPY a.txt"))
        assertTrue(malformed.message!!.contains("HTTP 207"))
        takeRequest()

        server.enqueue(xml("""<d:multistatus xmlns:d="DAV:"/>"""))
        val empty = assertThrows(IOException::class.java) { client.copyRemote("a.txt", "b.txt") }
        assertTrue(empty.message!!.contains("no resource statuses"))
        takeRequest()

        val failures = (1..12).joinToString("") { index ->
            statusResponse("/dav/f$index.txt", "423 Locked " + "r".repeat(300))
        }
        server.enqueue(xml("""<d:multistatus xmlns:d="DAV:">$failures</d:multistatus>"""))
        val capped = assertThrows(IOException::class.java) { client.copyRemote("a.txt", "b.txt") }
        val msg = capped.message!!
        assertTrue(msg.contains("COPY a.txt"))
        assertTrue(msg.contains("more failure(s)"))
        assertTrue(
            "message too long: ${msg.length}",
            msg.length <= WebDavClient.MAX_MULTISTATUS_DETAIL_CHARS + 200,
        )
        takeRequest()
        assertEquals(5, server.requestCount)
    }

    @Test
    fun conditionalMutationHeadersUseIfUnmodifiedSinceAndRespectPrecedence() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        val dateMs = 784111777000L
        val gmt = "Sun, 06 Nov 1994 08:49:37 GMT"
        val body = "new".toRequestBody(null)
        val lock = "opaquelocktoken:tok-1"
        val ifValue = IfHeader.build(null, listOf(Condition.lockToken(lock)))

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.putReplaceConditional("a.txt", body, null, dateMs, null))
        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals(gmt, put.getHeader("If-Unmodified-Since"))
        assertNull(put.getHeader("If-Match"))
        assertNull(put.getHeader("If"))

        server.enqueue(MockResponse().setResponseCode(412))
        assertFalse(client.deleteRemoteConditional("a.txt", null, dateMs, null))
        val del = takeRequest()
        assertEquals("DELETE", del.method)
        assertEquals(gmt, del.getHeader("If-Unmodified-Since"))

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.moveRemoteConditional("a.txt", "b.txt", null, dateMs, null))
        val move = takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals(gmt, move.getHeader("If-Unmodified-Since"))
        assertEquals("F", move.getHeader("Overwrite"))

        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.copyRemote("a.txt", "c.txt", false, null, dateMs, ifValue))
        val copy = takeRequest()
        assertEquals("COPY", copy.method)
        assertEquals(gmt, copy.getHeader("If-Unmodified-Since"))
        assertEquals("(<$lock>)", copy.getHeader("If"))
        assertEquals("F", copy.getHeader("Overwrite"))

        // If-Match takes precedence over If-Unmodified-Since; the WebDAV If
        // header is still sent alongside it.
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(
            client.putReplaceConditional("a.txt", body, "\"e1\"", dateMs, ifValue),
        )
        val precedence = takeRequest()
        assertEquals("\"e1\"", precedence.getHeader("If-Match"))
        assertNull(precedence.getHeader("If-Unmodified-Since"))
        assertEquals("(<$lock>)", precedence.getHeader("If"))

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.deleteRemoteConditional("a.txt", "\"e2\"", dateMs, ifValue))
        val deletePrecedence = takeRequest()
        assertEquals("\"e2\"", deletePrecedence.getHeader("If-Match"))
        assertNull(deletePrecedence.getHeader("If-Unmodified-Since"))
        assertEquals("(<$lock>)", deletePrecedence.getHeader("If"))
        assertEquals(6, server.requestCount)
    }

    @Test
    fun invalidConditionalInputsAreRejectedBeforeAnyNetworkRequest() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        val body = "x".toRequestBody(null)
        val invalidIfValues = listOf(
            "(\"e1\")\r\nX-Evil: 1",
            "(\"e1\")\n",
            "bad",
            "",
            "(<opaquelocktoken:has space>)",
        )
        for (bad in invalidIfValues) {
            val put = assertThrows(IOException::class.java) {
                client.putReplaceConditional("a.txt", body, null, null, bad)
            }
            assertTrue("put If($bad): ${put.message}", put.message!!.contains("If"))
            val del = assertThrows(IOException::class.java) {
                client.deleteRemoteConditional("a.txt", null, null, bad)
            }
            assertTrue("delete If($bad): ${del.message}", del.message!!.contains("If"))
            val move = assertThrows(IOException::class.java) {
                client.moveRemoteConditional("a.txt", "b.txt", null, null, bad)
            }
            assertTrue("move If($bad): ${move.message}", move.message!!.contains("If"))
            val copy = assertThrows(IOException::class.java) {
                client.copyRemote("a.txt", "b.txt", false, null, null, bad)
            }
            assertTrue("copy If($bad): ${copy.message}", copy.message!!.contains("If"))
        }
        for (badDate in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            val put = assertThrows(IOException::class.java) {
                client.putReplaceConditional("a.txt", body, null, badDate, null)
            }
            assertTrue(put.message!!.contains("If-Unmodified-Since"))
            // Invalid date is rejected even when If-Match would take precedence.
            val precedence = assertThrows(IOException::class.java) {
                client.putReplaceConditional("a.txt", body, "\"e1\"", badDate, null)
            }
            assertTrue(precedence.message!!.contains("If-Unmodified-Since"))
            val del = assertThrows(IOException::class.java) {
                client.deleteRemoteConditional("a.txt", null, badDate, null)
            }
            assertTrue(del.message!!.contains("If-Unmodified-Since"))
            val move = assertThrows(IOException::class.java) {
                client.moveRemoteConditional("a.txt", "b.txt", null, badDate, null)
            }
            assertTrue(move.message!!.contains("If-Unmodified-Since"))
            val copy = assertThrows(IOException::class.java) {
                client.copyRemote("a.txt", "b.txt", false, null, badDate, null)
            }
            assertTrue(copy.message!!.contains("If-Unmodified-Since"))
        }
        // Invalid If-Match values still reject before network too.
        val ifMatch = assertThrows(IOException::class.java) {
            client.copyRemote("a.txt", "b.txt", false, "bad", null, null)
        }
        assertTrue(ifMatch.message!!.contains("If-Match"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun global429BackoffWaitsForSubsequentRequestsWithCapDefaultAndHttpDate() {
        val url = server.url("/dav/").toString()

        // Delta-seconds Retry-After capped by globalBackoffMaxSeconds.
        var now = 1_700_000_000_000L
        val sleeps = mutableListOf<Long>()
        val client = WebDavClient(
            url, "u", "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { now },
            backoffWallClockMs = { now },
            backoffSleepMs = { ms -> sleeps += ms; now += ms },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        assertEquals(429, (client.head("a.bin") as HeadResult.Failed).code)
        assertTrue(sleeps.isEmpty())
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "3"))
        val before = now
        assertEquals(HeadResult.Size(3), client.head("b.bin"))
        assertEquals(5_000L, sleeps.sum())
        assertTrue(sleeps.all { it <= com.webdavsync.sync.RetryAfterTracker.WAIT_CHUNK_MS })
        assertEquals(before + 5_000L, now)
        assertEquals(2, server.requestCount)
        takeRequest()
        takeRequest()

        // Missing Retry-After uses the bounded default (1s).
        var now2 = 1_700_000_000_000L
        val sleeps2 = mutableListOf<Long>()
        val client2 = WebDavClient(
            url, "u", "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { now2 },
            backoffWallClockMs = { now2 },
            backoffSleepMs = { ms -> sleeps2 += ms; now2 += ms },
        )
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(429, (client2.head("c.bin") as HeadResult.Failed).code)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "4"))
        assertEquals(HeadResult.Size(4), client2.head("d.bin"))
        assertEquals(1_000L, sleeps2.sum())
        assertTrue(sleeps2.all { it <= com.webdavsync.sync.RetryAfterTracker.WAIT_CHUNK_MS })
        takeRequest()
        takeRequest()

        // Future HTTP-date Retry-After is honoured up to the cap.
        var now3 = 1_700_000_000_000L
        val sleeps3 = mutableListOf<Long>()
        val client3 = WebDavClient(
            url, "u", "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { now3 },
            backoffWallClockMs = { now3 },
            backoffSleepMs = { ms -> sleeps3 += ms; now3 += ms },
        )
        server.enqueue(
            MockResponse().setResponseCode(429)
                .setHeader("Retry-After", HttpDates.formatGmt(now3 + 10_000L)!!),
        )
        assertEquals(429, (client3.head("e.bin") as HeadResult.Failed).code)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "5"))
        assertEquals(HeadResult.Size(5), client3.head("f.bin"))
        assertEquals(5_000L, sleeps3.sum())
        assertTrue(sleeps3.all { it <= com.webdavsync.sync.RetryAfterTracker.WAIT_CHUNK_MS })
        takeRequest()
        takeRequest()
        assertEquals(6, server.requestCount)
    }

    @Test
    fun global429BackoffPastDateIsImmediateAndCooldownIsPerClient() {
        val url = server.url("/dav/").toString()
        var now = 1_700_000_000_000L
        val sleeps = mutableListOf<Long>()
        val client = WebDavClient(
            url, "u", "p",
            backoffClockMs = { now },
            backoffWallClockMs = { now },
            backoffSleepMs = { ms -> sleeps += ms; now += ms },
        )
        server.enqueue(
            MockResponse().setResponseCode(429)
                .setHeader("Retry-After", HttpDates.formatGmt(now - 10_000L)!!),
        )
        assertEquals(429, (client.head("a.bin") as HeadResult.Failed).code)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "6"))
        assertEquals(HeadResult.Size(6), client.head("b.bin"))
        assertTrue(sleeps.isEmpty())
        takeRequest()
        takeRequest()

        // A 429 on one client does not start a cooldown on another client.
        val sleepsA = mutableListOf<Long>()
        val sleepsB = mutableListOf<Long>()
        var clockA = 1_700_000_000_000L
        var clockB = 1_700_000_000_000L
        val clientA = WebDavClient(
            url, "u", "p",
            backoffClockMs = { clockA },
            backoffWallClockMs = { clockA },
            backoffSleepMs = { ms -> sleepsA += ms; clockA += ms },
        )
        val clientB = WebDavClient(
            url, "u", "p",
            backoffClockMs = { clockB },
            backoffWallClockMs = { clockB },
            backoffSleepMs = { ms -> sleepsB += ms; clockB += ms },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        assertEquals(429, (clientA.head("c.bin") as HeadResult.Failed).code)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "7"))
        assertEquals(HeadResult.Size(7), clientB.head("d.bin"))
        assertTrue(sleepsA.isEmpty())
        assertTrue(sleepsB.isEmpty())
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "8"))
        assertEquals(HeadResult.Size(8), clientA.head("e.bin"))
        assertEquals(30_000L, sleepsA.sum())
        assertTrue(sleepsA.all { it <= com.webdavsync.sync.RetryAfterTracker.WAIT_CHUNK_MS })
        takeRequest()
        takeRequest()
        takeRequest()
        assertEquals(5, server.requestCount)
    }

    @Test
    fun copyRemoteEncodesBasePathUnicodeTraversalRootAndDoubleSlashDestination() {
        val origin = server.url("/").toString().trimEnd('/')
        val encodedBase = WebDavPaths.joinUrl(origin, "dav/José")
        val baseClient = WebDavClient("$encodedBase/", "u", "p")
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(
            baseClient.copyRemote(
                "src/../a b+file.txt",
                "dest//café/../😀 file.txt",
            ),
        )
        val req = takeRequest()
        assertEquals("COPY", req.method)
        assertEquals("/dav/Jos%C3%A9/src/a%20b%2Bfile.txt", req.path)
        assertEquals(
            "$origin/dav/Jos%C3%A9/dest/caf%C3%A9/%F0%9F%98%80%20file.txt",
            req.getHeader("Destination"),
        )
        assertEquals("F", req.getHeader("Overwrite"))

        val rootClient = WebDavClient(server.url("/").toString(), "u", "p")
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(
            rootClient.copyRemote(
                "//root//./a😀.txt",
                "//folder//../b c.txt",
                overwrite = true,
            ),
        )
        val rootReq = takeRequest()
        assertEquals("/root/a%F0%9F%98%80.txt", rootReq.path)
        assertEquals("$origin/folder/b%20c.txt", rootReq.getHeader("Destination"))
        assertEquals("T", rootReq.getHeader("Overwrite"))

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(rootClient.copyRemote("b c.txt", "/"))
        val destRoot = takeRequest()
        assertEquals("/b%20c.txt", destRoot.path)
        assertEquals(origin, destRoot.getHeader("Destination"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun conditionalPutWithExpect417RetriesOnceWithoutExpectKeepingConditions() {
        val raw = ConditionalExpect417Server()
        try {
            val client = WebDavClient(
                raw.baseUrl,
                "u", "p",
                expectContinue = true,
                connectTimeoutSeconds = 5,
                readTimeoutSeconds = 5,
            )
            val lockToken = "opaquelocktoken:cond-1"
            val ifValue = IfHeader.build(null, listOf(Condition.lockToken(lockToken)))
            assertTrue(
                client.putReplaceConditional(
                    "a b.txt",
                    "hello".toRequestBody("text/plain".toMediaType()),
                    "\"e1\"",
                    null,
                    ifValue,
                ),
            )
            val requests = raw.awaitRequests(2)
            assertEquals(2, requests.size)
            assertEquals("PUT", requests[0].method)
            assertEquals("/dav/a%20b.txt", requests[0].path)
            assertEquals("100-continue", requests[0].headers["expect"])
            assertEquals("\"e1\"", requests[0].headers["if-match"])
            assertEquals("(<$lockToken>)", requests[0].headers["if"])
            assertNull(requests[1].headers["expect"])
            assertEquals("PUT", requests[1].method)
            assertEquals("/dav/a%20b.txt", requests[1].path)
            assertEquals("\"e1\"", requests[1].headers["if-match"])
            assertEquals("(<$lockToken>)", requests[1].headers["if"])
            assertEquals("hello", requests[1].body)
            assertEquals(0, raw.firstConnectionBodyBytes)
            assertEquals(1L, client.requestRetryCount())
        } finally {
            raw.close()
        }
    }

    @Test
    fun copyIsNotRetriedEvenWhenRetriesConfigured() {
        val retrying = WebDavClient(
            server.url("/dav/").toString(),
            "u", "p",
            retries = 3,
            globalBackoffMaxSeconds = 0L,
        )
        server.enqueue(MockResponse().setResponseCode(503))
        val transient = assertThrows(IOException::class.java) {
            retrying.copyRemote("a.txt", "b.txt")
        }
        assertEquals(503, (transient as HttpStatusException).code)
        assertEquals(1, server.requestCount)
        assertEquals("COPY", takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        val limited = assertThrows(IOException::class.java) {
            retrying.copyRemote("a.txt", "b.txt")
        }
        assertEquals(429, (limited as HttpStatusException).code)
        assertEquals(2, server.requestCount)
        assertEquals("COPY", takeRequest().method)
    }

    @Test
    fun global429CooldownCallCancelIsPrompt() {
        val entered = CountDownLatch(1)
        val client = WebDavClient(
            server.url("/dav/").toString(), "u", "p",
            globalBackoffMaxSeconds = 30L,
            backoffSleepMs = { ms ->
                entered.countDown()
                Thread.sleep(ms)
            },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        assertEquals(429, (client.head("a.bin") as HeadResult.Failed).code)
        assertEquals(1, server.requestCount)
        val call = okHttpOf(client).newCall(
            okhttp3.Request.Builder().url(server.url("/dav/b.bin")).build(),
        )
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val thread = Thread {
            try {
                call.execute().use { }
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                done.countDown()
            }
        }.also { it.start() }
        assertTrue("cooldown wait did not start", entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        call.cancel()
        assertTrue("call cancel blocked in cooldown", done.await(2, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue("cancel latency ${elapsedMs}ms", elapsedMs < 1_500L)
        val error = failure.get()
        assertTrue("expected IOException, got $error", error is IOException)
        assertTrue(
            "expected canceled message, got ${error?.message}",
            error!!.message!!.contains("Canceled", ignoreCase = true),
        )
        assertEquals(1, server.requestCount)
        takeRequest()
    }

    @Test
    fun clientConfigGlobalBackoffMaxSecondsIsWired() {
        val config = WebDavClientConfig(
            baseUrl = server.url("/dav/").toString(),
            username = "u",
            password = "p",
            maxRequestAttempts = 1,
            globalBackoffMaxSeconds = 0L,
        )
        assertEquals(0L, config.globalBackoffMaxSeconds)
        val client = config.create()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        assertEquals(429, (client.head("a.bin") as HeadResult.Failed).code)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "2"))
        val start = System.nanoTime()
        assertEquals(HeadResult.Size(2), client.head("b.bin"))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue("cooldown not disabled via config: ${elapsedMs}ms", elapsedMs < 1_000L)
        assertEquals(2, server.requestCount)
        takeRequest()
        takeRequest()
    }

    @Test
    fun rootPrefixMultipleSlashesAndLongNamesEncodeOnce() {
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        server.enqueue(MockResponse().setResponseCode(201))
        val longName = "x".repeat(250) + " 😀.txt"
        client.put("//dir///$longName", "data".toRequestBody(null))
        val req = takeRequest()
        assertEquals("/dav/dir/" + "x".repeat(250) + "%20%F0%9F%98%80.txt", req.path)
        assertFalse(req.path!!.contains("%25"))
        assertFalse(req.path!!.contains("//"))
    }

    private data class CapturedConditionalPut(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private class ConditionalExpect417Server : java.io.Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val requests = CopyOnWriteArrayList<CapturedConditionalPut>()
        @Volatile
        private var closed = false
        @Volatile
        var firstConnectionBodyBytes: Int = 0
            private set
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}/dav/"
        private val thread = Thread {
            while (!closed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                try {
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().buffered()
                    val headerText = readHeaders(input) ?: continue
                    val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                    val requestLine = lines.first().split(" ")
                    val headers = lines.drop(1).mapNotNull { line ->
                        val colon = line.indexOf(':')
                        if (colon < 0) {
                            null
                        } else {
                            line.substring(0, colon).trim().lowercase(Locale.US) to
                                line.substring(colon + 1).trim()
                        }
                    }.toMap()
                    val requestIndex = requests.size
                    if (requestIndex == 0) {
                        socket.soTimeout = 150
                        val captured = ByteArrayOutputStream()
                        try {
                            val first = input.read()
                            if (first >= 0) {
                                captured.write(first)
                                while (true) {
                                    val available = input.available()
                                    if (available > 0) {
                                        val buf = ByteArray(available)
                                        val n = input.read(buf, 0, available)
                                        if (n <= 0) break
                                        captured.write(buf, 0, n)
                                    } else {
                                        val b = input.read()
                                        if (b < 0) break
                                        captured.write(b)
                                    }
                                }
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // Expected: no body before 100 Continue/417.
                        }
                        socket.soTimeout = 5_000
                        firstConnectionBodyBytes = captured.size()
                        requests += CapturedConditionalPut(
                            requestLine[0], requestLine[1], headers, "",
                        )
                        socket.getOutputStream().write(
                            ("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                        )
                        socket.getOutputStream().flush()
                        continue
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = if (length > 0) {
                        input.readNBytes(length).toString(Charsets.UTF_8)
                    } else {
                        ""
                    }
                    requests += CapturedConditionalPut(
                        requestLine[0], requestLine[1], headers, body,
                    )
                    socket.getOutputStream().write(
                        "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    socket.getOutputStream().flush()
                } catch (_: Exception) {
                    // Keep serving.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }.also { it.isDaemon = true; it.start() }

        fun awaitRequests(count: Int): List<CapturedConditionalPut> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (requests.size < count && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("expected $count requests, got ${requests.size}", requests.size >= count)
            return requests.toList()
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }

        private fun readHeaders(input: java.io.BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            var state = 0
            while (state < 4) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                out.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
            }
            return out.toString("ISO-8859-1")
        }
    }

}
