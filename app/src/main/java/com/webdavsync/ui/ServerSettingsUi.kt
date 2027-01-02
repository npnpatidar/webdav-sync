package com.webdavsync.ui

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.LogRedaction
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.ProxyConfig
import com.webdavsync.sync.Quota
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.ServerPreset
import com.webdavsync.sync.ServerPresets
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import com.webdavsync.sync.WebDavUrl
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One titled block of the server capability/health report. */
data class CapabilitySection(val title: String, val lines: List<String>)

/** Presentation model for the persisted capability report. */
data class CapabilitySummary(
    val sections: List<CapabilitySection>,
    val recommendations: List<String>,
    /** DAV-13 suggested presets (never auto-applied; require confirmation). */
    val presetRecommendations: List<String> = emptyList(),
)

/** Formatted persisted quota metadata for server cards/settings (DAV-08). */
data class QuotaPresentation(
    val availableText: String?,
    val usedText: String?,
    val percentText: String?,
    /** Compact card/form line (without the "reported at last connection test" prefix). */
    val summary: String,
    val reportedLabel: String = ServerSettingsUi.QUOTA_REPORTED_LABEL,
) {
    val labeledSummary: String get() = "$reportedLabel: $summary"
}

/** Pure labels/availability for the capability report copy/share actions. */
data class CapabilityReportActionUi(
    val visible: Boolean,
    val copyLabel: String,
    val copyContentDescription: String,
    val shareLabel: String,
    val shareContentDescription: String,
)

data class TransportInputs(
    val connectTimeoutSeconds: Int,
    val readTimeoutSeconds: Int,
    val writeTimeoutSeconds: Int,
    /** Maximum total request attempts including the first (1 = no retry). */
    val maxRequestAttempts: Int,
    val expectContinue: Boolean,
    val http2Enabled: Boolean,
    val requireHttps: Boolean,
) {
    companion object {
        fun from(profile: ServerProfile) = TransportInputs(
            connectTimeoutSeconds = profile.connectTimeoutSeconds,
            readTimeoutSeconds = profile.readTimeoutSeconds,
            writeTimeoutSeconds = profile.writeTimeoutSeconds,
            maxRequestAttempts = profile.maxRequestAttempts,
            expectContinue = profile.expectContinue,
            http2Enabled = profile.http2Enabled,
            requireHttps = profile.requireHttps,
        )
    }
}

data class TransportValidation(val inputs: TransportInputs?, val error: String?)

data class ProxyInputs(
    val type: String?,
    val host: String?,
    val port: Int?,
    val username: String?,
)

data class ProxyValidation(val inputs: ProxyInputs?, val error: String?)

/** Persisted form values validated/off-main converted into a client snapshot. */
data class ServerFormSnapshot(
    val url: String,
    val username: String,
    val password: String,
    val passwordChanged: Boolean,
    val auth: WebDavAuth,
    val pinnedCertSha256: String,
    val customCaPem: String?,
    val clientP12Base64: String?,
    val clientCertPassword: String?,
    val proxyType: String?,
    val proxyHost: String?,
    val proxyPort: Int?,
    val proxyUsername: String?,
    val proxyPassword: String?,
    val transport: TransportInputs,
) {
    fun toConfig(): WebDavClientConfig = WebDavClientConfig(
        baseUrl = url,
        username = username,
        password = password,
        auth = auth,
        maxRequestAttempts = transport.maxRequestAttempts,
        pinnedCertSha256 = pinnedCertSha256,
        connectTimeoutSeconds = transport.connectTimeoutSeconds,
        readTimeoutSeconds = transport.readTimeoutSeconds,
        writeTimeoutSeconds = transport.writeTimeoutSeconds,
        expectContinue = transport.expectContinue,
        http2Enabled = transport.http2Enabled,
        requireHttps = transport.requireHttps,
        customCaPem = customCaPem,
        clientP12Base64 = clientP12Base64,
        clientCertPassword = clientCertPassword,
        proxyType = proxyType,
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUsername = proxyUsername,
        proxyPassword = proxyPassword,
    )

    fun newClient(): WebDavClient = toConfig().create()
}

/** All mutable server-form values captured on the main thread before IO work. */
data class ServerFormDraft(
    val existing: ServerProfile?,
    val url: String,
    val username: String,
    val typedPassword: String,
    val storedPassword: String?,
    val storedPasswordUnreadable: Boolean,
    val auth: WebDavAuth,
    val pinnedCertSha256: String,
    val connectTimeoutText: String,
    val readTimeoutText: String,
    val writeTimeoutText: String,
    val attemptsText: String,
    val expectContinue: Boolean,
    val http2Enabled: Boolean,
    val requireHttps: Boolean,
    val customCaPem: String,
    val clientP12Base64: String?,
    val clientCertPassword: String,
    val storedClientP12: String?,
    val storedClientCertPassword: String,
    val certStoredUnreadable: Boolean,
    val clientCertRemoved: Boolean,
    val proxyType: String,
    val proxyHost: String,
    val proxyPort: String,
    val proxyUsername: String,
    val proxyPassword: String,
    val storedProxyPassword: String?,
    val proxyStoredUnreadable: Boolean,
)

data class ServerFormValidation(
    val snapshot: ServerFormSnapshot?,
    val urlError: String? = null,
    val transportError: String? = null,
    val proxyError: String? = null,
    val tlsError: String? = null,
    val statusMessage: String? = null,
)

data class PendingCapability(
    val caps: ServerCapabilities,
    val probedAt: Long,
    /** [ServerSettingsUi.draftConfigFingerprint] of the config that produced it. */
    val fingerprint: String,
)

data class ResolvedCapabilities(val caps: ServerCapabilities?, val atEpochMs: Long?)

/** Pure UI helpers (no Android imports; unit-testable on the JVM). */
object ServerSettingsUi {
    const val MAX_CA_CERT_FILE_BYTES = 256 * 1024
    const val MAX_CLIENT_P12_FILE_BYTES = 512 * 1024
    const val MAX_REPORT_LINES = 20
    const val MAX_REPORT_LINE_CHARS = 400
    const val MAX_REPORT_TOTAL_CHARS = 4096
    const val MAX_SHARE_SERVER_NAME_CHARS = 160
    const val QUOTA_REPORTED_LABEL = "reported at last connection test"

    /** Raw server-controlled input is bounded before redaction to avoid huge intermediates. */
    private const val MAX_SHARE_SOURCE_CHARS = 8192

    /** Standard HTTP/WebDAV methods that are safe to echo in shared text. */
    private val SAFE_SHARE_METHODS = setOf(
        "OPTIONS", "GET", "HEAD", "POST", "PUT", "DELETE", "TRACE", "CONNECT", "PATCH",
        "PROPFIND", "PROPPATCH", "MKCOL", "COPY", "MOVE", "LOCK", "UNLOCK", "REPORT",
        "ACL", "SEARCH", "MKCALENDAR", "MKREDIRECTREF", "UPDATEREDIRECTREF",
        "VERSION-CONTROL", "CHECKOUT", "CHECKIN", "UNCHECKOUT", "MKWORKSPACE", "UPDATE",
        "LABEL", "MERGE", "BASELINE-CONTROL", "MKACTIVITY", "BIND", "UNBIND", "REBIND",
        "ORDERPATCH",
    )

    /** Common report names that are safe to echo in shared text. */
    private val SAFE_SHARE_REPORTS = setOf(
        "sync-collection", "expand-property", "principal-property-search",
        "principal-search-property-set", "principal-match", "acl-principal-prop-set",
        "calendar-multiget", "calendar-query", "free-busy-query",
        "addressbook-multiget", "addressbook-query",
    )

    fun capabilitySummary(caps: ServerCapabilities): CapabilitySummary {
        val sections = mutableListOf<CapabilitySection>()

        val serverLines = buildList {
            val header = caps.serverHeader?.let { sanitizeShareLine(it, MAX_REPORT_LINE_CHARS) } ?: "Not advertised"
            add("Server header: $header")
            if (!caps.msAuthorVia.isNullOrBlank()) {
                add("MS-Author-Via: ${sanitizeShareLine(caps.msAuthorVia, MAX_REPORT_LINE_CHARS)}")
            }
            add("Root PROPFIND: ${if (caps.propfindRootOk) "OK" else "Failed"}")
        }
        sections += CapabilitySection("Server", serverLines)

        sections += CapabilitySection(
            "DAV compliance",
            listOf(
                if (caps.davClasses.isEmpty()) {
                    "Classes: none advertised"
                } else {
                    "Classes: ${caps.davClasses.sorted().joinToString(", ") { "DAV $it" }}"
                },
            ),
        )

        sections += CapabilitySection(
            "Allowed methods",
            listOf(
                if (caps.allowedMethods.isEmpty()) {
                    "None advertised (OPTIONS Allow header missing)"
                } else {
                    sanitizeShareLine(
                        caps.allowedMethods.sorted().joinToString(", "),
                        MAX_REPORT_LINE_CHARS,
                    )
                },
            ),
        )

        sections += CapabilitySection(
            "PROPFIND depths",
            listOf(
                "Depth 0 (per-file stat): ${yesNo(caps.depth0Supported)}",
                "Depth 1 (folder listing): ${yesNo(caps.depth1Supported)}",
            ),
        )

        val etagLines = buildList {
            add(
                when (caps.etagSupported) {
                    true -> "ETag reported on root collection"
                    false -> "No ETag reported on root collection"
                    null -> "ETag support unknown (root properties unavailable)"
                },
            )
            add(
                "ETag strength: " + when (caps.etagStrength) {
                    EtagStrength.STRONG -> "Strong"
                    EtagStrength.WEAK -> "Weak"
                    null -> "Not observed"
                },
            )
        }
        sections += CapabilitySection("ETag support", etagLines)

        val reportLines = buildList {
            add(
                "sync-collection: " + if (caps.syncCollectionSupported) {
                    "Advertised (not verified) — ${SyncCollectionUi.CAPABILITY_ADVERTISED_NOTE}"
                } else {
                    "Not advertised — ${SyncCollectionUi.CAPABILITY_NOT_ADVERTISED_NOTE}"
                },
            )
            add(
                "Supported reports: " + if (caps.supportedReports.isEmpty()) {
                    "None advertised"
                } else {
                    sanitizeShareLine(
                        caps.supportedReports.sorted().joinToString(", "),
                        MAX_REPORT_LINE_CHARS,
                    )
                },
            )
        }
        sections += CapabilitySection("Reports", reportLines)

        sections += CapabilitySection(
            "WebDAV methods",
            listOf(
                "LOCK: ${yesNo(caps.lockSupported)}",
                "UNLOCK: ${yesNo(caps.unlockSupported)}",
                "COPY: ${yesNo(caps.copySupported)}",
                "MOVE: ${yesNo(caps.moveSupported)}",
                "COPY + MOVE: ${if (caps.copyMoveSupported) "Supported" else "Not both advertised"}",
                "MKCOL: ${yesNo(caps.mkcolSupported)}",
                "PUT: ${yesNo(caps.putSupported)}",
                "DELETE: ${yesNo(caps.deleteSupported)}",
            ),
        )

        sections += CapabilitySection(
            "Locking (advisory)",
            listOf(
                "Exclusive write lock (supportedlock): " + when (caps.exclusiveWriteLockSupported) {
                    true -> "Supported"
                    false -> "Not advertised"
                    null -> "Unknown (not probed)"
                },
                "Shared write lock (supportedlock): " + when (caps.sharedWriteLockSupported) {
                    true -> "Supported"
                    false -> "Not advertised"
                    null -> "Unknown (not probed)"
                },
                "Lock discovery (lockdiscovery property): " + when (caps.lockDiscoverySupported) {
                    true -> "Supported (PROPFIND property returned)"
                    false -> "Unavailable (404/absent/malformed)"
                    null -> "Unknown (not probed)"
                },
                "Lock coordination: " + if (caps.lockCoordinationSupported) {
                    "Advertised (exclusive write + lockdiscovery + UNLOCK); advisory only"
                } else {
                    "Not proven (requires exclusive write + lockdiscovery + UNLOCK); advisory only"
                },
                "Engine lock coordination is not used by sync engine (advisory only; research/deferred).",
            ),
        )

        sections += CapabilitySection(
            "Advanced capabilities",
            listOf(
                "Partial PUT: " + when (caps.partialPutSupported) {
                    true -> "Supported"
                    false -> "Not advertised"
                    null -> "Unknown (not safely discoverable)"
                },
                "Digest/checksum: " + when (caps.digestChecksumSupported) {
                    true -> "Supported"
                    false -> "Not advertised"
                    null -> "Unknown (no standard advertisement probed)"
                },
            ),
        )

        if (caps.quotaSupported || caps.quotaAvailableBytes != null || caps.quotaUsedBytes != null) {
            sections += CapabilitySection(
                "Quota",
                quotaLines(caps).ifEmpty {
                    listOf(
                        "Available: Not reported",
                        "Used: Not reported",
                        QUOTA_REPORTED_LABEL,
                    )
                },
            )
        }

        if (caps.notes.isNotEmpty()) {
            sections += CapabilitySection("Notes", capReportLines(caps.notes))
        }
        if (caps.errors.isNotEmpty()) {
            sections += CapabilitySection("Errors", capReportLines(caps.errors))
        }

        val sanitizedSections = sections.map { section ->
            CapabilitySection(
                title = sanitizeShareLine(section.title, MAX_REPORT_LINE_CHARS),
                lines = section.lines.map { sanitizeShareLine(it, MAX_REPORT_LINE_CHARS) },
            )
        }
        return CapabilitySummary(
            sections = sanitizedSections,
            recommendations = recommendedActions(caps),
            presetRecommendations = presetRecommendationLines(caps),
        )
    }

    /**
     * Pure quota lines shared by the capability report/share text and settings
     * UI. Returns empty when the capability report has no quota metadata.
     */
    fun quotaLines(caps: ServerCapabilities?): List<String> {
        val quota = QuotaResult.fromCapabilities(caps) ?: return emptyList()
        return buildList {
            add("Available: ${quota.availableBytes?.let(Quota::formatBytes) ?: "Not reported"}")
            add("Used: ${quota.usedBytes?.let(Quota::formatBytes) ?: "Not reported"}")
            quota.usedPercent?.let { add("Used percent: ${Quota.formatPercent(it)}") }
            add(QUOTA_REPORTED_LABEL)
        }
    }

    /**
     * Compact quota presentation for server cards/forms. Includes the explicit
     * "reported at last connection test" label via [QuotaPresentation.labeledSummary];
     * values are formatted as IEC bytes. Null when no persisted quota metadata.
     */
    fun quotaPresentation(caps: ServerCapabilities?): QuotaPresentation? {
        val quota = QuotaResult.fromCapabilities(caps) ?: return null
        val availableText = quota.availableBytes?.let(Quota::formatBytes)
        val usedText = quota.usedBytes?.let(Quota::formatBytes)
        val percentText = quota.usedPercent?.let(Quota::formatPercent)
        val parts = buildList {
            if (availableText != null) add("$availableText available")
            if (usedText != null) add("$usedText used")
            if (percentText != null) add("$percentText used")
            if (isEmpty()) add("quota reported, values unavailable")
        }
        return QuotaPresentation(
            availableText = availableText,
            usedText = usedText,
            percentText = percentText,
            summary = parts.joinToString(" · "),
        )
    }

    /** DAV-13 pure preset helpers for the server settings UI/dialogs. */
    fun activePresetSummary(profile: ServerProfile): String = ServerPresets.activeSummary(profile)

    fun presetState(profile: ServerProfile) = ServerPresets.detect(profile)

    fun presetChanges(profile: ServerProfile, preset: ServerPreset): List<String> =
        ServerPresets.changeDescriptions(profile, preset)

    fun presetConfirmationText(profile: ServerProfile, preset: ServerPreset): String =
        ServerPresets.confirmationText(profile, preset)

    /** Exact active limits that would remain after applying [preset] to [profile]. */
    fun presetResultingLimits(profile: ServerProfile, preset: ServerPreset): List<String> =
        ServerPresets.resultingActiveLimits(profile, preset)

    /** Resulting detected preset state after applying [preset] to [profile]. */
    fun presetResultingState(profile: ServerProfile, preset: ServerPreset) =
        ServerPresets.resultingState(profile, preset)

    fun presetRecommendationLines(
        caps: ServerCapabilities,
        profile: ServerProfile? = null,
    ): List<String> = ServerPresets.recommendations(caps, profile).map { recommendation ->
        "${recommendation.title}: ${recommendation.reason}"
    }

    fun recommendedPresets(
        caps: ServerCapabilities,
        profile: ServerProfile? = null,
    ): List<ServerPreset> =
        ServerPresets.recommendations(caps, profile).mapNotNull { ServerPresets.byId(it.presetId) }

    fun recommendedActions(caps: ServerCapabilities): List<String> = buildList {
        // Only recommend weak-ETag compatibility when an ETag was actually
        // observed as weak/missing/malformed; unknown (null) is not evidence.
        if (caps.etagSupported == false || caps.etagStrength == EtagStrength.WEAK) {
            add(
                "ETags are weak, missing or unusable on this server. In each folder rule enable " +
                    "\"Allow weak/missing ETag servers\" so safe replacement fallbacks can run.",
            )
        }
        if (!caps.depth0Supported) {
            add(
                if (caps.depth1Supported) {
                    "The server does not support PROPFIND Depth 0, so fast per-file stat checks are " +
                        "unavailable. Depth 1 listings work, so sync remains compatible but may use " +
                        "listing metadata and fall back more often."
                } else {
                    "PROPFIND Depth 0 and the Depth 1 fallback both failed. Check the Base URL, " +
                        "credentials and WebDAV support before syncing."
                },
            )
        }
        if (!caps.syncCollectionSupported) {
            add(
                "The server does not advertise sync-collection, so full folder listings are used; " +
                    "per-rule Incremental sync skips token and REPORT requests. This is supported but can " +
                    "be slower on large folders.",
            )
        }
        val anyLockingAdvertised = caps.lockSupported ||
            caps.unlockSupported ||
            caps.exclusiveWriteLockSupported == true ||
            caps.sharedWriteLockSupported == true ||
            caps.lockDiscoverySupported == true
        if (caps.lockCoordinationSupported) {
            add(
                "The server advertises full lock coordination (UNLOCK, exclusive write lock and " +
                    "lockdiscovery). Locking is advisory and not used by sync engine; engine lock " +
                    "coordination remains research/deferred, and concurrent-change protection relies on " +
                    "ETag conditional requests.",
            )
        } else if (!anyLockingAdvertised) {
            add(
                "The server does not advertise locking. Concurrent-change protection relies on " +
                    "ETag conditional requests.",
            )
        } else {
            add(
                "The server advertises some locking, but full lock coordination is not proven " +
                    "(requires UNLOCK, exclusive write lock and lockdiscovery). Locking is advisory and " +
                    "not used by sync engine; concurrent-change protection relies on ETag " +
                    "conditional requests.",
            )
        }
        if (!caps.copySupported) {
            add("The server does not advertise COPY; server-side copy/duplicate actions may be unavailable.")
        }
        if (!caps.moveSupported) {
            add("The server does not advertise MOVE; moving files to remote trash may be unavailable.")
        }
        if (caps.errors.isNotEmpty()) {
            add("The capability probe reported errors. Review the Errors section before syncing.")
        }
    }

    /**
     * Pure share/copy text builder for the capability report. Contains only
     * allowlisted structured capability metadata and static recommendations:
     * server-controlled free text (raw `Server`/`MS-Author-Via` values,
     * probe notes/errors such as redirect `Location` URLs/userinfo/paths, and
     * non-standard method/report tokens) is omitted or reduced to safe
     * booleans/counts. The optional caller-supplied display [serverName] is
     * strictly redacted (URLs/hosts/paths/emails) and bounded, so pass a
     * non-sensitive name. Every line additionally passes [LogRedaction] at
     * STRICT, Unicode format/bidi controls and line/paragraph separators are
     * stripped, C0/DEL/C1 controls and whitespace are collapsed, and
     * truncation is surrogate-safe and bounded. Clipboard/share aliases use
     * this same pipeline.
     */
    fun buildShareText(
        caps: ServerCapabilities,
        serverName: String? = null,
        probedAtEpochMs: Long? = null,
    ): String {
        val summary = capabilitySummary(shareSafeCapabilities(caps))
        val out = StringBuilder()
        fun appendLine(raw: String, maxChars: Int = MAX_REPORT_LINE_CHARS) {
            if (out.length >= MAX_REPORT_TOTAL_CHARS + MAX_REPORT_LINE_CHARS) return
            out.append(sanitizeShareLine(raw, maxChars)).append('\n')
        }
        fun appendBlank() {
            if (out.length < MAX_REPORT_TOTAL_CHARS + MAX_REPORT_LINE_CHARS) out.append('\n')
        }
        appendLine("WebDAV server capability report")
        if (!serverName.isNullOrBlank()) {
            appendLine("Server: ${sanitizeShareLine(serverName, MAX_SHARE_SERVER_NAME_CHARS)}")
        }
        probedAtEpochMs?.let {
            appendLine("Last probed: ${sanitizeShareLine(formatEpoch(it), MAX_REPORT_LINE_CHARS)}")
        }
        for (section in summary.sections) {
            appendBlank()
            appendLine(section.title)
            for (line in section.lines) appendLine(line)
        }
        if (summary.recommendations.isNotEmpty()) {
            appendBlank()
            appendLine("Recommended actions")
            for (action in summary.recommendations) appendLine("• $action")
        }
        return truncateSafe(out.toString().trimEnd(), MAX_REPORT_TOTAL_CHARS, "…")
    }

    /**
     * Maps probe output onto an allowlisted structured capability snapshot for
     * sharing: raw server headers become presence flags, notes/errors become
     * counts only, and non-standard advertised methods/reports are dropped.
     */
    private fun shareSafeCapabilities(caps: ServerCapabilities): ServerCapabilities {
        val safeMethods = caps.allowedMethods.filterTo(LinkedHashSet()) {
            it.uppercase(Locale.US) in SAFE_SHARE_METHODS
        }
        val safeReports = caps.supportedReports.filterTo(LinkedHashSet()) {
            it.lowercase(Locale.US) in SAFE_SHARE_REPORTS
        }
        val extraNotes = mutableListOf<String>()
        if (caps.allowedMethods.isNotEmpty() && safeMethods.isEmpty()) {
            extraNotes += "Non-standard advertised methods omitted from share."
        }
        if (caps.supportedReports.isNotEmpty() && safeReports.isEmpty()) {
            extraNotes += "Non-standard advertised reports omitted from share."
        }
        val safeNotes = buildList {
            if (caps.notes.isNotEmpty()) add("${caps.notes.size} observation(s) omitted from share.")
            addAll(extraNotes)
        }
        val safeErrors = if (caps.errors.isEmpty()) {
            emptyList()
        } else {
            listOf("${caps.errors.size} probe error(s) omitted from share.")
        }
        return caps.copy(
            serverHeader = if (caps.serverHeader.isNullOrBlank()) null else "Advertised",
            msAuthorVia = if (caps.msAuthorVia.isNullOrBlank()) null else "Advertised",
            allowedMethods = safeMethods,
            supportedReports = safeReports,
            notes = safeNotes,
            errors = safeErrors,
        )
    }

    /** Alias for clipboard copy actions; see [buildShareText]. */
    fun capabilityReportClipboardText(
        caps: ServerCapabilities,
        serverName: String? = null,
        probedAtEpochMs: Long? = null,
    ): String = capabilityReportShareText(caps, serverName, probedAtEpochMs)

    /** Alias for share actions; see [buildShareText]. */
    fun capabilityReportShareText(
        caps: ServerCapabilities,
        serverName: String? = null,
        probedAtEpochMs: Long? = null,
    ): String = buildShareText(caps, serverName, probedAtEpochMs)

    const val CAPABILITY_REPORT_CLIP_LABEL = "WebDAV capability report"
    const val CAPABILITY_REPORT_SHARE_TITLE = "Share capability report"

    /** Copy/Share buttons are hidden when no capability report exists. */
    fun capabilityReportActionUi(caps: ServerCapabilities?): CapabilityReportActionUi =
        CapabilityReportActionUi(
            visible = caps != null,
            copyLabel = "Copy",
            copyContentDescription = "Copy capability report",
            shareLabel = "Share",
            shareContentDescription = "Share capability report",
        )

    /** Feedback strings contain static text only (never report/server data). */
    fun capabilityReportCopiedFeedback(): String = "Copied"

    fun capabilityReportCopyFailureFeedback(): String = "Could not copy capability report."

    fun capabilityReportShareFallbackFeedback(): String =
        "Could not open share sheet. Report copied instead."

    fun capabilityReportShareFailureFeedback(): String =
        "Could not share or copy capability report."

    private fun sanitizeShareLine(raw: String, maxChars: Int): String {
        val boundedRaw = capInputSafe(raw, MAX_SHARE_SOURCE_CHARS)
        val redacted = LogRedaction.redactText(boundedRaw, LogRedactionLevel.STRICT)
        val stripped = stripUnsafeShareControls(redacted)
        // Strip then redact again so invisible controls cannot split a URL/secret.
        val cleaned = LogRedaction.redactText(stripped, LogRedactionLevel.STRICT)
        return truncateSafe(stripUnsafeShareControls(cleaned).trim(), maxChars, "…")
    }

    private fun capInputSafe(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        if (end > 0 && Character.isLowSurrogate(text[end])) end--
        return text.substring(0, end)
    }

    /**
     * Removes Unicode format/bidi controls (including LRM/RLM/ALM/isolate
     * overrides), replaces unpaired surrogates with U+FFFD, and collapses
     * C0/DEL/C1 controls and Unicode whitespace/line+paragraph separators.
     */
    private fun stripUnsafeShareControls(text: String): String {
        val out = StringBuilder(minOf(text.length, MAX_SHARE_SOURCE_CHARS))
        var pendingSpace = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(ch)
                    out.append(text[i + 1])
                    i += 2
                    continue
                }
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append('\uFFFD')
                i++
                continue
            }
            if (Character.isLowSurrogate(ch)) {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append('\uFFFD')
                i++
                continue
            }
            val code = ch.code
            val formatControl = Character.getType(ch) == Character.FORMAT.toInt() ||
                ch == '\u061C' || ch == '\u180E'
            val whitespaceOrControl = code < 0x20 || code == 0x7F || code in 0x80..0x9F ||
                code == 0x2028 || code == 0x2029 ||
                Character.isWhitespace(ch) || Character.isSpaceChar(ch)
            when {
                formatControl -> Unit
                whitespaceOrControl -> if (out.isNotEmpty()) pendingSpace = true
                else -> {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(ch)
                }
            }
            i++
        }
        return out.toString()
    }

    private fun truncateSafe(text: String, maxChars: Int, ellipsis: String): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars <= ellipsis.length) return ellipsis.take(maxChars)
        var end = maxChars - ellipsis.length
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        if (end > 0 && end < text.length && Character.isLowSurrogate(text[end])) end--
        var prefix = text.substring(0, end)
        val lastOpen = prefix.lastIndexOf('<')
        val lastClose = prefix.lastIndexOf('>')
        if (lastOpen > lastClose) prefix = prefix.substring(0, lastOpen).trimEnd()
        return prefix + ellipsis
    }

    fun yesNo(value: Boolean): String = if (value) "Supported" else "Not advertised"

    fun formatBytes(bytes: Long): String = Quota.formatBytes(bytes)

    fun formatEpoch(epochMs: Long): String =
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(epochMs))

    fun certificateLines(info: CertificateInfo): List<Pair<String, String>> = listOf(
        "Subject" to info.subject,
        "Issuer" to info.issuer,
        "Valid from" to formatEpoch(info.notBeforeEpochMs),
        "Expires" to formatEpoch(info.notAfterEpochMs),
        "SHA-256 fingerprint" to info.sha256Fingerprint,
    )

    /** Caps/sanitizes/strictly redacts server-controlled notes/errors for the report. */
    fun capReportLines(lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val capped = mutableListOf<String>()
        var total = 0
        var truncated = false
        for (raw in lines) {
            if (capped.size >= MAX_REPORT_LINES) {
                truncated = true
                break
            }
            val clean = sanitizeShareLine(raw, MAX_REPORT_LINE_CHARS)
            val remaining = MAX_REPORT_TOTAL_CHARS - total
            if (remaining <= 0) {
                truncated = true
                break
            }
            val bounded = if (clean.length > remaining) {
                truncateSafe(clean, remaining, "…")
            } else {
                clean
            }
            capped += bounded
            total += bounded.length + 2
        }
        if (truncated) {
            val marker = "… more entries omitted"
            if (capped.size >= MAX_REPORT_LINES && capped.isNotEmpty()) {
                capped.removeAt(capped.lastIndex)
            }
            while (capped.isNotEmpty() &&
                capped.joinToString("\n").length + marker.length + 1 > MAX_REPORT_TOTAL_CHARS
            ) {
                capped.removeAt(capped.lastIndex)
            }
            if (capped.joinToString("\n").length + marker.length + 1 <= MAX_REPORT_TOTAL_CHARS) {
                capped += marker
            }
        }
        return capped
    }

    /** Reads a stream with a strict byte cap and cooperative cancellation check. */
    fun readStreamCapped(
        input: InputStream,
        maxBytes: Int,
        checkCancelled: () -> Boolean = { false },
    ): ByteArray {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buffer = ByteArray(8 * 1024)
        while (true) {
            if (checkCancelled()) throw CancellationException("File read cancelled")
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) {
                throw java.io.IOException("Selected file is too large (limit ${maxBytes / 1024} KiB).")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Stable fingerprint of every server-config field that affects wire
     * behavior (URL/auth/transport/TLS/proxy and secrets in memory). Used to
     * tie a capability report and connection-test verification to the exact
     * config that produced it.
     */
    fun draftConfigFingerprint(draft: ServerFormDraft): String {
        val normalizedUrl = WebDavUrl.validateAndNormalize(draft.url.trim()).normalized
            ?: draft.url.trim().trimEnd('/')
        val proxyType = draft.proxyType.trim().uppercase(Locale.US)
        val effectiveProxyPassword = if (proxyType.isNotEmpty() && draft.proxyUsername.trim().isNotEmpty()) {
            draft.proxyPassword.ifBlank { draft.storedProxyPassword.orEmpty() }
        } else {
            ""
        }
        val effectivePassword = draft.typedPassword.ifBlank { draft.storedPassword.orEmpty() }
        val payload = listOf(
            normalizedUrl,
            draft.username.trim(),
            effectivePassword,
            draft.auth.name,
            draft.pinnedCertSha256.trim().lowercase(Locale.US),
            draft.connectTimeoutText.trim(),
            draft.readTimeoutText.trim(),
            draft.writeTimeoutText.trim(),
            draft.attemptsText.trim(),
            draft.expectContinue.toString(),
            draft.http2Enabled.toString(),
            draft.requireHttps.toString(),
            draft.customCaPem.trim(),
            draft.clientP12Base64.orEmpty(),
            draft.clientCertPassword,
            proxyType,
            draft.proxyHost.trim(),
            draft.proxyPort.trim(),
            draft.proxyUsername.trim(),
            effectiveProxyPassword,
        ).joinToString("\u001f")
        return MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Fingerprint of an already-saved profile using decrypted stored secrets. */
    fun existingConfigFingerprint(
        profile: ServerProfile,
        storedPassword: String?,
        storedClientP12: String?,
        storedClientCertPassword: String,
        storedProxyPassword: String?,
    ): String = draftConfigFingerprint(
        ServerFormDraft(
            existing = profile,
            url = profile.baseUrl,
            username = profile.username,
            typedPassword = "",
            storedPassword = storedPassword,
            storedPasswordUnreadable = false,
            auth = profile.auth,
            pinnedCertSha256 = profile.pinnedCertSha256,
            connectTimeoutText = profile.connectTimeoutSeconds.toString(),
            readTimeoutText = profile.readTimeoutSeconds.toString(),
            writeTimeoutText = profile.writeTimeoutSeconds.toString(),
            attemptsText = profile.maxRequestAttempts.toString(),
            expectContinue = profile.expectContinue,
            http2Enabled = profile.http2Enabled,
            requireHttps = profile.requireHttps,
            customCaPem = profile.customCaPem.orEmpty(),
            clientP12Base64 = storedClientP12,
            clientCertPassword = storedClientCertPassword,
            storedClientP12 = storedClientP12,
            storedClientCertPassword = storedClientCertPassword,
            certStoredUnreadable = false,
            clientCertRemoved = false,
            proxyType = profile.proxyType.orEmpty(),
            proxyHost = profile.proxyHost.orEmpty(),
            proxyPort = profile.proxyPort?.toString().orEmpty(),
            proxyUsername = profile.proxyUsername.orEmpty(),
            proxyPassword = "",
            storedProxyPassword = storedProxyPassword,
            proxyStoredUnreadable = false,
        ),
    )

    /**
     * Pure form validation/CA and PKCS#12 parsing. Safe to run on
     * Dispatchers.IO; never touches Android/Compose state.
     */
    fun validateFormDraft(draft: ServerFormDraft): ServerFormValidation {
        val urlV = draft.url.trim()
        val userV = draft.username.trim()
        val parsedUrl = WebDavUrl.validateAndNormalize(urlV)
        if (parsedUrl.error != null || parsedUrl.normalized == null) {
            val error = parsedUrl.error ?: "Enter a valid Base URL."
            return ServerFormValidation(snapshot = null, urlError = parsedUrl.error, statusMessage = error)
        }
        if (userV.isBlank()) {
            return ServerFormValidation(snapshot = null, statusMessage = "Enter the username.")
        }
        val needsPassword = draft.existing == null ||
            draft.existing.encryptedPassword.isEmpty() ||
            draft.storedPasswordUnreadable
        if (draft.typedPassword.isBlank() && needsPassword) {
            return ServerFormValidation(snapshot = null, statusMessage = "Enter the server password.")
        }
        val pwForTest = draft.typedPassword.ifBlank { draft.storedPassword ?: "" }
        if (pwForTest.isEmpty()) {
            return ServerFormValidation(snapshot = null, statusMessage = "Enter the server password.")
        }

        val transportV = parseTransport(
            draft.connectTimeoutText,
            draft.readTimeoutText,
            draft.writeTimeoutText,
            draft.attemptsText,
            draft.expectContinue,
            draft.http2Enabled,
            draft.requireHttps,
        )
        if (transportV.inputs == null) {
            val error = transportV.error ?: "Check the transport settings."
            return ServerFormValidation(
                snapshot = null,
                transportError = transportV.error,
                statusMessage = error,
            )
        }

        val proxyV = parseProxy(
            draft.proxyType.ifEmpty { null },
            draft.proxyHost,
            draft.proxyPort,
            draft.proxyUsername,
        )
        if (proxyV.inputs == null) {
            val error = proxyV.error ?: "Check the proxy settings."
            return ServerFormValidation(
                snapshot = null,
                transportError = transportV.error,
                proxyError = proxyV.error,
                statusMessage = error,
            )
        }
        val proxyInputs = proxyV.inputs
        var proxyPasswordForUse: String? = null
        if (proxyInputs.type != null && proxyInputs.username != null) {
            proxyPasswordForUse = when {
                draft.proxyPassword.isNotBlank() -> draft.proxyPassword
                draft.proxyStoredUnreadable -> {
                    val error = "Saved proxy password for this server cannot be read on this device — " +
                        "re-enter it in Servers or turn the proxy off."
                    return ServerFormValidation(
                        snapshot = null,
                        transportError = transportV.error,
                        proxyError = error,
                        tlsError = null,
                        statusMessage = error,
                    )
                }
                draft.storedProxyPassword != null -> draft.storedProxyPassword
                else -> null
            }
        }

        val caRaw = draft.customCaPem.trim().takeIf { it.isNotEmpty() }
        val canonicalCa = if (caRaw != null) {
            try {
                TlsCertificates.normalizeCustomCaPem(caRaw)
            } catch (e: Exception) {
                val error = e.message ?: "Invalid custom CA certificate."
                return ServerFormValidation(
                    snapshot = null,
                    transportError = transportV.error,
                    proxyError = proxyV.error,
                    tlsError = error,
                    statusMessage = error,
                )
            }
        } else {
            null
        }
        if (draft.certStoredUnreadable && draft.clientP12Base64 == null && !draft.clientCertRemoved) {
            val error = "Saved client certificate cannot be read on this device " +
                "(Android Keystore keys are device-bound). Import the .p12/.pfx file again or remove it."
            return ServerFormValidation(
                snapshot = null,
                transportError = transportV.error,
                proxyError = proxyV.error,
                tlsError = error,
                statusMessage = error,
            )
        }
        val p12V = draft.clientP12Base64
        if (p12V != null) {
            try {
                // Full validation: PKCS#12 load + private key + KMF init.
                TlsCertificates.validateClientCertificate(p12V, draft.clientCertPassword)
            } catch (e: Exception) {
                val error = e.message ?: "Invalid client certificate."
                return ServerFormValidation(
                    snapshot = null,
                    transportError = transportV.error,
                    proxyError = proxyV.error,
                    tlsError = error,
                    statusMessage = error,
                )
            }
        }

        return ServerFormValidation(
            snapshot = ServerFormSnapshot(
                url = parsedUrl.normalized,
                username = userV,
                password = pwForTest,
                passwordChanged = draft.typedPassword.isNotBlank(),
                auth = draft.auth,
                pinnedCertSha256 = draft.pinnedCertSha256,
                customCaPem = canonicalCa,
                clientP12Base64 = p12V,
                clientCertPassword = if (p12V != null) draft.clientCertPassword else null,
                proxyType = proxyInputs.type,
                proxyHost = proxyInputs.host,
                proxyPort = proxyInputs.port,
                proxyUsername = proxyInputs.username,
                proxyPassword = proxyPasswordForUse,
                transport = transportV.inputs,
            ),
        )
    }

    /**
     * Resolves which capability report to persist on save. A pending report
     * is used only when its fingerprint still matches the final validated
     * config; a stale pending report clears stale stored reports. With no
     * pending report, an existing report is preserved only if the config is
     * unchanged from the loaded profile.
     */
    fun resolveCapabilitiesForSave(
        pending: PendingCapability?,
        finalFingerprint: String,
        existingFingerprint: String?,
        existingCaps: ServerCapabilities?,
        existingAtEpochMs: Long?,
    ): ResolvedCapabilities {
        if (pending != null) {
            return if (pending.fingerprint == finalFingerprint) {
                ResolvedCapabilities(pending.caps, pending.probedAt)
            } else {
                ResolvedCapabilities(null, null)
            }
        }
        if (existingCaps != null && existingFingerprint != null && existingFingerprint == finalFingerprint) {
            return ResolvedCapabilities(existingCaps, existingAtEpochMs)
        }
        return ResolvedCapabilities(null, null)
    }

    /**
     * Parses transport fields, clamping ranges exactly like the client
     * (timeouts 1..600 s, max request attempts 1..10). Non-numeric/blank
     * fields are errors.
     */
    fun parseTransport(
        connectText: String,
        readText: String,
        writeText: String,
        attemptsText: String,
        expectContinue: Boolean,
        http2Enabled: Boolean,
        requireHttps: Boolean,
    ): TransportValidation {
        val connect = parseClampedInt(
            connectText,
            "Connect timeout",
            WebDavClient.MIN_TIMEOUT_SECONDS,
            WebDavClient.MAX_TIMEOUT_SECONDS,
        )
        val read = parseClampedInt(
            readText,
            "Read timeout",
            WebDavClient.MIN_TIMEOUT_SECONDS,
            WebDavClient.MAX_TIMEOUT_SECONDS,
        )
        val write = parseClampedInt(
            writeText,
            "Write timeout",
            WebDavClient.MIN_TIMEOUT_SECONDS,
            WebDavClient.MAX_TIMEOUT_SECONDS,
        )
        val attempts = parseClampedInt(
            attemptsText,
            "Max request attempts",
            WebDavClientConfig.MIN_REQUEST_ATTEMPTS,
            WebDavClientConfig.MAX_REQUEST_ATTEMPTS,
        )
        val errors = listOfNotNull(connect.second, read.second, write.second, attempts.second)
        if (errors.isNotEmpty()) {
            return TransportValidation(null, errors.joinToString("\n"))
        }
        return TransportValidation(
            inputs = TransportInputs(
                connectTimeoutSeconds = connect.first!!,
                readTimeoutSeconds = read.first!!,
                writeTimeoutSeconds = write.first!!,
                maxRequestAttempts = attempts.first!!,
                expectContinue = expectContinue,
                http2Enabled = http2Enabled,
                requireHttps = requireHttps,
            ),
            error = null,
        )
    }

    private fun parseClampedInt(text: String, label: String, min: Int, max: Int): Pair<Int?, String?> {
        val raw = text.trim()
        if (raw.isEmpty()) return null to "$label is required ($min–$max)."
        val parsed = raw.toIntOrNull() ?: return null to "$label must be a whole number ($min–$max)."
        return parsed.coerceIn(min, max) to null
    }

    /** Validates proxy form fields using the same rules as [ProxyConfig]. */
    fun parseProxy(
        type: String?,
        hostText: String,
        portText: String,
        usernameText: String,
    ): ProxyValidation {
        val normalizedType = type?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val host = hostText.trim()
        val username = usernameText.trim().takeIf { it.isNotEmpty() }
        if (normalizedType == null) {
            val portValue = if (portText.isBlank()) null else portText.trim().toIntOrNull()
            val error = when {
                portText.isNotBlank() && portValue == null ->
                    "Proxy port must be a whole number (${ProxyConfig.MIN_PORT}–${ProxyConfig.MAX_PORT})."
                else -> ProxyConfig.validate(null, host, portValue, username)
            }
            if (error != null) return ProxyValidation(null, error)
            return ProxyValidation(ProxyInputs(null, null, null, null), null)
        }
        if (normalizedType != ProxyConfig.TYPE_HTTP && normalizedType != ProxyConfig.TYPE_SOCKS) {
            return ProxyValidation(null, "Unsupported proxy type \"$normalizedType\" — use HTTP or SOCKS.")
        }
        val portValue = if (portText.isBlank()) null else portText.trim().toIntOrNull()
        if (portText.isNotBlank() && portValue == null) {
            return ProxyValidation(
                null,
                "Proxy port must be a whole number (${ProxyConfig.MIN_PORT}–${ProxyConfig.MAX_PORT}).",
            )
        }
        val error = ProxyConfig.validate(normalizedType, host, portValue, username)
        if (error != null) return ProxyValidation(null, error)
        return ProxyValidation(
            ProxyInputs(
                type = normalizedType,
                host = host,
                port = portValue,
                username = username,
            ),
            null,
        )
    }
}
