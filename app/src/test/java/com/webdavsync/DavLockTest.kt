package com.webdavsync

import com.webdavsync.sync.DavConditional
import com.webdavsync.sync.DavLock
import com.webdavsync.sync.DavLock.LockDepth
import com.webdavsync.sync.DavLock.LockEntry
import com.webdavsync.sync.DavLock.LockErrorCondition
import com.webdavsync.sync.DavLock.LockErrorResult
import com.webdavsync.sync.DavLock.LockScope
import com.webdavsync.sync.DavLock.LockTimeout
import com.webdavsync.sync.DavLock.LockType
import com.webdavsync.sync.DavLock.SupportedLockInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class DavLockTest {

    private val token = "urn:uuid:e71d4fae-5dec-22d6-fea5-00a0c91e6be4"
    private val opaqueToken = "opaquelocktoken:1234-abcd"
    private val httpToken = "https://dav.example.com/locks/42"

    private fun lockInfoXml(
        xmlTimeout: String? = "Second-3600",
        prefix: String = "D",
        ownerXml: String = "<D:owner>Jane &amp; &lt;b&gt;</D:owner>",
        tokenHref: String = token,
        lockRoot: String? = "/dav/a.txt",
        extra: String = "",
    ): String {
        val p = prefix
        val ns = if (p.isEmpty()) "xmlns=\"DAV:\"" else "xmlns:$p=\"DAV:\""
        val timeoutXml = if (xmlTimeout != null) "<$p:timeout>$xmlTimeout</$p:timeout>" else ""
        val rootXml = if (lockRoot != null) {
            "<$p:lockroot><$p:href>${escape(lockRoot)}</$p:href></$p:lockroot>"
        } else {
            ""
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><$p:prop $ns>" +
            "<$p:lockdiscovery><$p:activelock>" +
            "<$p:locktype><$p:write/></$p:locktype>" +
            "<$p:lockscope><$p:exclusive/></$p:lockscope>" +
            "<$p:depth>0</$p:depth>" +
            ownerXml +
            timeoutXml +
            "<$p:locktoken><$p:href>${escape(tokenHref)}</$p:href></$p:locktoken>" +
            rootXml +
            extra +
            "</$p:activelock></$p:lockdiscovery></$p:prop>"
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun activeLockXml(
        scope: String = "exclusive",
        type: String = "write",
        depth: String = "0",
        timeout: String? = null,
        tokenHref: String? = token,
        ownerXml: String? = null,
        lockRoot: String? = null,
        extra: String = "",
    ): String {
        val timeoutXml = if (timeout != null) "<D:timeout>$timeout</D:timeout>" else ""
        val tokenXml = if (tokenHref != null) {
            "<D:locktoken><D:href>${escape(tokenHref)}</D:href></D:locktoken>"
        } else {
            ""
        }
        val owner = ownerXml ?: ""
        val rootXml = if (lockRoot != null) {
            "<D:lockroot><D:href>${escape(lockRoot)}</D:href></D:lockroot>"
        } else {
            ""
        }
        return "<D:activelock>" +
            "<D:locktype><D:$type/></D:locktype>" +
            "<D:lockscope><D:$scope/></D:lockscope>" +
            "<D:depth>$depth</D:depth>" +
            owner + timeoutXml + tokenXml + rootXml + extra +
            "</D:activelock>"
    }

    private fun discoveryXml(vararg locks: String): String =
        "<?xml version=\"1.0\"?><D:prop xmlns:D=\"DAV:\"><D:lockdiscovery>" +
            locks.joinToString("") + "</D:lockdiscovery></D:prop>"

    @Test
    fun buildsExclusiveWriteCreateRequestExactly() {
        val request = DavLock.buildLockCreateRequest(depth = LockDepth.ZERO)
        assertEquals("LOCK", request.method)
        assertEquals("0", request.header("Depth"))
        assertEquals("application/xml; charset=utf-8", request.header("Content-Type"))
        assertNull(request.header("Timeout"))
        assertTrue(request.hasBody)
        val expectedBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:lockinfo xmlns:D=\"DAV:\">" +
            "<D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:locktype><D:write/></D:locktype>" +
            "</D:lockinfo>"
        assertEquals(expectedBody, request.body)
        assertArrayEquals(expectedBody.toByteArray(Charsets.UTF_8), request.bodyBytes()!!)

        val withTimeout = DavLock.buildLockCreateRequest(
            depth = LockDepth.ZERO,
            timeoutSeconds = 300,
        )
        assertEquals("Second-300", withTimeout.header("Timeout"))
        assertEquals("0", withTimeout.header("Depth"))
        assertEquals("application/xml; charset=utf-8", withTimeout.header("Content-Type"))
        assertFalse(withTimeout.body!!.contains("<D:owner>"))
        assertEquals(DavLock.DEPTH_HEADER, withTimeout.headers.first().first)

        val infinity = DavLock.buildLockCreateRequest(
            depth = LockDepth.INFINITY,
            timeoutSeconds = DavLock.MAX_TIMEOUT_SECONDS,
        )
        assertEquals("infinity", infinity.header("Depth"))
        assertEquals("Second-4294967295", infinity.header("Timeout"))

        val owner = "A & B <tag> \"q\" 's' \u00e9"
        val owned = DavLock.buildLockCreateRequest(depth = LockDepth.ZERO, owner = owner)
        val expectedOwner = "A &amp; B &lt;tag&gt; &quot;q&quot; &apos;s&apos; \u00e9"
        assertTrue(owned.body!!.contains("<D:owner>$expectedOwner</D:owner>"))
        assertFalse(owned.body!!.contains("<tag>"))
        assertTrue(owned.body!!.endsWith("</D:owner></D:lockinfo>"))

        // Owner is strictly plain text and bounded; no raw XML / controls.
        for (badOwner in listOf(
            "",
            "   ",
            "line\nbreak",
            "tab\there",
            "nul\u0000",
            "del\u007f",
            "unpaired\uD800",
            "x".repeat(DavLock.MAX_OWNER_CHARS + 1),
        )) {
            val e = assertThrows("owner should be rejected: $badOwner", IllegalArgumentException::class.java) {
                DavLock.buildLockCreateRequest(depth = LockDepth.ZERO, owner = badOwner)
            }
            assertTrue(e.message!!.isNotEmpty())
        }
        // Exact owner cap is accepted.
        val maxOwner = "o".repeat(DavLock.MAX_OWNER_CHARS)
        assertTrue(
            DavLock.buildLockCreateRequest(depth = LockDepth.ZERO, owner = maxOwner)
                .body!!.contains("<D:owner>$maxOwner</D:owner>"),
        )

        // Timeout request bounds: reject 0, negative, overflow and Long extremes.
        for (badTimeout in listOf(0L, -1L, -300L, DavLock.MAX_TIMEOUT_SECONDS + 1L, Long.MAX_VALUE)) {
            assertThrows("timeout should be rejected: $badTimeout", IllegalArgumentException::class.java) {
                DavLock.buildLockCreateRequest(depth = LockDepth.ZERO, timeoutSeconds = badTimeout)
            }
        }
        assertEquals("Second-1", DavLock.buildLockCreateRequest(depth = LockDepth.ZERO, timeoutSeconds = 1).header("Timeout"))
    }

    @Test
    fun validatesDepthAndTimeoutHeadersStrictly() {
        assertEquals(LockDepth.ZERO, DavLock.parseDepthHeader("0"))
        assertEquals(LockDepth.ZERO, DavLock.parseDepthHeader(" 0 "))
        assertEquals(LockDepth.INFINITY, DavLock.parseDepthHeader("infinity"))
        assertEquals(LockDepth.INFINITY, DavLock.parseDepthHeader(" infinity "))
        // ABNF literals are case-insensitive (RFC 4918 §10.2 / RFC 5234 §2.3).
        for (caseVariant in listOf("Infinity", "INFINITY", "InFiNiTy", " INFINITY ")) {
            assertEquals(LockDepth.INFINITY, DavLock.parseDepthHeader(caseVariant))
            assertEquals(LockDepth.INFINITY, DavLock.validateDepthHeader(caseVariant))
        }
        for (bad in listOf(
            null,
            "",
            " ",
            "\t0\t",
            "0\t",
            "1",
            "0 0",
            "infinity, 0",
            "0\n",
            "\u0000",
            "\u007f",
            "a".repeat(64),
        )) {
            assertNull("depth should be invalid: $bad", DavLock.parseDepthHeader(bad))
            if (bad != null) {
                assertThrows(IllegalArgumentException::class.java) {
                    DavLock.validateDepthHeader(bad)
                }
            }
        }
        assertEquals(LockDepth.ZERO, DavLock.validateDepthHeader("0"))

        assertEquals(LockTimeout.Seconds(1), DavLock.parseTimeout("Second-1"))
        assertEquals(LockTimeout.Seconds(1), DavLock.parseTimeout("  Second-1\n"))
        assertEquals(LockTimeout.Seconds(300), DavLock.parseTimeout("Second-300"))
        assertEquals(LockTimeout.Seconds(DavLock.MAX_TIMEOUT_SECONDS), DavLock.parseTimeout("Second-4294967295"))
        assertEquals(LockTimeout.Infinite, DavLock.parseTimeout("Infinite"))
        assertEquals("Second-300", DavLock.formatTimeoutSeconds(300))
        assertEquals("Infinite", DavLock.formatTimeout(LockTimeout.Infinite))
        assertEquals("Second-60", DavLock.formatTimeout(LockTimeout.Seconds(60)))

        // ABNF literals are case-insensitive (RFC 4918 §10.7 / RFC 5234 §2.3).
        for (caseVariant in listOf(
            "second-60",
            "SECOND-60",
            "SeCoNd-60",
            "infinite",
            "INFINITE",
            "  second-30\n",
        )) {
            assertNotNull("case variant should be accepted: $caseVariant", DavLock.parseTimeout(caseVariant))
        }
        assertEquals(LockTimeout.Seconds(60), DavLock.parseTimeout("second-60"))
        assertEquals(LockTimeout.Infinite, DavLock.parseTimeout("INFINITE"))

        for (bad in listOf(
            null,
            "",
            " ",
            "Second-",
            "Second-0",
            "second-0",
            "Second-00",
            "Second--1",
            "Second-+1",
            "Second-4294967296",
            "Second-99999999999",
            "Second-1x",
            "Infinite, Second-60",
            "Second-60\r\nX: y",
            "Second-\u0000",
            "Second-1\u000B",
            "\u000BSecond-1",
            "\u000CSecond-1",
            "Second-1\u000C",
            "Second-1\u001C",
            "\u001FSecond-1",
            "Second-1\u007F",
            "Second-1\u0000",
            "x".repeat(64),
        )) {
            assertNull("timeout should be invalid: $bad", DavLock.parseTimeout(bad))
        }
        assertThrows(IllegalArgumentException::class.java) { DavLock.formatTimeoutSeconds(0) }
        assertThrows(IllegalArgumentException::class.java) { DavLock.formatTimeoutSeconds(-1) }
        assertThrows(IllegalArgumentException::class.java) { DavLock.formatTimeoutSeconds(DavLock.MAX_TIMEOUT_SECONDS + 1) }
        assertThrows(IllegalArgumentException::class.java) { LockTimeout.Seconds(0) }

        assertEquals(listOf(LockTimeout.Infinite), DavLock.parseTimeoutHeader("Infinite"))
        assertEquals(
            listOf(LockTimeout.Infinite, LockTimeout.Seconds(4100000000L)),
            DavLock.parseTimeoutHeader("Infinite, Second-4100000000"),
        )
        assertEquals(
            listOf(LockTimeout.Seconds(300)),
            DavLock.parseTimeoutHeader(" \tSecond-300\t "),
        )
        assertEquals(
            listOf(LockTimeout.Seconds(60), LockTimeout.Infinite),
            DavLock.parseTimeoutHeader("second-60, INFINITE"),
        )
        assertEquals(
            "Infinite, Second-60",
            DavLock.validateTimeoutHeader("Infinite,Second-60"),
        )
        assertEquals("Second-60", DavLock.validateTimeoutHeader("Second-60"))
        assertEquals(
            "Second-60",
            DavLock.formatTimeoutHeader(listOf(LockTimeout.Seconds(60))),
        )
        for (badHeader in listOf(
            null,
            "",
            " ",
            ",",
            "Second-60,",
            ",Second-60",
            "Second-60,,Second-30",
            "Infinite, ",
            "Second-0",
            "second-0",
            "Second-4294967296",
            "Second-60\r\nX-Evil: 1",
            "Second-60\u0000",
            "Second-60\u000B",
            "Second-60\u000C",
            "Second-60\u001C",
            "Second-60\u001F",
            "Second-60\u007F",
            (1..DavLock.MAX_TIMEOUT_TYPES + 1).joinToString(",") { "Second-60" },
            "Second-" + "9".repeat(DavLock.MAX_TIMEOUT_HEADER_CHARS),
        )) {
            assertNull("timeout header should be invalid: $badHeader", DavLock.parseTimeoutHeader(badHeader))
        }
        assertThrows(IllegalArgumentException::class.java) { DavLock.validateTimeoutHeader("Second-0") }
        assertThrows(IllegalArgumentException::class.java) { DavLock.formatTimeoutHeader(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            DavLock.formatTimeoutHeader(List(DavLock.MAX_TIMEOUT_TYPES + 1) { LockTimeout.Infinite })
        }
    }

    @Test
    fun buildsRefreshAndUnlockRequestsWithStrictTokens() {
        val refresh = DavLock.buildLockRefreshRequest(token, timeoutSeconds = 120)
        assertEquals("LOCK", refresh.method)
        assertNull(refresh.body)
        assertFalse(refresh.hasBody)
        assertNull(refresh.bodyBytes())
        assertEquals("(<$token>)", refresh.header("If"))
        assertEquals("Second-120", refresh.header("Timeout"))
        assertNull(refresh.header("Content-Type"))
        assertNull(refresh.header("Depth"))
        assertNull(refresh.header("Lock-Token"))

        val refreshNoTimeout = DavLock.buildLockRefreshRequest("<$token>")
        assertEquals("(<$token>)", refreshNoTimeout.header("If"))
        assertNull(refreshNoTimeout.header("Timeout"))
        assertNull(refreshNoTimeout.body)

        val refreshOpaque = DavLock.buildLockRefreshRequest(opaqueToken)
        assertEquals("(<$opaqueToken>)", refreshOpaque.header("If"))

        val unlock = DavLock.buildUnlockRequest(token)
        assertEquals("UNLOCK", unlock.method)
        assertNull(unlock.body)
        assertNull(unlock.header("Content-Type"))
        assertNull(unlock.header("If"))
        assertEquals("<$token>", unlock.header("Lock-Token"))
        assertEquals(1, unlock.headers.size)
        assertEquals("Lock-Token", unlock.headers.single().first)

        assertEquals("<$opaqueToken>", DavLock.buildUnlockRequest("<$opaqueToken>").header("Lock-Token"))

        // Valid absolute-URI Coded-URL token formats (RFC 4918 §6.5/§10.1).
        for (validUri in listOf(
            token,
            opaqueToken,
            httpToken,
            "http://dav.example.com/lock/token",
            "ftp://host/token?x=1",
            "custom+scheme:abc/def",
            "mailto:user@example.com",
            "https://dav.example.com/locks/a%20b",
            "urn:uuid:%41%42%2f",
            "opaquelocktoken:a%2Fb",
        )) {
            val hdr = DavLock.formatLockTokenHeader(validUri)
            assertEquals("<$validUri>", hdr)
            assertEquals(validUri, DavLock.parseLockTokenHeader(hdr))
            assertEquals(validUri, DavLock.validateLockToken(validUri))
            assertEquals(validUri, DavLock.validateLockToken(hdr))
            assertTrue(DavLock.isValidLockToken(validUri))
            assertTrue(DavLock.isValidLockToken(hdr))
            assertEquals(validUri, DavLock.parseLockTokenHeaders(listOf(hdr)))
            assertEquals(validUri, DavLock.buildUnlockRequest(hdr).header("Lock-Token")!!.substring(1).dropLast(1))
            val conditional = DavConditional.formatLockToken(validUri)
            assertEquals(conditional, hdr)
            assertEquals(DavConditional.validateLockToken(validUri), DavLock.validateLockToken(validUri))
        }
        assertEquals("Lock-Token", DavLock.LOCK_TOKEN_HEADER)
        assertEquals("urn:uuid:abc", DavLock.parseLockTokenHeader(" \t<urn:uuid:abc>\t "))

        // rclone numeric tokens and malformed/unsafe values are rejected by
        // both this module and DavConditional (strictness parity).
        val badTokens = listOf(
            "",
            "<>",
            "1798727694",
            "<1798727694>",
            "<" + token,
            "$token>",
            "<$token",
            "opaquelocktoken:",
            "no-scheme-token",
            "opaquelocktoken:has space",
            "opaquelocktoken:has\ttab",
            "opaquelocktoken:has\nnewline",
            "opaquelocktoken:has\r\nnewline",
            "opaquelocktoken:has\u0000nul",
            "opaquelocktoken:has\u007fdel",
            "opaquelocktoken:<nested>",
            "opaquelocktoken:tok#frag",
            "urn:uuid:abc#frag",
            "https://dav.example.com/lock#frag",
            "1urn:uuid:abc",
            "urn:uuid:abc euros",
            // RFC 3986 §2.1 pct-encoded requires two HEXDIG after '%'.
            "urn:a%",
            "urn:a%2",
            "urn:a%ZZ",
            "urn:a%2G",
            "urn:a%g0",
            "https://dav.example.com/lock%",
            "https://dav.example.com/lock%2",
            "opaquelocktoken:%",
            "urn:a%%20",
            "urn:a%2f%zz",
            "opaquelocktoken:" + "a".repeat(DavLock.MAX_LOCK_TOKEN_CHARS),
            "opaquelocktoken:" + "a".repeat(DavLock.MAX_LOCK_TOKEN_CHARS + 1),
        )
        for (bad in badTokens) {
            assertFalse("should be invalid: $bad", DavLock.isValidLockToken(bad))
            assertThrows("DavLock should reject: $bad", IllegalArgumentException::class.java) {
                DavLock.formatLockTokenHeader(bad)
            }
            assertThrows("DavLock should reject: $bad", IllegalArgumentException::class.java) {
                DavLock.validateLockToken(bad)
            }
            assertThrows("DavConditional parity should reject: $bad", IllegalArgumentException::class.java) {
                DavConditional.formatLockToken(bad)
            }
            assertThrows(IllegalArgumentException::class.java) { DavLock.buildUnlockRequest(bad) }
            assertThrows(IllegalArgumentException::class.java) { DavLock.buildLockRefreshRequest(bad) }
        }
        // Header parser specifically requires the enclosing Coded-URL brackets.
        for (badHeader in listOf(
            null,
            "",
            " ",
            token,
            opaqueToken,
            "1798727694",
            "<1798727694>",
            "<$token> extra",
            "<$token><$token>",
            "<<$token>>",
            "<urn:uuid:abc#frag>",
            "<urn:a%>",
            "<urn:a%ZZ>",
            "<urn:uuid:a b>",
            "<urn:uuid:a\r\nX: y>",
            "<urn:uuid:a\u0000b>",
            "<" + "a".repeat(DavLock.MAX_LOCK_TOKEN_CHARS + 1) + ">",
        )) {
            assertNull("Lock-Token header should be invalid: $badHeader", DavLock.parseLockTokenHeader(badHeader))
        }
        assertNull(DavLock.parseLockTokenHeaders(null))
        assertNull(DavLock.parseLockTokenHeaders(emptyList()))
        assertNull(DavLock.parseLockTokenHeaders(listOf("<$token>", "<$opaqueToken>")))
        // Exact token cap accepted inside brackets.
        val maxToken = "urn:" + "a".repeat(DavLock.MAX_LOCK_TOKEN_CHARS - "urn:".length)
        assertEquals(DavLock.MAX_LOCK_TOKEN_CHARS, maxToken.length)
        assertEquals(maxToken, DavLock.parseLockTokenHeader("<$maxToken>"))

        assertThrows(IllegalArgumentException::class.java) {
            DavLock.buildLockRefreshRequest(token, timeoutSeconds = 0)
        }
    }

    @Test
    fun parsesTypicalLockDiscoveryWithPropWrapperAndPrefixes() {
        val xml = lockInfoXml()
        val parsed = DavLock.parseLockDiscovery(xml)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.locks.size)
        val lock = parsed.singleOrNull()!!
        assertEquals(LockScope.EXCLUSIVE, lock.scope)
        assertEquals(LockType.WRITE, lock.type)
        assertEquals(LockDepth.ZERO, lock.depth)
        assertEquals("Jane & <b>", lock.owner)
        assertEquals(LockTimeout.Seconds(3600), lock.timeout)
        assertEquals(token, lock.token)
        assertEquals("/dav/a.txt", lock.lockRootHref)
        assertEquals(LockTimeout.Seconds(3600), parsed.locks[0].timeout)
        assertFalse(parsed.isEmpty)

        // Direct lockdiscovery root with default namespace.
        val defaultNs = "<?xml version=\"1.0\"?><lockdiscovery xmlns=\"DAV:\">" +
            "<activelock><lockscope><exclusive/></lockscope>" +
            "<locktype><write/></locktype><depth>infinity</depth>" +
            "<locktoken><href>$opaqueToken</href></locktoken>" +
            "</activelock></lockdiscovery>"
        val direct = DavLock.parseLockDiscovery(defaultNs)!!
        val directLock = direct.singleOrNull()!!
        assertEquals(LockDepth.INFINITY, directLock.depth)
        assertEquals(opaqueToken, directLock.token)
        assertNull(directLock.owner)
        assertNull(directLock.timeout)
        assertNull(directLock.lockRootHref)

        // Arbitrary prefix and non-default DAV binding.
        val prefixed = lockInfoXml(prefix = "L", ownerXml = "")
        val parsedPrefixed = DavLock.parseLockDiscovery(prefixed)!!
        assertEquals(token, parsedPrefixed.singleOrNull()!!.token)

        // Comments, CDATA, XML entities and numeric entities are handled safely.
        val comments = "<?xml version=\"1.0\"?><!-- before -->" +
            "<D:lockdiscovery xmlns:D=\"DAV:\"><!-- mid -->" +
            "<D:activelock>" +
            "<D:lockscope><D:shared/></D:lockscope>" +
            "<D:locktype><D:write/></D:locktype>" +
            "<D:depth>0</D:depth>" +
            "<D:owner><![CDATA[<tag>&raw]]> &#65; &quot;q&quot;</D:owner>" +
            "<D:timeout>Infinite</D:timeout>" +
            "<D:locktoken><D:href>$httpToken</D:href></D:locktoken>" +
            "<D:lockroot><D:href>https://example.com/dav/x?y=1</D:href></D:lockroot>" +
            "</D:activelock></D:lockdiscovery>"
        val parsedComments = DavLock.parseLockDiscovery(comments)!!
        val cLock = parsedComments.singleOrNull()!!
        assertEquals(LockScope.SHARED, cLock.scope)
        assertEquals("<tag>&raw A \"q\"", cLock.owner)
        assertEquals(LockTimeout.Infinite, cLock.timeout)
        assertEquals(httpToken, cLock.token)
        assertEquals("https://example.com/dav/x?y=1", cLock.lockRootHref)
    }

    @Test
    fun parsesMultipleActiveLocksAndZeroLocks() {
        val empty = DavLock.parseLockDiscovery(discoveryXml())
        assertNotNull(empty)
        assertTrue(empty!!.isEmpty)
        assertNull(empty.singleOrNull())
        assertEquals(empty, DavLock.parseLockDiscovery("<D:lockdiscovery xmlns:D=\"DAV:\"/>"))

        val xml = discoveryXml(
            activeLockXml(scope = "exclusive", depth = "0", timeout = "Second-60", tokenHref = token),
            activeLockXml(scope = "shared", depth = "infinity", timeout = "Infinite", tokenHref = opaqueToken),
            activeLockXml(
                scope = "shared",
                depth = "0",
                tokenHref = httpToken,
                ownerXml = "<D:owner><D:href>mailto:user@example.com</D:href></D:owner>",
                lockRoot = "https://dav.example.com/a%20b.txt",
                extra = "<X:extension xmlns:X=\"urn:example:ext\">ignored</X:extension>",
            ),
        )
        val parsed = DavLock.parseLockDiscovery(xml)!!
        assertEquals(3, parsed.locks.size)
        assertEquals(
            listOf(token, opaqueToken, httpToken),
            parsed.locks.map { it.token },
        )
        assertEquals(
            listOf(LockScope.EXCLUSIVE, LockScope.SHARED, LockScope.SHARED),
            parsed.locks.map { it.scope },
        )
        assertEquals(
            listOf(LockDepth.ZERO, LockDepth.INFINITY, LockDepth.ZERO),
            parsed.locks.map { it.depth },
        )
        assertEquals(LockTimeout.Seconds(60), parsed.locks[0].timeout)
        assertEquals(LockTimeout.Infinite, parsed.locks[1].timeout)
        assertNull(parsed.locks[0].owner)
        assertEquals("mailto:user@example.com", parsed.locks[2].owner)
        assertEquals("https://dav.example.com/a%20b.txt", parsed.locks[2].lockRootHref)
        assertEquals(1, parsed.locks.count { it.scope == LockScope.EXCLUSIVE })

        // Fields in any order, empty owner present, locktoken href wrapped in
        // angle brackets (escaped) is normalized to the bare token.
        val reordered = "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock>" +
            "<D:lockroot><D:href>/x</D:href></D:lockroot>" +
            "<D:owner/>" +
            "<D:locktoken><D:href>&lt;$token&gt;</D:href></D:locktoken>" +
            "<D:timeout> Second-30 </D:timeout>" +
            "<D:depth>0</D:depth>" +
            "<D:locktype><D:write/></D:locktype>" +
            "<D:lockscope><D:exclusive/></D:lockscope>" +
            "</D:activelock></D:lockdiscovery>"
        val r = DavLock.parseLockDiscovery(reordered)!!.singleOrNull()!!
        assertEquals("", r.owner)
        assertEquals(token, r.token)
        assertEquals(LockTimeout.Seconds(30), r.timeout)
        assertEquals("/x", r.lockRootHref)

        // XML stream overload with BOM and UTF-8 owner.
        val streamXml = lockInfoXml(ownerXml = "<D:owner>Jos\u00e9</D:owner>").toByteArray(Charsets.UTF_8)
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + streamXml
        val fromStream = DavLock.parseLockDiscovery(ByteArrayInputStream(withBom))!!
        assertEquals("Jos\u00e9", fromStream.singleOrNull()!!.owner)
    }

    @Test
    fun lockDiscoveryRejectsInvalidTokensAndAmbiguousOrMalformedContent() {
        // rclone-shaped non-compliant token is rejected (href is a bare number).
        val rclone = discoveryXml(
            activeLockXml(scope = "exclusive", depth = "0", timeout = "Second-60", tokenHref = "1798727694"),
        )
        assertNull(DavLock.parseLockDiscovery(rclone))
        assertNull(DavLock.parseLockDiscovery(lockInfoXml(tokenHref = "1798727694")))

        // Structural / ambiguity failures.
        val badDocs = listOf(
            lockInfoXml(tokenHref = ""),
            discoveryXml(activeLockXml(tokenHref = null)),
            discoveryXml(activeLockXml(scope = "exclusive", type = "read")),
            discoveryXml(activeLockXml(scope = "bogus")),
            discoveryXml(activeLockXml(depth = "1")),
            discoveryXml(activeLockXml(depth = "infinity, 0")),
            discoveryXml(activeLockXml(timeout = "Second-0")),
            discoveryXml(activeLockXml(timeout = "second-0")),
            discoveryXml(activeLockXml(timeout = "Second-4294967296")),
            discoveryXml(activeLockXml(timeout = "Second-abc")),
            discoveryXml(activeLockXml(timeout = "Infinite, Second-60")),
            discoveryXml(activeLockXml(timeout = "Second-1\u000B")),
            discoveryXml(activeLockXml(tokenHref = "urn:a%")),
            discoveryXml(activeLockXml(tokenHref = "urn:a%ZZ")),
            discoveryXml(activeLockXml(tokenHref = "urn:a%2")),
            discoveryXml(activeLockXml(extra = "<D:owner>dup</D:owner>", ownerXml = "<D:owner>first</D:owner>")),
            discoveryXml(activeLockXml(extra = "<D:depth>0</D:depth>")),
            discoveryXml(activeLockXml(extra = "<D:lockroot><D:href>/dup</D:href></D:lockroot>", lockRoot = "/first")),
            discoveryXml(activeLockXml(extra = "<D:timeout>Second-10</D:timeout>", timeout = "Second-20")),
            discoveryXml(activeLockXml(extra = "<D:locktoken><D:href>$opaqueToken</D:href></D:locktoken>")),
            discoveryXml(activeLockXml(scope = "shared", extra = "<D:lockscope><D:shared/></D:lockscope>")),
            discoveryXml(
                "<D:activelock><D:lockscope><D:exclusive/><D:shared/></D:lockscope>" +
                    "<D:locktype><D:write/></D:locktype><D:depth>0</D:depth>" +
                    "<D:locktoken><D:href>$token</D:href></D:locktoken></D:activelock>",
            ),
            discoveryXml(
                "<D:activelock><D:lockscope><D:exclusive/></D:lockscope>" +
                    "<D:locktype><D:write/></D:locktype><D:depth>0</D:depth>" +
                    "<D:locktoken><D:href>$token</D:href><D:href>$opaqueToken</D:href></D:locktoken></D:activelock>",
            ),
            discoveryXml(
                "<D:activelock><D:lockscope><D:exclusive/></D:lockscope>" +
                    "<D:locktype><D:write/></D:locktype><D:depth>0</D:depth>" +
                    "<D:locktoken>$token</D:locktoken></D:activelock>",
            ),
            discoveryXml(
                activeLockXml(lockRoot = "x".repeat(DavLock.MAX_HREF_CHARS + 1)),
            ),
            discoveryXml(activeLockXml(lockRoot = "bad\nhref")),
            discoveryXml(activeLockXml(lockRoot = "bad href")),
            discoveryXml(activeLockXml(ownerXml = "<D:owner>${"x".repeat(DavLock.MAX_OWNER_CHARS + 1)}</D:owner>")),
            // Wrong namespace / unbound prefix / wrong root.
            "<D:prop xmlns:D=\"urn:not-dav\"><D:lockdiscovery/></D:prop>",
            "<D:lockdiscovery/>",
            "<prop xmlns=\"DAV:\"><lockdiscovery xmlns=\"urn:x\"/></prop>",
            "<prop xmlns=\"DAV:\"><lockdiscovery/><lockdiscovery/></prop>",
            "<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery/></D:prop><extra/>",
            "not xml",
            "",
            "   ",
            "<!-- only comment -->",
            "<D:lockdiscovery xmlns:D=\"DAV:\">",
            "<D:lockdiscovery xmlns:D=\"DAV:\"></D:lockdiscovery",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\">text<D:activelock/></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><!-- unclosed",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><![CDATA[unclosed</D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock a=\"1\" a=\"2\"/></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock a='1/></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:owner>&bogus;</D:owner></D:activelock></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:owner>a & b</D:owner></D:activelock></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:owner>&#0;</D:owner></D:activelock></D:lockdiscovery>",
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:owner>&#xD800;</D:owner></D:activelock></D:lockdiscovery>",
        )
        for (bad in badDocs) {
            assertNull("should reject: $bad", DavLock.parseLockDiscovery(bad))
        }
        // Wrong-namespace root with unbound prefix.
        assertNull(DavLock.parseLockDiscovery("<X:lockdiscovery><X:activelock/></X:lockdiscovery>"))
        // No exception leaks for null-ish/odd input.
        assertEquals(LockErrorResult.NONE, DavLock.parseLockError("not xml"))
        assertNull(DavLock.parseLockDiscovery("<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype><D:depth>0</D:depth><D:locktoken><D:href>urn:uuid:a b</D:href></D:locktoken></D:activelock></D:lockdiscovery>"))
    }

    @Test
    fun lockDiscoveryEnforcesXmlSecurityAndBounds() {
        // DTD / internal entities / external entity references rejected.
        val dtd = "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" +
            "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock><D:owner>&xxe;</D:owner></D:activelock></D:lockdiscovery>"
        assertNull(DavLock.parseLockDiscovery(dtd))
        assertNull(
            DavLock.parseLockDiscovery(
                "<!DOCTYPE lockdiscovery SYSTEM \"http://evil.example/x.dtd\"><D:lockdiscovery xmlns:D=\"DAV:\"/>",
            ),
        )
        assertNull(DavLock.parseLockDiscovery("<!ENTITY a \"b\"><D:lockdiscovery xmlns:D=\"DAV:\"/>"))
        assertNull(
            DavLock.parseLockDiscovery(
                "<!ELEMENT x ANY><D:lockdiscovery xmlns:D=\"DAV:\"/>",
            ),
        )

        // Depth cap: nesting under owner beyond MAX_XML_DEPTH is rejected.
        val deepOwner = "<D:owner>" + "<D:a>".repeat(DavLock.MAX_XML_DEPTH + 1) +
            "x" + "</D:a>".repeat(DavLock.MAX_XML_DEPTH + 1) + "</D:owner>"
        val deep = discoveryXml(activeLockXml(ownerXml = deepOwner))
        assertNull(DavLock.parseLockDiscovery(deep))

        // Node count cap.
        val manyNodes = "<D:owner>" + "<D:a/>".repeat(DavLock.MAX_XML_NODES + 1) + "</D:owner>"
        assertNull(DavLock.parseLockDiscovery(discoveryXml(activeLockXml(ownerXml = manyNodes))))

        // Char/byte caps for String and InputStream.
        val huge = discoveryXml(activeLockXml(ownerXml = "<D:owner>${"a".repeat(DavLock.MAX_XML_CHARS)}</D:owner>"))
        assertTrue(huge.length > DavLock.MAX_XML_CHARS)
        assertNull(DavLock.parseLockDiscovery(huge))
        assertNull(DavLock.parseLockDiscovery(object : InputStream() {
            private var remaining = DavLock.MAX_XML_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) '<'.code else -1
        }))
        // Invalid UTF-8 byte sequence in stream rejected.
        assertNull(DavLock.parseLockDiscovery(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28.toByte()))))
        // Throwing stream is contained fail-safe.
        assertNull(
            DavLock.parseLockDiscovery(object : InputStream() {
                override fun read(): Int = throw java.io.IOException("boom")
            }),
        )
        // Valid stream at normal size accepted.
        val valid = discoveryXml(activeLockXml(ownerXml = "<D:owner>ok</D:owner>")).toByteArray()
        assertEquals("ok", DavLock.parseLockDiscovery(ByteArrayInputStream(valid))!!.singleOrNull()!!.owner)

        // Exact owner boundary (1024 accepted, 1025 rejected).
        val maxOwner = "o".repeat(DavLock.MAX_OWNER_CHARS)
        assertEquals(
            maxOwner,
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(ownerXml = "<D:owner>$maxOwner</D:owner>")))!!
                .singleOrNull()!!.owner,
        )
        assertNull(
            DavLock.parseLockDiscovery(
                discoveryXml(activeLockXml(ownerXml = "<D:owner>${maxOwner}o</D:owner>")),
            ),
        )

        // Valid percent-encoding accepted; malformed/truncated escapes rejected
        // in lockroot hrefs (RFC 3986 §2.1).
        assertEquals(
            "/dav/a%20b.txt",
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(lockRoot = "/dav/a%20b.txt")))!!
                .singleOrNull()!!.lockRootHref,
        )
        for (badRoot in listOf("/dav/%ZZ", "/dav/%", "/dav/%2", "/dav/a%2G")) {
            assertNull(
                "lockroot should reject malformed percent escape: $badRoot",
                DavLock.parseLockDiscovery(discoveryXml(activeLockXml(lockRoot = badRoot))),
            )
            assertNull(
                "prop-wrapper lockroot should reject malformed percent escape: $badRoot",
                DavLock.parseLockDiscovery(lockInfoXml(lockRoot = badRoot)),
            )
        }

        // Exact href boundary.
        val maxHref = "/" + "h".repeat(DavLock.MAX_HREF_CHARS - 1)
        assertEquals(
            maxHref,
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(lockRoot = maxHref)))!!
                .singleOrNull()!!.lockRootHref,
        )
        assertNull(
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(lockRoot = "${maxHref}h"))),
        )

        // Exact token boundary inside XML href (brackets/bare both validated).
        val maxToken = "urn:" + "t".repeat(DavLock.MAX_LOCK_TOKEN_CHARS - "urn:".length)
        assertEquals(
            maxToken,
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(tokenHref = maxToken)))!!
                .singleOrNull()!!.token,
        )
        assertNull(
            DavLock.parseLockDiscovery(discoveryXml(activeLockXml(tokenHref = "${maxToken}t"))),
        )

        // Active lock count boundary.
        val maxLocks = (1..DavLock.MAX_ACTIVE_LOCKS).joinToString("") {
            activeLockXml(scope = if (it % 2 == 0) "shared" else "exclusive", depth = "0")
        }
        assertEquals(
            DavLock.MAX_ACTIVE_LOCKS,
            DavLock.parseLockDiscovery(discoveryXml(maxLocks)).let { it!!.locks.size },
        )
        val tooMany = maxLocks + activeLockXml()
        assertNull(DavLock.parseLockDiscovery(discoveryXml(tooMany)))
    }

    @Test
    fun parsesSupportedLockAndDerivesCapabilityFailClosed() {
        val both = "<D:prop xmlns:D=\"DAV:\"><D:supportedlock>" +
            "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>" +
            "<D:lockentry><D:lockscope><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>" +
            "</D:supportedlock></D:prop>"
        val info = DavLock.parseSupportedLock(both)!!
        assertEquals(
            listOf(
                LockEntry(LockScope.EXCLUSIVE, LockType.WRITE),
                LockEntry(LockScope.SHARED, LockType.WRITE),
            ),
            info.entries,
        )
        assertEquals(setOf(LockScope.EXCLUSIVE, LockScope.SHARED), info.writeScopes)
        assertTrue(info.supportsExclusiveWrite)
        assertTrue(info.supportsSharedWrite)
        assertTrue(DavLock.supportsExclusiveWriteLock(info))
        assertTrue(DavLock.supportsLockCoordination(info, unlockSupported = true, lockDiscoverySupported = true))
        assertFalse(DavLock.supportsLockCoordination(info, unlockSupported = false, lockDiscoverySupported = true))
        assertFalse(DavLock.supportsLockCoordination(info, unlockSupported = true, lockDiscoverySupported = false))
        assertFalse(DavLock.supportsLockCoordination(info, unlockSupported = true, lockDiscoverySupported = null))
        assertFalse(DavLock.supportsLockCoordination(null, unlockSupported = true, lockDiscoverySupported = true))

        // Direct root, default namespace, arbitrary prefix, whitespace/comments.
        val direct = "<supportedlock xmlns=\"DAV:\"><!-- c -->" +
            "<lockentry><locktype><write/></locktype><lockscope><exclusive/></lockscope></lockentry>" +
            "</supportedlock>"
        val directInfo = DavLock.parseSupportedLock(direct)!!
        assertTrue(directInfo.supportsExclusiveWrite)
        assertFalse(directInfo.supportsSharedWrite)

        // Shared-only fails closed for exclusive capability.
        val sharedOnly = "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry>" +
            "<D:lockscope><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype>" +
            "</D:lockentry></D:supportedlock>"
        val sharedInfo = DavLock.parseSupportedLock(sharedOnly)!!
        assertFalse(sharedInfo.supportsExclusiveWrite)
        assertTrue(sharedInfo.supportsSharedWrite)
        assertFalse(DavLock.supportsLockCoordination(sharedInfo, unlockSupported = true, lockDiscoverySupported = true))

        // Empty supportedlock is valid but capability is false.
        val empty = DavLock.parseSupportedLock("<D:supportedlock xmlns:D=\"DAV:\"/>")!!
        assertTrue(empty.isEmpty)
        assertFalse(DavLock.supportsExclusiveWriteLock(empty))
        assertFalse(DavLock.supportsLockCoordination(empty, true, true))

        // Unknown lock type entry is ignored for write capability.
        val readEntry = "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry>" +
            "<D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:read/></D:locktype>" +
            "</D:lockentry></D:supportedlock>"
        val readInfo = DavLock.parseSupportedLock(readEntry)!!
        assertTrue(readInfo.isEmpty)
        assertFalse(DavLock.supportsExclusiveWriteLock(readInfo))

        // InputStream overload.
        val streamInfo = DavLock.parseSupportedLock(ByteArrayInputStream(both.toByteArray()))!!
        assertTrue(streamInfo.supportsExclusiveWrite)

        // Exact MAX_LOCK_ENTRIES accepted; every lockentry (including ignored
        // non-write / unknown-type entries) counts toward the cap.
        val writeEntry = "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:locktype><D:write/></D:locktype></D:lockentry>"
        val readEntryXml = "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:locktype><D:read/></D:locktype></D:lockentry>"
        val exactMax = "<D:supportedlock xmlns:D=\"DAV:\">" +
            writeEntry.repeat(DavLock.MAX_LOCK_ENTRIES) + "</D:supportedlock>"
        assertEquals(
            DavLock.MAX_LOCK_ENTRIES,
            DavLock.parseSupportedLock(exactMax)!!.entries.size,
        )
        val ignoredExactMax = "<D:supportedlock xmlns:D=\"DAV:\">" +
            readEntryXml.repeat(DavLock.MAX_LOCK_ENTRIES) + "</D:supportedlock>"
        val ignoredParsed = DavLock.parseSupportedLock(ignoredExactMax)!!
        assertTrue(ignoredParsed.isEmpty)
        val mixedExactMax = "<D:supportedlock xmlns:D=\"DAV:\">" + writeEntry +
            readEntryXml.repeat(DavLock.MAX_LOCK_ENTRIES - 1) + "</D:supportedlock>"
        assertEquals(1, DavLock.parseSupportedLock(mixedExactMax)!!.entries.size)
        assertNull(
            DavLock.parseSupportedLock(
                "<D:supportedlock xmlns:D=\"DAV:\">" +
                    readEntryXml.repeat(DavLock.MAX_LOCK_ENTRIES + 1) + "</D:supportedlock>",
            ),
        )
        assertNull(
            DavLock.parseSupportedLock(
                "<D:supportedlock xmlns:D=\"DAV:\">" + writeEntry +
                    readEntryXml.repeat(DavLock.MAX_LOCK_ENTRIES) + "</D:supportedlock>",
            ),
        )

        for (bad in listOf(
            "",
            "not xml",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry/></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:lockscope><D:exclusive/></D:lockscope></D:lockentry></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:lockscope/><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:lockscope><D:exclusive/><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/><D:write/></D:locktype></D:lockentry></D:supportedlock>",
            "<D:supportedlock xmlns:D=\"urn:x\"/>",
            "<D:prop xmlns:D=\"DAV:\"><D:supportedlock/><D:supportedlock/></D:prop>",
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry>",
            "<D:supportedlock xmlns:D=\"DAV:\">text</D:supportedlock>",
            "<!DOCTYPE x><D:supportedlock xmlns:D=\"DAV:\"/>",
            "<D:supportedlock xmlns:D=\"DAV:\">" +
                "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>"
                    .repeat(DavLock.MAX_LOCK_ENTRIES + 1) + "</D:supportedlock>",
        )) {
            assertNull("supportedlock should reject: $bad", DavLock.parseSupportedLock(bad))
        }
        assertNull(
            DavLock.parseSupportedLock(
                object : InputStream() {
                    override fun read(): Int = throw java.io.IOException("boom")
                },
            ),
        )
    }

    @Test
    fun parsesLockErrorConditionsAndHrefsFailSafe() {
        val submitted = "<?xml version=\"1.0\"?><D:error xmlns:D=\"DAV:\">" +
            "<D:lock-token-submitted><D:href>/workspace/webdav/</D:href>" +
            "<D:href>https://example.com/dav/a</D:href></D:lock-token-submitted>" +
            "<D:unknown-condition/><X:other xmlns:X=\"urn:x\"><X:href>/no</X:href></X:other>" +
            "</D:error>"
        val r1 = DavLock.parseLockError(submitted)
        assertTrue(r1.isDavError)
        assertEquals(setOf(LockErrorCondition.LOCK_TOKEN_SUBMITTED), r1.conditions)
        assertTrue(r1.has(LockErrorCondition.LOCK_TOKEN_SUBMITTED))
        assertEquals(listOf("/workspace/webdav/", "https://example.com/dav/a"), r1.hrefs)
        assertEquals(
            listOf("/workspace/webdav/", "https://example.com/dav/a"),
            r1.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED),
        )
        assertTrue(r1.hrefsFor(LockErrorCondition.NO_CONFLICTING_LOCK).isEmpty())

        val conflict = "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
            "<D:href>/dav/a.txt</D:href></D:no-conflicting-lock></D:error>"
        val r2 = DavLock.parseLockError(conflict)
        assertTrue(r2.isDavError)
        assertEquals(setOf(LockErrorCondition.NO_CONFLICTING_LOCK), r2.conditions)
        assertEquals(listOf("/dav/a.txt"), r2.hrefs)
        assertEquals(listOf("/dav/a.txt"), r2.hrefsFor(LockErrorCondition.NO_CONFLICTING_LOCK))

        // no-conflicting-lock allows zero hrefs (§16 (href)*).
        val conflictNoHref = "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock/></D:error>"
        assertEquals(
            setOf(LockErrorCondition.NO_CONFLICTING_LOCK),
            DavLock.parseLockError(conflictNoHref).conditions,
        )

        val matches = "<D:error xmlns:D=\"DAV:\"><D:lock-token-matches-request-uri/></D:error>"
        val matchesResult = DavLock.parseLockError(matches)
        assertTrue(matchesResult.isDavError)
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            matchesResult.conditions,
        )
        assertTrue(matchesResult.hrefs.isEmpty())

        // Non-standard `no-such-lock` is not an RFC 4918 §16 condition; it is
        // ignored as an unrecognized child (§14.5/§17), but the error body is
        // still a structurally valid DAV:error with one child element.
        val noSuch = "<D:error xmlns:D=\"DAV:\"><D:no-such-lock/></D:error>"
        val noSuchResult = DavLock.parseLockError(noSuch)
        assertTrue(noSuchResult.isDavError)
        assertTrue(noSuchResult.conditions.isEmpty())
        assertTrue(noSuchResult.hrefs.isEmpty())

        // Multiple recognized conditions and per-condition href association.
        val multi = "<error xmlns=\"DAV:\">" +
            "<lock-token-submitted><href>/a</href></lock-token-submitted>" +
            "<no-conflicting-lock><href>/b</href><href>/c</href></no-conflicting-lock>" +
            "<foo/>" +
            "</error>"
        val r3 = DavLock.parseLockError(multi)
        assertTrue(r3.isDavError)
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_SUBMITTED, LockErrorCondition.NO_CONFLICTING_LOCK),
            r3.conditions,
        )
        assertEquals(listOf("/a", "/b", "/c"), r3.hrefs)
        assertEquals(listOf("/a"), r3.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED))
        assertEquals(listOf("/b", "/c"), r3.hrefsFor(LockErrorCondition.NO_CONFLICTING_LOCK))

        // Valid percent-encoded error href accepted.
        val percentHref = "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
            "<D:href>/dav/a%20b.txt</D:href></D:lock-token-submitted></D:error>"
        val percentResult = DavLock.parseLockError(percentHref)
        assertTrue(percentResult.isDavError)
        assertEquals(listOf("/dav/a%20b.txt"), percentResult.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED))

        // InputStream overload.
        assertEquals(r1, DavLock.parseLockError(ByteArrayInputStream(submitted.toByteArray())))

        // Invalid/malformed/oversize/unknown bodies yield fail-safe empty result.
        val invalid = listOf(
            "",
            "   ",
            "not xml",
            "<html><body>423 Locked</body></html>",
            "<D:error xmlns:D=\"DAV:\">",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock></D:error>",
            "<D:error xmlns:D=\"urn:x\"><D:no-conflicting-lock/></D:error>",
            "<D:error xmlns:D=\"DAV:\">mixed<D:no-conflicting-lock/></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock/></D:error><extra/>",
            "<!DOCTYPE error><D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock/></D:error>",
            "<D:error xmlns:D=\"DAV:\">${"x".repeat(DavLock.MAX_XML_CHARS)}</D:error>",
            // §14.5 requires at least one child element.
            "<D:error xmlns:D=\"DAV:\"/>",
            "<D:error xmlns:D=\"DAV:\"></D:error>",
            // §16 lock-token-submitted requires href+.
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted/></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted></D:lock-token-submitted></D:error>",
            // Repeated condition missing required href is rejected.
            "<D:error xmlns:D=\"DAV:\">" +
                "<D:lock-token-submitted><D:href>/ok</D:href></D:lock-token-submitted>" +
                "<D:lock-token-submitted/></D:error>",
            // lock-token-matches-request-uri content must be empty.
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-matches-request-uri>" +
                "<D:href>/a</D:href></D:lock-token-matches-request-uri></D:error>",
            // Non-href / nested / invalid hrefs are rejected fail-closed.
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<X:href xmlns:X=\"urn:x\">/a</X:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
                "<D:other/></D:no-conflicting-lock></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>bad\nhref</D:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>${"h".repeat(DavLock.MAX_HREF_CHARS + 1)}</D:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>/dav/%ZZ</D:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>/dav/%</D:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>/dav/%2</D:href></D:lock-token-submitted></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
                "<D:href>/dav/a%2G</D:href></D:no-conflicting-lock></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
                "text<D:href>/a</D:href></D:no-conflicting-lock></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
                "<D:href><D:x/></D:href></D:no-conflicting-lock></D:error>",
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                (1..DavLock.MAX_ERROR_HREFS + 1).joinToString("") { "<D:href>/r$it</D:href>" } +
                "</D:lock-token-submitted></D:error>",
        )
        for (bad in invalid) {
            val result = DavLock.parseLockError(bad)
            assertFalse("should not be a valid DAV:error: $bad", result.isDavError)
            assertTrue(result.conditions.isEmpty())
            assertTrue(result.hrefs.isEmpty())
            assertTrue(result.hrefsByCondition.isEmpty())
            assertEquals(LockErrorResult.NONE, result)
        }
        assertEquals(
            LockErrorResult.NONE,
            DavLock.parseLockError(object : InputStream() {
                override fun read(): Int = throw java.io.IOException("boom")
            }),
        )

        // Exact href count boundary is accepted and maps to the condition.
        val exactHrefs = "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
            (1..DavLock.MAX_ERROR_HREFS).joinToString("") { "<D:href>/r$it</D:href>" } +
            "</D:lock-token-submitted></D:error>"
        val r5 = DavLock.parseLockError(exactHrefs)
        assertTrue(r5.isDavError)
        assertEquals(DavLock.MAX_ERROR_HREFS, r5.hrefs.size)
        assertEquals("/r1", r5.hrefs.first())
        assertEquals("/r${DavLock.MAX_ERROR_HREFS}", r5.hrefs.last())
        assertEquals(r5.hrefs, r5.hrefsFor(LockErrorCondition.LOCK_TOKEN_SUBMITTED))
    }

    @Test
    fun mapsHttpStatusesToExpectedLockErrorConditions() {
        assertEquals(
            setOf(
                LockErrorCondition.NO_CONFLICTING_LOCK,
                LockErrorCondition.LOCK_TOKEN_SUBMITTED,
            ),
            DavLock.expectedConditionsForHttpStatus(423),
        )
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            DavLock.expectedConditionsForHttpStatus(409),
        )
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            DavLock.expectedConditionsForHttpStatus(412),
        )
        for (status in listOf(200, 201, 204, 400, 403, 405, 501, 507)) {
            assertTrue(DavLock.expectedConditionsForHttpStatus(status).isEmpty())
        }
    }

    @Test
    fun parsesCaseInsensitiveXmlDepthAndTimeoutLiterals() {
        val xml = discoveryXml(
            activeLockXml(scope = "exclusive", depth = "Infinity", timeout = "SECOND-30"),
        )
        val lock = DavLock.parseLockDiscovery(xml)!!.singleOrNull()!!
        assertEquals(LockDepth.INFINITY, lock.depth)
        assertEquals(LockTimeout.Seconds(30), lock.timeout)
    }

    @Test
    fun enforcesXmlWellFormednessCommentsClosingTagsPisAndDeclarations() {
        fun doc(inner: String) =
            "<D:lockdiscovery xmlns:D=\"DAV:\">$inner</D:lockdiscovery>"

        // Comments: no `--` and no trailing `-` in body.
        assertNotNull(DavLock.parseLockDiscovery(doc("<!-- valid -->")))
        assertNotNull(DavLock.parseLockDiscovery(doc("<!--a-b-->")))
        assertNotNull(DavLock.parseLockDiscovery(doc("<!---->")))
        assertNull(DavLock.parseLockDiscovery(doc("<!--a--->")))
        assertNull(DavLock.parseLockDiscovery(doc("<!-- a --->")))
        assertNull(DavLock.parseLockDiscovery(doc("<!--a--b-->")))

        // End-tag Name must immediately follow '</'; whitespace before '>' is legal.
        assertNotNull(
            DavLock.parseLockDiscovery(
                "<D:lockdiscovery xmlns:D=\"DAV:\"></D:lockdiscovery >",
            ),
        )
        assertNull(
            DavLock.parseLockDiscovery(
                "<D:lockdiscovery xmlns:D=\"DAV:\"></ D:lockdiscovery>",
            ),
        )
        assertNull(
            DavLock.parseLockDiscovery(
                "<D:lockdiscovery xmlns:D=\"DAV:\"></\tD:lockdiscovery>",
            ),
        )

        // Valid PIs with XML Name targets are allowed; `xml` target is reserved
        // except as a single leading XML declaration.
        val root = doc("")
        assertNotNull(DavLock.parseLockDiscovery("<?foo?>" + root))
        assertNotNull(DavLock.parseLockDiscovery("<?foo data?>" + root))
        assertNotNull(DavLock.parseLockDiscovery("<?xml-stylesheet href=\"x\"?>" + root))
        assertNotNull(
            DavLock.parseLockDiscovery(
                "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>" + root,
            ),
        )
        assertNotNull(DavLock.parseLockDiscovery("<?xml version='1.1'?>" + root))
        val badPiDocs = listOf(
            "<? ?>" + root,
            "<?1bad?>" + root,
            "<?a:b:c?>" + root,
            "<?XML version=\"1.0\"?>" + root,
            " <?xml version=\"1.0\"?>" + root,
            "<!--before--><?xml version=\"1.0\"?>" + root,
            "<?xml version=\"1.0\"?><?xml version=\"1.0\"?>" + root,
            root + "<?xml version=\"1.0\"?>",
            "<?xml?>" + root,
            "<?xml version=\"2.0\"?>" + root,
            "<?xml version=\"1.0\" standalone=\"maybe\"?>" + root,
            "<?xml version=\"1.0\" encoding=\"1bad\"?>" + root,
            "<?xml version=\"1.0\" encoding=\"utf-8\" version=\"1.0\"?>" + root,
            "<?xml version=\"1.0\" standalone=\"yes\" encoding=\"utf-8\"?>" + root,
            "<?xml version=\"1.0\" junk=\"x\"?>" + root,
        )
        for (bad in badPiDocs) {
            assertNull("PI/declaration should be rejected: $bad", DavLock.parseLockDiscovery(bad))
        }

        // Duplicate expanded attribute names via different prefixes rejected.
        assertNull(
            DavLock.parseLockDiscovery(
                "<D:lockdiscovery xmlns:D=\"DAV:\" xmlns:E=\"DAV:\" D:a=\"1\" E:a=\"2\"/>",
            ),
        )
        assertNotNull(
            DavLock.parseLockDiscovery(
                "<D:lockdiscovery xmlns:D=\"DAV:\" xmlns:X=\"urn:x\" D:a=\"1\" X:a=\"2\"/>",
            ),
        )
    }

    @Test
    fun extractsLockPropertiesFromPropfindMultistatusStrictly() {
        fun propstat(status: String, prop: String) =
            "<D:propstat><D:prop>$prop</D:prop><D:status>HTTP/1.1 $status</D:status></D:propstat>"

        fun response(href: String, vararg propstats: String) =
            "<D:response><D:href>$href</D:href>${propstats.joinToString("")}</D:response>"

        fun multistatus(vararg responses: String) =
            "<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\">" +
                responses.joinToString("") + "</D:multistatus>"

        val exclusiveWrite = "<D:supportedlock><D:lockentry>" +
            "<D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype>" +
            "</D:lockentry></D:supportedlock>"
        val sharedWrite = "<D:supportedlock><D:lockentry>" +
            "<D:lockscope><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype>" +
            "</D:lockentry></D:supportedlock>"
        val lockDiscovery = "<D:lockdiscovery>" +
            activeLockXml(scope = "exclusive", depth = "0", timeout = "Second-60", tokenHref = token) +
            "</D:lockdiscovery>"
        val otherDiscovery = "<D:lockdiscovery>" +
            activeLockXml(scope = "shared", depth = "0", tokenHref = opaqueToken) +
            "</D:lockdiscovery>"

        // Multiple response entries: exact requestHref selects the self entry.
        val msSupported = multistatus(
            response("/dav/other", propstat("200 OK", sharedWrite)),
            response("/dav/a.txt", propstat("200 OK", exclusiveWrite)),
        )
        val selfSupported = DavLock.parseSupportedLockFromMultistatus(msSupported, "/dav/a.txt")!!
        assertTrue(selfSupported.supportsExclusiveWrite)
        assertFalse(selfSupported.supportsSharedWrite)
        val otherSupported = DavLock.parseSupportedLockFromMultistatus(msSupported, "/dav/other")!!
        assertFalse(otherSupported.supportsExclusiveWrite)
        assertTrue(otherSupported.supportsSharedWrite)
        // Ambiguous without requestHref; mismatch/trailing-slash mismatch fails.
        assertNull(DavLock.parseSupportedLockFromMultistatus(msSupported))
        assertNull(DavLock.parseSupportedLockFromMultistatus(msSupported, "/dav/missing"))
        assertNull(DavLock.parseSupportedLockFromMultistatus(msSupported, "/dav/a.txt/"))
        // Single response works with or without requestHref.
        val single = multistatus(response("/dav/a.txt", propstat("200 OK", exclusiveWrite)))
        assertEquals(selfSupported, DavLock.parseSupportedLockFromMultistatus(single))
        assertEquals(
            selfSupported,
            DavLock.parseSupportedLockFromMultistatus(
                ByteArrayInputStream(single.toByteArray()),
                "/dav/a.txt",
            ),
        )

        // lockdiscovery matching and only 2xx propstat consulted.
        val msDiscovery = multistatus(
            response("/dav/other", propstat("200 OK", otherDiscovery)),
            response("/dav/a.txt", propstat("200 OK", lockDiscovery)),
        )
        val selfDiscovery = DavLock.parseLockDiscoveryFromMultistatus(msDiscovery, "/dav/a.txt")!!
        assertEquals(token, selfDiscovery.singleOrNull()!!.token)
        val otherDiscoveryParsed =
            DavLock.parseLockDiscoveryFromMultistatus(msDiscovery, "/dav/other")!!
        assertEquals(opaqueToken, otherDiscoveryParsed.singleOrNull()!!.token)
        assertNull(DavLock.parseLockDiscoveryFromMultistatus(msDiscovery))
        assertEquals(
            selfDiscovery,
            DavLock.parseLockDiscoveryFromMultistatus(
                ByteArrayInputStream(msDiscovery.toByteArray()),
                "/dav/a.txt",
            ),
        )

        // Lockroot inside multistatus lockdiscovery also validates percent escapes.
        val percentDiscovery = "<D:lockdiscovery>" +
            activeLockXml(
                scope = "exclusive",
                depth = "0",
                timeout = "Second-60",
                tokenHref = token,
                lockRoot = "/dav/a%20b.txt",
            ) + "</D:lockdiscovery>"
        val msPercentRoot = multistatus(
            response("/dav/a%20b.txt", propstat("200 OK", percentDiscovery)),
        )
        assertEquals(
            "/dav/a%20b.txt",
            DavLock.parseLockDiscoveryFromMultistatus(msPercentRoot, "/dav/a%20b.txt")!!
                .singleOrNull()!!.lockRootHref,
        )
        val malformedRootDiscovery = "<D:lockdiscovery>" +
            activeLockXml(
                scope = "exclusive",
                depth = "0",
                timeout = "Second-60",
                tokenHref = token,
                lockRoot = "/dav/%ZZ",
            ) + "</D:lockdiscovery>"
        assertNull(
            DavLock.parseLockDiscoveryFromMultistatus(
                multistatus(response("/dav/a.txt", propstat("200 OK", malformedRootDiscovery))),
                "/dav/a.txt",
            ),
        )

        // Status lines: only HTTP/1.0 or HTTP/1.1 and 100..599 accepted; 2xx consumed.
        val http10 = multistatus(
            response(
                "/dav/a.txt",
                "<D:propstat><D:prop>$exclusiveWrite</D:prop>" +
                    "<D:status>HTTP/1.0 200 OK</D:status></D:propstat>",
            ),
        )
        assertTrue(DavLock.parseSupportedLockFromMultistatus(http10, "/dav/a.txt")!!.supportsExclusiveWrite)
        val http299 = multistatus(
            response(
                "/dav/a.txt",
                "<D:propstat><D:prop>$exclusiveWrite</D:prop>" +
                    "<D:status>HTTP/1.1 299 Custom</D:status></D:propstat>",
            ),
        )
        assertTrue(DavLock.parseSupportedLockFromMultistatus(http299, "/dav/a.txt")!!.supportsExclusiveWrite)
        for (badStatus in listOf(
            "HTTP/1.1 000 Bad",
            "HTTP/1.1 099 Bad",
            "HTTP/1.1 600 Bad",
            "HTTP/1.1 999 Bad",
            "HTTP/2.0 200 OK",
            "HTTP/1.2 200 OK",
            "HTTP/0.9 200 OK",
            "http/1.1 200 OK",
            "HTTP/1.1 2000 OK",
            "HTTP/1.1",
        )) {
            val badStatusMs = multistatus(
                response(
                    "/dav/a.txt",
                    "<D:propstat><D:prop>$exclusiveWrite</D:prop>" +
                        "<D:status>$badStatus</D:status></D:propstat>",
                ),
            )
            assertNull(
                "status should reject: $badStatus",
                DavLock.parseSupportedLockFromMultistatus(badStatusMs, "/dav/a.txt"),
            )
        }

        // 404 propstat before or after 200 is ignored; only 404 yields null.
        val with404 = multistatus(
            response(
                "/dav/a.txt",
                propstat("404 Not Found", sharedWrite),
                propstat("200 OK", exclusiveWrite),
            ),
        )
        assertTrue(DavLock.parseSupportedLockFromMultistatus(with404, "/dav/a.txt")!!.supportsExclusiveWrite)
        val only404 = multistatus(response("/dav/a.txt", propstat("404 Not Found", exclusiveWrite)))
        assertNull(DavLock.parseSupportedLockFromMultistatus(only404, "/dav/a.txt"))

        // Malformed/ambiguous/out-of-bounds responses fail closed.
        val badDocs = listOf(
            "",
            "not xml",
            "<D:prop xmlns:D=\"DAV:\">$exclusiveWrite</D:prop>",
            multistatus(),
            multistatus(response("/dav/a.txt")),
            multistatus(response("/dav/a.txt", propstat("200 OK", exclusiveWrite), propstat("200 OK", exclusiveWrite))),
            multistatus(
                response(
                    "/dav/a.txt",
                    propstat("200 OK", exclusiveWrite + exclusiveWrite),
                ),
            ),
            multistatus(
                response(
                    "/dav/a.txt",
                    "<D:propstat><D:prop>$exclusiveWrite</D:prop></D:propstat>",
                ),
            ),
            multistatus(
                response(
                    "/dav/a.txt",
                    "<D:propstat><D:status>HTTP/1.1 200 OK</D:status></D:propstat>",
                ),
            ),
            multistatus(
                response(
                    "/dav/a.txt",
                    propstat("200 OK", exclusiveWrite),
                    "<D:status>HTTP/1.1 200 OK</D:status>",
                ),
            ),
            multistatus(
                response(
                    "/dav/a.txt",
                    "<D:propstat><D:prop>$exclusiveWrite</D:prop>" +
                        "<D:status>HTTP/1.1 20 OK</D:status></D:propstat>",
                ),
            ),
            multistatus(
                response("/dav/a.txt", propstat("200 OK", exclusiveWrite)),
                response("/dav/a.txt", propstat("200 OK", exclusiveWrite)),
            ),
            multistatus(response("/dav/../secret", propstat("200 OK", exclusiveWrite))),
            multistatus(response("/dav/%2e%2e/secret", propstat("200 OK", exclusiveWrite))),
            multistatus(response("//evil/dav/a.txt", propstat("200 OK", exclusiveWrite))),
            multistatus(response("javascript:alert(1)", propstat("200 OK", exclusiveWrite))),
            multistatus(response("https://host/a#frag", propstat("200 OK", exclusiveWrite))),
            multistatus(response("relative/path", propstat("200 OK", exclusiveWrite))),
            multistatus(response("/dav/a b", propstat("200 OK", exclusiveWrite))),
            multistatus(response("/dav/%ZZ", propstat("200 OK", exclusiveWrite))),
            multistatus(response("/dav/a\\b", propstat("200 OK", exclusiveWrite))),
            multistatus(response("/" + "a".repeat(DavLock.MAX_HREF_CHARS), propstat("200 OK", exclusiveWrite))),
            multistatus(
                response("/dav/a.txt", propstat("200 OK", exclusiveWrite)),
            ).replace("</D:multistatus>", "</D:multistatus>trailing"),
        )
        for (bad in badDocs) {
            assertNull("multistatus should reject: $bad", DavLock.parseSupportedLockFromMultistatus(bad))
            assertNull(DavLock.parseLockDiscoveryFromMultistatus(bad))
        }
        // Invalid requestHref itself fails closed even if document has matching text.
        assertNull(
            DavLock.parseSupportedLockFromMultistatus(
                multistatus(response("/dav/../secret", propstat("200 OK", exclusiveWrite))),
                "/dav/../secret",
            ),
        )
        assertNull(
            DavLock.parseSupportedLockFromMultistatus(msSupported, "https://host/a#frag"),
        )

        // Response count and propstat count caps.
        val overResponses = (1..DavLock.MAX_MULTISTATUS_RESPONSES + 1).joinToString("") {
            response("/r$it", propstat("200 OK", ""))
        }
        assertNull(
            DavLock.parseSupportedLockFromMultistatus(
                "<D:multistatus xmlns:D=\"DAV:\">$overResponses</D:multistatus>",
            ),
        )
        val overPropstats = (1..DavLock.MAX_PROPSTATS_PER_RESPONSE + 1).joinToString("") {
            propstat(if (it == 1) "200 OK" else "404 Not Found", exclusiveWrite)
        }
        assertNull(
            DavLock.parseSupportedLockFromMultistatus(
                multistatus(response("/dav/a.txt", overPropstats)),
                "/dav/a.txt",
            ),
        )
    }

    @Test
    fun enforcesExactXmlBoundsAndNeverOverReadsStreams() {
        val open = "<D:lockdiscovery xmlns:D=\"DAV:\">"
        val close = "</D:lockdiscovery>"
        val padChars = DavLock.MAX_XML_CHARS - open.length - close.length
        val exactCharsXml = open + " ".repeat(padChars) + close
        assertEquals(DavLock.MAX_XML_CHARS, exactCharsXml.length)
        assertNotNull(DavLock.parseLockDiscovery(exactCharsXml))
        // One char over MAX_XML_CHARS.
        assertNull(DavLock.parseLockDiscovery(exactCharsXml + " "))

        val exactBytes = open.toByteArray(Charsets.UTF_8) +
            ByteArray(padChars) { ' '.code.toByte() } +
            close.toByteArray(Charsets.UTF_8)
        assertEquals(DavLock.MAX_XML_BYTES, exactBytes.size)

        class TrackingStream(
            private val data: ByteArray,
            private val stallFirst: Boolean = false,
        ) : InputStream() {
            var consumed = 0
            var maxRequested = 0
            private var stallPending = stallFirst

            override fun read(): Int {
                if (consumed >= data.size) return -1
                return data[consumed++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                if (stallPending) {
                    stallPending = false
                    return 0
                }
                // The reader must never request beyond remaining-cap + 1.
                if (len > DavLock.MAX_XML_BYTES - consumed + 1) {
                    throw AssertionError("requested $len bytes at offset $consumed")
                }
                maxRequested = maxOf(maxRequested, len)
                if (consumed >= data.size) return -1
                val count = minOf(len, data.size - consumed)
                System.arraycopy(data, consumed, b, off, count)
                consumed += count
                return count
            }
        }

        val exactStream = TrackingStream(exactBytes)
        val parsed = DavLock.parseLockDiscovery(exactStream)
        assertNotNull(parsed)
        assertTrue(parsed!!.isEmpty)
        assertEquals(DavLock.MAX_XML_BYTES, exactStream.consumed)
        assertTrue(exactStream.maxRequested <= 8192)

        // Zero-byte read is handled without stalling or dropping data.
        val zeroReadStream = TrackingStream(exactBytes, stallFirst = true)
        assertNotNull(DavLock.parseLockDiscovery(zeroReadStream))
        assertEquals(DavLock.MAX_XML_BYTES, zeroReadStream.consumed)

        // Over-cap stream has extra bytes; parser consumes at most cap + 1
        // (it must not blindly read another 8192-byte buffer past the cap).
        val overBytes = exactBytes + ByteArray(100) { ' '.code.toByte() }
        val overStream = TrackingStream(overBytes)
        assertNull(DavLock.parseLockDiscovery(overStream))
        assertEquals(DavLock.MAX_XML_BYTES + 1, overStream.consumed)
    }

    @Test(timeout = 20_000)
    fun parsesManyAlternatingTextCommentCdataChunksLinearly() {
        // 30k text chunks separated by comments: the old `last + text`
        // accumulation is quadratic here; StringBuilder accumulation is linear.
        val sb = StringBuilder("<D:lockdiscovery xmlns:D=\"DAV:\">")
        repeat(30_000) { sb.append("<!----> ") }
        sb.append("<![CDATA[ ]]><![CDATA[ ]]></D:lockdiscovery>")
        val xml = sb.toString()
        assertTrue(xml.length <= DavLock.MAX_XML_CHARS)
        val parsed = DavLock.parseLockDiscovery(xml)
        assertNotNull(parsed)
        assertTrue(parsed!!.isEmpty)

        // Mixed text/comment/CDATA preserves whitespace-normalized semantics.
        val mixed = "<D:lockdiscovery xmlns:D=\"DAV:\"><D:activelock>" +
            "<D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype>" +
            "<D:depth>0</D:depth>" +
            "<D:owner>a<!--c--><![CDATA[b]]> <![CDATA[c]]>d</D:owner>" +
            "<D:locktoken><D:href>$token</D:href></D:locktoken></D:activelock></D:lockdiscovery>"
        assertEquals("ab cd", DavLock.parseLockDiscovery(mixed)!!.singleOrNull()!!.owner)
    }

    @Test
    fun toStringRedactsLockTokensWhileKeepingDebugFields() {
        val create = DavLock.buildLockCreateRequest(
            depth = LockDepth.ZERO,
            timeoutSeconds = 60,
            owner = "private-owner",
        )
        val refresh = DavLock.buildLockRefreshRequest(token, timeoutSeconds = 60)
        val unlock = DavLock.buildUnlockRequest(token)
        val lock = DavLock.ActiveLock(
            scope = LockScope.EXCLUSIVE,
            depth = LockDepth.ZERO,
            owner = "owner",
            timeout = LockTimeout.Seconds(60),
            token = token,
            lockRootHref = "/dav/a.txt",
        )
        val discovery = DavLock.LockDiscovery(listOf(lock))
        val error = DavLock.parseLockError(
            "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
                "<D:href>/dav/a.txt</D:href></D:lock-token-submitted></D:error>",
        )
        val rendered = listOf(
            create.toString(),
            refresh.toString(),
            unlock.toString(),
            lock.toString(),
            discovery.toString(),
            error.toString(),
        )
        for (text in rendered) {
            assertFalse(text.contains(token))
            assertFalse(text.contains(opaqueToken))
        }
        assertTrue(refresh.toString().contains("method=LOCK"))
        assertTrue(refresh.toString().contains("If=<redacted>"))
        assertTrue(unlock.toString().contains("Lock-Token=<redacted>"))
        assertTrue(lock.toString().contains("token=<redacted>"))
        assertTrue(lock.toString().contains("scope=EXCLUSIVE"))
        assertTrue(create.toString().contains("body=chars="))
        assertFalse(create.toString().contains("private-owner"))

        val condition = DavConditional.Condition.lockToken(token)
        val tagged = DavConditional.TaggedConditions("/dav/a.txt", listOf(listOf(condition)))
        assertFalse(condition.toString().contains(token))
        assertTrue(condition.toString().contains("<redacted>"))
        assertFalse(tagged.toString().contains(token))

        val ex = assertThrows(IllegalArgumentException::class.java) {
            DavConditional.formatLockToken("$token%ZZ")
        }
        assertFalse(ex.toString().contains(token))
    }

    @Test
    fun depthInfinityRequiresExplicitCallerOptIn() {
        val zero = DavLock.buildLockCreateRequest(depth = LockDepth.ZERO)
        val infinity = DavLock.buildLockCreateRequest(depth = LockDepth.INFINITY)
        assertEquals("0", zero.header("Depth"))
        assertEquals("infinity", infinity.header("Depth"))
        assertNull(DavLock.parseDepthHeader(null))
        assertEquals(LockDepth.INFINITY, DavLock.parseDepthHeader("infinity"))
        // There is no implicit infinity default in this pure module; future
        // engine wiring must still enforce Depth 0 file-only and never lock
        // unmapped/root/collection URLs (KDoc warning on LockDepth.INFINITY).
        assertFalse(zero.header("Depth")!!.contains("infinity"))
    }

    @Test
    fun computesTimeoutExpiryAndRefreshMarginBounds() {
        val now = 1_700_000_000_000L
        val finite = LockTimeout.Seconds(300)
        assertEquals(now + 300_000L, DavLock.timeoutExpiresAtEpochMs(now, finite))
        assertNull(DavLock.timeoutExpiresAtEpochMs(now, LockTimeout.Infinite))
        assertNull(DavLock.timeoutExpiresAtEpochMs(-1L, finite))
        assertNull(DavLock.timeoutExpiresAtEpochMs(Long.MAX_VALUE - 100L, finite))
        assertEquals(
            now + DavLock.MAX_TIMEOUT_SECONDS * 1000L,
            DavLock.timeoutExpiresAtEpochMs(now, LockTimeout.Seconds(DavLock.MAX_TIMEOUT_SECONDS)),
        )

        // Margin = max(30s, 20% of lease), clamped to lease length.
        assertEquals(240_000L, DavLock.refreshDueAtEpochMs(0L, finite))
        assertEquals(30_000L, DavLock.refreshDueAtEpochMs(0L, LockTimeout.Seconds(60)))
        assertEquals(0L, DavLock.refreshDueAtEpochMs(0L, LockTimeout.Seconds(10)))
        assertEquals(now + 240_000L, DavLock.refreshDueAtEpochMs(now, finite))
        assertNull(DavLock.refreshDueAtEpochMs(now, LockTimeout.Infinite))
        assertNull(DavLock.refreshDueAtEpochMs(-1L, finite))
        assertNull(DavLock.refreshDueAtEpochMs(Long.MAX_VALUE - 100L, finite))
    }

    @Test(timeout = 30_000)
    fun fuzzParsersAndBuildersFailSafeAndBounded() {
        class Rng(seed: Long) {
            private var state = seed
            fun nextLong(): Long {
                var x = state
                x = x xor (x ushr 12)
                x = x xor (x shl 25)
                x = x xor (x ushr 27)
                state = x
                return x * 0x2545F4914F6CDD1DL
            }
            fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound.toLong()).toInt()
            fun <T> pick(items: List<T>): T = items[nextInt(items.size)]
            fun nextBoolean(): Boolean = (nextLong() and 1L) == 0L
        }

        val rng = Rng(0xD4A70711L)
        val atoms = listOf(
            "<", ">", "/", ":", "=", "'", "\"", "&", ";", "!", "?", "[", "]", "-",
            " ", "\t", "\n", "\r", "\u0000", "\u0001", "\u007f",
            "D:", "DAV:", "lockdiscovery", "activelock", "lockscope", "locktype",
            "depth", "owner", "timeout", "locktoken", "lockroot", "href", "exclusive",
            "shared", "write", "read", "0", "1", "infinity", "Second-60", "Infinite",
            "Second-0", "Second-4294967296", "urn:uuid:abc", "opaquelocktoken:x",
            "1798727694", "xmlns", "xmlns:D", "<!--", "-->", "<![CDATA[", "]]>",
            "<?xml", "?>", "<!DOCTYPE", "&amp;", "&lt;", "&#65;", "&#x41;", "&#0;",
            "<!--a--->", "</ D:x>", "<?xml?>", "urn:a%", "urn:a%ZZ", "Second-1\u000B",
            "Infinity", "second-60", "SECOND-60", "INFINITE", "<D:error/>",
            "<D:multistatus xmlns:D=\"DAV:\"/>", "HTTP/1.1 200 OK", "/dav/a%20b",
            "x".repeat(40), "a", "b", "c",
        )
        fun randomJunk(maxParts: Int): String {
            val parts = rng.nextInt(maxParts + 1)
            val sb = StringBuilder()
            repeat(parts) { sb.append(rng.pick(atoms)) }
            return sb.toString()
        }

        val seeds = listOf(
            lockInfoXml(),
            discoveryXml(activeLockXml(scope = "shared", depth = "infinity", timeout = "Infinite")),
            "<D:supportedlock xmlns:D=\"DAV:\"><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>",
            "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock><D:href>/a</D:href></D:no-conflicting-lock></D:error>",
            "",
            "<D:lockdiscovery xmlns:D=\"DAV:\">",
        )
        repeat(150) { iteration ->
            val xml = when (iteration % 4) {
                0 -> randomJunk(40)
                1 -> {
                    val base = rng.pick(seeds)
                    val cut = if (base.isEmpty()) 0 else rng.nextInt(base.length + 1)
                    if (rng.nextBoolean()) base.substring(0, cut) else {
                        val pos = if (base.isEmpty()) 0 else rng.nextInt(base.length + 1)
                        base.substring(0, pos) + rng.pick(atoms) + base.substring(pos)
                    }
                }
                2 -> randomJunk(8) + rng.pick(seeds) + randomJunk(8)
                else -> rng.pick(seeds)
            }

            val discovery = try {
                DavLock.parseLockDiscovery(xml)
            } catch (t: Throwable) {
                throw AssertionError("parseLockDiscovery threw on iteration $iteration", t)
            }
            discovery?.locks?.let { locks ->
                assertTrue(locks.size <= DavLock.MAX_ACTIVE_LOCKS)
                for (lock in locks) {
                    assertTrue(DavLock.isValidLockToken(lock.token))
                    assertTrue(lock.token.length <= DavLock.MAX_LOCK_TOKEN_CHARS)
                    assertTrue(lock.owner == null || lock.owner.length <= DavLock.MAX_OWNER_CHARS)
                    assertTrue(lock.lockRootHref == null || lock.lockRootHref.length <= DavLock.MAX_HREF_CHARS)
                    assertFalse(lock.owner?.any { it.isISOControl() } == true)
                    assertFalse(lock.lockRootHref?.any { it.isISOControl() } == true)
                    assertTrue(lock.depth == LockDepth.ZERO || lock.depth == LockDepth.INFINITY)
                    lock.timeout?.let { timeout ->
                        if (timeout is LockTimeout.Seconds) {
                            assertTrue(timeout.seconds in DavLock.MIN_TIMEOUT_SECONDS..DavLock.MAX_TIMEOUT_SECONDS)
                        } else {
                            assertEquals(LockTimeout.Infinite, timeout)
                        }
                    }
                }
            }

            val supported = try {
                DavLock.parseSupportedLock(xml)
            } catch (t: Throwable) {
                throw AssertionError("parseSupportedLock threw on iteration $iteration", t)
            }
            supported?.entries?.let { entries ->
                assertTrue(entries.size <= DavLock.MAX_LOCK_ENTRIES)
                assertTrue(entries.all { it.type == LockType.WRITE })
            }

            val error = try {
                DavLock.parseLockError(xml)
            } catch (t: Throwable) {
                throw AssertionError("parseLockError threw on iteration $iteration", t)
            }
            assertTrue(error.hrefs.size <= DavLock.MAX_ERROR_HREFS)
            if (error.isDavError) {
                assertEquals(
                    error.hrefs.size,
                    error.hrefsByCondition.values.sumOf { it.size },
                )
                for ((condition, conditionHrefs) in error.hrefsByCondition) {
                    assertTrue(error.has(condition))
                    assertEquals(conditionHrefs, error.hrefsFor(condition))
                    if (condition == LockErrorCondition.LOCK_TOKEN_SUBMITTED) {
                        assertTrue(conditionHrefs.isNotEmpty())
                    }
                }
            }

            val header = randomJunk(12)
            val parsedHeader = try {
                DavLock.parseLockTokenHeader(header)
            } catch (t: Throwable) {
                throw AssertionError("parseLockTokenHeader threw on iteration $iteration", t)
            }
            parsedHeader?.let { assertTrue(DavLock.isValidLockToken(it)) }

            val timeoutHeader = randomJunk(10)
            val parsedTimeout = try {
                DavLock.parseTimeoutHeader(timeoutHeader)
            } catch (t: Throwable) {
                throw AssertionError("parseTimeoutHeader threw on iteration $iteration", t)
            }
            parsedTimeout?.let { list ->
                assertTrue(list.isNotEmpty())
                assertTrue(list.size <= DavLock.MAX_TIMEOUT_TYPES)
                for (timeout in list) {
                    if (timeout is LockTimeout.Seconds) {
                        assertTrue(timeout.seconds in DavLock.MIN_TIMEOUT_SECONDS..DavLock.MAX_TIMEOUT_SECONDS)
                    }
                }
            }

            // Builders accept only valid input or throw IllegalArgumentException.
            val owner = if (rng.nextBoolean()) null else randomJunk(6).take(80)
            val create = try {
                DavLock.buildLockCreateRequest(
                    depth = if (rng.nextBoolean()) LockDepth.ZERO else LockDepth.INFINITY,
                    timeoutSeconds = if (rng.nextBoolean()) 1L + rng.nextInt(3600) else null,
                    owner = owner,
                )
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotEmpty())
                null
            } catch (t: Throwable) {
                throw AssertionError("unexpected builder exception on iteration $iteration", t)
            }
            create?.let {
                assertEquals("LOCK", it.method)
                assertTrue(it.hasBody)
                assertEquals(DavLock.XML_CONTENT_TYPE, it.header("Content-Type"))
                assertNotNull(it.header("Depth"))
                val body = it.body!!
                assertTrue(body.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:lockinfo xmlns:D=\"DAV:\">"))
                assertTrue(body.endsWith("</D:lockinfo>"))
                // Escaped owner never appears raw between <D:owner> tags.
                val ownerStart = body.indexOf("<D:owner>")
                if (ownerStart >= 0) {
                    val ownerEnd = body.indexOf("</D:owner>", ownerStart)
                    assertTrue(ownerEnd > ownerStart)
                    val rawOwner = body.substring(ownerStart + 9, ownerEnd)
                    assertFalse(rawOwner.contains("<"))
                    assertFalse(rawOwner.contains(">"))
                    assertTrue(rawOwner.length <= DavLock.MAX_OWNER_CHARS * 6)
                }
            }

            val rawToken = randomJunk(5)
            val refresh = try {
                DavLock.buildLockRefreshRequest(rawToken, timeoutSeconds = if (rng.nextBoolean()) 60L else null)
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotEmpty())
                null
            } catch (t: Throwable) {
                throw AssertionError("unexpected refresh exception on iteration $iteration", t)
            }
            refresh?.let {
                val bare = DavLock.validateLockToken(rawToken)
                assertNull(it.body)
                assertEquals("(<$bare>)", it.header("If"))
            }
            val unlock = try {
                DavLock.buildUnlockRequest(rawToken)
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotEmpty())
                null
            } catch (t: Throwable) {
                throw AssertionError("unexpected unlock exception on iteration $iteration", t)
            }
            unlock?.let {
                val bare = DavLock.validateLockToken(rawToken)
                assertEquals("UNLOCK", it.method)
                assertNull(it.body)
                assertEquals("<$bare>", it.header("Lock-Token"))
            }
        }
    }
}
