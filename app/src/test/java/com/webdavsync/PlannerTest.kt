package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class PlannerTest {

    private fun local(vararg entries: Pair<String, Long>) = entries.map { LocalEntry(it.first, it.second) }
    private fun remote(vararg entries: Pair<String, Long>) = entries.map { RemoteEntry(it.first, it.second) }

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
    fun nestedRelativePathsAreKeptVerbatim() {
        val plan = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = local("2026/01/a.jpg" to 10),
            remotes = emptyList(),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(listOf("2026/01/a.jpg"), plan.uploads)
    }
}
