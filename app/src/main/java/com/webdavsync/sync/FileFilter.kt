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
 *   crosses `/` (including newlines/control characters), and a `**` followed
 *   by `/` matches zero or more directories (so `**` + `/` + `*.log` also
 *   matches a root-level `a.log`). Consecutive stars collapse: a run of two
 *   or more stars has `**` semantics (`a***b` behaves like `a**b`), while a
 *   single star stays within one segment. Regex metacharacters are escaped.
 *   Patterns without `/` match the basename at any depth (`*.tmp` matches
 *   `a/b.tmp`); patterns containing `/` match the full relative path
 *   (`docs/` + `**`). Only leading slashes are stripped from a pattern;
 *   leading/trailing whitespace is significant (` secret.txt` matches a file
 *   whose name starts with a space). Blank/whitespace-only patterns are
 *   invalid.
 * - Regexes use Java [Pattern] whole-path `matches()` semantics against the
 *   full normalized relative path with [Pattern.DOTALL] (`.*` also matches
 *   newlines and control characters). Pattern/regex length is capped at
 *   [MAX_REGEX_LENGTH] (256) chars and glob list count at [MAX_PATTERN_COUNT]
 *   (100) per list; malformed/oversized filters fail validation and fail
 *   closed (match nothing) if ever evaluated without validation.
 * - Glob and regex matching is step-bounded via a deterministic character
 *   access budget ([MAX_MATCH_STEPS]) so catastrophic backtracking (ReDoS)
 *   cannot hang a sync. Limits fail closed: an include matcher that exceeds
 *   the budget does not match, and an exclude matcher that exceeds the budget
 *   is treated as excluded.
 * - Size bounds are inclusive bytes; date bounds are inclusive epoch millis.
 *   An unknown size (`< 0`) fails any active size bound, and an unknown mtime
 *   (`<= 0`) fails any active date bound. For unencrypted rules metadata is
 *   evaluated per present side on that side's own values (local plaintext /
 *   remote plaintext) and both sides must pass. For encrypted rules the
 *   remote size is ciphertext and the remote mtime is server upload time, so
 *   metadata ([matchesMetadataForSides]) is evaluated against LOCAL metadata
 *   only when a local copy exists; remote-only paths skip metadata bounds
 *   until downloaded; a local copy failing bounds hides the path on both
 *   sides without deleting anything.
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
        fun matches(path: String, onLimit: Boolean): Boolean {
            val target = if (basenameOnly) path.substringAfterLast('/') else path
            return boundedMatch(pattern, target, onLimit)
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
     * patterns fail closed. Metadata bounds are checked by [matchesMetadata]
     * and [matchesMetadataForSides].
     */
    fun matchesPath(relativePath: String): Boolean {
        val path = normalizeRelativePath(relativePath)
        if (!ExtensionFilter.matches(path, includeExtensions, excludeExtensions)) return false
        if (includePatterns.isNotEmpty()) {
            val state = includeGlobState
            if (state.error != null) return false
            if (state.patterns.none { it.matches(path, onLimit = false) }) return false
        }
        if (excludePatterns.isNotEmpty()) {
            val state = excludeGlobState
            if (state.error != null) return false
            if (state.patterns.any { it.matches(path, onLimit = true) }) return false
        }
        if (includeRegex != null) {
            val pattern = includeRegexState.pattern ?: return false
            if (!boundedMatch(pattern, path, onLimit = false)) return false
        }
        if (excludeRegex != null) {
            val pattern = excludeRegexState.pattern ?: return false
            if (boundedMatch(pattern, path, onLimit = true)) return false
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

    /**
     * Evaluates metadata bounds across the sides where a path exists.
     *
     * - Unencrypted: symmetric — every present side (local or remote) must
     *   pass [matchesMetadata] on its own metadata.
     * - Encrypted: remote wire size is ciphertext and remote mtime is server
     *   upload time, so only LOCAL metadata is meaningful. When a local copy
     *   exists it alone governs; a local copy failing bounds returns false
     *   (hidden on both sides). A remote-only path (no local copy) skips
     *   metadata bounds and returns true until downloaded, after which local
     *   metadata governs on subsequent runs.
     */
    fun matchesMetadataForSides(
        encrypted: Boolean,
        hasLocal: Boolean,
        localSizeBytes: Long,
        localModifiedMs: Long,
        hasRemote: Boolean,
        remoteSizeBytes: Long,
        remoteModifiedMs: Long,
    ): Boolean {
        if (!hasMetadataFilter) return true
        if (encrypted) {
            return !hasLocal || matchesMetadata(localSizeBytes, localModifiedMs)
        }
        if (hasLocal && !matchesMetadata(localSizeBytes, localModifiedMs)) return false
        if (hasRemote && !matchesMetadata(remoteSizeBytes, remoteModifiedMs)) return false
        return true
    }

    /** Full single-side match (path + metadata). */
    fun matches(relativePath: String, sizeBytes: Long = -1L, lastModifiedMs: Long = 0L): Boolean =
        matchesPath(relativePath) && matchesMetadata(sizeBytes, lastModifiedMs)

    companion object {
        const val MAX_PATTERN_LENGTH = 256
        const val MAX_PATTERN_COUNT = 100
        const val MAX_REGEX_LENGTH = 256

        /**
         * Deterministic character-access budget for a single glob/regex match.
         * Normal matching over long paths uses far fewer accesses; pathological
         * backtracking exhausts the budget and fails closed.
         */
        const val MAX_MATCH_STEPS = 100_000

        private class MatchBudgetExceeded : RuntimeException(null, null, false, false)

        private class MatchBudget(var remaining: Int)

        private class BoundedCharSequence(
            private val delegate: CharSequence,
            private val budget: MatchBudget,
        ) : CharSequence {
            override val length: Int get() = delegate.length
            override fun get(index: Int): Char {
                if (budget.remaining <= 0) throw MatchBudgetExceeded()
                budget.remaining--
                return delegate[index]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                BoundedCharSequence(delegate.subSequence(startIndex, endIndex), budget)

            override fun toString(): String = delegate.toString()
        }

        private fun boundedMatch(pattern: Pattern, target: String, onLimit: Boolean): Boolean {
            val budget = MatchBudget(MAX_MATCH_STEPS)
            return try {
                pattern.matcher(BoundedCharSequence(target, budget)).matches()
            } catch (_: MatchBudgetExceeded) {
                onLimit
            } catch (_: StackOverflowError) {
                onLimit
            }
        }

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

        /**
         * Strips leading slashes only; all other whitespace is significant.
         * Blank/whitespace-only patterns are invalid (null).
         */
        fun normalizePattern(raw: String): String? {
            if (raw.isBlank()) return null
            val stripped = raw.trimStart('/')
            return stripped.takeIf { it.isNotBlank() }
        }

        /** Compiles a glob pattern to an anchored Java regex source (glob semantics above). */
        fun globToRegex(pattern: String): String {
            val normalized = normalizePattern(pattern) ?: ""
            val out = StringBuilder("^")
            var i = 0
            while (i < normalized.length) {
                when {
                    normalized[i] == '*' -> {
                        var end = i
                        while (end < normalized.length && normalized[end] == '*') end++
                        val starCount = end - i
                        val followedBySlash = end < normalized.length && normalized[end] == '/'
                        if (starCount >= 2) {
                            if (followedBySlash) {
                                out.append("(?s:.*/)?")
                                i = end + 1
                            } else {
                                out.append("(?s:.*)")
                                i = end
                            }
                        } else {
                            out.append("[^/]*")
                            i = end
                        }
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
                RegexState(Pattern.compile(raw, Pattern.DOTALL), null)
            } catch (e: PatternSyntaxException) {
                RegexState(null, "$label is invalid: ${e.description ?: "syntax error"}")
            }
        }
    }
}
