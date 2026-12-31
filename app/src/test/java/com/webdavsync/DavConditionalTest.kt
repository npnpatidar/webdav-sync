package com.webdavsync

import com.webdavsync.sync.DavConditional
import com.webdavsync.sync.DavConditional.Condition
import com.webdavsync.sync.DavConditional.TaggedConditions
import com.webdavsync.sync.IfHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DavConditionalTest {

    private val token = "opaquelocktoken:1234-abcd"

    @Test
    fun buildsNoTagAndTaggedIfHeadersAndValidatesThem() {
        assertEquals(
            "(<$token>)",
            IfHeader.build(null, listOf(Condition.lockToken(token))),
        )
        val tagged = IfHeader.build(
            "https://dav.example.com/dav/a%20b.txt",
            listOf(
                Condition.lockToken(token),
                Condition.entityTag("\"e1\""),
            ),
        )
        assertEquals(
            "<https://dav.example.com/dav/a%20b.txt> (<$token> [\"e1\"])",
            tagged,
        )
        assertEquals(tagged, IfHeader.validate(tagged))
        assertTrue(DavConditional.isValidIfHeader(tagged))

        val lists = IfHeader.buildLists(
            null,
            listOf(
                listOf(Condition.lockToken(token)),
                listOf(Condition.entityTag("W/\"e2\"", negated = true)),
            ),
        )
        assertEquals("(<$token>) (Not [W/\"e2\"])", lists)

        val multi = IfHeader.buildTagged(
            listOf(
                TaggedConditions(
                    "/dav/a",
                    listOf(listOf(Condition.lockToken(token), Condition.entityTag("\"e1\"", negated = true))),
                ),
                TaggedConditions(
                    "https://host/dav/b",
                    listOf(listOf(Condition.entityTag("\"e2\""))),
                ),
            ),
        )
        assertEquals(
            "</dav/a> (<$token> Not [\"e1\"]) <https://host/dav/b> ([\"e2\"])",
            multi,
        )
        assertEquals(multi, DavConditional.validateIfHeader(multi))

        assertEquals(
            "(<$token> [\"e1\"])",
            DavConditional.validateIfHeader("(<$token> [\"e1\"])"),
        )
        assertTrue(DavConditional.isValidIfHeader("<https://host/dav/x> (<$token>)"))

        // RFC 4918 Coded-URL accepts any absolute URI scheme and etagc allows
        // brackets/visible punctuation; Not is case-insensitive per ABNF.
        assertEquals(
            "(<http://dav.example.com/lock/1> [\"a]b[c]\"])",
            DavConditional.validateIfHeader(
                "(<http://dav.example.com/lock/1> [\"a]b[c]\"])",
            ),
        )
        assertTrue(DavConditional.isValidIfHeader("(not <$token>) (NOT [\"e1\"]) (nOt [W/\"e2\"])"))
        assertTrue(
            DavConditional.isValidIfHeader(
                "<https://host/a> (<$token>) ([\"e1\"]) <https://host/b> ([\"e2\"])",
            ),
        )
        assertTrue(
            DavConditional.isValidIfHeader(
                "([\"a]b\"])",
            ),
        )
    }

    @Test
    fun formatsLockTokensAndLockTokenHeaderStrictly() {
        assertEquals("<$token>", DavConditional.formatLockToken(token))
        assertEquals("<$token>", DavConditional.formatLockToken("<$token>"))
        assertEquals(token, DavConditional.validateLockToken("<$token>"))
        assertEquals("<$token>", DavConditional.formatLockTokenHeader(token))
        assertEquals("<$token>", IfHeader.lockToken(token))
        assertEquals("<$token>", IfHeader.lockTokenHeader(token))
        assertEquals("Lock-Token", DavConditional.LOCK_TOKEN_HEADER)
        val urn = "urn:uuid:9b2f5d0a-1c2b-4d3e-8f9a-0123456789ab"
        assertEquals("<$urn>", DavConditional.formatLockToken(urn))
        assertEquals("<urn:uuid:abc>", DavConditional.formatLockToken("urn:uuid:abc"))
        // Any absolute URI scheme is a valid Coded-URL/state token.
        for (validUri in listOf(
            "https://dav.example.com/locks/1",
            "http://dav.example.com/lock/token",
            "ftp://host/token?x=1",
            "custom+scheme:abc/def",
            "mailto:user@example.com",
            "https://dav.example.com/locks/a%20b",
            "urn:uuid:%41%42%2f",
            "opaquelocktoken:a%2Fb",
        )) {
            assertEquals("<$validUri>", DavConditional.formatLockToken(validUri))
            assertEquals("<$validUri>", DavConditional.formatLockTokenHeader("<$validUri>"))
        }

        for (bad in listOf(
            "",
            "<>",
            "<$token",
            "$token>",
            "opaquelocktoken:",
            "opaquelocktoken:has space",
            "opaquelocktoken:has\ttab",
            "opaquelocktoken:has\nnewline",
            "opaquelocktoken:has\rnewline",
            "opaquelocktoken:has\u0000nul",
            "opaquelocktoken:<nested>",
            "opaquelocktoken:tok#frag",
            "urn:uuid:abc#frag",
            "https://dav.example.com/lock#frag",
            "no-scheme-token",
            // RFC 3986 §2.1 pct-encoded = "%" HEXDIG HEXDIG.
            "urn:a%",
            "urn:a%2",
            "urn:a%ZZ",
            "urn:a%2G",
            "https://dav.example.com/lock%",
            "https://dav.example.com/lock%2",
            "opaquelocktoken:%",
            "urn:a%%20",
            "urn:a%2f%zz",
            "opaquelocktoken:" + "a".repeat(DavConditional.MAX_LOCK_TOKEN_CHARS),
        )) {
            val e = assertThrows("lock token should be rejected: $bad", IllegalArgumentException::class.java) {
                DavConditional.formatLockToken(bad)
            }
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun validatesEntityTagsStrictly() {
        assertEquals("\"e1\"", DavConditional.validateEntityTag("\"e1\""))
        assertEquals("W/\"e1\"", DavConditional.validateEntityTag("W/\"e1\""))
        assertEquals(
            "(Not [\"e1\"])",
            IfHeader.build(null, listOf(Condition.entityTag("\"e1\"", negated = true))),
        )
        // RFC 7232 etagc allows brackets and visible punctuation plus obs-text bytes.
        assertEquals("\"a[b]\"", DavConditional.validateEntityTag("\"a[b]\""))
        assertEquals("W/\"a]b[c]\"", DavConditional.validateEntityTag("W/\"a]b[c]\""))
        assertEquals("\"!~\"", DavConditional.validateEntityTag("\"!~\""))
        assertEquals("\"caf\u00e9\"", DavConditional.validateEntityTag("\"caf\u00e9\""))
        for (bad in listOf(
            "",
            "e1",
            "\"e1",
            "e1\"",
            "\"\"",
            "\"e 1\"",
            "\"e1\"\n",
            "\"e1\r\"",
            "\"e\u0000\"",
            "\"e\tb\"",
            "\"e\u007Fb\"",
            "\"e\u0100b\"",
            "\"bad\"tag\"",
            "W/\"e 1\"",
            "\"" + "a".repeat(DavConditional.MAX_ENTITY_TAG_CHARS) + "\"",
        )) {
            assertThrows("entity-tag should be rejected: $bad", IllegalArgumentException::class.java) {
                DavConditional.validateEntityTag(bad)
            }
        }
    }

    @Test
    fun rejectsInjectionMalformedAndOverlongIfHeaders() {
        val good = "($token)"
        val badHeaders = listOf(
            "",
            "   ",
            "()",
            "(Not)",
            "(<$token>",
            "($token",
            "($token))",
            "($token) extra",
            "($token)\r\nX-Evil: 1",
            "($token)\r",
            "($token)\n",
            "($token)\u0000",
            "($token)\t",
            "($token) ",
            " ($token)",
            "<https://host/a>",
            "<https://host/a>($token)",
            "<https://host/a> (<$token>) trailing",
            "<https://host/a>\r\n ($token)",
            "<https://host/a b> ($token)",
            "($token) <https://host/a> ($token)",
            "(<opaquelocktoken:has space>)",
            "(<opaquelocktoken:tok#frag>)",
            "(<urn:uuid:abc#frag>)",
            "(<https://host/a#frag>)",
            "(<urn:a%>)",
            "(<urn:a%ZZ>)",
            "(<>)",
            "(\"unquoted\")",
            "([\"\"])",
            "(Not)",
            "(Not )",
            "(Notch <$token>)",
            "<https://host/a> (<$token>)([\"e1\"])",
            "<https://host/a> (<$token>)<https://host/b> ([\"e2\"])",
            "<https://host/a#frag> (<$token>)",
            "\"not a list\"",
            "(" + (1..DavConditional.MAX_CONDITIONS_PER_LIST + 1)
                .joinToString(" ") { "[\"e$it\"]" } + ")",
            "(" + "a".repeat(DavConditional.MAX_IF_HEADER_CHARS) + ")",
        )
        for (bad in badHeaders) {
            assertFalse("should be invalid: $bad", DavConditional.isValidIfHeader(bad))
            assertThrows("should throw: $bad", IllegalArgumentException::class.java) {
                DavConditional.validateIfHeader(bad)
            }
        }

        val tooManyConditions = (1..DavConditional.MAX_CONDITIONS_PER_LIST + 1)
            .map { Condition.entityTag("\"e$it\"") }
        assertThrows(IllegalArgumentException::class.java) {
            IfHeader.build(null, tooManyConditions)
        }
        val tooManyLists = (1..DavConditional.MAX_LISTS + 1).map { listOf(Condition.lockToken(token)) }
        assertThrows(IllegalArgumentException::class.java) {
            IfHeader.buildLists(null, tooManyLists)
        }
        assertThrows(IllegalArgumentException::class.java) {
            IfHeader.build(null, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            IfHeader.buildLists(null, listOf(emptyList()))
        }
    }

    @Test
    fun toStringRedactsLockTokenConditions() {
        val condition = Condition.lockToken(token)
        val entityTag = Condition.entityTag("\"e1\"")
        assertFalse("lock token leaked: $condition", condition.toString().contains(token))
        assertTrue(condition.toString().contains("<redacted>"))
        assertTrue(entityTag.toString().contains("\"e1\""))
        val tagged = TaggedConditions("/dav/a.txt", listOf(listOf(condition)))
        assertFalse(tagged.toString().contains(token))
        val lists = listOf(listOf(condition))
        assertFalse(lists.toString().contains(token))
    }

    @Test
    fun rejectsInvalidResourceTags() {
        val tokenCondition = listOf(Condition.lockToken(token))
        for (bad in listOf(
            "",
            " ",
            "\t",
            "relative/path",
            "https://host/a b",
            "https://host/a\n",
            "https://host/a\r\nX: y",
            "<https://host/a",
            "https://host/<nested>",
            "https://host/a#frag",
            "/dav/a#frag",
            "//host/a",
            "https://host/a%ZZ",
            "/dav/a%",
            "/dav/a%2",
            "/dav/" + "a".repeat(DavConditional.MAX_RESOURCE_TAG_CHARS),
        )) {
            assertThrows("resource tag should be rejected: $bad", IllegalArgumentException::class.java) {
                IfHeader.build(bad, tokenCondition)
            }
        }
        // Path-absolute with query and non-HTTP absolute URI schemes are valid.
        assertEquals(
            "</dav/a?x=1> (<$token>)",
            IfHeader.build("/dav/a?x=1", tokenCondition),
        )
        assertEquals(
            "<ftp://host/dav/a> (<$token>)",
            IfHeader.build("ftp://host/dav/a", tokenCondition),
        )
        assertEquals(
            "<custom+scheme:opaque> (<$token>)",
            IfHeader.build("custom+scheme:opaque", tokenCondition),
        )
        assertEquals(
            "</dav/a%20b> (<$token>)",
            IfHeader.build("/dav/a%20b", tokenCondition),
        )
        assertEquals(
            "(<$token>)",
            IfHeader.build(null, tokenCondition),
        )
    }
}
