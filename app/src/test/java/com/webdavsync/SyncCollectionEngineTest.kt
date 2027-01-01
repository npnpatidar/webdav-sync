package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.Store
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.crypto.FileCrypto
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigPayload
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.EncryptedNames
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionError
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionFallbackReason
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncCollectionResponse
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncListingBinding
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingEntry
import com.webdavsync.sync.SyncListingIdentity
import com.webdavsync.sync.SyncListingPolicy
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.SyncListingChecksum
import com.webdavsync.sync.SyncTokenFetchResult
import com.webdavsync.sync.SyncTokenUnavailableReason
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.baselineFromFullListing
import com.webdavsync.sync.toConfigState
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.RuleTemplatesUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DAV-02 S5: per-rule opt-in RFC 6578 `REPORT sync-collection` engine flow,
 * token-first baseline, incremental merge/projection parity, fallback and
 * removal-confirmation policy, staleness, atomic state+records commit,
 * sanitized notes, token-fetch transport and field/codec/archive/form/store
 * contracts.
 */
class SyncCollectionEngineTest {
    private val token1 = "https://sync.example/token/1"
    private val token2 = "https://sync.example/token/2"
    private val token3 = "https://sync.example/token/3"
    private val pass = "correct horse battery staple"

    private fun sync(engine: com.webdavsync.sync.SyncEngine) = runBlocking { engine.runAll() }

    private fun capsProfile(f: EngineFixture, supported: Boolean? = true): ServerProfile {
        val caps = supported?.let { ServerCapabilities(syncCollectionSupported = it) }
        return f.profile.copy(lastCapabilities = caps)
    }

    private fun fileEntry(
        path: String,
        size: Long = 5L,
        etag: String? = "\"e-$path\"",
        modified: Long? = 1_000L,
        checksum: SyncListingChecksum? = null,
        malformed: Boolean = false,
    ) = SyncListingEntry(
        relativePath = path,
        isCollection = false,
        size = size,
        etag = etag,
        lastModifiedEpochMs = modified,
        checksum = checksum,
        checksumMalformed = malformed,
    )

    private fun dirEntry(path: String) = SyncListingEntry(
        relativePath = path,
        isCollection = true,
        size = -1L,
    )

    private fun withParentCollections(entries: List<SyncListingEntry>): List<SyncListingEntry> {
        val byPath = LinkedHashMap<String, SyncListingEntry>()
        for (entry in entries) {
            val parts = entry.relativePath.split('/')
            for (i in 1 until parts.size) {
                val dir = parts.take(i).joinToString("/")
                byPath.putIfAbsent(dir, dirEntry(dir))
            }
            byPath[entry.relativePath] = entry
        }
        return byPath.values.sortedBy { it.relativePath }
    }

    private fun encodedState(
        rule: FolderRule,
        profile: ServerProfile,
        entries: List<SyncListingEntry>,
        token: String = token1,
        nowMs: Long,
        level: SyncLevel = SyncLevel.forRecursive(rule.recursive),
    ): Pair<SyncListingState, String> {
        val identity = requireNotNull(SyncListingBinding.identityFor(rule, profile))
        val baseline = baselineFromFullListing(
            identity = identity,
            fullListing = withParentCollections(entries),
            syncToken = token,
            nowMs = nowMs,
            syncLevel = level,
        )
        require(baseline.commitAllowed) { "baseline failed: ${baseline.error}" }
        val state = requireNotNull(baseline.state)
        return state to requireNotNull(SyncListingCodec.encode(state))
    }

    private fun seedState(
        f: EngineFixture,
        rule: FolderRule,
        profile: ServerProfile,
        entries: List<SyncListingEntry>,
        token: String = token1,
        nowMs: Long = f.now,
        stateOverride: ((SyncListingState) -> SyncListingState)? = null,
    ): SyncListingState {
        val (base, _) = encodedState(rule, profile, entries, token, nowMs)
        val state = stateOverride?.invoke(base) ?: base
        val encoded = requireNotNull(SyncListingCodec.encode(state))
        f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to encoded))
        return state
    }

    private fun storedState(f: EngineFixture, ruleId: String = "r1"): SyncListingState? =
        runBlocking { f.store.loadSyncListingState(ruleId) }

    private fun rawEntriesForRemote(f: EngineFixture, rule: FolderRule): List<SyncListingEntry> {
        val root = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val prefix = if (root.isEmpty()) "" else "$root/"
        val byPath = LinkedHashMap<String, SyncListingEntry>()
        for ((path, bytes) in f.remote.files) {
            if (!path.startsWith(prefix)) continue
            val rel = path.removePrefix(prefix)
            if (rel.isEmpty()) continue
            val parts = rel.split('/')
            for (i in 1 until parts.size) {
                val dir = parts.take(i).joinToString("/")
                byPath.putIfAbsent(dir, dirEntry(dir))
            }
            byPath[rel] = SyncListingEntry(
                relativePath = rel,
                isCollection = false,
                size = f.remote.listedSizes[path] ?: bytes.size.toLong(),
                etag = f.remote.etags[path],
                lastModifiedEpochMs = f.remote.lastModified[path],
                checksum = f.remote.checksums[path]?.let { SyncListingChecksum.fromServerChecksum(it) },
                checksumMalformed = path in f.remote.malformedChecksumPaths,
            )
        }
        return withParentCollections(byPath.values.toList())
    }

    // ---- REPORT XML helpers (parsed through the real S1 parser) -------------

    private fun rootPath(rule: FolderRule): String =
        "/" + WebDavPaths.normalizeRemotePath(rule.remotePath)

    private fun reportHref(rule: FolderRule, relativePath: String): String {
        val root = WebDavPaths.normalizeRemotePath(rule.remotePath)
        val encodedRel = relativePath.split('/').joinToString("/") { pctEncode(it) }
        return if (root.isEmpty()) "/$encodedRel" else "/$root/$encodedRel"
    }

    private fun selfHref(rule: FolderRule): String {
        val root = WebDavPaths.normalizeRemotePath(rule.remotePath)
        return if (root.isEmpty()) "/" else "/$root/"
    }

    private fun changedResponseXml(
        rule: FolderRule,
        path: String,
        size: Long = 5L,
        etag: String = "\"e-$path\"",
        collection: Boolean = false,
        extraProps: String = "",
    ): String {
        val resType = if (collection) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>"
        val href = reportHref(rule, path) + if (collection) "/" else ""
        return "<D:response><D:href>$href</D:href><D:propstat><D:prop>" +
            resType + "<D:getcontentlength>$size</D:getcontentlength>" +
            "<D:getlastmodified>Wed, 01 Jan 2025 10:00:00 GMT</D:getlastmodified>" +
            "<D:getetag>$etag</D:getetag>$extraProps" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun removedResponseXml(rule: FolderRule, path: String): String =
        "<D:response><D:href>${reportHref(rule, path)}</D:href>" +
            "<D:status>HTTP/1.1 404 Not Found</D:status></D:response>"

    private fun child403ResponseXml(rule: FolderRule, path: String): String =
        "<D:response><D:href>${reportHref(rule, path)}/</D:href>" +
            "<D:status>HTTP/1.1 403 Forbidden</D:status>" +
            "<D:error><D:supported-report/></D:error></D:response>"

    private fun truncatedMarkerXml(rule: FolderRule): String =
        "<D:response><D:href>${selfHref(rule)}</D:href>" +
            "<D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>"

    private fun reportResult(
        rule: FolderRule,
        responses: List<String>,
        token: String,
        truncated: Boolean = false,
    ): SyncCollectionReportResult.Multistatus {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
            for (r in responses) append(r)
            if (truncated) append(truncatedMarkerXml(rule))
            append("<D:sync-token>")
            append(token)
            append("</D:sync-token></D:multistatus>")
        }
        val parsed = SyncCollection.parse(
            xml = body,
            requestPath = rootPath(rule),
            expectedOrigin = "https://dav.example.com",
            initialSync = false,
        )
        assertTrue("test XML should parse: ${parsed.error}", parsed.error == null)
        return SyncCollectionReportResult.Multistatus(parsed)
    }

    private fun fallback(reason: SyncCollectionFallbackReason, status: Int? = 405) =
        SyncCollectionReportResult.Fallback(reason = reason, httpStatus = status)

    private fun cleanSyncFixture(
        rule: FolderRule,
        f: EngineFixture = EngineFixture(),
        supported: Boolean? = true,
    ): EngineFixture {
        f.tree()
        f.setState(listOf(rule), profile = capsProfile(f, supported))
        return f
    }

    private fun rootListCalls(f: EngineFixture, root: String = "sync"): List<String> =
        f.remote.listCalls.filter { it == root }

    private fun nonTrashRequestOrder(f: EngineFixture): List<String> =
        f.remote.requestOrder.filterNot { it.contains("/.wds-trash") }

    // ---- field, codec, archive, form, identity ----------------------------

    @Test
    fun optInFieldDefaultsStrictCodecArchiveIdentityAndFormPreservation() {
        val legacyRule = FolderRule(
            id = "r1",
            profileId = "p1",
            name = "Rule",
            localTreeUri = "content://tree/primary%3ATest",
            localLabel = "Test",
            remotePath = "sync",
        )
        assertFalse(legacyRule.useSyncCollection)

        val legacy = StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Rule","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.single().useSyncCollection)

        // Corrupt non-boolean values fail closed to false preserving all fields.
        for (bad in listOf("\"yes\"", "1", "0", "\"true\"", "null", "[]")) {
            val decoded = StateCodec.decodeRules(
                """[{"id":"r1","profileId":"p1","name":"Keep me","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync","mode":"UPLOAD_ONLY","useSyncCollection":$bad}]""",
            )
            assertTrue("corrupt bool should still decode: $bad", decoded.ok)
            val rule = decoded.value.single()
            assertFalse("corrupt bool fails closed: $bad", rule.useSyncCollection)
            assertEquals("Keep me", rule.name)
            assertEquals(SyncMode.UPLOAD_ONLY, rule.mode)
            assertEquals("content://tree/x", rule.localTreeUri)
        }

        val enabled = legacyRule.copy(useSyncCollection = true)
        val roundTripped = StateCodec.decodeRules(StateCodec.encodeRules(listOf(enabled)))
        assertTrue(roundTripped.ok)
        assertTrue(roundTripped.value.single().useSyncCollection)
        assertEquals(enabled, roundTripped.value.single())
        // Opt-in toggling never clears synced records (not part of RuleIdentity).
        assertTrue(RuleIdentity.sameIdentity(legacyRule, enabled))

        // Form/save preservation: existing stored value is never lost or enabled.
        val candidateOff = legacyRule.copy(name = "Edited")
        assertTrue(
            FormPreservation.preserveRuleSchedulingFields(candidateOff, enabled).useSyncCollection,
        )
        val candidateOn = enabled.copy(name = "Edited")
        assertFalse(
            FormPreservation.preserveRuleSchedulingFields(candidateOn, legacyRule).useSyncCollection,
        )
        assertFalse(
            FormPreservation.preserveRuleSchedulingFields(candidateOn, legacyRule, updateSchedulingFields = true)
                .useSyncCollection,
        )
        // Other editable scheduling fields still honor update=true while the
        // invisible opt-in field is preserved from existing.
        val scheduleEdit = legacyRule.copy(name = "Edited", priority = 4, useSyncCollection = true)
        assertEquals(
            scheduleEdit.copy(useSyncCollection = false),
            FormPreservation.preserveRuleSchedulingFields(scheduleEdit, legacyRule, updateSchedulingFields = true),
        )

        // Templates preserve an enabled opt-in and it is not template-managed.
        val values = RuleTemplatesUi.FormValues(useSyncCollection = true, name = "Keep")
        assertFalse(RuleTemplatesUi.hasTemplateManagedChanges(values))
        for (template in RuleTemplatesUi.templates) {
            val applied = RuleTemplatesUi.apply(template, values)
            assertTrue(applied.useSyncCollection)
            assertEquals("Keep", applied.name)
        }

        // ConfigArchive strict bool inclusion and old-archive default false.
        val passphrase = pass
        val exported = ConfigArchive.export(
            ConfigState(profiles = listOf(profile()), rules = listOf(enabled)),
            passphrase,
            createdAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.8.0",
        )
        val imported = ConfigArchive.importArchive(exported, passphrase)
        assertTrue(imported.state.rules.single().useSyncCollection)
        assertEquals(enabled, imported.state.rules.single())

        fun rawPayload(ruleExtra: String): String =
            """{"profiles":[{"id":"p1","name":"Home","baseUrl":"https://dav.example.com/dav","username":"me","encryptedPassword":""}],""" +
                """"rules":[{"id":"r1","profileId":"p1","name":"Rule","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"$ruleExtra}],""" +
                """"settings":{},"syncedFiles":[]}"""

        val oldArchive = ConfigArchive.sealRawPayload(
            rawPayload(""), passphrase, 1_700_000_000_000L, "0.7.0",
        )
        assertFalse(ConfigArchive.importArchive(oldArchive, passphrase).state.rules.single().useSyncCollection)
        val newArchive = ConfigArchive.sealRawPayload(
            rawPayload(",\"useSyncCollection\":true"), passphrase, 1_700_000_000_000L, "0.8.0",
        )
        assertTrue(ConfigArchive.importArchive(newArchive, passphrase).state.rules.single().useSyncCollection)
        for (bad in listOf("\"yes\"", "1", "\"true\"")) {
            val forged = ConfigArchive.sealRawPayload(
                rawPayload(",\"useSyncCollection\":$bad"), passphrase, 1_700_000_000_000L, "0.8.0",
            )
            val err = expectArchiveError { ConfigArchive.importArchive(forged, passphrase) }
            assertTrue(
                "strict archive bool must reject $bad",
                err.error == ConfigArchiveError.MALFORMED_PAYLOAD ||
                    err.error == ConfigArchiveError.INVALID_CONFIG,
            )
        }
    }

    private fun profile(): ServerProfile =
        ServerProfile("p1", "Home", "https://dav.example.com/dav", "me", "")

    private fun expectArchiveError(block: () -> Unit): ConfigArchiveException {
        try {
            block()
        } catch (e: ConfigArchiveException) {
            return e
        }
        throw AssertionError("Expected ConfigArchiveException")
    }

    private class StoreFixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-s5-store").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(dir, "s5.preferences_pb") },
        )
        val store = Store(dataStore, true)

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun storeToggleOffAndOnClearsListingStateWhileKeepingRecords() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile()
            var r1 = FolderRule(
                id = "r1", profileId = "p1", name = "Rule",
                localTreeUri = "content://tree/primary%3ATest", localLabel = "Test",
                remotePath = "sync", useSyncCollection = true,
            )
            val record = SyncedFileRecord(
                localUri = "content://doc/a.txt", ruleId = "r1", relativePath = "a.txt",
                syncedAtEpochMs = 1_000L, direction = "UPLOAD", localSize = 5L, remoteSize = 5L,
            )
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.saveSyncedFiles(listOf(record))
            val id = requireNotNull(SyncListingBinding.identityFor(r1, p1))
            val base = baselineFromFullListing(
                identity = id,
                fullListing = listOf(fileEntry("a.txt")),
                syncToken = token1,
                nowMs = 1_700_000_000_000L,
            )
            val enc = requireNotNull(SyncListingCodec.encode(requireNotNull(base.state)))
            val listingKey = stringPreferencesKey("sync_listing_states_json")
            suspend fun seed(): Boolean = f.store.saveSyncListingState("r1", id, enc)
            suspend fun rawHasRule(): Boolean = runBlocking {
                StateCodec.decodeSyncListingStates(
                    f.dataStore.data.first()[listingKey],
                ).value.containsKey("r1")
            }

            assertTrue(seed())
            assertNotNull(f.store.loadSyncListingState("r1"))
            // Same value true->true and non-identity rename preserve state/records.
            r1 = r1.copy(name = "Renamed")
            f.store.saveRules(listOf(r1))
            assertNotNull(f.store.loadSyncListingState("r1"))
            assertEquals(1, f.store.load().syncedFiles.size)

            // true -> false clears only the device-local listing state; records stay.
            val off = r1.copy(useSyncCollection = false)
            f.store.saveRules(listOf(off))
            assertNull(f.store.loadSyncListingState("r1"))
            assertFalse(rawHasRule())
            assertEquals(listOf(record), f.store.load().syncedFiles)
            assertTrue(f.store.load().corruptKeys.isEmpty())

            // false -> true starts a fresh baseline: no stale state reused.
            assertTrue(seed())
            assertNotNull(f.store.loadSyncListingState("r1"))
            f.store.saveRules(listOf(off))
            f.store.saveRules(listOf(r1))
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(listOf(record), f.store.load().syncedFiles)

            // updateRulesAndSynced has the same toggle-off/on clearing contract.
            assertTrue(seed())
            assertNotNull(f.store.loadSyncListingState("r1"))
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") it.copy(useSyncCollection = false) else it }) to synced
            }
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(listOf(record), f.store.load().syncedFiles)
            assertTrue(seed())
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") it.copy(useSyncCollection = false) else it }) to synced
            }
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") it.copy(useSyncCollection = true) else it }) to synced
            }
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(listOf(record), f.store.load().syncedFiles)
        }
    }

    // ---- token-fetch transport ------------------------------------------------

    private fun tokenPropfindXml(
        basePath: String = "/dav/root/",
        token: String? = token1,
        status: String = "HTTP/1.1 200 OK",
    ): String {
        val prop = if (token != null) "<D:sync-token>$token</D:sync-token>" else ""
        return """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""" +
            """<D:response><D:href>$basePath</D:href><D:propstat><D:prop>$prop</D:prop>""" +
            """<D:status>$status</D:status></D:propstat></D:response></D:multistatus>"""
    }

    @Test
    fun webDavClientFetchSyncTokenExactRequestParsingAndErrorMapping() {
        val server = MockWebServer()
        server.start()
        try {
            fun client() = WebDavClient(
                baseUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "s3cret",
                retries = 0,
                backoffClockMs = { System.nanoTime() / 1_000_000L },
                backoffWallClockMs = { System.currentTimeMillis() },
                backoffSleepMs = { },
            )
            fun enqueue(code: Int, body: String = "") {
                server.enqueue(
                    MockResponse().setResponseCode(code)
                        .setHeader("Content-Type", "application/xml; charset=utf-8")
                        .setBody(body),
                )
            }

            enqueue(207, tokenPropfindXml())
            val ok = client().fetchSyncToken("root")
            assertTrue(ok is SyncTokenFetchResult.Available)
            assertEquals(token1, (ok as SyncTokenFetchResult.Available).token)
            val req = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PROPFIND", req.method)
            assertEquals("/dav/root/", req.path)
            assertEquals("0", req.getHeader("Depth"))
            assertEquals(SyncCollection.CONTENT_TYPE, req.getHeader("Content-Type"))
            assertEquals(SyncCollection.SYNC_TOKEN_PROPFIND_BODY, req.body.readUtf8())
            assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
            assertFalse(ok.toString().contains(token1))

            // 404 propstat (property unavailable) / invalid / missing token.
            enqueue(
                207,
                tokenPropfindXml(
                    token = null,
                    status = "HTTP/1.1 404 Not Found",
                ),
            )
            assertEquals(
                SyncTokenUnavailableReason.INVALID_TOKEN,
                (client().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable).reason,
            )
            enqueue(207, tokenPropfindXml(token = "not a uri"))
            assertEquals(
                SyncTokenUnavailableReason.INVALID_TOKEN,
                (client().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable).reason,
            )
            enqueue(207, "<html>login</html>")
            assertEquals(
                SyncTokenUnavailableReason.MALFORMED,
                (client().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable).reason,
            )

            // Missing collection -> NOT_FOUND (caller keeps missing-root flow).
            enqueue(404, "")
            val notFound = client().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable
            assertEquals(SyncTokenUnavailableReason.NOT_FOUND, notFound.reason)
            assertEquals(404, notFound.httpStatus)
            // Rejected property/Depth/Forbidden -> graceful unsupported. Token
            // PROPFIND 403 is graceful (unlike REPORT 403); the subsequent
            // authoritative full listing surfaces a real auth 403.
            for (status in listOf(400, 403, 405, 409, 415, 422, 501)) {
                enqueue(status, "")
                val unavailable = client().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable
                assertEquals(
                    "status $status",
                    SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED,
                    unavailable.reason,
                )
                assertEquals(status, unavailable.httpStatus)
                server.takeRequest(2, TimeUnit.SECONDS)!!
            }

            // Hard auth/429/5xx propagate (never masked).
            for (status in listOf(401, 429, 500)) {
                enqueue(status, "")
                val err = assertThrows(HttpStatusException::class.java) {
                    client().fetchSyncToken("root")
                }
                assertEquals(status, err.code)
                assertFalse(err.message.orEmpty().contains(token1))
                server.takeRequest(2, TimeUnit.SECONDS)!!
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webDavClientFetchSyncTokenCancellationRetryRedirectOversizeAndMalformed() {
        val server = MockWebServer()
        server.start()
        try {
            fun makeClient(
                retries: Int = 0,
                http: OkHttpClient = OkHttpClient.Builder().build(),
                cancel: (() -> Boolean)? = null,
            ) = WebDavClient(
                baseUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "s3cret",
                http = http,
                retries = retries,
                backoffClockMs = { System.nanoTime() / 1_000_000L },
                backoffWallClockMs = { System.currentTimeMillis() },
                backoffSleepMs = { },
                bandwidthCancelled = cancel ?: { false },
            )
            fun enqueueXml(code: Int, body: String, chunked: Boolean = false) {
                val response = MockResponse()
                    .setResponseCode(code)
                    .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                if (chunked) response.setChunkedBody(body, 8) else response.setBody(body)
                server.enqueue(response)
            }

            // 429 retry eventually yields a token (Retry-After 0 avoids sleep).
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
            enqueueXml(207, tokenPropfindXml())
            val retryClient = makeClient(retries = 2)
            val retried = retryClient.fetchSyncToken("root")
            assertTrue(retried is SyncTokenFetchResult.Available)
            assertEquals(token1, (retried as SyncTokenFetchResult.Available).token)
            assertEquals(2, server.requestCount)
            assertEquals(1L, retryClient.requestRetryCount())
            repeat(2) {
                val req = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PROPFIND", req.method)
                assertEquals(SyncCollection.SYNC_TOKEN_PROPFIND_BODY, req.body.readUtf8())
            }

            // Redirect is never followed and maps to a static hard error.
            val beforeRedirect = server.requestCount
            server.enqueue(
                MockResponse().setResponseCode(302).setHeader("Location", "https://other.example/dav/root/"),
            )
            val redirect = assertThrows(HttpStatusException::class.java) {
                makeClient().fetchSyncToken("root")
            }
            assertEquals(302, redirect.code)
            assertTrue(redirect.message.orEmpty().contains("redirects are not followed"))
            assertFalse(redirect.message.orEmpty().contains(token1))
            assertEquals(beforeRedirect + 1, server.requestCount)
            assertEquals("PROPFIND", server.takeRequest(2, TimeUnit.SECONDS)!!.method)

            // Declared-length and chunked streaming oversize bodies fail closed.
            val beforeOversize = server.requestCount
            enqueueXml(207, tokenPropfindXml())
            val declared = makeClient().fetchSyncToken(
                "root", SyncCollectionLimits(maxXmlBytes = 64),
            ) as SyncTokenFetchResult.Unavailable
            assertEquals(SyncTokenUnavailableReason.MALFORMED, declared.reason)
            assertEquals(207, declared.httpStatus)
            server.takeRequest(2, TimeUnit.SECONDS)!!

            enqueueXml(207, tokenPropfindXml(), chunked = true)
            val chunked = makeClient().fetchSyncToken(
                "root", SyncCollectionLimits(maxXmlBytes = 64),
            ) as SyncTokenFetchResult.Unavailable
            assertEquals(SyncTokenUnavailableReason.MALFORMED, chunked.reason)
            server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(beforeOversize + 2, server.requestCount)

            // Malformed UTF-8 and DTD/entity bodies fail closed as MALFORMED.
            server.enqueue(
                MockResponse().setResponseCode(207)
                    .setHeader("Content-Type", SyncCollection.CONTENT_TYPE)
                    .setBody(Buffer().write(byteArrayOf(0x3C, 0xC3.toByte(), 0x28))),
            )
            val badUtf8 = makeClient().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable
            assertEquals(SyncTokenUnavailableReason.MALFORMED, badUtf8.reason)
            server.takeRequest(2, TimeUnit.SECONDS)!!

            enqueueXml(
                207,
                "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>" +
                    "<D:multistatus xmlns:D=\"DAV:\"/>",
            )
            val dtd = makeClient().fetchSyncToken("root") as SyncTokenFetchResult.Unavailable
            assertEquals(SyncTokenUnavailableReason.MALFORMED, dtd.reason)
            server.takeRequest(2, TimeUnit.SECONDS)!!

            // Predicate already set: cancels before any request.
            val countBeforePredicate = server.requestCount
            val predicateCancel = assertThrows(CancellationException::class.java) {
                makeClient(cancel = { true }).fetchSyncToken("root")
            }
            assertNotNull(predicateCancel)
            assertEquals(countBeforePredicate, server.requestCount)

            // Thread interrupt before the call propagates as CancellationException.
            val interrupted = try {
                Thread.currentThread().interrupt()
                makeClient().fetchSyncToken("root")
                null
            } catch (e: Throwable) {
                e
            } finally {
                Thread.interrupted()
            }
            assertTrue("expected CancellationException, got $interrupted", interrupted is CancellationException)

            // Cancellation during 207 body read maps to CancellationException
            // (never IOException -> RuleRunFailure).
            val stopBody = AtomicBoolean(false)
            val bodyHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val resp = chain.proceed(chain.request())
                    val delegate = resp.body
                    if (delegate == null) {
                        resp
                    } else {
                        val wrapped = object : ResponseBody() {
                            override fun contentType() = delegate.contentType()
                            override fun contentLength() = delegate.contentLength()
                            override fun source(): BufferedSource {
                                val raw = delegate.source()
                                val source = object : Source {
                                    override fun read(sink: Buffer, byteCount: Long): Long {
                                        val n = raw.read(sink, byteCount)
                                        if (n > 0L) stopBody.set(true)
                                        return n
                                    }

                                    override fun timeout(): Timeout = raw.timeout()
                                    override fun close() = raw.close()
                                }
                                return source.buffer()
                            }
                        }
                        resp.newBuilder().body(wrapped).build()
                    }
                }
                .build()
            enqueueXml(207, tokenPropfindXml())
            val bodyCancelled = assertThrows(CancellationException::class.java) {
                makeClient(http = bodyHttp, cancel = { stopBody.get() }).fetchSyncToken("root")
            }
            assertNotNull(bodyCancelled)
            server.takeRequest(2, TimeUnit.SECONDS)!!

            // A body read aborted by cancellation/interrupt that surfaces as
            // IOException from the underlying stream is translated to
            // CancellationException (never leaks as IOException/RuleRunFailure).
            run {
                val stopRead = AtomicBoolean(false)
                val syntheticHttp = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val body = object : ResponseBody() {
                            override fun contentType() = SyncCollection.CONTENT_TYPE.toMediaType()
                            override fun contentLength() = 128L
                            override fun source(): BufferedSource {
                                val source = object : Source {
                                    override fun read(sink: Buffer, byteCount: Long): Long {
                                        stopRead.set(true)
                                        throw IOException("socket closed")
                                    }

                                    override fun timeout(): Timeout = Timeout()
                                    override fun close() = Unit
                                }
                                return source.buffer()
                            }
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(207)
                            .message("Multi-Status")
                            .body(body)
                            .build()
                    }
                    .build()
                val translated = assertThrows(CancellationException::class.java) {
                    makeClient(http = syntheticHttp, cancel = { stopRead.get() }).fetchSyncToken("root")
                }
                assertNotNull(translated)
            }
            run {
                val syntheticHttp = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val body = object : ResponseBody() {
                            override fun contentType() = SyncCollection.CONTENT_TYPE.toMediaType()
                            override fun contentLength() = 128L
                            override fun source(): BufferedSource {
                                val source = object : Source {
                                    override fun read(sink: Buffer, byteCount: Long): Long {
                                        Thread.currentThread().interrupt()
                                        throw IOException("interrupted")
                                    }

                                    override fun timeout(): Timeout = Timeout()
                                    override fun close() = Unit
                                }
                                return source.buffer()
                            }
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(207)
                            .message("Multi-Status")
                            .body(body)
                            .build()
                    }
                    .build()
                val thrown = try {
                    makeClient(http = syntheticHttp).fetchSyncToken("root")
                    null
                } catch (e: Throwable) {
                    e
                } finally {
                    Thread.interrupted()
                }
                assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
            }

            // Cancellation during retry/backoff uses the token PROPFIND cancel
            // hook (not REPORT-only): no retry request is sent.
            val stopRetry = AtomicBoolean(false)
            val retryHttp = OkHttpClient.Builder()
                .addNetworkInterceptor { chain ->
                    val resp = chain.proceed(chain.request())
                    if (resp.code == 503) stopRetry.set(true)
                    resp
                }
                .build()
            server.enqueue(MockResponse().setResponseCode(503))
            enqueueXml(207, tokenPropfindXml())
            val countBeforeRetryCancel = server.requestCount
            val retryCancelled = assertThrows(CancellationException::class.java) {
                makeClient(retries = 2, http = retryHttp, cancel = { stopRetry.get() })
                    .fetchSyncToken("root")
            }
            assertNotNull(retryCancelled)
            assertEquals(countBeforeRetryCancel + 1, server.requestCount)
            server.takeRequest(2, TimeUnit.SECONDS)!!
        } finally {
            server.shutdown()
        }
    }

    // ---- token-first baseline ------------------------------------------------

    @Test
    fun tokenFirstBaselineFetchesTokenBeforeFullListingAndPersistsStateWithRecords() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modifiedMs = 1_234L)
        f.remote.etags["sync/a.txt"] = "\"etag-a\""
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }

        val summary = sync(f.engine)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.reportCalls.isEmpty())
        val tokenIndex = f.remote.requestOrder.indexOf("token:sync")
        val listIndex = f.remote.requestOrder.indexOf("list:sync")
        assertTrue("token requested first: ${f.remote.requestOrder}", tokenIndex >= 0)
        assertTrue("full list after token: ${f.remote.requestOrder}", listIndex > tokenIndex)

        val state = storedState(f)
        assertNotNull(state)
        assertEquals(token1, state!!.syncToken)
        assertEquals(SyncLevel.INFINITE.value, state.syncLevel)
        assertEquals(0, state.incrementalReportsSinceFull)
        assertEquals(f.now, state.lastFullReconcileAtMs)
        assertEquals(f.now, state.tokenUpdatedAtMs)
        assertEquals(
            SyncListingBinding.identityFor(rule, profile),
            state.identity,
        )
        assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        val remoteId = f.remote.files.getValue("sync/a.txt")
        assertArrayEquals("hello".toByteArray(), remoteId)
        assertTrue(f.store.state.syncedFiles.any { it.relativePath == "a.txt" })
        // Raw snapshot keeps only hashed identity/opaque token, no raw token in logs.
        assertTrue(f.store.state.logs.isNotEmpty())
        assertFalse(f.store.state.logs.joinToString("\n") { it.message }.contains(token1))
    }

    @Test
    fun tokenFetchUnavailableRunsFullListingWithoutPersistingStateAndLogsNote() {
        for (unavailable in listOf(
            SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.UNSUPPORTED),
            SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.INVALID_TOKEN, 207),
            SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.MALFORMED, 207),
            SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.NOT_FOUND, 404),
        )) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", useSyncCollection = true)
            f.setState(listOf(rule), profile = capsProfile(f))
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.onFetchSyncToken = { unavailable }

            val summary = sync(f.engine)
            assertEquals(1, summary.downloaded)
            assertEquals(0, summary.errors)
            assertNull(storedState(f))
            assertTrue(f.remote.reportCalls.isEmpty())
            assertEquals("token:sync", f.remote.requestOrder.first())
            assertTrue(f.remote.requestOrder.contains("list:sync"))
            val message = f.store.state.logs.single().message
            assertTrue(message.contains("sync-collection sync token unavailable"))
            assertFalse(message.contains(token1))
        }
    }

    // ---- incremental flow + projection --------------------------------------

    @Test
    fun incrementalTokenOnlyResponseAppliesNewTokenCountersAndNoFullPropfind() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        val stateNow = f.now - 1_000L
        seedState(f, rule, profile, emptyList(), token = token1, nowMs = stateNow)
        f.now += 5_000L
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }

        val summary = sync(f.engine)
        assertEquals(0, summary.errors)
        assertEquals(1, f.remote.reportCalls.size)
        val call = f.remote.reportCalls.single()
        assertEquals("sync", call.remoteRelativePath)
        assertEquals(token1, call.syncToken)
        assertEquals(SyncLevel.INFINITE, call.syncLevel)
        assertNull(call.limit)
        assertFalse(call.initialSync)
        assertNull(call.origin)
        assertTrue(f.remote.syncTokenCalls.isEmpty())
        assertTrue(rootListCalls(f).isEmpty())

        val state = storedState(f)!!
        assertEquals(token2, state.syncToken)
        assertEquals(1, state.incrementalReportsSinceFull)
        assertEquals(f.now, state.tokenUpdatedAtMs)
        assertEquals(stateNow, state.lastFullReconcileAtMs)
    }

    @Test
    fun incrementalSameTokenNoOpKeepsStateAndChangedEntryMerges() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedState(f, rule, profile, listOf(fileEntry("a.txt", size = 5L)), token = token1, nowMs = f.now - 1_000L)
        f.now += 1_000L
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token1) }

        assertEquals(0, sync(f.engine).errors)
        val noOp = storedState(f)!!
        assertEquals(token1, noOp.syncToken)
        assertEquals(0, noOp.incrementalReportsSinceFull)
        assertTrue(rootListCalls(f).isEmpty())

        // Changed entry + new token applies through S2 merge and projection.
        f.now += 1_000L
        f.remote.onReportSyncCollection = {
            reportResult(
                rule,
                listOf(changedResponseXml(rule, "a.txt", size = 7L, etag = "\"new\"")),
                token2,
            )
        }
        assertEquals(0, sync(f.engine).errors)
        val changed = storedState(f)!!
        assertEquals(token2, changed.syncToken)
        assertEquals(1, changed.incrementalReportsSinceFull)
        assertEquals(7L, changed.entries.single { it.relativePath == "a.txt" }.size)
        assertEquals("\"new\"", changed.entries.single { it.relativePath == "a.txt" }.etag)
        assertTrue(rootListCalls(f).isEmpty())
    }

    @Test
    fun incrementalChangedDirectoryAndFileUpdateProjectionForPlanner() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedState(f, rule, profile, listOf(dirEntry("sub")), token = token1, nowMs = f.now - 1_000L)
        // Remote has the new file and matching PROPFIND backing so full listing parity holds.
        f.remote.addFile("sync/sub/b.txt", "hello".toByteArray())
        f.remote.onReportSyncCollection = {
            reportResult(
                rule,
                listOf(
                    changedResponseXml(rule, "sub", collection = true, size = -1L),
                    changedResponseXml(rule, "sub/b.txt", size = 5L, etag = "\"e-b\""),
                ),
                token2,
            )
        }

        val summary = sync(f.engine)
        assertEquals(1, summary.downloaded)
        assertEquals(0, summary.errors)
        assertArrayEquals("hello".toByteArray(), f.fs.allNodes.single { it.name == "b.txt" }.content)
        assertTrue(rootListCalls(f).isEmpty())
        assertEquals(token2, storedState(f)!!.syncToken)
    }

    @Test
    fun reportRemovalNeverSynthesizesRemoteDeleteAndFullListingConfirmsAbsence() {
        // Case 1: REPORT says removed but server still has the file -> full
        // PROPFIND is authoritative and keeps it; no remote delete is issued.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)), token = token1, nowMs = f.now - 1_000L,
            )
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.etags["sync/a.txt"] = "\"e-a.txt\""
            var remoteDeletes = 0
            f.remote.beforeDeleteRemote = { remoteDeletes++ }
            f.remote.onReportSyncCollection = {
                reportResult(rule, listOf(removedResponseXml(rule, "a.txt")), token2)
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(0, remoteDeletes)
            assertTrue(f.remote.files.containsKey("sync/a.txt"))
            // Report -> token-first full confirmation list ordering.
            assertEquals(
                listOf("report:sync", "token:sync", "list:sync"),
                nonTrashRequestOrder(f),
            )
            // Clean confirmed removal advances the token/snapshot atomically so
            // the next run can resume incrementally.
            val state = storedState(f)!!
            assertEquals(token2, state.syncToken)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
            assertEquals(0, state.incrementalReportsSinceFull)
            assertEquals(f.now, state.lastFullReconcileAtMs)
            assertEquals(f.now, state.tokenUpdatedAtMs)
            assertTrue(
                f.store.state.logs.single().message.contains("removed members"),
            )

            // Next run: incremental REPORT from the freshly confirmed token; no full PROPFIND.
            f.remote.listCalls.clear()
            f.remote.reportCalls.clear()
            f.remote.syncTokenCalls.clear()
            f.remote.requestOrder.clear()
            f.remote.onFetchSyncToken = { error("next incremental run must not fetch a token") }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token3) }
            val next = sync(f.engine)
            assertEquals(0, next.errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertEquals(token2, f.remote.reportCalls.single().syncToken)
            assertTrue(rootListCalls(f).isEmpty())
            assertTrue(f.remote.syncTokenCalls.isEmpty())
            assertEquals(token3, storedState(f)!!.syncToken)
        }
        // Case 2: remote really absent; confirmation full listing drops it from
        // the current listing without any remote delete, advancing the token.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)), token = token1, nowMs = f.now - 1_000L,
            )
            var remoteDeletes = 0
            f.remote.beforeDeleteRemote = { remoteDeletes++ }
            f.remote.onReportSyncCollection = {
                reportResult(rule, listOf(removedResponseXml(rule, "a.txt")), token2)
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(0, remoteDeletes)
            assertEquals(
                listOf("report:sync", "token:sync", "list:sync"),
                nonTrashRequestOrder(f),
            )
            val state = storedState(f)!!
            assertEquals(token2, state.syncToken)
            assertTrue(state.entries.isEmpty())
            assertEquals(0, state.incrementalReportsSinceFull)
            assertEquals(f.now, state.lastFullReconcileAtMs)
            assertEquals(f.now, state.tokenUpdatedAtMs)

            // Next run resumes incrementally with the confirmed token.
            f.remote.listCalls.clear()
            f.remote.reportCalls.clear()
            f.remote.syncTokenCalls.clear()
            f.remote.requestOrder.clear()
            f.remote.onFetchSyncToken = { error("next incremental run must not fetch a token") }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token3) }
            assertEquals(0, sync(f.engine).errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertEquals(token2, f.remote.reportCalls.single().syncToken)
            assertTrue(rootListCalls(f).isEmpty())
            assertTrue(f.remote.syncTokenCalls.isEmpty())
            assertEquals(token3, storedState(f)!!.syncToken)
        }
    }

    @Test
    fun truncatedPagingCompletesWithPartialTokensAndFailedPagingFallsBack() {
        // Multi-page success: page1 truncated token2, page2 complete token3.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = { call ->
                if (call.syncToken == token1) {
                    reportResult(
                        rule,
                        listOf(changedResponseXml(rule, "a.txt")),
                        token2,
                        truncated = true,
                    )
                } else {
                    reportResult(
                        rule,
                        listOf(changedResponseXml(rule, "b.txt")),
                        token3,
                    )
                }
            }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(2, f.remote.reportCalls.size)
            assertEquals(listOf(token1, token2), f.remote.reportCalls.map { it.syncToken })
            assertTrue(rootListCalls(f).isEmpty())
            val state = storedState(f)!!
            assertEquals(token3, state.syncToken)
            assertEquals(1, state.incrementalReportsSinceFull)
            assertEquals(setOf("a.txt", "b.txt"), state.entries.map { it.relativePath }.toSet())
        }
        // Second page fallback: discard partial merge, authoritative full
        // listing reseeds a fresh token-first baseline.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = { call ->
                if (call.syncToken == token1) {
                    reportResult(
                        rule,
                        listOf(changedResponseXml(rule, "a.txt")),
                        token2,
                        truncated = true,
                    )
                } else {
                    fallback(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL)
                }
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertTrue(f.remote.listCalls.isNotEmpty())
            val state = storedState(f)!!
            assertEquals(token3, state.syncToken)
            assertTrue(state.entries.isEmpty())
            assertEquals(0, state.incrementalReportsSinceFull)
            assertEquals(f.now, state.lastFullReconcileAtMs)
            assertEquals(f.now, state.tokenUpdatedAtMs)
            val message = f.store.state.logs.single().message
            assertTrue(message.contains("UNSUPPORTED_PROTOCOL"))
        }
        // Repeated/visited token loop stops bounded and rereads a fresh baseline.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = {
                reportResult(
                    rule,
                    listOf(changedResponseXml(rule, "a.txt")),
                    token2,
                    truncated = true,
                )
            }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(2, f.remote.reportCalls.size)
            assertTrue(f.remote.listCalls.isNotEmpty())
            assertEquals(token3, storedState(f)!!.syncToken)
            assertTrue(storedState(f)!!.entries.isEmpty())
        }
    }

    @Test
    fun reportFallbacksMalformedAndUnsupportedTraversalUseFullListingWithSanitizedNote() {
        val scenarios: List<Pair<String, (FolderRule) -> SyncCollectionReportResult>> = listOf(
            "TOKEN_EXPIRED" to { _ -> fallback(SyncCollectionFallbackReason.TOKEN_EXPIRED, 403) },
            "LIMIT_EXCEEDED" to { _ -> fallback(SyncCollectionFallbackReason.LIMIT_EXCEEDED, 507) },
            "UNSUPPORTED_PROTOCOL" to { _ -> fallback(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL, 405) },
            "MALFORMED_XML" to {
                SyncCollectionReportResult.Multistatus(
                    SyncCollectionResponse(error = SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "bad")),
                )
            },
            "UNSUPPORTED_TRAVERSAL" to { rule ->
                reportResult(rule, listOf(child403ResponseXml(rule, "sub")), token2)
            },
            "PROPS_UNAVAILABLE" to {
                // propsUnavailable changed entry (404-only propstat) fails closed in S2.
                SyncCollectionReportResult.Multistatus(
                    SyncCollectionResponse(
                        syncToken = token2,
                        syncTokenPresent = true,
                        changed = listOf(
                            com.webdavsync.sync.SyncCollectionEntry(
                                href = "/sync/a.txt",
                                relativePath = "a.txt",
                                size = -1L,
                                propsUnavailable = true,
                            ),
                        ),
                    ),
                )
            },
        )
        for ((expectedReason, makeResult) in scenarios) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)), token = token1, nowMs = f.now - 1_000L,
            )
            f.remote.onReportSyncCollection = { makeResult(rule) }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertTrue("fallback should run full listing for $expectedReason", f.remote.listCalls.contains("sync"))
            val callOrder = f.remote.requestOrder
            assertTrue(callOrder.first() == "report:sync")
            assertTrue("token fetched before full list: $callOrder", callOrder.contains("token:sync"))
            assertTrue(callOrder.indexOf("token:sync") < callOrder.indexOf("list:sync"))
            // Clean fallback reseeds an authoritative token-first baseline at the
            // normal atomic commit point; the next run resumes incrementally.
            val state = storedState(f)!!
            assertEquals(token3, state.syncToken)
            assertTrue(state.entries.isEmpty())
            assertEquals(0, state.incrementalReportsSinceFull)
            assertEquals(f.now, state.lastFullReconcileAtMs)
            assertEquals(f.now, state.tokenUpdatedAtMs)
            val message = f.store.state.logs.single().message
            assertTrue("expected sanitized fallback note for $expectedReason in: $message", message.contains("sync-collection"))
            assertTrue("expected scenario-specific reason $expectedReason in: $message", message.contains(expectedReason))
            assertFalse(message.contains(token1))
            assertFalse(message.contains(token2))
            assertFalse(message.contains(token3))
            assertFalse(message.contains("https://sync.example"))

            // Next run incremental REPORT from the reseeded token; no full PROPFIND/token.
            f.remote.listCalls.clear()
            f.remote.reportCalls.clear()
            f.remote.syncTokenCalls.clear()
            f.remote.requestOrder.clear()
            f.remote.onFetchSyncToken = { error("next incremental run must not fetch a token") }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            val next = sync(f.engine)
            assertEquals(0, next.errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertEquals(token3, f.remote.reportCalls.single().syncToken)
            assertTrue(rootListCalls(f).isEmpty())
            assertTrue(f.remote.syncTokenCalls.isEmpty())
            assertEquals(token2, storedState(f)!!.syncToken)
        }
    }

    @Test
    fun projectionFailureFallsBackAndReseedsBaseline() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
            useSyncCollection = true,
        )
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        // Snapshot contains a folder token that cannot be decrypted with this
        // passphrase -> projection anomaly must fall back to full PROPFIND.
        seedState(
            f, rule, profile, listOf(dirEntry("wdsd1-bogus")), token = token1, nowMs = f.now - 1_000L,
        )
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }

        val summary = sync(f.engine)
        assertEquals(0, summary.errors)
        assertEquals(1, f.remote.reportCalls.size)
        assertTrue(f.remote.listCalls.contains("vault"))
        assertTrue(f.remote.requestOrder.indexOf("token:vault") < f.remote.requestOrder.indexOf("list:vault"))
        // Clean fallback reseeds from the authoritative full listing/token.
        val state = storedState(f)!!
        assertEquals(token3, state.syncToken)
        assertTrue(state.entries.isEmpty())
        assertEquals(0, state.incrementalReportsSinceFull)
        val message = f.store.state.logs.single().message
        assertTrue(message.contains("PROJECTION_FAILED"))
        assertFalse(message.contains(token1))

        // Next run resumes incrementally with the reseeded baseline.
        f.remote.listCalls.clear()
        f.remote.reportCalls.clear()
        f.remote.syncTokenCalls.clear()
        f.remote.requestOrder.clear()
        f.remote.onFetchSyncToken = { error("next incremental run must not fetch a token") }
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
        assertEquals(0, sync(f.engine).errors)
        assertEquals(1, f.remote.reportCalls.size)
        assertEquals(token3, f.remote.reportCalls.single().syncToken)
        assertTrue(rootListCalls(f, "vault").isEmpty())
        assertTrue(f.remote.syncTokenCalls.isEmpty())
    }

    // ---- projection parity ---------------------------------------------------

    private fun relativeFileMap(f: EngineFixture, root: FakeLocalFs.Node): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        fun walk(node: FakeLocalFs.Node, prefix: String) {
            for (rawChild in f.fs.children(node)) {
                val child = rawChild as? FakeLocalFs.Node ?: continue
                val name = child.name ?: continue
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    walk(child, path)
                } else if (child.isFile && !name.startsWith(".wds-part-")) {
                    out[path] = child.content
                }
            }
        }
        walk(root, "")
        return out
    }

    private fun assertListingParity(
        ruleFactory: (EngineFixture) -> FolderRule,
        remoteSetup: (EngineFixture, FolderRule) -> Unit,
        includeHidden: Boolean = false,
    ) {
        // Full PROPFIND reference run (opt-in off).
        val full = EngineFixture()
        val fullRoot = full.tree()
        val fullRule = ruleFactory(full).copy(useSyncCollection = false, includeHidden = includeHidden)
        full.setState(listOf(fullRule), profile = capsProfile(full, false))
        remoteSetup(full, fullRule)
        val fullSummary = sync(full.engine)
        assertEquals(
            "full reference run errors; logs=${full.store.state.logs.map { it.message }}",
            0,
            fullSummary.errors,
        )

        // Incremental REPORT-projected run over the same remote snapshot.
        val inc = EngineFixture()
        val incRoot = inc.tree()
        val incRule = ruleFactory(inc).copy(useSyncCollection = true, includeHidden = includeHidden)
        val incProfile = capsProfile(inc, true)
        inc.setState(listOf(incRule), profile = incProfile)
        remoteSetup(inc, incRule)
        val entries = rawEntriesForRemote(inc, incRule)
        seedState(inc, incRule, incProfile, entries, token = token1, nowMs = inc.now - 1_000L)
        inc.remote.onReportSyncCollection = { reportResult(incRule, emptyList(), token2) }
        val incSummary = sync(inc.engine)
        assertEquals(
            "incremental run errors; logs=${inc.store.state.logs.map { it.message }}",
            0,
            incSummary.errors,
        )
        assertTrue("incremental must not full-list", rootListCalls(inc, incRule.remotePath).isEmpty())
        assertEquals(token2, storedState(inc)!!.syncToken)

        assertEquals("downloaded count parity", fullSummary.downloaded, incSummary.downloaded)
        val fullFiles = relativeFileMap(full, fullRoot)
        val incFiles = relativeFileMap(inc, incRoot)
        assertEquals(fullFiles.keys, incFiles.keys)
        for (key in fullFiles.keys) {
            assertArrayEquals("content parity for $key", fullFiles[key], incFiles[key])
        }
        val fullRecords = full.store.state.syncedFiles.associateBy { it.relativePath }
        val incRecords = inc.store.state.syncedFiles.associateBy { it.relativePath }
        assertEquals(fullRecords.keys, incRecords.keys)
        for (key in fullRecords.keys) {
            val a = fullRecords.getValue(key)
            val b = incRecords.getValue(key)
            assertEquals(a.localSize, b.localSize)
            assertEquals(a.remoteSize, b.remoteSize)
            assertEquals(a.remoteEtag, b.remoteEtag)
            assertEquals(a.localHash, b.localHash)
            assertEquals(a.direction, b.direction)
        }
        // Projection notes parity (ignored plaintext / malformed checksum /
        // weak ETag warnings are identical).
        val fullNotes = full.store.state.logs.single().message.substringAfter("errors ")
        val incNotes = inc.store.state.logs.single().message.substringAfter("errors ")
        assertEquals(fullNotes, incNotes)
    }

    @Test
    fun projectionParityPlainHiddenUnicodeReservedDirectoriesAndChecksums() {
        assertListingParity(
            ruleFactory = { f ->
                f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            },
            remoteSetup = { f, _ ->
                f.remote.addFile("sync/plain.txt", "plain".toByteArray(), modifiedMs = 111L)
                f.remote.etags["sync/plain.txt"] = "\"p1\""
                f.remote.addFile("sync/sub/inner.txt", "inner".toByteArray(), modifiedMs = 222L)
                f.remote.addFile("sync/space dir/ü file.txt", "unicode".toByteArray(), modifiedMs = 333L)
                f.remote.addFile("sync/.hidden.txt", "hidden".toByteArray(), modifiedMs = 444L)
                f.remote.addFile("sync/.hdir/secret.txt", "secret".toByteArray(), modifiedMs = 555L)
                f.remote.addFile("sync/.wds-trash/junk.txt", "trash".toByteArray(), modifiedMs = 666L)
                f.remote.addFile("sync/checksum.txt", "checksum".toByteArray(), modifiedMs = 777L)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest("checksum".toByteArray())
                    .joinToString("") { "%02x".format(it) }
                f.remote.checksums["sync/checksum.txt"] =
                    com.webdavsync.sync.ServerChecksum(
                        com.webdavsync.sync.ChecksumAlgorithm.SHA256,
                        digest,
                    )
                f.remote.addFile("sync/badsum.txt", "badsum".toByteArray(), modifiedMs = 888L)
                f.remote.malformedChecksumPaths += "sync/badsum.txt"
            },
        )
    }

    @Test
    fun projectionParityIncludeHiddenAndExtensionFiltered() {
        assertListingParity(
            ruleFactory = { f ->
                f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", include = listOf("txt"))
            },
            remoteSetup = { f, _ ->
                f.remote.addFile("sync/visible.txt", "v".toByteArray(), modifiedMs = 100L)
                f.remote.addFile("sync/.hidden.txt", "h".toByteArray(), modifiedMs = 200L)
                f.remote.addFile("sync/.hdir/deep.txt", "d".toByteArray(), modifiedMs = 300L)
                f.remote.addFile("sync/skip.bin", "b".toByteArray(), modifiedMs = 400L)
            },
            includeHidden = true,
        )
    }

    @Test
    fun projectionParityEncryptedNamesFoldersAndIgnoredPlaintext() {
        assertListingParity(
            ruleFactory = { f ->
                f.rule(
                    mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
                    encryption = true, encryptFilenames = true, encryptFolderNames = true,
                    passphrase = pass,
                )
            },
            remoteSetup = { f, _ ->
                fun encrypt(plain: ByteArray): ByteArray {
                    val out = ByteArrayOutputStream()
                    FileCrypto.encrypt(ByteArrayInputStream(plain), out, pass)
                    return out.toByteArray()
                }
                val fileKey = testFileKey(pass)
                val folderToken = EncryptedNames.encryptFolderName("docs", testFolderKey(pass))
                val nameA = EncryptedNames.encryptFileName("a.txt", fileKey) + ".enc"
                val nameB = EncryptedNames.encryptFileName("b space.txt", fileKey) + ".enc"
                f.remote.addFile("vault/$nameA", encrypt("aaa".toByteArray()), modifiedMs = 500L)
                f.remote.addFile("vault/$folderToken/$nameB", encrypt("bbbb".toByteArray()), modifiedMs = 600L)
                // Plaintext file ignored with a note on both paths.
                f.remote.addFile("vault/plain.txt", "plain".toByteArray(), modifiedMs = 700L)
                // Reserved/hidden still filtered in encrypted rules too.
                f.remote.addFile("vault/.wds-trash/junk.txt", "junk".toByteArray(), modifiedMs = 800L)
            },
        )
    }

    // ---- capability gate / policy --------------------------------------------

    @Test
    fun capabilityFalseSkipsReportAndTokenFetchWhileUnknownAndTrueAttemptReport() {
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f, false)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            f.remote.onReportSyncCollection = { fallback(SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertTrue(f.remote.reportCalls.isEmpty())
            assertTrue(f.remote.syncTokenCalls.isEmpty())
            assertTrue(f.remote.listCalls.contains("sync"))
            assertEquals(token1, storedState(f)!!.syncToken)
            assertTrue(f.store.state.logs.single().message.contains("not advertised"))
        }
        for (supported in listOf(null, true)) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f, supported)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            assertEquals(0, sync(f.engine).errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertTrue(rootListCalls(f).isEmpty())
            assertEquals(token2, storedState(f)!!.syncToken)
        }
    }

    @Test
    fun stalenessClockRollbackAndLevelMismatchTriggerTokenFirstFullReconcile() {
        data class Scenario(
            val name: String,
            val expectedReason: String,
            val advanceNow: Long = 0L,
            val override: ((SyncListingState) -> SyncListingState)? = null,
            val seedLevel: SyncLevel? = null,
            val expectCommit: Boolean = true,
        )
        val scenarios = listOf(
            Scenario(
                "24h", "FULL_RECONCILE_DUE", advanceNow = SyncListingPolicy.FULL_RECONCILE_INTERVAL_MS,
            ),
            Scenario(
                "50reports", "MAX_INCREMENTAL_REPORTS_REACHED",
                override = { it.copy(incrementalReportsSinceFull = SyncListingPolicy.MAX_INCREMENTAL_REPORTS_SINCE_FULL) },
            ),
            Scenario(
                "7d-token", "TOKEN_AGE_EXCEEDED",
                override = {
                    it.copy(
                        lastFullReconcileAtMs = it.lastFullReconcileAtMs,
                        tokenUpdatedAtMs = it.tokenUpdatedAtMs - SyncListingPolicy.MAX_TOKEN_AGE_MS,
                    )
                },
            ),
            Scenario(
                "clock-rollback", "CLOCK_ROLLBACK",
                override = { it.copy(lastFullReconcileAtMs = it.lastFullReconcileAtMs + 60_000L) },
                expectCommit = false,
            ),
            Scenario("level-mismatch", "SYNC_LEVEL_MISMATCH", seedLevel = SyncLevel.ONE),
        )
        for (scenario in scenarios) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", recursive = true, useSyncCollection = true,
            )
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            val stateNow = f.now
            val seeded = if (scenario.seedLevel != null) {
                // For level mismatch the baseline seed must use level 1.
                val (state, enc) = encodedState(
                    rule, profile, listOf(fileEntry("a.txt")), token1, stateNow, scenario.seedLevel,
                )
                f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to enc))
                state
            } else {
                seedState(
                    f, rule, profile, listOf(fileEntry("a.txt")), token = token1, nowMs = stateNow,
                    stateOverride = scenario.override,
                )
            }
            f.now = stateNow + 1_000L + scenario.advanceNow
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token3) }

            val summary = sync(f.engine)
            assertEquals("scenario ${scenario.name}", 0, summary.errors)
            assertTrue("no REPORT for ${scenario.name}", f.remote.reportCalls.isEmpty())
            assertEquals("token fetched for ${scenario.name}", listOf("sync"), f.remote.syncTokenCalls)
            assertTrue("full listing for ${scenario.name}", f.remote.listCalls.contains("sync"))
            assertEquals(
                "token first for ${scenario.name}",
                listOf("token:sync", "list:sync"),
                nonTrashRequestOrder(f),
            )
            val state = storedState(f)!!
            val message = f.store.state.logs.single().message
            assertTrue("expected ${scenario.expectedReason} note in: $message", message.contains(scenario.expectedReason))
            if (scenario.expectCommit) {
                assertEquals(token2, state.syncToken)
                assertEquals(0, state.incrementalReportsSinceFull)
                assertEquals(f.now, state.lastFullReconcileAtMs)
                assertEquals(f.now, state.tokenUpdatedAtMs)
                assertEquals(SyncLevel.INFINITE.value, state.syncLevel)
                assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
            } else {
                // Clock rollback fails closed in finishFullReconcile: old
                // state/token/timestamps are retained instead of resetting to
                // the earlier clock, and no new baseline is persisted.
                assertEquals(token1, state.syncToken)
                assertEquals(seeded.lastFullReconcileAtMs, state.lastFullReconcileAtMs)
                assertEquals(seeded.tokenUpdatedAtMs, state.tokenUpdatedAtMs)
                assertEquals(seeded.incrementalReportsSinceFull, state.incrementalReportsSinceFull)
                assertEquals(seeded.entries, state.entries)
                assertTrue(message.contains("baseline state not saved (CLOCK_ROLLBACK)"))
            }
        }
    }

    @Test
    fun nonRecursiveSyncLevelOneBaselineAndIncrementalCall() {
        // Initial non-recursive baseline records sync-level 1.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", recursive = false, useSyncCollection = true,
            )
            f.setState(listOf(rule), profile = capsProfile(f))
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }
            assertEquals(0, sync(f.engine).errors)
            assertEquals(listOf("token:sync", "list:sync"), nonTrashRequestOrder(f))
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(SyncLevel.ONE.value, state.syncLevel)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        }
        // Incremental REPORT for a non-recursive rule requests sync-level: 1.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", recursive = false, useSyncCollection = true,
            )
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, listOf(fileEntry("a.txt")), token = token1, nowMs = f.now - 1_000L)
            f.now += 1_000L
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertEquals(SyncLevel.ONE, f.remote.reportCalls.single().syncLevel)
            assertTrue(rootListCalls(f).isEmpty())
            val state = storedState(f)!!
            assertEquals(token2, state.syncToken)
            assertEquals(SyncLevel.ONE.value, state.syncLevel)
            assertEquals(1, state.incrementalReportsSinceFull)
        }
    }

    @Test
    fun reservedRemoteNamesSnapshotParityDeltaAndRemovalDoNotConflictOrChurn() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.remote.addFile("sync/.wds-part-abc", "temp".toByteArray())
        f.remote.addFile("sync/.wds-trash/junk.txt", "junk".toByteArray())
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }

        // Initial token-first baseline captures raw reserved root entries too
        // (protocol parity) while projection excludes them from planning.
        val first = sync(f.engine)
        assertEquals(0, first.errors)
        val initialState = storedState(f)!!
        assertEquals(token1, initialState.syncToken)
        assertEquals(
            setOf("a.txt", ".wds-part-abc", ".wds-trash"),
            initialState.entries.map { it.relativePath }.toSet(),
        )
        assertTrue(relativeFileMap(f, root).isEmpty())

        // Reserved-path REPORT delta merges cleanly into the snapshot (parent
        // reserved collection exists) without HIERARCHY_CONFLICT or fallback,
        // and projection stays unchanged.
        f.now += 1_000L
        f.remote.onReportSyncCollection = {
            reportResult(
                rule,
                listOf(
                    changedResponseXml(rule, ".wds-part-abc", size = 4L, etag = "\"new-temp\""),
                    changedResponseXml(rule, ".wds-trash/junk.txt", size = 4L, etag = "\"junk\""),
                ),
                token2,
            )
        }
        val second = sync(f.engine)
        assertEquals(0, second.errors)
        assertEquals(1, f.remote.reportCalls.size)
        assertEquals(1, rootListCalls(f).size)
        val afterDelta = storedState(f)!!
        assertEquals(token2, afterDelta.syncToken)
        assertEquals(
            setOf("a.txt", ".wds-part-abc", ".wds-trash", ".wds-trash/junk.txt"),
            afterDelta.entries.map { it.relativePath }.toSet(),
        )
        assertEquals(4L, afterDelta.entries.single { it.relativePath == ".wds-part-abc" }.size)
        assertEquals(
            setOf("a.txt", ".wds-part-abc", ".wds-trash", ".wds-trash/junk.txt").size,
            afterDelta.entries.size,
        )
        val deltaMessage = f.store.state.logs.last().message
        assertFalse(deltaMessage.contains("HIERARCHY_CONFLICT"))
        assertFalse(deltaMessage.contains("used full listing"))
        assertTrue(relativeFileMap(f, root).isEmpty())

        // Reserved-path removals confirm via full listing (no synthesized
        // delete), drop absent reserved descendants, and advance the token
        // without conflicts/churn; projection remains unchanged.
        var remoteDeletes = 0
        f.remote.beforeDeleteRemote = { remoteDeletes++ }
        f.remote.files.remove("sync/.wds-part-abc")
        f.remote.listCalls.clear()
        f.remote.reportCalls.clear()
        f.remote.syncTokenCalls.clear()
        f.remote.requestOrder.clear()
        f.now += 1_000L
        f.remote.onReportSyncCollection = {
            reportResult(
                rule,
                listOf(
                    removedResponseXml(rule, ".wds-part-abc"),
                    removedResponseXml(rule, ".wds-trash/junk.txt"),
                ),
                token3,
            )
        }
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
        val third = sync(f.engine)
        assertEquals(0, third.errors)
        assertEquals(0, remoteDeletes)
        assertEquals(
            listOf("report:sync", "token:sync", "list:sync"),
            nonTrashRequestOrder(f),
        )
        assertTrue(f.remote.files.containsKey("sync/.wds-trash/junk.txt"))
        val afterRemoval = storedState(f)!!
        assertEquals(token3, afterRemoval.syncToken)
        assertEquals(
            setOf("a.txt", ".wds-trash"),
            afterRemoval.entries.map { it.relativePath }.toSet(),
        )
        val removalMessage = f.store.state.logs.last().message
        assertFalse(removalMessage.contains("HIERARCHY_CONFLICT"))
        assertTrue(relativeFileMap(f, root).isEmpty())
    }

    @Test
    fun baselineRawSnapshotCapturesHiddenReservedEncryptedAndChecksumEntries() {
        // Plain rule: raw baseline captures hidden/reserved/checksum entries
        // before local projection; listing/planning still excludes hidden and
        // reserved names.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            f.remote.addFile("sync/visible.txt", "visible".toByteArray(), modifiedMs = 100L)
            f.remote.etags["sync/visible.txt"] = "\"v1\""
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("visible".toByteArray())
                .joinToString("") { "%02x".format(it) }
            val checksum = com.webdavsync.sync.ServerChecksum(
                com.webdavsync.sync.ChecksumAlgorithm.SHA256,
                digest,
            )
            f.remote.checksums["sync/visible.txt"] = checksum
            f.remote.addFile("sync/.hidden.txt", "hidden".toByteArray(), modifiedMs = 200L)
            f.remote.addFile("sync/.hiddenDir/secret.txt", "secret".toByteArray(), modifiedMs = 300L)
            f.remote.addFile("sync/.wds-part-temp", "temp".toByteArray(), modifiedMs = 400L)
            f.remote.addFile("sync/.wds-resume-side", "side".toByteArray(), modifiedMs = 500L)
            f.remote.addFile("sync/.wds-trash/junk.txt", "junk".toByteArray(), modifiedMs = 600L)
            f.remote.addFile("sync/badsum.txt", "badsum".toByteArray(), modifiedMs = 700L)
            f.remote.malformedChecksumPaths += "sync/badsum.txt"
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            val byPath = state.entries.associateBy { it.relativePath }
            assertEquals(
                setOf(
                    "visible.txt", ".hidden.txt", ".hiddenDir",
                    ".wds-part-temp", ".wds-resume-side", ".wds-trash", "badsum.txt",
                ),
                byPath.keys,
            )
            val visible = byPath.getValue("visible.txt")
            assertEquals("\"v1\"", visible.etag)
            assertEquals(visible.checksum?.toServerChecksum(), checksum)
            assertTrue(byPath.getValue("badsum.txt").checksumMalformed)
            val local = relativeFileMap(f, root)
            assertEquals(setOf("visible.txt", "badsum.txt"), local.keys)
            assertTrue(local.keys.none { it.startsWith(".") || it.startsWith(".wds-") })
        }
        // Encrypted rule: raw snapshot stores actual encrypted server names
        // (plus ignored plaintext/reserved entries) while projection decrypts
        // and downloads the logical files only.
        run {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
                encryption = true, encryptFilenames = true, encryptFolderNames = true,
                passphrase = pass, useSyncCollection = true,
            )
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            fun encrypt(plain: ByteArray): ByteArray {
                val out = ByteArrayOutputStream()
                FileCrypto.encrypt(ByteArrayInputStream(plain), out, pass)
                return out.toByteArray()
            }
            val fileKey = testFileKey(pass)
            val folderToken = EncryptedNames.encryptFolderName("docs", testFolderKey(pass))
            val nameA = EncryptedNames.encryptFileName("a.txt", fileKey) + ".enc"
            val nameB = EncryptedNames.encryptFileName("b.txt", fileKey) + ".enc"
            val encA = encrypt("aaa".toByteArray())
            val encB = encrypt("bbbb".toByteArray())
            f.remote.addFile("vault/$nameA", encA, modifiedMs = 500L)
            f.remote.addFile("vault/$folderToken/$nameB", encB, modifiedMs = 600L)
            f.remote.addFile("vault/plain.txt", "plain".toByteArray(), modifiedMs = 700L)
            f.remote.addFile("vault/.wds-trash/junk.txt", "junk".toByteArray(), modifiedMs = 800L)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(encA)
                .joinToString("") { "%02x".format(it) }
            f.remote.checksums["vault/$nameA"] = com.webdavsync.sync.ServerChecksum(
                com.webdavsync.sync.ChecksumAlgorithm.SHA256,
                digest,
            )
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(
                setOf(nameA, folderToken, "$folderToken/$nameB", "plain.txt", ".wds-trash"),
                state.entries.map { it.relativePath }.toSet(),
            )
            assertNotNull(state.entries.single { it.relativePath == nameA }.checksum)
            val local = relativeFileMap(f, root)
            assertEquals(setOf("a.txt", "docs/b.txt"), local.keys)
            assertArrayEquals("aaa".toByteArray(), local.getValue("a.txt"))
            assertArrayEquals("bbbb".toByteArray(), local.getValue("docs/b.txt"))
        }
    }

    @Test
    fun baselineSizeCapLogsSanitizedNoteWhileProjectionSafetyPathFallsBack() {
        // Baseline state that exceeds the encoded size cap is not persisted;
        // a static SNAPSHOT_TOO_LARGE note is logged without token leakage.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            f.setState(listOf(rule), profile = capsProfile(f))
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }
            val etag = "\"" + "e".repeat(1018) + "\""
            for (i in 0 until 1700) {
                val name = i.toString().padStart(5, '0') + "a".repeat(3950)
                val path = "sync/$name"
                f.remote.addFile(path, ByteArray(0), modifiedMs = 1_000L)
                f.remote.etags[path] = etag
            }
            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertNull(storedState(f))
            val message = f.store.state.logs.joinToString("\n") { it.message }
            assertTrue(
                "expected SNAPSHOT_TOO_LARGE note in: $message",
                message.contains("baseline state not saved (SNAPSHOT_TOO_LARGE)"),
            )
            assertFalse(message.contains(token1))
        }
        // Projection SafetyPathException (encrypted name decoding to a blank
        // logical segment) falls back to the authoritative full listing.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
                encryption = true, encryptFilenames = true, passphrase = pass,
                useSyncCollection = true,
            )
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            val unsafeEncryptedName =
                EncryptedNames.encryptFileName("   ", testFileKey(pass)) + ".enc"
            seedState(
                f, rule, profile, listOf(fileEntry(unsafeEncryptedName, size = 1L)),
                token = token1, nowMs = f.now - 1_000L,
            )
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertEquals(1, f.remote.reportCalls.size)
            assertTrue(f.remote.listCalls.contains("vault"))
            assertTrue(f.remote.requestOrder.indexOf("token:vault") < f.remote.requestOrder.indexOf("list:vault"))
            val state = storedState(f)!!
            assertEquals(token3, state.syncToken)
            assertTrue(state.entries.isEmpty())
            val message = f.store.state.logs.single().message
            assertTrue(message.contains("PROJECTION_REJECTED"))
            assertFalse(message.contains(token1))
            assertFalse(message.contains(unsafeEncryptedName))
        }
    }

    @Test
    fun tokenFetchHardFailuresAndUnavailableDuringFallbackAndConfirmationRetainOldState() {
        fun fixture(confirm: Boolean): Pair<EngineFixture, FolderRule> {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)),
                token = token1, nowMs = f.now - 1_000L,
            )
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.etags["sync/a.txt"] = "\"e-a.txt\""
            f.remote.onReportSyncCollection = {
                if (confirm) {
                    reportResult(rule, listOf(removedResponseXml(rule, "a.txt")), token2)
                } else {
                    fallback(SyncCollectionFallbackReason.TOKEN_EXPIRED, 403)
                }
            }
            return f to rule
        }

        // Transient token-only failures during fallback/confirmation must not
        // abort the authoritative full listing; old state/token remains and a
        // sanitized note is logged.
        for (confirm in listOf(false, true)) {
            for (tokenError in listOf(
                IOException("secret /path network down"),
                HttpStatusException(503, "secret /path HTTP 503"),
                HttpStatusException(429, "HTTP 429"),
            )) {
                val (f, _) = fixture(confirm)
                f.remote.onFetchSyncToken = { throw tokenError }
                val summary = sync(f.engine)
                assertEquals(0, summary.errors)
                assertTrue(f.remote.listCalls.contains("sync"))
                assertEquals(
                    listOf("report:sync", "token:sync", "list:sync"),
                    nonTrashRequestOrder(f),
                )
                val state = storedState(f)!!
                assertEquals(token1, state.syncToken)
                assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
                val message = f.store.state.logs.single().message
                assertTrue(message.contains("sync token fetch failed"))
                assertTrue(message.contains("previous listing state retained"))
                assertFalse(message.contains("secret"))
                assertFalse(message.contains(token1))
            }
        }

        // Unavailable token fetch with an existing state: full listing still
        // runs, old state/token retained, sanitized note.
        for ((reason, status) in listOf(
            SyncTokenUnavailableReason.UNSUPPORTED to null,
            SyncTokenUnavailableReason.NOT_FOUND to 404,
            SyncTokenUnavailableReason.MALFORMED to 207,
            SyncTokenUnavailableReason.INVALID_TOKEN to 207,
            SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED to 403,
        )) {
            for (confirm in listOf(false, true)) {
                val (f, _) = fixture(confirm)
                f.remote.onFetchSyncToken = {
                    if (status == null) {
                        SyncTokenFetchResult.Unavailable(reason)
                    } else {
                        SyncTokenFetchResult.Unavailable(reason, status)
                    }
                }
                val summary = sync(f.engine)
                assertEquals(0, summary.errors)
                assertTrue(f.remote.listCalls.contains("sync"))
                val state = storedState(f)!!
                assertEquals(token1, state.syncToken)
                assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
                val message = f.store.state.logs.single().message
                assertTrue(message.contains("sync-collection sync token unavailable"))
                assertTrue(message.contains("previous listing state retained"))
                assertFalse(message.contains(token1))
            }
        }

        // Auth failures from the token fetch propagate immediately (full
        // listing is not started) and leave old state/token untouched.
        for (code in listOf(401, 403)) {
            val (f, _) = fixture(false)
            f.remote.onFetchSyncToken = { throw HttpStatusException(code, "HTTP $code") }
            val summary = sync(f.engine)
            assertEquals(1, summary.errors)
            assertTrue(f.remote.listCalls.isEmpty())
            assertEquals(listOf("report:sync", "token:sync"), f.remote.requestOrder)
            assertEquals(token1, storedState(f)!!.syncToken)
            val logs = f.store.state.logs.joinToString("\n") { it.title + "\n" + it.message }
            assertTrue(logs.contains("HTTP $code"))
            assertFalse(logs.contains(token1))
        }

        // WebDavClient token-fetch 403 is graceful (Unavailable), and a real
        // auth 403 from the subsequent full listing surfaces as a rule error.
        run {
            val (f, _) = fixture(false)
            f.remote.onFetchSyncToken = {
                SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED, 403)
            }
            f.remote.listErrors["sync"] = HttpStatusException(403, "PROPFIND sync: forbidden (403)")
            val summary = sync(f.engine)
            assertEquals(1, summary.errors)
            assertEquals(
                listOf("report:sync", "token:sync", "list:sync"),
                nonTrashRequestOrder(f),
            )
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
            val logs = f.store.state.logs.joinToString("\n") { it.title + "\n" + it.message }
            assertTrue(logs.contains("403"))
        }

        // Initial opt-in baseline hard token-fetch failure still propagates
        // token-first: no full listing and no state persisted.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            f.setState(listOf(rule), profile = capsProfile(f))
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.onFetchSyncToken = { throw IOException("token endpoint down") }
            val summary = sync(f.engine)
            assertEquals(1, summary.errors)
            assertTrue(f.remote.listCalls.isEmpty())
            assertEquals(listOf("token:sync"), f.remote.requestOrder)
            assertNull(storedState(f))
        }
    }

    @Test
    fun cancellationDuringTokenFetchAndListingCancelsRunWithoutErrorOrStateChange() {
        fun seeded(ruleName: String): Triple<EngineFixture, FolderRule, ServerProfile> {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(
                f, rule, profile, listOf(fileEntry("a.txt", size = 5L)),
                token = token1, nowMs = f.now - 1_000L,
            )
            f.remote.onReportSyncCollection = {
                fallback(SyncCollectionFallbackReason.TOKEN_EXPIRED, 403)
            }
            return Triple(f, rule, profile)
        }

        // Hard cancellation while reading the token response propagates as
        // CancellationException (not a sync error/RuleRunFailure) and keeps
        // old state/token untouched.
        run {
            val (f, _, _) = seeded("token-cancel")
            f.remote.onFetchSyncToken = { throw CancellationException("Canceled") }
            val thrown = assertThrows(CancellationException::class.java) {
                runBlocking { f.engine.runAll() }
            }
            assertNotNull(thrown)
            assertEquals(listOf("report:sync", "token:sync"), f.remote.requestOrder)
            assertTrue(f.remote.listCalls.isEmpty())
            assertTrue(f.store.state.logs.none { it.title.startsWith("Sync failed") })
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        }

        // Hard cancellation during the full listing phase also cancels the run
        // cleanly and retains the old state/token.
        run {
            val (f, _, _) = seeded("list-cancel")
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            f.remote.onList = { throw CancellationException("Canceled") }
            val thrown = assertThrows(CancellationException::class.java) {
                runBlocking { f.engine.runAll() }
            }
            assertNotNull(thrown)
            assertEquals(
                listOf("report:sync", "token:sync", "list:sync"),
                nonTrashRequestOrder(f),
            )
            assertTrue(f.store.state.logs.none { it.title.startsWith("Sync failed") })
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        }

        // Cooperative cancel requested during token fetch/listing stops at the
        // post-listing boundary with no commit and no records.
        for (phase in listOf("token", "list")) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            f.setState(listOf(rule), profile = capsProfile(f))
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            val control = TransferControl()
            if (phase == "token") {
                f.remote.onFetchSyncToken = {
                    control.requestCancel()
                    SyncTokenFetchResult.Available(token1)
                }
            } else {
                f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token1) }
                f.remote.onList = { control.requestCancel() }
            }
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(
                    f.deps, TransferProgressTracker(clock = { f.now }), control,
                ).runAll()
            }
            assertTrue("phase $phase cancelled", summary.cancelled)
            assertEquals(0, summary.errors)
            assertNull(storedState(f))
            assertTrue(f.store.state.syncedFiles.isEmpty())
            assertEquals(listOf("token:sync", "list:sync"), nonTrashRequestOrder(f))
        }
    }

    // ---- hard errors / missing root / corrupt state --------------------------

    @Test
    fun hardHttpErrorsPropagateWithoutFallbackOrTokenAdvance() {
        for (status in listOf(401, 403, 429, 500)) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, listOf(fileEntry("a.txt")), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = { throw HttpStatusException(status, "HTTP $status") }

            val summary = sync(f.engine)
            assertEquals("status $status must be a rule error", 1, summary.errors)
            assertEquals(listOf("report:sync"), f.remote.requestOrder)
            assertTrue(f.remote.listCalls.isEmpty())
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        }
        // Network IO failure is also a normal rule error, never a silent fallback.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, listOf(fileEntry("a.txt")), token = token1, nowMs = f.now - 1_000L)
            f.remote.onReportSyncCollection = { throw IOException("network down") }
            val summary = sync(f.engine)
            assertEquals(1, summary.errors)
            assertEquals(listOf("report:sync"), f.remote.requestOrder)
            assertTrue(rootListCalls(f).isEmpty())
            assertEquals(token1, storedState(f)!!.syncToken)
        }
    }

    @Test
    fun report404FallsBackToExistingMissingRootCreationFlow() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedState(f, rule, profile, listOf(fileEntry("a.txt")), token = token1, nowMs = f.now - 1_000L)
        f.remote.onReportSyncCollection = { throw HttpStatusException(404, "HTTP 404") }
        f.remote.listErrors["sync"] = HttpStatusException(404, "not found")
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.NOT_FOUND, 404) }

        val summary = sync(f.engine)
        assertEquals(0, summary.errors)
        assertEquals(
            listOf("report:sync", "token:sync", "list:sync"),
            nonTrashRequestOrder(f),
        )
        assertTrue(f.remote.ensuredCalls.contains("sync"))
        // Fallback retains old state/token.
        assertEquals(token1, storedState(f)!!.syncToken)
        val message = f.store.state.logs.single().message
        assertTrue(message.contains("did not exist yet"))
        assertFalse(message.contains(token1))
    }

    @Test
    fun corruptStateIsDroppedAndFreshTokenFirstBaselineReplacesIt() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to "{corrupt-json"))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }

        val summary = sync(f.engine)
        assertEquals(0, summary.errors)
        assertTrue(f.remote.reportCalls.isEmpty())
        assertEquals(listOf("token:sync", "list:sync"), nonTrashRequestOrder(f))
        val state = storedState(f)!!
        assertEquals(token2, state.syncToken)
        assertEquals(setOf("a.txt"), state.entries.map { it.relativePath }.toSet())
        assertFalse(f.store.state.logs.single().message.contains(token2))

        // Identity mismatch (rule remote root changed) also starts a fresh
        // token-first baseline and replaces the stale bound state atomically.
        val changedRule = rule.copy(remotePath = "moved")
        val profile2 = capsProfile(f)
        f.setState(listOf(changedRule), profile = profile2)
        // Restore old state bound to the previous remote root under the same key.
        val oldRule = rule
        val staleIdentity = requireNotNull(SyncListingBinding.identityFor(oldRule, profile2))
        val staleEnc = requireNotNull(
            SyncListingCodec.encode(
                requireNotNull(
                    baselineFromFullListing(
                        identity = staleIdentity,
                        fullListing = listOf(fileEntry("old.txt")),
                        syncToken = token1,
                        nowMs = f.now - 1_000L,
                    ).state,
                ),
            ),
        )
        f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to staleEnc))
        assertNull(storedState(f))
        f.remote.addFile("moved/new.txt", "new".toByteArray())
        f.remote.requestOrder.clear()
        f.remote.listCalls.clear()
        f.remote.syncTokenCalls.clear()
        f.remote.reportCalls.clear()
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token3) }
        assertEquals(0, sync(f.engine).errors)
        assertTrue(f.remote.reportCalls.isEmpty())
        assertEquals(listOf("token:moved", "list:moved"), nonTrashRequestOrder(f))
        val fresh = storedState(f)!!
        assertEquals(token3, fresh.syncToken)
        assertEquals(SyncListingBinding.identityFor(changedRule, profile2), fresh.identity)
        assertEquals(setOf("new.txt"), fresh.entries.map { it.relativePath }.toSet())
    }

    // ---- atomic commit / safety / pause / cancel / errors / concurrent edits --

    @Test
    fun safetyBlockedRunLeavesOldStateTokenAndRecordsUntouched() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
            useSyncCollection = true,
        )
        val profile = capsProfile(f)
        val files = (1..5).map { fileEntry("f$it.txt", size = 4L) }
        f.setState(listOf(rule), profile = profile)
        seedState(f, rule, profile, files, token = token1, nowMs = f.now - 1_000L)
        val nodes = (1..5).map { i ->
            f.fs.addFile(root, "f$i.txt", "data".toByteArray(), modified = 500L)
        }
        val synced = nodes.mapIndexed { index, node ->
            f.record(rule, node, relativePath = "f${index + 1}.txt", remoteSize = 4L, localSize = 4L)
        }
        // Local copies are gone; unchanged records mean propagation plans remote deletes.
        nodes.forEach { it.existsFlag = false }
        f.store.state = f.store.state.copy(syncedFiles = synced)
        for (i in 1..5) f.remote.addFile("sync/f$i.txt", "data".toByteArray())
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }

        val summary = sync(f.engine)
        assertTrue(
            "expected safety block; summary=$summary log=${f.store.state.logs.map { it.message }}",
            summary.safetyBlocked,
        )
        assertEquals(1, f.remote.reportCalls.size)
        assertTrue(f.remote.listCalls.isEmpty())
        val state = storedState(f)!!
        assertEquals(token1, state.syncToken)
        assertEquals(0, state.incrementalReportsSinceFull)
        assertEquals(synced, f.store.state.syncedFiles)
        for (i in 1..5) assertTrue(f.remote.files.containsKey("sync/f$i.txt"))

        // Fallback/confirmation full listing also stays uncommitted when the
        // safety brake blocks the run: old state/token and records untouched.
        run {
            val fb = EngineFixture()
            val fbRoot = fb.tree()
            val fbRule = fb.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
                useSyncCollection = true,
            )
            fb.setState(listOf(fbRule), profile = capsProfile(fb))
            val fbFiles = (1..5).map { fileEntry("f$it.txt", size = 4L) }
            seedState(fb, fbRule, capsProfile(fb), fbFiles, token = token1, nowMs = fb.now - 1_000L)
            val fbNodes = (1..5).map { i ->
                fb.fs.addFile(fbRoot, "f$i.txt", "data".toByteArray(), modified = 500L)
            }
            val fbSynced = fbNodes.mapIndexed { index, node ->
                fb.record(fbRule, node, relativePath = "f${index + 1}.txt", remoteSize = 4L, localSize = 4L)
            }
            fbNodes.forEach { it.existsFlag = false }
            fb.store.state = fb.store.state.copy(syncedFiles = fbSynced)
            for (i in 1..5) fb.remote.addFile("sync/f$i.txt", "data".toByteArray())
            fb.remote.onReportSyncCollection = {
                fallback(SyncCollectionFallbackReason.TOKEN_EXPIRED, 403)
            }
            fb.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }

            val blocked = sync(fb.engine)
            assertTrue("expected fallback safety block", blocked.safetyBlocked)
            assertEquals(
                listOf("report:sync", "token:sync", "list:sync"),
                nonTrashRequestOrder(fb),
            )
            val kept = storedState(fb)!!
            assertEquals(token1, kept.syncToken)
            assertEquals(0, kept.incrementalReportsSinceFull)
            assertEquals(fbSynced, fb.store.state.syncedFiles)
            for (i in 1..5) assertTrue(fb.remote.files.containsKey("sync/f$i.txt"))
        }
    }

    @Test
    fun pausedAndCancelledRunsPersistCompletedRecordsButKeepOldStateToken() {
        for (cancel in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
            f.fs.addFile(root, "b.txt", "bbb".toByteArray(), modified = 500L)
            val control = TransferControl()
            f.remote.beforePut = { path ->
                if (path.endsWith("/a.txt")) {
                    if (cancel) control.requestCancel() else control.requestPause()
                }
            }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }
            val summary = runBlocking {
                com.webdavsync.sync.SyncEngine(
                    f.deps, TransferProgressTracker(clock = { f.now }), control,
                ).runAll()
            }
            if (cancel) assertTrue(summary.cancelled) else assertTrue(summary.paused)
            assertEquals(1, summary.uploaded)
            assertEquals(1, f.remote.reportCalls.size)
            // Completed record merged, but listing token/state did NOT advance.
            assertTrue(f.store.state.syncedFiles.any { it.relativePath == "a.txt" })
            val state = storedState(f)!!
            assertEquals(token1, state.syncToken)
            assertTrue(state.entries.isEmpty())
        }
    }

    @Test
    fun errorRunLeavesOldStateTokenWhileRecordsStillMerge() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedState(
            f, rule, profile, listOf(fileEntry("a.txt", size = 5L)), token = token1, nowMs = f.now - 1_000L,
        )
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.remote.getErrors["sync/a.txt"] = IOException("download failed")
        f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }

        val summary = sync(f.engine)
        assertEquals(1, summary.errors)
        assertEquals(1, f.remote.reportCalls.size)
        val state = storedState(f)!!
        assertEquals(token1, state.syncToken)
        assertEquals(0, state.incrementalReportsSinceFull)
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }

    @Test
    fun concurrentRuleDeleteDisableToggleIdentityOrProfileChangeRejectsAtomicCommit() {
        val mutations: List<Pair<String, (EngineFixture, FolderRule, ServerProfile) -> Unit>> = listOf(
            "delete" to { f, _, _ ->
                f.store.state = f.store.state.copy(rules = emptyList())
            },
            "disable" to { f, rule, _ ->
                f.store.state = f.store.state.copy(rules = listOf(rule.copy(enabled = false)))
            },
            "toggle-off" to { f, rule, _ ->
                f.store.state = f.store.state.copy(rules = listOf(rule.copy(useSyncCollection = false)))
            },
            "identity-change" to { f, rule, _ ->
                f.store.state = f.store.state.copy(rules = listOf(rule.copy(remotePath = "moved")))
            },
            "profile-change" to { f, _, profile ->
                f.store.state = f.store.state.copy(
                    profiles = listOf(profile.copy(baseUrl = "https://other.example.com/dav")),
                )
            },
        )
        for ((name, mutate) in mutations) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            val oldState = seedState(f, rule, profile, emptyList(), token = token1, nowMs = f.now - 1_000L)
            val oldEncoded = requireNotNull(SyncListingCodec.encode(oldState))
            f.store.state = f.store.state.copy(syncListingStates = mapOf(rule.id to oldEncoded))
            f.fs.addFile(root, "a.txt", "aaa".toByteArray(), modified = 500L)
            f.remote.onReportSyncCollection = { call ->
                mutate(f, rule, profile)
                reportResult(rule, emptyList(), token2)
            }

            val summary = sync(f.engine)
            assertEquals("mutation $name", 0, summary.errors)
            // Atomic commit rejected: no records written and old raw state/token kept.
            assertTrue("records untouched for $name", f.store.state.syncedFiles.isEmpty())
            val raw = f.store.state.syncListingStates[rule.id]
            assertEquals("old encoded state kept for $name", oldEncoded, raw)
            assertEquals(token1, oldState.syncToken)
        }
    }

    @Test
    fun optInOffOrDisabledRuleMakesNoReportOrTokenRequestsAndKeepsState() {
        // Opt-in false even with advertised capability and existing state.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = false)
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            // Seed a state under the same identity (opt-in toggling preserves identity).
            val seeded = seedState(f, rule.copy(useSyncCollection = true), profile, listOf(fileEntry("a.txt")))
            val rawBefore = f.store.state.syncListingStates[rule.id]
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertTrue(f.remote.reportCalls.isEmpty())
            assertTrue(f.remote.syncTokenCalls.isEmpty())
            assertEquals(listOf("list:sync"), nonTrashRequestOrder(f))
            assertEquals(rawBefore, f.store.state.syncListingStates[rule.id])
            assertEquals(token1, seeded.syncToken)
        }
        // Disabled opt-in rule is not run and makes zero requests.
        run {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", enabled = false, useSyncCollection = true,
            )
            val profile = capsProfile(f)
            f.setState(listOf(rule), profile = profile)
            val seeded = seedState(f, rule, profile, listOf(fileEntry("a.txt")))
            val rawBefore = f.store.state.syncListingStates[rule.id]
            f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
            f.remote.onReportSyncCollection = { reportResult(rule, emptyList(), token2) }

            val summary = sync(f.engine)
            assertEquals(0, summary.errors)
            assertTrue(f.remote.requestOrder.isEmpty())
            assertEquals(rawBefore, f.store.state.syncListingStates[rule.id])
            assertEquals(token1, seeded.syncToken)
        }
    }

    @Test
    fun legacyArchiveAndListingStateNeverExposeTokenInLogsOrConfigArchive() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", useSyncCollection = true)
        val profile = capsProfile(f)
        f.setState(listOf(rule), profile = profile)
        seedState(f, rule, profile, listOf(fileEntry("secret/path.txt")), token = token1, nowMs = f.now - 1_000L)
        f.remote.onReportSyncCollection = { reportCall ->
            reportFallback(SyncCollectionFallbackReason.TOKEN_EXPIRED, 403)
        }
        f.remote.onFetchSyncToken = { SyncTokenFetchResult.Available(token2) }
        assertEquals(0, sync(f.engine).errors)
        val appState = f.store.state
        val logsText = appState.logs.joinToString("\n") { it.title + "\n" + it.message }
        assertFalse(logsText.contains(token1))
        assertFalse(logsText.contains(token2))
        assertFalse(logsText.contains("secret/path.txt"))
        val archive = ConfigArchive.export(appState.toConfigState(), pass)
        assertFalse(archive.contains(token1))
        assertFalse(archive.contains(token2))
        assertFalse(archive.contains("syncListingStates"))
        val imported = ConfigArchive.importArchive(archive, pass)
        assertTrue(imported.state.rules.single().useSyncCollection)
    }

    private fun reportFallback(reason: SyncCollectionFallbackReason, status: Int) =
        SyncCollectionReportResult.Fallback(reason = reason, httpStatus = status)
}
