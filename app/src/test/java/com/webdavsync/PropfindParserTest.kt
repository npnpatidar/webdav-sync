package com.webdavsync

import com.webdavsync.sync.PropfindParser
import org.junit.Assert.assertEquals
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
            </d:prop></d:propstat>
          </d:response>
          <d:response>
            <d:href>/remote.php/dav/files/me/photos/my%20photo.jpg</d:href>
            <d:propstat><d:prop>
              <d:getcontentlength>12345</d:getcontentlength>
              <d:getlastmodified>Wed, 01 Jan 2025 11:30:00 GMT</d:getlastmodified>
              <d:resourcetype/>
            </d:prop></d:propstat>
          </d:response>
          <d:response>
            <d:href>/remote.php/dav/files/me/photos/a%2Bb.txt</d:href>
            <d:propstat><d:prop>
              <d:getcontentlength>42</d:getcontentlength>
              <d:resourcetype/>
            </d:prop></d:propstat>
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
        assertTrue(entries[1].lastModifiedEpochMs != null)
    }

    @Test
    fun decodesPercentEncodingButKeepsLiteralPlus() {
        val entries = PropfindParser.parse(sample)
        assertEquals("my photo.jpg", entries[1].fileName)
        assertEquals("a+b.txt", entries[2].fileName)
    }

    @Test
    fun parsesHttpDate() {
        // 2025-01-01T11:30:00Z
        assertEquals(1735731000000L, PropfindParser.parseHttpDate("Wed, 01 Jan 2025 11:30:00 GMT"))
        assertEquals(null, PropfindParser.parseHttpDate("not a date"))
    }

    @Test
    fun unescapesXmlEntities() {
        assertEquals("a&b<c>", PropfindParser.unescapeXml("a&amp;b&lt;c&gt;"))
    }

    @Test
    fun emptyOrGarbageXmlYieldsNoEntries() {
        assertEquals(emptyList<Any>(), PropfindParser.parse(""))
        assertEquals(emptyList<Any>(), PropfindParser.parse("<html>nope</html>"))
    }
}
