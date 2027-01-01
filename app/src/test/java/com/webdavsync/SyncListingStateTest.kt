package com.webdavsync

import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncCollectionEntry
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionError
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionHttpErrorKind
import com.webdavsync.sync.SyncCollectionRemoved
import com.webdavsync.sync.SyncCollectionResponse
import com.webdavsync.sync.SyncCollectionTraversalFailure
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncListingChecksum
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingDecodeResult
import com.webdavsync.sync.SyncListingEntry
import com.webdavsync.sync.SyncListingError
import com.webdavsync.sync.SyncListingErrorCode
import com.webdavsync.sync.SyncListingFallbackReason
import com.webdavsync.sync.SyncListingIdentity
import com.webdavsync.sync.SyncListingLimits
import com.webdavsync.sync.SyncListingMergeContext
import com.webdavsync.sync.SyncListingOutcome
import com.webdavsync.sync.SyncListingPager
import com.webdavsync.sync.SyncListingPagingStart
import com.webdavsync.sync.SyncListingPagingStep
import com.webdavsync.sync.SyncListingPolicy
import com.webdavsync.sync.SyncListingResult
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.applyIncremental
import com.webdavsync.sync.applyIncrementalPages
import com.webdavsync.sync.baselineFromFullListing
import com.webdavsync.sync.beginFullReconcile
import com.webdavsync.sync.beginIncrementalPaging
import com.webdavsync.sync.clearIfIdentityChanged
import com.webdavsync.sync.confirmRemovalsWithFullListing
import com.webdavsync.sync.finishFullReconcile
import com.webdavsync.sync.toRemoteListingView
import com.webdavsync.sync.validateSyncListingState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * Pure JVM tests for DAV-02 S2: device-local sync-listing snapshot model,
 * strict bounded codec, delta reconciliation merge, removal confirmation,
 * truncation paging, identity clearing and staleness/fallback policy.
 */
class SyncListingStateTest {

    private val origin = "https://dav.example.test:8443"
    private val token0 = "https://dav.example.test/sync/0"
    private val token1 = "https://dav.example.test/sync/1"
    private val token2 = "https://dav.example.test/sync/2"
    private val token3 = "https://dav.example.test/sync/3"
    private val t0 = 1_700_000_000_000L
    private val requestPath = "/dav/root"
    private val rootSelfHref = "$requestPath/root"

    private fun identity(
        ruleId: String = "rule-1",
        profileId: String = "profile-1",
        accountOrigin: String? = origin,
        localTree: String = "content://tree/abc",
        remoteRoot: String = "root",
        fields: List<String> = listOf("two-way", "true", "enc:false"),
        accountBinding: String? = null,
    ): SyncListingIdentity = SyncListingIdentity.create(
        ruleId, profileId, accountOrigin, localTree, remoteRoot, fields, accountBinding,
    )

    private fun dir(path: String): SyncListingEntry =
        SyncListingEntry(relativePath = path, isCollection = true, size = -1L)

    private fun file(
        path: String,
        size: Long = 5L,
        etag: String? = "\"etag-1\"",
        modified: Long? = t0 - 10_000L,
        raw: String? = "Mon, 01 Jan 2024 00:00:00 GMT",
        checksum: SyncListingChecksum? = null,
        malformed: Boolean = false,
    ): SyncListingEntry = SyncListingEntry(
        relativePath = path,
        isCollection = false,
        size = size,
        etag = etag,
        lastModifiedEpochMs = modified,
        lastModifiedRaw = raw,
        checksum = checksum,
        checksumMalformed = malformed,
    )

    private fun changed(
        path: String,
        size: Long = 5L,
        etag: String? = "\"etag-2\"",
        isCollection: Boolean = false,
        modified: Long? = t0 - 5_000L,
        raw: String? = "Tue, 02 Jan 2024 00:00:00 GMT",
        checksum: ServerChecksum? = null,
        malformed: Boolean = false,
        propsUnavailable: Boolean = false,
    ): SyncCollectionEntry = SyncCollectionEntry(
        href = "$requestPath/$path",
        relativePath = path,
        size = size,
        lastModifiedEpochMs = modified,
        lastModifiedRaw = raw,
        isCollection = isCollection,
        etag = etag,
        checksum = checksum,
        checksumMalformed = malformed,
        propsUnavailable = propsUnavailable,
    )

    private fun removed(path: String): SyncCollectionRemoved =
        SyncCollectionRemoved(href = "$requestPath/$path", relativePath = path)

    private fun response(
        token: String? = token1,
        tokenPresent: Boolean = token != null,
        changed: List<SyncCollectionEntry> = emptyList(),
        removed: List<SyncCollectionRemoved> = emptyList(),
        truncated: Boolean = false,
        error: SyncCollectionError? = null,
        traversal: List<SyncCollectionTraversalFailure> = emptyList(),
    ): SyncCollectionResponse = SyncCollectionResponse(
        syncToken = token,
        syncTokenPresent = tokenPresent,
        changed = changed,
        removed = removed,
        unsupportedTraversal = traversal,
        truncated = truncated,
        error = error,
    )

    private fun baseline(
        entries: List<SyncListingEntry> = listOf(dir("sub"), file("sub/a.txt")),
        token: String = token0,
        nowMs: Long = t0,
        syncLevel: SyncLevel = SyncLevel.INFINITE,
        id: SyncListingIdentity = identity(),
    ): SyncListingState {
        val result = baselineFromFullListing(
            identity = id,
            fullListing = entries,
            syncToken = token,
            nowMs = nowMs,
            syncLevel = syncLevel,
        )
        assertTrue("baseline failed: ${result.error}", result.commitAllowed)
        return requireNotNull(result.state)
    }

    private fun apply(
        state: SyncListingState,
        response: SyncCollectionResponse,
        nowMs: Long = t0 + 1_000L,
        originValue: String? = null,
        initialSync: Boolean = false,
        limits: SyncListingLimits = SyncListingLimits(),
        expectedIdentity: SyncListingIdentity? = null,
        syncLevel: SyncLevel? = null,
        expectedRequestToken: String? = null,
        path: String = requestPath,
    ): SyncListingResult = applyIncremental(
        state = state,
        response = response,
        requestPath = path,
        nowMs = nowMs,
        origin = originValue,
        initialSync = initialSync,
        limits = limits,
        expectedIdentity = expectedIdentity,
        syncLevel = syncLevel,
        expectedRequestToken = expectedRequestToken,
    )

    private val rawJson = Json {
        encodeDefaults = true
        explicitNulls = true
    }

    private fun rawStateJson(state: SyncListingState): String =
        rawJson.encodeToString(SyncListingState.serializer(), state)

    private fun assertFallback(result: SyncListingResult, code: SyncListingErrorCode) {
        assertFalse(result.ok)
        assertFalse(result.commitAllowed)
        assertTrue(result.requiresFullReconcile)
        assertNull(result.state)
        assertNotNull(result.error)
        assertEquals(code, result.error?.code)
    }

    // ---------------------------------------------------------------------
    // Codec
    // ---------------------------------------------------------------------

    @Test
    fun codecRoundTripIsDeterministicAndCanonical() {
        val checksum = SyncListingChecksum("sha-256", "a".repeat(64))
        val state = baseline(
            entries = listOf(
                file("sub/z.bin", size = -1L, checksum = checksum, malformed = true),
                dir("sub"),
                file("a.txt", size = 0L, etag = null, modified = null, raw = null),
            ),
        )
        assertEquals(listOf("a.txt", "sub", "sub/z.bin"), state.entries.map { it.relativePath })
        val encoded = SyncListingCodec.encode(state)
        assertNotNull(encoded)
        assertEquals(encoded, SyncListingCodec.encode(state))
        val decoded = SyncListingCodec.decode(encoded)
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)
        assertEquals(encoded, SyncListingCodec.encode(decoded.state))

        // Entries supplied out of order still encode canonically.
        val unsorted = baseline(
            entries = listOf(file("b.txt"), file("a.txt")),
        )
        val reordered = unsorted.copy(entries = unsorted.entries.reversed())
        assertEquals(SyncListingCodec.encode(unsorted), SyncListingCodec.encode(reordered))
        val decodedReordered = SyncListingCodec.decode(SyncListingCodec.encode(reordered))
        assertEquals(unsorted, (decodedReordered as SyncListingDecodeResult.Ok).state)
    }

    @Test
    fun codecAcceptsUnknownFutureFieldsButRejectsUnsupportedOrMissingFields() {
        val state = baseline()
        val encoded = requireNotNull(SyncListingCodec.encode(state))
        val withUnknown = encoded.dropLast(1) +
            ",\"futureField\":{\"nested\":{\"a\":[1,2,{\"b\":null}]}}}"
        val decoded = SyncListingCodec.decode(withUnknown)
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)
        // Unknown nested fields inside an entry are also ignored.
        val withEntryUnknown = encoded.replace(
            "\"relativePath\":\"sub/a.txt\"",
            "\"unknownInsideEntry\":{\"deep\":{\"x\":[1,2]}},\"relativePath\":\"sub/a.txt\"",
        )
        val decodedEntry = SyncListingCodec.decode(withEntryUnknown)
        assertTrue(decodedEntry is SyncListingDecodeResult.Ok)
        assertEquals(state, (decodedEntry as SyncListingDecodeResult.Ok).state)

        val futureVersion = encoded.replace("\"stateVersion\":1", "\"stateVersion\":2")
        assertEquals(
            SyncListingErrorCode.UNSUPPORTED_STATE_VERSION,
            (SyncListingCodec.decode(futureVersion) as SyncListingDecodeResult.Failure).error.code,
        )
        val missingToken = encoded.replace(Regex("\"syncToken\":\"[^\"]+\","), "")
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode(missingToken) as SyncListingDecodeResult.Failure).error.code,
        )
        val missingVersion = encoded.replace("\"stateVersion\":1,", "")
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode(missingVersion) as SyncListingDecodeResult.Failure).error.code,
        )
    }

    @Test
    fun codecRejectsMissingEmptyCorruptTruncatedOversizeAndDuplicateJsonKeys() {
        assertEquals(
            SyncListingErrorCode.MISSING_STATE,
            (SyncListingCodec.decode(null) as SyncListingDecodeResult.Failure).error.code,
        )
        assertEquals(
            SyncListingErrorCode.EMPTY_STATE,
            (SyncListingCodec.decode("   ") as SyncListingDecodeResult.Failure).error.code,
        )
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode("not json") as SyncListingDecodeResult.Failure).error.code,
        )
        val encoded = requireNotNull(SyncListingCodec.encode(baseline()))
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode(encoded.dropLast(5)) as SyncListingDecodeResult.Failure).error.code,
        )
        assertEquals(
            SyncListingErrorCode.SNAPSHOT_TOO_LARGE,
            (SyncListingCodec.decode(encoded, SyncListingLimits(maxEncodedBytes = 20)) as SyncListingDecodeResult.Failure)
                .error.code,
        )
        assertNull(SyncListingCodec.encode(baseline(), SyncListingLimits(maxEncodedBytes = 20)))

        val duplicate = encoded.replaceFirst("{", "{\"stateVersion\":1,")
        assertEquals(
            SyncListingErrorCode.DUPLICATE_JSON_KEY,
            (SyncListingCodec.decode(duplicate) as SyncListingDecodeResult.Failure).error.code,
        )
        val escapedDuplicate = encoded.replaceFirst("{", "{\"state\\u0056ersion\":1,")
        assertEquals(
            SyncListingErrorCode.DUPLICATE_JSON_KEY,
            (SyncListingCodec.decode(escapedDuplicate) as SyncListingDecodeResult.Failure).error.code,
        )
        val deep = "{\"x\":[[[[[[1]]]]]]}"
        assertEquals(
            SyncListingErrorCode.JSON_DEPTH_EXCEEDED,
            (SyncListingCodec.decode(deep, SyncListingLimits(maxJsonDepth = 3)) as SyncListingDecodeResult.Failure)
                .error.code,
        )
    }

    @Test
    fun codecRejectsInvalidStateInvariantsAndBounds() {
        val good = baseline(entries = listOf(dir("sub"), file("sub/a.txt")))

        fun assertInvalid(state: SyncListingState, code: SyncListingErrorCode) {
            assertNull(SyncListingCodec.encode(state))
            assertEquals(code, validateSyncListingState(state)?.code)
            val result = SyncListingCodec.decode(rawStateJson(state))
            assertTrue(result is SyncListingDecodeResult.Failure)
            assertEquals(code, (result as SyncListingDecodeResult.Failure).error.code)
        }

        assertInvalid(good.copy(stateVersion = 99), SyncListingErrorCode.UNSUPPORTED_STATE_VERSION)
        assertInvalid(good.copy(syncToken = ""), SyncListingErrorCode.INVALID_SYNC_TOKEN)
        assertInvalid(good.copy(syncToken = "urn:x\n1"), SyncListingErrorCode.INVALID_SYNC_TOKEN)
        assertInvalid(good.copy(syncToken = "urn:x#frag"), SyncListingErrorCode.INVALID_SYNC_TOKEN)
        assertInvalid(good.copy(syncToken = "urn:x" + "a".repeat(2050)), SyncListingErrorCode.INVALID_SYNC_TOKEN)
        assertInvalid(good.copy(syncLevel = "2"), SyncListingErrorCode.INVALID_SYNC_LEVEL)
        assertInvalid(good.copy(lastFullReconcileAtMs = -1), SyncListingErrorCode.INVALID_TIMESTAMP)
        assertInvalid(good.copy(tokenUpdatedAtMs = -1), SyncListingErrorCode.INVALID_TIMESTAMP)
        assertInvalid(good.copy(incrementalReportsSinceFull = -1), SyncListingErrorCode.INVALID_STATE)

        val badPaths = listOf(
            "", "/abs", "../escape", "a/../b", "a//b", "a\\b", "a\u0000b", "a\nb", ".",
            "a/./b", "sub/", "a/",
        )
        for (path in badPaths) {
            val state = good.copy(entries = listOf(file(path)))
            assertEquals("path=$path", SyncListingErrorCode.INVALID_PATH, validateSyncListingState(state)?.code)
        }
        assertInvalid(
            good.copy(entries = listOf(file("a", size = -2L))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a", etag = "bad\u0000etag"))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a", modified = null, raw = ""))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a", raw = "x".repeat(200)))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a", checksum = SyncListingChecksum("md5", "ABC")))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a", checksum = SyncListingChecksum("sha256", "a".repeat(64))))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a"), file("a"))),
            SyncListingErrorCode.DUPLICATE_PATH,
        )
        assertInvalid(
            good.copy(entries = listOf(dir("d"), dir("d"))),
            SyncListingErrorCode.DUPLICATE_PATH,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a/b.txt"))),
            SyncListingErrorCode.HIERARCHY_CONFLICT,
        )
        assertInvalid(
            good.copy(entries = listOf(file("a"), file("a/b.txt"))),
            SyncListingErrorCode.HIERARCHY_CONFLICT,
        )
        assertInvalid(
            good.copy(entries = listOf(dir("d"), file("d/x"), file("d/x/y"))),
            SyncListingErrorCode.HIERARCHY_CONFLICT,
        )
        assertInvalid(
            good.copy(identity = good.identity.copy(ruleId = "bad\u0000rule")),
            SyncListingErrorCode.INVALID_IDENTITY,
        )
        assertInvalid(
            good.copy(identity = good.identity.copy(accountOriginHash = "ABCD")),
            SyncListingErrorCode.INVALID_IDENTITY,
        )
        assertInvalid(
            good.copy(identity = good.identity.copy(accountBindingHash = "not-a-hash")),
            SyncListingErrorCode.INVALID_IDENTITY,
        )
        assertInvalid(
            good.copy(identity = good.identity.copy(remoteRoot = "../root")),
            SyncListingErrorCode.INVALID_PATH,
        )

        // Token length tightened by limits.
        assertNull(SyncListingCodec.encode(good, SyncListingLimits(maxTokenChars = 4)))
        // Entry/file/depth caps.
        assertEquals(
            SyncListingErrorCode.TOO_MANY_ENTRIES,
            validateSyncListingState(
                good.copy(entries = listOf(dir("d"), file("d/a"), file("d/b"))),
                SyncListingLimits(maxEntries = 2),
            )?.code,
        )
        assertEquals(
            SyncListingErrorCode.TOO_MANY_ENTRIES,
            validateSyncListingState(
                good.copy(entries = listOf(dir("d"), file("d/a"), file("d/b"))),
                SyncListingLimits(maxFiles = 1),
            )?.code,
        )
        val tooDeep = good.copy(
            entries = listOf(dir("d"), dir("d/e"), file("d/e/f.txt")),
        )
        assertEquals(
            SyncListingErrorCode.INVALID_PATH,
            validateSyncListingState(tooDeep, SyncListingLimits(maxDepth = 1))?.code,
        )
    }

    // ---------------------------------------------------------------------
    // Baseline / projection / identity
    // ---------------------------------------------------------------------

    @Test
    fun baselineFromFullListingIncludesDirsFilesUnknownMetadataAndIgnoresRootSelf() {
        val checksum = SyncListingChecksum("sha-512", "b".repeat(128))
        val entries = listOf(
            SyncListingEntry("", true, -1L), // root self collection is ignored
            dir("sub"),
            file("sub/empty.bin", size = -1L, etag = null, modified = null, raw = null),
            file("sub/hash.bin", size = 12L, checksum = checksum, malformed = true),
            file("top.txt", size = 0L),
        )
        val state = baseline(entries = entries)
        assertEquals(listOf("sub", "sub/empty.bin", "sub/hash.bin", "top.txt"), state.entries.map { it.relativePath })
        assertEquals(SyncListingState.CURRENT_VERSION, state.stateVersion)
        assertEquals(token0, state.syncToken)
        assertEquals(SyncLevel.INFINITE.value, state.syncLevel)
        assertEquals(t0, state.lastFullReconcileAtMs)
        assertEquals(t0, state.tokenUpdatedAtMs)
        assertEquals(0, state.incrementalReportsSinceFull)

        val view = state.toRemoteListingView()
        assertEquals(listOf("sub/empty.bin", "sub/hash.bin", "top.txt"), view.files.map { it.relativePath })
        assertEquals(3, view.remotePaths.size)
        assertEquals("sub/hash.bin", view.remotePaths["sub/hash.bin"])
        assertEquals(mapOf("" to "", "sub" to "sub"), view.remoteDirs)
        assertEquals(1, view.malformedChecksumFiles)
        assertEquals(
            RemoteEntry("sub/empty.bin", -1L, 0L, null, null),
            view.files.first(),
        )
        assertEquals(ChecksumAlgorithm.SHA512, view.files[1].checksum?.algorithm)
        assertEquals(ServerChecksum(ChecksumAlgorithm.SHA512, "b".repeat(128)), view.files[1].checksum)

        // Empty collection baseline.
        val empty = baseline(entries = emptyList())
        assertTrue(empty.entries.isEmpty())
        val emptyView = empty.toRemoteListingView()
        assertTrue(emptyView.files.isEmpty())
        assertTrue(emptyView.remotePaths.isEmpty())
        assertEquals(mapOf("" to ""), emptyView.remoteDirs)
        assertTrue(validateSyncListingState(empty) == null)

        // Only root self collection -> empty snapshot.
        val onlyRoot = baseline(entries = listOf(SyncListingEntry("", true, -1L)))
        assertTrue(onlyRoot.entries.isEmpty())

        // Root self as a file or invalid listing is rejected.
        val rootFile = baselineFromFullListing(
            identity(),
            listOf(file("", size = 1L)),
            token0,
            t0,
        )
        assertFallback(rootFile, SyncListingErrorCode.INVALID_PATH)
        val missingParent = baselineFromFullListing(
            identity(),
            listOf(file("nested/a.txt")),
            token0,
            t0,
        )
        assertFallback(missingParent, SyncListingErrorCode.HIERARCHY_CONFLICT)
    }

    @Test
    fun baselineValidatesIdentityTokenAndClockAndResetsCounters() {
        val missingToken = baselineFromFullListing(identity(), emptyList(), null, t0)
        assertFallback(missingToken, SyncListingErrorCode.MISSING_SYNC_TOKEN)
        val blankToken = baselineFromFullListing(identity(), emptyList(), "", t0)
        assertFallback(blankToken, SyncListingErrorCode.MISSING_SYNC_TOKEN)
        val invalidToken = baselineFromFullListing(identity(), emptyList(), "not a token", t0)
        assertFallback(invalidToken, SyncListingErrorCode.INVALID_SYNC_TOKEN)
        val negativeTime = baselineFromFullListing(identity(), emptyList(), token0, -1L)
        assertFalse(negativeTime.ok)
        assertFalse(negativeTime.commitAllowed)
        assertEquals(SyncListingErrorCode.INVALID_TIMESTAMP, negativeTime.error?.code)
        val invalidIdentity = identity().copy(ruleId = "")
        val badIdentity = baselineFromFullListing(invalidIdentity, emptyList(), token0, t0)
        assertFalse(badIdentity.ok)
        assertEquals(SyncListingErrorCode.INVALID_IDENTITY, badIdentity.error?.code)

        val one = baseline()
        val progressed = one.copy(
            incrementalReportsSinceFull = 49,
            tokenUpdatedAtMs = t0 + 10_000L,
            syncToken = token1,
        )
        val finished = finishFullReconcile(
            previous = progressed,
            fullListing = listOf(dir("new"), file("new/x.txt")),
            syncToken = token2,
            nowMs = t0 + 20_000L,
            expectedIdentity = identity(),
        )
        assertTrue(finished.ok)
        val fresh = requireNotNull(finished.state)
        assertEquals(0, fresh.incrementalReportsSinceFull)
        assertEquals(t0 + 20_000L, fresh.lastFullReconcileAtMs)
        assertEquals(t0 + 20_000L, fresh.tokenUpdatedAtMs)
        assertEquals(token2, fresh.syncToken)

        val mismatch = finishFullReconcile(
            previous = progressed,
            fullListing = emptyList(),
            syncToken = token2,
            nowMs = t0 + 20_000L,
            expectedIdentity = identity(profileId = "profile-2"),
        )
        assertFallback(mismatch, SyncListingErrorCode.IDENTITY_MISMATCH)
    }

    @Test
    fun identityBindingIsDeterministicHashedAndClearedOnChange() {
        val id = identity()
        assertEquals(id, identity())
        assertTrue(id.accountBindingHash.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(id.accountOriginHash.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(id.localTreeHash.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(id.identityFingerprint.matches(Regex("^[0-9a-f]{64}$")))
        assertFalse(id.localTreeHash.contains("tree"))
        assertFalse(id.identityFingerprint.contains("two-way"))
        assertFalse(id.accountOriginHash.contains("example"))
        assertFalse(id.accountBindingHash.contains("alice"))
        assertEquals(id.accountOriginHash, identity(accountOrigin = "https://DAV.EXAMPLE.TEST:8443/").accountOriginHash)
        assertEquals(id.accountOriginHash, identity(accountOrigin = "https://dav.example.test:8443").accountOriginHash)
        val defaultPort = identity(accountOrigin = "https://dav.example.test")
        assertEquals(defaultPort.accountOriginHash, identity(accountOrigin = "https://DAV.EXAMPLE.TEST:443/").accountOriginHash)
        assertFalse(id.accountOriginHash == defaultPort.accountOriginHash)

        assertFalse(id.identityFingerprint == identity(fields = listOf("two-way", "true", "enc:true")).identityFingerprint)
        assertFalse(id.identityFingerprint == identity(remoteRoot = "other").identityFingerprint)
        assertFalse(id.localTreeHash == identity(localTree = "content://tree/zzz").localTreeHash)
        assertFalse(id.accountOriginHash == identity(accountOrigin = "https://other.test:8443").accountOriginHash)
        assertFalse(id.accountOriginHash == identity(accountOrigin = null).accountOriginHash)
        assertFalse(id.ruleId == identity(ruleId = "rule-2").ruleId)
        val alice = identity(accountBinding = "alice")
        assertFalse(id.accountBindingHash == alice.accountBindingHash)
        assertEquals(alice.accountBindingHash, identity(accountBinding = "alice").accountBindingHash)
        assertFalse(alice.accountBindingHash.contains("alice"))
        assertFalse(alice.accountBindingHash == identity(profileId = "profile-2", accountBinding = "alice").accountBindingHash)

        assertThrows(IllegalArgumentException::class.java) {
            identity(ruleId = "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            identity(accountOrigin = "ftp://example.test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            identity(remoteRoot = "../escape")
        }
        assertThrows(IllegalArgumentException::class.java) {
            identity(fields = List(65) { "x" })
        }

        val state = baseline()
        assertSame(state, clearIfIdentityChanged(state, id))
        assertNull(clearIfIdentityChanged(state, identity(profileId = "profile-2")))
        assertNull(clearIfIdentityChanged(state, identity(localTree = "content://tree/other")))
        assertNull(clearIfIdentityChanged(null, id))
        val invalid = state.copy(syncToken = "bad token")
        assertNull(clearIfIdentityChanged(invalid, id))
    }

    // ---------------------------------------------------------------------
    // Incremental merge
    // ---------------------------------------------------------------------

    @Test
    fun incrementalAddsUpdatesAndPreservesInputImmutability() {
        val original = baseline()
        val originalEntries = original.entries
        val result = apply(
            original,
            response(
                changed = listOf(
                    changed("sub/a.txt", size = 9L, etag = "\"etag-new\""),
                    changed("sub/b.txt", size = 3L, etag = "\"etag-b\""),
                    changed("newdir", isCollection = true, size = -1L, etag = null, modified = null, raw = null),
                    changed("newdir/c.txt", size = 0L, etag = null),
                ),
            ),
        )
        assertTrue(result.ok)
        assertTrue(result.commitAllowed)
        assertEquals(SyncListingOutcome.APPLIED, result.outcome)
        assertEquals(4, result.appliedChangedCount)
        val next = requireNotNull(result.state)
        assertEquals(token1, next.syncToken)
        assertEquals(t0 + 1_000L, next.tokenUpdatedAtMs)
        assertEquals(t0, next.lastFullReconcileAtMs)
        assertEquals(1, next.incrementalReportsSinceFull)
        assertEquals(original.identity, next.identity)
        assertEquals(listOf("newdir", "newdir/c.txt", "sub", "sub/a.txt", "sub/b.txt"), next.entries.map { it.relativePath })
        val updated = next.entries.first { it.relativePath == "sub/a.txt" }
        assertEquals(9L, updated.size)
        assertEquals("\"etag-new\"", updated.etag)
        // Input state and its list are immutable/unchanged.
        assertEquals(originalEntries, original.entries)
        assertEquals(token0, original.syncToken)
        assertEquals(0, original.incrementalReportsSinceFull)

        val view = next.toRemoteListingView()
        assertEquals(3, view.files.size)
        assertEquals(3, view.remotePaths.size)
        assertEquals(mapOf("" to "", "newdir" to "newdir", "sub" to "sub"), view.remoteDirs)
    }

    @Test
    fun incrementalHandlesFileDirTransitionsAndRejectsHierarchyContradictions() {
        val start = baseline(
            entries = listOf(
                dir("a"),
                file("a/child.txt"),
                file("plain"),
                dir("empty"),
            ),
        )
        // file -> dir and dir -> file without descendants are safe.
        val transition = apply(
            start,
            response(
                changed = listOf(
                    changed("empty", isCollection = false, size = 4L, etag = "\"now-file\""),
                    changed("plain", isCollection = true, size = -1L, etag = null),
                    changed("plain/inside.txt", size = 7L),
                ),
            ),
        )
        assertTrue(transition.ok)
        val next = requireNotNull(transition.state)
        assertEquals(false, next.entries.first { it.relativePath == "empty" }.isCollection)
        assertEquals(true, next.entries.first { it.relativePath == "plain" }.isCollection)
        assertEquals(true, next.entries.any { it.relativePath == "plain/inside.txt" })

        // dir -> file with existing descendants must fail closed.
        val conflict = apply(
            start,
            response(changed = listOf(changed("a", isCollection = false, size = 1L))),
        )
        assertFallback(conflict, SyncListingErrorCode.HIERARCHY_CONFLICT)

        // New child under a file / without parent directory fails closed.
        val missingParent = apply(
            start,
            response(changed = listOf(changed("missing/child.txt", size = 1L))),
        )
        assertFallback(missingParent, SyncListingErrorCode.HIERARCHY_CONFLICT)
        val underFile = apply(
            start,
            response(changed = listOf(changed("plain/child.txt", size = 1L))),
        )
        assertFallback(underFile, SyncListingErrorCode.HIERARCHY_CONFLICT)

        // Response contradictions: changed file with descendant, removed+changed pair.
        val fileWithDescendant = apply(
            start,
            response(changed = listOf(changed("new", size = 1L), changed("new/child.txt", size = 1L))),
        )
        assertFallback(fileWithDescendant, SyncListingErrorCode.CONTRADICTORY_HREF)
        val removedAncestor = apply(
            start,
            response(removed = listOf(removed("a")), changed = listOf(changed("a/child.txt"))),
        )
        assertFallback(removedAncestor, SyncListingErrorCode.CONTRADICTORY_HREF)
        val removedDescendant = apply(
            start,
            response(removed = listOf(removed("a/child.txt")), changed = listOf(changed("a", isCollection = true))),
        )
        assertFallback(removedDescendant, SyncListingErrorCode.CONTRADICTORY_HREF)
        val duplicate = apply(
            start,
            response(changed = listOf(changed("plain", size = 1L), changed("plain", size = 2L))),
        )
        assertFallback(duplicate, SyncListingErrorCode.DUPLICATE_PATH)
    }

    @Test
    fun incrementalRemovalRequiresConfirmationWithoutTouchingOrExpandingSnapshot() {
        val start = baseline(
            entries = listOf(
                dir("gone"),
                file("gone/a.txt"),
                dir("gone/nested"),
                file("gone/nested/b.txt"),
                file("keep.txt"),
            ),
        )
        val removal = apply(
            start,
            response(removed = listOf(removed("gone"), removed("keep.txt"))),
        )
        assertEquals(SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED, removal.outcome)
        assertFalse(removal.ok)
        assertFalse(removal.commitAllowed)
        assertTrue(removal.requiresFullReconcile)
        assertTrue(removal.requiresRemovalConfirmation)
        assertNull(removal.state)
        assertEquals(SyncListingErrorCode.REMOVAL_CONFIRMATION_REQUIRED, removal.error?.code)
        assertEquals(listOf("gone", "keep.txt"), removal.pendingRemovals.map { it.relativePath })
        val goneMarker = removal.pendingRemovals.first { it.relativePath == "gone" }
        assertTrue(goneMarker.snapshotPresent)
        assertTrue(goneMarker.snapshotIsCollection)
        assertTrue(goneMarker.hasSnapshotDescendants)
        val keepMarker = removal.pendingRemovals.first { it.relativePath == "keep.txt" }
        assertTrue(keepMarker.snapshotPresent)
        assertFalse(keepMarker.snapshotIsCollection)
        assertFalse(keepMarker.hasSnapshotDescendants)
        // Removed collection descendants are not expanded into pending markers.
        assertEquals(2, removal.pendingRemovals.size)
        // Snapshot/token untouched (old token replays safely).
        assertEquals(token0, start.syncToken)
        assertTrue(start.entries.any { it.relativePath == "gone/nested/b.txt" })
        assertEquals(0, start.incrementalReportsSinceFull)

        // Uncertain missing path still requires confirmation.
        val unknownRemoval = apply(start, response(removed = listOf(removed("never.txt"))))
        assertEquals(SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED, unknownRemoval.outcome)
        assertFalse(unknownRemoval.pendingRemovals.single().snapshotPresent)

        // Authoritative full-listing confirmation drops absent subtree and resets token/counters.
        val started = apply(
            start,
            response(changed = listOf(changed("keep.txt", size = 6L))),
        )
        val progressed = requireNotNull(started.state)
        assertEquals(1, progressed.incrementalReportsSinceFull)
        val confirmed = confirmRemovalsWithFullListing(
            previous = progressed,
            fullListing = listOf(file("keep.txt", size = 6L)),
            syncToken = token2,
            nowMs = t0 + 5_000L,
            expectedIdentity = identity(),
        )
        assertTrue(confirmed.ok)
        val confirmedState = requireNotNull(confirmed.state)
        assertEquals(listOf("keep.txt"), confirmedState.entries.map { it.relativePath })
        assertEquals(token2, confirmedState.syncToken)
        assertEquals(0, confirmedState.incrementalReportsSinceFull)
        assertEquals(t0 + 5_000L, confirmedState.lastFullReconcileAtMs)

        // Confirmation whose listing still contains part of the subtree keeps it.
        val stillThere = confirmRemovalsWithFullListing(
            previous = start,
            fullListing = listOf(dir("gone"), file("gone/a.txt"), file("keep.txt")),
            syncToken = token2,
            nowMs = t0 + 5_000L,
        )
        assertTrue(stillThere.ok)
        assertEquals(
            listOf("gone", "gone/a.txt", "keep.txt"),
            requireNotNull(stillThere.state).entries.map { it.relativePath },
        )
    }

    @Test
    fun incrementalPropsUnavailableFailsClosedToFullListing() {
        val start = baseline()
        val result = apply(
            start,
            response(
                changed = listOf(
                    changed("sub/a.txt", propsUnavailable = true, size = -1L, etag = null, modified = null, raw = null),
                ),
            ),
        )
        assertFallback(result, SyncListingErrorCode.PROPS_UNAVAILABLE)
        // Even a propsUnavailable entry alongside a good entry poisons the whole page.
        val mixed = apply(
            start,
            response(
                changed = listOf(
                    changed("sub/new.txt", size = 1L),
                    changed("sub/other.txt", propsUnavailable = true, size = -1L, etag = null, modified = null, raw = null),
                ),
            ),
        )
        assertFallback(mixed, SyncListingErrorCode.PROPS_UNAVAILABLE)
        assertEquals(token0, start.syncToken)
        assertEquals(0, start.incrementalReportsSinceFull)
    }

    @Test
    fun incrementalRejectsFallbackTruncatedMissingAndInvalidTokensWithoutMutation() {
        val start = baseline()
        val error = SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "bad")
        assertFallback(
            apply(start, response(error = error)),
            SyncListingErrorCode.RESPONSE_REQUIRES_FALLBACK,
        )
        val traversal = SyncCollectionTraversalFailure(
            href = "$requestPath/sub",
            relativePath = "sub",
            errorElements = setOf("supported-report"),
        )
        assertFallback(
            apply(start, response(traversal = listOf(traversal))),
            SyncListingErrorCode.RESPONSE_REQUIRES_FALLBACK,
        )
        assertFallback(
            apply(start, response(truncated = true, changed = listOf(changed("x.txt", size = 1L)))),
            SyncListingErrorCode.TRUNCATED_REQUIRES_PAGING,
        )
        assertFallback(
            apply(start, response(token = null, tokenPresent = false, changed = listOf(changed("x.txt", size = 1L)))),
            SyncListingErrorCode.MISSING_SYNC_TOKEN,
        )
        assertFallback(
            apply(start, response(token = null, tokenPresent = true, changed = listOf(changed("x.txt", size = 1L)))),
            SyncListingErrorCode.MISSING_SYNC_TOKEN,
        )
        assertFallback(
            apply(start, response(token = "", tokenPresent = true)),
            SyncListingErrorCode.MISSING_SYNC_TOKEN,
        )
        assertFallback(
            apply(start, response(token = "not a valid token", tokenPresent = true)),
            SyncListingErrorCode.INVALID_SYNC_TOKEN,
        )
        assertFallback(
            apply(start, response(token = "https://dav.example.test/sync/1#frag", tokenPresent = true)),
            SyncListingErrorCode.INVALID_SYNC_TOKEN,
        )
        assertFallback(
            apply(
                start,
                response(token = token1, tokenPresent = false, changed = listOf(changed("x.txt", size = 1L))),
            ),
            SyncListingErrorCode.MISSING_SYNC_TOKEN,
        )
        assertFallback(
            apply(
                start,
                response(token = token1, changed = listOf(changed("x.txt", size = 1L))),
                limits = SyncListingLimits(maxTokenChars = 5),
            ),
            SyncListingErrorCode.INVALID_SYNC_TOKEN,
        )
        // Fallback response fields are discarded; state/token untouched.
        assertEquals(token0, start.syncToken)
        assertEquals(listOf("sub", "sub/a.txt"), start.entries.map { it.relativePath })
    }

    @Test
    fun incrementalRejectsInvalidResponseEntriesAndBounds() {
        val start = baseline()
        val tooMany = apply(
            start,
            response(changed = listOf(changed("a.txt"), changed("b.txt"), changed("c.txt"))),
            limits = SyncListingLimits(maxEntries = 2),
        )
        assertFallback(tooMany, SyncListingErrorCode.TOO_MANY_ENTRIES)

        val badPaths = listOf("../x", "/abs", "a//b", "a/./b", "a\\b", "a\u0000b", "a\nb", "")
        for (path in badPaths) {
            val result = apply(start, response(changed = listOf(changed(path, size = 1L))))
            assertFalse("path=$path", result.ok)
            assertEquals("path=$path", SyncListingErrorCode.INVALID_PATH, result.error?.code)
        }
        assertFallback(
            apply(start, response(changed = listOf(changed("x.txt", size = -2L)))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertFallback(
            apply(start, response(changed = listOf(changed("x.txt", etag = "bad\u0000etag")))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertFallback(
            apply(start, response(changed = listOf(changed("x.txt", raw = "x".repeat(200))))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        assertFallback(
            apply(
                start,
                response(changed = listOf(changed("x.txt", checksum = ServerChecksum(ChecksumAlgorithm.MD5, "ZZZZ")))),
            ),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        val badHref = changed("x.txt", size = 1L).copy(href = "bad\u0000href")
        assertFallback(
            apply(start, response(changed = listOf(badHref))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        val tooLongHref = changed("x.txt", size = 1L).copy(href = "/" + "a".repeat(5000))
        assertFallback(
            apply(start, response(changed = listOf(tooLongHref))),
            SyncListingErrorCode.INVALID_ENTRY,
        )
        // Removed path validation / duplicates.
        assertFallback(
            apply(start, response(removed = listOf(removed("../escape")))),
            SyncListingErrorCode.INVALID_PATH,
        )
        assertFallback(
            apply(start, response(removed = listOf(removed("sub/a.txt"), removed("sub/a.txt")))),
            SyncListingErrorCode.DUPLICATE_PATH,
        )
        assertFallback(
            apply(
                start,
                response(
                    changed = listOf(changed("sub/a.txt", size = 1L)),
                    removed = listOf(removed("sub/a.txt")),
                ),
            ),
            SyncListingErrorCode.DUPLICATE_PATH,
        )
        assertEquals(token0, start.syncToken)
    }

    @Test
    fun tokenEqualityIdempotenceAndNonProgressHandling() {
        val start = baseline()
        val deltaResponse = response(
            token = token1,
            changed = listOf(changed("sub/a.txt", size = 10L, etag = "\"e10\"")),
        )
        val first = apply(start, deltaResponse, nowMs = t0 + 1_000L)
        assertTrue(first.ok)
        val afterFirst = requireNotNull(first.state)
        assertEquals(token1, afterFirst.syncToken)
        assertEquals(1, afterFirst.incrementalReportsSinceFull)

        // Replaying the exact same response/token is an idempotent no-op with exact state equality.
        val replay = apply(afterFirst, deltaResponse, nowMs = t0 + 2_000L)
        assertTrue(replay.ok)
        assertEquals(SyncListingOutcome.NO_OP, replay.outcome)
        assertTrue(replay.idempotentNoOp)
        assertTrue(replay.commitAllowed)
        assertEquals(afterFirst, replay.state)
        assertEquals(1, requireNotNull(replay.state).incrementalReportsSinceFull)
        assertEquals(t0 + 1_000L, requireNotNull(replay.state).tokenUpdatedAtMs)

        // Same token with no changes is also a no-op.
        val emptyReplay = apply(afterFirst, response(token = token1), nowMs = t0 + 3_000L)
        assertEquals(SyncListingOutcome.NO_OP, emptyReplay.outcome)
        assertEquals(afterFirst, emptyReplay.state)

        // Same token with differing changes is rejected (old/replayed token safe guard).
        val staleChanged = apply(
            afterFirst,
            response(token = token1, changed = listOf(changed("sub/a.txt", size = 99L, etag = "\"e99\""))),
            nowMs = t0 + 3_000L,
        )
        assertFallback(staleChanged, SyncListingErrorCode.TOKEN_NOT_ADVANCED)

        // Same token with removals is rejected rather than treated as confirmed.
        val staleRemoved = apply(
            afterFirst,
            response(token = token1, removed = listOf(removed("sub/a.txt"))),
            nowMs = t0 + 3_000L,
        )
        assertFallback(staleRemoved, SyncListingErrorCode.TOKEN_NOT_ADVANCED)

        // Token advancing with unchanged entries is a real applied state advance.
        val tokenAdvance = apply(afterFirst, response(token = token2), nowMs = t0 + 4_000L)
        assertTrue(tokenAdvance.ok)
        assertEquals(SyncListingOutcome.APPLIED, tokenAdvance.outcome)
        val advanced = requireNotNull(tokenAdvance.state)
        assertEquals(token2, advanced.syncToken)
        assertEquals(2, advanced.incrementalReportsSinceFull)
        assertEquals(afterFirst.entries, advanced.entries)
    }

    @Test
    fun initialSyncReportsAreNeverAuthoritativeAndNeverRemove() {
        val start = baseline()
        val withRemoved = apply(
            start,
            response(
                token = token1,
                changed = listOf(changed("sub/new.txt", size = 8L)),
                removed = listOf(removed("sub/a.txt")),
            ),
            initialSync = true,
        )
        assertFallback(withRemoved, SyncListingErrorCode.INITIAL_SYNC_REMOVED)
        val withoutRemoved = apply(
            start,
            response(token = token1, changed = listOf(changed("sub/a.txt", size = 8L))),
            initialSync = true,
        )
        assertFallback(withoutRemoved, SyncListingErrorCode.INITIAL_SYNC_REQUIRES_BASELINE)
        val emptyInitial = apply(start, response(token = token1), initialSync = true)
        assertFallback(emptyInitial, SyncListingErrorCode.INITIAL_SYNC_REQUIRES_BASELINE)
        // Initial response cannot drop or update the existing snapshot.
        assertEquals(token0, start.syncToken)
        assertEquals(listOf("sub", "sub/a.txt"), start.entries.map { it.relativePath })
        assertEquals(5L, start.entries.first { it.relativePath == "sub/a.txt" }.size)
    }

    @Test
    fun mergeContextValidatesRequestPathOriginIdentitySyncLevelTokenAndClock() {
        val start = baseline()
        val good = response(token = token1, changed = listOf(changed("x.txt", size = 1L)))

        val badPath = apply(start, good, path = "../root")
        assertFalse(badPath.ok)
        assertEquals(SyncListingOutcome.REJECTED, badPath.outcome)
        assertFalse(badPath.requiresFullReconcile)
        assertEquals(SyncListingErrorCode.INVALID_REQUEST_PATH, badPath.error?.code)

        val badOrigin = apply(start, good, originValue = "ftp://example.test")
        assertEquals(SyncListingOutcome.REJECTED, badOrigin.outcome)
        assertEquals(SyncListingErrorCode.INVALID_ORIGIN, badOrigin.error?.code)

        val mismatchOrigin = apply(start, good, originValue = "https://other.test:8443")
        assertFallback(mismatchOrigin, SyncListingErrorCode.ORIGIN_MISMATCH)

        // Canonical equivalent origin (default port / case / trailing slash) is accepted.
        val canonicalStart = baseline(id = identity(accountOrigin = "https://dav.example.test"))
        val canonicalOk = apply(canonicalStart, good, originValue = "https://DAV.EXAMPLE.TEST:443/")
        assertTrue(canonicalOk.ok)

        val mismatchIdentity = apply(
            start,
            good,
            expectedIdentity = identity(profileId = "profile-2"),
        )
        assertFallback(mismatchIdentity, SyncListingErrorCode.IDENTITY_MISMATCH)
        val matchingIdentity = apply(start, good, expectedIdentity = identity())
        assertTrue(matchingIdentity.ok)

        val levelMismatch = apply(start, good, syncLevel = SyncLevel.ONE)
        assertFallback(levelMismatch, SyncListingErrorCode.SYNC_LEVEL_MISMATCH)
        val levelMatch = apply(start, good, syncLevel = SyncLevel.INFINITE)
        assertTrue(levelMatch.ok)

        val tokenMismatch = apply(start, good, expectedRequestToken = token2)
        assertFallback(tokenMismatch, SyncListingErrorCode.TOKEN_MISMATCH)
        val invalidExpected = apply(start, good, expectedRequestToken = "bad token")
        assertFallback(invalidExpected, SyncListingErrorCode.INVALID_SYNC_TOKEN)
        val tokenMatch = apply(start, good, expectedRequestToken = token0)
        assertTrue(tokenMatch.ok)

        val negativeNow = apply(start, good, nowMs = -1L)
        assertFallback(negativeNow, SyncListingErrorCode.INVALID_TIMESTAMP)
        val rollbackToken = apply(start, good, nowMs = t0 - 1L)
        assertFallback(rollbackToken, SyncListingErrorCode.CLOCK_ROLLBACK)
        assertTrue(apply(start, response(token = token2), nowMs = t0).ok)
    }

    // ---------------------------------------------------------------------
    // Truncation paging
    // ---------------------------------------------------------------------

    @Test
    fun paginationAccumulatesTruncatedPagesAndFinalizesTokenOnlyOnComplete() {
        val start = baseline()
        val page1 = response(
            token = token1,
            changed = listOf(changed("p1.txt", size = 1L, etag = "\"p1\"")),
            truncated = true,
        )
        val page2 = response(
            token = token2,
            changed = listOf(changed("p2.txt", size = 2L, etag = "\"p2\"")),
        )
        val begin = beginIncrementalPaging(
            start,
            SyncListingMergeContext(nowMs = t0 + 1_000L, requestPath = requestPath),
        )
        assertTrue(begin is SyncListingPagingStart.Ready)
        var pager: SyncListingPager = (begin as SyncListingPagingStart.Ready).pager
        val step1 = pager.addPage(page1)
        assertTrue(step1 is SyncListingPagingStep.NeedMore)
        step1 as SyncListingPagingStep.NeedMore
        assertEquals(token1, step1.nextSyncToken)
        assertEquals(1, step1.pager.pageCount)
        assertEquals(listOf("p1.txt"), step1.pager.accumulatedChanged.map { it.relativePath })
        // State/token are not committed mid-paging.
        assertEquals(token0, start.syncToken)
        assertEquals(0, start.incrementalReportsSinceFull)

        pager = step1.pager
        val step2 = pager.addPage(page2)
        assertTrue(step2 is SyncListingPagingStep.Completed)
        val result = (step2 as SyncListingPagingStep.Completed).result
        assertTrue(result.ok)
        assertTrue(result.commitAllowed)
        val finalState = requireNotNull(result.state)
        assertEquals(token2, finalState.syncToken)
        assertEquals(1, finalState.incrementalReportsSinceFull)
        assertEquals(
            listOf("p1.txt", "p2.txt", "sub", "sub/a.txt"),
            finalState.entries.map { it.relativePath },
        )
        // Original state and pager are untouched.
        assertEquals(token0, start.syncToken)
        assertEquals(0, start.incrementalReportsSinceFull)
        assertEquals(1, pager.pageCount)

        // Convenience list driver matches and does not mutate input state.
        val viaList = applyIncrementalPages(
            start,
            listOf(page1, page2),
            requestPath = requestPath,
            nowMs = t0 + 1_000L,
            limits = SyncListingLimits(),
        )
        assertTrue(viaList.ok)
        assertEquals(finalState, viaList.state)
    }

    @Test
    fun paginationFailuresDiscardPartialMergeAndEnforceBounds() {
        val start = baseline()
        val page1 = response(
            token = token1,
            changed = listOf(changed("p1.txt", size = 1L)),
            truncated = true,
        )
        val begin = beginIncrementalPaging(
            start,
            SyncListingMergeContext(nowMs = t0 + 1_000L, requestPath = requestPath),
        ) as SyncListingPagingStart.Ready
        val needMore = begin.pager.addPage(page1) as SyncListingPagingStep.NeedMore

        // A failed later page discards the accumulated partial delta.
        val failedPage = response(
            token = token2,
            error = SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "bad"),
        )
        val failed = needMore.pager.addPage(failedPage) as SyncListingPagingStep.Completed
        assertFallback(failed.result, SyncListingErrorCode.RESPONSE_REQUIRES_FALLBACK)

        // A truncated response whose token does not progress fails closed.
        val noProgress = response(token = token1, changed = listOf(changed("x.txt")), truncated = true)
        val stalled = needMore.pager.addPage(noProgress) as SyncListingPagingStep.Completed
        assertFallback(stalled.result, SyncListingErrorCode.PAGING_NO_PROGRESS)

        // A final complete page repeating the partial token is also no progress.
        val completeSameToken = response(token = token1, changed = listOf(changed("p2.txt")))
        val stalledFinal = needMore.pager.addPage(completeSameToken) as SyncListingPagingStep.Completed
        assertFallback(stalledFinal.result, SyncListingErrorCode.PAGING_NO_PROGRESS)

        // Duplicate path across pages is rejected.
        val dupPage = response(token = token2, changed = listOf(changed("p1.txt", size = 9L)))
        val duplicate = needMore.pager.addPage(dupPage) as SyncListingPagingStep.Completed
        assertFallback(duplicate.result, SyncListingErrorCode.DUPLICATE_PATH)

        // Cross-page proportional/contradictory hierarchy is rejected.
        val contradictionPage = response(
            token = token2,
            changed = listOf(changed("p1.txt/child.txt", size = 1L)),
        )
        val contradiction = needMore.pager.addPage(contradictionPage) as SyncListingPagingStep.Completed
        assertFallback(contradiction.result, SyncListingErrorCode.CONTRADICTORY_HREF)

        // Pages list ending while truncated fails closed; empty list too.
        assertFallback(
            applyIncrementalPages(start, listOf(page1), requestPath = requestPath, nowMs = t0 + 1_000L),
            SyncListingErrorCode.INCOMPLETE_PAGING,
        )
        assertFallback(
            applyIncrementalPages(start, emptyList(), requestPath = requestPath, nowMs = t0 + 1_000L),
            SyncListingErrorCode.INCOMPLETE_PAGING,
        )

        // maxPages cap.
        val capStart = beginIncrementalPaging(
            start,
            SyncListingMergeContext(
                nowMs = t0 + 1_000L,
                requestPath = requestPath,
                limits = SyncListingLimits(maxPages = 1),
            ),
        ) as SyncListingPagingStart.Ready
        val first = capStart.pager.addPage(page1)
        assertTrue(first is SyncListingPagingStep.NeedMore)
        val overCap = (first as SyncListingPagingStep.NeedMore).pager.addPage(
            response(token = token2, changed = listOf(changed("p2.txt"))),
        ) as SyncListingPagingStep.Completed
        assertFallback(overCap.result, SyncListingErrorCode.LIMIT_EXCEEDED)

        // Initial sync reports cannot be paged as a baseline.
        val initialStart = beginIncrementalPaging(
            start,
            SyncListingMergeContext(nowMs = t0 + 1_000L, requestPath = requestPath, initialSync = true),
        )
        assertTrue(initialStart is SyncListingPagingStart.Rejected)
        assertEquals(
            SyncListingErrorCode.INITIAL_SYNC_REQUIRES_BASELINE,
            (initialStart as SyncListingPagingStart.Rejected).result.error?.code,
        )

        // Truncated pages with removals require full confirmation at completion, never partial apply.
        val removedPage1 = response(
            token = token1,
            changed = listOf(changed("p1.txt", size = 1L)),
            removed = listOf(removed("sub/a.txt")),
            truncated = true,
        )
        val removedPage2 = response(token = token2, changed = listOf(changed("p2.txt", size = 2L)))
        val removalResult = applyIncrementalPages(
            start,
            listOf(removedPage1, removedPage2),
            requestPath = requestPath,
            nowMs = t0 + 1_000L,
        )
        assertEquals(SyncListingOutcome.REMOVAL_CONFIRMATION_REQUIRED, removalResult.outcome)
        assertFalse(removalResult.commitAllowed)
        assertEquals(listOf("sub/a.txt"), removalResult.pendingRemovals.map { it.relativePath })
        assertEquals(token0, start.syncToken)
    }

    @Test
    fun caseSensitivePathsArePreservedWhileExactDuplicatesAreRejected() {
        val start = baseline(entries = listOf(file("A.txt", size = 1L), file("a.txt", size = 2L)))
        assertEquals(listOf("A.txt", "a.txt"), start.entries.map { it.relativePath })
        val update = apply(
            start,
            response(token = token1, changed = listOf(changed("A.txt", size = 3L, etag = "\"upper\""))),
        )
        assertTrue(update.ok)
        val next = requireNotNull(update.state)
        assertEquals(3L, next.entries.first { it.relativePath == "A.txt" }.size)
        assertEquals(2L, next.entries.first { it.relativePath == "a.txt" }.size)
        // Directory metadata updates preserve children.
        val dirUpdate = apply(
            baseline(entries = listOf(dir("d"), file("d/x.txt"))),
            response(
                token = token1,
                changed = listOf(changed("d", isCollection = true, size = -1L, etag = "\"dir-etag\"")),
            ),
        )
        assertTrue(dirUpdate.ok)
        val dirState = requireNotNull(dirUpdate.state)
        assertEquals("\"dir-etag\"", dirState.entries.first { it.relativePath == "d" }.etag)
        assertTrue(dirState.entries.any { it.relativePath == "d/x.txt" })
    }

    @Test
    fun overflowAndLimitBoundariesFailClosed() {
        val start = baseline()
        val overflowState = start.copy(incrementalReportsSinceFull = Int.MAX_VALUE)
        assertTrue(validateSyncListingState(overflowState) == null)
        val overflowApply = apply(overflowState, response(token = token1, changed = listOf(changed("x.txt"))))
        assertFallback(overflowApply, SyncListingErrorCode.LIMIT_EXCEEDED)
        val overflowJson = rawStateJson(start).replace("\"incrementalReportsSinceFull\":0", "\"incrementalReportsSinceFull\":2147483648")
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode(overflowJson) as SyncListingDecodeResult.Failure).error.code,
        )
        val longOverflowJson = rawStateJson(start).replace(
            Regex("\"lastFullReconcileAtMs\":\\d+"),
            "\"lastFullReconcileAtMs\":99999999999999999999999999",
        )
        assertEquals(
            SyncListingErrorCode.INVALID_JSON,
            (SyncListingCodec.decode(longOverflowJson) as SyncListingDecodeResult.Failure).error.code,
        )
        assertEquals(2, start.entries.size)
        // Exact boundary: 24h old full state requires full reconcile, one ms earlier is fresh.
        val day = SyncListingPolicy.FULL_RECONCILE_INTERVAL_MS
        assertTrue(SyncListingPolicy.shouldUseIncremental(start, t0 + day - 1L, recursive = true))
        assertFalse(SyncListingPolicy.shouldUseIncremental(start, t0 + day, recursive = true))
        // Alias behaves like baselineFromFullListing.
        val alias = beginFullReconcile(identity(), listOf(file("only.txt")), token0, t0)
        assertTrue(alias.ok)
        assertEquals(listOf("only.txt"), requireNotNull(alias.state).entries.map { it.relativePath })
    }

    // ---------------------------------------------------------------------
    // Policy / fallback
    // ---------------------------------------------------------------------

    @Test
    fun stalenessPolicyBoundariesAndClockRollback() {
        val state = baseline(nowMs = t0)
        val day = SyncListingPolicy.FULL_RECONCILE_INTERVAL_MS
        val week = SyncListingPolicy.MAX_TOKEN_AGE_MS
        assertEquals(86_400_000L, day)
        assertEquals(604_800_000L, week)

        assertTrue(SyncListingPolicy.shouldUseIncremental(state, t0 + day - 1L, recursive = true))
        assertFalse(SyncListingPolicy.shouldUseIncremental(state, t0 + day, recursive = true))
        assertEquals(
            SyncListingFallbackReason.FULL_RECONCILE_DUE,
            SyncListingPolicy.evaluateIncremental(state, t0 + day, recursive = true).fallbackReason,
        )
        assertTrue(SyncListingPolicy.needsFullReconcile(state, t0 + day, recursive = true))

        val count49 = state.copy(incrementalReportsSinceFull = 49)
        val count50 = state.copy(incrementalReportsSinceFull = 50)
        assertTrue(SyncListingPolicy.shouldUseIncremental(count49, t0 + 1_000L, recursive = true))
        assertFalse(SyncListingPolicy.shouldUseIncremental(count50, t0 + 1_000L, recursive = true))
        assertEquals(
            SyncListingFallbackReason.MAX_INCREMENTAL_REPORTS_REACHED,
            SyncListingPolicy.evaluateIncremental(count50, t0 + 1_000L, recursive = true).fallbackReason,
        )

        // Token age exactly 7d is stale; 1 ms before is fresh (last full recent).
        val now = t0 + 8L * day
        val oldToken = state.copy(
            lastFullReconcileAtMs = now - 1_000L,
            tokenUpdatedAtMs = now - week,
        )
        assertEquals(
            SyncListingFallbackReason.TOKEN_AGE_EXCEEDED,
            SyncListingPolicy.evaluateIncremental(oldToken, now, recursive = true).fallbackReason,
        )
        val almostOldToken = oldToken.copy(tokenUpdatedAtMs = now - week + 1L)
        assertTrue(SyncListingPolicy.evaluateIncremental(almostOldToken, now, recursive = true).useIncremental)

        // Clock rollback is fail-safe; negative now is rejected as rollback.
        assertEquals(
            SyncListingFallbackReason.CLOCK_ROLLBACK,
            SyncListingPolicy.evaluateIncremental(state, t0 - 1L, recursive = true).fallbackReason,
        )
        assertEquals(
            SyncListingFallbackReason.CLOCK_ROLLBACK,
            SyncListingPolicy.evaluateIncremental(state, -1L, recursive = true).fallbackReason,
        )
        val tokenAhead = state.copy(
            lastFullReconcileAtMs = t0,
            tokenUpdatedAtMs = t0 + 5_000L,
        )
        assertEquals(
            SyncListingFallbackReason.CLOCK_ROLLBACK,
            SyncListingPolicy.evaluateIncremental(tokenAhead, t0 + 1_000L, recursive = true).fallbackReason,
        )

        // Missing/invalid state, identity/sync-level mismatch.
        assertFalse(SyncListingPolicy.shouldUseIncremental(null, t0, recursive = true))
        assertEquals(
            SyncListingFallbackReason.NO_STATE,
            SyncListingPolicy.evaluateIncremental(null, t0, recursive = true).fallbackReason,
        )
        assertEquals(
            SyncListingFallbackReason.MISSING_TOKEN,
            SyncListingPolicy.evaluateIncremental(state.copy(syncToken = "bad"), t0 + 1L, recursive = true).fallbackReason,
        )
        assertEquals(
            SyncListingFallbackReason.INVALID_STATE,
            SyncListingPolicy.evaluateIncremental(state.copy(syncLevel = "2"), t0 + 1L, recursive = true).fallbackReason,
        )
        assertEquals(
            SyncListingFallbackReason.IDENTITY_MISMATCH,
            SyncListingPolicy.evaluateIncremental(
                state,
                t0 + 1L,
                recursive = true,
                expectedIdentity = identity(profileId = "other"),
            ).fallbackReason,
        )
        assertEquals(
            SyncListingFallbackReason.SYNC_LEVEL_MISMATCH,
            SyncListingPolicy.evaluateIncremental(state, t0 + 1L, recursive = false).fallbackReason,
        )
        val oneLevel = baseline(syncLevel = SyncLevel.ONE)
        assertTrue(SyncListingPolicy.shouldUseIncremental(oneLevel, t0 + 1L, recursive = false))
        assertFalse(SyncListingPolicy.shouldUseIncremental(oneLevel, t0 + 1L, recursive = true))
    }

    @Test
    fun policyHttpAndResponseFallbackClassificationDoesNotMaskAuthErrors() {
        val validTokenXml = "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>"
        val limitXml = "<D:error xmlns:D=\"DAV:\"><D:number-of-matches-within-limits/></D:error>"
        val otherXml = "<D:error xmlns:D=\"DAV:\"><D:other/></D:error>"

        assertEquals(
            SyncListingFallbackReason.TOKEN_EXPIRED,
            SyncListingPolicy.httpFallbackReason(403, validTokenXml),
        )
        assertNull(SyncListingPolicy.httpFallbackReason(403, otherXml))
        assertNull(SyncListingPolicy.httpFallbackReason(403, null))
        assertNull(SyncListingPolicy.httpFallbackReason(403, "not xml"))
        assertNull(SyncListingPolicy.httpFallbackReason(401, validTokenXml))

        assertEquals(
            SyncListingFallbackReason.LIMIT_EXCEEDED,
            SyncListingPolicy.httpFallbackReason(507, limitXml),
        )
        assertNull(SyncListingPolicy.httpFallbackReason(507, otherXml))
        assertNull(SyncListingPolicy.httpFallbackReason(507, null))

        for (status in listOf(400, 405, 409, 415, 422, 501)) {
            assertEquals(
                "status=$status",
                SyncListingFallbackReason.UNSUPPORTED_PROTOCOL,
                SyncListingPolicy.httpFallbackReason(status),
            )
        }
        for (status in listOf(404, 429, 500, 502, 503, 504, 207, 200)) {
            assertNull("status=$status", SyncListingPolicy.httpFallbackReason(status))
        }

        val ok = response()
        assertNull(SyncListingPolicy.responseFallbackReason(ok))
        assertEquals(
            SyncListingFallbackReason.RESPONSE_REQUIRES_FALLBACK,
            SyncListingPolicy.responseFallbackReason(
                response(error = SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "bad")),
            ),
        )
        assertEquals(
            SyncListingFallbackReason.TRUNCATED,
            SyncListingPolicy.responseFallbackReason(response(truncated = true)),
        )
        assertFalse(SyncListingPolicy.needsRemovalConfirmation(ok))
        assertTrue(SyncListingPolicy.needsRemovalConfirmation(response(removed = listOf(removed("x")))))
        assertEquals(SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN, com.webdavsync.sync.SyncCollection.classifyHttpError(403, validTokenXml))
    }

    // ---------------------------------------------------------------------
    // Bounds, scale and fuzz
    // ---------------------------------------------------------------------

    @Test
    fun largeSnapshotIsDeterministicBoundedAndFast() {
        val entries = ArrayList<SyncListingEntry>()
        entries += dir("dir-000")
        for (d in 0 until 50) {
            val dirName = "dir-${d.toString().padStart(3, '0')}"
            if (d > 0) entries += dir(dirName)
            for (f in 0 until 199) {
                entries += file(
                    "$dirName/f-${f.toString().padStart(3, '0')}.bin",
                    size = (f + 1).toLong() * 17L,
                    etag = "\"etag-$d-$f\"",
                )
            }
        }
        // 50 dirs + 50*199 files = 10,000 entries.
        assertEquals(10_000, entries.size)
        val started = System.nanoTime()
        val state = baseline(entries = entries)
        assertEquals(10_000, state.entries.size)
        val encoded = requireNotNull(SyncListingCodec.encode(state))
        val decoded = SyncListingCodec.decode(encoded)
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)
        assertEquals(encoded, SyncListingCodec.encode(decoded.state))

        val updates = List(20) { i ->
            changed(
                "dir-${i.toString().padStart(3, '0')}/f-000.bin",
                size = 1000L + i,
                etag = "\"updated-$i\"",
            )
        }
        val merged = apply(state, response(token = token1, changed = updates), nowMs = t0 + 1_000L)
        assertTrue(merged.ok)
        val next = requireNotNull(merged.state)
        assertEquals(10_000, next.entries.size)
        assertEquals(1000L, next.entries.first { it.relativePath == "dir-000/f-000.bin" }.size)
        val repeated = apply(state, response(token = token1, changed = updates), nowMs = t0 + 1_000L)
        assertEquals(next, repeated.state)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("large snapshot operations took ${elapsedMs}ms", elapsedMs < 4_000L)
    }

    @Test
    fun fuzzCorruptJsonAndResponsesNeverThrowUnexpectedly() {
        val random = Random(0x5EED_2027L)
        val validState = baseline()
        val validJson = requireNotNull(SyncListingCodec.encode(validState))
        val alphabet = "{}[]\",:\\/0123456789abcdefABCDEFghijklmnopqrstuvwxyz \n\t_.-<>#%"

        fun randomString(max: Int = 64): String {
            val len = random.nextInt(max + 1)
            val sb = StringBuilder(len)
            repeat(len) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
            return sb.toString()
        }

        repeat(150) { iteration ->
            try {
                // Mutated/corrupt JSON must yield a structured result, never throw.
                val variant = when (iteration % 5) {
                    0 -> randomString(120)
                    1 -> validJson.substring(0, random.nextInt(validJson.length + 1))
                    2 -> {
                        val start = random.nextInt(validJson.length)
                        val end = minOf(validJson.length, start + random.nextInt(8) + 1)
                        validJson.replaceRange(start, end, randomString(8))
                    }
                    3 -> "{\"stateVersion\":${random.nextInt(5)}," + randomString(80)
                    else -> "{\"\"\"\":[[[[\"${randomString(10)}"
                }
                val decoded = SyncListingCodec.decode(variant)
                if (decoded is SyncListingDecodeResult.Ok) {
                    assertNull(validateSyncListingState(decoded.state))
                    assertNotNull(SyncListingCodec.encode(decoded.state))
                }
                validateSyncListingState(
                    validState.copy(
                        syncToken = randomString(20),
                        syncLevel = randomString(4),
                        incrementalReportsSinceFull = random.nextInt(10) - 2,
                        entries = listOf(
                            SyncListingEntry(
                                relativePath = randomString(20),
                                isCollection = random.nextBoolean(),
                                size = random.nextLong(),
                                etag = if (random.nextBoolean()) randomString(10) else null,
                            ),
                        ),
                    ),
                )

                val changedList = List(random.nextInt(4)) {
                    SyncCollectionEntry(
                        href = "$requestPath/${randomString(8)}",
                        relativePath = randomString(16),
                        size = random.nextLong(),
                        isCollection = random.nextBoolean(),
                        etag = if (random.nextBoolean()) randomString(8) else null,
                        lastModifiedEpochMs = if (random.nextBoolean()) random.nextLong() else null,
                        propsUnavailable = random.nextInt(10) == 0,
                    )
                }
                val removedList = List(random.nextInt(3)) {
                    SyncCollectionRemoved("$requestPath/${randomString(8)}", randomString(16))
                }
                val resp = SyncCollectionResponse(
                    syncToken = if (random.nextBoolean()) randomString(30) else null,
                    syncTokenPresent = random.nextBoolean(),
                    changed = changedList,
                    removed = removedList,
                    truncated = random.nextInt(5) == 0,
                    error = if (random.nextInt(8) == 0) {
                        SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "fuzz")
                    } else null,
                )
                val result = apply(
                    validState,
                    resp,
                    nowMs = t0 + random.nextInt(100_000),
                    limits = SyncListingLimits(
                        maxEntries = 16,
                        maxPathChars = 32,
                        maxHrefChars = 64,
                        maxPages = 4,
                    ),
                )
                if (result.ok) {
                    assertTrue(result.commitAllowed)
                    assertNotNull(result.state)
                } else {
                    assertFalse(result.commitAllowed)
                    assertNull(result.state)
                }
                result.state?.let { assertNull(validateSyncListingState(it)) }
                val decision = SyncListingPolicy.evaluateIncremental(
                    validState,
                    t0 + random.nextInt(100_000),
                    recursive = random.nextBoolean(),
                )
                if (decision.useIncremental) {
                    assertNull(decision.fallbackReason)
                    assertFalse(decision.requiresFullReconcile)
                } else {
                    assertNotNull(decision.fallbackReason)
                    assertTrue(decision.requiresFullReconcile)
                }
                SyncListingPolicy.responseFallbackReason(
                    resp,
                    SyncListingLimits(maxEntries = 16, maxTokenChars = 20),
                )

                // Paging edge fuzz: repeated/cyclic/invalid/empty tokens and mixed pages.
                val pagingPages = List(random.nextInt(6)) {
                    val tokenChoice = when (random.nextInt(6)) {
                        0 -> token0
                        1 -> token1
                        2 -> token2
                        3 -> "https://dav.example.test/sync/$iteration-${random.nextInt(4)}"
                        4 -> null
                        else -> randomString(12)
                    }
                    SyncCollectionResponse(
                        syncToken = tokenChoice,
                        syncTokenPresent = tokenChoice != null && random.nextBoolean(),
                        changed = List(random.nextInt(3)) {
                            SyncCollectionEntry(
                                href = if (random.nextInt(6) == 0) "bad\u0000href" else "$requestPath/x",
                                relativePath = when (random.nextInt(5)) {
                                    0 -> ""
                                    1 -> "sub/a.txt"
                                    2 -> "a b/é😀"
                                    else -> randomString(10)
                                },
                                size = random.nextLong(),
                                isCollection = random.nextBoolean(),
                                etag = if (random.nextBoolean()) randomString(8) else null,
                                lastModifiedEpochMs = random.nextLong(),
                                propsUnavailable = random.nextInt(8) == 0,
                            )
                        },
                        removed = List(random.nextInt(2)) {
                            SyncCollectionRemoved(
                                "$requestPath/r",
                                if (random.nextBoolean()) "sub/a.txt" else randomString(8),
                            )
                        },
                        truncated = random.nextBoolean(),
                        error = if (random.nextInt(12) == 0) {
                            SyncCollectionError(SyncCollectionErrorCode.MALFORMED_XML, "fuzz")
                        } else null,
                    )
                }
                val pagingResult = applyIncrementalPages(
                    validState,
                    pagingPages,
                    SyncListingMergeContext(
                        nowMs = t0 + random.nextInt(100_000),
                        requestPath = requestPath,
                        limits = SyncListingLimits(
                            maxEntries = 16,
                            maxPathChars = 32,
                            maxHrefChars = 64,
                            maxPages = 4,
                        ),
                    ),
                )
                if (pagingResult.ok) {
                    assertTrue(pagingResult.commitAllowed)
                    assertNotNull(pagingResult.state)
                    assertNull(validateSyncListingState(pagingResult.state!!))
                } else {
                    assertFalse(pagingResult.commitAllowed)
                    assertNull(pagingResult.state)
                }

                // Identity edge atoms and clearing never throw.
                val randomId = validState.identity.copy(
                    ruleId = randomString(5),
                    profileId = randomString(5),
                    remoteRoot = randomString(5),
                    accountBindingHash = if (random.nextBoolean()) "0".repeat(64) else randomString(10),
                )
                val cleared = clearIfIdentityChanged(validState, randomId)
                if (cleared != null) assertEquals(validState, cleared)
            } catch (e: Throwable) {
                fail("fuzz iteration $iteration threw ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    @Test
    fun tightLimitsAreEnforcedAndNeverSilentlyTruncate() {
        val entries = listOf(dir("d"), file("d/a"), file("d/b"), file("d/c"))
        val tooMany = baselineFromFullListing(
            identity(),
            entries,
            token0,
            t0,
            limits = SyncListingLimits(maxEntries = 3),
        )
        assertFallback(tooMany, SyncListingErrorCode.TOO_MANY_ENTRIES)
        val tooManyFiles = baselineFromFullListing(
            identity(),
            entries,
            token0,
            t0,
            limits = SyncListingLimits(maxFiles = 2),
        )
        assertFallback(tooManyFiles, SyncListingErrorCode.TOO_MANY_ENTRIES)
        // maxDepth=2 allows directories through depth 2 and a file at depth 3,
        // but rejects a directory at depth 3 / file at depth 4.
        val tooDeep = baselineFromFullListing(
            identity(),
            listOf(dir("a"), dir("a/b"), dir("a/b/c")),
            token0,
            t0,
            limits = SyncListingLimits(maxDepth = 2),
        )
        assertFallback(tooDeep, SyncListingErrorCode.INVALID_PATH)
        val good = baseline()
        assertNull(SyncListingCodec.encode(good, SyncListingLimits(maxPathChars = 2)))
        val longPathChanged = changed("sub/" + "x".repeat(20), size = 1L)
        val result = apply(
            good,
            response(token = token1, changed = listOf(longPathChanged)),
            limits = SyncListingLimits(maxPathChars = 10),
        )
        assertFallback(result, SyncListingErrorCode.INVALID_PATH)
    }

    @Test
    fun resultAndErrorMessagesAreStaticNeverEchoUntrustedInput() {
        val secretToken = "https://dav.example.test/sync/secret-token-value"
        val secretPath = "../secret-path-value"
        val pathResult = apply(
            baseline(),
            response(token = token1, changed = listOf(changed(secretPath))),
        )
        assertFalse(pathResult.ok)
        val pathMessage = requireNotNull(pathResult.error).message
        assertFalse(pathMessage.contains("secret-path-value"))
        assertEquals(SyncListingErrorCode.INVALID_PATH, pathResult.error?.code)
        val tokenResult = apply(
            baseline(),
            response(token = secretToken + " bad", changed = listOf(changed("ok.txt"))),
        )
        assertFalse(tokenResult.ok)
        assertFalse(requireNotNull(tokenResult.error).message.contains("secret-token-value"))
        assertEquals(SyncListingErrorCode.INVALID_SYNC_TOKEN, tokenResult.error?.code)
        val error = SyncListingError(SyncListingErrorCode.REMOVAL_CONFIRMATION_REQUIRED)
        assertEquals(SyncListingErrorCode.REMOVAL_CONFIRMATION_REQUIRED.defaultMessage, error.message)
    }

    // ---------------------------------------------------------------------
    // P2 consolidation: projection parity, policy, clocks, paging, depth/date
    // ---------------------------------------------------------------------

    @Test
    fun malformedChecksumFilesCountsNonCollectionFilesOnlyForProjectionParity() {
        val dirMalformed = SyncListingEntry(
            relativePath = "dir",
            isCollection = true,
            size = -1L,
            checksumMalformed = true,
        )
        val dirOnly = baseline(entries = listOf(dirMalformed))
        assertEquals(0, dirOnly.toRemoteListingView().malformedChecksumFiles)

        val fileOnly = baseline(entries = listOf(file("a.bin", malformed = true)))
        assertEquals(1, fileOnly.toRemoteListingView().malformedChecksumFiles)

        val mixed = baseline(
            entries = listOf(
                dirMalformed,
                file("dir/a.bin", malformed = true),
                file("dir/b.bin", malformed = false),
                file("c.bin", malformed = true),
            ),
        )
        val view = mixed.toRemoteListingView()
        assertEquals(2, view.malformedChecksumFiles)
        assertEquals(3, view.files.size)
        assertEquals(mapOf("" to "", "dir" to "dir"), view.remoteDirs)

        // Incremental directory checksumMalformed does not inflate the file notice count.
        val incremental = apply(
            baseline(entries = listOf(dir("d"))),
            response(
                token = token1,
                changed = listOf(
                    changed("d", isCollection = true, size = -1L, etag = null, modified = null, raw = null, malformed = true),
                    changed("d/f.bin", size = 3L, malformed = true),
                ),
            ),
        )
        assertTrue(incremental.ok)
        assertEquals(1, requireNotNull(incremental.state).toRemoteListingView().malformedChecksumFiles)
    }

    @Test
    fun responseFallbackReasonMapsMissingInvalidTokenPropsAndEntryCaps() {
        val ok = response()
        assertNull(SyncListingPolicy.responseFallbackReason(ok))

        val missingAbsent = response(token = null, tokenPresent = false)
        assertEquals(
            SyncListingFallbackReason.MISSING_TOKEN,
            SyncListingPolicy.responseFallbackReason(missingAbsent),
        )
        assertEquals(
            SyncListingFallbackReason.MISSING_TOKEN,
            SyncListingPolicy.responseFallbackReason(response(token = null, tokenPresent = true)),
        )
        assertEquals(
            SyncListingFallbackReason.MISSING_TOKEN,
            SyncListingPolicy.responseFallbackReason(response(token = "", tokenPresent = true)),
        )
        assertEquals(
            SyncListingFallbackReason.MISSING_TOKEN,
            SyncListingPolicy.responseFallbackReason(response(token = token1, tokenPresent = false)),
        )

        val invalid = response(token = "not a valid token", tokenPresent = true)
        assertEquals(
            SyncListingFallbackReason.INVALID_TOKEN,
            SyncListingPolicy.responseFallbackReason(invalid),
        )
        assertEquals(
            SyncListingFallbackReason.INVALID_TOKEN,
            SyncListingPolicy.responseFallbackReason(response(token = token1 + "#frag")),
        )
        assertEquals(
            SyncListingFallbackReason.INVALID_TOKEN,
            SyncListingPolicy.responseFallbackReason(response(token = "   ", tokenPresent = true)),
        )
        assertEquals(
            SyncListingFallbackReason.INVALID_TOKEN,
            SyncListingPolicy.responseFallbackReason(
                response(token = token1),
                SyncListingLimits(maxTokenChars = 5),
            ),
        )

        val propsUnavailable = response(
            changed = listOf(
                changed("sub/a.txt", propsUnavailable = true, size = -1L, etag = null, modified = null, raw = null),
            ),
        )
        assertEquals(
            SyncListingFallbackReason.PROPS_UNAVAILABLE,
            SyncListingPolicy.responseFallbackReason(propsUnavailable),
        )
        // Truncation is classified before token/entry validation, matching prepareResponse.
        assertEquals(
            SyncListingFallbackReason.TRUNCATED,
            SyncListingPolicy.responseFallbackReason(response(token = null, tokenPresent = false, truncated = true)),
        )
        assertEquals(
            SyncListingFallbackReason.TRUNCATED,
            SyncListingPolicy.responseFallbackReason(propsUnavailable.copy(truncated = true)),
        )
        assertEquals(
            SyncListingFallbackReason.LIMIT_EXCEEDED,
            SyncListingPolicy.responseFallbackReason(
                response(changed = listOf(changed("a.txt"), changed("b.txt"))),
                SyncListingLimits(maxEntries = 1),
            ),
        )

        // Parity with applyIncremental errors for the same classified conditions.
        val start = baseline()
        assertFallback(apply(start, missingAbsent), SyncListingErrorCode.MISSING_SYNC_TOKEN)
        assertFallback(apply(start, invalid), SyncListingErrorCode.INVALID_SYNC_TOKEN)
        assertFallback(apply(start, propsUnavailable), SyncListingErrorCode.PROPS_UNAVAILABLE)
        assertFallback(
            apply(
                start,
                response(changed = listOf(changed("a.txt"), changed("b.txt"))),
                limits = SyncListingLimits(maxEntries = 1),
            ),
            SyncListingErrorCode.TOO_MANY_ENTRIES,
        )
    }

    @Test
    fun fullReconcileAndRemovalConfirmationRejectClockRollbackAndIdentityMismatch() {
        val previous = baseline(entries = listOf(file("keep.txt"))).copy(
            incrementalReportsSinceFull = 3,
            tokenUpdatedAtMs = t0 + 10_000L,
        )
        val listing = listOf(file("keep.txt"), file("new.txt"))

        // nowMs before tokenUpdatedAtMs fails closed.
        val rollbackToken = finishFullReconcile(
            previous = previous,
            fullListing = listing,
            syncToken = token2,
            nowMs = t0 + 5_000L,
            expectedIdentity = identity(),
        )
        assertFallback(rollbackToken, SyncListingErrorCode.CLOCK_ROLLBACK)

        // nowMs before lastFullReconcileAtMs also fails closed.
        val lastFullAhead = previous.copy(
            lastFullReconcileAtMs = t0 + 20_000L,
            tokenUpdatedAtMs = t0,
        )
        val rollbackFull = finishFullReconcile(
            previous = lastFullAhead,
            fullListing = listing,
            syncToken = token2,
            nowMs = t0 + 10_000L,
        )
        assertFallback(rollbackFull, SyncListingErrorCode.CLOCK_ROLLBACK)

        val negative = finishFullReconcile(previous, listing, token2, -1L)
        assertFallback(negative, SyncListingErrorCode.INVALID_TIMESTAMP)

        val mismatch = finishFullReconcile(
            previous = previous,
            fullListing = listing,
            syncToken = token2,
            nowMs = t0 + 10_000L,
            expectedIdentity = identity(profileId = "profile-2"),
        )
        assertFallback(mismatch, SyncListingErrorCode.IDENTITY_MISMATCH)

        val exactBoundary = finishFullReconcile(
            previous = previous,
            fullListing = listing,
            syncToken = token2,
            nowMs = t0 + 10_000L,
            expectedIdentity = identity(),
        )
        assertTrue(exactBoundary.ok)

        val confirmRollback = confirmRemovalsWithFullListing(
            previous = previous,
            fullListing = emptyList(),
            syncToken = token2,
            nowMs = t0 + 5_000L,
        )
        assertFallback(confirmRollback, SyncListingErrorCode.CLOCK_ROLLBACK)
        val confirmMismatch = confirmRemovalsWithFullListing(
            previous = previous,
            fullListing = emptyList(),
            syncToken = token2,
            nowMs = t0 + 10_000L,
            expectedIdentity = identity(profileId = "profile-2"),
        )
        assertFallback(confirmMismatch, SyncListingErrorCode.IDENTITY_MISMATCH)
        val confirmOk = confirmRemovalsWithFullListing(
            previous = previous,
            fullListing = listOf(file("keep.txt")),
            syncToken = token2,
            nowMs = t0 + 10_000L,
            expectedIdentity = identity(),
        )
        assertTrue(confirmOk.ok)
        assertEquals(0, requireNotNull(confirmOk.state).incrementalReportsSinceFull)
    }

    @Test
    fun pagerDetectsAllTokenCyclesAndAlignsCompleteEqualTokenNoOp() {
        val start = baseline()
        fun newPager() = (
            beginIncrementalPaging(
                start,
                SyncListingMergeContext(nowMs = t0 + 1_000L, requestPath = requestPath),
            ) as SyncListingPagingStart.Ready
            ).pager

        // Complete single-page equal-token empty replay is NO_OP, like applyIncremental.
        val emptyNoOp = newPager().addPage(response(token = token0)) as SyncListingPagingStep.Completed
        assertTrue(emptyNoOp.result.ok)
        assertEquals(SyncListingOutcome.NO_OP, emptyNoOp.result.outcome)
        assertTrue(emptyNoOp.result.idempotentNoOp)
        assertTrue(emptyNoOp.result.commitAllowed)
        assertEquals(start, emptyNoOp.result.state)

        val unchangedEntry = changed(
            "sub/a.txt",
            size = 5L,
            etag = "\"etag-1\"",
            modified = t0 - 10_000L,
            raw = "Mon, 01 Jan 2024 00:00:00 GMT",
        )
        val unchangedNoOp = newPager()
            .addPage(response(token = token0, changed = listOf(unchangedEntry))) as SyncListingPagingStep.Completed
        assertEquals(SyncListingOutcome.NO_OP, unchangedNoOp.result.outcome)
        assertEquals(start, unchangedNoOp.result.state)

        // Complete equal-token differing entries/removals are TOKEN_NOT_ADVANCED.
        val differing = newPager().addPage(
            response(token = token0, changed = listOf(changed("sub/a.txt", size = 99L))),
        ) as SyncListingPagingStep.Completed
        assertFallback(differing.result, SyncListingErrorCode.TOKEN_NOT_ADVANCED)
        val equalRemoved = newPager().addPage(
            response(token = token0, removed = listOf(removed("sub/a.txt"))),
        ) as SyncListingPagingStep.Completed
        assertFallback(equalRemoved.result, SyncListingErrorCode.TOKEN_NOT_ADVANCED)

        // Truncated first page repeating the base token is partial no-progress.
        val baseTruncated = newPager().addPage(
            response(token = token0, changed = listOf(changed("p1.txt")), truncated = true),
        ) as SyncListingPagingStep.Completed
        assertFallback(baseTruncated.result, SyncListingErrorCode.PAGING_NO_PROGRESS)

        // Non-consecutive cycle t1 -> t2 -> t1 fails fast (not MAX_PAGES/LIMIT_EXCEEDED).
        val p1 = newPager().addPage(
            response(token = token1, changed = listOf(changed("p1.txt")), truncated = true),
        ) as SyncListingPagingStep.NeedMore
        assertEquals(setOf(token0, token1), p1.pager.visitedTokens)
        val p2 = p1.pager.addPage(
            response(token = token2, changed = listOf(changed("p2.txt")), truncated = true),
        ) as SyncListingPagingStep.NeedMore
        assertEquals(setOf(token0, token1, token2), p2.pager.visitedTokens)
        val cycle = p2.pager.addPage(
            response(token = token1, changed = listOf(changed("p3.txt")), truncated = true),
        ) as SyncListingPagingStep.Completed
        assertFallback(cycle.result, SyncListingErrorCode.PAGING_NO_PROGRESS)

        // Returning to the base token on a trailing complete page is a cycle too.
        val backToBase = p2.pager.addPage(
            response(token = token0, changed = listOf(changed("p3.txt"))),
        ) as SyncListingPagingStep.Completed
        assertFallback(backToBase.result, SyncListingErrorCode.PAGING_NO_PROGRESS)

        // Trailing pages after a complete page are ignored by the list driver.
        val p1b = response(token = token1, changed = listOf(changed("p1.txt")), truncated = true)
        val p2b = response(token = token2, changed = listOf(changed("p2.txt")))
        val p3b = response(token = token3, changed = listOf(changed("p3.txt")))
        val trailing = applyIncrementalPages(
            start,
            listOf(p1b, p2b, p3b),
            requestPath = requestPath,
            nowMs = t0 + 1_000L,
        )
        assertTrue(trailing.ok)
        val trailingState = requireNotNull(trailing.state)
        assertEquals(token2, trailingState.syncToken)
        assertEquals(
            listOf("p1.txt", "p2.txt", "sub", "sub/a.txt"),
            trailingState.entries.map { it.relativePath },
        )
        assertFalse(trailingState.entries.any { it.relativePath == "p3.txt" })

        // List driver also fails fast on cycles.
        val cycleViaList = applyIncrementalPages(
            start,
            listOf(
                response(token = token1, changed = listOf(changed("a.txt")), truncated = true),
                response(token = token2, changed = listOf(changed("b.txt")), truncated = true),
                response(token = token1, changed = listOf(changed("c.txt")), truncated = true),
            ),
            requestPath = requestPath,
            nowMs = t0 + 1_000L,
        )
        assertFallback(cycleViaList, SyncListingErrorCode.PAGING_NO_PROGRESS)
    }

    @Test
    fun defaultMaxPagesIsHundredAndVisitedTokensStayBounded() {
        assertEquals(100, SyncListingLimits.MAX_PAGES)
        val limits = SyncListingLimits()
        assertEquals(100, limits.maxPages)
        val start = baseline()
        var pager = (
            beginIncrementalPaging(
                start,
                SyncListingMergeContext(nowMs = t0 + 1_000L, requestPath = requestPath),
            ) as SyncListingPagingStart.Ready
            ).pager
        for (i in 1..100) {
            val step = pager.addPage(
                response(
                    token = "https://dav.example.test/sync/page-$i",
                    changed = emptyList(),
                    truncated = true,
                ),
            )
            assertTrue("page $i: $step", step is SyncListingPagingStep.NeedMore)
            pager = (step as SyncListingPagingStep.NeedMore).pager
            assertEquals(i + 1, pager.visitedTokens.size)
        }
        assertEquals(100, pager.pageCount)
        assertEquals(101, pager.visitedTokens.size)
        assertEquals(setOf(token0), pager.visitedTokens.intersect(setOf(token0)))
        val overCap = pager.addPage(
            response(token = "https://dav.example.test/sync/page-101", truncated = true),
        ) as SyncListingPagingStep.Completed
        assertFallback(overCap.result, SyncListingErrorCode.LIMIT_EXCEEDED)
    }

    @Test
    fun limitsClampedTightensNegativeAndOversizeValues() {
        val tightened = SyncListingLimits(
            maxEntries = -5,
            maxFiles = 0,
            maxPathChars = -1,
            maxHrefChars = -2,
            maxEtagChars = 0,
            maxLastModifiedRawChars = -3,
            maxTokenChars = 0,
            maxEncodedBytes = -1,
            maxDepth = 0,
            maxPages = -1,
            maxJsonDepth = 0,
        ).clamped()
        assertEquals(1, tightened.maxEntries)
        assertEquals(1, tightened.maxFiles)
        assertEquals(1, tightened.maxPathChars)
        assertEquals(1, tightened.maxHrefChars)
        assertEquals(1, tightened.maxEtagChars)
        assertEquals(1, tightened.maxLastModifiedRawChars)
        assertEquals(1, tightened.maxTokenChars)
        assertEquals(1, tightened.maxEncodedBytes)
        assertEquals(1, tightened.maxDepth)
        assertEquals(1, tightened.maxPages)
        assertEquals(1, tightened.maxJsonDepth)

        val capped = SyncListingLimits(
            maxEntries = Int.MAX_VALUE,
            maxFiles = Int.MAX_VALUE,
            maxPathChars = Int.MAX_VALUE,
            maxHrefChars = Int.MAX_VALUE,
            maxEtagChars = Int.MAX_VALUE,
            maxLastModifiedRawChars = Int.MAX_VALUE,
            maxTokenChars = Int.MAX_VALUE,
            maxEncodedBytes = Int.MAX_VALUE,
            maxDepth = Int.MAX_VALUE,
            maxPages = Int.MAX_VALUE,
            maxJsonDepth = Int.MAX_VALUE,
        ).clamped()
        assertEquals(SyncListingLimits.MAX_ENTRIES, capped.maxEntries)
        assertEquals(SyncListingLimits.MAX_FILES, capped.maxFiles)
        assertEquals(SyncListingLimits.MAX_PATH_CHARS, capped.maxPathChars)
        assertEquals(SyncListingLimits.MAX_HREF_CHARS, capped.maxHrefChars)
        assertEquals(SyncListingLimits.MAX_ETAG_CHARS, capped.maxEtagChars)
        assertEquals(SyncListingLimits.MAX_LAST_MODIFIED_RAW_CHARS, capped.maxLastModifiedRawChars)
        assertEquals(SyncCollection.MAX_SYNC_TOKEN_CHARS, capped.maxTokenChars)
        assertEquals(SyncListingLimits.MAX_ENCODED_BYTES, capped.maxEncodedBytes)
        assertEquals(SyncListingLimits.MAX_DEPTH, capped.maxDepth)
        assertEquals(SyncListingLimits.MAX_PAGES, capped.maxPages)
        assertEquals(SyncListingLimits.MAX_JSON_DEPTH, capped.maxJsonDepth)

        // Negative limits clamp up to 1 instead of crashing or silently disabling caps.
        val start = baseline()
        val capStart = beginIncrementalPaging(
            start,
            SyncListingMergeContext(
                nowMs = t0 + 1_000L,
                requestPath = requestPath,
                limits = SyncListingLimits(maxPages = -5),
            ),
        ) as SyncListingPagingStart.Ready
        val first = capStart.pager.addPage(
            response(token = token1, changed = listOf(changed("a.txt")), truncated = true),
        )
        assertTrue(first is SyncListingPagingStep.NeedMore)
        val second = (first as SyncListingPagingStep.NeedMore).pager.addPage(
            response(token = token2, changed = listOf(changed("b.txt"))),
        ) as SyncListingPagingStep.Completed
        assertFallback(second.result, SyncListingErrorCode.LIMIT_EXCEEDED)

        val twoEntries = listOf(dir("d"), file("d/a.txt"))
        assertFallback(
            baselineFromFullListing(
                identity(),
                twoEntries,
                token0,
                t0,
                limits = SyncListingLimits(maxEntries = -1, maxFiles = -1),
            ),
            SyncListingErrorCode.TOO_MANY_ENTRIES,
        )
    }

    @Test
    fun entryCapBoundaryMatchesEngineLimits() {
        assertEquals(100_000, SyncListingLimits.MAX_ENTRIES)
        assertEquals(100_000, SyncListingLimits.MAX_FILES)
        val one = dir("d")
        val tooMany = List(SyncListingLimits.MAX_ENTRIES + 1) { one }
        val state = baseline().copy(entries = tooMany)
        assertEquals(
            SyncListingErrorCode.TOO_MANY_ENTRIES,
            validateSyncListingState(state)?.code,
        )
        assertFallback(
            baselineFromFullListing(identity(), tooMany, token0, t0),
            SyncListingErrorCode.TOO_MANY_ENTRIES,
        )
    }

    @Test
    fun depthBoundaryMatchesEngineDirectoryAndFileRules() {
        // Engine allows directories through depth 32 and a file one level deeper (33).
        val dirs = (1..32).map { depth ->
            (1..depth).joinToString("/") { "d$it" }
        }
        val dirs32 = dirs.map { dir(it) }
        val dir32 = dirs.last()
        val file33 = "$dir32/f.txt"
        val state = baseline(entries = dirs32 + file(file33))
        assertTrue(state.entries.any { it.relativePath == file33 })
        assertTrue(validateSyncListingState(state) == null)
        val decoded = SyncListingCodec.decode(requireNotNull(SyncListingCodec.encode(state)))
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)

        val dir33 = "$dir32/d33"
        assertFallback(
            baselineFromFullListing(identity(), dirs32 + dir(dir33), token0, t0),
            SyncListingErrorCode.INVALID_PATH,
        )
        val file34 = "$dir33/f.txt"
        assertFallback(
            baselineFromFullListing(identity(), dirs32 + file(file34), token0, t0),
            SyncListingErrorCode.INVALID_PATH,
        )

        // Incremental parity at the same boundaries.
        val fileUpdate = apply(
            state,
            response(token = token1, changed = listOf(changed(file33, size = 9L))),
            nowMs = t0 + 1_000L,
        )
        assertTrue(fileUpdate.ok)

        val dirTooDeep = apply(
            state,
            response(
                token = token1,
                changed = listOf(
                    changed(
                        dir33,
                        isCollection = true,
                        size = -1L,
                        etag = null,
                        modified = null,
                        raw = null,
                    ),
                ),
            ),
            nowMs = t0 + 1_000L,
        )
        assertFallback(dirTooDeep, SyncListingErrorCode.INVALID_PATH)
        val fileTooDeep = apply(
            state,
            response(token = token1, changed = listOf(changed(file34, size = 1L))),
            nowMs = t0 + 1_000L,
        )
        assertFallback(fileTooDeep, SyncListingErrorCode.INVALID_PATH)

        // Tightened maxDepth=2 still allows dirs<=2 and a file at depth 3.
        val shallow = baselineFromFullListing(
            identity(),
            listOf(dir("a"), dir("a/b"), file("a/b/c")),
            token0,
            t0,
            limits = SyncListingLimits(maxDepth = 2),
        )
        assertTrue(shallow.ok)
        assertFallback(
            baselineFromFullListing(
                identity(),
                listOf(dir("a"), dir("a/b"), dir("a/b/c")),
                token0,
                t0,
                limits = SyncListingLimits(maxDepth = 2),
            ),
            SyncListingErrorCode.INVALID_PATH,
        )
        assertFallback(
            baselineFromFullListing(
                identity(),
                listOf(dir("a"), dir("a/b"), file("a/b/c/d")),
                token0,
                t0,
                limits = SyncListingLimits(maxDepth = 2),
            ),
            SyncListingErrorCode.INVALID_PATH,
        )
    }

    @Test
    fun pre1970HttpDatesAreAcceptedConsistentWithParseHttpDate() {
        val raw = "Wed, 31 Dec 1969 23:59:59 GMT"
        val parsed = PropfindParser.parseHttpDate(raw)
        assertEquals(-1000L, parsed)
        val state = baseline(entries = listOf(file("old.txt", modified = parsed, raw = raw)))
        assertEquals(-1000L, state.entries.single().lastModifiedEpochMs)
        assertEquals(raw, state.entries.single().lastModifiedRaw)
        val decoded = SyncListingCodec.decode(requireNotNull(SyncListingCodec.encode(state)))
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)
        assertEquals(-1000L, state.toRemoteListingView().files.single().lastModifiedMs)

        val incremental = apply(
            baseline(),
            response(
                token = token1,
                changed = listOf(
                    changed(
                        "old.txt",
                        modified = parsed,
                        raw = raw,
                    ),
                ),
            ),
        )
        assertTrue(incremental.ok)
        val updated = requireNotNull(incremental.state)
        assertEquals(-1000L, updated.entries.first { it.relativePath == "old.txt" }.lastModifiedEpochMs)

        // Negative epoch without a raw date is accepted as parser output can omit raw only when null;
        // malformed raw remains rejected.
        assertTrue(validateSyncListingState(baseline(entries = listOf(file("neg.txt", modified = -5L, raw = null)))) == null)
        assertFalse(
            validateSyncListingState(baseline().copy(entries = listOf(file("bad.txt", modified = -5L, raw = "bad\u0000raw")))) == null,
        )
    }

    @Test
    fun codecRoundTripsUnicodeQuotedAndEscapedPathsAndRejectsControlsAndSurrogates() {
        val unicodeEntries = listOf(
            dir("café"),
            dir("café/東京"),
            file("café/東京/emoji-😀.txt", etag = "\"étag-✓\""),
            file("quote \"double\" 'single' #%.txt"),
        )
        val state = baseline(entries = unicodeEntries)
        val encoded = requireNotNull(SyncListingCodec.encode(state))
        assertTrue(encoded.contains("\\\""))
        val decoded = SyncListingCodec.decode(encoded)
        assertTrue(decoded is SyncListingDecodeResult.Ok)
        assertEquals(state, (decoded as SyncListingDecodeResult.Ok).state)

        // Fully escaped Unicode/surrogate JSON decodes to the same state.
        val escaped = encoded
            .replace("café", "caf\\u00e9")
            .replace("東京", "\\u6771\\u4eac")
            .replace("😀", "\\uD83D\\uDE00")
            .replace("✓", "\\u2713")
        val decodedEscaped = SyncListingCodec.decode(escaped)
        assertTrue(decodedEscaped is SyncListingDecodeResult.Ok)
        assertEquals(state, (decodedEscaped as SyncListingDecodeResult.Ok).state)

        val simple = baseline(entries = listOf(file("a.txt")))
        val simpleJson = requireNotNull(SyncListingCodec.encode(simple))
        fun withPathJson(jsonQuotedPath: String): SyncListingDecodeResult =
            SyncListingCodec.decode(simpleJson.replace("\"a.txt\"", jsonQuotedPath))

        val nul = withPathJson("\"bad\\u0000name\"") as SyncListingDecodeResult.Failure
        assertEquals(SyncListingErrorCode.INVALID_PATH, nul.error.code)
        val newline = withPathJson("\"bad\\nname\"") as SyncListingDecodeResult.Failure
        assertEquals(SyncListingErrorCode.INVALID_PATH, newline.error.code)
        val loneHigh = withPathJson("\"bad\\uD800name\"") as SyncListingDecodeResult.Failure
        assertEquals(SyncListingErrorCode.INVALID_JSON, loneHigh.error.code)
        val loneLow = withPathJson("\"bad\\uDC00name\"") as SyncListingDecodeResult.Failure
        assertEquals(SyncListingErrorCode.INVALID_JSON, loneLow.error.code)
        val paired = withPathJson("\"bad\\uD83D\\uDE00name\"")
        assertTrue(paired is SyncListingDecodeResult.Ok)
        assertEquals("bad😀name", (paired as SyncListingDecodeResult.Ok).state.entries.single().relativePath)

        // Programmatic unpaired surrogate paths/etags/raw dates are rejected too.
        assertFalse(
            validateSyncListingState(state.copy(entries = state.entries + file("bad\uD800name"))) == null,
        )
        assertFalse(
            validateSyncListingState(state.copy(entries = state.entries + file("x", etag = "bad\uDC00"))) == null,
        )
        assertFalse(
            validateSyncListingState(state.copy(entries = state.entries + file("x", raw = "bad\uD800"))) == null,
        )
    }

    @Test
    fun mergeContextOptionalGuardsAndTrustBoundariesAreExplicit() {
        val alice = baseline(id = identity(accountBinding = "alice"))
        assertSame(alice, clearIfIdentityChanged(alice, identity(accountBinding = "alice")))
        assertNull(clearIfIdentityChanged(alice, identity(accountBinding = "bob")))

        val start = baseline()
        val good = response(token = token1, changed = listOf(changed("x.txt", size = 1L)))
        // Optional guards omitted => checks skip; S5 adapter must always pass them.
        assertTrue(apply(start, good).ok)
        // Explicit wrong optional guards fail closed.
        assertFallback(
            apply(start, good, expectedIdentity = identity(accountBinding = "alice")),
            SyncListingErrorCode.IDENTITY_MISMATCH,
        )
        assertFallback(
            apply(start, good, originValue = "https://other.test:8443"),
            SyncListingErrorCode.ORIGIN_MISMATCH,
        )
        assertFallback(apply(start, good, syncLevel = SyncLevel.ONE), SyncListingErrorCode.SYNC_LEVEL_MISMATCH)
        // expectedRequestToken is compared to the stored state token, not the response token.
        assertFallback(
            apply(start, good, expectedRequestToken = token1),
            SyncListingErrorCode.TOKEN_MISMATCH,
        )
        assertTrue(apply(start, good, expectedRequestToken = token0).ok)

        // requestPath is syntax-only (not root-bound) and response href is not
        // cross-checked against requestPath/relativePath; S1 parser owns that.
        val differentHref = changed(
            "sub/a.txt",
            size = 5L,
            etag = "\"etag-1\"",
            modified = t0 - 10_000L,
            raw = "Mon, 01 Jan 2024 00:00:00 GMT",
        ).copy(href = "/unrelated/name")
        assertTrue(
            apply(
                start,
                response(token = token1, changed = listOf(differentHref)),
                path = "/other/root",
            ).ok,
        )

        // Empty-token initial REPORT still requires initialSync=true and is never a baseline.
        assertFallback(
            apply(
                start,
                response(token = null, tokenPresent = false, changed = listOf(changed("z.txt"))),
                initialSync = true,
            ),
            SyncListingErrorCode.MISSING_SYNC_TOKEN,
        )
    }
}
