package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.InvalidResponseException
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Range-resume download behavior end to end with FakeRemote/FakeLocalFs. */
class DownloadResumeTest {

    private val day = 24L * 60 * 60 * 1000

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun noExistingTemps(f: EngineFixture): Boolean =
        f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") }

    private fun fullBytes(bytes: ByteArray) =
        RangeGetResult.Full(scriptedResponseBody(bytes))

    private fun partialBytes(
        bytes: ByteArray,
        start: Long,
        endInclusive: Long,
        total: Long?,
        deliverBytes: Int = bytes.size,
        error: IOException? = null,
    ) = RangeGetResult.Partial(
        body = scriptedResponseBody(bytes, deliverBytes, error),
        start = start,
        endInclusive = endInclusive,
        total = total,
    )

    private fun encryptBytes(plain: ByteArray, pass: String, format: String): ByteArray {
        val out = ByteArrayOutputStream()
        when (format) {
            "WDS2" -> FileCrypto.encryptLegacyV2(ByteArrayInputStream(plain), out, pass)
            "WDS4" -> FileCrypto.encryptPadded(
                ByteArrayInputStream(plain), out, pass, plain.size.toLong(),
            )
            else -> FileCrypto.encrypt(ByteArrayInputStream(plain), out, pass)
        }
        return out.toByteArray()
    }

    @Test
    fun midStreamResetResumesAtOffsetWithIfRangeAndLeavesNoTemps() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = IOException("connection reset")),
                )
            } else {
                null
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(2, f.remote.rangeGetCalls.size)
        assertEquals(0L, f.remote.rangeGetCalls[0].offset)
        assertNull(f.remote.rangeGetCalls[0].ifRangeEtag)
        assertEquals(6L, f.remote.rangeGetCalls[1].offset)
        assertNull(f.remote.rangeGetCalls[1].ifMatchEtag)
        assertEquals("\"e1\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
        assertEquals(16L, f.store.state.syncedFiles.single().localSize)
        assertEquals(16L, f.store.state.syncedFiles.single().remoteSize)
        assertEquals(LogOutcome.SUCCESS, f.store.state.logs.single().outcome)
        // Unencrypted downloads use exactly one temp per invocation.
        assertEquals(1, f.fs.createdTempNames.size)
    }

    @Test
    fun fullResponseAtOffsetRestartsWithoutDuplicatingBytes() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "abcdefghijklmnop".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")),
                )
            } else {
                // Server ignored Range and sent the whole representation again.
                fullBytes(content)
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 6L), f.remote.rangeGetCalls.map { it.offset })
        assertEquals("\"e1\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals("must be the full file once, never partial+full", content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
        assertEquals(2, f.fs.createdTempNames.size)
    }

    @Test
    fun weakOrMissingEtagRestartsFromZeroInsteadOfSplicing() {
        for (etag in listOf<String?>("W/\"e1\"", null)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "0123456789".toByteArray()
            f.remote.addFile("sync/a.bin", content)
            if (etag != null) f.remote.etags["sync/a.bin"] = etag
            f.remote.openGetRangeHandler = { call, _ ->
                if (call.offset == 0L && f.remote.rangeGetCalls.size == 1) {
                    RangeGetResult.Full(
                        scriptedResponseBody(content, deliverBytes = 5, error = IOException("reset")),
                    )
                } else {
                    null
                }
            }

            val s = sync(f.engine)
            assertEquals(0, s.errors)
            assertEquals(1, s.downloaded)
            assertEquals(2, f.remote.rangeGetCalls.size)
            assertEquals(0L, f.remote.rangeGetCalls[1].offset)
            assertNull(f.remote.rangeGetCalls[1].ifRangeEtag)
            val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
            assertArrayEquals(content, (local as FakeLocalFs.Node).content)
            assertTrue(noExistingTemps(f))
            assertArrayEquals("no duplicated prefix", content, (local as FakeLocalFs.Node).content)
            assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        }
    }

    @Test
    fun ifRangeMismatchReturnsFullResponseAndRestartsSafely() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val oldContent = "OLD-0123456789AB".toByteArray()
        val newContent = "NEW-abcdefghijkl".toByteArray()
        f.remote.addFile("sync/a.bin", oldContent)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(oldContent, deliverBytes = 5, error = IOException("reset")),
                )
            } else {
                f.remote.files["sync/a.bin"] = newContent
                f.remote.etags["sync/a.bin"] = "\"e2\""
                null // default fake sees If-Range "e1" mismatch -> 200 Full
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 5L), f.remote.rangeGetCalls.map { it.offset })
        assertEquals("\"e1\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(newContent, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
    }

    @Test
    fun retryable503KeepsPartialBytesThenResumes() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789abcdefghij".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var calls = 0
        f.remote.openGetRangeHandler = { call, _ ->
            when (calls++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 7, error = IOException("reset")),
                )
                1 -> throw HttpStatusException(503, "GET sync/a.bin: server unavailable or in maintenance mode (503)")
                else -> null
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 7L, 7L), f.remote.rangeGetCalls.map { it.offset })
        assertEquals("\"e1\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        assertEquals("\"e1\"", f.remote.rangeGetCalls[2].ifRangeEtag)
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
    }

    @Test
    fun allRetryableHttpCodesAreRetriedAndSucceed() {
        for (code in listOf(408, 429, 500, 502, 503, 504)) {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            val content = "abcdef".toByteArray()
            f.remote.addFile("sync/a.txt", content)
            var calls = 0
            f.remote.openGetRangeHandler = { _, _ ->
                if (calls++ == 0) throw HttpStatusException(code, "GET sync/a.txt: HTTP $code")
                null
            }
            val s = sync(f.engine)
            assertEquals("code $code", 1, s.downloaded)
            assertEquals("code $code", 0, s.errors)
            assertEquals("code $code", 2, f.remote.rangeGetCalls.size)
            val local = f.fs.allNodes.single { it.name == "a.txt" && it.existsFlag }
            assertArrayEquals(content, (local as FakeLocalFs.Node).content)
            assertTrue("code $code", noExistingTemps(f))
        }
    }

    @Test
    fun nonRetryableHttpStatusesAreNeverRetried() {
        for (code in listOf(400, 401, 403, 404, 409, 412)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.txt", "hello".toByteArray())
            f.remote.openGetRangeHandler = { _, _ ->
                throw HttpStatusException(code, "GET sync/a.txt: server answered HTTP $code")
            }
            val s = sync(f.engine)
            assertEquals("code $code", 0, s.downloaded)
            assertEquals("code $code", 1, s.errors)
            assertEquals("code $code", 1, f.remote.rangeGetCalls.size)
            assertTrue("code $code", f.fs.children(root).isEmpty())
            assertTrue("code $code", noExistingTemps(f))
            assertTrue(f.store.state.logs.single().message.contains("HTTP $code"))
        }
    }

    @Test
    fun preconditionFailedAndProtocolViolationsAreNotRetried() {
        // 412 returned as a sealed result.
        val f1 = EngineFixture()
        f1.tree()
        val r1 = f1.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f1.setState(listOf(r1))
        f1.remote.addFile("sync/a.txt", "hello".toByteArray())
        f1.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.PreconditionFailed("GET sync/a.txt: remote file changed since listing (412)")
        }
        val s1 = sync(f1.engine)
        assertEquals(1, s1.errors)
        assertEquals(1, f1.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f1))
        assertTrue(f1.store.state.logs.single().message.contains("412"))

        // Malformed Content-Range / forced encoding are protocol violations.
        val f2 = EngineFixture()
        f2.tree()
        val r2 = f2.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f2.setState(listOf(r2))
        f2.remote.addFile("sync/a.txt", "hello".toByteArray())
        f2.remote.openGetRangeHandler = { _, _ ->
            throw InvalidResponseException("GET sync/a.txt: invalid or missing Content-Range header on 206 response")
        }
        val s2 = sync(f2.engine)
        assertEquals(1, s2.errors)
        assertEquals(1, f2.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f2))
        assertTrue(f2.store.state.logs.single().message.contains("Content-Range"))
    }

    @Test
    fun localWriteFailureIsNotRetriedAndCleansTemp() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello".toByteArray())
        f.fs.failOpenOutputForTemp = true

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertEquals(1, f.remote.rangeGetCalls.size)
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.logs.single().message.contains("Cannot write temp file"))
    }

    @Test
    fun boundedAttemptsFailureCleansTempAndLogs() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", content)
        f.remote.etags["sync/a.txt"] = "\"e1\""
        var calls = 0
        f.remote.openGetRangeHandler = { _, _ ->
            if (calls++ == 0) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 4, error = IOException("reset")),
                )
            } else {
                throw HttpStatusException(503, "GET sync/a.txt: server unavailable or in maintenance mode (503)")
            }
        }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertEquals(SyncEngine.MAX_DOWNLOAD_ATTEMPTS, f.remote.rangeGetCalls.size)
        assertEquals(listOf(0L, 4L, 4L, 4L), f.remote.rangeGetCalls.map { it.offset })
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("download a.txt failed"))
        assertTrue(log.message.contains("503"))
    }

    @Test
    fun malformedWrongStartAndMismatchedTotalAreRejectedSafely() {
        // Wrong Content-Range start after a resumed attempt.
        val f1 = EngineFixture()
        f1.tree()
        val r1 = f1.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f1.setState(listOf(r1))
        val content1 = "0123456789ABCDEF".toByteArray()
        f1.remote.addFile("sync/a.bin", content1)
        f1.remote.etags["sync/a.bin"] = "\"e1\""
        var n1 = 0
        f1.remote.openGetRangeHandler = { _, _ ->
            when (n1++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content1, deliverBytes = 5, error = IOException("reset")),
                )
                else -> partialBytes(byteArrayOf(1, 2, 3, 4), start = 4, endInclusive = 7, total = 16)
            }
        }
        val s1 = sync(f1.engine)
        assertEquals(1, s1.errors)
        assertEquals(2, f1.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f1))
        assertTrue(f1.store.state.logs.single().message.contains("malformed range response"))

        // Server total disagrees with the listing size.
        val f2 = EngineFixture()
        f2.tree()
        val r2 = f2.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f2.setState(listOf(r2))
        f2.remote.addFile("sync/a.bin", ByteArray(8))
        f2.remote.etags["sync/a.bin"] = "\"e1\""
        f2.remote.openGetRangeHandler = { _, _ ->
            partialBytes(ByteArray(4), start = 0, endInclusive = 3, total = 20)
        }
        val s2 = sync(f2.engine)
        assertEquals(1, s2.errors)
        assertEquals(1, f2.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f2))
        assertTrue(f2.store.state.logs.single().message.contains("size mismatch"))

        // Unknown listing size: numeric total changing between attempts fails.
        val f3 = EngineFixture()
        f3.tree()
        val r3 = f3.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f3.setState(listOf(r3))
        val content3 = ByteArray(20)
        f3.remote.addFile("sync/a.bin", content3)
        f3.remote.listedSizes["sync/a.bin"] = -1L
        f3.remote.etags["sync/a.bin"] = "\"e1\""
        var n3 = 0
        f3.remote.openGetRangeHandler = { call, _ ->
            when (n3++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content3, deliverBytes = 4, error = IOException("reset")),
                )
                1 -> RangeGetResult.Partial(
                    body = scriptedResponseBody(ByteArray(4)),
                    start = call.offset,
                    endInclusive = call.offset + 3,
                    total = 12,
                )
                else -> RangeGetResult.Partial(
                    body = scriptedResponseBody(ByteArray(4)),
                    start = call.offset,
                    endInclusive = call.offset + 3,
                    total = 20,
                )
            }
        }
        val s3 = sync(f3.engine)
        assertEquals(1, s3.errors)
        assertTrue(f3.remote.rangeGetCalls.size >= 3)
        assertTrue(noExistingTemps(f3))
        assertTrue(f3.store.state.logs.single().message.contains("size changed"))
    }

    @Test
    fun unsatisfiable416RestartsOnceThenFailsIfRepeated() {
        val content = "0123456789ABCDEF".toByteArray()
        // First 416 after partial bytes restarts from zero and succeeds.
        val f1 = EngineFixture()
        f1.tree()
        val r1 = f1.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f1.setState(listOf(r1))
        f1.remote.addFile("sync/a.bin", content)
        f1.remote.etags["sync/a.bin"] = "\"e1\""
        var n1 = 0
        f1.remote.openGetRangeHandler = { _, _ ->
            when (n1++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 5, error = IOException("reset")),
                )
                1 -> RangeGetResult.Unsatisfiable(16, "GET sync/a.bin: requested range is not satisfiable (416)")
                else -> null
            }
        }
        val s1 = sync(f1.engine)
        assertEquals(0, s1.errors)
        assertEquals(1, s1.downloaded)
        assertEquals(listOf(0L, 5L, 0L), f1.remote.rangeGetCalls.map { it.offset })
        val local = f1.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f1))

        // Repeating 416 (even after reset) fails and cleans up.
        val f2 = EngineFixture()
        f2.tree()
        val r2 = f2.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f2.setState(listOf(r2))
        f2.remote.addFile("sync/a.bin", content)
        f2.remote.etags["sync/a.bin"] = "\"e1\""
        var n2 = 0
        f2.remote.openGetRangeHandler = { _, _ ->
            when (n2++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 5, error = IOException("reset")),
                )
                else -> RangeGetResult.Unsatisfiable(16, "GET sync/a.bin: requested range is not satisfiable (416)")
            }
        }
        val s2 = sync(f2.engine)
        assertEquals(1, s2.errors)
        assertEquals(3, f2.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f2))
        assertTrue(f2.fs.allNodes.none { it.name == "a.bin" && it.existsFlag })
        assertTrue(f2.store.state.logs.single().message.contains("416"))
    }

    @Test
    fun perAttemptCapEnforcedAcrossResumesIsFatal() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = ByteArray(16) { it.toByte() }
        f.remote.addFile("sync/a.bin", content)
        f.remote.listedSizes["sync/a.bin"] = 10L // known cap 10
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var calls = 0
        f.remote.openGetRangeHandler = { call, _ ->
            when (calls++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")),
                )
                else -> RangeGetResult.Partial(
                    // Content-Range only promises 4 bytes; body tries to send 10.
                    body = scriptedResponseBody(ByteArray(10) { 9 }),
                    start = call.offset,
                    endInclusive = 9,
                    total = 10,
                )
            }
        }
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(2, f.remote.rangeGetCalls.size)
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.logs.single().message.contains("size mismatch"))
    }

    @Test
    fun shortPartialStreamIsRetriedAndResumed() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var calls = 0
        f.remote.openGetRangeHandler = { call, _ ->
            if (calls++ == 0) {
                // Claims bytes 0-7 but cleanly EOFs after 4 bytes.
                RangeGetResult.Partial(
                    body = scriptedResponseBody(content, deliverBytes = 4),
                    start = 0,
                    endInclusive = 7,
                    total = 16,
                )
            } else {
                null
            }
        }
        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 4L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
    }

    @Test
    fun providerIgnoringAppendRestartsOnceFromZero() {
        val f = EngineFixture()
        f.tree()
        f.fs.ignoreAppendMode = true
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L && f.remote.rangeGetCalls.size == 1) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 6, error = IOException("reset")),
                )
            } else {
                null
            }
        }
        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 6L, 0L), f.remote.rangeGetCalls.map { it.offset })
        val local = f.fs.allNodes.single { it.name == "a.bin" && it.existsFlag }
        assertArrayEquals(content, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
        assertEquals(2, f.fs.createdTempNames.size)
    }

    @Test
    fun encryptedResumeWorksForWds3PaddedWds4AndLegacyWds2WithTwoTemps() {
        val pass = "correct horse battery staple"
        val plain = "secret-resume-payload-".repeat(16).toByteArray()
        for (format in listOf("WDS3", "WDS4", "WDS2")) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
                encryption = true, passphrase = pass,
            )
            f.setState(listOf(rule))
            val cipher = encryptBytes(plain, pass, format)
            val half = cipher.size / 2
            f.remote.addFile("vault/a.txt.enc", cipher)
            f.remote.etags["vault/a.txt.enc"] = "\"e1\""
            f.remote.openGetRangeHandler = { call, _ ->
                if (call.offset == 0L) {
                    RangeGetResult.Full(
                        scriptedResponseBody(cipher, deliverBytes = half, error = IOException("reset")),
                    )
                } else {
                    null
                }
            }

            val s = sync(f.engine)
            assertEquals("$format errors", 0, s.errors)
            assertEquals("$format downloaded", 1, s.downloaded)
            assertEquals("$format calls", 2, f.remote.rangeGetCalls.size)
            assertEquals("$format offset", half.toLong(), f.remote.rangeGetCalls[1].offset)
            assertEquals("$format ifRange", "\"e1\"", f.remote.rangeGetCalls[1].ifRangeEtag)
            val local = f.fs.allNodes.single { it.name == "a.txt" && it.existsFlag }
            assertArrayEquals("$format plaintext", plain, (local as FakeLocalFs.Node).content)
            assertTrue("$format temps", noExistingTemps(f))
            assertEquals("$format two temps (cipher + plain)", 2, f.fs.createdTempNames.size)
            assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-part-") })
        }
    }

    @Test
    fun encryptedWrongPassphraseCleansBothCipherAndPlainTemps() {
        val plain = "top-secret-data-".repeat(20).toByteArray()
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = "wrong long passphrase",
        )
        f.setState(listOf(rule))
        val cipher = encryptBytes(plain, "correct horse battery staple", "WDS3")
        f.remote.addFile("vault/a.txt.enc", cipher)
        f.remote.etags["vault/a.txt.enc"] = "\"e1\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(cipher, deliverBytes = cipher.size / 2, error = IOException("reset")),
                )
            } else {
                null
            }
        }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertEquals(2, f.remote.rangeGetCalls.size)
        assertTrue("no target or temp left behind", f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertEquals("cipher temp + plain temp were both created", 2, f.fs.createdTempNames.size)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.store.state.logs.single().message.contains("download a.txt failed"))
    }

    @Test
    fun encryptedCiphertextSizeOverflowFailsBeforeCreatingPlainTemp() {
        val pass = "correct horse battery staple"
        val plain = "payload".repeat(100).toByteArray()
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val cipher = encryptBytes(plain, pass, "WDS3")
        f.remote.addFile("vault/a.txt.enc", cipher)
        f.remote.listedSizes["vault/a.txt.enc"] = cipher.size - 1L

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertEquals(1, f.remote.rangeGetCalls.size)
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertEquals("decrypt/plain temp must not be created after cipher cap failure", 1, f.fs.createdTempNames.size)
        assertTrue(f.store.state.logs.single().message.contains("size mismatch"))
    }

    @Test
    fun replaceExistingResumePromotesNewContentAndKeepsOldInTrash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(newContent, deliverBytes = 6, error = IOException("reset")),
                )
            } else {
                null
            }
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertEquals(listOf(0L, 6L), f.remote.rangeGetCalls.map { it.offset })
        assertEquals("\"e2\"", f.remote.rangeGetCalls[0].ifMatchEtag)
        assertEquals("\"e2\"", f.remote.rangeGetCalls[1].ifMatchEtag)
        assertEquals("\"e2\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        val current = f.fs.children(root).single { it.name == "a.txt" }
        assertArrayEquals(newContent, (current as FakeLocalFs.Node).content)
        val trashed = f.fs.children(root).single { (it.name ?: "").startsWith(".wds-trash-") && it.name!!.endsWith("-a.txt") }
        assertArrayEquals("old content preserved in local trash", "abc".toByteArray(), (trashed as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
        val log = f.store.state.logs.single()
        assertTrue(log.message.contains("remote edit propagated to phone a.txt"))
    }

    @Test
    fun replaceDownload412KeepsExistingFileAndDoesNotCreateTrashBackup() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "abc".toByteArray(), modified = 500L)
        val newContent = "0123456789abcdef".toByteArray()
        f.remote.addFile("sync/a.txt", newContent)
        f.remote.etags["sync/a.txt"] = "\"e2\""
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))
        var calls = 0
        f.remote.openGetRangeHandler = { _, _ ->
            when (calls++) {
                0 -> RangeGetResult.Full(
                    scriptedResponseBody(newContent, deliverBytes = 6, error = IOException("reset")),
                )
                else -> RangeGetResult.PreconditionFailed("GET sync/a.txt: remote file changed since listing (412)")
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertEquals(2, f.remote.rangeGetCalls.size)
        assertEquals("\"e2\"", f.remote.rangeGetCalls[0].ifMatchEtag)
        assertEquals("\"e2\"", f.remote.rangeGetCalls[1].ifMatchEtag)
        val existing = f.fs.children(root).single { it.isFile }
        assertEquals("a.txt", existing.name)
        assertArrayEquals("existing local file must be untouched", "abc".toByteArray(), (existing as FakeLocalFs.Node).content)
        assertTrue("412 before promote must not move existing into trash", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.logs.single().message.contains("412"))
    }

    @Test
    fun targetRaceDuringResumedDownloadAbortsKeepingExistingFile() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val content = "0123456789ABCDEF".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "\"e1\""
        var added = false
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 5, error = IOException("reset")),
                )
            } else {
                if (!added) {
                    added = true
                    f.fs.addFile(root, "a.bin", "my local edit".toByteArray(), modified = 700L)
                }
                null
            }
        }
        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        val existing = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals("my local edit".toByteArray(), (existing as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.logs.single().message.contains("target appeared during download"))
    }

    @Test
    fun cancellationDuringDownloadCleansTempAndRethrows() = runBlocking {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "hello world".toByteArray())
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
        assertTrue("no temp may survive cancellation", noExistingTemps(f))
        assertTrue("no target may be created on cancellation", f.fs.children(root).isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
    }
}
