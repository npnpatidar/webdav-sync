package com.webdavsync

import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.ui.ServerSettingsUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
