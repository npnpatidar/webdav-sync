package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.FsNode
import com.webdavsync.sync.InvalidResponseException
import com.webdavsync.sync.LocalFs
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferProgressTracker
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ConfigState
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.TransferControl
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.RemoteVerifyUi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** SYNC-02 remote content verification (opt-in). */
class RemoteContentVerificationTest {

    private val verifyOn = AppSettings(verifyRemoteContent = true)
    private val day = 24L * 60 * 60 * 1000L

    private fun sync(f: EngineFixture) = runBlocking { f.engine.runAll() }

    private fun sha(value: String): String = ContentHash.sha256(ByteArrayInputStream(value.toByteArray()))
    private fun sha(bytes: ByteArray): String = ContentHash.sha256(ByteArrayInputStream(bytes))

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun digestHex(algorithm: ChecksumAlgorithm, bytes: ByteArray): String =
        hex(MessageDigest.getInstance(algorithm.jcaName).digest(bytes))

    private fun encrypt(plain: String, passphrase: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain.toByteArray()), out, passphrase)
        return out.toByteArray()
    }

    private fun noTemps(f: EngineFixture, root: FakeLocalFs.Node): Boolean =
        f.fs.children(root).none { node ->
            val name = node.name ?: ""
            name.startsWith(".wds-part-") || name.startsWith(".wds-resume-") || name.startsWith(".wds-upload-")
        }

    private fun verifySettings(
        verify: Boolean = true,
        localHashCache: Boolean = false,
        massDeleteMaxCount: Int = 50,
        massDeleteMinCountForPercent: Int = 5,
    ) = AppSettings(
        verifyRemoteContent = verify,
        localHashCacheEnabled = localHashCache,
        massDeleteMaxCount = massDeleteMaxCount,
        massDeleteMinCountForPercent = massDeleteMinCountForPercent,
    )

    // ---- setting / state / archive / presentation helpers -------------------

    @Test
    fun settingDefaultOffStateCodecConfigArchiveFormPreservationAndUiHelpers() {
        assertFalse(AppSettings().verifyRemoteContent)

        val enabled = AppSettings(verifyRemoteContent = true, scheduleHours = 6, logRedactionLevel = "STRICT")
        val encoded = StateCodec.encodeSettings(enabled)
        val decoded = StateCodec.decodeSettings(encoded)
        assertTrue(decoded.ok)
        assertTrue(decoded.value.verifyRemoteContent)
        assertEquals(6, decoded.value.scheduleHours)

        val legacy = StateCodec.decodeSettings("""{"scheduleHours":4,"networkMode":"ANY_NETWORK"}""")
        assertTrue(legacy.ok)
        assertFalse(legacy.value.verifyRemoteContent)
        assertEquals(4, legacy.value.scheduleHours)

        for (raw in listOf("\"yes\"", "1", "null", "[]", "{}")) {
            val corrupt = StateCodec.decodeSettings(
                """{"scheduleHours":6,"logRedactionLevel":"STRICT","verifyRemoteContent":$raw}""",
            )
            assertTrue(corrupt.ok)
            assertFalse("corrupt $raw must fail closed off", corrupt.value.verifyRemoteContent)
            assertEquals(6, corrupt.value.scheduleHours)
            assertEquals("STRICT", corrupt.value.logRedactionLevel)
        }
        val corruptWhole = StateCodec.decodeSettings("{not json")
        assertFalse(corruptWhole.ok)
        assertFalse(corruptWhole.value.verifyRemoteContent)

        // Config archive carries the strict boolean, old archives default off,
        // and non-boolean archive payloads are rejected.
        val passphrase = "correct horse battery staple"
        val state = ConfigState(settings = enabled)
        val archive = ConfigArchive.export(
            state, passphrase, createdAtEpochMs = 1_700_000_000_000L, appVersion = "0.8.0",
        )
        val opened = ConfigArchive.openArchive(archive, passphrase)
        assertTrue(opened.importedState.settings.verifyRemoteContent)
        assertEquals("STRICT", opened.importedState.settings.logRedactionLevel)
        val legacyPayload = """{"profiles":[],"rules":[],"settings":{},"syncedFiles":[]}"""
        val legacyArchive = ConfigArchive.sealRawPayload(
            legacyPayload, passphrase, 1_700_000_000_000L, "0.7.0",
        )
        val legacyOpened = ConfigArchive.openArchive(legacyArchive, passphrase)
        assertFalse(legacyOpened.importedState.settings.verifyRemoteContent)
        val invalidPayload =
            """{"profiles":[],"rules":[],"settings":{"verifyRemoteContent":"yes"},"syncedFiles":[]}"""
        val invalidArchive = ConfigArchive.sealRawPayload(
            invalidPayload, passphrase, 1_700_000_000_000L, "0.8.0",
        )
        val failure = runCatching { ConfigArchive.openArchive(invalidArchive, passphrase) }.exceptionOrNull()
        assertTrue("non-boolean archive setting must be rejected", failure is ConfigArchiveException)

        val canonical = FormPreservation.settingsFormState(enabled)
        assertTrue(canonical.verifyRemoteContent)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, enabled))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical, AppSettings(verifyRemoteContent = false)))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical.copy(verifyRemoteContent = false), enabled))
        val preserved = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
        )
        assertTrue(preserved.verifyRemoteContent)
        val edited = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
            verifyRemoteContent = false,
        )
        assertFalse(edited.verifyRemoteContent)

        assertEquals("Off", RemoteVerifyUi.toggleSummary(false))
        assertEquals("On", RemoteVerifyUi.toggleSummary(true))
        assertTrue(RemoteVerifyUi.summary(true).contains("On"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("Server checksum"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("listing checksum (DAV-09 property)"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("Digest header arrives only with a GET"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("streaming"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("bandwidth"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("mismatch"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("always stream"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("file boundaries"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("no separate retry/backoff"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("Baseline mismatches"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("Explicit conflict resolution"))
        assertTrue(RemoteVerifyUi.HELP_TEXT.contains("trash-retention"))
        assertTrue(RemoteVerifyUi.TRUST_WARNING.contains("off by default"))
        assertTrue(RemoteVerifyUi.TRUST_WARNING.contains("re-download"))
        assertTrue(RemoteVerifyUi.TRUST_WARNING.contains("encrypted rules always stream/decrypt"))
        assertTrue(RemoteVerifyUi.TRUST_WARNING.contains("response Digest metadata arrives only with a GET"))
        assertFalse(RemoteVerifyUi.HELP_TEXT.contains("listing or Digest headers"))
    }

    // ---- BASELINE verification ---------------------------------------------

    @Test
    fun disabledBehaviorIsUnchangedAndCreatesBaselineWithoutRemoteReads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "world".toByteArray(), modified = 500L)
        f.setState(listOf(rule))

        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.conflicts)
        assertEquals("BASELINE", f.store.state.syncedFiles.single().direction)
        assertTrue("default off must not issue verification GETs", f.remote.rangeGetCalls.isEmpty())
    }

    @Test
    fun baselineServerChecksumMatchWorksForMd5Sha256Sha512WithoutBodyGets() {
        val payload = "hello verification".toByteArray()
        for (algorithm in ChecksumAlgorithm.entries) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            f.fs.addFile(root, "a.txt", payload, modified = 500L)
            f.remote.addFile("sync/a.txt", payload, modified = 500L)
            f.remote.etags["sync/a.txt"] = "\"e1\""
            f.remote.checksums["sync/a.txt"] = ServerChecksum(algorithm, digestHex(algorithm, payload))
            f.setState(listOf(rule), settings = verifyOn)

            val summary = sync(f)
            assertEquals("$algorithm errors", 0, summary.errors)
            assertEquals("$algorithm conflicts", 0, summary.conflicts)
            val baseline = f.store.state.syncedFiles.single()
            assertEquals("BASELINE", baseline.direction)
            assertEquals(sha(payload), baseline.localHash)
            assertTrue("$algorithm must not stream body when checksum proves match", f.remote.rangeGetCalls.isEmpty())
            assertArrayEquals(payload, f.remote.files["sync/a.txt"])
        }
    }

    @Test
    fun baselineChecksumMismatchBecomesConflictPreservesBothSidesAndCanResolve() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val local = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "HELLO".toByteArray(), modified = 500L)
        f.remote.checksums["sync/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("HELLO"),
        )
        f.setState(listOf(rule), settings = verifyOn)

        val summary = sync(f)
        assertEquals(1, summary.conflicts)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), local.content)
        assertArrayEquals("HELLO".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(f.remote.rangeGetCalls.isEmpty())
        assertTrue(summary.messages.any { it.contains("remote content verification mismatch for a.txt") })
        assertTrue(summary.messages.any { it.contains("did not create a baseline record") })
        assertEquals(1, f.store.state.logs.single().conflicts.size)
        assertFalse(f.store.state.logs.single().success)

        // Explicit KEEP_LOCAL resolution recovers by trashing the remote and
        // letting the next run upload the local copy.
        val resolved = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("a.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(resolved.isSuccess)
        assertTrue(f.remote.files.keys.none { it == "sync/a.txt" })
        assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        val next = sync(f)
        assertEquals(0, next.errors)
        assertEquals(1, next.uploaded)
        assertArrayEquals("hello".toByteArray(), f.remote.files["sync/a.txt"])
    }

    @Test
    fun baselineFallbackStreamingGetMatchesOrConflictsAndHandlesMalformedMetadata() {
        // Match via streaming GET with no server checksum.
        val match = EngineFixture()
        val matchRoot = match.tree()
        val matchRule = match.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        match.fs.addFile(matchRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        match.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        match.remote.etags["sync/a.txt"] = "\"e1\""
        match.setState(listOf(matchRule), settings = verifyOn)
        val ok = sync(match)
        assertEquals(0, ok.errors)
        assertEquals(0, ok.conflicts)
        assertEquals("BASELINE", match.store.state.syncedFiles.single().direction)
        assertEquals(1, match.remote.rangeGetCalls.size)
        assertEquals(0L, match.remote.rangeGetCalls.single().offset)
        assertEquals("\"e1\"", match.remote.rangeGetCalls.single().expectedEtag)
        assertTrue(noTemps(match, matchRoot))
        // Verification must not pollute transfer metrics/diagnostics.
        assertEquals(0L, match.store.state.runMetrics.last().bytesDownloaded)
        assertTrue(match.store.state.transferDiagnostics.isEmpty())

        // Mismatch via streaming GET: conflict, no baseline record, no temp.
        val mismatch = EngineFixture()
        val mismatchRoot = mismatch.tree()
        val mismatchRule = mismatch.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val local = mismatch.fs.addFile(mismatchRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        mismatch.remote.addFile("sync/a.txt", "world".toByteArray(), modified = 500L)
        mismatch.setState(listOf(mismatchRule), settings = verifyOn)
        val bad = sync(mismatch)
        assertEquals(1, bad.conflicts)
        assertTrue(mismatch.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), local.content)
        assertArrayEquals("world".toByteArray(), mismatch.remote.files["sync/a.txt"])
        assertEquals(1, mismatch.remote.rangeGetCalls.size)
        assertTrue(noTemps(mismatch, mismatchRoot))
        assertTrue(bad.messages.any { it.contains("remote content verification mismatch for a.txt") })

        // Response Digest mismatch on the fallback GET is a conflict too.
        val digestBad = EngineFixture()
        val digestRoot = digestBad.tree()
        val digestRule = digestBad.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        digestBad.fs.addFile(digestRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        digestBad.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        digestBad.remote.getResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }
        digestBad.setState(listOf(digestRule), settings = verifyOn)
        val digestSummary = sync(digestBad)
        assertEquals(1, digestSummary.conflicts)
        assertTrue(digestBad.store.state.syncedFiles.isEmpty())
        assertTrue(digestSummary.messages.any { it.contains("server checksum mismatch") })

        // Malformed listing checksum is ignored and falls back to streaming.
        val malformed = EngineFixture()
        val malformedRoot = malformed.tree()
        val malformedRule = malformed.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        malformed.fs.addFile(malformedRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        malformed.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        malformed.remote.checksums["sync/a.txt"] = ServerChecksum(ChecksumAlgorithm.MD5, "not-hex!")
        malformed.setState(listOf(malformedRule), settings = verifyOn)
        val malformedSummary = sync(malformed)
        assertEquals(0, malformedSummary.conflicts)
        assertEquals(0, malformedSummary.errors)
        assertEquals("BASELINE", malformed.store.state.syncedFiles.single().direction)
        assertEquals(1, malformed.remote.rangeGetCalls.size)
    }

    @Test
    fun baselineEncryptedStreamingDecryptMatchMismatchAndWireChecksum() {
        val pass = "correct horse battery staple"
        val plain = "secret payload"
        val cipher = encrypt(plain, pass)

        // Plaintext match via streaming decrypt (no temp files).
        val match = EngineFixture()
        val matchRoot = match.tree()
        val matchRule = match.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        match.fs.addFile(matchRoot, "a.txt", plain.toByteArray(), modified = 500L)
        match.remote.addFile("vault/a.txt.enc", cipher, modified = 500L)
        match.remote.etags["vault/a.txt.enc"] = "\"e1\""
        match.setState(listOf(matchRule), settings = verifyOn)
        val ok = sync(match)
        assertEquals(0, ok.errors)
        assertEquals(0, ok.conflicts)
        assertEquals("BASELINE", match.store.state.syncedFiles.single().direction)
        assertEquals(sha(plain), match.store.state.syncedFiles.single().localHash)
        assertEquals(1, match.remote.rangeGetCalls.size)
        assertTrue(noTemps(match, matchRoot))

        // Matching wire checksum over ciphertext is also verified while streaming.
        val wireOk = EngineFixture()
        val wireRoot = wireOk.tree()
        val wireRule = wireOk.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        wireOk.fs.addFile(wireRoot, "a.txt", plain.toByteArray(), modified = 500L)
        wireOk.remote.addFile("vault/a.txt.enc", cipher, modified = 500L)
        wireOk.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(cipher),
        )
        wireOk.setState(listOf(wireRule), settings = verifyOn)
        assertEquals(0, sync(wireOk).errors)
        assertEquals(1, wireOk.remote.rangeGetCalls.size)

        // Different remote plaintext -> conflict, no baseline record, both sides preserved.
        val mismatch = EngineFixture()
        val mismatchRoot = mismatch.tree()
        val mismatchRule = mismatch.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        val local = mismatch.fs.addFile(mismatchRoot, "a.txt", plain.toByteArray(), modified = 500L)
        val otherPlain = "other payload!"
        val otherCipher = encrypt(otherPlain, pass)
        mismatch.remote.addFile("vault/a.txt.enc", otherCipher, modified = 500L)
        mismatch.setState(listOf(mismatchRule), settings = verifyOn)
        val bad = sync(mismatch)
        assertEquals(1, bad.conflicts)
        assertTrue(mismatch.store.state.syncedFiles.isEmpty())
        assertArrayEquals(plain.toByteArray(), local.content)
        assertArrayEquals(otherCipher, mismatch.remote.files["vault/a.txt.enc"])
        assertTrue(noTemps(mismatch, mismatchRoot))
        assertTrue(bad.messages.any { it.contains("decrypted remote content differs") })

        // Wrong server wire checksum -> conflict even when plaintext decrypts.
        val wireBad = EngineFixture()
        val wireBadRoot = wireBad.tree()
        val wireBadRule = wireBad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        wireBad.fs.addFile(wireBadRoot, "a.txt", plain.toByteArray(), modified = 500L)
        wireBad.remote.addFile("vault/a.txt.enc", cipher, modified = 500L)
        wireBad.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, "f".repeat(64),
        )
        wireBad.setState(listOf(wireBadRule), settings = verifyOn)
        val wireBadSummary = sync(wireBad)
        assertEquals(1, wireBadSummary.conflicts)
        assertTrue(wireBad.store.state.syncedFiles.isEmpty())
        assertTrue(wireBadSummary.messages.any { it.contains("server checksum mismatch") })
    }

    @Test
    fun baselineVerificationNetworkErrorUnreadableLocalAndPauseCancelAreSafe() {
        // HTTP/network failure fails closed as error, no baseline, both sides intact.
        val network = EngineFixture()
        val networkRoot = network.tree()
        val networkRule = network.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        network.fs.addFile(networkRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        network.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        network.remote.getErrors["sync/a.txt"] = IOException("network down")
        network.setState(listOf(networkRule), settings = verifyOn)
        val netSummary = sync(network)
        assertEquals(1, netSummary.errors)
        assertTrue(network.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), network.remote.files["sync/a.txt"])
        assertTrue(netSummary.messages.any { it.contains("remote content verification failed for a.txt") })
        assertFalse(network.store.state.logs.single().success)
        assertTrue(noTemps(network, networkRoot))

        // Unreadable local file fails verification closed (no silent baseline).
        val unreadable = EngineFixture()
        val unreadableRoot = unreadable.tree()
        val unreadableRule = unreadable.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        unreadable.fs.addFile(unreadableRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        unreadable.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        unreadable.fs.openInputPredicate = { it.name == "a.txt" }
        unreadable.setState(listOf(unreadableRule), settings = verifyOn)
        val unreadableSummary = sync(unreadable)
        assertEquals(1, unreadableSummary.errors)
        assertTrue(unreadable.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), unreadable.remote.files["sync/a.txt"])

        // Pause requested during streaming verification stops at a safe
        // boundary with no baseline record or mutation.
        val paused = EngineFixture()
        val pausedRoot = paused.tree()
        val pausedRule = paused.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        paused.fs.addFile(pausedRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        paused.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        paused.setState(listOf(pausedRule), settings = verifyOn)
        val control = TransferControl()
        paused.remote.openGetRangeHandler = { _, bytes ->
            control.requestPause()
            bytes?.let {
                RangeGetResult.Full(it.toResponseBody("application/octet-stream".toMediaType()))
            }
        }
        val pauseSummary = runBlocking {
            SyncEngine(deps = paused.deps, control = control).runAll()
        }
        assertTrue(pauseSummary.paused)
        assertTrue(paused.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), paused.remote.files["sync/a.txt"])
        assertTrue(noTemps(paused, pausedRoot))

        // Coroutine cancellation during streamed verification aborts promptly,
        // cleans up and leaves no baseline/temp/target.
        val cancelled = EngineFixture()
        val cancelledRoot = cancelled.tree()
        val cancelledRule = cancelled.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        cancelled.fs.addFile(cancelledRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        cancelled.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        cancelled.setState(listOf(cancelledRule), settings = verifyOn)
        val jobRef = AtomicReference<Job?>()
        cancelled.remote.openGetRangeHandler = { _, bytes ->
            RangeGetResult.Full(
                scriptedResponseBody(bytes!!, onRead = { jobRef.get()?.cancel() }),
            )
        }
        val job = runBlocking {
            val launched = launch(start = CoroutineStart.LAZY) {
                SyncEngine(deps = cancelled.deps).runAll()
            }
            jobRef.set(launched)
            launched.start()
            launched.join()
            launched
        }
        assertTrue(job.isCancelled)
        assertTrue(cancelled.store.state.syncedFiles.isEmpty())
        assertArrayEquals("hello".toByteArray(), cancelled.remote.files["sync/a.txt"])
        assertTrue(noTemps(cancelled, cancelledRoot))
        assertEquals(0, cancelled.fs.unclosedInputCount())
    }

    @Test
    fun baselineStreamingLargeFileIsBoundedNoTempAndChecksumPathSizeMismatchFails() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val payload = ByteArray(2 * 1024 * 1024) { i -> (i * 31 + 7).toByte() }
        f.fs.addFile(root, "big.bin", payload, modified = 500L)
        f.remote.addFile("sync/big.bin", payload, modified = 500L)
        f.setState(listOf(rule), settings = verifyOn)
        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.conflicts)
        assertEquals(sha(payload), f.store.state.syncedFiles.single().localHash)
        assertEquals(1, f.remote.rangeGetCalls.size)
        assertTrue(noTemps(f, root))
        assertEquals(0, f.fs.createdTempNames.size)

        // Response Content-Length mismatch fails verification closed.
        val length = EngineFixture()
        val lengthRoot = length.tree()
        val lengthRule = length.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        length.fs.addFile(lengthRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        length.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        length.remote.openGetRangeHandler = { _, bytes ->
            val data = bytes!!
            RangeGetResult.Full(object : ResponseBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = 999L
                override fun source(): BufferedSource = Buffer().write(data)
            })
        }
        length.setState(listOf(lengthRule), settings = verifyOn)
        val lengthSummary = sync(length)
        assertEquals(1, lengthSummary.conflicts)
        assertTrue(length.store.state.syncedFiles.isEmpty())
        assertTrue(lengthSummary.messages.any { it.contains("size mismatch") })
    }

    @Test
    fun baselineVerificationNeverTrustsStaleLocalHashCache() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        // Local content changed same size+mtime; remote still has old content.
        f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        val scope = LocalHashCache.scopeFor(rule, f.profile)
        val stale = LocalHashCache.entryFor(
            ruleId = rule.id,
            scope = scope,
            relativePath = "a.txt",
            fileSize = 3L,
            lastModifiedMs = 500L,
            hash = sha("OLD"),
            updatedAtEpochMs = 1_000L,
        )!!
        f.setState(
            listOf(rule),
            settings = verifySettings(verify = true, localHashCache = true),
            localHashCache = listOf(stale),
        )
        val summary = sync(f)
        assertEquals(1, summary.conflicts)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(summary.messages.any { it.contains("remote content verification mismatch") })
    }

    // ---- post-resume verification ------------------------------------------

    private fun scriptResumedThenVerify(
        remote: FakeRemote,
        bytes: ByteArray,
        tamperOnVerificationGet: ByteArray? = null,
        onVerificationGet: (() -> Unit)? = null,
    ): AtomicInteger {
        val calls = AtomicInteger(0)
        remote.openGetRangeHandler = { call, _ ->
            val index = calls.getAndIncrement()
            when {
                call.offset == 0L && index == 0 -> RangeGetResult.Full(
                    scriptedResponseBody(
                        bytes,
                        deliverBytes = 4,
                        error = IOException("connection reset"),
                    ),
                )
                call.offset == 0L && index >= 2 -> {
                    onVerificationGet?.invoke()
                    if (tamperOnVerificationGet != null) {
                        remote.files[call.path] = tamperOnVerificationGet
                    }
                    null
                }
                call.offset == 0L -> RangeGetResult.Full(
                    bytes.toResponseBody("application/octet-stream".toMediaType()),
                )
                else -> null // default FakeRemote range behavior appends the remainder
            }
        }
        return calls
    }

    @Test
    fun postResumeVerificationMatchesStreamsRemoteAndSkipsWhenChecksumVerified() {
        // No server checksum: resumed assembly is verified by a bounded
        // streaming remote GET before promotion.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        f.setState(listOf(rule), settings = verifyOn)
        val payload = "0123456789".toByteArray()
        f.remote.addFile("docs/a.txt", payload)
        f.remote.etags["docs/a.txt"] = "\"e1\""
        val calls = scriptResumedThenVerify(f.remote, payload)
        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.downloaded)
        val downloaded = f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals(payload, downloaded.content)
        assertEquals(3, calls.get())
        assertTrue(f.remote.rangeGetCalls.any { it.offset == 4L })
        assertTrue(f.remote.rangeGetCalls.any { it.offset == 0L && it !== f.remote.rangeGetCalls.first() })
        assertTrue(noTemps(f, root))
        assertTrue(f.store.state.syncedFiles.single().localHash == sha(payload))

        // Server listing checksum verified: no duplicate verification GET.
        val checksummed = EngineFixture()
        val checksummedRoot = checksummed.tree()
        checksummed.setState(
            listOf(checksummed.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")),
            settings = verifyOn,
        )
        checksummed.remote.addFile("docs/a.txt", payload)
        checksummed.remote.etags["docs/a.txt"] = "\"e1\""
        checksummed.remote.checksums["docs/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(payload),
        )
        val checksumCalls = scriptResumedThenVerify(checksummed.remote, payload)
        val checksumSummary = sync(checksummed)
        assertEquals(0, checksumSummary.errors)
        assertEquals(1, checksumSummary.downloaded)
        assertEquals("checksum verification must avoid duplicate GET", 2, checksumCalls.get())
        assertTrue(checksummed.remote.rangeGetCalls.none { it.offset == 0L && it !== checksummed.remote.rangeGetCalls.first() })
        assertTrue(noTemps(checksummed, checksummedRoot))
    }

    @Test
    fun postResumeVerificationRemoteTamperFailsCleanupNoPromote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "docs")
        f.setState(listOf(rule), settings = verifyOn)
        val payload = "0123456789".toByteArray()
        val tampered = "XXXXXXXXXX".toByteArray()
        f.remote.addFile("docs/a.txt", payload)
        f.remote.etags["docs/a.txt"] = "\"e1\""
        val calls = scriptResumedThenVerify(
            f.remote, payload, tamperOnVerificationGet = tampered,
        )

        val summary = sync(f)
        assertEquals(1, summary.errors)
        assertEquals(0, summary.downloaded)
        assertTrue(summary.messages.any {
            it.contains("remote content verification mismatch for a.txt") &&
                it.contains("resumed download")
        })
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.fs.children(root).none { it.name == "a.txt" })
        assertTrue(noTemps(f, root))
        assertFalse(f.store.state.logs.single().success)
        assertTrue(calls.get() >= 3)
    }

    @Test
    fun postResumeVerificationChecksumMismatchAndTempTamperKeepOldLocalAndRecord() {
        // Replace-download with resumed assembly: checksum mismatch discards
        // temp/sidecar, keeps old local content and record untouched/no trash.
        val checksumBad = EngineFixture()
        val checksumRoot = checksumBad.tree()
        val checksumRule = checksumBad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val oldLocal = checksumBad.fs.addFile(checksumRoot, "a.txt", "LOC".toByteArray(), modified = 500L)
        val newRemote = "NEW-REMOTE".toByteArray()
        checksumBad.remote.addFile("sync/a.txt", newRemote, modified = 700L)
        checksumBad.remote.etags["sync/a.txt"] = "\"e2\""
        checksumBad.remote.checksums["sync/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("different"),
        )
        checksumBad.setState(
            listOf(checksumRule),
            listOf(
                checksumBad.record(
                    checksumRule, oldLocal, relativePath = "a.txt",
                    syncedAt = checksumBad.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("LOC"),
                ),
            ),
            settings = verifyOn,
        )
        val checksumCalls = scriptResumedThenVerify(checksumBad.remote, newRemote)
        val checksumSummary = sync(checksumBad)
        assertEquals(1, checksumSummary.errors)
        assertTrue(checksumSummary.messages.any { it.contains("download checksum mismatch") })
        assertArrayEquals("LOC".toByteArray(), oldLocal.content)
        assertTrue(checksumBad.fs.children(checksumRoot).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(checksumBad.fs.children(checksumRoot).none { it.name == "a.txt" && it !== oldLocal && it.exists() })
        assertTrue(noTemps(checksumBad, checksumRoot))
        val kept = checksumBad.store.state.syncedFiles.single()
        assertEquals(sha("LOC"), kept.localHash)
        assertEquals("\"e1\"", kept.remoteEtag)
        assertArrayEquals(newRemote, checksumBad.remote.files["sync/a.txt"])
        assertTrue(checksumCalls.get() >= 2)

        // Tampered assembled temp is rejected by the final digest check (and
        // verification) before promotion; old local/record remain intact.
        val tempBad = EngineFixture()
        val tempRoot = tempBad.tree()
        val tempRule = tempBad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val oldLocal2 = tempBad.fs.addFile(tempRoot, "a.txt", "LOC".toByteArray(), modified = 500L)
        tempBad.remote.addFile("sync/a.txt", newRemote, modified = 700L)
        tempBad.remote.etags["sync/a.txt"] = "\"e2\""
        tempBad.setState(
            listOf(tempRule),
            listOf(
                tempBad.record(
                    tempRule, oldLocal2, relativePath = "a.txt",
                    syncedAt = tempBad.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("LOC"),
                ),
            ),
            settings = verifyOn,
        )
        scriptResumedThenVerify(tempBad.remote, newRemote)
        var tampered = false
        tempBad.fs.afterOutputClosed = { node ->
            if (!tampered && node.name?.startsWith(".wds-part-") == true &&
                node.content.size == newRemote.size
            ) {
                tampered = true
                node.content = ByteArray(newRemote.size) { 0x5A }
            }
        }
        val tempSummary = sync(tempBad)
        assertEquals(1, tempSummary.errors)
        assertArrayEquals("LOC".toByteArray(), oldLocal2.content)
        assertTrue(tempBad.fs.children(tempRoot).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(noTemps(tempBad, tempRoot))
        val kept2 = tempBad.store.state.syncedFiles.single()
        assertEquals(sha("LOC"), kept2.localHash)
        assertEquals("\"e1\"", kept2.remoteEtag)
    }

    // ---- ambiguous PUT recovery verification --------------------------------

    @Test
    fun ambiguousPutRecoveryStreamingVerifiesMatchAndFailsClosedOnMismatch() {
        // Match: server stored exact uploaded bytes but response was lost.
        val match = EngineFixture()
        val matchRoot = match.tree()
        val matchRule = match.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        match.setState(listOf(matchRule), settings = verifyOn)
        match.fs.addFile(matchRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        match.remote.failPutAfterStore = { path, bytes ->
            match.remote.files[path] = bytes
            IOException("connection reset")
        }
        val ok = sync(match)
        assertEquals(0, ok.errors)
        assertEquals(1, ok.uploaded)
        assertEquals(sha("hello"), match.store.state.syncedFiles.single().localHash)
        assertArrayEquals("hello".toByteArray(), match.remote.files["sync/a.txt"])
        assertEquals(1, match.remote.rangeGetCalls.size)
        assertEquals(0L, match.remote.rangeGetCalls.single().offset)
        assertTrue(noTemps(match, matchRoot))

        // Mismatch: server stored different bytes of the same size; streaming
        // verification fails closed (no record/error, remote not deleted).
        val mismatch = EngineFixture()
        val mismatchRoot = mismatch.tree()
        val mismatchRule = mismatch.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        mismatch.setState(listOf(mismatchRule), settings = verifyOn)
        mismatch.fs.addFile(mismatchRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        mismatch.remote.failPutAfterStore = { path, _ ->
            mismatch.remote.files[path] = "HELLO".toByteArray()
            IOException("connection reset")
        }
        val bad = sync(mismatch)
        assertEquals(1, bad.errors)
        assertEquals(0, bad.uploaded)
        assertTrue(mismatch.store.state.syncedFiles.isEmpty())
        assertArrayEquals("HELLO".toByteArray(), mismatch.remote.files["sync/a.txt"])
        assertTrue(bad.messages.any {
            it.contains("remote content verification mismatch for a.txt") &&
                it.contains("ambiguous PUT recovery")
        })
        assertFalse(mismatch.store.state.logs.single().success)
        assertTrue(noTemps(mismatch, mismatchRoot))

        // Encrypted upload recovery compares uploaded ciphertext wire bytes.
        val pass = "correct horse battery staple"
        val enc = EngineFixture()
        val encRoot = enc.tree()
        val encRule = enc.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        enc.setState(listOf(encRule), settings = verifyOn)
        enc.fs.addFile(encRoot, "secret.txt", "secret bytes".toByteArray(), modified = 500L)
        enc.remote.failPutAfterStore = { path, bytes ->
            enc.remote.files[path] = bytes
            IOException("timeout")
        }
        val encSummary = sync(enc)
        assertEquals(0, encSummary.errors)
        assertEquals(1, encSummary.uploaded)
        assertEquals(sha("secret bytes"), enc.store.state.syncedFiles.single().localHash)
        assertEquals(1, enc.remote.rangeGetCalls.size)
    }

    @Test
    fun ambiguousPutRecoveryHeadChecksumAndMismatchBehaviorPreserved() {
        // HEAD checksum available: existing DAV-09 verification is used and no
        // extra streaming GET is needed when verifyRemoteContent is enabled.
        val headOk = EngineFixture()
        val headRoot = headOk.tree()
        val headRule = headOk.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        headOk.setState(listOf(headRule), settings = verifyOn)
        headOk.fs.addFile(headRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        headOk.remote.failPutAfterStore = { path, bytes ->
            headOk.remote.files[path] = bytes
            IOException("connection reset")
        }
        headOk.remote.headResponseChecksum = { _, bytes ->
            ServerChecksum(ChecksumAlgorithm.SHA256, sha(bytes))
        }
        val headSummary = sync(headOk)
        assertEquals(0, headSummary.errors)
        assertEquals(1, headSummary.uploaded)
        assertTrue("HEAD checksum should avoid verification GET", headOk.remote.rangeGetCalls.isEmpty())

        // HEAD checksum mismatch keeps existing UploadIntegrityException marker
        // behavior (no clean synced record, error, integrity marker protects).
        val headBad = EngineFixture()
        val headBadRoot = headBad.tree()
        val headBadRule = headBad.rule(mode = SyncMode.UPLOAD_ONLY, remotePath = "sync")
        headBad.setState(listOf(headBadRule), settings = verifyOn)
        headBad.fs.addFile(headBadRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        headBad.remote.failPutAfterStore = { path, bytes ->
            headBad.remote.files[path] = bytes
            IOException("connection reset")
        }
        headBad.remote.headResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.MD5, "0".repeat(32))
        }
        val headBadSummary = sync(headBad)
        assertEquals(1, headBadSummary.errors)
        assertEquals(0, headBadSummary.uploaded)
        assertTrue(headBad.remote.rangeGetCalls.isEmpty())
        val marker = headBad.store.state.syncedFiles.single()
        assertTrue(marker.integrityMismatch)
        assertTrue(headBadSummary.messages.any { it.contains("upload checksum mismatch") })
    }

    // ---- destructive operation guards ---------------------------------------

    @Test
    fun remoteDeletePropagationVerifiesBaselineBeforeTrashMoveMatchAndMismatch() {
        // Server checksum SHA-256 match avoids streaming GET; deletion proceeds.
        val checksummed = EngineFixture()
        val checksummedRoot = checksummed.tree()
        val checksummedRule = checksummed.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val dummy = checksummed.fs.addFile(checksummedRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        checksummed.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
        checksummed.remote.etags["sync/gone.txt"] = "\"e1\""
        checksummed.remote.checksums["sync/gone.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("REMOTE"),
        )
        checksummed.setState(
            listOf(checksummedRule),
            listOf(
                checksummed.record(
                    checksummedRule, dummy, relativePath = "gone.txt",
                    syncedAt = checksummed.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(checksummed.fs.delete(dummy))
        val ok = sync(checksummed)
        assertEquals(0, ok.errors)
        assertTrue(checksummed.remote.rangeGetCalls.isEmpty())
        assertTrue(checksummed.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertFalse(checksummed.remote.files.containsKey("sync/gone.txt"))
        assertTrue(checksummed.store.state.syncedFiles.isEmpty())

        // No checksum: streaming GET proves baseline content, deletion proceeds.
        val streamed = EngineFixture()
        val streamedRoot = streamed.tree()
        val streamedRule = streamed.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val dummy2 = streamed.fs.addFile(streamedRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        streamed.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
        streamed.remote.etags["sync/gone.txt"] = "\"e1\""
        streamed.setState(
            listOf(streamedRule),
            listOf(
                streamed.record(
                    streamedRule, dummy2, relativePath = "gone.txt",
                    syncedAt = streamed.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(streamed.fs.delete(dummy2))
        val streamedSummary = sync(streamed)
        assertEquals(0, streamedSummary.errors)
        assertEquals(1, streamed.remote.rangeGetCalls.size)
        assertEquals(0L, streamed.remote.rangeGetCalls.single().offset)
        assertFalse(streamed.remote.files.containsKey("sync/gone.txt"))
        assertTrue(streamed.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })

        // Mismatch (same metadata/etag but different content): block deletion,
        // preserve remote + record, report error.
        val mismatch = EngineFixture()
        val mismatchRoot = mismatch.tree()
        val mismatchRule = mismatch.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val dummy3 = mismatch.fs.addFile(mismatchRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        mismatch.remote.addFile("sync/gone.txt", "TAMPER".toByteArray(), modified = 500L)
        mismatch.remote.etags["sync/gone.txt"] = "\"e1\""
        mismatch.setState(
            listOf(mismatchRule),
            listOf(
                mismatch.record(
                    mismatchRule, dummy3, relativePath = "gone.txt",
                    syncedAt = mismatch.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(mismatch.fs.delete(dummy3))
        val bad = sync(mismatch)
        assertEquals(1, bad.errors)
        assertTrue(mismatch.remote.moveCalls.isEmpty())
        assertTrue(mismatch.remote.files.containsKey("sync/gone.txt"))
        assertArrayEquals("TAMPER".toByteArray(), mismatch.remote.files["sync/gone.txt"])
        assertTrue(mismatch.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        val kept = mismatch.store.state.syncedFiles.single()
        assertEquals(sha("REMOTE"), kept.localHash)
        assertTrue(bad.messages.any {
            it.contains("remote content verification mismatch for gone.txt") &&
                it.contains("delete remote")
        })

        // Legacy/missing baseline hash fails closed without deleting.
        val legacy = EngineFixture()
        val legacyRoot = legacy.tree()
        val legacyRule = legacy.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val dummy4 = legacy.fs.addFile(legacyRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        legacy.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
        legacy.remote.etags["sync/gone.txt"] = "\"e1\""
        legacy.setState(
            listOf(legacyRule),
            listOf(
                legacy.record(
                    legacyRule, dummy4, relativePath = "gone.txt",
                    syncedAt = legacy.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = null,
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(legacy.fs.delete(dummy4))
        val legacySummary = sync(legacy)
        assertEquals(1, legacySummary.errors)
        assertTrue(legacy.remote.moveCalls.isEmpty())
        assertTrue(legacy.remote.files.containsKey("sync/gone.txt"))
        assertTrue(legacySummary.messages.any { it.contains("baseline content hash unavailable") })
    }

    @Test
    fun remoteReplaceUploadVerifiesBaselineAndBlocksMismatch() {
        // Match: remote baseline matches recorded old localHash -> replace proceeds.
        val ok = EngineFixture()
        val okRoot = ok.tree()
        val okRule = ok.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val local = ok.fs.addFile(okRoot, "a.txt", "NEW".toByteArray(), modified = 900L)
        ok.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        ok.remote.etags["sync/a.txt"] = "\"e1\""
        ok.remote.checksums["sync/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("OLD"),
        )
        ok.setState(
            listOf(okRule),
            listOf(
                ok.record(
                    okRule, local, relativePath = "a.txt", syncedAt = ok.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val okSummary = sync(ok)
        assertEquals(0, okSummary.errors)
        assertEquals(1, okSummary.uploaded)
        assertArrayEquals("NEW".toByteArray(), ok.remote.files["sync/a.txt"])
        assertEquals(sha("NEW"), ok.store.state.syncedFiles.single().localHash)
        assertTrue(ok.remote.rangeGetCalls.isEmpty())

        // Mismatch: remote bytes changed same size/etag; block replace, keep
        // remote and record untouched, no conditional PUT/trash move.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val badLocal = bad.fs.addFile(badRoot, "a.txt", "NEW".toByteArray(), modified = 900L)
        bad.remote.addFile("sync/a.txt", "BAD".toByteArray(), modified = 500L)
        bad.remote.etags["sync/a.txt"] = "\"e1\""
        bad.setState(
            listOf(badRule),
            listOf(
                bad.record(
                    badRule, badLocal, relativePath = "a.txt", syncedAt = bad.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertEquals(0, badSummary.uploaded)
        assertArrayEquals("BAD".toByteArray(), bad.remote.files["sync/a.txt"])
        assertTrue(bad.remote.putReplaceCalls.isEmpty())
        assertTrue(bad.remote.moveCalls.isEmpty())
        assertTrue(bad.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertEquals(sha("OLD"), bad.store.state.syncedFiles.single().localHash)
        assertTrue(badSummary.messages.any {
            it.contains("remote content verification mismatch for a.txt") &&
                it.contains("replace upload")
        })

        // Encrypted remote delete verification decrypts plaintext and blocks
        // on mismatch (plaintext differs despite same ciphertext size/etag).
        val pass = "correct horse battery staple"
        val enc = EngineFixture()
        val encRoot = enc.tree()
        val encRule = enc.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true,
            passphrase = pass, propagateDeletions = true, allowMassDeletes = true,
        )
        val dummy = enc.fs.addFile(encRoot, "secret.txt", "secret".toByteArray(), modified = 500L)
        val otherCipher = encrypt("other!", pass)
        enc.remote.addFile("vault/secret.txt.enc", otherCipher, modified = 500L)
        enc.remote.etags["vault/secret.txt.enc"] = "\"e1\""
        enc.setState(
            listOf(encRule),
            listOf(
                enc.record(
                    encRule, dummy, relativePath = "secret.txt", syncedAt = enc.now - 1000L,
                    remoteSize = otherCipher.size.toLong(), localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("secret"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(enc.fs.delete(dummy))
        val encSummary = sync(enc)
        assertEquals(1, encSummary.errors)
        assertTrue(enc.remote.moveCalls.isEmpty())
        assertArrayEquals(otherCipher, enc.remote.files["vault/secret.txt.enc"])
        assertTrue(encSummary.messages.any {
            it.contains("remote content verification mismatch for secret.txt") &&
                it.contains("delete remote")
        })
    }

    @Test
    fun localDeletePropagationAndReplaceDownloadVerificationGuards() {
        // Local delete propagation match: fresh local hash matches baseline ->
        // local moves to trash, record removed, no remote GET.
        val ok = EngineFixture()
        val okRoot = ok.tree()
        val okRule = ok.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val okLocal = ok.fs.addFile(okRoot, "a.txt", "LOCAL".toByteArray(), modified = 500L)
        ok.setState(
            listOf(okRule),
            listOf(
                ok.record(
                    okRule, okLocal, relativePath = "a.txt", syncedAt = ok.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, localHash = sha("LOCAL"),
                ),
            ),
            settings = verifyOn,
        )
        val okSummary = sync(ok)
        assertEquals(0, okSummary.errors)
        assertTrue(ok.remote.rangeGetCalls.isEmpty())
        assertTrue(ok.fs.children(okRoot).none { it.name == "a.txt" })
        assertTrue(ok.fs.children(okRoot).any { it.name?.startsWith(".wds-trash-") == true })
        assertTrue(ok.store.state.syncedFiles.isEmpty())

        // Local delete mismatch same size+mtime: block deletion, keep local and
        // record, report error.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val badLocal = bad.fs.addFile(badRoot, "a.txt", "LOCAL".toByteArray(), modified = 500L)
        badLocal.content = "LOCAX".toByteArray() // same length + mtime, edited content
        bad.setState(
            listOf(badRule),
            listOf(
                bad.record(
                    badRule, badLocal, relativePath = "a.txt", syncedAt = bad.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, localHash = sha("LOCAL"),
                ),
            ),
            settings = verifyOn,
        )
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertTrue(badLocal.exists())
        assertArrayEquals("LOCAX".toByteArray(), badLocal.content)
        assertTrue(bad.fs.children(badRoot).none { it.name?.startsWith(".wds-trash-") == true })
        val keptRecord = bad.store.state.syncedFiles.single()
        assertEquals(sha("LOCAL"), keptRecord.localHash)
        assertTrue(badSummary.messages.any {
            it.contains("remote content verification failed for a.txt") &&
                it.contains("delete local")
        })

        // Local delete legacy record without baseline hash fails closed.
        val legacy = EngineFixture()
        val legacyRoot = legacy.tree()
        val legacyRule = legacy.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val legacyLocal = legacy.fs.addFile(legacyRoot, "a.txt", "LOCAL".toByteArray(), modified = 500L)
        legacy.setState(
            listOf(legacyRule),
            listOf(
                legacy.record(
                    legacyRule, legacyLocal, relativePath = "a.txt", syncedAt = legacy.now - 1000L,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, localHash = null,
                ),
            ),
            settings = verifyOn,
        )
        val legacySummary = sync(legacy)
        assertEquals(1, legacySummary.errors)
        assertTrue(legacyLocal.exists())
        assertTrue(legacy.store.state.syncedFiles.isNotEmpty())

        // Replace-download match: local baseline unchanged + new remote downloaded.
        val replaceOk = EngineFixture()
        val replaceOkRoot = replaceOk.tree()
        val replaceOkRule = replaceOk.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val replaceOld = replaceOk.fs.addFile(
            replaceOkRoot, "a.txt", "OLD".toByteArray(), modified = 500L,
        )
        replaceOk.remote.addFile("sync/a.txt", "NEW-REMOTE".toByteArray(), modified = 700L)
        replaceOk.remote.etags["sync/a.txt"] = "\"e2\""
        replaceOk.setState(
            listOf(replaceOkRule),
            listOf(
                replaceOk.record(
                    replaceOkRule, replaceOld, relativePath = "a.txt",
                    syncedAt = replaceOk.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val replaceOkSummary = sync(replaceOk)
        assertEquals(0, replaceOkSummary.errors)
        assertEquals(1, replaceOkSummary.downloaded)
        val replaced = replaceOk.fs.children(replaceOkRoot).single { it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals("NEW-REMOTE".toByteArray(), replaced.content)
        assertEquals(sha("NEW-REMOTE"), replaceOk.store.state.syncedFiles.single().localHash)
        assertTrue(replaceOk.fs.children(replaceOkRoot).any { it.name?.startsWith(".wds-trash-") == true })

        // Replace-download mismatch: local edited same size+mtime differs from
        // recorded baseline -> conflict, no download/overwrite, old data kept.
        val replaceBad = EngineFixture()
        val replaceBadRoot = replaceBad.tree()
        val replaceBadRule = replaceBad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val replaceLocal = replaceBad.fs.addFile(
            replaceBadRoot, "a.txt", "OLD".toByteArray(), modified = 500L,
        )
        replaceLocal.content = "NEW".toByteArray() // same size + mtime, local edit
        replaceBad.remote.addFile("sync/a.txt", "REMOTE".toByteArray(), modified = 700L)
        replaceBad.remote.etags["sync/a.txt"] = "\"e2\""
        replaceBad.setState(
            listOf(replaceBadRule),
            listOf(
                replaceBad.record(
                    replaceBadRule, replaceLocal, relativePath = "a.txt",
                    syncedAt = replaceBad.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val replaceBadSummary = sync(replaceBad)
        assertEquals(1, replaceBadSummary.conflicts)
        assertEquals(0, replaceBadSummary.downloaded)
        assertArrayEquals("NEW".toByteArray(), replaceLocal.content)
        assertArrayEquals("REMOTE".toByteArray(), replaceBad.remote.files["sync/a.txt"])
        assertEquals(sha("OLD"), replaceBad.store.state.syncedFiles.single().localHash)
        assertTrue(replaceBadSummary.messages.any {
            it.contains("remote content verification failed for a.txt") &&
                it.contains("replace download")
        })
    }

    @Test
    fun expiryDeletionAndSafetyBrakeInteractionWithVerification() {
        // Expiry with verifyRemoteContent blocks legacy records missing a
        // baseline hash instead of deleting them.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7,
        )
        val node = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, syncedAt = f.now - 8 * day,
                    remoteSize = 5, localSize = 5, localModified = 500L,
                    remoteModified = 500L, localHash = null,
                ),
            ),
            settings = verifyOn,
        )
        val summary = sync(f)
        assertEquals(0, summary.deletedExpired)
        assertTrue(node.exists())
        assertFalse(f.store.state.syncedFiles.single().tombstone)
        assertTrue(summary.messages.any { it.contains("baseline content hash unavailable for verification") })

        // Safety brake blocks before any verification network read or deletion.
        val blocked = EngineFixture()
        val blockedRoot = blocked.tree()
        val blockedRule = blocked.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
        )
        val recNodes = mutableListOf<FakeLocalFs.Node>()
        val records = mutableListOf<SyncedFileRecord>()
        for (name in listOf("a.txt", "b.txt")) {
            val n = blocked.fs.addFile(blockedRoot, name, "DATA".toByteArray(), modified = 500L)
            blocked.remote.addFile("sync/$name", "DATA".toByteArray(), modified = 500L)
            blocked.remote.etags["sync/$name"] = "\"e1\""
            records += blocked.record(
                blockedRule, n, relativePath = name, syncedAt = blocked.now - 1000L,
                remoteSize = 4, localSize = 4, localModified = 500L,
                remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("DATA"),
            )
            recNodes += n
        }
        blocked.setState(
            listOf(blockedRule),
            records,
            settings = verifySettings(verify = true, massDeleteMaxCount = 1, massDeleteMinCountForPercent = 5),
        )
        for (n in recNodes) assertTrue(blocked.fs.delete(n))
        val blockedSummary = sync(blocked)
        assertTrue(blockedSummary.safetyBlocked)
        assertTrue("safety-blocked run must not verify/delete", blocked.remote.rangeGetCalls.isEmpty())
        assertTrue(blocked.remote.moveCalls.isEmpty())
        assertTrue(blocked.remote.files.containsKey("sync/a.txt"))
        assertTrue(blocked.remote.files.containsKey("sync/b.txt"))
        assertEquals(2, blocked.store.state.syncedFiles.size)
    }

    @Test
    fun emptyFilesVerifyPlainEncryptedAndChecksumPathsAndUnsupportedGetFailsSafe() {
        // Empty plain file via streaming fallback.
        val plain = EngineFixture()
        val plainRoot = plain.tree()
        val plainRule = plain.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        plain.fs.addFile(plainRoot, "empty.txt", ByteArray(0), modified = 500L)
        plain.remote.addFile("sync/empty.txt", ByteArray(0), modified = 500L)
        plain.setState(listOf(plainRule), settings = verifyOn)
        assertEquals(0, sync(plain).errors)
        assertEquals("BASELINE", plain.store.state.syncedFiles.single().direction)
        assertEquals(sha(""), plain.store.state.syncedFiles.single().localHash)
        assertEquals(1, plain.remote.rangeGetCalls.size)

        // Empty plain file with matching server checksum avoids body GET.
        val checksummed = EngineFixture()
        val checksummedRoot = checksummed.tree()
        val checksummedRule = checksummed.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        checksummed.fs.addFile(checksummedRoot, "empty.txt", ByteArray(0), modified = 500L)
        checksummed.remote.addFile("sync/empty.txt", ByteArray(0), modified = 500L)
        checksummed.remote.checksums["sync/empty.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(""),
        )
        checksummed.setState(listOf(checksummedRule), settings = verifyOn)
        assertEquals(0, sync(checksummed).errors)
        assertTrue(checksummed.remote.rangeGetCalls.isEmpty())

        // Empty encrypted file decrypts to empty plaintext and matches.
        val pass = "correct horse battery staple"
        val enc = EngineFixture()
        val encRoot = enc.tree()
        val encRule = enc.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        val emptyCipher = encrypt("", pass)
        enc.fs.addFile(encRoot, "empty.txt", ByteArray(0), modified = 500L)
        enc.remote.addFile("vault/empty.txt.enc", emptyCipher, modified = 500L)
        enc.setState(listOf(encRule), settings = verifyOn)
        assertEquals(0, sync(enc).errors)
        assertEquals(sha(""), enc.store.state.syncedFiles.single().localHash)
        assertEquals(1, enc.remote.rangeGetCalls.size)

        // Unsupported GET (405/501) fails closed without baseline/mutation.
        val unsupported = EngineFixture()
        val unsupportedRoot = unsupported.tree()
        val unsupportedRule = unsupported.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        unsupported.fs.addFile(unsupportedRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        unsupported.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        unsupported.remote.getErrors["sync/a.txt"] =
            com.webdavsync.sync.HttpStatusException(405, "GET sync/a.txt: method not allowed (405)")
        unsupported.setState(listOf(unsupportedRule), settings = verifyOn)
        val unsupportedSummary = sync(unsupported)
        assertEquals(1, unsupportedSummary.errors)
        assertTrue(unsupported.store.state.syncedFiles.isEmpty())
        assertTrue(unsupportedSummary.messages.any { it.contains("remote content verification failed") })
        assertTrue(noTemps(unsupported, unsupportedRoot))
    }

    // ---- review-fix coverage ------------------------------------------------

    @Test
    fun expiryVerificationPositiveDeleteMismatchAndUppercaseDisabledVsEnabled() {
        fun expiredFixture(
            content: String = "hello",
            storedHash: String = sha("hello"),
            settings: AppSettings = verifyOn,
        ): Pair<EngineFixture, FakeLocalFs.Node> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", deleteAfterDays = 7,
            )
            val node = f.fs.addFile(root, "a.txt", content.toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, node, syncedAt = f.now - 8 * day,
                        remoteSize = 5, localSize = 5, localModified = 500L,
                        remoteModified = 500L, localHash = storedHash,
                    ),
                ),
                settings = settings,
            )
            return f to node
        }

        // Verification enabled + fresh matching baseline hash deletes expired local.
        val (ok, okNode) = expiredFixture()
        val okSummary = sync(ok)
        assertEquals(0, okSummary.errors)
        assertEquals(1, okSummary.deletedExpired)
        assertFalse(okNode.exists())
        assertTrue(ok.store.state.syncedFiles.single().tombstone)

        // Verification enabled + same-size/same-mtime content edit blocks deletion.
        val (bad, badNode) = expiredFixture(content = "HELLO")
        val badSummary = sync(bad)
        assertEquals(1, badSummary.errors)
        assertEquals(0, badSummary.deletedExpired)
        assertTrue(badNode.exists())
        assertArrayEquals("HELLO".toByteArray(), badNode.content)
        assertFalse(bad.store.state.syncedFiles.single().tombstone)
        assertTrue(badSummary.messages.any { it.contains("content changed since sync") })

        // Non-canonical uppercase legacy hash: disabled mode keeps the
        // historical exact-string comparison (kept, no delete), while enabled
        // verification canonicalizes constant-time and deletes.
        val upper = sha("hello").uppercase(Locale.US)
        val (off, offNode) = expiredFixture(storedHash = upper, settings = AppSettings())
        val offSummary = sync(off)
        assertEquals(0, offSummary.errors)
        assertEquals(0, offSummary.deletedExpired)
        assertTrue(offNode.exists())
        assertFalse(off.store.state.syncedFiles.single().tombstone)
        assertTrue(offSummary.messages.any { it.contains("content changed since sync") })

        val (on, onNode) = expiredFixture(storedHash = upper, settings = verifyOn)
        val onSummary = sync(on)
        assertEquals(0, onSummary.errors)
        assertEquals(1, onSummary.deletedExpired)
        assertFalse(onNode.exists())
        assertTrue(on.store.state.syncedFiles.single().tombstone)
    }

    @Test
    fun unreadableLocalHashOpenInputExceptionUsesStandardVerificationFailure() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val payload = "hello".toByteArray()
        f.fs.addFile(root, "a.txt", payload, modified = 500L)
        f.remote.addFile("sync/a.txt", payload, modified = 500L)
        // Force the fresh MD5 local-digest path to open the local file.
        f.remote.checksums["sync/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.MD5, digestHex(ChecksumAlgorithm.MD5, payload),
        )
        f.setState(listOf(rule), settings = verifyOn)

        val throwingFs = object : LocalFs by f.fs {
            override fun openInput(node: FsNode): InputStream? {
                if (node.name == "a.txt") throw IOException("RAW_PROVIDER_SECRET")
                return f.fs.openInput(node)
            }
        }
        val summary = runBlocking {
            SyncEngine(f.deps.copy(fs = throwingFs)).runAll()
        }
        assertEquals(1, summary.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.remote.rangeGetCalls.isEmpty())
        assertTrue(summary.messages.any {
            it.contains("remote content verification failed for a.txt") &&
                it.contains("cannot read local file")
        })
        assertFalse(summary.messages.any { it.contains("RAW_PROVIDER_SECRET") })
        assertArrayEquals(payload, f.remote.files["sync/a.txt"])
        assertTrue(noTemps(f, root))
    }

    @Test
    fun replaceDownloadVerificationReadsLocalHashOnceAndKeepsSnapshotGuard() {
        // Match: one fresh pre-GET hash for baseline guard + expectedLocalHash,
        // plus the deliberate post-GET snapshot guard re-hash.
        val ok = EngineFixture()
        val okRoot = ok.tree()
        val okRule = ok.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val okLocal = ok.fs.addFile(okRoot, "a.txt", "OLD".toByteArray(), modified = 500L)
        ok.remote.addFile("sync/a.txt", "NEW-REMOTE".toByteArray(), modified = 700L)
        ok.remote.etags["sync/a.txt"] = "\"e2\""
        ok.setState(
            listOf(okRule),
            listOf(
                ok.record(
                    okRule, okLocal, relativePath = "a.txt", syncedAt = ok.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val okSummary = sync(ok)
        assertEquals(0, okSummary.errors)
        assertEquals(1, okSummary.downloaded)
        assertEquals(2, ok.fs.openInputAttemptsByName["a.txt"])
        val replaced = ok.fs.children(okRoot).single { it.name == "a.txt" } as FakeLocalFs.Node
        assertArrayEquals("NEW-REMOTE".toByteArray(), replaced.content)

        // Mismatch guard fails after exactly one pre-GET local read.
        val bad = EngineFixture()
        val badRoot = bad.tree()
        val badRule = bad.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val badLocal = bad.fs.addFile(badRoot, "a.txt", "OLD".toByteArray(), modified = 500L)
        badLocal.content = "NEW".toByteArray() // same size + mtime, edited locally
        bad.remote.addFile("sync/a.txt", "REMOTE".toByteArray(), modified = 700L)
        bad.remote.etags["sync/a.txt"] = "\"e2\""
        bad.setState(
            listOf(badRule),
            listOf(
                bad.record(
                    badRule, badLocal, relativePath = "a.txt", syncedAt = bad.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val badSummary = sync(bad)
        assertEquals(1, badSummary.conflicts)
        assertEquals(1, bad.fs.openInputAttemptsByName["a.txt"])
        assertArrayEquals("NEW".toByteArray(), badLocal.content)

        // Local change during GET is still caught by the post-GET snapshot
        // guard using the same expectedLocalHash.
        val race = EngineFixture()
        val raceRoot = race.tree()
        val raceRule = race.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val raceLocal = race.fs.addFile(raceRoot, "a.txt", "OLD".toByteArray(), modified = 500L)
        race.remote.addFile("sync/a.txt", "NEW-REMOTE".toByteArray(), modified = 700L)
        race.remote.etags["sync/a.txt"] = "\"e2\""
        race.setState(
            listOf(raceRule),
            listOf(
                race.record(
                    raceRule, raceLocal, relativePath = "a.txt", syncedAt = race.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        race.remote.beforeGet = { path ->
            if (path == "sync/a.txt") raceLocal.content = "NEW".toByteArray()
        }
        val raceSummary = sync(race)
        assertEquals(1, raceSummary.errors)
        assertArrayEquals("NEW".toByteArray(), raceLocal.content)
        assertTrue(race.fs.children(raceRoot).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals(sha("OLD"), race.store.state.syncedFiles.single().localHash)
        assertTrue(noTemps(race, raceRoot))
    }

    @Test
    fun pauseDuringDestructiveVerificationClearsProgressAndSkipsMutation() {
        // Remote delete pause after successful pre-delete verification.
        val del = EngineFixture()
        val delRoot = del.tree()
        val delRule = del.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        val delLocal = del.fs.addFile(delRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        del.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
        del.remote.etags["sync/gone.txt"] = "\"e1\""
        del.setState(
            listOf(delRule),
            listOf(
                del.record(
                    delRule, delLocal, relativePath = "gone.txt", syncedAt = del.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(del.fs.delete(delLocal))
        val delControl = TransferControl()
        val delSnapshots = mutableListOf<SyncProgressSnapshot>()
        val delListenerTracker = TransferProgressTracker(
            clock = { del.now }, minUpdateIntervalMs = 0L, listener = { delSnapshots += it },
        )
        del.remote.openGetRangeHandler = { _, bytes ->
            delControl.requestPause()
            RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
        }
        val delSummary = runBlocking {
            SyncEngine(deps = del.deps, progress = delListenerTracker, control = delControl).runAll()
        }
        assertTrue(delSummary.paused)
        assertEquals(0, delSummary.errors)
        assertTrue(del.remote.moveCalls.isEmpty())
        assertTrue(del.remote.files.containsKey("sync/gone.txt"))
        assertTrue(del.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertTrue(del.store.state.syncedFiles.single().localHash == sha("REMOTE"))
        val delLatest = delListenerTracker.latest()
        assertEquals(SyncPhase.PAUSED, delLatest.phase)
        assertNull(delLatest.currentRelativePath)
        assertNull(delLatest.currentFileTotal)
        assertEquals(0L, delLatest.currentFileBytes)
        assertEquals(0, delLatest.errors)
        assertEquals(0, delLatest.filesCompleted)
        assertEquals(0L, delLatest.bytesTransferred)
        assertTrue(delSnapshots.last().let {
            it.phase == SyncPhase.PAUSED && it.currentRelativePath == null &&
                it.filesCompleted == 0 && it.bytesTransferred == 0L
        })

        // Replace upload pause after successful pre-replace verification.
        val rep = EngineFixture()
        val repRoot = rep.tree()
        val repRule = rep.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true, allowMassDeletes = true,
        )
        val repLocal = rep.fs.addFile(repRoot, "a.txt", "NEW".toByteArray(), modified = 900L)
        rep.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        rep.remote.etags["sync/a.txt"] = "\"e1\""
        rep.setState(
            listOf(repRule),
            listOf(
                rep.record(
                    repRule, repLocal, relativePath = "a.txt", syncedAt = rep.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        val repControl = TransferControl()
        val repTracker = TransferProgressTracker(clock = { rep.now }, minUpdateIntervalMs = 0L)
        rep.remote.openGetRangeHandler = { _, bytes ->
            repControl.requestPause()
            RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
        }
        val repSummary = runBlocking {
            SyncEngine(deps = rep.deps, progress = repTracker, control = repControl).runAll()
        }
        assertTrue(repSummary.paused)
        assertEquals(0, repSummary.errors)
        assertEquals(0, repSummary.uploaded)
        assertTrue(rep.remote.putReplaceCalls.isEmpty())
        assertTrue(rep.remote.moveCalls.isEmpty())
        assertArrayEquals("OLD".toByteArray(), rep.remote.files["sync/a.txt"])
        assertEquals(sha("OLD"), rep.store.state.syncedFiles.single().localHash)
        val repLatest = repTracker.latest()
        assertEquals(SyncPhase.PAUSED, repLatest.phase)
        assertNull(repLatest.currentRelativePath)
        assertNull(repLatest.currentFileTotal)
        assertEquals(0L, repLatest.currentFileBytes)
        assertEquals(0, repLatest.errors)
        assertEquals(0, repLatest.filesCompleted)
        assertEquals(0L, repLatest.bytesTransferred)
    }

    @Test
    fun cancelDuringDestructiveVerificationAbandonsProgressWithoutFalseCompletion() {
        fun deleteFixture(requestStop: (TransferControl) -> Unit): Pair<EngineFixture, Pair<TransferProgressTracker, RunSummary>> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val local = f.fs.addFile(root, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
            f.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
            f.remote.etags["sync/gone.txt"] = "\"e1\""
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, local, relativePath = "gone.txt", syncedAt = f.now - 1000L,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                    ),
                ),
                settings = verifyOn,
            )
            assertTrue(f.fs.delete(local))
            val control = TransferControl()
            val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
            f.remote.openGetRangeHandler = { _, bytes ->
                requestStop(control)
                RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
            }
            val summary = runBlocking {
                SyncEngine(deps = f.deps, progress = tracker, control = control).runAll()
            }
            return f to (tracker to summary)
        }

        fun replaceFixture(requestStop: (TransferControl) -> Unit): Pair<EngineFixture, Pair<TransferProgressTracker, RunSummary>> {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateEdits = true, allowMassDeletes = true,
            )
            val local = f.fs.addFile(root, "a.txt", "NEW".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
            f.remote.etags["sync/a.txt"] = "\"e1\""
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, local, relativePath = "a.txt", syncedAt = f.now - 1000L,
                        remoteSize = 3, localSize = 3, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                    ),
                ),
                settings = verifyOn,
            )
            val control = TransferControl()
            val tracker = TransferProgressTracker(clock = { f.now }, minUpdateIntervalMs = 0L)
            f.remote.openGetRangeHandler = { _, bytes ->
                requestStop(control)
                RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
            }
            val summary = runBlocking {
                SyncEngine(deps = f.deps, progress = tracker, control = control).runAll()
            }
            return f to (tracker to summary)
        }

        // Cancel both delete-remote and replace-upload guard paths at pause/cancel boundary.
        val (del, delResult) = deleteFixture { it.requestCancel() }
        val (delTracker, delSummary) = delResult
        assertTrue(delSummary.cancelled)
        assertFalse(delSummary.paused)
        assertEquals(0, delSummary.errors)
        assertTrue(del.remote.moveCalls.isEmpty())
        assertTrue(del.remote.files.containsKey("sync/gone.txt"))
        val delLatest = delTracker.latest()
        assertEquals(SyncPhase.CANCELLED, delLatest.phase)
        assertNull(delLatest.currentRelativePath)
        assertNull(delLatest.currentFileTotal)
        assertEquals(0L, delLatest.currentFileBytes)
        assertEquals(0, delLatest.filesCompleted)
        assertEquals(0L, delLatest.bytesTransferred)

        val (rep, repResult) = replaceFixture { it.requestCancel() }
        val (repTracker, repSummary) = repResult
        assertTrue(repSummary.cancelled)
        assertFalse(repSummary.paused)
        assertEquals(0, repSummary.errors)
        assertEquals(0, repSummary.uploaded)
        assertTrue(rep.remote.putReplaceCalls.isEmpty())
        assertTrue(rep.remote.moveCalls.isEmpty())
        assertArrayEquals("OLD".toByteArray(), rep.remote.files["sync/a.txt"])
        val repLatest = repTracker.latest()
        assertEquals(SyncPhase.CANCELLED, repLatest.phase)
        assertNull(repLatest.currentRelativePath)
        assertNull(repLatest.currentFileTotal)
        assertEquals(0L, repLatest.currentFileBytes)
        assertEquals(0, repLatest.filesCompleted)
        assertEquals(0L, repLatest.bytesTransferred)
    }

    @Test
    fun baselineStopDrainsCollectedVerificationMismatchAndError() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        val a = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        val b = f.fs.addFile(root, "b.txt", "hello".toByteArray(), modified = 500L)
        val c = f.fs.addFile(root, "c.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/b.txt", "HELLO".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "hello".toByteArray(), modified = 500L)
        f.remote.checksums["sync/b.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("HELLO"),
        )
        f.setState(listOf(rule), settings = verifyOn)

        val control = TransferControl()
        f.fs.openInputPredicate = { it.name == "a.txt" }
        f.fs.onOpenInput = { node -> if (node.name == "c.txt") control.requestPause() }
        val summary = runBlocking {
            SyncEngine(deps = f.deps, control = control).runAll()
        }
        assertTrue(summary.paused)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.conflicts)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.remote.rangeGetCalls.isEmpty())
        assertTrue(summary.messages.any { it.contains("verification failed for a.txt") })
        assertTrue(summary.messages.any {
            it.contains("verification mismatch for b.txt") &&
                it.contains("did not create a baseline record")
        })
        assertTrue(summary.messages.any { it.contains("conflict (kept both sides) b.txt") })
        val log = f.store.state.logs.single()
        assertEquals(com.webdavsync.data.LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("a.txt"))
        assertTrue(log.message.contains("b.txt"))
        assertArrayEquals("hello".toByteArray(), a.content)
        assertArrayEquals("hello".toByteArray(), b.content)
        assertArrayEquals("hello".toByteArray(), c.content)
        assertArrayEquals("HELLO".toByteArray(), f.remote.files["sync/b.txt"])
    }

    @Test
    fun verificationGetPartialInvalidResponseAndUnsatisfiableFailClosed() {
        fun fixture(): EngineFixture {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
            f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
            f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
            f.setState(listOf(rule), settings = verifyOn)
            return f
        }

        // 206 Partial on a plain offset-0 verification GET.
        val partial = fixture()
        partial.remote.openGetRangeHandler = { _, bytes ->
            val data = bytes!!
            RangeGetResult.Partial(
                body = data.toResponseBody("application/octet-stream".toMediaType()),
                start = 0L,
                endInclusive = data.size - 1L,
                total = data.size.toLong(),
            )
        }
        val partialSummary = sync(partial)
        assertEquals(1, partialSummary.errors)
        assertEquals(0, partialSummary.conflicts)
        assertTrue(partial.store.state.syncedFiles.isEmpty())
        assertTrue(partialSummary.messages.any { it.contains("unexpected partial response") })
        assertArrayEquals("hello".toByteArray(), partial.remote.files["sync/a.txt"])

        // Malformed Content-Range surfaces as InvalidResponseException from the
        // client and fails verification without creating a baseline.
        val malformed = fixture()
        malformed.remote.openGetRangeHandler = { call, _ ->
            throw InvalidResponseException(
                "GET ${call.path}: invalid or missing Content-Range header on 206 response",
            )
        }
        val malformedSummary = sync(malformed)
        assertEquals(1, malformedSummary.conflicts)
        assertTrue(malformed.store.state.syncedFiles.isEmpty())
        assertTrue(malformedSummary.messages.any {
            it.contains("remote content verification mismatch for a.txt") &&
                it.contains("Content-Range")
        })
        assertTrue(noTemps(malformed, malformed.fs.roots.values.first()))

        // 416 Unsatisfiable fails closed as verification error.
        val unsatisfiable = fixture()
        unsatisfiable.remote.openGetRangeHandler = { _, bytes ->
            RangeGetResult.Unsatisfiable(
                total = bytes!!.size.toLong(),
                message = "GET sync/a.txt: requested range is not satisfiable (416)",
            )
        }
        val unSummary = sync(unsatisfiable)
        assertEquals(1, unSummary.errors)
        assertTrue(unsatisfiable.store.state.syncedFiles.isEmpty())
        assertTrue(unSummary.messages.any { it.contains("unsatisfiable") })
        assertArrayEquals("hello".toByteArray(), unsatisfiable.remote.files["sync/a.txt"])
    }

    @Test
    fun verificationMalformedEtagTruncatedBodyAndUnknownLengthCapFailClosed() {
        // Malformed listing ETag fails before any GET.
        val etag = EngineFixture()
        val etagRoot = etag.tree()
        val etagRule = etag.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        etag.fs.addFile(etagRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        etag.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        etag.remote.etags["sync/a.txt"] = "not-a-quoted-etag"
        etag.setState(listOf(etagRule), settings = verifyOn)
        val etagSummary = sync(etag)
        assertEquals(1, etagSummary.errors)
        assertTrue(etag.remote.rangeGetCalls.isEmpty())
        assertTrue(etag.store.state.syncedFiles.isEmpty())
        assertTrue(etagSummary.messages.any { it.contains("malformed remote ETag") })

        // Truncated body (clean EOF shorter than expected listing size) conflicts.
        val trunc = EngineFixture()
        val truncRoot = trunc.tree()
        val truncRule = trunc.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        trunc.fs.addFile(truncRoot, "a.txt", "hello".toByteArray(), modified = 500L)
        trunc.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        trunc.setState(listOf(truncRule), settings = verifyOn)
        trunc.remote.openGetRangeHandler = { _, bytes ->
            RangeGetResult.Full(
                scriptedResponseBody(bytes!!, deliverBytes = 2),
            )
        }
        val truncSummary = sync(trunc)
        assertEquals(1, truncSummary.conflicts)
        assertTrue(trunc.store.state.syncedFiles.isEmpty())
        assertTrue(truncSummary.messages.any { it.contains("size mismatch") })
        assertArrayEquals("hello".toByteArray(), trunc.remote.files["sync/a.txt"])

        // Unknown-length encrypted remote whose response body exceeds the
        // bounded unknown-length verification cap fails closed before reading.
        val pass = "correct horse battery staple"
        val cap = EngineFixture()
        val capRoot = cap.tree()
        val capRule = cap.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
        )
        cap.fs.addFile(capRoot, "a.txt", "secret".toByteArray(), modified = 500L)
        cap.remote.addFile("vault/a.txt.enc", encrypt("secret", pass), modified = 500L)
        cap.remote.listedSizes["vault/a.txt.enc"] = -1L
        cap.setState(listOf(capRule), settings = verifyOn)
        cap.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.Full(object : ResponseBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = SyncEngine.MAX_UNKNOWN_REMOTE_BYTES + 1L
                override fun source(): BufferedSource = Buffer().write(ByteArray(0))
            })
        }
        val capSummary = sync(cap)
        assertEquals(1, capSummary.errors)
        assertTrue(cap.store.state.syncedFiles.isEmpty())
        assertTrue(capSummary.messages.any { it.contains("exceeds verification limit") })
        assertTrue(noTemps(cap, capRoot))
    }

    @Test
    fun encryptedWrongPassphraseAuthTagPaddingFailAndPaddedWds4Verifies() {
        val pass = "correct horse battery staple"
        val plain = "secret payload"
        fun encryptedFixture(cipher: ByteArray, rulePass: String, padded: Boolean = false): EngineFixture {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true,
                passphrase = rulePass, padEncryptedSizes = padded,
            )
            f.fs.addFile(root, "a.txt", plain.toByteArray(), modified = 500L)
            f.remote.addFile("vault/a.txt.enc", cipher, modified = 500L)
            f.setState(listOf(rule), settings = verifyOn)
            return f
        }

        // Wrong passphrase fails decryption closed (no baseline, no temp).
        val wrong = encryptedFixture(encrypt(plain, "different passphrase"), pass)
        val wrongSummary = sync(wrong)
        assertEquals(1, wrongSummary.errors)
        assertEquals(0, wrongSummary.conflicts)
        assertTrue(wrong.store.state.syncedFiles.isEmpty())
        assertTrue(wrongSummary.messages.any { it.contains("cannot decrypt remote content") })
        assertTrue(noTemps(wrong, wrong.fs.roots.values.first()))

        // Tampered authentication tag fails closed.
        val goodCipher = encrypt(plain, pass)
        val badTag = goodCipher.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        val tag = encryptedFixture(badTag, pass)
        val tagSummary = sync(tag)
        assertEquals(1, tagSummary.errors)
        assertTrue(tag.store.state.syncedFiles.isEmpty())
        assertTrue(tagSummary.messages.any { it.contains("cannot decrypt remote content") })

        // Validly authenticated WDS4 with non-zero padding is rejected.
        val badPadOut = ByteArrayOutputStream()
        FileCrypto.encryptPaddedWithParams(
            ByteArrayInputStream(plain.toByteArray()), badPadOut, pass,
            iterations = 10_000, salt = ByteArray(16) { 1 }, baseNonce = ByteArray(8) { 2 },
            plainSize = plain.toByteArray().size.toLong(), paddingByte = 1,
        )
        val padding = encryptedFixture(badPadOut.toByteArray(), pass, padded = true)
        val paddingSummary = sync(padding)
        assertEquals(1, paddingSummary.errors)
        assertTrue(padding.store.state.syncedFiles.isEmpty())
        assertTrue(paddingSummary.messages.any { it.contains("cannot decrypt remote content") })

        // Valid padded WDS4 verifies by streaming/decrypting (even with wire checksum).
        val paddedOut = ByteArrayOutputStream()
        FileCrypto.encryptPadded(
            ByteArrayInputStream(plain.toByteArray()), paddedOut, pass, plain.toByteArray().size.toLong(),
        )
        val paddedCipher = paddedOut.toByteArray()
        val valid = encryptedFixture(paddedCipher, pass, padded = true)
        valid.remote.etags["vault/a.txt.enc"] = "\"e1\""
        valid.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(paddedCipher),
        )
        val validSummary = sync(valid)
        assertEquals(0, validSummary.errors)
        assertEquals(0, validSummary.conflicts)
        assertEquals(1, valid.remote.rangeGetCalls.size)
        val record = valid.store.state.syncedFiles.single()
        assertEquals("BASELINE", record.direction)
        assertEquals(sha(plain), record.localHash)
        assertTrue(noTemps(valid, valid.fs.roots.values.first()))
    }

    @Test
    fun destructiveMd5AndSha512ChecksumsUseStreamingFallback() {
        for (algorithm in listOf(ChecksumAlgorithm.MD5, ChecksumAlgorithm.SHA512)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                propagateDeletions = true, allowMassDeletes = true,
            )
            val payload = "REMOTE".toByteArray()
            val dummy = f.fs.addFile(root, "gone.txt", payload, modified = 500L)
            f.remote.addFile("sync/gone.txt", payload, modified = 500L)
            f.remote.etags["sync/gone.txt"] = "\"e1\""
            f.remote.checksums["sync/gone.txt"] = ServerChecksum(
                algorithm, digestHex(algorithm, payload),
            )
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, dummy, relativePath = "gone.txt", syncedAt = f.now - 1000L,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha(payload),
                    ),
                ),
                settings = verifyOn,
            )
            assertTrue(f.fs.delete(dummy))
            val summary = sync(f)
            assertEquals("$algorithm errors", 0, summary.errors)
            assertEquals("$algorithm must stream for recorded-baseline proof", 1, f.remote.rangeGetCalls.size)
            assertFalse(f.remote.files.containsKey("sync/gone.txt"))
            assertTrue(f.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        }
    }

    @Test
    fun conflictingDuplicateChecksumsFailClosedAndIdenticalDuplicatesVerify() {
        val pass = "correct horse battery staple"
        val plain = "secret payload"
        val cipher = encrypt(plain, pass)

        fun encryptedFixture(): EngineFixture {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "vault", encryption = true, passphrase = pass,
            )
            f.fs.addFile(root, "a.txt", plain.toByteArray(), modified = 500L)
            f.remote.addFile("vault/a.txt.enc", cipher, modified = 500L)
            f.setState(listOf(rule), settings = verifyOn)
            return f
        }

        // Listing and response Digest agree on algorithm but disagree on value.
        val conflict = encryptedFixture()
        conflict.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(cipher),
        )
        conflict.remote.getResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        }
        val conflictSummary = sync(conflict)
        assertEquals(1, conflictSummary.conflicts)
        assertTrue(conflict.store.state.syncedFiles.isEmpty())
        assertTrue(conflictSummary.messages.any {
            it.contains("contradictory server checksum metadata") && it.contains("sha-256")
        })
        assertArrayEquals(cipher, conflict.remote.files["vault/a.txt.enc"])

        // Identical duplicate checksum values dedupe and verify normally.
        val identical = encryptedFixture()
        identical.remote.checksums["vault/a.txt.enc"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha(cipher),
        )
        identical.remote.getResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.SHA256, sha(cipher))
        }
        val identicalSummary = sync(identical)
        assertEquals(0, identicalSummary.errors)
        assertEquals(0, identicalSummary.conflicts)
        assertEquals("BASELINE", identical.store.state.syncedFiles.single().direction)

        // Plain destructive path streaming fallback also rejects contradictory
        // MD5 listing vs response metadata and blocks deletion.
        val del = EngineFixture()
        val delRoot = del.tree()
        val delRule = del.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        )
        val payload = "REMOTE".toByteArray()
        val dummy = del.fs.addFile(delRoot, "gone.txt", payload, modified = 500L)
        del.remote.addFile("sync/gone.txt", payload, modified = 500L)
        del.remote.etags["sync/gone.txt"] = "\"e1\""
        del.remote.checksums["sync/gone.txt"] = ServerChecksum(
            ChecksumAlgorithm.MD5, digestHex(ChecksumAlgorithm.MD5, payload),
        )
        del.remote.getResponseChecksum = { _, _ ->
            ServerChecksum(ChecksumAlgorithm.MD5, "0".repeat(32))
        }
        del.setState(
            listOf(delRule),
            listOf(
                del.record(
                    delRule, dummy, relativePath = "gone.txt", syncedAt = del.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha(payload),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(del.fs.delete(dummy))
        val delSummary = sync(del)
        assertEquals(1, delSummary.errors)
        assertTrue(del.remote.moveCalls.isEmpty())
        assertTrue(del.remote.files.containsKey("sync/gone.txt"))
        assertTrue(delSummary.messages.any { it.contains("contradictory server checksum metadata") })
    }

    @Test
    fun verificationGetRetriesAreNotCountedInDestructiveDiagnostics() {
        // Delete remote: verification GET increments client retry counter; the
        // DELETE transfer diagnostic must still report zero mutation retries.
        val del = EngineFixture()
        val delRoot = del.tree()
        val delRule = del.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateDeletions = true, allowMassDeletes = true,
        )
        val delLocal = del.fs.addFile(delRoot, "gone.txt", "REMOTE".toByteArray(), modified = 500L)
        del.remote.addFile("sync/gone.txt", "REMOTE".toByteArray(), modified = 500L)
        del.remote.etags["sync/gone.txt"] = "\"e1\""
        del.setState(
            listOf(delRule),
            listOf(
                del.record(
                    delRule, delLocal, relativePath = "gone.txt", syncedAt = del.now - 1000L,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("REMOTE"),
                ),
            ),
            settings = verifyOn,
        )
        assertTrue(del.fs.delete(delLocal))
        del.remote.openGetRangeHandler = { _, bytes ->
            del.remote.reportedRetryCount += 1
            RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
        }
        val delSummary = sync(del)
        assertEquals(0, delSummary.errors)
        val delDiag = del.store.state.transferDiagnostics.single { it.direction == "DELETE" }
        assertEquals(0, delDiag.retries)
        assertEquals(1, delDiag.attempts)
        assertEquals(1, del.remote.reportedRetryCount)

        // Replace upload: same accounting for the UPLOAD diagnostic.
        val rep = EngineFixture()
        val repRoot = rep.tree()
        val repRule = rep.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            propagateEdits = true, allowMassDeletes = true,
        )
        val repLocal = rep.fs.addFile(repRoot, "a.txt", "NEW".toByteArray(), modified = 900L)
        rep.remote.addFile("sync/a.txt", "OLD".toByteArray(), modified = 500L)
        rep.remote.etags["sync/a.txt"] = "\"e1\""
        rep.setState(
            listOf(repRule),
            listOf(
                rep.record(
                    repRule, repLocal, relativePath = "a.txt", syncedAt = rep.now - 1000L,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("OLD"),
                ),
            ),
            settings = verifyOn,
        )
        rep.remote.openGetRangeHandler = { _, bytes ->
            rep.remote.reportedRetryCount += 1
            RangeGetResult.Full(bytes!!.toResponseBody("application/octet-stream".toMediaType()))
        }
        val repSummary = sync(rep)
        assertEquals(0, repSummary.errors)
        assertEquals(1, repSummary.uploaded)
        val repDiag = rep.store.state.transferDiagnostics.single { it.direction == "UPLOAD" }
        assertEquals(0, repDiag.retries)
        assertEquals(1, repDiag.attempts)
        assertEquals(1, rep.remote.reportedRetryCount)
    }

    @Test
    fun baselineMismatchWithKeepBothConflictCopiesStaysProtectedWithoutCopy() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            keepBothConflictCopies = true, propagateEdits = true, allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "HELLO".toByteArray(), modified = 500L)
        f.remote.checksums["sync/a.txt"] = ServerChecksum(
            ChecksumAlgorithm.SHA256, sha("HELLO"),
        )
        f.setState(listOf(rule), settings = verifyOn)
        val summary = sync(f)
        assertEquals(1, summary.conflicts)
        assertEquals(0, summary.errors)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.downloaded)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.fs.children(root).none { (it.name ?: "").contains("conflict-phone") })
        assertTrue(f.remote.files.keys.none { it.contains("conflict-phone") })
        assertArrayEquals("hello".toByteArray(), local.content)
        assertArrayEquals("HELLO".toByteArray(), f.remote.files["sync/a.txt"])
        assertTrue(summary.messages.any { it.contains("verification mismatch for a.txt") })
    }

    @Test
    fun conflictCopyRestoreWorksWithVerificationEnabled() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            keepBothConflictCopies = true, propagateEdits = true, allowMassDeletes = true,
        )
        val local = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 600L)
        val remoteContent = "server version".toByteArray()
        f.remote.addFile("sync/c.txt", remoteContent, modified = 700L)
        f.remote.etags["sync/c.txt"] = "\"e2\""
        f.setState(listOf(rule), settings = verifyOn)
        val summary = sync(f)
        assertEquals(0, summary.errors)
        assertEquals(1, summary.uploaded)
        assertEquals(1, summary.downloaded)
        val canonical = f.fs.children(root).single { it.isFile && it.name == "c.txt" } as FakeLocalFs.Node
        assertArrayEquals(remoteContent, canonical.content)
        val copyRemote = f.remote.files.keys.single { it.startsWith("sync/c.conflict-phone-") && it.endsWith(".txt") }
        assertArrayEquals("phone".toByteArray(), f.remote.files[copyRemote])
        assertTrue(f.store.state.syncedFiles.any { it.relativePath.startsWith("c.conflict-phone-") })
        val canonicalRecord = f.store.state.syncedFiles.single { it.relativePath == "c.txt" }
        assertEquals(sha(remoteContent), canonicalRecord.localHash)
        assertTrue(noTemps(f, root))
    }

    @Test
    fun verificationGetDoesNotEmitProgressListenerFileCallbacks() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync")
        f.fs.addFile(root, "a.txt", "hello".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "hello".toByteArray(), modified = 500L)
        f.setState(listOf(rule), settings = verifyOn)
        val snapshots = mutableListOf<SyncProgressSnapshot>()
        val tracker = TransferProgressTracker(
            clock = { f.now },
            minUpdateIntervalMs = 0L,
            listener = { snapshots += it },
        )
        val summary = runBlocking { SyncEngine(deps = f.deps, progress = tracker).runAll() }
        assertEquals(0, summary.errors)
        assertEquals(0, summary.conflicts)
        assertEquals(1, f.remote.rangeGetCalls.size)
        assertEquals("BASELINE", f.store.state.syncedFiles.single().direction)
        assertEquals(0L, f.store.state.runMetrics.last().bytesDownloaded)
        assertTrue(f.store.state.transferDiagnostics.isEmpty())
        assertTrue(snapshots.isNotEmpty())
        assertTrue(
            "verification GET must not emit transfer/file progress callbacks: $snapshots",
            snapshots.none { snapshot ->
                snapshot.phase == SyncPhase.UPLOADING ||
                    snapshot.phase == SyncPhase.DOWNLOADING ||
                    snapshot.phase == SyncPhase.DELETING ||
                    snapshot.currentRelativePath != null ||
                    snapshot.currentFileBytes != 0L
            },
        )
    }

}
