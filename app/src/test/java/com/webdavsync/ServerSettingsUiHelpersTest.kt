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
            "ETag support", "Reports", "WebDAV methods", "Quota", "Notes", "Errors",
        )))
        val flat = summary.sections.flatMap { it.lines }
        assertTrue(flat.any { it.contains("SabreDAV/4.7.0") })
        assertTrue(flat.any { it.contains("DAV 1, DAV 2") })
        assertTrue(flat.any { it.contains("PROPFIND") })
        assertTrue(flat.any { it.contains("Depth 0") })
        assertTrue(flat.any { it.contains("Strong") })
        assertTrue(flat.any { it.contains("sync-collection: Supported") })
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
        assertTrue(share.contains("SabreDAV/4.7.0 X-Injected: yes"))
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
        assertTrue(hugeShare.endsWith("…"))
        assertFalse(hugeShare.contains('\r'))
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
}
