package com.webdavsync.automation

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.core.net.toUri
import com.webdavsync.MainActivity
import com.webdavsync.data.Store
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.TransferState
import com.webdavsync.worker.SyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Android boundary for SEC-08 caller identity. UID/package/permission facts
 * come from the Binder sender, PackageManager and permission check only —
 * never from Intent extras. For broadcasts on API 34+ the system-provided
 * sentFromUid is used; older releases fall back to Binder.getCallingUid and
 * rely on the manifest signature permission as the primary enforcement.
 */
object AutomationCallerResolver {
    fun resolve(context: Context, callerUid: Int): CallerIdentity {
        val appContext = context.applicationContext
        val uid = if (callerUid >= 0) callerUid else runCatching { Binder.getCallingUid() }.getOrDefault(Process.myUid())
        val packages = runCatching {
            appContext.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val granted = runCatching {
            appContext.checkPermission(
                AutomationContract.PERMISSION_TRIGGER_AUTOMATION,
                Process.myPid(),
                uid,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return AutomationCallerPolicy.resolve(
            CallerFacts(
                uid = uid,
                packageNames = packages,
                permissionGranted = granted,
                ownUid = Process.myUid(),
                ownPackage = appContext.packageName,
            ),
        )
    }

    fun sentFromUid(receiver: BroadcastReceiver): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return -1
        return runCatching { receiver.sentFromUid }.getOrDefault(-1)
    }

    fun resolveReceiver(context: Context, receiver: BroadcastReceiver): CallerIdentity {
        val sent = sentFromUid(receiver)
        val uid = if (sent >= 0) sent else runCatching { Binder.getCallingUid() }.getOrDefault(Process.myUid())
        return resolve(context, uid)
    }

    /** Audit-only identity for a Locale/Tasker plugin fire host (not used for auth). */
    fun resolvePluginHost(context: Context, receiver: BroadcastReceiver): CallerIdentity {
        val sent = sentFromUid(receiver)
        val uid = if (sent >= 0) sent else -1
        if (uid < 0) return AutomationCaller.pluginHost()
        val packages = runCatching {
            context.applicationContext.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        return AutomationCaller.pluginHost(packages.firstOrNull(), uid)
    }
}

/** Shared execution + audit path for broadcast and plugin triggers. */
object AutomationDispatcher {
    data class DispatchResult(
        val outcome: AuditOutcome,
        val detail: String?,
    )

    suspend fun executeAndAudit(
        context: Context,
        store: Store,
        caller: CallerIdentity,
        request: AutomationRequest,
        allowOpenRule: Boolean = false,
    ): DispatchResult {
        val result = execute(context, store, request, allowOpenRule)
        val targetRuleId = when (request) {
            is AutomationRequest.SyncRule -> request.ruleId
            is AutomationRequest.OpenRule -> request.ruleId
            else -> null
        }
        recordAudit(
            store = store,
            caller = caller,
            action = request.action,
            outcome = result.outcome,
            targetRuleId = targetRuleId,
            detail = result.detail,
        )
        return result
    }

    suspend fun recordAudit(
        store: Store,
        caller: CallerIdentity?,
        action: AutomationAction?,
        outcome: AuditOutcome,
        targetRuleId: String? = null,
        detail: String? = null,
    ): Boolean {
        val record = AutomationAudit.record(
            caller = caller,
            action = action,
            outcome = outcome,
            targetRuleId = targetRuleId,
            detail = detail,
        )
        return try {
            store.appendAutomationAudit(record)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun execute(
        context: Context,
        store: Store,
        request: AutomationRequest,
        allowOpenRule: Boolean,
    ): DispatchResult = when (request) {
        is AutomationRequest.SyncRule -> {
            val state = loadState(store) ?: return DispatchResult(AuditOutcome.FAILED, "App state is unavailable.")
            val rule = state.rules.firstOrNull { it.id == request.ruleId }
            when {
                rule == null -> DispatchResult(AuditOutcome.NOT_FOUND, "Target rule was not found.")
                !rule.enabled -> DispatchResult(AuditOutcome.NO_OP, "Target rule is disabled.")
                SyncScheduler.enqueueAutomation(context, request.ruleId, request.bypassConditions) ->
                    DispatchResult(
                        AuditOutcome.TRIGGERED,
                        if (request.bypassConditions) {
                            "Sync requested with conditions bypassed."
                        } else {
                            "Sync requested; conditions will be evaluated."
                        },
                    )
                else -> DispatchResult(AuditOutcome.FAILED, "Could not enqueue sync worker.")
            }
        }
        is AutomationRequest.SyncAll -> {
            val state = loadState(store) ?: return DispatchResult(AuditOutcome.FAILED, "App state is unavailable.")
            if (state.rules.none { it.enabled }) {
                DispatchResult(AuditOutcome.NO_OP, "No enabled rules.")
            } else if (SyncScheduler.enqueueAutomation(context, null, request.bypassConditions)) {
                DispatchResult(
                    AuditOutcome.TRIGGERED,
                    if (request.bypassConditions) {
                        "Sync all requested with conditions bypassed."
                    } else {
                        "Sync all requested; conditions will be evaluated."
                    },
                )
            } else {
                DispatchResult(AuditOutcome.FAILED, "Could not enqueue sync worker.")
            }
        }
        AutomationRequest.PauseSync -> {
            val control = ActiveTransferControl.currentRun()?.control
            when {
                control == null -> DispatchResult(AuditOutcome.NO_OP, "No active transfer.")
                control.isCancelled -> DispatchResult(AuditOutcome.NO_OP, "Active transfer is already cancelled.")
                control.isPaused || control.state == TransferState.PAUSED ->
                    DispatchResult(AuditOutcome.NO_OP, "Active transfer is already paused.")
                control.state == TransferState.IDLE || control.state == TransferState.RUNNING -> {
                    control.requestPause()
                    DispatchResult(AuditOutcome.TRIGGERED, "Pause requested at next safe boundary.")
                }
                else -> DispatchResult(AuditOutcome.NO_OP, "No active transfer.")
            }
        }
        AutomationRequest.CancelSync -> {
            val control = ActiveTransferControl.currentRun()?.control
            when {
                control == null -> DispatchResult(AuditOutcome.NO_OP, "No active transfer.")
                control.isCancelled -> DispatchResult(AuditOutcome.NO_OP, "Active transfer is already cancelled.")
                else -> {
                    control.requestCancel()
                    DispatchResult(AuditOutcome.TRIGGERED, "Cancel requested at next safe boundary.")
                }
            }
        }
        is AutomationRequest.OpenRule -> {
            if (!allowOpenRule) {
                DispatchResult(AuditOutcome.NO_OP, "UI navigation is not supported by this trigger.")
            } else {
                val state = loadState(store) ?: return DispatchResult(AuditOutcome.FAILED, "App state is unavailable.")
                if (state.rules.none { it.id == request.ruleId }) {
                    DispatchResult(AuditOutcome.NOT_FOUND, "Target rule was not found.")
                } else {
                    val launched = runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, DeepLinkBuilder.rule(request.ruleId).toUri())
                            .setClass(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        context.startActivity(intent)
                    }.isSuccess
                    if (launched) {
                        DispatchResult(AuditOutcome.TRIGGERED, "Opened rule in app.")
                    } else {
                        DispatchResult(AuditOutcome.FAILED, "Could not open rule in app.")
                    }
                }
            }
        }
        AutomationRequest.OpenSettings -> {
            DispatchResult(AuditOutcome.NO_OP, "UI navigation is not supported by this trigger.")
        }
    }

    private suspend fun loadState(store: Store) = try {
        store.load()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Suppress("DEPRECATION")
private fun Bundle.toAutomationMap(): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching { keySet().toList() }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationContract.MAX_EXTRAS_COUNT + 1) break
        out[key] = runCatching { get(key) }.getOrNull()
    }
    return out
}

/**
 * Permission-protected automation broadcast receiver (SEC-08/AUTO-04).
 *
 * The manifest requires the signature permission TRIGGER_AUTOMATION, the
 * exported filter only exposes trigger actions (never OPEN_*), and onReceive
 * re-checks caller identity via [AutomationSecurity.parseAuthorizedRequest].
 * Every attempt (allowed/denied/no-op/triggered/not-found/failed) is audited
 * without raw extras/credentials. Untrusted callers get only the generic
 * denial result and cause no side effects.
 */
class AutomationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val caller = runCatching { AutomationCallerResolver.resolveReceiver(appContext, this) }
            .getOrNull()
        val actionRaw = intent?.action
        val extras = runCatching {
            intent?.extras?.let { AutomationIntentExtras.fromRaw(it.toAutomationMap()) } ?: emptyMap()
        }.getOrDefault(emptyMap())
        val parsed = AutomationSecurity.parseAuthorizedRequest(caller, actionRaw, extras)
        val knownAction = AutomationAction.fromWire(actionRaw)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = Store(appContext)
                when (parsed) {
                    is AuthorizedRequestResult.Denied -> {
                        setResultCode(Activity.RESULT_CANCELED)
                        setResultData(AutomationSecurity.GENERIC_DENIED_MESSAGE)
                        AutomationDispatcher.recordAudit(
                            store = store,
                            caller = caller,
                            action = knownAction,
                            outcome = AuditOutcome.DENIED,
                            detail = "Caller is not authorized to trigger automation.",
                        )
                    }
                    is AuthorizedRequestResult.Invalid -> {
                        setResultCode(Activity.RESULT_CANCELED)
                        setResultData(parsed.message)
                        AutomationDispatcher.recordAudit(
                            store = store,
                            caller = caller,
                            action = knownAction,
                            outcome = AuditOutcome.FAILED,
                            detail = parsed.code.message,
                        )
                    }
                    is AuthorizedRequestResult.Allowed -> {
                        val request = parsed.request
                        if (request is AutomationRequest.OpenRule ||
                            request is AutomationRequest.OpenSettings
                        ) {
                            setResultCode(Activity.RESULT_CANCELED)
                            setResultData("Automation action is not supported.")
                            AutomationDispatcher.recordAudit(
                                store = store,
                                caller = caller,
                                action = request.action,
                                outcome = AuditOutcome.NO_OP,
                                targetRuleId = (request as? AutomationRequest.OpenRule)?.ruleId,
                                detail = "UI-only action is not supported by the broadcast receiver.",
                            )
                        } else {
                            val result = AutomationDispatcher.executeAndAudit(
                                context = appContext,
                                store = store,
                                caller = caller ?: AutomationCaller.pluginHost(),
                                request = request,
                                allowOpenRule = false,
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
