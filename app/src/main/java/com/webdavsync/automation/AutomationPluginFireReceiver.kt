package com.webdavsync.automation

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.webdavsync.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("DEPRECATION")
private fun Bundle.toPluginRawMap(): Map<*, *> {
    // Reject oversized bundles before keySet() copies every key. Android
    // Parcel already bounds the blob size; this enforces the stricter cap.
    if (BoundedKeys.exceedsLimit(size(), AutomationPlugin.MAX_BUNDLE_ENTRIES)) {
        return BoundedKeys.overflowMarker(AutomationPlugin.MAX_BUNDLE_ENTRIES)
    }
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching {
        BoundedKeys.take(keySet(), AutomationPlugin.MAX_BUNDLE_ENTRIES + 1)
    }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationPlugin.MAX_BUNDLE_ENTRIES + 1) break
        out[key] = runCatching { get(key) }.getOrNull()
    }
    return out
}

private class PluginPendingResultSink(
    private val pending: BroadcastReceiver.PendingResult,
) : AutomationResultSink {
    override fun setResult(resultCode: Int, resultData: String?) {
        pending.setResultCode(resultCode)
        pending.setResultData(resultData)
    }

    override fun finish() {
        pending.finish()
    }
}

private suspend fun safePluginAudit(
    store: Store?,
    caller: CallerIdentity,
    action: AutomationAction?,
    outcome: AuditOutcome,
    detail: String,
) {
    val targetStore = store ?: return
    withContext(NonCancellable) {
        runCatching {
            AutomationDispatcher.recordAudit(
                store = targetStore,
                caller = caller,
                action = action,
                outcome = outcome,
                detail = detail,
            )
        }
    }
}

/**
 * Locale/Tasker/MacroDroid FIRE_SETTING receiver (AUTO-04).
 *
 * Locale-style plugin hosts have no caller-authentication/signature protocol,
 * so the security controls are explicit user opt-in (AppSettings
 * automationPluginsEnabled, default false) plus explicit per-bundle approval:
 * only canonical bundles whose hash the user saved in the plugin editor are
 * accepted. When enabled any installed app can still replay an approved
 * bundle (documented limitation); unapproved/malformed/disabled requests are
 * rejected. Disabled/malformed/unapproved denials are audited at most once
 * per process-wide cooldown interval (no repeated DataStore writes on spam),
 * and Bundle extras are only read after opt-in is confirmed, with bounded key
 * iteration.
 */
class AutomationPluginFireReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        if (intent?.action != AutomationPlugin.ACTION_FIRE_SETTING) return
        val pending = runCatching { goAsync() }.getOrNull()
        val finisher = AutomationResultFinisher(pending?.let { PluginPendingResultSink(it) })
        val caller = runCatching { AutomationCallerResolver.resolvePluginHost(appContext, this) }
            .getOrDefault(AutomationCaller.pluginHost())
        val crashHandler = CoroutineExceptionHandler { _, _ ->
            finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            finisher.finish()
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + crashHandler).launch {
            var store: Store? = null
            try {
                val opened = Store(appContext)
                store = opened
                val state = try {
                    opened.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (state == null) {
                    auditDeniedRateLimited(
                        store = opened,
                        caller = caller,
                        outcome = AuditOutcome.DENIED,
                        detail = "App state is unavailable.",
                    )
                    finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    return@launch
                }
                val enabled = state.settings.automationPluginsEnabled
                if (!enabled) {
                    // Opt-in is checked before reading untrusted Bundle extras
                    // and stored approvals are ignored while disabled.
                    auditDeniedRateLimited(
                        store = opened,
                        caller = caller,
                        outcome = AuditOutcome.DENIED,
                        detail = AutomationPluginPolicy.DISABLED_DETAIL,
                    )
                    finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    return@launch
                }
                val rawBundle = runCatching {
                    @Suppress("DEPRECATION")
                    intent.getBundleExtra(AutomationPlugin.EXTRA_BUNDLE)
                }.getOrNull()
                val decode = if (rawBundle == null) {
                    PluginDecodeResult.Invalid(PluginErrorCode.EMPTY)
                } else {
                    PluginExtrasConverter.fromRaw(rawBundle.toPluginRawMap())
                }
                val approvedHashes = runCatching {
                    AutomationPluginApprovalStore(appContext).approvedHashes()
                }.getOrDefault(emptySet())
                val decision = AutomationPluginPolicy.evaluateFire(
                    enabled = true,
                    decode = decode,
                    approvedHashes = approvedHashes,
                )
                when (decision) {
                    is PluginFireDecision.Denied -> {
                        auditDeniedRateLimited(
                            store = opened,
                            caller = caller,
                            outcome = decision.outcome,
                            detail = decision.detail,
                        )
                        finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    }
                    is PluginFireDecision.Allowed -> {
                        val request = decision.request.toAutomationRequest()
                        val result = AutomationDispatcher.executeAndAudit(
                            context = appContext,
                            store = opened,
                            caller = caller,
                            request = request,
                            allowOpenRule = true,
                        )
                        finisher.deliver(
                            resultCode = if (result.outcome == AuditOutcome.TRIGGERED) {
                                Activity.RESULT_OK
                            } else {
                                Activity.RESULT_CANCELED
                            },
                            resultData = null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                if (deniedAuditLimiter.tryAcquire(AuditRateLimiter.PLUGIN_FIRE_DENIED_KEY)) {
                    safePluginAudit(
                        store = store,
                        caller = caller,
                        action = null,
                        outcome = AuditOutcome.FAILED,
                        detail = "Plugin fire receiver was cancelled before completion.",
                    )
                }
                finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            } catch (_: Exception) {
                if (deniedAuditLimiter.tryAcquire(AuditRateLimiter.PLUGIN_FIRE_DENIED_KEY)) {
                    safePluginAudit(
                        store = store,
                        caller = caller,
                        action = null,
                        outcome = AuditOutcome.FAILED,
                        detail = "Plugin fire receiver failed safely.",
                    )
                }
                finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            } finally {
                finisher.finish()
            }
        }
    }

    private suspend fun auditDeniedRateLimited(
        store: Store,
        caller: CallerIdentity,
        outcome: AuditOutcome,
        detail: String,
    ) {
        if (!deniedAuditLimiter.tryAcquire(AuditRateLimiter.PLUGIN_FIRE_DENIED_KEY)) return
        AutomationDispatcher.recordAudit(
            store = store,
            caller = caller,
            action = null,
            outcome = outcome,
            targetRuleId = null,
            detail = detail,
        )
    }

    companion object {
        /** Process-wide limiter for plugin-fire denial audit writes. */
        private val deniedAuditLimiter = AuditRateLimiter(
            cooldownMs = AuditRateLimiter.PLUGIN_FIRE_DENIED_COOLDOWN_MS,
        )
    }
}
