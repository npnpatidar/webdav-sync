package com.webdavsync

import com.webdavsync.sync.ExtensionFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionFilterTest {

    @Test
    fun normalizeStripsDotAndLowercases() {
        assertEquals("jpg", ExtensionFilter.normalizeExtension(".JPG"))
        assertEquals("png", ExtensionFilter.normalizeExtension(" png "))
        assertEquals(null, ExtensionFilter.normalizeExtension(""))
        assertEquals(null, ExtensionFilter.normalizeExtension("."))
        assertEquals(null, ExtensionFilter.normalizeExtension("a/b"))
    }

    @Test
    fun parseListSplitsAndDeduplicates() {
        assertEquals(
            listOf("jpg", "png", "pdf"),
            ExtensionFilter.parseExtensionList("jpg, .PNG;pdf jpg"),
        )
        assertEquals(emptyList<String>(), ExtensionFilter.parseExtensionList("  "))
    }

    @Test
    fun extensionOfHandlesCases() {
        assertEquals("jpg", ExtensionFilter.extensionOf("Photo.JPG"))
        assertEquals("gz", ExtensionFilter.extensionOf("archive.tar.gz"))
        assertEquals("", ExtensionFilter.extensionOf("noext"))
        assertEquals("", ExtensionFilter.extensionOf(".gitignore"))
        assertEquals("", ExtensionFilter.extensionOf("trailingdot."))
        assertEquals("txt", ExtensionFilter.extensionOf("sub/dir/notes.txt"))
    }

    @Test
    fun emptyIncludeMeansAllTypes() {
        assertTrue(ExtensionFilter.matches("a.exe", emptyList(), emptyList()))
        assertTrue(ExtensionFilter.matches("noext", emptyList(), emptyList()))
    }

    @Test
    fun includeRestrictsAndExcludeWins() {
        val include = listOf("jpg", "png")
        assertTrue(ExtensionFilter.matches("a.JPG", include, emptyList()))
        assertFalse(ExtensionFilter.matches("a.pdf", include, emptyList()))
        assertFalse(ExtensionFilter.matches("noext", include, emptyList()))
        // Exclude wins even when included: lets overlapping rules split a folder.
        assertFalse(ExtensionFilter.matches("a.jpg", include, listOf(".jpg")))
        assertTrue(ExtensionFilter.matches("a.png", include, listOf("jpg")))
    }
}
