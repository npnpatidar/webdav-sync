package com.webdavsync.automation

/**
 * Locale/Tasker/MacroDroid-compatible plugin contract strings (AUTO-04).
 *
 * These are plain string constants only: the pure JVM module does not
 * reference Android `Bundle`/`Intent` classes. Integration maps Android
 * `Bundle`/`Intent` extras to/from these names.
 *
 * This is a setting/action plugin only (sync rule/all, pause, cancel, open
 * rule), not a Locale condition plugin; [ACTION_REQUEST_QUERY] and
 * [ACTION_QUERY_CONDITION] are included for host compatibility/documentation.
 */
object AutomationPlugin {
    const val PLUGIN_VERSION: Int = 1
    const val VERSION_KEY: String = "com.webdavsync.plugin.VERSION"
    const val ACTION_KEY: String = "com.webdavsync.plugin.ACTION"
    const val RULE_ID_KEY: String = "com.webdavsync.plugin.RULE_ID"
    const val BYPASS_CONDITIONS_KEY: String = "com.webdavsync.plugin.BYPASS_CONDITIONS"

    const val MAX_BUNDLE_ENTRIES: Int = 8
    const val MAX_KEY_CHARS: Int = 128
    const val MAX_VALUE_CHARS: Int = 256
    const val MAX_JSON_CHARS: Int = 4096
    const val MAX_BLURB_CHARS: Int = 160
    const val MAX_DESCRIPTION_CHARS: Int = 320

    // Standard Locale/Tasker/MacroDroid intent protocol strings.
    const val ACTION_EDIT_SETTING: String = "com.twofortyfouram.locale.intent.action.EDIT_SETTING"
    /** Alias named after the Locale constant commonly referenced as EDIT_SETTINGS. */
    const val ACTION_EDIT_SETTINGS: String = ACTION_EDIT_SETTING
    const val ACTION_REQUEST_QUERY: String = "com.twofortyfouram.locale.intent.action.REQUEST_QUERY"
    const val ACTION_FIRE_SETTING: String = "com.twofortyfouram.locale.intent.action.FIRE_SETTING"
    const val ACTION_QUERY_CONDITION: String = "com.twofortyfouram.locale.intent.action.QUERY_CONDITION"
    const val EXTRA_BUNDLE: String = "com.twofortyfouram.locale.intent.extra.BUNDLE"
    const val EXTRA_STRING_BLURB: String = "com.twofortyfouram.locale.intent.extra.STRING_BLURB"
    const val EXTRA_STRING_DESCRIPTION: String = "com.twofortyfouram.locale.intent.extra.STRING_DESCRIPTION"

    val ALLOWED_BUNDLE_KEYS: Set<String> = setOf(
        VERSION_KEY,
        ACTION_KEY,
        RULE_ID_KEY,
        BYPASS_CONDITIONS_KEY,
    )
}

/** Plugin action wire values (versioned, flat string contract). */
enum class PluginAction(val wireValue: String) {
    SYNC_RULE("SYNC_RULE"),
    SYNC_ALL("SYNC_ALL"),
    PAUSE_SYNC("PAUSE_SYNC"),
    CANCEL_SYNC("CANCEL_SYNC"),
    OPEN_RULE("OPEN_RULE"),
    ;

    companion object {
        fun fromWire(value: String?): PluginAction? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Validated Locale/Tasker plugin request (subset of broadcast actions). */
sealed interface PluginRequest {
    val action: PluginAction
    val bypassConditions: Boolean get() = false
    val respectsConditions: Boolean get() = false

    data class SyncRule(
        val ruleId: String,
        override val bypassConditions: Boolean = false,
    ) : PluginRequest {
        init {
            require(AutomationValidation.isValidRuleId(ruleId)) { "Invalid rule id" }
        }

        override val action: PluginAction get() = PluginAction.SYNC_RULE
        override val respectsConditions: Boolean get() = !bypassConditions
    }

    data class SyncAll(
        override val bypassConditions: Boolean = false,
    ) : PluginRequest {
        override val action: PluginAction get() = PluginAction.SYNC_ALL
        override val respectsConditions: Boolean get() = !bypassConditions
    }

    data object PauseSync : PluginRequest {
        override val action: PluginAction get() = PluginAction.PAUSE_SYNC
    }

    data object CancelSync : PluginRequest {
        override val action: PluginAction get() = PluginAction.CANCEL_SYNC
    }

    data class OpenRule(val ruleId: String) : PluginRequest {
        init {
            require(AutomationValidation.isValidRuleId(ruleId)) { "Invalid rule id" }
        }

        override val action: PluginAction get() = PluginAction.OPEN_RULE
    }

    /** Maps to the shared broadcast request model for the execution layer. */
    fun toAutomationRequest(): AutomationRequest = when (this) {
        is SyncRule -> AutomationRequest.SyncRule(ruleId, bypassConditions)
        is SyncAll -> AutomationRequest.SyncAll(bypassConditions)
        PauseSync -> AutomationRequest.PauseSync
        CancelSync -> AutomationRequest.CancelSync
        is OpenRule -> AutomationRequest.OpenRule(ruleId)
    }
}

enum class PluginErrorCode(val message: String) {
    EMPTY("Plugin bundle is empty."),
    TOO_LARGE("Plugin bundle is too large."),
    INVALID_FORMAT("Plugin bundle format is invalid."),
    INVALID_KEY("Plugin bundle contains an invalid key."),
    INVALID_VALUE("Plugin bundle contains an invalid value."),
    TOO_MANY_ENTRIES("Plugin bundle has too many entries."),
    UNEXPECTED_KEY("Plugin bundle contains an unsupported key."),
    MISSING_VERSION("Plugin bundle version is missing."),
    UNSUPPORTED_VERSION("Plugin bundle version is not supported."),
    MISSING_ACTION("Plugin action is missing."),
    UNKNOWN_ACTION("Plugin action is not supported."),
    MISSING_RULE_ID("A rule id is required for this plugin action."),
    INVALID_RULE_ID("The rule id is invalid."),
    INVALID_BOOLEAN("Plugin boolean value is invalid."),
    DUPLICATE_KEY("Plugin bundle contains a duplicate key."),
}

sealed interface PluginDecodeResult {
    data class Success(val request: PluginRequest) : PluginDecodeResult

    data class Invalid(val code: PluginErrorCode) : PluginDecodeResult {
        val message: String get() = code.message
    }
}

/**
 * Strict codec between [PluginRequest] and the flat string map that Android
 * integration puts inside the Locale `EXTRA_BUNDLE` Bundle, plus a canonical
 * flat JSON representation for backup/tests. No secrets, URLs, paths or
 * arbitrary keys are accepted; unknown keys are rejected and versioned.
 */
object PluginBundleCodec {
    fun encodeBundle(request: PluginRequest): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out[AutomationPlugin.VERSION_KEY] = AutomationPlugin.PLUGIN_VERSION.toString()
        out[AutomationPlugin.ACTION_KEY] = request.action.wireValue
        when (request) {
            is PluginRequest.SyncRule -> {
                out[AutomationPlugin.RULE_ID_KEY] = request.ruleId
                out[AutomationPlugin.BYPASS_CONDITIONS_KEY] = request.bypassConditions.toString()
            }
            is PluginRequest.SyncAll -> {
                out[AutomationPlugin.BYPASS_CONDITIONS_KEY] = request.bypassConditions.toString()
            }
            is PluginRequest.OpenRule -> {
                out[AutomationPlugin.RULE_ID_KEY] = request.ruleId
            }
            PluginRequest.PauseSync,
            PluginRequest.CancelSync -> Unit
        }
        return out
    }

    fun decodeBundle(bundle: Map<String, String?>): PluginDecodeResult {
        if (bundle.isEmpty()) return invalid(PluginErrorCode.EMPTY)
        if (bundle.size > AutomationPlugin.MAX_BUNDLE_ENTRIES) {
            return invalid(PluginErrorCode.TOO_MANY_ENTRIES)
        }
        for ((key, value) in bundle) {
            if (key.isEmpty() || key.length > AutomationPlugin.MAX_KEY_CHARS) {
                return invalid(PluginErrorCode.INVALID_KEY)
            }
            if (value != null && value.length > AutomationPlugin.MAX_VALUE_CHARS) {
                return invalid(PluginErrorCode.INVALID_VALUE)
            }
            if (key !in AutomationPlugin.ALLOWED_BUNDLE_KEYS) {
                return invalid(PluginErrorCode.UNEXPECTED_KEY)
            }
        }

        if (!bundle.containsKey(AutomationPlugin.VERSION_KEY)) {
            return invalid(PluginErrorCode.MISSING_VERSION)
        }
        val version = bundle[AutomationPlugin.VERSION_KEY]
            ?: return invalid(PluginErrorCode.INVALID_VALUE)
        if (version != AutomationPlugin.PLUGIN_VERSION.toString()) {
            return invalid(PluginErrorCode.UNSUPPORTED_VERSION)
        }

        if (!bundle.containsKey(AutomationPlugin.ACTION_KEY)) {
            return invalid(PluginErrorCode.MISSING_ACTION)
        }
        val rawAction = bundle[AutomationPlugin.ACTION_KEY]
            ?: return invalid(PluginErrorCode.INVALID_VALUE)
        val action = PluginAction.fromWire(rawAction)
            ?: return invalid(PluginErrorCode.UNKNOWN_ACTION)

        val actionKeys = when (action) {
            PluginAction.SYNC_RULE -> setOf(
                AutomationPlugin.VERSION_KEY,
                AutomationPlugin.ACTION_KEY,
                AutomationPlugin.RULE_ID_KEY,
                AutomationPlugin.BYPASS_CONDITIONS_KEY,
            )
            PluginAction.SYNC_ALL -> setOf(
                AutomationPlugin.VERSION_KEY,
                AutomationPlugin.ACTION_KEY,
                AutomationPlugin.BYPASS_CONDITIONS_KEY,
            )
            PluginAction.OPEN_RULE -> setOf(
                AutomationPlugin.VERSION_KEY,
                AutomationPlugin.ACTION_KEY,
                AutomationPlugin.RULE_ID_KEY,
            )
            PluginAction.PAUSE_SYNC,
            PluginAction.CANCEL_SYNC -> setOf(
                AutomationPlugin.VERSION_KEY,
                AutomationPlugin.ACTION_KEY,
            )
        }
        if (bundle.keys.any { it !in actionKeys }) {
            return invalid(PluginErrorCode.UNEXPECTED_KEY)
        }

        val bypassConditions = if (bundle.containsKey(AutomationPlugin.BYPASS_CONDITIONS_KEY)) {
            AutomationValidation.parseBooleanExact(bundle[AutomationPlugin.BYPASS_CONDITIONS_KEY])
                ?: return invalid(PluginErrorCode.INVALID_BOOLEAN)
        } else {
            false
        }

        val needsRuleId = action == PluginAction.SYNC_RULE || action == PluginAction.OPEN_RULE
        val ruleId = if (needsRuleId) {
            if (!bundle.containsKey(AutomationPlugin.RULE_ID_KEY)) {
                return invalid(PluginErrorCode.MISSING_RULE_ID)
            }
            val value = bundle[AutomationPlugin.RULE_ID_KEY]
                ?: return invalid(PluginErrorCode.INVALID_RULE_ID)
            if (!AutomationValidation.isValidRuleId(value)) {
                return invalid(PluginErrorCode.INVALID_RULE_ID)
            }
            value
        } else {
            null
        }

        val request = when (action) {
            PluginAction.SYNC_RULE -> PluginRequest.SyncRule(ruleId!!, bypassConditions)
            PluginAction.SYNC_ALL -> PluginRequest.SyncAll(bypassConditions)
            PluginAction.PAUSE_SYNC -> PluginRequest.PauseSync
            PluginAction.CANCEL_SYNC -> PluginRequest.CancelSync
            PluginAction.OPEN_RULE -> PluginRequest.OpenRule(ruleId!!)
        }
        return PluginDecodeResult.Success(request)
    }

    /** Canonical SHA-256 approval hash for the user-approved bundle set. */
    fun approvedBundleHash(request: PluginRequest): String =
        AutomationPluginApprovals.approvedBundleHash(request)

    fun encodeJson(request: PluginRequest): String {
        val bundle = encodeBundle(request)
        val out = StringBuilder()
        out.append('{')
        var first = true
        for ((key, value) in bundle) {
            if (!first) out.append(',')
            first = false
            appendJsonString(out, key)
            out.append(':')
            appendJsonString(out, value)
        }
        out.append('}')
        return out.toString()
    }

    fun decodeJson(json: String?): PluginDecodeResult {
        if (json.isNullOrEmpty()) return invalid(PluginErrorCode.EMPTY)
        if (json.length > AutomationPlugin.MAX_JSON_CHARS) {
            return invalid(PluginErrorCode.TOO_LARGE)
        }
        if (json.isBlank()) return invalid(PluginErrorCode.EMPTY)
        return try {
            val map = FlatJsonParser(json).parseObject()
            if (map.isEmpty()) invalid(PluginErrorCode.EMPTY) else decodeBundle(map)
        } catch (e: FlatJsonException) {
            invalid(e.code)
        }
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u")
                    val hex = ch.code.toString(16).padStart(4, '0')
                    out.append(hex)
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    private fun invalid(code: PluginErrorCode): PluginDecodeResult.Invalid =
        PluginDecodeResult.Invalid(code)

    private class FlatJsonException(val code: PluginErrorCode) : Exception()

    /**
     * Minimal strict parser for a single flat JSON object with string keys
     * and string values. Rejects nesting, duplicate keys (including escaped
     * equivalents), trailing data, unescaped controls and unpaired surrogates.
     * Bounded by [AutomationPlugin.MAX_JSON_CHARS], linear in input length.
     */
    private class FlatJsonParser(private val input: String) {
        private var index = 0

        fun parseObject(): Map<String, String?> {
            skipWhitespace()
            expect('{')
            val result = LinkedHashMap<String, String?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                skipWhitespace()
                if (index != input.length) fail(PluginErrorCode.INVALID_FORMAT)
                return result
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail(PluginErrorCode.INVALID_KEY)
                val key = readString(PluginErrorCode.INVALID_KEY)
                skipWhitespace()
                expect(':')
                skipWhitespace()
                if (peek() != '"') fail(PluginErrorCode.INVALID_VALUE)
                val value = readString(PluginErrorCode.INVALID_VALUE)
                if (result.containsKey(key)) fail(PluginErrorCode.DUPLICATE_KEY)
                result[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        index++
                        skipWhitespace()
                        if (peek() == '}') fail(PluginErrorCode.INVALID_FORMAT)
                    }
                    '}' -> {
                        index++
                        break
                    }
                    else -> fail(PluginErrorCode.INVALID_FORMAT)
                }
            }
            skipWhitespace()
            if (index != input.length) fail(PluginErrorCode.INVALID_FORMAT)
            return result
        }

        private fun readString(errorCode: PluginErrorCode): String {
            if (peek() != '"') fail(errorCode)
            index++
            val out = StringBuilder()
            while (index < input.length) {
                val ch = input[index++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (index >= input.length) fail(PluginErrorCode.INVALID_FORMAT)
                        when (val esc = input[index++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val codeUnit = readHex4(PluginErrorCode.INVALID_FORMAT)
                                when {
                                    Character.isHighSurrogate(codeUnit) -> {
                                        if (index + 1 >= input.length ||
                                            input[index] != '\\' ||
                                            input[index + 1] != 'u'
                                        ) {
                                            fail(PluginErrorCode.INVALID_FORMAT)
                                        }
                                        index += 2
                                        val low = readHex4(PluginErrorCode.INVALID_FORMAT)
                                        if (!Character.isLowSurrogate(low)) fail(PluginErrorCode.INVALID_FORMAT)
                                        out.append(codeUnit)
                                        out.append(low)
                                    }
                                    Character.isLowSurrogate(codeUnit) -> fail(PluginErrorCode.INVALID_FORMAT)
                                    else -> out.append(codeUnit)
                                }
                            }
                            else -> fail(PluginErrorCode.INVALID_FORMAT)
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) fail(PluginErrorCode.INVALID_FORMAT)
                        if (Character.isHighSurrogate(ch)) {
                            if (index >= input.length) fail(PluginErrorCode.INVALID_FORMAT)
                            val low = input[index]
                            if (!Character.isLowSurrogate(low)) fail(PluginErrorCode.INVALID_FORMAT)
                            out.append(ch)
                            out.append(low)
                            index++
                        } else if (Character.isLowSurrogate(ch)) {
                            fail(PluginErrorCode.INVALID_FORMAT)
                        } else {
                            out.append(ch)
                        }
                    }
                }
            }
            fail(PluginErrorCode.INVALID_FORMAT)
        }

        private fun readHex4(errorCode: PluginErrorCode): Char {
            if (index + 4 > input.length) fail(errorCode)
            var value = 0
            repeat(4) {
                val c = input[index++]
                val digit = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> -1
                }
                if (digit < 0) fail(errorCode)
                value = (value shl 4) or digit
            }
            return value.toChar()
        }

        private fun skipWhitespace() {
            while (index < input.length) {
                when (input[index]) {
                    ' ', '\t', '\n', '\r' -> index++
                    else -> return
                }
            }
        }

        private fun expect(expected: Char) {
            if (index >= input.length || input[index] != expected) {
                fail(PluginErrorCode.INVALID_FORMAT)
            }
            index++
        }

        private fun peek(): Char? = if (index < input.length) input[index] else null

        private fun fail(code: PluginErrorCode): Nothing =
            throw FlatJsonException(code)
    }
}

/** Android-independent blurb/description shown by tasker/Locale-style hosts. */
data class PluginNotice(
    val blurb: String,
    val description: String,
)

object PluginNoticeBuilder {
    fun build(request: PluginRequest): PluginNotice = PluginNotice(
        blurb = bounded(blurbText(request), AutomationPlugin.MAX_BLURB_CHARS),
        description = bounded(descriptionText(request), AutomationPlugin.MAX_DESCRIPTION_CHARS),
    )

    fun blurb(request: PluginRequest): String = build(request).blurb

    private fun blurbText(request: PluginRequest): String = when (request) {
        is PluginRequest.SyncRule -> if (request.bypassConditions) {
            "Sync rule ${request.ruleId} (bypass conditions)"
        } else {
            "Sync rule ${request.ruleId}"
        }
        is PluginRequest.SyncAll -> if (request.bypassConditions) {
            "Sync all rules (bypass conditions)"
        } else {
            "Sync all rules"
        }
        PluginRequest.PauseSync -> "Pause active sync"
        PluginRequest.CancelSync -> "Cancel active sync"
        is PluginRequest.OpenRule -> "Open rule ${request.ruleId}"
    }

    private fun descriptionText(request: PluginRequest): String = when (request) {
        is PluginRequest.SyncRule -> if (request.bypassConditions) {
            "Sync this rule now, bypassing schedule and device conditions; disabled rules and sync safety checks still apply."
        } else {
            "Sync this rule only when its schedule and device conditions are eligible."
        }
        is PluginRequest.SyncAll -> if (request.bypassConditions) {
            "Sync all enabled rules now, bypassing schedule and device conditions; sync safety checks still apply."
        } else {
            "Sync all enabled rules that meet their schedule and device conditions."
        }
        PluginRequest.PauseSync ->
            "Request pause at the next safe file boundary while a sync is active."
        PluginRequest.CancelSync ->
            "Request cooperative cancel at the next safe file boundary while a sync is active; completed files are kept."
        is PluginRequest.OpenRule ->
            "Open this rule in WebDAV Sync without starting a sync."
    }

    private fun bounded(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return "…".take(maxChars)
        return text.substring(0, maxChars - 1).trimEnd() + "…"
    }
}
