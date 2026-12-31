package com.webdavsync.sync

/**
 * Pure builders/validators for RFC 4918 §10.4 conditional WebDAV headers:
 * `If` (tagged and no-tag lists with state tokens / entity tags), lock-token
 * values (`<opaquelocktoken:...>`) and the `Lock-Token` header.
 *
 * Everything here rejects control characters (including CR/LF), whitespace
 * where the grammar does not allow it, malformed percent-encoding (RFC 3986
 * §2.1 `pct-encoded = "%" HEXDIG HEXDIG`) and over-long input BEFORE any
 * request is built, so a malformed/attacker-controlled token can never inject
 * headers.
 *
 * DAV-07 integration hook: future lock support should pass
 * [IfHeader.build] to the WebDavClient conditional mutation overloads as
 * `ifHeader` (for example `IfHeader.build(lockUrl, listOf(Condition.lockToken(token)))`)
 * and use [formatLockTokenHeader] for the `Lock-Token` header on UNLOCK.
 */
object DavConditional {
    /** Maximum accepted/generated `If` header value length. */
    const val MAX_IF_HEADER_CHARS = 4096

    /** Maximum lock token / state-token length (including scheme/opaque part). */
    const val MAX_LOCK_TOKEN_CHARS = 1024

    /** Maximum resource tag (coded URL / path) length used in tagged lists. */
    const val MAX_RESOURCE_TAG_CHARS = 2048

    /** Maximum entity-tag length inside `["..."]` conditions. */
    const val MAX_ENTITY_TAG_CHARS = 1024

    /** Maximum conditions inside one parenthesized list. */
    const val MAX_CONDITIONS_PER_LIST = 16

    /** Maximum parenthesized lists in one header / per resource tag. */
    const val MAX_LISTS = 16

    const val LOCK_TOKEN_HEADER = "Lock-Token"

    private val CONTROL = Regex("[\\u0000-\\u001F\\u007F]")
    private val ABSOLUTE_URI = Regex(
        "^[A-Za-z][A-Za-z0-9+.-]*:[A-Za-z0-9._~:/?\\[\\]@!\$&'()*+,;=%-]+$",
    )
    private val PATH_ABSOLUTE = Regex(
        "^/(?!/)[A-Za-z0-9._~:/?\\[\\]@!\$&'()*+,;=%-]*$",
    )

    private fun isHexDigit(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    /** RFC 3986 §2.1: every `%` must be followed by exactly two HEXDIG. */
    private fun hasValidPercentEncoding(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            if (value[i] == '%') {
                if (i + 2 >= value.length) return false
                if (!isHexDigit(value[i + 1]) || !isHexDigit(value[i + 2])) return false
                i += 3
            } else {
                i++
            }
        }
        return true
    }

    enum class ConditionKind { LOCK_TOKEN, ENTITY_TAG }

    /**
     * One `If` condition: either a state/lock token (`<...>`) or an entity-tag
     * (`["..."]` / `[W/"..."]`), optionally prefixed by `Not`.
     */
    data class Condition(
        val kind: ConditionKind,
        val value: String,
        val negated: Boolean = false,
    ) {
        /** Lock/state-token values are bearer secrets; redact them in logs. */
        override fun toString(): String =
            if (kind == ConditionKind.LOCK_TOKEN) {
                "Condition(kind=$kind, value=<redacted>, negated=$negated)"
            } else {
                "Condition(kind=$kind, value=$value, negated=$negated)"
            }

        companion object {
            fun lockToken(token: String, negated: Boolean = false): Condition =
                Condition(ConditionKind.LOCK_TOKEN, token, negated)

            fun entityTag(etag: String, negated: Boolean = false): Condition =
                Condition(ConditionKind.ENTITY_TAG, etag, negated)
        }
    }

    /** A resource tag with one or more condition lists (RFC 4918 tagged-list). */
    data class TaggedConditions(
        val resourceTag: String,
        val conditionLists: List<List<Condition>>,
    )

    /**
     * Builds a validated `If` header with one parenthesized condition list.
     * [resourceTag] null produces an untagged list; otherwise it must be a
     * non-empty absolute URI or path-absolute resource tag (blank/empty tags
     * are rejected) and produces `<resourceTag> (<conditions>)`.
     */
    fun buildIfHeader(resourceTag: String?, conditions: List<Condition>): String =
        buildIfHeaderLists(resourceTag, listOf(conditions))

    /**
     * Builds a validated `If` header with one or more condition lists for a
     * single resource tag (or an untagged list when [resourceTag] is null).
     * Blank/empty resource tags are rejected.
     */
    fun buildIfHeaderLists(resourceTag: String?, conditionLists: List<List<Condition>>): String {
        require(conditionLists.isNotEmpty()) { "If header requires at least one condition list" }
        require(conditionLists.size <= MAX_LISTS) { "If header has too many condition lists" }
        val tag = when {
            resourceTag == null -> null
            resourceTag.isEmpty() -> throw IllegalArgumentException("Resource tag cannot be empty")
            else -> formatResourceTag(resourceTag)
        }
        val lists = conditionLists.joinToString(" ") { formatConditionList(it) }
        val value = if (tag != null) "$tag $lists" else lists
        return validateIfHeader(value)
    }

    /** Builds a validated `If` header from one or more tagged resource groups. */
    fun buildTaggedIfHeader(tagged: List<TaggedConditions>): String {
        require(tagged.isNotEmpty()) { "If header requires at least one tagged list" }
        require(tagged.size <= MAX_LISTS) { "If header has too many tagged lists" }
        val value = tagged.joinToString(" ") { group ->
            val tag = formatResourceTag(group.resourceTag)
            require(group.conditionLists.isNotEmpty()) { "Tagged If list requires conditions" }
            require(group.conditionLists.size <= MAX_LISTS) { "Tagged If list has too many lists" }
            "$tag " + group.conditionLists.joinToString(" ") { formatConditionList(it) }
        }
        return validateIfHeader(value)
    }

    private fun formatConditionList(conditions: List<Condition>): String {
        require(conditions.isNotEmpty()) { "If condition list cannot be empty" }
        require(conditions.size <= MAX_CONDITIONS_PER_LIST) { "If condition list has too many conditions" }
        val formatted = conditions.joinToString(" ") { condition ->
            val prefix = if (condition.negated) "Not " else ""
            when (condition.kind) {
                ConditionKind.LOCK_TOKEN -> prefix + formatLockToken(condition.value)
                ConditionKind.ENTITY_TAG -> prefix + "[" + validateEntityTag(condition.value) + "]"
            }
        }
        return "($formatted)"
    }

    /**
     * Validates and formats an entity-tag (`"..."` or `W/"..."`) for `["..."]`.
     * Opaque content accepts RFC 7232 `etagc` (`!`, `#`..`~`, `0x80`..`0xFF`),
     * so brackets and other visible punctuation are legal while `"`, whitespace,
     * control characters, CR/LF and non-byte Unicode are rejected.
     */
    fun validateEntityTag(value: String): String {
        require(value.isNotEmpty()) { "IF entity-tag cannot be empty" }
        require(value.length <= MAX_ENTITY_TAG_CHARS) { "IF entity-tag is too long" }
        require(!CONTROL.containsMatchIn(value)) { "IF entity-tag contains control characters" }
        val strong = if (value.startsWith("W/")) value.substring(2) else value
        require(strong.length >= 3 && strong.startsWith("\"") && strong.endsWith("\"")) {
            "IF entity-tag must be a quoted strong or W/ weak entity-tag"
        }
        val opaque = strong.substring(1, strong.length - 1)
        for (ch in opaque) {
            val code = ch.code
            val valid = (code in 0x21..0x7E && ch != '"') || code in 0x80..0xFF
            require(valid) {
                "IF entity-tag contains whitespace, control characters or quotes"
            }
        }
        return value
    }

    /**
     * Validates a state/lock token and returns it wrapped in angle brackets
     * (`<opaquelocktoken:...>`). Accepts the token with or without brackets;
     * requires any absolute URI per RFC 4918 Coded-URL (fragments `#` rejected).
     */
    fun formatLockToken(token: String): String {
        val inner = if (token.startsWith("<") || token.endsWith(">")) {
            require(token.length >= 2 && token.startsWith("<") && token.endsWith(">")) {
                "Lock token has mismatched angle brackets"
            }
            token.substring(1, token.length - 1)
        } else {
            token
        }
        validateLockTokenInner(inner)
        return "<$inner>"
    }

    /** Returns the bare lock-token value (without angle brackets) after validation. */
    fun validateLockToken(token: String): String {
        val wrapped = formatLockToken(token)
        return wrapped.substring(1, wrapped.length - 1)
    }

    /** Validates a lock token and returns its `Lock-Token` header value (`<...>`). */
    fun formatLockTokenHeader(token: String): String = formatLockToken(token)

    private fun validateCodedUrl(inner: String, label: String, maxChars: Int) {
        require(inner.isNotEmpty()) { "$label cannot be empty" }
        require(inner.length <= maxChars) { "$label is too long" }
        require(!CONTROL.containsMatchIn(inner)) { "$label contains control characters" }
        require(!inner.any { it.isWhitespace() }) { "$label contains whitespace" }
        require(!inner.contains('<') && !inner.contains('>')) { "$label contains delimiters" }
        require(!inner.contains('#')) { "$label must not contain a fragment (#)" }
        require(ABSOLUTE_URI.matches(inner)) { "$label must be an absolute URI" }
        require(hasValidPercentEncoding(inner)) { "$label contains malformed percent-encoding" }
    }

    private fun validateLockTokenInner(inner: String) {
        validateCodedUrl(inner, "Lock token", MAX_LOCK_TOKEN_CHARS)
    }

    private fun validateResourceTagInner(inner: String) {
        require(inner.isNotEmpty()) { "Resource tag cannot be empty" }
        require(inner.length <= MAX_RESOURCE_TAG_CHARS) { "Resource tag is too long" }
        require(!CONTROL.containsMatchIn(inner)) { "Resource tag contains control characters" }
        require(!inner.any { it.isWhitespace() }) { "Resource tag contains whitespace" }
        require(!inner.contains('<') && !inner.contains('>')) { "Resource tag contains delimiters" }
        require(!inner.contains('#')) { "Resource tag must not contain a fragment (#)" }
        require(PATH_ABSOLUTE.matches(inner) || ABSOLUTE_URI.matches(inner)) {
            "Resource tag must be an absolute URI or path-absolute"
        }
        require(hasValidPercentEncoding(inner)) {
            "Resource tag contains malformed percent-encoding"
        }
    }

    /** Formats a resource tag as `<...>`; accepts a path-absolute or absolute URI. */
    fun formatResourceTag(tag: String): String {
        val inner = if (tag.startsWith("<") || tag.endsWith(">")) {
            require(tag.length >= 2 && tag.startsWith("<") && tag.endsWith(">")) {
                "Resource tag has mismatched angle brackets"
            }
            tag.substring(1, tag.length - 1)
        } else {
            tag
        }
        validateResourceTagInner(inner)
        return "<$inner>"
    }

    /**
     * Strictly validates a complete `If` header (tagged OR untagged form; the
     * two forms cannot be mixed) and returns it unchanged. Throws
     * [IllegalArgumentException] for malformed/overlong/unsafe values.
     */
    fun validateIfHeader(value: String): String {
        require(value.isNotEmpty()) { "If header cannot be empty" }
        require(value.length <= MAX_IF_HEADER_CHARS) { "If header is too long" }
        require(!CONTROL.containsMatchIn(value)) { "If header contains control characters" }
        require(value == value.trim()) { "If header has leading or trailing whitespace" }
        val tagged = value.startsWith("<")
        var i = 0
        var listsSeen = 0

        fun skipSpaces() {
            while (i < value.length && value[i] == ' ') i++
        }

        fun readAngleContent(kind: String): String {
            require(i < value.length && value[i] == '<') { "Expected <$kind>" }
            val end = value.indexOf('>', i + 1)
            require(end > i + 1) { "Unterminated $kind" }
            val inner = value.substring(i + 1, end)
            require('<' !in inner) { "Invalid nested delimiter in $kind" }
            i = end + 1
            return inner
        }

        fun parseList() {
            require(i < value.length && value[i] == '(') { "Expected '(' to start If list" }
            i++
            skipSpaces()
            var conditionsInList = 0
            while (i < value.length && value[i] != ')') {
                if (value.regionMatches(i, "Not", 0, 3, ignoreCase = true) &&
                    (i + 3 == value.length || value[i + 3] == ' ' || value[i + 3] == '(' ||
                        value[i + 3] == '<' || value[i + 3] == '[')
                ) {
                    i += 3
                    while (i < value.length && value[i] == ' ') i++
                }
                require(i < value.length) { "Missing condition after Not" }
                when (value[i]) {
                    '<' -> {
                        val token = readAngleContent("state token")
                        validateLockTokenInner(token)
                    }
                    '[' -> {
                        var j = i + 1
                        if (value.startsWith("W/", j)) j += 2
                        require(j < value.length && value[j] == '"') {
                            "IF entity-tag must be a quoted strong or W/ weak entity-tag"
                        }
                        val quoteEnd = value.indexOf('"', j + 1)
                        require(quoteEnd > j + 1) { "Unterminated entity-tag condition" }
                        require(quoteEnd + 1 < value.length && value[quoteEnd + 1] == ']') {
                            "Unterminated entity-tag condition"
                        }
                        val inner = value.substring(i + 1, quoteEnd + 1)
                        validateEntityTag(inner)
                        i = quoteEnd + 2
                    }
                    else -> throw IllegalArgumentException("Invalid If condition")
                }
                conditionsInList++
                require(conditionsInList <= MAX_CONDITIONS_PER_LIST) {
                    "If condition list has too many conditions"
                }
                skipSpaces()
                require(i < value.length) { "Unterminated If condition list" }
            }
            require(i < value.length && value[i] == ')') { "Unterminated If condition list" }
            require(conditionsInList > 0) { "If condition list cannot be empty" }
            i++
            listsSeen++
            require(listsSeen <= MAX_LISTS) { "If header has too many lists" }
        }

        if (tagged) {
            while (i < value.length) {
                val innerTag = readAngleContent("resource tag")
                // Reuse the same strict resource-tag validation.
                validateResourceTagInner(innerTag)
                val beforeSpace = i
                skipSpaces()
                require(i > beforeSpace) { "Tagged If list requires a condition list after resource tag" }
                require(i < value.length && value[i] == '(') {
                    "Tagged If list requires '(' after resource tag"
                }
                var listsForTag = 0
                while (i < value.length && value[i] == '(') {
                    parseList()
                    listsForTag++
                    require(listsForTag <= MAX_LISTS) { "Tagged If list has too many lists" }
                    val before = i
                    skipSpaces()
                    if (i >= value.length) break
                    require(value[i] == '(' || value[i] == '<') { "Invalid tagged If header" }
                    require(i > before) { "Tagged If lists must be separated by whitespace" }
                    if (value[i] == '<') break
                }
                require(i == value.length || value[i] == '<') { "Invalid tagged If header" }
            }
        } else {
            require(i < value.length && value[i] == '(') { "If header must start with '(' or '<'" }
            while (i < value.length) {
                parseList()
                val before = i
                skipSpaces()
                if (i >= value.length) break
                require(value[i] == '(') { "Untagged If header cannot contain resource tags" }
                require(i > before) { "If condition lists must be separated by whitespace" }
            }
        }
        require(listsSeen > 0) { "If header has no condition lists" }
        return value
    }

    /** True when [value] passes [validateIfHeader]. */
    fun isValidIfHeader(value: String): Boolean = runCatching { validateIfHeader(value) }.isSuccess
}

/**
 * Small facade for RFC 4918 `If` / `Lock-Token` headers. See [DavConditional]
 * for the full validation rules.
 */
object IfHeader {
    fun build(resourceTag: String?, conditions: List<DavConditional.Condition>): String =
        DavConditional.buildIfHeader(resourceTag, conditions)

    fun buildLists(resourceTag: String?, conditionLists: List<List<DavConditional.Condition>>): String =
        DavConditional.buildIfHeaderLists(resourceTag, conditionLists)

    fun buildTagged(tagged: List<DavConditional.TaggedConditions>): String =
        DavConditional.buildTaggedIfHeader(tagged)

    fun validate(value: String): String = DavConditional.validateIfHeader(value)

    fun lockToken(token: String): String = DavConditional.formatLockToken(token)

    fun lockTokenHeader(token: String): String = DavConditional.formatLockTokenHeader(token)
}
