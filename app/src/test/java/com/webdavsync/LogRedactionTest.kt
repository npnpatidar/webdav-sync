package com.webdavsync

import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.redactEntries
import com.webdavsync.sync.redactText
import com.webdavsync.sync.redactUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactionTest {

    private val pathPlaceholder = Regex("""<path:[0-9a-f]{12}>""")
    private val namePlaceholder = Regex("""<name:[0-9a-f]{12}>""")
    private val urlPlaceholder = Regex("""<url:[0-9a-f]{12}>""")
    private val hostPlaceholder = Regex("""<host:[0-9a-f]{12}>""")
    private val userPlaceholder = Regex("""<user:[0-9a-f]{12}>""")
    private val idPlaceholder = Regex("""<id:[0-9a-f]{12}>""")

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

        // Rule names are only redacted at STRICT.
        assertEquals(
            "Sync: Photos",
            redactText("Sync: Photos", LogRedactionLevel.PATHS, ruleNames = listOf("Photos")),
        )
    }

    @Test
    fun pathsLevelHashesUrlPathsAndHidesQueriesButKeepsHost() {
        val url = "https://dav.example.com/remote.php/dav/files/me/SecretFolder/Report.pdf?token=tok123&x=1#frag"
        val out = redactText(url, LogRedactionLevel.PATHS)
        assertTrue(out.startsWith("https://dav.example.com/<path:"))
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
        assertTrue(paths.title.contains("<path:"))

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
        assertFalse(out.contains("<path:") && out.contains("<path:>"))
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
        assertFalse(Character.isHighSurrogate(emojiOut[emojiOut.length - 1]))
    }

}
