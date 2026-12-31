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
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<D:lockinfo xmlns:D=\"DAV:\">" +
                "<D:lockscope><D:exclusive/></D:lockscope>" +
                "<D:locktype><D:write/></D:locktype>" +
                "</D:lockinfo>",
            request.body,
        )
        assertTrue(request.bodyBytes()!!.contentEquals(request.body!!.toByteArray(Charsets.UTF_8)))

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
        for (bad in listOf(
            null,
            "",
            " ",
            "\t0\t",
            "0\t",
            "1",
            "Infinity",
            "INFINITY",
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

        for (bad in listOf(
            null,
            "",
            " ",
            "Second-",
            "Second-0",
            "Second-00",
            "Second--1",
            "Second-+1",
            "Second-4294967296",
            "Second-99999999999",
            "Second-1x",
            "second-60",
            "infinite",
            "INFINITE",
            "Infinite, Second-60",
            "Second-60\r\nX: y",
            "Second-\u0000",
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
            "Second-4294967296",
            "second-60",
            "Second-60\r\nX-Evil: 1",
            "Second-60\u0000",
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
            discoveryXml(activeLockXml(depth = "Infinity")),
            discoveryXml(activeLockXml(timeout = "Second-0")),
            discoveryXml(activeLockXml(timeout = "Second-4294967296")),
            discoveryXml(activeLockXml(timeout = "Second-abc")),
            discoveryXml(activeLockXml(timeout = "Infinite, Second-60")),
            discoveryXml(activeLockXml(timeout = "second-60")),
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

        val conflict = "<D:error xmlns:D=\"DAV:\"><D:no-conflicting-lock>" +
            "<D:href>/dav/a.txt</D:href></D:no-conflicting-lock></D:error>"
        val r2 = DavLock.parseLockError(conflict)
        assertTrue(r2.isDavError)
        assertEquals(setOf(LockErrorCondition.NO_CONFLICTING_LOCK), r2.conditions)
        assertEquals(listOf("/dav/a.txt"), r2.hrefs)

        val matches = "<D:error xmlns:D=\"DAV:\"><D:lock-token-matches-request-uri/></D:error>"
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_MATCHES_REQUEST_URI),
            DavLock.parseLockError(matches).conditions,
        )
        val noSuch = "<D:error xmlns:D=\"DAV:\"><D:no-such-lock/></D:error>"
        assertEquals(
            setOf(LockErrorCondition.NO_SUCH_LOCK),
            DavLock.parseLockError(noSuch).conditions,
        )
        // Multiple recognized conditions and unknown namespace ignored.
        val multi = "<error xmlns=\"DAV:\">" +
            "<lock-token-submitted><href>/a</href></lock-token-submitted>" +
            "<no-conflicting-lock><href>/b</href><href>/c</href></no-conflicting-lock>" +
            "<foo/>" +
            "</error>"
        val r3 = DavLock.parseLockError(multi)
        assertEquals(
            setOf(LockErrorCondition.LOCK_TOKEN_SUBMITTED, LockErrorCondition.NO_CONFLICTING_LOCK),
            r3.conditions,
        )
        assertEquals(listOf("/a", "/b", "/c"), r3.hrefs)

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
        )
        for (bad in invalid) {
            val result = DavLock.parseLockError(bad)
            assertFalse("should not be a valid DAV:error: $bad", result.isDavError)
            assertTrue(result.conditions.isEmpty())
            assertTrue(result.hrefs.isEmpty())
            assertEquals(LockErrorResult.NONE, result)
        }
        assertEquals(
            LockErrorResult.NONE,
            DavLock.parseLockError(object : InputStream() {
                override fun read(): Int = throw java.io.IOException("boom")
            }),
        )

        // Oversized/control/invalid hrefs inside conditions are ignored;
        // href count is bounded.
        val badHrefs = "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
            "<D:href>bad\nhref</D:href>" +
            "<D:href>${"h".repeat(DavLock.MAX_HREF_CHARS + 1)}</D:href>" +
            "<D:href> /ok </D:href>" +
            "</D:lock-token-submitted></D:error>"
        val r4 = DavLock.parseLockError(badHrefs)
        assertTrue(r4.isDavError)
        assertEquals(listOf("/ok"), r4.hrefs)

        val manyHrefs = "<D:error xmlns:D=\"DAV:\"><D:lock-token-submitted>" +
            (1..DavLock.MAX_ERROR_HREFS + 10).joinToString("") { "<D:href>/r$it</D:href>" } +
            "</D:lock-token-submitted></D:error>"
        val r5 = DavLock.parseLockError(manyHrefs)
        assertTrue(r5.isDavError)
        assertEquals(DavLock.MAX_ERROR_HREFS, r5.hrefs.size)
        assertEquals("/r1", r5.hrefs.first())
        assertEquals("/r${DavLock.MAX_ERROR_HREFS}", r5.hrefs.last())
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
