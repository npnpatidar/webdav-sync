package com.webdavsync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.ui.PendingCapability
import com.webdavsync.ui.ServerFormDraft
import com.webdavsync.ui.ServerSettingsUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.Base64

class ServerSettingsUiHelpersTest {

    @Test
    fun capabilitySummaryIncludesAllSectionsQuotaNotesAndErrors() {
        val caps = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "PUT", "DELETE"),
            serverHeader = "SabreDAV/4.7.0",
            msAuthorVia = "DAV",
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            syncCollectionSupported = true,
            lockSupported = true,
            copySupported = true,
            moveSupported = true,
            mkcolSupported = true,
            deleteSupported = true,
            putSupported = true,
            quotaSupported = true,
            quotaAvailableBytes = 1024L * 1024L,
            quotaUsedBytes = 512L,
            supportedReports = setOf("sync-collection"),
            notes = listOf("Informational note"),
            errors = listOf("Non-fatal error"),
        )
        val summary = ServerSettingsUi.capabilitySummary(caps)
        val titles = summary.sections.map { it.title }
        assertTrue(titles.containsAll(listOf(
            "Server", "DAV compliance", "Allowed methods", "PROPFIND depths",
            "ETag support", "Reports", "WebDAV methods", "Locking (advisory)",
            "Quota", "Notes", "Errors",
        )))
        val flat = summary.sections.flatMap { it.lines }
        assertTrue(flat.any { it.contains("SabreDAV/4.7.0") })
        assertTrue(flat.any { it.contains("DAV 1, DAV 2") })
        assertTrue(flat.any { it.contains("PROPFIND") })
        assertTrue(flat.any { it.contains("Depth 0") })
        assertTrue(flat.any { it.contains("Strong") })
        assertTrue(flat.any { it.contains("sync-collection: Advertised (not verified)") })
        assertTrue(flat.any { it.contains("LOCK: Supported") })
        assertTrue(flat.any { it.contains("COPY: Supported") })
        assertTrue(flat.any { it.contains("MOVE: Supported") })
        assertTrue(flat.any { it.contains("MKCOL: Supported") })
        assertTrue(flat.any { it.contains("PUT: Supported") })
        assertTrue(flat.any { it.contains("DELETE: Supported") })
        assertTrue(flat.any { it.contains("1.0 MiB") })
        assertTrue(flat.any { it.contains("512 B") })
        assertTrue(flat.contains("Informational note"))
        assertTrue(flat.contains("Non-fatal error"))
        assertTrue(summary.recommendations.any { it.contains("probe reported errors") })
        assertFalse(summary.recommendations.any { it.contains("Allow weak/missing ETag servers") })
    }

    @Test
    fun weakOrMissingEtagAndMissingDepth0ProduceRecommendedActions() {
        val weak = ServerCapabilities(
            propfindRootOk = true,
            depth0Supported = false,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
        )
        val summary = ServerSettingsUi.capabilitySummary(weak)
        assertTrue(
            summary.recommendations.any {
                it.contains("Allow weak/missing ETag servers") && it.contains("folder rule")
            },
        )
        assertTrue(
            summary.recommendations.any {
                it.contains("Depth 0") && (it.contains("compatibility", ignoreCase = true) ||
                    it.contains("compatible", ignoreCase = true))
            },
        )
        assertTrue(summary.recommendations.any { it.contains("sync-collection") })
        assertFalse(summary.sections.any { it.title == "Quota" })
        assertFalse(summary.sections.any { it.title == "Notes" })
        assertFalse(summary.sections.any { it.title == "Errors" })

        val missingProps = ServerCapabilities(
            propfindRootOk = false,
            depth0Supported = false,
            depth1Supported = false,
            etagSupported = false,
            etagStrength = null,
        )
        val missing = ServerSettingsUi.capabilitySummary(missingProps)
        assertTrue(missing.recommendations.any { it.contains("Allow weak/missing ETag servers") })
        assertTrue(missing.recommendations.any { it.contains("Depth 0", ignoreCase = true) && it.contains("failed", ignoreCase = true) })

        // Unknown ETag support (probe failed/unavailable) must not trigger the
        // weak/missing ETag recommendation.
        val unknownEtag = ServerCapabilities(
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = null,
            etagStrength = null,
            syncCollectionSupported = true,
        )
        assertFalse(
            ServerSettingsUi.recommendedActions(unknownEtag).any {
                it.contains("Allow weak/missing ETag servers")
            },
        )
    }

    @Test
    fun capabilitySummaryIncludesDeepCapabilitiesAndShareTextIsSafe() {
        val caps = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "PUT", "DELETE", "COPY", "LOCK", "UNLOCK"),
            serverHeader = "SabreDAV/4.7.0\r\nX-Injected: yes",
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            syncCollectionSupported = true,
            lockSupported = true,
            unlockSupported = true,
            copySupported = true,
            moveSupported = false,
            quotaSupported = true,
            quotaAvailableBytes = 1024L,
            partialPutSupported = null,
            digestChecksumSupported = null,
            supportedReports = setOf("sync-collection"),
        )
        val summary = ServerSettingsUi.capabilitySummary(caps)
        val flat = summary.sections.flatMap { it.lines }
        assertTrue(flat.any { it.contains("Partial PUT: Unknown") })
        assertTrue(flat.any { it.contains("Digest/checksum: Unknown") })
        assertTrue(flat.any { it.contains("UNLOCK: Supported") })
        assertTrue(flat.any { it.contains("COPY + MOVE: Not both advertised") })
        assertTrue(summary.recommendations.any { it.contains("MOVE") })
        assertFalse(summary.recommendations.any { it.contains("weak/missing ETag") })

        val share = ServerSettingsUi.buildShareText(
            caps,
            serverName = "My NAS\nInjected",
            probedAtEpochMs = 1_700_000_000_000L,
        )
        assertTrue(share.startsWith("WebDAV server capability report"))
        assertTrue(share.contains("Server: My NAS Injected"))
        assertTrue(share.contains("Last probed:"))
        assertTrue(share.contains("WebDAV methods"))
        assertTrue(share.contains("Recommended actions"))
        assertTrue(share.contains("Partial PUT: Unknown"))
        assertTrue(share.contains("reported at last connection test"))
        // Raw server-controlled headers are reduced to a safe presence flag.
        assertTrue(share.contains("Server header: Advertised"))
        assertFalse(share.contains("SabreDAV"))
        assertFalse(share.contains("X-Injected"))
        assertFalse(share.contains('\r'))
        assertTrue(share.lines().none { it.any { ch -> ch.isISOControl() } })
        assertTrue(share.lines().none { it.trim() == "Injected" })
        // Capability metadata only: no credentials/account fields are accepted.
        assertFalse(share.contains("password", ignoreCase = true))
        assertFalse(share.contains("Authorization", ignoreCase = true))
        assertFalse(share.contains("alice"))
        assertFalse(share.contains("s3cret"))
        assertEquals(share, ServerSettingsUi.capabilityReportClipboardText(
            caps,
            serverName = "My NAS\nInjected",
            probedAtEpochMs = 1_700_000_000_000L,
        ))
        assertEquals(share, ServerSettingsUi.capabilityReportShareText(
            caps,
            serverName = "My NAS\nInjected",
            probedAtEpochMs = 1_700_000_000_000L,
        ))

        val missing = ServerCapabilities(propfindRootOk = true, depth0Supported = true)
        val missingRecs = ServerSettingsUi.recommendedActions(missing)
        assertTrue(missingRecs.any { it.contains("locking") })
        assertTrue(missingRecs.any { it.contains("COPY") })
        assertTrue(missingRecs.any { it.contains("MOVE") })

        val huge = ServerCapabilities(
            serverHeader = "X".repeat(5000) + "\nY",
            notes = List(50) { "note $it " + "z".repeat(500) },
        )
        val hugeShare = ServerSettingsUi.buildShareText(huge, serverName = "n".repeat(500))
        assertTrue(hugeShare.length <= ServerSettingsUi.MAX_REPORT_TOTAL_CHARS)
        assertFalse(hugeShare.contains('\r'))
        assertFalse(hugeShare.contains("XXXX"))
        assertFalse(hugeShare.contains("zzzz"))
        assertTrue(hugeShare.contains("50 observation(s) omitted from share."))
        val serverLine = hugeShare.lines().first { it.startsWith("Server: ") }
        assertTrue(serverLine.endsWith("…"))
        assertTrue(serverLine.length <= ServerSettingsUi.MAX_SHARE_SERVER_NAME_CHARS + 9)
    }

    @Test
    fun shareTextStrictlyRedactsServerUrlsHostsPathsUsernamesAndUnicode() {
        val caps = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "GET", "WEIRD/../secret", "ALICE_USER"),
            serverHeader = "nginx/1.2.3 https://alice:s3cret@dav.example.com/private/path?token=abc " +
                "\u2028evil \u202Euser",
            msAuthorVia = "DAV https://bob@host.example/secret",
            propfindRootOk = false,
            syncCollectionSupported = true,
            supportedReports = setOf("sync-collection", "custom/user/report"),
            notes = listOf(
                "redirect to https://user:pass@nas.example.com/secret/path?x=1\u2028line2\u0000",
            ),
            errors = listOf(
                "PROPFIND /: redirect to https://alice:secret@server.example.com/dav/files/alice/" +
                    "private?token=123 (username alice)",
            ),
        )
        val serverName = "My NAS\n\u202Eevil\u0000 https://user:pass@host.example/private"
        val share = ServerSettingsUi.buildShareText(
            caps,
            serverName = serverName,
            probedAtEpochMs = 1_700_000_000_000L,
        )
        for (leak in listOf(
            "https://", "http://", "alice", "s3cret", "secret", "dav.example.com",
            "nas.example.com", "server.example.com", "host.example", "/dav/", "/private",
            "token=123", "token=abc", "user:pass", "bob", "nginx", "WEIRD", "ALICE_USER",
            "custom/user/report", "\u2028", "\u2029", "\u202E", "\u2066", "\u200B",
            "\u0000", "\r",
        )) {
            assertFalse("share leaked '$leak': $share", share.contains(leak))
        }
        assertTrue(share.contains("sync-collection: Advertised (not verified)"))
        assertTrue(share.contains("PROPFIND"))
        assertTrue(share.contains("1 probe error(s) omitted from share."))
        assertTrue(share.contains("observation(s) omitted from share."))
        assertTrue(share.lines().none { it.any { ch -> ch.isISOControl() } })
        assertEquals(
            share,
            ServerSettingsUi.capabilityReportClipboardText(
                caps, serverName, 1_700_000_000_000L,
            ),
        )
        assertEquals(
            share,
            ServerSettingsUi.capabilityReportShareText(
                caps, serverName, 1_700_000_000_000L,
            ),
        )

        // capabilitySummary is sanitized with the same strict/Unicode pipeline.
        val summary = ServerSettingsUi.capabilitySummary(caps)
        val flat = (summary.sections.flatMap { listOf(it.title) + it.lines } +
            summary.recommendations).joinToString("\n")
        for (leak in listOf(
            "https://", "s3cret", "user:pass", "dav.example.com", "nas.example.com",
            "server.example.com", "/private", "token=123", "\u2028", "\u202E", "\u0000",
        )) {
            assertFalse("summary leaked '$leak': $flat", flat.contains(leak))
        }
        assertTrue(flat.lines().all { it.length <= ServerSettingsUi.MAX_REPORT_LINE_CHARS + 1 })
    }

    @Test
    fun shareTextStripsUnicodeControlsAndTruncatesSurrogatesSafely() {
        val caps = ServerCapabilities(propfindRootOk = true, depth0Supported = true)
        val controls = "Name\u2028Line\u2029Para\u202Eoverride\u2066iso\u200Bzw" +
            "\u061C\u180E\u0000\u0007\u007F\u009F\r\nEnd"
        val decomposed = ServerSettingsUi.buildShareText(caps, serverName = controls)
        assertFalse(decomposed.contains('\u2028'))
        assertFalse(decomposed.contains('\u2029'))
        assertFalse(decomposed.contains('\u202E'))
        assertFalse(decomposed.contains('\u2066'))
        assertFalse(decomposed.contains('\u200B'))
        assertFalse(decomposed.contains('\u061C'))
        assertFalse(decomposed.contains('\u180E'))
        assertTrue(decomposed.lines().all { line ->
            line.none { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }
        })
        assertTrue(decomposed.contains("Name Line Paraoverrideisozw End"))
        assertTrue(decomposed.lines().all { !it.any { ch -> Character.getType(ch) == Character.FORMAT.toInt() } })
        assertNoLoneSurrogates(decomposed)

        // Unpaired surrogates become U+FFFD; valid pairs survive.
        val surrogate = ServerSettingsUi.buildShareText(
            caps,
            serverName = "A\uD83D B\uDC00 C\uD83D\uDE00",
        )
        assertNoLoneSurrogates(surrogate)
        assertTrue(surrogate.contains("A\uFFFD B\uFFFD C\uD83D\uDE00"))

        // Truncation cuts before a high surrogate at the boundary and never
        // splits a surrogate pair.
        val boundary = "a".repeat(ServerSettingsUi.MAX_SHARE_SERVER_NAME_CHARS - 2) +
            "\uD83D\uDE00bbbb"
        val truncated = ServerSettingsUi.buildShareText(caps, serverName = boundary)
        assertNoLoneSurrogates(truncated)
        val serverLine = truncated.lines().first { it.startsWith("Server: ") }
        assertTrue(serverLine.endsWith("…"))
        assertEquals("Server: " + "a".repeat(ServerSettingsUi.MAX_SHARE_SERVER_NAME_CHARS - 2) + "…", serverLine)

        val huge = ServerSettingsUi.buildShareText(
            caps,
            serverName = "😀".repeat(500),
        )
        assertTrue(huge.length <= ServerSettingsUi.MAX_REPORT_TOTAL_CHARS)
        assertNoLoneSurrogates(huge)
    }

    private fun assertNoLoneSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("lone high surrogate at $i", i + 1 < text.length && Character.isLowSurrogate(text[i + 1]))
                i += 2
                continue
            }
            assertFalse("lone low surrogate at $i", Character.isLowSurrogate(ch))
            i++
        }
    }

    @Test
    fun capabilityReportSyncCollectionWordingIsHonestAndShareStaysSanitized() {
        val advertised = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "PUT", "DELETE", "LOCK", "UNLOCK"),
            serverHeader = "SabreDAV/4.7.0 https://alice:s3cret@dav.example.com/private?token=abc",
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            syncCollectionSupported = true,
            lockSupported = true,
            unlockSupported = true,
            copySupported = true,
            moveSupported = true,
            quotaSupported = true,
            quotaAvailableBytes = 1024L * 1024L,
            quotaUsedBytes = 512L,
            supportedReports = setOf("sync-collection", "custom/user/report"),
            notes = listOf(
                "sync-collection is advertised in supported-report-set; the probe does not issue a REPORT request.",
                "redirect https://alice:s3cret@host.example/private?token=secret",
            ),
        )
        val summary = ServerSettingsUi.capabilitySummary(advertised)
        val flat = summary.sections.flatMap { it.lines }
        val syncLine = flat.single { it.startsWith("sync-collection: ") }
        assertTrue(syncLine.startsWith("sync-collection: Advertised (not verified) — "))
        assertTrue(syncLine.contains("used when per-rule Incremental sync is enabled"))
        assertTrue(syncLine.contains("protocol, token, response and 404 fallbacks use full listings"))
        assertTrue(syncLine.contains("hard HTTP and network errors surface normally"))
        assertFalse(syncLine.contains("Supported"))
        assertFalse(syncLine.contains("advertised only"))
        assertFalse(syncLine.contains("errors occur"))
        // Existing quota/lock/checksum wording is preserved alongside it.
        assertTrue(flat.any { it.contains("LOCK: Supported") })
        assertTrue(flat.any { it.contains("UNLOCK: Supported") })
        assertTrue(flat.any { it.contains("Digest/checksum: Unknown") })
        assertTrue(flat.any { it.contains("Available: 1.0 MiB") })
        assertTrue(flat.any { it.contains("Used: 512 B") })

        val share = ServerSettingsUi.buildShareText(
            advertised,
            serverName = "NAS https://user:pass@nas.example.com/private",
            probedAtEpochMs = 1_700_000_000_000L,
        )
        val shareSyncLine = share.lines().single { it.startsWith("sync-collection: ") }
        assertEquals(syncLine, shareSyncLine)
        assertTrue(share.contains("LOCK: Supported"))
        assertTrue(share.contains("Available: 1.0 MiB"))
        assertTrue(share.contains("Digest/checksum: Unknown"))
        // Advertised-only wording must never claim verification or leak
        // server-controlled URLs/tokens/paths in either dialog or share text.
        for (leak in listOf(
            "https://", "http://", "alice", "s3cret", "dav.example.com", "host.example",
            "nas.example.com", "private", "token=abc", "token=secret",
            "custom/user/report", "SabreDAV",
        )) {
            assertFalse("share leaked '$leak': $share", share.contains(leak))
        }
        for (leak in listOf(
            "https://", "http://", "s3cret", "dav.example.com", "host.example",
            "private", "token=abc", "token=secret",
        )) {
            assertFalse(
                "summary leaked '$leak'",
                flat.joinToString("\n").contains(leak),
            )
        }
        assertFalse(share.contains("verified by the server"))
        assertFalse(share.contains("REPORT tested"))

        val minimal = ServerCapabilities(
            propfindRootOk = true,
            depth0Supported = true,
            syncCollectionSupported = false,
            supportedReports = emptySet(),
        )
        val minimalSummary = ServerSettingsUi.capabilitySummary(minimal)
        val minimalLines = minimalSummary.sections.flatMap { it.lines }
        val notAdvertisedLine = minimalLines.single { it.startsWith("sync-collection: ") }
        assertTrue(notAdvertisedLine.startsWith("sync-collection: Not advertised — "))
        assertTrue(notAdvertisedLine.contains("full folder listings are used"))
        assertTrue(notAdvertisedLine.contains("per-rule Incremental sync skips token and REPORT requests"))
        assertFalse(notAdvertisedLine.contains("Supported"))
        assertFalse(notAdvertisedLine.contains("("))
        assertTrue(minimalSummary.recommendations.any {
            it.contains("sync-collection") &&
                it.contains("full folder listings are used") &&
                it.contains("per-rule Incremental sync skips token and REPORT requests")
        })
        val minimalShare = ServerSettingsUi.buildShareText(minimal)
        assertTrue(minimalShare.contains(notAdvertisedLine))
        assertTrue(minimalShare.contains("per-rule Incremental sync skips token and REPORT requests"))
        assertTrue(minimalShare.contains("Recommended actions"))
    }

    @Test
    fun capabilityReportLockCapabilityLinesAreAdvisorySanitizedAndKeepExistingLines() {
        val proven = ServerCapabilities(
            davClasses = setOf(1, 2),
            allowedMethods = setOf("PROPFIND", "LOCK", "UNLOCK"),
            propfindRootOk = true,
            depth0Supported = true,
            depth1Supported = true,
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            syncCollectionSupported = true,
            lockSupported = true,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = true,
            lockDiscoverySupported = true,
            quotaSupported = true,
            quotaAvailableBytes = 1024L,
            quotaUsedBytes = 512L,
            digestChecksumSupported = null,
            partialPutSupported = null,
            supportedReports = setOf("sync-collection"),
            notes = listOf(
                "supportedlock advertises write lock scope(s): exclusive, shared (advisory; not used by sync engine).",
                "lock token <opaquelocktoken:secret> href /private/a.txt https://alice:s3cret@host.example/dav/",
            ),
        )
        assertTrue(proven.lockCoordinationSupported)
        val summary = ServerSettingsUi.capabilitySummary(proven)
        val flat = summary.sections.flatMap { it.lines }
        val lockLines = summary.sections.single { it.title == "Locking (advisory)" }.lines
        assertTrue(lockLines.any { it.startsWith("Exclusive write lock (supportedlock): Supported") })
        assertTrue(lockLines.any { it.startsWith("Shared write lock (supportedlock): Supported") })
        assertTrue(lockLines.any { it.startsWith("Lock discovery (lockdiscovery property): Supported") })
        assertTrue(lockLines.any { it.startsWith("Lock coordination: Advertised") })
        assertTrue(lockLines.any { it.contains("Engine lock coordination is not used by sync engine") })
        assertTrue(summary.recommendations.any {
            it.contains("full lock coordination") && it.contains("advisory") &&
                it.contains("not used by sync engine") && it.contains("research/deferred")
        })
        assertFalse(summary.recommendations.any { it.contains("does not advertise locking") })
        // Existing wording stays intact alongside the new advisory section.
        assertTrue(flat.contains("LOCK: Supported"))
        assertTrue(flat.contains("UNLOCK: Supported"))
        assertTrue(flat.contains("Partial PUT: Unknown (not safely discoverable)"))
        assertTrue(flat.contains("Digest/checksum: Unknown (no standard advertisement probed)"))
        val syncLine = flat.single { it.startsWith("sync-collection: ") }
        assertTrue(syncLine.startsWith("sync-collection: Advertised (not verified) — "))

        val share = ServerSettingsUi.buildShareText(
            proven,
            serverName = "My NAS https://user:pass@nas.example/private",
            probedAtEpochMs = 1_700_000_000_000L,
        )
        assertTrue(share.contains("Locking (advisory)"))
        assertTrue(share.contains("Exclusive write lock (supportedlock): Supported"))
        assertTrue(share.contains("Lock coordination: Advertised"))
        assertTrue(share.contains("Engine lock coordination is not used by sync engine"))
        assertTrue(share.contains(syncLine))
        assertTrue(share.contains("Partial PUT: Unknown (not safely discoverable)"))
        assertTrue(share.contains("Digest/checksum: Unknown (no standard advertisement probed)"))
        for (leak in listOf(
            "https://", "http://", "opaquelocktoken", "secret", "s3cret",
            "user:pass", "host.example", "/private",
        )) {
            assertFalse("lock share leaked '$leak': $share", share.contains(leak))
        }
        assertEquals(
            share,
            ServerSettingsUi.capabilityReportClipboardText(
                proven,
                "My NAS https://user:pass@nas.example/private",
                1_700_000_000_000L,
            ),
        )
        assertEquals(
            share,
            ServerSettingsUi.capabilityReportShareText(
                proven,
                "My NAS https://user:pass@nas.example/private",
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
        val unprovenSummary = ServerSettingsUi.capabilitySummary(unproven)
        val unprovenLines = unprovenSummary
            .sections.single { it.title == "Locking (advisory)" }.lines
        assertTrue(unprovenLines.any { it.startsWith("Exclusive write lock (supportedlock): Not advertised") })
        assertTrue(unprovenLines.any { it.startsWith("Shared write lock (supportedlock): Supported") })
        assertTrue(unprovenLines.any { it.startsWith("Lock discovery (lockdiscovery property): Unavailable") })
        assertTrue(unprovenLines.any { it.startsWith("Lock coordination: Not proven") })
        assertTrue(unprovenSummary.recommendations.any {
            it.contains("some locking") && it.contains("not proven") &&
                it.contains("advisory") && it.contains("not used by sync engine")
        })
        assertFalse(unprovenSummary.recommendations.any { it.contains("does not advertise locking") })

        // Legacy/forged report with lockSupported=false but all derived
        // prerequisites true: coordination is authoritative and must not
        // recommend that locking is unadvertised.
        val forgedCoordination = ServerCapabilities(
            lockSupported = false,
            unlockSupported = true,
            exclusiveWriteLockSupported = true,
            sharedWriteLockSupported = false,
            lockDiscoverySupported = true,
        )
        val forgedSummary = ServerSettingsUi.capabilitySummary(forgedCoordination)
        assertTrue(forgedCoordination.lockCoordinationSupported)
        val forgedLines = forgedSummary.sections.single { it.title == "Locking (advisory)" }.lines
        assertTrue(forgedLines.any { it.startsWith("Lock coordination: Advertised") })
        assertTrue(forgedSummary.recommendations.any { it.contains("full lock coordination") })
        assertFalse(forgedSummary.recommendations.any { it.contains("does not advertise locking") })

        // Some advisory lock facts proven while lockSupported is false still
        // recommends "some locking ... not proven", never "does not advertise locking".
        val partialNoLockMethod = ServerCapabilities(
            lockSupported = false,
            unlockSupported = true,
            exclusiveWriteLockSupported = false,
            sharedWriteLockSupported = true,
            lockDiscoverySupported = false,
        )
        val partialSummary = ServerSettingsUi.capabilitySummary(partialNoLockMethod)
        assertTrue(partialSummary.recommendations.any { it.contains("some locking") && it.contains("not proven") })
        assertFalse(partialSummary.recommendations.any { it.contains("does not advertise locking") })

        val unknown = ServerCapabilities()
        val unknownSummary = ServerSettingsUi.capabilitySummary(unknown)
        val unknownLines = unknownSummary
            .sections.single { it.title == "Locking (advisory)" }.lines
        assertTrue(unknownLines.any { it.startsWith("Exclusive write lock (supportedlock): Unknown") })
        assertTrue(unknownLines.any { it.startsWith("Shared write lock (supportedlock): Unknown") })
        assertTrue(unknownLines.any { it.startsWith("Lock discovery (lockdiscovery property): Unknown") })
        assertTrue(unknownSummary.recommendations.any { it.contains("does not advertise locking") })
    }

    @Test
    fun capabilityReportActionUiHidesWithoutReportAndUsesSafeLabels() {
        val hidden = ServerSettingsUi.capabilityReportActionUi(null)
        assertFalse(hidden.visible)

        val caps = ServerCapabilities(
            serverHeader = "Evil/1.0 https://alice:s3cret@host.example/private",
            propfindRootOk = true,
            depth0Supported = true,
        )
        val actions = ServerSettingsUi.capabilityReportActionUi(caps)
        assertTrue(actions.visible)
        assertEquals("Copy", actions.copyLabel)
        assertEquals("Share", actions.shareLabel)
        assertTrue(actions.copyContentDescription.contains("capability report"))
        assertTrue(actions.shareContentDescription.contains("capability report"))
        for (text in listOf(
            actions.copyLabel,
            actions.copyContentDescription,
            actions.shareLabel,
            actions.shareContentDescription,
            ServerSettingsUi.CAPABILITY_REPORT_CLIP_LABEL,
            ServerSettingsUi.CAPABILITY_REPORT_SHARE_TITLE,
            ServerSettingsUi.capabilityReportCopiedFeedback(),
            ServerSettingsUi.capabilityReportCopyFailureFeedback(),
            ServerSettingsUi.capabilityReportShareFallbackFeedback(),
            ServerSettingsUi.capabilityReportShareFailureFeedback(),
        )) {
            assertFalse(text.contains("http"))
            assertFalse(text.contains("s3cret"))
            assertFalse(text.contains("host.example"))
        }
        assertEquals("Copied", ServerSettingsUi.capabilityReportCopiedFeedback())
        assertTrue(
            ServerSettingsUi.capabilityReportShareFallbackFeedback()
                .contains("copied", ignoreCase = true),
        )
    }

    @Test
    fun capabilityReportLinesAreCappedAndSanitized() {
        val huge = List(50) { i -> "line$i " + "x".repeat(600) + "\nINJECT" }
        val capped = ServerSettingsUi.capReportLines(huge)
        assertTrue(capped.size <= ServerSettingsUi.MAX_REPORT_LINES + 1)
        assertTrue(capped.joinToString("\n").length <= ServerSettingsUi.MAX_REPORT_TOTAL_CHARS + 40)
        assertTrue(capped.none { it.contains('\n') || it.contains('\r') })
        assertTrue(capped.all { it.length <= ServerSettingsUi.MAX_REPORT_LINE_CHARS + 1 })
        assertTrue(capped.any { it.contains("more entries omitted") })

        val sensitive = ServerSettingsUi.capReportLines(
            listOf(
                "redirect https://user:pass@host.example/private\u2028next\u202E",
                "\uD83D lone",
            ),
        )
        assertFalse(sensitive.joinToString("\n").contains("https://"))
        assertFalse(sensitive.joinToString("\n").contains("user:pass"))
        assertFalse(sensitive.joinToString("\n").contains("host.example"))
        assertFalse(sensitive.joinToString("\n").contains("\u2028"))
        assertFalse(sensitive.joinToString("\n").contains("\u202E"))
        assertNoLoneSurrogates(sensitive.joinToString("\n"))
    }

    @Test
    fun readStreamCappedEnforcesLimitAndCooperativeCancellation() {
        val okBytes = ByteArray(128) { it.toByte() }
        val read = ServerSettingsUi.readStreamCapped(ByteArrayInputStream(okBytes), 128)
        assertEquals(okBytes.toList(), read.toList())

        val capError = assertThrows(java.io.IOException::class.java) {
            ServerSettingsUi.readStreamCapped(ByteArrayInputStream(ByteArray(129)), 128)
        }
        assertTrue(capError.message!!.contains("too large"))

        var checks = 0
        val cancelError = assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            ServerSettingsUi.readStreamCapped(ByteArrayInputStream(ByteArray(64)), 128) {
                checks++
                checks > 1
            }
        }
        assertTrue(cancelError.message!!.contains("cancelled", ignoreCase = true))
    }

    private fun validDraft(existing: ServerProfile? = null): ServerFormDraft = ServerFormDraft(
        existing = existing,
        url = "https://nas.example.com/dav",
        username = "alice",
        typedPassword = if (existing == null) "secret" else "",
        storedPassword = if (existing == null) null else "secret",
        storedPasswordUnreadable = false,
        auth = WebDavAuth.BASIC,
        pinnedCertSha256 = "",
        connectTimeoutText = "15",
        readTimeoutText = "120",
        writeTimeoutText = "120",
        attemptsText = "2",
        expectContinue = false,
        http2Enabled = true,
        requireHttps = false,
        customCaPem = "",
        clientP12Base64 = null,
        clientCertPassword = "",
        storedClientP12 = null,
        storedClientCertPassword = "",
        certStoredUnreadable = false,
        clientCertRemoved = false,
        proxyType = "",
        proxyHost = "",
        proxyPort = "",
        proxyUsername = "",
        proxyPassword = "",
        storedProxyPassword = null,
        proxyStoredUnreadable = false,
    )

    @Test
    fun formDraftValidationNormalizesAndHandlesProxyAndTlsErrors() {
        val valid = ServerSettingsUi.validateFormDraft(validDraft())
        assertNull(valid.statusMessage)
        val snapshot = valid.snapshot!!
        assertEquals("https://nas.example.com/dav", snapshot.url)
        assertEquals("secret", snapshot.password)
        assertTrue(snapshot.passwordChanged)
        assertNull(snapshot.proxyType)

        // Clearing proxy username drops both typed and stored proxy password.
        val clearedProxy = validDraft().copy(
            proxyType = "HTTP",
            proxyHost = "proxy.local",
            proxyPort = "8080",
            proxyUsername = "",
            proxyPassword = "typed",
            storedProxyPassword = "stored",
        )
        val cleared = ServerSettingsUi.validateFormDraft(clearedProxy)
        assertNull(cleared.statusMessage)
        assertEquals("HTTP", cleared.snapshot!!.proxyType)
        assertNull(cleared.snapshot!!.proxyUsername)
        assertNull(cleared.snapshot!!.proxyPassword)

        val badUrl = ServerSettingsUi.validateFormDraft(validDraft().copy(url = "ftp://bad"))
        assertNotNull(badUrl.urlError)
        assertNull(badUrl.snapshot)

        val badTransport = ServerSettingsUi.validateFormDraft(validDraft().copy(readTimeoutText = "abc"))
        assertNotNull(badTransport.transportError)
        assertNull(badTransport.snapshot)

        val badProxy = ServerSettingsUi.validateFormDraft(validDraft().copy(proxyType = "HTTP", proxyHost = "", proxyPort = "80"))
        assertNotNull(badProxy.proxyError)
        assertNull(badProxy.snapshot)

        val badCa = ServerSettingsUi.validateFormDraft(validDraft().copy(customCaPem = "not a certificate"))
        assertNotNull(badCa.tlsError)
        assertNull(badCa.snapshot)

        val badP12 = ServerSettingsUi.validateFormDraft(
            validDraft().copy(clientP12Base64 = "not base64", clientCertPassword = "x"),
        )
        assertNotNull(badP12.tlsError)
        assertNull(badP12.snapshot)

        // PKCS#12 containing only a certificate (no private key) must fail
        // snapshot validation, not just metadata parsing.
        val certBytes = javaClass.classLoader!!.getResourceAsStream("tls/server.crt")!!.use { it.readBytes() }
        val certOnlyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", TlsCertificates.parseCertificates(certBytes).single())
        }
        val certOnlyOut = ByteArrayOutputStream()
        certOnlyStore.store(certOnlyOut, "pw".toCharArray())
        val certOnlyBase64 = Base64.getEncoder().encodeToString(certOnlyOut.toByteArray())
        val noKeyDraft = ServerSettingsUi.validateFormDraft(
            validDraft().copy(clientP12Base64 = certOnlyBase64, clientCertPassword = "pw"),
        )
        assertNotNull(noKeyDraft.tlsError)
        assertTrue(noKeyDraft.tlsError!!.contains("private key"))
        assertNull(noKeyDraft.snapshot)

        val unreadableCert = ServerSettingsUi.validateFormDraft(
            validDraft(existing = ServerProfile("p1", "N", "https://h/dav", "u", "enc")).copy(
                certStoredUnreadable = true,
            ),
        )
        assertNotNull(unreadableCert.tlsError)
        assertNull(unreadableCert.snapshot)

        val existing = ServerProfile(
            "p1", "NAS", "https://nas.example.com/dav", "alice", "enc-password",
            proxyType = "HTTP", proxyHost = "proxy.local", proxyPort = 8080,
            proxyUsername = "puser",
        )
        val baseline = ServerSettingsUi.existingConfigFingerprint(
            existing,
            storedPassword = "secret",
            storedClientP12 = null,
            storedClientCertPassword = "",
            storedProxyPassword = "ppass",
        )
        val matchingDraft = validDraft(existing).copy(
            proxyType = "HTTP",
            proxyHost = "proxy.local",
            proxyPort = "8080",
            proxyUsername = "puser",
            storedProxyPassword = "ppass",
        )
        assertEquals(baseline, ServerSettingsUi.draftConfigFingerprint(matchingDraft))
        assertTrue(
            baseline != ServerSettingsUi.draftConfigFingerprint(
                matchingDraft.copy(proxyPassword = "different"),
            ),
        )
        assertTrue(
            baseline != ServerSettingsUi.draftConfigFingerprint(matchingDraft.copy(readTimeoutText = "300")),
        )
        assertTrue(
            baseline != ServerSettingsUi.draftConfigFingerprint(matchingDraft.copy(customCaPem = "different")),
        )
    }

    @Test
    fun capabilitySaveResolutionOnlyUsesMatchingFingerprintAndClearsStale() {
        val caps = ServerCapabilities(propfindRootOk = true, depth0Supported = true, etagSupported = false)
        val pending = PendingCapability(caps, 1234L, "fp-new")
        val matches = ServerSettingsUi.resolveCapabilitiesForSave(
            pending = pending,
            finalFingerprint = "fp-new",
            existingFingerprint = "fp-old",
            existingCaps = ServerCapabilities(serverHeader = "old"),
            existingAtEpochMs = 99L,
        )
        assertEquals(caps, matches.caps)
        assertEquals(1234L, matches.atEpochMs)

        val stalePending = ServerSettingsUi.resolveCapabilitiesForSave(
            pending = pending,
            finalFingerprint = "fp-changed",
            existingFingerprint = "fp-old",
            existingCaps = ServerCapabilities(serverHeader = "old"),
            existingAtEpochMs = 99L,
        )
        assertNull(stalePending.caps)
        assertNull(stalePending.atEpochMs)

        val existing = ServerSettingsUi.resolveCapabilitiesForSave(
            pending = null,
            finalFingerprint = "fp-same",
            existingFingerprint = "fp-same",
            existingCaps = caps,
            existingAtEpochMs = 77L,
        )
        assertEquals(caps, existing.caps)
        assertEquals(77L, existing.atEpochMs)

        val changedExisting = ServerSettingsUi.resolveCapabilitiesForSave(
            pending = null,
            finalFingerprint = "fp-different",
            existingFingerprint = "fp-same",
            existingCaps = caps,
            existingAtEpochMs = 77L,
        )
        assertNull(changedExisting.caps)
        assertNull(changedExisting.atEpochMs)
    }

    @Test
    fun formattingHelpersAreStable() {
        assertEquals("512 B", ServerSettingsUi.formatBytes(512))
        assertEquals("1.0 KiB", ServerSettingsUi.formatBytes(1024))
        assertEquals("1.5 MiB", ServerSettingsUi.formatBytes(1024 * 1024 + 512 * 1024))
        assertEquals("Unknown", ServerSettingsUi.formatBytes(-1))

        val info = CertificateInfo(
            subject = "CN=Test",
            issuer = "CN=CA",
            notBeforeEpochMs = 1_700_000_000_000L,
            notAfterEpochMs = 1_700_000_100_000L,
            sha256Fingerprint = "ab".repeat(32),
        )
        val lines = ServerSettingsUi.certificateLines(info)
        assertEquals(listOf("Subject", "Issuer", "Valid from", "Expires", "SHA-256 fingerprint"), lines.map { it.first })
        assertEquals("CN=Test", lines[0].second)
        assertEquals("ab".repeat(32), lines.last().second)
    }

    @Test
    fun transportParsingClampsLikeClientAndRejectsInvalidFields() {
        val defaults = ServerSettingsUi.parseTransport(
            "0", "9999", "-5", "0", expectContinue = true, http2Enabled = false, requireHttps = true,
        )
        assertNull(defaults.error)
        assertNotNull(defaults.inputs)
        assertEquals(1, defaults.inputs!!.connectTimeoutSeconds)
        assertEquals(600, defaults.inputs!!.readTimeoutSeconds)
        assertEquals(1, defaults.inputs!!.writeTimeoutSeconds)
        assertEquals(1, defaults.inputs!!.maxRequestAttempts)
        assertTrue(defaults.inputs!!.expectContinue)
        assertFalse(defaults.inputs!!.http2Enabled)
        assertTrue(defaults.inputs!!.requireHttps)

        val tuned = ServerSettingsUi.parseTransport(
            "30", "300", "240", "99", expectContinue = false, http2Enabled = true, requireHttps = false,
        )
        assertEquals(30, tuned.inputs!!.connectTimeoutSeconds)
        assertEquals(300, tuned.inputs!!.readTimeoutSeconds)
        assertEquals(240, tuned.inputs!!.writeTimeoutSeconds)
        assertEquals(10, tuned.inputs!!.maxRequestAttempts)

        val bad = ServerSettingsUi.parseTransport(
            "", "abc", "1", "2", expectContinue = false, http2Enabled = true, requireHttps = false,
        )
        assertNotNull(bad.error)
        assertNull(bad.inputs)
        assertTrue(bad.error!!.contains("Connect timeout"))
        assertTrue(bad.error!!.contains("Read timeout"))
    }

    @Test
    fun proxyParsingMatchesClientValidation() {
        val direct = ServerSettingsUi.parseProxy(null, "", "", "")
        assertNull(direct.error)
        assertNull(direct.inputs!!.type)

        val valid = ServerSettingsUi.parseProxy("http", " proxy.local ", "8080", "user")
        assertNull(valid.error)
        assertEquals("HTTP", valid.inputs!!.type)
        assertEquals("proxy.local", valid.inputs!!.host)
        assertEquals(8080, valid.inputs!!.port)
        assertEquals("user", valid.inputs!!.username)

        val socks = ServerSettingsUi.parseProxy("SOCKS", "127.0.0.1", "1080", "")
        assertNull(socks.error)
        assertEquals("SOCKS", socks.inputs!!.type)
        assertNull(socks.inputs!!.username)

        assertNotNull(ServerSettingsUi.parseProxy("FTP", "host", "80", "").error)
        assertNotNull(ServerSettingsUi.parseProxy("HTTP", "", "80", "").error)
        assertNotNull(ServerSettingsUi.parseProxy("HTTP", "host", "", "").error)
        assertNotNull(ServerSettingsUi.parseProxy("HTTP", "host", "abc", "").error)
        assertNotNull(ServerSettingsUi.parseProxy("HTTP", "host", "0", "").error)
        assertNotNull(ServerSettingsUi.parseProxy("HTTP", "host", "65536", "").error)
        assertNotNull(ServerSettingsUi.parseProxy(null, "stale", "", "").error)
    }

    @Test
    fun quotaPresentationLabelsLastConnectionTestAndFormatsIec() {
        val caps = ServerCapabilities(
            quotaSupported = true,
            quotaAvailableBytes = 2L * 1024L * 1024L,
            quotaUsedBytes = 2L * 1024L * 1024L,
        )
        val quota = ServerSettingsUi.quotaPresentation(caps)!!
        assertEquals("2.0 MiB", quota.availableText)
        assertEquals("2.0 MiB", quota.usedText)
        assertEquals("50.0%", quota.percentText)
        assertTrue(quota.summary.contains("2.0 MiB available"))
        assertTrue(quota.summary.contains("2.0 MiB used"))
        assertTrue(quota.summary.contains("50.0% used"))
        assertTrue(quota.labeledSummary.startsWith("reported at last connection test: "))
        assertNull(ServerSettingsUi.quotaPresentation(ServerCapabilities(quotaSupported = false)))
        val lines = ServerSettingsUi.quotaLines(caps)
        assertTrue(lines.contains("Available: 2.0 MiB"))
        assertTrue(lines.contains("Used: 2.0 MiB"))
        assertTrue(lines.contains("Used percent: 50.0%"))
        assertTrue(lines.contains(ServerSettingsUi.QUOTA_REPORTED_LABEL))
    }
}
