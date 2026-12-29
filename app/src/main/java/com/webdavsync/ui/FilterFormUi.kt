package com.webdavsync.ui

import com.webdavsync.data.FolderRule
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.FileFilter
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * Pure, JVM-testable helpers for the advanced filter form, summary chips,
 * validation and filter tester (RULE-01/RULE-04 UI).
 */
object FilterFormUi {

    enum class SizeUnit(val label: String, val multiplier: Long) {
        BYTES("Bytes", 1L),
        KB("KiB", 1024L),
        MB("MiB", 1024L * 1024L),
        GB("GiB", 1024L * 1024L * 1024L),
    }

    data class SizeParse(val bytes: Long?, val error: String?)

    data class DateParse(val epochMs: Long?, val error: String?)

    data class FilterBuild(val filter: FileFilter, val errors: List<String>)

    data class FilterTestResult(val included: Boolean, val reason: String) {
        val label: String get() = if (included) "INCLUDED" else "EXCLUDED"
    }

    /**
     * One pattern per line: preserve nonblank line content verbatim (leading
     * and trailing spaces are significant to the engine), strip only a
     * trailing '\r' from CRLF input, and drop blank/whitespace-only lines.
     */
    fun parsePatternLines(text: String): List<String> =
        text.split('\n')
            .map { it.removeSuffix("\r") }
            .filter { it.isNotBlank() }

    fun formatPatternLines(lines: List<String>): String = lines.joinToString("\n")

    /**
     * Blank/whitespace-only means no regex filter. Nonblank regexes are kept
     * verbatim: leading/trailing whitespace is significant to the engine.
     */
    fun parseOptionalRegex(text: String): String? = if (text.isBlank()) null else text

    fun parseSize(text: String, unit: SizeUnit): SizeParse {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return SizeParse(null, null)
        if (!SIZE_NUMBER.matches(trimmed)) {
            return SizeParse(null, "Enter a number (for example 10 or 1.5)")
        }
        val number = try {
            trimmed.toBigDecimal()
        } catch (_: NumberFormatException) {
            return SizeParse(null, "Enter a number (for example 10 or 1.5)")
        }
        if (number.signum() < 0) return SizeParse(null, "Size must not be negative")
        val bytes = try {
            number.multiply(BigDecimal.valueOf(unit.multiplier)).toBigIntegerExact()
        } catch (_: ArithmeticException) {
            return SizeParse(null, "Size must work out to a whole number of bytes")
        }
        if (bytes > BigInteger.valueOf(Long.MAX_VALUE)) {
            return SizeParse(null, "Size is too large")
        }
        return SizeParse(bytes.toLong(), null)
    }

    /** Chooses a readable unit that round-trips the stored byte value losslessly. */
    fun formatSizeParts(bytes: Long?): Pair<String, SizeUnit> {
        if (bytes == null) return "" to SizeUnit.MB
        if (bytes < 0) return bytes.toString() to SizeUnit.BYTES
        if (bytes == 0L) return "0" to SizeUnit.BYTES
        for (unit in listOf(SizeUnit.GB, SizeUnit.MB, SizeUnit.KB)) {
            if (bytes % unit.multiplier == 0L) {
                return (bytes / unit.multiplier).toString() to unit
            }
        }
        return bytes.toString() to SizeUnit.BYTES
    }

    fun formatDate(epochMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochMs == null) return ""
        return DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate())
    }

    fun parseDateStart(text: String, zone: ZoneId = ZoneId.systemDefault()): DateParse =
        parseLocalDate(text, zone) { date ->
            date.atStartOfDay(zone).toInstant().toEpochMilli()
        }

    fun parseDateEnd(text: String, zone: ZoneId = ZoneId.systemDefault()): DateParse =
        parseLocalDate(text, zone) { date ->
            date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        }

    private fun parseLocalDate(
        text: String,
        zone: ZoneId,
        toEpochMs: (LocalDate) -> Long,
    ): DateParse {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return DateParse(null, null)
        val date = try {
            LocalDate.parse(trimmed, DATE_FORMATTER)
        } catch (_: java.time.DateTimeException) {
            return DateParse(null, "Use yyyy-MM-dd (for example 2026-12-31)")
        }
        if (date.year !in MIN_SUPPORTED_YEAR..MAX_SUPPORTED_YEAR) {
            return DateParse(null, "Use yyyy-MM-dd with a year between $MIN_SUPPORTED_YEAR and $MAX_SUPPORTED_YEAR")
        }
        return try {
            val epochMs = toEpochMs(date)
            if (epochMs < 0L) {
                // FileFilter rejects negative epochs; enforce the same bound
                // here (e.g. 1970-01-01 local midnight in UTC+ zones).
                DateParse(null, "Date must be on or after 1970-01-01 (UTC)")
            } else {
                DateParse(epochMs, null)
            }
        } catch (_: java.time.DateTimeException) {
            DateParse(null, "Date is out of range (use yyyy-MM-dd between $MIN_SUPPORTED_YEAR and $MAX_SUPPORTED_YEAR)")
        } catch (_: ArithmeticException) {
            DateParse(null, "Date is out of range (use yyyy-MM-dd between $MIN_SUPPORTED_YEAR and $MAX_SUPPORTED_YEAR)")
        }
    }

    /**
     * Form state for all advanced filter fields. Data-class equality makes it a
     * complete dirty-detection snapshot (every advanced field is included).
     */
    data class AdvancedFilterDraft(
        val includePatternsText: String = "",
        val excludePatternsText: String = "",
        val includeRegex: String = "",
        val excludeRegex: String = "",
        val minSizeText: String = "",
        val minSizeUnit: SizeUnit = SizeUnit.MB,
        val maxSizeText: String = "",
        val maxSizeUnit: SizeUnit = SizeUnit.MB,
        val modifiedAfterText: String = "",
        val modifiedBeforeText: String = "",
        /**
         * Date text formatted from the stored rule when this draft was created,
         * plus the original stored epochs. When the date text is unchanged,
         * buildFilter preserves the stored epoch losslessly (including
         * non-midnight/end-of-day values and regardless of timezone changes).
         */
        val initialModifiedAfterText: String = "",
        val initialModifiedBeforeText: String = "",
        val storedModifiedAfterEpochMs: Long? = null,
        val storedModifiedBeforeEpochMs: Long? = null,
    ) {
        /** Count of configured advanced-filter inputs (for the collapsed header). */
        fun configuredCount(): Int = listOf(
            includePatternsText.isNotBlank(),
            excludePatternsText.isNotBlank(),
            includeRegex.isNotBlank(),
            excludeRegex.isNotBlank(),
            minSizeText.isNotBlank(),
            maxSizeText.isNotBlank(),
            modifiedAfterText.isNotBlank(),
            modifiedBeforeText.isNotBlank(),
        ).count { it }

        /** True when any size or modified-date bound input has text. */
        fun hasMetadataInputs(): Boolean =
            minSizeText.isNotBlank() || maxSizeText.isNotBlank() ||
                modifiedAfterText.isNotBlank() || modifiedBeforeText.isNotBlank()

        /**
         * Maps every field to a [FileFilter] and returns parse/validation
         * errors. Invalid input never silently becomes a filter value.
         */
        fun buildFilter(
            includeExtensions: List<String>,
            excludeExtensions: List<String>,
            zone: ZoneId = ZoneId.systemDefault(),
        ): FilterBuild {
            val errors = mutableListOf<String>()
            val minSize = parseSize(minSizeText, minSizeUnit)
            minSize.error?.let { errors += "Minimum file size: $it" }
            val maxSize = parseSize(maxSizeText, maxSizeUnit)
            maxSize.error?.let { errors += "Maximum file size: $it" }
            val after = resolveDate(
                text = modifiedAfterText,
                initialText = initialModifiedAfterText,
                storedEpochMs = storedModifiedAfterEpochMs,
                parse = { parseDateStart(it, zone) },
            )
            after.error?.let { errors += "Modified-after time: $it" }
            val before = resolveDate(
                text = modifiedBeforeText,
                initialText = initialModifiedBeforeText,
                storedEpochMs = storedModifiedBeforeEpochMs,
                parse = { parseDateEnd(it, zone) },
            )
            before.error?.let { errors += "Modified-before time: $it" }

            val filter = FileFilter(
                includeExtensions = includeExtensions,
                excludeExtensions = excludeExtensions,
                includePatterns = parsePatternLines(includePatternsText),
                excludePatterns = parsePatternLines(excludePatternsText),
                includeRegex = parseOptionalRegex(includeRegex),
                excludeRegex = parseOptionalRegex(excludeRegex),
                minFileSizeBytes = minSize.bytes,
                maxFileSizeBytes = maxSize.bytes,
                modifiedAfterEpochMs = after.epochMs,
                modifiedBeforeEpochMs = before.epochMs,
            )
            if (errors.isEmpty()) {
                errors += filter.validate()
            } else {
                // Still surface filter-level problems (e.g. invalid regex)
                // alongside field parse errors, without duplicating parse ones.
                errors += filter.validate().filterNot { validationError ->
                    validationError.startsWith("Minimum file size") && minSize.error != null ||
                        validationError.startsWith("Maximum file size") && maxSize.error != null ||
                        validationError.startsWith("Modified-after time") && after.error != null ||
                        validationError.startsWith("Modified-before time") && before.error != null
                }
            }
            return FilterBuild(filter, errors.distinct())
        }

        private fun resolveDate(
            text: String,
            initialText: String,
            storedEpochMs: Long?,
            parse: (String) -> DateParse,
        ): DateParse =
            if (storedEpochMs != null && text == initialText) {
                DateParse(storedEpochMs, null)
            } else {
                parse(text)
            }

        companion object {
            fun fromRule(
                rule: FolderRule?,
                zone: ZoneId = ZoneId.systemDefault(),
            ): AdvancedFilterDraft {
                if (rule == null) return AdvancedFilterDraft()
                val min = formatSizeParts(rule.minFileSizeBytes)
                val max = formatSizeParts(rule.maxFileSizeBytes)
                val afterText = formatDate(rule.modifiedAfterEpochMs, zone)
                val beforeText = formatDate(rule.modifiedBeforeEpochMs, zone)
                return AdvancedFilterDraft(
                    includePatternsText = formatPatternLines(rule.includePatterns),
                    excludePatternsText = formatPatternLines(rule.excludePatterns),
                    includeRegex = rule.includeRegex ?: "",
                    excludeRegex = rule.excludeRegex ?: "",
                    minSizeText = min.first,
                    minSizeUnit = min.second,
                    maxSizeText = max.first,
                    maxSizeUnit = max.second,
                    modifiedAfterText = afterText,
                    modifiedBeforeText = beforeText,
                    initialModifiedAfterText = afterText,
                    initialModifiedBeforeText = beforeText,
                    storedModifiedAfterEpochMs = rule.modifiedAfterEpochMs,
                    storedModifiedBeforeEpochMs = rule.modifiedBeforeEpochMs,
                )
            }
        }
    }

    /** Concise summary used in conditions/review/inspector text. */
    fun summary(filter: FileFilter, zone: ZoneId = ZoneId.systemDefault()): String? {
        val parts = mutableListOf<String>()
        if (filter.includePatterns.isNotEmpty()) {
            parts += "include globs: ${patternPreview(filter.includePatterns)}"
        }
        if (filter.excludePatterns.isNotEmpty()) {
            parts += "exclude globs: ${patternPreview(filter.excludePatterns)}"
        }
        if (filter.includeRegex != null) parts += "include regex: ${filter.includeRegex}"
        if (filter.excludeRegex != null) parts += "exclude regex: ${filter.excludeRegex}"
        val min = filter.minFileSizeBytes
        val max = filter.maxFileSizeBytes
        if (min != null || max != null) {
            parts += when {
                min != null && max != null ->
                    "size ${SyncPresentation.formatBytes(min)}–${SyncPresentation.formatBytes(max)}"
                min != null -> "size ≥ ${SyncPresentation.formatBytes(min)}"
                else -> "size ≤ ${SyncPresentation.formatBytes(max!!)}"
            }
        }
        val after = filter.modifiedAfterEpochMs
        val before = filter.modifiedBeforeEpochMs
        if (after != null || before != null) {
            val from = after?.let { formatDate(it, zone) } ?: "any"
            val to = before?.let { formatDate(it, zone) } ?: "any"
            parts += "modified $from–$to"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun patternPreview(patterns: List<String>): String {
        val shown = patterns.take(2).joinToString(", ")
        return if (patterns.size > 2) "$shown +${patterns.size - 2}" else shown
    }

    /** Short chip summary for folder cards (null when no advanced filter). */
    fun chipSummary(filter: FileFilter): String? {
        val parts = mutableListOf<String>()
        val globs = filter.includePatterns.size + filter.excludePatterns.size
        if (globs > 0) parts += "$globs glob${if (globs == 1) "" else "s"}"
        val regexes = listOfNotNull(filter.includeRegex, filter.excludeRegex).size
        if (regexes > 0) parts += "$regexes regex"
        if (filter.minFileSizeBytes != null || filter.maxFileSizeBytes != null) parts += "size"
        if (filter.modifiedAfterEpochMs != null || filter.modifiedBeforeEpochMs != null) parts += "dates"
        return parts.takeIf { it.isNotEmpty() }?.let { "Custom filters: ${it.joinToString(", ")}" }
    }

    /**
     * Explains whether a sample file would be included. Uses the same shared
     * [FileFilter] path/metadata checks as the sync engine so tester results
     * cannot drift. The sample path is only normalized by stripping leading
     * `/` (whitespace/newlines are significant). A null size/mtime means
     * unknown metadata. For encrypted rules the sample values represent
     * local plaintext metadata, matching the engine's local-only metadata
     * semantics ([FileFilter.matchesMetadataForSides]).
     */
    fun evaluateFilter(
        filter: FileFilter,
        relativePath: String,
        sizeBytes: Long? = null,
        lastModifiedMs: Long? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        encrypted: Boolean = false,
    ): FilterTestResult {
        val validation = filter.validate()
        if (validation.isNotEmpty()) {
            return FilterTestResult(false, "Invalid filter: ${validation.first()}")
        }
        val path = FileFilter.normalizeRelativePath(relativePath)
        if (path.isEmpty()) {
            return FilterTestResult(false, "Enter a sample path relative to the folder")
        }
        if (!filter.matchesPath(path)) {
            return FilterTestResult(false, pathExclusionReason(filter, path))
        }

        val size = sizeBytes ?: -1L
        val mtime = lastModifiedMs ?: 0L
        val metadataIncluded = filter.matchesMetadataForSides(
            encrypted = encrypted,
            hasLocal = true,
            localSizeBytes = size,
            localModifiedMs = mtime,
            hasRemote = false,
            remoteSizeBytes = -1L,
            remoteModifiedMs = 0L,
        )
        if (!metadataIncluded) {
            return FilterTestResult(
                false,
                metadataExclusionReason(filter, size, mtime, zone)
                    ?: "Excluded by metadata: sample metadata fails active limits",
            )
        }
        // Single-side full match agrees with the engine for a local-only file
        // (unencrypted) and with local plaintext metadata for encrypted rules.
        if (!filter.matches(path, size, mtime)) {
            return FilterTestResult(false, "Excluded by filter")
        }

        if (!filter.hasAnyActiveCriteria()) {
            return FilterTestResult(true, "No filters configured (include list empty) — all files match")
        }
        val hasInclude = filter.includeExtensions.isNotEmpty() ||
            filter.includePatterns.isNotEmpty() || filter.includeRegex != null
        if (!hasInclude) {
            return FilterTestResult(true, "No include filters configured — file passed active excludes/limits")
        }
        return FilterTestResult(true, "Matches all active filters")
    }

    private fun pathExclusionReason(filter: FileFilter, path: String): String {
        if (!ExtensionFilter.matches(path, filter.includeExtensions, filter.excludeExtensions)) {
            val ext = ExtensionFilter.extensionOf(path)
            val excludedExt = ext.isNotEmpty() && filter.excludeExtensions.any {
                ExtensionFilter.normalizeExtension(it) == ext
            }
            return when {
                excludedExt -> "Excluded by extension: .$ext is excluded"
                ext.isEmpty() -> "Excluded by extension: file has no extension and include types are set"
                else -> "Excluded by extension: .$ext is not in the include types"
            }
        }
        if (filter.includePatterns.isNotEmpty() &&
            !FileFilter(includePatterns = filter.includePatterns).matchesPath(path)
        ) {
            return "Excluded by glob: no include pattern matches"
        }
        if (filter.excludePatterns.isNotEmpty() &&
            !FileFilter(excludePatterns = filter.excludePatterns).matchesPath(path)
        ) {
            return "Excluded by glob: matches an exclude pattern"
        }
        if (filter.includeRegex != null &&
            !FileFilter(includeRegex = filter.includeRegex).matchesPath(path)
        ) {
            return "Excluded by regex: include regex does not match"
        }
        if (filter.excludeRegex != null &&
            !FileFilter(excludeRegex = filter.excludeRegex).matchesPath(path)
        ) {
            return "Excluded by regex: matches the exclude regex"
        }
        return "Excluded by path filter"
    }

    private fun metadataExclusionReason(
        filter: FileFilter,
        size: Long,
        mtime: Long,
        zone: ZoneId,
    ): String? {
        val minSize = filter.minFileSizeBytes
        val maxSize = filter.maxFileSizeBytes
        if (minSize != null || maxSize != null) {
            val sizeOk = FileFilter(
                minFileSizeBytes = minSize,
                maxFileSizeBytes = maxSize,
            ).matchesMetadata(size, Long.MAX_VALUE)
            if (!sizeOk) {
                if (size < 0) return "Excluded by size: sample size is unknown"
                if (minSize != null && size < minSize) {
                    return "Excluded by size: ${SyncPresentation.formatBytes(size)} is below minimum " +
                        SyncPresentation.formatBytes(minSize)
                }
                if (maxSize != null && size > maxSize) {
                    return "Excluded by size: ${SyncPresentation.formatBytes(size)} is above maximum " +
                        SyncPresentation.formatBytes(maxSize)
                }
                return "Excluded by size: sample size fails active limits"
            }
        }
        val after = filter.modifiedAfterEpochMs
        val before = filter.modifiedBeforeEpochMs
        if (after != null || before != null) {
            val dateOk = FileFilter(
                modifiedAfterEpochMs = after,
                modifiedBeforeEpochMs = before,
            ).matchesMetadata(0L, mtime)
            if (!dateOk) {
                if (mtime <= 0L) return "Excluded by date: sample modified date is unknown"
                if (after != null && mtime < after) {
                    return "Excluded by date: before ${formatDate(after, zone)}"
                }
                if (before != null && mtime > before) {
                    return "Excluded by date: after ${formatDate(before, zone)}"
                }
                return "Excluded by date: sample date fails active limits"
            }
        }
        return null
    }

    private fun FileFilter.hasAnyActiveCriteria(): Boolean =
        includeExtensions.isNotEmpty() || excludeExtensions.isNotEmpty() ||
            includePatterns.isNotEmpty() || excludePatterns.isNotEmpty() ||
            includeRegex != null || excludeRegex != null || hasMetadataFilter

    const val MIN_SUPPORTED_YEAR = 1970
    const val MAX_SUPPORTED_YEAR = 9999

    private val SIZE_NUMBER = Regex("""^[+-]?(\d+(\.\d*)?|\.\d+)$""")
    private val DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
}
