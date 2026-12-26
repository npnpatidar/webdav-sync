package com.webdavsync

import com.webdavsync.sync.WebDavPaths
import org.junit.Assert.assertEquals
import org.junit.Test

class WebDavPathsTest {

    @Test
    fun normalizeTrimsAndCollapses() {
        assertEquals("a/b", WebDavPaths.normalizeRemotePath(" /a//b/ "))
        assertEquals("", WebDavPaths.normalizeRemotePath("/"))
        assertEquals("", WebDavPaths.normalizeRemotePath(""))
        assertEquals("a/b", WebDavPaths.normalizeRemotePath("./a/./b"))
    }

    @Test
    fun normalizeDropsTraversalSegments() {
        assertEquals("etc/passwd", WebDavPaths.normalizeRemotePath("../../etc/passwd"))
        assertEquals("a/b", WebDavPaths.normalizeRemotePath("a/../b"))
        assertEquals("", WebDavPaths.normalizeRemotePath(".."))
        assertEquals(
            "https://dav.example.com/a/b",
            WebDavPaths.joinUrl("https://dav.example.com", "a/../b"),
        )
    }

    @Test
    fun joinUrlEncodesSegments() {
        assertEquals(
            "https://dav.example.com/files/me/my%20photo.jpg",
            WebDavPaths.joinUrl("https://dav.example.com/files/me/", "/my photo.jpg"),
        )
        assertEquals(
            "https://dav.example.com/base",
            WebDavPaths.joinUrl("https://dav.example.com/base/", ""),
        )
        assertEquals(
            "https://dav.example.com/caf%C3%A9.txt",
            WebDavPaths.joinUrl("https://dav.example.com", "café.txt"),
        )
    }

    @Test
    fun encryptedSuffixMappingRoundTrips() {
        assertEquals("a.jpg.enc", WebDavPaths.remoteFileName("a.jpg", encrypted = true))
        assertEquals("a.jpg", WebDavPaths.logicalFileName("a.jpg.enc", encrypted = true))
        assertEquals("a.jpg", WebDavPaths.remoteFileName("a.jpg", encrypted = false))
        assertEquals("a.jpg.enc", WebDavPaths.logicalFileName("a.jpg.enc", encrypted = false))
        // Only one suffix is stripped.
        assertEquals("a.jpg.enc", WebDavPaths.logicalFileName("a.jpg.enc.enc", encrypted = true))
    }
}
