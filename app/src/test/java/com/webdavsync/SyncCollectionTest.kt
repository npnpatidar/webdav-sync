package com.webdavsync

import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionHttpErrorKind
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionResponse
import com.webdavsync.sync.SyncLevel
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCollectionTest {

    private val root = "/dav/root"
    private val origin = "https://cloud.example.com"
    private val token1 = "http://example.com/ns/sync/1"

    private fun tokenElement(token: String? = token1): String =
        if (token == null) "" else "<D:sync-token>$token</D:sync-token>"

    private fun multistatus(body: String, token: String? = token1): String =
        """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">$body${tokenElement(token)}</D:multistatus>"""

    private fun changed(
        href: String,
        props: String = "<D:resourcetype/><D:getcontentlength>10</D:getcontentlength><D:etag/>",
        extraPropstats: String = "",
    ): String = """<D:response><D:href>$href</D:href><D:propstat><D:prop>$props</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>$extraPropstats</D:response>"""

    private fun fileProps(
        size: String? = "10",
        etag: String = "&quot;abc&quot;",
        extra: String = "",
        lastModified: String = "Wed, 01 Jan 2025 10:00:00 GMT",
    ): String = buildString {
        append("<D:resourcetype/>")
        if (size != null) append("<D:getcontentlength>$size</D:getcontentlength>")
        append("<D:getlastmodified>$lastModified</D:getlastmodified>")
        append("<D:getetag>$etag</D:getetag>")
        append(extra)
    }

    private fun assertFailedClosed(result: SyncCollectionResponse, expected: SyncCollectionErrorCode) {
        assertFalse(result.ok)
        assertTrue(result.requiresFallback)
        assertNotNull(result.error)
        assertEquals(expected, result.error?.code)
        assertNull(result.error?.href)
        val message = result.error?.message.orEmpty()
        assertFalse(message.contains("secret"))
        assertFalse(message.contains(token1))
        assertNull(result.syncToken)
        assertNull(result.nextSyncToken)
        assertFalse(result.syncTokenPresent)
        assertTrue(result.changed.isEmpty())
        assertTrue(result.removed.isEmpty())
        assertFalse(result.truncated)
        assertTrue(result.error!!.message.length <= 256)
    }

    // ---------------------------------------------------------------------
    // Request builder
    // ---------------------------------------------------------------------

    @Test
    fun buildsExactInitialRequestBodyWithAllListingProperties() {
        val body = SyncCollection.buildReportBody(null, SyncLevel.INFINITE)
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<D:sync-collection xmlns:D="DAV:">""" +
                """<D:sync-token/>""" +
                """<D:sync-level>infinite</D:sync-level>""" +
                """<D:prop>""" +
                """<D:resourcetype/><D:getcontentlength/><D:getlastmodified/>""" +
                """<D:getetag/><D:getcontentmd5/><D:checksum/>""" +
                """</D:prop></D:sync-collection>""",
            body,
        )
        assertEquals("<D:sync-token/>", SyncCollection.buildReportBody("", SyncLevel.INFINITE).substringAfter("<D:sync-collection xmlns:D=\"DAV:\">").substringBefore("<D:sync-level>"))
        assertEquals("REPORT", SyncCollection.REPORT_METHOD)
        assertEquals("0", SyncCollection.REPORT_DEPTH)
        assertEquals("application/xml; charset=utf-8", SyncCollection.CONTENT_TYPE)
    }

    @Test
    fun buildsIncrementalLevelOneAndLimitBodyInRfcOrder() {
        val body = SyncCollection.buildReportBody(token1, SyncLevel.ONE, limit = 25)
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<D:sync-collection xmlns:D="DAV:">""" +
                """<D:sync-token>$token1</D:sync-token>""" +
                """<D:sync-level>1</D:sync-level>""" +
                """<D:limit><D:nresults>25</D:nresults></D:limit>""" +
                """<D:prop>""" +
                """<D:resourcetype/><D:getcontentlength/><D:getlastmodified/>""" +
                """<D:getetag/><D:getcontentmd5/><D:checksum/>""" +
                """</D:prop></D:sync-collection>""",
            body,
        )
        val tokenIndex = body.indexOf("<D:sync-token>")
        val levelIndex = body.indexOf("<D:sync-level>")
        val limitIndex = body.indexOf("<D:limit>")
        val propIndex = body.indexOf("<D:prop>")
        assertTrue(tokenIndex in 0 until levelIndex)
        assertTrue(levelIndex < limitIndex)
        assertTrue(limitIndex < propIndex)
        assertFalse(SyncCollection.buildReportBody(token1, SyncLevel.ONE).contains("<D:limit>"))
    }

    @Test
    fun requestBuilderEscapesXmlSpecialCharactersInToken() {
        val token = "http://example.com/sync?a=1&b='x'"
        assertTrue(SyncCollection.isValidSyncToken(token))
        val body = SyncCollection.buildReportBody(token, SyncLevel.INFINITE)
        assertTrue(body.contains("<D:sync-token>http://example.com/sync?a=1&amp;b=&apos;x&apos;</D:sync-token>"))
        assertFalse(body.contains("&b="))
        // A round-trip through XML text decoding recovers the exact opaque token.
        assertEquals(token, unescapeXml(body.substringAfter("<D:sync-token>").substringBefore("</D:sync-token>")))
    }

    private fun unescapeXml(value: String): String =
        com.webdavsync.sync.PropfindParser.unescapeXml(value)

    @Test
    fun requestBuilderRejectsInvalidTokensAndLimits() {
        for (bad in listOf(" ", "not a uri", "relative/token", "http://x/t#frag", "<tok>", "http://x/%ZZ", "x".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS + 1))) {
            assertThrows(IllegalArgumentException::class.java) {
                SyncCollection.buildReportBody(bad, SyncLevel.ONE)
            }
        }
        for (badLimit in listOf(0, -1, SyncCollection.MAX_LIMIT_RESULTS + 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                SyncCollection.buildReportBody(null, SyncLevel.ONE, badLimit)
            }
        }
        assertTrue(SyncCollection.buildReportBody(null, SyncLevel.ONE, 1).contains("<D:nresults>1</D:nresults>"))
        assertTrue(SyncCollection.buildReportBody(null, SyncLevel.ONE, SyncCollection.MAX_LIMIT_RESULTS).contains("<D:nresults>${SyncCollection.MAX_LIMIT_RESULTS}</D:nresults>"))
    }

    @Test
    fun syncLevelHelperUsesInfiniteForRecursiveAndOneOtherwise() {
        assertEquals(SyncLevel.INFINITE, SyncCollection.syncLevelFor(true))
        assertEquals(SyncLevel.ONE, SyncCollection.syncLevelFor(false))
        assertEquals("1", SyncLevel.ONE.value)
        assertEquals("infinite", SyncLevel.INFINITE.value)
        assertEquals(SyncLevel.INFINITE, SyncLevel.fromValue("infinite"))
        assertEquals(SyncLevel.ONE, SyncLevel.fromValue("1"))
        assertNull(SyncLevel.fromValue("0"))
    }

    // ---------------------------------------------------------------------
    // Token validation
    // ---------------------------------------------------------------------

    @Test
    fun validatesBoundedAbsoluteUriSyncTokens() {
        for (valid in listOf(
            "http://example.com/ns/sync/1234",
            "https://dav.example.com/sync?token=abc&x=1",
            "urn:uuid:9b2f5d0a-1c2b-4d3e-8f9a-0123456789ab",
            "custom+scheme:abc/def",
            "http://example.com/sync/a%20b",
            "a:b",
        )) {
            assertEquals(valid, SyncCollection.validateSyncToken(valid))
            assertTrue(SyncCollection.isValidSyncToken(valid))
        }
        for (bad in listOf(
            "",
            " ",
            " http://x",
            "http://x/a b",
            "http://x/a\tb",
            "http://x/a\nb",
            "http://x/a\u0000b",
            "http://x/a\u007Fb",
            "http://x/a#frag",
            "http://x/<a>",
            "http://x/%",
            "http://x/%2",
            "http://x/%ZZ",
            "relative",
            ":noscheme",
            "1http://x",
            "x".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS + 1),
        )) {
            assertFalse("expected invalid token: ${bad.take(30)}", SyncCollection.isValidSyncToken(bad))
            assertThrows(IllegalArgumentException::class.java) { SyncCollection.validateSyncToken(bad) }
        }
        val max = "h:" + "a".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS - 2)
        assertEquals(SyncCollection.MAX_SYNC_TOKEN_CHARS, max.length)
        assertTrue(SyncCollection.isValidSyncToken(max))
    }

    @Test
    fun tokenEqualityIsExactAndHandlesNulls() {
        assertTrue(SyncCollection.syncTokensEqual(token1, token1))
        assertTrue(SyncCollection.syncTokensEqual(null, null))
        assertFalse(SyncCollection.syncTokensEqual(token1, token1 + " "))
        assertFalse(SyncCollection.syncTokensEqual(token1, null))
        assertFalse(SyncCollection.syncTokensEqual(null, token1))
        assertFalse(SyncCollection.syncTokensEqual("http://x/a%20b", "http://x/a b"))
        // Invalid inputs are never considered equal, even when byte-identical.
        assertFalse(SyncCollection.syncTokensEqual("not-valid", "not-valid"))
        assertFalse(SyncCollection.syncTokensEqual(" http://x/a", " http://x/a"))
        // Unpaired surrogates must not collide through UTF-8 replacement.
        assertFalse(SyncCollection.syncTokensEqual("http://x/\uD800", "http://x/\uDC00"))
        assertFalse(SyncCollection.syncTokensEqual("http://x/\uD800", "http://x/\uD800"))
    }

    // ---------------------------------------------------------------------
    // Parser: happy paths / supported RFC shapes
    // ---------------------------------------------------------------------

    @Test
    fun parsesInitialSyncWithoutSelfCollectionEntryAndAllProps() {
        val xml = multistatus(
            changed(
                "/dav/root/subdir/",
                props = "<D:resourcetype><D:collection/></D:resourcetype><D:getetag>&quot;dir1&quot;</D:getetag>",
            ) +
                changed(
                    "/dav/root/my%20photo.jpg",
                    props = fileProps(
                        size = "12345",
                        etag = "&quot;abc&quot;",
                        extra = "<D:getcontentmd5>YWJjZGVmZ2hpamtsbW5vcA==</D:getcontentmd5>",
                    ),
                ),
        )
        val result = SyncCollection.parse(xml, root, initialSync = true)
        assertNull(result.error)
        assertTrue(result.ok)
        assertTrue(result.complete)
        assertTrue(result.syncTokenPresent)
        assertEquals(token1, result.syncToken)
        assertEquals(token1, result.nextSyncToken)
        assertFalse(result.truncated)
        assertEquals(2, result.changed.size)
        assertTrue(result.removed.isEmpty())

        val dir = result.changed[0]
        assertEquals("subdir", dir.relativePath)
        assertEquals("/dav/root/subdir/", dir.href)
        assertTrue(dir.isCollection)
        assertTrue(dir.isDirectory)
        assertEquals("subdir", dir.fileName)
        assertEquals(-1L, dir.size)

        val photo = result.changed[1]
        assertEquals("my photo.jpg", photo.relativePath)
        assertEquals("my photo.jpg", photo.fileName)
        assertEquals(12345L, photo.size)
        assertEquals("\"abc\"", photo.etag)
        assertEquals(1735725600000L, photo.lastModifiedEpochMs) // 2025-01-01T10:00:00Z
        assertEquals("Wed, 01 Jan 2025 10:00:00 GMT", photo.lastModifiedRaw)
        assertEquals(ChecksumAlgorithm.MD5, photo.checksum?.algorithm)
        assertFalse(photo.checksumMalformed)
    }

    @Test
    fun parsesIncrementalChangesAnd404RemovedMemberWithoutPropstat() {
        val xml = multistatus(
            changed("/dav/root/changed.txt", props = fileProps()) +
                """<D:response><D:href>/dav/root/gone.txt</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""" +
                """<D:response><D:href>/dav/root/removed-dir/</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals(1, result.changed.size)
        assertEquals(2, result.removed.size)
        assertEquals("gone.txt", result.removed[0].relativePath)
        assertEquals("/dav/root/gone.txt", result.removed[0].href)
        assertEquals("removed-dir", result.removed[1].relativePath)
        // Removed collection is reported only; descendants are never synthesised.
        assertTrue(result.removed.none { it.relativePath.startsWith("removed-dir/") })
    }

    @Test
    fun parsesMixed200And404PropstatsUsingOnly200Values() {
        val xml = multistatus(
            """<D:response><D:href>/dav/root/mix.bin</D:href>
                <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>999</D:getcontentlength><D:getetag>&quot;wrong&quot;</D:getetag></D:prop>
                    <D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
                <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>4321</D:getcontentlength><D:getetag>&quot;right&quot;</D:getetag></D:prop>
                    <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            </D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        val entry = result.changed.single()
        assertEquals(4321L, entry.size)
        assertEquals("\"right\"", entry.etag)
        assertFalse(entry.isCollection)
    }

    @Test
    fun propstat404AloneYieldsChangedEntryWithUnknownPropsFlag() {
        val xml = multistatus(
            """<D:response><D:href>/dav/root/x</D:href>
                <D:propstat><D:prop><D:resourcetype/><D:getetag/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
            </D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertTrue(result.complete)
        assertTrue(result.removed.isEmpty())
        val entry = result.changed.single()
        assertEquals("x", entry.relativePath)
        assertTrue(entry.propsUnavailable)
        assertEquals(-1L, entry.size)
        assertNull(entry.etag)
        assertNull(entry.lastModifiedEpochMs)
        assertNull(entry.checksum)
        assertFalse(entry.isCollection)
        assertFalse(entry.checksumMalformed)
        assertEquals(token1, result.nextSyncToken)

        val selfOnly404 = multistatus(
            """<D:response><D:href>/dav/root/</D:href>
                <D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
            </D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(selfOnly404, root), SyncCollectionErrorCode.INVALID_SELF_ENTRY)
    }

    @Test
    fun parsesChecksumVariantsAndMalformedChecksumFlag() {
        val xml = multistatus(
            changed(
                "/dav/root/ok.bin",
                props = fileProps(
                    extra = "<D:getcontentmd5>5d41402abc4b2a76b9719d911017c592</D:getcontentmd5>" +
                        "<D:digest>md5=5d41402abc4b2a76b9719d911017c592, sha-256=3d5f0f0e0a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5</D:digest>",
                ),
            ) +
                changed("/dav/root/bad.bin", props = fileProps(extra = "<D:checksum>not-a-checksum</D:checksum>")),
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        val ok = result.changed[0]
        assertEquals(ChecksumAlgorithm.SHA256, ok.checksum?.algorithm)
        assertFalse(ok.checksumMalformed)
        val bad = result.changed[1]
        assertNull(bad.checksum)
        assertTrue(bad.checksumMalformed)
    }

    @Test
    fun parsesSelfCollectionEntryOnlyWhenClearlyCollectionAndNeverAsFile() {
        val withSelf = multistatus(
            changed("/dav/root/", props = "<D:resourcetype><D:collection/></D:resourcetype><D:getetag>&quot;r&quot;</D:getetag>") +
                changed("/dav/root/a.txt", props = fileProps()),
        )
        val ignored = SyncCollection.parse(withSelf, root)
        assertTrue(ignored.ok)
        assertEquals(listOf("a.txt"), ignored.changed.map { it.relativePath })

        val selfFile = multistatus(changed("/dav/root/", props = "<D:resourcetype/>"))
        val fileResult = SyncCollection.parse(selfFile, root)
        assertFailedClosed(fileResult, SyncCollectionErrorCode.INVALID_SELF_ENTRY)

        val selfRemoved = multistatus("""<D:response><D:href>/dav/root/</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""")
        assertFailedClosed(SyncCollection.parse(selfRemoved, root), SyncCollectionErrorCode.INVALID_SELF_ENTRY)
    }

    @Test
    fun acceptsSameOriginAbsoluteHrefsLikeRfcExamplesAndRejectsOtherHosts() {
        val xml = multistatus(
            changed("https://cloud.example.com/dav/root/test.doc", props = fileProps()) +
                changed("https://cloud.example.com:443/dav/root/vcard.vcf", props = fileProps()),
        )
        val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
        assertTrue(result.ok)
        assertEquals(listOf("test.doc", "vcard.vcf"), result.changed.map { it.relativePath })

        val otherHost = multistatus(changed("https://evil.example.net/dav/root/a.txt", props = fileProps()))
        val rejected = SyncCollection.parse(otherHost, root, expectedOrigin = origin)
        assertFailedClosed(rejected, SyncCollectionErrorCode.OUT_OF_ROOT_HREF)

        val otherScheme = multistatus(changed("http://cloud.example.com/dav/root/a.txt", props = fileProps()))
        assertFailedClosed(SyncCollection.parse(otherScheme, root, expectedOrigin = origin), SyncCollectionErrorCode.OUT_OF_ROOT_HREF)

        val noOrigin = multistatus(changed("https://cloud.example.com/dav/root/a.txt", props = fileProps()))
        assertFailedClosed(SyncCollection.parse(noOrigin, root), SyncCollectionErrorCode.INVALID_HREF)
    }

    @Test
    fun parsesDefaultNamespaceAndArbitraryPrefixesStrictly() {
        val defaultNs = """<?xml version="1.0"?><multistatus xmlns="DAV:">
            <response><href>/dav/root/a%20b.txt</href><propstat><prop>
              <resourcetype/><getcontentlength>7</getcontentlength><getetag>"e1"</getetag>
            </prop><status>HTTP/1.1 200 OK</status></propstat></response>
            <sync-token>$token1</sync-token></multistatus>"""
        val result = SyncCollection.parse(defaultNs, root)
        assertTrue(result.ok)
        assertEquals("a b.txt", result.changed.single().relativePath)
        assertEquals(7L, result.changed.single().size)

        val customPrefix = defaultNs.replace("<multistatus xmlns=\"DAV:\">", "<w:multistatus xmlns:w=\"DAV:\">")
            .replace("<response>", "<w:response>").replace("</response>", "</w:response>")
            .replace("<href>", "<w:href>").replace("</href>", "</w:href>")
            .replace("<propstat>", "<w:propstat>").replace("</propstat>", "</w:propstat>")
            .replace("<prop>", "<w:prop>").replace("</prop>", "</w:prop>")
            .replace("<resourcetype/>", "<w:resourcetype/>")
            .replace("<getcontentlength>", "<w:getcontentlength>").replace("</getcontentlength>", "</w:getcontentlength>")
            .replace("<getetag>", "<w:getetag>").replace("</getetag>", "</w:getetag>")
            .replace("<status>", "<w:status>").replace("</status>", "</w:status>")
            .replace("<sync-token>", "<w:sync-token>").replace("</sync-token>", "</w:sync-token>")
            .replace("</multistatus>", "</w:multistatus>")
        assertTrue(SyncCollection.parse(customPrefix, root).ok)

        val wrongRootNs = defaultNs.replace("xmlns=\"DAV:\"", "xmlns=\"urn:not-dav\"")
        assertFailedClosed(SyncCollection.parse(wrongRootNs, root), SyncCollectionErrorCode.WRONG_ROOT)

        val wrongTokenNs = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil">
            <X:sync-token>http://example.com/sync/1</X:sync-token>
            <X:response><X:href>/dav/root/a</X:href></X:response></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(wrongTokenNs, root), SyncCollectionErrorCode.WRONG_NAMESPACE)
        val wrongToken = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil"><X:sync-token>http://example.com/sync/1</X:sync-token></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(wrongToken, root), SyncCollectionErrorCode.WRONG_NAMESPACE)

        val wrongResponseOnly = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil">
            <D:sync-token>$token1</D:sync-token>
            <X:response><X:href>/dav/root/a</X:href></X:response></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(wrongResponseOnly, root), SyncCollectionErrorCode.WRONG_NAMESPACE)

        val wrongResponseMixed = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil">
            <D:sync-token>$token1</D:sync-token>
            ${changed("/dav/root/ok", props = fileProps())}
            <X:response><X:href>/dav/root/a</X:href></X:response></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(wrongResponseMixed, root), SyncCollectionErrorCode.WRONG_NAMESPACE)

        val wrongPropNs = multistatus(
            """<D:response><D:href>/dav/root/a</D:href><X:propstat xmlns:X="urn:evil"><X:prop><X:resourcetype/></X:prop><X:status>HTTP/1.1 200 OK</X:status></X:propstat></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(wrongPropNs, root), SyncCollectionErrorCode.MALFORMED_PROPSTAT)

        val unbound = """<X:multistatus><X:response/></X:multistatus>"""
        assertNotNull(SyncCollection.parse(unbound, root).error)
    }

    @Test
    fun handlesCommentsCdataAndSafeBuiltInOrNumericEntities() {
        val xml = """<?xml version="1.0"?><!-- top comment -->
            <D:multistatus xmlns:D="DAV:">
              <!-- response comment -->
              <D:response><D:href><![CDATA[/dav/root/a&b.txt]]></D:href>
                <D:propstat><D:prop>
                  <D:resourcetype/>
                  <D:getetag>&quot;e&#49;&quot;</D:getetag>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
              <D:sync-token>$token1</D:sync-token>
            </D:multistatus>"""
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.error == null)
        assertEquals("a&b.txt", result.changed.single().relativePath)
        assertEquals("\"e1\"", result.changed.single().etag)
    }

    @Test
    fun rejectsDoctypeEntityDeclarationsAndUnknownOrInvalidEntities() {
        val doctype = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY x "boom">]><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(doctype, root), SyncCollectionErrorCode.UNSUPPORTED_DECLARATION)

        val entityDecl = """<?xml version="1.0"?><!ENTITY x "boom"><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(entityDecl, root), SyncCollectionErrorCode.UNSUPPORTED_DECLARATION)

        val unknownEntity = multistatus(changed("/dav/root/a&xxe;.txt", props = fileProps()))
        assertFailedClosed(SyncCollection.parse(unknownEntity, root), SyncCollectionErrorCode.UNSUPPORTED_ENTITY)

        val invalidNumeric = multistatus(changed("/dav/root/a&#0;.txt", props = fileProps()))
        assertFailedClosed(SyncCollection.parse(invalidNumeric, root), SyncCollectionErrorCode.MALFORMED_XML)

        val bareAmp = multistatus(changed("/dav/root/a&b.txt", props = fileProps()))
        assertFailedClosed(SyncCollection.parse(bareAmp, root), SyncCollectionErrorCode.MALFORMED_XML)
    }

    // ---------------------------------------------------------------------
    // Parser: child traversal errors, truncation, sync-token presence
    // ---------------------------------------------------------------------

    @Test
    fun detectsInfiniteChildCollection403TraversalErrorsForFallback() {
        val xml = multistatus(
            changed("/dav/root/collection1/", props = "<D:resourcetype><D:collection/></D:resourcetype>") +
                """<D:response><D:href>/dav/root/shared/</D:href>
                    <D:status>HTTP/1.1 403 Forbidden</D:status>
                    <D:error><D:sync-traversal-supported/></D:error></D:response>""" +
                """<D:response><D:href>/dav/root/other/</D:href>
                    <D:status>HTTP/1.1 403 Forbidden</D:status>
                    <D:error><D:supported-report/></D:error></D:response>""" +
                """<D:response><D:href>/dav/root/gone.txt</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertEquals(2, result.unsupportedTraversal.size)
        assertTrue(result.unsupportedTraversal.isNotEmpty())
        assertEquals(setOf("sync-traversal-supported"), result.unsupportedTraversal[0].errorElements)
        assertEquals(setOf("supported-report"), result.unsupportedTraversal[1].errorElements)
        assertEquals("shared", result.unsupportedTraversal[0].relativePath)
        assertEquals(403, result.unsupportedTraversal[0].status)
        assertTrue(result.requiresFallback)
        assertFalse(result.ok)
        assertFalse(result.complete)
        assertNull(result.error)
        assertNull(result.syncToken)
        assertNull(result.nextSyncToken)
        assertFalse(result.syncTokenPresent)
        assertFalse(result.truncated)
        assertTrue(result.changed.isEmpty())
        assertTrue(result.removed.isEmpty())
    }

    @Test
    fun forbidden403WithoutTraversalErrorOrWithPropstatIsRejected() {
        val generic403 = multistatus(
            """<D:response><D:href>/dav/root/secret</D:href><D:status>HTTP/1.1 403 Forbidden</D:status></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(generic403, root), SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS)

        val wrongNs403 = multistatus(
            """<D:response><D:href>/dav/root/shared/</D:href><D:status>HTTP/1.1 403 Forbidden</D:status><D:error><X:supported-report xmlns:X="urn:evil"/></D:error></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(wrongNs403, root), SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS)

        val propstat403 = multistatus(
            """<D:response><D:href>/dav/root/shared/</D:href><D:status>HTTP/1.1 403 Forbidden</D:status><D:error><D:supported-report/></D:error><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(propstat403, root), SyncCollectionErrorCode.AMBIGUOUS_RESPONSE)
    }

    @Test
    fun detectsServerTruncationViaRequestUri507MarkerAndPartialToken() {
        val xml = multistatus(
            changed("/dav/root/test.doc", props = fileProps()) +
                """<D:response><D:href>/dav/root/</D:href>
                    <D:status>HTTP/1.1 507 Insufficient Storage</D:status>
                    <D:error><D:number-of-matches-within-limits/></D:error></D:response>""",
            token = "http://example.com/ns/sync/1233",
        )
        val result = SyncCollection.parse(xml, root)
        assertNull(result.error)
        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertFalse(result.complete)
        assertTrue(result.requiresFallback.not())
        assertEquals(1, result.changed.size)
        assertEquals("http://example.com/ns/sync/1233", result.syncToken)
        assertEquals("http://example.com/ns/sync/1233", result.nextSyncToken)
    }

    @Test
    fun rejects507MarkerForNonRequestUriAndAmbiguous507Propstat() {
        val other = multistatus(
            """<D:response><D:href>/dav/root/child/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(other, root), SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS)

        val ambiguous = multistatus(
            """<D:response><D:href>/dav/root/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(ambiguous, root), SyncCollectionErrorCode.AMBIGUOUS_RESPONSE)
    }

    @Test
    fun handlesAbsoluteRequestUriTruncationMarker() {
        val xml = multistatus(
            """<D:response><D:href>$origin/dav/root/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>""",
        )
        val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
        assertTrue(result.truncated)
        assertTrue(result.ok)
        assertFalse(result.complete)
        assertEquals(token1, result.nextSyncToken)
    }

    @Test
    fun requiresExactlyOneValidMultistatusSyncToken() {
        val noToken = multistatus(changed("/dav/root/a", props = fileProps()), token = null)
        val missing = SyncCollection.parse(noToken, root)
        assertFailedClosed(missing, SyncCollectionErrorCode.MISSING_SYNC_TOKEN)

        val duplicate = """<D:multistatus xmlns:D="DAV:">
            <D:sync-token>$token1</D:sync-token><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(duplicate, root), SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN)

        for (bad in listOf("", "not-a-uri", "http://x/a b", "http://x/a&#9;b", "http://x/a#f", "http://x/%ZZ", "&lt;tok&gt;", " $token1", "$token1 ", "$token1\n")) {
            val xml = multistatus(changed("/dav/root/a", props = fileProps()), token = bad)
            val r = SyncCollection.parse(xml, root)
            assertFailedClosed(r, SyncCollectionErrorCode.INVALID_SYNC_TOKEN)
        }
        val tooLong = multistatus("", token = "h:" + "a".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS))
        assertFailedClosed(SyncCollection.parse(tooLong, root), SyncCollectionErrorCode.INVALID_SYNC_TOKEN)

        val tokenChild = """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1<D:x/></D:sync-token></D:multistatus>"""
        assertFailedClosed(SyncCollection.parse(tokenChild, root), SyncCollectionErrorCode.INVALID_SYNC_TOKEN)
    }

    @Test
    fun acceptsXmlEscapedAmpersandTokenInResponse() {
        val xml = multistatus(
            changed("/dav/root/a", props = fileProps()),
            token = "http://example.com/sync?a=1&amp;b=2",
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals("http://example.com/sync?a=1&b=2", result.syncToken)
        assertTrue(SyncCollection.isValidSyncToken(result.syncToken!!))
    }

    // ---------------------------------------------------------------------
    // Parser: duplicates, malformed responses/propstats/statuses
    // ---------------------------------------------------------------------

    @Test
    fun rejectsDuplicateMemberUrlsIncludingEncodingAndTrailingSlashAliases() {
        val duplicates = listOf(
            multistatus(changed("/dav/root/a", props = fileProps()) + changed("/dav/root/a", props = fileProps())),
            multistatus(changed("/dav/root/a", props = fileProps()) + changed("/dav/root/%61", props = fileProps())),
            multistatus(changed("/dav/root/dir/", props = "<D:resourcetype><D:collection/></D:resourcetype>") + changed("/dav/root/dir", props = "<D:resourcetype><D:collection/></D:resourcetype>")),
            multistatus(changed("/dav/root/dir/", props = "<D:resourcetype><D:collection/></D:resourcetype>") + changed("/dav/root/dir", props = fileProps())),
            multistatus(changed("/dav/root/a", props = fileProps()) + """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""),
            multistatus(
                changed("/dav/root/a", props = fileProps()) +
                    changed("https://cloud.example.com/dav/root/a", props = fileProps()),
            ),
        )
        for (xml in duplicates) {
            val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
            assertFailedClosed(result, SyncCollectionErrorCode.DUPLICATE_HREF)
        }
    }

    @Test
    fun rejectsMalformedPropstatAndStatusShapes() {
        val cases = listOf(
            """<D:response><D:href>/dav/root/a</D:href></D:response>""" to SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 200 OK</D:status></D:response>""" to SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 500 Boom</D:status></D:response>""" to SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/></D:prop></D:propstat></D:response>""" to SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>not-a-status</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.MALFORMED_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 500 Boom</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:getetag/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.MISSING_RESOURCETYPE,
            """<D:response><D:href>/dav/root/a</D:href><D:propstat><D:prop><D:resourcetype/><D:getetag><D:x/></D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.MALFORMED_PROPERTY,
            """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 404 Not Found</D:status><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""" to SyncCollectionErrorCode.MALFORMED_STATUS,
            """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 200 OK</D:status><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" to SyncCollectionErrorCode.AMBIGUOUS_RESPONSE,
        )
        for ((body, expected) in cases) {
            val result = SyncCollection.parse(multistatus(body), root)
            assertFailedClosed(result, expected)
        }
    }

    @Test
    fun rejectsMissingOrMultipleOrNonTextHrefs() {
        assertFailedClosed(
            SyncCollection.parse(multistatus("""<D:response><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""), root),
            SyncCollectionErrorCode.MISSING_HREF,
        )
        assertFailedClosed(
            SyncCollection.parse(multistatus("""<D:response><D:href>/dav/root/a</D:href><D:href>/dav/root/b</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""), root),
            SyncCollectionErrorCode.MULTIPLE_HREFS,
        )
        assertFailedClosed(
            SyncCollection.parse(multistatus("""<D:response><D:href><D:x/></D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""), root),
            SyncCollectionErrorCode.INVALID_HREF,
        )
        assertFailedClosed(
            SyncCollection.parse(multistatus("""<D:response><D:href/></D:response>"""), root),
            SyncCollectionErrorCode.MISSING_HREF,
        )
        assertFailedClosed(
            SyncCollection.parse(multistatus("""<D:response><D:href></D:href></D:response>"""), root),
            SyncCollectionErrorCode.MISSING_HREF,
        )
    }

    @Test
    fun malformedXmlHtmlAndTruncatedDocumentsFailClosed() {
        val inputs = listOf(
            "",
            "   ",
            "<html><body>login</body></html>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:wrong>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:multistatus><x/>",
            "<D:multistatus xmlns:D=\"DAV:\"><!-- unterminated",
            "<D:multistatus xmlns:D=\"DAV:\"><![CDATA[unterminated",
            "<D:multistatus xmlns:D=\"DAV:\"><?unterminated",
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:multistatus extra>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:multistatus",
            "text before <D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:multistatus>",
        )
        for (xml in inputs) {
            val result = SyncCollection.parse(xml, root)
            assertNotNull("expected failure for ${xml.take(40)}", result.error)
            assertFalse(result.ok)
            assertTrue(result.requiresFallback)
            assertFalse(result.syncTokenPresent)
            assertNull(result.syncToken)
            assertNull(result.nextSyncToken)
            assertNull(result.error?.href)
            assertTrue(result.changed.isEmpty())
            assertTrue(result.removed.isEmpty())
        }
    }

    @Test
    fun malformedHrefsTraversalAndOutOfRootAreRejected() {
        val badHrefs = listOf(
            "/dav/root/../secret" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/./a" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/%2e%2e/secret" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a/../../secret" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/%2E" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/%2E%2E/x" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/%2e/a" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%3Fq=1" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%23frag" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a?x=1" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a#frag" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/ /a" to SyncCollectionErrorCode.INVALID_HREF,
            " /dav/root/a" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a " to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/\n/a" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/other/a" to SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
            "/dav/root2/a" to SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
            "/dav/root/a%2Fb" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%2fb" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%5Cb" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%00b" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a\\b" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%01b" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a b" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%ZZ" to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/%C3%28" to SyncCollectionErrorCode.INVALID_HREF,
            "relative/a.txt" to SyncCollectionErrorCode.INVALID_HREF,
            "//evil.example.com/dav/root/a" to SyncCollectionErrorCode.INVALID_HREF,
            "ftp://cloud.example.com/dav/root/a" to SyncCollectionErrorCode.INVALID_HREF,
            "https://user@cloud.example.com/dav/root/a" to SyncCollectionErrorCode.INVALID_HREF,
            "https://evil.example.com/dav/root/a" to SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
            "/dav/root/" + "a".repeat(SyncCollection.MAX_HREF_CHARS) to SyncCollectionErrorCode.INVALID_HREF,
            "/dav/root/a%2" to SyncCollectionErrorCode.INVALID_HREF,
        )
        for ((href, expected) in badHrefs) {
            val xml = multistatus(
                """<D:response><D:href>$href</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
            )
            val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
            assertFailedClosed(result, expected)
        }
    }

    @Test
    fun normalisesRootTrailingSlashAndSupportsRootCollectionPaths() {
        val result = SyncCollection.parse(
            multistatus(changed("/a%20b.txt", props = fileProps())),
            "/",
        )
        assertTrue(result.ok)
        assertEquals("a b.txt", result.changed.single().relativePath)
        assertEquals("/a b.txt", result.changed.single().href)

        assertFailedClosed(SyncCollection.parse(multistatus(""), "relative"), SyncCollectionErrorCode.INVALID_REQUEST_PATH)
        assertFailedClosed(SyncCollection.parse(multistatus(""), "/dav/../x"), SyncCollectionErrorCode.INVALID_REQUEST_PATH)
        assertFailedClosed(SyncCollection.parse(multistatus(""), "/dav//x"), SyncCollectionErrorCode.INVALID_REQUEST_PATH)
        assertFailedClosed(SyncCollection.parse(multistatus(""), root, expectedOrigin = "https://h/path"), SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN)
        assertFailedClosed(SyncCollection.parse(multistatus(""), root, expectedOrigin = "not a uri"), SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN)
    }

    @Test
    fun singleDecodesPercentEncodedHrefsWithoutDoubleDecoding() {
        val xml = multistatus(
            changed("/dav/root/a%252e%252e/b", props = fileProps()) +
                changed("/dav/root/a%2Eb.txt", props = fileProps()) +
                changed("/dav/root/a%252Fb", props = fileProps()),
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals(
            listOf("a%2e%2e/b", "a.b.txt", "a%2Fb"),
            result.changed.map { it.relativePath },
        )
        // Single decode must not collapse the literal %2e%2e segment to "..".
        assertTrue(result.changed.none { it.relativePath.split('/').any { p -> p == ".." } })
    }

    @Test
    fun rejectsPaddedAndEmptyHrefsButAcceptsEncodedWhitespace() {
        val encodedSpace = SyncCollection.parse(
            multistatus(changed("/dav/root/a%20b", props = fileProps())),
            root,
        )
        assertTrue(encodedSpace.ok)
        assertEquals("a b", encodedSpace.changed.single().relativePath)

        for (href in listOf(" /dav/root/a", "/dav/root/a ", "\t/dav/root/a", "/dav/root/a\n")) {
            assertFailedClosed(
                SyncCollection.parse(multistatus(changed(href, props = fileProps())), root),
                SyncCollectionErrorCode.INVALID_HREF,
            )
        }
        for (href in listOf("", "   ", "\t\n")) {
            assertFailedClosed(
                SyncCollection.parse(
                    multistatus("""<D:response><D:href>$href</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""),
                    root,
                ),
                SyncCollectionErrorCode.MISSING_HREF,
            )
        }
    }

    @Test
    fun rejectsContradictoryAncestorDescendantDeltaTrees() {
        val collectionProps = "<D:resourcetype><D:collection/></D:resourcetype>"
        fun removed(href: String) =
            """<D:response><D:href>$href</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""
        val contradictions = listOf(
            // Removed collection + changed descendant.
            multistatus(removed("/dav/root/dir/") + changed("/dav/root/dir/a.txt", props = fileProps())),
            // Removed collection + removed descendant.
            multistatus(removed("/dav/root/dir/") + removed("/dav/root/dir/sub/a.txt")),
            // Removed child + changed parent collection.
            multistatus(changed("/dav/root/dir/", props = collectionProps) + removed("/dav/root/dir/a.txt")),
            // Changed file (non-collection) + changed descendant (including distant).
            multistatus(changed("/dav/root/file", props = fileProps()) + changed("/dav/root/file/deep/a.txt", props = fileProps())),
            // Changed file + removed descendant.
            multistatus(changed("/dav/root/file", props = fileProps()) + removed("/dav/root/file/child")),
            // Removed file + changed parent file-like entry.
            multistatus(changed("/dav/root/parent", props = fileProps()) + removed("/dav/root/parent/child")),
            // Trailing/encoded canonical aliases still conflict in hierarchy.
            multistatus(changed("/dav/root/file", props = fileProps()) + changed("/dav/root/%66ile/child", props = fileProps())),
        )
        for (xml in contradictions) {
            assertFailedClosed(SyncCollection.parse(xml, root), SyncCollectionErrorCode.CONTRADICTORY_HREF)
        }
    }

    @Test
    fun allowsChangedCollectionWithChangedDescendantsAndUnrelatedRemovals() {
        val collectionProps = "<D:resourcetype><D:collection/></D:resourcetype>"
        val xml = multistatus(
            changed("/dav/root/dir/", props = collectionProps) +
                changed("/dav/root/dir/a.txt", props = fileProps()) +
                changed("/dav/root/dir/sub/", props = collectionProps) +
                changed("/dav/root/dir/sub/b.txt", props = fileProps()) +
                changed("/dav/root/other.txt", props = fileProps()) +
                """<D:response><D:href>/dav/root/old.txt</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""" +
                """<D:response><D:href>/dav/root/old-dir/</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertTrue(result.complete)
        assertEquals(
            listOf("dir", "dir/a.txt", "dir/sub", "dir/sub/b.txt", "other.txt"),
            result.changed.map { it.relativePath },
        )
        assertEquals(listOf("old.txt", "old-dir"), result.removed.map { it.relativePath })
        // Removed directory is never expanded into inferred descendants.
        assertTrue(result.removed.none { it.relativePath.startsWith("old-dir/") })
    }

    @Test
    fun initialSyncContextRejectsRemovedEntriesAndAllowsTokenOnlyResponse() {
        val tokenOnly = """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        for (initial in listOf(true, false)) {
            val r = SyncCollection.parse(tokenOnly, root, initialSync = initial)
            assertTrue(r.ok)
            assertTrue(r.complete)
            assertTrue(r.changed.isEmpty())
            assertTrue(r.removed.isEmpty())
            assertEquals(token1, r.syncToken)
            assertEquals(token1, r.nextSyncToken)
        }
        val withChangedAndRemoved = multistatus(
            changed("/dav/root/a.txt", props = fileProps()) +
                """<D:response><D:href>/dav/root/gone.txt</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""",
        )
        val incremental = SyncCollection.parse(withChangedAndRemoved, root, initialSync = false)
        assertTrue(incremental.ok)
        assertEquals(1, incremental.changed.size)
        assertEquals(1, incremental.removed.size)
        assertFailedClosed(
            SyncCollection.parse(withChangedAndRemoved, root, initialSync = true),
            SyncCollectionErrorCode.INITIAL_SYNC_REMOVED_ENTRY,
        )
        val changedOnly = multistatus(changed("/dav/root/a.txt", props = fileProps()))
        assertTrue(SyncCollection.parse(changedOnly, root, initialSync = true).ok)
    }

    @Test
    fun rejectsInvalidXmlCommentsProcessingInstructionsCdataEndDeclarationsAndDuplicateAttrs() {
        val bad = listOf(
            """<D:multistatus xmlns:D="DAV:"><!-- bad -- comment --><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><!-- bad ---><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<?pi data?><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><?pi data?><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token>]]></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token><D:getetag>x]]>y</D:getetag></D:multistatus>""",
            """  <?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<?xml version="1.0"?><?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus><?xml version="1.0"?>""",
            """<D:multistatus xmlns:D="DAV:" xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>""",
            """<D:multistatus xmlns:D="DAV:"><D:response a="1" a="2"><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response><D:sync-token>$token1</D:sync-token></D:multistatus>""",
        )
        for (xml in bad) {
            assertFailedClosed(SyncCollection.parse(xml, root), SyncCollectionErrorCode.MALFORMED_XML)
        }
        val ok = """<?xml version="1.0"?><!-- ok - comment --><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertTrue(SyncCollection.parse(ok, root).ok)
    }

    @Test
    fun preservesMixedLeafTextWhitespaceAcrossCdataAndComments() {
        val xml = """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">
            <D:response>
              <D:href>/dav/root/a<![CDATA[%20]]>b.txt</D:href>
              <D:propstat><D:prop>
                <D:resourcetype/>
                <D:getcontentlength>12</D:getcontentlength>
                <D:getetag>"a<![CDATA[ ]]>b"</D:getetag>
              </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            </D:response>
            <D:response>
              <D:href>/dav/root/comment<![CDATA[%20]]><!-- split -->cut</D:href>
              <D:propstat><D:prop><D:resourcetype/><D:getetag>"x<!-- split --> y"</D:getetag></D:prop>
                <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            </D:response>
            <D:sync-token>$token1</D:sync-token>
        </D:multistatus>"""
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals(listOf("a b.txt", "comment cut"), result.changed.map { it.relativePath })
        assertEquals("\"a b\"", result.changed[0].etag)
        assertEquals("\"x y\"", result.changed[1].etag)

        // A raw space preserved from CDATA in href is rejected rather than
        // silently concatenated into "ab".
        val rawSpaceHref = multistatus(
            """<D:response><D:href>/dav/root/a<![CDATA[ ]]>b</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
        )
        assertFailedClosed(SyncCollection.parse(rawSpaceHref, root), SyncCollectionErrorCode.INVALID_HREF)
    }

    // ---------------------------------------------------------------------
    // Caps / DoS safety / stream handling
    // ---------------------------------------------------------------------

    @Test
    fun enforcesXmlInputByteAndStreamCaps() {
        val tiny = SyncCollectionLimits(maxXmlBytes = 64)
        val body = multistatus(changed("/dav/root/a", props = fileProps()))
        val over = SyncCollection.parse(body, root, limits = tiny)
        assertFailedClosed(over, SyncCollectionErrorCode.INPUT_TOO_LARGE)

        val exactAllowed = SyncCollection.parse(body, root, limits = SyncCollectionLimits(maxXmlBytes = body.toByteArray().size))
        assertTrue(exactAllowed.ok)

        val overStream = SyncCollection.parse(ByteArrayInputStream(body.toByteArray()), root, limits = tiny)
        assertFailedClosed(overStream, SyncCollectionErrorCode.INPUT_TOO_LARGE)

        val okStream = SyncCollection.parse(ByteArrayInputStream(("\uFEFF" + body).toByteArray(Charsets.UTF_8)), root)
        assertTrue(okStream.ok)

        val badUtf8 = SyncCollection.parse(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)), root)
        assertFailedClosed(badUtf8, SyncCollectionErrorCode.INVALID_ENCODING)

        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
        }
        assertFailedClosed(SyncCollection.parse(failing, root), SyncCollectionErrorCode.INPUT_READ_ERROR)

        // A stream returning 0 for a non-empty read must fail closed, not spin.
        var zeroCalls = 0
        val zeroRead = object : InputStream() {
            override fun read(): Int {
                zeroCalls++
                return 0
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                zeroCalls++
                return 0
            }
        }
        assertFailedClosed(SyncCollection.parse(zeroRead, root), SyncCollectionErrorCode.INPUT_READ_ERROR)
        assertTrue(zeroCalls in 1..2)

        // Over-read is capped to maxXmlBytes + 1 consumed bytes.
        var consumed = 0
        val endless = object : InputStream() {
            override fun read(): Int {
                consumed++
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill('a'.code.toByte(), off, off + len)
                consumed += len
                return len
            }
        }
        assertFailedClosed(
            SyncCollection.parse(endless, root, limits = SyncCollectionLimits(maxXmlBytes = 16)),
            SyncCollectionErrorCode.INPUT_TOO_LARGE,
        )
        assertTrue("over-read exceeded cap: $consumed", consumed <= 17)

        // Exact maxXmlBytes stream is accepted; stream overload supports initialSync.
        val exactBytes = body.toByteArray(Charsets.UTF_8)
        assertTrue(
            SyncCollection.parse(
                ByteArrayInputStream(exactBytes),
                root,
                limits = SyncCollectionLimits(maxXmlBytes = exactBytes.size),
                initialSync = true,
            ).ok,
        )
    }

    @Test
    fun enforcesDepthNodeResponseAndTextCaps() {
        val deepXml = "<D:multistatus xmlns:D=\"DAV:\">" + "<D:x>".repeat(80) + "</D:x>".repeat(80) + "<D:sync-token>$token1</D:sync-token></D:multistatus>"
        assertFailedClosed(SyncCollection.parse(deepXml, root), SyncCollectionErrorCode.DEPTH_EXCEEDED)
        val depthBoundary = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x>".repeat(63) + "</D:x>".repeat(63) + "</D:multistatus>"
        // root=1 + 63 nested x = 64 nodes deep at the leaf: allowed.
        assertTrue(SyncCollection.parse(depthBoundary, root).ok)
        val depthOver = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x>".repeat(64) + "</D:x>".repeat(64) + "</D:multistatus>"
        assertFailedClosed(SyncCollection.parse(depthOver, root), SyncCollectionErrorCode.DEPTH_EXCEEDED)

        val response = changed("/dav/root/a", props = fileProps())
        val twoResponses = multistatus(response + changed("/dav/root/b", props = fileProps()))
        val maxTwo = SyncCollection.parse(twoResponses, root, limits = SyncCollectionLimits(maxResponses = 2))
        assertTrue(maxTwo.ok)
        val maxOne = SyncCollection.parse(twoResponses, root, limits = SyncCollectionLimits(maxResponses = 1))
        assertFailedClosed(maxOne, SyncCollectionErrorCode.TOO_MANY_RESPONSES)

        val longEtag = "e".repeat(SyncCollection.MAX_PROPERTY_TEXT_CHARS)
        val textMax = SyncCollection.parse(multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>$longEtag</D:getetag>")), root)
        assertTrue(textMax.ok)
        assertEquals(SyncCollection.MAX_PROPERTY_TEXT_CHARS, textMax.changed.single().etag?.length)
        val textOver = SyncCollection.parse(multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>$longEtag" + "e" + "</D:getetag>")), root)
        assertFailedClosed(textOver, SyncCollectionErrorCode.TEXT_TOO_LARGE)

        val manyNodes = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x/>".repeat(20) + "</D:multistatus>"
        assertFailedClosed(
            SyncCollection.parse(manyNodes, root, limits = SyncCollectionLimits(maxNodes = 10)),
            SyncCollectionErrorCode.NODE_LIMIT_EXCEEDED,
        )
        val urlPrefix = "/dav/root/"
        val exactHref = urlPrefix + "a".repeat(SyncCollection.MAX_HREF_CHARS - urlPrefix.length)
        assertEquals(SyncCollection.MAX_HREF_CHARS, exactHref.length)
        assertTrue(SyncCollection.parse(multistatus(changed(exactHref, props = fileProps())), root).ok)
    }

    @Test
    fun enforcesCustomHrefAndPropertyTextCapsAtBoundaries() {
        val exactHref = "/dav/root/abc"
        val maxHref = SyncCollection.parse(
            multistatus(changed(exactHref, props = fileProps())),
            root,
            limits = SyncCollectionLimits(maxHrefChars = exactHref.length),
        )
        assertTrue(maxHref.ok)
        val overHref = SyncCollection.parse(
            multistatus(changed("/dav/root/abcd", props = fileProps())),
            root,
            limits = SyncCollectionLimits(maxHrefChars = exactHref.length),
        )
        assertFailedClosed(overHref, SyncCollectionErrorCode.INVALID_HREF)

        val props = "<D:resourcetype/><D:getetag>1234567890123456</D:getetag>"
        val exactProps = SyncCollection.parse(
            multistatus(changed("/dav/root/a", props = props), token = "urn:a"),
            root,
            limits = SyncCollectionLimits(maxPropertyTextChars = 16),
        )
        assertTrue(exactProps.ok)
        val overProps = SyncCollection.parse(
            multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>12345678901234567</D:getetag>"), token = "urn:a"),
            root,
            limits = SyncCollectionLimits(maxPropertyTextChars = 16),
        )
        assertFailedClosed(overProps, SyncCollectionErrorCode.TEXT_TOO_LARGE)
    }

    @Test
    fun defaultLimitsMatchExistingParserAndClientBounds() {
        assertEquals(8 * 1024 * 1024, SyncCollection.MAX_XML_BYTES)
        assertEquals(64, SyncCollection.MAX_DEPTH)
        assertEquals(250_000, SyncCollection.MAX_NODES)
        assertEquals(100_000, SyncCollection.MAX_RESPONSES)
        assertEquals(4096, SyncCollection.MAX_HREF_CHARS)
        assertEquals(2048, SyncCollection.MAX_SYNC_TOKEN_CHARS)
    }

    @Test
    fun customLimitsCanOnlyTightenHardCaps() {
        val overCap = SyncCollectionLimits(
            maxXmlBytes = SyncCollection.MAX_XML_BYTES + 1,
            maxDepth = SyncCollection.MAX_DEPTH + 10,
            maxNodes = SyncCollection.MAX_NODES + 10,
            maxResponses = SyncCollection.MAX_RESPONSES + 10,
            maxHrefChars = SyncCollection.MAX_HREF_CHARS + 10,
            maxPropertyTextChars = SyncCollection.MAX_PROPERTY_TEXT_CHARS + 10,
        )
        assertEquals(SyncCollectionLimits(), overCap.clamped())

        // Over-cap custom limits still reject just past the hard defaults.
        val overHref = "/dav/root/" + "a".repeat(SyncCollection.MAX_HREF_CHARS)
        assertFailedClosed(
            SyncCollection.parse(
                multistatus(changed(overHref, props = fileProps())),
                root,
                limits = SyncCollectionLimits(maxHrefChars = SyncCollection.MAX_HREF_CHARS + 100),
            ),
            SyncCollectionErrorCode.INVALID_HREF,
        )
        val overText = "e".repeat(SyncCollection.MAX_PROPERTY_TEXT_CHARS + 1)
        assertFailedClosed(
            SyncCollection.parse(
                multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>$overText</D:getetag>"), token = "urn:a"),
                root,
                limits = SyncCollectionLimits(maxPropertyTextChars = SyncCollection.MAX_PROPERTY_TEXT_CHARS + 100),
            ),
            SyncCollectionErrorCode.TEXT_TOO_LARGE,
        )
        val deepXml = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" +
            "<D:x>".repeat(SyncCollection.MAX_DEPTH) + "</D:x>".repeat(SyncCollection.MAX_DEPTH) + "</D:multistatus>"
        assertFailedClosed(
            SyncCollection.parse(deepXml, root, limits = SyncCollectionLimits(maxDepth = SyncCollection.MAX_DEPTH + 100)),
            SyncCollectionErrorCode.DEPTH_EXCEEDED,
        )
    }

    @Test
    fun validatesSizeAndDateConsistentlyWithPropfindParser() {
        val xml = multistatus(
            changed("/dav/root/empty-size", props = "<D:resourcetype/><D:getcontentlength/><D:getlastmodified>not-a-date</D:getlastmodified>") +
                changed("/dav/root/zero-size", props = "<D:resourcetype/><D:getcontentlength>0</D:getcontentlength>") +
                changed("/dav/root/bad-size", props = "<D:resourcetype/><D:getcontentlength>abc</D:getcontentlength>") +
                changed("/dav/root/neg-size", props = "<D:resourcetype/><D:getcontentlength>-5</D:getcontentlength>") +
                changed("/dav/root/minus-one-size", props = "<D:resourcetype/><D:getcontentlength>-1</D:getcontentlength>") +
                changed("/dav/root/overflow-size", props = "<D:resourcetype/><D:getcontentlength>999999999999999999999999</D:getcontentlength>"),
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals(-1L, result.changed[0].size)
        assertNull(result.changed[0].lastModifiedEpochMs)
        assertEquals("not-a-date", result.changed[0].lastModifiedRaw)
        assertEquals(0L, result.changed[1].size)
        assertEquals(-1L, result.changed[2].size)
        assertEquals(-1L, result.changed[3].size)
        assertEquals(-1L, result.changed[4].size)
        assertEquals(-1L, result.changed[5].size)
    }

    // ---------------------------------------------------------------------
    // HTTP 403/507 DAV:error body helpers
    // ---------------------------------------------------------------------

    @Test
    fun detectsTokenExpiry403AcrossNamespaceVariants() {
        val variants = listOf(
            """<?xml version="1.0"?><D:error xmlns:D="DAV:"><D:valid-sync-token/></D:error>""",
            """<error xmlns="DAV:"><valid-sync-token/></error>""",
            """<error><valid-sync-token/></error>""",
            """<d:error xmlns:d="DAV:"><d:valid-sync-token/></d:error>""",
        )
        for (body in variants) {
            assertTrue(SyncCollection.isTokenExpiredResponse(403, body))
            val parsed = SyncCollection.parseErrorBody(403, body)
            assertFalse(parsed.malformed)
            assertTrue(parsed.validSyncToken)
            assertFalse(parsed.numberOfMatchesWithinLimits)
            assertEquals(SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN, parsed.kind)
            assertEquals(SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN, SyncCollection.classifyHttpError(403, body))
            assertFalse(SyncCollection.isLimitExceededResponse(403, body))
            assertFalse(SyncCollection.isTokenExpiredResponse(507, body))
            val wrongStatus = SyncCollection.parseErrorBody(507, body)
            assertFalse(wrongStatus.validSyncToken)
            assertFalse(wrongStatus.numberOfMatchesWithinLimits)
            assertEquals(SyncCollectionHttpErrorKind.OTHER, wrongStatus.kind)
            assertTrue("valid-sync-token" in wrongStatus.elements)
            assertEquals(SyncCollectionHttpErrorKind.OTHER, SyncCollection.classifyHttpError(507, body))
            assertFalse(SyncCollection.parseErrorBody(500, body).validSyncToken)
        }
    }

    @Test
    fun genericForbiddenHtmlAndWrongNamespaceAreNotTokenExpiry() {
        val bodies = listOf(
            null,
            "",
            "Forbidden",
            "<html><body>403 Forbidden</body></html>",
            "<D:error xmlns:D=\"DAV:\"><D:need-privileges/></D:error>",
            "<X:error xmlns:X=\"urn:evil\"><X:valid-sync-token/></X:error>",
            "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token>",
            "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error><extra/>",
            "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>",
        )
        for (body in bodies) {
            assertFalse("unexpected token-expiry for ${body?.take(40)}", SyncCollection.isTokenExpiredResponse(403, body))
            val parsed = SyncCollection.parseErrorBody(403, body)
            assertFalse(parsed.validSyncToken)
            assertEquals(SyncCollectionHttpErrorKind.OTHER, parsed.kind)
        }
        assertTrue(SyncCollection.parseErrorBody(403, "<D:error xmlns:D=\"DAV:\"><D:need-privileges/></D:error>").malformed.not())
        assertTrue(SyncCollection.parseErrorBody(403, "Forbidden").malformed)
    }

    @Test
    fun detectsTopLevel507LimitPostconditionAcrossNamespaceVariants() {
        val variants = listOf(
            """<?xml version="1.0"?><D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>""",
            """<error xmlns="DAV:"><number-of-matches-within-limits/></error>""",
            """<error><number-of-matches-within-limits/></error>""",
        )
        for (body in variants) {
            assertTrue(SyncCollection.isLimitExceededResponse(507, body))
            val parsed = SyncCollection.parseErrorBody(507, body)
            assertFalse(parsed.malformed)
            assertTrue(parsed.numberOfMatchesWithinLimits)
            assertFalse(parsed.validSyncToken)
            assertEquals(SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS, parsed.kind)
            assertFalse(SyncCollection.isLimitExceededResponse(403, body))
            assertFalse(SyncCollection.isTokenExpiredResponse(507, body))
            val wrongStatus = SyncCollection.parseErrorBody(403, body)
            assertFalse(wrongStatus.numberOfMatchesWithinLimits)
            assertFalse(wrongStatus.validSyncToken)
            assertEquals(SyncCollectionHttpErrorKind.OTHER, wrongStatus.kind)
            assertTrue("number-of-matches-within-limits" in wrongStatus.elements)
            assertFalse(SyncCollection.parseErrorBody(500, body).numberOfMatchesWithinLimits)
        }
        assertFalse(SyncCollection.isLimitExceededResponse(507, "storage full"))
        assertFalse(SyncCollection.isLimitExceededResponse(507, null))
        assertTrue(SyncCollection.parseErrorBody(507, "storage full").malformed)
        assertFalse(SyncCollection.isLimitExceededResponse(507, "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>"))
        assertFalse(SyncCollection.isLimitExceededResponse(500, """<D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>"""))
    }

    // ---------------------------------------------------------------------
    // DAV-02 S5 Depth-0 sync-token PROPFIND strict parser
    // ---------------------------------------------------------------------

    private fun tokenPropfindXml(
        href: String = "$root/",
        propstat: String = "<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>" +
            "<D:status>HTTP/1.1 200 OK</D:status></D:propstat>",
        responseExtra: String = "",
        rootExtra: String = "",
        xmlns: String = "xmlns:D=\"DAV:\"",
        rootName: String = "D:multistatus",
    ): String = """<?xml version="1.0" encoding="utf-8"?><$rootName $xmlns>""" +
        """<D:response><D:href>$href</D:href>$responseExtra$propstat</D:response>$rootExtra</$rootName>"""

    private fun assertTokenError(
        result: com.webdavsync.sync.SyncTokenPropfindResult,
        expected: SyncCollectionErrorCode,
        status: Int? = null,
    ) {
        assertFalse("expected failure $expected", result.ok)
        assertNull(result.token)
        assertNotNull(result.error)
        assertEquals(expected, result.error?.code)
        assertNull(result.error?.href)
        assertTrue(result.error!!.message.length <= 256)
        if (status != null) assertEquals(status, result.error?.status)
    }

    @Test
    fun parseSyncTokenPropfindAcceptsStrictValidResponses() {
        val plain = SyncCollection.parseSyncTokenPropfind(
            tokenPropfindXml(),
            requestPath = root,
            expectedOrigin = origin,
        )
        assertTrue(plain.ok)
        assertEquals(token1, plain.token)
        assertNull(plain.error)
        assertFalse(plain.toString().contains(token1))

        // Default DAV namespace + absolute same-origin href + an extra 404
        // propstat for unavailable properties is valid.
        val xml = """<?xml version="1.0" encoding="utf-8"?><multistatus xmlns="DAV:">""" +
            """<response><href>$origin$root/</href>""" +
            """<propstat><prop><sync-token>$token1</sync-token></prop>""" +
            """<status>HTTP/1.1 200 OK</status></propstat>""" +
            """<propstat><prop/><status>HTTP/1.1 404 Not Found</status></propstat>""" +
            """</response></multistatus>"""
        val defaultNs = SyncCollection.parseSyncTokenPropfind(xml, root, origin)
        assertTrue(defaultNs.ok)
        assertEquals(token1, defaultNs.token)
    }

    @Test
    fun parseSyncTokenPropfindRejectsStrictStructuralAndTokenViolations() {
        val cases: List<Triple<String, String, SyncCollectionErrorCode>> = listOf(
            Triple("empty", "", SyncCollectionErrorCode.EMPTY_INPUT),
            Triple("blank", "   ", SyncCollectionErrorCode.EMPTY_INPUT),
            Triple(
                "wrong root",
                "<D:response xmlns:D=\"DAV:\"/>",
                SyncCollectionErrorCode.WRONG_ROOT,
            ),
            Triple(
                "wrong root namespace",
                "<X:multistatus xmlns:X=\"urn:evil\"/>",
                SyncCollectionErrorCode.WRONG_ROOT,
            ),
            Triple(
                "wrong response namespace",
                "<D:multistatus xmlns:D=\"DAV:\" xmlns:X=\"urn:evil\"><X:response/></D:multistatus>",
                SyncCollectionErrorCode.WRONG_NAMESPACE,
            ),
            Triple(
                "wrong token property namespace",
                """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil"><D:response><D:href>$root/</D:href>""" +
                    """<D:propstat><D:prop><X:sync-token>$token1</X:sync-token></D:prop>""" +
                    """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""",
                SyncCollectionErrorCode.WRONG_NAMESPACE,
            ),
            Triple(
                "missing response",
                """<D:multistatus xmlns:D="DAV:"/>""",
                SyncCollectionErrorCode.MISSING_RESPONSE,
            ),
            Triple(
                "multiple responses duplicate token",
                tokenPropfindXml(
                    rootExtra = """<D:response><D:href>$root/</D:href><D:propstat><D:prop>""" +
                        """<D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
                ),
                SyncCollectionErrorCode.UNEXPECTED_RESPONSE_COUNT,
            ),
            Triple(
                "missing href",
                """<D:multistatus xmlns:D="DAV:"><D:response><D:propstat><D:prop>""" +
                    """<D:sync-token>$token1</D:sync-token></D:prop>""" +
                    """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""",
                SyncCollectionErrorCode.MISSING_HREF,
            ),
            Triple(
                "multiple hrefs",
                """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$root/</D:href>""" +
                    """<D:href>$root/</D:href><D:propstat><D:prop>""" +
                    """<D:sync-token>$token1</D:sync-token></D:prop>""" +
                    """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""",
                SyncCollectionErrorCode.MULTIPLE_HREFS,
            ),
            Triple(
                "href mismatch child path",
                tokenPropfindXml(href = "$root/a.txt"),
                SyncCollectionErrorCode.INVALID_SELF_ENTRY,
            ),
            Triple(
                "href out of root",
                tokenPropfindXml(href = "/other/root/"),
                SyncCollectionErrorCode.OUT_OF_ROOT_HREF,
            ),
            Triple(
                "missing propstat",
                """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$root/</D:href>""" +
                    """</D:response></D:multistatus>""",
                SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            ),
            Triple(
                "status ambiguity response status plus propstat",
                tokenPropfindXml(responseExtra = "<D:status>HTTP/1.1 200 OK</D:status>"),
                SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS,
            ),
            Triple(
                "duplicate token across propstats",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status></D:propstat>""" +
                        """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN,
            ),
            Triple(
                "propstat duplicate status",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            ),
            Triple(
                "propstat duplicate prop",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.MALFORMED_PROPSTAT,
            ),
            Triple(
                "propstat 404 only missing token",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop/><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.MISSING_SYNC_TOKEN_PROPERTY,
            ),
            Triple(
                "propstat unsupported status",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
            ),
            Triple(
                "empty token",
                tokenPropfindXml().replace("<D:sync-token>$token1</D:sync-token>", "<D:sync-token/>"),
                SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
            ),
            Triple(
                "whitespace token",
                tokenPropfindXml().replace("<D:sync-token>$token1</D:sync-token>", "<D:sync-token> $token1 </D:sync-token>"),
                SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
            ),
            Triple(
                "invalid token URI",
                tokenPropfindXml().replace(token1, "not a uri"),
                SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
            ),
            Triple(
                "token with child element",
                tokenPropfindXml().replace(
                    "<D:sync-token>$token1</D:sync-token>",
                    "<D:sync-token><D:x/></D:sync-token>",
                ),
                SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
            ),
            Triple(
                "missing token property in 2xx prop",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.MISSING_SYNC_TOKEN_PROPERTY,
            ),
            Triple(
                "DTD rejected",
                """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>""" + tokenPropfindXml(),
                SyncCollectionErrorCode.UNSUPPORTED_DECLARATION,
            ),
            Triple(
                "unsupported entity",
                tokenPropfindXml().replace(token1, "http://example.com/&bogus;"),
                SyncCollectionErrorCode.UNSUPPORTED_ENTITY,
            ),
            Triple(
                "malformed XML truncated",
                "<D:multistatus xmlns:D=\"DAV:\"><D:response>",
                SyncCollectionErrorCode.MALFORMED_XML,
            ),
            Triple(
                "duplicate XML attributes",
                """<D:multistatus xmlns:D="DAV:" a="1" a="2"><D:response><D:href>$root/</D:href>""" +
                    """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                    """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""",
                SyncCollectionErrorCode.MALFORMED_XML,
            ),
            Triple(
                "malformed status line",
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>OK</D:status></D:propstat>""",
                ),
                SyncCollectionErrorCode.MALFORMED_STATUS,
            ),
            Triple(
                "multiple root elements",
                tokenPropfindXml() + "<D:multistatus xmlns:D=\"DAV:\"/>",
                SyncCollectionErrorCode.MALFORMED_XML,
            ),
        )
        for ((label, xml, expected) in cases) {
            val result = SyncCollection.parseSyncTokenPropfind(xml, root, origin)
            assertTokenError(result, expected)
            assertFalse("leaked token for $label", result.toString().contains(token1))
        }
        // Protocol status is surfaced for unsupported propstat status.
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                tokenPropfindXml(
                    propstat = """<D:propstat><D:prop><D:sync-token>$token1</D:sync-token></D:prop>""" +
                        """<D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat>""",
                ),
                root,
                origin,
            ),
            SyncCollectionErrorCode.UNSUPPORTED_PROPSTAT_STATUS,
            status = 403,
        )
    }

    @Test
    fun parseSyncTokenPropfindEnforcesLimitsAndValidatorArguments() {
        val xml = tokenPropfindXml()
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                xml, root, origin, SyncCollectionLimits(maxXmlBytes = 64),
            ),
            SyncCollectionErrorCode.INPUT_TOO_LARGE,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                xml, root, origin, SyncCollectionLimits(maxPropertyTextChars = 5),
            ),
            SyncCollectionErrorCode.TEXT_TOO_LARGE,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                tokenPropfindXml(href = "$root/extra/"),
                root,
                expectedOrigin = null,
                limits = SyncCollectionLimits(maxHrefChars = 12),
            ),
            SyncCollectionErrorCode.INVALID_HREF,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                tokenPropfindXml(
                    rootExtra = """<D:response><D:href>$root/</D:href><D:propstat><D:prop/>""" +
                        """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
                ),
                root,
                origin,
                SyncCollectionLimits(maxResponses = 1),
            ),
            SyncCollectionErrorCode.TOO_MANY_RESPONSES,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                xml, root, origin, SyncCollectionLimits(maxNodes = 2),
            ),
            SyncCollectionErrorCode.NODE_LIMIT_EXCEEDED,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(
                xml, root, origin, SyncCollectionLimits(maxDepth = 2),
            ),
            SyncCollectionErrorCode.DEPTH_EXCEEDED,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(xml, "not-absolute", origin),
            SyncCollectionErrorCode.INVALID_REQUEST_PATH,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(xml, root, "not-an-origin"),
            SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN,
        )
        assertTokenError(
            SyncCollection.parseSyncTokenPropfind(xml, root, "ftp://cloud.example.com"),
            SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN,
        )
    }

    // ---------------------------------------------------------------------
    // Fuzz-style deterministic robustness
    // ---------------------------------------------------------------------

    private class DeterministicRng(seed: Long) {
        private var state: Long = seed
        fun nextLong(): Long {
            var x = state
            x = x xor (x ushr 12)
            x = x xor (x shl 25)
            x = x xor (x ushr 27)
            state = x
            return x * 0x2545F4914F6CDD1DL
        }
        fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound.toLong()).toInt()
        fun nextInt(from: Int, until: Int): Int = from + nextInt(until - from)
        fun pick(items: List<String>): String = items[nextInt(items.size)]
    }

    @Test(timeout = 60_000)
    fun fuzzRandomAndMutatedInputsNeverThrowAndAlwaysStaySafe() {
        val rng = DeterministicRng(0xDA70251L)
        val atoms = listOf(
            "<", ">", "/", "&", ";", "\"", "'", "=", ":", "%", "#", "?", "\\", "\u0000", "\u0001",
            " ", "\n", "\r", "\t", "D:", "DAV:", "multistatus", "response", "href", "propstat",
            "prop", "status", "sync-token", "sync-level", "error", "404", "403", "507", "200",
            "HTTP/1.1", "valid-sync-token", "number-of-matches-within-limits", "..", "%2e%2e",
        )
        val validBase = multistatus(changed("/dav/root/a.txt", props = fileProps()))
        val fixedSeeds = listOf(
            validBase,
            "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token></D:multistatus>",
            "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response><D:sync-token>$token1</D:sync-token></D:multistatus>",
        )
        val iterations = 150
        for (iter in 0 until iterations) {
            val input = when (iter % 4) {
                0 -> buildString {
                    repeat(rng.nextInt(1, 30)) { append(rng.pick(atoms)) }
                }
                1 -> buildString {
                    val base = rng.pick(fixedSeeds)
                    repeat(rng.nextInt(1, 6)) {
                        val pos = rng.nextInt(base.length + 1)
                        append(base.substring(0, pos))
                        append(rng.pick(atoms))
                        append(base.substring(pos))
                    }
                }
                2 -> validBase.replace("/dav/root/a.txt", "/dav/root/" + buildString {
                    repeat(rng.nextInt(0, 20)) { append(rng.pick(atoms)) }
                })
                else -> buildString {
                    repeat(rng.nextInt(0, 120)) { append((' ' + rng.nextInt(95))) }
                }
            }
            val initialSync = iter % 2 == 0
            val result = SyncCollection.parse(input, root, expectedOrigin = origin, initialSync = initialSync)
            if (result.ok) {
                assertFalse(result.requiresFallback)
                assertNotNull("ok response must carry a token", result.syncToken)
                assertTrue(result.syncTokenPresent)
                assertTrue(SyncCollection.isValidSyncToken(result.syncToken!!))
                assertEquals(result.syncToken, result.nextSyncToken)
                assertEquals(result.complete, !result.truncated)
                assertTrue(result.changed.all { entry ->
                    isSafeRelative(entry.relativePath)
                })
                assertTrue(result.removed.all { r ->
                    isSafeRelative(r.relativePath)
                })
                if (initialSync) assertTrue(result.removed.isEmpty())
            } else {
                assertTrue(result.requiresFallback)
                assertTrue(result.changed.isEmpty())
                assertTrue(result.removed.isEmpty())
                assertNull(result.syncToken)
                assertNull(result.nextSyncToken)
                assertFalse(result.syncTokenPresent)
                assertFalse(result.truncated)
                if (result.error != null) {
                    assertNull(result.error!!.href)
                    assertTrue(result.error!!.message.length <= 256)
                }
            }
            // Error-body parser follows the same never-throw invariant.
            val status = when (iter % 3) { 0 -> 403; 1 -> 507; else -> 500 }
            val errBody = if (iter % 5 == 0) null else input
            val errorBody = SyncCollection.parseErrorBody(status, errBody)
            assertTrue(errorBody.malformed || errorBody.httpStatus == status)
        }
    }

    private fun isSafeRelative(rel: String): Boolean {
        if (rel.isEmpty() || rel.startsWith("/") || rel.endsWith("/")) return false
        if (rel.any { it == '\u0000' || it.isISOControl() || it == '\\' }) return false
        return rel.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    @Test
    fun fuzzOversizeAndDeepInputsFailClosedWithoutLeakingUnexpectedExceptions() {
        val huge = "<D:multistatus xmlns:D=\"DAV:\">" + "<D:x/>".repeat(200) + "</D:multistatus>"
        val deep = "<a>".repeat(5000) + "</a>".repeat(5000)
        for (item in listOf(huge, deep, "<".repeat(20_000), "&".repeat(20_000))) {
            val result = SyncCollection.parse(item, root, limits = SyncCollectionLimits(maxXmlBytes = 4096, maxNodes = 100))
            assertNotNull(result.error)
        }
    }
}
