package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.BackgroundAccessMode
import com.example.data.ClipboardItem
import com.example.data.ImageClipCodec
import com.example.data.LocalSyncConfig
import com.example.sync.BridgeDiagnosticState
import com.example.sync.SharedImageStore
import com.example.ui.theme.MonoFontFamily
import kotlinx.coroutines.launch

@Composable
fun ClipboardScreen(
    clipsState: UiState<List<ClipboardItem>>,
    hasAnyClips: Boolean,
    filterCounts: Map<ClipFilter, Int>,
    deviceModes: Map<String, BackgroundAccessMode>,
    searchQuery: String,
    activeFilter: ClipFilter,
    localConfig: LocalSyncConfig,
    localClipboardPreview: String,
    bridgeState: BridgeDiagnosticState,
    lastSyncEvent: String?,
    serviceRunning: Boolean,
    onSearchChange: (String) -> Unit,
    onFilterChange: (ClipFilter) -> Unit,
    onClearFilters: () -> Unit,
    onPushLocalClipboard: () -> Unit,
    onAddManualClip: (String) -> Unit,
    onSendImage: (Uri) -> Unit,
    onLoadFullImage: suspend (ClipboardItem) -> ByteArray?,
    onCopyClip: (ClipboardItem) -> Unit,
    onCopyPairingCode: () -> Unit,
    onTogglePin: (ClipboardItem) -> Unit,
    onDeleteClip: (ClipboardItem) -> Unit,
    onClearUnpinned: () -> Unit,
    onToggleService: (Boolean) -> Unit,
    onOpenPairTab: () -> Unit,
    onOpenBridgeTab: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showAddDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var previewClip by remember { mutableStateOf<ClipboardItem?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onSendImage(uri)
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        onToggleService(true)
    }

    val toggleSyncWithPermission: (Boolean) -> Unit = { enable ->
        if (enable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                onToggleService(true)
            }
        } else {
            onToggleService(enable)
        }
    }

    val shareImageBytes: (ByteArray) -> Unit = { bytes ->
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = ImageClipCodec.mimeType(bytes) ?: "image/*"
            putExtra(Intent.EXTRA_STREAM, SharedImageStore.uriFor(context, bytes))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, "Share image"))
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 92.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "sync_status_card") {
                SyncStatusBanner(
                    serviceRunning = serviceRunning,
                    autoSyncEnabled = localConfig.autoSyncEnabled,
                    pairingCode = localConfig.pairingCode,
                    bridgeState = bridgeState,
                    lastSyncEvent = lastSyncEvent,
                    onToggleSync = toggleSyncWithPermission,
                    onCopyPairingCode = onCopyPairingCode,
                    onOpenPairTab = onOpenPairTab,
                    onOpenBridgeTab = onOpenBridgeTab
                )
            }

            item(key = "local_clipboard_card") {
                LocalClipboardQuickCard(
                    preview = localClipboardPreview,
                    onPushClick = onPushLocalClipboard
                )
            }

            item(key = "search_and_filters") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchChange,
                        placeholder = { Text(stringResource(R.string.search_clips_hint)) },
                        leadingIcon = {
                            Icon(Icons.Rounded.Search, contentDescription = "Search clips")
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { onSearchChange("") }) {
                                    Icon(Icons.Rounded.Clear, contentDescription = "Clear search")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("search_clips_input")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ClipFilter.entries.forEach { filter ->
                            val count = filterCounts[filter]
                            val label = if (count != null && count > 0) "${filter.label} ($count)" else filter.label
                            FilterChip(
                                selected = activeFilter == filter,
                                onClick = { onFilterChange(filter) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("filter_chip_${filter.name.lowercase()}")
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        IconButton(
                            onClick = { showClearDialog = true },
                            modifier = Modifier.testTag("clear_unpinned_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_sweep),
                                contentDescription = "Clear unpinned clips",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            when (clipsState) {
                is UiState.Loading -> {
                    item(key = "loading_state") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 40.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                }
                is UiState.Error -> {
                    item(key = "error_state") {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = clipsState.message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                }
                is UiState.Success -> {
                    val clips = clipsState.data
                    if (clips.isEmpty()) {
                        item(key = "empty_state") {
                            if (hasAnyClips && (searchQuery.isNotBlank() || activeFilter != ClipFilter.ALL)) {
                                EmptyFilteredCard(onClearFilters = onClearFilters)
                            } else {
                                EmptyClipsCard(
                                    pairingCode = localConfig.pairingCode,
                                    onCopyPairingCode = onCopyPairingCode,
                                    onAddClick = { showAddDialog = true }
                                )
                            }
                        }
                    } else {
                        items(clips, key = { it.id }) { clip ->
                            SwipeableClipboardItemCard(
                                clip = clip,
                                isLocalDevice = clip.sourceDeviceId == localConfig.deviceId,
                                isWebDevice = isWebSource(clip.sourceDeviceId, deviceModes),
                                onCopy = { onCopyClip(clip) },
                                onTogglePin = { onTogglePin(clip) },
                                onShare = {
                                    if (clip.isImage) {
                                        scope.launch {
                                            val bytes = onLoadFullImage(clip) ?: clip.imageBytes
                                            if (bytes != null) shareImageBytes(bytes)
                                        }
                                    } else {
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, clip.content)
                                        }
                                        context.startActivity(Intent.createChooser(shareIntent, "Share clip"))
                                    }
                                },
                                onDelete = { onDeleteClip(clip) },
                                onPreviewImage = { previewClip = clip }
                            )
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = { showAddDialog = true },
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("add_clip_fab")
        ) {
            Icon(Icons.Rounded.Add, contentDescription = "Add manual clip")
        }
    }

    previewClip?.let { clip ->
        ImagePreviewDialog(
            clip = clip,
            loadFullBytes = onLoadFullImage,
            onCopy = { onCopyClip(clip) },
            onShare = shareImageBytes,
            onDismiss = { previewClip = null }
        )
    }

    if (showAddDialog) {
        AddClipDialog(
            onDismiss = { showAddDialog = false },
            onSubmit = { text ->
                onAddManualClip(text)
                showAddDialog = false
            },
            onPickImage = {
                showAddDialog = false
                imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear unpinned clips?") },
            text = { Text("Pinned snippets stay safe across your paired devices. All unpinned history will be removed.") },
            confirmButton = {
                Button(
                    onClick = {
                        onClearUnpinned()
                        showClearDialog = false
                    },
                    modifier = Modifier.testTag("confirm_clear_button")
                ) {
                    Text("Clear")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun SyncStatusBanner(
    serviceRunning: Boolean,
    autoSyncEnabled: Boolean,
    pairingCode: String,
    bridgeState: BridgeDiagnosticState,
    lastSyncEvent: String?,
    onToggleSync: (Boolean) -> Unit,
    onCopyPairingCode: () -> Unit,
    onOpenPairTab: () -> Unit,
    onOpenBridgeTab: () -> Unit
) {
    val isLive = serviceRunning && autoSyncEnabled
    val hasElevatedAccess = bridgeState.backgroundCaptureReady
    var expanded by remember(isLive && hasElevatedAccess) { mutableStateOf(!(isLive && hasElevatedAccess)) }

    if (!expanded && isLive && hasElevatedAccess) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(999.dp),
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.secondary)
                    )
                    Text(
                        text = lastSyncEvent ?: "Live • ${bridgeState.activeMode.label}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onCopyPairingCode,
                        modifier = Modifier.testTag("banner_copy_pairing_code")
                    ) {
                        Text(pairingCode, fontFamily = MonoFontFamily, style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = { expanded = true },
                        modifier = Modifier.testTag("expand_sync_banner_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Expand sync status"
                        )
                    }
                }
            }
        }
        return
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(
                                if (isLive) MaterialTheme.colorScheme.secondaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(
                                if (serviceRunning) R.drawable.ic_sync else R.drawable.ic_content_paste_go
                            ),
                            contentDescription = null,
                            tint = if (isLive) MaterialTheme.colorScheme.secondary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Column {
                        Text(
                            text = if (isLive) "Live Sync Active" else "Background Sync Paused",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = lastSyncEvent ?: "Mode: ${bridgeState.activeMode.label}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        onClick = { onToggleSync(!isLive) },
                        modifier = Modifier.testTag("toggle_sync_service_button")
                    ) {
                        Text(if (isLive) "Pause" else "Start")
                    }
                    if (isLive && hasElevatedAccess) {
                        IconButton(onClick = { expanded = false }) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowUp,
                                contentDescription = "Collapse sync status"
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = onCopyPairingCode,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("banner_copy_pairing_code")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_link),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Code: $pairingCode",
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = MonoFontFamily),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_content_copy),
                            contentDescription = "Copy pairing code",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                TextButton(
                    onClick = onOpenPairTab,
                    modifier = Modifier.testTag("banner_manage_pair_button")
                ) {
                    Text("Pair Device")
                }
            }

            if (!hasElevatedAccess) {
                Surface(
                    onClick = onOpenBridgeTab,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("enable_shizuku_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Enable Shizuku in the Shizuku tab for background clipboard sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "Background capture ready (${bridgeState.activeMode.label})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalClipboardQuickCard(
    preview: String,
    onPushClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "THIS DEVICE CLIPBOARD",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (preview.isBlank()) "Copy text or tap Push" else preview,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onPushClick,
                modifier = Modifier.testTag("push_local_clipboard_button")
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_bolt),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Push")
            }
        }
    }
}

@Composable
private fun EmptyFilteredCard(onClearFilters: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp)
            )
            Text(
                text = "No matching clips",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "No clips match your current search or filter.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onClearFilters,
                modifier = Modifier.testTag("clear_filters_button")
            ) {
                Text("Clear filters")
            }
        }
    }
}

@Composable
private fun EmptyClipsCard(
    pairingCode: String,
    onCopyPairingCode: () -> Unit,
    onAddClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_content_paste_go),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
            Text(
                text = stringResource(R.string.empty_clips_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.empty_clips_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onCopyPairingCode,
                    modifier = Modifier.testTag("empty_copy_code_button")
                ) {
                    Text("Code: $pairingCode", fontFamily = MonoFontFamily)
                }
                Button(
                    onClick = onAddClick,
                    modifier = Modifier.testTag("empty_add_clip_button")
                ) {
                    Text("New Clip")
                }
            }
        }
    }
}

@Composable
private fun AddClipDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
    onPickImage: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_clip_title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Paste or type text, URL, or code to sync...") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("manual_clip_input")
            )
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.testTag("submit_manual_clip_button")
            ) {
                Text("Sync Now")
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = onPickImage,
                    modifier = Modifier.testTag("send_image_button")
                ) {
                    Text("Send Image")
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}
