package com.webdavsync

import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.PropfindParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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
    @Test
    fun edgeSegmentsAreEncodedExactlyOnceAndRoundTrip() {
        val names = listOf(
            " leading",
            "trailing ",
            " both ",
            ".hidden",
            "dot.",
            "...",
            "a+b",
            "a#b?c&d",
            "100% done",
            "literal%20name",
            "%2F",
            "café",
            "cafe\u0301",
            "😀 file",
            "semi;colon,equals=at@",
        )
        for (name in names) {
            val encoded = WebDavPaths.encodeSegment(name)
            assertFalse("unencoded space in $name", encoded.contains(' '))
            assertFalse("unencoded # in $name", encoded.contains('#'))
            assertFalse("unencoded ? in $name", encoded.contains('?'))
            assertFalse("unencoded & in $name", encoded.contains('&'))
            assertFalse("unencoded + in $name", encoded.contains('+'))
            assertEquals("round trip $name", name, PropfindParser.percentDecode(encoded))
        }
        assertEquals("%20leading", WebDavPaths.encodeSegment(" leading"))
        assertEquals("trailing%20", WebDavPaths.encodeSegment("trailing "))
        assertEquals("a%2Bb", WebDavPaths.encodeSegment("a+b"))
        assertEquals("a%23b%3Fc%26d", WebDavPaths.encodeSegment("a#b?c&d"))
        assertEquals("100%25%20done", WebDavPaths.encodeSegment("100% done"))
        // A literal-looking percent sequence is encoded again (no double decode).
        assertEquals("literal%2520name", WebDavPaths.encodeSegment("literal%20name"))
        assertEquals("%252F", WebDavPaths.encodeSegment("%2F"))
        // NFC and NFD must not be normalized into one another.
        assertEquals("caf%C3%A9", WebDavPaths.encodeSegment("café"))
        assertEquals("cafe%CC%81", WebDavPaths.encodeSegment("cafe\u0301"))
        assertNotEquals(WebDavPaths.encodeSegment("café"), WebDavPaths.encodeSegment("cafe\u0301"))
        assertEquals("%F0%9F%98%80%20file", WebDavPaths.encodeSegment("😀 file"))
    }

    @Test
    fun traversalDotAndSlashSegmentsAreNormalisedSafely() {
        assertEquals("a/b/c", WebDavPaths.normalizeRelativePath("a/./b/../c"))
        assertEquals("etc/passwd", WebDavPaths.normalizeRelativePath("/../../etc//passwd/"))
        assertEquals("", WebDavPaths.normalizeRelativePath("././../"))
        // A longer dot name is a real name, not traversal.
        assertEquals(".../a.", WebDavPaths.normalizeRelativePath(".../a."))
        // Dot/space-only names are not the special dot segments.
        assertEquals(". / .. ", WebDavPaths.normalizeRelativePath(". / .. "))
        assertEquals("a / b/c d", WebDavPaths.normalizeRelativePath("a // b/c d/"))
    }

    @Test
    fun whitespaceSemanticsTrimRootButPreserveSegments() {
        // User-entered rule root is trimmed around the whole string.
        assertEquals("a / b", WebDavPaths.normalizeRemotePath("  a / b  "))
        // Individual segment whitespace (inner segments and spaces before/after slashes) survives.
        assertEquals("a / b", WebDavPaths.normalizeRemotePath("  a / b  "))
        assertEquals(" dir /file ", WebDavPaths.normalizeRelativePath(" dir /file "))
        assertEquals(" dir /file ", WebDavPaths.joinRelativePath(" dir ", "file "))
        assertEquals("a / b", WebDavPaths.normalizeRemotePath("/a // b/"))
    }

    @Test
    fun joinUrlPreservesRootPrefixUnicodeAndLeadingSlashes() {
        assertEquals(
            "https://host/dav/photos/a%20b.jpg",
            WebDavPaths.joinUrl("https://host/dav/", "/photos/a b.jpg"),
        )
        assertEquals(
            "https://host/dav/a/b",
            WebDavPaths.joinUrl("https://host/dav", "/a//b/"),
        )
        assertEquals(
            "https://host/dav/caf%C3%A9/Photos/%F0%9F%98%80.jpg",
            WebDavPaths.joinUrl("https://host/dav/caf%C3%A9", "Photos/😀.jpg"),
        )
        // Base prefix is untouched; encoded base is not encoded a second time.
        assertEquals(
            "https://host/remote.php/dav/files/John%20Doe/a%2520b.txt",
            WebDavPaths.joinUrl("https://host/remote.php/dav/files/John%20Doe", "a%20b.txt"),
        )
    }

    @Test
    fun veryLongNamesAreEncodedWithoutTruncation() {
        val long = "x".repeat(500) + " 😀.txt"
        val encoded = WebDavPaths.encodePath("dir/$long")
        assertTrue(encoded.startsWith("dir/" + "x".repeat(500) + "%20%F0%9F%98%80.txt"))
        assertEquals(500 + "%20%F0%9F%98%80.txt".length, encoded.length - "dir/".length)
        assertEquals("dir/$long", encoded.split('/').joinToString("/") { PropfindParser.percentDecode(it) })
    }
}

