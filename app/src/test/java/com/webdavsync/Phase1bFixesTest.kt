package com.webdavsync

import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.RetryAfter
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

private fun readHeaders(input: java.io.InputStream): String? {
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

class Phase1bFixesTest {

    private fun multistatus(vararg responses: String) =
        """<d:multistatus xmlns:d="DAV:">${responses.joinToString("")}</d:multistatus>"""

    private fun rootMultistatus(props: String, href: String = "/dav/") =
        multistatus(
            "<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
        )

    private fun okHttpOf(client: WebDavClient): OkHttpClient {
        val field = WebDavClient::class.java.getDeclaredField("client")
        field.isAccessible = true
        return field.get(client) as OkHttpClient
    }

    // ---- P1 fix 3: strict 207 multistatus handling --------------------------

    @Test
    fun mixedPropstatNon2xxExcept404FailsWithCombinedReasons() {
        val denied = multistatus(
            "<d:response><d:href>/dav/a.txt</d:href>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>" +
                "</d:response>",
        )
        val deniedOutcome = PropfindParser.parseMultiStatusOutcome(denied)!!
        assertEquals(0, deniedOutcome.successCount)
        assertEquals(1, deniedOutcome.failures.size)
        assertEquals(403, deniedOutcome.failures.single().status)
        assertTrue(deniedOutcome.failures.single().reason.contains("Forbidden"))

        val lockedAndQuota = multistatus(
            "<d:response><d:href>/dav/b.txt</d:href>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 424 Failed Dependency</d:status></d:propstat>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 507 Insufficient Storage</d:status></d:propstat>" +
                "</d:response>",
        )
        val combined = PropfindParser.parseMultiStatusOutcome(lockedAndQuota)!!
        assertEquals(0, combined.successCount)
        assertEquals(1, combined.failures.size)
        assertEquals(424, combined.failures.single().status)
        assertTrue(combined.failures.single().reason.contains("424"))
        assertTrue(combined.failures.single().reason.contains("507"))

        // 404 optional-property propstat remains tolerated beside a 200 propstat.
        val optional404 = multistatus(
            "<d:response><d:href>/dav/c.txt</d:href>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
                "</d:response>",
        )
        val okOutcome = PropfindParser.parseMultiStatusOutcome(optional404)!!
        assertEquals(1, okOutcome.successCount)
        assertTrue(okOutcome.failures.isEmpty())
    }

    @Test
    fun responseMissingHrefOrStatusIsRejectedAndMalformedStatusFailsDocument() {
        val missingHref = multistatus(
            "<d:response><d:status>HTTP/1.1 204 No Content</d:status></d:response>",
        )
        val outcome = PropfindParser.parseMultiStatusOutcome(missingHref)!!
        assertEquals(0, outcome.successCount)
        assertEquals(1, outcome.failures.size)
        assertTrue(outcome.failures.single().reason.contains("missing href"))

        val missingStatus = multistatus(
            "<d:response><d:href>/dav/x.txt</d:href></d:response>",
        )
        val missing = PropfindParser.parseMultiStatusOutcome(missingStatus)!!
        assertEquals(0, missing.successCount)
        assertEquals(1, missing.failures.size)
        assertTrue(missing.failures.single().reason.contains("missing status"))

        val malformedResponseStatus = multistatus(
            "<d:response><d:href>/dav/x.txt</d:href><d:status>oops</d:status>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
        )
        assertNull(
            "malformed response-level status must fail the document, not fall through",
            PropfindParser.parseMultiStatusOutcome(malformedResponseStatus),
        )

        val malformedPropstatStatus = multistatus(
            "<d:response><d:href>/dav/x.txt</d:href>" +
                "<d:propstat><d:prop/><d:status>HTTP/1.1 nope</d:status></d:propstat></d:response>",
        )
        assertNull(PropfindParser.parseMultiStatusOutcome(malformedPropstatStatus))

        val malformedPropstatMissingStatus = multistatus(
            "<d:response><d:href>/dav/x.txt</d:href>" +
                "<d:propstat><d:prop/></d:propstat></d:response>",
        )
        val missingPropstat = PropfindParser.parseMultiStatusOutcome(malformedPropstatMissingStatus)!!
        assertEquals(0, missingPropstat.successCount)
        assertEquals(1, missingPropstat.failures.size)
        assertTrue(missingPropstat.failures.single().reason.contains("missing propstat status"))
    }

    @Test
    fun client207FailureMessagesSanitizeServerControlledHrefReasonAndCapLength() {
        val server = MockWebServer()
        server.start()
        try {
            val longHref = "/dav/" + "x".repeat(500)
            val body = multistatus(
                "<d:response><d:href>$longHref" + "\nX-Injected: yes" + "</d:href>" +
                    "<d:status>HTTP/1.1 403 Forbidden" + "\r\nX-Evil: yes" + "</d:status></d:response>",
            )
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            val client = WebDavClient(server.url("/dav").toString(), "u", "p")
            for (call in 0 until 2) {
                val e = assertThrows(IOException::class.java) {
                    if (call == 0) client.delete("a.txt") else client.moveRemote("a.txt", "b.txt")
                }
                val message = e.message!!
                assertTrue(message.contains("partial failure (207)"))
                assertFalse("message must not contain raw CR: $message", message.contains('\r'))
                assertFalse("message must not contain raw LF: $message", message.contains('\n'))
                // href capped at 200 chars plus fixed reason/status text.
                assertTrue("message unexpectedly long: ${message.length}", message.length < 400)
            }
        } finally {
            server.shutdown()
        }
    }

    // ---- P2 fix 4: capability probe correctness -----------------------------

    @Test
    fun capabilityHeadersAreMergedOnlyFromSuccessfulOr405Responses() {
        val server = MockWebServer()
        server.start()
        try {
            val client = WebDavClient(server.url("/dav/").toString(), "alice", "s3cret")
            // 401 with misleading capability headers; PROPFIND succeeds without headers.
            server.enqueue(
                MockResponse().setResponseCode(401)
                    .addHeader("DAV", "1, 2")
                    .addHeader("Allow", "PUT, DELETE, LOCK")
                    .addHeader("Server", "Evil-401"),
            )
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setHeader("Content-Type", "application/xml; charset=utf-8")
                    .setBody(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>")),
            )
            val authFailCaps = client.probeCapabilities()
            assertTrue(authFailCaps.davClasses.isEmpty())
            assertTrue(authFailCaps.allowedMethods.isEmpty())
            assertNull(authFailCaps.serverHeader)
            assertTrue(authFailCaps.errors.any { it.contains("401") })
            assertTrue(authFailCaps.propfindRootOk)

            // A 403 and a redirect likewise contribute nothing.
            server.enqueue(
                MockResponse().setResponseCode(403)
                    .addHeader("DAV", "2")
                    .addHeader("Allow", "PUT")
                    .addHeader("Server", "Evil-403"),
            )
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setBody(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>")),
            )
            val forbiddenCaps = client.probeCapabilities()
            assertTrue(forbiddenCaps.davClasses.isEmpty())
            assertTrue(forbiddenCaps.allowedMethods.isEmpty())
            assertNull(forbiddenCaps.serverHeader)

            server.enqueue(
                MockResponse().setResponseCode(302)
                    .setHeader("Location", "https://final.example.com/dav/")
                    .addHeader("DAV", "2")
                    .addHeader("Allow", "PUT")
                    .addHeader("Server", "Evil-302"),
            )
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setBody(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>")),
            )
            val redirectCaps = client.probeCapabilities()
            assertTrue(redirectCaps.davClasses.isEmpty())
            assertTrue(redirectCaps.allowedMethods.isEmpty())
            assertNull(redirectCaps.serverHeader)

            // 405 still contributes its Allow header (trustworthy method list).
            server.enqueue(
                MockResponse().setResponseCode(405)
                    .addHeader("Allow", "OPTIONS, PROPFIND, MKCOL"),
            )
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setBody(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>")),
            )
            val allow405 = client.probeCapabilities()
            assertEquals(setOf("OPTIONS", "PROPFIND", "MKCOL"), allow405.allowedMethods)
            assertTrue(allow405.mkcolSupported)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun etagStrengthUsesStrictQuotedStrongAndWeakTags() {
        val server = MockWebServer()
        server.start()
        try {
            val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
            fun probeSync(props: String): com.webdavsync.sync.ServerCapabilities {
                server.enqueue(MockResponse().setResponseCode(200))
                server.enqueue(
                    MockResponse().setResponseCode(207)
                        .setBody(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>$props")),
                )
                return client.probeCapabilities()
            }

            val strong = probeSync("<d:getetag>\"abc\"</d:getetag>")
            assertEquals(true, strong.etagSupported)
            assertEquals(EtagStrength.STRONG, strong.etagStrength)
            assertTrue(strong.errors.isEmpty())

            val weak = probeSync("<d:getetag>W/\"abc\"</d:getetag>")
            assertEquals(true, weak.etagSupported)
            assertEquals(EtagStrength.WEAK, weak.etagStrength)

            val unquoted = probeSync("<d:getetag>abc</d:getetag>")
            assertEquals(false, unquoted.etagSupported)
            assertNull(unquoted.etagStrength)

            val lowerWeak = probeSync("<d:getetag>w/\"abc\"</d:getetag>")
            assertEquals(false, lowerWeak.etagSupported)
            assertNull(lowerWeak.etagStrength)

            val unterminated = probeSync("<d:getetag>\"abc</d:getetag>")
            assertEquals(false, unterminated.etagSupported)
            assertNull(unterminated.etagStrength)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rootNonCollectionOr404PropsIsNotAFullyProbeableCollection() {
        val server = MockWebServer()
        server.start()
        try {
            val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setBody(rootMultistatus("<d:resourcetype/>")),
            )
            val fileRoot = client.probeCapabilities()
            assertFalse(fileRoot.propfindRootOk)
            assertFalse(fileRoot.depth0Supported)
            assertFalse(fileRoot.depth1Supported)
            assertTrue(fileRoot.notes.any { it.contains("not a collection") })
            assertEquals(2, server.requestCount)

            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setBody(
                        multistatus(
                            "<d:response><d:href>/dav/</d:href>" +
                                "<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                                "<d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>",
                        ),
                    ),
            )
            val props404 = client.probeCapabilities()
            assertFalse(props404.propfindRootOk)
            assertFalse(props404.depth0Supported)
            assertFalse(props404.depth1Supported)
            assertTrue(props404.errors.isEmpty())
            assertTrue(
                "notes=${props404.notes}",
                props404.notes.any { it.contains("all requested properties failed") && it.contains("404") },
            )
            assertTrue(props404.notes.none { it.contains("no matching root entry") })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun capabilityProbeNeverThrowsForMalformedOrRelativeBaseUrl() {
        val badUrl = WebDavClient("not a url", "u", "p", connectTimeoutSeconds = 1)
        val badCaps = badUrl.probeCapabilities()
        assertFalse(badCaps.propfindRootOk)
        assertTrue(badCaps.errors.isNotEmpty())

        val relative = WebDavClient("/relative/dav", "u", "p", connectTimeoutSeconds = 1)
        val relativeCaps = relative.probeCapabilities()
        assertFalse(relativeCaps.propfindRootOk)
        assertTrue(relativeCaps.errors.isNotEmpty())
    }

    // ---- P2 fix 5: strict HTTP-date parsing ---------------------------------

    @Test
    fun httpDateAcceptsOnlyLiteralGmtUtcAndDocumentedIsoZ() {
        val expected = 784111777000L // Sun, 06 Nov 1994 08:49:37 GMT
        assertEquals(expected, PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 GMT"))
        assertEquals(expected, PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 UTC"))
        assertEquals(expected, PropfindParser.parseHttpDate("Sunday, 06-Nov-94 08:49:37 GMT"))
        assertEquals(expected, PropfindParser.parseHttpDate("Sun Nov  6 08:49:37 1994"))
        assertEquals(1735725600000L, PropfindParser.parseHttpDate("2025-01-01T10:00:00Z"))

        assertNull(PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 PST"))
        assertNull(PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 EST"))
        assertNull(PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 XYZ"))
        assertNull(PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 +0000"))
        assertNull(PropfindParser.parseHttpDate("2025-01-01T10:00:00+02:00"))
        assertNull(PropfindParser.parseHttpDate("Sunday, 06-Nov-94 08:49:37 PST"))

        val now = 1_700_000_000_000L
        // Retry-After with a non-GMT date is rejected rather than guessed.
        assertNull(RetryAfter.parseSeconds("Sun, 06 Nov 1994 08:49:37 PST", now))
        assertEquals(90L, RetryAfter.parseSeconds("Sun, 06 Nov 1994 08:49:37 GMT", 784111777000L - 90_000L))
        // Retry-After delta-seconds stays capped; the WebDavClient retry loop
        // additionally caps each sleep at 2 seconds (documented limitation).
        assertEquals(3600L, RetryAfter.parseSeconds("36000", now))
    }

    // ---- P1 fix 2: Expect 100-continue 417 fallback -------------------------

    @Test
    fun expect417IsRetriedOnceWithoutExpectPreservingCreateOnlySemantics() {
        val server = Expect417Server()
        try {
            val client = WebDavClient(
                server.baseUrl,
                "u", "p",
                expectContinue = true,
                connectTimeoutSeconds = 5,
                readTimeoutSeconds = 5,
            )
            client.put("a.txt", "hello".toRequestBody("text/plain".toMediaType()))
            val requests = server.awaitRequests(2)
            assertEquals(2, requests.size)
            assertEquals("100-continue", requests[0].headers["expect"])
            assertNull(requests[1].headers["expect"])
            assertEquals("hello", requests[1].body)
            assertEquals("*", requests[1].headers["if-none-match"])
            assertEquals(server.firstConnectionBodyBytes, 0)
        } finally {
            server.close()
        }
    }

    @Test
    fun expect417OnPutReplaceAlsoFallsBackAndPersistent417MapsClearly() {
        val server = Expect417Server(respond417OnFallback = true)
        try {
            val client = WebDavClient(
                server.baseUrl,
                "u", "p",
                expectContinue = true,
                connectTimeoutSeconds = 5,
                readTimeoutSeconds = 5,
            )
            val e = assertThrows(IOException::class.java) {
                client.putReplace("a.txt", "hello".toRequestBody("text/plain".toMediaType()), "\"etag\"")
            }
            val mapped = e as com.webdavsync.sync.HttpStatusException
            assertEquals(417, mapped.code)
            assertTrue(mapped.message!!.contains("Expect header (417)"))
            val requests = server.awaitRequests(2)
            assertEquals("100-continue", requests[0].headers["expect"])
            assertNull(requests[1].headers["expect"])
            assertEquals("\"etag\"", requests[1].headers["if-match"])
        } finally {
            server.close()
        }
    }

    @Test
    fun allNonRetryable4xxAnd207RealHttpStatusFailuresAreNeverRecovered() {
        val explicitCodes = listOf(
            207, 400, 401, 403, 404, 405, 407, 409, 411, 412, 413, 415, 416,
            417, 422, 423, 424, 426, 428, 429, 431, 451, 507,
        )
        for (code in explicitCodes) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = com.webdavsync.data.SyncMode.UPLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
            // The body was fully sent and the server stored identical bytes,
            // yet an explicit status must never be "recovered" via HEAD.
            f.remote.failPutAfterBody = { path, written ->
                f.remote.files[path] = written
                HttpStatusException(code, "PUT sync/a.txt: HTTP $code")
            }
            val summary = runBlocking { f.engine.runAll() }
            assertEquals("code $code uploaded", 0, summary.uploaded)
            assertEquals("code $code errors", 1, summary.errors)
            assertTrue("code $code records", f.store.state.syncedFiles.isEmpty())
            val log = f.store.state.logs.single().message
            assertFalse(
                "code $code should not run ambiguous hash-recovery: $log",
                log.contains("cannot confirm uploaded content hash after recovery"),
            )
        }
    }

    @Test
    fun timeout5xxAndNetworkUploadFailuresRemainAmbiguousAndCanRecover() {
        val ambiguous = listOf(
            HttpStatusException(408, "PUT sync/a.txt: timeout (408)"),
            HttpStatusException(500, "PUT sync/a.txt: server answered HTTP 500"),
            HttpStatusException(503, "PUT sync/a.txt: unavailable (503)"),
            IOException("network timeout"),
        )
        for (failure in ambiguous) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = com.webdavsync.data.SyncMode.UPLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
            f.remote.failPutAfterBody = { path, written ->
                f.remote.files[path] = written
                failure
            }
            val summary = runBlocking { f.engine.runAll() }
            assertEquals("${failure::class.simpleName}/${failure.message} uploaded", 1, summary.uploaded)
            assertEquals("${failure::class.simpleName}/${failure.message} errors", 0, summary.errors)
            assertEquals(1, f.store.state.syncedFiles.size)
        }
    }

    // ---- P2 fix 6: injected OkHttp preservation + forced no redirects -------

    @Test
    fun injectedHttpTimeoutsAndNoRedirectEnforcement() {
        val customHttp = OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(11, TimeUnit.SECONDS)
            .writeTimeout(13, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val client = WebDavClient("https://dav.example.com/dav", "u", "p", http = customHttp)
        val derived = okHttpOf(client)
        assertEquals(7_000, derived.connectTimeoutMillis)
        assertEquals(11_000, derived.readTimeoutMillis)
        assertEquals(13_000, derived.writeTimeoutMillis)
        assertFalse(derived.followRedirects)
        assertFalse(derived.followSslRedirects)
        // Caller's base client is not mutated.
        assertTrue(customHttp.followRedirects)

        val overridden = WebDavClient(
            "https://dav.example.com/dav", "u", "p",
            http = customHttp,
            connectTimeoutSeconds = 5,
            readTimeoutSeconds = 30,
            writeTimeoutSeconds = 45,
        )
        val overriddenDerived = okHttpOf(overridden)
        assertEquals(5_000, overriddenDerived.connectTimeoutMillis)
        assertEquals(30_000, overriddenDerived.readTimeoutMillis)
        assertEquals(45_000, overriddenDerived.writeTimeoutMillis)
    }

    @Test
    fun maxRequestAttemptsSemanticsAndProfileClamping() {
        // Profile maxRequestAttempts: 1 = single attempt; 2 = default two attempts.
        val profile = com.webdavsync.data.ServerProfile(
            "p1", "Home", "https://h/dav", "me", "enc",
            maxRequestAttempts = 0,
        )
        assertEquals(1, WebDavClientConfig.fromProfile(profile, "pw").maxRequestAttempts)
        assertEquals(
            10,
            WebDavClientConfig.fromProfile(profile.copy(maxRequestAttempts = 99), "pw").maxRequestAttempts,
        )
        assertEquals(
            2,
            WebDavClientConfig.fromProfile(profile.copy(maxRequestAttempts = 2), "pw").maxRequestAttempts,
        )
        assertNotNull(WebDavClientConfig.fromProfile(profile, "pw").create())
    }

    // ---- strict parser consistency + batching caps --------------------------

    @Test
    fun listingParserRequiresStrictHttpStatusLines() {
        fun entry(statusXml: String): String =
            "<d:response><d:href>/dav/a.txt</d:href><d:propstat><d:prop>" +
                "<d:getcontentlength>42</d:getcontentlength><d:resourcetype/>" +
                "</d:prop>$statusXml</d:propstat></d:response>"

        val valid = PropfindParser.parse(
            multistatus(entry("<d:status>HTTP/1.1 200 OK</d:status>")),
        ).single()
        assertEquals(42L, valid.size)

        val notFound = PropfindParser.parse(
            multistatus(entry("<d:status>HTTP/1.1 404 Not Found</d:status>")),
        ).single()
        assertEquals(-1L, notFound.size)

        val malformed = PropfindParser.parse(
            multistatus(entry("<d:status>garbage 200 OK</d:status>")),
        ).single()
        assertEquals(-1L, malformed.size)

        val missingStatus = PropfindParser.parse(
            multistatus(entry("")),
        ).single()
        assertEquals(-1L, missingStatus.size)

        val rootMalformed = multistatus(
            "<d:response><d:href>/dav/</d:href><d:propstat><d:prop>" +
                "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                "<d:status>not-http</d:status></d:propstat></d:response>",
        )
        val rootBad = PropfindParser.parseRootCapabilityResult(rootMalformed, "/dav")
        assertEquals(true, rootBad.rootEntryFound)
        assertNull(rootBad.props)
        assertTrue(rootBad.diagnosis!!.contains("malformed propstat status"))

        val rootMissingStatus = multistatus(
            "<d:response><d:href>/dav/</d:href><d:propstat><d:prop>" +
                "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                "</d:propstat></d:response>",
        )
        val rootMissing = PropfindParser.parseRootCapabilityResult(rootMissingStatus, "/dav")
        assertNull(rootMissing.props)
        assertTrue(rootMissing.diagnosis!!.contains("missing its status line"))

        val rootValid = PropfindParser.parseRootCapabilityResult(
            multistatus(
                "<d:response><d:href>/dav/</d:href><d:propstat><d:prop>" +
                    "<d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                    "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
            ),
            "/dav",
        )
        assertTrue(rootValid.props!!.isCollection)
    }

    @Test
    fun multistatusFailureMessageCapsCountAndTotalDetailLength() {
        val server = MockWebServer()
        server.start()
        try {
            val responses = buildString {
                repeat(40) { i ->
                    append(
                        "<d:response><d:href>/dav/item-$i.txt</d:href>" +
                            "<d:status>HTTP/1.1 423 Locked</d:status></d:response>",
                    )
                }
            }
            val body = """<d:multistatus xmlns:d="DAV:">$responses</d:multistatus>"""
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            val client = WebDavClient(server.url("/dav").toString(), "u", "p")
            val e = assertThrows(IOException::class.java) { client.delete("a.txt") }
            val message = e.message!!
            assertTrue(message.contains("partial failure (207)"))
            assertTrue(message.contains("more failure(s)"))
            assertTrue("message too long: ${message.length}", message.length <= 4096 + 120)
            val listed = Regex("/dav/item-\\d+\\.txt").findAll(message).count()
            assertTrue("expected <=10 listed failures, got $listed", listed <= 10)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun requireHttpsAndEmbeddedCredentialsAreValidatedBeforeTlsProxyOrKeyMaterial() {
        val httpsError = assertThrows(IllegalArgumentException::class.java) {
            WebDavClient(
                "http://example.com/dav", "u", "p",
                requireHttps = true,
                proxyType = "FTP", proxyHost = "bad", proxyPort = 1,
                customCaPem = "not a ca",
                clientP12Base64 = "not base64 p12",
                clientCertPassword = "pw",
                pinnedCertSha256 = "not-a-pin",
            )
        }
        assertTrue(httpsError.message!!.contains("HTTPS is required"))
        assertFalse(httpsError.message!!.contains("proxy", ignoreCase = true))

        val credsError = assertThrows(IllegalArgumentException::class.java) {
            WebDavClient(
                "https://alice:secret@example.com/dav", "alice", "secret",
                requireHttps = true,
                proxyType = "HTTP", proxyHost = "proxy", proxyPort = 8080,
                customCaPem = "not a ca",
            )
        }
        assertTrue(credsError.message!!.contains("must not contain a username or password"))
    }

    // ---- raw 417 listener ---------------------------------------------------

    private data class CapturedPut(
        val headers: Map<String, String>,
        val body: String,
    )

    private class Expect417Server(
        private val respond417OnFallback: Boolean = false,
    ) : java.io.Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val requests = CopyOnWriteArrayList<CapturedPut>()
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
                    val headers = lines.drop(1).mapNotNull { line ->
                        val colon = line.indexOf(':')
                        if (colon < 0) null
                        else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
                    }.toMap()
                    val expect = headers["expect"]
                    val requestIndex = requests.size
                    val force417 = if (requestIndex == 0) expect != null else respond417OnFallback
                    if (force417) {
                        if (requestIndex == 0) {
                            // Actually probe whether any body bytes were sent
                            // before we answer 417 (OkHttp waits for 100/417).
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
                                            try {
                                                val b = input.read()
                                                if (b < 0) break
                                                captured.write(b)
                                            } catch (_: java.net.SocketTimeoutException) {
                                                break
                                            }
                                        }
                                    }
                                }
                            } catch (_: java.net.SocketTimeoutException) {
                                // Expected: client sends no body until 100 Continue.
                            }
                            socket.soTimeout = 5_000
                            firstConnectionBodyBytes = captured.size()
                        }
                        requests += CapturedPut(headers, "")
                        socket.getOutputStream().write(
                            ("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                        )
                        socket.getOutputStream().flush()
                        continue
                    }
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = if (length > 0) input.readNBytes(length).toString(Charsets.UTF_8) else ""
                    requests += CapturedPut(headers, body)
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

        fun awaitRequests(count: Int): List<CapturedPut> {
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
    }

}
