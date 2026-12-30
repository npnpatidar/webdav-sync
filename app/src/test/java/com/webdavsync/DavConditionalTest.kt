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
            "http://evil.example/token",
            "no-scheme-token",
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
        for (bad in listOf(
            "",
            "e1",
            "\"e1",
            "e1\"",
            "\"\"",
            "\"e 1\"",
            "\"e1\"\n",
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
            "(<http://evil.example/token>)",
            "(<>)",
            "(\"unquoted\")",
            "([\"\"])",
            "([\"a]b\"])",
            "(Not)",
            "(Not )",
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
    fun rejectsInvalidResourceTags() {
        val tokenCondition = listOf(Condition.lockToken(token))
        for (bad in listOf(
            "",
            "relative/path",
            "https://host/a b",
            "https://host/a\n",
            "https://host/a\r\nX: y",
            "<https://host/a",
            "https://host/<nested>",
            "/dav/" + "a".repeat(DavConditional.MAX_RESOURCE_TAG_CHARS),
        )) {
            assertThrows("resource tag should be rejected: $bad", IllegalArgumentException::class.java) {
                IfHeader.build(bad, tokenCondition)
            }
        }
    }
}
