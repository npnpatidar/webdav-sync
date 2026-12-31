package com.webdavsync

import com.webdavsync.sync.DavConditional
import com.webdavsync.sync.DavLock
import com.webdavsync.sync.DavLock.LockDepth
import com.webdavsync.sync.DavLock.LockErrorCondition
import com.webdavsync.sync.DavLock.LockScope
import com.webdavsync.sync.DavLock.LockTimeout
import com.webdavsync.sync.DavLock.LockType
import com.webdavsync.sync.PropfindParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * QA-03 protocol conformance for DAV-07 L1 RFC 4918 lock primitives.
 *
 * The L1 slice is pure protocol code (no WebDavClient/engine wiring), so these
 * tests exercise exact request headers/XML, RFC 4918 example responses and
 * strict rejection of non-compliant servers (for example rclone's numeric lock
 * tokens) without any network dependency.
 */
class DavLockConformanceTest {

    private val rfcToken = "urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4"

    private fun childElements(parent: Element): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element) out += node
        }
        return out
    }

    private fun localName(element: Element): String =
        element.localName ?: element.tagName.substringAfter(':')

    private fun childNamed(parent: Element, name: String): Element =
        childElements(parent).single { localName(it) == name }

    private fun parseXml(xml: String): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    }

    // ------------------------------------------------------------------
    // Request builders / headers / token validation
    // ------------------------------------------------------------------

    @Test
    fun lockRequestBuildersConformToRfc4918WireShapes() {
        val ownerText = "A & B <tag> \"q\" 's' \u00e9"
        val create = DavLock.buildLockCreateRequest(
            depth = LockDepth.ZERO,
            timeoutSeconds = 604800,
            owner = ownerText,
        )
        assertEquals("LOCK", create.method)
        assertEquals(
            listOf(
                "Depth" to "0",
                "Timeout" to "Second-604800",
                "Content-Type" to "application/xml; charset=utf-8",
            ),
            create.headers,
        )
        assertTrue(create.hasBody)
        assertNotNull(create.bodyBytes())
        assertEquals(create.body, create.bodyBytes()!!.toString(Charsets.UTF_8))
        assertFalse(create.body!!.contains(ownerText))

        // Emitted lockinfo XML uses DAV: namespace and RFC 4918 §14.11 order:
        // lockscope, locktype, owner?.
        val root = parseXml(create.body!!)
        assertEquals("DAV:", root.namespaceURI)
        assertEquals("lockinfo", localName(root))
        assertEquals(listOf("lockscope", "locktype", "owner"), childElements(root).map { localName(it) })
        val scope = childNamed(root, "lockscope")
        assertEquals(listOf("exclusive"), childElements(scope).map { localName(it) })
        assertEquals("DAV:", childElements(scope).single().namespaceURI)
        val type = childNamed(root, "locktype")
        assertEquals(listOf("write"), childElements(type).map { localName(it) })
        val owner = childNamed(root, "owner")
        assertEquals(ownerText, owner.textContent)
        assertTrue(childElements(owner).isEmpty())

        val infinity = DavLock.buildLockCreateRequest(depth = LockDepth.INFINITY)
        assertEquals(listOf("Depth" to "infinity", "Content-Type" to "application/xml; charset=utf-8"), infinity.headers)
        assertNull(infinity.header("Timeout"))

        // RFC 4918 §9.10.2 refresh: body-less LOCK with one If Coded-URL
        // token, optional Timeout, no Depth/Lock-Token/Content-Type.
        val refresh = DavLock.buildLockRefreshRequest(rfcToken, timeoutSeconds = 604800)
        assertEquals("LOCK", refresh.method)
        assertNull(refresh.body)
        assertNull(refresh.bodyBytes())
        assertEquals(listOf("If" to "(<$rfcToken>)", "Timeout" to "Second-604800"), refresh.headers)
        assertEquals("(<$rfcToken>)", refresh.header("If"))
        assertNull(refresh.header("Depth"))
        assertNull(refresh.header("Lock-Token"))
        assertNull(refresh.header("Content-Type"))

        val refreshNoTimeout = DavLock.buildLockRefreshRequest("<$rfcToken>")
        assertEquals(listOf("If" to "(<$rfcToken>)"), refreshNoTimeout.headers)
        assertNull(refreshNoTimeout.body)

        // RFC 4918 §9.11 UNLOCK: single Lock-Token Coded-URL header, no body.
        val unlock = DavLock.buildUnlockRequest(rfcToken)
        assertEquals("UNLOCK", unlock.method)
        assertNull(unlock.body)
        assertEquals(listOf("Lock-Token" to "<$rfcToken>"), unlock.headers)
        assertEquals("<$rfcToken>", unlock.header("Lock-Token"))

        // RFC 4918 §10.7 Timeout grammar (case-insensitive ABNF literals,
        // 1#TimeType list) and §10.2 Depth grammar.
        assertEquals(
            listOf(LockTimeout.Infinite, LockTimeout.Seconds(4100000000L)),
            DavLock.parseTimeoutHeader("Infinite, Second-4100000000"),
        )
        assertEquals(
            "Infinite, Second-4100000000",
            DavLock.formatTimeoutHeader(listOf(LockTimeout.Infinite, LockTimeout.Seconds(4100000000L))),
        )
        assertEquals(LockTimeout.Seconds(4294967295L), DavLock.parseTimeout("Second-4294967295"))
        assertEquals(LockTimeout.Seconds(60), DavLock.parseTimeout("  second-60\n"))
        assertEquals(LockTimeout.Infinite, DavLock.parseTimeout("INFINITE"))
        for (badTimeout in listOf(
            null,
            "",
            "Second-0",
            "Second-4294967296",
            "Second-60\r\nX-Evil: 1",
            "Second-60,",
            "Infinite, ",
            "Second-60\u0000",
        )) {
            assertNull("timeout should reject: $badTimeout", DavLock.parseTimeoutHeader(badTimeout))
        }
        assertEquals(LockDepth.ZERO, DavLock.parseDepthHeader(" 0 "))
        assertEquals(LockDepth.INFINITY, DavLock.parseDepthHeader("InFiNiTy"))
        for (badDepth in listOf(null, "", "1", "0 0", "infinity, 0", "0\n", "\u0000")) {
            assertNull("depth should reject: $badDepth", DavLock.parseDepthHeader(badDepth))
        }
    }

    @Test
    fun strictTokenValidationRejectsNonCompliantServersRcloneStyle() {
        assertEquals(rfcToken, DavLock.validateLockToken(rfcToken))
        assertEquals(rfcToken, DavLock.validateLockToken("<$rfcToken>"))
        assertEquals("<$rfcToken>", DavLock.formatLockTokenHeader(rfcToken))
        assertEquals(rfcToken, DavLock.parseLockTokenHeader(" \t<$rfcToken>\t "))
        assertEquals(rfcToken, DavLock.parseLockTokenHeaders(listOf("<$rfcToken>")))
        assertEquals(DavLock.validateLockToken(rfcToken), DavConditional.validateLockToken(rfcToken))

        // rclone v1.76.x has been observed to emit bare numeric lock tokens
        // (`<1798727694>`), which are not RFC 4918 Coded-URL absolute URIs.
        // Reject fail-closed everywhere rather than relaxing strictness.
        val nonCompliantTokens = listOf(
            "1798727694",
            "<1798727694>",
            "<>",
            "<opaquelocktoken:>",
            "opaquelocktoken:has space",
            "opaquelocktoken:has\ttab",
            "opaquelocktoken:has\nnewline",
            "urn:uuid:abc#frag",
            "urn:a%",
            "urn:a%ZZ",
            "<$rfcToken",
            "$rfcToken>",
            "<<$rfcToken>>",
            "opaquelocktoken:" + "a".repeat(DavLock.MAX_LOCK_TOKEN_CHARS + 1),
        )
        for (bad in nonCompliantTokens) {
            assertFalse("should be invalid: $bad", DavLock.isValidLockToken(bad))
            assertNull("header should be invalid: $bad", DavLock.parseLockTokenHeader(bad))
            assertThrows("header formatter should reject: $bad", IllegalArgumentException::class.java) {
                DavLock.formatLockTokenHeader(bad)
            }
            assertThrows("UNLOCK should reject: $bad", IllegalArgumentException::class.java) {
                DavLock.buildUnlockRequest(bad)
            }
            assertThrows("refresh should reject: $bad", IllegalArgumentException::class.java) {
                DavLock.buildLockRefreshRequest(bad)
            }
        }
        assertNull(DavLock.parseLockTokenHeader(null))
        assertNull(DavLock.parseLockTokenHeader("<$rfcToken> extra"))
        assertNull(DavLock.parseLockTokenHeader("<$rfcToken><$rfcToken>"))
        assertNull(DavLock.parseLockTokenHeader("<urn:uuid:a>\r\nX-Evil: 1"))
        assertNull(DavLock.parseLockTokenHeaders(null))
        assertNull(DavLock.parseLockTokenHeaders(emptyList()))
        assertNull(DavLock.parseLockTokenHeaders(listOf("<$rfcToken>", "<urn:uuid:other>")))

        // Token-bearing debug strings never leak bearer secrets.
        val request = DavLock.buildLockRefreshRequest(rfcToken)
        assertFalse(request.toString().contains(rfcToken))
        assertTrue(request.toString().contains("<redacted>"))
        val unlock = DavLock.buildUnlockRequest(rfcToken)
        assertFalse(unlock.toString().contains(rfcToken))
    }

    // ------------------------------------------------------------------
    // RFC 4918 example responses
    // ------------------------------------------------------------------

    @Test
    fun rfc4918LockDiscoveryAndSupportedLockExamplesParseExactly() {
        // RFC 4918 §15.8.1 Example - Retrieving DAV:lockdiscovery
        val lockDiscoveryExample = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D='DAV:'>
              <D:response>
                <D:href>http://www.example.com/container/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:lockdiscovery>
                     <D:activelock>
                      <D:locktype><D:write/></D:locktype>
                      <D:lockscope><D:exclusive/></D:lockscope>
                      <D:depth>0</D:depth>
                      <D:owner>Jane Smith</D:owner>
                      <D:timeout>Infinite</D:timeout>
                      <D:locktoken>
                        <D:href>urn:uuid:f81de2ad-7f3d-a1b2-4f3c-00a0c91a9d76</D:href>
                      </D:locktoken>
                      <D:lockroot>
                        <D:href>http://www.example.com/container/</D:href>
                      </D:lockroot>
                     </D:activelock>
                    </D:lockdiscovery>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val discovery = DavLock.parseLockDiscoveryFromMultistatus(
            lockDiscoveryExample,
            requestHref = "http://www.example.com/container/",
        )
        assertNotNull(discovery)
        val lock = discovery!!.singleOrNull()!!
        assertEquals(LockScope.EXCLUSIVE, lock.scope)
        assertEquals(LockType.WRITE, lock.type)
        assertEquals(LockDepth.ZERO, lock.depth)
        assertEquals("Jane Smith", lock.owner)
        assertEquals(LockTimeout.Infinite, lock.timeout)
        assertEquals("urn:uuid:f81de2ad-7f3d-a1b2-4f3c-00a0c91a9d76", lock.token)
        assertEquals("http://www.example.com/container/", lock.lockRootHref)

        // RFC 4918 §9.10.7 Example - Simple Lock Request response body.
        val simpleLockExample = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:prop xmlns:D="DAV:">
              <D:lockdiscovery>
                <D:activelock>
                  <D:locktype><D:write/></D:locktype>
                  <D:lockscope><D:exclusive/></D:lockscope>
                  <D:depth>infinity</D:depth>
                  <D:owner>
                    <D:href>http://example.org/~ejw/contact.html</D:href>
                  </D:owner>
                  <D:timeout>Second-604800</D:timeout>
                  <D:locktoken>
                    <D:href>urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4</D:href>
                  </D:locktoken>
                  <D:lockroot>
                    <D:href>http://example.com/workspace/webdav/proposal.doc</D:href>
                  </D:lockroot>
                </D:activelock>
              </D:lockdiscovery>
            </D:prop>
        """.trimIndent()
        val simple = DavLock.parseLockDiscovery(simpleLockExample)!!.singleOrNull()!!
        assertEquals(LockScope.EXCLUSIVE, simple.scope)
        assertEquals(LockDepth.INFINITY, simple.depth)
        assertEquals("http://example.org/~ejw/contact.html", simple.owner)
        assertEquals(LockTimeout.Seconds(604800), simple.timeout)
        assertEquals(rfcToken, simple.token)
        assertEquals("http://example.com/workspace/webdav/proposal.doc", simple.lockRootHref)
        assertEquals(rfcToken, DavLock.parseLockTokenHeader("<$rfcToken>"))

        // RFC 4918 §9.10.8 Example - Refreshing a Write Lock response body
        // (distinct literal from §9.10.7, including its href line breaks).
        val refreshLockExample = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:prop xmlns:D="DAV:">
              <D:lockdiscovery>
                <D:activelock>
                  <D:locktype><D:write/></D:locktype>
                  <D:lockscope><D:exclusive/></D:lockscope>
                  <D:depth>infinity</D:depth>
                  <D:owner>
                    <D:href>http://example.org/~ejw/contact.html</D:href>
                  </D:owner>
                  <D:timeout>Second-604800</D:timeout>
                  <D:locktoken>
                    <D:href
                    >urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4</D:href>
                  </D:locktoken>
                  <D:lockroot>
                    <D:href
                    >http://example.com/workspace/webdav/proposal.doc</D:href>
                  </D:lockroot>
                </D:activelock>
              </D:lockdiscovery>
            </D:prop>
        """.trimIndent()
        val refresh = DavLock.parseLockDiscovery(refreshLockExample)!!.singleOrNull()!!
        assertEquals(LockScope.EXCLUSIVE, refresh.scope)
        assertEquals(LockDepth.INFINITY, refresh.depth)
        assertEquals("http://example.org/~ejw/contact.html", refresh.owner)
        assertEquals(LockTimeout.Seconds(604800), refresh.timeout)
        assertEquals(rfcToken, refresh.token)
        assertEquals("http://example.com/workspace/webdav/proposal.doc", refresh.lockRootHref)
        assertEquals(simple, refresh)

        // RFC 4918 §15.10.1 Example - Retrieving DAV:supportedlock
        val supportedLockExample = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://www.example.com/container/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:supportedlock>
                      <D:lockentry>
                        <D:lockscope><D:exclusive/></D:lockscope>
                        <D:locktype><D:write/></D:locktype>
                      </D:lockentry>
                      <D:lockentry>
                        <D:lockscope><D:shared/></D:lockscope>
                        <D:locktype><D:write/></D:locktype>
                      </D:lockentry>
                    </D:supportedlock>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val supported = DavLock.parseSupportedLockFromMultistatus(
            supportedLockExample,
            requestHref = "http://www.example.com/container/",
        )!!
        assertEquals(
            listOf(
                DavLock.LockEntry(LockScope.EXCLUSIVE, LockType.WRITE),
                DavLock.LockEntry(LockScope.SHARED, LockType.WRITE),
            ),
            supported.entries,
        )
        assertTrue(supported.supportsExclusiveWrite)
        assertTrue(supported.supportsSharedWrite)
        assertTrue(DavLock.supportsExclusiveWriteLock(supported))
        assertTrue(
            DavLock.supportsLockCoordination(
                supported,
                unlockSupported = true,
                lockDiscoverySupported = true,
            ),
        )
    }

    @Test
    fun rfc4918LockErrorsAndMultistatusExamplesConform() {
        // RFC 4918 §16 Example - Response with precondition code (423 with
        // lock-token-submitted and one required href).
        val rfc16Error = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:error xmlns:D="DAV:">
              <D:lock-token-submitted>
                <D:href>/workspace/webdav/</D:href>
              </D:lock-token-submitted>
            </D:error>
        """.trimIndent()
        val parsed16 = DavLock.parseLockError(rfc16Error)
        assertTrue(parsed16.isDavError)
        assertEquals(setOf(LockErrorCondition.LOCK_TOKEN_SUBMITTED), parsed16.conditions)
        assertEquals(listOf("/workspace/webdav/"), parsed16.hrefs)
        assertEquals(
            listOf("/workspace/webdav/"),
            parsed16.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED),
        )
        assertTrue(
            LockErrorCondition.LOCK_TOKEN_SUBMITTED in DavLock.expectedConditionsForHttpStatus(423),
        )

        // RFC 4918 §7.5.2 Example - Deleting a Member of a Locked Collection.
        val deleteLocked = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:error xmlns:D="DAV:">
              <D:lock-token-submitted>
                <D:href>/locked/</D:href>
              </D:lock-token-submitted>
            </D:error>
        """.trimIndent()
        val parsedDelete = DavLock.parseLockError(deleteLocked)
        assertTrue(parsedDelete.isDavError)
        assertEquals(listOf("/locked/"), parsedDelete.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED))

        // RFC 4918 §16 no-conflicting-lock (href*) and
        // lock-token-matches-request-uri (empty element).
        val conflicting = DavLock.parseLockError(
            """<D:error xmlns:D="DAV:"><D:no-conflicting-lock>
              <D:href>/dav/locked.txt</D:href>
              <D:href>https://example.com/dav/root/</D:href>
            </D:no-conflicting-lock></D:error>""",
        )
        assertTrue(conflicting.isDavError)
        assertEquals(setOf(LockErrorCondition.NO_CONFLICTING_LOCK), conflicting.conditions)
        assertEquals(
            listOf("/dav/locked.txt", "https://example.com/dav/root/"),
            conflicting.hrefsFor(LockErrorCondition.NO_CONFLICTING_LOCK),
        )
        val noHrefConflicting = DavLock.parseLockError(
            """<D:error xmlns:D="DAV:"><D:no-conflicting-lock/></D:error>""",
        )
        assertTrue(noHrefConflicting.isDavError)
        assertTrue(noHrefConflicting.hrefsFor(LockErrorCondition.NO_CONFLICTING_LOCK).isEmpty())

        val tokenUriMismatch = DavLock.parseLockError(
            """<D:error xmlns:D="DAV:"><D:lock-token-matches-request-uri/></D:error>""",
        )
        assertTrue(tokenUriMismatch.isDavError)
        assertEquals(setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI), tokenUriMismatch.conditions)
        assertTrue(tokenUriMismatch.hrefs.isEmpty())
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            DavLock.expectedConditionsForHttpStatus(409),
        )
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            DavLock.expectedConditionsForHttpStatus(412),
        )
        for (status in listOf(200, 201, 204, 403, 404, 405, 500, 507)) {
            assertTrue(DavLock.expectedConditionsForHttpStatus(status).isEmpty())
        }

        // RFC 4918 §9.8.8 Example - COPY of a Collection returns 207 with a
        // per-resource 423 (the example itself contains an empty
        // <lock-token-submitted/>, which violates §16's (href+) grammar; the
        // multistatus outcome still reports the 423 and strict DAV:error
        // parsing rejects the malformed error body fail-closed).
        val copyCollection207 = """
            <?xml version="1.0" encoding="utf-8" ?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>http://www.example.com/othercontainer/R2/</d:href>
                <d:status>HTTP/1.1 423 Locked</d:status>
                <d:error><d:lock-token-submitted/></d:error>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val copyOutcome = PropfindParser.parseMultiStatusOutcome(copyCollection207)!!
        assertEquals(1, copyOutcome.responseCount)
        assertEquals(0, copyOutcome.successCount)
        val copyFailure = copyOutcome.failures.single()
        assertEquals("/othercontainer/R2/", copyFailure.href)
        assertEquals(423, copyFailure.status)
        assertEquals("Locked", copyFailure.reason)
        assertFalse(DavLock.parseLockError("""<D:error xmlns:D="DAV:"><D:lock-token-submitted/></D:error>""").isDavError)

        // RFC 4918 §9.9.6 Example - MOVE of a Collection 207.
        val moveCollection207 = """
            <?xml version="1.0" encoding="utf-8" ?>
            <d:multistatus xmlns:d='DAV:'>
              <d:response>
                <d:href>http://www.example.com/othercontainer/C2/</d:href>
                <d:status>HTTP/1.1 423 Locked</d:status>
                <d:error><d:lock-token-submitted/></d:error>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val moveOutcome = PropfindParser.parseMultiStatusOutcome(moveCollection207)!!
        assertEquals(1, moveOutcome.responseCount)
        assertEquals("/othercontainer/C2/", moveOutcome.failures.single().href)
        assertEquals(423, moveOutcome.failures.single().status)

        // RFC 4918 §9.10.9 Example - Multi-Resource Lock Request 207.
        val multiLock207 = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>http://example.com/webdav/secret</D:href>
                <D:status>HTTP/1.1 403 Forbidden</D:status>
              </D:response>
              <D:response>
                <D:href>http://example.com/webdav/</D:href>
                <D:status>HTTP/1.1 424 Failed Dependency</D:status>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val multiOutcome = PropfindParser.parseMultiStatusOutcome(multiLock207)!!
        assertEquals(2, multiOutcome.responseCount)
        assertEquals(0, multiOutcome.successCount)
        assertEquals(
            listOf(
                "/webdav/secret" to 403,
                "/webdav/" to 424,
            ),
            multiOutcome.failures.map { it.href to it.status },
        )
    }

    @Test
    fun nonCompliantAndHostileLockResponsesFailClosed() {
        // rclone-style numeric lock token in a lockdiscovery body: strict
        // parser rejects the entire property rather than accepting a token
        // that cannot be submitted as an RFC 4918 Coded-URL If/Lock-Token.
        val rcloneStyle = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:prop xmlns:D="DAV:">
              <D:lockdiscovery>
                <D:activelock>
                  <D:locktype><D:write/></D:locktype>
                  <D:lockscope><D:exclusive/></D:lockscope>
                  <D:depth>0</D:depth>
                  <D:timeout>Second-600</D:timeout>
                  <D:locktoken><D:href>1798727694</D:href></D:locktoken>
                  <D:lockroot><D:href>/dav/a.txt</D:href></D:lockroot>
                </D:activelock>
              </D:lockdiscovery>
            </D:prop>
        """.trimIndent()
        assertNull(DavLock.parseLockDiscovery(rcloneStyle))
        val wrapped = """
            <D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/a.txt</D:href>
              <D:propstat><D:prop>$rcloneStyle</D:prop>
              <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            </D:response></D:multistatus>
        """.trimIndent()
        assertNull(DavLock.parseLockDiscoveryFromMultistatus(wrapped, "/dav/a.txt"))

        // DTD/XXE, wrong namespace, malformed XML, ambiguous properties and
        // control-character injection all return null / fail-safe results.
        val badDocuments = listOf(
            "",
            "not xml",
            """<D:lockdiscovery xmlns:D="DAV:">text</D:lockdiscovery>""",
            """<D:lockdiscovery xmlns:D="urn:not-dav"/>""",
            """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><D:lockdiscovery xmlns:D="DAV:"/>""",
            """<D:lockdiscovery xmlns:D="DAV:"><D:activelock></D:activelock></D:lockdiscovery>""",
            """<D:supportedlock xmlns:D="DAV:"><D:lockentry><D:lockscope><D:exclusive/></D:lockscope></D:lockentry></D:supportedlock>""",
            """<D:error xmlns:D="DAV:"><D:no-conflicting-lock/></D:error>trailing""",
            """<D:error xmlns:D="DAV:"><D:lock-token-submitted/></D:error>""",
        )
        for (bad in badDocuments) {
            assertNull("lockdiscovery should reject: ${bad.take(60)}", DavLock.parseLockDiscovery(bad))
            assertNull("supportedlock should reject: ${bad.take(60)}", DavLock.parseSupportedLock(bad))
            assertFalse(
                "lock error should reject: ${bad.take(60)}",
                DavLock.parseLockError(bad).isDavError,
            )
        }

        // Oversized/overlong XML bounds remain fail-safe.
        val tooDeep = "<D:lockdiscovery xmlns:D=\"DAV:\">" +
            "<D:activelock>".repeat(DavLock.MAX_XML_DEPTH + 2) +
            "</D:activelock>".repeat(DavLock.MAX_XML_DEPTH + 2) +
            "</D:lockdiscovery>"
        assertNull(DavLock.parseLockDiscovery(tooDeep))

        // Structurally valid but wrong-namespace DAV:error or HTML is not a
        // DAV error result.
        assertEquals(
            DavLock.LockErrorResult.NONE,
            DavLock.parseLockError("<html><body>423 Locked</body></html>"),
        )
    }
}
