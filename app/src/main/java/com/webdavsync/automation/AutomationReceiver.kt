package com.webdavsync.automation

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android boundary for SEC-08 caller identity. UID/package/permission facts
 * come from the Binder sender, PackageManager and permission check only —
 * never from Intent extras. For broadcasts on API 34+ the system-provided
 * sentFromUid is used; older releases cannot resolve the sender UID, so they
 * never fall back to Binder.getCallingUid/Process.myUid (which would
 * misattribute the call to this app) and rely solely on the manifest signature
 * permission as permission-verified evidence.
 */
object AutomationCallerResolver {
    private fun factsForUid(appContext: Context, uid: Int): CallerFacts {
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
        return CallerFacts(
            uid = uid,
            packageNames = packages,
            permissionGranted = granted,
            ownUid = Process.myUid(),
            ownPackage = appContext.packageName,
            permissionVerified = false,
        )
    }

    fun resolve(context: Context, callerUid: Int): CallerIdentity {
        val appContext = context.applicationContext
        if (callerUid < 0) {
            return AutomationCallerPolicy.resolve(
                CallerFacts(
                    uid = -1,
                    packageNames = emptyList(),
                    permissionGranted = false,
                    ownUid = Process.myUid(),
                    ownPackage = appContext.packageName,
                    permissionVerified = false,
                ),
            )
        }
        return AutomationCallerPolicy.resolve(factsForUid(appContext, callerUid))
    }

    fun sentFromUid(receiver: BroadcastReceiver): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return -1
        return runCatching { receiver.sentFromUid }.getOrDefault(-1)
    }

    fun resolveReceiver(context: Context, receiver: BroadcastReceiver): CallerIdentity {
        val appContext = context.applicationContext
        val sent = sentFromUid(receiver)
        return AutomationCallerPolicy.resolveReceiverIdentity(
            sentFromUid = sent,
            permissionEnforced = true,
        ) { uid -> factsForUid(appContext, uid) }
    }

    /** Audit-only identity for a Locale/Tasker plugin fire host (not used for auth). */
    fun resolvePluginHost(context: Context, receiver: BroadcastReceiver): CallerIdentity {
        val sent = sentFromUid(receiver)
        if (sent < 0) return AutomationCaller.pluginHost()
        val packages = runCatching {
            context.applicationContext.packageManager.getPackagesForUid(sent)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        return AutomationCaller.pluginHost(packages.firstOrNull(), sent)
    }
}

/** Shared execution + audit path for broadcast and plugin triggers. */
object AutomationDispatcher {
    const val OPEN_RULE_REQUESTED_DETAIL: String =
        "Rule open requested (best-effort; the system may block a background launch)."
    const val OPEN_RULE_FAILED_DETAIL: String = "Could not request opening rule in app."

    const val ENQUEUE_FAILED_DETAIL: String = "Could not enqueue sync worker."

    data class DispatchResult(
        val outcome: AuditOutcome,
        val detail: String?,
    )

    /**
     * Pure result mapping for accepted sync triggers: TRIGGERED is audited
     * only after the awaited WorkManager enqueue succeeded; rejection/timeout
     * maps to FAILED with no "requested" detail.
     */
    fun syncDispatchResult(
        enqueueAccepted: Boolean,
        bypassConditions: Boolean,
        syncAll: Boolean,
    ): DispatchResult = if (!enqueueAccepted) {
        DispatchResult(AuditOutcome.FAILED, ENQUEUE_FAILED_DETAIL)
    } else {
        val prefix = if (syncAll) "Sync all requested" else "Sync requested"
        DispatchResult(
            AuditOutcome.TRIGGERED,
            if (bypassConditions) {
                "$prefix with conditions bypassed."
            } else {
                "$prefix; conditions will be evaluated."
            },
        )
    }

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
                else -> syncDispatchResult(
                    enqueueAccepted = SyncScheduler.enqueueAutomation(
                        context,
                        request.ruleId,
                        request.bypassConditions,
                    ),
                    bypassConditions = request.bypassConditions,
                    syncAll = false,
                )
            }
        }
        is AutomationRequest.SyncAll -> {
            val state = loadState(store) ?: return DispatchResult(AuditOutcome.FAILED, "App state is unavailable.")
            if (state.rules.none { it.enabled }) {
                DispatchResult(AuditOutcome.NO_OP, "No enabled rules.")
            } else {
                syncDispatchResult(
                    enqueueAccepted = SyncScheduler.enqueueAutomation(
                        context,
                        null,
                        request.bypassConditions,
                    ),
                    bypassConditions = request.bypassConditions,
                    syncAll = true,
                )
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
                        // startActivity succeeding does not guarantee foreground
                        // visibility under background-activity-start restrictions.
                        DispatchResult(AuditOutcome.TRIGGERED, OPEN_RULE_REQUESTED_DETAIL)
                    } else {
                        DispatchResult(AuditOutcome.FAILED, OPEN_RULE_FAILED_DETAIL)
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
    // Reject oversized extras before keySet() copies every key. Android Parcel
    // already bounds the blob size; this enforces the stricter contract cap.
    if (BoundedKeys.exceedsLimit(size(), AutomationContract.MAX_EXTRAS_COUNT)) {
        return BoundedKeys.overflowMarker(AutomationContract.MAX_EXTRAS_COUNT)
    }
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching {
        BoundedKeys.take(keySet(), AutomationContract.MAX_EXTRAS_COUNT + 1)
    }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationContract.MAX_EXTRAS_COUNT + 1) break
        out[key] = runCatching { get(key) }.getOrNull()
    }
    return out
}

private class PendingResultSink(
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

private suspend fun safeReceiverAudit(
    store: Store?,
    caller: CallerIdentity?,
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
 * Permission-protected automation broadcast receiver (SEC-08/AUTO-04).
 *
 * The manifest requires the signature permission TRIGGER_AUTOMATION, the
 * exported filter only exposes trigger actions (never OPEN_*), and onReceive
 * re-checks caller identity via [AutomationSecurity.parseAuthorizedRequest].
 * Authorization happens BEFORE any untrusted Bundle/extra conversion. Every
 * attempt (allowed/denied/invalid/no-op/triggered/not-found/failed) is audited
 * without raw extras/credentials. The async result is delivered exclusively
 * through the goAsync PendingResult and finished exactly once.
 */
class AutomationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val pending = runCatching { goAsync() }.getOrNull()
        val finisher = AutomationResultFinisher(pending?.let { PendingResultSink(it) })
        val actionRaw = intent?.action
        val knownAction = AutomationAction.fromWire(actionRaw)
        val caller = runCatching { AutomationCallerResolver.resolveReceiver(appContext, this) }
            .getOrNull()
        val crashHandler = CoroutineExceptionHandler { _, _ ->
            finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            finisher.finish()
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + crashHandler).launch {
            var store: Store? = null
            try {
                val opened = Store(appContext)
                store = opened
                if (AutomationSecurity.authorize(caller) != AutomationAuthorization.Allowed) {
                    AutomationDispatcher.recordAudit(
                        store = opened,
                        caller = caller,
                        action = knownAction,
                        outcome = AuditOutcome.DENIED,
                        detail = "Caller is not authorized to trigger automation.",
                    )
                    finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    return@launch
                }
                // Authorized callers only: now convert the bounded Bundle map.
                val extras = runCatching {
                    intent?.extras?.let { AutomationIntentExtras.fromRaw(it.toAutomationMap()) } ?: emptyMap()
                }.getOrDefault(emptyMap())
                val parsed = AutomationSecurity.parseAuthorizedRequest(caller, actionRaw, extras)
                when (parsed) {
                    is AuthorizedRequestResult.Denied -> {
                        AutomationDispatcher.recordAudit(
                            store = opened,
                            caller = caller,
                            action = knownAction,
                            outcome = AuditOutcome.DENIED,
                            detail = "Caller is not authorized to trigger automation.",
                        )
                        finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
                    }
                    is AuthorizedRequestResult.Invalid -> {
                        AutomationDispatcher.recordAudit(
                            store = opened,
                            caller = caller,
                            action = knownAction,
                            outcome = AuditOutcome.FAILED,
                            detail = parsed.code.message,
                        )
                        finisher.deliver(Activity.RESULT_CANCELED, parsed.message)
                    }
                    is AuthorizedRequestResult.Allowed -> {
                        val request = parsed.request
                        if (request is AutomationRequest.OpenRule ||
                            request is AutomationRequest.OpenSettings
                        ) {
                            AutomationDispatcher.recordAudit(
                                store = opened,
                                caller = caller,
                                action = request.action,
                                outcome = AuditOutcome.NO_OP,
                                targetRuleId = (request as? AutomationRequest.OpenRule)?.ruleId,
                                detail = "UI-only action is not supported by the broadcast receiver.",
                            )
                            finisher.deliver(Activity.RESULT_CANCELED, "Automation action is not supported.")
                        } else {
                            val result = AutomationDispatcher.executeAndAudit(
                                context = appContext,
                                store = opened,
                                caller = caller ?: AutomationCaller.pluginHost(),
                                request = request,
                                allowOpenRule = false,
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
                }
            } catch (e: CancellationException) {
                safeReceiverAudit(
                    store = store,
                    caller = caller,
                    action = knownAction,
                    outcome = AuditOutcome.FAILED,
                    detail = "Automation receiver was cancelled before completion.",
                )
                finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            } catch (_: Exception) {
                safeReceiverAudit(
                    store = store,
                    caller = caller,
                    action = knownAction,
                    outcome = AuditOutcome.FAILED,
                    detail = "Automation receiver failed safely.",
                )
                finisher.deliver(Activity.RESULT_CANCELED, AutomationSecurity.GENERIC_DENIED_MESSAGE)
            } finally {
                finisher.finish()
            }
        }
    }
}
