package com.webdavsync

import com.webdavsync.sync.PropfindEntry
import com.webdavsync.ui.RemoteFolderUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteFolderPickerTest {

    @Test
    fun breadcrumbsStartAtRootAndAccumulateSegments() {
        assertEquals(listOf("Root" to ""), RemoteFolderUi.breadcrumbs(""))
        assertEquals(listOf("Root" to ""), RemoteFolderUi.breadcrumbs("///"))
        val crumbs = RemoteFolderUi.breadcrumbs("Photos/2026/Trip")
        assertEquals(
            listOf("Root" to "", "Photos" to "Photos", "2026" to "Photos/2026", "Trip" to "Photos/2026/Trip"),
            crumbs,
        )
        // Custom root label (e.g. the server name).
        assertEquals("Home", RemoteFolderUi.breadcrumbs("", "Home").single().first)
    }

    @Test
    fun parentReturnsNullAtRootAndPreservesInnerWhitespace() {
        assertNull(RemoteFolderUi.parent(""))
        assertEquals("", RemoteFolderUi.parent("Photos"))
        // A folder literally named spaces sits under the root.
        assertEquals("", RemoteFolderUi.parent("  "))
        assertEquals("Photos", RemoteFolderUi.parent("Photos/2026"))
        assertEquals("dir with space", RemoteFolderUi.parent("dir with space/child"))
    }

    @Test
    fun newFolderPathValidatesNamesAndPreservesSpaces() {
        assertEquals("Photos", RemoteFolderUi.newFolderPath("", "Photos"))
        assertEquals("Photos/2026 Trip", RemoteFolderUi.newFolderPath("Photos/", "2026 Trip"))
        assertEquals("my folder", RemoteFolderUi.newFolderPath("", "my folder"))
        assertNull(RemoteFolderUi.newFolderPath("Photos", ""))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "   "))
        assertNull(RemoteFolderUi.newFolderPath("Photos", " leading"))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "trailing "))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "."))
        assertNull(RemoteFolderUi.newFolderPath("Photos", ".."))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "a/b"))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "a\\b"))
        assertNull(RemoteFolderUi.newFolderPath("Photos", "bad\u0001name"))
    }

    @Test
    fun subdirectoriesExcludeSelfAndFilesFilterSearchDedupeAndSort() {
        val entries = listOf(
            PropfindEntry("/dav/files/me/", -1, isCollection = true), // self
            PropfindEntry("/dav/files/me/notes.txt", 10, isCollection = false),
            PropfindEntry("/dav/files/me/Zeta", -1, isCollection = true),
            PropfindEntry("/dav/files/me/alpha", -1, isCollection = true),
            PropfindEntry("/dav/files/me/alpha", -1, isCollection = true), // duplicate
            PropfindEntry("/dav/files/me/Photos 2026", -1, isCollection = true),
        )
        val names = RemoteFolderUi.subdirectories(entries, "/dav/files/me/").map { it.fileName }
        assertEquals(listOf("alpha", "Photos 2026", "Zeta"), names)
        // Whitespace in a folder name is preserved (not trimmed).
        assertEquals(
            listOf("Photos 2026"),
            RemoteFolderUi.subdirectories(entries, "/dav/files/me/", "photos").map { it.fileName },
        )
        assertEquals(
            listOf("Zeta"),
            RemoteFolderUi.subdirectories(entries, "/dav/files/me/", "  ZE ").map { it.fileName },
        )
        assertTrue(RemoteFolderUi.subdirectories(entries, "/dav/files/me/", "no-match").isEmpty())
        // Without trailing slash on the server self path it is still excluded.
        assertEquals(3, RemoteFolderUi.subdirectories(entries, "/dav/files/me").size)
    }
}
