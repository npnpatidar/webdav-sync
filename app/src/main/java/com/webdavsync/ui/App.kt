package com.webdavsync.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.Store
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ExtensionFilter
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.SyncEngine
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavPaths
import com.webdavsync.worker.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

@Composable
fun WebDavSyncApp() {
    val context = LocalContext.current
    val store = remember { Store(context) }
    var state by remember { mutableStateOf<AppState?>(null) }
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    // Root-level scope: survives tab switches and adaptive-shell branch
    // changes, so saves/refreshes started from a form are never cancelled
    // just because the user navigated away.
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) { state = store.load() }
    LaunchedEffect(status) {
        val msg = status ?: return@LaunchedEffect
        // Clear BEFORE showing: otherwise an identical status set while the
        // snackbar is visible would not re-trigger this effect.
        status = null
        snackbarHostState.showSnackbar(msg)
    }

    fun refresh() {
        scope.launch { state = store.load() }
    }

    fun syncNow() {
        if (busy) return
        busy = true
        scope.launch {
            val summary = SyncEngine(context, store).runAll()
            busy = false
            status = buildString {
                append(
                    "Sync done: uploaded ${summary.uploaded}, downloaded ${summary.downloaded}, " +
                        "conflicts ${summary.conflicts}, expired-deleted " +
                        "${summary.deletedExpired}, errors ${summary.errors}",
                )
                if (summary.skippedBusy) append(" (another sync was already running)")
                summary.messages.firstOrNull()?.let { append("\n$it") }
            }
            refresh()
        }
    }

    val latestFailed = state?.logs?.lastOrNull()?.let { !it.success } == true

    val screenContent: @Composable (PaddingValues) -> Unit = { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 760.dp)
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
                    when (screen) {
                        Screen.HOME -> HomeScreen(
                            state = loaded,
                            busy = busy,
                            onSyncNow = { syncNow() },
                            onOpenTab = { screen = it },
                        )
                        Screen.SERVERS -> ServersScreen(
                            store = store, state = loaded, scope = scope,
                            onChanged = { refresh() },
                            setStatus = { status = it },
                        )
                        Screen.FOLDERS -> FoldersScreen(
                            store = store, state = loaded, scope = scope,
                            onChanged = { refresh() },
                            setStatus = { status = it },
                            onOpenServers = { screen = Screen.SERVERS },
                        )
                        Screen.SETTINGS -> SettingsScreen(
                            store = store, state = loaded, scope = scope,
                            onChanged = { refresh() },
                            setStatus = { status = it },
                        )
                        Screen.LOGS -> LogsScreen(
                            store = store, state = loaded, scope = scope,
                            onChanged = { refresh() },
                        )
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
                        state = state, screen = screen, latestFailed = latestFailed,
                        onSelect = { screen = it },
                    )
                },
            ) {
                AppScaffold(
                    screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                    onSyncNow = { syncNow() },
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
                            NavigationRailItem(
                                selected = screen == dest,
                                onClick = { screen = dest },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (dest == Screen.LOGS && latestFailed) {
                                                Badge { Text("!") }
                                            }
                                        },
                                    ) { Icon(dest.icon, contentDescription = dest.label) }
                                },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                }
                AppScaffold(
                    modifier = Modifier.weight(1f),
                    screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                    onSyncNow = { syncNow() },
                ) { p -> screenContent(p) }
            }

            else -> AppScaffold(
                screen = screen, busy = busy, snackbarHostState = snackbarHostState,
                onSyncNow = { syncNow() },
                bottomBar = {
                    NavigationBar {
                        Screen.entries.forEach { dest ->
                            NavigationBarItem(
                                selected = screen == dest,
                                onClick = { screen = dest },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (dest == Screen.LOGS && latestFailed) {
                                                Badge { Text("!") }
                                            }
                                        },
                                    ) { Icon(dest.icon, contentDescription = dest.label) }
                                },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                },
            ) { p -> screenContent(p) }
        }
    }
}

@Composable
private fun BrandMark(modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier.size(48.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.Refresh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppScaffold(
    modifier: Modifier = Modifier,
    screen: Screen,
    busy: Boolean,
    snackbarHostState: SnackbarHostState,
    onSyncNow: () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    Text(screen.label, style = MaterialTheme.typography.titleLarge)
                },
                actions = {
                    IconButton(onClick = onSyncNow, enabled = !busy) {
                        if (busy) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .semantics { contentDescription = "Syncing" },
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
        snackbarHost = { SnackbarHost(snackbarHostState) },
        content = content,
    )
}

@Composable
private fun SidebarContent(
    state: AppState?,
    screen: Screen,
    latestFailed: Boolean,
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
                    NavigationDrawerItem(
                        selected = screen == dest,
                        onClick = { onSelect(dest) },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (dest == Screen.LOGS && latestFailed) {
                                        Badge { Text("!") }
                                    }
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
        profiles.isEmpty() -> "No server added"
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
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp)
            .semantics { contentDescription = "Servers: $title" },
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
            modifier = Modifier.weight(1f),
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
) {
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
            Text(title, style = MaterialTheme.typography.titleMedium)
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

@Composable
private fun HomeScreen(
    state: AppState,
    busy: Boolean,
    onSyncNow: () -> Unit,
    onOpenTab: (Screen) -> Unit,
) {
    val enabledRules = state.rules.count { it.enabled }
    val scheduleText = if (state.settings.scheduleHours <= 0) {
        "Manual only · tap Sync now"
    } else {
        "Every ${state.settings.scheduleHours} h · " +
            if (state.settings.networkMode == NetworkMode.WIFI_ONLY) "Wi-Fi/unmetered only" else "any network"
    }
    val ready = state.profiles.isNotEmpty() && state.rules.isNotEmpty()

    Column(
        modifier = Modifier
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Hero / readiness card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BrandMark()
                    Spacer(Modifier.width(12.dp))
                    Text(
                        when {
                            state.profiles.isEmpty() -> "Add a server to get started"
                            state.rules.isEmpty() -> "Add a folder to sync"
                            else -> "Ready to sync"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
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

        // Overview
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
                    icon = Icons.Filled.Settings,
                    label = "Schedule",
                    value = if (state.settings.scheduleHours <= 0) "Manual" else "Every ${state.settings.scheduleHours} h",
                    onClick = { onOpenTab(Screen.SETTINGS) },
                )
            }
        }

        // Setup checklist (only while incomplete)
        if (!ready) {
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

        // Info card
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
                        "in system settings for reliable hourly runs.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }

        // Folders preview
        SectionHeader(
            title = "Folders",
            actionLabel = if (state.rules.size > 3) "View all" else null,
            onAction = { onOpenTab(Screen.FOLDERS) },
        )
        if (state.rules.isEmpty()) {
            EmptyState(
                icon = FolderIcon,
                title = "No folder rules yet",
                message = "Pick a local folder and choose where it syncs on your server.",
                ctaLabel = "Add folder",
                onCta = { onOpenTab(Screen.FOLDERS) },
            )
        } else {
            state.rules.take(3).forEach { rule ->
                val profileName = state.profiles.firstOrNull { it.id == rule.profileId }?.name ?: "?"
                FolderCard(
                    rule = rule,
                    profileName = profileName,
                    onClick = { onOpenTab(Screen.FOLDERS) },
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        // Latest activity
        SectionHeader(
            title = "Latest activity",
            actionLabel = if (state.logs.isNotEmpty()) "View all" else null,
            onAction = { onOpenTab(Screen.LOGS) },
        )
        if (state.logs.isEmpty()) {
            Text(
                "No sync runs yet. Tap Sync now to run your first sync.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.logs.takeLast(3).reversed().forEach { log ->
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = if (log.success) "Success" else "Failed",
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
                            log.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        Spacer(Modifier.height(24.dp))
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
            .clickable(onClick = onClick)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderCard(
    rule: FolderRule,
    profileName: String,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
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
                Text(
                    "${rule.localLabel} → $profileName:/${WebDavPaths.normalizeRemotePath(rule.remotePath)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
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
                    StatusChip(
                        text = profileName,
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
                    }
                    if (rule.deleteAfterDays > 0) {
                        StatusChip(
                            text = "Delete local after ${rule.deleteAfterDays}d",
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                        )
                    }
                    if (rule.includeExtensions.isNotEmpty()) {
                        StatusChip(
                            text = rule.includeExtensions.joinToString(", "),
                            containerColor = colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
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
            }
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                trailing()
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
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit),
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
                    StatusChip(
                        "Used by $ruleCount folder${if (ruleCount == 1) "" else "s"}",
                        colors.surfaceContainerHighest,
                        colors.onSurfaceVariant,
                    )
                }
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "Server actions")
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
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
) {
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ServerProfile?>(null) }

    val editing = state.profiles.firstOrNull { it.id == editingId }
    BackHandler(enabled = adding || editing != null) {
        adding = false
        editingId = null
    }
    if (adding) {
        key("new-server") {
            ServerForm(store, null, scope, onDone = { adding = false; onChanged() }, setStatus)
        }
        return
    }
    if (editing != null) {
        key(editing.id) {
            ServerForm(store, editing, scope, onDone = { editingId = null; onChanged() }, setStatus)
        }
        return
    }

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
                            store.saveProfiles(state.profiles.filter { it.id != profile.id })
                            setStatus("Server deleted.")
                            onChanged()
                        }
                    }) {
                        Text(
                            "Delete server",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
            onDismissRequest = { pendingDelete = null },
        )
    }
}

@Composable
private fun ServerForm(
    store: Store,
    existing: ServerProfile?,
    scope: CoroutineScope,
    onDone: () -> Unit,
    setStatus: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var url by rememberSaveable { mutableStateOf(existing?.baseUrl ?: "") }
    var username by rememberSaveable { mutableStateOf(existing?.username ?: "") }
    // Password is deliberately NOT saveable (never put secrets in the saved-state Bundle).
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val trustedExistingKey = if (existing != null && existing.encryptedPassword.isNotBlank()) {
        TRUSTED_EXISTING_KEY
    } else {
        null
    }
    // Untouched existing connection with a stored password counts as already
    // verified; any edit to URL/user/password invalidates it until
    // "Test connection" passes on exactly those values again.
    var testedKey by remember { mutableStateOf(trustedExistingKey) }

    fun currentKey(urlV: String, userV: String, pwV: String): String =
        if (existing != null && pwV.isBlank() && existing.encryptedPassword.isNotBlank() &&
            urlV.trim().trimEnd('/') == existing.baseUrl.trim().trimEnd('/') &&
            userV.trim() == existing.username
        ) {
            TRUSTED_EXISTING_KEY
        } else {
            "${urlV.trim()}|${userV.trim()}|$pwV"
        }

    fun save() {
        // Snapshot every field before launching: edits made while the IO
        // runs must never be persisted against the old validation/test.
        val nameV = name.trim()
        val urlV = url.trim()
        val userV = username.trim()
        val pwV = password
        if (nameV.isBlank() || userV.isBlank() ||
            !(urlV.startsWith("https://", true) || urlV.startsWith("http://", true))
        ) {
            setStatus("Enter a name, username and an http(s) URL.")
            return
        }
        if (pwV.isBlank() && existing?.encryptedPassword.isNullOrEmpty()) {
            setStatus("Enter the server password.")
            return
        }
        if (busy || testedKey != currentKey(urlV, userV, pwV)) {
            setStatus("Test the connection with the current values before saving.")
            return
        }
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) {
                val state = store.load()
                val profile = ServerProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameV,
                    baseUrl = urlV.trimEnd('/'),
                    username = userV,
                    encryptedPassword = if (pwV.isNotBlank()) {
                        KeystoreCrypto.encrypt(pwV)
                    } else {
                        existing?.encryptedPassword ?: ""
                    },
                )
                val updated = if (existing == null) {
                    state.profiles + profile
                } else {
                    state.profiles.map { if (it.id == profile.id) profile else it }
                }
                store.saveProfiles(updated)
            }
            busy = false
            setStatus("Server saved.")
            onDone()
        }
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
            Spacer(Modifier.height(8.dp))
            Field("Name (e.g. Home NAS)", name, enabled = !busy) { name = it }
            Field(
                "Base URL", url,
                keyboardType = KeyboardType.Uri,
                enabled = !busy,
                supportingText = "Include the path to your WebDAV endpoint",
            ) { url = it }
            if (url.startsWith("http://", ignoreCase = true)) {
                WarningCard(
                    "Plain HTTP: your password and files travel unencrypted. " +
                        "Use only on your own trusted LAN; prefer HTTPS.",
                )
                Spacer(Modifier.height(8.dp))
            }
            Field("Username", username, enabled = !busy) { username = it }
            Field(
                if (existing == null) "Password" else "Password (blank = keep current)",
                password, password = true, enabled = !busy,
            ) { password = it }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    // Snapshot before the network call; the tested key is the
                    // one captured here, never re-read after the call returns.
                    val urlV = url.trim()
                    val userV = username.trim()
                    val pwV = password
                    val keyAtStart = currentKey(urlV, userV, pwV)
                    val pwForTest = pwV.ifBlank {
                        if (existing != null) {
                            runCatching { KeystoreCrypto.decrypt(existing.encryptedPassword) }
                                .getOrDefault("")
                        } else ""
                    }
                    if (urlV.isBlank() || !(urlV.startsWith("https://", true) || urlV.startsWith("http://", true))) {
                        setStatus("Enter an http(s) URL first.")
                        return@OutlinedButton
                    }
                    busy = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                WebDavClient(urlV, userV, pwForTest).testConnection()
                            }
                        }
                        busy = false
                        result.fold(
                            onSuccess = { ok ->
                                if (ok) {
                                    testedKey = keyAtStart
                                    setStatus("Connection OK — you can save.")
                                } else {
                                    testedKey = null
                                    setStatus("Server answered but not OK (check URL/auth)")
                                }
                            },
                            onFailure = {
                                testedKey = null
                                setStatus("Connection failed: ${it.message}")
                            },
                        )
                    }
                },
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Test connection")
            }
            if (!busy && testedKey != null && testedKey == currentKey(url, username, password)) {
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
            saveEnabled = !busy,
            onCancel = onDone,
            onSave = { save() },
        )
    }
}

private const val TRUSTED_EXISTING_KEY = "existing-unchanged"

// ---------------------------------------------------------------- Folders

@Composable
private fun FoldersScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
    onOpenServers: () -> Unit,
) {
    val context = LocalContext.current
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<FolderRule?>(null) }
    val hasServer = state.profiles.isNotEmpty()

    fun toggleEnabled(rule: FolderRule, enabled: Boolean) {
        if (enabled) {
            val candidate = rule.copy(enabled = true)
            val clashes = RuleOverlap.conflictsWith(candidate, state.rules)
            if (clashes.isNotEmpty()) {
                setStatus(
                    "Cannot enable: overlaps enabled rule(s) ${clashes.joinToString(", ")}. " +
                        "Use disjoint file types for the same folder.",
                )
                return
            }
        }
        scope.launch {
            val current = store.load()
            store.saveRules(
                current.rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it },
            )
            setStatus(if (enabled) "Folder rule enabled." else "Folder rule disabled.")
            onChanged()
        }
    }

    val editing = state.rules.firstOrNull { it.id == editingId }
    BackHandler(enabled = adding || editing != null) {
        adding = false
        editingId = null
    }
    if (adding && hasServer) {
        key("new-rule") {
            FolderForm(store, state, null, scope, onDone = { adding = false; onChanged() }, setStatus)
        }
        return
    }
    if (editing != null) {
        key(editing.id) {
            FolderForm(store, state, editing, scope, onDone = { editingId = null; onChanged() }, setStatus)
        }
        return
    }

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
                items(state.rules, key = { it.id }) { rule ->
                    var menuExpanded by remember(rule.id) { mutableStateOf(false) }
                    val profileName =
                        state.profiles.firstOrNull { it.id == rule.profileId }?.name ?: "?"
                    FolderCard(
                        rule = rule,
                        profileName = profileName,
                        onClick = { editingId = rule.id },
                        trailing = {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { toggleEnabled(rule, it) },
                                    modifier = Modifier.semantics {
                                        contentDescription =
                                            "Rule ${rule.name} ${if (rule.enabled) "enabled" else "disabled"}"
                                    },
                                )
                                Box {
                                    IconButton(onClick = { menuExpanded = true }) {
                                        Icon(Icons.Filled.MoreVert, contentDescription = "Rule actions")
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
                        val latest = store.load()
                        val remaining = latest.rules.filter { it.id != rule.id }
                        store.saveRules(remaining)
                        // A deleted rule's synced-file records/tombstones are
                        // useless and could only confuse later expiry runs.
                        store.saveSyncedFiles(
                            latest.syncedFiles.filter { it.ruleId != rule.id },
                        )
                        // Release the SAF grant only when no surviving rule
                        // still references the same folder tree.
                        if (remaining.none { it.localTreeUri == rule.localTreeUri }) {
                            runCatching {
                                context.contentResolver.releasePersistableUriPermission(
                                    Uri.parse(rule.localTreeUri),
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                )
                            }
                        }
                        setStatus("Folder rule deleted.")
                        onChanged()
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderForm(
    store: Store,
    state: AppState,
    existing: FolderRule?,
    scope: CoroutineScope,
    onDone: () -> Unit,
    setStatus: (String) -> Unit,
) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var profileId by rememberSaveable {
        mutableStateOf(existing?.profileId ?: state.profiles.firstOrNull()?.id ?: "")
    }
    var localTreeUri by rememberSaveable { mutableStateOf(existing?.localTreeUri ?: "") }
    var localLabel by rememberSaveable { mutableStateOf(existing?.localLabel ?: "") }
    var remotePath by rememberSaveable { mutableStateOf(existing?.remotePath ?: "") }
    var mode by rememberSaveable { mutableStateOf(existing?.mode ?: SyncMode.TWO_WAY) }
    var includeText by rememberSaveable { mutableStateOf(existing?.includeExtensions?.joinToString(",") ?: "") }
    var excludeText by rememberSaveable { mutableStateOf(existing?.excludeExtensions?.joinToString(",") ?: "") }
    var recursive by rememberSaveable { mutableStateOf(existing?.recursive ?: true) }
    var deleteDaysText by rememberSaveable { mutableStateOf((existing?.deleteAfterDays ?: 0).toString()) }
    var encryption by rememberSaveable { mutableStateOf(existing?.encryptionEnabled ?: false) }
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
    var busy by remember { mutableStateOf(false) }
    var showDisableEncryptionConfirm by remember { mutableStateOf(false) }
    val hasStoredPassphrase = existing?.encryptionEnabled == true &&
        existing.encryptedPassphrase.isNotEmpty() && !passphraseCleared

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            val persisted = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.isSuccess
            if (!persisted) {
                setStatus(
                    "Folder picked, but this provider would not grant lasting access — " +
                        "it may stop working after a reboot; use storage/internal folders.",
                )
            }
            localTreeUri = uri.toString()
            localLabel = DocumentFile.fromTreeUri(context, uri)?.name
                ?: uri.lastPathSegment ?: "folder"
        }
    }

    fun validateAndSave() {
        val deleteDays = deleteDaysText.trim().toIntOrNull()
        if (name.isBlank() || profileId.isBlank() || localTreeUri.isBlank()) {
            setStatus("Give the rule a name, pick a server and a local folder.")
            return
        }
        if (deleteDays == null || deleteDays < 0) {
            setStatus("Delete-after days must be a number ≥ 0 (0 = never).")
            return
        }
        if (encryption) {
            if (passphrase.isNotBlank() && passphrase != passphraseConfirm) {
                setStatus("Passphrases do not match.")
                return
            }
            if (passphrase.isBlank() && !hasStoredPassphrase) {
                setStatus("Enter an encryption passphrase (and confirm it).")
                return
            }
        }
        val candidate = FolderRule(
            id = existing?.id ?: UUID.randomUUID().toString(),
            profileId = profileId,
            name = name.trim(),
            localTreeUri = localTreeUri,
            localLabel = localLabel,
            remotePath = WebDavPaths.normalizeRemotePath(remotePath),
            mode = mode,
            includeExtensions = ExtensionFilter.parseExtensionList(includeText),
            excludeExtensions = ExtensionFilter.parseExtensionList(excludeText),
            recursive = recursive,
            deleteAfterDays = deleteDays,
            encryptionEnabled = encryption,
            encryptedPassphrase = existing?.encryptedPassphrase ?: "",
            enabled = enabled,
        )
        val clashes = RuleOverlap.conflictsWith(candidate, state.rules)
        if (clashes.isNotEmpty()) {
            setStatus(
                "Overlaps enabled rule(s): ${clashes.joinToString(", ")}. " +
                    "Use disjoint file types for the same folder, or disable one rule.",
            )
            return
        }
        busy = true
        scope.launch {
            var clashMessage: String? = null
            withContext(Dispatchers.IO) {
                val current = store.load()
                val toSave = if (encryption && passphrase.isNotBlank()) {
                    candidate.copy(encryptedPassphrase = KeystoreCrypto.encrypt(passphrase))
                } else if (!encryption || passphraseCleared || !hasStoredPassphrase) {
                    // Encryption off, cleared via the dialog, or no stored
                    // passphrase to keep: never retain an old passphrase.
                    candidate.copy(encryptedPassphrase = "")
                } else {
                    candidate.copy(encryptedPassphrase = existing?.encryptedPassphrase ?: "")
                }
                // Re-check against the freshest saved rules, not the UI
                // snapshot the form was rendered from.
                val freshClashes = RuleOverlap.conflictsWith(toSave, current.rules)
                if (freshClashes.isNotEmpty()) {
                    clashMessage = "Overlaps enabled rule(s): ${freshClashes.joinToString(", ")}. " +
                        "Use disjoint file types for the same folder, or disable one rule."
                    return@withContext
                }
                val updated = if (existing == null) {
                    current.rules + toSave
                } else {
                    current.rules.map { if (it.id == toSave.id) toSave else it }
                }
                // Records describe files under the rule's folder, remote dir,
                // filters and encryption mode. If any of those changed, the
                // old records/tombstones are stale and could otherwise cause
                // expiry to delete files the rule no longer covers.
                val identityChanged = existing != null && (
                    existing.localTreeUri != toSave.localTreeUri ||
                        existing.profileId != toSave.profileId ||
                        WebDavPaths.normalizeRemotePath(existing.remotePath) != toSave.remotePath ||
                        existing.includeExtensions != toSave.includeExtensions ||
                        existing.excludeExtensions != toSave.excludeExtensions ||
                        existing.recursive != toSave.recursive ||
                        existing.encryptionEnabled != toSave.encryptionEnabled
                    )
                if (identityChanged) {
                    store.saveSyncedFiles(current.syncedFiles.filter { it.ruleId != toSave.id })
                }
                store.saveRules(updated)
                // Release the old folder grant if the folder was changed and
                // no surviving rule still references it.
                if (existing != null && existing.localTreeUri != toSave.localTreeUri &&
                    updated.none { it.localTreeUri == existing.localTreeUri }
                ) {
                    runCatching {
                        context.contentResolver.releasePersistableUriPermission(
                            Uri.parse(existing.localTreeUri),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    }
                }
            }
            busy = false
            if (clashMessage != null) {
                setStatus(clashMessage!!)
                return@launch
            }
            setStatus("Folder rule saved.")
            onDone()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
        Spacer(Modifier.height(12.dp))
        Text(
            if (existing == null) "New folder rule" else "Edit folder rule",
            style = MaterialTheme.typography.titleMedium,
        )
        Field("Rule name (e.g. Camera photos)", name) { name = it }

        Text("Server:", style = MaterialTheme.typography.labelLarge)
        if (state.profiles.isEmpty()) {
            Text("Add a server first (Servers tab).")
        }
        state.profiles.forEach { profile ->
            SelectableRow(
                title = profile.name,
                subtitle = profile.baseUrl,
                selected = profileId == profile.id,
                onClick = { profileId = profile.id },
            )
        }

        Spacer(Modifier.height(8.dp))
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
            OutlinedButton(onClick = { pickFolder.launch(null) }) {
                Text(if (localLabel.isBlank()) "Pick folder" else "Change")
            }
        }

        Field("Remote directory (on server, e.g. photos/2026)", remotePath) { remotePath = it }
        if (existing != null) {
            Text(
                "Changing the remote directory does not move files already on the server.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Text("Direction:", style = MaterialTheme.typography.labelLarge)
        listOf(
            Triple(SyncMode.UPLOAD_ONLY, "Upload only", "Phone → server"),
            Triple(SyncMode.DOWNLOAD_ONLY, "Download only", "Server → phone"),
            Triple(SyncMode.TWO_WAY, "Two-way", "Upload missing + download missing"),
        ).forEach { (value, label, subtitle) ->
            SelectableRow(
                title = label,
                subtitle = subtitle,
                selected = mode == value,
                onClick = { mode = value },
            )
        }
        Text(
            "Files present on both sides are never overwritten; if sizes differ " +
                "the file is logged as a conflict for you to resolve by hand.",
            style = MaterialTheme.typography.bodySmall,
        )

        val parsedInclude = ExtensionFilter.parseExtensionList(includeText)
        val parsedExclude = ExtensionFilter.parseExtensionList(excludeText)
        Field(
            "Include types", includeText,
            supportingText = when {
                includeText.isBlank() -> "Blank = all file types"
                else -> "Matched extensions: " + parsedInclude.joinToString(", ") { ".$it" }
            },
        ) { includeText = it }
        Field(
            "Exclude types", excludeText,
            supportingText = if (excludeText.isBlank()) {
                "Blank = none (excludes win over includes)"
            } else {
                "Excluded: " + parsedExclude.joinToString(", ") { ".$it" }
            },
        ) { excludeText = it }
        Text(
            "Tip: reuse the same local folder in another rule with different " +
                "types to send them to a different remote directory.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(8.dp))
        SwitchRow(
            title = "Include subfolders",
            checked = recursive,
            onCheckedChange = { recursive = it },
        )
        SwitchRow(
            title = "Rule enabled",
            checked = enabled,
            onCheckedChange = { enabled = it },
        )

        Spacer(Modifier.height(8.dp))
        Text("Delete local copy after sync", style = MaterialTheme.typography.labelLarge)
        val deleteDays = deleteDaysText.trim().toIntOrNull()
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        ) {
            listOf(0 to "Never", 1 to "1 day", 7 to "7 days", 30 to "30 days").forEach { (days, label) ->
                val selected = deleteDays == days
                if (selected) {
                    Button(
                        onClick = { deleteDaysText = days.toString() },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) { Text(label, maxLines = 1) }
                } else {
                    OutlinedButton(
                        onClick = { deleteDaysText = days.toString() },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) { Text(label, maxLines = 1) }
                }
            }
        }
        Field(
            "Or custom days (0 = never)", deleteDaysText,
            keyboardType = KeyboardType.Number,
            isError = deleteDays == null || deleteDays < 0,
            supportingText = if (deleteDays == null || deleteDays < 0) {
                "Enter a whole number of days, 0 or more"
            } else {
                null
            },
        ) { deleteDaysText = it }
        WarningCard(
            "Counted from each file's successful, verified sync. The local file is " +
                "deleted only while unchanged since that sync; edited files are kept. " +
                "Downloaded files deleted this way are not pulled back down " +
                "unless the server copy changes.",
            isError = false,
        )

        Spacer(Modifier.height(12.dp))
        SwitchRow(
            title = "Encrypt files",
            subtitle = "AES-256-GCM before upload; same passphrase on every device",
            checked = encryption,
            onCheckedChange = { newValue ->
                if (!newValue && hasStoredPassphrase) {
                    // Turning encryption off clears the stored passphrase.
                    showDisableEncryptionConfirm = true
                } else {
                    encryption = newValue
                    if (!newValue) {
                        passphrase = ""
                        passphraseConfirm = ""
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
            ) { passphrase = it }
            if (passphrase.isNotEmpty() || !hasStoredPassphrase) {
                Field(
                    "Confirm passphrase", passphraseConfirm,
                    password = true,
                    isError = passphraseConfirm.isNotEmpty() && passphraseConfirm != passphrase,
                    supportingText = if (passphraseConfirm.isNotEmpty() && passphraseConfirm != passphrase) {
                        "Passphrases do not match"
                    } else {
                        null
                    },
                ) { passphraseConfirm = it }
            }
            WarningCard(
                "Files are uploaded as <name>.enc; file names stay visible. " +
                    "If the passphrase is lost the files can never be decrypted. " +
                    "Other WebDAV apps cannot read encrypted folders.",
            )
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(24.dp))
        } // end scrollable form column
        StickyActionBar(
            saveLabel = "Save folder rule",
            saveEnabled = !busy,
            onCancel = onDone,
            onSave = { validateAndSave() },
        )
    } // end form column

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
                    "The stored passphrase for this rule will be removed. " +
                        "Files already uploaded as .enc on the server stay encrypted and " +
                        "can only be read again if you re-enter the same passphrase later. " +
                        "New files will be uploaded unencrypted.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDisableEncryptionConfirm = false
                    encryption = false
                    passphrase = ""
                    passphraseConfirm = ""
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
}

// ---------------------------------------------------------------- Settings

@Composable
private fun SettingsScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    onChanged: () -> Unit,
    setStatus: (String) -> Unit,
) {
    val context = LocalContext.current
    val settings = state.settings
    var scheduleHours by remember(settings) { mutableStateOf(settings.scheduleHours) }
    var networkMode by remember(settings) { mutableStateOf(settings.networkMode) }
    var chargingOnly by remember(settings) { mutableStateOf(settings.chargingOnly) }
    var minBatteryText by remember(settings) { mutableStateOf(settings.minBatteryPercent.toString()) }
    val minBattery = minBatteryText.trim().toIntOrNull()
    val batteryValid = minBattery != null && minBattery in 0..100

    fun saveSettings() {
        if (!batteryValid) {
            setStatus("Minimum battery must be 0–100.")
            return
        }
        val newSettings = AppSettings(
            scheduleHours = scheduleHours,
            networkMode = networkMode,
            chargingOnly = chargingOnly,
            minBatteryPercent = minBattery!!,
        )
        scope.launch {
            store.saveSettings(newSettings)
            SyncScheduler.schedule(context, newSettings)
            setStatus("Settings saved and schedule applied.")
            onChanged()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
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
                            onClick = { scheduleHours = hours },
                        )
                    }
                    WarningCard(
                        "Periodic runs are best-effort: Android schedules them inexactly " +
                            "and may delay them further under battery optimisation (Doze).",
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
                    SelectableRow(
                        title = "Wi-Fi / unmetered only",
                        subtitle = "Usually Wi-Fi or ethernet; metered Wi-Fi counts as metered",
                        selected = networkMode == NetworkMode.WIFI_ONLY,
                        onClick = { networkMode = NetworkMode.WIFI_ONLY },
                    )
                    SelectableRow(
                        title = "Any network",
                        subtitle = "Includes mobile data — may use your data plan",
                        selected = networkMode == NetworkMode.ANY_NETWORK,
                        onClick = { networkMode = NetworkMode.ANY_NETWORK },
                    )
                    Text(
                        "Unmetered is Android's type-based gate. It is global, not per-folder or per-Wi-Fi name.",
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
                        onCheckedChange = { chargingOnly = it },
                    )
                    Field(
                        "Minimum battery % to start (0 = off)", minBatteryText,
                        keyboardType = KeyboardType.Number,
                        isError = !batteryValid,
                        supportingText = if (!batteryValid) "Enter a number from 0 to 100" else null,
                    ) { minBatteryText = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0, 20, 50, 80).forEach { preset ->
                            if (minBattery == preset) {
                                Button(
                                    onClick = { minBatteryText = preset.toString() },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) { Text("$preset%") }
                            } else {
                                OutlinedButton(
                                    onClick = { minBatteryText = preset.toString() },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) { Text("$preset%") }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Checked when a scheduled run starts: below the % (and not charging) " +
                            "the run is postponed, not failed. While charging, the % is ignored. " +
                            "Sync now always bypasses these gates.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        StickyActionBar(
            saveLabel = "Save settings",
            onCancel = {
                // Reset the draft to the persisted values.
                scheduleHours = settings.scheduleHours
                networkMode = settings.networkMode
                chargingOnly = settings.chargingOnly
                minBatteryText = settings.minBatteryPercent.toString()
            },
            onSave = { saveSettings() },
        )
    }
}

// ---------------------------------------------------------------- Logs

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsScreen(
    store: Store,
    state: AppState,
    scope: CoroutineScope,
    onChanged: () -> Unit,
) {
    var errorsOnly by rememberSaveable { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val failureCount = state.logs.count { !it.success }
    val shown = (if (errorsOnly) state.logs.filter { !it.success } else state.logs).asReversed()

    Column(modifier = Modifier.fillMaxSize()) {
        FlowRow(
            verticalArrangement = Arrangement.Center,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Selected filter = filled button; the other = outlined.
            if (!errorsOnly) {
                Button(
                    onClick = { errorsOnly = false },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("All (${state.logs.size})") }
            } else {
                OutlinedButton(
                    onClick = { errorsOnly = false },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("All (${state.logs.size})") }
            }
            if (errorsOnly) {
                Button(
                    onClick = { errorsOnly = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("Errors ($failureCount)") }
            } else {
                OutlinedButton(
                    onClick = { errorsOnly = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("Errors ($failureCount)") }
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

        if (shown.isEmpty()) {
            if (errorsOnly) {
                EmptyState(
                    icon = Icons.Filled.CheckCircle,
                    title = "No errors logged",
                    message = "Every logged sync run succeeded.",
                )
            } else {
                EmptyState(
                    icon = Icons.AutoMirrored.Filled.List,
                    title = "No sync runs yet",
                    message = "Use Sync now on the Home screen or wait for a scheduled run to see activity here.",
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                items(shown, key = { it.id }) { log ->
                    LogCard(log)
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
                        store.saveLogs(emptyList())
                        onChanged()
                    }
                }) { Text("Clear log", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
            onDismissRequest = { confirmClear = false },
        )
    }
}

@Composable
private fun LogCard(log: com.webdavsync.data.SyncLogEntry) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember(log.id) { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                shape = CircleShape,
                color = if (log.success) colors.primaryContainer else colors.errorContainer,
                modifier = Modifier.size(36.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = if (log.success) "Success" else "Failed",
                        tint = if (log.success) colors.onPrimaryContainer else colors.onErrorContainer,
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
                    "${formatTime(log.timestampEpochMs)} · ${if (log.success) "Success" else "Failed"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (log.success) colors.onSurfaceVariant else colors.error,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    log.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
                TextButton(onClick = { visible = !visible }) {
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
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .heightIn(min = 48.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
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
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(
                value = checked,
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
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun StickyActionBar(
    saveLabel: String,
    saveEnabled: Boolean = true,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .weight(0.35f)
                        .heightIn(min = 52.dp),
                ) { Text("Cancel") }
                Button(
                    onClick = onSave,
                    enabled = saveEnabled,
                    modifier = Modifier
                        .weight(0.65f)
                        .heightIn(min = 52.dp),
                ) { Text(saveLabel) }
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
