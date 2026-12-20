package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.MessageApps
import com.example.data.MessageForwardingConfig
import com.example.sync.MessageListenerService

/**
 * One-time setup for forwarding phone messages to the Chrome extension: notification access,
 * which apps to forward, and whether Chrome may reply.
 */
@Composable
fun MessageForwardingCard(
    config: MessageForwardingConfig,
    onToggleForwardSms: (Boolean) -> Unit,
    onToggleForwardWhatsApp: (Boolean) -> Unit,
    onToggleAllowReplies: (Boolean) -> Unit,
    onToggleForwardOtherApp: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasAccess by remember { mutableStateOf(MessageListenerService.hasNotificationAccess(context)) }

    // Re-check when coming back from Android's settings screen.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = MessageListenerService.hasNotificationAccess(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.Forum, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Message Forwarding", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Show your texts and chats in the Chrome extension and reply from there. " +
                            "Messages are end-to-end encrypted and kept for 3 days.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Notification Access",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    if (hasAccess) "Granted" else "Not granted",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (hasAccess) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag("notification_access_status")
                )
            }

            if (hasAccess) {
                OutlinedButton(
                    onClick = { MessageListenerService.openAccessSettings(context) },
                    modifier = Modifier.fillMaxWidth().testTag("notification_access_button")
                ) { Text("Notification Access Settings") }
            } else {
                Button(
                    onClick = { MessageListenerService.openAccessSettings(context) },
                    modifier = Modifier.fillMaxWidth().testTag("notification_access_button")
                ) { Text("Enable Notification Access") }
                Text(
                    "If Android says the setting is restricted, open App info for ClipBridge, tap ⋮, " +
                        "choose \"Allow restricted settings\", then try again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

            ToggleRow(
                title = "Forward SMS",
                subtitle = "Texts from your messaging app.",
                checked = config.forwardSms,
                onChange = onToggleForwardSms,
                tag = "forward_sms_switch"
            )
            ToggleRow(
                title = "Forward WhatsApp",
                subtitle = "Chats and groups from WhatsApp and WhatsApp Business.",
                checked = config.forwardWhatsApp,
                onChange = onToggleForwardWhatsApp,
                tag = "forward_whatsapp_switch"
            )
            ToggleRow(
                title = "Allow Replies from Chrome",
                subtitle = "Replies typed in Chrome are sent through the notification's reply button.",
                checked = config.allowReplies,
                onChange = onToggleAllowReplies,
                tag = "allow_replies_switch"
            )

            val otherApps = config.seenApps.filterKeys {
                it !in MessageApps.WHATSAPP_PACKAGES && it !in MessageApps.SMS_PACKAGES
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            Text("Other apps", style = MaterialTheme.typography.labelLarge)
            if (otherApps.isEmpty()) {
                Text(
                    if (hasAccess) "Apps appear here after they show a notification. Turn on the ones you want in Chrome."
                    else "After you enable notification access, apps appear here as they show notifications.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                otherApps.forEach { (pkg, label) ->
                    ToggleRow(
                        title = label,
                        subtitle = pkg,
                        checked = pkg in config.enabledOtherApps,
                        onChange = { onToggleForwardOtherApp(pkg, it) },
                        tag = "forward_app_$pkg"
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag(tag))
    }
}
