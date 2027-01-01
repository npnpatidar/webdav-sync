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
