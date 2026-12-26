package com.example

import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import com.example.data.PairingCodeHelper
import com.example.data.PairingLink
import kotlinx.coroutines.flow.MutableStateFlow
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.ClipboardRepository
import com.example.data.DevicePreferences
import com.example.data.LocalSyncConfig
import com.example.sync.ClipboardSyncService
import com.example.sync.ShizukuBridge
import com.example.ui.BridgeSetupScreen
import com.example.ui.ClipboardScreen
import com.example.ui.DevicesScreen
import com.example.ui.MainViewModel
import com.example.ui.PairingScreen
import com.example.ui.UiState
import com.example.ui.theme.ClipBridgeTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

private const val ROUTE_CLIPBOARD = "clipboard"
private const val ROUTE_DEVICES = "devices"
private const val ROUTE_BRIDGE = "bridge"

private data class NavTab(
    val route: String,
    val labelRes: Int,
    val selectedIconRes: Int,
    val unselectedIconRes: Int
)

private val navTabs = listOf(
    NavTab(ROUTE_CLIPBOARD, R.string.nav_clipboard, R.drawable.ic_content_paste, R.drawable.ic_content_paste),
    NavTab(ROUTE_DEVICES, R.string.nav_devices, R.drawable.ic_link, R.drawable.ic_link),
    NavTab(ROUTE_BRIDGE, R.string.nav_bridge, R.drawable.ic_admin_panel, R.drawable.ic_admin_panel_outlined)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handlePairingLink(intent)
        setContent {
            ClipBridgeTheme {
                AppContent()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingLink(intent)
    }

    /** clipbridge://pair?code=… from a pairing QR scanned with the phone's camera app. */
    private fun handlePairingLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        PairingLink.parse(data.toString())?.let { pendingPairCode.value = it }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ClipboardSyncService.isRunning.value) {
            // Android 10+ only lets the focused app read the clipboard, so capture here, but
            // don't force a push: that would re-send a stale clip over newer ones from peers.
            ClipboardSyncService.captureIfChanged(applicationContext)
        }
    }
}

/** A pairing code from a scanned link, waiting for the user to confirm joining it. */
val pendingPairCode = MutableStateFlow<String?>(null)

@Composable
fun AppContent() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences = remember(context) { DevicePreferences(context.applicationContext) }
    val config by preferences.configFlow.collectAsStateWithLifecycle(
        initialValue = LocalSyncConfig(loaded = false)
    )
    val linkCode by pendingPairCode.collectAsStateWithLifecycle()

    linkCode?.let { code ->
        if (config.loaded && PairingCodeHelper.normalizeCode(code) == PairingCodeHelper.normalizeCode(config.pairingCode)) {
            pendingPairCode.value = null
        } else if (config.loaded) {
            AlertDialog(
                onDismissRequest = { pendingPairCode.value = null },
                title = { Text("Join pairing code?") },
                text = {
                    Text(
                        if (config.roomKey.isBlank()) "Sync this phone's clipboard with the devices using $code."
                        else "This phone will leave its current pairing and sync with the devices using $code instead."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingPairCode.value = null
                        scope.launch {
                            preferences.joinPairingRoom(code).onFailure {
                                Toast.makeText(context, it.message ?: "Invalid pairing code", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) { Text("Join") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingPairCode.value = null }) { Text("Cancel") }
                }
            )
        }
    }

    when {
        !config.loaded -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        config.roomKey.isBlank() -> {
            PairingScreen(preferences = preferences)
        }
        else -> {
            key(config.roomKey) {
                ClipBridgeMainShell(roomKey = config.roomKey)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClipBridgeMainShell(
    roomKey: String
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val navController = rememberNavController()
    val lifecycleOwner = LocalLifecycleOwner.current

    val viewModel: MainViewModel = viewModel(
        key = roomKey,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val preferences = DevicePreferences(app)
                MainViewModel(
                    repository = ClipboardRepository.getInstance(app),
                    preferences = preferences,
                    roomKey = roomKey
                )
            }
        }
    )

    val clipsState by viewModel.filteredClipsState.collectAsStateWithLifecycle()
    val hasAnyClips by viewModel.hasAnyClips.collectAsStateWithLifecycle()
    val filterCounts by viewModel.filterCounts.collectAsStateWithLifecycle()
    val devicesState by viewModel.devicesState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val activeFilter by viewModel.activeFilter.collectAsStateWithLifecycle()
    val localConfig by viewModel.localConfig.collectAsStateWithLifecycle()
    val localClipboardPreview by viewModel.localClipboardPreview.collectAsStateWithLifecycle()
    val bridgeState by viewModel.bridgeState.collectAsStateWithLifecycle()
    val serviceRunning by ClipboardSyncService.isRunning.collectAsStateWithLifecycle()
    val lastSyncEvent by ClipboardSyncService.lastEventText.collectAsStateWithLifecycle()

    val deviceModes = remember(devicesState) {
        (devicesState as? UiState.Success)?.data
            ?.associate { it.id to it.parsedBackgroundMode }
            ?: emptyMap()
    }

    LaunchedEffect(roomKey) {
        viewModel.initialize(context)
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarEvents.collectLatest { event ->
            val result = snackbarHostState.showSnackbar(
                message = event.message,
                actionLabel = event.actionLabel,
                duration = if (event.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                event.onAction?.invoke()
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshBridgeState(context)
                viewModel.refreshLocalClipboardPreview(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val binderListener = Shizuku.OnBinderReceivedListener {
            viewModel.refreshBridgeState(context)
        }
        val permListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuBridge.SHIZUKU_PERMISSION_REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    viewModel.activateViaShizuku(context)
                } else {
                    viewModel.refreshBridgeState(context, "Shizuku permission denied")
                }
            }
        }
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderListener)
            Shizuku.addRequestPermissionResultListener(permListener)
        }
        onDispose {
            runCatching {
                Shizuku.removeBinderReceivedListener(binderListener)
                Shizuku.removeRequestPermissionResultListener(permListener)
            }
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_CLIPBOARD

    val navigateToTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = when (currentRoute) {
                                ROUTE_DEVICES -> "Pair Devices"
                                ROUTE_BRIDGE -> "Shizuku & Sync"
                                else -> stringResource(R.string.app_name)
                            },
                            style = MaterialTheme.typography.titleLarge
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        navTabs.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        painter = painterResource(if (selected) tab.selectedIconRes else tab.unselectedIconRes),
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag("nav_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        navTabs.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        painter = painterResource(if (selected) tab.selectedIconRes else tab.unselectedIconRes),
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag("nav_rail_${tab.route}")
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = ROUTE_CLIPBOARD,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(ROUTE_CLIPBOARD) {
                        ClipboardScreen(
                            clipsState = clipsState,
                            hasAnyClips = hasAnyClips,
                            filterCounts = filterCounts,
                            deviceModes = deviceModes,
                            searchQuery = searchQuery,
                            activeFilter = activeFilter,
                            localConfig = localConfig,
                            localClipboardPreview = localClipboardPreview,
                            bridgeState = bridgeState,
                            lastSyncEvent = lastSyncEvent,
                            serviceRunning = serviceRunning,
                            onSearchChange = viewModel::updateSearchQuery,
                            onFilterChange = viewModel::updateFilter,
                            onClearFilters = viewModel::clearFilters,
                            onPushLocalClipboard = { viewModel.pushLocalClipboard(context) },
                            onAddManualClip = { text -> viewModel.pushClipText(context, text) },
                            onSendImage = { uri -> viewModel.pushImage(context, uri) },
                            onLoadFullImage = viewModel::loadFullImage,
                            onCopyClip = { clip -> viewModel.copyClip(context, clip) },
                            onCopyPairingCode = {
                                viewModel.copyToLocalClipboard(context, localConfig.pairingCode, "Pairing code copied")
                            },
                            onTogglePin = viewModel::togglePin,
                            onDeleteClip = { clip -> viewModel.deleteClipWithUndo(clip.id) },
                            onClearUnpinned = viewModel::clearUnpinnedClips,
                            onToggleService = { enabled ->
                                viewModel.setAutoSyncEnabled(context, enabled)
                            },
                            onOpenPairTab = { navigateToTab(ROUTE_DEVICES) },
                            onOpenBridgeTab = { navigateToTab(ROUTE_BRIDGE) }
                        )
                    }
                    composable(ROUTE_DEVICES) {
                        DevicesScreen(
                            devicesState = devicesState,
                            localConfig = localConfig,
                            onRenameLocalDevice = { newName ->
                                viewModel.updateDeviceName(context, newName)
                            },
                            onRemoveDevice = viewModel::deleteDevice,
                            onCopyPairingCode = { text, msg ->
                                viewModel.copyToLocalClipboard(context, text, msg)
                            },
                            onCreateNewCode = viewModel::createNewPairingRoom,
                            onJoinWithCode = { code, onError ->
                                viewModel.joinPairingRoom(code, onError)
                            }
                        )
                    }
                    composable(ROUTE_BRIDGE) {
                        BridgeSetupScreen(
                            bridgeState = bridgeState,
                            localConfig = localConfig,
                            onActivateShizuku = { viewModel.activateViaShizuku(context) },
                            onTestShizukuRead = { viewModel.testShizukuRead(context) },
                            onRefreshDiagnostics = { viewModel.refreshBridgeState(context, "Status refreshed") },
                            onCopyCommand = { cmd, msg ->
                                viewModel.copyToLocalClipboard(context, cmd, msg)
                            },
                            onToggleAutoSync = { enabled ->
                                viewModel.setAutoSyncEnabled(context, enabled)
                            },
                            onToggleAutoCopyIncoming = viewModel::setAutoCopyIncoming,
                            onToggleNotifyIncoming = viewModel::setNotifyIncoming,
                            onToggleForwardSms = viewModel::setForwardSms,
                            onToggleForwardWhatsApp = viewModel::setForwardWhatsApp,
                            onToggleAllowReplies = viewModel::setAllowReplies,
                            onToggleForwardOtherApp = viewModel::setForwardOtherApp,
                            onSendTestMessage = { viewModel.sendTestMessage(context) },
                            onLeavePairingRoom = {
                                scope.launch {
                                    viewModel.leavePairingRoom(context)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}
