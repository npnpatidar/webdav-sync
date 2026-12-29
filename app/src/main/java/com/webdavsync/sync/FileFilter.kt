package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Pure, JVM-testable rule filter (RULE-01 advanced filters + RULE-04 subpath
 * filters) independent from [FolderRule].
 *
 * Semantics:
 * - All filters are ANDed across categories; include lists are ORed; excludes
 *   always win.
 * - Logical relative paths use `/` separators, are relative to the rule root
 *   and have any leading `/` stripped before matching. Matching is
 *   case-sensitive.
 * - Glob patterns: `*` and `?` match within one path segment (no `/`), `**`
 *   crosses `/`, and a `**` followed by `/` matches zero or more directories
 *   (so `**` + `/` + `*.log` also matches a root-level `a.log`). Regex
 *   metacharacters are escaped. Patterns without `/` match the basename at
 *   any depth (`*.tmp` matches `a/b.tmp`); patterns containing `/` match the
 *   full relative path (`docs/` + `**`). Outer whitespace and leading slashes
 *   are trimmed.
 * - Regexes use Java [Pattern] whole-path `matches()` semantics against the
 *   full normalized relative path. Pattern/regex length is capped at
 *   [MAX_REGEX_LENGTH] (256) chars and glob list count at [MAX_PATTERN_COUNT]
 *   (100) per list; malformed/oversized filters fail validation and fail
 *   closed (match nothing) if ever evaluated without validation.
 * - Size bounds are inclusive bytes; date bounds are inclusive epoch millis.
 *   An unknown size (`< 0`) fails any active size bound, and an unknown mtime
 *   (`<= 0`) fails any active date bound. Metadata is evaluated per side on
 *   that side's own values; for encrypted rules the remote size is the
 *   on-wire ciphertext size (callers evaluating both sides require both to
 *   pass).
 */
data class FileFilter(
    val includeExtensions: List<String> = emptyList(),
    val excludeExtensions: List<String> = emptyList(),
    val includePatterns: List<String> = emptyList(),
    val excludePatterns: List<String> = emptyList(),
    val includeRegex: String? = null,
    val excludeRegex: String? = null,
    val minFileSizeBytes: Long? = null,
    val maxFileSizeBytes: Long? = null,
    val modifiedAfterEpochMs: Long? = null,
    val modifiedBeforeEpochMs: Long? = null,
) {
    private data class CompiledGlob(val pattern: Pattern, val basenameOnly: Boolean) {
        fun matches(path: String): Boolean {
            val target = if (basenameOnly) path.substringAfterLast('/') else path
            return pattern.matcher(target).matches()
        }
    }

    private data class GlobState(val patterns: List<CompiledGlob>, val error: String?)

    private data class RegexState(val pattern: Pattern?, val error: String?)

    private val includeGlobState: GlobState by lazy { compileGlobs(includePatterns, "Include patterns") }
    private val excludeGlobState: GlobState by lazy { compileGlobs(excludePatterns, "Exclude patterns") }
    private val includeRegexState: RegexState by lazy { compileRegex(includeRegex, "Include regex") }
    private val excludeRegexState: RegexState by lazy { compileRegex(excludeRegex, "Exclude regex") }

    /** Validation errors (empty when the filter is valid and safe to apply). */
    fun validate(): List<String> = buildList {
        includeGlobState.error?.let(::add)
        excludeGlobState.error?.let(::add)
        includeRegexState.error?.let(::add)
        excludeRegexState.error?.let(::add)
        val minSize = minFileSizeBytes
        val maxSize = maxFileSizeBytes
        if (minSize != null && minSize < 0) add("Minimum file size must not be negative")
        if (maxSize != null && maxSize < 0) add("Maximum file size must not be negative")
        if (minSize != null && maxSize != null && minSize > maxSize) {
            add("Minimum file size must not be greater than maximum file size")
        }
        val after = modifiedAfterEpochMs
        val before = modifiedBeforeEpochMs
        if (after != null && after < 0) add("Modified-after time must not be negative")
        if (before != null && before < 0) add("Modified-before time must not be negative")
        if (after != null && before != null && after > before) {
            add("Modified-after time must not be later than modified-before time")
        }
    }

    /** True when any size or modified-time bound is configured. */
    val hasMetadataFilter: Boolean
        get() = minFileSizeBytes != null || maxFileSizeBytes != null ||
            modifiedAfterEpochMs != null || modifiedBeforeEpochMs != null

    /**
     * Path-only part of the filter (extension lists, globs, regexes). Invalid
     * patterns fail closed. Metadata bounds are checked by [matchesMetadata].
     */
    fun matchesPath(relativePath: String): Boolean {
        val path = normalizeRelativePath(relativePath)
        if (!ExtensionFilter.matches(path, includeExtensions, excludeExtensions)) return false
        if (includePatterns.isNotEmpty()) {
            val state = includeGlobState
            if (state.error != null) return false
            if (state.patterns.none { it.matches(path) }) return false
        }
        if (excludePatterns.isNotEmpty()) {
            val state = excludeGlobState
            if (state.error != null) return false
            if (state.patterns.any { it.matches(path) }) return false
        }
        if (includeRegex != null) {
            val pattern = includeRegexState.pattern ?: return false
            if (!pattern.matcher(path).matches()) return false
        }
        if (excludeRegex != null) {
            val pattern = excludeRegexState.pattern ?: return false
            if (pattern.matcher(path).matches()) return false
        }
        return true
    }

    /**
     * Metadata-only part of the filter for one side. Unknown size (`< 0`) or
     * mtime (`<= 0`) is excluded whenever a corresponding bound is active.
     * Inclusive bounds; invalid bounds fail closed.
     */
    fun matchesMetadata(sizeBytes: Long, lastModifiedMs: Long): Boolean {
        val minSize = minFileSizeBytes
        val maxSize = maxFileSizeBytes
        if (minSize != null || maxSize != null) {
            if (minSize != null && minSize < 0) return false
            if (maxSize != null && maxSize < 0) return false
            if (minSize != null && maxSize != null && minSize > maxSize) return false
            if (sizeBytes < 0) return false
            if (minSize != null && sizeBytes < minSize) return false
            if (maxSize != null && sizeBytes > maxSize) return false
        }
        val after = modifiedAfterEpochMs
        val before = modifiedBeforeEpochMs
        if (after != null || before != null) {
            if (after != null && after < 0) return false
            if (before != null && before < 0) return false
            if (after != null && before != null && after > before) return false
            if (lastModifiedMs <= 0) return false
            if (after != null && lastModifiedMs < after) return false
            if (before != null && lastModifiedMs > before) return false
        }
        return true
    }

    /** Full single-side match (path + metadata). */
    fun matches(relativePath: String, sizeBytes: Long = -1L, lastModifiedMs: Long = 0L): Boolean =
        matchesPath(relativePath) && matchesMetadata(sizeBytes, lastModifiedMs)

    companion object {
        const val MAX_PATTERN_LENGTH = 256
        const val MAX_PATTERN_COUNT = 100
        const val MAX_REGEX_LENGTH = 256

        fun fromRule(rule: FolderRule): FileFilter = FileFilter(
            includeExtensions = rule.includeExtensions,
            excludeExtensions = rule.excludeExtensions,
            includePatterns = rule.includePatterns,
            excludePatterns = rule.excludePatterns,
            includeRegex = rule.includeRegex,
            excludeRegex = rule.excludeRegex,
            minFileSizeBytes = rule.minFileSizeBytes,
            maxFileSizeBytes = rule.maxFileSizeBytes,
            modifiedAfterEpochMs = rule.modifiedAfterEpochMs,
            modifiedBeforeEpochMs = rule.modifiedBeforeEpochMs,
        )

        /** Leading `/` characters are insignificant for logical relative paths. */
        fun normalizeRelativePath(relativePath: String): String = relativePath.trimStart('/')

        /** Trim outer whitespace and leading slashes; blank patterns are invalid (null). */
        fun normalizePattern(raw: String): String? =
            raw.trim().trimStart('/').takeIf { it.isNotEmpty() }

        /** Compiles a glob pattern to an anchored Java regex source (glob semantics above). */
        fun globToRegex(pattern: String): String {
            val normalized = normalizePattern(pattern) ?: ""
            val out = StringBuilder("^")
            var i = 0
            while (i < normalized.length) {
                when {
                    normalized.startsWith("**/", i) -> {
                        out.append("(?:.*/)?")
                        i += 3
                    }
                    normalized.startsWith("**", i) -> {
                        out.append(".*")
                        i += 2
                    }
                    normalized[i] == '*' -> {
                        out.append("[^/]*")
                        i++
                    }
                    normalized[i] == '?' -> {
                        out.append("[^/]")
                        i++
                    }
                    else -> {
                        out.append(escapeRegexChar(normalized[i]))
                        i++
                    }
                }
            }
            out.append('$')
            return out.toString()
        }

        private fun escapeRegexChar(c: Char): String = when (c) {
            '.', '\\', '+', '*', '?', '^', '$', '(', ')', '[', ']', '{', '}', '|' -> "\\$c"
            else -> c.toString()
        }

        private fun compileGlobs(rawPatterns: List<String>, label: String): GlobState {
            if (rawPatterns.size > MAX_PATTERN_COUNT) {
                return GlobState(emptyList(), "$label: at most $MAX_PATTERN_COUNT patterns allowed")
            }
            val compiled = ArrayList<CompiledGlob>(rawPatterns.size)
            for ((index, raw) in rawPatterns.withIndex()) {
                val n = index + 1
                if (raw.length > MAX_PATTERN_LENGTH) {
                    return GlobState(
                        emptyList(),
                        "$label #$n is too long (max $MAX_PATTERN_LENGTH characters)",
                    )
                }
                val normalized = normalizePattern(raw)
                    ?: return GlobState(emptyList(), "$label #$n must not be blank")
                val pattern = try {
                    Pattern.compile(globToRegex(normalized))
                } catch (_: PatternSyntaxException) {
                    return GlobState(emptyList(), "$label #$n is not a valid pattern")
                }
                compiled += CompiledGlob(pattern, basenameOnly = '/' !in normalized)
            }
            return GlobState(compiled, null)
        }

        private fun compileRegex(raw: String?, label: String): RegexState {
            if (raw == null) return RegexState(null, null)
            if (raw.isBlank()) return RegexState(null, "$label must not be blank")
            if (raw.length > MAX_REGEX_LENGTH) {
                return RegexState(null, "$label is too long (max $MAX_REGEX_LENGTH characters)")
            }
            return try {
                RegexState(Pattern.compile(raw), null)
            } catch (e: PatternSyntaxException) {
                RegexState(null, "$label is invalid: ${e.description ?: "syntax error"}")
            }
        }
    }
}
