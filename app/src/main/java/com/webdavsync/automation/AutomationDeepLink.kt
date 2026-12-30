package com.webdavsync.automation

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Canonical `webdavsync://` deep-link routes (AUTO-04).
 *
 * Supported routes:
 * - `webdavsync://settings`
 * - `webdavsync://logs`
 * - `webdavsync://transfer`
 * - `webdavsync://rule/<ruleId>` (open rule details/edit; no sync)
 * - `webdavsync://rule/<ruleId>/sync?action=sync&bypassConditions=false`
 *
 * Deep links never carry credentials, URLs, file paths or arbitrary query
 * options. Destructive operations (rule deletion, config import/reset) are not
 * part of the route set at all. A sync deep link defaults to respecting
 * conditions (`bypassConditions=false`); bypass must be explicit in the URI,
 * but that query parameter is only a requested mode, never authorization.
 * Integration must pass the parsed link through the app's normal lock gate and
 * obtain explicit user confirmation before running a sync (see
 * [DeepLinkAccessPolicy] and [DeepLink.requiresUserConfirmation]); an
 * untrusted link must never silently auto-bypass conditions.
 * Deep links only navigate/open the app; they must not execute anything before
 * the app's normal lock gate and user-visible context are applied.
 */
sealed interface DeepLink {
    data object Settings : DeepLink
    data object Logs : DeepLink
    data object Transfer : DeepLink

    data class Rule(val ruleId: String) : DeepLink {
        init {
            require(AutomationValidation.isValidRuleId(ruleId)) { "Invalid rule id" }
        }
    }

    /**
     * Sync rule route. [bypassConditions] records an explicit request parsed
     * from the query string; it is not proof of user authorization. Integration
     * must require confirmation after the lock gate (see
     * [requiresUserConfirmation]) and must never auto-run a bypass sync from an
     * untrusted deep link.
     */
    data class SyncRule(
        val ruleId: String,
        val bypassConditions: Boolean = false,
    ) : DeepLink {
        init {
            require(AutomationValidation.isValidRuleId(ruleId)) { "Invalid rule id" }
        }
    }

    /** True only for routes that request a sync action. */
    val requestsSync: Boolean get() = this is SyncRule

    /** True when a sync route requests bypassing condition gates; never authorization. */
    val bypassConditionsRequested: Boolean get() = this is SyncRule && bypassConditions

    /**
     * True when integration must obtain explicit user confirmation (after the
     * app's normal lock gate) before executing the route. Sync routes always
     * require confirmation; `bypassConditions=true` is a request, not consent.
     */
    val requiresUserConfirmation: Boolean get() = requestsSync
}

/**
 * Pure access metadata/helper for deep-link integration. The parser accepts
 * `bypassConditions=true` only as a requested mode; this policy makes explicit
 * that no deep link authorizes an unconfirmed sync, trusted source or not.
 * Integration must check [requiresUserConfirmation] and show user-visible
 * confirmation (after the lock gate) before executing a sync route.
 */
object DeepLinkAccessPolicy {
    fun requiresUserConfirmation(link: DeepLink): Boolean = link.requiresUserConfirmation
    fun bypassConditionsRequested(link: DeepLink): Boolean = link.bypassConditionsRequested

    /** Deep links never authorize an unconfirmed sync, regardless of source. */
    fun allowsUnconfirmedSync(link: DeepLink): Boolean = false
}

enum class DeepLinkErrorCode(val message: String) {
    EMPTY("Deep link is empty."),
    TOO_LONG("Deep link is too long."),
    MALFORMED("Deep link is malformed."),
    INVALID_CHARACTER("Deep link contains invalid characters."),
    UNSUPPORTED_SCHEME("Deep link scheme is not supported."),
    FRAGMENT_NOT_ALLOWED("Deep link fragments are not supported."),
    USERINFO_NOT_ALLOWED("Deep link credentials are not supported."),
    UNSUPPORTED_ROUTE("Deep link route is not supported."),
    TRAVERSAL_NOT_ALLOWED("Deep link contains a disallowed path segment."),
    INVALID_RULE_ID("Rule id in deep link is invalid."),
    INVALID_QUERY("Deep link query is invalid."),
    DUPLICATE_QUERY_KEY("Deep link query contains a duplicate parameter."),
    UNSUPPORTED_QUERY_PARAMETER("Deep link query parameter is not supported."),
    UNSUPPORTED_ACTION("Deep link sync action is not supported."),
    INVALID_BOOLEAN("Deep link boolean parameter is invalid."),
}

sealed interface DeepLinkParseResult {
    data class Success(val link: DeepLink) : DeepLinkParseResult

    data class Invalid(val code: DeepLinkErrorCode) : DeepLinkParseResult {
        val message: String get() = code.message
    }
}

/**
 * Strict, linear-time parser for canonical `webdavsync://` deep links.
 *
 * The URI is parsed manually rather than with `java.net.URI` so that percent
 * decoding, duplicate query detection and path traversal handling are
 * explicit and identical across JVM/Android versions.
 */
object DeepLinkParser {
    const val SCHEME: String = "webdavsync"
    const val PREFIX: String = "webdavsync://"
    const val MAX_LINK_CHARS: Int = 2048
    const val MAX_QUERY_PAIRS: Int = 4
    const val QUERY_ACTION: String = "action"
    const val QUERY_BYPASS_CONDITIONS: String = "bypassConditions"
    const val QUERY_SYNC_ACTION_VALUE: String = "sync"

    fun parse(uri: String): DeepLinkParseResult {
        if (uri.isEmpty()) return invalid(DeepLinkErrorCode.EMPTY)
        if (uri.length > MAX_LINK_CHARS) return invalid(DeepLinkErrorCode.TOO_LONG)
        if (uri.isBlank()) return invalid(DeepLinkErrorCode.EMPTY)
        for (ch in uri) {
            // Strict ASCII URI: spaces, controls, non-ASCII and raw backslashes
            // must be percent-encoded (rule ids themselves are ASCII).
            if (ch.code < 0x21 || ch.code > 0x7E || ch == '\\') {
                return invalid(DeepLinkErrorCode.INVALID_CHARACTER)
            }
        }
        if (uri.contains('#')) return invalid(DeepLinkErrorCode.FRAGMENT_NOT_ALLOWED)

        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return invalid(DeepLinkErrorCode.MALFORMED)
        if (schemeEnd != SCHEME.length || !uri.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)) {
            return invalid(DeepLinkErrorCode.UNSUPPORTED_SCHEME)
        }
        val rest = uri.substring(schemeEnd + 3)
        if (rest.isEmpty()) return invalid(DeepLinkErrorCode.MALFORMED)

        val queryIndex = rest.indexOf('?')
        val pathPart = if (queryIndex >= 0) rest.substring(0, queryIndex) else rest
        val queryPart = if (queryIndex >= 0) rest.substring(queryIndex + 1) else null
        if (pathPart.isEmpty() || pathPart.startsWith("/") || pathPart.endsWith("/")) {
            return invalid(DeepLinkErrorCode.MALFORMED)
        }
        if (pathPart.contains('@')) return invalid(DeepLinkErrorCode.USERINFO_NOT_ALLOWED)
        if (queryPart != null && queryPart.contains('?')) {
            return invalid(DeepLinkErrorCode.INVALID_QUERY)
        }

        val segments = pathPart.split('/')
        if (segments.any { it.isEmpty() }) return invalid(DeepLinkErrorCode.MALFORMED)
        val authority = segments[0]
        if (authority.contains('@')) return invalid(DeepLinkErrorCode.USERINFO_NOT_ALLOWED)
        if (authority.contains(':')) return invalid(DeepLinkErrorCode.UNSUPPORTED_ROUTE)

        return when (authority.lowercase(Locale.ROOT)) {
            "settings" -> simpleRoute(segments, queryPart, DeepLink.Settings)
            "logs" -> simpleRoute(segments, queryPart, DeepLink.Logs)
            "transfer" -> simpleRoute(segments, queryPart, DeepLink.Transfer)
            "rule" -> parseRuleRoute(segments, queryPart)
            else -> invalid(DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        }
    }

    private fun simpleRoute(
        segments: List<String>,
        queryPart: String?,
        link: DeepLink,
    ): DeepLinkParseResult {
        if (segments.size != 1) return invalid(DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        if (queryPart != null) return invalid(DeepLinkErrorCode.INVALID_QUERY)
        return DeepLinkParseResult.Success(link)
    }

    private fun parseRuleRoute(
        segments: List<String>,
        queryPart: String?,
    ): DeepLinkParseResult {
        if (segments.size !in 2..3) return invalid(DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        if (segments.size == 3 && segments[2] != "sync") {
            return invalid(DeepLinkErrorCode.UNSUPPORTED_ROUTE)
        }
        val ruleId = when (val decoded = decodeRuleId(segments[1])) {
            is DecodedRuleId.Valid -> decoded.value
            is DecodedRuleId.Invalid -> return invalid(decoded.code)
        }
        if (segments.size == 2) {
            if (queryPart != null) return invalid(DeepLinkErrorCode.INVALID_QUERY)
            return DeepLinkParseResult.Success(DeepLink.Rule(ruleId))
        }

        var bypassConditions = false
        if (queryPart != null) {
            if (queryPart.isEmpty() ||
                queryPart.startsWith("&") ||
                queryPart.endsWith("&") ||
                queryPart.contains("&&")
            ) {
                return invalid(DeepLinkErrorCode.INVALID_QUERY)
            }
            val pairs = queryPart.split('&')
            if (pairs.size > MAX_QUERY_PAIRS) return invalid(DeepLinkErrorCode.INVALID_QUERY)
            val seen = HashSet<String>()
            for (pair in pairs) {
                if (pair.isEmpty()) return invalid(DeepLinkErrorCode.INVALID_QUERY)
                val eq = pair.indexOf('=')
                if (eq <= 0) return invalid(DeepLinkErrorCode.INVALID_QUERY)
                val key = percentDecodeStrict(pair.substring(0, eq))
                    ?: return invalid(DeepLinkErrorCode.MALFORMED)
                val value = percentDecodeStrict(pair.substring(eq + 1))
                    ?: return invalid(DeepLinkErrorCode.MALFORMED)
                if (key != QUERY_ACTION && key != QUERY_BYPASS_CONDITIONS) {
                    return invalid(DeepLinkErrorCode.UNSUPPORTED_QUERY_PARAMETER)
                }
                if (!seen.add(key)) return invalid(DeepLinkErrorCode.DUPLICATE_QUERY_KEY)
                when (key) {
                    QUERY_ACTION -> {
                        if (value != QUERY_SYNC_ACTION_VALUE) {
                            return invalid(DeepLinkErrorCode.UNSUPPORTED_ACTION)
                        }
                    }
                    QUERY_BYPASS_CONDITIONS -> {
                        bypassConditions = AutomationValidation.parseBooleanExact(value)
                            ?: return invalid(DeepLinkErrorCode.INVALID_BOOLEAN)
                    }
                }
            }
        }
        return DeepLinkParseResult.Success(DeepLink.SyncRule(ruleId, bypassConditions))
    }

    private sealed interface DecodedRuleId {
        data class Valid(val value: String) : DecodedRuleId
        data class Invalid(val code: DeepLinkErrorCode) : DecodedRuleId
    }

    private fun decodeRuleId(raw: String): DecodedRuleId {
        if (raw == "." || raw == "..") return DecodedRuleId.Invalid(DeepLinkErrorCode.TRAVERSAL_NOT_ALLOWED)
        val decoded = percentDecodeStrict(raw)
            ?: return DecodedRuleId.Invalid(DeepLinkErrorCode.MALFORMED)
        if (decoded == "." || decoded == ".." ||
            decoded.contains('/') || decoded.contains('\\')
        ) {
            return DecodedRuleId.Invalid(DeepLinkErrorCode.TRAVERSAL_NOT_ALLOWED)
        }
        if (!AutomationValidation.isValidRuleId(decoded)) {
            return DecodedRuleId.Invalid(DeepLinkErrorCode.INVALID_RULE_ID)
        }
        return DecodedRuleId.Valid(decoded)
    }

    /**
     * Strict percent-decoder: every `%` must be followed by two hex digits,
     * decoded bytes must be valid UTF-8 and control characters are rejected.
     * `+` is a literal plus (not a space), matching RFC 3986 path/query
     * semantics. Returns null for malformed input.
     */
    private fun percentDecodeStrict(input: String): String? {
        if (input.length > MAX_LINK_CHARS) return null
        val bytes = ByteArray(input.length)
        var count = 0
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%') {
                if (i + 2 >= input.length) return null
                val hi = hexValue(input[i + 1])
                val lo = hexValue(input[i + 2])
                if (hi < 0 || lo < 0) return null
                bytes[count++] = ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                val code = c.code
                if (code > 0x7F) return null
                bytes[count++] = code.toByte()
                i++
            }
        }
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = try {
            decoder.decode(ByteBuffer.wrap(bytes, 0, count)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        if (decoded.length > MAX_LINK_CHARS) return null
        for (ch in decoded) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
        }
        return decoded
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun invalid(code: DeepLinkErrorCode): DeepLinkParseResult.Invalid =
        DeepLinkParseResult.Invalid(code)
}

/** Canonical deep-link builder used by UI/share links and round-trip tests. */
object DeepLinkBuilder {
    fun build(link: DeepLink): String = when (link) {
        DeepLink.Settings -> "${DeepLinkParser.PREFIX}settings"
        DeepLink.Logs -> "${DeepLinkParser.PREFIX}logs"
        DeepLink.Transfer -> "${DeepLinkParser.PREFIX}transfer"
        is DeepLink.Rule -> "${DeepLinkParser.PREFIX}rule/${link.ruleId}"
        is DeepLink.SyncRule -> buildString {
            append(DeepLinkParser.PREFIX)
            append("rule/")
            append(link.ruleId)
            append("/sync?")
            append(DeepLinkParser.QUERY_ACTION)
            append('=')
            append(DeepLinkParser.QUERY_SYNC_ACTION_VALUE)
            append('&')
            append(DeepLinkParser.QUERY_BYPASS_CONDITIONS)
            append('=')
            append(if (link.bypassConditions) "true" else "false")
        }
    }

    fun settings(): String = build(DeepLink.Settings)
    fun logs(): String = build(DeepLink.Logs)
    fun transfer(): String = build(DeepLink.Transfer)
    fun rule(ruleId: String): String = build(DeepLink.Rule(ruleId))
    fun ruleSync(ruleId: String, bypassConditions: Boolean = false): String =
        build(DeepLink.SyncRule(ruleId, bypassConditions))
}
