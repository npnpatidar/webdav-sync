package com.webdavsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.StateCodec
import com.webdavsync.data.Store
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncStore
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.ImportOptions
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncListingBinding
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingDecodeResult
import com.webdavsync.sync.SyncListingEntry
import com.webdavsync.sync.SyncListingIdentity
import com.webdavsync.sync.SyncListingLimits
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.SyncListingStoreCodec
import com.webdavsync.sync.SyncListingStoreLimits
import com.webdavsync.sync.baselineFromFullListing
import com.webdavsync.sync.toConfigState
import com.webdavsync.ui.ConfigArchiveUi
import com.webdavsync.ui.SecurityUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * DAV-02 S3: device-local sync listing state persistence, strict bounded
 * StateCodec roundtrip, Store identity/account rechecks, atomic
 * records+listing commit, clear hooks, ConfigArchive/debug/log exclusion.
 */
class SyncListingPersistenceTest {
    private val now = 1_700_000_000_000L
    private val token0 = "https://sync.example/token/0"
    private val token1 = "https://sync.example/token/1"
    private val token2 = "https://sync.example/token/2"

    private class StoreFixture : AutoCloseable {
        val dir: File = Files.createTempDirectory("wds-store-listing").toFile()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(dir, "webdav_sync_listing_test.preferences_pb") },
        )
        val store = Store(dataStore, true)
        val listingKey = stringPreferencesKey("sync_listing_states_json")

        override fun close() {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun profile(
        id: String = "p1",
        baseUrl: String = "https://dav.example.com/dav",
        username: String = "me",
    ) = ServerProfile(id, "Home $id", baseUrl, username, "pw")

    private fun rule(
        id: String = "r1",
        profileId: String = "p1",
        tree: String = "content://tree/primary%3ATest",
        remotePath: String = "sync",
        mode: SyncMode = SyncMode.TWO_WAY,
        includeHidden: Boolean = false,
        passphrase: String = "",
    ) = FolderRule(
        id = id,
        profileId = profileId,
        name = "Rule $id",
        localTreeUri = tree,
        localLabel = "Test",
        remotePath = remotePath,
        mode = mode,
        includeHidden = includeHidden,
        encryptionEnabled = passphrase.isNotEmpty(),
        encryptedPassphrase = passphrase,
    )

    private fun identity(rule: FolderRule, profile: ServerProfile): SyncListingIdentity =
        requireNotNull(SyncListingBinding.identityFor(rule, profile)) {
            "test identity binding failed"
        }

    private fun entry(
        path: String,
        size: Long = 5L,
        etag: String = "\"e-$path\"",
    ) = SyncListingEntry(
        relativePath = path,
        isCollection = false,
        size = size,
        etag = etag,
        lastModifiedEpochMs = now - 1_000L,
        lastModifiedRaw = "Mon, 01 Jan 2024 00:00:00 GMT",
    )

    private fun withParentCollections(entries: List<SyncListingEntry>): List<SyncListingEntry> {
        val byPath = LinkedHashMap<String, SyncListingEntry>()
        for (entry in entries) {
            val parts = entry.relativePath.split('/')
            for (i in 1 until parts.size) {
                val dir = parts.take(i).joinToString("/")
                byPath.putIfAbsent(
                    dir,
                    SyncListingEntry(relativePath = dir, isCollection = true, size = -1L),
                )
            }
            byPath[entry.relativePath] = entry
        }
        return byPath.values.sortedBy { it.relativePath }
    }

    private fun state(
        rule: FolderRule = rule(),
        profile: ServerProfile = profile(),
        token: String = token0,
        nowMs: Long = now,
        entries: List<SyncListingEntry> = listOf(entry("a.txt")),
    ): SyncListingState {
        val result = baselineFromFullListing(
            identity = identity(rule, profile),
            fullListing = withParentCollections(entries),
            syncToken = token,
            nowMs = nowMs,
            syncLevel = SyncLevel.INFINITE,
        )
        require(result.commitAllowed) { "baseline failed: ${result.error}" }
        return requireNotNull(result.state)
    }

    private fun encoded(
        rule: FolderRule = rule(),
        profile: ServerProfile = profile(),
        token: String = token0,
        nowMs: Long = now,
        entries: List<SyncListingEntry> = listOf(entry("a.txt")),
    ): String = requireNotNull(
        SyncListingCodec.encode(state(rule, profile, token, nowMs, entries)),
    )

    private fun record(
        ruleId: String = "r1",
        path: String = "a.txt",
        at: Long = now,
    ) = SyncedFileRecord(
        localUri = "content://doc/$ruleId/$path",
        ruleId = ruleId,
        relativePath = path,
        syncedAtEpochMs = at,
        direction = "UPLOAD",
        localSize = 5L,
        remoteSize = 5L,
    )

    private fun rawOuter(states: Map<String, String>): String {
        if (states.isEmpty()) return "{}"
        return states.keys.sorted().joinToString(",", "{", "}") { ruleId ->
            JsonPrimitive(ruleId).toString() + ":" + JsonPrimitive(states.getValue(ruleId)).toString()
        }
    }

    private fun outerQuotedBytes(value: String): Int =
        JsonPrimitive(value).toString().toByteArray(Charsets.UTF_8).size

    private fun directStateEncoded(
        rule: FolderRule,
        profile: ServerProfile,
        token: String,
        nowMs: Long,
        entries: List<SyncListingEntry>,
    ): String {
        val state = SyncListingState(
            stateVersion = SyncListingState.CURRENT_VERSION,
            identity = identity(rule, profile),
            syncToken = token,
            syncLevel = SyncLevel.INFINITE.value,
            entries = entries.sortedBy { it.relativePath },
            lastFullReconcileAtMs = nowMs,
            incrementalReportsSinceFull = 0,
            tokenUpdatedAtMs = nowMs,
        )
        return requireNotNull(SyncListingCodec.encode(state))
    }

    // ---- StateCodec / codec ------------------------------------------------

    @Test
    fun stateCodecRoundTripsCanonicalStatesDeterministicallyAndDefaultsLegacy() {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val r2 = rule("r2", "p1", remotePath = "sync2", mode = SyncMode.UPLOAD_ONLY)
        val state1 = state(r1, p1, token0, now, listOf(entry("a.txt"), entry("docs/b.txt")))
        val state2 = state(r2, p1, token1, now + 5, listOf(entry("c d.txt")))
        val enc1 = requireNotNull(SyncListingCodec.encode(state1))
        val enc2 = requireNotNull(SyncListingCodec.encode(state2))

        val mapA = linkedMapOf("r2" to enc2, "r1" to enc1)
        val rawA = StateCodec.encodeSyncListingStates(mapA)
        val mapB = linkedMapOf("r1" to enc1, "r2" to enc2)
        val rawB = StateCodec.encodeSyncListingStates(mapB)
        assertEquals("deterministic sorted-key output", rawA, rawB)
        val rawObj = Json.parseToJsonElement(rawA).jsonObject
        assertEquals(listOf("r1", "r2"), rawObj.keys.toList())
        assertEquals(enc1, rawObj.getValue("r1").let { (it as JsonPrimitive).content })
        assertEquals(enc2, rawObj.getValue("r2").let { (it as JsonPrimitive).content })

        val decoded = StateCodec.decodeSyncListingStates(rawA)
        assertTrue(decoded.ok)
        assertEquals(enc1, decoded.value["r1"])
        assertEquals(enc2, decoded.value["r2"])
        assertEquals(rawA, StateCodec.encodeSyncListingStates(decoded.value))
        val typed = SyncListingStoreCodec.decode(rawA)
        assertTrue(typed.ok)
        assertEquals(state1, (SyncListingCodec.decode(typed.states["r1"]) as SyncListingDecodeResult.Ok).state)

        // Legacy missing/empty map.
        assertTrue(StateCodec.decodeSyncListingStates(null).ok)
        assertTrue(StateCodec.decodeSyncListingStates(null).value.isEmpty())
        assertTrue(StateCodec.decodeSyncListingStates("{}").ok)
        assertTrue(StateCodec.decodeSyncListingStates("{}").value.isEmpty())
        assertEquals("{}", StateCodec.encodeSyncListingStates(emptyMap()))

        // Unknown inner fields are tolerated and normalized away deterministically.
        val withUnknown = rawA.replaceFirst(
            "\"stateVersion\":1",
            "\"stateVersion\":1,\"futureField\":true",
        )
        val decodedUnknown = StateCodec.decodeSyncListingStates(withUnknown)
        assertTrue(decodedUnknown.ok)
        assertEquals(rawA, StateCodec.encodeSyncListingStates(decodedUnknown.value))

        // StateCodec does not invent data for default AppState/legacy JSON.
        assertTrue(AppState().syncListingStates.isEmpty())
        assertTrue(StateCodec.decodeSyncListingStates("[{\"r1\":\"x\"}]").let { !it.ok && it.value.isEmpty() })
    }

    @Test
    fun stateCodecRejectsCorruptOuterDuplicateUnknownVersionAndKeepsOtherValidRules() {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val r2 = rule("r2", "p1", remotePath = "sync2")
        val enc1 = encoded(r1, p1, token0)
        val enc2 = encoded(r2, p1, token1)
        val valid = StateCodec.encodeSyncListingStates(mapOf("r1" to enc1, "r2" to enc2))

        fun outerWith(ruleId: String, value: String): String {
            val obj = Json.parseToJsonElement(valid).jsonObject.toMutableMap()
            obj[ruleId] = JsonPrimitive(value)
            return JsonObject(obj).toString()
        }

        // Corrupt per-rule entry is dropped while the valid sibling survives; ok=false.
        val badEntry = outerWith("r1", "{not-json")
        val decodedBad = StateCodec.decodeSyncListingStates(badEntry)
        assertFalse(decodedBad.ok)
        assertEquals(setOf("r2"), decodedBad.value.keys)
        assertEquals(enc2, decodedBad.value["r2"])
        assertEquals(setOf("r1"), SyncListingStoreCodec.decode(badEntry).droppedRuleIds)

        // Key/identity mismatch is dropped.
        val keyMismatch = outerWith("r1", enc2)
        val decodedMismatch = StateCodec.decodeSyncListingStates(keyMismatch)
        assertFalse(decodedMismatch.ok)
        assertEquals(setOf("r2"), decodedMismatch.value.keys)

        // Unknown schema version drops only that rule.
        val futureVersion = outerWith("r1", enc1.replace("\"stateVersion\":1", "\"stateVersion\":2"))
        val decodedFuture = StateCodec.decodeSyncListingStates(futureVersion)
        assertFalse(decodedFuture.ok)
        assertEquals(setOf("r2"), decodedFuture.value.keys)

        // Inner duplicate key / malformed state drops only that rule.
        val innerDuplicate = outerWith("r1", enc1.replaceFirst("{", "{\"stateVersion\":1,"))
        val decodedInnerDup = StateCodec.decodeSyncListingStates(innerDuplicate)
        assertFalse(decodedInnerDup.ok)
        assertEquals(setOf("r2"), decodedInnerDup.value.keys)

        // Outer corrupt shapes fail closed entirely.
        for (corrupt in listOf(
            "",
            "   ",
            "{not-json",
            "[]",
            "null",
            "{\"r1\":123}",
            "{\"r1\":\"x\",\"r1\":\"y\"}",
            "{\"r1\":\"x\"}garbage",
        )) {
            val decoded = StateCodec.decodeSyncListingStates(corrupt)
            assertFalse("expected fail-closed for [$corrupt]", decoded.ok)
            assertTrue("expected empty for [$corrupt]", decoded.value.isEmpty())
        }

        // Outer global byte cap fails closed and preserves backup-worthy raw.
        val rawBytes = valid.toByteArray(Charsets.UTF_8).size
        val limited = SyncListingStoreLimits(maxTotalBytes = rawBytes - 1)
        val decodedOversize = StateCodec.decodeSyncListingStates(valid, limited)
        assertFalse(decodedOversize.ok)
        assertTrue(decodedOversize.value.isEmpty())

        // Too many states in one blob fails closed.
        val tooMany = SyncListingStoreLimits(maxStates = 1)
        val decodedTooMany = StateCodec.decodeSyncListingStates(valid, tooMany)
        assertFalse(decodedTooMany.ok)
        assertTrue(decodedTooMany.value.isEmpty())

        // Per-rule oversize with custom limits drops only that rule.
        val bigRule = rule("rBig", "p1", remotePath = "big")
        val bigEntries = (0 until 30).map { entry("dir/file-$it.txt", size = it + 1L) }
        val bigEnc = encoded(bigRule, p1, token0, entries = bigEntries)
        val smallEnc = encoded(rule("rSmall", "p1", remotePath = "small"), p1, token0, entries = emptyList())
        val mixed = StateCodec.encodeSyncListingStates(mapOf("rBig" to bigEnc, "rSmall" to smallEnc))
        val perStateLimit = smallEnc.length + 10
        assertTrue("fixture big state must exceed limit", bigEnc.length > perStateLimit)
        val custom = SyncListingStoreLimits(
            stateLimits = SyncListingLimits(maxEncodedBytes = perStateLimit),
        )
        val decodedPerState = StateCodec.decodeSyncListingStates(mixed, custom)
        assertFalse(decodedPerState.ok)
        assertEquals(setOf("rSmall"), decodedPerState.value.keys)
        assertEquals(smallEnc, decodedPerState.value["rSmall"])
    }

    @Test
    fun codecEnforcesPerRuleCountAndGlobalCapsDeterministicallyWithProtection() {
        val p1 = profile("p1")
        fun enc(id: String, tokenAt: Long): String =
            encoded(rule(id, "p1", remotePath = id), p1, token = "https://dav.example.com/$id", nowMs = tokenAt)
        val encOld = enc("rOld", 100L)
        val encMid = enc("rMid", 200L)
        val encNew = enc("rNew", 300L)
        val all = mapOf("rOld" to encOld, "rMid" to encMid, "rNew" to encNew)

        val full = SyncListingStoreCodec.encode(all)
        assertEquals(setOf("rMid", "rNew", "rOld"), full.states.keys)
        assertTrue(full.droppedRuleIds.isEmpty())

        val twoState = SyncListingStoreCodec.encode(mapOf("rMid" to encMid, "rNew" to encNew))
        val cap = twoState.raw.toByteArray(Charsets.UTF_8).size
        val trimmed = SyncListingStoreCodec.encode(
            all,
            SyncListingStoreLimits(maxTotalBytes = cap),
        )
        assertEquals(setOf("rMid", "rNew"), trimmed.states.keys)
        assertEquals(setOf("rOld"), trimmed.droppedRuleIds)
        assertTrue(trimmed.raw.toByteArray(Charsets.UTF_8).size <= cap)
        assertFalse(trimmed.states.containsKey("rOld"))

        // Protected rule receives priority even when its token timestamp is oldest.
        val protectedResult = SyncListingStoreCodec.encode(
            all,
            SyncListingStoreLimits(maxTotalBytes = cap),
            protectedRuleId = "rOld",
        )
        assertTrue("protected rule must be retained", "rOld" in protectedResult.states)
        assertTrue("newest other rule retained", "rNew" in protectedResult.states)
        assertEquals(setOf("rMid"), protectedResult.droppedRuleIds)
        assertTrue(protectedResult.raw.toByteArray(Charsets.UTF_8).size <= cap)

        // Max rule count keeps newest token timestamps deterministically.
        val one = SyncListingStoreCodec.encode(all, SyncListingStoreLimits(maxStates = 1))
        assertEquals(setOf("rNew"), one.states.keys)
        assertEquals(setOf("rMid", "rOld"), one.droppedRuleIds)

        // Equal tokenUpdatedAtMs ties evict by lexicographically largest rule id.
        val tieAll = mapOf(
            "rTieC" to enc("rTieC", 500L),
            "rTieA" to enc("rTieA", 500L),
            "rTieB" to enc("rTieB", 500L),
        )
        val tieTwo = SyncListingStoreCodec.encode(tieAll, SyncListingStoreLimits(maxStates = 2))
        assertEquals(setOf("rTieA", "rTieB"), tieTwo.states.keys)
        assertEquals(setOf("rTieC"), tieTwo.droppedRuleIds)
        val tieOne = SyncListingStoreCodec.encode(tieAll, SyncListingStoreLimits(maxStates = 1))
        assertEquals(setOf("rTieA"), tieOne.states.keys)
        assertEquals(setOf("rTieB", "rTieC"), tieOne.droppedRuleIds)

        // Per-rule oversize is dropped; the target must fit or Store rejects.
        val tinyPerRule = SyncListingStoreLimits(
            stateLimits = SyncListingLimits(maxEncodedBytes = encNew.length - 1),
        )
        val dropped = SyncListingStoreCodec.encode(all, tinyPerRule, protectedRuleId = "rNew")
        assertTrue(dropped.states.isEmpty())
        assertTrue("rNew" in dropped.droppedRuleIds)

        // Invalid values dropped; empty map deterministic.
        val invalid = SyncListingStoreCodec.encode(mapOf("r1" to "{bad", "rNew" to encNew))
        assertEquals(setOf("rNew"), invalid.states.keys)
        assertEquals(setOf("r1"), invalid.droppedRuleIds)
        assertEquals("{}", SyncListingStoreCodec.encode(emptyMap()).raw)

        // Hard default bounds are documented and finite.
        assertEquals(8 * 1024 * 1024, SyncListingStoreLimits.MAX_PER_STATE_BYTES)
        assertTrue(SyncListingStoreLimits.MAX_TOTAL_BYTES in (8 * 1024 * 1024)..(32 * 1024 * 1024))
        assertTrue(SyncListingStoreLimits.MAX_STATES in 1..1_000)
        assertEquals(SyncListingLimits.MAX_ENCODED_BYTES, SyncListingStoreLimits.MAX_PER_STATE_BYTES)
    }

    @Test
    fun stateCodecOuterHandlesUnicodeAndRejectsControlSurrogatesAndUtf8Overflow() {
        val p1 = profile("p1")
        val unicodeRuleId = "r-é-日本-😀"
        val unicodeRule = rule(unicodeRuleId, "p1", remotePath = "sync1")
        val unicodeState = state(unicodeRule, p1, token0)
        val unicodeEnc = requireNotNull(SyncListingCodec.encode(unicodeState))
        val rawUnicode = rawOuter(mapOf(unicodeRuleId to unicodeEnc))
        val decodedUnicode = SyncListingStoreCodec.decode(rawUnicode)
        assertTrue(decodedUnicode.ok)
        assertEquals(unicodeEnc, decodedUnicode.states[unicodeRuleId])

        // UTF-8 byte boundary uses bytes (not UTF-16 chars) for multibyte raw.
        val rawBytes = rawUnicode.toByteArray(Charsets.UTF_8).size
        assertTrue("fixture needs multibyte UTF-8", rawBytes > rawUnicode.length)
        val charLimited = SyncListingStoreCodec.decode(
            rawUnicode,
            SyncListingStoreLimits(maxTotalBytes = rawUnicode.length),
        )
        assertFalse(charLimited.ok)
        assertTrue(charLimited.states.isEmpty())
        val underByteLimit = SyncListingStoreCodec.decode(
            rawUnicode,
            SyncListingStoreLimits(maxTotalBytes = rawBytes - 1),
        )
        assertFalse(underByteLimit.ok)
        assertTrue(underByteLimit.states.isEmpty())
        val exactByteLimit = SyncListingStoreCodec.decode(
            rawUnicode,
            SyncListingStoreLimits(maxTotalBytes = rawBytes),
        )
        assertTrue(exactByteLimit.ok)
        assertEquals(unicodeEnc, exactByteLimit.states[unicodeRuleId])

        // Outer raw control characters (unescaped or trailing NUL) fail closed.
        for (bad in listOf(
            rawUnicode + "\u0000",
            "{\"r\u0001\":${JsonPrimitive(unicodeEnc)}}",
            "{\"r\n\":${JsonPrimitive(unicodeEnc)}}",
            "{\"r\t\":${JsonPrimitive(unicodeEnc)}}",
        )) {
            val result = SyncListingStoreCodec.decode(bad)
            assertFalse("expected fail-closed control raw", result.ok)
            assertTrue("expected empty control raw", result.states.isEmpty())
        }

        // Unpaired surrogates (literal or escaped) fail closed / are dropped.
        for (bad in listOf(
            "{\"r\uD800\":${JsonPrimitive(unicodeEnc)}}",
            "{\"\uDC00r\":${JsonPrimitive(unicodeEnc)}}",
            "{\"$unicodeRuleId\":\"a\uD800\"}",
        )) {
            val result = SyncListingStoreCodec.decode(bad)
            assertFalse("expected fail-closed surrogate raw", result.ok)
            assertTrue("expected empty surrogate raw", result.states.isEmpty())
        }
        val escapedLone = SyncListingStoreCodec.decode(
            "{\"r\\ud800\":${JsonPrimitive(unicodeEnc)}}",
        )
        assertFalse(escapedLone.ok)
        assertTrue(escapedLone.states.isEmpty())
    }

    @Test
    fun stateCodecEnforcesExactStateCountAndTotalByteCaps() {
        val p1 = profile("p1")
        val rules = (0 until 1001).map { i ->
            val id = "r" + i.toString().padStart(4, '0')
            rule(id, "p1", remotePath = id)
        }
        val states = LinkedHashMap<String, String>()
        rules.forEachIndexed { i, r ->
            states[r.id] = encoded(
                r,
                p1,
                token = "https://sync.example/token/${r.id}",
                nowMs = now + i,
                entries = emptyList(),
            )
        }
        val exact1000 = states.filterKeys { it != rules.last().id }
        val encoded1000 = SyncListingStoreCodec.encode(exact1000)
        assertTrue(encoded1000.droppedRuleIds.isEmpty())
        assertEquals(1000, encoded1000.states.size)
        assertTrue(encoded1000.raw.toByteArray(Charsets.UTF_8).size <= SyncListingStoreLimits.MAX_TOTAL_BYTES)
        val decoded1000 = SyncListingStoreCodec.decode(encoded1000.raw)
        assertTrue(decoded1000.ok)
        assertEquals(1000, decoded1000.states.size)
        assertEquals(1000, decoded1000.tokenUpdatedAtMsByRule.size)

        // 1001th state evicted on encode; raw outer with 1001 keys fails closed.
        val encoded1001 = SyncListingStoreCodec.encode(states)
        assertEquals(1000, encoded1001.states.size)
        assertEquals(setOf(rules.first().id), encoded1001.droppedRuleIds)
        val decoded1001 = SyncListingStoreCodec.decode(rawOuter(states))
        assertFalse(decoded1001.ok)
        assertTrue(decoded1001.states.isEmpty())

        // Exact 16 MiB outer cap: three valid states whose canonical outer
        // fragments sum to exactly MAX_TOTAL_BYTES; one trailing byte over fails.
        val ruleIds = listOf("r0", "r1", "r2")
        fun makeEntries(count: Int, lastPathLen: Int): List<SyncListingEntry> {
            val list = ArrayList<SyncListingEntry>(count)
            for (i in 0 until count - 1) {
                list += SyncListingEntry(
                    relativePath = "f" + i.toString().padStart(5, '0') + ".txt",
                    isCollection = false,
                    size = 1L,
                )
            }
            if (count > 0) {
                list += SyncListingEntry(
                    relativePath = "z" + "x".repeat(lastPathLen - 5) + ".txt",
                    isCollection = false,
                    size = 1L,
                )
            }
            return list
        }
        fun stateWithContribution(
            r: FolderRule,
            token: String,
            nowMs: Long,
            targetContribution: Int,
        ): String {
            val c0 = outerQuotedBytes(directStateEncoded(r, p1, token, nowMs, emptyList()))
            val c1 = outerQuotedBytes(
                directStateEncoded(r, p1, token, nowMs, makeEntries(1, 10)),
            )
            val c2 = outerQuotedBytes(
                directStateEncoded(r, p1, token, nowMs, makeEntries(2, 10)),
            )
            val firstEntry = c1 - c0
            val perAdditional = c2 - c1
            assertTrue("entry contribution must be positive", firstEntry > 0 && perAdditional > 0)
            val extra = maxOf(0, (targetContribution - c0 - firstEntry) / perAdditional)
            val n = 1 + extra
            val base = c0 + firstEntry + extra * perAdditional
            val delta = targetContribution - base
            assertTrue("delta in padding range: $delta", delta >= 0 && delta < perAdditional)
            val lastLen = 10 + delta
            assertTrue(lastLen <= SyncListingLimits.MAX_PATH_CHARS)
            val inner = directStateEncoded(r, p1, token, nowMs, makeEntries(n, lastLen))
            assertEquals(targetContribution, outerQuotedBytes(inner))
            return inner
        }
        val fixedOuterBytes = 2 + (ruleIds.size - 1) +
            ruleIds.sumOf { JsonPrimitive(it).toString().toByteArray(Charsets.UTF_8).size + 1 }
        val remaining = SyncListingStoreLimits.MAX_TOTAL_BYTES - fixedOuterBytes
        val perState = remaining / ruleIds.size
        val exactCapStates = LinkedHashMap<String, String>()
        ruleIds.forEachIndexed { idx, id ->
            val target = if (idx < ruleIds.size - 1) perState else remaining - perState * (ruleIds.size - 1)
            val r = rule(id, "p1", remotePath = "s$idx")
            exactCapStates[id] = stateWithContribution(
                r,
                "https://sync.example/token/$idx",
                now + idx,
                target,
            )
        }
        val exactRaw = rawOuter(exactCapStates)
        assertEquals(
            SyncListingStoreLimits.MAX_TOTAL_BYTES,
            exactRaw.toByteArray(Charsets.UTF_8).size,
        )
        val decodedExact = SyncListingStoreCodec.decode(exactRaw)
        assertTrue(decodedExact.ok)
        assertEquals(exactCapStates.keys, decodedExact.states.keys)
        assertEquals(exactCapStates, decodedExact.states)
        val overExact = SyncListingStoreCodec.decode(exactRaw + " ")
        assertFalse(overExact.ok)
        assertTrue(overExact.states.isEmpty())
        val encodedExact = SyncListingStoreCodec.encode(exactCapStates)
        assertTrue(encodedExact.droppedRuleIds.isEmpty())
        assertEquals(exactRaw, encodedExact.raw)
    }

    @Test
    fun stateCodecDecodeEnforcesCanonicalTotalCapAfterMinimalJsonExpansion() {
        val p1 = profile("p1")
        val minimalJson = Json {
            encodeDefaults = false
            explicitNulls = false
            allowStructuredMapKeys = false
        }
        val entries = (0 until 32_000).map { i ->
            SyncListingEntry(
                relativePath = "f" + i.toString(36) + ".txt",
                isCollection = false,
                size = 1L,
            )
        }
        val minimalStates = LinkedHashMap<String, String>()
        for (idx in 0 until 4) {
            val id = "r$idx"
            val r = rule(id, "p1", remotePath = "s$idx")
            val st = SyncListingState(
                stateVersion = SyncListingState.CURRENT_VERSION,
                identity = identity(r, p1),
                syncToken = "https://sync.example/token/$idx",
                syncLevel = SyncLevel.INFINITE.value,
                entries = entries,
                lastFullReconcileAtMs = now,
                incrementalReportsSinceFull = 0,
                tokenUpdatedAtMs = now + idx + 1,
            )
            val minimal = minimalJson.encodeToString(SyncListingState.serializer(), st)
            assertFalse("minimal JSON should omit defaults", minimal.contains("\"etag\""))
            val sample = SyncListingCodec.decode(minimal)
            assertTrue(sample is SyncListingDecodeResult.Ok)
            val canonical = requireNotNull(SyncListingCodec.encode((sample as SyncListingDecodeResult.Ok).state))
            assertTrue("canonical must expand minimal JSON", canonical.length > minimal.length)
            minimalStates[id] = minimal
        }
        val raw = rawOuter(minimalStates)
        val rawBytes = raw.toByteArray(Charsets.UTF_8).size
        assertTrue(
            "minimal outer must fit raw 16 MiB cap: $rawBytes",
            rawBytes <= SyncListingStoreLimits.MAX_TOTAL_BYTES,
        )
        val decoded = SyncListingStoreCodec.decode(raw)
        assertFalse("canonical expansion must be capped", decoded.ok)
        assertTrue(decoded.states.isNotEmpty())
        assertTrue(decoded.states.keys.contains("r3"))
        assertTrue(decoded.droppedRuleIds.isNotEmpty())
        assertTrue("r0" in decoded.droppedRuleIds)
        val canonicalRaw = rawOuter(decoded.states)
        assertTrue(
            "canonical map must stay within cap",
            canonicalRaw.toByteArray(Charsets.UTF_8).size <= SyncListingStoreLimits.MAX_TOTAL_BYTES,
        )
        for ((id, canonical) in decoded.states) {
            val st = (SyncListingCodec.decode(canonical) as SyncListingDecodeResult.Ok).state
            assertEquals(st.tokenUpdatedAtMs, decoded.tokenUpdatedAtMsByRule[id])
        }
    }

    @Test
    fun productionIdentityBindingIsDeterministicHashedAndChangesOnScope() {
        val p1 = profile(
            "p1",
            baseUrl = "https://DAV.Example.com/dav/secretpath",
            username = "secret-user",
        )
        val r1 = rule(
            "r1",
            "p1",
            tree = "content://tree/TopSecretTree",
            remotePath = "remote-root",
            mode = SyncMode.TWO_WAY,
            includeHidden = true,
        )
        val passphraseRule = r1.copy(
            encryptedPassphrase = "super-secret-passphrase-cipher",
            encryptionEnabled = true,
        )
        val id = identity(passphraseRule, p1)
        assertEquals(id, identity(passphraseRule, p1))
        assertTrue(id.identityFingerprint.matches(Regex("^[0-9a-f]{64}$")))
        val encodedState = encoded(passphraseRule, p1, token0)
        for (secret in listOf(
            "secret-user",
            "secretpath",
            "TopSecretTree",
            "super-secret-passphrase-cipher",
            "dav.example.com",
        )) {
            assertFalse("identity/state leaked [$secret]", encodedState.contains(secret, ignoreCase = true))
        }
        assertTrue(encodedState.contains("a.txt"))

        // Any scope/identity change changes the fingerprint.
        assertNotEquals(id, identity(passphraseRule.copy(mode = SyncMode.UPLOAD_ONLY), p1))
        assertNotEquals(id, identity(passphraseRule.copy(includeHidden = false), p1))
        assertNotEquals(id, identity(passphraseRule.copy(remotePath = "other"), p1))
        assertNotEquals(id, identity(passphraseRule.copy(localTreeUri = "content://tree/other"), p1))
        assertNotEquals(id, identity(passphraseRule.copy(encryptedPassphrase = "other"), p1))
        assertNotEquals(id, identity(passphraseRule, p1.copy(username = "other-user")))
        assertNotEquals(
            id,
            identity(passphraseRule, p1.copy(baseUrl = "https://dav.example.com/dav2/secretpath")),
        )
        assertNotEquals(id, identity(passphraseRule, p1.copy(baseUrl = "https://other.example.com/dav")))

        // Account path case is significant for listing identity/account key,
        // while scheme/host/default-port normalization still matches.
        val upperPath = p1.copy(baseUrl = "https://dav.example.com/DAV/secretpath")
        val lowerPath = p1.copy(baseUrl = "https://dav.example.com/dav/secretpath")
        assertNotEquals(identity(passphraseRule, p1), identity(passphraseRule, upperPath))
        assertNotEquals(identity(passphraseRule, upperPath), identity(passphraseRule, lowerPath))
        assertEquals(
            SyncListingBinding.accountOriginFor(upperPath),
            SyncListingBinding.accountOriginFor(lowerPath),
        )
        assertFalse(SyncListingBinding.sameListingAccount(upperPath, lowerPath))
        val hostCase = p1.copy(baseUrl = "https://DAV.EXAMPLE.COM:443/dav/secretpath")
        assertTrue(SyncListingBinding.sameListingAccount(p1, hostCase))
        assertEquals(identity(passphraseRule, p1), identity(passphraseRule, hostCase))

        // Missing/mismatched/invalid profile bindings return null (fail closed).
        assertNull(SyncListingBinding.identityFor(passphraseRule, null))
        assertNull(SyncListingBinding.identityFor(passphraseRule, p1.copy(id = "p2")))
        assertNull(SyncListingBinding.identityFor(passphraseRule, p1.copy(baseUrl = "ftp://host/dav")))
        assertEquals("https://dav.example.com:443", SyncListingBinding.accountOriginFor(p1))
        assertEquals(
            "http://host:8080",
            SyncListingBinding.accountOriginFor(p1.copy(baseUrl = "http://HOST:8080/dav")),
        )
    }

    // ---- Store persistence / commit / clear hooks ---------------------------

    @Test
    fun storePersistsRejectsLateWritesAndBacksUpCorruptPerRuleAndOuterState() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p1", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            val s1 = state(r1, p1, token0)
            val s2 = state(r2, p1, token1)
            val enc1 = requireNotNull(SyncListingCodec.encode(s1))
            val enc2 = requireNotNull(SyncListingCodec.encode(s2))
            val id1 = identity(r1, p1)
            val id2 = identity(r2, p1)

            assertTrue(f.store.saveSyncListingState("r1", id1, enc1))
            assertTrue(f.store.saveSyncListingState("r2", id2, enc2))
            assertEquals(s1, f.store.loadSyncListingState("r1"))
            assertEquals(s2, f.store.loadSyncListingState("r2"))
            assertEquals(setOf("r1", "r2"), f.store.loadSyncListingStates().keys)
            val app = f.store.load()
            assertEquals(StateCodec.encodeSyncListingStates(mapOf("r1" to enc1, "r2" to enc2)), StateCodec.encodeSyncListingStates(app.syncListingStates))
            assertTrue(app.corruptKeys.isEmpty())
            val flowState = f.store.stateFlow.first()
            assertEquals(app.syncListingStates, flowState.syncListingStates)
            val rawPersisted = f.dataStore.data.first()[f.listingKey]
            assertNotNull(rawPersisted)
            assertTrue(StateCodec.decodeSyncListingStates(rawPersisted).ok)

            // Late writes with wrong identity/key/malformed/corrupt state are rejected.
            assertFalse(f.store.saveSyncListingState("r1", id2, enc1))
            assertFalse(f.store.saveSyncListingState("r1", id1, enc2))
            assertFalse(f.store.saveSyncListingState("r1", id1, "{not-json"))
            assertFalse(f.store.saveSyncListingState("missing", id1, enc1))
            assertEquals(enc1, decodeStoredListingState(f.dataStore.data.first()[f.listingKey], "r1"))
            assertEquals(s2, f.store.loadSyncListingState("r2"))

            // Canonical non-canonical input (entries unsorted) is normalized.
            val unsorted = state(r1, p1, token2, now + 1, listOf(entry("z.txt"), entry("a.txt")))
            val unsortedJson = Json { encodeDefaults = true; explicitNulls = true }
            val unsortedEncoded = unsortedJson.encodeToString(SyncListingState.serializer(), unsorted)
            assertTrue(f.store.saveSyncListingState("r1", id1, unsortedEncoded))
            val canonicalExpected = requireNotNull(SyncListingCodec.encode(unsorted))
            assertEquals(canonicalExpected, decodeStoredListingState(f.dataStore.data.first()[f.listingKey], "r1"))

            // Per-rule corrupt entry: valid sibling preserved, corrupt key reported and backed up on next save.
            val rawNow = f.dataStore.data.first()[f.listingKey]!!
            val obj = Json.parseToJsonElement(rawNow).jsonObject.toMutableMap()
            obj["r1"] = JsonPrimitive("{bad-inner")
            val corruptPerRule = JsonObject(obj).toString()
            f.dataStore.edit { prefs -> prefs[f.listingKey] = corruptPerRule }
            val corruptState = f.store.load()
            assertTrue("sync listing states" in corruptState.corruptKeys)
            assertEquals(setOf("r2"), corruptState.syncListingStates.keys)
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(s2, f.store.loadSyncListingState("r2"))
            assertTrue(f.store.saveSyncListingState("r1", id1, enc1))
            assertEquals(corruptPerRule, f.store.corruptBackup("sync listing states"))
            assertEquals(s1, f.store.loadSyncListingState("r1"))
            assertTrue(f.store.load().corruptKeys.isEmpty())

            // Whole outer blob corrupt: fails closed, preserved by preserveCorruptBackups/corruptBackup and clear APIs.
            f.dataStore.edit { prefs ->
                prefs.remove(stringPreferencesKey("${f.listingKey.name}_corrupt_backup"))
                prefs[f.listingKey] = "{bad-outer"
            }
            val broken = f.store.load()
            assertTrue("sync listing states" in broken.corruptKeys)
            assertTrue(broken.syncListingStates.isEmpty())
            assertNull(f.store.loadSyncListingState("r1"))
            f.store.preserveCorruptBackups()
            assertEquals("{bad-outer", f.store.corruptBackup("sync listing states"))
            f.store.clearAllSyncListingStates()
            val cleared = f.store.load()
            assertTrue(cleared.syncListingStates.isEmpty())
            assertTrue(cleared.corruptKeys.isEmpty())
            assertEquals("{bad-outer", f.store.corruptBackup("sync listing states"))

            // clearSyncListingState removes one rule only and backs up corrupt raw.
            assertTrue(f.store.saveSyncListingState("r1", id1, enc1))
            assertTrue(f.store.saveSyncListingState("r2", id2, enc2))
            f.store.clearSyncListingState("r1")
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(s2, f.store.loadSyncListingState("r2"))
            f.dataStore.edit { prefs -> prefs[f.listingKey] = "{bad-clear-one" }
            f.store.clearSyncListingState("r1")
            assertEquals("{bad-clear-one", f.store.corruptBackup("sync listing states"))
            assertTrue(f.store.load().syncListingStates.isEmpty())
        }
    }

    @Test
    fun storeRejectsInjectedValidJsonStaleIdentityAndOrphanStatesOnLoad() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val staleState = state(r1.copy(remotePath = "old-remote"), p1, token0)
            val staleEnc = requireNotNull(SyncListingCodec.encode(staleState))
            val orphanRule = rule("ghost", "p1", remotePath = "ghost")
            val orphanEnc = encoded(orphanRule, p1, token0)
            val injected = StateCodec.encodeSyncListingStates(
                mapOf("r1" to staleEnc, "ghost" to orphanEnc),
            )
            f.dataStore.edit { prefs -> prefs[f.listingKey] = injected }
            // Outer/per-rule JSON is valid, so no corrupt key, but identity-bound
            // loads must reject both stale (key exists, identity differs) and
            // orphan (rule missing) entries.
            val loaded = f.store.load()
            assertTrue(loaded.corruptKeys.isEmpty())
            assertEquals(setOf("r1", "ghost"), loaded.syncListingStates.keys)
            assertNull(f.store.loadSyncListingState("r1"))
            assertNull(f.store.loadSyncListingState("ghost"))
            assertTrue(f.store.loadSyncListingStates().isEmpty())
            // A fresh current state write prunes the orphan and replaces stale.
            val current = state(r1, p1, token1)
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), requireNotNull(SyncListingCodec.encode(current))))
            assertEquals(current, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("r1"), f.store.loadSyncListingStates().keys)
        }
    }

    @Test
    fun storeRuleHooksClearOnlyAffectedRulesOnIdentityOrRecordResetButNotDisableOrRename() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val p2 = profile("p2", baseUrl = "https://two.example.com/dav", username = "me2")
            var r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            val r3 = rule("r3", "p1", tree = "content://tree/primary%3AThree", remotePath = "sync3")
            f.store.saveProfiles(listOf(p1, p2))
            f.store.saveRules(listOf(r1, r2, r3))
            f.store.saveSyncedFiles(listOf(record("r1"), record("r2"), record("r3")))

            suspend fun seedAll() {
                f.store.clearAllSyncListingStates()
                assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
                assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2), encoded(r2, p2, token0)))
                assertTrue(f.store.saveSyncListingState("r3", identity(r3, p1), encoded(r3, p1, token0)))
            }
            suspend fun storedRuleIds(): Set<String> = f.store.load().syncListingStates.keys

            seedAll()
            // Non-identity rename keeps state.
            r1 = r1.copy(name = "Renamed")
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1 else it }) to synced
            }
            assertEquals(setOf("r1", "r2", "r3"), storedRuleIds())

            // Disabling keeps state but rejects late save/commit writes.
            val disabled = r1.copy(enabled = false)
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") disabled else it }) to synced
            }
            assertEquals(setOf("r1", "r2", "r3"), storedRuleIds())
            val disabledOldIdentity = identity(disabled, p1)
            val oldState = f.store.loadSyncListingState("r1")
            assertNotNull(oldState)
            assertFalse(
                f.store.saveSyncListingState(
                    "r1", disabledOldIdentity, encoded(disabled, p1, token1),
                ),
            )
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", disabledOldIdentity, encoded(disabled, p1, token1), { it },
                ),
            )
            assertEquals(oldState, f.store.loadSyncListingState("r1"))
            // Re-enable keeps the state and accepts writes again.
            r1 = disabled.copy(enabled = true)
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1 else it }) to synced
            }
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token1)))

            // Mode/identity change clears only that rule; late write with old identity rejected.
            val oldIdentity = identity(r1, p1)
            val changed = r1.copy(mode = SyncMode.UPLOAD_ONLY)
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") changed else it }) to synced
            }
            assertEquals(setOf("r2", "r3"), storedRuleIds())
            assertFalse(f.store.saveSyncListingState("r1", oldIdentity, encoded(r1, p1, token1)))
            r1 = changed

            // Record reset for a rule clears only that rule's listing state.
            seedAll()
            f.store.updateRulesAndSynced { rules, synced, _ ->
                rules to synced.filterNot { it.ruleId == "r1" }
            }
            assertEquals(setOf("r2", "r3"), storedRuleIds())
            // Restore records (keeps remaining states) and seed again for delete check.
            f.store.saveSyncedFiles(listOf(record("r1"), record("r2"), record("r3")))
            seedAll()
            f.store.updateRulesAndSynced { rules, synced, _ ->
                rules.filterNot { it.id == "r1" } to synced.filterNot { it.ruleId == "r1" }
            }
            assertEquals(setOf("r2", "r3"), storedRuleIds())
            assertFalse(
                f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)),
            )
        }
    }

    @Test
    fun saveSyncedFilesClearsTransitionedRecordRulesButKeepsZeroRecordRules() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val rZero = rule("rZero", "p1", remotePath = "sync0")
            val rCleared = rule("rCleared", "p1", remotePath = "sync1")
            val rKept = rule("rKept", "p1", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(rZero, rCleared, rKept))
            f.store.saveSyncedFiles(listOf(record("rCleared"), record("rKept")))
            suspend fun seedAll() {
                f.store.clearAllSyncListingStates()
                assertTrue(f.store.saveSyncListingState("rZero", identity(rZero, p1), encoded(rZero, p1, token0)))
                assertTrue(
                    f.store.saveSyncListingState("rCleared", identity(rCleared, p1), encoded(rCleared, p1, token0)),
                )
                assertTrue(f.store.saveSyncListingState("rKept", identity(rKept, p1), encoded(rKept, p1, token0)))
            }
            suspend fun storedRuleIds(): Set<String> = f.store.load().syncListingStates.keys
            seedAll()

            // rCleared had records and now has none -> cleared. rZero never had
            // records (unchanged zero-record map) and rKept still has records.
            f.store.saveSyncedFiles(listOf(record("rKept")))
            assertEquals(setOf("rZero", "rKept"), storedRuleIds())

            // Explicit reset of all records clears rKept (transition) while the
            // zero-record rZero map remains unchanged and keeps its state.
            f.store.saveSyncedFiles(emptyList())
            assertEquals(setOf("rZero"), storedRuleIds())

            // Saving an unchanged record map keeps all existing states.
            f.store.saveSyncedFiles(listOf(record("rCleared"), record("rKept")))
            seedAll()
            f.store.saveSyncedFiles(listOf(record("rCleared"), record("rKept")))
            assertEquals(setOf("rZero", "rCleared", "rKept"), storedRuleIds())

            // Rule removal (rules collection no longer contains rZero) prunes
            // its state on the next saveSyncedFiles mutation as well.
            val rulesKey = stringPreferencesKey("rules_json")
            f.dataStore.edit { prefs ->
                prefs[rulesKey] = StateCodec.encodeRules(listOf(rCleared, rKept))
            }
            f.store.saveSyncedFiles(listOf(record("rCleared"), record("rKept")))
            assertEquals(setOf("rCleared", "rKept"), storedRuleIds())

            // Corrupt prior synced blob fails closed and clears listing states.
            f.dataStore.edit { prefs -> prefs[stringPreferencesKey("synced_json")] = "{bad-synced" }
            f.store.saveSyncedFiles(listOf(record("rCleared")))
            assertTrue(storedRuleIds().isEmpty())
            assertEquals("{bad-synced", f.store.corruptBackup("sync records"))
        }
    }

    @Test
    fun storeListingAccountComparisonIsPathCaseSensitiveAndClearsOnPathCaseChange() = runBlocking {
        StoreFixture().use { f ->
            var p1 = profile("p1", baseUrl = "https://dav.example.com/DAV")
            val p2 = profile("p2", baseUrl = "https://two.example.com/dav", username = "me2")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1, p2))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSyncedFiles(listOf(record("r1"), record("r2")))
            suspend fun seedAll() {
                f.store.clearAllSyncListingStates()
                assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
                assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2), encoded(r2, p2, token0)))
            }
            suspend fun storedRuleIds(): Set<String> = f.store.load().syncListingStates.keys
            seedAll()

            val lowerPath = p1.copy(baseUrl = "https://dav.example.com/dav")
            assertNotEquals(identity(r1, p1), identity(r1, lowerPath))
            assertFalse(SyncListingBinding.sameListingAccount(p1, lowerPath))
            assertEquals(SyncListingBinding.accountOriginFor(p1), SyncListingBinding.accountOriginFor(lowerPath))

            // updateProfiles path-case change clears only p1's rules.
            f.store.updateProfiles { profiles -> profiles.map { if (it.id == "p1") lowerPath else it } }
            assertEquals(setOf("r2"), storedRuleIds())
            assertEquals(setOf("r1", "r2"), f.store.load().syncedFiles.map { it.ruleId }.toSet())

            // saveProfile path-case change clears listing state but preserves records.
            p1 = lowerPath
            f.store.saveProfiles(listOf(p1, p2))
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
            val backUpper = p1.copy(baseUrl = "https://dav.example.com/DAV")
            f.store.saveProfile(backUpper, clearRecordsForProfile = false)
            assertEquals(setOf("r2"), storedRuleIds())
            assertEquals(setOf("r1", "r2"), f.store.load().syncedFiles.map { it.ruleId }.toSet())

            // saveProfiles path-case change clears p1's listings; unchanged p2 stays.
            p1 = backUpper
            f.store.saveProfiles(listOf(p1, p2))
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
            f.store.saveProfiles(listOf(p1.copy(baseUrl = "https://dav.example.com/Dav"), p2))
            assertEquals(setOf("r2"), storedRuleIds())

            // Host-case/default-port normalization still matches listing account.
            p1 = p1.copy(baseUrl = "https://dav.example.com/DAV")
            f.store.saveProfiles(listOf(p1, p2))
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
            val hostCase = p1.copy(baseUrl = "https://DAV.EXAMPLE.COM:443/DAV")
            assertTrue(SyncListingBinding.sameListingAccount(p1, hostCase))
            assertEquals(identity(r1, p1), identity(r1, hostCase))
            f.store.saveProfile(hostCase, clearRecordsForProfile = false)
            assertEquals(setOf("r1", "r2"), storedRuleIds())
        }
    }

    @Test
    fun storeProfileAndDirectCollectionSaveHooksClearOnlyAffectedRules() = runBlocking {
        StoreFixture().use { f ->
            var p1 = profile("p1")
            var p2 = profile("p2", baseUrl = "https://two.example.com/dav", username = "me2")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p2", tree = "content://tree/primary%3ATwo", remotePath = "sync2")
            val r3 = rule("r3", "p1", tree = "content://tree/primary%3AThree", remotePath = "sync3")
            f.store.saveProfiles(listOf(p1, p2))
            f.store.saveRules(listOf(r1, r2, r3))

            suspend fun seedAll() {
                f.store.clearAllSyncListingStates()
                assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
                assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2), encoded(r2, p2, token0)))
                assertTrue(f.store.saveSyncListingState("r3", identity(r3, p1), encoded(r3, p1, token0)))
            }
            suspend fun storedRuleIds(): Set<String> = f.store.load().syncListingStates.keys

            // Direct saveRules clear: identity change and removal cleared/pruned,
            // unchanged rename preserved, orphan keys pruned.
            seedAll()
            f.store.saveRules(listOf(r1.copy(remotePath = "changed"), r2.copy(name = "Still same")))
            assertEquals(setOf("r2"), storedRuleIds())
            // Restore rules for profile tests.
            f.store.saveRules(listOf(r1, r2, r3))
            seedAll()
            // Orphan key not backed by any rule is pruned on save/commit writes.
            f.dataStore.edit { prefs ->
                val cur = decodeStoredListingState(prefs[f.listingKey], "r1")
                val obj = Json.parseToJsonElement(prefs[f.listingKey]!!).jsonObject.toMutableMap()
                obj["ghost"] = JsonPrimitive(cur!!.replace("\"ruleId\":\"r1\"", "\"ruleId\":\"ghost\""))
                prefs[f.listingKey] = JsonObject(obj).toString()
            }
            // Corrupt/identity-mismatched ghost is dropped; saving r3 prunes keys not in fresh rules.
            assertTrue(f.store.saveSyncListingState("r3", identity(r3, p1), encoded(r3, p1, token1)))
            assertEquals(setOf("r1", "r2", "r3"), storedRuleIds())

            // saveProfiles account change clears only rules on that profile.
            seedAll()
            p1 = p1.copy(baseUrl = "https://changed.example.com/dav")
            f.store.saveProfiles(listOf(p1, p2))
            assertEquals(setOf("r2"), storedRuleIds())
            assertTrue(f.store.saveSyncListingState("r1", identity(r1, p1), encoded(r1, p1, token0)))
            assertTrue(f.store.saveSyncListingState("r3", identity(r3, p1), encoded(r3, p1, token0)))
            // saveProfile username change clears only p2 rules (and clearRecords clears state).
            p2 = p2.copy(username = "renamed")
            f.store.saveProfile(p2, clearRecordsForProfile = false)
            assertEquals(setOf("r1", "r3"), storedRuleIds())
            assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2), encoded(r2, p2, token0)))
            // updateProfiles removal clears rules referencing removed profile.
            f.store.updateProfiles { profiles -> profiles.filterNot { it.id == "p2" } }
            assertEquals(setOf("r1", "r3"), storedRuleIds())
            // updateProfiles account change clears affected rules.
            val p2Restored = profile("p2", baseUrl = "https://new.example.com/dav", username = "newuser")
            f.store.saveProfiles(listOf(p1, p2Restored))
            val p2Moved = p2Restored.copy(baseUrl = "https://three.example.com/dav")
            assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2Restored), encoded(r2, p2Restored, token0)))
            f.store.updateProfiles { profiles ->
                profiles.map { if (it.id == "p2") p2Moved else it }
            }
            assertEquals(setOf("r1", "r3"), storedRuleIds())
            // saveProfile clearRecordsForProfile=true clears listing state even with same account.
            assertTrue(f.store.saveSyncListingState("r2", identity(r2, p2Moved), encoded(r2, p2Moved, token0)))
            f.store.saveProfile(p2Moved, clearRecordsForProfile = true)
            assertEquals(setOf("r1", "r3"), storedRuleIds())
        }
    }

    @Test
    fun storeAtomicCommitWritesRecordsAndListingTogetherAndRollsBackOnRejectionFailureOrMismatch() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            val r2 = rule("r2", "p1", remotePath = "sync2")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1, r2))
            f.store.saveSyncedFiles(listOf(record("r1", "old.txt")))
            val id1 = identity(r1, p1)
            val oldState = state(r1, p1, token0)
            val oldEnc = requireNotNull(SyncListingCodec.encode(oldState))
            assertTrue(f.store.saveSyncListingState("r1", id1, oldEnc))
            val newState = state(r1, p1, token1, now + 10, listOf(entry("new.txt")))
            val newEnc = requireNotNull(SyncListingCodec.encode(newState))

            // Success updates both in one edit.
            assertTrue(
                f.store.commitSyncListingAndSyncedIfRule(
                    ruleId = "r1",
                    expectedIdentity = id1,
                    encodedListingState = newEnc,
                    recordsTransform = { it + record("r1", "new.txt") },
                ),
            )
            assertEquals(newState, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Rule matches callback false -> no writes (neither records nor token).
            var transformCalled = false
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    ruleId = "r1",
                    expectedIdentity = id1,
                    encodedListingState = oldEnc,
                    recordsTransform = { transformCalled = true; it },
                    ruleMatches = { _, _ -> false },
                ),
            )
            assertFalse(transformCalled)
            assertEquals(newEnc, decodeStoredListingState(f.dataStore.data.first()[f.listingKey], "r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Wrong identity / corrupt encoded / wrong rule key rejected.
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", identity(r1.copy(remotePath = "changed"), p1), oldEnc, { it },
                ),
            )
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", id1, "{bad", { it },
                ),
            )
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", id1, encoded(r2, p1, token0), { it },
                ),
            )
            assertEquals(newState, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Transform returning null rejects the whole commit and keeps old state/records.
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", id1, oldEnc, { null },
                ),
            )
            assertEquals(newState, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Throwing transform aborts the DataStore edit; old state/records intact.
            var threw = false
            try {
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", id1, oldEnc,
                    { throw IllegalStateException("merge failed") },
                )
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(newState, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Concurrent rule delete/identity change/disable rejects late commit.
            val currentRule = r1
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") currentRule.copy(remotePath = "other") else it }) to synced
            }
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule("r1", id1, oldEnc, { it }),
            )
            assertNull(f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Re-seed for disable/delete rejection.
            val r1Other = currentRule.copy(remotePath = "other")
            val idOther = identity(r1Other, p1)
            val stOther = state(r1Other, p1, token0)
            assertTrue(f.store.saveSyncListingState("r1", idOther, requireNotNull(SyncListingCodec.encode(stOther))))
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.map { if (it.id == "r1") r1Other.copy(enabled = false) else it }) to synced
            }
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule("r1", idOther, oldEnc, { it }),
            )
            assertEquals(stOther, f.store.loadSyncListingState("r1"))
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())
            f.store.updateRulesAndSynced { rules, synced, _ ->
                (rules.filterNot { it.id == "r1" } to synced)
            }
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule("r1", idOther, oldEnc, { it }),
            )
            assertEquals(setOf("old.txt", "new.txt"), f.store.load().syncedFiles.map { it.relativePath }.toSet())

            // Commit null state clears listing state atomically with records transform.
            f.store.saveRules(listOf(r2))
            val id2 = identity(r2, p1)
            assertTrue(
                f.store.saveSyncListingState("r2", id2, encoded(r2, p1, token0)),
            )
            assertNotNull(f.store.loadSyncListingState("r2"))
            assertTrue(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r2", id2, null, { it.filterNot { r -> r.ruleId == "r1" } },
                ),
            )
            assertNull(f.store.loadSyncListingState("r2"))
            assertTrue(f.store.load().syncedFiles.isEmpty())

            // Corrupt stored state is backed up before a successful commit.
            f.dataStore.edit { prefs -> prefs[f.listingKey] = "{bad-commit" }
            assertTrue(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r2", id2, encoded(r2, p1, token1), { it + record("r2", "c.txt") },
                ),
            )
            assertEquals("{bad-commit", f.store.corruptBackup("sync listing states"))
            assertEquals(state(r2, p1, token1), f.store.loadSyncListingState("r2"))
            assertEquals(listOf("c.txt"), f.store.load().syncedFiles.map { it.relativePath })
        }
    }

    @Test
    fun storeConcurrentCommitsSerializeAndMergeRecordsWithoutLosingState() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val id1 = identity(r1, p1)
            assertTrue(f.store.saveSyncListingState("r1", id1, encoded(r1, p1, token0)))
            val commits = (0 until 5).map { i ->
                async(Dispatchers.IO) {
                    val state = state(r1, p1, "https://dav.example.com/sync/$i", now + i + 1)
                    f.store.commitSyncListingAndSyncedIfRule(
                        ruleId = "r1",
                        expectedIdentity = id1,
                        encodedListingState = requireNotNull(SyncListingCodec.encode(state)),
                        recordsTransform = { it + record("r1", "f$i.txt", now + i) },
                    )
                }
            }.awaitAll()
            assertTrue(commits.all { it })
            val records = f.store.load().syncedFiles
            assertEquals((0 until 5).map { "f$it.txt" }.toSet(), records.map { it.relativePath }.toSet())
            assertNotNull(f.store.loadSyncListingState("r1"))
            assertTrue(f.store.load().corruptKeys.isEmpty())
        }
    }

    @Test
    fun storeConcurrentCommitRacesWithRuleEditAndDeleteStayConsistent() = runBlocking {
        StoreFixture().use { f ->
            val p1 = profile("p1")
            val r1 = rule("r1", "p1", remotePath = "sync1")
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val idOld = identity(r1, p1)
            assertTrue(f.store.saveSyncListingState("r1", idOld, encoded(r1, p1, token0)))

            // Race commits using old identity against a concurrent rule edit.
            val editCommits = (0 until 8).map { i ->
                async(Dispatchers.IO) {
                    val st = state(
                        r1, p1,
                        token = "https://sync.example/token/edit/$i",
                        nowMs = now + i + 1,
                        entries = listOf(entry("e$i.txt")),
                    )
                    f.store.commitSyncListingAndSyncedIfRule(
                        ruleId = "r1",
                        expectedIdentity = idOld,
                        encodedListingState = requireNotNull(SyncListingCodec.encode(st)),
                        recordsTransform = { it + record("r1", "e$i.txt", now + i) },
                    )
                }
            }
            val editing = async(Dispatchers.IO) {
                val edited = r1.copy(remotePath = "edited-remote")
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    (rules.map { if (it.id == "r1") edited else it }) to synced
                }
                edited
            }
            editCommits.awaitAll()
            val editedRule = editing.await()
            val loadedAfterEdit = f.store.load()
            assertEquals(editedRule, loadedAfterEdit.rules.single { it.id == "r1" })
            assertTrue(loadedAfterEdit.corruptKeys.isEmpty())
            // Old-identity state was cleared by the edit; any late commits lost.
            assertNull(f.store.loadSyncListingState("r1"))
            assertTrue(f.store.loadSyncListingStates().isEmpty())

            // Race commits against concurrent rule deletion.
            assertTrue(
                f.store.saveSyncListingState(
                    "r1", identity(editedRule, p1), encoded(editedRule, p1, token0),
                ),
            )
            val idEdited = identity(editedRule, p1)
            val deleteCommits = (0 until 8).map { i ->
                async(Dispatchers.IO) {
                    val st = state(
                        editedRule, p1,
                        token = "https://sync.example/token/del/$i",
                        nowMs = now + 100 + i,
                        entries = listOf(entry("d$i.txt")),
                    )
                    f.store.commitSyncListingAndSyncedIfRule(
                        ruleId = "r1",
                        expectedIdentity = idEdited,
                        encodedListingState = requireNotNull(SyncListingCodec.encode(st)),
                        recordsTransform = { synced ->
                            synced.filterNot { it.ruleId == "r1" } +
                                record("r1", "d$i.txt", now + 100 + i)
                        },
                    )
                }
            }
            val deleting = async(Dispatchers.IO) {
                f.store.updateRulesAndSynced { rules, synced, _ ->
                    rules.filterNot { it.id == "r1" } to synced.filterNot { it.ruleId == "r1" }
                }
            }
            deleteCommits.awaitAll()
            deleting.await()
            val loadedAfterDelete = f.store.load()
            assertTrue(loadedAfterDelete.rules.none { it.id == "r1" })
            assertTrue(loadedAfterDelete.syncedFiles.none { it.ruleId == "r1" })
            assertTrue(loadedAfterDelete.corruptKeys.isEmpty())
            assertNull(f.store.loadSyncListingState("r1"))
            assertTrue(f.store.loadSyncListingStates().isEmpty())
            assertFalse(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", idEdited, encoded(editedRule, p1, token0), { it },
                ),
            )
        }
    }

    @Test
    fun inMemorySyncStoreParityAndMinimalInterfaceDefaultsFailSafe() = runBlocking {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val id1 = identity(r1, p1)
        val s0 = state(r1, p1, token0)
        val s1 = state(r1, p1, token1, now + 5, listOf(entry("new.txt")))
        val fake = InMemorySyncStore(
            AppState(
                profiles = listOf(p1),
                rules = listOf(r1),
                syncedFiles = listOf(record("r1", "old.txt")),
            ),
        )
        assertTrue(fake.saveSyncListingState("r1", id1, requireNotNull(SyncListingCodec.encode(s0))))
        assertEquals(s0, fake.loadSyncListingState("r1"))
        assertFalse(fake.saveSyncListingState("r1", id1, "{bad"))
        assertFalse(fake.saveSyncListingState("missing", id1, requireNotNull(SyncListingCodec.encode(s0))))
        assertTrue(
            fake.commitSyncListingAndSyncedIfRule(
                "r1", id1, requireNotNull(SyncListingCodec.encode(s1)),
                { it + record("r1", "new.txt") },
            ),
        )
        assertEquals(s1, fake.loadSyncListingState("r1"))
        assertEquals(setOf("old.txt", "new.txt"), fake.state.syncedFiles.map { it.relativePath }.toSet())
        // Rejected transform leaves both unchanged.
        assertFalse(fake.commitSyncListingAndSyncedIfRule("r1", id1, requireNotNull(SyncListingCodec.encode(s0)), { null }))
        assertEquals(s1, fake.loadSyncListingState("r1"))
        assertEquals(setOf("old.txt", "new.txt"), fake.state.syncedFiles.map { it.relativePath }.toSet())
        val previousRaw = fake.state.syncListingStates
        val previousSynced = fake.state.syncedFiles
        try {
            fake.commitSyncListingAndSyncedIfRule(
                "r1", id1, requireNotNull(SyncListingCodec.encode(s0)),
                { throw IllegalStateException("x") },
            )
            throw AssertionError("expected transform exception")
        } catch (_: IllegalStateException) {
        }
        // The throwing transform leaves both records and listing state untouched.
        assertEquals(previousRaw, fake.state.syncListingStates)
        assertEquals(previousSynced, fake.state.syncedFiles)
        assertEquals(s1, fake.loadSyncListingState("r1"))
        fake.clearSyncListingState("r1")
        assertNull(fake.loadSyncListingState("r1"))
        assertTrue(fake.state.syncListingStates.isEmpty())

        // Minimal SyncStore implementation using interface defaults compiles and fails safe.
        val minimal = object : SyncStore {
            override suspend fun load(): AppState = AppState(profiles = listOf(p1), rules = listOf(r1))
            override suspend fun updateSynced(
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): List<SyncedFileRecord> = transform(emptyList())
            override suspend fun updateSyncedIfRule(
                ruleId: String,
                ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): Boolean = false
            override suspend fun appendLog(entry: SyncLogEntry) {}
        }
        assertNull(minimal.loadSyncListingState("r1"))
        assertTrue(minimal.loadSyncListingStates().isEmpty())
        assertFalse(minimal.saveSyncListingState("r1", id1, requireNotNull(SyncListingCodec.encode(s0))))
        assertFalse(minimal.commitSyncListingAndSyncedIfRule("r1", id1, null, { it }))
        minimal.clearSyncListingState("r1")
        minimal.clearAllSyncListingStates()
    }

    // ---- Archive / debug bundle / logs exclusion ---------------------------

    @Test
    fun minimalDefaultSyncStoreListLoadFiltersStaleAndOrphanStates() = runBlocking {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val currentState = state(r1, p1, token0)
        val currentEnc = requireNotNull(SyncListingCodec.encode(currentState))
        val staleState = state(r1.copy(remotePath = "stale-remote"), p1, token0)
        val staleEnc = requireNotNull(SyncListingCodec.encode(staleState))
        val orphanRule = rule("ghost", "p1", remotePath = "sync1")
        val orphanEnc = encoded(orphanRule, p1, token0)
        var loadCalls = 0
        fun minimalWith(raw: Map<String, String>): SyncStore = object : SyncStore {
            override suspend fun load(): AppState {
                loadCalls++
                return AppState(
                    profiles = listOf(p1),
                    rules = listOf(r1),
                    syncListingStates = raw,
                )
            }
            override suspend fun updateSynced(
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): List<SyncedFileRecord> = transform(emptyList())
            override suspend fun updateSyncedIfRule(
                ruleId: String,
                ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
                transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
            ): Boolean = false
            override suspend fun appendLog(entry: SyncLogEntry) {}
        }

        val staleAndOrphan = minimalWith(mapOf("r1" to staleEnc, "ghost" to orphanEnc))
        assertNull(staleAndOrphan.loadSyncListingState("r1"))
        loadCalls = 0
        assertNull(staleAndOrphan.loadSyncListingState("r1"))
        assertEquals("single load snapshot avoids double-read TOCTOU", 1, loadCalls)
        assertTrue(staleAndOrphan.loadSyncListingStates().isEmpty())

        val validWithOrphan = minimalWith(mapOf("r1" to currentEnc, "ghost" to orphanEnc))
        assertEquals(mapOf("r1" to currentState), validWithOrphan.loadSyncListingStates())
        assertEquals(currentState, validWithOrphan.loadSyncListingState("r1"))
        assertNull(validWithOrphan.loadSyncListingState("ghost"))
    }

    @Test
    fun performance1000StatesNearTotalCapEncodeDecodeAndWriteWithinBound() = runBlocking {
        val p1 = profile("p1")
        val ruleCount = 1000
        fun padded(i: Int, width: Int): String = i.toString().padStart(width, '0')
        val rules = (0 until ruleCount).map { i ->
            rule(
                id = "r$i",
                profileId = "p1",
                tree = "content://tree/primary%3ATree$i",
                remotePath = "s$i",
            )
        }
        val entries = (0 until 78).map { i ->
            SyncListingEntry(
                relativePath = "f${padded(i, 3)}.txt",
                isCollection = false,
                size = 1L,
            )
        }
        val encodedStates = LinkedHashMap<String, String>()
        for ((idx, r) in rules.withIndex()) {
            encodedStates[r.id] = directStateEncoded(
                r,
                p1,
                token = "https://sync.example/token/$idx",
                nowMs = now + idx,
                entries = entries,
            )
        }
        fun elapsedMs(start: Long): Long = (System.nanoTime() - start) / 1_000_000L

        val encodeStart = System.nanoTime()
        val encoded = SyncListingStoreCodec.encode(encodedStates)
        val encodeMs = elapsedMs(encodeStart)
        assertEquals(1000, encoded.states.size)
        assertTrue(encoded.droppedRuleIds.isEmpty())
        val rawBytes = encoded.raw.toByteArray(Charsets.UTF_8).size
        assertTrue(rawBytes <= SyncListingStoreLimits.MAX_TOTAL_BYTES)
        assertTrue("fixture should be near 16 MiB cap: $rawBytes", rawBytes > 12 * 1024 * 1024)
        assertTrue("1000-state encode took $encodeMs ms", encodeMs < 60_000L)

        val decodeStart = System.nanoTime()
        val decoded = SyncListingStoreCodec.decode(encoded.raw)
        val decodeMs = elapsedMs(decodeStart)
        assertTrue(decoded.ok)
        assertEquals(1000, decoded.states.size)
        assertEquals(1000, decoded.tokenUpdatedAtMsByRule.size)
        assertTrue("1000-state decode took $decodeMs ms", decodeMs < 60_000L)

        StoreFixture().use { f ->
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(rules)
            f.dataStore.edit { prefs -> prefs[f.listingKey] = encoded.raw }
            val updatedRule = rules[500]
            val updatedState = state(
                updatedRule, p1,
                token = "https://sync.example/token/updated/500",
                nowMs = now + 5_000,
                entries = emptyList(),
            )
            val updatedEnc = requireNotNull(SyncListingCodec.encode(updatedState))
            val coldStart = System.nanoTime()
            assertTrue(f.store.saveSyncListingState(updatedRule.id, identity(updatedRule, p1), updatedEnc))
            val coldMs = elapsedMs(coldStart)
            assertTrue("cold 1000-state write took $coldMs ms", coldMs < 60_000L)

            val otherRule = rules[501]
            val otherState = state(
                otherRule, p1,
                token = "https://sync.example/token/updated/501",
                nowMs = now + 5_001,
                entries = emptyList(),
            )
            val otherEnc = requireNotNull(SyncListingCodec.encode(otherState))
            val warmStart = System.nanoTime()
            assertTrue(f.store.saveSyncListingState(otherRule.id, identity(otherRule, p1), otherEnc))
            val warmMs = elapsedMs(warmStart)
            assertTrue("warm 1000-state write took $warmMs ms", warmMs < 30_000L)
            assertEquals(updatedState, f.store.loadSyncListingState(updatedRule.id))
            assertEquals(otherState, f.store.loadSyncListingState(otherRule.id))
            assertTrue(f.store.load().corruptKeys.isEmpty())
        }
    }

    @Test
    fun configArchiveExcludesListingStatesAndImportClearsAtomicallyWhileFailedImportKeepsThem() = runBlocking {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val state1 = state(r1, p1, token0)
        val enc1 = requireNotNull(SyncListingCodec.encode(state1))
        val tokenMarker = "https://sync.example/TOKEN_SECRET_ARCHIVE_1"
        val markerState = state(r1, p1, tokenMarker)
        val markerEnc = requireNotNull(SyncListingCodec.encode(markerState))
        val config = ConfigState(profiles = listOf(p1), rules = listOf(r1), syncedFiles = listOf(record("r1")))
        val appState = AppState(
            profiles = config.profiles,
            rules = config.rules,
            settings = config.settings,
            syncedFiles = config.syncedFiles,
            logs = listOf(SyncLogEntry("log1", 1L, "Title", "keep me", true)),
            syncListingStates = mapOf("r1" to markerEnc),
            localHashCache = emptyList(),
        )
        // AppState -> ConfigState ignores device-local listing state.
        assertEquals(config, appState.toConfigState())
        val pass = "correct horse battery staple"
        val archive = ConfigArchive.export(config, pass, createdAtEpochMs = now, appVersion = "0.8.0")
        assertFalse(archive.contains(tokenMarker))
        assertFalse(archive.contains("syncListingStates"))
        assertFalse(archive.contains("TOKEN_SECRET_ARCHIVE_1"))

        StoreFixture().use { f ->
            val markerToken = "https://sync.example/TOKEN_SECRET_IMPORT_2"
            val markerState2 = state(r1, p1, markerToken)
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            f.store.appendLog(f.store.newLog("keep", "me", success = true))
            assertTrue(
                f.store.saveSyncListingState(
                    "r1", identity(r1, p1), requireNotNull(SyncListingCodec.encode(markerState2)),
                ),
            )
            val opened = ConfigArchive.openArchive(archive, pass)

            // Production REPLACE import clears listing state atomically in the Store edit.
            f.store.applyConfigImport { fresh ->
                val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                    freshExisting = fresh,
                    opened = opened,
                    options = ImportOptions(mode = ImportMode.REPLACE),
                    preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                )
                applied.reencrypted.state to applied.result
            }
            var loaded = f.store.load()
            assertTrue(loaded.syncListingStates.isEmpty())
            assertTrue(loaded.logs.any { it.message == "me" })
            assertTrue(loaded.rules.isNotEmpty())

            // Production MERGE/SKIP import also clears; logs preserved.
            assertTrue(
                f.store.saveSyncListingState(
                    "r1", identity(r1, p1), requireNotNull(SyncListingCodec.encode(markerState2)),
                ),
            )
            f.store.applyConfigImport { fresh ->
                val applied = ConfigArchiveUi.mergeAndApplyImportedConfig(
                    freshExisting = fresh,
                    opened = opened,
                    options = ImportOptions(
                        mode = ImportMode.MERGE,
                        conflictPolicy = MergeConflictPolicy.SKIP_EXISTING,
                    ),
                    preEncrypted = ConfigArchiveUi.PreEncryptedSecrets(),
                )
                applied.reencrypted.state to applied.result
            }
            loaded = f.store.load()
            assertTrue(loaded.syncListingStates.isEmpty())
            assertTrue(loaded.logs.isNotEmpty())

            // Failed import leaves existing listing state/records intact.
            assertTrue(
                f.store.saveSyncListingState("r1", identity(r1, p1), enc1),
            )
            val beforeFail = f.store.loadSyncListingState("r1")
            assertNotNull(beforeFail)
            try {
                f.store.applyConfigImport {
                    throw ConfigArchiveException(ConfigArchiveError.INVALID_CONFIG, "invalid")
                }
            } catch (_: ConfigArchiveException) {
            }
            assertEquals(beforeFail, f.store.loadSyncListingState("r1"))
            val logsBefore = f.store.load().logs.size
            assertTrue(logsBefore > 0)

            // Direct pure helper clears listing states too, preserving local-only fields.
            val direct = ConfigArchiveUi.applyImportedConfig(
                AppState(
                    profiles = config.profiles,
                    rules = config.rules,
                    syncedFiles = config.syncedFiles,
                    logs = appState.logs,
                    syncListingStates = mapOf("r1" to enc1),
                ),
                ConfigState(profiles = listOf(p1), rules = listOf(r1.copy(name = "Imported"))),
            )
            assertTrue(direct.syncListingStates.isEmpty())
            assertEquals(appState.logs, direct.logs)
            assertEquals("Imported", direct.rules.single().name)
        }
    }

    @Test
    fun debugBundleShareAndLogsNeverIncludeListingStatesTokensOrPaths() = runBlocking {
        val p1 = profile("p1")
        val r1 = rule("r1", "p1", remotePath = "sync1")
        val tokenMarker = "https://sync.example/TOKEN_SECRET_BUNDLE_42"
        val pathMarker = "secret-listing-path/private-file.txt"
        val listingState = state(
            r1, p1, token = tokenMarker, entries = listOf(entry(pathMarker)),
        )
        val enc = requireNotNull(SyncListingCodec.encode(listingState))
        val appState = AppState(
            profiles = listOf(p1),
            rules = listOf(r1),
            syncedFiles = listOf(record("r1")),
            logs = listOf(SyncLogEntry("log1", 1L, "Sync: Rule r1", "Uploaded a.txt", true)),
            syncListingStates = mapOf("r1" to enc),
        )
        val device = SecurityUi.DeviceInfo(
            androidVersion = "14",
            deviceModel = "Pixel 8",
            locale = "en-IN",
            timezone = "Asia/Kolkata",
        )
        val input = SecurityUi.buildDebugBundleInput(
            state = appState,
            appVersion = "0.8.0",
            deviceInfo = device,
            redactionLevel = LogRedactionLevel.NONE,
            nowMs = now,
        )
        val bundle = DiagnosticsBundle.build(input)
        assertFalse(bundle.contains(tokenMarker))
        assertFalse(bundle.contains("TOKEN_SECRET_BUNDLE_42"))
        assertFalse(bundle.contains(pathMarker))
        assertFalse(bundle.contains("secret-listing-path"))
        assertFalse(bundle.contains("syncListingStates"))
        // Bundle shape remains valid JSON and has no listing-state section.
        val root = Json.parseToJsonElement(bundle).jsonObject
        assertFalse(root.containsKey("syncListingStates"))
        assertTrue(root.containsKey("logs"))

        // Listing-state save/commit writes no logs containing token/path.
        StoreFixture().use { f ->
            f.store.saveProfiles(listOf(p1))
            f.store.saveRules(listOf(r1))
            val id = identity(r1, p1)
            assertTrue(f.store.saveSyncListingState("r1", id, enc))
            assertTrue(
                f.store.commitSyncListingAndSyncedIfRule(
                    "r1", id, enc, { it + record("r1", "b.txt") },
                ),
            )
            val logs = f.store.load().logs
            assertTrue(logs.isEmpty())
            val rawPrefs = f.dataStore.data.first()
            val logsRaw = rawPrefs[stringPreferencesKey("logs_json")]
            assertNull(logsRaw)
            // The listing state itself is device-local and contains only the
            // hashed identity + opaque token; logs/archive/debug never carry it.
            assertNotNull(rawPrefs[f.listingKey])
            // Archive conversion also excludes the listing state/token/path.
            val config = f.store.load().toConfigState()
            assertFalse(config.toString().contains(tokenMarker))
            assertFalse(config.toString().contains(pathMarker))
        }
    }
}

private fun decodeStoredListingState(rawOuter: String?, ruleId: String): String? {
    if (rawOuter == null) return null
    return StateCodec.decodeSyncListingStates(rawOuter).value[ruleId]
}
