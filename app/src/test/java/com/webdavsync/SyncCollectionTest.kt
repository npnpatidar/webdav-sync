package com.webdavsync

import com.webdavsync.sync.ChecksumAlgorithm
import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionErrorCode
import com.webdavsync.sync.SyncCollectionHttpErrorKind
import com.webdavsync.sync.SyncCollectionLimits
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
        assertTrue(body.contains("<D:sync-token>$token1</D:sync-token>"))
        assertTrue(body.contains("<D:sync-level>1</D:sync-level>"))
        val tokenIndex = body.indexOf("<D:sync-token>")
        val levelIndex = body.indexOf("<D:sync-level>")
        val limitIndex = body.indexOf("<D:limit><D:nresults>25</D:nresults></D:limit>")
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
        val result = SyncCollection.parse(xml, root)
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
    fun propstat404AloneIsNotARemovedMemberAndFailsClosed() {
        val xml = multistatus(
            """<D:response><D:href>/dav/root/x</D:href>
                <D:propstat><D:prop><D:resourcetype/><D:getetag/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
            </D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertNotNull(result.error)
        assertEquals(SyncCollectionErrorCode.NO_SUCCESSFUL_PROPSTAT, result.error?.code)
        assertTrue(result.removed.isEmpty())
        assertTrue(result.changed.isEmpty())
        assertNull(result.syncToken)
        assertFalse(result.ok)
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
        assertEquals(SyncCollectionErrorCode.INVALID_SELF_ENTRY, fileResult.error?.code)

        val selfRemoved = multistatus("""<D:response><D:href>/dav/root/</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""")
        assertEquals(SyncCollectionErrorCode.INVALID_SELF_ENTRY, SyncCollection.parse(selfRemoved, root).error?.code)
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
        assertEquals(SyncCollectionErrorCode.OUT_OF_ROOT_HREF, rejected.error?.code)

        val otherScheme = multistatus(changed("http://cloud.example.com/dav/root/a.txt", props = fileProps()))
        assertEquals(SyncCollectionErrorCode.OUT_OF_ROOT_HREF, SyncCollection.parse(otherScheme, root, expectedOrigin = origin).error?.code)

        val noOrigin = multistatus(changed("https://cloud.example.com/dav/root/a.txt", props = fileProps()))
        assertEquals(SyncCollectionErrorCode.INVALID_HREF, SyncCollection.parse(noOrigin, root).error?.code)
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
        assertEquals(SyncCollectionErrorCode.WRONG_ROOT, SyncCollection.parse(wrongRootNs, root).error?.code)

        val wrongTokenNs = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil">
            <D:sync-token>http://example.com/sync/1</D:sync-token>
            <X:response><X:href>/dav/root/a</X:href></X:response></D:multistatus>"""
        // Wrong-namespace response is an extension element: ignored, but a missing
        // required resourcetype on DAV entries cannot happen if none are parsed.
        val wrongToken = """<D:multistatus xmlns:D="DAV:" xmlns:X="urn:evil"><X:sync-token>http://example.com/sync/1</X:sync-token></D:multistatus>"""
        assertEquals(SyncCollectionErrorCode.MISSING_SYNC_TOKEN, SyncCollection.parse(wrongToken, root).error?.code)
        assertTrue(SyncCollection.parse(wrongTokenNs, root).ok)
        assertTrue(SyncCollection.parse(wrongTokenNs, root).changed.isEmpty())

        val wrongPropNs = multistatus(
            """<D:response><D:href>/dav/root/a</D:href><X:propstat xmlns:X="urn:evil"><X:prop><X:resourcetype/></X:prop><X:status>HTTP/1.1 200 OK</X:status></X:propstat></D:response>""",
        )
        assertEquals(SyncCollectionErrorCode.MALFORMED_PROPSTAT, SyncCollection.parse(wrongPropNs, root).error?.code)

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
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_DECLARATION, SyncCollection.parse(doctype, root).error?.code)

        val entityDecl = """<?xml version="1.0"?><!ENTITY x "boom"><D:multistatus xmlns:D="DAV:"><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_DECLARATION, SyncCollection.parse(entityDecl, root).error?.code)

        val unknownEntity = multistatus(changed("/dav/root/a&xxe;.txt", props = fileProps()))
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_ENTITY, SyncCollection.parse(unknownEntity, root).error?.code)

        val invalidNumeric = multistatus(changed("/dav/root/a&#0;.txt", props = fileProps()))
        assertEquals(SyncCollectionErrorCode.MALFORMED_XML, SyncCollection.parse(invalidNumeric, root).error?.code)

        val bareAmp = multistatus(changed("/dav/root/a&b.txt", props = fileProps()))
        assertEquals(SyncCollectionErrorCode.MALFORMED_XML, SyncCollection.parse(bareAmp, root).error?.code)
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
                    <D:error><D:supported-report/></D:error></D:response>""",
        )
        val result = SyncCollection.parse(xml, root)
        assertEquals(1, result.changed.size)
        assertTrue(result.unsupportedTraversal.isNotEmpty())
        assertEquals(2, result.unsupportedTraversal.size)
        assertEquals(setOf("sync-traversal-supported"), result.unsupportedTraversal[0].errorElements)
        assertEquals(setOf("supported-report"), result.unsupportedTraversal[1].errorElements)
        assertEquals("shared", result.unsupportedTraversal[0].relativePath)
        assertEquals(403, result.unsupportedTraversal[0].status)
        assertTrue(result.requiresFallback)
        assertFalse(result.ok)
        assertFalse(result.complete)
        assertNull(result.nextSyncToken)
        assertNull(result.error)
    }

    @Test
    fun forbidden403WithoutTraversalErrorOrWithPropstatIsRejected() {
        val generic403 = multistatus(
            """<D:response><D:href>/dav/root/secret</D:href><D:status>HTTP/1.1 403 Forbidden</D:status></D:response>""",
        )
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS, SyncCollection.parse(generic403, root).error?.code)

        val wrongNs403 = multistatus(
            """<D:response><D:href>/dav/root/shared/</D:href><D:status>HTTP/1.1 403 Forbidden</D:status><D:error><X:supported-report xmlns:X="urn:evil"/></D:error></D:response>""",
        )
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS, SyncCollection.parse(wrongNs403, root).error?.code)

        val propstat403 = multistatus(
            """<D:response><D:href>/dav/root/shared/</D:href><D:status>HTTP/1.1 403 Forbidden</D:status><D:error><D:supported-report/></D:error><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
        )
        assertEquals(SyncCollectionErrorCode.AMBIGUOUS_RESPONSE, SyncCollection.parse(propstat403, root).error?.code)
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
        assertEquals(SyncCollectionErrorCode.UNSUPPORTED_RESPONSE_STATUS, SyncCollection.parse(other, root).error?.code)

        val ambiguous = multistatus(
            """<D:response><D:href>/dav/root/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
        )
        assertEquals(SyncCollectionErrorCode.AMBIGUOUS_RESPONSE, SyncCollection.parse(ambiguous, root).error?.code)
    }

    @Test
    fun handlesAbsoluteRequestUriTruncationMarker() {
        val xml = multistatus(
            """<D:response><D:href>$origin/dav/root/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>""",
        )
        val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
        assertTrue(result.truncated)
        assertTrue(result.ok)
    }

    @Test
    fun requiresExactlyOneValidMultistatusSyncToken() {
        val noToken = multistatus(changed("/dav/root/a", props = fileProps()), token = null)
        val missing = SyncCollection.parse(noToken, root)
        assertEquals(SyncCollectionErrorCode.MISSING_SYNC_TOKEN, missing.error?.code)
        assertNull(missing.syncToken)
        assertFalse(missing.syncTokenPresent)

        val duplicate = """<D:multistatus xmlns:D="DAV:">
            <D:sync-token>$token1</D:sync-token><D:sync-token>$token1</D:sync-token></D:multistatus>"""
        assertEquals(SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN, SyncCollection.parse(duplicate, root).error?.code)

        for (bad in listOf("", "not-a-uri", "http://x/a b", "http://x/a&#9;b", "http://x/a#f", "http://x/%ZZ", "&lt;tok&gt;")) {
            val xml = multistatus(changed("/dav/root/a", props = fileProps()), token = bad)
            val r = SyncCollection.parse(xml, root)
            assertNotNull("token should fail: $bad", r.error)
            assertEquals(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, r.error?.code)
            assertNull(r.syncToken)
        }
        val tooLong = multistatus("", token = "h:" + "a".repeat(SyncCollection.MAX_SYNC_TOKEN_CHARS))
        assertEquals(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, SyncCollection.parse(tooLong, root).error?.code)

        val tokenChild = """<D:multistatus xmlns:D="DAV:"><D:sync-token>$token1<D:x/></D:sync-token></D:multistatus>"""
        assertEquals(SyncCollectionErrorCode.INVALID_SYNC_TOKEN, SyncCollection.parse(tokenChild, root).error?.code)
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
            multistatus(changed("/dav/root/a", props = fileProps()) + """<D:response><D:href>/dav/root/a</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""),
            multistatus(
                changed("/dav/root/a", props = fileProps()) +
                    changed("https://cloud.example.com/dav/root/a", props = fileProps()),
            ),
        )
        for (xml in duplicates) {
            val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
            assertEquals(SyncCollectionErrorCode.DUPLICATE_HREF, result.error?.code)
            assertTrue(result.changed.isEmpty())
            assertTrue(result.removed.isEmpty())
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
            assertEquals("body=$body", expected, result.error?.code)
            assertFalse(result.ok)
            assertNull(result.nextSyncToken)
            assertTrue(result.changed.isEmpty())
        }
    }

    @Test
    fun rejectsMissingOrMultipleOrNonTextHrefs() {
        assertEquals(
            SyncCollectionErrorCode.MISSING_HREF,
            SyncCollection.parse(multistatus("""<D:response><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""), root).error?.code,
        )
        assertEquals(
            SyncCollectionErrorCode.MULTIPLE_HREFS,
            SyncCollection.parse(multistatus("""<D:response><D:href>/dav/root/a</D:href><D:href>/dav/root/b</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""), root).error?.code,
        )
        assertEquals(
            SyncCollectionErrorCode.INVALID_HREF,
            SyncCollection.parse(multistatus("""<D:response><D:href><D:x/></D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"""), root).error?.code,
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
            assertFalse(result.syncTokenPresent)
            assertNull(result.syncToken)
            assertTrue(result.changed.isEmpty())
            assertTrue(result.removed.isEmpty())
        }
    }

    @Test
    fun malformedHrefsTraversalAndOutOfRootAreRejected() {
        val badHrefs = listOf(
            "/dav/root/../secret",
            "/dav/root/./a",
            "/dav/root/%2e%2e/secret",
            "/dav/root/a/../../secret",
            "/dav/other/a",
            "/dav/root2/a",
            "/dav/root/a%2Fb",
            "/dav/root/a%2fb",
            "/dav/root/a%5Cb",
            "/dav/root/a%00b",
            "/dav/root/a\\b",
            "/dav/root/a%01b",
            "/dav/root/a b",
            "/dav/root/a%ZZ",
            "/dav/root/%C3%28",
            "/dav/root/a?x=1",
            "/dav/root/a#frag",
            "relative/a.txt",
            "//evil.example.com/dav/root/a",
            "ftp://cloud.example.com/dav/root/a",
            "https://user@cloud.example.com/dav/root/a",
            "https://evil.example.com/dav/root/a",
            "/dav/root/" + "a".repeat(SyncCollection.MAX_HREF_CHARS),
            "/dav/root/a%2",
        )
        for (href in badHrefs) {
            val xml = multistatus(
                """<D:response><D:href>$href</D:href><D:propstat><D:prop><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""",
            )
            val result = SyncCollection.parse(xml, root, expectedOrigin = origin)
            assertNotNull("expected href rejection: ${href.take(60)}", result.error)
            assertTrue(result.changed.isEmpty())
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

        assertEquals(SyncCollectionErrorCode.INVALID_REQUEST_PATH, SyncCollection.parse(multistatus(""), "relative").error?.code)
        assertEquals(SyncCollectionErrorCode.INVALID_REQUEST_PATH, SyncCollection.parse(multistatus(""), "/dav/../x").error?.code)
        assertEquals(SyncCollectionErrorCode.INVALID_REQUEST_PATH, SyncCollection.parse(multistatus(""), "/dav//x").error?.code)
        assertEquals(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, SyncCollection.parse(multistatus(""), root, expectedOrigin = "https://h/path").error?.code)
        assertEquals(SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN, SyncCollection.parse(multistatus(""), root, expectedOrigin = "not a uri").error?.code)
    }

    // ---------------------------------------------------------------------
    // Caps / DoS safety / stream handling
    // ---------------------------------------------------------------------

    @Test
    fun enforcesXmlInputByteAndStreamCaps() {
        val tiny = SyncCollectionLimits(maxXmlBytes = 64)
        val body = multistatus(changed("/dav/root/a", props = fileProps()))
        val over = SyncCollection.parse(body, root, limits = tiny)
        assertEquals(SyncCollectionErrorCode.INPUT_TOO_LARGE, over.error?.code)

        val exactAllowed = SyncCollection.parse(body, root, limits = SyncCollectionLimits(maxXmlBytes = body.toByteArray().size))
        assertTrue(exactAllowed.ok)

        val overStream = SyncCollection.parse(ByteArrayInputStream(body.toByteArray()), root, limits = tiny)
        assertEquals(SyncCollectionErrorCode.INPUT_TOO_LARGE, overStream.error?.code)

        val okStream = SyncCollection.parse(ByteArrayInputStream(("\uFEFF" + body).toByteArray(Charsets.UTF_8)), root)
        assertTrue(okStream.ok)

        val badUtf8 = SyncCollection.parse(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)), root)
        assertEquals(SyncCollectionErrorCode.INVALID_ENCODING, badUtf8.error?.code)

        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
        }
        assertEquals(SyncCollectionErrorCode.INPUT_READ_ERROR, SyncCollection.parse(failing, root).error?.code)
    }

    @Test
    fun enforcesDepthNodeResponseAndTextCaps() {
        val deepXml = "<D:multistatus xmlns:D=\"DAV:\">" + "<D:x>".repeat(80) + "</D:x>".repeat(80) + "<D:sync-token>$token1</D:sync-token></D:multistatus>"
        assertEquals(SyncCollectionErrorCode.DEPTH_EXCEEDED, SyncCollection.parse(deepXml, root).error?.code)
        val depthBoundary = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x>".repeat(63) + "</D:x>".repeat(63) + "</D:multistatus>"
        // root=1 + 63 nested x = 64 nodes deep at the leaf: allowed.
        assertTrue(SyncCollection.parse(depthBoundary, root).ok)
        val depthOver = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x>".repeat(64) + "</D:x>".repeat(64) + "</D:multistatus>"
        assertEquals(SyncCollectionErrorCode.DEPTH_EXCEEDED, SyncCollection.parse(depthOver, root).error?.code)

        val response = changed("/dav/root/a", props = fileProps())
        val twoResponses = multistatus(response + changed("/dav/root/b", props = fileProps()))
        val maxTwo = SyncCollection.parse(twoResponses, root, limits = SyncCollectionLimits(maxResponses = 2))
        assertTrue(maxTwo.ok)
        val maxOne = SyncCollection.parse(twoResponses, root, limits = SyncCollectionLimits(maxResponses = 1))
        assertEquals(SyncCollectionErrorCode.TOO_MANY_RESPONSES, maxOne.error?.code)

        val longEtag = "e".repeat(SyncCollection.MAX_PROPERTY_TEXT_CHARS)
        val textMax = SyncCollection.parse(multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>$longEtag</D:getetag>")), root)
        assertTrue(textMax.ok)
        assertEquals(SyncCollection.MAX_PROPERTY_TEXT_CHARS, textMax.changed.single().etag?.length)
        val textOver = SyncCollection.parse(multistatus(changed("/dav/root/a", props = "<D:resourcetype/><D:getetag>$longEtag" + "e" + "</D:getetag>")), root)
        assertEquals(SyncCollectionErrorCode.TEXT_TOO_LARGE, textOver.error?.code)

        val manyNodes = "<D:multistatus xmlns:D=\"DAV:\"><D:sync-token>$token1</D:sync-token>" + "<D:x/>".repeat(20) + "</D:multistatus>"
        assertEquals(
            SyncCollectionErrorCode.NODE_LIMIT_EXCEEDED,
            SyncCollection.parse(manyNodes, root, limits = SyncCollectionLimits(maxNodes = 10)).error?.code,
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
        assertEquals(SyncCollectionErrorCode.INVALID_HREF, overHref.error?.code)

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
        assertEquals(SyncCollectionErrorCode.TEXT_TOO_LARGE, overProps.error?.code)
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
    fun validatesSizeAndDateConsistentlyWithPropfindParser() {
        val xml = multistatus(
            changed("/dav/root/empty-size", props = "<D:resourcetype/><D:getcontentlength/><D:getlastmodified>not-a-date</D:getlastmodified>") +
                changed("/dav/root/zero-size", props = "<D:resourcetype/><D:getcontentlength>0</D:getcontentlength>") +
                changed("/dav/root/bad-size", props = "<D:resourcetype/><D:getcontentlength>abc</D:getcontentlength>"),
        )
        val result = SyncCollection.parse(xml, root)
        assertTrue(result.ok)
        assertEquals(-1L, result.changed[0].size)
        assertNull(result.changed[0].lastModifiedEpochMs)
        assertEquals("not-a-date", result.changed[0].lastModifiedRaw)
        assertEquals(0L, result.changed[1].size)
        assertEquals(-1L, result.changed[2].size)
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
            assertEquals(SyncCollectionHttpErrorKind.OTHER, SyncCollection.classifyHttpError(507, body))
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
        }
        assertFalse(SyncCollection.isLimitExceededResponse(507, "storage full"))
        assertFalse(SyncCollection.isLimitExceededResponse(507, null))
        assertTrue(SyncCollection.parseErrorBody(507, "storage full").malformed)
        assertFalse(SyncCollection.isLimitExceededResponse(507, "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>"))
        assertFalse(SyncCollection.isLimitExceededResponse(500, """<D:error xmlns:D="DAV:"><D:number-of-matches-within-limits/></D:error>"""))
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
            val result = SyncCollection.parse(input, root, expectedOrigin = origin)
            if (result.error == null) {
                assertTrue(result.syncToken == null || SyncCollection.isValidSyncToken(result.syncToken!!))
                assertTrue(result.changed.all { entry ->
                    isSafeRelative(entry.relativePath)
                })
                assertTrue(result.removed.all { r ->
                    isSafeRelative(r.relativePath)
                })
            } else {
                assertTrue(result.changed.isEmpty())
                assertTrue(result.removed.isEmpty())
                assertNull(result.syncToken)
                assertTrue(result.error!!.message.length <= 256)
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
