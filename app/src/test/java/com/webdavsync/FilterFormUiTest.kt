package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.FileFilter
import com.webdavsync.ui.FilterFormUi
import com.webdavsync.ui.FilterFormUi.AdvancedFilterDraft
import com.webdavsync.ui.FilterFormUi.SizeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class FilterFormUiTest {

    private val zone = ZoneId.of("Asia/Kolkata")

    private fun rule() = FolderRule(
        id = "r1",
        profileId = "p1",
        name = "Docs",
        localTreeUri = "content://tree/docs",
        localLabel = "Docs",
        remotePath = "docs",
        mode = SyncMode.TWO_WAY,
        includePatterns = listOf("docs/**", "reports/*.pdf"),
        excludePatterns = listOf("**/*.tmp"),
        includeRegex = """docs/.*\.txt""",
        excludeRegex = """.*\.bak""",
        minFileSizeBytes = 1024L,
        maxFileSizeBytes = 5L * 1024 * 1024,
        modifiedAfterEpochMs = LocalDate.parse("2026-01-01").atStartOfDay(zone).toInstant().toEpochMilli(),
        modifiedBeforeEpochMs = LocalDate.parse("2026-12-31").plusDays(1)
            .atStartOfDay(zone).toInstant().toEpochMilli() - 1L,
    )

    @Test
    fun patternLinesTrimAndDropBlankLines() {
        val parsed = FilterFormUi.parsePatternLines("  docs/**  \n\n /secret/** \n   \n*.tmp\n")
        assertEquals(listOf("docs/**", "/secret/**", "*.tmp"), parsed)
        assertEquals("docs/**\n*.tmp", FilterFormUi.formatPatternLines(listOf("docs/**", "*.tmp")))
        assertEquals("", FilterFormUi.formatPatternLines(emptyList()))
        assertTrue(FilterFormUi.parsePatternLines(" \n \t ").isEmpty())
    }

    @Test
    fun optionalRegexBlankBecomesNull() {
        assertNull(FilterFormUi.parseOptionalRegex(""))
        assertNull(FilterFormUi.parseOptionalRegex("   "))
        assertEquals("docs/.*", FilterFormUi.parseOptionalRegex("  docs/.*  "))
    }

    @Test
    fun sizeParseHandlesUnitsDecimalsBlanksNegativesAndOverflow() {
        val blank = FilterFormUi.parseSize("  ", SizeUnit.MB)
        assertNull(blank.bytes)
        assertNull(blank.error)

        assertEquals(2048L, FilterFormUi.parseSize("2", SizeUnit.KB).bytes)
        assertEquals(1_572_864L, FilterFormUi.parseSize("1.5", SizeUnit.MB).bytes)
        assertEquals(2L * 1024 * 1024 * 1024, FilterFormUi.parseSize("2", SizeUnit.GB).bytes)
        assertEquals(0L, FilterFormUi.parseSize("0", SizeUnit.BYTES).bytes)

        assertTrue(FilterFormUi.parseSize("-1", SizeUnit.BYTES).error!!.contains("negative"))
        assertTrue(FilterFormUi.parseSize("abc", SizeUnit.BYTES).error!!.contains("number"))
        assertTrue(FilterFormUi.parseSize("1.5", SizeUnit.BYTES).error!!.contains("whole number"))
        assertTrue(FilterFormUi.parseSize("999999999999999999999999", SizeUnit.GB).error!!.contains("too large"))
    }

    @Test
    fun sizeFormatSelectsReadableUnitAndRoundTrips() {
        assertEquals("5" to SizeUnit.MB, FilterFormUi.formatSizeParts(5L * 1024 * 1024))
        assertEquals("2" to SizeUnit.GB, FilterFormUi.formatSizeParts(2L * 1024 * 1024 * 1024))
        assertEquals("512" to SizeUnit.BYTES, FilterFormUi.formatSizeParts(512L))
        assertEquals("1536" to SizeUnit.BYTES, FilterFormUi.formatSizeParts(1536L))
        assertEquals("0" to SizeUnit.BYTES, FilterFormUi.formatSizeParts(0L))
        assertEquals("" to SizeUnit.MB, FilterFormUi.formatSizeParts(null))
        val (text, unit) = FilterFormUi.formatSizeParts(3L * 1024 * 1024 + 512)
        assertEquals(3L * 1024 * 1024 + 512, FilterFormUi.parseSize(text, unit).bytes)
    }

    @Test
    fun dateParseUsesLocalStartAndEndOfDayAndStrictFormat() {
        val start = FilterFormUi.parseDateStart("2026-12-31", zone)
        assertEquals(
            LocalDate.parse("2026-12-31").atStartOfDay(zone).toInstant().toEpochMilli(),
            start.bytesOrThrow(),
        )
        val end = FilterFormUi.parseDateEnd("2026-12-31", zone)
        assertEquals(
            LocalDate.parse("2027-01-01").atStartOfDay(zone).toInstant().toEpochMilli() - 1L,
            end.epochMs,
        )
        assertEquals(start.bytesOrThrow(), end.epochMs!! - 86_400_000L + 1L - 0L)
        assertEquals("2026-12-31", FilterFormUi.formatDate(start.epochMs, zone))

        val blankStart = FilterFormUi.parseDateStart("  ", zone)
        assertNull(blankStart.epochMs)
        assertNull(blankStart.error)
        val blankEnd = FilterFormUi.parseDateEnd("", zone)
        assertNull(blankEnd.epochMs)
        assertNull(blankEnd.error)

        assertTrue(FilterFormUi.parseDateStart("2026-02-30", zone).error!!.contains("yyyy-MM-dd"))
        assertTrue(FilterFormUi.parseDateStart("31-12-2026", zone).error!!.contains("yyyy-MM-dd"))
        assertTrue(FilterFormUi.parseDateEnd("not-a-date", zone).error != null)
        assertEquals("", FilterFormUi.formatDate(null, zone))
    }

    private fun FilterFormUi.DateParse.bytesOrThrow(): Long = epochMs!!

    @Test
    fun draftMapsEveryAdvancedFieldFromAndBackToRule() {
        val source = rule()
        val draft = AdvancedFilterDraft.fromRule(source)
        assertEquals("docs/**\nreports/*.pdf", draft.includePatternsText)
        assertEquals("**/*.tmp", draft.excludePatternsText)
        assertEquals("""docs/.*\.txt""", draft.includeRegex)
        assertEquals(""".*\.bak""", draft.excludeRegex)
        assertEquals("1" to SizeUnit.KB, draft.minSizeText to draft.minSizeUnit)
        assertEquals("5" to SizeUnit.MB, draft.maxSizeText to draft.maxSizeUnit)
        assertEquals("2026-01-01", draft.modifiedAfterText)
        assertEquals("2026-12-31", draft.modifiedBeforeText)

        // Different timezone day boundaries are still valid filters.
        val build = draft.buildFilter(emptyList(), emptyList(), zone)
        assertTrue(build.errors.toString(), build.errors.isEmpty())
        val filter = build.filter
        assertEquals(source.includePatterns, filter.includePatterns)
        assertEquals(source.excludePatterns, filter.excludePatterns)
        assertEquals(source.includeRegex, filter.includeRegex)
        assertEquals(source.excludeRegex, filter.excludeRegex)
        assertEquals(source.minFileSizeBytes, filter.minFileSizeBytes)
        assertEquals(source.maxFileSizeBytes, filter.maxFileSizeBytes)
        assertEquals(
            LocalDate.parse("2026-01-01").atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            FilterFormUi.AdvancedFilterDraft.fromRule(source).buildFilter(emptyList(), emptyList()).filter
                .modifiedAfterEpochMs,
        )
        assertEquals(8, draft.configuredCount())

        // Every advanced field participates in dirty detection.
        val variants = listOf(
            draft.copy(includePatternsText = draft.includePatternsText + "\n*.md"),
            draft.copy(excludePatternsText = draft.excludePatternsText + "\n*.log"),
            draft.copy(includeRegex = "docs/.*"),
            draft.copy(excludeRegex = ".*\\.old"),
            draft.copy(minSizeText = "2"),
            draft.copy(minSizeUnit = SizeUnit.MB),
            draft.copy(maxSizeText = "6"),
            draft.copy(maxSizeUnit = SizeUnit.GB),
            draft.copy(modifiedAfterText = "2026-02-01"),
            draft.copy(modifiedBeforeText = "2026-11-30"),
        )
        variants.forEach { variant ->
            assertNotEquals(draft, variant)
        }
    }

    @Test
    fun draftFromNullRuleIsEmptyAndRoundTripsEmptyRule() {
        val draft = AdvancedFilterDraft.fromRule(null)
        assertEquals("", draft.includePatternsText)
        assertEquals("", draft.excludePatternsText)
        assertEquals("", draft.includeRegex)
        assertEquals("", draft.excludeRegex)
        assertEquals("", draft.minSizeText)
        assertEquals("", draft.maxSizeText)
        assertEquals("", draft.modifiedAfterText)
        assertEquals("", draft.modifiedBeforeText)
        assertEquals(0, draft.configuredCount())
        val build = draft.buildFilter(emptyList(), emptyList())
        assertTrue(build.errors.isEmpty())
        assertEquals(FileFilter(), build.filter)
        assertNull(FilterFormUi.summary(build.filter))
        assertNull(FilterFormUi.chipSummary(build.filter))
    }

    @Test
    fun draftValidationReportsRegexPatternBoundsParseAndBlankRegexAsNone() {
        val invalidRegex = AdvancedFilterDraft(includeRegex = "[").buildFilter(emptyList(), emptyList())
        assertTrue(invalidRegex.errors.any { it.startsWith("Include regex") })

        val blankRegex = AdvancedFilterDraft(includeRegex = "   ", excludeRegex = "  ").buildFilter(emptyList(), emptyList())
        assertTrue(blankRegex.errors.isEmpty())
        assertNull(blankRegex.filter.includeRegex)
        assertNull(blankRegex.filter.excludeRegex)

        val tooLongPattern = AdvancedFilterDraft(includePatternsText = "a".repeat(257))
            .buildFilter(emptyList(), emptyList())
        assertTrue(tooLongPattern.errors.any { it.contains("too long") })

        val tooManyPatterns = AdvancedFilterDraft(
            includePatternsText = (1..101).joinToString("\n") { "*.f$it" },
        ).buildFilter(emptyList(), emptyList())
        assertTrue(tooManyPatterns.errors.any { it.contains("at most") })

        val minGreater = AdvancedFilterDraft(
            minSizeText = "10",
            minSizeUnit = SizeUnit.MB,
            maxSizeText = "1",
            maxSizeUnit = SizeUnit.MB,
        ).buildFilter(emptyList(), emptyList())
        assertTrue(minGreater.errors.any { it.contains("greater than maximum") })

        val afterGreater = AdvancedFilterDraft(
            modifiedAfterText = "2026-12-31",
            modifiedBeforeText = "2026-01-01",
        ).buildFilter(emptyList(), emptyList())
        assertTrue(afterGreater.errors.any { it.contains("later than modified-before") })

        val sameDayRange = AdvancedFilterDraft(
            modifiedAfterText = "2026-06-15",
            modifiedBeforeText = "2026-06-15",
        ).buildFilter(emptyList(), emptyList(), zone)
        assertTrue(sameDayRange.errors.isEmpty())
        assertTrue(sameDayRange.filter.modifiedAfterEpochMs!! <= sameDayRange.filter.modifiedBeforeEpochMs!!)

        val negativeSize = AdvancedFilterDraft(minSizeText = "-5").buildFilter(emptyList(), emptyList())
        assertTrue(negativeSize.errors.any { it.contains("Minimum file size") && it.contains("negative") })
        assertNull(negativeSize.filter.minFileSizeBytes)

        val badSize = AdvancedFilterDraft(maxSizeText = "abc").buildFilter(emptyList(), emptyList())
        assertTrue(badSize.errors.any { it.startsWith("Maximum file size") })

        val badDate = AdvancedFilterDraft(modifiedAfterText = "2026-13-40").buildFilter(emptyList(), emptyList())
        assertTrue(badDate.errors.any { it.startsWith("Modified-after time") })

        val errorsWithRegexAndParse = AdvancedFilterDraft(
            includeRegex = "[",
            minSizeText = "abc",
        ).buildFilter(emptyList(), emptyList())
        assertTrue(errorsWithRegexAndParse.errors.any { it.startsWith("Minimum file size") })
        assertTrue(errorsWithRegexAndParse.errors.any { it.startsWith("Include regex") })
    }

    @Test
    fun summaryAndChipSummaryDescribeAdvancedFiltersConcisely() {
        val filter = FileFilter.fromRule(rule())
        val summary = FilterFormUi.summary(filter, zone)!!
        assertTrue(summary.contains("include globs: docs/**, reports/*.pdf"))
        assertTrue(summary.contains("exclude globs: **/*.tmp"))
        assertTrue(summary.contains("include regex"))
        assertTrue(summary.contains("exclude regex"))
        assertTrue(summary.contains("size 1.0 KiB–5.0 MiB"))
        assertTrue(summary.contains("modified 2026-01-01–2026-12-31"))

        val chip = FilterFormUi.chipSummary(filter)!!
        assertTrue(chip.startsWith("Custom filters:"))
        assertTrue(chip.contains("3 globs"))
        assertTrue(chip.contains("2 regex"))
        assertTrue(chip.contains("size"))
        assertTrue(chip.contains("dates"))

        val minOnly = FileFilter(minFileSizeBytes = 1024)
        assertEquals("size ≥ 1.0 KiB", FilterFormUi.summary(minOnly, zone))
        val maxOnly = FileFilter(maxFileSizeBytes = 1024)
        assertEquals("size ≤ 1.0 KiB", FilterFormUi.summary(maxOnly, zone))
        val afterOnly = FileFilter(modifiedAfterEpochMs = filter.modifiedAfterEpochMs)
        assertEquals("modified 2026-01-01–any", FilterFormUi.summary(afterOnly, zone))
        val beforeOnly = FileFilter(modifiedBeforeEpochMs = filter.modifiedBeforeEpochMs)
        assertEquals("modified any–2026-12-31", FilterFormUi.summary(beforeOnly, zone))
        assertEquals(
            "Custom filters: 1 glob",
            FilterFormUi.chipSummary(FileFilter(includePatterns = listOf("*.tmp"))),
        )
        assertTrue(FilterFormUi.chipSummary(FileFilter()).isNullOrEmpty())
    }

    @Test
    fun evaluateFilterExplainsIncludedAndExcludedReasons() {
        val empty = FilterFormUi.evaluateFilter(FileFilter(), "docs/a.txt")
        assertTrue(empty.included)
        assertEquals("INCLUDED", empty.label)
        assertTrue(empty.reason.contains("No filters configured"))

        val extFilter = FileFilter(includeExtensions = listOf("jpg"), excludeExtensions = listOf("gif"))
        val extOk = FilterFormUi.evaluateFilter(extFilter, "/photos/a.jpg")
        assertTrue(extOk.included)
        val extWrong = FilterFormUi.evaluateFilter(extFilter, "photos/a.png")
        assertFalse(extWrong.included)
        assertEquals("EXCLUDED", extWrong.label)
        assertTrue(extWrong.reason.contains("extension"))
        assertTrue(extWrong.reason.contains(".png"))
        val extExcluded = FilterFormUi.evaluateFilter(extFilter, "photos/a.gif")
        assertTrue(extExcluded.reason.contains("excluded"))
        val noExt = FilterFormUi.evaluateFilter(FileFilter(includeExtensions = listOf("txt")), "Makefile")
        assertTrue(noExt.reason.contains("no extension"))

        val globFilter = FileFilter(
            includePatterns = listOf("docs/**"),
            excludePatterns = listOf("**/*.tmp"),
        )
        assertTrue(FilterFormUi.evaluateFilter(globFilter, "docs/a/b.txt").included)
        val globMiss = FilterFormUi.evaluateFilter(globFilter, "other/a.txt")
        assertTrue(globMiss.reason.contains("glob"))
        val globExcluded = FilterFormUi.evaluateFilter(globFilter, "docs/a.tmp")
        assertTrue(globExcluded.reason.contains("glob"))
        assertTrue(globExcluded.reason.contains("exclude"))

        val regexFilter = FileFilter(
            includeRegex = """docs/.*\.txt""",
            excludeRegex = """.*\.bak""",
        )
        assertTrue(FilterFormUi.evaluateFilter(regexFilter, "docs/a.txt").included)
        val regexMiss = FilterFormUi.evaluateFilter(regexFilter, "other/a.txt")
        assertTrue(regexMiss.reason.contains("regex"))
        val regexExcluded = FilterFormUi.evaluateFilter(regexFilter, "docs/a.txt.bak")
        // include regex requires .txt at end, so this fails include first.
        assertTrue(regexExcluded.reason.contains("regex"))
        val excludeRegexFilter = FileFilter(includeRegex = "docs/.*", excludeRegex = ".*\\.bak")
        val excludedByRegex = FilterFormUi.evaluateFilter(excludeRegexFilter, "docs/a.bak")
        assertTrue(excludedByRegex.reason.contains("exclude regex"))

        val sizeFilter = FileFilter(minFileSizeBytes = 1024, maxFileSizeBytes = 4096)
        assertTrue(FilterFormUi.evaluateFilter(sizeFilter, "a.txt", sizeBytes = 2048).included)
        assertTrue(FilterFormUi.evaluateFilter(sizeFilter, "a.txt", sizeBytes = 512).reason.contains("below minimum"))
        assertTrue(FilterFormUi.evaluateFilter(sizeFilter, "a.txt", sizeBytes = 8192).reason.contains("above maximum"))
        assertTrue(FilterFormUi.evaluateFilter(sizeFilter, "a.txt", sizeBytes = null).reason.contains("size"))
        val maxOnly = FileFilter(maxFileSizeBytes = 4096)
        assertTrue(FilterFormUi.evaluateFilter(maxOnly, "a.txt", sizeBytes = null).reason.contains("size"))

        val after = LocalDate.parse("2026-06-01").atStartOfDay(zone).toInstant().toEpochMilli()
        val before = LocalDate.parse("2026-06-30").plusDays(1)
            .atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        val dateFilter = FileFilter(modifiedAfterEpochMs = after, modifiedBeforeEpochMs = before)
        assertTrue(FilterFormUi.evaluateFilter(dateFilter, "a.txt", lastModifiedMs = after).included)
        assertTrue(FilterFormUi.evaluateFilter(dateFilter, "a.txt", lastModifiedMs = before).included)
        assertTrue(
            FilterFormUi.evaluateFilter(dateFilter, "a.txt", lastModifiedMs = after - 1L, zone = zone)
                .reason.contains("before"),
        )
        assertTrue(
            FilterFormUi.evaluateFilter(dateFilter, "a.txt", lastModifiedMs = before + 1L, zone = zone)
                .reason.contains("after"),
        )
        assertTrue(FilterFormUi.evaluateFilter(dateFilter, "a.txt", lastModifiedMs = null).reason.contains("date"))

        val excludeOnly = FilterFormUi.evaluateFilter(FileFilter(excludePatterns = listOf("*.tmp")), "a.txt")
        assertTrue(excludeOnly.included)
        assertTrue(excludeOnly.reason.contains("No include filters"))
        assertTrue(excludeOnly.reason.contains("include list empty").not())

        val invalid = FilterFormUi.evaluateFilter(FileFilter(includeRegex = "["), "a.txt")
        assertFalse(invalid.included)
        assertTrue(invalid.reason.contains("Invalid filter"))
        assertTrue(FilterFormUi.evaluateFilter(FileFilter(), "   ").reason.contains("sample path"))
    }
}
