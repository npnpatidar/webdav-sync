package com.webdavsync

import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.WebDavUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * ARCH-07 deterministic JVM performance harness / benchmark fixtures.
 *
 * These tests are intentionally pure JVM and deterministic (no live server,
 * no database, no wall-clock fixture inputs). Each benchmark prints a
 * `PERF|...` line so Gradle logs and scripts/perf-harness.sh reports capture
 * the exact timing baseline. Thresholds are generous regression ceilings
 * (10-15 s per benchmark) rather than tight microbenchmark targets, so they
 * run reliably on loaded CI workers while still catching accidental quadratic
 * or unbounded behaviour. Set WEBDAV_PERF_QUICK=1 (or pass --quick to
 * scripts/perf-harness.sh) to shrink the extended fixtures for a fast check.
 */
class PerformanceHarnessTest {

    private val quickMode: Boolean = System.getenv("WEBDAV_PERF_QUICK") == "1"

    private data class Timed<T>(val value: T, val elapsedMs: Long)

    private fun <T> measure(
        name: String,
        operations: Int,
        thresholdMs: Long,
        block: () -> T,
    ): Timed<T> {
        val start = System.nanoTime()
        val value = block()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        val ok = elapsedMs <= thresholdMs
        println(
            "PERF|$name|elapsed_ms=$elapsedMs|threshold_ms=$thresholdMs|" +
                "operations=$operations|result=${if (ok) "OK" else "FAIL"}",
        )
        assertTrue(
            "$name took ${elapsedMs}ms (threshold ${thresholdMs}ms, operations=$operations)",
            ok,
        )
        return Timed(value, elapsedMs)
    }

    private fun scaled(full: Int, quickDivisor: Int = 5): Int =
        if (quickMode) maxOf(1, full / quickDivisor) else full

    private fun baseRecord(
        path: String,
        localSize: Long,
        localModified: Long,
        remoteSize: Long,
        remoteModified: Long,
        etag: String?,
        tombstone: Boolean = false,
    ) = SyncedFileRecord(
        localUri = "content://doc/$path",
        ruleId = "r1",
        relativePath = path,
        syncedAtEpochMs = 1_700_000_000_000L,
        direction = "UPLOAD",
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        remoteModified = remoteModified,
        tombstone = tombstone,
        remoteEtag = etag,
    )

    @Test
    fun plannerLargeTree10kMixedOpsWithinBudget() {
        val unchangedN = scaled(1200)
        val uploadN = scaled(1200)
        val downloadN = scaled(1200)
        val conflictN = scaled(1200)
        val replaceUploadN = scaled(1000)
        val replaceDownloadN = scaled(1000)
        val deleteLocalN = scaled(1000)
        val deleteRemoteN = scaled(1000)
        val filteredTmpN = scaled(300)
        val filteredSecretN = scaled(300)
        val filteredRegexN = scaled(300)
        val filteredMetaN = scaled(300)
        val total = unchangedN + uploadN + downloadN + conflictN +
            replaceUploadN + replaceDownloadN + deleteLocalN + deleteRemoteN +
            filteredTmpN + filteredSecretN + filteredRegexN + filteredMetaN
        if (!quickMode) assertEquals(10_000, total)

        val baseTimes = 1_700_000_000_000L
        val prefixes = arrayOf("docs/2026", "photos/2026", "data/2026")
        fun normalPath(group: String, i: Int): String =
            "${prefixes[i % prefixes.size]}/$group/file-$i.txt"

        val locals = ArrayList<LocalEntry>(total)
        val remotes = ArrayList<RemoteEntry>(total)
        val records = HashMap<String, SyncedFileRecord>(total)
        val expectedUploads = ArrayList<String>()
        val expectedDownloads = ArrayList<String>()
        val expectedConflicts = ArrayList<String>()
        val expectedReplaceUploads = ArrayList<String>()
        val expectedReplaceDownloads = ArrayList<String>()
        val expectedDeleteLocals = ArrayList<String>()
        val expectedDeleteRemotes = ArrayList<String>()
        val filteredPaths = ArrayList<String>()

        fun size(i: Int): Long = 100L + (i % 997)
        fun mtime(i: Int): Long = baseTimes + i.toLong()

        // Unchanged in-sync paths with baseline records.
        for (i in 0 until unchangedN) {
            val p = normalPath("same", i)
            val s = size(i)
            val m = mtime(i)
            val e = "\"e-$i\""
            locals += LocalEntry(p, s, m)
            remotes += RemoteEntry(p, s, m, e)
            records[p] = baseRecord(p, s, m, s, m, e)
        }
        // Local-only uploads.
        for (i in 0 until uploadN) {
            val p = normalPath("up", i)
            locals += LocalEntry(p, size(i), mtime(i))
            expectedUploads += p
        }
        // Remote-only downloads.
        for (i in 0 until downloadN) {
            val p = normalPath("down", i)
            remotes += RemoteEntry(p, size(i), mtime(i), "\"d-$i\"")
            expectedDownloads += p
        }
        // Conflict-heavy: both sides present with differing known sizes.
        for (i in 0 until conflictN) {
            val p = normalPath("conflict", i)
            val s = size(i)
            locals += LocalEntry(p, s, mtime(i))
            remotes += RemoteEntry(p, s + 1L, mtime(i), "\"c-$i\"")
            expectedConflicts += p
        }
        // Edit propagation: local changed, remote unchanged.
        for (i in 0 until replaceUploadN) {
            val p = normalPath("repl-up", i)
            val s = size(i)
            val m = mtime(i)
            val e = "\"ru-$i\""
            locals += LocalEntry(p, s, m + 10L)
            remotes += RemoteEntry(p, s, m, e)
            records[p] = baseRecord(p, s, m, s, m, e)
            expectedReplaceUploads += p
        }
        // Edit propagation: remote changed via ETag, local unchanged.
        for (i in 0 until replaceDownloadN) {
            val p = normalPath("repl-down", i)
            val s = size(i)
            val m = mtime(i)
            locals += LocalEntry(p, s, m)
            remotes += RemoteEntry(p, s, m, "\"rd-new-$i\"")
            records[p] = baseRecord(p, s, m, s, m, "\"rd-old-$i\"")
            expectedReplaceDownloads += p
        }
        // Deletion propagation: local present unchanged, remote gone.
        for (i in 0 until deleteLocalN) {
            val p = normalPath("del-local", i)
            val s = size(i)
            val m = mtime(i)
            locals += LocalEntry(p, s, m)
            records[p] = baseRecord(p, s, m, s, m, "\"dl-$i\"")
            expectedDeleteLocals += p
        }
        // Deletion propagation: remote present unchanged, local gone.
        for (i in 0 until deleteRemoteN) {
            val p = normalPath("del-remote", i)
            val s = size(i)
            val m = mtime(i)
            val e = "\"dr-$i\""
            remotes += RemoteEntry(p, s, m, e)
            records[p] = baseRecord(p, s, m, s, m, e)
            expectedDeleteRemotes += p
        }
        // Filtered by exclude glob (*.tmp).
        for (i in 0 until filteredTmpN) {
            val p = "${prefixes[i % prefixes.size]}/tmp/file-$i.tmp"
            locals += LocalEntry(p, size(i), mtime(i))
            filteredPaths += p
        }
        // Filtered by exclude glob (secret/**).
        for (i in 0 until filteredSecretN) {
            val p = "secret/file-$i.txt"
            locals += LocalEntry(p, size(i), mtime(i))
            filteredPaths += p
        }
        // Filtered by exclude regex (.*\.bak$) + exclude extension.
        for (i in 0 until filteredRegexN) {
            val p = "docs/2026/bak/file-$i.bak"
            remotes += RemoteEntry(p, size(i), mtime(i), "\"fb-$i\"")
            filteredPaths += p
        }
        // Filtered by metadata size bounds (one side present each).
        for (i in 0 until filteredMetaN) {
            val p = if (i % 2 == 0) {
                "docs/2026/meta/big-$i.txt"
            } else {
                "photos/2026/meta/small-$i.txt"
            }
            if (i % 2 == 0) {
                locals += LocalEntry(p, 2_000_000_000L, mtime(i))
            } else {
                remotes += RemoteEntry(p, 0L, mtime(i), "\"fm-$i\"")
            }
            filteredPaths += p
        }

        val filter = FileFilter(
            includeExtensions = listOf("txt", "tmp", "bak"),
            excludeExtensions = listOf("exe"),
            includePatterns = listOf("**"),
            excludePatterns = listOf("**/*.tmp", "secret/**"),
            includeRegex = """^(docs|photos|data|secret)/.*$""",
            excludeRegex = """.*\.bak$""",
            minFileSizeBytes = 1L,
            maxFileSizeBytes = 1_000_000_000L,
            modifiedAfterEpochMs = baseTimes - 1L,
            modifiedBeforeEpochMs = baseTimes + 10_000_000L,
        )
        assertEquals(emptyList<String>(), filter.validate())

        // Deterministic fixture sanity: each group produced the expected count.
        fun planOnce() = Planner.plan(
            SyncMode.TWO_WAY,
            locals = locals,
            remotes = remotes,
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = records,
            propagateEdits = true,
            propagateDeletions = true,
            fileFilter = filter,
        )

        val timed = measure("planner_large_tree_10k", total, 10_000L) { planOnce() }
        val plan = timed.value
        assertEquals(expectedUploads.sorted(), plan.uploads)
        assertEquals(expectedDownloads.sorted(), plan.downloads)
        assertEquals(expectedConflicts.sorted(), plan.conflicts)
        assertEquals(expectedReplaceUploads.sorted(), plan.replaceUploads)
        assertEquals(expectedReplaceDownloads.sorted(), plan.replaceDownloads)
        assertEquals(expectedDeleteLocals.sorted(), plan.deleteLocals)
        assertEquals(expectedDeleteRemotes.sorted(), plan.deleteRemotes)

        val all = plan.uploads + plan.downloads + plan.conflicts +
            plan.replaceUploads + plan.replaceDownloads +
            plan.deleteLocals + plan.deleteRemotes
        assertEquals(all.size, all.toSet().size)
        val filteredSet = filteredPaths.toSet()
        assertTrue(all.none { it in filteredSet })
        assertEquals(total, all.size + unchangedN + filteredPaths.size)
        // Deterministic: same fixture produces the exact same plan.
        assertEquals(plan, planOnce())
        println(
            "PERF_NOTE|planner_large_tree_10k|" +
                "actions=${all.size}|unchanged=$unchangedN|filtered=${filteredPaths.size}",
        )
    }

    @Test
    fun plannerHundredThousandTreeWithinBudget() {
        val count = if (quickMode) 10_000 else 100_000
        val locals = ArrayList<LocalEntry>(count)
        val remotes = ArrayList<RemoteEntry>(count)
        val expectedUploads = ArrayList<String>()
        val expectedDownloads = ArrayList<String>()
        val expectedConflicts = ArrayList<String>()
        val baseTimes = 1_700_000_000_000L
        for (i in 0 until count) {
            val p = "tree/bucket-${i % 100}/file-$i.dat"
            val s = 1_000L + (i.toLong() % 500_000L)
            val m = baseTimes + i.toLong()
            when (i % 10) {
                in 0..4 -> {
                    locals += LocalEntry(p, s, m)
                    expectedUploads += p
                }
                5, 6, 7 -> {
                    remotes += RemoteEntry(p, s, m, "\"e-$i\"")
                    expectedDownloads += p
                }
                8 -> {
                    // Both sides present with equal size -> in sync, no action.
                    locals += LocalEntry(p, s, m)
                    remotes += RemoteEntry(p, s, m, "\"e-$i\"")
                }
                else -> {
                    locals += LocalEntry(p, s, m)
                    remotes += RemoteEntry(p, s + 1L, m, "\"e-$i\"")
                    expectedConflicts += p
                }
            }
        }
        val timed = measure("planner_tree_100k", count, 15_000L) {
            Planner.plan(
                SyncMode.TWO_WAY,
                locals = locals,
                remotes = remotes,
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
            )
        }
        val plan = timed.value
        assertEquals(expectedUploads.sorted(), plan.uploads)
        assertEquals(expectedDownloads.sorted(), plan.downloads)
        assertEquals(expectedConflicts.sorted(), plan.conflicts)
        assertTrue(plan.replaceUploads.isEmpty())
        assertTrue(plan.replaceDownloads.isEmpty())
        assertTrue(plan.deleteLocals.isEmpty())
        assertTrue(plan.deleteRemotes.isEmpty())
        println(
            "PERF_NOTE|planner_tree_100k|uploads=${plan.uploads.size}" +
                "|downloads=${plan.downloads.size}|conflicts=${plan.conflicts.size}",
        )
    }

    @Test
    fun plannerEncryptedConflictHeavyWithinBudget() {
        val count = if (quickMode) 2_000 else 10_000
        val unchangedN = count * 4 / 10
        val conflictN = count * 2 / 10
        val uploadN = count * 2 / 10
        val downloadN = count - unchangedN - conflictN - uploadN
        val baseTimes = 1_700_000_000_000L
        val locals = ArrayList<LocalEntry>(unchangedN + conflictN + uploadN)
        val remotes = ArrayList<RemoteEntry>(unchangedN + conflictN + downloadN)
        val expectedRemoteSizes = HashMap<String, List<Long>>(unchangedN + conflictN + uploadN)
        val filter = FileFilter(maxFileSizeBytes = 1_000_000L)
        val uploads = ArrayList<String>()
        val downloads = ArrayList<String>()
        val conflicts = ArrayList<String>()

        var index = 0
        fun nextPath(tag: String): String {
            val p = "vault/2026/$tag-${index++}.bin"
            return p
        }
        for (i in 0 until unchangedN) {
            val p = nextPath("same")
            val plain = 1_000L + i
            val wire = Planner.expectedEncryptedSizes(plain, padded = false)!!.first()
            val m = baseTimes + i
            locals += LocalEntry(p, plain, m)
            remotes += RemoteEntry(p, wire, m + 5L, "\"ue-$i\"")
            expectedRemoteSizes[p] = listOf(wire)
        }
        for (i in 0 until conflictN) {
            val p = nextPath("conflict")
            val plain = 2_000L + i
            val acceptable = Planner.expectedEncryptedSizes(plain, padded = false)!!
            val badWire = acceptable.last() + 77L
            val m = baseTimes + i
            locals += LocalEntry(p, plain, m)
            remotes += RemoteEntry(p, badWire, m + 5L, "\"ce-$i\"")
            expectedRemoteSizes[p] = acceptable
            conflicts += p
        }
        for (i in 0 until uploadN) {
            val p = nextPath("up")
            val plain = 3_000L + i
            locals += LocalEntry(p, plain, baseTimes + i)
            expectedRemoteSizes[p] = Planner.expectedEncryptedSizes(plain, padded = false)!!
            uploads += p
        }
        for (i in 0 until downloadN) {
            val p = nextPath("down")
            // Remote-only encrypted paths skip wire metadata bounds.
            remotes += RemoteEntry(p, 9_000_000L + i, baseTimes + i, "\"de-$i\"")
            downloads += p
        }
        assertEquals(emptyList<String>(), filter.validate())
        assertEquals(expectedRemoteSizes.size, locals.size)
        val timed = measure("planner_encrypted_conflict_heavy", count, 10_000L) {
            Planner.plan(
                SyncMode.TWO_WAY,
                locals = locals,
                remotes = remotes,
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                encrypted = true,
                expectedRemoteSizes = expectedRemoteSizes,
                fileFilter = filter,
            )
        }
        val plan = timed.value
        assertEquals(uploads.sorted(), plan.uploads)
        assertEquals(downloads.sorted(), plan.downloads)
        assertEquals(conflicts.sorted(), plan.conflicts)
        assertTrue(plan.replaceUploads.isEmpty())
        assertTrue(plan.replaceDownloads.isEmpty())
        assertTrue(plan.deleteLocals.isEmpty())
        assertTrue(plan.deleteRemotes.isEmpty())
        println(
            "PERF_NOTE|planner_encrypted_conflict_heavy|unchanged=$unchangedN" +
                "|conflicts=${plan.conflicts.size}|uploads=${plan.uploads.size}" +
                "|downloads=${plan.downloads.size}",
        )
    }

    @Test
    fun fileFilterLargePathsWithinBudget() {
        val count = if (quickMode) 10_000 else 50_000
        val paths = ArrayList<String>(count)
        val sizes = LongArray(count)
        val mtimes = LongArray(count)
        val baseTimes = 1_700_000_000_000L
        var expectedMatches = 0
        for (i in 0 until count) {
            val mod = i % 10
            val path = when (mod) {
                0, 1, 2, 3 -> "docs/public/2026/file-$i.txt"
                4 -> "docs/público/café-$i.txt"
                5 -> "photos/2026/IMG_$i.jpg"
                6 -> "photos/2026/other-$i.txt"
                7 -> "docs/private/secret-$i.txt"
                8 -> "docs/public/big-$i.txt"
                else -> "docs/public/temp-$i.tmp"
            }
            paths += path
            sizes[i] = if (mod == 8) 9_000_000L else 1_000L + i
            mtimes[i] = baseTimes + i
            if (mod <= 5) expectedMatches++
        }
        val filter = FileFilter(
            includeExtensions = listOf("txt", "jpg", "tmp"),
            excludeExtensions = listOf("tmp"),
            includePatterns = listOf("docs/**", "photos/**/IMG_*.jpg"),
            excludePatterns = listOf("**/*.tmp", "docs/private/**"),
            includeRegex = """.*\.(txt|jpg|png)$""",
            excludeRegex = """.*\.bak$""",
            minFileSizeBytes = 10L,
            maxFileSizeBytes = 5_000_000L,
            modifiedAfterEpochMs = baseTimes - 1L,
            modifiedBeforeEpochMs = baseTimes + 10_000_000L,
        )
        assertEquals(emptyList<String>(), filter.validate())
        val timed = measure("file_filter_50k_paths", count, 10_000L) {
            var matched = 0
            for (i in 0 until count) {
                if (filter.matches(paths[i], sizes[i], mtimes[i])) matched++
            }
            matched
        }
        assertEquals(expectedMatches, timed.value)
        println("PERF_NOTE|file_filter_50k_paths|matched=${timed.value}|total=$count")
    }

    @Test
    fun propfindLargeMultistatusWithinBudget() {
        val count = if (quickMode) 2_000 else 10_000
        val xml = buildString(count * 390) {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<d:multistatus xmlns:d=\"DAV:\" xmlns:oc=\"http://owncloud.org/ns\">")
            for (i in 0 until count) {
                append("<d:response><d:href>/remote.php/dav/files/me/photos/2026/")
                append("photo%20$i.jpg</d:href><d:propstat><d:prop>")
                append("<d:getcontentlength>").append(1_000 + i).append("</d:getcontentlength>")
                append("<d:getlastmodified>Sat, 26 Dec 2026 04:00:00 GMT</d:getlastmodified>")
                append("<d:getetag>&quot;etag-$i&quot;</d:getetag>")
                append("<d:resourcetype/></d:prop>")
                append("<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
            }
            append("</d:multistatus>")
        }
        val timed = measure("propfind_large_multistatus_10k", count, 15_000L) {
            PropfindParser.parse(xml)
        }
        val entries = timed.value
        assertEquals(count, entries.size)
        val first = entries.first()
        val last = entries.last()
        assertEquals("/remote.php/dav/files/me/photos/2026/photo 0.jpg", first.decodedPath)
        assertEquals(1_000L, first.size)
        assertEquals("\"etag-0\"", first.etag)
        assertEquals("/remote.php/dav/files/me/photos/2026/photo ${count - 1}.jpg", last.decodedPath)
        assertEquals((1_000 + count - 1).toLong(), last.size)
        assertEquals(1_798_257_600_000L, first.lastModifiedEpochMs)
        assertTrue(entries.all { !it.isCollection })
        assertTrue(PropfindParser.isMultistatus(xml))
        println(
            "PERF_NOTE|propfind_large_multistatus_10k|entries=${entries.size}" +
                "|xml_chars=${xml.length}|xml_bytes=${xml.toByteArray(Charsets.UTF_8).size}",
        )
    }

    @Test
    fun contentHashStreamingLargeWithinBudget() {
        val totalBytes = if (quickMode) 4L * 1024 * 1024 else 16L * 1024 * 1024
        val expected = expectedPatternDigest(totalBytes)
        val input = PatternInputStream(totalBytes)
        var chunks = 0
        val timed = measure("content_hash_streaming_16mb", 1, 10_000L) {
            ContentHash.sha256(input) { chunks++ }
        }
        assertEquals(expected, timed.value)
        assertEquals(totalBytes, input.bytesProduced)
        assertTrue(
            "source read requested ${input.maxRequested} bytes; expected <= 64 KiB streaming buffer",
            input.maxRequested in 1..(64 * 1024),
        )
        assertTrue(
            "callback count $chunks suggests the stream was not read incrementally",
            chunks >= (totalBytes / (64 * 1024)).toInt() && chunks <= (totalBytes / (64 * 1024)).toInt() + 2,
        )
        val mib = totalBytes / (1024.0 * 1024.0)
        val seconds = timed.elapsedMs.coerceAtLeast(1) / 1000.0
        val throughput = String.format(Locale.US, "%.1f", mib / seconds)
        println(
            "PERF_NOTE|content_hash_streaming_16mb|bytes=$totalBytes" +
                "|chunks=$chunks|max_read_buffer=${input.maxRequested}|mb_per_s=$throughput",
        )
    }

    private inner class PatternInputStream(private val totalBytes: Long) : InputStream() {
        private var position = 0L
        var maxRequested = 0
        val bytesProduced: Long get() = position

        override fun read(): Int {
            if (position >= totalBytes) return -1
            val value = patternByte(position).toInt() and 0xFF
            position++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= totalBytes) return -1
            maxRequested = maxOf(maxRequested, len)
            val n = minOf(len.toLong(), totalBytes - position).toInt()
            for (i in 0 until n) {
                b[off + i] = patternByte(position + i)
            }
            position += n
            return n
        }
    }

    private fun patternByte(index: Long): Byte {
        val x = index xor (index ushr 7) xor (index ushr 13)
        return ((x * 31L + 17L) and 0xFFL).toByte()
    }

    private fun expectedPatternDigest(totalBytes: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        val input = PatternInputStream(totalBytes)
        while (true) {
            val n = input.read(buffer, 0, buffer.size)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (byte in bytes) {
            val v = byte.toInt() and 0xFF
            append(digits[v ushr 4])
            append(digits[v and 0x0F])
        }
    }

    @Test
    fun urlPathEncodingLargeUnicodeWithinBudget() {
        val count = if (quickMode) 2_000 else 10_000
        val baseUrl = "https://dav.example.com/remote.php/dav/files/me"
        val atoms = arrayOf(
            "a", "Z", "0", " ", "café", "हिंदी", "文件", "😀",
            "%20", "100%", "+", "#", "?", "&", "=", "\n", "\u0001", "file.txt",
        )
        val paths = ArrayList<String>(count)
        for (i in 0 until count) {
            fun segment(seed: Int): String = buildString {
                append("seg")
                append(seed)
                repeat(1 + (seed % 4)) { j ->
                    append('-')
                    append(atoms[(seed + j * 3 + i) % atoms.size])
                }
            }
            paths += "/${segment(i)}//${segment(i + 1)}/./../${segment(i + 2)}/"
        }
        val timed = measure("url_path_encoding_10k", count, 10_000L) {
            var checksum = 0L
            for (raw in paths) {
                val normalized = WebDavPaths.normalizeRelativePath(raw)
                val encoded = WebDavPaths.encodePath(raw)
                val joined = WebDavPaths.joinUrl(baseUrl, raw)
                val expectedJoined = if (encoded.isEmpty()) baseUrl else "$baseUrl/$encoded"
                assertEquals(normalized, PropfindParser.percentDecode(encoded))
                assertEquals(expectedJoined, joined)
                assertEquals(normalized, WebDavPaths.normalizeRelativePath(normalized))
                assertFalse(encoded.contains(' '))
                assertFalse(encoded.contains('#'))
                assertFalse(encoded.contains('?'))
                assertFalse(encoded.contains('\n'))
                checksum += encoded.length.toLong()
            }
            checksum
        }
        assertTrue(timed.value > 0L)

        // Very long unicode segment with percent/control-like content.
        val longSegment = buildString {
            append("café 😀 文件 %20 + #?\n")
            repeat(512) { append("abcdé😀") }
        }
        val encodedLong = WebDavPaths.encodeSegment(longSegment)
        assertEquals(longSegment, PropfindParser.percentDecode(encodedLong))
        assertEquals(longSegment, PropfindParser.normalizeHref("/dav/$encodedLong").removePrefix("/dav/"))
        val longPath = "dir/$longSegment/nested/$longSegment.txt"
        val encodedPath = WebDavPaths.encodePath(longPath)
        assertEquals(longPath, PropfindParser.percentDecode(encodedPath))
        println(
            "PERF_NOTE|url_path_encoding_10k|paths=$count|long_segment_chars=${longSegment.length}" +
                "|long_path_encoded_chars=${encodedPath.length}",
        )
    }

    @Test
    fun urlNormalizationLargeUnicodeWithinBudget() {
        val count = if (quickMode) 1_000 else 5_000
        val segments = arrayOf("café", "a b", "100%", "文件", "plus+sign", "hi😀")
        val urls = List(count) { i ->
            val seg = segments[i % segments.size]
            val slash = if (i % 3 == 0) "/" else ""
            "https://dav.example.com/remote.php/dav/files/me/$seg/file-$i.txt$slash"
        }
        val timed = measure("url_normalization_5k", count, 10_000L) {
            var valid = 0
            for (url in urls) {
                val result = WebDavUrl.validateAndNormalize(url)
                assertNull(result.error)
                val normalized = result.normalized
                assertNotNull(normalized)
                assertTrue(normalized!!.startsWith("https://dav.example.com/"))
                assertFalse(normalized.contains(' '))
                val again = WebDavUrl.validateAndNormalize(normalized)
                assertEquals(normalized, again.normalized)
                valid++
            }
            valid
        }
        assertEquals(count, timed.value)
        println("PERF_NOTE|url_normalization_5k|urls=$count|valid=${timed.value}")
    }

    @Test
    fun stateCodecLargeRecordsWithinBudget() {
        val count = if (quickMode) 2_000 else 10_000
        val baseTimes = 1_700_000_000_000L
        val records = List(count) { i ->
            val path = "docs/2026/café-$i-文件-😀.txt"
            SyncedFileRecord(
                localUri = "content://tree/primary%3ADCIM/document/primary%3ADCIM%2F$i",
                ruleId = "rule-perf",
                relativePath = path,
                syncedAtEpochMs = baseTimes + i,
                direction = when (i % 3) {
                    0 -> "UPLOAD"
                    1 -> "DOWNLOAD"
                    else -> "BASELINE"
                },
                localSize = (i * 37L) + 1L,
                localModified = baseTimes + i,
                remoteSize = (i * 37L) + 1L,
                tombstone = i % 11 == 0,
                remoteModified = baseTimes + i + 5L,
                remoteEtag = "\"etag-$i\"",
                localHash = i.toLong().toString(16).padStart(64, '0'),
            )
        }
        val timed = measure("state_codec_10k_records", count, 15_000L) {
            val json = StateCodec.encodeSynced(records)
            val decoded = StateCodec.decodeSynced(json)
            assertTrue(decoded.ok)
            assertEquals(records, decoded.value)
            json.length to records.size
        }
        assertEquals(count, timed.value.second)
        println(
            "PERF_NOTE|state_codec_10k_records|records=$count" +
                "|json_chars=${timed.value.first}",
        )
    }
}
