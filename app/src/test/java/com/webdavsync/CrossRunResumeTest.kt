package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Cross-run resume for resumable (strong ETag + known listing size) downloads. */
class CrossRunResumeTest {

    private val hour = 60L * 60L * 1000L
    private val day = 24L * hour

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(bytes: ByteArray): String = ContentHash.sha256(ByteArrayInputStream(bytes))

    private fun keyFor(ruleId: String, relativePath: String, remotePath: String): String =
        SyncEngine.resumeKeyFor(ruleId, relativePath, remotePath)

    private fun tempName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-part-" + keyFor(ruleId, relativePath, remotePath)

    private fun sidecarName(ruleId: String, relativePath: String, remotePath: String): String =
        ".wds-resume-" + keyFor(ruleId, relativePath, remotePath)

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
        assertTrue(sidecarText.contains("v=1"))
        assertTrue(sidecarText.contains("size=16"))
        assertTrue(sidecarText.contains("enc=0"))
        assertFalse("sidecar must not leak plaintext name", sidecarText.contains("a.bin"))
        assertFalse("sidecar must not leak content", sidecarText.contains("0123456789"))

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
}
