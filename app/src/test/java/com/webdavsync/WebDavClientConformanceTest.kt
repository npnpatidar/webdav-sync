package com.webdavsync

import com.webdavsync.sync.Checksum
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.DavConditional
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.IfHeader
import com.webdavsync.sync.PutResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavPaths
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * QA-03 MockWebServer protocol conformance for existing DAV features through
 * real [WebDavClient] / RemoteApi paths:
 * - RFC 4918 `If`/ETag conditional headers, COPY/MOVE/DELETE/PUT statuses,
 *   207 Multi-Status success/failure parsing, header-injection rejection and
 *   encoded Destination/base-path handling.
 * - DAV-08 quota preflight `fetchQuota` exact non-mutating request.
 * - DAV-09 `Want-Digest` gating and `Digest`/listing checksum parsing.
 * - DAV-01 capability probe exact OPTIONS/PROPFIND requests and gating.
 */
class WebDavClientConformanceTest {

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

    private fun client(basePath: String = "/dav/"): WebDavClient =
        WebDavClient(server.url(basePath).toString(), "alice", "s3cret")

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(2, TimeUnit.SECONDS) ?: error("timed out waiting for request")

    private fun xml(body: String) = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(body)

    private fun multistatus(vararg entries: String) =
        xml("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">${entries.joinToString("")}</d:multistatus>""")

    private fun responseWithStatus(href: String, status: String) =
        """<d:response><d:href>$href</d:href><d:status>HTTP/1.1 $status</d:status></d:response>"""

    private fun rootMultistatus(props: String, href: String = "/dav/"): MockResponse =
        xml(
            """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response>""" +
                "<d:href>$href</d:href><d:propstat><d:prop>$props</d:prop>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
        )

    private fun digestHex(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

    private fun digestBase64(algorithm: String, bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance(algorithm).digest(bytes))

    // ------------------------------------------------------------------
    // RFC 4918 If header / conditional mutations / special ETags
    // ------------------------------------------------------------------

    @Test
    fun rfc4918ConditionalIfExamplesAndEntityTagStrictness() {
        val client = client()

        // RFC 4918 §10.4.9 Example - Tagged List If Header in COPY, adapted
        // to RFC 9110 §8.8.3 etagc (spaces are forbidden in modern entity-tags;
        // the literal RFC 4918 example cites RFC 2616 quoted-string and is
        // covered by the strict rejection assertion below).
        val adaptedCopyIf = "</resource1> " +
            "(<urn:uuid:181d4fae-7d8c-11d0-a765-00a0c91e6bf2> [W/\"A-weak-ETag\"]) " +
            "([\"strong-ETag\"])"
        assertEquals(adaptedCopyIf, IfHeader.validate(adaptedCopyIf))
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.copyRemote("resource1", "resource2", false, null, null, adaptedCopyIf))
        val copy = takeRequest()
        assertEquals("COPY", copy.method)
        assertEquals("/dav/resource1", copy.path)
        assertEquals(server.url("/").toString().trimEnd('/') + "/dav/resource2", copy.getHeader("Destination"))
        assertEquals("F", copy.getHeader("Overwrite"))
        assertEquals(adaptedCopyIf, copy.getHeader("If"))
        assertNull(copy.getHeader("If-Match"))
        assertNull(copy.getHeader("If-Unmodified-Since"))
        assertEquals(0, copy.bodySize)

        // Literal RFC 4918 §10.4.9 contains `W/"A weak ETag"` and
        // `"strong ETag"`; spaces inside an entity-tag are rejected before
        // any network request under the current strict validator.
        val literalRfcIf = "</resource1> " +
            "(<urn:uuid:181d4fae-7d8c-11d0-a765-00a0c91e6bf2> [W/\"A weak ETag\"]) " +
            "([\"strong ETag\"])"
        assertFalse(DavConditional.isValidIfHeader(literalRfcIf))
        val rejected = assertThrows(IOException::class.java) {
            client.copyRemote("resource1", "resource2", false, null, null, literalRfcIf)
        }
        assertTrue(rejected.message!!.contains("If"))

        // RFC 4918 §7.5.1 Example - Write Lock and COPY (destination lock token).
        val destinationLockIf = "<http://www.example.com/users/f/fielding/index.html> " +
            "(<urn:uuid:f81d4fae-7dec-11d0-a765-00a0c91e6bf6>)"
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(
            client.copyRemote(
                "~fielding/index.html",
                "users/f/fielding/index.html",
                false,
                null,
                null,
                destinationLockIf,
            ),
        )
        val lockedCopy = takeRequest()
        assertEquals("COPY", lockedCopy.method)
        assertEquals("/dav/~fielding/index.html", lockedCopy.path)
        assertEquals(destinationLockIf, lockedCopy.getHeader("If"))
        assertEquals("F", lockedCopy.getHeader("Overwrite"))

        // RFC 4918 §10.4.10 Example - Matching Lock Tokens with Collection Locks.
        val collectionLockIf = "<http://www.example.com/specs/> " +
            "(<urn:uuid:181d4fae-7d8c-11d0-a765-00a0c91e6bf2>)"
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(
            client.deleteRemoteConditional(
                "specs/rfc2518.txt",
                null,
                null,
                collectionLockIf,
            ),
        )
        val delete = takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/dav/specs/rfc2518.txt", delete.path)
        assertEquals(collectionLockIf, delete.getHeader("If"))
        assertNull(delete.getHeader("If-Match"))
        assertNull(delete.getHeader("If-Unmodified-Since"))

        // RFC 4918 §10.4.8 Example - Causing a Condition to Always Evaluate
        // to True, and §10.4.7 Example - Using "Not" with No-tag Production.
        val noLockIf = "(<urn:uuid:181d4fae-7d8c-11d0-a765-00a0c91e6bf2>) (Not <DAV:no-lock>)"
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(
            client.putReplaceConditional(
                "new.txt",
                "new".toRequestBody("text/plain".toMediaType()),
                null,
                null,
                noLockIf,
            ),
        )
        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/dav/new.txt", put.path)
        assertEquals(noLockIf, put.getHeader("If"))
        assertNull(put.getHeader("If-Match"))
        assertEquals("new", put.body.readUtf8())

        val notTokensIf = "(Not <urn:uuid:181d4fae-7d8c-11d0-a765-00a0c91e6bf2> " +
            "<urn:uuid:58f202ac-22cf-11d1-b12d-002035b29092>)"
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(client.moveRemoteConditional("a.txt", "b.txt", null, null, notTokensIf))
        val move = takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals("/dav/a.txt", move.path)
        assertEquals(
            server.url("/").toString().trimEnd('/') + "/dav/b.txt",
            move.getHeader("Destination"),
        )
        assertEquals("F", move.getHeader("Overwrite"))
        assertEquals(notTokensIf, move.getHeader("If"))

        assertEquals(5, server.requestCount)
    }

    @Test
    fun specialQuotedEtagsAndHeaderInjectionRejectedBeforeNetwork() {
        val client = client()
        val body = { "payload".toRequestBody("application/octet-stream".toMediaType()) }
        val specialStrong = "\"e[1]#%&'~\\tag\""

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(client.putReplaceConditional("a.txt", body(), specialStrong, null, null))
        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/dav/a.txt", put.path)
        assertEquals(specialStrong, put.getHeader("If-Match"))
        assertNull(put.getHeader("If-Unmodified-Since"))

        // Weak W/ If-Match is sent verbatim (server decides 412); RFC 9110
        // If-Match uses strong comparison, so a weak tag must fail the precondition.
        server.enqueue(MockResponse().setResponseCode(412))
        assertFalse(client.deleteRemoteConditional("a.txt", "W/\"weak-tag\"", null, null))
        val del = takeRequest()
        assertEquals("DELETE", del.method)
        assertEquals("W/\"weak-tag\"", del.getHeader("If-Match"))

        val maliciousIfMatches = listOf(
            "*",
            "\"\"",
            "bare-etag",
            "\"e 1\"",
            "\"e\\\"1\"",
            "\"e1\"\r\nX-Evil: 1",
            "\"e1\"\n",
            "\"e1\"\u0000",
            "\"e1\"\u007f",
            "\"e1\" ",
            " \"e1\"",
            "W/*",
            "W/\"e 1\"",
        )
        for (bad in maliciousIfMatches) {
            for (operation in listOf<() -> Unit>(
                { client.putReplaceConditional("a.txt", body(), bad, null, null) },
                { client.deleteRemoteConditional("a.txt", bad, null, null) },
                { client.moveRemoteConditional("a.txt", "b.txt", bad, null, null) },
                { client.copyRemote("a.txt", "b.txt", false, bad, null, null) },
                { client.openGetCheckedWithChecksum("a.txt", bad) },
                { client.openGetRange("a.txt", 0, bad, null, null) },
            )) {
                val error = assertThrows("If-Match should reject: $bad", IOException::class.java) {
                    operation()
                }
                assertTrue("If-Match message: ${error.message}", error.message!!.contains("If-Match"))
            }
        }

        val token = "opaquelocktoken:tok-1"
        val maliciousIfValues = listOf(
            "",
            "bad",
            "(<$token>)\r\nX-Evil: 1",
            "(<$token>)\n",
            "(<$token>) trailing",
            "(<opaquelocktoken:has space>)",
            "([unquoted])",
            "([\"\"])",
            "(<1798727694>)",
        )
        for (bad in maliciousIfValues) {
            for (operation in listOf<() -> Unit>(
                { client.putReplaceConditional("a.txt", body(), null, null, bad) },
                { client.deleteRemoteConditional("a.txt", null, null, bad) },
                { client.moveRemoteConditional("a.txt", "b.txt", null, null, bad) },
                { client.copyRemote("a.txt", "b.txt", false, null, null, bad) },
            )) {
                val error = assertThrows("If should reject: $bad", IOException::class.java) {
                    operation()
                }
                assertTrue("If message: ${error.message}", error.message!!.contains("If"))
            }
        }

        // No request was attempted with any rejected header value.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun conditionalStatusMatrixAndRetrySemantics() {
        // Conditional DELETE is idempotent and may be retried on a transient
        // 502 with Retry-After: 0; conditions must replay unchanged.
        val retrying = WebDavClient(
            server.url("/dav/").toString(),
            "u",
            "p",
            retries = 2,
            globalBackoffMaxSeconds = 0L,
        )
        val lockIf = "(<opaquelocktoken:cond-1>)"
        server.enqueue(MockResponse().setResponseCode(502).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(retrying.deleteRemoteConditional("a b.txt", "\"e1\"", null, lockIf))
        val firstDelete = takeRequest()
        val secondDelete = takeRequest()
        assertEquals("DELETE", firstDelete.method)
        assertEquals("DELETE", secondDelete.method)
        assertEquals("/dav/a%20b.txt", firstDelete.path)
        assertEquals("/dav/a%20b.txt", secondDelete.path)
        assertEquals("\"e1\"", firstDelete.getHeader("If-Match"))
        assertEquals("\"e1\"", secondDelete.getHeader("If-Match"))
        assertEquals(lockIf, firstDelete.getHeader("If"))
        assertEquals(lockIf, secondDelete.getHeader("If"))
        assertNull(firstDelete.getHeader("If-Unmodified-Since"))
        assertNull(secondDelete.getHeader("If-Unmodified-Since"))
        assertEquals(1L, retrying.requestRetryCount())

        // PUT is not idempotent by policy: a transient 502 must not replay the
        // body; the condition headers are still sent on the single attempt.
        server.enqueue(MockResponse().setResponseCode(502).setHeader("Retry-After", "0"))
        val putFailure = assertThrows(HttpStatusException::class.java) {
            retrying.putReplaceConditional(
                "a.txt",
                "important".toRequestBody("text/plain".toMediaType()),
                "\"e2\"",
                null,
                lockIf,
            )
        }
        assertEquals(502, putFailure.code)
        val failedPut = takeRequest()
        assertEquals("PUT", failedPut.method)
        assertEquals("/dav/a.txt", failedPut.path)
        assertEquals("\"e2\"", failedPut.getHeader("If-Match"))
        assertEquals(lockIf, failedPut.getHeader("If"))
        assertNull(failedPut.getHeader("If-Unmodified-Since"))
        assertEquals(3, server.requestCount)
        assertEquals(1L, retrying.requestRetryCount())

        // Status matrix for conditional mutations on a fresh client:
        // MOVE 423/424/507 map to typed HTTP errors, 412/409 -> false,
        // 201/204 -> true, and 207 all-2xx -> true.
        val client = client()
        val dateMs = 784111777000L
        val gmt = "Sun, 06 Nov 1994 08:49:37 GMT"
        for ((code, fragment) in listOf(
            423 to "locked",
            424 to "failed dependency",
            507 to "insufficient storage",
        )) {
            server.enqueue(MockResponse().setResponseCode(code))
            val failure = assertThrows(HttpStatusException::class.java) {
                client.moveRemoteConditional("a.txt", "b.txt", null, dateMs, null)
            }
            assertEquals(code, failure.code)
            assertTrue("$code message: ${failure.message}", failure.message!!.contains(fragment))
            val req = takeRequest()
            assertEquals("MOVE", req.method)
            assertEquals(gmt, req.getHeader("If-Unmodified-Since"))
            assertEquals("F", req.getHeader("Overwrite"))
        }
        for (code in listOf(412, 409)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertFalse(client.moveRemoteConditional("a.txt", "b.txt", "\"e1\"", dateMs, lockIf))
            val req = takeRequest()
            assertEquals("MOVE", req.method)
            assertEquals("\"e1\"", req.getHeader("If-Match"))
            assertNull(req.getHeader("If-Unmodified-Since"))
            assertEquals(lockIf, req.getHeader("If"))
        }
        server.enqueue(
            multistatus(
                responseWithStatus("/dav/a.txt", "204 No Content"),
                responseWithStatus("/dav/b.txt", "201 Created"),
            ),
        )
        assertTrue(client.moveRemoteConditional("a.txt", "b.txt", null, null, null))
        assertEquals("MOVE", takeRequest().method)

        // PUT and DELETE top-level 423/424/507 also throw typed errors and do
        // not silently succeed; DELETE 404 remains idempotently successful.
        for ((code, fragment) in listOf(
            423 to "locked",
            424 to "failed dependency",
            507 to "insufficient storage",
        )) {
            server.enqueue(MockResponse().setResponseCode(code))
            val putError = assertThrows(HttpStatusException::class.java) {
                client.putReplaceConditional("a.txt", "x".toRequestBody(null), "\"e1\"", null, null)
            }
            assertEquals(code, putError.code)
            assertTrue(putError.message!!.contains(fragment))
            assertEquals("PUT", takeRequest().method)

            server.enqueue(MockResponse().setResponseCode(code))
            val delError = assertThrows(HttpStatusException::class.java) {
                client.deleteRemoteConditional("a.txt", "\"e1\"", null, null)
            }
            assertEquals(code, delError.code)
            assertTrue(delError.message!!.contains(fragment))
            assertEquals("DELETE", takeRequest().method)
        }
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(client.deleteRemoteConditional("missing.txt", "\"e\"", null, null))
        assertEquals("DELETE", takeRequest().method)

        // COPY remains non-retried under retries configuration for 503/429
        // (already covered in WebDavTransportAndStatusTest); here verify 207
        // with optional 404 propstat is treated as all-success (RFC 4918 §9.1.2).
        server.enqueue(
            multistatus(
                "<d:response><d:href>/dav/a.txt</d:href><d:propstat><d:prop/>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
                "<d:response><d:href>/dav/b.txt</d:href><d:propstat><d:prop/>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
                    "<d:propstat><d:prop/><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>" +
                    "</d:response>",
            ),
        )
        assertTrue(client.copyRemote("a.txt", "b.txt"))
        assertEquals("COPY", takeRequest().method)
        assertEquals(17, server.requestCount)
    }

    @Test
    fun multistatus207FailureDetailsAreSanitizedAndCapped() {
        val client = client()
        val failures = (1..12).joinToString("") { index ->
            val href = if (index == 1) "/dav/bad\r\nInjected" else "/dav/f$index.txt"
            val reason = if (index == 1) {
                "Locked&#13;&#10;Injected&#x7;Reason " + "r".repeat(200)
            } else {
                "Locked " + "r".repeat(300)
            }
            "<d:response><d:href>$href</d:href>" +
                "<d:status>HTTP/1.1 423 $reason</d:status></d:response>"
        }
        server.enqueue(xml("""<d:multistatus xmlns:d="DAV:">$failures</d:multistatus>"""))
        val failure = assertThrows(IOException::class.java) {
            client.copyRemote("a.txt", "b.txt")
        }
        val msg = failure.message!!
        assertTrue(msg.contains("COPY a.txt"))
        assertTrue(msg.contains("partial failure (207)"))
        assertTrue(msg.contains("HTTP 423"))
        assertTrue(msg.contains("Locked Injected Reason"))
        assertFalse("raw CR leaked", msg.contains('\r'))
        assertFalse("raw LF leaked", msg.contains('\n'))
        assertFalse("raw control leaked", msg.contains('\u0007'))
        assertTrue(msg.contains("more failure(s)"))
        assertTrue(
            "message too long: ${msg.length}",
            msg.length <= WebDavClient.MAX_MULTISTATUS_DETAIL_CHARS + 200,
        )
        assertEquals("COPY", takeRequest().method)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun copyMoveDestinationEncodingPreservesEncodedBaseAndStaysWithinBase() {
        val origin = server.url("/").toString().trimEnd('/')
        val encodedBase = WebDavPaths.joinUrl(origin, "dav/My Files/100% Café")
        val baseClient = WebDavClient("$encodedBase/", "u", "p")
        val encodedPrefix = "/dav/My%20Files/100%25%20Caf%C3%A9"

        // `..` and empty segments are normalised away (never escape the base
        // collection); unicode/space/percent are encoded exactly once.
        server.enqueue(MockResponse().setResponseCode(201))
        assertTrue(baseClient.copyRemote("../escape.txt", "../../dest/../😀 new.txt"))
        val copy = takeRequest()
        assertEquals("COPY", copy.method)
        assertEquals("$encodedPrefix/escape.txt", copy.path)
        assertEquals(
            "$origin$encodedPrefix/dest/%F0%9F%98%80%20new.txt",
            copy.getHeader("Destination"),
        )
        assertEquals("F", copy.getHeader("Overwrite"))
        assertFalse(copy.path!!.contains(".."))
        assertFalse(copy.getHeader("Destination")!!.contains(".."))

        // Control characters in names are percent-encoded in both request
        // path and Destination; no raw CR/LF/NUL can inject headers.
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(baseClient.moveRemoteConditional("a\nb.txt", "c\r\nd\u0000.txt", null, null, null))
        val move = takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals("$encodedPrefix/a%0Ab.txt", move.path)
        val destination = move.getHeader("Destination")!!
        assertEquals("$origin$encodedPrefix/c%0D%0Ad%00.txt", destination)
        assertFalse(destination.any { it == '\r' || it == '\n' || it == '\u0000' })
        assertEquals("F", move.getHeader("Overwrite"))
        assertEquals("/dav/My Files/100% Café/escape.txt", baseClient.decodedServerPath("escape.txt"))

        // Base path and percent encoding are never double-encoded.
        assertFalse(copy.path!!.contains("%2520"))
        assertFalse(copy.getHeader("Destination")!!.contains("%2520"))
        assertEquals(2, server.requestCount)
    }

    // ------------------------------------------------------------------
    // DAV-08 quota preflight / fetch
    // ------------------------------------------------------------------

    @Test
    fun fetchQuotaSendsExactNonMutatingPropfindAndParsesStructuredResults() {
        val origin = server.url("/").toString().trimEnd('/')
        val encodedBase = WebDavPaths.joinUrl(origin, "dav/José")
        val client = WebDavClient("$encodedBase/", "alice", "s3cret")
        val expectedPath = "/dav/Jos%C3%A9/"
        val expectedBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><quota-available-bytes/>" +
            "<quota-used-bytes/></prop></propfind>"

        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:quota-available-bytes>1073741824</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>536870912</d:quota-used-bytes>",
                href = "/dav/Jos%C3%A9/",
            ),
        )
        val quota = client.fetchQuota()
        assertTrue(quota.supported)
        assertNull(quota.error)
        assertEquals(1_073_741_824L, quota.availableBytes)
        assertEquals(536_870_912L, quota.usedBytes)
        assertEquals(1_610_612_736L, quota.totalBytes)
        assertEquals("1.0 GiB", com.webdavsync.sync.Quota.formatBytes(quota.availableBytes!!))
        assertEquals("1.5 GiB", com.webdavsync.sync.Quota.formatBytes(quota.totalBytes!!))
        assertEquals("33.3%", com.webdavsync.sync.Quota.formatPercent(quota.usedPercent!!))

        val req = takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals(expectedPath, req.path)
        assertEquals("0", req.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", req.getHeader("Content-Type"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertEquals(Credentials.basic("alice", "s3cret", Charsets.UTF_8), req.getHeader("Authorization"))
        assertNull(req.getHeader("Want-Digest"))
        assertNull(req.getHeader("Expect"))
        assertNull(req.getHeader("If-Match"))
        assertNull(req.getHeader("If-Unmodified-Since"))
        assertNull(req.getHeader("If"))
        assertEquals(expectedBody, req.body.readUtf8())

        // HTTP error paths return structured QuotaResult errors, never throw
        // and never retry/switch methods.
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        val limited = client.fetchQuota()
        assertFalse(limited.supported)
        assertNull(limited.availableBytes)
        assertNull(limited.usedBytes)
        assertTrue(limited.error!!.contains("rate limited (429)"))
        assertTrue(limited.error!!.contains("0s"))
        assertEquals("PROPFIND", takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(507))
        val storage = client.fetchQuota()
        assertFalse(storage.supported)
        assertTrue(storage.error!!.contains("insufficient storage (507)"))
        assertEquals("PROPFIND", takeRequest().method)

        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>login page</html>"))
        val html = client.fetchQuota()
        assertFalse(html.supported)
        assertTrue(html.error!!.contains("HTTP 200"))
        assertEquals("PROPFIND", takeRequest().method)

        assertEquals(4, server.requestCount)
    }

    // ------------------------------------------------------------------
    // DAV-09 checksum headers / properties
    // ------------------------------------------------------------------

    @Test
    fun wantDigestIsSentOnlyOnGetPutHeadAndDigestParsingCoversAllTransfers() {
        val content = "hello-checksum".toByteArray()
        val md5Hex = digestHex("MD5", content)
        val sha256Hex = digestHex("SHA-256", content)
        val sha512Hex = digestHex("SHA-512", content)
        val md5B64 = digestBase64("MD5", content)
        val sha256B64 = digestBase64("SHA-256", content)
        val sha512B64 = digestBase64("SHA-512", content)
        val client = client()

        // GET full response: repeated Digest headers, quoted values, strongest
        // algorithm (SHA-512 > SHA-256 > MD5) selected.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/octet-stream")
                .addHeader("Digest", "md5=\"$md5B64\"")
                .addHeader("Digest", "SHA-256=\"$sha256B64\", sha-512=\"$sha512B64\"")
                .setBody(okio.Buffer().write(content)),
        )
        val get = client.openGetWithChecksum("c.bin")
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA512, sha512Hex), get.checksum)
        assertArrayEquals(content, get.body.bytes())
        val getReq = takeRequest()
        assertEquals("GET", getReq.method)
        assertEquals("/dav/c.bin", getReq.path)
        assertEquals(Checksum.WANT_DIGEST, getReq.getHeader("Want-Digest"))
        assertEquals("identity", getReq.getHeader("Accept-Encoding"))

        // HEAD parses quoted Digest alongside Content-Length.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", content.size.toString())
                .addHeader("Digest", "md5=\"$md5Hex\""),
        )
        val head = client.head("c.bin")
        assertTrue(head is HeadResult.Size)
        head as HeadResult.Size
        assertEquals(content.size.toLong(), head.bytes)
        assertEquals(ServerChecksum(ChecksumAlgorithm.MD5, md5Hex), head.checksum)
        val headReq = takeRequest()
        assertEquals("HEAD", headReq.method)
        assertEquals(Checksum.WANT_DIGEST, headReq.getHeader("Want-Digest"))

        // Create-only PUT response checksum.
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setHeader("Digest", "sha-256=\"$sha256B64\""),
        )
        val created = client.putWithChecksum(
            "c.bin",
            content.toRequestBody("application/octet-stream".toMediaType()),
        )
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA256, sha256Hex), created)
        val putReq = takeRequest()
        assertEquals("PUT", putReq.method)
        assertEquals("/dav/c.bin", putReq.path)
        assertEquals(Checksum.WANT_DIGEST, putReq.getHeader("Want-Digest"))
        assertEquals("*", putReq.getHeader("If-None-Match"))
        assertArrayEquals(content, putReq.body.readByteArray())

        // Conditional replace PutResult selects the strongest checksum too.
        server.enqueue(
            MockResponse().setResponseCode(204)
                .addHeader("Digest", "md5=\"$md5Hex\", sha-256=\"$sha256B64\""),
        )
        val replaced: PutResult = client.putReplaceWithChecksum(
            "c.bin",
            content.toRequestBody(null),
            "\"e1\"",
        )
        assertTrue(replaced.success)
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA256, sha256Hex), replaced.checksum)
        val replaceReq = takeRequest()
        assertEquals("PUT", replaceReq.method)
        assertEquals("\"e1\"", replaceReq.getHeader("If-Match"))
        assertEquals(Checksum.WANT_DIGEST, replaceReq.getHeader("Want-Digest"))

        // 206 partial Digest applies only to the partial bytes returned.
        val partialBytes = content.copyOfRange(1, 5)
        val partialMd5 = digestBase64("MD5", partialBytes)
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 1-4/${content.size}")
                .setHeader("ETag", "\"e1\"")
                .addHeader("Digest", "md5=\"$partialMd5\"")
                .setBody(okio.Buffer().write(partialBytes)),
        )
        val partial = client.openGetRange("c.bin", 1, null, null, null) as RangeGetResult.Partial
        assertEquals(1L, partial.start)
        assertEquals(4L, partial.endInclusive)
        assertEquals(content.size.toLong(), partial.total)
        assertEquals(ServerChecksum(ChecksumAlgorithm.MD5, digestHex("MD5", partialBytes)), partial.checksum)
        assertArrayEquals(partialBytes, partial.body.bytes())
        val rangeReq = takeRequest()
        assertEquals("GET", rangeReq.method)
        assertEquals("bytes=1-", rangeReq.getHeader("Range"))
        assertEquals(Checksum.WANT_DIGEST, rangeReq.getHeader("Want-Digest"))

        // Checked GET combines If-Match (weak allowed) and checksum metadata.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("ETag", "W/\"weak\"")
                .setHeader("Digest", "sha-256=$sha256Hex")
                .setBody(okio.Buffer().write(content)),
        )
        val checked = client.openGetCheckedWithChecksum("c.bin", "W/\"weak\"")
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA256, sha256Hex), checked.checksum)
        assertArrayEquals(content, checked.body.bytes())
        val checkedReq = takeRequest()
        assertEquals("GET", checkedReq.method)
        assertEquals("W/\"weak\"", checkedReq.getHeader("If-Match"))
        assertEquals(Checksum.WANT_DIGEST, checkedReq.getHeader("Want-Digest"))

        // Malformed/unknown Digest headers are ignored; body remains readable.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Digest", "md5=bogus, sha-256=\"wrong\", whirlpool=abc")
                .setBody("plain"),
        )
        val malformed = client.openGetWithChecksum("c.bin")
        assertNull(malformed.checksum)
        assertEquals("plain", malformed.body.string())
        assertEquals(Checksum.WANT_DIGEST, takeRequest().getHeader("Want-Digest"))

        assertEquals(7, server.requestCount)
    }

    @Test
    fun wantDigestIsAbsentOnControlMethods() {
        val client = client()
        val decisions = mutableListOf<Pair<String?, String?>>()

        fun check(method: String, enqueue: () -> MockResponse, call: () -> Unit) {
            server.enqueue(enqueue())
            call()
            val req = takeRequest()
            assertEquals(method, req.method)
            assertTrue(req.path!!.startsWith("/dav"))
            decisions += req.method to req.getHeader("Want-Digest")
        }

        check("PUT", { MockResponse().setResponseCode(201) }) {
            client.put("p.txt", "data".toRequestBody(null))
        }
        check("HEAD", { MockResponse().setResponseCode(200).setHeader("Content-Length", "4") }) {
            client.head("p.txt")
        }
        check("GET", { MockResponse().setResponseCode(200).setBody("data") }) {
            client.openGet("p.txt").use { it.string() }
        }
        check("DELETE", { MockResponse().setResponseCode(204) }) {
            client.deleteRemoteConditional("p.txt", "\"e\"")
        }
        check("COPY", { MockResponse().setResponseCode(201) }) {
            client.copyRemote("p.txt", "q.txt")
        }
        check("MOVE", { MockResponse().setResponseCode(201) }) {
            client.moveRemote("q.txt", "r.txt", "\"e\"")
        }
        check("PROPFIND", {
            multistatus(
                "<d:response><d:href>/dav/</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
            )
        }) {
            client.list("")
        }
        check("MKCOL", { MockResponse().setResponseCode(201) }) {
            client.ensureCollection("dir")
        }

        assertEquals(8, decisions.size)
        for ((method, wantDigest) in decisions) {
            if (method == "GET" || method == "PUT" || method == "HEAD") {
                assertEquals("$method Want-Digest", Checksum.WANT_DIGEST, wantDigest)
            } else {
                assertNull("$method must not send Want-Digest", wantDigest)
            }
        }
        assertEquals(8, server.requestCount)
    }

    @Test
    fun listingPropfindParsesChecksumPropertiesEndToEnd() {
        val content = "hello".toByteArray()
        val md5Hex = digestHex("MD5", content)
        val md5B64 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(content))
        val sha256Hex = digestHex("SHA-256", content)
        val sha256B64 = digestBase64("SHA-256", content)
        val sha512Hex = digestHex("SHA-512", content)
        val client = client()

        server.enqueue(
            multistatus(
                "<d:response><d:href>/dav/dir/</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
                "<d:response><d:href>/dav/dir/a.bin</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>5</d:getcontentlength>" +
                    "<d:getcontentmd5>$md5B64</d:getcontentmd5>" +
                    "<d:checksum>sha-256=$sha256B64</d:checksum></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
                "<d:response><d:href>/dav/dir/b.bin</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>5</d:getcontentlength>" +
                    "<d:getcontentmd5>${md5Hex.uppercase(Locale.US)}</d:getcontentmd5>" +
                    "<d:checksum>sha-256=bogus</d:checksum></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
                "<d:response><d:href>/dav/dir/c.bin</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>5</d:getcontentlength>" +
                    "<d:checksum>sha-512=$sha512Hex</d:checksum></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
                "<d:response><d:href>/dav/dir/d.bin</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype/><d:getcontentlength>5</d:getcontentlength>" +
                    "<d:getcontentmd5>not-base64!</d:getcontentmd5>" +
                    "<d:checksum>md5=bad</d:checksum></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
            ),
        )
        val entries = client.list("dir").associateBy { it.fileName }
        assertEquals(5, entries.size)
        assertTrue(entries.getValue("dir").isCollection)
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA256, sha256Hex), entries.getValue("a.bin").checksum)
        assertFalse(entries.getValue("a.bin").checksumMalformed)
        val b = entries.getValue("b.bin")
        assertEquals(ServerChecksum(ChecksumAlgorithm.MD5, md5Hex), b.checksum)
        assertTrue(b.checksumMalformed)
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA512, sha512Hex), entries.getValue("c.bin").checksum)
        assertFalse(entries.getValue("c.bin").checksumMalformed)
        assertNull(entries.getValue("d.bin").checksum)
        assertTrue(entries.getValue("d.bin").checksumMalformed)

        val req = takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("/dav/dir/", req.path)
        assertEquals("1", req.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", req.getHeader("Content-Type"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertNull(req.getHeader("Want-Digest"))
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
                "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getcontentlength/>" +
                "<getlastmodified/><getetag/><getcontentmd5/><checksum/></prop></propfind>",
            req.body.readUtf8(),
        )
        assertEquals(1, server.requestCount)
    }

    @Test
    fun realClientChecksumMetadataVerifiesAndDetectsMismatches() {
        val payload = "checksum payload".toByteArray()
        val wrongPayload = "different bytes".toByteArray()
        val matching = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            digestHex("SHA-256", payload),
        )
        val mismatching = ServerChecksum(
            ChecksumAlgorithm.SHA256,
            digestHex("SHA-256", wrongPayload),
        )
        val client = client()

        // Download response advertises the wrong digest: bytes are still
        // returned intact, but verification fails safely (no false match).
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Digest", "sha-256=${digestBase64("SHA-256", wrongPayload)}")
                .setBody(okio.Buffer().write(payload)),
        )
        val get = client.openGetWithChecksum("x.bin")
        assertArrayEquals(payload, get.body.bytes())
        assertEquals(mismatching, get.checksum)
        assertFalse(Checksum.verify(payload, get.checksum!!))
        assertTrue(Checksum.verify(payload, matching))
        assertEquals(Checksum.WANT_DIGEST, takeRequest().getHeader("Want-Digest"))

        // Upload response advertises the digest of the bytes actually written;
        // the recorded wire body verifies against the returned checksum.
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setHeader("Digest", "sha-256=${digestBase64("SHA-256", payload)}"),
        )
        val putChecksum = client.putWithChecksum(
            "x.bin",
            payload.toRequestBody("application/octet-stream".toMediaType()),
        )!!
        val putReq = takeRequest()
        assertEquals("PUT", putReq.method)
        assertEquals(Checksum.WANT_DIGEST, putReq.getHeader("Want-Digest"))
        val wire = putReq.body.readByteArray()
        assertArrayEquals(payload, wire)
        assertTrue(Checksum.verify(wire, putChecksum))
        assertEquals(matching, putChecksum)
        assertFalse(Checksum.verify(wire, mismatching))
        assertEquals(2, server.requestCount)
    }

    // ------------------------------------------------------------------
    // DAV-01 capability probe conformance
    // ------------------------------------------------------------------

    @Test
    fun probeSendsExactNonMutatingRequestsAndCombinesCapabilities() {
        val client = client()
        val optionsBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><supported-report-set/>" +
            "<supportedlock/><lockdiscovery/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"

        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("DAV", "1")
                .addHeader("DAV", "2, 3, <http://example.com/dav-ext>")
                .addHeader("Allow", "options, propfind, get, head, put, delete")
                .addHeader("Allow", "mkcol, move, copy, lock, unlock")
                .addHeader("Server", "  SabreDAV/4.7.0  ")
                .addHeader("MS-Author-Via", " DAV ")
                .addHeader("Digest", "sha-256=${digestBase64("SHA-256", "ignored".toByteArray())}"),
        )
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:getetag>\"root-etag\"</d:getetag>" +
                    "<d:supported-report-set>" +
                    "<d:supported-report><d:report><d:sync-collection/></d:report></d:supported-report>" +
                    "<d:supported-report><d:report><d:custom-report/></d:report></d:supported-report>" +
                    "</d:supported-report-set>" +
                    "<d:supportedlock>" +
                    "<d:lockentry><d:lockscope><d:exclusive/></d:lockscope>" +
                    "<d:locktype><d:write/></d:locktype></d:lockentry>" +
                    "<d:lockentry><d:lockscope><d:shared/></d:lockscope>" +
                    "<d:locktype><d:write/></d:locktype></d:lockentry>" +
                    "</d:supportedlock>" +
                    "<d:quota-available-bytes>1024</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>512</d:quota-used-bytes>" +
                    "<d:checksum>sha-256=bogus</d:checksum>" +
                    "<d:getcontentmd5>bad</d:getcontentmd5>",
            ),
        )

        val caps = client.probeCapabilities()
        assertEquals(setOf(1, 2, 3), caps.davClasses)
        assertTrue(
            caps.allowedMethods.containsAll(
                listOf("OPTIONS", "PROPFIND", "GET", "HEAD", "PUT", "DELETE", "MKCOL", "MOVE", "COPY", "LOCK", "UNLOCK"),
            ),
        )
        assertEquals("SabreDAV/4.7.0", caps.serverHeader)
        assertEquals("DAV", caps.msAuthorVia)
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertEquals(true, caps.etagSupported)
        assertEquals(EtagStrength.STRONG, caps.etagStrength)
        assertTrue(caps.syncCollectionSupported)
        assertEquals(setOf("sync-collection", "custom-report"), caps.supportedReports)
        assertTrue(caps.lockSupported)
        assertTrue(caps.unlockSupported)
        // Strict DAV-07 L2 scopes are parsed; no lockdiscovery property was
        // returned so discovery/coordination stay fail-closed false.
        assertEquals(true, caps.exclusiveWriteLockSupported)
        assertEquals(true, caps.sharedWriteLockSupported)
        assertEquals(false, caps.lockDiscoverySupported)
        assertFalse(caps.lockCoordinationSupported)
        assertTrue(caps.copySupported)
        assertTrue(caps.moveSupported)
        assertTrue(caps.mkcolSupported)
        assertTrue(caps.deleteSupported)
        assertTrue(caps.putSupported)
        assertTrue(caps.copyMoveSupported)
        assertTrue(caps.quotaSupported)
        assertEquals(1024L, caps.quotaAvailableBytes)
        assertEquals(512L, caps.quotaUsedBytes)
        // No safe standard advertisement exists: server checksum hints must
        // not flip the conservative unknown fields.
        assertNull(caps.checksumSupported)
        assertNull(caps.digestChecksumSupported)
        assertNull(caps.partialPutSupported)
        assertTrue(caps.errors.isEmpty())
        assertEquals(setOf("sync-collection", "custom-report"), caps.supportedReports)
        assertTrue(caps.notes.any { it.contains("supportedlock advertises") && it.contains("exclusive") && it.contains("shared") })
        assertTrue(caps.notes.any { it.contains("sync-collection is advertised") && it.contains("does not issue a REPORT") })
        assertTrue(caps.notes.any { it.contains("Partial PUT capability is unknown") })
        assertTrue(caps.notes.any { it.contains("Digest/checksum capability is unknown") })

        val options = takeRequest()
        assertEquals("OPTIONS", options.method)
        assertEquals("/dav/", options.path)
        assertEquals("identity", options.getHeader("Accept-Encoding"))
        assertEquals(Credentials.basic("alice", "s3cret", Charsets.UTF_8), options.getHeader("Authorization"))
        assertNull(options.getHeader("Content-Type"))
        assertNull(options.getHeader("Depth"))
        assertNull(options.getHeader("Want-Digest"))
        assertNull(options.getHeader("Expect"))
        assertEquals(0, options.bodySize)

        val propfind = takeRequest()
        assertEquals("PROPFIND", propfind.method)
        assertEquals("/dav/", propfind.path)
        assertEquals("0", propfind.getHeader("Depth"))
        assertEquals("application/xml; charset=utf-8", propfind.getHeader("Content-Type"))
        assertEquals("identity", propfind.getHeader("Accept-Encoding"))
        assertNull(propfind.getHeader("Want-Digest"))
        assertNull(propfind.getHeader("Expect"))
        assertEquals(optionsBody, propfind.body.readUtf8())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun probeFallsBackFromDepth501AndUsesAllowFromOptions405() {
        val client = client()
        val capabilityBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><supported-report-set/>" +
            "<supportedlock/><lockdiscovery/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"
        val legacyBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><supported-report-set/>" +
            "<supportedlock/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"

        server.enqueue(
            MockResponse().setResponseCode(405)
                .addHeader("Allow", "OPTIONS, PROPFIND, LOCK, UNLOCK, COPY, MOVE"),
        )
        server.enqueue(MockResponse().setResponseCode(501))
        // Retry of the rejected Depth 0 body with the legacy body.
        server.enqueue(MockResponse().setResponseCode(501))
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:getetag>W/\"weak-root\"</d:getetag>",
            ),
        )

        val caps = client.probeCapabilities()
        assertTrue(caps.allowedMethods.containsAll(listOf("LOCK", "UNLOCK", "COPY", "MOVE")))
        assertFalse(caps.putSupported)
        assertFalse(caps.deleteSupported)
        assertFalse(caps.mkcolSupported)
        assertTrue(caps.lockSupported)
        assertTrue(caps.unlockSupported)
        assertTrue(caps.copySupported)
        assertTrue(caps.moveSupported)
        assertFalse(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertTrue(caps.propfindRootOk)
        assertEquals(true, caps.etagSupported)
        assertEquals(EtagStrength.WEAK, caps.etagStrength)
        assertEquals(1, caps.errors.size)
        assertTrue(caps.errors.single().contains("OPTIONS /: method not allowed (405)"))
        assertTrue(caps.notes.any { it.contains("Depth 0 PROPFIND unsupported") })
        assertTrue(caps.notes.any { it.contains("Depth 1 works") })

        val options = takeRequest()
        assertEquals("OPTIONS", options.method)
        assertEquals("/dav/", options.path)
        val depth0 = takeRequest()
        assertEquals("PROPFIND", depth0.method)
        assertEquals("0", depth0.getHeader("Depth"))
        assertEquals(capabilityBody, depth0.body.readUtf8())
        val depth0Legacy = takeRequest()
        assertEquals("PROPFIND", depth0Legacy.method)
        assertEquals("0", depth0Legacy.getHeader("Depth"))
        assertEquals(legacyBody, depth0Legacy.body.readUtf8())
        val depth1 = takeRequest()
        assertEquals("PROPFIND", depth1.method)
        assertEquals("1", depth1.getHeader("Depth"))
        assertEquals(capabilityBody, depth1.body.readUtf8())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun probeRejectsRootFileAsBaseCollection() {
        val client = client()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(rootMultistatus("<d:resourcetype/><d:getcontentlength>12</d:getcontentlength>"))

        val caps = client.probeCapabilities()
        assertFalse(caps.propfindRootOk)
        assertFalse(caps.depth0Supported)
        assertFalse(caps.depth1Supported)
        assertFalse(caps.syncCollectionSupported)
        assertFalse(caps.lockSupported)
        assertTrue(caps.errors.isEmpty())
        assertTrue(caps.notes.any { it.contains("root entry is not a collection") })
        assertEquals(2, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        assertEquals("PROPFIND", takeRequest().method)
    }
}
