package com.webdavsync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.DavLock
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.WebDavClient
import com.webdavsync.ui.ServerSettingsUi
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * DAV-07 L2 persisted lock capability state, strict PROPFIND probe parsing,
 * fail-closed derivation and advisory report/share wording. No LOCK/UNLOCK
 * request is ever issued by the probe or engine; no tokens/hrefs persist.
 */
class DavLockCapabilityTest {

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

    private fun optionsOk(
        dav: String = "1, 2",
        allow: String = "OPTIONS, PROPFIND, LOCK, UNLOCK",
    ): MockResponse = MockResponse().setResponseCode(200)
        .addHeader("DAV", dav)
        .addHeader("Allow", allow)

    private fun propstat(status: String, props: String): String =
        "<d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 $status</d:status></d:propstat>"

    private fun root207(
        vararg propstats: String,
        href: String = "/dav/",
    ): MockResponse = MockResponse()
        .setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(
            """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""" +
                "<d:response><d:href>$href</d:href>${propstats.joinToString("")}</d:response>" +
                "</d:multistatus>",
        )

    private fun rootProps(vararg props: String): String = propstat(
        "200 OK",
        "<d:resourcetype><d:collection/></d:resourcetype>" + props.joinToString(""),
    )

    private fun lockEntry(scope: String): String =
        "<d:lockentry><d:lockscope><d:$scope/></d:lockscope>" +
            "<d:locktype><d:write/></d:locktype></d:lockentry>"

    private fun supportedLock(vararg scopes: String): String =
        "<d:supportedlock>${scopes.joinToString("") { lockEntry(it) }}</d:supportedlock>"

    private fun activeLockXml(
        scope: String = "exclusive",
        tokenHref: String = "urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4",
        lockRoot: String? = "/dav/a.txt",
    ): String {
        val root = lockRoot?.let { "<d:lockroot><d:href>$it</d:href></d:lockroot>" }.orEmpty()
        return "<d:activelock><d:locktype><d:write/></d:locktype>" +
            "<d:lockscope><d:$scope/></d:lockscope><d:depth>0</d:depth>" +
            "<d:locktoken><d:href>$tokenHref</d:href></d:locktoken>$root</d:activelock>"
    }

    private fun probeWith(
        root: MockResponse,
        options: MockResponse = optionsOk(),
    ): ServerCapabilities {
        val before = server.requestCount
        server.enqueue(options)
        server.enqueue(root)
        val caps = client.probeCapabilities()
        assertTrue(caps.errors.isEmpty())
        assertEquals(before + 2, server.requestCount)
        val first = takeRequest()
        val second = takeRequest()
        assertEquals("OPTIONS", first.method)
        assertEquals("PROPFIND", second.method)
        assertEquals("0", second.getHeader("Depth"))
        val body = second.body.readUtf8()
        assertTrue(body.contains("<supportedlock/>"))
        assertTrue(body.contains("<lockdiscovery/>"))
        // Probe is strictly non-mutating: never issues LOCK/UNLOCK.
        assertFalse(first.method == "LOCK" || second.method == "LOCK")
        return caps
    }

    // ---- model / persistence -------------------------------------------------

    @Test
    fun modelDefaultsAndDerivedCoordinationAreFailClosed() {
        val defaults = ServerCapabilities()
        assertNull(defaults.exclusiveWriteLockSupported)
        assertNull(defaults.sharedWriteLockSupported)
        assertNull(defaults.lockDiscoverySupported)
        assertFalse(defaults.lockCoordinationSupported)
        assertFalse(defaults.lockSupported)
        assertFalse(defaults.unlockSupported)

        val proven = ServerCapabilities(
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            lockDiscoverySupported = true,
        )
        assertTrue(proven.lockCoordinationSupported)
        // Every prerequisite is mandatory; null/unknown/false fails closed.
        assertFalse(proven.copy(unlockSupported = false).lockCoordinationSupported)
        assertFalse(proven.copy(exclusiveWriteLockSupported = false).lockCoordinationSupported)
        assertFalse(proven.copy(exclusiveWriteLockSupported = null).lockCoordinationSupported)
        assertFalse(proven.copy(lockDiscoverySupported = false).lockCoordinationSupported)
        assertFalse(proven.copy(lockDiscoverySupported = null).lockCoordinationSupported)
        assertFalse(
            ServerCapabilities(
                unlockSupported = true,
                sharedWriteLockSupported = true,
                lockDiscoverySupported = true,
            ).lockCoordinationSupported,
        )

        // Persisted/forged coordination input is never trusted; only proof counts.
        val forgedTrue = ServerCapabilities(
            unlockSupported = false,
            exclusiveWriteLockSupported = false,
            lockDiscoverySupported = false,
            lockCoordinationSupported = true,
        )
        assertFalse(forgedTrue.lockCoordinationSupported)
        val forgedFalse = ServerCapabilities(
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            lockDiscoverySupported = true,
            lockCoordinationSupported = false,
        )
        assertTrue(forgedFalse.lockCoordinationSupported)
        assertFalse(proven.copy(lockCoordinationSupported = false).lockCoordinationSupported.not())
        assertFalse(proven.copy(unlockSupported = false, lockCoordinationSupported = true).lockCoordinationSupported)
    }

    @Test
    fun capabilityReportRoundTripsLegacyAndCorruptJsonFailsClosed() {
        val report = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "LOCK", "UNLOCK"),
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = true,
            lockDiscoverySupported = true,
            lockCoordinationSupported = true,
            supportedReports = setOf("sync-collection"),
        )
        assertTrue(report.lockCoordinationSupported)
        val profile = ServerProfile(
            id = "p1",
            name = "NAS",
            baseUrl = "https://nas.local/dav",
            username = "me",
            encryptedPassword = "enc",
            lastCapabilities = report,
            lastCapabilitiesAtEpochMs = 1_700_000_000_000L,
        )
        val encoded = StateCodec.encodeProfiles(listOf(profile))
        assertTrue(encoded.contains("\"exclusiveWriteLockSupported\":true"))
        assertTrue(encoded.contains("\"sharedWriteLockSupported\":true"))
        assertTrue(encoded.contains("\"lockDiscoverySupported\":true"))
        assertTrue(encoded.contains("\"lockCoordinationSupported\":true"))
        val roundTripped = StateCodec.decodeProfiles(encoded)
        assertTrue(roundTripped.ok)
        assertEquals(profile, roundTripped.value.single())
        assertEquals(report, roundTripped.value.single().lastCapabilities)

        // Legacy report JSON lacks all new fields: null scopes/discovery, false coordination,
        // while existing lockSupported/unlockSupported semantics stay intact.
        val legacy = StateCodec.decodeProfiles(
            """[{"id":"p2","name":"Old","baseUrl":"https://h/dav","username":"u","encryptedPassword":"e","lastCapabilities":{"propfindRootOk":true,"lockSupported":true,"unlockSupported":true,"copySupported":true}}]""",
        )
        assertTrue(legacy.ok)
        val legacyCaps = legacy.value.single().lastCapabilities!!
        assertTrue(legacyCaps.propfindRootOk)
        assertTrue(legacyCaps.lockSupported)
        assertTrue(legacyCaps.unlockSupported)
        assertTrue(legacyCaps.copySupported)
        assertNull(legacyCaps.exclusiveWriteLockSupported)
        assertNull(legacyCaps.sharedWriteLockSupported)
        assertNull(legacyCaps.lockDiscoverySupported)
        assertFalse(legacyCaps.lockCoordinationSupported)

        // Inconsistent persisted coordination true is normalized fail-closed.
        val normalized = StateCodec.decodeProfiles(
            """[{"id":"p3","name":"Forged","baseUrl":"https://h/dav","username":"u","encryptedPassword":"e","lastCapabilities":{"lockCoordinationSupported":true,"exclusiveWriteLockSupported":true,"lockDiscoverySupported":true,"unlockSupported":false}}]""",
        )
        assertTrue(normalized.ok)
        val normalizedCaps = normalized.value.single().lastCapabilities!!
        assertFalse(normalizedCaps.lockCoordinationSupported)
        assertFalse(
            StateCodec.encodeProfiles(normalized.value).contains("\"lockCoordinationSupported\":true"),
        )

        // Corrupt non-boolean lock capability fields fail profile decode closed.
        for (field in listOf(
            "\"exclusiveWriteLockSupported\":\"yes\"",
            "\"sharedWriteLockSupported\":1",
            "\"lockDiscoverySupported\":\"true\"",
            "\"lockCoordinationSupported\":0",
        )) {
            val corrupt = StateCodec.decodeProfiles(
                """[{"id":"p4","name":"Bad","baseUrl":"https://h/dav","username":"u","encryptedPassword":"e","lastCapabilities":{$field}}]""",
            )
            assertFalse("corrupt field should fail decode: $field", corrupt.ok)
            assertTrue(corrupt.value.isEmpty())
        }
    }

    @Test
    fun capabilityReportRoundTripsThroughConfigArchive() {
        val report = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("OPTIONS", "PROPFIND", "LOCK", "UNLOCK"),
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = false,
            lockDiscoverySupported = true,
            notes = listOf("supportedlock advertises write lock scope(s): exclusive (advisory; not used by sync engine)."),
        )
        val profile = ServerProfile(
            id = "p1",
            name = "NAS",
            baseUrl = "https://nas.local/dav",
            username = "me",
            encryptedPassword = "",
            lastCapabilities = report,
            lastCapabilitiesAtEpochMs = 1_700_000_000_000L,
        )
        val state = ConfigState(profiles = listOf(profile))
        val archive = ConfigArchive.export(
            state = state,
            passphrase = "correct horse battery staple",
            createdAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.8.0",
        )
        val imported = ConfigArchive.importArchive(archive, "correct horse battery staple")
        val caps = imported.state.profiles.single().lastCapabilities!!
        assertEquals(report, caps)
        assertTrue(caps.lockCoordinationSupported)
        assertEquals(true, caps.exclusiveWriteLockSupported)
        assertEquals(false, caps.sharedWriteLockSupported)
        assertEquals(true, caps.lockDiscoverySupported)
    }

    // ---- probe fixtures ------------------------------------------------------

    @Test
    fun probeParsesExclusiveSharedBothEmptyAndMalformedSupportedLock() {
        val exclusive = probeWith(
            root207(rootProps(supportedLock("exclusive"), "<d:lockdiscovery/>")),
        )
        assertTrue(exclusive.lockSupported)
        assertTrue(exclusive.unlockSupported)
        assertEquals(true, exclusive.exclusiveWriteLockSupported)
        assertEquals(false, exclusive.sharedWriteLockSupported)
        assertEquals(true, exclusive.lockDiscoverySupported)
        assertTrue(exclusive.lockCoordinationSupported)
        assertTrue(exclusive.notes.any { it.contains("supportedlock advertises") && it.contains("exclusive") })
        assertTrue(exclusive.notes.any { it.contains("advisory") && it.contains("not used by sync engine") })
        assertTrue(exclusive.notes.any { it.contains("lockdiscovery property is supported") })

        val shared = probeWith(
            root207(rootProps(supportedLock("shared"), "<d:lockdiscovery/>")),
        )
        assertEquals(false, shared.exclusiveWriteLockSupported)
        assertEquals(true, shared.sharedWriteLockSupported)
        assertEquals(true, shared.lockDiscoverySupported)
        assertFalse(shared.lockCoordinationSupported)
        assertTrue(shared.notes.any { it.contains("supportedlock advertises") && it.contains("shared") })

        val both = probeWith(
            root207(rootProps(supportedLock("exclusive", "shared"), "<d:lockdiscovery/>")),
        )
        assertEquals(true, both.exclusiveWriteLockSupported)
        assertEquals(true, both.sharedWriteLockSupported)
        assertEquals(true, both.lockDiscoverySupported)
        assertTrue(both.lockCoordinationSupported)

        val empty = probeWith(
            root207(rootProps("<d:supportedlock/>", "<d:lockdiscovery/>")),
        )
        assertEquals(false, empty.exclusiveWriteLockSupported)
        assertEquals(false, empty.sharedWriteLockSupported)
        assertEquals(true, empty.lockDiscoverySupported)
        assertFalse(empty.lockCoordinationSupported)
        assertTrue(empty.notes.any { it.contains("did not contain a recognized write lock entry") })

        val malformed = probeWith(
            root207(
                rootProps(
                    "<d:supportedlock><d:lockentry><d:lockscope><d:exclusive/></d:lockscope></d:lockentry></d:supportedlock>",
                    "<d:lockdiscovery/>",
                ),
            ),
        )
        assertEquals(false, malformed.exclusiveWriteLockSupported)
        assertEquals(false, malformed.sharedWriteLockSupported)
        assertEquals(true, malformed.lockDiscoverySupported)
        assertFalse(malformed.lockCoordinationSupported)
        assertTrue(malformed.notes.any { it.contains("malformed") })
    }

    @Test
    fun probeParsesLockDiscoveryEmptyActive404MalformedAndRcloneNoncompliance() {
        val validToken = "urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4"
        val active = probeWith(
            root207(
                rootProps(
                    supportedLock("exclusive"),
                    "<d:lockdiscovery>${activeLockXml(tokenHref = validToken, lockRoot = "/dav/a.txt")}</d:lockdiscovery>",
                ),
            ),
        )
        assertEquals(true, active.lockDiscoverySupported)
        assertTrue(active.lockCoordinationSupported)
        // Active lock details/tokens/hrefs are discarded and never persisted.
        assertFalse(active.toString().contains(validToken))
        assertFalse(active.toString().contains("/dav/a.txt"))
        assertTrue(active.notes.none { it.contains(validToken) || it.contains("/dav/a.txt") })

        // Discovery 404 while OPTIONS claims DAV 1,2 + LOCK/UNLOCK and
        // supportedlock advertises exclusive (rclone-style noncompliance):
        // capability stays fail-closed for coordination.
        val discovery404 = probeWith(
            root207(
                rootProps(supportedLock("exclusive")),
                propstat("404 Not Found", "<d:lockdiscovery/>"),
            ),
        )
        assertTrue(discovery404.lockSupported)
        assertTrue(discovery404.unlockSupported)
        assertEquals(true, discovery404.exclusiveWriteLockSupported)
        assertEquals(false, discovery404.lockDiscoverySupported)
        assertFalse(discovery404.lockCoordinationSupported)
        assertTrue(discovery404.notes.any { it.contains("lockdiscovery property is unavailable") })
        assertTrue(discovery404.notes.any { it.contains("research/deferred") || it.contains("Lock coordination is not proven") })

        val absent = probeWith(root207(rootProps(supportedLock("exclusive"))))
        assertEquals(false, absent.lockDiscoverySupported)
        assertFalse(absent.lockCoordinationSupported)

        val malformed = probeWith(
            root207(
                rootProps(
                    supportedLock("exclusive"),
                    "<d:lockdiscovery><d:activelock></d:activelock></d:lockdiscovery>",
                ),
            ),
        )
        assertEquals(false, malformed.lockDiscoverySupported)
        assertFalse(malformed.lockCoordinationSupported)
        assertTrue(malformed.notes.any { it.contains("lockdiscovery property is malformed") })

        // Bare numeric token from rclone is rejected by the strict L1 parser
        // even if presented in a 200 lockdiscovery propstat.
        val bareToken = probeWith(
            root207(
                rootProps(
                    supportedLock("exclusive"),
                    "<d:lockdiscovery>${activeLockXml(tokenHref = "1798727694")}</d:lockdiscovery>",
                ),
            ),
        )
        assertEquals(false, bareToken.lockDiscoverySupported)
        assertFalse(bareToken.lockCoordinationSupported)

        val supportedLock404 = probeWith(
            root207(
                propstat("404 Not Found", supportedLock("exclusive")),
                rootProps("<d:lockdiscovery/>"),
            ),
        )
        assertEquals(false, supportedLock404.exclusiveWriteLockSupported)
        assertEquals(false, supportedLock404.sharedWriteLockSupported)
        assertEquals(true, supportedLock404.lockDiscoverySupported)
        assertFalse(supportedLock404.lockCoordinationSupported)
    }

    @Test
    fun depthOneFallbackParsesStrictLockCapabilities() {
        server.enqueue(optionsOk())
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(root207(rootProps(supportedLock("exclusive"), "<d:lockdiscovery/>")))
        val caps = client.probeCapabilities()
        assertTrue(caps.errors.isEmpty())
        assertFalse(caps.depth0Supported)
        assertTrue(caps.depth1Supported)
        assertTrue(caps.propfindRootOk)
        assertEquals(true, caps.exclusiveWriteLockSupported)
        assertEquals(false, caps.sharedWriteLockSupported)
        assertEquals(true, caps.lockDiscoverySupported)
        assertTrue(caps.lockCoordinationSupported)
        assertEquals(3, server.requestCount)
        assertEquals("OPTIONS", takeRequest().method)
        val depth0 = takeRequest()
        assertEquals("PROPFIND", depth0.method)
        assertEquals("0", depth0.getHeader("Depth"))
        val depth1 = takeRequest()
        assertEquals("PROPFIND", depth1.method)
        assertEquals("1", depth1.getHeader("Depth"))
        assertTrue(depth0.body.readUtf8().contains("<lockdiscovery/>"))
        assertTrue(depth1.body.readUtf8().contains("<lockdiscovery/>"))
    }

    @Test
    fun davLockHelperSharedScopeAndCoordinationStayFailClosed() {
        val shared = DavLock.parseSupportedLock(
            """<D:supportedlock xmlns:D="DAV:"><D:lockentry><D:lockscope><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>""",
        )!!
        assertTrue(DavLock.supportsSharedWriteLock(shared))
        assertFalse(DavLock.supportsExclusiveWriteLock(shared))
        assertFalse(DavLock.supportsLockCoordination(shared, unlockSupported = true, lockDiscoverySupported = true))
        assertFalse(DavLock.supportsSharedWriteLock(null))
        assertTrue(
            DavLock.supportsLockCoordination(
                shared,
                unlockSupported = false,
                lockDiscoverySupported = true,
            ).not(),
        )
    }

    @Test
    fun reportAndShareWordingIncludeAdvisoryLockFactsWithoutSecrets() {
        val caps = ServerCapabilities(
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = false,
            lockDiscoverySupported = true,
            notes = listOf(
                "lock token <opaquelocktoken:secret> href /private/path https://user:pass@host.example/x",
            ),
            errors = listOf("redirect https://user:pass@host.example/private"),
        )
        assertTrue(caps.lockCoordinationSupported)
        val summary = ServerSettingsUi.capabilitySummary(caps)
        val lockSection = summary.sections.single { it.title == "Locking (advisory)" }
        assertTrue(lockSection.lines.any { it.startsWith("Exclusive write lock (supportedlock): Supported") })
        assertTrue(lockSection.lines.any { it.startsWith("Shared write lock (supportedlock): Not advertised") })
        assertTrue(lockSection.lines.any { it.startsWith("Lock discovery (lockdiscovery property): Supported") })
        assertTrue(lockSection.lines.any { it.startsWith("Lock coordination: Advertised") })
        assertTrue(lockSection.lines.any { it.contains("not used by sync engine") })
        assertTrue(summary.recommendations.any {
            it.contains("advisory") && it.contains("not used by sync engine")
        })
        val share = ServerSettingsUi.buildShareText(
            caps,
            serverName = "NAS https://user:pass@nas.example/private",
            probedAtEpochMs = 1_700_000_000_000L,
        )
        assertTrue(share.contains("Locking (advisory)"))
        assertTrue(share.contains("Exclusive write lock (supportedlock): Supported"))
        assertTrue(share.contains("Lock coordination: Advertised"))
        assertTrue(share.contains("research/deferred"))
        for (leak in listOf(
            "https://", "http://", "opaquelocktoken", "secret", "user:pass",
            "host.example", "/private", "password",
        )) {
            assertFalse("share leaked '$leak': $share", share.contains(leak))
        }
        assertEquals(
            share,
            ServerSettingsUi.capabilityReportClipboardText(
                caps,
                "NAS https://user:pass@nas.example/private",
                1_700_000_000_000L,
            ),
        )

        val unproven = ServerCapabilities(
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = false,
            sharedWriteLockSupported = true,
            lockDiscoverySupported = false,
        )
        val unprovenLines = ServerSettingsUi.capabilitySummary(unproven).sections
            .single { it.title == "Locking (advisory)" }.lines
        assertTrue(unprovenLines.any { it.startsWith("Exclusive write lock (supportedlock): Not advertised") })
        assertTrue(unprovenLines.any { it.startsWith("Shared write lock (supportedlock): Supported") })
        assertTrue(unprovenLines.any { it.startsWith("Lock discovery (lockdiscovery property): Unavailable") })
        assertTrue(unprovenLines.any { it.startsWith("Lock coordination: Not proven") })

        val unknown = ServerCapabilities().let(ServerSettingsUi::capabilitySummary)
            .sections.single { it.title == "Locking (advisory)" }.lines
        assertTrue(unknown.any { it.startsWith("Exclusive write lock (supportedlock): Unknown") })
        assertTrue(unknown.any { it.startsWith("Shared write lock (supportedlock): Unknown") })
        assertTrue(unknown.any { it.startsWith("Lock discovery (lockdiscovery property): Unknown") })
    }
}
