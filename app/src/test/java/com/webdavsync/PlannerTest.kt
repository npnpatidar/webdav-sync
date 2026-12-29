package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {

    private fun local(vararg entries: Pair<String, Long>) = entries.map { LocalEntry(it.first, it.second) }
    private fun remote(vararg entries: Pair<String, Long>) = entries.map { RemoteEntry(it.first, it.second) }

    private fun record(
        path: String = "a.txt",
        localSize: Long = 10,
        localModified: Long = 100,
        remoteSize: Long = 10,
        remoteModified: Long = 100,
        etag: String? = "\"e1\"",
    ) = SyncedFileRecord(
        localUri = "content://doc/$path",
        ruleId = "r1",
        relativePath = path,
        syncedAtEpochMs = 1_000L,
        direction = "UPLOAD",
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        remoteModified = remoteModified,
        remoteEtag = etag,
    )

    @Test
    fun etagMismatchMeansRemoteChangeForPropagationButStillBlocksDeleteRemotes() {
        val changedRemote = RemoteEntry("a.txt", 10, 100, etag = "\"e2\"")
        val rec = record(etag = "\"e1\"")

        val deletePlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = listOf(changedRemote),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            tombstones = mapOf("a.txt" to 10L),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(emptyList<String>(), deletePlan.deleteRemotes)
        assertEquals(listOf("a.txt"), deletePlan.downloads)

        val localEditPlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 200)),
            remotes = listOf(changedRemote),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(listOf("a.txt"), localEditPlan.conflicts)
        assertEquals(emptyList<String>(), localEditPlan.replaceUploads)

        val remoteEditPlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 100)),
            remotes = listOf(changedRemote),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(emptyList<String>(), remoteEditPlan.conflicts)
        assertEquals(listOf("a.txt"), remoteEditPlan.replaceDownloads)
    }

    @Test
    fun etagChangedPropagationDependsOnModeAndLocalChange() {
        val rec = record(etag = "\"e1\"")
        val remoteChanged = RemoteEntry("a.txt", 10, 100, etag = "\"e2\"")
        val unchangedLocal = LocalEntry("a.txt", 10, 100)
        val changedLocal = LocalEntry("a.txt", 10, 200)

        for (mode in listOf(SyncMode.TWO_WAY, SyncMode.DOWNLOAD_ONLY)) {
            val plan = Planner.plan(
                mode,
                locals = listOf(unchangedLocal),
                remotes = listOf(remoteChanged),
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = mapOf("a.txt" to rec),
                propagateEdits = true,
            )
            assertEquals("mode=$mode", emptyList<String>(), plan.conflicts)
            assertEquals("mode=$mode", listOf("a.txt"), plan.replaceDownloads)
        }

        val uploadOnly = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = listOf(unchangedLocal),
            remotes = listOf(remoteChanged),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(listOf("a.txt"), uploadOnly.conflicts)
        assertEquals(emptyList<String>(), uploadOnly.replaceDownloads)

        for (mode in SyncMode.values()) {
            val bothChanged = Planner.plan(
                mode,
                locals = listOf(changedLocal),
                remotes = listOf(remoteChanged),
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = mapOf("a.txt" to rec),
                propagateEdits = true,
            )
            assertEquals("mode=$mode", listOf("a.txt"), bothChanged.conflicts)
            assertEquals("mode=$mode", emptyList<String>(), bothChanged.replaceUploads)
            assertEquals("mode=$mode", emptyList<String>(), bothChanged.replaceDownloads)
        }
    }

    @Test
    fun etagChangedWithUnknownLocalSizeIsConservativeConflict() {
        val rec = record(etag = "\"e1\"")
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", -1, 100)),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e2\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(listOf("a.txt"), plan.conflicts)
        assertEquals(emptyList<String>(), plan.replaceDownloads)
        assertEquals(emptyList<String>(), plan.replaceUploads)
    }

    @Test
    fun etagChangedWithUnknownLocalMtimeIsConservativeConflict() {
        val rec = record(etag = "\"e1\"")
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 0)),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e2\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(listOf("a.txt"), plan.conflicts)
        assertEquals(emptyList<String>(), plan.replaceDownloads)
    }

    @Test
    fun equalEtagsPreservePropagationBehavior() {
        val rec = record(etag = "\"e1\"")

        val deletePlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(listOf("a.txt"), deletePlan.deleteRemotes)
        assertEquals(emptyList<String>(), deletePlan.downloads)

        val localEditPlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 200)),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(emptyList<String>(), localEditPlan.conflicts)
        assertEquals(listOf("a.txt"), localEditPlan.replaceUploads)

        val remoteEditPlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 100)),
            remotes = listOf(RemoteEntry("a.txt", 10, 200, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
        )
        assertEquals(emptyList<String>(), remoteEditPlan.conflicts)
        assertEquals(listOf("a.txt"), remoteEditPlan.replaceDownloads)
    }

    @Test
    fun missingOrBlankEtagsKeepSizeAndMtimeFallback() {
        val cases = listOf(
            record(etag = null) to RemoteEntry("a.txt", 10, 100, etag = "\"e2\""),
            record(etag = "\"e1\"") to RemoteEntry("a.txt", 10, 100, etag = null),
            record(etag = " ") to RemoteEntry("a.txt", 10, 100, etag = "\"e2\""),
        )
        for ((rec, remote) in cases) {
            val deletePlan = Planner.plan(
                SyncMode.TWO_WAY,
                locals = emptyList(),
                remotes = listOf(remote),
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = mapOf("a.txt" to rec),
                propagateDeletions = true,
            )
            assertEquals(listOf("a.txt"), deletePlan.deleteRemotes)

            val localEditPlan = Planner.plan(
                SyncMode.TWO_WAY,
                locals = listOf(LocalEntry("a.txt", 10, 200)),
                remotes = listOf(remote),
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = mapOf("a.txt" to rec),
                propagateEdits = true,
            )
            assertEquals(listOf("a.txt"), localEditPlan.replaceUploads)

            val remoteEditPlan = Planner.plan(
                SyncMode.TWO_WAY,
                locals = listOf(LocalEntry("a.txt", 10, 100)),
                remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = remote.etag)),
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = mapOf("a.txt" to rec.copy(remoteModified = 50)),
                propagateEdits = true,
            )
            assertEquals(listOf("a.txt"), remoteEditPlan.replaceDownloads)
        }
    }

    @Test
    fun uploadOnlyPropagateDeletionsOnlyPropagatesLocalDeletion() {
        val rec = record(localSize = 10, localModified = 100, remoteSize = 10, remoteModified = 100, etag = "\"e1\"")
        val localOnly = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = listOf(LocalEntry("a.txt", 10, 100)),
            remotes = emptyList(),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(emptyList<String>(), localOnly.deleteLocals)
        assertEquals(listOf("a.txt"), localOnly.uploads)

        val remoteOnly = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(listOf("a.txt"), remoteOnly.deleteRemotes)
        assertEquals(emptyList<String>(), remoteOnly.downloads)
    }

    @Test
    fun downloadOnlyPropagateDeletionsOnlyPropagatesRemoteDeletion() {
        val rec = record(localSize = 10, localModified = 100, remoteSize = 10, remoteModified = 100, etag = "\"e1\"")
        val remoteOnly = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(emptyList<String>(), remoteOnly.deleteRemotes)
        assertEquals(listOf("a.txt"), remoteOnly.downloads)

        val localOnly = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = listOf(LocalEntry("a.txt", 10, 100)),
            remotes = emptyList(),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(listOf("a.txt"), localOnly.deleteLocals)
        assertEquals(emptyList<String>(), localOnly.uploads)
    }

    @Test
    fun twoWayPropagateDeletionsStillWorksBothWays() {
        val rec = record(localSize = 10, localModified = 100, remoteSize = 10, remoteModified = 100, etag = "\"e1\"")
        val localOnly = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 10, 100)),
            remotes = emptyList(),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(listOf("a.txt"), localOnly.deleteLocals)
        assertEquals(emptyList<String>(), localOnly.uploads)

        val remoteOnly = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.txt", 10, 100, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("a.txt" to rec),
            propagateDeletions = true,
        )
        assertEquals(listOf("a.txt"), remoteOnly.deleteRemotes)
        assertEquals(emptyList<String>(), remoteOnly.downloads)
    }

    @Test
    fun uploadOnlyUploadsMissingAndSkipsExisting() {
        val plan = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = local("a.jpg" to 10, "b.jpg" to 20),
            remotes = remote("a.jpg" to 10),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("b.jpg"), plan.uploads)
        assertEquals(emptyList<String>(), plan.downloads)
        assertEquals(emptyList<String>(), plan.conflicts)
    }

    @Test
    fun downloadOnlyIsMirrorImage() {
        val plan = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = local("a.jpg" to 10),
            remotes = remote("a.jpg" to 10, "b.jpg" to 5),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(emptyList<String>(), plan.uploads)
        assertEquals(listOf("b.jpg"), plan.downloads)
    }

    @Test
    fun twoWayMovesBothDirections() {
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local("phone-only.jpg" to 10, "shared.txt" to 3),
            remotes = remote("server-only.pdf" to 7, "shared.txt" to 3),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("phone-only.jpg"), plan.uploads)
        assertEquals(listOf("server-only.pdf"), plan.downloads)
        assertEquals(emptyList<String>(), plan.conflicts)
    }

    @Test
    fun differingSizeOnBothSidesIsConflictAndNotMoved() {
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local("a.jpg" to 10),
            remotes = remote("a.jpg" to 999),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("a.jpg"), plan.conflicts)
        assertEquals(emptyList<String>(), plan.uploads)
        assertEquals(emptyList<String>(), plan.downloads)
    }

    @Test
    fun extensionFilterSplitsSameFolderIntoDifferentRules() {
        // Rule "photos": only jpg -> remote /photos (planner sees filtered sets).
        val photos = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = local("a.jpg" to 10, "doc.pdf" to 20),
            remotes = emptyList(),
            includeExtensions = listOf("jpg"), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("a.jpg"), photos.uploads)

        // Rule "docs": only pdf from the same local folder.
        val docs = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = local("a.jpg" to 10, "doc.pdf" to 20),
            remotes = emptyList(),
            includeExtensions = listOf("pdf"), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("doc.pdf"), docs.uploads)
    }

    @Test
    fun encryptedPresenceIsEnoughDespiteSizeDifference() {
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local("a.jpg" to 10),
            remotes = remote("a.jpg" to 10_000), // ciphertext size — not comparable
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
        )
        assertEquals(emptyList<String>(), plan.conflicts)
        assertEquals(emptyList<String>(), plan.uploads)
        assertEquals(emptyList<String>(), plan.downloads)
    }

    @Test
    fun encryptedLocalEditWithDifferentExpectedSizeIsConflict() {
        // Local plaintext grew: expected encrypted size no longer matches remote.
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local("a.jpg" to 20),
            remotes = remote("a.jpg" to 10_000),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.jpg" to listOf(20_000L)),
        )
        assertEquals(listOf("a.jpg"), plan.conflicts)
    }

    @Test
    fun tombstonedDownloadIsNotResurrectedWhileRemoteUnchanged() {
        // File was downloaded, then expired-deleted locally (tombstone).
        // Next run must NOT download it again (that reset the expiry clock).
        val plan = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = remote("a.jpg" to 10, "b.jpg" to 20),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            tombstones = mapOf("a.jpg" to 10L),
        )
        assertEquals(listOf("b.jpg"), plan.downloads)
    }

    @Test
    fun tombstoneDoesNotBlockChangedRemote() {
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = remote("a.jpg" to 999),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            tombstones = mapOf("a.jpg" to 10L),
        )
        assertEquals(listOf("a.jpg"), plan.downloads)
    }

    @Test
    fun legacyWds2SizeIsAlsoAcceptedForEncryptedFiles() {
        // Existing encrypted files uploaded by older app versions (WDS2, 4-byte
        // shorter header) must not become permanent conflicts after the WDS3 upgrade.
        val v3 = com.webdavsync.crypto.FileCrypto.encryptedSizes(1000L)
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local("a.jpg" to 1000),
            remotes = remote("a.jpg" to v3.last()),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.jpg" to v3),
        )
        assertEquals(emptyList<String>(), plan.conflicts)
        assertEquals(2, v3.size)
    }

    @Test
    fun expectedEncryptedSizesBoundariesAndPaddingVariants() {
        assertNull(Planner.expectedEncryptedSizes(-1L, padded = false))
        assertNull(Planner.expectedEncryptedSizes(-1L, padded = true))

        val sizes = listOf(0L, 1L, 4095L, 4096L, 4097L, 1_000_000_000L)
        for (size in sizes) {
            val unpadded = requireNotNull(Planner.expectedEncryptedSizes(size, padded = false))
            assertEquals(
                "size=$size unpadded accepts WDS3 and legacy WDS2 only",
                listOf(FileCrypto.encryptedSize(size), FileCrypto.encryptedSizes(size, padded = false)[1]),
                unpadded,
            )

            val padded = requireNotNull(Planner.expectedEncryptedSizes(size, padded = true))
            assertEquals("size=$size padded has three distinct sizes", 3, padded.size)
            assertEquals("size=$size WDS4+WDS3+WDS2 are distinct", 3, padded.distinct().size)
            assertEquals("size=$size starts with WDS4", FileCrypto.encryptedSizePadded(size), padded[0])
            assertEquals("size=$size keeps legacy sizes", unpadded, padded.drop(1))
        }

        // Deterministic 4 KiB buckets: 1 and 4096 share a padded size, 4097 moves to the next bucket.
        assertEquals(
            FileCrypto.encryptedSizePadded(1),
            Planner.expectedEncryptedSizes(1, padded = true)!![0],
        )
        assertEquals(
            Planner.expectedEncryptedSizes(1, padded = true)!![0],
            Planner.expectedEncryptedSizes(4096, padded = true)!![0],
        )
        assertEquals(
            FileCrypto.encryptedSizePadded(4097),
            Planner.expectedEncryptedSizes(4097, padded = true)!![0],
        )
        assertEquals(
            FileCrypto.encryptedSizePadded(4097) - FileCrypto.PADDING_BUCKET,
            Planner.expectedEncryptedSizes(4096, padded = true)!![0],
        )
    }

    @Test
    fun expectedEncryptedSizesOverMaxPlainSizeFallsBackToUnpadded() {
        val over = FileCrypto.MAX_PLAIN_SIZE + 1
        val unpadded = FileCrypto.encryptedSizes(over, padded = false)
        assertEquals(2, unpadded.size)
        assertEquals(unpadded, Planner.expectedEncryptedSizes(over, padded = false))
        assertEquals(unpadded, Planner.expectedEncryptedSizes(over, padded = true))
    }

    @Test
    fun paddedExpectedSizesAcceptWds4AndLegacyWds3Remotes() {
        val expected = mapOf("a.jpg" to Planner.expectedEncryptedSizes(1000L, padded = true)!!)
        val wds4 = expected.getValue("a.jpg").first()
        val wds3 = expected.getValue("a.jpg")[1]
        for (remoteSize in listOf(wds4, wds3)) {
            val plan = Planner.plan(
                SyncMode.TWO_WAY,
                locals = local("a.jpg" to 1000L),
                remotes = remote("a.jpg" to remoteSize),
                includeExtensions = emptyList(), excludeExtensions = emptyList(),
                encrypted = true,
                expectedRemoteSizes = expected,
            )
            assertEquals("remote=$remoteSize", emptyList<String>(), plan.conflicts)
            assertEquals(emptyList<String>(), plan.uploads)
            assertEquals(emptyList<String>(), plan.downloads)
        }
    }

    @Test
    fun nestedRelativePathsAreKeptVerbatim() {
        val plan = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = local("2026/01/a.jpg" to 10),
            remotes = emptyList(),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("2026/01/a.jpg"), plan.uploads)
    }

    @Test
    fun advancedPathFiltersAreAppliedSymmetricallyAcrossPlanCategories() {
        val filter = FileFilter(
            includePatterns = listOf("docs/**", "top.txt"),
            excludePatterns = listOf("**/*.tmp"),
            includeRegex = ".*",
            excludeRegex = "docs/secret/.*",
        )
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = local(
                "docs/a.txt" to 10,
                "docs/secret/b.txt" to 10,
                "docs/c.tmp" to 10,
                "top.txt" to 10,
                "other.txt" to 10,
            ),
            remotes = remote(
                "docs/r.txt" to 10,
                "docs/secret/r.txt" to 10,
                "other.txt" to 10,
            ),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            fileFilter = filter,
        )
        // Explicit assertions so each category is checked independently.
        assertEquals(listOf("docs/a.txt", "top.txt"), plan.uploads)
        assertEquals(listOf("docs/r.txt"), plan.downloads)
        assertEquals(emptyList<String>(), plan.conflicts)
        assertEquals(emptyList<String>(), plan.deleteLocals)
        assertEquals(emptyList<String>(), plan.deleteRemotes)
        val all = plan.uploads + plan.downloads + plan.conflicts + plan.replaceUploads +
            plan.replaceDownloads + plan.deleteLocals + plan.deleteRemotes
        for (hidden in listOf("docs/secret/b.txt", "docs/secret/r.txt", "docs/c.tmp", "other.txt")) {
            assertFalse("$hidden must be invisible", hidden in all)
        }
    }

    @Test
    fun metadataFiltersRequireEveryPresentSideToPassBeforeAnyPlanAction() {
        val filter = FileFilter(minFileSizeBytes = 5, maxFileSizeBytes = 10)
        val rec = record(
            path = "delete-local.txt",
            localSize = 20,
            localModified = 100,
            remoteSize = 20,
            remoteModified = 100,
        )
        val recRemote = record(
            path = "delete-remote.txt",
            localSize = 20,
            localModified = 100,
            remoteSize = 20,
            remoteModified = 100,
        )
        // Baselines that would trigger replaceUploads/replaceDownloads if not
        // excluded by the metadata filter (both current sides are size 20).
        val recReplaceUpload = record(
            path = "replace-upload.txt",
            localSize = 10,
            localModified = 100,
            remoteSize = 20,
            remoteModified = 100,
        )
        val recReplaceDownload = record(
            path = "replace-download.txt",
            localSize = 20,
            localModified = 100,
            remoteSize = 10,
            remoteModified = 100,
        )
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(
                LocalEntry("local-only-ok.txt", 7, 100),
                LocalEntry("local-only-big.txt", 20, 100),
                LocalEntry("both-ok.txt", 5, 100),
                LocalEntry("both-conflict.txt", 10, 100),
                LocalEntry("both-local-fail.txt", 20, 100),
                LocalEntry("both-remote-fail.txt", 7, 100),
                LocalEntry("delete-local.txt", 20, 100),
                LocalEntry("replace-upload.txt", 20, 200),
                LocalEntry("replace-download.txt", 20, 100),
            ),
            remotes = listOf(
                RemoteEntry("remote-only-ok.txt", 8, 100),
                RemoteEntry("remote-only-small.txt", 2, 100),
                RemoteEntry("both-ok.txt", 5, 100),
                RemoteEntry("both-conflict.txt", 9, 100),
                RemoteEntry("both-local-fail.txt", 7, 100),
                RemoteEntry("both-remote-fail.txt", 20, 100),
                RemoteEntry("delete-remote.txt", 20, 100),
                RemoteEntry("replace-upload.txt", 20, 100),
                RemoteEntry("replace-download.txt", 20, 200),
            ),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf(
                "delete-local.txt" to rec,
                "delete-remote.txt" to recRemote,
                "replace-upload.txt" to recReplaceUpload,
                "replace-download.txt" to recReplaceDownload,
            ),
            propagateEdits = true,
            propagateDeletions = true,
            fileFilter = filter,
        )
        // local-only-ok uploads; big is filtered out by its own side.
        assertEquals(listOf("local-only-ok.txt"), plan.uploads)
        // remote-only-ok downloads; small is filtered out by its own side.
        assertEquals(listOf("remote-only-ok.txt"), plan.downloads)
        // Both present: only both-conflict has both sides passing bounds and differing sizes.
        assertEquals(listOf("both-conflict.txt"), plan.conflicts)
        assertEquals(emptyList<String>(), plan.replaceUploads)
        assertEquals(emptyList<String>(), plan.replaceDownloads)
        // Excluded paths are invisible to deletion propagation too.
        assertEquals(emptyList<String>(), plan.deleteLocals)
        assertEquals(emptyList<String>(), plan.deleteRemotes)
    }

    @Test
    fun unknownSizeOrMtimeFailsActiveBoundsOnThatSide() {
        val sizeFilter = FileFilter(minFileSizeBytes = 0)
        val sizePlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("local-unknown.txt", -1, 100)),
            remotes = listOf(RemoteEntry("remote-unknown.txt", -1, 100)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            fileFilter = sizeFilter,
        )
        assertEquals(emptyList<String>(), sizePlan.uploads)
        assertEquals(emptyList<String>(), sizePlan.downloads)
        assertFalse(sizeFilter.matchesMetadata(-1, 100))
        assertTrue(sizeFilter.matchesMetadata(0, 100))

        val dateFilter = FileFilter(modifiedAfterEpochMs = 1_000)
        val datePlan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(
                LocalEntry("local-unknown-mtime.txt", 10, 0),
                LocalEntry("local-old.txt", 10, 999),
                LocalEntry("local-ok.txt", 10, 1_000),
            ),
            remotes = listOf(
                RemoteEntry("remote-unknown-mtime.txt", 10, 0),
                RemoteEntry("remote-ok.txt", 10, 1_500),
            ),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            fileFilter = dateFilter,
        )
        assertEquals(listOf("local-ok.txt"), datePlan.uploads)
        assertEquals(listOf("remote-ok.txt"), datePlan.downloads)
    }

    @Test
    fun metadataExcludedRecordsDoNotTriggerDeletePropagation() {
        val recLocalGone = record(
            path = "remote-side.txt",
            localSize = 10,
            localModified = 100,
            remoteSize = 10,
            remoteModified = 100,
        )
        val recRemoteGone = record(
            path = "local-side.txt",
            localSize = 10,
            localModified = 100,
            remoteSize = 10,
            remoteModified = 100,
        )
        // Both sides pass propagation comparison but exceed max size 5.
        val plan = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("local-side.txt", 10, 100)),
            remotes = listOf(RemoteEntry("remote-side.txt", 10, 100)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf(
                "local-side.txt" to recRemoteGone,
                "remote-side.txt" to recLocalGone,
            ),
            propagateDeletions = true,
            fileFilter = FileFilter(maxFileSizeBytes = 5),
        )
        assertEquals(emptyList<String>(), plan.deleteLocals)
        assertEquals(emptyList<String>(), plan.deleteRemotes)
        assertEquals(emptyList<String>(), plan.uploads)
        assertEquals(emptyList<String>(), plan.downloads)
    }

    @Test
    fun metadataExcludedReplaceBranchesAreSuppressed() {
        val filter = FileFilter(maxFileSizeBytes = 10)
        val recUpload = record(
            path = "replace-upload.txt",
            localSize = 10,
            localModified = 100,
            remoteSize = 20,
            remoteModified = 100,
            etag = "\"e1\"",
        )
        val recDownload = record(
            path = "replace-download.txt",
            localSize = 20,
            localModified = 100,
            remoteSize = 10,
            remoteModified = 100,
            etag = "\"e1\"",
        )
        fun planWith(fileFilter: FileFilter?) = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(
                LocalEntry("replace-upload.txt", 20, 200),
                LocalEntry("replace-download.txt", 20, 100),
            ),
            remotes = listOf(
                RemoteEntry("replace-upload.txt", 20, 100, etag = "\"e1\""),
                RemoteEntry("replace-download.txt", 20, 200, etag = "\"e2\""),
            ),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf(
                "replace-upload.txt" to recUpload,
                "replace-download.txt" to recDownload,
            ),
            propagateEdits = true,
            fileFilter = fileFilter,
        )

        // Control: without the metadata filter both replace branches actually fire.
        val control = planWith(null)
        assertEquals(listOf("replace-upload.txt"), control.replaceUploads)
        assertEquals(listOf("replace-download.txt"), control.replaceDownloads)
        assertEquals(emptyList<String>(), control.conflicts)

        val excluded = planWith(filter)
        assertEquals(emptyList<String>(), excluded.replaceUploads)
        assertEquals(emptyList<String>(), excluded.replaceDownloads)
        assertEquals(emptyList<String>(), excluded.conflicts)
        assertEquals(emptyList<String>(), excluded.uploads)
        assertEquals(emptyList<String>(), excluded.downloads)
    }

    @Test
    fun metadataExcludedTombstonesAndModeSpecificBranchesAreInvisible() {
        val filter = FileFilter(maxFileSizeBytes = 10)
        val baseArgs = listOf<Pair<String, Long>>(
            "expired.txt" to 20L,
            "too-big.txt" to 20L,
        )
        val locals = listOf(
            LocalEntry("local-big.txt", 20, 100),
            LocalEntry("both-big.txt", 20, 100),
        )
        val remotes = baseArgs.map { (path, size) -> RemoteEntry(path, size, 100) } +
            listOf(
                RemoteEntry("both-big.txt", 20, 100),
                RemoteEntry("remote-big.txt", 20, 100),
            )
        val tombstones = mapOf("expired.txt" to 20L)

        val twoWay = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = baseArgs.map { (path, size) -> RemoteEntry(path, size, 100) },
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            tombstones = tombstones,
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), twoWay.downloads)
        assertEquals(emptyList<String>(), twoWay.uploads)
        assertEquals(emptyList<String>(), twoWay.conflicts)

        // Control: same-size tombstone suppresses download of expired.txt.
        val tombstoneControl = Planner.plan(
            SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = baseArgs.map { (path, size) -> RemoteEntry(path, size, 100) },
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            tombstones = tombstones,
        )
        assertEquals(listOf("too-big.txt"), tombstoneControl.downloads)

        val uploadOnly = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = locals,
            remotes = remotes,
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), uploadOnly.uploads)
        assertEquals(emptyList<String>(), uploadOnly.downloads)
        assertEquals(emptyList<String>(), uploadOnly.conflicts)
        assertEquals(emptyList<String>(), uploadOnly.replaceUploads)
        assertEquals(emptyList<String>(), uploadOnly.replaceDownloads)

        val downloadOnly = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = locals,
            remotes = remotes,
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), downloadOnly.downloads)
        assertEquals(emptyList<String>(), downloadOnly.uploads)
        assertEquals(emptyList<String>(), downloadOnly.conflicts)
        assertEquals(emptyList<String>(), downloadOnly.replaceUploads)
        assertEquals(emptyList<String>(), downloadOnly.replaceDownloads)
    }

    @Test
    fun encryptedRulesEvaluateMetadataAgainstLocalPlaintextOnly() {
        val localSize = 1000L
        val remoteCipherSize = 1024L
        val filter = FileFilter(maxFileSizeBytes = 1010)
        // Local plaintext 1000 passes max 1010 while remote ciphertext 1024 is
        // ignored for metadata filtering: the path stays included (in sync).
        val included = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", localSize, 100)),
            remotes = listOf(RemoteEntry("a.txt", remoteCipherSize, 9_999)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.txt" to listOf(remoteCipherSize)),
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), included.conflicts)
        assertEquals(emptyList<String>(), included.uploads)
        assertEquals(emptyList<String>(), included.downloads)

        // A local edit still propagates despite wire ciphertext exceeding max.
        val rec = record(
            path = "a.txt",
            localSize = localSize,
            localModified = 100,
            remoteSize = remoteCipherSize,
            remoteModified = 9_999,
            etag = "\"e1\"",
        )
        val replace = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", localSize, 200)),
            remotes = listOf(RemoteEntry("a.txt", remoteCipherSize, 9_999, etag = "\"e1\"")),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.txt" to listOf(remoteCipherSize)),
            syncedRecords = mapOf("a.txt" to rec),
            propagateEdits = true,
            fileFilter = filter,
        )
        assertEquals(listOf("a.txt"), replace.replaceUploads)
        assertEquals(emptyList<String>(), replace.conflicts)

        // Local copy out of range hides the path from BOTH sides.
        val hidden = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 2_000, 100)),
            remotes = listOf(RemoteEntry("a.txt", 2_100, 100)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.txt" to listOf(2_100)),
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), hidden.conflicts)
        assertEquals(emptyList<String>(), hidden.uploads)
        assertEquals(emptyList<String>(), hidden.downloads)
        assertEquals(emptyList<String>(), hidden.replaceUploads)
        assertEquals(emptyList<String>(), hidden.replaceDownloads)

        // Remote-only encrypted path skips wire metadata bounds and downloads.
        val remoteOnly = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("r.txt", 5_000, 1)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            fileFilter = filter,
        )
        assertEquals(listOf("r.txt"), remoteOnly.downloads)

        // After download, local plaintext metadata applies on the next run.
        val localNowOutOfRange = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = listOf(LocalEntry("r.txt", 2_000, 100)),
            remotes = listOf(RemoteEntry("r.txt", 5_000, 1)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            fileFilter = filter,
        )
        assertEquals(emptyList<String>(), localNowOutOfRange.downloads)
        assertEquals(emptyList<String>(), localNowOutOfRange.uploads)

        // Date bounds on encrypted rules use local mtime, not remote wire mtime.
        val dateFilter = FileFilter(modifiedAfterEpochMs = 1_000)
        val localDatePasses = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 100, 2_000)),
            remotes = listOf(RemoteEntry("a.txt", 200, 500)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.txt" to listOf(152)),
            fileFilter = dateFilter,
        )
        assertEquals("remote mtime is ignored when local governs", listOf("a.txt"), localDatePasses.conflicts)

        val localDateFails = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.txt", 100, 500)),
            remotes = listOf(RemoteEntry("a.txt", 200, 2_000)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.txt" to listOf(152)),
            fileFilter = dateFilter,
        )
        assertEquals(emptyList<String>(), localDateFails.conflicts)
        assertEquals(emptyList<String>(), localDateFails.uploads)
        assertEquals(emptyList<String>(), localDateFails.downloads)
    }
}
