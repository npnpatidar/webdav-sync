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
import com.webdavsync.sync.SyncEngine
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
    fun presetCombinedStateShowsRetainedWeakCompatAndNoDepth0Fallback() {
        val weakProfile = profile().copy(allowWeakServerEtags = true)
        // HTTP1 preset on a weak-ETag profile retains weak compatibility.
        val http1Result = ServerPresets.apply(weakProfile, "HTTP1_CONSERVATIVE")!!
        assertTrue(http1Result.allowWeakServerEtags)
        assertFalse(http1Result.http2Enabled)
        val http1State = ServerPresets.detect(http1Result)
        assertEquals(ServerPresets.LEGACY_COMPAT_ID, http1State.presetId)
        assertTrue(http1State.isExactMatch)
        val http1Limits = ServerPresets.resultingActiveLimits(weakProfile, ServerPresets.HTTP1_CONSERVATIVE)
        assertTrue(http1Limits.any { it.contains("Weak", ignoreCase = true) })
        assertTrue(http1Limits.any { it.contains("HTTP/1.1", ignoreCase = true) })
        assertTrue(http1Limits.any { it.contains("Weak-server compatibility remains active") })
        val http1Confirm = ServerPresets.confirmationText(weakProfile, ServerPresets.HTTP1_CONSERVATIVE)
        assertTrue(http1Confirm.contains("HTTP/2: On → Off"))
        assertTrue(http1Confirm.contains("Resulting active limits:"))
        assertTrue(http1Confirm.contains("Weak-server compatibility remains active"))
        assertFalse(http1Confirm.contains("No field values change"))
        assertEquals(
            http1Limits,
            ServerSettingsUi.presetResultingLimits(weakProfile, ServerPresets.HTTP1_CONSERVATIVE),
        )
        assertEquals(
            http1State,
            ServerSettingsUi.presetResultingState(weakProfile, ServerPresets.HTTP1_CONSERVATIVE),
        )

        // NO_DEPTH0_STAT on a weak profile yields a custom combined state with
        // explicit weak/Depth-0 fallback notes.
        val combined = ServerPresets.apply(weakProfile, "NO_DEPTH0_STAT")!!
        assertTrue(combined.allowWeakServerEtags && combined.disableDepth0Stat)
        val combinedState = ServerPresets.detect(combined)
        assertNull(combinedState.presetId)
        assertFalse(combinedState.isExactMatch)
        val combinedLimits = ServerPresets.resultingActiveLimits(weakProfile, ServerPresets.NO_DEPTH0_STAT)
        assertTrue(combinedLimits.any { it.contains("Weak", ignoreCase = true) })
        assertTrue(combinedLimits.any { it.contains("Depth-0", ignoreCase = true) })
        assertTrue(combinedLimits.any { it.contains("Combined fallback") })
        val combinedConfirm = ServerPresets.confirmationText(weakProfile, ServerPresets.NO_DEPTH0_STAT)
        assertTrue(combinedConfirm.contains("Resulting active limits:"))
        assertTrue(combinedConfirm.contains("Combined fallback"))
        assertTrue(combinedConfirm.contains("Depth-0 stat skipped") ||
            combinedConfirm.contains("Depth-0 stat probes skipped") ||
            combinedConfirm.contains("Depth-0"))
        assertTrue(ServerPresets.NO_DEPTH0_STAT.riskNote.contains("same-size remote edit"))
        assertTrue(ServerPresets.NO_DEPTH0_STAT.riskNote.contains("next listing"))

        // STANDARD clears retained compatibility fields and resulting limits reflect that.
        val custom = profile().copy(allowWeakServerEtags = true, disableDepth0Stat = true)
        val standardLimits = ServerPresets.resultingActiveLimits(custom, ServerPresets.STANDARD)
        assertTrue(standardLimits.none { it.contains("Weak-server compatibility remains active") })
        assertTrue(standardLimits.none { it.contains("Combined fallback") })
        assertTrue(ServerPresets.detect(ServerPresets.STANDARD.apply(custom)).isExactMatch)
        assertEquals(ServerPresets.STANDARD_ID, ServerPresets.detect(ServerPresets.STANDARD.apply(custom)).presetId)
    }

    @Test
    fun recommendationsSkipAlreadyActiveNoOpAndTargetNextApplicableProfilePreset() {
        val caps = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
            depth0Supported = false,
            depth1Supported = true,
        )
        assertEquals(
            listOf(ServerPresets.LEGACY_WEAK_ETAG_ID, ServerPresets.NO_DEPTH0_STAT_ID),
            ServerPresets.recommendedPresetIds(caps),
        )
        val weakActive = profile().copy(allowWeakServerEtags = true)
        assertEquals(
            listOf(ServerPresets.NO_DEPTH0_STAT_ID),
            ServerPresets.recommendedPresetIds(caps, weakActive),
        )
        val uiPresets = ServerSettingsUi.recommendedPresets(caps, weakActive)
        assertEquals(listOf(ServerPresets.NO_DEPTH0_STAT_ID), uiPresets.map { it.id })
        val lines = ServerSettingsUi.presetRecommendationLines(caps, weakActive)
        assertTrue(lines.none { it.contains("Weak ETag compatibility") })
        assertTrue(lines.any { it.contains("Depth-0", ignoreCase = true) })

        val weakOnlyCaps = ServerCapabilities(
            etagSupported = true,
            etagStrength = EtagStrength.WEAK,
            depth0Supported = true,
            depth1Supported = true,
        )
        assertTrue(ServerPresets.recommendedPresetIds(weakOnlyCaps).contains(ServerPresets.LEGACY_WEAK_ETAG_ID))
        // Already-active preset is filtered: no recommendation or UI button target.
        assertTrue(ServerPresets.recommendedPresetIds(weakOnlyCaps, weakActive).isEmpty())
        assertTrue(ServerSettingsUi.recommendedPresets(weakOnlyCaps, weakActive).isEmpty())
        assertTrue(ServerSettingsUi.presetRecommendationLines(weakOnlyCaps, weakActive).isEmpty())
        // Custom legacy compat already has weak on; applying weak preset is a no-op.
        val legacyCompat = profile().copy(allowWeakServerEtags = true, http2Enabled = false)
        assertTrue(ServerPresets.recommendedPresetIds(weakOnlyCaps, legacyCompat).isEmpty())
        assertTrue(ServerSettingsUi.recommendedPresets(weakOnlyCaps, legacyCompat).isEmpty())
    }

    @Test
    fun disableDepth0StatNextListingBaselineAndSameSizeEditWindowRisk() {
        val upload = EngineFixture()
        val uploadRoot = upload.tree()
        val uploadRule = upload.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "up")
        upload.store.state = AppState(
            profiles = listOf(upload.profile.copy(disableDepth0Stat = true)),
            rules = listOf(uploadRule),
        )
        upload.fs.addFile(uploadRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        val first = sync(upload)
        assertEquals(0, first.errors)
        assertEquals(1, first.uploaded)
        assertTrue(upload.remote.statCalls.isEmpty())
        val uploaded = upload.store.state.syncedFiles.single()
        assertNull(uploaded.remoteEtag)
        assertEquals(0L, uploaded.remoteModified)

        // The next listing refreshes the missing ETag/mtime baseline.
        upload.remote.etags["up/a.txt"] = "\"e-next\""
        upload.remote.modifiedTimes["up/a.txt"] = 1234L
        val second = sync(upload)
        assertEquals(0, second.errors)
        assertEquals(0, second.uploaded)
        assertTrue(upload.remote.statCalls.isEmpty())
        val refreshed = upload.store.state.syncedFiles.single()
        assertEquals("\"e-next\"", refreshed.remoteEtag)
        assertEquals(1234L, refreshed.remoteModified)

        // Same-size remote edit made before the next listing is inside the
        // documented baseline window and is not detected (risk note).
        val window = EngineFixture()
        val windowRoot = window.tree()
        val windowRule = window.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val localNode = window.fs.addFile(windowRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        window.store.state = AppState(
            profiles = listOf(window.profile.copy(disableDepth0Stat = true)),
            rules = listOf(windowRule),
        )
        val initial = sync(window)
        assertEquals(0, initial.errors)
        assertEquals(1, initial.uploaded)
        assertNull(window.store.state.syncedFiles.single().remoteEtag)
        window.remote.addFile("sync/a.txt", "HELLO".toByteArray(), modified = 3000L)
        window.remote.etags["sync/a.txt"] = "\"e-edited\""
        val afterEdit = sync(window)
        assertEquals(0, afterEdit.errors)
        assertEquals(0, afterEdit.uploaded)
        assertEquals(0, afterEdit.downloaded)
        assertEquals(0, afterEdit.conflicts)
        assertEquals("hello", String((localNode as FakeLocalFs.Node).content))
        assertEquals("HELLO", String(window.remote.files["sync/a.txt"]!!))
        // Baseline is captured from this listing after the edit.
        val afterWindow = window.store.state.syncedFiles.single()
        assertEquals("\"e-edited\"", afterWindow.remoteEtag)
        assertEquals(3000L, afterWindow.remoteModified)
    }

    @Test
    fun disableDepth0StatDeleteRemoteAndConflictResolutionRemainFailClosed() {
        // Delete propagation: pre-mutation stat is skipped -> fail closed when weak off.
        val delete = EngineFixture()
        val deleteRoot = delete.tree()
        val deleteRule = delete.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
            allowMassDeletes = true,
        )
        delete.remote.addFile("sync/a.txt", "abc".toByteArray(), modified = 600L)
        val dummy = delete.fs.addFile(deleteRoot, "a.txt", "abc".toByteArray(), modified = 500L)
        val rec = delete.record(
            deleteRule, dummy, relativePath = "a.txt", syncedAt = delete.now - 1000L,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 0L, remoteEtag = null, localHash = shaText("abc"),
        )
        assertTrue(delete.fs.delete(dummy))
        delete.store.state = AppState(
            profiles = listOf(delete.profile.copy(disableDepth0Stat = true)),
            rules = listOf(deleteRule),
            syncedFiles = listOf(rec),
        )
        val deleteSummary = sync(delete)
        assertEquals(1, deleteSummary.errors)
        assertTrue(delete.remote.statCalls.isEmpty())
        assertTrue(delete.remote.moveCalls.isEmpty())
        assertTrue(deleteSummary.messages.any { it.contains("Depth-0 stat disabled by server preset") })
        assertTrue(delete.remote.files.containsKey("sync/a.txt"))

        // Conflict resolution KEEP_LOCAL also fails closed with weak off...
        val resolve = EngineFixture()
        val resolveRoot = resolve.tree()
        val resolveRule = resolve.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        resolve.fs.addFile(resolveRoot, "a.txt", "local".toByteArray(), modified = 500L)
        resolve.remote.addFile("sync/a.txt", "remote".toByteArray(), modified = 600L)
        resolve.store.state = AppState(
            profiles = listOf(resolve.profile.copy(disableDepth0Stat = true)),
            rules = listOf(resolveRule),
        )
        val strict = runBlocking {
            resolve.engine.resolveConflicts(
                resolveRule.id, setOf("a.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL,
            )
        }
        assertTrue(strict.isFailure)
        assertTrue(strict.exceptionOrNull()!!.message!!.contains("Depth-0 stat disabled by server preset"))
        assertTrue(resolve.remote.moveCalls.isEmpty())
        assertTrue(resolve.remote.files.containsKey("sync/a.txt"))

        // ...and succeeds when weak ETag compatibility is also enabled.
        resolve.store.state = resolve.store.state.copy(
            profiles = listOf(
                resolve.profile.copy(disableDepth0Stat = true, allowWeakServerEtags = true),
            ),
        )
        val weak = runBlocking {
            resolve.engine.resolveConflicts(
                resolveRule.id, setOf("a.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL,
            )
        }
        assertTrue(weak.isSuccess)
        assertEquals(1, weak.getOrNull())
        assertTrue(resolve.remote.statCalls.isEmpty())
        assertFalse(resolve.remote.files.containsKey("sync/a.txt"))
        assertTrue(resolve.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
    }

    @Test
    fun profileWeakFlagAllowsReplaceDownloadWithUnusableListingEtag() {
        fun fixture(profileWeak: Boolean): Pair<EngineFixture, FakeLocalFs.Node> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = false,
            )
            val node = f.fs.addFile(root, "a.txt", "old-local".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "new-remote".toByteArray(), modified = 700L)
            f.remote.etags["sync/a.txt"] = "malformed-etag"
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - 1000L,
                remoteSize = 9, localSize = 9, localModified = 500L,
                remoteModified = 400L, remoteEtag = "\"e1\"",
                localHash = shaText("old-local"),
            )
            f.store.state = AppState(
                profiles = listOf(f.profile.copy(allowWeakServerEtags = profileWeak)),
                rules = listOf(rule),
                syncedFiles = listOf(rec),
            )
            return f to node
        }

        // Rule flag off + profile flag off: unusable listing ETag fails closed.
        val (strict, strictNode) = fixture(profileWeak = false)
        val strictSummary = sync(strict)
        assertEquals(1, strictSummary.errors)
        assertEquals(0, strictSummary.downloaded)
        assertTrue(strictSummary.messages.any { it.contains("invalid remote ETag for replace download") })
        assertEquals("old-local", String((strictNode as FakeLocalFs.Node).content))

        // Profile weak flag enables the replace-download compatibility path.
        val (weak, weakNode) = fixture(profileWeak = true)
        val weakSummary = sync(weak)
        assertEquals(0, weakSummary.errors)
        assertEquals(1, weakSummary.downloaded)
        assertTrue(weakSummary.messages.any { it.contains("weak-server compatibility used for replace download") })
        val weakCurrent = weak.fs.children(weak.fs.tree(weak.fs.treeUriFor("primary:Test"))!!)
            .single { it.name == "a.txt" }
        assertEquals("new-remote", String((weakCurrent as FakeLocalFs.Node).content))
        assertFalse(weak.store.state.syncedFiles.single().integrityMismatch)
    }

    private fun shaText(text: String): String =
        ContentHash.sha256(ByteArrayInputStream(text.toByteArray()))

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
