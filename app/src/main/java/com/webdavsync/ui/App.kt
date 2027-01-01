package com.webdavsync.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.crypto.PassphrasePolicy
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.Store
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.WebDavAuth
import com.webdavsync.data.SyncMode
import com.webdavsync.data.ThemeMode
import com.webdavsync.sync.ActiveTransfer
import com.webdavsync.sync.ActiveTransferSnapshot
import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.DiagnosticsBundle
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.FileFilter
import com.webdavsync.sync.ImportMode
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.ServerPreset
import com.webdavsync.sync.ServerPresets
import com.webdavsync.sync.MediaStorePermissions
import com.webdavsync.sync.MediaStoreWritePolicy
import com.webdavsync.sync.MergeConflictPolicy
import com.webdavsync.sync.PropfindEntry
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.ServerCapabilities
import com.webdavsync.sync.ServerSecretContexts
import com.webdavsync.sync.ServerSecretResolver
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.sync.TransferSource
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.sync.WebDavUrl
import com.webdavsync.automation.AuditOutcome
import com.webdavsync.automation.AutomationAction
import com.webdavsync.automation.AutomationCaller
import com.webdavsync.automation.AutomationDeepLinkEvent
import com.webdavsync.automation.AutomationDispatcher
import com.webdavsync.automation.AutomationPluginApprovalStore
import com.webdavsync.automation.AutomationPluginApprovals
import com.webdavsync.automation.AutomationRequest
import com.webdavsync.automation.DeepLink
import com.webdavsync.automation.DeepLinkIntentResult
import com.webdavsync.ui.theme.WebDavSyncTheme
import com.webdavsync.worker.NotificationActionRouter
import com.webdavsync.worker.NotificationHelper
import com.webdavsync.worker.SyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.time.ZoneId
import java.util.UUID

private enum class Screen(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Filled.Home),
    SERVERS("Servers", Icons.Filled.AccountCircle),
    FOLDERS("Folders", FolderIcon),
    SETTINGS("Settings", Icons.Filled.Settings),
    LOGS("Logs", Icons.AutoMirrored.Filled.List),
}

/** Material "folder" glyph as a local vector (not in material-icons-core). */
private val FolderIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Folder",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(10f, 4f)
            lineTo(4f, 4f)
            curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f)
            lineTo(2f, 18f)
            curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
            lineTo(20f, 20f)
            curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
            lineTo(22f, 8f)
            curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
            lineTo(12f, 6f)
            lineTo(10f, 4f)
            close()
        }
    }.build()
}

private data class StatusEvent(val id: Long, val message: String)

private fun monotonicNowMs(): Long = SystemClock.elapsedRealtime()

private fun isDeviceSecure(context: Context): Boolean {
    val keyguard = runCatching {
        context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    }.getOrNull() ?: return false
    return runCatching { keyguard.isDeviceSecure }.getOrDefault(false)
}

@Suppress("DEPRECATION")
@SuppressLint("Deprecated")
private fun createDeviceCredentialIntent(keyguard: KeyguardManager?): Intent? =
    keyguard?.createConfirmDeviceCredentialIntent(null, "Unlock WebDAV Sync")

/** Opens the system security settings page, falling back to main Settings. */
private fun openSystemSecuritySettings(context: Context): Boolean {
    val securityResolvable = runCatching {
        context.packageManager.resolveActivity(Intent(SecurityUi.SECURITY_SETTINGS_ACTION), 0) != null
    }.getOrDefault(false)
    for (action in SecurityUi.securitySettingsActions(securityResolvable)) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return true
    }
    return false
}

private fun currentDeviceInfo(): SecurityUi.DeviceInfo = SecurityUi.DeviceInfo(
    androidVersion = Build.VERSION.RELEASE ?: "",
    deviceModel = listOfNotNull(
        Build.MANUFACTURER?.takeIf { it.isNotBlank() },
        Build.MODEL?.takeIf { it.isNotBlank() },
    ).distinct().joinToString(" ").ifBlank { "Android device" },
    locale = Locale.getDefault().toLanguageTag(),
    timezone = java.util.TimeZone.getDefault().id,
)

@Composable
fun WebDavSyncApp(
    deepLinkEvents: StateFlow<AutomationDeepLinkEvent?>? = null,
) {
    val context = LocalContext.current
    val store = remember { Store(context) }
    val state by store.stateFlow.collectAsStateWithLifecycle(initialValue = null)
    val deepLinkFlow = remember(deepLinkEvents) {
        deepLinkEvents ?: MutableStateFlow<AutomationDeepLinkEvent?>(null)
    }
    // Pending deep-link events are stored as saveable primitives (id +
    // canonical route/error code) so rotation/process recreation preserves
    // them without re-emitting already-consumed intents. This is saved
    // instance state only: if Android clears the task or kills the process
    // without restoring state, a pending link/confirmation is lost and the
    // link must be opened again (never auto-replayed from a stale Intent).
    var pendingDeepLinkId by rememberSaveable { mutableLongStateOf(0L) }
    var pendingDeepLinkPayload by rememberSaveable { mutableStateOf("") }
    val pendingDeepLink = remember(pendingDeepLinkId, pendingDeepLinkPayload) {
        if (pendingDeepLinkId == 0L) {
            null
        } else {
            AutomationUi.decodeDeepLinkEvent(pendingDeepLinkId, pendingDeepLinkPayload)
        }
    }
    LaunchedEffect(deepLinkFlow) {
        deepLinkFlow.collect { event ->
            if (event != null) {
                val encoded = AutomationUi.encodeDeepLinkEvent(event)
                if (encoded != null) {
                    pendingDeepLinkId = event.id
                    pendingDeepLinkPayload = encoded
                }
            }
        }
    }
    val darkTheme = when (state?.settings?.themeMode ?: ThemeMode.SYSTEM) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val reducedMotion = rememberReducedMotion()

    // SEC-01 root app-lock gate: applies to every screen/intent path because
    // the whole app shell (settings, logs, forms) renders only when unlocked.
    val loadedSettings = state?.settings
    val lockSettings = remember(loadedSettings) {
        SecurityUi.toAppLockSettings(loadedSettings ?: AppSettings())
    }
    val latestLockSettings = rememberUpdatedState(lockSettings)
    var controller by remember {
        mutableStateOf(
            AppLockController(
                settings = SecurityUi.toAppLockSettings(AppSettings()),
                deviceSecure = isDeviceSecure(context),
            ),
        )
    }
    var lockError by remember { mutableStateOf<String?>(null) }

    fun syncedController(nowMs: Long = monotonicNowMs()): AppLockController =
        controller.onSettingsChanged(latestLockSettings.value, nowMs)

    val authLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val now = monotonicNowMs()
        val secure = isDeviceSecure(context)
        val base = syncedController(now).onDeviceSecureChanged(secure)
        controller = if (result.resultCode == Activity.RESULT_OK) {
            lockError = null
            base.onAuthResult(true, now)
        } else {
            lockError = "Unlock was cancelled or failed. Try again."
            base.onAuthResult(false, now)
        }
    }

    LaunchedEffect(lockSettings) {
        controller = controller.onSettingsChanged(lockSettings, monotonicNowMs())
        if (!lockSettings.enabled) lockError = null
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            val now = monotonicNowMs()
            when (event) {
                Lifecycle.Event.ON_START ->
                    controller = syncedController(now).onStart(now)
                Lifecycle.Event.ON_STOP ->
                    controller = syncedController(now).onStop(now)
                Lifecycle.Event.ON_RESUME -> {
                    val secure = isDeviceSecure(context)
                    controller = syncedController(now).onDeviceSecureChanged(secure)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    val now = monotonicNowMs()
                    controller = syncedController(now).onScreenOff(now)
                }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context.applicationContext,
                receiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
        onDispose {
            if (registered) {
                runCatching { context.applicationContext.unregisterReceiver(receiver) }
            }
        }
    }

    val gateNow = monotonicNowMs()
    val gateController = controller.onSettingsChanged(lockSettings, gateNow)
    val gateLocked = state != null && gateController.requiresUnlock(gateNow)

    // Activity-scoped pending debug-bundle export + SAF launcher live outside
    // the lock gate so a prepared bundle and picker result survive rotation,
    // locking and unlocking (no composable-local loss / no large Bundle).
    val debugExportVm: DebugBundleExportViewModel = viewModel()
    val debugExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        debugExportVm.onPickerResult(context.applicationContext, uri)
    }
    val launchDebugBundlePicker: (String) -> Boolean = remember(debugExportPicker) {
        { fileName -> runCatching { debugExportPicker.launch(fileName) }.isSuccess }
    }
    // Activity-scoped SEC-02 configuration backup operations + SAF launchers
    // also live outside the lock gate so pending archives and picker results
    // survive rotation, locking and unlocking (bytes stay in memory).
    val configArchiveVm: ConfigArchiveViewModel = viewModel()
    val configExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigArchiveUi.CONFIG_MIME_TYPE),
    ) { uri ->
        configArchiveVm.onExportPickerResult(context.applicationContext, uri)
    }
    val configImportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        configArchiveVm.onImportPickerResult(context.applicationContext, uri)
    }
    val launchConfigExportPicker: (String) -> Boolean = remember(configExportPicker) {
        { fileName -> runCatching { configExportPicker.launch(fileName) }.isSuccess }
    }
    val launchConfigImportPicker: () -> Boolean = remember(configImportPicker) {
        {
            runCatching {
                configImportPicker.launch(arrayOf(ConfigArchiveUi.CONFIG_MIME_TYPE))
            }.isSuccess
        }
    }

    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
        WebDavSyncTheme(darkTheme = darkTheme) {
            when {
                state == null -> AppLockLoadingScreen()
                gateLocked -> AppLockScreen(
                    controller = gateController,
                    errorMessage = lockError,
                    onOpenSecuritySettings = {
                        if (!openSystemSecuritySettings(context)) {
                            lockError = "Could not open system security settings."
                        }
                    },
                    onUnlock = unlock@{
                        val now = monotonicNowMs()
                        val keyguard = runCatching {
                            context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        }.getOrNull()
                        val secure = runCatching {
                            keyguard?.isDeviceSecure == true
                        }.getOrDefault(false)
                        controller = syncedController(now).onDeviceSecureChanged(secure)
                        if (!secure) {
                            lockError = null
                            return@unlock
                        }
                        val base = controller
                        val activity = context.findActivity()
                        val intent = runCatching {
                            createDeviceCredentialIntent(keyguard)
                        }.getOrNull()
                        if (activity == null || intent == null) {
                            lockError = "Device screen lock is not available right now. " +
                                SecurityUi.DEVICE_INSECURE_GUIDANCE + "."
                            controller = base.onAuthenticationFailed()
                            return@unlock
                        }
                        val launched = runCatching { authLauncher.launch(intent) }.isSuccess
                        if (!launched) {
                            lockError = "Could not open the device unlock prompt. Try again."
                            controller = base.onAuthenticationFailed()
                        }
                    },
                )
                else -> WebDavSyncAppContent(
                    debugExportVm = debugExportVm,
                    launchDebugBundlePicker = launchDebugBundlePicker,
                    configArchiveVm = configArchiveVm,
                    launchConfigExportPicker = launchConfigExportPicker,
                    launchConfigImportPicker = launchConfigImportPicker,
                    pendingDeepLink = pendingDeepLink,
                    onDeepLinkConsumed = { id ->
                        if (pendingDeepLinkId == id) {
                            pendingDeepLinkId = 0L
                            pendingDeepLinkPayload = ""
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AppLockLoadingScreen() {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Loading…")
            }
        }
    }
}

@Composable
private fun AppLockScreen(
    controller: AppLockController,
    errorMessage: String?,
    onOpenSecuritySettings: () -> Unit,
    onUnlock: () -> Unit,
) {
    val gateState = SecurityUi.appLockGateState(
        deviceSecure = controller.deviceSecure,
        configValid = controller.settings.validate().valid,
    )
    // Consume back while locked so the gate cannot be dismissed/left open.
    BackHandler(enabled = true) { }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Filled.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    "App locked",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    "Unlock WebDAV Sync with your device screen lock.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                gateState.guidance?.let { guidance ->
                    Text(
                        guidance,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (gateState.showUnlock) {
                    Button(
                        onClick = onUnlock,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                    ) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Unlock")
                    }
                }
                if (gateState.showSettingsShortcut) {
                    OutlinedButton(
                        onClick = onOpenSecuritySettings,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(SecurityUi.OPEN_SECURITY_SETTINGS_LABEL)
                    }
                }
                val shownError = errorMessage ?: if (controller.failedAttempts > 0) {
                    "Unlock was cancelled or failed. Try again."
                } else {
                    null
                }
                if (shownError != null) {
                    Text(
                        shownError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Text(
                    "Uses your device PIN, pattern, password or biometric. " +
                        "This app does not store an in-app PIN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WebDavSyncAppContent(
    debugExportVm: DebugBundleExportViewModel,
    launchDebugBundlePicker: (String) -> Boolean,
    configArchiveVm: ConfigArchiveViewModel,
    launchConfigExportPicker: (String) -> Boolean,
    launchConfigImportPicker: () -> Boolean,
    pendingDeepLink: AutomationDeepLinkEvent?,
    onDeepLinkConsumed: (Long) -> Unit,
) {
    val context = LocalContext.current
    val store = remember { Store(context) }
    val state by store.stateFlow.collectAsStateWithLifecycle(initialValue = null)
    val syncVm: SyncViewModel = viewModel()
    val busy by syncVm.busy.collectAsStateWithLifecycle()
    val pendingSafetyBlock by syncVm.pendingSafetyBlock.collectAsStateWithLifecycle()
    val activeTransfer by ActiveTransfer.state.collectAsStateWithLifecycle(
        initialValue = ActiveTransfer.current(),
    )
    val syncActive = busy || activeTransfer?.let { it.control != null && it.isActive } == true
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var statusEvent by remember { mutableStateOf<StatusEvent?>(null) }
    var statusSeq by remember { mutableLongStateOf(0L) }
    fun setStatus(message: String) {
        statusSeq += 1
        statusEvent = StatusEvent(statusSeq, message)
    }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val saveableStateHolder = rememberSaveableStateHolder()
    var formOpen by remember { mutableStateOf(false) }
    var pendingNav by remember { mutableStateOf<Screen?>(null) }
    var ruleToInspect by rememberSaveable { mutableStateOf<String?>(null) }
    // Deep-link sync confirmation survives rotation/process recreation via
    // saveable route fields; the model/messages are rebuilt deterministically.
    var confirmRuleId by rememberSaveable { mutableStateOf("") }
    var confirmBypass by rememberSaveable { mutableStateOf(false) }
    var confirmRuleName by rememberSaveable { mutableStateOf("") }
    val pendingSyncConfirmation = remember(confirmRuleId, confirmBypass, confirmRuleName) {
        if (confirmRuleId.isEmpty()) {
            null
        } else {
            AutomationUi.PendingSyncConfirmation(
                ruleId = confirmRuleId,
                bypassConditions = confirmBypass,
                ruleName = confirmRuleName.takeIf { it.isNotEmpty() },
            )
        }
    }
    val deepLinkSyncConfirm = pendingSyncConfirmation?.toModel()

    // Self-heal the periodic schedule on app start (UPDATE is idempotent).
    LaunchedEffect(Unit) {
        runCatching {
            val loaded = store.load()
            SyncScheduler.schedule(context, loaded.settings, loaded.rules)
        }
    }
    // Upgrading users with an existing background schedule never went
    // through the Settings save path, so ask for notification permission once
    // here (Android 13+); denying does not stop sync.
    var askedNotificationPermission by rememberSaveable { mutableStateOf(false) }
    val startupNotificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(state?.settings?.scheduleHours, state?.settings?.scheduleSpec) {
        val settings = state?.settings ?: return@LaunchedEffect
        if (!askedNotificationPermission &&
            DiagnosticsUi.hasScheduledBackgroundWork(settings) &&
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askedNotificationPermission = true
            runCatching { startupNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }
    LaunchedEffect(state?.corruptKeys, state?.storeReset) {
        val loaded = state ?: return@LaunchedEffect
        if (loaded.corruptKeys.isNotEmpty()) {
            runCatching { store.preserveCorruptBackups() }
            setStatus(
                "Some saved data could not be read (${loaded.corruptKeys.joinToString(", ")}). " +
                    "The original data was backed up and defaults are used for those items.",
            )
        } else if (loaded.storeReset) {
            setStatus(
                "Local app data was reset after a storage error. " +
                    "Re-add servers and folder rules if they are missing.",
            )
        }
    }
    // Snackbar pipeline: keyed on a unique event; statusEvent is cleared only
    // AFTER showSnackbar returns (clearing before would cancel the effect).
    LaunchedEffect(statusEvent) {
        val ev = statusEvent ?: return@LaunchedEffect
        try {
            snackbarHostState.showSnackbar(
                message = ev.message,
                withDismissAction = true,
                duration = if (ev.message.length > 70) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        } finally {
            if (statusEvent?.id == ev.id) statusEvent = null
        }
    }

    LaunchedEffect(syncVm) {
        syncVm.message.collect { message ->
            if (message != null) {
                setStatus(message)
                syncVm.clearMessage()
            }
        }
    }
    val onSyncNow: () -> Unit = { syncVm.syncNow() }
    val onPauseTransfer: () -> Unit = { syncVm.pauseActiveTransfer() }
    val onResumeTransfer: () -> Unit = {
        if (!syncVm.resumeActiveTransfer()) syncVm.syncNow()
    }
    val onCancelTransfer: () -> Unit = {
        if (!syncVm.cancelActiveTransfer()) {
            val source = activeTransfer?.source
            if (syncVm.clearPausedTransfer()) {
                val plan = NotificationActionRouter.decidePausedCardCancel(
                    activeState = null,
                    activeSource = source,
                )
                if (plan.dismissPausedNotification) {
                    NotificationHelper.cancelPaused(context)
                }
                if (plan.cancelRetryWork) {
                    runCatching { SyncScheduler.cancelRetry(context) }
                }
            }
        }
    }

    fun navigateTo(dest: Screen) {
        if (dest == screen) return
        if (formOpen) pendingNav = dest else screen = dest
    }

    // AUTO-04 deep links are processed only inside this unlocked content
    // composable (the root App lock gate hides it while locked). Sync routes
    // never auto-run: they open an explicit confirmation dialog; navigation
    // routes only select a screen/rule. Invalid links are a safe message.
    LaunchedEffect(pendingDeepLink, state) {
        val event = pendingDeepLink ?: return@LaunchedEffect
        val loaded = state ?: return@LaunchedEffect
        when (val result = event.result) {
            is DeepLinkIntentResult.None -> onDeepLinkConsumed(event.id)
            is DeepLinkIntentResult.Invalid -> {
                setStatus(AutomationUi.DEEP_LINK_INVALID_MESSAGE)
                onDeepLinkConsumed(event.id)
            }
            is DeepLinkIntentResult.Valid -> {
                val nav = AutomationUi.navigationFor(result.link)
                when (nav.destination) {
                    AutomationUi.DeepLinkDestination.SETTINGS -> {
                        navigateTo(Screen.SETTINGS)
                        onDeepLinkConsumed(event.id)
                    }
                    AutomationUi.DeepLinkDestination.LOGS -> {
                        navigateTo(Screen.LOGS)
                        onDeepLinkConsumed(event.id)
                    }
                    AutomationUi.DeepLinkDestination.TRANSFER -> {
                        navigateTo(Screen.HOME)
                        onDeepLinkConsumed(event.id)
                    }
                    AutomationUi.DeepLinkDestination.RULE -> {
                        val ruleId = nav.ruleId
                        if (ruleId != null && loaded.rules.any { it.id == ruleId }) {
                            navigateTo(Screen.FOLDERS)
                            ruleToInspect = ruleId
                        } else {
                            setStatus(AutomationUi.DEEP_LINK_RULE_NOT_FOUND_MESSAGE)
                        }
                        onDeepLinkConsumed(event.id)
                    }
                    AutomationUi.DeepLinkDestination.SYNC_CONFIRMATION -> {
                        val link = result.link as? DeepLink.SyncRule
                        val rule = link?.let { l -> loaded.rules.firstOrNull { it.id == l.ruleId } }
                        when {
                            link == null -> setStatus(AutomationUi.DEEP_LINK_INVALID_MESSAGE)
                            rule == null -> {
                                scope.launch {
                                    AutomationDispatcher.recordAudit(
                                        store = store,
                                        caller = AutomationCaller.deepLink(),
                                        action = AutomationAction.SYNC_RULE,
                                        outcome = AuditOutcome.NOT_FOUND,
                                        targetRuleId = link.ruleId,
                                        detail = "Deep link sync target rule was not found.",
                                    )
                                }
                                setStatus(AutomationUi.DEEP_LINK_RULE_NOT_FOUND_MESSAGE)
                            }
                            else -> {
                                confirmRuleId = link.ruleId
                                confirmBypass = link.bypassConditions
                                confirmRuleName = rule.name
                            }
                        }
                        onDeepLinkConsumed(event.id)
                    }
                }
            }
        }
    }

    val latestLog = SyncPresentation.latestLog(state?.logs.orEmpty())
    val latestIssue = latestLog != null && latestLog.outcome != LogOutcome.SUCCESS &&
        latestLog.id != state?.lastSeenLogId

    val screenContent: @Composable (PaddingValues) -> Unit = { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(16.dp),
            ) {
                val loaded = state
                if (loaded == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Loading…")
                    }
                } else {
                    // Saves/restores every destination's rememberSaveable state
                    // across tab switches AND adaptive-branch changes, so open
                    // forms keep their draft instead of being silently lost.
                    saveableStateHolder.SaveableStateProvider(screen.name) {
                        when (screen) {
                            Screen.HOME -> HomeScreen(
                                state = loaded,
                                busy = busy,
                                activeTransfer = activeTransfer,
                                onSyncNow = onSyncNow,
                                onPauseTransfer = onPauseTransfer,
                                onResumeTransfer = onResumeTransfer,
                                onCancelTransfer = onCancelTransfer,
                                onOpenTab = { navigateTo(it) },
                                onAcknowledgeReset = {
                                    scope.launch { runCatching { store.acknowledgeStoreReset() } }
                                },
                            )
                            Screen.SERVERS -> ServersScreen(
                                store = store, state = loaded, scope = scope, busy = busy,
                                onChanged = {}, setStatus = { setStatus(it) },
                                onFormOpenChange = { formOpen = it },
                            )
                            Screen.FOLDERS -> FoldersScreen(
                                store = store, state = loaded, scope = scope, busy = busy,
                                onChanged = {}, setStatus = { setStatus(it) },
                                onOpenServers = { navigateTo(Screen.SERVERS) },
                                onFormOpenChange = { formOpen = it },
                                onSyncNow = onSyncNow,
                                onOpenLogs = { navigateTo(Screen.LOGS) },
                                openRuleId = ruleToInspect,
                                onOpenRuleConsumed = { ruleToInspect = null },
                            )
                            Screen.SETTINGS -> SettingsScreen(
                                store = store, state = loaded, scope = scope, busy = busy,
                                syncActive = syncActive,
                                onChanged = {}, setStatus = { setStatus(it) },
                                onFormOpenChange = { formOpen = it },
                                debugExportVm = debugExportVm,
                                launchDebugBundlePicker = launchDebugBundlePicker,
                                configArchiveVm = configArchiveVm,
                                launchConfigExportPicker = launchConfigExportPicker,
                                launchConfigImportPicker = launchConfigImportPicker,
                            )
                            Screen.LOGS -> LogsScreen(
                                store = store, state = loaded, scope = scope, onChanged = {},
                                onSeen = { id -> scope.launch { store.markLogSeen(id) } },
                                onSyncNow = onSyncNow,
                            )
                        }
                    }
                }
            }
        }
    }

    // Adaptive shell: bottom bar on phones (<600dp), navigation rail on
    // medium widths (600–839dp), permanent sidebar drawer on expanded
    // widths (>=840dp). One destination model drives all three.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Short landscape phones: the rail drops its brand header and lets
        // the destinations scroll so nothing is clipped off-screen.
        val compactRail = maxHeight < 480.dp
        when {
            maxWidth >= 840.dp -> PermanentNavigationDrawer(
                drawerContent = {
                    SidebarContent(
                        state = state, screen = screen, latestIssue = latestIssue,
                        onSelect = { navigateTo(it) },
                    )
                },
            ) {
                AppScaffold(
                    screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                    onSyncNow = onSyncNow, formOpen = formOpen,
                ) { p -> screenContent(p) }
            }

            maxWidth >= 600.dp -> Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    header = {
                        if (!compactRail) BrandMark(Modifier.padding(vertical = 12.dp))
                    },
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Screen.entries.forEach { dest ->
                            val issue = dest == Screen.LOGS && latestIssue
                            NavigationRailItem(
                                selected = screen == dest,
                                onClick = { navigateTo(dest) },
                                modifier = Modifier.semantics {
                                    if (issue) stateDescription = "Latest sync needs attention"
                                },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (issue) Badge { Text("!") }
                                        },
                                    ) { Icon(dest.icon, contentDescription = null) }
                                },
                                label = {
                                    Text(dest.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                            )
                        }
                    }
                }
                AppScaffold(
                    modifier = Modifier.weight(1f),
                    screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                    onSyncNow = onSyncNow, formOpen = formOpen,
                ) { p -> screenContent(p) }
            }

            else -> AppScaffold(
                screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                onSyncNow = onSyncNow, formOpen = formOpen,
                bottomBar = {
                    NavigationBar {
                        Screen.entries.forEach { dest ->
                            val issue = dest == Screen.LOGS && latestIssue
                            NavigationBarItem(
                                selected = screen == dest,
                                onClick = { navigateTo(dest) },
                                modifier = Modifier.semantics {
                                    if (issue) stateDescription = "Latest sync needs attention"
                                },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (issue) Badge { Text("!") }
                                        },
                                    ) { Icon(dest.icon, contentDescription = null) }
                                },
                                label = {
                                    Text(dest.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                            )
                        }
                    }
                },
            ) { p -> screenContent(p) }
        }
    }

    deepLinkSyncConfirm?.let { model ->
        val cancelLinkSync: () -> Unit = {
            confirmRuleId = ""
            confirmBypass = false
            confirmRuleName = ""
            scope.launch {
                AutomationDispatcher.recordAudit(
                    store = store,
                    caller = AutomationCaller.deepLink(),
                    action = AutomationAction.SYNC_RULE,
                    outcome = AuditOutcome.NO_OP,
                    targetRuleId = model.ruleId,
                    detail = "Deep link sync cancelled by user.",
                )
            }
            setStatus("Sync link cancelled.")
        }
        AlertDialog(
            onDismissRequest = cancelLinkSync,
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = if (model.bypassConditions) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            },
            title = { Text(model.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(model.message, style = MaterialTheme.typography.bodyMedium)
                    model.details.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (model.bypassConditions) {
                        WarningCard(
                            "Bypass conditions only skips schedule/device condition gates. " +
                                "Disabled rules and sync safety brakes still apply.",
                            isError = true,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmRuleId = ""
                        confirmBypass = false
                        confirmRuleName = ""
                        val request = AutomationRequest.SyncRule(
                            ruleId = model.ruleId,
                            bypassConditions = model.bypassConditions,
                        )
                        scope.launch {
                            val result = AutomationDispatcher.executeAndAudit(
                                context = context,
                                store = store,
                                caller = AutomationCaller.deepLink(),
                                request = request,
                                allowOpenRule = false,
                            )
                            setStatus(AutomationUi.resultMessage(request, result.outcome.name))
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(model.confirmLabel) }
            },
            dismissButton = {
                TextButton(
                    onClick = cancelLinkSync,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(model.cancelLabel) }
            },
        )
    }

    pendingSafetyBlock?.let { model ->
        AlertDialog(
            onDismissRequest = { syncVm.cancelPendingSafetyBlock() },
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(model.title) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        model.message,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Text(
                                model.reasonLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ) {
                            Text(
                                "${model.deleteCount} / ${model.totalCount} items (${model.percentLabel})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    model.details.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    WarningCard(
                        if (SafetyUi.canConfirm(model)) {
                            "The blocked rule's files were not deleted, moved or replaced and its sync records " +
                                "are untouched. Engine temp cleanup is deferred. Earlier rules in a multi-rule " +
                                "run may have completed; later rules were not run. Confirming applies only to " +
                                "this exact plan once; if files changed since, the run is blocked again with new counts."
                        } else {
                            "This deletion target is blocked by path/root safety and cannot be confirmed or " +
                                "bypassed. The blocked rule's files were not changed; fix the local/remote " +
                                "files or rule filters instead."
                        },
                        isError = !SafetyUi.canConfirm(model),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !busy && SafetyUi.canConfirm(model),
                    onClick = {
                        if (!syncVm.approveBlockedAndSync(model)) {
                            setStatus("Could not start the approved sync — try again from Sync now.")
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(model.confirmLabel) }
            },
            dismissButton = {
                TextButton(
                    onClick = { syncVm.cancelPendingSafetyBlock() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(model.cancelLabel) }
            },
        )
    }

    pendingNav?.let { dest ->
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Discard unsaved changes?") },
            text = { Text("The form you are editing has not been saved. Leave it and go to ${dest.label}?") },
            confirmButton = {
                TextButton(onClick = {
                    pendingNav = null
                    formOpen = false
                    // Drop the saved form state so the discarded draft does
                    // not reappear the next time this tab is opened.
                    saveableStateHolder.removeState(screen.name)
                    screen = dest
                }) { Text("Discard and leave", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingNav = null }) { Text("Keep editing") }
            },
            onDismissRequest = { pendingNav = null },
        )
    }
}

@Composable
private fun BrandMark(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
        modifier = modifier.size(48.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.Refresh,
                contentDescription = null,
                tint = contentColor,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppScaffold(
    screen: Screen,
    busy: Boolean,
    snackbarHostState: SnackbarHostState,
    onSyncNow: () -> Unit,
    modifier: Modifier = Modifier,
    formOpen: Boolean = false,
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        screen.label,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() },
                    )
                },
                actions = {
                    IconButton(onClick = onSyncNow, enabled = !busy) {
                        if (busy) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .semantics {
                                        contentDescription = "Syncing"
                                        liveRegion = LiveRegionMode.Polite
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            }
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Sync now")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        bottomBar = bottomBar,
        // Keep snackbars above the sticky Save/Cancel bar while a form is open.
        snackbarHost = {
            SnackbarHost(
                snackbarHostState,
                modifier = if (formOpen) Modifier.padding(bottom = 76.dp) else Modifier,
            )
        },
        content = content,
    )
}

@Composable
private fun SidebarContent(
    state: AppState?,
    screen: Screen,
    latestIssue: Boolean,
    onSelect: (Screen) -> Unit,
) {
    PermanentDrawerSheet(modifier = Modifier.width(300.dp)) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark()
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("WebDAV Sync", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Private WebDAV sync",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            // Destinations scroll on short heights / large fonts; the
            // footer stays pinned below.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                Screen.entries.forEach { dest ->
                    val issue = dest == Screen.LOGS && latestIssue
                    NavigationDrawerItem(
                        selected = screen == dest,
                        onClick = { onSelect(dest) },
                        modifier = Modifier.semantics {
                            if (issue) stateDescription = "Latest sync needs attention"
                        },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (issue) Badge { Text("!") }
                                },
                            ) { Icon(dest.icon, contentDescription = null) }
                        },
                        label = { Text(dest.label) },
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
            HorizontalDivider()
            AccountFooter(state = state, onClick = { onSelect(Screen.SERVERS) })
            Text(
                "Version ${com.webdavsync.BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun AccountFooter(state: AppState?, onClick: () -> Unit) {
    val profiles = state?.profiles.orEmpty()
    val activeFolders = state?.rules?.count { it.enabled } ?: 0
    val title = when {
        profiles.isEmpty() -> "No WebDAV account yet"
        profiles.size == 1 -> profiles[0].name
        else -> "${profiles.size} servers"
    }
    val host = profiles.firstOrNull()?.let {
        runCatching { java.net.URI(it.baseUrl).host }.getOrNull()
    }
    val subtitle = listOfNotNull(
        host,
        "$activeFolders active folder${if (activeFolders == 1) "" else "s"}",
    ).joinToString(" • ")
    val badgeText = if (profiles.size == 1) {
        profiles[0].name.trim().firstOrNull()?.uppercase() ?: "?"
    } else {
        profiles.size.toString()
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = "Open servers", onClick = onClick)
            .padding(vertical = 12.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    badgeText,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---------------------------------------------------------------- Home

/**
 * Snapshots references to the state-derived redaction inputs on the main
 * thread, then builds the dictionaries (profiles/rules/synced records/log
 * conflicts/percent-decoding) and compiles matchers off the main thread.
 * Screens render a safe loading placeholder until
 * [SecurityUi.RedactionUiContext] is ready rather than touching persistent
 * state-derived work during composition. When any snapshotted input changes
 * (including logs conflicts or redaction level), the old ready context is
 * dropped immediately and a fresh context must be built, so stale redaction
 * settings/dictionaries are never used for the new state.
 */
@Composable
private fun rememberPreparedRedactionContext(state: AppState): SecurityUi.RedactionUiContext? {
    val snapshot = remember(
        state.profiles,
        state.rules,
        state.settings.logRedactionLevel,
        state.syncedFiles,
        state.logs,
    ) { SecurityUi.redactionSnapshot(state) }
    val cache = remember { mutableStateOf(SecurityUi.RedactionContextCacheState()) }
    LaunchedEffect(snapshot) {
        val built = withContext(Dispatchers.Default) {
            SecurityUi.redactionContext(snapshot).also { it.warmUp() }
        }
        cache.value = cache.value.updated(snapshot, built)
    }
    // Keep the previous ready context during log/synced rebuilds so the
    // dashboard card does not flicker/disappear; drop immediately on changed
    // profile/rule dictionaries or redaction level so stale/weaker redaction
    // is never used for new state.
    return cache.value.usableContextFor(snapshot)
}

@Composable
private fun StatusChip(
    text: String,
    containerColor: Color,
    contentColor: Color,
    icon: ImageVector? = null,
) {
    Surface(shape = RoundedCornerShape(50), color = containerColor) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(text, style = MaterialTheme.typography.labelMedium, color = contentColor)
        }
    }
}

@Composable
private fun SectionHeader(title: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
private fun EmptyState(
    icon: ImageVector,
    title: String,
    message: String,
    ctaLabel: String? = null,
    onCta: (() -> Unit)? = null,
    inline: Boolean = false,
) {
    val card: @Composable () -> Unit = {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
            ) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .padding(14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 320.dp),
                )
                if (ctaLabel != null && onCta != null) {
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onCta) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(ctaLabel)
                    }
                }
            }
        }
    }
    if (inline) {
        // Compact variant for use inside scrollable / lazy screens (no fillMaxSize).
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { card() }
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Scrollable so the CTA is never clipped at 200% font scale / small screens.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { card() }
        }
    }
}

@Composable
private fun HomeScreen(
    state: AppState,
    busy: Boolean,
    activeTransfer: ActiveTransferSnapshot?,
    onSyncNow: () -> Unit,
    onPauseTransfer: () -> Unit,
    onResumeTransfer: () -> Unit,
    onCancelTransfer: () -> Unit,
    onOpenTab: (Screen) -> Unit,
    onAcknowledgeReset: () -> Unit,
) {
    val enabledRules = state.rules.count { it.enabled }
    val workerTickMinutes = ScheduleFormUi.workerTickMinutes(state.settings, state.rules)
    val privacyContext = rememberPreparedRedactionContext(state)
    val activeRuleId = activeTransfer?.progress?.ruleId
    val activeLog = remember(state.logs, activeRuleId) {
        activeRuleId?.let { SyncPresentation.latestLogForRule(state.logs, it) }
            ?: SyncPresentation.latestLog(state.logs)
    }
    val activeModel = remember(
        activeTransfer,
        privacyContext,
        activeLog?.id,
        activeLog?.message,
        state.settings.logRedactionLevel,
    ) {
        when {
            activeTransfer == null -> TransferUi.TransferCardModel.HIDDEN
            privacyContext == null &&
                SecurityUi.parseRedactionLevel(state.settings.logRedactionLevel) != LogRedactionLevel.NONE ->
                TransferUi.TransferCardModel.HIDDEN
            else -> TransferUi.cardModel(activeTransfer, privacyContext, activeLog?.message)
        }
    }
    val rawNeededLogs = remember(state.logs, state.rules) {
        val byId = LinkedHashMap<String, com.webdavsync.data.SyncLogEntry>()
        for (log in SyncPresentation.latestLogs(state.logs, 3)) byId[log.id] = log
        for (rule in state.rules.take(3)) {
            SyncPresentation.latestLogForRule(state.logs, rule.id)?.let { byId.putIfAbsent(it.id, it) }
        }
        byId.values.toList()
    }
    // Redact only the needed Home slice (latest 3 + one last-run per shown
    // folder), batched once with the prepared matchers.
    val redactedNeededLogs = remember(rawNeededLogs, privacyContext) {
        privacyContext?.let { SecurityUi.redactLogsForDisplay(rawNeededLogs, it) }
    }
    val redactedLogsById = remember(redactedNeededLogs) {
        redactedNeededLogs?.associateBy { it.id }.orEmpty()
    }
    val displayActivityLogs = remember(state.logs, redactedLogsById) {
        SyncPresentation.latestLogs(state.logs, 3).mapNotNull { redactedLogsById[it.id] }
    }
    val scheduleText = if (workerTickMinutes == null) {
        "Manual only · tap Sync now"
    } else {
        "Background checks every ${ScheduleFormUi.formatTick(workerTickMinutes)} (best-effort) · " +
            if (state.settings.networkMode == NetworkMode.WIFI_ONLY) "Wi-Fi/unmetered only" else "any network"
    }
    val ready = state.profiles.isNotEmpty() && state.rules.isNotEmpty()
    val headline = SyncPresentation.dashboardHeadline(
        state.profiles.size, state.rules, state.logs, busy, state.settings,
    )
    val needsReview = SyncPresentation.rulesNeedingReview(state.rules, state.logs, state.settings)
    val lastSuccess = SyncPresentation.latestLogWhere(state.logs) { it.outcome == LogOutcome.SUCCESS }
    val nowMs = System.currentTimeMillis()
    val tracked = SyncPresentation.trackedTotals(state.syncedFiles, rules = state.rules)
    val homeHistory = remember(state.runMetrics, privacyContext) {
        if (privacyContext == null) emptyList()
        else SecurityUi.redactRunMetricsForDisplay(
            SyncPresentation.recentRunMetrics(state.runMetrics, 3),
            privacyContext,
        )
    }
    val homeRuleLabel: (String?) -> String? = remember(state.rules, privacyContext) {
        { id ->
            id?.let { ruleId ->
                state.rules.firstOrNull { it.id == ruleId }?.name?.let { name ->
                    privacyContext?.let { SecurityUi.redactTextForDisplay(name, it) } ?: name
                }
            }
        }
    }
    val homeMetricsSummary = remember(state.runMetrics) { SyncMetrics.summarize(state.runMetrics) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        // Active transfer dashboard (manual, scheduled and retry runs).
        if (activeModel.visible) {
            item(key = "active-transfer") {
                ActiveTransferCard(
                    model = activeModel,
                    onPause = onPauseTransfer,
                    onResume = onResumeTransfer,
                    onCancel = onCancelTransfer,
                )
            }
        }

        // Hero / readiness card
        item(key = "hero") {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Contrasting container: the hero card is already primaryContainer.
                        BrandMark(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                headline,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            if (lastSuccess != null) {
                                Text(
                                    "Last clean run ${SyncPresentation.relativeTime(System.currentTimeMillis(), lastSuccess.timestampEpochMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        scheduleText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onSyncNow,
                        enabled = !busy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("Syncing…")
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text("Sync now")
                        }
                    }
                }
            }
        }

        // Needs attention summary (replaces hunting through Logs)
        if (needsReview.isNotEmpty()) {
            item(key = "needs-review") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            "Needs attention (${needsReview.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            needsReview.joinToString(", ") { it.name } +
                                " — the last run had issues/conflicts or the schedule is invalid. Open Folders for per-folder details or Logs for messages.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row {
                            TextButton(onClick = { onOpenTab(Screen.FOLDERS) }) {
                                Text("Open Folders", color = MaterialTheme.colorScheme.onErrorContainer)
                            }
                            TextButton(onClick = { onOpenTab(Screen.LOGS) }) {
                                Text("Open Logs", color = MaterialTheme.colorScheme.onErrorContainer)
                            }
                        }
                    }
                }
            }
        }

        // Overview
        item(key = "overview") {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    OverviewRow(
                        icon = Icons.Filled.AccountCircle,
                        label = "WebDAV accounts",
                        value = state.profiles.size.toString(),
                        onClick = { onOpenTab(Screen.SERVERS) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OverviewRow(
                        icon = FolderIcon,
                        label = "Active folders",
                        value = "$enabledRules/${state.rules.size}",
                        onClick = { onOpenTab(Screen.FOLDERS) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OverviewRow(
                        icon = Icons.Filled.CheckCircle,
                        label = "Tracked files",
                        value = "${tracked.files} · ${SyncPresentation.formatBytes(tracked.bytes)}",
                        onClick = { onOpenTab(Screen.FOLDERS) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OverviewRow(
                        icon = Icons.Filled.Settings,
                        label = "Schedule",
                        value = ScheduleFormUi.globalScheduleSummary(state.settings),
                        onClick = { onOpenTab(Screen.SETTINGS) },
                    )
                }
            }
        }

        // Local observability metrics / recent run history (ARCH-08, local-only)
        if (homeHistory.isNotEmpty()) {
            item(key = "home-metrics") {
                LocalObservabilityCard(
                    summary = homeMetricsSummary,
                    history = homeHistory,
                    diagnostics = emptyList(),
                    ruleLabel = homeRuleLabel,
                    maxDiagnostics = 0,
                )
            }
        }

        // Setup checklist (only while incomplete)
        if (!ready) {
            item(key = "setup") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Get started", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(12.dp))
                        SetupStep(
                            done = state.profiles.isNotEmpty(),
                            label = "Add a WebDAV account",
                            actionLabel = if (state.profiles.isEmpty()) "Add server" else null,
                            onAction = { onOpenTab(Screen.SERVERS) },
                        )
                        Spacer(Modifier.height(8.dp))
                        SetupStep(
                            done = state.rules.isNotEmpty(),
                            label = "Pick a folder to sync",
                            actionLabel = if (state.profiles.isNotEmpty() && state.rules.isEmpty()) "Add folder" else null,
                            onAction = { onOpenTab(Screen.FOLDERS) },
                        )
                    }
                }
            }
        }

        // Info card
        item(key = "info") {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "Sync now runs immediately, bypassing schedule, network and battery settings. " +
                            "Scheduled runs are best-effort — exempt this app from battery optimisation " +
                            "(Settings → Battery → open battery optimisation settings) for reliable background runs. " +
                            "On Servers, Test connection checks WebDAV capabilities and ETag support so you can " +
                            "enable weak-ETag compatibility only when your server needs it.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }

        // Corrupt persisted data notice
        if (state.corruptKeys.isNotEmpty()) {
            item(key = "corrupt-keys") {
                WarningCard(
                    "Some saved data could not be read: ${state.corruptKeys.joinToString(", ")}. " +
                        "Original data was kept as a backup; re-check your servers and folder rules.",
                )
            }
        }
        if (state.storeReset) {
            item(key = "corrupt-reset") {
                Column {
                    WarningCard(
                        "Local app data was reset after a storage error. Re-add servers and folder rules if they are missing.",
                    )
                    TextButton(onClick = onAcknowledgeReset) { Text("Dismiss warning") }
                }
            }
        }

        // Folders preview
        item(key = "folders-header") {
            SectionHeader(
                title = "Folders",
                actionLabel = if (state.rules.isNotEmpty()) "View all" else null,
                onAction = { onOpenTab(Screen.FOLDERS) },
            )
        }
        if (state.rules.isEmpty()) {
            item(key = "folders-empty") {
                EmptyState(
                    icon = FolderIcon,
                    title = "No folder rules yet",
                    message = "Pick a local folder and choose where it syncs on your server.",
                    ctaLabel = "Add folder",
                    onCta = { onOpenTab(Screen.FOLDERS) },
                    inline = true,
                )
            }
        } else {
            items(state.rules.take(3), key = { "home-rule-${it.id}" }) { rule ->
                val profileName = state.profiles.firstOrNull { it.id == rule.profileId }?.name ?: "?"
                val lastRun = SyncPresentation.latestLogForRule(state.logs, rule.id)
                val displayLastRun = lastRun?.let { redactedLogsById[it.id] }
                val healthSummary = SyncPresentation.ruleHealthSummary(
                    rule = rule,
                    logs = state.logs,
                    syncedFiles = state.syncedFiles,
                    busy = busy,
                    nowMs = nowMs,
                    settings = state.settings,
                    workerTickMinutes = workerTickMinutes,
                )
                FolderCard(
                    rule = rule,
                    profileName = profileName,
                    settings = state.settings,
                    health = healthSummary.health,
                    lastRun = displayLastRun,
                    healthSummary = healthSummary,
                    nowMs = nowMs,
                    onClick = { onOpenTab(Screen.FOLDERS) },
                    onClickLabel = "Open folders",
                    modifier = Modifier.animateItem(),
                )
            }
        }

        // Latest activity
        item(key = "activity-header") {
            SectionHeader(
                title = "Latest activity",
                actionLabel = if (state.logs.isNotEmpty()) "View all" else null,
                onAction = { onOpenTab(Screen.LOGS) },
            )
        }
        if (state.logs.isEmpty()) {
            item(key = "activity-empty") {
                Text(
                    "No sync runs yet. Tap Sync now to run your first sync.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (redactedNeededLogs == null) {
            item(key = "activity-loading") {
                Text(
                    "Preparing activity…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(displayActivityLogs, key = { "home-log-${it.id}" }) { log ->
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = outcomeLabel(log.outcome),
                        tint = if (log.success) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            "${formatTime(log.timestampEpochMs)} · ${log.title}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            SyncPresentation.firstNonBlankLine(log.message).orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveTransferCard(
    model: TransferUi.TransferCardModel,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    if (!model.visible) return
    var detailsExpanded by remember(model.title, model.errorDetails) { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        model.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        "${model.phaseLabel} · ${model.sourceLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                model.errorsLabel?.let { errors ->
                    Text(
                        errors,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(
                model.hashingLabel ?: model.statusText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (model.currentPath != null && model.currentPath != model.statusText) {
                Text(
                    model.currentPath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val queueAndFiles = listOfNotNull(model.queueLabel, model.filesLabel)
            if (queueAndFiles.isNotEmpty()) {
                Text(
                    queueAndFiles.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (model.progressBar.determinate && model.progressBar.max > 0L) {
                LinearProgressIndicator(
                    progress = {
                        (model.progressBar.current.toFloat() / model.progressBar.max.toFloat())
                            .coerceIn(0f, 1f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            stateDescription = model.percentLabel?.let { "$it complete" } ?: "In progress"
                        },
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val metrics = listOfNotNull(model.percentLabel, model.bytesLabel)
            if (metrics.isNotEmpty()) {
                Text(
                    metrics.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            val speedAndEta = listOfNotNull(model.speedLabel, model.etaLabel)
            if (speedAndEta.isNotEmpty()) {
                Text(
                    speedAndEta.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (model.errorDetails.isNotEmpty()) {
                TextButton(
                    onClick = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (detailsExpanded) "Hide details" else "Show details")
                }
                if (detailsExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        model.errorDetails.forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
            if (model.paused && model.resumeStartsNewRun) {
                Text(
                    "The paused run stopped at a safe file boundary. Resume starts a new sync run.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (model.canPause) {
                    Button(
                        onClick = onPause,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Pause") }
                }
                if (model.canResume) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Resume") }
                }
                if (model.canCancel) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun OverviewRow(
    icon: ImageVector,
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = "Open $label", onClick = onClick)
            .padding(vertical = 12.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun SetupStep(
    done: Boolean,
    label: String,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = CircleShape,
            color = if (done) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier.size(28.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (done) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = "Done",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (done) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null) {
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
private fun SyncBadge(health: SyncHealth, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when (health) {
        SyncHealth.NEEDS_REVIEW -> c.errorContainer to c.onErrorContainer
        SyncHealth.SYNCING -> c.primaryContainer to c.onPrimaryContainer
        else -> c.surfaceContainerHighest to c.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(8.dp), color = bg, modifier = modifier) {
        Text(
            health.label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
        )
    }
}

private fun outcomeLabel(outcome: String): String = when (outcome) {
    LogOutcome.SUCCESS -> "Success"
    LogOutcome.CONFLICTS -> "Needs attention"
    LogOutcome.DEFERRED -> "Deferred"
    else -> "Failed"
}

private fun typesSummary(include: List<String>, exclude: List<String>): String {
    val parts = mutableListOf<String>()
    if (include.isNotEmpty()) {
        parts += include.take(4).joinToString(", ") { ".$it" } + if (include.size > 4) " +${include.size - 4}" else ""
    } else {
        parts += "all types"
    }
    if (exclude.isNotEmpty()) parts += "except " + exclude.take(3).joinToString(", ") { ".$it" }
    return parts.joinToString(" · ")
}

@Composable
private fun CardFieldLabel(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderCard(
    rule: FolderRule,
    profileName: String,
    modifier: Modifier = Modifier,
    settings: AppSettings? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    health: SyncHealth = SyncHealth.NO_RUN,
    lastRun: com.webdavsync.data.SyncLogEntry? = null,
    healthSummary: SyncPresentation.RuleHealthSummary? = null,
    nowMs: Long = System.currentTimeMillis(),
    onClickLabel: String = "Open folder details",
) {
    val colors = MaterialTheme.colorScheme
    val combined = if (onLongClick != null) {
        Modifier.combinedClickable(
            role = Role.Button,
            onClickLabel = onClickLabel,
            onLongClickLabel = "Show folder actions",
            onClick = { onClick?.invoke() },
            onLongClick = onLongClick,
        )
    } else if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
    } else {
        Modifier
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .then(combined),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = colors.surfaceContainer,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            FolderIcon,
                            contentDescription = null,
                            tint = if (rule.enabled) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        rule.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (rule.enabled) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val runLine = when {
                        health == SyncHealth.SYNCING -> "Syncing…"
                        lastRun == null -> if (rule.enabled) "Not synced yet" else "Disabled — not synced"
                        else -> "Last sync ${SyncPresentation.relativeTime(nowMs, lastRun.timestampEpochMs)} · ${outcomeLabel(lastRun.outcome)}"
                    }
                    Text(
                        runLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (health == SyncHealth.NEEDS_REVIEW) colors.error else colors.onSurfaceVariant,
                    )
                    if (healthSummary != null) {
                        Text(
                            "Tracked ${healthSummary.trackedFiles} file${if (healthSummary.trackedFiles == 1) "" else "s"} · " +
                                "${SyncPresentation.formatBytes(healthSummary.trackedBytes)} · " +
                                "Next run: ${healthSummary.nextRunLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                SyncBadge(health)
                if (trailing != null) {
                    Spacer(Modifier.width(4.dp))
                    trailing()
                }
            }
            Spacer(Modifier.height(12.dp))
            CardFieldLabel("Local Folder")
            Text(
                localSourceLabel(rule).ifBlank { "(folder name unavailable)" },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            CardFieldLabel("Remote Folder")
            Text(
                "$profileName:${if (rule.remotePath.isBlank()) "/" else "/${WebDavPaths.normalizeRemotePath(rule.remotePath)}"}",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            CardFieldLabel("Sync Conditions")
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusChip(
                    text = modeLabel(rule.mode),
                    containerColor = when (rule.mode) {
                        SyncMode.TWO_WAY -> colors.primaryContainer
                        SyncMode.UPLOAD_ONLY -> colors.secondaryContainer
                        SyncMode.DOWNLOAD_ONLY -> colors.tertiaryContainer
                    },
                    contentColor = when (rule.mode) {
                        SyncMode.TWO_WAY -> colors.onPrimaryContainer
                        SyncMode.UPLOAD_ONLY -> colors.onSecondaryContainer
                        SyncMode.DOWNLOAD_ONLY -> colors.onTertiaryContainer
                    },
                )
                if (healthSummary != null && healthSummary.scheduleSummary.isNotBlank()) {
                    StatusChip(
                        text = healthSummary.scheduleSummary,
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    )
                }
                StatusChip(
                    text = if (rule.recursive) "Subfolders" else "Top-level only",
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                StatusChip(
                    text = typesSummary(rule.includeExtensions, rule.excludeExtensions),
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                FilterFormUi.chipSummary(FileFilter.fromRule(rule))?.let { filterChip ->
                    StatusChip(
                        text = filterChip,
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                StatusChip(
                    text = if (rule.includeHidden) "Hidden included" else "Hidden skipped",
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                StatusChip(
                    text = if (rule.deleteAfterDays > 0) "Delete local after ${rule.deleteAfterDays}d" else "Never delete local",
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                StatusChip(
                    text = if (rule.trashRetentionDays > 0) "Trash kept ${rule.trashRetentionDays}d" else "Trash kept forever",
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                if (rule.encryptionEnabled) {
                    StatusChip(
                        text = "Encrypted",
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                        icon = Icons.Filled.Lock,
                    )
                    if (rule.encryptFilenames) {
                        StatusChip(
                            text = "Hidden file names",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.encryptFolderNames) {
                        StatusChip(
                            text = "Hidden folder names",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.padEncryptedSizes) {
                        StatusChip(
                            text = "Padded sizes",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                }
                if (rule.perFolderConditions) {
                    StatusChip(
                        text = if (rule.networkMode == NetworkMode.WIFI_ONLY) "Wi-Fi only" else "Any network",
                        containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                    )
                    if (rule.allowedWifiNames.isNotEmpty()) {
                        StatusChip(
                            text = "Wi-Fi: ${rule.allowedWifiNames.take(2).joinToString(", ")}" +
                                if (rule.allowedWifiNames.size > 2) " +${rule.allowedWifiNames.size - 2}" else "",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.syncOnRoaming) {
                        StatusChip(
                            text = "Roaming allowed",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.chargingOnly) {
                        StatusChip(
                            text = "Charging only",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.minBatteryPercent > 0) {
                        StatusChip(
                            text = "Min battery ${rule.minBatteryPercent}%",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    ConditionFormUi.activeChips(rule).forEach { chip ->
                        StatusChip(
                            text = chip,
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                }
                settings?.let { BandwidthUi.chipSummary(rule, it) }?.let { chip ->
                    StatusChip(
                        text = chip,
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (rule.propagateEdits) {
                    StatusChip(
                        text = "Edit propagation",
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (rule.propagateEdits && rule.verifyContents) {
                    StatusChip(
                        text = "Content verification",
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (rule.propagateDeletions) {
                    StatusChip(
                        text = "Deletion propagation",
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (SafetyUi.isSafetyBlockedLog(lastRun)) {
                    StatusChip(
                        text = "Safety blocked",
                        containerColor = colors.errorContainer,
                        contentColor = colors.onErrorContainer,
                    )
                }
                if (rule.allowMassDeletes) {
                    StatusChip(
                        text = "Mass deletes allowed",
                        containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                    )
                }
                if (rule.allowWeakServerEtags) {
                    StatusChip(
                        text = "Weak ETag compatibility",
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                SyncCollectionUi.chipLabel(rule.useSyncCollection)?.let { chip ->
                    StatusChip(
                        text = chip,
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (rule.keepBothConflictCopies && rule.mode == SyncMode.TWO_WAY) {
                    StatusChip(
                        text = "Conflict copies",
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                if (!rule.enabled) {
                    StatusChip(
                        text = "Disabled",
                        containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                    )
                }
            }
            val whyNotRun = SyncPresentation.whyDidntRun(rule, healthSummary, lastRun)
            if (whyNotRun != null) {
                TextButton(
                    onClick = { onClick?.invoke() },
                    enabled = onClick != null,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Why didn't it run? ${whyNotRun.message}")
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Servers

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerCard(
    profile: ServerProfile,
    ruleCount: Int,
    onEdit: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuExpanded by remember(profile.id) { mutableStateOf(false) }
    val isHttps = profile.baseUrl.startsWith("https://", ignoreCase = true)
    val quota = remember(
        profile.lastCapabilities?.quotaSupported,
        profile.lastCapabilities?.quotaAvailableBytes,
        profile.lastCapabilities?.quotaUsedBytes,
    ) { ServerSettingsUi.quotaPresentation(profile.lastCapabilities) }
    val presetState = remember(
        profile.allowWeakServerEtags,
        profile.http2Enabled,
        profile.disableDepth0Stat,
    ) { ServerSettingsUi.presetState(profile) }
    var customCaExpiryWarning by remember(profile.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(profile.id, profile.customCaPem) {
        val pem = profile.customCaPem
        customCaExpiryWarning = if (pem.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val result = CertExpiryUi.evaluateCustomCaPem(pem)
                CertExpiryUi.warningMessage(result, CertExpiryUi.LABEL_CUSTOM_CA)
            }
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "Edit server", onClick = onEdit),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                shape = CircleShape,
                color = colors.primaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        profile.name.trim().firstOrNull()?.uppercase() ?: "?",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onPrimaryContainer,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${profile.baseUrl} · ${profile.username}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isHttps) {
                        StatusChip(
                            "HTTPS",
                            colors.secondaryContainer,
                            colors.onSecondaryContainer,
                            Icons.Filled.Lock,
                        )
                    } else {
                        StatusChip(
                            "HTTP · unencrypted",
                            colors.errorContainer,
                            colors.onErrorContainer,
                            Icons.Filled.Warning,
                        )
                    }
                    if (!profile.customCaPem.isNullOrBlank()) {
                        StatusChip(
                            "Custom CA",
                            colors.secondaryContainer,
                            colors.onSecondaryContainer,
                        )
                    }
                    if (!profile.encryptedClientP12.isNullOrBlank()) {
                        StatusChip(
                            "Client cert",
                            colors.secondaryContainer,
                            colors.onSecondaryContainer,
                        )
                    }
                    if (!profile.proxyType.isNullOrBlank()) {
                        StatusChip(
                            "${profile.proxyType} proxy",
                            colors.secondaryContainer,
                            colors.onSecondaryContainer,
                        )
                    }
                    profile.lastCapabilitiesAtEpochMs?.let { checkedAt ->
                        StatusChip(
                            "Checked ${formatTime(checkedAt)}",
                            colors.surfaceContainerHighest,
                            colors.onSurfaceVariant,
                        )
                    }
                    StatusChip(
                        "Used by $ruleCount folder${if (ruleCount == 1) "" else "s"}",
                        colors.surfaceContainerHighest,
                        colors.onSurfaceVariant,
                    )
                }
                quota?.let { q ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Storage · ${q.labeledSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (!presetState.isExactMatch || presetState.presetId != ServerPresets.STANDARD_ID) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Compatibility · ${ServerPresets.activeSummary(profile)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                customCaExpiryWarning?.let { warning ->
                    Spacer(Modifier.height(8.dp))
                    WarningCard(warning)
                }
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "Actions for server ${profile.name}")
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                        onClick = { menuExpanded = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                "Delete",
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = { menuExpanded = false; onDeleteRequest() },
                    )
                }
            }
        }
    }
}

@Composable
private fun ServersScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    busy: Boolean,
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
    onFormOpenChange: (Boolean) -> Unit,
) {
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ServerProfile?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val editing = state.profiles.firstOrNull { it.id == editingId }
    val formOpen = adding || editing != null
    LaunchedEffect(formOpen) { onFormOpenChange(formOpen) }
    BackHandler(enabled = formOpen) { confirmDiscard = true }

    if (adding) {
        key("new-server") {
            ServerForm(
                store = store, existing = null, profiles = state.profiles, scope = scope,
                onDone = { adding = false; onChanged() }, setStatus = setStatus,
            )
        }
    } else if (editing != null) {
        key(editing.id) {
            ServerForm(
                store = store, existing = editing, profiles = state.profiles, scope = scope,
                onDone = { editingId = null; onChanged() }, setStatus = setStatus,
            )
        }
    } else {
        Box(modifier = Modifier.fillMaxSize()) {
            if (state.profiles.isEmpty()) {
                EmptyState(
                    icon = Icons.Filled.AccountCircle,
                    title = "No WebDAV accounts yet",
                    message = "Add your private or self-hosted WebDAV server. You can add several accounts and choose one per folder rule.",
                    ctaLabel = "Add server",
                    onCta = { adding = true },
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 88.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(state.profiles, key = { it.id }) { profile ->
                        ServerCard(
                            profile = profile,
                            ruleCount = state.rules.count { it.profileId == profile.id },
                            onEdit = { editingId = profile.id },
                            onDeleteRequest = { pendingDelete = profile },
                        )
                    }
                }
            }
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Add server")
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Discard unsaved changes?") },
            text = { Text("The server form has not been saved. Discard it?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        adding = false
                        editingId = null
                        onFormOpenChange(false)
                    },
                ) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
            onDismissRequest = { confirmDiscard = false },
        )
    }

    pendingDelete?.let { profile ->
        val referencing = state.rules.filter { it.profileId == profile.id }
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Delete server?") },
            text = {
                Text(
                    if (referencing.isEmpty()) {
                        "Delete \"${profile.name}\"? Files already on this server and on this phone are not deleted."
                    } else {
                        "\"${profile.name}\" is used by ${referencing.size} folder rule(s): " +
                            referencing.joinToString(", ") { it.name } +
                            ". Delete or move those rules first."
                    },
                )
            },
            confirmButton = {
                if (referencing.isEmpty()) {
                    TextButton(onClick = {
                        pendingDelete = null
                        scope.launch {
                            try {
                                store.updateProfiles { list -> list.filter { it.id != profile.id } }
                                setStatus("Server deleted.")
                                onChanged()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                setStatus("Could not delete the server: ${e.message}")
                            }
                        }
                    }) {
                        Text("Delete server", color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    TextButton(onClick = { pendingDelete = null }) { Text("OK") }
                }
            },
            dismissButton = {
                if (referencing.isEmpty()) {
                    TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
                }
            },
            onDismissRequest = { pendingDelete = null },
        )
    }
}

private fun normalizedBaseForCompare(raw: String): String {
    val parsed = WebDavUrl.validateAndNormalize(raw)
    return parsed.normalized ?: raw.trim().trimEnd('/')
}

private enum class ServerRemoveTarget { PIN, CA, CLIENT_CERT }

private data class CapabilityReportUi(
    val caps: ServerCapabilities,
    val probedAt: Long,
    val serverName: String,
)

private data class CertificateParseState(
    val infos: List<CertificateInfo>?,
    val error: String?,
)

private data class StoredServerSecretsState(
    val serverPassword: String?,
    val serverUnreadable: Boolean,
    val clientP12: String?,
    val clientCertPassword: String,
    val clientCertUnreadable: Boolean,
    val proxyPassword: String?,
    val proxyUnreadable: Boolean,
)

/** Decrypts stored profile secrets off the main thread; never logs values. */
private fun loadStoredServerSecrets(existing: ServerProfile?): StoredServerSecretsState {
    if (existing == null) {
        return StoredServerSecretsState(
            serverPassword = null,
            serverUnreadable = false,
            clientP12 = null,
            clientCertPassword = "",
            clientCertUnreadable = false,
            proxyPassword = null,
            proxyUnreadable = false,
        )
    }
    val passwordResult = if (existing.encryptedPassword.isEmpty()) {
        null
    } else {
        KeystoreCrypto.tryDecrypt(existing.encryptedPassword, ServerSecretContexts.password(existing.id))
    }
    val p12Cipher = existing.encryptedClientP12?.takeIf { it.isNotEmpty() }
    val p12Result = p12Cipher?.let {
        KeystoreCrypto.tryDecrypt(it, ServerSecretContexts.clientP12(existing.id))
    }
    val certPwCipher = existing.encryptedClientCertPassword?.takeIf { it.isNotEmpty() }
    val certPwResult = certPwCipher?.let {
        KeystoreCrypto.tryDecrypt(it, ServerSecretContexts.clientCertPassword(existing.id))
    }
    val p12 = p12Result?.getOrNull()
    val certPassword = when {
        p12Cipher == null -> ""
        certPwCipher == null -> ""
        certPwResult?.isSuccess == true -> certPwResult.getOrNull() ?: ""
        else -> null
    }
    val clientCertUnreadable = p12Cipher != null && (p12Result?.isFailure == true || certPassword == null)
    val proxyCipher = existing.encryptedProxyPassword?.takeIf { it.isNotEmpty() }
    val proxyActive = !existing.proxyType.isNullOrBlank()
    val proxyResult = proxyCipher?.let {
        KeystoreCrypto.tryDecrypt(it, ServerSecretContexts.proxyPassword(existing.id))
    }
    return StoredServerSecretsState(
        serverPassword = passwordResult?.getOrNull(),
        serverUnreadable = existing.encryptedPassword.isNotEmpty() && passwordResult?.isFailure == true,
        clientP12 = if (clientCertUnreadable) null else p12,
        clientCertPassword = if (clientCertUnreadable) "" else certPassword.orEmpty(),
        clientCertUnreadable = clientCertUnreadable,
        proxyPassword = proxyResult?.getOrNull(),
        proxyUnreadable = proxyActive && proxyCipher != null && proxyResult?.isFailure == true,
    )
}

private fun normalizedProxyType(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
    "HTTP" -> "HTTP"
    "SOCKS" -> "SOCKS"
    else -> ""
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerForm(
    store: Store,
    existing: ServerProfile?,
    profiles: List<ServerProfile>,
    scope: CoroutineScope,
    onDone: () -> Unit,
    setStatus: (String) -> Unit,
) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var url by rememberSaveable { mutableStateOf(existing?.baseUrl ?: "") }
    var username by rememberSaveable { mutableStateOf(existing?.username ?: "") }
    // Secrets are deliberately NOT saveable (never put secrets in the saved-state Bundle).
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var busyLabel by remember { mutableStateOf("Testing connection…") }
    var urlError by remember { mutableStateOf<String?>(null) }
    var auth by rememberSaveable { mutableStateOf(existing?.auth ?: WebDavAuth.BASIC) }
    var pinnedSha256 by rememberSaveable { mutableStateOf(existing?.pinnedCertSha256 ?: "") }
    var pendingPin by remember { mutableStateOf<String?>(null) }
    var pendingRemove by remember { mutableStateOf<ServerRemoveTarget?>(null) }
    // Failure text is persisted across rotation; testedKey is NOT saveable
    // because it fingerprints the typed password.
    var testFailure by rememberSaveable { mutableStateOf<String?>(null) }

    // Transport settings (DAV-06).
    var connectTimeoutText by rememberSaveable {
        mutableStateOf((existing?.connectTimeoutSeconds ?: WebDavClient.DEFAULT_CONNECT_TIMEOUT_SECONDS).toString())
    }
    var readTimeoutText by rememberSaveable {
        mutableStateOf((existing?.readTimeoutSeconds ?: WebDavClient.DEFAULT_READ_TIMEOUT_SECONDS).toString())
    }
    var writeTimeoutText by rememberSaveable {
        mutableStateOf((existing?.writeTimeoutSeconds ?: WebDavClient.DEFAULT_WRITE_TIMEOUT_SECONDS).toString())
    }
    var attemptsText by rememberSaveable {
        mutableStateOf((existing?.maxRequestAttempts ?: WebDavClientConfig.DEFAULT_MAX_REQUEST_ATTEMPTS).toString())
    }
    var expectContinue by rememberSaveable { mutableStateOf(existing?.expectContinue ?: false) }
    var http2Enabled by rememberSaveable { mutableStateOf(existing?.http2Enabled ?: true) }
    var requireHttps by rememberSaveable { mutableStateOf(existing?.requireHttps ?: false) }
    var allowWeakServerEtags by rememberSaveable { mutableStateOf(existing?.allowWeakServerEtags ?: false) }
    var disableDepth0Stat by rememberSaveable { mutableStateOf(existing?.disableDepth0Stat ?: false) }
    var pendingPreset by remember { mutableStateOf<ServerPreset?>(null) }
    var transportError by remember { mutableStateOf<String?>(null) }

    // Custom CA (public certificate material, canonical PEM).
    var customCaPem by remember(existing?.id) { mutableStateOf(existing?.customCaPem.orEmpty()) }
    var caImportError by remember { mutableStateOf<String?>(null) }
    var caParseState by remember(customCaPem) { mutableStateOf<CertificateParseState?>(null) }
    LaunchedEffect(customCaPem) {
        val pem = customCaPem.trim()
        caParseState = if (pem.isEmpty()) {
            CertificateParseState(emptyList(), null)
        } else {
            withContext(Dispatchers.IO) {
                runCatching { TlsCertificates.customCaInfo(pem) }.fold(
                    onSuccess = { CertificateParseState(it, null) },
                    onFailure = { CertificateParseState(null, it.message ?: "Invalid custom CA certificate.") },
                )
            }
        }
    }
    val caError = caImportError ?: caParseState?.error
    val caInfos = caParseState?.infos?.takeIf { it.isNotEmpty() }
    val caExpiryWarning = CertExpiryUi.warningMessage(
        CertExpiryUi.evaluateCustomCaInfo(caInfos),
        CertExpiryUi.LABEL_CUSTOM_CA,
    )

    // Stored secrets are decrypted off the main thread; UI actions that need
    // them stay disabled until loading completes.
    var storedSecrets by remember(existing?.id) {
        mutableStateOf(if (existing == null) loadStoredServerSecrets(null) else null)
    }
    LaunchedEffect(
        existing?.id,
        existing?.encryptedPassword,
        existing?.encryptedClientP12,
        existing?.encryptedClientCertPassword,
        existing?.encryptedProxyPassword,
    ) {
        if (existing != null) {
            storedSecrets = withContext(Dispatchers.IO) { loadStoredServerSecrets(existing) }
        }
    }
    val secretsReady = storedSecrets != null
    var storedPassword by remember(existing?.id) { mutableStateOf<String?>(null) }
    var storedUnreadable by remember(existing?.id) { mutableStateOf(false) }
    var storedClientP12 by remember(existing?.id) { mutableStateOf<String?>(null) }
    var storedClientCertPassword by remember(existing?.id) { mutableStateOf("") }
    var certStoredUnreadable by remember(existing?.id) { mutableStateOf(false) }
    var storedProxyPassword by remember(existing?.id) { mutableStateOf<String?>(null) }
    var proxyStoredUnreadable by remember(existing?.id) { mutableStateOf(false) }
    var clientP12Base64 by remember(existing?.id) { mutableStateOf<String?>(null) }
    var clientCertPassword by remember(existing?.id) { mutableStateOf("") }
    var clientP12Name by remember { mutableStateOf<String?>(null) }
    var clientCertRemoved by remember(existing?.id) { mutableStateOf(false) }
    var clientCertImportError by remember { mutableStateOf<String?>(null) }
    var tlsValidationError by remember { mutableStateOf<String?>(null) }
    var existingBaselineFingerprint by remember(existing?.id) { mutableStateOf<String?>(null) }
    var secretsApplied by remember(existing?.id) { mutableStateOf(existing == null) }
    var testedKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(storedSecrets, existing?.id) {
        val secrets = storedSecrets ?: return@LaunchedEffect
        if (secretsApplied) return@LaunchedEffect
        secretsApplied = true
        storedPassword = secrets.serverPassword
        storedUnreadable = secrets.serverUnreadable
        storedClientP12 = secrets.clientP12
        storedClientCertPassword = secrets.clientCertPassword
        certStoredUnreadable = secrets.clientCertUnreadable
        storedProxyPassword = secrets.proxyPassword
        proxyStoredUnreadable = secrets.proxyUnreadable
        if (existing != null) {
            if (!secrets.clientCertUnreadable) {
                clientP12Base64 = secrets.clientP12
                clientCertPassword = secrets.clientCertPassword
            }
            val baseline = ServerSettingsUi.existingConfigFingerprint(
                profile = existing,
                storedPassword = secrets.serverPassword,
                storedClientP12 = if (secrets.clientCertUnreadable) null else secrets.clientP12,
                storedClientCertPassword = if (secrets.clientCertUnreadable) "" else secrets.clientCertPassword,
                storedProxyPassword = secrets.proxyPassword,
            )
            existingBaselineFingerprint = baseline
            if (secrets.serverPassword != null && !secrets.serverUnreadable &&
                !secrets.clientCertUnreadable && !secrets.proxyUnreadable
            ) {
                // Existing unchanged profile stays saveable without re-testing,
                // preserving the previous "blank password keeps current" flow.
                testedKey = baseline
            }
        }
    }

    // Client certificate metadata/validation: debounced and off the main thread
    // (never parse PKCS#12 on every password keystroke).
    var clientCertValidation by remember { mutableStateOf<Result<List<CertificateInfo>>?>(null) }
    var clientCertValidating by remember { mutableStateOf(false) }
    LaunchedEffect(clientP12Base64, clientCertPassword) {
        val p12 = clientP12Base64
        val passwordAtStart = clientCertPassword
        if (p12.isNullOrEmpty()) {
            clientCertValidation = null
            clientCertValidating = false
            return@LaunchedEffect
        }
        clientCertValidating = true
        clientCertValidation = null
        try {
            delay(350)
            clientCertValidation = withContext(Dispatchers.IO) {
                runCatching { TlsCertificates.validateClientCertificate(p12, passwordAtStart) }
            }
        } finally {
            clientCertValidating = false
        }
    }
    val clientCertError = when {
        clientCertImportError != null -> clientCertImportError
        certStoredUnreadable && clientP12Base64 == null && !clientCertRemoved ->
            "Saved client certificate cannot be read on this device (Android Keystore keys are " +
                "device-bound). Import the .p12/.pfx file again or remove the client certificate."
        clientCertValidation?.isFailure == true ->
            clientCertValidation?.exceptionOrNull()?.message ?: "Invalid client certificate."
        else -> null
    }
    val clientCertInfos = clientCertValidation?.getOrNull()
    val clientCertExpiryWarning = CertExpiryUi.warningMessage(
        CertExpiryUi.evaluateLeafInfo(clientCertInfos),
        CertExpiryUi.LABEL_CLIENT_CERTIFICATE,
    )

    // Proxy (DAV-05).
    var proxyType by rememberSaveable { mutableStateOf(normalizedProxyType(existing?.proxyType)) }
    var proxyHost by rememberSaveable { mutableStateOf(existing?.proxyHost ?: "") }
    var proxyPort by rememberSaveable { mutableStateOf(existing?.proxyPort?.toString() ?: "") }
    var proxyUsername by rememberSaveable { mutableStateOf(existing?.proxyUsername ?: "") }
    var proxyPassword by remember { mutableStateOf("") }
    var proxyError by remember { mutableStateOf<String?>(null) }
    val existingProxyActive = !existing?.proxyType.isNullOrBlank()
    val existingProxyPasswordCipher = existing?.encryptedProxyPassword?.takeIf { it.isNotEmpty() }
    val proxyHasStoredPassword = existingProxyActive && existingProxyPasswordCipher != null &&
        !proxyStoredUnreadable && proxyUsername.isNotBlank() && proxyType.isNotEmpty()

    // Capability report (DAV-01/UX-06): held only in form state until Save.
    var pendingCapability by remember { mutableStateOf<PendingCapability?>(null) }
    var reportDialog by remember { mutableStateOf<CapabilityReportUi?>(null) }

    fun captureDraft(): ServerFormDraft = ServerFormDraft(
        existing = existing,
        url = url,
        username = username,
        typedPassword = password,
        storedPassword = storedPassword,
        storedPasswordUnreadable = storedUnreadable,
        auth = auth,
        pinnedCertSha256 = pinnedSha256,
        connectTimeoutText = connectTimeoutText,
        readTimeoutText = readTimeoutText,
        writeTimeoutText = writeTimeoutText,
        attemptsText = attemptsText,
        expectContinue = expectContinue,
        http2Enabled = http2Enabled,
        requireHttps = requireHttps,
        customCaPem = customCaPem,
        clientP12Base64 = clientP12Base64,
        clientCertPassword = clientCertPassword,
        storedClientP12 = storedClientP12,
        storedClientCertPassword = storedClientCertPassword,
        certStoredUnreadable = certStoredUnreadable,
        clientCertRemoved = clientCertRemoved,
        proxyType = proxyType,
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUsername = proxyUsername,
        proxyPassword = proxyPassword,
        storedProxyPassword = storedProxyPassword,
        proxyStoredUnreadable = proxyStoredUnreadable,
    )

    fun applyValidation(validation: ServerFormValidation) {
        urlError = validation.urlError
        transportError = validation.transportError
        proxyError = validation.proxyError
        tlsValidationError = validation.tlsError
        validation.statusMessage?.let { setStatus(it) }
    }

    val currentDraftFingerprint = if (secretsReady) {
        ServerSettingsUi.draftConfigFingerprint(captureDraft())
    } else {
        existingBaselineFingerprint ?: ""
    }
    LaunchedEffect(currentDraftFingerprint, secretsReady) {
        // A pending report is tied to the exact config that produced it; any
        // config edit clears/ignores it immediately.
        if (secretsReady && pendingCapability != null && pendingCapability?.fingerprint != currentDraftFingerprint) {
            pendingCapability = null
        }
    }

    val caPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            busyLabel = "Reading CA certificate…"
            scope.launch {
                try {
                    val bytes = readUriCapped(context, uri, ServerSettingsUi.MAX_CA_CERT_FILE_BYTES)
                    val normalized = withContext(Dispatchers.IO) { TlsCertificates.normalizePem(bytes) }
                    customCaPem = normalized
                    caImportError = null
                    tlsValidationError = null
                    testFailure = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    caImportError = e.message ?: "Could not read the CA certificate."
                } finally {
                    busy = false
                    busyLabel = "Testing connection…"
                }
            }
        }
    }
    val p12Picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            busyLabel = "Reading client certificate…"
            scope.launch {
                try {
                    val bytes = readUriCapped(context, uri, ServerSettingsUi.MAX_CLIENT_P12_FILE_BYTES)
                    val label = withContext(Dispatchers.IO) {
                        runCatching { DocumentFile.fromSingleUri(context, uri)?.name }.getOrNull()
                    }
                    clientP12Base64 = Base64.getEncoder().encodeToString(bytes)
                    clientP12Name = label
                    clientCertRemoved = false
                    clientCertImportError = null
                    tlsValidationError = null
                    testFailure = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    clientCertImportError = e.message ?: "Could not read the client certificate."
                } finally {
                    busy = false
                    busyLabel = "Testing connection…"
                }
            }
        }
    }

    fun save() {
        // Capture every mutable Compose value on the main thread; all
        // validation/encryption/IO below uses only immutable snapshots.
        if (busy || !secretsReady) return
        val nameV = name.trim()
        if (nameV.isBlank()) {
            setStatus("Enter a server name.")
            return
        }
        val draft = captureDraft()
        val fingerprintAtStart = ServerSettingsUi.draftConfigFingerprint(draft)
        if (testedKey == null || testedKey != fingerprintAtStart) {
            setStatus("Test the connection with the current values before saving.")
            return
        }
        val existingAtStart = existing
        val baselineAtStart = existingBaselineFingerprint
        val pendingAtStart = pendingCapability
        busy = true
        scope.launch {
            val validation = withContext(Dispatchers.IO) {
                ServerSettingsUi.validateFormDraft(draft)
            }
            applyValidation(validation)
            val snapshot = validation.snapshot
            if (snapshot == null) {
                busy = false
                return@launch
            }
            val resolvedCaps = ServerSettingsUi.resolveCapabilitiesForSave(
                pending = pendingAtStart,
                finalFingerprint = fingerprintAtStart,
                existingFingerprint = baselineAtStart,
                existingCaps = existingAtStart?.lastCapabilities,
                existingAtEpochMs = existingAtStart?.lastCapabilitiesAtEpochMs,
            )
            try {
                withContext(Dispatchers.IO) {
                    val id = existingAtStart?.id ?: UUID.randomUUID().toString()
                    val hasClientCert = snapshot.clientP12Base64 != null
                    val encryptedClientP12 = if (hasClientCert) {
                        KeystoreCrypto.encrypt(
                            snapshot.clientP12Base64!!,
                            ServerSecretContexts.clientP12(id),
                        )
                    } else {
                        null
                    }
                    val encryptedClientCertPassword = if (hasClientCert) {
                        KeystoreCrypto.encrypt(
                            snapshot.clientCertPassword.orEmpty(),
                            ServerSecretContexts.clientCertPassword(id),
                        ).takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                    val encryptedProxyPassword = snapshot.proxyPassword?.let { pw ->
                        KeystoreCrypto.encrypt(pw, ServerSecretContexts.proxyPassword(id))
                            .takeIf { it.isNotEmpty() }
                    }
                    val profile = ServerProfile(
                        id = id,
                        name = nameV,
                        baseUrl = snapshot.url,
                        username = snapshot.username,
                        encryptedPassword = if (snapshot.passwordChanged) {
                            KeystoreCrypto.encrypt(snapshot.password, ServerSecretContexts.password(id))
                        } else {
                            existingAtStart?.encryptedPassword ?: ""
                        },
                        auth = snapshot.auth,
                        pinnedCertSha256 = snapshot.pinnedCertSha256,
                        connectTimeoutSeconds = snapshot.transport.connectTimeoutSeconds,
                        readTimeoutSeconds = snapshot.transport.readTimeoutSeconds,
                        writeTimeoutSeconds = snapshot.transport.writeTimeoutSeconds,
                        maxRequestAttempts = snapshot.transport.maxRequestAttempts,
                        expectContinue = snapshot.transport.expectContinue,
                        http2Enabled = snapshot.transport.http2Enabled,
                        requireHttps = snapshot.transport.requireHttps,
                        customCaPem = snapshot.customCaPem,
                        encryptedClientP12 = encryptedClientP12,
                        encryptedClientCertPassword = encryptedClientCertPassword,
                        proxyType = snapshot.proxyType,
                        proxyHost = snapshot.proxyHost,
                        proxyPort = snapshot.proxyPort,
                        proxyUsername = snapshot.proxyUsername,
                        encryptedProxyPassword = encryptedProxyPassword,
                        lastCapabilities = resolvedCaps.caps,
                        lastCapabilitiesAtEpochMs = resolvedCaps.atEpochMs,
                        allowWeakServerEtags = allowWeakServerEtags,
                        disableDepth0Stat = disableDepth0Stat,
                    )
                    val accountChanged = existingAtStart != null &&
                        (normalizedBaseForCompare(existingAtStart.baseUrl) != profile.baseUrl ||
                            existingAtStart.username != profile.username)
                    store.saveProfile(profile, clearRecordsForProfile = accountChanged)
                }
                setStatus("Server saved.")
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not save the server: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    val duplicate = profiles.firstOrNull {
        it.id != existing?.id &&
            normalizedBaseForCompare(it.baseUrl) == normalizedBaseForCompare(url) &&
            it.username.trim() == username.trim() && url.isNotBlank() && username.isNotBlank()
    }
    val pendingReportForCurrentConfig = pendingCapability?.takeIf {
        secretsReady && it.fingerprint == currentDraftFingerprint
    }
    val existingReportMatchesConfig = secretsReady &&
        existingBaselineFingerprint != null &&
        existingBaselineFingerprint == currentDraftFingerprint
    val lastCapsForDisplay = pendingReportForCurrentConfig?.caps
        ?: existing?.lastCapabilities?.takeIf { pendingReportForCurrentConfig == null && existingReportMatchesConfig }
    val lastCapsAtForDisplay = pendingReportForCurrentConfig?.probedAt
        ?: existing?.lastCapabilitiesAtEpochMs?.takeIf { pendingReportForCurrentConfig == null && existingReportMatchesConfig }

    fun currentPresetProfile(): ServerProfile {
        val base = existing ?: ServerProfile(
            id = "draft",
            name = name.trim().ifBlank { "Server" },
            baseUrl = url.trim().ifBlank { "https://example.invalid" },
            username = username.trim(),
        )
        return base.copy(
            allowWeakServerEtags = allowWeakServerEtags,
            http2Enabled = http2Enabled,
            disableDepth0Stat = disableDepth0Stat,
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                if (existing == null) "New server" else "Edit server",
                style = MaterialTheme.typography.titleMedium,
            )
            if (storedUnreadable) {
                Spacer(Modifier.height(8.dp))
                WarningCard(
                    "The saved password for this server cannot be read on this device " +
                        "(Android Keystore keys are device-bound). Enter the password again.",
                )
            }
            if (duplicate != null) {
                Spacer(Modifier.height(8.dp))
                WarningCard(
                    "\"${duplicate.name}\" already uses this URL and username. " +
                        "Overlap checks treat them as the same account, so rules using two profiles for it " +
                        "still cannot target the same remote folder.",
                    isError = false,
                )
            }
            Spacer(Modifier.height(8.dp))
            Field("Name (e.g. Home NAS)", name, enabled = !busy) { name = it }
            Field(
                "Base URL", url,
                keyboardType = KeyboardType.Uri,
                enabled = !busy,
                isError = urlError != null,
                supportingText = urlError ?: "Nextcloud: https://host/remote.php/dav/files/<username> " +
                    "(or https://host/remote.php/webdav/)",
            ) { url = it; if (urlError != null) urlError = null }
            if (url.startsWith("http://", ignoreCase = true)) {
                WarningCard(
                    "Plain HTTP: your password and files travel unencrypted. " +
                        "Use only on your own trusted LAN; prefer HTTPS.",
                )
                Spacer(Modifier.height(8.dp))
            }
            Field("Username", username, enabled = !busy) { username = it }
            Text("Authentication", style = MaterialTheme.typography.labelLarge)
            Column(Modifier.selectableGroup()) {
                SelectableRow(
                    title = "Basic (default)",
                    subtitle = "Username + password over HTTPS; supported by most WebDAV servers",
                    selected = auth == WebDavAuth.BASIC,
                    enabled = !busy,
                    onClick = { auth = WebDavAuth.BASIC },
                )
                SelectableRow(
                    title = "Digest",
                    subtitle = "Server sends a nonce challenge (RFC 7616); password is not sent in clear",
                    selected = auth == WebDavAuth.DIGEST,
                    enabled = !busy,
                    onClick = { auth = WebDavAuth.DIGEST },
                )
            }
            Field(
                if (existing == null || storedUnreadable) "Password" else "Password (blank = keep current)",
                password, password = true, enabled = !busy,
                supportingText = "Nextcloud with 2FA needs an app password (Settings → Security → App passwords).",
            ) { password = it }

            // ---- Advanced: TLS & certificates (DAV-03) ----------------------
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text(
                "TLS & certificates",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            if (pinnedSha256.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Pinned server certificate SHA-256: ${pinnedSha256.take(16)}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    enabled = !busy,
                    onClick = { pendingRemove = ServerRemoveTarget.PIN },
                ) { Text("Forget pinned certificate") }
            }

            Spacer(Modifier.height(4.dp))
            Text("Custom CA certificate (optional)", style = MaterialTheme.typography.labelLarge)
            Text(
                "Import a private/self-signed CA chain (PEM/CRT/DER). It is trusted in addition to " +
                    "system CAs; a pinned server certificate takes precedence when both are set.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            caError?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }
            caInfos?.forEachIndexed { index, info ->
                Spacer(Modifier.height(4.dp))
                CertificateInfoBlock(
                    info = info,
                    title = if ((caInfos?.size ?: 0) > 1) "CA certificate ${index + 1}" else null,
                )
            }
            caExpiryWarning?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = { caPicker.launch(arrayOf("*/*")) },
                ) { Text(if (customCaPem.isBlank()) "Import CA certificate…" else "Replace CA certificate…") }
                if (customCaPem.isNotBlank()) {
                    TextButton(
                        enabled = !busy && secretsReady,
                        onClick = { pendingRemove = ServerRemoveTarget.CA },
                    ) { Text("Remove CA", color = MaterialTheme.colorScheme.error) }
                }
            }

            Spacer(Modifier.height(12.dp))
            Text("Client certificate (optional)", style = MaterialTheme.typography.labelLarge)
            Text(
                "PKCS#12/.pfx for servers that require a client certificate (mutual TLS). " +
                    "Stored encrypted with the Android Keystore; the password is never shown or logged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (certStoredUnreadable) {
                Spacer(Modifier.height(6.dp))
                WarningCard(
                    "Saved client certificate data cannot be read on this device (Android Keystore " +
                        "keys are device-bound). Import the .p12/.pfx file again or remove the client certificate.",
                )
            }
            if (clientP12Name != null) {
                Text(
                    "Selected file: ${clientP12Name}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            clientCertError?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }
            if (clientCertValidating) {
                Text(
                    "Checking client certificate…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            clientCertInfos?.forEachIndexed { index, info ->
                CertificateInfoBlock(
                    info = info,
                    title = if ((clientCertInfos?.size ?: 0) > 1) {
                        if (index == 0) "Client certificate" else "Certificate chain ${index + 1}"
                    } else {
                        null
                    },
                )
            }
            clientCertExpiryWarning?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }
            if (clientP12Base64 != null || certStoredUnreadable) {
                Field(
                    "Client certificate password",
                    clientCertPassword,
                    password = true,
                    enabled = !busy && secretsReady,
                    supportingText = "Password for the PKCS#12/.pfx file (blank if the file has no password).",
                ) { clientCertPassword = it }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = { p12Picker.launch(arrayOf("*/*")) },
                ) {
                    Text(if (clientP12Base64 == null) "Import client certificate…" else "Replace client certificate…")
                }
                if (clientP12Base64 != null || certStoredUnreadable) {
                    TextButton(
                        enabled = !busy && secretsReady,
                        onClick = { pendingRemove = ServerRemoveTarget.CLIENT_CERT },
                    ) { Text("Remove client cert", color = MaterialTheme.colorScheme.error) }
                }
            }
            tlsValidationError?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }

            // ---- Advanced: proxy (DAV-05) -----------------------------------
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text(
                "Proxy (optional)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "HTTP proxies support Basic 407 authentication. SOCKS routes traffic but OkHttp does " +
                    "not support SOCKS username/password authentication. Proxy passwords never leak to " +
                    "the server Authorization header.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.selectableGroup()) {
                SelectableRow(
                    title = "Direct (no proxy)",
                    selected = proxyType.isEmpty(),
                    enabled = !busy && secretsReady,
                    onClick = {
                        proxyType = ""
                        proxyHost = ""
                        proxyPort = ""
                        proxyUsername = ""
                        proxyPassword = ""
                        storedProxyPassword = null
                        proxyStoredUnreadable = false
                        proxyError = null
                    },
                )
                SelectableRow(
                    title = "HTTP proxy",
                    subtitle = "Use for most corporate/home proxies; HTTPS uses CONNECT",
                    selected = proxyType == "HTTP",
                    enabled = !busy && secretsReady,
                    onClick = { proxyType = "HTTP"; proxyError = null },
                )
                SelectableRow(
                    title = "SOCKS proxy",
                    subtitle = "SOCKS5 routing (username/password auth not supported by OkHttp)",
                    selected = proxyType == "SOCKS",
                    enabled = !busy && secretsReady,
                    onClick = { proxyType = "SOCKS"; proxyError = null },
                )
            }
            if (proxyType.isNotEmpty()) {
                Field(
                    "Proxy host",
                    proxyHost,
                    enabled = !busy && secretsReady,
                    supportingText = "Host name or IP address",
                ) { proxyHost = it }
                Field(
                    "Proxy port",
                    proxyPort,
                    keyboardType = KeyboardType.Number,
                    enabled = !busy && secretsReady,
                    isError = proxyError != null,
                    supportingText = "1–65535",
                ) { proxyPort = it.filter { ch -> ch.isDigit() }.take(5) }
                Field("Proxy username (optional)", proxyUsername, enabled = !busy && secretsReady) { newValue ->
                    proxyUsername = newValue
                    if (newValue.isBlank()) {
                        // Clearing the username also clears any stored proxy
                        // password so it cannot silently reappear or persist.
                        proxyPassword = ""
                        storedProxyPassword = null
                        proxyStoredUnreadable = false
                    }
                }
                if (proxyStoredUnreadable) {
                    Spacer(Modifier.height(6.dp))
                    WarningCard(
                        "Saved proxy password cannot be read on this device (Android Keystore keys are " +
                            "device-bound). Enter the proxy password again or turn the proxy off.",
                    )
                }
                Field(
                    if (proxyHasStoredPassword) "Proxy password (blank = keep current)" else "Proxy password (optional)",
                    proxyPassword,
                    password = true,
                    enabled = !busy && secretsReady && proxyUsername.isNotBlank(),
                    supportingText = if (proxyType == "SOCKS") {
                        "SOCKS credentials are not used by OkHttp; routing still works."
                    } else {
                        "Sent only to the HTTP proxy in answer to a 407 Basic challenge."
                    },
                ) { proxyPassword = it }
            }
            proxyError?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }

            // ---- Advanced: transport (DAV-06) -------------------------------
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text(
                "Transport settings",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            Field(
                "Connect timeout (seconds)",
                connectTimeoutText,
                keyboardType = KeyboardType.Number,
                enabled = !busy,
                supportingText = "1–600 seconds (out-of-range values are clamped)",
            ) { connectTimeoutText = it.filter { ch -> ch.isDigit() }.take(4) }
            Field(
                "Read timeout (seconds)",
                readTimeoutText,
                keyboardType = KeyboardType.Number,
                enabled = !busy,
                supportingText = "1–600 seconds",
            ) { readTimeoutText = it.filter { ch -> ch.isDigit() }.take(4) }
            Field(
                "Write timeout (seconds)",
                writeTimeoutText,
                keyboardType = KeyboardType.Number,
                enabled = !busy,
                supportingText = "1–600 seconds",
            ) { writeTimeoutText = it.filter { ch -> ch.isDigit() }.take(4) }
            Field(
                "Max request attempts",
                attemptsText,
                keyboardType = KeyboardType.Number,
                enabled = !busy,
                supportingText = "1–10 total attempts (1 disables retries; default 2)",
            ) { attemptsText = it.filter { ch -> ch.isDigit() }.take(2) }
            transportError?.let {
                Spacer(Modifier.height(6.dp))
                WarningCard(it)
            }
            SwitchRow(
                title = "HTTP/2",
                subtitle = "Allow HTTP/2 negotiation; off forces HTTP/1.1",
                checked = http2Enabled,
                enabled = !busy,
                onCheckedChange = { http2Enabled = it; transportError = null },
            )
            SwitchRow(
                title = "Expect: 100-continue on PUT",
                subtitle = "Send Expect: 100-continue headers on uploads",
                checked = expectContinue,
                enabled = !busy,
                onCheckedChange = { expectContinue = it },
            )
            SwitchRow(
                title = "Require HTTPS",
                subtitle = "Reject plain http:// Base URLs for this server",
                checked = requireHttps,
                enabled = !busy,
                onCheckedChange = { requireHttps = it },
            )

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text(
                "Compatibility preset",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            val presetProfile = currentPresetProfile()
            val presetState = ServerSettingsUi.presetState(presetProfile)
            Text(
                ServerSettingsUi.activePresetSummary(presetProfile),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Active limits: ${presetState.activeLimits.joinToString("; ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!presetState.isExactMatch) {
                presetState.riskNote?.let { risk ->
                    Spacer(Modifier.height(4.dp))
                    WarningCard(risk)
                }
            } else if (presetState.presetId != ServerPresets.STANDARD_ID) {
                presetState.riskNote?.let { risk ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Risk / limits: $risk",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "Presets are never applied automatically. Applying one shows the exact fields changed " +
                    "and requires confirmation; other server, TLS, proxy and rule settings are preserved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ServerPresets.all.forEach { preset ->
                    OutlinedButton(
                        enabled = !busy && secretsReady,
                        onClick = { pendingPreset = preset },
                    ) { Text(preset.title) }
                }
            }
            val recommendedPresets = lastCapsForDisplay
                ?.let { ServerSettingsUi.recommendedPresets(it, presetProfile) }
                .orEmpty()
            if (recommendedPresets.isNotEmpty() && lastCapsForDisplay != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Suggested by the last capability report (requires confirmation):",
                    style = MaterialTheme.typography.labelMedium,
                )
                ServerSettingsUi.presetRecommendationLines(lastCapsForDisplay, presetProfile).forEach { hint ->
                    Text("• $hint", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = { pendingPreset = recommendedPresets.first() },
                ) { Text("Apply recommended: ${recommendedPresets.first().title}…") }
            }

            Spacer(Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = {
                        if (busy || !secretsReady) return@OutlinedButton
                        val draft = captureDraft()
                        val keyAtStart = ServerSettingsUi.draftConfigFingerprint(draft)
                        busy = true
                        busyLabel = "Testing connection…"
                        testFailure = null
                        scope.launch {
                            val validation = withContext(Dispatchers.IO) {
                                ServerSettingsUi.validateFormDraft(draft)
                            }
                            applyValidation(validation)
                            val snapshot = validation.snapshot
                            if (snapshot == null) {
                                busy = false
                                busyLabel = "Testing connection…"
                                return@launch
                            }
                            val detail = try {
                                withContext(Dispatchers.IO) {
                                    snapshot.newClient().testConnectionDetailed()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Connection failed: ${e.message ?: e::class.java.simpleName}"
                            }
                            busy = false
                            busyLabel = "Testing connection…"
                            if (detail == null) {
                                testedKey = keyAtStart
                                testFailure = null
                                setStatus("Connection OK — you can save.")
                            } else {
                                testedKey = null
                                testFailure = detail
                            }
                        }
                    },
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Test connection")
                }
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = {
                        if (busy || !secretsReady) return@OutlinedButton
                        val draft = captureDraft()
                        val keyAtStart = ServerSettingsUi.draftConfigFingerprint(draft)
                        val displayName = name.trim().ifBlank { draft.url.trim() }
                        busy = true
                        busyLabel = "Testing and inspecting server…"
                        testFailure = null
                        scope.launch {
                            val validation = withContext(Dispatchers.IO) {
                                ServerSettingsUi.validateFormDraft(draft)
                            }
                            applyValidation(validation)
                            val snapshot = validation.snapshot
                            if (snapshot == null) {
                                busy = false
                                busyLabel = "Testing connection…"
                                return@launch
                            }
                            var detail: String? = null
                            var caps: ServerCapabilities? = null
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    val client = snapshot.newClient()
                                    val testDetail = client.testConnectionDetailed()
                                    if (testDetail == null) testDetail to client.probeCapabilities() else testDetail to null
                                }
                                detail = result.first
                                caps = result.second
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                detail = "Connection failed: ${e.message ?: e::class.java.simpleName}"
                            }
                            busy = false
                            busyLabel = "Testing connection…"
                            val probed = caps
                            if (detail != null || probed == null) {
                                testedKey = null
                                testFailure = detail ?: "Server capability probe failed."
                            } else {
                                testedKey = keyAtStart
                                testFailure = null
                                val now = System.currentTimeMillis()
                                pendingCapability = PendingCapability(
                                    caps = probed,
                                    probedAt = now,
                                    fingerprint = keyAtStart,
                                )
                                reportDialog = CapabilityReportUi(probed, now, displayName)
                                setStatus("Connection OK — capability report ready; save to keep it.")
                            }
                        }
                    },
                ) {
                    Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Test connection & inspect server")
                }
            }
            if (!secretsReady) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Reading saved security settings…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (busy) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(busyLabel, style = MaterialTheme.typography.bodyMedium)
                }
            }
            testFailure?.let { detail ->
                Spacer(Modifier.height(8.dp))
                WarningCard(detail)
                val certIssue = pinnedSha256.isBlank() && (
                    detail.contains("certificate", ignoreCase = true) ||
                        detail.contains("SSL", ignoreCase = true) ||
                        detail.contains("handshake", ignoreCase = true) ||
                        detail.contains("Trust", ignoreCase = true)
                    )
                if (certIssue) {
                    OutlinedButton(
                        enabled = !busy && secretsReady,
                        onClick = {
                            if (busy || !secretsReady) return@OutlinedButton
                            val draft = captureDraft()
                            busy = true
                            busyLabel = "Reading server certificate…"
                            scope.launch {
                                try {
                                    val validation = withContext(Dispatchers.IO) {
                                        ServerSettingsUi.validateFormDraft(draft)
                                    }
                                    applyValidation(validation)
                                    val snapshot = validation.snapshot
                                    if (snapshot == null) {
                                        busy = false
                                        busyLabel = "Testing connection…"
                                        return@launch
                                    }
                                    val result = withContext(Dispatchers.IO) {
                                        // TOFU fetch uses the current proxy/client-cert/
                                        // transport config, only server trust is unverified.
                                        TlsCertificates.fetchServerCertificateSha256(snapshot.toConfig())
                                    }
                                    busy = false
                                    busyLabel = "Testing connection…"
                                    result.onSuccess { pendingPin = it }
                                        .onFailure { setStatus("Could not read server certificate: ${it.message}") }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    busy = false
                                    busyLabel = "Testing connection…"
                                    setStatus("Could not read server certificate: ${e.message}")
                                }
                            }
                        },
                    ) { Text("Trust server certificate…") }
                }
            }
            if (lastCapsForDisplay != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "Last capability report: " +
                        (lastCapsAtForDisplay?.let { formatTime(it) } ?: "time unknown"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ServerSettingsUi.quotaPresentation(lastCapsForDisplay)?.let { quota ->
                    Text(
                        "Storage · ${quota.labeledSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    enabled = !busy && secretsReady,
                    onClick = {
                        lastCapsForDisplay?.let { caps ->
                            reportDialog = CapabilityReportUi(
                                caps = caps,
                                probedAt = lastCapsAtForDisplay ?: System.currentTimeMillis(),
                                serverName = name.trim().ifBlank { existing?.name ?: url },
                            )
                        }
                    },
                ) { Text("View last capability report") }
            }
            if (!busy && secretsReady && testedKey != null && testedKey == currentDraftFingerprint) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Connection verified for the current values",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
        StickyActionBar(
            saveLabel = "Save server",
            saveEnabled = !busy && secretsReady,
            cancelEnabled = !busy,
            onCancel = onDone,
            onSave = { save() },
        )
    }

    pendingPreset?.let { preset ->
        val current = currentPresetProfile()
        val changes = ServerSettingsUi.presetChanges(current, preset)
        AlertDialog(
            onDismissRequest = { pendingPreset = null },
            icon = {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            },
            title = { Text("Apply preset: ${preset.title}?") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "This changes only these server settings (all other profile, TLS, proxy and rule " +
                            "settings are preserved):",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (changes.isEmpty()) {
                        Text(
                            "No field values change — this preset already matches the server settings.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        changes.forEach { change ->
                            Text("• $change", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    val resultingLimits = ServerSettingsUi.presetResultingLimits(current, preset)
                    val resultingState = ServerSettingsUi.presetResultingState(current, preset)
                    Text(
                        "Resulting active preset: ${resultingState.title}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Resulting active limits: ${resultingLimits.joinToString("; ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Preset risk / limits: ${preset.riskNote}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (resultingLimits.any { it.contains("Weak", ignoreCase = true) || it.contains("Depth-0", ignoreCase = true) }) {
                        Text(
                            "Other retained compatibility fields also remain active; review the resulting " +
                                "active limits above before confirming.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        "Nothing is applied until you confirm; unlisted sync safety defaults remain fail-closed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val updated = preset.apply(current)
                    allowWeakServerEtags = updated.allowWeakServerEtags
                    if (http2Enabled != updated.http2Enabled) testedKey = null
                    http2Enabled = updated.http2Enabled
                    disableDepth0Stat = updated.disableDepth0Stat
                    pendingPreset = null
                    setStatus("Preset '${preset.title}' applied — review and test connection before saving.")
                }) { Text("Apply preset") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPreset = null }) { Text("Cancel") }
            },
        )
    }

    pendingPin?.let { fingerprint ->
        AlertDialog(
            onDismissRequest = { pendingPin = null },
            icon = {
                Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            },
            title = { Text("Trust this server certificate?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "The server presented a certificate that Android does not trust (often self-signed). " +
                            "Verify this SHA-256 fingerprint matches your server before trusting it:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        fingerprint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Pinning accepts only this certificate; if the server certificate changes, " +
                            "testing fails until you pin the new one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    pinnedSha256 = fingerprint
                    testedKey = null
                    testFailure = null
                    pendingPin = null
                    setStatus("Certificate pinned — tap Test connection to verify and save.")
                }) { Text("Trust certificate") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPin = null }) { Text("Cancel") }
            },
        )
    }

    pendingRemove?.let { target ->
        val (title, message, confirmLabel) = when (target) {
            ServerRemoveTarget.PIN -> Triple(
                "Forget pinned certificate?",
                "Testing and syncing will reject this server's certificate unless a custom CA, client " +
                    "certificate, or new pin is configured. You can pin it again later.",
                "Forget pin",
            )
            ServerRemoveTarget.CA -> Triple(
                "Remove custom CA certificate?",
                "The server must be trusted by Android or pinned after removal. You can import the CA again later.",
                "Remove CA",
            )
            ServerRemoveTarget.CLIENT_CERT -> Triple(
                "Remove client certificate?",
                "Servers that require a client certificate (mutual TLS) will refuse connections until you " +
                    "import one again.",
                "Remove client cert",
            )
        }
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            icon = {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = {
                    when (target) {
                        ServerRemoveTarget.PIN -> pinnedSha256 = ""
                        ServerRemoveTarget.CA -> {
                            customCaPem = ""
                            caImportError = null
                        }
                        ServerRemoveTarget.CLIENT_CERT -> {
                            clientP12Base64 = null
                            clientCertPassword = ""
                            clientP12Name = null
                            clientCertImportError = null
                            clientCertRemoved = true
                        }
                    }
                    testedKey = null
                    tlsValidationError = null
                    pendingRemove = null
                    setStatus("${confirmLabel.replaceFirstChar { it.uppercase() }} — test the connection before saving.")
                }) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) { Text("Cancel") }
            },
        )
    }

    reportDialog?.let { report ->
        CapabilityReportDialog(report = report, onDismiss = { reportDialog = null })
    }
}

@Composable
private fun CertificateInfoBlock(info: CertificateInfo, title: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        if (title != null) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ServerSettingsUi.certificateLines(info).forEach { (label, value) ->
            Text(
                "$label: $value",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilityReportDialog(report: CapabilityReportUi, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val summary = remember(report.caps) { ServerSettingsUi.capabilitySummary(report.caps) }
    val actionUi = remember(report.caps) { ServerSettingsUi.capabilityReportActionUi(report.caps) }
    val clipboardText = remember(report.caps, report.serverName, report.probedAt) {
        ServerSettingsUi.capabilityReportClipboardText(report.caps, report.serverName, report.probedAt)
    }
    val shareText = remember(report.caps, report.serverName, report.probedAt) {
        ServerSettingsUi.capabilityReportShareText(report.caps, report.serverName, report.probedAt)
    }
    val canCopy = actionUi.visible && clipboardText.isNotBlank()
    val canShare = actionUi.visible && shareText.isNotBlank()
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    fun copyReport(): Boolean {
        if (!canCopy) return false
        return runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: error("Clipboard unavailable")
            clipboard.setPrimaryClip(
                ClipData.newPlainText(ServerSettingsUi.CAPABILITY_REPORT_CLIP_LABEL, clipboardText),
            )
        }.isSuccess
    }

    fun shareReport() {
        if (!canShare) return
        val launched = runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            val chooser = Intent.createChooser(send, ServerSettingsUi.CAPABILITY_REPORT_SHARE_TITLE)
            if (context.findActivity() == null) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        }.isSuccess
        if (launched) {
            feedback = null
            feedbackIsError = false
        } else {
            val copied = copyReport()
            feedback = if (copied) {
                ServerSettingsUi.capabilityReportShareFallbackFeedback()
            } else {
                ServerSettingsUi.capabilityReportShareFailureFeedback()
            }
            feedbackIsError = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
        title = { Text("Server capability report") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                feedback?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (feedbackIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier
                            .padding(bottom = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(report.serverName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Last probed: ${formatTime(report.probedAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    summary.sections.forEach { section ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                section.title,
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.semantics { heading() },
                            )
                            section.lines.forEach { line ->
                                Text(line, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (summary.recommendations.isNotEmpty()) {
                        HorizontalDivider()
                        Text(
                            "Recommended actions",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        summary.recommendations.forEach { action ->
                            Text("• $action", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (summary.presetRecommendations.isNotEmpty()) {
                        HorizontalDivider()
                        Text(
                            "Suggested compatibility presets (requires confirmation in server settings)",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        summary.presetRecommendations.forEach { hint ->
                            Text("• $hint", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (canCopy) {
                    TextButton(
                        onClick = {
                            if (copyReport()) {
                                feedback = ServerSettingsUi.capabilityReportCopiedFeedback()
                                feedbackIsError = false
                            } else {
                                feedback = ServerSettingsUi.capabilityReportCopyFailureFeedback()
                                feedbackIsError = true
                            }
                        },
                        modifier = Modifier.semantics {
                            contentDescription = actionUi.copyContentDescription
                        },
                    ) { Text(actionUi.copyLabel) }
                }
                if (canShare) {
                    TextButton(
                        onClick = { shareReport() },
                        modifier = Modifier.semantics {
                            contentDescription = actionUi.shareContentDescription
                        },
                    ) { Text(actionUi.shareLabel) }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

/** Reads a picked document off the main thread with a strict cap + cancellation. */
private suspend fun readUriCapped(context: Context, uri: Uri, maxBytes: Int): ByteArray {
    val job = kotlin.coroutines.coroutineContext[Job]
    return withContext(Dispatchers.IO) {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open the selected file.")
        stream.use { input ->
            ServerSettingsUi.readStreamCapped(input, maxBytes) { job?.isActive == false }
        }
    }
}

// ---------------------------------------------------------------- Folders

@Composable
private fun FoldersScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    busy: Boolean,
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
    onOpenServers: () -> Unit,
    onFormOpenChange: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onOpenLogs: () -> Unit,
    openRuleId: String? = null,
    onOpenRuleConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val workerTickMinutes = ScheduleFormUi.workerTickMinutes(state.settings, state.rules)
    val privacyContext = rememberPreparedRedactionContext(state)
    val rawRuleLastRuns = remember(state.rules, state.logs) {
        state.rules.mapNotNull { rule -> SyncPresentation.latestLogForRule(state.logs, rule.id) }
            .distinctBy { it.id }
    }
    val redactedRuleLastRuns = remember(rawRuleLastRuns, privacyContext) {
        privacyContext?.let { SecurityUi.redactLogsForDisplay(rawRuleLastRuns, it) }
    }
    val redactedRuleLogsById = remember(redactedRuleLastRuns) {
        redactedRuleLastRuns?.associateBy { it.id }.orEmpty()
    }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var inspectingId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<FolderRule?>(null) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    var pendingOpenRuleId by rememberSaveable { mutableStateOf<String?>(null) }
    var formSaving by remember { mutableStateOf(false) }
    var formDirty by remember { mutableStateOf(false) }
    // Tracks that the open FolderForm has emitted its restored dirty state.
    // Deliberately not saveable: after rotation/process recreation it resets
    // until the recreated form re-emits, so a deep-link rule-open decision
    // never treats an unknown dirty state as clean and drops editingId.
    var formDirtyInitialized by remember { mutableStateOf(false) }
    val hasServer = state.profiles.isNotEmpty()

    fun toggleEnabled(rule: FolderRule, enabled: Boolean) {
        scope.launch {
            var clashMessage: String? = null
            var changed = false
            try {
                store.updateRulesAndSynced { rules, synced, profiles ->
                    val latest = rules.firstOrNull { it.id == rule.id }
                    if (latest == null) return@updateRulesAndSynced rules to synced
                    val candidate = latest.copy(enabled = enabled)
                    if (enabled) {
                        val clashes = RuleOverlap.conflictsWith(candidate, rules, profiles)
                        if (clashes.isNotEmpty()) {
                            clashMessage = "Cannot enable: overlaps enabled rule(s) ${clashes.joinToString(", ")}. " +
                                "Use disjoint file types for the same folder."
                            return@updateRulesAndSynced rules to synced
                        }
                    }
                    changed = true
                    rules.map { if (it.id == rule.id) candidate else it } to synced
                }
                if (changed) {
                    // Enabling a shorter/cron rule or disabling the last schedule
                    // source must reconfigure/cancel WorkManager immediately.
                    withContext(Dispatchers.IO) {
                        val latest = store.load()
                        SyncScheduler.schedule(context, latest.settings, latest.rules)
                    }
                }
                setStatus(
                    clashMessage ?: if (enabled) "Folder rule enabled." else "Folder rule disabled.",
                )
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not update the rule: ${e.message}")
            }
        }
    }

    val editing = state.rules.firstOrNull { it.id == editingId }
    val formOpen = (adding && hasServer) || editing != null
    LaunchedEffect(openRuleId, state.rules, formDirty, formOpen, formDirtyInitialized) {
        val id = openRuleId ?: return@LaunchedEffect
        val decision = AutomationUi.ruleOpenDecision(
            ruleExists = state.rules.any { it.id == id },
            dirtyFormOpen = formDirty && formOpen,
            formOpen = formOpen,
            formDirtyKnown = formDirtyInitialized,
        )
        when {
            decision.promptDiscard -> {
                // Never silently discard a dirty rule edit: ask first, then
                // open the requested inspector only after explicit discard.
                pendingOpenRuleId = id
                confirmDiscard = true
            }
            decision.openInspector -> {
                adding = false
                editingId = null
                inspectingId = id
            }
        }
        if (decision.consume) onOpenRuleConsumed()
    }

    LaunchedEffect(formOpen, formDirty) { onFormOpenChange(formOpen && formDirty) }
    DisposableEffect(Unit) { onDispose { onFormOpenChange(false) } }
    BackHandler(enabled = formOpen) {
        if (formSaving) return@BackHandler
        if (formDirty) {
            confirmDiscard = true
        } else {
            adding = false
            editingId = null
            formDirty = false
            formDirtyInitialized = false
        }
    }

    if (adding && hasServer) {
        key("new-rule") {
            FolderForm(
                store = store, state = state, existing = null, scope = scope, busy = busy,
                onSavingChange = { formSaving = it },
                onDirtyChange = { formDirty = it; formDirtyInitialized = true },
                onDone = {
                    adding = false; formSaving = false; formDirty = false
                    formDirtyInitialized = false
                    onFormOpenChange(false); onChanged()
                },
                setStatus = setStatus,
            )
        }
    } else if (editing != null) {
        key(editing.id) {
            FolderForm(
                store = store, state = state, existing = editing, scope = scope, busy = busy,
                onSavingChange = { formSaving = it },
                onDirtyChange = { formDirty = it; formDirtyInitialized = true },
                onDone = {
                    editingId = null; formSaving = false; formDirty = false
                    formDirtyInitialized = false
                    onFormOpenChange(false); onChanged()
                },
                setStatus = setStatus,
            )
        }
    } else {
        Box(modifier = Modifier.fillMaxSize()) {
            if (state.rules.isEmpty()) {
                if (!hasServer) {
                    // No dead end: without an account a rule could never save.
                    EmptyState(
                        icon = Icons.Filled.AccountCircle,
                        title = "Add a server first",
                        message = "Folder rules sync to a WebDAV account. Add your first account, then come back and pick a folder.",
                        ctaLabel = "Go to Servers",
                        onCta = onOpenServers,
                    )
                } else {
                    EmptyState(
                        icon = FolderIcon,
                        title = "No folder rules yet",
                        message = "Pick a local folder, choose an account and direction — upload only, download only, or two-way.",
                        ctaLabel = "Add folder rule",
                        onCta = { adding = true },
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 88.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "folders-summary") {
                        Text(
                            "${state.rules.size} folder rule${if (state.rules.size == 1) "" else "s"} · " +
                                "${state.rules.count { it.enabled }} enabled",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(state.rules, key = { it.id }) { rule ->
                        var menuExpanded by remember(rule.id) { mutableStateOf(false) }
                        val profileName =
                            state.profiles.firstOrNull { it.id == rule.profileId }?.name ?: "(missing server)"
                        val lastRun = SyncPresentation.latestLogForRule(state.logs, rule.id)
                        val displayLastRun = lastRun?.let { redactedRuleLogsById[it.id] }
                        val nowMs = System.currentTimeMillis()
                        val healthSummary = SyncPresentation.ruleHealthSummary(
                            rule = rule,
                            logs = state.logs,
                            syncedFiles = state.syncedFiles,
                            busy = busy,
                            nowMs = nowMs,
                            settings = state.settings,
                            workerTickMinutes = workerTickMinutes,
                        )
                        FolderCard(
                            rule = rule,
                            profileName = profileName,
                            settings = state.settings,
                            modifier = Modifier.animateItem(),
                            health = healthSummary.health,
                            lastRun = displayLastRun,
                            healthSummary = healthSummary,
                            nowMs = nowMs,
                            onClick = { inspectingId = rule.id },
                            onLongClick = { menuExpanded = true },
                            trailing = {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Switch(
                                        checked = rule.enabled,
                                        enabled = !busy,
                                        onCheckedChange = { toggleEnabled(rule, it) },
                                        modifier = Modifier.semantics {
                                            contentDescription = "Rule ${rule.name}"
                                        },
                                    )
                                    Box {
                                        IconButton(enabled = !busy, onClick = { menuExpanded = true }) {
                                            Icon(Icons.Filled.MoreVert, contentDescription = "Actions for folder rule ${rule.name}")
                                        }
                                        DropdownMenu(
                                            expanded = menuExpanded,
                                            onDismissRequest = { menuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("Edit") },
                                                leadingIcon = {
                                                    Icon(Icons.Filled.Edit, contentDescription = null)
                                                },
                                                onClick = {
                                                    menuExpanded = false
                                                    editingId = rule.id
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        "Delete",
                                                        color = MaterialTheme.colorScheme.error,
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Filled.Delete,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.error,
                                                    )
                                                },
                                                onClick = {
                                                    menuExpanded = false
                                                    pendingDelete = rule
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (hasServer) {
                ExtendedFloatingActionButton(
                    onClick = { adding = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Add folder")
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Discard unsaved changes?") },
            text = { Text("The folder rule form has not been saved. Discard it?") },
            confirmButton = {
                TextButton(
                    enabled = !formSaving,
                    onClick = {
                        confirmDiscard = false
                        val openAfterDiscard = pendingOpenRuleId
                        pendingOpenRuleId = null
                        adding = false
                        editingId = null
                        formDirty = false
                        formDirtyInitialized = false
                        onFormOpenChange(false)
                        if (openAfterDiscard != null &&
                            state.rules.any { it.id == openAfterDiscard }
                        ) {
                            inspectingId = openAfterDiscard
                        }
                    },
                ) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    pendingOpenRuleId = null
                }) { Text("Keep editing") }
            },
            onDismissRequest = {
                confirmDiscard = false
                pendingOpenRuleId = null
            },
        )
    }

    pendingDelete?.let { rule ->
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Delete folder rule?") },
            text = {
                Text(
                    "Delete \"${rule.name}\"? Files on this phone and on the server are NOT deleted — only this rule is removed.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        try {
                            var releaseGrant = false
                            store.updateRulesAndSynced { rules, synced, _ ->
                                val remaining = rules.filter { it.id != rule.id }
                                releaseGrant = remaining.none { it.localTreeUri == rule.localTreeUri }
                                // A deleted rule's synced-file records/tombstones are
                                // removed in the same atomic edit as the rule itself.
                                remaining to synced.filter { it.ruleId != rule.id }
                            }
                            if (releaseGrant) {
                                releasePersistedGrant(context, rule.localTreeUri)
                            }
                            // Removing a schedule source (including the last rule)
                            // must reconfigure/cancel WorkManager right away.
                            withContext(Dispatchers.IO) {
                                val latest = store.load()
                                SyncScheduler.schedule(context, latest.settings, latest.rules)
                            }
                            setStatus("Folder rule deleted.")
                            onChanged()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            setStatus("Could not delete the rule: ${e.message}")
                        }
                    }
                }) {
                    Text("Delete rule", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
            onDismissRequest = { pendingDelete = null },
        )
    }

    // Read-only inspector sheet: primary tap on a rule opens status/activity/
    // rules here; editing stays behind the explicit "Edit rule" action.
    val inspected = state.rules.firstOrNull { it.id == inspectingId }
    if (inspected != null && !formOpen && privacyContext != null) {
        val profileName = state.profiles.firstOrNull { it.id == inspected.profileId }?.name ?: "(missing server)"
        FolderInspectorSheet(
            rule = inspected,
            profileName = profileName,
            logs = state.logs,
            syncedFiles = state.syncedFiles,
            settings = state.settings,
            privacyContext = privacyContext,
            workerTickMinutes = workerTickMinutes,
            busy = busy,
            onClose = { inspectingId = null },
            onEdit = { inspectingId = null; editingId = inspected.id },
            onDelete = { inspectingId = null; pendingDelete = inspected },
            onSyncNow = onSyncNow,
            onOpenLogs = { inspectingId = null; onOpenLogs() },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderInspectorSheet(
    rule: FolderRule,
    profileName: String,
    logs: List<com.webdavsync.data.SyncLogEntry>,
    syncedFiles: List<SyncedFileRecord>,
    settings: AppSettings,
    privacyContext: SecurityUi.RedactionUiContext,
    workerTickMinutes: Int?,
    busy: Boolean,
    onClose: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheetState) {
        var tab by rememberSaveable(rule.id) { mutableStateOf(0) }
        val lastRun = SyncPresentation.latestLogForRule(logs, rule.id)
        val displayLastRun = remember(lastRun, privacyContext) {
            lastRun?.let { SecurityUi.redactLogForDisplay(it, privacyContext) }
        }
        val ruleLogs = remember(logs, rule.id, privacyContext) {
            val rawRuleLogs = SyncPresentation.newestFirst(logs.filter { it.ruleId == rule.id }).take(10)
            SecurityUi.redactLogsForDisplay(rawRuleLogs, privacyContext)
        }
        val nowMs = System.currentTimeMillis()
        val healthSummary = SyncPresentation.ruleHealthSummary(
            rule = rule,
            logs = logs,
            syncedFiles = syncedFiles,
            busy = busy,
            nowMs = nowMs,
            settings = settings,
            workerTickMinutes = workerTickMinutes,
        )
        val health = healthSummary.health
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        rule.name,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(4.dp))
                    SyncBadge(health)
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = "Close folder details")
                }
            }
            Spacer(Modifier.height(8.dp))
            PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp) {
                listOf("Overview", "Activity", "Rules").forEachIndexed { index, title ->
                    Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (tab) {
                    0 -> InspectorOverview(
                        rule = rule,
                        profileName = profileName,
                        lastRun = displayLastRun,
                        healthSummary = healthSummary,
                        nowMs = nowMs,
                        busy = busy,
                        workerTickMinutes = workerTickMinutes,
                        onSyncNow = onSyncNow,
                        onEdit = onEdit,
                        onDelete = onDelete,
                    )
                    1 -> InspectorActivity(
                        ruleLogs,
                        onOpenLogs,
                    )
                    else -> InspectorRules(rule, profileName, settings)
                }
            }
        }
    }
}

@Composable
private fun InspectorMappingRow(label: String, value: String, icon: ImageVector) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.size(36.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun InspectorInfoRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun InspectorOverview(
    rule: FolderRule,
    profileName: String,
    lastRun: com.webdavsync.data.SyncLogEntry?,
    healthSummary: SyncPresentation.RuleHealthSummary,
    nowMs: Long,
    busy: Boolean,
    workerTickMinutes: Int?,
    onSyncNow: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Health", style = MaterialTheme.typography.titleSmall)
            InspectorInfoRow("Status", healthSummary.health.label)
            InspectorInfoRow(
                "Last run",
                if (lastRun == null) {
                    "No run recorded yet"
                } else {
                    "${SyncPresentation.relativeTime(nowMs, lastRun.timestampEpochMs)} · ${outcomeLabel(lastRun.outcome)}"
                },
            )
            if (healthSummary.conflictCount > 0) {
                InspectorInfoRow(
                    "Conflicts",
                    "${healthSummary.conflictCount} file${if (healthSummary.conflictCount == 1) "" else "s"} in last run",
                )
            }
            if (healthSummary.lastOutcome == LogOutcome.DEFERRED) {
                InspectorInfoRow(
                    "Deferred",
                    SyncPresentation.firstNonBlankLine(lastRun?.message)
                        ?: "Last scheduled run was deferred (network or battery/charging conditions)",
                )
            }
            if (SafetyUi.isSafetyBlockedLog(lastRun)) {
                InspectorInfoRow(
                    "Safety brake",
                    SyncPresentation.firstNonBlankLine(lastRun?.message)
                        ?: "Last run was blocked before any destructive changes",
                )
            }
            InspectorInfoRow("Next run", healthSummary.nextRunLabel)
            InspectorInfoRow(
                "Tracked files",
                "${healthSummary.trackedFiles} · ${SyncPresentation.formatBytes(healthSummary.trackedBytes)}",
            )
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Schedule & diagnostics", style = MaterialTheme.typography.titleSmall)
            InspectorInfoRow("Schedule", healthSummary.scheduleSummary)
            val scheduleCheck = SyncPresentation.inspectorScheduleCheck(rule, healthSummary, lastRun)
            InspectorInfoRow(
                SyncPresentation.inspectorWhyNotRunLabel(lastRun, healthSummary.scheduleStatus),
                scheduleCheck,
            )
            if (healthSummary.scheduleError != null) {
                Text(
                    "Fix the schedule in Edit rule before the next scheduled run can succeed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            InspectorInfoRow(
                "Last actual run",
                healthSummary.lastActualRunAtEpochMs?.let {
                    "${SyncPresentation.relativeTime(nowMs, it)} · " +
                        ScheduleFormUi.formatRunDateTime(it, ZoneId.systemDefault())
                } ?: if (rule.enabled) "No actual run recorded yet" else "No run",
            )
            InspectorInfoRow("Next run (approx.)", healthSummary.nextRunLabel)
            InspectorInfoRow(
                "Background check",
                DiagnosticsUi.workerTickDescription(workerTickMinutes),
            )
            Text(
                DiagnosticsUi.RELIABILITY_HELP,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Mapping", style = MaterialTheme.typography.titleSmall)
            InspectorMappingRow("Local folder", localSourceLabel(rule), FolderIcon)
            InspectorMappingRow("Remote folder", "$profileName:/${WebDavPaths.normalizeRemotePath(rule.remotePath)}", Icons.Filled.AccountCircle)
            Text(
                when (rule.mode) {
                    SyncMode.UPLOAD_ONLY -> "Phone → server · new local files are uploaded; nothing is downloaded."
                    SyncMode.DOWNLOAD_ONLY -> "Server → phone · new remote files are downloaded; nothing is uploaded."
                    SyncMode.TWO_WAY -> "Both ways · missing files are uploaded and downloaded; files on both sides are never overwritten."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Activity", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            if (lastRun == null) {
                Text(
                    if (rule.enabled) "No run recorded for this folder yet." else "This rule is disabled.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "Last run ${SyncPresentation.relativeTime(System.currentTimeMillis(), lastRun.timestampEpochMs)} · ${outcomeLabel(lastRun.outcome)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    SyncPresentation.firstNonBlankLine(lastRun.message).orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    Button(onClick = onSyncNow, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
            Spacer(Modifier.width(8.dp))
            Text("Syncing…")
        } else {
            Icon(Icons.Filled.Refresh, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Sync now")
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = onEdit, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Edit rule")
        }
        TextButton(onClick = onDelete, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Delete", color = MaterialTheme.colorScheme.error)
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun InspectorActivity(
    logs: List<com.webdavsync.data.SyncLogEntry>,
    onOpenLogs: () -> Unit,
) {
    if (logs.isEmpty()) {
        Text(
            "No runs recorded for this folder yet. Results from manual and scheduled syncs appear here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        logs.forEach { log ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                            contentDescription = null,
                            tint = if (log.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${formatTime(log.timestampEpochMs)} · ${outcomeLabel(log.outcome)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (log.success) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        SyncPresentation.firstNonBlankLine(log.message).orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    TextButton(onClick = onOpenLogs) { Text("Open full log") }
}

@Composable
private fun InspectorRules(rule: FolderRule, profileName: String, settings: AppSettings) {
    val scheduleErrors = SyncPresentation.ruleScheduleErrors(rule, settings)
    val rows = buildList {
        add("Direction" to modeLabel(rule.mode))
        add("Server" to profileName)
        add("Local folder" to localSourceLabel(rule))
        add("Remote directory" to "/${WebDavPaths.normalizeRemotePath(rule.remotePath)}")
        add("File types" to typesSummary(rule.includeExtensions, rule.excludeExtensions))
        add("Advanced filters" to (FilterFormUi.summary(FileFilter.fromRule(rule)) ?: "None"))
        add("Schedule" to ScheduleFormUi.effectiveScheduleSummary(rule, settings))
        if (!rule.perFolderConditions) {
            add("Schedule scope" to "Uses app-wide schedule and conditions")
        }
        if (scheduleErrors.isNotEmpty()) {
            add("Schedule errors" to scheduleErrors.joinToString("; "))
        }
        if (rule.priority != 0) {
            add("Priority" to "${rule.priority} (higher runs first)")
        }
        add("Device & network conditions" to ConditionFormUi.effectiveSummary(rule, settings))
        add("Bandwidth limits" to BandwidthUi.inspectorSummary(rule, settings))
        add("Remote listing" to SyncCollectionUi.inspectorLabel(rule.useSyncCollection))
        add("Subfolders" to if (rule.recursive) "Included" else "Not included")
        rule.mediaStoreSource?.let { source ->
            add("Media source" to source.displayLabel)
            add("Duplicate media" to if (rule.mediaStoreDedupeByHash) "Skipped by content hash" else "Not skipped")
        }
        if (rule.propagateEdits && rule.verifyContents) {
            add("Content verification" to "On (hashes visible local files each sync)")
        }
        if (rule.allowWeakServerEtags) {
            add("Weak ETag compatibility" to "On (accepts weak/missing server ETags; trash fallback)")
        }
        add("Delete local after" to if (rule.deleteAfterDays > 0) "${rule.deleteAfterDays} days after a clean sync" else "Never")
        add("Mass-delete safety" to SafetyUi.effectivePolicySummary(rule, settings))
        add("Mass-delete opt-out" to if (rule.allowMassDeletes) "On (explicit bypass; logged)" else "Off")
        val ruleOverrides = buildList {
            rule.massDeleteMaxPercent?.let { add("max $it%") }
            rule.massDeleteMaxCount?.let { add("max $it deletes") }
        }
        if (ruleOverrides.isNotEmpty()) add("Rule safety overrides" to ruleOverrides.joinToString(", "))
        add("Trash retention" to if (rule.trashRetentionDays > 0) "${rule.trashRetentionDays} days" else "Keep forever")
        add("Encryption" to if (rule.encryptionEnabled) buildString {
            append("On (.enc files, AES-256-GCM)")
            if (rule.encryptFilenames) append(" · hidden file names")
            if (rule.encryptFolderNames) append(" · hidden folder names")
            if (rule.padEncryptedSizes) append(" · padded sizes")
        } else "Off")
        add("Rule state" to if (rule.enabled) "Enabled" else "Disabled")
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            rows.forEachIndexed { index, (label, value) ->
                Column {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodyMedium)
                    if (index != rows.lastIndex) Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

/**
 * Queries battery-optimization exemption with an explicit API 23+ guard
 * (minSdk is 26; lint suppression documents the defensive guard requested by
 * AUTO-08). Returns null when the platform query is unavailable/fails.
 */
@SuppressLint("ObsoleteSdkInt")
private fun batteryOptimizationExempt(context: Context, powerManager: PowerManager?): Boolean? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && powerManager != null) {
        runCatching { powerManager.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
    } else {
        null
    }

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** User-visible local source summary (MediaStore label for media rules, otherwise SAF label). */
private fun localSourceLabel(rule: FolderRule): String =
    rule.mediaStoreSource?.displayLabel ?: rule.localLabel

/** Releases a persisted SAF tree grant; safe to call when none exists (MediaStore sentinels are not SAF grants). */
private fun releasePersistedGrant(context: android.content.Context, treeUri: String) {
    if (MediaStoreSource.fromTreeUri(treeUri) != null) return
    runCatching {
        context.contentResolver.releasePersistableUriPermission(
            treeUri.toUri(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
    }
}

/**
 * Pure preservation helpers for UI saves (JVM unit-testable): settings/rule
 * forms only edit their visible legacy fields, so scheduling/condition fields
 * introduced by the flexible-schedule phase must be carried through via
 * existing values (copy) instead of resetting to defaults.
 */
internal object FormPreservation {

    /** Canonical editable Settings form values derived from persisted settings. */
    data class SettingsFormState(
        val scheduleHours: Int,
        val networkMode: NetworkMode,
        val chargingOnly: Boolean,
        val minBatteryText: String,
        val themeMode: ThemeMode,
        val scheduleDraft: ScheduleFormUi.ScheduleDraft,
        val conditionDraft: ConditionFormUi.ConditionDraft,
        val appLockEnabled: Boolean = false,
        val appLockTimeoutSeconds: Int = 60,
        val appLockOnScreenOff: Boolean = false,
        val logRedactionLevel: String = "NONE",
        val hideNotificationContent: Boolean = false,
        val automationPluginsEnabled: Boolean = false,
        val massDeleteMaxPercentText: String = "25",
        val massDeleteMaxCountText: String = "50",
        val massDeleteMinCountText: String = "5",
        val uploadLimitText: String = "0",
        val downloadLimitText: String = "0",
        val meteredUploadLimitText: String = "0",
        val meteredDownloadLimitText: String = "0",
        val localHashCacheEnabled: Boolean = false,
        val verifyRemoteContent: Boolean = false,
    )

    /** Canonical form state after a save (normalizes raw draft input). */
    fun settingsFormState(settings: AppSettings): SettingsFormState = SettingsFormState(
        scheduleHours = settings.scheduleHours,
        networkMode = settings.networkMode,
        chargingOnly = settings.chargingOnly,
        minBatteryText = settings.minBatteryPercent.toString(),
        themeMode = settings.themeMode,
        scheduleDraft = ScheduleFormUi.fromSpec(settings.scheduleSpec, 0),
        conditionDraft = ConditionFormUi.draftFromSettings(settings),
        appLockEnabled = settings.appLockEnabled,
        appLockTimeoutSeconds = settings.appLockTimeoutSeconds,
        appLockOnScreenOff = settings.appLockOnScreenOff,
        logRedactionLevel = SecurityUi.redactionLevelName(settings),
        hideNotificationContent = settings.hideNotificationContent,
        automationPluginsEnabled = settings.automationPluginsEnabled,
        massDeleteMaxPercentText = settings.massDeleteMaxPercent.toString(),
        massDeleteMaxCountText = settings.massDeleteMaxCount.toString(),
        massDeleteMinCountText = settings.massDeleteMinCountForPercent.toString(),
        uploadLimitText = settings.uploadLimitKiBps.toString(),
        downloadLimitText = settings.downloadLimitKiBps.toString(),
        meteredUploadLimitText = settings.meteredUploadLimitKiBps.toString(),
        meteredDownloadLimitText = settings.meteredDownloadLimitKiBps.toString(),
        localHashCacheEnabled = settings.localHashCacheEnabled,
        verifyRemoteContent = settings.verifyRemoteContent,
    )

    /**
     * Decides whether a change in persisted settings came from outside the
     * Settings form (for example a configuration import) and must rebase the
     * drafts/baseline. A normal own-save emission matches the already-rebased
     * baseline and does nothing (no loops); unchanged lastSeen values do
     * nothing; an external change reports whether local edits were discarded
     * so the UI can notify the user safely.
     */
    data class ExternalSettingsRebase(
        val rebase: Boolean,
        val discardedEdits: Boolean,
    )

    fun reconcileExternalSettingsChange(
        persistedSettings: AppSettings,
        lastSeenPersistedSettings: AppSettings,
        formBaseline: AppSettings,
        formDirty: Boolean,
    ): ExternalSettingsRebase = when {
        persistedSettings == lastSeenPersistedSettings -> ExternalSettingsRebase(false, false)
        persistedSettings == formBaseline -> ExternalSettingsRebase(false, false)
        else -> ExternalSettingsRebase(rebase = true, discardedEdits = formDirty)
    }

    /** Dirty comparison against canonical saved settings only. */
    fun isSettingsFormDirty(state: SettingsFormState, baseline: AppSettings): Boolean =
        state.scheduleHours != baseline.scheduleHours ||
            state.networkMode != baseline.networkMode ||
            state.chargingOnly != baseline.chargingOnly ||
            state.minBatteryText.trim() != baseline.minBatteryPercent.toString() ||
            state.themeMode != baseline.themeMode ||
            state.scheduleDraft != ScheduleFormUi.fromSpec(baseline.scheduleSpec, 0) ||
            state.conditionDraft != ConditionFormUi.draftFromSettings(baseline) ||
            state.appLockEnabled != baseline.appLockEnabled ||
            state.appLockTimeoutSeconds != baseline.appLockTimeoutSeconds ||
            state.appLockOnScreenOff != baseline.appLockOnScreenOff ||
            SecurityUi.parseRedactionLevel(state.logRedactionLevel) !=
            SecurityUi.parseRedactionLevel(baseline.logRedactionLevel) ||
            state.hideNotificationContent != baseline.hideNotificationContent ||
            state.automationPluginsEnabled != baseline.automationPluginsEnabled ||
            state.massDeleteMaxPercentText.trim() != baseline.massDeleteMaxPercent.toString() ||
            state.massDeleteMaxCountText.trim() != baseline.massDeleteMaxCount.toString() ||
            state.massDeleteMinCountText.trim() != baseline.massDeleteMinCountForPercent.toString() ||
            state.uploadLimitText.trim() != baseline.uploadLimitKiBps.toString() ||
            state.downloadLimitText.trim() != baseline.downloadLimitKiBps.toString() ||
            state.meteredUploadLimitText.trim() != baseline.meteredUploadLimitKiBps.toString() ||
            state.meteredDownloadLimitText.trim() != baseline.meteredDownloadLimitKiBps.toString() ||
            state.localHashCacheEnabled != baseline.localHashCacheEnabled ||
            state.verifyRemoteContent != baseline.verifyRemoteContent

    data class PerFolderDraftReset(
        val scheduleDraft: ScheduleFormUi.ScheduleDraft,
        val conditionDraft: ConditionFormUi.ConditionDraft,
        val discardedSchedule: Boolean,
        val discardedConditions: Boolean,
    )

    /**
     * When per-folder conditions are toggled off, hidden schedule/condition
     * drafts are rebased to the saved baseline (priority stays visible and is
     * preserved) and report whether edits were discarded so the UI can warn
     * instead of silently losing or saving-without-applying them.
     */
    fun reconcilePerFolderDrafts(
        perFolderConditions: Boolean,
        scheduleDraft: ScheduleFormUi.ScheduleDraft,
        conditionDraft: ConditionFormUi.ConditionDraft,
        baselineScheduleDraft: ScheduleFormUi.ScheduleDraft,
        baselineConditionDraft: ConditionFormUi.ConditionDraft,
    ): PerFolderDraftReset {
        if (perFolderConditions) {
            return PerFolderDraftReset(scheduleDraft, conditionDraft, false, false)
        }
        val hiddenScheduleChanged =
            scheduleDraft.copy(priorityText = baselineScheduleDraft.priorityText) != baselineScheduleDraft
        val conditionsChanged = conditionDraft != baselineConditionDraft
        return PerFolderDraftReset(
            scheduleDraft = if (hiddenScheduleChanged) {
                baselineScheduleDraft.copy(priorityText = scheduleDraft.priorityText)
            } else {
                scheduleDraft
            },
            conditionDraft = if (conditionsChanged) baselineConditionDraft else conditionDraft,
            discardedSchedule = hiddenScheduleChanged,
            discardedConditions = conditionsChanged,
        )
    }

    /**
     * Legacy/connection/notification per-folder form fields. Notification
     * switches live inside the same "Per-folder schedule, connection &
     * notifications" block as the rest, so they follow the same hidden-field
     * semantics: edits discarded on toggle-off, ignored while dirty-checking
     * with folder-specific conditions off, and saves keep stored values.
     */
    data class PerFolderConditionFields(
        val scheduleHours: Int = 0,
        val networkMode: NetworkMode = NetworkMode.WIFI_ONLY,
        val allowedWifiText: String = "",
        val syncOnRoaming: Boolean = false,
        val chargingOnly: Boolean = false,
        val minBatteryText: String = "0",
        val notifySuccess: Boolean = true,
        val notifyChanges: Boolean = true,
        val notifyErrors: Boolean = true,
    )

    fun perFolderConditionFields(rule: FolderRule?): PerFolderConditionFields =
        PerFolderConditionFields(
            scheduleHours = rule?.scheduleHours ?: 0,
            networkMode = rule?.networkMode ?: NetworkMode.WIFI_ONLY,
            allowedWifiText = rule?.allowedWifiNames?.joinToString(", ") ?: "",
            syncOnRoaming = rule?.syncOnRoaming ?: false,
            chargingOnly = rule?.chargingOnly ?: false,
            minBatteryText = (rule?.minBatteryPercent ?: 0).toString(),
            notifySuccess = rule?.notifySuccess ?: true,
            notifyChanges = rule?.notifyChanges ?: true,
            notifyErrors = rule?.notifyErrors ?: true,
        )

    /** Values used for dirty checks/save candidates: hidden per-folder fields keep baseline. */
    fun resolvedPerFolderConditionFields(
        perFolderConditions: Boolean,
        fields: PerFolderConditionFields,
        baseline: PerFolderConditionFields,
    ): PerFolderConditionFields = if (perFolderConditions) fields else baseline

    data class PerFolderFieldsReset(
        val fields: PerFolderConditionFields,
        val discardedFields: Boolean,
    )

    /**
     * Toggling folder-specific conditions off rebases every hidden legacy
     * schedule/connection/notification field to the stored baseline and reports
     * whether anything was discarded. Priority is not part of this block and
     * stays untouched.
     */
    fun reconcilePerFolderConditionFields(
        perFolderConditions: Boolean,
        fields: PerFolderConditionFields,
        baseline: PerFolderConditionFields,
    ): PerFolderFieldsReset {
        if (perFolderConditions) return PerFolderFieldsReset(fields, false)
        val changed = fields != baseline
        return PerFolderFieldsReset(
            fields = if (changed) baseline else fields,
            discardedFields = changed,
        )
    }

    /** Snapshot schedule draft for dirty checks (hidden fields ignored while off). */
    fun scheduleDraftForDirty(
        scheduleDraft: ScheduleFormUi.ScheduleDraft,
        baselineScheduleDraft: ScheduleFormUi.ScheduleDraft,
        perFolderConditions: Boolean,
    ): ScheduleFormUi.ScheduleDraft = if (perFolderConditions) {
        scheduleDraft
    } else {
        baselineScheduleDraft.copy(priorityText = scheduleDraft.priorityText)
    }

    /** Snapshot condition draft for dirty checks (ignored while per-folder off). */
    fun conditionDraftForDirty(
        conditionDraft: ConditionFormUi.ConditionDraft,
        baselineConditionDraft: ConditionFormUi.ConditionDraft,
        perFolderConditions: Boolean,
    ): ConditionFormUi.ConditionDraft =
        if (perFolderConditions) conditionDraft else baselineConditionDraft

    fun preserveSettings(
        existing: AppSettings,
        scheduleHours: Int,
        networkMode: NetworkMode,
        chargingOnly: Boolean,
        minBatteryPercent: Int,
        themeMode: ThemeMode,
        scheduleSpec: ScheduleSpec? = existing.scheduleSpec,
        allowEthernet: Boolean = existing.allowEthernet,
        allowUsb: Boolean = existing.allowUsb,
        allowVpn: Boolean = existing.allowVpn,
        pauseInPowerSave: Boolean = existing.pauseInPowerSave,
        pauseOnThermalStress: Boolean = existing.pauseOnThermalStress,
        minNetworkSpeedKbps: Int = existing.minNetworkSpeedKbps,
        appLockEnabled: Boolean = existing.appLockEnabled,
        appLockTimeoutSeconds: Int = existing.appLockTimeoutSeconds,
        appLockOnScreenOff: Boolean = existing.appLockOnScreenOff,
        logRedactionLevel: String = existing.logRedactionLevel,
        hideNotificationContent: Boolean = existing.hideNotificationContent,
        automationPluginsEnabled: Boolean = existing.automationPluginsEnabled,
        massDeleteMaxPercent: Int = existing.massDeleteMaxPercent,
        massDeleteMaxCount: Int = existing.massDeleteMaxCount,
        massDeleteMinCountForPercent: Int = existing.massDeleteMinCountForPercent,
        uploadLimitKiBps: Int = existing.uploadLimitKiBps,
        downloadLimitKiBps: Int = existing.downloadLimitKiBps,
        meteredUploadLimitKiBps: Int = existing.meteredUploadLimitKiBps,
        meteredDownloadLimitKiBps: Int = existing.meteredDownloadLimitKiBps,
        localHashCacheEnabled: Boolean = existing.localHashCacheEnabled,
        verifyRemoteContent: Boolean = existing.verifyRemoteContent,
    ): AppSettings = existing.copy(
        scheduleHours = scheduleHours,
        networkMode = networkMode,
        chargingOnly = chargingOnly,
        minBatteryPercent = minBatteryPercent,
        themeMode = themeMode,
        scheduleSpec = scheduleSpec,
        allowEthernet = allowEthernet,
        allowUsb = allowUsb,
        allowVpn = allowVpn,
        pauseInPowerSave = pauseInPowerSave,
        pauseOnThermalStress = pauseOnThermalStress,
        minNetworkSpeedKbps = minNetworkSpeedKbps,
        appLockEnabled = appLockEnabled,
        appLockTimeoutSeconds = appLockTimeoutSeconds,
        appLockOnScreenOff = appLockOnScreenOff,
        logRedactionLevel = logRedactionLevel,
        hideNotificationContent = hideNotificationContent,
        automationPluginsEnabled = automationPluginsEnabled,
        massDeleteMaxPercent = massDeleteMaxPercent,
        massDeleteMaxCount = massDeleteMaxCount,
        massDeleteMinCountForPercent = massDeleteMinCountForPercent,
        uploadLimitKiBps = uploadLimitKiBps,
        downloadLimitKiBps = downloadLimitKiBps,
        meteredUploadLimitKiBps = meteredUploadLimitKiBps,
        meteredDownloadLimitKiBps = meteredDownloadLimitKiBps,
        localHashCacheEnabled = localHashCacheEnabled,
        verifyRemoteContent = verifyRemoteContent,
    )

    /**
     * Carries flexible-schedule/condition fields through saves. When
     * [updateSchedulingFields] is false (legacy callers/tests) the existing
     * stored values win; the Phase 3b form edits all of them and passes true
     * so candidate values are kept (unknown fields still come from candidate).
     *
     * DAV-02 S6: [updateSyncCollection] is only true for the canonical rule
     * form save (which now has a visible opt-in toggle); legacy callers
     * and tests that never edit that field keep the stored opt-in so an
     * unrelated save can never silently enable or disable sync-collection.
     * New rules ([existing] == null) always keep the candidate value.
     */
    fun preserveRuleSchedulingFields(
        candidate: FolderRule,
        existing: FolderRule?,
        updateSchedulingFields: Boolean = false,
        updateSyncCollection: Boolean = false,
    ): FolderRule {
        if (existing == null) return candidate
        val syncCollection = if (updateSyncCollection) {
            candidate.useSyncCollection
        } else {
            existing.useSyncCollection
        }
        if (updateSchedulingFields) {
            return candidate.copy(useSyncCollection = syncCollection)
        }
        return candidate.copy(
            scheduleSpec = existing.scheduleSpec,
            priority = existing.priority,
            allowEthernet = existing.allowEthernet,
            allowUsb = existing.allowUsb,
            allowVpn = existing.allowVpn,
            pauseInPowerSave = existing.pauseInPowerSave,
            pauseOnThermalStress = existing.pauseOnThermalStress,
            minNetworkSpeedKbps = existing.minNetworkSpeedKbps,
            allowMassDeletes = existing.allowMassDeletes,
            massDeleteMaxPercent = existing.massDeleteMaxPercent,
            massDeleteMaxCount = existing.massDeleteMaxCount,
            uploadLimitKiBps = existing.uploadLimitKiBps,
            downloadLimitKiBps = existing.downloadLimitKiBps,
            meteredUploadLimitKiBps = existing.meteredUploadLimitKiBps,
            meteredDownloadLimitKiBps = existing.meteredDownloadLimitKiBps,
            useSyncCollection = syncCollection,
        )
    }
}

internal val ScheduleDraftSaver = listSaver<ScheduleFormUi.ScheduleDraft, Any>(
    save = { draft -> ScheduleFormUi.encodeDraft(draft) },
    restore = { saved -> ScheduleFormUi.decodeDraft(saved) },
)

internal val ConditionDraftSaver = listSaver<ConditionFormUi.ConditionDraft, Any>(
    save = { draft -> ConditionFormUi.encodeDraft(draft) },
    restore = { saved -> ConditionFormUi.decodeDraft(saved) },
)

/**
 * Validates a schedule draft off the main thread, keyed on the stable draft
 * text/state. While a new draft is being checked, returns [ScheduleFormUi.buildQuick]
 * so non-cron field errors remain immediate and cron parsing/calendar scans
 * never run synchronously during composition or per keystroke.
 */
@Composable
private fun rememberScheduleBuild(draft: ScheduleFormUi.ScheduleDraft): ScheduleFormUi.ScheduleBuild {
    val state = remember {
        mutableStateOf<Pair<ScheduleFormUi.ScheduleDraft, ScheduleFormUi.ScheduleBuild>?>(null)
    }
    LaunchedEffect(draft) {
        val built = withContext(Dispatchers.Default) { draft.build() }
        state.value = draft to built
    }
    val ready = state.value
    return if (ready != null && ready.first == draft) {
        ready.second
    } else {
        ScheduleFormUi.buildQuick(draft)
    }
}

private data class FolderFormSnapshot(
    val name: String,
    val profileId: String,
    val localTreeUri: String,
    val localLabel: String,
    val mediaStoreSource: MediaStoreSource?,
    val mediaStoreDedupeByHash: Boolean,
    val remotePath: String,
    val mode: SyncMode,
    val includeText: String,
    val excludeText: String,
    val recursive: Boolean,
    val includeHidden: Boolean,
    val propagateEdits: Boolean,
    val verifyContents: Boolean,
    val propagateDeletions: Boolean,
    val allowWeakServerEtags: Boolean,
    val useSyncCollection: Boolean,
    val keepBothConflictCopies: Boolean,
    val allowMassDeletes: Boolean,
    val massDeletePercentText: String,
    val massDeleteCountText: String,
    val bandwidthUploadText: String,
    val bandwidthDownloadText: String,
    val bandwidthMeteredUploadText: String,
    val bandwidthMeteredDownloadText: String,
    val deleteDaysText: String,
    val trashDaysText: String,
    val encryption: Boolean,
    val encryptFilenames: Boolean,
    val padEncryptedSizes: Boolean,
    val encryptFolderNames: Boolean,
    val passphraseCleared: Boolean,
    val perFolderConditions: Boolean,
    val ruleScheduleHours: Int,
    val ruleNetworkMode: NetworkMode,
    val allowedWifiText: String,
    val syncOnRoaming: Boolean,
    val ruleChargingOnly: Boolean,
    val ruleMinBatteryText: String,
    val notifySuccess: Boolean,
    val notifyChanges: Boolean,
    val notifyErrors: Boolean,
    val enabled: Boolean,
    val filterDraft: FilterFormUi.AdvancedFilterDraft,
    val scheduleDraft: ScheduleFormUi.ScheduleDraft,
    val conditionDraft: ConditionFormUi.ConditionDraft,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderForm(
    store: Store,
    state: AppState,
    existing: FolderRule?,
    scope: CoroutineScope,
    busy: Boolean,
    onDone: () -> Unit,
    setStatus: (String) -> Unit,
    onSavingChange: (Boolean) -> Unit = {},
    onDirtyChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var profileId by rememberSaveable {
        mutableStateOf(existing?.profileId ?: state.profiles.firstOrNull()?.id ?: "")
    }
    var localTreeUri by rememberSaveable { mutableStateOf(existing?.localTreeUri ?: "") }
    var localLabel by rememberSaveable { mutableStateOf(existing?.localLabel ?: "") }
    var mediaStoreSource by rememberSaveable { mutableStateOf(existing?.mediaStoreSource) }
    var mediaStoreDedupeByHash by rememberSaveable {
        mutableStateOf(existing?.mediaStoreDedupeByHash ?: true)
    }
    var mediaPermissionRefresh by remember { mutableIntStateOf(0) }
    var mediaPermissionRequested by rememberSaveable { mutableStateOf(false) }
    var remotePath by rememberSaveable { mutableStateOf(existing?.remotePath ?: "") }
    var mode by rememberSaveable { mutableStateOf(existing?.mode ?: SyncMode.TWO_WAY) }
    var includeText by rememberSaveable { mutableStateOf(existing?.includeExtensions?.joinToString(",") ?: "") }
    var excludeText by rememberSaveable { mutableStateOf(existing?.excludeExtensions?.joinToString(",") ?: "") }
    val baselineFilterDraft = remember(existing?.id) {
        FilterFormUi.AdvancedFilterDraft.fromRule(existing)
    }
    var includePatternsText by rememberSaveable { mutableStateOf(baselineFilterDraft.includePatternsText) }
    var excludePatternsText by rememberSaveable { mutableStateOf(baselineFilterDraft.excludePatternsText) }
    var includeRegex by rememberSaveable { mutableStateOf(baselineFilterDraft.includeRegex) }
    var excludeRegex by rememberSaveable { mutableStateOf(baselineFilterDraft.excludeRegex) }
    var minSizeText by rememberSaveable { mutableStateOf(baselineFilterDraft.minSizeText) }
    var minSizeUnit by rememberSaveable { mutableStateOf(baselineFilterDraft.minSizeUnit) }
    var maxSizeText by rememberSaveable { mutableStateOf(baselineFilterDraft.maxSizeText) }
    var maxSizeUnit by rememberSaveable { mutableStateOf(baselineFilterDraft.maxSizeUnit) }
    var modifiedAfterText by rememberSaveable { mutableStateOf(baselineFilterDraft.modifiedAfterText) }
    var modifiedBeforeText by rememberSaveable { mutableStateOf(baselineFilterDraft.modifiedBeforeText) }
    var advancedExpanded by rememberSaveable {
        mutableStateOf(baselineFilterDraft.configuredCount() > 0)
    }
    var testPath by rememberSaveable { mutableStateOf("") }
    var testSizeText by rememberSaveable { mutableStateOf("") }
    var testSizeUnit by rememberSaveable { mutableStateOf(FilterFormUi.SizeUnit.BYTES) }
    var testDateText by rememberSaveable { mutableStateOf("") }
    var testResult by rememberSaveable { mutableStateOf<String?>(null) }
    var lastTemplateId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingTemplate by remember { mutableStateOf<RuleTemplatesUi.RuleTemplate?>(null) }
    var recursive by rememberSaveable { mutableStateOf(existing?.recursive ?: true) }
    var includeHidden by rememberSaveable { mutableStateOf(existing?.includeHidden ?: false) }
    var propagateEdits by rememberSaveable { mutableStateOf(existing?.propagateEdits ?: false) }
    var verifyContents by rememberSaveable {
        mutableStateOf(existing?.let { it.propagateEdits && it.verifyContents } ?: false)
    }
    var propagateDeletions by rememberSaveable { mutableStateOf(existing?.propagateDeletions ?: false) }
    var allowWeakServerEtags by rememberSaveable { mutableStateOf(existing?.allowWeakServerEtags ?: false) }
    var useSyncCollection by rememberSaveable(existing?.id) {
        mutableStateOf(SyncCollectionUi.initialEnabled(existing))
    }
    var keepBothConflictCopies by rememberSaveable { mutableStateOf(existing?.keepBothConflictCopies ?: false) }
    var allowMassDeletes by rememberSaveable { mutableStateOf(existing?.allowMassDeletes ?: false) }
    var massDeletePercentText by rememberSaveable {
        mutableStateOf(existing?.massDeleteMaxPercent?.toString() ?: "")
    }
    var massDeleteCountText by rememberSaveable {
        mutableStateOf(existing?.massDeleteMaxCount?.toString() ?: "")
    }
    val baselineBandwidthFields = remember(existing?.id) {
        BandwidthUi.ruleOverrideFields(existing)
    }
    var bandwidthUploadText by rememberSaveable(existing?.id) {
        mutableStateOf(baselineBandwidthFields.uploadText)
    }
    var bandwidthDownloadText by rememberSaveable(existing?.id) {
        mutableStateOf(baselineBandwidthFields.downloadText)
    }
    var bandwidthMeteredUploadText by rememberSaveable(existing?.id) {
        mutableStateOf(baselineBandwidthFields.meteredUploadText)
    }
    var bandwidthMeteredDownloadText by rememberSaveable(existing?.id) {
        mutableStateOf(baselineBandwidthFields.meteredDownloadText)
    }
    var deleteDaysText by rememberSaveable { mutableStateOf((existing?.deleteAfterDays ?: 0).toString()) }
    var trashDaysText by rememberSaveable { mutableStateOf((existing?.trashRetentionDays ?: 30).toString()) }
    var encryption by rememberSaveable { mutableStateOf(existing?.encryptionEnabled ?: false) }
    var encryptFilenames by rememberSaveable { mutableStateOf(existing?.encryptFilenames ?: false) }
    var padEncryptedSizes by rememberSaveable { mutableStateOf(existing?.padEncryptedSizes ?: false) }
    var encryptFolderNames by rememberSaveable { mutableStateOf(existing?.encryptFolderNames ?: false) }
    var perFolderConditions by rememberSaveable { mutableStateOf(existing?.perFolderConditions ?: false) }
    val baselineRuleScheduleDraft = remember(existing?.id) {
        ScheduleFormUi.fromSpec(existing?.scheduleSpec, existing?.priority ?: 0)
    }
    val baselineRuleConditionDraft = remember(existing?.id) {
        ConditionFormUi.draftFromRule(existing)
    }
    val baselineRuleConditionFields = remember(existing?.id) {
        FormPreservation.perFolderConditionFields(existing)
    }
    var ruleScheduleHours by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.scheduleHours)
    }
    var ruleScheduleDraft by rememberSaveable(stateSaver = ScheduleDraftSaver) {
        mutableStateOf(baselineRuleScheduleDraft)
    }
    var ruleNetworkMode by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.networkMode)
    }
    var allowedWifiText by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.allowedWifiText)
    }
    var syncOnRoaming by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.syncOnRoaming)
    }
    var ruleChargingOnly by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.chargingOnly)
    }
    var ruleMinBatteryText by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.minBatteryText)
    }
    var ruleConditionDraft by rememberSaveable(stateSaver = ConditionDraftSaver) {
        mutableStateOf(baselineRuleConditionDraft)
    }
    var notifySuccess by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.notifySuccess)
    }
    var notifyChanges by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.notifyChanges)
    }
    var notifyErrors by rememberSaveable {
        mutableStateOf(baselineRuleConditionFields.notifyErrors)
    }
    var step by rememberSaveable(existing?.id) { mutableStateOf(0) }
    var serverQuery by rememberSaveable { mutableStateOf("") }
    // Passphrases are deliberately NOT saveable (never in the saved-state Bundle).
    var passphrase by remember { mutableStateOf("") }
    var passphraseConfirm by remember { mutableStateOf("") }
    // True once the user confirmed turning encryption off on an existing
    // encrypted rule: the stored passphrase must no longer be kept/reused
    // if they toggle encryption back on before saving.
    var passphraseCleared by rememberSaveable {
        mutableStateOf(existing?.encryptionEnabled == true && existing.encryptedPassphrase.isEmpty())
    }
    var enabled by rememberSaveable { mutableStateOf(existing?.enabled ?: true) }
    var showDisableEncryptionConfirm by remember { mutableStateOf(false) }
    var showPassphraseChangeConfirm by remember { mutableStateOf(false) }
    var showCancelConfirm by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var folderAccessWarning by rememberSaveable { mutableStateOf<String?>(null) }
    var remotePickerOpen by rememberSaveable { mutableStateOf(false) }
    val selectedProfile = state.profiles.firstOrNull { it.id == profileId }
    val selectedProfilePassword: String? = remember(selectedProfile?.id, selectedProfile?.encryptedPassword) {
        selectedProfile?.takeIf { it.encryptedPassword.isNotEmpty() }
            ?.let { KeystoreCrypto.tryDecrypt(it.encryptedPassword, "profile:${it.id}:password").getOrNull() }
    }
    val remoteBrowseProblem: String? = when {
        selectedProfile == null -> "Pick a server to browse its folders."
        selectedProfile.encryptedPassword.isEmpty() ->
            "Save the server password first (Servers → Edit) to browse folders."
        selectedProfilePassword == null ->
            "The stored server password cannot be read on this device — re-enter it in Servers."
        else -> null
    }

    // Stored secrets are device-bound; if the Keystore key was lost the old
    // passphrase is unusable and a new one must be entered.
    val storedPassphrase: String? = remember(existing?.id, existing?.encryptedPassphrase, existing?.encryptionEnabled) {
        if (existing != null && existing.encryptionEnabled && existing.encryptedPassphrase.isNotEmpty()) {
            KeystoreCrypto.tryDecrypt(existing.encryptedPassphrase, "rule:${existing.id}:passphrase").getOrNull()
        } else null
    }
    val storedUnreadable = existing != null && existing.encryptionEnabled &&
        existing.encryptedPassphrase.isNotEmpty() && storedPassphrase == null
    val hasStoredPassphrase = existing?.encryptionEnabled == true &&
        existing.encryptedPassphrase.isNotEmpty() && storedPassphrase != null && !passphraseCleared

    LaunchedEffect(saving) { onSavingChange(saving) }

    // Persisted SAF grants taken while editing are released on discard if no
    // saved rule uses them (avoids leaking grants until the system cap). The
    // list is saveable so rotation does not forget tracked grants; disposal
    // during a configuration change must NOT release them.
    var pendingGrants by rememberSaveable { mutableStateOf(listOf<String>()) }
    val savedTrees by rememberUpdatedState(state.rules.map { it.localTreeUri }.toSet())
    val hostActivity = context.findActivity()
    fun releasePendingGrants() {
        pendingGrants.forEach { uri ->
            if (uri != existing?.localTreeUri && uri !in savedTrees) releasePersistedGrant(context, uri)
        }
        pendingGrants = emptyList()
    }
    DisposableEffect(Unit) {
        onDispose {
            if (hostActivity?.isChangingConfigurations != true) {
                pendingGrants.forEach { uri ->
                    if (uri != existing?.localTreeUri && uri !in savedTrees) {
                        releasePersistedGrant(context, uri)
                    }
                }
            }
        }
    }

    // AUTO-09 runtime permission flow for MediaStore photo/video rules.
    val formLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(formLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) mediaPermissionRefresh++
        }
        formLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { formLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun isMediaPermissionPermanentlyDenied(source: MediaStoreSource): Boolean {
        if (!mediaPermissionRequested) return false
        val activity = context.findActivity() ?: return false
        val required = MediaStorePermissions.required(Build.VERSION.SDK_INT, source)
        return required.isNotEmpty() && required.none { permission ->
            runCatching { activity.shouldShowRequestPermissionRationale(permission) }.getOrDefault(false)
        }
    }
    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        mediaPermissionRefresh++
        val source = mediaStoreSource
        if (source != null) {
            val state = MediaStorePermissions.accessState(context, source)
            MediaStorePermissions.deniedResultMessage(
                state,
                isMediaPermissionPermanentlyDenied(source),
            )?.let { setStatus(it) }
        }
    }
    val permissionSource = mediaStoreSource
    val mediaPermissionState = remember(permissionSource, mediaPermissionRefresh) {
        permissionSource?.let { MediaStorePermissions.accessState(context, it) }
            ?: MediaStorePermissions.Access.FULL
    }
    val mediaPermissionsGranted = mediaPermissionState == MediaStorePermissions.Access.FULL
    val mediaPermissionPermanentlyDenied = remember(
        permissionSource, mediaPermissionRefresh, mediaPermissionRequested,
    ) {
        permissionSource?.let { source ->
            mediaPermissionState != MediaStorePermissions.Access.FULL &&
                isMediaPermissionPermanentlyDenied(source)
        } ?: false
    }
    fun openAppSettings() {
        runCatching {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(MediaStorePermissions.appSettingsDataUri(context.packageName).toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            setStatus("Could not open app settings — open App info manually.")
        }
    }
    fun requestMediaPermissions(source: MediaStoreSource) {
        if (MediaStorePermissions.hasFullAccess(context, source)) return
        mediaPermissionRequested = true
        val requested = MediaStorePermissions.requestPermissions(Build.VERSION.SDK_INT, source)
        if (requested.isNotEmpty()) {
            runCatching { mediaPermissionLauncher.launch(requested.toTypedArray()) }
        }
    }
    fun selectLocalSource(source: MediaStoreSource?) {
        if (source == null) {
            if (MediaStoreSource.fromTreeUri(localTreeUri) != null) {
                localTreeUri = ""
                localLabel = ""
            }
            mediaStoreSource = null
            folderAccessWarning = null
        } else {
            mediaStoreSource = source
            localTreeUri = source.treeUri
            localLabel = source.displayLabel
            folderAccessWarning = null
            requestMediaPermissions(source)
        }
        lastTemplateId = null
        testResult = null
    }

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            var readOnly = false
            var persisted = runCatching {
                context.contentResolver.takePersistableUriPermission(uri, readWrite)
            }.isSuccess
            if (!persisted) {
                persisted = runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.isSuccess
                readOnly = persisted
            }
            when {
                !persisted -> {
                    val msg = "This provider would not grant lasting access — sync may stop working " +
                        "after a reboot. Use a folder under Internal storage."
                    folderAccessWarning = msg
                    setStatus("Folder picked, but lasting access was refused.")
                }
                readOnly -> {
                    val msg = "Read-only access: uploads and two-way sync will fail. " +
                        "Pick a folder that allows writing (e.g. under Internal storage)."
                    folderAccessWarning = msg
                    setStatus("Folder picked with read-only access.")
                }
                else -> folderAccessWarning = null
            }
            val newUri = uri.toString()
            if (newUri != localTreeUri) pendingGrants = (pendingGrants + newUri).distinct()
            localTreeUri = newUri
            localLabel = DocumentFile.fromTreeUri(context, uri)?.name
                ?: uri.lastPathSegment ?: "folder"
            mediaStoreSource = null
            lastTemplateId = null
            testResult = null
        }
    }

    val parsedInclude = ExtensionFilter.parseExtensionList(includeText)
    val parsedExclude = ExtensionFilter.parseExtensionList(excludeText)
    val filterDraft = FilterFormUi.AdvancedFilterDraft(
        includePatternsText = includePatternsText,
        excludePatternsText = excludePatternsText,
        includeRegex = includeRegex,
        excludeRegex = excludeRegex,
        minSizeText = minSizeText,
        minSizeUnit = minSizeUnit,
        maxSizeText = maxSizeText,
        maxSizeUnit = maxSizeUnit,
        modifiedAfterText = modifiedAfterText,
        modifiedBeforeText = modifiedBeforeText,
        initialModifiedAfterText = baselineFilterDraft.initialModifiedAfterText,
        initialModifiedBeforeText = baselineFilterDraft.initialModifiedBeforeText,
        storedModifiedAfterEpochMs = baselineFilterDraft.storedModifiedAfterEpochMs,
        storedModifiedBeforeEpochMs = baselineFilterDraft.storedModifiedBeforeEpochMs,
    )
    val filterBuild = filterDraft.buildFilter(parsedInclude, parsedExclude)
    val filterErrors = filterBuild.errors
    val filterValid = filterErrors.isEmpty()
    val currentFilter = filterBuild.filter
    val deleteDays = deleteDaysText.trim().toIntOrNull()
    val trashDays = trashDaysText.trim().toIntOrNull()
    val massDeleteValidation = SafetyUi.validateRuleOverrides(massDeletePercentText, massDeleteCountText)
    val bandwidthOverrideValidation = BandwidthUi.validateRuleOverrides(
        bandwidthUploadText,
        bandwidthDownloadText,
        bandwidthMeteredUploadText,
        bandwidthMeteredDownloadText,
    )
    val ruleMinBattery = ruleMinBatteryText.trim().toIntOrNull()
    val ruleScheduleBuild = rememberScheduleBuild(ruleScheduleDraft)
    val ruleConditionBuild = remember(ruleConditionDraft) { ruleConditionDraft.build() }
    val ruleConditionFields = FormPreservation.PerFolderConditionFields(
        scheduleHours = ruleScheduleHours,
        networkMode = ruleNetworkMode,
        allowedWifiText = allowedWifiText,
        syncOnRoaming = syncOnRoaming,
        chargingOnly = ruleChargingOnly,
        minBatteryText = ruleMinBatteryText,
        notifySuccess = notifySuccess,
        notifyChanges = notifyChanges,
        notifyErrors = notifyErrors,
    )
    val resolvedRuleConditionFields = FormPreservation.resolvedPerFolderConditionFields(
        perFolderConditions,
        ruleConditionFields,
        baselineRuleConditionFields,
    )
    val ruleScheduleErrors = if (perFolderConditions) {
        ruleScheduleBuild.errors
    } else {
        listOfNotNull(ruleScheduleBuild.priorityError)
    }
    val ruleConditionErrors = if (perFolderConditions) ruleConditionBuild.errors else emptyList()
    val previewNowMs = rememberTimeBucketMs()
    val previewLastActualRunMs = remember(state.logs, existing?.id, previewNowMs) {
        existing?.let { existingRule ->
            SyncPresentation.latestActualRunForRule(state.logs, existingRule.id, previewNowMs)?.timestampEpochMs
        }
    }
    val draftScheduleSummary = when {
        !perFolderConditions -> {
            val base = ScheduleFormUi.globalScheduleSummary(state.settings)
            val prefixed = if (state.settings.scheduleSpec != null || state.settings.scheduleHours > 0) {
                "App schedule: $base"
            } else {
                base
            }
            val priorityLabel = ScheduleFormUi.formatPriority(ruleScheduleBuild.priority)
            if (priorityLabel.isEmpty()) prefixed else "$prefixed · $priorityLabel"
        }
        ruleScheduleDraft.enabled -> when {
            ruleScheduleBuild.cronPending -> "Checking schedule…"
            ruleScheduleBuild.spec != null -> ScheduleFormUi.summary(
                ruleScheduleBuild.spec,
                ruleScheduleHours,
                ruleScheduleBuild.priority,
            )
            else -> "Advanced schedule (fix errors)"
        }
        else -> ScheduleFormUi.summary(null, ruleScheduleHours, ruleScheduleBuild.priority)
    }
    val ruleAllowedWifi = allowedWifiText.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val newPassphraseRequired = encryption && !hasStoredPassphrase
    val passphraseError: String? = when {
        !encryption -> null
        passphrase.isNotBlank() && passphrase != passphraseConfirm -> "Passphrases do not match"
        passphrase.isNotBlank() -> PassphrasePolicy.validate(passphrase)
        newPassphraseRequired && passphraseConfirm.isNotEmpty() -> "Enter the passphrase above"
        newPassphraseRequired -> null // shown on save attempt / hint below
        else -> null
    }
    val passphraseChanged = encryption && passphrase.isNotBlank() && passphrase != storedPassphrase

    val baselineSnapshot = remember(existing?.id) {
        val baseFilter = FilterFormUi.AdvancedFilterDraft.fromRule(existing)
        FolderFormSnapshot(
            name = existing?.name ?: "",
            profileId = existing?.profileId ?: state.profiles.firstOrNull()?.id ?: "",
            localTreeUri = existing?.localTreeUri ?: "",
            localLabel = existing?.localLabel ?: "",
            mediaStoreSource = existing?.mediaStoreSource,
            mediaStoreDedupeByHash = existing?.mediaStoreDedupeByHash ?: true,
            remotePath = existing?.remotePath ?: "",
            mode = existing?.mode ?: SyncMode.TWO_WAY,
            includeText = existing?.includeExtensions?.joinToString(",") ?: "",
            excludeText = existing?.excludeExtensions?.joinToString(",") ?: "",
            recursive = existing?.recursive ?: true,
            includeHidden = existing?.includeHidden ?: false,
            propagateEdits = existing?.propagateEdits ?: false,
            verifyContents = existing?.let { it.propagateEdits && it.verifyContents } ?: false,
            propagateDeletions = existing?.propagateDeletions ?: false,
            allowWeakServerEtags = existing?.allowWeakServerEtags ?: false,
            useSyncCollection = SyncCollectionUi.initialEnabled(existing),
            keepBothConflictCopies = existing?.keepBothConflictCopies ?: false,
            allowMassDeletes = existing?.allowMassDeletes ?: false,
            massDeletePercentText = existing?.massDeleteMaxPercent?.toString() ?: "",
            massDeleteCountText = existing?.massDeleteMaxCount?.toString() ?: "",
            bandwidthUploadText = baselineBandwidthFields.uploadText,
            bandwidthDownloadText = baselineBandwidthFields.downloadText,
            bandwidthMeteredUploadText = baselineBandwidthFields.meteredUploadText,
            bandwidthMeteredDownloadText = baselineBandwidthFields.meteredDownloadText,
            deleteDaysText = (existing?.deleteAfterDays ?: 0).toString(),
            trashDaysText = (existing?.trashRetentionDays ?: 30).toString(),
            encryption = existing?.encryptionEnabled ?: false,
            encryptFilenames = existing?.encryptFilenames ?: false,
            padEncryptedSizes = existing?.padEncryptedSizes ?: false,
            encryptFolderNames = existing?.encryptFolderNames ?: false,
            passphraseCleared = existing?.encryptionEnabled == true && existing.encryptedPassphrase.isEmpty(),
            perFolderConditions = existing?.perFolderConditions ?: false,
            ruleScheduleHours = baselineRuleConditionFields.scheduleHours,
            ruleNetworkMode = baselineRuleConditionFields.networkMode,
            allowedWifiText = baselineRuleConditionFields.allowedWifiText,
            syncOnRoaming = baselineRuleConditionFields.syncOnRoaming,
            ruleChargingOnly = baselineRuleConditionFields.chargingOnly,
            ruleMinBatteryText = baselineRuleConditionFields.minBatteryText,
            notifySuccess = baselineRuleConditionFields.notifySuccess,
            notifyChanges = baselineRuleConditionFields.notifyChanges,
            notifyErrors = baselineRuleConditionFields.notifyErrors,
            enabled = existing?.enabled ?: true,
            filterDraft = baseFilter,
            scheduleDraft = baselineRuleScheduleDraft,
            conditionDraft = baselineRuleConditionDraft,
        )
    }
    val currentSnapshot = FolderFormSnapshot(
        name = name,
        profileId = profileId,
        localTreeUri = localTreeUri,
        localLabel = localLabel,
        mediaStoreSource = mediaStoreSource,
        mediaStoreDedupeByHash = mediaStoreDedupeByHash,
        remotePath = remotePath,
        mode = mode,
        includeText = includeText,
        excludeText = excludeText,
        recursive = recursive,
        includeHidden = includeHidden,
        propagateEdits = propagateEdits,
        verifyContents = verifyContents,
        propagateDeletions = propagateDeletions,
        allowWeakServerEtags = allowWeakServerEtags,
        useSyncCollection = useSyncCollection,
        keepBothConflictCopies = keepBothConflictCopies,
        allowMassDeletes = allowMassDeletes,
        massDeletePercentText = massDeletePercentText,
        massDeleteCountText = massDeleteCountText,
        bandwidthUploadText = bandwidthUploadText,
        bandwidthDownloadText = bandwidthDownloadText,
        bandwidthMeteredUploadText = bandwidthMeteredUploadText,
        bandwidthMeteredDownloadText = bandwidthMeteredDownloadText,
        deleteDaysText = deleteDaysText,
        trashDaysText = trashDaysText,
        encryption = encryption,
        encryptFilenames = encryptFilenames,
        padEncryptedSizes = padEncryptedSizes,
        encryptFolderNames = encryptFolderNames,
        passphraseCleared = passphraseCleared,
        perFolderConditions = perFolderConditions,
        ruleScheduleHours = resolvedRuleConditionFields.scheduleHours,
        ruleNetworkMode = resolvedRuleConditionFields.networkMode,
        allowedWifiText = resolvedRuleConditionFields.allowedWifiText,
        syncOnRoaming = resolvedRuleConditionFields.syncOnRoaming,
        ruleChargingOnly = resolvedRuleConditionFields.chargingOnly,
        ruleMinBatteryText = resolvedRuleConditionFields.minBatteryText,
        notifySuccess = resolvedRuleConditionFields.notifySuccess,
        notifyChanges = resolvedRuleConditionFields.notifyChanges,
        notifyErrors = resolvedRuleConditionFields.notifyErrors,
        enabled = enabled,
        filterDraft = filterDraft,
        scheduleDraft = FormPreservation.scheduleDraftForDirty(
            ruleScheduleDraft, baselineRuleScheduleDraft, perFolderConditions,
        ),
        conditionDraft = FormPreservation.conditionDraftForDirty(
            ruleConditionDraft, baselineRuleConditionDraft, perFolderConditions,
        ),
    )
    val dirty = currentSnapshot != baselineSnapshot || passphrase.isNotEmpty() || passphraseConfirm.isNotEmpty()
    LaunchedEffect(dirty) { onDirtyChange(dirty) }

    fun currentTemplateValues(): RuleTemplatesUi.FormValues = RuleTemplatesUi.FormValues(
        mode = mode,
        includeExtensionsText = includeText,
        excludeExtensionsText = excludeText,
        recursive = recursive,
        includeHidden = includeHidden,
        filterDraft = filterDraft,
        name = name,
        remotePath = remotePath,
        encryptionEnabled = encryption,
        scheduleHours = ruleScheduleHours,
        mediaStoreSource = mediaStoreSource,
        localTreeUri = localTreeUri,
        localLabel = localLabel,
        mediaStoreDedupeByHash = mediaStoreDedupeByHash,
        deleteDaysText = deleteDaysText,
        propagateEdits = propagateEdits,
        verifyContents = verifyContents && propagateEdits,
        propagateDeletions = propagateDeletions,
        keepBothConflictCopies = keepBothConflictCopies && mode == SyncMode.TWO_WAY,
        useSyncCollection = useSyncCollection,
    )

    fun clearTemplateSelection() {
        lastTemplateId = null
    }

    fun applyTemplateFields(template: RuleTemplatesUi.RuleTemplate) {
        val applied = RuleTemplatesUi.apply(template, currentTemplateValues())
        mode = applied.mode
        if (mode != SyncMode.TWO_WAY) keepBothConflictCopies = false
        includeText = applied.includeExtensionsText
        excludeText = applied.excludeExtensionsText
        recursive = applied.recursive
        includeHidden = applied.includeHidden
        includePatternsText = applied.filterDraft.includePatternsText
        excludePatternsText = applied.filterDraft.excludePatternsText
        includeRegex = applied.filterDraft.includeRegex
        excludeRegex = applied.filterDraft.excludeRegex
        minSizeText = applied.filterDraft.minSizeText
        minSizeUnit = applied.filterDraft.minSizeUnit
        maxSizeText = applied.filterDraft.maxSizeText
        maxSizeUnit = applied.filterDraft.maxSizeUnit
        modifiedAfterText = applied.filterDraft.modifiedAfterText
        modifiedBeforeText = applied.filterDraft.modifiedBeforeText
        mediaStoreSource = applied.mediaStoreSource
        localTreeUri = applied.localTreeUri
        localLabel = applied.localLabel
        mediaStoreDedupeByHash = applied.mediaStoreDedupeByHash
        deleteDaysText = applied.deleteDaysText
        propagateEdits = applied.propagateEdits
        verifyContents = applied.verifyContents && applied.propagateEdits
        propagateDeletions = applied.propagateDeletions
        useSyncCollection = SyncCollectionUi.templateValue(applied.useSyncCollection)
        keepBothConflictCopies = applied.keepBothConflictCopies && applied.mode == SyncMode.TWO_WAY
        if (applied.mediaStoreSource != null) {
            requestMediaPermissions(applied.mediaStoreSource)
        }
        testResult = null
        lastTemplateId = template.id
    }

    fun validateSourceStep(): Boolean {
        if (name.isBlank() || profileId.isBlank() || localTreeUri.isBlank()) {
            setStatus("Give the rule a name, pick a server and a local folder.")
            return false
        }
        val source = mediaStoreSource
        if (source != null && localTreeUri != source.treeUri) {
            setStatus("Local source mismatch — reselect the photo/video source.")
            return false
        }
        if (source == null && MediaStoreSource.fromTreeUri(localTreeUri) != null) {
            setStatus("Pick a SAF folder or choose a photo/video source.")
            return false
        }
        return true
    }

    fun validateConditionsStep(): Boolean {
        if (deleteDays == null || deleteDays < 0) {
            setStatus("Delete-after days must be a number ≥ 0 (0 = never).")
            return false
        }
        if (trashDays == null || trashDays < 0) {
            setStatus("Trash retention days must be a number ≥ 0 (0 = keep forever).")
            return false
        }
        if (!massDeleteValidation.valid) {
            setStatus("Fix the safety override errors: ${massDeleteValidation.firstError}")
            return false
        }
        if (!bandwidthOverrideValidation.valid) {
            setStatus("Fix the bandwidth override errors: ${bandwidthOverrideValidation.firstError}")
            return false
        }
        if (perFolderConditions && (ruleMinBattery == null || ruleMinBattery !in 0..100)) {
            setStatus("Per-folder minimum battery must be 0–100.")
            return false
        }
        if (perFolderConditions && ruleScheduleBuild.cronPending) {
            setStatus("Checking the cron schedule… try again in a moment.")
            return false
        }
        if (perFolderConditions && ruleScheduleErrors.isNotEmpty()) {
            setStatus("Fix the schedule errors: ${ruleScheduleErrors.first()}")
            return false
        }
        if (perFolderConditions && ruleConditionErrors.isNotEmpty()) {
            setStatus("Fix the connection condition errors: ${ruleConditionErrors.first()}")
            return false
        }
        if (!filterValid) {
            advancedExpanded = true
            setStatus("Fix the advanced filter errors: ${filterErrors.first()}")
            return false
        }
        if (encryption) {
            if (passphrase.isNotBlank() && passphrase != passphraseConfirm) {
                setStatus("Passphrases do not match.")
                return false
            }
            if (passphrase.isBlank() && !hasStoredPassphrase) {
                setStatus("Enter an encryption passphrase (at least ${PassphrasePolicy.MIN_LENGTH} characters) and confirm it.")
                return false
            }
            if (passphrase.isNotBlank()) {
                PassphrasePolicy.validate(passphrase)?.let { setStatus(it); return false }
            }
        }
        return true
    }

    fun trySave(confirmPassphraseChange: Boolean = false) {
        if (saving || busy) return
        // Snapshot everything before launching any coroutine.
        val nameV = name.trim()
        val profileV = profileId
        val treeV = localTreeUri
        val sourceV = mediaStoreSource
        val dedupeV = mediaStoreDedupeByHash
        val labelV = sourceV?.displayLabel ?: localLabel
        val remoteV = WebDavPaths.normalizeRemotePath(remotePath)
        val modeV = mode
        val incV = parsedInclude
        val excV = parsedExclude
        val filterV = currentFilter
        val filterErrorsV = filterErrors
        val recV = recursive
        val hiddenV = includeHidden
        val propagateEditsV = propagateEdits
        val verifyContentsV = verifyContents && propagateEditsV
        val propagateDeletionsV = propagateDeletions
        val allowWeakV = allowWeakServerEtags
        val useSyncCollectionV = useSyncCollection
        val keepBothV = keepBothConflictCopies && modeV == SyncMode.TWO_WAY
        val allowMassV = allowMassDeletes
        val massDeletePercentV = massDeleteValidation.maxPercent
        val massDeleteCountV = massDeleteValidation.maxCount
        val massDeleteValidV = massDeleteValidation.valid
        val massDeleteErrorV = massDeleteValidation.firstError
        val bandwidthUploadV = bandwidthOverrideValidation.uploadKiBps
        val bandwidthDownloadV = bandwidthOverrideValidation.downloadKiBps
        val bandwidthMeteredUploadV = bandwidthOverrideValidation.meteredUploadKiBps
        val bandwidthMeteredDownloadV = bandwidthOverrideValidation.meteredDownloadKiBps
        val bandwidthOverrideValidV = bandwidthOverrideValidation.valid
        val bandwidthOverrideErrorV = bandwidthOverrideValidation.firstError
        val daysV = deleteDays
        val trashDaysV = trashDays
        val encV = encryption
        val encryptNamesV = encryptFilenames && encV
        val padSizesV = padEncryptedSizes && encV
        val encryptFoldersV = encryptFolderNames && encV
        val perFolderV = perFolderConditions
        val fieldsV = FormPreservation.resolvedPerFolderConditionFields(
            perFolderConditions = perFolderV,
            fields = FormPreservation.PerFolderConditionFields(
                scheduleHours = ruleScheduleHours,
                networkMode = ruleNetworkMode,
                allowedWifiText = allowedWifiText,
                syncOnRoaming = syncOnRoaming,
                chargingOnly = ruleChargingOnly,
                minBatteryText = ruleMinBatteryText,
                notifySuccess = notifySuccess,
                notifyChanges = notifyChanges,
                notifyErrors = notifyErrors,
            ),
            baseline = baselineRuleConditionFields,
        )
        val scheduleV = fieldsV.scheduleHours
        val scheduleSpecV = if (perFolderV) ruleScheduleBuild.spec else existing?.scheduleSpec
        val priorityV = ruleScheduleBuild.priority
        val schedulePendingV = perFolderV && ruleScheduleBuild.cronPending
        val allowEthernetV = if (perFolderV) ruleConditionBuild.allowEthernet else (existing?.allowEthernet ?: true)
        val allowUsbV = if (perFolderV) ruleConditionBuild.allowUsb else (existing?.allowUsb ?: true)
        val allowVpnV = if (perFolderV) ruleConditionBuild.allowVpn else (existing?.allowVpn ?: true)
        val pausePowerSaveV = if (perFolderV) ruleConditionBuild.pauseInPowerSave else (existing?.pauseInPowerSave ?: false)
        val pauseThermalV = if (perFolderV) ruleConditionBuild.pauseOnThermalStress else (existing?.pauseOnThermalStress ?: false)
        val minSpeedV = if (perFolderV) ruleConditionBuild.minNetworkSpeedKbps else (existing?.minNetworkSpeedKbps ?: 0)
        val scheduleErrorsV = if (perFolderV) ruleScheduleBuild.errors else listOfNotNull(ruleScheduleBuild.priorityError)
        val conditionErrorsV = if (perFolderV) ruleConditionBuild.errors else emptyList()
        val networkV = fieldsV.networkMode
        val wifiV = fieldsV.allowedWifiText.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val roamingV = fieldsV.syncOnRoaming
        val chargingV = fieldsV.chargingOnly
        val minBatteryValueV = fieldsV.minBatteryText.trim().toIntOrNull()
        val minBatteryV = minBatteryValueV ?: 0
        val notifySuccessV = fieldsV.notifySuccess
        val notifyChangesV = fieldsV.notifyChanges
        val notifyErrorsV = fieldsV.notifyErrors
        val enabledV = enabled
        val passV = passphrase
        val passConfirmV = passphraseConfirm
        val passClearedV = passphraseCleared
        val hasStoredV = hasStoredPassphrase
        val storedPassV = storedPassphrase
        if (nameV.isBlank() || profileV.isBlank() || treeV.isBlank()) {
            setStatus("Give the rule a name, pick a server and a local folder.")
            return
        }
        if (sourceV != null && treeV != sourceV.treeUri) {
            setStatus("Local source mismatch — reselect the photo/video source.")
            return
        }
        if (sourceV == null && MediaStoreSource.fromTreeUri(treeV) != null) {
            setStatus("Pick a SAF folder or choose a photo/video source.")
            return
        }
        if (daysV == null || daysV < 0) {
            setStatus("Delete-after days must be a number ≥ 0 (0 = never).")
            return
        }
        if (trashDaysV == null || trashDaysV < 0) {
            setStatus("Trash retention days must be a number ≥ 0 (0 = keep forever).")
            return
        }
        if (!massDeleteValidV) {
            setStatus("Fix the safety override errors: $massDeleteErrorV")
            return
        }
        if (!bandwidthOverrideValidV) {
            setStatus("Fix the bandwidth override errors: $bandwidthOverrideErrorV")
            return
        }
        if (perFolderV && (minBatteryValueV == null || minBatteryValueV !in 0..100)) {
            setStatus("Per-folder minimum battery must be 0–100.")
            return
        }
        if (schedulePendingV) {
            setStatus("Checking the cron schedule… try again in a moment.")
            return
        }
        if (scheduleErrorsV.isNotEmpty()) {
            setStatus("Fix the schedule errors: ${scheduleErrorsV.first()}")
            return
        }
        if (conditionErrorsV.isNotEmpty()) {
            setStatus("Fix the connection condition errors: ${conditionErrorsV.first()}")
            return
        }
        if (filterErrorsV.isNotEmpty()) {
            advancedExpanded = true
            setStatus("Fix the advanced filter errors: ${filterErrorsV.first()}")
            return
        }
        if (encV) {
            if (passV.isNotBlank() && passV != passConfirmV) {
                setStatus("Passphrases do not match.")
                return
            }
            if (passV.isBlank() && !hasStoredV) {
                setStatus("Enter an encryption passphrase (at least ${PassphrasePolicy.MIN_LENGTH} characters) and confirm it.")
                return
            }
            if (passV.isNotBlank()) {
                PassphrasePolicy.validate(passV)?.let { setStatus(it); return }
            }
        }
        val candidate = FolderRule(
            id = existing?.id ?: UUID.randomUUID().toString(),
            profileId = profileV,
            name = nameV,
            localTreeUri = treeV,
            localLabel = labelV,
            remotePath = remoteV,
            mode = modeV,
            includeExtensions = incV,
            excludeExtensions = excV,
            recursive = recV,
            includeHidden = hiddenV,
            propagateEdits = propagateEditsV,
            verifyContents = verifyContentsV,
            propagateDeletions = propagateDeletionsV,
            allowWeakServerEtags = allowWeakV,
            keepBothConflictCopies = keepBothV,
            allowMassDeletes = allowMassV,
            massDeleteMaxPercent = massDeletePercentV,
            massDeleteMaxCount = massDeleteCountV,
            uploadLimitKiBps = bandwidthUploadV,
            downloadLimitKiBps = bandwidthDownloadV,
            meteredUploadLimitKiBps = bandwidthMeteredUploadV,
            meteredDownloadLimitKiBps = bandwidthMeteredDownloadV,
            deleteAfterDays = daysV,
            trashRetentionDays = trashDaysV,
            encryptionEnabled = encV,
            encryptFilenames = encryptNamesV,
            padEncryptedSizes = padSizesV,
            encryptFolderNames = encryptFoldersV,
            perFolderConditions = perFolderV,
            scheduleHours = scheduleV,
            networkMode = networkV,
            allowedWifiNames = wifiV,
            syncOnRoaming = roamingV,
            chargingOnly = chargingV,
            minBatteryPercent = minBatteryV,
            notifySuccess = notifySuccessV,
            notifyChanges = notifyChangesV,
            notifyErrors = notifyErrorsV,
            encryptedPassphrase = existing?.encryptedPassphrase ?: "",
            enabled = enabledV,
            includePatterns = filterV.includePatterns,
            excludePatterns = filterV.excludePatterns,
            includeRegex = filterV.includeRegex,
            excludeRegex = filterV.excludeRegex,
            minFileSizeBytes = filterV.minFileSizeBytes,
            maxFileSizeBytes = filterV.maxFileSizeBytes,
            modifiedAfterEpochMs = filterV.modifiedAfterEpochMs,
            modifiedBeforeEpochMs = filterV.modifiedBeforeEpochMs,
            scheduleSpec = scheduleSpecV,
            priority = priorityV,
            allowEthernet = allowEthernetV,
            allowUsb = allowUsbV,
            allowVpn = allowVpnV,
            pauseInPowerSave = pausePowerSaveV,
            pauseOnThermalStress = pauseThermalV,
            minNetworkSpeedKbps = minSpeedV,
            mediaStoreSource = sourceV,
            mediaStoreDedupeByHash = dedupeV,
            useSyncCollection = SyncCollectionUi.candidateValue(useSyncCollectionV),
        ).let {
            FormPreservation.preserveRuleSchedulingFields(
                it,
                existing,
                updateSchedulingFields = true,
                updateSyncCollection = true,
            )
        }
        val clashesUi = RuleOverlap.conflictsWith(candidate, state.rules, state.profiles)
        if (clashesUi.isNotEmpty()) {
            setStatus(
                "Overlaps enabled rule(s): ${clashesUi.joinToString(", ")}. " +
                    "Use disjoint file types for the same folder, or disable one rule.",
            )
            return
        }
        val passChanged = encV && passV.isNotBlank() && passV != storedPassV
        if (passChanged && !confirmPassphraseChange) {
            showPassphraseChangeConfirm = true
            return
        }
        if (busy) return
        val existingRule = existing
        saving = true
        scope.launch {
            var clashMessage: String? = null
            try {
                withContext(Dispatchers.IO) {
                    store.updateRulesAndSynced { rules, synced, profilesNow ->
                        val toSave = when {
                            encV && passV.isNotBlank() && passV != storedPassV ->
                                candidate.copy(encryptedPassphrase = KeystoreCrypto.encrypt(passV, "rule:${candidate.id}:passphrase"))
                            encV && passV.isNotBlank() && !existingRule?.encryptedPassphrase.isNullOrEmpty() ->
                                // Re-typed unchanged passphrase: reuse the existing
                                // ciphertext so identity/records are not reset.
                                candidate.copy(encryptedPassphrase = existingRule.encryptedPassphrase)
                            encV && passV.isNotBlank() ->
                                candidate.copy(encryptedPassphrase = KeystoreCrypto.encrypt(passV, "rule:${candidate.id}:passphrase"))
                            !encV || passClearedV || !hasStoredV ->
                                // Encryption off, cleared via dialog, or no readable stored
                                // passphrase: never retain an old passphrase.
                                candidate.copy(encryptedPassphrase = "")
                            else -> candidate.copy(encryptedPassphrase = existingRule?.encryptedPassphrase ?: "")
                        }
                        // Re-check against the freshest saved rules/profiles.
                        val freshClashes = RuleOverlap.conflictsWith(toSave, rules, profilesNow)
                        if (freshClashes.isNotEmpty()) {
                            clashMessage = "Overlaps enabled rule(s): ${freshClashes.joinToString(", ")}. " +
                                "Use disjoint file types for the same folder, or disable one rule."
                            return@updateRulesAndSynced rules to synced
                        }
                        val currentExisting = existingRule?.let { e -> rules.firstOrNull { it.id == e.id } }
                        val identityChanged = existingRule != null &&
                            (currentExisting == null || !RuleIdentity.sameIdentity(currentExisting, toSave))
                        val passphraseChange = existingRule != null && existingRule.encryptionEnabled &&
                            toSave.encryptionEnabled && passV.isNotBlank() && passV != storedPassV
                        val clearRecords = existingRule != null &&
                            (identityChanged || passphraseChange ||
                                existingRule.encryptionEnabled != toSave.encryptionEnabled)
                        val updatedRules = when {
                            existingRule == null -> rules + toSave
                            rules.any { it.id == toSave.id } -> rules.map { if (it.id == toSave.id) toSave else it }
                            else -> rules + toSave
                        }
                        val updatedSynced = if (clearRecords) synced.filter { it.ruleId != toSave.id } else synced
                        updatedRules to updatedSynced
                    }
                    val latest = store.load()
                    // Release the old folder grant if the folder changed and no
                    // surviving rule still references it.
                    if (existingRule != null && existingRule.localTreeUri != treeV) {
                        if (latest.rules.none { it.localTreeUri == existingRule.localTreeUri }) {
                            releasePersistedGrant(context, existingRule.localTreeUri)
                        }
                    }
                    // Per-folder schedule/settings changes must reconfigure
                    // WorkManager (interval/constraints), not wait for restart.
                    if (clashMessage == null) {
                        SyncScheduler.schedule(context, latest.settings, latest.rules)
                    }
                }
                if (clashMessage != null) {
                    setStatus(clashMessage!!)
                } else {
                    // The just-picked folder is now owned by the saved rule;
                    // forget it so disposal does not release its permission.
                    pendingGrants = pendingGrants.filter { it != treeV }
                    setStatus("Folder rule saved.")
                    onDone()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not save the folder rule: ${e.message}")
            } finally {
                saving = false
            }
        }
    }

    val isAdd = existing == null
    val photoPreset = RuleTemplatesUi.PHOTO_PRESET_CSV
    val docsPreset = RuleTemplatesUi.DOCUMENT_PRESET_CSV
    val visibleProfiles = if (serverQuery.isBlank()) {
        state.profiles
    } else {
        val q = serverQuery.trim()
        state.profiles.filter {
            it.name.contains(q, ignoreCase = true) ||
                it.baseUrl.contains(q, ignoreCase = true) ||
                it.username.contains(q, ignoreCase = true)
        }
    }
    val remoteSummary = if (remotePath.isBlank()) "/ (account root)" else "/${WebDavPaths.normalizeRemotePath(remotePath)}"
    val filterSummary = FilterFormUi.summary(currentFilter)
    val conditionsSummary = buildString {
        append(typesSummary(parsedInclude, parsedExclude))
        if (filterSummary != null) append(" · $filterSummary")
        append(" · ")
        append(if (recursive) "includes subfolders" else "top-level files only")
        if (includeHidden) append(" · hidden files included")
        if (propagateEdits) append(" · edit propagation on")
        if (propagateEdits && verifyContents) append(" · content verification on")
        if (propagateDeletions) append(" · deletion propagation on")
        if (allowMassDeletes) append(" · mass deletes allowed (opt-out)")
        if (massDeleteValidation.maxPercent != null) append(" · max deletes ${massDeleteValidation.maxPercent}%")
        if (massDeleteValidation.maxCount != null) append(" · max ${massDeleteValidation.maxCount} deletes")
        if (bandwidthOverrideValidation.valid) {
            append(" · bandwidth: ")
            append(BandwidthUi.previewRuleSummary(state.settings, bandwidthOverrideValidation))
        }
        if (allowWeakServerEtags) append(" · weak ETag compatibility on")
        SyncCollectionUi.conditionsSegment(useSyncCollection)?.let { append(" · "); append(it) }
        if (keepBothConflictCopies && mode == SyncMode.TWO_WAY) append(" · conflict copies on")
        if (mediaStoreSource != null) {
            append(" · ")
            append(if (mediaStoreDedupeByHash) "duplicate media skipped by hash" else "duplicate media kept")
        }
        append(" · ")
        append(if (deleteDays != null && deleteDays > 0) "delete local after ${deleteDays}d" else "never delete local")
        append(" · ")
        append(
            if (trashDays != null && trashDays > 0) "trash kept ${trashDays}d" else "trash kept forever",
        )
        if (encryption) {
            append(" · encrypted")
            if (encryptFilenames) append(" with hidden names")
            if (encryptFolderNames) append(" · hidden folder names")
            if (padEncryptedSizes) append(" · padded sizes")
        }
        if (!perFolderConditions) {
            append(" · app schedule: ")
            append(ScheduleFormUi.globalScheduleSummary(state.settings))
        }
        if (perFolderConditions) {
            append(" · folder schedule: ")
            append(draftScheduleSummary)
            append(", ")
            append(if (ruleNetworkMode == NetworkMode.WIFI_ONLY) "Wi-Fi/unmetered" else "any network")
            if (ruleAllowedWifi.isEmpty()) {
                append(" (any Wi-Fi)")
            } else {
                append(" (${ruleAllowedWifi.joinToString(", ")})")
            }
            if (syncOnRoaming) append(", roaming allowed")
            if (ruleChargingOnly) append(", charging only")
            if ((ruleMinBattery ?: 0) > 0) append(", min ${ruleMinBattery}% battery")
            val conditionChips = ConditionFormUi.activeChips(ruleConditionBuild)
            if (conditionChips.isNotEmpty()) {
                append(", ")
                append(conditionChips.joinToString(", "))
            }
        }
        if (!enabled) append(" · rule disabled")
    }
    val stepTitles = listOf("Folders", "Direction", "Sync conditions", "Review")
    val showSource = !isAdd || step == 0
    val showDirection = !isAdd || step == 1
    val showConditions = !isAdd || step == 2
    val showReview = !isAdd || step == 3

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
        Spacer(Modifier.height(12.dp))
        if (isAdd) {
            Text(
                "Add folder sync",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Step ${step + 1} of 4 · ${stepTitles[step]}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (step + 1) / 4f },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
        } else {
            Text(
                "Edit folder rule",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(8.dp))
        }

        if (showSource) {
            if (storedUnreadable && encryption) {
                WarningCard(
                    "The stored encryption passphrase for this rule cannot be read on this device. " +
                        "Enter the passphrase again; files on the server stay encrypted with the old passphrase.",
                )
                Spacer(Modifier.height(8.dp))
            }
            Field("Rule name (e.g. Camera photos)", name, enabled = !busy && !saving) { name = it }

            Text(
                "Server",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            if (state.profiles.isEmpty()) {
                Text("Add a server first.")
            }
            if (state.profiles.size > 4) {
                OutlinedTextField(
                    value = serverQuery,
                    onValueChange = { serverQuery = it },
                    singleLine = true,
                    enabled = !busy && !saving,
                    shape = RoundedCornerShape(12.dp),
                    placeholder = { Text("Search servers") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
            }
            Column(Modifier.selectableGroup()) {
                visibleProfiles.forEach { profile ->
                    SelectableRow(
                        title = profile.name,
                        subtitle = profile.baseUrl,
                        selected = profileId == profile.id,
                        enabled = !busy && !saving,
                        onClick = { profileId = profile.id },
                    )
                }
                if (visibleProfiles.isEmpty() && state.profiles.isNotEmpty()) {
                    Text(
                        "No servers match your search.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "Local source",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Back up a SAF folder you pick, or the device photo/video library (MediaStore).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            val sourceChoices: List<Pair<MediaStoreSource?, String>> = listOf(
                null to "SAF folder",
                MediaStoreSource.IMAGES to "Photos",
                MediaStoreSource.VIDEOS to "Videos",
                MediaStoreSource.IMAGES_AND_VIDEOS to "Photos & videos",
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                sourceChoices.forEach { (sourceChoice, label) ->
                    val selected = mediaStoreSource == sourceChoice
                    FilterChip(
                        selected = selected,
                        onClick = { selectLocalSource(sourceChoice) },
                        enabled = !busy && !saving,
                        label = { Text(label) },
                        leadingIcon = if (selected) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            if (mediaStoreSource == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                FolderIcon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        localLabel.ifBlank { "No folder picked yet" },
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (localLabel.isBlank()) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(enabled = !busy && !saving, onClick = { pickFolder.launch(null) }) {
                        Text(if (localLabel.isBlank()) "Pick folder" else "Change")
                    }
                }
                Text(
                    "Use a subfolder (not the storage root or Download itself) — Android's picker blocks those. " +
                        "Hidden files (starting with '.') are skipped unless you enable them under Sync conditions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                folderAccessWarning?.let { warning ->
                    Spacer(Modifier.height(8.dp))
                    WarningCard("Folder access problem: $warning")
                }
            } else {
                val source = mediaStoreSource!!
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Filled.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        source.displayLabel,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Uses Android's media library instead of a picked folder. The Camera backup template uses " +
                        "upload-only with duplicate skipping so device photos and videos are not deleted or replaced. " +
                        "If you enable two-way/download, edit/deletion propagation or delete-after-sync, this rule " +
                        "can modify or delete device media (subject to the safety brake).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!MediaStoreWritePolicy.supportsWrites(Build.VERSION.SDK_INT)) {
                    Spacer(Modifier.height(6.dp))
                    WarningCard(
                        MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR + ". " +
                            "On this Android version use upload-only or pick a SAF folder for two-way/download.",
                    )
                }
                if (!mediaPermissionsGranted) {
                    Spacer(Modifier.height(8.dp))
                    val stateLabel = if (mediaPermissionState == MediaStorePermissions.Access.PARTIAL) {
                        MediaStorePermissions.PARTIAL_PERMISSION_ERROR
                    } else {
                        MediaStorePermissions.FULL_ACCESS_GUIDANCE
                    }
                    WarningCard(
                        "$stateLabel You can save the rule, but sync fails with a permission error until " +
                            "full photo/video library access is granted.",
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = !busy && !saving,
                            onClick = { requestMediaPermissions(source) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Grant full photo/video access")
                        }
                        if (mediaPermissionPermanentlyDenied || mediaPermissionRequested) {
                            OutlinedButton(
                                enabled = !busy && !saving,
                                onClick = { openAppSettings() },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(MediaStorePermissions.SETTINGS_BUTTON_LABEL)
                            }
                        }
                    }
                    if (mediaPermissionPermanentlyDenied) {
                        Text(
                            "Permission is permanently denied — Android will not show the prompt again. " +
                                "Open App info / settings and allow Photos and videos.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Full photo/video access granted.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    "Android 14+ selected/partial photo access is not supported for sync: partial selection " +
                        "is rejected fail-closed to avoid propagating deletions for unseen media. Grant full " +
                        "library access or use a SAF folder.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Cross-rule note: a SAF folder rule covering the same device folders is not detected as " +
                        "overlapping a MediaStore rule. MediaStore delete-after-sync is skipped while any other " +
                        "enabled rule exists.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                SwitchRow(
                    title = "Skip duplicate photos/videos by content hash",
                    subtitle = "Reads selected media once per sync and keeps only the lexicographically first " +
                        "path for identical content.",
                    checked = mediaStoreDedupeByHash,
                    enabled = !busy && !saving,
                    onCheckedChange = {
                        mediaStoreDedupeByHash = it
                        lastTemplateId = null
                        testResult = null
                    },
                )
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "Remote Folder",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Field(
                "Remote directory (on server, e.g. photos/2026)", remotePath,
                keyboardType = KeyboardType.Uri, enabled = !busy && !saving,
                supportingText = "Pick a folder on the server or type it. Created automatically if missing; leave empty for the account root.",
            ) { remotePath = it }
            OutlinedButton(
                enabled = remoteBrowseProblem == null && !busy && !saving,
                onClick = { remotePickerOpen = true },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(FolderIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Browse server folders")
            }
            if (remoteBrowseProblem != null && selectedProfile != null) {
                Text(
                    remoteBrowseProblem,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (existing != null) {
                Text(
                    "Changing the remote directory does not move files already on the server; this rule's sync records are reset.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        if (showDirection) {
            Text(
                "Start from a template (optional)",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Templates set direction, file types, subfolder/hidden options and clear custom filters. " +
                    "Server, folder paths, encryption, schedule and notifications stay unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            val templateValues = currentTemplateValues()
            val activeTemplate = RuleTemplatesUi.activeTemplate(lastTemplateId, templateValues)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                RuleTemplatesUi.templates.forEach { template ->
                    val selected = activeTemplate?.id == template.id
                    FilterChip(
                        selected = selected,
                        onClick = {
                            if (RuleTemplatesUi.shouldConfirmApply(existing != null, templateValues)) {
                                pendingTemplate = template
                            } else {
                                applyTemplateFields(template)
                            }
                        },
                        enabled = !busy && !saving,
                        label = { Text(template.title) },
                        leadingIcon = if (selected) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            activeTemplate?.let { template ->
                Text(
                    "${template.title}: ${template.description}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "Sync direction",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Column(Modifier.selectableGroup()) {
                listOf(
                    Triple(SyncMode.UPLOAD_ONLY, "Upload only", "Phone → server · uploads new local files; nothing is downloaded"),
                    Triple(SyncMode.DOWNLOAD_ONLY, "Download only", "Server → phone · downloads new remote files; nothing is uploaded"),
                    Triple(SyncMode.TWO_WAY, "Two-way", "Upload missing + download missing · never overwrites files present on both sides"),
                ).forEach { (value, label, subtitle) ->
                    SelectableRow(
                        title = label,
                        subtitle = subtitle,
                        selected = mode == value,
                        enabled = !busy && !saving,
                        onClick = {
                            mode = value
                            clearTemplateSelection()
                            if (value != SyncMode.TWO_WAY) keepBothConflictCopies = false
                        },
                    )
                }
            }
            Text(
                "Files present on both sides are never overwritten; if sizes differ " +
                    "the file is logged as a conflict for you to review and resolve by hand.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(8.dp))
        }

        if (showConditions) {
            Text(
                "Sync conditions",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Text("File type presets", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                RuleTemplatesUi.fileTypePresets.forEach { (preset, label) ->
                    val selected = includeText.trim() == preset
                    FilterChip(
                        selected = selected,
                        onClick = { includeText = preset; clearTemplateSelection(); testResult = null },
                        enabled = !busy && !saving,
                        label = { Text(label) },
                        leadingIcon = if (selected) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            Field(
                "Include types", includeText,
                enabled = !busy && !saving,
                supportingText = when {
                    includeText.isBlank() -> "Blank = all file types"
                    else -> "Matched extensions: " + parsedInclude.joinToString(", ") { ".$it" }
                },
            ) { includeText = it; clearTemplateSelection(); testResult = null }
            Field(
                "Exclude types", excludeText,
                enabled = !busy && !saving,
                supportingText = if (excludeText.isBlank()) {
                    "Blank = none (excludes win over includes)"
                } else {
                    "Excluded: " + parsedExclude.joinToString(", ") { ".$it" }
                },
            ) { excludeText = it; clearTemplateSelection(); testResult = null }
            Text(
                "Tip: reuse the same local folder in another rule with different " +
                    "types to send them to a different remote directory.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(8.dp))
            val includePatternsError = filterErrors.firstOrNull { it.startsWith("Include patterns") }
            val excludePatternsError = filterErrors.firstOrNull { it.startsWith("Exclude patterns") }
            val includeRegexError = filterErrors.firstOrNull { it.startsWith("Include regex") }
            val excludeRegexError = filterErrors.firstOrNull { it.startsWith("Exclude regex") }
            val minSizeError = filterErrors.firstOrNull {
                it.startsWith("Minimum file size") && !it.startsWith("Minimum file size must not be greater")
            }
            val maxSizeError = filterErrors.firstOrNull {
                it.startsWith("Maximum file size") || it.startsWith("Minimum file size must not be greater")
            }
            val afterError = filterErrors.firstOrNull {
                it.startsWith("Modified-after time") && !it.startsWith("Modified-after time must not be later")
            }
            val beforeError = filterErrors.firstOrNull {
                it.startsWith("Modified-before time") || it.startsWith("Modified-after time must not be later")
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (filterErrors.isEmpty()) {
                        "Advanced filters"
                    } else {
                        "Advanced filters (${filterErrors.size} error${if (filterErrors.size == 1) "" else "s"})"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (filterErrors.isEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                TextButton(
                    onClick = { advancedExpanded = !advancedExpanded },
                    enabled = !busy && !saving,
                ) {
                    Text(
                        if (advancedExpanded) {
                            "Hide advanced"
                        } else if (filterDraft.configuredCount() > 0) {
                            "Show advanced (${filterDraft.configuredCount()})"
                        } else {
                            "Show advanced"
                        },
                    )
                    Icon(
                        if (advancedExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (!advancedExpanded && filterErrors.isNotEmpty()) {
                Text(
                    "${filterErrors.size} filter error${if (filterErrors.size == 1) "" else "s"}: ${filterErrors.first()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!advancedExpanded && filterSummary != null) {
                Text(
                    "Active: $filterSummary",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (encryption && filterDraft.hasMetadataInputs()) {
                Spacer(Modifier.height(4.dp))
                WarningCard(
                    "Encrypted rule: size and date limits use local plaintext metadata only once a local copy exists " +
                        "(remote wire size and server modified time are ignored). Remote-only encrypted files skip " +
                        "size/date limits until downloaded.",
                    isError = false,
                )
            }
            if (advancedExpanded) {
                WarningCard(
                    "Patterns (one per line): *.tmp matches temp files anywhere, docs/** matches everything under docs, " +
                        "**/*.log matches logs at any depth. Leading / is ignored and excludes win over includes. " +
                        "Regexes use Java syntax and must match the full relative path (e.g. docs/.*\\.pdf). " +
                        "Size and date limits are inclusive. For unencrypted rules they apply to each side's own " +
                        "metadata (local and remote must pass; unknown size/date fails an active limit). For encrypted " +
                        "rules only local plaintext size and modified date are used once a local copy exists; remote " +
                        "wire size/server modified time are ignored, and remote-only encrypted paths skip size/date " +
                        "limits until downloaded.",
                    isError = false,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = includePatternsText,
                    onValueChange = { includePatternsText = it; clearTemplateSelection(); testResult = null },
                    label = { Text("Include glob patterns (one per line)") },
                    enabled = !busy && !saving,
                    isError = includePatternsError != null,
                    minLines = 2,
                    maxLines = 5,
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(
                            includePatternsError ?: "Blank = no include path filter. Examples: docs/**",
                            color = if (includePatternsError != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                )
                OutlinedTextField(
                    value = excludePatternsText,
                    onValueChange = { excludePatternsText = it; clearTemplateSelection(); testResult = null },
                    label = { Text("Exclude glob patterns (one per line)") },
                    enabled = !busy && !saving,
                    isError = excludePatternsError != null,
                    minLines = 2,
                    maxLines = 5,
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(
                            excludePatternsError ?: "Blank = no exclude path filter. Examples: **/*.tmp, private/**",
                            color = if (excludePatternsError != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                )
                Field(
                    "Include regex (optional)", includeRegex,
                    enabled = !busy && !saving,
                    isError = includeRegexError != null,
                    supportingText = includeRegexError ?: "Whole-path match, e.g. docs/.*\\.pdf",
                ) { includeRegex = it; clearTemplateSelection(); testResult = null }
                Field(
                    "Exclude regex (optional)", excludeRegex,
                    enabled = !busy && !saving,
                    isError = excludeRegexError != null,
                    supportingText = excludeRegexError ?: "Whole-path match, e.g. .*\\.bak",
                ) { excludeRegex = it; clearTemplateSelection(); testResult = null }
                SizeFilterField(
                    label = "Minimum file size (optional)",
                    value = minSizeText,
                    unit = minSizeUnit,
                    onValueChange = { minSizeText = it; clearTemplateSelection(); testResult = null },
                    onUnitChange = { minSizeUnit = it; clearTemplateSelection(); testResult = null },
                    onClear = { minSizeText = ""; clearTemplateSelection(); testResult = null },
                    enabled = !busy && !saving,
                    isError = minSizeError != null,
                    supportingText = minSizeError ?: "Blank = no minimum size",
                )
                SizeFilterField(
                    label = "Maximum file size (optional)",
                    value = maxSizeText,
                    unit = maxSizeUnit,
                    onValueChange = { maxSizeText = it; clearTemplateSelection(); testResult = null },
                    onUnitChange = { maxSizeUnit = it; clearTemplateSelection(); testResult = null },
                    onClear = { maxSizeText = ""; clearTemplateSelection(); testResult = null },
                    enabled = !busy && !saving,
                    isError = maxSizeError != null,
                    supportingText = maxSizeError ?: "Blank = no maximum size",
                )
                DateFilterField(
                    label = "Modified after (optional, yyyy-MM-dd)",
                    value = modifiedAfterText,
                    onValueChange = { modifiedAfterText = it; clearTemplateSelection(); testResult = null },
                    onClear = { modifiedAfterText = ""; clearTemplateSelection(); testResult = null },
                    enabled = !busy && !saving,
                    isError = afterError != null,
                    supportingText = afterError ?: "Blank = no lower date; includes the whole local day",
                )
                DateFilterField(
                    label = "Modified before (optional, yyyy-MM-dd)",
                    value = modifiedBeforeText,
                    onValueChange = { modifiedBeforeText = it; clearTemplateSelection(); testResult = null },
                    onClear = { modifiedBeforeText = ""; clearTemplateSelection(); testResult = null },
                    enabled = !busy && !saving,
                    isError = beforeError != null,
                    supportingText = beforeError ?: "Blank = no upper date; includes the whole local day",
                )

                Spacer(Modifier.height(8.dp))
                Text("Filter tester", style = MaterialTheme.typography.labelLarge)
                Text(
                    "Try a sample relative path (and optional size/date) against the filter above. " +
                        "Sample size and date are plaintext local metadata (not encrypted wire size/server time).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (encryption) {
                    Text(
                        "Encrypted rule: the sample is treated as a local plaintext copy; remote-only encrypted " +
                            "files skip size/date limits until downloaded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Field(
                    "Sample relative path", testPath,
                    enabled = !busy && !saving,
                    supportingText = "e.g. docs/report.pdf or camera/IMG_0001.jpg",
                ) { testPath = it; testResult = null }
                SizeFilterField(
                    label = "Sample plaintext size (optional)",
                    value = testSizeText,
                    unit = testSizeUnit,
                    onValueChange = { testSizeText = it; testResult = null },
                    onUnitChange = { testSizeUnit = it; testResult = null },
                    onClear = { testSizeText = ""; testResult = null },
                    enabled = !busy && !saving,
                    isError = FilterFormUi.parseSize(testSizeText, testSizeUnit).error != null,
                    supportingText = FilterFormUi.parseSize(testSizeText, testSizeUnit).error
                        ?: "Blank = unknown local size (fails active size limits)",
                )
                DateFilterField(
                    label = "Sample modified date (optional, yyyy-MM-dd)",
                    value = testDateText,
                    onValueChange = { testDateText = it; testResult = null },
                    onClear = { testDateText = ""; testResult = null },
                    enabled = !busy && !saving,
                    isError = FilterFormUi.parseDateStart(testDateText).error != null,
                    supportingText = FilterFormUi.parseDateStart(testDateText).error
                        ?: "Blank = unknown local modified date (fails active date limits)",
                )
                OutlinedButton(
                    onClick = {
                        val sampleSize = FilterFormUi.parseSize(testSizeText, testSizeUnit)
                        val sampleDate = FilterFormUi.parseDateStart(testDateText)
                        testResult = when {
                            !filterValid -> "EXCLUDED — Fix the filter errors first: ${filterErrors.first()}"
                            testPath.isEmpty() -> "Enter a sample path relative to the folder."
                            sampleSize.error != null -> "Sample size: ${sampleSize.error}"
                            sampleDate.error != null -> "Sample date: ${sampleDate.error}"
                            else -> {
                                val result = FilterFormUi.evaluateFilter(
                                    filter = currentFilter,
                                    relativePath = testPath,
                                    sizeBytes = sampleSize.bytes,
                                    lastModifiedMs = sampleDate.epochMs,
                                    encrypted = encryption,
                                )
                                "${result.label} — ${result.reason}"
                            }
                        }
                    },
                    enabled = !busy && !saving,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Test filter")
                }
                testResult?.let { result ->
                    Text(
                        result,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (result.startsWith("INCLUDED")) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            Spacer(Modifier.height(8.dp))
            SwitchRow(
                title = "Include subfolders",
                subtitle = "Off = sync files directly in the folder only",
                checked = recursive,
                enabled = !busy && !saving,
                onCheckedChange = { recursive = it; clearTemplateSelection() },
            )
            SwitchRow(
                title = "Include hidden files",
                subtitle = "Also sync dot-prefixed files ('.name'); temp files are always skipped",
                checked = includeHidden,
                enabled = !busy && !saving,
                onCheckedChange = { includeHidden = it; clearTemplateSelection() },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                SyncCollectionUi.TITLE,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            SwitchRow(
                title = SyncCollectionUi.TOGGLE_TITLE,
                subtitle = SyncCollectionUi.TOGGLE_SUBTITLE,
                checked = useSyncCollection,
                enabled = !busy && !saving,
                onCheckedChange = { useSyncCollection = it },
            )
            Text(
                SyncCollectionUi.summary(useSyncCollection),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                SyncCollectionUi.HELP_TEXT,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (useSyncCollection) {
                Spacer(Modifier.height(4.dp))
                WarningCard(SyncCollectionUi.TRUST_WARNING, isError = false)
            }
            SwitchRow(
                title = "Propagate edits (opt-in)",
                subtitle = "Apply a one-sided edit when the other side is unchanged since the last sync; two-sided edits stay conflicts",
                checked = propagateEdits,
                enabled = !busy && !saving,
                onCheckedChange = {
                    propagateEdits = it
                    if (!it) verifyContents = false
                },
            )
            SwitchRow(
                title = "Verify file contents",
                subtitle = "Requires Propagate edits. Hashes visible local files each sync to catch same-size/same-mtime edits; more battery and IO",
                checked = propagateEdits && verifyContents,
                enabled = !busy && !saving && propagateEdits,
                onCheckedChange = { if (propagateEdits) verifyContents = it },
            )
            SwitchRow(
                title = "Propagate deletions & renames (opt-in)",
                subtitle = "When one side is deleted, delete the other side's unchanged copy; edits on the other side win",
                checked = propagateDeletions,
                enabled = !busy && !saving,
                onCheckedChange = { propagateDeletions = it },
            )
            SwitchRow(
                title = "Allow mass deletes for this rule (opt-out)",
                subtitle = "Bypasses the mass-delete, mass-change and empty-side safety brakes for this rule only. " +
                    "Every bypass is logged; path and root safety are never bypassed.",
                checked = allowMassDeletes,
                enabled = !busy && !saving,
                onCheckedChange = { allowMassDeletes = it },
            )
            if (allowMassDeletes) {
                WarningCard(SafetyUi.OPT_OUT_WARNING, isError = false)
            }
            Field(
                "Rule max delete percent override (blank = use global)",
                massDeletePercentText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = massDeleteValidation.percentError != null,
                supportingText = massDeleteValidation.percentError
                    ?: "1–${com.webdavsync.sync.SafetyLimits.MAX_PERCENT}; global is ${state.settings.massDeleteMaxPercent}%.",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) massDeletePercentText = it }
            Field(
                "Rule max delete count override (blank = use global)",
                massDeleteCountText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = massDeleteValidation.countError != null,
                supportingText = massDeleteValidation.countError
                    ?: "1–${com.webdavsync.sync.SafetyLimits.MAX_COUNT}; global is ${state.settings.massDeleteMaxCount}.",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) massDeleteCountText = it }
            Spacer(Modifier.height(8.dp))
            Text(
                "Bandwidth limits for this rule",
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                BandwidthUi.OVERRIDE_HELP,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Field(
                "Wi-Fi / unmetered upload override (blank = inherit global)",
                bandwidthUploadText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = bandwidthOverrideValidation.uploadError != null,
                supportingText = bandwidthOverrideValidation.uploadError
                    ?: "Global: ${state.settings.uploadLimitKiBps} KiB/s (0 = unlimited).",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) bandwidthUploadText = it }
            Field(
                "Wi-Fi / unmetered download override (blank = inherit global)",
                bandwidthDownloadText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = bandwidthOverrideValidation.downloadError != null,
                supportingText = bandwidthOverrideValidation.downloadError
                    ?: "Global: ${state.settings.downloadLimitKiBps} KiB/s (0 = unlimited).",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) bandwidthDownloadText = it }
            Field(
                "Mobile / metered upload override (blank = inherit global)",
                bandwidthMeteredUploadText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = bandwidthOverrideValidation.meteredUploadError != null,
                supportingText = bandwidthOverrideValidation.meteredUploadError
                    ?: "Global: ${state.settings.meteredUploadLimitKiBps} KiB/s (0 = unlimited).",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) bandwidthMeteredUploadText = it }
            Field(
                "Mobile / metered download override (blank = inherit global)",
                bandwidthMeteredDownloadText,
                enabled = !busy && !saving,
                keyboardType = KeyboardType.Number,
                isError = bandwidthOverrideValidation.meteredDownloadError != null,
                supportingText = bandwidthOverrideValidation.meteredDownloadError
                    ?: "Global: ${state.settings.meteredDownloadLimitKiBps} KiB/s (0 = unlimited).",
            ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) bandwidthMeteredDownloadText = it }
            if (bandwidthOverrideValidation.valid) {
                Text(
                    "Effective: ${BandwidthUi.previewRuleSummary(state.settings, bandwidthOverrideValidation)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SwitchRow(
                title = "Allow weak/missing ETag servers",
                subtitle = "Compatibility for servers with weak/missing ETags or no Depth-0 PROPFIND stat. " +
                    "Concurrent remote changes may go undetected; replaced/deleted copies still go to trash. " +
                    "Default off (fail closed). Run Test connection on Servers to check whether this server needs it.",
                checked = allowWeakServerEtags,
                enabled = !busy && !saving,
                onCheckedChange = { allowWeakServerEtags = it },
            )
            if (mode == SyncMode.TWO_WAY) {
                SwitchRow(
                    title = "Keep both sides on conflicts (opt-in)",
                    subtitle = "Save the phone version as a synced conflict copy and restore the server version " +
                        "at the original name; two-way rules only. Conflict copies are created/uploaded only if " +
                        "they pass the current filters; otherwise the conflict stays unresolved.",
                    checked = keepBothConflictCopies,
                    enabled = !busy && !saving,
                    onCheckedChange = { keepBothConflictCopies = it },
                )
                if (keepBothConflictCopies) {
                    WarningCard(
                        "Generated conflict copies are created and uploaded only if they pass the rule's current " +
                            "filters. If a copy is excluded, the conflict remains unresolved and no original local " +
                            "or server files are changed.",
                        isError = false,
                    )
                }
            }
            SwitchRow(
                title = "Rule enabled",
                checked = enabled,
                enabled = !busy && !saving,
                onCheckedChange = { enabled = it },
            )

            Spacer(Modifier.height(8.dp))
            Text("Delete local copy after sync", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                listOf(0 to "Never", 1 to "1 day", 7 to "7 days", 30 to "30 days").forEach { (days, label) ->
                    FilterChip(
                        selected = deleteDays == days,
                        onClick = { deleteDaysText = days.toString() },
                        enabled = !busy && !saving,
                        label = { Text(label) },
                        leadingIcon = if (deleteDays == days) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            Field(
                "Or custom days (0 = never)", deleteDaysText,
                keyboardType = KeyboardType.Number,
                enabled = !busy && !saving,
                isError = deleteDays == null || deleteDays < 0,
                supportingText = if (deleteDays == null || deleteDays < 0) {
                    "Enter a whole number of days, 0 or more"
                } else {
                    null
                },
            ) { deleteDaysText = it }
            WarningCard(
                "Counted from each file's successful, verified sync. The local file is " +
                    "deleted only while its size and modified time are unchanged since that sync; " +
                    "edited files are kept. Downloaded files deleted this way are not pulled back down " +
                    "unless the server copy changes.",
                isError = false,
            )
            if (mediaStoreSource != null) {
                val destructiveMediaSettings = mode != SyncMode.UPLOAD_ONLY ||
                    (deleteDays ?: 0) > 0 || propagateDeletions || propagateEdits ||
                    (keepBothConflictCopies && mode == SyncMode.TWO_WAY)
                if (destructiveMediaSettings) {
                    Spacer(Modifier.height(6.dp))
                    WarningCard(
                        "MediaStore rule with non-upload-only or destructive settings: sync can download into, " +
                            "replace, trash or expiry-delete device media (subject to the safety brake and " +
                            "Android 10+ write support). The Camera backup template keeps these disabled.",
                    )
                }
                Spacer(Modifier.height(6.dp))
                WarningCard(
                    "MediaStore delete-after-sync is conservatively skipped while any other enabled rule exists " +
                        "because cross-rule SAF/MediaStore overlap cannot be verified safely.",
                    isError = false,
                )
                if (!MediaStoreWritePolicy.supportsWrites(Build.VERSION.SDK_INT)) {
                    Spacer(Modifier.height(6.dp))
                    WarningCard(
                        MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR +
                            " on this Android version — enable only upload or pick a SAF folder.",
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Text("Trash retention", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                listOf(0 to "Keep forever", 7 to "7 days", 30 to "30 days", 90 to "90 days").forEach { (days, label) ->
                    FilterChip(
                        selected = trashDays == days,
                        onClick = { trashDaysText = days.toString() },
                        enabled = !busy && !saving,
                        label = { Text(label) },
                        leadingIcon = if (trashDays == days) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            Field(
                "Or custom days (0 = keep forever)", trashDaysText,
                keyboardType = KeyboardType.Number,
                enabled = !busy && !saving,
                isError = trashDays == null || trashDays < 0,
                supportingText = if (trashDays == null || trashDays < 0) {
                    "Enter a whole number of days, 0 or more"
                } else {
                    null
                },
            ) { trashDaysText = it }
            WarningCard(
                "Files removed by conflict resolution, deletion/rename propagation, or an edit propagated to " +
                    "the server without a usable ETag are moved into a hidden trash first (.wds-trash on " +
                    "the server, .wds-trash-* beside the local file) instead of being deleted outright; if a " +
                    "trash move fails nothing is deleted and an error is shown. A remote edit propagated to " +
                    "the phone moves the old local file to trash first. When the server provides a usable " +
                    "ETag, an edit propagated to the server replaces the remote file in place with a " +
                    "conditional PUT (If-Match) and does not use trash. Trash entries older than this are " +
                    "cleaned up during a sync; 0 keeps trashed files forever. There is no in-app trash browser " +
                    "yet: to restore, manually move files out of the hidden .wds-trash folder on the server " +
                    "(or .wds-trash-* beside the local file) before retention cleanup.",
                isError = false,
            )

            Spacer(Modifier.height(12.dp))
            SwitchRow(
                title = "Encrypt files",
                subtitle = "AES-256-GCM before upload; same passphrase on every device",
                checked = encryption,
                enabled = !busy && !saving,
                onCheckedChange = { newValue ->
                    if (!newValue && existing?.encryptionEnabled == true && existing.encryptedPassphrase.isNotEmpty()) {
                        showDisableEncryptionConfirm = true
                    } else {
                        encryption = newValue
                        if (!newValue) {
                            passphrase = ""
                            passphraseConfirm = ""
                            encryptFilenames = false
                            padEncryptedSizes = false
                            encryptFolderNames = false
                        }
                    }
                },
            )
            if (encryption) {
                Field(
                    if (hasStoredPassphrase) {
                        "New passphrase (blank = keep current)"
                    } else {
                        "Encryption passphrase"
                    },
                    passphrase, password = true,
                    enabled = !busy && !saving,
                    isError = passphrase.isNotBlank() && passphraseError != null,
                    supportingText = passphraseError ?: "At least ${PassphrasePolicy.MIN_LENGTH} characters. " +
                        "You need the same passphrase on every device that uses this rule.",
                ) { passphrase = it }
                if (passphrase.isNotEmpty() || !hasStoredPassphrase) {
                    Field(
                        "Confirm passphrase", passphraseConfirm,
                        password = true,
                        enabled = !busy && !saving,
                        isError = passphraseConfirm.isNotEmpty() && passphraseConfirm != passphrase,
                        supportingText = if (passphraseConfirm.isNotEmpty() && passphraseConfirm != passphrase) {
                            "Passphrases do not match"
                        } else {
                            null
                        },
                    ) { passphraseConfirm = it }
                }
                SwitchRow(
                    title = "Hide file names on server",
                    subtitle = "Upload file names as encrypted tokens; subfolders stay visible unless folder-name hiding is on",
                    checked = encryptFilenames,
                    enabled = !busy && !saving,
                    onCheckedChange = { encryptFilenames = it },
                )
                SwitchRow(
                    title = "Pad encrypted sizes",
                    subtitle = "Use WDS4 4 KiB padding to hide the exact file size when possible; unknown or very large files upload unpadded (WDS3)",
                    checked = padEncryptedSizes,
                    enabled = !busy && !saving,
                    onCheckedChange = { padEncryptedSizes = it },
                )
                SwitchRow(
                    title = "Hide folder names on server",
                    subtitle = "Upload subfolder names as encrypted tokens; the rule's remote root stays visible",
                    checked = encryptFolderNames,
                    enabled = !busy && !saving,
                    onCheckedChange = { encryptFolderNames = it },
                )
                WarningCard(
                    (if (encryptFilenames) {
                        "Files are uploaded with encrypted names and encrypted contents (wds1-*.enc); " +
                            "file names are hidden. Legacy <name>.enc files remain readable. " +
                            "If the passphrase is lost the files can never be decrypted. " +
                            "Other WebDAV apps cannot read encrypted files. "
                    } else {
                        "Files are uploaded as <name>.enc; file names stay visible. " +
                            "If the passphrase is lost the files can never be decrypted. " +
                            "Other WebDAV apps cannot read encrypted files. "
                    }) +
                        "With encryption on, remote files without .enc are ignored and reported in the log, " +
                        "not shown as size conflicts; legacy plaintext folders remain readable and are reused " +
                        "for uploads. Enable this on a rule with an empty or new remote directory. " +
                        "All devices syncing this rule need an updated app and the same passphrase. " +
                        "Legacy WDS3/WDS2 files remain readable. " +
                        "Size padding hides the exact file size only when it succeeds: files whose local size " +
                        "is unknown or larger than the padding limit are uploaded unpadded (WDS3) and reveal " +
                        "their approximate size. Turning off size padding makes existing padded files show up " +
                        "as conflicts. Folder-name hiding encodes subfolders below the rule root; the remote " +
                        "root folder stays plaintext and legacy plaintext folders remain readable and reused. " +
                        "Turning off folder-name hiding exposes existing token folders under their encrypted " +
                        "names. Turning off file-name hiding exposes existing wds1-* token files as literal " +
                        "names and resets sync records. Folder or file tokens longer than 240 characters fail " +
                        "with an error and never fall back to plaintext.",
                )
                Spacer(Modifier.height(8.dp))
            }

            Spacer(Modifier.height(12.dp))
            Text(
                "Per-folder schedule, connection & notifications",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            SwitchRow(
                title = "Use folder-specific conditions",
                subtitle = "Off = use the app-wide schedule, network, battery and notification settings",
                checked = perFolderConditions,
                enabled = !busy && !saving,
                onCheckedChange = { next ->
                    perFolderConditions = next
                    if (!next) {
                        val reconciled = FormPreservation.reconcilePerFolderDrafts(
                            perFolderConditions = false,
                            scheduleDraft = ruleScheduleDraft,
                            conditionDraft = ruleConditionDraft,
                            baselineScheduleDraft = baselineRuleScheduleDraft,
                            baselineConditionDraft = baselineRuleConditionDraft,
                        )
                        val reconciledFields = FormPreservation.reconcilePerFolderConditionFields(
                            perFolderConditions = false,
                            fields = ruleConditionFields,
                            baseline = baselineRuleConditionFields,
                        )
                        ruleScheduleDraft = reconciled.scheduleDraft
                        ruleConditionDraft = reconciled.conditionDraft
                        ruleScheduleHours = reconciledFields.fields.scheduleHours
                        ruleNetworkMode = reconciledFields.fields.networkMode
                        allowedWifiText = reconciledFields.fields.allowedWifiText
                        syncOnRoaming = reconciledFields.fields.syncOnRoaming
                        ruleChargingOnly = reconciledFields.fields.chargingOnly
                        ruleMinBatteryText = reconciledFields.fields.minBatteryText
                        notifySuccess = reconciledFields.fields.notifySuccess
                        notifyChanges = reconciledFields.fields.notifyChanges
                        notifyErrors = reconciledFields.fields.notifyErrors
                        if (reconciled.discardedSchedule ||
                            reconciled.discardedConditions ||
                            reconciledFields.discardedFields
                        ) {
                            setStatus(
                                "Unsaved folder-specific schedule/connection/notification edits were " +
                                    "discarded because folder-specific conditions are off; the saved " +
                                    "folder values are kept.",
                            )
                        }
                    }
                },
            )
            if (!perFolderConditions) {
                PriorityField(
                    value = ruleScheduleDraft.priorityText,
                    error = ruleScheduleBuild.priorityError,
                    enabled = !busy && !saving,
                    supportingText = "0 = normal priority; applies to all rules regardless of schedule scope",
                ) { ruleScheduleDraft = ruleScheduleDraft.copy(priorityText = it) }
            }
            if (perFolderConditions) {
                Text("Schedule for this folder", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    listOf(0 to "Manual only", 1 to "Every 1h", 4 to "Every 4h", 6 to "Every 6h", 12 to "Every 12h", 24 to "Every 24h")
                        .forEach { (hours, label) ->
                            val selected = ruleScheduleHours == hours
                            FilterChip(
                                selected = selected,
                                onClick = { ruleScheduleHours = hours },
                                enabled = !busy && !saving && ScheduleFormUi.legacyControlsEnabled(ruleScheduleDraft.enabled),
                                label = { Text(label) },
                                leadingIcon = if (selected) {
                                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else {
                                    null
                                },
                            )
                        }
                }
                ScheduleFormUi.legacyOverrideNote(
                    advancedEnabled = ruleScheduleDraft.enabled,
                    legacyLabel = ScheduleFormUi.legacySummary(ruleScheduleHours),
                )?.let { note ->
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                ScheduleSpecEditor(
                    draft = ruleScheduleDraft,
                    onDraftChange = { ruleScheduleDraft = it },
                    build = ruleScheduleBuild,
                    nowMs = previewNowMs,
                    zone = ZoneId.systemDefault(),
                    lastActualRunMs = previewLastActualRunMs,
                    enabled = !busy && !saving,
                    showPriority = true,
                    legacyLabel = ScheduleFormUi.legacySummary(ruleScheduleHours),
                )
                Spacer(Modifier.height(8.dp))
                Text("Connection for this folder", style = MaterialTheme.typography.labelMedium)
                Column(Modifier.selectableGroup()) {
                    SelectableRow(
                        title = "Wi-Fi / unmetered only",
                        subtitle = "Wait for an unmetered network (Wi-Fi or ethernet)",
                        selected = ruleNetworkMode == NetworkMode.WIFI_ONLY,
                        enabled = !busy && !saving,
                        onClick = { ruleNetworkMode = NetworkMode.WIFI_ONLY },
                    )
                    SelectableRow(
                        title = "Any network",
                        subtitle = "Includes mobile data — may use your data plan",
                        selected = ruleNetworkMode == NetworkMode.ANY_NETWORK,
                        enabled = !busy && !saving,
                        onClick = { ruleNetworkMode = NetworkMode.ANY_NETWORK },
                    )
                }
                Field(
                    "Allowed Wi-Fi names (comma separated, blank = any)", allowedWifiText,
                    enabled = !busy && !saving,
                    supportingText = if (ruleAllowedWifi.isEmpty()) {
                        "Any allowed network is accepted"
                    } else {
                        "Only these Wi-Fi names: ${ruleAllowedWifi.joinToString(", ")}"
                    },
                ) { allowedWifiText = it }
                SwitchRow(
                    title = "Sync when roaming",
                    subtitle = "Allow syncing while roaming on mobile data",
                    checked = syncOnRoaming,
                    enabled = !busy && !saving,
                    onCheckedChange = { syncOnRoaming = it },
                )
                SwitchRow(
                    title = "Only while charging",
                    subtitle = "Wait for charging before starting this folder",
                    checked = ruleChargingOnly,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleChargingOnly = it },
                )
                Field(
                    "Minimum battery % for this folder (0 = off)", ruleMinBatteryText,
                    keyboardType = KeyboardType.Number,
                    enabled = !busy && !saving,
                    isError = ruleMinBattery == null || ruleMinBattery !in 0..100,
                    supportingText = if (ruleMinBattery == null || ruleMinBattery !in 0..100) {
                        "Enter a number from 0 to 100"
                    } else {
                        null
                    },
                ) { ruleMinBatteryText = it }
                SwitchRow(
                    title = "Allow Ethernet",
                    subtitle = "Treat wired Ethernet as an allowed unmetered transport",
                    checked = ruleConditionDraft.allowEthernet,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleConditionDraft = ruleConditionDraft.copy(allowEthernet = it) },
                )
                SwitchRow(
                    title = "Allow USB transport",
                    subtitle = "Allow syncing over USB tethering/transport (Android 12+)",
                    checked = ruleConditionDraft.allowUsb,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleConditionDraft = ruleConditionDraft.copy(allowUsb = it) },
                )
                SwitchRow(
                    title = "Allow VPN",
                    subtitle = "Off = defer scheduled runs while a VPN transport is active",
                    checked = ruleConditionDraft.allowVpn,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleConditionDraft = ruleConditionDraft.copy(allowVpn = it) },
                )
                SwitchRow(
                    title = "Pause in battery saver",
                    subtitle = "Defer scheduled runs while the system battery saver (power save) is on",
                    checked = ruleConditionDraft.pauseInPowerSave,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleConditionDraft = ruleConditionDraft.copy(pauseInPowerSave = it) },
                )
                SwitchRow(
                    title = "Pause on thermal stress",
                    subtitle = "Defer scheduled runs when the device reports moderate or worse thermal status",
                    checked = ruleConditionDraft.pauseOnThermalStress,
                    enabled = !busy && !saving,
                    onCheckedChange = { ruleConditionDraft = ruleConditionDraft.copy(pauseOnThermalStress = it) },
                )
                Field(
                    "Minimum network speed kbps (0 = off)", ruleConditionDraft.minNetworkSpeedKbpsText,
                    keyboardType = KeyboardType.Number,
                    enabled = !busy && !saving,
                    isError = ruleConditionBuild.speedError != null,
                    supportingText = ruleConditionBuild.speedError
                        ?: "Unknown link speed never defers; 0 = no minimum speed",
                ) { ruleConditionDraft = ruleConditionDraft.copy(minNetworkSpeedKbpsText = it) }
                if (ConditionFormUi.activeChips(ruleConditionBuild).isNotEmpty()) {
                    Text(
                        "Connection conditions: ${ConditionFormUi.activeChips(ruleConditionBuild).joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    DiagnosticsUi.RELIABILITY_HELP,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("Notifications for this folder", style = MaterialTheme.typography.labelMedium)
                SwitchRow(
                    title = "Show notification on sync success",
                    checked = notifySuccess,
                    enabled = !busy && !saving,
                    onCheckedChange = { notifySuccess = it },
                )
                SwitchRow(
                    title = "Show notification when changes occur",
                    checked = notifyChanges,
                    enabled = !busy && !saving,
                    onCheckedChange = { notifyChanges = it },
                )
                SwitchRow(
                    title = "Show notification on sync error",
                    checked = notifyErrors,
                    enabled = !busy && !saving,
                    onCheckedChange = { notifyErrors = it },
                )
            }
        }

        if (showReview) {
            Text(
                "Review",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { heading() },
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsSummaryRow("Rule name", name.ifBlank { "(none)" })
                    SettingsSummaryRow("Server", selectedProfile?.name ?: "(none)")
                    SettingsSummaryRow(
                        "Local Folder",
                        (mediaStoreSource?.displayLabel ?: localLabel).ifBlank { "(not picked)" },
                    )
                    SettingsSummaryRow("Remote Folder", remoteSummary)
                    SettingsSummaryRow("Direction", modeLabel(mode))
                    SettingsSummaryRow("Sync conditions", conditionsSummary)
                    SettingsSummaryRow("Remote listing", SyncCollectionUi.reviewSummary(useSyncCollection))
                    SettingsSummaryRow(
                        "Bandwidth limits",
                        if (bandwidthOverrideValidation.valid) {
                            BandwidthUi.previewRuleSummary(state.settings, bandwidthOverrideValidation)
                        } else {
                            "Fix bandwidth override errors"
                        },
                    )
                    SettingsSummaryRow("Schedule", draftScheduleSummary)
                    SettingsSummaryRow("Advanced filters", filterSummary ?: "None")
                }
            }
            Spacer(Modifier.height(8.dp))
            WarningCard(
                "Files present on both sides are never overwritten automatically. " +
                    "Save to create this rule; the first sync will upload/download missing files only.",
                isError = false,
            )
            if (existing != null) {
                Spacer(Modifier.height(8.dp))
                WarningCard(
                    "Changing the local source/folder, remote directory, filters, hidden-file option, encryption, " +
                        "size padding or folder-name hiding resets this rule's sync records and delete-after timers.",
                    isError = false,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        } // end scrollable form column
        if (!isAdd) {
            StickyActionBar(
                saveLabel = "Save folder rule",
                saveEnabled = !busy && !saving,
                cancelEnabled = !busy && !saving,
                onCancel = {
                    if (dirty) {
                        showCancelConfirm = true
                    } else {
                        releasePendingGrants()
                        onDone()
                    }
                },
                onSave = { trySave() },
            )
        } else {
            WizardFooter(
                leftLabel = if (step == 0) "Cancel" else "Back",
                rightLabel = if (step == 3) "Add folder rule" else "Continue",
                leftEnabled = !saving,
                rightEnabled = !saving && !busy,
                saving = saving && step == 3,
                onLeft = {
                    if (step == 0) {
                        if (dirty) {
                            showCancelConfirm = true
                        } else {
                            releasePendingGrants()
                            onDone()
                        }
                    } else {
                        step -= 1
                    }
                },
                onRight = {
                    when (step) {
                        0 -> if (validateSourceStep()) step = 1
                        1 -> step = 2
                        2 -> if (validateConditionsStep()) step = 3
                        else -> trySave()
                    }
                },
            )
        }
    } // end form column

    if (showCancelConfirm) {
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Discard unsaved changes?") },
            text = { Text("The folder rule form has not been saved. Discard it?") },
            confirmButton = {
                TextButton(onClick = {
                    showCancelConfirm = false
                    releasePendingGrants()
                    onDone()
                }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showCancelConfirm = false }) { Text("Keep editing") }
            },
            onDismissRequest = { showCancelConfirm = false },
        )
    }

    pendingTemplate?.let { template ->
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            },
            title = { Text("Apply ${template.title} template?") },
            text = {
                Text(
                    "${template.description}\n\nThis replaces the sync direction, file types, subfolder/hidden " +
                        "options, advanced include/exclude filters (including regex, size and date limits) and " +
                        "local source choice (SAF folder vs device media) with the template defaults. " +
                        "Encryption, schedule and notifications are unchanged.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingTemplate = null
                    applyTemplateFields(template)
                }) { Text("Apply template") }
            },
            dismissButton = {
                TextButton(onClick = { pendingTemplate = null }) { Text("Cancel") }
            },
            onDismissRequest = { pendingTemplate = null },
        )
    }

    if (showDisableEncryptionConfirm) {
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Turn off encryption?") },
            text = {
                Text(
                    "The stored passphrase for this rule will be removed and this rule's sync records reset. " +
                        "Files already uploaded as .enc stay encrypted and can only be read again if you " +
                        "re-enter the same passphrase later. New files are uploaded unencrypted, and " +
                        "the old .enc files on the server will be downloaded as opaque .enc files " +
                        "(not decrypted) in download/two-way mode. A fresh remote directory is recommended.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDisableEncryptionConfirm = false
                    encryption = false
                    passphrase = ""
                    passphraseConfirm = ""
                    encryptFilenames = false
                    padEncryptedSizes = false
                    encryptFolderNames = false
                    // Stays cleared even if encryption is toggled back on
                    // before saving, so a new passphrase is required.
                    passphraseCleared = true
                }) { Text("Turn off encryption", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDisableEncryptionConfirm = false }) { Text("Keep encryption") }
            },
            onDismissRequest = { showDisableEncryptionConfirm = false },
        )
    }

    if (showPassphraseChangeConfirm) {
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Change encryption passphrase?") },
            text = {
                Text(
                    "Files already on the server stay encrypted with the OLD passphrase. After this change " +
                        "this app can only decrypt them if you still know the old passphrase, and other " +
                        "devices must use the old passphrase for old files and the new one for new files. " +
                        "Changing the passphrase also resets this rule's delete-after-sync timers so no " +
                        "local file is auto-deleted while its remote copy may be unreadable.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPassphraseChangeConfirm = false
                    trySave(confirmPassphraseChange = true)
                }) { Text("Change passphrase", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showPassphraseChangeConfirm = false }) { Text("Cancel") }
            },
            onDismissRequest = { showPassphraseChangeConfirm = false },
        )
    }

    if (remotePickerOpen && selectedProfile != null && selectedProfilePassword != null) {
        RemoteFolderPickerDialog(
            profile = selectedProfile,
            password = selectedProfilePassword,
            initialPath = remotePath,
            onDismiss = { remotePickerOpen = false },
            onSelected = { picked ->
                remotePath = picked
                remotePickerOpen = false
                setStatus(
                    if (picked.isEmpty()) "Remote folder set to account root."
                    else "Remote folder set to /$picked.",
                )
            },
        )
    }
}


@Composable
private fun RemoteFolderPickerDialog(
    profile: ServerProfile,
    password: String,
    initialPath: String,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clientResult = remember(profile, password) {
        runCatching {
            val secrets = ServerSecretResolver.resolve(profile) { encoded, context ->
                KeystoreCrypto.decrypt(encoded, context)
            }
            WebDavClient.fromProfile(profile, password, secrets)
        }
    }
    var currentPath by rememberSaveable(profile.id) {
        mutableStateOf(WebDavPaths.normalizeRemotePath(initialPath))
    }
    var query by rememberSaveable(profile.id) { mutableStateOf("") }
    var loadAttempt by rememberSaveable(profile.id) { mutableStateOf(0) }
    var entries by remember(profile.id) { mutableStateOf<List<PropfindEntry>?>(null) }
    var serverSelfPath by remember(profile.id) { mutableStateOf("") }
    var loading by remember(profile.id) { mutableStateOf(true) }
    var error by remember(profile.id) { mutableStateOf<String?>(null) }
    var showCreate by rememberSaveable(profile.id) { mutableStateOf(false) }
    var newName by rememberSaveable(profile.id) { mutableStateOf("") }
    var createError by remember(profile.id) { mutableStateOf<String?>(null) }
    var creating by remember(profile.id) { mutableStateOf(false) }

    LaunchedEffect(profile.id, currentPath, loadAttempt) {
        val client = clientResult.getOrElse { e ->
            loading = false
            entries = null
            error = e.message ?: "Invalid server URL."
            return@LaunchedEffect
        }
        loading = true
        error = null
        entries = null
        try {
            val listed = withContext(Dispatchers.IO) {
                client.list(currentPath) to client.decodedServerPath(currentPath)
            }
            entries = listed.first
            serverSelfPath = listed.second
            loading = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            entries = null
            loading = false
            error = e.message ?: "Could not list this folder."
        }
    }

    val directories = remember(entries, serverSelfPath, query) {
        RemoteFolderUi.subdirectories(entries.orEmpty(), serverSelfPath, query)
    }
    val breadcrumbs = remember(currentPath) { RemoteFolderUi.breadcrumbs(currentPath) }
    val parent = remember(currentPath) { RemoteFolderUi.parent(currentPath) }
    val canSelect = !loading && entries != null && error == null && !creating
    val newFolderTarget = if (showCreate) RemoteFolderUi.newFolderPath(currentPath, newName) else null

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text("Choose remote folder") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item(key = "remote-current") {
                    Column {
                        Text(
                            profile.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            if (currentPath.isEmpty()) "Account root (/)" else "/$currentPath",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                item(key = "remote-breadcrumbs") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        breadcrumbs.forEachIndexed { index, (label, path) ->
                            if (index > 0) {
                                Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                enabled = !creating && path != currentPath,
                                onClick = {
                                    query = ""
                                    createError = null
                                    currentPath = path
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp),
                            ) {
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                item(key = "remote-search") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it.take(80) },
                        singleLine = true,
                        enabled = !creating,
                        shape = RoundedCornerShape(12.dp),
                        placeholder = { Text("Search this folder") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                when {
                    loading -> item(key = "remote-loading") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Loading folder…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    entries == null || error != null -> item(key = "remote-error") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                error ?: "Could not open this folder.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !creating,
                                    onClick = { loadAttempt += 1 },
                                ) { Text("Retry") }
                                if (parent != null) {
                                    OutlinedButton(
                                        enabled = !creating,
                                        onClick = {
                                            query = ""
                                            createError = null
                                            currentPath = parent
                                        },
                                    ) { Text("Go to parent") }
                                }
                            }
                        }
                    }
                    directories.isEmpty() -> item(key = "remote-empty") {
                        Text(
                            if (query.isBlank()) {
                                "No subfolders here. Choose this folder, or create a new folder below."
                            } else {
                                "No folders match your search."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    else -> items(directories, key = { "dir:${it.fileName}" }) { directory ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(
                                    enabled = !creating,
                                    role = Role.Button,
                                    onClickLabel = "Open folder ${directory.fileName}",
                                ) {
                                    query = ""
                                    createError = null
                                    currentPath = WebDavPaths.joinRelativePath(currentPath, directory.fileName)
                                }
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                                .heightIn(min = 48.dp),
                        ) {
                            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .padding(8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(FolderIcon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                directory.fileName,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item(key = "remote-new-folder-toggle") {
                    OutlinedButton(
                        enabled = !creating && !loading && entries != null && error == null,
                        onClick = {
                            showCreate = !showCreate
                            createError = null
                            newName = ""
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (showCreate) "Cancel new folder" else "New folder here")
                    }
                }
                if (showCreate) {
                    item(key = "remote-new-folder") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = newName,
                                onValueChange = {
                                    newName = it.take(200)
                                    createError = null
                                },
                                singleLine = true,
                                enabled = !creating,
                                shape = RoundedCornerShape(12.dp),
                                label = { Text("New folder name") },
                                isError = createError != null,
                                supportingText = createError?.let { message -> { Text(message) } },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = !creating && newFolderTarget != null,
                                onClick = {
                                    val target = newFolderTarget ?: return@Button
                                    val client = clientResult.getOrNull() ?: return@Button
                                    creating = true
                                    createError = null
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) { client.ensureCollection(target) }
                                            showCreate = false
                                            newName = ""
                                            query = ""
                                            currentPath = target
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            createError = e.message ?: "Could not create this folder."
                                        } finally {
                                            creating = false
                                        }
                                    }
                                },
                            ) {
                                if (creating) {
                                    CircularProgressIndicator(
                                        Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Creating…")
                                } else {
                                    Text("Create and open")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSelect,
                onClick = { onSelected(currentPath) },
            ) { Text(if (currentPath.isEmpty()) "Use account root" else "Use this folder") }
        },
        dismissButton = {
            TextButton(enabled = !creating, onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private const val PREVIEW_BUCKET_MS = 60_000L

/**
 * Stable wall-clock bucket that refreshes once per minute, keeping preview
 * calculations out of per-recomposition remember keys.
 */
@Composable
private fun rememberTimeBucketMs(bucketMs: Long = PREVIEW_BUCKET_MS): Long {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(bucketMs) {
        while (true) {
            val current = System.currentTimeMillis()
            val untilNext = bucketMs - (current % bucketMs)
            delay(untilNext.coerceAtLeast(1L))
            nowMs = System.currentTimeMillis()
        }
    }
    return nowMs
}

/**
 * Priority input that permits leading minus (KeyboardType.Number hides "-")
 * plus accessible -/+ steppers that wrap at large font scales.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PriorityField(
    value: String,
    error: String?,
    enabled: Boolean,
    supportingText: String,
    onValueChange: (String) -> Unit,
) {
    Field(
        "Priority (-10 to 10, higher runs first)",
        value,
        keyboardType = KeyboardType.Text,
        enabled = enabled,
        isError = error != null,
        supportingText = error ?: supportingText,
        onValueChange = onValueChange,
    )
    val current = value.trim().toIntOrNull()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
    ) {
        OutlinedButton(
            onClick = {
                if (current != null) {
                    onValueChange((current - 1).coerceAtLeast(ScheduleFormUi.PRIORITY_MIN).toString())
                }
            },
            enabled = enabled && current != null && current > ScheduleFormUi.PRIORITY_MIN,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { contentDescription = "Decrease priority by 1" },
        ) { Text("−1 priority") }
        OutlinedButton(
            onClick = {
                if (current != null) {
                    onValueChange((current + 1).coerceAtMost(ScheduleFormUi.PRIORITY_MAX).toString())
                }
            },
            enabled = enabled && current != null && current < ScheduleFormUi.PRIORITY_MAX,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { contentDescription = "Increase priority by 1" },
        ) { Text("+1 priority") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleSpecEditor(
    draft: ScheduleFormUi.ScheduleDraft,
    onDraftChange: (ScheduleFormUi.ScheduleDraft) -> Unit,
    build: ScheduleFormUi.ScheduleBuild,
    nowMs: Long,
    zone: ZoneId,
    lastActualRunMs: Long?,
    enabled: Boolean,
    showPriority: Boolean,
    legacyLabel: String,
) {
    val previewBucket = nowMs / PREVIEW_BUCKET_MS
    val cronDraftKey = draft.cronText to draft.enabled
    val cronDescriptionState = remember {
        mutableStateOf<Pair<Pair<String, Boolean>, String?>?>(null)
    }
    LaunchedEffect(cronDraftKey) {
        val key = cronDraftKey
        val description = if (key.second && key.first.isNotBlank()) {
            withContext(Dispatchers.Default) { ScheduleFormUi.cronDescription(key.first) }
        } else {
            null
        }
        cronDescriptionState.value = key to description
    }
    val cronDescriptionReady = cronDescriptionState.value?.takeIf { it.first == cronDraftKey }
    val cronDescription = cronDescriptionReady?.second
    val cronDescriptionPending = cronDraftKey.second && cronDraftKey.first.isNotBlank() && cronDescriptionReady == null
    var previewLabels by remember(build.spec, zone, lastActualRunMs) {
        mutableStateOf<List<String>?>(if (build.spec == null) emptyList() else null)
    }
    LaunchedEffect(build.spec, zone, lastActualRunMs, previewBucket) {
        val spec = build.spec
        previewLabels = if (spec == null) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                ScheduleFormUi.previewRunLabels(
                    spec = spec,
                    nowMs = nowMs,
                    zone = zone,
                    lastActualRunMs = lastActualRunMs,
                    count = 3,
                )
            }
        }
    }
    val summary = when {
        !draft.enabled -> legacyLabel
        build.cronPending -> "Checking schedule…"
        build.spec != null -> ScheduleFormUi.summary(build.spec, 0, if (showPriority) build.priority else 0)
        else -> "Advanced schedule (fix errors)"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SwitchRow(
            title = "Use advanced schedule",
            subtitle = "Interval, weekdays, time windows, cron and skip-if-recent override the simple schedule",
            checked = draft.enabled,
            enabled = enabled,
            onCheckedChange = { onDraftChange(draft.copy(enabled = it)) },
        )
        if (!draft.enabled) {
            Text(
                "Current schedule: $legacyLabel. Turn on advanced schedule to use flexible rules.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (showPriority) {
                PriorityField(
                    value = draft.priorityText,
                    error = build.priorityError,
                    enabled = enabled,
                    supportingText = "0 = normal priority; ties keep stored rule order",
                ) { onDraftChange(draft.copy(priorityText = it)) }
            }
        } else {
            if (build.errors.isNotEmpty()) {
                Text(
                    "Advanced schedule (${build.errors.size} error${if (build.errors.size == 1) "" else "s"}): " +
                        build.errors.first(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Field(
                "Interval minutes (15–10080, blank = none)",
                draft.intervalText,
                keyboardType = KeyboardType.Number,
                enabled = enabled,
                isError = build.intervalError != null,
                supportingText = build.intervalError
                    ?: "Minimum time between actual runs (15–10080 min); blank = no interval minimum",
            ) { onDraftChange(draft.copy(intervalText = it)) }
            Text("Weekdays (none selected = every day)", style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ScheduleFormUi.weekdayNames.forEach { (isoDay, label) ->
                    val selected = isoDay in draft.weekdays
                    FilterChip(
                        selected = selected,
                        onClick = {
                            val next = if (selected) draft.weekdays - isoDay else draft.weekdays + isoDay
                            onDraftChange(draft.copy(weekdays = next))
                        },
                        enabled = enabled,
                        label = { Text(label) },
                        leadingIcon = if (selected) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "$label weekday${if (selected) ", selected" else ""}"
                        },
                    )
                }
            }
            Text(
                "Time windows (local same-day, end exclusive; none = all day)",
                style = MaterialTheme.typography.labelMedium,
            )
            val largeFont = LocalDensity.current.fontScale >= 1.5f
            draft.windows.forEachIndexed { index, window ->
                val error = build.windowErrors.getOrNull(index)
                val startField: @Composable (Modifier) -> Unit = { modifier ->
                    OutlinedTextField(
                        value = window.startText,
                        onValueChange = { value ->
                            onDraftChange(
                                draft.copy(
                                    windows = draft.windows.mapIndexed { i, w ->
                                        if (i == index) w.copy(startText = value) else w
                                    },
                                ),
                            )
                        },
                        label = { Text("Start ${index + 1}") },
                        singleLine = true,
                        enabled = enabled,
                        isError = error != null,
                        shape = RoundedCornerShape(12.dp),
                        modifier = modifier,
                    )
                }
                val endField: @Composable (Modifier) -> Unit = { modifier ->
                    OutlinedTextField(
                        value = window.endText,
                        onValueChange = { value ->
                            onDraftChange(
                                draft.copy(
                                    windows = draft.windows.mapIndexed { i, w ->
                                        if (i == index) w.copy(endText = value) else w
                                    },
                                ),
                            )
                        },
                        label = { Text("End ${index + 1}") },
                        singleLine = true,
                        enabled = enabled,
                        isError = error != null,
                        shape = RoundedCornerShape(12.dp),
                        modifier = modifier,
                    )
                }
                Column {
                    if (largeFont) {
                        startField(Modifier.fillMaxWidth())
                        endField(Modifier.fillMaxWidth())
                        TextButton(
                            onClick = {
                                onDraftChange(draft.copy(windows = draft.windows.filterIndexed { i, _ -> i != index }))
                            },
                            enabled = enabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Remove time window ${index + 1}")
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            startField(Modifier.weight(1f))
                            endField(Modifier.weight(1f))
                            IconButton(
                                onClick = {
                                    onDraftChange(draft.copy(windows = draft.windows.filterIndexed { i, _ -> i != index }))
                                },
                                enabled = enabled,
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = "Remove time window ${index + 1}")
                            }
                        }
                    }
                    if (error != null) {
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
            if (draft.windows.size > 1 && build.spec != null) {
                Text(
                    "Windows in time order: ${ScheduleFormUi.formatWindows(build.spec.windows)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = {
                    onDraftChange(
                        draft.copy(
                            windows = draft.windows + ScheduleFormUi.TimeWindowDraft("09:00", "17:00"),
                        ),
                    )
                },
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Add time window")
            }
            Field(
                "Cron expression (optional, 5 fields)",
                draft.cronText,
                enabled = enabled,
                isError = build.cronError != null,
                supportingText = build.cronError
                    ?: if (cronDescriptionPending) {
                        "Checking cron expression…"
                    } else {
                        cronDescription?.let { "Meaning: $it" }
                            ?: "minute hour day month weekday · e.g. 0 9 * * 1-5 · numeric only"
                    },
            ) { onDraftChange(draft.copy(cronText = it)) }
            Field(
                "Skip if recent minutes (1–10080, blank = off)",
                draft.skipRecentText,
                keyboardType = KeyboardType.Number,
                enabled = enabled,
                isError = build.skipRecentError != null,
                supportingText = build.skipRecentError
                    ?: "Skip a scheduled run when an actual run happened within this many minutes",
            ) { onDraftChange(draft.copy(skipRecentText = it)) }
            if (showPriority) {
                PriorityField(
                    value = draft.priorityText,
                    error = build.priorityError,
                    enabled = enabled,
                    supportingText = "0 = normal priority; ties keep stored rule order",
                ) { onDraftChange(draft.copy(priorityText = it)) }
            }
            Text(
                "Summary: $summary",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (build.spec != null) {
                val labels = previewLabels
                if (labels == null) {
                    Text(
                        "Calculating next runs (preview, approximate)…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (labels.isNotEmpty()) {
                    Text(
                        "Next runs (preview, approximate):",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    labels.forEach { label ->
                        Text("• $label", style = MaterialTheme.typography.bodySmall)
                    }
                    if (lastActualRunMs != null && lastActualRunMs <= nowMs) {
                        Text(
                            "Based on last actual run ${SyncPresentation.relativeTime(nowMs, lastActualRunMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        "No upcoming run (schedule has no matching occurrence in the search range).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(
                DiagnosticsUi.SCHEDULING_HELP,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------- Settings

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    busy: Boolean,
    syncActive: Boolean,
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
    onFormOpenChange: (Boolean) -> Unit,
    debugExportVm: DebugBundleExportViewModel,
    launchDebugBundlePicker: (String) -> Boolean,
    configArchiveVm: ConfigArchiveViewModel,
    launchConfigExportPicker: (String) -> Boolean,
    launchConfigImportPicker: () -> Boolean,
) {
    val context = LocalContext.current
    val settings = state.settings
    // Non-secret draft fields survive rotation/tab switches.
    var scheduleHours by rememberSaveable { mutableStateOf(settings.scheduleHours) }
    var networkMode by rememberSaveable { mutableStateOf(settings.networkMode) }
    var chargingOnly by rememberSaveable { mutableStateOf(settings.chargingOnly) }
    var minBatteryText by rememberSaveable { mutableStateOf(settings.minBatteryPercent.toString()) }
    var themeMode by rememberSaveable { mutableStateOf(settings.themeMode) }
    var appLockEnabled by rememberSaveable { mutableStateOf(settings.appLockEnabled) }
    var appLockTimeoutSeconds by rememberSaveable { mutableIntStateOf(settings.appLockTimeoutSeconds) }
    var appLockOnScreenOff by rememberSaveable { mutableStateOf(settings.appLockOnScreenOff) }
    var logRedactionLevelName by rememberSaveable {
        mutableStateOf(SecurityUi.redactionLevelName(settings))
    }
    var hideNotificationContent by rememberSaveable {
        mutableStateOf(settings.hideNotificationContent)
    }
    var automationPluginsEnabled by rememberSaveable {
        mutableStateOf(settings.automationPluginsEnabled)
    }
    var massDeleteMaxPercentText by rememberSaveable {
        mutableStateOf(settings.massDeleteMaxPercent.toString())
    }
    var massDeleteMaxCountText by rememberSaveable {
        mutableStateOf(settings.massDeleteMaxCount.toString())
    }
    var massDeleteMinCountText by rememberSaveable {
        mutableStateOf(settings.massDeleteMinCountForPercent.toString())
    }
    var uploadLimitText by rememberSaveable {
        mutableStateOf(settings.uploadLimitKiBps.toString())
    }
    var downloadLimitText by rememberSaveable {
        mutableStateOf(settings.downloadLimitKiBps.toString())
    }
    var meteredUploadLimitText by rememberSaveable {
        mutableStateOf(settings.meteredUploadLimitKiBps.toString())
    }
    var meteredDownloadLimitText by rememberSaveable {
        mutableStateOf(settings.meteredDownloadLimitKiBps.toString())
    }
    var localHashCacheEnabled by rememberSaveable {
        mutableStateOf(settings.localHashCacheEnabled)
    }
    var verifyRemoteContent by rememberSaveable {
        mutableStateOf(settings.verifyRemoteContent)
    }
    var deviceSecure by remember { mutableStateOf(isDeviceSecure(context)) }
    val screenLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(screenLifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) deviceSecure = isDeviceSecure(context)
        }
        screenLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { screenLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Baseline/rebased settings survive our own save immediately, and an
    // external settings update (for example a configuration import) rebases
    // the form drafts/baseline to the persisted values instead of leaving
    // stale fields that could overwrite the imported configuration.
    var formBaselineSettings by remember { mutableStateOf(settings) }
    var lastSeenPersistedSettings by remember { mutableStateOf(settings) }
    var externalSettingsNotice by remember { mutableStateOf<String?>(null) }
    val baselineSettings = formBaselineSettings
    val baselineScheduleDraft = remember(baselineSettings) { ScheduleFormUi.fromSpec(baselineSettings.scheduleSpec, 0) }
    val baselineConditionDraft = remember(baselineSettings) { ConditionFormUi.draftFromSettings(baselineSettings) }
    var scheduleDraft by rememberSaveable(stateSaver = ScheduleDraftSaver) {
        mutableStateOf(baselineScheduleDraft)
    }
    var conditionDraft by rememberSaveable(stateSaver = ConditionDraftSaver) {
        mutableStateOf(baselineConditionDraft)
    }
    var saving by remember { mutableStateOf(false) }
    var showApplyConfirm by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    val minBattery = minBatteryText.trim().toIntOrNull()
    val batteryValid = minBattery != null && minBattery in 0..100
    val scheduleBuild = rememberScheduleBuild(scheduleDraft)
    val conditionBuild = remember(conditionDraft) { conditionDraft.build() }
    val scheduleErrors = scheduleBuild.errors
    val schedulePending = scheduleBuild.cronPending
    val conditionErrors = conditionBuild.errors
    val scheduleValid = scheduleErrors.isEmpty() && !schedulePending
    val conditionValid = conditionBuild.valid
    val appLockErrors = SecurityUi.validateAppLock(
        enabled = appLockEnabled,
        timeoutSeconds = appLockTimeoutSeconds,
        lockOnScreenOff = appLockOnScreenOff,
        deviceSecure = deviceSecure,
    )
    val appLockValid = appLockErrors.isEmpty()
    val safetyValidation = SafetyUi.validateSettings(
        massDeleteMaxPercentText,
        massDeleteMaxCountText,
        massDeleteMinCountText,
    )
    val bandwidthValidation = BandwidthUi.validateSettings(
        uploadLimitText,
        downloadLimitText,
        meteredUploadLimitText,
        meteredDownloadLimitText,
    )
    val redactionLevel = SecurityUi.parseRedactionLevel(logRedactionLevelName)
    val previewNowMs = rememberTimeBucketMs()
    val dirty = FormPreservation.isSettingsFormDirty(
        FormPreservation.SettingsFormState(
            scheduleHours = scheduleHours,
            networkMode = networkMode,
            chargingOnly = chargingOnly,
            minBatteryText = minBatteryText,
            themeMode = themeMode,
            scheduleDraft = scheduleDraft,
            conditionDraft = conditionDraft,
            appLockEnabled = appLockEnabled,
            appLockTimeoutSeconds = appLockTimeoutSeconds,
            appLockOnScreenOff = appLockOnScreenOff,
            logRedactionLevel = logRedactionLevelName,
            hideNotificationContent = hideNotificationContent,
            automationPluginsEnabled = automationPluginsEnabled,
            massDeleteMaxPercentText = massDeleteMaxPercentText,
            massDeleteMaxCountText = massDeleteMaxCountText,
            massDeleteMinCountText = massDeleteMinCountText,
            uploadLimitText = uploadLimitText,
            downloadLimitText = downloadLimitText,
            meteredUploadLimitText = meteredUploadLimitText,
            meteredDownloadLimitText = meteredDownloadLimitText,
            localHashCacheEnabled = localHashCacheEnabled,
            verifyRemoteContent = verifyRemoteContent,
        ),
        baselineSettings,
    )
    val draft = if (batteryValid && scheduleValid && conditionValid && appLockValid &&
        safetyValidation.valid && bandwidthValidation.valid
    ) {
        FormPreservation.preserveSettings(
            existing = settings,
            scheduleHours = scheduleHours,
            networkMode = networkMode,
            chargingOnly = chargingOnly,
            minBatteryPercent = minBattery!!,
            themeMode = themeMode,
            scheduleSpec = if (scheduleDraft.enabled) scheduleBuild.spec else null,
            allowEthernet = conditionBuild.allowEthernet,
            allowUsb = conditionBuild.allowUsb,
            allowVpn = conditionBuild.allowVpn,
            pauseInPowerSave = conditionBuild.pauseInPowerSave,
            pauseOnThermalStress = conditionBuild.pauseOnThermalStress,
            minNetworkSpeedKbps = conditionBuild.minNetworkSpeedKbps,
            appLockEnabled = appLockEnabled,
            appLockTimeoutSeconds = appLockTimeoutSeconds,
            appLockOnScreenOff = appLockOnScreenOff,
            logRedactionLevel = redactionLevel.name,
            hideNotificationContent = hideNotificationContent,
            automationPluginsEnabled = automationPluginsEnabled,
            massDeleteMaxPercent = safetyValidation.maxPercent ?: settings.massDeleteMaxPercent,
            massDeleteMaxCount = safetyValidation.maxCount ?: settings.massDeleteMaxCount,
            massDeleteMinCountForPercent = safetyValidation.minCountForPercent
                ?: settings.massDeleteMinCountForPercent,
            uploadLimitKiBps = bandwidthValidation.uploadKiBps ?: settings.uploadLimitKiBps,
            downloadLimitKiBps = bandwidthValidation.downloadKiBps ?: settings.downloadLimitKiBps,
            meteredUploadLimitKiBps = bandwidthValidation.meteredUploadKiBps
                ?: settings.meteredUploadLimitKiBps,
            meteredDownloadLimitKiBps = bandwidthValidation.meteredDownloadKiBps
                ?: settings.meteredDownloadLimitKiBps,
            localHashCacheEnabled = localHashCacheEnabled,
            verifyRemoteContent = verifyRemoteContent,
        )
    } else {
        null
    }

    // Register unsaved changes with the shell so switching tabs shows the
    // shared "Discard unsaved changes?" dialog instead of losing edits silently.
    LaunchedEffect(dirty) { onFormOpenChange(dirty) }
    DisposableEffect(Unit) { onDispose { onFormOpenChange(false) } }
    BackHandler(enabled = dirty && !saving) { showDiscardConfirm = true }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        setStatus(
            if (granted) {
                "Notifications enabled — background sync can show progress and results."
            } else {
                "Notifications are off — background sync still runs, but progress and results are only visible in the app."
            },
        )
    }
    var bundlePreparing by remember { mutableStateOf(false) }
    val bundleExporting by debugExportVm.exporting.collectAsStateWithLifecycle()
    val bundleMessage by debugExportVm.message.collectAsStateWithLifecycle()
    LaunchedEffect(bundleMessage) {
        // Atomically consume the one-shot export result so it is not replayed
        // after rotation, recomposition or leaving/returning to Settings.
        if (bundleMessage == null) return@LaunchedEffect
        val consumed = debugExportVm.consumeMessage() ?: return@LaunchedEffect
        setStatus(consumed)
    }
    // SEC-02 encrypted configuration backup state (pending crypto/SAF work is
    // held by the Activity-scoped ConfigArchiveViewModel).
    val configExportState by configArchiveVm.export.collectAsStateWithLifecycle()
    val configImportState by configArchiveVm.import.collectAsStateWithLifecycle()
    var configExportSubmitError by rememberSaveable { mutableStateOf<String?>(null) }
    var configImportSubmitError by rememberSaveable { mutableStateOf<String?>(null) }
    var configPassphrase by remember { mutableStateOf("") }
    var configPassphraseConfirm by remember { mutableStateOf("") }
    var configIncludeSecrets by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(configExportState.message) {
        if (configExportState.message == null) return@LaunchedEffect
        val consumed = configArchiveVm.consumeExportMessage() ?: return@LaunchedEffect
        setStatus(consumed)
        if (configExportState.phase == ConfigArchiveUi.ExportPhase.IDLE) {
            configPassphrase = ""
            configPassphraseConfirm = ""
        }
    }
    LaunchedEffect(configImportState.message) {
        if (configImportState.message == null) return@LaunchedEffect
        val consumed = configArchiveVm.consumeImportMessage() ?: return@LaunchedEffect
        if (configImportState.phase == ConfigArchiveUi.ImportPhase.READY) {
            configImportSubmitError = consumed
        } else {
            // Keep read/apply failures visible across rotation (saveable) in
            // the backup card; success/cancel messages are transient status.
            val isSuccess = configImportState.summary != null
            configImportSubmitError = if (isSuccess ||
                consumed == ConfigArchiveUi.IMPORT_CANCELLED_MESSAGE
            ) {
                null
            } else {
                consumed
            }
            setStatus(consumed)
        }
    }
    LaunchedEffect(configExportState.phase) {
        if (configExportState.phase == ConfigArchiveUi.ExportPhase.AWAITING_LOCATION) {
            val fileName = configArchiveVm.beginExportPickerLaunch()
            if (fileName != null) {
                if (!launchConfigExportPicker(fileName)) {
                    configArchiveVm.onExportPickerLaunchFailed()
                }
            }
        }
    }

    fun requestNotificationsIfNeeded(scheduleActive: Boolean) {
        if (scheduleActive && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    fun applyCanonicalFormState(target: AppSettings) {
        val canonical = FormPreservation.settingsFormState(target)
        formBaselineSettings = target
        externalSettingsNotice = null
        scheduleHours = canonical.scheduleHours
        networkMode = canonical.networkMode
        chargingOnly = canonical.chargingOnly
        minBatteryText = canonical.minBatteryText
        themeMode = canonical.themeMode
        scheduleDraft = canonical.scheduleDraft
        conditionDraft = canonical.conditionDraft
        appLockEnabled = canonical.appLockEnabled
        appLockTimeoutSeconds = canonical.appLockTimeoutSeconds
        appLockOnScreenOff = canonical.appLockOnScreenOff
        logRedactionLevelName = canonical.logRedactionLevel
        hideNotificationContent = canonical.hideNotificationContent
        automationPluginsEnabled = canonical.automationPluginsEnabled
        massDeleteMaxPercentText = canonical.massDeleteMaxPercentText
        massDeleteMaxCountText = canonical.massDeleteMaxCountText
        massDeleteMinCountText = canonical.massDeleteMinCountText
        uploadLimitText = canonical.uploadLimitText
        downloadLimitText = canonical.downloadLimitText
        meteredUploadLimitText = canonical.meteredUploadLimitText
        meteredDownloadLimitText = canonical.meteredDownloadLimitText
        localHashCacheEnabled = canonical.localHashCacheEnabled
        verifyRemoteContent = canonical.verifyRemoteContent
    }

    fun resetDraft() {
        val base = baselineSettings
        externalSettingsNotice = null
        scheduleHours = base.scheduleHours
        networkMode = base.networkMode
        chargingOnly = base.chargingOnly
        minBatteryText = base.minBatteryPercent.toString()
        themeMode = base.themeMode
        scheduleDraft = baselineScheduleDraft
        conditionDraft = baselineConditionDraft
        appLockEnabled = base.appLockEnabled
        appLockTimeoutSeconds = base.appLockTimeoutSeconds
        appLockOnScreenOff = base.appLockOnScreenOff
        logRedactionLevelName = SecurityUi.redactionLevelName(base)
        hideNotificationContent = base.hideNotificationContent
        automationPluginsEnabled = base.automationPluginsEnabled
        massDeleteMaxPercentText = base.massDeleteMaxPercent.toString()
        massDeleteMaxCountText = base.massDeleteMaxCount.toString()
        massDeleteMinCountText = base.massDeleteMinCountForPercent.toString()
        uploadLimitText = base.uploadLimitKiBps.toString()
        downloadLimitText = base.downloadLimitKiBps.toString()
        meteredUploadLimitText = base.meteredUploadLimitKiBps.toString()
        meteredDownloadLimitText = base.meteredDownloadLimitKiBps.toString()
        localHashCacheEnabled = base.localHashCacheEnabled
        verifyRemoteContent = base.verifyRemoteContent
    }

    LaunchedEffect(settings) {
        if (settings == lastSeenPersistedSettings) return@LaunchedEffect
        val previousPersisted = lastSeenPersistedSettings
        lastSeenPersistedSettings = settings
        val decision = FormPreservation.reconcileExternalSettingsChange(
            persistedSettings = settings,
            lastSeenPersistedSettings = previousPersisted,
            formBaseline = baselineSettings,
            formDirty = dirty,
        )
        if (decision.rebase) {
            applyCanonicalFormState(settings)
            externalSettingsNotice = if (decision.discardedEdits) {
                "Settings were updated by an imported configuration. Your unsaved settings edits were discarded."
            } else {
                "Settings were updated by an imported configuration."
            }
            if (decision.discardedEdits) {
                setStatus("Settings were updated by an imported configuration; unsaved edits were discarded.")
            }
        }
    }

    fun saveSettings(onComplete: () -> Unit = {}) {
        val newSettings = draft
        if (newSettings == null) {
            setStatus(
                when {
                    !batteryValid -> "Minimum battery must be 0–100."
                    schedulePending -> "Checking the cron schedule… try again in a moment."
                    scheduleErrors.isNotEmpty() -> "Fix the schedule errors: ${scheduleErrors.first()}"
                    conditionErrors.isNotEmpty() -> "Fix the condition errors: ${conditionErrors.first()}"
                    appLockErrors.isNotEmpty() -> "Fix app lock settings: ${appLockErrors.first()}"
                    !safetyValidation.valid -> "Fix safety settings: ${safetyValidation.firstError}"
                    !bandwidthValidation.valid -> "Fix bandwidth limits: ${bandwidthValidation.firstError}"
                    else -> "Fix the settings errors before saving."
                },
            )
            onComplete()
            return
        }
        if (saving || busy) return
        saving = true
        scope.launch {
            try {
                store.saveSettings(newSettings)
                if (AutomationPluginApprovals.shouldClearOnDisable(
                        previousEnabled = settings.automationPluginsEnabled,
                        newEnabled = newSettings.automationPluginsEnabled,
                    )
                ) {
                    runCatching {
                        AutomationPluginApprovalStore(context.applicationContext).clear()
                    }
                }
                applyCanonicalFormState(newSettings)
                SyncScheduler.schedule(context, newSettings, state.rules)
                setStatus("Settings saved and schedule applied.")
                requestNotificationsIfNeeded(DiagnosticsUi.hasScheduledBackgroundWork(newSettings))
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not save settings: ${e.message}")
            } finally {
                saving = false
                onComplete()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            externalSettingsNotice?.let { notice ->
                WarningCard(notice, isError = false)
            }
            // Appearance card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "Appearance",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(4.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        listOf(
                            ThemeMode.SYSTEM to "System",
                            ThemeMode.LIGHT to "Light",
                            ThemeMode.DARK to "Dark",
                        ).forEach { (mode, label) ->
                            val selected = themeMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = { themeMode = mode },
                                enabled = !saving,
                                label = { Text(label) },
                                leadingIcon = if (selected) {
                                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    Text(
                        "Choose Light, Dark or follow the system setting. Applied when you save.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Synced safety brake (SYNC-11) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Mass-delete safety brake",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "A sync run is blocked before any deletion, trash move or replacement when it would " +
                            "exceed these limits, or when one side looks empty while files are tracked. " +
                            "Blocked rules do not change synced/user files or records (engine temp cleanup is " +
                            "deferred; earlier rules in a multi-rule run may have completed) and stop until you " +
                            "confirm once or opt a rule in. Path and root safety checks can never be bypassed. " +
                            SafetyUi.SCOPE_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Field(
                        "Max delete percent (1–${com.webdavsync.sync.SafetyLimits.MAX_PERCENT})",
                        massDeleteMaxPercentText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = safetyValidation.percentError != null,
                        supportingText = safetyValidation.percentError
                            ?: "Percent of known files in a rule run (denominator: largest of local, remote, tracked).",
                    ) { massDeleteMaxPercentText = it }
                    Field(
                        "Max delete count per run (1–${com.webdavsync.sync.SafetyLimits.MAX_COUNT})",
                        massDeleteMaxCountText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = safetyValidation.countError != null,
                        supportingText = safetyValidation.countError
                            ?: "Hard limit including local/remote deletes, trash moves, replacements and expiry.",
                    ) { massDeleteMaxCountText = it }
                    Field(
                        "Percent brake floor (1–${com.webdavsync.sync.SafetyLimits.MAX_MIN_COUNT})",
                        massDeleteMinCountText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = safetyValidation.minCountError != null,
                        supportingText = safetyValidation.minCountError
                            ?: "Only apply the percent limit once at least this many destructive operations are planned.",
                    ) { massDeleteMinCountText = it }
                    Text(
                        SafetyUi.effectivePolicySummary(null, settings),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // App lock (SEC-01) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "App lock",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    SwitchRow(
                        title = "Require device screen lock to open the app",
                        subtitle = if (deviceSecure) {
                            SecurityUi.DEVICE_CREDENTIAL_METHOD_LABEL
                        } else {
                            SecurityUi.DEVICE_INSECURE_GUIDANCE + "."
                        },
                        checked = appLockEnabled,
                        enabled = !saving && (deviceSecure || appLockEnabled),
                        onCheckedChange = { checked ->
                            if (checked && !deviceSecure) {
                                setStatus(SecurityUi.DEVICE_INSECURE_GUIDANCE + ".")
                            } else {
                                appLockEnabled = checked
                            }
                        },
                    )
                    if (!deviceSecure) {
                        WarningCard(
                            if (appLockEnabled) {
                                "App lock is on but this device has no screen lock set up. " +
                                    "The app stays locked until you set one up in system settings."
                            } else {
                                SecurityUi.DEVICE_INSECURE_GUIDANCE + "."
                            },
                            isError = false,
                        )
                        OutlinedButton(
                            enabled = !saving,
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(AndroidSettings.ACTION_SECURITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }.onFailure {
                                    setStatus("Could not open system security settings.")
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Open security settings") }
                    } else {
                        Text(
                            "Device screen lock is set up.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        "Lock again after returning to the app",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Column(Modifier.selectableGroup()) {
                        SecurityUi.appLockTimeoutOptions().forEach { (seconds, label) ->
                            SelectableRow(
                                title = label,
                                subtitle = if (seconds == 0) {
                                    "Always ask to unlock after leaving or turning the screen off"
                                } else {
                                    null
                                },
                                selected = appLockTimeoutSeconds == seconds,
                                enabled = !saving,
                                onClick = { appLockTimeoutSeconds = seconds },
                            )
                        }
                    }
                    SwitchRow(
                        title = "Lock immediately when the screen turns off",
                        subtitle = "When off, the screen-off timeout still starts the lock timer",
                        checked = appLockOnScreenOff,
                        enabled = !saving,
                        onCheckedChange = { appLockOnScreenOff = it },
                    )
                    Text(
                        SecurityUi.APP_LOCK_DESCRIPTION,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (appLockErrors.isNotEmpty()) {
                        WarningCard(appLockErrors.first())
                    }
                }
            }

            // Automation (AUTO-04 / SEC-08) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Automation",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    SwitchRow(
                        title = "Allow automation plugins (Tasker/MacroDroid/Locale)",
                        subtitle = AutomationUi.PLUGIN_SETTING_SUBTITLE,
                        checked = automationPluginsEnabled,
                        enabled = !saving,
                        onCheckedChange = { automationPluginsEnabled = it },
                    )
                    Text(
                        AutomationUi.pluginEnabledStatus(automationPluginsEnabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (automationPluginsEnabled) {
                        WarningCard(AutomationUi.PLUGIN_ENABLE_WARNING, isError = false)
                    }
                    Text(
                        AutomationUi.SETTINGS_SECURITY_HELP,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Privacy & diagnostics (SEC-04 / UX-05) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Privacy & diagnostics",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "Log redaction (applies to logs shown in the app)",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Column(Modifier.selectableGroup()) {
                        SecurityUi.REDACTION_LEVELS.forEach { level ->
                            SelectableRow(
                                title = SecurityUi.redactionLevelLabel(level),
                                subtitle = SecurityUi.redactionLevelDescription(level),
                                selected = redactionLevel == level,
                                enabled = !saving,
                                onClick = { logRedactionLevelName = level.name },
                            )
                        }
                    }
                    Text(
                        SecurityUi.REDACTION_LIMITS_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    SwitchRow(
                        title = "Hide notification content",
                        subtitle = "Hides rule names, file paths and error text in sync notifications; " +
                            "counts and status remain visible.",
                        checked = hideNotificationContent,
                        enabled = !saving,
                        onCheckedChange = { hideNotificationContent = it },
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("Debug bundle", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Save a sanitized JSON file with app/device information, a safe settings summary, " +
                            "counts and redacted logs. Passwords, tokens, certificates and other secrets " +
                            "are always removed; export uses at least Paths redaction. Saved settings are " +
                            "used for the export.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        enabled = !saving && !bundleExporting && !bundlePreparing,
                        onClick = {
                            if (bundleExporting || bundlePreparing) return@Button
                            bundlePreparing = true
                            debugExportVm.clearMessage()
                            val snapshot = state
                            val nowMs = System.currentTimeMillis()
                            val configuredLevel = SecurityUi.parseRedactionLevel(
                                snapshot.settings.logRedactionLevel,
                            )
                            scope.launch {
                                val prepared = runCatching {
                                    withContext(Dispatchers.IO) {
                                        val input = SecurityUi.buildDebugBundleInput(
                                            state = snapshot,
                                            appVersion = com.webdavsync.BuildConfig.VERSION_NAME,
                                            deviceInfo = currentDeviceInfo(),
                                            redactionLevel = configuredLevel,
                                            nowMs = nowMs,
                                        )
                                        val bytes = DiagnosticsBundle.build(input)
                                            .toByteArray(Charsets.UTF_8)
                                        input.redactionLevel to bytes
                                    }
                                }
                                bundlePreparing = false
                                prepared.onSuccess { result ->
                                    val stored = debugExportVm.preparePending(
                                        result.first,
                                        result.second,
                                        nowMs,
                                    )
                                    if (!stored) {
                                        debugExportVm.cancelPending("Could not build the debug bundle.")
                                        setStatus("Could not build the debug bundle.")
                                        return@onSuccess
                                    }
                                    val launched = launchDebugBundlePicker(
                                        DiagnosticsBundle.fileName(nowMs),
                                    )
                                    if (!launched) {
                                        debugExportVm.cancelPending(
                                            "Could not open the file picker for the debug bundle.",
                                        )
                                        setStatus("Could not open the file picker for the debug bundle.")
                                    }
                                }.onFailure { error ->
                                    if (error is CancellationException) throw error
                                    debugExportVm.cancelPending("Could not build the debug bundle.")
                                    setStatus("Could not build the debug bundle.")
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        if (bundleExporting || bundlePreparing) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Preparing debug bundle…")
                        } else {
                            Text("Export debug bundle")
                        }
                    }
                    bundleMessage?.let { message ->
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }

            // Configuration backup (SEC-02) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val exportBusy = configExportState.busy
                val importBusy = configImportState.busy
                val backupBusy = exportBusy || importBusy
                val backupDisabled = backupBusy || saving || syncActive
                val exportProgress = ConfigArchiveUi.exportProgressLabel(configExportState.phase)
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Configuration backup",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "Export servers, folder rules, settings and sync records into a passphrase-encrypted " +
                            "archive, or import one onto this device. Logs are never included. Device-bound " +
                            "secrets are stripped unless you choose to include them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (syncActive) {
                        Text(
                            "Wait for the active sync to finish before exporting or importing configuration.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    Text("Export configuration", style = MaterialTheme.typography.titleSmall)
                    Field(
                        "Archive passphrase (min ${com.webdavsync.sync.ConfigArchive.MIN_PASSPHRASE_CHARS} characters)",
                        configPassphrase,
                        password = true,
                        enabled = !backupDisabled,
                        isError = configExportSubmitError != null,
                        supportingText = configExportSubmitError ?: ConfigArchiveUi.PASSPHRASE_HELP,
                    ) {
                        configPassphrase = it
                        if (configExportSubmitError != null) configExportSubmitError = null
                    }
                    Field(
                        "Confirm passphrase",
                        configPassphraseConfirm,
                        password = true,
                        enabled = !backupDisabled,
                        isError = configExportSubmitError != null && configPassphraseConfirm.isNotEmpty(),
                    ) {
                        configPassphraseConfirm = it
                        if (configExportSubmitError != null) configExportSubmitError = null
                    }
                    SwitchRow(
                        title = "Include saved secrets",
                        subtitle = ConfigArchiveUi.INCLUDE_SECRETS_DESCRIPTION,
                        checked = configIncludeSecrets,
                        enabled = !backupDisabled,
                        onCheckedChange = { configIncludeSecrets = it },
                    )
                    if (exportBusy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                exportProgress ?: "Exporting configuration…",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        if (configExportState.phase == ConfigArchiveUi.ExportPhase.ENCRYPTING ||
                            configExportState.phase == ConfigArchiveUi.ExportPhase.AWAITING_LOCATION
                        ) {
                            TextButton(
                                enabled = true,
                                onClick = {
                                    configPassphrase = ""
                                    configPassphraseConfirm = ""
                                    configExportSubmitError = null
                                    configArchiveVm.cancelExport()
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Cancel export") }
                        }
                    }
                    Button(
                        enabled = !backupDisabled,
                        onClick = {
                            val validation = ConfigArchiveUi.validateNewPassphrase(
                                configPassphrase,
                                configPassphraseConfirm,
                            )
                            if (validation != null) {
                                configExportSubmitError = validation
                            } else {
                                val passphrase = configPassphrase
                                val includeSecrets = configIncludeSecrets
                                configPassphrase = ""
                                configPassphraseConfirm = ""
                                configExportSubmitError = null
                                configArchiveVm.startExport(
                                    appState = state,
                                    passphrase = passphrase,
                                    includeSecrets = includeSecrets,
                                    nowMs = System.currentTimeMillis(),
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text("Export encrypted configuration")
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("Import configuration", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Choose an encrypted configuration archive, then enter its passphrase and choose " +
                            "Merge or Replace. Imported secrets are re-encrypted with this device's Keystore; " +
                            "unreadable entries are skipped with warnings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (configImportState.phase == ConfigArchiveUi.ImportPhase.READING) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Reading configuration file…",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                    OutlinedButton(
                        enabled = !backupDisabled,
                        onClick = {
                            configImportSubmitError = null
                            if (!launchConfigImportPicker()) {
                                setStatus(ConfigArchiveUi.PICKER_ERROR_MESSAGE)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text("Choose configuration archive to import…")
                    }
                    if (!configImportState.dialogVisible && configImportSubmitError != null) {
                        Text(
                            configImportSubmitError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    Text(
                        ConfigArchiveUi.SECRETS_NOT_INCLUDED_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Storage & records summary card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val records = state.syncedFiles
                val activeRecords = records.count { !it.tombstone }
                val tombstones = records.count { it.tombstone }
                val localBytes = records.filter { !it.tombstone && it.localSize > 0 }.sumOf { it.localSize }
                val remoteBytes = records.filter { !it.tombstone && it.remoteSize > 0 }.sumOf { it.remoteSize }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Storage & sync records",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    SettingsSummaryRow("Tracked files", "$activeRecords")
                    SettingsSummaryRow("Expired tombstones", "$tombstones")
                    SettingsSummaryRow("Recorded local size", SyncPresentation.formatBytes(localBytes))
                    SettingsSummaryRow("Recorded server size", SyncPresentation.formatBytes(remoteBytes))
                    Text(
                        "Sizes come from the last verified sync of each tracked file. Records are stored only " +
                            "on this device; clearing app data does not delete files on the server.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Schedule card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Auto-sync schedule", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Column(Modifier.selectableGroup()) {
                        listOf(
                            0 to "Manual only",
                            1 to "Every hour",
                            4 to "Every 4 hours",
                            6 to "Every 6 hours",
                            12 to "Every 12 hours",
                            24 to "Every 24 hours",
                        ).forEach { (hours, label) ->
                            SelectableRow(
                                title = label,
                                subtitle = if (hours == 0) "Use the Sync now button" else null,
                                selected = scheduleHours == hours,
                                enabled = !saving && ScheduleFormUi.legacyControlsEnabled(scheduleDraft.enabled),
                                onClick = { scheduleHours = hours },
                            )
                        }
                    }
                    ScheduleFormUi.legacyOverrideNote(
                        advancedEnabled = scheduleDraft.enabled,
                        legacyLabel = ScheduleFormUi.legacySummary(scheduleHours),
                    )?.let { note ->
                        Text(
                            note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    ScheduleSpecEditor(
                        draft = scheduleDraft,
                        onDraftChange = { scheduleDraft = it },
                        build = scheduleBuild,
                        nowMs = previewNowMs,
                        zone = ZoneId.systemDefault(),
                        lastActualRunMs = null,
                        enabled = !saving,
                        showPriority = false,
                        legacyLabel = ScheduleFormUi.legacySummary(scheduleHours),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        DiagnosticsUi.settingsWorkerTickPreview(
                            draft = draft,
                            saved = baselineSettings,
                            rules = state.rules,
                        ).text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        DiagnosticsUi.SCHEDULING_HELP,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    WarningCard(
                        "Periodic runs are best-effort: Android schedules them inexactly and may delay them " +
                            "further under battery optimisation (Doze). Android 15+ also limits 'data sync' " +
                            "foreground services to 6 hours per 24 hours.",
                        isError = false,
                    )
                }
            }

            // Network card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Sync over", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Column(Modifier.selectableGroup()) {
                        SelectableRow(
                            title = "Wi-Fi / unmetered only",
                            subtitle = "Android decides what counts as unmetered (usually Wi-Fi or ethernet; some Wi-Fi hotspots count as metered)",
                            selected = networkMode == NetworkMode.WIFI_ONLY,
                            enabled = !saving,
                            onClick = { networkMode = NetworkMode.WIFI_ONLY },
                        )
                        SelectableRow(
                            title = "Any network",
                            subtitle = "Includes mobile data — may use your data plan",
                            selected = networkMode == NetworkMode.ANY_NETWORK,
                            enabled = !saving,
                            onClick = { networkMode = NetworkMode.ANY_NETWORK },
                        )
                    }
                    Text(
                        "This is one app-wide setting, not per folder and not tied to a specific Wi-Fi name. " +
                            "Sync now always bypasses it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Battery card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Battery", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    SwitchRow(
                        title = "Only while charging",
                        checked = chargingOnly,
                        enabled = !saving,
                        onCheckedChange = { chargingOnly = it },
                    )
                    Field(
                        "Minimum battery % to start (0 = off)", minBatteryText,
                        keyboardType = KeyboardType.Number,
                        enabled = !saving,
                        isError = !batteryValid,
                        supportingText = if (!batteryValid) "Enter a number from 0 to 100" else null,
                    ) { minBatteryText = it }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        listOf(0, 20, 50, 80).forEach { preset ->
                            val selected = minBattery == preset
                            FilterChip(
                                selected = selected,
                                onClick = { minBatteryText = preset.toString() },
                                enabled = !saving,
                                label = { Text("$preset%") },
                                leadingIcon = if (selected) {
                                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Checked when a scheduled run starts: below the % (and not charging) " +
                            "the run is postponed, not failed. While charging (or plugged in), the % is ignored. " +
                            "Sync now always bypasses these gates.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Device & network conditions card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "Device & network conditions",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(4.dp))
                    SwitchRow(
                        title = "Allow Ethernet",
                        subtitle = "Treat wired Ethernet as an allowed unmetered transport",
                        checked = conditionDraft.allowEthernet,
                        enabled = !saving,
                        onCheckedChange = { conditionDraft = conditionDraft.copy(allowEthernet = it) },
                    )
                    SwitchRow(
                        title = "Allow USB transport",
                        subtitle = "Allow syncing over USB tethering/transport (Android 12+)",
                        checked = conditionDraft.allowUsb,
                        enabled = !saving,
                        onCheckedChange = { conditionDraft = conditionDraft.copy(allowUsb = it) },
                    )
                    SwitchRow(
                        title = "Allow VPN",
                        subtitle = "Off = defer scheduled runs while a VPN transport is active",
                        checked = conditionDraft.allowVpn,
                        enabled = !saving,
                        onCheckedChange = { conditionDraft = conditionDraft.copy(allowVpn = it) },
                    )
                    SwitchRow(
                        title = "Pause in battery saver",
                        subtitle = "Defer scheduled runs while the system battery saver (power save) is on",
                        checked = conditionDraft.pauseInPowerSave,
                        enabled = !saving,
                        onCheckedChange = { conditionDraft = conditionDraft.copy(pauseInPowerSave = it) },
                    )
                    SwitchRow(
                        title = "Pause on thermal stress",
                        subtitle = "Defer scheduled runs when the device reports moderate or worse thermal status",
                        checked = conditionDraft.pauseOnThermalStress,
                        enabled = !saving,
                        onCheckedChange = { conditionDraft = conditionDraft.copy(pauseOnThermalStress = it) },
                    )
                    Field(
                        "Minimum network speed kbps (0 = off)",
                        conditionDraft.minNetworkSpeedKbpsText,
                        keyboardType = KeyboardType.Number,
                        enabled = !saving,
                        isError = conditionBuild.speedError != null,
                        supportingText = conditionBuild.speedError
                            ?: "Unknown link speed never defers; 0 = no minimum speed",
                    ) { conditionDraft = conditionDraft.copy(minNetworkSpeedKbpsText = it) }
                    Text(
                        "Conditions: ${ConditionFormUi.summary(conditionBuild)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        DiagnosticsUi.RELIABILITY_HELP,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Bandwidth limits (XFER-04) card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Bandwidth limits",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        BandwidthUi.UNIT_HINT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Field(
                        "Wi-Fi / unmetered upload limit (KiB/s, 0 = unlimited)",
                        uploadLimitText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = bandwidthValidation.uploadError != null,
                        supportingText = bandwidthValidation.uploadError
                            ?: "Applies to upload file body bytes on unmetered networks (e.g. Wi-Fi/ethernet).",
                    ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) uploadLimitText = it }
                    Field(
                        "Wi-Fi / unmetered download limit (KiB/s, 0 = unlimited)",
                        downloadLimitText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = bandwidthValidation.downloadError != null,
                        supportingText = bandwidthValidation.downloadError
                            ?: "Applies to download file body bytes on unmetered networks.",
                    ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) downloadLimitText = it }
                    Field(
                        "Mobile / metered upload limit (KiB/s, 0 = unlimited)",
                        meteredUploadLimitText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = bandwidthValidation.meteredUploadError != null,
                        supportingText = bandwidthValidation.meteredUploadError
                            ?: "Used when the active network is metered/mobile or its state is unknown.",
                    ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) meteredUploadLimitText = it }
                    Field(
                        "Mobile / metered download limit (KiB/s, 0 = unlimited)",
                        meteredDownloadLimitText,
                        enabled = !saving,
                        keyboardType = KeyboardType.Number,
                        isError = bandwidthValidation.meteredDownloadError != null,
                        supportingText = bandwidthValidation.meteredDownloadError
                            ?: "Used when the active network is metered/mobile or its state is unknown.",
                    ) { if (it.isEmpty() || it.all { c -> c.isDigit() }) meteredDownloadLimitText = it }
                    Text(
                        "Current: " + (draft?.let { BandwidthUi.settingsSummary(it) }
                            ?: BandwidthUi.settingsSummary(settings)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        BandwidthUi.HELP_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        BandwidthUi.SCHEDULE_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // SYNC-01/ARCH-04 local hash cache card (opt-in device-local index)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        HashCacheUi.TITLE,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    SwitchRow(
                        title = HashCacheUi.TOGGLE_TITLE,
                        subtitle = HashCacheUi.TOGGLE_SUBTITLE,
                        checked = localHashCacheEnabled,
                        enabled = !saving,
                        onCheckedChange = { localHashCacheEnabled = it },
                    )
                    Text(
                        HashCacheUi.summary(localHashCacheEnabled, state.localHashCache.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        HashCacheUi.HELP_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    WarningCard(HashCacheUi.TRUST_WARNING, isError = false)
                    OutlinedButton(
                        enabled = HashCacheUi.clearEnabled(
                            entries = state.localHashCache.size,
                            saving = saving,
                            busy = busy,
                            syncActive = syncActive,
                        ),
                        onClick = {
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { store.clearLocalHashCache() }
                                    setStatus(HashCacheUi.CLEAR_SUCCESS)
                                    onChanged()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    setStatus(HashCacheUi.CLEAR_FAILURE)
                                }
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(HashCacheUi.CLEAR_BUTTON) }
                }
            }

            // SYNC-02 remote content verification card (opt-in default off)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        RemoteVerifyUi.TITLE,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    SwitchRow(
                        title = RemoteVerifyUi.TOGGLE_TITLE,
                        subtitle = RemoteVerifyUi.TOGGLE_SUBTITLE,
                        checked = verifyRemoteContent,
                        enabled = !saving,
                        onCheckedChange = { verifyRemoteContent = it },
                    )
                    Text(
                        RemoteVerifyUi.summary(verifyRemoteContent),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        RemoteVerifyUi.HELP_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    WarningCard(RemoteVerifyUi.TRUST_WARNING, isError = false)
                }
            }

            // Background reliability card
            val powerManager = remember(context) {
                runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
            }
            var batteryExempt by remember { mutableStateOf<Boolean?>(null) }
            fun refreshBatteryStatus() {
                batteryExempt = batteryOptimizationExempt(context, powerManager)
            }
            LaunchedEffect(powerManager, context) { refreshBatteryStatus() }
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) refreshBatteryStatus()
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            val batteryGuidance = DiagnosticsUi.batteryOptimizationGuidance(batteryExempt)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "Background reliability",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Battery optimisation: ${batteryGuidance.statusLabel}",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (batteryExempt == true) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Text(
                        batteryGuidance.guidance,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Denying notifications does not stop sync, but hides its progress and result notices. " +
                            "Scheduled runs that are deferred or stopped are recorded in Logs with the reason.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure {
                                runCatching {
                                    context.startActivity(
                                        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                            .setData("package:${context.packageName}".toUri())
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                                setStatus("Could not open battery settings directly — opened App info instead.")
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(batteryGuidance.buttonLabel) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        StickyActionBar(
            saveLabel = "Save settings",
            saveEnabled = dirty && batteryValid && scheduleValid && conditionValid &&
                appLockValid && !saving && !busy,
            cancelEnabled = !saving,
            onCancel = {
                if (dirty) showDiscardConfirm = true else resetDraft()
            },
            onSave = {
                if (!dirty) {
                    setStatus("No settings changes to save.")
                } else if (!batteryValid) {
                    setStatus("Minimum battery must be 0–100.")
                } else if (schedulePending) {
                    setStatus("Checking the cron schedule… try again in a moment.")
                } else if (scheduleErrors.isNotEmpty()) {
                    setStatus("Fix the schedule errors: ${scheduleErrors.first()}")
                } else if (conditionErrors.isNotEmpty()) {
                    setStatus("Fix the condition errors: ${conditionErrors.first()}")
                } else if (!appLockValid) {
                    setStatus("Fix app lock settings: ${appLockErrors.first()}")
                } else if (!saving && !busy) {
                    showApplyConfirm = true
                }
            },
        )
    }

    if (showApplyConfirm) {
        AlertDialog(
            onDismissRequest = { if (!saving) showApplyConfirm = false },
            icon = {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            title = { Text("Apply sync settings?") },
            text = {
                val c = draft
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (c != null) {
                        SettingsSummaryRow(
                            "Schedule",
                            ScheduleFormUi.globalScheduleSummary(c),
                        )
                        SettingsSummaryRow(
                            "Network",
                            if (c.networkMode == NetworkMode.WIFI_ONLY) "Wi-Fi / unmetered only" else "Any network (may use mobile data)",
                        )
                        SettingsSummaryRow(
                            "Conditions",
                            ConditionFormUi.summary(
                                c.allowEthernet,
                                c.allowUsb,
                                c.allowVpn,
                                c.pauseInPowerSave,
                                c.pauseOnThermalStress,
                                c.minNetworkSpeedKbps,
                            ),
                        )
                        SettingsSummaryRow(
                            "Battery",
                            (if (c.chargingOnly) "Only while charging" else "Any battery level") +
                                if (c.minBatteryPercent > 0) " · min ${c.minBatteryPercent}%" else "",
                        )
                        SettingsSummaryRow(
                            "Appearance",
                            when (c.themeMode) {
                                ThemeMode.SYSTEM -> "Follow system"
                                ThemeMode.LIGHT -> "Light"
                                ThemeMode.DARK -> "Dark"
                            },
                        )
                        SettingsSummaryRow(
                            "App lock",
                            SecurityUi.appLockSummary(c),
                        )
                        SettingsSummaryRow(
                            "Log redaction",
                            SecurityUi.redactionLevelLabel(
                                SecurityUi.parseRedactionLevel(c.logRedactionLevel),
                            ),
                        )
                        SettingsSummaryRow(
                            "Notification privacy",
                            if (c.hideNotificationContent) {
                                "Hide rule names, paths and error text"
                            } else {
                                "Show notification details"
                            },
                        )
                        SettingsSummaryRow(
                            "Automation plugins",
                            AutomationUi.settingsAutomationSummary(c.automationPluginsEnabled),
                        )
                        SettingsSummaryRow(
                            "Local hash cache",
                            HashCacheUi.toggleSummary(c.localHashCacheEnabled),
                        )
                        SettingsSummaryRow(
                            "Remote content verification",
                            RemoteVerifyUi.toggleSummary(c.verifyRemoteContent),
                        )
                    }
                    Text(
                        "The next scheduled run uses these settings immediately. " +
                            "Sync now always bypasses schedule, network and battery gates.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = dirty && batteryValid && scheduleValid && conditionValid &&
                        appLockValid && !saving && !busy,
                    onClick = {
                        saveSettings { showApplyConfirm = false }
                    },
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (saving) "Applying…" else "Apply changes")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !saving,
                    onClick = { showApplyConfirm = false },
                ) { Text("Keep editing") }
            },
        )
    }

    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Discard settings changes?") },
            text = {
                Text(
                    "Your edited schedule, conditions, network, battery, app lock or privacy " +
                        "settings have not been saved.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardConfirm = false
                    resetDraft()
                }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirm = false }) { Text("Keep editing") }
            },
        )
    }

    val pendingImport = configImportState.pending
    if (configImportState.dialogVisible && pendingImport != null) {
        val importApplying = configImportState.phase == ConfigArchiveUi.ImportPhase.APPLYING
        ConfigImportDialog(
            pending = pendingImport,
            importing = configImportState.phase == ConfigArchiveUi.ImportPhase.IMPORTING ||
                importApplying,
            applying = importApplying,
            serverError = configImportSubmitError,
            onClearError = { configImportSubmitError = null },
            onCancel = {
                configImportSubmitError = null
                configArchiveVm.cancelImport()
            },
            onStart = { passphrase, mode, conflictPolicy ->
                configImportSubmitError = null
                val accepted = configArchiveVm.startImport(passphrase, mode, conflictPolicy)
                if (accepted) {
                    configPassphrase = ""
                    configPassphraseConfirm = ""
                }
                accepted
            },
        )
    }
    configImportState.summary?.let { summary ->
        ConfigArchiveSummaryDialog(
            title = "Configuration imported",
            lines = summary.lines(),
            onDismiss = { configArchiveVm.dismissImportSummary() },
        )
    }
    configExportState.summary?.let { summary ->
        ConfigArchiveSummaryDialog(
            title = "Configuration exported",
            lines = summary.lines(),
            onDismiss = { configArchiveVm.dismissExportSummary() },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConfigImportDialog(
    pending: ConfigArchiveUi.PendingConfigImport,
    importing: Boolean,
    applying: Boolean,
    serverError: String?,
    onClearError: () -> Unit,
    onCancel: () -> Unit,
    onStart: (String, ImportMode, MergeConflictPolicy) -> Boolean,
) {
    var passphrase by remember { mutableStateOf("") }
    var mode by rememberSaveable { mutableStateOf(ConfigArchiveUi.DEFAULT_IMPORT_MODE) }
    var conflictPolicy by rememberSaveable { mutableStateOf(ConfigArchiveUi.DEFAULT_CONFLICT_POLICY) }
    var localError by remember { mutableStateOf<String?>(null) }
    var showConfirm by remember { mutableStateOf(false) }
    val shownError = localError ?: serverError

    fun beginImport() {
        if (onStart(passphrase, mode, conflictPolicy)) {
            passphrase = ""
            localError = null
            onClearError()
        }
    }

    fun submit() {
        val validation = ConfigArchiveUi.validateImportPassphrase(passphrase)
        if (validation != null) {
            localError = validation
            return
        }
        localError = null
        if (ConfigArchiveUi.requiresExplicitConfirmation(mode, conflictPolicy)) {
            showConfirm = true
        } else {
            beginImport()
        }
    }

    AlertDialog(
        onDismissRequest = { if (!importing) onCancel() },
        icon = {
            Icon(
                Icons.Filled.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text("Import configuration") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("File: ${pending.displayLabel}", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Importing replaces or merges saved servers, folder rules, settings and sync records. " +
                        "Logs are not in the archive and are kept. Imported secrets are encrypted with this " +
                        "device's Keystore.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Field(
                    "Archive passphrase",
                    passphrase,
                    password = true,
                    enabled = !importing,
                    isError = shownError != null,
                    supportingText = shownError,
                ) {
                    passphrase = it
                    localError = null
                    if (serverError != null) onClearError()
                }
                Text("Import mode", style = MaterialTheme.typography.titleSmall)
                Column(Modifier.selectableGroup()) {
                    listOf(ImportMode.MERGE, ImportMode.REPLACE).forEach { option ->
                        SelectableRow(
                            title = ConfigArchiveUi.importModeLabel(option),
                            subtitle = ConfigArchiveUi.importModeDescription(option),
                            selected = mode == option,
                            enabled = !importing,
                            onClick = {
                                mode = option
                                if (option != ImportMode.MERGE) {
                                    conflictPolicy = ConfigArchiveUi.DEFAULT_CONFLICT_POLICY
                                }
                                localError = null
                            },
                        )
                    }
                }
                if (ConfigArchiveUi.conflictPolicyApplies(mode)) {
                    Text("If a server or folder rule already exists", style = MaterialTheme.typography.titleSmall)
                    Column(Modifier.selectableGroup()) {
                        listOf(
                            MergeConflictPolicy.FAIL,
                            MergeConflictPolicy.SKIP_EXISTING,
                            MergeConflictPolicy.REPLACE_EXISTING,
                        ).forEach { policy ->
                            SelectableRow(
                                title = ConfigArchiveUi.conflictPolicyLabel(policy),
                                subtitle = ConfigArchiveUi.conflictPolicyDescription(policy),
                                selected = conflictPolicy == policy,
                                enabled = !importing,
                                onClick = {
                                    conflictPolicy = policy
                                    localError = null
                                },
                            )
                        }
                    }
                }
                ConfigArchiveUi.confirmationMessage(mode, conflictPolicy)?.let { message ->
                    WarningCard(message)
                }
                if (importing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            if (applying) {
                                "Saving imported configuration…"
                            } else {
                                "Decrypting and importing configuration…"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !importing,
                onClick = { submit() },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    when {
                        applying -> "Saving…"
                        importing -> "Importing…"
                        else -> "Import configuration"
                    },
                )
            }
        },
        dismissButton = {
            // Applying is non-cancellable: hide Stop/Cancel in that phase.
            if (!applying) {
                TextButton(
                    enabled = true,
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (importing) "Stop import" else "Cancel") }
            }
        },
    )

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            icon = {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = {
                Text(
                    ConfigArchiveUi.confirmationTitle(mode, conflictPolicy) ?: "Confirm import",
                )
            },
            text = { Text(ConfigArchiveUi.confirmationMessage(mode, conflictPolicy).orEmpty()) },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirm = false
                        beginImport()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        if (mode == ImportMode.REPLACE) "Replace configuration" else "Merge and replace",
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("Keep editing") }
            },
        )
    }
}

@Composable
private fun ConfigArchiveSummaryDialog(
    title: String,
    lines: List<String>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Filled.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                lines.forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun WizardFooter(
    leftLabel: String,
    rightLabel: String,
    leftEnabled: Boolean,
    rightEnabled: Boolean,
    saving: Boolean,
    onLeft: () -> Unit,
    onRight: () -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            if (fontScale >= 1.5f) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onRight,
                        enabled = rightEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                    ) {
                        if (saving) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(rightLabel)
                    }
                    OutlinedButton(
                        onClick = onLeft,
                        enabled = leftEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                    ) { Text(leftLabel) }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onLeft,
                        enabled = leftEnabled,
                        modifier = Modifier
                            .weight(0.4f)
                            .heightIn(min = 52.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text(leftLabel) }
                    Button(
                        onClick = onRight,
                        enabled = rightEnabled,
                        modifier = Modifier
                            .weight(0.6f)
                            .heightIn(min = 52.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        if (saving) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(rightLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSummaryRow(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Local-only ARCH-08 metrics/history + XFER-09 transfer diagnostics card.
 * Callers pass already-redacted entries (display redaction is applied with the
 * configured log redaction level before this composable sees them).
 */
@Composable
private fun LocalObservabilityCard(
    summary: SyncMetrics.Summary,
    history: List<com.webdavsync.data.SyncRunMetric>,
    diagnostics: List<com.webdavsync.data.TransferDiagnosticEntry>,
    ruleLabel: (String?) -> String?,
    maxDiagnostics: Int,
) {
    val summaryLines = remember(summary) { SyncPresentation.metricsSummaryLines(summary) }
    if (summaryLines.isEmpty() && history.isEmpty() && diagnostics.isEmpty()) return
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "Local sync history & metrics",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(4.dp))
            if (summaryLines.isNotEmpty()) {
                summaryLines.forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (history.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Recent runs",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                history.forEach { metric ->
                    Text(
                        SyncPresentation.historyRow(metric, ruleLabel(metric.ruleId)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (maxDiagnostics > 0 && diagnostics.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Recent transfers",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    SyncPresentation.transferDiagnosticSummary(diagnostics),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                diagnostics.take(maxDiagnostics).forEach { entry ->
                    Text(
                        SyncPresentation.transferDiagnosticLine(entry),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Stored only on this device; included in the sanitized debug bundle.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------- Logs

private const val LOG_PAGE_SIZE = 30

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    onChanged: () -> Unit,
    onSeen: (String) -> Unit,
    onSyncNow: () -> Unit,
) {
    var reviewLog by remember { mutableStateOf<com.webdavsync.data.SyncLogEntry?>(null) }
    var resolveBusy by remember { mutableStateOf(false) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    val resolveContext = LocalContext.current
    var filterName by rememberSaveable { mutableStateOf(SyncPresentation.LogFilter.ALL.name) }
    var query by rememberSaveable { mutableStateOf("") }
    var pageSize by rememberSaveable { mutableStateOf(LOG_PAGE_SIZE) }
    var confirmClear by remember { mutableStateOf(false) }
    val privacyContext = rememberPreparedRedactionContext(state)
    if (privacyContext == null) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Preparing logs…")
            }
        }
        return
    }
    val displayLogs = remember(state.logs, privacyContext) {
        SecurityUi.redactLogsForDisplay(state.logs, privacyContext)
    }
    val displayDiagnostics = remember(state.transferDiagnostics, privacyContext) {
        SecurityUi.redactTransferDiagnosticsForDisplay(
            SyncPresentation.recentTransferDiagnostics(state.transferDiagnostics, 5),
            privacyContext,
        )
    }
    val displayRunMetrics = remember(state.runMetrics, privacyContext) {
        SecurityUi.redactRunMetricsForDisplay(
            SyncPresentation.recentRunMetrics(state.runMetrics, 5),
            privacyContext,
        )
    }
    val logsRuleLabel: (String?) -> String? = remember(state.rules, privacyContext) {
        { id ->
            id?.let { ruleId ->
                state.rules.firstOrNull { it.id == ruleId }?.name?.let { name ->
                    SecurityUi.redactTextForDisplay(name, privacyContext)
                }
            }
        }
    }
    val logsMetricsSummary = remember(state.runMetrics) { SyncMetrics.summarize(state.runMetrics) }
    val hasObservability = displayRunMetrics.isNotEmpty() || displayDiagnostics.isNotEmpty()
    val rawLogsById = remember(state.logs) { state.logs.associateBy { it.id } }
    val latestId = SyncPresentation.latestLog(displayLogs)?.id
    LaunchedEffect(latestId) {
        if (latestId != null && latestId != state.lastSeenLogId) onSeen(latestId)
    }
    LaunchedEffect(filterName, query) { pageSize = LOG_PAGE_SIZE }
    val filter = SyncPresentation.LogFilter.entries.firstOrNull { it.name == filterName }
        ?: SyncPresentation.LogFilter.ALL
    val counts = SyncPresentation.outcomeCounts(displayLogs)
    val shown = SyncPresentation.newestFirst(SyncPresentation.filterLogs(displayLogs, filter, query))
    val visible = shown.take(pageSize)
    val dayGroups = SyncPresentation.groupLogsByDay(visible, System.currentTimeMillis())
    val attention = if (filter == SyncPresentation.LogFilter.ALL && query.isBlank()) {
        SyncPresentation.attentionLogs(displayLogs)
    } else {
        emptyList()
    }

    fun countFor(f: SyncPresentation.LogFilter): Int = when (f) {
        SyncPresentation.LogFilter.ALL -> counts.all
        SyncPresentation.LogFilter.ISSUES -> counts.issues
        SyncPresentation.LogFilter.FAILED -> counts.errors
        SyncPresentation.LogFilter.CONFLICTS -> counts.conflicts
        SyncPresentation.LogFilter.SUCCESS -> counts.success
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (state.logs.isNotEmpty()) {
            Text(
                "${counts.all} runs · ${counts.issues} need attention · ${counts.success} clean",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("Search logs (title or message)") },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        TextButton(onClick = { query = "" }) { Text("Clear") }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
        }
        FlowRow(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            SyncPresentation.LogFilter.entries.forEach { f ->
                val count = countFor(f)
                val selected = filter == f
                FilterChip(
                    selected = selected,
                    onClick = { filterName = f.name },
                    enabled = selected || count > 0,
                    label = { Text("${f.label} ($count)") },
                    leadingIcon = if (selected) {
                        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                )
            }
            if (state.logs.isNotEmpty()) {
                TextButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Clear")
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        when {
            state.logs.isEmpty() -> LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = 24.dp, bottom = 16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (hasObservability) {
                    item(key = "observability") {
                        LocalObservabilityCard(
                            summary = logsMetricsSummary,
                            history = displayRunMetrics,
                            diagnostics = displayDiagnostics,
                            ruleLabel = logsRuleLabel,
                            maxDiagnostics = 5,
                        )
                    }
                }
                item(key = "logs-empty") {
                    EmptyState(
                        icon = Icons.AutoMirrored.Filled.List,
                        title = "No sync runs yet",
                        message = "Tap Sync now (Home or the top bar) or wait for a scheduled run to see activity here.",
                    )
                }
            }
            shown.isEmpty() -> LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = 24.dp, bottom = 16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (hasObservability) {
                    item(key = "observability") {
                        LocalObservabilityCard(
                            summary = logsMetricsSummary,
                            history = displayRunMetrics,
                            diagnostics = displayDiagnostics,
                            ruleLabel = logsRuleLabel,
                            maxDiagnostics = 5,
                        )
                    }
                }
                item(key = "logs-no-match") {
                    EmptyState(
                        icon = Icons.Filled.CheckCircle,
                        title = "No runs match",
                        message = if (query.isNotBlank()) {
                            "No log entries match your search or filter."
                        } else {
                            "No log entries in this category yet."
                        },
                        ctaLabel = "Clear filters",
                        onCta = { query = ""; filterName = SyncPresentation.LogFilter.ALL.name },
                    )
                }
            }
            else -> LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (hasObservability) {
                    item(key = "observability") {
                        LocalObservabilityCard(
                            summary = logsMetricsSummary,
                            history = displayRunMetrics,
                            diagnostics = displayDiagnostics,
                            ruleLabel = logsRuleLabel,
                            maxDiagnostics = 5,
                        )
                    }
                }
                if (attention.isNotEmpty()) {
                    item(key = "attention-header") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "Needs attention",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { heading() },
                            )
                            TextButton(onClick = {
                                filterName = SyncPresentation.LogFilter.ISSUES.name
                                pageSize = LOG_PAGE_SIZE
                            }) { Text("Show issues") }
                        }
                    }
                    items(attention, key = { "attn:${it.id}" }) { log ->
                        AttentionLogCard(log)
                    }
                    item(key = "attention-divider") { Spacer(Modifier.height(2.dp)) }
                }
                dayGroups.forEach { group ->
                    item(key = "day:${group.key}") {
                        Text(
                            "${group.label} · ${group.logs.size} run${if (group.logs.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .semantics { heading() },
                        )
                    }
                    items(group.logs, key = { it.id }) { log ->
                        LogCard(
                            log,
                            modifier = if (LocalReducedMotion.current) Modifier else Modifier.animateItem(),
                            onReviewConflicts = if (log.conflicts.isNotEmpty()) {
                                { rawLogsById[log.id]?.let { reviewLog = it } }
                            } else {
                                null
                            },
                        )
                    }
                }
                if (visible.size < shown.size) {
                    item(key = "show-older") {
                        OutlinedButton(
                            onClick = { pageSize += LOG_PAGE_SIZE },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Show older runs (${shown.size - visible.size} remaining)")
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            icon = {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("Clear sync log?") },
            text = { Text("Remove all ${state.logs.size} log entries? Sync records and files are not affected.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        try {
                            store.clearLogs()
                            onChanged()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Log table stays as-is; nothing else to do.
                        }
                    }
                }) { Text("Clear log", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
            onDismissRequest = { confirmClear = false },
        )
    }

    reviewLog?.let { rawLog ->
        val shownLog = remember(rawLog, privacyContext) {
            SecurityUi.redactLogForDisplay(rawLog, privacyContext)
        }
        ConflictReviewDialog(
            log = shownLog,
            encrypted = rawLog.ruleId?.let { id -> state.rules.firstOrNull { it.id == id }?.encryptionEnabled } == true,
            resolving = resolveBusy,
            error = resolveError,
            onClose = {
                if (!resolveBusy) {
                    reviewLog = null
                    resolveError = null
                }
            },
            onSyncNow = {
                reviewLog = null
                onSyncNow()
            },
            onResolve = { choice ->
                val ruleId = rawLog.ruleId
                if (ruleId == null) {
                    resolveError = "This log entry has no folder rule attached."
                } else {
                    resolveBusy = true
                    resolveError = null
                    scope.launch {
                        val result = SyncEngine(resolveContext, store).resolveConflicts(
                            ruleId = ruleId,
                            relativePaths = rawLog.conflicts.map { it.relativePath }.toSet(),
                            choice = choice,
                            meteredNetwork = SyncViewModel.currentNetworkMetered(resolveContext),
                        )
                        resolveBusy = false
                        result.onSuccess { count ->
                            reviewLog = null
                            resolveError = null
                            onSyncNow()
                        }.onFailure { e ->
                            resolveError = SecurityUi.redactTextForDisplay(
                                e.message ?: "Could not resolve conflicts.",
                                privacyContext,
                            )
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun AttentionLogCard(log: com.webdavsync.data.SyncLogEntry) {
    val colors = MaterialTheme.colorScheme
    val isSoft = log.outcome == LogOutcome.CONFLICTS || log.outcome == LogOutcome.DEFERRED
    val container = if (isSoft) colors.tertiaryContainer else colors.errorContainer
    val content = if (isSoft) colors.onTertiaryContainer else colors.onErrorContainer
    Card(
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(log.title, style = MaterialTheme.typography.titleSmall, color = content)
                Text(
                    "${formatTime(log.timestampEpochMs)} · ${SyncPresentation.firstNonBlankLine(log.message).orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = content,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LogCard(
    log: com.webdavsync.data.SyncLogEntry,
    modifier: Modifier = Modifier,
    onReviewConflicts: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val reducedMotion = LocalReducedMotion.current
    var expanded by remember(log.id) { mutableStateOf(false) }
    val isSuccess = log.outcome == LogOutcome.SUCCESS
    val isConflict = log.outcome == LogOutcome.CONFLICTS
    val isDeferred = log.outcome == LogOutcome.DEFERRED
    val statusLabel = when {
        isSuccess -> "Success"
        isConflict -> "Needs attention"
        isDeferred -> "Deferred"
        else -> "Failed"
    }
    val container = when {
        isSuccess -> colors.primaryContainer
        isConflict || isDeferred -> colors.tertiaryContainer
        else -> colors.errorContainer
    }
    val onContainer = when {
        isSuccess -> colors.onPrimaryContainer
        isConflict || isDeferred -> colors.onTertiaryContainer
        else -> colors.onErrorContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                role = Role.Button,
                onClickLabel = if (expanded) "Collapse message" else "Show full message",
            ) { expanded = !expanded }
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                shape = CircleShape,
                color = container,
                modifier = Modifier.size(36.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (isSuccess) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        // Status is already written as text below; avoid a duplicate
                        // screen-reader announcement for the decorative icon.
                        contentDescription = null,
                        tint = onContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    log.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${formatTime(log.timestampEpochMs)} · $statusLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSuccess) colors.onSurfaceVariant else if (isConflict || isDeferred) colors.tertiary else colors.error,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    log.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (reducedMotion) Modifier else Modifier.animateContentSize(),
                )
                if (onReviewConflicts != null) {
                    TextButton(
                        onClick = onReviewConflicts,
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Icon(
                            Icons.Filled.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Review ${log.conflicts.size} conflict${if (log.conflicts.size == 1) "" else "s"}")
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

// ---------------------------------------------------------------- helpers

@Composable
private fun Field(
    label: String,
    value: String,
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    isError: Boolean = false,
    enabled: Boolean = true,
    supportingText: String? = null,
    onValueChange: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        visualTransformation = if (password && !visible) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        trailingIcon = if (password) {
            {
                TextButton(onClick = { visible = !visible }, enabled = enabled) {
                    Text(if (visible) "Hide" else "Show")
                }
            }
        } else {
            null
        },
        supportingText = supportingText?.let { hint ->
            {
                Text(
                    hint,
                    color = if (isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else keyboardType,
            imeAction = if (password) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SizeFilterField(
    label: String,
    value: String,
    unit: FilterFormUi.SizeUnit,
    onValueChange: (String) -> Unit,
    onUnitChange: (FilterFormUi.SizeUnit) -> Unit,
    onClear: () -> Unit,
    enabled: Boolean,
    isError: Boolean,
    supportingText: String?,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        trailingIcon = if (value.isNotEmpty()) {
            {
                TextButton(onClick = onClear, enabled = enabled) { Text("Clear") }
            }
        } else {
            null
        },
        supportingText = supportingText?.let { hint ->
            {
                Text(
                    hint,
                    color = if (isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 4.dp),
    ) {
        FilterFormUi.SizeUnit.entries.forEach { candidate ->
            val selected = unit == candidate
            FilterChip(
                selected = selected,
                onClick = { onUnitChange(candidate) },
                enabled = enabled,
                label = { Text(candidate.label) },
                leadingIcon = if (selected) {
                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun DateFilterField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    onClear: () -> Unit,
    enabled: Boolean,
    isError: Boolean,
    supportingText: String?,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        trailingIcon = if (value.isNotEmpty()) {
            {
                TextButton(onClick = onClear, enabled = enabled) { Text("Clear") }
            }
        } else {
            null
        },
        supportingText = supportingText?.let { hint ->
            {
                Text(
                    hint,
                    color = if (isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
    )
}

@Composable
private fun WarningCard(message: String, isError: Boolean = true) {
    val container = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val content = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            Icon(
                if (isError) Icons.Filled.Warning else Icons.Filled.Info,
                contentDescription = null,
                tint = content,
            )
            Spacer(Modifier.width(12.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, color = content)
        }
    }
}

@Composable
private fun SelectableRow(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(enabled = enabled, selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .heightIn(min = 48.dp),
    ) {
        // The whole row is the single selectable target; the radio is visual.
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .heightIn(min = 48.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        // Whole row is the single toggleable target; the switch is visual.
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun StickyActionBar(
    saveLabel: String,
    modifier: Modifier = Modifier,
    saveEnabled: Boolean = true,
    cancelEnabled: Boolean = true,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            if (fontScale >= 1.5f) {
                // Large fonts: stack full-width buttons so labels are never squeezed.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSave,
                        enabled = saveEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                    ) { Text(saveLabel) }
                    OutlinedButton(
                        onClick = onCancel,
                        enabled = cancelEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                    ) { Text("Cancel") }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        enabled = cancelEnabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(0.4f)
                            .heightIn(min = 52.dp),
                    ) { Text("Cancel", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    Button(
                        onClick = onSave,
                        enabled = saveEnabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(0.6f)
                            .heightIn(min = 52.dp),
                    ) { Text(saveLabel, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

private fun modeLabel(mode: SyncMode): String = when (mode) {
    SyncMode.UPLOAD_ONLY -> "Upload only"
    SyncMode.DOWNLOAD_ONLY -> "Download only"
    SyncMode.TWO_WAY -> "Two-way"
}

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault()).format(Date(epochMs))


@Composable
private fun ConflictReviewDialog(
    log: com.webdavsync.data.SyncLogEntry,
    encrypted: Boolean,
    resolving: Boolean,
    error: String?,
    onClose: () -> Unit,
    onSyncNow: () -> Unit,
    onResolve: (SyncEngine.ConflictChoice) -> Unit,
) {
    var choice by remember { mutableStateOf<SyncEngine.ConflictChoice?>(null) }
    var confirmChoice by remember { mutableStateOf<SyncEngine.ConflictChoice?>(null) }
    AlertDialog(
        onDismissRequest = { if (!resolving) onClose() },
        icon = {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
        },
        title = { Text("Review conflicts (${log.conflicts.size})") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "These files exist on both the phone and the server with different sizes. " +
                        "Nothing has been overwritten. Choose one side to keep and the other side's copy " +
                        "will be moved to trash first; if that fails nothing is deleted and an error is shown, " +
                        "then Sync now copies the kept side across. Explicit per-path conflict resolution is " +
                        "confirmed here and is not counted by the mass-delete safety brake.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (encrypted) {
                    Text(
                        "This rule encrypts files, so the server sizes shown below are encrypted on-wire " +
                            "sizes, not plaintext sizes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                log.conflicts.forEach { conflict ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                conflict.relativePath,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (encrypted) {
                                    "Local Folder copy: ${SyncPresentation.formatBytes(conflict.localSize)} · " +
                                        "Server copy size (encrypted on-wire): " +
                                        SyncPresentation.formatBytes(conflict.remoteSize)
                                } else {
                                    "Local Folder copy: ${SyncPresentation.formatBytes(conflict.localSize)} · " +
                                        "Remote Folder copy: ${SyncPresentation.formatBytes(conflict.remoteSize)}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Column(Modifier.selectableGroup()) {
                    SelectableRow(
                        title = "Keep local copies",
                        subtitle = "Move the remote copies of these files to the server trash; the phone versions are uploaded next",
                        selected = choice == SyncEngine.ConflictChoice.KEEP_LOCAL,
                        enabled = !resolving,
                        onClick = { choice = SyncEngine.ConflictChoice.KEEP_LOCAL },
                    )
                    SelectableRow(
                        title = "Keep remote copies",
                        subtitle = "Move the local copies of these files to local trash; the server versions are downloaded next",
                        selected = choice == SyncEngine.ConflictChoice.KEEP_REMOTE,
                        enabled = !resolving,
                        onClick = { choice = SyncEngine.ConflictChoice.KEEP_REMOTE },
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (resolving) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Resolving conflicts…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !resolving && choice != null,
                onClick = { confirmChoice = choice },
            ) { Text("Resolve…") }
        },
        dismissButton = {
            TextButton(enabled = !resolving, onClick = onClose) { Text("Close") }
        },
    )
    confirmChoice?.let { pending ->
        AlertDialog(
            onDismissRequest = { if (!resolving) confirmChoice = null },
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Move conflicting copies to trash?") },
            text = {
                Text(
                    if (pending == SyncEngine.ConflictChoice.KEEP_LOCAL) {
                        "The remote copies of ${log.conflicts.size} file(s) will be moved to the server's " +
                            "hidden trash folder first. If moving to trash fails, nothing is deleted and an " +
                            "error is shown instead. The local copies on this phone are kept and uploaded on the next sync."
                    } else {
                        "The local copies of ${log.conflicts.size} file(s) will be moved to a hidden local " +
                            "trash folder first. If moving to trash fails, nothing is deleted and an error is " +
                            "shown instead. The copies on the server are kept and downloaded on the next sync."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !resolving,
                    onClick = {
                        confirmChoice = null
                        onResolve(pending)
                    },
                ) { Text("Move to trash and resolve", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !resolving, onClick = { confirmChoice = null }) { Text("Cancel") }
            },
        )
    }
}

// ---- Compose previews (design-time only) -----------------------------------

@Preview(showBackground = true, widthDp = 380, name = "Folder card — light")
@Composable
private fun FolderCardPreviewLight() {
    WebDavSyncTheme(darkTheme = false) {
        Box(Modifier.padding(12.dp)) {
            FolderCard(
                rule = FolderRule(
                    id = "preview", profileId = "p1", name = "Camera photos",
                    localTreeUri = "content://preview/tree", localLabel = "DCIM/Camera",
                    remotePath = "photos/2026", mode = SyncMode.TWO_WAY,
                    includeExtensions = listOf("jpg", "png"), recursive = true,
                    excludePatterns = listOf("*.tmp"),
                    minFileSizeBytes = 1024L, maxFileSizeBytes = 5L * 1024 * 1024,
                    deleteAfterDays = 7, encryptionEnabled = true, encryptFilenames = true,
                    includeHidden = false, enabled = true,
                ),
                profileName = "Home NAS",
                health = SyncHealth.CLEAN,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 380, name = "Folder card — dark")
@Composable
private fun FolderCardPreviewDark() {
    WebDavSyncTheme(darkTheme = true) {
        Box(Modifier.padding(12.dp)) {
            FolderCard(
                rule = FolderRule(
                    id = "preview2", profileId = "p1", name = "Documents",
                    localTreeUri = "content://preview/tree", localLabel = "Documents",
                    remotePath = "docs", mode = SyncMode.UPLOAD_ONLY,
                    includeExtensions = listOf("pdf"), recursive = false, enabled = false,
                ),
                profileName = "Office Server",
                health = SyncHealth.DISABLED,
            )
        }
    }
}
