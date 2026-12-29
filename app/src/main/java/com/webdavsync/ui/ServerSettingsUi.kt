package com.webdavsync.ui

import com.webdavsync.data.ServerProfile
import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.EtagStrength
import com.webdavsync.sync.ProxyConfig
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One titled block of the server capability/health report. */
data class CapabilitySection(val title: String, val lines: List<String>)

/** Presentation model for the persisted capability report. */
data class CapabilitySummary(
    val sections: List<CapabilitySection>,
    val recommendations: List<String>,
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

/** Pure UI helpers (no Android imports; unit-testable on the JVM). */
object ServerSettingsUi {

    fun capabilitySummary(caps: ServerCapabilities): CapabilitySummary {
        val sections = mutableListOf<CapabilitySection>()

        val serverLines = buildList {
            add("Server header: ${caps.serverHeader ?: "Not advertised"}")
            if (!caps.msAuthorVia.isNullOrBlank()) add("MS-Author-Via: ${caps.msAuthorVia}")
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
                    caps.allowedMethods.sorted().joinToString(", ")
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
                    "Supported"
                } else {
                    "Not advertised (full listings will be used)"
                },
            )
            add(
                "Supported reports: " + if (caps.supportedReports.isEmpty()) {
                    "None advertised"
                } else {
                    caps.supportedReports.sorted().joinToString(", ")
                },
            )
        }
        sections += CapabilitySection("Reports", reportLines)

        sections += CapabilitySection(
            "WebDAV methods",
            listOf(
                "LOCK: ${yesNo(caps.lockSupported)}",
                "COPY: ${yesNo(caps.copySupported)}",
                "MOVE: ${yesNo(caps.moveSupported)}",
                "MKCOL: ${yesNo(caps.mkcolSupported)}",
                "PUT: ${yesNo(caps.putSupported)}",
                "DELETE: ${yesNo(caps.deleteSupported)}",
            ),
        )

        if (caps.quotaSupported || caps.quotaAvailableBytes != null || caps.quotaUsedBytes != null) {
            sections += CapabilitySection(
                "Quota",
                listOf(
                    "Available: ${caps.quotaAvailableBytes?.let(::formatBytes) ?: "Not reported"}",
                    "Used: ${caps.quotaUsedBytes?.let(::formatBytes) ?: "Not reported"}",
                ),
            )
        }

        if (caps.notes.isNotEmpty()) {
            sections += CapabilitySection("Notes", caps.notes)
        }
        if (caps.errors.isNotEmpty()) {
            sections += CapabilitySection("Errors", caps.errors)
        }

        return CapabilitySummary(
            sections = sections,
            recommendations = recommendedActions(caps),
        )
    }

    fun recommendedActions(caps: ServerCapabilities): List<String> = buildList {
        if (caps.etagSupported != true || caps.etagStrength == EtagStrength.WEAK) {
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
                "The server does not advertise sync-collection. Sync uses full folder listings; " +
                    "this is supported but can be slower on large folders.",
            )
        }
        if (caps.errors.isNotEmpty()) {
            add("The capability probe reported errors. Review the Errors section before syncing.")
        }
    }

    fun yesNo(value: Boolean): String = if (value) "Supported" else "Not advertised"

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "Unknown"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var unitIndex = -1
        while (value >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        return String.format(Locale.US, "%.1f %s", value, units[unitIndex])
    }

    fun formatEpoch(epochMs: Long): String =
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(epochMs))

    fun certificateLines(info: CertificateInfo): List<Pair<String, String>> = listOf(
        "Subject" to info.subject,
        "Issuer" to info.issuer,
        "Valid from" to formatEpoch(info.notBeforeEpochMs),
        "Expires" to formatEpoch(info.notAfterEpochMs),
        "SHA-256 fingerprint" to info.sha256Fingerprint,
    )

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
