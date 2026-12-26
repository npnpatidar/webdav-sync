package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cheap boundary tests for download size caps (no multi-megabyte transfers).
 * Uses scripted 206 Content-Range totals to exercise the cap math.
 */
class DownloadCapTest {

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun noExistingTemps(f: EngineFixture): Boolean =
        f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") }

    @Test
    fun listedSizeExactlyAbsoluteCapIsNotRejectedBeforeGet() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/atlimit.bin", "tiny".toByteArray())
        f.remote.listedSizes["sync/atlimit.bin"] = SyncEngine.MAX_REMOTE_DOWNLOAD_BYTES

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertTrue("GET must be attempted for a listing size of exactly 8 GiB", f.remote.rangeGetCalls.isNotEmpty())
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val log = f.store.state.logs.single().message
        assertFalse("exactly 8 GiB must not hit the pre-GET limit rejection: $log", log.contains("8 GiB download limit"))
        assertTrue("short fake body should fail incomplete: $log", log.contains("incomplete"))
    }

    @Test
    fun listedSizeAboveAbsoluteCapIsRejectedBeforeAnyGet() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        f.remote.addFile("sync/huge.bin", "tiny".toByteArray())
        f.remote.listedSizes["sync/huge.bin"] = SyncEngine.MAX_REMOTE_DOWNLOAD_BYTES + 1
        var getCalled = false
        f.remote.beforeGet = { getCalled = true }

        val s = sync(f.engine)
        assertEquals(0, s.downloaded)
        assertEquals(1, s.errors)
        assertFalse("must reject before GET", getCalled)
        assertTrue(f.remote.rangeGetCalls.isEmpty())
        assertTrue(f.fs.children(root).isEmpty())
        assertTrue(noExistingTemps(f))
        assertTrue(f.store.state.logs.single().message.contains("8 GiB download limit"))
    }

    @Test
    fun unknownSize206TotalAboveUnknownCapIsRejectedWithoutTargetOrTemp() {
        val body = ByteArray(6) { (it + 1).toByte() }
        val oversizeTotals = listOf(
            SyncEngine.MAX_UNKNOWN_REMOTE_BYTES + 1,
            600L * 1024 * 1024,
            SyncEngine.MAX_REMOTE_DOWNLOAD_BYTES + 1,
        )
        for (total in oversizeTotals) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.bin", body)
            f.remote.listedSizes["sync/a.bin"] = -1L
            f.remote.openGetRangeHandler = { _, _ ->
                RangeGetResult.Partial(
                    body = scriptedResponseBody(body),
                    start = 0,
                    endInclusive = 5,
                    total = total,
                )
            }

            val s = sync(f.engine)
            assertEquals("total=$total", 0, s.downloaded)
            assertEquals("total=$total", 1, s.errors)
            assertEquals("total=$total", 1, f.remote.rangeGetCalls.size)
            assertTrue("total=$total no target", f.fs.children(root).isEmpty())
            assertTrue("total=$total no temp", noExistingTemps(f))
            assertTrue("total=$total no record", f.store.state.syncedFiles.isEmpty())
            val log = f.store.state.logs.single().message
            assertTrue("total=$total log=$log", log.contains("download limit"))
        }
    }

    @Test
    fun unknownSizeNumericTotalWithinCapDownloadsSmallFile() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync")
        f.setState(listOf(rule))
        val body = ByteArray(6) { (it + 10).toByte() }
        f.remote.addFile("sync/a.bin", body)
        f.remote.listedSizes["sync/a.bin"] = -1L
        f.remote.openGetRangeHandler = { _, _ ->
            RangeGetResult.Partial(
                body = scriptedResponseBody(body),
                start = 0,
                endInclusive = 5,
                total = 6,
            )
        }

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertEquals(1, f.remote.rangeGetCalls.size)
        val local = f.fs.children(root).single { it.isFile && it.name == "a.bin" }
        assertArrayEquals(body, (local as FakeLocalFs.Node).content)
        assertTrue(noExistingTemps(f))
    }
}
