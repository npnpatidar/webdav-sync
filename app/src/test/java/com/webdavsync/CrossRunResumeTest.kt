package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncMode
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.ResumeKeyProvider
import com.webdavsync.sync.ResumeSidecar
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Cross-run resume for resumable (strong ETag + known listing size) downloads. */
class CrossRunResumeTest {

    private val hour = 60L * 60L * 1000L
    private val day = 24L * hour

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(bytes: ByteArray): String = ContentHash.sha256(ByteArrayInputStream(bytes))

    private val defaultProfile = ServerProfile(
        "p1", "Home", "https://dav.example.com/dav", "me", "pw-password",
    )
    private val defaultTreeUri =
        "content://com.android.externalstorage.documents/tree/" + pctEncode("primary:Test")

    private fun keyFor(
        ruleId: String,
        relativePath: String,
        remotePath: String,
        profile: ServerProfile = defaultProfile,
        localTreeUri: String = defaultTreeUri,
    ): String = SyncEngine.resumeBindingFor(
        ruleId = ruleId,
        profileId = profile.id,
        profileBaseUrl = profile.baseUrl,
        profileUsername = profile.username,
        profileAuth = profile.auth.name,
        localTreeUri = localTreeUri,
        relativePath = relativePath,
        remotePath = remotePath,
    )

    private fun tempName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-part-" + SyncEngine.resumeKeyFor(ruleId, relativePath, remotePath)

    private fun sidecarName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-resume-" + SyncEngine.resumeKeyFor(ruleId, relativePath, remotePath)

    private fun rewriteSidecar(
        f: EngineFixture,
        root: FakeLocalFs.Node,
        ruleId: String,
        relativePath: String,
        remotePath: String,
        metadata: ResumeSidecar.Metadata,
        key: ByteArray = testResumeKey,
    ) {
        val node = (f.fs.children(root).firstOrNull {
            it.isFile && it.name == sidecarName(ruleId, relativePath, remotePath)
        } ?: f.fs.addFile(root, sidecarName(ruleId, relativePath, remotePath)))
            as FakeLocalFs.Node
        val bytes = ResumeSidecar.encode(metadata, key)
        assertNotNull("valid test sidecar must encode", bytes)
        node.content = bytes!!
    }

    private fun decodeSidecar(f: EngineFixture, root: FakeLocalFs.Node, ruleId: String, relativePath: String, remotePath: String): ResumeSidecar.Metadata {
        val node = f.fs.children(root).single {
            it.isFile && it.name == sidecarName(ruleId, relativePath, remotePath)
        } as FakeLocalFs.Node
        val result = ResumeSidecar.decode(node.content, testResumeKey)
        assertTrue("sidecar must decode as valid v2: $result", result is ResumeSidecar.DecodeResult.Valid)
        return (result as ResumeSidecar.DecodeResult.Valid).metadata
    }

    private fun hasResumeResidue(f: EngineFixture, name: String = ""): Boolean =
        f.fs.allNodes.any {
            it.existsFlag && ((it.name ?: "").startsWith(".wds-part-") ||
                (it.name ?: "").startsWith(".wds-resume-")) &&
                (name.isEmpty() || it.name == name)
        }

    private fun partialThen503(
        f: EngineFixture,
        content: ByteArray,
        deliverBytes: Int,
        path: String,
    ) {
        var first = true
        f.remote.openGetRangeHandler = { _, _ ->
            if (first) {
                first = false
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = deliverBytes, error = IOException("reset")),
                )
            } else {
                throw HttpStatusException(503, "GET $path: server unavailable or in maintenance mode (503)")
            }
        }
    }

    private fun encryptedWds4(plain: ByteArray, pass: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.encryptPadded(ByteArrayInputStream(plain), out, pass, plain.size.toLong())
        return out.toByteArray()
    }

    @Test
    fun crossRunResumeAfterRetryableExhaustionResumesAtOffsetAndCleansUp() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")

        val s1 = sync(f.engine)
        assertEquals(0, s1.downloaded)
        assertEquals(1, s1.errors)
        assertEquals(SyncEngine.MAX_DOWNLOAD_ATTEMPTS, f.remote.rangeGetCalls.size)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val temp = f.fs.children(root).single { it.name == tempName(rule.id, "a.bin", "sync/a.bin") }
        val sidecar = f.fs.children(root).single { it.name == sidecarName(rule.id, "a.bin", "sync/a.bin") }
        assertEquals(6, (temp as FakeLocalFs.Node).content.size)
        val sidecarText = String((sidecar as FakeLocalFs.Node).content, Charsets.UTF_8)
        assertTrue(sidecarText.contains("v=2"))
        assertTrue(sidecarText.contains("size=16"))
        assertTrue(sidecarText.contains("enc=0"))
        assertFalse("sidecar must not leak plaintext name", sidecarText.contains("a.bin"))
        assertFalse("sidecar must not leak content", sidecarText.contains("0123456789"))
        assertFalse("sidecar must not leak profile password", sidecarText.contains("pw-password"))
        assertFalse("sidecar must not leak profile account", sidecarText.contains("dav.example.com"))
        val meta = decodeSidecar(f, root, rule.id, "a.bin", "sync/a.bin")
        assertEquals(6L, meta.receivedBytes)
        assertEquals(16L, meta.expectedSize)
        assertEquals(sha(content.copyOf(6)), meta.sha256)
        assertEquals(keyFor(rule.id, "a.bin", "sync/a.bin"), meta.bindingId)

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertTrue(f.remote.rangeGetCalls.isNotEmpty())
        assertTrue(f.remote.rangeGetCalls.first().offset > 0L)
        assertEquals(6L, f.remote.rangeGetCalls.first().offset)
        assertEquals("\"e1\"", f.remote.rangeGetCalls.first().ifRangeEtag)
        assertNull(f.remote.rangeGetCalls.first().ifMatchEtag)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-resume-") })
        val record = f.store.state.syncedFiles.single()
        assertEquals(sha(content), record.localHash)
        assertEquals(content.size.toLong(), record.localSize)
        assertEquals(16L, record.remoteSize)
        assertTrue("successful resume must report resumeUsed", f.store.state.transferDiagnostics.last().resumeUsed)
    }

    @Test
    fun changedEtagInvalidatesSidecarAndStartsFreshWithNewContent() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val oldContent = "old-0123456789AB".toByteArray()
        val newContent = "NEW-abcdefghijkl".toByteArray()
        f.remote.addFile("sync/a.bin", oldContent)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, oldContent, deliverBytes = 6, path = "sync/a.bin")

        val s1 = sync(f.engine)
        assertEquals(1, s1.errors)
        assertTrue(f.fs.children(root).any { (it.name ?: "").startsWith(".wds-resume-") })

        f.remote.files["sync/a.bin"] = newContent
        f.remote.etags["sync/a.bin"] = "\"e2\""
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        assertNull(f.remote.rangeGetCalls.first().ifRangeEtag)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(newContent, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertEquals(sha(newContent), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun changedListingSizeInvalidatesSidecarAndStartsFresh() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val oldContent = "0123456789ABCDEF".toByteArray()
        val newContent = "a-longer-replacement-content".toByteArray()
        f.remote.addFile("sync/a.bin", oldContent)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, oldContent, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)

        f.remote.files["sync/a.bin"] = newContent
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(newContent, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun weakOrMissingEtagOrUnknownSizeNeverCreatesSidecarAndCleansTemp() {
        data class Case(val etag: String?, val listedSize: Long?)
        val cases = listOf(
            Case("W/\"e1\"", null),
            Case(null, null),
            Case("\"e1\"", -1L),
        )
        for ((index, case) in cases.withIndex()) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "0123456789".toByteArray()
            f.remote.addFile("sync/a.bin", content)
            if (case.etag != null) f.remote.etags["sync/a.bin"] = case.etag
            if (case.listedSize != null) f.remote.listedSizes["sync/a.bin"] = case.listedSize
            partialThen503(f, content, deliverBytes = 5, path = "sync/a.bin")

            val s = sync(f.engine)
            assertEquals("case=$index errors", 1, s.errors)
            assertTrue("case=$index no sidecar ever created", f.fs.allNodes.none { (it.name ?: "").startsWith(".wds-resume-") })
            assertFalse("case=$index temp cleaned", hasResumeResidue(f))
            assertTrue("case=$index root empty", f.fs.children(root).isEmpty())
        }
    }

    @Test
    fun encryptedWds4CrossRunResumeAppendsCiphertextThenDecryptsAndHashes() {
        val pass = "correct horse battery staple"
        val plain = "secret-resume-payload-".repeat(16).toByteArray()
        val cipher = encryptedWds4(plain, pass)
        val half = cipher.size / 2
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/a.txt.enc", cipher)
        f.remote.etags["vault/a.txt.enc"] = "\"e1\""
        partialThen503(f, cipher, deliverBytes = half, path = "vault/a.txt.enc")

        val s1 = sync(f.engine)
        assertEquals(1, s1.errors)
        val sidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.txt", "vault/a.txt.enc")
        }
        val sidecarText = String((sidecar as FakeLocalFs.Node).content, Charsets.UTF_8)
        assertTrue(sidecarText.contains("size=${cipher.size}"))
        assertTrue(sidecarText.contains("enc=1"))
        val meta = decodeSidecar(f, root, rule.id, "a.txt", "vault/a.txt.enc")
        assertEquals(half.toLong(), meta.receivedBytes)
        assertEquals(sha(cipher.copyOf(half)), meta.sha256)
        assertEquals(
            half,
            (f.fs.children(root).single {
                it.name == tempName(rule.id, "a.txt", "vault/a.txt.enc")
            } as FakeLocalFs.Node).content.size,
        )

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(half.toLong(), f.remote.rangeGetCalls.first().offset)
        assertEquals("\"e1\"", f.remote.rangeGetCalls.first().ifRangeEtag)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(plain, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertEquals(sha(plain), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun cancellationKeepsResumablePartialAndSidecarThenNextRunResumes() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = ByteArray(256 * 1024) { (it % 251).toByte() }
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        val entered = CountDownLatch(1)
        lateinit var job: Job
        f.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.Full(
                scriptedResponseBody(
                    content,
                    onRead = { read ->
                        if (read >= 64 * 1024) {
                            entered.countDown()
                            job.cancel()
                        }
                    },
                ),
            )
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.join()
        assertTrue(job.isCancelled)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertTrue("cancellation keeps partial bytes", temp.content.size > 0)
        assertNotNull(f.fs.children(root).firstOrNull {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        })
        val partialSize = temp.content.size.toLong()
        assertTrue(f.store.state.syncedFiles.isEmpty())

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(partialSize, f.remote.rangeGetCalls.first().offset)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertEquals(sha(content), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun cancellationBeforeAnyPartialBytesDeletesResumablePair() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello world".toByteArray())
        f.remote.etags["sync/a.txt"] = "\"e1\""
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.remote.beforeGet = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val job = launch(Dispatchers.Default) { f.engine.runAll() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
    }

    @Test
    fun preconditionFailedAfterResumedPartialDeletesTempAndSidecar() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        assertTrue(hasResumeResidue(f))

        f.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.PreconditionFailed("GET sync/a.bin: remote file changed since listing (412)")
        }
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(f.store.state.logs.last().message.contains("412"))
    }

    @Test
    fun sizeMismatchDeletesTempAndSidecar() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.bin", ByteArray(16) { it.toByte() })
        f.remote.listedSizes["sync/a.bin"] = 10L
        f.remote.etags["sync/a.bin"] = "\"e1\""

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("size mismatch"))
    }

    @Test
    fun decryptFailureDeletesCipherPlainAndSidecar() {
        val plain = "top-secret-data-".repeat(20).toByteArray()
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = "wrong long passphrase",
        )
        f.setState(listOf(rule))
        val out = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), out, "correct horse battery staple")
        val cipher = out.toByteArray()
        f.remote.addFile("vault/a.txt.enc", cipher)
        f.remote.etags["vault/a.txt.enc"] = "\"e1\""

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
        assertEquals(0, f.fs.unclosedInputCount())
    }

    @Test
    fun targetRaceAfterResumeDeletesTempAndSidecar() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)

        var added = false
        f.remote.openGetRangeHandler = { call, _ ->
            if (!added && call.offset > 0L) {
                added = true
                f.fs.addFile(root, "a.bin", "my local edit".toByteArray(), modified = 700L)
            }
            null
        }
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        val existing = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals("my local edit".toByteArray(), (existing as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.store.state.logs.last().message.contains("target appeared during download"))
    }

    @Test
    fun corruptSidecarIsIgnoredDeletedAndRestartsFresh() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val sidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        sidecar.content = "not-a-sidecar".toByteArray()

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun stalePairsAndOrphansAreSweptAndResumeFilesNeverUploadEvenWithIncludeHidden() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = 5_000_000_000L
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", includeHidden = true,
        )
        f.setState(listOf(rule))
        val old = f.now - 8 * day
        val fresh = f.now - day
        val oldPairTemp = f.fs.addFile(root, ".wds-part-oldkey", "part".toByteArray(), modified = old)
        val oldPairSide = f.fs.addFile(root, ".wds-resume-oldkey", "v=1".toByteArray(), modified = old)
        val freshPairTemp = f.fs.addFile(root, ".wds-part-freshkey", "part".toByteArray(), modified = fresh)
        val freshPairSide = f.fs.addFile(root, ".wds-resume-freshkey", "v=1".toByteArray(), modified = fresh)
        val oldOrphanSide = f.fs.addFile(root, ".wds-resume-oldsidesolo", "x".toByteArray(), modified = f.now - 2 * hour)
        val oldOrphanTemp = f.fs.addFile(root, ".wds-part-oldtempsolo", "x".toByteArray(), modified = f.now - 2 * hour)
        val freshOrphanSide = f.fs.addFile(root, ".wds-resume-newsidesolo", "x".toByteArray(), modified = f.now)
        val freshOrphanTemp = f.fs.addFile(root, ".wds-part-newtempsolo", "x".toByteArray(), modified = f.now)
        f.fs.addFile(root, ".hidden-ok", "hidden".toByteArray(), modified = f.now)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertFalse("stale pair temp swept", oldPairTemp.exists())
        assertFalse("stale pair sidecar swept", oldPairSide.exists())
        assertTrue("fresh pair temp kept", freshPairTemp.exists())
        assertTrue("fresh pair sidecar kept", freshPairSide.exists())
        assertFalse("old orphan sidecar swept", oldOrphanSide.exists())
        assertFalse("old orphan temp swept", oldOrphanTemp.exists())
        assertTrue("fresh orphan sidecar kept", freshOrphanSide.exists())
        assertTrue("fresh orphan temp kept", freshOrphanTemp.exists())
        assertNotNull("normal hidden file still uploads with includeHidden", f.remote.files["sync/.hidden-ok"])
        assertTrue(
            "reserved temp/resume files never upload",
            f.remote.files.keys.none {
                it.contains(".wds-part-") || it.contains(".wds-resume-")
            },
        )
    }

    @Test
    fun replaceExistingDownloadResumesAcrossRunsAndKeepsSnapshotGuard() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        partialThen503(f, newContent, deliverBytes = 6, path = "sync/a.txt")

        val s1 = sync(f.engine)
        assertEquals(1, s1.errors)
        assertEquals(0, s1.downloaded)
        assertTrue(hasResumeResidue(f))
        assertArrayEquals("existing local file untouched after exhausted download", old, node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(6L, f.remote.rangeGetCalls.first().offset)
        assertEquals("\"e2\"", f.remote.rangeGetCalls.first().ifMatchEtag)
        assertEquals("\"e2\"", f.remote.rangeGetCalls.first().ifRangeEtag)
        val current = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(newContent, (current as FakeLocalFs.Node).content)
        val trashed = f.fs.children(root).single {
            (it.name ?: "").startsWith(".wds-trash-") && it.name!!.endsWith("-a.txt")
        }
        assertArrayEquals(old, (trashed as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        val stored = f.store.state.syncedFiles.single()
        assertEquals(sha(newContent), stored.localHash)
        assertEquals(newContent.size.toLong(), stored.localSize)
    }

    @Test
    fun replaceExistingSnapshotGuardChangedLocallyDeletesResumePairAndKeepsEdit() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        partialThen503(f, newContent, deliverBytes = 6, path = "sync/a.txt")
        assertEquals(1, sync(f.engine).errors)

        var edited = false
        f.remote.openGetRangeHandler = { call, _ ->
            if (!edited && call.offset > 0L) {
                edited = true
                node.content = "local edit".toByteArray()
                node.modified = 700L
            }
            null
        }
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertArrayEquals("local edit kept", "local edit".toByteArray(), node.content)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.store.state.logs.last().message.contains("local file changed during download"))
    }

    @Test
    fun sidecarFailureFallsBackToNonResumableRandomTemp() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "hello sidecar fallback".toByteArray()
        f.remote.addFile("sync/a.txt", content)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        f.fs.openOutputPredicate = { node, _ ->
            (node.name ?: "").startsWith(".wds-resume-")
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-resume-") })
    }

    @Test
    fun sidecarUnsupportedProviderCleansTempOnRetryableExhaustion() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        f.fs.openOutputPredicate = { node, _ ->
            (node.name ?: "").startsWith(".wds-resume-")
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertFalse("non-resumable fallback must clean temp", hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
    }

    // ---- consolidated review fixes (A2/A3/A5/A6/A7/A8/A9) --------------------

    @Test
    fun resumeKeyIs128BitAndIsolatedByRuleAndPath() {
        val a = keyFor("r1", "a.bin", "sync/a.bin")
        assertEquals(32, a.length)
        assertEquals(32, tempName("r1", "a.bin", "sync/a.bin").removePrefix(".wds-part-").length)
        assertEquals(32, sidecarName("r1", "a.bin", "sync/a.bin").removePrefix(".wds-resume-").length)
        assertNotEquals(a, keyFor("r2", "a.bin", "sync/a.bin"))
        assertNotEquals(a, keyFor("r1", "b.bin", "sync/a.bin"))
        assertNotEquals(a, keyFor("r1", "a.bin", "other/a.bin"))
    }

    @Test
    fun remoteResumeAndTempNamesAreNeverSyncedOrDownloaded() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", includeHidden = true,
        )
        f.setState(listOf(rule))
        f.remote.addFile("sync/.wds-resume-x", "resume".toByteArray())
        f.remote.addFile("sync/.wds-part-y", "part".toByteArray())
        f.remote.addFile("sync/ok.txt", "ok".toByteArray())
        f.remote.etags["sync/.wds-resume-x"] = "\"e1\""
        f.remote.etags["sync/.wds-part-y"] = "\"e1\""

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertEquals(listOf("ok.txt"), f.fs.children(root).filter { it.isFile }.map { it.name })
        assertTrue(f.fs.allNodes.none { (it.name ?: "").startsWith(".wds-resume-") })
        assertArrayEquals("resume".toByteArray(), f.remote.files["sync/.wds-resume-x"])
        assertArrayEquals("part".toByteArray(), f.remote.files["sync/.wds-part-y"])
        assertNull("remote .wds-resume-x must not be adopted as a sidecar", f.fs.children(root).firstOrNull { it.name == ".wds-resume-x" })
    }

    @Test
    fun stableTempAndSidecarRequestOctetStreamAndSurviveExtensionAddingProvider() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.appendExtensionForNonOctetMime = true
        val content = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", content)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.txt")

        val s1 = sync(f.engine)
        assertEquals(1, s1.errors)
        val stableTemp = tempName(rule.id, "a.txt", "sync/a.txt")
        val sidecar = sidecarName(rule.id, "a.txt", "sync/a.txt")
        assertTrue(
            "stable temp must request octet-stream",
            f.fs.createdFileMimes.any { it.first == stableTemp && it.second == "application/octet-stream" },
        )
        assertTrue(
            "sidecar must request octet-stream",
            f.fs.createdFileMimes.any { it.first == sidecar && it.second == "application/octet-stream" },
        )
        assertNotNull(f.fs.children(root).firstOrNull { it.name == stableTemp })
        assertNotNull(f.fs.children(root).firstOrNull { it.name == sidecar })

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(6L, f.remote.rangeGetCalls.first().offset)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun providerRenamingStableTempFallsBackToNonResumableDownload() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.alwaysRenameCreatedFilesPrefix = "provider-renamed"
        val content = "hello provider".toByteArray()
        f.remote.addFile("sync/a.txt", content)
        f.remote.etags["sync/a.txt"] = "\"e1\""

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.txt" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-resume-") })
        assertTrue(
            "renamed temps cleaned",
            f.fs.children(root).none {
                val n = it.name ?: ""
                n.startsWith(".wds-part-") || n.startsWith("provider-renamed")
            },
        )
    }

    @Test
    fun resumePairWithEitherZeroMtimeIsStaleAndNotResumed() {
        // Sweep path: one fresh + one zero mtime pair is deleted.
        for (zeroSidecar in listOf(true, false)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.UPLOAD_ONLY, remotePath = "sync", includeHidden = true,
            )
            f.setState(listOf(rule))
            val temp = f.fs.addFile(root, ".wds-part-zero", "part".toByteArray(), modified = f.now)
            val side = f.fs.addFile(root, ".wds-resume-zero", "v=1".toByteArray(), modified = f.now)
            if (zeroSidecar) side.modified = 0L else temp.modified = 0L
            val s = sync(f.engine)
            assertEquals("zeroSidecar=$zeroSidecar errors", 0, s.errors)
            assertFalse("zeroSidecar=$zeroSidecar temp swept", temp.exists())
            assertFalse("zeroSidecar=$zeroSidecar sidecar swept", side.exists())
        }

        // Validity path: a zero-mtime sidecar or temp is not adopted.
        for (zeroSidecar in listOf(true, false)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "0123456789ABCDEF".toByteArray()
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals(1, sync(f.engine).errors)
            val temp = f.fs.children(root).single { it.name == tempName(rule.id, "a.bin", "sync/a.bin") } as FakeLocalFs.Node
            val side = f.fs.children(root).single { it.name == sidecarName(rule.id, "a.bin", "sync/a.bin") } as FakeLocalFs.Node
            if (zeroSidecar) side.modified = 0L else temp.modified = 0L
            f.remote.openGetRangeHandler = null
            f.remote.rangeGetCalls.clear()
            val s = sync(f.engine)
            assertEquals("zeroSidecar=$zeroSidecar errors", 0, s.errors)
            assertEquals("zeroSidecar=$zeroSidecar downloaded", 1, s.downloaded)
            assertEquals("zeroSidecar=$zeroSidecar full GET", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
            assertFalse("zeroSidecar=$zeroSidecar residue cleaned", hasResumeResidue(f))
        }
    }

    @Test
    fun strictSidecarParserRejectsMalformedNegativesAndStartsFresh() {
        fun b64(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        val content = "0123456789ABCDEF".toByteArray()
        val binding = keyFor("r1", "a.bin", "sync/a.bin")
        val validMeta = ResumeSidecar.Metadata(
            expectedSize = 16L,
            receivedBytes = 6L,
            etag = "\"e1\"",
            encrypted = false,
            sha256 = sha(content.copyOf(6)),
            bindingId = binding,
        )
        val validBytes = ResumeSidecar.encode(validMeta, testResumeKey)!!
        val validText = String(validBytes, Charsets.US_ASCII)
        fun flipField(marker: String): ByteArray {
            val idx = validText.indexOf(marker)
            require(idx >= 0)
            val pos = idx + marker.length
            val replacement = if (validText[pos] == '0') '1' else '0'
            return (validText.substring(0, pos) + replacement + validText.substring(pos + 1))
                .toByteArray(Charsets.US_ASCII)
        }
        val legacy = "v=1\nsize=16\netag=${b64("\"e1\"")}\nenc=0\n".toByteArray(Charsets.US_ASCII)
        val invalid = listOf(
            "legacy v1" to legacy,
            "future v3" to validText.replace("\nv=2\n", "\nv=3\n").toByteArray(Charsets.US_ASCII),
            "duplicate line" to validText.replace("\nsize=16\n", "\nsize=16\nsize=16\n")
                .toByteArray(Charsets.US_ASCII),
            "malformed line" to validText.replace("\nrecv=6\n", "\nnot-a-line\n")
                .toByteArray(Charsets.US_ASCII),
            "missing bind" to validText.lines().filterNot { it.startsWith("bind=") }
                .joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII),
            "missing magic" to validText.lines().drop(1).joinToString("\n", postfix = "\n")
                .toByteArray(Charsets.US_ASCII),
            "unknown key" to validText.replace("\nmac=", "\nextra=1\nmac=")
                .toByteArray(Charsets.US_ASCII),
            "bad base64" to validText.replace(Regex("\netag=[^\n]+"), "\netag=!!!")
                .toByteArray(Charsets.US_ASCII),
            "negative size" to validText.replace("\nsize=16\n", "\nsize=-1\n")
                .toByteArray(Charsets.US_ASCII),
            "bad enc" to validText.replace("\nenc=0\n", "\nenc=2\n")
                .toByteArray(Charsets.US_ASCII),
            "oversized" to (validText + "x".repeat(2100) + "\n").toByteArray(Charsets.US_ASCII),
            "truncated" to validText.dropLast(5).toByteArray(Charsets.US_ASCII),
            "tampered tag" to flipField("mac="),
            "tampered digest" to flipField("sha="),
            "tampered binding" to flipField("bind="),
            "tampered recv" to validText.replace("\nrecv=6\n", "\nrecv=5\n")
                .toByteArray(Charsets.US_ASCII),
            "tampered enc" to validText.replace("\nenc=0\n", "\nenc=1\n")
                .toByteArray(Charsets.US_ASCII),
            "control byte" to validBytes.copyOf().also { it[it.size / 2] = 0 },
        )
        for ((caseName, bytes) in invalid) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals("$caseName first errors", 1, sync(f.engine).errors)
            val sidecar = f.fs.children(root).single {
                it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
            } as FakeLocalFs.Node
            sidecar.content = bytes

            f.remote.openGetRangeHandler = null
            f.remote.rangeGetCalls.clear()
            val s2 = sync(f.engine)
            assertEquals("$caseName errors", 0, s2.errors)
            assertEquals("$caseName downloaded", 1, s2.downloaded)
            assertEquals("$caseName fresh GET", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("$caseName content", content, (local as FakeLocalFs.Node).content)
            assertFalse("$caseName residue", hasResumeResidue(f))
        }
    }

    @Test
    fun sidecarEncryptedFlagChangeInvalidatesPair() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val sidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        val text = String(sidecar.content, Charsets.UTF_8)
        assertTrue(text.contains("enc=0"))
        sidecar.content = text.replace("enc=0", "enc=1").toByteArray()

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun sameSizeAndEtagPathsAndRulesKeepResumePairsIsolated() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.addFile("sync/b.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.etags["sync/b.bin"] = "\"e1\""
        var deliveredA = false
        var deliveredB = false
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.path == "sync/a.bin" && !deliveredA) {
                deliveredA = true
                RangeGetResult.Full(scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")))
            } else if (call.path == "sync/b.bin" && !deliveredB) {
                deliveredB = true
                RangeGetResult.Full(scriptedResponseBody(content, deliverBytes = 7, error = IOException("reset")))
            } else {
                throw HttpStatusException(503, "GET ${call.path}: unavailable (503)")
            }
        }
        val s1 = sync(f.engine)
        assertEquals(2, s1.errors)
        assertEquals(0, s1.downloaded)
        val names = f.fs.children(root).mapNotNull { it.name }.toSet()
        assertTrue(tempName(rule.id, "a.bin", "sync/a.bin") in names)
        assertTrue(tempName(rule.id, "b.bin", "sync/b.bin") in names)
        assertNotEquals(
            tempName(rule.id, "a.bin", "sync/a.bin"),
            tempName(rule.id, "b.bin", "sync/b.bin"),
        )

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(2, s2.downloaded)
        val offsets = f.remote.rangeGetCalls.associate { it.path to it.offset }
        assertEquals(mapOf("sync/a.bin" to 6L, "sync/b.bin" to 7L), offsets)
        assertArrayEquals(content, (f.fs.children(root).single { it.name == "a.bin" } as FakeLocalFs.Node).content)
        assertArrayEquals(content, (f.fs.children(root).single { it.name == "b.bin" } as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))

        // Cross-rule isolation: a partial pair from r1 is not adopted by r2.
        val g = EngineFixture()
        val rootG = g.tree()
        val ruleG = g.rule(id = "r1", mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(ruleG))
        g.remote.addFile("sync/a.bin", content)
        g.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(g, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(g.engine).errors)
        assertNotNull(g.fs.children(rootG).firstOrNull { it.name == tempName("r1", "a.bin", "sync/a.bin") })
        g.store.setRules(listOf(ruleG.copy(id = "r2")))
        g.remote.openGetRangeHandler = null
        g.remote.rangeGetCalls.clear()
        val s3 = sync(g.engine)
        assertEquals(0, s3.errors)
        assertEquals(1, s3.downloaded)
        assertEquals("r2 must not adopt r1's pair", listOf(0L), g.remote.rangeGetCalls.map { it.offset })
        assertNotNull(
            "r1 pair remains untouched by r2",
            g.fs.children(rootG).firstOrNull { it.name == tempName("r1", "a.bin", "sync/a.bin") },
        )
        assertNull(
            "r2 pair cleaned after success",
            g.fs.children(rootG).firstOrNull { it.name == tempName("r2", "a.bin", "sync/a.bin") },
        )
    }

    @Test
    fun resumePairValidityUsesExactSevenDayBoundary() {
        val f = EngineFixture()
        val root = f.tree()
        val start = f.now
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        f.now = start + SyncEngine.MAX_RESUME_AGE_MS
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val atBoundary = sync(f.engine)
        assertEquals(0, atBoundary.errors)
        assertEquals(1, atBoundary.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        assertFalse(hasResumeResidue(f))

        val g = EngineFixture()
        val rootG = g.tree()
        val startG = g.now
        val ruleG = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        g.setState(listOf(ruleG))
        g.remote.addFile("sync/a.bin", content)
        g.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(g, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(g.engine).errors)
        g.now = startG + SyncEngine.MAX_RESUME_AGE_MS + 1L
        g.remote.openGetRangeHandler = null
        g.remote.rangeGetCalls.clear()
        val stale = sync(g.engine)
        assertEquals(0, stale.errors)
        assertEquals(1, stale.downloaded)
        assertEquals(listOf(0L), g.remote.rangeGetCalls.map { it.offset })
        val local = g.fs.children(rootG).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(g))
    }

    @Test
    fun completeAdoptedTempSkipsGetAndPromotes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        temp.content = content.copyOf() // simulate complete wire temp left before promote
        rewriteSidecar(
            f, root, rule.id, "a.bin", "sync/a.bin",
            ResumeSidecar.Metadata(
                expectedSize = content.size.toLong(),
                receivedBytes = content.size.toLong(),
                etag = "\"e1\"",
                encrypted = false,
                sha256 = sha(content),
                bindingId = keyFor(rule.id, "a.bin", "sync/a.bin"),
            ),
        )

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertTrue("complete adopted temp must not issue a GET", f.remote.rangeGetCalls.isEmpty())
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun cancellationDuringPromoteKeepsCompletePairAndNextRunSkipsGet() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.fs.renameSupported = false
        val content = "complete-promote-content".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        val stableName = tempName(rule.id, "a.bin", "sync/a.bin")
        lateinit var job: Job
        var completeOpens = 0
        f.fs.onOpenInput = { node ->
            if (node.name == stableName && node.content.size == content.size) {
                completeOpens++
                if (completeOpens == 2) job.cancel()
            }
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        val children = f.fs.children(root)
        val temp = children.single { it.name == stableName } as FakeLocalFs.Node
        assertArrayEquals("complete wire temp kept on promote cancellation", content, (temp as FakeLocalFs.Node).content)
        assertNotNull(children.firstOrNull { it.name == sidecarName(rule.id, "a.bin", "sync/a.bin") })
        assertTrue("no partial target left", children.none { it.name == "a.bin" })

        f.fs.onOpenInput = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertTrue("next run promotes complete temp without GET", f.remote.rangeGetCalls.isEmpty())
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun weakCompatEnabledStillResumesStrongEtagDownloads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync",
            allowWeakServerEtags = true,
        )
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun localChildrenFailureFailsRunWithoutDeleteRemotesOrTrash() {
        val f = EngineFixture()
        val root = f.tree()
        f.now = 5_000_000_000L
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true,
        )
        f.setState(listOf(rule))
        val gone = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        val keep = f.fs.addFile(root, "keep.txt", "keep".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/keep.txt", "keep".toByteArray(), modified = 500L)
        val recGone = f.record(
            rule, gone, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, localHash = sha("old".toByteArray()),
        )
        val recKeep = f.record(
            rule, keep, relativePath = "keep.txt", syncedAt = f.now - day,
            remoteSize = 4, localSize = 4, localModified = 500L,
            remoteModified = 500L, localHash = sha("keep".toByteArray()),
        )
        f.store.setSynced(listOf(recGone, recKeep))
        f.fs.delete(gone) // would be deleteRemotes if the local scan silently looked empty
        f.fs.childrenError = { dir ->
            if (dir === root) IOException("local provider unavailable") else null
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(s.messages.any {
            it.contains("Cannot list local folder") && it.contains("local provider unavailable")
        })
        assertTrue("local listing failure must not move remote files", f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("old".toByteArray(), f.remote.files["sync/gone.txt"])
        assertArrayEquals("keep".toByteArray(), f.remote.files["sync/keep.txt"])
        assertEquals(setOf("gone.txt", "keep.txt"), f.store.state.syncedFiles.map { it.relativePath }.toSet())
    }

    // ---- SYNC-03: digest/HMAC tamper, legacy, keys, checkpoints -------------

    @Test
    fun tamperedPartialTempByteDetectedBeforeSpliceAndRedownloadsFull() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertEquals(6, temp.content.size)
        temp.content[0] = (temp.content[0].toInt() xor 0x01).toByte()

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals("tampered partial must never be spliced", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertEquals(sha(content), f.store.state.syncedFiles.single().localHash)
    }

    @Test
    fun tamperedPartialWithFailureKeepsOldLocalAndRecordAndNeverSplices() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e2\"", localHash = sha(old),
        )
        f.setState(listOf(rule), listOf(rec))
        partialThen503(f, newContent, deliverBytes = 6, path = "sync/a.txt")
        assertEquals(1, sync(f.engine).errors)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.txt", "sync/a.txt")
        } as FakeLocalFs.Node
        temp.content[2] = (temp.content[2].toInt() xor 0x40).toByte()

        f.remote.openGetRangeHandler = { _, _ ->
            throw HttpStatusException(503, "GET sync/a.txt: unavailable (503)")
        }
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertTrue("tampered partial must not be sent as a range", f.remote.rangeGetCalls.all { it.offset == 0L })
        assertArrayEquals("old local untouched", old, node.content)
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertEquals(1, f.store.state.syncedFiles.size)
        assertEquals(node.uri, f.store.state.syncedFiles.single().localUri)
        assertEquals(sha(old), f.store.state.syncedFiles.single().localHash)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun legacyV1SidecarRejectedDiscardedAndFullRedownloaded() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val etag = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("\"e1\"".toByteArray(Charsets.UTF_8))
        val sidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        sidecar.content = "v=1\nsize=16\netag=$etag\nenc=0\n".toByteArray(Charsets.UTF_8)

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun tornSidecarOrCrashBetweenTempAndSidecarFailsClosed() {
        val content = "0123456789ABCDEF".toByteArray()
        for (mode in listOf("temp-advanced", "sidecar-truncated", "temp-shortened", "temp-byte-flipped")) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals("$mode first errors", 1, sync(f.engine).errors)
            val temp = f.fs.children(root).single {
                it.name == tempName(rule.id, "a.bin", "sync/a.bin")
            } as FakeLocalFs.Node
            val sidecar = f.fs.children(root).single {
                it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
            } as FakeLocalFs.Node
            when (mode) {
                "temp-advanced" -> temp.content = temp.content + "XY".toByteArray()
                "sidecar-truncated" -> sidecar.content = sidecar.content.copyOf(sidecar.content.size / 2)
                "temp-shortened" -> temp.content = temp.content.copyOf(3)
                "temp-byte-flipped" -> temp.content[5] = (temp.content[5].toInt() xor 0x01).toByte()
            }

            f.remote.openGetRangeHandler = null
            f.remote.rangeGetCalls.clear()
            val s2 = sync(f.engine)
            assertEquals("$mode errors", 0, s2.errors)
            assertEquals("$mode downloaded", 1, s2.downloaded)
            assertEquals("$mode fresh GET", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("$mode content", content, (local as FakeLocalFs.Node).content)
            assertFalse("$mode residue", hasResumeResidue(f))
        }
    }

    @Test
    fun missingRotatedOrCorruptKeyRejectsResumeFailSafe() {
        val content = "0123456789ABCDEF".toByteArray()
        val otherKey = ByteArray(32) { 0x5A }
        val providers = listOf(
            "rotated" to ResumeKeyProvider { otherKey },
            "null" to ResumeKeyProvider { null },
            "short" to ResumeKeyProvider { ByteArray(5) },
            "throws" to ResumeKeyProvider { throw IllegalStateException("keystore unavailable") },
        )
        for ((label, provider) in providers) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals("$label first errors", 1, sync(f.engine).errors)

            val alternate = SyncEngine(f.deps.copy(resumeKeyProvider = provider))
            f.remote.openGetRangeHandler = null
            f.remote.rangeGetCalls.clear()
            val s2 = sync(alternate)
            assertEquals("$label errors", 0, s2.errors)
            assertEquals("$label downloaded", 1, s2.downloaded)
            assertEquals("$label must not splice", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("$label content", content, (local as FakeLocalFs.Node).content)
            assertFalse("$label residue", hasResumeResidue(f))
            assertEquals(sha(content), f.store.state.syncedFiles.single().localHash)
        }
    }

    @Test
    fun sidecarBindsFileIdentityEtagSizeEncryptedFlagEvenWithValidHmac() {
        val content = "0123456789ABCDEF".toByteArray()
        val partial = content.copyOf(6)
        fun meta(
            binding: String,
            expected: Long = 16L,
            etag: String = "\"e1\"",
            encrypted: Boolean = false,
        ) = ResumeSidecar.Metadata(
            expectedSize = expected,
            receivedBytes = 6L,
            etag = etag,
            encrypted = encrypted,
            sha256 = sha(partial),
            bindingId = binding,
        )
        data class Case(val label: String, val build: (String) -> ResumeSidecar.Metadata)
        val cases = listOf(
            Case("cross-file binding") { meta("f".repeat(32)) },
            Case("etag mismatch") { binding -> meta(binding, etag = "\"e2\"") },
            Case("size mismatch") { binding -> meta(binding, expected = 17L) },
            Case("encrypted flag mismatch") { binding -> meta(binding, encrypted = true) },
        )
        for (case in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            f.fs.addFile(
                root, tempName(rule.id, "a.bin", "sync/a.bin"), partial,
                modified = f.now,
            )
            val binding = keyFor(rule.id, "a.bin", "sync/a.bin")
            rewriteSidecar(
                f, root, rule.id, "a.bin", "sync/a.bin",
                case.build(binding), key = testResumeKey,
            )

            f.remote.rangeGetCalls.clear()
            val s = sync(f.engine)
            assertEquals("${case.label} errors", 0, s.errors)
            assertEquals("${case.label} downloaded", 1, s.downloaded)
            assertEquals(
                "${case.label} must not splice",
                listOf(0L),
                f.remote.rangeGetCalls.map { it.offset },
            )
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
            assertArrayEquals("${case.label} content", content, (local as FakeLocalFs.Node).content)
            assertFalse("${case.label} residue", hasResumeResidue(f))
        }
    }

    @Test
    fun resumedDownloadChecksumMismatchDeletesPairAndNeverPromotesOrRecords() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.checksums["sync/a.bin"] = ServerChecksum(ChecksumAlgorithm.SHA256, "0".repeat(64))
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        assertTrue(hasResumeResidue(f))

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        assertTrue(f.store.state.logs.last().message.contains("checksum mismatch"))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.fs.children(root).none { it.isFile && it.name == "a.bin" })
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun cancellationDuringResumedAppendCheckpointsMatchingDigestForNextRun() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = ByteArray(256 * 1024) { (it % 251).toByte() }
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val initialSidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        val initialSidecarModified = initialSidecar.modified
        f.now += day
        f.fs.afterOutputClosed = { node ->
            if ((node.name ?: "").startsWith(".wds-resume-")) node.modified = f.now
        }

        val entered = CountDownLatch(1)
        lateinit var job: Job
        val remaining = content.copyOfRange(6, content.size)
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 6L) {
                RangeGetResult.Partial(
                    body = scriptedResponseBody(
                        remaining,
                        onRead = { read ->
                            if (read >= 64 * 1024) {
                                entered.countDown()
                                job.cancel()
                            }
                        },
                    ),
                    start = 6L,
                    endInclusive = content.size - 1L,
                    total = content.size.toLong(),
                )
            } else {
                throw HttpStatusException(503, "GET sync/a.bin: unavailable (503)")
            }
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.join()
        assertTrue(job.isCancelled)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertTrue("resumed append kept partial bytes", temp.content.size > 6)
        assertTrue("partial incomplete", temp.content.size < content.size)
        val partialSize = temp.content.size.toLong()
        val meta = decodeSidecar(f, root, rule.id, "a.bin", "sync/a.bin")
        assertEquals(partialSize, meta.receivedBytes)
        assertEquals(sha(temp.content.copyOf(partialSize.toInt())), meta.sha256)
        val refreshedSidecar = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertTrue(
            "progress refresh must update sidecar mtime",
            refreshedSidecar.modified > initialSidecarModified,
        )
        assertEquals(f.now, refreshedSidecar.modified)
        f.fs.afterOutputClosed = null

        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(partialSize, f.remote.rangeGetCalls.first().offset)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        assertEquals(sha(content), f.store.state.syncedFiles.single().localHash)
    }

    // ---- consolidated review fixes (SYNC-03 follow-up) ----------------------

    @Test
    fun resumeKeyBindsProfileAccountAuthAndLocalTreeWithoutPlaintext() {
        val base = keyFor("r1", "a.bin", "sync/a.bin")
        assertEquals(32, base.length)
        assertEquals(
            "canonical URL/user/auth spelling is stable",
            base,
            SyncEngine.resumeBindingFor(
                ruleId = "r1",
                profileId = "p1",
                profileBaseUrl = "HTTPS://DAV.EXAMPLE.COM/dav/",
                profileUsername = " me ",
                profileAuth = "basic",
                localTreeUri = defaultTreeUri,
                relativePath = "a.bin",
                remotePath = "sync/a.bin",
            ),
        )
        assertNotEquals(base, keyFor("r1", "a.bin", "sync/a.bin", defaultProfile.copy(id = "p2")))
        assertNotEquals(
            base,
            keyFor("r1", "a.bin", "sync/a.bin", defaultProfile.copy(baseUrl = "https://other.example.com/dav")),
        )
        assertNotEquals(
            base,
            keyFor("r1", "a.bin", "sync/a.bin", defaultProfile.copy(username = "other")),
        )
        assertNotEquals(
            base,
            keyFor("r1", "a.bin", "sync/a.bin", defaultProfile.copy(auth = WebDavAuth.DIGEST)),
        )
        assertNotEquals(
            base,
            keyFor(
                "r1", "a.bin", "sync/a.bin",
                localTreeUri = "content://com.android.externalstorage.documents/tree/" + pctEncode("primary:Other"),
            ),
        )
        // Plaintext identity never appears in the sidecar payload.
        val sidecar = ResumeSidecar.encode(
            ResumeSidecar.Metadata(
                expectedSize = 16L,
                receivedBytes = 6L,
                etag = "\"e1\"",
                encrypted = false,
                sha256 = sha("012345".toByteArray()),
                bindingId = base,
            ),
            testResumeKey,
        )
        assertNotNull(sidecar)
        val text = String(sidecar!!, Charsets.US_ASCII)
        assertFalse(text.contains("dav.example.com"))
        assertFalse(text.contains("me"))
        assertFalse(text.contains("p1"))
        assertFalse(text.contains("pw-password"))
        assertFalse(text.contains("a.bin"))
        assertFalse(text.contains("sync/a.bin"))
    }

    @Test
    fun profileAccountOrIdChangeInvalidatesResumeAndForcesFullRedownload() {
        val cases: List<Pair<String, (EngineFixture, FolderRule) -> Pair<ServerProfile, FolderRule>>> = listOf(
            "base-url" to { f, rule ->
                f.profile.copy(baseUrl = "https://other.example.com/dav") to rule
            },
            "username" to { f, rule ->
                f.profile.copy(username = "other") to rule
            },
            "auth-scheme" to { f, rule ->
                f.profile.copy(auth = WebDavAuth.DIGEST) to rule
            },
            "profile-id" to { _, rule ->
                ServerProfile("p2", "Other", "https://dav.example.com/dav", "me", "pw-password") to
                    rule.copy(profileId = "p2")
            },
        )
        for ((label, mutate) in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "0123456789ABCDEF".toByteArray()
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals("$label first errors", 1, sync(f.engine).errors)
            val oldTempName = tempName(rule.id, "a.bin", "sync/a.bin")
            val oldSidecarName = sidecarName(rule.id, "a.bin", "sync/a.bin")
            val oldTemp = f.fs.children(root).single { it.name == oldTempName } as FakeLocalFs.Node
            val oldSidecar = f.fs.children(root).single { it.name == oldSidecarName } as FakeLocalFs.Node
            val oldBinding = keyFor(rule.id, "a.bin", "sync/a.bin")

            val (newProfile, newRule) = mutate(f, rule)
            f.store.state = f.store.state.copy(
                profiles = listOf(newProfile),
                rules = listOf(newRule),
            )
            val newBinding = keyFor(rule.id, "a.bin", "sync/a.bin", newProfile)
            assertNotEquals("$label binding must change", oldBinding, newBinding)
            f.remote.openGetRangeHandler = null
            f.remote.rangeGetCalls.clear()
            val s2 = sync(f.engine)
            assertEquals("$label errors", 0, s2.errors)
            assertEquals("$label downloaded", 1, s2.downloaded)
            assertEquals("$label fresh GET", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" } as FakeLocalFs.Node
            assertArrayEquals("$label content", content, local.content)
            assertEquals(sha(content), f.store.state.syncedFiles.single().localHash)
            assertTrue("$label old temp discarded/replaced", !oldTemp.exists())
            assertTrue("$label old sidecar discarded/replaced", !oldSidecar.exists())
            assertFalse("$label no resume residue", hasResumeResidue(f))
        }
    }

    @Test
    fun localTreeChangeInvalidatesResumeBindingAndFullRedownloadsIntoNewTree() {
        val f = EngineFixture()
        val oldRoot = f.tree("primary:Test")
        val newRoot = f.tree("primary:Other")
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val oldTempName = tempName(rule.id, "a.bin", "sync/a.bin")
        val oldSidecarName = sidecarName(rule.id, "a.bin", "sync/a.bin")
        val oldTemp = f.fs.children(oldRoot).single { it.name == oldTempName } as FakeLocalFs.Node
        assertEquals(6, oldTemp.content.size)

        val newTreeUri = f.fs.treeUriFor("primary:Other")
        val newRule = rule.copy(localTreeUri = newTreeUri)
        f.store.state = f.store.state.copy(rules = listOf(newRule))
        assertNotEquals(
            "local tree mutation changes binding",
            keyFor(rule.id, "a.bin", "sync/a.bin"),
            keyFor(rule.id, "a.bin", "sync/a.bin", localTreeUri = newTreeUri),
        )
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals("local tree change must full redownload", listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(newRoot).single { it.isFile && it.name == "a.bin" } as FakeLocalFs.Node
        assertArrayEquals(content, local.content)
        assertTrue(
            "new tree has no resume residue",
            f.fs.children(newRoot).none {
                val n = it.name ?: ""
                n.startsWith(".wds-part-") || n.startsWith(".wds-resume-")
            },
        )
        val oldTempAfter = f.fs.children(oldRoot).single { it.name == oldTempName } as FakeLocalFs.Node
        assertEquals("old tree partial not adopted/untouched", 6, oldTempAfter.content.size)
        assertNotNull(
            "old tree sidecar untouched/not adopted",
            f.fs.children(oldRoot).firstOrNull { it.name == oldSidecarName },
        )
    }

    @Test
    fun ruleRenameKeepsResumeBindingStableAndResumesSamePair() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)

        f.store.state = f.store.state.copy(rules = listOf(rule.copy(name = "Renamed rule")))
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun finalTempDigestTamperAfterResumeDetectedBeforePromoteAndKeepsOldLocal() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true)
        val old = "abc".toByteArray()
        val node = f.fs.addFile(root, "a.txt", old, modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "\"e2\"", localHash = sha(old),
        )
        f.setState(listOf(rule), listOf(rec))
        partialThen503(f, newContent, deliverBytes = 6, path = "sync/a.txt")
        assertEquals(1, sync(f.engine).errors)

        val stable = tempName(rule.id, "a.txt", "sync/a.txt")
        f.fs.afterOutputClosed = { changed ->
            if (changed.name == stable) {
                // Same-length prefix swap after the initial partial verification
                // and after the append checkpoint, before final digest re-check.
                changed.content = changed.content.copyOf().also {
                    it[0] = (it[0].toInt() xor 0x40).toByte()
                }
            }
        }
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        f.fs.afterOutputClosed = null
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        assertArrayEquals("old local file untouched", old, node.content)
        assertTrue(
            "no trash created for rejected tampered temp",
            f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") },
        )
        assertEquals(1, f.store.state.syncedFiles.size)
        assertEquals(node.uri, f.store.state.syncedFiles.single().localUri)
        assertEquals(sha(old), f.store.state.syncedFiles.single().localHash)
        assertFalse(hasResumeResidue(f))
        assertTrue(
            "tampered final temp must report digest mismatch",
            f.store.state.logs.last().message.contains("digest mismatch"),
        )
    }

    @Test
    fun finalTempDigestTamperEncryptedDetectedBeforeDecryptAndPromote() {
        val pass = "correct horse battery staple"
        val plain = "secret-resume-payload-".repeat(16).toByteArray()
        val cipher = encryptedWds4(plain, pass)
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/a.txt.enc", cipher)
        f.remote.etags["vault/a.txt.enc"] = "\"e1\""
        val half = cipher.size / 2
        partialThen503(f, cipher, deliverBytes = half, path = "vault/a.txt.enc")
        assertEquals(1, sync(f.engine).errors)

        val stable = tempName(rule.id, "a.txt", "vault/a.txt.enc")
        f.fs.afterOutputClosed = { changed ->
            if (changed.name == stable) {
                changed.content = changed.content.copyOf().also {
                    it[0] = (it[0].toInt() xor 0x20).toByte()
                }
            }
        }
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        f.fs.afterOutputClosed = null
        assertEquals(1, s2.errors)
        assertEquals(0, s2.downloaded)
        assertEquals(listOf(half.toLong()), f.remote.rangeGetCalls.map { it.offset })
        assertTrue(
            "encrypted ciphertext tamper must fail digest check before decrypt",
            f.store.state.logs.last().message.contains("digest mismatch"),
        )
        assertTrue(f.fs.children(root).none { it.isFile && it.name == "a.txt" })
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun zeroProgressRetriesDoNotExtendResumeRetentionAndStaleSweepCleansPair() {
        val f = EngineFixture()
        val root = f.tree()
        val start = f.now
        f.fs.afterOutputClosed = { node ->
            if ((node.name ?: "").startsWith(".wds-resume-")) node.modified = f.now
        }
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        val side = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertEquals(start, side.modified)

        f.remote.openGetRangeHandler = { _, _ ->
            throw HttpStatusException(503, "GET sync/a.bin: unavailable (503)")
        }
        for (days in listOf(2L, 4L, 6L)) {
            f.now = start + days * day
            f.remote.rangeGetCalls.clear()
            val s = sync(f.engine)
            assertEquals("day=$days errors", 1, s.errors)
            assertEquals("day=$days no fresh GET at zero", 6L, f.remote.rangeGetCalls.first().offset)
            assertEquals("day=$days sidecar mtime must not be extended", start, side.modified)
            assertEquals("day=$days temp mtime preserved", start, temp.modified)
            assertTrue("day=$days pair still present", side.exists() && temp.exists())
        }

        // Past 7 days from the original partial, the pair is stale and swept.
        f.now = start + SyncEngine.MAX_RESUME_AGE_MS + 1L
        f.store.state = f.store.state.copy(
            rules = listOf(rule.copy(mode = SyncMode.UPLOAD_ONLY, includeHidden = true)),
        )
        f.remote.openGetRangeHandler = null
        val sweep = sync(f.engine)
        assertEquals(0, sweep.errors)
        assertFalse("stale temp swept", temp.exists())
        assertFalse("stale sidecar swept", side.exists())

        // Restoring the download rule performs a fresh full download.
        f.store.state = f.store.state.copy(rules = listOf(rule))
        f.remote.rangeGetCalls.clear()
        val full = sync(f.engine)
        assertEquals(0, full.errors)
        assertEquals(1, full.downloaded)
        assertEquals(listOf(0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

    @Test
    fun cancellationDuringPairVerificationCleansCandidateTempAndSidecar() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val stable = tempName(rule.id, "a.bin", "sync/a.bin")
        assertTrue(
            "partial and sidecar exist before second run",
            f.fs.children(root).any { it.name == stable } &&
                f.fs.children(root).any { it.name == sidecarName(rule.id, "a.bin", "sync/a.bin") },
        )
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()

        val entered = CountDownLatch(1)
        lateinit var job: Job
        f.fs.onOpenInput = { node ->
            if (node.name == stable) {
                entered.countDown()
                job.cancel()
            }
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.join()
        f.fs.onOpenInput = null
        assertTrue(job.isCancelled)
        assertTrue("no GET issued during cancelled verification", f.remote.rangeGetCalls.isEmpty())
        assertFalse("cancelled verification leaves no temp/sidecar residue", hasResumeResidue(f))
        assertTrue("root has no orphan temp", f.fs.children(root).isEmpty())
    }

    @Test
    fun resumeUsedClearedWhenServerIgnoresRangeAndReturnsFull() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)

        var ignoredOnce = false
        f.remote.openGetRangeHandler = { call, _ ->
            if (!ignoredOnce && call.offset > 0L) {
                ignoredOnce = true
                RangeGetResult.Full(scriptedResponseBody(content))
            } else {
                null
            }
        }
        f.remote.rangeGetCalls.clear()
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        assertEquals("attempted range before server ignored it", listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
        val diag = f.store.state.transferDiagnostics.last()
        assertEquals("SUCCESS", diag.outcome)
        assertFalse("full 200 redownload must not report resumeUsed", diag.resumeUsed)
    }

    @Test
    fun sidecarInPlaceUpdateFailureAfterCreationDisablesDurabilityAndCleansTemp() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var sidecarOpens = 0
        f.fs.openOutputPredicate = { node, _ ->
            if ((node.name ?: "").startsWith(".wds-resume-")) {
                sidecarOpens++
                sidecarOpens > 1
            } else {
                false
            }
        }
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("creation succeeded then in-place update failed", sidecarOpens >= 2)
        assertFalse(hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
    }

    @Test
    fun refreshFailureOnCancellationCleansCandidatePartial() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = ByteArray(256 * 1024) { (it % 251).toByte() }
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var sidecarOpens = 0
        f.fs.openOutputPredicate = { node, _ ->
            if ((node.name ?: "").startsWith(".wds-resume-")) {
                sidecarOpens++
                sidecarOpens > 1
            } else {
                false
            }
        }
        val entered = CountDownLatch(1)
        lateinit var job: Job
        f.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.Full(
                scriptedResponseBody(
                    content,
                    onRead = { read ->
                        if (read >= 64 * 1024) {
                            entered.countDown()
                            job.cancel()
                        }
                    },
                ),
            )
        }
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { f.engine.runAll() }
        job.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.join()
        assertTrue(job.isCancelled)
        assertTrue("refresh update attempted after progress", sidecarOpens >= 2)
        assertFalse("refresh failure must not keep orphan temp/sidecar", hasResumeResidue(f))
        assertTrue(f.fs.children(root).isEmpty())
    }

    @Test
    fun rangedRetryWithoutCrossRunStablePairStillVerifiesNormalAndDetectsTamper() {
        val fixtures: List<Pair<String, () -> EngineFixture>> = listOf(
            "unknown-size" to {
                EngineFixture().also { it.remote.listedSizes["sync/a.bin"] = -1L }
            },
            "key-unavailable" to { EngineFixture(resumeKey = null) },
        )
        val content = "0123456789ABCDEF".toByteArray()
        for ((label, create) in fixtures) {
            // Normal ranged retry (cross-run ineligible or key unavailable) succeeds.
            val f = create()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            var first = true
            f.remote.openGetRangeHandler = { call, _ ->
                if (first && call.offset == 0L) {
                    first = false
                    RangeGetResult.Full(
                        scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")),
                    )
                } else {
                    null
                }
            }
            val s = sync(f.engine)
            assertEquals("$label normal errors", 0, s.errors)
            assertEquals("$label normal downloaded", 1, s.downloaded)
            assertEquals("$label normal ranged offsets", listOf(0L, 6L), f.remote.rangeGetCalls.map { it.offset })
            val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" } as FakeLocalFs.Node
            assertArrayEquals("$label normal content", content, local.content)
            assertFalse("$label normal no residue", hasResumeResidue(f))
            assertTrue(
                "$label normal never creates sidecar",
                f.fs.allNodes.none { (it.name ?: "").startsWith(".wds-resume-") },
            )
            assertTrue("$label normal resumed diagnostic", f.store.state.transferDiagnostics.last().resumeUsed)

            // Same ranged retry with a same-length final temp tamper fails safe.
            val g = create()
            val gRoot = g.tree()
            val gRule = g.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            g.setState(listOf(gRule))
            g.remote.addFile("sync/a.bin", content)
            g.remote.etags["sync/a.bin"] = "\"e1\""
            var gFirst = true
            g.remote.openGetRangeHandler = { call, _ ->
                if (gFirst && call.offset == 0L) {
                    gFirst = false
                    RangeGetResult.Full(
                        scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")),
                    )
                } else {
                    null
                }
            }
            g.fs.afterOutputClosed = { node ->
                if ((node.name ?: "").startsWith(".wds-part-") && node.content.size == content.size) {
                    node.content = node.content.copyOf().also {
                        it[0] = (it[0].toInt() xor 0x40).toByte()
                    }
                }
            }
            val st = sync(g.engine)
            assertEquals("$label tamper errors", 1, st.errors)
            assertEquals("$label tamper downloaded", 0, st.downloaded)
            assertEquals("$label tamper ranged offsets", listOf(0L, 6L), g.remote.rangeGetCalls.map { it.offset })
            assertTrue(
                "$label tamper digest mismatch",
                g.store.state.logs.last().message.contains("digest mismatch"),
            )
            assertTrue(
                "$label tamper no target",
                g.fs.children(gRoot).none { it.isFile && it.name == "a.bin" },
            )
            assertFalse("$label tamper no residue", hasResumeResidue(g))
            assertTrue(
                "$label tamper never creates sidecar",
                g.fs.allNodes.none { (it.name ?: "").startsWith(".wds-resume-") },
            )
            assertTrue("$label tamper no records", g.store.state.syncedFiles.isEmpty())
        }
    }

    @Test
    fun zeroByteRangedRetriesDoNotTouchTempMtimeOrExtendRetention() {
        val f = EngineFixture()
        val root = f.tree()
        val start = f.now
        f.fs.afterOutputClosed = { node ->
            val n = node.name ?: ""
            if (n.startsWith(".wds-part-") || n.startsWith(".wds-resume-")) node.modified = f.now
        }
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
        assertEquals(1, sync(f.engine).errors)
        val temp = f.fs.children(root).single {
            it.name == tempName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        val side = f.fs.children(root).single {
            it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
        } as FakeLocalFs.Node
        assertEquals(start, temp.modified)
        assertEquals(start, side.modified)

        f.now = start + 2 * day
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 6L) {
                RangeGetResult.Partial(
                    body = scriptedResponseBody(ByteArray(0)),
                    start = 6L,
                    endInclusive = content.size - 1L,
                    total = content.size.toLong(),
                )
            } else {
                null
            }
        }
        f.remote.rangeGetCalls.clear()
        val exhausted = sync(f.engine)
        assertEquals(1, exhausted.errors)
        assertTrue(f.remote.rangeGetCalls.isNotEmpty())
        assertTrue(f.remote.rangeGetCalls.all { it.offset == 6L })
        assertEquals("zero-byte wa must not bump temp mtime", start, temp.modified)
        assertEquals("zero-byte retries must not extend sidecar mtime", start, side.modified)
        assertTrue("valid pair kept for next run", temp.exists() && side.exists())

        f.fs.afterOutputClosed = null
        f.remote.openGetRangeHandler = null
        f.remote.rangeGetCalls.clear()
        val resumed = sync(f.engine)
        assertEquals(0, resumed.errors)
        assertEquals(1, resumed.downloaded)
        assertEquals(listOf(6L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertFalse(hasResumeResidue(f))
    }

}
