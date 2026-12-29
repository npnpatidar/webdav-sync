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
        val etag = b64("\"e1\"")
        val valid = "v=1\nsize=16\netag=$etag\nenc=0\n"
        val invalid = listOf(
            "future v=2" to valid.replace("v=1", "v=2"),
            "duplicate line" to "v=1\nsize=16\nsize=16\netag=$etag\nenc=0\n",
            "malformed line" to "v=1\nsize=16\nnot-a-line\netag=$etag\nenc=0\n",
            "missing enc" to "v=1\nsize=16\netag=$etag\n",
            "missing v" to "size=16\netag=$etag\nenc=0\n",
            "unknown key" to "$valid extra=1\n",
            "bad base64" to "v=1\nsize=16\netag=!!!\nenc=0\n",
            "negative size" to "v=1\nsize=-1\netag=$etag\nenc=0\n",
            "bad enc" to "v=1\nsize=16\netag=$etag\nenc=2\n",
            "oversized" to valid + "x".repeat(1100) + "\n",
        )
        for ((caseName, text) in invalid) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "0123456789ABCDEF".toByteArray()
            f.remote.addFile("sync/a.bin", content)
            f.remote.etags["sync/a.bin"] = "\"e1\""
            partialThen503(f, content, deliverBytes = 6, path = "sync/a.bin")
            assertEquals("$caseName first errors", 1, sync(f.engine).errors)
            val sidecar = f.fs.children(root).single {
                it.name == sidecarName(rule.id, "a.bin", "sync/a.bin")
            } as FakeLocalFs.Node
            sidecar.content = text.toByteArray()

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
}
