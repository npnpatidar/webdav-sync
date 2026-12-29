package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.PropfindParser
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.SyncConstraints
import com.webdavsync.sync.WebDavPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Additional edge-case coverage across the pure modules. */
class EdgeCasesTest {

    // ---- PropfindParser variants ---------------------------------------

    @Test
    fun propfindAbsoluteUrlHrefAndMissingLength() {
        val xml = """
            <D:multistatus xmlns:D="DAV:"><D:response>
              <D:href>https://dav.example.com/dav/files/me/report%20final.pdf</D:href>
              <D:propstat><D:prop><D:resourcetype/></D:prop></D:propstat>
            </D:response></D:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertEquals("report final.pdf", entries[0].fileName)
        assertEquals("/dav/files/me/report final.pdf", entries[0].decodedPath)
        // Missing getcontentlength is unknown (-1), never 0.
        assertEquals(-1L, entries[0].size)
        assertFalse(entries[0].isCollection)
    }

    @Test
    fun propfindWithoutNamespacePrefix() {
        val xml = "<multistatus><response><href>/dav/x.txt</href>" +
            "<propstat><prop><getcontentlength>9</getcontentlength>" +
            "<resourcetype/></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertEquals(9L, entries[0].size)
    }

    @Test
    fun propfindDoesNotExpandEntities() {
        val xml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>""" +
            """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/&xxe;</d:href>""" +
            """<d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat></d:response></d:multistatus>"""
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertFalse(entries[0].decodedPath.contains("root:"))
    }

    @Test
    fun propfindIsoDateAndBadPercent() {
        // 2025-01-01T10:00:00Z
        assertEquals(1735725600000L, PropfindParser.parseHttpDate("2025-01-01T10:00:00Z"))
        assertEquals("%ZZ", PropfindParser.percentDecode("%ZZ"))
        assertEquals("100% done", PropfindParser.percentDecode("100%25%20done"))
    }

    // ---- WebDavPaths -----------------------------------------------------

    @Test
    fun encodeSegmentIsStrict() {
        assertEquals("a%2Bb%20c%25d", WebDavPaths.encodeSegment("a+b c%d"))
        assertEquals("~user-._", WebDavPaths.encodeSegment("~user-._"))
        assertEquals("%E2%9C%93", WebDavPaths.encodeSegment("✓"))
    }

    @Test
    fun joinUrlKeepsPortAndBasePath() {
        assertEquals(
            "https://nas.local:8443/dav/files/me/x.txt",
            WebDavPaths.joinUrl("https://nas.local:8443/dav/files/me", "x.txt"),
        )
    }

    @Test
    fun encSuffixStrippingIsCaseSensitive() {
        assertEquals("Photo.ENC", WebDavPaths.logicalFileName("Photo.ENC", encrypted = true))
        assertEquals("a.txt.enc", WebDavPaths.logicalFileName("a.txt.enc", encrypted = false))
    }

    // ---- ExtensionFilter ---------------------------------------------------

    @Test
    fun extensionFilterMoreEdges() {
        assertEquals("txt", ExtensionFilter.extensionOf(".hidden.txt"))
        assertEquals("txt", ExtensionFilter.extensionOf("a..txt"))
        // Excluding an extension never excludes extensionless files.
        assertTrue(ExtensionFilter.matches("README", emptyList(), listOf("txt")))
        // Unnormalised rule entries (+dots/case) still match.
        assertTrue(ExtensionFilter.matches("a.JPG", listOf(".Jpg"), emptyList()))
        assertTrue(ExtensionFilter.matches("dir/a.png", listOf("png"), emptyList()))
    }

    // ---- Planner ---------------------------------------------------------

    @Test
    fun plannerExcludeWinsAndEmptyInputsEmptyPlan() {
        val excluded = Planner.plan(
            SyncMode.UPLOAD_ONLY,
            locals = listOf(LocalEntry("a.jpg", 1), LocalEntry("b.png", 1)),
            remotes = emptyList(),
            includeExtensions = emptyList(), excludeExtensions = listOf("jpg"),
        )
        assertEquals(listOf("b.png"), excluded.uploads)

        val empty = Planner.plan(
            SyncMode.TWO_WAY, emptyList(), emptyList(), emptyList(), emptyList(),
        )
        assertEquals(listOf<String>(), empty.uploads)
        assertEquals(listOf<String>(), empty.downloads)
        assertEquals(listOf<String>(), empty.conflicts)
    }

    @Test
    fun plannerConflictsReportedInOneWayModesToo() {
        for (mode in listOf(SyncMode.UPLOAD_ONLY, SyncMode.DOWNLOAD_ONLY)) {
            val plan = Planner.plan(
                mode,
                locals = listOf(LocalEntry("a.jpg", 10)),
                remotes = listOf(RemoteEntry("a.jpg", 20)),
                includeExtensions = emptyList(), excludeExtensions = emptyList(),
            )
            assertEquals("mode=$mode", listOf("a.jpg"), plan.conflicts)
            assertEquals(emptyList<String>(), plan.uploads)
            assertEquals(emptyList<String>(), plan.downloads)
        }
    }

    @Test
    fun plannerEncryptedTombstoneReDownloadsWhenRemoteSizeChanged() {
        // Another device wrote a new version: ciphertext size changed ->
        // the changed remote must be downloaded, encrypted rules included.
        val changed = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.jpg", 999)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
            tombstones = mapOf("a.jpg" to 10L),
        )
        assertEquals(listOf("a.jpg"), changed.downloads)

        // Unchanged ciphertext size -> still suppressed (no delete-loop).
        val unchanged = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.jpg", 10)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
            tombstones = mapOf("a.jpg" to 10L),
        )
        assertEquals(emptyList<String>(), unchanged.downloads)
    }

    @Test
    fun plannerUnknownSizesNeverConflict() {
        // SAF length() == -1 locally, or server omitted getcontentlength.
        val localUnknown = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.jpg", -1)),
            remotes = listOf(RemoteEntry("a.jpg", 123)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(emptyList<String>(), localUnknown.conflicts)
        val remoteUnknown = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.jpg", 123)),
            remotes = listOf(RemoteEntry("a.jpg", -1)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
        )
        assertEquals(emptyList<String>(), remoteUnknown.conflicts)
        // Encrypted with unknown remote size: presence counts as in sync.
        val encryptedUnknown = Planner.plan(
            SyncMode.TWO_WAY,
            locals = listOf(LocalEntry("a.jpg", 50)),
            remotes = listOf(RemoteEntry("a.jpg", -1)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            encrypted = true,
            expectedRemoteSizes = mapOf("a.jpg" to listOf(120L)),
        )
        assertEquals(emptyList<String>(), encryptedUnknown.conflicts)
        // Tombstone with unknown remote size: stay suppressed (cannot tell).
        val tombstoneUnknown = Planner.plan(
            SyncMode.DOWNLOAD_ONLY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("a.jpg", -1)),
            includeExtensions = emptyList(), excludeExtensions = emptyList(),
            tombstones = mapOf("a.jpg" to 10L),
        )
        assertEquals(emptyList<String>(), tombstoneUnknown.downloads)
    }

    @Test
    fun propfindRejectsNonMultistatusAndNormalisesAbsoluteUrls() {
        assertFalse(PropfindParser.isMultistatus("<html><body>Login</body></html>"))
        assertTrue(PropfindParser.isMultistatus("<D:multistatus xmlns:D=\"DAV:\"/>"))
        assertTrue(PropfindParser.isMultistatus("<multistatus/>"))
        assertEquals("/dav/a b", PropfindParser.normalizeHref("https://h/dav/a%20b"))
        assertEquals("/dav/x", PropfindParser.normalizeHref("/dav/x"))
        assertEquals("/", PropfindParser.normalizeHref("https://h"))
    }

    // ---- RuleOverlap -------------------------------------------------------

    private fun overlapRule(
        id: String, local: String, remote: String, profile: String = "p1",
        include: List<String> = emptyList(), exclude: List<String> = emptyList(),
    ) = FolderRule(
        id = id, profileId = profile, name = id, localTreeUri = local,
        localLabel = "L", remotePath = remote, mode = SyncMode.UPLOAD_ONLY,
        includeExtensions = include, excludeExtensions = exclude,
    )

    @Test
    fun overlapSameRemoteDifferentAccountsIsFine() {
        val a = overlapRule("a", "tree://one", "photos", profile = "p1")
        val b = overlapRule("b", "tree://two", "photos", profile = "p2")
        assertFalse(RuleOverlap.rulesConflict(a, b))
    }

    @Test
    fun overlapExcludedIntersectionIsDisjoint() {
        val a = overlapRule("a", "tree://same", "r1", include = listOf("jpg", "png"), exclude = listOf("png"))
        val b = overlapRule("b", "tree://same", "r2", include = listOf("png"))
        assertFalse(RuleOverlap.rulesConflict(a, b))
        val c = overlapRule("c", "tree://same", "r3", include = listOf("jpg"))
        assertTrue(RuleOverlap.rulesConflict(a, c))
    }

    private fun safRule(
        id: String, tree: String, remote: String, recursive: Boolean, profile: String = "p1",
    ) = FolderRule(
        id = id, profileId = profile, name = id,
        localTreeUri = "content://com.android.externalstorage.documents/tree/$tree",
        localLabel = "L", remotePath = remote, mode = SyncMode.UPLOAD_ONLY,
        recursive = recursive,
    )

    @Test
    fun overlapNestedLocalTreesBlockedOnlyWhenAncestorIsRecursive() {
        val dcimRecursive = safRule("a", "primary%3ADCIM", "photos-a", recursive = true)
        val camera = safRule("b", "primary%3ADCIM%2FCamera", "photos-b", recursive = true)
        assertTrue(RuleOverlap.rulesConflict(dcimRecursive, camera))

        val dcimTopOnly = safRule("c", "primary%3ADCIM", "photos-c", recursive = false)
        assertFalse(RuleOverlap.rulesConflict(dcimTopOnly, camera))

        val nestedTopOnly = safRule("d", "primary%3ADCIM%2FCamera", "photos-d", recursive = false)
        assertTrue(RuleOverlap.rulesConflict(dcimRecursive, nestedTopOnly))
    }

    @Test
    fun overlapNestedRemotePathsBlockedOnlyWhenAncestorIsRecursive() {
        val a = safRule("a", "primary%3AOne", "photos", recursive = true)
        val b = safRule("b", "primary%3ATwo", "photos/2026", recursive = true)
        assertTrue(RuleOverlap.rulesConflict(a, b))

        val aFlat = safRule("c", "primary%3AThree", "photos", recursive = false)
        assertFalse(RuleOverlap.rulesConflict(aFlat, b))

        // Different accounts never conflict on the same remote path.
        val otherAccount = safRule("d", "primary%3AFour", "photos/2026", recursive = true, profile = "p2")
        assertFalse(RuleOverlap.rulesConflict(a, otherAccount))

        // Root remote path is an ancestor of everything (when recursive).
        val root = safRule("e", "primary%3AFive", "", recursive = true, profile = "p3")
        val child = safRule("f", "primary%3ASix", "docs", recursive = true, profile = "p3")
        assertTrue(RuleOverlap.rulesConflict(root, child))
        val rootFlat = safRule("g", "primary%3ASeven", "", recursive = false, profile = "p4")
        val child2 = safRule("h", "primary%3AEight", "docs", recursive = true, profile = "p4")
        assertFalse(RuleOverlap.rulesConflict(rootFlat, child2))
    }

    @Test
    fun treeIdExtractionDecodesPercentEncoding() {
        assertEquals(
            "primary:DCIM/Camera",
            RuleOverlap.treeId("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"),
        )
        assertEquals(null, RuleOverlap.treeId(""))
    }

    // ---- Constraints -------------------------------------------------------

    @Test
    fun batteryAndExpiryEdges() {
        assertTrue(SyncConstraints.shouldRunNow(100, false, 100, false))
        assertFalse(SyncConstraints.shouldRunNow(99, false, 100, false))
        assertFalse(SyncConstraints.shouldRunNow(90, false, 20, chargingOnly = true))
        assertTrue(SyncConstraints.shouldRunNow(5, true, 20, chargingOnly = true))
        assertFalse(SyncConstraints.isExpired(1000, -3, 1000 + 10_000_000L))
        assertFalse(SyncConstraints.isExpired(10_000, 1, 5_000)) // clock before sync
    }

    // ---- FileCrypto ---------------------------------------------------------

    @Test
    fun cryptoRejectsPlaintextAndMiddleChunkTampering() {
        assertThrows(IOException::class.java) {
            FileCrypto.decrypt(
                ByteArrayInputStream("not encrypted at all".toByteArray()),
                ByteArrayOutputStream(), "pw",
            )
        }
        val plain = ByteArray(150_000) { (it % 251).toByte() }
        val encrypted = ByteArrayOutputStream()
        FileCrypto.encrypt(ByteArrayInputStream(plain), encrypted, "pw")
        val bytes = encrypted.toByteArray()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(bytes), ByteArrayOutputStream(), "pw")
        }
    }

    @Test
    fun cryptoRoundTripsExactChunkBoundaries() {
        for (size in listOf(0, 1, FileCrypto.CHUNK_SIZE - 1, FileCrypto.CHUNK_SIZE, FileCrypto.CHUNK_SIZE + 1)) {
            val plain = ByteArray(size) { (it % 251).toByte() }
            val encrypted = ByteArrayOutputStream()
            FileCrypto.encrypt(ByteArrayInputStream(plain), encrypted, "pw")
            val decrypted = ByteArrayOutputStream()
            FileCrypto.decrypt(ByteArrayInputStream(encrypted.toByteArray()), decrypted, "pw")
            assertEquals("size=$size", size, decrypted.size())
            assertTrue(
                "size=$size content",
                plain.contentEquals(decrypted.toByteArray()),
            )
            assertEquals(
                "size=$size on-wire",
                FileCrypto.encryptedSize(size.toLong()),
                encrypted.size().toLong(),
            )
        }
    }
}
