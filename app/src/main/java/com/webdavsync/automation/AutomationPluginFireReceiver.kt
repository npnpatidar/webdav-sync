package com.webdavsync.automation

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.webdavsync.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
private fun Bundle.toPluginRawMap(): Map<*, *> {
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching { keySet().toList() }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationPlugin.MAX_BUNDLE_ENTRIES + 1) break
        out[key] = runCatching { get(key) }.getOrNull()
    }
    return out
}

/**
 * Locale/Tasker/MacroDroid FIRE_SETTING receiver (AUTO-04).
 *
 * Locale-style plugin hosts have no caller-authentication/signature protocol,
 * so the security control is explicit user opt-in (AppSettings
 * automationPluginsEnabled, default false, UI warning) combined with strict
 * bundle allowlist/validation, per-trigger auditing and the shared safe action
 * dispatcher (conditions respected unless the user explicitly configured a
 * bypass in the plugin editor; disabled rules and safety brakes always apply).
 * Disabled or malformed requests are denied and audited without side effects.
 */
class AutomationPluginFireReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        if (intent?.action != AutomationPlugin.ACTION_FIRE_SETTING) return
        val caller = runCatching { AutomationCallerResolver.resolvePluginHost(appContext, this) }
            .getOrDefault(AutomationCaller.pluginHost())
        val rawBundle = runCatching {
            @Suppress("DEPRECATION")
            intent.getBundleExtra(AutomationPlugin.EXTRA_BUNDLE)
        }.getOrNull()
        val decode = if (rawBundle == null) {
            PluginDecodeResult.Invalid(PluginErrorCode.EMPTY)
        } else {
            PluginExtrasConverter.fromRaw(rawBundle.toPluginRawMap())
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = Store(appContext)
                val state = try {
                    store.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (state == null) {
                    setResultCode(Activity.RESULT_CANCELED)
                    setResultData(AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    AutomationDispatcher.recordAudit(
                        store = store,
                        caller = caller,
                        action = null,
                        outcome = AuditOutcome.DENIED,
                        detail = "App state is unavailable.",
                    )
                    return@launch
                }
                val decision = AutomationPluginPolicy.evaluateFire(
                    enabled = state.settings.automationPluginsEnabled,
                    decode = decode,
                )
                when (decision) {
                    is PluginFireDecision.Denied -> {
                        setResultCode(Activity.RESULT_CANCELED)
                        setResultData(AutomationSecurity.GENERIC_DENIED_MESSAGE)
                        AutomationDispatcher.recordAudit(
                            store = store,
                            caller = caller,
                            action = null,
                            outcome = decision.outcome,
                            targetRuleId = null,
                            detail = decision.detail,
                        )
                    }
                    is PluginFireDecision.Allowed -> {
                        val request = decision.request.toAutomationRequest()
                        val result = AutomationDispatcher.executeAndAudit(
                            context = appContext,
                            store = store,
                            caller = caller,
                            request = request,
                            allowOpenRule = true,
                        )
                        setResultCode(
                            if (result.outcome == AuditOutcome.TRIGGERED) {
                                Activity.RESULT_OK
                            } else {
                                Activity.RESULT_CANCELED
                            },
                        )
                        setResultData(null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                setResultCode(Activity.RESULT_CANCELED)
                setResultData(AutomationSecurity.GENERIC_DENIED_MESSAGE)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
