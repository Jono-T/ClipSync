package com.example.ui

import android.content.Intent
import android.widget.Toast
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.ui.res.painterResource
import com.example.R
import com.example.data.BackgroundAccessMode
import com.example.data.timestampMillis
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.LocalSyncConfig
import com.example.data.PairingLink
import com.example.data.SyncDevice
import com.example.ui.theme.MonoFontFamily

@Composable
fun DevicesScreen(
    devicesState: UiState<List<SyncDevice>>,
    localConfig: LocalSyncConfig,
    onRenameLocalDevice: (String) -> Unit,
    onRemoveDevice: (String) -> Unit,
    onCopyPairingCode: (String, String) -> Unit,
    onCreateNewCode: () -> Unit,
    onJoinWithCode: (String, (String) -> Unit) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showRenameDialog by remember { mutableStateOf(false) }
    var showJoinDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "pairing_code_card") {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_link),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Column {
                            Text(
                                text = "Pairing Code",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Enter this code on another Android device to sync clipboards instantly.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = localConfig.pairingCode,
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("active_pairing_code_text")
                            )
                            Row {
                                IconButton(
                                    onClick = {
                                        onCopyPairingCode(
                                            localConfig.pairingCode,
                                            "Pairing code copied"
                                        )
                                    },
                                    modifier = Modifier.testTag("copy_pairing_code_button")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_content_copy),
                                        contentDescription = "Copy pairing code"
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(
                                                Intent.EXTRA_TEXT,
                                                "Join my ClipBridge clipboard sync with pairing code ${localConfig.pairingCode}, or open this link on your phone: ${PairingLink.build(localConfig.pairingCode)}"
                                            )
                                        }
                                        context.startActivity(Intent.createChooser(shareIntent, "Share pairing code"))
                                    },
                                    modifier = Modifier.testTag("share_pairing_code_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Share,
                                        contentDescription = "Share pairing code"
                                    )
                                }
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PairingQrCode(pairingCode = localConfig.pairingCode)
                        Text(
                            text = "Scan with ClipBridge on another phone, or enter the code in the ClipBridge Chrome extension.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            scanPairingQr(
                                context,
                                onCode = { code ->
                                    onJoinWithCode(code) { error ->
                                        Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onError = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("scan_pairing_qr_button")
                    ) {
                        Icon(painter = painterResource(R.drawable.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Scan QR Code")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { showJoinDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("open_join_code_dialog_button")
                        ) {
                            Icon(painter = painterResource(R.drawable.ic_link), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Join Code")
                        }
                        OutlinedButton(
                            onClick = onCreateNewCode,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("rotate_pairing_code_button")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("New Code")
                        }
                    }
                }
            }
        }

        item(key = "this_device_header") {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(18.dp),
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_phone_android),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column {
                            Text(
                                text = "THIS ANDROID DEVICE",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = localConfig.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    IconButton(
                        onClick = { showRenameDialog = true },
                        modifier = Modifier.testTag("rename_device_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Rename this device"
                        )
                    }
                }
            }
        }

        item(key = "paired_devices_heading") {
            Text(
                text = "PAIRED DEVICES",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        when (devicesState) {
            is UiState.Loading -> {
                item(key = "devices_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            }
            is UiState.Error -> {
                item(key = "devices_error") {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = devicesState.message,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            }
            is UiState.Success -> {
                val devices = devicesState.data
                if (devices.isEmpty()) {
                    item(key = "devices_empty") {
                        Text(
                            text = "No paired devices active yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(devices, key = { it.id }) { device ->
                        DeviceRowCard(
                            device = device,
                            isCurrentDevice = device.id == localConfig.deviceId,
                            onDelete = { onRemoveDevice(device.id) }
                        )
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        var draftName by remember(localConfig.deviceName) { mutableStateOf(localConfig.deviceName) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Rename Device") },
            text = {
                OutlinedTextField(
                    value = draftName,
                    onValueChange = { draftName = it },
                    singleLine = true,
                    label = { Text("Device name") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rename_device_input")
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameLocalDevice(draftName)
                        showRenameDialog = false
                    },
                    enabled = draftName.isNotBlank()
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showJoinDialog) {
        var codeInput by remember { mutableStateOf("") }
        var joinError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showJoinDialog = false },
            title = { Text("Join with Pairing Code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter the pairing code displayed on your other Android phone or tablet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = {
                            codeInput = it.uppercase()
                            joinError = null
                        },
                        singleLine = true,
                        label = { Text("Pairing code") },
                        placeholder = { Text("e.g. K7M9-P4X2") },
                        textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dialog_join_code_input")
                    )
                    if (joinError != null) {
                        Text(
                            text = joinError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (com.example.data.PairingCodeHelper.normalizeCode(codeInput) == null) {
                            joinError = "Enter at least 6 letters or numbers."
                        } else {
                            onJoinWithCode(codeInput) { err ->
                                joinError = err
                            }
                            showJoinDialog = false
                        }
                    },
                    enabled = codeInput.isNotBlank(),
                    modifier = Modifier.testTag("confirm_join_code_button")
                ) {
                    Text("Join")
                }
            },
            dismissButton = {
                TextButton(onClick = { showJoinDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun DeviceRowCard(
    device: SyncDevice,
    isCurrentDevice: Boolean,
    onDelete: () -> Unit
) {
    val seenMs = timestampMillis(device.lastSeenAt ?: device.updatedAt)
    val seenText = remember(seenMs) {
        if (seenMs == 0L) "Active"
        else DateUtils.getRelativeTimeSpanString(
            seenMs,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS
        ).toString()
    }
    val isWeb = device.parsedBackgroundMode == BackgroundAccessMode.WEB || device.id.startsWith("web_")

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("device_card_${device.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                painter = painterResource(if (isWeb) R.drawable.ic_laptop else R.drawable.ic_phone_android),
                contentDescription = if (isWeb) "Chrome extension" else "Android device",
                tint = if (device.syncEnabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isCurrentDevice) "${device.deviceName} (This device)" else device.deviceName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isWeb) "Chrome Extension • $seenText"
                    else "Android • ${device.parsedBackgroundMode.label} • $seenText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!isCurrentDevice) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_device_button_${device.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = "Remove device",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
