package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.FileFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileFilterTest {

    private fun glob(vararg patterns: String) = FileFilter(includePatterns = patterns.toList())

    @Test
    fun globStarMatchesWithinOneSegmentOnly() {
        val filter = glob("*.tmp")
        // Pattern without '/' matches the basename at any depth.
        assertTrue(filter.matchesPath("a.tmp"))
        assertTrue(filter.matchesPath("dir/sub/a.tmp"))
        assertFalse(filter.matchesPath("a.txt"))
        assertFalse(filter.matchesPath("dir/a.tmp/b.txt"))

        val full = glob("docs/*.txt")
        assertTrue(full.matchesPath("docs/a.txt"))
        assertFalse("single * must not cross '/'", full.matchesPath("docs/sub/a.txt"))
    }

    @Test
    fun globDoubleStarCrossesSegmentsAndLeadingDoubleStarDirectoryIsOptional() {
        val docs = glob("docs/**")
        assertTrue(docs.matchesPath("docs/a.txt"))
        assertTrue(docs.matchesPath("docs/2026/01/a.txt"))
        assertFalse(docs.matchesPath("other/a.txt"))

        val logs = glob("**/*.log")
        assertTrue("root file matches **/", logs.matchesPath("a.log"))
        assertTrue(logs.matchesPath("a/b/c.log"))
        assertFalse(logs.matchesPath("a/b/c.txt"))

        val secret = glob("secret/**")
        assertTrue(secret.matchesPath("secret/a/b.txt"))
        assertFalse(secret.matchesPath("secret.txt"))

        val middle = glob("a/**/b.txt")
        assertTrue(middle.matchesPath("a/b.txt"))
        assertTrue(middle.matchesPath("a/x/y/b.txt"))
        assertFalse(middle.matchesPath("a/x/y/c.txt"))
    }

    @Test
    fun globQuestionMarkMatchesOneNonSlashCharacter() {
        val filter = glob("??.txt")
        assertTrue(filter.matchesPath("ab.txt"))
        assertTrue(filter.matchesPath("dir/ab.txt"))
        assertFalse(filter.matchesPath("a.txt"))
        assertFalse(filter.matchesPath("abc.txt"))

        val path = glob("docs/?/a.txt")
        assertTrue(path.matchesPath("docs/x/a.txt"))
        assertFalse(path.matchesPath("docs//a.txt"))
        assertFalse(path.matchesPath("docs/xy/a.txt"))
    }

    @Test
    fun globNormalizesLeadingSlashesAndEscapesRegexMetacharacters() {
        val filter = glob("/docs/**")
        assertTrue(filter.matchesPath("/docs/a.txt"))
        assertTrue(filter.matchesPath("docs/a.txt"))
        // Regex metacharacters are literal, not regex syntax.
        val literal = glob("reports/[draft]+(1).pdf")
        assertTrue(literal.matchesPath("reports/[draft]+(1).pdf"))
        assertFalse(literal.matchesPath("reports/d.pdf"))
        assertFalse("dot must be literal", glob("a.txt").matchesPath("aXtxt"))
        assertFalse("plus must be literal", glob("a+b.txt").matchesPath("aab.txt"))
    }

    @Test
    fun includeListIsOrAndExcludeWins() {
        val filter = FileFilter(
            includePatterns = listOf("docs/**", "photos/*.jpg"),
            excludePatterns = listOf("**/*.tmp", "docs/private/**"),
        )
        assertTrue(filter.matchesPath("docs/report.pdf"))
        assertTrue(filter.matchesPath("photos/a.jpg"))
        assertFalse(filter.matchesPath("photos/a.png"))
        assertFalse("exclude wins over include", filter.matchesPath("docs/private/report.pdf"))
        assertFalse(filter.matchesPath("photos/a.tmp"))
    }

    @Test
    fun extensionsAndAdvancedPathFiltersAreAnded() {
        val filter = FileFilter(
            includeExtensions = listOf("txt"),
            includePatterns = listOf("docs/**"),
        )
        assertTrue(filter.matchesPath("docs/a.txt"))
        assertFalse("extension include still applies", filter.matchesPath("docs/a.pdf"))
        assertFalse("glob include still applies", filter.matchesPath("other/a.txt"))

        val excluded = FileFilter(
            excludeExtensions = listOf("log"),
            includePatterns = listOf("docs/**"),
        )
        assertFalse(excluded.matchesPath("docs/a.log"))
        assertTrue(excluded.matchesPath("docs/a.txt"))
    }

    @Test
    fun regexUsesWholePathMatchesSemantics() {
        val include = FileFilter(includeRegex = """docs/.*\.txt""")
        assertTrue(include.matchesPath("docs/a.txt"))
        assertTrue(include.matchesPath("docs/sub/a.txt"))
        assertFalse("whole-path match required", include.matchesPath("x/docs/a.txt"))
        assertFalse(include.matchesPath("docs/a.pdf"))

        val exclude = FileFilter(
            includeRegex = """docs/.*""",
            excludeRegex = """.*\.bak""",
        )
        assertTrue(exclude.matchesPath("docs/a.txt"))
        assertFalse(exclude.matchesPath("docs/a.bak"))
    }

    @Test
    fun invalidRegexFailsValidationAndMatchingFailsClosed() {
        val badInclude = FileFilter(includeRegex = "[")
        assertTrue(badInclude.validate().any { it.contains("Include regex") })
        assertFalse("invalid include regex matches nothing", badInclude.matchesPath("a.txt"))

        val badExclude = FileFilter(excludeRegex = "(unclosed")
        assertTrue(badExclude.validate().any { it.contains("Exclude regex") })
        assertFalse("invalid exclude regex matches nothing", badExclude.matchesPath("a.txt"))

        val blank = FileFilter(includeRegex = "   ")
        assertTrue(blank.validate().any { it.contains("must not be blank") })
        assertFalse(blank.matchesPath("a.txt"))

        val longRegex = FileFilter(includeRegex = "a".repeat(FileFilter.MAX_REGEX_LENGTH + 1))
        assertTrue(longRegex.validate().any { it.contains("too long") })
        assertEquals(
            emptyList<String>(),
            FileFilter(includeRegex = "a".repeat(FileFilter.MAX_REGEX_LENGTH)).validate(),
        )
    }

    @Test
    fun globValidationRejectsBlankTooLongAndTooManyPatterns() {
        assertTrue(glob("   ").validate().any { it.contains("must not be blank") })
        assertTrue(glob("/").validate().any { it.contains("must not be blank") })
        assertTrue(
            glob("a".repeat(FileFilter.MAX_PATTERN_LENGTH + 1))
                .validate().any { it.contains("too long") },
        )
        assertEquals(emptyList<String>(), glob("a".repeat(FileFilter.MAX_PATTERN_LENGTH)).validate())

        val tooMany = (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "file$it.txt" }
        assertTrue(FileFilter(includePatterns = tooMany).validate().any { it.contains("at most") })
        assertEquals(
            emptyList<String>(),
            FileFilter(includePatterns = tooMany.take(FileFilter.MAX_PATTERN_COUNT)).validate(),
        )
        val tooManyExcludes = (1..FileFilter.MAX_PATTERN_COUNT + 1).map { "x$it" }
        assertTrue(
            FileFilter(excludePatterns = tooManyExcludes).validate().any { it.contains("Exclude patterns") },
        )
        // Invalid patterns fail closed when evaluated without validation.
        assertFalse(glob("   ").matchesPath("a.txt"))
        assertFalse(FileFilter(includePatterns = tooMany).matchesPath("a.txt"))
    }

    @Test
    fun sizeBoundsAreInclusiveAndUnknownSizeFailsActiveBounds() {
        val filter = FileFilter(minFileSizeBytes = 10, maxFileSizeBytes = 20)
        assertFalse(filter.matchesMetadata(9, 100))
        assertTrue(filter.matchesMetadata(10, 100))
        assertTrue(filter.matchesMetadata(20, 100))
        assertFalse(filter.matchesMetadata(21, 100))
        assertFalse("unknown size excluded under size bound", filter.matchesMetadata(-1, 100))
        assertTrue(
            "no size bound allows unknown size",
            FileFilter().matchesMetadata(-1, 0),
        )
        assertTrue(
            "min-only bound allows larger sizes",
            FileFilter(minFileSizeBytes = 5).matchesMetadata(1_000, 0),
        )
        assertTrue(
            "max-only bound allows smaller sizes",
            FileFilter(maxFileSizeBytes = 5).matchesMetadata(0, 0),
        )
        assertFalse(
            "max-only bound excludes unknown size",
            FileFilter(maxFileSizeBytes = 5).matchesMetadata(-1, 100),
        )
    }

    @Test
    fun sizeValidationRejectsNegativeAndInvertedBounds() {
        assertTrue(FileFilter(minFileSizeBytes = -1).validate().any { it.contains("Minimum file size") })
        assertTrue(FileFilter(maxFileSizeBytes = -1).validate().any { it.contains("Maximum file size") })
        assertTrue(
            FileFilter(minFileSizeBytes = 20, maxFileSizeBytes = 10)
                .validate().any { it.contains("greater than") },
        )
        assertEquals(emptyList<String>(), FileFilter(minFileSizeBytes = 10, maxFileSizeBytes = 10).validate())
        assertFalse(
            "inverted bounds fail closed",
            FileFilter(minFileSizeBytes = 20, maxFileSizeBytes = 10).matchesMetadata(15, 100),
        )
    }

    @Test
    fun dateBoundsAreInclusiveAndUnknownMtimeFailsActiveBounds() {
        val filter = FileFilter(modifiedAfterEpochMs = 1_000, modifiedBeforeEpochMs = 2_000)
        assertFalse(filter.matchesMetadata(10, 999))
        assertTrue(filter.matchesMetadata(10, 1_000))
        assertTrue(filter.matchesMetadata(10, 2_000))
        assertFalse(filter.matchesMetadata(10, 2_001))
        assertFalse("unknown mtime 0 excluded", filter.matchesMetadata(10, 0))
        assertFalse("negative mtime excluded", filter.matchesMetadata(10, -5))
        assertTrue(FileFilter().matchesMetadata(10, 0))
        assertFalse(
            "only active date side excludes unknown mtime",
            FileFilter(modifiedAfterEpochMs = 1_000).matchesMetadata(10, 0),
        )
        assertTrue(FileFilter(modifiedAfterEpochMs = 1_000).matchesMetadata(10, 1_000))
        assertTrue(FileFilter(modifiedBeforeEpochMs = 2_000).matchesMetadata(10, 2_000))
        assertFalse(FileFilter(modifiedBeforeEpochMs = 2_000).matchesMetadata(10, 2_001))
    }

    @Test
    fun dateValidationRejectsNegativeAndInvertedBoundsButAllowsEqual() {
        assertTrue(FileFilter(modifiedAfterEpochMs = -1).validate().any { it.contains("Modified-after") })
        assertTrue(FileFilter(modifiedBeforeEpochMs = -1).validate().any { it.contains("Modified-before") })
        assertTrue(
            FileFilter(modifiedAfterEpochMs = 2_000, modifiedBeforeEpochMs = 1_000)
                .validate().any { it.contains("later than") },
        )
        assertEquals(
            emptyList<String>(),
            FileFilter(modifiedAfterEpochMs = 1_000, modifiedBeforeEpochMs = 1_000).validate(),
        )
        assertFalse(
            "inverted date bounds fail closed",
            FileFilter(modifiedAfterEpochMs = 2_000, modifiedBeforeEpochMs = 1_000).matchesMetadata(10, 1_500),
        )
    }

    @Test
    fun matchesCombinesPathAndMetadataAndFromRuleCopiesAllFields() {
        val filter = FileFilter(
            includeExtensions = listOf("txt"),
            excludeExtensions = listOf("bak"),
            includePatterns = listOf("docs/**"),
            excludePatterns = listOf("docs/private/**"),
            includeRegex = """docs/.*\.txt""",
            excludeRegex = """docs/.*\.tmp\.txt""",
            minFileSizeBytes = 10,
            maxFileSizeBytes = 100,
            modifiedAfterEpochMs = 1_000,
            modifiedBeforeEpochMs = 2_000,
        )
        assertTrue(filter.matches("docs/a.txt", 50, 1_500))
        assertFalse(filter.matches("docs/a.txt", 5, 1_500))
        assertFalse(filter.matches("docs/a.txt", 50, 2_001))
        assertFalse(filter.matches("docs/a.txt", -1, 1_500))
        assertFalse(filter.matches("docs/a.txt", 50, 0))
        assertFalse(filter.matches("docs/private/a.txt", 50, 1_500))
        assertEquals(emptyList<String>(), filter.validate())

        val rule = FolderRule(
            id = "r1", profileId = "p1", name = "R",
            localTreeUri = "content://tree/x", localLabel = "X", remotePath = "sync",
            includePatterns = listOf("docs/**"),
            excludePatterns = listOf("**/*.tmp"),
            includeRegex = ".*\\.txt",
            excludeRegex = ".*\\.bak",
            minFileSizeBytes = 10,
            maxFileSizeBytes = 100,
            modifiedAfterEpochMs = 1_000,
            modifiedBeforeEpochMs = 2_000,
        )
        assertEquals(
            FileFilter(
                includePatterns = listOf("docs/**"),
                excludePatterns = listOf("**/*.tmp"),
                includeRegex = ".*\\.txt",
                excludeRegex = ".*\\.bak",
                minFileSizeBytes = 10,
                maxFileSizeBytes = 100,
                modifiedAfterEpochMs = 1_000,
                modifiedBeforeEpochMs = 2_000,
            ),
            FileFilter.fromRule(rule),
        )
        // Default rule has an empty, valid filter preserving legacy behavior.
        val defaults = FileFilter.fromRule(
            FolderRule(
                id = "r2", profileId = "p1", name = "R2",
                localTreeUri = "content://tree/y", localLabel = "Y", remotePath = "sync",
                mode = SyncMode.TWO_WAY,
            ),
        )
        assertEquals(FileFilter(), defaults)
        assertEquals(emptyList<String>(), defaults.validate())
        assertTrue(defaults.matchesPath("anything"))
    }

    @Test
    fun globAndRegexPathMatchingIsCaseSensitive() {
        assertTrue(glob("*.txt").matchesPath("a.txt"))
        assertFalse(glob("*.TXT").matchesPath("a.txt"))
        assertTrue(glob("*.TXT").matchesPath("a.TXT"))
        assertFalse(glob("Docs/**").matchesPath("docs/a.txt"))
        assertTrue(glob("Docs/**").matchesPath("Docs/a.txt"))
        assertFalse(FileFilter(includeRegex = """docs/.*""").matchesPath("Docs/a.txt"))
        assertTrue("case-sensitive exclude regex does not match Docs/", FileFilter(excludeRegex = """docs/.*""").matchesPath("Docs/a.txt"))
        assertFalse(FileFilter(excludeRegex = """docs/.*""").matchesPath("docs/a.txt"))
    }

    @Test
    fun whitespaceInPatternsIsSignificantAndBlankOnlyPatternsAreInvalid() {
        assertTrue(glob(" secret.txt").matchesPath(" secret.txt"))
        assertTrue(glob(" secret.txt").matchesPath("dir/ secret.txt"))
        assertFalse("leading space in pattern is not trimmed", glob(" secret.txt").matchesPath("secret.txt"))
        assertTrue(glob("secret.txt ").matchesPath("dir/secret.txt "))
        assertFalse("trailing space in pattern is not trimmed", glob("secret.txt ").matchesPath("secret.txt"))
        assertTrue(glob("a b.txt").matchesPath("a b.txt"))

        assertEquals(" secret.txt", FileFilter.normalizePattern(" secret.txt"))
        assertEquals(" secret.txt ", FileFilter.normalizePattern(" secret.txt "))
        assertEquals(" secret.txt", FileFilter.normalizePattern("/ secret.txt"))
        assertNull(FileFilter.normalizePattern("   "))
        assertNull(FileFilter.normalizePattern("/"))
        assertNull(FileFilter.normalizePattern("/   "))

        val blank = FileFilter(includePatterns = listOf("/   "))
        assertTrue(blank.validate().any { it.contains("must not be blank") })
        assertFalse("blank-only pattern fails closed", blank.matchesPath("a.txt"))
    }

    @Test
    fun globAndRegexHandleNewlinesControlsAndUnicode() {
        val txt = glob("**/*.txt")
        assertTrue("** crosses newline directory names", txt.matchesPath("line\nbreak/file.txt"))
        assertTrue("control chars in names", txt.matchesPath("dir/na\u0001me.txt"))
        assertTrue("unicode names", txt.matchesPath("dir/emoji-😀-हिंदी-文件.txt"))
        assertTrue(glob("dir?file.txt").matchesPath("dir\nfile.txt"))
        assertTrue(glob("dir*file.txt").matchesPath("dir\u0001\nfile.txt"))

        val dotall = FileFilter(includeRegex = """docs/.*\.txt""")
        assertTrue("regex . matches newline with DOTALL", dotall.matchesPath("docs/a\nb.txt"))
        assertTrue(dotall.matchesPath("docs/a\u0001b.txt"))
        assertTrue(FileFilter(includeRegex = """.*😀.*""").matchesPath("a😀b"))
        val excluded = FileFilter(excludeRegex = """.*\n.*""")
        assertFalse(excluded.matchesPath("a\nb.txt"))
        assertTrue(excluded.matchesPath("ab.txt"))
    }

    @Test
    fun globCollapsesConsecutiveStarsAndDoubleStarUsesDotall() {
        assertEquals(FileFilter.globToRegex("**"), FileFilter.globToRegex("****"))
        assertEquals(FileFilter.globToRegex("**"), FileFilter.globToRegex("******"))
        assertEquals(FileFilter.globToRegex("a**b"), FileFilter.globToRegex("a***b"))
        assertEquals(FileFilter.globToRegex("**/b"), FileFilter.globToRegex("****/b"))

        val cross = glob("a/**b")
        assertTrue(cross.matchesPath("a/x/y/b"))
        assertTrue("** matches newline-crossing content", cross.matchesPath("a/\nline/b"))
        assertFalse(cross.matchesPath("a/x/y/c"))

        val dirs = glob("a/**/b.txt")
        assertTrue(dirs.matchesPath("a/b.txt"))
        assertTrue(dirs.matchesPath("a/x\ny/b.txt"))
        assertFalse(dirs.matchesPath("a/x/b.md"))
    }

    @Test
    fun pathologicalRegexesHitMatchBudgetAndFailClosedQuickly() {
        val payload = "a".repeat(80) + "!"
        val start = System.nanoTime()
        val include = FileFilter(includeRegex = """(a+)+$""")
        assertFalse("include-regex budget limit must not match", include.matchesPath(payload))
        // Classic polynomial/exponential backtracking pattern that exhausts
        // the deterministic character-access budget on this JVM.
        val catastrophic = """a*a*a*a*a*a*a*a*a*a*b"""
        val includeCatastrophic = FileFilter(includeRegex = catastrophic)
        assertFalse("include-regex budget limit fails closed", includeCatastrophic.matchesPath(payload))
        val excludeCatastrophic = FileFilter(excludeRegex = catastrophic)
        assertFalse("exclude-regex budget limit excludes the path", excludeCatastrophic.matchesPath(payload))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("pathological regex took ${elapsedMs}ms (budget must bound it)", elapsedMs < 1_000)

        // Normal matching well under the budget still works.
        assertTrue(FileFilter(includeRegex = """a+!""").matchesPath("a".repeat(100) + "!"))
    }
}
