package com.webdavsync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.RetryAfterTracker
import com.webdavsync.sync.ServerCapabilities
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
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
        assertTrue(caps.unlockSupported)
        assertTrue(caps.copySupported)
        assertTrue(caps.moveSupported)
        assertTrue(caps.copyMoveSupported)
        assertTrue(caps.mkcolSupported)
        assertTrue(caps.deleteSupported)
        assertTrue(caps.putSupported)
        assertTrue(caps.quotaSupported)
        assertEquals(1000000L, caps.quotaAvailableBytes)
        assertEquals(250L, caps.quotaUsedBytes)
        assertEquals(setOf("sync-collection"), caps.supportedReports)
        assertNull(caps.checksumSupported)
        assertNull(caps.digestChecksumSupported)
        assertNull(caps.partialPutSupported)
        assertTrue(caps.notes.any { it.contains("Partial PUT") })
        assertTrue(caps.notes.any { it.contains("Digest/checksum") })
        assertTrue(caps.notes.any { it.contains("sync-collection is advertised") })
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
        assertTrue(body.contains("supportedlock"))
        assertTrue(body.contains("lockdiscovery"))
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
        val primaryBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><supported-report-set/>" +
            "<supportedlock/><lockdiscovery/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"
        val legacyBody = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>" +
            "<propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><supported-report-set/>" +
            "<supportedlock/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(405))
        // Depth 0 is retried once with the legacy body when the new body is
        // rejected with 405; both rejections then trigger the Depth 1 fallback.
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
        assertEquals(4, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        val depth0 = takeRequest()
        assertEquals("PROPFIND", depth0.method)
        assertEquals("0", depth0.getHeader("Depth"))
        assertEquals(primaryBody, depth0.body.readUtf8())
        val depth0Legacy = takeRequest()
        assertEquals("PROPFIND", depth0Legacy.method)
        assertEquals("0", depth0Legacy.getHeader("Depth"))
        assertEquals(legacyBody, depth0Legacy.body.readUtf8())
        val depth1 = takeRequest()
        assertEquals("PROPFIND", depth1.method)
        assertEquals("1", depth1.getHeader("Depth"))
        assertEquals(primaryBody, depth1.body.readUtf8())
    }

    @Test
    fun methodNotAllowedForOptionsAndAllPropfindDepthsIsReported() {
        server.enqueue(MockResponse().setResponseCode(405))
        // Depth 0: new body then legacy-body retry; Depth 1: same fallback.
        repeat(4) { server.enqueue(MockResponse().setResponseCode(405)) }

        val caps = client.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("OPTIONS /: method not allowed (405)") })
        assertTrue(caps.errors.any { it.contains("PROPFIND /: method not allowed (405)") })
        assertFalse(caps.propfindRootOk)
        assertFalse(caps.depth0Supported)
        assertFalse(caps.depth1Supported)
        assertTrue(caps.notes.any { it.contains("Depth 0 PROPFIND unsupported") })
        assertEquals(5, server.requestCount)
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

    @Test
    fun supportedLockAndAllowUnlockDriveDeepCapabilities() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("DAV", "1")
                .addHeader("Allow", "OPTIONS, PROPFIND, COPY, UNLOCK"),
        )
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:supportedlock><d:lockentry>" +
                    "<d:lockscope><d:shared/></d:lockscope>" +
                    "<d:locktype><d:write/></d:locktype>" +
                    "</d:lockentry></d:supportedlock>" +
                    "<d:quota-available-bytes>42</d:quota-available-bytes>" +
                    "<d:quota-used-bytes>oops</d:quota-used-bytes>",
            ),
        )
        val caps = client.probeCapabilities()
        assertEquals(setOf(1), caps.davClasses)
        assertTrue(caps.lockSupported)
        assertTrue(caps.unlockSupported)
        assertTrue(caps.copySupported)
        assertFalse(caps.moveSupported)
        assertFalse(caps.copyMoveSupported)
        assertTrue(caps.quotaSupported)
        assertEquals(42L, caps.quotaAvailableBytes)
        assertNull(caps.quotaUsedBytes)
        assertNull(caps.digestChecksumSupported)
        assertNull(caps.partialPutSupported)
        assertTrue(caps.notes.any { it.contains("supportedlock advertises") && it.contains("shared") })
        assertEquals(false, caps.exclusiveWriteLockSupported)
        assertEquals(true, caps.sharedWriteLockSupported)
        assertEquals(false, caps.lockDiscoverySupported)
        assertFalse(caps.lockCoordinationSupported)
        assertTrue(caps.errors.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun malformedOrMissingDeepPropsAreHandledFailSafe() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("DAV", "1")
                .addHeader("Allow", "OPTIONS, PROPFIND"),
        )
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:supportedlock><d:lockentry>" +
                    "<d:lockscope><d:unknown/></d:lockscope>" +
                    "<d:locktype><d:write/></d:locktype>" +
                    "</d:lockentry></d:supportedlock>" +
                    "<d:quota-available-bytes>bad</d:quota-available-bytes>",
            ),
        )
        val caps = client.probeCapabilities()
        assertFalse(caps.lockSupported)
        assertFalse(caps.unlockSupported)
        assertFalse(caps.copySupported)
        assertFalse(caps.moveSupported)
        assertTrue(caps.quotaSupported)
        assertNull(caps.quotaAvailableBytes)
        assertNull(caps.quotaUsedBytes)
        assertTrue(caps.notes.any { it.contains("did not contain a recognized write lock entry") })
        assertTrue(caps.errors.isEmpty())

        server.enqueue(optionsOk())
        server.enqueue(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>"))
        val minimal = client.probeCapabilities()
        assertFalse(minimal.lockSupported)
        assertFalse(minimal.quotaSupported)
        assertNull(minimal.quotaAvailableBytes)
        assertTrue(minimal.notes.none { it.contains("supportedlock advertises") })
    }

    @Test
    fun depthOneFallbackStillParsesDeepProperties() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("DAV", "1, 2")
                .addHeader("Allow", "OPTIONS, PROPFIND, COPY, MOVE, LOCK, UNLOCK"),
        )
        server.enqueue(MockResponse().setResponseCode(405))
        // Retry of the rejected Depth 0 body with the legacy body.
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(
            rootMultistatus(
                "<d:resourcetype><d:collection/></d:resourcetype>" +
                    "<d:supported-report-set><d:supported-report><d:report>" +
                    "<d:sync-collection/></d:report></d:supported-report></d:supported-report-set>" +
                    "<d:supportedlock><d:lockentry>" +
                    "<d:lockscope><d:exclusive/></d:lockscope>" +
                    "<d:locktype><d:write/></d:locktype>" +
                    "</d:lockentry></d:supportedlock>" +
                    "<d:quota-available-bytes>99</d:quota-available-bytes>",
            ),
        )
        val caps = client.probeCapabilities()
        assertFalse(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.syncCollectionSupported)
        assertTrue(caps.lockSupported)
        assertTrue(caps.unlockSupported)
        assertTrue(caps.copyMoveSupported)
        assertTrue(caps.quotaSupported)
        assertEquals(99L, caps.quotaAvailableBytes)
        assertTrue(caps.notes.any { it.contains("Depth 1 works") })
        assertTrue(caps.notes.any { it.contains("exclusive") })
        assertTrue(caps.errors.isEmpty())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun newCapabilityFieldsRoundTripAndLegacyCapabilityJsonDefaults() {
        val report = ServerCapabilities(
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            lockSupported = true,
            unlockSupported = true,
            copySupported = true,
            moveSupported = true,
            partialPutSupported = false,
            digestChecksumSupported = true,
            supportedReports = setOf("sync-collection"),
        )
        val profile = ServerProfile(
            id = "p1",
            name = "NAS",
            baseUrl = "https://nas.local/dav",
            username = "me",
            encryptedPassword = "enc",
            lastCapabilities = report,
            lastCapabilitiesAtEpochMs = 1_700_000_000_000L,
        )
        val roundTripped = StateCodec.decodeProfiles(StateCodec.encodeProfiles(listOf(profile)))
        assertTrue(roundTripped.ok)
        assertEquals(profile, roundTripped.value.single())
        assertEquals(report, roundTripped.value.single().lastCapabilities)

        val legacy = StateCodec.decodeProfiles(
            """[{"id":"p2","name":"Old","baseUrl":"https://h/dav","username":"u","encryptedPassword":"e","lastCapabilities":{"propfindRootOk":true,"copySupported":true}}]""",
        )
        assertTrue(legacy.ok)
        val caps = legacy.value.single().lastCapabilities!!
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.copySupported)
        assertFalse(caps.unlockSupported)
        assertFalse(caps.moveSupported)
        assertFalse(caps.copyMoveSupported)
        assertNull(caps.partialPutSupported)
        assertNull(caps.digestChecksumSupported)
        assertTrue(caps.supportedReports.isEmpty())
    }

    @Test
    fun probe429RecordsCooldownAndRespectsItForNextProbeRequest() {
        var mono = 1_700_000_000_000L
        var wall = mono
        val sleeps = mutableListOf<Long>()
        val cooldownClient = WebDavClient(
            server.url("/dav/").toString(), "u", "p",
            globalBackoffMaxSeconds = 5L,
            backoffClockMs = { mono },
            backoffWallClockMs = { wall },
            backoffSleepMs = { ms -> sleeps += ms; mono += ms; wall += ms },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "2"))
        server.enqueue(rootMultistatus("<d:resourcetype><d:collection/></d:resourcetype>"))

        val caps = cooldownClient.probeCapabilities()

        assertTrue(caps.errors.any { it.contains("rate limited (429)") })
        assertTrue(caps.propfindRootOk)
        assertTrue(caps.depth0Supported)
        assertEquals(2_000L, sleeps.sum())
        assertTrue(sleeps.all { it <= RetryAfterTracker.WAIT_CHUNK_MS })
        assertEquals(2, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        assertEquals("PROPFIND", takeRequest().method)

        // Cooldown was observed by the probe and has expired in fake time.
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "3"))
        assertEquals(com.webdavsync.sync.HeadResult.Size(3), cooldownClient.head("x.bin"))
        assertEquals(2_000L, sleeps.sum())
        assertEquals(3, server.requestCount)
        takeRequest()
    }

    @Test
    fun probeCooldownWaitIsCancellablePromptly() {
        val entered = CountDownLatch(1)
        val cooldownClient = WebDavClient(
            server.url("/dav/").toString(), "u", "p",
            globalBackoffMaxSeconds = 30L,
            backoffSleepMs = { ms ->
                entered.countDown()
                Thread.sleep(ms)
            },
        )
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30"))
        assertEquals(429, (cooldownClient.head("a.bin") as com.webdavsync.sync.HeadResult.Failed).code)
        assertEquals(1, server.requestCount)

        val result = AtomicReference<ServerCapabilities?>()
        val failure = AtomicReference<Throwable?>()
        val probeThread = Thread {
            try {
                result.set(cooldownClient.probeCapabilities())
            } catch (e: Throwable) {
                failure.set(e)
            }
        }.also { it.start() }
        assertTrue("probe did not enter cooldown wait", entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        probeThread.interrupt()
        probeThread.join(2_000)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertFalse("probe blocked in cooldown", probeThread.isAlive)
        assertTrue("probe cancel latency ${elapsedMs}ms", elapsedMs < 1_500L)
        assertNull(result.get())
        assertTrue(
            "expected cancellation, got ${failure.get()}",
            failure.get() is CancellationException,
        )
        assertEquals(1, server.requestCount)
        takeRequest()
    }
}
