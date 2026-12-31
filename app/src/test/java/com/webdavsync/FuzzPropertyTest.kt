package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.StateCodec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.ConfigArchive
import com.webdavsync.sync.ConfigArchiveError
import com.webdavsync.sync.ConfigArchiveException
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.Planner
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.WebDavUrl
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import java.util.Base64

/**
 * QA-04 deterministic seeded property / fuzz tests.
 *
 * Every generator uses a fixed seed and a small in-test xorshift PRNG (no
 * unseeded `java.util.Random`, no time/network/filesystem input), so failures
 * are reproducible. Iterations are kept moderate (150-350 per test) and
 * timings are deliberately not asserted tightly: fuzz tests check termination
 * via generous JUnit timeouts and invariants (no throw/hang, fail-closed,
 * round-trip, disjoint planner action sets, bounded output), not speed.
 *
 * Known limitation: ConfigArchive PBKDF2 derivation is intentionally NOT
 * fuzzed in a loop (each derivation is ~210k-310k iterations); the archive
 * fuzz test only exercises malformed/truncated/tampered headers and Base64
 * that are rejected before key derivation.
 */
class FuzzPropertyTest {

    /** Deterministic xorshift64* PRNG seeded explicitly in every test. */
    private class DeterministicRng(seed: Long) {
        private var state: Long = seed

        fun nextLong(): Long {
            var x = state
            x = x xor (x ushr 12)
            x = x xor (x shl 25)
            x = x xor (x ushr 27)
            state = x
            return x * 0x2545F4914F6CDD1DL
        }

        fun nextInt(bound: Int): Int {
            require(bound > 0) { "bound must be positive" }
            return ((nextLong() ushr 1) % bound.toLong()).toInt()
        }

        fun nextInt(fromInclusive: Int, untilExclusive: Int): Int {
            require(untilExclusive > fromInclusive)
            return fromInclusive + nextInt(untilExclusive - fromInclusive)
        }

        fun nextBoolean(): Boolean = (nextLong() and 1L) == 0L

        fun <T> pick(items: List<T>): T = items[nextInt(items.size)]

        fun <T> pick(items: Array<T>): T = items[nextInt(items.size)]
    }

    private val fuzzAtoms = listOf(
        "a", "Z", "0", "9", " ", "\t", "\n", "\r", "\u0001", "\u0000",
        "/", "\\", ".", "..", "%", "%20", "%2F", "+", "#", "?", "&", "=",
        "*", "[", "]", "(", ")", "{", "}", "$", "^", "|", "-", "_", "~",
        "'", "\"", "é", "हिंदी", "文件", "😀", "\uD83D\uDE00",
    )

    private fun randomString(
        rng: DeterministicRng,
        maxPieces: Int,
        atoms: List<String> = fuzzAtoms,
    ): String = buildString {
        repeat(rng.nextInt(maxPieces + 1)) { append(rng.pick(atoms)) }
    }

    private fun randomChars(rng: DeterministicRng, maxLen: Int, alphabet: String): String =
        buildString {
            repeat(rng.nextInt(maxLen + 1)) { append(alphabet[rng.nextInt(alphabet.length)]) }
        }

    @Test(timeout = 60_000)
    fun fuzzFileFilterNeverThrowsAndInvalidFiltersFailClosed() {
        val rng = DeterministicRng(0xF117E4L)
        val patternSeeds = listOf(
            "**", "**/*.txt", "docs/**", "*.tmp", "a?c", "/", "   ", "[",
            "a**b", "****", "line\nbreak/**", "file?.txt", "**/x/**",
        )
        val regexSeeds = listOf(
            "[", "(", ")", ".*", "a+", "(a+)+$", "a*b", "\\", "[a-z]+",
            "   ", "*", "(?s).*", "a{2,3}", "(?:x|y)+", "^docs/.*$",
        )
        val pathSeeds = List(60) { randomString(rng, 10) } + listOf(
            "a.txt", "docs/a.TXT", "line\nbreak/file.txt",
            "dir/😀-हिंदी-文件.txt", "/docs/a.txt", " docs/x",
            "a".repeat(300) + ".txt",
        )
        val iterations = 300

        for (i in 0 until iterations) {
            fun patterns(): List<String> = List(rng.nextInt(5)) {
                when (rng.nextInt(10)) {
                    0 -> rng.pick(patternSeeds)
                    1 -> randomString(rng, 12)
                    2 -> "a".repeat(rng.nextInt(300))
                    3 -> "x".repeat(FileFilter.MAX_PATTERN_LENGTH + rng.nextInt(20))
                    4 -> rng.pick(patternSeeds) + rng.pick(patternSeeds)
                    else -> randomString(rng, 6)
                }
            }

            fun regex(): String? = when (rng.nextInt(8)) {
                0 -> null
                1, 2 -> rng.pick(regexSeeds)
                3 -> randomString(rng, 15).ifBlank { "[" }
                4 -> randomString(rng, 8) + rng.pick(regexSeeds)
                else -> rng.pick(regexSeeds)
            }

            val filter = FileFilter(
                includeExtensions = if (rng.nextBoolean()) {
                    emptyList()
                } else {
                    List(rng.nextInt(4)) { rng.pick(listOf("txt", "jpg", "TMP", "", "  ", "a.b")) }
                },
                excludeExtensions = List(rng.nextInt(4)) {
                    rng.pick(listOf("txt", "tmp", "jpg", "", "  ", "a/b"))
                },
                includePatterns = patterns(),
                excludePatterns = patterns(),
                includeRegex = regex(),
                excludeRegex = regex(),
                minFileSizeBytes = if (rng.nextInt(4) == 0) null else rng.pick(listOf(-5L, 0L, 1L, 10L, 100L)),
                maxFileSizeBytes = if (rng.nextInt(4) == 0) null else rng.pick(listOf(-1L, 0L, 5L, 50L, 1000L)),
                modifiedAfterEpochMs = if (rng.nextInt(4) == 0) null else rng.pick(listOf(-1L, 0L, 50L, 1000L)),
                modifiedBeforeEpochMs = if (rng.nextInt(4) == 0) null else rng.pick(listOf(-1L, 0L, 500L, 2000L)),
            )
            // validate/matches must not throw regardless of invalid input.
            filter.validate()
            val path = rng.pick(pathSeeds)
            val pathResult = filter.matchesPath(path)
            assertEquals("iter=$i deterministic path match", pathResult, filter.matchesPath(path))
            val size = rng.pick(listOf(-1L, 0L, 1L, 50L, 1000L))
            val mtime = rng.pick(listOf(-1L, 0L, 1L, 1000L, 2000L))
            val metaResult = filter.matchesMetadata(size, mtime)
            assertEquals("iter=$i deterministic metadata", metaResult, filter.matchesMetadata(size, mtime))
            assertEquals(
                "iter=$i matches = path AND metadata",
                pathResult && metaResult,
                filter.matches(path, size, mtime),
            )
        }

        // Invalid path filters must fail validation and fail closed on matching.
        val invalidPathFilters = listOf(
            FileFilter(includeRegex = "["),
            FileFilter(includeRegex = "   "),
            FileFilter(includeRegex = "a".repeat(FileFilter.MAX_REGEX_LENGTH + 1)),
            FileFilter(excludeRegex = "(unclosed"),
            FileFilter(excludeRegex = " "),
            FileFilter(excludeRegex = "b".repeat(FileFilter.MAX_REGEX_LENGTH + 1)),
            FileFilter(includePatterns = listOf("   ")),
            FileFilter(includePatterns = listOf("/")),
            FileFilter(includePatterns = listOf("p".repeat(FileFilter.MAX_PATTERN_LENGTH + 1))),
            FileFilter(includePatterns = (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "f$it" }),
            FileFilter(excludePatterns = listOf("  ")),
            FileFilter(excludePatterns = listOf("p".repeat(FileFilter.MAX_PATTERN_LENGTH + 1))),
            FileFilter(excludePatterns = (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "e$it" }),
        )
        for (invalid in invalidPathFilters) {
            assertTrue(invalid.validate().isNotEmpty())
            for (path in listOf("a.txt", "docs/a.txt", "line\nbreak/😀.txt", "a".repeat(400))) {
                assertFalse("invalid filter must fail closed for $path", invalid.matchesPath(path))
            }
        }

        // Invalid metadata bounds fail closed even if the path matches.
        val invalidMetaFilters = listOf(
            FileFilter(minFileSizeBytes = -1),
            FileFilter(maxFileSizeBytes = -1),
            FileFilter(minFileSizeBytes = 20, maxFileSizeBytes = 10),
            FileFilter(modifiedAfterEpochMs = -1),
            FileFilter(modifiedBeforeEpochMs = -1),
            FileFilter(modifiedAfterEpochMs = 2_000, modifiedBeforeEpochMs = 1_000),
        )
        for (filter in invalidMetaFilters) {
            assertTrue(filter.validate().isNotEmpty())
            assertFalse(filter.matchesMetadata(15, 1_500))
            assertFalse(filter.matchesMetadata(-1, 0))
            assertFalse(filter.matches("docs/a.txt", 15, 1_500))
        }

        // Include/exclude OR/AND and exclude-wins properties on random filters.
        val semanticPaths = List(80) { randomString(rng, 8) } + listOf(
            "docs/a.txt", "docs/A.TXT", "docs/a.jpg", "other/a.txt",
            "dir/😀.txt", "line\nbreak.txt",
        )
        for (i in 0 until 150) {
            val includePatterns = if (rng.nextBoolean()) {
                emptyList()
            } else {
                List(rng.nextInt(1, 4)) {
                    rng.pick(listOf("docs/**", "**/*.txt", "*.txt", "**", "a?c", "**/*.jpg"))
                }.distinct()
            }
            val excludePatterns = List(rng.nextInt(3)) {
                rng.pick(listOf("**/*.tmp", "docs/private/**", "*.txt", "secret/**"))
            }.distinct()
            val includeExtensions = if (rng.nextBoolean()) {
                emptyList()
            } else {
                List(rng.nextInt(1, 4)) { rng.pick(listOf("txt", "jpg", "png")) }.distinct()
            }
            val excludeExtensions = List(rng.nextInt(3)) {
                rng.pick(listOf("txt", "tmp", "jpg"))
            }.distinct()
            val base = FileFilter(
                includeExtensions = includeExtensions,
                excludeExtensions = excludeExtensions,
                includePatterns = includePatterns,
                excludePatterns = excludePatterns,
            )
            val excludeEverything = base.copy(
                excludePatterns = (base.excludePatterns + "**").distinct(),
                excludeExtensions = (base.excludeExtensions + "txt").distinct(),
            )
            for (p in List(3) { rng.pick(semanticPaths) }) {
                val matched = base.matchesPath(p)
                assertEquals(matched, base.matchesPath(p))
                assertFalse("exclude must win over include for $p", excludeEverything.matchesPath(p))
            }
        }

        val extAndGlob = FileFilter(
            includeExtensions = listOf("txt"),
            includePatterns = listOf("docs/**"),
        )
        assertTrue(extAndGlob.matchesPath("docs/a.txt"))
        assertFalse("extension and glob are ANDed (extension)", extAndGlob.matchesPath("docs/a.pdf"))
        assertFalse("extension and glob are ANDed (glob)", extAndGlob.matchesPath("other/a.txt"))
        assertFalse(extAndGlob.copy(excludePatterns = listOf("**")).matchesPath("docs/a.txt"))
        assertFalse(extAndGlob.copy(excludeExtensions = listOf("TXT")).matchesPath("docs/a.txt"))
        assertTrue("matching is case-sensitive", FileFilter(includePatterns = listOf("*.txt")).matchesPath("a.txt"))
        assertFalse("matching is case-sensitive (caps)", FileFilter(includePatterns = listOf("*.txt")).matchesPath("a.TXT"))

        // Pathological regexes must hit the deterministic step budget and fail closed.
        val payload = "a".repeat(80) + "!"
        assertFalse(FileFilter(includeRegex = "(a+)+$").matchesPath(payload))
        val catastrophic = "a*a*a*a*a*a*a*a*a*a*b"
        assertFalse("budget-exhausted include fails closed", FileFilter(includeRegex = catastrophic).matchesPath(payload))
        assertFalse("budget-exhausted exclude fails closed", FileFilter(excludeRegex = catastrophic).matchesPath(payload))
        println("FUZZ|file_filter|iterations=$iterations|result=OK")
    }

    @Test(timeout = 60_000)
    fun fuzzPlannerInvariants() {
        val rng = DeterministicRng(0x9A11E2L)
        val seedPaths = listOf(
            "a.txt", "dir/b.jpg", "dir/sub/c.txt", "docs/2026/report.txt",
            "café/文件 😀.txt", "a b/c d.txt", "line\nbreak/file.txt",
            "secret/private.txt", "dir/temp.tmp", "dir/cache/x.bak",
            "docs/large.bin", "photos/IMG_1.jpg", "UPPER.TXT", "docs/x.skip",
        )
        val allowedSizes = listOf(-1L, 0L, 1L, 5L, 10L, 20L, 100L, 200L)
        val allowedTimes = listOf(0L, 25L, 50L, 100L, 150L, 500L, 1_000L)
        val iterations = 300

        for (iter in 0 until iterations) {
            val poolSize = rng.nextInt(1, minOf(seedPaths.size, 10) + 1)
            val paths = ArrayList<String>(poolSize)
            while (paths.size < poolSize) {
                val candidate = rng.pick(seedPaths)
                if (candidate !in paths) paths += candidate
            }
            val mode = rng.pick(listOf(SyncMode.TWO_WAY, SyncMode.UPLOAD_ONLY, SyncMode.DOWNLOAD_ONLY))
            val includeExt = if (rng.nextInt(4) == 0) {
                emptyList()
            } else {
                List(rng.nextInt(1, 3)) { rng.pick(listOf("txt", "jpg", "bin", "tmp", "bak")) }.distinct()
            }
            val excludeExt = List(rng.nextInt(3)) {
                rng.pick(listOf("txt", "tmp", "bak", "jpg"))
            }.distinct()
            val filterIncExt = if (rng.nextBoolean()) includeExt else emptyList()
            val filterExcExt = if (rng.nextBoolean()) excludeExt else emptyList()
            val filter = if (rng.nextInt(3) == 0) {
                FileFilter()
            } else {
                FileFilter(
                    includeExtensions = filterIncExt,
                    excludeExtensions = filterExcExt,
                    includePatterns = if (rng.nextInt(3) == 0) {
                        emptyList()
                    } else {
                        List(rng.nextInt(1, 3)) {
                            rng.pick(listOf("docs/**", "**/*.txt", "**", "*.jpg", "photos/**"))
                        }.distinct()
                    },
                    excludePatterns = List(rng.nextInt(3)) {
                        rng.pick(listOf("**/*.tmp", "secret/**", "**/*.bak", "**/*.skip"))
                    }.distinct(),
                    includeRegex = if (rng.nextInt(3) == 0) null else rng.pick(listOf(".*\\.txt", "docs/.*", ".*", ".*\\.jpg")),
                    excludeRegex = if (rng.nextInt(3) == 0) null else rng.pick(listOf(".*\\.tmp", "secret/.*", ".*\\.bak")),
                    minFileSizeBytes = rng.pick(listOf(null, null, 0L, 1L, 5L, 20L)),
                    maxFileSizeBytes = rng.pick(listOf(null, null, 10L, 50L, 100L, 500L)),
                    modifiedAfterEpochMs = rng.pick(listOf(null, null, 50L, 100L, 150L)),
                    modifiedBeforeEpochMs = rng.pick(listOf(null, null, 200L, 500L, 1_000L)),
                )
            }
            val encrypted = rng.nextInt(4) == 0
            val localMap = LinkedHashMap<String, LocalEntry>()
            val remoteMap = LinkedHashMap<String, RemoteEntry>()
            val expectedRemoteSizes = LinkedHashMap<String, List<Long>>()
            for (p in paths) {
                val presence = rng.nextInt(4)
                val hasLocal = presence != 1
                val hasRemote = presence != 0
                if (hasLocal) {
                    val size = rng.pick(allowedSizes)
                    localMap[p] = LocalEntry(p, size, rng.pick(allowedTimes))
                    if (encrypted && size >= 0 && rng.nextInt(3) != 0) {
                        Planner.expectedEncryptedSizes(size, padded = rng.nextBoolean())?.let {
                            expectedRemoteSizes[p] = it
                        }
                    }
                }
                if (hasRemote) {
                    val expected = expectedRemoteSizes[p]
                    val remoteSize = if (encrypted && expected != null && rng.nextInt(2) == 0) {
                        rng.pick(expected)
                    } else {
                        rng.pick(allowedSizes)
                    }
                    val etag = rng.pick(listOf(null, "", " ", "\"e1\"", "\"e2\""))
                    remoteMap[p] = RemoteEntry(p, remoteSize, rng.pick(allowedTimes), etag)
                }
            }
            val tombstones = HashMap<String, Long>()
            repeat(rng.nextInt(3)) { tombstones[rng.pick(paths)] = rng.pick(allowedSizes) }
            val records = HashMap<String, SyncedFileRecord>()
            for (p in paths) {
                if (rng.nextInt(2) != 0) continue
                val local = localMap[p]
                val remote = remoteMap[p]
                var localSize = local?.size ?: rng.pick(listOf(0L, 1L, 5L, 10L, 20L, 100L))
                var localMod = local?.lastModifiedMs ?: rng.pick(listOf(50L, 100L, 150L, 500L))
                var remoteSize = remote?.size ?: rng.pick(listOf(0L, 1L, 5L, 10L, 20L, 100L))
                var remoteMod = remote?.lastModifiedMs ?: rng.pick(listOf(50L, 100L, 150L, 500L))
                var etag = remote?.etag
                if (rng.nextBoolean()) localSize = rng.pick(allowedSizes)
                if (rng.nextBoolean()) localMod = rng.pick(allowedTimes)
                if (rng.nextBoolean()) remoteSize = rng.pick(allowedSizes)
                if (rng.nextBoolean()) remoteMod = rng.pick(allowedTimes)
                if (rng.nextBoolean()) etag = rng.pick(listOf(null, "", " ", "\"e1\"", "\"e2\""))
                records[p] = SyncedFileRecord(
                    localUri = "content://doc/$p",
                    ruleId = "r1",
                    relativePath = p,
                    syncedAtEpochMs = 1_000L,
                    direction = "UPLOAD",
                    localSize = localSize,
                    localModified = localMod,
                    remoteSize = remoteSize,
                    remoteModified = remoteMod,
                    tombstone = rng.nextInt(8) == 0,
                    remoteEtag = etag,
                    localHash = if (rng.nextBoolean()) null else rng.pick(listOf("h1", "h2")),
                )
            }
            val propagateEdits = rng.nextBoolean()
            val propagateDeletions = rng.nextBoolean()
            val verifyContents = rng.nextBoolean()

            fun computePlan() = Planner.plan(
                mode,
                locals = localMap.values.toList(),
                remotes = remoteMap.values.toList(),
                includeExtensions = includeExt,
                excludeExtensions = excludeExt,
                encrypted = encrypted,
                tombstones = tombstones,
                expectedRemoteSizes = expectedRemoteSizes,
                syncedRecords = records,
                propagateEdits = propagateEdits,
                propagateDeletions = propagateDeletions,
                verifyContents = verifyContents,
                fileFilter = filter,
            )

            val plan = computePlan()
            assertEquals("iter=$iter planner must be deterministic", plan, computePlan())

            fun referenceVisible(path: String): Boolean {
                if (!ExtensionFilter.matches(path, includeExt, excludeExt)) return false
                if (!filter.matchesPath(path)) return false
                if (filter.hasMetadataFilter) {
                    val local = localMap[path]
                    val remote = remoteMap[path]
                    if (!filter.matchesMetadataForSides(
                            encrypted = encrypted,
                            hasLocal = local != null,
                            localSizeBytes = local?.size ?: -1L,
                            localModifiedMs = local?.lastModifiedMs ?: 0L,
                            hasRemote = remote != null,
                            remoteSizeBytes = remote?.size ?: -1L,
                            remoteModifiedMs = remote?.lastModifiedMs ?: 0L,
                        )
                    ) {
                        return false
                    }
                }
                return true
            }

            val labeledLists = listOf(
                "uploads" to plan.uploads,
                "downloads" to plan.downloads,
                "conflicts" to plan.conflicts,
                "replaceUploads" to plan.replaceUploads,
                "replaceDownloads" to plan.replaceDownloads,
                "deleteLocals" to plan.deleteLocals,
                "deleteRemotes" to plan.deleteRemotes,
            )
            for ((label, list) in labeledLists) {
                assertEquals("iter=$iter $label sorted", list.sorted(), list)
                assertEquals("iter=$iter $label distinct", list.distinct(), list)
            }
            val allActions = labeledLists.flatMap { it.second }
            assertEquals("iter=$iter action sets must be disjoint", allActions.size, allActions.toSet().size)

            for (p in plan.uploads) {
                assertTrue("iter=$iter upload local $p", p in localMap)
                assertFalse("iter=$iter upload remote $p", p in remoteMap)
                assertTrue("iter=$iter upload visible $p", referenceVisible(p))
            }
            for (p in plan.downloads) {
                assertTrue("iter=$iter download remote $p", p in remoteMap)
                assertFalse("iter=$iter download local $p", p in localMap)
                assertTrue("iter=$iter download visible $p", referenceVisible(p))
            }
            for (p in plan.conflicts + plan.replaceUploads + plan.replaceDownloads) {
                assertTrue("iter=$iter conflict/replace local $p", p in localMap)
                assertTrue("iter=$iter conflict/replace remote $p", p in remoteMap)
                assertTrue("iter=$iter conflict/replace visible $p", referenceVisible(p))
            }
            for (p in plan.deleteLocals) {
                assertTrue("iter=$iter deleteLocal local $p", p in localMap)
                assertFalse("iter=$iter deleteLocal remote $p", p in remoteMap)
                assertTrue("iter=$iter deleteLocal visible $p", referenceVisible(p))
            }
            for (p in plan.deleteRemotes) {
                assertTrue("iter=$iter deleteRemote remote $p", p in remoteMap)
                assertFalse("iter=$iter deleteRemote local $p", p in localMap)
                assertTrue("iter=$iter deleteRemote visible $p", referenceVisible(p))
            }

            if (!propagateDeletions) {
                assertTrue("iter=$iter no deleteLocals without propagation", plan.deleteLocals.isEmpty())
                assertTrue("iter=$iter no deleteRemotes without propagation", plan.deleteRemotes.isEmpty())
            }
            if (!propagateEdits) {
                assertTrue("iter=$iter no replaceUploads without edit propagation", plan.replaceUploads.isEmpty())
                assertTrue("iter=$iter no replaceDownloads without edit propagation", plan.replaceDownloads.isEmpty())
            }
            if (mode == SyncMode.UPLOAD_ONLY) {
                assertTrue("iter=$iter upload-only has no downloads", plan.downloads.isEmpty())
                assertTrue("iter=$iter upload-only has no replaceDownloads", plan.replaceDownloads.isEmpty())
                assertTrue("iter=$iter upload-only has no deleteLocals", plan.deleteLocals.isEmpty())
            }
            if (mode == SyncMode.DOWNLOAD_ONLY) {
                assertTrue("iter=$iter download-only has no uploads", plan.uploads.isEmpty())
                assertTrue("iter=$iter download-only has no replaceUploads", plan.replaceUploads.isEmpty())
                assertTrue("iter=$iter download-only has no deleteRemotes", plan.deleteRemotes.isEmpty())
            }

            // Deletes/replaces require a non-tombstone baseline record.
            for (p in plan.deleteLocals + plan.deleteRemotes + plan.replaceUploads + plan.replaceDownloads) {
                val record = records[p]
                assertNotNull("iter=$iter action $p requires a record", record)
                assertFalse("iter=$iter tombstone $p must not drive delete/replace", record!!.tombstone)
            }
            for (p in plan.deleteLocals) {
                val record = records.getValue(p)
                val local = localMap.getValue(p)
                assertTrue("iter=$iter deleteLocal baseline size", record.localSize >= 0 && record.localModified > 0)
                assertTrue(
                    "iter=$iter deleteLocal unchanged fingerprint",
                    local.lastModifiedMs > 0 && local.size == record.localSize &&
                        local.lastModifiedMs == record.localModified,
                )
            }
            for (p in plan.deleteRemotes) {
                val record = records.getValue(p)
                val remote = remoteMap.getValue(p)
                assertTrue("iter=$iter deleteRemote baseline size", remote.size == record.remoteSize)
                val recordedEtag = record.remoteEtag?.trim().orEmpty()
                val currentEtag = remote.etag?.trim().orEmpty()
                assertFalse(
                    "iter=$iter deleteRemote must not ignore changed ETag",
                    recordedEtag.isNotEmpty() && currentEtag.isNotEmpty() && recordedEtag != currentEtag,
                )
                assertTrue(
                    "iter=$iter deleteRemote must not ignore changed modified time",
                    record.remoteModified <= 0 || remote.lastModifiedMs <= 0 ||
                        record.remoteModified == remote.lastModifiedMs,
                )
            }

            // Non-record-branch conflict classification must be exact.
            for (p in paths) {
                val local = localMap[p]
                val remote = remoteMap[p]
                if (local == null || remote == null || !referenceVisible(p)) continue
                val record = records[p]
                val usesRecordBranch = propagateEdits && record != null && !record.tombstone
                if (!usesRecordBranch) {
                    val expectedConflict = when {
                        encrypted -> {
                            val expected = expectedRemoteSizes[p]
                            expected != null && remote.size >= 0 && remote.size !in expected
                        }
                        local.size < 0 || remote.size < 0 -> false
                        else -> local.size != remote.size
                    }
                    assertEquals(
                        "iter=$iter conflict classification $p",
                        expectedConflict,
                        p in plan.conflicts,
                    )
                }
            }
        }
        println("FUZZ|planner|iterations=$iterations|result=OK")
    }

    @Test(timeout = 60_000)
    fun fuzzPropfindParserMalformedDeepAndHugeXml() {
        // Depth cap (>64 nested tags) fails safely.
        val deep = buildString {
            append("<m>")
            repeat(100) { append("<x>") }
            repeat(100) { append("</x>") }
            append("</m>")
        }
        assertFalse(PropfindParser.isMultistatus(deep))
        assertTrue(PropfindParser.parse(deep).isEmpty())
        assertNull(PropfindParser.parseMultiStatusOutcome(deep))

        // Node cap (MAX_NODES = 250_000) rejects safely and linearly.
        val nodeCapXml = buildString(1_100_000) {
            append("<m>")
            repeat(250_000) { append("<x/>") }
            append("</m>")
        }
        assertFalse(PropfindParser.isMultistatus(nodeCapXml))
        assertTrue(PropfindParser.parse(nodeCapXml).isEmpty())
        assertNull(PropfindParser.parseMultiStatusOutcome(nodeCapXml))

        // Hostile unterminated tag openers stay linear/controlled.
        val hostile = "<".repeat(100_000)
        assertFalse(PropfindParser.isMultistatus(hostile))
        assertTrue(PropfindParser.parse(hostile).isEmpty())
        assertNull(PropfindParser.parseMultiStatusOutcome(hostile))

        // Namespace prefix variants still parse DAV local names.
        for (prefix in listOf("d:", "D:", "x:", "ns0:", "")) {
            val nsAttr = if (prefix.isEmpty()) "" else " xmlns:${prefix.dropLast(1)}=\"DAV:\""
            val xml = "<${prefix}multistatus$nsAttr>" +
                "<${prefix}response><${prefix}href>/dav/a%20b.txt</${prefix}href>" +
                "<${prefix}propstat><${prefix}prop>" +
                "<${prefix}getcontentlength>42</${prefix}getcontentlength>" +
                "<${prefix}resourcetype/></${prefix}prop>" +
                "<${prefix}status>HTTP/1.1 200 OK</${prefix}status>" +
                "</${prefix}propstat></${prefix}response></${prefix}multistatus>"
            val entries = PropfindParser.parse(xml)
            assertEquals("prefix=$prefix entries", 1, entries.size)
            assertEquals("prefix=$prefix path", "/dav/a b.txt", entries.single().decodedPath)
            assertEquals("prefix=$prefix size", 42L, entries.single().size)
        }

        val rng = DeterministicRng(0xD0C5EEDL)
        val pieces = listOf(
            "<", ">", "</", "/>", "<?xml version=\"1.0\"?>", "<!--", "-->",
            "<![CDATA[", "]]>", "<!DOCTYPE x [<!ENTITY a \"b\">]>",
            "<d:multistatus xmlns:d=\"DAV:\">", "</d:multistatus>",
            "<multistatus>", "</multistatus>", "<d:response>", "</d:response>",
            "<response>", "</response>", "<d:href>/dav/a%20b.txt</d:href>",
            "<d:href>/dav/caf%C3%A9-😀.txt</d:href>", "<d:href></d:href>",
            "<d:propstat>", "</d:propstat>", "<d:prop>", "</d:prop>",
            "<d:getcontentlength>42</d:getcontentlength>",
            "<d:getcontentlength>-1</d:getcontentlength>",
            "<d:resourcetype><d:collection/></d:resourcetype>",
            "<d:status>HTTP/1.1 200 OK</d:status>",
            "<d:status>HTTP/1.1 404 Not Found</d:status>",
            "<d:status>garbage</d:status>",
            "<d:getlastmodified>Wed, 01 Jan 2025 10:00:00 GMT</d:getlastmodified>",
            "<d:getetag>&quot;e1&quot;</d:getetag>", "&amp;", "&#x2713;",
            "&#999999999;", "&#0;", "\u0000", "\n", "\r", "\"", "'",
            "a", " ", "😀", "हिंदी",
        )
        val iterations = 300
        for (i in 0 until iterations) {
            val xml = when (rng.nextInt(10)) {
                0 -> "<".repeat(rng.nextInt(0, 1_500))
                1 -> buildString {
                    repeat(rng.nextInt(1, 30)) { append(rng.pick(pieces)) }
                }
                2 -> {
                    val depth = rng.nextInt(2, 100)
                    buildString {
                        append("<m>")
                        repeat(depth) { append("<x>") }
                        repeat(depth) { append("</x>") }
                        append("</m>")
                    }
                }
                3 -> {
                    val prefix = rng.pick(listOf("d", "D", "x", ""))
                    val p = if (prefix.isEmpty()) "" else "$prefix:"
                    val ns = if (prefix.isEmpty()) "" else " xmlns:$prefix=\"DAV:\""
                    buildString {
                        append("<${p}multistatus$ns>")
                        repeat(rng.nextInt(1, 6)) {
                            append("<${p}response>")
                            if (rng.nextInt(5) != 0) {
                                append("<${p}href>/dav/r%20$i-${rng.nextInt(99)}.txt</${p}href>")
                            }
                            if (rng.nextBoolean()) {
                                append("<${p}propstat><${p}prop>")
                                if (rng.nextBoolean()) {
                                    append("<${p}getcontentlength>${rng.nextInt(10_000)}</${p}getcontentlength>")
                                }
                                append("<${p}resourcetype/></${p}prop>")
                                append("<${p}status>${rng.pick(listOf("HTTP/1.1 200 OK", "HTTP/1.1 404 Not Found", "bad"))}</${p}status>")
                                append("</${p}propstat>")
                            } else {
                                append("<${p}status>${rng.pick(listOf("HTTP/1.1 200 OK", "HTTP/1.1 423 Locked", "bad"))}</${p}status>")
                            }
                            append("</${p}response>")
                        }
                        append("</${p}multistatus>")
                    }.let { if (rng.nextInt(6) == 0) it.dropLast(rng.nextInt(1, 15)) else it }
                }
                else -> buildString {
                    repeat(rng.nextInt(1, 30)) { append(randomString(rng, 3)) }
                }
            }

            val valid = PropfindParser.isMultistatus(xml)
            val entries = PropfindParser.parse(xml)
            if (entries.isNotEmpty()) {
                assertTrue("iter=$i parse nonempty implies valid multistatus", valid)
            }
            assertEquals("iter=$i parse deterministic", entries, PropfindParser.parse(xml))
            val outcome = PropfindParser.parseMultiStatusOutcome(xml)
            if (outcome != null) {
                assertTrue(outcome.responseCount >= 0)
                assertTrue(outcome.successCount >= 0)
                assertEquals(
                    "iter=$i each response is either success or failure",
                    outcome.responseCount,
                    outcome.successCount + outcome.failures.size,
                )
            }
            val root = PropfindParser.parseRootCapabilityResult(xml, null)
            assertNotNull(root)
            if (!root.multistatusValid) {
                assertFalse(root.rootEntryFound)
                assertNull(root.props)
            }
            assertEquals(root.props, PropfindParser.parseRootCapabilityProps(xml, null))
            val normalized = PropfindParser.normalizeHref(xml)
            assertNotNull(normalized)
            assertEquals(
                "iter=$i percentDecode deterministic",
                PropfindParser.percentDecode(xml),
                PropfindParser.percentDecode(xml),
            )
            assertEquals(
                "iter=$i unescapeXml deterministic",
                PropfindParser.unescapeXml(xml),
                PropfindParser.unescapeXml(xml),
            )
            assertEquals(
                "iter=$i parseHttpDate deterministic",
                PropfindParser.parseHttpDate(xml),
                PropfindParser.parseHttpDate(xml),
            )
        }
        println("FUZZ|propfind_parser|iterations=$iterations|result=OK")
    }

    @Test(timeout = 60_000)
    fun fuzzUrlAndPathEncodingRoundTripAndNoDoubleEncoding() {
        val rng = DeterministicRng(0xD4A12L)
        val pathAtoms = listOf(
            "a", "Z", "0", " ", "\t", "\n", "\u0001", "%", "%20", "%2F", "+",
            "#", "?", "&", "=", ";", "@", "$", "'", "\"", "<", ">", ":", "\\",
            "|", "*", "~", "-", "_", ".", "..", "é", "हिंदी", "文件", "😀",
        )
        val urlPathAtoms = listOf(
            "a", "Z", "0", " ", "%20", "+", "é", "हिंदी", "文件", "😀", "-",
            "_", "~", "!", "hello.txt",
        )
        val base = "https://dav.example.com/remote.php/dav/files/me"
        val iterations = 300
        for (i in 0 until iterations) {
            val segment = randomString(rng, 25, pathAtoms)
            val encoded = WebDavPaths.encodeSegment(segment)
            assertTrue("encoded segment must be ASCII", encoded.all { it.code in 1..127 })
            assertFalse(encoded.contains(' '))
            assertFalse(encoded.contains('#'))
            assertFalse(encoded.contains('?'))
            assertFalse(encoded.contains('\n'))
            assertEquals("segment round-trip", segment, PropfindParser.percentDecode(encoded))
            assertEquals(
                "no double encoding: literal percent preserved",
                segment,
                PropfindParser.percentDecode(WebDavPaths.encodeSegment(segment)),
            )
            if ('%' in segment) assertTrue(encoded.contains("%25"))
            assertEquals(
                "href normalize round-trip",
                "/dav/$segment",
                PropfindParser.normalizeHref("/dav/$encoded"),
            )

            val segCount = rng.nextInt(1, 6)
            val rawParts = List(segCount) {
                when (rng.nextInt(5)) {
                    0 -> ""
                    1 -> "."
                    2 -> ".."
                    else -> randomString(rng, 8, pathAtoms)
                }
            }
            val raw = "/" + rawParts.joinToString("/") + "/"
            val expectedParts = rawParts.filter { it.isNotEmpty() && it != "." && it != ".." }
            val expected = expectedParts.joinToString("/")
            val normalized = WebDavPaths.normalizeRelativePath(raw)
            assertEquals("normalize path", expected, normalized)
            assertEquals("normalize idempotent", normalized, WebDavPaths.normalizeRelativePath(normalized))
            assertEquals("normalizeRemotePath parity", expected, WebDavPaths.normalizeRemotePath(raw))
            val encodedPath = WebDavPaths.encodePath(raw)
            val expectedEncoded = expectedParts.joinToString("/") { WebDavPaths.encodeSegment(it) }
            assertEquals("encodePath", expectedEncoded, encodedPath)
            assertEquals("encodePath round-trip", expected, PropfindParser.percentDecode(encodedPath))
            val joined = WebDavPaths.joinUrl(base, raw)
            assertEquals(
                "joinUrl",
                if (expectedEncoded.isEmpty()) base else "$base/$expectedEncoded",
                joined,
            )
            assertFalse(encodedPath.contains(' '))
            assertFalse(encodedPath.contains('#'))
            assertFalse(encodedPath.contains('?'))

            // WebDavUrl normalization fuzz with valid-looking unicode paths.
            val pathPiece = randomString(rng, 12, urlPathAtoms)
            val scheme = if (rng.nextBoolean()) "https" else "http"
            val url = "$scheme://dav.example.com/remote.php/dav/files/me/$pathPiece/file-$i.txt" +
                (if (rng.nextBoolean()) "/" else "")
            val result = WebDavUrl.validateAndNormalize(url)
            assertNull("valid url rejected: $url error=${result.error}", result.error)
            val normalizedUrl = result.normalized
            assertNotNull(normalizedUrl)
            assertTrue(normalizedUrl!!.startsWith("$scheme://dav.example.com/"))
            assertFalse(normalizedUrl.contains(' '))
            assertEquals(normalizedUrl, WebDavUrl.validateAndNormalize(normalizedUrl).normalized)

            // Arbitrary garbage/unicode/control input never throws.
            val randomRaw = randomString(rng, 60, fuzzAtoms)
            val urlResult = WebDavUrl.validateAndNormalize(randomRaw)
            assertTrue(
                "exactly one of normalized/error is non-null for ${randomRaw.take(40)}",
                (urlResult.normalized == null) != (urlResult.error == null),
            )
            WebDavUrl.legacyUserInfo(randomRaw)
            WebDavUrl.stripCredentials(randomRaw)

            val credUrl = "https://alice:s3cret-$i@dav.example.com/dav/file.txt"
            val credResult = WebDavUrl.validateAndNormalize(credUrl)
            assertNull(credResult.normalized)
            assertNotNull(credResult.error)
            if (WebDavUrl.legacyUserInfo(credUrl) != null) {
                assertNotNull(WebDavUrl.stripCredentials(credUrl))
            }
        }

        // Very long unicode segment/path round-trips without truncation.
        val longSegment = buildString {
            repeat(1_500) { append(rng.pick(pathAtoms)) }
        }
        val encodedLong = WebDavPaths.encodeSegment(longSegment)
        assertEquals(longSegment, PropfindParser.percentDecode(encodedLong))
        val longPath = List(400) { "seg-${it}-😀-文件-%20" }.joinToString("/")
        val encodedLongPath = WebDavPaths.encodePath(longPath)
        assertEquals(longPath, PropfindParser.percentDecode(encodedLongPath))
        println("FUZZ|url_path|iterations=$iterations|result=OK")
    }

    @Test(timeout = 60_000)
    fun fuzzStateCodecCorruptJsonNeverThrowsAndFallsBackGracefully() {
        val rng = DeterministicRng(0x57A7E1L)
        val jsonTokens = listOf(
            "{", "}", "[", "]", ",", ":", "\"", "\\", "null", "true", "false",
            "0", "-1", "1e999", "\"a\"", "\"\\uD800\"", "\n", "\r", "\t",
            "<", ">", "&", "😀", "हिंदी",
        )
        val iterations = 350
        for (i in 0 until iterations) {
            val raw = when (rng.nextInt(5)) {
                0 -> randomChars(rng, 80, "{}[],:\"\\0123456789abcdefnultr-.eE \n\t")
                1 -> buildString { repeat(rng.nextInt(30)) { append(rng.pick(jsonTokens)) } }
                2 -> "{" + randomString(rng, 20, jsonTokens) + "}"
                3 -> "[" + randomString(rng, 30, jsonTokens) + "]"
                else -> randomString(rng, 25)
            }
            val synced = StateCodec.decodeSynced(raw)
            if (!synced.ok) assertEquals(emptyList<SyncedFileRecord>(), synced.value)
            val logs = StateCodec.decodeLogs(raw)
            if (!logs.ok) assertTrue(logs.value.isEmpty())
            val rules = StateCodec.decodeRules(raw)
            if (!rules.ok) assertTrue(rules.value.isEmpty())
            val profiles = StateCodec.decodeProfiles(raw)
            if (!profiles.ok) assertTrue(profiles.value.isEmpty())
            val settings = StateCodec.decodeSettings(raw)
            if (!settings.ok) {
                assertEquals(AppSettings(hideNotificationContent = true), settings.value)
            }
            // Deterministic decode.
            assertEquals(synced, StateCodec.decodeSynced(raw))
            assertEquals(settings, StateCodec.decodeSettings(raw))
        }

        // Random settings-shaped objects: valid JSON must either decode with
        // normalized fail-closed fields or fall back to hidden notifications.
        val settingKeys = listOf(
            "appLockEnabled", "appLockTimeoutSeconds", "hideNotificationContent",
            "logRedactionLevel", "automationPluginsEnabled", "massDeleteMaxPercent",
            "massDeleteMaxCount", "massDeleteMinCountForPercent", "scheduleHours",
            "minBatteryPercent",
        )
        val randomValues = listOf(
            "true", "false", "0", "60", "-1", "999999", "\"STRICT\"", "\"weird\"",
            "null", "1.5", "[]", "{}", "\"true\"",
        )
        for (i in 0 until 200) {
            val json = buildString {
                append("{")
                var first = true
                for (key in settingKeys) {
                    if (rng.nextInt(3) != 0) continue
                    if (!first) append(",")
                    first = false
                    append('"').append(key).append("\":").append(rng.pick(randomValues))
                }
                append("}")
            }
            val decoded = StateCodec.decodeSettings(json)
            if (decoded.ok) {
                assertTrue(
                    "iter=$i timeout not normalized: ${decoded.value.appLockTimeoutSeconds}",
                    decoded.value.appLockTimeoutSeconds in listOf(0, 15, 30, 60, 120, 300),
                )
                assertTrue(
                    "iter=$i redaction level not normalized: ${decoded.value.logRedactionLevel}",
                    decoded.value.logRedactionLevel in listOf("NONE", "PATHS", "STRICT"),
                )
            } else {
                assertTrue(decoded.value.hideNotificationContent)
            }
            assertEquals(decoded, StateCodec.decodeSettings(json))
        }

        // Deep nesting does not crash settings decode.
        val deep = "[".repeat(200) + "]".repeat(200)
        val deepDecoded = StateCodec.decodeSettings(deep)
        if (!deepDecoded.ok) assertTrue(deepDecoded.value.hideNotificationContent)

        // Valid synthetic round-trip still works alongside corrupt inputs.
        val sample = List(20) {
            SyncedFileRecord(
                localUri = "content://doc/$it",
                ruleId = "r1",
                relativePath = "path/café-$it.txt",
                syncedAtEpochMs = 1_000L + it,
                direction = "UPLOAD",
                localSize = it.toLong(),
                localModified = 2_000L + it,
                remoteSize = it.toLong() + 3,
                tombstone = it % 3 == 0,
                remoteModified = 3_000L + it,
                remoteEtag = "\"e$it\"",
            )
        }
        val encoded = StateCodec.encodeSynced(sample)
        val roundTrip = StateCodec.decodeSynced(encoded)
        assertTrue(roundTrip.ok)
        assertEquals(sample, roundTrip.value)
        println("FUZZ|state_codec|iterations=$iterations|result=OK")
    }

    private fun archiveEnvelopeJson(
        format: String = ConfigArchive.FORMAT,
        formatVersion: Int = ConfigArchive.FORMAT_VERSION,
        payloadSchemaVersion: Int = ConfigArchive.PAYLOAD_SCHEMA_VERSION,
        kdfAlgorithm: String = ConfigArchive.KDF_ALGORITHM,
        salt: String = Base64.getEncoder().encodeToString(ByteArray(ConfigArchive.SALT_BYTES) { it.toByte() }),
        iterations: Int = ConfigArchive.KDF_DEFAULT_ITERATIONS,
        cipherAlgorithm: String = ConfigArchive.CIPHER_ALGORITHM,
        nonce: String = Base64.getEncoder().encodeToString(ByteArray(ConfigArchive.NONCE_BYTES) { it.toByte() }),
        createdAtEpochMs: Long = 1_700_000_000_000L,
        appVersion: String = "0.8.0-fuzz",
        ciphertext: String = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() }),
        extraKey: String? = null,
    ): String = buildJsonObject {
        put("format", JsonPrimitive(format))
        put("formatVersion", JsonPrimitive(formatVersion))
        put(
            "kdf",
            buildJsonObject {
                put("algorithm", JsonPrimitive(kdfAlgorithm))
                put("salt", JsonPrimitive(salt))
                put("iterations", JsonPrimitive(iterations))
            },
        )
        put(
            "cipher",
            buildJsonObject {
                put("algorithm", JsonPrimitive(cipherAlgorithm))
                put("nonce", JsonPrimitive(nonce))
            },
        )
        put("createdAtEpochMs", JsonPrimitive(createdAtEpochMs))
        put("appVersion", JsonPrimitive(appVersion))
        put("payloadSchemaVersion", JsonPrimitive(payloadSchemaVersion))
        put("ciphertext", JsonPrimitive(ciphertext))
        if (extraKey != null) put(extraKey, JsonPrimitive("x"))
    }.toString()

    private fun assertRejectedArchive(candidate: String, passphrase: String): ConfigArchiveError {
        val thrown = runCatching { ConfigArchive.openArchive(candidate, passphrase) }.exceptionOrNull()
        assertTrue(
            "expected ConfigArchiveException for ${candidate.take(80)}, got $thrown",
            thrown is ConfigArchiveException,
        )
        return (thrown as ConfigArchiveException).error
    }

    @Test(timeout = 60_000)
    fun fuzzConfigArchiveMalformedHeadersRejectedBeforeKdf() {
        val rng = DeterministicRng(0xC0FFEEL)
        val passphrase = "fuzz-passphrase-123"
        val baseEnvelope = archiveEnvelopeJson()
        val iterations = 150
        val started = System.nanoTime()
        for (i in 0 until iterations) {
            val (candidate, allowed) = when (rng.nextInt(14)) {
                0 -> {
                    val junk = randomString(
                        rng,
                        80,
                        listOf("{", "}", "[", "]", ",", ":", "\"", "\\", "a", "1", "false", "null", "\n", "😀", "<", ">"),
                    )
                    junk to setOf(ConfigArchiveError.MALFORMED_ARCHIVE)
                }
                1 -> baseEnvelope.take(rng.nextInt(baseEnvelope.length)) to
                    setOf(ConfigArchiveError.MALFORMED_ARCHIVE)
                2 -> archiveEnvelopeJson(
                    format = "not-" + randomString(rng, 8, listOf("a", "b", "1", "-")),
                ) to setOf(ConfigArchiveError.UNSUPPORTED_FORMAT)
                3 -> archiveEnvelopeJson(
                    formatVersion = rng.pick(listOf(-1, 0, 2, 99)),
                ) to setOf(ConfigArchiveError.UNSUPPORTED_VERSION)
                4 -> archiveEnvelopeJson(
                    payloadSchemaVersion = rng.pick(listOf(-1, 0, 2, 99)),
                ) to setOf(ConfigArchiveError.UNSUPPORTED_VERSION)
                5 -> archiveEnvelopeJson(
                    kdfAlgorithm = rng.pick(listOf("PBKDF2WithHmacSHA1", "", "not-a-kdf")),
                ) to setOf(ConfigArchiveError.INVALID_KDF_PARAMETERS)
                6 -> archiveEnvelopeJson(
                    iterations = rng.pick(
                        listOf(
                            -1, 0, 1, 1_000,
                            ConfigArchive.KDF_MIN_ITERATIONS - 1,
                            ConfigArchive.KDF_MAX_ITERATIONS + 1,
                            Int.MAX_VALUE,
                        ),
                    ),
                ) to setOf(ConfigArchiveError.INVALID_KDF_PARAMETERS)
                7 -> {
                    val badSalt = when (rng.nextInt(4)) {
                        0 -> Base64.getEncoder().encodeToString(
                            ByteArray(rng.pick(listOf(0, 1, 8, 15, 17, 24))) { it.toByte() },
                        )
                        1 -> "!!!!"
                        2 -> ""
                        else -> Base64.getEncoder().encodeToString(ByteArray(ConfigArchive.SALT_BYTES)) + "AAAA"
                    }
                    archiveEnvelopeJson(salt = badSalt) to setOf(ConfigArchiveError.INVALID_KDF_PARAMETERS)
                }
                8 -> archiveEnvelopeJson(
                    cipherAlgorithm = rng.pick(listOf("AES-128-GCM", "", "not-a-cipher")),
                ) to setOf(ConfigArchiveError.INVALID_HEADER)
                9 -> {
                    val badNonce = when (rng.nextInt(4)) {
                        0 -> Base64.getEncoder().encodeToString(
                            ByteArray(rng.pick(listOf(0, 1, 4, 8, 11, 13, 16))) { it.toByte() },
                        )
                        1 -> "!!!!"
                        2 -> ""
                        else -> Base64.getEncoder().encodeToString(ByteArray(ConfigArchive.NONCE_BYTES)) + "AAAA"
                    }
                    archiveEnvelopeJson(nonce = badNonce) to setOf(ConfigArchiveError.INVALID_HEADER)
                }
                10 -> archiveEnvelopeJson(
                    createdAtEpochMs = rng.pick(listOf(-1L, -999L, Long.MIN_VALUE)),
                ) to setOf(ConfigArchiveError.INVALID_HEADER)
                11 -> archiveEnvelopeJson(
                    appVersion = rng.pick(
                        listOf("v".repeat(65), "bad\nversion", "bad\u0001version", "x".repeat(200)),
                    ),
                ) to setOf(ConfigArchiveError.INVALID_HEADER)
                12 -> archiveEnvelopeJson(
                    extraKey = "unknown-${rng.nextInt(100)}",
                ) to setOf(ConfigArchiveError.MALFORMED_ARCHIVE)
                else -> """{"format":"webdav-sync-config","format":"webdav-sync-config"}""" to
                    setOf(ConfigArchiveError.MALFORMED_ARCHIVE)
            }
            val error = assertRejectedArchive(candidate, passphrase)
            assertTrue(
                "iter=$i error=$error allowed=$allowed candidate=${candidate.take(80)}",
                error in allowed,
            )
            // Never leak the passphrase or raw candidate through the exception message.
            val thrown = runCatching { ConfigArchive.openArchive(candidate, passphrase) }
                .exceptionOrNull() as ConfigArchiveException
            assertFalse(thrown.message.orEmpty().contains(passphrase))
            assertFalse(thrown.message.orEmpty().contains(candidate.take(40).takeIf { it.isNotBlank() } ?: "\u0000"))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(
            "malformed archive headers took ${elapsedMs}ms (must be rejected before PBKDF2)",
            elapsedMs < 10_000L,
        )

        // Malformed archive byte arrays / invalid UTF-8 are rejected generically.
        for (i in 0 until 25) {
            val bytes = ByteArray(rng.nextInt(1, 40)) { rng.nextInt(256).toByte() }
            val thrown = runCatching { ConfigArchive.openArchive(bytes, passphrase) }.exceptionOrNull()
            assertTrue("byte fuzz $i expected ConfigArchiveException, got $thrown", thrown is ConfigArchiveException)
            assertTrue(
                "byte fuzz $i error=${(thrown as ConfigArchiveException).error}",
                thrown.error in setOf(
                    ConfigArchiveError.MALFORMED_ARCHIVE,
                    ConfigArchiveError.UNSUPPORTED_FORMAT,
                    ConfigArchiveError.UNSUPPORTED_VERSION,
                    ConfigArchiveError.INVALID_HEADER,
                    ConfigArchiveError.INVALID_KDF_PARAMETERS,
                ),
            )
        }
        println("FUZZ|config_archive|iterations=$iterations|elapsed_ms=$elapsedMs|result=OK")
    }

    @Test(timeout = 60_000)
    fun fuzzLogRedactionNeverLeaksRandomSecrets() {
        val rng = DeterministicRng(0x10A5ECL)
        val secretAlphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-!^+\$"
        val levels = LogRedactionLevel.entries
        val iterations = 150
        for (i in 0 until iterations) {
            val secret = buildString {
                repeat(rng.nextInt(10, 25)) {
                    append(secretAlphabet[rng.nextInt(secretAlphabet.length)])
                }
            }
            val structured = buildString {
                append("Authorization: Bearer ").append(secret).append('\n')
                append("{\"password\":\"").append(secret).append("\",\"note\":\"ok\"}\n")
                append("<password>").append(secret).append("</password>\n")
                append("https://alice:").append(secret).append("@dav.example.com/dav/file.txt?token=")
                append(secret).append("&x=1#").append(secret)
            }
            val bareText = "prefix-café-😀 $secret suffix\nsecond line ($secret)"
            val urlStructured = "https://alice:$secret@dav.example.com/dav/file.txt?token=$secret&x=1#$secret"
            val urlWithPath = "https://dav.example.com/dav/$secret/file.txt?token=$secret"
            val encodedSecret = URLEncoder.encode(secret, "UTF-8")

            for (level in levels) {
                val structuredOut = LogRedaction.redactText(structured, level)
                assertFalse(
                    "structured leak level=$level secret=$secret out=$structuredOut",
                    structuredOut.contains(secret),
                )
                assertTrue(structuredOut.length <= LogRedaction.MAX_OUTPUT_CHARS)

                val bareOut = LogRedaction.redactText(bareText, level, knownSecrets = listOf(secret))
                assertFalse(
                    "known-secret leak level=$level secret=$secret out=$bareOut",
                    bareOut.contains(secret),
                )
                assertTrue(bareOut.length <= LogRedaction.MAX_OUTPUT_CHARS)

                val urlOut = LogRedaction.redactUrl(urlStructured, level)
                assertFalse(
                    "structured url leak level=$level secret=$secret out=$urlOut",
                    urlOut.contains(secret),
                )
                val urlPathOut = LogRedaction.redactUrl(
                    urlWithPath,
                    level,
                    knownSecrets = listOf(secret),
                )
                assertFalse(
                    "url path secret leak level=$level secret=$secret out=$urlPathOut",
                    urlPathOut.contains(secret),
                )
                assertTrue(urlPathOut.length <= LogRedaction.MAX_OUTPUT_CHARS)

                val encodedOut = LogRedaction.redactText(
                    "encoded=$encodedSecret",
                    level,
                    knownSecrets = listOf(secret),
                )
                assertFalse(
                    "url-encoded secret leak level=$level secret=$secret encoded=$encodedSecret out=$encodedOut",
                    encodedOut.contains(encodedSecret),
                )
            }
        }
        println("FUZZ|log_redaction|iterations=$iterations|result=OK")
    }
}
