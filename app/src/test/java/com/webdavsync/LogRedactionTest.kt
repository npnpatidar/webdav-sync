package com.webdavsync

import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.TransferErrorClass
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.sync.redactEntries
import com.webdavsync.sync.redactText
import com.webdavsync.sync.redactUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactionTest {

    private val pathPlaceholder = Regex("""<path:[0-9a-f]{12}>""")
    private val namePlaceholder = Regex("""<name:[0-9a-f]{12}>""")
    private val urlPlaceholder = Regex("""<url:[0-9a-f]{12}>""")
    private val hostPlaceholder = Regex("""<host:[0-9a-f]{12}>""")
    private val userPlaceholder = Regex("""<user:[0-9a-f]{12}>""")
    private val idPlaceholder = Regex("""<id:[0-9a-f]{12}>""")

    private fun assertNoUnmatchedSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "unmatched high surrogate at index $i",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1]),
                )
                i += 2
            } else {
                assertFalse("unmatched low surrogate at index $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }

    @Test
    fun noneLeavesNormalLogTextUnchanged() {
        val text = "Sync: Photos completed. Uploaded 3, downloaded 1, conflicts 0, errors 0"
        val out = redactText(
            text,
            LogRedactionLevel.NONE,
            ruleNames = listOf("Photos"),
            profileNames = listOf("Home NAS"),
            filePaths = listOf("/storage/emulated/0/Documents/Report.pdf"),
            sensitiveValues = listOf("HomeWiFi"),
        )
        assertEquals(text, out)
    }

    @Test
    fun secretsAreAlwaysRedactedAtEveryLevel() {
        val secrets = listOf(
            "s3cr3tPass",
            "tok123456",
            "fragtok",
            "eyJhbGciOiJIUzI1NiJ9.payload.sig",
            "dXNlcjpwYXNz",
            "cookie-secret",
            "set-cookie-secret",
            "api-key-secret",
            "plain-password",
            "my-passphrase",
            "client-secret-value",
            "access-token-value",
            "oauth-code-value",
            "etag-secret-value",
        )
        val text = """
            GET https://bob:s3cr3tPass@dav.example.com/remote.php/dav/files/me/Report.pdf?token=tok123456&x=1#access_token=fragtok
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig
            Proxy-Authorization: Basic dXNlcjpwYXNz
            Cookie: session=cookie-secret; theme=dark
            Set-Cookie: sid=set-cookie-secret; HttpOnly
            X-Api-Key: api-key-secret
            ETag: "etag-secret-value"
            password=plain-password
            passphrase=my-passphrase
            client_secret=client-secret-value
            access_token=access-token-value
            code=oauth-code-value
            Uploaded 3, downloaded 1, conflicts 0, errors 0
        """.trimIndent()

        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            for (secret in secrets) {
                assertFalse("$level leaked $secret: $out", out.contains(secret))
            }
            assertTrue("$level kept counts", out.contains("Uploaded 3, downloaded 1, conflicts 0, errors 0"))
            assertTrue(out.contains("<redacted>"))
        }

        val none = redactText(text, LogRedactionLevel.NONE)
        assertTrue(none.contains("token=<redacted>&x=1#<redacted>"))
        assertTrue(none.contains("Authorization: <redacted>"))
        assertTrue(none.contains("X-Api-Key: <redacted>"))
        assertFalse(none.contains("https://bob:s3cr3tPass@"))
        assertTrue(none.contains("<redacted>@dav.example.com"))

        val paths = redactText(text, LogRedactionLevel.PATHS)
        assertFalse(paths.contains("Report.pdf"))
        assertFalse(paths.contains("x=1"))
        assertTrue(paths.contains("dav.example.com/<path:"))

        val strict = redactText(text, LogRedactionLevel.STRICT)
        assertFalse(strict.contains("dav.example.com"))
        assertTrue(urlPlaceholder.containsMatchIn(strict))
    }

    @Test
    fun pemPrivateKeyBlocksAreAlwaysRemoved() {
        val rsa = """
            -----BEGIN RSA PRIVATE KEY-----
            MIIEowIBAAKCAQEAsecretKeyBodyLine1
            secretKeyBodyLine2==
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        val pgp = "-----BEGIN PGP PRIVATE KEY BLOCK-----\npgpSecretBody\n-----END PGP PRIVATE KEY BLOCK-----"
        val opened = "-----BEGIN OPENSSH PRIVATE KEY-----\nunterminatedSecretLine\nmoreSecret"
        val text = "before\n$rsa\nafter\n$pgp\nend\n$opened"
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            assertFalse(out.contains("secretKeyBodyLine1"))
            assertFalse(out.contains("secretKeyBodyLine2"))
            assertFalse(out.contains("pgpSecretBody"))
            assertFalse(out.contains("unterminatedSecretLine"))
            assertFalse(out.contains("-----BEGIN"))
            assertTrue(out.contains("before"))
            assertTrue(out.contains("after"))
        }
    }

    @Test
    fun knownSecretsAreRedactedLongestFirstCaseInsensitivelyAndUrlEncoded() {
        val secrets = listOf(
            "hunter",
            "hunter2",
            "HUNTER2",
            "p@ss word",
            "Пароль-🔐",
        )
        val text = "one hunter2 two hunter three HUNTER2 four p%40ss+word five p%40ss%20word six Пароль-🔐 seven hunter2again"
        val out = redactText(text, LogRedactionLevel.PATHS, knownSecrets = secrets)
        assertFalse(out.contains("hunter", ignoreCase = true))
        assertFalse(out.contains("p%40ss", ignoreCase = true))
        assertFalse(out.contains("Пароль-🔐"))
        assertTrue(out.contains("<redacted>"))
        assertTrue(out.contains("again"))
        assertFalse(out.contains("<redacted>2"))

        // URL-encoded and raw values are both covered.
        val rawOut = redactText("password p@ss word", LogRedactionLevel.NONE, knownSecrets = secrets)
        assertFalse(rawOut.contains("p@ss word"))

        // Case-insensitive exact matching does not leave case variants behind.
        val caseOut = redactText("xHuNtEr2y", LogRedactionLevel.NONE, knownSecrets = listOf("Hunter2"))
        assertFalse(caseOut.contains("hunter2", ignoreCase = true))
        assertEquals("x<redacted>y", caseOut)
    }

    @Test
    fun shortAndBlankKnownSecretsHandledSafely() {
        val out = redactText("token xpqy and pq end", LogRedactionLevel.NONE, knownSecrets = listOf("pq"))
        assertFalse(out.contains("pq"))
        assertEquals("token x<redacted>y and <redacted> end", out)

        val blanks = redactText("normal text", LogRedactionLevel.NONE, knownSecrets = listOf("", "   "))
        assertEquals("normal text", blanks)
    }

    @Test
    fun knownSecretsRedactionIsIdempotent() {
        val secrets = listOf("hunter2", "p@ss word")
        val text = "Authorization: Bearer hunter2 and hunter2?x=p%40ss+word"
        val once = redactText(text, LogRedactionLevel.STRICT, knownSecrets = secrets)
        val twice = redactText(once, LogRedactionLevel.STRICT, knownSecrets = secrets)
        assertEquals(once, twice)
        assertFalse(once.contains("hunter2"))
        assertFalse(once.contains("p%40ss"))
    }

    @Test
    fun highEntropyTokensAreRedactedButNormalTokensAndUuidsAreKept() {
        val base64 = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789+/"
        assertTrue(base64.length >= 32)
        val out = redactText("blob $base64 tail", LogRedactionLevel.NONE)
        assertFalse(out.contains(base64))
        assertTrue(out.contains("<redacted>"))

        val normal = "This is a long ordinary sentence with words, numbers 1234567890 and punctuation."
        assertEquals(normal, redactText(normal, LogRedactionLevel.NONE))

        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        assertEquals("rule $uuid ok", redactText("rule $uuid ok", LogRedactionLevel.NONE))

        val lowerHex = "0123456789abcdef0123456789abcdef"
        assertEquals("hash $lowerHex ok", redactText("hash $lowerHex ok", LogRedactionLevel.NONE))
    }

    @Test
    fun pathsLevelRedactsFilesBasenamesSegmentsAndUnicodePathsStably() {
        val paths = listOf(
            "/storage/emulated/0/Documents/Report.pdf",
            "photos/2026/beach.jpg",
            "📁/фото/кот.jpg",
        )
        val text = "Uploaded /storage/emulated/0/Documents/Report.pdf and photos/2026/beach.jpg; " +
            "basename Report.pdf; emoji 📁/фото/кот.jpg; uppercase REPORT.PDF"
        val out = redactText(text, LogRedactionLevel.PATHS, filePaths = paths)

        for (sensitive in listOf(
            "/storage/emulated/0/Documents/Report.pdf",
            "Report.pdf",
            "REPORT.PDF",
            "photos/2026/beach.jpg",
            "beach.jpg",
            "2026",
            "📁/фото/кот.jpg",
            "кот.jpg",
            "фото",
        )) {
            assertFalse("leaked $sensitive", out.contains(sensitive, ignoreCase = true))
        }
        assertTrue(pathPlaceholder.containsMatchIn(out))
        assertTrue(out.contains("Uploaded"))
        assertTrue(out.contains("basename"))

        // Same value gets the same placeholder; different values differ.
        val repeated = redactText("Report.pdf and Report.pdf", LogRedactionLevel.PATHS, filePaths = paths)
        val found = pathPlaceholder.findAll(repeated).map { it.value }.toList()
        assertEquals(2, found.size)
        assertEquals(found[0], found[1])
        val other = redactText("beach.jpg", LogRedactionLevel.PATHS, filePaths = paths)
        assertNotEquals(found[0], other)

        // Idempotent at PATHS.
        val twice = redactText(out, LogRedactionLevel.PATHS, filePaths = paths)
        assertEquals(out, twice)

        // Rule names are not dictionary-redacted as names at PATHS unless the
        // conservative path heuristic/dictionary happens to match a token.
        assertEquals(
            "Sync: Photos",
            redactText("Sync: Photos", LogRedactionLevel.PATHS, ruleNames = listOf("Photos")),
        )
    }

    @Test
    fun pathsLevelHashesUrlPathsAndHidesQueriesButKeepsHost() {
        val url = "https://dav.example.com/remote.php/dav/files/me/SecretFolder/Report.pdf?token=tok123&x=1#frag"
        val out = redactText(url, LogRedactionLevel.PATHS)
        assertTrue("$out", out.startsWith("https://dav.example.com/<path:"))
        assertFalse(out.contains("SecretFolder"))
        assertFalse(out.contains("Report.pdf"))
        assertFalse(out.contains("tok123"))
        assertFalse(out.contains("x=1"))
        assertFalse(out.contains("frag"))
        assertTrue(out.contains("?<redacted>"))
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS))
    }

    @Test
    fun strictRedactsNamesAddressesAndKeepsOutcomeCounts() {
        val text = """
            Sync: Photos Sync uploaded 5, downloaded 2, conflicts 0, errors 1
            Profile Home NAS on nas.local (192.168.1.20) wifi HomeWiFi user alice-user
            owner@example.com path /storage/emulated/0/Documents/Report.pdf
            URL https://dav.example.com/remote.php/dav/files/me/secret?token=tok#f
        """.trimIndent()
        fun run(input: String) = redactText(
            input,
            LogRedactionLevel.STRICT,
            ruleNames = listOf("Photos Sync"),
            profileNames = listOf("Home NAS"),
            filePaths = listOf("/storage/emulated/0/Documents/Report.pdf"),
            sensitiveValues = listOf("HomeWiFi", "alice-user", "nas.local"),
        )

        val out = run(text)
        for (sensitive in listOf(
            "Photos Sync",
            "Photos",
            "Home NAS",
            "nas.local",
            "192.168.1.20",
            "HomeWiFi",
            "alice-user",
            "owner@example.com",
            "Report.pdf",
            "Documents",
            "dav.example.com",
            "secret?token",
            "tok#f",
        )) {
            assertFalse("leaked $sensitive: $out", out.contains(sensitive))
        }
        assertTrue(out.contains("uploaded 5, downloaded 2, conflicts 0, errors 1"))
        assertTrue(namePlaceholder.containsMatchIn(out))
        assertTrue(hostPlaceholder.containsMatchIn(out))
        assertTrue(userPlaceholder.containsMatchIn(out))
        assertTrue(pathPlaceholder.containsMatchIn(out))
        assertTrue(urlPlaceholder.containsMatchIn(out))

        assertEquals(out, run(out))
        assertEquals(out, redactText(out, LogRedactionLevel.STRICT))
    }

    @Test
    fun strictHandlesRepresentativeLogsAndIsIdempotentAtEveryLevel() {
        val secrets = listOf("hunter2", "p@ss word")
        val text = """
            Sync: Photos Sync failed: GET https://alice:hunter2@dav.example.com/remote.php/dav/files/alice/Report.pdf?token=abc123
            Authorization: Bearer abcdef1234567890
            Cookie: sid=abc123; theme=dark
            password="p@ss word"
            path /storage/emulated/0/Documents/Report.pdf contact owner@example.com host 10.0.0.5
        """.trimIndent()
        val ruleNames = listOf("Photos Sync")
        val profileNames = listOf("Home NAS")
        val filePaths = listOf("/storage/emulated/0/Documents/Report.pdf")
        val sensitiveValues = listOf("alice-secret-ssid")

        for (level in LogRedactionLevel.values()) {
            val once = redactText(
                text,
                level,
                knownSecrets = secrets,
                ruleNames = ruleNames,
                profileNames = profileNames,
                filePaths = filePaths,
                sensitiveValues = sensitiveValues,
            )
            val twice = redactText(
                once,
                level,
                knownSecrets = secrets,
                ruleNames = ruleNames,
                profileNames = profileNames,
                filePaths = filePaths,
                sensitiveValues = sensitiveValues,
            )
            assertEquals("not idempotent at $level", once, twice)
            assertFalse(once.contains("hunter2"))
            assertFalse(once.contains("p@ss word"))
            assertFalse(once.contains("abc123"))
        }
    }

    @Test
    fun redactUrlLevelsAndMalformedInput() {
        val url = "https://bob:s3cr3t@dav.example.com:8443/remote.php/dav/files/bob/Private/Report.pdf?token=tok1&x=1#frag"
        val none = redactUrl(url, LogRedactionLevel.NONE)
        assertTrue(none.contains("https://<redacted>@dav.example.com:8443/remote.php/dav/files/bob/Private/Report.pdf?token=<redacted>&x=1#<redacted>"))
        assertFalse(none.contains("s3cr3t"))
        assertFalse(none.contains("tok1"))
        assertFalse(none.contains("frag"))
        assertEquals(none, redactUrl(none, LogRedactionLevel.NONE))

        val paths = redactUrl(url, LogRedactionLevel.PATHS)
        assertTrue(paths.startsWith("https://<redacted>@dav.example.com:8443/<path:"))
        assertTrue(paths.contains("?<redacted>"))
        assertFalse(paths.contains("Private"))
        assertFalse(paths.contains("Report.pdf"))
        assertFalse(paths.contains("x=1"))
        assertFalse(paths.contains("tok1"))
        assertFalse(paths.contains("frag"))
        assertTrue(paths.contains("#<redacted>"))
        assertEquals(paths, redactUrl(paths, LogRedactionLevel.PATHS))

        val strict = redactUrl(url, LogRedactionLevel.STRICT)
        assertTrue(urlPlaceholder.matches(strict))
        assertEquals(strict, redactUrl(strict, LogRedactionLevel.STRICT))
        assertNotEquals(strict, redactUrl("https://other.example.com/path", LogRedactionLevel.STRICT))
        assertFalse(strict.contains("dav.example.com"))

        // Known secrets are removed even at NONE.
        val known = redactUrl(
            "https://dav.example.com/files/secretpath?x=1",
            LogRedactionLevel.NONE,
            knownSecrets = listOf("secretpath"),
        )
        assertFalse(known.contains("secretpath"))
        assertTrue(known.contains("x=1"))

        // Malformed / empty inputs never throw and never leak query secrets.
        assertEquals("", redactUrl("", LogRedactionLevel.NONE))
        assertEquals("", redactUrl("   ", LogRedactionLevel.PATHS))
        val malformedNone = redactUrl("not a url token=abc123&x=1", LogRedactionLevel.NONE)
        assertFalse(malformedNone.contains("abc123"))
        assertTrue(malformedNone.contains("x=1"))
        val malformedPaths = redactUrl("not a url token=abc123", LogRedactionLevel.PATHS)
        assertFalse(malformedPaths.contains("abc123"))
        assertTrue(urlPlaceholder.matches(malformedPaths))
        val malformedStrict = redactUrl("not a url", LogRedactionLevel.STRICT)
        assertTrue(urlPlaceholder.matches(malformedStrict))
        assertEquals("https://", redactUrl("https://", LogRedactionLevel.NONE))
    }

    @Test
    fun redactEntriesCopiesAndAutoRedactsConflictPaths() {
        val entry = SyncLogEntry(
            id = "log-1",
            timestampEpochMs = 123L,
            title = "Sync: Photos",
            message = "Uploaded /storage/emulated/0/Documents/Report.pdf and photos/2026/beach.jpg",
            success = false,
            outcome = "ERROR",
            ruleId = "rule-uuid-1234",
            conflicts = listOf(ConflictInfo("photos/2026/beach.jpg", 10L, 20L)),
        )

        val none = redactEntries(listOf(entry), LogRedactionLevel.NONE)
        assertEquals(listOf(entry), none)

        val paths = redactEntries(
            listOf(entry),
            LogRedactionLevel.PATHS,
            filePaths = listOf("/storage/emulated/0/Documents/Report.pdf"),
        ).single()
        assertEquals("log-1", paths.id)
        assertEquals(123L, paths.timestampEpochMs)
        assertEquals("rule-uuid-1234", paths.ruleId)
        assertEquals(false, paths.success)
        assertEquals("ERROR", paths.outcome)
        assertFalse(paths.message.contains("Report.pdf"))
        assertFalse(paths.message.contains("beach.jpg"))
        assertFalse(paths.conflicts.single().relativePath.contains("beach.jpg"))
        assertTrue(pathPlaceholder.matches(paths.conflicts.single().relativePath))
        assertEquals(10L, paths.conflicts.single().localSize)
        assertEquals(20L, paths.conflicts.single().remoteSize)
        // Auto-collected path segment "photos" is conservative and also hides
        // the same word in the title at PATHS.
        assertTrue(pathPlaceholder.containsMatchIn(paths.title))
        assertFalse(paths.title.contains("Photos"))

        val strict = redactEntries(
            listOf(entry),
            LogRedactionLevel.STRICT,
            ruleNames = listOf("Photos"),
        ).single()
        assertFalse(strict.title.contains("Photos"))
        // "photos" also appears as a conflict path segment, so it may use either
        // the path or name placeholder; both hide the value.
        assertTrue(
            pathPlaceholder.containsMatchIn(strict.title) ||
                namePlaceholder.containsMatchIn(strict.title),
        )
        assertTrue(idPlaceholder.matches(strict.ruleId!!))
        assertTrue(pathPlaceholder.matches(strict.conflicts.single().relativePath))

        val secretEntry = entry.copy(
            title = "Sync with hunter2",
            message = "Authorization: Bearer hunter2token",
            conflicts = listOf(ConflictInfo("a/hunter2.txt", 1L, 2L)),
        )
        val secretOut = redactEntries(
            listOf(secretEntry),
            LogRedactionLevel.NONE,
            knownSecrets = listOf("hunter2"),
        ).single()
        assertFalse(secretOut.title.contains("hunter2"))
        assertFalse(secretOut.message.contains("hunter2"))
        assertFalse(secretOut.conflicts.single().relativePath.contains("hunter2"))

        val noRule = entry.copy(ruleId = null)
        assertEquals(null, redactEntries(listOf(noRule), LogRedactionLevel.STRICT).single().ruleId)
        assertTrue(redactEntries(emptyList(), LogRedactionLevel.STRICT).isEmpty())
    }

    @Test
    fun longInputIsBoundedWithTruncationMarker() {
        val long = "x".repeat(LogRedaction.MAX_OUTPUT_CHARS + 5000) + " tailSecret"
        val out = redactText(long, LogRedactionLevel.NONE, knownSecrets = listOf("tailSecret"))
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertTrue(out.endsWith("…[truncated]"))
        assertFalse(out.contains("tailSecret"))

        val emoji = "😀".repeat(LogRedaction.MAX_OUTPUT_CHARS)
        val emojiOut = redactText(emoji, LogRedactionLevel.NONE)
        assertTrue(emojiOut.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertTrue(emojiOut.endsWith("…[truncated]"))
        assertNoUnmatchedSurrogates(emojiOut)
    }

    @Test
    fun emptyAndMalformedInputsDoNotThrow() {
        assertEquals("", redactText("", LogRedactionLevel.NONE))
        assertEquals("", redactText("", LogRedactionLevel.STRICT, knownSecrets = listOf("x")))
        val weird = "http:// ??? &&== -----BEGIN PRIVATE KEY-----\nunterminated\n\u0000control"
        val out = redactText(weird, LogRedactionLevel.STRICT)
        assertFalse(out.contains("unterminated"))
        assertTrue(out.contains("???"))
        // Lone high surrogate and control characters survive redaction safely.
        val lone = "abc\uD83Ddef"
        val loneOut = redactText(lone, LogRedactionLevel.PATHS)
        assertTrue(loneOut.contains("abc"))
    }

    @Test
    fun structuredJsonXmlAndAngleSecretsAreRedactedAtAllLevels() {
        val text = """
            {"password":"hunter2","token":"tok-json","api_key":"key-json"} {'secret': 'single quoted secret'}
            <password>xmlPass</password><token>xmlTok</token><auth:session>xmlSession</auth:session>
            password=<angleSecret> token=<angleTok>
            password="quoted value with spaces" secret_key='single quoted with spaces'
        """.trimIndent()
        val values = listOf(
            "hunter2", "tok-json", "key-json", "single quoted secret",
            "xmlPass", "xmlTok", "xmlSession", "angleSecret", "angleTok",
            "quoted value with spaces", "single quoted with spaces",
        )
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            for (value in values) {
                assertFalse("$level leaked $value: $out", out.contains(value))
            }
            assertTrue(out.contains("<redacted>"))
            assertEquals("not idempotent at $level", out, redactText(out, level))
            // Normal prose is preserved.
            val normal = "The monkey ate a secretary's lunch; keyboard layout unchanged."
            assertEquals(normal, redactText(normal, level))
        }
        val none = redactText(text, LogRedactionLevel.NONE)
        assertTrue(none.contains("\"password\":\"<redacted>\""))
        assertTrue(none.contains("<password><redacted></password>"))
    }

    @Test
    fun prefixedUnderscoreKeysAndHeadersAreRedactedWithoutOverRedactingWords() {
        val text = "my_password=userPass secret_key=secretKeyValue\n" +
            "X_API_KEY: headerApiKey\n" +
            "Set_Cookie: sid=setCookieSecret; HttpOnly\n" +
            "X_Custom-Token: customToken\n" +
            "Authorization: Basic dXNlcjpwYXNz\r\n hunter2\r\n\tmoreSecret\r\nnextLine"
        val secrets = listOf(
            "userPass", "secretKeyValue", "headerApiKey", "setCookieSecret",
            "customToken", "dXNlcjpwYXNz", "hunter2", "moreSecret",
        )
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            for (secret in secrets) {
                assertFalse("$level leaked $secret: $out", out.contains(secret))
            }
            assertTrue(out.contains("nextLine"))
            val normal = "monkey: banana; secretary: note; keyboard: layout; myword=keep"
            assertEquals(normal, redactText(normal, level))
        }
    }

    @Test
    fun foldedHeaderContinuationLinesRedactUntilNonContinuation() {
        val text = "Authorization: Basic abcdef123456\r\n hunter2\r\n\tsecondContinuation\nNext line ok"
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            assertFalse(out.contains("hunter2"))
            assertFalse(out.contains("secondContinuation"))
            assertFalse(out.contains("abcdef123456"))
            assertTrue(out.contains("Next line ok"))
            assertEquals(out, redactText(out, level))
        }
    }

    @Test
    fun placeholderSplitInjectionIsStillRedactedAndPlaceholdersAreIdempotent() {
        val text = "password=<redacted>hunter2 Authorization: <redacted>hunter2 token=<redacted>-tail"
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            assertFalse("$level leaked hunter2: $out", out.contains("hunter2"))
            assertFalse("$level leaked tail: $out", out.contains("tail"))
            assertTrue(out.contains("<redacted>"))
            assertEquals(out, redactText(out, level))
        }
        val standalone = "already <redacted> and <path:0123456789ab>"
        assertEquals(standalone, redactText(standalone, LogRedactionLevel.NONE))
        assertEquals(standalone, redactText(standalone, LogRedactionLevel.PATHS))
    }

    @Test
    fun knownSecretsWithPlaceholderCollisionAndRegexReplacementCharsAreSafe() {
        val secrets = listOf(
            "<path:0123456789ab>",
            "<redacted>",
            "dollar\$1\\backslash\$0",
            "C:\\tmp\\\$secret.txt",
        )
        val text = "collision <path:0123456789ab> placeholder <redacted> " +
            "raw dollar\$1\\backslash\$0 path C:\\tmp\\\$secret.txt end"
        val out = redactText(text, LogRedactionLevel.PATHS, knownSecrets = secrets)
        assertFalse(out.contains("0123456789ab"))
        assertFalse(out.contains("dollar\$1"))
        assertFalse(out.contains("\\backslash"))
        assertFalse(out.contains("C:\\tmp"))
        assertFalse(out.contains("\$secret.txt"))
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS, knownSecrets = secrets))

        val path = "C:\\tmp\\\$folder\\file.txt"
        val pathOut = redactText("file $path end", LogRedactionLevel.PATHS, filePaths = listOf(path))
        assertFalse(pathOut.contains("\$folder"))
        assertFalse(pathOut.contains("file.txt"))
        assertTrue(pathOut.contains("<path:"))
        assertEquals(
            pathOut,
            redactText(pathOut, LogRedactionLevel.PATHS, filePaths = listOf(path)),
        )
    }

    @Test
    fun queryParsingSupportsSemicolonBracketsEncodingAndNewKeys() {
        val urls = listOf(
            "https://host/p?a=1;%74oken=hunter2",
            "https://host/p?user[password]=hunter2",
            "https://host/p?auth[session]=hunter2",
            "https://host/p?a=1;session=hunter2",
            "https://host/p?user%5Bpassword%5D=hunter2",
            "https://host/p?sid=hunter2&jwt=hunter2&bearer=hunter2&access_token=hunter2&refresh_token=hunter2&passphrase=hunter2",
        )
        for (url in urls) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked hunter2 for $url: $out", out.contains("hunter2"))
                assertEquals(out, redactUrl(out, level))
            }
            val none = redactUrl(url, LogRedactionLevel.NONE)
            assertFalse(none.contains("hunter2"))
            assertTrue(none.contains("<redacted>"))
        }
        val none = redactUrl("https://host/p?a=1;%74oken=hunter2&x=keep", LogRedactionLevel.NONE)
        assertEquals("https://host/p?a=1;%74oken=<redacted>&x=keep", none)
    }

    @Test
    fun schemeRelativeAndMalformedUserinfoUrlsAreRedactedAtAllLevels() {
        val schemeRelative = "//user:pass@host/path/file.txt?token=tok#frag"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(schemeRelative, level)
            assertFalse("$level leaked user/pass: $out", out.contains("user"))
            assertFalse("$level leaked pass: $out", out.contains("pass"))
            assertFalse(out.contains("=tok"))
            assertFalse(out.contains("frag"))
            assertEquals(out, redactUrl(out, level))
            assertFalse(out.contains("user"))
            assertFalse(out.contains("pass"))
        }
        val none = redactUrl(schemeRelative, LogRedactionLevel.NONE)
        assertEquals("//<redacted>@host/path/file.txt?token=<redacted>#<redacted>", none)
        val paths = redactUrl(schemeRelative, LogRedactionLevel.PATHS)
        assertTrue(paths.startsWith("//<redacted>@host/<path:"))
        assertTrue(paths.contains("?<redacted>#<redacted>"))
        val strict = redactUrl(schemeRelative, LogRedactionLevel.STRICT)
        assertTrue(urlPlaceholder.matches(strict))

        // Embedded in free text, scheme-relative userinfo is stripped too.
        val text = "open //user:pass@host/path then next"
        for (level in LogRedactionLevel.values()) {
            val out = redactText(text, level)
            assertFalse("$level leaked user", out.contains("user"))
            assertFalse("$level leaked pass", out.contains("pass"))
            assertTrue(out.contains("then next"))
        }

        // Malformed `?`/`#` inside userinfo must not leak fragments.
        for (malformed in listOf(
            "https://user:p?ss@10.0.0.5/path?x=1",
            "https://user:p#ss@10.0.0.5/path#frag",
            "https://user:p?ss@singlelabel/path",
            "https://user:p#ss@singlelabel/path",
        )) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(malformed, level)
                assertFalse("$level leaked user in $malformed: $out", out.contains("user"))
                assertFalse("$level leaked p?ss/p#ss in $malformed: $out", out.contains("p?ss"))
                assertFalse("$level leaked p#ss in $malformed: $out", out.contains("p#ss"))
                assertFalse(out.contains("p?ss"))
                assertFalse(out.contains("p#ss"))
                assertEquals(out, redactUrl(out, level))
            }
            val noneOut = redactUrl(malformed, LogRedactionLevel.NONE)
            assertTrue(noneOut.startsWith("https://<redacted>@"))
            val strictOut = redactUrl(malformed, LogRedactionLevel.STRICT)
            assertTrue(urlPlaceholder.matches(strictOut))
        }
    }

    @Test
    fun redactUrlOutputIsBounded() {
        val longUrl = "https://user:pass@host.example.com/" + "a".repeat(LogRedaction.MAX_OUTPUT_CHARS + 1000)
        val out = redactUrl(longUrl, LogRedactionLevel.NONE)
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertTrue(out.endsWith("…[truncated]"))
        assertFalse(out.contains("user"))
        assertFalse(out.contains("pass"))
    }

    @Test
    fun shortPathSegmentsDoNotRewriteProseOrUrlHosts() {
        val paths = listOf("remote.php/dav/files/me/Report.pdf")
        val text = "Host https://dav.example.com/remote.php/dav/files/me/Report.pdf and word david/davos"
        val out = redactText(text, LogRedactionLevel.PATHS, filePaths = paths)
        assertTrue("URL host must be kept: $out", out.contains("https://dav.example.com/"))
        assertFalse(out.contains("Report.pdf"))
        assertTrue(out.contains("david"))
        assertTrue(out.contains("davos"))
        val placeholders = Regex("""<path:[^>]*>""").findAll(out).map { it.value }.toList()
        assertTrue("expected a path placeholder: $out", placeholders.isNotEmpty())
        assertTrue("malformed path placeholder: $placeholders", placeholders.all { pathPlaceholder.matches(it) })
        assertTrue(out.contains("https://dav.example.com/<path:"))
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS, filePaths = paths))
    }

    @Test
    fun singleEntryConflictPathIsAutoCollectedAndRedacted() {
        val path = "SecretDir/unique-conflict-name.txt"
        val entry = SyncLogEntry(
            id = "log-1",
            timestampEpochMs = 1L,
            title = "Conflict $path",
            message = "Conflict at $path",
            success = false,
            outcome = "CONFLICT",
            conflicts = listOf(ConflictInfo(path, 1L, 2L)),
        )
        val out = LogRedaction.redactEntry(entry, LogRedactionLevel.PATHS)
        assertFalse(out.title.contains("unique-conflict-name.txt"))
        assertFalse(out.message.contains("unique-conflict-name.txt"))
        assertFalse(out.message.contains("SecretDir"))
        assertTrue(pathPlaceholder.matches(out.conflicts.single().relativePath))
        assertTrue(out.message.contains("<path:"))
        assertEquals(out, LogRedaction.redactEntry(out, LogRedactionLevel.PATHS))
    }

    @Test
    fun massiveAndBoundaryInputsAreBoundedAndDoNotLeakSplitSecrets() {
        val secret = "superSecretBoundaryValue"
        val splitAt = LogRedaction.MAX_INPUT_CHARS - 5
        val huge = "a".repeat(splitAt) + secret + " tail"
        val out = redactText(huge, LogRedactionLevel.NONE, knownSecrets = listOf(secret))
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(out.contains(secret.take(5)))
        assertTrue(out.endsWith("…[truncated]"))

        // A URL token split at the input cap is dropped entirely rather than
        // leaking a partial unparsed userinfo fragment.
        val hugeUrl = "//user:pass@" + "b".repeat(LogRedaction.MAX_INPUT_CHARS + 1000)
        val urlOut = redactText(hugeUrl, LogRedactionLevel.NONE)
        assertTrue(urlOut.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(urlOut.contains("user"))
        assertFalse(urlOut.contains("pass"))

        // Massive unicode input remains bounded and surrogate-safe.
        val hugeEmoji = "😀".repeat(LogRedaction.MAX_INPUT_CHARS)
        val emojiOut = redactText(hugeEmoji, LogRedactionLevel.PATHS)
        assertTrue(emojiOut.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertNoUnmatchedSurrogates(emojiOut)
    }


    @Test
    fun longJsonValuesAndUnclosedQuotesAreRedactedWithoutStackOverflow() {
        val long5k = "s".repeat(5000) + "tail5000"
        val long100k = "z".repeat(100_000) + "tail100k"
        val unclosed = "u".repeat(100_000) + "tailUnclosed"
        val texts = listOf(
            "{\"password\":\"$long5k\"}",
            "{\"token\":\"$long100k\"}",
            "{'secret':'$long100k'}",
            "{\"api_key\":\"$unclosed",
            "{\"password\":\"$long100k\nnextLine",
        )
        for (level in LogRedactionLevel.values()) {
            for (text in texts) {
                val out = redactText(text, level)
                assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
                assertNoUnmatchedSurrogates(out)
                assertFalse(out.contains("tail5000"))
                assertFalse(out.contains("tail100k"))
                assertFalse(out.contains("tailUnclosed"))
                assertTrue(out.contains("<redacted>"))
                assertEquals("not idempotent at $level", out, redactText(out, level))
            }
        }
        val multiline = redactText(texts[4], LogRedactionLevel.NONE)
        assertTrue(multiline.contains("nextLine"))
    }

    @Test
    fun longStructuredInputsDoNotOverflowOrBacktrack() {
        val long = "a".repeat(100_000)
        val mixed = "AbCdEf0123456789".repeat(6000)
        val cases = listOf(
            "<password>$long",
            "<password>" + "x".repeat(5000) + "<nested>" + "y".repeat(5000) + "</password>",
            "Authorization: Bearer $long",
            "Authorization:\r\n $long\r\n\t$long",
            "password=\"$long\"",
            "password=$long",
            "password=<$long>",
            "password=<$long",
            "my_password=$long&x=1",
            "https://host/p?token=$long&x=1",
            "<password>".repeat(2000) + "secretTail",
            "<password>x</password>".repeat(1000),
            "blob $mixed",
        )
        for (case in cases) {
            val out = redactText(case, LogRedactionLevel.NONE)
            assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
            assertNoUnmatchedSurrogates(out)
            assertFalse("leaked long value", out.contains(long))
            assertFalse("leaked mixed token", out.contains(mixed))
            assertFalse(out.contains("secretTail"))
        }
        // Mini-scaled XML pairs remain idempotent and fully redacted.
        val repeated = "<password>x</password>".repeat(100)
        val repeatedOut = redactText(repeated, LogRedactionLevel.NONE)
        assertEquals(repeatedOut, redactText(repeatedOut, LogRedactionLevel.NONE))
        assertFalse(repeatedOut.contains(">x<"))
    }

    @Test
    fun inputCapDropsPartialBoundaryTokensAndKnownSecretFragments() {
        val token = "x=//user:superSecret@host/"
        val partial = token.take(20)
        assertTrue(partial.contains("//user:superSecret"))
        assertFalse(partial.contains('@'))

        // Calibrated so the cut falls just before '@', with a huge redactable
        // known-secret prefix that collapses and would let the fragment survive
        // the output cap without the fix.
        val secretPrefix = "S".repeat(LogRedaction.MAX_INPUT_CHARS - partial.length)
        val calibrated = secretPrefix + token + "z".repeat(1000)
        for (level in LogRedactionLevel.values()) {
            val out = redactText(calibrated, level, knownSecrets = listOf(secretPrefix))
            assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
            assertNoUnmatchedSurrogates(out)
            assertFalse("$level leaked superSecret: $out", out.contains("superSecret"))
            assertFalse("$level leaked partial userinfo: $out", out.contains("//user"))
            assertTrue(out.endsWith("…[truncated]"))
        }

        // Direct capInput observation.
        val plainPrefix = "A".repeat(LogRedaction.MAX_INPUT_CHARS - partial.length)
        val (directKept, directCapped) = LogRedaction.capInputForTest(plainPrefix + token)
        assertTrue(directCapped)
        assertTrue(directKept.length <= LogRedaction.MAX_INPUT_CHARS)
        assertFalse(directKept.contains("superSecret"))
        assertFalse(directKept.contains("user"))

        // Huge single 256KiB token.
        val hugeSingle = "Q".repeat(LogRedaction.MAX_INPUT_CHARS + 100)
        for (level in LogRedactionLevel.values()) {
            val out = redactText(hugeSingle, level)
            assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
            assertFalse(out.contains("Q".repeat(64)))
            assertTrue(out.endsWith("…[truncated]"))
            assertNoUnmatchedSurrogates(out)
        }

        // Long token before `://`.
        val longSchemeToken = "a".repeat(LogRedaction.MAX_INPUT_CHARS - 10) +
            "://user:superSecret@host/" + "z".repeat(1000)
        for (level in LogRedactionLevel.values()) {
            val out = redactText(longSchemeToken, level)
            assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
            assertFalse("$level leaked superSecret: $out", out.contains("superSecret"))
            assertFalse("$level leaked userinfo: $out", out.contains("user:"))
        }

        // Known secret split across the boundary.
        val known = "BoundarySecretValue"
        val splitText = "a".repeat(LogRedaction.MAX_INPUT_CHARS - 5) + known + " tail"
        val (kept, capped) = LogRedaction.capInputForTest(splitText, listOf(known))
        assertTrue(capped)
        assertFalse(kept.contains(known.take(5)))
        assertFalse(kept.contains(known))
    }

    @Test
    fun xmlSecretsFailClosedForMalformedNestedCdataMultilineAndNamespaces() {
        val cases = listOf(
            "<password>abc<def</password>" to listOf("abc<def", "abc", "def"),
            "<password>hunter2<other>" to listOf("hunter2", "<other>"),
            "<password>secret</password broken" to listOf("secret", "broken"),
            "<password><![CDATA[hunter2]]></password>" to listOf("hunter2", "CDATA"),
            "<password>hunter2\n<next>after" to listOf("hunter2", "<next>", "after"),
            "<token>tailSecret" to listOf("tailSecret"),
            "<PASSWORD>upperSecret</PASSWORD >" to listOf("upperSecret"),
            "<ns:password>nsSecret</ns:password>" to listOf("nsSecret"),
            "<password type=\"a>b\">attrSecret</password>" to listOf("attrSecret"),
            "<password>part1<other>x</other>part2</password>" to listOf("part1", "part2"),
            "<password>secret1</password broken</password>" to listOf("secret1"),
        )
        for ((text, forbidden) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                for (value in forbidden) {
                    assertFalse("$level leaked $value for $text: $out", out.contains(value))
                }
                assertTrue("$level did not redact $text: $out", out.contains("<redacted>"))
                assertEquals("not idempotent at $level for $text", out, redactText(out, level))
            }
        }
        val multi = "<password>p1</password><token>t1</token><secret>s1</secret>"
        val multiOut = redactText(multi, LogRedactionLevel.NONE)
        for (v in listOf("p1", "t1", "s1")) assertFalse(multiOut.contains(v))
        assertEquals(3, Regex("<redacted>").findAll(multiOut).count())
        assertEquals(multiOut, redactText(multiOut, LogRedactionLevel.NONE))
        val prose = "The sign said a < b and x <passwordx> stays."
        assertEquals(prose, redactText(prose, LogRedactionLevel.NONE))
    }

    @Test
    fun foldedHeadersWithEmptyFirstLineValueRedactAllContinuations() {
        val cases = listOf(
            "Authorization:\r\n hunter2\r\n\tmore" to listOf("hunter2", "more"),
            "Authorization:\n\thunter2\nnext" to listOf("hunter2"),
            "aUtHoRiZaTiOn:\n secretToken\r\n\tsecond\nnext" to listOf("secretToken", "second"),
            "X_API_KEY:\n\tapiSecret\nnext" to listOf("apiSecret"),
            "Set_Cookie:\r\n cookieSecret\r\n\tsecond\nnext" to listOf("cookieSecret", "second"),
        )
        for ((text, forbidden) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                for (value in forbidden) {
                    assertFalse("$level leaked $value for $text: $out", out.contains(value))
                }
                if (text.contains("next")) assertTrue("$level swallowed next line: $out", out.contains("next"))
                assertTrue(out.contains("<redacted>"))
                assertEquals("not idempotent at $level", out, redactText(out, level))
            }
        }
        val folded = redactText("Authorization:\n\thunter2\nnext", LogRedactionLevel.NONE)
        assertTrue(folded.startsWith("Authorization:"))
        assertTrue(folded.endsWith("\nnext"))
    }

    @Test
    fun longUrlSchemesAreRedactedInUrlAndTextAtAllLevels() {
        val scheme = "abcdefghijklmnopqrstuvwxyzabcdefg"
        assertTrue(scheme.length > 32)
        val url = "$scheme://user:pass@host.example.com/private/Report.pdf?token=tok123#frag"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(url, level)
            assertFalse(out.contains("user"))
            assertFalse(out.contains("pass"))
            assertFalse(out.contains("tok123"))
            assertFalse(out.contains("frag"))
            when (level) {
                LogRedactionLevel.NONE -> assertTrue(
                    out.startsWith("$scheme://<redacted>@host.example.com/private/Report.pdf?token=<redacted>#<redacted>"),
                )
                LogRedactionLevel.PATHS -> {
                    assertFalse(out.contains("Report.pdf"))
                    assertTrue(out.startsWith("$scheme://<redacted>@host.example.com/<path:"))
                    assertTrue(out.contains("?<redacted>#<redacted>"))
                }
                LogRedactionLevel.STRICT -> {
                    assertFalse(out.contains("Report.pdf"))
                    assertTrue(urlPlaceholder.matches(out))
                }
            }
            assertEquals("redactUrl not idempotent at $level", out, redactUrl(out, level))

            val embedded = redactText("GET $url then done", level)
            assertFalse(embedded.contains("user"))
            assertFalse(embedded.contains("pass"))
            assertFalse(embedded.contains("tok123"))
            assertFalse(embedded.contains("frag"))
            assertTrue(embedded.contains("then done"))
            if (level == LogRedactionLevel.NONE) assertTrue(embedded.contains("$scheme://"))
            if (level == LogRedactionLevel.STRICT) assertTrue(urlPlaceholder.containsMatchIn(embedded))
            assertEquals("embedded not idempotent at $level", embedded, redactText(embedded, level))
        }
        val veryLongScheme = "a".repeat(100)
        val veryLong = redactUrl("$veryLongScheme://u:p@host/x?token=s", LogRedactionLevel.NONE)
        assertFalse(veryLong.contains("u:p"))
        assertFalse(veryLong.contains("=s"))
        assertTrue(veryLong.startsWith("$veryLongScheme://<redacted>@host/x?token=<redacted>"))
    }

    @Test
    fun queryAtSignMalformedPercentKeysAndStructuredQueryValuesAreRedacted() {
        assertEquals(
            "https://host?x=a@b&token=<redacted>",
            redactUrl("https://host?x=a@b&token=secret", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://dav.example.com?token=<redacted>",
            redactUrl("https://dav.example.com?token=abc@def", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host?email=a@b.com",
            redactUrl("https://host?email=a@b.com", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host/p?next=password=<redacted>&x=1",
            redactUrl("https://host/p?next=password=hunter2&x=1", LogRedactionLevel.NONE),
        )
        val noneMalformed1 = redactUrl("https://host/p?x=%ZZtoken=secret", LogRedactionLevel.NONE)
        assertFalse(noneMalformed1.contains("secret"))
        assertTrue(noneMalformed1.contains("<redacted>"))
        val noneMalformed2 = redactUrl("https://host/p?%74oken%ZZ=secret", LogRedactionLevel.NONE)
        assertFalse(noneMalformed2.contains("secret"))
        assertTrue(noneMalformed2.contains("<redacted>"))
        val noneValid = redactUrl("https://host/p?%74oken=hunter2&x=1", LogRedactionLevel.NONE)
        assertEquals("https://host/p?%74oken=<redacted>&x=1", noneValid)
        val noneBracket = redactUrl("https://host/p?user%5Bpassword%5D=hunter2&x=1", LogRedactionLevel.NONE)
        assertFalse(noneBracket.contains("hunter2"))
        assertTrue(noneBracket.contains("x=1"))

        val urls = listOf(
            "https://host?x=a@b&token=secret",
            "https://dav.example.com?token=abc@def",
            "https://host?email=a@b.com",
            "https://host/p?next=password=hunter2&x=1",
            "https://host/p?x=%ZZtoken=secret",
            "https://host/p?%74oken%ZZ=secret",
            "https://user:p?ss@host/path",
        )
        for (url in urls) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked secret for $url: $out", out.contains("secret"))
                assertFalse("$level leaked hunter2 for $url: $out", out.contains("hunter2"))
                assertFalse(out.contains("abc@def"))
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertFalse("$level leaked embedded secret for $url: $embedded", embedded.contains("secret"))
                assertFalse("$level leaked embedded hunter2 for $url: $embedded", embedded.contains("hunter2"))
                assertTrue(embedded.contains("end"))
                assertEquals("embedded not idempotent at $level", embedded, redactText(embedded, level))
            }
        }
        val nonePreserved = redactText("GET https://host?email=a@b.com end", LogRedactionLevel.NONE)
        assertEquals("GET https://host?email=a@b.com end", nonePreserved)
    }

    @Test
    fun knownSecretsContainingPlaceholderTokensAndOverlapsAreRedacted() {
        val secret = "foo <path:0123456789ab> bar"
        for (level in LogRedactionLevel.values()) {
            val out = redactText("before $secret after", level, knownSecrets = listOf(secret))
            assertFalse(out.contains("foo"))
            assertFalse(out.contains("bar"))
            assertFalse(out.contains("0123456789ab"))
            assertTrue(out.contains("before"))
            assertTrue(out.contains("after"))
            assertEquals(out, redactText(out, level, knownSecrets = listOf(secret)))
        }
        val placeholderSecret = "foo <redacted> bar"
        val out2 = redactText("x $placeholderSecret y", LogRedactionLevel.NONE, knownSecrets = listOf(placeholderSecret))
        assertEquals("x <redacted> y", out2)

        val collision = redactText(
            "x <path:0123456789ab> y",
            LogRedactionLevel.PATHS,
            knownSecrets = listOf("<path:0123456789ab>"),
        )
        assertFalse(collision.contains("0123456789ab"))
        assertTrue(collision.contains("<redacted>"))

        val overlap = redactText(
            "abc<redacted>defghi",
            LogRedactionLevel.NONE,
            knownSecrets = listOf("abc<redacted>def", "<redacted>defghi"),
        )
        assertEquals("<redacted>", overlap)
        val both = redactText(
            secret,
            LogRedactionLevel.NONE,
            knownSecrets = listOf(secret, "<path:0123456789ab>"),
        )
        assertEquals("<redacted>", both)
    }

    @Test
    fun angleAssignmentsWithSpacesAndUnterminatedAnglesAreRedacted() {
        val cases = listOf(
            "password=<my secret>" to listOf("my secret", "secret>"),
            "password=<my secret> tail" to listOf("secret", "secret>"),
            "token=<unterminated secret more" to listOf("unterminated", "secret"),
            "api_key=<a b c&x=1" to listOf("a b", "b c"),
        )
        for ((text, forbidden) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                for (value in forbidden) {
                    assertFalse("$level leaked $value for $text: $out", out.contains(value))
                }
                assertTrue(out.contains("<redacted>"))
                assertEquals("not idempotent at $level", out, redactText(out, level))
            }
        }
        assertEquals(
            "password=<redacted>",
            redactText("password=<my secret>", LogRedactionLevel.NONE),
        )
        val withTail = redactText("password=<my secret> tail", LogRedactionLevel.NONE)
        assertEquals("password=<redacted> tail", withTail)
        val unterminated = redactText("api_key=<a b c&x=1", LogRedactionLevel.NONE)
        assertEquals("api_key=<redacted>&x=1", unterminated)
    }

    @Test
    fun colonAndAnglePrecededHeadersAndAssignmentsAreRedactedAtAllLevels() {
        val cases = listOf(
            "foo:Authorization: hunter2" to "hunter2",
            "user:password=secret" to "secret",
            "foo:token=abc" to "abc",
            "https://host?x=foo:token=secret" to "secret",
            "foo:Set-Cookie: a=b" to "a=b",
            "<password=secret>" to "secret",
        )
        for ((text, forbidden) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                assertFalse("$level leaked $forbidden for $text: $out", out.contains(forbidden))
                assertTrue(
                    "$level did not redact $text: $out",
                    out.contains("<redacted>") || urlPlaceholder.containsMatchIn(out),
                )
                assertEquals("not idempotent at $level for $text", out, redactText(out, level))
            }
        }
        val prose = "Note: user: example; keyboard: layout; secretary: note"
        assertEquals(prose, redactText(prose, LogRedactionLevel.NONE))
    }

    @Test
    fun queryAndFragmentAtSignsDoNotCorruptHostOrLeakSecretSuffix() {
        val querySecret = "https://host?token=zqxj@uvw/mno"
        val fragmentSecret = "https://host#token=zqxj@uvw/mno"
        val nonSecretQuery = "https://host?x=a@b/c"
        val validUserinfo = "https://user:pass@host/path"
        for (level in LogRedactionLevel.values()) {
            for (url in listOf(querySecret, fragmentSecret)) {
                val out = redactUrl(url, level)
                for (part in listOf("zqxj", "uvw", "mno")) {
                    assertFalse("$level leaked $part for $url: $out", out.contains(part))
                }
                if (level != LogRedactionLevel.STRICT) {
                    assertTrue(out.contains("host"))
                    assertFalse(out.contains("host?x") || out.contains("host#x"))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                for (part in listOf("zqxj", "uvw", "mno")) {
                    assertFalse("$level embedded leaked $part: $embedded", embedded.contains(part))
                }
                assertTrue(embedded.contains("end"))
                assertEquals(embedded, redactText(embedded, level))
            }

            val nonSecretOut = redactUrl(nonSecretQuery, level)
            when (level) {
                LogRedactionLevel.NONE -> assertEquals(nonSecretQuery, nonSecretOut)
                LogRedactionLevel.PATHS -> assertTrue(nonSecretOut.startsWith("https://host?<redacted>"))
                LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(nonSecretOut))
            }
            assertEquals(nonSecretOut, redactUrl(nonSecretOut, level))
            val nonSecretEmbedded = redactText("GET $nonSecretQuery end", level)
            assertTrue(nonSecretEmbedded.contains("end"))
            if (level == LogRedactionLevel.NONE) {
                assertEquals("GET $nonSecretQuery end", nonSecretEmbedded)
            }
            assertEquals(nonSecretEmbedded, redactText(nonSecretEmbedded, level))

            val validOut = redactUrl(validUserinfo, level)
            assertFalse(validOut.contains("user"))
            assertFalse(validOut.contains("pass"))
            when (level) {
                LogRedactionLevel.NONE -> assertEquals("https://<redacted>@host/path", validOut)
                LogRedactionLevel.PATHS -> assertTrue(validOut.startsWith("https://<redacted>@host/<path:"))
                LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(validOut))
            }
            assertEquals(validOut, redactUrl(validOut, level))
        }
        // Host/port authority with a query `@` is not mistaken for malformed userinfo.
        assertEquals(
            "https://host:8080?x=a@b/c",
            redactUrl("https://host:8080?x=a@b/c", LogRedactionLevel.NONE),
        )
    }

    @Test
    fun malformedUserinfoDigitPasswordsAndInvalidPortHeuristic() {
        val malformedUserinfo = listOf(
            "https://user:p?ss@host/path",
            "https://user:p#ss@host/path",
            "https://user:12345?ss@host/path",
            "https://user:12345#ss@host/path",
        )
        for (url in malformedUserinfo) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked user for $url: $out", out.contains("user"))
                assertFalse("$level leaked malformed password for $url: $out", out.contains("?ss"))
                assertFalse("$level leaked malformed password for $url: $out", out.contains("#ss"))
                when (level) {
                    LogRedactionLevel.NONE ->
                        assertTrue("$level unexpected: $out", out.startsWith("https://<redacted>@host/path"))
                    LogRedactionLevel.PATHS ->
                        assertTrue("$level unexpected: $out", out.startsWith("https://<redacted>@host/<path:"))
                    LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked user: $embedded", embedded.contains("user"))
                assertFalse("$level embedded leaked password: $embedded", embedded.contains("ss@"))
                assertTrue(embedded.contains("end"))
                assertEquals(embedded, redactText(embedded, level))
            }
            val none = redactUrl(url, LogRedactionLevel.NONE)
            assertEquals("https://<redacted>@host/path", none)
            assertEquals("GET https://<redacted>@host/path end", redactText("GET $url end", LogRedactionLevel.NONE))
        }

        val invalidPort = "https://host:abc?token=abc@def/ghi"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(invalidPort, level)
            assertFalse("$level leaked secret suffix: $out", out.contains("abc@def"))
            assertFalse("$level leaked secret suffix: $out", out.contains("def/ghi"))
            when (level) {
                LogRedactionLevel.NONE ->
                    assertEquals("https://host:abc?token=<redacted>", out)
                LogRedactionLevel.PATHS ->
                    assertEquals("https://host:abc?<redacted>", out)
                LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
            }
            assertEquals("not idempotent at $level for $invalidPort", out, redactUrl(out, level))

            val embedded = redactText("GET $invalidPort end", level)
            assertFalse("$level embedded leaked secret suffix: $embedded", embedded.contains("abc@def"))
            assertFalse("$level embedded leaked secret suffix: $embedded", embedded.contains("def/ghi"))
            assertTrue(embedded.contains("end"))
            if (level == LogRedactionLevel.NONE) {
                assertEquals("GET https://host:abc?token=<redacted> end", embedded)
            }
            assertEquals(embedded, redactText(embedded, level))
        }
    }

    @Test
    fun xmlScannerIsLinearOnNonSensitiveTagsAndStillFindsSensitiveTags() {
        val payload = "<a ".repeat(50_000) + ">"
        val startNs = System.nanoTime()
        val out = redactText(payload, LogRedactionLevel.NONE)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertTrue("XML scan took ${elapsedMs}ms", elapsedMs < 2000)
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertNoUnmatchedSurrogates(out)

        // Repeated `<` inside a sensitive element must not trigger repeated
        // forward scans for a closing `>` (placeholderLengthAt is O(1)).
        val nestedMalformed = "<password>" + "<a ".repeat(30_000)
        val nestedStartNs = System.nanoTime()
        val nestedOut = redactText(nestedMalformed, LogRedactionLevel.NONE)
        val nestedElapsedMs = (System.nanoTime() - nestedStartNs) / 1_000_000
        assertTrue("nested XML scan took ${nestedElapsedMs}ms", nestedElapsedMs < 2000)
        assertTrue(nestedOut.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertTrue(nestedOut.contains("<redacted>"))
        assertFalse(nestedOut.contains("secret"))
        assertNoUnmatchedSurrogates(nestedOut)

        val cases = listOf(
            "<a ><password>hunter2</password>",
            "<a <password>hunter2</password>",
            "<div attr=\"v\">x</div><token>tailSecret</token>",
            "<a x='1'><password>afterTag</password>",
            "<a <a <a <token>deepTail</token>",
            "<div title=\"<password>secret1</password>\">x</div>",
            "<div title=\"a><password>secret1</password>\">x</div>",
            "<div title=\"unterminated <password>secret1</password>",
            "<div title=\"<span data='<token>secret1</token>'>\">x</div>",
            "<div title=\"<password value='v'>secret1</password>\">x</div>",
        )
        for (text in cases) {
            for (level in LogRedactionLevel.values()) {
                val redacted = redactText(text, level)
                for (forbidden in listOf(
                    "hunter2", "tailSecret", "afterTag", "deepTail", "secret1",
                )) {
                    assertFalse("$level leaked $forbidden for $text: $redacted", redacted.contains(forbidden))
                }
                assertTrue("$level did not redact $text: $redacted", redacted.contains("<redacted>"))
                assertEquals(redacted, redactText(redacted, level))
            }
        }
        val quotedAttr = "<div title=\"<password>secret1</password>\">x</div>"
        assertTrue(
            redactText(quotedAttr, LogRedactionLevel.NONE).contains("x</div>"),
        )
    }

    @Test
    fun xmlCdataNestedSameNameAndAttributesAreRedacted() {
        val cases = listOf(
            "<password><![CDATA[sec</password>ret]]></password>" to listOf("sec", "ret"),
            "<password>outer<password>inner</password>tail</password>" to listOf("outer", "inner", "tail"),
            "<password value=\"hunter2\">content</password>" to listOf("hunter2", "content"),
            "<token value=\"hunter2\"/>after" to listOf("hunter2"),
            "<password value=\"a>b hunter3\">body</password>" to listOf("hunter3", "body"),
            "<PASSWORD   value = 'hunter4' >Body</PASSWORD >" to listOf("hunter4", "Body"),
            "<ns:password value=\"hunter5\">nsBody</ns:password>" to listOf("hunter5", "nsBody"),
            "<password/><password value=\"hunter6\">x</password>" to listOf("hunter6"),
            "<token value=\"hunter7\" />after2" to listOf("hunter7"),
            "<token/><token value=\"hunter8\">tokenBody</token>" to listOf("hunter8", "tokenBody"),
        )
        for ((text, forbiddenValues) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                for (forbidden in forbiddenValues) {
                    assertFalse("$level leaked $forbidden for $text: $out", out.contains(forbidden))
                }
                assertTrue("$level did not redact $text: $out", out.contains("<redacted>"))
                assertEquals("not idempotent at $level for $text", out, redactText(out, level))
                if (text.endsWith("after")) assertTrue(out.endsWith("after"))
                if (text.endsWith("after2")) assertTrue(out.endsWith("after2"))
            }
        }
        val repeated = "<token>first</token>body<token>second</token>"
        val repeatedOut = redactText(repeated, LogRedactionLevel.NONE)
        for (value in listOf("first", "second")) assertFalse(repeatedOut.contains(value))
        assertTrue(repeatedOut.contains("body"))
        assertEquals(repeatedOut, redactText(repeatedOut, LogRedactionLevel.NONE))
    }

    @Test
    fun jsonSensitiveCompositeValuesAreFullyRedacted() {
        val cases = listOf(
            """{"password":{"nested":"secret1"}}""" to listOf("nested", "secret1"),
            """{"token":["alphaVal", {"inner":"secret2"}, "omegaVal"]}""" to listOf("alphaVal", "secret2", "omegaVal"),
            """{"secret":{"nested":"se\"cret3"}}""" to listOf("cret3"),
            """{"password":{"nested":"secret4 } ]"}}""" to listOf("secret4"),
            "{\"password\":{\"nested\":\"secret5\"\nnextLine" to listOf("secret5"),
            "{\"token\":{\"nested\":\"secret6\nnextLine" to listOf("secret6"),
            """{"password":{"nested":"secret7"]}""" to listOf("secret7"),
        )
        for ((text, forbiddenValues) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactText(text, level)
                for (forbidden in forbiddenValues) {
                    assertFalse("$level leaked $forbidden for $text: $out", out.contains(forbidden))
                }
                assertTrue("$level did not redact $text: $out", out.contains("<redacted>"))
                assertEquals("not idempotent at $level for $text", out, redactText(out, level))
                if (text.contains("nextLine")) assertTrue(out.contains("nextLine"))
            }
        }
        val keep = redactText(
            """{"password":{"nested":"gone"},"x":"keep"}""",
            LogRedactionLevel.NONE,
        )
        assertFalse(keep.contains("nested"))
        assertFalse(keep.contains("gone"))
        assertTrue(keep.contains("\"x\":\"keep\""))

        val longComposite = "{\"password\":{\"nested\":\"" + "z".repeat(100_000) + "\"}}"
        val longOut = redactText(longComposite, LogRedactionLevel.NONE)
        assertTrue(longOut.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(longOut.contains("zzzzzzzz"))
        assertTrue(longOut.contains("<redacted>"))
        assertNoUnmatchedSurrogates(longOut)
    }

    @Test
    fun malformedSchemeUrlsStillStripUserinfoAtNone() {
        val malformed = "1http://user:pass@host/x"
        val none = redactUrl(malformed, LogRedactionLevel.NONE)
        assertFalse(none.contains("user"))
        assertFalse(none.contains("pass"))
        assertEquals("1http://<redacted>@host/x", none)
        assertEquals(none, redactUrl(none, LogRedactionLevel.NONE))
        assertEquals("://<redacted>@host/path", redactUrl("://user:pass@host/path", LogRedactionLevel.NONE))
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(malformed, level)
            assertFalse("$level leaked user: $out", out.contains("user"))
            assertFalse("$level leaked pass: $out", out.contains("pass"))
            assertEquals(out, redactUrl(out, level))
            val embedded = redactText("GET $malformed end", level)
            assertFalse("$level embedded leaked user: $embedded", embedded.contains("user"))
            assertFalse("$level embedded leaked pass: $embedded", embedded.contains("pass"))
            assertTrue(embedded.contains("end"))
            assertEquals(embedded, redactText(embedded, level))
            if (level == LogRedactionLevel.PATHS || level == LogRedactionLevel.STRICT) {
                assertTrue(urlPlaceholder.matches(out))
            }
        }
    }

    @Test
    fun deepNestedFallbackRedactsTrailingFragmentAtAllLevels() {
        val deep = "https://host?x=".repeat(4) + "https://user:12345#ss@evil/x#TopSecretFragment"
        val expectedNone = "https://host?x=".repeat(4) + "https://<redacted>@evil/x#<redacted>"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(deep, level)
            assertFalse("$level leaked fragment: $out", out.contains("TopSecretFragment"))
            assertFalse("$level leaked userinfo: $out", out.contains("ss@"))
            assertFalse("$level leaked username: $out", out.contains("user"))
            when (level) {
                LogRedactionLevel.NONE -> assertEquals(expectedNone, out)
                LogRedactionLevel.PATHS ->
                    assertTrue("$level unexpected: $out", out.startsWith("https://host?<redacted>"))
                LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
            }
            assertEquals("not idempotent at $level for deep fragment", out, redactUrl(out, level))

            val embedded = redactText("GET $deep end", level)
            assertFalse("$level embedded leaked fragment: $embedded", embedded.contains("TopSecretFragment"))
            assertFalse("$level embedded leaked userinfo: $embedded", embedded.contains("ss@"))
            assertFalse("$level embedded leaked username: $embedded", embedded.contains("user"))
            assertTrue(embedded.contains("end"))
            assertTrue(embedded.startsWith("GET "))
            assertEquals(embedded, redactText(embedded, level))
        }
        val deeper = "https://host?x=".repeat(10) +
            "https://user:12345#ss@evil/x#TopSecretFragment2"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(deeper, level)
            assertFalse(out.contains("TopSecretFragment2"))
            assertFalse(out.contains("ss@"))
            assertFalse(out.contains("user"))
            assertEquals(out, redactUrl(out, level))
            val embedded = redactText("GET $deeper end", level)
            assertFalse(embedded.contains("TopSecretFragment2"))
            assertFalse(embedded.contains("ss@"))
            assertFalse(embedded.contains("user"))
            assertTrue(embedded.contains("end"))
            assertEquals(embedded, redactText(embedded, level))
        }
    }

    @Test
    fun validHostPortAndIpv6QueryOrFragmentAtSignsPreserveHost() {
        val fragmentCases = listOf(
            "https://host:8080#foo@bar" to "https://host:8080#<redacted>",
            "https://[::1]:8080#foo@bar" to "https://[::1]:8080#<redacted>",
            "https://[::1]#foo@bar" to "https://[::1]#<redacted>",
            "https://host#foo@bar" to "https://host#<redacted>",
            "https://127.0.0.1:8080#foo@bar" to "https://127.0.0.1:8080#<redacted>",
        )
        val queryCases = listOf(
            "https://host:8080?foo@bar" to "https://host:8080?foo@bar",
            "https://host?foo@bar" to "https://host?foo@bar",
            "https://[::1]:8080?foo@bar" to "https://[::1]:8080?foo@bar",
            "https://127.0.0.1:8080?foo@bar" to "https://127.0.0.1:8080?foo@bar",
        )
        for (level in LogRedactionLevel.values()) {
            for ((url, expectedNone) in fragmentCases) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked fragment for $url: $out", out.contains("foo"))
                if (level == LogRedactionLevel.NONE) {
                    assertEquals(expectedNone, out)
                }
                if (level != LogRedactionLevel.STRICT) {
                    val hostPart = expectedNone.substringBefore('#')
                    assertTrue("$level lost host for $url: $out", out.startsWith(hostPart + "#<redacted>"))
                }
                if (level == LogRedactionLevel.STRICT) assertTrue(urlPlaceholder.matches(out))
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked fragment: $embedded", embedded.contains("foo"))
                assertTrue(embedded.contains("end"))
                if (level != LogRedactionLevel.STRICT) {
                    assertTrue("$level embedded lost host: $embedded", embedded.contains(expectedNone.substringBefore('#')))
                }
                assertEquals(embedded, redactText(embedded, level))
            }
            for ((url, expectedNone) in queryCases) {
                val out = redactUrl(url, level)
                when (level) {
                    LogRedactionLevel.NONE -> assertEquals(expectedNone, out)
                    LogRedactionLevel.PATHS -> {
                        val hostPart = expectedNone.substringBefore('?')
                        assertEquals("$hostPart?<redacted>", out)
                    }
                    LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertTrue(embedded.contains("end"))
                if (level == LogRedactionLevel.NONE) {
                    assertEquals("GET $expectedNone end", embedded)
                } else {
                    assertFalse("$level embedded leaked query: $embedded", embedded.contains("foo"))
                }
                assertEquals(embedded, redactText(embedded, level))
            }
        }
    }

    @Test
    fun malformedUserinfoWithLaterQueryAssignmentsIsStripped() {
        val cases = listOf(
            "https://user:12345?ss@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:12345#ss@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:p?ss@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:p#ss@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:12345?ss@host/path?x=a@b/c" to "https://<redacted>@host/path?x=a@b/c",
        )
        for ((url, expectedNone) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked user for $url: $out", out.contains("user"))
                assertFalse("$level leaked password for $url: $out", out.contains("ss@"))
                when (level) {
                    LogRedactionLevel.NONE -> assertEquals(expectedNone, out)
                    LogRedactionLevel.PATHS ->
                        assertTrue("$level unexpected: $out", out.startsWith("https://<redacted>@host"))
                    LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked user: $embedded", embedded.contains("user"))
                assertFalse("$level embedded leaked password: $embedded", embedded.contains("ss@"))
                assertTrue(embedded.contains("end"))
                if (level == LogRedactionLevel.NONE) {
                    assertEquals("GET $expectedNone end", embedded)
                }
                assertEquals(embedded, redactText(embedded, level))
            }
        }
        // Existing query/fragment cases stay safe while preserving the host.
        assertEquals(
            "https://host?x=a@b/c",
            redactUrl("https://host?x=a@b/c", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host:8080?x=a@b/c",
            redactUrl("https://host:8080?x=a@b/c", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host:abc?token=<redacted>",
            redactUrl("https://host:abc?token=abc@def/ghi", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://<redacted>@host/path",
            redactUrl("https://user:12345?ss@host/path", LogRedactionLevel.NONE),
        )
    }

    @Test
    fun malformedUserinfoChainsNoSlashEqualsAndFragmentPunctuationAreRedacted() {
        val chainCases = listOf(
            "https://user:p?secret@part@host/path" to "https://<redacted>@host/path",
            "https://user:p#secret@part@host/path" to "https://<redacted>@host/path",
            "https://user:12345?secret@part@host/path" to "https://<redacted>@host/path",
            "https://user:12345#secret@part@host/path" to "https://<redacted>@host/path",
            "https://user:p?secret@part@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:12345?secret@part@host?x=a@b/c" to "https://<redacted>@host?x=a@b/c",
            "https://user:p?secret@part@host" to "https://<redacted>@host",
            "https://user:12345#ss@host?x=a@b" to "https://<redacted>@host?x=a@b",
            "https://user:12345?ss@host?x=a@b" to "https://<redacted>@host?x=a@b",
            "https://user:pass?x=1@host/path" to "https://<redacted>@host/path",
            "https://user:pass#x=1@host/path" to "https://<redacted>@host/path",
            "https://user:pass?x=1@part@host/path" to "https://<redacted>@host/path",
        )
        for ((url, expectedNone) in chainCases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                for (forbidden in listOf("part", "secret@", "ss@", "user:", "pass", "x=1")) {
                    assertFalse("$level leaked $forbidden for $url: $out", out.contains(forbidden))
                }
                when (level) {
                    LogRedactionLevel.NONE -> assertEquals(expectedNone, out)
                    LogRedactionLevel.PATHS ->
                        assertTrue("$level unexpected: $out", out.startsWith("https://<redacted>@host"))
                    LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                for (forbidden in listOf("part", "secret@", "ss@", "user:", "pass", "x=1")) {
                    assertFalse("$level embedded leaked $forbidden: $embedded", embedded.contains(forbidden))
                }
                assertTrue(embedded.contains("end"))
                if (level == LogRedactionLevel.NONE) {
                    assertEquals("GET $expectedNone end", embedded)
                }
                assertEquals(embedded, redactText(embedded, level))
            }
        }
        // Declared host-ish query/fragment cases keep the host while redacting secrets.
        assertEquals(
            "https://host:abc?token=<redacted>",
            redactUrl("https://host:abc?token=abc@def/ghi", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host:8080?x=a@b/c",
            redactUrl("https://host:8080?x=a@b/c", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host?x=a@b/c",
            redactUrl("https://host?x=a@b/c", LogRedactionLevel.NONE),
        )
        assertEquals(
            "https://host?token=<redacted>",
            redactUrl("https://host?token=abc@def/ghi", LogRedactionLevel.NONE),
        )

        val fragmentCases = listOf(
            "https://host/path#TopSecretFragment)" to "https://host/path#<redacted>)",
            "https://host/path#TopSecretFragment]" to "https://host/path#<redacted>]",
            "https://host/path#TopSecretFragment\"" to "https://host/path#<redacted>\"",
            "https://host/path#TopSecretFragment'" to "https://host/path#<redacted>'",
            "https://host/path#TopSecretFragment!" to "https://host/path#<redacted>!",
        )
        for ((url, expectedNone) in fragmentCases) {
            val suffix = expectedNone.substringAfter("#<redacted>")
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked fragment for $url: $out", out.contains("TopSecretFragment"))
                when (level) {
                    LogRedactionLevel.NONE -> assertEquals(expectedNone, out)
                    LogRedactionLevel.PATHS -> {
                        assertTrue("$level unexpected: $out", out.startsWith("https://host/<path:"))
                        assertTrue("$level lost trailing suffix: $out", out.endsWith("#<redacted>$suffix"))
                    }
                    LogRedactionLevel.STRICT -> assertTrue(urlPlaceholder.matches(out))
                }
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))

                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked fragment: $embedded", embedded.contains("TopSecretFragment"))
                assertTrue(embedded.contains("end"))
                if (level == LogRedactionLevel.NONE) {
                    assertEquals("GET $expectedNone end", embedded)
                }
                assertEquals(embedded, redactText(embedded, level))
            }
        }
        assertEquals(
            "https://host/path#<redacted>)",
            redactUrl("https://host/path#<redacted>)", LogRedactionLevel.NONE),
        )
        val deepPunct = "https://host?x=".repeat(4) +
            "https://user:12345#ss@evil/x#TopSecretFragment)"
        val expectedDeepPunct = "https://host?x=".repeat(4) +
            "https://<redacted>@evil/x#<redacted>)"
        for (level in LogRedactionLevel.values()) {
            val out = redactUrl(deepPunct, level)
            assertFalse(out.contains("TopSecretFragment"))
            assertFalse(out.contains("ss@"))
            assertFalse(out.contains("user"))
            if (level == LogRedactionLevel.NONE) assertEquals(expectedDeepPunct, out)
            assertEquals(out, redactUrl(out, level))
            val embedded = redactText("GET $deepPunct end", level)
            assertFalse(embedded.contains("TopSecretFragment"))
            assertTrue(embedded.contains("end"))
            assertEquals(embedded, redactText(embedded, level))
        }
    }

    @Test
    fun nestedUrlUserinfoInsideQueryValuesIsRedacted() {
        val urls = listOf(
            "https://host?redirect=https://user:pass@evil/x",
            "https://host?redirect=//user:pass@evil/x",
            "https://host/p?next=https://user:pass@evil/x&x=1",
        )
        for (url in urls) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked user for $url: $out", out.contains("user"))
                assertFalse("$level leaked pass for $url: $out", out.contains("pass"))
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))
                if (level == LogRedactionLevel.NONE) {
                    assertTrue("nested value should stay visible redacted: $out", out.contains("<redacted>"))
                }
                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked user: $embedded", embedded.contains("user"))
                assertFalse("$level embedded leaked pass: $embedded", embedded.contains("pass"))
                assertTrue(embedded.contains("end"))
                assertEquals(embedded, redactText(embedded, level))
            }
        }
        val deep = "https://host?x=" +
            "https://host?x=".repeat(10) +
            "https://user:pass@evil/x"
        val deepOut = redactUrl(deep, LogRedactionLevel.NONE)
        assertFalse(deepOut.contains("user"))
        assertFalse(deepOut.contains("pass"))
        assertTrue(deepOut.contains("end") || deepOut.contains("evil"))
        assertEquals(deepOut, redactUrl(deepOut, LogRedactionLevel.NONE))

        val deepBase = "https://host?x=" + "https://host?x=".repeat(10)
        for (tail in listOf(
            "https://user:p?ss@evil/x",
            "https://user:p#ss@evil/x",
            "https://user:12345?ss@evil/x",
            "https://user:12345#ss@evil/x",
        )) {
            val url = deepBase + tail
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level deep leaked user for $tail: $out", out.contains("user"))
                assertFalse("$level deep leaked password for $tail: $out", out.contains("?ss"))
                assertFalse("$level deep leaked password for $tail: $out", out.contains("#ss"))
                assertEquals("not idempotent deep at $level for $tail", out, redactUrl(out, level))
                if (level == LogRedactionLevel.NONE) {
                    assertTrue("deep fallback should retain host/path: $out", out.contains("evil"))
                    assertTrue("deep fallback should redact userinfo: $out", out.contains("<redacted>"))
                }
                val embedded = redactText("GET $url end", level)
                assertFalse("$level deep embedded leaked user: $embedded", embedded.contains("user"))
                assertFalse("$level deep embedded leaked password: $embedded", embedded.contains("ss@"))
                assertTrue(embedded.contains("end"))
                assertEquals(embedded, redactText(embedded, level))
            }
        }
    }

    @Test
    fun doubleEncodedQueryKeysAreDetectedWithoutOverRedacting() {
        val cases = listOf(
            "https://host/p?x=%2574oken=secret1" to "secret1",
            "https://host/p?%2574oken=secret2" to "secret2",
            "https://host/p?user%255Bpassword%255D=secret3&x=1" to "secret3",
            "https://host/p?%25ZZtoken=secret4" to "secret4",
            "https://host/p?%252574oken=secret5" to "secret5",
        )
        for ((url, secret) in cases) {
            for (level in LogRedactionLevel.values()) {
                val out = redactUrl(url, level)
                assertFalse("$level leaked $secret for $url: $out", out.contains(secret))
                assertEquals("not idempotent at $level for $url", out, redactUrl(out, level))
                val embedded = redactText("GET $url end", level)
                assertFalse("$level embedded leaked $secret: $embedded", embedded.contains(secret))
                assertTrue(embedded.contains("end"))
                assertEquals(embedded, redactText(embedded, level))
            }
            val none = redactUrl(url, LogRedactionLevel.NONE)
            assertTrue(none.contains("<redacted>"))
        }
        assertEquals(
            "https://host/p?x=%2574oken=<redacted>",
            redactUrl("https://host/p?x=%2574oken=secret1", LogRedactionLevel.NONE),
        )
        assertTrue(
            redactUrl("https://host/p?user%255Bpassword%255D=secret3&x=1", LogRedactionLevel.NONE)
                .endsWith("&x=1"),
        )
    }


    @Test
    fun genericPathHeuristicRedactsUnsyncedPathsFilenamesUrisWindowsAndUnicode() {
        val text = """
            Failed upload photos/2026/new.jpg and nested a/b/c
            Absolute /sdcard/Download/private/notes.txt and key path=/sdcard/key/secret.bin
            Folder link content://com.android.externalstorage.documents/tree/primary%3ADCIM and file:///storage/emulated/0/Documents/Report.pdf
            Windows C:\Users\Alice\Documents\secret.txt and UNC \\server\share\private.txt
            Standalone report.pdf IMG_1234.JPG archive.tar.gz
            Unicode 📁/фото/кот.jpg and spaced docs/My Report.pdf
        """.trimIndent()
        val out = redactText(text, LogRedactionLevel.PATHS)
        for (hidden in listOf(
            "photos/2026/new.jpg",
            "new.jpg",
            "a/b/c",
            "/sdcard/Download/private/notes.txt",
            "notes.txt",
            "/sdcard/key/secret.bin",
            "secret.bin",
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            "primary%3ADCIM",
            "DCIM",
            "file:///storage/emulated/0/Documents/Report.pdf",
            "/storage/emulated/0/Documents/Report.pdf",
            "Report.pdf",
            "C:\\Users\\Alice\\Documents\\secret.txt",
            "secret.txt",
            "\\\\server\\share\\private.txt",
            "private.txt",
            "report.pdf",
            "IMG_1234.JPG",
            "archive.tar.gz",
            "📁/фото/кот.jpg",
            "кот.jpg",
            "docs/My Report.pdf",
            "My Report.pdf",
        )) {
            assertFalse("leaked $hidden: $out", out.contains(hidden, ignoreCase = true))
        }
        assertTrue(pathPlaceholder.containsMatchIn(out))
        assertTrue(out.contains("path=<path:"))
        assertTrue(out.contains("Failed upload"))
        assertTrue(out.contains("Standalone"))
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS))

        // Local content/file URIs are whole-path placeholders at PATHS and
        // redactUrl is idempotent on the resulting placeholder.
        val contentOut = redactUrl(
            "content://tree/primary%3ADCIM",
            LogRedactionLevel.PATHS,
        )
        assertTrue(pathPlaceholder.matches(contentOut))
        assertFalse(contentOut.contains("DCIM"))
        assertEquals(contentOut, redactUrl(contentOut, LogRedactionLevel.PATHS))
        val fileOut = redactUrl(
            "file:///storage/emulated/0/Documents/Report.pdf",
            LogRedactionLevel.PATHS,
        )
        assertTrue(pathPlaceholder.matches(fileOut))
        assertFalse(fileOut.contains("Report.pdf"))
        assertEquals(fileOut, redactUrl(fileOut, LogRedactionLevel.PATHS))

        // Same value hashes stably; distinct values differ.
        val repeated = redactText("report.pdf vs report.pdf vs other.txt", LogRedactionLevel.PATHS)
        val found = pathPlaceholder.findAll(repeated).map { it.value }.toList()
        assertEquals(3, found.size)
        assertEquals(found[0], found[1])
        assertNotEquals(found[0], found[2])

        // NONE never applies the generic path heuristic (only secret redaction).
        val normal = "Uploaded photos/2026/new.jpg and report.pdf from dav.example.com or and/or" +
            " password=hunter2"
        val none = redactText(normal, LogRedactionLevel.NONE)
        assertTrue(none.contains("photos/2026/new.jpg"))
        assertTrue(none.contains("report.pdf"))
        assertTrue(none.contains("dav.example.com"))
        assertTrue(none.contains("and/or"))
        assertFalse(none.contains("hunter2"))

        // PATHS preserves prose and bare hosts/domains that only look like names.
        val prose = "Host dav.example.com and/or ordinary words, e.g. U.S.A. today."
        assertEquals(prose, redactText(prose, LogRedactionLevel.PATHS))
    }

    @Test
    fun preparedRedactorMatchesBatchHelpersAndGenericHeuristicIsLinear() {
        val secrets = listOf("hunter2")
        val paths = listOf("/storage/emulated/0/Documents/Report.pdf", "SecretDir/unique-conflict.txt")
        val ruleNames = listOf("Photos")
        val profileNames = listOf("Home NAS")
        val sensitive = listOf("HomeWiFi")
        val text = "Failed photos/2026/new.jpg and report.pdf password=hunter2 " +
            "Authorization: Bearer abcdefghijklmnop1234567890"
        val prepared = LogRedaction.prepare(
            LogRedactionLevel.PATHS,
            knownSecrets = secrets,
            ruleNames = ruleNames,
            profileNames = profileNames,
            filePaths = paths,
            sensitiveValues = sensitive,
        )
        val expectedText = redactText(
            text,
            LogRedactionLevel.PATHS,
            knownSecrets = secrets,
            ruleNames = ruleNames,
            profileNames = profileNames,
            filePaths = paths,
            sensitiveValues = sensitive,
        )
        val actualText = prepared.redactText(text)
        assertEquals(expectedText, actualText)
        assertFalse(actualText.contains("hunter2"))
        assertFalse(actualText.contains("new.jpg"))
        assertFalse(actualText.contains("report.pdf"))
        assertTrue(actualText.contains("<path:"))
        assertEquals(actualText, prepared.redactText(actualText))

        val entries = listOf(
            SyncLogEntry(
                id = "l1",
                timestampEpochMs = 1L,
                title = "Sync: Photos",
                message = "Conflict SecretDir/unique-conflict.txt and unsynced/run/failed.jpg",
                success = false,
                outcome = "CONFLICTS",
                ruleId = "r1",
                conflicts = listOf(ConflictInfo("SecretDir/unique-conflict.txt", 1L, 2L)),
            ),
        )
        val expectedEntries = redactEntries(
            entries,
            LogRedactionLevel.PATHS,
            knownSecrets = secrets,
            ruleNames = ruleNames,
            profileNames = profileNames,
            filePaths = paths,
            sensitiveValues = sensitive,
        )
        assertEquals(expectedEntries, prepared.redactEntries(entries))
        assertTrue(prepared.redactEntries(emptyList()).isEmpty())

        // Large path-like input is handled linearly/bounded with no leaks.
        val payload = "a/b/c ".repeat(40_000)
        val startNs = System.nanoTime()
        val out = redactText(payload, LogRedactionLevel.PATHS)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertTrue("generic path scan took ${elapsedMs}ms", elapsedMs < 3000)
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(out.contains("a/b/c"))
        assertNoUnmatchedSurrogates(out)
    }

    @Test
    fun spacedPathsAndFilenamesAreFullyRedactedWithoutOverRedactingProse() {
        val cases = listOf(
            "report (1).pdf" to listOf("report (1).pdf", "report", "(1).pdf", ".pdf"),
            "docs/report (1).pdf" to listOf("docs/report (1).pdf", "docs/report", "(1).pdf", "docs/"),
            "docs/My Report final.pdf" to listOf(
                "docs/My Report final.pdf",
                "docs/My Report ",
                "My Report",
                "final.pdf",
                "docs/My",
            ),
            "docs/My Report (1).pdf" to listOf("docs/My Report", "(1).pdf", "My Report"),
            "My Report final.pdf" to listOf("My Report final.pdf", "My Report", "final.pdf"),
            "my report final.pdf" to listOf("my report final.pdf", "my report", "final.pdf"),
            "Family Photo.jpg" to listOf("Family Photo.jpg", "Family Photo", "Photo.jpg"),
            "docs/фото кот (1).jpg" to listOf("docs/фото кот", "фото кот", "(1).jpg"),
        )
        for ((path, hiddenFragments) in cases) {
            val text = "before $path after"
            assertEquals(text, redactText(text, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(text, level)
                for (fragment in hiddenFragments) {
                    assertFalse("$level leaked [$fragment] for $path: $out", out.contains(fragment))
                }
                assertEquals("$level changed surrounding prose for $path: $out", 1, pathPlaceholder.findAll(out).count())
                assertTrue("$level lost prefix/suffix for $path: $out", out.startsWith("before ") && out.endsWith(" after"))
                assertEquals("$level not idempotent for $path", out, redactText(out, level))
            }
            val first = redactText(path, LogRedactionLevel.PATHS)
            val second = redactText(path, LogRedactionLevel.PATHS)
            assertEquals("unstable hash for $path", first, second)
            assertTrue("expected one placeholder for $path: $first", pathPlaceholder.matches(first))
        }
        // Same token hash is stable; distinct spaced names differ.
        val repeated = redactText(
            "report (1).pdf vs report (1).pdf vs docs/My Report final.pdf",
            LogRedactionLevel.PATHS,
        )
        val found = pathPlaceholder.findAll(repeated).map { it.value }.toList()
        assertEquals(3, found.size)
        assertEquals(found[0], found[1])
        assertNotEquals(found[0], found[2])
        assertEquals(repeated, redactText(repeated, LogRedactionLevel.PATHS))

        // Ordinary prose around a bare filename is not pulled into the path.
        val prose = "Standalone report.pdf IMG_1234.JPG archive.tar.gz"
        val proseOut = redactText(prose, LogRedactionLevel.PATHS)
        assertTrue(proseOut.contains("Standalone"))
        assertFalse(proseOut.contains("report.pdf"))
        assertFalse(proseOut.contains("IMG_1234.JPG"))
        assertFalse(proseOut.contains("archive.tar.gz"))
        assertEquals(proseOut, redactText(proseOut, LogRedactionLevel.PATHS))

        // Parenthesized/wrapped filenames preserve outer punctuation.
        val wrapped = redactText("(report (1).pdf)", LogRedactionLevel.PATHS)
        assertTrue("wrapped output: $wrapped", Regex("""^\(<path:[0-9a-f]{12}>\)$""").matches(wrapped))
        assertFalse(wrapped.contains("report"))
    }

    @Test
    fun atAndEqualsInsidePathsAndFilenamesAreRedactedWhileProsePreserved() {
        val cases = listOf(
            "/sdcard/Download/photo@2x.png" to listOf(
                "/sdcard/Download/photo@2x.png",
                "photo@2x.png",
                "Download",
            ),
            "C:\\Users\\A\\report=final.txt" to listOf(
                "C:\\Users\\A\\report=final.txt",
                "report=final.txt",
                "final.txt",
                "Users",
            ),
            "photos/icon@2x.png" to listOf("photos/icon@2x.png", "icon@2x.png", "photos/"),
            "backup=2026.zip" to listOf("backup=2026.zip", "2026.zip"),
            "photo@2x.png" to listOf("photo@2x.png"),
            "report=final.txt" to listOf("report=final.txt", "final.txt"),
        )
        for ((token, hiddenFragments) in cases) {
            val text = "before $token after"
            assertEquals(text, redactText(text, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(text, level)
                for (fragment in hiddenFragments) {
                    assertFalse("$level leaked [$fragment] for $token: $out", out.contains(fragment))
                }
                assertEquals("$level placeholder count for $token: $out", 1, pathPlaceholder.findAll(out).count())
                assertTrue("$level lost prose for $token: $out", out.startsWith("before ") && out.endsWith(" after"))
                assertEquals("$level not idempotent for $token", out, redactText(out, level))
            }
        }

        // Standalone user@host without extension/separator and ordinary
        // non-path key=value text are preserved as non-path prose.
        for (level in LogRedactionLevel.values()) {
            assertEquals("user@host", redactText("user@host", level))
            assertEquals("sync mode=fast", redactText("sync mode=fast", level))
        }
        // Non-sensitive path-shaped key=value keeps the key and hides path.
        val keyed = redactText(
            "path=/sdcard/Download/photo@2x.png",
            LogRedactionLevel.PATHS,
        )
        assertTrue(keyed.startsWith("path=<path:"))
        assertFalse(keyed.contains("photo@2x.png"))
        assertEquals(keyed, redactText(keyed, LogRedactionLevel.PATHS))
        // Sensitive key=value assignment behavior (including =/@ in value)
        // still redacts the secret value at every level.
        for (level in LogRedactionLevel.values()) {
            val secretAssignment = redactText(
                "password=backup=2026.zip api_key=photo@2x.png",
                level,
            )
            assertFalse("$level leaked assignment zip: $secretAssignment", secretAssignment.contains("2026.zip"))
            assertFalse("$level leaked assignment photo: $secretAssignment", secretAssignment.contains("photo@2x.png"))
            assertTrue(secretAssignment.contains("<redacted>"))
        }

        // URL host/query behavior is preserved even with @/= in path/query.
        val url = "https://user:pass@dav.example.com/files/photo@2x.png?email=a@b.com&token=tok123&x=1"
        val none = redactUrl(url, LogRedactionLevel.NONE)
        assertTrue(none.contains("https://<redacted>@dav.example.com/files/photo@2x.png"))
        assertTrue(none.contains("email=a@b.com"))
        assertFalse(none.contains("tok123"))
        val paths = redactUrl(url, LogRedactionLevel.PATHS)
        assertTrue(paths.startsWith("https://<redacted>@dav.example.com/<path:"))
        assertFalse(paths.contains("photo@2x.png"))
        assertFalse(paths.contains("tok123"))
        assertFalse(paths.contains("email="))
        assertEquals(paths, redactUrl(paths, LogRedactionLevel.PATHS))
        val strict = redactUrl(url, LogRedactionLevel.STRICT)
        assertTrue(urlPlaceholder.matches(strict))
        assertEquals(strict, redactUrl(strict, LogRedactionLevel.STRICT))
    }

    @Test
    fun pathsHeuristicMayHideRuleAndProfileNamesThatOverlapPathsOrDescriptors() {
        val text = "Sync: Photos Backup Family Archive on Home NAS Annual Report (1).pdf"
        val out = redactText(
            text,
            LogRedactionLevel.PATHS,
            ruleNames = listOf("Photos Backup", "Family Archive", "Annual Report (1).pdf"),
            profileNames = listOf("Home NAS"),
            filePaths = listOf("photos/2026"),
        )
        assertFalse("overlapping path segment should hide Photos: $out", out.contains("Photos"))
        assertTrue("non-overlapping rule name may stay at PATHS: $out", out.contains("Family Archive"))
        assertTrue("non-overlapping profile name may stay at PATHS: $out", out.contains("Home NAS"))
        assertFalse("descriptor-like rule name may be hidden at PATHS: $out", out.contains("Annual Report"))
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS))
        val strict = redactText(
            text,
            LogRedactionLevel.STRICT,
            ruleNames = listOf("Photos Backup", "Family Archive", "Annual Report (1).pdf"),
            profileNames = listOf("Home NAS"),
        )
        assertFalse(strict.contains("Photos"))
        assertFalse(strict.contains("Family Archive"))
        assertFalse(strict.contains("Home NAS"))
        assertTrue(namePlaceholder.containsMatchIn(strict))
    }

    @Test
    fun preparedRedactorCollectsPerEntryConflictsWithBoundedFallback() {
        val conflict = "ConflictingFolder"
        val entry = SyncLogEntry(
            id = "c1",
            timestampEpochMs = 1L,
            title = "Sync conflict",
            message = "Conflict in $conflict and docs/My Report final.pdf",
            success = false,
            outcome = "CONFLICTS",
            conflicts = listOf(ConflictInfo(conflict, 1L, 2L)),
        )
        val prepared = LogRedaction.prepare(LogRedactionLevel.PATHS)
        val expectedSingle = LogRedaction.redactEntry(entry, LogRedactionLevel.PATHS)
        val actualSingle = prepared.redactEntry(entry)
        assertEquals(expectedSingle, actualSingle)
        assertFalse(actualSingle.message.contains(conflict))
        assertFalse(actualSingle.conflicts.single().relativePath.contains(conflict))
        assertEquals(actualSingle, prepared.redactEntry(actualSingle))

        val expectedBatch = LogRedaction.redactEntries(listOf(entry), LogRedactionLevel.PATHS)
        val actualBatch = prepared.redactEntries(listOf(entry))
        assertEquals(expectedBatch, actualBatch)
        assertFalse(actualBatch.single().message.contains(conflict))

        // Batch cross-entry conflict path references match the batch helper.
        val second = entry.copy(
            id = "c2",
            message = "Other entry references $conflict",
            conflicts = emptyList(),
        )
        val batchEntries = listOf(entry.copy(message = "First $conflict"), second)
        assertEquals(
            LogRedaction.redactEntries(batchEntries, LogRedactionLevel.PATHS),
            prepared.redactEntries(batchEntries),
        )

        // More conflict paths than one bounded chunk still get all per-entry
        // paths hidden in text/conflicts (chunked fallback) and stays stable.
        val many = (0 until 140).map { "SecretConflict$it" }
        val manyEntry = SyncLogEntry(
            id = "many",
            timestampEpochMs = 2L,
            title = "Many conflicts",
            message = "First ${many.first()} last ${many.last()}",
            success = false,
            outcome = "CONFLICTS",
            conflicts = many.map { ConflictInfo(it, 1L, 2L) },
        )
        val manyOut = prepared.redactEntry(manyEntry)
        assertFalse(manyOut.message.contains(many.first()))
        assertFalse(manyOut.message.contains(many.last()))
        assertTrue(manyOut.conflicts.none { it.relativePath.startsWith("SecretConflict") })
        assertEquals(manyOut, prepared.redactEntry(manyOut))

        // Over-bound batch fallback still covers cross-entry references to a
        // single-token conflict name via bounded chunk passes.
        val crossEntry = SyncLogEntry(
            id = "cross",
            timestampEpochMs = 3L,
            title = "Cross entry",
            message = "References ${many.last()} and ${many.first()}",
            success = false,
            outcome = "CONFLICTS",
            conflicts = emptyList(),
        )
        val batchOut = prepared.redactEntries(listOf(manyEntry, crossEntry))
        assertFalse(batchOut[1].message.contains(many.last()))
        assertFalse(batchOut[1].message.contains(many.first()))
        assertEquals(batchOut, prepared.redactEntries(batchOut))

        // Duplicate base filePaths must not drop the supplemental conflict
        // dictionary during merge-size comparison.
        val duplicatePrepared = LogRedaction.prepare(
            LogRedactionLevel.PATHS,
            filePaths = listOf("dupe/path.txt", "dupe/path.txt"),
        )
        val dupeEntry = SyncLogEntry(
            id = "dupe",
            timestampEpochMs = 4L,
            title = "Dupe base",
            message = "Conflict DuplicateOnlyName and dupe/path.txt",
            success = false,
            outcome = "CONFLICTS",
            conflicts = listOf(ConflictInfo("DuplicateOnlyName", 1L, 2L)),
        )
        val dupeOut = duplicatePrepared.redactEntry(dupeEntry)
        assertFalse(dupeOut.message.contains("DuplicateOnlyName"))
        assertFalse(dupeOut.message.contains("dupe/path.txt"))
        assertFalse(dupeOut.conflicts.single().relativePath.contains("DuplicateOnlyName"))
        assertEquals(dupeOut, duplicatePrepared.redactEntry(dupeOut))
        val dupeBatch = duplicatePrepared.redactEntries(listOf(dupeEntry))
        assertFalse(dupeBatch.single().message.contains("DuplicateOnlyName"))
    }

    @Test
    fun spacedAndAtEqualsGenericPathHeuristicIsBoundedAndLinear() {
        val payload = (
            "docs/My Report final.pdf report (1).pdf " +
                "/sdcard/Download/photo@2x.png backup=2026.zip"
            ).repeat(3000)
        val startNs = System.nanoTime()
        val out = redactText(payload, LogRedactionLevel.PATHS)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertTrue("spaced/@= path scan took ${elapsedMs}ms", elapsedMs < 4000)
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(out.contains("My Report final.pdf"))
        assertFalse(out.contains("report (1).pdf"))
        assertFalse(out.contains("photo@2x.png"))
        assertFalse(out.contains("backup=2026.zip"))
        assertTrue(out.contains("<path:"))
        assertNoUnmatchedSurrogates(out)
    }


    @Test
    fun anchoredMultiSegmentSpacedPathsAndUrlFileUriTailsAreFullyRedacted() {
        val paths = listOf(
            "photos/2026/My Report final.pdf",
            "C:\\Users\\A\\My Report final.pdf",
            "\\\\server\\share\\My Report final.pdf",
            "a/b/My Report final.pdf",
            "photos/2026/My Report (1).pdf",
            "C:\\Users\\A\\My Report (1).pdf",
            "My Folder/report.pdf",
            "My Folder/My Report final.pdf",
        )
        for (path in paths) {
            val text = "before $path after"
            assertEquals(text, redactText(text, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(text, level)
                for (fragment in listOf(
                    path,
                    "My Report",
                    "Report final.pdf",
                    "final.pdf",
                    "report.pdf",
                    "(1).pdf",
                )) {
                    assertFalse("$level leaked [$fragment] for $path: $out", out.contains(fragment))
                }
                assertEquals("$level placeholder count for $path: $out", 1, pathPlaceholder.findAll(out).count())
                assertTrue("$level lost prose for $path: $out", out.startsWith("before ") && out.endsWith(" after"))
                assertEquals("$level not idempotent for $path", out, redactText(out, level))
            }
        }

        val urls = listOf(
            "https://example.com/report (1).pdf",
            "https://example.com/docs/My Report final.pdf",
            "https://example.com/docs/My \"Report final\".pdf",
            "https://example.com/report (1).pdf?token=secret123&x=1",
            "https://example.com/docs/Bob's Report.pdf",
        )
        for (url in urls) {
            val text = "GET $url end"
            val none = redactText(text, LogRedactionLevel.NONE)
            if (url.contains("token=")) {
                assertTrue(
                    "NONE should keep URL path tail and only redact query secret: $none",
                    none.contains("https://example.com/report (1).pdf?token=<redacted>"),
                )
                assertFalse(none.contains("<path:"))
            } else {
                assertEquals(text, none)
            }
            val pathsOut = redactText(text, LogRedactionLevel.PATHS)
            assertTrue("host must stay at PATHS for $url: $pathsOut", pathsOut.contains("https://example.com/"))
            for (fragment in listOf(
                "report",
                "Report",
                "final.pdf",
                "(1).pdf",
                "Bob's",
                "secret123",
                "token=",
            )) {
                assertFalse("PATHS leaked [$fragment] for $url: $pathsOut", pathsOut.contains(fragment))
            }
            assertTrue("PATHS should hash URL path for $url: $pathsOut", pathsOut.contains("<path:"))
            assertTrue(pathsOut.startsWith("GET ") && pathsOut.endsWith(" end"))
            assertEquals("PATHS URL not idempotent for $url", pathsOut, redactText(pathsOut, LogRedactionLevel.PATHS))
            val strictOut = redactText(text, LogRedactionLevel.STRICT)
            for (fragment in listOf("example.com", "report", "Report", "final.pdf", "secret123")) {
                assertFalse("STRICT leaked [$fragment] for $url: $strictOut", strictOut.contains(fragment))
            }
            assertTrue(urlPlaceholder.containsMatchIn(strictOut))
            assertEquals("STRICT URL not idempotent for $url", strictOut, redactText(strictOut, LogRedactionLevel.STRICT))
        }

        val localUris = listOf(
            "file:///storage/emulated/0/My Report final.pdf",
            "file:///storage/emulated/0/report (1).pdf",
            "file:///storage/emulated/0/My Report (1).pdf",
        )
        for (uri in localUris) {
            val text = "GET $uri end"
            assertEquals(text, redactText(text, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(text, level)
                for (fragment in listOf(
                    "file:///",
                    "storage",
                    "My Report",
                    "Report final.pdf",
                    "(1).pdf",
                )) {
                    assertFalse("$level leaked [$fragment] for $uri: $out", out.contains(fragment))
                }
                if (level == LogRedactionLevel.PATHS) {
                    assertEquals("PATHS file URI placeholder count: $out", 1, pathPlaceholder.findAll(out).count())
                } else {
                    assertTrue("STRICT file URI url placeholder: $out", urlPlaceholder.containsMatchIn(out))
                }
                assertTrue(out.startsWith("GET ") && out.endsWith(" end"))
                assertEquals("$level file URI not idempotent", out, redactText(out, level))
            }
        }

        // Backward expansion is conservative: prose before a lowercase path
        // segment stays visible while capitalized leading words join the path.
        val proseGuard = "Failed upload photos/2026/new.jpg and My Folder/report.pdf"
        val guardOut = redactText(proseGuard, LogRedactionLevel.PATHS)
        assertTrue("prose before lowercase path should stay: $guardOut", guardOut.contains("Failed upload"))
        assertFalse(guardOut.contains("My Folder"))
        assertFalse(guardOut.contains("report.pdf"))
        assertEquals(guardOut, redactText(guardOut, LogRedactionLevel.PATHS))
    }

    @Test
    fun quoteTagAndApostropheDelimitedPathsAreFullyRedacted() {
        val wrappedCases = listOf(
            "<report.pdf>" to Regex("""^<path:[0-9a-f]{12}>$"""),
            "<docs/My Report final.pdf>" to Regex("""^<path:[0-9a-f]{12}>$"""),
            "<report (1).pdf>" to Regex("""^<path:[0-9a-f]{12}>$"""),
            "\"docs/My Report final.pdf\"" to Regex("""^"<path:[0-9a-f]{12}>"$"""),
            "'docs/My Report final.pdf'" to Regex("""^'<path:[0-9a-f]{12}>'$"""),
        )
        for ((input, expectedPattern) in wrappedCases) {
            assertEquals(input, redactText(input, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(input, level)
                assertTrue("$level wrapper mismatch for $input: $out", expectedPattern.matches(out))
                assertEquals("$level not idempotent for $input", out, redactText(out, level))
            }
        }

        val bareCases = listOf(
            "docs/Bob's Report.pdf" to listOf("Bob's", "s Report", "Report.pdf"),
            "docs/My \"Report final\".pdf" to listOf("Report", "final", "\""),
        )
        for ((input, hiddenFragments) in bareCases) {
            assertEquals(input, redactText(input, LogRedactionLevel.NONE))
            for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
                val out = redactText(input, level)
                assertTrue("$level expected one placeholder for $input: $out", pathPlaceholder.matches(out))
                for (fragment in hiddenFragments) {
                    assertFalse("$level leaked [$fragment] for $input: $out", out.contains(fragment))
                }
                assertEquals("$level not idempotent for $input", out, redactText(out, level))
            }
        }

        val wrappedInProse = "see <docs/My Report final.pdf> and \"docs/My Report final.pdf\" now"
        for (level in listOf(LogRedactionLevel.PATHS, LogRedactionLevel.STRICT)) {
            val out = redactText(wrappedInProse, level)
            assertTrue("angle wrapper should be preserved: $out", out.startsWith("see <path:"))
            assertTrue("quoted wrapper should be preserved: $out", out.contains("and \"<path:"))
            assertTrue(out.endsWith(" now"))
            assertFalse(out.contains("Report"))
            assertFalse(out.contains("final.pdf"))
            assertEquals(out, redactText(out, level))
        }

        // Closing tag tokens are not mistaken for absolute paths.
        val xmlTags = "<password><redacted></password> <report.pdf>"
        val xmlOut = redactText(xmlTags, LogRedactionLevel.PATHS)
        assertTrue("closing tag should be preserved: $xmlOut", xmlOut.contains("</password>"))
        assertFalse(xmlOut.contains("report.pdf"))
    }


    @Test
    fun transferDiagnosticsRedactionRespectsLevelsSecretsAndIsIdempotent() {
        val entry = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            ruleId = "rule-secret-id",
            relativePath = "docs/My Secret Report.pdf",
            direction = TransferDirection.UPLOAD,
            localBytes = 100L,
            wireBytes = 200L,
            durationMs = 50L,
            attempts = 2,
            retries = 1,
            outcome = TransferOutcome.FAILURE,
            errorClass = TransferErrorClass.NETWORK,
            encrypted = true,
        )
        val none = LogRedaction.redactDiagnostic(entry, LogRedactionLevel.NONE)
        assertEquals("rule-secret-id", none.ruleId)
        assertEquals("docs/My Secret Report.pdf", none.relativePath)
        assertEquals(TransferDirection.UPLOAD, none.direction)
        assertEquals(TransferErrorClass.NETWORK, none.errorClass)

        val paths = LogRedaction.redactDiagnostic(
            entry,
            LogRedactionLevel.PATHS,
            ruleNames = listOf("Photos"),
            filePaths = listOf("docs/My Secret Report.pdf"),
        )
        assertEquals("rule-secret-id", paths.ruleId)
        assertTrue(pathPlaceholder.matches(paths.relativePath))
        assertFalse(paths.relativePath.contains("Secret"))
        assertFalse(paths.relativePath.contains("Report.pdf"))
        // Non-sensitive enum fields remain readable.
        assertEquals(TransferDirection.UPLOAD, paths.direction)
        assertEquals(TransferErrorClass.NETWORK, paths.errorClass)

        val strict = LogRedaction.redactDiagnostic(
            entry,
            LogRedactionLevel.STRICT,
            filePaths = listOf("docs/My Secret Report.pdf"),
        )
        assertTrue(idPlaceholder.matches(strict.ruleId!!))
        assertFalse(strict.ruleId!!.contains("rule-secret-id"))
        assertTrue(pathPlaceholder.matches(strict.relativePath))
        assertEquals(strict, LogRedaction.redactDiagnostic(strict, LogRedactionLevel.STRICT))
        assertEquals(paths, LogRedaction.redactDiagnostic(paths, LogRedactionLevel.PATHS))

        // Batch redaction adds all diagnostic paths to the dictionary.
        val batch = LogRedaction.redactDiagnostics(
            listOf(entry, entry.copy(relativePath = "other/Private Photo.png", ruleId = "r2")),
            LogRedactionLevel.PATHS,
        )
        assertEquals(2, batch.size)
        assertTrue(batch.all { !it.relativePath.contains("Secret") && !it.relativePath.contains("Private") })
        // Prepared redactor matches batch output.
        val prepared = LogRedaction.prepare(
            LogRedactionLevel.PATHS,
            ruleNames = listOf("Photos"),
            filePaths = listOf("docs/My Secret Report.pdf"),
        )
        assertEquals(
            LogRedaction.redactDiagnostics(
                listOf(entry),
                LogRedactionLevel.PATHS,
                filePaths = listOf("docs/My Secret Report.pdf"),
            ),
            prepared.redactDiagnostics(listOf(entry)),
        )
        // Secrets embedded in corrupt persisted fields are always removed.
        val injected = entry.copy(relativePath = "docs/password=hunter2.txt")
        val injectedOut = LogRedaction.redactDiagnostic(
            injected,
            LogRedactionLevel.NONE,
            knownSecrets = listOf("hunter2"),
        )
        assertFalse(injectedOut.relativePath.contains("hunter2"))
        // Rule-id placeholder itself is idempotent at STRICT.
        val idOut = LogRedaction.redactRuleId("rule-secret-id", LogRedactionLevel.STRICT)
        assertEquals(idOut, LogRedaction.redactRuleId(idOut, LogRedactionLevel.STRICT))
        assertEquals("rule-secret-id", LogRedaction.redactRuleId("rule-secret-id", LogRedactionLevel.PATHS))
        assertNull(LogRedaction.redactRuleId(null, LogRedactionLevel.STRICT))
    }

    @Test
    fun anchoredSpacedUrlAndDelimitedPathScanIsBoundedAndLinear() {
        val payload = (
            "photos/2026/My Report final.pdf " +
                "https://example.com/report (1).pdf " +
                "file:///storage/emulated/0/My Report final.pdf " +
                "<docs/My Report final.pdf> \"docs/My Report final.pdf\" docs/Bob's Report.pdf "
            ).repeat(1200)
        val startNs = System.nanoTime()
        val out = redactText(payload, LogRedactionLevel.PATHS)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertTrue("anchored/URL generic path scan took ${elapsedMs}ms", elapsedMs < 4000)
        assertTrue(out.length <= LogRedaction.MAX_OUTPUT_CHARS)
        assertFalse(out.contains("photos/2026/My Report final.pdf"))
        assertFalse(out.contains("https://example.com/report (1).pdf"))
        assertFalse(out.contains("file:///storage/emulated/0/My Report final.pdf"))
        assertFalse(out.contains("docs/Bob's Report.pdf"))
        assertFalse(out.contains("Bob's Report"))
        assertTrue(out.contains("<path:"))
        assertTrue(out.contains("example.com"))
        assertNoUnmatchedSurrogates(out)
        assertEquals(out, redactText(out, LogRedactionLevel.PATHS))
    }

    @Test
    fun oversizedAndManyDiagnosticPathsAreBoundedChunkedAndRedacted() {
        val longPath = "SecretDir/SecretReport.pdf/password=hunter2/" +
            "b".repeat(LogRedaction.MAX_INPUT_CHARS + 2048)
        val entry = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            ruleId = "secret-rule-id-" + "r".repeat(5000),
            relativePath = longPath,
            direction = "SECRET_DIRECTION_PROSE",
            outcome = "SECRET_OUTCOME_PROSE",
            errorClass = "SECRET_ERROR_PROSE",
        )
        for (level in LogRedactionLevel.values()) {
            val out = LogRedaction.redactDiagnostic(
                entry,
                level,
                knownSecrets = listOf("hunter2"),
            )
            assertTrue(out.relativePath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
            assertTrue(out.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
            assertFalse(out.relativePath.contains("hunter2"))
            assertFalse(out.relativePath.contains("SECRET_"))
            assertEquals(TransferDirection.UNKNOWN, out.direction)
            assertEquals(TransferOutcome.UNKNOWN, out.outcome)
            assertEquals(TransferErrorClass.UNKNOWN, out.errorClass)
            when (level) {
                LogRedactionLevel.NONE -> {
                    assertTrue(out.relativePath.startsWith("SecretDir/SecretReport.pdf"))
                    assertTrue(out.ruleId!!.startsWith("secret-rule-id-"))
                    assertEquals(SyncMetrics.MAX_RULE_ID_CHARS, out.ruleId!!.length)
                }
                LogRedactionLevel.PATHS -> {
                    assertTrue(out.relativePath, out.relativePath.contains("<path:"))
                    assertFalse(out.relativePath.contains("SecretDir"))
                    assertFalse(out.relativePath.contains("SecretReport.pdf"))
                    assertTrue(out.ruleId!!.startsWith("secret-rule-id-"))
                }
                LogRedactionLevel.STRICT -> {
                    assertTrue(out.relativePath.contains("<path:"))
                    assertFalse(out.relativePath.contains("SecretDir"))
                    assertTrue(idPlaceholder.matches(out.ruleId!!))
                    assertFalse(out.ruleId!!.contains("secret-rule-id"))
                }
            }
            assertEquals(out, LogRedaction.redactDiagnostic(out, level, knownSecrets = listOf("hunter2")))
        }

        // More paths than one prepared dictionary chunk: every entry is still
        // covered and direct/prepared batches match.
        val many = (0 until 200).map { i ->
            TransferDiagnosticEntry(
                timestampEpochMs = i.toLong(),
                ruleId = "rule-$i",
                relativePath = "SecretDir$i/UniqueName$i-$i.pdf",
                direction = TransferDirection.UPLOAD,
                outcome = TransferOutcome.SUCCESS,
            )
        }
        val direct = LogRedaction.redactDiagnostics(many, LogRedactionLevel.PATHS)
        val prepared = LogRedaction.prepare(LogRedactionLevel.PATHS).redactDiagnostics(many)
        assertEquals(direct, prepared)
        assertTrue(direct.all { pathPlaceholder.matches(it.relativePath) })
        assertTrue(direct.none { it.relativePath.contains("UniqueName") || it.relativePath.contains("SecretDir") })
        val strictMany = LogRedaction.redactDiagnostics(many, LogRedactionLevel.STRICT)
        assertTrue(strictMany.all { idPlaceholder.matches(it.ruleId!!) && pathPlaceholder.matches(it.relativePath) })
    }
}
