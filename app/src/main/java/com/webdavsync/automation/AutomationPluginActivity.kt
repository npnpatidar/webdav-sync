package com.webdavsync.automation

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.webdavsync.data.FolderRule
import com.webdavsync.data.Store
import com.webdavsync.ui.AutomationUi
import com.webdavsync.ui.theme.WebDavSyncTheme

@Suppress("DEPRECATION")
private fun pluginBundleMap(bundle: Bundle?): Map<*, *>? {
    if (bundle == null) return null
    // Reject oversized bundles before keySet() copies every key. Android
    // Parcel already bounds the blob size; this enforces the stricter cap.
    if (BoundedKeys.exceedsLimit(bundle.size(), AutomationPlugin.MAX_BUNDLE_ENTRIES)) {
        return BoundedKeys.overflowMarker(AutomationPlugin.MAX_BUNDLE_ENTRIES)
    }
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching {
        BoundedKeys.take(bundle.keySet(), AutomationPlugin.MAX_BUNDLE_ENTRIES + 1)
    }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationPlugin.MAX_BUNDLE_ENTRIES + 1) break
        out[key] = runCatching { bundle.get(key) }.getOrNull()
    }
    return out
}

@Suppress("DEPRECATION")
private fun createPluginUnlockIntent(keyguard: KeyguardManager?): Intent? =
    keyguard?.createConfirmDeviceCredentialIntent(
        "Unlock WebDAV Sync",
        "Authentication is required to edit plugin configuration.",
    )

private fun isDeviceSecure(context: Context): Boolean = runCatching {
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    keyguard?.isDeviceSecure == true
}.getOrDefault(false)

/**
 * Locale/Tasker/MacroDroid plugin editor/configuration activity (AUTO-04).
 * Validates the chosen action through PluginBundleCodec, stores a bounded
 * canonical bundle-hash approval on save, and returns the flat string
 * EXTRA_BUNDLE plus bounded blurb/description. Bypass requires a fresh
 * explicit confirmation (including when an incoming bundle pre-requests it);
 * cancel returns RESULT_CANCELED. REQUEST_QUERY is answered immediately
 * without opening UI. When app lock is enabled, rule names/editor are hidden
 * behind a system device-credential gate; insecure/cancelled/failed states fail
 * closed. Missing or corrupt host state falls back safely without crashing.
 */
class AutomationPluginActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )
        if (intent?.action == AutomationPlugin.ACTION_REQUEST_QUERY) {
            val rawBundle = runCatching {
                @Suppress("DEPRECATION")
                intent.getBundleExtra(AutomationPlugin.EXTRA_BUNDLE)
            }.getOrNull()
            val response = PluginQueryResponder.respond(pluginBundleMap(rawBundle))
            setResult(
                RESULT_OK,
                Intent().apply {
                    putExtra(AutomationPlugin.EXTRA_STRING_BLURB, response.blurb)
                    putExtra(AutomationPlugin.EXTRA_STRING_DESCRIPTION, response.description)
                },
            )
            finish()
            return
        }
        val existingBundle = runCatching {
            @Suppress("DEPRECATION")
            intent?.getBundleExtra(AutomationPlugin.EXTRA_BUNDLE)
        }.getOrNull()
        val decode = if (existingBundle == null) null else {
            PluginExtrasConverter.fromRaw(pluginBundleMap(existingBundle))
        }
        val initialRequest = (decode as? PluginDecodeResult.Success)?.request
        val initialError = if (decode is PluginDecodeResult.Invalid && existingBundle != null) {
            "The saved plugin configuration could not be read; choose a new action."
        } else {
            null
        }
        setContent {
            WebDavSyncTheme {
                PluginEditorGateHost(
                    initialRequest = initialRequest,
                    initialError = initialError,
                    onCancel = {
                        setResult(RESULT_CANCELED)
                        finish()
                    },
                    onSave = { request ->
                        val encoded = PluginBundleCodec.encodeBundle(request)
                        val validated = PluginBundleCodec.decodeBundle(encoded)
                        if (validated !is PluginDecodeResult.Success ||
                            validated.request != request
                        ) {
                            false
                        } else {
                            // Store only the bounded canonical hash approval;
                            // fire receiver accepts this exact configured bundle.
                            val approved = runCatching {
                                AutomationPluginApprovalStore(applicationContext).approve(request)
                                true
                            }.getOrDefault(false)
                            if (!approved) {
                                false
                            } else {
                                val notice = PluginNoticeBuilder.build(request)
                                val bundle = Bundle().apply {
                                    encoded.forEach { (key, value) -> putString(key, value) }
                                }
                                val result = Intent().apply {
                                    putExtra(AutomationPlugin.EXTRA_BUNDLE, bundle)
                                    putExtra(AutomationPlugin.EXTRA_STRING_BLURB, notice.blurb)
                                    putExtra(AutomationPlugin.EXTRA_STRING_DESCRIPTION, notice.description)
                                }
                                setResult(RESULT_OK, result)
                                finish()
                                true
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun PluginEditorGateHost(
    initialRequest: PluginRequest?,
    initialError: String?,
    onCancel: () -> Unit,
    onSave: (PluginRequest) -> Boolean,
) {
    val context = LocalContext.current
    val store = remember { Store(context) }
    val state by store.stateFlow.collectAsStateWithLifecycle(initialValue = null)
    // Unlock-gate state lives in an Activity-scoped ViewModel: rotation keeps
    // it unlocked, while a fresh process starts locked/needing unlock again.
    val gateVm: AutomationPluginGateViewModel = viewModel()
    val gateSession by gateVm.session.collectAsStateWithLifecycle()
    val deviceSecure = remember { isDeviceSecure(context) }
    val appLockEnabled = state?.settings?.appLockEnabled == true
    val phase = AutomationPluginGate.phaseFor(
        settingsLoaded = state != null,
        appLockEnabled = appLockEnabled,
        deviceSecure = deviceSecure,
        alreadyUnlocked = gateSession.alreadyUnlocked,
    )
    val authFailed = gateSession.authFailed
    val authLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        gateVm.onAuthResult(result.resultCode == Activity.RESULT_OK)
    }
    when (phase) {
        AutomationPluginGate.Phase.UNLOCKED -> AutomationPluginEditor(
            initialRequest = initialRequest,
            initialError = initialError,
            onCancel = onCancel,
            onSave = onSave,
        )
        AutomationPluginGate.Phase.LOADING -> PluginGateMessage(AutomationPluginGate.LOADING_MESSAGE)
        AutomationPluginGate.Phase.NEED_UNLOCK,
        AutomationPluginGate.Phase.LOCKED -> PluginGateMessage(
            message = AutomationPluginGate.lockedMessage(
                phase = phase,
                deviceSecure = deviceSecure,
                authFailed = authFailed,
            ) ?: AutomationPluginGate.LOCKED_MESSAGE,
            primaryLabel = if (phase == AutomationPluginGate.Phase.NEED_UNLOCK) "Unlock" else null,
            onPrimary = if (phase == AutomationPluginGate.Phase.NEED_UNLOCK) {
                {
                    val keyguard = runCatching {
                        context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    }.getOrNull()
                    val intent = runCatching { createPluginUnlockIntent(keyguard) }.getOrNull()
                    if (intent == null) {
                        gateVm.onAuthLaunchFailure()
                    } else {
                        val launched = runCatching { authLauncher.launch(intent) }.isSuccess
                        if (!launched) gateVm.onAuthLaunchFailure()
                    }
                }
            } else {
                null
            },
            onClose = {
                onCancel()
            },
        )
    }
}

@Composable
private fun PluginGateMessage(
    message: String,
    primaryLabel: String? = null,
    onPrimary: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(message, style = MaterialTheme.typography.bodyLarge)
            if (primaryLabel != null && onPrimary != null) {
                Button(
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(primaryLabel) }
            }
            if (onClose != null) {
                OutlinedButton(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Close") }
            }
        }
    }
}

@Composable
private fun AutomationPluginEditor(
    initialRequest: PluginRequest?,
    initialError: String?,
    onCancel: () -> Unit,
    onSave: (PluginRequest) -> Boolean,
) {
    val context = LocalContext.current
    val store = remember { Store(context) }
    val state by store.stateFlow.collectAsStateWithLifecycle(initialValue = null)
    val rules = state?.rules.orEmpty()
    var actionName by rememberSaveable {
        mutableStateOf((initialRequest?.action ?: PluginAction.SYNC_ALL).name)
    }
    val action = runCatching { PluginAction.valueOf(actionName) }.getOrDefault(PluginAction.SYNC_ALL)
    var selectedRuleId by rememberSaveable {
        mutableStateOf(
            when (initialRequest) {
                is PluginRequest.SyncRule -> initialRequest.ruleId
                is PluginRequest.OpenRule -> initialRequest.ruleId
                else -> ""
            },
        )
    }
    val initialBypassDraft = remember { AutomationPluginBypassPolicy.initial(initialRequest) }
    var bypass by rememberSaveable { mutableStateOf(initialBypassDraft.bypass) }
    var bypassRequiresConfirmation by rememberSaveable {
        mutableStateOf(initialBypassDraft.requiresFreshConfirmation)
    }
    var showBypassConfirm by rememberSaveable {
        mutableStateOf(initialBypassDraft.requiresFreshConfirmation)
    }
    var localError by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = true) { onCancel() }

    val selectedRule = rules.firstOrNull { it.id == selectedRuleId }
    val needsRule = AutomationUi.pluginActionNeedsRule(action)
    val supportsBypass = AutomationUi.pluginActionSupportsBypass(action)
    val effectiveBypass = supportsBypass && bypass
    val request: PluginRequest? = when (action) {
        PluginAction.SYNC_RULE ->
            selectedRule?.let { PluginRequest.SyncRule(it.id, effectiveBypass) }
        PluginAction.SYNC_ALL -> PluginRequest.SyncAll(effectiveBypass)
        PluginAction.PAUSE_SYNC -> PluginRequest.PauseSync
        PluginAction.CANCEL_SYNC -> PluginRequest.CancelSync
        PluginAction.OPEN_RULE -> selectedRule?.let { PluginRequest.OpenRule(it.id) }
    }
    val ruleProblem = when {
        needsRule && state == null -> "Loading folder rules…"
        needsRule && rules.isEmpty() -> "Create a folder rule in WebDAV Sync before configuring this action."
        needsRule && selectedRule == null ->
            if (selectedRuleId.isNotBlank()) {
                "The saved rule no longer exists; pick a rule below."
            } else {
                "Choose a folder rule."
            }
        else -> null
    }
    val canSave = state != null && request != null && ruleProblem == null &&
        !bypassRequiresConfirmation && !showBypassConfirm

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                AutomationUi.PLUGIN_EDITOR_TITLE,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                AutomationUi.PLUGIN_EDITOR_SYNC_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            initialError?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            localError?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Text("Action", style = MaterialTheme.typography.titleMedium)
            PluginAction.entries.forEach { candidate ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = action == candidate,
                            role = Role.RadioButton,
                            onClick = {
                                actionName = candidate.name
                                localError = null
                                if (!AutomationUi.pluginActionSupportsBypass(candidate)) {
                                    bypass = false
                                    bypassRequiresConfirmation = false
                                    showBypassConfirm = false
                                }
                            },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = action == candidate,
                        onClick = null,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        AutomationUi.pluginActionLabel(candidate),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }

            if (needsRule) {
                Text("Folder rule", style = MaterialTheme.typography.titleMedium)
                if (state == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Loading rules…")
                    }
                } else if (rules.isEmpty()) {
                    Text(
                        ruleProblem ?: "No folder rules.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    rules.forEach { rule ->
                        RuleChoiceRow(
                            rule = rule,
                            selected = rule.id == selectedRuleId,
                            onSelect = {
                                selectedRuleId = rule.id
                                localError = null
                            },
                        )
                    }
                    if (ruleProblem != null) {
                        Text(
                            ruleProblem,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            if (supportsBypass) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = bypass,
                            role = Role.Switch,
                            onValueChange = { checked ->
                                if (checked) {
                                    showBypassConfirm = true
                                } else {
                                    bypass = false
                                    bypassRequiresConfirmation = false
                                }
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Bypass schedule and device conditions",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            "Off by default. Requires confirmation; disabled rules and sync safety " +
                                "checks still apply.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = bypass,
                        onCheckedChange = null,
                    )
                }
                if (bypass) {
                    Text(
                        AutomationUi.PLUGIN_BYPASS_WARNING,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (request != null) {
                val summary = AutomationUi.pluginRequestSummary(
                    action = action,
                    ruleName = selectedRule?.name,
                    bypassConditions = effectiveBypass,
                )
                val notice = remember(request, selectedRule?.name) { PluginNoticeBuilder.build(request) }
                Text("Summary: $summary", style = MaterialTheme.typography.bodyMedium)
                Text(
                    notice.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Cancel") }
                Button(
                    enabled = canSave,
                    onClick = {
                        val req = request
                        if (req == null) return@Button
                        if (!onSave(req)) {
                            localError = "Could not save plugin configuration."
                        }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Save") }
            }
        }
    }

    if (showBypassConfirm) {
        AlertDialog(
            onDismissRequest = {
                showBypassConfirm = false
                bypass = false
                bypassRequiresConfirmation = false
            },
            title = { Text("Enable bypass conditions?") },
            text = { Text(AutomationUi.PLUGIN_BYPASS_WARNING) },
            confirmButton = {
                Button(onClick = {
                    val draft = AutomationPluginBypassPolicy.confirmed()
                    bypass = draft.bypass
                    bypassRequiresConfirmation = draft.requiresFreshConfirmation
                    showBypassConfirm = false
                }) { Text("Enable bypass") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val draft = AutomationPluginBypassPolicy.declined()
                    bypass = draft.bypass
                    bypassRequiresConfirmation = draft.requiresFreshConfirmation
                    showBypassConfirm = false
                }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RuleChoiceRow(
    rule: FolderRule,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(rule.name, style = MaterialTheme.typography.bodyLarge)
            if (!rule.enabled) {
                Text(
                    "Disabled — sync actions will not run it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
