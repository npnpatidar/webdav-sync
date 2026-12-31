package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.MediaDedupe
import com.webdavsync.sync.MediaRow
import com.webdavsync.sync.MediaStoreLayout
import com.webdavsync.sync.MediaStorePermissions
import com.webdavsync.sync.MediaStoreRuleConfig
import com.webdavsync.sync.MediaStoreUris
import com.webdavsync.sync.RuleOverlap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for AUTO-09 MediaStore tree mapping, URIs, permissions and dedupe. */
class MediaStoreLayoutTest {

    private fun row(
        id: Long,
        name: String,
        relativePath: String? = null,
        absolutePath: String? = null,
        size: Long = 123L,
        modifiedMs: Long = 1_700_000_000_000L,
        mime: String? = "image/jpeg",
        isVideo: Boolean = false,
    ) = MediaRow(
        id = id,
        displayName = name,
        relativePath = relativePath,
        absolutePath = absolutePath,
        size = size,
        lastModifiedMs = modifiedMs,
        mimeType = mime,
        isVideo = isVideo,
    )

    @Test
    fun api29RelativePathsBuildSortedVirtualDirectoriesAndFiles() {
        val tree = MediaStoreLayout.build(
            MediaStoreSource.IMAGES_AND_VIDEOS,
            listOf(
                row(7, "b.jpg", relativePath = "DCIM/Camera/"),
                row(3, "a.jpg", relativePath = "DCIM/Camera/"),
                row(5, "root.png", relativePath = "", mime = "image/png"),
                row(9, "clip.mp4", relativePath = "DCIM/Camera/", mime = "video/mp4", isVideo = true),
                row(11, "doc.jpg", relativePath = "Pictures/Trip 2026/"),
            ),
        )
        assertEquals(listOf("DCIM", "Pictures"), tree.root.dirs.map { it.name })
        assertEquals(listOf("root.png"), tree.root.files.map { it.name })
        val camera = tree.dirAt("DCIM/Camera")
        assertNotNull(camera)
        assertEquals(listOf("a.jpg", "b.jpg", "clip.mp4"), camera!!.files.map { it.name })
        assertEquals(listOf("DCIM", "Pictures"), tree.root.dirs.map { it.name })
        assertEquals(listOf("DCIM", "Pictures"), tree.root.dirs.map { it.name })
        assertNotNull(tree.dirAt("Pictures/Trip 2026"))
        assertNull(tree.dirAt("missing"))

        val a = tree.fileAt("DCIM/Camera/a.jpg")!!
        assertEquals(3L, a.rowId)
        assertEquals("content://media/external/images/media/3", a.uri)
        assertEquals(123L, a.size)
        assertEquals(1_700_000_000_000L, a.lastModifiedMs)
        assertFalse(a.isVideo)
        val clip = tree.fileAt("DCIM/Camera/clip.mp4")!!
        assertTrue(clip.isVideo)
        assertEquals("content://media/external/videos/media/9", clip.uri)
        assertEquals(
            listOf("DCIM/Camera/a.jpg", "DCIM/Camera/b.jpg", "DCIM/Camera/clip.mp4", "Pictures/Trip 2026/doc.jpg", "root.png"),
            tree.files.map { it.path },
        )
    }

    @Test
    fun legacyDataPathsAreMappedRelativeToStorageRoot() {
        val tree = MediaStoreLayout.build(
            MediaStoreSource.IMAGES,
            listOf(
                row(1, "a.jpg", absolutePath = "/storage/emulated/0/DCIM/Camera/a.jpg"),
                row(2, "b.jpg", absolutePath = "/sdcard/Pictures/Screenshots/b.jpg"),
                row(3, "c.jpg", absolutePath = "/storage/ABCD-1234/DCIM/Camera/Deep/c.jpg"),
                row(4, "d.jpg", absolutePath = "/DCIM/Camera/d.jpg"),
                row(5, "", absolutePath = "/storage/emulated/0/Pictures/fallback.jpg"),
            ),
        )
        assertNotNull(tree.dirAt("DCIM/Camera"))
        assertNotNull(tree.dirAt("Pictures/Screenshots"))
        assertNotNull(tree.dirAt("DCIM/Camera/Deep"))
        assertEquals(
            setOf(
                "DCIM/Camera/a.jpg",
                "DCIM/Camera/Deep/c.jpg",
                "DCIM/Camera/d.jpg",
                "Pictures/Screenshots/b.jpg",
                "Pictures/fallback.jpg",
            ),
            tree.files.map { it.path }.toSet(),
        )
        // Empty display name falls back to the legacy DATA basename.
        assertTrue(tree.files.any { it.path == "Pictures/fallback.jpg" && it.name == "fallback.jpg" })
        // Both relativePath and absolutePath present: relativePath wins when nonblank.
        val both = MediaStoreLayout.build(
            MediaStoreSource.IMAGES,
            listOf(row(8, "x.jpg", relativePath = "Pictures/X/", absolutePath = "/storage/emulated/0/DCIM/x.jpg")),
        )
        assertEquals(listOf("Pictures/X/x.jpg"), both.files.map { it.path })
    }

    @Test
    fun sourceAndMimeFilteringExcludeWrongMediaKinds() {
        val rows = listOf(
            row(1, "photo.jpg", relativePath = "DCIM/", mime = "image/jpeg"),
            row(2, "clip.mp4", relativePath = "DCIM/", mime = "video/mp4", isVideo = true),
            // Contradictory MIME metadata is skipped fail-closed.
            row(3, "bad-image.jpg", relativePath = "DCIM/", mime = "video/mp4"),
            row(4, "bad-video.mp4", relativePath = "DCIM/", mime = "image/jpeg", isVideo = true),
            // Unknown/octet-stream MIME is allowed (download temps/unknown providers).
            row(5, "temp.bin", relativePath = "DCIM/", mime = "application/octet-stream"),
        )
        val images = MediaStoreLayout.build(MediaStoreSource.IMAGES, rows)
        assertEquals(setOf("photo.jpg", "temp.bin"), images.files.map { it.name }.toSet())
        val videos = MediaStoreLayout.build(MediaStoreSource.VIDEOS, rows)
        assertEquals(setOf("clip.mp4"), videos.files.map { it.name }.toSet())
        val both = MediaStoreLayout.build(MediaStoreSource.IMAGES_AND_VIDEOS, rows)
        assertEquals(setOf("photo.jpg", "clip.mp4", "temp.bin"), both.files.map { it.name }.toSet())
    }

    @Test
    fun duplicateNamesUnicodeNestedUnsafeAndEmptyInputsAreDeterministic() {
        val rows = listOf(
            row(9, "dup.jpg", relativePath = "DCIM/Camera/"),
            row(2, "dup.jpg", relativePath = "DCIM/Camera/"),
            row(3, "dup (9).jpg", relativePath = "DCIM/Camera/"),
            row(4, "日本語 写真 (1).jpg", relativePath = "Pictures/旅行 2026/"),
            row(5, "dup.jpg", relativePath = "Pictures/"),
        )
        val tree = MediaStoreLayout.build(MediaStoreSource.IMAGES, rows)
        val camera = tree.dirAt("DCIM/Camera")!!
        assertEquals(3, camera.files.size)
        assertEquals(
            setOf("dup (9).jpg", "dup (9-2).jpg", "dup.jpg"),
            camera.files.map { it.name }.toSet(),
        )
        assertEquals(
            listOf("dup (9).jpg", "dup (9-2).jpg", "dup.jpg"),
            camera.files.map { it.name },
        )
        // Different folder keeps the original duplicate name.
        assertEquals("dup.jpg", tree.dirAt("Pictures")!!.files.single().name)
        assertEquals(listOf("Pictures/旅行 2026/日本語 写真 (1).jpg"), tree.files.filter { it.name.startsWith("日本語") }.map { it.path })

        // Order of input rows never changes the output tree.
        val reversed = MediaStoreLayout.build(MediaStoreSource.IMAGES, rows.reversed())
        assertEquals(tree, reversed)

        // Unsafe paths/names and blank display names are skipped; empty input is an empty root.
        val bad = MediaStoreLayout.build(
            MediaStoreSource.IMAGES,
            listOf(
                row(1, "a.jpg", relativePath = "DCIM/../escape/"),
                row(2, "b\\c.jpg", relativePath = "DCIM/"),
                row(3, "bad\u0000name.jpg", relativePath = "DCIM/"),
                row(4, "", relativePath = "DCIM/"),
            ),
        )
        assertTrue(bad.files.isEmpty())
        assertTrue(bad.root.dirs.isEmpty())
        assertTrue(MediaStoreLayout.build(MediaStoreSource.VIDEOS, emptyList()).files.isEmpty())
    }

    @Test
    fun mediaUrisAndSourceSentinelsAreStrict() {
        for (source in MediaStoreSource.entries) {
            assertEquals(source, MediaStoreSource.fromTreeUri(source.treeUri))
            assertEquals(source, MediaStoreSource.fromTreeUri(" ${source.treeUri}/ "))
            assertFalse(source.treeUri.startsWith("content://"))
        }
        assertNull(MediaStoreSource.fromTreeUri("mediastore://unknown"))
        assertNull(MediaStoreSource.fromTreeUri("content://media/external/images/media/1"))
        assertEquals("mediastore://images", MediaStoreSource.IMAGES.treeUri)
        assertEquals("mediastore://videos", MediaStoreSource.VIDEOS.treeUri)
        assertEquals("mediastore://images-videos", MediaStoreSource.IMAGES_AND_VIDEOS.treeUri)
        assertEquals("Camera roll (photos & videos)", MediaStoreSource.IMAGES_AND_VIDEOS.displayLabel)

        assertTrue(MediaStoreUris.isMediaFileUri("content://media/external/images/media/12"))
        assertTrue(MediaStoreUris.isMediaFileUri("content://media/external/videos/media/34"))
        assertEquals(false, MediaStoreUris.isVideoFileUri("content://media/external/images/media/12"))
        assertEquals(true, MediaStoreUris.isVideoFileUri("content://media/external/videos/media/34"))
        assertFalse(MediaStoreUris.isMediaFileUri("content://media/external/images/media/12/extra"))
        assertFalse(MediaStoreUris.isMediaFileUri("content://media/external/images/media/abc"))
        assertFalse(MediaStoreUris.isMediaFileUri("content://media/external/images/media"))
        assertFalse(MediaStoreUris.isMediaFileUri("mediastore://images"))
        assertEquals(12L, MediaStoreUris.idOf("content://media/external/images/media/12"))
        assertTrue(MediaStoreUris.isSentinel("mediastore://videos"))
        assertTrue(MediaStoreUris.isMediaUri("content://media/external/images/media/1"))
    }

    @Test
    fun requiredPermissionsFollowApiLevelAndSource() {
        assertEquals(listOf(MediaStorePermissions.READ_EXTERNAL_STORAGE), MediaStorePermissions.required(26))
        assertEquals(listOf(MediaStorePermissions.READ_EXTERNAL_STORAGE), MediaStorePermissions.required(32))
        assertEquals(
            listOf(MediaStorePermissions.READ_EXTERNAL_STORAGE),
            MediaStorePermissions.required(32, MediaStoreSource.IMAGES),
        )
        assertEquals(
            listOf(MediaStorePermissions.READ_MEDIA_IMAGES),
            MediaStorePermissions.required(33, MediaStoreSource.IMAGES),
        )
        assertEquals(
            listOf(MediaStorePermissions.READ_MEDIA_VIDEO),
            MediaStorePermissions.required(34, MediaStoreSource.VIDEOS),
        )
        assertEquals(
            listOf(MediaStorePermissions.READ_MEDIA_IMAGES, MediaStorePermissions.READ_MEDIA_VIDEO),
            MediaStorePermissions.required(33),
        )
        assertEquals(
            listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO"),
            MediaStorePermissions.required(36, MediaStoreSource.IMAGES_AND_VIDEOS),
        )
    }

    @Test
    fun ruleConfigValidationRequiresSourceAndSentinelAgreement() {
        fun rule(uri: String, source: MediaStoreSource?) = FolderRule(
            id = "r1", profileId = "p1", name = "Media",
            localTreeUri = uri, localLabel = "Media", remotePath = "photos",
            mode = SyncMode.UPLOAD_ONLY, mediaStoreSource = source,
        )
        assertNull(MediaStoreRuleConfig.validate(rule("content://tree/x", null)))
        assertNull(MediaStoreRuleConfig.validate(rule(MediaStoreSource.IMAGES.treeUri, MediaStoreSource.IMAGES)))
        assertTrue(
            MediaStoreRuleConfig.validate(rule(MediaStoreSource.IMAGES.treeUri, MediaStoreSource.VIDEOS)) != null,
        )
        assertTrue(MediaStoreRuleConfig.validate(rule("content://tree/x", MediaStoreSource.IMAGES)) != null)
        assertTrue(MediaStoreRuleConfig.validate(rule(MediaStoreSource.IMAGES.treeUri, null)) != null)
    }

    @Test
    fun mediaStoreSourcesOverlapBySharedCollectionButNotAgainstSaf() {
        fun rule(id: String, source: MediaStoreSource?) = FolderRule(
            id = id, profileId = "p1", name = id,
            localTreeUri = source?.treeUri ?: "content://tree/x",
            localLabel = "X", remotePath = "remote-$id", mode = SyncMode.UPLOAD_ONLY,
            mediaStoreSource = source,
        )
        val images = rule("images", MediaStoreSource.IMAGES)
        val videos = rule("videos", MediaStoreSource.VIDEOS)
        val both = rule("both", MediaStoreSource.IMAGES_AND_VIDEOS)
        val saf = rule("saf", null)
        assertTrue(RuleOverlap.rulesConflict(images, images.copy(id = "images2")))
        assertTrue(RuleOverlap.rulesConflict(images, both))
        assertTrue(RuleOverlap.rulesConflict(videos, both))
        assertFalse(RuleOverlap.rulesConflict(images, videos))
        assertFalse(RuleOverlap.rulesConflict(images, saf))
        assertFalse(RuleOverlap.rulesConflict(videos, saf))
    }

    @Test
    fun mediaDedupeKeepsLexicographicallySmallestPathPerHash() {
        val selection = MediaDedupe.selectUnique(
            listOf(
                MediaDedupe.HashedFile("b/dup.jpg", "hash1"),
                MediaDedupe.HashedFile("a/dup.jpg", "hash1"),
                MediaDedupe.HashedFile("c/other.jpg", "hash2"),
                MediaDedupe.HashedFile("z/blank.jpg", "  "),
                MediaDedupe.HashedFile("y/blank.jpg", ""),
            ),
        )
        assertEquals(
            setOf("a/dup.jpg", "c/other.jpg", "z/blank.jpg", "y/blank.jpg"),
            selection.keptPaths,
        )
        assertEquals(mapOf("b/dup.jpg" to "a/dup.jpg"), selection.duplicateToKept)
        assertTrue(MediaDedupe.selectUnique(emptyList()).duplicateToKept.isEmpty())
    }
}
