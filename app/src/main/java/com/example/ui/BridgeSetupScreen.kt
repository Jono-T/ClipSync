package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.LocalSyncConfig
import com.example.sync.BridgeDiagnosticState
import com.example.sync.ShizukuBridge
import com.example.ui.theme.MonoFontFamily

@Composable
fun BridgeSetupScreen(
    bridgeState: BridgeDiagnosticState,
    localConfig: LocalSyncConfig,
    onActivateShizuku: () -> Unit,
    onTestShizukuRead: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onCopyCommand: (String, String) -> Unit,
    onToggleAutoSync: (Boolean) -> Unit,
    onToggleAutoCopyIncoming: (Boolean) -> Unit,
    onToggleNotifyIncoming: (Boolean) -> Unit,
    onLeavePairingRoom: () -> Unit,
    onToggleForwardSms: (Boolean) -> Unit,
    onToggleForwardWhatsApp: (Boolean) -> Unit,
    onToggleAllowReplies: (Boolean) -> Unit,
    onToggleForwardOtherApp: (String, Boolean) -> Unit,
    onSendTestMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val packageName = context.packageName
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val adbShizukuStartCmd = remember { ShizukuBridge.adbStartShizukuCommand() }
    val adbGrantCmd = remember(packageName) { ShizukuBridge.adbGrantCommand(packageName) }
    val adbBatteryCmd = remember(packageName) { ShizukuBridge.adbBatteryWhitelistCommand(packageName) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "message_forwarding_card") {
            MessageForwardingCard(
                config = localConfig.messageForwarding,
                onToggleForwardSms = onToggleForwardSms,
                onToggleForwardWhatsApp = onToggleForwardWhatsApp,
                onToggleAllowReplies = onToggleAllowReplies,
                onToggleForwardOtherApp = onToggleForwardOtherApp,
                onSendTestMessage = onSendTestMessage
            )
        }

        item(key = "shizuku_diagnostics_card") {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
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
                            Icon(
                                imageVector = Icons.Rounded.AdminPanelSettings,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.shizuku_section_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        FilledTonalButton(
                            onClick = onRefreshDiagnostics,
                            modifier = Modifier.testTag("refresh_bridge_button")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Check")
                        }
                    }

                    DiagnosticRow(
                        label = "Background Shizuku Capture",
                        value = if (bridgeState.backgroundCaptureReady) "Active" else "Needs Shizuku",
                        ok = bridgeState.backgroundCaptureReady
                    )
                    DiagnosticRow(
                        label = "READ_CLIPBOARD AppOp",
                        value = if (bridgeState.readClipboardAppOpAllowed) "Allowed" else "Default",
                        ok = bridgeState.readClipboardAppOpAllowed
                    )
                    DiagnosticRow(
                        label = "Shizuku App",
                        value = if (bridgeState.shizukuInstalled) "Installed" else "Not Installed",
                        ok = bridgeState.shizukuInstalled
                    )
                    DiagnosticRow(
                        label = "Shizuku Service",
                        value = if (bridgeState.shizukuRunning) "Running" else "Stopped",
                        ok = bridgeState.shizukuRunning
                    )
                    DiagnosticRow(
                        label = "Shizuku Authorization",
                        value = when {
                            bridgeState.shizukuPermissionGranted && bridgeState.shizukuUid == 0 -> "Granted (Root)"
                            bridgeState.shizukuPermissionGranted -> "Granted (ADB Shell)"
                            else -> "Not Granted"
                        },
                        ok = bridgeState.shizukuPermissionGranted
                    )

                    if (bridgeState.lastCommandMessage != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = bridgeState.lastCommandMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    Button(
                        onClick = onActivateShizuku,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("grant_via_shizuku_button")
                    ) {
                        Text(
                            text = when {
                                bridgeState.backgroundCaptureReady -> "Re-apply Shizuku Permissions"
                                bridgeState.shizukuRunning && !bridgeState.shizukuPermissionGranted -> "Authorize Shizuku"
                                else -> "Grant Background Access via Shizuku"
                            }
                        )
                    }

                    if (bridgeState.shizukuRunning && bridgeState.shizukuPermissionGranted) {
                        OutlinedButton(
                            onClick = onTestShizukuRead,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("test_shizuku_read_button")
                        ) {
                            Text("Test Shizuku Clipboard Read")
                        }
                    }
                }
            }
        }

        item(key = "adb_commands_card") {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp),
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column {
                            Text(
                                text = "Optional ADB Setup Commands",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Start Shizuku via wireless debugging or ADB for automatic background sync on Android 10+.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    AdbCommandBlock(
                        title = "1. Start Shizuku via ADB",
                        command = adbShizukuStartCmd,
                        tag = "copy_adb_shizuku_button",
                        onCopy = { onCopyCommand(adbShizukuStartCmd, "Shizuku ADB start command copied") }
                    )

                    AdbCommandBlock(
                        title = "2. Allow Clipboard AppOp",
                        command = adbGrantCmd,
                        tag = "copy_adb_grant_button",
                        onCopy = { onCopyCommand(adbGrantCmd, "ADB READ_CLIPBOARD command copied") }
                    )

                    AdbCommandBlock(
                        title = "3. Exempt Service from Doze",
                        command = adbBatteryCmd,
                        tag = "copy_adb_battery_button",
                        onCopy = { onCopyCommand(adbBatteryCmd, "ADB battery command copied") }
                    )
                }
            }
        }

        item(key = "sync_preferences_card") {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp),
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Sync Preferences",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Automatic background sync", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Keep foreground sync service listening for clipboard copies.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = localConfig.autoSyncEnabled,
                            onCheckedChange = onToggleAutoSync,
                            modifier = Modifier.testTag("auto_sync_switch")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Auto-paste incoming clips", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Automatically copy new clips from paired Android devices onto this device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = localConfig.autoCopyIncoming,
                            onCheckedChange = onToggleAutoCopyIncoming,
                            modifier = Modifier.testTag("auto_copy_incoming_switch")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Notify on incoming clips", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Show a notification when a clip arrives. With auto-paste off, it has a Copy button.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = localConfig.notifyIncoming,
                            onCheckedChange = { enabled ->
                                if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                    PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                onToggleNotifyIncoming(enabled)
                            },
                            modifier = Modifier.testTag("notify_incoming_switch")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Code: ${localConfig.pairingCode}",
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Leave current pairing room",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onLeavePairingRoom,
                            modifier = Modifier.testTag("leave_pairing_room_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Logout,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Unpair")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                color = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary
            )
        }
    }
}

@Composable
private fun AdbCommandBlock(
    title: String,
    command: String,
    tag: String,
    onCopy: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = command,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                color = MaterialTheme.colorScheme.primary
            )
            FilledTonalButton(
                onClick = onCopy,
                modifier = Modifier.testTag(tag)
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Copy Command")
            }
        }
    }
}
