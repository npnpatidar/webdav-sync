package com.webdavsync.automation

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.webdavsync.data.FolderRule
import com.webdavsync.data.Store
import com.webdavsync.ui.AutomationUi
import com.webdavsync.ui.theme.WebDavSyncTheme

@Suppress("DEPRECATION")
private fun pluginBundleMap(bundle: Bundle?): Map<*, *>? {
    if (bundle == null) return null
    val out = LinkedHashMap<String, Any?>()
    val keys = runCatching { bundle.keySet().toList() }.getOrDefault(emptyList())
    for (key in keys) {
        if (out.size >= AutomationPlugin.MAX_BUNDLE_ENTRIES + 1) break
        out[key] = runCatching { bundle.get(key) }.getOrNull()
    }
    return out
}

/**
 * Locale/Tasker/MacroDroid plugin editor/configuration activity (AUTO-04).
 * Validates the chosen action through PluginBundleCodec and returns the flat
 * string EXTRA_BUNDLE plus bounded blurb/description. Bypass requires an
 * explicit confirmation warning; cancel returns RESULT_CANCELED. Missing or
 * corrupt host state falls back safely without crashing.
 */
class AutomationPluginActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )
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
                AutomationPluginEditor(
                    initialRequest = initialRequest,
                    initialError = initialError,
                    onCancel = {
                        setResult(RESULT_CANCELED)
                        finish()
                    },
                    onSave = { request ->
                        val encoded = PluginBundleCodec.encodeBundle(request)
                        val validated = PluginBundleCodec.decodeBundle(encoded)
                        if (validated !is PluginDecodeResult.Success) {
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
                    },
                )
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
    var bypass by rememberSaveable {
        mutableStateOf(
            when (initialRequest) {
                is PluginRequest.SyncRule -> initialRequest.bypassConditions
                is PluginRequest.SyncAll -> initialRequest.bypassConditions
                else -> false
            },
        )
    }
    var showBypassConfirm by remember { mutableStateOf(false) }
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
    val canSave = state != null && request != null && ruleProblem == null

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
                        .clickable {
                            actionName = candidate.name
                            localError = null
                            if (!AutomationUi.pluginActionSupportsBypass(candidate)) bypass = false
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = action == candidate,
                        onClick = {
                            actionName = candidate.name
                            localError = null
                            if (!AutomationUi.pluginActionSupportsBypass(candidate)) bypass = false
                        },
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
                        .clickable {
                            if (bypass) bypass = false else showBypassConfirm = true
                        },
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
                        onCheckedChange = { checked ->
                            if (checked) showBypassConfirm = true else bypass = false
                        },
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
            onDismissRequest = { showBypassConfirm = false },
            title = { Text("Enable bypass conditions?") },
            text = { Text(AutomationUi.PLUGIN_BYPASS_WARNING) },
            confirmButton = {
                Button(onClick = {
                    bypass = true
                    showBypassConfirm = false
                }) { Text("Enable bypass") }
            },
            dismissButton = {
                TextButton(onClick = { showBypassConfirm = false }) { Text("Cancel") }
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
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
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
