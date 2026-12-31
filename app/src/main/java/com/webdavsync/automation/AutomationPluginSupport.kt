package com.webdavsync.automation

/**
 * Ephemeral unlock-gate session state for the plugin editor. Held in an
 * Activity-scoped ViewModel (survives rotation/configuration changes, resets
 * on process death) instead of saved instance state so a restored
 * `alreadyUnlocked=true` can never bypass device-credential confirmation after
 * process death.
 */
data class PluginGateSession(
    val alreadyUnlocked: Boolean = false,
    val authFailed: Boolean = false,
) {
    fun afterAuthResult(success: Boolean): PluginGateSession =
        if (success) {
            PluginGateSession(alreadyUnlocked = true, authFailed = false)
        } else {
            copy(authFailed = true)
        }

    fun afterLaunchFailure(): PluginGateSession = copy(authFailed = true)
}

/**
 * Pure gate state for the exported plugin editor activity. When app lock is
 * enabled the activity requires a fresh system device-credential confirmation
 * before showing rule names or the editor; insecure/failed/cancelled states
 * fail closed and stay on a locked message.
 */
object AutomationPluginGate {
    const val LOADING_MESSAGE: String = "Loading plugin configuration…"
    const val LOCKED_MESSAGE: String =
        "App lock is enabled. Unlock with your device screen lock to open this plugin configuration."
    const val INSECURE_MESSAGE: String =
        "App lock is enabled but no secure device screen lock is configured. Plugin configuration is unavailable."
    const val FAILED_MESSAGE: String =
        "Unlock was cancelled or failed. Plugin configuration stays locked."
    const val UNAVAILABLE_MESSAGE: String =
        "App state or device screen lock is unavailable right now. Plugin configuration stays locked."

    enum class Phase {
        LOADING,
        NEED_UNLOCK,
        UNLOCKED,
        LOCKED,
    }

    fun phaseFor(
        settingsLoaded: Boolean,
        appLockEnabled: Boolean,
        deviceSecure: Boolean,
        alreadyUnlocked: Boolean,
    ): Phase = when {
        !settingsLoaded -> Phase.LOADING
        alreadyUnlocked -> Phase.UNLOCKED
        !appLockEnabled -> Phase.UNLOCKED
        !deviceSecure -> Phase.LOCKED
        else -> Phase.NEED_UNLOCK
    }

    fun onAuthResult(success: Boolean): Phase =
        if (success) Phase.UNLOCKED else Phase.LOCKED

    fun editorVisible(phase: Phase): Boolean = phase == Phase.UNLOCKED

    fun lockedMessage(phase: Phase, deviceSecure: Boolean, authFailed: Boolean): String? = when (phase) {
        Phase.LOCKED -> when {
            !deviceSecure -> INSECURE_MESSAGE
            authFailed -> FAILED_MESSAGE
            else -> UNAVAILABLE_MESSAGE
        }
        Phase.NEED_UNLOCK -> if (authFailed) FAILED_MESSAGE else LOCKED_MESSAGE
        else -> null
    }
}

/**
 * Pure bypass draft policy for the plugin editor. An incoming saved bundle
 * that already requests bypass must not pre-enable bypass or Save: bypass is
 * reset to false and a fresh explicit confirmation is required before the
 * editor can save. Declining resets to a safe non-bypass configuration.
 */
data class PluginBypassDraft(
    val bypass: Boolean,
    val requiresFreshConfirmation: Boolean,
) {
    val canSave: Boolean get() = !requiresFreshConfirmation
}

object AutomationPluginBypassPolicy {
    fun initial(request: PluginRequest?): PluginBypassDraft {
        val requested = when (request) {
            is PluginRequest.SyncRule -> request.bypassConditions
            is PluginRequest.SyncAll -> request.bypassConditions
            else -> false
        }
        return PluginBypassDraft(
            bypass = false,
            requiresFreshConfirmation = requested,
        )
    }

    fun confirmed(): PluginBypassDraft = PluginBypassDraft(
        bypass = true,
        requiresFreshConfirmation = false,
    )

    fun declined(): PluginBypassDraft = PluginBypassDraft(
        bypass = false,
        requiresFreshConfirmation = false,
    )

    fun disabled(): PluginBypassDraft = PluginBypassDraft(
        bypass = false,
        requiresFreshConfirmation = false,
    )

    fun requestEnable(current: PluginBypassDraft): PluginBypassDraft =
        current.copy(bypass = false)

    fun setEnabled(current: PluginBypassDraft, enabled: Boolean): PluginBypassDraft = when {
        enabled -> current.copy(bypass = true, requiresFreshConfirmation = false)
        else -> disabled()
    }
}

/**
 * Locale/Tasker/MacroDroid REQUEST_QUERY fast path: returns bounded
 * blurb/description for the supplied configured bundle without opening the
 * editor UI or exposing stored rule names.
 */
object PluginQueryResponder {
    const val FALLBACK_BLURB: String = "WebDAV Sync action"
    const val FALLBACK_DESCRIPTION: String =
        "No saved WebDAV Sync plugin configuration was supplied with this query."

    data class Response(
        val blurb: String,
        val description: String,
        val configured: Boolean,
    )

    fun respond(raw: Map<*, *>?): Response = when (val decode = PluginExtrasConverter.fromRaw(raw)) {
        is PluginDecodeResult.Success -> {
            val notice = PluginNoticeBuilder.build(decode.request)
            Response(
                blurb = notice.blurb,
                description = notice.description,
                configured = true,
            )
        }
        is PluginDecodeResult.Invalid -> Response(
            blurb = FALLBACK_BLURB,
            description = FALLBACK_DESCRIPTION,
            configured = false,
        )
    }
}
