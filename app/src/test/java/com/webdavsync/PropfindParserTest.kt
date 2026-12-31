package com.webdavsync

import com.webdavsync.sync.PropfindEntry
import com.webdavsync.sync.PropfindParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PropfindParserTest {

    private val sample = """
        <?xml version="1.0" encoding="utf-8" ?>
        <d:multistatus xmlns:d="DAV:">
          <d:response>
            <d:href>/remote.php/dav/files/me/photos/</d:href>
            <d:propstat><d:prop>
              <d:resourcetype><d:collection/></d:resourcetype>
              <d:getlastmodified>Wed, 01 Jan 2025 10:00:00 GMT</d:getlastmodified>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          </d:response>
          <d:response>
            <d:href>/remote.php/dav/files/me/photos/my%20photo.jpg</d:href>
            <d:propstat><d:prop>
              <d:getcontentlength>12345</d:getcontentlength>
              <d:getlastmodified>Wed, 01 Jan 2025 11:30:00 GMT</d:getlastmodified>
              <d:resourcetype/>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          </d:response>
          <d:response>
            <d:href>/remote.php/dav/files/me/photos/a%2Bb.txt</d:href>
            <d:propstat><d:prop>
              <d:getcontentlength>42</d:getcontentlength>
              <d:resourcetype/>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          </d:response>
        </d:multistatus>
    """.trimIndent()

    @Test
    fun parsesCollectionsAndFiles() {
        val entries = PropfindParser.parse(sample)
        assertEquals(3, entries.size)
        assertTrue(entries[0].isCollection)
        assertEquals("photos", entries[0].fileName)
        assertEquals(12345L, entries[1].size)
        assertFalse(entries[1].isCollection)
        assertEquals(1735731000000L, entries[1].lastModifiedEpochMs) // 2025-01-01T11:30:00Z
    }

    @Test
    fun decodesPercentEncodingButKeepsLiteralPlus() {
        val entries = PropfindParser.parse(sample)
        assertEquals("my photo.jpg", entries[1].fileName)
        assertEquals("a+b.txt", entries[2].fileName)
    }

    @Test
    fun parsesHttpDate() {
        assertEquals(1735731000000L, PropfindParser.parseHttpDate("Wed, 01 Jan 2025 11:30:00 GMT"))
        assertNull(PropfindParser.parseHttpDate("not a date"))
        assertNull(PropfindParser.parseHttpDate("2025-13-45T99:99:99Z")) // non-lenient
    }

    @Test
    fun unescapesXmlEntitiesIncludingNumericReferences() {
        assertEquals("a&b<c>", PropfindParser.unescapeXml("a&amp;b&lt;c&gt;"))
        assertEquals("A&B", PropfindParser.unescapeXml("A&#38;B"))
        assertEquals("✓", PropfindParser.unescapeXml("&#x2713;"))
        // Double-escaped must not become a tag.
        assertEquals("&lt;x&gt;", PropfindParser.unescapeXml("&amp;lt;x&amp;gt;"))
    }

    @Test
    fun emptyOrGarbageXmlYieldsNoEntries() {
        assertEquals(emptyList<PropfindEntry>(), PropfindParser.parse(""))
        assertEquals(emptyList<PropfindEntry>(), PropfindParser.parse("<html>nope</html>"))
        assertFalse(PropfindParser.isMultistatus("<html>nope</html>"))
    }

    @Test
    fun propstat404Before200WithEmptyAndSelfClosingTagsUsesThe200Values() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/report.txt</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength></d:getcontentlength><d:resourcetype/>
                </d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
                <d:propstat><d:prop>
                  <d:getcontentlength>4321</d:getcontentlength>
                  <d:resourcetype><d:collection/></d:resourcetype>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertEquals(4321L, entries[0].size)
        assertTrue("collection from the 200 propstat must win", entries[0].isCollection)
    }

    @Test
    fun propstat404OnlyYieldsUnknownSizeAndNotACollection() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/x</d:href>
                <d:propstat><d:prop><d:getcontentlength>9</d:getcontentlength></d:prop>
                  <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertEquals(-1L, entries[0].size)
        assertFalse(entries[0].isCollection)
    }

    @Test
    fun emptyAndSelfClosingContentLengthMeanUnknownNeverZero() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/a</d:href><d:propstat><d:prop>
                <d:getcontentlength></d:getcontentlength></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
              <d:response><d:href>/dav/b</d:href><d:propstat><d:prop>
                <d:getcontentlength/></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
              <d:response><d:href>/dav/c</d:href><d:propstat><d:prop>
                <d:getcontentlength>0</d:getcontentlength></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        assertEquals(listOf(-1L, -1L, 0L), entries.map { it.size })
    }

    @Test
    fun realisticNextcloudFixtureWithNamespacesAndEncodedAmpersand() {
        val xml = """
            <?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns" xmlns:oc="http://owncloud.org/ns" xmlns:nc="http://nextcloud.org/ns">
              <d:response>
                <d:href>/remote.php/dav/files/J%C3%B6rg/Photos/</d:href>
                <d:propstat><d:prop>
                  <d:getlastmodified>Sat, 26 Dec 2026 04:00:00 GMT</d:getlastmodified>
                  <d:resourcetype><d:collection/></d:resourcetype>
                  <d:quota-used-bytes>0</d:quota-used-bytes>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><d:quota-available-bytes/></d:prop>
                  <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/J%C3%B6rg/Photos/Tom&#38;Jerry.jpg</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>2048</d:getcontentlength>
                  <d:getlastmodified>Sat, 26 Dec 2026 04:05:00 GMT</d:getlastmodified>
                  <d:resourcetype/>
                  <d:getetag>&quot;abc123&quot;</d:getetag>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><d:getcontentlength>999</d:getcontentlength></d:prop>
                  <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>https://cloud.example.com/remote.php/dav/files/J%C3%B6rg/Photos/absolute%20url.png</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>77</d:getcontentlength><d:resourcetype/>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        assertEquals(3, entries.size)
        assertEquals("/remote.php/dav/files/Jörg/Photos", entries[0].decodedPath.trimEnd('/'))
        assertTrue(entries[0].isCollection)
        assertEquals("Tom&Jerry.jpg", entries[1].fileName)
        assertEquals(2048L, entries[1].size)
        assertFalse(entries[1].isCollection)
        assertEquals("absolute url.png", entries[2].fileName)
        assertNotNull(entries[1].lastModifiedEpochMs)
    }

    @Test
    fun truncatedOrUnclosedXmlIsNotMultistatus() {
        val xml = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/a</d:href></d:response>"
        assertFalse(PropfindParser.isMultistatus(xml))
        assertEquals(emptyList<PropfindEntry>(), PropfindParser.parse(xml))
        val mismatched = "<d:multistatus xmlns:d=\"DAV:\"><d:response></d:wrong></d:multistatus>"
        assertFalse(PropfindParser.isMultistatus(mismatched))
    }

    @Test
    fun hostileInputIsParsedInLinearTime() {
        // Previously the regex parser was quadratic: 80k "<" took ~21 s.
        val hostile = "<".repeat(200_000)
        val start = System.nanoTime()
        assertFalse(PropfindParser.isMultistatus(hostile))
        assertEquals(emptyList<PropfindEntry>(), PropfindParser.parse(hostile))
        val hostile2 = "<a:b ".repeat(50_000)
        assertFalse(PropfindParser.isMultistatus(hostile2))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("hostile XML parsing took ${elapsedMs}ms (should be linear)", elapsedMs < 2000)
    }

    @Test
    fun largeResponseIsParsedCompletely() {
        val entriesXml = buildString {
            repeat(5000) { i ->
                append("<d:response><d:href>/dav/f$i.txt</d:href><d:propstat><d:prop>")
                append("<d:getcontentlength>$i</d:getcontentlength><d:resourcetype/>")
                append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
            }
        }
        val xml = "<d:multistatus xmlns:d=\"DAV:\">$entriesXml</d:multistatus>"
        val entries = PropfindParser.parse(xml)
        assertEquals(5000, entries.size)
        assertEquals(4999L, entries[4999].size)
    }

    @Test
    fun xmlNamespacesWithOtherPrefixesAndDefaultNamespaceWork() {
        val xml = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/dav/n.txt</D:href>" +
            "<D:propstat><D:prop><D:getcontentlength>9</D:getcontentlength>" +
            "<D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"
        val entries = PropfindParser.parse(xml)
        assertEquals(1, entries.size)
        assertEquals(9L, entries[0].size)
        val noPrefix = "<multistatus><response><href>/dav/x.txt</href>" +
            "<propstat><prop><getcontentlength>5</getcontentlength>" +
            "<resourcetype/></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"
        assertEquals(5L, PropfindParser.parse(noPrefix).single().size)
    }

    @Test
    fun nameMayContainDecoyTextButNotMatchWrongElementName() {
        // A property named "getcontentlength2" must not be read as getcontentlength.
        val xml = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/a</d:href>" +
            "<d:propstat><d:prop><d:getcontentlength2>77</d:getcontentlength2>" +
            "<d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        assertEquals(-1L, PropfindParser.parse(xml).single().size)
    }

    @Test
    fun parseDoesNotDoubleUnescapeLiteralEntityTextInHrefs() {
        // Server XML encodes literal '&' as &amp;, so a file literally named
        // "a&lt;b.txt" appears as "a&amp;lt;b.txt" and "a&#x2F;b" as
        // "a&amp;#x2F;b". The parser must decode exactly once.
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/a&amp;lt;b.txt</d:href>
                <d:propstat><d:prop><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/a&amp;%23x2F;b.txt</d:href>
                <d:propstat><d:prop><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml)
        val names = entries.map { it.fileName }
        assertTrue("names=$names", names.contains("a&lt;b.txt"))
        assertTrue("names=$names", names.contains("a&#x2F;b.txt"))
        assertFalse("names=$names", names.contains("a<b.txt"))
        assertFalse("names=$names", names.contains("a/b.txt"))
    }
    @Test
    fun parsesRfc9110HttpDateFormatsAllAsGmt() {
        val expected = 784111777000L // Sun, 06 Nov 1994 08:49:37 GMT
        assertEquals(expected, PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 GMT"))
        assertEquals(expected, PropfindParser.parseHttpDate("Sunday, 06-Nov-94 08:49:37 GMT"))
        assertEquals(expected, PropfindParser.parseHttpDate("Sun Nov  6 08:49:37 1994"))
        assertNull(PropfindParser.parseHttpDate("Sun, 06 Nov 1994 08:49:37 GMT trailing"))
    }

    @Test
    fun multiStatusOutcomeParsesResponseAndPropstatFailures() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/ok%20file.txt</d:href><d:status>HTTP/1.1 204 No Content</d:status></d:response>
              <d:response><d:href>/dav/locked.txt</d:href><d:status>HTTP/1.1 423 Locked</d:status></d:response>
              <d:response><d:href>/dav/denied.txt</d:href>
                <d:propstat><d:prop/><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>
              </d:response>
              <d:response><d:href>/dav/mixed.txt</d:href>
                <d:propstat><d:prop/><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
                <d:propstat><d:prop/><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val outcome = PropfindParser.parseMultiStatusOutcome(xml)!!
        assertEquals(4, outcome.responseCount)
        assertEquals(2, outcome.successCount) // 204 + mixed 200/404
        assertEquals(2, outcome.failures.size)
        assertEquals("/dav/locked.txt", outcome.failures[0].href)
        assertEquals(423, outcome.failures[0].status)
        assertEquals("Locked", outcome.failures[0].reason)
        assertEquals("/dav/denied.txt", outcome.failures[1].href)
        assertEquals(403, outcome.failures[1].status)
        assertNull(PropfindParser.parseMultiStatusOutcome("<html>nope</html>"))
        assertNull(PropfindParser.parseMultiStatusOutcome("<d:multistatus"))
        assertEquals(0, PropfindParser.parseMultiStatusOutcome("<d:multistatus xmlns:d=\"DAV:\"/>")!!.responseCount)
    }

    @Test
    fun rootCapabilityPropsExtractSelfEntryReportsAndQuota() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/child/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
              <d:response><d:href>/dav/root/</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype><d:collection/></d:resourcetype>
                  <d:getetag>W/"root"</d:getetag>
                  <d:supported-report-set>
                    <d:supported-report><d:report><d:sync-collection/></d:report></d:supported-report>
                    <d:supported-report><d:report><d:expand-property/></d:report></d:supported-report>
                  </d:supported-report-set>
                  <d:quota-available-bytes>1234</d:quota-available-bytes>
                  <d:quota-used-bytes>5678</d:quota-used-bytes>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><d:getcontentlength/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val props = PropfindParser.parseRootCapabilityProps(xml, "/dav/root")!!
        assertEquals("/dav/root/", props.href)
        assertTrue(props.isCollection)
        assertEquals("W/\"root\"", props.etag)
        assertEquals(setOf("sync-collection", "expand-property"), props.supportedReports)
        assertTrue(props.hasQuotaProps)
        assertEquals(1234L, props.quotaAvailableBytes)
        assertEquals(5678L, props.quotaUsedBytes)
        assertFalse(props.hasSupportedLockProp)
        assertTrue(props.supportedLockScopes.isEmpty())
        assertNull(PropfindParser.parseRootCapabilityProps(xml, "/dav/missing"))
        assertNull(PropfindParser.parseRootCapabilityProps("<html/>", null))
    }

    @Test
    fun rootCapabilityPropsParseSupportedLockAndFailSafeMalformedProps() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/root/</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype><d:collection/></d:resourcetype>
                  <d:supportedlock>
                    <d:lockentry>
                      <d:lockscope><d:exclusive/></d:lockscope>
                      <d:locktype><d:write/></d:locktype>
                    </d:lockentry>
                    <d:lockentry>
                      <d:lockscope><d:shared/></d:lockscope>
                      <d:locktype><d:write/></d:locktype>
                    </d:lockentry>
                    <d:lockentry>
                      <d:lockscope><d:exclusive/></d:lockscope>
                    </d:lockentry>
                    <d:lockentry>
                      <d:lockscope><d:unknown/></d:lockscope>
                      <d:locktype><d:write/></d:locktype>
                    </d:lockentry>
                  </d:supportedlock>
                  <d:quota-available-bytes>not-a-number</d:quota-available-bytes>
                  <d:quota-used-bytes>123</d:quota-used-bytes>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><d:supportedlock/></d:prop>
                  <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val props = PropfindParser.parseRootCapabilityProps(xml, "/dav/root")!!
        assertTrue(props.hasSupportedLockProp)
        assertEquals(setOf("exclusive", "shared"), props.supportedLockScopes)
        assertTrue(props.hasQuotaProps)
        assertNull(props.quotaAvailableBytes)
        assertEquals(123L, props.quotaUsedBytes)

        val emptyLock = PropfindParser.parseRootCapabilityProps(
            """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>
                <d:supportedlock/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
            </d:response></d:multistatus>""",
            "/dav",
        )!!
        assertTrue(emptyLock.hasSupportedLockProp)
        assertTrue(emptyLock.supportedLockScopes.isEmpty())

        // Only a 200 propstat contributes supportedlock entries.
        val failedLock = PropfindParser.parseRootCapabilityProps(
            """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><d:supportedlock><d:lockentry>
                <d:lockscope><d:exclusive/></d:lockscope><d:locktype><d:write/></d:locktype>
                </d:lockentry></d:supportedlock></d:prop>
                <d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>
            </d:response></d:multistatus>""",
            "/dav",
        )!!
        assertFalse(failedLock.hasSupportedLockProp)
        assertTrue(failedLock.supportedLockScopes.isEmpty())

        val negativeQuota = PropfindParser.parseRootCapabilityProps(
            """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>
                <d:quota-available-bytes>-5</d:quota-available-bytes>
                <d:quota-used-bytes>-1</d:quota-used-bytes></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
            </d:response></d:multistatus>""",
            "/dav",
        )!!
        assertTrue(negativeQuota.hasQuotaProps)
        assertNull(negativeQuota.quotaAvailableBytes)
        assertNull(negativeQuota.quotaUsedBytes)
    }

    @Test
    fun parsesListingChecksumPropertiesAndIgnoresMalformed() {
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest("hello".toByteArray())
        val shaHex = sha256.joinToString("") { "%02x".format(it) }
        val md5Hex = java.security.MessageDigest.getInstance("MD5")
            .digest("hello".toByteArray()).joinToString("") { "%02x".format(it) }
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/a.txt</d:href><d:propstat><d:prop>
                <d:getcontentlength>5</d:getcontentlength>
                <d:getcontentmd5>$md5Hex</d:getcontentmd5>
                <d:checksum>sha-256=${java.util.Base64.getEncoder().encodeToString(sha256)}</d:checksum>
              </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
              <d:response><d:href>/dav/b.txt</d:href><d:propstat><d:prop>
                <d:getcontentlength>5</d:getcontentlength>
                <d:getcontentmd5>bogus</d:getcontentmd5>
              </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = PropfindParser.parse(xml).associateBy { it.fileName }
        val a = entries.getValue("a.txt")
        assertEquals(com.webdavsync.sync.ChecksumAlgorithm.SHA256, a.checksum!!.algorithm)
        assertEquals(shaHex, a.checksum!!.hexDigest)
        assertFalse(a.checksumMalformed)
        val b = entries.getValue("b.txt")
        assertNull(b.checksum)
        assertTrue(b.checksumMalformed)
    }
}

