package com.webdavsync

import com.webdavsync.data.AppState
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.ServerPresets
import com.webdavsync.ui.ServerSettingsUi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ServerPresetsTest {

    private fun profile() = ServerProfile(
        id = "p1",
        name = "Home NAS",
        baseUrl = "https://nas.example/dav",
        username = "me",
        encryptedPassword = "enc-pw",
        auth = WebDavAuth.DIGEST,
        pinnedCertSha256 = "a".repeat(64),
        connectTimeoutSeconds = 33,
        readTimeoutSeconds = 44,
        writeTimeoutSeconds = 55,
        maxRequestAttempts = 4,
        expectContinue = true,
        http2Enabled = true,
        requireHttps = true,
        customCaPem = "-----BEGIN CERTIFICATE-----\npem\n-----END CERTIFICATE-----",
        encryptedClientP12 = "enc-p12",
        encryptedClientCertPassword = "enc-cert-pw",
        proxyType = "HTTP",
        proxyHost = "proxy.local",
        proxyPort = 8080,
        proxyUsername = "proxy-user",
        encryptedProxyPassword = "enc-proxy-pw",
        lastCapabilities = ServerCapabilities(propfindRootOk = true, quotaSupported = true),
        lastCapabilitiesAtEpochMs = 12345L,
    )

    @Test
    fun presetsHaveStableIdsAndApplyPreservesAllOtherFields() {
        assertEquals(
            listOf(
                "STANDARD", "LEGACY_WEAK_ETAG", "HTTP1_CONSERVATIVE",
                "LEGACY_COMPAT", "NO_DEPTH0_STAT",
            ),
            ServerPresets.all.map { it.id },
        )
        assertEquals(ServerPresets.all.size, ServerPresets.all.map { it.id }.toSet().size)
        assertTrue(ServerPresets.all.all { it.title.isNotBlank() && it.description.isNotBlank() && it.riskNote.isNotBlank() })
        ServerPresets.all.forEach { preset ->
            assertEquals(preset, ServerPresets.byId(preset.id))
            assertEquals(preset, ServerPresets.byId(preset.id.lowercase()))
        }
        assertNull(ServerPresets.byId("missing"))

        val base = profile()
        // Default profile is already STANDARD; applying STANDARD changes nothing.
        assertTrue(ServerPresets.changeDescriptions(base, ServerPresets.STANDARD).isEmpty())
        val standard = ServerPresets.STANDARD.apply(base)
        assertEquals(base, standard)
        assertTrue(ServerPresets.detect(base).isExactMatch)
        assertEquals("STANDARD", ServerPresets.detect(base).presetId)
        assertEquals(base, ServerPresets.apply(base, "standard"))
        assertEquals("STANDARD", ServerPresets.byId("standard")?.id)

        // Each preset changes only its declared fields; every unrelated field
        // (credentials, TLS, proxy, timeouts, capabilities) is preserved.
        val weak = ServerPresets.LEGACY_WEAK_ETAG.apply(base)
        assertTrue(weak.allowWeakServerEtags)
        assertTrue(weak.http2Enabled)
        assertFalse(weak.disableDepth0Stat)
        assertEquals(base.copy(allowWeakServerEtags = true), weak)
        assertEquals(
            "LEGACY_WEAK_ETAG",
            ServerPresets.detect(weak).presetId,
        )

        val http1 = ServerPresets.HTTP1_CONSERVATIVE.apply(base)
        assertFalse(http1.http2Enabled)
        assertFalse(http1.allowWeakServerEtags)
        assertEquals(base.copy(http2Enabled = false), http1)
        assertEquals("HTTP1_CONSERVATIVE", ServerPresets.detect(http1).presetId)

        val legacy = ServerPresets.LEGACY_COMPAT.apply(base)
        assertTrue(legacy.allowWeakServerEtags)
        assertFalse(legacy.http2Enabled)
        assertEquals(base.copy(allowWeakServerEtags = true, http2Enabled = false), legacy)
        assertEquals("LEGACY_COMPAT", ServerPresets.detect(legacy).presetId)

        val noStat = ServerPresets.NO_DEPTH0_STAT.apply(base)
        assertTrue(noStat.disableDepth0Stat)
        assertFalse(noStat.allowWeakServerEtags)
        assertTrue(noStat.http2Enabled)
        assertEquals(base.copy(disableDepth0Stat = true), noStat)
        assertEquals("NO_DEPTH0_STAT", ServerPresets.detect(noStat).presetId)

        // Custom combination is detected as mismatch, not silently rounded.
        val custom = base.copy(allowWeakServerEtags = true, disableDepth0Stat = true)
        val state = ServerPresets.detect(custom)
        assertNull(state.presetId)
        assertFalse(state.isExactMatch)
        assertEquals("Custom compatibility settings", state.title)
        assertTrue(state.activeLimits.any { it.contains("ETag") })
        assertTrue(state.activeLimits.any { it.contains("Depth-0") })
        assertTrue(ServerPresets.activeSummary(custom).contains("Custom"))
    }

    @Test
    fun changeDescriptionsAndConfirmationTextListExactFieldsAndRisk() {
        val base = profile()
        val weakChanges = ServerPresets.changeDescriptions(base, ServerPresets.LEGACY_WEAK_ETAG)
        assertEquals(listOf("Allow weak/missing ETag servers: Off → On"), weakChanges)
        val compatChanges = ServerPresets.changeDescriptions(
            base.copy(allowWeakServerEtags = true),
            ServerPresets.LEGACY_COMPAT,
        )
        assertEquals(listOf("HTTP/2: On → Off"), compatChanges)
        val standardChanges = ServerPresets.changeDescriptions(
            base.copy(allowWeakServerEtags = true, http2Enabled = false, disableDepth0Stat = true),
            ServerPresets.STANDARD,
        )
        assertEquals(3, standardChanges.size)
        assertTrue(standardChanges.any { it.contains("Allow weak/missing ETag servers: On → Off") })
        assertTrue(standardChanges.any { it.contains("HTTP/2: Off → On") })
        assertTrue(standardChanges.any { it.contains("Skip Depth-0 stat probes: On → Off") })

        val confirm = ServerPresets.confirmationText(base, ServerPresets.LEGACY_WEAK_ETAG)
        assertTrue(confirm.contains("• Allow weak/missing ETag servers: Off → On"))
        assertTrue(confirm.contains("Risk / limits:"))
        assertTrue(confirm.contains("Weaker concurrent-change detection"))
        val noChange = ServerPresets.confirmationText(base, ServerPresets.STANDARD)
        assertTrue(noChange.contains("No field values change"))
        assertTrue(noChange.contains("Risk / limits:"))
    }

    @Test
    fun recommendationsMapCapabilitiesAndNeverForUnknown() {
        val weak = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
            depth0Supported = true,
            depth1Supported = true,
        )
        assertTrue("LEGACY_WEAK_ETAG" in ServerPresets.recommendedPresetIds(weak))
        assertEquals(1, ServerPresets.recommendations(weak).size)
        assertTrue(ServerPresets.recommendations(weak).single().reason.isNotBlank())
        assertTrue(ServerPresets.recommendations(weak).single().riskNote.contains("Weaker"))

        val missingEtag = ServerCapabilities(etagSupported = false)
        assertEquals(listOf("LEGACY_WEAK_ETAG"), ServerPresets.recommendedPresetIds(missingEtag))

        val depth0Fallback = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            depth0Supported = false,
            depth1Supported = true,
        )
        assertEquals(listOf("NO_DEPTH0_STAT"), ServerPresets.recommendedPresetIds(depth0Fallback))

        val protocolError = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            depth0Supported = true,
            depth1Supported = true,
            errors = listOf("OPTIONS /: HTTP/2 negotiation failed"),
        )
        assertEquals(listOf("HTTP1_CONSERVATIVE"), ServerPresets.recommendedPresetIds(protocolError))

        val genericError = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            depth0Supported = true,
            depth1Supported = true,
            errors = listOf("OPTIONS /: transient failure"),
        )
        assertEquals(listOf("HTTP1_CONSERVATIVE"), ServerPresets.recommendedPresetIds(genericError))

        // Unknown/null values and a healthy server never suggest weakening.
        val unknown = ServerCapabilities(
            etagSupported = null,
            etagStrength = null,
            depth0Supported = false,
            depth1Supported = false,
        )
        assertTrue(ServerPresets.recommendations(unknown).isEmpty())
        val healthy = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.STRONG,
            depth0Supported = true,
            depth1Supported = true,
            quotaSupported = true,
            errors = emptyList(),
        )
        assertTrue(ServerPresets.recommendations(healthy).isEmpty())
    }

    @Test
    fun stateCodecRoundTripsNewProfileFieldsAndLegacyDefaultsPreserve() {
        val p = profile().copy(allowWeakServerEtags = true, disableDepth0Stat = true)
        val encoded = StateCodec.encodeProfiles(listOf(p))
        val decoded = StateCodec.decodeProfiles(encoded)
        assertTrue(decoded.ok)
        assertEquals(p, decoded.value.single())
        val legacy = StateCodec.decodeProfiles(
            """[{"id":"old","name":"Old","baseUrl":"https://h/dav","username":"u","encryptedPassword":"e"}]""",
        )
        assertTrue(legacy.ok)
        val old = legacy.value.single()
        assertFalse(old.allowWeakServerEtags)
        assertFalse(old.disableDepth0Stat)
        assertNull(old.lastCapabilities)
        assertEquals(ServerPresets.STANDARD, ServerPresets.detect(old).let { ServerPresets.byId(it.presetId) })
    }

    // ---- profile preset wiring in the engine -------------------------------

    private fun sync(f: EngineFixture) = runBlocking { f.engine.runAll() }

    @Test
    fun profileDisableDepth0StatSkipsUploadStatAndFailsClosedForWeakReplaceUnlessWeakEnabled() {
        // Upload baseline stat is skipped when the profile preset disables Depth-0 stat.
        val upload = EngineFixture()
        val uploadRoot = upload.tree()
        val uploadRule = upload.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        upload.store.state = AppState(
            profiles = listOf(upload.profile.copy(disableDepth0Stat = true)),
            rules = listOf(uploadRule),
        )
        upload.fs.addFile(uploadRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        val summary = sync(upload)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertTrue(upload.remote.statCalls.isEmpty())
        assertArrayEquals("hello".toByteArray(), upload.remote.files["up/a.txt"])

        // Weak replace with Depth-0 stat disabled fails closed because the
        // pre-mutation stat is skipped and weak compat is still off.
        val strict = replaceFixture(profileDisableStat = true, profileWeak = false)
        val strictSummary = sync(strict)
        assertEquals(1, strictSummary.errors)
        assertEquals(0, strictSummary.uploaded)
        assertTrue(strict.remote.statCalls.isEmpty())
        assertTrue(strictSummary.messages.any {
            it.contains("Depth-0 stat disabled by server preset")
        })
        assertArrayEquals("abcdef".toByteArray(), strict.remote.files["sync/a.txt"])

        // With the profile weak ETag preset too, the same replace proceeds via
        // the trash-backed weak fallback without issuing Depth-0 stat.
        val weak = replaceFixture(profileDisableStat = true, profileWeak = true)
        val weakSummary = sync(weak)
        assertEquals(0, weakSummary.errors)
        assertEquals(1, weakSummary.uploaded)
        assertTrue(weak.remote.statCalls.isEmpty())
        assertEquals(1, weak.remote.moveCalls.size)
        assertArrayEquals("ABCDEF".toByteArray(), weak.remote.files["sync/a.txt"])

        // Profile weak preset alone also works for a rule whose own flag is off.
        val profileWeakOnly = replaceFixture(profileDisableStat = false, profileWeak = true)
        val weakOnlySummary = sync(profileWeakOnly)
        assertEquals(0, weakOnlySummary.errors)
        assertEquals(1, weakOnlySummary.uploaded)
        assertTrue(profileWeakOnly.remote.statCalls.isNotEmpty())
    }

    private fun replaceFixture(profileDisableStat: Boolean, profileWeak: Boolean): EngineFixture {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            allowWeakServerEtags = false,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - 1000L,
            remoteSize = 6, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = null,
            localHash = ContentHash.sha256(ByteArrayInputStream("ABCDEF".toByteArray())),
        )
        f.store.state = AppState(
            profiles = listOf(
                f.profile.copy(
                    allowWeakServerEtags = profileWeak,
                    disableDepth0Stat = profileDisableStat,
                ),
            ),
            rules = listOf(rule),
            syncedFiles = listOf(rec),
        )
        f.remote.statOverrides["sync/a.txt"] = null
        return f
    }

    @Test
    fun serverSettingsUiQuotaAndPresetHelpers() {
        val caps = ServerCapabilities(
            quotaSupported = true,
            quotaAvailableBytes = 1024L * 1024L,
            quotaUsedBytes = 512L,
        )
        val quota = ServerSettingsUi.quotaPresentation(caps)!!
        assertEquals("1.0 MiB", quota.availableText)
        assertEquals("512 B", quota.usedText)
        assertNotNull(quota.percentText)
        assertEquals(
            "reported at last connection test: 1.0 MiB available · 512 B used",
            quota.reportedLabel + ": " + quota.summary.substringBefore(" · " + quota.percentText),
        )
        assertTrue(quota.labeledSummary.startsWith("reported at last connection test:"))
        val lines = ServerSettingsUi.quotaLines(caps)
        assertTrue(lines.contains("Available: 1.0 MiB"))
        assertTrue(lines.contains("Used: 512 B"))
        assertTrue(lines.any { it.startsWith("Used percent:") })
        assertTrue(lines.contains(ServerSettingsUi.QUOTA_REPORTED_LABEL))
        assertNull(ServerSettingsUi.quotaPresentation(ServerCapabilities()))
        assertTrue(ServerSettingsUi.quotaLines(null).isEmpty())

        val summary = ServerSettingsUi.capabilitySummary(caps)
        val quotaSection = summary.sections.single { it.title == "Quota" }
        assertTrue(quotaSection.lines.any { it.contains("1.0 MiB") })
        assertTrue(quotaSection.lines.any { it.contains("512 B") })
        assertTrue(quotaSection.lines.any { it.contains("Used percent:") })
        assertTrue(quotaSection.lines.any { it.contains("reported at last connection test") })
        val share = ServerSettingsUi.buildShareText(caps, "NAS")
        assertTrue(share.contains("Quota"))
        assertTrue(share.contains("1.0 MiB"))
        assertTrue(share.contains("512 B"))
        assertTrue(share.contains("Used percent:"))

        val weakCaps = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
            depth0Supported = true,
            depth1Supported = true,
        )
        assertTrue(
            ServerSettingsUi.recommendedPresets(weakCaps).any {
                it.id == ServerPresets.LEGACY_WEAK_ETAG_ID
            },
        )
        assertTrue(
            ServerSettingsUi.presetRecommendationLines(weakCaps).any {
                it.contains("Weak ETag compatibility")
            },
        )
        val base = profile()
        assertEquals(
            ServerPresets.activeSummary(base),
            ServerSettingsUi.activePresetSummary(base),
        )
        assertEquals(
            ServerPresets.changeDescriptions(base, ServerPresets.LEGACY_WEAK_ETAG),
            ServerSettingsUi.presetChanges(base, ServerPresets.LEGACY_WEAK_ETAG),
        )
        assertTrue(
            ServerSettingsUi.presetConfirmationText(base, ServerPresets.LEGACY_WEAK_ETAG)
                .contains("Risk / limits:"),
        )
        assertFalse(
            ServerSettingsUi.presetConfirmationText(base, ServerPresets.STANDARD)
                .contains("Off → On"),
        )
        // Unused checksum enum sanity import (keeps helper visible to tests).
        assertEquals("sha-256", ChecksumAlgorithm.SHA256.id)
    }
}
