package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.MediaDedupe
import com.webdavsync.sync.MediaRow
import com.webdavsync.sync.MediaStoreLayout
import com.webdavsync.sync.MediaStorePermissions
import com.webdavsync.sync.MediaStoreQueryLimits
import com.webdavsync.sync.MediaStoreRuleConfig
import com.webdavsync.sync.MediaStoreUris
import com.webdavsync.sync.MediaStoreWritePolicy
import com.webdavsync.sync.RuleOverlap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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

    @Test
    fun fullAccessIsRequiredAndPartialSelectionIsDetectedFailClosed() {
        val img = MediaStoreSource.IMAGES
        val vid = MediaStoreSource.VIDEOS
        val both = MediaStoreSource.IMAGES_AND_VIDEOS
        // Requests include the Android 14 selection permission so the system
        // can show the full/partial choice; sync still accepts only FULL.
        assertEquals(
            listOf(MediaStorePermissions.READ_MEDIA_IMAGES),
            MediaStorePermissions.requestPermissions(33, img),
        )
        assertEquals(
            listOf(
                MediaStorePermissions.READ_MEDIA_IMAGES,
                MediaStorePermissions.READ_MEDIA_VIDEO,
                MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
            ),
            MediaStorePermissions.requestPermissions(34, both),
        )
        assertEquals(
            listOf(
                MediaStorePermissions.READ_MEDIA_VIDEO,
                MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
            ),
            MediaStorePermissions.requestPermissions(35, vid),
        )
        assertEquals(
            listOf(MediaStorePermissions.READ_EXTERNAL_STORAGE),
            MediaStorePermissions.requestPermissions(32, img),
        )

        fun granted(vararg names: String): (String) -> Boolean = { it in names }
        assertEquals(
            MediaStorePermissions.Access.FULL,
            MediaStorePermissions.accessState(34, both, granted(
                MediaStorePermissions.READ_MEDIA_IMAGES,
                MediaStorePermissions.READ_MEDIA_VIDEO,
            )),
        )
        assertEquals(
            MediaStorePermissions.Access.PARTIAL,
            MediaStorePermissions.accessState(34, both, granted(
                MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
            )),
        )
        // One full permission plus selected access is still only partial for a
        // combined source that also includes videos.
        assertEquals(
            MediaStorePermissions.Access.PARTIAL,
            MediaStorePermissions.accessState(34, both, granted(
                MediaStorePermissions.READ_MEDIA_IMAGES,
                MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
            )),
        )
        assertEquals(
            MediaStorePermissions.Access.DENIED,
            MediaStorePermissions.accessState(34, both, granted(
                MediaStorePermissions.READ_MEDIA_IMAGES,
            )),
        )
        // VISUAL_USER_SELECTED is meaningless before Android 14.
        assertEquals(
            MediaStorePermissions.Access.DENIED,
            MediaStorePermissions.accessState(33, both, granted(
                MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
            )),
        )
        assertFalse(MediaStorePermissions.hasPartialAccess(33, both, granted(
            MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
        )))
        assertTrue(MediaStorePermissions.hasPartialAccess(34, both, granted(
            MediaStorePermissions.READ_MEDIA_VISUAL_USER_SELECTED,
        )))
        assertTrue(MediaStorePermissions.PARTIAL_PERMISSION_ERROR.contains("partial selection is not supported"))
        assertTrue(MediaStorePermissions.FULL_ACCESS_GUIDANCE.contains("full"))
        assertTrue(MediaStorePermissions.guidance(MediaStorePermissions.Access.FULL) == null)
        assertTrue(MediaStorePermissions.deniedResultMessage(
            MediaStorePermissions.Access.DENIED, permanentlyDenied = true,
        )!!.contains("permanently denied"))
        assertTrue(MediaStorePermissions.deniedResultMessage(
            MediaStorePermissions.Access.PARTIAL, permanentlyDenied = false,
        )!!.contains("partial selection is not supported"))
        assertEquals("Open app settings", MediaStorePermissions.SETTINGS_BUTTON_LABEL)
        assertEquals("package:com.webdavsync", MediaStorePermissions.appSettingsDataUri("com.webdavsync"))
    }

    @Test
    fun mediaStoreWritePolicyRejectsCoercionUnsafeDirsAndOldAndroid() {
        assertFalse(MediaStoreWritePolicy.supportsWrites(26))
        assertFalse(MediaStoreWritePolicy.supportsWrites(28))
        assertTrue(MediaStoreWritePolicy.supportsWrites(29))
        assertTrue(MediaStoreWritePolicy.supportsWrites(34))
        assertTrue(MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR.contains("Android 10+"))
        assertTrue(MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR.contains("upload-only"))
        assertFalse(MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR == MediaStorePermissions.PERMISSION_ERROR)

        // Exact MIME mapping: no unknown/octet coercion to JPEG.
        assertEquals("image/png", MediaStoreWritePolicy.resolveMime("photo.png", "application/octet-stream"))
        assertEquals("video/mp4", MediaStoreWritePolicy.resolveMime("clip.mp4", null))
        assertEquals("video/mp4", MediaStoreWritePolicy.resolveMime("clip.m4v", null))
        assertEquals("video/quicktime", MediaStoreWritePolicy.resolveMime("clip.mov", null))
        assertEquals("image/png", MediaStoreWritePolicy.resolveMime("photo.bin", "image/png"))
        assertNull(MediaStoreWritePolicy.resolveMime("mystery.bin", "application/octet-stream"))
        assertNull(MediaStoreWritePolicy.resolveMime("mystery", null))

        val png = MediaStoreWritePolicy.resolveForWrite(
            MediaStoreSource.IMAGES_AND_VIDEOS, "photo.png", "application/octet-stream",
        )
        assertEquals("image/png", png.mime)
        assertFalse(png.isVideo)
        val video = MediaStoreWritePolicy.resolveForWrite(
            MediaStoreSource.IMAGES_AND_VIDEOS, "clip.mp4", "application/octet-stream",
        )
        assertEquals("video/mp4", video.mime)
        assertTrue(video.isVideo)
        assertThrows(IOException::class.java) {
            MediaStoreWritePolicy.resolveForWrite(MediaStoreSource.IMAGES, "clip.mp4", "video/mp4")
        }
        assertThrows(IOException::class.java) {
            MediaStoreWritePolicy.resolveForWrite(MediaStoreSource.VIDEOS, "photo.png", "image/png")
        }
        assertThrows(IOException::class.java) {
            MediaStoreWritePolicy.resolveForWrite(
                MediaStoreSource.IMAGES_AND_VIDEOS, "mystery.bin", "application/octet-stream",
            )
        }

        assertTrue(MediaStoreWritePolicy.isAllowedRelativeDir("DCIM/Camera"))
        assertTrue(MediaStoreWritePolicy.isAllowedRelativeDir("Pictures/Trip 2026/"))
        assertTrue(MediaStoreWritePolicy.isAllowedRelativeDir("Movies"))
        assertTrue(MediaStoreWritePolicy.isAllowedRelativeDir("Download"))
        assertFalse(MediaStoreWritePolicy.isAllowedRelativeDir(""))
        assertFalse(MediaStoreWritePolicy.isAllowedRelativeDir("Android/data"))
        assertFalse(MediaStoreWritePolicy.isAllowedRelativeDir("DCIM/../escape"))
        assertFalse(MediaStoreWritePolicy.isAllowedRelativeDir("DCIM//Camera"))
        assertTrue(MediaStoreWritePolicy.relativeDirError("Android/data").contains("DCIM"))

        val consent = MediaStoreWritePolicy.writeSecurityMessage(true, "delete", "photo.png")
        val ownership = MediaStoreWritePolicy.writeSecurityMessage(false, "rename", "photo.png")
        assertTrue(consent.contains("needs user consent"))
        assertTrue(consent.contains("background sync cannot grant"))
        assertTrue(ownership.contains("ownership/consent"))
        assertTrue(ownership.contains("not a read-permission problem"))
        assertFalse(consent.contains(MediaStorePermissions.PERMISSION_ERROR))
        assertFalse(ownership.contains(MediaStorePermissions.PERMISSION_ERROR))
    }

    @Test
    fun mediaStoreQueryCapBoundaryReportsOverflowInsteadOfSilentTruncation() {
        assertEquals(50_000, MediaStoreQueryLimits.MAX_LISTED_ROWS)
        assertFalse(MediaStoreQueryLimits.exceedsCap(0))
        assertFalse(MediaStoreQueryLimits.exceedsCap(50_000))
        assertTrue(MediaStoreQueryLimits.exceedsCap(50_001))
        assertNull(MediaStoreQueryLimits.errorForOverflow("images", 50_000))
        val error = MediaStoreQueryLimits.errorForOverflow("videos", 50_001)
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("more than 50000"))
        assertTrue(error.message!!.contains("stopped safely"))
        assertTrue(error.message!!.contains("videos"))
    }

    @Test
    fun layoutDisambiguatesFileAgainstVirtualFolderAndRejectsLegacyEmptySegments() {
        val rows = listOf(
            row(1, "foo", relativePath = "DCIM/", mime = "image/jpeg"),
            row(2, "inside.jpg", relativePath = "DCIM/foo/"),
            row(3, "bar.jpg", relativePath = "DCIM/"),
            row(4, "bar.jpg", relativePath = "DCIM/bar.jpg/"),
        )
        val tree = MediaStoreLayout.build(MediaStoreSource.IMAGES, rows)
        val dcim = tree.dirAt("DCIM")!!
        val dirNames = dcim.dirs.map { it.name }
        val fileNames = dcim.files.map { it.name }
        // Folder "foo" keeps its name; file "foo" is deterministically renamed.
        assertTrue("foo" in dirNames)
        assertEquals("foo (1)", dcim.files.first { it.rowId == 1L }.name)
        // Folder "bar.jpg" exists as a directory; the file of that name is renamed.
        assertEquals("bar.jpg", tree.dirAt("DCIM/bar.jpg")!!.name)
        assertTrue("bar (3).jpg" in fileNames)
        // No child path is shared by a directory and a file.
        val childPaths = (dcim.dirs.map { it.path } + dcim.files.map { it.path })
        assertEquals(childPaths.size, childPaths.toSet().size)
        assertNull(tree.fileAt("DCIM/foo"))
        assertNull(tree.fileAt("DCIM/bar.jpg"))
        assertTrue(tree.fileAt("DCIM/foo (1)") != null)
        assertEquals(tree, MediaStoreLayout.build(MediaStoreSource.IMAGES, rows.reversed()))

        // Legacy DATA paths with empty internal segments are rejected (not filtered/collapsed).
        val legacy = MediaStoreLayout.build(
            MediaStoreSource.IMAGES,
            listOf(
                row(10, "a.jpg", absolutePath = "/storage/emulated/0//DCIM/a.jpg"),
                row(11, "b.jpg", absolutePath = "/storage/emulated/0/DCIM//b.jpg"),
                row(12, "c.jpg", absolutePath = "/storage/emulated/0/DCIM/Camera/c.jpg"),
                row(13, "d.jpg", absolutePath = "//storage/emulated/0/DCIM/d.jpg"),
            ),
        )
        assertEquals(listOf("DCIM/Camera/c.jpg"), legacy.files.map { it.path })
    }

    @Test
    fun ruleConfigRejectsUnknownSentinelsEvenWithoutSource() {
        fun rule(uri: String, source: MediaStoreSource?) = FolderRule(
            id = "r1", profileId = "p1", name = "Media",
            localTreeUri = uri, localLabel = "Media", remotePath = "photos",
            mode = SyncMode.UPLOAD_ONLY, mediaStoreSource = source,
        )
        assertNotNull(MediaStoreRuleConfig.validate(rule("mediastore://bogus", null)))
        assertNotNull(MediaStoreRuleConfig.validate(rule("mediastore://bogus/", null)))
        assertNotNull(MediaStoreRuleConfig.validate(rule("mediastore://images/extra", null)))
        assertNotNull(MediaStoreRuleConfig.validate(rule("mediastore://bogus", MediaStoreSource.IMAGES)))
        assertNotNull(MediaStoreRuleConfig.validate(rule("mediastore://images/", MediaStoreSource.IMAGES)))
        assertNull(MediaStoreRuleConfig.validate(rule("content://tree/x", null)))
        assertNull(MediaStoreRuleConfig.validate(rule("", null)))
    }
}
