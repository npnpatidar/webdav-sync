package com.webdavsync.sync

import com.webdavsync.data.ServerProfile

/**
 * One explicit server-compatibility preset (DAV-13). Applying a preset only
 * changes the fields it declares and copies every other profile field
 * unchanged. Presets are never applied automatically; the UI always shows the
 * exact field changes and residual risk for confirmation.
 */
data class ServerPreset(
    val id: String,
    val title: String,
    val description: String,
    val riskNote: String,
    /** Target value for [ServerProfile.allowWeakServerEtags], when managed. */
    val allowWeakServerEtags: Boolean? = null,
    /** Target value for [ServerProfile.http2Enabled], when managed. */
    val http2Enabled: Boolean? = null,
    /** Target value for [ServerProfile.disableDepth0Stat], when managed. */
    val disableDepth0Stat: Boolean? = null,
) {
    fun apply(profile: ServerProfile): ServerProfile = profile.copy(
        allowWeakServerEtags = allowWeakServerEtags ?: profile.allowWeakServerEtags,
        http2Enabled = http2Enabled ?: profile.http2Enabled,
        disableDepth0Stat = disableDepth0Stat ?: profile.disableDepth0Stat,
    )
}

/** Suggested preset derived from a capability report; informational only. */
data class PresetRecommendation(
    val presetId: String,
    val title: String,
    val reason: String,
    val riskNote: String,
)

/** Detected active preset/fields state for a profile. */
data class ServerPresetState(
    val presetId: String?,
    val title: String,
    val description: String,
    val riskNote: String?,
    /** True when the profile fields match a built-in preset exactly. */
    val isExactMatch: Boolean,
    /** Human-readable active limits/weakenings (never empty). */
    val activeLimits: List<String>,
)

/**
 * Capability-aware explicit server presets/fallbacks (DAV-13).
 *
 * Default profiles remain unchanged (`STANDARD`: strong ETag validation,
 * HTTP/2 allowed, Depth-0 stat enabled). Weak ETag compatibility and skipping
 * Depth-0 stat are explicit per-profile opt-ins only; no preset is applied
 * silently and no existing rule setting is rewritten. Weak compatibility is
 * inherited by rules of the profile unless already enabled on the rule.
 */
object ServerPresets {
    const val STANDARD_ID = "STANDARD"
    const val LEGACY_WEAK_ETAG_ID = "LEGACY_WEAK_ETAG"
    const val HTTP1_CONSERVATIVE_ID = "HTTP1_CONSERVATIVE"
    const val LEGACY_COMPAT_ID = "LEGACY_COMPAT"
    const val NO_DEPTH0_STAT_ID = "NO_DEPTH0_STAT"

    val STANDARD = ServerPreset(
        id = STANDARD_ID,
        title = "Standard (default)",
        description = "Strong ETags, conditional requests, HTTP/2 allowed and Depth-0 stat enabled.",
        riskNote = "No compatibility weakening. Servers with weak/missing ETags or broken Depth-0 " +
            "PROPFIND may fail closed on destructive operations.",
        allowWeakServerEtags = false,
        http2Enabled = true,
        disableDepth0Stat = false,
    )

    val LEGACY_WEAK_ETAG = ServerPreset(
        id = LEGACY_WEAK_ETAG_ID,
        title = "Weak ETag compatibility",
        description = "Allow weak/missing/unusable server ETags for rules using this server.",
        riskNote = "Weaker concurrent-change detection: remote edits made during a sync may go " +
            "undetected. Replaced/deleted copies still go to trash; cross-run resume still needs " +
            "a strong ETag. Default remains off (fail closed).",
        allowWeakServerEtags = true,
    )

    val HTTP1_CONSERVATIVE = ServerPreset(
        id = HTTP1_CONSERVATIVE_ID,
        title = "HTTP/1.1 only",
        description = "Disable HTTP/2 negotiation and force HTTP/1.1 for this server.",
        riskNote = "No HTTP/2-specific safety weakening; any other active compatibility limits " +
            "(for example weak ETag compatibility) remain in effect and are shown in the resulting " +
            "active limits. Some networks/servers are slower without HTTP/2.",
        http2Enabled = false,
    )

    val LEGACY_COMPAT = ServerPreset(
        id = LEGACY_COMPAT_ID,
        title = "Legacy server compatibility",
        description = "Enable weak ETag compatibility and force HTTP/1.1.",
        riskNote = "Weaker concurrent-change detection from weak ETag compatibility plus HTTP/1.1 " +
            "performance limits. Trash-backed replacements/deletes are still used; default remains off.",
        allowWeakServerEtags = true,
        http2Enabled = false,
    )

    val NO_DEPTH0_STAT = ServerPreset(
        id = NO_DEPTH0_STAT_ID,
        title = "No Depth-0 stat",
        description = "Skip Depth-0 per-file stat probes for servers that reject them.",
        riskNote = "Post-upload records have no ETag/mtime baseline until the next listing, so a " +
            "same-size remote edit made in that window may go undetected. Replace/delete " +
            "pre-mutation verification fails closed unless weak ETag compatibility is also enabled; " +
            "use only when the capability report shows Depth-0 failures.",
        disableDepth0Stat = true,
    )

    /** All built-in presets; order is display order. */
    val all: List<ServerPreset> = listOf(
        STANDARD,
        LEGACY_WEAK_ETAG,
        HTTP1_CONSERVATIVE,
        LEGACY_COMPAT,
        NO_DEPTH0_STAT,
    )

    fun byId(id: String?): ServerPreset? {
        val wanted = id?.trim()?.uppercase(java.util.Locale.US) ?: return null
        return all.firstOrNull { it.id == wanted }
    }

    fun apply(profile: ServerProfile, presetId: String): ServerProfile? =
        byId(presetId)?.apply(profile)

    /** Exact fields that applying [preset] would change on [profile]. */
    fun changeDescriptions(profile: ServerProfile, preset: ServerPreset): List<String> = buildList {
        preset.allowWeakServerEtags?.let { target ->
            if (profile.allowWeakServerEtags != target) {
                add(
                    "Allow weak/missing ETag servers: ${onOff(profile.allowWeakServerEtags)} → " +
                        onOff(target),
                )
            }
        }
        preset.http2Enabled?.let { target ->
            if (profile.http2Enabled != target) {
                add("HTTP/2: ${onOff(profile.http2Enabled)} → ${onOff(target)}")
            }
        }
        preset.disableDepth0Stat?.let { target ->
            if (profile.disableDepth0Stat != target) {
                add("Skip Depth-0 stat probes: ${onOff(profile.disableDepth0Stat)} → ${onOff(target)}")
            }
        }
    }

    /**
     * Resulting active compatibility limits after applying [preset] to
     * [profile] (including retained fields the preset does not manage and
     * combined weak-ETag + no-Depth-0 fallback notes).
     */
    fun resultingActiveLimits(profile: ServerProfile, preset: ServerPreset): List<String> {
        val next = preset.apply(profile)
        return buildList {
            addAll(detect(next).activeLimits)
            if (next.allowWeakServerEtags && next.disableDepth0Stat) {
                add(
                    "Combined fallback: weak/missing ETag compatibility is used for pre-mutation checks " +
                        "while Depth-0 stat probes are skipped (post-upload baselines come from the next listing).",
                )
            } else if (next.disableDepth0Stat) {
                add(
                    "Depth-0 stat skipped: post-upload baselines come from the next listing; replace/delete " +
                        "pre-mutation checks fail closed unless weak ETag compatibility is also enabled.",
                )
            }
            if (next.allowWeakServerEtags) {
                add("Weak-server compatibility remains active: remote edits during sync may be missed.")
            }
        }.distinct()
    }

    /** Resulting detected preset state after applying [preset] to [profile]. */
    fun resultingState(profile: ServerProfile, preset: ServerPreset): ServerPresetState =
        detect(preset.apply(profile))

    /** Confirmation text listing exact field changes, residual risk and resulting active limits. */
    fun confirmationText(profile: ServerProfile, preset: ServerPreset): String {
        val changes = changeDescriptions(profile, preset)
        val changeText = if (changes.isEmpty()) {
            "No field values change — this preset already matches the server settings."
        } else {
            changes.joinToString("\n") { "• $it" }
        }
        val limits = resultingActiveLimits(profile, preset).joinToString("; ")
        return "$changeText\n\nRisk / limits: ${preset.riskNote}\nResulting active limits: $limits"
    }

    /**
     * Detects the active preset/fields. Returns an exact built-in preset when
     * all managed flags match; otherwise a Custom state listing active limits.
     */
    fun detect(profile: ServerProfile): ServerPresetState {
        val weak = profile.allowWeakServerEtags
        val http2 = profile.http2Enabled
        val noStat = profile.disableDepth0Stat
        val exact: ServerPreset? = when {
            weak && !http2 && !noStat -> LEGACY_COMPAT
            weak && http2 && !noStat -> LEGACY_WEAK_ETAG
            !weak && !http2 && !noStat -> HTTP1_CONSERVATIVE
            !weak && http2 && noStat -> NO_DEPTH0_STAT
            !weak && http2 && !noStat -> STANDARD
            else -> null
        }
        val limits = buildList {
            if (weak) add("Weak/missing ETag compatibility enabled")
            if (!http2) add("HTTP/1.1 forced (HTTP/2 disabled)")
            if (noStat) add("Depth-0 stat probes skipped")
        }.ifEmpty { listOf("Standard safety: no compatibility weakening") }
        if (exact != null) {
            return ServerPresetState(
                presetId = exact.id,
                title = exact.title,
                description = exact.description,
                riskNote = exact.riskNote,
                isExactMatch = true,
                activeLimits = if (exact == STANDARD) limits else listOf(exact.riskNote),
            )
        }
        return ServerPresetState(
            presetId = null,
            title = "Custom compatibility settings",
            description = "Manual combination of server compatibility fields.",
            riskNote = limits.joinToString("; "),
            isExactMatch = false,
            activeLimits = limits,
        )
    }

    /** Full active-preset summary line for server cards/settings. */
    fun activeSummary(profile: ServerProfile): String {
        val state = detect(profile)
        return if (state.isExactMatch) {
            "Active preset: ${state.title}"
        } else {
            "Active preset: ${state.title} (${state.activeLimits.joinToString("; ")})"
        }
    }

    /**
     * Maps capability observations to suggested preset IDs. Never auto-applied;
     * unknown/null values never produce a suggestion. When [profile] is
     * supplied, already-active presets/no-op suggestions (no field would
     * change) are filtered out so callers can target the next applicable one.
     */
    fun recommendations(
        caps: ServerCapabilities,
        profile: ServerProfile? = null,
    ): List<PresetRecommendation> {
        val out = mutableListOf<PresetRecommendation>()
        fun add(preset: ServerPreset, reason: String) {
            if (profile != null && changeDescriptions(profile, preset).isEmpty()) return
            if (out.none { it.presetId == preset.id }) {
                out += PresetRecommendation(preset.id, preset.title, reason, preset.riskNote)
            }
        }
        val weakEtag = caps.etagSupported == false || caps.etagStrength == EtagStrength.WEAK
        if (weakEtag) {
            add(
                LEGACY_WEAK_ETAG,
                "Weak, missing or unusable ETags can block replace/delete propagation until " +
                    "weak-server compatibility is explicitly enabled.",
            )
        }
        val depth0Trouble = !caps.depth0Supported && caps.depth1Supported
        val errors = caps.errors
        val errorsLower = errors.map { it.lowercase(java.util.Locale.US) }
        if (depth0Trouble || errorsLower.any { it.contains("depth 0") || it.contains("depth0") }) {
            add(
                NO_DEPTH0_STAT,
                "Depth-0 PROPFIND/stat is unsupported or failing; Depth-1 listings can provide " +
                    "metadata while per-file stat probes are skipped.",
            )
        }
        if (errorsLower.any {
                it.contains("http/2") || it.contains("http2") || it.contains("h2") ||
                    it.contains("protocol")
            }
        ) {
            add(
                HTTP1_CONSERVATIVE,
                "Probe errors mention HTTP/2/protocol negotiation; forcing HTTP/1.1 may avoid them.",
            )
        }
        if (errorsLower.any { it.contains("etag") && (it.contains("weak") || it.contains("missing") || it.contains("malformed") || it.contains("unusable")) }) {
            add(
                LEGACY_WEAK_ETAG,
                "Probe errors mention weak/missing/unusable ETags.",
            )
        }
        if (errors.isNotEmpty() && out.isEmpty()) {
            add(
                HTTP1_CONSERVATIVE,
                "The capability probe reported errors; HTTP/1.1 is a conservative fallback to try.",
            )
        }
        return out
    }

    fun recommendedPresetIds(
        caps: ServerCapabilities,
        profile: ServerProfile? = null,
    ): List<String> = recommendations(caps, profile).map { it.presetId }.distinct()

    private fun onOff(value: Boolean): String = if (value) "On" else "Off"
}
